package com.miloco.core.media

import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CoreMediaTest {
    @Test
    fun zeroDiffStaysInRamOnlyWhileMotionEmitsEvent() {
        val width = 64
        val height = 64
        val pipeline = VisionFrameGatePipeline(
            changedBlocksFractionThreshold = 0.05f,
        )

        // Frame 1: baseline gray scene
        val frame1 = IntArray(width * height) { 0xFF606060.toInt() }
        val out1 = pipeline.processRawFrame(
            cameraId = "cam_living",
            roomId = "living_room",
            argbPixels = frame1,
            width = width,
            height = height,
            capturedAtMs = 1_000L,
            frameId = "f1",
            jpegEncoder = { _, _, _ -> byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1) },
        )
        assertIs<FrameGateOutcome.BufferedInRamOnly>(out1)

        // Frame 2: identical static scene -> ZERO visual diff!
        val frame2 = IntArray(width * height) { 0xFF606060.toInt() }
        val out2 = pipeline.processRawFrame(
            cameraId = "cam_living",
            roomId = "living_room",
            argbPixels = frame2,
            width = width,
            height = height,
            capturedAtMs = 2_000L,
            frameId = "f2",
            jpegEncoder = { _, _, _ -> byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 2) },
        )
        assertIs<FrameGateOutcome.BufferedInRamOnly>(out2, "Static scene MUST NOT trigger SQLite event")
        assertEquals(2, pipeline.ringBuffer.bufferedCount("cam_living"))

        // Frame 3: bright person enters bottom-right quadrant -> crosses 5% block diff -> emits VISION event!
        val frame3 = IntArray(width * height) { idx ->
            val x = idx % width
            val y = idx / width
            if (x >= 36 && y >= 36) 0xFFF0F0F0.toInt() else 0xFF606060.toInt()
        }
        val out3 = pipeline.processRawFrame(
            cameraId = "cam_living",
            roomId = "living_room",
            argbPixels = frame3,
            width = width,
            height = height,
            capturedAtMs = 3_000L,
            frameId = "f3",
            jpegEncoder = { _, _, _ -> byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 3) },
        )
        val motion = assertIs<FrameGateOutcome.SignificantVisualDiff>(out3)
        assertTrue(motion.changedBlockRatio > 0.08f)

        // Clearing camera baseline immediately purges all older buffered frames from RAM!
        val staleEpoch = pipeline.currentCameraGeneration("cam_living")
        pipeline.clearCameraBaseline("cam_living")
        assertNull(pipeline.ringBuffer.latestForCamera("cam_living"))

        // Any in-flight frame captured under `staleEpoch` MUST be dropped atomically and NEVER re-enter ringBuffer!
        val staleOut = pipeline.processRawFrame(
            cameraId = "cam_living",
            roomId = "living_room",
            argbPixels = IntArray(width * height) { 0xFFFFFFFF.toInt() },
            width = width,
            height = height,
            capturedAtMs = 4_000L,
            frameId = "f_stale",
            expectedGeneration = staleEpoch,
            jpegEncoder = { _, _, _ -> byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 4) },
        )
        assertIs<FrameGateOutcome.BufferedInRamOnly>(staleOut)
        assertNull(pipeline.ringBuffer.latestForCamera("cam_living"), "Stale-epoch frame must never enter ringBuffer")
    }

    @Test
    fun audioSilenceAndVadGateEnforcesMuteDropsSilenceAndSegmentsSpeech() {
        val vad = AudioSilenceAndVadGate(
            silenceThresholdDbfs = -40.0,
            minSpeechChunks = 3,
            hangoverSilenceMs = 400L,
        )
        val silentChunk = ShortArray(320) { 2 } // ~ -84 dBFS
        val speechChunk = ShortArray(320) { i ->
            (sin(2.0 * PI * 440.0 * i / 16_000.0) * 6_000.0).toInt().toShort()
        }

        // 1. Muted room/camera hard-drops even loud speech!
        assertIs<VadChunkOutcome.MutedDrop>(
            vad.processPcm16Chunk("mic_bedroom", isAudioMuted = true, pcm16Samples = speechChunk, nowMs = 100L),
        )

        // 2. Unmuted background silence is dropped in 0 allocations
        assertIs<VadChunkOutcome.SilenceDrop>(
            vad.processPcm16Chunk("mic_living", isAudioMuted = false, pcm16Samples = silentChunk, nowMs = 200L),
        )

        // 3. 3 active speech chunks followed by >= 400ms hangover silence emits UtteranceReady
        assertIs<VadChunkOutcome.BufferingSpeech>(
            vad.processPcm16Chunk("mic_living", isAudioMuted = false, pcm16Samples = speechChunk, nowMs = 1_000L),
        )
        assertIs<VadChunkOutcome.BufferingSpeech>(
            vad.processPcm16Chunk("mic_living", isAudioMuted = false, pcm16Samples = speechChunk, nowMs = 1_020L),
        )
        assertIs<VadChunkOutcome.BufferingSpeech>(
            vad.processPcm16Chunk("mic_living", isAudioMuted = false, pcm16Samples = speechChunk, nowMs = 1_040L),
        )
        val ready = vad.processPcm16Chunk("mic_living", isAudioMuted = false, pcm16Samples = silentChunk, nowMs = 1_500L)
        val utterance = assertIs<VadChunkOutcome.UtteranceReady>(ready)
        assertTrue(utterance.pcm16LeBytes.size >= 320 * 2 * 4)
        assertTrue(utterance.peakDbfs > -25.0)
    }

    @Test
    fun `light-switch global luma jump is filtered, ROI crop works, and neural VAD hook gates non-speech`() {
        val pipeline = VisionFrameGatePipeline()
        val w = 64
        val h = 64

        fun solidFrame(gray: Int): IntArray {
            val px = (0xFF shl 24) or (gray shl 16) or (gray shl 8) or gray
            return IntArray(w * h) { px }
        }

        // Frame 1: dark room baseline (gray=40)
        assertIs<FrameGateOutcome.BufferedInRamOnly>(
            pipeline.processRawFrame("cam_1", "living", solidFrame(40), w, h, capturedAtMs = 1_000L) { _, _, _ -> byteArrayOf(1) },
        )

        // Frame 2: ceiling light switched ON uniformly (gray=180 across all blocks) -> MUST be filtered!
        val lightOn = assertIs<FrameGateOutcome.BufferedInRamOnly>(
            pipeline.processRawFrame("cam_1", "living", solidFrame(180), w, h, capturedAtMs = 2_000L) { _, _, _ -> byteArrayOf(2) },
        )
        assertEquals("LIGHT_SWITCH_GLOBAL_LUMA", lightOn.filteredReason)

        // Frame 3: localized person walking in lower-right quadrant (25% of image) -> MUST trigger SignificantVisualDiff + hold!
        val motionFrame = solidFrame(180)
        for (y in 32 until 64) {
            for (x in 32 until 64) {
                motionFrame[y * w + x] = 0xFF202020.toInt()
            }
        }
        val diff = assertIs<FrameGateOutcome.SignificantVisualDiff>(
            pipeline.processRawFrame("cam_1", "living", motionFrame, w, h, capturedAtMs = 3_000L) { _, _, _ -> byteArrayOf(3) },
        )
        assertTrue(diff.changedBlockRatio >= 0.20f)
        assertTrue(pipeline.isMotionHoldActive("cam_1", 5_000L))

        // ROI crop returns expected dimensions
        val cropped = RoiCropper.cropArgb(solidFrame(200), w, h, listOf(0.0f, 0.0f, 0.5f, 0.5f))
        assertEquals(32, cropped.width)
        assertEquals(32, cropped.height)

        // Neural VAD hook rejects loud non-speech (e.g. TV/fan) when speech probability < 0.50
        val speechChunk = ShortArray(320) { idx ->
            (kotlin.math.sin(2.0 * kotlin.math.PI * 440.0 * idx / 16_000.0) * 14_000.0).toInt().toShort()
        }
        var probToReturn = 0.12f
        val neuralVad = AudioSilenceAndVadGate(
            neuralScorer = NeuralSpeechProbScorer { _, _ -> probToReturn },
        )
        assertIs<VadChunkOutcome.SilenceDrop>(
            neuralVad.processPcm16Chunk("mic_1", isAudioMuted = false, pcm16Samples = speechChunk, nowMs = 1_000L),
        )
        probToReturn = 0.91f
        assertIs<VadChunkOutcome.BufferingSpeech>(
            neuralVad.processPcm16Chunk("mic_1", isAudioMuted = false, pcm16Samples = speechChunk, nowMs = 1_020L),
        )

        // 5. Fail-closed audio mute for missing or disabled cameras + adaptive network poll cadence under 8s motion hold
        val topo = com.miloco.core.domain.SpatialTopology.defaultDemo()
        assertTrue(topo.isCameraAudioMuted("deleted_cam_xyz"), "Deleted/unknown camera must be fail-closed audio-muted")
        val disabledTopo = topo.copy(cameras = topo.cameras.map { it.copy(audioMuted = false, enabled = false) })
        assertTrue(disabledTopo.isCameraAudioMuted("cam_living"), "Disabled camera must be fail-closed audio-muted")
        assertEquals(1_000L, pipeline.recommendedNetworkPollIntervalMs(com.miloco.core.domain.ThermalStage.NORMAL, nowMs = 5_000L))
        assertEquals(2_500L, pipeline.recommendedNetworkPollIntervalMs(com.miloco.core.domain.ThermalStage.NORMAL, nowMs = 20_000L))
        assertEquals(5_000L, pipeline.recommendedNetworkPollIntervalMs(com.miloco.core.domain.ThermalStage.THROTTLED, nowMs = 5_000L))
    }
}
