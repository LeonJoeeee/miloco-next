package com.miloco.core.media

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.miloco.core.domain.CameraHealthState
import com.miloco.core.domain.CameraSource
import com.miloco.core.domain.CameraSpec
import com.miloco.core.domain.Modality
import com.miloco.core.domain.PerceptEventInput
import com.miloco.core.domain.Salience
import com.miloco.core.domain.SpatialTopology
import com.miloco.core.domain.SpeechTranscriber
import com.miloco.core.domain.ThermalStage
import com.miloco.core.fusion.AcousticSegment
import com.miloco.core.fusion.AdaptiveAcousticGate
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Android `Bitmap` JPEG encoder + `CameraSource` + foreground `CameraX` / `AudioRecord` VAD runner.
 * Enforces:
 * - Pre-buffer `#000000` solid-black privacy masking (`VisionFrameGatePipeline`);
 * - 3-stage `BatteryManager` thermal throttling (`NORMAL` 1fps / `THROTTLED` 0.5fps / `CRITICAL >42°C` paused);
 * - Foreground-only local `CameraX` & `AudioRecord` binding (`docs/architecture.md` §6.3);
 * - Autonomous periodic sampling of registered LAN HTTP/go2rtc RTSP-snapshot camera streams.
 */
class AndroidMaskedCameraHub(
    val pipeline: VisionFrameGatePipeline = VisionFrameGatePipeline(),
    private val topologyProvider: () -> SpatialTopology,
    private val thermalStageProvider: () -> ThermalStage = { ThermalStage.NORMAL },
    private val perceptionPausedProvider: () -> Boolean = { false },
    private val cameraShutterClosedProvider: (String) -> Boolean = { false },
    private val onSignificantFrameEvent: (suspend (PerceptEventInput) -> Unit)? = null,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build(),
) : CameraSource, java.io.Closeable {
    override val sourceName: String = "android-masked-camera-hub"
    private val cameraSnapshotUrls = ConcurrentHashMap<String, String>()
    private val lastAnalyzedAtMs = ConcurrentHashMap<String, Long>()
    private val cameraExecutor = Executors.newSingleThreadExecutor()

    override fun close() {
        runCatching { cameraExecutor.shutdownNow() }
    }

    fun registerSnapshotUrl(cameraId: String, httpSnapshotUrl: String) {
        val clean = httpSnapshotUrl.trim()
        if (clean.isEmpty()) {
            cameraSnapshotUrls.remove(cameraId)
        } else {
            cameraSnapshotUrls[cameraId] = clean
        }
    }

    fun listRegisteredSnapshotUrls(): Map<String, String> = HashMap(cameraSnapshotUrls)

    fun onPrivacyMasksChanged(cameraId: String) {
        pipeline.clearCameraBaseline(cameraId)
    }

    fun onCameraRemoved(cameraId: String) {
        cameraSnapshotUrls.remove(cameraId)
        lastAnalyzedAtMs.remove(cameraId)
        pipeline.clearCameraBaseline(cameraId)
    }

    fun onAllPrivacyMasksReset() {
        pipeline.clearAllBaselines()
    }

    fun cameraHealthState(
        cameraId: String,
        spec: CameraSpec?,
        nowMs: Long = System.currentTimeMillis(),
    ): CameraHealthState {
        if (spec != null && !spec.enabled) return CameraHealthState.OFFLINE_OR_IDLE
        if (cameraShutterClosedProvider(cameraId)) return CameraHealthState.SHUTTER_SLEEP
        val latest = pipeline.ringBuffer.latestForCamera(cameraId)
        return if (latest != null && (nowMs - latest.mediaRef.capturedAtMs) <= 60_000L) {
            CameraHealthState.ONLINE
        } else {
            CameraHealthState.OFFLINE_OR_IDLE
        }
    }

    /**
     * Background sampler for registered LAN HTTP/go2rtc RTSP-snapshot camera endpoints:
     * autonomously detects 16x16 block visual diffs and emits `Modality.VISION` events while keeping
     * zero-diff frames purely in `MaskedFrameRingBuffer` RAM.
     */
    fun launchNetworkCameraSampler(scope: CoroutineScope): Job = scope.launch(Dispatchers.IO) {
        while (isActive) {
            val stage = thermalStageProvider()
            if (perceptionPausedProvider() || stage == ThermalStage.CRITICAL || cameraSnapshotUrls.isEmpty()) {
                delay(3_000L)
                continue
            }
            for ((camId, url) in cameraSnapshotUrls.entries.toList()) {
                val spec = findCameraSpec(camId)
                // Fail-closed: removed or disabled cameras NEVER poll or ingest unmasked frames!
                if (spec != null && spec.enabled && !cameraShutterClosedProvider(camId)) {
                    runCatching { fetchAndMaskHttpSnapshot(camId, spec, url) }
                }
            }
            val sleepMs = pipeline.recommendedNetworkPollIntervalMs(stage)
            delay(sleepMs)
        }
    }

    /**
     * Binds on-device `CameraX` (`ImageAnalysis`) strictly while a foreground `LifecycleOwner` (`MainActivity`)
     * is active and `CAMERA` permission has been granted (`docs/architecture.md` §6.3).
     */
    fun bindForegroundCameraX(
        context: Context,
        lifecycleOwner: LifecycleOwner,
        scope: CoroutineScope,
        cameraId: String = "cam_living",
        preferFrontCamera: Boolean = true,
        onStatus: (String) -> Unit = {},
    ) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            onStatus("尚未授予相机权限")
            return
        }
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener(
            {
                runCatching {
                    val provider = future.get()
                    provider.unbindAll()
                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                    analysis.setAnalyzer(
                        cameraExecutor,
                        buildCameraXAnalyzer(cameraId) { ev ->
                            scope.launch { onSignificantFrameEvent?.invoke(ev) }
                        },
                    )
                    val primarySelector = if (preferFrontCamera) {
                        CameraSelector.DEFAULT_FRONT_CAMERA
                    } else {
                        CameraSelector.DEFAULT_BACK_CAMERA
                    }
                    val selector = if (provider.hasCamera(primarySelector)) {
                        primarySelector
                    } else {
                        CameraSelector.DEFAULT_BACK_CAMERA
                    }
                    provider.bindToLifecycle(lifecycleOwner, selector, analysis)
                    onStatus("本机 CameraX 前置隐私涂黑采样已启动 ($cameraId)")
                }.onFailure { e ->
                    onStatus("CameraX 绑定失败: ${e.message}")
                }
            },
            ContextCompat.getMainExecutor(context),
        )
    }

    fun unbindForegroundCameraX(context: Context) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener(
            { runCatching { future.get().unbindAll() } },
            ContextCompat.getMainExecutor(context),
        )
    }

    /**
     * Zero-model host microphone acoustic capture (`AudioRecord` 16kHz Mono PCM16LE -> shared [AdaptiveAcousticGate])
     * delivering raw 16kHz PCM segments (speech + high-energy hazard transients) directly to `Gemma 4 E4B` FastQA.
     * Requires `RECORD_AUDIO` runtime permission and explicit user opt-in; pauses automatically under
     * `perceptionPaused`, `ThermalStage.CRITICAL`, or active room speaker TTS playback (`echoGuard`).
     */
    @SuppressLint("MissingPermission")
    fun launchHostAcousticGateLoop(
        scope: CoroutineScope,
        context: Context,
        acousticGate: AdaptiveAcousticGate,
        sourceId: String = "android_host_mic",
        roomId: String = "living_room",
        enabledProvider: () -> Boolean = { true },
        onRecorderStateChanged: ((recording: Boolean, errorMessage: String?) -> Unit)? = null,
        onAcousticSegment: suspend (roomId: String, sourceId: String, segment: AcousticSegment) -> Unit,
    ): Job? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            onRecorderStateChanged?.invoke(false, "未授予麦克风权限")
            return null
        }
        val sampleRate = 16_000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            onRecorderStateChanged?.invoke(false, "本机音频采集参数不可用")
            return null
        }

        return scope.launch(Dispatchers.IO) {
            val recorder = runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf * 2, 6_400),
                )
            }.getOrNull()
            if (recorder == null || recorder.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { recorder?.release() }
                onRecorderStateChanged?.invoke(false, "AudioRecord 初始化失败或麦克风被占用")
                return@launch
            }

            val chunkBytes = ByteArray(640) // 20ms @ 16kHz s16le mono
            var isRecording = false
            try {
                while (isActive) {
                    val stage = thermalStageProvider()
                    val paused = perceptionPausedProvider() || !enabledProvider()
                    if (paused || stage == ThermalStage.CRITICAL) {
                        if (isRecording) {
                            runCatching { recorder.stop() }
                            isRecording = false
                            onRecorderStateChanged?.invoke(false, null)
                        }
                        acousticGate.reset()
                        delay(1_000L)
                        continue
                    }
                    if (!isRecording) {
                        val started = runCatching { recorder.startRecording() }.isSuccess &&
                            recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING
                        if (started) {
                            isRecording = true
                            onRecorderStateChanged?.invoke(true, null)
                        } else {
                            onRecorderStateChanged?.invoke(false, "麦克风未能进入录音态，正在重试")
                            delay(1_000L)
                            continue
                        }
                    }
                    val readBytes = recorder.read(chunkBytes, 0, chunkBytes.size)
                    if (readBytes <= 0) {
                        delay(20L)
                        continue
                    }
                    val slice = if (readBytes == chunkBytes.size) chunkBytes.copyOf() else chunkBytes.copyOf(readBytes)
                    val segments = acousticGate.feedPcm16k(
                        pcmBytes = slice,
                        nowMs = System.currentTimeMillis(),
                        perceptionPaused = false,
                        thermalStage = stage,
                        roomId = roomId,
                    )
                    for (seg in segments) {
                        runCatching { onAcousticSegment(roomId, sourceId, seg) }
                    }
                }
            } finally {
                if (isRecording) runCatching { recorder.stop() }
                runCatching { recorder.release() }
                onRecorderStateChanged?.invoke(false, null)
            }
        }
    }

    /**
     * Validates a draft HTTP snapshot URL on demand WITHOUT persisting/registering it, WITHOUT mutating
     * the RAM ring buffer or motion baseline, and WITHOUT triggering proactive Butler wake events!
     */
    suspend fun testDraftSnapshotUrl(cameraId: String, draftUrl: String): ByteArray? = withContext(Dispatchers.IO) {
        val clean = draftUrl.trim()
        if (clean.isEmpty()) return@withContext null
        if (perceptionPausedProvider() || thermalStageProvider() == ThermalStage.CRITICAL || cameraShutterClosedProvider(cameraId)) {
            return@withContext null
        }
        val initialSpec = findCameraSpec(cameraId)
        if (initialSpec == null || !initialSpec.enabled) return@withContext null
        val rawBytes = runCatching {
            val req = Request.Builder().url(clean).get().build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.bytes()
            }
        }.getOrNull() ?: return@withContext null

        val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return@withContext null
        val w = decoded.width
        val h = decoded.height
        val pixels = IntArray(w * h)
        decoded.getPixels(pixels, 0, w, 0, 0, w, h)
        decoded.recycle()

        val maskEpoch = pipeline.currentMaskEpoch(cameraId)
        val latestSpec = findCameraSpec(cameraId)
        if (latestSpec == null || !latestSpec.enabled || perceptionPausedProvider() || cameraShutterClosedProvider(cameraId)) {
            return@withContext null
        }
        PreBufferPrivacyMasker.maskArgbPixelsInPlace(pixels, w, h, latestSpec.privacyMasks)
        val maskedJpeg = encodeArgbToJpeg(pixels, w, h)
        if (pipeline.currentMaskEpoch(cameraId) != maskEpoch) return@withContext null
        maskedJpeg
    }

    override suspend fun captureMaskedSnapshot(cameraId: String): ByteArray? {
        if (perceptionPausedProvider() || thermalStageProvider() == ThermalStage.CRITICAL || cameraShutterClosedProvider(cameraId)) {
            return null
        }
        val spec = findCameraSpec(cameraId)
        // Fail-closed: deleted or disabled cameras NEVER capture or serve frames!
        if (spec == null || !spec.enabled) {
            return null
        }

        val url = cameraSnapshotUrls[cameraId]
        if (!url.isNullOrBlank()) {
            val fresh = fetchAndMaskHttpSnapshot(cameraId, spec, url)
            if (fresh != null) return fresh
        }
        val latest = pipeline.ringBuffer.latestForCamera(cameraId) ?: return null
        val ageMs = System.currentTimeMillis() - latest.mediaRef.capturedAtMs
        return if (ageMs in 0L..MAX_RING_BUFFER_FRESHNESS_MS) latest.maskedJpegBytes else null
    }

    override suspend fun captureMaskedRoiSnapshot(cameraId: String, roiRect: List<Float>): ByteArray? =
        withContext(Dispatchers.IO) {
            val maskedFullJpeg = captureMaskedSnapshot(cameraId) ?: return@withContext null
            if (roiRect.size < 4) return@withContext maskedFullJpeg
            val decoded = BitmapFactory.decodeByteArray(maskedFullJpeg, 0, maskedFullJpeg.size) ?: return@withContext maskedFullJpeg
            val w = decoded.width
            val h = decoded.height
            val pixels = IntArray(w * h)
            decoded.getPixels(pixels, 0, w, 0, 0, w, h)
            decoded.recycle()
            val cropped = MaskedRoiCropper.cropMaskedArgb(pixels, w, h, roiRect)
            encodeArgbToJpeg(cropped.argbPixels, cropped.width, cropped.height, quality = 85)
        }

    fun buildCameraXAnalyzer(
        cameraId: String,
        onDispatchEvent: (PerceptEventInput) -> Unit,
    ): ImageAnalysis.Analyzer = ImageAnalysis.Analyzer { imageProxy ->
        imageProxy.use { proxy ->
            val stage = thermalStageProvider()
            if (perceptionPausedProvider() || stage == ThermalStage.CRITICAL || cameraShutterClosedProvider(cameraId)) return@use
            val spec = findCameraSpec(cameraId)
            // Fail-closed: deleted or disabled camera must immediately stop analyzing frames!
            if (spec == null || !spec.enabled) return@use

            val now = System.currentTimeMillis()
            val minIntervalMs = if (stage == ThermalStage.THROTTLED) 2_000L else 1_000L
            val prev = lastAnalyzedAtMs[cameraId] ?: 0L
            if (now - prev < minIntervalMs) return@use
            lastAnalyzedAtMs[cameraId] = now

            val bmp = runCatching { proxy.toBitmap() }.getOrNull() ?: return@use
            val w = bmp.width
            val h = bmp.height
            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, 0, 0, w, h)
            bmp.recycle()

            val maskEpoch = pipeline.currentMaskEpoch(cameraId)
            val latestSpec = findCameraSpec(cameraId)
            if (latestSpec == null || !latestSpec.enabled) return@use
            val outcome = pipeline.processRawFrame(
                cameraId = cameraId,
                roomId = latestSpec.primaryRoom,
                argbPixels = pixels,
                width = w,
                height = h,
                masks = latestSpec.privacyMasks,
                capturedAtMs = now,
                expectedMaskEpoch = maskEpoch,
                jpegEncoder = ::encodeArgbToJpeg,
            )
            if (outcome is FrameGateOutcome.SignificantVisualDiff) {
                onDispatchEvent(outcome.eventInput)
            }
        }
    }

    private suspend fun fetchAndMaskHttpSnapshot(
        cameraId: String,
        spec: CameraSpec?,
        snapshotUrl: String,
    ): ByteArray? = withContext(Dispatchers.IO) {
        val rawBytes = runCatching {
            val req = Request.Builder().url(snapshotUrl).get().build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.bytes()
            }
        }.getOrNull() ?: return@withContext null

        val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return@withContext null
        val w = decoded.width
        val h = decoded.height
        val pixels = IntArray(w * h)
        decoded.getPixels(pixels, 0, w, 0, 0, w, h)
        decoded.recycle()

        // Capture mask epoch BEFORE reading latest camera spec so any concurrent mask tightening atomically drops stale frames!
        val maskEpoch = pipeline.currentMaskEpoch(cameraId)
        val latestSpec = findCameraSpec(cameraId)
        if (latestSpec == null || !latestSpec.enabled) {
            return@withContext null
        }

        val outcome = pipeline.processRawFrame(
            cameraId = cameraId,
            roomId = latestSpec.primaryRoom,
            argbPixels = pixels,
            width = w,
            height = h,
            masks = latestSpec.privacyMasks,
            expectedMaskEpoch = maskEpoch,
            jpegEncoder = ::encodeArgbToJpeg,
        )
        if (outcome is FrameGateOutcome.SignificantVisualDiff) {
            onSignificantFrameEvent?.invoke(outcome.eventInput)
        }
        if (pipeline.currentMaskEpoch(cameraId) != maskEpoch) return@withContext null
        val mediaRef = when (outcome) {
            is FrameGateOutcome.SignificantVisualDiff -> outcome.mediaRef
            is FrameGateOutcome.BufferedInRamOnly -> outcome.mediaRef
        }
        pipeline.ringBuffer.findFrameBytesByRef(mediaRef)
    }

    private fun findCameraSpec(cameraId: String): CameraSpec? =
        topologyProvider().cameras.firstOrNull { it.id == cameraId }

    companion object {
        private const val MAX_RING_BUFFER_FRESHNESS_MS = 20_000L

        fun encodeArgbToJpeg(argbPixels: IntArray, width: Int, height: Int, quality: Int = 82): ByteArray {
            val bmp = Bitmap.createBitmap(argbPixels, width, height, Bitmap.Config.ARGB_8888)
            return try {
                val out = ByteArrayOutputStream(16_384)
                bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
                out.toByteArray()
            } finally {
                bmp.recycle()
            }
        }
    }
}
