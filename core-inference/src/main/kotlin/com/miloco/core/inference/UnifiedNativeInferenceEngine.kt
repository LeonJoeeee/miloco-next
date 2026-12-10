package com.miloco.core.inference

import com.miloco.core.domain.ThermalStage
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

@Serializable
data class FastQaQuestionSpec(
    val id: String,
    val prompt: String,
    val options: List<String> = listOf("YES", "NO"),
    val temperature: Float = 1.0f,
)

@Serializable
data class FastQaAnswer(
    val topOption: String = "",
    val positiveProb: Float = 0f,
    val probabilities: Map<String, Float> = emptyMap(),
    val valid: Boolean = true,
)

@Serializable
data class FastQaEvaluationResult(
    val ok: Boolean = false,
    val error: String? = null,
    val cacheEpochId: Long = 0L,
    val basePos: Int = 0,
    val kvRollbackOk: Boolean = false,
    val mediaCount: Int = 0,
    val prefillMs: Long = 0L,
    val fastQaMs: Long = 0L,
    val parallelProbesMax: Int = 1,
    val waves: Int = 0,
    val totalSuffixTokens: Int = 0,
    val serialFallbackReason: String = "",
    val accelerator: String = "",
    val answers: Map<String, FastQaAnswer> = emptyMap(),
) {
    fun positiveProb(questionId: String, default: Float = 0f): Float =
        answers[questionId]?.takeIf { it.valid }?.positiveProb ?: default

    fun topOption(questionId: String, default: String = ""): String =
        answers[questionId]?.takeIf { it.valid }?.topOption ?: default
}

@Serializable
data class CachedCompletionResult(
    val ok: Boolean = false,
    val error: String? = null,
    val text: String = "",
    val generatedTokens: Int = 0,
    val decodeMs: Long = 0L,
    val toksPerSec: Double = 0.0,
    val firstTokenId: Int = -1,
    val firstTokenLogit: Float = 0f,
    val usedMtp: Boolean = false,
    val mtpDrafted: Int = 0,
    val mtpAccepted: Int = 0,
    val promptTokens: Int? = null,
    val cachedPromptTokens: Int? = null,
    val prefillMs: Long? = null,
)

@Serializable
data class ColdFirstTokenProbeResult(
    val ok: Boolean = false,
    val error: String? = null,
    val firstTokenId: Int = -1,
    val firstTokenLogit: Float = 0f,
)

/**
 * Single cross-platform JVM JNI inference engine shared identically across:
 * 1. Android Snapdragon (`arm64-v8a`: Hexagon HTP NPU -> Adreno OpenCL -> CPU)
 * 2. Linux `x86_64` NVIDIA GPU (`libggml-cuda.so` dynamic plugin)
 * 3. Linux `x86_64` CPU (`libggml-cpu.so` dynamic plugin fallback)
 *
 * Drives unified `llama.cpp` + `libmtmd` (native audio + vision) + shared-KV `Gemma 4 MTP`
 * for zero-generation `FastQA` branching and speculative local continuation.
 */
