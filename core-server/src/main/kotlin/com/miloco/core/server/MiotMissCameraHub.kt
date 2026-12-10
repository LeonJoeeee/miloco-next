package com.miloco.core.server

import com.miloco.core.domain.CameraSource
import com.miloco.core.domain.CameraSpec
import com.miloco.core.domain.MediaRef
import com.miloco.core.domain.Modality
import com.miloco.core.domain.PerceptEventInput
import com.miloco.core.domain.Salience
import com.miloco.core.domain.ThermalStage
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.miot.AnnexBKeyframeBundle
import com.miloco.core.miot.AnnexBKeyframeExtractor
import com.miloco.core.miot.CameraKeyframeDecoder
import com.miloco.core.miot.CameraOpusStreamDecoder
import com.miloco.core.miot.G711ALawDecoder
import com.miloco.core.miot.MiotMissCameraSession
import com.miloco.core.miot.MissCrypto
import com.miloco.core.miot.MissMediaPacket
import com.miloco.core.storage.KeyframeDiskCache
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Shared cross-platform Xiaomi `MISS + CS2` live camera hub for BOTH Linux/Desktop (`:server-host`)
 * and Android (`:app`), parameterized only by [CameraKeyframeDecoder]:
 * - Connects ONLY to explicitly enabled, non-sleeping Xiaomi MIoT cameras when perception is active;
 * - Single shared CS2 session carries H.265/H.264 video (and optional legacy camera audio when enabled);
 * - Always closes sessions cleanly (`cmdVideoStop + msgClose`) to preserve Xiaomi's limited camera slots;
 * - Invalidates in-flight captures when a camera is removed, perception pauses, or a snapshot is imported;
 * - Runs zero-token 16x16 luma proactive scene-change sensing (respecting battery/thermal throttling).
 */
