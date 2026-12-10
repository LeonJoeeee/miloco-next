package com.miloco.core.fusion

import com.miloco.core.domain.ActionLedgerEntry
import com.miloco.core.domain.ActionLedgerStatus
import com.miloco.core.domain.ActuationRisk
import com.miloco.core.domain.CommandActor
import com.miloco.core.domain.CommandOutcome
import com.miloco.core.domain.ContextSource
import com.miloco.core.domain.CooldownSummary
import com.miloco.core.domain.DeviceCategory
import com.miloco.core.domain.DeviceCommand
import com.miloco.core.domain.DeviceInfo
import com.miloco.core.domain.DriverAuthHealth
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.EpisodeRecord
import com.miloco.core.domain.FusedContextPacket
import com.miloco.core.domain.GateDecision
import com.miloco.core.domain.GateModel
import com.miloco.core.domain.HomeDriver
import com.miloco.core.domain.HomeScene
import com.miloco.core.domain.HostRunState
import com.miloco.core.domain.KV_LAST_DREAMING_REPORT
import com.miloco.core.domain.LivingSituationState
import com.miloco.core.domain.MemoryEntry
import com.miloco.core.domain.HouseMode
import com.miloco.core.domain.HouseholdRoster
import com.miloco.core.domain.LiveButlerProgress
import com.miloco.core.domain.MediaRef
import com.miloco.core.domain.Member
import com.miloco.core.domain.MilocoException
import com.miloco.core.domain.MockHomeDriver
import com.miloco.core.domain.Modality
import com.miloco.core.domain.OverviewStatus
import com.miloco.core.domain.OverrideRecord
import com.miloco.core.domain.PendingApproval
import com.miloco.core.domain.PerceptEvent
import com.miloco.core.domain.PerceptEventInput
import com.miloco.core.domain.Salience
import com.miloco.core.domain.SchedulerConfig
import com.miloco.core.domain.SpatialTopology
import com.miloco.core.domain.SpeakerSpeakResult
import com.miloco.core.domain.ThermalStage
import com.miloco.core.domain.WakeReason
import com.miloco.core.domain.WorldSummaryView
import com.miloco.core.domain.booleanOrNullCompat
import com.miloco.core.domain.classifyActuationRisk
import com.miloco.core.storage.AmbientAudioRingBuffer
import com.miloco.core.storage.HomeSnapshot
import com.miloco.core.storage.HomeSnapshotPayload
import com.miloco.core.storage.MilocoStore
import com.miloco.core.storage.VolatileSessionAudioCache
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

@Serializable
sealed interface WsEvent {
    val seqHint: Long

    @Serializable
    @SerialName("event_ingested")
    data class EventIngested(val event: PerceptEvent) : WsEvent {
        override val seqHint: Long get() = event.ingestSeq
    }

    @Serializable
    @SerialName("event_annotated")
    data class EventAnnotated(
        val ingestSeq: Long,
        val summary: String,
    ) : WsEvent {
        override val seqHint: Long get() = ingestSeq
    }

    @Serializable
    @SerialName("wake_completed")
    data class WakeCompleted(val packet: FusedContextPacket) : WsEvent {
        override val seqHint: Long get() = packet.toSeq
    }

    @Serializable
    @SerialName("session_cleared")
    data class SessionCleared(val boundaryId: String) : WsEvent {
        override val seqHint: Long get() = 0L
    }

    @Serializable
    @SerialName("override_detected")
    data class OverrideDetected(val record: OverrideRecord, override val seqHint: Long) : WsEvent

    @Serializable
    @SerialName("approval_queued")
    data class ApprovalQueued(val approval: PendingApproval, override val seqHint: Long) : WsEvent

    @Serializable
    @SerialName("device_updated")
    data class DeviceUpdated(
        val deviceId: String,
        val property: String,
        val value: JsonElement,
        override val seqHint: Long,
    ) : WsEvent

    @Serializable
    @SerialName("emergency_alert")
    data class EmergencyAlertDispatched(
        val severity: String,
        val title: String,
        val body: String,
        override val seqHint: Long,
    ) : WsEvent

    @Serializable
    @SerialName("thermal_changed")
    data class ThermalChanged(
        val stage: ThermalStage,
        val tempCelsius: Float,
        override val seqHint: Long,
    ) : WsEvent

    @Serializable
    @SerialName("butler_progress")
    data class ButlerProgress(
        val progress: LiveButlerProgress?,
        val clientRequestId: String? = null,
        override val seqHint: Long,
    ) : WsEvent

    @Serializable
    @SerialName("camera_status")
    data class CameraStatusUpdated(
        val cameraId: String,
        val connected: Boolean,
        val protocol: String = "",
        val codec: String = "",
        val lastFrameAtMs: Long? = null,
        val audioActive: Boolean = false,
        val error: String? = null,
        override val seqHint: Long,
    ) : WsEvent
}

@Serializable
sealed interface SimulationScenario {
    @Serializable
    @SerialName("wifi_arrival")
    data class WifiArrival(val wifiDevice: String = "My-Phone") : SimulationScenario

    @Serializable
    @SerialName("door_unlock_and_back_view")
    data class DoorUnlockAndBackView(val lockKeyId: String = "fp_1") : SimulationScenario

    @Serializable
    @SerialName("temperature_drop")
    data class TemperatureDrop(val roomId: String = "living_room", val newTemp: Double = 19.5) : SimulationScenario

    @Serializable
    @SerialName("co2_rise")
    data class Co2Rise(val roomId: String = "living_room", val newCo2: Double = 1320.0) : SimulationScenario

    @Serializable
    @SerialName("external_hub_smoke_alarm")
    data class ExternalHubSmokeAlarm(val roomId: String = "kitchen") : SimulationScenario

    @Serializable
    @SerialName("external_hub_auto_light")
    data class ExternalHubAutoLight(
        val deviceId: String = "light_entryway",
        val ruleName: String = "推玄关门开玄关灯",
    ) : SimulationScenario

    @Serializable
    @SerialName("late_arriving_asr")
    data class LateArrivingAsr(
        val roomId: String = "living_room",
        val transcript: String = "把客厅空调调到24度",
        val spokenSecondsAgo: Long = 3,
    ) : SimulationScenario

    @Serializable
    @SerialName("butler_light_then_override")
    data class ButlerLightThenOverride(val deviceId: String = "light_living") : SimulationScenario

    @Serializable
    @SerialName("mmwave_static_occupancy")
    data class MmwaveStaticOccupancy(val roomId: String = "living_room", val present: Boolean = true) : SimulationScenario
}

/**
 * Pure Kotlin/JVM headless core engine (`Server`).
 *
 * Single outer `stateMutex` coordinates `WorldBlackboard`, `OverrideDetector`, and dual-cursor
 * trigger state (`gateSeq` vs `butlerSeq`), strictly outer to `MilocoStore`'s internal DB mutex
 * so lock-order inversion is structurally impossible.
 */
