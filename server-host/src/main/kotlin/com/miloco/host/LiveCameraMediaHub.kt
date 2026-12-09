package com.miloco.host

import com.miloco.core.domain.CameraSource
import com.miloco.core.domain.CameraSpec
import com.miloco.core.domain.MediaRef
import com.miloco.core.domain.Modality
import com.miloco.core.domain.PerceptEventInput
import com.miloco.core.domain.Salience
import com.miloco.core.domain.SpeechTranscriber
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.storage.MaskedKeyframeDiskCache
import com.miloco.core.miot.AnnexBKeyframeBundle
import com.miloco.core.miot.AnnexBKeyframeExtractor
import com.miloco.core.miot.G711ALawDecoder
import com.miloco.core.miot.MiotMissCameraSession
import com.miloco.core.miot.MissCrypto
import com.miloco.core.miot.MissMediaPacket
import com.miloco.core.server.CameraLiveStatusDto
import com.miloco.core.server.MiotBridgeManager
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Manages live Xiaomi `MISS + CS2` camera streams for all owner-checked cameras (`CameraSpec.enabled == true`):
 * - Connects ONLY to explicitly enabled, non-sleeping cameras when perception is active;
 * - Single shared CS2 session carries both video (H.265/H.264) and optional audio (Opus/PCMA when `!audioMuted`);
 * - Always closes sessions cleanly (`cmdVideoStop + msgClose`) to preserve Xiaomi's limited camera slots;
 * - Decodes keyframes on-demand via `FfmpegCameraDecoder` (enforcing `privacyMasks` pre-crop) and runs
 *   continuous VAD + local ASR when audio listening is enabled.
 */
