package com.miloco.host

import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Pure-Kotlin adaptive-noise-floor Speech VAD for 16kHz Mono 16-bit LE PCM streams:
 * - Processes 20ms frames (320 samples = 640 bytes);
 * - Adapts slowly to ambient AC/fan floor;
 * - Triggers utterance after >= 120ms of speech (prepending 400ms pre-roll so initial Mandarin consonants like "管" are never clipped);
 * - Closes utterance on >= 840ms trailing silence or 12s ceiling, discarding < 280ms transient clicks/thuds.
 */
class AdaptiveSpeechVad(
    private val minRmsFloor: Double = 220.0,
    private val speechRatioOverFloor: Double = 2.0,
    private val onsetFrames: Int = 6, // 120ms
    private val preRollFrames: Int = 20, // 400ms
    private val silenceEndFrames: Int = 42, // 840ms
    private val minUtteranceFrames: Int = 14, // 280ms
    private val maxUtteranceFrames: Int = 600, // 12s
) {
    private val frameBytes = 640 // 20ms @ 16kHz s16le mono
    private val residual = ByteArrayOutputStream()
    private val preRoll = ArrayDeque<ByteArray>(preRollFrames + 2)
    private val pendingSpeech = ArrayList<ByteArray>()
    private val utteranceBuf = ByteArrayOutputStream()

    private var noiseFloorRms: Double = minRmsFloor
    private var inSpeech: Boolean = false
    private var silenceRun: Int = 0
    private var utteranceFrameCount: Int = 0
    private var voicedFrameCount: Int = 0

    @Synchronized
    fun reset() {
        residual.reset()
        preRoll.clear()
        pendingSpeech.clear()
        utteranceBuf.reset()
        inSpeech = false
        silenceRun = 0
        utteranceFrameCount = 0
        voicedFrameCount = 0
    }

    @Synchronized
    fun feedPcm16k(pcmBytes: ByteArray): List<ByteArray> {
        if (pcmBytes.isEmpty()) return emptyList()
        residual.write(pcmBytes)
        val all = residual.toByteArray()
        val fullFrames = all.size / frameBytes
        if (fullFrames == 0) return emptyList()

        val completed = ArrayList<ByteArray>()
        for (idx in 0 until fullFrames) {
            val start = idx * frameBytes
            val frame = all.copyOfRange(start, start + frameBytes)
            processFrame(frame)?.let { completed.add(it) }
        }
        residual.reset()
        val remOffset = fullFrames * frameBytes
        if (remOffset < all.size) {
            residual.write(all, remOffset, all.size - remOffset)
        }
        return completed
    }

    private fun processFrame(frame: ByteArray): ByteArray? {
        val rms = computeRms(frame)
        val threshold = maxOf(minRmsFloor, noiseFloorRms * speechRatioOverFloor)
        val isVoiceFrame = rms >= threshold

        if (!inSpeech) {
            if (isVoiceFrame) {
                pendingSpeech.add(frame)
                if (pendingSpeech.size >= onsetFrames) {
                    inSpeech = true
                    silenceRun = 0
                    utteranceBuf.reset()
                    utteranceFrameCount = 0
                    voicedFrameCount = 0
                    for (pr in preRoll) {
                        utteranceBuf.write(pr)
                        utteranceFrameCount += 1
                    }
                    preRoll.clear()
                    for (ps in pendingSpeech) {
                        utteranceBuf.write(ps)
                        utteranceFrameCount += 1
                        voicedFrameCount += 1
                    }
                    pendingSpeech.clear()
                }
            } else {
                // Update slow ambient noise floor ONLY on non-speech frames
                noiseFloorRms = (noiseFloorRms * 0.96 + rms * 0.04).coerceIn(180.0, 2200.0)
                if (pendingSpeech.isNotEmpty()) {
                    for (ps in pendingSpeech) pushPreRoll(ps)
                    pendingSpeech.clear()
                }
                pushPreRoll(frame)
            }
            return null
        }

        utteranceBuf.write(frame)
        utteranceFrameCount += 1
        if (isVoiceFrame) {
            silenceRun = 0
            voicedFrameCount += 1
        } else {
            silenceRun += 1
        }

        if (silenceRun >= silenceEndFrames || utteranceFrameCount >= maxUtteranceFrames) {
            val result = if (voicedFrameCount >= minUtteranceFrames) utteranceBuf.toByteArray() else null
            inSpeech = false
            silenceRun = 0
            utteranceFrameCount = 0
            voicedFrameCount = 0
            utteranceBuf.reset()
            return result
        }
        return null
    }

    private fun pushPreRoll(frame: ByteArray) {
        if (preRoll.size >= preRollFrames) preRoll.removeFirst()
        preRoll.addLast(frame)
    }

    companion object {
        internal fun computeRms(pcm16Le: ByteArray): Double {
            val samples = pcm16Le.size / 2
            if (samples == 0) return 0.0
            var sumSq = 0.0
            for (i in 0 until samples) {
                val lo = pcm16Le[i * 2].toInt() and 0xFF
                val hi = pcm16Le[i * 2 + 1].toInt()
                val s = (hi shl 8) or lo
                sumSq += s.toDouble() * s.toDouble()
            }
            return sqrt(sumSq / samples)
        }

        /**
         * Boosts quiet far-field camera utterances toward ~-18 dBFS (target RMS 3800) with peak clamping
         * so distant Mandarin consonants stay crisp for ASR without amplifying pure background silence.
         */
        fun normalizeUtterancePcm16(pcm16Le: ByteArray, targetRms: Double = 3800.0): ByteArray {
            val samples = pcm16Le.size / 2
            if (samples < 160) return pcm16Le
            var sumSq = 0.0
            var maxAbs = 1
            for (i in 0 until samples) {
                val lo = pcm16Le[i * 2].toInt() and 0xFF
                val hi = pcm16Le[i * 2 + 1].toInt()
                val s = (hi shl 8) or lo
                sumSq += s.toDouble() * s.toDouble()
                val a = abs(s)
                if (a > maxAbs) maxAbs = a
            }
            val rms = sqrt(sumSq / samples)
            if (rms < 150.0) return pcm16Le
            val desiredGain = (targetRms / rms).coerceIn(1.0, 8.0)
            val safePeakGain = (30_000.0 / maxAbs.toDouble()).coerceAtLeast(1.0)
            val gain = minOf(desiredGain, safePeakGain)
            if (gain <= 1.05) return pcm16Le

            val out = ByteArray(pcm16Le.size)
            for (i in 0 until samples) {
                val lo = pcm16Le[i * 2].toInt() and 0xFF
                val hi = pcm16Le[i * 2 + 1].toInt()
                val s = (hi shl 8) or lo
                val scaled = (s * gain).toInt().coerceIn(-32767, 32767)
                out[i * 2] = (scaled and 0xFF).toByte()
                out[i * 2 + 1] = ((scaled ushr 8) and 0xFF).toByte()
            }
            return out
        }
    }
}

