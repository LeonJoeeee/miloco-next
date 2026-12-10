package com.miloco.core.ear

import kotlinx.serialization.Serializable

/**
 * Progressive intervention policy for the ambient audio agent.
 *
 * Product lifecycle starts conservative (long quiet observation to learn the home)
 * while development/testing can use [PROACTIVE] to validate open-help intervention.
 */
@Serializable
enum class EarInterventionMode {
    /** Silently observe & learn; never proactively or reactively interrupt via room audio. */
    OBSERVE_ONLY,

    /** Product default: reply only when explicitly addressed/called; quietly record room conversations. */
    CONSERVATIVE,

    /** Dev/testing default: reply on direct address OR high-confidence open help requests in the room. */
    PROACTIVE,
}

/** Three-way routing outcome for every incoming ambient audio segment. */
@Serializable
enum class EarRoute {
    /** Noise, TV/video/podcast playback, or low-value filler -> drop with zero memory write. */
    DROP,

    /** Meaningful room speech/conversation not directed at the agent -> stay silent & absorb into L1 memory. */
    LISTEN,

    /** Agent should intervene and respond. */
    REPLY,
}

/**
 * Extensible on-demand context sources predicted by single-wave Decisions (`EarGate`).
 *
 * Injected strictly into the CURRENT turn's user message (ephemeral prefill only) and NEVER
 * persisted into L1/L2/L3 history, keeping ordinary turns ultra-lean (~300–600 tok) with zero
 * cross-turn pollution while answering weather / indoor sensor / device queries in 1 step.
 */
@Serializable
enum class EarContextNeed(val optionKey: String, val zhLabel: String) {
    NONE("0", "无需外部信息"),
    WEATHER("1", "室外天气预报"),
    DEVICES("2", "全屋设备与室内温湿度"),
    WEB_SEARCH("3", "联网公开信息检索"),
    HOME_PROFILE("4", "家庭成员档案与家规"),
    VISION("5", "家中实时摄像头画面");

    companion object {
        fun fromOptionKey(key: String): EarContextNeed? = entries.firstOrNull { it.optionKey == key.trim() }
    }
}

@Serializable
data class EarGateDecision(
    val id: String,
    val timestampMs: Long,
    val roomId: String,
    val audioDurationMs: Long,
    val mode: EarInterventionMode,
    val route: EarRoute,
    val pHumanSpeech: Float = 0f,
    val pWakeWord: Float = 0f,
    val pDirectAddress: Float = 0f,
    val pProactiveHelp: Float = 0f,
    val pWorkOrTech: Float = 0f,
    val pWorthNote: Float = 0f,
    val contextNeeds: List<EarContextNeed> = emptyList(),
    val contextNeedProbs: Map<String, Float> = emptyMap(),
    val prefillMs: Long = 0L,
    val fastQaMs: Long = 0L,
    val waves: Int = 0,
    val totalSuffixTokens: Int = 0,
    val serialFallbackReason: String = "",
    val reason: String = "",
)

@Serializable
enum class EarWorkingKind {
    /** Direct user text or voice utterance to the agent. */
    USER_TURN,

    /** Agent reply to the user or room intervention. */
    ASSISTANT_REPLY,

    /** Silently distilled note from room conversation (LISTEN route). */
    AMBIENT_NOTE,
}

/** L1 Short-Term Memory entry inside the active working context. */
@Serializable
data class EarWorkingEntry(
    val id: String,
    val timestampMs: Long,
    val dayKey: String,
    val roomId: String,
    val kind: EarWorkingKind,
    val text: String,
    val estimatedTokens: Int = estimateEarTokens(text),
    val speakerHint: String? = null,
    /** Pure-RAM reference inside `VolatileSessionAudioCache` for multi-turn native audio continuity (never persisted PCM). */
    val audioRefId: String? = null,
    val audioDurationMs: Long = 0L,
    /** True while `text` is still a placeholder like `（现场语音 3.8s）` waiting for idle background transcription. */
    val needsTranscriptBackfill: Boolean = false,
)

/**
 * L2 Mid-Term Memory block (Rolling Compact).
 *
 * The active context holds at most 2 compact slots (`Compact-1` earlier + `Compact-2` recent),
 * capturing evolved state per topic (eliminated options -> final conclusions / open items)
 * across hours of room activity while shedding chatter and noise.
 */
@Serializable
data class EarCompactBlock(
    val compactId: String,
    val dayKey: String,
    val startedAtMs: Long,
    val endedAtMs: Long,
    val roomIds: List<String> = emptyList(),
    val sourceEntryCount: Int = 0,
    val summaryText: String,
    val createdAtMs: Long = endedAtMs,
    val dreamedAtMs: Long? = null,
)

@Serializable
enum class EarLongTermCategory {
    PREFERENCE,
    DISLIKE_OR_TABOO,
    HABIT,
    BACKGROUND,
    RELATIONSHIP,
    RULE,
}

/** L3 Long-Term Memory entry promoted and maintained across days by Dreaming or explicit user statements. */
@Serializable
data class EarLongTermItem(
    val id: String,
    val category: EarLongTermCategory = EarLongTermCategory.PREFERENCE,
    val subject: String? = null,
    val content: String,
    val evidenceDays: List<String> = emptyList(),
    val explicitUserStatement: Boolean = false,
    val confidence: Float = 0.8f,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

@Serializable
data class EarDreamingReport(
    val runAtMs: Long,
    val triggerSource: String,
    val compactsProcessed: Int = 0,
    val daysCovered: List<String> = emptyList(),
    val addedItems: List<String> = emptyList(),
    val updatedItems: List<String> = emptyList(),
    val supersededItems: List<String> = emptyList(),
    val ignoredTransientCount: Int = 0,
    val narrative: String = "",
    val usedCloudBackend: Boolean = false,
)

@Serializable
data class EarTurnResult(
    val route: EarRoute,
    val roomId: String,
    val replyText: String = "",
    val gateDecision: EarGateDecision? = null,
    val promptTokens: Int = 0,
    val cachedPromptTokens: Int = 0,
    val completionTokens: Int = 0,
    val totalMs: Long = 0L,
    val inferenceMs: Long = 0L,
    val modelUsed: String = "",
    val commandHandled: String? = null,
    val preWakeAudioChunksAttached: Int = 0,
    val injectedContextNeeds: List<EarContextNeed> = emptyList(),
    val userWorkingEntryId: String? = null,
)

@Serializable
data class EarStateSnapshot(
    val mode: EarInterventionMode,
    val activeRoomId: String,
    val workingEntries: List<EarWorkingEntry>,
    val workingEstimatedTokens: Int,
    val activeCompacts: List<EarCompactBlock>,
    val archivedCompactsCount: Int,
    val longTermItems: List<EarLongTermItem>,
    val recentDecisions: List<EarGateDecision>,
    val lastDreamingReport: EarDreamingReport? = null,
    val pendingAudioRingSegments: Int = 0,
)

fun estimateEarTokens(text: String): Int {
    if (text.isBlank()) return 0
    var cjk = 0
    var other = 0
    for (ch in text) {
        if (ch.code >= 0x2E80) cjk += 1 else other += 1
    }
    return ((cjk * 1.15) + (other / 3.4)).toInt().coerceAtLeast(1)
}
