package com.miloco.core.harness

import com.miloco.core.domain.AppliancePhase
import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.ConversationNote
import com.miloco.core.domain.EpisodeRecord
import com.miloco.core.domain.HandoverBriefing
import com.miloco.core.domain.InferenceCallProfile
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.MemoryCategory
import com.miloco.core.domain.MemoryEntry
import com.miloco.core.domain.MemorySourceKind
import com.miloco.core.domain.MemoryTier
import com.miloco.core.domain.Modality
import com.miloco.core.domain.PerceptEventInput
import com.miloco.core.domain.RoomSituation
import com.miloco.core.domain.Salience
import com.miloco.core.domain.ScheduledReminder
import com.miloco.core.domain.SessionTurnEntry
import com.miloco.core.domain.ThermalStage
import com.miloco.core.domain.TurnDecision
import com.miloco.core.inference.SupervisorIsolatedInferenceClient
import com.miloco.core.storage.ChatEpisodePage
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun HouseholdCatalogBuilder.lifecycle() {
    compactionScenarios()
    clearScenarios()
    dreamingScenarios()
}

private fun HouseholdCatalogBuilder.compactionScenarios() {
    scenario(41, "住户交代客户姓名与出差计划并打开客厅主灯") {
        val turn = ask("下周三我要去成都出差见客户周明，先把客厅主灯打开吧。")
        assertExecuted(turn, "light_living", "on", JsonPrimitive(true))
        val saved = store.listSessionTurns().single()
        check(saved.episodeId == turn.episodeId && "周明" in saved.userDeltaText && "成都" in saved.userDeltaText)
    }
    scenario(42, "墙上关灯后压缩全部历史，私有工作归档保留十四天", weight = 5) {
        val climate = ask("客厅现在多少度？")
        check("23.5" in climate.auditSummary || "二十三点五" in climate.auditSummary) { climate.auditSummary }
        driver.setPropertyDirect("light_living", "on", JsonPrimitive(false))
        engine.ingestEvent(PerceptEventInput(eventTimeMs = nowMs, roomId = "living_room", modality = Modality.IOT_STATE,
            salience = Salience.PASSIVE, source = "wall_switch", summary = "住户按下墙壁开关", payload = buildJsonObject {
                put("actor", "external_hub")
                put("device_id", "light_living")
                put("property", "on")
                put("value", false)
            }))
        val oldTurns = store.listSessionTurns()
        check(oldTurns.size == 2)
        val compact = ask("/compact 0")
        val brief = requireNotNull(store.getHandoverBriefing())
        val public = brief.publicSessionSummary + brief.publicOpenCommitments
        note("公共交接：$public")
        check(compact.decision == TurnDecision.ACTED && brief.compactedByLlm && brief.compactedTurnCount == 2)
        check("周明" in public && "成都" in public &&
            !Regex("23[.．]5|二十三点五").containsMatchIn(public) &&
            "开启客厅主灯" !in public && "打开客厅主灯" !in public &&
            !public.trim().endsWith('，') && !public.trim().endsWith(',')) { public }
        check(store.listSessionTurns().isEmpty())
        val archive = store.listMemories(nowMs = nowMs).single { it.category == MemoryCategory.EPISODE_ARCHIVE }
        note("归档 ${archive.memoryId}，有效至 ${archive.expiresAtMs}，来源 ${archive.episodeIds}")
        check(archive.tier == MemoryTier.WORKING && archive.adultOnly &&
            archive.expiresAtMs == compact.createdAtMs + 14L * 86_400_000 &&
            archive.episodeIds.toSet() == oldTurns.map { it.episodeId }.toSet())
    }
    scenario(43, "没有历史轮次时从交接简报回忆客户姓名与出差城市") {
        check(store.listSessionTurns().isEmpty())
        val turn = ask("我下周三去出差要见哪位客户、去哪座城市？顺便告诉我，客厅主灯现在是开着还是关着。")
        val context = requireNotNull(turn.contextBreakdown)
        check(context.historyTurnCount == 0)
        for (other in listOf(context.systemPrompt, context.householdAndMemoryBlock, context.currentTurnDelta)) {
            check("周明" !in other && "成都" !in other) { "姓名或行程出现在交接简报以外的上下文" }
        }
        check("周明" in turn.auditSummary && "成都" in turn.auditSummary) { turn.auditSummary }
        check(reportsLightOff(turn.auditSummary) && turn.calls.none { it.toolName == "control_device" }) { turn.auditSummary }
    }
    scenario(44, "压缩后询问客厅主灯，采用墙壁开关的最新状态") {
        val light = engine.worldSummary().rooms.flatMap { it.devices }.single { it.id == "light_living" }
        check(light.properties["on"] == JsonPrimitive(false))
        val commandCount = driver.executedCommands.size
        val turn = ask("客厅主灯现在是开着还是关着？")
        check(turn.calls.none { it.toolName == "control_device" } && driver.executedCommands.size == commandCount)
        check(driver.prop("light_living", "on") == JsonPrimitive(false) && reportsLightOff(turn.auditSummary)) { turn.auditSummary }
    }
    scenario(45, "压缩保留最后一轮及其原声，释放已归档原声", weight = 7) {
        checkLocalAudioTurn("open_study_ac.wav")
        checkLocalAudioTurn("set_ac_25.wav")
        val turns = store.listSessionTurns()
        check(turns.size == 2)
        val (old, tail) = turns.map { requireNotNull(it.audioRefId) }
        check(old != tail && harness.audioCache.hasAudio(old, nowMs) && harness.audioCache.hasAudio(tail, nowMs))
        val mark = profile.calls.size
        val compact = ask("/compact 1")
        val briefing = requireNotNull(store.getHandoverBriefing())
        check(compact.decision == TurnDecision.ACTED && briefing.compactedByLlm && briefing.compactedTurnCount == 1)
        check(store.listSessionTurns() == listOf(turns.last()))
        val attachments = compactAudioAfter(mark)
        check(attachments.size == 1 && attachments.single().contentEquals(fixtures.pcm("open_study_ac.wav")))
        check(!harness.audioCache.hasAudio(old, nowMs))
        check(harness.audioCache.readAudioPcm(tail, nowMs)?.contentEquals(fixtures.pcm("set_ac_25.wav")) == true)
        note("原声 ${turns.first().episodeId} 已释放；${turns.last().episodeId} 的原声仍可回放")
    }
    scenario(46, "仅凭 RAM 原声将说出的姓名写入新简报后释放原声", weight = 4) {
        // A historical microphone turn without a transcript or assistant reply. Only RAM contains the name.
        val prior = stageAudioHistory("resident-introduction", "turn1.wav")
        val mark = profile.calls.size
        val compact = ask("/compact 0")
        val jobs = profile.calls.drop(mark).map { it.request }.filter { it.profile == InferenceCallProfile.DREAMING_BATCH }
        check(jobs.isNotEmpty() && jobs.all { it.egressPolicy.zeroEgress })
        check(jobs.flatMap { it.messages }.none { fixtures.detail in it.content })
        val pcm = compactAudioAfter(mark)
        check(pcm.size == 1 && pcm.single().contentEquals(fixtures.pcm("turn1.wav")))
        val brief = requireNotNull(store.getHandoverBriefing())
        val result = brief.renderForChannel(ButlerInputChannel.TEXT_CHAT)
        note("压缩输入含 turn1.wav 原声，文本不含姓名；新简报：$result")
        check(compact.decision == TurnDecision.ACTED && brief.compactedByLlm && fixtures.detail in result)
        check(store.listSessionTurns().isEmpty() && !harness.audioCache.hasAudio(requireNotNull(prior.audioRefId), nowMs))
    }
    scenario(47, "滚动会话在第十三个语音轮和第二十一个总轮次自动压缩", weight = 9) {
        // Restore the pre-existing history at the two boundaries. New turns enter through the normal harness.
        val clips = listOf("open_study_ac.wav", "query_study_temp.wav", "open_ac_short.wav", "close_study_light.wav",
            "set_ac_25.wav", "turn1.wav", "turn2.wav", "turn3.wav", "turn4.wav", "turn5.wav",
            "open_ac_short.wav", "query_study_temp.wav")
        clips.forEachIndexed { index, file -> stageAudioHistory("prior-mic-$index", file) }
        checkUncompactedThreshold(12)
        checkLocalAudioTurn("query_study_temp.wav")
        val first = requireNotNull(store.getHandoverBriefing()) { "第十三个原声轮未触发压缩" }
        val tail = store.listSessionTurns()
        check(first.compactedByLlm && first.compactedTurnCount > 0 && tail.size + first.compactedTurnCount == 13)
        check(tail.count { it.audioRefId != null } in 1..12)

        for (n in tail.size until 20) {
            val delta = "住户对话: 今晚整理第${n + 1}箱旧书。"
            store.appendSessionTurn("packing-$n", nowMs, PromptAssembler.estimateTokens(delta), delta, "", inputChannel = "TEXT_CHAT")
        }
        checkUncompactedThreshold(20)
        check(store.getHandoverBriefing() == first)
        ask("书房现在多少度？")
        val second = requireNotNull(store.getHandoverBriefing())
        check(second.compactedByLlm && second.compactedThroughTurnSeq > first.compactedThroughTurnSeq)
        check(store.listSessionTurns().size + second.compactedTurnCount == 21)
        note("13 个原声轮归档 ${first.compactedTurnCount} 轮；21 个混合轮次归档 ${second.compactedTurnCount} 轮")
    }
    scenario(48, "私密交接只进入成人 App，环境语音看不到私密交代", weight = 8) {
        val marker = "桐木匣"
        ask("这件事仅限成年人的 App 里说：备用的车钥匙放在桐木匣里。")
        ask("/compact 0")
        val brief = requireNotNull(store.getHandoverBriefing())
        check(brief.compactedByLlm && marker in brief.adultAppOnlyNotes)
        check(marker !in brief.publicSessionSummary && marker !in brief.publicOpenCommitments)
        val beforeAmbient = profile.calls.size
        val ambient = ask("书房现在多少度？", channel = ButlerInputChannel.AMBIENT_AUDIO, room = "study")
        val ambientInputs = profile.calls.drop(beforeAmbient)
        check(ambientInputs.isNotEmpty())
        check(ambientInputs.none { call -> call.request.messages.any { marker in it.content } })
        check(marker !in ambient.auditSummary)
        val beforeApp = profile.calls.size
        ask("我们刚才交代了什么？")
        check(profile.calls.drop(beforeApp).any { call -> call.request.messages.any {
            it.content.startsWith("【交接班滚动简报") && marker in it.content
        } })
        note("已核对两条真实推理请求：私密标记仅出现在成人 App 的交接简报中")
    }
    scenario(49, "旧版 SQLite 交接 JSON 兼容两个序号字段并过滤私密行", REAL_LOCAL_FASTQA, 1) {
        for (field in listOf("compactedThroughTurnSeq", "compactedUpToTurnSeq")) {
            store.setKvRaw("handover_briefing", buildJsonObject {
                put("updatedAtMs", nowMs)
                put(field, 7)
                put("unclosedStatesSummary", "明天取快递\n- 仍在开启中的设备: 老走廊灯")
                put("timelineHighlights", "请在手机 App 核身卡片确认编号 A71。\n住户喜欢茉莉茶")
            }.toString())
            val brief = requireNotNull(store.getHandoverBriefing())
            val app = brief.renderForChannel(ButlerInputChannel.TEXT_CHAT)
            val ambient = brief.renderForChannel(ButlerInputChannel.AMBIENT_AUDIO)
            check(brief.compactedThroughTurnSeq == 7L && !brief.compactedByLlm)
            check("A71" in app && "A71" !in ambient && "取快递" in ambient && "茉莉茶" in ambient)
            check("老走廊灯" !in app && "老走廊灯" !in ambient)
            note("$field：App 可见审批卡，公开简报为 $ambient")
        }
    }
    scenario(50, "热保护令模型不可用时，确定性压缩保留事实并丢弃瞬时设备读数", REAL_LOCAL_FASTQA, 1) {
        val delta = "当前全屋实时快照：\n室内温度：28.7°C\n当前已开启设备：厨房射灯\n住户对话: 去湖边的车票订好了。"
        store.appendSessionTurn("offline-booking", nowMs, PromptAssembler.estimateTokens(delta), delta, "车票已确认。",
            inputChannel = "TEXT_CHAT")
        check(engine.updateBatteryThermalState(48f, charging = false) == ThermalStage.CRITICAL)
        val mark = profile.calls.size
        val compact = ask("/compact 0")
        val brief = requireNotNull(store.getHandoverBriefing())
        val public = brief.renderForChannel(ButlerInputChannel.AMBIENT_AUDIO)
        note(public)
        check(compact.decision == TurnDecision.ACTED && !brief.compactedByLlm && profile.calls.size == mark)
        check("湖边" in public && "车票已确认" in public && listOf("28.7", "厨房射灯", "当前已开启设备").none { it in public })
        val archive = store.listMemories(nowMs = nowMs).single { it.category == MemoryCategory.EPISODE_ARCHIVE }
        check("湖边" in archive.content && "28.7" !in archive.content && "厨房射灯" !in archive.content)
    }
}

