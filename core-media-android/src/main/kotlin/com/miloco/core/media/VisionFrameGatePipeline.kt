package com.miloco.core.media

import com.miloco.core.domain.MediaRef
import com.miloco.core.domain.Modality
import com.miloco.core.domain.PerceptEventInput
import com.miloco.core.domain.Salience
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Local ROI cropper (`inspect_camera(cameraId, roiRect)`).
 */
object RoiCropper {
    data class CroppedFrame(
        val argbPixels: IntArray,
        val width: Int,
        val height: Int,
        val clampedRect: List<Float>,
    )

    fun cropArgb(
        argbPixels: IntArray,
        width: Int,
        height: Int,
        roiRect: List<Float>,
    ): CroppedFrame {
        require(width > 0 && height > 0 && argbPixels.size >= width * height) {
            "Invalid frame dimensions ${width}x$height"
        }
        require(roiRect.size >= 4) { "roiRect 必须包含 [x, y, w, h] 4 个归一化坐标" }
        val nx = roiRect[0].coerceIn(0f, 0.90f)
        val ny = roiRect[1].coerceIn(0f, 0.90f)
        val nw = roiRect[2].coerceIn(0.10f, 1f - nx)
        val nh = roiRect[3].coerceIn(0.10f, 1f - ny)

        val x0 = (nx * width).toInt().coerceIn(0, width - 1)
        val y0 = (ny * height).toInt().coerceIn(0, height - 1)
        val x1 = ((nx + nw) * width).roundToInt().coerceIn(x0 + 1, width)
        val y1 = ((ny + nh) * height).roundToInt().coerceIn(y0 + 1, height)
        val cw = (x1 - x0).coerceAtLeast(1)
        val ch = (y1 - y0).coerceAtLeast(1)

        val out = IntArray(cw * ch)
        for (ry in 0 until ch) {
            System.arraycopy(argbPixels, (y0 + ry) * width + x0, out, ry * cw, cw)
        }
        return CroppedFrame(
            argbPixels = out,
            width = cw,
            height = ch,
            clampedRect = listOf(nx, ny, nw, nh),
        )
    }
}

data class FrameEntry(
    val mediaRef: MediaRef,
    val jpegBytes: ByteArray,
)

/**
 * Bounded per-camera RAM ring buffer of JPEG keyframes (`24` frames/camera).
 * Static/low-diff frames live ONLY here in RAM and NEVER hit SQLite WAL (`STATE.md` `[DEAD END]` #4).
 */
class FrameRingBuffer(
    private val maxFramesPerCamera: Int = 24,
) {
    private val buffers = ConcurrentHashMap<String, ArrayDeque<FrameEntry>>()

    fun pushFrame(mediaRef: MediaRef, jpegBytes: ByteArray) {
        val deque = buffers.getOrPut(mediaRef.cameraId) { ArrayDeque(maxFramesPerCamera + 1) }
        synchronized(deque) {
            while (deque.size >= maxFramesPerCamera) {
                deque.pollFirst()
            }
            deque.addLast(FrameEntry(mediaRef, jpegBytes))
        }
    }

    fun latestForCamera(cameraId: String): FrameEntry? {
        val deque = buffers[cameraId] ?: return null
        return synchronized(deque) { deque.peekLast() }
    }

    fun findFrameBytes(cameraId: String, frameId: String): ByteArray? {
        val deque = buffers[cameraId] ?: return null
        return synchronized(deque) {
            deque.firstOrNull { it.mediaRef.frameId == frameId }?.jpegBytes
        }
    }

    fun findFrameBytesByRef(ref: MediaRef): ByteArray? = findFrameBytes(ref.cameraId, ref.frameId)

    /** Drops all buffered frames for this camera. */
    fun purgeCamera(cameraId: String) {
        buffers.remove(cameraId)?.let { deque ->
            synchronized(deque) { deque.clear() }
        }
    }

    fun purgeAll() {
        val keys = buffers.keys.toList()
        for (k in keys) {
            purgeCamera(k)
        }
    }

    fun bufferedCount(cameraId: String): Int {
        val deque = buffers[cameraId] ?: return 0
        return synchronized(deque) { deque.size }
    }
}

