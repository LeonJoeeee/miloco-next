package com.miloco.host

import com.miloco.core.domain.PrivacyMask
import com.miloco.core.miot.AnnexBKeyframeBundle
import com.miloco.core.miot.CameraKeyframeDecoder
import com.miloco.core.miot.CameraOpusStreamDecoder
import com.miloco.core.miot.MissMediaPacket
import com.miloco.core.miot.OggOpusMuxer
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.OutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Desktop/Linux FFmpeg-backed decoder for Xiaomi MISS H.265/H.264 keyframes (with pre-crop solid-black
 * privacy mask `drawbox` enforcement & strict 4s kill timeout) and low-latency OggOpus audio streams.
 */
class FfmpegCameraDecoder(
    private val ffmpegBinary: String = findFfmpegBinary(),
) : CameraKeyframeDecoder {
    /**
     * Decodes a self-contained Annex-B keyframe bundle (`[VPS+SPS+PPS+IRAP]` or `[SPS+PPS+IDR]`) into a
     * JPEG image. Applies any configured `PrivacyMask` rectangles strictly BEFORE ROI crop or scaling so
     * masked regions stay 100% solid black in every output!
     */
    override fun decodeKeyframeToJpeg(
        bundle: AnnexBKeyframeBundle,
        privacyMasks: List<PrivacyMask>,
        roiRect: List<Float>?,
        maxWidth: Int,
        jpegQuality: Int,
    ): ByteArray? {
        val inputFormat = when (bundle.codecId) {
            MissMediaPacket.CODEC_H265 -> "hevc"
            MissMediaPacket.CODEC_H264 -> "h264"
            else -> return null
        }

        val filters = ArrayList<String>()
        for (mask in privacyMasks) {
            if (mask.rect.size < 4) continue
            val x = mask.rect[0].coerceIn(0f, 1f)
            val y = mask.rect[1].coerceIn(0f, 1f)
            val w = mask.rect[2].coerceIn(0f, 1f - x)
            val h = mask.rect[3].coerceIn(0f, 1f - y)
            if (w > 0.002f && h > 0.002f) {
                filters.add(
                    String.format(
                        Locale.US,
                        "drawbox=x=iw*%.4f:y=ih*%.4f:w=iw*%.4f:h=ih*%.4f:color=black:t=fill",
                        x,
                        y,
                        w,
                        h,
                    ),
                )
            }
        }
        if (roiRect != null && roiRect.size >= 4) {
            val rx = roiRect[0].coerceIn(0f, 0.95f)
            val ry = roiRect[1].coerceIn(0f, 0.95f)
            val rw = roiRect[2].coerceIn(0.05f, 1f - rx)
            val rh = roiRect[3].coerceIn(0.05f, 1f - ry)
            filters.add(
                String.format(
                    Locale.US,
                    "crop=w=iw*%.4f:h=ih*%.4f:x=iw*%.4f:y=ih*%.4f",
                    rw,
                    rh,
                    rx,
                    ry,
                ),
            )
        }
        filters.add("scale='min($maxWidth,iw)':-2")

        val cmd = listOf(
            ffmpegBinary,
            "-hide_banner",
            "-loglevel",
            "error",
            "-f",
            inputFormat,
            "-i",
            "pipe:0",
            "-frames:v",
            "1",
            "-vf",
            filters.joinToString(","),
            "-q:v",
            jpegQuality.coerceIn(2, 12).toString(),
            "-f",
            "image2pipe",
            "-vcodec",
            "mjpeg",
            "pipe:1",
        )
        return runFfmpegPipe(cmd, bundle.annexBBytes, timeoutMs = 4_500L)
            ?.takeIf { it.size > 4 && it[0] == 0xFF.toByte() && it[1] == 0xD8.toByte() }
    }

    /**
     * Decodes a 16×16 grayscale luma grid (256 bytes, with privacy masks painted black first) for ultra-low-CPU
     * proactive visual scene-change detection (zero LLM tokens while room is static).
     */
    override fun decodeLumaGrid16x16(
        bundle: AnnexBKeyframeBundle,
        privacyMasks: List<PrivacyMask>,
    ): ByteArray? {
        val inputFormat = when (bundle.codecId) {
            MissMediaPacket.CODEC_H265 -> "hevc"
            MissMediaPacket.CODEC_H264 -> "h264"
            else -> return null
        }
        val filters = ArrayList<String>()
        for (mask in privacyMasks) {
            if (mask.rect.size < 4) continue
            val x = mask.rect[0].coerceIn(0f, 1f)
            val y = mask.rect[1].coerceIn(0f, 1f)
            val w = mask.rect[2].coerceIn(0f, 1f - x)
            val h = mask.rect[3].coerceIn(0f, 1f - y)
            if (w > 0.002f && h > 0.002f) {
                filters.add(
                    String.format(
                        Locale.US,
                        "drawbox=x=iw*%.4f:y=ih*%.4f:w=iw*%.4f:h=ih*%.4f:color=black:t=fill",
                        x, y, w, h,
                    ),
                )
            }
        }
        filters.add("scale=16:16:flags=area")
        filters.add("format=gray")
        val cmd = listOf(
            ffmpegBinary,
            "-hide_banner",
            "-loglevel", "error",
            "-f", inputFormat,
            "-i", "pipe:0",
            "-frames:v", "1",
            "-vf", filters.joinToString(","),
            "-f", "rawvideo",
            "-pix_fmt", "gray",
            "pipe:1",
        )
        return runFfmpegPipe(cmd, bundle.annexBBytes, timeoutMs = 3_000L)?.takeIf { it.size == 256 }
    }

    /**
     * Converts any browser-recorded audio upload (WebM/Opus/MP4/WAV) into clean 16kHz Mono 16-bit LE PCM.
     */
    fun transcodeAudioToPcm16k(inputBytes: ByteArray): ByteArray? {
        if (inputBytes.isEmpty()) return null
        val cmd = listOf(
            ffmpegBinary,
            "-hide_banner",
            "-loglevel",
            "error",
            "-i",
            "pipe:0",
            "-ar",
            "16000",
            "-ac",
            "1",
            "-f",
            "s16le",
            "pipe:1",
        )
        return runFfmpegPipe(cmd, inputBytes, timeoutMs = 6_000L)?.takeIf { it.isNotEmpty() }
    }

    /**
     * Scales an uploaded member reference portrait (JPEG/PNG/WebP) to a compact `<= 384px` JPEG
     * for low-token multimodal identity matching.
     */
    fun transcodePortraitToJpeg384(inputBytes: ByteArray): ByteArray? {
        if (inputBytes.isEmpty() || inputBytes.size > 8 * 1024 * 1024) return null
        val cmd = listOf(
            ffmpegBinary,
            "-hide_banner",
            "-loglevel",
            "error",
            "-i",
            "pipe:0",
            "-frames:v",
            "1",
            "-vf",
            "scale='min(384,iw)':-2",
            "-q:v",
            "5",
            "-f",
            "image2pipe",
            "-vcodec",
            "mjpeg",
            "pipe:1",
        )
        return runFfmpegPipe(cmd, inputBytes, timeoutMs = 4_000L)
            ?.takeIf { it.size > 4 && it[0] == 0xFF.toByte() && it[1] == 0xD8.toByte() }
    }

    /**
     * Opens a persistent low-latency OggOpus -> 16kHz Mono PCM16 streaming decoder backed by a single
     * `ffmpeg` process with drained stderr and deterministic cleanup.
     */
    override fun openOpusStreamDecoder(
        channels: Int,
        inputSampleRate: Int,
        onPcm16kChunk: (ByteArray) -> Unit,
    ): OpusStreamDecoder = OpusStreamDecoder(
        ffmpegBinary = ffmpegBinary,
        channels = channels,
        inputSampleRate = inputSampleRate,
        onPcm16kChunk = onPcm16kChunk,
    )

    private fun runFfmpegPipe(cmd: List<String>, inputBytes: ByteArray, timeoutMs: Long): ByteArray? {
        val proc = runCatching { ProcessBuilder(cmd).start() }.getOrNull() ?: return null
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val outThread = Thread {
            runCatching { proc.inputStream.copyTo(stdout) }
        }.apply { isDaemon = true; start() }
        val errThread = Thread {
            runCatching { proc.errorStream.copyTo(stderr) }
        }.apply { isDaemon = true; start() }

        return try {
            runCatching {
                proc.outputStream.use { os ->
                    os.write(inputBytes)
                    os.flush()
                }
            }
            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return null
            }
            outThread.join(1_000L)
            errThread.join(500L)
            if (proc.exitValue() == 0) stdout.toByteArray() else null
        } catch (_: Throwable) {
            proc.destroyForcibly()
            null
        } finally {
            runCatching { proc.destroy() }
        }
    }

    companion object {
        fun findFfmpegBinary(): String {
            for (cand in listOf("/usr/bin/ffmpeg", "/usr/local/bin/ffmpeg", "/opt/homebrew/bin/ffmpeg")) {
                if (File(cand).canExecute()) return cand
            }
            return "ffmpeg"
        }
    }
}