class MilocoEngine private constructor(
    val store: MilocoStore,
    private var driver: HomeDriver,
    private var mockDriver: MockHomeDriver?,
    private val blackboard: WorldBlackboard,
    private val overrides: OverrideDetector,
    private var config: SchedulerConfig,
    initialGateSeq: Long,
    initialButlerSeq: Long,
    initialPendingSafety: List<Long>,
    initialPendingUrgent: List<Long>,
    initialTotalWakes: Int,
    initialTotalGateChecks: Int,
    initialLastWakeAtMs: Long?,
    private var adultPinSha256: String?,
    initialPerceptionPaused: Boolean = false,
    initialDisturbanceSensitivity: com.miloco.core.domain.DisturbanceSensitivity = com.miloco.core.domain.DisturbanceSensitivity.BALANCED,
) {
    private val stateMutex = Mutex()
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)
    private val _wsEvents = MutableSharedFlow<WsEvent>(extraBufferCapacity = 256)
    val wsEvents: SharedFlow<WsEvent> = _wsEvents.asSharedFlow()

    private var gateSeq: Long = initialGateSeq
    private var butlerSeq: Long = initialButlerSeq
    private val pendingSafetySeqs = ArrayList<Long>(initialPendingSafety)
    private val pendingUrgentSeqs = ArrayList<Long>(initialPendingUrgent)
    private var totalButlerWakes: Int = initialTotalWakes
    private var totalGateChecks: Int = initialTotalGateChecks
    private var lastWakeAtMs: Long? = initialLastWakeAtMs
    private var isCharging: Boolean = true
    private val contextSources = CopyOnWriteArrayList<ContextSource>()
    private val cameraRemovedListeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val snapshotImportedListeners = CopyOnWriteArrayList<suspend () -> Unit>()
    private val perceptionPausedListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()
    private val sessionAudioCaches = CopyOnWriteArrayList<VolatileSessionAudioCache>()
    private val ambientAudioRingBuffers = CopyOnWriteArrayList<AmbientAudioRingBuffer>()
    private val sessionKvResetters = CopyOnWriteArrayList<suspend () -> Unit>()
    private val lastButlerSceneTriggerAtMs = ConcurrentHashMap<String, Long>()
    private val butlerSceneCooldownMs = 15_000L

    /**
     * Kernel-level Shadow / Read-Only Observation Mode (`--observe-only`):
     * guarantees 100% ZERO physical device actuation, ZERO scene triggers, and ZERO speaker TTS
     * across ALL 4 driver execution paths (`executeDeviceCommand`, `approvePendingAction`,
     * `speakViaRoomSpeakerDetailed`, `executeScene`) while recording intended actions for auditing.
     */
    data class ShadowInterceptedAction(
        val tsMs: Long,
        val kind: String,
        val target: String,
        val detail: String,
        val roomId: String? = null,
    )

    @Volatile
    private var readOnlyObservationMode: Boolean = false

    @Volatile
    private var onShadowIntercepted: ((ShadowInterceptedAction) -> Unit)? = null

    fun setReadOnlyObservationMode(
        enabled: Boolean,
        onIntercepted: ((ShadowInterceptedAction) -> Unit)? = null,
    ) {
        readOnlyObservationMode = enabled
        onShadowIntercepted = onIntercepted
    }

    fun isReadOnlyObservationMode(): Boolean = readOnlyObservationMode

    /**
     * Strictly in-memory ring of recent 16kHz PCM16LE ambient audio segments keyed by `segmentId`.
     * Raw PCM audio is NEVER written to SQLite or disk; entries expire after 90 seconds or bounded capacity.
     */
    private data class InMemoryAudioEntry(
        val segmentId: String,
        val roomId: String?,
        val sourceId: String,
        val triggerKind: AcousticTriggerKind,
        val pcm16LeBytes: ByteArray,
        val durationMs: Long,
        val capturedAtMs: Long,
        val audioNormalized: Boolean = false,
        val capturedLocalOnlyAudio: Boolean = true,
        @Volatile var ingestSeq: Long = 0L,
    )

    private val inMemoryAudioById = ConcurrentHashMap<String, InMemoryAudioEntry>()
    private val inMemoryAudioOrder = java.util.ArrayDeque<String>()

    /**
     * Causal FastQA context bundle spanning `(butlerSeq, latestSeq]` so any preceding silent events 1..5
     * ALWAYS accompany newly arrived event 6 inside a single unified `Gemma 4 E4B` Prefill!
     */
    data class FastQaContextBundle(
        val butlerFromSeq: Long,
        val previousGateSeq: Long,
        val toSeq: Long,
        val houseMode: HouseMode,
        val events: List<PerceptEvent>,
        val keyframeRefs: List<MediaRef>,
        val latestAudioSegmentId: String?,
        val latestAudioPcm16Le: ByteArray?,
        val latestAudioRoomId: String?,
        val latestAudioTriggerKind: AcousticTriggerKind?,
        val hasPhysicalHardAlarm: Boolean,
        val renderedContextText: String,
        val latestAudioSeq: Long? = null,
        val latestAudioCapturedAtMs: Long? = null,
        val latestAudioDurationMs: Long? = null,
        val latestAudioNormalized: Boolean = false,
        val latestAudioCapturedLocalOnly: Boolean = true,
    )

    @Volatile
    private var lastObservedAuthHealthState: com.miloco.core.domain.DriverAuthHealthState =
        com.miloco.core.domain.DriverAuthHealthState.OK

    @Volatile
    private var perceptionPausedFlag: Boolean = initialPerceptionPaused

    private val perceptionGenerationCounter = java.util.concurrent.atomic.AtomicLong(0L)

    @Volatile
    private var cachedThermalStage: ThermalStage = blackboard.thermalStage

    @Volatile
    private var cachedEgressPolicy: EgressPolicy = blackboard.egressPolicy

    @Volatile
    private var disturbanceSensitivityFlag: com.miloco.core.domain.DisturbanceSensitivity = initialDisturbanceSensitivity

    @Volatile
    private var sleepingCameraIdsSnapshot: Set<String> = blackboard.computeSleepingCameraIds()

    fun isPerceptionPaused(): Boolean = perceptionPausedFlag

    fun currentPerceptionGeneration(): Long = perceptionGenerationCounter.get()

    suspend fun saveSilentObservationIfCurrent(
        entry: MemoryEntry, situationKey: String, situation: LivingSituationState,
        expectedEpoch: Long, expectedPerceptionGeneration: Long,
    ): Boolean = stateMutex.withLock {
        if (perceptionPausedFlag || blackboard.homeEpoch != expectedEpoch ||
            currentPerceptionGeneration() != expectedPerceptionGeneration) return@withLock false
        store.saveSilentObservation(entry, situationKey, situation)
        true
    }

    fun currentThermalStage(): ThermalStage = cachedThermalStage

    fun currentEgressPolicy(): EgressPolicy = cachedEgressPolicy

    fun registerPerceptionPausedListener(listener: (Boolean) -> Unit) {
        perceptionPausedListeners.add(listener)
    }

    fun registerSessionAudio(cache: VolatileSessionAudioCache, resetKv: suspend () -> Unit) {
        sessionAudioCaches.addIfAbsent(cache)
        registerSessionKvResetter(resetKv)
    }

    fun registerAmbientAudioRingBuffer(ringBuffer: AmbientAudioRingBuffer) {
        ambientAudioRingBuffers.addIfAbsent(ringBuffer)
    }

    fun registerSessionKvResetter(resetKv: suspend () -> Unit) {
        sessionKvResetters.addIfAbsent(resetKv)
    }

    private fun purgeSessionPcm() {
        clearInMemoryAudio()
        sessionAudioCaches.forEach { it.bumpGenerationAndPurgeAll() }
        ambientAudioRingBuffers.forEach { it.purgeAll() }
    }

    suspend fun clearLiveSessionContext(
        situationKey: String? = null,
        boundary: EpisodeRecord? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): Int {
        val cleared = stateMutex.withLock {
            // Do NOT bump perceptionGenerationCounter here: `/clear` clears chat history and RAM audio clips
            // without pausing live MIoT camera workers (which check perceptionGenerationCounter for proactive vision).
            val count = store.clearLiveSessionContext(situationKey, boundary, nowMs, blackboard.worldSummary().appliances)
            purgeSessionPcm()
            count
        }
        // A native decode can still own the inference mutex. Never wait for it under the engine state lock,
        // and isolate worker disconnects so clearing/importing never aborts subsequent state cleanup.
        sessionKvResetters.forEach { runCatching { it() } }
        if (boundary != null) _wsEvents.tryEmit(WsEvent.SessionCleared(boundary.episodeId))
        return cleared
    }

    fun currentDisturbanceSensitivity(): com.miloco.core.domain.DisturbanceSensitivity = disturbanceSensitivityFlag

    fun isCameraShutterClosed(cameraId: String): Boolean = cameraId in sleepingCameraIdsSnapshot

    @Volatile
    var lastExternalPollAtMs: Long? = null
        private set

    @Volatile
    private var lastContextPollAtMs: Long = 0L

    @Volatile
    var lastExternalPollError: String? = null
        private set

    @Volatile
    var lastDeviceCommandAtMs: Long = 0L
        private set

    fun emitButlerProgressWs(progress: LiveButlerProgress?, clientRequestId: String? = progress?.clientRequestId) {
        _wsEvents.tryEmit(
            WsEvent.ButlerProgress(
                progress = progress,
                clientRequestId = clientRequestId,
                seqHint = 0L,
            ),
        )
    }

    fun emitCameraStatusWs(
        cameraId: String,
        connected: Boolean,
        protocol: String = "",
        codec: String = "",
        lastFrameAtMs: Long? = null,
        audioActive: Boolean = false,
        error: String? = null,
    ) {
        _wsEvents.tryEmit(
            WsEvent.CameraStatusUpdated(
                cameraId = cameraId,
                connected = connected,
                protocol = protocol,
                codec = codec,
                lastFrameAtMs = lastFrameAtMs,
                audioActive = audioActive,
                error = error,
                seqHint = 0L,
            ),
        )
    }

    init {
        if (pendingSafetySeqs.isNotEmpty() || pendingUrgentSeqs.isNotEmpty()) {
            wakeSignal.trySend(Unit)
        }
    }

    companion object {
        private const val MAX_IN_MEMORY_AUDIO_SEGMENTS: Int = 8
        const val IN_MEMORY_AUDIO_TTL_MS: Long = 90_000L
        private val secureRandom = SecureRandom()

        suspend fun createWithMock(
            store: MilocoStore,
            config: SchedulerConfig = SchedulerConfig(),
        ): MilocoEngine {
            val mock = MockHomeDriver()
            return createInternal(store, mock, mock, config)
        }

        suspend fun createWithDriver(
            store: MilocoStore,
            driver: HomeDriver,
            config: SchedulerConfig = SchedulerConfig(),
        ): MilocoEngine = createInternal(store, driver, driver as? MockHomeDriver, config)

        private suspend fun createInternal(
            store: MilocoStore,
            driver: HomeDriver,
            mockDriver: MockHomeDriver?,
            config: SchedulerConfig,
        ): MilocoEngine {
            val nowMs = System.currentTimeMillis()
            val persistedDevices = store.getKv<List<DeviceInfo>>("devices")
            if (mockDriver != null && persistedDevices != null) {
                mockDriver.replaceAll(persistedDevices)
            }
            val authoritativeDevices = if (mockDriver != null && persistedDevices != null) {
                persistedDevices
            } else {
                driver.listDevices()
            }

            val homeEpoch = store.getKvRaw("home_epoch")?.toLongOrNull() ?: 1L
            val hostInstanceId = store.getKv<String>("host_instance_id") ?: "host_${UUID.randomUUID().toString().take(8)}".also {
                store.setKv("host_instance_id", it)
            }
            val hostRunState = store.getKv<HostRunState>("host_run_state") ?: HostRunState.HOME_HOST
            val (storedTopology, storedEgressPolicy) = store.loadTopologyAndEgressPolicy()
            val topology = storedTopology ?: SpatialTopology.defaultDemo()
            val roster = store.getKv<HouseholdRoster>("roster") ?: HouseholdRoster.defaultDemo()
            val persistedMode = store.getKv<HouseMode>("house_mode")
            val houseMode = persistedMode ?: HouseMode.HOME
            val egressPolicy = storedEgressPolicy ?: EgressPolicy()
            val butlerSeq = store.getKvRaw("butler_seq")?.toLongOrNull() ?: 0L
            val gateSeq = maxOf(store.getKvRaw("gate_seq")?.toLongOrNull() ?: 0L, butlerSeq)
            val totalGateChecks = store.getKvRaw("total_gate_checks")?.toIntOrNull() ?: 0
            val savedCooldowns = store.getKv<List<CooldownSummary>>("active_cooldowns").orEmpty()
            val pinHash = store.getKv<String>("adult_pin_sha256")
            val savedPerceptionPaused = store.getKv<Boolean>("perception_paused") ?: false
            val savedSensitivity = store.getKv<com.miloco.core.domain.DisturbanceSensitivity>("disturbance_sensitivity")
                ?: com.miloco.core.domain.DisturbanceSensitivity.BALANCED

            val bb = WorldBlackboard.createUnseeded(
                topology = topology,
                roster = roster,
                devices = authoritativeDevices,
                houseMode = houseMode,
                homeEpoch = homeEpoch,
                hostInstanceId = hostInstanceId,
                hostRunState = hostRunState,
                egressPolicy = egressPolicy,
                nowMs = nowMs,
            )

            // Replay recent events chronologically to rebuild occupancy/telemetry/priors,
            // then re-assert authoritative devices & persisted house_mode so stale events never clobber them!
            val recent = store.listRecentEvents(200).asReversed()
            for (ev in recent) {
                bb.applyEvent(ev)
            }
            bb.syncDevices(authoritativeDevices)
            if (persistedMode != null) {
                bb.houseMode = persistedMode
            }
            bb.seedMissingTelemetry(nowMs)

            // Recover ALL unconsumed SafetyAlert / Urgent triggers across restarts (never truncated by passive heartbeats!)
            val (pendingSafety, pendingUrgent) = store.unconsumedPrioritySeqs(butlerSeq)

            val lastWake = store.listRecentWakes(1).firstOrNull()
            bb.lastWakeMaxEventTimeMs = lastWake?.timeline?.filter { !it.isLookbackContext }?.maxOfOrNull { it.eventTimeMs }
            val totalWakes = store.countWakes()

            val overrides = OverrideDetector().apply {
                restoreCooldowns(savedCooldowns)
            }

            return MilocoEngine(
                store = store,
                driver = driver,
                mockDriver = mockDriver,
                blackboard = bb,
                overrides = overrides,
                config = config,
                initialGateSeq = gateSeq,
                initialButlerSeq = butlerSeq,
                initialPendingSafety = pendingSafety,
                initialPendingUrgent = pendingUrgent,
                initialTotalWakes = totalWakes,
                initialTotalGateChecks = totalGateChecks,
                initialLastWakeAtMs = lastWake?.createdAtMs,
                adultPinSha256 = pinHash,
                initialPerceptionPaused = savedPerceptionPaused,
                initialDisturbanceSensitivity = savedSensitivity,
            )
        }
    }

    /**
     * Spawns the background dual-paced trigger scheduler inside the provided `CoroutineScope`
     * (e.g., `HostForegroundService`'s SupervisorJob scope).
     */
    fun launchScheduler(
        scope: CoroutineScope,
        gateModel: GateModel? = null,
        onWakeReady: (suspend (WakeReason) -> Unit)? = null,
    ): Job = scope.launch {
        val dispatchWake: suspend (WakeReason) -> Unit = onWakeReady ?: { r -> runButlerWakePass(r) }
        while (isActive) {
            val (cfg, stage, runState) = stateMutex.withLock {
                Triple(config, blackboard.thermalStage, blackboard.hostRunState)
            }
            if (runState != HostRunState.HOME_HOST) {
                delay(2_000L)
                continue
            }
            val effectiveTickMs = when (stage) {
                ThermalStage.NORMAL -> cfg.periodicTickSecs.coerceAtLeast(5L) * 1_000L
                ThermalStage.THROTTLED -> maxOf(cfg.periodicTickSecs, 300L) * 1_000L
                ThermalStage.CRITICAL -> maxOf(cfg.periodicTickSecs, 600L) * 1_000L
            }

            val signaled = withTimeoutOrNull(effectiveTickMs) { wakeSignal.receive() }
            if (signaled == null) {
                if (stage != ThermalStage.CRITICAL && !perceptionPausedFlag) {
                    runCatching {
                        if (gateModel != null) {
                            val decision = runGatePass(gateModel)
                            if (decision.shouldWakeButler) {
                                dispatchWake(WakeReason.PeriodicTick)
                            }
                        } else {
                            dispatchWake(WakeReason.PeriodicTick)
                        }
                    }.onFailure { err ->
                        if (err is kotlinx.coroutines.CancellationException && !isActive) throw err
                    }
                }
                continue
            }

            val safetySeqs = stateMutex.withLock { pendingSafetySeqs.toList() }
            if (safetySeqs.isNotEmpty()) {
                runCatching { dispatchWake(WakeReason.SafetyAlert(safetySeqs)) }
                    .onFailure { err -> if (err is kotlinx.coroutines.CancellationException && !isActive) throw err }
                continue
            }
            if (perceptionPausedFlag) {
                // While perception is paused, NEVER wake background LLM on non-safety events (hard safety alarms above always pass!).
                continue
            }

            // Burst coalescing window for non-safety urgent events
            val deadline = System.currentTimeMillis() + cfg.burstMaxWaitMs
            while (isActive) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) break
                val breath = minOf(remaining, cfg.burstCoalesceMs)
                val nextSignal = withTimeoutOrNull(breath) { wakeSignal.receive() }
                if (nextSignal == null) break
                val hasSafety = stateMutex.withLock { pendingSafetySeqs.isNotEmpty() }
                if (hasSafety) break
            }

            val reason = stateMutex.withLock {
                when {
                    pendingSafetySeqs.isNotEmpty() -> WakeReason.SafetyAlert(pendingSafetySeqs.toList())
                    pendingUrgentSeqs.isNotEmpty() -> WakeReason.ImmediateWake(pendingUrgentSeqs.toList())
                    else -> WakeReason.PeriodicTick
                }
            }
            runCatching { dispatchWake(reason) }
                .onFailure { err -> if (err is kotlinx.coroutines.CancellationException && !isActive) throw err }
        }
    }

    /**
     * Fast-lane perception ingestion:
     * - Enforces pre-storage `audioMuted` hard gate;
     * - Drops vision ingestion during `ThermalStage.CRITICAL` (`>42°C`) while preserving IoT & SafetyAlert;
     * - Runs external-hub yield & physical self-echo / manual-override detection;
     * - Appends monotonic `ingestSeq`, updates 0-Token Blackboard, and signals dual-paced scheduler.
     */
    suspend fun ingestEvent(rawInput: PerceptEventInput, expectedPerceptionGeneration: Long? = null): PerceptEvent? {
        return stateMutex.withLock {
            if (expectedPerceptionGeneration != null && currentPerceptionGeneration() != expectedPerceptionGeneration) {
                return@withLock null
            }
            if (expectedPerceptionGeneration != null && rawInput.mediaRef != null) {
                val cameraId = rawInput.mediaRef!!.cameraId
                if (isCameraShutterClosed(cameraId) || blackboard.topology.cameras.none { it.id == cameraId && it.enabled }) {
                    return@withLock null
                }
            }
            if (rawInput.modality == Modality.AUDIO) {
                val explicitCamId = rawInput.payload["camera_id"]?.jsonPrimitive?.contentOrNull
                val muted = if (explicitCamId != null) {
                    // Explicit camera audio source: strictly fail-closed if deleted, disabled, or muted!
                    blackboard.topology.isCameraAudioMuted(explicitCamId, failClosedWhenMissing = true)
                } else {
                    // Standalone non-camera audio source (e.g. speaker ASR): block if it maps to a muted/disabled camera
                    blackboard.topology.isCameraAudioMuted(rawInput.source, failClosedWhenMissing = false)
                }
                if (muted) {
                    throw MilocoException.PrivacyGateRejected("camera/source '${explicitCamId ?: rawInput.source}' audioMuted=true")
                }
            }

            if (blackboard.thermalStage == ThermalStage.CRITICAL && rawInput.modality == Modality.VISION) {
                // Overheat protection (>42°C): pause vision frames while keeping IoT & safety alerts active.
                return@withLock null
            }

            if (perceptionPausedFlag &&
                rawInput.salience != Salience.SAFETY_ALERT &&
                (rawInput.modality == Modality.VISION || rawInput.modality == Modality.AUDIO)
            ) {
                // User explicitly paused perception: silently drop non-safety vision/audio frames (survives reboots!).
                return@withLock null
            }

            var input = rawInput
            val refTimeMs = input.eventTimeMs
            val actorTag = input.payload["actor"]?.jsonPrimitive?.contentOrNull

            // 1. Native Mi Home Central Hub automation yield lock
            if (input.modality == Modality.IOT_STATE && actorTag == "external_hub") {
                val devId = input.payload["device_id"]?.jsonPrimitive?.contentOrNull
                val prop = input.payload["property"]?.jsonPrimitive?.contentOrNull
                if (devId != null && prop != null) {
                    overrides.noteExternalHubActuation(devId, prop, blackboard.houseMode, refTimeMs)
                    store.setKv("active_cooldowns", overrides.listActiveCooldowns(refTimeMs))
                }
            }

            // 2. Physical / MQTT IoT push self-echo & physical manual override detection
            if (
                input.modality == Modality.IOT_STATE &&
                input.source != "butler" &&
                actorTag != "resident" &&
                actorTag != "external_hub"
            ) {
                val devId = input.payload["device_id"]?.jsonPrimitive?.contentOrNull
                val prop = input.payload["property"]?.jsonPrimitive?.contentOrNull
                val value = input.payload["value"]
                if (devId != null && prop != null && value != null) {
                    when (val cls = overrides.classifyUpdate(devId, prop, value, blackboard.houseMode, false, refTimeMs)) {
                        UpdateClassification.SelfEcho -> {
                            mockDriver?.setPropertyDirect(devId, prop, value)
                            blackboard.updateDevicePropertyAt(devId, prop, value, refTimeMs)
                            persistMockDevicesLocked()
                            return@withLock null
                        }
                        is UpdateClassification.HumanOverride -> {
                            val rec = cls.record
                            store.saveOverride(rec)
                            store.setKv("active_cooldowns", overrides.listActiveCooldowns(refTimeMs))
                            mockDriver?.setPropertyDirect(devId, prop, value)
                            blackboard.updateDevicePropertyAt(devId, prop, value, refTimeMs)
                            persistMockDevicesLocked()

                            input = input.copy(
                                modality = Modality.HUMAN_OVERRIDE,
                                salience = Salience.URGENT,
                                summary = "物理人工接管！${rec.deviceId}.${rec.property} 从 ${rec.butlerValue} 变为 ${rec.residentValue}，已立刻退让冷却 30m",
                                payload = buildJsonObject {
                                    put("id", rec.id)
                                    put("deviceId", rec.deviceId)
                                    put("property", rec.property)
                                    put("butlerValue", rec.butlerValue)
                                    put("residentValue", rec.residentValue)
                                },
                            )
                        }
                        UpdateClassification.NormalChange -> Unit
                    }
                }
            }

            val stored = store.appendEvent(input)
            if (mockDriver != null && (stored.modality == Modality.IOT_STATE || stored.modality == Modality.IOT_TELEMETRY)) {
                val devId = stored.payload["device_id"]?.jsonPrimitive?.contentOrNull
                val prop = stored.payload["property"]?.jsonPrimitive?.contentOrNull
                val value = stored.payload["value"]
                if (devId != null && prop != null && value != null) {
                    runCatching { mockDriver?.setPropertyDirect(devId, prop, value) }
                }
            }
            val effects = blackboard.applyEvent(stored)
            if (stored.modality in setOf(Modality.IOT_STATE, Modality.IOT_TELEMETRY, Modality.HUMAN_OVERRIDE)) {
                sleepingCameraIdsSnapshot = blackboard.computeSleepingCameraIds()
                persistMockDevicesLocked()
            }
            _wsEvents.tryEmit(WsEvent.EventIngested(stored))

            if (stored.ingestSeq > butlerSeq) {
                when (stored.salience) {
                    Salience.SAFETY_ALERT -> {
                        pendingSafetySeqs.add(stored.ingestSeq)
                        wakeSignal.trySend(Unit)
                    }
                    Salience.URGENT -> {
                        pendingUrgentSeqs.add(stored.ingestSeq)
                        wakeSignal.trySend(Unit)
                    }
                    Salience.PASSIVE -> Unit
                }
            }

            for ((roomId, alertText) in effects.promotedAlerts) {
                val synthetic = store.appendEvent(
                    PerceptEventInput(
                        eventTimeMs = stored.eventTimeMs,
                        roomId = roomId,
                        modality = Modality.SYSTEM,
                        salience = Salience.URGENT,
                        source = "fusion_promoter",
                        summary = alertText,
                        payload = buildJsonObject { put("promoted_from_seq", stored.ingestSeq) },
                    ),
                )
                _wsEvents.tryEmit(WsEvent.EventIngested(synthetic))
                if (synthetic.ingestSeq > butlerSeq) {
                    pendingUrgentSeqs.add(synthetic.ingestSeq)
                    wakeSignal.trySend(Unit)
                }
            }

            stored
        }
    }

    /**
     * Ingests a gated 16kHz Mono PCM16LE ambient audio segment (from Android `AudioRecord`, Linux host mic,
     * or Web UI `/ws/audio-in`) while keeping raw PCM strictly in volatile RAM (never written to SQLite).
     * Records a lightweight sanitized `Modality.AUDIO` event referencing `audio_segment_id` so the causal
     * `(butlerSeq, latestSeq]` bundle carries events 1..5 + this audio segment directly to `FastQA`.
     */
    suspend fun ingestAmbientAudioSegment(
        roomId: String?,
        sourceId: String,
        segment: AcousticSegment,
        nowMs: Long = segment.capturedAtMs,
    ): PerceptEvent? {
        val generation = currentPerceptionGeneration()
        val segId = "aud_${nowMs}_${UUID.randomUUID().toString().take(6)}"
        val isTransient = segment.triggerKind == AcousticTriggerKind.TRANSIENT_IMPULSE
        val summary = when (segment.triggerKind) {
            AcousticTriggerKind.TRANSIENT_IMPULSE ->
                "房间声学突变/撞击/蜂鸣片段（${segment.durationMs}ms，peakRms=${segment.peakRms.toInt()}，待多模态 FastQA 判别）"
            AcousticTriggerKind.DEBUG_INJECTED ->
                "调试注入环境原声片段（${segment.durationMs}ms，待多模态 FastQA 判别）"
            AcousticTriggerKind.SPEECH_ACTIVITY ->
                "房间环境人声/原声片段（${segment.durationMs}ms，待多模态 FastQA 判别）"
        }
        // Stage volatile PCM in memory BEFORE ingestEvent() fires wakeSignal so a fast scheduler
        // coroutine can never observe the audio event before its in-memory PCM payload is visible.
        if (perceptionPausedFlag) return null
        val droppedEntries = ArrayList<InMemoryAudioEntry>()
        synchronized(inMemoryAudioOrder) {
            if (perceptionPausedFlag || currentPerceptionGeneration() != generation) return null
            pruneExpiredAudioLocked(nowMs, droppedEntries)
            while (inMemoryAudioOrder.size >= MAX_IN_MEMORY_AUDIO_SEGMENTS) {
                val oldest = inMemoryAudioOrder.pollFirst() ?: break
                inMemoryAudioById.remove(oldest)?.let { droppedEntries.add(it) }
            }
            val capturedLocalOnly = !cachedEgressPolicy.canSendAudioAsr
            inMemoryAudioById[segId] = InMemoryAudioEntry(
                segmentId = segId,
                roomId = roomId,
                sourceId = sourceId,
                triggerKind = segment.triggerKind,
                pcm16LeBytes = segment.pcm16LeBytes,
                durationMs = segment.durationMs,
                capturedAtMs = nowMs,
                audioNormalized = segment.audioNormalized,
                capturedLocalOnlyAudio = capturedLocalOnly,
            )
            inMemoryAudioOrder.addLast(segId)
        }
        annotateDroppedAudioEntries(droppedEntries, "等待超时/队列满已过期丢弃")
        val event = ingestEvent(
            PerceptEventInput(
                eventTimeMs = nowMs,
                roomId = roomId,
                modality = Modality.AUDIO,
                salience = Salience.URGENT,
                source = sourceId,
                summary = summary,
                payload = buildJsonObject {
                    put("audio_segment_id", segId)
                    put("duration_ms", segment.durationMs)
                    put("peak_rms", segment.peakRms.toInt())
                    put("trigger_kind", segment.triggerKind.name)
                    put("is_transient_impulse", isTransient)
                    put("in_memory_pcm16k", true)
                },
            ),
            expectedPerceptionGeneration = generation,
        )
        if (event == null) {
            synchronized(inMemoryAudioOrder) {
                inMemoryAudioOrder.remove(segId)
                inMemoryAudioById.remove(segId)
            }
            return null
        }
        inMemoryAudioById[segId]?.ingestSeq = event.ingestSeq
        return event
    }

    private fun pruneExpiredAudioLocked(
        nowMs: Long,
        droppedOut: MutableList<InMemoryAudioEntry>? = null,
    ) {
        val cutoff = nowMs - IN_MEMORY_AUDIO_TTL_MS
        val it = inMemoryAudioOrder.iterator()
        while (it.hasNext()) {
            val id = it.next()
            val entry = inMemoryAudioById[id]
            if (entry == null || entry.capturedAtMs < cutoff) {
                it.remove()
                inMemoryAudioById.remove(id)?.let { droppedOut?.add(it) }
            }
        }
    }

    private suspend fun annotateDroppedAudioEntries(entries: List<InMemoryAudioEntry>, reason: String) {
        for (entry in entries) {
            if (entry.ingestSeq <= 0L) continue
            val prefix = when (entry.triggerKind) {
                AcousticTriggerKind.TRANSIENT_IMPULSE -> "房间声学突变片段"
                AcousticTriggerKind.DEBUG_INJECTED -> "调试注入原声片段"
                AcousticTriggerKind.SPEECH_ACTIVITY -> "房间环境人声片段"
            }
            annotateEventSummary(entry.ingestSeq, "$prefix（${entry.durationMs}ms · $reason）")
        }
    }

    /**
     * Drains all pending volatile PCM segments (e.g. during `ThermalStage.CRITICAL`), annotates their SQLite
     * event summaries cleanly so the EARS stream never stays stuck on "待判别", and returns the highest drained seq.
     */
    suspend fun discardPendingInMemoryAudio(
        reason: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Long? {
        val drained = ArrayList<InMemoryAudioEntry>()
        synchronized(inMemoryAudioOrder) {
            pruneExpiredAudioLocked(nowMs, drained)
            while (inMemoryAudioOrder.isNotEmpty()) {
                val id = inMemoryAudioOrder.pollFirst() ?: break
                inMemoryAudioById.remove(id)?.let { drained.add(it) }
            }
        }
        annotateDroppedAudioEntries(drained, reason)
        return drained.map { it.ingestSeq }.filter { it > 0L }.maxOrNull()
    }

    fun clearInMemoryAudio() {
        synchronized(inMemoryAudioOrder) {
            inMemoryAudioOrder.clear()
            inMemoryAudioById.clear()
        }
    }

    fun peekInMemoryAudio(segmentId: String, nowMs: Long = System.currentTimeMillis()): ByteArray? {
        if (perceptionPausedFlag) return null
        synchronized(inMemoryAudioOrder) {
            pruneExpiredAudioLocked(nowMs)
            return inMemoryAudioById[segmentId]?.pcm16LeBytes
        }
    }

    fun hasPendingInMemoryAudio(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (perceptionPausedFlag) return false
        val cutoff = nowMs - IN_MEMORY_AUDIO_TTL_MS
        synchronized(inMemoryAudioOrder) {
            return inMemoryAudioById.values.any { it.capturedAtMs >= cutoff }
        }
    }

    suspend fun pruneExpiredInMemoryAudioAndAnnotate(nowMs: Long = System.currentTimeMillis()): Int {
        val dropped = ArrayList<InMemoryAudioEntry>()
        synchronized(inMemoryAudioOrder) {
            pruneExpiredAudioLocked(nowMs, dropped)
        }
        if (dropped.isNotEmpty()) {
            annotateDroppedAudioEntries(dropped, "等待超时已过期丢弃")
        }
        return dropped.size
    }

    suspend fun annotateEventSummary(ingestSeq: Long, updatedSummary: String) {
        if (ingestSeq <= 0L || updatedSummary.isBlank()) return
        val ok = runCatching { store.updateEventSummary(ingestSeq, updatedSummary) }.isSuccess
        if (ok) {
            _wsEvents.tryEmit(WsEvent.EventAnnotated(ingestSeq = ingestSeq, summary = updatedSummary))
        }
    }

    fun consumeInMemoryAudio(segmentId: String, nowMs: Long = System.currentTimeMillis()): ByteArray? {
        synchronized(inMemoryAudioOrder) {
            pruneExpiredAudioLocked(nowMs)
            inMemoryAudioOrder.remove(segmentId)
            val entry = inMemoryAudioById.remove(segmentId)
            return if (perceptionPausedFlag) null else entry?.pcm16LeBytes
        }
    }

    /**
     * Prepares the unified causal `FastQA` ContextBundle covering the newest up to 500 events in
     * **`(butlerSeq, latestSeq]`** (using `tailEventsInSeqRange` so silent backlogs >500 never starve new events!),
     * guaranteeing that preceding silent events `1..5` ALWAYS accompany newly arrived event `6` inside one Prefill.
     */
    suspend fun prepareFastQaContextBundle(nowMs: Long = System.currentTimeMillis()): FastQaContextBundle =
        stateMutex.withLock {
            val butlerFrom = butlerSeq
            val prevGate = gateSeq
            val latestSeq = store.latestIngestSeq()
            val unconsumedAll = if (latestSeq > butlerFrom) {
                store.tailEventsInSeqRange(butlerFrom, upToSeqInclusive = latestSeq, limit = 500)
            } else {
                emptyList()
            }

            // FIFO ambient audio queue: process the EARLIEST live non-expired in-memory PCM segment first
            // and cap `toSeq` at its seq if another live audio segment follows it, so back-to-back or
            // multi-room utterances are NEVER skipped or overwritten!
            val droppedExpired = ArrayList<InMemoryAudioEntry>()
            val liveAudioMatches: List<Pair<PerceptEvent, InMemoryAudioEntry>> = if (perceptionPausedFlag) {
                emptyList()
            } else {
                synchronized(inMemoryAudioOrder) {
                    pruneExpiredAudioLocked(nowMs, droppedExpired)
                    unconsumedAll.mapNotNull { ev ->
                        if (ev.modality != Modality.AUDIO) return@mapNotNull null
                        val sid = ev.payload["audio_segment_id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                        val entry = inMemoryAudioById[sid] ?: return@mapNotNull null
                        ev to entry
                    }
                }
            }
            if (droppedExpired.isNotEmpty()) {
                annotateDroppedAudioEntries(droppedExpired, "等待超时已过期丢弃")
            }
            val selectedAudioPair = liveAudioMatches.firstOrNull()
            val hasLaterLiveAudio = liveAudioMatches.size > 1
            val unconsumed = if (selectedAudioPair != null && hasLaterLiveAudio) {
                val cutoffSeq = selectedAudioPair.first.ingestSeq
                unconsumedAll.filter { it.ingestSeq <= cutoffSeq }
            } else {
                unconsumedAll
            }

            val toSeq = unconsumed.lastOrNull()?.ingestSeq ?: butlerFrom
            val keyframeRefs = unconsumed.mapNotNull { it.mediaRef }.takeLast(3)
            val hasHardAlarm = unconsumed.any { it.salience == Salience.SAFETY_ALERT }
            val latestAudioEv = selectedAudioPair?.first
            val segId = latestAudioEv?.payload?.get("audio_segment_id")?.jsonPrimitive?.contentOrNull
            val audioEntry = selectedAudioPair?.second

            val rendered = buildString {
                append("当前家居模式: ").append(blackboard.houseMode.name)
                append(" | 未消费因果窗口: (butlerSeq=").append(butlerFrom).append(", toSeq=").append(toSeq).append("]")
                append(" | 事件数=").append(unconsumed.size).append('\n')
                if (unconsumed.isEmpty()) {
                    append("过去一段时间无新增事件，环境平稳。")
                } else {
                    for (ev in unconsumed.takeLast(12)) {
                        val roomLabel = ev.roomId?.let { blackboard.topology.roomName(it) } ?: "全屋"
                        append("- [seq=").append(ev.ingestSeq)
                            .append(" | ").append(ev.modality.name)
                            .append(" | ").append(roomLabel)
                            .append("] ").append(ev.summary).append('\n')
                    }
                }
            }.trim()

            FastQaContextBundle(
                butlerFromSeq = butlerFrom,
                previousGateSeq = prevGate,
                toSeq = toSeq,
                houseMode = blackboard.houseMode,
                events = unconsumed,
                keyframeRefs = keyframeRefs,
                latestAudioSegmentId = segId,
                latestAudioPcm16Le = audioEntry?.pcm16LeBytes,
                latestAudioRoomId = audioEntry?.roomId ?: latestAudioEv?.roomId,
                latestAudioTriggerKind = audioEntry?.triggerKind,
                hasPhysicalHardAlarm = hasHardAlarm,
                renderedContextText = rendered,
                latestAudioSeq = latestAudioEv?.ingestSeq,
                latestAudioCapturedAtMs = audioEntry?.capturedAtMs ?: latestAudioEv?.eventTimeMs,
                latestAudioDurationMs = audioEntry?.durationMs,
                latestAudioNormalized = audioEntry?.audioNormalized == true,
                latestAudioCapturedLocalOnly = audioEntry?.capturedLocalOnlyAudio ?: true,
            )
        }

    /**
     * Advances ONLY `gateSeq` after a silent FastQA decision (`p_need_react < 0.45`),
     * deliberately leaving `butlerSeq` anchored so events `1..5` remain visible when event `6` arrives!
     */
    suspend fun commitGateOnlyCursor(toSeq: Long) = stateMutex.withLock {
        totalGateChecks += 1
        gateSeq = maxOf(gateSeq, toSeq)
        store.commitGateCursor(gateSeq, totalGateChecks)
        pendingUrgentSeqs.removeAll { it <= toSeq }
        if (pendingUrgentSeqs.isNotEmpty() || pendingSafetySeqs.isNotEmpty()) {
            wakeSignal.trySend(Unit)
        }
    }

    /**
     * Tier 1 local gate check: reads the full causal window `(butlerSeq, latestSeq]` so silent events `1..5`
     * are NEVER hidden from event `6`, and advances ONLY `gateSeq` when `shouldWakeButler == false`!
     * Evaluates `gateModel` OUTSIDE `stateMutex` so cross-process `:inference` socket IPC
     * can never block concurrent `ingestEvent` fast-track `SAFETY_ALERT` hardware alarms.
     */
    suspend fun runGatePass(gateModel: GateModel): GateDecision {
        data class GateSnapshot(val batchMaxSeq: Long, val summary: String, val hasVisualDiff: Boolean)

        val snap = stateMutex.withLock {
            val latestSeq = store.latestIngestSeq()
            val unconsumed = if (latestSeq > butlerSeq) {
                store.tailEventsInSeqRange(butlerSeq, upToSeqInclusive = latestSeq, limit = 500)
            } else {
                emptyList()
            }
            val batchMaxSeq = unconsumed.lastOrNull()?.ingestSeq ?: gateSeq
            val hasVisualDiff = unconsumed.any { it.modality == Modality.VISION }
            val summary = buildString {
                append("mode=${blackboard.houseMode}, events=${unconsumed.size}")
                if (unconsumed.isNotEmpty()) {
                    append(": ")
                    append(unconsumed.takeLast(8).joinToString(" | ") { it.summary })
                }
            }
            GateSnapshot(batchMaxSeq = batchMaxSeq, summary = summary, hasVisualDiff = hasVisualDiff)
        }

        val decision = gateModel.evaluateWake(snap.summary, snap.hasVisualDiff)

        stateMutex.withLock {
            totalGateChecks += 1
            gateSeq = maxOf(gateSeq, snap.batchMaxSeq)
            store.commitGateCursor(gateSeq, totalGateChecks)
        }
        return decision
    }

    /**
     * Tier 2 Butler wake pass with Dual-Interval Causal Lookback:
     * - Interval B `[lookbackStartSeq..butlerSeq]`: read-only 10-minute causal background (`[前序已读铺垫]`)
     * - Interval A `(butlerSeq..toSeq]`: new unconsumed events requiring assessment.
     */
    /**
     * Phase 1 of a Butler wake: builds `FusedContextPacket` WITHOUT advancing `butlerSeq`,
     * so if LLM inference is preempted or throws, unconsumed events are NEVER lost from the continuous session!
     */
    suspend fun prepareButlerWakePacket(
        reason: WakeReason,
        nowMs: Long = System.currentTimeMillis(),
        stopBeforePendingAmbientAudio: Boolean = false,
    ): FusedContextPacket = stateMutex.withLock {
        val butlerFrom = butlerSeq
        val targetMaxSeq = when (reason) {
            is WakeReason.SafetyAlert -> reason.triggerSeqs.maxOrNull() ?: 0L
            is WakeReason.ImmediateWake -> reason.triggerSeqs.maxOrNull() ?: 0L
            WakeReason.PeriodicTick, WakeReason.ManualTick -> 0L
        }
        val requiredSpan = (targetMaxSeq - butlerFrom).coerceAtLeast(0L).toInt()
        val fetchLimit = maxOf(requiredSpan, 500)

        val rawNewEvents = store.eventsInSeqRange(butlerFrom, limit = fetchLimit)
        val newEvents = if (stopBeforePendingAmbientAudio && !perceptionPausedFlag) {
            val firstPendingAudioSeq = synchronized(inMemoryAudioOrder) {
                pruneExpiredAudioLocked(nowMs)
                rawNewEvents.firstOrNull { ev ->
                    ev.modality == Modality.AUDIO &&
                        ev.payload["audio_segment_id"]?.jsonPrimitive?.contentOrNull?.let { inMemoryAudioById.containsKey(it) } == true
                }?.ingestSeq
            }
            if (firstPendingAudioSeq != null) {
                rawNewEvents.filter { it.ingestSeq < firstPendingAudioSeq }
            } else {
                rawNewEvents
            }
        } else {
            rawNewEvents
        }
        val toSeq = newEvents.lastOrNull()?.ingestSeq ?: butlerFrom

        val lookbackStart = store.seqBeforeTime(nowMs - config.lookbackWindowMs, butlerFrom)
        val lookbackEvents = if (lookbackStart < butlerFrom) {
            store.tailEventsInSeqRange(lookbackStart, upToSeqInclusive = butlerFrom, limit = 120)
        } else {
            emptyList()
        }

        val activeCooldowns = overrides.listActiveCooldowns(nowMs)
        blackboard.composePacket(
            lookbackEvents = lookbackEvents,
            newEvents = newEvents,
            reason = reason,
            lookbackFromSeq = lookbackStart,
            butlerFromSeq = butlerFrom,
            toSeq = toSeq,
            activeCooldowns = activeCooldowns,
            nowMs = nowMs,
        )
    }

    /**
     * Phase 2 of a Butler wake: atomically commits `butlerSeq` and `gateSeq` ONLY after the turn finishes!
     */
    suspend fun commitButlerWakePacket(
        packet: FusedContextPacket,
        nowMs: Long = System.currentTimeMillis(),
    ) = stateMutex.withLock {
        val toSeq = maxOf(butlerSeq, packet.toSeq)
        val latestSeq = store.latestIngestSeq()
        gateSeq = maxOf(gateSeq, toSeq)
        store.commitButlerWakeAndCursors(packet.copy(toSeq = toSeq), gateSeq)
        butlerSeq = toSeq
        lastWakeAtMs = nowMs
        totalButlerWakes += 1

        pendingSafetySeqs.removeAll { it <= toSeq }
        pendingUrgentSeqs.removeAll { it <= toSeq }
        if (pendingSafetySeqs.isNotEmpty() || pendingUrgentSeqs.isNotEmpty() || toSeq < latestSeq) {
            wakeSignal.trySend(Unit)
        }

        _wsEvents.tryEmit(WsEvent.WakeCompleted(packet))
    }

    /**
     * Commits `butlerSeq` and `gateSeq` strictly up to `upToSeqInclusive` (never swallowing
     * newer events that arrived concurrently while FastQA / local decoding was in flight!).
     */
    suspend fun commitButlerCursorUpTo(
        upToSeqInclusive: Long,
        reason: WakeReason,
        nowMs: Long = System.currentTimeMillis(),
    ) = stateMutex.withLock {
        val butlerFrom = butlerSeq
        val boundedTo = maxOf(butlerFrom, upToSeqInclusive)
        val latestSeq = store.latestIngestSeq()
        val consumedEvents = if (boundedTo > butlerFrom) {
            store.tailEventsInSeqRange(butlerFrom, upToSeqInclusive = boundedTo, limit = 100)
        } else {
            emptyList()
        }
        val packet = blackboard.composePacket(
            lookbackEvents = emptyList(),
            newEvents = consumedEvents,
            reason = reason,
            lookbackFromSeq = butlerFrom,
            butlerFromSeq = butlerFrom,
            toSeq = boundedTo,
            activeCooldowns = overrides.listActiveCooldowns(nowMs),
            nowMs = nowMs,
        )
        gateSeq = maxOf(gateSeq, boundedTo)
        store.commitButlerWakeAndCursors(packet, gateSeq)
        butlerSeq = boundedTo
        lastWakeAtMs = nowMs
        totalButlerWakes += 1

        pendingSafetySeqs.removeAll { it <= boundedTo }
        pendingUrgentSeqs.removeAll { it <= boundedTo }
        if (pendingSafetySeqs.isNotEmpty() || pendingUrgentSeqs.isNotEmpty() || boundedTo < latestSeq) {
            wakeSignal.trySend(Unit)
        }
        _wsEvents.tryEmit(WsEvent.WakeCompleted(packet))
    }

    suspend fun runButlerWakePass(
        reason: WakeReason,
        nowMs: Long = System.currentTimeMillis(),
    ): FusedContextPacket {
        val packet = prepareButlerWakePacket(reason, nowMs)
        commitButlerWakePacket(packet, nowMs)
        return packet
    }

    suspend fun emitEmergencyAlertWs(severity: String, title: String, body: String) {
        val seq = store.latestIngestSeq()
        _wsEvents.tryEmit(WsEvent.EmergencyAlertDispatched(severity, title, body, seq))
    }

    /**
     * Executes a device actuation through all 4 deterministic kernel stages:
     * 1. Cooldown check (only kernel-verified `KernelSafetyGrant` can exempt comfort cooldowns)
     * 2. Staleness check (`wakeToSeq` freshness) + `baseButlerSeq`-anchored two-phase `action_ledger` idempotency
     * 3. Fail-Closed `ActuationGuard` (queues non-blocking `PendingApproval` when adult verification is absent)
     * 4. Pre-flight `InFlightButlerAction` + `IN_FLIGHT` ledger write BEFORE driver call.
     */
    suspend fun executeDeviceCommand(
        command: DeviceCommand,
        adultAuthVerified: Boolean = false,
        adultPin: String? = null,
        wakeToSeq: Long? = null,
        baseButlerSeq: Long? = null,
        kernelSafetyGrant: KernelSafetyGrant? = null,
        directUserOverride: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): CommandOutcome {
        return stateMutex.withLock {
            if (blackboard.hostRunState != HostRunState.HOME_HOST) {
                throw MilocoException.HostStandbyRestricted(blackboard.hostRunState)
            }

            val device = driver.getDevice(command.deviceId)
                ?: throw MilocoException.DeviceNotFound(command.deviceId)
            val houseMode = blackboard.houseMode
            val baseSeq = baseButlerSeq ?: butlerSeq
            val targetKey = "${command.deviceId}.${command.property}"
            // For autonomous wakes, anchor idempotency to `baseSeq`; for explicit direct chat turns, salt the
            // ledger key by the turn's episodeId so duplicate calls WITHIN one turn still deduplicate while
            // consecutive direct turns in a quiet home always reach the physical switch!
            val butlerActor = command.actor as? CommandActor.Butler
            val ledgerTargetKey = if (directUserOverride && butlerActor != null) {
                "$targetKey@${butlerActor.episodeId}"
            } else {
                targetKey
            }

            val expandedProps: List<String> = if (command.property == "on") {
                val gangs = device.writableProperties.filter { it.startsWith("switch_") }.sorted()
                if (gangs.size >= 2) listOf("on") + gangs else listOf("on")
            } else {
                listOf(command.property)
            }

            // Stage 1: Cooldown lock (zero LLM self-exemption for autonomous wakes; exempt ONLY on kernelSafetyGrant
            // or an explicit authenticated adult direct-chat request; NEVER bypasses Stage 3 Irreversible approvals!)
            if (command.actor is CommandActor.Butler && kernelSafetyGrant == null && !directUserOverride) {
                for (propToCheck in expandedProps) {
                    overrides.activeCooldown(command.deviceId, propToCheck, houseMode, nowMs)?.let { cd ->
                        throw MilocoException.OverrideCooldownActive(command.deviceId, propToCheck, cd.untilMs)
                    }
                }
            }

            // Stage 2: Thinking-window staleness guard + two-phase action_ledger idempotency
            if (command.actor is CommandActor.Butler) {
                if (wakeToSeq != null) {
                    val concurrentEvents = store.eventsInSeqRange(wakeToSeq, limit = 200)
                    val touchedDuringThinking = concurrentEvents.any { ev ->
                        val sameDev = ev.payload["device_id"]?.jsonPrimitive?.contentOrNull == command.deviceId ||
                            ev.payload["deviceId"]?.jsonPrimitive?.contentOrNull == command.deviceId
                        sameDev && ev.source != "butler" && (ev.modality == Modality.IOT_STATE || ev.modality == Modality.HUMAN_OVERRIDE)
                    }
                    if (touchedDuringThinking) {
                        throw MilocoException.OverrideCooldownActive(command.deviceId, command.property, nowMs + 60_000L)
                    }
                }

                val existingLedger = store.getActionLedger(baseSeq, "control_device", ledgerTargetKey)
                if (existingLedger != null && existingLedger.targetValue == command.value) {
                    val allPropsConverged = expandedProps.all { p -> device.properties[p] == command.value }
                    if (existingLedger.status == ActionLedgerStatus.SUCCEEDED || allPropsConverged) {
                        return@withLock CommandOutcome.Executed(
                            com.miloco.core.domain.CommandReceipt(
                                deviceId = command.deviceId,
                                property = command.property,
                                previousValue = device.properties[command.property],
                                newValue = command.value,
                                risk = ActuationRisk.SAFE,
                                executedAtMs = existingLedger.updatedAtMs,
                            ),
                        )
                    }
                }
            }

            // Stage 3: Fail-Closed ActuationGuard & adult authentication check
            val risk = maxOf(
                classifyActuationRisk(device.category, command.property, command.value),
                driver.classifyCommandRisk(device, command),
            )
            if (risk == ActuationRisk.IRREVERSIBLE) {
                val configuredPin = adultPinSha256
                val pinMatched = configuredPin != null && adultPin != null && MilocoStore.sha256Hex(adultPin) == configuredPin
                val verifiedAdultResident = command.humanApproved &&
                    (adultAuthVerified || pinMatched) &&
                    when (val actor = command.actor) {
                        is CommandActor.Resident ->
                            blackboard.roster.findMember(actor.memberId)?.role?.canApproveIrreversible == true
                        is CommandActor.Butler -> false
                    }

                if (!verifiedAdultResident) {
                    // If a Resident explicitly attempted an unauthorized/unverified unlock (e.g. Child/Guest or false flag),
                    // reject immediately for clear RBAC audit; if Butler requested it or dashboard awaits PIN,
                    // queue a 120s PendingApproval card when requested via Butler or queueable flow!
                    if (command.actor is CommandActor.Resident && !command.humanApproved) {
                        val approval = queuePendingApprovalLocked(device, command, nowMs)
                        return@withLock CommandOutcome.QueuedForApproval(approval)
                    }
                    if (command.actor is CommandActor.Butler) {
                        val approval = queuePendingApprovalLocked(device, command, nowMs)
                        return@withLock CommandOutcome.QueuedForApproval(approval)
                    }
                    throw MilocoException.IrreversibleApprovalRequired(
                        deviceId = command.deviceId,
                        property = command.property,
                        detail = "角色权限不足或未完成成年住户 PIN/生物核身",
                    )
                }
            }

            // Stage 4: Pre-register InFlightButlerAction & IN_FLIGHT ledger BEFORE calling HomeDriver!
            val actionId = "act_${nowMs}_${UUID.randomUUID().toString().take(6)}"
            val registeredProps = ArrayList<Pair<String, String>>()
            if (command.actor is CommandActor.Butler) {
                for (propToTrack in expandedProps) {
                    val trackedActionId = if (propToTrack == command.property) actionId else "${actionId}_$propToTrack"
                    overrides.preRegisterInFlightButlerAction(
                        ButlerActionRecord(
                            actionId = trackedActionId,
                            episodeId = (command.actor as CommandActor.Butler).episodeId,
                            deviceId = command.deviceId,
                            roomId = device.roomId,
                            property = propToTrack,
                            expectedValue = command.value,
                            issuedAtMs = nowMs,
                            houseMode = houseMode,
                        ),
                    )
                    registeredProps.add(propToTrack to trackedActionId)
                }
                store.upsertActionLedger(
                    ActionLedgerEntry(
                        baseButlerSeq = baseSeq,
                        actionKind = "control_device",
                        targetKey = ledgerTargetKey,
                        targetValue = command.value,
                        status = ActionLedgerStatus.IN_FLIGHT,
                        updatedAtMs = nowMs,
                    ),
                )
            }

            if (readOnlyObservationMode) {
                if (command.actor is CommandActor.Butler) {
                    for ((propToTrack, trackedActionId) in registeredProps) {
                        overrides.rollbackFailedInFlightButlerAction(command.deviceId, propToTrack, trackedActionId)
                    }
                }
                runCatching {
                    onShadowIntercepted?.invoke(
                        ShadowInterceptedAction(
                            tsMs = nowMs,
                            kind = "device_command",
                            target = "${device.id}.${command.property}",
                            detail = "name=${device.name} value=${command.value} actor=${command.actor} reason=${command.reason}",
                            roomId = device.roomId,
                        ),
                    )
                }
                return@withLock CommandOutcome.Executed(
                    com.miloco.core.domain.CommandReceipt(
                        deviceId = command.deviceId,
                        property = command.property,
                        previousValue = device.properties[command.property],
                        newValue = command.value,
                        risk = risk,
                        executedAtMs = nowMs,
                    ),
                )
            }
            val rawReceipt = try {
                driver.executeRaw(command, nowMs).copy(risk = risk)
            } catch (t: Throwable) {
                if (command.actor is CommandActor.Butler) {
                    for ((propToTrack, trackedActionId) in registeredProps) {
                        overrides.rollbackFailedInFlightButlerAction(command.deviceId, propToTrack, trackedActionId)
                    }
                }
                throw t
            }

            if (command.actor is CommandActor.Butler) {
                store.upsertActionLedger(
                    ActionLedgerEntry(
                        baseButlerSeq = baseSeq,
                        actionKind = "control_device",
                        targetKey = ledgerTargetKey,
                        targetValue = command.value,
                        status = ActionLedgerStatus.SUCCEEDED,
                        updatedAtMs = nowMs,
                    ),
                )
            }

            blackboard.updateDevicePropertyAt(command.deviceId, command.property, command.value, nowMs)
            lastDeviceCommandAtMs = nowMs
            sleepingCameraIdsSnapshot = blackboard.computeSleepingCameraIds()
            persistMockDevicesLocked()
            val seqNow = store.latestIngestSeq()
            _wsEvents.tryEmit(WsEvent.DeviceUpdated(command.deviceId, command.property, command.value, seqNow))

            recordPostCommandEventLocked(command, device.roomId, houseMode, nowMs)
            CommandOutcome.Executed(rawReceipt)
        }
    }

    /**
     * Confirms a queued `PendingApproval` card after adult PIN (on shared dashboard) or
     * personal phone `BiometricPrompt` verification, re-checking `expectedPreState` freshness!
     */
    suspend fun confirmPendingApproval(
        token: String,
        approvingMemberId: String,
        adultPin: String? = null,
        personalBiometricVerified: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): CommandOutcome {
        return stateMutex.withLock {
            if (blackboard.hostRunState != HostRunState.HOME_HOST) {
                throw MilocoException.HostStandbyRestricted(blackboard.hostRunState)
            }
            val active = store.listActiveApprovals(nowMs)
            val approval = active.firstOrNull { it.token == token }
                ?: throw MilocoException.StaleApproval("审批令牌不存在或已超过 120s 有效期")

            val member = blackboard.roster.findMember(approvingMemberId)
            if (member == null || !member.role.canApproveIrreversible) {
                throw MilocoException.IrreversibleApprovalRequired(
                    approval.deviceId,
                    approval.property,
                    "仅管理员或成年家庭成员可批准高危操作",
                )
            }

            val configuredPin = adultPinSha256
            val pinOk = configuredPin != null && adultPin != null && MilocoStore.sha256Hex(adultPin) == configuredPin
            if (!pinOk && !personalBiometricVerified) {
                val hint = if (configuredPin == null) {
                    "尚未初始化成年审批 PIN（Fail-Closed 已锁定），请先由管理员初始化 PIN 码"
                } else {
                    "公共看板须校验成年审批 PIN，或由私人手机通过生物识别确认"
                }
                throw MilocoException.IrreversibleApprovalRequired(
                    approval.deviceId,
                    approval.property,
                    hint,
                )
            }

            val liveDevice = driver.getDevice(approval.deviceId)
                ?: throw MilocoException.DeviceNotFound(approval.deviceId)
            val livePreState = liveDevice.properties[approval.property]
            if (livePreState != approval.expectedPreState) {
                store.removePendingApproval(token)
                throw MilocoException.StaleApproval(
                    "等待审批期间 ${approval.deviceId}.${approval.property} 已变为 $livePreState（预期前置态 ${approval.expectedPreState}）",
                )
            }

            store.removePendingApproval(token)
            val cmd = DeviceCommand(
                deviceId = approval.deviceId,
                property = approval.property,
                value = approval.targetValue,
                actor = CommandActor.Resident(approvingMemberId),
                humanApproved = true,
                reason = approval.reason ?: "成年住户核身批准高危操作",
            )
            if (readOnlyObservationMode) {
                runCatching {
                    onShadowIntercepted?.invoke(
                        ShadowInterceptedAction(
                            tsMs = nowMs,
                            kind = "approved_device_command",
                            target = "${cmd.deviceId}.${cmd.property}",
                            detail = "name=${liveDevice.name} value=${cmd.value} approver=$approvingMemberId",
                            roomId = liveDevice.roomId,
                        ),
                    )
                }
                return@withLock CommandOutcome.Executed(
                    com.miloco.core.domain.CommandReceipt(
                        deviceId = cmd.deviceId,
                        property = cmd.property,
                        previousValue = liveDevice.properties[cmd.property],
                        newValue = cmd.value,
                        risk = ActuationRisk.IRREVERSIBLE,
                        executedAtMs = nowMs,
                    ),
                )
            }
            val receipt = driver.executeRaw(cmd, nowMs).copy(risk = ActuationRisk.IRREVERSIBLE)
            blackboard.updateDevicePropertyAt(cmd.deviceId, cmd.property, cmd.value, nowMs)
            persistMockDevicesLocked()
            val seqNow = store.latestIngestSeq()
            _wsEvents.tryEmit(WsEvent.DeviceUpdated(cmd.deviceId, cmd.property, cmd.value, seqNow))
            recordPostCommandEventLocked(cmd, liveDevice.roomId, blackboard.houseMode, nowMs)
            CommandOutcome.Executed(receipt)
        }
    }

    private suspend fun queuePendingApprovalLocked(
        device: DeviceInfo,
        command: DeviceCommand,
        nowMs: Long,
    ): PendingApproval {
        val bytes = ByteArray(16).also { secureRandom.nextBytes(it) }
        val token = "appr_" + bytes.joinToString("") { "%02x".format(it) }
        val approval = PendingApproval(
            token = token,
            deviceId = device.id,
            deviceName = device.name,
            roomId = device.roomId,
            property = command.property,
            targetValue = command.value,
            expectedPreState = device.properties[command.property],
            requestedBy = command.actor,
            reason = command.reason,
            createdAtMs = nowMs,
            expiresAtMs = nowMs + 120_000L,
        )
        store.savePendingApproval(approval)
        _wsEvents.tryEmit(WsEvent.ApprovalQueued(approval, store.latestIngestSeq()))
        return approval
    }

    private suspend fun recordPostCommandEventLocked(
        command: DeviceCommand,
        roomId: String,
        houseMode: HouseMode,
        nowMs: Long,
    ) {
        when (val actor = command.actor) {
            is CommandActor.Butler -> {
                val ev = store.appendEvent(
                    PerceptEventInput(
                        eventTimeMs = nowMs,
                        roomId = roomId,
                        modality = Modality.IOT_STATE,
                        salience = Salience.PASSIVE,
                        source = "butler",
                        summary = "管家执行 ${command.deviceId}.${command.property} = ${command.value}${command.reason?.let { "（$it）" } ?: ""}",
                        payload = buildJsonObject {
                            put("device_id", command.deviceId)
                            put("property", command.property)
                            put("value", command.value)
                            put("actor", "butler")
                        },
                    ),
                )
                blackboard.applyEvent(ev)
                _wsEvents.tryEmit(WsEvent.EventIngested(ev))
            }
            is CommandActor.Resident -> {
                when (val cls = overrides.classifyUpdate(command.deviceId, command.property, command.value, houseMode, true, nowMs)) {
                    is UpdateClassification.HumanOverride -> {
                        val rec = cls.record
                        store.saveOverride(rec)
                        store.setKv("active_cooldowns", overrides.listActiveCooldowns(nowMs))
                        val ev = store.appendEvent(
                            PerceptEventInput(
                                eventTimeMs = nowMs,
                                roomId = roomId,
                                modality = Modality.HUMAN_OVERRIDE,
                                salience = Salience.URGENT,
                                source = "resident:${actor.memberId}",
                                summary = "人工接管！住户将 ${rec.deviceId}.${rec.property} 从 ${rec.butlerValue} 改回 ${rec.residentValue}，立刻退让冷却 30m",
                                payload = buildJsonObject {
                                    put("id", rec.id)
                                    put("deviceId", rec.deviceId)
                                    put("property", rec.property)
                                    put("butlerValue", rec.butlerValue)
                                    put("residentValue", rec.residentValue)
                                },
                            ),
                        )
                        blackboard.applyEvent(ev)
                        _wsEvents.tryEmit(WsEvent.OverrideDetected(rec, ev.ingestSeq))
                        _wsEvents.tryEmit(WsEvent.EventIngested(ev))
                        pendingUrgentSeqs.add(ev.ingestSeq)
                        wakeSignal.trySend(Unit)
                    }
                    UpdateClassification.SelfEcho, UpdateClassification.NormalChange -> {
                        val ev = store.appendEvent(
                            PerceptEventInput(
                                eventTimeMs = nowMs,
                                roomId = roomId,
                                modality = Modality.IOT_STATE,
                                salience = Salience.URGENT,
                                source = "resident:${actor.memberId}",
                                summary = "住户手动设置 ${command.deviceId}.${command.property} = ${command.value}",
                                payload = buildJsonObject {
                                    put("device_id", command.deviceId)
                                    put("property", command.property)
                                    put("value", command.value)
                                    put("actor", "resident")
                                },
                            ),
                        )
                        blackboard.applyEvent(ev)
                        _wsEvents.tryEmit(WsEvent.EventIngested(ev))
                        pendingUrgentSeqs.add(ev.ingestSeq)
                        wakeSignal.trySend(Unit)
                    }
                }
            }
        }
    }

    /**
     * 3-Stage `BatteryManager` thermal ladder with hysteresis (`43.0°C` on battery / `45.0°C` on AC power
     * for THROTTLED; `46.0°C` CRITICAL — plugged-in flagship hub phones routinely run 41..44°C during NPU turns).
     */
    suspend fun updateBatteryThermalState(tempCelsius: Float, charging: Boolean): ThermalStage = stateMutex.withLock {
        isCharging = charging
        blackboard.batteryTempCelsius = tempCelsius
        val prev = blackboard.thermalStage
        val throttledEnter = if (charging) 45.0f else 43.0f
        val throttledExit = if (charging) 43.0f else 41.0f
        val next = when {
            tempCelsius > 46.0f -> ThermalStage.CRITICAL
            prev == ThermalStage.CRITICAL && tempCelsius > 43.0f -> ThermalStage.CRITICAL
            tempCelsius >= throttledEnter -> ThermalStage.THROTTLED
            tempCelsius <= throttledExit -> ThermalStage.NORMAL
            else -> if (prev == ThermalStage.NORMAL) ThermalStage.NORMAL else ThermalStage.THROTTLED
        }
        blackboard.thermalStage = next
        cachedThermalStage = next
        if (next != prev) {
            _wsEvents.tryEmit(WsEvent.ThermalChanged(next, tempCelsius, store.latestIngestSeq()))
        }
        next
    }

    fun registerCameraRemovedListener(listener: (cameraId: String) -> Unit) {
        cameraRemovedListeners.add(listener)
    }

    /** Runs inside the import lock after the database restore. Listeners must avoid re-entering engine state. */
    fun registerSnapshotImportedListener(listener: suspend () -> Unit) {
        snapshotImportedListeners.add(listener)
    }

    /** Synchronously readable latest topology snapshot (immune to async `wsEvents` reorder races). */
    fun latestTopologySnapshot(): SpatialTopology = blackboard.topology

    /** Serializes a capture's final writeback with camera removal, perception pause, and snapshot import. */
    suspend fun <T : Any> writeCurrentCameraCapture(
        cameraId: String,
        expectedPerceptionGeneration: Long,
        write: () -> T?,
    ): T? = stateMutex.withLock {
        if (perceptionPausedFlag || currentPerceptionGeneration() != expectedPerceptionGeneration ||
            isCameraShutterClosed(cameraId) || blackboard.topology.cameras.none { it.id == cameraId && it.enabled }
        ) return@withLock null
        write()
    }

    fun cachedScenes(): List<HomeScene> = driver.cachedScenesSnapshot()

    suspend fun listScenes(): List<HomeScene> = driver.listScenes()

    fun driverAuthHealth(): DriverAuthHealth = driver.authHealth()

    suspend fun speakViaRoomSpeaker(roomId: String?, text: String): Boolean =
        speakViaRoomSpeakerDetailed(roomId = roomId, text = text, deviceId = null).spoken

    suspend fun speakViaRoomSpeakerDetailed(
        roomId: String?,
        text: String,
        deviceId: String? = null,
        strictRoomMatch: Boolean = false,
    ): SpeakerSpeakResult {
        if (readOnlyObservationMode) {
            runCatching {
                onShadowIntercepted?.invoke(
                    ShadowInterceptedAction(
                        tsMs = System.currentTimeMillis(),
                        kind = "speaker_tts",
                        target = roomId ?: deviceId ?: "auto",
                        detail = text,
                        roomId = roomId,
                    ),
                )
            }
            return SpeakerSpeakResult(
                spoken = true,
                actualRoomId = roomId,
                speakerId = "shadow_muted_speaker",
                speakerName = "[SHADOW_MUTED_SPEAKER]",
            )
        }
        val activeDriver = stateMutex.withLock {
            if (blackboard.hostRunState == HostRunState.HOME_HOST) driver else null
        } ?: return SpeakerSpeakResult(spoken = false)
        return runCatching {
            activeDriver.speakViaRoomSpeakerDetailed(
                roomId = roomId,
                text = text,
                deviceId = deviceId,
                strictRoomMatch = strictRoomMatch,
            )
        }.getOrDefault(SpeakerSpeakResult(spoken = false))
    }

    /**
     * Triggers a manual Mi Home / Home Assistant tap-to-run scene inside `stateMutex` (preventing
     * post-handover execution races), with 15s Butler anti-repeat cooldown, high-risk scene keyword
     * fail-closed gating, and full SQLite audit logging.
     */
    suspend fun executeScene(
        sceneId: String,
        actor: CommandActor,
        reason: String = "",
        adultVerified: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): HomeScene = stateMutex.withLock {
        val cleanId = sceneId.trim()
        require(cleanId.isNotEmpty()) { "场景 ID 不能为空" }
        if (blackboard.hostRunState != HostRunState.HOME_HOST) {
            throw MilocoException.HostStandbyRestricted(blackboard.hostRunState)
        }
        if (actor is CommandActor.Butler) {
            val prevTs = lastButlerSceneTriggerAtMs[cleanId]
            if (prevTs != null && (nowMs - prevTs) < butlerSceneCooldownMs) {
                throw MilocoException.OverrideCooldownActive(
                    deviceId = "scene:$cleanId",
                    property = "trigger",
                    untilMs = prevTs + butlerSceneCooldownMs,
                )
            }
        }

        val scenes = driver.cachedScenesSnapshot().ifEmpty {
            runCatching { driver.listScenes() }.getOrDefault(emptyList())
        }
        fun normSceneKey(s: String): String = s.trim()
            .replace(Regex("[「」『』《》\"'\\s]+"), "")
            .lowercase()
        val normClean = normSceneKey(cleanId)
        val exactNameMatches = scenes.filter { normSceneKey(it.name) == normClean }
        if (exactNameMatches.size > 1) {
            val dupList = exactNameMatches.joinToString("，") { "${it.name}(${it.sceneId})" }
            throw IllegalArgumentException("场景名 '$cleanId' 匹配到多个同名场景 [$dupList]，请使用精确的 sceneId 执行")
        }
        val fuzzyNameMatches = scenes.filter {
            normClean.length >= 2 && (normSceneKey(it.name).contains(normClean) || normClean.contains(normSceneKey(it.name)))
        }
        val target = scenes.firstOrNull { it.sceneId == cleanId }
            ?: scenes.firstOrNull { it.sceneId.equals(cleanId, ignoreCase = true) }
            ?: exactNameMatches.singleOrNull()
            ?: fuzzyNameMatches.singleOrNull()
            ?: run {
                val avail = scenes.take(10).joinToString("，") { "${it.name}(${it.sceneId})" }
                val hint = if (avail.isNotEmpty()) "；当前可用场景：[$avail]" else ""
                throw IllegalArgumentException("未在当前住宅场景目录中找到场景 '$cleanId'，已拒绝执行未知场景$hint")
            }
        val resolvedSceneId = target.sceneId
        if (actor is CommandActor.Butler && resolvedSceneId != cleanId) {
            val prevTs = lastButlerSceneTriggerAtMs[resolvedSceneId]
            if (prevTs != null && (nowMs - prevTs) < butlerSceneCooldownMs) {
                throw MilocoException.OverrideCooldownActive(
                    deviceId = "scene:$resolvedSceneId",
                    property = "trigger",
                    untilMs = prevTs + butlerSceneCooldownMs,
                )
            }
        }

        // Fail-closed guard: block opaque scenes whose name/ID implies unlocking doors, disarming security, or opening gas valves
        // unless an authorized adult explicitly confirmed them!
        val lowerMeta = "${target.name} ${target.sceneId}".lowercase()
        val isHighRiskScene = listOf("开锁", "解锁", "门锁", "撤防", "unlock", "disarm", "燃气阀", "gas_valve")
            .any { it in lowerMeta }
        if (isHighRiskScene && (actor is CommandActor.Butler || !adultVerified)) {
            throw MilocoException.IrreversibleApprovalRequired(
                deviceId = "scene:${target.sceneId}",
                property = "trigger",
                detail = "场景「${target.name}」疑似涉及门锁/撤防等不可逆高危操作，禁止未经成年住户当次核身直接触发",
            )
        }

        if (readOnlyObservationMode) {
            runCatching {
                onShadowIntercepted?.invoke(
                    ShadowInterceptedAction(
                        tsMs = nowMs,
                        kind = "scene_trigger",
                        target = resolvedSceneId,
                        detail = "name=${target.name} actor=$actor reason=$reason",
                        roomId = target.roomId,
                    ),
                )
            }
        } else {
            driver.triggerScene(resolvedSceneId, nowMs)
        }
        if (actor is CommandActor.Butler) {
            lastButlerSceneTriggerAtMs[resolvedSceneId] = nowMs
        }

        val actorLabel = when (actor) {
            is CommandActor.Butler -> "管家"
            is CommandActor.Resident -> "住户(${actor.memberId})"
        }
        val ev = store.appendEvent(
            PerceptEventInput(
                eventTimeMs = nowMs,
                roomId = target.roomId,
                modality = Modality.IOT_STATE,
                salience = Salience.PASSIVE,
                source = if (actor is CommandActor.Butler) "butler" else "resident",
                summary = "$actorLabel 执行手动场景「${target.name}」${if (reason.isNotBlank()) "（$reason）" else ""}",
                payload = buildJsonObject {
                    put("scene_id", target.sceneId)
                    put("scene_name", target.name)
                    put("source", target.source)
                },
            ),
        )
        _wsEvents.tryEmit(WsEvent.EventIngested(ev))
        target
    }

    suspend fun upsertCameraSpec(spec: com.miloco.core.domain.CameraSpec, nowMs: Long = System.currentTimeMillis()) {
        val ev = stateMutex.withLock {
            blackboard.upsertCameraSpec(spec)
            sleepingCameraIdsSnapshot = blackboard.computeSleepingCameraIds()
            store.setKv("topology", blackboard.topology)
            store.appendEvent(
                PerceptEventInput(
                    eventTimeMs = nowMs,
                    roomId = spec.primaryRoom,
                    modality = Modality.SYSTEM,
                    salience = Salience.PASSIVE,
                    source = "camera_governance",
                    summary = "已更新机位配置「${spec.name}」(${spec.id}, enabled=${spec.enabled}, audioMuted=${spec.audioMuted})",
                    payload = buildJsonObject {
                        put("camera_id", spec.id)
                        put("enabled", spec.enabled)
                        put("audio_muted", spec.audioMuted)
                    },
                ),
            )
        }
        _wsEvents.tryEmit(WsEvent.EventIngested(ev))
    }

    suspend fun removeCameraSpec(cameraId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val ev = stateMutex.withLock {
            val removed = blackboard.removeCameraSpec(cameraId)
            if (!removed) return false
            sleepingCameraIdsSnapshot = blackboard.computeSleepingCameraIds()
            cameraRemovedListeners.forEach { listener -> runCatching { listener(cameraId) } }
            store.setKv("topology", blackboard.topology)
            store.appendEvent(
                PerceptEventInput(
                    eventTimeMs = nowMs,
                    modality = Modality.SYSTEM,
                    salience = Salience.PASSIVE,
                    source = "camera_governance",
                    summary = "已移除机位配置 ($cameraId) 并清空其缓存",
                    payload = buildJsonObject { put("camera_id", cameraId) },
                ),
            )
        }
        _wsEvents.tryEmit(WsEvent.EventIngested(ev))
        return true
    }

    suspend fun setDisturbanceSensitivity(
        sensitivity: com.miloco.core.domain.DisturbanceSensitivity,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val ev = stateMutex.withLock {
            disturbanceSensitivityFlag = sensitivity
            store.setKv("disturbance_sensitivity", sensitivity)
            store.appendEvent(
                PerceptEventInput(
                    eventTimeMs = nowMs,
                    modality = Modality.SYSTEM,
                    salience = Salience.PASSIVE,
                    source = "system",
                    summary = "已调整家庭打扰灵敏度为 ${sensitivity.name}",
                    payload = buildJsonObject { put("disturbance_sensitivity", sensitivity.name) },
                ),
            )
        }
        _wsEvents.tryEmit(WsEvent.EventIngested(ev))
    }

    suspend fun upsertRosterMember(member: Member) = stateMutex.withLock {
        val updated = blackboard.roster.members.filterNot { it.id == member.id } + member
        blackboard.roster = blackboard.roster.copy(members = updated)
        store.setKv("roster", blackboard.roster)
    }

    suspend fun setEgressPolicy(policy: EgressPolicy) = stateMutex.withLock {
        blackboard.egressPolicy = policy
        cachedEgressPolicy = policy
        store.setKv("egress_policy", policy)
    }

    suspend fun setHouseMode(mode: HouseMode) {
        stateMutex.withLock {
            blackboard.houseMode = mode
            store.setKv("house_mode", mode)
        }
        ingestEvent(
            PerceptEventInput(
                eventTimeMs = System.currentTimeMillis(),
                modality = Modality.SYSTEM,
                salience = Salience.PASSIVE,
                source = "system",
                summary = "全屋情景模式切换为 $mode",
                payload = buildJsonObject { put("house_mode", mode.name) },
            ),
        )
    }

    suspend fun verifyAdultPinIfConfigured(adultPin: String?, operationLabel: String) = stateMutex.withLock {
        val existing = adultPinSha256 ?: return@withLock
        if (adultPin.isNullOrBlank() || MilocoStore.sha256Hex(adultPin.trim()) != existing) {
            throw MilocoException.IrreversibleApprovalRequired(
                "system",
                operationLabel,
                "本操作受管理员成年审批 PIN 保护，请输入正确的成年审批 PIN 码",
            )
        }
    }

    suspend fun setAdultApprovalPin(newPin: String, currentPin: String? = null) = stateMutex.withLock {
        require(newPin.length >= 4) { "成年审批 PIN 至少需要 4 位" }
        val existing = adultPinSha256
        if (existing != null) {
            if (currentPin == null || MilocoStore.sha256Hex(currentPin) != existing) {
                throw MilocoException.IrreversibleApprovalRequired(
                    "system",
                    "adult_pin",
                    "修改已有成年审批 PIN 时必须验证当前旧 PIN 码",
                )
            }
        }
        val nextHash = MilocoStore.sha256Hex(newPin)
        adultPinSha256 = nextHash
        store.setKv("adult_pin_sha256", nextHash)
    }

    suspend fun resumeHostFromStandby() = stateMutex.withLock {
        blackboard.hostRunState = HostRunState.HOME_HOST
        store.setKv("host_run_state", HostRunState.HOME_HOST)
    }

    suspend fun setPerceptionPaused(paused: Boolean, nowMs: Long = System.currentTimeMillis()) {
        val ev = stateMutex.withLock {
            if (perceptionPausedFlag == paused) return
            perceptionPausedFlag = paused
            perceptionGenerationCounter.incrementAndGet()
            if (paused) {
                purgeSessionPcm()
            }
            perceptionPausedListeners.forEach { listener -> runCatching { listener(paused) } }
            store.setKv("perception_paused", paused)
            store.appendEvent(
                PerceptEventInput(
                    eventTimeMs = nowMs,
                    modality = Modality.SYSTEM,
                    salience = Salience.PASSIVE,
                    source = "perception_control",
                    summary = if (paused) {
                        "已暂停日常视觉/语音感知巡检（物理烟感/燃气/水浸硬安防告警仍全时在线）"
                    } else {
                        "已恢复日常视觉/语音感知巡检"
                    },
                    payload = buildJsonObject { put("perception_paused", paused) },
                ),
            )
        }
        _wsEvents.tryEmit(WsEvent.EventIngested(ev))
        if (paused) sessionKvResetters.forEach { it() }
    }

    /**
     * Layer-3 split-brain guard (`docs/architecture.md` §5.1):
     * When `NsdManager` observes another active host on the same LAN with the same `homeId` and a strictly
     * higher `peerEpoch` (or equal epoch with lexicographically higher `peerInstanceId`), immediately
     * demote this host to `STANDBY_CONFLICT` and clear pending approvals so two hosts never actuate concurrently!
     */
    suspend fun demoteOnPeerEpochConflict(
        peerHomeId: String,
        peerEpoch: Long,
        peerInstanceId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = stateMutex.withLock {
        if (blackboard.hostRunState != HostRunState.HOME_HOST) return@withLock false
        if (peerHomeId != blackboard.topology.homeId || peerInstanceId == blackboard.hostInstanceId) {
            return@withLock false
        }
        val losesArbitration = peerEpoch > blackboard.homeEpoch ||
            (peerEpoch == blackboard.homeEpoch && peerInstanceId > blackboard.hostInstanceId)
        if (!losesArbitration) return@withLock false

        blackboard.hostRunState = HostRunState.STANDBY_CONFLICT
        store.setKv("host_run_state", HostRunState.STANDBY_CONFLICT)
        store.clearPendingApprovals()
        val ev = store.appendEvent(
            PerceptEventInput(
                eventTimeMs = nowMs,
                modality = Modality.SYSTEM,
                salience = Salience.URGENT,
                source = "split_brain_guard",
                summary = "检测到局域网内存在更新代次家庭主机 (instance=$peerInstanceId, epoch=$peerEpoch >= 本机 ${blackboard.homeEpoch})，本机已自动退位至 STANDBY_CONFLICT 防脑裂！",
                payload = buildJsonObject {
                    put("peer_instance_id", peerInstanceId)
                    put("peer_epoch", peerEpoch)
                },
            ),
        )
        _wsEvents.tryEmit(WsEvent.EventIngested(ev))
        true
    }

    fun registerContextSource(source: ContextSource) {
        contextSources.removeAll { it.sourceName == source.sourceName }
        contextSources.add(source)
    }

    /**
     * Zero-network Phase-1 cold-boot attachment: immediately replaces the initial mock driver
     * with the persisted real driver pre-hydrated from local SQLite caches so the UI renders
     * the logged-in account, rooms, and all devices in <200ms without waiting on cloud HTTP!
     * Intentionally skips phantom alarm firing on stale cached rows; Phase-2 live sync scans real alarms.
     */
    suspend fun attachDriverFromCache(
        newDriver: HomeDriver,
        cachedDevices: List<DeviceInfo>,
        cachedRoomNames: Map<String, String> = emptyMap(),
        nowMs: Long = System.currentTimeMillis(),
    ): List<DeviceInfo> {
        var previousDriver: HomeDriver? = null
        stateMutex.withLock {
            previousDriver = driver.takeIf { it !== newDriver }
            driver = newDriver
            mockDriver = newDriver as? MockHomeDriver
            val effectiveRooms = cachedRoomNames + newDriver.discoveredRoomDisplayNames()
            blackboard.syncDevicesAndRooms(cachedDevices, effectiveRooms, nowMs)
            sleepingCameraIdsSnapshot = blackboard.computeSleepingCameraIds()
            store.setKv("topology", blackboard.topology)
            val ev = store.appendEvent(
                PerceptEventInput(
                    eventTimeMs = nowMs,
                    modality = Modality.SYSTEM,
                    salience = Salience.PASSIVE,
                    source = "driver_manager",
                    summary = "已从本地缓存极速恢复 ${newDriver.name}（${cachedDevices.size} 台设备，后台同步最新状态中）",
                    payload = buildJsonObject {
                        put("driver", newDriver.name)
                        put("device_count", cachedDevices.size)
                        put("cached_boot", true)
                    },
                ),
            )
            _wsEvents.tryEmit(WsEvent.EventIngested(ev))
        }
        runCatching { previousDriver?.close() }
        return cachedDevices
    }

    /**
     * Phase-2 non-blocking live sync after `attachDriverFromCache`: fetches authoritative cloud/LAN
     * devices, updates local caches, emits UI refresh, and immediately fast-tracks any live safety alarm!
     */
    suspend fun syncCurrentDriverLive(
        expectedDriver: HomeDriver,
        nowMs: Long = System.currentTimeMillis(),
    ): List<DeviceInfo>? {
        val fetchedDevices = expectedDriver.listDevices()
        val discoveredRooms = expectedDriver.discoveredRoomDisplayNames()
        val applied = stateMutex.withLock {
            if (driver !== expectedDriver) return@withLock false
            blackboard.reconcileAuthoritativeDevicesAndRooms(fetchedDevices, discoveredRooms, nowMs)
            sleepingCameraIdsSnapshot = blackboard.computeSleepingCameraIds()
            store.setKv("topology", blackboard.topology)
            if (mockDriver != null) {
                persistMockDevicesLocked()
            } else {
                store.setKv("real_driver_cached_devices", fetchedDevices)
                if (discoveredRooms.isNotEmpty()) {
                    store.setKv("real_driver_cached_rooms", discoveredRooms)
                }
            }
            lastExternalPollAtMs = nowMs
            lastExternalPollError = null
            val ev = store.appendEvent(
                PerceptEventInput(
                    eventTimeMs = nowMs,
                    modality = Modality.SYSTEM,
                    salience = Salience.PASSIVE,
                    source = "driver_manager",
                    summary = "后台已同步 ${expectedDriver.name} 实时状态（${fetchedDevices.size} 台设备）",
                    payload = buildJsonObject {
                        put("driver", expectedDriver.name)
                        put("device_count", fetchedDevices.size)
                    },
                ),
            )
            _wsEvents.tryEmit(WsEvent.EventIngested(ev))
            true
        }
        if (!applied) return null
        emitLiveBootSafetyAlarms(fetchedDevices, nowMs)
        return fetchedDevices
    }

    private suspend fun emitLiveBootSafetyAlarms(devices: List<DeviceInfo>, nowMs: Long) {
        val safetyCategories = setOf(
            DeviceCategory.SMOKE_DETECTOR,
            DeviceCategory.GAS_DETECTOR,
            DeviceCategory.WATER_LEAK_DETECTOR,
        )
        for (dev in devices) {
            if (!dev.online) continue
            if (dev.category in safetyCategories) {
                val alarmVal = dev.properties["alarm"] as? JsonPrimitive
                val isAlarming = alarmVal?.booleanOrNullCompat() == true || alarmVal?.intOrNull?.let { it > 0 } == true
                if (isAlarming) {
                    ingestEvent(
                        PerceptEventInput(
                            eventTimeMs = nowMs,
                            roomId = dev.roomId,
                            modality = Modality.IOT_STATE,
                            salience = Salience.SAFETY_ALERT,
                            source = "driver_attach_alarm",
                            summary = "接入设备发现进行中的安防传感器硬告警！${dev.name}(${dev.id}).alarm = $alarmVal",
                            payload = buildJsonObject {
                                put("device_id", dev.id)
                                put("property", "alarm")
                                put("value", alarmVal!!)
                            },
                        ),
                    )
                }
            }
        }
    }

    /**
     * Hot-swaps the active `HomeDriver` (e.g. `MockHomeDriver` <-> `MiotHomeDriver` / `HomeAssistantDriver`),
     * syncing real rooms & devices into `WorldBlackboard` without restarting the process or losing continuous memory.
     */
    suspend fun swapDriver(
        newDriver: HomeDriver,
        fallbackDevicesOnOfflineBoot: List<DeviceInfo>? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): List<DeviceInfo> {
        var usedBootFallback = false
        val fetchedDevices = try {
            newDriver.listDevices()
        } catch (t: Throwable) {
            if (fallbackDevicesOnOfflineBoot != null) {
                usedBootFallback = true
                lastExternalPollError = "开机时网络尚未就绪 (${t.message})，暂载入本地缓存设备，待联网后自动同步"
                fallbackDevicesOnOfflineBoot
            } else {
                throw t
            }
        }
        val discoveredRooms = newDriver.discoveredRoomDisplayNames()
        var previousDriver: HomeDriver? = null

        stateMutex.withLock {
            previousDriver = driver.takeIf { it !== newDriver }
            driver = newDriver
            mockDriver = newDriver as? MockHomeDriver
            blackboard.syncDevicesAndRooms(fetchedDevices, discoveredRooms, nowMs)
            sleepingCameraIdsSnapshot = blackboard.computeSleepingCameraIds()
            store.setKv("topology", blackboard.topology)
            if (mockDriver != null) {
                persistMockDevicesLocked()
            } else if (!usedBootFallback) {
                // Always overwrite cached devices on live discovery (even when empty) so switching to an empty home
                // never leaves an old home's devices or alarms in the offline boot cache!
                store.setKv("real_driver_cached_devices", fetchedDevices)
                if (discoveredRooms.isNotEmpty()) {
                    store.setKv("real_driver_cached_rooms", discoveredRooms)
                }
            }
            if (!usedBootFallback) {
                lastExternalPollAtMs = nowMs
                lastExternalPollError = null
            }
            val ev = store.appendEvent(
                PerceptEventInput(
                    eventTimeMs = nowMs,
                    modality = Modality.SYSTEM,
                    salience = Salience.PASSIVE,
                    source = "driver_manager",
                    summary = "已切换设备驱动为 ${newDriver.name}（同步 ${fetchedDevices.size} 台设备）",
                    payload = buildJsonObject {
                        put("driver", newDriver.name)
                        put("device_count", fetchedDevices.size)
                    },
                ),
            )
            _wsEvents.tryEmit(WsEvent.EventIngested(ev))
        }
        runCatching { previousDriver?.close() }

        // Immediately emit SAFETY_ALERT for any LIVE physical detector ALREADY in alarm state upon driver attach/restore
        // (skip when `usedBootFallback` is true so stale offline cached alarms never fire phantom sirens!).
        if (!usedBootFallback) {
            emitLiveBootSafetyAlarms(fetchedDevices, nowMs)
        }
        return fetchedDevices
    }

    /**
     * Polls the active `HomeDriver` (MIoT Cloud / Home Assistant) and registered `ContextSource`s
     * (such as `LanPresenceContextSource`), ingesting all incremental deltas through the fast lane.
     * When `fastOnly = true`, polls ONLY readable device properties (`pollFastPropertyDeltas`) and
     * skips SQLite cache writes unless a real property diff occurred.
     */
    suspend fun pollExternalSourcesOnce(
        nowMs: Long = System.currentTimeMillis(),
        fastOnly: Boolean = false,
    ): Int {
        val activeDriver = stateMutex.withLock {
            if (blackboard.hostRunState == HostRunState.HOME_HOST) driver else null
        } ?: return 0

        val driverPollResult = runCatching {
            if (fastOnly) activeDriver.pollFastPropertyDeltas(nowMs) else activeDriver.pollIncrementalEvents(nowMs)
        }
        val stillSameDriver = stateMutex.withLock {
            driver === activeDriver && blackboard.hostRunState == HostRunState.HOME_HOST
        }
        if (!stillSameDriver) {
            return 0
        }

        val driverEvents = driverPollResult.getOrElse { err ->
            lastExternalPollError = err.message ?: err::class.simpleName ?: "设备轮询异常"
            emptyList()
        }
        // Emit a lightweight WS event whenever driver auth health changes (e.g. OK -> AUTH_EXPIRED)
        // so the Home UI banner updates immediately without waiting for an unrelated device event!
        val curAuth = activeDriver.authHealth()
        if (curAuth.state != lastObservedAuthHealthState) {
            lastObservedAuthHealthState = curAuth.state
            val authEv = store.appendEvent(
                PerceptEventInput(
                    eventTimeMs = nowMs,
                    modality = Modality.SYSTEM,
                    salience = Salience.PASSIVE,
                    source = "driver_auth_health",
                    summary = "设备驱动授权状态变更：${curAuth.state.name}${curAuth.message?.let { " ($it)" }.orEmpty()}",
                    payload = buildJsonObject { put("auth_state", curAuth.state.name) },
                ),
            )
            _wsEvents.tryEmit(WsEvent.EventIngested(authEv))
        }
        if (driverPollResult.isSuccess) {
            lastExternalPollAtMs = nowMs
            lastExternalPollError = null
            if (activeDriver !is MockHomeDriver) {
                val snap = activeDriver.cachedDevicesSnapshot()
                if (snap.isNotEmpty()) {
                    stateMutex.withLock {
                        if (driver === activeDriver) {
                            val topologyChanged = if (!fastOnly) {
                                blackboard.reconcileAuthoritativeDevicesAndRooms(
                                    snap,
                                    activeDriver.discoveredRoomDisplayNames(),
                                    nowMs,
                                )
                            } else {
                                // Fast property poll only syncs latest properties into live blackboard
                                for (dev in snap) {
                                    for ((k, v) in dev.properties) {
                                        blackboard.updateDevicePropertyAt(dev.id, k, v, nowMs)
                                    }
                                }
                                sleepingCameraIdsSnapshot = blackboard.computeSleepingCameraIds()
                                false
                            }
                            if (topologyChanged) {
                                store.setKv("topology", blackboard.topology)
                            }
                            // Persist device cache ONLY on full sync or when real property diffs occurred (prevents 28k redundant SQLite writes/day!)
                            if (!fastOnly || driverEvents.isNotEmpty() || topologyChanged) {
                                store.setKv("real_driver_cached_devices", blackboard.allDevices())
                            }
                        }
                    }
                }
            }
        }

        val shouldPollContext = !fastOnly || (nowMs - lastContextPollAtMs >= 30_000L)
        val ctxEvents = if (shouldPollContext) {
            lastContextPollAtMs = nowMs
            ArrayList<PerceptEventInput>().apply {
                for (src in contextSources) {
                    addAll(runCatching { src.pollEvents(nowMs) }.getOrDefault(emptyList()))
                }
            }
        } else {
            emptyList()
        }

        var ingested = 0
        for (ev in driverEvents) {
            val stillValid = stateMutex.withLock { driver === activeDriver }
            if (!stillValid) break
            val persisted = runCatching { ingestEvent(ev) }.getOrNull()
            if (persisted != null) {
                ingested += 1
                // Broadcast live WsEvent.DeviceUpdated for polled property diffs so Web UI cards stay live within seconds!
                val devId = ev.payload["device_id"]?.jsonPrimitive?.contentOrNull
                val prop = ev.payload["property"]?.jsonPrimitive?.contentOrNull
                val propVal = ev.payload["value"]
                if (!devId.isNullOrBlank() && !prop.isNullOrBlank() && propVal != null) {
                    _wsEvents.tryEmit(WsEvent.DeviceUpdated(devId, prop, propVal, persisted.ingestSeq))
                }
            }
        }
        for (ev in ctxEvents) {
            if (runCatching { ingestEvent(ev) }.getOrNull() != null) {
                ingested += 1
            }
        }
        return ingested
    }

    /**
     * Exports a whole-home snapshot. When `handoverDecommission = true` (default for device migration),
     * atomically transitions this old Host into `STANDBY_EXPORTED` so two hosts never split-brain!
     */
    suspend fun exportSnapshot(
        handoverDecommission: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): HomeSnapshot = stateMutex.withLock {
        val payload = HomeSnapshotPayload(
            homeEpoch = blackboard.homeEpoch,
            sourceHostInstanceId = blackboard.hostInstanceId,
            topology = blackboard.topology,
            roster = blackboard.roster,
            houseMode = blackboard.houseMode,
            egressPolicy = blackboard.egressPolicy,
            devices = blackboard.allDevices(),
            recentOverrides = store.listRecentOverrides(100),
            activeCooldowns = overrides.listActiveCooldowns(nowMs),
            memories = store.listMemories(nowMs = nowMs),
        )
        val snapshot = MilocoStore.buildSnapshot(payload, nowMs)
        if (handoverDecommission) {
            blackboard.hostRunState = HostRunState.STANDBY_EXPORTED
            store.setKv("host_run_state", HostRunState.STANDBY_EXPORTED)
            store.clearPendingApprovals()
        }
        snapshot
    }

    suspend fun importSnapshot(
        snapshot: HomeSnapshot,
        extraKvRaw: Map<String, String> = emptyMap(),
        extraKvDeletes: Set<String> = emptySet(),
        scheduledReminders: List<com.miloco.core.domain.ScheduledReminder> = emptyList(),
        semanticWatches: List<com.miloco.core.domain.SemanticWatchRule> = emptyList(),
        nowMs: Long = System.currentTimeMillis(),
        legacyMaskedCameraIds: List<String> = emptyList(),
    ) {
        stateMutex.withLock {
            MilocoStore.verifySnapshot(snapshot)
            val p = snapshot.payload
            val newEpoch = maxOf(blackboard.homeEpoch, p.homeEpoch) + 1L
            val effectiveKvDeletes = buildSet {
                addAll(extraKvDeletes)
                add(KV_LAST_DREAMING_REPORT)
                if ("household_profile_v1" !in extraKvRaw) add("household_profile_v1")
                if (blackboard.topology.homeId != p.topology.homeId && "lan_camera_snapshot_urls" !in extraKvRaw) {
                    add("lan_camera_snapshot_urls")
                }
            }
            val (localLatestSeq, newInstanceId) = store.withStableHousehold {
                store.commitSnapshotImport(
                    payload = p,
                    newHomeEpoch = newEpoch,
                    extraKvRaw = extraKvRaw - KV_LAST_DREAMING_REPORT,
                    extraKvDeletes = effectiveKvDeletes,
                    scheduledReminders = scheduledReminders,
                    semanticWatches = semanticWatches,
                    legacyMaskedCameraIds = legacyMaskedCameraIds,
                    nowMs = nowMs,
                )
            }

            perceptionGenerationCounter.incrementAndGet()
            purgeSessionPcm()
            snapshotImportedListeners.forEach { listener -> runCatching { listener() } }

            mockDriver?.replaceAll(p.devices)
            gateSeq = localLatestSeq
            butlerSeq = localLatestSeq
            pendingSafetySeqs.clear()
            pendingUrgentSeqs.clear()

            val fresh = WorldBlackboard.createUnseeded(
                topology = p.topology,
                roster = p.roster,
                devices = p.devices,
                houseMode = p.houseMode,
                homeEpoch = newEpoch,
                hostInstanceId = newInstanceId,
                hostRunState = HostRunState.HOME_HOST,
                egressPolicy = p.egressPolicy,
                nowMs = nowMs,
            ).also { it.seedMissingTelemetry(nowMs) }

            blackboard.homeEpoch = fresh.homeEpoch
            blackboard.hostInstanceId = fresh.hostInstanceId
            blackboard.hostRunState = HostRunState.HOME_HOST
            blackboard.topology = fresh.topology
            blackboard.roster = fresh.roster
            blackboard.houseMode = fresh.houseMode
            blackboard.egressPolicy = fresh.egressPolicy
            cachedEgressPolicy = fresh.egressPolicy
            cachedThermalStage = fresh.thermalStage
            blackboard.syncDevices(p.devices)
            blackboard.lastWakeMaxEventTimeMs = null
            // Reset derived priors/occupancy cleanly by re-creating internal state via fresh view
            replaceBlackboardDerivedStateLocked(fresh)
            overrides.restoreCooldowns(p.activeCooldowns)
        }
        sessionKvResetters.forEach { runCatching { it() } }
    }

    private fun replaceBlackboardDerivedStateLocked(fresh: WorldBlackboard) {
        // Reflect fresh world state onto blackboard's rooms & priors cleanly:
        // Since blackboard holds internal maps, swap via field-level copy helper on WorldBlackboard!
        blackboard.copyFrom(fresh)
        sleepingCameraIdsSnapshot = blackboard.computeSleepingCameraIds()
    }

    suspend fun overview(nowMs: Long = System.currentTimeMillis()): OverviewStatus = stateMutex.withLock {
        val latest = store.latestIngestSeq()
        OverviewStatus(
            homeEpoch = blackboard.homeEpoch,
            hostInstanceId = blackboard.hostInstanceId,
            hostRunState = blackboard.hostRunState,
            thermalStage = blackboard.thermalStage,
            batteryTempCelsius = blackboard.batteryTempCelsius,
            isCharging = isCharging,
            homeName = blackboard.topology.homeName,
            driverName = driver.name,
            houseMode = blackboard.houseMode,
            latestIngestSeq = latest,
            gateSeq = gateSeq,
            butlerSeq = butlerSeq,
            pendingButlerEventCount = (latest - butlerSeq).coerceAtLeast(0L),
            totalButlerWakes = totalButlerWakes,
            totalGateChecks = totalGateChecks,
            pendingApprovals = store.listActiveApprovals(nowMs),
            activeCooldowns = overrides.listActiveCooldowns(nowMs),
            scheduler = config,
            lastWakeAtMs = lastWakeAtMs,
            adultPinConfigured = adultPinSha256 != null,
            perceptionPaused = perceptionPausedFlag,
            disturbanceSensitivity = disturbanceSensitivityFlag,
        )
    }

    suspend fun worldSummary(): WorldSummaryView = stateMutex.withLock {
        blackboard.worldSummary()
    }

    suspend fun recentEvents(limit: Int = 80): List<PerceptEvent> = store.listRecentEvents(limit)
    suspend fun eventsSince(sinceSeq: Long, limit: Int = 200): List<PerceptEvent> = store.eventsInSeqRange(sinceSeq, limit = limit)
    suspend fun recentWakes(limit: Int = 30): List<FusedContextPacket> = store.listRecentWakes(limit)
    suspend fun recentOverrides(limit: Int = 50): List<OverrideRecord> = store.listRecentOverrides(limit)

    suspend fun runSimulation(scenario: SimulationScenario, nowMs: Long = System.currentTimeMillis()): JsonObject {
        return when (scenario) {
            is SimulationScenario.WifiArrival -> {
                val ev = ingestEvent(
                    PerceptEventInput(
                        eventTimeMs = nowMs,
                        modality = Modality.PRESENCE,
                        salience = Salience.URGENT,
                        source = "lan_wifi_probe",
                        summary = "手机 ${scenario.wifiDevice} 连入家庭 Wi-Fi，疑似主人刚到家附近",
                        payload = buildJsonObject {
                            put("event", "wifi_joined")
                            put("wifi_device", scenario.wifiDevice)
                        },
                    ),
                )
                buildJsonObject { put("ok", true); put("seq", ev?.ingestSeq ?: 0L) }
            }
            is SimulationScenario.DoorUnlockAndBackView -> {
                stateMutex.withLock {
                    mockDriver?.setPropertyDirect("contact_front_door", "open", JsonPrimitive(true))
                }
                ingestEvent(
                    PerceptEventInput(
                        eventTimeMs = nowMs,
                        roomId = "entryway",
                        modality = Modality.IOT_STATE,
                        salience = Salience.URGENT,
                        source = "miot_push",
                        summary = "入户门锁指纹 ${scenario.lockKeyId} 解锁，门磁打开",
                        payload = buildJsonObject {
                            put("device_id", "lock_front")
                            put("property", "locked")
                            put("value", false)
                            put("lock_key_id", scenario.lockKeyId)
                        },
                    ),
                )
                val frameId = "frame_$nowMs"
                val ev2 = ingestEvent(
                    PerceptEventInput(
                        eventTimeMs = nowMs + 600L,
                        roomId = "entryway",
                        modality = Modality.VISION,
                        salience = Salience.URGENT,
                        source = "cam_entryway",
                        summary = "玄关摄像头检测到 1 人背影进门（未拍到正脸）",
                        payload = buildJsonObject {
                            put("camera_id", "cam_entryway")
                            put("person_count", 1)
                        },
                        mediaRef = MediaRef(
                            cameraId = "cam_entryway",
                            frameId = frameId,
                            capturedAtMs = nowMs + 600L,
                            salienceScore = 0.91f,
                            captionHint = "玄关进门背影",
                        ),
                    ),
                )
                buildJsonObject { put("ok", true); put("seq", ev2?.ingestSeq ?: 0L) }
            }
            is SimulationScenario.TemperatureDrop -> {
                val ev = ingestEvent(
                    PerceptEventInput(
                        eventTimeMs = nowMs,
                        roomId = scenario.roomId,
                        modality = Modality.IOT_TELEMETRY,
                        salience = Salience.PASSIVE,
                        source = "miot_telemetry",
                        summary = "温度传感器更新为 ${"%.1f".format(scenario.newTemp)}°C",
                        payload = buildJsonObject {
                            put("device_id", "climate_living")
                            put("property", "temperature")
                            put("value", scenario.newTemp)
                        },
                    ),
                )
                buildJsonObject { put("ok", true); put("seq", ev?.ingestSeq ?: 0L) }
            }
            is SimulationScenario.Co2Rise -> {
                val ev = ingestEvent(
                    PerceptEventInput(
                        eventTimeMs = nowMs,
                        roomId = scenario.roomId,
                        modality = Modality.IOT_TELEMETRY,
                        salience = Salience.PASSIVE,
                        source = "miot_telemetry",
                        summary = "CO₂ 更新为 ${scenario.newCo2.toInt()}ppm",
                        payload = buildJsonObject {
                            put("device_id", "climate_living")
                            put("property", "co2")
                            put("value", scenario.newCo2)
                        },
                    ),
                )
                buildJsonObject { put("ok", true); put("seq", ev?.ingestSeq ?: 0L) }
            }
            is SimulationScenario.ExternalHubSmokeAlarm -> {
                stateMutex.withLock {
                    mockDriver?.setPropertyDirect("smoke_kitchen", "alarm", JsonPrimitive(true))
                }
                val ev = ingestEvent(
                    PerceptEventInput(
                        eventTimeMs = nowMs,
                        roomId = scenario.roomId,
                        modality = Modality.IOT_STATE,
                        salience = Salience.SAFETY_ALERT,
                        source = "hub_hard_safety",
                        summary = "厨房烟感物理硬告警触发（中枢本地已联动关阀，Miloco 0ms 快轨直通强触达）",
                        payload = buildJsonObject {
                            put("device_id", "smoke_kitchen")
                            put("property", "alarm")
                            put("value", true)
                            put("hard_safety", true)
                        },
                    ),
                )
                buildJsonObject { put("ok", true); put("seq", ev?.ingestSeq ?: 0L) }
            }
            is SimulationScenario.ExternalHubAutoLight -> {
                val roomId = stateMutex.withLock {
                    mockDriver?.setPropertyDirect(scenario.deviceId, "on", JsonPrimitive(true))
                    blackboard.deviceRoom(scenario.deviceId)
                }
                val ev = ingestEvent(
                    PerceptEventInput(
                        eventTimeMs = nowMs,
                        roomId = roomId,
                        modality = Modality.IOT_STATE,
                        salience = Salience.PASSIVE,
                        source = "hub_automation:${scenario.ruleName}",
                        summary = "米家中枢原生自动化「${scenario.ruleName}」已执行 ${scenario.deviceId}.on = true（事后知情并避让）",
                        payload = buildJsonObject {
                            put("device_id", scenario.deviceId)
                            put("property", "on")
                            put("value", true)
                            put("actor", "external_hub")
                            put("rule_name", scenario.ruleName)
                        },
                    ),
                )
                buildJsonObject { put("ok", true); put("seq", ev?.ingestSeq ?: 0L) }
            }
            is SimulationScenario.LateArrivingAsr -> {
                val spokenAt = nowMs - scenario.spokenSecondsAgo.coerceAtLeast(1L) * 1_000L
                val ev = ingestEvent(
                    PerceptEventInput(
                        eventTimeMs = spokenAt,
                        roomId = scenario.roomId,
                        modality = Modality.AUDIO,
                        salience = Salience.URGENT,
                        source = "sherpa_offline_asr",
                        summary = "语音转写：「${scenario.transcript}」",
                        payload = buildJsonObject {
                            put("transcript", scenario.transcript)
                            put("delayed_secs", scenario.spokenSecondsAgo)
                        },
                    ),
                )
                buildJsonObject { put("ok", true); put("seq", ev?.ingestSeq ?: 0L) }
            }
            is SimulationScenario.ButlerLightThenOverride -> {
                executeDeviceCommand(
                    DeviceCommand(
                        deviceId = scenario.deviceId,
                        property = "on",
                        value = JsonPrimitive(true),
                        actor = CommandActor.Butler("ep_$nowMs"),
                        reason = "模拟管家自动开灯",
                    ),
                    nowMs = nowMs,
                )
                executeDeviceCommand(
                    DeviceCommand(
                        deviceId = scenario.deviceId,
                        property = "on",
                        value = JsonPrimitive(false),
                        actor = CommandActor.Resident(blackboard.roster.members.firstOrNull { it.role == com.miloco.core.domain.MemberRole.ADMIN }?.id ?: "member_owner"),
                        humanApproved = true,
                        reason = "住户反手手动关灯",
                    ),
                    nowMs = nowMs + 1_000L,
                )
                buildJsonObject { put("ok", true) }
            }
            is SimulationScenario.MmwaveStaticOccupancy -> {
                val ev = ingestEvent(
                    PerceptEventInput(
                        eventTimeMs = nowMs,
                        roomId = scenario.roomId,
                        modality = Modality.IOT_STATE,
                        salience = Salience.PASSIVE,
                        source = "miot_push",
                        summary = if (scenario.present) "毫米波人在传感器：检测到有人静坐" else "毫米波人在传感器：区域无人",
                        payload = buildJsonObject {
                            put("device_id", "radar_living")
                            put("property", "presence")
                            put("value", scenario.present)
                        },
                    ),
                )
                buildJsonObject { put("ok", true); put("seq", ev?.ingestSeq ?: 0L) }
            }
        }
    }

    private suspend fun persistMockDevicesLocked() {
        if (mockDriver != null) {
            store.setKv("devices", blackboard.allDevices())
        }
    }
}
