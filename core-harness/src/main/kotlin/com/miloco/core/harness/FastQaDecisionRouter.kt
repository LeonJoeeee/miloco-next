package com.miloco.core.harness

import com.miloco.core.domain.ChatAudioAttachment
import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.DecisionRoute
import com.miloco.core.domain.DecisionTrace
import com.miloco.core.domain.DecisionVector
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.MemoryCategory
import com.miloco.core.domain.ThermalStage
import com.miloco.core.domain.TimestampedCameraFrame
import com.miloco.core.domain.TokenUsage
import com.miloco.core.fusion.AdaptiveAcousticGate
import com.miloco.core.inference.CachedCompletionResult
import com.miloco.core.inference.FastQaEvaluationResult
import com.miloco.core.inference.FastQaQuestionSpec
import com.miloco.core.inference.NativeHardwareProfile
import com.miloco.core.inference.OrderedMediaItem
import com.miloco.core.inference.SupervisorIsolatedInferenceClient
import com.miloco.core.inference.UnifiedNativeInferenceEngine
import com.miloco.core.storage.VolatileSessionAudioCache
import java.util.ArrayDeque
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class SilentObservation(
    val summary: String = "",
    val category: String = "GENERAL",
    val subjectName: String? = null,
    val ttlDays: Int = 14,
    val discard: Boolean = false,
) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private val smallTalk = Regex(
            """(?:嗯+|哦+|哈+|好(?:的|啊|吧)?|行|明白(?:了)?|收到了?|谢谢(?:你)?|不客气|你好|再见|早安|晚安|随便聊聊|(?:家人|住户)?(?:正在|在|日常|普通)?(?:闲聊|寒暄|打招呼)(?:了几句)?|(?:无|暂无|没有)(?:(?:值得|需要)(?:记录|记住)的)?(?:内容|信息|事项)?|TRANSIENT|null|discard)""",
            RegexOption.IGNORE_CASE,
        )
        private val punctuation = Regex("""[\s，,。.!！?？;；~～]+""")

        fun parse(raw: String): SilentObservation? {
            val text = raw.trim()
            val obj = firstJsonObject(text)
            val note = when {
                obj != null -> runCatching { json.decodeFromString<SilentObservation>(obj) }.getOrNull() ?: return null
                text.startsWith("{") || text.startsWith("[") || text.startsWith("```") -> return null
                else -> SilentObservation(summary = text)
            }
            val summary = note.summary.trim().trim('"', '“', '”').trim()
            if (note.discard || note.category.trim().equals("TRANSIENT", true)) return null
            if (summary.split(punctuation).filter(String::isNotEmpty).all(smallTalk::matches)) return null
            val category = MemoryCategory.entries.find { it.name == note.category.trim().uppercase() && it != MemoryCategory.EPISODE_ARCHIVE }
            return note.copy(summary = summary.take(60), category = category?.name ?: "GENERAL",
                subjectName = note.subjectName?.trim()?.takeUnless { it.isEmpty() || it == "null" }, ttlDays = note.ttlDays.coerceIn(1, 30))
        }
    }
}

/**
 * Unified local FastQA + Shared-KV continuation executor shared identically across:
 * - Linux `:server-host` (in-process [DirectFastQaExecutor] over [UnifiedNativeInferenceEngine])
 * - Android `:app` (cross-process [IsolatedFastQaExecutor] over [SupervisorIsolatedInferenceClient])
 */
interface FastQaExecutor {
    suspend fun resetNativeCache() = Unit
    fun isAvailable(): Boolean
    fun isAvailableForAudio(): Boolean = isAvailable()
    suspend fun refreshAvailability(allowThrottled: Boolean = false): Boolean =
        if (allowThrottled) isAvailableForAudio() else isAvailable()
    fun hardwareProfile(): NativeHardwareProfile?
    suspend fun evaluateFastQa(
        systemPrompt: String,
        contextText: String,
        imageJpegs: List<ByteArray> = emptyList(),
        audioPcm16k: ByteArray? = null,
        questions: List<FastQaQuestionSpec>,
    ): FastQaEvaluationResult?

    suspend fun evaluateFastQaOrdered(
        systemPrompt: String,
        contextText: String,
        mediaItems: List<OrderedMediaItem>,
        questions: List<FastQaQuestionSpec>,
    ): FastQaEvaluationResult? {
        val imgs = mediaItems.filter { it.type == OrderedMediaItem.IMAGE }.map { it.bytes }
        val aud = mediaItems.lastOrNull { it.type == OrderedMediaItem.AUDIO }?.bytes
        return evaluateFastQa(systemPrompt, contextText, imgs, aud, questions)
    }

    suspend fun completeFromCached(
        expectedCacheEpochId: Long,
        continuationPrompt: String,
        maxTokens: Int = 256,
        useMtp: Boolean = true,
    ): CachedCompletionResult?

    suspend fun completeLocal(request: ChatCompletionRequest): ChatCompletionResponse?
}

/**
 * Exposes the local on-device [FastQaExecutor] (Gemma 4 E4B) as a standard [InferenceBackend]
 * so background ambient distillation and local Dreaming fallback remain available even when
 * the host's primary System-2 brain is configured to Cloud (`ResilientLlmRouter`).
 */
class FastQaLocalInferenceBackend(
    private val executor: FastQaExecutor,
) : InferenceBackend {
    override val backendName: String = "local:fastqa-executor"
    override val isLocalOnDevice: Boolean = true
    override val prefersLocalInference: Boolean = true
    override val supportsVision: Boolean
        get() {
            val hw = executor.hardwareProfile() ?: return false
            val modelName = hw.loadedButlerModelFile ?: hw.loadedJevModelFile
            return hw.nativeLibraryLoaded && hw.mtmdVisionReady && SupervisorIsolatedInferenceClient.isGemma4ModelFile(modelName)
        }
    override val supportsAudio: Boolean
        get() {
            val hw = executor.hardwareProfile() ?: return false
            val modelName = hw.loadedButlerModelFile ?: hw.loadedJevModelFile
            return hw.nativeLibraryLoaded && hw.mtmdAudioReady && SupervisorIsolatedInferenceClient.isGemma4ModelFile(modelName)
        }

    override suspend fun resetSessionKvCache() = executor.resetNativeCache()

    override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse =
        executor.completeLocal(request)
            ?: throw java.io.IOException("Local FastQA executor completion unavailable or preempted")
}

