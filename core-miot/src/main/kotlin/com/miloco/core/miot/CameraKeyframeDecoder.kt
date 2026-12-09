package com.miloco.core.miot

import com.miloco.core.domain.PrivacyMask
import java.io.Closeable

/**
 * Streaming Opus-to-16kHz-PCM16 decoder handle (optional; used by desktop/Linux legacy camera ASR).
 */
interface CameraOpusStreamDecoder : Closeable {
    fun feedOpusPacket(opusPacket: ByteArray, durationMs: Int = 40)
    fun isAlive(): Boolean
}

/**
 * Cross-platform H.265/H.264 Annex-B keyframe decoder contract shared by:
 * - Linux / macOS / Windows `:server-host` (`FfmpegCameraDecoder`), and
 * - Android `:app` / `:core-media-android` (`AndroidMediaCodecKeyframeDecoder`).
 *
 * Implementations MUST enforce solid-black `privacyMasks` strictly BEFORE ROI cropping, JPEG encoding,
 * or 16x16 luma grid sampling so masked regions never leak into buffers or VLM inputs.
 */
interface CameraKeyframeDecoder {
    fun decodeKeyframeToJpeg(
        bundle: AnnexBKeyframeBundle,
        privacyMasks: List<PrivacyMask> = emptyList(),
        roiRect: List<Float>? = null,
        maxWidth: Int = 1280,
        jpegQuality: Int = 5,
    ): ByteArray?

    fun decodeLumaGrid16x16(
        bundle: AnnexBKeyframeBundle,
        privacyMasks: List<PrivacyMask> = emptyList(),
    ): ByteArray?

    fun openOpusStreamDecoder(
        channels: Int = 1,
        inputSampleRate: Int = 16_000,
        onPcm16kChunk: (ByteArray) -> Unit,
    ): CameraOpusStreamDecoder? = null
}