/**
 * Cloud-TTS-latency-aware self-echo guard + per-room follow-up conversation window:
 * 1) Mutes camera mics tightly across XiaoAi playback (`1600ms + charCount * 195ms`, clamped `2.4s..12s`)
 *    instead of deafening the user for 8+ seconds on short replies;
 * 2) Resets VAD buffers on unmute so pre-roll never replays TTS tails;
 * 3) Drops residual acoustic self-echo whose capture started within 3.5s after estimated playback end using
 *    contiguous-substring / trailing-suffix / ordered-bigram matching (never falsely blocking short human
 *    replies like "帮我关掉" or explicit "管家" commands that reuse words from Butler's question);
 * 4) Opens a 20-second per-room active follow-up window after Butler speaks so the resident can reply
 *    naturally ("把过道灯打开" / "查下明天天气") without repeating the wake word "管家"!
 */
class SpeakerEchoGuard {
    private data class FollowUpWindow(
        val startMs: Long,
        val untilMs: Long,
    )

    @Volatile
    private var muteUntilMs: Long = 0L

    @Volatile
    private var lastSpokenText: String = ""

    @Volatile
    private var lastSpokenAtMs: Long = 0L

    private val followUpWindowByRoom = java.util.concurrent.ConcurrentHashMap<String, FollowUpWindow>()

