package com.miloco.core.fusion

import com.miloco.core.domain.ThermalStage
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt
import kotlin.math.tanh
import kotlinx.serialization.Serializable

@Serializable
enum class AcousticTriggerKind {
    SPEECH_ACTIVITY,
    TRANSIENT_IMPULSE,
    DEBUG_INJECTED,
}

data class AcousticSegment(
    val pcm16LeBytes: ByteArray,
    val sampleRateHz: Int = 16_000,
    val durationMs: Long,
    val peakRms: Double,
    val meanRms: Double,
    val noiseFloorRms: Double,
    val triggerKind: AcousticTriggerKind,
    val capturedAtMs: Long,
    val audioNormalized: Boolean = false,
)

@Serializable
data class AcousticMeterSnapshot(
    val dbfs: Double = -60.0,
    val rms: Double = 0.0,
    val noiseFloorRms: Double = 200.0,
    val active: Boolean = false,
    val mutedByEchoGuard: Boolean = false,
    val segmentsEmitted: Long = 0L,
)

/**
 * Pure-Kotlin zero-model Adaptive Acoustic Energy Gate shared identically across Android (`AudioRecord`)
 * and Linux (`pw-record`/`arecord` + Web UI `/ws/audio-in`):
 * - Processes 20ms mono 16kHz s16le frames (320 samples = 640 bytes);
 * - Continuously adapts ambient noise floor via slow EMA (`alpha = 0.04`) on quiet frames;
 * - Keeps a 500ms pre-roll ring buffer so initial consonants ("管家") and impact onsets are never clipped;
 * - Passes BOTH sustained speech (`>= 350ms`) AND high-energy short hazard transients (`>= 80ms`, e.g. falls,
 *   crashes, glass shatter, sharp alarm beeps) straight into `Gemma 4 E4B` for multimodal `FastQA`;
 * - Closes segments after `700ms` silence hangover OR `12s` ceiling (carrying `0.5s` overlap into the next
 *   segment so continuous multi-sentence speech is never severed mid-word);
 * - Integrates with [HostSpeakerEchoGuard] and thermal/privacy cutoff policies.
 */
