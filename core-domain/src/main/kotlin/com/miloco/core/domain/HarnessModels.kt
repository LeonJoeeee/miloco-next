package com.miloco.core.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonObject

@Serializable
enum class ChatRole {
    SYSTEM,
    USER,
    ASSISTANT,
    TOOL,
}

@Serializable
data class ChatToolCall(
    val id: String,
    val name: String,
    val argumentsJson: String,
)

@Serializable
data class ChatImageAttachment(
    val cameraId: String,
    val frameId: String,
    val mimeType: String = "image/jpeg",
    val base64Data: String,
)

@Serializable
data class ChatAudioAttachment(
    val format: String = "wav",
    val base64Data: String,
    val durationMs: Long = 0L,
)

@Serializable
data class ChatMessage(
    val role: ChatRole,
    val content: String = "",
    val toolCalls: List<ChatToolCall> = emptyList(),
    val toolCallId: String? = null,
    val toolName: String? = null,
    val images: List<ChatImageAttachment> = emptyList(),
    val audio: ChatAudioAttachment? = null,
    /** Assembly metadata for local prompt budgeting. Never inferred from resident-supplied text. */
    @Transient val isFewShot: Boolean = false,
    /** Static Layer-1b house context anchor placed after Few-Shots (pinned in KV cache, never evicted). */
    @Transient val isStaticContext: Boolean = false,
    /** A harness-generated camera follow-up, correction or finalizer within the current turn. */
    @Transient val isSyntheticTurn: Boolean = false,
    /** Intra-turn reasoning trace (`<|channel>thought`) preserved only within the active model turn per Gemma 4 template. */
    val reasoningContent: String? = null,
)

@Serializable
data class ChatToolSpec(
    val name: String,
    val description: String,
    val parametersSchema: JsonObject,
)

@Serializable
data class TokenUsage(
    val promptTokens: Int = 0,
    val cachedPromptTokens: Int = 0,
    val completionTokens: Int = 0,
    val totalTokens: Int = 0,
)

enum class InferenceCallProfile {
    /** Normal Butler turn: 5s connect, 35s step timeout, up to 2 jittered retries, quota fallback enabled. */
    NORMAL_BUTLER,

    /** Emergency verification (`RiskRouter` §4.5): <=6s connect/TTFB, <=16s hard completion cap, 0 retries! */
    EMERGENCY_VERIFIER,

    /** Offline/Nightly `DreamingJob` consolidation: 10s connect, 60s completion, low priority. */
    DREAMING_BATCH,
}

data class ChatCompletionRequest(
    val messages: List<ChatMessage>,
    val tools: List<ChatToolSpec> = emptyList(),
    val reasoningEffort: String = "high",
    val maxTokens: Int = 4096,
    val profile: InferenceCallProfile = InferenceCallProfile.NORMAL_BUTLER,
    val egressPolicy: EgressPolicy = EgressPolicy(),
    val systemPrefixHash: String? = null,
    val isDirectUserTurn: Boolean = false,
    /** Inclusive end of persistent session history in [messages], before the live turn. */
    val persistentPrefixEndMessageIndex: Int? = null,
    /** Original local SYSTEM tool declarations when a tool-loop step narrows the allowed [tools]. */
    val persistentPrefixTools: List<ChatToolSpec>? = null,
)

@Serializable
data class ChatCompletionResponse(
    val modelUsed: String,
    val content: String,
    val toolCalls: List<ChatToolCall> = emptyList(),
    val finishReason: String = "stop",
    val usage: TokenUsage = TokenUsage(),
    val fallbackTriggered: Boolean = false,
    /** Optional reasoning/thinking trace (`reasoning_content` / `<think>`) for Engineering Detail mode. */
    val reasoningContent: String? = null,
    val rawOutput: String? = null,
)

@Serializable
enum class ButlerInputChannel {
    TEXT_CHAT,
    WEB_VOICE,
    VOICE_CAMERA,
    AMBIENT_AUDIO,
    BACKGROUND_WAKE,
    PASSIVE_OBSERVER;

    /**
     * Unauthenticated room-level ambient audio channels (host phone mic, Linux mic, Web ambient stream,
     * or legacy camera mic). NEVER granted adult RBAC/profile/lock-unlock/directive-pinning privileges!
     */
    val isAmbientAudio: Boolean
        get() = this == VOICE_CAMERA || this == AMBIENT_AUDIO
}