/**
 * Persistent low-latency OggOpus -> 16kHz Mono PCM16 pipe (`-fflags +nobuffer+flush_packets -probesize 4096`).
 */
class OpusStreamDecoder(
    ffmpegBinary: String,
    channels: Int,
    inputSampleRate: Int,
    private val onPcm16kChunk: (ByteArray) -> Unit,
) : CameraOpusStreamDecoder {
    private val closed = AtomicBoolean(false)
    private val muxer = OggOpusMuxer(channels = channels, inputSampleRate = inputSampleRate)
    private val process: Process
    private val stdin: OutputStream
    private val readerThread: Thread
    private val stderrThread: Thread

    init {
        val cmd = listOf(
            ffmpegBinary,
            "-hide_banner",
            "-loglevel",
            "error",
            "-fflags",
            "+nobuffer+flush_packets",
            "-flags",
            "low_delay",
            "-probesize",
            "4096",
            "-analyzeduration",
            "100000",
            "-f",
            "ogg",
            "-i",
            "pipe:0",
            "-af",
            "highpass=f=100,lowpass=f=7600",
            "-ar",
            "16000",
            "-ac",
            "1",
            "-f",
            "s16le",
            "pipe:1",
        )
        process = ProcessBuilder(cmd).start()
        stdin = process.outputStream
        stdin.write(muxer.buildHeaderPages())
        stdin.flush()

        stderrThread = Thread({
            runCatching {
                val buf = ByteArray(1024)
                while (!closed.get() && process.errorStream.read(buf) >= 0) {
                    // drain stderr to prevent pipe blocking
                }
            }
        }, "miloco-opus-stderr").apply { isDaemon = true; start() }

        readerThread = Thread({
            val buf = ByteArray(2560) // ~80ms chunks at 16kHz mono s16le
            try {
                val inp = process.inputStream
                while (!closed.get()) {
                    val n = inp.read(buf)
                    if (n < 0) break
                    if (n > 0) {
                        onPcm16kChunk(buf.copyOf(n))
                    }
                }
            } catch (_: Throwable) {
                // exit cleanly on close
            }
        }, "miloco-opus-pcm").apply { isDaemon = true; start() }
    }

    @Synchronized
    override fun feedOpusPacket(opusPacket: ByteArray, durationMs: Int) {
        if (closed.get() || !process.isAlive) return
        runCatching {
            stdin.write(muxer.buildAudioPage(opusPacket, durationMs = durationMs))
            stdin.flush()
        }.onFailure {
            close()
        }
    }

    override fun isAlive(): Boolean = !closed.get() && process.isAlive

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { stdin.close() }
        runCatching { process.destroy() }
        runCatching {
            if (!process.waitFor(800L, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
            }
        }
        readerThread.interrupt()
        stderrThread.interrupt()
    }
}