class DirectFastQaExecutor(
    private val engine: UnifiedNativeInferenceEngine,
    private val thermalStageProvider: () -> ThermalStage = { ThermalStage.NORMAL },
) : FastQaExecutor {
    override suspend fun resetNativeCache() = withContext(Dispatchers.IO) { engine.clearChatKvCache() }

    override fun isAvailable(): Boolean {
        val hw = engine.hardwareProfile()
        return hw.nativeLibraryLoaded &&
            thermalStageProvider() == ThermalStage.NORMAL &&
            (!hw.loadedButlerModelFile.isNullOrBlank() || !hw.loadedJevModelFile.isNullOrBlank())
    }

    override fun isAvailableForAudio(): Boolean {
        val hw = engine.hardwareProfile()
        return hw.nativeLibraryLoaded &&
            thermalStageProvider() != ThermalStage.CRITICAL &&
            (!hw.loadedButlerModelFile.isNullOrBlank() || !hw.loadedJevModelFile.isNullOrBlank())
    }

    override fun hardwareProfile(): NativeHardwareProfile = engine.hardwareProfile()

    override suspend fun evaluateFastQa(
        systemPrompt: String,
        contextText: String,
        imageJpegs: List<ByteArray>,
        audioPcm16k: ByteArray?,
        questions: List<FastQaQuestionSpec>,
    ): FastQaEvaluationResult? = withContext(Dispatchers.IO) {
        engine.evaluateFastQa(
            systemPrompt = systemPrompt,
            contextText = contextText,
            imageJpegs = imageJpegs,
            audioPcm16k = audioPcm16k,
            questions = questions,
            thermalStage = thermalStageProvider(),
        )
    }

    override suspend fun evaluateFastQaOrdered(
        systemPrompt: String,
        contextText: String,
        mediaItems: List<OrderedMediaItem>,
        questions: List<FastQaQuestionSpec>,
    ): FastQaEvaluationResult? = withContext(Dispatchers.IO) {
        engine.evaluateFastQaOrdered(
            systemPrompt = systemPrompt,
            contextText = contextText,
            mediaItems = mediaItems,
            questions = questions,
            thermalStage = thermalStageProvider(),
        )
    }

    override suspend fun completeFromCached(
        expectedCacheEpochId: Long,
        continuationPrompt: String,
        maxTokens: Int,
        useMtp: Boolean,
    ): CachedCompletionResult? = withContext(Dispatchers.IO) {
        engine.completeFromCached(
            expectedCacheEpochId = expectedCacheEpochId,
            continuationPrompt = continuationPrompt,
            maxTokens = maxTokens,
            useMtp = useMtp,
            thermalStage = thermalStageProvider(),
        )
    }

    override suspend fun completeLocal(request: ChatCompletionRequest): ChatCompletionResponse? = withContext(Dispatchers.IO) {
        val stage = thermalStageProvider()
        if (stage == ThermalStage.CRITICAL || (stage == ThermalStage.THROTTLED && !request.isDirectUserTurn)) {
            return@withContext null
        }
        val hw = engine.hardwareProfile()
        val modelFile = hw.loadedButlerModelFile ?: hw.loadedJevModelFile ?: return@withContext null
        val ctxTokens = hw.loadedContextTokens.takeIf { it > 0 } ?: 4_096
        val canVision = hw.mtmdVisionReady && SupervisorIsolatedInferenceClient.isGemma4ModelFile(modelFile)
        val canAudio = hw.mtmdAudioReady && SupervisorIsolatedInferenceClient.isGemma4ModelFile(modelFile)
        val formatted = runCatching {
            SupervisorIsolatedInferenceClient.formatMultimodalPromptForModel(
                request = request,
                modelFileName = modelFile,
                maxContextTokens = ctxTokens,
                allowVisionMedia = canVision,
                allowAudioMedia = canAudio,
                hasMmproj = canVision || canAudio || !hw.loadedMmprojModelFile.isNullOrBlank(),
            )
        }.getOrNull() ?: return@withContext null
        val prompt = formatted.prompt
        val raw = formatted.complete(engine, stage, request.maxTokens, request.isBackgroundPreemptible) ?: return@withContext null
        val hwAfter = engine.hardwareProfile()
        val think = SupervisorIsolatedInferenceClient.extractThinkBlock(raw)
        val (cleaned, tools) = SupervisorIsolatedInferenceClient.parseLocalToolOutput(raw)
        val promptToks = hwAfter.lastChatPromptTokens?.takeIf { it > 0 } ?: (prompt.length / 3)
        val cachedToks = hwAfter.lastChatCachedTokens?.coerceIn(0, promptToks) ?: 0
        val compToks = hwAfter.lastChatGeneratedTokens ?: (raw.length / 3).coerceAtLeast(1)
        ChatCompletionResponse(
            modelUsed = "local:$modelFile",
            content = cleaned,
            toolCalls = tools,
            finishReason = if (tools.isNotEmpty()) "tool_calls" else "stop",
            usage = TokenUsage(
                promptTokens = promptToks,
                cachedPromptTokens = cachedToks,
                completionTokens = compToks,
                totalTokens = promptToks + compToks,
            ),
            reasoningContent = think,
            rawOutput = raw,
        )
    }
}

class IsolatedFastQaExecutor(
    private val client: SupervisorIsolatedInferenceClient,
    private val thermalStageProvider: () -> ThermalStage = { ThermalStage.NORMAL },
) : FastQaExecutor {
    override suspend fun resetNativeCache() = client.clearChatKvCache()

    override fun isAvailable(): Boolean =
        thermalStageProvider() == ThermalStage.NORMAL && client.isLocalModelLoaded()

    override fun isAvailableForAudio(): Boolean =
        thermalStageProvider() != ThermalStage.CRITICAL && client.isLocalModelLoaded()

    override suspend fun refreshAvailability(allowThrottled: Boolean): Boolean {
        val ready = if (allowThrottled) isAvailableForAudio() else isAvailable()
        if (ready) return true
        val stage = thermalStageProvider()
        val thermalOk = if (allowThrottled) stage != ThermalStage.CRITICAL else stage == ThermalStage.NORMAL
        if (!thermalOk) return false
        runCatching { client.pingWorker() }
        return if (allowThrottled) isAvailableForAudio() else isAvailable()
    }

    override fun hardwareProfile(): NativeHardwareProfile? = client.latestHardwareProfile()

    override suspend fun evaluateFastQa(
        systemPrompt: String,
        contextText: String,
        imageJpegs: List<ByteArray>,
        audioPcm16k: ByteArray?,
        questions: List<FastQaQuestionSpec>,
    ): FastQaEvaluationResult? = client.evaluateFastQa(
        systemPrompt = systemPrompt,
        contextText = contextText,
        imageJpegs = imageJpegs,
        audioPcm16k = audioPcm16k,
        questions = questions,
    )

    override suspend fun evaluateFastQaOrdered(
        systemPrompt: String,
        contextText: String,
        mediaItems: List<OrderedMediaItem>,
        questions: List<FastQaQuestionSpec>,
    ): FastQaEvaluationResult? = client.evaluateFastQaOrdered(
        systemPrompt = systemPrompt,
        contextText = contextText,
        mediaItems = mediaItems,
        questions = questions,
    )

    override suspend fun completeFromCached(
        expectedCacheEpochId: Long,
        continuationPrompt: String,
        maxTokens: Int,
        useMtp: Boolean,
    ): CachedCompletionResult? = client.completeFromCached(
        expectedCacheEpochId = expectedCacheEpochId,
        continuationPrompt = continuationPrompt,
        maxTokens = maxTokens,
        useMtp = useMtp,
    )

    override suspend fun completeLocal(request: ChatCompletionRequest): ChatCompletionResponse? =
        runCatching { client.complete(request) }.getOrNull()
}

data class FastQaInputBundle(
    val contextText: String,
    val roomId: String? = null,
    val roomName: String? = null,
    val sourceChannel: String = "AMBIENT_AUDIO",
    val imageJpegs: List<ByteArray> = emptyList(),
    /** Optional compressed <=256px reference portraits `(memberId to memberName, jpegBytes)` — max 4 on demand! */
    val memberReferences: List<Triple<String, String, ByteArray>> = emptyList(),
    val audioPcm16k: ByteArray? = null,
    val audioCapturedAtMs: Long? = null,
    val audioAlreadyNormalized: Boolean = false,
    val hasPhysicalHardAlarm: Boolean = false,
    val roomHasAuthorizedCamera: Boolean = false,
    val inFollowUpWindow: Boolean = false,
    /** Concrete recent Butler utterance in this room when an open follow-up window is active. */
    val activeFollowUpPrompt: String? = null,
    val activeFollowUpExpectsReply: Boolean = false,
    /** Compact same-room live device & climate readings (~30-60 tokens) so FastQA sees TV/light/AC state. */
    val roomLiveStateText: String? = null,
    val isDirectUser: Boolean = false,
)

data class FastQaRoutingOutcome(
    val trace: DecisionTrace,
    val evaluation: FastQaEvaluationResult?,
    val effectiveImages: List<ByteArray>,
    val pulledOnDemandFrame: ByteArray? = null,
    val pulledOnDemandFrameCapturedAtMs: Long? = null,
    val inferenceFailed: Boolean = false,
    val audioDroppedUnsupported: Boolean = false,
)

/**
 * Unified Miloco v6 `FastQA`（「快问快答」/ Decisions / System-1）Hub:
 * - Single Prefill on `(butlerSeq, latestSeq]` + `0..N` images + `0..1` 16kHz PCM audio;
 * - Dynamically mounts universal probes (`p_need_react`, `p_danger`, `p_memorize`, `p_sensitive`, `p_need_cloud`),
 *   vision add-on probes (`people_count`, `p_sleeping`, `p_ok_to_voice_interrupt`, on-demand `member_present[]`),
 *   audio-only add-on (`p_need_vision`), and follow-up probe (`p_continuation`);
 * - Never lets semantic `p_danger` bypass `RiskRouter` independent verification (only physical hardware hard alarms
 *   enter `HARD_SAFETY_FAST_TRACK`);
 * - Supports dual-mode cloud audio (`CLOUD_NATIVE_AUDIO` vs fast cached-KV `CLOUD_LOCAL_HANDOFF`) and preserves
 *   cloud-only `USER_DIRECT` zero regression when no local GGUF is installed!
 */