@Serializable
data class ToolCallTrace(
    val toolName: String,
    val argumentsJson: String = "{}",
    val resultText: String = "",
    val durationMs: Long = 0L,
    val succeeded: Boolean = true,
    val evidenceCameraId: String? = null,
    val evidenceFrameId: String? = null,
    val evidenceBytesSize: Int? = null,
)

@Serializable
data class HarnessStepTrace(
    val stepIndex: Int,
    val modelUsed: String = "",
    val reasoningEffort: String = "",
    val llmLatencyMs: Long = 0L,
    val finishReason: String = "stop",
    val promptTokens: Int = 0,
    val cachedPromptTokens: Int = 0,
    val completionTokens: Int = 0,
    val reasoningContent: String? = null,
    val assistantContent: String = "",
    val toolCalls: List<ToolCallTrace> = emptyList(),
    val rawModelOutput: String? = null,
)

@Serializable
data class LiveButlerProgress(
    val episodeId: String,
    val phaseLabel: String,
    val stepIndex: Int = 0,
    val startedAtMs: Long,
    val activeToolName: String? = null,
    val completedSteps: List<HarnessStepTrace> = emptyList(),
    val clientRequestId: String? = null,
)

@Serializable
enum class MemoryTier {
    WORKING,
    CANDIDATE,
    CONFIRMED,
    OVERRIDE_CONSTRAINT,
}

@Serializable
enum class MemorySourceKind {
    OBSERVED,
    USER_TOLD,
    OVERRIDE_DERIVED,
}

@Serializable
enum class DecisionRoute {
    HARD_SAFETY_FAST_TRACK,
    SEMANTIC_DANGER_VERIFY,
    SEMANTIC_DANGER_CHECK,
    SILENT_NO_OP,
    SILENT_MEMORIZE,
    LOCAL_SHARED_KV,
    CLOUD_NATIVE_AUDIO,
    CLOUD_LOCAL_HANDOFF,
    CLOUD_ONLY_DIRECT,
}

@Serializable
data class DecisionVector(
    val pNeedReact: Float = 0f,
    val pDanger: Float = 0f,
    val pMemorize: Float = 0f,
    val pSensitive: Float = 0f,
    val pNeedCloud: Float = 0f,
    val peopleCountLabel: String? = null,
    val peopleCountProbs: Map<String, Float> = emptyMap(),
    val pSleeping: Float? = null,
    val pOkToVoiceInterrupt: Float? = null,
    val memberPresentProbs: Map<String, Float> = emptyMap(),
    val pStrangerPresent: Float? = null,
    val pNeedVision: Float? = null,
    val pContinuation: Float? = null,
    val pNeedThink: Float? = null,
    val physicalHardAlarm: Boolean = false,
) {
    val voiceInterruptAllowed: Boolean
        get() = (pSleeping == null || pSleeping < 0.65f) &&
            (pOkToVoiceInterrupt == null || pOkToVoiceInterrupt >= 0.45f)
}

@Serializable
data class DecisionTrace(
    val traceId: String,
    val timestampMs: Long,
    val roomId: String? = null,
    val sourceChannel: String,
    val accelerator: String = "",
    val route: DecisionRoute,
    val vector: DecisionVector,
    val mediaCount: Int = 0,
    val hasAudio: Boolean = false,
    val hasVision: Boolean = false,
    val visionPulledOnDemand: Boolean = false,
    val prefillMs: Long = 0L,
    val fastQaMs: Long = 0L,
    val decodeMs: Long = 0L,
    val usedMtp: Boolean = false,
    val mtpDrafted: Int = 0,
    val mtpAccepted: Int = 0,
    val kvRollbackOk: Boolean = false,
    val cacheEpochId: Long = 0L,
    val cloudAudioMode: String? = null,
    val note: String = "",
    /** Full text written during `SILENT_MEMORIZE` so residents can audit every silent memory. */
    val recordedNote: String? = null,
    /** Original acoustic/visual excerpt & independent verifier outcome for `SEMANTIC_DANGER_VERIFY`. */
    val verifierSummary: String? = null,
)