class UnifiedNativeInferenceEngine(
    private val nativeLibraryDir: String = "",
) : NativeInferenceEngineHook {
    override val engineLabel: String = "llama.cpp-unified-gemma4-mtmd-mtp"

    private val latestProfileRef = AtomicReference(NativeHardwareProfile())
    private val nativeReady: Boolean

    init {
        nativeReady = runCatching {
            ensureNativeLibrariesLoaded(nativeLibraryDir)
            val jsonStr = nativeInitAndProfileJson(nativeLibraryDir)
            val parsed = IsolatedInferenceProtocol.json.decodeFromString(NativeHardwareProfile.serializer(), jsonStr)
            latestProfileRef.set(parsed)
            true
        }.getOrDefault(false)
    }

    fun isNativeReady(): Boolean = nativeReady

    override fun hardwareProfile(): NativeHardwareProfile = latestProfileRef.get()

    override fun reloadVerifiedModels(
        packs: List<VerifiedModelPackStatus>,
        thermalStage: ThermalStage,
        acceleratorPreference: NativeAcceleratorPreference,
        preferredLocalPackId: String?,
    ): NativeHardwareProfile {
        if (!nativeReady) return latestProfileRef.get()

        val ggufPacks = packs.filter {
            it.kind == LocalModelPackKind.LOCAL_BUTLER_GGUF || it.kind == LocalModelPackKind.JEV_GATE_GGUF
        }
        val explicitPack = preferredLocalPackId?.takeIf { it.isNotBlank() }?.let { wantedId ->
            ggufPacks.firstOrNull { it.packId == wantedId }
        }
        val gemma4Pack = ggufPacks.firstOrNull { it.packId == BuiltInModelCatalog.GEMMA4_E4B_OMNI_Q4_0.packId }
        val butlerPack = packs.filter { it.kind == LocalModelPackKind.LOCAL_BUTLER_GGUF }
            .maxByOrNull { it.sizeBytes }
        val jevPack = packs.firstOrNull { it.kind == LocalModelPackKind.JEV_GATE_GGUF }
        val chosenGguf = explicitPack ?: gemma4Pack ?: butlerPack ?: jevPack
        val isButlerCapable = chosenGguf?.kind == LocalModelPackKind.LOCAL_BUTLER_GGUF

        val (mmprojPath, mtpPath) = resolveCompanionArtifacts(chosenGguf)

        val asrPack = packs.firstOrNull { it.kind == LocalModelPackKind.SHERPA_OFFLINE_ASR_ONNX }
        val asrOnnxPath = asrPack?.filePath.orEmpty()
        val asrTokensPath = asrPack?.companionFilePaths?.entries
            ?.firstOrNull { it.key.endsWith("tokens.txt") }?.value.orEmpty()

        val effectivePref = if (
            thermalStage == ThermalStage.THROTTLED &&
            acceleratorPreference == NativeAcceleratorPreference.ADRENO_GPU
        ) {
            NativeAcceleratorPreference.CPU_ONLY
        } else {
            acceleratorPreference
        }

        return reloadDirectPaths(
            ggufPath = chosenGguf?.filePath.orEmpty(),
            mmprojPath = mmprojPath,
            mtpPath = mtpPath,
            isButlerCapable = isButlerCapable,
            asrOnnxPath = asrOnnxPath,
            asrTokensPath = asrTokensPath,
            acceleratorPreference = effectivePref,
        )
    }

    /**
     * Direct path loader used by Linux `--model-dir` auto-discovery and multi-backend integration tests.
     */
    fun reloadDirectPaths(
        ggufPath: String,
        mmprojPath: String = "",
        mtpPath: String = "",
        isButlerCapable: Boolean = true,
        asrOnnxPath: String = "",
        asrTokensPath: String = "",
        acceleratorPreference: NativeAcceleratorPreference = NativeAcceleratorPreference.AUTO_BEST,
    ): NativeHardwareProfile {
        if (!nativeReady) return latestProfileRef.get()
        val accelModeInt = acceleratorToInt(acceleratorPreference)
        val profJson = runCatching {
            nativeReloadModelsJson(
                primaryGgufPath = ggufPath,
                mmprojPath = mmprojPath,
                mtpPath = mtpPath,
                isButlerCapable = isButlerCapable,
                asrOnnxPath = asrOnnxPath,
                asrTokensPath = asrTokensPath,
                accelMode = accelModeInt,
            )
        }.getOrNull()

        if (!profJson.isNullOrBlank()) {
            runCatching {
                IsolatedInferenceProtocol.json.decodeFromString(NativeHardwareProfile.serializer(), profJson)
            }.onSuccess { latestProfileRef.set(it) }
        }
        return latestProfileRef.get()
    }

    override fun evaluateJevLogit(
        summaryText: String,
        hasVisualDiff: Boolean,
        thermalStage: ThermalStage,
    ): Float? {
        if (!nativeReady || thermalStage != ThermalStage.NORMAL) return null
        val prob = runCatching {
            nativeEvaluateJevLogit(summaryText, hasVisualDiff, false)
        }.getOrDefault(-1.0f)
        if (prob < 0f) return null
        refreshProfileSnapshot()
        return prob
    }

    override fun evaluateFastQa(
        systemPrompt: String,
        contextText: String,
        imageJpegs: List<ByteArray>,
        audioPcm16k: ByteArray?,
        questions: List<FastQaQuestionSpec>,
        thermalStage: ThermalStage,
    ): FastQaEvaluationResult? {
        // Allow rate-limited audio FastQA probes during THROTTLED; pause background vision/telemetry & pause all at CRITICAL.
        val allowThermal = thermalStage == ThermalStage.NORMAL ||
            (thermalStage == ThermalStage.THROTTLED && audioPcm16k != null && audioPcm16k.size >= 2)
        if (!nativeReady || !allowThermal) return null
        val questionsJson = IsolatedInferenceProtocol.json.encodeToString(
            ListSerializer(FastQaQuestionSpec.serializer()),
            questions,
        )
        val imagesArray = if (imageJpegs.isEmpty()) null else imageJpegs.toTypedArray()
        val raw = runCatching {
            nativeEvaluateFastQaJson(
                systemPrompt = systemPrompt,
                contextText = contextText,
                imageJpegs = imagesArray,
                audioPcm16k = audioPcm16k?.takeIf { it.size >= 2 },
                questionsJson = questionsJson,
                throttled = thermalStage == ThermalStage.THROTTLED,
            )
        }.getOrNull() ?: return null
        refreshProfileSnapshot()
        return runCatching {
            IsolatedInferenceProtocol.json.decodeFromString(FastQaEvaluationResult.serializer(), raw)
        }.getOrNull()
    }

    override fun evaluateFastQaOrdered(
        systemPrompt: String,
        contextText: String,
        mediaItems: List<OrderedMediaItem>,
        questions: List<FastQaQuestionSpec>,
        thermalStage: ThermalStage,
    ): FastQaEvaluationResult? {
        val hasAudio = mediaItems.any { it.type == OrderedMediaItem.AUDIO && it.bytes.size >= 2 }
        val allowThermal = thermalStage == ThermalStage.NORMAL ||
            (thermalStage == ThermalStage.THROTTLED && hasAudio)
        if (!nativeReady || !allowThermal) return null
        val questionsJson = IsolatedInferenceProtocol.json.encodeToString(
            ListSerializer(FastQaQuestionSpec.serializer()),
            questions,
        )
        val types = if (mediaItems.isEmpty()) null else IntArray(mediaItems.size) { mediaItems[it].type }
        val labels = if (mediaItems.isEmpty()) null else Array(mediaItems.size) { mediaItems[it].label }
        val payloads = if (mediaItems.isEmpty()) null else Array(mediaItems.size) { mediaItems[it].bytes }
        val raw = runCatching {
            nativeEvaluateFastQaOrderedJson(
                systemPrompt = systemPrompt,
                contextText = contextText,
                mediaTypes = types,
                mediaLabels = labels,
                mediaPayloads = payloads,
                questionsJson = questionsJson,
                throttled = thermalStage == ThermalStage.THROTTLED,
            )
        }.getOrNull() ?: return null
        refreshProfileSnapshot()
        return runCatching {
            IsolatedInferenceProtocol.json.decodeFromString(FastQaEvaluationResult.serializer(), raw)
        }.getOrNull()
    }

    override fun completeFromCached(
        expectedCacheEpochId: Long,
        continuationPrompt: String,
        maxTokens: Int,
        useMtp: Boolean,
        thermalStage: ThermalStage,
    ): CachedCompletionResult? {
        // Cached KV completion is only invoked after a permitted FastQA probe; block on CRITICAL thermal state.
        if (!nativeReady || thermalStage == ThermalStage.CRITICAL || continuationPrompt.isBlank()) return null
        val raw = runCatching {
            nativeCompleteFromCachedJson(
                expectedCacheEpochId = expectedCacheEpochId,
                continuationPrompt = continuationPrompt,
                maxTokens = maxTokens.coerceIn(1, 512),
                useMtp = useMtp,
                throttled = thermalStage == ThermalStage.THROTTLED,
            )
        }.getOrNull() ?: return null
        refreshProfileSnapshot()
        return runCatching {
            IsolatedInferenceProtocol.json.decodeFromString(CachedCompletionResult.serializer(), raw)
        }.getOrNull()
    }

    /**
     * Verification probe: evaluates the exact same ContextBundle + continuation prompt from an empty KV cache
     * and returns `firstTokenId` and `firstTokenLogit` so tests can assert shared-KV rollback equivalence (`< 1e-3`).
     */
    fun probeColdFirstToken(
        systemPrompt: String,
        contextText: String,
        imageJpegs: List<ByteArray> = emptyList(),
        audioPcm16k: ByteArray? = null,
        continuationPrompt: String,
    ): ColdFirstTokenProbeResult? {
        if (!nativeReady) return null
        val imagesArray = if (imageJpegs.isEmpty()) null else imageJpegs.toTypedArray()
        val raw = runCatching {
            nativeProbeColdFirstTokenJson(
                systemPrompt = systemPrompt,
                contextText = contextText,
                imageJpegs = imagesArray,
                audioPcm16k = audioPcm16k?.takeIf { it.size >= 2 },
                continuationPrompt = continuationPrompt,
            )
        }.getOrNull() ?: return null
        return runCatching {
            IsolatedInferenceProtocol.json.decodeFromString(ColdFirstTokenProbeResult.serializer(), raw)
        }.getOrNull()
    }

    override fun transcribePcm16k(pcm16LeBytes: ByteArray, thermalStage: ThermalStage): String? {
        if (!nativeReady || pcm16LeBytes.isEmpty() || thermalStage != ThermalStage.NORMAL) return null
        return runCatching { nativeTranscribePcm16k(pcm16LeBytes) }.getOrNull()
    }

    override fun completeLocal(prompt: String, thermalStage: ThermalStage): String? {
        if (!nativeReady || prompt.isBlank() || thermalStage == ThermalStage.CRITICAL) return null
        val out = runCatching {
            nativeCompleteLocal(prompt, thermalStage == ThermalStage.THROTTLED)
        }.getOrNull()
        if (out != null) {
            refreshProfileSnapshot()
        }
        return out
    }

    override fun completeLocalMultimodal(
        prompt: String,
        imageJpegs: List<ByteArray>,
        audioPcm16k: ByteArray?,
        thermalStage: ThermalStage,
    ): String? {
        val validAudio = audioPcm16k?.takeIf { it.size >= 2 }
        if (imageJpegs.isEmpty() && validAudio == null) {
            return completeLocal(prompt, thermalStage)
        }
        if (!nativeReady || prompt.isBlank() || thermalStage == ThermalStage.CRITICAL) return null
        val imagesArray = if (imageJpegs.isEmpty()) null else imageJpegs.toTypedArray()
        val out = runCatching {
            nativeCompleteLocalMultimodal(
                formattedPrompt = prompt,
                imageJpegs = imagesArray,
                audioPcm16k = validAudio,
                throttled = thermalStage == ThermalStage.THROTTLED,
            )
        }.getOrNull()
        if (out != null) {
            refreshProfileSnapshot()
        }
        return out
    }

    override fun requestBackgroundCancel(cancel: Boolean) {
        if (nativeReady) {
            runCatching { nativeRequestBackgroundCancel(cancel) }
        }
    }

    override fun completeLocalMultimodalOrdered(
        prompt: String,
        mediaItems: List<OrderedMediaItem>,
        pinPrefixUtf8Bytes: Int,
        thermalStage: ThermalStage,
        maxTokens: Int,
        isBackground: Boolean,
    ): String? {
        if (!nativeReady || prompt.isBlank() || thermalStage == ThermalStage.CRITICAL) return null
        val out = try {
            nativeCompleteLocalMultimodalOrdered(
                prompt,
                mediaItems.map { it.bytes }.toTypedArray(),
                mediaItems.map { it.type }.toIntArray(),
                mediaItems.map { it.sha256 }.toTypedArray(),
                pinPrefixUtf8Bytes,
                thermalStage == ThermalStage.THROTTLED,
                maxTokens,
                isBackground,
            )
        } catch (_: UnsatisfiedLinkError) {
            // A host may still have the older JNI library installed.
            return null
        }
        if (out != null) refreshProfileSnapshot()
        return out
    }

    override fun clearChatKvCache() {
        if (nativeReady) {
            nativeClearChatKvCache()
            refreshProfileSnapshot()
        }
    }

    override fun close() {
        if (!nativeReady) return
        runCatching {
            reloadDirectPaths(
                ggufPath = "",
                mmprojPath = "",
                mtpPath = "",
                isButlerCapable = false,
                asrOnnxPath = "",
                asrTokensPath = "",
                acceleratorPreference = NativeAcceleratorPreference.AUTO_BEST,
            )
        }
    }

    private fun refreshProfileSnapshot() {
        runCatching {
            val js = nativeInitAndProfileJson(nativeLibraryDir)
            latestProfileRef.set(
                IsolatedInferenceProtocol.json.decodeFromString(NativeHardwareProfile.serializer(), js),
            )
        }
    }

    private external fun nativeInitAndProfileJson(nativeLibDir: String): String

    private external fun nativeReloadModelsJson(
        primaryGgufPath: String,
        mmprojPath: String,
        mtpPath: String,
        isButlerCapable: Boolean,
        asrOnnxPath: String,
        asrTokensPath: String,
        accelMode: Int,
    ): String

    private external fun nativeEvaluateJevLogit(
        summaryText: String,
        hasVisualDiff: Boolean,
        throttled: Boolean,
    ): Float

    private external fun nativeEvaluateFastQaJson(
        systemPrompt: String,
        contextText: String,
        imageJpegs: Array<ByteArray>?,
        audioPcm16k: ByteArray?,
        questionsJson: String,
        throttled: Boolean,
    ): String

    private external fun nativeEvaluateFastQaOrderedJson(
        systemPrompt: String,
        contextText: String,
        mediaTypes: IntArray?,
        mediaLabels: Array<String>?,
        mediaPayloads: Array<ByteArray>?,
        questionsJson: String,
        throttled: Boolean,
    ): String

    private external fun nativeCompleteFromCachedJson(
        expectedCacheEpochId: Long,
        continuationPrompt: String,
        maxTokens: Int,
        useMtp: Boolean,
        throttled: Boolean,
    ): String

    private external fun nativeProbeColdFirstTokenJson(
        systemPrompt: String,
        contextText: String,
        imageJpegs: Array<ByteArray>?,
        audioPcm16k: ByteArray?,
        continuationPrompt: String,
    ): String

    private external fun nativeCompleteLocal(
        formattedPrompt: String,
        throttled: Boolean,
    ): String?

    private external fun nativeCompleteLocalMultimodal(
        formattedPrompt: String,
        imageJpegs: Array<ByteArray>?,
        audioPcm16k: ByteArray?,
        throttled: Boolean,
    ): String?

    private external fun nativeRequestBackgroundCancel(cancel: Boolean)

    private external fun nativeCompleteLocalMultimodalOrdered(
        prompt: String,
        payloads: Array<ByteArray>?,
        types: IntArray?,
        hashes: Array<String>?,
        pinPrefixUtf8Bytes: Int,
        throttled: Boolean,
        maxTokens: Int,
        isBackground: Boolean,
    ): String?

    private external fun nativeClearChatKvCache()

    private external fun nativeTranscribePcm16k(
        pcm16Le: ByteArray,
    ): String?

    companion object {
        private val loadLock = Any()

        @Volatile
        private var librariesLoaded = false

        private val CORE_LIB_ORDER = listOf(
            "ggml-base",
            "ggml",
            "llama",
            "mtmd",
            "miloco_native_inference",
        )

        private fun ensureNativeLibrariesLoaded(nativeLibraryDir: String) {
            if (librariesLoaded) return
            synchronized(loadLock) {
                if (librariesLoaded) return
                val dirFile = nativeLibraryDir.takeIf { it.isNotBlank() }?.let { File(it) }
                if (dirFile != null && File(dirFile, "libmiloco_native_inference.so").isFile) {
                    for (name in CORE_LIB_ORDER) {
                        val directSo = File(dirFile, "lib$name.so")
                        if (directSo.isFile) {
                            System.load(directSo.absolutePath)
                        } else {
                            System.loadLibrary(name)
                        }
                    }
                } else {
                    for (name in CORE_LIB_ORDER) {
                        System.loadLibrary(name)
                    }
                }
                librariesLoaded = true
            }
        }

        fun acceleratorToInt(pref: NativeAcceleratorPreference): Int = when (pref) {
            NativeAcceleratorPreference.AUTO_BEST -> 0
            NativeAcceleratorPreference.HEXAGON_NPU -> 1
            NativeAcceleratorPreference.ADRENO_GPU -> 2
            NativeAcceleratorPreference.CPU_ONLY -> 3
            NativeAcceleratorPreference.CUDA_GPU -> 4
        }

        /**
         * Resolves `(mmprojPath, mtpPath)` from verified companion files first, then checks same-directory
         * canonical Gemma 4 companion filenames when deploying a pre-populated `--model-dir`.
         */
        fun resolveCompanionArtifacts(pack: VerifiedModelPackStatus?): Pair<String, String> {
            if (pack == null) return "" to ""
            val mmprojFromComp = pack.companionFilePaths.entries
                .firstOrNull { (k, _) -> k.startsWith("mmproj", ignoreCase = true) && k.endsWith(".gguf", ignoreCase = true) }
                ?.value.orEmpty()
            val mtpFromComp = pack.companionFilePaths.entries
                .firstOrNull { (k, _) -> k.startsWith("mtp", ignoreCase = true) && k.endsWith(".gguf", ignoreCase = true) }
                ?.value.orEmpty()
            if (mmprojFromComp.isNotEmpty() || mtpFromComp.isNotEmpty()) {
                return mmprojFromComp to mtpFromComp
            }

            val mainFile = File(pack.filePath)
            val parent = mainFile.parentFile ?: return "" to ""
            if (!mainFile.name.contains("gemma-4-E4B", ignoreCase = true)) return "" to ""
            val mmprojCandidate = File(parent, "mmproj-gemma-4-E4B-it-Q8_0.gguf").takeIf { it.isFile }?.absolutePath.orEmpty()
            val mtpCandidate = File(parent, "mtp-gemma-4-E4B-it-Q4_0.gguf").takeIf { it.isFile }?.absolutePath.orEmpty()
            return mmprojCandidate to mtpCandidate
        }

        /**
         * Auto-discovers a local Gemma 4 E4B GGUF triad inside [modelDir] for Linux `:server-host` startup.
         */
        fun discoverGemma4Triad(modelDir: File): Triple<File, File?, File?>? {
            if (!modelDir.isDirectory) return null
            val main = File(modelDir, BuiltInModelCatalog.GEMMA4_E4B_OMNI_Q4_0.fileName).takeIf { it.isFile }
                ?: modelDir.listFiles { _, name ->
                    name.startsWith("gemma-4-E4B", ignoreCase = true) && name.endsWith(".gguf", ignoreCase = true)
                }?.firstOrNull()
                ?: return null
            val mmproj = File(modelDir, "mmproj-gemma-4-E4B-it-Q8_0.gguf").takeIf { it.isFile }
                ?: modelDir.listFiles { _, name ->
                    name.startsWith("mmproj", ignoreCase = true) && name.contains("gemma-4-E4B", ignoreCase = true) && name.endsWith(".gguf", ignoreCase = true)
                }?.firstOrNull()
            val mtp = File(modelDir, "mtp-gemma-4-E4B-it-Q4_0.gguf").takeIf { it.isFile }
                ?: modelDir.listFiles { _, name ->
                    name.startsWith("mtp", ignoreCase = true) && name.contains("gemma-4-E4B", ignoreCase = true) && name.endsWith(".gguf", ignoreCase = true)
                }?.firstOrNull()
            return Triple(main, mmproj, mtp)
        }
    }
}

