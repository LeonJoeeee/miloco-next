package com.miloco.core.harness

import com.miloco.core.domain.Modality
import com.miloco.core.domain.PerceptEvent
import com.miloco.core.domain.ReminderScheduleKind
import com.miloco.core.domain.ScheduledReminder
import com.miloco.core.domain.SemanticWatchRule
import com.miloco.core.domain.TokenUsage
import com.miloco.core.storage.MilocoStore
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Clean-room USD token cost estimator accounting for Prefix KV-Cache discount.
 */
object TokenCostEstimator {
    private data class ModelPricingPer1M(
        val inputUsd: Double,
        val cachedInputUsd: Double,
        val outputUsd: Double,
    )

    private val pricingTable: List<Pair<String, ModelPricingPer1M>> = listOf(
        "mimo-v2.6-pro" to ModelPricingPer1M(inputUsd = 0.28, cachedInputUsd = 0.04, outputUsd = 1.10),
        "mimo-v2.6-flash" to ModelPricingPer1M(inputUsd = 0.08, cachedInputUsd = 0.015, outputUsd = 0.30),
        "deepseek" to ModelPricingPer1M(inputUsd = 0.27, cachedInputUsd = 0.07, outputUsd = 1.10),
        "gpt-6" to ModelPricingPer1M(inputUsd = 1.25, cachedInputUsd = 0.125, outputUsd = 5.00),
        "glm-5.4" to ModelPricingPer1M(inputUsd = 0.40, cachedInputUsd = 0.08, outputUsd = 1.60),
        "glm-5.3" to ModelPricingPer1M(inputUsd = 0.14, cachedInputUsd = 0.03, outputUsd = 0.56),
    )

    private val defaultCloudPricing = ModelPricingPer1M(inputUsd = 0.30, cachedInputUsd = 0.05, outputUsd = 1.20)

    fun estimateCostUsd(modelId: String, usage: TokenUsage): Double {
        val lower = modelId.trim().lowercase()
        if (lower.isEmpty() ||
            lower == "none" ||
            lower.startsWith("local:") ||
            lower.startsWith("isolated-local") ||
            lower.startsWith("scripted")
        ) {
            return 0.0
        }
        val pricing = pricingTable.firstOrNull { (prefix, _) -> prefix in lower }?.second ?: defaultCloudPricing
        val cached = usage.cachedPromptTokens.coerceIn(0, usage.promptTokens.coerceAtLeast(0))
        val uncachedPrompt = (usage.promptTokens - cached).coerceAtLeast(0)
        val completion = usage.completionTokens.coerceAtLeast(0)
        return (uncachedPrompt * pricing.inputUsd +
            cached * pricing.cachedInputUsd +
            completion * pricing.outputUsd) / 1_000_000.0
    }

    fun localDayKey(nowMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): String =
        LocalDate.ofInstant(Instant.ofEpochMilli(nowMs), zoneId).format(DateTimeFormatter.ISO_LOCAL_DATE)
}

/**
 * Deterministic scheduler for `ScheduledReminder` (`DAILY_TIME` with ISO weekdays, `INTERVAL_MINUTES`, `ONE_SHOT`).
 */
object ReminderScheduleCalculator {
    fun computeNextTriggerMs(
        rule: ScheduledReminder,
        afterMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Long {
        return when (rule.scheduleKind) {
            ReminderScheduleKind.ONE_SHOT -> rule.nextTriggerAtMs
            ReminderScheduleKind.INTERVAL_MINUTES -> {
                val mins = rule.intervalMinutes.coerceIn(1, 10_080)
                afterMs + mins * 60_000L
            }
            ReminderScheduleKind.DAILY_TIME -> {
                val h = rule.hour.coerceIn(0, 23)
                val m = rule.minute.coerceIn(0, 59)
                val allowedDays = rule.weekdays.filter { it in 1..7 }.toSet()
                val base = ZonedDateTime.ofInstant(Instant.ofEpochMilli(afterMs), zoneId)
                var candidate = base.withHour(h).withMinute(m).withSecond(0).withNano(0)
                if (!candidate.toInstant().toEpochMilli().let { it > afterMs }) {
                    candidate = candidate.plusDays(1)
                }
                if (allowedDays.isNotEmpty()) {
                    var guard = 0
                    while (candidate.dayOfWeek.value !in allowedDays && guard < 14) {
                        candidate = candidate.plusDays(1)
                        guard += 1
                    }
                }
                candidate.toInstant().toEpochMilli()
            }
        }
    }

    fun formatScheduleLabelZh(rule: ScheduledReminder, zoneId: ZoneId = ZoneId.systemDefault()): String {
        return when (rule.scheduleKind) {
            ReminderScheduleKind.DAILY_TIME -> {
                val hhmm = "%02d:%02d".format(rule.hour.coerceIn(0, 23), rule.minute.coerceIn(0, 59))
                val days = rule.weekdays.filter { it in 1..7 }.distinct().sorted()
                val prefix = when {
                    days.isEmpty() || days.size == 7 -> "每天"
                    days == listOf(1, 2, 3, 4, 5) -> "工作日"
                    days == listOf(6, 7) -> "周末"
                    else -> days.joinToString("、") { dayNameZh(it) }
                }
                "$prefix $hhmm"
            }
            ReminderScheduleKind.INTERVAL_MINUTES -> "每隔 ${rule.intervalMinutes} 分钟"
            ReminderScheduleKind.ONE_SHOT -> {
                val zdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(rule.nextTriggerAtMs), zoneId)
                "单次 ${zdt.format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))}"
            }
        }
    }

