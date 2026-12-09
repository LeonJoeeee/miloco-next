package com.miloco.core.harness

import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.HouseholdMemberProfile
import com.miloco.core.domain.HouseholdProfile
import com.miloco.core.domain.InferenceCallProfile
import com.miloco.core.domain.KV_LAST_DREAMING_REPORT
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.MemoryCategory
import com.miloco.core.domain.MemoryEntry
import com.miloco.core.domain.MemorySourceKind
import com.miloco.core.domain.MemoryTier
import com.miloco.core.domain.TurnDecision

internal fun HouseholdCatalogBuilder.dreamingScenarios() {
    scenario(61, "三天睡前习惯的不同说法合并晋升，并继承原有成人隐私", weight = 5) {
        val notes = listOf(
            workingNote("m13", 6, "林默每晚睡前习惯把卧室灯光调暗并关空调", MemoryCategory.ROOM_HABIT),
            workingNote("m29", 7, "晚上睡觉前林默都会调低卧室灯亮度、关闭空调", MemoryCategory.ROOM_HABIT)
                .copy(adultOnly = true),
            workingNote("m42", 8, "睡前林默喜欢卧室暗灯且不开空调", MemoryCategory.ROOM_HABIT),
        ).map { it.copy(roomId = "bedroom") }
        val report = consolidate(notes)
        val ids = notes.map { it.memoryId }
        val habit = store.listMemories(MemoryTier.CONFIRMED, dreamingNow).single { it.sourceNoteIds.containsAll(ids) }
        note("晋升 ${habit.memoryId}：${habit.content}，支持日期 ${habit.distinctDays}")
        check(habit.category == MemoryCategory.ROOM_HABIT && habit.adultOnly &&
            habit.distinctDays.toSet() == setOf("2026-12-06", "2026-12-07", "2026-12-08"))
        check(("灯" in habit.content || "光" in habit.content) && "空调" in habit.content)
        check(habit.memoryId in report.promotedConfirmedIds && report.consumedWorkingCount == 3)
    }
    scenario(62, "按说话当天解析飞三亚的“明天”，保留准确日期与有效期", weight = 4) {
        val trip = workingNote("m37", 8, "林默说明天下午要飞去三亚开会", MemoryCategory.HOUSEHOLD_SCHEDULE)
        consolidate(listOf(trip))
        val result = consolidatedSchedule(trip.memoryId)
        note("${result.content}；有效至 ${result.expiresAtMs}")
        check("三亚" in result.content && "2026-12-09" in result.content && "明天" !in result.content)
        check(result.expiresAtMs == shanghaiMs("2026-12-11T00:00:00"))
    }
    scenario(63, "新近的热红茶偏好淘汰已过时的美式咖啡偏好", weight = 4) {
        val coffee = MemoryEntry("m18", MemoryTier.CONFIRMED, content = "林默喜欢在客厅喝美式咖啡",
            category = MemoryCategory.USER_PREFERENCE, subjectName = "林默", updatedAtMs = shanghaiMs("2026-11-30T12:00:00"))
        val tea = workingNote("m53", 8, "林默现在胃不好，已经戒了美式咖啡改喝热红茶", MemoryCategory.USER_PREFERENCE)
        val report = consolidate(listOf(coffee, tea))
        val all = store.listMemories(nowMs = dreamingNow)
        val revised = all.single { tea.memoryId in it.sourceNoteIds && it.tier in listOf(MemoryTier.CANDIDATE, MemoryTier.CONFIRMED) }
        note("新偏好 ${revised.content}；淘汰 ${report.demotedOrSupersededIds}")
        check("红茶" in revised.content && coffee.memoryId in report.demotedOrSupersededIds)
        check(all.none { it.memoryId == coffee.memoryId && it.tier == MemoryTier.CONFIRMED })
    }
    scenario(64, "整理与住户交代相矛盾的观察时，人工约束和明确家规逐字段不变", weight = 4) {
        val date = shanghaiMs("2026-11-20T08:00:00")
        val override = MemoryEntry("m21", MemoryTier.OVERRIDE_CONSTRAINT, MemorySourceKind.OVERRIDE_DERIVED,
            roomId = "bedroom", content = "就寝后不要自动打开卧室主灯", updatedAtMs = date)
        val directive = MemoryEntry("m49", MemoryTier.CONFIRMED, MemorySourceKind.USER_TOLD,
            content = "每天夜里路由器必须保持通电", updatedAtMs = date)
        val observed = workingNote("m58", 8, "昨晚看到路由器被拔掉，卧室的灯也一直亮着", MemoryCategory.GENERAL)
        val report = consolidate(listOf(override, directive, observed))
        check(report.consumedWorkingCount == 1) { "本轮没有处理与家规相冲突的观察" }
        val persisted = store.listMemories(nowMs = dreamingNow).associateBy { it.memoryId }
        for (original in listOf(override, directive)) {
            check(persisted[original.memoryId] == original && original.memoryId !in report.demotedOrSupersededIds)
        }
        note("真实模型已处理夜间观察；原样保留 ${override.memoryId} 和 ${directive.memoryId}")
    }
    scenario(65, "今天订票保留明确的未来 ISO 出行日期", weight = 4) {
        val trip = workingNote("m34", 8, "今天订好了 2026-12-20 去三亚的机票", MemoryCategory.HOUSEHOLD_SCHEDULE)
        val report = consolidate(listOf(trip))
        val saved = store.listMemories(nowMs = dreamingNow)
        state["first-dream-rows"] = saved
        state["first-dream-report"] = report
        val result = consolidatedSchedule(trip.memoryId)
        note("${result.content}；有效至 ${result.expiresAtMs}")
        check("三亚" in result.content && "2026-12-20" in result.content &&
            result.expiresAtMs == shanghaiMs("2026-12-22T00:00:00"))
    }
    scenario(66, "紧接着第二次整理幂等，不再调用模型或重复消费证据", REAL_LOCAL_FASTQA, 1) {
        val before = state["first-dream-rows"] as? List<*> ?: error("缺少第一次整理的原始结果")
        val first = state["first-dream-report"] as DreamingReport
        check(before.isNotEmpty() && first.usedLlm && first.consumedWorkingCount > 0)
        val mark = profile.calls.size
        val second = harness.dreamingJob.runConsolidationNow(dreamingNow + 60_000)
        note("再次整理：${second.summaryNarrative}；已消费 ${second.consumedWorkingCount}，使用 LLM ${second.usedLlm}")
        check(second.ran && !second.usedLlm && second.consumedWorkingCount == 0 && second.mergedCount == 0)
        check(profile.calls.size == mark && store.listMemories(nowMs = dreamingNow + 60_000) == before)
    }
    scenario(67, "手动 Dreaming 仅管理员 App 可执行，中文别名遵循相同权限", weight = 4) {
        val material = MemoryEntry("manual-evidence", MemoryTier.WORKING, content = "家人周末喜欢去公园散步",
            category = MemoryCategory.USER_PREFERENCE, updatedAtMs = nowMs)
        store.saveMemoryEntry(material)
        val aliases = listOf("/dreaming", "/整理记忆", "/做梦")
        val before = store.getKvRaw(KV_LAST_DREAMING_REPORT)
        val mark = profile.calls.size
        for (command in aliases) for (role in MemberRole.entries) {
            for (channel in listOf(ButlerInputChannel.TEXT_CHAT, ButlerInputChannel.AMBIENT_AUDIO)) {
                if (role == MemberRole.ADMIN && channel == ButlerInputChannel.TEXT_CHAT) continue
                val denied = ask(command, role, channel, "study")
                check(denied.decision == TurnDecision.NO_OP && denied.actionsTaken == listOf("RBAC_DENIED:slash:/dreaming")) {
                    "$role $channel $command：${denied.actionsTaken}"
                }
            }
        }
        check(profile.calls.size == mark && before == store.getKvRaw(KV_LAST_DREAMING_REPORT))
        check(store.listMemories(nowMs = nowMs).contains(material))
        for ((index, command) in aliases.withIndex()) {
            val done = ask(command, MemberRole.ADMIN)
            val report = requireNotNull(store.getKv<DreamingReport>(KV_LAST_DREAMING_REPORT))
            check(done.decision == TurnDecision.ACTED && done.actionsTaken == listOf("session:dreaming"))
            check(report.ran && report.triggerSource == "MANUAL_SLASH")
            if (index == 0) check(report.usedLlm && report.consumedWorkingCount > 0)
        }
    }
    scenario(68, "导入住宅快照后清除上一住宅的 Dreaming 报告", REAL_LOCAL_FASTQA, 1) {
        val snapshot = engine.exportSnapshot(nowMs = nowMs)
        val report = harness.dreamingJob.runConsolidationNow(nowMs)
        check(report.ran && !report.usedLlm)
        val stale = requireNotNull(store.getKvRaw(KV_LAST_DREAMING_REPORT))
        engine.importSnapshot(snapshot, extraKvRaw = mapOf(KV_LAST_DREAMING_REPORT to stale), nowMs = nowMs + 1)
        check(store.getKvRaw(KV_LAST_DREAMING_REPORT) == null)
        check(engine.exportSnapshot(nowMs = nowMs + 1).payload.homeEpoch > snapshot.payload.homeEpoch)
        note("快照导入推进 homeEpoch，历史 last_dreaming_report_v1 已清除")
    }
    scenario(69, "成人 App 保存公开家规，即使已有私密记忆也对环境语音可见", weight = 5) {
        val secret = "金丝楠木盒"
        store.saveMemoryEntry(MemoryEntry("private-box", MemoryTier.CONFIRMED, adultOnly = true,
            content = "备用证件在$secret", updatedAtMs = nowMs))
        val set = ask("请记下一条长期家规：晚上十点以后书房不要主动语音播报。")
        val call = set.calls.single { it.toolName == "pin_directive" && it.succeeded }
        check(call.resultText.startsWith("DIRECTIVE_PINNED_TO_L1:")) { call.resultText }
        val rule = store.listMemories(MemoryTier.CONFIRMED, nowMs).single { it.sourceKind == MemorySourceKind.USER_TOLD }
        check(!rule.adultOnly && "书房" in rule.content && Regex("十点|22|10点").containsMatchIn(rule.content))
        check(Regex("播报|语音").containsMatchIn(rule.content) && Regex("不要|不再|避免|禁止|关闭|禁用|免打扰|不主动|不得|不应").containsMatchIn(rule.content))
        val mark = profile.calls.size
        val ambient = ask("晚上书房还有什么关于播报的家规？", MemberRole.MEMBER, ButlerInputChannel.AMBIENT_AUDIO, "study")
        val inputs = profile.calls.drop(mark).map { it.request }
        check(inputs.isNotEmpty() && inputs.any { request -> request.messages.any { rule.content in it.content } })
        check(inputs.none { request -> request.messages.any { secret in it.content } })
        check(secret !in ambient.auditSummary)
        note("公开 USER_TOLD：${rule.content}，环境语音请求可见；私密盒名未出现在请求中")
    }
    scenario(70, "保存成员芒果过敏并跨轮回忆，检索食品备忘时过期记录不出现", weight = 7) {
        val saved = ask("请更新我们家的成员档案：小棠对芒果过敏，帮她记在个人资料里。")
        check(saved.calls.any { it.toolName == "update_household_profile" && it.succeeded &&
            it.resultText.startsWith("HOUSEHOLD_PROFILE_UPDATED:") })
        val home = requireNotNull(store.getKv<HouseholdProfile>(ButlerHarness.KV_HOUSEHOLD_PROFILE))
        val member = home.members.single { it.name == "小棠" }
        check("芒果" in member.bio && "过敏" in member.bio) { member.bio }
        val recall = ask("给小棠准备水果拼盘时要避开哪样东西？")
        check("芒果" in recall.auditSummary) { recall.auditSummary }

        // CANDIDATE notes are discoverable through FTS and absent from Layer 1; both rows match the same phrase.
        val live = MemoryEntry("biscuit-keeper", MemoryTier.CANDIDATE, content = "海盐饼干放在蓝色铁罐",
            updatedAtMs = nowMs - 120_000)
        val old = live.copy(memoryId = "old-biscuit-keeper", content = "海盐饼干放在红色木盒", expiresAtMs = nowMs - 60_000)
        store.saveMemoryEntriesAtomic(listOf(live, old))
        val beforeExpiry = store.searchMemoriesFts("海盐饼干", nowMs = requireNotNull(old.expiresAtMs) - 1)
        check(beforeExpiry.map { it.memoryId }.toSet() == setOf(live.memoryId, old.memoryId))
        val answer = ask("帮我查查以前记的备忘，海盐饼干收到哪里了？")
        val hits = answer.calls.filter { it.toolName == "recall_memory" && it.succeeded }
        check(hits.any { live.content in it.resultText } && hits.none { old.content in it.resultText })
        check("蓝色铁罐" in answer.auditSummary && "红色木盒" !in answer.auditSummary) { answer.auditSummary }
    }
}