class MiotMissCameraHub(
    private val engine: MilocoEngine,
    private val miotBridge: MiotBridgeManager,
    private val decoder: CameraKeyframeDecoder,
    private val keyframeCache: KeyframeDiskCache? = null,
    private val enableCameraAudioStream: Boolean = false,
    private val onDecodedCameraAudioPcm16k: ((cameraId: String, pcm16k: ByteArray, perceptionGeneration: Long) -> Unit)? = null,
    private val onCameraAudioSessionReset: ((cameraId: String) -> Unit)? = null,
    private val onProactiveFrameCaptured: ((cameraId: String, roomId: String, changedBlocks: Int, jpegBytes: ByteArray, capturedAtMs: Long) -> Unit)? = null,
) : CameraSource, Closeable {
    override val sourceName: String = "xiaomi-miss-cs2-hub"

    private data class StreamWorkerState(
        val cameraId: String,
        val resolvedDid: String,
        val enableAudio: Boolean,
        val job: Job,
        val activeSession: AtomicReference<MiotMissCameraSession?> = AtomicReference(null),
        val activeOpus: AtomicReference<CameraOpusStreamDecoder?> = AtomicReference(null),
    ) {
        fun cancelAndClose() {
            job.cancel()
            runCatching { activeOpus.getAndSet(null)?.close() }
            runCatching { activeSession.getAndSet(null)?.close() }
        }
    }

    private data class LiveTelemetry(
        val connected: Boolean = false,
        val protocol: String = "",
        val codec: String = "",
        val lastFrameAtMs: Long? = null,
        val audioActive: Boolean = false,
        val error: String? = null,
    )

    private data class CachedJpeg(
        val keyframeTsMs: Long,
        val decodedAtMs: Long,
        val bytes: ByteArray,
    )

    private val hubScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()
    private val cacheLock = Any()
    private val closed = AtomicBoolean(false)
    private val workers = ConcurrentHashMap<String, StreamWorkerState>()
    private val telemetry = ConcurrentHashMap<String, LiveTelemetry>()
    private val latestKeyframes = ConcurrentHashMap<String, AnnexBKeyframeBundle>()
    private val decodedSnapshotCache = ConcurrentHashMap<String, CachedJpeg>()
    private val lastRoomVoiceAtMs = ConcurrentHashMap<String, Long>()

    fun notifyRoomVoiceActivity(roomId: String?, timestampMs: Long = System.currentTimeMillis()) {
        if (!roomId.isNullOrBlank()) {
            lastRoomVoiceAtMs[roomId] = timestampMs
        }
    }

    fun isMiotCameraSpec(spec: CameraSpec): Boolean =
        spec.id.startsWith("cam_miot_") || spec.linkedDeviceIds.isNotEmpty()

    fun liveStatusLabel(cameraId: String, nowMs: Long = System.currentTimeMillis()): String? {
        val st = telemetry[cameraId] ?: return null
        val frameFresh = st.lastFrameAtMs != null && (nowMs - st.lastFrameAtMs) <= 30_000L
        return when {
            st.connected && frameFresh -> "画面正常"
            st.connected -> "已连线"
            !st.error.isNullOrBlank() -> st.error.take(22)
            else -> null
        }
    }

    fun hasFreshFrame(cameraId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val ts = latestKeyframes[cameraId]?.capturedAtMs ?: return false
        return (nowMs - ts) <= 60_000L
    }

    suspend fun listCameraStatuses(): List<CameraLiveStatusDto> {
        val world = engine.worldSummary()
        val devById = world.rooms.flatMap { it.devices }.associateBy { it.id }
        return world.topology.cameras.map { cam ->
            val did = resolveDidForCamera(cam)
            val dev = devById[did]
            val st = telemetry[cam.id] ?: LiveTelemetry()
            CameraLiveStatusDto(
                cameraId = cam.id,
                name = cam.name,
                roomId = cam.primaryRoom,
                did = did,
                model = dev?.model.orEmpty(),
                enabled = cam.enabled,
                audioListening = !cam.audioMuted,
                online = dev?.online ?: true,
                shutterClosed = engine.isCameraShutterClosed(cam.id),
                connected = st.connected && cam.enabled,
                protocol = st.protocol,
                codec = st.codec,
                lastFrameAtMs = st.lastFrameAtMs,
                error = st.error,
            )
        }
    }

    suspend fun updateCameraAccess(
        cameraId: String,
        enabled: Boolean,
        audioListening: Boolean,
    ): CameraLiveStatusDto {
        val existing = engine.worldSummary().topology.cameras.firstOrNull { it.id == cameraId }
            ?: error("找不到摄像头 $cameraId")
        val effectiveAudio = enabled && audioListening
        val updated = existing.copy(
            enabled = enabled,
            audioMuted = !effectiveAudio,
        )
        engine.upsertCameraSpec(updated)
        syncStreamsWithTopology()
        return listCameraStatuses().first { it.cameraId == cameraId }
    }

    fun clearStreams() {
        val oldWorkers = synchronized(cacheLock) {
            workers.values.toList().also {
                workers.clear()
                latestKeyframes.clear()
                decodedSnapshotCache.clear()
                telemetry.clear()
                lastRoomVoiceAtMs.clear()
            }
        }
        oldWorkers.forEach { it.cancelAndClose() }
    }

    fun onCameraRemoved(cameraId: String) {
        val worker = synchronized(cacheLock) {
            latestKeyframes.remove(cameraId)
            decodedSnapshotCache.remove(cameraId)
            telemetry.remove(cameraId)
            workers.remove(cameraId)
        }
        worker?.cancelAndClose()
    }

    suspend fun syncStreamsWithTopology() = syncMutex.withLock {
        if (closed.get()) return@withLock
        val generation = engine.currentPerceptionGeneration()
        val paused = engine.isPerceptionPaused()
        val cams = engine.worldSummary().topology.cameras
        val desired = cams.filter { cam ->
            isMiotCameraSpec(cam) && cam.enabled && !paused && !engine.isCameraShutterClosed(cam.id)
        }.associateBy { it.id }

        for ((camId, state) in workers.entries.toList()) {
            val spec = desired[camId]
            val wantAudio = enableCameraAudioStream && spec != null && !spec.audioMuted
            val wantDid = spec?.let { resolveDidForCamera(it) }.orEmpty()
            if (spec == null || state.enableAudio != wantAudio || state.resolvedDid != wantDid) {
                workers.remove(camId)?.cancelAndClose()
                if (spec == null || state.resolvedDid != wantDid) {
                    latestKeyframes.remove(camId)
                    synchronized(cacheLock) { decodedSnapshotCache.remove(camId) }
                    updateTelemetry(camId, LiveTelemetry(connected = false))
                }
            }
        }

        for ((camId, spec) in desired) {
            val existing = workers[camId]
            if (existing != null && existing.job.isActive) continue
            val enableAudio = enableCameraAudioStream && !spec.audioMuted
            val resolvedDid = resolveDidForCamera(spec)
            val sessionRef = AtomicReference<MiotMissCameraSession?>(null)
            val opusRef = AtomicReference<CameraOpusStreamDecoder?>(null)
            val job = hubScope.launch(start = CoroutineStart.LAZY) {
                runCameraStreamLoop(spec, enableAudio, generation, sessionRef, opusRef)
            }
            synchronized(cacheLock) {
                if (generation == engine.currentPerceptionGeneration() &&
                    !closed.get() && engine.latestTopologySnapshot().cameras.any { it == spec }
                ) {
                    workers[camId] = StreamWorkerState(camId, resolvedDid, enableAudio, job, sessionRef, opusRef)
                    job.start()
                } else {
                    job.cancel()
                }
            }
        }
    }

    override suspend fun captureSnapshot(cameraId: String): ByteArray? =
        captureInternal(cameraId, roiRect = null)?.jpegBytes

    override suspend fun captureTimestampedSnapshot(
        cameraId: String,
        nowMs: Long,
    ): com.miloco.core.domain.TimestampedCameraFrame? =
        captureInternal(cameraId, roiRect = null)

    override suspend fun captureRoiSnapshot(cameraId: String, roiRect: List<Float>): ByteArray? =
        captureInternal(cameraId, roiRect = roiRect)?.jpegBytes

    private suspend fun captureInternal(cameraId: String, roiRect: List<Float>?): com.miloco.core.domain.TimestampedCameraFrame? {
        val generation = engine.currentPerceptionGeneration()
        if (engine.isPerceptionPaused() || engine.isCameraShutterClosed(cameraId)) return null
        val initialSpec = engine.worldSummary().topology.cameras.firstOrNull { it.id == cameraId } ?: return null
        if (!initialSpec.enabled || !isMiotCameraSpec(initialSpec)) return null

        if (workers[cameraId]?.job?.isActive != true) {
            syncStreamsWithTopology()
        }
        val worker = workers[cameraId] ?: return null
        fun canUseFrame(): Boolean =
            !closed.get() && generation == engine.currentPerceptionGeneration() &&
                workers[cameraId] === worker && !engine.isPerceptionPaused() &&
                !engine.isCameraShutterClosed(cameraId) &&
                engine.latestTopologySnapshot().cameras.any { it.id == cameraId && it.enabled }

        val nowCheck = System.currentTimeMillis()
        var bundle = latestKeyframes[cameraId]?.takeIf { nowCheck - it.capturedAtMs <= MAX_LIVE_KEYFRAME_AGE_MS }
        if (bundle == null) {
            val deadline = System.currentTimeMillis() + 5_500L
            while (bundle == null && System.currentTimeMillis() < deadline) {
                if (!canUseFrame()) return null
                delay(120L)
                val ts = System.currentTimeMillis()
                bundle = latestKeyframes[cameraId]?.takeIf { ts - it.capturedAtMs <= MAX_LIVE_KEYFRAME_AGE_MS }
            }
        }
        val ready = bundle ?: return null
        if (System.currentTimeMillis() - ready.capturedAtMs > MAX_LIVE_KEYFRAME_AGE_MS) return null
        if (!canUseFrame()) return null

        if (roiRect == null) {
            val cached = synchronized(cacheLock) { decodedSnapshotCache[cameraId] }
            val now = System.currentTimeMillis()
            if (cached != null &&
                cached.keyframeTsMs == ready.capturedAtMs &&
                (now - cached.decodedAtMs) < 1_500L
            ) {
                return cached.bytes.takeIf { canUseFrame() }?.let {
                    com.miloco.core.domain.TimestampedCameraFrame(it, ready.capturedAtMs)
                }
            }
        }

        val jpg = withContext(Dispatchers.IO) {
            decoder.decodeKeyframeToJpeg(bundle = ready, roiRect = roiRect)
        } ?: return null

        return synchronized(cacheLock) {
            if (!canUseFrame()) return@synchronized null
            if (roiRect == null) {
                decodedSnapshotCache[cameraId] = CachedJpeg(ready.capturedAtMs, System.currentTimeMillis(), jpg)
            }
            com.miloco.core.domain.TimestampedCameraFrame(jpg, ready.capturedAtMs)
        }
    }

    private suspend fun runCameraStreamLoop(
        spec: CameraSpec,
        enableAudio: Boolean,
        generation: Long,
        sessionRef: AtomicReference<MiotMissCameraSession?>,
        opusRef: AtomicReference<CameraOpusStreamDecoder?>,
    ) {
        val did = resolveDidForCamera(spec)
        val backoffDelays = longArrayOf(3_000L, 6_000L, 15_000L, 30_000L)
        var attempt = 0
        val workerJob = currentCoroutineContext()[Job]
        val childSupervisor = SupervisorJob(workerJob)
        fun clearWorkerFrames() = synchronized(cacheLock) {
            if (workers[spec.id]?.job == workerJob) {
                latestKeyframes.remove(spec.id)
                decodedSnapshotCache.remove(spec.id)
            }
        }

        try {
            outerLoop@ while (currentCoroutineContext().isActive && !closed.get()) {
                if (engine.isPerceptionPaused() || engine.isCameraShutterClosed(spec.id)) {
                    clearWorkerFrames()
                    break@outerLoop
                }
                val miotDriver = miotBridge.activeMiotDriverRef()
                val netInfo = miotDriver?.getDeviceNetworkInfo(did)
                if (miotDriver == null || netInfo == null || netInfo.localIp.isBlank()) {
                    updateTelemetry(
                        spec.id,
                        LiveTelemetry(
                            connected = false,
                            error = "等待米家同步摄像头局域网 IP ($did)",
                        ),
                    )
                    delay(4_000L)
                    continue
                }

                var session: MiotMissCameraSession? = null
                var opusDecoder: CameraOpusStreamDecoder? = null
                val extractor = AnnexBKeyframeExtractor()
                onCameraAudioSessionReset?.invoke(spec.id)

                try {
                    val keyPair = MissCrypto.generateX25519KeyPair()
                    val vendorCreds = miotDriver.requestMissCameraVendor(did, keyPair.publicKeyHex)
                    if (!currentCoroutineContext().isActive || closed.get()) break
                    session = MiotMissCameraSession.connect(
                        localIp = netInfo.localIp,
                        model = netInfo.model,
                        keyPair = keyPair,
                        vendorCreds = vendorCreds,
                    )
                    sessionRef.set(session)
                    if (!currentCoroutineContext().isActive || closed.get()) break
                    session.startMedia(videoQuality = 2, enableAudio = enableAudio)
                    attempt = 0

                    var detectedCodec = ""
                    var lastStatusEmitMs = 0L
                    var lastMotionCheckMs = 0L
                    var lastProactiveVisionEmitMs = 0L
                    var prevLumaGrid: ByteArray? = null
                    updateTelemetry(
                        spec.id,
                        LiveTelemetry(
                            connected = true,
                            protocol = session.protocolName,
                            codec = if (enableAudio) "连接中 (含音频)" else "连接中",
                            lastFrameAtMs = latestKeyframes[spec.id]?.capturedAtMs,
                            audioActive = enableAudio,
                            error = null,
                        ),
                    )

                    while (currentCoroutineContext().isActive && !closed.get()) {
                        if (engine.isPerceptionPaused() || engine.isCameraShutterClosed(spec.id)) {
                            clearWorkerFrames()
                            break@outerLoop
                        }
                        val pkt = session.readMediaPacket(timeoutMs = 10_000L)
                        if (!currentCoroutineContext().isActive || closed.get()) break
                        val now = System.currentTimeMillis()

                        if (pkt.isVideo) {
                            val vName = if (pkt.codecId == MissMediaPacket.CODEC_H265) "H.265" else "H.264"
                            if (detectedCodec.isEmpty()) {
                                detectedCodec = if (enableAudio) "$vName + Audio" else vName
                            }
                            val kf = extractor.ingest(pkt.codecId, pkt.payload, now)
                            if (kf != null) {
                                synchronized(cacheLock) {
                                    if (workers[spec.id]?.job != workerJob) return
                                    latestKeyframes[spec.id] = kf
                                }
                                if (now - lastStatusEmitMs >= 3_000L) {
                                    lastStatusEmitMs = now
                                    updateTelemetry(
                                        spec.id,
                                        LiveTelemetry(
                                            connected = true,
                                            protocol = session.protocolName,
                                            codec = detectedCodec,
                                            lastFrameAtMs = now,
                                            audioActive = enableAudio,
                                            error = null,
                                        ),
                                    )
                                }
                                val thermal = engine.currentThermalStage()
                                val motionIntervalMs = when (thermal) {
                                    ThermalStage.CRITICAL -> Long.MAX_VALUE
                                    ThermalStage.THROTTLED -> 12_000L
                                    ThermalStage.NORMAL -> 5_000L
                                }
                                if (now - lastMotionCheckMs >= motionIntervalMs) {
                                    lastMotionCheckMs = now
                                    val liveCam = engine.worldSummary().topology.cameras.firstOrNull { it.id == spec.id }
                                    if (liveCam != null && liveCam.enabled && !engine.isPerceptionPaused() && !engine.isCameraShutterClosed(spec.id)) {
                                        val grid = decoder.decodeLumaGrid16x16(kf)
                                        if (grid != null) {
                                            val prev = prevLumaGrid
                                            prevLumaGrid = grid
                                            if (prev != null && now - lastProactiveVisionEmitMs >= 45_000L) {
                                                var changedBlocks = 0
                                                var sumPrev = 0
                                                var sumCur = 0
                                                for (i in 0 until 256) {
                                                    val a = prev[i].toInt() and 0xFF
                                                    val b = grid[i].toInt() and 0xFF
                                                    sumPrev += a
                                                    sumCur += b
                                                    if (kotlin.math.abs(a - b) >= 24) changedBlocks += 1
                                                }
                                                val globalLumaJump = kotlin.math.abs((sumCur - sumPrev) / 256)
                                                val recentLightCmd = (now - engine.lastDeviceCommandAtMs) in 0L..5_000L
                                                val isPureLightFlip = recentLightCmd && globalLumaJump >= 16
                                                val roomVoiceTs = lastRoomVoiceAtMs[liveCam.primaryRoom] ?: 0L
                                                val motionTrigger = !isPureLightFlip && changedBlocks in 18..235 && (now - lastProactiveVisionEmitMs >= 60_000L)
                                                val voiceRefreshTrigger = roomVoiceTs > lastProactiveVisionEmitMs && (now - lastProactiveVisionEmitMs >= 180_000L)
                                                val activeHeartbeatTrigger = (now - roomVoiceTs) in 0L..(30 * 60_000L) && (now - lastProactiveVisionEmitMs >= 300_000L)
                                                if (motionTrigger || voiceRefreshTrigger || activeHeartbeatTrigger) {
                                                    lastProactiveVisionEmitMs = now
                                                    val capturedKf = kf
                                                    val capturedSpec = liveCam
                                                    val changed = changedBlocks
                                                    val isMotion = motionTrigger
                                                    if (workerJob?.isActive == true && !closed.get()) {
                                                        hubScope.launch(childSupervisor) {
                                                            emitProactiveVisionEvent(capturedSpec, capturedKf, changed, now, isMotion, generation)
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        } else if (enableAudio && pkt.isAudio && pkt.payload.isNotEmpty() && onDecodedCameraAudioPcm16k != null) {
                            when (pkt.codecId) {
                                MissMediaPacket.CODEC_OPUS -> {
                                    if (!detectedCodec.contains("Opus")) {
                                        detectedCodec = detectedCodec.replace("Audio", "Opus").ifEmpty { "H.265 + Opus" }
                                    }
                                    if (opusDecoder == null || !opusDecoder.isAlive()) {
                                        runCatching { opusDecoder?.close() }
                                        val toc = pkt.payload[0].toInt() and 0xFF
                                        val ch = if (((toc ushr 2) and 1) == 1) 2 else 1
                                        opusDecoder = decoder.openOpusStreamDecoder(
                                            channels = ch,
                                            inputSampleRate = pkt.audioSampleRate(),
                                            onPcm16kChunk = { chunk -> onDecodedCameraAudioPcm16k.invoke(spec.id, chunk, generation) },
                                        )
                                        opusRef.set(opusDecoder)
                                    }
                                    opusDecoder?.feedOpusPacket(pkt.payload, durationMs = 40)
                                }

                                MissMediaPacket.CODEC_PCMA -> {
                                    val pcmRaw = G711ALawDecoder.decodeToPcm16Le(pkt.payload)
                                    val pcm16k = if (pkt.audioSampleRate() == 8_000) upsample8kTo16k(pcmRaw) else pcmRaw
                                    onDecodedCameraAudioPcm16k.invoke(spec.id, pcm16k, generation)
                                }

                                MissMediaPacket.CODEC_PCM -> {
                                    val pcm16k = if (pkt.audioSampleRate() == 8_000) upsample8kTo16k(pkt.payload) else pkt.payload
                                    onDecodedCameraAudioPcm16k.invoke(spec.id, pcm16k, generation)
                                }
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    if (!currentCoroutineContext().isActive || closed.get()) break
                    val waitMs = backoffDelays[attempt.coerceAtMost(backoffDelays.lastIndex)]
                    attempt += 1
                    clearWorkerFrames()
                    updateTelemetry(
                        spec.id,
                        LiveTelemetry(
                            connected = false,
                            protocol = telemetry[spec.id]?.protocol.orEmpty(),
                            codec = telemetry[spec.id]?.codec.orEmpty(),
                            lastFrameAtMs = null,
                            audioActive = false,
                            error = "连接重试中 (${waitMs / 1000}s): ${t.message?.take(90) ?: t::class.simpleName}",
                        ),
                    )
                    delay(waitMs)
                } finally {
                    clearWorkerFrames()
                    opusRef.set(null)
                    sessionRef.set(null)
                    runCatching { opusDecoder?.close() }
                    runCatching { session?.close() }
                }
            }
        } finally {
            childSupervisor.cancel()
            synchronized(cacheLock) {
                if (workers[spec.id]?.job == workerJob) {
                    workers.remove(spec.id)
                }
            }
        }
    }

    private suspend fun emitProactiveVisionEvent(
        spec: CameraSpec,
        kf: AnnexBKeyframeBundle,
        changedBlocks: Int,
        capturedAtMs: Long,
        isMotionTrigger: Boolean,
        generation: Long,
    ) {
        fun canUseFrame(): Boolean = !closed.get() && !engine.isPerceptionPaused() &&
            !engine.isCameraShutterClosed(spec.id) && generation == engine.currentPerceptionGeneration() &&
            engine.latestTopologySnapshot().cameras.any { it.id == spec.id && it.enabled }
        if (!canUseFrame()) return
        val expectedGen = keyframeCache?.currentCameraGeneration(spec.id)
        val liveWorld = engine.worldSummary()
        val liveCam = liveWorld.topology.cameras.firstOrNull { it.id == spec.id }
        if (liveCam == null || !liveCam.enabled) return

        val jpg = withContext(Dispatchers.IO) {
            decoder.decodeKeyframeToJpeg(bundle = kf)
        } ?: return
        if (!canUseFrame()) return

        val frameId = "proactive_${spec.id}_${capturedAtMs}"
        val ref = MediaRef(
            cameraId = spec.id,
            frameId = frameId,
            capturedAtMs = capturedAtMs,
            salienceScore = (changedBlocks / 256f).coerceIn(0.1f, 1f),
        )
        engine.writeCurrentCameraCapture(spec.id, generation) {
            keyframeCache?.let { cache ->
                val file = runCatching {
                    cache.retainKeyframe(
                        mediaRef = ref,
                        jpegBytes = jpg,
                        expectedGeneration = expectedGen,
                    )
                }.getOrNull()
                if (file == null) return@writeCurrentCameraCapture null
            }
            runCatching {
                onProactiveFrameCaptured?.invoke(liveCam.id, liveCam.primaryRoom, changedBlocks, jpg, capturedAtMs)
            }
            Unit
        } ?: return
        val roomName = liveWorld.topology.roomName(liveCam.primaryRoom)
        runCatching {
            engine.ingestEvent(
                PerceptEventInput(
                    eventTimeMs = capturedAtMs,
                    roomId = liveCam.primaryRoom,
                    modality = Modality.VISION,
                    salience = if (isMotionTrigger) Salience.URGENT else Salience.PASSIVE,
                    source = liveCam.id,
                    summary = "${roomName}画面出现明显动态变化(${liveCam.name}, 变化区块=${changedBlocks}/256)",
                    payload = buildJsonObject {
                        put("camera_id", liveCam.id)
                        put("camera_name", liveCam.name)
                        put("changed_blocks", changedBlocks)
                        put("trigger_kind", if (isMotionTrigger) "motion" else "refresh")
                    },
                    mediaRef = ref,
                ),
                expectedPerceptionGeneration = generation,
            )
        }
    }

    private fun updateTelemetry(cameraId: String, next: LiveTelemetry) {
        telemetry[cameraId] = next
        engine.emitCameraStatusWs(
            cameraId = cameraId,
            connected = next.connected,
            protocol = next.protocol,
            codec = next.codec,
            lastFrameAtMs = next.lastFrameAtMs,
            audioActive = next.audioActive,
            error = next.error,
        )
    }

    private fun resolveDidForCamera(spec: CameraSpec): String =
        spec.linkedDeviceIds.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: spec.id.removePrefix("cam_miot_")

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        for (w in workers.values) {
            w.cancelAndClose()
        }
        workers.clear()
        latestKeyframes.clear()
        decodedSnapshotCache.clear()
        hubScope.cancel()
    }

    companion object {
        private const val MAX_LIVE_KEYFRAME_AGE_MS = 20_000L

        private fun upsample8kTo16k(pcm8k: ByteArray): ByteArray {
            val samples = pcm8k.size / 2
            if (samples <= 0) return ByteArray(0)
            val out = ByteArray(samples * 4)
            var prev = 0
            for (i in 0 until samples) {
                val lo = pcm8k[i * 2].toInt() and 0xFF
                val hi = pcm8k[i * 2 + 1].toInt()
                val cur = (hi shl 8) or lo
                val mid = if (i == 0) cur else (prev + cur) / 2
                out[i * 4] = (mid and 0xFF).toByte()
                out[i * 4 + 1] = ((mid ushr 8) and 0xFF).toByte()
                out[i * 4 + 2] = (cur and 0xFF).toByte()
                out[i * 4 + 3] = ((cur ushr 8) and 0xFF).toByte()
                prev = cur
            }
            return out
        }
    }
}