    private fun dayNameZh(isoDay: Int): String = when (isoDay) {
        1 -> "周一"
        2 -> "周二"
        3 -> "周三"
        4 -> "周四"
        5 -> "周五"
        6 -> "周六"
        7 -> "周日"
        else -> ""
    }
}

private data class SemanticObservationSample(
    val timestampMs: Long,
    val matched: Boolean,
)

private class SemanticWatchWindowState {
    val samples = ArrayDeque<SemanticObservationSample>()
    var cooldownUntilMs: Long = 0L
}

data class SemanticWatchTriggerHit(
    val updatedRule: SemanticWatchRule,
    val reasonNote: String,
)

/**
 * Sliding-window ratio confirmation & exit-debounce evaluator for flexible natural-language
 * `SemanticWatchRule`s (designed for visual/semantic conditions that Mi Home Hub hard rules cannot express):
 * - Defeats single-frame flicker via `(durationSecs, durationRatio)` sliding-window confirmation;
 * - Prevents repeat notification spam via `exitDebounceSecs`;
 * - Supports one-shot `temporaryAutoExpire` and hard `expiresAtMs` TTL cleanup;
 * - Persists human-readable `lastDecisionNote` for full UI explainability.
 */
class SemanticWatchEvaluator(
    private val store: MilocoStore,
) {
    private val mutex = Mutex()
    private val windows = ConcurrentHashMap<String, SemanticWatchWindowState>()

    suspend fun hasMatchingEnabledRule(event: PerceptEvent): Boolean {
        if (event.modality == Modality.SYSTEM) return false
        val enabled = store.listSemanticWatches(onlyEnabled = true)
        return enabled.any { rule ->
            val roomOk = rule.roomId.isNullOrBlank() || event.roomId == rule.roomId
            val camOk = rule.cameraId.isNullOrBlank() || (event.mediaRef?.cameraId ?: event.source) == rule.cameraId
            roomOk && camOk
        }
    }

    suspend fun evaluateEvent(
        event: PerceptEvent,
        nowMs: Long = event.eventTimeMs,
        extraCaption: String? = null,
    ): List<SemanticWatchTriggerHit> = mutex.withLock {
        if (event.modality == Modality.SYSTEM) return@withLock emptyList()

        val enabledRules = store.listSemanticWatches(onlyEnabled = true)
        if (enabledRules.isEmpty()) return@withLock emptyList()

        val hits = ArrayList<SemanticWatchTriggerHit>()
        val searchableText = buildString {
            append(event.summary)
            event.mediaRef?.captionHint?.takeIf { it.isNotBlank() }?.let {
                append(' ')
                append(it)
            }
            extraCaption?.takeIf { it.isNotBlank() }?.let {
                append(' ')
                append(it)
            }
        }.lowercase()

        for (rule in enabledRules) {
            val expiresAt = rule.expiresAtMs
            if (expiresAt != null && expiresAt <= nowMs) {
                val expired = rule.copy(
                    enabled = false,
                    lastDecisionNote = "限时语义看护已到期自动停用",
                    updatedAtMs = nowMs,
                )
                store.saveSemanticWatch(expired)
                windows.remove(rule.watchId)
                continue
            }

            if (!rule.roomId.isNullOrBlank() && event.roomId != rule.roomId) continue
            if (!rule.cameraId.isNullOrBlank()) {
                val evCam = event.mediaRef?.cameraId ?: event.source
                if (evCam != rule.cameraId) continue
            }

            val keywords = extractEffectiveKeywords(rule)
            if (keywords.isEmpty()) continue
            val matched = keywords.any { kw -> matchesPositiveKeyword(searchableText, kw) }

            val state = windows.getOrPut(rule.watchId) { SemanticWatchWindowState() }
            val windowMs = rule.durationSecs.coerceAtLeast(0) * 1_000L
            state.samples.addLast(SemanticObservationSample(nowMs, matched))
            while (state.samples.isNotEmpty() && windowMs > 0L && (nowMs - state.samples.first().timestampMs) > windowMs) {
                state.samples.removeFirst()
            }
            while (state.samples.size > 512) {
                state.samples.removeFirst()
            }

            if (nowMs < state.cooldownUntilMs) {
                val remSecs = ((state.cooldownUntilMs - nowMs + 999L) / 1_000L).coerceAtLeast(1L)
                if (matched) {
                    val note = "命中但处于退出防抖冷却中（剩 ${remSecs}s）"
                    if (rule.lastDecisionNote != note) {
                        store.saveSemanticWatch(rule.copy(lastDecisionNote = note, updatedAtMs = nowMs))
                    }
                }
                continue
            }

            if (!matched) continue

            val totalSamples = state.samples.size.coerceAtLeast(1)
            val matchedSamples = state.samples.filter { it.matched }
            val ratio = matchedSamples.size.toFloat() / totalSamples.toFloat()
            val reqRatio = rule.durationRatio.coerceIn(0.1f, 1.0f)

            val confirmed = if (windowMs <= 0L) {
                true
            } else {
                val firstMatchedTs = matchedSamples.first().timestampMs
                val matchedSpanMs = (nowMs - firstMatchedTs).coerceAtLeast(0L)
                val requiredSpanMs = (windowMs * reqRatio).toLong()
                matchedSamples.size >= 2 && matchedSpanMs >= requiredSpanMs && ratio >= reqRatio
            }

            if (confirmed) {
                val ratioPct = (ratio * 100f).toInt()
                val reqPct = (reqRatio * 100f).toInt()
                val reasonNote = if (rule.temporaryAutoExpire) {
                    "滑窗命中率 ${ratioPct}% (>=${reqPct}%, ${matchedSamples.size}/${totalSamples}) → 一次性触发并自动停用"
                } else {
                    "滑窗命中率 ${ratioPct}% (>=${reqPct}%, ${matchedSamples.size}/${totalSamples}) → 已确认触发"
                }
                val updated = rule.copy(
                    enabled = !rule.temporaryAutoExpire,
                    triggeredCount = rule.triggeredCount + 1,
                    lastTriggeredAtMs = nowMs,
                    lastDecisionNote = reasonNote,
                    updatedAtMs = nowMs,
                )
                store.saveSemanticWatch(updated)
                state.samples.clear()
                state.cooldownUntilMs = nowMs + rule.exitDebounceSecs.coerceAtLeast(0) * 1_000L
                hits.add(SemanticWatchTriggerHit(updatedRule = updated, reasonNote = reasonNote))
            } else {
                val firstMatchedTs = matchedSamples.first().timestampMs
                val spanSecs = ((nowMs - firstMatchedTs) / 1_000L).coerceAtLeast(0L)
                val reqSpanSecs = ((windowMs * reqRatio).toLong() / 1_000L).coerceAtLeast(1L)
                val ratioPct = (ratio * 100f).toInt()
                val note = "持续观察中：命中 ${matchedSamples.size}/${totalSamples} (${ratioPct}%)，已持续 ${spanSecs}s/${reqSpanSecs}s"
                store.saveSemanticWatch(rule.copy(lastDecisionNote = note, updatedAtMs = nowMs))
            }
        }
        hits
    }

    fun clearStateFor(watchId: String) {
        windows.remove(watchId)
    }

    companion object {
        private val NEGATION_MARKERS = listOf(
            "无", "没有", "未见", "未发现", "未观察到", "看不到", "不见", "并非", "不是", "无人",
            "no ", "not ", "none", "without",
        )

        internal fun matchesPositiveKeyword(text: String, keyword: String): Boolean {
            if (keyword.isEmpty()) return false
            var startIdx = 0
            while (startIdx < text.length) {
                val idx = text.indexOf(keyword, startIdx)
                if (idx < 0) return false
                val prefixStart = (idx - 6).coerceAtLeast(0)
                val rawPrefix = text.substring(prefixStart, idx)
                val clausePrefix = rawPrefix
                    .substringAfterLast('，')
                    .substringAfterLast('。')
                    .substringAfterLast('！')
                    .substringAfterLast('？')
                    .substringAfterLast('；')
                    .substringAfterLast(',')
                    .substringAfterLast('.')
                    .substringAfterLast(';')
                    .substringAfterLast("但是")
                    .substringAfterLast("但")
                    .substringAfterLast("不过")
                    .substringAfterLast("却")
                    .substringAfterLast("而")
                val negated = NEGATION_MARKERS.any { neg -> neg in clausePrefix }
                if (!negated) return true
                startIdx = idx + keyword.length
            }
            return false
        }

        fun extractEffectiveKeywords(rule: SemanticWatchRule): List<String> {
            val explicit = rule.keywords.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            if (explicit.isNotEmpty()) return explicit
            val clean = rule.conditionText.trim().lowercase()
            if (clean.isEmpty()) return emptyList()
            val parts = clean.split(' ', '，', ',', '、', '。', ';', '；', '/', '|')
                .map { it.trim() }
                .filter { it.length >= 2 }
                .distinct()
            return if (parts.isNotEmpty()) parts else listOf(clean)
        }
    }
}