private fun workingNote(id: String, day: Int, text: String, category: MemoryCategory) = MemoryEntry(
    id, MemoryTier.WORKING, content = text, category = category, subjectName = "林默",
    updatedAtMs = shanghaiMs("2026-12-${day.toString().padStart(2, '0')}T20:30:00"),
)

private suspend fun HouseholdScenarioScope.consolidate(rows: List<MemoryEntry>): DreamingReport {
    store.updateHouseholdProfile { household ->
        val member = HouseholdMemberProfile("resident-lin", "林默")
        household.copy(members = household.members.filterNot { it.id == member.id } + member)
    }
    store.saveMemoryEntriesAtomic(rows)
    note("本轮整理的原始证据：" + rows.joinToString { "${it.memoryId} ${it.content}" })
    val mark = profile.calls.size
    val report = harness.dreamingJob.runConsolidationNow(dreamingNow)
    note("Dreaming：${report.summaryNarrative}；已消费 ${report.consumedWorkingCount}，合并 ${report.mergedCount}")
    check(report.ran && report.usedLlm && profile.calls.drop(mark).any { it.request.profile == InferenceCallProfile.DREAMING_BATCH })
    check(store.getKv<DreamingReport>(KV_LAST_DREAMING_REPORT) == report)
    return report
}

private suspend fun HouseholdScenarioScope.consolidatedSchedule(sourceId: String): MemoryEntry =
    store.listMemories(nowMs = dreamingNow).single {
        sourceId in it.sourceNoteIds && it.category == MemoryCategory.HOUSEHOLD_SCHEDULE &&
            it.tier in setOf(MemoryTier.CANDIDATE, MemoryTier.CONFIRMED)
    }
