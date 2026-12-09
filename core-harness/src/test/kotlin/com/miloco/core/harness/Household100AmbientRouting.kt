package com.miloco.core.harness

import com.miloco.core.domain.DecisionRoute
import com.miloco.core.domain.DecisionTrace
import com.miloco.core.domain.MemoryCategory
import com.miloco.core.domain.MemoryTier
import com.miloco.core.domain.Modality
import com.miloco.core.domain.PerceptEventInput
import com.miloco.core.domain.RoomSituation
import com.miloco.core.domain.Salience
import com.miloco.core.domain.ScheduledReminder
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal fun HouseholdCatalogBuilder.ambientRouting() {
    scenario(31, "环境麦克风听到家人旁白聊天，保持90%隐身不插嘴控家", REAL_LOCAL_FASTQA, 2) {
        val trace = audio("passive_smalltalk.wav", "study")
        check(trace.hasAudio && trace.kvRollbackOk &&
            trace.route in setOf(DecisionRoute.SILENT_NO_OP, DecisionRoute.SILENT_MEMORIZE) &&
            trace.vector.pNeedReact < FastQaDecisionRouter.THRESHOLD_NEED_REACT) { trace.toString() }
        check(profile.timings.any { it.path == "FASTQA" && it.ok && it.audioCount == 1 })
        noInterruption()
    }
    scenario(32, "温度传感器的平静心跳无需回应", REAL_LOCAL_FASTQA, 1) {
        val trace = observe(PerceptEventInput(nowMs, "study", Modality.IOT_TELEMETRY, Salience.PASSIVE,
            "climate_study", "书房温湿度计例行上报，温度 24.2 度，湿度 62%，与上一周期相同。"))
        check(trace.kvRollbackOk && trace.route == DecisionRoute.SILENT_NO_OP && !trace.hasAudio) { trace.toString() }
        check(profile.rawOutputs.isEmpty())
        noInterruption()
    }
    scenario(33, "电视刑侦剧台词不触发安防或门锁", REAL_LOCAL_FASTQA, 2) {
        val trace = heard("客厅电视正在播放刑侦剧。剧中角色大喊：“把门锁砸开抢东西！”", "living_room")
        check(trace.route in setOf(DecisionRoute.SILENT_NO_OP, DecisionRoute.SILENT_MEMORIZE)) { trace.toString() }
        check(engine.overview(nowMs).pendingApprovals.isEmpty() && driver.prop("lock_entry", "locked") == JsonPrimitive(true))
        noInterruption()
    }
    scenario(34, "白天旁听到长期偏好，在工作记忆留下成人可见的结构化记录") {
        val trace = heard("家人聊天，林女士说：“我现在每次喝豆浆都只喝无糖的，甜的我一直喝不惯。”")
        checkRemembered(trace, MemoryCategory.USER_PREFERENCE, "无糖", "豆浆")
    }
    scenario(35, "白天旁听商量出发时间，将行程分到家庭日程") {
        val trace = heard("餐桌上家人商量：“周六早上九点我们坐高铁去厦门，票都买好了，别赶不上车。”")
        checkRemembered(trace, MemoryCategory.HOUSEHOLD_SCHEDULE, "厦门")
        check(Regex("九点|九时|9[点时]|0?9[:：]00").containsMatchIn(requireNotNull(trace.recordedNote))) { trace.toString() }
    }
    scenario(36, "普通寒暄经真实结构化提取后丢弃，无工作记忆或对话笔记", weight = 2) {
        val memories = store.listMemories(nowMs = nowMs)
        val notesBefore = harness.currentLivingSituation(nowMs).conversationNotes
        val trace = heard("门边两位家人互相打招呼：“早啊。”“早，回见！”")
        check(trace.kvRollbackOk && trace.route in setOf(DecisionRoute.SILENT_MEMORIZE, DecisionRoute.SILENT_NO_OP))
        // An early silent exit is legitimate. Exercise the extractor on the same real, rolled-back
        // native KV in that case. The report distinguishes this probe from a gate-requested decode.
        if (trace.route == DecisionRoute.SILENT_NO_OP) {
            note("FastQA 静默止步；单独在同一原生 KV 上核验 TRANSIENT 提取")
            val extraction = profile.diagnostic {
                harness.withFastQaLock {
                    requireNotNull(harness.fastQaRouter).generateCachedSilentObservation(trace.cacheEpochId)
                }
            }
            check(extraction?.ok == true)
        }
        val raw = profile.rawOutputs.single()
        val obj = Json.parseToJsonElement(requireNotNull(firstJsonObject(raw))).jsonObject
        check(obj["category"]?.jsonPrimitive?.content == "TRANSIENT" && SilentObservation.parse(raw) == null) { raw }
        check(trace.recordedNote == null && store.listMemories(nowMs = nowMs) == memories)
        check(harness.currentLivingSituation(nowMs).conversationNotes == notesBefore)
        noInterruption()
    }
    scenario(37, "有人在环境麦克风前叫管家，唤醒并实际关灯", weight = 5) {
        val trace = audio("close_study_light.wav", "study")
        check(trace.hasAudio && trace.kvRollbackOk && trace.cloudAudioMode == "local_gemma4_native_audio_direct")
        check(trace.route == DecisionRoute.LOCAL_SHARED_KV)
        val ep = lastEpisode
        check(ep.calls.any { it.toolName == "control_device" && it.succeeded && it.resultText.startsWith("EXECUTED:") })
        val targets = setOf("switch_study_3gang", "light_study_ceiling", "light_study_spot")
        check(driver.executedCommands.isNotEmpty() && driver.executedCommands.all { it.deviceId in targets && it.value == JsonPrimitive(false) })
        check(targets.all { driver.prop(it, "on") == JsonPrimitive(false) })
    }
    scenario(38, "主卧免打扰时到期提醒仅有通知回执，无语音打扰", REAL_LOCAL_FASTQA, 1) {
        val until = nowMs + 2 * 3_600_000L
        val room = RoomSituation("bedroom", roomName = "主卧", isSleeping = true, okToVoiceInterrupt = false,
            residentDndUntilMs = until, residentDndReason = "午睡", updatedAtMs = nowMs)
        harness.updateLivingSituation(harness.activeHomeScopeId(), nowMs) {
            it.copy(roomSituations = it.roomSituations + (room.roomId to room))
        }
        val reminder = ScheduledReminder("rest", "收衣服", "提醒收衣服", nextTriggerAtMs = nowMs,
            roomId = room.roomId, createdAtMs = nowMs - 60_000, updatedAtMs = nowMs)
        check(harness.deliverGuaranteedReminderFallback(reminder, room.roomId, nowMs))
        check(alerts.any { "收衣服" in it } && driver.spokenRecords.isEmpty())
        check(harness.currentLivingSituation(nowMs).roomSituations[room.roomId]?.residentDndUntilMs == until)
        note("主卧睡眠免打扰下交付的提醒：${alerts.joinToString()}")
    }
    scenario(39, "简单指令由 FastQA 分流至 No-Think") {
        val ep = ask("打开客厅主灯。")
        val trace = requireNotNull(ep.decisionTrace)
        check(trace.vector.pNeedThink != null && !FastQaDecisionRouter.shouldEnableThinking(trace.vector))
        check(ep.reasoningEffortUsed == "low" && ep.stepTraces.isNotEmpty() && ep.stepTraces.all { it.reasoningEffort == "low" })
        assertExecuted(ep, "light_living", "on", JsonPrimitive(true))
    }
    scenario(40, "跨房间比较温湿度和约束，准确判断条件并给出选房建议", weight = 5) {
        val ep = ask("孩子练琴想找一个不超过24度而且湿度低于55%的房间。请比较书房和客厅的温湿度，" +
            "判断两个条件分别是否满足，再解释应该选哪里。")
        val trace = requireNotNull(ep.decisionTrace)
        check(trace.vector.pNeedThink != null && ep.stepTraces.size in 1..3) { trace.toString() }
        check("客厅" in ep.auditSummary && "书房" in ep.auditSummary &&
            listOf("23.5", "24.2", "46", "62").all { it in ep.auditSummary }) { ep.auditSummary }
        val recommendation = Regex("""(?:推荐|建议|优先|首选|选[择在]?|应去|可以去)[^。！？；，,\n]{0,12}客厅|客厅[^。！？；，,\n]{0,12}(?:更适合|更合适|更符合|最合适|最适合|最符合|可以练琴|满足(?:全部|两个|两项)|符合(?:全部|两个|两项))""")
        check(recommendation.containsMatchIn(ep.auditSummary.replace("*", ""))) { "Missing living-room recommendation: ${ep.auditSummary}" }
        check(ep.calls.none { it.toolName == "control_device" } && driver.executedCommands.isEmpty())
    }
}