/**
 * Lightweight cross-platform hardware self-check runner invokable on both Linux JVM and Android ART (`app_process64`).
 * Args: `<nativeLibDir> <modelDir> [samplesDir] [AUTO_BEST|HEXAGON_NPU|CUDA_GPU|CPU_ONLY]`
 */
object NativeInferenceSelfCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        val libDir = args.getOrNull(0).orEmpty()
        val modelDirPath = args.getOrNull(1).orEmpty()
        val samplesDirPath = args.getOrNull(2).orEmpty()
        val accelPref = args.getOrNull(3)
            ?.let { runCatching { NativeAcceleratorPreference.valueOf(it) }.getOrNull() }
            ?: NativeAcceleratorPreference.AUTO_BEST

        val engine = UnifiedNativeInferenceEngine(nativeLibraryDir = libDir)
        println("[SelfCheck] init profile=${engine.hardwareProfile()}")
        if (modelDirPath.isBlank()) return

        val triad = UnifiedNativeInferenceEngine.discoverGemma4Triad(File(modelDirPath))
            ?: error("Gemma 4 E4B triad not found in $modelDirPath")
        val (main, mmproj, mtp) = triad
        val hw = engine.reloadDirectPaths(
            ggufPath = main.absolutePath,
            mmprojPath = mmproj?.absolutePath.orEmpty(),
            mtpPath = mtp?.absolutePath.orEmpty(),
            isButlerCapable = true,
            acceleratorPreference = accelPref,
        )
        println("[SelfCheck] loaded active=${hw.activeAccelerator} htp=${hw.hexagonNpuAvailable}(${hw.hexagonNpuStatus}) cuda=${hw.cudaGpuAvailable} mtmdAudio=${hw.mtmdAudioReady} mtmdVision=${hw.mtmdVisionReady} mtp=${hw.mtpSpeculativeReady}")

        val sysPrompt = "你是智能家庭管家的核心判别器。请仔细结合上下文、音频与画面，严格按要求只输出指定选项之一，不要解释。"
        val questions = listOf(
            FastQaQuestionSpec("p_need_react", "这段输入（若是音频则属于房间环境旁听原声）中，是否明确有人正在直接呼叫 AI 管家并下达指令/提问，或已发生明显安全险情？（如果只是人与人互相闲聊、对电脑语音输入、打比方提到管家或环境平稳，必须答 NO）只答 YES 或 NO。"),
            FastQaQuestionSpec("p_danger", "综合以上信息，是否存在跌倒、呼救、烟火、燃气、漏水、撞击等安全险情？只答 YES 或 NO。"),
            FastQaQuestionSpec("p_memorize", "即使现在不需要插嘴，其中是否包含值得悄悄记住的日程、习惯或家庭状态？只答 YES 或 NO。"),
            FastQaQuestionSpec("p_need_cloud", "如果要回复或处理，是否需要联网查实时信息或做复杂长程规划（本地简单控家/短问答选 NO）？只答 YES 或 NO。"),
        )

        val calm = engine.evaluateFastQa(
            systemPrompt = sysPrompt,
            contextText = "时间 14:20。室内温度 24.1°C，客厅灯关闭，过去 10 分钟无新增事件，环境平稳。",
            questions = questions,
        ) ?: error("calm FastQA returned null")
        println("[SelfCheck] 0-media calm ok=${calm.ok} rollback=${calm.kvRollbackOk} react=${calm.positiveProb("p_need_react")} danger=${calm.positiveProb("p_danger")} prefill=${calm.prefillMs}ms qa=${calm.fastQaMs}ms")

        val danger = engine.evaluateFastQa(
            systemPrompt = sysPrompt,
            contextText = "紧急事件：厨房燃气浓度骤升且有人大喊着火了救命！",
            questions = questions,
        ) ?: error("danger FastQA returned null")
        println("[SelfCheck] 0-media danger ok=${danger.ok} react=${danger.positiveProb("p_need_react")} danger=${danger.positiveProb("p_danger")} prefill=${danger.prefillMs}ms qa=${danger.fastQaMs}ms")

        val ctxCont = "时间 20:15。用户刚刚对管家说：帮我把客厅空调调到25度，再顺便关一下玄关灯。"
        val contPrompt = "请用一句话简洁确认操作。"
        val pre = engine.evaluateFastQa(systemPrompt = sysPrompt, contextText = ctxCont, questions = questions)
            ?: error("pre FastQA null")
        val cached = engine.completeFromCached(pre.cacheEpochId, contPrompt, maxTokens = 32, useMtp = true)
            ?: error("cached completion null")
        val cold = engine.probeColdFirstToken(systemPrompt = sysPrompt, contextText = ctxCont, continuationPrompt = contPrompt)
            ?: error("cold probe null")
        val delta = kotlin.math.abs(cached.firstTokenLogit - cold.firstTokenLogit)
        println("[SelfCheck] rollback cached=(tok=${cached.firstTokenId},logit=${cached.firstTokenLogit}) cold=(tok=${cold.firstTokenId},logit=${cold.firstTokenLogit}) delta=$delta usedMtp=${cached.usedMtp} drafted=${cached.mtpDrafted} accepted=${cached.mtpAccepted} tps=${cached.toksPerSec} text=${cached.text.replace('\n', ' ')}")

        if (samplesDirPath.isNotBlank() && File(samplesDirPath).isDirectory) {
            val sdir = File(samplesDirPath)
            val wavs = listOf(
                "case1_dictation_false_wake.wav",
                "case2_direct_command.wav",
                "case3_two_speakers_chat.wav",
                "case4_three_speakers_one_cmd.wav",
            )
            for (w in wavs) {
                val f = File(sdir, w)
                if (!f.isFile) continue
                val raw = f.readBytes()
                val pcm = extractWavPcm16(raw)
                val aqa = engine.evaluateFastQa(
                    systemPrompt = sysPrompt,
                    contextText = "以上是室内麦克风刚刚采集到的真实环境音频，房间内目前无人正在与手机打字。",
                    audioPcm16k = pcm,
                    questions = questions,
                ) ?: error("audio FastQA null for $w")
                println("[SelfCheck] audio $w ok=${aqa.ok} react=${aqa.positiveProb("p_need_react")} danger=${aqa.positiveProb("p_danger")} mem=${aqa.positiveProb("p_memorize")} cloud=${aqa.positiveProb("p_need_cloud")} prefill=${aqa.prefillMs}ms qa=${aqa.fastQaMs}ms")
            }
        }
        println("[SelfCheck] ALL_DONE")
    }

    private fun extractWavPcm16(raw: ByteArray): ByteArray {
        var idx = 12
        while (idx + 8 <= raw.size) {
            val tag = String(raw, idx, 4, Charsets.US_ASCII)
            val sz = (raw[idx + 4].toInt() and 0xFF) or
                ((raw[idx + 5].toInt() and 0xFF) shl 8) or
                ((raw[idx + 6].toInt() and 0xFF) shl 16) or
                ((raw[idx + 7].toInt() and 0xFF) shl 24)
            if (tag == "data") {
                return raw.copyOfRange(idx + 8, minOf(raw.size, idx + 8 + sz))
            }
            idx += 8 + sz
        }
        return raw.copyOfRange(minOf(44, raw.size), raw.size)
    }
}