sealed interface FrameGateOutcome {
    /** Zero/low block diff or filtered global light switch: stored ONLY in `FrameRingBuffer` RAM; zero SQLite WAL writes! */
    data class BufferedInRamOnly(
        val mediaRef: MediaRef,
        val changedBlockRatio: Float,
        val filteredReason: String? = null,
    ) : FrameGateOutcome

    /** Significant `16x16` block luminance diff: ready for `MilocoEngine.ingestEvent`! */
    data class SignificantVisualDiff(
        val mediaRef: MediaRef,
        val changedBlockRatio: Float,
        val eventInput: PerceptEventInput,
        val motionHoldActive: Boolean = false,
    ) : FrameGateOutcome
}

private data class BlockDiffStats(
    val changedRatio: Float,
    val sameSignFraction: Float,
    val meanDelta: Double,
    val deltaStdDev: Double,
    val validBlocks: Int,
)

/**
 * L0 `16x16` Block Luminance Frame-Diff Pipeline (`docs/architecture.md` §1.4):
 * - Rejects stale in-flight frames after camera removal, pause, or snapshot import;
 * - Filters uniform whole-room light-switch luminance jumps (`LIGHT_SWITCH_GLOBAL_LUMA`) without waking Butler;
 * - Maintains per-camera visual motion hold hysteresis (`motionHoldDurationMs`) to avoid flicker oscillation.
 */
