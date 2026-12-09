package com.miloco.core.domain

import kotlin.test.Test
import kotlin.test.assertContains

class HouseholdWeatherSnapshotTest {
    @Test
    fun compactPromptLabelsUsAqiAcrossAllSixTiers() {
        val labels = mapOf(
            0 to "优", 42 to "优", 50 to "优",
            51 to "良", 83 to "良", 100 to "良",
            101 to "对敏感人群不健康", 125 to "对敏感人群不健康", 150 to "对敏感人群不健康",
            151 to "不健康·中度污染", 153 to "不健康·中度污染", 200 to "不健康·中度污染",
            201 to "非常不健康·重度污染", 220 to "非常不健康·重度污染", 300 to "非常不健康·重度污染",
            301 to "危险·严重污染", 350 to "危险·严重污染",
        )
        for ((aqi, label) in labels) {
            val weather = HouseholdWeatherSnapshot("住宅", 0.0, 0.0, fetchedAtMs = 0, currentTempC = 20.0, currentUsAqi = aqi)
            assertContains(weather.formatCompactForPrompt("现在"), "US AQI $aqi（$label）")
        }
    }
}
