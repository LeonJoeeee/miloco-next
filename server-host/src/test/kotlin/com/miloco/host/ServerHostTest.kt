package com.miloco.host

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ServerHostTest {
    private fun synthTonePcm16k(durationMs: Int, amplitude: Int, freqHz: Double = 440.0): ByteArray {
        val sampleCount = (16_000 * durationMs) / 1000
        val bb = ByteBuffer.allocate(sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until sampleCount) {
            val s = (sin(2.0 * Math.PI * freqHz * i / 16_000.0) * amplitude).toInt().coerceIn(-32767, 32767)
            bb.putShort(s.toShort())
        }
        return bb.array()
    }

    @Test
    fun adaptiveSpeechVadExtractsSpeechRejectsShortClickAndResetsCleanly() {
        val vad = AdaptiveSpeechVad()

        // 1. Short transient thud (180ms > 120ms onset, < 280ms minUtteranceFrames) MUST be ignored even with 400ms pre-roll!
        val shortClick = synthTonePcm16k(450, amplitude = 25) +
            synthTonePcm16k(180, amplitude = 6000) +
            synthTonePcm16k(1200, amplitude = 20)
        assertTrue(vad.feedPcm16k(shortClick).isEmpty(), "Transient 180ms thud must NOT pass 280ms minUtteranceFrames via 400ms pre-roll")

        // 2. Real 900ms speech followed by 1100ms silence MUST emit 1 complete utterance with 400ms pre-roll
        val realUtterance = synthTonePcm16k(450, amplitude = 30) +
            synthTonePcm16k(900, amplitude = 5500) +
            synthTonePcm16k(1100, amplitude = 25)
        val emitted = vad.feedPcm16k(realUtterance)
        assertEquals(1, emitted.size, "Expected 1 complete speech utterance")
        assertTrue(emitted.first().size > 16_000 * 2 * 0.9, "Utterance should preserve full speech + pre-roll")

        // 3. Far-field loudness normalizer boosts quiet speech without clipping and leaves near-silence untouched
        val quietSpeech = synthTonePcm16k(500, amplitude = 700)
        val boosted = AdaptiveSpeechVad.normalizeUtterancePcm16(quietSpeech)
        assertTrue(
            AdaptiveSpeechVad.computeRms(boosted) > AdaptiveSpeechVad.computeRms(quietSpeech) * 3.0,
            "Quiet far-field speech must be normalized upward for ASR clarity",
        )
        val nearSilence = synthTonePcm16k(500, amplitude = 40)
        assertEquals(
            AdaptiveSpeechVad.computeRms(nearSilence),
            AdaptiveSpeechVad.computeRms(AdaptiveSpeechVad.normalizeUtterancePcm16(nearSilence)),
            "Pure background silence must NOT be amplified",
        )

        // 4. Mid-speech reset() clears buffered audio cleanly (used on speaker TTS unmute!)
        vad.feedPcm16k(synthTonePcm16k(500, amplitude = 5500))
        vad.reset()
        assertTrue(vad.feedPcm16k(synthTonePcm16k(1100, amplitude = 25)).isEmpty(), "reset() must drop buffered TTS tail")
    }

    @Test
    fun echoGuardUsesCompactMuteWindowOpensPerRoomFollowUpAndFiltersHallucinations() {
        val guard = SpeakerEchoGuard()
        val t0 = 1_700_000_000_000L
        guard.recordSpeakerPlayback("我在，想让我帮你弄什么？", roomId = "study", openFollowUpWindow = true, nowMs = t0)

        // Compact mute window: 1600ms + 10*195ms = 3550ms (NOT 8.1s deafness!)
        assertTrue(guard.isMutedNow(t0 + 2_500L), "Must remain muted during active XiaoAi playback")
        assertFalse(guard.isMutedNow(t0 + 4_000L), "Must unmute promptly (~3.6s) so resident can reply right away!")

        // Per-room 20s follow-up window allows natural follow-up without repeating "管家"
        assertTrue(guard.isInFollowUpWindow("study", utteranceStartedAtMs = t0 + 3_300L, capturedEndMs = t0 + 5_000L), "Pre-roll right at unmute must count as follow-up")
        assertFalse(guard.isInFollowUpWindow("study", utteranceStartedAtMs = t0 + 1_000L, capturedEndMs = t0 + 3_000L), "Speech finished BEFORE window opened must NOT be promoted")
        assertFalse(guard.isInFollowUpWindow("living_room", t0 + 5_000L), "Other rooms must NOT inherit study follow-up window")
        // Playback in another room must NOT shorten/break study's already-open window
        guard.recordSpeakerPlayback("客厅播报", roomId = "living_room", openFollowUpWindow = true, nowMs = t0 + 5_500L)
        assertTrue(guard.isInFollowUpWindow("study", utteranceStartedAtMs = t0 + 6_000L, capturedEndMs = t0 + 7_000L), "Another room speaking must NOT cut into study's follow-up window")
        assertFalse(guard.isInFollowUpWindow("study", t0 + 30_000L), "Follow-up window must expire after 20s")
        assertTrue(SpeakerEchoGuard.hasSubstantiveFollowUpSpeech("把过道灯打开"))
        assertFalse(SpeakerEchoGuard.hasSubstantiveFollowUpSpeech("好的"))
        assertFalse(SpeakerEchoGuard.hasSubstantiveFollowUpSpeech("谢谢"))

        // Reset study playback for echo tests
        val tEcho = t0 + 40_000L
        guard.recordSpeakerPlayback("我在，想让我帮你弄什么？", roomId = "study", openFollowUpWindow = true, nowMs = tEcho)
        // True acoustic self-echo (verbatim, trailing tail, or 1-char ASR typo) within grace window MUST be rejected
        assertTrue(guard.isLikelySelfEcho("我在想让我帮你弄什么", tEcho + 4_500L))
        assertTrue(guard.isLikelySelfEcho("我在想让我帮你农什么", tEcho + 4_500L))
        assertTrue(guard.isLikelySelfEcho("什么", tEcho + 4_500L))
        assertFalse(guard.isLikelySelfEcho("把过道灯打开", tEcho + 4_500L))
        assertFalse(guard.isLikelySelfEcho("管家，我在想让你关灯", tEcho + 4_500L))

        // Natural resident replies reusing words from Butler's question MUST NOT be dropped as self-echo!
        val t1 = t0 + 80_000L
        guard.recordSpeakerPlayback("要我打开书房灯吗？", roomId = "study", openFollowUpWindow = true, nowMs = t1)
        assertFalse(guard.isLikelySelfEcho("打开书房灯", t1 + 3_800L), "Direct reply omitting trailing '吗' must NOT be dropped as self-echo")
        assertTrue(guard.isLikelySelfEcho("打开书房灯吗", t1 + 3_800L), "Trailing TTS tail ending in '吗' must be dropped")
        assertTrue(guard.isLikelySelfEcho("打开书房登吗", t1 + 3_800L), "Trailing TTS tail with 1-char ASR typo must be dropped")

        val t2 = t0 + 120_000L
        guard.recordSpeakerPlayback("需要我帮你把书房灯关掉吗？", roomId = "study", openFollowUpWindow = true, nowMs = t2)
        assertFalse(guard.isLikelySelfEcho("帮我关掉", t2 + 4_800L), "Human reply reusing words from question must NOT be dropped")
        assertFalse(guard.isLikelySelfEcho("关掉", t2 + 4_800L), "Short 2-char reply must NOT be dropped unless exact trailing tail")
        assertTrue(guard.isLikelySelfEcho("掉吗", t2 + 4_800L), "Exact trailing 2-char TTS tail right after unmute must be dropped")
        assertFalse(guard.isLikelySelfEcho("把书房灯关掉", t2 + 8_500L), "After 3.5s echo tail grace, even identical words from resident must pass")

        // Emoji/variation-selector/ZWJ/filler noise MUST be dropped cleanly by hallucination filter
        assertEquals("", LocalSenseVoiceTranscriber.filterHallucinations("🤧嗯。"))
        assertEquals("", LocalSenseVoiceTranscriber.filterHallucinations("😊"))
        assertEquals("", LocalSenseVoiceTranscriber.filterHallucinations("❤️❤️"))
        assertEquals("", LocalSenseVoiceTranscriber.filterHallucinations("🤦‍♂️🤦‍♂️"))
        assertEquals("管家，把灯关了", LocalSenseVoiceTranscriber.filterHallucinations("管家，把灯关了"))

        // Single explicit wake word "管家" ONLY (avoids colliding with native XiaoAi speakers or family chat)
        assertTrue(SpeakerEchoGuard.matchesExplicitButlerWake("管家，看看书房有没有人"))
        assertTrue(SpeakerEchoGuard.matchesExplicitButlerWake("管家帮我查一下明天天气"))
        assertFalse(SpeakerEchoGuard.matchesExplicitButlerWake("小爱帮我关一下灯"))
        assertFalse(SpeakerEchoGuard.matchesExplicitButlerWake("小米，帮我把灯关了。"))
        assertFalse(SpeakerEchoGuard.matchesExplicitButlerWake("米洛帮我查一下明天天气"))
        assertFalse(SpeakerEchoGuard.matchesExplicitButlerWake("阿明，我上次说的那个露营活动你想去吗？"))
        assertFalse(SpeakerEchoGuard.matchesExplicitButlerWake("帮我把桌上的水拿一下"))
        assertFalse(SpeakerEchoGuard.matchesExplicitButlerWake("好的知道了"))
    }
}