class VisionFrameGatePipeline(
    val ringBuffer: FrameRingBuffer = FrameRingBuffer(),
    private val gridSize: Int = 16,
    private val perBlockLumaDeltaThreshold: Int = 14,
    private val changedBlocksFractionThreshold: Float = 0.05f,
    private val motionHoldDurationMs: Long = 8_000L,
) {
    private val previousGrids = ConcurrentHashMap<String, IntArray>()
    private val generationByCamera = ConcurrentHashMap<String, AtomicLong>()
    private val globalGeneration = AtomicLong(0L)
    private val lastMotionActiveAtMs = ConcurrentHashMap<String, Long>()
    private val frameCommitLock = Any()

    fun currentCameraGeneration(cameraId: String): Long =
        globalGeneration.get() + generationByCamera.computeIfAbsent(cameraId) { AtomicLong(0L) }.get()

    fun isMotionHoldActive(cameraId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val prev = lastMotionActiveAtMs[cameraId] ?: return false
        return (nowMs - prev) in 0L..motionHoldDurationMs
    }

    fun anyMotionHoldActive(nowMs: Long = System.currentTimeMillis()): Boolean =
        lastMotionActiveAtMs.values.any { prev -> (nowMs - prev) in 0L..motionHoldDurationMs }

    /**
     * Adaptive LAN camera polling cadence driven by thermal stage + 8-second motion hold hysteresis:
     * polls at 1.0s burst cadence while any camera has active motion hold (avoiding missed gestures/falls),
     * relaxing to 2.5s idle cadence once stillness resumes to protect battery & Wi-Fi radio.
     */
    fun recommendedNetworkPollIntervalMs(
        stage: com.miloco.core.domain.ThermalStage,
        nowMs: Long = System.currentTimeMillis(),
    ): Long = when (stage) {
        com.miloco.core.domain.ThermalStage.CRITICAL -> 3_000L
        com.miloco.core.domain.ThermalStage.THROTTLED -> 5_000L
        com.miloco.core.domain.ThermalStage.NORMAL -> if (anyMotionHoldActive(nowMs)) 1_000L else 2_500L
    }

    fun clearCameraBaseline(cameraId: String) {
        synchronized(frameCommitLock) {
            generationByCamera.computeIfAbsent(cameraId) { AtomicLong(0L) }.incrementAndGet()
            previousGrids.remove(cameraId)
            lastMotionActiveAtMs.remove(cameraId)
            ringBuffer.purgeCamera(cameraId)
        }
    }

    fun clearAllBaselines() {
        synchronized(frameCommitLock) {
            globalGeneration.incrementAndGet()
            previousGrids.clear()
            lastMotionActiveAtMs.clear()
            ringBuffer.purgeAll()
        }
    }

    fun processRawFrame(
        cameraId: String,
        roomId: String?,
        argbPixels: IntArray,
        width: Int,
        height: Int,
        capturedAtMs: Long = System.currentTimeMillis(),
        frameId: String = "frm_${capturedAtMs}_${UUID.randomUUID().toString().take(6)}",
        expectedGeneration: Long? = null,
        jpegEncoder: (IntArray, Int, Int) -> ByteArray,
    ): FrameGateOutcome {
        val jpegBytes = jpegEncoder(argbPixels, width, height)
        val currentGrid = computeBlockLuminanceGrid(argbPixels, width, height)

        var changedRatio = 0f
        var diffStats = BlockDiffStats(0f, 0f, 0.0, 0.0, 0)
        var prevGrid: IntArray? = null
        val staleDrop: Boolean
        val mediaRef: MediaRef
        synchronized(frameCommitLock) {
            val liveGeneration = currentCameraGeneration(cameraId)
            if (expectedGeneration != null && liveGeneration != expectedGeneration) {
                staleDrop = true
                mediaRef = MediaRef(
                    cameraId = cameraId,
                    frameId = frameId,
                    capturedAtMs = capturedAtMs,
                    salienceScore = 0f,
                    captionHint = "缓存已重置，已丢弃旧帧",
                )
            } else {
                staleDrop = false
                prevGrid = previousGrids.put(cameraId, currentGrid)
                if (prevGrid != null) {
                    diffStats = computeBlockDiffStats(prevGrid!!, currentGrid)
                    changedRatio = diffStats.changedRatio
                }
                mediaRef = MediaRef(
                    cameraId = cameraId,
                    frameId = frameId,
                    capturedAtMs = capturedAtMs,
                    salienceScore = changedRatio.coerceIn(0f, 1f),
                    captionHint = "显著关键帧 (16x16 块帧差 ${(changedRatio * 100).roundToInt()}%)",
                )
                ringBuffer.pushFrame(mediaRef, jpegBytes)
            }
        }

        if (staleDrop || prevGrid == null || changedRatio < changedBlocksFractionThreshold) {
            return FrameGateOutcome.BufferedInRamOnly(mediaRef = mediaRef, changedBlockRatio = changedRatio)
        }

        // Light-switch global luminance jump filter:
        // When a ceiling light turns on/off, almost every block shifts in the SAME direction with low spatial variance!
        val isUniformLightSwitch = diffStats.validBlocks >= 16 &&
            diffStats.changedRatio >= 0.72f &&
            diffStats.sameSignFraction >= 0.88f &&
            diffStats.deltaStdDev < 18.0 &&
            abs(diffStats.meanDelta) >= perBlockLumaDeltaThreshold
        if (isUniformLightSwitch) {
            return FrameGateOutcome.BufferedInRamOnly(
                mediaRef = mediaRef,
                changedBlockRatio = changedRatio,
                filteredReason = "LIGHT_SWITCH_GLOBAL_LUMA",
            )
        }

        val prevMotionTs = lastMotionActiveAtMs.put(cameraId, capturedAtMs)
        val holdActive = prevMotionTs != null && (capturedAtMs - prevMotionTs) in 0L..motionHoldDurationMs

        val event = PerceptEventInput(
            eventTimeMs = capturedAtMs,
            roomId = roomId,
            modality = Modality.VISION,
            salience = Salience.URGENT,
            source = cameraId,
            summary = "摄像头 $cameraId 检测到画面显著变化（块级帧差 ${(changedRatio * 100).roundToInt()}%）",
            payload = buildJsonObject {
                put("camera_id", cameraId)
                put("changed_block_ratio", changedRatio)
                put("motion_hold_active", holdActive)
            },
            mediaRef = mediaRef,
        )
        return FrameGateOutcome.SignificantVisualDiff(
            mediaRef = mediaRef,
            changedBlockRatio = changedRatio,
            eventInput = event,
            motionHoldActive = holdActive,
        )
    }

    private fun computeBlockLuminanceGrid(
        argbPixels: IntArray,
        width: Int,
        height: Int,
    ): IntArray {
        val grid = IntArray(gridSize * gridSize) { -1 }
        for (by in 0 until gridSize) {
            val y0 = (by * height) / gridSize
            val y1 = ((by + 1) * height) / gridSize
            for (bx in 0 until gridSize) {
                val x0 = (bx * width) / gridSize
                val x1 = ((bx + 1) * width) / gridSize
                var sumLuma = 0L
                var count = 0
                for (y in y0 until y1) {
                    val row = y * width
                    for (x in x0 until x1) {
                        val px = argbPixels[row + x]
                        val r = (px ushr 16) and 0xFF
                        val g = (px ushr 8) and 0xFF
                        val b = px and 0xFF
                        sumLuma += (77 * r + 150 * g + 29 * b) ushr 8
                        count += 1
                    }
                }
                grid[by * gridSize + bx] = if (count > 0) (sumLuma / count).toInt() else -1
            }
        }
        return grid
    }

    private fun computeBlockDiffStats(prev: IntArray, curr: IntArray): BlockDiffStats {
        var validBlocks = 0
        var changedBlocks = 0
        var posCount = 0
        var negCount = 0
        var sumDelta = 0.0
        var sumSqDelta = 0.0
        for (i in curr.indices) {
            if (prev[i] < 0 || curr[i] < 0) continue
            validBlocks += 1
            val delta = curr[i] - prev[i]
            sumDelta += delta
            sumSqDelta += delta.toDouble() * delta.toDouble()
            if (delta > 0) posCount += 1 else if (delta < 0) negCount += 1
            if (abs(delta) >= perBlockLumaDeltaThreshold) {
                changedBlocks += 1
            }
        }
        if (validBlocks == 0) return BlockDiffStats(0f, 0f, 0.0, 0.0, 0)
        val mean = sumDelta / validBlocks
        val variance = ((sumSqDelta / validBlocks) - mean * mean).coerceAtLeast(0.0)
        val sameSign = maxOf(posCount, negCount).toFloat() / validBlocks.toFloat()
        return BlockDiffStats(
            changedRatio = changedBlocks.toFloat() / validBlocks.toFloat(),
            sameSignFraction = sameSign,
            meanDelta = mean,
            deltaStdDev = sqrt(variance),
            validBlocks = validBlocks,
        )
    }
}

