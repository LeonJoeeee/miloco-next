package com.miloco.core.fusion

import com.miloco.core.domain.GateDecision
import com.miloco.core.domain.GateModel
import com.miloco.core.domain.Modality
import com.miloco.core.domain.PerceptEventInput
import com.miloco.core.domain.Salience
import com.miloco.core.domain.ThermalStage
import com.miloco.core.storage.MilocoStore
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class AdaptiveAcousticGateAndBatchingTest {

    @Test
    fun recordingPlaybackDropsBufferedSpeechAndPreservesOverlappingEchoTails() {
        var now = 40_000L
        val guard = HostSpeakerEchoGuard { now }
        val gate = AdaptiveAcousticGate(echoGuard = guard)
        val speech = synthPcm16k(600, 3_000)
        val silence = synthPcm16k(800, 0)
        gate.feedPcm16k(speech, nowMs = now, roomId = "desk")
        guard.muteForPlaybackMs(2_400, "desk")
        assertFalse(guard.isMutedNow(roomId = "kitchen"))
        assertTrue(guard.isMutedNow()) // unspecified capture room hears the active speaker
        assertTrue(gate.feedPcm16k(speech + silence, nowMs = now, roomId = "desk").isEmpty())
        assertNull(gate.flush(now))

        now += 100
        guard.muteForPlaybackMs(600, "desk") // a shorter overlapping tail cannot reopen the mic
        guard.clearMute("desk") // a concurrent TTS rollback cannot clear recording suppression
        now = 42_999
        assertTrue(guard.isMutedNow(roomId = "desk"))
        now++
        assertFalse(guard.isMutedNow(roomId = "desk"))
        assertFalse(guard.isInFollowUpWindow("desk"))

        val longReplay = guard.muteForPlaybackMs(20_000)
        val overlapping = guard.muteForPlaybackMs(900, "desk")
        longReplay.finishWithTail(600)
        longReplay.extendFor(20_000) // a cancelled player's worker cannot renew its mute
        guard.clearMute()
        assertTrue(guard.isMutedNow(roomId = "kitchen"))
        now += 600
        assertFalse(guard.isMutedNow(roomId = "kitchen"))
        assertTrue(guard.isMutedNow(roomId = "desk"))
        overlapping.extendFor(1_100)
        now += 1_099
        assertTrue(guard.isMutedNow(roomId = "desk"))
        now++
        assertEquals(1, gate.feedPcm16k(speech + silence, nowMs = now, roomId = "desk").size)

        guard.recordSpeakerPlayback("播放中", roomId = "desk")
        guard.muteForPlaybackMs(20_000).finishWithTail(600)
        now += 600
        assertTrue(guard.isMutedNow(roomId = "desk"))
        assertFalse(guard.isMutedNow(roomId = "kitchen"))
    }

    private fun synthPcm16k(durationMs: Int, amplitude: Int, freqHz: Double = 440.0): ByteArray {
        val samples = (16_000 * durationMs) / 1000
        val out = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val s = (sin(2.0 * PI * freqHz * i / 16_000.0) * amplitude).toInt().coerceIn(-32_767, 32_767)
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
        }
        return out
    }

    @Test
    fun adaptiveAcousticGateSeparatesQuietFloorSpeechHazardTransientsOverlapAndEchoGuard() {
        val gate = AdaptiveAcousticGate()

        // 1. Quiet ambient AC hum (amplitude ~120 -> RMS ~85): 2 seconds must emit 0 segments
        val quietHum = synthPcm16k(durationMs = 2_000, amplitude = 120, freqHz = 120.0)
        assertTrue(gate.feedPcm16k(quietHum, nowMs = 1_000L).isEmpty())

        // 2. Sustained speech (600ms @ amp 2500) + 800ms quiet hangover -> emits SPEECH_ACTIVITY with ~500ms pre-roll
        val speech = synthPcm16k(durationMs = 600, amplitude = 2_500, freqHz = 320.0)
        val silence = synthPcm16k(durationMs = 800, amplitude = 60, freqHz = 100.0)
        val segs1 = gate.feedPcm16k(speech + silence, nowMs = 3_000L)
        assertEquals(1, segs1.size)
        assertEquals(AcousticTriggerKind.SPEECH_ACTIVITY, segs1[0].triggerKind)
        assertTrue(segs1[0].durationMs >= 1_500L, "Expected pre-roll + speech + hangover >= 1500ms, got ${segs1[0].durationMs}")

        // 3. Ultra-short sharp hazard transient (40ms glass shatter @ amp 12000) MUST pass through!
        val crash = synthPcm16k(durationMs = 40, amplitude = 12_000, freqHz = 1_400.0)
        val segs2 = gate.feedPcm16k(crash + silence, nowMs = 6_000L)
        assertEquals(1, segs2.size, "40ms sharp loud crash must pass transient hazard gate!")
        assertEquals(AcousticTriggerKind.TRANSIENT_IMPULSE, segs2[0].triggerKind)
        assertTrue(segs2[0].peakRms >= 5_000.0)

        // 4. Steady-state HVAC/fan step-up adapts floor upward and stops endlessly re-triggering every 12s!
        val hvacGate = AdaptiveAcousticGate()
        val steadyFan = synthPcm16k(durationMs = 30_000, amplitude = 1_400, freqHz = 180.0)
        val fanSegs = hvacGate.feedPcm16k(steadyFan, nowMs = 10_000L)
        assertTrue(fanSegs.size <= 1, "Steady HVAC step-up must adapt noise floor instead of firing every 12s, got ${fanSegs.size}")
        assertTrue(hvacGate.meterSnapshot().noiseFloorRms >= 600.0, "Noise floor must adapt upward on steady fan noise")

        // 5. Continuous 14s modulated speech splits cleanly at 12s ceiling with 0.5s sliding overlap into segment 2
        val speechPulse = synthPcm16k(durationMs = 500, amplitude = 3_200, freqHz = 350.0) +
            synthPcm16k(durationMs = 200, amplitude = 900, freqHz = 280.0)
        val longSpeechBuf = java.io.ByteArrayOutputStream()
        repeat(20) { longSpeechBuf.write(speechPulse) } // 14s modulated speech
        val segsLong = gate.feedPcm16k(longSpeechBuf.toByteArray() + silence, nowMs = 20_000L)
        assertEquals(2, segsLong.size, "14s speech should emit ceiling segment + tail segment, got ${segsLong.size}")
        assertTrue(segsLong[0].durationMs in 11_500L..12_200L)
        assertTrue(segsLong[1].durationMs >= 2_000L, "Tail segment should include 500ms overlap + remaining speech + hangover")

        // 5. SpeakerEchoGuard mutes host mic while speaker plays TTS and opens 20s follow-up window
        gate.echoGuard.recordSpeakerPlayback("客厅主灯已关闭", roomId = "living_room", openFollowUpWindow = true, nowMs = 40_000L)
        assertTrue(gate.echoGuard.isMutedNow(nowMs = 41_000L))
        assertTrue(gate.feedPcm16k(speech + silence, nowMs = 41_000L).isEmpty(), "Echo guard must suppress capture during TTS")
        assertFalse(gate.echoGuard.isMutedNow(nowMs = 45_000L))
        assertTrue(gate.echoGuard.isInFollowUpWindow("living_room", nowMs = 46_000L))
        assertFalse(gate.echoGuard.isInFollowUpWindow("living_room", nowMs = 70_000L))

        // 6. perceptionPaused or ThermalStage.CRITICAL drops segments cleanly
        assertTrue(gate.feedPcm16k(speech + silence, nowMs = 80_000L, perceptionPaused = true).isEmpty())
        assertTrue(gate.feedPcm16k(speech + silence, nowMs = 85_000L, thermalStage = ThermalStage.CRITICAL).isEmpty())
    }

    @Test
    fun causalBatchingReadsButlerSeqToLatestSeqIncludingPriorSilentEventsAndInMemoryPcm() = runTest {
        val store = MilocoStore.openInMemory()
        try {
            val engine = MilocoEngine.createWithMock(store)

            // Ingest 5 silent/passive events (seq 1..5) and advance ONLY gateSeq to 5 (`butlerSeq` stays 0!)
            for (i in 1..5) {
                engine.ingestEvent(
                    PerceptEventInput(
                        eventTimeMs = 10_000L + i * 1_000L,
                        roomId = "living_room",
                        modality = Modality.IOT_TELEMETRY,
                        salience = Salience.PASSIVE,
                        source = "sensor_$i",
                        summary = "铺垫事件 #$i：客厅状态微调",
                    ),
                )
            }
            engine.commitGateOnlyCursor(toSeq = 5L)

            // Now event #6 arrives: an in-memory 16kHz PCM ambient audio segment!
            val pcm = synthPcm16k(durationMs = 800, amplitude = 2_400)
            val seg = AcousticSegment(
                pcm16LeBytes = pcm,
                sampleRateHz = 16_000,
                durationMs = 800L,
                peakRms = 1_700.0,
                meanRms = 1_650.0,
                noiseFloorRms = 200.0,
                triggerKind = AcousticTriggerKind.SPEECH_ACTIVITY,
                capturedAtMs = 20_000L,
            )
            val ev6 = engine.ingestAmbientAudioSegment("living_room", "linux_host_mic", seg, nowMs = 20_000L)
            assertNotNull(ev6)
            assertEquals(6L, ev6.ingestSeq)
            // Verify raw PCM is NEVER persisted inside SQLite event payload!
            val storedEv6 = store.listRecentEvents(1).first()
            assertFalse("pcm16LeBytes" in storedEv6.payload.toString())
            assertTrue(storedEv6.payload["audio_segment_id"] != null)

            // prepareFastQaContextBundle MUST read (butlerSeq=0, latestSeq=6], including ALL of events 1..5 + event 6!
            val bundle = engine.prepareFastQaContextBundle(nowMs = 20_500L)
            assertEquals(0L, bundle.butlerFromSeq)
            assertEquals(5L, bundle.previousGateSeq)
            assertEquals(6L, bundle.toSeq)
            assertEquals(6, bundle.events.size, "Must include prior silent events 1..5 alongside event 6!")
            assertTrue((1..5).all { idx -> "铺垫事件 #$idx" in bundle.renderedContextText })
            assertNotNull(bundle.latestAudioPcm16Le)
            assertEquals(pcm.size, bundle.latestAudioPcm16Le!!.size)

            // Legacy runGatePass MUST ALSO see events 1..6 (not only event 6!)
            var capturedSummary = ""
            engine.runGatePass(
                object : GateModel {
                    override val modelName: String = "spy-gate"
                    override suspend fun evaluateWake(summaryText: String, hasVisualDiff: Boolean): GateDecision {
                        capturedSummary = summaryText
                        return GateDecision(shouldWakeButler = false, calibratedProbability = 0.1f, reason = "spy")
                    }
                },
            )
            assertTrue("events=6" in capturedSummary, "runGatePass must read (butlerSeq, latestSeq], got: $capturedSummary")

            // Consuming in-memory PCM removes it cleanly from RAM
            val consumed = engine.consumeInMemoryAudio(bundle.latestAudioSegmentId!!, nowMs = 20_500L)
            assertNotNull(consumed)
            assertNull(engine.peekInMemoryAudio(bundle.latestAudioSegmentId!!, nowMs = 20_500L))

            // Verify 90s TTL expiry AND immediate purge on setPerceptionPaused(true)
            val ev7 = engine.ingestAmbientAudioSegment("living_room", "linux_host_mic", seg, nowMs = 30_000L)
            assertNotNull(ev7)
            val segId7 = ev7.payload["audio_segment_id"]!!.toString().trim('"')
            assertNotNull(engine.peekInMemoryAudio(segId7, nowMs = 35_000L))
            assertNull(engine.peekInMemoryAudio(segId7, nowMs = 130_000L), "Expired >90s PCM must never be readable")

            val ev8 = engine.ingestAmbientAudioSegment("living_room", "linux_host_mic", seg, nowMs = 140_000L)
            assertNotNull(ev8)
            val segId8 = ev8.payload["audio_segment_id"]!!.toString().trim('"')
            engine.setPerceptionPaused(true, nowMs = 141_000L)
            assertNull(engine.peekInMemoryAudio(segId8, nowMs = 141_500L), "setPerceptionPaused(true) must purge volatile PCM immediately")
            engine.setPerceptionPaused(false, nowMs = 142_000L)

            // Verify >500 silent passive events NEVER starve new events in prepareFastQaContextBundle or runGatePass!
            for (i in 1..505) {
                engine.ingestEvent(
                    PerceptEventInput(
                        eventTimeMs = 150_000L + i * 10L,
                        roomId = "living_room",
                        modality = Modality.IOT_TELEMETRY,
                        salience = Salience.PASSIVE,
                        source = "bulk_$i",
                        summary = "高频静默遥测 #$i",
                    ),
                )
            }
            val latestAudioEv = engine.ingestAmbientAudioSegment("living_room", "linux_host_mic", seg, nowMs = 200_000L)
            assertNotNull(latestAudioEv)
            val tailBundle = engine.prepareFastQaContextBundle(nowMs = 200_500L)
            assertEquals(latestAudioEv.ingestSeq, tailBundle.toSeq, "Tail causal window must include newest event even after >500 silent events!")
            assertNotNull(tailBundle.latestAudioPcm16Le)
        } finally {
            store.close()
        }
    }
}