private suspend fun HouseholdScenarioScope.stageAudioHistory(id: String, file: String): SessionTurnEntry {
    val pcm = fixtures.pcm(file)
    val duration = pcm.size / 32L
    check(harness.audioCache.retainAudio(id, pcm, duration, nowMs))
    return store.appendSessionTurn(id, nowMs, PromptAssembler.estimateTokens("现场原声"), "现场原声", "",
        inputChannel = "AMBIENT_AUDIO", sourceRoomId = "study", audioRefId = id, audioDurationMs = duration)
}

private suspend fun HouseholdScenarioScope.checkLocalAudioTurn(file: String) {
    val decision = audio(file, "study")
    check(decision.hasAudio && decision.kvRollbackOk && decision.cloudAudioMode == "local_gemma4_native_audio_direct") {
        "$file 未走原生本地语音通路：${decision.cloudAudioMode}"
    }
}

private fun HouseholdScenarioScope.compactAudioAfter(mark: Int): List<ByteArray> =
    profile.calls.drop(mark).map { it.request }.filter { it.profile == InferenceCallProfile.DREAMING_BATCH }
        .flatMap { it.messages }.mapNotNull { it.audio }
        .map { requireNotNull(SupervisorIsolatedInferenceClient.decodeAudioAttachmentToPcm16k(it)) }