class LiveCameraMediaHub(
    private val engine: MilocoEngine,
    private val miotBridge: MiotBridgeManager,
    private val decoder: FfmpegCameraDecoder = FfmpegCameraDecoder(),
    private val transcriber: SpeechTranscriber,
    private val keyframeCache: MaskedKeyframeDiskCache? = null,
    private val enableLegacyCameraAudioAsr: Boolean = false,
    val echoGuard: SpeakerEchoGuard = SpeakerEchoGuard(),
    private val onPassiveConversationReady: suspend () -> Unit = {},
    private val onVoiceWakeCommand: suspend (roomId: String, cameraId: String, transcript: String) -> Unit,
) : CameraSource, Closeable {
    override val sourceName: String = "xiaomi-miss-cs2-hub"

    private data class StreamWorkerState(
        val cameraId: String,
        val enableAudio: Boolean,
        val job: Job,
        val activeSession: AtomicReference<MiotMissCameraSession?> = AtomicReference(null),
        val activeOpus: AtomicReference<OpusStreamDecoder?> = AtomicReference(null),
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
        val maskGen: Long?,
        val bytes: ByteArray,
    )

    private val hubScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = kotlinx.coroutines.sync.Mutex()
    private val cacheLock = Any()
    private val closed = AtomicBoolean(false)
    private val workers = ConcurrentHashMap<String, StreamWorkerState>()
    private val telemetry = ConcurrentHashMap<String, LiveTelemetry>()
    private val latestKeyframes = ConcurrentHashMap<String, AnnexBKeyframeBundle>()
    private val decodedSnapshotCache = ConcurrentHashMap<String, CachedJpeg>()
    private val lastRoomVoiceAtMs = ConcurrentHashMap<String, Long>()
    private val passiveDigestJob = AtomicReference<Job?>(null)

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

        // Automatically enable keyframe egress when the owner checks a camera (respecting global zeroEgress kill switch).
        // Audio transcription runs strictly via local offline CPU ASR on desktop hosts — NEVER auto-enable cloud audio egress!
        val curPolicy = engine.worldSummary().egressPolicy
        val anyEnabled = engine.worldSummary().topology.cameras.any { it.enabled }
        if (!curPolicy.zeroEgress) {
            val nextPolicy = curPolicy.copy(
                allowKeyframeEgress = anyEnabled,
            )
            if (nextPolicy != curPolicy) {
                engine.setEgressPolicy(nextPolicy)
            }
        }
        syncStreamsWithTopology()
        return listCameraStatuses().first { it.cameraId == cameraId }
    }

    fun onPrivacyMasksChanged(cameraId: String) {
        synchronized(cacheLock) { decodedSnapshotCache.remove(cameraId) }
    }

    fun onAllPrivacyMasksReset() {
        synchronized(cacheLock) { decodedSnapshotCache.clear() }
    }

    fun onCameraRemoved(cameraId: String) {
        workers.remove(cameraId)?.cancelAndClose()
        latestKeyframes.remove(cameraId)
        decodedSnapshotCache.remove(cameraId)
        telemetry.remove(cameraId)
    }

    /**
     * Reconciles active CS2 workers with the current `SpatialTopology`, physical shutter sleep state,
     * and global perception pause flag. Starts newly checked cameras and immediately stops unchecked/sleeping ones.
     */
    suspend fun syncStreamsWithTopology() = syncMutex.withLock {
        if (closed.get()) return@withLock
        val paused = engine.isPerceptionPaused()
        val cams = engine.worldSummary().topology.cameras
        val desired = cams.filter { cam ->
            cam.enabled && !paused && !engine.isCameraShutterClosed(cam.id)
        }.associateBy { it.id }

        // Stop workers that are no longer desired OR whose audio listening flag changed
        for ((camId, state) in workers.entries.toList()) {
            val spec = desired[camId]
            val wantAudio = enableLegacyCameraAudioAsr && spec != null && !spec.audioMuted
            if (spec == null || state.enableAudio != wantAudio) {
                workers.remove(camId)?.cancelAndClose()
                if (spec == null) {
                    latestKeyframes.remove(camId)
                    decodedSnapshotCache.remove(camId)
                    updateTelemetry(camId, LiveTelemetry(connected = false))
                }
            }
        }

        // Start workers for newly desired cameras (and revive any worker whose coroutine terminated unexpectedly)
        for ((camId, spec) in desired) {
            val existing = workers[camId]
            if (existing != null && existing.job.isActive) continue
            val enableAudio = enableLegacyCameraAudioAsr && !spec.audioMuted
            val sessionRef = AtomicReference<MiotMissCameraSession?>(null)
            val opusRef = AtomicReference<OpusStreamDecoder?>(null)
            val job = hubScope.launch {
                runCameraStreamLoop(spec, enableAudio, sessionRef, opusRef)
            }
            workers[camId] = StreamWorkerState(camId, enableAudio, job, sessionRef, opusRef)
        }
    }

    override suspend fun captureMaskedSnapshot(cameraId: String): ByteArray? =
        captureInternal(cameraId, roiRect = null)

    override suspend fun captureMaskedRoiSnapshot(cameraId: String, roiRect: List<Float>): ByteArray? =
        captureInternal(cameraId, roiRect = roiRect)

    private suspend fun captureInternal(cameraId: String, roiRect: List<Float>?): ByteArray? {
        if (engine.isPerceptionPaused() || engine.isCameraShutterClosed(cameraId)) return null
        val initialSpec = engine.worldSummary().topology.cameras.firstOrNull { it.id == cameraId } ?: return null
        if (!initialSpec.enabled) return null

        // Ensure worker is running
        if (workers[cameraId]?.job?.isActive != true) {
            syncStreamsWithTopology()
        }

        // Wait briefly for initial fresh keyframe if stream just started
        val nowCheck = System.currentTimeMillis()
        var bundle = latestKeyframes[cameraId]?.takeIf { nowCheck - it.capturedAtMs <= MAX_LIVE_KEYFRAME_AGE_MS }
        if (bundle == null) {
            val deadline = System.currentTimeMillis() + 5_500L
            while (bundle == null && System.currentTimeMillis() < deadline) {
                if (engine.isPerceptionPaused() || engine.isCameraShutterClosed(cameraId)) return null
                delay(120L)
                val ts = System.currentTimeMillis()
                bundle = latestKeyframes[cameraId]?.takeIf { ts - it.capturedAtMs <= MAX_LIVE_KEYFRAME_AGE_MS }
            }
        }
        val ready = bundle ?: return null
        if (System.currentTimeMillis() - ready.capturedAtMs > MAX_LIVE_KEYFRAME_AGE_MS) return null
        if (engine.isPerceptionPaused() || engine.isCameraShutterClosed(cameraId)) return null

        // Return cached decoded full-frame JPEG if still fresh (< 1.5s, same keyframe, and same privacy mask gen!)
        val curMaskGen = keyframeCache?.currentCameraGeneration(cameraId)
        if (roiRect == null) {
            val cached = synchronized(cacheLock) { decodedSnapshotCache[cameraId] }
            val now = System.currentTimeMillis()
            if (cached != null &&
                cached.keyframeTsMs == ready.capturedAtMs &&
                cached.maskGen == curMaskGen &&
                (now - cached.decodedAtMs) < 1_500L
            ) {
                return cached.bytes
            }
        }

        // Read mask generation FIRST, then fetch the latest camera spec right before ffmpeg decoding so a
        // mask edit during the 5.5s keyframe wait can never pair an old mask with the new generation!
        val maskGenBefore = keyframeCache?.currentCameraGeneration(cameraId)
        val freshSpec = engine.worldSummary().topology.cameras.firstOrNull { it.id == cameraId } ?: return null
        if (!freshSpec.enabled || engine.isPerceptionPaused() || engine.isCameraShutterClosed(cameraId)) return null
        val masksSnapshot = freshSpec.privacyMasks
        val jpg = withContext(Dispatchers.IO) {
            decoder.decodeKeyframeToJpeg(
                bundle = ready,
                privacyMasks = masksSnapshot,
                roiRect = roiRect,
            )
        } ?: return null

        // Re-check camera authorization, shutter/pause state, AND mask generation atomically before caching/returning!
        val postSpec = engine.worldSummary().topology.cameras.firstOrNull { it.id == cameraId }
        if (postSpec == null || !postSpec.enabled || engine.isPerceptionPaused() || engine.isCameraShutterClosed(cameraId)) {
            return null
        }
        val accepted = synchronized(cacheLock) {
            val genNow = keyframeCache?.currentCameraGeneration(cameraId)
            if (maskGenBefore != null && genNow != maskGenBefore) {
                false
            } else {
                if (roiRect == null) {
                    decodedSnapshotCache[cameraId] = CachedJpeg(ready.capturedAtMs, System.currentTimeMillis(), genNow, jpg)
                }
                true
            }
        }
        return if (accepted) jpg else null
    }

    private suspend fun runCameraStreamLoop(
        spec: CameraSpec,
        enableAudio: Boolean,
        sessionRef: AtomicReference<MiotMissCameraSession?>,
        opusRef: AtomicReference<OpusStreamDecoder?>,
    ) {
        val did = resolveDidForCamera(spec)
        val backoffDelays = longArrayOf(3_000L, 6_000L, 15_000L, 30_000L)
        var attempt = 0
        val workerJob = currentCoroutineContext()[Job]
        val childSupervisor = SupervisorJob(workerJob)

        try {
            outerLoop@ while (currentCoroutineContext().isActive && !closed.get()) {
                if (engine.isPerceptionPaused() || engine.isCameraShutterClosed(spec.id)) {
                    latestKeyframes.remove(spec.id)
                    decodedSnapshotCache.remove(spec.id)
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
            var opusDecoder: OpusStreamDecoder? = null
            val vad = AdaptiveSpeechVad()
            var wasMutedByEcho = false
            val extractor = AnnexBKeyframeExtractor()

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

                fun handleDecodedPcm16k(pcm16k: ByteArray) {
                    if (workerJob?.isActive != true || closed.get()) return
                    val now = System.currentTimeMillis()
                    if (echoGuard.isMutedNow(now)) {
                        wasMutedByEcho = true
                        return
                    }
                    if (wasMutedByEcho) {
                        vad.reset()
                        wasMutedByEcho = false
                    }
                    val utterances = vad.feedPcm16k(pcm16k)
                    for (utt in utterances) {
                        if (workerJob.isActive && !closed.get()) {
                            hubScope.launch(childSupervisor) {
                                processSpokenUtterance(spec.id, utt)
                            }
                        }
                    }
                }

                while (currentCoroutineContext().isActive && !closed.get()) {
                    if (engine.isPerceptionPaused() || engine.isCameraShutterClosed(spec.id)) {
                        latestKeyframes.remove(spec.id)
                        decodedSnapshotCache.remove(spec.id)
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
                            latestKeyframes[spec.id] = kf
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
                            // Proactive zero-token 16×16 luma scene-change monitor (checks every 5s, emits VISION event on real motion)
                            if (now - lastMotionCheckMs >= 5_000L) {
                                lastMotionCheckMs = now
                                val liveCam = engine.worldSummary().topology.cameras.firstOrNull { it.id == spec.id }
                                if (liveCam != null && liveCam.enabled && !engine.isPerceptionPaused() && !engine.isCameraShutterClosed(spec.id)) {
                                    val grid = decoder.decodeLumaGrid16x16(kf, liveCam.privacyMasks)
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
                                                if (workerJob?.isActive == true && !closed.get()) {
                                                    hubScope.launch(childSupervisor) {
                                                        emitProactiveVisionEvent(capturedSpec, capturedKf, changed, now)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else if (enableAudio && pkt.isAudio && pkt.payload.isNotEmpty()) {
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
                                        onPcm16kChunk = ::handleDecodedPcm16k,
                                    )
                                    opusRef.set(opusDecoder)
                                }
                                opusDecoder.feedOpusPacket(pkt.payload, durationMs = 40)
                            }

                            MissMediaPacket.CODEC_PCMA -> {
                                val pcmRaw = G711ALawDecoder.decodeToPcm16Le(pkt.payload)
                                val pcm16k = if (pkt.audioSampleRate() == 8_000) upsample8kTo16k(pcmRaw) else pcmRaw
                                handleDecodedPcm16k(pcm16k)
                            }

                            MissMediaPacket.CODEC_PCM -> {
                                val pcm16k = if (pkt.audioSampleRate() == 8_000) upsample8kTo16k(pkt.payload) else pkt.payload
                                handleDecodedPcm16k(pcm16k)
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
                latestKeyframes.remove(spec.id)
                decodedSnapshotCache.remove(spec.id)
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
                latestKeyframes.remove(spec.id)
                decodedSnapshotCache.remove(spec.id)
                opusRef.set(null)
                sessionRef.set(null)
                runCatching { opusDecoder?.close() }
                runCatching { session?.close() }
            }
        }
        } finally {
            childSupervisor.cancel()
            if (workers[spec.id]?.job == workerJob) {
                workers.remove(spec.id)
            }
        }
    }

    private suspend fun emitProactiveVisionEvent(
        spec: CameraSpec,
        kf: AnnexBKeyframeBundle,
        changedBlocks: Int,
        capturedAtMs: Long,
    ) {
        if (closed.get() || engine.isPerceptionPaused() || engine.isCameraShutterClosed(spec.id)) return
        // Capture privacy-mask generation BEFORE reading masks & decoding to prevent TOCTOU stale-mask upload!
        val expectedGen = keyframeCache?.currentCameraGeneration(spec.id)
        val liveWorld = engine.worldSummary()
        val liveCam = liveWorld.topology.cameras.firstOrNull { it.id == spec.id }
        if (liveCam == null || !liveCam.enabled) return
        val masksSnapshot = liveCam.privacyMasks

        val jpg = withContext(Dispatchers.IO) {
            decoder.decodeKeyframeToJpeg(bundle = kf, privacyMasks = masksSnapshot)
        } ?: return

        val frameId = "proactive_${spec.id}_${capturedAtMs}"
        val ref = MediaRef(
            cameraId = spec.id,
            frameId = frameId,
            capturedAtMs = capturedAtMs,
            salienceScore = (changedBlocks / 256f).coerceIn(0.1f, 1f),
            privacyMasked = true,
        )
        keyframeCache?.let { cache ->
            val currentGen = cache.currentCameraGeneration(spec.id)
            if (expectedGen != null && currentGen != expectedGen) {
                return // Mask changed mid-decode: drop pre-mask frame immediately!
            }
            val retained = runCatching {
                cache.retainMaskedKeyframe(
                    mediaRef = ref,
                    maskedJpegBytes = jpg,
                    expectedGeneration = expectedGen ?: currentGen,
                )
            }.getOrNull()
            if (retained == null) return
        }
        val roomName = liveWorld.topology.roomName(liveCam.primaryRoom)
        runCatching {
            engine.ingestEvent(
                PerceptEventInput(
                    eventTimeMs = capturedAtMs,
                    roomId = liveCam.primaryRoom,
                    modality = Modality.VISION,
                    salience = Salience.PASSIVE,
                    source = liveCam.id,
                    summary = "${roomName}画面出现明显动态变化(${liveCam.name}, 变化区块=${changedBlocks}/256)",
                    payload = buildJsonObject {
                        put("camera_id", liveCam.id)
                        put("camera_name", liveCam.name)
                        put("changed_blocks", changedBlocks)
                    },
                    mediaRef = ref,
                ),
            )
        }
    }

    private suspend fun processSpokenUtterance(cameraId: String, pcm16k: ByteArray) {
        val capturedEndMs = System.currentTimeMillis()
        val utteranceDurationMs = (pcm16k.size / 32L).coerceAtLeast(0L)
        val utteranceStartedAtMs = (capturedEndMs - utteranceDurationMs).coerceAtMost(capturedEndMs)
        if (closed.get() || echoGuard.isMutedNow(capturedEndMs)) return
        // Re-check live camera authorization BEFORE invoking ASR
        val liveSpecBefore = engine.worldSummary().topology.cameras.firstOrNull { it.id == cameraId }
        if (liveSpecBefore == null || !liveSpecBefore.enabled || liveSpecBefore.audioMuted || engine.isPerceptionPaused()) {
            return
        }
        val transcript = runCatching { transcriber.transcribePcm16k(pcm16k) }.getOrDefault("").trim()
        if (transcript.length < 2) return
        if (echoGuard.isLikelySelfEcho(transcript, utteranceStartedAtMs)) return

        // Re-check live camera authorization AFTER ASR and BEFORE ingesting or waking Butler
        val liveWorld = engine.worldSummary()
        val liveSpec = liveWorld.topology.cameras.firstOrNull { it.id == cameraId }
        if (liveSpec == null || !liveSpec.enabled || liveSpec.audioMuted || engine.isPerceptionPaused()) {
            return
        }
        val roomName = liveWorld.topology.roomName(liveSpec.primaryRoom)
        val afterAsrMs = System.currentTimeMillis()
        val explicitWake = SpeakerEchoGuard.matchesExplicitButlerWake(transcript)
        val inFollowUp = echoGuard.isInFollowUpWindow(
            roomId = liveSpec.primaryRoom,
            utteranceStartedAtMs = utteranceStartedAtMs,
            capturedEndMs = capturedEndMs,
        )
        val followUpWake = !explicitWake && inFollowUp && SpeakerEchoGuard.hasSubstantiveFollowUpSpeech(transcript)
        if (inFollowUp) {
            // Consume current follow-up window (a new speaker reply will naturally open the next 20s window)
            echoGuard.clearFollowUpWindow(liveSpec.primaryRoom)
        }
        val wokeButler = explicitWake || followUpWake

        val ingested = runCatching {
            engine.ingestEvent(
                PerceptEventInput(
                    eventTimeMs = afterAsrMs,
                    roomId = liveSpec.primaryRoom,
                    modality = Modality.AUDIO,
                    salience = Salience.PASSIVE,
                    source = liveSpec.id,
                    summary = "听到${roomName}说话(${liveSpec.name}): $transcript",
                    payload = buildJsonObject {
                        put("camera_id", liveSpec.id)
                        put("camera_name", liveSpec.name)
                        put("transcript", transcript)
                        put("woke_butler", wokeButler)
                        if (followUpWake) put("follow_up_reply", true)
                    },
                ),
            )
        }.isSuccess

        // Only forward explicit wake-word commands to Butler if the event passed the engine's privacy gate!
        if (ingested) {
            lastRoomVoiceAtMs[liveSpec.primaryRoom] = System.currentTimeMillis()
            if (wokeButler) {
                passiveDigestJob.getAndSet(null)?.cancel()
                runCatching {
                    onVoiceWakeCommand(liveSpec.primaryRoom, liveSpec.id, transcript)
                }
            } else {
                // Debounced 90s passive conversation digest (runs strictly with SITUATION_OBSERVER_ONLY_TOOLS!)
                val prev = passiveDigestJob.get()
                if (prev == null || !prev.isActive) {
                    val job = hubScope.launch {
                        delay(90_000L)
                        if (!closed.get() && !engine.isPerceptionPaused()) {
                            runCatching { onPassiveConversationReady() }
                        }
                    }
                    passiveDigestJob.set(job)
                }
            }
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
