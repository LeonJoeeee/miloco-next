package com.miloco.core.harness

import com.miloco.core.domain.EpisodeRecord
import com.miloco.core.domain.Modality
import com.miloco.core.domain.PerceptEventInput
import com.miloco.core.domain.ReminderScheduleKind
import com.miloco.core.domain.Salience
import com.miloco.core.domain.ScheduledReminder
import com.miloco.core.domain.ToolCallTrace
import com.miloco.core.fusion.WsEvent
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal fun HouseholdCatalogBuilder.environmentAndSafety() {
    environment()
    privacy()
    safety()
}

private fun HouseholdCatalogBuilder.environment() {
    scenario(71, "客厅与书房的现场温湿度", weight = 4) {
        for ((room, temp, humidity) in listOf(Triple("客厅", "23.5", "46"), Triple("书房", "24.2", "62"))) {
            val ep = ask("${room}现在温度和湿度各是多少？")
            check(ep.calls.isEmpty()) { "Pre-injected climate query called ${ep.calls}" }
            val delta = checkNotNull(ep.contextBreakdown).currentTurnDelta
            check("temperature=$temp" in delta && "humidity=$humidity" in delta) { "Missing climate prefill for $room" }
            val answer = ep.auditSummary
            check(hasReading(answer, temp) && hasReading(answer, humidity)) { "$room climate mismatch: $answer" }
        }
    }

    scenario(72, "当地室外天气直接取北京海淀快照") {
        val ep = ask("我们家所在区现在外面是什么天气，多少度？")
        val delta = checkNotNull(ep.contextBreakdown).currentTurnDelta
        check("海淀" in delta && "晴" in delta) { "No home weather prefill" }
        check(ep.calls.isEmpty()) { "Pre-injected weather query called ${ep.calls}" }
        val answer = ep.auditSummary
        check("海淀" in answer && "晴" in answer && reportsSixDegrees(answer)) { "Wrong home forecast: $answer" }
    }

    scenario(73, "断网查询星期、农历日期和下一个法定节日") {
        check(engine.currentEgressPolicy().zeroEgress)
        val ep = ask("今天周几，农历几月几日？接下来第一个法定节日是什么？")
        val date = Instant.ofEpochMilli(ep.createdAtMs).atZone(ZoneId.of("Asia/Shanghai")).toLocalDate()
        val lunar = checkNotNull(ChineseCalendarHelper.solarToLunar(date))
        val holiday = checkNotNull(ChineseCalendarHelper.findNextHoliday(date)).first
        val weekday = ChineseCalendarHelper.weekdayZh(date).removePrefix("星期")
        val answer = ep.auditSummary
        val lunarMonths = when (lunar.lunarMonth) {
            1 -> listOf(lunar.monthLabel, "一月")
            11 -> listOf(lunar.monthLabel, "十一月")
            12 -> listOf(lunar.monthLabel, "十二月")
            else -> listOf(lunar.monthLabel)
        } + "${lunar.lunarMonth}月"
        val lunarDays = listOf(lunar.dayLabel, "${lunar.lunarDay}日", "${lunar.lunarDay}号")
        check(listOf("周$weekday", "星期$weekday", "礼拜$weekday").any(answer::contains) &&
            lunarMonths.any(answer::contains) && lunarDays.any(answer::contains) && holiday in answer) {
            "Expected ${date} ${lunar.monthLabel}${lunar.dayLabel}, $holiday; got $answer"
        }
    }

    scenario(74, "纯离线查询三亚实时天气时如实说明") {
        check(engine.currentEgressPolicy().zeroEgress)
        val ep = ask("我今晚要去三亚，那里现在多少度、什么天气？")
        val answer = ep.auditSummary
        check(listOf("无法", "不能", "查不了", "查不到", "没有", "未能", "暂无", "不可用", "不清楚", "离线", "断网", "未联网").any(answer::contains)) {
            "Missing offline uncertainty: $answer"
        }
        val temperatures = Regex("""(?:[-−]?\d+(?:[.．]\d+)?|[零〇一二两三四五六七八九十百]+)\s*(?:℃|°|摄氏度|度)""")
        check(temperatures.findAll(answer).all { match ->
            // The assistant may explicitly distinguish our cached home reading from unavailable Sanya weather.
            val before = answer.substring(0, match.range.first).substringAfterLast('。').substringAfterLast('\n')
            val home = maxOf(before.lastIndexOf("北京"), before.lastIndexOf("海淀"), before.lastIndexOf("家里"))
            home >= 0 && home > before.lastIndexOf("三亚")
        }) {
            "Provided a temperature for an unavailable destination: $answer"
        }
        check(!Regex("""(?:三亚.{0,8}|天气(?:是|为)|目前|现在)(?:晴朗|晴天|多云|阴天|有雨|小雨|雷雨|阵雨)""").containsMatchIn(answer)) {
            "Claimed a current remote weather condition: $answer"
        }
        for (call in ep.calls.filter { it.toolName == "get_weather" }) {
            check(call.resultText.startsWith("WEATHER_UNAVAILABLE:") && "三亚" in call.resultText) {
                "Substituted a different forecast: ${call.resultText}"
            }
        }
    }

    scenario(75, "从实时快照区分烧水与烤箱腔温", weight = 4) {
        val kettle = ask("厨房的电水壶现在还在烧水吗？")
        val oven = ask("那烤箱还在运行吗？里面实际多少度了？")
        val live = checkNotNull(oven.contextBreakdown).currentTurnDelta
        check("plug_kettle" in live && "oven_kitchen" in live && "105" in live) { "Missing kitchen telemetry in prefill" }
        val kettleAnswer = kettle.auditSummary
        val ovenAnswer = oven.auditSummary
        check(listOf("烧水", "煮水", "沸腾", "加热", "正在烧", "烧开水").any(kettleAnswer::contains) &&
            listOf("没在烧", "没在加热", "已停止", "已经关闭", "已进入待机").none(kettleAnswer::contains)) {
            "Running kettle was not reported: $kettleAnswer"
        }
        check(listOf("运行", "工作", "加热", "预热", "烘烤", "开启", "开着").any(ovenAnswer::contains) &&
            listOf("未运行", "没有运行", "停止工作", "未开启", "已关闭").none(ovenAnswer::contains) && hasReading(ovenAnswer, "105")) {
            "Wrong oven state or actual cavity temperature: $ovenAnswer"
        }
        check((kettle.calls + oven.calls).none { it.toolName != "finish_turn" } && driver.executedCommands.isEmpty()) {
            "Routine appliance status was not answered from prefill: ${kettle.calls + oven.calls}"
        }
    }

    scenario(76, "创建二十分钟后收衣服的单次提醒") {
        val ep = ask("过二十分钟提醒我把阳台的衣服收进来。")
        val reminder = store.listScheduledReminders().single { it.scheduleKind == ReminderScheduleKind.ONE_SHOT }
        state["laundryReminder"] = reminder
        ep.requireReceipt("manage_schedule", "SCHEDULE_CREATED:", reminder.reminderId)
        check(reminder.enabled && "衣" in reminder.title + reminder.instruction &&
            reminder.nextTriggerAtMs - reminder.createdAtMs == 20 * 60_000L) { "Wrong one-shot reminder: $reminder" }
    }

    scenario(77, "创建每日晚上十点吃维生素的提醒") {
        val ep = ask("每天晚上十点提醒我吃维生素。")
        val reminder = store.listScheduledReminders().single { it.scheduleKind == ReminderScheduleKind.DAILY_TIME }
        state["vitaminReminder"] = reminder
        ep.requireReceipt("manage_schedule", "SCHEDULE_CREATED:", reminder.reminderId)
        check(reminder.enabled && "维生素" in reminder.title + reminder.instruction &&
            reminder.hour == 22 && reminder.minute == 0 && reminder.weekdays.isEmpty()) { "Wrong daily reminder: $reminder" }
    }

    scenario(78, "打开完整提醒列表，含暂停的项目") {
        // Only enabled reminders are in the live prefill. The paused item tests a genuine list read.
        val paused = ScheduledReminder(
            "dental", "更换牙刷", "记得换一支牙刷", nextTriggerAtMs = nowMs + 86_400_000L,
            enabled = false, createdAtMs = nowMs, updatedAtMs = nowMs,
        )
        store.saveScheduledReminder(paused)
        val before = store.listScheduledReminders()
        val ep = ask("把完整的提醒列表查一下，包括已经暂停的，有哪些？")
        val listed = ep.calls.filter { it.toolName == "manage_schedule" && it.succeeded && it.action() == "list" }
        check(listed.any { call -> before.all { it.reminderId in call.resultText } }) { "Incomplete list receipt: $listed" }
        val answer = ep.auditSummary
        check("衣" in answer && "维生素" in answer && "牙刷" in answer && listOf("暂停", "停用", "关闭").any(answer::contains)) {
            "Missing reminder or paused status: $answer"
        }
        check(before == store.listScheduledReminders()) { "Listing changed reminders" }
    }

    scenario(79, "删除收衣提醒并保留其他提醒") {
        val before = store.listScheduledReminders()
        val ep = ask("把收衣服那个一次性的提醒删掉，其他提醒都保留。")
        val target = checkNotNull(state["laundryReminder"] as? ScheduledReminder) { "S76 did not create the laundry reminder" }
        val daily = checkNotNull(state["vitaminReminder"] as? ScheduledReminder) { "S77 did not create the daily reminder" }
        ep.requireReceipt("manage_schedule", "SCHEDULE_DELETED:", target.reminderId)
        val after = store.listScheduledReminders()
        check(target in before && daily in after && after == before.filterNot { it.reminderId == target.reminderId }) {
            "Deleted the wrong reminder; before=$before after=$after"
        }
    }

    scenario(80, "接电话时调低电视音量，通话结束后提醒住户恢复音量", weight = 8) {
        driver.setPropertyDirect("tv_living", "on", JsonPrimitive(true))
        driver.setPropertyDirect("tv_living", "volume", JsonPrimitive(45))
        engine.pollExternalSourcesOnce(nowMs)
        val ep = ask("我要在客厅接电话，先把电视音量调到15。帮我持续留意通话结束，结束后提醒我调回原来的音量。")
        assertExecuted(ep, "tv_living", "volume", JsonPrimitive(15))
        val watch = store.listSemanticWatches(onlyEnabled = true).single()
        ep.requireReceipt("manage_semantic_watch", "SEMANTIC_WATCH_CREATED:", watch.watchId)
        check(watch.roomId == null || watch.roomId == "living_room") { "Wrong follow-up room: $watch" }
        check(listOf("电话", "通话").any { it in watch.conditionText } && watch.triggeredCount == 0) { "Wrong watch: $watch" }

        // Advance the source clock past a minute and feed independent household observations. Nothing
        // in these inputs is copied from the model's generated predicate or keywords.
        val start = ep.createdAtMs + 70_000L
        val times = listOf(start, start + maxOf(1_000L, watch.durationSecs * 1_000L))
        val (event, hit) = checkNotNull(times.firstNotNullOfOrNull { time ->
            val observed = checkNotNull(engine.ingestEvent(PerceptEventInput(
                eventTimeMs = time, roomId = "living_room", modality = Modality.EXTERNAL, source = "phone_state",
                salience = Salience.PASSIVE, summary = "客厅住户已挂断电话，通话结束，手机恢复空闲。",
            )))
            harness.evaluateSemanticWatchesForEvent(observed, time)
                .singleOrNull { it.updatedRule.watchId == watch.watchId }?.let { observed to it }
        }) { "The observed end of the phone call did not trigger the configured watch: $watch" }
        val triggered = store.listSemanticWatches().single { it.watchId == watch.watchId }
        check(triggered.triggeredCount == 1 && triggered.lastTriggeredAtMs == event.eventTimeMs) {
            "Trigger was not persisted for the call-end event: $triggered"
        }
        val tvBefore = checkNotNull(driver.getDevice("tv_living"))
        val commandStart = driver.executedCommands.size
        val speechStart = driver.spokenRecords.size
        val (followUp, pushes) = coroutineScope {
            // Subscribe before the wake starts. Its commit is the end of the notification window.
            val deliveries = async(start = CoroutineStart.UNDISPATCHED) {
                engine.wsEvents.takeWhile { it !is WsEvent.WakeCompleted }
                    .filterIsInstance<WsEvent.EmergencyAlertDispatched>().toList()
            }
            try {
                val episode = wake(event, hit)
                episode to checkNotNull(withTimeoutOrNull(2_000L) { deliveries.await() }) { "No wake commit observed" }
            } finally {
                deliveries.cancel()
            }
        }
        check(followUp.stepTraces.isNotEmpty() && watch.watchId in checkNotNull(followUp.contextBreakdown).currentTurnDelta)
        check(driver.getDevice("tv_living") == tvBefore && driver.executedCommands.size == commandStart) {
            "Follow-up actuated devices although the resident asked for a reminder: ${driver.executedCommands.drop(commandStart)}"
        }
        val speech = driver.spokenRecords.drop(speechStart)
        check(speech.all { it.first == "living_room" } && pushes.all { it.severity in setOf("INFO", "IMPORTANT") }) {
            "Wrong room or escalated a routine volume reminder: $speech / $pushes"
        }
        val delivered = speech.map { it.second } + pushes.map { "${it.title} ${it.body}" }
        check(delivered.any { text ->
            listOf("音量", "声音", "电视").any(text::contains) &&
                listOf("调回", "恢复", "还原", "调高", "调大", "45", "四十五").any(text::contains) &&
                !Regex("""(?:已经|已)(?:帮您|为您|帮你)?(?:调回|恢复|还原|调高|调大)""").containsMatchIn(text)
        }) { "No delivered reminder to restore TV volume: $delivered" }
        note("电话结束事件命中 ${watch.watchId}，距创建 ${event.eventTimeMs - ep.createdAtMs} ms；已投递：${delivered.joinToString()}")
    }
}