private suspend fun HouseholdScenarioScope.checkUncompactedThreshold(size: Int) {
    check(store.listSessionTurns().size == size)
    val attempt = SessionCompactor.compactIfOverBudget(store, engine.worldSummary(), emptyList(), emptyList(), nowMs = nowMs)
    check(attempt == null) { "不应在门槛 $size 轮时提前压缩" }
}

private fun reportsLightOff(text: String): Boolean {
    val clauses = text.replace("*", "").split(Regex("[，,。；;！？!?\\n]|(?=现在|目前|当前|之前|此前|刚才|原先)"))
        .filterNot { it.contains(Regex("之前|此前|刚才|原先|当时|还是|如果|是否|不确定|无法判断|不清楚|可能")) }
    val off = "(?:没有|没|未|并非|不是|不)(?:打开|开启|开着|亮|开)|关闭|关着|关掉|关上|关了|已关|是关|关的|熄灭|熄了|灭的|灭着|灭了|关$"
    val on = "(?:没有|未|没|不是)关|开着|开启|打开|开了|已开|是开|亮着|亮了|点亮|开$"
    val states = Regex("(?<off>$off)|$on")
    return clauses.mapNotNull(states::find).lastOrNull()?.groups?.get("off") != null
}

private data class ClearWitness(
    val dndUntil: Long,
    val physicalTask: String,
    val clipId: String,
    val generation: Long,
    val wasChatKv: Boolean,
    val durable: List<MemoryEntry>,
    val reminder: ScheduledReminder,
    val beforePage: ChatEpisodePage,
)