class FastQaDecisionRouter(
    val executor: FastQaExecutor,
) {
    private val recentTracesRing = ArrayDeque<DecisionTrace>(MAX_RECENT_TRACES + 1)

    suspend fun resetNativeCache() = executor.resetNativeCache()

    fun isAvailable(): Boolean = executor.isAvailable()

    fun isAvailableForAudio(): Boolean = executor.isAvailableForAudio()

    fun hardwareProfile(): NativeHardwareProfile? = executor.hardwareProfile()

    fun recentTraces(limit: Int = 30): List<DecisionTrace> = synchronized(recentTracesRing) {
        recentTracesRing.toList().takeLast(limit.coerceIn(1, MAX_RECENT_TRACES)).asReversed()
    }

    /**
     * Pure on-device multimodal visual inspection using the already-loaded local `Gemma 4 E4B + mmproj`
     * engine (zero cloud egress, safe even under `zeroEgress = true`).
     */
    suspend fun describeLocalImage(
        jpegBytes: ByteArray,
        cameraLabel: String,
        userQuestion: String? = null,
    ): String? {
        if (!executor.isAvailable()) return null
        if (executor.hardwareProfile()?.mtmdVisionReady != true) return null
        val eval = executor.evaluateFastQa(
            systemPrompt = "你是 Miloco 本地多模态视觉助手，请仅依据画面客观描述所见内容，切勿编造。",
            contextText = "以上是「$cameraLabel」刚刚抓拍的本地实时画面。",
            imageJpegs = listOf(jpegBytes),
            questions = listOf(
                FastQaQuestionSpec(
                    id = "has_person",
                    prompt = "画面里能看到人吗？只回答 YES 或 NO。",
                    options = listOf("YES", "NO"),
                ),
            ),
        ) ?: return null
        if (!eval.ok || eval.cacheEpochId <= 0L) return null
        val qHint = userQuestion?.trim()?.take(80)?.takeIf { it.isNotEmpty() }
            ?.let { "重点回答住户的问题：「$it」。" }.orEmpty()
        val comp = executor.completeFromCached(
            expectedCacheEpochId = eval.cacheEpochId,
            continuationPrompt = "请用简洁客观的中文描述「$cameraLabel」画面中实际看到的人物、灯光、门窗和环境细节（不超过 80 字，未看到的绝不猜测）。$qHint",
            maxTokens = 140,
            useMtp = true,
        ) ?: return null
        if (!comp.ok) return null
        val (cleaned, _) = SupervisorIsolatedInferenceClient.parseLocalToolOutput(comp.text)
        return cleaned.trim().takeIf { it.isNotEmpty() }
    }

    fun recordTrace(trace: DecisionTrace) {
        synchronized(recentTracesRing) {
            // Upsert by traceId so post-decode updates (decodeMs / MTP / RiskRouter verdict) replace the pre-decode trace cleanly!
            val it = recentTracesRing.iterator()
            while (it.hasNext()) {
                if (it.next().traceId == trace.traceId) {
                    it.remove()
                }
            }
            while (recentTracesRing.size >= MAX_RECENT_TRACES) {
                recentTracesRing.pollFirst()
            }
            recentTracesRing.addLast(trace)
        }
    }

    suspend fun evaluateAndRoute(
        input: FastQaInputBundle,
        egressPolicy: EgressPolicy = EgressPolicy(),
        cloudSupportsAudio: Boolean = false,
        onDemandFramePuller: (suspend (roomId: String?) -> ByteArray?)? = null,
        onDemandTimestampedFramePuller: (suspend (roomId: String?) -> TimestampedCameraFrame?)? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): FastQaRoutingOutcome {
        val traceId = "dec_${nowMs}_${UUID.randomUUID().toString().take(6)}"
        val hasAudio = input.audioPcm16k != null && input.audioPcm16k.size >= 2

        // 1. Physical hard safety alarm ALWAYS takes 0ms fast-track (`p_danger = 1.0`)!
        if (input.hasPhysicalHardAlarm) {
            val vec = DecisionVector(
                pNeedReact = 1.0f,
                pDanger = 1.0f,
                pMemorize = 1.0f,
                pSensitive = 1.0f,
                pNeedCloud = 0.0f,
                physicalHardAlarm = true,
            )
            val trace = DecisionTrace(
                traceId = traceId,
                timestampMs = nowMs,
                roomId = input.roomId,
                sourceChannel = input.sourceChannel,
                accelerator = hardwareProfile()?.activeAccelerator.orEmpty(),
                route = DecisionRoute.HARD_SAFETY_FAST_TRACK,
                vector = vec,
                mediaCount = input.imageJpegs.size + if (hasAudio) 1 else 0,
                hasAudio = hasAudio,
                hasVision = input.imageJpegs.isNotEmpty(),
                note = "物理烟感/燃气/水浸硬安防信号 0ms 直通紧急快轨",
            )
            recordTrace(trace)
            return FastQaRoutingOutcome(trace = trace, evaluation = null, effectiveImages = input.imageJpegs)
        }

        // 2. Cloud-only fallback (no local GGUF loaded or thermal throttled) -> zero regression for USER_DIRECT!
        val executorAvailable = if (hasAudio || input.isDirectUser) {
            executor.isAvailableForAudio()
        } else {
            executor.isAvailable()
        }
        if (!executorAvailable) {
            val route = if (input.isDirectUser) DecisionRoute.CLOUD_ONLY_DIRECT else DecisionRoute.SILENT_NO_OP
            val vec = DecisionVector(
                pNeedReact = if (input.isDirectUser) 1.0f else 0.0f,
                pNeedCloud = if (input.isDirectUser) 1.0f else 0.0f,
            )
            val trace = DecisionTrace(
                traceId = traceId,
                timestampMs = nowMs,
                roomId = input.roomId,
                sourceChannel = input.sourceChannel,
                accelerator = hardwareProfile()?.activeAccelerator ?: "cloud-only",
                route = route,
                vector = vec,
                mediaCount = input.imageJpegs.size + if (hasAudio) 1 else 0,
                hasAudio = hasAudio,
                hasVision = input.imageJpegs.isNotEmpty(),
                note = if (input.isDirectUser) "未加载本地 GGUF 模型或温控暂停，主动对话直通云端" else "本地模型未就绪，跳过环境 FastQA",
            )
            recordTrace(trace)
            return FastQaRoutingOutcome(trace = trace, evaluation = null, effectiveImages = input.imageJpegs)
        }

        // 3. Filter images/audio according to loaded projector capabilities
        val hw = hardwareProfile()
        val canUseVision = hw?.mtmdVisionReady == true
        val canUseAudio = hw?.mtmdAudioReady == true
        val boundedRefs = if (canUseVision) input.memberReferences.take(MAX_MEMBER_REFERENCES) else emptyList()
        var currentImages = if (canUseVision) input.imageJpegs else emptyList()
        val effectiveAudio = if (canUseAudio && hasAudio) {
            if (input.audioAlreadyNormalized) input.audioPcm16k!! else AdaptiveAcousticGate.normalizePcm16(input.audioPcm16k!!)
        } else {
            null
        }
        if (hasAudio && !canUseAudio && currentImages.isEmpty() && !input.isDirectUser) {
            val trace = DecisionTrace(
                traceId = traceId,
                timestampMs = nowMs,
                roomId = input.roomId,
                sourceChannel = input.sourceChannel,
                accelerator = hw?.activeAccelerator.orEmpty(),
                route = DecisionRoute.SILENT_NO_OP,
                vector = DecisionVector(pNeedReact = 0f, pNeedCloud = 0f),
                mediaCount = 0,
                hasAudio = false,
                hasVision = false,
                note = "本地音频多模态投影未就绪 (mtmdAudioReady=false)，跳过音频评估以保留现场原声",
            )
            recordTrace(trace)
            return FastQaRoutingOutcome(
                trace = trace,
                evaluation = null,
                effectiveImages = emptyList(),
                inferenceFailed = true,
                audioDroppedUnsupported = true,
            )
        }

        val roomLabel = input.roomName?.trim()?.takeIf { it.isNotEmpty() } ?: input.roomId?.trim()?.takeIf { it.isNotEmpty() } ?: "房间"
        val allowCloudProbe = !egressPolicy.zeroEgress && egressPolicy.allowTextStateEgress
        val audioDurationSecsLabel = effectiveAudio?.let {
            val sec = ((it.size / 32.0) / 1000.0).coerceAtLeast(0.5)
            "%.1f秒".format(sec)
        }.orEmpty()
        fun buildOrderedMedia(
            sceneImgs: List<ByteArray>,
            sceneLabels: List<String>,
            refs: List<Triple<String, String, ByteArray>>,
            audioPcm: ByteArray?,
        ): List<OrderedMediaItem> = buildList {
            // Place AUDIO BEFORE IMAGE when both are present so Gemma 4's 280 visual tokens never
            // drown out ~50 acoustic tokens on real wake utterances while still allowing visual disambiguation.
            if (audioPcm != null && audioPcm.size >= 2) {
                add(
                    OrderedMediaItem.fromBytes(
                        OrderedMediaItem.AUDIO,
                        audioPcm,
                        label = "${roomLabel}麦克风刚录到的语音（$audioDurationSecsLabel）：",
                    ),
                )
            }
            sceneImgs.forEachIndexed { idx, bytes ->
                val lbl = sceneLabels.getOrNull(idx) ?: "${roomLabel}此刻摄像头画面："
                add(OrderedMediaItem.fromBytes(OrderedMediaItem.IMAGE, bytes, label = lbl))
            }
            refs.forEach { (_, name, bytes) ->
                add(OrderedMediaItem.fromBytes(OrderedMediaItem.IMAGE, bytes, label = "成员参考照（$name）："))
            }
        }

        val initialMedia = buildOrderedMedia(
            sceneImgs = currentImages,
            sceneLabels = currentImages.map { "${roomLabel}此刻摄像头画面：" },
            refs = if (currentImages.isNotEmpty() && effectiveAudio == null) boundedRefs else emptyList(),
            audioPcm = effectiveAudio,
        )
        var questions = buildQuestions(
            hasImages = currentImages.isNotEmpty(),
            hasAudio = effectiveAudio != null,
            memberRefs = if (currentImages.isNotEmpty() && effectiveAudio == null) boundedRefs else emptyList(),
            roomHasAuthorizedCamera = input.roomHasAuthorizedCamera && canUseVision,
            inFollowUpWindow = input.inFollowUpWindow,
            isDirectUser = input.isDirectUser,
            allowCloudProbe = allowCloudProbe,
        )
        var effectiveContext = buildAnnotatedContextText(
            rawContext = input.contextText,
            sceneImageCount = currentImages.size,
            memberRefs = if (currentImages.isNotEmpty() && effectiveAudio == null) boundedRefs else emptyList(),
            hasAudio = effectiveAudio != null,
            isDirectUser = input.isDirectUser,
            roomLabel = roomLabel,
            activeFollowUpPrompt = input.activeFollowUpPrompt?.takeIf { input.inFollowUpWindow },
            activeFollowUpExpectsReply = input.activeFollowUpExpectsReply,
            roomLiveStateText = input.roomLiveStateText,
            inlineOrderedMedia = true,
        )

        var eval = executor.evaluateFastQaOrdered(
            systemPrompt = FAST_QA_SYSTEM_PROMPT,
            contextText = effectiveContext,
            mediaItems = initialMedia,
            questions = questions,
        )
        if (eval == null || !eval.ok) {
            val fallbackRoute = if (input.isDirectUser) DecisionRoute.CLOUD_ONLY_DIRECT else DecisionRoute.SILENT_NO_OP
            val trace = DecisionTrace(
                traceId = traceId,
                timestampMs = nowMs,
                roomId = input.roomId,
                sourceChannel = input.sourceChannel,
                accelerator = hw?.activeAccelerator.orEmpty(),
                route = fallbackRoute,
                vector = DecisionVector(pNeedReact = if (input.isDirectUser) 1f else 0f, pNeedCloud = if (input.isDirectUser) 1f else 0f),
                mediaCount = initialMedia.size,
                hasAudio = effectiveAudio != null,
                hasVision = currentImages.isNotEmpty(),
                note = "FastQA 评估失败 (${eval?.error ?: "null"})，安全回退 $fallbackRoute",
            )
            recordTrace(trace)
            return FastQaRoutingOutcome(
                trace = trace,
                evaluation = eval,
                effectiveImages = currentImages,
                inferenceFailed = true,
            )
        }

        var vector = parseDecisionVector(
            eval,
            memberRefs = if (currentImages.isNotEmpty() && effectiveAudio == null) boundedRefs else emptyList(),
            hasPhysicalHardAlarm = false,
            isDirectUser = input.isDirectUser,
        )
        var pulledFrame: ByteArray? = null
        var pulledFrameCapturedAtMs: Long? = null
        var totalPrefillMs = eval.prefillMs
        var totalFastQaMs = eval.fastQaMs
        var maxWaves = eval.waves
        var maxSuffixTokens = eval.totalSuffixTokens
        var maxParallelProbes = eval.parallelProbesMax
        var combinedSerialFallbackReason = eval.serialFallbackReason
        var pass2VisionVetoed = false
        var pass2DiagnosticNote: String? = null

        val hasFramePuller = onDemandTimestampedFramePuller != null || onDemandFramePuller != null
        val wakeWordProb = eval.answers["p_wake_word"]?.takeIf { it.valid }?.positiveProb
        val rawCmdProb = eval.answers["p_need_react"]?.takeIf { it.valid }?.positiveProb ?: 0f
        val corroboratedWake = wakeWordProb != null &&
            (wakeWordProb >= THRESHOLD_NEED_REACT || (wakeWordProb >= THRESHOLD_WAKE_WORD_CORROBORATE && rawCmdProb >= 0.30f))
        // Trigger Pass-2 addressee vision veto ONLY when audio would wake (`>= THRESHOLD_NEED_REACT`) without wake-word corroboration.
        // Never allow Pass-2 vision to promote a below-threshold non-wake audio clip into a blind actuation!
        val inAddresseeGrayZone = !corroboratedWake &&
            vector.pNeedReact in THRESHOLD_NEED_REACT..THRESHOLD_GRAY_ZONE_HIGH
        val wantOnDemandVision = !input.isDirectUser &&
            effectiveAudio != null &&
            currentImages.isEmpty() &&
            input.roomHasAuthorizedCamera &&
            canUseVision &&
            hasFramePuller &&
            (vector.pDanger >= THRESHOLD_DANGER_CHECK || inAddresseeGrayZone)

        if (wantOnDemandVision) {
            val audioRefMs = input.audioCapturedAtMs ?: nowMs
            val pulled = runCatching {
                onDemandTimestampedFramePuller?.invoke(input.roomId)
                    ?: onDemandFramePuller?.invoke(input.roomId)?.takeIf { it.isNotEmpty() }?.let {
                        TimestampedCameraFrame(it, nowMs)
                    }
            }.getOrNull()
            if (pulled != null && pulled.jpegBytes.isNotEmpty()) {
                val frameDeltaMs = kotlin.math.abs(pulled.capturedAtMs - audioRefMs)
                if (frameDeltaMs > MAX_CONTEMPORANEOUS_FRAME_AGE_MS) {
                    pass2DiagnosticNote = "同期帧过期(${frameDeltaMs}ms>${MAX_CONTEMPORANEOUS_FRAME_AGE_MS}ms)，跳过视觉改判"
                } else {
                    val ageSec = (frameDeltaMs / 1000.0)
                    val ageLabel = if (ageSec < 0.5) "实时" else "${"%.1f".format(ageSec)}秒前"
                    val pass2Media = buildOrderedMedia(
                        sceneImgs = listOf(pulled.jpegBytes),
                        sceneLabels = listOf("${roomLabel}此刻摄像头画面（$ageLabel）："),
                        refs = emptyList(),
                        audioPcm = effectiveAudio,
                    )
                    val pass2Questions = buildGrayZoneVisionQuestions()
                    val pass2Context = buildAnnotatedContextText(
                        rawContext = input.contextText,
                        sceneImageCount = 1,
                        memberRefs = emptyList(),
                        hasAudio = true,
                        isDirectUser = false,
                        roomLabel = roomLabel,
                        activeFollowUpPrompt = input.activeFollowUpPrompt?.takeIf { input.inFollowUpWindow },
                        activeFollowUpExpectsReply = input.activeFollowUpExpectsReply,
                        roomLiveStateText = input.roomLiveStateText,
                        inlineOrderedMedia = true,
                    )
                    val reEval = executor.evaluateFastQaOrdered(
                        systemPrompt = FAST_QA_SYSTEM_PROMPT,
                        contextText = pass2Context,
                        mediaItems = pass2Media,
                        questions = pass2Questions,
                    )
                    if (reEval != null && reEval.ok) {
                        // Native Pass-2 already overwrote seq_id=0 and bumped cache_epoch_id; always advance
                        // eval & wave/token telemetry and merge any valid p_danger independently of p_need_react!
                        eval = reEval
                        totalPrefillMs += reEval.prefillMs
                        totalFastQaMs += reEval.fastQaMs
                        maxWaves = maxOf(maxWaves, reEval.waves)
                        maxSuffixTokens = maxOf(maxSuffixTokens, reEval.totalSuffixTokens)
                        maxParallelProbes = maxOf(maxParallelProbes, reEval.parallelProbesMax)
                        if (combinedSerialFallbackReason.isBlank() && reEval.serialFallbackReason.isNotBlank()) {
                            combinedSerialFallbackReason = reEval.serialFallbackReason
                        }
                        val prevVec = vector
                        val nextVec = parseDecisionVector(reEval, memberRefs = emptyList(), hasPhysicalHardAlarm = false)
                        val dangerAns = reEval.answers["p_danger"]
                        val mergedDanger = if (dangerAns != null && dangerAns.valid) {
                            maxOf(prevVec.pDanger, nextVec.pDanger)
                        } else {
                            prevVec.pDanger
                        }
                        val reactAns = reEval.answers["p_need_react"]
                        if (reactAns != null && reactAns.valid) {
                            currentImages = listOf(pulled.jpegBytes)
                            pulledFrame = pulled.jpegBytes
                            pulledFrameCapturedAtMs = pulled.capturedAtMs
                            pass2VisionVetoed = prevVec.pNeedReact >= THRESHOLD_NEED_REACT && nextVec.pNeedReact < THRESHOLD_NEED_REACT
                            val mergedReact = if (prevVec.pNeedReact < THRESHOLD_NEED_REACT) {
                                minOf(prevVec.pNeedReact, nextVec.pNeedReact)
                            } else {
                                nextVec.pNeedReact
                            }
                            vector = prevVec.copy(
                                pDanger = mergedDanger,
                                pNeedReact = mergedReact,
                            )
                        } else {
                            vector = prevVec.copy(pDanger = mergedDanger)
                            pass2DiagnosticNote = "同期视觉受话复判无效(invalid_answer)，已保留独立险情与最新缓存句柄"
                        }
                    } else {
                        pass2DiagnosticNote = "同期视觉复判失败(${reEval?.error ?: "null"})"
                    }
                }
            }
        }

        val route = decideRoute(
            vector = vector,
            hasAudio = effectiveAudio != null,
            isDirectUser = input.isDirectUser,
            egressPolicy = egressPolicy,
            cloudSupportsAudio = cloudSupportsAudio,
            inFollowUpWindow = input.inFollowUpWindow,
        )
        val cloudAudioMode = when (route) {
            DecisionRoute.CLOUD_NATIVE_AUDIO -> "native_input_audio"
            DecisionRoute.CLOUD_LOCAL_HANDOFF -> if (effectiveAudio != null) "local_gemma4_transcript_handoff" else "text_cloud_route"
            DecisionRoute.CLOUD_ONLY_DIRECT -> "cloud_only_direct"
            else -> null
        }

        val baseNote = buildRouteNote(route, vector, pulledFrame != null)
        val fullNote = buildString {
            append(baseNote)
            if (pass2VisionVetoed) append(" [同期画面撤销音频误放行]")
            if (!pass2DiagnosticNote.isNullOrBlank()) append(" [$pass2DiagnosticNote]")
        }
        val trace = DecisionTrace(
            traceId = traceId,
            timestampMs = nowMs,
            roomId = input.roomId,
            sourceChannel = input.sourceChannel,
            accelerator = eval.accelerator.ifBlank { hw?.activeAccelerator.orEmpty() },
            route = route,
            vector = vector,
            mediaCount = eval.mediaCount,
            hasAudio = effectiveAudio != null,
            hasVision = currentImages.isNotEmpty(),
            visionPulledOnDemand = pulledFrame != null,
            prefillMs = totalPrefillMs,
            fastQaMs = totalFastQaMs,
            waves = maxWaves,
            totalSuffixTokens = maxSuffixTokens,
            parallelProbesMax = maxParallelProbes,
            serialFallbackReason = combinedSerialFallbackReason,
            pass2VisionVetoed = pass2VisionVetoed,
            kvRollbackOk = eval.kvRollbackOk,
            cacheEpochId = eval.cacheEpochId,
            cloudAudioMode = cloudAudioMode,
            note = fullNote,
        )
        recordTrace(trace)
        return FastQaRoutingOutcome(
            trace = trace,
            evaluation = eval,
            effectiveImages = currentImages,
            pulledOnDemandFrame = pulledFrame,
            pulledOnDemandFrameCapturedAtMs = pulledFrameCapturedAtMs,
        )
    }

    /**
     * Ultra-fast text-only System-1 `Decisions` probe for direct turns (`TEXT_CHAT` / `VOICE_CHAT` / `BACKGROUND_WAKE`)
     * that bypass the ambient audio/vision scheduler: runs zero-generation YES/NO probes (`p_danger`, `p_sensitive`,
     * `p_need_think`, plus optional `p_need_vision`) on ONLY the short user message (~55 tokens, ~15ms GPU / ~150ms
     * mobile NPU, NEVER touches pinned `seq_id = 1` chat KV cache!) so Gemma 4 natively chooses fast No-Think vs deep
     * Think AND on-demand pre-turn camera frame injection per request.
     */
    suspend fun classifyDirectTurnThinking(
        userRequest: String,
        roomId: String? = null,
        roomName: String? = null,
        callerRole: String = "ADMIN",
        sourceChannel: String = "TEXT_CHAT",
        roomHasAuthorizedCamera: Boolean = false,
        includeThinkingProbes: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
    ): DecisionTrace? {
        if (userRequest.isBlank() || !executor.isAvailableForAudio()) return null
        if (!includeThinkingProbes && !roomHasAuthorizedCamera) return null
        val roomLabel = roomName?.trim()?.takeIf { it.isNotEmpty() } ?: roomId?.trim().orEmpty()
        val ctxText = buildString {
            append("渠道: ").append(sourceChannel)
            append(" | 角色: ").append(callerRole)
            if (roomLabel.isNotEmpty()) append(" | 房间: ").append(roomLabel)
            append("\n用户请求: ").append(userRequest.trim().take(400))
        }
        val probes = buildList {
            if (includeThinkingProbes) {
                add(binaryProbe("p_danger", "综合以上信息，是否存在真实跌倒、呼救、烟火、燃气或漏水险情？"))
                add(FastQaQuestionSpec("p_need_think", DIRECT_NEED_THINK_QUESTION_PROMPT))
            }
            if (roomHasAuthorizedCamera) {
                add(binaryProbe("p_need_vision", DIRECT_NEED_VISION_QUESTION_PROMPT_BODY))
            }
        }
        val eval = executor.evaluateFastQa(
            systemPrompt = FAST_QA_SYSTEM_PROMPT,
            contextText = ctxText,
            questions = probes,
        ) ?: return null
        if (!eval.ok) return null
        val vec = DecisionVector(
            pNeedReact = 1.0f,
            pDanger = if (includeThinkingProbes) eval.positiveProb("p_danger", 0f) else 0f,
            pMemorize = 0f,
            pSensitive = if (includeThinkingProbes) eval.positiveProb("p_sensitive", 0f) else 0f,
            pNeedCloud = 0f,
            pNeedVision = if (roomHasAuthorizedCamera) eval.positiveProb("p_need_vision", 0f) else null,
            pNeedThink = if (includeThinkingProbes) eval.positiveProb("p_need_think", 0f) else null,
            physicalHardAlarm = false,
        )
        val useThink = includeThinkingProbes && shouldEnableThinking(vec)
        val visionTag = vec.pNeedVision?.let { pv ->
            if (pv >= THRESHOLD_NEED_VISION) " · 前置看图(p_vis=%.2f)".format(pv) else " · 免看图(p_vis=%.2f)".format(pv)
        }.orEmpty()
        val trace = DecisionTrace(
            traceId = "dec_${nowMs}_${UUID.randomUUID().toString().take(6)}",
            timestampMs = nowMs,
            roomId = roomId,
            sourceChannel = sourceChannel,
            accelerator = eval.accelerator.ifBlank { hardwareProfile()?.activeAccelerator.orEmpty() },
            route = DecisionRoute.LOCAL_SHARED_KV,
            vector = vec,
            mediaCount = 0,
            hasAudio = false,
            hasVision = false,
            prefillMs = eval.prefillMs,
            fastQaMs = eval.fastQaMs,
            waves = eval.waves,
            totalSuffixTokens = eval.totalSuffixTokens,
            parallelProbesMax = eval.parallelProbesMax,
            serialFallbackReason = eval.serialFallbackReason,
            kvRollbackOk = eval.kvRollbackOk,
            cacheEpochId = eval.cacheEpochId,
            note = when {
                !includeThinkingProbes -> "直连 FastQA 视觉路由$visionTag"
                useThink -> "直连 FastQA 思考路由 -> 深度思考(Think) (p_think=%.2f, p_sens=%.2f, p_danger=%.2f)$visionTag".format(
                    vec.pNeedThink ?: 0f,
                    vec.pSensitive,
                    vec.pDanger,
                )
                else -> "直连 FastQA 思考路由 -> 极速直出(No-Think) (p_think=%.2f)$visionTag".format(vec.pNeedThink ?: 0f)
            },
        )
        recordTrace(trace)
        return trace
    }

    /**
     * Generates a verbatim speech transcript directly from the warm shared KV-Cache
     * so System-2 receives the resident's exact words in text space (avoiding raw-audio No-Think
     * tool-call drop-offs while preserving accurate multi-turn dialogue history and UI display).
     */
    suspend fun generateCachedLocalHandoff(
        cacheEpochId: Long,
        maxTokens: Int = 160,
    ): CachedCompletionResult? = executor.completeFromCached(
        expectedCacheEpochId = cacheEpochId,
        continuationPrompt = "请逐字听写上方音频里人说出的原始中文话语（原样输出原话，严禁改写成「用户要求……」等第三人称概括，不要加引号、不要解释、不要寒暄，不超过 120 字）：",
        maxTokens = maxTokens,
        useMtp = true,
    )

    /**
     * Generates a brief read-only observation note directly from the warm shared KV-Cache
     * when `SILENT_MEMORIZE` triggers (zero device actuation, strictly passive memory!).
     */
    suspend fun generateCachedSilentObservation(
        cacheEpochId: Long,
        maxTokens: Int = 160,
    ): CachedCompletionResult? = executor.completeFromCached(
        expectedCacheEpochId = cacheEpochId,
        continuationPrompt = """
            把刚才真实听见或看见的偏好、习惯、家规或行程分拣成一条 JSON。summary 为不超过60字的客观事实。
            category 选 USER_PREFERENCE、ROOM_HABIT、HOUSEHOLD_SCHEDULE、HOUSEHOLD_RULE、GENERAL 或 TRANSIENT。
            无法确定人物时 subjectName 为 null。普通闲聊、打招呼和瞬时设备状态用 TRANSIENT 且 discard 为 true。
            只输出 JSON，格式 {"category":"GENERAL","subjectName":null,"summary":"","ttlDays":14,"discard":false}
        """.trimIndent(),
        maxTokens = maxTokens,
        useMtp = true,
    )

    companion object {
        private const val MAX_RECENT_TRACES = 256
        const val MAX_MEMBER_REFERENCES = 4

        private val VERBATIM_PREFIX_REGEX = Regex("""^(原话|住户原话|音频原话|转写|听写|说话内容)\s*[:：]\s*""")

        /**
         * Strips accidental wrapper quotes or label prefixes from warm-KV verbatim ASR output.
         */
        fun sanitizeVerbatimTranscript(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            var cleaned = raw.trim().replace("\r\n", "\n").lines().joinToString(" ") { it.trim() }.trim()
            cleaned = cleaned.replace(VERBATIM_PREFIX_REGEX, "").trim()
            val quotePairs = listOf('"' to '"', '\'' to '\'', '“' to '”', '「' to '」', '『' to '』')
            for ((open, close) in quotePairs) {
                if (cleaned.length >= 2 && cleaned.first() == open && cleaned.last() == close) {
                    cleaned = cleaned.substring(1, cleaned.length - 1).trim()
                }
            }
            return cleaned.takeIf { it.isNotEmpty() }
        }

        const val THRESHOLD_NEED_REACT = 0.45f
        const val THRESHOLD_GRAY_ZONE_LOW = 0.25f
        const val THRESHOLD_GRAY_ZONE_HIGH = 0.85f
        const val MAX_CONTEMPORANEOUS_FRAME_AGE_MS = 5_000L
        const val THRESHOLD_DANGER_CHECK = 0.50f
        const val THRESHOLD_DANGER_VERIFY = 0.80f
        const val THRESHOLD_MEMORIZE = 0.65f
        const val THRESHOLD_SENSITIVE = 0.60f
        const val THRESHOLD_NEED_CLOUD = 0.55f
        const val THRESHOLD_NEED_VISION = 0.60f
        const val THRESHOLD_NEED_THINK = 0.50f
        const val THRESHOLD_NEED_AMBIENT_CTX = 0.35f
        const val THRESHOLD_WAKE_WORD_CORROBORATE = 0.15f
        const val THRESHOLD_NO_WAKE_WORD_DIRECT_CMD = 0.75f

        /** Unified single-source binary probe builder guaranteeing prompt option wording matches YES/NO candidate order. */
        fun binaryProbe(
            id: String,
            question: String,
            positive: String = "YES",
            negative: String = "NO",
        ): FastQaQuestionSpec =
            FastQaQuestionSpec(
                id = id,
                prompt = "${question}只答 ${positive} 或 ${negative}。",
                options = listOf(positive, negative),
            )

        private const val NEED_THINK_QUESTION_PROMPT_BODY =
            "是否需要多步推理或复杂核查？（简单查询或单步控家答 NO）"

        const val NEED_THINK_QUESTION_PROMPT =
            "${NEED_THINK_QUESTION_PROMPT_BODY}只答 YES 或 NO。"

        // Full calibrated prompt for 2-3 probe direct text routing (still fits 1 parallel wave <= 180 tokens):
        // prevents simple conversational recall or single-step control from mistakenly triggering slow Think mode.
        private const val DIRECT_NEED_THINK_QUESTION_PROMPT =
            "如果要回复或处理，这个请求是否需要深度多步思考（例如延迟条件回调如「等我打完电话再调回」、实时条件控家如「如果超过X度就开空调」或「看画面如果有人就开灯」、跨房间找人传话或执行全屋复杂场景、高风险安全/门锁/权限决策；普通查温湿度/查天气/单步开关灯或空调/设普通单次或每日定时提醒/直接看画面回答/回忆前文或日常闲聊答 NO）？只答 YES 或 NO。"

        private const val DIRECT_NEED_VISION_QUESTION_PROMPT_BODY =
            "回答这个问题是否需要查看房间摄像头实时画面？（纯控家、温湿度或闲聊答 NO）"

        const val DIRECT_NEED_VISION_QUESTION_PROMPT =
            "${DIRECT_NEED_VISION_QUESTION_PROMPT_BODY}只答 YES 或 NO。"

        fun shouldEnableThinking(vector: DecisionVector): Boolean =
            vector.physicalHardAlarm ||
                vector.pDanger >= THRESHOLD_DANGER_CHECK ||
                vector.pSensitive >= THRESHOLD_SENSITIVE ||
                (vector.pNeedThink ?: 0f) >= THRESHOLD_NEED_THINK

        // Keep shared SYSTEM prompt strictly probe-neutral so addressee rules never leak into p_danger or p_need_think!
        const val FAST_QA_SYSTEM_PROMPT =
            "你是全屋家庭管家 Miloco 的多模态判别器。请仔细结合实时房间状态、画面与语音，仅针对当前这一道问题严格输出指定选项之一，不要解释。"

        fun buildAnnotatedContextText(
            rawContext: String,
            sceneImageCount: Int,
            memberRefs: List<Triple<String, String, ByteArray>>,
            hasAudio: Boolean,
            isDirectUser: Boolean,
            roomLabel: String? = null,
            activeFollowUpPrompt: String? = null,
            activeFollowUpExpectsReply: Boolean = false,
            roomLiveStateText: String? = null,
            inlineOrderedMedia: Boolean = false,
        ): String = buildString {
            if (!inlineOrderedMedia) {
                if (sceneImageCount > 0) {
                    append("前 ").append(sceneImageCount).append(" 张图为房间实时画面")
                    if (memberRefs.isNotEmpty()) {
                        append("；随后依次附带 ").append(memberRefs.size).append(" 张家庭成员参考头像（")
                        append(memberRefs.mapIndexed { idx, (_, name, _) -> "参考图${idx + 1}=$name" }.joinToString("，"))
                        append("）")
                    }
                    if (hasAudio) append("；最后 1 段音频为室内麦克风刚刚录到的房间人声")
                    append("。\n")
                } else if (hasAudio) {
                    append("以上是室内麦克风刚刚录到的一段房间人声。\n")
                } else if (isDirectUser) {
                    append("媒体说明：下方是主人在对话界面亲手打字发来的主动消息。\n")
                }
            } else if (isDirectUser) {
                append("来源：住户在对话界面亲手发来的消息。\n")
            }
            if (!roomLiveStateText.isNullOrBlank()) {
                append(roomLiveStateText.trim()).append("\n")
            }
            if (hasAudio && !isDirectUser && !activeFollowUpPrompt.isNullOrBlank()) {
                val roomTag = roomLabel?.trim()?.takeIf { it.isNotEmpty() } ?: "本房"
                val waitHint = if (activeFollowUpExpectsReply) "（正在等住户回应）" else "（已完成回复）"
                append("几秒前管家刚在").append(roomTag).append("说：「").append(activeFollowUpPrompt.trim().take(80)).append("」").append(waitHint).append("\n")
            }
            if (hasAudio && !isDirectUser) {
                // Keep real causal events (safety/state/override/vision) while stripping passive sensor telemetry
                // jitter & redundant "待多模态 FastQA 判别" placeholder lines that otherwise dilute Gemma 4's audio attention!
                val filteredLines = ArrayList<String>()
                var headerEmitted = false
                for (rawLine in rawContext.lineSequence()) {
                    val t = rawLine.trim()
                    if (t.isEmpty()) continue
                    if (t.startsWith("当前家居模式:")) {
                        val modePart = t.substringBefore('|').trim()
                        val roomPart = roomLabel?.trim()?.takeIf { it.isNotEmpty() }?.let { " | 房间: $it" }.orEmpty()
                        filteredLines.add("$modePart$roomPart")
                        headerEmitted = true
                        continue
                    }
                    val isUrgentAlertLine = "告警" in t || "警报" in t || "超标" in t || "异常" in t
                    if ("| AUDIO |" in t ||
                        (!isUrgentAlertLine && ("| IOT_TELEMETRY |" in t || "| SYSTEM |" in t || "| VISION |" in t))
                    ) continue
                    filteredLines.add(t)
                }
                if (!headerEmitted && !roomLabel.isNullOrBlank()) {
                    filteredLines.add(0, "房间: ${roomLabel.trim()}")
                }
                append(filteredLines.joinToString("\n").ifBlank { rawContext.trim() })
            } else if (!isDirectUser) {
                // Prevent already-dispatched audio events (annotated with "FastQA 命中唤醒" / "FastQA 静默")
                // from re-triggering a subsequent concurrent VISION_FRAME FastQA before askButler commits butlerSeq!
                val filtered = rawContext.lineSequence()
                    .filterNot { line ->
                        "| AUDIO |" in line && ("FastQA 命中唤醒" in line || "FastQA 静默" in line)
                    }
                    .joinToString("\n")
                    .trim()
                append(filtered.ifBlank { rawContext.trim() })
            } else {
                append(rawContext.trim())
            }
        }

        fun buildGrayZoneVisionQuestions(): List<FastQaQuestionSpec> = listOf(
            binaryProbe(
                "p_need_react",
                "结合上方语音与实时画面：说话人是在明确呼叫管家、对具体家电下达控制指令或查询室内温湿度吗？（若未叫管家且人正对着电脑工作口述、看电视、家人互聊或仅说未指明家电的模糊话语，答 NO）",
            ),
            binaryProbe(
                "p_danger",
                "结合实时画面与语音，现场是否存在真实人身险情、烟火燃气漏水或求救？（电视剧台词答 NO）",
            ),
        )

        fun buildQuestions(
            hasImages: Boolean,
            hasAudio: Boolean,
            memberRefs: List<Triple<String, String, ByteArray>> = emptyList(),
            roomHasAuthorizedCamera: Boolean = false,
            inFollowUpWindow: Boolean = false,
            isDirectUser: Boolean = false,
            allowCloudProbe: Boolean = false,
        ): List<FastQaQuestionSpec> = buildList {
            if (!isDirectUser) {
                if (hasAudio && !inFollowUpWindow) {
                    // Factorized neural-KWS + smart-home command probes in ONE parallel wave (<= 248 tokens):
                    // empirically calibrated on 26 real-world clips (9/9 real wakes, 0/17 banter/coding/TV/ambiguous FPs).
                    add(binaryProbe("p_wake_word", "听清音频里有没有人说出“管家”或“米洛”这两个称呼？"))
                }
                val reactQ = when {
                    hasAudio && !inFollowUpWindow ->
                        "是否明确下达具体智能家电开关调节或室内温湿度查询？（未指明具体家电的模糊话语、聊天、技术口述或影视答 NO）"
                    hasAudio ->
                        "说话人是否在回应刚才管家的话、继续追问或补充家居指令？（旁人互聊、技术口述或影视答 NO）"
                    else ->
                        "这段输入中是否明确有人呼叫管家或发生需立即处理的家庭事件？（平静环境或常规传感心跳答 NO）"
                }
                add(binaryProbe("p_need_react", reactQ))
            }
            add(binaryProbe("p_danger", "是否存在真实跌倒、呼救、烟火、燃气或漏水险情？（影视台词与普通控家答 NO）"))
            add(binaryProbe("p_need_think", NEED_THINK_QUESTION_PROMPT_BODY))
            if (hasAudio && !isDirectUser) {
                add(
                    binaryProbe(
                        "p_need_ambient_ctx",
                        "回答这句话是否需要参考房间刚才聊过的话题或偏好（例如追问前文，或提出推荐、查找、预订却未指明具体偏好）？",
                    ),
                )
            }
            if (allowCloudProbe) {
                add(binaryProbe("p_need_cloud", "是否需要联网查询或云端复杂分析？（本地控家或室内问答答 NO）"))
            }
            if (!isDirectUser && !hasAudio) {
                add(binaryProbe("p_memorize", "其中是否包含值得记录的家庭日程、偏好或重要变化？（常规传感心跳答 NO）"))
            }
            if (hasImages && !hasAudio) {
                add(
                    FastQaQuestionSpec(
                        id = "people_count",
                        prompt = "只数房间实时画面中真实出现的人体，目前有几个人？只答 0、1、2 或 多。",
                        options = listOf("0", "1", "2", "多"),
                    ),
                )
                add(binaryProbe("p_sleeping", "画面中是否有人处于躺卧睡眠或闭眼休息状态？"))
                add(binaryProbe("p_ok_to_voice_interrupt", "结合当前画面，此刻是否适合音箱出声打扰住户？（空屋、睡眠或专注工作答 NO）"))
            }
        }

        fun parseDecisionVector(
            eval: FastQaEvaluationResult,
            memberRefs: List<Triple<String, String, ByteArray>> = emptyList(),
            hasPhysicalHardAlarm: Boolean = false,
            isDirectUser: Boolean = false,
        ): DecisionVector {
            val memberProbs = LinkedHashMap<String, Float>()
            for ((memberId, _, _) in memberRefs) {
                eval.answers["member_present:$memberId"]?.takeIf { it.valid }?.let { ans ->
                    memberProbs[memberId] = ans.positiveProb
                }
            }
            val pcAns = eval.answers["people_count"]?.takeIf { it.valid }
            val rawDanger = eval.positiveProb("p_danger", 0f)
            val rawReact = eval.answers["p_need_react"]?.takeIf { it.valid }?.positiveProb ?: 0f
            val wakeWordAns = eval.answers["p_wake_word"]?.takeIf { it.valid }
            // Probabilistic disjunction P(wake_word U direct_cmd) = 1 - (1 - p_kws)(1 - p_cmd)
            // cleanly combines corroborated wake-word + command evidence while keeping false wakes (p_kws ~ 0.02) low!
            val effectiveReact = when {
                isDirectUser -> 1.0f
                wakeWordAns == null -> rawReact
                else -> (1f - (1f - rawReact.coerceIn(0f, 1f)) * (1f - wakeWordAns.positiveProb.coerceIn(0f, 1f)))
            }
            return DecisionVector(
                pNeedReact = effectiveReact,
                pDanger = if (hasPhysicalHardAlarm) 1.0f else rawDanger,
                pMemorize = eval.positiveProb("p_memorize", 0f),
                pSensitive = eval.positiveProb("p_sensitive", 0f),
                pNeedCloud = eval.positiveProb("p_need_cloud", 0f),
                peopleCountLabel = pcAns?.topOption?.takeIf { it.isNotBlank() },
                peopleCountProbs = pcAns?.probabilities.orEmpty(),
                pSleeping = eval.answers["p_sleeping"]?.takeIf { it.valid }?.positiveProb,
                pOkToVoiceInterrupt = eval.answers["p_ok_to_voice_interrupt"]?.takeIf { it.valid }?.positiveProb,
                memberPresentProbs = memberProbs,
                pStrangerPresent = eval.answers["stranger_present"]?.takeIf { it.valid }?.positiveProb,
                pNeedVision = eval.answers["p_need_vision"]?.takeIf { it.valid }?.positiveProb,
                pContinuation = null,
                pNeedThink = eval.answers["p_need_think"]?.takeIf { it.valid }?.positiveProb,
                pNeedAmbientCtx = eval.answers["p_need_ambient_ctx"]?.takeIf { it.valid }?.positiveProb,
                pWakeWord = eval.answers["p_wake_word"]?.takeIf { it.valid }?.positiveProb,
                physicalHardAlarm = hasPhysicalHardAlarm,
            )
        }

        /**
         * Pure deterministic routing policy implementing all v6 safety, privacy, and cost invariants.
         */
        fun decideRoute(
            vector: DecisionVector,
            hasAudio: Boolean,
            isDirectUser: Boolean,
            egressPolicy: EgressPolicy,
            cloudSupportsAudio: Boolean,
            inFollowUpWindow: Boolean = false,
        ): DecisionRoute {
            if (vector.physicalHardAlarm) {
                return DecisionRoute.HARD_SAFETY_FAST_TRACK
            }
            if (vector.pDanger >= THRESHOLD_DANGER_VERIFY) {
                return DecisionRoute.SEMANTIC_DANGER_VERIFY
            }
            if (vector.pDanger >= THRESHOLD_DANGER_CHECK && !isDirectUser) {
                return DecisionRoute.SEMANTIC_DANGER_CHECK
            }

            if (isDirectUser) {
                if (egressPolicy.zeroEgress || !egressPolicy.allowTextStateEgress) {
                    return DecisionRoute.LOCAL_SHARED_KV
                }
                return if (vector.pNeedCloud >= THRESHOLD_NEED_CLOUD) {
                    if (hasAudio && cloudSupportsAudio && egressPolicy.canSendAudioAsr) {
                        DecisionRoute.CLOUD_NATIVE_AUDIO
                    } else {
                        DecisionRoute.CLOUD_LOCAL_HANDOFF
                    }
                } else {
                    DecisionRoute.LOCAL_SHARED_KV
                }
            }

            val effectiveReact = vector.pNeedReact

            if (effectiveReact < THRESHOLD_NEED_REACT) {
                return if (vector.pMemorize >= THRESHOLD_MEMORIZE) {
                    DecisionRoute.SILENT_MEMORIZE
                } else {
                    DecisionRoute.SILENT_NO_OP
                }
            }

            if (egressPolicy.zeroEgress || !egressPolicy.allowTextStateEgress || vector.pNeedCloud < THRESHOLD_NEED_CLOUD) {
                return DecisionRoute.LOCAL_SHARED_KV
            }

            return if (hasAudio && cloudSupportsAudio && egressPolicy.canSendAudioAsr) {
                DecisionRoute.CLOUD_NATIVE_AUDIO
            } else {
                DecisionRoute.CLOUD_LOCAL_HANDOFF
            }
        }

        private fun buildRouteNote(route: DecisionRoute, vec: DecisionVector, pulledVision: Boolean): String = buildString {
            append(
                when (route) {
                    DecisionRoute.HARD_SAFETY_FAST_TRACK -> "物理硬安防直通紧急警报"
                    DecisionRoute.SEMANTIC_DANGER_VERIFY -> "语义高危 (p_danger=%.2f) -> 进入 RiskRouter 独立复核".format(vec.pDanger)
                    DecisionRoute.SEMANTIC_DANGER_CHECK -> "语义中危 (p_danger=%.2f) -> 抓图复查与轻声关怀确认".format(vec.pDanger)
                    DecisionRoute.SILENT_NO_OP -> "零生成静默止步 (p_react=%.2f)".format(vec.pNeedReact)
                    DecisionRoute.SILENT_MEMORIZE -> "静默沉淀家庭情景记忆 (p_mem=%.2f，硬禁控家)".format(vec.pMemorize)
                    DecisionRoute.LOCAL_SHARED_KV -> "复用共享 KV 走本地 Gemma 4 + MTP (p_cloud=%.2f)".format(vec.pNeedCloud)
                    DecisionRoute.CLOUD_NATIVE_AUDIO -> "端云协同直传云端原生音频 (p_cloud=%.2f)".format(vec.pNeedCloud)
                    DecisionRoute.CLOUD_LOCAL_HANDOFF -> "温热 KV 极速转写摘要交云端大模型 (p_cloud=%.2f)".format(vec.pNeedCloud)
                    DecisionRoute.CLOUD_ONLY_DIRECT -> "纯云端模式直通"
                },
            )
            if (pulledVision) append(" · 已按需抓拍 1 帧实时画面")
            if (vec.peopleCountLabel != null) append(" · 画面人数=${vec.peopleCountLabel}")
            if (vec.pSleeping != null && vec.pSleeping!! >= 0.65f) append(" · 疑似睡眠免打扰")
            if (!vec.voiceInterruptAllowed) append(" · 语音降级静默")
            if (vec.pNeedThink != null) {
                append(if (shouldEnableThinking(vec)) " · 思考=Think(%.2f)".format(vec.pNeedThink) else " · 思考=快答(%.2f)".format(vec.pNeedThink))
            }
        }

        /**
         * Wraps raw 16kHz Mono 16-bit LE PCM bytes into a standard 44-byte RIFF/WAVE payload for cloud `input_audio`.
         */
        fun pcm16kToWavBytes(pcm16Le: ByteArray): ByteArray = VolatileSessionAudioCache.pcm16kToWavBytes(pcm16Le)

        fun buildCloudAudioAttachment(pcm16Le: ByteArray): ChatAudioAttachment {
            val wav = pcm16kToWavBytes(pcm16Le)
            val durationMs = (pcm16Le.size / 2L) * 1000L / 16_000L
            return ChatAudioAttachment(
                format = "wav",
                base64Data = Base64.getEncoder().encodeToString(wav),
                durationMs = durationMs,
            )
        }
    }
}