@Serializable
data class RoomSituation(
    val roomId: String,
    val roomName: String = "",
    val presentPeople: List<String> = emptyList(),
    val activitySummary: String = "",
    val occupancyState: String = "UNKNOWN", // PRESENT / RECENTLY_LEFT / ABSENT / UNKNOWN
    val lastVisualAtMs: Long? = null,
    val lastVoiceAtMs: Long? = null,
    val updatedAtMs: Long = 0L,
    val peopleCountEstimate: String? = null,
    val isSleeping: Boolean? = null,
    val okToVoiceInterrupt: Boolean? = null,
    val residentDndUntilMs: Long? = null,
    val residentDndReason: String? = null,
)

@Serializable
data class ConversationNote(
    val timestampMs: Long,
    val roomId: String? = null,
    val speakersHint: String = "",
    val summary: String,
)

@Serializable
data class ProactiveOutreachRecord(
    val topicKey: String,
    val roomId: String? = null,
    val summary: String,
    val sentAtMs: Long,
)

@Serializable
data class DeferredReminderOccurrence(
    val reminderId: String,
    val title: String,
    val instruction: String,
    val roomId: String? = null,
    val dueAtMs: Long,
    val expiresAtMs: Long,
    val reason: String = "DEFERRED_ABSENT",
)

@Serializable
data class LivingSituationState(
    val homeScopeId: String = "home_default",
    val roomSituations: Map<String, RoomSituation> = emptyMap(),
    val conversationNotes: List<ConversationNote> = emptyList(),
    val ongoingTasks: List<String> = emptyList(),
    val recentOutreach: List<ProactiveOutreachRecord> = emptyList(),
    val deferredReminders: List<DeferredReminderOccurrence> = emptyList(),
    val updatedAtMs: Long = 0L,
) {
    fun pruneExpired(nowMs: Long): LivingSituationState {
        val sixHoursAgo = nowMs - 6 * 3_600_000L
        val dayAgo = nowMs - 24 * 3_600_000L
        val freshRooms = roomSituations.mapValues { (_, rs) ->
            val room = if (rs.updatedAtMs > 0L && rs.updatedAtMs < sixHoursAgo && rs.occupancyState == "PRESENT") {
                rs.copy(occupancyState = "UNKNOWN", presentPeople = emptyList(), activitySummary = "超过6小时未更新")
            } else {
                rs
            }
            if (room.residentDndUntilMs != null && room.residentDndUntilMs <= nowMs) {
                room.copy(residentDndUntilMs = null, residentDndReason = null)
            } else {
                room
            }
        }
        val freshNotes = conversationNotes.filter { it.timestampMs >= dayAgo }.takeLast(8)
        val freshOutreach = recentOutreach.filter { it.sentAtMs >= dayAgo }.takeLast(16)
        val freshDeferred = deferredReminders.filter { it.expiresAtMs > nowMs }.takeLast(10)
        return copy(
            roomSituations = freshRooms,
            conversationNotes = freshNotes,
            recentOutreach = freshOutreach,
            deferredReminders = freshDeferred,
        )
    }

    fun renderForPrompt(
        nowMs: Long,
        includePrivateConversations: Boolean = true,
    ): String {
        val pruned = pruneExpired(nowMs)
        val activeRooms = pruned.roomSituations.values
            .filter { it.presentPeople.isNotEmpty() || it.activitySummary.isNotBlank() || it.occupancyState == "PRESENT" || it.residentDndUntilMs != null }
            .sortedBy { it.roomId }
        val notes = if (includePrivateConversations) pruned.conversationNotes else emptyList()
        if (activeRooms.isEmpty() && notes.isEmpty() && pruned.ongoingTasks.isEmpty() && pruned.recentOutreach.isEmpty()) {
            return ""
        }
        if (!includePrivateConversations) {
            return ""
        }
        return buildString {
            appendLine("当前管家情景认知板（Living Situation State，仅当前轮注入）：")
            if (activeRooms.isNotEmpty()) {
                appendLine("- 各房实时人物与活动：")
                for (rs in activeRooms) {
                    val label = rs.roomName.ifBlank { rs.roomId }
                    val people = if (rs.presentPeople.isNotEmpty()) rs.presentPeople.joinToString("、") else "未确认具体人物"
                    val ageMins = if (rs.updatedAtMs > 0L) "${((nowMs - rs.updatedAtMs).coerceAtLeast(0L) / 60_000L)}m前" else ""
                    val dnd = rs.residentDndUntilMs?.let { untilMs ->
                        val remainingMinutes = 1L + (untilMs - nowMs - 1L) / 60_000L
                        " | 住户免打扰剩余 ${remainingMinutes} 分钟" +
                            rs.residentDndReason?.let { "（$it）" }.orEmpty()
                    }.orEmpty()
                    appendLine("  * $label(${rs.roomId}): 状态=${rs.occupancyState} | 人物=[$people] | 活动=${rs.activitySummary.ifBlank { "无备注" }} ($ageMins)$dnd")
                }
            }
            if (notes.isNotEmpty()) {
                appendLine("- 近期吸收的家庭对话脉络（仅供背景理解，切勿无故插嘴）：")
                for (n in notes.takeLast(6)) {
                    val mins = ((nowMs - n.timestampMs).coerceAtLeast(0L) / 60_000L)
                    val spk = if (n.speakersHint.isNotBlank()) "[${n.speakersHint}] " else ""
                    appendLine("  * (${mins}m前) $spk${n.summary}")
                }
            }
            if (pruned.ongoingTasks.isNotEmpty()) {
                appendLine("- 正在进行的家务/待跟进：${pruned.ongoingTasks.joinToString("；")}")
            }
            if (pruned.recentOutreach.isNotEmpty()) {
                val recent2h = pruned.recentOutreach.filter { nowMs - it.sentAtMs <= 4 * 3_600_000L }
                if (recent2h.isNotEmpty()) {
                    appendLine("- 近期已发主动关怀（防复读冷却中，勿重复提醒）：")
                    for (o in recent2h.takeLast(6)) {
                        val mins = ((nowMs - o.sentAtMs).coerceAtLeast(0L) / 60_000L)
                        appendLine("  * [${o.topicKey}] (${mins}m前) ${o.summary}")
                    }
                }
            }
        }.trim()
    }
}