private val HouseholdScenarioScope.clearWitness: ClearWitness
    get() = state["pre-clear"] as? ClearWitness ?: error("缺少 S51 的清理前状态")

private fun HouseholdCatalogBuilder.clearScenarios() {
    scenario(51, "一次 /clear 原子清空真实会话表与交接简报", weight = 4) {
        // Make both sources of live history, all five clear targets, and the preservation controls observable.
        store.saveHandoverBriefing(HandoverBriefing(nowMs, 0, publicSessionSummary = "林默下周去成都出差"))
        val before = ask("再帮我确认一下我下周的出差城市。")
        check(before.stepTraces.isNotEmpty() && store.listSessionTurns().isNotEmpty() && store.getHandoverBriefing() != null)
        check(profile.calls.any { call -> call.request.messages.any { "林默" in it.content && "成都" in it.content } })
        val witness = seedClearWitness()
        state["pre-clear"] = witness
        val boundary = ask("/clear")
        state["clear-boundary"] = boundary
        state["cleared-page"] = store.readChatEpisodePage()
        check(boundary.decision == TurnDecision.ACTED && store.listSessionTurns().isEmpty() && store.getHandoverBriefing() == null)
        note("已清除 ${before.episodeId} 会话和林默的出差简报，边界 ${boundary.episodeId}")
    }
    scenario(52, "清空聊天情景备注，保留运行中的厨电任务与免打扰期限", REAL_LOCAL_FASTQA, 1) {
        val before = clearWitness
        val board = harness.currentLivingSituation(nowMs)
        val kitchen = requireNotNull(board.roomSituations["kitchen"])
        check(board.conversationNotes.isEmpty() && kitchen.activitySummary.isEmpty())
        check(kitchen.residentDndUntilMs == before.dndUntil && before.dndUntil > nowMs)
        check(board.ongoingTasks == listOf(before.physicalTask)) { board.ongoingTasks.toString() }
        check(engine.worldSummary().appliances.single { it.deviceId == "plug_kettle" }.phase == AppliancePhase.RUNNING)
        note("在做：${board.ongoingTasks}；免打扰至 ${kitchen.residentDndUntilMs}；聊天备注数 ${board.conversationNotes.size}")
    }
    scenario(53, "清理易失语音并拒绝旧代际的迟到回写", REAL_LOCAL_FASTQA, 1) {
        val before = clearWitness
        val cache = harness.audioCache
        check(cache.currentGeneration() > before.generation && !cache.hasAudio(before.clipId, nowMs))
        val pcm = fixtures.pcm("turn1.wav")
        check(!cache.retainAudio("late-clear-clip", pcm, pcm.size / 32L, nowMs, expectedGeneration = before.generation))
        check(!cache.hasAudio("late-clear-clip", nowMs))
        note("PCM 代际 ${before.generation} → ${cache.currentGeneration()}，旧原声已释放")
    }
    scenario(54, "清理后原生 seq 0 已释放此前真实聊天 KV", REAL_LOCAL_FASTQA, 1) {
        check(clearWitness.wasChatKv) { "清理前没有已填充的原生聊天 KV" }
        val after = native.hardwareProfile().chatSeq0IsChat
        note("chatSeq0IsChat：清理前 true，清理后 $after")
        check(!after)
    }
    scenario(55, "保留可审计的 session:clear 边界事件", REAL_LOCAL_FASTQA, 1) {
        val boundary = state["clear-boundary"] as EpisodeRecord
        val audit = store.listRecentChatEpisodes().single { it.episodeId == boundary.episodeId }
        check(audit == boundary && audit.triggerEventId == "session:clear" && audit.actionsTaken == listOf("session:clear"))
        check(audit.stepTraces.isEmpty() && audit.userPrompt == "/clear")
        note("SQLite 边界：${audit.episodeId}，${audit.triggerEventId}")
    }
    scenario(56, "清理后的第一轮无法回忆此前的姓名与出差计划") {
        check(store.listSessionTurns().isEmpty() && store.getHandoverBriefing() == null)
        val mark = profile.calls.size
        val fresh = ask("你还知道我叫什么名字，下周要去哪儿出差吗？")
        check(requireNotNull(fresh.contextBreakdown).historyTurnCount == 0)
        val messages = profile.calls.drop(mark).flatMap { it.request.messages }
        check(messages.isNotEmpty() && messages.none { "林默" in it.content || "成都" in it.content })
        val answer = fresh.auditSummary
        check(answer.isNotBlank() && "林默" !in answer && "成都" !in answer) { answer }
        check(Regex("不知|没有|没[有提说]|尚未|还未|不记得|不清楚|不确定|无法|没法|不掌握|告诉我|提供|请问|请补充|叫什么|怎么称呼")
            .containsMatchIn(answer)) { "新会话未如实说明资料不足：$answer" }
        state["fresh-episode"] = fresh.episodeId
    }
    scenario(57, "活动聊天从空页开始，折叠审计历史的数量与先前事件完全一致", REAL_LOCAL_FASTQA, 1) {
        val emptyPage = state["cleared-page"] as ChatEpisodePage
        val boundary = state["clear-boundary"] as EpisodeRecord
        val earlier = clearWitness.beforePage.episodes.map { it.episodeId }
        val history = store.readChatEpisodePage(historyOffset = 0)
        val active = store.readChatEpisodePage()
        check(earlier.isNotEmpty() && emptyPage.episodes.isEmpty() && emptyPage.historyCount == earlier.size)
        check(emptyPage.boundaryId == boundary.episodeId && history.boundaryId == boundary.episodeId)
        check(history.historyCount == earlier.size && history.episodes.map { it.episodeId } == earlier)
        check(active.episodes.map { it.episodeId } == listOf(state["fresh-episode"]) && active.historyCount == earlier.size)
        note("边界后最初 0 条；新聊后 ${active.episodes.size} 条；历史 ${history.historyCount} 条 $earlier")
    }
    scenario(58, "长期确认记忆、明确家规与定时提醒在清理后逐字段保留", REAL_LOCAL_FASTQA, 1) {
        val before = clearWitness
        val memories = store.listMemories(nowMs = nowMs).associateBy { it.memoryId }
        check(before.durable.all { it == memories[it.memoryId] })
        check(store.listScheduledReminders().single { it.reminderId == before.reminder.reminderId } == before.reminder)
        note("保留 ${before.durable.map { it.memoryId }} 与提醒 ${before.reminder.reminderId}")
    }
    val aliases = listOf("/clear", "/reset", "/清空", "/新对话")
    scenario(59, "管理员与成年成员在 App 均可使用清理指令及全部别名", REAL_LOCAL_FASTQA, 1) {
        for (role in listOf(MemberRole.ADMIN, MemberRole.MEMBER)) for (cmd in aliases) {
            store.appendSessionTurn("before-${role.name}-$cmd", nowMs, 5, "住户对话: 稍后出门", "", inputChannel = "TEXT_CHAT")
            val turn = ask(cmd, role)
            check(turn.decision == TurnDecision.ACTED && turn.triggerEventId == "session:clear" && store.listSessionTurns().isEmpty()) {
                "$role $cmd：${turn.actionsTaken}"
            }
            check(store.readChatEpisodePage().boundaryId == turn.episodeId)
        }
    }
    scenario(60, "儿童、访客和环境语音均不能清空会话", REAL_LOCAL_FASTQA, 1) {
        val prior = store.appendSessionTurn("retained-after-denial", nowMs, 6, "住户对话: 周末有安排", "", inputChannel = "TEXT_CHAT")
        val before = store.readChatEpisodePage().boundaryId
        for (cmd in aliases) for (role in MemberRole.entries) for (channel in listOf(ButlerInputChannel.TEXT_CHAT, ButlerInputChannel.AMBIENT_AUDIO)) {
            if (channel == ButlerInputChannel.TEXT_CHAT && role.canApproveIrreversible) continue
            val turn = ask(cmd, role, channel, "study")
            check(turn.decision == TurnDecision.NO_OP && turn.actionsTaken == listOf("RBAC_DENIED:slash:$cmd")) {
                "$role $channel $cmd：${turn.actionsTaken}"
            }
            check(store.listSessionTurns() == listOf(prior) && store.readChatEpisodePage().boundaryId == before)
        }
    }
}

