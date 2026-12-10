package com.miloco.core.ear

import com.miloco.core.domain.ChatAudioAttachment
import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatMessage
import com.miloco.core.domain.ChatRole
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.InferenceCallProfile
import com.miloco.core.storage.MilocoStore
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Minimal, pure ambient-audio conversational agent (`:core-ear`).
 *
 * Zero smart-home devices, zero cameras, zero legacy overlapping memory layers:
 * - Single-wave `EarGate` (`DROP` / `LISTEN` / `REPLY`) with progressive `EarInterventionMode`
 * - L1 Short-Term Working Context + pure-RAM 5-min pre-wake audio relay
 * - L2 Mid-Term Rolling Compacts (strictly 1–2 active topic-evolution slots, background preemptible)
 * - L3 Long-Term Memory maintained across days by `EarDreaming`
 * - Lean prompt (~1.5K–4K tokens) anchored in `seq_id=1` for fast local inference on phone NPU & desktop GPU
 */
class EarAgent(
    val memoryStore: EarMemoryStore,
    val gate: EarGate,
    private val chatBackendProvider: () -> InferenceBackend?,
    private val localAudioBackendProvider: () -> InferenceBackend? = chatBackendProvider,
    private val dreamingCloudBackendProvider: () -> InferenceBackend? = { null },
    private val roomNameResolver: suspend (String) -> String = { defaultRoomLabel(it) },
    private val onReplyReady: (suspend (roomId: String, replyText: String, fromAmbientAudio: Boolean) -> Unit)? = null,
    private val onDemandContextProvider: (suspend (
        needs: Set<EarContextNeed>,
        roomId: String,
        userText: String,
        nowMs: Long,
    ) -> Map<EarContextNeed, String>)? = null,
    private val onWorkingTranscriptBackfilled: (suspend (entry: EarWorkingEntry) -> Unit)? = null,
    compactorConfig: EarCompactor.Config = EarCompactor.Config(),
) {
    private val liveTurnCounter = AtomicInteger(0)
    private val lastLiveActivityAtMs = AtomicLong(0L)
    private val replyMutex = Mutex()
    private val backgroundScopeMutex = Mutex()
    private var backgroundMaintenanceJob: Job? = null

    val compactor: EarCompactor = EarCompactor(
        memoryStore = memoryStore,
        audioBackendProvider = localAudioBackendProvider,
        textBackendProvider = chatBackendProvider,
        roomNameResolver = roomNameResolver,
        isLiveTurnActive = { liveTurnCounter.get() > 0 },
        config = compactorConfig,
    )

    val dreaming: EarDreaming = EarDreaming(
        memoryStore = memoryStore,
        primaryBackendProvider = {
            dreamingCloudBackendProvider() ?: chatBackendProvider()
        },
        fallbackBackendProvider = localAudioBackendProvider,
        isLiveTurnActive = { liveTurnCounter.get() > 0 },
    )

    /**
     * Launches lightweight periodic background maintenance:
     * 1. Distills quiet ambient room audio chunks from RAM ring into L1 working notes (preemptible).
     * 2. Auto-compacts L1 into L2 rolling compacts when over soft budget (never blocks live replies).
     */
    fun launchBackgroundMaintenance(
        scope: CoroutineScope,
        pollIntervalMs: Long = 5_000L,
        silenceTriggerMs: Long = 20_000L,
        activeDurationTriggerMs: Long = 45_000L,
    ): Job = scope.launch {
        while (isActive) {
            delay(pollIntervalMs)
            if (liveTurnCounter.get() > 0) continue
            runCatching {
                val now = System.currentTimeMillis()
                // Retry any spoken L1 voice turns whose immediate post-reply transcription was preempted.
                compactor.backfillPendingVoiceTranscripts(
                    nowMs = now,
                    quietDelayMs = 0L,
                    preemptible = true,
                    onTranscribed = onWorkingTranscriptBackfilled,
                )
                if (liveTurnCounter.get() > 0) return@runCatching
                val flushed = compactor.flushReadyAmbientDigests(
                    nowMs = System.currentTimeMillis(),
                    silenceTriggerMs = silenceTriggerMs,
                    activeDurationTriggerMs = activeDurationTriggerMs,
                    preemptible = true,
                )
                if (flushed.entriesAdded.isNotEmpty() || liveTurnCounter.get() == 0) {
                    compactor.compactIfOverBudget(
                        nowMs = System.currentTimeMillis(),
                        preemptible = true,
                    )
                }
            }
        }
    }

    /** Manually triggers voice transcript backfill for spoken L1 entries. */
    suspend fun backfillPendingVoiceTranscripts(
        nowMs: Long = System.currentTimeMillis(),
        quietDelayMs: Long = 0L,
        preemptible: Boolean = false,
    ): Int = compactor.backfillPendingVoiceTranscripts(
        nowMs = nowMs,
        quietDelayMs = quietDelayMs,
        preemptible = preemptible,
        onTranscribed = onWorkingTranscriptBackfilled,
    )

    /**
     * Immediately runs preemptible background transcription right after a live reply finishes
     * (riding the natural 5–10s NPU idle window while TTS speaks and the user listens/speaks next),
     * followed by an idle L1->L2 compact budget check. If a new turn arrives mid-flight, C++
     * `ScopedLiveWaiter` aborts it immediately (~20–150ms) and periodic maintenance retries later.
     */
    fun scheduleIdleCompact(scope: CoroutineScope?) {
        val targetScope = scope ?: return
        targetScope.launch {
            backgroundScopeMutex.withLock {
                if (backgroundMaintenanceJob?.isActive == true) return@withLock
                backgroundMaintenanceJob = targetScope.launch {
                    // Brief yield so the live turn exits `finally` (liveTurnCounter -> 0) and caller saves EpisodeRecord.
                    delay(120L)
                    if (liveTurnCounter.get() > 0) return@launch
                    runCatching {
                        compactor.backfillPendingVoiceTranscripts(
                            nowMs = System.currentTimeMillis(),
                            quietDelayMs = 0L,
                            preemptible = true,
                            onTranscribed = onWorkingTranscriptBackfilled,
                        )
                    }
                    if (liveTurnCounter.get() > 0) return@launch
                    runCatching {
                        compactor.compactIfOverBudget(
                            nowMs = System.currentTimeMillis(),
                            preemptible = true,
                        )
                    }
                }
            }
        }
    }

    suspend fun getMode(): EarInterventionMode = memoryStore.getMode()

    suspend fun setMode(mode: EarInterventionMode): EarInterventionMode = memoryStore.setMode(mode)

    suspend fun stateSnapshot(activeRoomId: String = "room_default"): EarStateSnapshot =
        memoryStore.snapshot(activeRoomId)

    /**
     * Processes one ambient audio segment from a room microphone:
     * - `DROP`: ignore with zero memory write;
     * - `LISTEN`: append to pure-RAM audio ring (for immediate pre-wake relay & background L1 distillation);
     * - `REPLY`: generate natural response with L3 + L2 + L1 (+ recent undigested pre-wake audio relay).
     */
    suspend fun processAmbientAudio(
        roomId: String,
        pcm16k: ByteArray,
        nowMs: Long = System.currentTimeMillis(),
        backgroundScope: CoroutineScope? = null,
    ): EarTurnResult {
        val totalStart = System.currentTimeMillis()
        liveTurnCounter.incrementAndGet()
        try {
            val mode = memoryStore.getMode()
            val recentCtx = buildRecentRoomContextForGate(roomId, nowMs)
            val decision = gate.evaluateAudio(
                roomId = roomId,
                roomLabel = roomNameResolver(roomId),
                pcm16k = pcm16k,
                mode = mode,
                recentRoomContext = recentCtx,
                nowMs = nowMs,
            )
            memoryStore.recordGateDecision(decision)

            return when (decision.route) {
                EarRoute.DROP -> EarTurnResult(
                    route = EarRoute.DROP,
                    roomId = roomId,
                    gateDecision = decision,
                    totalMs = System.currentTimeMillis() - totalStart,
                )

                EarRoute.LISTEN -> {
                    memoryStore.ringBuffer.appendSegment(
                        roomId = roomId,
                        pcm16LeBytes = pcm16k,
                        capturedAtMs = nowMs,
                        capturedLocalOnly = true,
                        expectedGeneration = memoryStore.currentAudioGeneration(),
                    )
                    EarTurnResult(
                        route = EarRoute.LISTEN,
                        roomId = roomId,
                        gateDecision = decision,
                        totalMs = System.currentTimeMillis() - totalStart,
                    )
                }

                EarRoute.REPLY -> {
                    val replyResult = replyMutex.withLock {
                        generateReply(
                            roomId = roomId,
                            userText = "",
                            liveAudioPcm16k = pcm16k,
                            fromAmbientAudio = true,
                            gateDecision = decision,
                            nowMs = nowMs,
                        )
                    }
                    scheduleIdleCompact(backgroundScope)
                    replyResult.copy(totalMs = System.currentTimeMillis() - totalStart)
                }
            }
        } finally {
            lastLiveActivityAtMs.set(System.currentTimeMillis())
            liveTurnCounter.decrementAndGet()
        }
    }

    /**
     * Direct interactive chat (text or direct voice) plus built-in slash commands:
     * `/mode observe|conservative|proactive`, `/compact [all]`, `/dreaming`, `/clear [all]`, `/memory`.
     */
    suspend fun chat(
        userText: String,
        roomId: String = "room_default",
        audioPcm16k: ByteArray? = null,
        nowMs: Long = System.currentTimeMillis(),
        backgroundScope: CoroutineScope? = null,
        allowAdminCommands: Boolean = true,
        includePrivateMemory: Boolean = true,
    ): EarTurnResult {
        val totalStart = System.currentTimeMillis()
        val trimmed = userText.trim()
        if (audioPcm16k == null && trimmed.startsWith("/")) {
            if (!allowAdminCommands) {
                return EarTurnResult(
                    route = EarRoute.REPLY,
                    roomId = roomId,
                    replyText = "当前账号没有管理记忆或切换模式的权限。",
                    commandHandled = trimmed.substringBefore(' ').lowercase(),
                    totalMs = System.currentTimeMillis() - totalStart,
                )
            }
            val cmdResult = handleSlashCommand(trimmed, roomId, nowMs)
            if (cmdResult != null) {
                return cmdResult.copy(totalMs = System.currentTimeMillis() - totalStart)
            }
        }

        liveTurnCounter.incrementAndGet()
        try {
            val result = replyMutex.withLock {
                generateReply(
                    roomId = roomId,
                    userText = trimmed,
                    liveAudioPcm16k = audioPcm16k,
                    fromAmbientAudio = false,
                    gateDecision = null,
                    nowMs = nowMs,
                    includeHouseholdMemory = includePrivateMemory,
                )
            }
            scheduleIdleCompact(backgroundScope)
            return result.copy(totalMs = System.currentTimeMillis() - totalStart)
        } finally {
            lastLiveActivityAtMs.set(System.currentTimeMillis())
            liveTurnCounter.decrementAndGet()
        }
    }

    /** Manually or periodically flushes silent room audio from RAM into L1 notes. */
    suspend fun flushAmbientDigests(
        nowMs: Long = System.currentTimeMillis(),
        roomIdFilter: String? = null,
        silenceTriggerMs: Long = 20_000L,
        activeDurationTriggerMs: Long = 45_000L,
        forceFlush: Boolean = false,
        preemptible: Boolean = true,
    ): EarCompactor.DigestFlushOutcome = compactor.flushReadyAmbientDigests(
        nowMs = nowMs,
        roomIdFilter = roomIdFilter,
        silenceTriggerMs = silenceTriggerMs,
        activeDurationTriggerMs = activeDurationTriggerMs,
        forceFlush = forceFlush,
        preemptible = preemptible,
    )

    suspend fun compactNow(
        keepTailEntries: Int = 2,
        nowMs: Long = System.currentTimeMillis(),
    ): EarCompactor.CompactOutcome? = compactor.compactWorkingNow(
        keepTailEntries = keepTailEntries,
        nowMs = nowMs,
        preemptible = false,
    )

    suspend fun runDreamingNow(
        triggerSource: String = "MANUAL",
        nowMs: Long = System.currentTimeMillis(),
        preemptible: Boolean = false,
    ): EarDreamingReport = dreaming.runDreaming(
        triggerSource = triggerSource,
        nowMs = nowMs,
        preemptible = preemptible,
        includeActiveCompacts = true,
    )

    private suspend fun handleSlashCommand(
        rawCommand: String,
        roomId: String,
        nowMs: Long,
    ): EarTurnResult? {
        val parts = rawCommand.trim().split(Regex("\\s+"))
        val cmd = parts.firstOrNull()?.lowercase() ?: return null
        return when (cmd) {
            "/mode" -> {
                val arg = parts.getOrNull(1)?.lowercase()
                val reply = if (arg == null) {
                    val cur = memoryStore.getMode()
                    "当前听觉介入档位：${modeLabel(cur)}（可用 /mode observe | conservative | proactive 切换）"
                } else {
                    val next = when (arg) {
                        "observe", "observe_only", "silent" -> EarInterventionMode.OBSERVE_ONLY
                        "conservative", "safe" -> EarInterventionMode.CONSERVATIVE
                        "proactive", "active", "dev" -> EarInterventionMode.PROACTIVE
                        else -> null
                    }
                    if (next == null) {
                        "不支持的档位 '$arg'，可选：observe / conservative / proactive"
                    } else {
                        memoryStore.setMode(next)
                        "已切换听觉介入档位为：${modeLabel(next)}"
                    }
                }
                EarTurnResult(route = EarRoute.REPLY, roomId = roomId, replyText = reply, commandHandled = "/mode")
            }

            "/compact" -> {
                val all = parts.getOrNull(1).equals("all", ignoreCase = true)
                val flushed = compactor.flushReadyAmbientDigests(nowMs = nowMs, forceFlush = true, preemptible = false)
                val outcome = compactor.compactWorkingNow(
                    keepTailEntries = if (all) 0 else 2,
                    nowMs = nowMs,
                    preemptible = false,
                )
                val reply = if (outcome == null) {
                    "当前短期记忆条数不足，无需压缩（待提炼背景音：${flushed.entriesAdded.size} 条）。"
                } else {
                    val mergedHint = if (outcome.mergedPriorCompacts) "，并已将前两段中期摘要归并为 Compact-1" else ""
                    "已完成中期压缩：整理了 ${outcome.compactedEntryCount} 条短期记录（剩余 ${outcome.remainingEntryCount} 条）$mergedHint。当前活跃中期槽：${outcome.activeCompacts.size}/2。\n最新摘要：${outcome.activeCompacts.lastOrNull()?.summaryText.orEmpty()}"
                }
                EarTurnResult(route = EarRoute.REPLY, roomId = roomId, replyText = reply, commandHandled = "/compact")
            }

            "/dreaming" -> {
                val flushed = compactor.flushReadyAmbientDigests(nowMs = nowMs, forceFlush = true, preemptible = false)
                if (flushed.entriesAdded.isNotEmpty()) {
                    compactor.compactWorkingNow(keepTailEntries = 0, nowMs = nowMs, preemptible = false)
                }
                val report = dreaming.runDreaming(
                    triggerSource = "SLASH_DREAMING",
                    nowMs = nowMs,
                    preemptible = false,
                    includeActiveCompacts = true,
                )
                val reply = buildString {
                    appendLine("长期记忆整理（Dreaming）完成：${report.narrative}")
                    if (report.addedItems.isNotEmpty()) appendLine("• 新增长期记忆：${report.addedItems.joinToString("；")}")
                    if (report.updatedItems.isNotEmpty()) appendLine("• 更新长期记忆：${report.updatedItems.joinToString("；")}")
                    if (report.supersededItems.isNotEmpty()) appendLine("• 偏好变更替代：${report.supersededItems.joinToString("；")}")
                    if (report.ignoredTransientCount > 0) appendLine("• 忽略一次性事件：${report.ignoredTransientCount} 条")
                }.trim()
                EarTurnResult(route = EarRoute.REPLY, roomId = roomId, replyText = reply, commandHandled = "/dreaming")
            }

            "/clear" -> {
                val all = parts.getOrNull(1).equals("all", ignoreCase = true)
                memoryStore.clearSession(includeMidTerm = all)
                gate.clearConversationWindows()
                runCatching { chatBackendProvider()?.resetSessionKvCache() }
                val reply = if (all) {
                    "已清空短期上下文、内存录音缓冲与中期 Compact 槽（L3 长期记忆已保留；输入 /reset 可连同长期记忆全部清空）。"
                } else {
                    "已清空短期上下文与内存录音缓冲（L2 中期摘要与 L3 长期记忆已保留；输入 /clear all 可同时清空 L2，/reset 清空全部）。"
                }
                EarTurnResult(route = EarRoute.REPLY, roomId = roomId, replyText = reply, commandHandled = "/clear")
            }

            "/reset" -> {
                memoryStore.clearAllMemoryIncludingLongTerm()
                gate.clearConversationWindows()
                runCatching { chatBackendProvider()?.resetSessionKvCache() }
                EarTurnResult(
                    route = EarRoute.REPLY,
                    roomId = roomId,
                    replyText = "已彻底清空全部三层记忆（L1 短期、L2 中期 Compact、L3 长期记忆）与内存录音缓冲。",
                    commandHandled = "/reset",
                )
            }

            "/memory" -> {
                val snap = memoryStore.snapshot(roomId)
                val reply = buildString {
                    appendLine("【当前听觉记忆状态 · 档位：${modeLabel(snap.mode)}】")
                    appendLine("• L1 短期记忆：${snap.workingEntries.size} 条（~${snap.workingEstimatedTokens} tok），内存待蒸馏音频 ${snap.pendingAudioRingSegments} 段")
                    appendLine("• L2 中期 Compact：${snap.activeCompacts.size}/2 槽（累计归档 ${snap.archivedCompactsCount} 段）")
                    snap.activeCompacts.forEachIndexed { i, c ->
                        appendLine("  [Compact-${i + 1} ${c.dayKey} ${memoryStore.timeLabel(c.startedAtMs)}-${memoryStore.timeLabel(c.endedAtMs)}] ${c.summaryText}")
                    }
                    appendLine("• L3 长期记忆：${snap.longTermItems.size} 条")
                    snap.longTermItems.forEach { lt ->
                        val subj = lt.subject?.let { "$it：" }.orEmpty()
                        appendLine("  - [${lt.category.name}] $subj${lt.content} (${lt.evidenceDays.joinToString(",")})")
                    }
                }.trim()
                EarTurnResult(route = EarRoute.REPLY, roomId = roomId, replyText = reply, commandHandled = "/memory")
            }

            else -> null
        }
    }

    private suspend fun generateReply(
        roomId: String,
        userText: String,
        liveAudioPcm16k: ByteArray?,
        fromAmbientAudio: Boolean,
        gateDecision: EarGateDecision?,
        nowMs: Long,
        includeHouseholdMemory: Boolean = true,
    ): EarTurnResult {
        val backend = chatBackendProvider()
            ?: return EarTurnResult(
                route = EarRoute.REPLY,
                roomId = roomId,
                replyText = "本地语音推理引擎尚未就绪，请先确认 Gemma 4 模型已加载。",
                gateDecision = gateDecision,
            )

        val preWakeChunks = if (includeHouseholdMemory && (liveAudioPcm16k != null || fromAmbientAudio)) {
            memoryStore.ringBuffer.snapshotRecentWindow(
                roomId = roomId,
                nowMs = nowMs,
                maxTotalDurationMs = 90_000L,
                excludeCapturedAtOrAfterMs = nowMs,
                includeDigested = false,
                maxAgeMs = 120_000L,
            )
        } else {
            emptyList()
        }

        val longTerm = if (includeHouseholdMemory) memoryStore.listLongTermItems() else emptyList()
        val activeCompacts = if (includeHouseholdMemory) memoryStore.listActiveCompacts() else emptyList()
        val working = if (includeHouseholdMemory) memoryStore.listWorkingEntries() else emptyList()
        val recentAmbientNotes = working.filter { it.kind == EarWorkingKind.AMBIENT_NOTE }
        val dialogueTurns = working.filter { it.kind != EarWorkingKind.AMBIENT_NOTE }

        val systemPrompt = buildSystemPrompt(
            longTerm = longTerm,
            activeCompacts = activeCompacts,
            recentAmbientNotes = recentAmbientNotes,
            nowMs = nowMs,
        )

        val messages = ArrayList<ChatMessage>()
        messages.add(ChatMessage(ChatRole.SYSTEM, systemPrompt))

        // For any L1 voice turns not yet transcribed (e.g., rapid interruption that preempted background ASR),
        // replay their retained pure-RAM native audio PCM so multi-turn continuity NEVER breaks!
        val allowHistoryAudio = backend.supportsAudio
        val replayAudioByEntryId = LinkedHashMap<String, ByteArray>()
        if (allowHistoryAudio) {
            val candidates = dialogueTurns
                .filter { it.kind == EarWorkingKind.USER_TURN && it.needsTranscriptBackfill && !it.audioRefId.isNullOrBlank() }
                .takeLast(MAX_REPLAY_AUDIO_TURNS)
            for (c in candidates) {
                val pcm = memoryStore.readTurnAudioPcm(c.audioRefId, nowMs)
                if (pcm != null && pcm.size >= 320) {
                    replayAudioByEntryId[c.id] = pcm
                }
            }
        }

        // Append only real human<->agent dialogue turns in L1 so passive ambient notes never hijack conversational focus.
        for (entry in dialogueTurns) {
            when (entry.kind) {
                EarWorkingKind.USER_TURN -> {
                    val tsMeta = "（时间 ${memoryStore.dateTimeLabel(entry.timestampMs)}，房间 ${roomNameResolver(entry.roomId)}）"
                    val retainedPcm = replayAudioByEntryId[entry.id]
                    if (retainedPcm != null) {
                        val durMs = entry.audioDurationMs.takeIf { it > 0L }
                            ?: ((retainedPcm.size / 2L) * 1000L / 16_000L).coerceAtLeast(1L)
                        val audioAtt = ChatAudioAttachment(
                            format = "pcm16k",
                            base64Data = Base64.getEncoder().encodeToString(retainedPcm),
                            durationMs = durMs,
                            localOnly = true,
                        )
                        if (messages.lastOrNull()?.role == ChatRole.USER) {
                            messages.add(ChatMessage(ChatRole.ASSISTANT, "好的。"))
                        }
                        messages.add(
                            ChatMessage(
                                role = ChatRole.USER,
                                content = "$VOICE_TURN_USER_PROMPT $tsMeta",
                                audio = audioAtt,
                                orderedAudios = listOf(audioAtt),
                            ),
                        )
                    } else {
                        val last = messages.lastOrNull()
                        val line = "${entry.text} $tsMeta"
                        if (last != null && last.role == ChatRole.USER && last.allAudios().isEmpty()) {
                            messages[messages.lastIndex] = last.copy(content = "${last.content}\n$line")
                        } else {
                            if (last != null && last.role == ChatRole.USER) {
                                messages.add(ChatMessage(ChatRole.ASSISTANT, "好的。"))
                            }
                            messages.add(ChatMessage(ChatRole.USER, line))
                        }
                    }
                }
                EarWorkingKind.ASSISTANT_REPLY -> {
                    val last = messages.lastOrNull()
                    if (last != null && last.role == ChatRole.ASSISTANT) {
                        messages[messages.lastIndex] = last.copy(content = "${last.content}\n${entry.text}")
                    } else if (last != null && last.role == ChatRole.USER) {
                        messages.add(ChatMessage(ChatRole.ASSISTANT, entry.text))
                    }
                }
                EarWorkingKind.AMBIENT_NOTE -> Unit
            }
        }

        // Ensure persistent prefix anchors cleanly at the last history message (or SYSTEM if no history).
        val prefixEndIndex = (messages.size - 1).coerceAtLeast(0)

        // Resolve ephemeral per-turn context needs from Decisions (injected ONLY into this turn's user message, NEVER persisted).
        val roomLabel = roomNameResolver(roomId)
        val requestedNeeds: Set<EarContextNeed> = when {
            gateDecision != null -> gateDecision.contextNeeds.toSet()
            userText.isNotBlank() -> gate.evaluateTextContextNeeds(userText, roomLabel).first.toSet()
            liveAudioPcm16k != null && liveAudioPcm16k.size >= 320 ->
                gate.evaluateAudioContextNeeds(roomLabel, liveAudioPcm16k).first.toSet()
            else -> emptySet()
        }.filter { it != EarContextNeed.NONE }.toSet()

        val provider = onDemandContextProvider
        val ephemeralContextMap: Map<EarContextNeed, String> =
            if (requestedNeeds.isNotEmpty() && provider != null) {
                runCatching {
                    provider.invoke(requestedNeeds, roomId, userText, nowMs)
                }.getOrDefault(emptyMap()).filterValues { it.isNotBlank() }
            } else {
                emptyMap()
            }

        // Build current live USER turn (attaching recent undigested pre-wake PCM chunks chronologically + live audio).
        val orderedAudios = ArrayList<ChatAudioAttachment>()
        for (chunk in preWakeChunks) {
            orderedAudios.add(
                ChatAudioAttachment(
                    format = "pcm16k",
                    base64Data = Base64.getEncoder().encodeToString(chunk.pcm16LeBytes),
                    durationMs = chunk.durationMs,
                    localOnly = true,
                ),
            )
        }
        if (liveAudioPcm16k != null && liveAudioPcm16k.size >= 2) {
            orderedAudios.add(
                ChatAudioAttachment(
                    format = "pcm16k",
                    base64Data = Base64.getEncoder().encodeToString(liveAudioPcm16k),
                    durationMs = ((liveAudioPcm16k.size / 2L) * 1000L / 16_000L).coerceAtLeast(1L),
                    localOnly = true,
                ),
            )
        }

        val currentUserText = buildString {
            if (preWakeChunks.isNotEmpty()) {
                append("上方前 ${preWakeChunks.size} 段音频是刚才房间里紧邻的背景对话，最后一段是当前正在说的话。")
            }
            if (userText.isNotBlank()) {
                append(userText)
            } else {
                append(VOICE_TURN_USER_PROMPT)
            }
            append(" （时间 ${memoryStore.dateTimeLabel(nowMs)}，房间 $roomLabel）")
            if (ephemeralContextMap.isNotEmpty()) {
                append("\n<live_context>")
                for (need in EarContextNeed.entries) {
                    val body = ephemeralContextMap[need]?.trim().orEmpty()
                    if (body.isNotEmpty()) {
                        append("\n【${need.zhLabel}】\n")
                        append(body)
                    }
                }
                append("\n</live_context>")
            }
        }

        val lastBeforeLive = messages.lastOrNull()
        val liveUserMsg = ChatMessage(
            role = ChatRole.USER,
            content = currentUserText,
            audio = orderedAudios.lastOrNull(),
            orderedAudios = orderedAudios,
        )
        if (lastBeforeLive != null && lastBeforeLive.role == ChatRole.USER) {
            // Keep strict alternation before appending the live user turn.
            messages.add(ChatMessage(ChatRole.ASSISTANT, "好的。"))
        }
        messages.add(liveUserMsg)

        val request = ChatCompletionRequest(
            messages = messages,
            tools = emptyList(),
            reasoningEffort = "low",
            maxTokens = 192,
            profile = InferenceCallProfile.NORMAL_BUTLER,
            egressPolicy = EgressPolicy(zeroEgress = backend.isLocalOnDevice),
            isDirectUserTurn = true,
            persistentPrefixEndMessageIndex = prefixEndIndex,
            isBackgroundPreemptible = false,
        )

        val inferStart = System.currentTimeMillis()
        val response = backend.complete(request)
        val inferMs = System.currentTimeMillis() - inferStart
        val reply = response.content.trim()

        // Fire voice output callback BEFORE SQLite persistence so phone TTS starts speaking immediately.
        if (reply.isNotBlank()) {
            gate.notifyButlerReplied(roomId, nowMs)
            runCatching { onReplyReady?.invoke(roomId, reply, fromAmbientAudio) }
        }

        // Persist adult user turn & assistant reply into L1 short-term working memory (NEVER persisting <live_context>).
        var persistedUserEntryId: String? = null
        if (includeHouseholdMemory) {
            val audioDurationMs = if (liveAudioPcm16k != null && liveAudioPcm16k.size >= 2) {
                ((liveAudioPcm16k.size / 2L) * 1000L / 16_000L).coerceAtLeast(1L)
            } else {
                0L
            }
            val audioRefId = if (liveAudioPcm16k != null && liveAudioPcm16k.size >= 320) {
                memoryStore.retainTurnAudio(liveAudioPcm16k, nowMs)
            } else {
                null
            }
            val userSummary = userText.ifBlank {
                if (liveAudioPcm16k != null) {
                    val secs = "%.1f".format(audioDurationMs / 1000.0)
                    "（现场语音 ${secs}s）"
                } else {
                    "（空输入）"
                }
            }
            val userEntryId = "wk_u_${nowMs}_${MilocoStore.sha256Hex(userSummary).take(6)}"
            persistedUserEntryId = userEntryId
            memoryStore.appendWorkingEntry(
                EarWorkingEntry(
                    id = userEntryId,
                    timestampMs = nowMs,
                    dayKey = memoryStore.dayKey(nowMs),
                    roomId = roomId,
                    kind = EarWorkingKind.USER_TURN,
                    text = userSummary,
                    audioRefId = audioRefId,
                    audioDurationMs = audioDurationMs,
                    needsTranscriptBackfill = userText.isBlank() && audioRefId != null,
                ),
            )
            if (reply.isNotBlank()) {
                memoryStore.appendWorkingEntry(
                    EarWorkingEntry(
                        id = "wk_a_${nowMs + 1}_${MilocoStore.sha256Hex(reply).take(6)}",
                        timestampMs = nowMs + 1,
                        dayKey = memoryStore.dayKey(nowMs),
                        roomId = roomId,
                        kind = EarWorkingKind.ASSISTANT_REPLY,
                        text = reply,
                    ),
                )
            }
        }

        return EarTurnResult(
            route = EarRoute.REPLY,
            roomId = roomId,
            replyText = reply,
            gateDecision = gateDecision,
            promptTokens = response.usage.promptTokens,
            cachedPromptTokens = response.usage.cachedPromptTokens,
            completionTokens = response.usage.completionTokens,
            inferenceMs = inferMs,
            modelUsed = response.modelUsed,
            preWakeAudioChunksAttached = preWakeChunks.size,
            injectedContextNeeds = ephemeralContextMap.keys.toList(),
            userWorkingEntryId = persistedUserEntryId,
        )
    }

    internal fun buildSystemPrompt(
        longTerm: List<EarLongTermItem>,
        activeCompacts: List<EarCompactBlock>,
        recentAmbientNotes: List<EarWorkingEntry> = emptyList(),
        nowMs: Long,
    ): String = buildString {
        appendLine("你是米洛（Miloco），运行在手机上的智能语音管家，自然贴心、记性极好。")
        appendLine("今天是 ${memoryStore.fullDateLabel(nowMs)}。每条住户消息末尾括注了时间与房间供你判断先后，回复时不要带括号。")
        appendLine("原则：")
        appendLine("1. 有近期对话或下方记忆（长期记忆、中期摘要、旁听记录）时，优先紧扣上一轮话题并直接说出其中的最终决定；")
        appendLine("2. 用简洁自然的中文口语直接给出具体答案或2到3个可落地建议（1 到 3 句话，纯文本无星号和标题符号）；")
        if (onDemandContextProvider == null) {
            appendLine("3. 当前仅开放语音陪伴与记忆能力，暂未连接天气服务、智能家电开关和室内温湿度传感器；若被问及实时室温、天气或开关电器，请坦诚简短告知暂未接入，绝不编造数字。")
        } else {
            appendLine("3. 仅当本轮消息附带 <live_context> 时，才依据其中的实时室外天气或全屋设备/室内温湿度数值作答；若本轮未附带 <live_context> 或缺少对应数据，或被要求控制家电开关，请坦诚简短说明暂未获取或暂未开放控制，绝不猜测或编造任何温度、湿度或天气数字。")
        }

        if (longTerm.isNotEmpty()) {
            appendLine("\n<long_term_memory>")
            longTerm.forEach { item ->
                val subj = item.subject?.let { "$it：" }.orEmpty()
                appendLine("- [${item.category.name}] $subj${item.content}")
            }
            appendLine("</long_term_memory>")
        }

        if (activeCompacts.isNotEmpty()) {
            appendLine("\n<mid_term_compacts>")
            activeCompacts.forEachIndexed { idx, block ->
                val range = "${block.dayKey} ${memoryStore.timeLabel(block.startedAtMs)}-${memoryStore.timeLabel(block.endedAtMs)}"
                appendLine("【Compact-${idx + 1} ($range)】")
                appendLine(block.summaryText)
            }
            appendLine("</mid_term_compacts>")
        }

        if (recentAmbientNotes.isNotEmpty()) {
            appendLine("\n<recent_room_notes>")
            recentAmbientNotes.takeLast(8).forEach { note ->
                appendLine("- ${note.text}")
            }
            appendLine("</recent_room_notes>")
        }
    }.trim()

    private suspend fun buildRecentRoomContextForGate(roomId: String, nowMs: Long): String {
        val recent = memoryStore.listWorkingEntries()
            .filter { it.roomId == roomId && (nowMs - it.timestampMs) in 0L..120_000L }
            .takeLast(3)
        if (recent.isEmpty()) return ""
        return recent.joinToString("\n") { entry ->
            val role = when (entry.kind) {
                EarWorkingKind.USER_TURN -> "人"
                EarWorkingKind.ASSISTANT_REPLY -> "管家"
                EarWorkingKind.AMBIENT_NOTE -> "背景"
            }
            "$role: ${entry.text.take(70)}"
        }
    }

    companion object {
        private const val MAX_REPLAY_AUDIO_TURNS = 6
        private const val VOICE_TURN_USER_PROMPT = "请结合上方语音与记忆自然回复。"

        fun modeLabel(mode: EarInterventionMode): String = when (mode) {
            EarInterventionMode.OBSERVE_ONLY -> "静默潜伏（OBSERVE_ONLY）"
            EarInterventionMode.CONSERVATIVE -> "保守模式（CONSERVATIVE）"
            EarInterventionMode.PROACTIVE -> "开发主动模式（PROACTIVE）"
        }

        private fun defaultRoomLabel(roomId: String): String = when (roomId.lowercase()) {
            "room_default", "study" -> "书房"
            "living_room" -> "客厅"
            "bedroom" -> "卧室"
            "kitchen" -> "厨房"
            else -> roomId
        }
    }
}
