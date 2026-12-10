package com.miloco.core.harness

import com.miloco.core.domain.ActionLedgerEntry
import com.miloco.core.domain.ActionLedgerStatus
import com.miloco.core.domain.ActuationRisk
import com.miloco.core.domain.AmbientTurnEnvelope
import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.classifyActuationRisk
import com.miloco.core.domain.CameraSource
import com.miloco.core.domain.CameraSpec
import com.miloco.core.domain.ChatAudioAttachment
import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.ChatImageAttachment
import com.miloco.core.domain.ChatMessage
import com.miloco.core.domain.ChatRole
import com.miloco.core.domain.ChatToolCall
import com.miloco.core.domain.ChatToolSpec
import com.miloco.core.domain.CommandActor
import com.miloco.core.domain.CommandOutcome
import com.miloco.core.domain.ConversationNote
import com.miloco.core.domain.CooldownSummary
import com.miloco.core.domain.DecisionRoute
import com.miloco.core.domain.DecisionTrace
import com.miloco.core.domain.DecisionVector
import com.miloco.core.domain.DeferredReminderOccurrence
import com.miloco.core.domain.DeviceCategory
import com.miloco.core.domain.DeviceCommand
import com.miloco.core.domain.EmergencyCategory
import com.miloco.core.domain.EmergencyStatus
import com.miloco.core.domain.EpisodeRecord
import com.miloco.core.domain.EpisodeState
import com.miloco.core.domain.FusedContextPacket
import com.miloco.core.domain.GateModel
import com.miloco.core.domain.HarnessStepTrace
import com.miloco.core.domain.HouseMode
import com.miloco.core.domain.HouseholdMemberProfile
import com.miloco.core.domain.HouseholdProfile
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.InferenceCallProfile
import com.miloco.core.domain.LiveButlerProgress
import com.miloco.core.domain.LivingSituationState
import com.miloco.core.domain.MediaRef
import com.miloco.core.domain.MemoryCategory
import com.miloco.core.domain.MemoryEntry
import com.miloco.core.domain.MemoryTier
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.MilocoException
import com.miloco.core.domain.Modality
import com.miloco.core.domain.NotificationChannel
import com.miloco.core.domain.NotificationDelegationState
import com.miloco.core.domain.NotificationMode
import com.miloco.core.domain.OccupancyStatus
import com.miloco.core.domain.PerceptEvent
import com.miloco.core.domain.ProactiveOutreachRecord
import com.miloco.core.domain.ReminderScheduleKind
import com.miloco.core.domain.RoomConnection
import com.miloco.core.domain.RoomSituation
import com.miloco.core.domain.Salience
import com.miloco.core.domain.ScheduledReminder
import com.miloco.core.domain.SemanticWatchRule
import com.miloco.core.domain.SessionToolExchange
import com.miloco.core.domain.SessionTurnEntry
import com.miloco.core.domain.ThermalStage
import com.miloco.core.domain.TokenUsage
import com.miloco.core.domain.TokenUsageRecord
import com.miloco.core.domain.ToolCallTrace
import com.miloco.core.domain.TurnDecision
import com.miloco.core.domain.TurnPriority
import com.miloco.core.domain.VisionDescriber
import com.miloco.core.domain.WakeReason
import com.miloco.core.domain.WatchTriggerFilter
import com.miloco.core.domain.WorldSummaryView
import com.miloco.core.domain.containsExplicitPrivateInstruction
import com.miloco.core.domain.booleanOrNullCompat
import com.miloco.core.fusion.HostSpeakerEchoGuard
import com.miloco.core.fusion.KernelSafetyGrant
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.fusion.WsEvent
import com.miloco.core.inference.SupervisorIsolatedInferenceClient
import com.miloco.core.inference.UnifiedLocalChatBackend
import com.miloco.core.storage.AmbientAudioRingBuffer
import com.miloco.core.storage.KeyframeDiskCache
import com.miloco.core.storage.MilocoStore
import com.miloco.core.storage.VolatileSessionAudioCache
import java.text.BreakIterator
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Base64
import java.util.IdentityHashMap
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Tracks persisted `EpisodeState.WATCHING` suspensions (`set_watch`) in memory + SQLite
 * with zero blocked threads (`docs/architecture.md` §4.2 & §4.4).
 */
class WatchRegistry(
    private val store: MilocoStore,
) {
    private val activeWatches = ConcurrentHashMap<String, EpisodeRecord>()

    suspend fun recoverFromStore(nowMs: Long = System.currentTimeMillis()): List<EpisodeRecord> {
        activeWatches.clear()
        val persisted = store.listEpisodesByState(EpisodeState.WATCHING)
        val dueImmediately = ArrayList<EpisodeRecord>()
        for (ep in persisted) {
            if (ep.expiresAtMs != null && ep.expiresAtMs!! <= nowMs) {
                val closed = ep.copy(
                    state = EpisodeState.CLOSED,
                    auditSummary = "${ep.auditSummary} (挂起超时自然结案)",
                    updatedAtMs = nowMs,
                )
                store.saveEpisode(closed)
            } else if (ep.checkAfterMs != null && ep.checkAfterMs!! <= nowMs) {
                dueImmediately.add(ep)
            } else {
                activeWatches[ep.episodeId] = ep
            }
        }
        return dueImmediately
    }

    suspend fun registerWatch(record: EpisodeRecord) {
        activeWatches[record.episodeId] = record
        store.saveEpisode(record)
    }

    fun listActiveWatches(): List<EpisodeRecord> = activeWatches.values.sortedBy { it.updatedAtMs }

    suspend fun cancelWatch(episodeId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val removed = activeWatches.remove(episodeId)
        val existing = removed ?: store.listEpisodesByState(EpisodeState.WATCHING).firstOrNull { it.episodeId == episodeId }
            ?: return false
        store.saveEpisode(
            existing.copy(
                state = EpisodeState.CLOSED,
                auditSummary = "${existing.auditSummary}（已手动取消盯守）",
                updatedAtMs = nowMs,
            ),
        )
        return true
    }

    suspend fun pollDueTimedWatches(nowMs: Long = System.currentTimeMillis()): List<EpisodeRecord> {
        val due = ArrayList<EpisodeRecord>()
        val iter = activeWatches.entries.iterator()
        while (iter.hasNext()) {
            val ep = iter.next().value
            if (ep.expiresAtMs != null && ep.expiresAtMs!! <= nowMs) {
                iter.remove()
                store.saveEpisode(
                    ep.copy(
                        state = EpisodeState.CLOSED,
                        auditSummary = "${ep.auditSummary} (挂起观察期结束结案)",
                        updatedAtMs = nowMs,
                    ),
                )
            } else if (ep.checkAfterMs != null && ep.checkAfterMs!! <= nowMs) {
                iter.remove()
                due.add(ep)
            }
        }
        return due
    }

    fun matchIncomingEvent(event: PerceptEvent, nowMs: Long = System.currentTimeMillis()): EpisodeRecord? {
        for ((id, ep) in activeWatches) {
            if (ep.expiresAtMs != null && ep.expiresAtMs!! <= nowMs) continue
            val f = ep.watchFilter ?: continue
            val roomOk = f.roomId == null || f.roomId == event.roomId
            val modOk = f.modality == null || f.modality == event.modality
            val devId = event.payload["device_id"]?.jsonPrimitive?.contentOrNull
                ?: event.payload["deviceId"]?.jsonPrimitive?.contentOrNull
            val devOk = f.deviceId == null || f.deviceId == devId
            val kwOk = f.keyword.isNullOrBlank() ||
                event.summary.contains(f.keyword!!, ignoreCase = true) ||
                event.payload.toString().contains(f.keyword!!, ignoreCase = true)
            if (roomOk && modOk && devOk && kwOk) {
                activeWatches.remove(id)
                return ep
            }
        }
        return null
    }
}

internal fun truncateForSpokenTts(text: String, maxChars: Int = 36): String {
    val clean = text.replace(Regex("[*#`>\\n]+"), " ").trim()
    val limit = minOf(maxChars.coerceAtLeast(0), clean.length)
    val openParentheses = ArrayDeque<Int>()
    var sentenceEnd = -1
    var clauseEnd = -1
    for (index in 0 until limit) {
        when (clean[index]) {
            '(', '（' -> openParentheses.addLast(index)
            ')', '）' -> openParentheses.removeLastOrNull()
            '。', '！', '？' -> if (openParentheses.isEmpty()) sentenceEnd = index
            '，', '；', '：', '、' -> if (openParentheses.isEmpty()) clauseEnd = index
        }
    }
    if (clean.length == limit && openParentheses.isEmpty()) return clean
    if (sentenceEnd >= 0) return clean.substring(0, sentenceEnd + 1).trim()
    if (clauseEnd > 0) return clean.substring(0, clauseEnd).trimEnd() + "。"

    val prefixLimit = openParentheses.firstOrNull() ?: limit
    if (prefixLimit == 0) return ""
    // The JDK word iterator treats a continuous run of Han characters as a single word.
    val lastScript = Character.UnicodeScript.of(clean.codePointBefore(prefixLimit))
    val wordEnd = if (lastScript == Character.UnicodeScript.HAN) {
        prefixLimit
    } else {
        val words = BreakIterator.getWordInstance(Locale.SIMPLIFIED_CHINESE).apply { setText(clean) }
        if (words.isBoundary(prefixLimit)) prefixLimit else words.preceding(prefixLimit)
    }
    if (wordEnd <= 0) return ""
    val graphemes = BreakIterator.getCharacterInstance(Locale.SIMPLIFIED_CHINESE).apply { setText(clean) }
    val safeEnd = if (graphemes.isBoundary(wordEnd)) wordEnd else graphemes.preceding(wordEnd)
    return clean.substring(0, safeEnd.coerceAtLeast(0)).trimEnd()
}

class TurnPreemptedException(message: String) : CancellationException(message)

private data class RunningTurnSlot(
    val priority: TurnPriority,
    val job: Job,
)

private data class PendingWatchSpec(
    val goal: String,
    val filter: WatchTriggerFilter?,
    val checkAfterSecs: Long?,
    val expiresInSecs: Long,
)

/**
 * Physical-world stateful `ButlerHarness` (`docs/architecture.md` §4):
 * - 3-segment KV-Cache prompt assembly (`PromptAssembler`);
 * - Bounded `4+1`-step `Perceive -> Verify -> Act -> Finish` coroutine loop;
 * - Priority preemption (`PERIODIC < URGENT < DIRECT_USER < SAFETY`) backed by `base_butler_seq` `action_ledger`;
 * - `set_watch` zero-blocking persistence via `WatchRegistry`;
 * - `RiskRouter` fast-track 0ms hardware safety bypass + 6s/16s/18s hard-deadline independent verification.
 */
class ButlerHarness(
    val engine: MilocoEngine,
    private val llmBackend: InferenceBackend,
    val memoryManager: EpistemicMemoryManager = EpistemicMemoryManager(engine.store),
    val riskRouter: RiskRouter = RiskRouter(engine.store, llmBackend),
    val watchRegistry: WatchRegistry = WatchRegistry(engine.store),
    val semanticWatchEvaluator: SemanticWatchEvaluator = SemanticWatchEvaluator(engine.store),
    dreamingJob: DreamingJob? = null,
    val weatherService: WeatherService = WeatherService(),
    val publicInfoService: PublicInfoService = PublicInfoService(),
    private val visionDescriber: VisionDescriber? = null,
    private val cameraSource: CameraSource? = null,
    private val frameBytesLookup: suspend (MediaRef) -> ByteArray? = { null },
    private val keyframeDiskCache: KeyframeDiskCache? = null,
    private val speakerAskHandler: suspend (roomId: String, prompt: String) -> String? = { _, _ -> null },
    private val voiceReplySpeakerHandler: (suspend (roomId: String, text: String) -> com.miloco.core.domain.SpeakerSpeakResult)? = null,
    private val memberPhotoLookup: suspend (memberId: String) -> ByteArray? = { null },
    private val homeScopeIdProvider: (suspend () -> String?)? = null,
    private val defaultReasoningEffortProvider: () -> String = { "auto" },
    private val hasActiveClientsProvider: () -> Boolean = { false },
    val fastQaRouter: FastQaDecisionRouter? = null,
    private val localVisionDescriber: (suspend (jpegBytes: ByteArray, cameraLabel: String, userQuestion: String?) -> String?)? = null,
    private val echoGuardProvider: () -> HostSpeakerEchoGuard? = { null },
    private val maxLiveSessionTokens: Int = SessionCompactor.DEFAULT_MAX_LIVE_SESSION_TOKENS,
    private val maxAgentSteps: Int = 8,
    private val maxDailyProactiveVisionFrames: Int = 180,
    private val volatileAudioCache: VolatileSessionAudioCache = VolatileSessionAudioCache(),
    private val dreamingCloudBackend: InferenceBackend? = null,
) {
    val audioCache: VolatileSessionAudioCache get() = volatileAudioCache
    val ambientAudioRing: AmbientAudioRingBuffer = AmbientAudioRingBuffer(
        generationProvider = volatileAudioCache::currentGeneration,
    )
    private val slowLaneMutex = Mutex()
    private val situationMutex = Mutex()
    private val fastQaMutex = Mutex()
    private val localFastQaBackend: InferenceBackend? =
        fastQaRouter?.let { FastQaLocalInferenceBackend(it.executor) }
    val dreamingJob = dreamingJob ?: DreamingJob(
        store = engine.store,
        memoryManager = memoryManager,
        llmBackend = llmBackend,
        fastQaMutex = fastQaMutex,
        cloudPreferredBackend = dreamingCloudBackend,
        localFallbackBackend = localFastQaBackend.takeUnless { llmBackend.isLocalOnDevice },
    )
    val ambientDigestWorker: AmbientConversationDigestWorker = AmbientConversationDigestWorker(
        store = engine.store,
        ringBuffer = ambientAudioRing,
        localBackendProvider = {
            llmBackend.takeIf { it.isLocalOnDevice && it.supportsAudio }
                ?: localFastQaBackend?.takeIf { it.supportsAudio }
        },
        roomNameResolver = { roomId -> engine.worldSummary().topology.roomName(roomId) },
        zoneProvider = { cachedHouseholdZone },
        thermalStageProvider = engine::currentThermalStage,
        isPerceptionPaused = engine::isPerceptionPaused,
        currentAudioGeneration = volatileAudioCache::currentGeneration,
        currentPerceptionGeneration = engine::currentPerceptionGeneration,
        fastQaMutex = fastQaMutex,
    )
    @Volatile
    private var cachedHouseholdZone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val submittedVisionFrameIds = LinkedHashMap<String, Long>(256, 0.75f, true)
    private var visionOutDayKey: String = ""
    private var visionOutCountToday: Int = 0
    private val runningSlot = AtomicReference<RunningTurnSlot?>(null)
    private val recentNotificationWindow = ConcurrentHashMap<String, Long>()
    private val recentSpeechWindow = ConcurrentHashMap<String, Long>()
    private val _liveProgressFlow = MutableStateFlow<LiveButlerProgress?>(null)
    val liveProgressFlow: StateFlow<LiveButlerProgress?> = _liveProgressFlow.asStateFlow()
    private val a2aHttpClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    fun isFastQaAvailable(): Boolean = fastQaRouter?.isAvailable() == true

    fun isFastQaAvailableForAudio(): Boolean = fastQaRouter?.isAvailableForAudio() == true

    fun fastQaHardwareProfile(): com.miloco.core.inference.NativeHardwareProfile? =
        fastQaRouter?.hardwareProfile()

    fun recentFastQaTraces(limit: Int = 32): List<DecisionTrace> =
        fastQaRouter?.recentTraces(limit).orEmpty()

    /**
     * Serializes any external native KV cache operation (such as `/api/audio/transcribe` or atomic
     * debug audio injection + evaluation) against the background FastQA scheduler!
     */
    suspend fun <T> withFastQaLock(block: suspend () -> T): T = fastQaMutex.withLock { block() }

    @Volatile
    var notificationDelegation: NotificationDelegationState = NotificationDelegationState()
        private set

    init {
        engine.registerSessionAudio(volatileAudioCache, llmBackend::resetSessionKvCache)
        engine.registerAmbientAudioRingBuffer(ambientAudioRing)
        fastQaRouter?.let { engine.registerSessionKvResetter(it::resetNativeCache) }
        // Wire live WebSocket alert emission so `companion_ws_push` delivers real WS events to clients & UI!
        riskRouter.addOrReplaceChannel(
            object : NotificationChannel {
                override val channelName: String = "companion_ws_push"
                override val worksOfflineLan: Boolean = true
                override suspend fun deliverAlert(severity: String, title: String, body: String) {
                    engine.emitEmergencyAlertWs(severity, title, body)
                }
            },
        )
    }

    fun updateNotificationDelegation(state: NotificationDelegationState) {
        notificationDelegation = state
    }

    /**
     * Launches the full production Butler Agent supervisor inside `scope` (`HostRuntime`):
     * 1) Fast-track 0ms `SAFETY_ALERT` hardware bypass & event-driven `WatchRegistry` resumption via `engine.wsEvents`;
     * 2) Dual-paced `GateModel` + `runWakeTurn` scheduler;
     * 3) 15-second timed-watch poller + once-per-night `DreamingJob` consolidation (`03:00..04:59`).
     */
    fun launchHarnessSupervisor(
        scope: CoroutineScope,
        gateModel: GateModel? = null,
    ): Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        // 1. Live event listener: subscribe eagerly (UNDISPATCHED) BEFORE any suspension so boot-time
        //    driver attach/restore SAFETY_ALERT events are NEVER missed on replay=0 `engine.wsEvents`!
        launch(start = CoroutineStart.UNDISPATCHED) {
            engine.wsEvents.collect { wsEv ->
                if (wsEv is WsEvent.EventIngested) {
                    val ev = wsEv.event
                    if (ev.salience == Salience.SAFETY_ALERT) {
                        launch { runCatching { handleFastTrackSafetyEvent(ev) } }
                    }
                    val matchedWatch = watchRegistry.matchIncomingEvent(ev)
                    if (matchedWatch != null) {
                        launch {
                            runCatching {
                                runWakeTurn(
                                    reason = WakeReason.ImmediateWake(listOf(ev.ingestSeq)),
                                    resumedWatch = matchedWatch,
                                )
                            }.onFailure { err ->
                                // Restore preempted/failed watch back into live WatchRegistry so the reminder is never dropped!
                                if (err is TurnPreemptedException || err !is CancellationException) {
                                    runCatching { watchRegistry.registerWatch(matchedWatch) }
                                }
                            }
                        }
                    }
                    if (!engine.isPerceptionPaused()) {
                        launch {
                            val semHits = runCatching {
                                evaluateSemanticWatchesForEvent(ev)
                            }.getOrDefault(emptyList())
                            for (hit in semHits) {
                                runCatching {
                                    runWakeTurn(
                                        reason = WakeReason.ImmediateWake(listOf(ev.ingestSeq)),
                                        triggeredSemanticWatch = hit,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        val dueOnBoot = runCatching { recoverStateOnStartup() }.getOrDefault(emptyList())
        for (watchEp in dueOnBoot) {
            launch {
                runCatching { runWakeTurn(WakeReason.ManualTick, resumedWatch = watchEp) }
                    .onFailure { err ->
                        if (err is TurnPreemptedException || err !is CancellationException) {
                            runCatching { watchRegistry.registerWatch(watchEp) }
                        }
                    }
            }
        }

        // 2. Timed watches + scheduled reminders + nightly Dreaming poller
        launch {
            val lastDreamDayKey = AtomicReference("")
            var nightlyDream: Job? = null
            while (isActive) {
                delay(15_000L)
                val now = System.currentTimeMillis()
                for (due in watchRegistry.pollDueTimedWatches(now)) {
                    runCatching { runWakeTurn(WakeReason.PeriodicTick, resumedWatch = due, nowMs = now) }
                        .onFailure { err ->
                            if (err is TurnPreemptedException || err !is CancellationException) {
                                runCatching { watchRegistry.registerWatch(due) }
                            }
                        }
                }
                for (dueReminder in pollAndAdvanceDueReminders(now)) {
                    dispatchReminderWithPresenceGate(dueReminder, now)
                }
                flushDeferredRemindersIfOccupied(now)
                // Opportunistic low-priority ambient audio text distillation (live-wake preemptible, yields to FastQA).
                launch(Dispatchers.IO) {
                    runCatching { flushPendingAmbientDigests(nowMs = now) }
                }
                val zdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(now), householdZoneId())
                val dayKey = "${zdt.year}-${zdt.dayOfYear}"
                if (zdt.hour in 3..4 && dayKey != lastDreamDayKey.get() && nightlyDream?.isActive != true) {
                    nightlyDream = launch(Dispatchers.IO) {
                        try {
                            val ov = engine.overview(now)
                            val report = dreamingJob.runIfEligible(zdt.hour, ov.houseMode, ov.isCharging,
                                batteryPercent = 85, tempCelsius = ov.batteryTempCelsius, nowMs = now)
                            if (report.ran) lastDreamDayKey.set(dayKey)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // The next eligible poll retries. Reminders on the parent coroutine keep running.
                        }
                    }
                }
                // Opportunistic 30-min home weather cache refresh (internally short-circuits in <1ms while fresh!)
                runCatching {
                    val prof = engine.store.getKv<HouseholdProfile>(KV_HOUSEHOLD_PROFILE)
                    if (prof != null && prof.hasLocationConfigured()) {
                        weatherService.getOrRefreshHomeWeather(
                            store = engine.store,
                            profile = prof,
                            egressPolicy = engine.worldSummary().egressPolicy,
                            forceRefresh = false,
                            nowMs = now,
                        )
                    }
                }
            }
        }

        // 2.5 Unified adaptive external real-driver (MIoT / Home Assistant) & LAN Wi-Fi presence poller:
        // - Fast property-only delta poll: 4s when Web UI clients connected or within 15s of a device command, 15s idle;
        // - Full topology/discovery sync: every 5 minutes; exponential backoff on repeated errors.
        launch {
            var lastFullSyncMs = System.currentTimeMillis()
            var consecutiveErrors = 0
            while (isActive) {
                val now = System.currentTimeMillis()
                val stage = runCatching { engine.overview(now).thermalStage }.getOrDefault(ThermalStage.NORMAL)
                val activeWindow = hasActiveClientsProvider() || (now - engine.lastDeviceCommandAtMs) in 0L..15_000L
                val baseDelayMs = when {
                    stage != ThermalStage.NORMAL -> 20_000L
                    activeWindow -> 4_000L
                    else -> 15_000L
                }
                val backoffMs = if (consecutiveErrors > 0) minOf(60_000L, baseDelayMs * (1L shl consecutiveErrors.coerceAtMost(3))) else baseDelayMs
                delay(backoffMs)
                val pollNow = System.currentTimeMillis()
                val needFullSync = (pollNow - lastFullSyncMs) >= 300_000L
                val ok = runCatching {
                    engine.pollExternalSourcesOnce(pollNow, fastOnly = !needFullSync)
                }.isSuccess
                if (ok && engine.lastExternalPollError == null) {
                    consecutiveErrors = 0
                    if (needFullSync) lastFullSyncMs = pollNow
                } else {
                    consecutiveErrors = (consecutiveErrors + 1).coerceAtMost(4)
                }
            }
        }

        // 3. Dual-paced perception -> unified FastQA Decision Hub (when local Gemma 4 is loaded) or fallback wake loop.
        // Avoid double-gating: when fastQaRouter is attached, bypass legacy gateModel pre-advancing gateSeq before FastQA!
        val effectiveSchedulerGate = if (fastQaRouter != null) null else gateModel
        val schedJob = engine.launchScheduler(scope = this, gateModel = effectiveSchedulerGate) { reason ->
            if (fastQaRouter != null && reason !is WakeReason.SafetyAlert) {
                engine.pruneExpiredInMemoryAudioAndAnnotate()
                val stage = engine.currentThermalStage()
                val hasPendingAudio = engine.hasPendingInMemoryAudio()
                if (stage == ThermalStage.CRITICAL) {
                    // Overheat protection (>46°C): never fall through to background `runWakeTurn`!
                    // Annotate & discard pending volatile PCM cleanly so EARS never stays stuck on "待判别".
                    if (hasPendingAudio) {
                        val drainedMaxSeq = engine.discardPendingInMemoryAudio("高温保护暂停 FastQA 判别")
                        if (drainedMaxSeq != null) {
                            engine.commitGateOnlyCursor(drainedMaxSeq)
                        }
                    }
                    return@launchScheduler
                }
                var ready = if (hasPendingAudio) fastQaRouter.isAvailableForAudio() else fastQaRouter.isAvailable()
                if (!ready && hasPendingAudio) {
                    // Wait cleanly for `:inference` worker cold-load/respawn (bounded wall-clock 15s) instead of
                    // swallowing live volatile PCM audio with a text-only System-2 fallback turn!
                    val deadlineMs = System.currentTimeMillis() + 15_000L
                    while (!ready && System.currentTimeMillis() < deadlineMs && engine.hasPendingInMemoryAudio()) {
                        val remainingMs = (deadlineMs - System.currentTimeMillis()).coerceAtLeast(1L)
                        ready = withTimeoutOrNull(remainingMs) {
                            fastQaRouter.executor.refreshAvailability(allowThrottled = true)
                        } == true
                        if (ready) break
                        val sleepMs = (deadlineMs - System.currentTimeMillis()).coerceAtMost(1_000L)
                        if (sleepMs > 0L) delay(sleepMs)
                    }
                } else if (!ready && stage == ThermalStage.NORMAL) {
                    ready = fastQaRouter.executor.refreshAvailability(allowThrottled = false)
                }
                val isLocalPrimary = llmBackend.prefersLocalInference
                if (ready) {
                    processFastQaCycle(nowMs = System.currentTimeMillis())
                } else if (hasPendingAudio) {
                    // Worker still unavailable after bounded wait: discard only on CRITICAL thermal state;
                    // otherwise retain fresh volatile PCM within its 90s privacy TTL (annotated on expiry if unhandled).
                    if (engine.currentThermalStage() == ThermalStage.CRITICAL) {
                        val drainedMaxSeq = engine.discardPendingInMemoryAudio("高温保护暂停 FastQA 判别")
                        if (drainedMaxSeq != null) engine.commitGateOnlyCursor(drainedMaxSeq)
                    }
                } else if (stage == ThermalStage.THROTTLED) {
                    // Background non-audio vision/IoT wakes stay paused during THROTTLED without spamming NO_OP episodes.
                } else if (isLocalPrimary) {
                    // Local primary model is still cold-loading on startup: skip premature text-only boot episode!
                } else if (reason is WakeReason.PeriodicTick && gateModel != null) {
                    val decision = engine.runGatePass(gateModel)
                    if (decision.shouldWakeButler) {
                        runWakeTurn(reason)
                    }
                } else {
                    runWakeTurn(reason)
                }
            } else {
                runWakeTurn(reason)
            }
        }
        schedJob.join()
    }

    /**
     * Startup crash recovery (`docs/architecture.md` §3.2.3):
     * 1) Recovers in-flight `pending_emergencies` (immediately alarming if past `deadlineMs`);
     * 2) Recovers persisted `WATCHING` episodes (returning any watches that became due during downtime).
     */
    suspend fun recoverStateOnStartup(nowMs: Long = System.currentTimeMillis()): List<EpisodeRecord> {
        val worldText = engine.worldSummary().toString().take(1500)
        val policy = engine.worldSummary().egressPolicy
        riskRouter.recoverPendingEmergencies(worldText, policy, nowMs)
        memoryManager.syncOverrideConstraintsFromStore(nowMs)
        return watchRegistry.recoverFromStore(nowMs)
    }

    /**
     * Fast-track 0ms bypass for physical `Salience.SAFETY_ALERT` events (`docs/architecture.md` §4.4.1).
     */
    suspend fun handleFastTrackSafetyEvent(event: PerceptEvent, nowMs: Long = System.currentTimeMillis()) {
        if (event.salience == Salience.SAFETY_ALERT) {
            riskRouter.triggerHardwareFastTrack(
                roomId = event.roomId,
                title = "物理硬安防传感器快轨告警 (${event.roomId ?: "全屋"})",
                body = event.summary,
                nowMs = nowMs,
                category = classifyHardwareAlarmCategory(event, event.summary),
            )
        }
    }

    /**
     * Evaluates active `SemanticWatchRule`s against an incoming event, enriching real camera
     * `VISION` frame-diff events with an objective VLM caption (when `visionDescriber` is configured
     * and an enabled watch targets that camera/room) so visual watches work end-to-end on real frames!
     */
    suspend fun evaluateSemanticWatchesForEvent(
        event: PerceptEvent,
        nowMs: Long = event.eventTimeMs,
    ): List<SemanticWatchTriggerHit> {
        var extraCaption: String? = null
        val media = event.mediaRef
        val describer = visionDescriber
        if (event.modality == Modality.VISION &&
            media != null &&
            media.captionHint.isNullOrBlank() &&
            semanticWatchEvaluator.hasMatchingEnabledRule(event)
        ) {
            val policy = engine.worldSummary().egressPolicy
            if (describer != null && policy.canSendKeyframes) {
                extraCaption = runCatching {
                    describer.describeKeyframes(listOf(media), frameBytesLookup, policy).firstOrNull()
                }.getOrNull()
            }
            // Codex #19: Pure-local fallback using on-device Gemma 4 mmproj when cloud keyframe egress is off or no cloud VisionDescriber!
            if (extraCaption.isNullOrBlank()) {
                val localDesc = localVisionDescriber
                val router = fastQaRouter
                if (localDesc != null || (router != null && router.isAvailable())) {
                    val bytes = runCatching { frameBytesLookup(media) }.getOrNull()?.takeIf { it.isNotEmpty() }
                    if (bytes != null) {
                        val camLabel = engine.worldSummary().topology.cameras
                            .firstOrNull { it.id == media.cameraId }?.name ?: media.cameraId
                        extraCaption = runCatching {
                            if (localDesc != null) {
                                withFastQaLock { localDesc(bytes, camLabel, null) }
                            } else {
                                withFastQaLock { router?.describeLocalImage(bytes, camLabel) }
                            }
                        }.getOrNull()
                    }
                }
            }
        }
        return semanticWatchEvaluator.evaluateEvent(event, nowMs = nowMs, extraCaption = extraCaption)
    }

    private suspend fun householdZoneId(): ZoneId {
        val raw = runCatching {
            engine.store.getKv<HouseholdProfile>(KV_HOUSEHOLD_PROFILE)?.locationTimezone?.trim()
        }.getOrNull()
        return (raw?.takeIf { it.isNotEmpty() }?.let { runCatching { ZoneId.of(it) }.getOrNull() }
            ?: ZoneId.of("Asia/Shanghai")).also { cachedHouseholdZone = it }
    }

    private fun localContextTokenLimit(): Int? =
        fastQaRouter?.hardwareProfile()?.loadedContextTokens?.takeIf { it > 0 }
            ?: (llmBackend as? SupervisorIsolatedInferenceClient)?.latestHardwareProfile()?.loadedContextTokens?.takeIf { it > 0 }
            ?: (llmBackend as? UnifiedLocalChatBackend)?.hardwareProfile()?.loadedContextTokens?.takeIf { it > 0 }

    /**
     * Runs the low-priority, live-wake-preemptible ambient audio text distiller on any room whose
     * RAM ring buffer has reached silence (`>= 25s`), active duration (`>= 45s`), or `forceFlush = true`.
     */
    suspend fun flushPendingAmbientDigests(
        nowMs: Long = System.currentTimeMillis(),
        roomIdFilter: String? = null,
        silenceTriggerMs: Long = 25_000L,
        activeDurationTriggerMs: Long = 45_000L,
        forceFlush: Boolean = false,
    ): AmbientConversationDigestWorker.FlushResult {
        runCatching { householdZoneId() }
        return ambientDigestWorker.flushReadyDigests(
            nowMs = nowMs,
            roomIdFilter = roomIdFilter,
            silenceTriggerMs = silenceTriggerMs,
            activeDurationTriggerMs = activeDurationTriggerMs,
            forceFlush = forceFlush,
        )
    }

    /** Public read-only weather query exposed both to the Butler `get_weather` tool and to `/mcp`. */
    suspend fun queryWeatherPublicReadOnly(
        city: String? = null,
        forceRefresh: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): String {
        val cityArg = city?.trim().orEmpty()
        val egressPolicy = engine.worldSummary().egressPolicy
        val zone = householdZoneId()
        val cacheFmt = java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(zone)
        fun formatFreshness(snap: com.miloco.core.domain.HouseholdWeatherSnapshot): String {
            val ageMs = (nowMs - snap.fetchedAtMs).coerceAtLeast(0L)
            return if (ageMs <= 120_000L) "最新" else "缓存于 ${cacheFmt.format(Instant.ofEpochMilli(snap.fetchedAtMs))}"
        }
        if (!egressPolicy.canUsePublicReadOnlyTools) {
            if (cityArg.isNotEmpty()) {
                // Codex #28: NEVER return home's cached weather when user explicitly requested a different city!
                return "WEATHER_UNAVAILABLE: 当前已关闭公开联网工具或处于离线模式，无法查询「$cityArg」的实时天气"
            }
            val cached = runCatching {
                engine.store.getKv<com.miloco.core.domain.HouseholdWeatherSnapshot>(WeatherService.KV_HOUSEHOLD_WEATHER)
            }.getOrNull()
            return if (cached != null) {
                "WEATHER_CACHED_ZERO_EGRESS:\n${cached.formatCompactForPrompt("离线${formatFreshness(cached)}")}"
            } else {
                "WEATHER_UNAVAILABLE: 当前处于纯本地零出网模式且暂无本地天气缓存"
            }
        }
        if (cityArg.isNotEmpty()) {
            val geo = weatherService.resolveLocation(cityArg)
                ?: return "WEATHER_LOCATION_NOT_FOUND: 无法解析城市/地区 '$cityArg'"
            val snap = runCatching {
                weatherService.fetchWeather(
                    latitude = geo.latitude,
                    longitude = geo.longitude,
                    locationLabel = geo.displayLabel(),
                    timezone = geo.timezone,
                    nowMs = nowMs,
                )
            }.getOrNull()
            return if (snap != null) {
                "WEATHER_OK:\n${snap.formatCompactForPrompt("最新")}"
            } else {
                "WEATHER_UNAVAILABLE: 暂时无法拉取 '${geo.displayLabel()}' 的实时天气"
            }
        }
        val profile = engine.store.getKv<HouseholdProfile>(KV_HOUSEHOLD_PROFILE)
        if (profile == null || !profile.hasLocationConfigured()) {
            return "WEATHER_LOCATION_UNSET: 尚未设置家庭所在城市。请询问住户所在城市（如北京海淀/上海/深圳），并调用 update_household_profile(locationCity=...) 保存后再查天气"
        }
        val snap = weatherService.getOrRefreshHomeWeather(
            store = engine.store,
            profile = profile,
            egressPolicy = egressPolicy,
            forceRefresh = forceRefresh,
            nowMs = nowMs,
        )
        return if (snap != null) {
            "WEATHER_OK:\n${snap.formatCompactForPrompt(formatFreshness(snap))}"
        } else {
            "WEATHER_UNAVAILABLE: 暂时无法拉取 ${profile.formattedLocationLabel()} 的天气数据"
        }
    }

    suspend fun activeHomeScopeId(): String {
        val dynamicScope = runCatching { homeScopeIdProvider?.invoke()?.trim()?.takeIf { it.isNotEmpty() } }.getOrNull()
        return dynamicScope ?: engine.worldSummary().topology.homeId.trim().ifEmpty { "home_default" }
    }

    private fun situationKvKey(scopeId: String): String =
        "living_situation_state_v1_${scopeId.replace(Regex("[^a-zA-Z0-9_-]"), "_")}"

    suspend fun currentLivingSituation(nowMs: Long = System.currentTimeMillis()): LivingSituationState =
        situationMutex.withLock {
            val scopeId = activeHomeScopeId()
            val stored = runCatching {
                engine.store.getKv<LivingSituationState>(situationKvKey(scopeId))
            }.getOrNull()
            (stored ?: LivingSituationState(homeScopeId = scopeId)).pruneExpired(nowMs)
        }

    suspend fun updateLivingSituation(
        expectedHomeScopeId: String,
        nowMs: Long = System.currentTimeMillis(),
        transform: (LivingSituationState) -> LivingSituationState,
    ): LivingSituationState? = situationMutex.withLock {
        val currentScope = activeHomeScopeId()
        if (currentScope != expectedHomeScopeId) {
            return@withLock null // Guard against stale in-flight write after switching Xiaomi homes!
        }
        val key = situationKvKey(currentScope)
        val existing = (runCatching { engine.store.getKv<LivingSituationState>(key) }.getOrNull()
            ?: LivingSituationState(homeScopeId = currentScope)).pruneExpired(nowMs)
        val updated = transform(existing).copy(homeScopeId = currentScope, updatedAtMs = nowMs).pruneExpired(nowMs)
        engine.store.setKv(key, updated)
        updated
    }

    /**
     * Detects which room currently has an awake resident (`null` if AWAY/SLEEP or whole house appears vacant).
     */
    suspend fun detectActiveOccupiedRoom(
        world: com.miloco.core.domain.WorldSummaryView? = null,
        situation: LivingSituationState? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): String? {
        val w = world ?: engine.worldSummary()
        if (w.houseMode == HouseMode.AWAY || w.houseMode == HouseMode.SLEEP) return null
        val sit = (situation ?: currentLivingSituation(nowMs)).pruneExpired(nowMs)

        // 1. Fresh LivingSituationState PRESENT room (within 2 hours)
        val sitRoom = sit.roomSituations.values
            .filter { it.occupancyState == "PRESENT" && (nowMs - it.updatedAtMs) in 0L..(2 * 3_600_000L) }
            .maxByOrNull { it.updatedAtMs }
        if (sitRoom != null) return sitRoom.roomId

        // 2. Hardware blackboard occupancy (radar / manual switch / recent verified percept within 2h),
        // respecting any NEWER LivingSituationState ABSENT assessment so empty rooms aren't held stale!
        val bbRoom = w.rooms
            .filter { room ->
                val occ = room.occupancy
                if (occ?.status != OccupancyStatus.OCCUPIED) return@filter false
                val fresh = (nowMs - occ.lastActivityMs) in 0L..(2 * 3_600_000L)
                if (!fresh) return@filter false
                val sitOverride = sit.roomSituations[room.roomId]
                val newerAbsent = sitOverride != null &&
                    sitOverride.occupancyState == "ABSENT" &&
                    sitOverride.updatedAtMs > occ.lastActivityMs
                !newerAbsent
            }
            .maxByOrNull { it.occupancy?.lastActivityMs ?: 0L }
        if (bbRoom != null) return bbRoom.roomId

        // 3. Recent verified human speech or manual switch override within last 30 minutes
        // (NEVER treat raw empty-room VISION ticks, transient impulses, or unverified raw PCM as confirmed occupancy!)
        return engine.recentEvents(25)
            .firstOrNull { ev ->
                if ((nowMs - ev.eventTimeMs) !in 0L..(30 * 60_000L) || ev.roomId.isNullOrBlank()) {
                    return@firstOrNull false
                }
                when (ev.modality) {
                    Modality.HUMAN_OVERRIDE -> true
                    Modality.AUDIO -> {
                        val isTransient = (ev.payload["is_transient_impulse"] as? JsonPrimitive)?.booleanOrNullCompat() == true
                        val isRawPcm = (ev.payload["in_memory_pcm16k"] as? JsonPrimitive)?.booleanOrNullCompat() == true
                        val hasTranscript = !ev.payload["transcript"]?.jsonPrimitive?.contentOrNull.isNullOrBlank()
                        !isTransient && (!isRawPcm || hasTranscript)
                    }
                    else -> false
                }
            }?.roomId
    }

    /**
     * Presence-gated reminder dispatcher:
     * - If house is AWAY/SLEEP or nobody is currently present in any room -> persists `DEFERRED_ABSENT` (0 speaker TTS!).
     * - If a resident is present -> delivers in the resident's actual active room; falls back deterministically ONLY on real failure.
     */
    suspend fun dispatchReminderWithPresenceGate(
        reminder: ScheduledReminder,
        nowMs: Long = System.currentTimeMillis(),
    ): String {
        val world = engine.worldSummary()
        val scopeId = activeHomeScopeId()
        val sit = currentLivingSituation(nowMs)
        val activeRoom = detectActiveOccupiedRoom(world, sit, nowMs)
        if (activeRoom == null) {
            updateLivingSituation(scopeId, nowMs) { cur ->
                val kept = cur.deferredReminders.filterNot { it.reminderId == reminder.reminderId }
                cur.copy(
                    deferredReminders = (kept + DeferredReminderOccurrence(
                        reminderId = reminder.reminderId,
                        title = reminder.title,
                        instruction = reminder.instruction,
                        roomId = reminder.roomId,
                        dueAtMs = nowMs,
                        expiresAtMs = nowMs + 2 * 3_600_000L,
                        reason = "DEFERRED_ABSENT",
                    )).takeLast(10),
                )
            }
            return "DEFERRED_ABSENT"
        }

        // Always route reminder to the resident's ACTUAL occupied room (`activeRoom`), not a stale/empty preset room!
        val deliveredByButler = runCatching {
            val ep = runWakeTurn(
                reason = WakeReason.PeriodicTick,
                triggeredReminder = reminder.copy(roomId = activeRoom),
                nowMs = nowMs,
            )
            ep.actionsTaken.any {
                it.startsWith("ask_speaker(") ||
                    it.startsWith("voice_reply_speaker(") ||
                    it.startsWith("notify(")
            }
        }.getOrDefault(false)

        if (!deliveredByButler) {
            val fallbackOk = runCatching {
                deliverGuaranteedReminderFallback(reminder, overrideRoomId = activeRoom, nowMs = nowMs)
            }.getOrDefault(false)
            if (fallbackOk) return "DELIVERED_FALLBACK"
            // Codex #20: Never silently drop a failed due reminder — enqueue RETRY_FAILED for bounded retry!
            updateLivingSituation(scopeId, nowMs) { cur ->
                val kept = cur.deferredReminders.filterNot { it.reminderId == reminder.reminderId }
                cur.copy(
                    deferredReminders = (kept + DeferredReminderOccurrence(
                        reminderId = reminder.reminderId,
                        title = reminder.title,
                        instruction = reminder.instruction,
                        roomId = activeRoom,
                        dueAtMs = nowMs,
                        expiresAtMs = nowMs + 2 * 3_600_000L,
                        reason = "RETRY_FAILED",
                    )).takeLast(10),
                )
            }
            return "DELIVERY_FAILED"
        }
        return "DELIVERED"
    }

    suspend fun flushDeferredRemindersIfOccupied(nowMs: Long = System.currentTimeMillis()): Int {
        val scopeId = activeHomeScopeId()
        val sit = currentLivingSituation(nowMs)
        if (sit.deferredReminders.isEmpty()) return 0
        val activeRoom = detectActiveOccupiedRoom(engine.worldSummary(), sit, nowMs) ?: return 0
        val toDeliver = sit.deferredReminders.filter { it.expiresAtMs > nowMs }
        if (toDeliver.isEmpty()) return 0
        var delivered = 0
        val deliveredIds = HashSet<String>()
        for (def in toDeliver) {
            val synthetic = ScheduledReminder(
                reminderId = def.reminderId,
                title = def.title,
                instruction = "${def.instruction}（此前你不在屋里已暂缓，现在顺便提醒你）",
                nextTriggerAtMs = def.dueAtMs,
                roomId = activeRoom,
                createdAtMs = def.dueAtMs,
                updatedAtMs = nowMs,
            )
            val res = dispatchReminderWithPresenceGate(synthetic, nowMs)
            if (res.startsWith("DELIVERED")) {
                delivered += 1
                deliveredIds.add(def.reminderId)
            }
        }
        if (deliveredIds.isNotEmpty()) {
            updateLivingSituation(scopeId, nowMs) { cur ->
                cur.copy(deferredReminders = cur.deferredReminders.filterNot { it.reminderId in deliveredIds })
            }
        }
        return delivered
    }

    /**
     * Passive 90-second conversation/visual observer turn:
     * Runs strictly with `SITUATION_OBSERVER_ONLY_TOOLS` (`update_situation_state` + `finish_turn` ONLY —
     * ZERO device control, ZERO scene execution, ZERO profile mutation!) so casual room conversation
     * updates the Butler's Living Situation Model safely without ever triggering switches or scenes.
     */
    suspend fun runPassiveSituationDigest(nowMs: Long = System.currentTimeMillis()): EpisodeRecord? {
        if (engine.isPerceptionPaused()) return null
        val ov = engine.overview(nowMs)
        if (ov.pendingButlerEventCount <= 0L) return null
        return runWithPriorityPreemption(TurnPriority.PERIODIC) {
            val baseButlerSeq = engine.overview(nowMs).butlerSeq
            val packet = engine.prepareButlerWakePacket(WakeReason.PeriodicTick, nowMs)
            val turnStartSeq = maxOf(packet.toSeq, engine.overview(nowMs).latestIngestSeq)
            val record = executeBoundedLoop(
                priority = TurnPriority.PERIODIC,
                callerRole = MemberRole.MEMBER,
                baseButlerSeq = baseButlerSeq,
                turnStartSeq = turnStartSeq,
                packet = packet,
                directUserRequest = null,
                resumedWatch = null,
                inputChannel = ButlerInputChannel.PASSIVE_OBSERVER,
                nowMs = nowMs,
            )
            engine.commitButlerWakePacket(packet, nowMs)
            record
        }
    }

    /**
     * Deterministic local fallback for due `ScheduledReminder`s when the LLM turn fails,
     * is preempted, or answers in plain text without invoking a delivery tool.
     */
    suspend fun deliverGuaranteedReminderFallback(
        reminder: ScheduledReminder,
        overrideRoomId: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val title = "定时提醒：${reminder.title}"
        val body = reminder.instruction
        val activeRoom = overrideRoomId ?: detectActiveOccupiedRoom(nowMs = nowMs)
        var deliveredAny = false
        if (activeRoom != null && !isRoomVoiceBlocked(activeRoom, nowMs)) {
            val speech = "$title，$body".take(60)
            val customVoice = voiceReplySpeakerHandler
            if (customVoice != null) {
                if (runCatching { customVoice(activeRoom, speech) }.getOrNull()?.spoken == true) {
                    deliveredAny = true
                }
            } else {
                if (runCatching { speakerAskHandler(activeRoom, speech) }.getOrNull() != null) {
                    deliveredAny = true
                }
            }
        }
        val targetChannelNames = setOf("companion_ws_push", "local_host_siren_red_flash")
        for (ch in riskRouter.registeredChannels().filter { it.channelName in targetChannelNames }) {
            if (runCatching { ch.deliverAlert("IMPORTANT", title, body) }.isSuccess) {
                deliveredAny = true
            }
        }
        return deliveredAny
    }

    suspend fun pollAndAdvanceDueReminders(nowMs: Long = System.currentTimeMillis()): List<ScheduledReminder> {
        val zone = householdZoneId()
        val enabled = engine.store.listScheduledReminders(onlyEnabled = true)
        val due = ArrayList<ScheduledReminder>()
        for (rule in enabled) {
            if (rule.nextTriggerAtMs <= nowMs) {
                // Persist nextTriggerAtMs / ONE_SHOT disable BEFORE executing the turn so crashes never loop!
                val advanced = if (rule.scheduleKind == ReminderScheduleKind.ONE_SHOT) {
                    rule.copy(
                        enabled = false,
                        lastTriggeredAtMs = nowMs,
                        updatedAtMs = nowMs,
                    )
                } else {
                    rule.copy(
                        lastTriggeredAtMs = nowMs,
                        nextTriggerAtMs = ReminderScheduleCalculator.computeNextTriggerMs(rule, nowMs, zone),
                        updatedAtMs = nowMs,
                    )
                }
                engine.store.saveScheduledReminder(advanced)
                due.add(advanced)
            }
        }
        return due
    }

    /**
     * Runs a wake-driven Butler Turn (consuming unconsumed events via `engine.runButlerWakePass` only AFTER
     * preempting any strictly lower-priority in-flight turn).
     */
    suspend fun runWakeTurn(
        reason: WakeReason,
        resumedWatch: EpisodeRecord? = null,
        triggeredReminder: ScheduledReminder? = null,
        triggeredSemanticWatch: SemanticWatchTriggerHit? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): EpisodeRecord {
        val priority = when (reason) {
            is WakeReason.SafetyAlert -> TurnPriority.SAFETY
            is WakeReason.ImmediateWake -> TurnPriority.URGENT
            WakeReason.PeriodicTick, WakeReason.ManualTick -> TurnPriority.PERIODIC
        }
        return runWithPriorityPreemption(priority) {
            val baseButlerSeq = engine.overview(nowMs).butlerSeq
            val packet = engine.prepareButlerWakePacket(reason, nowMs)
            val turnStartSeq = maxOf(packet.toSeq, engine.overview(nowMs).latestIngestSeq)
            val recentAudioEvents = engine.recentEvents(40).associateBy { it.ingestSeq }
            val hasUnconsumedTranscribedAudio = packet.timeline.any { entry ->
                if (entry.isLookbackContext || entry.modality != Modality.AUDIO) return@any false
                val ev = recentAudioEvents[entry.ingestSeq]
                val isRawPcm = (ev?.payload?.get("in_memory_pcm16k") as? JsonPrimitive)?.booleanOrNullCompat() == true
                val hasTranscript = !ev?.payload?.get("transcript")?.jsonPrimitive?.contentOrNull.isNullOrBlank()
                !isRawPcm || hasTranscript
            }
            val wakeChannel = if (hasUnconsumedTranscribedAudio && priority != TurnPriority.SAFETY) {
                ButlerInputChannel.AMBIENT_AUDIO
            } else {
                ButlerInputChannel.BACKGROUND_WAKE
            }
            val wakeRole = if (wakeChannel.isAmbientAudio) MemberRole.MEMBER else MemberRole.ADMIN
            val record = executeBoundedLoop(
                priority = priority,
                callerRole = wakeRole,
                baseButlerSeq = baseButlerSeq,
                turnStartSeq = turnStartSeq,
                packet = packet,
                directUserRequest = null,
                resumedWatch = resumedWatch,
                triggeredReminder = triggeredReminder,
                triggeredSemanticWatch = triggeredSemanticWatch,
                inputChannel = wakeChannel,
                nowMs = nowMs,
            )
            // Commit butlerSeq ONLY after inference completes so preempted/failed turns never drop events!
            engine.commitButlerWakePacket(packet, nowMs)
            record
        }
    }

    /**
     * Unified v6 `FastQA`（「快问快答」/ Decisions）cycle over the causal `(butlerSeq, latestSeq]` bundle:
     * 1. Single Prefill + shared-KV multi-question probing (universal + vision add-ons + audio add-on + follow-up);
     * 2. Silently updates `LivingSituationState` occupancy / sleeping / voice-interrupt flags when images ran;
     * 3. Dispatches the deterministic route (`HARD_SAFETY_FAST_TRACK`, `SEMANTIC_DANGER_VERIFY`,
     *    `SEMANTIC_DANGER_CHECK`, `SILENT_NO_OP`, `SILENT_MEMORIZE`, `LOCAL_SHARED_KV`,
     *    `CLOUD_NATIVE_AUDIO`, or `CLOUD_LOCAL_HANDOFF`) while preserving all RBAC & verification invariants!
     */
    private data class PreCapturedCameraFrame(
        val cameraId: String,
        val cameraName: String,
        val jpegBytes: ByteArray,
        val capturedAtMs: Long,
        val cameraGenerationBefore: Long?,
    )

    private data class RetainedTurnAudio(
        val refId: String,
        val durationMs: Long,
        val generation: Long,
        val transcriptHint: String? = null,
        val capturedLocalOnly: Boolean = true,
    )

    private fun retainTurnAudio(
        pcm: ByteArray,
        nowMs: Long,
        generation: Long,
        transcriptHint: String? = null,
        refId: String = "aud_${nowMs}_${UUID.randomUUID().toString().take(6)}",
        capturedLocalOnly: Boolean = true,
    ): RetainedTurnAudio? {
        val durationMs = pcm.size / 32L
        if (engine.isPerceptionPaused() ||
            !volatileAudioCache.retainAudio(
                audioId = refId,
                pcm16LeBytes = pcm,
                durationMs = durationMs,
                nowMs = nowMs,
                expectedGeneration = generation,
                capturedLocalOnly = capturedLocalOnly,
            )
        ) return null
        return RetainedTurnAudio(refId, durationMs, generation, transcriptHint, capturedLocalOnly = capturedLocalOnly)
    }

    private fun pcmAttachment(pcm: ByteArray, durationMs: Long, localOnly: Boolean = false) =
        ChatAudioAttachment(
            format = "pcm16",
            base64Data = Base64.getEncoder().encodeToString(pcm),
            durationMs = durationMs,
            localOnly = localOnly,
        )

    private fun compactionAudioLookup(nowMs: Long): (SessionTurnEntry) -> ChatAudioAttachment? {
        val generation = volatileAudioCache.currentGeneration()
        return { turn ->
            turn.audioRefId?.takeIf {
                !engine.isPerceptionPaused() && volatileAudioCache.currentGeneration() == generation
            }?.let { id ->
                val localOnly = turn.capturedLocalOnlyAudio || volatileAudioCache.isClipLocalOnly(id, nowMs)
                volatileAudioCache.readAudioPcm(id, nowMs)?.let { pcmAttachment(it, turn.audioDurationMs, localOnly = localOnly) }
            }
        }
    }

    private suspend fun compactIfOverBudget(world: WorldSummaryView, cooldowns: List<CooldownSummary>, nowMs: Long) {
        SessionCompactor.compactIfOverBudget(
            store = engine.store, world = world, activeWatches = watchRegistry.listActiveWatches(),
            activeCooldowns = cooldowns, maxLiveSessionTokens = maxLiveSessionTokens, nowMs = nowMs,
            llmBackend = llmBackend, audioLookup = compactionAudioLookup(nowMs),
            audioCache = volatileAudioCache,
            onCompacted = { volatileAudioCache.deleteAudios(it, nowMs) },
            maxLocalContextTokens = localContextTokenLimit(),
        )
    }

    private sealed interface FastQaDispatchPlan {
        data class Done(val trace: DecisionTrace?) : FastQaDispatchPlan
        data class HandoffToAskButler(
            val trace: DecisionTrace,
            val userRequest: String,
            val roomId: String,
            val perceptionGenBefore: Long,
            val nowMs: Long,
            val audioAttachment: ChatAudioAttachment? = null,
            val preWakeAudioAttachments: List<ChatAudioAttachment> = emptyList(),
            val turnAudio: RetainedTurnAudio? = null,
            val reasoningEffort: String? = null,
            val preCapturedFrame: PreCapturedCameraFrame? = null,
            val capturedLocalOnlyAudio: Boolean = false,
            val capturedLocalOnlyImage: Boolean = false,
            val ambientEnvelope: AmbientTurnEnvelope? = null,
        ) : FastQaDispatchPlan
        data class HandoffToCloudNativeAudio(
            val router: FastQaDecisionRouter,
            val trace: DecisionTrace,
            val prompt: String,
            val roomId: String,
            val wavAttachment: ChatAudioAttachment,
            val preWakeAudioAttachments: List<ChatAudioAttachment> = emptyList(),
            val turnAudio: RetainedTurnAudio,
            val cacheEpochId: Long?,
            val renderedContextFallback: String,
            val bundleToSeq: Long,
            val perceptionGenBefore: Long,
            val nowMs: Long,
        ) : FastQaDispatchPlan
        data class HandoffToWakeTurn(
            val trace: DecisionTrace,
            val bundleToSeq: Long,
            val nowMs: Long,
        ) : FastQaDispatchPlan
        data class HandoffToLocalSharedKvFallback(
            val router: FastQaDecisionRouter,
            val failTrace: DecisionTrace,
            val failNote: String,
            val userRequest: String,
            val roomId: String,
            val wavAttachment: ChatAudioAttachment?,
            val turnAudio: RetainedTurnAudio?,
            val audioGen: Long,
            val perceptionGenBefore: Long,
            val bundleToSeq: Long,
            val nowMs: Long,
        ) : FastQaDispatchPlan
    }

    suspend fun processFastQaCycle(
        roomIdHint: String? = null,
        includeMemberReferences: Boolean = false,
        forceReevaluate: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): DecisionTrace? {
        val audioGen = volatileAudioCache.currentGeneration()
        val plan = fastQaMutex.withLock {
            evaluateFastQaPhaseOneLocked(
                audioGen = audioGen,
                roomIdHint = roomIdHint,
                includeMemberReferences = includeMemberReferences,
                forceReevaluate = forceReevaluate,
                nowMs = nowMs,
            )
        }
        return executeFastQaPhaseTwo(plan)
    }

    /**
     * Atomically ingests ambient audio segments and runs FastQA phase 1 under `fastQaMutex`,
     * then releases `fastQaMutex` BEFORE handing off to System-2 (`askButler` / `runWakeTurn`) so local
     * voice `inspect_camera` mmproj calls never deadlock on `fastQaMutex`.
     */
    suspend fun ingestAndProcessFastQaCycle(
        ingestBlock: suspend () -> Unit,
        roomIdHint: String? = null,
        includeMemberReferences: Boolean = false,
        forceReevaluate: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): DecisionTrace? {
        val audioGen = volatileAudioCache.currentGeneration()
        val plan = fastQaMutex.withLock {
            ingestBlock()
            evaluateFastQaPhaseOneLocked(
                audioGen = audioGen,
                roomIdHint = roomIdHint,
                includeMemberReferences = includeMemberReferences,
                forceReevaluate = forceReevaluate,
                nowMs = nowMs,
            )
        }
        return executeFastQaPhaseTwo(plan)
    }

    private suspend fun executeFastQaPhaseTwo(plan: FastQaDispatchPlan): DecisionTrace? = when (plan) {
        is FastQaDispatchPlan.Done -> plan.trace
        is FastQaDispatchPlan.HandoffToAskButler -> {
            askButlerWithPreCapturedFrame(
                userRequest = plan.userRequest,
                callerRole = MemberRole.MEMBER,
                nowMs = plan.nowMs,
                inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                sourceRoomId = plan.roomId,
                audioAttachment = plan.audioAttachment,
                preWakeAudioAttachments = plan.preWakeAudioAttachments,
                turnAudio = plan.turnAudio,
                reasoningEffortOverride = plan.reasoningEffort,
                expectedPerceptionGen = plan.perceptionGenBefore,
                decisionTraceOverride = plan.trace,
                preCapturedFrame = plan.preCapturedFrame,
                capturedLocalOnlyAudio = plan.capturedLocalOnlyAudio,
                capturedLocalOnlyImage = plan.capturedLocalOnlyImage,
                ambientEnvelope = plan.ambientEnvelope,
            )
            plan.trace
        }
        is FastQaDispatchPlan.HandoffToWakeTurn -> {
            runWakeTurn(
                reason = WakeReason.ImmediateWake(listOf(plan.bundleToSeq)),
                nowMs = plan.nowMs,
            )
            plan.trace
        }
        is FastQaDispatchPlan.HandoffToLocalSharedKvFallback -> {
            // Executed strictly outside `fastQaMutex` so acquiring `slowLaneMutex` inside `askButlerWithPreCapturedFrame`
            // can never AB-BA deadlock with `/clear` (which acquires `slowLaneMutex` -> `fastQaMutex`).
            runCatching {
                askButlerWithPreCapturedFrame(
                    userRequest = plan.userRequest,
                    callerRole = MemberRole.MEMBER,
                    nowMs = plan.nowMs,
                    inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                    sourceRoomId = plan.roomId,
                    audioAttachment = plan.wavAttachment,
                    turnAudio = plan.turnAudio,
                    expectedAudioGeneration = plan.audioGen,
                    expectedPerceptionGen = plan.perceptionGenBefore,
                    decisionTraceOverride = plan.failTrace,
                )
            }.onFailure {
                saveFastQaEpisode(
                    roomId = plan.roomId,
                    decision = TurnDecision.NO_OP,
                    auditSummary = "${plan.failNote}（云端兜底亦不可用）",
                    actionsTaken = listOf("local_shared_kv_failed"),
                    modelUsed = "local:${plan.router.hardwareProfile()?.loadedButlerModelFile ?: "gemma-4-E4B"}",
                    trace = plan.failTrace,
                    nowMs = plan.nowMs,
                )
                engine.commitButlerCursorUpTo(plan.bundleToSeq, WakeReason.ImmediateWake(listOf(plan.bundleToSeq)), plan.nowMs)
            }
            plan.failTrace
        }
        is FastQaDispatchPlan.HandoffToCloudNativeAudio -> {
            val beforeEpId = engine.store.listRecentEpisodes(limit = 1).firstOrNull()?.episodeId
            val nativeRes = runCatching {
                askButlerWithPreCapturedFrame(
                    userRequest = plan.prompt,
                    callerRole = MemberRole.MEMBER,
                    nowMs = plan.nowMs,
                    inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                    sourceRoomId = plan.roomId,
                    audioAttachment = plan.wavAttachment,
                    preWakeAudioAttachments = plan.preWakeAudioAttachments,
                    turnAudio = plan.turnAudio,
                    expectedPerceptionGen = plan.perceptionGenBefore,
                    decisionTraceOverride = plan.trace,
                )
            }
            if (nativeRes.isFailure) {
                nativeRes.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                val latestFailedEp = engine.store.listRecentEpisodes(limit = 1).firstOrNull()
                val alreadyMutated = latestFailedEp != null &&
                    latestFailedEp.episodeId != beforeEpId &&
                    latestFailedEp.actionsTaken.isNotEmpty()
                if (alreadyMutated || engine.isPerceptionPaused() || engine.currentPerceptionGeneration() != plan.perceptionGenBefore ||
                    volatileAudioCache.currentGeneration() != plan.turnAudio.generation
                ) {
                    engine.commitGateOnlyCursor(plan.bundleToSeq)
                    plan.trace.copy(note = "${plan.trace.note} (原生音频轮已产生动作或感知暂停，中止降级重试防重复执行)")
                } else {
                    val handoff = plan.cacheEpochId?.let { epoch ->
                        fastQaMutex.withLock {
                            plan.router.generateCachedLocalHandoff(epoch, maxTokens = 128)
                        }
                    }
                    val fallbackTrace = plan.trace.copy(
                        route = DecisionRoute.CLOUD_LOCAL_HANDOFF,
                        cloudAudioMode = "local_gemma4_transcript_handoff_failover",
                        note = "${plan.trace.note} (原生音频云端失败，已降级为本地转录交接)",
                    )
                    plan.router.recordTrace(fallbackTrace)
                    val transcript = FastQaDecisionRouter.sanitizeVerbatimTranscript(handoff?.text)
                    askButlerWithPreCapturedFrame(
                        userRequest = transcript ?: plan.renderedContextFallback,
                        callerRole = MemberRole.MEMBER,
                        nowMs = plan.nowMs,
                        inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                        sourceRoomId = plan.roomId,
                        expectedPerceptionGen = plan.perceptionGenBefore,
                        decisionTraceOverride = fallbackTrace,
                        turnAudio = plan.turnAudio.copy(transcriptHint = transcript),
                    )
                    fallbackTrace
                }
            } else {
                plan.trace
            }
        }
    }

    /** Caller MUST hold `fastQaMutex` via `withFastQaLock`. */
    private suspend fun evaluateFastQaPhaseOneLocked(
        audioGen: Long,
        roomIdHint: String? = null,
        includeMemberReferences: Boolean = false,
        forceReevaluate: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): FastQaDispatchPlan {
        val router = fastQaRouter ?: return FastQaDispatchPlan.Done(null)
        val perceptionGenBefore = engine.currentPerceptionGeneration()
        val bundle = engine.prepareFastQaContextBundle(nowMs)
        if (bundle.events.isEmpty() && !bundle.hasPhysicalHardAlarm && bundle.latestAudioPcm16Le == null) {
            return FastQaDispatchPlan.Done(null)
        }
        if (engine.isPerceptionPaused() && !bundle.hasPhysicalHardAlarm) {
            return FastQaDispatchPlan.Done(null)
        }
        if (!forceReevaluate &&
            bundle.toSeq <= bundle.previousGateSeq &&
            !bundle.hasPhysicalHardAlarm &&
            bundle.latestAudioPcm16Le == null
        ) {
            return FastQaDispatchPlan.Done(null)
        }

        val world = engine.worldSummary()
        val roomId = bundle.latestAudioRoomId
            ?: roomIdHint
            ?: bundle.events.lastOrNull { !it.roomId.isNullOrBlank() }?.roomId
            ?: "living_room"
        val primaryRoomCameras = world.topology.cameras.filter {
            it.enabled && it.primaryRoom == roomId && !engine.isCameraShutterClosed(it.id)
        }
        val visibleRoomCameras = world.topology.cameras.filter {
            it.enabled && it.primaryRoom != roomId && roomId in it.visibleRooms && !engine.isCameraShutterClosed(it.id)
        }
        val roomCameras = primaryRoomCameras + visibleRoomCameras
        val roomCameraIds = roomCameras.map { it.id }.toSet()
        val roomHasCamera = roomCameras.isNotEmpty()
        // Restrict keyframes STRICTLY to enabled cameras covering `roomId` so rooms without a covering
        // camera never borrow another room's frame and misattribute sleeping/occupancy LivingSituationState!
        // When evaluating an ambient audio clip, keep Pass-1 strictly audio-first (no pre-attached camera JPEGs):
        // empirical Gemma 4 E4B benchmarks show 264 visual tokens dilute 52 audio tokens and collapse `p_need_react`
        // from ~0.97 down to ~0.07..0.20; FastQA Pass-2 still pulls a live frame on demand whenever `p_need_vision`
        // or `p_danger` requires visual context (while preserving Pass-1's acoustic wake/danger scores).
        val hasPendingAudioPcm = (bundle.latestAudioPcm16Le?.size ?: 0) >= 2
        val roomFrameRefs = if (hasPendingAudioPcm) {
            emptyList()
        } else {
            bundle.keyframeRefs.filter { ref -> roomCameraIds.isNotEmpty() && ref.cameraId in roomCameraIds }
        }
        val latestFrameCapturedAtMs = roomFrameRefs.maxOfOrNull { it.capturedAtMs }
        val roomImages = roomFrameRefs
            .mapNotNull { ref ->
                runCatching { frameBytesLookup(ref) }.getOrNull()?.takeIf { it.isNotEmpty() }
            }.takeLast(2)

        // Attach <=4 member reference photos ONLY on demand (e.g. door unlock / occupancy transition / requested)
        val wantRefs = includeMemberReferences ||
            bundle.events.any { ev ->
                ev.modality == Modality.IOT_STATE &&
                    ("unlock" in ev.summary.lowercase() || "开锁" in ev.summary || "门" in ev.summary)
            }
        val memberRefs = if (wantRefs && (roomImages.isNotEmpty() || roomHasCamera)) {
            val prof = runCatching { engine.store.getKv<HouseholdProfile>(KV_HOUSEHOLD_PROFILE) }.getOrNull()
            prof?.members.orEmpty().take(FastQaDecisionRouter.MAX_MEMBER_REFERENCES).mapNotNull { m ->
                val photo = runCatching { memberPhotoLookup(m.id) }.getOrNull()?.takeIf { it.isNotEmpty() }
                if (photo != null) Triple(m.id, m.name.ifBlank { m.id }, photo) else null
            }
        } else {
            emptyList()
        }

        val followUpLookupMs = bundle.latestAudioCapturedAtMs ?: nowMs
        val activeFollowUp = echoGuardProvider()?.activeFollowUp(roomId, followUpLookupMs)
        val inFollowUp = activeFollowUp != null
        val sourceChannel = when {
            bundle.latestAudioPcm16Le != null -> ButlerInputChannel.AMBIENT_AUDIO.name
            roomImages.isNotEmpty() -> "VISION_FRAME"
            else -> ButlerInputChannel.BACKGROUND_WAKE.name
        }

        val roomLiveStateText = buildCompactRoomLiveStateForFastQa(world, roomId)
        val camSource = cameraSource
        var pulledCamSpec: CameraSpec? = null
        var pulledCamGen: Long? = null
        val outcome = router.evaluateAndRoute(
            input = FastQaInputBundle(
                contextText = bundle.renderedContextText,
                roomId = roomId,
                roomName = world.topology.roomName(roomId),
                sourceChannel = sourceChannel,
                imageJpegs = roomImages,
                memberReferences = memberRefs,
                audioPcm16k = bundle.latestAudioPcm16Le,
                audioCapturedAtMs = bundle.latestAudioCapturedAtMs,
                audioAlreadyNormalized = bundle.latestAudioNormalized,
                hasPhysicalHardAlarm = bundle.hasPhysicalHardAlarm,
                roomHasAuthorizedCamera = roomHasCamera,
                inFollowUpWindow = inFollowUp,
                activeFollowUpPrompt = activeFollowUp?.spokenText,
                activeFollowUpExpectsReply = activeFollowUp?.expectsReply == true,
                roomLiveStateText = roomLiveStateText,
                isDirectUser = false,
            ),
            egressPolicy = if (llmBackend.isLocalOnDevice) {
                world.egressPolicy.copy(zeroEgress = true)
            } else {
                world.egressPolicy
            },
            cloudSupportsAudio = !llmBackend.isLocalOnDevice && llmBackend.supportsAudio,
            onDemandTimestampedFramePuller = if (roomHasCamera && camSource != null) {
                { rId ->
                    val cam = world.topology.cameras.firstOrNull {
                        it.enabled && (rId == null || it.primaryRoom == rId) && !engine.isCameraShutterClosed(it.id)
                    } ?: world.topology.cameras.firstOrNull {
                        it.enabled && rId != null && rId in it.visibleRooms && !engine.isCameraShutterClosed(it.id)
                    } ?: roomCameras.firstOrNull()
                    cam?.let { c ->
                        val genBefore = keyframeDiskCache?.currentCameraGeneration(c.id)
                        val frame = runCatching { camSource.captureTimestampedSnapshot(c.id, nowMs) }
                            .getOrNull()
                            ?.takeIf { it.jpegBytes.isNotEmpty() }
                        if (frame != null) {
                            pulledCamSpec = c
                            pulledCamGen = genBefore
                        }
                        frame
                    }
                }
            } else {
                null
            },
            nowMs = nowMs,
        )
        val preCapturedPass2Frame = if (outcome.pulledOnDemandFrame != null && pulledCamSpec != null) {
            PreCapturedCameraFrame(
                cameraId = pulledCamSpec!!.id,
                cameraName = pulledCamSpec!!.name,
                jpegBytes = outcome.pulledOnDemandFrame,
                capturedAtMs = outcome.pulledOnDemandFrameCapturedAtMs ?: nowMs,
                cameraGenerationBefore = pulledCamGen,
            )
        } else {
            null
        }

        val trace = outcome.trace
        val vec = trace.vector

        // HARD PRIVACY REVOCATION GUARD: If resident toggled perceptionPaused while FastQA was running,
        // abort ALL non-hardware-alarm follow-ups (no cached continuation, no memory note, no cloud egress, no actuation!).
        val perceptionRevokedMidFlight = engine.isPerceptionPaused() || volatileAudioCache.currentGeneration() != audioGen ||
            engine.currentPerceptionGeneration() != perceptionGenBefore
        if (perceptionRevokedMidFlight && trace.route != DecisionRoute.HARD_SAFETY_FAST_TRACK) {
            bundle.latestAudioSegmentId?.let { engine.consumeInMemoryAudio(it, nowMs) }
            if (hasPendingAudioPcm) llmBackend.resetSessionKvCache()
            engine.commitGateOnlyCursor(bundle.toSeq)
            return FastQaDispatchPlan.Done(trace.copy(note = "${trace.note} (感知已在评估期间暂停，已丢弃后续动作)"))
        }

        // If FastQA inference failed on a background event, do NOT consume volatile PCM or commit gateSeq
        // as a quiet observation — retain the evidence within its privacy TTL for bounded retry!
        if (outcome.inferenceFailed && trace.route == DecisionRoute.SILENT_NO_OP) {
            bundle.latestAudioSeq?.let { audioSeq ->
                val dur = bundle.latestAudioDurationMs ?: 0L
                engine.annotateEventSummary(
                    audioSeq,
                    "房间环境人声片段（${dur}ms · 本地推理暂未就绪，等待重试）",
                )
            }
            return FastQaDispatchPlan.Done(trace)
        }

        // Annotate evaluated audio event summary in SQLite with factual FastQA routing verdict
        // (zero raw PCM / zero private transcript leak on silent exits) so EARS timeline never stays stuck on "待判别"!
        bundle.latestAudioSeq?.let { audioSeq ->
            val dur = bundle.latestAudioDurationMs ?: 0L
            val kindPrefix = when (bundle.latestAudioTriggerKind) {
                com.miloco.core.fusion.AcousticTriggerKind.TRANSIENT_IMPULSE -> "房间声学突变片段"
                com.miloco.core.fusion.AcousticTriggerKind.DEBUG_INJECTED -> "调试注入原声片段"
                else -> "房间环境人声片段"
            }
            val verdictLabel = when (trace.route) {
                DecisionRoute.SILENT_NO_OP -> "FastQA 静默忽略 (p=${"%.2f".format(vec.pNeedReact)})"
                DecisionRoute.SILENT_MEMORIZE -> "FastQA 静默记忆 (p_mem=${"%.2f".format(vec.pMemorize)})"
                DecisionRoute.LOCAL_SHARED_KV -> "FastQA 命中唤醒 · 转交管家处理 (p=${"%.2f".format(vec.pNeedReact)})"
                DecisionRoute.CLOUD_NATIVE_AUDIO,
                DecisionRoute.CLOUD_LOCAL_HANDOFF,
                DecisionRoute.CLOUD_ONLY_DIRECT,
                -> "FastQA 命中唤醒 · 端云协同处理 (p=${"%.2f".format(vec.pNeedReact)})"
                DecisionRoute.SEMANTIC_DANGER_CHECK,
                DecisionRoute.SEMANTIC_DANGER_VERIFY,
                DecisionRoute.HARD_SAFETY_FAST_TRACK,
                -> "FastQA 触发安全复核 (p_danger=${"%.2f".format(vec.pDanger)})"
            }
            engine.annotateEventSummary(audioSeq, "$kindPrefix（${dur}ms · $verdictLabel）")
        }

        // Silently refresh RoomSituation whenever vision add-ons ran, preserving original frame capture time
        if (vec.peopleCountLabel != null || vec.pSleeping != null || vec.pOkToVoiceInterrupt != null) {
            val visualTs = if (outcome.pulledOnDemandFrame != null) nowMs else (latestFrameCapturedAtMs ?: nowMs)
            updateRoomSituationFromFastQa(roomId, world.topology.roomName(roomId), vec, nowMs, visualTs)
        }

        // Consume volatile PCM segment after evaluation so it is never replayed in subsequent ticks.
        // HARD PRIVACY INVARIANT: If perceptionPaused was toggled mid-FastQA, consumeInMemoryAudio returns null;
        // NEVER fall back to stale bundle PCM bytes!
        val consumedPcm = if (engine.isPerceptionPaused()) {
            bundle.latestAudioSegmentId?.let { engine.consumeInMemoryAudio(it, nowMs) }
            null
        } else if (bundle.latestAudioSegmentId != null) {
            engine.consumeInMemoryAudio(bundle.latestAudioSegmentId!!, nowMs)
        } else {
            bundle.latestAudioPcm16Le
        }

        val segCapturedAtMs = bundle.latestAudioCapturedAtMs ?: nowMs
        val segLocalOnly = bundle.latestAudioCapturedLocalOnly || !world.egressPolicy.canSendAudioAsr
        fun recordAmbientRingSegment() {
            val pcm = consumedPcm ?: return
            if (pcm.size < 2 || engine.isPerceptionPaused() ||
                volatileAudioCache.currentGeneration() != audioGen ||
                engine.currentPerceptionGeneration() != perceptionGenBefore
            ) return
            ambientAudioRing.appendSegment(
                roomId = roomId,
                pcm16LeBytes = pcm,
                capturedAtMs = segCapturedAtMs,
                capturedLocalOnly = segLocalOnly,
                expectedGeneration = audioGen,
            )
        }
        fun snapshotPreWakeAudios(forCloudWav: Boolean): List<ChatAudioAttachment> {
            val pAmb = vec.pNeedAmbientCtx ?: 0f
            val pWake = vec.pWakeWord ?: 0f
            val wantRecentContext = pAmb >= FastQaDecisionRouter.THRESHOLD_NEED_AMBIENT_CTX ||
                (pWake >= FastQaDecisionRouter.THRESHOLD_NEED_REACT && pAmb >= 0.08f)
            if (!trace.hasAudio || engine.isPerceptionPaused() || !wantRecentContext) return emptyList()
            val ctxLimit = localContextTokenLimit()
            val maxDurMs = if (!forCloudWav && ctxLimit != null && ctxLimit < 32_768) 20_000L else 90_000L
            val chunks = ambientAudioRing.snapshotRecentWindow(
                roomId = roomId,
                nowMs = nowMs,
                maxTotalDurationMs = maxDurMs,
                excludeCapturedAtOrAfterMs = segCapturedAtMs,
                includeDigested = false,
                maxAgeMs = 120_000L,
            )
            if (chunks.isEmpty()) return emptyList()
            return chunks.mapNotNull { chunk ->
                if (forCloudWav) {
                    if (chunk.capturedLocalOnly || !world.egressPolicy.canSendAudioAsr) null
                    else FastQaDecisionRouter.buildCloudAudioAttachment(chunk.pcm16LeBytes).copy(localOnly = false)
                } else {
                    pcmAttachment(chunk.pcm16LeBytes, chunk.durationMs, localOnly = chunk.capturedLocalOnly || segLocalOnly)
                }
            }
        }

        when (trace.route) {
            DecisionRoute.HARD_SAFETY_FAST_TRACK -> {
                val alarmEv = bundle.events.lastOrNull { it.salience == Salience.SAFETY_ALERT }
                val alarmBody = alarmEv?.summary ?: bundle.renderedContextText.take(240)
                riskRouter.triggerHardwareFastTrack(
                    roomId = alarmEv?.roomId ?: roomId,
                    title = "物理硬安防传感器快轨告警 (${alarmEv?.roomId ?: roomId})",
                    body = alarmBody,
                    nowMs = nowMs,
                    category = classifyHardwareAlarmCategory(alarmEv, alarmBody),
                )
                engine.commitButlerCursorUpTo(bundle.toSeq, WakeReason.SafetyAlert(listOf(bundle.toSeq)), nowMs)
                return FastQaDispatchPlan.Done(trace)
            }

            DecisionRoute.SEMANTIC_DANGER_VERIFY -> {
                // Extract factual transcript/acoustic summary from cached KV so the independent verifier
                // actually sees WHAT was heard (instead of only "7320ms audio segment")!
                val eval = outcome.evaluation
                val soundDetail = if (trace.hasAudio && eval != null && eval.ok && riskRouter.hasTextVerifier(world.egressPolicy)) {
                    router.generateCachedLocalHandoff(eval.cacheEpochId, maxTokens = 96)?.text?.trim()?.takeIf { it.isNotEmpty() }
                } else {
                    null
                }
                if (engine.isPerceptionPaused() || engine.currentPerceptionGeneration() != perceptionGenBefore ||
                    volatileAudioCache.currentGeneration() != audioGen
                ) {
                    engine.commitGateOnlyCursor(bundle.toSeq)
                    return FastQaDispatchPlan.Done(trace)
                }
                val enrichedContext = buildString {
                    if (soundDetail != null) {
                        append("【本地多模态原声内容摘录】").append(soundDetail).append("\n")
                    }
                    if (trace.visionPulledOnDemand) {
                        append("【已按需联动同房摄像头复查】人数估计=").append(vec.peopleCountLabel ?: "未知")
                        vec.pSleeping?.let { append("，睡眠概率=").append("%.2f".format(it)) }
                        append("\n")
                    }
                    append(bundle.renderedContextText)
                }
                val category = inferEmergencyCategory(enrichedContext, bundle.latestAudioTriggerKind?.name)
                val emg = riskRouter.submitInferredEmergency(
                    roomId = roomId,
                    category = category,
                    title = "多模态 FastQA 疑似高危险情 (p_danger=${"%.2f".format(vec.pDanger)})",
                    body = enrichedContext.take(480),
                    worldContextText = enrichedContext.take(1_600),
                    egressPolicy = world.egressPolicy,
                    nowMs = nowMs,
                )
                val verifierSummaryText = buildString {
                    if (soundDetail != null) append("原声摘录：「").append(soundDetail).append("」 · ")
                    append("复核结论=").append(emg.status)
                    if (emg.verdictNote.isNotBlank()) append("（").append(emg.verdictNote).append("）")
                }
                val finalTrace = trace.copy(
                    note = "${trace.note} -> RiskRouter=${emg.status}",
                    verifierSummary = verifierSummaryText,
                )
                router.recordTrace(finalTrace)
                saveFastQaEpisode(
                    roomId = roomId,
                    decision = if (emg.status == EmergencyStatus.DISMISSED_FALSE_ALARM) TurnDecision.NO_OP else TurnDecision.ESCALATED,
                    auditSummary = "多模态安全复核结果：${emg.status}（${emg.verdictNote}）",
                    actionsTaken = listOf("risk_router:${emg.status}"),
                    modelUsed = "local:fastqa+risk_router",
                    trace = finalTrace,
                    nowMs = nowMs,
                )
                engine.commitButlerCursorUpTo(bundle.toSeq, WakeReason.ImmediateWake(listOf(bundle.toSeq)), nowMs)
                return FastQaDispatchPlan.Done(finalTrace)
            }

            DecisionRoute.SEMANTIC_DANGER_CHECK -> {
                val canSpeak = vec.voiceInterruptAllowed && !isRoomVoiceBlocked(roomId, nowMs)
                var actuallySpoken = false
                if (canSpeak) {
                    val gentlePrompt = "刚才好像听到异常动静，请问您没事吧？需要帮忙吗？"
                    val customVoice = voiceReplySpeakerHandler
                    actuallySpoken = if (customVoice != null) {
                        runCatching { customVoice(roomId, gentlePrompt) }.getOrNull()?.spoken == true
                    } else {
                        runCatching { speakerAskHandler(roomId, gentlePrompt) }.getOrNull() != null
                    }
                }
                val watchEp = saveFastQaEpisode(
                    roomId = roomId,
                    decision = TurnDecision.WATCHING,
                    auditSummary = "多模态中危关怀复查 (p_danger=${"%.2f".format(vec.pDanger)}，已按需拉图=${trace.visionPulledOnDemand})",
                    actionsTaken = if (actuallySpoken) listOf("gentle_room_check($roomId)") else listOf("silent_danger_watch($roomId)"),
                    modelUsed = "local:fastqa",
                    trace = trace,
                    watchFilter = WatchTriggerFilter(roomId = roomId),
                    checkAfterMs = nowMs + 120_000L,
                    expiresAtMs = nowMs + 600_000L,
                    nowMs = nowMs,
                )
                watchRegistry.registerWatch(watchEp)
                engine.commitButlerCursorUpTo(bundle.toSeq, WakeReason.ImmediateWake(listOf(bundle.toSeq)), nowMs)
                return FastQaDispatchPlan.Done(trace)
            }

            DecisionRoute.SILENT_NO_OP -> {
                // Retain non-wake room audio in RAM rolling ring buffer for 30s pre-wake continuity & background <ambient_log> distillation!
                recordAmbientRingSegment()
                // 0-Decode silent exit: advance ONLY gateSeq so events 1..5 stay anchored for event 6!
                engine.commitGateOnlyCursor(bundle.toSeq)
                return FastQaDispatchPlan.Done(trace)
            }

            DecisionRoute.SILENT_MEMORIZE -> {
                recordAmbientRingSegment()
                // Read-only PASSIVE_OBSERVER memory precipitation (ZERO device actuation!)
                val eval = outcome.evaluation
                val obs = if (eval != null && eval.kvRollbackOk) {
                    router.generateCachedSilentObservation(eval.cacheEpochId)
                } else {
                    null
                }
                val observation = obs?.takeIf { it.ok }?.text?.let(SilentObservation::parse)
                if (engine.isPerceptionPaused() || engine.currentPerceptionGeneration() != perceptionGenBefore) {
                    engine.commitGateOnlyCursor(bundle.toSeq)
                    return FastQaDispatchPlan.Done(trace.copy(note = "${trace.note} (感知在生成摘要期间暂停，已丢弃记忆写入)"))
                }
                val noteText = observation?.takeIf {
                    saveSilentObservation(roomId, it, nowMs, world.homeEpoch, perceptionGenBefore)
                }?.summary
                val updatedNote = if (noteText != null) {
                    "${trace.note} · 已静默记录：「${noteText.take(64)}」"
                } else {
                    "${trace.note} · 静默摘要为空或生成失败（未写入记忆）"
                }
                val finalTrace = if (obs != null && obs.ok) {
                    trace.copy(
                        decodeMs = obs.decodeMs,
                        usedMtp = obs.usedMtp,
                        mtpDrafted = obs.mtpDrafted,
                        mtpAccepted = obs.mtpAccepted,
                        note = updatedNote,
                        recordedNote = noteText,
                    )
                } else {
                    trace.copy(note = updatedNote, recordedNote = noteText)
                }
                router.recordTrace(finalTrace)
                engine.commitGateOnlyCursor(bundle.toSeq)
                return FastQaDispatchPlan.Done(finalTrace)
            }

            DecisionRoute.LOCAL_SHARED_KV -> {
                val eval = outcome.evaluation
                if (eval == null || !eval.ok) {
                    engine.commitGateOnlyCursor(bundle.toSeq)
                    return FastQaDispatchPlan.Done(trace)
                }
                val audioCapturedLocalOnly = bundle.latestAudioCapturedLocalOnly || !world.egressPolicy.canSendAudioAsr
                val confirmedDirectWake = vec.pNeedReact >= CONFIRMED_DIRECT_WAKE_THRESHOLD
                val envelope = AmbientTurnEnvelope(
                    sourceRoomId = roomId,
                    addresseeConfidence = vec.pNeedReact,
                    isConfirmedDirectWake = confirmedDirectWake,
                    openFollowUpPrompt = activeFollowUp?.spokenText,
                )
                val isLocalSystem2 = llmBackend.prefersLocalInference
                if (llmBackend.isLocalOnDevice && llmBackend.supportsAudio && trace.hasAudio) {
                    val audio = consumedPcm?.let {
                        retainTurnAudio(it, nowMs, audioGen, capturedLocalOnly = audioCapturedLocalOnly)
                    }
                    engine.commitGateOnlyCursor(bundle.toSeq)
                    if (audio == null || engine.currentPerceptionGeneration() != perceptionGenBefore) {
                        return FastQaDispatchPlan.Done(trace)
                    }
                    val preWakeAudios = snapshotPreWakeAudios(forCloudWav = false)
                    val needsAmbientCrossRefThink = (vec.pNeedAmbientCtx ?: 0f) >= FastQaDecisionRouter.THRESHOLD_NEED_AMBIENT_CTX
                    val directTrace = trace.copy(
                        cloudAudioMode = "local_gemma4_native_audio_direct",
                        note = if (preWakeAudios.isNotEmpty()) {
                            "${trace.note} -> 现场原声直通本地 System-2 (附带唤醒前 ${preWakeAudios.size} 段背景原声)"
                        } else {
                            "${trace.note} -> 现场原声直通本地 System-2"
                        },
                    )
                    router.recordTrace(directTrace)
                    return FastQaDispatchPlan.HandoffToAskButler(
                        trace = directTrace,
                        userRequest = "",
                        roomId = roomId,
                        perceptionGenBefore = perceptionGenBefore,
                        nowMs = nowMs,
                        audioAttachment = pcmAttachment(consumedPcm, audio.durationMs, localOnly = audioCapturedLocalOnly),
                        preWakeAudioAttachments = preWakeAudios,
                        turnAudio = audio,
                        reasoningEffort = if (FastQaDecisionRouter.shouldEnableThinking(vec) || needsAmbientCrossRefThink) "medium" else "low",
                        preCapturedFrame = preCapturedPass2Frame,
                        capturedLocalOnlyAudio = audioCapturedLocalOnly || preWakeAudios.any { it.localOnly },
                        capturedLocalOnlyImage = preCapturedPass2Frame != null && !world.egressPolicy.canSendKeyframes,
                        ambientEnvelope = envelope,
                    )
                }
                // A text-only local model or local-only failover can still consume the warm FastQA transcript.
                if (isLocalSystem2 && (!llmBackend.supportsAudio || !world.egressPolicy.canSendAudioAsr) &&
                    trace.hasAudio && eval.kvRollbackOk
                ) {
                    val handoff = router.generateCachedLocalHandoff(eval.cacheEpochId, maxTokens = 160)
                    val transcript = FastQaDecisionRouter.sanitizeVerbatimTranscript(handoff?.text)
                    if (transcript != null && consumedPcm != null) {
                        val audio = retainTurnAudio(
                            consumedPcm, nowMs, audioGen, transcript,
                            capturedLocalOnly = audioCapturedLocalOnly,
                        )
                        engine.commitGateOnlyCursor(bundle.toSeq)
                        if (audio == null || engine.currentPerceptionGeneration() != perceptionGenBefore) {
                            return FastQaDispatchPlan.Done(trace)
                        }
                        val finalTrace = trace.copy(
                            decodeMs = handoff?.decodeMs ?: trace.decodeMs,
                            usedMtp = handoff?.usedMtp ?: trace.usedMtp,
                            mtpDrafted = handoff?.mtpDrafted ?: trace.mtpDrafted,
                            mtpAccepted = handoff?.mtpAccepted ?: trace.mtpAccepted,
                            cloudAudioMode = "local_gemma4_verbatim_transcript_handoff",
                        )
                        router.recordTrace(finalTrace)
                        return FastQaDispatchPlan.HandoffToAskButler(
                            trace = finalTrace,
                            userRequest = transcript,
                            roomId = roomId,
                            perceptionGenBefore = perceptionGenBefore,
                            nowMs = nowMs,
                            turnAudio = audio,
                            preCapturedFrame = preCapturedPass2Frame,
                            capturedLocalOnlyAudio = audioCapturedLocalOnly,
                            capturedLocalOnlyImage = preCapturedPass2Frame != null && !world.egressPolicy.canSendKeyframes,
                            ambientEnvelope = envelope.copy(transcriptHint = transcript),
                        )
                    }
                }
                return executeLocalSharedKvTurn(
                    router = router,
                    bundle = bundle,
                    roomId = roomId,
                    world = world,
                    baseTrace = trace,
                    cacheEpochId = eval.cacheEpochId,
                    consumedPcm = consumedPcm,
                    audioGen = audioGen,
                    perceptionGenBefore = perceptionGenBefore,
                    nowMs = nowMs,
                )
            }

            DecisionRoute.CLOUD_NATIVE_AUDIO -> {
                val audioCapturedLocalOnly = bundle.latestAudioCapturedLocalOnly || !world.egressPolicy.canSendAudioAsr
                val audio = consumedPcm?.let {
                    retainTurnAudio(it, nowMs, audioGen, capturedLocalOnly = audioCapturedLocalOnly)
                }
                if (audio == null) {
                    // Perception paused or audio expired mid-flight: do NOT transmit unattached audio!
                    engine.commitGateOnlyCursor(bundle.toSeq)
                    return FastQaDispatchPlan.Done(trace)
                }
                if (audioCapturedLocalOnly) {
                    // Captured while cloud audio egress was disabled: NEVER upload retroactively!
                    engine.commitGateOnlyCursor(bundle.toSeq)
                    val localOnlyTrace = trace.copy(
                        route = DecisionRoute.LOCAL_SHARED_KV,
                        cloudAudioMode = "capture_time_local_only_guarded",
                        note = "${trace.note} (采集时仅本地音频，禁止云端上传，已改走本地处理)",
                    )
                    router.recordTrace(localOnlyTrace)
                    val eval = outcome.evaluation
                    val handoff = if (eval != null && eval.ok) router.generateCachedLocalHandoff(eval.cacheEpochId, maxTokens = 128) else null
                    val transcript = FastQaDecisionRouter.sanitizeVerbatimTranscript(handoff?.text)
                    val localAudioDirect = llmBackend.isLocalOnDevice && llmBackend.supportsAudio
                    if (!localAudioDirect && transcript.isNullOrBlank()) {
                        return FastQaDispatchPlan.Done(
                            localOnlyTrace.copy(note = "${localOnlyTrace.note}（本地转写为空且远端禁止传原声，已安全跳过）"),
                        )
                    }
                    val envelope = AmbientTurnEnvelope(
                        sourceRoomId = roomId,
                        addresseeConfidence = vec.pNeedReact,
                        isConfirmedDirectWake = vec.pNeedReact >= CONFIRMED_DIRECT_WAKE_THRESHOLD,
                        transcriptHint = transcript,
                        openFollowUpPrompt = activeFollowUp?.spokenText,
                    )
                    val preWakeLocalAudios = if (localAudioDirect) snapshotPreWakeAudios(forCloudWav = false) else emptyList()
                    return FastQaDispatchPlan.HandoffToAskButler(
                        trace = localOnlyTrace,
                        userRequest = transcript.orEmpty(),
                        roomId = roomId,
                        perceptionGenBefore = perceptionGenBefore,
                        nowMs = nowMs,
                        audioAttachment = if (localAudioDirect) {
                            pcmAttachment(consumedPcm, audio.durationMs, localOnly = true)
                        } else null,
                        preWakeAudioAttachments = preWakeLocalAudios,
                        turnAudio = audio.copy(transcriptHint = transcript),
                        preCapturedFrame = preCapturedPass2Frame,
                        capturedLocalOnlyAudio = true,
                        capturedLocalOnlyImage = preCapturedPass2Frame != null && !world.egressPolicy.canSendKeyframes,
                        ambientEnvelope = envelope,
                    )
                }
                val prompt = buildString {
                    append("【来自").append(world.topology.roomName(roomId)).append("的环境原声请求，已由本地 FastQA 路由至云端原生音频】\n")
                    append(bundle.renderedContextText.take(1_200))
                }
                val preWakeCloudAudios = snapshotPreWakeAudios(forCloudWav = true)
                engine.commitGateOnlyCursor(bundle.toSeq)
                return FastQaDispatchPlan.HandoffToCloudNativeAudio(
                    router = router,
                    trace = trace,
                    prompt = prompt,
                    roomId = roomId,
                    wavAttachment = FastQaDecisionRouter.buildCloudAudioAttachment(consumedPcm).copy(localOnly = false),
                    preWakeAudioAttachments = preWakeCloudAudios,
                    turnAudio = audio,
                    cacheEpochId = outcome.evaluation?.takeIf { it.ok }?.cacheEpochId,
                    renderedContextFallback = bundle.renderedContextText.take(1_200),
                    bundleToSeq = bundle.toSeq,
                    perceptionGenBefore = perceptionGenBefore,
                    nowMs = nowMs,
                )
            }

            DecisionRoute.CLOUD_LOCAL_HANDOFF, DecisionRoute.CLOUD_ONLY_DIRECT -> {
                val eval = outcome.evaluation
                val handoff = if (trace.hasAudio && eval != null && eval.ok) {
                    router.generateCachedLocalHandoff(eval.cacheEpochId, maxTokens = 128)
                } else {
                    null
                }
                val finalTrace = if (handoff != null && handoff.ok) {
                    trace.copy(
                        decodeMs = handoff.decodeMs,
                        usedMtp = handoff.usedMtp,
                        mtpDrafted = handoff.mtpDrafted,
                        mtpAccepted = handoff.mtpAccepted,
                    )
                } else {
                    trace
                }
                router.recordTrace(finalTrace)
                val transcript = FastQaDecisionRouter.sanitizeVerbatimTranscript(handoff?.text)
                val handoffText = transcript ?: bundle.renderedContextText.take(1_200)
                if (engine.isPerceptionPaused() || engine.currentPerceptionGeneration() != perceptionGenBefore) {
                    engine.commitGateOnlyCursor(bundle.toSeq)
                    return FastQaDispatchPlan.Done(finalTrace.copy(note = "${finalTrace.note} (感知在转录期间暂停，已中止交接)"))
                }
                val handoffChannel = if (trace.hasAudio) {
                    ButlerInputChannel.AMBIENT_AUDIO
                } else {
                    ButlerInputChannel.BACKGROUND_WAKE
                }
                return if (handoffChannel == ButlerInputChannel.AMBIENT_AUDIO) {
                    engine.commitGateOnlyCursor(bundle.toSeq)
                    val audio = consumedPcm?.let {
                        retainTurnAudio(
                            it, nowMs, audioGen, transcript,
                            capturedLocalOnly = bundle.latestAudioCapturedLocalOnly || !world.egressPolicy.canSendAudioAsr,
                        )
                    }
                        ?: return FastQaDispatchPlan.Done(finalTrace)
                    val envelope = AmbientTurnEnvelope(
                        sourceRoomId = roomId,
                        addresseeConfidence = vec.pNeedReact,
                        isConfirmedDirectWake = vec.pNeedReact >= CONFIRMED_DIRECT_WAKE_THRESHOLD,
                        transcriptHint = transcript,
                        openFollowUpPrompt = activeFollowUp?.spokenText,
                    )
                    FastQaDispatchPlan.HandoffToAskButler(
                        turnAudio = audio,
                        trace = finalTrace,
                        userRequest = handoffText,
                        roomId = roomId,
                        perceptionGenBefore = perceptionGenBefore,
                        nowMs = nowMs,
                        preCapturedFrame = preCapturedPass2Frame,
                        capturedLocalOnlyAudio = bundle.latestAudioCapturedLocalOnly || !world.egressPolicy.canSendAudioAsr,
                        capturedLocalOnlyImage = preCapturedPass2Frame != null && !world.egressPolicy.canSendKeyframes,
                        ambientEnvelope = envelope,
                    )
                } else {
                    // Non-audio background observations (vision/IoT) MUST NOT acquire direct-user command authority!
                    FastQaDispatchPlan.HandoffToWakeTurn(
                        trace = finalTrace,
                        bundleToSeq = bundle.toSeq,
                        nowMs = nowMs,
                    )
                }
            }
        }
    }

    private suspend fun executeLocalSharedKvTurn(
        router: FastQaDecisionRouter,
        bundle: MilocoEngine.FastQaContextBundle,
        roomId: String,
        world: com.miloco.core.domain.WorldSummaryView,
        baseTrace: DecisionTrace,
        cacheEpochId: Long,
        consumedPcm: ByteArray?,
        audioGen: Long,
        perceptionGenBefore: Long,
        nowMs: Long,
    ): FastQaDispatchPlan {
        val canonicalRoomId = resolveCanonicalRoomId(roomId, world) ?: roomId
        val roomLabel = world.topology.roomName(canonicalRoomId)
        val sortedRooms = world.rooms.sortedBy { if (it.roomId == canonicalRoomId) 0 else 1 }
        val devicesBrief = sortedRooms.flatMap { r ->
            val cap = if (r.roomId == canonicalRoomId) 20 else 8
            r.devices.take(cap).map { d ->
                "${d.id}(${d.name}, room=${r.roomId}, props=${d.properties.entries.take(3).joinToString(",") { "${it.key}=${it.value}" }})"
            }
        }.take(36).joinToString("; ")
        val localTools = FULL_BUTLER_TOOLS.filter {
            it.name in setOf("control_device", "ask_via_speaker", "finish_turn")
        }
        val toolDecls = SupervisorIsolatedInferenceClient.formatGemma4ToolDeclarations(
            ChatCompletionRequest(messages = emptyList(), tools = localTools),
        )
        val contPrompt = buildString {
            append("你是 Miloco 家庭管家。请直接回应或处理上方").append(roomLabel).append("的请求。")
            if (baseTrace.vector.pSensitive >= FastQaDecisionRouter.THRESHOLD_SENSITIVE) {
                append("注意：该请求涉及门锁/安防/敏感边界，环境语音严禁直接解锁或关闭安防，请礼貌提示主人在 App 中亲自确认。")
            }
            append("\n可用设备: ").append(devicesBrief)
            append("\n如需控家或播报请直接输出 Gemma 4 工具调用，否则给出简短自然的中文回复（不超过 60 字）：\n")
            append(toolDecls)
        }

        val comp = router.executor.completeFromCached(
            expectedCacheEpochId = cacheEpochId,
            continuationPrompt = contPrompt,
            maxTokens = 200,
            useMtp = true,
        )
        if (engine.isPerceptionPaused() || engine.currentPerceptionGeneration() != perceptionGenBefore ||
            volatileAudioCache.currentGeneration() != audioGen
        ) {
            engine.commitGateOnlyCursor(bundle.toSeq)
            return FastQaDispatchPlan.Done(baseTrace.copy(note = "${baseTrace.note} (感知在本地生成期间暂停，已取消控家与播报)"))
        }
        if (comp == null || !comp.ok) {
            val failNote = "本地共享 KV 续写失败 (${comp?.error ?: "null"})"
            val failTrace = baseTrace.copy(note = "${baseTrace.note} -> $failNote")
            router.recordTrace(failTrace)
            // Only fall back to direct `askButler` when this turn actually came from resident speech (`baseTrace.hasAudio`)!
            // Background VISION_FRAME / IoT failures (e.g. `cache_epoch_mismatch` while a higher-priority user turn
            // ran on the NPU) MUST NEVER create a fake chat bubble with raw internal event logs as `userPrompt`!
            if (baseTrace.hasAudio && world.egressPolicy.canSendText) {
                val audio = consumedPcm?.let { retainTurnAudio(it, nowMs, audioGen) }
                val wavAttachment = if (audio != null && world.egressPolicy.canSendAudioAsr && llmBackend.supportsAudio) {
                    FastQaDecisionRouter.buildCloudAudioAttachment(consumedPcm)
                } else {
                    null
                }
                return FastQaDispatchPlan.HandoffToLocalSharedKvFallback(
                    router = router,
                    failTrace = failTrace,
                    failNote = failNote,
                    userRequest = bundle.renderedContextText.take(1_200),
                    roomId = roomId,
                    wavAttachment = wavAttachment,
                    turnAudio = audio,
                    audioGen = audioGen,
                    perceptionGenBefore = perceptionGenBefore,
                    bundleToSeq = bundle.toSeq,
                    nowMs = nowMs,
                )
            } else if (!baseTrace.hasAudio && comp?.error == "cache_epoch_mismatch") {
                // Another higher-priority turn invalidated seq_id=0 KV concurrently; advance gate only cleanly.
                engine.commitGateOnlyCursor(bundle.toSeq)
            } else {
                saveFastQaEpisode(
                    roomId = roomId,
                    decision = TurnDecision.NO_OP,
                    auditSummary = failNote,
                    actionsTaken = listOf("local_shared_kv_failed"),
                    modelUsed = "local:${router.hardwareProfile()?.loadedButlerModelFile ?: "gemma-4-E4B"}",
                    trace = failTrace,
                    nowMs = nowMs,
                )
                engine.commitButlerCursorUpTo(bundle.toSeq, WakeReason.ImmediateWake(listOf(bundle.toSeq)), nowMs)
            }
            return FastQaDispatchPlan.Done(failTrace)
        }

        val finalTrace = baseTrace.copy(
            decodeMs = comp.decodeMs,
            usedMtp = comp.usedMtp,
            mtpDrafted = comp.mtpDrafted,
            mtpAccepted = comp.mtpAccepted,
        )
        router.recordTrace(finalTrace)

        val rawText = comp.text
        val (cleanedReply, toolCalls) = SupervisorIsolatedInferenceClient.parseLocalToolOutput(rawText)
        val actionsTaken = ArrayList<String>()
        val isSensitive = baseTrace.vector.pSensitive >= FastQaDecisionRouter.THRESHOLD_SENSITIVE
        val episodeId = "ep_local_${UUID.randomUUID().toString().take(8)}"
        val directVoiceReply = baseTrace.hasAudio &&
            finalTrace.vector.pNeedReact >= FastQaDecisionRouter.THRESHOLD_NEED_REACT
        val confirmedDirectWake = baseTrace.hasAudio &&
            finalTrace.vector.pNeedReact >= CONFIRMED_DIRECT_WAKE_THRESHOLD
        val voiceAllowed = (directVoiceReply || finalTrace.vector.voiceInterruptAllowed) &&
            !isRoomVoiceBlocked(roomId, nowMs, allowBusyRoomDirectReply = directVoiceReply)
        var explicitSpokenReply: String? = null
        var explicitFinishSummary: String? = null
        var spokeExplicitly = false
        var ambientLockDenied = false

        // Whole-batch pre-validation: if model requests IGNORED and proposes zero side-effect tools, exit silently!
        val requestedIgnored = toolCalls.any { tc ->
            tc.name == "finish_turn" &&
                parseArgs(tc.argumentsJson)["decision"]?.jsonPrimitive?.contentOrNull.equals("IGNORED", ignoreCase = true)
        }
        val batchHasSideEffect = toolCalls.any { it.name != "finish_turn" }
        val plainIgnoredText = toolCalls.isEmpty() && isExplicitIgnoredText(cleanedReply)
        if ((requestedIgnored && !batchHasSideEffect) || plainIgnoredText) {
            saveFastQaEpisode(
                roomId = roomId,
                decision = TurnDecision.IGNORED,
                auditSummary = "",
                actionsTaken = emptyList(),
                modelUsed = "local:${router.hardwareProfile()?.loadedButlerModelFile ?: "gemma-4-E4B"}",
                trace = finalTrace,
                nowMs = nowMs,
            )
            engine.commitButlerCursorUpTo(bundle.toSeq, WakeReason.ImmediateWake(listOf(bundle.toSeq)), nowMs)
            return FastQaDispatchPlan.Done(finalTrace)
        }

        val executedDeviceRooms = ArrayList<String?>()
        for (tc in toolCalls) {
            val args = parseArgs(tc.argumentsJson)
            when (tc.name) {
                "control_device" -> {
                    val devId = args["deviceId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val prop = args["property"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val rawValEl = args["value"]
                    if (devId.isNotEmpty() && prop.isNotEmpty() && rawValEl != null && rawValEl !is JsonNull) {
                        val rawVal = normalizeToolControlValue(rawValEl)
                        val targetDev = world.rooms.flatMap { it.devices }.firstOrNull { it.id == devId }
                        val riskClass = targetDev?.let { classifyActuationRisk(it.category, prop, rawVal) }
                        if (riskClass == ActuationRisk.IRREVERSIBLE || isSensitive) {
                            if (targetDev?.category == DeviceCategory.LOCK) ambientLockDenied = true
                            actionsTaken.add("RBAC_DENIED:$devId.$prop")
                        } else {
                            val actionNowMs = System.currentTimeMillis()
                            runCatching {
                                val outcome = engine.executeDeviceCommand(
                                    command = DeviceCommand(
                                        deviceId = devId,
                                        property = prop,
                                        value = rawVal,
                                        actor = CommandActor.Butler(episodeId),
                                        humanApproved = false,
                                        reason = "本地 Gemma 4 Shared-KV 快速响应",
                                    ),
                                    baseButlerSeq = bundle.butlerFromSeq,
                                    wakeToSeq = bundle.toSeq,
                                    directUserOverride = confirmedDirectWake,
                                    nowMs = actionNowMs,
                                )
                                when (outcome) {
                                    is CommandOutcome.Executed -> {
                                        actionsTaken.add("$devId.$prop=$rawVal")
                                        executedDeviceRooms.add(targetDev?.roomId)
                                    }
                                    is CommandOutcome.QueuedForApproval -> actionsTaken.add("QUEUED_APPROVAL:$devId.$prop")
                                }
                            }.onFailure { err ->
                                actionsTaken.add("BLOCKED:$devId.$prop(${err.message?.take(48) ?: err::class.simpleName})")
                            }
                        }
                    }
                }

                "ask_via_speaker" -> {
                    val rawTargetRoom = args["roomId"]?.jsonPrimitive?.contentOrNull?.trim()?.ifEmpty { null } ?: canonicalRoomId
                    val targetRoom = resolveCanonicalRoomId(rawTargetRoom, world) ?: rawTargetRoom
                    val prompt = args["shortPrompt"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    if (prompt.isNotEmpty()) {
                        explicitSpokenReply = if (ambientLockDenied) AMBIENT_LOCK_GUIDANCE else prompt
                        val spokenPrompt = truncateForSpokenTts(explicitSpokenReply)
                        val allowDirectForRoom = directVoiceReply && targetRoom == canonicalRoomId
                        val roomVoiceOk = (allowDirectForRoom || finalTrace.vector.voiceInterruptAllowed) &&
                            !isRoomVoiceBlocked(targetRoom, nowMs, allowBusyRoomDirectReply = allowDirectForRoom)
                        if (roomVoiceOk && !spokeExplicitly && spokenPrompt.isNotEmpty()) {
                            val customVoice = voiceReplySpeakerHandler
                            val ok = if (customVoice != null) {
                                runCatching { customVoice(targetRoom, spokenPrompt) }.getOrNull()?.spoken == true
                            } else {
                                runCatching { speakerAskHandler(targetRoom, spokenPrompt) }.getOrNull() != null
                            }
                            if (ok) {
                                spokeExplicitly = true
                                actionsTaken.add("ask_speaker($targetRoom)")
                            }
                        } else if (!roomVoiceOk) {
                            actionsTaken.add("SPEECH_BLOCKED_SLEEP($targetRoom)")
                        }
                    }
                }

                "finish_turn" -> {
                    args["auditSummary"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let {
                        explicitFinishSummary = it
                    }
                    break
                }
            }
        }

        val isExecutedDeviceAction: (String) -> Boolean = { entry ->
            "." in entry &&
                !entry.startsWith("RBAC_DENIED:") &&
                !entry.startsWith("BLOCKED:") &&
                !entry.startsWith("QUEUED_APPROVAL:")
        }
        val replyToSpeak = if (ambientLockDenied) AMBIENT_LOCK_GUIDANCE else explicitSpokenReply ?: cleanedReply.ifBlank {
            explicitFinishSummary ?: when {
                actionsTaken.any { it.startsWith("RBAC_DENIED:") } -> "出于安全考虑，涉及门锁或敏感操作请您在手机 App 中亲自确认。"
                actionsTaken.any(isExecutedDeviceAction) -> "好的，已经帮您处理好了。"
                else -> ""
            }
        }
        val actedDevice = actionsTaken.any(isExecutedDeviceAction)
        val actedSameRoomOnly = actedDevice && executedDeviceRooms.isNotEmpty() &&
            executedDeviceRooms.all { it == null || it == canonicalRoomId }
        if (explicitSpokenReply == null && voiceAllowed && !actedSameRoomOnly) {
            val spokenText = truncateForSpokenTts(replyToSpeak)
            if (spokenText.isNotEmpty()) {
                runCatching { voiceReplySpeakerHandler?.invoke(canonicalRoomId, spokenText) }
            }
        }

        val decision = when {
            actionsTaken.any {
                !it.startsWith("RBAC_DENIED:") &&
                    !it.startsWith("BLOCKED:") &&
                    !it.startsWith("SPEECH_BLOCKED")
            } -> TurnDecision.ACTED
            else -> TurnDecision.NO_OP
        }
        saveFastQaEpisode(
            roomId = roomId,
            decision = decision,
            auditSummary = replyToSpeak.ifBlank { "本地共享 KV 已完成处理" },
            actionsTaken = actionsTaken,
            modelUsed = "local:${router.hardwareProfile()?.loadedButlerModelFile ?: "gemma-4-E4B"}",
            trace = finalTrace,
            nowMs = nowMs,
        )
        engine.commitButlerCursorUpTo(bundle.toSeq, WakeReason.ImmediateWake(listOf(bundle.toSeq)), nowMs)
        return FastQaDispatchPlan.Done(finalTrace)
    }

    private suspend fun updateRoomSituationFromFastQa(
        roomId: String,
        roomName: String,
        vec: DecisionVector,
        nowMs: Long,
        visualCapturedAtMs: Long = nowMs,
    ) {
        val scopeId = activeHomeScopeId()
        updateLivingSituation(scopeId, nowMs) { cur ->
            val prev = cur.roomSituations[roomId] ?: com.miloco.core.domain.RoomSituation(roomId = roomId, roomName = roomName)
            val occ = when (vec.peopleCountLabel) {
                "0" -> "ABSENT"
                "1", "2", "3+", "多" -> "PRESENT"
                else -> prev.occupancyState
            }
            val updatedRoom = prev.copy(
                roomName = roomName.ifBlank { prev.roomName },
                occupancyState = occ,
                peopleCountEstimate = vec.peopleCountLabel ?: prev.peopleCountEstimate,
                isSleeping = vec.pSleeping?.let { it >= 0.65f } ?: prev.isSleeping,
                okToVoiceInterrupt = vec.voiceInterruptAllowed,
                lastVisualAtMs = visualCapturedAtMs,
                updatedAtMs = nowMs,
            )
            cur.copy(
                roomSituations = cur.roomSituations + (roomId to updatedRoom),
            )
        }
    }

    private suspend fun saveSilentObservation(
        roomId: String, note: SilentObservation, nowMs: Long, homeEpoch: Long, perceptionGeneration: Long,
    ): Boolean = situationMutex.withLock {
        val scopeId = activeHomeScopeId()
        val key = situationKvKey(scopeId)
        val cur = (engine.store.getKv<LivingSituationState>(key) ?: LivingSituationState(homeScopeId = scopeId)).pruneExpired(nowMs)
        if (engine.isPerceptionPaused() || engine.currentPerceptionGeneration() != perceptionGeneration) return@withLock false
        val day = dreamingDate(nowMs).toString()
        val normalized = note.summary.filter(Char::isLetterOrDigit)
        val id = MilocoStore.sha256Hex("$day|$roomId|${note.subjectName.orEmpty()}|${note.category}|$normalized")
        val entry = MemoryEntry(
            memoryId = "mem_silent_${id.take(20)}", tier = MemoryTier.WORKING, roomId = roomId,
            content = note.summary, category = MemoryCategory.valueOf(note.category), subjectName = note.subjectName,
            adultOnly = true, distinctDays = listOf(day), updatedAtMs = nowMs,
            expiresAtMs = nowMs + note.ttlDays * 86_400_000L,
        )
        val latest = ConversationNote(nowMs, roomId = roomId, speakersHint = "环境静默记忆", summary = note.summary)
        val notes = cur.conversationNotes.filterNot {
            it.roomId == roomId && it.speakersHint == latest.speakersHint &&
                (nowMs - it.timestampMs) in 0L..900_000L && it.summary.filter(Char::isLetterOrDigit) == normalized
        }
        engine.saveSilentObservationIfCurrent(entry, key,
            cur.copy(conversationNotes = (notes + latest).takeLast(8), updatedAtMs = nowMs), homeEpoch, perceptionGeneration)
    }

    private fun resolveCanonicalRoomId(rawRoom: String?, world: com.miloco.core.domain.WorldSummaryView): String? {
        val q = rawRoom?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val exactId = world.topology.rooms.firstOrNull { it.id.equals(q, ignoreCase = true) }?.id
        if (exactId != null) return exactId
        val exactName = world.topology.rooms.firstOrNull { it.name.equals(q, ignoreCase = true) }?.id
        return exactName ?: q
    }

    private suspend fun isRoomVoiceBlocked(
        roomId: String?,
        nowMs: Long = System.currentTimeMillis(),
        allowBusyRoomDirectReply: Boolean = false,
    ): Boolean {
        val world = engine.worldSummary()
        if (world.houseMode == HouseMode.SLEEP && !allowBusyRoomDirectReply) return true
        if (roomId.isNullOrBlank()) return false
        val canonical = resolveCanonicalRoomId(roomId, world) ?: roomId
        val sit = runCatching { currentLivingSituation(nowMs) }.getOrNull() ?: return false
        val rs = sit.roomSituations[canonical] ?: sit.roomSituations[roomId] ?: return false
        if (rs.residentDndUntilMs?.let { it > nowMs } == true) return true
        val observedAtMs = rs.lastVisualAtMs ?: rs.updatedAtMs
        val fresh = observedAtMs > 0L && (nowMs - observedAtMs) <= 30 * 60_000L
        if (!fresh) return false
        if (rs.isSleeping == true) return true
        return !allowBusyRoomDirectReply && rs.okToVoiceInterrupt == false
    }

    private suspend fun saveFastQaEpisode(
        roomId: String?,
        decision: TurnDecision,
        auditSummary: String,
        actionsTaken: List<String>,
        modelUsed: String,
        trace: DecisionTrace,
        watchFilter: WatchTriggerFilter? = null,
        checkAfterMs: Long? = null,
        expiresAtMs: Long? = null,
        nowMs: Long,
    ): EpisodeRecord {
        val ep = EpisodeRecord(
            episodeId = "ep_fqa_${UUID.randomUUID().toString().take(8)}",
            roomId = roomId,
            state = if (decision == TurnDecision.WATCHING) EpisodeState.WATCHING else EpisodeState.CLOSED,
            decision = decision,
            auditSummary = auditSummary,
            watchFilter = watchFilter,
            checkAfterMs = checkAfterMs,
            expiresAtMs = expiresAtMs,
            actionsTaken = actionsTaken,
            modelUsed = modelUsed,
            stepsUsed = 1,
            createdAtMs = nowMs,
            updatedAtMs = nowMs,
            latencyMs = (trace.prefillMs + trace.fastQaMs + trace.decodeMs).coerceAtLeast(1L),
            decisionTrace = trace,
            contextBreakdown = com.miloco.core.domain.TurnContextBreakdown(
                systemPrompt = FastQaDecisionRouter.FAST_QA_SYSTEM_PROMPT,
                toolDeclarations = if (trace.route == DecisionRoute.LOCAL_SHARED_KV) {
                    listOf("control_device", "ask_via_speaker", "finish_turn")
                } else {
                    emptyList()
                },
                currentTurnDelta = trace.recordedNote?.let { "【静默记忆】$it" }
                    ?: trace.verifierSummary
                    ?: trace.note,
                attachedMediaRefs = buildList {
                    if (trace.hasVision) add("vision_keyframe(room=${roomId ?: "all"})")
                    if (trace.hasAudio) add("ambient_pcm16k(room=${roomId ?: "all"})")
                },
                callerRole = "SYSTEM_FASTQA",
                inputChannel = trace.sourceChannel,
                thinkingEnabled = false,
                reasoningEffort = "fastqa",
            ),
        )
        engine.store.saveEpisode(ep)
        return ep
    }

    private fun inferEmergencyCategory(contextText: String, triggerKind: String?): EmergencyCategory {
        val lower = contextText.lowercase()
        return when {
            "火" in contextText || "烟" in contextText || "fire" in lower || "smoke" in lower -> EmergencyCategory.FIRE_OR_SMOKE
            "燃气" in contextText || "煤气" in contextText || "漏水" in contextText -> EmergencyCategory.GAS_OR_WATER
            "摔" in contextText || "跌" in contextText || "救命" in contextText || "救我" in contextText || triggerKind == "TRANSIENT_IMPULSE" -> EmergencyCategory.FALL_OR_STILLNESS
            "陌生" in contextText || "撬锁" in contextText || "闯入" in contextText -> EmergencyCategory.INTRUSION
            else -> EmergencyCategory.GENERAL_SAFETY
        }
    }

    /**
     * Direct user / MCP `ask_butler(request)` entry point (`TurnPriority.DIRECT_USER`),
     * preempting background `PERIODIC` or `URGENT` turns in 0ms while enforcing caller `MemberRole` RBAC!
     */
    suspend fun askButler(
        userRequest: String,
        callerRole: MemberRole = MemberRole.ADMIN,
        reasoningEffortOverride: String? = null,
        nowMs: Long = System.currentTimeMillis(),
        inputChannel: ButlerInputChannel = ButlerInputChannel.TEXT_CHAT,
        sourceRoomId: String? = null,
        clientRequestId: String? = null,
        audioAttachment: ChatAudioAttachment? = null,
        expectedPerceptionGen: Long? = null,
        decisionTraceOverride: DecisionTrace? = null,
        audioRefId: String? = null,
        audioTranscriptHint: String? = null,
        ambientEnvelope: AmbientTurnEnvelope? = null,
    ): EpisodeRecord {
        // Manual maintenance shares the job mutex with the nightly/API triggers. It must not queue
        // behind another slash command on the foreground inference lane.
        if (userRequest.trimStart().takeWhile { !it.isWhitespace() }.lowercase() in DREAMING_SLASH_COMMANDS) {
            return requireNotNull(tryHandleSessionSlashCommand(userRequest, callerRole, inputChannel, sourceRoomId, nowMs))
        }
        val generation = volatileAudioCache.currentGeneration()
        val perceptionGen = expectedPerceptionGen ?: engine.currentPerceptionGeneration()
        val capturedLocalOnlyAudio = (audioAttachment?.localOnly == true) || !engine.worldSummary().egressPolicy.canSendAudioAsr
        val turnAudio = when {
            audioRefId != null -> RetainedTurnAudio(
                audioRefId,
                audioAttachment?.durationMs ?: 0L,
                generation,
                audioTranscriptHint,
                capturedLocalOnly = capturedLocalOnlyAudio,
            )
            audioAttachment != null && !engine.isPerceptionPaused() && engine.currentPerceptionGeneration() == perceptionGen ->
                SupervisorIsolatedInferenceClient.decodeAudioAttachmentToPcm16k(audioAttachment)?.let {
                    retainTurnAudio(it, nowMs, generation, audioTranscriptHint, capturedLocalOnly = capturedLocalOnlyAudio)
                }
            else -> null
        }
        return askButlerWithPreCapturedFrame(
            userRequest = userRequest,
            callerRole = callerRole,
            reasoningEffortOverride = reasoningEffortOverride,
            nowMs = nowMs,
            inputChannel = inputChannel,
            sourceRoomId = sourceRoomId,
            clientRequestId = clientRequestId,
            audioAttachment = audioAttachment?.copy(localOnly = capturedLocalOnlyAudio),
            turnAudio = turnAudio,
            expectedAudioGeneration = generation,
            expectedPerceptionGen = perceptionGen,
            decisionTraceOverride = decisionTraceOverride,
            capturedLocalOnlyAudio = capturedLocalOnlyAudio,
            ambientEnvelope = ambientEnvelope,
        )
    }

    private suspend fun askButlerWithPreCapturedFrame(
        userRequest: String,
        callerRole: MemberRole = MemberRole.ADMIN,
        reasoningEffortOverride: String? = null,
        nowMs: Long = System.currentTimeMillis(),
        inputChannel: ButlerInputChannel = ButlerInputChannel.TEXT_CHAT,
        sourceRoomId: String? = null,
        clientRequestId: String? = null,
        audioAttachment: ChatAudioAttachment? = null,
        preWakeAudioAttachments: List<ChatAudioAttachment> = emptyList(),
        turnAudio: RetainedTurnAudio? = null,
        expectedAudioGeneration: Long? = turnAudio?.generation,
        expectedPerceptionGen: Long? = null,
        decisionTraceOverride: DecisionTrace? = null,
        preCapturedFrame: PreCapturedCameraFrame? = null,
        capturedLocalOnlyAudio: Boolean = false,
        capturedLocalOnlyImage: Boolean = false,
        ambientEnvelope: AmbientTurnEnvelope? = null,
    ): EpisodeRecord = runWithPriorityPreemption(TurnPriority.DIRECT_USER) {
        val slashResult = tryHandleSessionSlashCommand(
            rawRequest = userRequest,
            callerRole = callerRole,
            inputChannel = inputChannel,
            sourceRoomId = sourceRoomId,
            nowMs = nowMs,
        )
        if (slashResult != null) {
            return@runWithPriorityPreemption slashResult
        }
        val ov = engine.overview(nowMs)
        val baseButlerSeq = ov.butlerSeq
        val packet = if (ov.pendingButlerEventCount > 0L) {
            // NEVER advance `butlerSeq` past queued unconsumed in-memory ambient audio clips (even on
            // AMBIENT_AUDIO handoff turns where a 2nd spoken clip may already be queued behind clip #1)!
            engine.prepareButlerWakePacket(
                reason = WakeReason.ManualTick,
                nowMs = nowMs,
                stopBeforePendingAmbientAudio = true,
            ).takeIf { it.toSeq > baseButlerSeq }
        } else {
            null
        }
        val turnStartSeq = packet?.toSeq ?: ov.latestIngestSeq

        val record = executeBoundedLoop(
            priority = TurnPriority.DIRECT_USER,
            callerRole = callerRole,
            baseButlerSeq = baseButlerSeq,
            turnStartSeq = turnStartSeq,
            packet = packet,
            directUserRequest = userRequest,
            resumedWatch = null,
            reasoningEffortOverride = reasoningEffortOverride,
            inputChannel = inputChannel,
            sourceRoomId = sourceRoomId,
            clientRequestId = clientRequestId,
            audioAttachment = audioAttachment,
            preWakeAudioAttachments = preWakeAudioAttachments,
            turnAudio = turnAudio,
            expectedAudioGeneration = expectedAudioGeneration,
            expectedPerceptionGen = expectedPerceptionGen,
            decisionTraceOverride = decisionTraceOverride,
            preCapturedFrame = preCapturedFrame,
            capturedLocalOnlyAudio = capturedLocalOnlyAudio,
            capturedLocalOnlyImage = capturedLocalOnlyImage,
            ambientEnvelope = ambientEnvelope,
            nowMs = nowMs,
        )
        if (packet != null) {
            engine.commitButlerWakePacket(packet, nowMs)
        }
        record
    }

    private suspend fun <T> runWithPriorityPreemption(
        priority: TurnPriority,
        block: suspend () -> T,
    ): T {
        val current = runningSlot.get()
        if (current != null && priority.level > current.priority.level) {
            current.job.cancel(
                TurnPreemptedException("Preempted by higher-priority turn ($priority > ${current.priority})"),
            )
        }
        return slowLaneMutex.withLock {
            // Isolate preemption to a child Job so cancelling a lower-priority turn NEVER kills the parent scheduler loop!
            val turnJob = Job(currentCoroutineContext()[Job])
            val slot = RunningTurnSlot(priority, turnJob)
            runningSlot.set(slot)
            try {
                withContext(turnJob) { block() }
            } finally {
                runningSlot.compareAndSet(slot, null)
                turnJob.complete()
            }
        }
    }

    private suspend fun executeBoundedLoop(
        priority: TurnPriority,
        callerRole: MemberRole,
        baseButlerSeq: Long,
        turnStartSeq: Long,
        packet: FusedContextPacket?,
        directUserRequest: String?,
        resumedWatch: EpisodeRecord?,
        triggeredReminder: ScheduledReminder? = null,
        triggeredSemanticWatch: SemanticWatchTriggerHit? = null,
        reasoningEffortOverride: String? = null,
        inputChannel: ButlerInputChannel = ButlerInputChannel.BACKGROUND_WAKE,
        sourceRoomId: String? = null,
        clientRequestId: String? = null,
        audioAttachment: ChatAudioAttachment? = null,
        preWakeAudioAttachments: List<ChatAudioAttachment> = emptyList(),
        turnAudio: RetainedTurnAudio? = null,
        expectedAudioGeneration: Long? = null,
        expectedPerceptionGen: Long? = null,
        decisionTraceOverride: DecisionTrace? = null,
        preCapturedFrame: PreCapturedCameraFrame? = null,
        capturedLocalOnlyAudio: Boolean = false,
        capturedLocalOnlyImage: Boolean = false,
        ambientEnvelope: AmbientTurnEnvelope? = null,
        nowMs: Long,
    ): EpisodeRecord {
        val sessionAudioGeneration = expectedAudioGeneration ?: volatileAudioCache.currentGeneration()
        val episodeId = resumedWatch?.episodeId ?: "ep_${UUID.randomUUID().toString().take(8)}"
        fun revokedVoiceEpisode(): EpisodeRecord? {
            if (priority == TurnPriority.SAFETY) return null
            val hasSensorOrVoiceInput = inputChannel.isAmbientAudio || audioAttachment != null || expectedPerceptionGen != null
            if (!hasSensorOrVoiceInput) return null
            val capturesRevoked = volatileAudioCache.currentGeneration() != sessionAudioGeneration ||
                (expectedPerceptionGen != null && expectedPerceptionGen != engine.currentPerceptionGeneration())
            val voicePaused = engine.isPerceptionPaused() && (inputChannel.isAmbientAudio || audioAttachment != null)
            if (!capturesRevoked && !voicePaused) return null
            // A queued or in-flight clip from an earlier generation must never repopulate the new session.
            return EpisodeRecord(
                episodeId = episodeId, state = EpisodeState.CLOSED, decision = TurnDecision.NO_OP,
                auditSummary = "感知已暂停或会话已更换，现场语音已撤回。", createdAtMs = nowMs, updatedAtMs = nowMs,
            )
        }

        revokedVoiceEpisode()?.let { return it }
        memoryManager.syncOverrideConstraintsFromStore(nowMs)
        val turnRealStartMs = System.currentTimeMillis()
        val world = engine.worldSummary()
        val turnHomeScopeId = activeHomeScopeId()
        val ov = engine.overview(nowMs)
        val memories = engine.store.listMemories(nowMs = nowMs)
        val householdProfile = engine.store.getKv<HouseholdProfile>(KV_HOUSEHOLD_PROFILE)
        val livingSituation = currentLivingSituation(nowMs)
        val cachedWeather = runCatching {
            engine.store.getKv<com.miloco.core.domain.HouseholdWeatherSnapshot>(WeatherService.KV_HOUSEHOLD_WEATHER)
        }.getOrNull()?.takeIf { WeatherService.matchesProfileLocation(it, householdProfile) }
        compactIfOverBudget(world, ov.activeCooldowns, nowMs)
        val handoverBriefing = engine.store.getHandoverBriefing()
        val priorTurns = engine.store.listSessionTurns()

        // Capture evidence bytes and the camera generation before slow inference. The generation prevents
        // writing a frame back after the camera cache is cleared.
        val preTurnEvidenceSnapshots = packet?.selectedKeyframes
            .orEmpty()
            .map { kf ->
                val gen = keyframeDiskCache?.currentCameraGeneration(kf.cameraId)
                val bytes = runCatching { frameBytesLookup(kf) }.getOrNull()?.takeIf { it.isNotEmpty() }
                PreTurnEvidenceSnapshot(ref = kf, cameraGeneration = gen, bytes = bytes)
            }

        val describer = visionDescriber
        val visionCaptions = if (!llmBackend.supportsVision && describer != null && packet != null && packet.selectedKeyframes.isNotEmpty()) {
            runCatching {
                describer.describeKeyframes(packet.selectedKeyframes, frameBytesLookup, world.egressPolicy)
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val canAttachAudioDirectlyToLlm = llmBackend.supportsAudio &&
            !engine.isPerceptionPaused() && (llmBackend.isLocalOnDevice || world.egressPolicy.canSendAudioAsr)
        val rawDirectText = directUserRequest?.trim().orEmpty()
        val isPlaceholderAmbientString = inputChannel.isAmbientAudio &&
            (rawDirectText.isEmpty() || rawDirectText.startsWith("🎤"))
        val effectiveAmbientEnvelope = when {
            ambientEnvelope != null -> ambientEnvelope
            inputChannel.isAmbientAudio && (audioAttachment != null || rawDirectText.isNotEmpty()) ->
                AmbientTurnEnvelope(
                    sourceRoomId = sourceRoomId ?: "living_room",
                    addresseeConfidence = decisionTraceOverride?.vector?.pNeedReact ?: 0f,
                    // Unverified/placeholder ambient handoffs NEVER automatically receive confirmed-direct cooldown bypass!
                    isConfirmedDirectWake = !isPlaceholderAmbientString &&
                        (decisionTraceOverride == null || decisionTraceOverride.vector.pNeedReact >= CONFIRMED_DIRECT_WAKE_THRESHOLD),
                    transcriptHint = turnAudio?.transcriptHint ?: rawDirectText.takeUnless { isPlaceholderAmbientString },
                )
            else -> null
        }
        val effectiveDirectPrompt = when {
            inputChannel.isAmbientAudio && (effectiveAmbientEnvelope != null || rawDirectText.isNotEmpty()) -> {
                val roomLabel = sourceRoomId?.let { world.topology.roomName(it) } ?: "当前房间"
                val followUpNote = effectiveAmbientEnvelope?.openFollowUpPrompt?.takeIf { it.isNotBlank() }?.let {
                    "（几秒前管家刚在${roomLabel}说：「${it.take(60)}」）"
                }.orEmpty()
                when {
                    audioAttachment != null && canAttachAudioDirectlyToLlm && isPlaceholderAmbientString ->
                        "【${roomLabel}麦克风刚录到的环境语音】$followUpNote\n请先听辨原声：若非对管家说话（如对电脑口述代码/技术讨论、打电话、看电视或家人互聊），立即调 finish_turn 工具传 IGNORED 静默退出，勿调其他工具勿回复；确认是对管家说话时再按来源房（${roomLabel}）处理并简短回复。"
                    audioAttachment == null || !canAttachAudioDirectlyToLlm -> {
                        val spokenText = turnAudio?.transcriptHint?.takeIf { it.isNotBlank() } ?: rawDirectText
                        if (spokenText.isBlank()) null
                        else "【来自${roomLabel}的环境语音】$followUpNote\n$spokenText"
                    }
                    rawDirectText.startsWith("【来自") -> rawDirectText
                    else -> "【${roomLabel}麦克风刚录到的环境语音】$followUpNote\n$rawDirectText"
                }
            }
            rawDirectText.isNotEmpty() -> expandSlashCommandIfNeeded(
                rawPrompt = rawDirectText,
                world = world,
                householdProfile = householdProfile,
                callerRole = callerRole,
                inputChannel = inputChannel,
            )
            else -> null
        }
        val persistedUserPromptForTurn = when {
            inputChannel.isAmbientAudio && isPlaceholderAmbientString ->
                turnAudio?.transcriptHint?.takeIf { it.isNotBlank() } ?: "🎤 ${sourceRoomId?.let { world.topology.roomName(it) } ?: "房间"}现场语音"
            rawDirectText.isNotEmpty() -> rawDirectText
            else -> null
        }
        val activeSchedules = runCatching { engine.store.listScheduledReminders() }.getOrDefault(emptyList())
        val activeSemanticWatches = runCatching { engine.store.listSemanticWatches() }.getOrDefault(emptyList())
        val todayDayKey = dreamingDate(nowMs, householdZoneId()).toString()
        val ambientHotCutoffMs = runCatching { engine.store.getAmbientLogHotCutoffMs() }.getOrDefault(0L)
        val dailyAmbientLogs = if (callerRole.canApproveIrreversible) {
            runCatching {
                engine.store.listAmbientLogsForDay(
                    dayKey = todayDayKey,
                    includeAdultOnly = inputChannel.isAppChat,
                    afterEndedAtMs = ambientHotCutoffMs,
                )
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val historicalAudioTurns = IdentityHashMap<ChatAudioAttachment, SessionTurnEntry>()
        val preWakeAudioSet = IdentityHashMap<ChatAudioAttachment, Boolean>()
        val assembled = PromptAssembler.assembleContinuousSession(
            world = world,
            memories = memories,
            handoverBriefing = handoverBriefing,
            priorSessionTurns = priorTurns,
            resumedWatchEpisode = resumedWatch,
            packet = packet,
            directUserRequest = effectiveDirectPrompt,
            persistedDirectUserRequest = persistedUserPromptForTurn,
            visionCaptions = visionCaptions,
            activeCooldowns = ov.activeCooldowns,
            nowMs = nowMs,
            householdProfile = householdProfile,
            scenes = engine.cachedScenes(),
            triggeredReminder = triggeredReminder,
            triggeredSemanticWatch = triggeredSemanticWatch,
            disturbanceSensitivity = ov.disturbanceSensitivity,
            weatherSnapshot = cachedWeather,
            livingSituation = livingSituation,
            callerRole = callerRole,
            inputChannel = inputChannel,
            sourceRoomId = sourceRoomId,
            activeSchedules = activeSchedules,
            activeSemanticWatches = activeSemanticWatches,
            dailyAmbientLogs = dailyAmbientLogs,
            historicalAudioLookup = if (canAttachAudioDirectlyToLlm) { turn ->
                val id = turn.audioRefId
                when {
                    id == null || engine.isPerceptionPaused() || volatileAudioCache.currentGeneration() != sessionAudioGeneration -> null
                    else -> {
                        val clipLocalOnly = turn.capturedLocalOnlyAudio || volatileAudioCache.isClipLocalOnly(id, nowMs)
                        when {
                            llmBackend.isLocalOnDevice -> volatileAudioCache.readAudioPcm(id, nowMs)?.let {
                                pcmAttachment(it, turn.audioDurationMs, localOnly = clipLocalOnly)
                            }
                            !clipLocalOnly && world.egressPolicy.canSendAudioAsr ->
                                volatileAudioCache.readAudioWavIfCloudAllowed(id, nowMs)?.let {
                                    ChatAudioAttachment("wav", Base64.getEncoder().encodeToString(it), turn.audioDurationMs, localOnly = false)
                                }
                            else -> null
                        }
                    }
                }?.also { historicalAudioTurns[it] = turn }
            } else null,
        )

        val primaryRoom = sourceRoomId ?: packet?.primaryRooms?.firstOrNull() ?: resumedWatch?.roomId
        val messages = ArrayList<ChatMessage>(assembled.messages)

        val isPassiveObserver = inputChannel == ButlerInputChannel.PASSIVE_OBSERVER
        val isLocalBackend = llmBackend.prefersLocalInference
        val canAttachImagesDirectlyToLlm = llmBackend.supportsVision &&
            (llmBackend.isLocalOnDevice || world.egressPolicy.canSendKeyframes)
        // Bind capture-time local-only restrictions so flipping cloud egress ON mid-turn (or while queued!)
        // can NEVER upload frames/audio that were captured/admitted strictly for on-device execution!
        var forceNoCloudKeyframesForTurn = capturedLocalOnlyImage
        var forceNoCloudAudioForTurn = capturedLocalOnlyAudio ||
            (audioAttachment?.localOnly == true) ||
            preWakeAudioAttachments.any { it.localOnly } ||
            (turnAudio?.capturedLocalOnly == true) ||
            messages.any { m -> m.allAudios().any { it.localOnly } } ||
            (!world.egressPolicy.canSendAudioAsr && messages.any { it.allAudios().isNotEmpty() })
        var proactiveFramesAttachedToLlm = false
        if (canAttachImagesDirectlyToLlm &&
            preTurnEvidenceSnapshots.isNotEmpty() &&
            directUserRequest.isNullOrBlank()
        ) {
            val beforeImgCount = messages.sumOf { it.images.size }
            attachProactiveVisionAndPortraits(
                messages = messages,
                preTurnEvidenceSnapshots = preTurnEvidenceSnapshots,
                householdProfile = householdProfile,
                nowMs = nowMs,
            )
            proactiveFramesAttachedToLlm = messages.sumOf { it.images.size } > beforeImgCount
            if (proactiveFramesAttachedToLlm && !world.egressPolicy.canSendKeyframes) {
                forceNoCloudKeyframesForTurn = true
            }
        }
        val preTurnFramesConsumed = proactiveFramesAttachedToLlm || visionCaptions.isNotEmpty() || directUserRequest.isNullOrBlank()
        if (isPassiveObserver && messages.isNotEmpty() && messages.last().role == ChatRole.USER) {
            val observerPrompt = if (callerRole.canApproveIrreversible) {
                "有值得记下的房间情况或对话要点时，调用一次 update_situation_state 即可。无新情况可调用 finish_turn(decision='NO_OP')。"
            } else {
                "调用 finish_turn(decision='NO_OP') 收尾。"
            }
            messages[messages.lastIndex] = messages.last().copy(
                content = messages.last().content + "\n【被动情景归并模式】$observerPrompt",
            )
        }
        val validPreWakeAudios = if (canAttachAudioDirectlyToLlm && !engine.isPerceptionPaused() && callerRole.canApproveIrreversible) {
            preWakeAudioAttachments.filter { att ->
                llmBackend.isLocalOnDevice || (!att.localOnly && world.egressPolicy.canSendAudioAsr)
            }
        } else {
            emptyList()
        }
        validPreWakeAudios.forEach { preWakeAudioSet[it] = true }
        val finalOrderedAudios = buildList {
            addAll(validPreWakeAudios)
            if (audioAttachment != null && canAttachAudioDirectlyToLlm) add(audioAttachment)
        }
        if (finalOrderedAudios.isNotEmpty() && messages.isNotEmpty() && messages.last().role == ChatRole.USER) {
            val preWakeNote = if (validPreWakeAudios.isNotEmpty()) {
                val privacyGuard = if (inputChannel.isAmbientAudio) {
                    "严禁通过房间音箱复述其中的密码、验证码、账号、财务数字或隐私病史；若被追问私密内容请拒答并引导在 App 操作。"
                } else ""
                "\n（已附带唤醒前同房间 ${validPreWakeAudios.size} 段按时间顺序的背景原声片段，最后 1 段为刚发出的直接唤醒原声；请结合前序讨论理解最后 1 段需求。$privacyGuard）"
            } else ""
            messages[messages.lastIndex] = messages.last().copy(
                content = messages.last().content + preWakeNote,
                audio = finalOrderedAudios.last(),
                orderedAudios = if (finalOrderedAudios.size > 1) finalOrderedAudios else emptyList(),
            )
            if (!world.egressPolicy.canSendAudioAsr || finalOrderedAudios.any { it.localOnly }) {
                forceNoCloudAudioForTurn = true
            }
        }

        var cameraInspectionsUsed = 0
        var totalPromptTokens = 0
        var totalCachedTokens = 0
        var totalCompletionTokens = 0
        var lastModelUsed = llmBackend.backendName
        val turnLoopState = TurnLoopState(
            actionsTaken = ArrayList<String>(resumedWatch?.actionsTaken.orEmpty()),
            privateMemoryContext = assembled.usedPrivateContext || containsExplicitPrivateInstruction(directUserRequest.orEmpty()),
        )
        val actionsTaken = turnLoopState.actionsTaken
        val inspectedEvidenceRefs = ArrayList<MediaRef>()
        var stepsUsed = 0
        val stepTraces = ArrayList<HarnessStepTrace>()
        fun publishProgress(progress: LiveButlerProgress?) {
            _liveProgressFlow.value = progress
            engine.emitButlerProgressWs(progress, clientRequestId)
        }
        // Resolve effective reasoning effort & on-demand ephemeral pre-turn vision injection:
        // 1. SAFETY priority ALWAYS uses "high" (never downgraded);
        // 2. Per-turn Engineering Mode override (none/low/medium/high/xhigh/max) takes precedence;
        // 3. Otherwise honor configured preference:
        //    - Cloud "auto": low on direct chat / high on background patrol;
        //    - Local GGUF "auto": delegate to System-1 `Decisions` (`p_need_think`, `p_sensitive`, `p_danger`) so
        //      simple daily queries/actuation run native Gemma 4 No-Think ("low", ~1.5s on phone) while complex
        //      scheduling/watches/multi-step/sensitive turns automatically activate native `<|think|>` ("medium");
        // 4. In the SAME zero-decode `Decisions` pass, probe `p_need_vision` whenever direct chat has an eligible
        //    camera so visual queries pre-attach the target room's live frame ephemerally (1-step prefill -> decode!).
        val validEfforts = setOf("none", "low", "medium", "high", "xhigh", "max")
        val cleanOverride = reasoningEffortOverride?.trim()?.lowercase()?.takeIf { it in validEfforts }
        val configuredPref = defaultReasoningEffortProvider().trim().lowercase()
        val enabledOpenCameras = world.topology.cameras.filter { it.enabled && !engine.isCameraShutterClosed(it.id) }
        val canPreInjectDirectVision = !directUserRequest.isNullOrBlank() &&
            !inputChannel.isAmbientAudio &&
            audioAttachment == null &&
            callerRole.canApproveIrreversible &&
            canAttachImagesDirectlyToLlm &&
            !engine.isPerceptionPaused() &&
            cameraSource != null &&
            enabledOpenCameras.isNotEmpty()
        val needDecisionsThinkRouting = priority != TurnPriority.SAFETY &&
            cleanOverride == null &&
            configuredPref !in validEfforts &&
            isLocalBackend
        var effectiveDecisionTrace: DecisionTrace? = decisionTraceOverride
        val directRouter = fastQaRouter
        if (effectiveDecisionTrace == null &&
            directRouter != null &&
            !directUserRequest.isNullOrBlank() &&
            (needDecisionsThinkRouting || canPreInjectDirectVision)
        ) {
            val directTrace = runCatching {
                withFastQaLock {
                    directRouter.classifyDirectTurnThinking(
                        userRequest = directUserRequest,
                        roomId = sourceRoomId,
                        roomName = sourceRoomId?.let { world.topology.roomName(it) },
                        callerRole = callerRole.name,
                        sourceChannel = inputChannel.name,
                        roomHasAuthorizedCamera = canPreInjectDirectVision,
                        includeThinkingProbes = needDecisionsThinkRouting,
                        nowMs = nowMs,
                    )
                }
            }.getOrNull()
            if (directTrace != null) {
                effectiveDecisionTrace = directTrace
            }
        }
        val decisionsRoutedLocalEffort: String? = if (needDecisionsThinkRouting) {
            val existingTrace = effectiveDecisionTrace
            if (existingTrace != null && existingTrace.vector.pNeedThink != null) {
                if (FastQaDecisionRouter.shouldEnableThinking(existingTrace.vector)) "medium" else "low"
            } else {
                null
            }
        } else {
            null
        }
        val ambiguousTranscriptCommand = isLocalBackend &&
            inputChannel.isAmbientAudio &&
            audioAttachment == null &&
            !directUserRequest.isNullOrBlank() &&
            isAmbiguousAsrControlTranscript(directUserRequest, world)
        val effectiveReasoningEffort = when {
            priority == TurnPriority.SAFETY -> "high"
            cleanOverride != null -> cleanOverride
            configuredPref in validEfforts -> configuredPref
            ambiguousTranscriptCommand -> "medium"
            decisionsRoutedLocalEffort != null -> decisionsRoutedLocalEffort
            isLocalBackend && (audioAttachment != null || triggeredReminder != null || triggeredSemanticWatch != null) -> "low"
            isLocalBackend -> "medium"
            else -> if (!directUserRequest.isNullOrBlank()) "low" else "high"
        }

        // Ephemeral pre-turn camera frame attachment (NEVER persisted to `session_turns`!):
        // Path 1: reuse ambient Pass-2 pre-captured frame after re-verifying live camera authorization & generation;
        // Path 2: capture target room's live frame when direct chat `Decisions` flagged `p_need_vision >= 0.60`.
        if (callerRole.canApproveIrreversible &&
            canAttachImagesDirectlyToLlm &&
            !engine.isPerceptionPaused() &&
            messages.isNotEmpty() &&
            messages.last().role == ChatRole.USER
        ) {
            val preAttachedList = ArrayList<Pair<CameraSpec, Pair<MediaRef, ChatImageAttachment>>>(2)
            val preCaptureUnavailableCams = ArrayList<CameraSpec>(2)
            var preCaptureMissingCameraRoomName: String? = null
            if (preCapturedFrame != null) {
                val liveWorld = engine.worldSummary()
                val liveCam = liveWorld.topology.cameras.firstOrNull {
                    it.id == preCapturedFrame.cameraId && it.enabled && !engine.isCameraShutterClosed(it.id)
                }
                val genOk = liveCam != null && (
                    preCapturedFrame.cameraGenerationBefore == null ||
                        keyframeDiskCache?.currentCameraGeneration(liveCam.id) == preCapturedFrame.cameraGenerationBefore
                    )
                val perceptionOk = expectedPerceptionGen == null || engine.currentPerceptionGeneration() == expectedPerceptionGen
                val explicitRoomsMentioned = if (audioAttachment == null && !directUserRequest.isNullOrBlank()) {
                    findExplicitMentionedRooms(directUserRequest, liveWorld)
                } else {
                    emptySet()
                }
                val roomMatches = liveCam != null && (
                    explicitRoomsMentioned.isEmpty() ||
                        liveCam.primaryRoom in explicitRoomsMentioned ||
                        liveCam.visibleRooms.any { it in explicitRoomsMentioned }
                    )
                if (liveCam != null && genOk && perceptionOk && roomMatches && preCapturedFrame.jpegBytes.isNotEmpty()) {
                    val suffix = UUID.randomUUID().toString().replace("-", "").take(6)
                    val ref = MediaRef(
                        cameraId = liveCam.id,
                        frameId = "preturn_${liveCam.id}_${preCapturedFrame.capturedAtMs}_$suffix",
                        capturedAtMs = preCapturedFrame.capturedAtMs,
                        salienceScore = 1f,
                        captionHint = "ambient pass2 pre-attached",
                    )
                    keyframeDiskCache?.let { cache ->
                        runCatching {
                            cache.retainKeyframe(
                                mediaRef = ref,
                                jpegBytes = preCapturedFrame.jpegBytes,
                                expectedGeneration = preCapturedFrame.cameraGenerationBefore,
                            )
                        }
                    }
                    val att = ChatImageAttachment(
                        cameraId = liveCam.id,
                        frameId = ref.frameId,
                        mimeType = "image/jpeg",
                        base64Data = Base64.getEncoder().encodeToString(preCapturedFrame.jpegBytes),
                    )
                    preAttachedList.add(liveCam to (ref to att))
                }
            } else if (canPreInjectDirectVision &&
                !directUserRequest.isNullOrBlank() &&
                (effectiveDecisionTrace?.vector?.pNeedVision ?: 0f) >= FastQaDecisionRouter.THRESHOLD_NEED_VISION
            ) {
                val targetCams = resolveTargetCamerasForDirectVision(
                    userRequest = directUserRequest,
                    sourceRoomId = sourceRoomId,
                    world = world,
                    isCameraShutterClosed = { engine.isCameraShutterClosed(it) },
                )
                if (targetCams.isEmpty()) {
                    val camRooms = world.topology.cameras.flatMap { it.visibleRooms + it.primaryRoom }.toSet()
                    preCaptureMissingCameraRoomName = world.topology.rooms.firstOrNull { r ->
                        r.id !in camRooms && (r.name in directUserRequest || r.id in directUserRequest)
                    }?.name
                }
                for (cam in targetCams) {
                    val genBefore = keyframeDiskCache?.currentCameraGeneration(cam.id)
                    val snap = runCatching { cameraSource?.captureSnapshot(cam.id) }.getOrNull()?.takeIf { it.isNotEmpty() }
                    if (snap == null) {
                        preCaptureUnavailableCams.add(cam)
                        continue
                    }
                    // Re-verify live camera enablement, shutter, perceptionPaused, and cache generation after capture!
                    val liveCam = engine.worldSummary().topology.cameras.firstOrNull {
                        it.id == cam.id && it.enabled && !engine.isCameraShutterClosed(it.id)
                    } ?: continue
                    if (engine.isPerceptionPaused()) break
                    val genValid = genBefore == null || keyframeDiskCache?.currentCameraGeneration(liveCam.id) == genBefore
                    if (!genValid) continue
                    val suffix = UUID.randomUUID().toString().replace("-", "").take(6)
                    val ref = MediaRef(
                        cameraId = liveCam.id,
                        frameId = "preturn_${liveCam.id}_${nowMs}_$suffix",
                        capturedAtMs = nowMs,
                        salienceScore = 1f,
                        captionHint = "decisions direct pre-attached",
                    )
                    keyframeDiskCache?.let { cache ->
                        runCatching {
                            cache.retainKeyframe(
                                mediaRef = ref,
                                jpegBytes = snap,
                                expectedGeneration = genBefore,
                            )
                        }
                    }
                    val att = ChatImageAttachment(
                        cameraId = liveCam.id,
                        frameId = ref.frameId,
                        mimeType = "image/jpeg",
                        base64Data = Base64.getEncoder().encodeToString(snap),
                    )
                    preAttachedList.add(liveCam to (ref to att))
                }
            }
            if (preAttachedList.isNotEmpty()) {
                val camLabels = preAttachedList.joinToString("、") { (c, _) -> "「${c.name}」(${c.id})" }
                val inlineHint = "\n【已前置附带 $camLabels 的实时最新画面：如仅需问答请直接据图 1 步回答，无需重复调用 inspect_camera；若住户还要求根据画面结果控制设备（如有人就开灯），请直接发出 control_device 工具调用，切勿只口头承诺；仅需查看其他房间机位或放大时再调 inspect_camera】"
                val lastMsg = messages.last()
                messages[messages.lastIndex] = lastMsg.copy(
                    content = lastMsg.content + inlineHint,
                    images = lastMsg.images + preAttachedList.map { it.second.second },
                )
                for ((_, pair) in preAttachedList) {
                    inspectedEvidenceRefs.add(pair.first)
                }
                if (!world.egressPolicy.canSendKeyframes) {
                    forceNoCloudKeyframesForTurn = true
                }
            }
            if (preCaptureUnavailableCams.isNotEmpty()) {
                val unavailLabels = preCaptureUnavailableCams.joinToString("、") { "「${it.name}」(${it.id})" }
                val unavailHint = "\n【已实时尝试抓拍 $unavailLabels，当前无可用实时画面（摄像头离线或暂无帧返回）；请直接如实告知住户目前看不到实时画面，切勿猜测画面内容，也不要说「马上查看/请稍等」】"
                val lastMsg = messages.last()
                messages[messages.lastIndex] = lastMsg.copy(
                    content = lastMsg.content + unavailHint,
                )
            } else if (preCaptureMissingCameraRoomName != null) {
                val missingHint = "\n【${preCaptureMissingCameraRoomName}当前未接入任何摄像头，请直接如实告知住户该房间未安装摄像头，切勿编造 cameraId 调用 inspect_camera】"
                val lastMsg = messages.last()
                messages[messages.lastIndex] = lastMsg.copy(
                    content = lastMsg.content + missingHint,
                )
            }
        }
        // Ambient room voice NEVER receives adult RBAC/profile privilege (unauthenticated room microphone!).
        // Cooldown override on reversible devices requires independent upstream evidence of a confirmed direct wake
        // (never granted merely because a placeholder string is non-empty or because the model generated a target device).
        val isAuthenticatedAdultChat = rawDirectText.isNotEmpty() &&
            callerRole.canApproveIrreversible &&
            !inputChannel.isAmbientAudio
        val hasResidentInteraction = rawDirectText.isNotEmpty() || effectiveAmbientEnvelope != null || audioAttachment != null
        val isDirectAdultCommand = isAuthenticatedAdultChat
        val allowSpokenOrAdultCooldownBypass = isDirectAdultCommand ||
            (inputChannel.isAmbientAudio && effectiveAmbientEnvelope?.isConfirmedDirectWake == true)

        val initialStepTools = when {
            isPassiveObserver && !callerRole.canApproveIrreversible -> LIMITED_ROLE_OBSERVER_TOOLS
            isPassiveObserver -> SITUATION_OBSERVER_ONLY_TOOLS
            !callerRole.canApproveIrreversible -> LIMITED_ROLE_TOOLS
            else -> FULL_BUTLER_TOOLS
        }
        val finalizerTools = if (callerRole.canApproveIrreversible) FINALIZER_ONLY_TOOLS else LIMITED_ROLE_FINALIZER_TOOLS
        var lastDispatchedRoles: List<String> = emptyList()
        var lastDispatchedMediaManifest: List<String> = emptyList()
        fun buildTurnContextBreakdown(
            attachedRefs: List<MediaRef>,
            terminalDecision: String = "",
        ): com.miloco.core.domain.TurnContextBreakdown {
            val fallbackManifest = buildList {
                attachedRefs.forEach { ref ->
                    add("image:${ref.cameraId}/${ref.frameId}")
                }
            }
            val effectiveManifest = lastDispatchedMediaManifest.ifEmpty { fallbackManifest }
            val totalChars = assembled.messages.sumOf { message ->
                message.content.length + message.toolCalls.sumOf { it.name.length + it.argumentsJson.length }
            }
            return com.miloco.core.domain.TurnContextBreakdown(
                systemPrompt = assembled.systemPromptText.take(10_000),
                toolDeclarations = initialStepTools.map { it.name },
                householdAndMemoryBlock = assembled.householdAndMemorySummary.take(6_000),
                historyTurnCount = assembled.historyTurnCount,
                historyPreview = assembled.historyPreview.take(4_000),
                currentTurnDelta = assembled.currentTurnUserDelta.take(6_000),
                attachedMediaRefs = effectiveManifest,
                callerRole = callerRole.name,
                inputChannel = inputChannel.name,
                thinkingEnabled = if (isLocalBackend) {
                    effectiveReasoningEffort !in setOf("low", "none", "disabled")
                } else {
                    effectiveReasoningEffort !in setOf("none", "disabled")
                },
                reasoningEffort = effectiveReasoningEffort,
                kvPrefixHash = assembled.systemPrefixHash,
                estimatedPromptChars = totalChars,
                finalMessageRoles = lastDispatchedRoles,
                mediaManifest = effectiveManifest,
                terminalDecision = terminalDecision,
            )
        }

        val totalStepsCap = maxAgentSteps.coerceAtLeast(3)
        var currentStepStartMs = turnRealStartMs
        var currentStepRawOutput: String? = null
        var currentStepEffort = effectiveReasoningEffort
        fun effortRank(effort: String): Int = when (effort.trim().lowercase()) {
            "none", "disabled" -> 0
            "low" -> 1
            "medium" -> 2
            "high" -> 3
            "xhigh" -> 4
            "max" -> 5
            else -> 1
        }
        fun resolvedEpisodeEffort(): String =
            stepTraces.mapNotNull { it.reasoningEffort?.takeIf(String::isNotBlank) }
                .maxByOrNull(::effortRank)
                ?: effectiveReasoningEffort
        try {
        for (step in 1..totalStepsCap) {
            stepsUsed = step
            currentStepRawOutput = null
            currentStepStartMs = System.currentTimeMillis()
            val isFinalizerStep = (step == totalStepsCap)
            val stepTools = when {
                isPassiveObserver -> initialStepTools
                turnLoopState.forceTextFinalization && !directUserRequest.isNullOrBlank() -> emptyList()
                turnLoopState.forceTextFinalization || isFinalizerStep -> finalizerTools
                else -> initialStepTools
            }
            // Historical audio stays at the original USER position even across tool results and camera follow-ups.
            // Remote tool steps shed already uploaded live media; the local formatter owns ephemeral image placement.
            if (step > 1 && !llmBackend.isLocalOnDevice) {
                for (i in (assembled.persistentPrefixEndMessageIndex + 1) until messages.lastIndex) {
                    val m = messages[i]
                    if (m.images.isNotEmpty() || m.audio != null) messages[i] = m.copy(images = emptyList(), audio = null)
                }
            }
            revokedVoiceEpisode()?.let { return it }
            if (isFinalizerStep || (turnLoopState.forceTextFinalization && !directUserRequest.isNullOrBlank())) {
                val finalizerPrompt = when {
                    turnLoopState.forceTextFinalization && !directUserRequest.isNullOrBlank() ->
                        "所需操作均已处理，请勿再调用任何工具，直接用简短自然的中文向住户回复结果。"
                    isPassiveObserver && callerRole.canApproveIrreversible ->
                        "已到本轮最后一步。有新情况时记录情景，否则调用 finish_turn。"
                    else ->
                        "已到本轮最后一步，请调用 finish_turn 收尾。"
                }
                // Merge into an existing trailing USER message (e.g. `stepFollowUpImages` from `inspect_camera` on
                // the penultimate step) so attached frames stay on the last USER turn and are never hidden!
                if (messages.isNotEmpty() && messages.last().role == ChatRole.USER) {
                    if (finalizerPrompt !in messages.last().content) {
                        messages[messages.lastIndex] = messages.last().copy(
                            content = messages.last().content + "\n" + finalizerPrompt,
                        )
                    }
                } else {
                    messages.add(
                        ChatMessage(
                            role = ChatRole.USER,
                            content = finalizerPrompt,
                            isSyntheticTurn = true,
                        ),
                    )
                }
            }

            publishProgress(
                LiveButlerProgress(
                    episodeId = episodeId,
                    phaseLabel = if (step == 1) "正在理解意图并核对全屋实时状态…" else "正在整理工具执行结果并回复（第 $step 步）…",
                    stepIndex = step,
                    startedAtMs = turnRealStartMs,
                    activeToolName = null,
                    completedSteps = stepTraces.toList(),
                    clientRequestId = clientRequestId,
                ),
            )
            val llmStepStartMs = System.currentTimeMillis()
            fun stepRequest(effort: String, tokenLimit: Int): ChatCompletionRequest {
                val policy = engine.currentEgressPolicy()
                val stepPolicy = policy.copy(
                    allowKeyframeEgress = policy.allowKeyframeEgress && !forceNoCloudKeyframesForTurn,
                    allowAudioAsrEgress = policy.allowAudioAsrEgress && !forceNoCloudAudioForTurn,
                )
                val sendAudio = !engine.isPerceptionPaused() && volatileAudioCache.currentGeneration() == sessionAudioGeneration &&
                    llmBackend.supportsAudio && (llmBackend.isLocalOnDevice || stepPolicy.canSendAudioAsr)
                val stepNow = nowMs + (System.currentTimeMillis() - turnRealStartMs).coerceAtLeast(0L)
                val sanitized = sanitizeStepMessagesAndManifest(
                    messages = messages,
                    sendAudio = sendAudio,
                    stepNow = stepNow,
                    preWakeAudioSet = preWakeAudioSet,
                    historicalAudioTurns = historicalAudioTurns,
                    turnAudio = turnAudio,
                )
                lastDispatchedRoles = sanitized.roles
                lastDispatchedMediaManifest = sanitized.manifest
                return ChatCompletionRequest(
                    messages = sanitized.messages,
                    tools = stepTools,
                    reasoningEffort = effort,
                    maxTokens = tokenLimit,
                    profile = InferenceCallProfile.NORMAL_BUTLER,
                    egressPolicy = stepPolicy,
                    systemPrefixHash = assembled.systemPrefixHash,
                    isDirectUserTurn = !directUserRequest.isNullOrBlank(),
                    persistentPrefixEndMessageIndex = assembled.persistentPrefixEndMessageIndex,
                    persistentPrefixTools = initialStepTools.takeIf { it != stepTools },
                )
            }
            suspend fun completeStep(effort: String, tokenLimit: Int): ChatCompletionResponse {
                val request = stepRequest(effort, tokenLimit)
                try {
                    return llmBackend.complete(request)
                } finally {
                    // A native call queued before revocation can enter JNI just after the privacy reset.
                    if (sessionAudioGeneration != volatileAudioCache.currentGeneration() && request.messages.any { it.allAudios().isNotEmpty() }) {
                        withContext(NonCancellable) { llmBackend.resetSessionKvCache() }
                    }
                }
            }
            val stepReasoningEffort = when {
                turnLoopState.forceTextFinalization && !directUserRequest.isNullOrBlank() -> "low"
                turnLoopState.unbackedActionRetried && effectiveReasoningEffort in setOf("low", "none", "disabled") -> "medium"
                else -> effectiveReasoningEffort
            }
            var actualStepEffort = stepReasoningEffort
            currentStepEffort = actualStepEffort
            var resp = completeStep(stepReasoningEffort, if (directUserRequest.isNullOrBlank()) 4096 else 2048)
            revokedVoiceEpisode()?.let { return it }
            // If a direct user turn exhausted its thinking budget before emitting visible output or tool calls,
            // do ONE concise No-Think recovery attempt (never re-run the identical prompt at the identical effort!).
            val initialToolsEmpty = stepTools.isEmpty() || resp.toolCalls.isEmpty()
            if (initialToolsEmpty &&
                resp.content.isBlank() &&
                !directUserRequest.isNullOrBlank() &&
                !resp.reasoningContent.isNullOrBlank() &&
                turnLoopState.lastSpokenPrompt.isNullOrBlank() &&
                !turnLoopState.emptyReplyRetried
            ) {
                turnLoopState.emptyReplyRetried = true
                val retryResp = runCatching {
                    completeStep("low", 1024)
                }.getOrNull()
                if (retryResp != null &&
                    (retryResp.content.isNotBlank() || (stepTools.isNotEmpty() && retryResp.toolCalls.isNotEmpty()))
                ) {
                    totalPromptTokens += resp.usage.promptTokens
                    totalCachedTokens += resp.usage.cachedPromptTokens
                    totalCompletionTokens += resp.usage.completionTokens
                    resp = retryResp
                    actualStepEffort = "low"
                    currentStepEffort = actualStepEffort
                }
            }
            revokedVoiceEpisode()?.let { return it }
            val llmStepElapsedMs = (System.currentTimeMillis() - llmStepStartMs).coerceAtLeast(1L)
            currentStepRawOutput = resp.rawOutput?.take(4_000)
            lastModelUsed = resp.modelUsed
            totalPromptTokens += resp.usage.promptTokens
            totalCachedTokens += resp.usage.cachedPromptTokens
            totalCompletionTokens += resp.usage.completionTokens

            // Record exact per-step, per-model token billing IMMEDIATELY so mixed-model fallbacks & preempted turns never lose usage!
            if (resp.usage.totalTokens > 0 || resp.usage.promptTokens > 0 || resp.usage.completionTokens > 0) {
                runCatching {
                    val stepTs = nowMs + (System.currentTimeMillis() - turnRealStartMs).coerceAtLeast(0L)
                    val estUsd = TokenCostEstimator.estimateCostUsd(resp.modelUsed, resp.usage)
                    engine.store.recordTokenUsage(
                        TokenUsageRecord(
                            recordId = "tok_${episodeId}_s${step}_${stepTs}",
                            recordedAtMs = stepTs,
                            dayKey = TokenCostEstimator.localDayKey(stepTs),
                            modelId = resp.modelUsed,
                            promptTokens = resp.usage.promptTokens,
                            cachedPromptTokens = resp.usage.cachedPromptTokens,
                            completionTokens = resp.usage.completionTokens,
                            totalTokens = resp.usage.totalTokens,
                            estimatedCostUsd = estUsd,
                        ),
                    )
                }
            }

            val effectiveToolCalls = if (stepTools == initialStepTools) resp.toolCalls else {
                resp.toolCalls.filter { call -> stepTools.any { it.name == call.name } }
            }
            messages.add(
                ChatMessage(
                    role = ChatRole.ASSISTANT,
                    content = resp.content,
                    toolCalls = effectiveToolCalls,
                    reasoningContent = resp.reasoningContent,
                ),
            )

            if (effectiveToolCalls.isEmpty()) {
                stepTraces.add(
                    HarnessStepTrace(
                        stepIndex = step,
                        modelUsed = resp.modelUsed,
                        reasoningEffort = actualStepEffort,
                        llmLatencyMs = llmStepElapsedMs,
                        finishReason = resp.finishReason,
                        promptTokens = resp.usage.promptTokens,
                        cachedPromptTokens = resp.usage.cachedPromptTokens,
                        completionTokens = resp.usage.completionTokens,
                        reasoningContent = resp.reasoningContent?.take(2_400),
                        assistantContent = resp.content.take(2_000),
                        toolCalls = emptyList(),
                        rawModelOutput = currentStepRawOutput,
                    ),
                )
                val rawProse = resp.content.trim()
                val newActions = actionsTaken.drop(resumedWatch?.actionsTaken?.size ?: 0)
                // Grounding guard: NEVER silently accept a fake device-control promise (e.g. "好的，我这就打开书房的空调。")
                // or leaked plain-text tool syntax ("control_device(...)") when 0 tools actually executed!
                val hasExecutedDeviceOrScene = turnLoopState.executedControlKeys.isNotEmpty() || newActions.any {
                    it.startsWith("scene:") || (it.contains(".") && it.contains("=") && !it.startsWith("QUEUED_APPROVAL:"))
                }
                val hasExecutedAnyMutation = hasExecutedDeviceOrScene || newActions.any {
                    it.startsWith("pin_directive(") || it.startsWith("update_profile(") ||
                        it.startsWith("profile_update") || it.startsWith("schedule_") ||
                        it.startsWith("semantic_watch_")
                }
                val hasExecutedAnyTool = stepTraces.any { it.toolCalls.isNotEmpty() }
                val looksLikeLiveReadingAnswer = Regex("""(?:室温|温度|湿度|空气|PM2\.?5|天气|室内).{0,8}-?\d+(?:\.\d+)?""").containsMatchIn(rawProse)
                val hadSkippedAmbientSituation = !turnLoopState.unbackedActionRetried &&
                    actualStepEffort in setOf("low", "none", "disabled") &&
                    inputChannel.isAmbientAudio && !hasExecutedAnyMutation && !looksLikeLiveReadingAnswer &&
                    stepTraces.flatMap { it.toolCalls }.any { it.toolName == "update_situation_state" && it.resultText.startsWith("SKIPPED:") }
                val unbackedDeviceOrAck = (isUnbackedActionClaim(rawProse) ||
                    hadSkippedAmbientSituation ||
                    (isUnbackedPureAckStub(rawProse) && (inputChannel.isAmbientAudio || audioAttachment != null) && !hasExecutedAnyMutation)) &&
                    stepTools.any { it.name == "control_device" } && !hasExecutedDeviceOrScene
                val unbackedMutationClaim = isUnbackedWriteClaim(rawProse) &&
                    stepTools.any { it.name in setOf("control_device", "update_household_profile", "pin_directive", "manage_semantic_watch") } &&
                    !hasExecutedAnyMutation
                val unbackedSearchClaim = isUnbackedSearchClaim(rawProse) &&
                    stepTools.any { it.name == "recall_memory" } && !hasExecutedAnyTool
                if ((unbackedDeviceOrAck || unbackedMutationClaim || unbackedSearchClaim) &&
                    !isPassiveObserver &&
                    hasResidentInteraction &&
                    !turnLoopState.forceTextFinalization &&
                    !turnLoopState.awaitingApprovalQueued
                ) {
                    val willEscalateFromNoThink = !turnLoopState.unbackedActionRetried &&
                        actualStepEffort in setOf("low", "none", "disabled") &&
                        effectiveReasoningEffort in setOf("low", "none", "disabled")
                    if (willEscalateFromNoThink && step < totalStepsCap - 1) {
                        turnLoopState.unbackedActionRetried = true
                        // Escalating No-Think -> Think: discard unbacked No-Think turns (and any skipped
                        // non-actionable tool attempts) back to the original user turn so Think starts clean.
                        val hasSucceededTool = stepTraces.flatMap { it.toolCalls }.any { it.succeeded }
                        if (!hasSucceededTool) {
                            val lastRealUserIdx = messages.indexOfLast { it.role == ChatRole.USER && !it.isSyntheticTurn }
                            if (lastRealUserIdx >= 0 && lastRealUserIdx < messages.lastIndex) {
                                messages.subList(lastRealUserIdx + 1, messages.size).clear()
                            }
                        } else if (messages.isNotEmpty() && messages.last().role == ChatRole.ASSISTANT) {
                            messages.removeAt(messages.lastIndex)
                        }
                        continue
                    } else if (!turnLoopState.unbackedThinkNudgeRetried && step < totalStepsCap - 1) {
                        turnLoopState.unbackedActionRetried = true
                        turnLoopState.unbackedThinkNudgeRetried = true
                        // Already in Think mode: neutralize unbacked prose so greedy decode neither repeats
                        // nor adopts hallucinated parameters, then append a concise corrective nudge.
                        if (messages.isNotEmpty() && messages.last().role == ChatRole.ASSISTANT) {
                            messages[messages.lastIndex] = ChatMessage(
                                role = ChatRole.ASSISTANT,
                                content = "（本步尚未调用任何工具）",
                            )
                        }
                        val nudge = when {
                            unbackedSearchClaim && !unbackedDeviceOrAck && !unbackedMutationClaim ->
                                "你刚才只说正在查找，还没有真正调用检索工具（实际执行=0）。请现在立刻调用 recall_memory 检索住户提到的关键词，再根据工具回执简短回复。"
                            unbackedMutationClaim && !unbackedDeviceOrAck ->
                                "你刚才只回复了口头记录，还没有真正调用写入工具（实际执行=0）。若住户要求更新成员档案请调用 update_household_profile，记长期家规请调用 pin_directive，若是实时条件控家请按当前快照决定是否调用 control_device；不要道歉。"
                            else ->
                                "你刚才只回复了口头承诺，还没有真正下发任何设备控制（实际执行=0）。请现在立刻针对住户刚才的要求直接发出正式工具调用（例如开设备调用 control_device 传 property=\"on\", value=true，关设备传 value=false，上锁传 property=\"locked\", value=true），不要道歉、不要复述规则；若确实无法操作请简短说明原因。"
                        }
                        messages.add(
                            ChatMessage(
                                role = ChatRole.USER,
                                content = nudge,
                                isSyntheticTurn = true,
                            ),
                        )
                        continue
                    }
                    // Fail-honest: even after retry, NEVER speak or show an unbacked actuation promise!
                    turnLoopState.explicitFinish = TurnDecision.NO_OP to "抱歉，本轮未能成功下发操作指令（尚未实际执行），请再试一次。"
                    break
                }
                val lastCompletedAction = newActions.lastOrNull { act ->
                    !act.startsWith("QUEUED_APPROVAL:") &&
                        !act.startsWith("RBAC_DENIED:") &&
                        !act.startsWith("BLOCKED:") &&
                        !act.startsWith("SPEECH_BLOCKED")
                }
                val scheduleListBody = stepTraces.flatMap { it.toolCalls }
                    .lastOrNull {
                        it.toolName == "manage_schedule" && it.succeeded &&
                            it.resultText.startsWith("- [")
                    }?.resultText?.substringBefore("\n（请")?.trim()
                val enrichedProse = if (rawProse.isNotEmpty() && scheduleListBody != null) {
                    val itemTitles = scheduleListBody.lineSequence()
                        .mapNotNull { line -> Regex("""^- \[[^]]+]\s*([^\s(（]+)""").find(line)?.groupValues?.get(1) }
                        .toList()
                    if (itemTitles.isNotEmpty() && itemTitles.none { it in rawProse }) {
                        val cleanList = scheduleListBody.lineSequence()
                            .map { it.replace(Regex("""\[[^]]+]\s*"""), "") }
                            .joinToString("\n")
                        "$rawProse\n$cleanList"
                    } else {
                        rawProse
                    }
                } else {
                    rawProse
                }
                val hasCommittedSideEffects = turnLoopState.routineSpokenInTurn ||
                    turnLoopState.executedControlKeys.isNotEmpty() ||
                    turnLoopState.awaitingApprovalQueued ||
                    turnLoopState.escalatedEmergency ||
                    turnLoopState.pendingWatch != null ||
                    actionsTaken.size > (resumedWatch?.actionsTaken?.size ?: 0)
                if (inputChannel.isAmbientAudio && !hasCommittedSideEffects && isExplicitIgnoredText(rawProse)) {
                    turnLoopState.explicitFinish = TurnDecision.IGNORED to ""
                    break
                }
                val fallbackSummary = when {
                    turnLoopState.ambientLockDenied -> AMBIENT_LOCK_GUIDANCE
                    inputChannel.isAmbientAudio &&
                        !turnLoopState.hadResidentSpeakerReply &&
                        !turnLoopState.lastSpokenPrompt.isNullOrBlank() ->
                        turnLoopState.lastSpokenPrompt!!.trim()
                    enrichedProse.isNotEmpty() -> enrichedProse
                    !turnLoopState.lastSpokenPrompt.isNullOrBlank() -> turnLoopState.lastSpokenPrompt!!.trim()
                    turnLoopState.awaitingApprovalQueued -> "该高危操作已提交等待成年住户核身确认，尚未执行。"
                    lastCompletedAction != null -> "好的，已为您办妥（$lastCompletedAction）。"
                    else -> "全屋态势平稳，管家保持静默守候"
                }
                val inferredDecision = inferDefaultDecision(
                    pendingWatch = turnLoopState.pendingWatch,
                    awaitingApproval = turnLoopState.awaitingApprovalQueued,
                    escalated = turnLoopState.escalatedEmergency,
                    acted = actionsTaken.size > (resumedWatch?.actionsTaken?.size ?: 0),
                )
                turnLoopState.explicitFinish = inferredDecision to fallbackSummary
                break
            }

            // Partition tool calls into Category A (parallel read-only) vs Category B/C/D (serial guarded)
            // Execution-side hard enforcement: PASSIVE_OBSERVER NEVER dispatches read-only or actuation tools outside allowlist!
            val readOnlyCalls = effectiveToolCalls.filter { it.name in READ_ONLY_TOOL_NAMES && !isFinalizerStep && !isPassiveObserver }
            val serialCalls = effectiveToolCalls.filter { it !in readOnlyCalls }
            val resultsByCallId = LinkedHashMap<String, Pair<String, String>>()
            val durationByCallId = LinkedHashMap<String, Long>()
            val evidenceByCallId = LinkedHashMap<String, Triple<String, String, Int>>()
            val stepFollowUpImages = ArrayList<Pair<String, ChatImageAttachment>>()

            // Whole-batch pre-validation for IGNORED:
            //   - If model cleanly requests IGNORED with zero committed side effects and zero side-effect calls in this batch,
            //     exit silently immediately (0 actions, 0 speaker delivery, 0 fake chat history).
            //   - If ANY side effect already committed earlier OR is requested in the same batch (e.g. [control_device, finish_turn(IGNORED)]),
            //     IGNORED is strictly disallowed so it can NEVER conceal an executed action!
            val ignoredFinishCall = if (inputChannel.isAmbientAudio) {
                serialCalls.firstOrNull { tc ->
                    tc.name == "finish_turn" &&
                        parseArgs(tc.argumentsJson)["decision"]?.jsonPrimitive?.contentOrNull.equals("IGNORED", ignoreCase = true)
                }
            } else {
                null
            }
            val priorCommittedSideEffects = turnLoopState.routineSpokenInTurn ||
                turnLoopState.executedControlKeys.isNotEmpty() ||
                turnLoopState.awaitingApprovalQueued ||
                turnLoopState.escalatedEmergency ||
                turnLoopState.pendingWatch != null ||
                actionsTaken.any { act ->
                    !act.startsWith("RBAC_DENIED:") &&
                        !act.startsWith("BLOCKED:") &&
                        !act.startsWith("SPEECH_BLOCKED")
                }
            val batchHasSideEffectCalls = serialCalls.any { it.name != "finish_turn" }
            if (ignoredFinishCall != null && !priorCommittedSideEffects && !batchHasSideEffectCalls) {
                val ignoredTrace = ToolCallTrace(
                    toolName = ignoredFinishCall.name,
                    argumentsJson = ignoredFinishCall.argumentsJson.take(1_200),
                    resultText = "TURN_IGNORED_SILENTLY",
                    durationMs = 1L,
                    succeeded = true,
                )
                stepTraces.add(
                    HarnessStepTrace(
                        stepIndex = step,
                        modelUsed = resp.modelUsed,
                        reasoningEffort = actualStepEffort,
                        llmLatencyMs = llmStepElapsedMs,
                        finishReason = resp.finishReason,
                        promptTokens = resp.usage.promptTokens,
                        cachedPromptTokens = resp.usage.cachedPromptTokens,
                        completionTokens = resp.usage.completionTokens,
                        reasoningContent = resp.reasoningContent?.take(2_400),
                        assistantContent = resp.content.take(2_000),
                        toolCalls = listOf(ignoredTrace),
                        rawModelOutput = currentStepRawOutput,
                    ),
                )
                turnLoopState.explicitFinish = TurnDecision.IGNORED to ""
                break
            }
            // Reject mixed-batch [finish_turn(IGNORED), control_device] BEFORE dispatch regardless of tool order,
            // so IGNORED never overwrites explicitFinish with an empty summary while a side-effect tool executes!
            val rejectedIgnoredCallIds = if (ignoredFinishCall != null && (priorCommittedSideEffects || batchHasSideEffectCalls)) {
                setOf(ignoredFinishCall.id)
            } else {
                emptySet()
            }

            var hadSuccessfulCameraInspect = false
            if (readOnlyCalls.isNotEmpty()) {
                publishProgress(
                    LiveButlerProgress(
                        episodeId = episodeId,
                        phaseLabel = friendlyToolProgressLabel(readOnlyCalls.first().name),
                        stepIndex = step,
                        startedAtMs = turnRealStartMs,
                        activeToolName = readOnlyCalls.first().name,
                        completedSteps = stepTraces.toList(),
                        clientRequestId = clientRequestId,
                    ),
                )
                // Enforce per-turn camera inspection cap (max 2) and deduplicate identical camera+ROI calls
                // deterministically before parallel dispatch so repeated calls never double-run mmproj!
                val allowedCameraCallIds = HashSet<String>()
                val duplicateCameraCallIds = HashSet<String>()
                val pendingCameraKeys = HashSet<String>()
                for (rc in readOnlyCalls) {
                    if (rc.name == "inspect_camera") {
                        val rcArgs = parseArgs(rc.argumentsJson)
                        val rawCam = rcArgs["cameraId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                        val resolvedCam = resolveCameraIdForDedup(rawCam, world)
                        val roiKey = (rcArgs["roiRect"] as? JsonArray)
                            ?.mapNotNull { it.jsonPrimitive.doubleOrNull }
                            ?.takeIf { it.size >= 4 }
                            ?.take(4)
                            ?.joinToString(",") { "%.2f".format(it) }
                            ?: "full"
                        val camKey = "$resolvedCam:$roiKey"
                        if (camKey in turnLoopState.inspectedCameraKeys || !pendingCameraKeys.add(camKey)) {
                            duplicateCameraCallIds.add(rc.id)
                        } else if (cameraInspectionsUsed < 2) {
                            cameraInspectionsUsed += 1
                            allowedCameraCallIds.add(rc.id)
                        }
                    }
                }
                val parallelResults = coroutineScope {
                    readOnlyCalls.map { tc ->
                        async {
                            val tStart = System.currentTimeMillis()
                            val out = if (tc.id in duplicateCameraCallIds) {
                                ReadOnlyToolOutput("ALREADY_INSPECTED_IN_THIS_TURN: 该摄像头画面本轮已抓拍并给出识别结果，请直接依据上方画面结论回答住户，勿重复调用 inspect_camera。")
                            } else {
                                executeReadOnlyTool(
                                    tc = tc,
                                    cameraAllowed = tc.id in allowedCameraCallIds,
                                    egressPolicy = engine.worldSummary().egressPolicy,
                                    callerRole = callerRole,
                                    inputChannel = inputChannel,
                                    userQuestion = directUserRequest,
                                    nowMs = nowMs,
                                )
                            }
                            val tElapsed = (System.currentTimeMillis() - tStart).coerceAtLeast(1L)
                            Triple(tc.id, tc.name to out, tElapsed)
                        }
                    }.awaitAll()
                }
                for ((id, pair, elapsed) in parallelResults) {
                    val (toolName, toolOut) = pair
                    if (toolName == "recall_memory" && toolOut.text.startsWith(APP_PRIVATE_MEMORY_RECEIPT)) {
                        turnLoopState.privateMemoryContext = true
                    }
                    resultsByCallId[id] = toolName to toolOut.text
                    durationByCallId[id] = elapsed
                    stepFollowUpImages.addAll(toolOut.followUpImages)
                    if (toolOut.localOnlyImage) {
                        forceNoCloudKeyframesForTurn = true
                    }
                    if (toolName == "inspect_camera" && toolOut.hasVisualContent) {
                        hadSuccessfulCameraInspect = true
                        val origCall = readOnlyCalls.firstOrNull { it.id == id }
                        val origArgs = origCall?.let { parseArgs(it.argumentsJson) }
                        val resolvedCam = toolOut.evidenceCameraId
                            ?: resolveCameraIdForDedup(origArgs?.get("cameraId")?.jsonPrimitive?.contentOrNull?.trim().orEmpty(), world)
                        val roiKey = (origArgs?.get("roiRect") as? JsonArray)
                            ?.mapNotNull { it.jsonPrimitive.doubleOrNull }
                            ?.takeIf { it.size >= 4 }
                            ?.take(4)
                            ?.joinToString(",") { "%.2f".format(it) }
                            ?: "full"
                        turnLoopState.inspectedCameraKeys.add("$resolvedCam:$roiKey")
                    }
                    if (toolOut.evidenceCameraId != null && toolOut.evidenceFrameId != null) {
                        evidenceByCallId[id] = Triple(
                            toolOut.evidenceCameraId,
                            toolOut.evidenceFrameId,
                            toolOut.evidenceBytesSize ?: 0,
                        )
                    }
                    toolOut.evidenceRef?.let { ref ->
                        if (inspectedEvidenceRefs.none { it.cameraId == ref.cameraId && it.frameId == ref.frameId }) {
                            inspectedEvidenceRefs.add(ref)
                        }
                    }
                }
            }

            val batchHasCameraInspect = readOnlyCalls.any { it.name == "inspect_camera" }
            for (tc in serialCalls) {
                revokedVoiceEpisode()?.let { return it }
                if (turnLoopState.explicitFinish != null) {
                    resultsByCallId[tc.id] = tc.name to "SKIPPED_AFTER_FINISH_TURN: 本轮已通过 finish_turn 终结，后续串行工具未执行"
                    durationByCallId[tc.id] = 1L
                    continue
                }
                if (tc.id in rejectedIgnoredCallIds) {
                    resultsByCallId[tc.id] = tc.name to "IGNORED_REJECTED_SIDE_EFFECT_PRESENT: 同批或前序存在已提交动作，禁止以 IGNORED 静默收尾"
                    durationByCallId[tc.id] = 1L
                    continue
                }
                // Slice C read-before-write guardrail: whenever ANY inspect_camera call ran in this step
                // (regardless of live image, local caption, disabled, offline, or error outcome!), defer ALL
                // mutating tools (control_device, trigger_scene) and finish_turn until the next step sees the result!
                if (!isFinalizerStep &&
                    (batchHasCameraInspect || stepFollowUpImages.isNotEmpty() || hadSuccessfulCameraInspect) &&
                    tc.name in setOf("control_device", "trigger_scene", "finish_turn")
                ) {
                    val deferCode = if (tc.name == "finish_turn") "DEFERRED_FINISH_TURN" else "DEFERRED_UNTIL_CAMERA_RESULT"
                    resultsByCallId[tc.id] = tc.name to "$deferCode: 本步先执行 inspect_camera，请先核对摄像头返回结果后再决定下一步操作"
                    durationByCallId[tc.id] = 1L
                    continue
                }
                publishProgress(
                    LiveButlerProgress(
                        episodeId = episodeId,
                        phaseLabel = friendlyToolProgressLabel(tc.name),
                        stepIndex = step,
                        startedAtMs = turnRealStartMs,
                        activeToolName = tc.name,
                        completedSteps = stepTraces.toList(),
                        clientRequestId = clientRequestId,
                    ),
                )
                val serialToolStartMs = System.currentTimeMillis()
                val out = executeSerialToolCall(
                    tc = tc,
                    isFinalizerStep = isFinalizerStep,
                    priority = priority,
                    callerRole = callerRole,
                    inputChannel = inputChannel,
                    isAuthenticatedAdultChat = isAuthenticatedAdultChat,
                    allowSpokenOrAdultCooldownBypass = allowSpokenOrAdultCooldownBypass,
                    episodeId = episodeId,
                    primaryRoom = primaryRoom,
                    baseButlerSeq = baseButlerSeq,
                    turnStartSeq = turnStartSeq,
                    turnRealStartMs = turnRealStartMs,
                    turnHomeScopeId = turnHomeScopeId,
                    world = world,
                    packet = packet,
                    directUserRequest = persistedUserPromptForTurn,
                    resumedWatch = resumedWatch,
                    triggeredReminder = triggeredReminder,
                    triggeredSemanticWatch = triggeredSemanticWatch,
                    assistantProse = resp.content.trim(),
                    state = turnLoopState,
                    nowMs = nowMs,
                )
                resultsByCallId[tc.id] = tc.name to out
                durationByCallId[tc.id] = (System.currentTimeMillis() - serialToolStartMs).coerceAtLeast(1L)
                if (isPassiveObserver && tc.name == "update_situation_state" && out.startsWith("SITUATION_UPDATED(")) {
                    turnLoopState.explicitFinish = TurnDecision.NO_OP to "已记下当前房间情况。"
                    break
                }
            }

            // Lossless fast-path (ambient voice & scheduled speaker wake): once `ask_via_speaker` has ALREADY spoken
            // the resident's answer/reminder in this step (with no pending read-only query, watch, schedule, alert,
            // or failed/queued actuation), finish immediately with `lastSpokenPrompt` instead of wasting 6–10s on a
            // redundant Step 2 echo!
            if (turnLoopState.explicitFinish == null &&
                (inputChannel.isAmbientAudio || inputChannel == ButlerInputChannel.BACKGROUND_WAKE) &&
                (!directUserRequest.isNullOrBlank() || triggeredReminder != null || triggeredSemanticWatch != null) &&
                turnLoopState.routineSpokenInTurn &&
                !turnLoopState.lastSpokenPrompt.isNullOrBlank() &&
                readOnlyCalls.isEmpty() &&
                effectiveToolCalls.any { it.name == "ask_via_speaker" } &&
                effectiveToolCalls.none { it.name in setOf("set_watch", "manage_schedule", "manage_semantic_watch", "notify_owner") } &&
                effectiveToolCalls.all { tc ->
                    val res = resultsByCallId[tc.id]?.second.orEmpty()
                    isToolResultSucceeded(res) &&
                        !res.startsWith("QUEUED_FOR_ADULT_APPROVAL") &&
                        !res.startsWith("RESIDENT_REPLIED:")
                }
            ) {
                turnLoopState.explicitFinish = TurnDecision.ACTED to turnLoopState.lastSpokenPrompt!!.trim()
            }

            // Append all tool outputs in original tool_calls order for next step & record full HarnessStepTrace
            val stepToolTraces = ArrayList<ToolCallTrace>(effectiveToolCalls.size)
            for (tc in effectiveToolCalls) {
                val (name, resultText) = resultsByCallId[tc.id] ?: (tc.name to "SKIPPED")
                val dur = durationByCallId[tc.id] ?: 0L
                val ok = isToolResultSucceeded(resultText)
                val evInfo = evidenceByCallId[tc.id]
                stepToolTraces.add(
                    ToolCallTrace(
                        toolName = name,
                        argumentsJson = tc.argumentsJson.take(1_200),
                        resultText = resultText.take(1_200),
                        durationMs = dur,
                        succeeded = ok,
                        evidenceCameraId = evInfo?.first,
                        evidenceFrameId = evInfo?.second,
                        evidenceBytesSize = evInfo?.third?.takeIf { it > 0 },
                    ),
                )
                messages.add(
                    ChatMessage(
                        role = ChatRole.TOOL,
                        content = resultText,
                        toolCallId = tc.id,
                        toolName = name,
                    ),
                )
            }
            stepTraces.add(
                HarnessStepTrace(
                    stepIndex = step,
                    modelUsed = resp.modelUsed,
                    reasoningEffort = actualStepEffort,
                    llmLatencyMs = llmStepElapsedMs,
                    finishReason = resp.finishReason,
                    promptTokens = resp.usage.promptTokens,
                    cachedPromptTokens = resp.usage.cachedPromptTokens,
                    completionTokens = resp.usage.completionTokens,
                    reasoningContent = resp.reasoningContent?.take(2_400),
                    assistantContent = resp.content.take(2_000),
                    toolCalls = stepToolTraces,
                    rawModelOutput = currentStepRawOutput,
                ),
            )
            // Deliver live / ROI-cropped JPEG attachments directly to multimodal LLMs right after tool outputs
            if (stepFollowUpImages.isNotEmpty() && turnLoopState.explicitFinish == null) {
                messages.add(
                    ChatMessage(
                        role = ChatRole.USER,
                        content = stepFollowUpImages.joinToString("；") { it.first },
                        images = stepFollowUpImages.map { it.second },
                        isSyntheticTurn = true,
                    ),
                )
            }

            // If 2 consecutive steps produced ONLY intra-turn duplicate/deduplicated tool calls (zero new progress),
            // stop offering tools on the next step so small local models cannot loop until maxAgentSteps!
            // Waiting for 2 consecutive duplicate steps preserves multi-action turns (e.g. TV on + set volume)
            // where the model accidentally repeats step 1 before invoking the 2nd action!
            val stepOnlyRepeatedDuplicates = effectiveToolCalls.isNotEmpty() && effectiveToolCalls.all { tc ->
                val r = resultsByCallId[tc.id]?.second.orEmpty()
                r.startsWith("ALREADY_EXECUTED_IN_THIS_TURN") ||
                    r.startsWith("ALREADY_QUEUED_FOR_APPROVAL_IN_THIS_TURN") ||
                    r.startsWith("ALREADY_UPDATED_IN_THIS_TURN") ||
                    r.startsWith("ALREADY_INSPECTED_IN_THIS_TURN") ||
                    r.startsWith("DEDUPLICATED_")
            }
            if (!isPassiveObserver && stepOnlyRepeatedDuplicates && turnLoopState.explicitFinish == null) {
                turnLoopState.consecutiveDuplicateSteps += 1
                if (turnLoopState.consecutiveDuplicateSteps >= 2) {
                    turnLoopState.forceTextFinalization = true
                }
            } else {
                turnLoopState.consecutiveDuplicateSteps = 0
            }

            if (turnLoopState.explicitFinish != null) break
        }
        } catch (t: Throwable) {
            if (t !is CancellationException && (stepTraces.isNotEmpty() || !directUserRequest.isNullOrBlank())) {
                revokedVoiceEpisode()?.let { return it }
                val errMsg = t.message?.take(400) ?: t::class.simpleName ?: "推理调用异常"
                stepTraces.add(
                    HarnessStepTrace(
                        stepIndex = stepsUsed.coerceAtLeast(stepTraces.size + 1),
                        modelUsed = lastModelUsed,
                        reasoningEffort = currentStepEffort,
                        llmLatencyMs = (System.currentTimeMillis() - currentStepStartMs).coerceAtLeast(1L),
                        finishReason = "error",
                        assistantContent = "ERROR: $errMsg",
                        rawModelOutput = currentStepRawOutput.takeIf { stepTraces.lastOrNull()?.stepIndex != stepsUsed },
                    ),
                )
                val failedRecord = EpisodeRecord(
                    episodeId = episodeId,
                    roomId = primaryRoom,
                    state = EpisodeState.CLOSED,
                    decision = inferDefaultDecision(
                        pendingWatch = turnLoopState.pendingWatch,
                        awaitingApproval = turnLoopState.awaitingApprovalQueued,
                        escalated = turnLoopState.escalatedEmergency,
                        acted = actionsTaken.isNotEmpty(),
                    ),
                    goal = resumedWatch?.goal,
                    auditSummary = "推理中断 ($errMsg)",
                    actionsTaken = actionsTaken.toList(),
                    modelUsed = lastModelUsed,
                    systemPrefixHash = assembled.systemPrefixHash,
                    usage = TokenUsage(
                        promptTokens = totalPromptTokens,
                        cachedPromptTokens = totalCachedTokens,
                        completionTokens = totalCompletionTokens,
                        totalTokens = totalPromptTokens + totalCompletionTokens,
                    ),
                    stepsUsed = stepsUsed,
                    createdAtMs = resumedWatch?.createdAtMs ?: nowMs,
                    updatedAtMs = nowMs,
                    userPrompt = directUserRequest?.trim()?.takeIf { it.isNotEmpty() } ?: resumedWatch?.userPrompt,
                    audioRefId = turnAudio?.refId ?: resumedWatch?.audioRefId,
                    audioDurationMs = turnAudio?.durationMs ?: resumedWatch?.audioDurationMs ?: 0L,
                    audioTranscriptHint = turnAudio?.transcriptHint ?: resumedWatch?.audioTranscriptHint,
                    latencyMs = (System.currentTimeMillis() - turnRealStartMs).coerceAtLeast(1L),
                    reasoningEffortUsed = resolvedEpisodeEffort(),
                    turnContextPreview = assembled.currentTurnUserDelta.take(4_000),
                    contextBreakdown = buildTurnContextBreakdown(inspectedEvidenceRefs, terminalDecision = "ERROR"),
                    stepTraces = stepTraces.toList(),
                )
                runCatching { engine.store.saveEpisode(failedRecord) }
            }
            throw t
        } finally {
            publishProgress(null)
        }

        revokedVoiceEpisode()?.let { return it }
        val (rawFinalDecision, rawFinalSummary) = turnLoopState.explicitFinish ?: (
            inferDefaultDecision(
                pendingWatch = turnLoopState.pendingWatch,
                awaitingApproval = turnLoopState.awaitingApprovalQueued,
                escalated = turnLoopState.escalatedEmergency,
                acted = actionsTaken.isNotEmpty(),
            ) to "已达有界步数上限，自动安全结案"
            )
        val hasAnySideEffectForFinal = turnLoopState.routineSpokenInTurn ||
            turnLoopState.executedControlKeys.isNotEmpty() ||
            turnLoopState.awaitingApprovalQueued ||
            turnLoopState.escalatedEmergency ||
            turnLoopState.pendingWatch != null ||
            actionsTaken.any { act ->
                !act.startsWith("RBAC_DENIED:") &&
                    !act.startsWith("BLOCKED:") &&
                    !act.startsWith("SPEECH_BLOCKED")
            }
        val finalDecision = if (rawFinalDecision == TurnDecision.IGNORED && hasAnySideEffectForFinal) {
            inferDefaultDecision(
                pendingWatch = turnLoopState.pendingWatch,
                awaitingApproval = turnLoopState.awaitingApprovalQueued,
                escalated = turnLoopState.escalatedEmergency,
                acted = true,
            )
        } else {
            rawFinalDecision
        }
        val finalSummary = when {
            finalDecision == TurnDecision.IGNORED -> ""
            turnLoopState.ambientLockDenied -> AMBIENT_LOCK_GUIDANCE
            else -> rawFinalSummary
        }

        // Autonomous speech outcome for AMBIENT_AUDIO:
        // - NEVER speak on IGNORED, synthetic silence fallback, NO_OP background observation, or situation-only silent turns!
        // - If Butler executed a visible device/scene action in the SAME room WITHOUT calling ask_via_speaker -> stay SILENT!
        // - Only speak a quiet fallback reply if NOT yet spoken AND user actually expects a spoken answer (query / cross-room / blocked).
        maybeDeliverVoiceQueryFallback(
            inputChannel = inputChannel,
            sourceRoomId = sourceRoomId,
            primaryRoom = primaryRoom,
            finalDecision = finalDecision,
            finalSummary = finalSummary,
            directUserRequest = persistedUserPromptForTurn,
            world = world,
            state = turnLoopState,
            nowMs = nowMs,
        )

        val finalState = when {
            turnLoopState.pendingWatch != null || finalDecision == TurnDecision.WATCHING -> EpisodeState.WATCHING
            turnLoopState.awaitingApprovalQueued || finalDecision == TurnDecision.AWAITING_APPROVAL -> EpisodeState.AWAITING_APPROVAL
            else -> EpisodeState.CLOSED
        }

        val retainedEvidenceRefs = ArrayList<MediaRef>(resumedWatch?.evidenceFrameRefs.orEmpty())
        for (ref in inspectedEvidenceRefs) {
            if (retainedEvidenceRefs.none { it.cameraId == ref.cameraId && it.frameId == ref.frameId }) {
                retainedEvidenceRefs.add(ref)
            }
        }
        val isHighValueTurn = (finalDecision != TurnDecision.NO_OP && finalDecision != TurnDecision.IGNORED) || priority == TurnPriority.SAFETY
        // Codex #32: Only retain/report pre-turn packet frames that were ACTUALLY consumed by the LLM or VLM describer!
        if (isHighValueTurn && preTurnFramesConsumed && preTurnEvidenceSnapshots.isNotEmpty()) {
            val cache = keyframeDiskCache
            for (snap in preTurnEvidenceSnapshots) {
                val bytes = snap.bytes ?: runCatching { frameBytesLookup(snap.ref) }.getOrNull()?.takeIf { it.isNotEmpty() }
                if (bytes == null) continue
                val kept: Boolean = if (cache != null) {
                    runCatching {
                        cache.retainKeyframe(
                            mediaRef = snap.ref,
                            jpegBytes = bytes,
                            expectedGeneration = snap.cameraGeneration,
                        ) != null
                    }.getOrDefault(false)
                } else {
                    true
                }
                if (kept && retainedEvidenceRefs.none { it.cameraId == snap.ref.cameraId && it.frameId == snap.ref.frameId }) {
                    retainedEvidenceRefs.add(snap.ref)
                }
            }
        }

        val actuallySentMediaRefs = ArrayList<MediaRef>().apply {
            if (proactiveFramesAttachedToLlm || visionCaptions.isNotEmpty()) {
                addAll(preTurnEvidenceSnapshots.map { it.ref })
            }
            for (ref in inspectedEvidenceRefs) {
                if (none { it.cameraId == ref.cameraId && it.frameId == ref.frameId }) {
                    add(ref)
                }
            }
        }
        val record = EpisodeRecord(
            episodeId = episodeId,
            roomId = primaryRoom,
            state = finalState,
            decision = if (finalState == EpisodeState.WATCHING) TurnDecision.WATCHING else finalDecision,
            goal = turnLoopState.pendingWatch?.goal ?: resumedWatch?.goal ?: if (finalState == EpisodeState.WATCHING) finalSummary.take(120) else null,
            auditSummary = finalSummary,
            watchFilter = turnLoopState.pendingWatch?.filter ?: if (finalState == EpisodeState.WATCHING) WatchTriggerFilter(roomId = primaryRoom) else null,
            checkAfterMs = turnLoopState.pendingWatch?.checkAfterSecs?.let { nowMs + it * 1_000L }
                ?: if (finalState == EpisodeState.WATCHING) nowMs + 300_000L else null,
            expiresAtMs = turnLoopState.pendingWatch?.expiresInSecs?.let { nowMs + it * 1_000L }
                ?: if (finalState == EpisodeState.WATCHING) nowMs + 3_600_000L else null,
            actionsTaken = actionsTaken.toList(),
            modelUsed = lastModelUsed,
            systemPrefixHash = assembled.systemPrefixHash,
            usage = TokenUsage(
                promptTokens = totalPromptTokens,
                cachedPromptTokens = totalCachedTokens,
                completionTokens = totalCompletionTokens,
                totalTokens = totalPromptTokens + totalCompletionTokens,
            ),
            stepsUsed = stepsUsed,
            createdAtMs = resumedWatch?.createdAtMs ?: nowMs,
            updatedAtMs = nowMs,
            userPrompt = if (finalDecision == TurnDecision.IGNORED) null else persistedUserPromptForTurn ?: resumedWatch?.userPrompt,
            audioRefId = if (finalDecision == TurnDecision.IGNORED) null else turnAudio?.refId ?: resumedWatch?.audioRefId,
            audioDurationMs = if (finalDecision == TurnDecision.IGNORED) 0L else turnAudio?.durationMs ?: resumedWatch?.audioDurationMs ?: 0L,
            audioTranscriptHint = if (finalDecision == TurnDecision.IGNORED) null else turnAudio?.transcriptHint ?: resumedWatch?.audioTranscriptHint,
            latencyMs = (System.currentTimeMillis() - turnRealStartMs).coerceAtLeast(1L),
            evidenceFrameRefs = retainedEvidenceRefs.takeLast(4),
            reasoningEffortUsed = resolvedEpisodeEffort(),
            turnContextPreview = assembled.currentTurnUserDelta.take(4_000),
            contextBreakdown = buildTurnContextBreakdown(
                actuallySentMediaRefs,
                terminalDecision = if (finalState == EpisodeState.WATCHING) TurnDecision.WATCHING.name else finalDecision.name,
            ),
            stepTraces = stepTraces.toList(),
            decisionTrace = effectiveDecisionTrace,
        )

        revokedVoiceEpisode()?.let { return it }
        if (finalState == EpisodeState.WATCHING) {
            watchRegistry.registerWatch(record)
        } else {
            engine.store.saveEpisode(record)
        }

        persistSessionTurnAndHandleIgnored(
            episodeId = episodeId,
            finalDecision = finalDecision,
            record = record,
            assembled = assembled,
            stepTraces = stepTraces,
            inputChannel = inputChannel,
            sourceRoomId = sourceRoomId,
            turnAudio = turnAudio,
            audioAttachment = audioAttachment,
            capturedLocalOnlyAudio = capturedLocalOnlyAudio,
            sessionAudioGeneration = sessionAudioGeneration,
            privateMemoryContext = turnLoopState.privateMemoryContext,
            nowMs = nowMs,
        )
        return record
    }

    private data class SanitizedStepPayload(
        val messages: List<ChatMessage>,
        val roles: List<String>,
        val manifest: List<String>,
    )

    private fun sanitizeStepMessagesAndManifest(
        messages: List<ChatMessage>,
        sendAudio: Boolean,
        stepNow: Long,
        preWakeAudioSet: IdentityHashMap<ChatAudioAttachment, Boolean>,
        historicalAudioTurns: IdentityHashMap<ChatAudioAttachment, SessionTurnEntry>,
        turnAudio: RetainedTurnAudio?,
    ): SanitizedStepPayload {
        val sanitizedMessages = messages.map { m ->
            val allAudios = m.allAudios()
            if (allAudios.isEmpty()) return@map m
            val kept = ArrayList<ChatAudioAttachment>(allAudios.size)
            var droppedHistorical: SessionTurnEntry? = null
            var droppedCurrent = false
            for (aud in allAudios) {
                val isPreWake = preWakeAudioSet.containsKey(aud)
                val historical = historicalAudioTurns[aud]
                val ref = historical?.audioRefId ?: if (isPreWake) null else turnAudio?.refId
                val available = sendAudio && (isPreWake || ref == null || volatileAudioCache.hasAudio(ref, stepNow))
                if (available) {
                    kept.add(aud)
                } else if (historical != null) {
                    droppedHistorical = historical
                } else if (!isPreWake) {
                    droppedCurrent = true
                }
            }
            if (kept.size == allAudios.size) {
                m
            } else {
                val fallbackHint = when {
                    droppedHistorical != null -> droppedHistorical.audioTranscriptHint ?: "【现场语音当前不可用】"
                    droppedCurrent -> turnAudio?.transcriptHint ?: "【现场语音当前不可用】"
                    else -> null
                }
                m.copy(
                    audio = kept.lastOrNull(),
                    orderedAudios = if (kept.size > 1) kept else emptyList(),
                    content = if (fallbackHint != null) m.content + "\n" + fallbackHint else m.content,
                )
            }
        }
        val roles = sanitizedMessages.map { msg ->
            buildString {
                append(msg.role.name)
                if (msg.isFewShot) append(":fewshot")
                if (msg.isStaticContext) append(":static")
                if (msg.toolCalls.isNotEmpty()) append(":calls(${msg.toolCalls.joinToString(",") { it.name }})")
                if (msg.images.isNotEmpty()) append(":img(${msg.images.size})")
                val audCount = msg.allAudios().size
                if (audCount == 1) append(":aud")
                else if (audCount > 1) append(":aud($audCount)")
            }
        }
        val manifest = buildList {
            for (m in sanitizedMessages) {
                for (img in m.images) {
                    add("image:${img.cameraId}/${img.frameId}")
                }
                for (aud in m.allAudios()) {
                    add("audio:${aud.format}(${aud.durationMs}ms)")
                }
            }
        }
        return SanitizedStepPayload(sanitizedMessages, roles, manifest)
    }

    private suspend fun persistSessionTurnAndHandleIgnored(
        episodeId: String,
        finalDecision: TurnDecision,
        record: EpisodeRecord,
        assembled: AssembledPrompt,
        stepTraces: List<HarnessStepTrace>,
        inputChannel: ButlerInputChannel,
        sourceRoomId: String?,
        turnAudio: RetainedTurnAudio?,
        audioAttachment: ChatAudioAttachment?,
        capturedLocalOnlyAudio: Boolean,
        sessionAudioGeneration: Long,
        privateMemoryContext: Boolean,
        nowMs: Long,
    ) {
        if (finalDecision == TurnDecision.IGNORED && inputChannel.isAmbientAudio &&
            !engine.isPerceptionPaused() && volatileAudioCache.currentGeneration() == sessionAudioGeneration
        ) {
            // Even when System-2 cleanly rejects a borderline ambient false wake as IGNORED, retain its PCM
            // inside the RAM rolling ring buffer so genuine background family/work speech is never dropped!
            val ignoredPcm = turnAudio?.refId?.let { volatileAudioCache.readAudioPcm(it, nowMs) }
                ?: audioAttachment?.let { SupervisorIsolatedInferenceClient.decodeAudioAttachmentToPcm16k(it) }
            if (ignoredPcm != null && ignoredPcm.size >= 2) {
                ambientAudioRing.appendSegment(
                    roomId = sourceRoomId ?: "living_room",
                    pcm16LeBytes = ignoredPcm,
                    capturedAtMs = nowMs,
                    capturedLocalOnly = capturedLocalOnlyAudio || (audioAttachment?.localOnly != false),
                    expectedGeneration = sessionAudioGeneration,
                )
            }
            return
        }
        if (finalDecision == TurnDecision.IGNORED) return
        val turnToolExchanges = ArrayList<SessionToolExchange>()
        var exSeq = 0
        for (st in stepTraces) {
            for (tc in st.toolCalls) {
                if (tc.toolName == "finish_turn") continue
                if (tc.resultText.startsWith("ALREADY_") || tc.resultText.startsWith("DEDUPLICATED_") || tc.resultText == "SKIPPED") continue
                exSeq += 1
                val validArgs = compactValidJsonArguments(tc.argumentsJson)
                turnToolExchanges.add(
                    SessionToolExchange(
                        callId = "hist_${episodeId.takeLast(8)}_$exSeq",
                        toolName = tc.toolName,
                        argumentsJson = validArgs,
                        resultSummary = tc.resultText.trim().take(220),
                        stepIndex = st.stepIndex,
                    ),
                )
            }
        }
        val assistantSlimText = buildString {
            append(record.auditSummary)
            if (record.state == EpisodeState.WATCHING && record.goal != null) {
                append("（已挂起追踪：${record.goal}）")
            }
        }
        val toolEstTokens = turnToolExchanges.sumOf {
            PromptAssembler.estimateTokens(it.argumentsJson) + PromptAssembler.estimateTokens(it.resultSummary) + 12
        }
        val estTurnTokens = PromptAssembler.estimateTokens(assembled.persistedTurnUserDelta) +
            PromptAssembler.estimateTokens(assistantSlimText) +
            toolEstTokens
        val turnAudioLocalOnly = capturedLocalOnlyAudio ||
            (audioAttachment?.localOnly == true) ||
            (turnAudio?.capturedLocalOnly ?: true)
        engine.store.appendSessionTurn(
            episodeId = episodeId,
            createdAtMs = nowMs,
            estimatedTokens = estTurnTokens,
            userDeltaText = assembled.persistedTurnUserDelta,
            usedPrivateContext = privateMemoryContext,
            assistantSummaryText = assistantSlimText,
            toolExchanges = turnToolExchanges,
            audioRefId = turnAudio?.refId,
            audioDurationMs = turnAudio?.durationMs ?: 0L,
            audioTranscriptHint = turnAudio?.transcriptHint,
            inputChannel = inputChannel.name,
            sourceRoomId = sourceRoomId,
            capturedLocalOnlyAudio = turnAudioLocalOnly,
        )
        val updatedWorld = engine.worldSummary()
        val updatedOv = engine.overview(nowMs)
        compactIfOverBudget(updatedWorld, updatedOv.activeCooldowns, nowMs)
    }

    private suspend fun executeReadOnlyTool(
        tc: ChatToolCall,
        cameraAllowed: Boolean,
        egressPolicy: com.miloco.core.domain.EgressPolicy,
        callerRole: MemberRole = MemberRole.ADMIN,
        inputChannel: ButlerInputChannel = ButlerInputChannel.BACKGROUND_WAKE,
        userQuestion: String? = null,
        nowMs: Long,
    ): ReadOnlyToolOutput {
        val args = parseArgs(tc.argumentsJson)
        return when (tc.name) {
            "inspect_camera" -> {
                if (!callerRole.canApproveIrreversible) {
                    ReadOnlyToolOutput("RBAC_DENIED: 当前角色($callerRole)无权调阅摄像头实时画面")
                } else if (!cameraAllowed) {
                    ReadOnlyToolOutput("CAMERA_INSPECT_LIMIT_REACHED: 单轮最多允许 2 次 inspect_camera 补采")
                } else {
                    val rawCamId = args["cameraId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val allCams = engine.worldSummary().topology.cameras
                    val camCfg = allCams.firstOrNull { it.id == rawCamId }
                        ?: allCams.firstOrNull { it.id == "cam_miot_$rawCamId" || rawCamId in it.linkedDeviceIds }
                        ?: allCams.firstOrNull { rawCamId.isNotEmpty() && it.name.equals(rawCamId, ignoreCase = true) }
                        ?: allCams.firstOrNull {
                            rawCamId.isNotEmpty() && (
                                it.primaryRoom.equals(rawCamId, ignoreCase = true) ||
                                    engine.worldSummary().topology.roomName(it.primaryRoom).equals(rawCamId, ignoreCase = true)
                                )
                        }
                    val camId = camCfg?.id ?: rawCamId
                    val roiRect = (args["roiRect"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.doubleOrNull?.toFloat() }
                        ?.takeIf { it.size >= 4 }
                    if (camCfg == null) {
                        val knownIds = allCams.filter { it.enabled }.joinToString("、") { "${it.name}[${it.id}]" }
                        ReadOnlyToolOutput("CAMERA_UNAVAILABLE: 相机 '$rawCamId' 不存在（当前已接入机位：${knownIds.ifEmpty { "无" }}）")
                    } else if (!camCfg.enabled) {
                        ReadOnlyToolOutput("CAMERA_DISABLED($camId): 相机「${camCfg.name}」未启用实时画面（无权抓取）")
                    } else if (engine.isCameraShutterClosed(camId)) {
                        ReadOnlyToolOutput("CAMERA_SHUTTER_SLEEP($camId): 相机「${camCfg.name}」当前处于物理遮蔽/镜头休眠关闭状态")
                    } else {
                        // A cache clear during capture invalidates the in-flight frame.
                        val cameraGenerationBefore = keyframeDiskCache?.currentCameraGeneration(camId)
                        val snap = runCatching {
                            if (roiRect != null) {
                                cameraSource?.captureRoiSnapshot(camId, roiRect)
                            } else {
                                cameraSource?.captureSnapshot(camId)
                            }
                        }.getOrNull()?.takeIf { it.isNotEmpty() }
                        val roiTag = if (roiRect != null) ", roiZoom=${roiRect.take(4)}" else ""
                        if (snap != null) {
                            val uniqueSuffix = UUID.randomUUID().toString().replace("-", "").take(6)
                            val inspectRef = MediaRef(
                                cameraId = camId,
                                frameId = "inspect_${camId}_${nowMs}_$uniqueSuffix",
                                capturedAtMs = nowMs,
                                salienceScore = 1f,
                                captionHint = if (roiRect != null) "ROI zoom ${roiRect.take(4)}" else "live snapshot",
                            )
                            val cameraGenerationValid = cameraGenerationBefore == null ||
                                keyframeDiskCache?.currentCameraGeneration(camId) == cameraGenerationBefore
                            if (!cameraGenerationValid) {
                                return ReadOnlyToolOutput("CAMERA_NO_LIVE_FRAME($camId$roiTag): 相机缓存已更新，请重新抓拍")
                            }
                            keyframeDiskCache?.let { cache ->
                                runCatching {
                                    cache.retainKeyframe(
                                        mediaRef = inspectRef,
                                        jpegBytes = snap,
                                        expectedGeneration = cameraGenerationBefore,
                                    )
                                }
                            }
                            val describer = visionDescriber
                            val canLocalVision = (fastQaRouter != null && fastQaRouter.hardwareProfile()?.mtmdVisionReady == true) ||
                                localVisionDescriber != null
                            val canAttachDirect = llmBackend.supportsVision &&
                                (llmBackend.isLocalOnDevice || egressPolicy.canSendKeyframes)
                            when {
                                canAttachDirect -> {
                                    val attachment = ChatImageAttachment(
                                        cameraId = camId,
                                        frameId = inspectRef.frameId,
                                        mimeType = "image/jpeg",
                                        base64Data = Base64.getEncoder().encodeToString(snap),
                                    )
                                    val label = "以下为 inspect_camera($camId$roiTag) 抓拍的最新画面，请直接据图判断细节："
                                    ReadOnlyToolOutput(
                                        text = "CAMERA_SNAPSHOT($camId$roiTag): 已抓拍最新画面并附带至视觉上下文供直接检视",
                                        followUpImages = listOf(label to attachment),
                                        evidenceCameraId = camId,
                                        evidenceFrameId = inspectRef.frameId,
                                        evidenceBytesSize = snap.size,
                                        evidenceRef = inspectRef,
                                        hasVisualContent = true,
                                        localOnlyImage = !egressPolicy.canSendKeyframes,
                                    )
                                }
                                describer != null && egressPolicy.canSendKeyframes -> {
                                    val captions = runCatching {
                                        describer.describeKeyframes(listOf(inspectRef), { snap }, egressPolicy)
                                    }.getOrDefault(emptyList())
                                    if (captions.isNotEmpty()) {
                                        ReadOnlyToolOutput(
                                            text = "CAMERA_SNAPSHOT($camId$roiTag): ${captions.joinToString("; ")}",
                                            evidenceCameraId = camId,
                                            evidenceFrameId = inspectRef.frameId,
                                            evidenceBytesSize = snap.size,
                                            evidenceRef = inspectRef,
                                            hasVisualContent = true,
                                        )
                                    } else {
                                        ReadOnlyToolOutput(
                                            text = "CAMERA_SNAPSHOT($camId$roiTag): 已抓拍最新画面，但视觉描述器未返回画面内容，请勿猜测细节",
                                            evidenceCameraId = camId,
                                            evidenceFrameId = inspectRef.frameId,
                                            evidenceBytesSize = snap.size,
                                            evidenceRef = inspectRef,
                                        )
                                    }
                                }
                                canLocalVision -> {
                                    // Serialize native local mmproj prefill+continue under fastQaMutex so parallel
                                    // inspect_camera calls or background FastQA never clobber each other's KV epoch!
                                    val localCaption = runCatching {
                                        withFastQaLock {
                                            when {
                                                fastQaRouter != null && fastQaRouter.hardwareProfile()?.mtmdVisionReady == true ->
                                                    fastQaRouter.describeLocalImage(
                                                        jpegBytes = snap,
                                                        cameraLabel = camCfg.name,
                                                        userQuestion = userQuestion,
                                                    )
                                                localVisionDescriber != null ->
                                                    localVisionDescriber.invoke(snap, camCfg.name, userQuestion)
                                                else -> null
                                            }
                                        }
                                    }.getOrNull()
                                    if (!localCaption.isNullOrBlank()) {
                                        ReadOnlyToolOutput(
                                            text = "CAMERA_SNAPSHOT_LOCAL($camId$roiTag): 本地视觉识别结果：$localCaption",
                                            evidenceCameraId = camId,
                                            evidenceFrameId = inspectRef.frameId,
                                            evidenceBytesSize = snap.size,
                                            evidenceRef = inspectRef,
                                            hasVisualContent = true,
                                        )
                                    } else {
                                        ReadOnlyToolOutput(
                                            text = "CAMERA_SNAPSHOT_LOCAL($camId$roiTag): 已本地抓拍最新画面，但端侧视觉解析未返回有效描述，请勿猜测画面细节",
                                            evidenceCameraId = camId,
                                            evidenceFrameId = inspectRef.frameId,
                                            evidenceBytesSize = snap.size,
                                            evidenceRef = inspectRef,
                                        )
                                    }
                                }
                                else -> {
                                    ReadOnlyToolOutput(
                                        text = "CAMERA_SNAPSHOT_EGRESS_BLOCKED($camId$roiTag): 已本地抓拍关键帧，但当前既未就绪端侧视觉模块又禁止云端画面外发 (allowKeyframeEgress=false)。请如实告知住户未查看画面，如需开启可在「我的 → 摄像头与隐私」中设置，切勿猜测画面内容",
                                    )
                                }
                            }
                        } else {
                            val recentVision = if (roiRect == null) {
                                engine.recentEvents(20).firstOrNull {
                                    it.modality == Modality.VISION &&
                                        it.source == camId &&
                                        (nowMs - it.eventTimeMs) in 0L..300_000L
                                }
                            } else {
                                null
                            }
                            if (recentVision == null) {
                                val miotP2pHint = if (camId.startsWith("cam_miot_") || camCfg.linkedDeviceIds.isNotEmpty()) {
                                    "（可在「我的 → 摄像头与隐私」检查该摄像头局域网连接与权限开关）"
                                } else {
                                    "（可在「我的 → 摄像头与隐私」检查该摄像头连接）"
                                }
                                ReadOnlyToolOutput(
                                    "CAMERA_NO_LIVE_FRAME($camId$roiTag): 这次未能取得「${camCfg.name}」的实时画面${if (roiRect != null) "，无法局部放大" else ""}$miotP2pHint，请如实向住户说明这次没有取得画面，切勿猜测原因或编造画面",
                                )
                            } else {
                                val ageSecs = ((nowMs - recentVision.eventTimeMs).coerceAtLeast(0L) / 1_000L)
                                ReadOnlyToolOutput(
                                    "CAMERA_RECENT_EVENT($camId, ageSecs=$ageSecs): 实时抓拍暂未返回，以下为 ${ageSecs} 秒前的历史视觉事件：${recentVision.summary}",
                                )
                            }
                        }
                    }
                }
            }

            "query_world_state" -> ReadOnlyToolOutput(run {
                val roomId = args["roomId"]?.jsonPrimitive?.contentOrNull
                val recentMins = (args["recentMinutes"]?.jsonPrimitive?.intOrNull ?: 5).coerceIn(1, 60)
                val ws = engine.worldSummary()
                val canonicalRoom = resolveCanonicalRoomId(roomId, ws)
                val targetRooms = if (canonicalRoom.isNullOrBlank()) ws.rooms else ws.rooms.filter { it.roomId == canonicalRoom }
                val cutoff = nowMs - recentMins * 60_000L
                val allowAdultEvents = callerRole.canApproveIrreversible && !inputChannel.isAmbientAudio
                val evs = engine.recentEvents(40).filter { ev ->
                    ev.eventTimeMs >= cutoff &&
                        (canonicalRoom.isNullOrBlank() || ev.roomId == canonicalRoom) &&
                        (allowAdultEvents || (ev.modality != Modality.AUDIO && ev.modality != Modality.HUMAN_OVERRIDE))
                }
                buildString {
                    for (r in targetRooms) {
                        appendLine("房间 ${r.roomId}(${r.roomName}) 在场=${r.occupancy?.status ?: "VACANT"}:")
                        for (d in r.devices) {
                            appendLine("  - ${d.id}(${d.name}): ${d.properties}")
                        }
                    }
                    appendLine("近 ${recentMins}m 事件 (${evs.size} 条):")
                    evs.take(10).forEach { appendLine("  * [${it.modality}] ${it.summary}") }
                }.trim()
            })

            "recall_memory" -> ReadOnlyToolOutput(run {
                val q = args["ftsQuery"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                val room = args["roomId"]?.jsonPrimitive?.contentOrNull
                if (q.isEmpty()) {
                    "EMPTY_QUERY"
                } else {
                    val allowAdultPrivate = callerRole.canApproveIrreversible && inputChannel.isAppChat
                    // Unconsolidated session archives feed Dreaming. Replaying one through this tool would
                    // let a new chat recover details from before its /clear boundary.
                    val hits = runCatching {
                        engine.store.searchMemoriesFts(
                            q, limit = 8, nowMs = nowMs, roomId = room, includeAdultOnly = allowAdultPrivate,
                            includeWorking = allowAdultPrivate, includeEpisodeArchives = false, includeConsumedWorking = false,
                        )
                    }.getOrDefault(emptyList())
                    val ambientHits = if (callerRole.canApproveIrreversible) {
                        runCatching {
                            engine.store.searchAmbientLogsFts(
                                query = q,
                                limit = 6,
                                roomId = room,
                                includeAdultOnly = allowAdultPrivate,
                            )
                        }.getOrDefault(emptyList())
                    } else {
                        emptyList()
                    }
                    if (hits.isEmpty() && ambientHits.isEmpty()) {
                        "NO_MEMORY_MATCH"
                    } else {
                        val privateRecall = hits.any { it.adultOnly || it.tier == com.miloco.core.domain.MemoryTier.WORKING.name } ||
                            ambientHits.any { it.adultOnly }
                        val lines = buildList {
                            hits.forEach { add("- [${it.tier} ${it.memoryId}] ${it.content}") }
                            val topology = if (ambientHits.any { it.roomName.isBlank() }) engine.worldSummary().topology else null
                            ambientHits.forEach { log ->
                                val rLabel = log.roomName.ifBlank { topology?.roomName(log.roomId) ?: log.roomId }
                                add("- [AMBIENT_LOG ${log.dayKey} $rLabel] ${log.summaryText}")
                            }
                        }
                        val prefix = if (privateRecall) "$APP_PRIVATE_MEMORY_RECEIPT\n" else ""
                        prefix + lines.joinToString("\n")
                    }
                }
            })

            "get_weather" -> ReadOnlyToolOutput(run {
                val cityArg = args["city"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val forceRefresh = args["forceRefresh"]?.jsonPrimitive?.contentOrNull?.equals("true", ignoreCase = true) == true
                queryWeatherPublicReadOnly(city = cityArg.ifEmpty { null }, forceRefresh = forceRefresh, nowMs = nowMs)
            })

            "search_public_info" -> ReadOnlyToolOutput(run {
                val q = args["query"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val cat = args["category"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifEmpty { "auto" }
                publicInfoService.lookup(
                    query = q,
                    category = cat,
                    egressPolicy = egressPolicy,
                    nowMs = nowMs,
                    zoneId = householdZoneId(),
                )
            })

            else -> ReadOnlyToolOutput("UNSUPPORTED_READ_TOOL")
        }
    }

    private fun isToolResultSucceeded(resultText: String): Boolean {
        val failPrefixes = listOf(
            "ERROR:",
            "BLOCKED:",
            "BLOCKED_QUIET_HOURS",
            "PASSIVE_OBSERVER_TOOL_DENIED:",
            "RBAC_DENIED:",
            "INVALID_ARGUMENTS:",
            "UNKNOWN_TOOL:",
            "UNSUPPORTED_READ_TOOL",
            "FINALIZER_STEP_RESTRICTED",
            "SPEAKER_UNAVAILABLE:",
            "CAMERA_UNAVAILABLE:",
            "CAMERA_DISABLED(",
            "CAMERA_SHUTTER_SLEEP(",
            "CAMERA_NO_LIVE_FRAME(",
            "CAMERA_INSPECT_LIMIT_REACHED:",
            "CAMERA_SNAPSHOT_EGRESS_BLOCKED(",
            "WEATHER_UNAVAILABLE:",
            "WEATHER_LOCATION_NOT_FOUND:",
            "PUBLIC_INFO_OFFLINE:",
            "PUBLIC_INFO_NOT_FOUND:",
            "PUBLIC_INFO_EMPTY:",
            "NOTIFY_FAILED:",
            "AMBIGUOUS_DEVICE:",
            "REJECTED_UNBACKED_CLAIM",
            "IGNORED_REJECTED_",
            "DEFERRED_UNTIL_CAMERA_RESULT",
            "DEFERRED_FINISH_TURN",
            "SKIPPED_AFTER_FINISH_TURN",
            "SKIPPED",
        )
        return failPrefixes.none { resultText.startsWith(it) }
    }

    private fun friendlyToolProgressLabel(toolName: String): String = when (toolName) {
        "control_device" -> "正在向智能设备下发控制指令…"
        "trigger_scene" -> "正在执行全屋手动场景…"
        "query_world_state" -> "正在核对房间与设备实时状态…"
        "inspect_camera" -> "正在查看摄像头实时画面…"
        "get_weather" -> "正在查询当地实时与未来天气预报…"
        "search_public_info" -> "正在查询公开百科/历法/汇率信息…"
        "recall_memory" -> "正在检索家庭历史记忆…"
        "pin_directive" -> "正在记住这条家规…"
        "update_situation_state" -> "正在更新全屋情景认知…"
        "update_household_profile" -> "正在更新家庭档案…"
        "manage_schedule" -> "正在保存周期定时提醒…"
        "manage_semantic_watch" -> "正在配置持续语义看护…"
        "set_watch" -> "正在挂载跨分钟追踪…"
        "ask_via_speaker" -> "正在通过房间音箱播报…"
        "notify_owner" -> "正在发送管家提醒…"
        "finish_turn" -> "正在收尾并整理回复…"
        else -> "正在执行 $toolName…"
    }

    private suspend fun maybeDeliverVoiceQueryFallback(
        inputChannel: ButlerInputChannel,
        sourceRoomId: String?,
        primaryRoom: String?,
        finalDecision: TurnDecision,
        finalSummary: String,
        directUserRequest: String?,
        world: com.miloco.core.domain.WorldSummaryView,
        state: TurnLoopState,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (!inputChannel.isAmbientAudio) return
        if (finalDecision == TurnDecision.IGNORED) return
        if (state.routineSpokenInTurn) return
        if (engine.isPerceptionPaused()) return
        val rawRoom = sourceRoomId ?: primaryRoom ?: "living_room"
        val spokenRoom = resolveCanonicalRoomId(rawRoom, world) ?: rawRoom
        if (spokenRoom in state.blockedVoiceRooms) return
        val isDirectReply = !directUserRequest.isNullOrBlank()
        if (isRoomVoiceBlocked(spokenRoom, nowMs, allowBusyRoomDirectReply = isDirectReply)) return
        val cleanSummary = finalSummary.trim()
        if (cleanSummary.isBlank()) return
        // Structural silent-exit guard: NEVER rely on fragile Chinese phrase blacklists!
        if (cleanSummary == "全屋态势平稳，管家保持静默守候" ||
            cleanSummary == "感知已暂停或会话已更换，现场语音已撤回。" ||
            (finalDecision == TurnDecision.NO_OP && directUserRequest.isNullOrBlank())
        ) {
            return
        }
        val onlySilentSituationOrMemory = state.actionsTaken.isNotEmpty() && state.actionsTaken.all { act ->
            act.startsWith("update_situation") || act.startsWith("memory:") || act.startsWith("propose_memory")
        }
        if (onlySilentSituationOrMemory) return
        // If a reversible SAME-ROOM visible device action succeeded and the Butler intentionally skipped ask_via_speaker,
        // respect SILENT execution (e.g. turning off a visible same-room light right in front of the user);
        // CROSS-ROOM actions (e.g. turning off bedroom AC from the study) MUST still speak confirmation!
        val deviceRoomById = world.rooms.flatMap { r -> r.devices.map { it.id to r.roomId } }.toMap()
        val executedDeviceActions = state.actionsTaken.filter { act ->
            act.contains(".") && act.contains("=") && !act.startsWith("QUEUED_APPROVAL:")
        }
        val hasLiveReadAnswer = Regex("""(?:室温|温度|湿度|空气|PM2\.?5|天气|室内).{0,8}-?\d+(?:\.\d+)?""").containsMatchIn(cleanSummary)
        val performedSameRoomSilentAction = !hasLiveReadAnswer && (
            state.actionsTaken.any { it.startsWith("scene:") } ||
                (executedDeviceActions.isNotEmpty() && executedDeviceActions.all { act ->
                    val devId = act.substringBefore("=").substringBeforeLast(".")
                    deviceRoomById[devId] == spokenRoom
                })
            )
        if (performedSameRoomSilentAction) return

        val spokenText = truncateForSpokenTts(if (state.ambientLockDenied) AMBIENT_LOCK_GUIDANCE else cleanSummary)
        if (spokenText.isEmpty()) return

        val customHandler = voiceReplySpeakerHandler
        if (customHandler != null) {
            val res = runCatching { customHandler(spokenRoom, spokenText) }.getOrNull()
            if (res?.spoken == true) {
                state.routineSpokenInTurn = true
                state.actionsTaken.add("voice_reply_speaker(${res.actualRoomId ?: spokenRoom})")
            }
        } else {
            val spokenReply = runCatching { speakerAskHandler(spokenRoom, spokenText) }.getOrNull()
            if (spokenReply != null) {
                state.routineSpokenInTurn = true
                state.actionsTaken.add("voice_reply_speaker($spokenRoom)")
            }
        }
    }

    private class TurnLoopState(
        val actionsTaken: ArrayList<String>,
        var privateMemoryContext: Boolean = false,
        var pendingWatch: PendingWatchSpec? = null,
        var awaitingApprovalQueued: Boolean = false,
        var escalatedEmergency: Boolean = false,
        var explicitFinish: Pair<TurnDecision, String>? = null,
        var routineSpokenInTurn: Boolean = false,
        val blockedVoiceRooms: MutableSet<String> = LinkedHashSet(),
        var ambientLockDenied: Boolean = false,
        var lastSpokenPrompt: String? = null,
        var hadResidentSpeakerReply: Boolean = false,
        var emptyReplyRetried: Boolean = false,
        var unbackedActionRetried: Boolean = false,
        var unbackedThinkNudgeRetried: Boolean = false,
        var consecutiveDuplicateSteps: Int = 0,
        var forceTextFinalization: Boolean = false,
        val executedControlKeys: MutableSet<String> = HashSet(),
        val queuedApprovalControlKeys: MutableSet<String> = HashSet(),
        val updatedSituationRooms: MutableSet<String> = HashSet(),
        val inspectedCameraKeys: MutableSet<String> = HashSet(),
    )

    private fun resolveCameraIdForDedup(
        rawCamId: String,
        world: com.miloco.core.domain.WorldSummaryView,
    ): String {
        val allCams = world.topology.cameras
        val camCfg = allCams.firstOrNull { it.id == rawCamId }
            ?: allCams.firstOrNull { it.id == "cam_miot_$rawCamId" || rawCamId in it.linkedDeviceIds }
            ?: allCams.firstOrNull { rawCamId.isNotEmpty() && it.name.equals(rawCamId, ignoreCase = true) }
            ?: allCams.firstOrNull {
                rawCamId.isNotEmpty() && (
                    it.primaryRoom.equals(rawCamId, ignoreCase = true) ||
                        world.topology.roomName(it.primaryRoom).equals(rawCamId, ignoreCase = true)
                    )
            }
        return camCfg?.id ?: rawCamId
    }

    private suspend fun executeSerialToolCall(
        tc: ChatToolCall,
        isFinalizerStep: Boolean,
        priority: TurnPriority,
        callerRole: MemberRole,
        inputChannel: ButlerInputChannel,
        isAuthenticatedAdultChat: Boolean,
        allowSpokenOrAdultCooldownBypass: Boolean,
        episodeId: String,
        primaryRoom: String?,
        baseButlerSeq: Long,
        turnStartSeq: Long,
        turnRealStartMs: Long,
        turnHomeScopeId: String,
        world: com.miloco.core.domain.WorldSummaryView,
        packet: FusedContextPacket?,
        directUserRequest: String?,
        resumedWatch: EpisodeRecord?,
        triggeredReminder: ScheduledReminder?,
        triggeredSemanticWatch: SemanticWatchTriggerHit?,
        assistantProse: String,
        state: TurnLoopState,
        nowMs: Long,
    ): String {
        val args = parseArgs(tc.argumentsJson)
        val actionsTaken = state.actionsTaken
        if (inputChannel == ButlerInputChannel.PASSIVE_OBSERVER &&
            tc.name !in PASSIVE_OBSERVER_ALLOWED_TOOL_NAMES
        ) {
            return "PASSIVE_OBSERVER_TOOL_DENIED: 被动情景归并模式严禁调用 ${tc.name}，仅允许 update_situation_state 或 finish_turn"
        }
        return when (tc.name) {
            "control_device" -> {
                if (isFinalizerStep) {
                    "FINALIZER_STEP_RESTRICTED: 收尾阶段禁止下发设备动作"
                } else {
                    val rawDevInput = args["deviceId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val allDevices = world.rooms.flatMap { it.devices }
                    // Check EXACT deviceId FIRST (preserving Home Assistant `light.living_room` entity IDs with dots!),
                    // and only split `deviceId.property` shorthand when no exact device matches.
                    val directExactDev = allDevices.firstOrNull { it.id == rawDevInput }
                    val dotParts = if (directExactDev == null) {
                        rawDevInput.split('.', limit = 2).takeIf { it.size == 2 && it[0].isNotBlank() && it[1].isNotBlank() }
                    } else {
                        null
                    }
                    val rawDevId = dotParts?.get(0) ?: rawDevInput
                    var prop = args["property"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                        .ifEmpty { dotParts?.get(1).orEmpty() }
                    val rawValueEl = args["value"]
                    if (rawDevId.isEmpty() || prop.isEmpty() || rawValueEl == null || rawValueEl is JsonNull) {
                        "INVALID_ARGUMENTS: control_device 必须明确提供非空的 deviceId、property 和 value，已拒绝执行以防误开关设备"
                    } else {
                        val exactDev = directExactDev ?: allDevices.firstOrNull { it.id == rawDevId }
                        val resolvedDev = if (exactDev != null) {
                            exactDev
                        } else {
                            // Codex #30: Safe unambiguous fuzzy name or sub-gang label match when model passes a friendly device/gang name!
                            val normQ = rawDevId.lowercase().replace(Regex("[\\s·_\\-]+"), "")
                            val candidates = allDevices.filter { d ->
                                val roomName = world.topology.roomName(d.roomId)
                                val combined = "$roomName${d.name}".lowercase().replace(Regex("[\\s·_\\-]+"), "")
                                val devNorm = d.name.lowercase().replace(Regex("[\\s·_\\-]+"), "")
                                devNorm == normQ || combined == normQ ||
                                    (normQ.length >= 2 && (devNorm.contains(normQ) || combined.contains(normQ)))
                            }
                            if (candidates.size > 1) {
                                val candList = candidates.take(5).joinToString("，") { "${it.name}(id=${it.id})" }
                                return "AMBIGUOUS_DEVICE: '$rawDevId' 匹配到多个设备 [$candList]，请使用精确的 deviceId 重新调用"
                            }
                            val byDevName = candidates.singleOrNull()
                            if (byDevName != null) {
                                byDevName
                            } else {
                                val gangMatches = allDevices.flatMap { d ->
                                    val roomName = world.topology.roomName(d.roomId)
                                    d.propertyLabels.entries.mapNotNull { (propKey, lbl) ->
                                        val normLbl = lbl.lowercase().replace(Regex("[\\s·_\\-]+"), "")
                                        val roomLbl = "$roomName$lbl".lowercase().replace(Regex("[\\s·_\\-]+"), "")
                                        if (normLbl.isNotEmpty() && (normLbl == normQ || roomLbl == normQ || (normQ.length >= 2 && (normLbl.contains(normQ) || roomLbl.contains(normQ))))) {
                                            d to propKey
                                        } else {
                                            null
                                        }
                                    }
                                }
                                if (gangMatches.size == 1) {
                                    val (matchedDev, matchedPropKey) = gangMatches.single()
                                    if (prop == "on" || prop !in matchedDev.writableProperties) {
                                        prop = matchedPropKey
                                    }
                                    matchedDev
                                } else {
                                    null
                                }
                            }
                        }
                        val devId = resolvedDev?.id ?: rawDevId
                        val rawVal = normalizeToolControlValue(rawValueEl)
                        val targetDev = resolvedDev
                        if (prop == "target_temp" && targetDev != null &&
                            targetDev.properties["target_temp"] == rawVal &&
                            rawVal.toString().trim('"') !in directUserRequest.orEmpty()
                        ) {
                            return "ALREADY_AT_TARGET: ${targetDev.name}($devId).target_temp 已经是 $rawVal，无需重复下发"
                        }
                        val riskClass = targetDev?.let { classifyActuationRisk(it.category, prop, rawVal) }
                        if (inputChannel.isAmbientAudio && riskClass == ActuationRisk.IRREVERSIBLE) {
                            if (resolvedDev?.category == DeviceCategory.LOCK) {
                                state.ambientLockDenied = true
                                return "RBAC_DENIED: 本次现场语音未向手机 App 发送任何核身卡片。请用一句不超过 25 字的口语告诉住户：$AMBIENT_LOCK_GUIDANCE"
                            }
                            return "RBAC_DENIED: 环境语音不具备执行这项高危操作的权限。"
                        }
                        val controlDedupKey = "$devId:$prop:$rawVal"
                        if (controlDedupKey in state.queuedApprovalControlKeys) {
                            return "ALREADY_QUEUED_FOR_APPROVAL_IN_THIS_TURN: $devId.$prop=$rawVal 本轮已弹出安全核身卡片等待成年住户确认，尚未执行，请勿重复调用，直接简洁告知住户确认。"
                        }
                        if (controlDedupKey in state.executedControlKeys) {
                            val liveDev = engine.worldSummary().rooms.flatMap { it.devices }.firstOrNull { it.id == devId }
                            val stillOnGangs = liveDev?.properties?.entries
                                ?.filter { (k, v) -> k.startsWith("switch_") && k != prop && v is JsonPrimitive && v.content.equals("true", ignoreCase = true) }
                                ?.map { (k, _) -> liveDev.propertyLabels[k]?.let { "$it($k)" } ?: k }
                                .orEmpty()
                            val gangHint = if (stillOnGangs.isNotEmpty() && liveDev?.writableProperties?.contains("on") == true) {
                                "注意：该多键设备仍有其他灯路开启 [${stillOnGangs.joinToString("、")}]，若需全部关闭请传 property=\"on\", value=false。"
                            } else {
                                "请勿重复调用，直接用简洁中文回复住户或结束本轮。"
                            }
                            return "ALREADY_EXECUTED_IN_THIS_TURN: $devId.$prop=$rawVal 本轮已成功执行，$gangHint"
                        }
                        val reasonText = args["reason"]?.jsonPrimitive?.contentOrNull ?: "管家情景主动调节"

                        val safetyGrant = mintSafetyGrantIfEligible(priority, packet, devId, prop, rawVal)
                        val actionNowMs = nowMs + (System.currentTimeMillis() - turnRealStartMs).coerceAtLeast(0L)
                        try {
                            val outcome = engine.executeDeviceCommand(
                                command = DeviceCommand(
                                    deviceId = devId,
                                    property = prop,
                                    value = rawVal,
                                    actor = CommandActor.Butler(episodeId),
                                    humanApproved = false,
                                    reason = reasonText,
                                ),
                                wakeToSeq = turnStartSeq,
                                baseButlerSeq = baseButlerSeq,
                                kernelSafetyGrant = safetyGrant,
                                directUserOverride = allowSpokenOrAdultCooldownBypass,
                                nowMs = actionNowMs,
                            )
                            when (outcome) {
                                is CommandOutcome.Executed -> {
                                    state.executedControlKeys.add(controlDedupKey)
                                    val desc = "$devId.$prop=$rawVal"
                                    actionsTaken.add(desc)
                                    val devLabel = targetDev?.name?.takeIf { it.isNotBlank() }?.let { "$it($devId)" } ?: devId
                                    "EXECUTED: $devLabel.$prop=$rawVal"
                                }
                                is CommandOutcome.QueuedForApproval -> {
                                    state.queuedApprovalControlKeys.add(controlDedupKey)
                                    state.awaitingApprovalQueued = true
                                    actionsTaken.add("QUEUED_APPROVAL:$devId.$prop=$rawVal")
                                    if (inputChannel == ButlerInputChannel.TEXT_CHAT) {
                                        "QUEUED_FOR_ADULT_APPROVAL: 已在当前 App 界面弹出安全核身卡片，等待成年住户确认。"
                                    } else {
                                        "QUEUED_FOR_ADULT_APPROVAL: 等待成年住户确认。"
                                    }
                                }
                            }
                        } catch (e: MilocoException) {
                            "BLOCKED: ${e.message}"
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            "ERROR: ${e.message ?: e::class.simpleName}"
                        }
                    }
                }
            }

            "trigger_scene" -> {
                if (isFinalizerStep) {
                    "FINALIZER_STEP_RESTRICTED: 收尾阶段禁止触发场景"
                } else if (!callerRole.canApproveIrreversible || inputChannel.isAmbientAudio) {
                    "RBAC_DENIED: 当前调用来源或角色无权通过环境语音触发全屋手动场景"
                } else {
                    val sceneId = args["sceneId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val reasonText = args["reason"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    if (sceneId.isEmpty()) {
                        "INVALID_ARGUMENTS: trigger_scene 必须提供非空的 sceneId"
                    } else {
                        val normInputScene = sceneId.replace(Regex("[「」『』《》\"'\\s]+"), "").lowercase()
                        val canonicalSceneId = engine.cachedScenes().let { scs ->
                            scs.firstOrNull { it.sceneId == sceneId }?.sceneId
                                ?: scs.firstOrNull { it.sceneId.equals(sceneId, ignoreCase = true) }?.sceneId
                                ?: scs.filter { it.name.replace(Regex("[「」『』《》\"'\\s]+"), "").lowercase() == normInputScene }
                                    .singleOrNull()?.sceneId
                                ?: sceneId
                        }
                        val existingLedger = engine.store.getActionLedger(baseButlerSeq, "trigger_scene", canonicalSceneId)
                            ?: engine.store.getActionLedger(baseButlerSeq, "trigger_scene", sceneId)
                        if (existingLedger != null) {
                            "DEDUPLICATED_SCENE: 本窗口已触发场景 $canonicalSceneId，不重复执行"
                        } else {
                            val actionNowMs = nowMs + (System.currentTimeMillis() - turnRealStartMs).coerceAtLeast(0L)
                            try {
                                val triggered = engine.executeScene(
                                    sceneId = sceneId,
                                    actor = CommandActor.Butler(episodeId),
                                    reason = reasonText,
                                    nowMs = actionNowMs,
                                )
                                engine.store.upsertActionLedger(
                                    ActionLedgerEntry(
                                        baseButlerSeq = baseButlerSeq,
                                        actionKind = "trigger_scene",
                                        targetKey = triggered.sceneId,
                                        targetValue = JsonPrimitive(triggered.name),
                                        status = ActionLedgerStatus.SUCCEEDED,
                                        updatedAtMs = actionNowMs,
                                    ),
                                )
                                actionsTaken.add("scene:${triggered.name}")
                                "SCENE_EXECUTED: ${triggered.name} (${triggered.sceneId})"
                            } catch (e: MilocoException) {
                                "BLOCKED: ${e.message}（请直接向当前住户说明该安全限制即可，切勿猜测渠道或额外调用 notify_owner）"
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                "ERROR: ${e.message ?: e::class.simpleName}"
                            }
                        }
                    }
                }
            }

            "ask_via_speaker" -> {
                if (isFinalizerStep) {
                    "FINALIZER_STEP_RESTRICTED"
                } else if (state.routineSpokenInTurn && priority != TurnPriority.SAFETY) {
                    "SPEECH_BUDGET_REACHED: 本轮已通过音箱播报过一次，遵循单轮最多发声一次原则，请勿重复播报"
                } else {
                    val rawRoomId = args["roomId"]?.jsonPrimitive?.contentOrNull ?: (primaryRoom ?: "living_room")
                    val roomId = resolveCanonicalRoomId(rawRoomId, world) ?: rawRoomId
                    val prompt = if (state.ambientLockDenied) AMBIENT_LOCK_GUIDANCE
                        else args["shortPrompt"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val isDirectVoiceReplyToSourceRoom = inputChannel.isAmbientAudio &&
                        !directUserRequest.isNullOrBlank() &&
                        primaryRoom != null &&
                        (resolveCanonicalRoomId(primaryRoom, world) ?: primaryRoom) == roomId
                    val hasExecutedDeviceOrScene = state.executedControlKeys.isNotEmpty() || actionsTaken.any {
                        it.startsWith("scene:") || (it.contains(".") && it.contains("=") && !it.startsWith("QUEUED_APPROVAL:"))
                    }
                    if (prompt.isEmpty()) {
                        "INVALID_ARGUMENTS: shortPrompt 不能为空"
                    } else if (!hasExecutedDeviceOrScene && !state.awaitingApprovalQueued && isUnbackedActionClaim(prompt)) {
                        "REJECTED_UNBACKED_CLAIM: 你尚未执行任何设备控制工具，禁止通过音箱播报已执行或即将执行的承诺，请先调用 control_device！"
                    } else if ((isRoomVoiceBlocked(roomId, nowMs, allowBusyRoomDirectReply = isDirectVoiceReplyToSourceRoom)) && priority != TurnPriority.SAFETY) {
                        state.blockedVoiceRooms.add(roomId)
                        "BLOCKED_QUIET_HOURS: 当前房间处于睡眠/不可语音打扰状态或全屋 SLEEP 模式，非紧急场景禁止音箱发声"
                    } else {
                        val actionNowMs = nowMs + (System.currentTimeMillis() - turnRealStartMs).coerceAtLeast(0L)
                        val occurrenceSalt = when {
                            triggeredReminder != null -> "rem_${triggeredReminder.reminderId}_${triggeredReminder.lastTriggeredAtMs ?: nowMs}|"
                            triggeredSemanticWatch != null -> "sw_${triggeredSemanticWatch.updatedRule.watchId}_${triggeredSemanticWatch.updatedRule.triggeredCount}|"
                            else -> ""
                        }
                        val speechHash = MilocoStore.sha256Hex("$occurrenceSalt$roomId|${prompt.lowercase()}").take(16)
                        val dedupHash = MilocoStore.sha256Hex("$roomId|${prompt.lowercase()}").take(16)
                        val ledger = engine.store.getActionLedger(baseButlerSeq, "ask_via_speaker", speechHash)
                        if (ledger != null || isWithinShortDedupWindow(recentSpeechWindow, dedupHash, actionNowMs)) {
                            "DEDUPLICATED_ALREADY_SPOKEN: 60 秒短窗或本轮内已向 $roomId 播报相同内容，不重复发声"
                        } else {
                            val customVoice = voiceReplySpeakerHandler
                            if (customVoice != null && priority != TurnPriority.SAFETY) {
                                val res = runCatching { customVoice(roomId, prompt) }.getOrNull()
                                if (res == null || !res.spoken) {
                                    "SPEAKER_UNAVAILABLE: 目标房间($roomId)暂无在线音箱（严格防跨房乱播，已跳过发声）"
                                } else {
                                    val actualRoom = res.actualRoomId ?: roomId
                                    engine.store.upsertActionLedger(
                                        ActionLedgerEntry(
                                            baseButlerSeq = baseButlerSeq,
                                            actionKind = "ask_via_speaker",
                                            targetKey = speechHash,
                                            targetValue = JsonPrimitive(prompt),
                                            status = ActionLedgerStatus.SUCCEEDED,
                                            updatedAtMs = actionNowMs,
                                        ),
                                    )
                                    recordShortDedupWindow(recentSpeechWindow, dedupHash, actionNowMs)
                                    state.routineSpokenInTurn = true
                                    state.lastSpokenPrompt = prompt
                                    actionsTaken.add("ask_speaker($actualRoom)")
                                    "SPOKEN_OK($actualRoom): 已在目标房间轻声播报"
                                }
                            } else {
                                val reply = runCatching { speakerAskHandler(roomId, prompt) }.getOrNull()
                                if (reply == null) {
                                    "SPEAKER_UNAVAILABLE: 当前房间与家中暂无在线可播报的小爱音箱"
                                } else {
                                    engine.store.upsertActionLedger(
                                        ActionLedgerEntry(
                                            baseButlerSeq = baseButlerSeq,
                                            actionKind = "ask_via_speaker",
                                            targetKey = speechHash,
                                            targetValue = JsonPrimitive(prompt),
                                            status = ActionLedgerStatus.SUCCEEDED,
                                            updatedAtMs = actionNowMs,
                                        ),
                                    )
                                    recordShortDedupWindow(recentSpeechWindow, dedupHash, actionNowMs)
                                    state.routineSpokenInTurn = true
                                    state.lastSpokenPrompt = prompt
                                    if (reply.isNotBlank()) state.hadResidentSpeakerReply = true
                                    actionsTaken.add("ask_speaker($roomId)")
                                    if (reply.isBlank()) "SPOKEN_NO_IMMEDIATE_REPLY" else "RESIDENT_REPLIED: $reply"
                                }
                            }
                        }
                    }
                }
            }

            "notify_owner" -> {
                if (isFinalizerStep) {
                    "FINALIZER_STEP_RESTRICTED"
                } else {
                    val sev = args["severity"]?.jsonPrimitive?.contentOrNull?.uppercase() ?: "INFO"
                    val title = args["title"]?.jsonPrimitive?.contentOrNull?.trim()?.ifEmpty { null } ?: "家庭管家提醒"
                    val body = args["body"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    if (sev == "INFERRED_EMERGENCY") {
                        state.escalatedEmergency = true
                        val cat = classifyEmergencyCategory("$title $body")
                        val worldCtx = packet?.renderedPromptPreview ?: engine.worldSummary().toString()
                        val emg = riskRouter.submitInferredEmergency(
                            roomId = primaryRoom,
                            category = cat,
                            title = title,
                            body = body,
                            worldContextText = worldCtx,
                            egressPolicy = engine.worldSummary().egressPolicy,
                            nowMs = nowMs,
                        )
                        actionsTaken.add("emergency(${emg.status})")
                        "RISK_ROUTER_VERDICT: status=${emg.status}, channels=${emg.deliveryChannels}, note=${emg.verdictNote}"
                    } else {
                        val occurrenceSalt = when {
                            triggeredReminder != null -> "rem_${triggeredReminder.reminderId}_${triggeredReminder.lastTriggeredAtMs ?: nowMs}|"
                            triggeredSemanticWatch != null -> "sw_${triggeredSemanticWatch.updatedRule.watchId}_${triggeredSemanticWatch.updatedRule.triggeredCount}|"
                            else -> ""
                        }
                        val targetKey = MilocoStore.sha256Hex("$occurrenceSalt$sev|$title").take(12)
                        val contentHash = MilocoStore.sha256Hex("$sev|$title|${body.lowercase()}").take(16)
                        val existing = engine.store.getActionLedger(baseButlerSeq, "notify_owner", targetKey)
                        if (existing != null || isWithinShortDedupWindow(recentNotificationWindow, contentHash, nowMs)) {
                            "DEDUPLICATED_NOTIFICATION"
                        } else {
                            val deliveredChannels = ArrayList<String>()
                            val delState = notificationDelegation
                            var deliveredViaDelegate = false
                            if (delState.mode == NotificationMode.DELEGATED && !delState.delegateEndpoint.isNullOrBlank()) {
                                val epUrl = delState.delegateEndpoint!!
                                deliveredViaDelegate = deliverToA2ADelegate(epUrl, sev, title, body)
                                if (deliveredViaDelegate) deliveredChannels.add("a2a_delegate")
                            }
                            if (!deliveredViaDelegate) {
                                val houseModeNow = engine.worldSummary().houseMode
                                val speakRoom = primaryRoom ?: detectActiveOccupiedRoom(nowMs = nowMs) ?: "living_room"
                                if (sev == "IMPORTANT" &&
                                    !state.routineSpokenInTurn &&
                                    inputChannel != ButlerInputChannel.TEXT_CHAT &&
                                    houseModeNow != HouseMode.AWAY &&
                                    houseModeNow != HouseMode.SLEEP &&
                                    !isRoomVoiceBlocked(speakRoom, nowMs)
                                ) {
                                    val announceText = if (body.isNotBlank()) "$title，$body".take(60) else title.take(60)
                                    val customVoice = voiceReplySpeakerHandler
                                    val spokenOk = if (customVoice != null) {
                                        runCatching { customVoice(speakRoom, announceText) }.getOrNull()?.spoken == true
                                    } else {
                                        runCatching { speakerAskHandler(speakRoom, announceText) }.getOrNull() != null
                                    }
                                    if (spokenOk) {
                                        state.routineSpokenInTurn = true
                                        deliveredChannels.add("room_speaker_tts")
                                    }
                                }
                                val targetChannelNames = if (sev == "IMPORTANT") {
                                    setOf("companion_ws_push", "local_host_siren_red_flash")
                                } else {
                                    setOf("companion_ws_push")
                                }
                                for (ch in riskRouter.registeredChannels().filter { it.channelName in targetChannelNames }) {
                                    if (runCatching { ch.deliverAlert(sev, title, body) }.isSuccess) {
                                        deliveredChannels.add(ch.channelName)
                                    }
                                }
                            }
                            // Codex #20: Record ledger & success ONLY if at least one real channel actually delivered!
                            if (deliveredChannels.isEmpty()) {
                                "NOTIFY_FAILED: 当前所有通知通道均未送达，请稍后重试或告知住户检查通知通道"
                            } else {
                                engine.store.upsertActionLedger(
                                    ActionLedgerEntry(
                                        baseButlerSeq = baseButlerSeq,
                                        actionKind = "notify_owner",
                                        targetKey = targetKey,
                                        targetValue = JsonPrimitive(title),
                                        status = ActionLedgerStatus.SUCCEEDED,
                                        updatedAtMs = nowMs,
                                    ),
                                )
                                recordShortDedupWindow(recentNotificationWindow, contentHash, nowMs)
                                actionsTaken.add("notify($sev:$title)")
                                "NOTIFIED(mode=${if (deliveredViaDelegate) "DELEGATED" else "STANDALONE"},channels=$deliveredChannels)"
                            }
                        }
                    }
                }
            }

            "pin_directive" -> {
                if (inputChannel.isAmbientAudio) {
                    "RBAC_DENIED: 环境语音禁止写入常驻核心家规，请在 App 或 Web 对话中由成年住户明确交代（请用一句≤22字简短口语拒绝并提示在App操作）"
                } else if (callerRole != MemberRole.ADMIN && callerRole != MemberRole.MEMBER) {
                    "RBAC_DENIED: 当前调用者角色 $callerRole 无权写入常驻核心记忆规则"
                } else {
                    val note = args["note"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val room = args["roomId"]?.jsonPrimitive?.contentOrNull
                    val expiresRaw = args["expiresAt"]?.jsonPrimitive?.contentOrNull
                    if (note.isBlank()) {
                        "ERROR: note 不能为空"
                    } else {
                        val expMs = parseOptionalExpiryIsoOrEpoch(expiresRaw, nowMs)
                        val isPrivateDirective = com.miloco.core.domain.containsExplicitPrivateInstruction(note) ||
                            com.miloco.core.domain.containsExplicitPrivateInstruction(directUserRequest.orEmpty()) ||
                            com.miloco.core.domain.containsAppApprovalGuidance(note)
                        val saved = memoryManager.recordUserToldNote(note, room, expMs, nowMs, adultOnly = isPrivateDirective)
                        actionsTaken.add("pin_directive(${saved.memoryId})")
                        val receipt = if (saved.adultOnly) "APP_PRIVATE_DIRECTIVE" else "DIRECTIVE_PINNED_TO_L1"
                        "$receipt: id=${saved.memoryId}, content=${saved.content}"
                    }
                }
            }

            "update_situation_state" -> {
                if (!callerRole.canApproveIrreversible) {
                    "RBAC_DENIED: 当前角色无权更新情景认知板"
                } else if ("doNotDisturb" in args && directUserRequest.isNullOrBlank()) {
                    "RBAC_DENIED: 房间免打扰由住户直接设置。"
                } else {
                    val isDirectAmbientVoice = inputChannel.isAmbientAudio && !directUserRequest.isNullOrBlank()
                    val hasActionableSituationField = listOf(
                        "doNotDisturb", "ongoingTask", "clearOngoingTask", "conversationSummary", "outreachTopicKey",
                    ).any { key -> args[key]?.jsonPrimitive?.contentOrNull?.isNotBlank() == true }
                    if (isDirectAmbientVoice && !hasActionableSituationField && state.inspectedCameraKeys.isEmpty()) {
                        "SKIPPED: 本轮是住户直接语音指令而非旁听闲聊，无需更新情景板。请立刻针对住户刚说的语音请求调用对应控制或查询工具（如 control_device）。"
                    } else {
                        val allowIdentityWrite = !isDirectAmbientVoice || state.inspectedCameraKeys.isNotEmpty()
                        handleUpdateSituationStateTool(
                            args = args,
                            expectedHomeScopeId = turnHomeScopeId,
                            world = world,
                            nowMs = nowMs,
                            actionsTaken = actionsTaken,
                            primaryRoomHint = primaryRoom,
                            turnState = state,
                            allowIdentityWrite = allowIdentityWrite,
                        )
                    }
                }
            }

            "update_household_profile" -> {
                if (!isAuthenticatedAdultChat) {
                    "RBAC_DENIED: 后台事件或环境语音禁止修改家庭档案，请由已登录成年住户在 App 中直接指示（请用一句≤22字简短口语拒绝并提示在App操作）"
                } else {
                    val hasNonBioPermanentField = listOf(
                        "addMemberAppearanceNotes", "addMemberRelationTag", "addMemberNickname",
                        "homeLayoutSummary", "addRoomFrom", "addRoomTo", "roomNoteName", "roomNoteText",
                        "dailyRoutines", "deviceProtectionRules", "petsAndCareNotes", "emergencyContacts",
                        "locationCity", "locationDistrict",
                    ).any { key -> args[key]?.jsonPrimitive?.contentOrNull?.isNotBlank() == true }
                    val bioText = args["addMemberBio"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val hasDurableBio = bioText.isNotEmpty() && (
                        !TRANSIENT_TRIP_TEXT_REGEX.containsMatchIn(bioText) ||
                            PERMANENT_TRAIT_TEXT_REGEX.containsMatchIn(bioText)
                        )
                    val explicitArchiveIntent = directUserRequest != null &&
                        EXPLICIT_PROFILE_ARCHIVE_INTENT_REGEX.containsMatchIn(directUserRequest)
                    if (!hasNonBioPermanentField && !hasDurableBio && !explicitArchiveIntent) {
                        "SKIPPED: 闲聊自我介绍或一次性近期行程无需写入永久家庭档案，保留在当前会话上下文即可；请直接简短回复住户。"
                    } else {
                        handleUpdateHouseholdProfileTool(args, actionsTaken)
                    }
                }
            }

            "manage_schedule" -> {
                val schedAction = args["action"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase().orEmpty()
                val schedKind = inferScheduleKindForCreate(args)
                val isVoiceOneShotCreate = schedAction == "create" &&
                    schedKind == ReminderScheduleKind.ONE_SHOT &&
                    inputChannel.isAmbientAudio &&
                    !directUserRequest.isNullOrBlank() &&
                    callerRole.canApproveIrreversible
                if (schedAction != "list" && !isAuthenticatedAdultChat && !isVoiceOneShotCreate) {
                    "RBAC_DENIED: 后台事件或环境语音禁止创建周期提醒及修改/删除定时提醒，请由已登录成年住户在 App 中直接设置（请用一句≤22字简短口语拒绝并提示在App操作）"
                } else if (callerRole != MemberRole.ADMIN && callerRole != MemberRole.MEMBER) {
                    "RBAC_DENIED: 当前调用者角色 $callerRole 无权管理定时提醒"
                } else {
                    handleManageScheduleTool(args, nowMs, actionsTaken)
                }
            }

            "manage_semantic_watch" -> {
                val swAction = args["action"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase().orEmpty()
                if (swAction != "list" && !isAuthenticatedAdultChat) {
                    "RBAC_DENIED: 后台事件或环境语音禁止创建/修改/删除语义看护，请由已登录成年住户在对话中直接设置"
                } else if (callerRole != MemberRole.ADMIN && callerRole != MemberRole.MEMBER) {
                    "RBAC_DENIED: 当前调用者角色 $callerRole 无权管理语义看护"
                } else {
                    handleManageSemanticWatchTool(args, nowMs, actionsTaken, directUserRequest)
                }
            }

            "propose_memory_candidate" -> {
                val fact = args["fact"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val room = args["roomId"]?.jsonPrimitive?.contentOrNull
                val dev = args["deviceId"]?.jsonPrimitive?.contentOrNull
                if (fact.isBlank()) {
                    "ERROR: fact 不能为空"
                } else {
                    val cand = memoryManager.proposeCandidate(
                        fact = fact,
                        roomId = room,
                        deviceId = dev,
                        episodeId = episodeId,
                        nowMs = nowMs,
                        adultOnly = state.privateMemoryContext,
                    )
                    "CANDIDATE_RECORDED: id=${cand.memoryId}, distinctDays=${cand.distinctDays.size} (需跨 3 天印证后由夜间 Dreaming 晋升)"
                }
            }

            "set_watch" -> {
                val goal = args["watchGoal"]?.jsonPrimitive?.contentOrNull ?: "跨分钟状态复查"
                val checkSecs = args["checkAfterSecs"]?.jsonPrimitive?.longOrNull
                val expiresSecs = (args["expiresInSecs"]?.jsonPrimitive?.longOrNull ?: 1800L).coerceIn(10L, 86_400L)
                val filterRoom = args["roomId"]?.jsonPrimitive?.contentOrNull
                val filterDev = args["deviceId"]?.jsonPrimitive?.contentOrNull
                val filterMod = args["modality"]?.jsonPrimitive?.contentOrNull
                    ?.let { m -> runCatching { Modality.valueOf(m.uppercase()) }.getOrNull() }
                val filterKw = args["keyword"]?.jsonPrimitive?.contentOrNull
                val filter = if (filterRoom != null || filterDev != null || filterMod != null || !filterKw.isNullOrBlank()) {
                    WatchTriggerFilter(roomId = filterRoom, deviceId = filterDev, modality = filterMod, keyword = filterKw)
                } else {
                    null
                }
                state.pendingWatch = PendingWatchSpec(
                    goal = goal,
                    filter = filter,
                    checkAfterSecs = checkSecs,
                    expiresInSecs = expiresSecs,
                )
                "WATCH_STAGED: goal='$goal', checkAfterSecs=$checkSecs, expiresInSecs=$expiresSecs"
            }

            "finish_turn" -> {
                val rawDec = args["decision"]?.jsonPrimitive?.contentOrNull
                    ?: args["action"]?.jsonPrimitive?.contentOrNull
                    ?: "NO_OP"
                val parsedRawDec = runCatching { TurnDecision.valueOf(rawDec.uppercase()) }.getOrElse {
                    inferDefaultDecision(
                        pendingWatch = state.pendingWatch,
                        awaitingApproval = state.awaitingApprovalQueued,
                        escalated = state.escalatedEmergency,
                        acted = actionsTaken.isNotEmpty(),
                    )
                }
                val performedVisibleAction = state.routineSpokenInTurn || actionsTaken.any { act ->
                    act.startsWith("ask_speaker(") ||
                        act.startsWith("voice_reply_speaker(") ||
                        act.startsWith("scene:") ||
                        (act.contains(".") && act.contains("=") && !act.startsWith("QUEUED_APPROVAL:"))
                }
                val hasCommittedSideEffects = performedVisibleAction ||
                    state.executedControlKeys.isNotEmpty() ||
                    state.awaitingApprovalQueued ||
                    state.escalatedEmergency ||
                    state.pendingWatch != null ||
                    actionsTaken.any { act ->
                        !act.startsWith("RBAC_DENIED:") &&
                            !act.startsWith("BLOCKED:") &&
                            !act.startsWith("SPEECH_BLOCKED")
                    }
                if (parsedRawDec == TurnDecision.IGNORED) {
                    if (!inputChannel.isAmbientAudio || hasCommittedSideEffects) {
                        val fallbackDec = inferDefaultDecision(
                            pendingWatch = state.pendingWatch,
                            awaitingApproval = state.awaitingApprovalQueued,
                            escalated = state.escalatedEmergency,
                            acted = hasCommittedSideEffects,
                        )
                        val fallbackSummary = state.lastSpokenPrompt?.takeIf { it.isNotBlank() }
                            ?: assistantProse.takeIf { it.isNotBlank() }
                            ?: if (!inputChannel.isAmbientAudio) "已完成本轮处理。" else "本轮已执行操作，不能以 IGNORED 静默收尾。"
                        state.explicitFinish = fallbackDec to fallbackSummary
                        return if (!inputChannel.isAmbientAudio) {
                            "IGNORED_REJECTED_NON_AMBIENT: 非环境语音通道不允许 IGNORED 静默丢弃，已按 $fallbackDec 结案。"
                        } else {
                            "IGNORED_REJECTED_SIDE_EFFECT_PRESENT: 本轮已有已提交动作或播报，已按 $fallbackDec 结案。"
                        }
                    }
                    state.explicitFinish = TurnDecision.IGNORED to ""
                    return "TURN_IGNORED_SILENTLY"
                }
                val parsedDec = if (parsedRawDec == TurnDecision.NO_OP && performedVisibleAction) {
                    TurnDecision.ACTED
                } else {
                    parsedRawDec
                }
                val argSummary = args["auditSummary"]?.jsonPrimitive?.contentOrNull
                    ?: args["note"]?.jsonPrimitive?.contentOrNull
                    ?: ""
                val isMetaAuditSummary = isMetaAuditSummaryText(argSummary)
                val isMetaProse = isMetaAuditSummaryText(assistantProse)
                val summary = when {
                    assistantProse.isNotBlank() &&
                        !isMetaProse &&
                        !directUserRequest.isNullOrBlank() &&
                        !assistantProse.startsWith("<") &&
                        (isMetaAuditSummary || argSummary.isBlank() || assistantProse.length > argSummary.length + 12) ->
                        assistantProse
                    inputChannel.isAmbientAudio &&
                        !directUserRequest.isNullOrBlank() &&
                        (isMetaAuditSummary || isMetaProse || argSummary.isBlank()) &&
                        !state.lastSpokenPrompt.isNullOrBlank() ->
                        state.lastSpokenPrompt!!
                    argSummary.isNotBlank() -> argSummary
                    assistantProse.isNotBlank() -> assistantProse
                    else -> "管家已完成本轮态势评估 ($parsedDec)"
                }
                val hasExecutedDeviceOrScene = state.executedControlKeys.isNotEmpty() || actionsTaken.any {
                    it.startsWith("scene:") || (it.contains(".") && it.contains("=") && !it.startsWith("QUEUED_APPROVAL:"))
                }
                if (!directUserRequest.isNullOrBlank() &&
                    !hasExecutedDeviceOrScene &&
                    !state.awaitingApprovalQueued &&
                    isUnbackedActionClaim(summary)
                ) {
                    if (!isFinalizerStep && !state.unbackedActionRetried) {
                        state.unbackedActionRetried = true
                        "REJECTED_UNBACKED_CLAIM: 你尚未执行任何设备控制工具（实际执行动作=0），禁止在 finish_turn 中声称已打开/关闭/调整设备，请先调用 control_device！"
                    } else {
                        state.explicitFinish = TurnDecision.NO_OP to "抱歉，本轮未能成功下发设备控制指令（尚未实际操作设备），请再试一次。"
                        "TURN_FINISHED_UNBACKED_GUARD: NO_OP"
                    }
                } else {
                    state.explicitFinish = parsedDec to summary
                    "TURN_FINISHED: $parsedDec"
                }
            }

            else -> "UNKNOWN_TOOL: ${tc.name}"
        }
    }

    private data class PreTurnEvidenceSnapshot(
        val ref: MediaRef,
        val cameraGeneration: Long?,
        val bytes: ByteArray?,
    )

    private data class ReadOnlyToolOutput(
        val text: String,
        val followUpImages: List<Pair<String, ChatImageAttachment>> = emptyList(),
        val evidenceCameraId: String? = null,
        val evidenceFrameId: String? = null,
        val evidenceBytesSize: Int? = null,
        val evidenceRef: MediaRef? = null,
        val hasVisualContent: Boolean = false,
        val localOnlyImage: Boolean = false,
    )

    private suspend fun attachProactiveVisionAndPortraits(
        messages: MutableList<ChatMessage>,
        preTurnEvidenceSnapshots: List<PreTurnEvidenceSnapshot>,
        householdProfile: HouseholdProfile?,
        nowMs: Long,
    ) {
        val todayKey = TokenCostEstimator.localDayKey(nowMs)
        synchronized(submittedVisionFrameIds) {
            if (visionOutDayKey != todayKey) {
                visionOutDayKey = todayKey
                visionOutCountToday = 0
            }
        }
        val eligibleSnaps = preTurnEvidenceSnapshots.filter { snap ->
            val curGen = keyframeDiskCache?.currentCameraGeneration(snap.ref.cameraId)
            val genOk = snap.cameraGeneration == null || curGen == null || snap.cameraGeneration == curGen
            val notSentYet = synchronized(submittedVisionFrameIds) {
                !submittedVisionFrameIds.containsKey(snap.ref.frameId) &&
                    visionOutCountToday < maxDailyProactiveVisionFrames
            }
            genOk && notSentYet && snap.bytes != null && snap.bytes.isNotEmpty()
        }.take(2)

        val step1ProactiveAttachments = ArrayList<ChatImageAttachment>()
        for (snap in eligibleSnaps) {
            val bytes = snap.bytes ?: continue
            val accepted = synchronized(submittedVisionFrameIds) {
                if (visionOutCountToday < maxDailyProactiveVisionFrames && !submittedVisionFrameIds.containsKey(snap.ref.frameId)) {
                    submittedVisionFrameIds[snap.ref.frameId] = nowMs
                    if (submittedVisionFrameIds.size > 240) {
                        val oldest = submittedVisionFrameIds.keys.firstOrNull()
                        if (oldest != null) submittedVisionFrameIds.remove(oldest)
                    }
                    visionOutCountToday += 1
                    true
                } else {
                    false
                }
            }
            if (accepted) {
                step1ProactiveAttachments.add(
                    ChatImageAttachment(
                        cameraId = snap.ref.cameraId,
                        frameId = snap.ref.frameId,
                        mimeType = "image/jpeg",
                        base64Data = Base64.getEncoder().encodeToString(bytes),
                    ),
                )
            }
        }
        if (step1ProactiveAttachments.isEmpty()) return

        val refPortraits = ArrayList<Pair<String, ChatImageAttachment>>()
        val membersWithPhotos = householdProfile?.members.orEmpty()
            .filter { !it.referencePhotoId.isNullOrBlank() }
            .take(4)
        for (m in membersWithPhotos) {
            val pBytes = runCatching { memberPhotoLookup(m.id) }.getOrNull()?.takeIf { it.isNotEmpty() } ?: continue
            val label = listOf(m.name, m.nickname.takeIf { it.isNotBlank() }?.let { "($it)" }, m.relationTag.takeIf { it.isNotBlank() })
                .filterNotNull()
                .joinToString(" ")
            refPortraits.add(
                label to ChatImageAttachment(
                    cameraId = "member_ref",
                    frameId = "ref_${m.id}",
                    mimeType = "image/jpeg",
                    base64Data = Base64.getEncoder().encodeToString(pBytes),
                ),
            )
        }
        val lastIdx = messages.lastIndex
        if (lastIdx >= 0 && messages[lastIdx].role == ChatRole.USER) {
            val portraitNote = if (refPortraits.isNotEmpty()) {
                "\n（附图前 ${step1ProactiveAttachments.size} 张为本轮现场摄像头画面，后 ${refPortraits.size} 张依次为家庭成员/常客参考照：[${refPortraits.joinToString("、") { it.first }}]，仅用于对照认人；不确定时请标为「未识别访客」，严禁套用前人身份）"
            } else {
                "\n（附图为本轮现场摄像头画面，请据图更新情景认知并判断是否需要动作或静默 NO_OP）"
            }
            messages[lastIdx] = messages[lastIdx].copy(
                content = messages[lastIdx].content + portraitNote,
                images = step1ProactiveAttachments + refPortraits.map { it.second },
            )
        }
    }

    private suspend fun handleUpdateSituationStateTool(
        args: JsonObject,
        expectedHomeScopeId: String,
        world: com.miloco.core.domain.WorldSummaryView,
        nowMs: Long,
        actionsTaken: MutableList<String>,
        primaryRoomHint: String? = null,
        turnState: TurnLoopState? = null,
        allowIdentityWrite: Boolean = true,
    ): String {
        val roomIdRaw = args["roomId"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val resolvedRoomId = roomIdRaw?.let { q ->
            world.topology.rooms.firstOrNull { it.id.equals(q, ignoreCase = true) || it.name.equals(q, ignoreCase = true) }?.id
                ?: primaryRoomHint?.takeIf { hint ->
                    world.topology.rooms.any { it.id == hint && (q.contains(it.name) || q.contains(it.id, ignoreCase = true)) }
                }
                ?: world.topology.rooms.firstOrNull { it.name.isNotBlank() && q.contains(it.name) }?.id
                ?: q
        } ?: primaryRoomHint?.takeIf { hint -> world.topology.rooms.any { it.id == hint } }
        val presentPeople = if (allowIdentityWrite) {
            args["presentPeople"]?.jsonPrimitive?.contentOrNull
                ?.split(Regex("[,，、;；]"))
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
        } else {
            null
        }
        val activitySummary = args["activitySummary"]?.jsonPrimitive?.contentOrNull?.trim()
        val occupancyState = args["occupancyState"]?.jsonPrimitive?.contentOrNull?.trim()?.uppercase()
            ?.takeIf { it in setOf("PRESENT", "RECENTLY_LEFT", "ABSENT", "UNKNOWN") }
        val conversationSummary = args["conversationSummary"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val speakersHint = args["speakersHint"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val ongoingTask = args["ongoingTask"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val clearOngoingTask = args["clearOngoingTask"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val outreachTopicKey = args["outreachTopicKey"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val outreachSummary = args["outreachSummary"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val doNotDisturb = (args["doNotDisturb"] as? JsonPrimitive)?.booleanOrNullCompat()
        if (doNotDisturb != null && world.topology.rooms.none { it.id == resolvedRoomId }) {
            return "INVALID_ARGUMENTS: 请提供要设置免打扰的房间。"
        }
        val doNotDisturbMinutes = if (doNotDisturb == true) {
            when (val minutes = args["doNotDisturbMinutes"]) {
                null, JsonNull -> 120
                is JsonPrimitive -> minutes.intOrNull?.takeIf { it > 0 }
                else -> null
            } ?: return "INVALID_ARGUMENTS: 免打扰时长须为正整数。"
        } else null
        val dndUntilMs = doNotDisturbMinutes?.let { minutes ->
            runCatching { Math.addExact(nowMs, minutes * 60_000L) }.getOrElse {
                return "INVALID_ARGUMENTS: 免打扰时长超出可记录范围。"
            }
        }
        val dndReason = (args["dndReason"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
            ?: activitySummary?.takeIf(String::isNotEmpty)

        val situationDedupKey = listOf(
            resolvedRoomId ?: "home",
            presentPeople?.joinToString(",").orEmpty(),
            activitySummary.orEmpty(),
            occupancyState.orEmpty(),
            conversationSummary.orEmpty(),
            ongoingTask.orEmpty(),
            clearOngoingTask.orEmpty(),
            outreachTopicKey.orEmpty(),
            doNotDisturb,
            doNotDisturbMinutes,
        ).joinToString("|")
        if (turnState != null && situationDedupKey in turnState.updatedSituationRooms) {
            return "ALREADY_UPDATED_IN_THIS_TURN: 房间(${resolvedRoomId ?: "home"})情景认知本轮已更新，请勿重复调用，直接结束或回复住户。"
        }

        val saved = updateLivingSituation(expectedHomeScopeId, nowMs) { cur ->
            val nextRooms = LinkedHashMap(cur.roomSituations)
            if (resolvedRoomId != null) {
                val prev = nextRooms[resolvedRoomId] ?: RoomSituation(
                    roomId = resolvedRoomId,
                    roomName = world.topology.roomName(resolvedRoomId),
                )
                nextRooms[resolvedRoomId] = prev.copy(
                    roomName = world.topology.roomName(resolvedRoomId),
                    presentPeople = presentPeople ?: prev.presentPeople,
                    activitySummary = activitySummary ?: prev.activitySummary,
                    occupancyState = occupancyState ?: prev.occupancyState,
                    updatedAtMs = nowMs,
                    residentDndUntilMs = when (doNotDisturb) {
                        true -> dndUntilMs
                        false -> null
                        null -> prev.residentDndUntilMs
                    },
                    residentDndReason = when (doNotDisturb) {
                        true -> dndReason?.take(120)
                        false -> null
                        null -> prev.residentDndReason
                    },
                )
            }
            val nextNotes = if (conversationSummary != null) {
                (cur.conversationNotes + ConversationNote(
                    timestampMs = nowMs,
                    roomId = resolvedRoomId,
                    speakersHint = speakersHint,
                    summary = conversationSummary.take(180),
                )).takeLast(8)
            } else {
                cur.conversationNotes
            }
            val nextTasks = cur.ongoingTasks.toMutableList()
            if (clearOngoingTask != null) {
                nextTasks.removeAll { it.contains(clearOngoingTask, ignoreCase = true) }
            }
            if (ongoingTask != null && nextTasks.none { it == ongoingTask }) {
                nextTasks.add(ongoingTask.take(100))
            }
            val nextOutreach = if (outreachTopicKey != null) {
                (cur.recentOutreach.filterNot { it.topicKey == outreachTopicKey } + ProactiveOutreachRecord(
                    topicKey = outreachTopicKey,
                    roomId = resolvedRoomId,
                    summary = outreachSummary.ifBlank { outreachTopicKey }.take(120),
                    sentAtMs = nowMs,
                )).takeLast(16)
            } else {
                cur.recentOutreach
            }
            cur.copy(
                roomSituations = nextRooms,
                conversationNotes = nextNotes,
                ongoingTasks = nextTasks.takeLast(8),
                recentOutreach = nextOutreach,
            )
        }
        if (saved == null) {
            return "SITUATION_SKIPPED_HOME_CHANGED: 住宅已切换，跳过旧情景写入"
        }
        turnState?.updatedSituationRooms?.add(situationDedupKey)
        actionsTaken.add("update_situation(${resolvedRoomId ?: "home"})")
        val dndReceipt = when (doNotDisturb) {
            true -> " 已开启 $doNotDisturbMinutes 分钟免打扰。"
            false -> " 已取消免打扰。"
            null -> ""
        }
        return "SITUATION_UPDATED(home=${saved.homeScopeId}, room=${resolvedRoomId ?: "home"}, rooms=${saved.roomSituations.size}, notes=${saved.conversationNotes.size})$dndReceipt"
    }

    suspend fun runManualDreaming(triggerSource: String = "MANUAL_API", nowMs: Long = System.currentTimeMillis()): DreamingReport {
        runCatching { flushPendingAmbientDigests(nowMs = nowMs, forceFlush = true) }
        return dreamingJob.runConsolidationNow(nowMs = nowMs, triggerSource = triggerSource)
    }

    suspend fun resolveDreamingSuggestion(suggestionId: String, action: String): DreamingReport? =
        dreamingJob.resolveSuggestion(suggestionId, action)

    private suspend fun tryHandleSessionSlashCommand(
        rawRequest: String,
        callerRole: MemberRole,
        inputChannel: ButlerInputChannel,
        sourceRoomId: String?,
        nowMs: Long,
    ): EpisodeRecord? {
        val trimmed = rawRequest.trim()
        if (!trimmed.startsWith("/")) return null
        val parts = trimmed.split(Regex("\\s+"))
        val head = parts.first().lowercase()
        val isClear = head in CLEAR_SLASH_COMMANDS
        val isCompact = head in COMPACT_SLASH_COMMANDS
        val isDreaming = head in DREAMING_SLASH_COMMANDS
        if (!isClear && !isCompact && !isDreaming) return null

        val epoch = if (isDreaming) engine.store.getKvRaw("home_epoch") else null
        val epId = "ep_cmd_${UUID.randomUUID().toString().take(8)}"
        val tStart = System.currentTimeMillis()
        val (decision, reply, actionTag) = if (isDreaming && (callerRole != MemberRole.ADMIN || !inputChannel.isAppChat)) {
            Triple(TurnDecision.NO_OP, "仅管理员可在交互对话中整理记忆。", "RBAC_DENIED:slash:/dreaming")
        } else if (isDreaming) {
            runCatching { flushPendingAmbientDigests(nowMs = nowMs, forceFlush = true) }
            val report = dreamingJob.runConsolidationNow(nowMs, "MANUAL_SLASH")
            if (!report.ran) {
                Triple(TurnDecision.NO_OP, report.skipReason.orEmpty(), "session:dreaming(skipped)")
            } else {
                val summary = buildString {
                    append(if (report.usedLlm) "LLM 记忆整理完成。" else "确定性记忆整理完成。")
                    append("已处理 ${report.consumedWorkingCount} 条短期记忆，整合 ${report.mergedCount} 条，")
                    append("晋升 ${report.promotedConfirmedIds.size} 条，淘汰 ${report.demotedOrSupersededIds.size} 条，")
                    appendLine("待审画像建议 ${report.profileSuggestions.count { it.status == "PENDING" }} 条。")
                    append(report.summaryNarrative)
                }
                Triple(TurnDecision.ACTED, summary, "session:dreaming")
            }
        } else if (!callerRole.canApproveIrreversible || inputChannel.isAmbientAudio) {
            Triple(
                TurnDecision.NO_OP,
                "出于安全与权限考虑，仅授权成年住户可在交互对话中执行 $head 会话管理指令。",
                "RBAC_DENIED:slash:$head",
            )
        } else if (isClear) {
            val boundary = EpisodeRecord(
                episodeId = epId, roomId = sourceRoomId, state = EpisodeState.CLOSED, decision = TurnDecision.ACTED,
                triggerEventId = "session:clear", actionsTaken = listOf("session:clear"), userPrompt = "/clear",
                auditSummary = "已开启全新对话：清空当前会话历史、交接简报、情景闲聊脉络、内存语音缓存与本地推理 KV 缓存（长期记忆、家规与提醒已保留）。",
                modelUsed = "system:slash-command", createdAtMs = nowMs, updatedAtMs = nowMs,
            )
            // Direct turns already own the slow lane. Wait for any in-flight FastQA observation
            // before clearing its notes and worker, in the same lock order as normal observations.
            fastQaMutex.withLock {
                situationMutex.withLock {
                    val key = situationKvKey(activeHomeScopeId())
                    withContext(NonCancellable) {
                        engine.clearLiveSessionContext(situationKey = key, boundary = boundary, nowMs = nowMs)
                    }
                }
            }
            return boundary
        } else {
            val arg = parts.getOrNull(1)?.lowercase()
            val keepTail = when {
                arg == "0" || arg == "all" || arg == "全部" -> 0
                arg?.toIntOrNull() != null -> arg.toInt().coerceIn(0, 8)
                else -> 2
            }
            val world = engine.worldSummary()
            val ov = engine.overview(nowMs)
            var releasedAudio = 0
            val outcome = SessionCompactor.forceCompactNow(
                store = engine.store,
                world = world,
                activeWatches = watchRegistry.listActiveWatches(),
                activeCooldowns = ov.activeCooldowns,
                keepTailTurns = keepTail,
                llmBackend = llmBackend,
                audioLookup = compactionAudioLookup(nowMs),
                audioCache = volatileAudioCache,
                onCompacted = { releasedAudio += volatileAudioCache.deleteAudios(it, nowMs) },
                nowMs = nowMs,
                maxLocalContextTokens = localContextTokenLimit(),
            )
            if (outcome == null) {
                Triple(
                    TurnDecision.NO_OP,
                    "本次未压缩旧轮次，释放 0 段语音，未写入 EPISODE_ARCHIVE。可发送 /clear 开启全新会话。",
                    "session:compact(noop)",
                )
            } else {
                val method = when {
                    !outcome.briefing.compactedByLlm -> "确定性提取（降级）"
                    outcome.usedFallback -> "LLM 语义压缩（部分内容使用确定性提取）"
                    else -> "LLM 语义压缩"
                }
                val archive = if (outcome.archiveWritten) "已写入 EPISODE_ARCHIVE" else "无可归档要点，未写入 EPISODE_ARCHIVE"
                Triple(
                    TurnDecision.ACTED,
                    "$method 完成，已压缩 ${outcome.compactedTurns} 轮，保留 ${outcome.remainingTurns} 轮，释放 $releasedAudio 段语音。$archive。",
                    "session:compact(${outcome.compactedTurns}->${outcome.remainingTurns})",
                )
            }
        }
        val record = EpisodeRecord(
            episodeId = epId,
            roomId = sourceRoomId,
            state = EpisodeState.CLOSED,
            decision = decision,
            auditSummary = reply,
            actionsTaken = listOf(actionTag),
            modelUsed = "system:slash-command",
            stepsUsed = 0,
            createdAtMs = nowMs,
            updatedAtMs = nowMs,
            userPrompt = trimmed,
            latencyMs = (System.currentTimeMillis() - tStart).coerceAtLeast(1L),
        )
        if (isDreaming) return engine.store.withStableHousehold {
            if (epoch != engine.store.getKvRaw("home_epoch")) {
                record.copy(decision = TurnDecision.NO_OP, auditSummary = "家庭快照已切换，本次整理已取消。",
                    actionsTaken = listOf("session:dreaming(skipped)"))
            } else record.also { engine.store.saveEpisode(it) }
        }
        engine.store.saveEpisode(record)
        return record
    }

    private suspend fun expandSlashCommandIfNeeded(
        rawPrompt: String,
        world: com.miloco.core.domain.WorldSummaryView,
        householdProfile: HouseholdProfile?,
        callerRole: MemberRole,
        inputChannel: ButlerInputChannel,
    ): String {
        val trimmed = rawPrompt.trim()
        if (!trimmed.startsWith("/")) return rawPrompt
        val parts = trimmed.split(Regex("\\s+"), limit = 2)
        val cmd = parts[0].lowercase()
        val extraNote = parts.getOrNull(1)?.trim().orEmpty()
        if (cmd !in INIT_SLASH_COMMANDS) return rawPrompt
        if (!callerRole.canApproveIrreversible || inputChannel.isAmbientAudio) {
            return "住户尝试执行 $cmd 家庭建档，但当前角色/通道无权修改家庭档案；请礼貌告知需由成年住户在 App 或 Web 对话中执行 /init。"
        }
        val profile = householdProfile ?: HouseholdProfile()
        val roomsList = world.topology.rooms.map { it.name }.filter { it.isNotBlank() }.take(12)
        val cams = world.topology.cameras
        val enabledCams = cams.filter { it.enabled }.map { it.name }
        val disabledCams = cams.filter { !it.enabled }.map { it.name }
        val remindersCount = runCatching { engine.store.listScheduledReminders(onlyEnabled = true).size }.getOrDefault(0)

        val missingItems = buildList {
            if (profile.members.isEmpty()) add("家里常住成员与常来玩的朋友（姓名/昵称/关系/外貌特征）")
            if (profile.dailyRoutines.isBlank()) add("日常作息（饭点、吃药、睡眠免打扰时间）")
            if (profile.deviceProtectionRules.isBlank()) add("绝对不能断电的设备/插座与多键开关备注")
            if (profile.homeLayoutSummary.isBlank() && profile.roomConnections.isEmpty()) add("户型概况与主要房间连通关系")
        }
        val isIncremental = profile.members.isNotEmpty() ||
            profile.dailyRoutines.isNotBlank() ||
            profile.deviceProtectionRules.isNotBlank() ||
            profile.homeLayoutSummary.isNotBlank() ||
            profile.roomConnections.isNotEmpty()
        return buildString {
            appendLine("【住户触发了 $cmd 家庭管家入职/初始化建档引导】")
            if (extraNote.isNotEmpty()) appendLine("住户补充说明：$extraNote")
            if (roomsList.isNotEmpty()) appendLine("已发现房间：${roomsList.joinToString("、")}")
            if (cams.isNotEmpty()) {
                appendLine("摄像头现状：已接入=[${enabledCams.joinToString("、").ifEmpty { "无" }}]；未接入=[${disabledCams.joinToString("、").ifEmpty { "无" }}]")
            }
            appendLine("现有启用定时提醒：$remindersCount 条")
            if (isIncremental) {
                appendLine("当前已有档案（请勿重复询问已知项，仅针对缺失或住户想更新的部分做增量引导）：")
                if (profile.members.isNotEmpty()) {
                    appendLine("- 已登记人物：${profile.members.joinToString("、") { m -> listOf(m.name, m.nickname.takeIf { it.isNotBlank() }?.let { "($it)" }, m.relationTag.takeIf { it.isNotBlank() }).filterNotNull().joinToString(" ") }}")
                }
                if (profile.dailyRoutines.isNotBlank()) appendLine("- 已登记作息：${profile.dailyRoutines}")
                if (profile.deviceProtectionRules.isNotBlank()) appendLine("- 已登记禁断电：${profile.deviceProtectionRules}")
                if (profile.homeLayoutSummary.isNotBlank()) appendLine("- 已登记户型：${profile.homeLayoutSummary}")
            }
            if (missingItems.isNotEmpty()) {
                appendLine("尚待了解项：${missingItems.joinToString("；")}")
            }
            appendLine("请像一位刚到任的体贴真人老管家，用轻松自然的第一人称口吻开启本次 3 分钟建档访谈：")
            appendLine("1. 每次只问 1-2 个简短具体的问题，绝不一次甩出一长串问卷表格；")
            appendLine("2. 若是首次建档，先打个温暖简短的招呼，直接问第一个问题（家里住着哪几位成员、有没有常来玩的朋友，分别怎么称呼和有什么外貌特征；并顺口提一句也可以在「我的 → 家庭档案与常客认识」直接传 1 张参考照帮助看图认人）；")
            appendLine("3. 后续每当住户答完一小段，立刻真实调用 update_household_profile / manage_schedule / pin_directive 落盘，再顺自然地问下一项，全部聊完做一句温馨总结。")
        }.trim()
    }

    private suspend fun handleUpdateHouseholdProfileTool(
        args: JsonObject,
        actionsTaken: MutableList<String>,
    ): String {
        val rawLocCity = args["locationCity"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val rawLocDistrict = args["locationDistrict"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val hasLocationEdit = rawLocCity.isNotEmpty() || rawLocDistrict.isNotEmpty()
        val resolved = if (hasLocationEdit) {
            val city = engine.store.getKv<HouseholdProfile>(KV_HOUSEHOLD_PROFILE)?.locationCity.orEmpty()
            val query = listOf(rawLocCity.ifEmpty { city }, rawLocDistrict).filter { it.isNotBlank() }.joinToString(" ")
            val allowRemote = !engine.worldSummary().egressPolicy.zeroEgress
            runCatching { weatherService.resolveLocation(query, allowRemoteLookup = allowRemote) }.getOrNull()
        } else null
        val changes = ArrayList<String>()
        val nextProfile = engine.store.updateHouseholdProfile { current ->
            var members = current.members
            val memberName = args["addMemberName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (memberName.isNotEmpty()) {
                val nickname = args["addMemberNickname"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val relationTag = args["addMemberRelationTag"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val appearanceNotes = args["addMemberAppearanceNotes"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val bio = args["addMemberBio"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val rawRole = args["addMemberRole"]?.jsonPrimitive?.contentOrNull?.trim()?.uppercase().orEmpty()
                val role = runCatching { MemberRole.valueOf(rawRole) }.getOrDefault(MemberRole.MEMBER)
                val existingIdx = members.indexOfFirst { it.name.equals(memberName, ignoreCase = true) }
                members = if (existingIdx >= 0) {
                    members.mapIndexed { idx, old ->
                        if (idx == existingIdx) {
                            old.copy(
                                nickname = nickname.ifBlank { old.nickname },
                                relationTag = relationTag.ifBlank { old.relationTag },
                                appearanceNotes = appearanceNotes.ifBlank { old.appearanceNotes },
                                role = if (rawRole.isNotBlank()) role else old.role,
                                bio = when {
                                    bio.isBlank() -> old.bio
                                    old.bio.isBlank() -> bio
                                    bio in old.bio -> old.bio
                                    else -> "${old.bio}；$bio"
                                },
                            )
                        } else {
                            old
                        }
                    }
                } else {
                    members + HouseholdMemberProfile(
                        id = "m_${UUID.randomUUID().toString().take(6)}",
                        name = memberName,
                        nickname = nickname,
                        role = role,
                        relationTag = relationTag,
                        appearanceNotes = appearanceNotes,
                        bio = bio,
                    )
                }
                changes.add("成员:$memberName")
            }

            var connections = current.roomConnections
            val fromRoom = args["addRoomFrom"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val toRoom = args["addRoomTo"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (fromRoom.isNotEmpty() && toRoom.isNotEmpty()) {
                val note = args["addRoomConnectionNote"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val exists = connections.any {
                    (it.fromRoom == fromRoom && it.toRoom == toRoom) || (it.fromRoom == toRoom && it.toRoom == fromRoom)
                }
                if (!exists) {
                    connections = connections + RoomConnection(fromRoom, toRoom, note)
                    changes.add("连通:$fromRoom↔$toRoom")
                }
            }

            val roomNotes = LinkedHashMap(current.roomNotes)
            val roomNoteName = args["roomNoteName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val roomNoteText = args["roomNoteText"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (roomNoteName.isNotEmpty() && roomNoteText.isNotEmpty()) {
                roomNotes[roomNoteName] = roomNoteText
                changes.add("房间备注:$roomNoteName")
            }

            fun mergeNote(oldVal: String, key: String, label: String): String {
                val v = args[key]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (v.isEmpty()) return oldVal
                changes.add(label)
                return when {
                    oldVal.isBlank() -> v
                    v in oldVal -> oldVal
                    else -> "$oldVal\n$v"
                }
            }

            var nextLocCity = current.locationCity
            var nextLocDistrict = current.locationDistrict
            var nextLocLat = current.locationLatitude
            var nextLocLon = current.locationLongitude
            var nextLocTz = current.locationTimezone
            if (rawLocCity.isNotEmpty() || rawLocDistrict.isNotEmpty()) {
                nextLocCity = rawLocCity.ifEmpty { resolved?.city ?: current.locationCity }
                nextLocDistrict = rawLocDistrict.ifEmpty { resolved?.district ?: "" }
                nextLocLat = resolved?.latitude
                nextLocLon = resolved?.longitude
                nextLocTz = resolved?.timezone ?: current.locationTimezone
                changes.add("家庭位置:${listOf(nextLocCity, nextLocDistrict).filter { it.isNotBlank() }.joinToString("·")}")
            }

            current.copy(
                members = members,
                homeLayoutSummary = mergeNote(current.homeLayoutSummary, "homeLayoutSummary", "户型概况"),
                roomConnections = connections,
                roomNotes = roomNotes,
                dailyRoutines = mergeNote(current.dailyRoutines, "dailyRoutines", "作息习惯"),
                deviceProtectionRules = mergeNote(current.deviceProtectionRules, "deviceProtectionRules", "禁断电清单"),
                petsAndCareNotes = mergeNote(current.petsAndCareNotes, "petsAndCareNotes", "特殊看护"),
                emergencyContacts = mergeNote(current.emergencyContacts, "emergencyContacts", "紧急联系人"),
                customNotes = mergeNote(current.customNotes, "customNotes", "其他补充"),
                locationCity = nextLocCity,
                locationDistrict = nextLocDistrict,
                locationLatitude = nextLocLat,
                locationLongitude = nextLocLon,
                locationTimezone = nextLocTz,
                locationSource = if (rawLocCity.isNotEmpty() || rawLocDistrict.isNotEmpty()) "manual" else current.locationSource,
            )
        }

        if (changes.isEmpty()) {
            return "NO_CHANGES: 请提供至少一个家庭档案字段（如 addMemberName / locationCity / homeLayoutSummary / addRoomFrom+addRoomTo / dailyRoutines / deviceProtectionRules）"
        }
        if (rawLocCity.isNotEmpty() || rawLocDistrict.isNotEmpty()) {
            // Invalidate previous city's weather immediately so stale weather from an old location never surfaces!
            runCatching { engine.store.deleteKv(WeatherService.KV_HOUSEHOLD_WEATHER) }
            runCatching {
                weatherService.getOrRefreshHomeWeather(
                    store = engine.store,
                    profile = nextProfile,
                    egressPolicy = engine.worldSummary().egressPolicy,
                    forceRefresh = true,
                )
            }
        }
        actionsTaken.add("update_profile(${changes.joinToString(",")})")
        return "HOUSEHOLD_PROFILE_UPDATED: 已合并保存 ${changes.joinToString("、")}"
    }

    private fun inferScheduleKindForCreate(args: JsonObject): ReminderScheduleKind {
        val raw = args["scheduleKind"]?.jsonPrimitive?.contentOrNull?.trim()?.uppercase().orEmpty()
        if (raw.isNotEmpty()) {
            runCatching { return ReminderScheduleKind.valueOf(raw) }
        }
        if (args["delayMinutes"]?.jsonPrimitive?.intOrNull != null) return ReminderScheduleKind.ONE_SHOT
        if (args["intervalMinutes"]?.jsonPrimitive?.intOrNull != null) return ReminderScheduleKind.INTERVAL_MINUTES
        return ReminderScheduleKind.DAILY_TIME
    }

    private suspend fun handleManageScheduleTool(
        args: JsonObject,
        nowMs: Long,
        actionsTaken: MutableList<String>,
    ): String {
        val action = args["action"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase().orEmpty()
        val zone = householdZoneId()
        return when (action) {
            "list" -> {
                val all = engine.store.listScheduledReminders()
                if (all.isEmpty()) {
                    "NO_SCHEDULES: 当前尚未创建任何周期定时提醒"
                } else {
                    all.joinToString("\n") { r ->
                        val st = if (r.enabled) "启用" else "已暂停"
                        "- [${r.reminderId}] ${r.title} (${ReminderScheduleCalculator.formatScheduleLabelZh(r, zone)}, $st): ${r.instruction}"
                    } + "\n（请在回复中逐条列出每条提醒的标题、时间与启用/已暂停状态）"
                }
            }
            "create" -> {
                val rawTitle = args["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val rawInstruction = args["instruction"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (rawTitle.isEmpty() && rawInstruction.isEmpty()) {
                    return "INVALID_ARGUMENTS: 创建提醒需要非空的 title 或 instruction"
                }
                val title = rawTitle.ifEmpty { rawInstruction.take(16) }
                val instruction = rawInstruction.ifEmpty { rawTitle }
                val kind = inferScheduleKindForCreate(args)
                val hour = (args["hour"]?.jsonPrimitive?.intOrNull ?: 22).coerceIn(0, 23)
                val minute = (args["minute"]?.jsonPrimitive?.intOrNull ?: 0).coerceIn(0, 59)
                val intervalMinutes = (args["intervalMinutes"]?.jsonPrimitive?.intOrNull ?: 60).coerceIn(1, 10_080)
                val delayMinutes = (args["delayMinutes"]?.jsonPrimitive?.intOrNull ?: 15).coerceIn(1, 10_080)
                val weekdays = args["weekdays"]?.jsonPrimitive?.contentOrNull
                    ?.split(',', '，', ' ')
                    ?.mapNotNull { it.trim().toIntOrNull() }
                    ?.filter { it in 1..7 }
                    ?.distinct()
                    ?.sorted()
                    .orEmpty()
                val roomId = args["roomId"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

                val draft = ScheduledReminder(
                    reminderId = "rem_${UUID.randomUUID().toString().take(8)}",
                    title = title,
                    instruction = instruction,
                    scheduleKind = kind,
                    hour = hour,
                    minute = minute,
                    weekdays = weekdays,
                    intervalMinutes = intervalMinutes,
                    nextTriggerAtMs = if (kind == ReminderScheduleKind.ONE_SHOT) nowMs + delayMinutes * 60_000L else nowMs,
                    roomId = roomId,
                    enabled = true,
                    createdAtMs = nowMs,
                    updatedAtMs = nowMs,
                )
                val computed = if (kind == ReminderScheduleKind.ONE_SHOT) {
                    draft
                } else {
                    draft.copy(nextTriggerAtMs = ReminderScheduleCalculator.computeNextTriggerMs(draft, nowMs, zone))
                }
                engine.store.saveScheduledReminder(computed)
                actionsTaken.add("schedule_create(${computed.title})")
                "SCHEDULE_CREATED: id=${computed.reminderId}, title=${computed.title}, cycle=${ReminderScheduleCalculator.formatScheduleLabelZh(computed, zone)}"
            }
            "pause", "resume" -> {
                val id = args["reminderId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val titleQuery = args["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val all = engine.store.listScheduledReminders()
                val existing = resolveReminderTarget(all, id, titleQuery)
                    ?: return "NOT_FOUND: 找不到提醒 ${id.ifEmpty { titleQuery }}"
                val enable = action == "resume"
                val updated = existing.copy(
                    enabled = enable,
                    nextTriggerAtMs = if (enable && existing.scheduleKind != ReminderScheduleKind.ONE_SHOT) {
                        ReminderScheduleCalculator.computeNextTriggerMs(existing, nowMs, zone)
                    } else {
                        existing.nextTriggerAtMs
                    },
                    updatedAtMs = nowMs,
                )
                engine.store.saveScheduledReminder(updated)
                actionsTaken.add("schedule_${action}(${updated.title})")
                "SCHEDULE_${action.uppercase()}: id=${updated.reminderId}, enabled=${updated.enabled}"
            }
            "delete" -> {
                val id = args["reminderId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val titleQuery = args["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val all = engine.store.listScheduledReminders()
                val target = resolveReminderTarget(all, id, titleQuery)
                    ?: return "NOT_FOUND: 找不到提醒 ${id.ifEmpty { titleQuery }}"
                val deleted = engine.store.deleteScheduledReminder(target.reminderId)
                if (deleted) {
                    actionsTaken.add("schedule_delete(${target.reminderId})")
                    "SCHEDULE_DELETED: ${target.reminderId} (${target.title})"
                } else {
                    "NOT_FOUND: 找不到提醒 ${target.reminderId}"
                }
            }
            else -> "INVALID_ARGUMENTS: action 必须为 list / create / pause / resume / delete"
        }
    }

    private fun resolveReminderTarget(
        all: List<ScheduledReminder>,
        idOrName: String,
        titleQuery: String,
    ): ScheduledReminder? {
        if (idOrName.isNotEmpty()) {
            all.firstOrNull { it.reminderId == idOrName }?.let { return it }
        }
        val q = titleQuery.ifEmpty { idOrName }.trim()
        if (q.isEmpty()) return null
        val exact = all.filter { it.title.equals(q, ignoreCase = true) }
        if (exact.size == 1) return exact.single()
        val fuzzy = all.filter { it.title.contains(q, ignoreCase = true) || q.contains(it.title, ignoreCase = true) }
        return fuzzy.singleOrNull()
    }

    private suspend fun handleManageSemanticWatchTool(
        args: JsonObject,
        nowMs: Long,
        actionsTaken: MutableList<String>,
        directUserRequest: String? = null,
    ): String {
        val action = args["action"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase().orEmpty()
        return when (action) {
            "list" -> {
                val all = engine.store.listSemanticWatches()
                if (all.isEmpty()) {
                    "NO_SEMANTIC_WATCHES: 当前尚未创建任何视觉/语义看护"
                } else {
                    all.joinToString("\n") { w ->
                        val st = if (w.enabled) "看护中" else "已暂停"
                        "- [${w.watchId}] ${w.title} ($st, 持续 ${w.durationSecs}s/${(w.durationRatio * 100).toInt()}%, 已触发 ${w.triggeredCount} 次): ${w.conditionText}"
                    }
                }
            }
            "create" -> {
                val title = args["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val condition = args["conditionText"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (title.isEmpty() || condition.isEmpty()) {
                    return "INVALID_ARGUMENTS: 创建语义看护需要非空的 title 和 conditionText"
                }
                val req = directUserRequest.orEmpty()
                val explicitWatchOrRemindIntent = Regex("""持续|留意|盯着|看着|监控|监测|看护|提醒|通知|告诉我|叫我|以后|每当|只要""").containsMatchIn(req)
                val numericSensorThreshold = Regex("""(?:温度|湿度|室温|PM2\.?5|CO2|二氧化碳|亮度|光照).{0,8}(?:超过|高于|低于|大于|小于|达到|超标|\d)|(?:超过|高于|低于|大于|小于)\s*\d+(?:\.\d+)?\s*(?:度|℃|°C|%|％)""", RegexOption.IGNORE_CASE)
                    .containsMatchIn("$title $condition")
                if (req.isNotBlank() && !explicitWatchOrRemindIntent && numericSensorThreshold) {
                    return "UNSUPPORTED_WATCH_TYPE: manage_semantic_watch 仅支持语音/视觉事件持续提醒，不支持温湿度数值阈值自动控家。请立即核对本轮实时快照：当前已满足条件就调用 control_device，未满足就直接告知当前读数、不要操作，也不要声称已设置自动规则。"
                }
                val keywords = args["keywords"]?.jsonPrimitive?.contentOrNull
                    ?.split(',', '，', '、', ' ')
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                    ?.distinct()
                    .orEmpty()
                val durationSecs = (args["durationSecs"]?.jsonPrimitive?.intOrNull ?: 30).coerceIn(0, 600)
                val durationRatio = (args["durationRatio"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 0.6f).coerceIn(0.2f, 1.0f)
                val exitDebounceSecs = (args["exitDebounceSecs"]?.jsonPrimitive?.intOrNull ?: 45).coerceIn(5, 3600)
                val tempAutoExpire = args["temporaryAutoExpire"]?.jsonPrimitive?.booleanOrNullCompat() ?: false
                val expiresMins = args["expiresInMinutes"]?.jsonPrimitive?.longOrNull?.takeIf { it > 0L }
                val roomId = args["roomId"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                val cameraId = args["cameraId"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

                val rule = SemanticWatchRule(
                    watchId = "sw_${UUID.randomUUID().toString().take(8)}",
                    title = title,
                    conditionText = condition,
                    roomId = roomId,
                    cameraId = cameraId,
                    keywords = keywords,
                    durationSecs = durationSecs,
                    durationRatio = durationRatio,
                    exitDebounceSecs = exitDebounceSecs,
                    temporaryAutoExpire = tempAutoExpire,
                    expiresAtMs = expiresMins?.let { nowMs + it * 60_000L },
                    enabled = true,
                    createdAtMs = nowMs,
                    updatedAtMs = nowMs,
                )
                engine.store.saveSemanticWatch(rule)
                actionsTaken.add("semantic_watch_create(${rule.title})")
                "SEMANTIC_WATCH_CREATED: id=${rule.watchId}, title=${rule.title}, window=${rule.durationSecs}s@${(rule.durationRatio * 100).toInt()}%"
            }
            "pause", "resume" -> {
                val id = args["watchId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val titleQ = args["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val all = engine.store.listSemanticWatches()
                val existing = all.firstOrNull { it.watchId == id }
                    ?: titleQ.ifEmpty { id }.takeIf { it.isNotEmpty() }?.let { q ->
                        all.filter { it.title.equals(q, ignoreCase = true) || it.title.contains(q, ignoreCase = true) }.singleOrNull()
                    }
                    ?: return "NOT_FOUND: 找不到语义看护 ${id.ifEmpty { titleQ }}"
                val updated = existing.copy(enabled = action == "resume", updatedAtMs = nowMs)
                engine.store.saveSemanticWatch(updated)
                semanticWatchEvaluator.clearStateFor(updated.watchId)
                actionsTaken.add("semantic_watch_${action}(${updated.title})")
                "SEMANTIC_WATCH_${action.uppercase()}: id=${updated.watchId}, enabled=${updated.enabled}"
            }
            "delete" -> {
                val id = args["watchId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val titleQ = args["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val all = engine.store.listSemanticWatches()
                val target = all.firstOrNull { it.watchId == id }
                    ?: titleQ.ifEmpty { id }.takeIf { it.isNotEmpty() }?.let { q ->
                        all.filter { it.title.equals(q, ignoreCase = true) || it.title.contains(q, ignoreCase = true) }.singleOrNull()
                    }
                    ?: return "NOT_FOUND: 找不到语义看护 ${id.ifEmpty { titleQ }}"
                semanticWatchEvaluator.clearStateFor(target.watchId)
                val deleted = engine.store.deleteSemanticWatch(target.watchId)
                if (deleted) {
                    actionsTaken.add("semantic_watch_delete(${target.watchId})")
                    "SEMANTIC_WATCH_DELETED: ${target.watchId} (${target.title})"
                } else {
                    "NOT_FOUND: 找不到语义看护 ${target.watchId}"
                }
            }
            else -> "INVALID_ARGUMENTS: action 必须为 list / create / pause / resume / delete"
        }
    }

    private suspend fun deliverToA2ADelegate(endpoint: String, severity: String, title: String, body: String): Boolean =
        withContext(Dispatchers.IO) {
            val payload = buildJsonObject {
                put("type", "miloco_proactive_notification")
                put("severity", severity)
                put("title", title)
                put("body", body)
            }.toString()
            val req = Request.Builder()
                .url(endpoint)
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            runCatching {
                a2aHttpClient.newCall(req).execute().use { it.isSuccessful }
            }.getOrDefault(false)
        }

    private suspend fun mintSafetyGrantIfEligible(
        priority: TurnPriority,
        packet: FusedContextPacket?,
        deviceId: String,
        property: String,
        value: JsonElement,
    ): KernelSafetyGrant? {
        if (priority != TurnPriority.SAFETY) return null
        val triggerSeq = (packet?.reason as? WakeReason.SafetyAlert)?.triggerSeqs?.firstOrNull() ?: return null
        val dev = engine.worldSummary().rooms.flatMap { it.devices }.firstOrNull { it.id == deviceId } ?: return null
        val prop = property.lowercase()
        val boolVal = (value as? JsonPrimitive)?.booleanOrNullCompat()

        // Whitelisted protective safety actions ONLY (shutting off plugs/stoves, turning on lights/ventilation — NEVER unlocking doors!)
        val isProtective = when (dev.category) {
            DeviceCategory.LOCK -> false
            DeviceCategory.POWER_PLUG -> prop == "on" && boolVal == false
            DeviceCategory.LIGHT -> prop == "on" && boolVal == true
            else -> false
        }
        return if (isProtective) {
            KernelSafetyGrant(verifiedSafetyAlertSeq = triggerSeq, protectiveReason = "已核实硬安防告警避险联动")
        } else {
            null
        }
    }

    private fun isMetaAuditSummaryText(text: String): Boolean {
        val trimmed = text.trim()
        return trimmed.startsWith("已向住户") ||
            trimmed.startsWith("已回复") ||
            trimmed.startsWith("已完成") ||
            trimmed.startsWith("已通过音箱") ||
            trimmed.startsWith("已播报") ||
            trimmed.startsWith("已告知")
    }

    private fun inferDefaultDecision(
        pendingWatch: PendingWatchSpec?,
        awaitingApproval: Boolean,
        escalated: Boolean,
        acted: Boolean,
    ): TurnDecision = when {
        pendingWatch != null -> TurnDecision.WATCHING
        awaitingApproval -> TurnDecision.AWAITING_APPROVAL
        escalated -> TurnDecision.ESCALATED
        acted -> TurnDecision.ACTED
        else -> TurnDecision.NO_OP
    }

    private fun classifyEmergencyCategory(text: String): EmergencyCategory {
        val lower = text.lowercase()
        return when {
            listOf("烟", "火", "焦", "烧", "fire", "smoke").any { it in lower } -> EmergencyCategory.FIRE_OR_SMOKE
            listOf("燃气", "漏水", "煤气", "gas", "water").any { it in lower } -> EmergencyCategory.GAS_OR_WATER
            listOf("陌生人", "闯入", "撬锁", "intrusion").any { it in lower } -> EmergencyCategory.INTRUSION
            listOf("跌倒", "久静", "不动", "老人", "fall", "still").any { it in lower } -> EmergencyCategory.FALL_OR_STILLNESS
            else -> EmergencyCategory.GENERAL_SAFETY
        }
    }

    companion object {
        private const val AMBIENT_LOCK_GUIDANCE = "环境语音无法直接开锁，请打开手机 App 操作。"
        private const val CONFIRMED_DIRECT_WAKE_THRESHOLD = 0.75f
        private val jsonParser = Json { ignoreUnknownKeys = true }
        private val READ_ONLY_TOOL_NAMES = setOf("inspect_camera", "query_world_state", "recall_memory", "get_weather", "search_public_info")

        /**
         * Builds a compact ~30-60 token same-room live device/climate line for FastQA so the gate sees
         * active TV playback, lights, AC, and temperature without re-prefilling whole-home snapshots.
         */
        internal fun buildCompactRoomLiveStateForFastQa(world: WorldSummaryView, roomId: String): String {
            val room = world.rooms.firstOrNull { it.roomId == roomId } ?: return ""
            val roomLabel = world.topology.roomName(roomId)
            val parts = ArrayList<String>()
            for (d in room.devices.sortedBy { it.id }) {
                if (!d.online) continue
                val p = d.properties
                when (d.category) {
                    DeviceCategory.CLIMATE_SENSOR -> {
                        val t = p["temperature"]?.jsonPrimitive?.contentOrNull
                        val h = p["humidity"]?.jsonPrimitive?.contentOrNull
                        val bits = listOfNotNull(t?.let { "${it}°C" }, h?.let { "湿度${it}%" })
                        if (bits.isNotEmpty()) parts.add(bits.joinToString(" "))
                    }
                    DeviceCategory.TELEVISION, DeviceCategory.SPEAKER -> {
                        val on = p["on"]?.jsonPrimitive?.booleanOrNullCompat()
                        val vol = p["volume"]?.jsonPrimitive?.contentOrNull
                        if (on == true) {
                            parts.add("${d.name}=开" + (vol?.let { "(音量$it)" }.orEmpty()))
                        }
                    }
                    DeviceCategory.LIGHT,
                    DeviceCategory.AIR_CONDITIONER,
                    DeviceCategory.CURTAIN,
                    DeviceCategory.KITCHEN_APPLIANCE,
                    DeviceCategory.POWER_PLUG,
                    -> {
                        val on = p["on"]?.jsonPrimitive?.booleanOrNullCompat()
                        if (on != null) {
                            val extra = if (on && d.category == DeviceCategory.AIR_CONDITIONER) {
                                p["target_temp"]?.jsonPrimitive?.contentOrNull?.let { "${it}°C" }.orEmpty()
                            } else ""
                            parts.add("${d.name}=${if (on) "开$extra" else "关"}")
                        }
                    }
                    DeviceCategory.SMOKE_DETECTOR,
                    DeviceCategory.GAS_DETECTOR,
                    DeviceCategory.WATER_LEAK_DETECTOR,
                    -> {
                        val alarm = p["alarm"]?.jsonPrimitive?.booleanOrNullCompat()
                            ?: p["triggered"]?.jsonPrimitive?.booleanOrNullCompat()
                            ?: p["leak"]?.jsonPrimitive?.booleanOrNullCompat()
                        if (alarm == true) parts.add("${d.name}=告警")
                    }
                    else -> Unit
                }
            }
            if (parts.isEmpty()) return ""
            return "${roomLabel}此刻设备状态：${parts.take(6).joinToString("｜")}"
        }

        private fun isExplicitIgnoredText(text: String): Boolean {
            val clean = text.trim().trim('。', '.', '！', '!', ' ', '\n', '\r')
            if (clean.isEmpty()) return false
            if (clean.equals("IGNORED", ignoreCase = true) ||
                clean == "忽略" ||
                clean == "静默忽略" ||
                clean == "已忽略"
            ) {
                return true
            }
            // Also recognize when a small local model emits raw-text `finish_turn(decision="IGNORED")`
            // instead of wrapping it in `<|tool_call>...</tool_call|>`!
            return Regex("""^finish_turn\s*\([^)]*decision\s*[:=]\s*["']?IGNORED["']?[^)]*\)$""", RegexOption.IGNORE_CASE)
                .matches(clean)
        }

        fun parseOptionalExpiryIsoOrEpoch(expiresAt: String?, nowMs: Long = System.currentTimeMillis()): Long? {
            if (expiresAt.isNullOrBlank()) return null
            val trimmed = expiresAt.trim()
            trimmed.toLongOrNull()?.let { raw ->
                return if (raw < 10_000_000_000L) raw * 1_000L else raw
            }
            runCatching { return Instant.parse(trimmed).toEpochMilli() }
            runCatching { return OffsetDateTime.parse(trimmed).toInstant().toEpochMilli() }
            if (trimmed.endsWith("h")) {
                trimmed.removeSuffix("h").toLongOrNull()?.let { return nowMs + it * 3600_000L }
            }
            if (trimmed.endsWith("m")) {
                trimmed.removeSuffix("m").toLongOrNull()?.let { return nowMs + it * 60_000L }
            }
            return null
        }

        private fun parseArgs(rawJson: String): JsonObject =
            runCatching { jsonParser.parseToJsonElement(rawJson).jsonObject }.getOrElse { buildJsonObject {} }

        private fun compactValidJsonArguments(rawJson: String): String {
            val trimmed = rawJson.trim()
            if (trimmed.isEmpty()) return "{}"
            val parsed = runCatching { jsonParser.parseToJsonElement(trimmed).jsonObject }.getOrNull()
                ?: return "{}"
            val full = parsed.toString()
            if (full.length <= 420) return full
            val slimmed = buildJsonObject {
                for ((k, v) in parsed) {
                    if (v is JsonPrimitive && v.isString && v.content.length > 96) {
                        put(k, JsonPrimitive(v.content.take(96) + "…"))
                    } else {
                        put(k, v)
                    }
                }
            }
            return slimmed.toString()
        }

        private fun stringProp(desc: String, enumValues: List<String>? = null): JsonObject = buildJsonObject {
            put("type", "string")
            put("description", desc)
            if (enumValues != null) {
                put("enum", JsonArray(enumValues.map { JsonPrimitive(it) }))
            }
        }

        private fun intProp(desc: String): JsonObject = buildJsonObject {
            put("type", "integer")
            put("description", desc)
        }

        val TOOL_FINISH_TURN = ChatToolSpec(
            name = "finish_turn",
            description = "显式终结本轮管家判断。环境语音确认并非对管家说话时传 decision='IGNORED' 静默退出；全屋平稳无需操作时传 decision='NO_OP'。",
            parametersSchema = buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        put(
                            "decision",
                            stringProp(
                                "本轮终结结论：IGNORED=非对管家说话直接静默忽略；NO_OP=无需操作；ACTED=已执行；WATCHING=挂起追踪；AWAITING_APPROVAL=待核身；ESCALATED=安防告警",
                                listOf("IGNORED", "NO_OP", "ACTED", "WATCHING", "AWAITING_APPROVAL", "ESCALATED"),
                            ),
                        )
                        put("auditSummary", stringProp("可选：用第一人称写一句简洁自然的中文说明结果；decision='IGNORED' 时留空。"))
                    },
                )
                put("required", buildJsonArray { add(JsonPrimitive("decision")) })
            },
        )

        val TOOL_SET_WATCH = ChatToolSpec(
            name = "set_watch",
            description = "零阻塞持久化挂起跨分钟连续事务（如接电话降电视音量后等通话结束恢复、烧水 3 分钟后复查），不占用线程。",
            parametersSchema = buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        put("watchGoal", stringProp("挂起追踪的目标与恢复动作说明"))
                        put("roomId", stringProp("可选：关注的房间 ID"))
                        put("deviceId", stringProp("可选：关注的设备 ID"))
                        put("keyword", stringProp("可选：触发唤醒的事件关键词"))
                        put("checkAfterSecs", intProp("可选：多少秒后定时复查"))
                        put("expiresInSecs", intProp("挂起最大有效秒数（如 1800）"))
                    },
                )
                put("required", buildJsonArray { add(JsonPrimitive("watchGoal")) })
            },
        )

        val TOOL_PIN_DIRECTIVE = ChatToolSpec(
            name = "pin_directive",
            description = "将住户明确要求记住的家规或阶段性家事（如‘记住周末爸妈住客卧’）写入 L1 常驻核心记忆；普通闲聊/顺口提及勿调。",
            parametersSchema = buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        put("note", stringProp("住户明确交代的规矩或阶段性安排"))
                        put("roomId", stringProp("可选房间 ID"))
                        put("expiresAt", stringProp("可选有效期，如 48h / 72h / ISO-8601"))
                    },
                )
                put("required", buildJsonArray { add(JsonPrimitive("note")) })
            },
        )

        val TOOL_PROPOSE_MEMORY = ChatToolSpec(
            name = "propose_memory_candidate",
            description = "将 Agent 自己在运行中观察推测的生活偏好记入 L2 候选观察笔记（CANDIDATE），待夜间 Dreaming 跨天印证后晋升 L1。",
            parametersSchema = buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        put("fact", stringProp("客观描述的偏好候选事实（严禁给未识别访客编造姓名）"))
                        put("roomId", stringProp("可选关联房间 ID"))
                        put("deviceId", stringProp("可选关联设备 ID"))
                    },
                )
                put("required", buildJsonArray { add(JsonPrimitive("fact")) })
            },
        )

        val TOOL_UPDATE_HOUSEHOLD_PROFILE = ChatToolSpec(
            name = "update_household_profile",
            description = "仅在住户明确指令更新或登记长期家庭档案（成员过敏/外貌/关系、户型、房间备注、作息、禁断电、看护、紧急联系人、所在城市）时调用；闲聊自我介绍或告知近期安排直接自然回应即可，无需调用。",
            parametersSchema = buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        put("addMemberName", stringProp("成员姓名"))
                        put("addMemberNickname", stringProp("昵称/称呼"))
                        put("addMemberRelationTag", stringProp("关系标签（主人/家人/常客朋友）"))
                        put("addMemberAppearanceNotes", stringProp("外貌特征，辅助看图认人"))
                        put("addMemberRole", stringProp("角色", listOf("ADMIN", "MEMBER", "CHILD", "GUEST")))
                        put("addMemberBio", stringProp("个人资料/饮食过敏/作息/冷暖偏好（记录某位成员特征须同时填 addMemberName 与 addMemberBio）"))
                        put("homeLayoutSummary", stringProp("户型概况"))
                        put("addRoomFrom", stringProp("连通起点房间"))
                        put("addRoomTo", stringProp("连通终点房间"))
                        put("addRoomConnectionNote", stringProp("连通说明"))
                        put("roomNoteName", stringProp("房间名"))
                        put("roomNoteText", stringProp("房间备注或开关映射"))
                        put("dailyRoutines", stringProp("作息与免打扰时段"))
                        put("deviceProtectionRules", stringProp("禁断电设备清单"))
                        put("petsAndCareNotes", stringProp("宠物/小孩/老人看护"))
                        put("emergencyContacts", stringProp("紧急联系人"))
                        put("locationCity", stringProp("所在城市（如 北京/上海）"))
                        put("locationDistrict", stringProp("所在城区（如 海淀区）"))
                        put("customNotes", stringProp("仅放住户明确要求登记的长期固定家庭说明"))
                    },
                )
            },
        )

        val TOOL_UPDATE_SITUATION_STATE = ChatToolSpec(
            name = "update_situation_state",
            description = "静默更新实时情景认知板（在场人物、房间活动、房间免打扰、闲聊要点、进行中家务或主动关怀冷却）；不触碰设备也不打扰住户。",
            parametersSchema = buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        put("roomId", stringProp("房间 ID 或中文房间名"))
                        put("presentPeople", stringProp("逗号分隔在场人名（不确定标 '未识别访客'）"))
                        put("activitySummary", stringProp("一句话房间活动"))
                        put("doNotDisturb", buildJsonObject {
                            put("type", "boolean")
                            put("description", "设房间免打扰传 true，取消传 false")
                        })
                        put("doNotDisturbMinutes", intProp("免打扰分钟数，默认 120"))
                        put("dndReason", stringProp("免打扰原因"))
                        put("occupancyState", stringProp("在场状态", listOf("PRESENT", "RECENTLY_LEFT", "ABSENT", "UNKNOWN")))
                        put("conversationSummary", stringProp("静默沉淀对话要点或计划"))
                        put("speakersHint", stringProp("说话人线索"))
                        put("ongoingTask", stringProp("新增进行中家务/待办"))
                        put("clearOngoingTask", stringProp("已完成任务关键词"))
                        put("outreachTopicKey", stringProp("主动关怀冷却键如 meal:dinner"))
                        put("outreachSummary", stringProp("主动关怀简述"))
                    },
                )
            },
        )

        val TOOL_MANAGE_SCHEDULE = ChatToolSpec(
            name = "manage_schedule",
            description = "创建、查询、暂停、恢复或删除周期/一次性定时提醒（活跃提醒摘要已在本轮上下文，纯查询无需调用）。",
            parametersSchema = buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        put("action", stringProp("操作", listOf("list", "create", "pause", "resume", "delete")))
                        put("reminderId", stringProp("提醒 ID 或标题"))
                        put("title", stringProp("简短标题（create 必填）"))
                        put("instruction", stringProp("具体提醒内容（create 必填）"))
                        put("scheduleKind", stringProp("周期类型", listOf("DAILY_TIME", "INTERVAL_MINUTES", "ONE_SHOT")))
                        put("hour", intProp("小时 0-23"))
                        put("minute", intProp("分钟 0-59"))
                        put("weekdays", stringProp("ISO 星期 1-7 如 '1,2,3,4,5'，留空每天"))
                        put("intervalMinutes", intProp("间隔分钟"))
                        put("delayMinutes", intProp("一次性延迟分钟"))
                        put("roomId", stringProp("目标房间 ID"))
                    },
                )
                put("required", buildJsonArray { add(JsonPrimitive("action")) })
            },
        )

        val TOOL_MANAGE_SEMANTIC_WATCH = ChatToolSpec(
            name = "manage_semantic_watch",
            description = "创建、查询、暂停、恢复或删除持续监听自然语言/视觉事件的看护规则（活跃看护已在本轮上下文）；禁止用于一次性实时传感器条件控家（如『如果超过X度就开空调』须按本轮快照直接调 control_device 或说明未达标）。",
            parametersSchema = buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        put("action", stringProp("操作", listOf("list", "create", "pause", "resume", "delete")))
                        put("watchId", stringProp("看护 ID"))
                        put("title", stringProp("看护名称"))
                        put("conditionText", stringProp("自然语言看护条件"))
                        put("keywords", stringProp("逗号分隔关键词"))
                        put("roomId", stringProp("限定房间 ID"))
                        put("cameraId", stringProp("限定机位 ID"))
                        put("durationSecs", intProp("滑窗秒数，默认 30"))
                        put(
                            "durationRatio",
                            buildJsonObject {
                                put("type", "number")
                                put("description", "命中比例阈值 0.2-1.0，默认 0.6")
                            },
                        )
                        put("exitDebounceSecs", intProp("退出防抖秒数，默认 45"))
                        put(
                            "temporaryAutoExpire",
                            buildJsonObject {
                                put("type", "boolean")
                                put("description", "一次性触发后自动停用")
                            },
                        )
                        put("expiresInMinutes", intProp("自动过期分钟数"))
                    },
                )
                put("required", buildJsonArray { add(JsonPrimitive("action")) })
            },
        )

        val FINALIZER_ONLY_TOOLS = listOf(TOOL_FINISH_TURN, TOOL_SET_WATCH, TOOL_PROPOSE_MEMORY, TOOL_PIN_DIRECTIVE)

        val FULL_BUTLER_TOOLS = listOf(
            ChatToolSpec(
                name = "inspect_camera",
                description = "查看已启用机位的最新画面。本轮缺少目标画面、需换机位或局部放大时调用（单轮最多 2 次，roiRect=[x,y,w,h]）。",
                parametersSchema = buildJsonObject {
                    put("type", "object")
                    put(
                        "properties",
                        buildJsonObject {
                            put("cameraId", stringProp("相机 ID"))
                            put(
                                "roiRect",
                                buildJsonObject {
                                    put("type", "array")
                                    put("description", "归一化放大区域 [x,y,w,h]")
                                    put("items", buildJsonObject { put("type", "number") })
                                },
                            )
                        },
                    )
                    put("required", buildJsonArray { add(JsonPrimitive("cameraId")) })
                },
            ),
            ChatToolSpec(
                name = "query_world_state",
                description = "仅用于查询过去几分钟的历史事件流水明细，或本轮实时快照中未列出的细分设备属性；快照里已有的温湿度、传感读数与开关状态请直接答复，切勿重复调用。",
                parametersSchema = buildJsonObject {
                    put("type", "object")
                    put(
                        "properties",
                        buildJsonObject {
                            put("roomId", stringProp("房间 ID"))
                            put("recentMinutes", intProp("最近分钟数，默认 5"))
                        },
                    )
                },
            ),
            ChatToolSpec(
                name = "get_weather",
                description = "查询指定城市实时天气、AQI、48h/14d 预报（当前家庭室外天气已在上下文，仅查其他城市如三亚/东京或强刷时调用）。",
                parametersSchema = buildJsonObject {
                    put("type", "object")
                    put(
                        "properties",
                        buildJsonObject {
                            put("city", stringProp("城市名，留空查家庭位置"))
                            put("forceRefresh", stringProp("传 'true' 跳过缓存强刷"))
                        },
                    )
                },
            ),
            ChatToolSpec(
                name = "search_public_info",
                description = "查询公开信息：节气/假日倒计时(calendar)、汇率(fx)、百科(wiki)（今日公历/星期/农历已在上下文首行直接答）。",
                parametersSchema = buildJsonObject {
                    put("type", "object")
                    put(
                        "properties",
                        buildJsonObject {
                            put("query", stringProp("检索关键词"))
                            put("category", stringProp("分类：auto / calendar / fx / wiki"))
                        },
                    )
                    put("required", buildJsonArray { add(JsonPrimitive("query")) })
                },
            ),
            ChatToolSpec(
                name = "recall_memory",
                description = "全文检索家庭历史记忆与归档记录。",
                parametersSchema = buildJsonObject {
                    put("type", "object")
                    put(
                        "properties",
                        buildJsonObject {
                            put("ftsQuery", stringProp("检索关键词"))
                            put("roomId", stringProp("房间过滤"))
                        },
                    )
                    put("required", buildJsonArray { add(JsonPrimitive("ftsQuery")) })
                },
            ),
            ChatToolSpec(
                name = "control_device",
                description = "控制家电属性（内置冷却锁与高危核身拦截）。",
                parametersSchema = buildJsonObject {
                    put("type", "object")
                    put(
                        "properties",
                        buildJsonObject {
                            put("deviceId", stringProp("设备 ID"))
                            put("property", stringProp("属性名如 on/brightness/target_temp/volume/locked；多键全开全关传 on，单路传 switch_1 等；只说开空调严禁传 target_temp，明确报温度时才传（先 on=true 或并发）；上锁(locked=true)直接执行，开锁(locked=false)须待核身"))
                            put(
                                "value",
                                buildJsonObject {
                                    put(
                                        "type",
                                        buildJsonArray {
                                            add(JsonPrimitive("boolean"))
                                            add(JsonPrimitive("number"))
                                            add(JsonPrimitive("string"))
                                        },
                                    )
                                    put("description", "目标值（原生 boolean/number/string）")
                                },
                            )
                            put("reason", stringProp("简短原因"))
                        },
                    )
                    put(
                        "required",
                        buildJsonArray {
                            add(JsonPrimitive("deviceId"))
                            add(JsonPrimitive("property"))
                            add(JsonPrimitive("value"))
                            add(JsonPrimitive("reason"))
                        },
                    )
                },
            ),
            ChatToolSpec(
                name = "trigger_scene",
                description = "执行用户在米家或 Home Assistant 预先配置好的手动一键场景（如各类离家/观影/全屋联动模式，对照 <manual_scenes>）。",
                parametersSchema = buildJsonObject {
                    put("type", "object")
                    put(
                        "properties",
                        buildJsonObject {
                            put("sceneId", stringProp("场景 ID 或中文名（严格对照 <manual_scenes> 原样填，勿翻译英文 ID）"))
                            put("reason", stringProp("简短原因"))
                        },
                    )
                    put("required", buildJsonArray { add(JsonPrimitive("sceneId")) })
                },
            ),
            ChatToolSpec(
                name = "ask_via_speaker",
                description = "通过目标房间在线音箱播报 1 句简短口语（同房可见动作静默办妥不调；跨房/语音纯问答/失败/到点提醒才调 1 次；单轮最多 1 次，睡眠模式拦截）。",
                parametersSchema = buildJsonObject {
                    put("type", "object")
                    put(
                        "properties",
                        buildJsonObject {
                            put("roomId", stringProp("房间 ID 或中文名"))
                            put("shortPrompt", stringProp("播报语（≤45 字）"))
                        },
                    )
                    put("required", buildJsonArray { add(JsonPrimitive("roomId")); add(JsonPrimitive("shortPrompt")) })
                },
            ),
            ChatToolSpec(
                name = "notify_owner",
                description = "发送住户提醒；高度疑似火情/燃气/闯入/跌倒久静时传 severity='INFERRED_EMERGENCY' 进独立复核。",
                parametersSchema = buildJsonObject {
                    put("type", "object")
                    put(
                        "properties",
                        buildJsonObject {
                            put("severity", stringProp("级别", listOf("INFO", "IMPORTANT", "INFERRED_EMERGENCY")))
                            put("title", stringProp("简短标题"))
                            put("body", stringProp("客观说明"))
                        },
                    )
                    put(
                        "required",
                        buildJsonArray {
                            add(JsonPrimitive("severity"))
                            add(JsonPrimitive("title"))
                            add(JsonPrimitive("body"))
                        },
                    )
                },
            ),
            TOOL_PIN_DIRECTIVE,
            TOOL_UPDATE_SITUATION_STATE,
            TOOL_UPDATE_HOUSEHOLD_PROFILE,
            TOOL_MANAGE_SCHEDULE,
            TOOL_MANAGE_SEMANTIC_WATCH,
            TOOL_PROPOSE_MEMORY,
            TOOL_SET_WATCH,
            TOOL_FINISH_TURN,
        )

        private val ADULT_ONLY_TOOL_NAMES = setOf(
            "inspect_camera",
            "pin_directive",
            "update_household_profile",
            "manage_schedule",
            "manage_semantic_watch",
            "trigger_scene",
            "update_situation_state",
        )
        private val LIMITED_ROLE_TOOLS = FULL_BUTLER_TOOLS.filterNot { it.name in ADULT_ONLY_TOOL_NAMES }
        private val LIMITED_ROLE_FINALIZER_TOOLS = FINALIZER_ONLY_TOOLS.filterNot { it.name in ADULT_ONLY_TOOL_NAMES }

        private val SITUATION_OBSERVER_ONLY_TOOLS: List<ChatToolSpec> = listOf(
            TOOL_UPDATE_SITUATION_STATE,
            TOOL_FINISH_TURN,
        )
        private val LIMITED_ROLE_OBSERVER_TOOLS = SITUATION_OBSERVER_ONLY_TOOLS.filterNot { it.name in ADULT_ONLY_TOOL_NAMES }
        private val PASSIVE_OBSERVER_ALLOWED_TOOL_NAMES: Set<String> =
            SITUATION_OBSERVER_ONLY_TOOLS.map { it.name }.toSet()

        private fun normalizeToolControlValue(el: JsonElement): JsonElement {
            val prim = el as? JsonPrimitive ?: return el
            if (!prim.isString) return el
            val s = prim.content.trim()
            return when {
                s.equals("true", ignoreCase = true) -> JsonPrimitive(true)
                s.equals("false", ignoreCase = true) -> JsonPrimitive(false)
                s.toLongOrNull() != null -> JsonPrimitive(s.toLong())
                s.toDoubleOrNull() != null -> JsonPrimitive(s.toDouble())
                else -> el
            }
        }

        const val KV_HOUSEHOLD_PROFILE: String = com.miloco.core.domain.KV_HOUSEHOLD_PROFILE
        private val INIT_SLASH_COMMANDS: Set<String> = setOf("/init", "/initialize", "/初始化", "/建档")
        private val DREAMING_SLASH_COMMANDS = setOf("/dreaming", "/整理记忆", "/做梦")
        private val CLEAR_SLASH_COMMANDS: Set<String> = setOf("/clear", "/reset", "/清空", "/新对话")
        private val COMPACT_SLASH_COMMANDS: Set<String> = setOf("/compact", "/压缩")
        private const val SHORT_DEDUP_WINDOW_MS: Long = 60_000L

        private val LEAKED_TOOL_SYNTAX_REGEX = Regex(
            """(?:call:)?\b(control_device|inspect_camera|manage_schedule|manage_semantic_watch|trigger_scene|pin_directive|update_household_profile)\s*[(\{]""",
        )
        private val UNBACKED_ACTION_PROMISE_PREFIX_REGEX = Regex(
            """(我这就|这就为您|这就帮您|这就去|马上为您|马上帮您|马上执行|立刻执行|这就执行|正在执行|正在为您|正在帮您|现在为您|现在帮您|立刻为您|立刻帮您|我为您|我帮您|我为你|我帮你|我来为您|我来帮您|我已|我已经|我把|我会在.{0,12}(?:帮您|为您)|已为您|已经为您|已帮您|已经帮您|已经把|已把|这就把|马上把|我帮你把|我为你把|我帮您把|我为您把|帮你把|为你把|帮您把|为您把)""",
        )
        private val UNBACKED_ACTION_VERB_REGEX = Regex(
            """(打开|开启|关闭|关掉|关了|开了|开到|调到|调至|调整|调节|设为|设置(?![^\n。！？，,]{0,8}(?:提醒|定时|闹钟|看护|规则|家规|免打扰|日程))|切换|调高|调低|启动|停止|锁好|上锁|落锁|锁上|执行操作|操作设备)""",
        )
        private val UNBACKED_ACK_DONE_REGEX = Regex(
            """(?:好的|行|没问题|收到|明白)[^。！？\n]{0,18}(?:已|已经)(?:打开|开启|关闭|关掉|调到|调至|调好|关好|开好|锁好|上锁|设为|设置(?![^\n。！？，,]{0,8}(?:提醒|定时|闹钟|看护|规则|家规|免打扰|日程)))""",
        )
        private val UNBACKED_PURE_ACK_STUB_REGEX = Regex(
            """^(?:好的|好|明白|收到|嗯)[，,。！!\s]?[^。！？\n]{0,14}(?:我听到了|已收到(?:您的)?(?:指令|消息|信息)?|正在执行)[。！!\s]*$""",
        )
        private val UNBACKED_WRITE_CLAIM_REGEX = Regex(
            """(?:已(?:经)?(?:把|将)?|我已(?:经)?(?:把|将)?|已经|我设置)[^。！？\n]{0,44}(?:(?:记录|添加|保存|存入|录入|写入|更新)(?:下来|[到了在]?(?:家庭|成员|个人){0,3}(?:档案|资料|家规|规则))|(?:了)?(?:一个|一条)?规则)""",
        )
        private val UNBACKED_SEARCH_CLAIM_REGEX = Regex(
            """(正在搜索|正在查询|正在查找|帮您查一下|帮你查一下|帮你找找|帮您找找|请稍等[^。！？\n]{0,12}(?:搜索|查询|查找))""",
        )
        private val UNBACKED_ACTION_EXCLUSION_REGEX = Regex(
            """(刚才|之前|上次|已经开着|已经关着|无需再|无法|未能|没找到|离线|不支持|请您|请问|是否需要|要不要|暂不能|权限|(?:请|需|需要|待)确认|未执行|尚未)""",
        )

        private val EXPLICIT_PROFILE_ARCHIVE_INTENT_REGEX = Regex(
            """(?:档案|建档|资料|登记|备注|备忘|添加成员|新增成员|家庭成员|录入|记住|记一下|记下来|更新|修改|补充)""",
        )
        private val TRANSIENT_TRIP_TEXT_REGEX = Regex(
            """(?:出差|飞往|飞去|航班|车次|高铁|开会|旅游|下周[一二三四五六日天]|明天|后天|本周[一二三四五六日天]|今晚|明晚)""",
        )
        private val PERMANENT_TRAIT_TEXT_REGEX = Regex(
            """(?:过敏|忌口|偏好|习惯|喜欢|作息|不吃|怕冷|怕热|晚睡|早起|睡眠|戴眼镜|老人|小孩|病史|哮喘|糖尿|血压|血型)""",
        )
        private val ASR_CONTROL_VERB_REGEX = Regex("""[开关调设拉升放启停锁]""")
        private val KNOWN_HOME_TARGET_REGEX = Regex(
            """(?:灯|空调|电视|风扇|窗帘|插座|开关|门锁|锁|音箱|音响|净水|扫地|暖气|加湿|净化|热水|音量|亮度|温度|模式|场景|提醒|闹钟|看护|免打扰|全关|全开|摄像头|画面|冷|热|暗|亮|静音|大声|小声|制冷|制热|风速|睡眠|离家|回家|影院|会客|湿度|天气|几度|多少度|几点|有人)""",
        )

        internal fun isAmbiguousAsrControlTranscript(raw: String, world: WorldSummaryView): Boolean {
            val trimmed = raw.trim()
            if (trimmed.length !in 2..24) return false
            if (!ASR_CONTROL_VERB_REGEX.containsMatchIn(trimmed)) return false
            if (KNOWN_HOME_TARGET_REGEX.containsMatchIn(trimmed)) return false
            val matchesDeviceName = world.rooms.asSequence()
                .flatMap { it.devices.asSequence() }
                .any { d -> d.name.isNotBlank() && d.name in trimmed }
            return !matchesDeviceName
        }

        internal fun isUnbackedSearchClaim(rawProse: String): Boolean {
            val trimmed = rawProse.trim()
            return trimmed.isNotEmpty() && trimmed.length <= 120 && UNBACKED_SEARCH_CLAIM_REGEX.containsMatchIn(trimmed)
        }

        internal fun classifyHardwareAlarmCategory(event: PerceptEvent?, summary: String): EmergencyCategory {
            val payloadDev = event?.payload?.get("device_id")?.jsonPrimitive?.contentOrNull.orEmpty()
            val payloadProp = event?.payload?.get("property")?.jsonPrimitive?.contentOrNull.orEmpty()
            val combined = "$payloadDev $payloadProp $summary".lowercase()
            val isGasOrWater = listOf(
                "gas", "water", "leak", "燃气", "天然气", "煤气", "可燃气体", "漏水", "水浸", "溢水", "浸水",
            ).any { it in combined }
            return if (isGasOrWater) EmergencyCategory.GAS_OR_WATER else EmergencyCategory.FIRE_OR_SMOKE
        }

        internal fun isUnbackedPureAckStub(rawProse: String): Boolean {
            val trimmed = rawProse.trim()
            return trimmed.isNotEmpty() && trimmed.length <= 48 && UNBACKED_PURE_ACK_STUB_REGEX.containsMatchIn(trimmed)
        }

        private val UNBACKED_WRITE_EXCLUSION_REGEX = Regex(
            """(刚才|之前|上次|无需再|无法|未能|没找到|不支持|暂不能|权限|(?:请|需|需要|待)确认|未执行|尚未|没有记录|无法记录)""",
        )

        internal fun isUnbackedWriteClaim(rawProse: String): Boolean {
            val trimmed = rawProse.trim()
            if (trimmed.isEmpty() || trimmed.length > 160) return false
            return trimmed.split(Regex("""[。！？!?\n]+""")).any { sentence ->
                val s = sentence.trim()
                s.isNotEmpty() && !UNBACKED_WRITE_EXCLUSION_REGEX.containsMatchIn(s) && UNBACKED_WRITE_CLAIM_REGEX.containsMatchIn(s)
            }
        }

        internal fun isUnbackedActionClaim(rawProse: String): Boolean {
            val trimmed = rawProse.trim()
            if (trimmed.isEmpty()) return false
            if (LEAKED_TOOL_SYNTAX_REGEX.containsMatchIn(trimmed)) return true
            if (trimmed.length > 140) return false
            if (UNBACKED_ACTION_EXCLUSION_REGEX.containsMatchIn(trimmed)) return false
            return UNBACKED_ACK_DONE_REGEX.containsMatchIn(trimmed) ||
                (UNBACKED_ACTION_PROMISE_PREFIX_REGEX.containsMatchIn(trimmed) &&
                    UNBACKED_ACTION_VERB_REGEX.containsMatchIn(trimmed))
        }

        private fun isWithinShortDedupWindow(
            window: ConcurrentHashMap<String, Long>,
            key: String,
            nowMs: Long,
        ): Boolean {
            val prev = window[key] ?: return false
            return (nowMs - prev) in 0L until SHORT_DEDUP_WINDOW_MS
        }

        private fun recordShortDedupWindow(
            window: ConcurrentHashMap<String, Long>,
            key: String,
            nowMs: Long,
        ) {
            if (window.size > 200) {
                window.entries.removeIf { (nowMs - it.value) >= SHORT_DEDUP_WINDOW_MS }
            }
            window[key] = nowMs
        }

        internal fun findExplicitMentionedRooms(
            userRequest: String,
            world: com.miloco.core.domain.WorldSummaryView,
        ): Set<String> {
            val text = userRequest.trim()
            if (text.isEmpty()) return emptySet()
            val lower = text.lowercase()
            val mentioned = LinkedHashSet<String>()
            for (r in world.topology.rooms) {
                val rName = r.name.trim()
                if ((rName.length >= 2 && rName in text) || (r.id.length >= 3 && r.id.lowercase() in lower)) {
                    mentioned.add(r.id)
                }
            }
            // Common Chinese room family aliases (e.g. "卧室" when rooms are named "主卧"/"次卧", "门口" -> "玄关")
            if ("卧室" in text) {
                world.topology.rooms.filter { "卧" in it.name || "bed" in it.id.lowercase() }
                    .forEach { mentioned.add(it.id) }
            }
            if ("门口" in text || "门外" in text || "入户" in text) {
                world.topology.rooms.filter { "玄关" in it.name || "门" in it.name || "entrance" in it.id.lowercase() }
                    .forEach { mentioned.add(it.id) }
            }
            return mentioned
        }

        /**
         * Deterministically resolves up to 2 enabled, non-shuttered cameras for direct-chat on-demand pre-turn vision:
         * 1. Scans ALL topology rooms & cameras (including disabled/shuttered ones!) first; if the user explicitly
         *    named a room/camera, strictly returns ONLY eligible cameras covering that target (returns emptyList if
         *    the named room has no enabled open camera — NEVER falls back to an unrelated room's camera!).
         * 2. Otherwise prefers the camera covering `sourceRoomId`.
         * 3. Otherwise, if the home has exactly 1 enabled open camera, returns it.
         * 4. Otherwise returns emptyList() so System-2 chooses explicitly via `inspect_camera`.
         */
        internal fun resolveTargetCamerasForDirectVision(
            userRequest: String,
            sourceRoomId: String?,
            world: com.miloco.core.domain.WorldSummaryView,
            isCameraShutterClosed: (String) -> Boolean,
        ): List<com.miloco.core.domain.CameraSpec> {
            val text = userRequest.trim()
            val lower = text.lowercase()
            val enabledOpen = world.topology.cameras.filter { it.enabled && !isCameraShutterClosed(it.id) }
            if (enabledOpen.isEmpty()) return emptyList()

            val mentionedRoomIds = findExplicitMentionedRooms(text, world)
            val mentionedCamIds = LinkedHashSet<String>()
            for (c in world.topology.cameras) {
                val cName = c.name.trim()
                val shortCamName = cName
                    .removeSuffix("全景摄像头")
                    .removeSuffix("摄像头")
                    .removeSuffix("全景相机")
                    .removeSuffix("相机")
                    .removeSuffix("全景")
                    .removeSuffix("监控")
                    .trim()
                if ((cName.length >= 2 && cName in text) ||
                    (shortCamName.length >= 2 && shortCamName in text) ||
                    (c.id.length >= 4 && c.id.lowercase() in lower)
                ) {
                    mentionedCamIds.add(c.id)
                }
            }
            if (mentionedRoomIds.isNotEmpty() || mentionedCamIds.isNotEmpty()) {
                val matched = enabledOpen.filter { cam ->
                    cam.id in mentionedCamIds ||
                        cam.primaryRoom in mentionedRoomIds ||
                        cam.visibleRooms.any { it in mentionedRoomIds }
                }
                return matched.take(2)
            }
            // If user explicitly mentions a generic room noun that isn't in topology (e.g. "厨房/卧室/阳台/卫生间"),
            // never silently fall back to attaching an unrelated room's camera!
            val genericUnmappedRoomMentioned = listOf("卧室", "主卧", "次卧", "客卧", "儿童房", "客厅", "书房", "厨房", "阳台", "卫生间", "浴室", "厕所", "餐厅", "玄关", "门口", "车库")
                .any { it in text }
            if (genericUnmappedRoomMentioned) return emptyList()

            if (!sourceRoomId.isNullOrBlank()) {
                val roomMatch = enabledOpen.firstOrNull { it.primaryRoom == sourceRoomId }
                    ?: enabledOpen.firstOrNull { sourceRoomId in it.visibleRooms }
                if (roomMatch != null) return listOf(roomMatch)
            }
            if (enabledOpen.size == 1) return enabledOpen
            return emptyList()
        }
    }
}
