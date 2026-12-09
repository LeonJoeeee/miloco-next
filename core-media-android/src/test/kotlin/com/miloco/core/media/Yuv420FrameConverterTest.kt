package com.miloco.core.media

import com.miloco.core.domain.PrivacyMask
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Yuv420FrameConverterTest {
    @Test
    fun yuv420ToArgbAndLumaGridEnforcePreBufferPrivacyMasks() {
        val w = 32
        val h = 32
        val yData = ByteArray(w * h) { 210.toByte() } // bright scene
        val uData = ByteArray((w / 2) * (h / 2)) { 128.toByte() }
        val vData = ByteArray((w / 2) * (h / 2)) { 128.toByte() }

        val argb = Yuv420FrameConverter.yuv420ToArgb(
            yData = yData,
            uData = uData,
            vData = vData,
            yRowStride = w,
            yPixelStride = 1,
            uRowStride = w / 2,
            uPixelStride = 1,
            vRowStride = w / 2,
            vPixelStride = 1,
            cropLeft = 0,
            cropTop = 0,
            cropWidth = w,
            cropHeight = h,
        )
        assertEquals(w * h, argb.size)
        val sampleR = (argb[0] ushr 16) and 0xFF
        assertTrue(sampleR >= 210, "Bright Y=210 neutral UV must decode to bright grayscale pixel, got R=$sampleR")

        // Mask top-left quadrant [0, 0, 0.5, 0.5]
        val masks = listOf(PrivacyMask(label = "screen", rect = listOf(0f, 0f, 0.5f, 0.5f)))
        PreBufferPrivacyMasker.maskArgbPixelsInPlace(argb, w, h, masks)
        assertEquals(0xFF000000.toInt(), argb[0], "Top-left masked pixel must be solid black")
        assertTrue(((argb[(h - 1) * w + (w - 1)] ushr 16) and 0xFF) >= 210, "Bottom-right unmasked pixel must stay bright")

        // Luma 16x16 grid must zero out masked cells BEFORE averaging
        val grid = Yuv420FrameConverter.yPlaneToLumaGrid16x16(
            yData = yData,
            yRowStride = w,
            yPixelStride = 1,
            cropLeft = 0,
            cropTop = 0,
            cropWidth = w,
            cropHeight = h,
            privacyMasks = masks,
        )
        assertEquals(256, grid.size)
        assertEquals(0, grid[0].toInt() and 0xFF, "Masked top-left cell (0,0) must have luma=0")
        assertEquals(0, grid[7 * 16 + 7].toInt() and 0xFF, "Masked cell (7,7) must have luma=0")
        assertEquals(210, grid[15 * 16 + 15].toInt() and 0xFF, "Unmasked bottom-right cell (15,15) must preserve luma=210")
    }
}