@Serializable
data class MemoryEntry(
    val memoryId: String,
    val tier: MemoryTier,
    val sourceKind: MemorySourceKind = MemorySourceKind.OBSERVED,
    val roomId: String? = null,
    val deviceId: String? = null,
    val content: String,
    val supportCount: Int = 1,
    val contradictCount: Int = 0,
    val distinctDays: List<String> = emptyList(),
    val episodeIds: List<String> = emptyList(),
    val executionCount14d: Int = 0,
    val overrideCount14d: Int = 0,
    val expiresAtMs: Long? = null,
    val updatedAtMs: Long,
)

@Serializable
data class MiHomeRuleProposal(
    val proposalId: String,
    val sourceMemoryId: String,
    val title: String,
    val triggerCondition: String,
    val targetAction: String,
    val zeroOverrideExecutions: Int,
    val status: String = "PENDING_OWNER_REVIEW",
    val createdAtMs: Long,
    /** Anti-nag deterministic state machine counters (max 3 prompts, 7d expiry, max 1/day). */
    val promptCount: Int = 0,
    val lastPromptedAtMs: Long? = null,
    val expiresAtMs: Long? = null,
)

@Serializable
enum class EpisodeState {
    ACTIVE,
    WATCHING,
    AWAITING_APPROVAL,
    CLOSED,
}

@Serializable
enum class TurnDecision {
    NO_OP,
    ACTED,
    WATCHING,
    AWAITING_APPROVAL,
    ESCALATED,
}

@Serializable
enum class TurnPriority(val level: Int) {
    PERIODIC(1),
    URGENT(2),
    DIRECT_USER(3),
    SAFETY(4),
}

@Serializable
data class WatchTriggerFilter(
    val roomId: String? = null,
    val deviceId: String? = null,
    val modality: Modality? = null,
    val keyword: String? = null,
)

/**
 * Structured breakdown of EVERY component fed into a Butler LLM turn, persisted on `EpisodeRecord`
 * so Engineering Mode in the Android App & Web Console can inspect the exact prompt composition.
 */