    fun recordSpeakerPlayback(
        text: String,
        roomId: String? = null,
        openFollowUpWindow: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val clean = normalizeForCompare(text)
        val estimatedDurationMs = (1_600L + (clean.length.coerceAtMost(80) * 195L)).coerceIn(2_400L, 12_000L)
        val roomMuteUntil = nowMs + estimatedDurationMs
        muteUntilMs = maxOf(muteUntilMs, roomMuteUntil)
        lastSpokenText = clean
        lastSpokenAtMs = nowMs
        if (openFollowUpWindow && !roomId.isNullOrBlank()) {
            followUpWindowByRoom[roomId] = FollowUpWindow(
                startMs = roomMuteUntil,
                untilMs = roomMuteUntil + FOLLOW_UP_WINDOW_MS,
            )
        }
    }

    fun isMutedNow(nowMs: Long = System.currentTimeMillis()): Boolean = nowMs < muteUntilMs

    fun isInFollowUpWindow(
        roomId: String?,
        utteranceStartedAtMs: Long = System.currentTimeMillis(),
        capturedEndMs: Long = utteranceStartedAtMs,
    ): Boolean {
        if (roomId.isNullOrBlank()) return false
        val win = followUpWindowByRoom[roomId] ?: return false
        return capturedEndMs >= win.startMs &&
            utteranceStartedAtMs >= win.startMs - PRE_ROLL_GRACE_MS &&
            utteranceStartedAtMs <= win.untilMs
    }

    fun clearFollowUpWindow(roomId: String?) {
        if (!roomId.isNullOrBlank()) {
            followUpWindowByRoom.remove(roomId)
        }
    }

    fun isLikelySelfEcho(
        transcript: String,
        utteranceStartedAtMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val last = lastSpokenText
        if (last.isEmpty() || utteranceStartedAtMs < lastSpokenAtMs || utteranceStartedAtMs > muteUntilMs + ECHO_TAIL_GRACE_MS) {
            return false
        }
        val norm = normalizeForCompare(transcript)
        if (norm.length < 2) return true
        // Explicit wake word from resident is never self-echo unless Butler itself just spoke "管家"
        if (matchesExplicitButlerWake(transcript) && !last.contains("管家")) return false
        // Full TTS capture or long (>= 8 chars) verbatim echo segment
        if (last in norm || (norm.length >= 8 && norm in last)) return true
        // Exact trailing tail caught right as mic unmuted (e.g. "什么" / "掉吗" / "打开书房灯吗")
        if (last.endsWith(norm)) return true
        if (norm.length < 4) return false
        // Mute-then-unmute physics: residual XiaoAi playback preserves its ending syllable (last.last()),
        // whereas a resident replying "打开书房灯" to "要我打开书房灯吗？" omits the trailing "吗".
        val endsNearLast = last.last() in norm.takeLast(2)
        if (!endsNearLast) return false
        // Ordered bigram match tolerates 1-2 char ASR typos in the echo tail
        val bigramCount = norm.length - 1
        var matchedBigrams = 0
        for (i in 0 until bigramCount) {
            if (last.contains(norm.substring(i, i + 2))) {
                matchedBigrams += 1
            }
        }
        return matchedBigrams.toDouble() / bigramCount.toDouble() >= 0.55
    }

    companion object {
        private const val FOLLOW_UP_WINDOW_MS: Long = 20_000L
        private const val PRE_ROLL_GRACE_MS: Long = 500L
        private const val ECHO_TAIL_GRACE_MS: Long = 3_500L
        private val PUNCT_REGEX = Regex("""[\s，。！？、,.!?;:：；"'“”‘’()（）\[\]]+""")

        private fun normalizeForCompare(s: String): String =
            s.lowercase().replace(PUNCT_REGEX, "")

        // Single explicit wake word "管家" (avoids colliding with native XiaoAi "小爱" speakers and family chat)
        private val WAKE_PREFIXES = listOf("管家")

        fun matchesExplicitButlerWake(transcript: String): Boolean {
            val clean = normalizeForCompare(transcript)
            if (clean.length < 3) return false
            return WAKE_PREFIXES.any { kw -> clean.contains(kw) }
        }

        fun hasSubstantiveFollowUpSpeech(transcript: String): Boolean {
            val clean = normalizeForCompare(transcript)
            if (clean.length < 2) return false
            val purePoliteEndings = setOf("嗯", "哦", "啊", "好", "好的", "行", "知道了", "没事了", "不用了", "谢谢", "谢谢你")
            return clean !in purePoliteEndings
        }
    }
}