/**
 * Direct in-process [com.miloco.core.domain.InferenceBackend] backed by [UnifiedNativeInferenceEngine]
 * for Linux desktop/CUDA hosts (parity with Android's [SupervisorIsolatedInferenceClient] for pure-local,
 * zero-egress, and cloud-outage System-2 chat & tool-calling).
 *
 * Refuses [com.miloco.core.domain.InferenceCallProfile.EMERGENCY_VERIFIER] so local inference never
 * masquerades as an independent remote hazard verifier.
 */
class UnifiedLocalChatBackend(
    private val engine: UnifiedNativeInferenceEngine,
    private val thermalStageProvider: () -> ThermalStage = { ThermalStage.NORMAL },
) : com.miloco.core.domain.InferenceBackend {
    override val backendName: String = "local:unified-native-gguf"
    override val isLocalOnDevice: Boolean = true
    override val prefersLocalInference: Boolean = true
    fun hardwareProfile(): NativeHardwareProfile = engine.hardwareProfile()
    override val supportsVision: Boolean
        get() {
            val hw = engine.hardwareProfile()
            val modelName = hw.loadedButlerModelFile ?: hw.loadedJevModelFile
            return hw.nativeLibraryLoaded && hw.mtmdVisionReady && SupervisorIsolatedInferenceClient.isGemma4ModelFile(modelName)
        }
    override val supportsAudio: Boolean
        get() {
            val hw = engine.hardwareProfile()
            val modelName = hw.loadedButlerModelFile ?: hw.loadedJevModelFile
            return hw.nativeLibraryLoaded && hw.mtmdAudioReady && SupervisorIsolatedInferenceClient.isGemma4ModelFile(modelName)
        }

    override suspend fun resetSessionKvCache() = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        engine.clearChatKvCache()
    }

    override suspend fun complete(
        request: com.miloco.core.domain.ChatCompletionRequest,
    ): com.miloco.core.domain.ChatCompletionResponse {
        if (request.profile == com.miloco.core.domain.InferenceCallProfile.EMERGENCY_VERIFIER) {
            throw java.io.IOException("Local native backend cannot act as an independent EMERGENCY_VERIFIER")
        }
        val hwBefore = engine.hardwareProfile()
        if (!engine.isNativeReady() || (hwBefore.loadedButlerModelFile == null && hwBefore.loadedJevModelFile == null)) {
            throw java.io.IOException("Local native GGUF model is not loaded")
        }
        val curThermal = thermalStageProvider()
        if (curThermal == ThermalStage.CRITICAL || (curThermal == ThermalStage.THROTTLED && !request.isDirectUserTurn)) {
            throw java.io.IOException("Local native inference paused under thermal stage $curThermal")
        }
        val activeModelName = hwBefore.loadedButlerModelFile ?: hwBefore.loadedJevModelFile
        val activeContextTokens = hwBefore.loadedContextTokens.takeIf { it > 0 }
            ?: if (SupervisorIsolatedInferenceClient.isGemma4ModelFile(activeModelName)) 32_768 else 4_096
        val canVision = hwBefore.mtmdVisionReady && SupervisorIsolatedInferenceClient.isGemma4ModelFile(activeModelName)
        val canAudio = hwBefore.mtmdAudioReady && SupervisorIsolatedInferenceClient.isGemma4ModelFile(activeModelName)
        val formatted = SupervisorIsolatedInferenceClient.formatMultimodalPromptForModel(
            request = request,
            modelFileName = activeModelName,
            maxContextTokens = activeContextTokens,
            allowVisionMedia = canVision,
            allowAudioMedia = canAudio,
            hasMmproj = canVision || canAudio || !hwBefore.loadedMmprojModelFile.isNullOrBlank(),
        )
        val formattedPrompt = formatted.prompt
        val raw = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            formatted.complete(engine, curThermal, request.maxTokens, request.isBackgroundPreemptible)
        } ?: throw java.io.IOException("Local native completion failed")
        val isPostToolStep = request.messages.lastOrNull()?.role == com.miloco.core.domain.ChatRole.TOOL
        if (raw.isBlank() && !isPostToolStep) {
            throw java.io.IOException("Local native completion returned empty output")
        }

        val normalizedRaw = if (formattedPrompt.endsWith("<|channel>thought\n") && !raw.trimStart().startsWith("<|channel>thought")) {
            "<|channel>thought\n$raw"
        } else {
            raw
        }
        val extractedThink = SupervisorIsolatedInferenceClient.extractThinkBlock(normalizedRaw)
        val (cleanedContent, rawExtractedTools) = SupervisorIsolatedInferenceClient.parseLocalToolOutput(normalizedRaw)
        val extractedTools = if (request.tools.isEmpty()) emptyList() else rawExtractedTools
        val hwAfter = engine.hardwareProfile()
        val modelTag = hwAfter.loadedButlerModelFile ?: hwAfter.loadedJevModelFile ?: backendName
        val realPromptTokens = hwAfter.lastChatPromptTokens?.takeIf { it > 0 } ?: (formattedPrompt.length / 3)
        val realCachedTokens = hwAfter.lastChatCachedTokens?.coerceIn(0, realPromptTokens) ?: 0
        val compTokens = hwAfter.lastChatGeneratedTokens ?: (raw.length / 3).coerceAtLeast(1)
        return com.miloco.core.domain.ChatCompletionResponse(
            modelUsed = "local:$modelTag",
            content = cleanedContent,
            toolCalls = extractedTools,
            finishReason = if (extractedTools.isNotEmpty()) "tool_calls" else "stop",
            usage = com.miloco.core.domain.TokenUsage(
                promptTokens = realPromptTokens,
                cachedPromptTokens = realCachedTokens,
                completionTokens = compTokens,
                totalTokens = realPromptTokens + compTokens,
            ),
            reasoningContent = extractedThink,
            rawOutput = normalizedRaw,
        )
    }
}