sealed interface VadChunkOutcome {
    data object MutedDrop : VadChunkOutcome
    data class SilenceDrop(val rmsDbfs: Double) : VadChunkOutcome
    data class BufferingSpeech(val rmsDbfs: Double, val accumulatedMs: Long) : VadChunkOutcome
    data class UtteranceReady(
        val pcm16LeBytes: ByteArray,
        val durationMs: Long,
        val peakDbfs: Double,
    ) : VadChunkOutcome
}

/**
 * Optional neural speech-probability hook (e.g., ~2MB MIT `silero_vad.onnx` via ONNX Runtime)
 * that plugs cleanly into `AudioSilenceAndVadGate` to reject TV/AC/fan non-speech background noise.
 * Returns `null` when no neural model is loaded so the gate seamlessly uses calibrated RMS + ZCR fallback.
 */
fun interface NeuralSpeechProbScorer {
    fun speechProbability(pcm16Samples: ShortArray, sampleRateHz: Int): Float?
}

/**
 * Room/Time Audio Mute Gate + RMS dBFS Energy Gate + Optional Neural VAD + Voice Activity Segmenter (`docs/architecture.md` §2.1).
 */
class AudioSilenceAndVadGate(
    private val silenceThresholdDbfs: Double = -42.0,
    private val minSpeechChunks: Int = 3,
    private val hangoverSilenceMs: Long = 500L,
    private val maxUtteranceMs: Long = 12_000L,
    @Volatile var neuralScorer: NeuralSpeechProbScorer? = null,
    private val neuralProbThreshold: Float = 0.50f,
) {
    private class StreamState {
        val pcmOut = ByteArrayOutputStream()
        var activeChunks = 0
        var totalAccumulatedMs = 0L
        var lastActiveAtMs = 0L
        var peakDbfs = -100.0

        fun reset() {
            pcmOut.reset()
            activeChunks = 0
            totalAccumulatedMs = 0L
            lastActiveAtMs = 0L
            peakDbfs = -100.0
        }
    }

    private val states = ConcurrentHashMap<String, StreamState>()

    fun processPcm16Chunk(
        sourceId: String,
        isAudioMuted: Boolean,
        pcm16Samples: ShortArray,
        sampleRateHz: Int = 16_000,
        nowMs: Long = System.currentTimeMillis(),
    ): VadChunkOutcome {
        val st = states.getOrPut(sourceId) { StreamState() }
        if (isAudioMuted) {
            synchronized(st) { st.reset() }
            return VadChunkOutcome.MutedDrop
        }
        if (pcm16Samples.isEmpty()) return VadChunkOutcome.SilenceDrop(-100.0)

        val dbfs = computeRmsDbfs(pcm16Samples)
        val chunkDurationMs = ((pcm16Samples.size * 1_000L) / sampleRateHz.coerceAtLeast(1)).coerceAtLeast(10L)
        val acousticVoice = dbfs >= silenceThresholdDbfs && hasPlausibleVoiceZeroCrossings(pcm16Samples, sampleRateHz)
        val neuralProb = if (acousticVoice) runCatching { neuralScorer?.speechProbability(pcm16Samples, sampleRateHz) }.getOrNull() else null
        val isVoiceActive = acousticVoice && (neuralProb == null || neuralProb >= neuralProbThreshold)

        synchronized(st) {
            if (isVoiceActive) {
                appendShortsLe(st.pcmOut, pcm16Samples)
                st.activeChunks += 1
                st.totalAccumulatedMs += chunkDurationMs
                st.lastActiveAtMs = nowMs
                if (dbfs > st.peakDbfs) st.peakDbfs = dbfs

                if (st.totalAccumulatedMs >= maxUtteranceMs && st.activeChunks >= minSpeechChunks) {
                    return finalizeUtteranceLocked(st)
                }
                return VadChunkOutcome.BufferingSpeech(dbfs, st.totalAccumulatedMs)
            } else {
                if (st.activeChunks == 0) {
                    return VadChunkOutcome.SilenceDrop(dbfs)
                }
                // Hangover tail inside an active speech utterance
                appendShortsLe(st.pcmOut, pcm16Samples)
                st.totalAccumulatedMs += chunkDurationMs
                val silenceElapsed = (nowMs - st.lastActiveAtMs).coerceAtLeast(chunkDurationMs)
                if (silenceElapsed >= hangoverSilenceMs) {
                    return if (st.activeChunks >= minSpeechChunks) {
                        finalizeUtteranceLocked(st)
                    } else {
                        st.reset()
                        VadChunkOutcome.SilenceDrop(dbfs)
                    }
                }
                return VadChunkOutcome.BufferingSpeech(dbfs, st.totalAccumulatedMs)
            }
        }
    }

    private fun finalizeUtteranceLocked(st: StreamState): VadChunkOutcome.UtteranceReady {
        val bytes = st.pcmOut.toByteArray()
        val dur = st.totalAccumulatedMs
        val peak = st.peakDbfs
        st.reset()
        return VadChunkOutcome.UtteranceReady(
            pcm16LeBytes = bytes,
            durationMs = dur,
            peakDbfs = peak,
        )
    }

    companion object {
        fun computeRmsDbfs(samples: ShortArray): Double {
            if (samples.isEmpty()) return -100.0
            var sumSq = 0.0
            for (s in samples) {
                val v = s.toDouble()
                sumSq += v * v
            }
            val rms = sqrt(sumSq / samples.size)
            if (rms < 1.0) return -100.0
            return (20.0 * log10(rms / 32768.0)).coerceIn(-100.0, 0.0)
        }

        private fun hasPlausibleVoiceZeroCrossings(samples: ShortArray, sampleRateHz: Int): Boolean {
            if (samples.size < 32) return true
            var crossings = 0
            var prev = samples[0].toInt()
            for (i in 1 until samples.size) {
                val cur = samples[i].toInt()
                if ((prev >= 0 && cur < 0) || (prev < 0 && cur >= 0)) {
                    crossings += 1
                }
                prev = cur
            }
            val durationSec = samples.size.toDouble() / sampleRateHz.coerceAtLeast(8_000)
            val zcrHz = crossings / (2.0 * durationSec)
            // Human speech & alarm tones sit well inside 20 Hz .. 6500 Hz (rejecting pure DC offset pops)
            return zcrHz in 15.0..6800.0
        }

        private fun appendShortsLe(out: ByteArrayOutputStream, samples: ShortArray) {
            val buf = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (s in samples) buf.putShort(s)
            out.write(buf.array())
        }
    }
}
