package com.miloco.core.harness

import com.miloco.core.domain.ChatAudioAttachment
import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.DecisionRoute
import com.miloco.core.domain.DecisionTrace
import com.miloco.core.domain.DecisionVector
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.MemoryCategory
import com.miloco.core.domain.ThermalStage
import com.miloco.core.domain.TokenUsage
import com.miloco.core.fusion.AdaptiveAcousticGate
import com.miloco.core.inference.CachedCompletionResult
import com.miloco.core.inference.FastQaEvaluationResult
import com.miloco.core.inference.FastQaQuestionSpec
import com.miloco.core.inference.NativeHardwareProfile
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

    suspend fun completeFromCached(
        expectedCacheEpochId: Long,
        continuationPrompt: String,
        maxTokens: Int = 256,
        useMtp: Boolean = true,
    ): CachedCompletionResult?

    suspend fun completeLocal(request: ChatCompletionRequest): ChatCompletionResponse?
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
        val raw = formatted.complete(engine, stage) ?: return@withContext null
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
    val audioAlreadyNormalized: Boolean = false,
    val hasPhysicalHardAlarm: Boolean = false,
    val roomHasAuthorizedCamera: Boolean = false,
    val inFollowUpWindow: Boolean = false,
    /** Concrete recent Butler utterance in this room when an open follow-up window is active. */
    val activeFollowUpPrompt: String? = null,
    val activeFollowUpExpectsReply: Boolean = false,
    val isDirectUser: Boolean = false,
)

