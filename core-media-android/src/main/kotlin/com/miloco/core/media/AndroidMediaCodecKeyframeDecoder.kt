package com.miloco.core.media

import android.graphics.Bitmap
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import com.miloco.core.domain.PrivacyMask
import com.miloco.core.miot.AnnexBKeyframeBundle
import com.miloco.core.miot.AnnexBKeyframeExtractor
import com.miloco.core.miot.CameraKeyframeDecoder
import com.miloco.core.miot.MissMediaPacket
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/**
 * Pure-Kotlin YUV 4:2:0 planar/semi-planar conversion helpers with built-in pre-output privacy masking,
 * keeping pixel math 100% JVM unit-testable without Android device/emulator instrumentation.
 */
object Yuv420FrameConverter {
    /**
     * Converts a cropped YUV_420_888 plane set directly into an ARGB_8888 pixel array of size
     * `cropWidth * cropHeight` (Rec.601 full/video range clamped to 0..255).
     */
    fun yuv420ToArgb(
        yData: ByteArray,
        uData: ByteArray,
        vData: ByteArray,
        yRowStride: Int,
        yPixelStride: Int,
        uRowStride: Int,
        uPixelStride: Int,
        vRowStride: Int,
        vPixelStride: Int,
        cropLeft: Int,
        cropTop: Int,
        cropWidth: Int,
        cropHeight: Int,
    ): IntArray {
        require(cropWidth > 0 && cropHeight > 0) { "Invalid crop dimensions ${cropWidth}x$cropHeight" }
        val out = IntArray(cropWidth * cropHeight)
        var outIdx = 0
        for (row in 0 until cropHeight) {
            val srcY = cropTop + row
            val yRowBase = srcY * yRowStride
            val uvRow = srcY ushr 1
            val uRowBase = uvRow * uRowStride
            val vRowBase = uvRow * vRowStride
            for (col in 0 until cropWidth) {
                val srcX = cropLeft + col
                val yOffset = yRowBase + srcX * yPixelStride
                val uvCol = srcX ushr 1
                val uOffset = uRowBase + uvCol * uPixelStride
                val vOffset = vRowBase + uvCol * vPixelStride
                val yVal = if (yOffset in yData.indices) (yData[yOffset].toInt() and 0xFF) else 0
                val uVal = if (uOffset in uData.indices) ((uData[uOffset].toInt() and 0xFF) - 128) else 0
                val vVal = if (vOffset in vData.indices) ((vData[vOffset].toInt() and 0xFF) - 128) else 0

                val c = (yVal - 16).coerceAtLeast(0)
                val r = ((298 * c + 409 * vVal + 128) shr 8).coerceIn(0, 255)
                val g = ((298 * c - 100 * uVal - 208 * vVal + 128) shr 8).coerceIn(0, 255)
                val b = ((298 * c + 516 * uVal + 128) shr 8).coerceIn(0, 255)
                out[outIdx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return out
    }

    /**
     * Computes a 16x16 (256-byte) grayscale luma grid directly from the Y plane of a YUV_420_888 frame,
     * forcing any pixel inside `privacyMasks` to `0` (`#000000`) BEFORE averaging so masked zones never
     * leak luminance or trigger false motion diffs.
     */
    fun yPlaneToLumaGrid16x16(
        yData: ByteArray,
        yRowStride: Int,
        yPixelStride: Int,
        cropLeft: Int,
        cropTop: Int,
        cropWidth: Int,
        cropHeight: Int,
        privacyMasks: List<PrivacyMask>,
    ): ByteArray {
        val grid = ByteArray(256)
        if (cropWidth <= 0 || cropHeight <= 0) return grid
        val maskRects = privacyMasks.mapNotNull { m ->
            if (m.rect.size < 4) return@mapNotNull null
            val nx = m.rect[0].coerceIn(0f, 1f)
            val ny = m.rect[1].coerceIn(0f, 1f)
            val nw = m.rect[2].coerceIn(0f, 1f - nx)
            val nh = m.rect[3].coerceIn(0f, 1f - ny)
            if (nw <= 0.002f || nh <= 0.002f) return@mapNotNull null
            intArrayOf(
                (nx * cropWidth).toInt().coerceIn(0, cropWidth),
                (ny * cropHeight).toInt().coerceIn(0, cropHeight),
                ((nx + nw) * cropWidth).roundToInt().coerceIn(0, cropWidth),
                ((ny + nh) * cropHeight).roundToInt().coerceIn(0, cropHeight),
            )
        }

        // Subsample densely inside each 16x16 cell (step <= 4px) for sub-millisecond luma diffing on mobile CPUs
        val stepX = (cropWidth / 128).coerceAtLeast(1)
        val stepY = (cropHeight / 128).coerceAtLeast(1)
        for (by in 0 until 16) {
            val y0 = (by * cropHeight) / 16
            val y1 = (((by + 1) * cropHeight) / 16).coerceAtLeast(y0 + 1)
            for (bx in 0 until 16) {
                val x0 = (bx * cropWidth) / 16
                val x1 = (((bx + 1) * cropWidth) / 16).coerceAtLeast(x0 + 1)
                var sum = 0L
                var count = 0
                var y = y0
                while (y < y1) {
                    val rowBase = (cropTop + y) * yRowStride
                    var x = x0
                    while (x < x1) {
                        var masked = false
                        for (rect in maskRects) {
                            if (x >= rect[0] && x < rect[2] && y >= rect[1] && y < rect[3]) {
                                masked = true
                                break
                            }
                        }
                        if (!masked) {
                            val offset = rowBase + (cropLeft + x) * yPixelStride
                            if (offset in yData.indices) {
                                sum += (yData[offset].toInt() and 0xFF)
                            }
                        }
                        count += 1
                        x += stepX
                    }
                    y += stepY
                }
                grid[by * 16 + bx] = if (count > 0) (sum / count).toInt().coerceIn(0, 255).toByte() else 0
            }
        }
        return grid
    }
}

/**
 * Native Android `MediaCodec` single-keyframe H.265/HEVC & H.264/AVC decoder for Xiaomi `MISS + CS2`
 * camera streams (zero FFmpeg / native binary bloat):
 * - Uses hardware decoder first with automatic fallback to Android's built-in software codec (`c2.android.*`);
 * - Reads normalized `ImageFormat.YUV_420_888` via `codec.getOutputImage()` to handle vendor-specific strides;
 * - Strictly applies `#000000` `PreBufferPrivacyMasker` BEFORE ROI crop, downscaling, or JPEG encoding;
 * - Serializes decoder instances via `decodeLock` so concurrent MJPEG / `inspect_camera` / motion checks
 *   never exhaust Android's limited hardware codec pool.
 */
class AndroidMediaCodecKeyframeDecoder : CameraKeyframeDecoder {
    private val decodeLock = Any()

    override fun decodeKeyframeToJpeg(
        bundle: AnnexBKeyframeBundle,
        privacyMasks: List<PrivacyMask>,
        roiRect: List<Float>?,
        maxWidth: Int,
        jpegQuality: Int,
    ): ByteArray? = synchronized(decodeLock) {
        decodeSingleKeyframe(bundle) { image ->
            val rect = image.cropRect
            val w = rect.width()
            val h = rect.height()
            if (w <= 0 || h <= 0 || image.planes.size < 3) return@decodeSingleKeyframe null
            val pY = image.planes[0]
            val pU = image.planes[1]
            val pV = image.planes[2]
            val yBytes = bufferToByteArray(pY.buffer)
            val uBytes = bufferToByteArray(pU.buffer)
            val vBytes = bufferToByteArray(pV.buffer)

            val argb = Yuv420FrameConverter.yuv420ToArgb(
                yData = yBytes,
                uData = uBytes,
                vData = vBytes,
                yRowStride = pY.rowStride,
                yPixelStride = pY.pixelStride,
                uRowStride = pU.rowStride,
                uPixelStride = pU.pixelStride,
                vRowStride = pV.rowStride,
                vPixelStride = pV.pixelStride,
                cropLeft = rect.left,
                cropTop = rect.top,
                cropWidth = w,
                cropHeight = h,
            )
            // 1. MANDATORY solid-black privacy mask BEFORE ROI crop or scaling!
            PreBufferPrivacyMasker.maskArgbPixelsInPlace(argb, w, h, privacyMasks)

            // 2. Optional privacy-safe ROI crop
            val (finalPixels, finalW, finalH) = if (roiRect != null && roiRect.size >= 4) {
                val cropped = MaskedRoiCropper.cropMaskedArgb(argb, w, h, roiRect)
                Triple(cropped.argbPixels, cropped.width, cropped.height)
            } else {
                Triple(argb, w, h)
            }

            // 3. Optional downscale to maxWidth and compress to JPEG
            val rawBmp = Bitmap.createBitmap(finalPixels, finalW, finalH, Bitmap.Config.ARGB_8888)
            val outBmp = if (maxWidth > 0 && finalW > maxWidth) {
                val scaledH = ((finalH.toLong() * maxWidth.toLong()) / finalW.toLong()).toInt().coerceAtLeast(2)
                Bitmap.createScaledBitmap(rawBmp, maxWidth, scaledH, true).also {
                    if (it !== rawBmp) rawBmp.recycle()
                }
            } else {
                rawBmp
            }
            try {
                val qualityPct = mapFfmpegQualityToAndroidPct(jpegQuality)
                val out = ByteArrayOutputStream(32_768)
                outBmp.compress(Bitmap.CompressFormat.JPEG, qualityPct, out)
                out.toByteArray().takeIf { it.size > 4 && it[0] == 0xFF.toByte() && it[1] == 0xD8.toByte() }
            } finally {
                outBmp.recycle()
            }
        }
    }

    override fun decodeLumaGrid16x16(
        bundle: AnnexBKeyframeBundle,
        privacyMasks: List<PrivacyMask>,
    ): ByteArray? = synchronized(decodeLock) {
        decodeSingleKeyframe(bundle) { image ->
            val rect = image.cropRect
            val w = rect.width()
            val h = rect.height()
            if (w <= 0 || h <= 0 || image.planes.isEmpty()) return@decodeSingleKeyframe null
            val pY = image.planes[0]
            val yBytes = bufferToByteArray(pY.buffer)
            Yuv420FrameConverter.yPlaneToLumaGrid16x16(
                yData = yBytes,
                yRowStride = pY.rowStride,
                yPixelStride = pY.pixelStride,
                cropLeft = rect.left,
                cropTop = rect.top,
                cropWidth = w,
                cropHeight = h,
                privacyMasks = privacyMasks,
            )
        }
    }

    private fun <T> decodeSingleKeyframe(
        bundle: AnnexBKeyframeBundle,
        consumer: (Image) -> T?,
    ): T? {
        val mime = when (bundle.codecId) {
            MissMediaPacket.CODEC_H265 -> MediaFormat.MIMETYPE_VIDEO_HEVC
            MissMediaPacket.CODEC_H264 -> MediaFormat.MIMETYPE_VIDEO_AVC
            else -> return null
        }
        if (bundle.annexBBytes.isEmpty()) return null

        val candidateNames = resolveDecoderNames(mime)
        for (codecName in candidateNames) {
            val result = runCatching {
                decodeWithSpecificCodec(codecName, mime, bundle, consumer)
            }.getOrNull()
            if (result != null) return result
        }
        return null
    }

    private fun <T> decodeWithSpecificCodec(
        codecName: String?,
        mime: String,
        bundle: AnnexBKeyframeBundle,
        consumer: (Image) -> T?,
    ): T? {
        val codec = if (codecName != null) {
            MediaCodec.createByCodecName(codecName)
        } else {
            MediaCodec.createDecoderByType(mime)
        }
        try {
            val format = MediaFormat.createVideoFormat(mime, 1920, 1080).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
                )
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(bundle.annexBBytes.size * 2, 512 * 1024))
                extractCsd0Bytes(bundle)?.let { csd ->
                    setByteBuffer("csd-0", ByteBuffer.wrap(csd))
                }
            }
            codec.configure(format, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var inputFed = false
            var eosSent = false
            val deadlineMs = System.currentTimeMillis() + 1_800L

            while (System.currentTimeMillis() < deadlineMs) {
                if (!inputFed) {
                    val inIdx = codec.dequeueInputBuffer(25_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null && inBuf.capacity() >= bundle.annexBBytes.size) {
                            inBuf.clear()
                            inBuf.put(bundle.annexBBytes)
                            codec.queueInputBuffer(
                                inIdx,
                                0,
                                bundle.annexBBytes.size,
                                0L,
                                MediaCodec.BUFFER_FLAG_KEY_FRAME,
                            )
                            inputFed = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            return null
                        }
                    }
                } else if (!eosSent) {
                    val inIdx = codec.dequeueInputBuffer(25_000L)
                    if (inIdx >= 0) {
                        codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eosSent = true
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 40_000L)
                when {
                    outIdx >= 0 -> {
                        try {
                            if (info.size > 0) {
                                val image = codec.getOutputImage(outIdx)
                                if (image != null) {
                                    image.use { img ->
                                        return consumer(img)
                                    }
                                }
                            }
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                return null
                            }
                        } finally {
                            codec.releaseOutputBuffer(outIdx, false)
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                }
            }
            return null
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
    }

    private fun resolveDecoderNames(mime: String): List<String?> {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        val matching = list.filter { info ->
            !info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
        }
        val hwFirst = matching.firstOrNull { !isSoftwareDecoderName(it.name) }?.name
        val swFallback = matching.firstOrNull { isSoftwareDecoderName(it.name) }?.name
        return buildList {
            if (hwFirst != null) add(hwFirst) else add(null)
            if (swFallback != null && swFallback != hwFirst) add(swFallback)
        }
    }

    private fun isSoftwareDecoderName(name: String): Boolean {
        val lower = name.lowercase()
        return lower.startsWith("c2.android.") ||
            lower.startsWith("omx.google.") ||
            ".sw." in lower
    }

    private fun extractCsd0Bytes(bundle: AnnexBKeyframeBundle): ByteArray? {
        val nalus = AnnexBKeyframeExtractor.splitAnnexBNalus(bundle.annexBBytes)
        if (nalus.isEmpty()) return null
        val out = ByteArrayOutputStream(256)
        val startCode = byteArrayOf(0, 0, 0, 1)
        for (n in nalus) {
            if (n.isEmpty()) continue
            val isParamSet = when (bundle.codecId) {
                MissMediaPacket.CODEC_H265 -> {
                    val t = (n[0].toInt() ushr 1) and 0x3F
                    t == 32 || t == 33 || t == 34
                }
                MissMediaPacket.CODEC_H264 -> {
                    val t = n[0].toInt() and 0x1F
                    t == 7 || t == 8
                }
                else -> false
            }
            if (isParamSet) {
                out.write(startCode)
                out.write(n)
            }
        }
        return out.toByteArray().takeIf { it.isNotEmpty() }
    }

    private fun bufferToByteArray(buffer: ByteBuffer): ByteArray {
        val dup = buffer.duplicate()
        dup.rewind()
        val arr = ByteArray(dup.remaining())
        dup.get(arr)
        return arr
    }

    private fun mapFfmpegQualityToAndroidPct(q: Int): Int = when {
        q <= 2 -> 92
        q <= 4 -> 86
        q <= 6 -> 82
        q <= 8 -> 76
        else -> 70
    }
}
