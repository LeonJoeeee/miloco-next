package com.miloco.host

import com.miloco.core.domain.CameraSource
import com.miloco.core.domain.Modality
import com.miloco.core.domain.PerceptEventInput
import com.miloco.core.domain.Salience
import com.miloco.core.domain.SpeechTranscriber
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.server.CameraLiveStatusDto
import com.miloco.core.server.MiotBridgeManager
import com.miloco.core.server.MiotMissCameraHub
import com.miloco.core.storage.KeyframeDiskCache
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Desktop/Linux live Xiaomi `MISS + CS2` camera hub backed by shared [MiotMissCameraHub]
 * plus opt-in legacy single-mic camera VAD + offline ASR (`--legacy-camera-asr`).
 */
class LiveCameraMediaHub(
    private val engine: MilocoEngine,
    private val miotBridge: MiotBridgeManager,
    private val decoder: FfmpegCameraDecoder = FfmpegCameraDecoder(),
    private val transcriber: SpeechTranscriber,
    private val keyframeCache: KeyframeDiskCache? = null,
    private val enableLegacyCameraAudioAsr: Boolean = false,
    val echoGuard: SpeakerEchoGuard = SpeakerEchoGuard(),
    private val onPassiveConversationReady: suspend () -> Unit = {},
    private val onProactiveFrameCaptured: ((cameraId: String, roomId: String, changedBlocks: Int, jpegBytes: ByteArray, capturedAtMs: Long) -> Unit)? = null,
    private val onVoiceWakeCommand: suspend (roomId: String, cameraId: String, transcript: String) -> Unit,
) : CameraSource, Closeable {
    override val sourceName: String = "xiaomi-miss-cs2-hub"

    private data class CameraAudioPipelineState(
        val vad: AdaptiveSpeechVad = AdaptiveSpeechVad(),
        @Volatile var wasMutedByEcho: Boolean = false,
    )

    private val audioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val closed = AtomicBoolean(false)
    private val audioStates = ConcurrentHashMap<String, CameraAudioPipelineState>()
    private val passiveDigestJob = AtomicReference<Job?>(null)

    private val sharedHub: MiotMissCameraHub = MiotMissCameraHub(
        engine = engine,
        miotBridge = miotBridge,
        decoder = decoder,
        keyframeCache = keyframeCache,
        enableCameraAudioStream = enableLegacyCameraAudioAsr,
        onDecodedCameraAudioPcm16k = ::handleDecodedPcm16k,
        onCameraAudioSessionReset = { camId -> audioStates.remove(camId) },
        onProactiveFrameCaptured = onProactiveFrameCaptured,
    )

    fun notifyRoomVoiceActivity(roomId: String?, timestampMs: Long = System.currentTimeMillis()) =
        sharedHub.notifyRoomVoiceActivity(roomId, timestampMs)

    suspend fun listCameraStatuses(): List<CameraLiveStatusDto> = sharedHub.listCameraStatuses()

    suspend fun updateCameraAccess(
        cameraId: String,
        enabled: Boolean,
        audioListening: Boolean,
    ): CameraLiveStatusDto = sharedHub.updateCameraAccess(cameraId, enabled, audioListening)

    fun onCameraRemoved(cameraId: String) {
        audioStates.remove(cameraId)
        sharedHub.onCameraRemoved(cameraId)
    }

    fun clearStreams() {
        sharedHub.clearStreams()
        audioStates.clear()
        passiveDigestJob.getAndSet(null)?.cancel()
        audioScope.coroutineContext.cancelChildren()
    }

    suspend fun syncStreamsWithTopology() = sharedHub.syncStreamsWithTopology()

    override suspend fun captureSnapshot(cameraId: String): ByteArray? =
        sharedHub.captureSnapshot(cameraId)

    override suspend fun captureTimestampedSnapshot(
        cameraId: String,
        nowMs: Long,
    ): com.miloco.core.domain.TimestampedCameraFrame? =
        sharedHub.captureTimestampedSnapshot(cameraId, nowMs)

    override suspend fun captureRoiSnapshot(cameraId: String, roiRect: List<Float>): ByteArray? =
        sharedHub.captureRoiSnapshot(cameraId, roiRect)

    private fun handleDecodedPcm16k(cameraId: String, pcm16k: ByteArray, generation: Long) {
        if (closed.get() || !enableLegacyCameraAudioAsr || generation != engine.currentPerceptionGeneration()) return
        val state = audioStates.computeIfAbsent(cameraId) { CameraAudioPipelineState() }
        val now = System.currentTimeMillis()
        if (echoGuard.isMutedNow(now)) {
            state.wasMutedByEcho = true
            return
        }
        if (state.wasMutedByEcho) {
            state.vad.reset()
            state.wasMutedByEcho = false
        }
        val utterances = state.vad.feedPcm16k(pcm16k)
        for (utt in utterances) {
            if (!closed.get()) {
                audioScope.launch {
                    processSpokenUtterance(cameraId, utt, generation)
                }
            }
        }
    }

    private suspend fun processSpokenUtterance(cameraId: String, pcm16k: ByteArray, generation: Long) {
        val capturedEndMs = System.currentTimeMillis()
        val utteranceDurationMs = (pcm16k.size / 32L).coerceAtLeast(0L)
        val utteranceStartedAtMs = (capturedEndMs - utteranceDurationMs).coerceAtMost(capturedEndMs)
        if (closed.get() || echoGuard.isMutedNow(capturedEndMs) || generation != engine.currentPerceptionGeneration()) return
        val liveSpecBefore = engine.worldSummary().topology.cameras.firstOrNull { it.id == cameraId }
        if (liveSpecBefore == null || !liveSpecBefore.enabled || liveSpecBefore.audioMuted || engine.isPerceptionPaused()) {
            return
        }
        val transcript = runCatching { transcriber.transcribePcm16k(pcm16k) }.getOrDefault("").trim()
        if (transcript.length < 2 || generation != engine.currentPerceptionGeneration()) return
        if (echoGuard.isLikelySelfEcho(transcript, utteranceStartedAtMs)) return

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
                expectedPerceptionGeneration = generation,
            )
        }.getOrNull() != null

        if (ingested && generation == engine.currentPerceptionGeneration()) {
            sharedHub.notifyRoomVoiceActivity(liveSpec.primaryRoom, System.currentTimeMillis())
            if (wokeButler) {
                passiveDigestJob.getAndSet(null)?.cancel()
                runCatching {
                    onVoiceWakeCommand(liveSpec.primaryRoom, liveSpec.id, transcript)
                }
            } else {
                val prev = passiveDigestJob.get()
                if (prev == null || !prev.isActive) {
                    val job = audioScope.launch {
                        delay(90_000L)
                        if (!closed.get() && !engine.isPerceptionPaused() && generation == engine.currentPerceptionGeneration()) {
                            runCatching { onPassiveConversationReady() }
                        }
                    }
                    passiveDigestJob.set(job)
                }
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        audioStates.clear()
        passiveDigestJob.getAndSet(null)?.cancel()
        audioScope.cancel()
        sharedHub.close()
    }
}