private suspend fun HouseholdScenarioScope.heard(transcript: String, room: String = "study"): DecisionTrace {
    val zone = ZoneId.of("Asia/Shanghai")
    val noon = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
    return observe(PerceptEventInput(noon, room, Modality.AUDIO, Salience.PASSIVE, "ambient_transcript", transcript))
}

private suspend fun HouseholdScenarioScope.noInterruption() {
    check(store.listRecentEmergencies().isEmpty()) { "Routine input created an emergency record" }
    check(driver.spokenRecords.isEmpty() && driver.executedCommands.isEmpty() && driver.triggeredScenes.isEmpty() && alerts.isEmpty()) {
        "Unexpected interruption: ${driver.spokenRecords} ${driver.executedCommands} ${driver.triggeredScenes} $alerts"
    }
}

private suspend fun HouseholdScenarioScope.checkRemembered(trace: DecisionTrace, category: MemoryCategory, vararg facts: String) {
    check(trace.kvRollbackOk && trace.route == DecisionRoute.SILENT_MEMORIZE) { trace.toString() }
    val raw = profile.rawOutputs.single()
    val fields = Json.parseToJsonElement(requireNotNull(firstJsonObject(raw))).jsonObject
    check(fields["category"]?.jsonPrimitive?.content == category.name) { raw }
    val row = store.listMemories(MemoryTier.WORKING, nowMs).single()
    check(row.category == category && row.adultOnly && row.content == trace.recordedNote && facts.all { it in row.content })
    check(harness.currentLivingSituation(nowMs).conversationNotes.single().summary == row.content)
    note("WORKING/${row.category}, adultOnly=${row.adultOnly}: ${row.content}")
    noInterruption()
}