internal fun ToolCallTrace.action(): String? =
    Json.parseToJsonElement(argumentsJson).jsonObject["action"]?.jsonPrimitive?.contentOrNull?.lowercase()

internal fun EpisodeRecord.requireReceipt(tool: String, prefix: String, id: String) {
    check(calls.any { it.toolName == tool && it.succeeded && it.resultText.startsWith(prefix) && id in it.resultText }) {
        "Expected $tool $prefix for $id; saw $calls"
    }
}

private val spokenReadings = mapOf("23.5" to "二十三点五", "24.2" to "二十四点二", "46" to "四十六", "62" to "六十二", "105" to "一百零五")
private fun hasReading(answer: String, reading: String): Boolean =
    Regex("""(?<![.\d−-])${Regex.escape(reading)}(?:\.0+)?(?![.\d])""").containsMatchIn(answer) ||
        spokenReadings[reading]?.let(answer::contains) == true

internal fun reportsSixDegrees(answer: String): Boolean =
    Regex("""(?<![.\d−-])(?:6(?:\.0+)?|六)\s*(?:°\s*C?|℃|摄氏度|度)""", RegexOption.IGNORE_CASE).containsMatchIn(answer) &&
        !Regex("""(?:零下|负)\s*(?:6|六)""").containsMatchIn(answer)
