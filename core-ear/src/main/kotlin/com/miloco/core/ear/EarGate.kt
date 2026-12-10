package com.miloco.core.ear

import com.miloco.core.domain.ThermalStage
import com.miloco.core.inference.FastQaEvaluationResult
import com.miloco.core.inference.FastQaQuestionSpec
import com.miloco.core.inference.NativeInferenceEngineHook
import com.miloco.core.inference.OrderedMediaItem
import com.miloco.core.inference.SupervisorIsolatedInferenceClient
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Abstraction over local Gemma 4 single-wave FastQA execution (direct JNI or Android `:inference` IPC). */
interface EarFastQaExecutor {
    suspend fun evaluateOrdered(
        systemPrompt: String,
        contextText: String,
        mediaItems: List<OrderedMediaItem>,
        questions: List<FastQaQuestionSpec>,
    ): FastQaEvaluationResult?
}

class NativeEarFastQaExecutor(
    private val engine: NativeInferenceEngineHook,
    private val thermalStageProvider: () -> ThermalStage = { ThermalStage.NORMAL },
) : EarFastQaExecutor {
    override suspend fun evaluateOrdered(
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
}

class IsolatedEarFastQaExecutor(
    private val client: SupervisorIsolatedInferenceClient,
) : EarFastQaExecutor {
    override suspend fun evaluateOrdered(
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
}

/**
 * Single-wave ambient audio triage gate (`DROP` / `LISTEN` / `REPLY`).
 *
 * Uses ONE unified 5-probe parallel FastQA wave (`<= 256` suffix tokens, never skips `p_wake_word`)
 * conditioned on a tiny recent room context window so two-person banter isn't misread out of context.
 */
class EarGate(
    private val executor: EarFastQaExecutor?,
    private val config: Config = Config(),
) {
    data class Config(
        val minHumanSpeechProb: Float = 0.35f,
        val wakeWordDirectThreshold: Float = 0.55f,
        val followUpWindowMs: Long = 20_000L,
        val followUpDirectThreshold: Float = 0.55f,
        val proactiveHelpThreshold: Float = 0.57f,
        val proactiveMinSpeechProb: Float = 0.55f,
        val proactiveCooldownMs: Long = 30_000L,
        val worthNoteThreshold: Float = 0.35f,
    )

    private var lastProactiveReplyAtMs: Long = 0L
    private val lastReplyAtMsByRoom = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun notifyButlerReplied(roomId: String, nowMs: Long = System.currentTimeMillis()) {
        lastReplyAtMsByRoom[roomId] = nowMs
    }

    fun clearConversationWindows() {
        lastReplyAtMsByRoom.clear()
    }

    suspend fun evaluateAudio(
        roomId: String,
        roomLabel: String,
        pcm16k: ByteArray,
        mode: EarInterventionMode,
        recentRoomContext: String,
        nowMs: Long = System.currentTimeMillis(),
    ): EarGateDecision {
        val durationMs = ((pcm16k.size / 2L) * 1000L / 16_000L).coerceAtLeast(1L)
        val decisionId = "ear_${nowMs}_${UUID.randomUUID().toString().take(6)}"
        val exec = executor
        if (exec == null || pcm16k.size < 320) {
            return EarGateDecision(
                id = decisionId,
                timestampMs = nowMs,
                roomId = roomId,
                audioDurationMs = durationMs,
                mode = mode,
                route = EarRoute.DROP,
                reason = if (exec == null) "fastqa_unavailable" else "audio_too_short",
            )
        }

        val mediaLabel = "【${roomLabel.ifBlank { roomId }} 实时录音(${durationMs}ms)】"
        val media = listOf(OrderedMediaItem.fromBytes(OrderedMediaItem.AUDIO, pcm16k, label = mediaLabel))
        val lastReplyMs = lastReplyAtMsByRoom[roomId]
        val inFollowUp = lastReplyMs != null && (nowMs - lastReplyMs) in 1L..config.followUpWindowMs
        val contextText = if (inFollowUp) {
            "房间: ${roomLabel.ifBlank { roomId }}\n状态: 管家刚回复完，住户可能在继续回应管家"
        } else {
            "房间: ${roomLabel.ifBlank { roomId }}"
        }
        val eval = exec.evaluateOrdered(
            systemPrompt = GATE_SYSTEM_PROMPT,
            contextText = contextText,
            mediaItems = media,
            questions = AUDIO_PROBES,
        )
        if (eval == null || !eval.ok) {
            return EarGateDecision(
                id = decisionId,
                timestampMs = nowMs,
                roomId = roomId,
                audioDurationMs = durationMs,
                mode = mode,
                route = EarRoute.DROP,
                reason = "fastqa_eval_failed:${eval?.error ?: "null"}",
            )
        }

        val pSpeech = eval.positiveProb(PROBE_HUMAN_SPEECH, 0f)
        val pWake = eval.positiveProb(PROBE_WAKE_WORD, 0f)
        val pDirect = eval.positiveProb(PROBE_DIRECT_ADDRESS, 0f)
        val pProactive = eval.positiveProb(PROBE_PROACTIVE_HELP, 0f)
        val pWorkTech = eval.positiveProb(PROBE_WORK_OR_TECH, 0f)
        val pWorth = eval.positiveProb(PROBE_WORTH_NOTE, 0f)
        val ctxProbs = eval.answers[PROBE_CONTEXT_NEED]?.takeIf { it.valid }?.probabilities.orEmpty()
        val ctxNeeds = parseContextNeeds(ctxProbs)

        val (route, reason) = decideRoute(
            mode = mode,
            pSpeech = pSpeech,
            pWake = pWake,
            pDirect = pDirect,
            pProactive = pProactive,
            pWorkTech = pWorkTech,
            pWorth = pWorth,
            nowMs = nowMs,
            roomId = roomId,
        )
        if (route == EarRoute.REPLY && reason.startsWith("proactive_help")) {
            lastProactiveReplyAtMs = nowMs
        }
        return EarGateDecision(
            id = decisionId,
            timestampMs = nowMs,
            roomId = roomId,
            audioDurationMs = durationMs,
            mode = mode,
            route = route,
            pHumanSpeech = pSpeech,
            pWakeWord = pWake,
            pDirectAddress = pDirect,
            pProactiveHelp = pProactive,
            pWorkOrTech = pWorkTech,
            pWorthNote = pWorth,
            contextNeeds = if (route == EarRoute.REPLY) ctxNeeds else emptyList(),
            contextNeedProbs = ctxProbs,
            prefillMs = eval.prefillMs,
            fastQaMs = eval.fastQaMs,
            waves = eval.waves,
            totalSuffixTokens = eval.totalSuffixTokens,
            serialFallbackReason = eval.serialFallbackReason,
            reason = reason,
        )
    }

    /**
     * Lightweight single-probe context need classifier for direct text chat (`<= 60` tokens, 1 wave)
     * so typed questions ("明天天气", "书房几度") share the exact same Decisions routing as ambient audio.
     */
    suspend fun evaluateTextContextNeeds(
        userText: String,
        roomLabel: String,
    ): Pair<List<EarContextNeed>, Map<String, Float>> {
        val clean = userText.trim()
        if (clean.isEmpty()) return emptyList<EarContextNeed>() to emptyMap()
        val exec = executor
        if (exec != null) {
            val eval = exec.evaluateOrdered(
                systemPrompt = "你是上下文需求路由器。根据住户问题，选出最需要补充的信息编号（0-5）。",
                contextText = "房间: ${roomLabel.ifBlank { "书房" }}\n住户说: ${clean.take(200)}",
                mediaItems = emptyList(),
                questions = listOf(CONTEXT_NEED_PROBE),
            )
            val probs = eval?.takeIf { it.ok }?.answers?.get(PROBE_CONTEXT_NEED)?.takeIf { it.valid }?.probabilities.orEmpty()
            if (probs.isNotEmpty()) {
                return parseContextNeeds(probs) to probs
            }
        }
        // Lightweight fallback when native FastQA executor is unavailable (e.g. unit tests / cloud-only host).
        return heuristicTextContextNeeds(clean) to emptyMap()
    }

    /**
     * Lightweight single-probe context need classifier for direct push-to-talk / debug audio turns
     * where full ambient gating was bypassed.
     */
    suspend fun evaluateAudioContextNeeds(
        roomLabel: String,
        pcm16k: ByteArray,
    ): Pair<List<EarContextNeed>, Map<String, Float>> {
        val exec = executor
        if (exec == null || pcm16k.size < 320) return emptyList<EarContextNeed>() to emptyMap()
        val durationMs = ((pcm16k.size / 2L) * 1000L / 16_000L).coerceAtLeast(1L)
        val media = listOf(OrderedMediaItem.fromBytes(OrderedMediaItem.AUDIO, pcm16k, label = "【${roomLabel.ifBlank { "书房" }} 录音(${durationMs}ms)】"))
        val eval = exec.evaluateOrdered(
            systemPrompt = "你是上下文需求路由器。根据录音快速选出最需要补充的信息编号（0-5）。",
            contextText = "房间: ${roomLabel.ifBlank { "书房" }}",
            mediaItems = media,
            questions = listOf(CONTEXT_NEED_PROBE),
        )
        val probs = eval?.takeIf { it.ok }?.answers?.get(PROBE_CONTEXT_NEED)?.takeIf { it.valid }?.probabilities.orEmpty()
        return parseContextNeeds(probs) to probs
    }

    internal fun parseContextNeeds(
        probs: Map<String, Float>,
        multiSelectThreshold: Float = 0.16f,
        noneSuppressThreshold: Float = 0.70f,
    ): List<EarContextNeed> {
        if (probs.isEmpty()) return emptyList()
        val pNone = probs[EarContextNeed.NONE.optionKey] ?: 0f
        val nonZeroCandidates = EarContextNeed.entries
            .filter { it != EarContextNeed.NONE }
            .map { need -> need to (probs[need.optionKey] ?: 0f) }
            .sortedByDescending { it.second }
        val topNonZero = nonZeroCandidates.firstOrNull()
        if (pNone >= noneSuppressThreshold && (topNonZero?.second ?: 0f) < 0.28f) {
            return emptyList()
        }
        val primaryThreshold = 0.25f
        if (topNonZero == null || topNonZero.second < primaryThreshold) {
            return emptyList()
        }
        val selected = nonZeroCandidates
            .filter { (_, p) -> p >= multiSelectThreshold }
            .map { it.first }
        return if (selected.isNotEmpty()) selected else listOf(topNonZero.first)
    }

    private fun heuristicTextContextNeeds(text: String): List<EarContextNeed> = buildList {
        if (listOf("天气", "下雨", "气温", "带伞", "空气质量", "AQI", "PM2.5", "冷不冷", "热不热").any { it in text }) {
            add(EarContextNeed.WEATHER)
        }
        if (listOf("室温", "湿度", "几度", "多少度", "灯", "空调", "窗帘", "开关", "门锁", "设备", "空气净化", "插座").any { it in text }) {
            add(EarContextNeed.DEVICES)
        }
    }

    internal fun decideRoute(
        mode: EarInterventionMode,
        pSpeech: Float,
        pWake: Float,
        pDirect: Float,
        pProactive: Float,
        pWorkTech: Float = 0f,
        pWorth: Float,
        nowMs: Long,
        roomId: String = "",
    ): Pair<EarRoute, String> {
        // Explicit wake word can still rescue quiet/clipped speech, otherwise non-human noise drops immediately.
        if (pSpeech < config.minHumanSpeechProb && pWake < config.wakeWordDirectThreshold) {
            return EarRoute.DROP to "non_human_or_media(speech=${fmt(pSpeech)})"
        }

        if (mode == EarInterventionMode.OBSERVE_ONLY) {
            return if (pWorth >= config.worthNoteThreshold || pSpeech >= 0.70f) {
                EarRoute.LISTEN to "observe_only_listen(worth=${fmt(pWorth)})"
            } else {
                EarRoute.DROP to "observe_only_low_value(worth=${fmt(pWorth)})"
            }
        }

        // 1. Explicit wake word ("管家" / "米洛") -> always REPLY (empirical separation: non-wake <=0.45, real wake >=0.76)
        if (pWake >= config.wakeWordDirectThreshold) {
            return EarRoute.REPLY to "wake_word(wake=${fmt(pWake)},direct=${fmt(pDirect)})"
        }

        // 2. Natural short follow-up window right after the butler just spoke in this same room:
        //    lets the user continue ("想听听你的建议", "那明天呢") without repeating "管家" every turn,
        //    while strictly requiring high direct-address confidence and zero work/tech dictation.
        val lastReplyMs = if (roomId.isNotEmpty()) lastReplyAtMsByRoom[roomId] else null
        if (lastReplyMs != null &&
            (nowMs - lastReplyMs) in 1L..config.followUpWindowMs &&
            pSpeech >= config.proactiveMinSpeechProb &&
            pWorkTech < 0.45f &&
            pDirect >= config.followUpDirectThreshold
        ) {
            return EarRoute.REPLY to "follow_up(direct=${fmt(pDirect)},dt=${nowMs - lastReplyMs}ms)"
        }

        // 2. Without wake word:
        //    - CONSERVATIVE: stay strictly silent (LISTEN) so open chatter/requests never interrupt uninvited;
        //    - PROACTIVE (dev/testing): allow gentle intervention on high-confidence household open help
        //      while suppressing work/tech dictation and enforcing cooldown.
        if (mode == EarInterventionMode.PROACTIVE) {
            val cooldownClear = (nowMs - lastProactiveReplyAtMs) >= config.proactiveCooldownMs
            if (cooldownClear &&
                pWorkTech < 0.45f &&
                pProactive >= config.proactiveHelpThreshold &&
                pSpeech >= config.proactiveMinSpeechProb
            ) {
                return EarRoute.REPLY to "proactive_help(help=${fmt(pProactive)},work=${fmt(pWorkTech)})"
            }
        }

        return if (pWorth >= config.worthNoteThreshold) {
            EarRoute.LISTEN to "ambient_listen(worth=${fmt(pWorth)},speech=${fmt(pSpeech)},work=${fmt(pWorkTech)})"
        } else {
            EarRoute.DROP to "low_signal_drop(worth=${fmt(pWorth)},speech=${fmt(pSpeech)})"
        }
    }

    private fun fmt(v: Float): String = "%.2f".format(v)

    companion object {
        const val PROBE_HUMAN_SPEECH = "p_human_speech"
        const val PROBE_WAKE_WORD = "p_wake_word"
        const val PROBE_DIRECT_ADDRESS = "p_direct_address"
        const val PROBE_PROACTIVE_HELP = "p_proactive_help"
        const val PROBE_WORK_OR_TECH = "p_work_or_tech"
        const val PROBE_WORTH_NOTE = "p_worth_note"
        const val PROBE_CONTEXT_NEED = "ctx_need"

        val GATE_SYSTEM_PROMPT: String =
            "你是房间环境听觉门控器。根据录音准确回答每个问题：判断题只答 YES 或 NO，数字题只答 0-5。"

        val CONTEXT_NEED_PROBE: FastQaQuestionSpec = FastQaQuestionSpec(
            id = PROBE_CONTEXT_NEED,
            prompt = "需要哪类实时信息？0无需(闲聊/记忆) 1室外天气 2家中设备/室温 3联网资料 4家庭档案 5摄像头，答数字：",
            options = EarContextNeed.entries.map { it.optionKey },
        )

        val AUDIO_PROBES: List<FastQaQuestionSpec> = listOf(
            FastQaQuestionSpec(
                id = PROBE_HUMAN_SPEECH,
                prompt = "这是房间里真人现场说话吗？（杂音、静音或电视播客外放答 NO）",
                options = listOf("YES", "NO"),
            ),
            FastQaQuestionSpec(
                id = PROBE_WAKE_WORD,
                prompt = "音频里有没有人说出“管家”或“米洛”这两个称呼？",
                options = listOf("YES", "NO"),
            ),
            FastQaQuestionSpec(
                id = PROBE_DIRECT_ADDRESS,
                prompt = "说话人是在直接找家庭管家帮忙或回答管家吗？（旁人互聊、工作口述或影视答 NO）",
                options = listOf("YES", "NO"),
            ),
            FastQaQuestionSpec(
                id = PROBE_PROACTIVE_HELP,
                prompt = "虽未叫管家，是否有人在求推荐餐馆、查天气或寻求生活建议？（闲聊或工作答 NO）",
                options = listOf("YES", "NO"),
            ),
            FastQaQuestionSpec(
                id = PROBE_WORK_OR_TECH,
                prompt = "内容是在对着电脑讨论编程代码、算法模型、硬件架构或工作技术问题吗？",
                options = listOf("YES", "NO"),
            ),
            FastQaQuestionSpec(
                id = PROBE_WORTH_NOTE,
                prompt = "这段人声是否包含值得记录的讨论、决定、偏好、工作进展或安排？（杂音或无意义语气词答 NO）",
                options = listOf("YES", "NO"),
            ),
            CONTEXT_NEED_PROBE,
        )
    }
}