data class FastQaRoutingOutcome(
    val trace: DecisionTrace,
    val evaluation: FastQaEvaluationResult?,
    val effectiveImages: List<ByteArray>,
    val pulledOnDemandFrame: ByteArray? = null,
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

        var allImages = if (currentImages.isNotEmpty()) {
            currentImages + boundedRefs.map { it.third }
        } else {
            emptyList()
        }
        var questions = buildQuestions(
            hasImages = currentImages.isNotEmpty(),
            hasAudio = effectiveAudio != null,
            memberRefs = if (currentImages.isNotEmpty()) boundedRefs else emptyList(),
            roomHasAuthorizedCamera = input.roomHasAuthorizedCamera && canUseVision,
            inFollowUpWindow = input.inFollowUpWindow,
            isDirectUser = input.isDirectUser,
        )
        var effectiveContext = buildAnnotatedContextText(
            rawContext = input.contextText,
            sceneImageCount = currentImages.size,
            memberRefs = if (currentImages.isNotEmpty()) boundedRefs else emptyList(),
            hasAudio = effectiveAudio != null,
            isDirectUser = input.isDirectUser,
            roomLabel = input.roomName ?: input.roomId,
            activeFollowUpPrompt = input.activeFollowUpPrompt?.takeIf { input.inFollowUpWindow },
            activeFollowUpExpectsReply = input.activeFollowUpExpectsReply,
        )

        var eval = executor.evaluateFastQa(
            systemPrompt = FAST_QA_SYSTEM_PROMPT,
            contextText = effectiveContext,
            imageJpegs = allImages,
            audioPcm16k = effectiveAudio,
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
                mediaCount = allImages.size + if (effectiveAudio != null) 1 else 0,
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

        var vector = parseDecisionVector(eval, memberRefs = if (currentImages.isNotEmpty()) boundedRefs else emptyList(), hasPhysicalHardAlarm = false)
        var pulledFrame: ByteArray? = null
        var totalPrefillMs = eval.prefillMs
        var totalFastQaMs = eval.fastQaMs

        // 4. Audio-only on-demand vision pull (only when danger is suspected OR an actionable spoken request needs vision)!
        // Slice A: Stop using unanchored max(pNeedReact, pContinuation) to amplify false wakes!
        val effectiveReactBeforeVision = vector.pNeedReact
        val wantOnDemandVision = effectiveAudio != null &&
            currentImages.isEmpty() &&
            input.roomHasAuthorizedCamera &&
            canUseVision &&
            onDemandFramePuller != null &&
            (
                vector.pDanger >= THRESHOLD_DANGER_CHECK ||
                    ((vector.pNeedVision ?: 0f) >= THRESHOLD_NEED_VISION && effectiveReactBeforeVision >= THRESHOLD_NEED_REACT)
            )

        if (wantOnDemandVision) {
            val frame = runCatching { onDemandFramePuller?.invoke(input.roomId) }.getOrNull()
            if (frame != null && frame.isNotEmpty()) {
                pulledFrame = frame
                currentImages = listOf(frame)
                allImages = currentImages + boundedRefs.map { it.third }
                questions = buildQuestions(
                    hasImages = true,
                    hasAudio = true,
                    memberRefs = boundedRefs,
                    roomHasAuthorizedCamera = true,
                    inFollowUpWindow = input.inFollowUpWindow,
                    isDirectUser = input.isDirectUser,
                )
                effectiveContext = buildAnnotatedContextText(
                    rawContext = input.contextText,
                    sceneImageCount = 1,
                    memberRefs = boundedRefs,
                    hasAudio = true,
                    isDirectUser = input.isDirectUser,
                    roomLabel = input.roomName ?: input.roomId,
                    activeFollowUpPrompt = input.activeFollowUpPrompt?.takeIf { input.inFollowUpWindow },
                    activeFollowUpExpectsReply = input.activeFollowUpExpectsReply,
                )
                val reEval = executor.evaluateFastQa(
                    systemPrompt = FAST_QA_SYSTEM_PROMPT,
                    contextText = effectiveContext,
                    imageJpegs = allImages,
                    audioPcm16k = effectiveAudio,
                    questions = questions,
                )
                if (reEval != null && reEval.ok) {
                    eval = reEval
                    totalPrefillMs += reEval.prefillMs
                    totalFastQaMs += reEval.fastQaMs
                    val prevVec = vector
                    val nextVec = parseDecisionVector(reEval, memberRefs = boundedRefs, hasPhysicalHardAlarm = false)
                    // SAFETY & RECALL INVARIANT: An on-demand visual frame MUST NEVER downgrade an already-detected
                    // acoustic danger signal OR an already-confirmed spoken wake/follow-up (`p_need_react` / `p_continuation`)!
                    val mergedContinuation = if (prevVec.pContinuation != null || nextVec.pContinuation != null) {
                        maxOf(prevVec.pContinuation ?: 0f, nextVec.pContinuation ?: 0f)
                    } else {
                        null
                    }
                    vector = nextVec.copy(
                        pDanger = maxOf(prevVec.pDanger, nextVec.pDanger),
                        pNeedReact = if (prevVec.pDanger >= THRESHOLD_DANGER_CHECK || prevVec.pNeedReact >= THRESHOLD_NEED_REACT) {
                            maxOf(prevVec.pNeedReact, nextVec.pNeedReact)
                        } else {
                            nextVec.pNeedReact
                        },
                        pContinuation = mergedContinuation,
                        pNeedVision = prevVec.pNeedVision,
                        pNeedThink = if (prevVec.pNeedThink != null || nextVec.pNeedThink != null) {
                            maxOf(prevVec.pNeedThink ?: 0f, nextVec.pNeedThink ?: 0f)
                        } else {
                            null
                        },
                    )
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
            kvRollbackOk = eval.kvRollbackOk,
            cacheEpochId = eval.cacheEpochId,
            cloudAudioMode = cloudAudioMode,
            note = buildRouteNote(route, vector, pulledFrame != null),
        )
        recordTrace(trace)
        return FastQaRoutingOutcome(
            trace = trace,
            evaluation = eval,
            effectiveImages = currentImages,
            pulledOnDemandFrame = pulledFrame,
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
                add(
                    FastQaQuestionSpec(
                        id = "p_danger",
                        prompt = "这条消息是否涉及跌倒、呼救、烟火、燃气、漏水、陌生人闯入等安全险情？只答 YES 或 NO。",
                    ),
                )
                add(
                    FastQaQuestionSpec(
                        id = "p_sensitive",
                        prompt = "这条消息是否涉及大门门锁解锁、关闭安防警报、燃气阀门或敏感高危操作？只答 YES 或 NO。",
                    ),
                )
                add(
                    FastQaQuestionSpec(
                        id = "p_need_think",
                        prompt = NEED_THINK_QUESTION_PROMPT,
                    ),
                )
            }
            if (roomHasAuthorizedCamera) {
                add(
                    FastQaQuestionSpec(
                        id = "p_need_vision",
                        prompt = DIRECT_NEED_VISION_QUESTION_PROMPT,
                    ),
                )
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
        const val THRESHOLD_DANGER_CHECK = 0.50f
        const val THRESHOLD_DANGER_VERIFY = 0.80f
        const val THRESHOLD_MEMORIZE = 0.65f
        const val THRESHOLD_SENSITIVE = 0.60f
        const val THRESHOLD_NEED_CLOUD = 0.55f
        const val THRESHOLD_NEED_VISION = 0.60f
        const val THRESHOLD_NEED_THINK = 0.50f

        const val NEED_THINK_QUESTION_PROMPT =
            "如果要回复或处理，这个请求是否需要深度多步思考（例如延迟条件回调如「等我打完电话再调回」、实时条件控家如「如果超过X度就开空调」或「看画面如果有人就开灯」、跨房间找人传话或执行全屋复杂场景、高风险安全/门锁/权限决策；普通查温湿度/查天气/单步开关灯或空调/设普通单次或每日定时提醒/直接看画面回答/日常闲聊答 NO）？只答 YES 或 NO。"

        const val DIRECT_NEED_VISION_QUESTION_PROMPT =
            "住户是否明确要求查看实时画面、询问某房间现在有几个人/谁在场/在干嘛/东西在哪/环境是否整洁，或疑似安全险情需要调看摄像头确认？（普通查温湿度/查天气/查开关状态/开关灯或空调/设提醒/日常问答答 NO）只答 YES 或 NO。"

        fun shouldEnableThinking(vector: DecisionVector): Boolean =
            vector.physicalHardAlarm ||
                vector.pDanger >= THRESHOLD_DANGER_CHECK ||
                vector.pSensitive >= THRESHOLD_SENSITIVE ||
                (vector.pNeedThink ?: 0f) >= THRESHOLD_NEED_THINK

        const val FAST_QA_SYSTEM_PROMPT =
            "你是智能家庭管家的核心判别器。请仔细结合上下文、音频与画面，严格按要求只输出指定选项之一，不要解释。"

        fun buildAnnotatedContextText(
            rawContext: String,
            sceneImageCount: Int,
            memberRefs: List<Triple<String, String, ByteArray>>,
            hasAudio: Boolean,
            isDirectUser: Boolean,
            roomLabel: String? = null,
            activeFollowUpPrompt: String? = null,
            activeFollowUpExpectsReply: Boolean = false,
        ): String = buildString {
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

        fun buildQuestions(
            hasImages: Boolean,
            hasAudio: Boolean,
            memberRefs: List<Triple<String, String, ByteArray>> = emptyList(),
            roomHasAuthorizedCamera: Boolean = false,
            inFollowUpWindow: Boolean = false,
            isDirectUser: Boolean = false,
        ): List<FastQaQuestionSpec> = buildList {
            // 1. Universal probes (asked on every input)
            if (!isDirectUser) {
                val reactPrompt = if (hasAudio) {
                    "请听上方音频：是否有人在直接呼叫管家提问/下达指令，或发生紧急求救/安全险情？（若是普通闲聊、第三人称谈论管家或无关噪音，答 NO）只答 YES 或 NO。"
                } else {
                    "这段输入中，是否明确有人正在直接呼叫 AI 管家并下达指令/提问，或已发生明显安全险情？（如果只是环境平稳或常规传感数值微调，必须答 NO）只答 YES 或 NO。"
                }
                add(
                    FastQaQuestionSpec(
                        id = "p_need_react",
                        prompt = reactPrompt,
                    ),
                )
            }
            add(
                FastQaQuestionSpec(
                    id = "p_danger",
                    prompt = "综合以上信息，是否存在跌倒、呼救、烟火、燃气、漏水、撞击等安全险情？只答 YES 或 NO。",
                ),
            )
            if (!isDirectUser) {
                add(
                    FastQaQuestionSpec(
                        id = "p_memorize",
                        prompt = "即使现在不需要插嘴，其中是否包含值得悄悄记住的人类日程、生活偏好/习惯或重要家庭变化？（若仅是温湿度/PM2.5/CO2等常规传感器数值微调、设备常规心跳或无新信息，必须答 NO）只答 YES 或 NO。",
                    ),
                )
            }
            add(
                FastQaQuestionSpec(
                    id = "p_sensitive",
                    prompt = "是否涉及大门门锁解锁、关闭安防警报、燃气阀门或敏感隐私操作？只答 YES 或 NO。",
                ),
            )
            add(
                FastQaQuestionSpec(
                    id = "p_need_cloud",
                    prompt = "如果要回复或处理，是否需要联网查实时信息、长文本分析或复杂多步规划（本地简单开关控家/短问答选 NO）？只答 YES 或 NO。",
                ),
            )
            add(
                FastQaQuestionSpec(
                    id = "p_need_think",
                    prompt = NEED_THINK_QUESTION_PROMPT,
                ),
            )

            // 2. Vision add-on probes (whenever input includes camera image)
            if (hasImages) {
                add(
                    FastQaQuestionSpec(
                        id = "people_count",
                        prompt = "只数第一张房间监控画面中真实出现的人体（空电脑椅、座椅靠背、衣物或屏幕里的人不算人），目前能看到几个人？只答 0、1、2 或 3+。",
                        options = listOf("0", "1", "2", "3+"),
                    ),
                )
                add(
                    FastQaQuestionSpec(
                        id = "p_sleeping",
                        prompt = "房间画面中是否有人处于躺卧睡眠或闭眼休息状态？只答 YES 或 NO。",
                    ),
                )
                add(
                    FastQaQuestionSpec(
                        id = "p_ok_to_voice_interrupt",
                        prompt = "结合当前房间画面与声音，此刻是否适合通过音箱出声语音打扰住户？（若空屋、有人睡觉、打电话/开会或专注工作应答 NO）只答 YES 或 NO。",
                    ),
                )
                for ((idx, triple) in memberRefs.take(MAX_MEMBER_REFERENCES).withIndex()) {
                    val (memberId, memberName, _) = triple
                    add(
                        FastQaQuestionSpec(
                            id = "member_present:$memberId",
                            prompt = "对比参考图${idx + 1}（$memberName），该成员此刻是否出现在第一张房间实时画面中？只答 YES 或 NO。",
                        ),
                    )
                }
                if (memberRefs.isNotEmpty()) {
                    add(
                        FastQaQuestionSpec(
                            id = "stranger_present",
                            prompt = "对比以上全部家庭成员参考图，第一张房间画面中是否出现了不在参考图内的陌生人？只答 YES 或 NO。",
                        ),
                    )
                }
            }

            // 3. Audio-only add-on probe (`p_need_vision`)
            if (hasAudio && !hasImages && roomHasAuthorizedCamera) {
                add(
                    FastQaQuestionSpec(
                        id = "p_need_vision",
                        prompt = "用户是否明确要求查看画面、询问房间有几个人/谁在场/在干嘛、找人找物，或声音疑似跌倒撞击等安全险情需要调看摄像头确认？（普通温湿度查询、开关设备或无关闲聊答 NO）只答 YES 或 NO。",
                    ),
                )
            }

            // 4. Stateful follow-up context is injected directly into the shared prefix above;
            // no longer mount an unanchored p_continuation probe that blindly amplifies false wakes via max().
        }

        fun parseDecisionVector(
            eval: FastQaEvaluationResult,
            memberRefs: List<Triple<String, String, ByteArray>> = emptyList(),
            hasPhysicalHardAlarm: Boolean = false,
        ): DecisionVector {
            val memberProbs = LinkedHashMap<String, Float>()
            for ((memberId, _, _) in memberRefs) {
                eval.answers["member_present:$memberId"]?.let { ans ->
                    memberProbs[memberId] = ans.positiveProb
                }
            }
            val pcAns = eval.answers["people_count"]
            val rawDanger = eval.positiveProb("p_danger", 0f)
            return DecisionVector(
                // Fail-closed: missing p_need_react defaults to 0f (silent), never 1.0f!
                pNeedReact = eval.answers["p_need_react"]?.positiveProb ?: 0f,
                pDanger = if (hasPhysicalHardAlarm) 1.0f else rawDanger,
                pMemorize = eval.positiveProb("p_memorize", 0f),
                pSensitive = eval.positiveProb("p_sensitive", 0f),
                pNeedCloud = eval.positiveProb("p_need_cloud", 0f),
                peopleCountLabel = pcAns?.topOption?.takeIf { it.isNotBlank() },
                peopleCountProbs = pcAns?.probabilities.orEmpty(),
                pSleeping = eval.answers["p_sleeping"]?.positiveProb,
                pOkToVoiceInterrupt = eval.answers["p_ok_to_voice_interrupt"]?.positiveProb,
                memberPresentProbs = memberProbs,
                pStrangerPresent = eval.answers["stranger_present"]?.positiveProb,
                pNeedVision = eval.answers["p_need_vision"]?.positiveProb,
                pContinuation = eval.answers["p_continuation"]?.positiveProb,
                pNeedThink = eval.answers["p_need_think"]?.positiveProb,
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