class AdaptiveAcousticGate(
    private val minRmsFloor: Double = 65.0,
    private val speechRatioOverFloor: Double = 2.0,
    private val transientMinRms: Double = 4_200.0,
    private val transientRatioOverFloor: Double = 5.5,
    private val onsetFrames: Int = 4, // 80ms sustained onset (catches crisp Chinese wake syllables at desk distance)
    private val preRollFrames: Int = 40, // 800ms pre-roll (preserves initial "管家" even when onset fires mid-word)
    private val silenceHangoverFrames: Int = 35, // 700ms hangover
    private val minSustainedActiveFrames: Int = 14, // 280ms min active speech duration
    private val minTransientActiveFrames: Int = 2, // 40ms sharp impact / glass shatter / alarm burst
    private val maxSegmentFrames: Int = 600, // 12s ceiling
    private val overlapFramesOnCeiling: Int = 25, // 500ms overlap on ceiling split
    private val throttledCooldownMs: Long = 4_000L,
    val echoGuard: HostSpeakerEchoGuard = HostSpeakerEchoGuard(),
) {
    private val frameBytes = 640 // 20ms @ 16kHz s16le mono
    private val residual = ByteArrayOutputStream()
    private val preRoll = ArrayDeque<ByteArray>(preRollFrames + 2)
    private val pendingOnset = ArrayList<ByteArray>()
    private val segmentFrames = ArrayList<ByteArray>()

    // Start safely above typical 80-90 RMS ambient hum, while rapid downward warmup locks onto ~20 RMS phone mics within ~100ms.
    private var noiseFloorRms: Double = maxOf(minRmsFloor, 95.0)
    private var warmupQuietFrames: Int = 0
    private var inSegment: Boolean = false
    private var silenceRun: Int = 0
    private var activeFrameCount: Int = 0
    private var peakRmsInSegment: Double = 0.0
    private var sumRmsInSegment: Double = 0.0
    private var sumSqRmsInSegment: Double = 0.0
    private var sawTransientImpulse: Boolean = false
    private var consecutiveCeilingSplits: Int = 0
    private var lastEmittedAtMs: Long = 0L
    private var segmentsEmittedCount: Long = 0L
    private var lastFrameRms: Double = 0.0
    private var lastMutedByEcho: Boolean = false

    @Synchronized
    fun reset() {
        residual.reset()
        preRoll.clear()
        pendingOnset.clear()
        segmentFrames.clear()
        inSegment = false
        silenceRun = 0
        activeFrameCount = 0
        peakRmsInSegment = 0.0
        sumRmsInSegment = 0.0
        sumSqRmsInSegment = 0.0
        sawTransientImpulse = false
        consecutiveCeilingSplits = 0
    }

    @Synchronized
    fun meterSnapshot(): AcousticMeterSnapshot = AcousticMeterSnapshot(
        dbfs = rmsToDbfs(lastFrameRms),
        rms = lastFrameRms,
        noiseFloorRms = noiseFloorRms,
        active = inSegment,
        mutedByEchoGuard = lastMutedByEcho,
        segmentsEmitted = segmentsEmittedCount,
    )

    @Synchronized
    fun feedPcm16k(
        pcmBytes: ByteArray,
        nowMs: Long = System.currentTimeMillis(),
        perceptionPaused: Boolean = false,
        thermalStage: ThermalStage = ThermalStage.NORMAL,
        roomId: String? = null,
    ): List<AcousticSegment> {
        if (pcmBytes.isEmpty()) return emptyList()
        if (perceptionPaused || thermalStage == ThermalStage.CRITICAL) {
            // Always flush pre-roll, residual bytes, and active segment so pre-pause audio never leaks after resume!
            reset()
            return emptyList()
        }
        if (echoGuard.isMutedNow(nowMs, roomId)) {
            lastMutedByEcho = true
            if (inSegment || pendingOnset.isNotEmpty() || preRoll.isNotEmpty() || residual.size() > 0) {
                reset()
            }
            return emptyList()
        }
        lastMutedByEcho = false

        residual.write(pcmBytes)
        val all = residual.toByteArray()
        val fullFrames = all.size / frameBytes
        if (fullFrames == 0) return emptyList()

        val emitted = ArrayList<AcousticSegment>()
        for (idx in 0 until fullFrames) {
            val start = idx * frameBytes
            val frame = all.copyOfRange(start, start + frameBytes)
            processFrame(frame, nowMs, thermalStage)?.let { emitted.add(it) }
        }
        residual.reset()
        val remOffset = fullFrames * frameBytes
        if (remOffset < all.size) {
            residual.write(all, remOffset, all.size - remOffset)
        }
        return emitted
    }

    /**
     * Flushes any in-progress buffered segment (used when a debug stream or microphone session closes cleanly).
     */
    @Synchronized
    fun flush(nowMs: Long = System.currentTimeMillis()): AcousticSegment? {
        if (!inSegment) return null
        return finalizeSegmentLocked(nowMs = nowMs, carryOverlap = false, thermalStage = ThermalStage.NORMAL)
    }

    private fun processFrame(
        frame: ByteArray,
        nowMs: Long,
        thermalStage: ThermalStage,
    ): AcousticSegment? {
        val rms = computeRms(frame)
        lastFrameRms = rms
        val speechThreshold = maxOf(minRmsFloor, noiseFloorRms * speechRatioOverFloor)
        val transientThreshold = maxOf(transientMinRms, noiseFloorRms * transientRatioOverFloor)
        val isTransient = rms >= transientThreshold
        val isActive = rms >= speechThreshold

        if (!inSegment) {
            if (isActive || isTransient) {
                pendingOnset.add(frame)
                if (isTransient) sawTransientImpulse = true
                if (pendingOnset.size >= onsetFrames || (sawTransientImpulse && pendingOnset.size >= minTransientActiveFrames)) {
                    inSegment = true
                    silenceRun = 0
                    segmentFrames.clear()
                    activeFrameCount = 0
                    peakRmsInSegment = 0.0
                    sumRmsInSegment = 0.0
                    sumSqRmsInSegment = 0.0
                    for (pr in preRoll) {
                        segmentFrames.add(pr)
                    }
                    preRoll.clear()
                    for (ps in pendingOnset) {
                        val prms = computeRms(ps)
                        segmentFrames.add(ps)
                        activeFrameCount += 1
                        if (prms > peakRmsInSegment) peakRmsInSegment = prms
                        sumRmsInSegment += prms
                        sumSqRmsInSegment += prms * prms
                    }
                    pendingOnset.clear()
                }
            } else {
                // If a single-frame sharp impact (20ms) was immediately followed by quiet, still open a transient segment
                // so ultra-short glass shatter / thud impulses are never silently dropped!
                if (sawTransientImpulse && pendingOnset.isNotEmpty()) {
                    inSegment = true
                    silenceRun = 1
                    segmentFrames.clear()
                    activeFrameCount = 0
                    peakRmsInSegment = 0.0
                    sumRmsInSegment = 0.0
                    sumSqRmsInSegment = 0.0
                    for (pr in preRoll) segmentFrames.add(pr)
                    preRoll.clear()
                    for (ps in pendingOnset) {
                        val prms = computeRms(ps)
                        segmentFrames.add(ps)
                        activeFrameCount += 1
                        if (prms > peakRmsInSegment) peakRmsInSegment = prms
                        sumRmsInSegment += prms
                        sumSqRmsInSegment += prms * prms
                    }
                    pendingOnset.clear()
                    segmentFrames.add(frame)
                    return null
                }
                // Adapt floor strictly on quiet non-active frames; descend rapidly during the first 200ms
                // so quiet Android VOICE_RECOGNITION mics (~20 RMS floor) never drop the very first utterance.
                val alpha = if (rms < noiseFloorRms) {
                    if (warmupQuietFrames < 10) 0.45 else 0.08
                } else {
                    0.04
                }
                if (warmupQuietFrames < 10) warmupQuietFrames += 1
                noiseFloorRms = (noiseFloorRms * (1.0 - alpha) + rms * alpha).coerceIn(18.0, 2_500.0)
                if (pendingOnset.isNotEmpty()) {
                    for (ps in pendingOnset) pushPreRoll(ps)
                    pendingOnset.clear()
                    sawTransientImpulse = false
                }
                pushPreRoll(frame)
            }
            return null
        }

        segmentFrames.add(frame)
        if (isActive || isTransient) {
            silenceRun = 0
            activeFrameCount += 1
            if (rms > peakRmsInSegment) peakRmsInSegment = rms
            sumRmsInSegment += rms
            sumSqRmsInSegment += rms * rms
            if (isTransient) sawTransientImpulse = true
        } else {
            silenceRun += 1
        }

        val hitSilenceEnd = silenceRun >= silenceHangoverFrames
        val hitMaxCeiling = segmentFrames.size >= maxSegmentFrames
        if (hitSilenceEnd || hitMaxCeiling) {
            return finalizeSegmentLocked(
                nowMs = nowMs,
                carryOverlap = hitMaxCeiling && !hitSilenceEnd,
                thermalStage = thermalStage,
            )
        }
        return null
    }

    private fun finalizeSegmentLocked(
        nowMs: Long,
        carryOverlap: Boolean,
        thermalStage: ThermalStage,
    ): AcousticSegment? {
        val meanRms = if (activeFrameCount > 0) sumRmsInSegment / activeFrameCount else 0.0
        val variance = if (activeFrameCount > 1) {
            (sumSqRmsInSegment / activeFrameCount) - (meanRms * meanRms)
        } else {
            0.0
        }
        val stdRms = sqrt(variance.coerceAtLeast(0.0))
        val coeffOfVariation = if (meanRms > 1.0) stdRms / meanRms else 1.0

        // Detect steady-state HVAC/fan step-up: if continuous active signal hits the 12s ceiling with
        // near-constant envelope (CV < 0.12) and no transient spike, adapt the noise floor upward instead
        // of endlessly re-triggering every 12 seconds!
        val isSteadyNoiseStep = carryOverlap && !sawTransientImpulse && activeFrameCount >= (maxSegmentFrames * 8) / 10 && coeffOfVariation < 0.12
        if (isSteadyNoiseStep) {
            consecutiveCeilingSplits += 1
            noiseFloorRms = maxOf(noiseFloorRms, meanRms * 0.85).coerceAtMost(2_500.0)
            if (consecutiveCeilingSplits >= 2) {
                segmentFrames.clear()
                inSegment = false
                silenceRun = 0
                activeFrameCount = 0
                peakRmsInSegment = 0.0
                sumRmsInSegment = 0.0
                sumSqRmsInSegment = 0.0
                sawTransientImpulse = false
                return null
            }
        } else if (!carryOverlap) {
            consecutiveCeilingSplits = 0
        }

        val qualifiesSpeech = activeFrameCount >= minSustainedActiveFrames
        val qualifiesTransient = sawTransientImpulse && activeFrameCount >= 1
        val throttleBlocked = thermalStage == ThermalStage.THROTTLED &&
            !qualifiesTransient &&
            (nowMs - lastEmittedAtMs) < throttledCooldownMs

        val outSegment = if ((qualifiesSpeech || qualifiesTransient) && !throttleBlocked) {
            val rawOut = ByteArrayOutputStream(segmentFrames.size * frameBytes)
            for (f in segmentFrames) rawOut.write(f)
            val pcm = normalizePcm16(rawOut.toByteArray())
            val kind = if (!qualifiesSpeech && qualifiesTransient) {
                AcousticTriggerKind.TRANSIENT_IMPULSE
            } else {
                AcousticTriggerKind.SPEECH_ACTIVITY
            }
            lastEmittedAtMs = nowMs
            segmentsEmittedCount += 1
            AcousticSegment(
                pcm16LeBytes = pcm,
                sampleRateHz = 16_000,
                durationMs = (pcm.size / 2L) * 1000L / 16_000L,
                peakRms = peakRmsInSegment,
                meanRms = meanRms,
                noiseFloorRms = noiseFloorRms,
                triggerKind = kind,
                capturedAtMs = nowMs,
                audioNormalized = true,
            )
        } else {
            null
        }

        if (carryOverlap && segmentFrames.size > overlapFramesOnCeiling) {
            val tail = segmentFrames.takeLast(overlapFramesOnCeiling)
            segmentFrames.clear()
            segmentFrames.addAll(tail)
            silenceRun = 0
            activeFrameCount = 0
            peakRmsInSegment = 0.0
            sumRmsInSegment = 0.0
            sumSqRmsInSegment = 0.0
            sawTransientImpulse = false
            // Stay in active segment mode with 0.5s sliding overlap
            inSegment = true
        } else {
            segmentFrames.clear()
            inSegment = false
            silenceRun = 0
            activeFrameCount = 0
            peakRmsInSegment = 0.0
            sumRmsInSegment = 0.0
            sumSqRmsInSegment = 0.0
            sawTransientImpulse = false
        }

        return outSegment
    }

    private fun pushPreRoll(frame: ByteArray) {
        if (preRoll.size >= preRollFrames) preRoll.removeFirst()
        preRoll.addLast(frame)
    }

    companion object {
        fun computeRms(pcm16Le: ByteArray): Double {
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

        fun rmsToDbfs(rms: Double): Double {
            if (rms <= 1.0) return -90.0
            return (20.0 * log10(rms / 32_768.0)).coerceIn(-90.0, 0.0)
        }

        /**
         * Parses a RIFF/WAVE header (strictly validating 16kHz Mono 16-bit PCM `fmt ` chunk!) and returns
         * raw PCM16LE bytes; passes non-RIFF raw PCM16LE bytes through unchanged.
         */
        fun extractPcm16FromWavOrRaw(bytes: ByteArray): ByteArray {
            if (bytes.size >= 12 &&
                bytes[0] == 'R'.code.toByte() &&
                bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() &&
                bytes[3] == 'F'.code.toByte()
            ) {
                require(bytes.size >= 44 && String(bytes, 8, 4, Charsets.US_ASCII) == "WAVE") {
                    "无效的 RIFF/WAVE 音频文件头"
                }
                fun u16(off: Int): Int = (bytes[off].toInt() and 0xFF) or ((bytes[off + 1].toInt() and 0xFF) shl 8)
                fun u32(off: Int): Int = (bytes[off].toInt() and 0xFF) or
                    ((bytes[off + 1].toInt() and 0xFF) shl 8) or
                    ((bytes[off + 2].toInt() and 0xFF) shl 16) or
                    ((bytes[off + 3].toInt() and 0xFF) shl 24)

                var fmtValidated = false
                var dataRange: Pair<Int, Int>? = null
                var idx = 12
                while (idx + 8 <= bytes.size) {
                    val tag = String(bytes, idx, 4, Charsets.US_ASCII)
                    val sz = u32(idx + 4)
                    if (sz < 0) break
                    val chunkStart = idx + 8
                    if (tag == "fmt " && chunkStart + 16 <= bytes.size) {
                        val audioFmt = u16(chunkStart)
                        val channels = u16(chunkStart + 2)
                        val sampleRate = u32(chunkStart + 4)
                        val bitsPerSample = u16(chunkStart + 14)
                        require(audioFmt == 1 && channels == 1 && sampleRate == 16_000 && bitsPerSample == 16) {
                            "WAV 仅支持 16kHz 单声道 16-bit PCM (收到: fmt=$audioFmt, ch=$channels, sr=$sampleRate, bits=$bitsPerSample)"
                        }
                        fmtValidated = true
                    } else if (tag == "data" && sz > 0) {
                        val end = minOf(bytes.size, chunkStart + sz)
                        dataRange = chunkStart to end
                    }
                    // RIFF chunks are word-aligned (padded to even byte boundary)
                    idx = chunkStart + sz + (sz and 1)
                }
                require(fmtValidated && dataRange != null) { "WAV 缺少有效的 fmt 或 data 块" }
                return bytes.copyOfRange(dataRange.first, dataRange.second)
            }
            return bytes
        }

        /**
         * Active-speech gain normalization toward ~-19 dBFS (target active RMS 3600) for quiet far-field
         * microphone captures:
         * - Measures active 20ms speech frames rather than whole-clip RMS so 1.5s of pre-roll/hangover silence
         *   never dilutes speech below the gain gate;
         * - Bounds gain using the 90th-percentile active-frame RMS (4x speech crest headroom) + smooth tanh
         *   soft-knee limiter above 26,000 so brief 20-60ms desk taps / phone thumps never starve voice gain
         *   or hard-clip.
         */
        fun normalizePcm16(pcm16Le: ByteArray, targetRms: Double = 3_600.0): ByteArray {
            val samples = pcm16Le.size / 2
            if (samples < 160) return pcm16Le
            val frameSamples = 320 // 20ms @ 16kHz
            val frameCount = (samples + frameSamples - 1) / frameSamples
            val frameRms = DoubleArray(frameCount)
            for (f in 0 until frameCount) {
                val start = f * frameSamples
                val end = minOf(samples, start + frameSamples)
                var sumSq = 0.0
                for (i in start until end) {
                    val lo = pcm16Le[i * 2].toInt() and 0xFF
                    val hi = pcm16Le[i * 2 + 1].toInt()
                    val s = (hi shl 8) or lo
                    sumSq += s.toDouble() * s.toDouble()
                }
                frameRms[f] = sqrt(sumSq / (end - start).coerceAtLeast(1))
            }
            val sortedFrames = frameRms.sortedArray()
            val quietP20 = sortedFrames[(frameCount * 20 / 100).coerceIn(0, frameCount - 1)]
            val activeCutoff = maxOf(45.0, quietP20 * 2.0)
            val activeFrames = sortedFrames.filter { it >= activeCutoff }
            val speechPool = when {
                activeFrames.isNotEmpty() -> activeFrames
                // Tight-trimmed speech with no quiet margins still exceeds steady room floor
                quietP20 >= 60.0 -> sortedFrames.asList()
                else -> return pcm16Le
            }
            val activeRms = speechPool[(speechPool.size * 70 / 100).coerceIn(0, speechPool.lastIndex)]
            if (activeRms < 45.0) return pcm16Le

            val p90FrameRms = speechPool[(speechPool.size * 90 / 100).coerceIn(0, speechPool.lastIndex)]
            val desiredGain = (targetRms / activeRms).coerceIn(1.0, 20.0)
            val peakSafeGain = (26_000.0 / (p90FrameRms * 4.0).coerceAtLeast(1.0)).coerceAtLeast(1.0)
            val gain = minOf(desiredGain, peakSafeGain)
            if (gain <= 1.05) return pcm16Le

            val knee = 26_000.0
            val headroom = 6_767.0
            val out = ByteArray(pcm16Le.size)
            for (i in 0 until samples) {
                val lo = pcm16Le[i * 2].toInt() and 0xFF
                val hi = pcm16Le[i * 2 + 1].toInt()
                val s = (hi shl 8) or lo
                val amplified = s * gain
                val limited = when {
                    amplified > knee -> knee + headroom * tanh((amplified - knee) / headroom)
                    amplified < -knee -> -(knee + headroom * tanh((-amplified - knee) / headroom))
                    else -> amplified
                }
                val scaled = limited.toInt().coerceIn(-32_767, 32_767)
                out[i * 2] = (scaled and 0xFF).toByte()
                out[i * 2 + 1] = ((scaled ushr 8) and 0xFF).toByte()
            }
            return out
        }
    }
}

/**
 * Shared cross-platform speaker self-echo guard & 20-second per-room follow-up conversation window.
 * Suppresses host mic capture while the Butler speaks over a room speaker so Miloco never answers itself.
 */
class HostSpeakerEchoGuard(private val clockMs: () -> Long = System::currentTimeMillis) {
    data class ActiveFollowUpContext(
        val roomId: String,
        val spokenText: String,
        val spokenAtMs: Long,
        val expectsReply: Boolean,
    )

    private data class FollowUpWindow(
        val startMs: Long,
        val untilMs: Long,
        val spokenText: String,
        val spokenAtMs: Long,
        val expectsReply: Boolean,
    )

    @Volatile
    private var globalMuteUntilMs: Long = 0L

    private val muteUntilByRoom = ConcurrentHashMap<String, Long>()
    // Separate deadlines let one player stop early while TTS or another player is still audible.
    private val playbackDeadlines = mutableMapOf<PlaybackMute, Long>()

    inner class PlaybackMute internal constructor(internal val roomId: String?) {
        private var finished = false

        fun extendFor(durationMs: Long) = synchronized(playbackDeadlines) {
            if (!finished) {
                val deadline = playbackDeadline(clockMs(), durationMs)
                playbackDeadlines[this] = maxOf(playbackDeadlines[this] ?: deadline, deadline)
            }
        }

        fun finishWithTail(tailMs: Long = PLAYBACK_TAIL_MS) = synchronized(playbackDeadlines) {
            if (!finished) {
                finished = true
                playbackDeadlines[this] = playbackDeadline(clockMs(), tailMs)
            }
        }
    }

    /** Cover the clip and the acoustic tail after its last sample. */
    fun muteForPlaybackMs(durationMs: Long, roomId: String? = null): PlaybackMute = synchronized(playbackDeadlines) {
        val now = clockMs()
        playbackDeadlines.values.removeAll { it <= now }
        PlaybackMute(roomId?.trim()?.takeIf { it.isNotEmpty() }).also {
            playbackDeadlines[it] = playbackDeadline(playbackDeadline(now, durationMs), PLAYBACK_TAIL_MS)
        }
    }

    private fun playbackDeadline(now: Long, durationMs: Long): Long {
        val duration = durationMs.coerceAtLeast(0)
        return if (now > Long.MAX_VALUE - duration) Long.MAX_VALUE else now + duration
    }

    @Volatile
    private var lastSpokenText: String = ""

    private val followUpByRoom = ConcurrentHashMap<String, FollowUpWindow>()

    fun recordSpeakerPlayback(
        text: String,
        roomId: String? = null,
        openFollowUpWindow: Boolean = true,
        nowMs: Long = clockMs(),
        expectsReply: Boolean? = null,
    ) {
        val clean = text.trim()
        val estimatedDurationMs = (1_600L + (clean.length.coerceAtMost(80) * 195L)).coerceIn(2_400L, 12_000L)
        val muteEnd = nowMs + estimatedDurationMs
        val cleanRoom = roomId?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanRoom != null) {
            muteUntilByRoom.merge(cleanRoom, muteEnd) { a, b -> maxOf(a, b) }
        } else {
            globalMuteUntilMs = maxOf(globalMuteUntilMs, muteEnd)
        }
        lastSpokenText = clean
        if (openFollowUpWindow && cleanRoom != null && clean.isNotEmpty()) {
            val inferredExpects = expectsReply ?: (
                '？' in clean || '?' in clean || "请问" in clean || "吗" in clean || "哪" in clean || "需要我" in clean
                )
            followUpByRoom[cleanRoom] = FollowUpWindow(
                startMs = muteEnd,
                untilMs = muteEnd + FOLLOW_UP_WINDOW_MS,
                spokenText = clean.take(100),
                spokenAtMs = nowMs,
                expectsReply = inferredExpects,
            )
        }
    }

    fun isMutedNow(nowMs: Long = clockMs(), roomId: String? = null): Boolean {
        if (isMutedByTts(nowMs, roomId)) return true
        val cleanRoom = roomId?.trim()?.takeIf { it.isNotEmpty() }
        return synchronized(playbackDeadlines) {
            playbackDeadlines.any { (mute, until) ->
                nowMs < until && (cleanRoom == null || mute.roomId == null || mute.roomId == cleanRoom)
            }
        }
    }

    fun isMutedByTts(nowMs: Long = clockMs(), roomId: String? = null): Boolean {
        if (nowMs < globalMuteUntilMs) return true
        val cleanRoom = roomId?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanRoom != null) {
            val roomEnd = muteUntilByRoom[cleanRoom] ?: 0L
            return nowMs < roomEnd
        }
        // When caller didn't specify a room (legacy single-room call), check if ANY room is actively playing
        return muteUntilByRoom.values.any { nowMs < it }
    }

    fun activeFollowUp(roomId: String?, nowMs: Long = clockMs()): ActiveFollowUpContext? {
        if (roomId.isNullOrBlank()) return null
        val win = followUpByRoom[roomId] ?: return null
        if (nowMs < win.spokenAtMs || nowMs !in (win.startMs - 1_500L)..win.untilMs) return null
        return ActiveFollowUpContext(
            roomId = roomId,
            spokenText = win.spokenText,
            spokenAtMs = win.spokenAtMs,
            expectsReply = win.expectsReply,
        )
    }

    fun isInFollowUpWindow(roomId: String?, nowMs: Long = clockMs()): Boolean =
        activeFollowUp(roomId, nowMs) != null

    fun clearFollowUpWindow(roomId: String?) {
        if (!roomId.isNullOrBlank()) followUpByRoom.remove(roomId)
    }

    fun clearMute(roomId: String? = null) {
        val cleanRoom = roomId?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanRoom != null) {
            muteUntilByRoom.remove(cleanRoom)
        } else {
            globalMuteUntilMs = 0L
        }
    }

    fun lastSpokenSummary(): String = lastSpokenText

    companion object {
        const val PLAYBACK_TAIL_MS: Long = 600L
        const val FOLLOW_UP_WINDOW_MS: Long = 20_000L
    }
}