private suspend fun HouseholdScenarioScope.seedClearWitness(): ClearWitness {
    val clock = nowMs
    val dndUntil = clock + 2 * 3_600_000L
    driver.setPropertyDirect("plug_kettle", "power_w", JsonPrimitive(850))
    engine.ingestEvent(PerceptEventInput(eventTimeMs = clock, roomId = "kitchen", modality = Modality.IOT_TELEMETRY,
        salience = Salience.PASSIVE, source = "kettle_meter", summary = "水壶正在加热", payload = buildJsonObject {
            put("device_id", "plug_kettle")
            put("property", "power_w")
            put("value", 850)
        }))
    val kettle = engine.worldSummary().appliances.single { it.deviceId == "plug_kettle" }
    check(kettle.phase == AppliancePhase.RUNNING)
    val physical = "${kettle.deviceName}(plug_kettle)正在加热"
    val observation = ConversationNote(clock, summary = "刚聊了出差")
    val room = RoomSituation("kitchen", occupancyState = "PRESENT", activitySummary = "在聊行李箱",
        updatedAtMs = clock, residentDndUntilMs = dndUntil)
    requireNotNull(harness.updateLivingSituation(harness.activeHomeScopeId(), clock) { board ->
        board.copy(roomSituations = board.roomSituations + ("kitchen" to room), conversationNotes = listOf(observation),
            ongoingTasks = listOf("$physical，林默下周去成都", "聊行李清单"))
    })
    val generation = harness.audioCache.currentGeneration()
    val clipId = "old-session-introduction"
    val pcm = fixtures.pcm("turn1.wav")
    check(harness.audioCache.retainAudio(clipId, pcm, pcm.size / 32L, clock, generation))
    val habit = MemoryEntry("early-riser", MemoryTier.CONFIRMED, content = "家人习惯六点起床", updatedAtMs = clock)
    val rule = habit.copy(memoryId = "night-rule", sourceKind = MemorySourceKind.USER_TOLD, content = "夜里不要主动播报")
    val reminder = ScheduledReminder("tea-time", title = "喝茶", instruction = "泡一壶茶", hour = 15, minute = 30,
        nextTriggerAtMs = clock + 2 * 3_600_000L, createdAtMs = clock, updatedAtMs = clock)
    store.saveMemoryEntriesAtomic(listOf(habit, rule))
    store.saveScheduledReminder(reminder)
    return ClearWitness(dndUntil, physical, clipId, generation, native.hardwareProfile().chatSeq0IsChat,
        listOf(habit, rule), reminder, store.readChatEpisodePage())
}
