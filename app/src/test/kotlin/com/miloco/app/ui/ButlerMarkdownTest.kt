package com.miloco.app.ui

import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ButlerMarkdownTest {
    @Test
    fun renderButlerMarkdownConvertsBulletsBoldHeadingsAndCodeWithoutRawMarkers() {
        val raw = """
            ### 当前开启设备
            *   **主卧射灯**：已开启 (`switch_1`)
              - 次级说明
            普通文本包含 2 * 3 与未闭合 **星号
        """.trimIndent()

        val rendered = renderButlerMarkdown(raw)
        val plain = rendered.text

        assertFalse("**主卧射灯**" in plain)
        assertFalse("*   " in plain)
        assertFalse("### " in plain)
        assertTrue("当前开启设备" in plain)
        assertTrue("• 主卧射灯：已开启 (switch_1)" in plain)
        assertTrue("  ◦ 次级说明" in plain)
        assertTrue("2 * 3 与未闭合 **星号" in plain)

        val boldSpans = rendered.spanStyles.filter { it.item.fontWeight == FontWeight.SemiBold }
        assertTrue(boldSpans.any { plain.substring(it.start, it.end) == "当前开启设备" })
        assertTrue(boldSpans.any { plain.substring(it.start, it.end) == "主卧射灯" })

        val codeSpans = rendered.spanStyles.filter { it.item.fontFamily == FontFamily.Monospace }
        assertEquals(1, codeSpans.size)
        assertEquals("switch_1", plain.substring(codeSpans[0].start, codeSpans[0].end))
    }
}