@Serializable
data class TurnContextBreakdown(
    val systemPrompt: String = "",
    val toolDeclarations: List<String> = emptyList(),
    val householdAndMemoryBlock: String = "",
    val historyTurnCount: Int = 0,
    val historyPreview: String = "",
    val currentTurnDelta: String = "",
    val attachedMediaRefs: List<String> = emptyList(),
    val callerRole: String = "ADMIN",
    val inputChannel: String = "TEXT_CHAT",
    val thinkingEnabled: Boolean = true,
    val reasoningEffort: String = "medium",
    val kvPrefixHash: String = "",
    val estimatedPromptChars: Int = 0,
)

@Serializable
data class EpisodeRecord(
    val episodeId: String,
    val roomId: String? = null,
    val state: EpisodeState,
    val decision: TurnDecision,
    val goal: String? = null,
    val auditSummary: String,
    val watchFilter: WatchTriggerFilter? = null,
    val checkAfterMs: Long? = null,
    val expiresAtMs: Long? = null,
    val actionsTaken: List<String> = emptyList(),
    val modelUsed: String = "none",
    val systemPrefixHash: String = "",
    val usage: TokenUsage = TokenUsage(),
    val stepsUsed: Int = 0,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val userPrompt: String? = null,
    val latencyMs: Long? = null,
    /** High-value keyframe refs retained in bounded 50MB disk LRU for Diary lookback. */
    val evidenceFrameRefs: List<MediaRef> = emptyList(),
    /** Effective reasoning effort used for this turn (e.g. `low` for interactive chat, `high` for safety/patrol). */
    val reasoningEffortUsed: String? = null,
    /** Bounded snapshot of the live context/delta fed into this turn for Engineering Detail inspection. */
    val turnContextPreview: String? = null,
    /** Full structured Context breakdown for Dual-Mode Engineering Inspection. */
    val contextBreakdown: TurnContextBreakdown? = null,
    /** Full per-step Harness execution trace (LLM timing, thinking trace, tool inputs/outputs/durations). */
    val stepTraces: List<HarnessStepTrace> = emptyList(),
    /** Sanitized zero-PII FastQA decision vector, route verdict, and stage timings (v6 unified Gemma 4 hub). */
    val decisionTrace: DecisionTrace? = null,
    val audioRefId: String? = null,
    val audioDurationMs: Long = 0L,
    val audioTranscriptHint: String? = null,
)

@Serializable
enum class EmergencyCategory {
    FIRE_OR_SMOKE,
    GAS_OR_WATER,
    INTRUSION,
    FALL_OR_STILLNESS,
    GENERAL_SAFETY,
}

@Serializable
enum class EmergencyStatus {
    PENDING_REVIEW,
    CONFIRMED_ALARM,
    DISMISSED_FALSE_ALARM,
    DEGRADED_TIMEOUT_ALARM,
    FAST_TRACK_HARDWARE_ALARM,
}

@Serializable
data class EmergencyRecord(
    val emergencyId: String,
    val roomId: String?,
    val category: EmergencyCategory,
    val title: String,
    val body: String,
    val createdAtMs: Long,
    val deadlineMs: Long,
    val status: EmergencyStatus,
    val deliveryChannels: List<String> = emptyList(),
    val verdictNote: String = "",
)

@Serializable
enum class NotificationMode {
    STANDALONE,
    DELEGATED,
}

@Serializable
data class NotificationDelegationState(
    val mode: NotificationMode = NotificationMode.STANDALONE,
    val delegateEndpoint: String? = null,
    val lastChallengeVerifiedAtMs: Long? = null,
)

@Serializable
data class SessionToolExchange(
    val callId: String,
    val toolName: String,
    val argumentsJson: String,
    val resultSummary: String,
)

@Serializable
data class SessionTurnEntry(
    val turnSeq: Long = 0L,
    val episodeId: String,
    val createdAtMs: Long,
    val estimatedTokens: Int,
    val userDeltaText: String,
    val assistantSummaryText: String,
    val toolExchanges: List<SessionToolExchange> = emptyList(),
    val inputChannel: String? = null,
    val sourceRoomId: String? = null,
    val audioRefId: String? = null,
    val audioDurationMs: Long = 0L,
    val audioTranscriptHint: String? = null,
)

@Serializable
data class HandoverBriefing(
    val updatedAtMs: Long,
    val compactedThroughTurnSeq: Long,
    val unclosedStatesSummary: String,
    val timelineHighlights: String,
)

@Serializable
enum class ReminderScheduleKind {
    DAILY_TIME,
    INTERVAL_MINUTES,
    ONE_SHOT,
}

@Serializable
data class ScheduledReminder(
    val reminderId: String,
    val title: String,
    val instruction: String,
    val scheduleKind: ReminderScheduleKind = ReminderScheduleKind.DAILY_TIME,
    val hour: Int = 22,
    val minute: Int = 0,
    val weekdays: List<Int> = emptyList(), // ISO 1=Mon .. 7=Sun; empty = every day
    val intervalMinutes: Int = 60,
    val nextTriggerAtMs: Long,
    val lastTriggeredAtMs: Long? = null,
    val roomId: String? = null,
    val enabled: Boolean = true,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

@Serializable
data class SemanticWatchRule(
    val watchId: String,
    val title: String,
    val conditionText: String,
    val roomId: String? = null,
    val cameraId: String? = null,
    val keywords: List<String> = emptyList(),
    val durationSecs: Int = 30,
    val durationRatio: Float = 0.6f,
    val exitDebounceSecs: Int = 45,
    val temporaryAutoExpire: Boolean = false,
    val expiresAtMs: Long? = null,
    val enabled: Boolean = true,
    val triggeredCount: Int = 0,
    val lastTriggeredAtMs: Long? = null,
    val lastDecisionNote: String = "",
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

@Serializable
data class TokenUsageRecord(
    val recordId: String,
    val recordedAtMs: Long,
    val dayKey: String, // YYYY-MM-DD in local zone
    val modelId: String,
    val promptTokens: Int,
    val cachedPromptTokens: Int,
    val completionTokens: Int,
    val totalTokens: Int,
    val estimatedCostUsd: Double,
)

@Serializable
data class DailyTokenAggregate(
    val dayKey: String,
    val modelId: String,
    val turnCount: Int,
    val promptTokens: Long,
    val cachedPromptTokens: Long,
    val completionTokens: Long,
    val totalTokens: Long,
    val estimatedCostUsd: Double,
)

@Serializable
data class ModelBillingBreakdown(
    val modelId: String,
    val turnCount: Int,
    val promptTokens: Long,
    val cachedPromptTokens: Long,
    val completionTokens: Long,
    val totalTokens: Long,
    val estimatedCostUsd: Double,
) {
    val cacheHitRate: Float
        get() = if (promptTokens <= 0L) 0f else (cachedPromptTokens.toFloat() / promptTokens.toFloat()).coerceIn(0f, 1f)
}

@Serializable
data class TokenBillingSummary(
    val todayDayKey: String,
    val todayTurns: Int = 0,
    val todayCloudTurns: Int = 0,
    val todayTotalTokens: Long = 0L,
    val todayPromptTokens: Long = 0L,
    val todayCachedTokens: Long = 0L,
    val todayEstimatedCostUsd: Double = 0.0,
    val last7dTurns: Int = 0,
    val last7dCloudTurns: Int = 0,
    val last7dTotalTokens: Long = 0L,
    val last7dPromptTokens: Long = 0L,
    val last7dCachedTokens: Long = 0L,
    val last7dEstimatedCostUsd: Double = 0.0,
    val last30dTotalTokens: Long = 0L,
    val last30dEstimatedCostUsd: Double = 0.0,
    val last7dByModel: List<ModelBillingBreakdown> = emptyList(),
) {
    val todayCacheHitRate: Float
        get() = if (todayPromptTokens <= 0L) 0f else (todayCachedTokens.toFloat() / todayPromptTokens.toFloat()).coerceIn(0f, 1f)

    val last7dCacheHitRate: Float
        get() = if (last7dPromptTokens <= 0L) 0f else (last7dCachedTokens.toFloat() / last7dPromptTokens.toFloat()).coerceIn(0f, 1f)

    companion object {
        fun isLocalModelId(modelId: String): Boolean {
            val lower = modelId.trim().lowercase()
            return lower.isEmpty() ||
                lower == "none" ||
                lower.startsWith("local:") ||
                lower.startsWith("isolated-local") ||
                lower.startsWith("scripted")
        }
    }
}
