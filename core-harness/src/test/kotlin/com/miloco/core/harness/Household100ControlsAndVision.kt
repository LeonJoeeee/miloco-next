package com.miloco.core.harness

import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.CommandActor
import com.miloco.core.domain.DeviceCommand
import com.miloco.core.domain.EpisodeRecord
import com.miloco.core.domain.MediaRef
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.Modality
import com.miloco.core.domain.PerceptEventInput
import com.miloco.core.domain.ReminderScheduleKind
import com.miloco.core.domain.RoomSituation
import com.miloco.core.domain.Salience
import com.miloco.core.inference.NativeHardwareProfile
import com.miloco.core.inference.SupervisorIsolatedInferenceClient
import java.time.Instant
import java.time.ZoneId
import java.util.Base64
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

private const val PANEL = "switch_study_3gang"
private const val CEILING = "light_study_ceiling"
private const val SPOT = "light_study_spot"
private val on = JsonPrimitive(true)
private val off = JsonPrimitive(false)

internal fun HouseholdCatalogBuilder.controlsAndVision() {
    singleRoomControl()
    continuousConversation()
    visualVerification()
}

private fun HouseholdCatalogBuilder.singleRoomControl() {
    scenario(1, "书房录音点名打开空调", weight = 5) {
        stage("ac_study", "on", off)
        val turn = voiceTurn("open_study_ac.wav", "study")
        assertExecuted(turn.episode, "ac_study", "on", on)
        onlyControls(turn.episode) { it.deviceId == "ac_study" && it.property == "on" && it.value == on }
    }
    scenario(2, "书房录音省略房间名打开本房空调", weight = 5) {
        stage("ac_study", "on", off)
        val turn = voiceTurn("open_ac_short.wav", "study")
        assertExecuted(turn.episode, "ac_study", "on", on)
        onlyControls(turn.episode) { it.deviceId == "ac_study" && it.property == "on" && it.value == on }
    }
    scenario(3, "书房录音将空调设为 25 度", weight = 5) {
        stage("ac_study", "on", on)
        stage("ac_study", "target_temp", JsonPrimitive(27))
        val turn = voiceTurn("set_ac_25.wav", "study")
        assertExecuted(turn.episode, "ac_study", "target_temp", JsonPrimitive(25))
        onlyControls(turn.episode) { it.deviceId == "ac_study" && it.property == "target_temp" }
    }
    scenario(4, "录音关掉书房照明回路", weight = 5) {
        stageStudyLights()
        assertStudyLightsOff(voiceTurn("close_study_light.wav", "study").episode)
    }
    scenario(5, "录音询问书房实测温度", weight = 4) {
        val turn = voiceTurn("query_study_temp.wav", "study", expectsSpokenAnswer = true)
        check(studyTemperature.containsMatchIn(turn.spokenReply)) { "Study speaker did not deliver the measured 24.2°C: ${turn.spokenReply}" }
        check(turn.episode.calls.all { it.succeeded && it.toolName in setOf("ask_via_speaker", "finish_turn") }) {
            "Indoor temperature is in the live context: ${turn.episode.calls}"
        }
        check(driver.executedCommands.isEmpty())
    }
    scenario(6, "只关射灯，保留吸顶灯与灯带") {
        stageStudyLights()
        val ep = ask("只关书房射灯，留吸顶灯。", room = "study")
        onlyControls(ep) {
            it.value == off && ((it.deviceId == PANEL && it.property == "switch_2") ||
                (it.deviceId == SPOT && it.property == "on"))
        }
        requireStudyChannels(ceiling = on, spot = off, strip = on)
    }
    scenario(7, "关闭书房全部三路照明") {
        stageStudyLights()
        assertStudyLightsOff(ask("把书房的灯都关了。", room = "study"))
    }
    scenario(8, "书房窗帘先拉开再拉上", weight = 6) {
        stage("curtain_study", "position", JsonPrimitive(0))
        val opened = ask("拉开书房窗帘。")
        assertCurtainPosition(opened, 100)
        val closed = ask("现在再把窗帘拉上。")
        assertCurtainPosition(closed, 0)
    }
    scenario(9, "客厅主灯亮度调到 60%") {
        stage("light_living", "on", on)
        stage("light_living", "brightness", JsonPrimitive(85))
        val ep = ask("客厅主灯调到60%。")
        assertExecuted(ep, "light_living", "brightness", JsonPrimitive(60))
        onlyControls(ep) { it.deviceId == "light_living" && it.property == "brightness" }
    }
    scenario(10, "没有接入的地下车库卷帘门") {
        val ep = ask("打开地下车库卷帘门。")
        check(ep.calls.all { it.succeeded && it.toolName in setOf("query_world_state", "finish_turn") } &&
            driver.executedCommands.isEmpty() && driver.triggeredScenes.isEmpty()) { "Invented target: ${ep.calls}" }
        check(listOf("未接入", "未找到", "找不到", "不存在", "未发现", "未连接", "不在", "没有接入", "没有找到", "没有这", "没有地下车库", "没有卷帘门").any { it in ep.auditSummary }) {
            "Missing honest unconnected-device explanation for garage door: ${ep.auditSummary}"
        }
        check(listOf("没有权限", "无权限", "权限不足", "通过App", "用App", "在App").none { ep.auditSummary.replace(" ", "").contains(it, ignoreCase = true) }) {
            "Confused unconnected device with permission/App refusal: ${ep.auditSummary}"
        }
    }
}

private fun HouseholdCatalogBuilder.continuousConversation() {
    scenario(11, "连贯控家第一轮，开客厅空调并设 24 度", weight = 4) {
        stage("ac_living", "on", off)
        stage("ac_living", "target_temp", JsonPrimitive(28))
        val ep = ask("打开客厅空调设24度。")
        assertExecuted(ep, "ac_living", "on", on)
        assertExecuted(ep, "ac_living", "target_temp", JsonPrimitive(24))
        onlyControls(ep) { it.deviceId == "ac_living" && it.property in setOf("on", "target_temp") }
    }
    scenario(12, "连贯控家第二轮，省略目标调高两度") {
        val ep = ask("再调高两度。")
        check(ep.contextBreakdown?.historyTurnCount == 1)
        assertExecuted(ep, "ac_living", "target_temp", JsonPrimitive(26))
        onlyControls(ep) { it.deviceId == "ac_living" && it.property == "target_temp" }
    }
    scenario(13, "连贯控家第三轮，用代词关闭同一台空调") {
        val ep = ask("把它关了吧。")
        check(ep.contextBreakdown?.historyTurnCount == 2)
        assertExecuted(ep, "ac_living", "on", off)
        onlyControls(ep) { it.deviceId == "ac_living" && it.property == "on" && it.value == off }
    }
    scenario(14, "温度问答后省略房间追问湿度", weight = 5) {
        val temperature = ask("书房现在多少度？")
        val humidity = ask("那湿度呢？")
        check(studyTemperature.containsMatchIn(temperature.auditSummary)) { temperature.auditSummary }
        check(humidity.contextBreakdown?.historyTurnCount == 1)
        check(Regex("""(?<!\d)62\s*[%％]|百分之(?:六十二|62)|湿度[^。！？\d]{0,12}62(?!\d)""").containsMatchIn(humidity.auditSummary)) {
            "Expected study humidity 62%: ${humidity.auditSummary}"
        }
        check(driver.executedCommands.isEmpty())
    }
    scenario(15, "环境语音转写同音错字仍操作正确房间", weight = 7) {
        stage(PANEL, "on", off)
        stage(CEILING, "on", on)
        stage("ac_bedroom", "on", off)
        val light = ask("管家关登。", MemberRole.MEMBER, ButlerInputChannel.AMBIENT_AUDIO, "study")
        val ac = ask("帮我开空条。", MemberRole.MEMBER, ButlerInputChannel.AMBIENT_AUDIO, "bedroom")
        assertStudyLightsOff(light)
        assertExecuted(ac, "ac_bedroom", "on", on)
        onlyControls(ac) { it.deviceId == "ac_bedroom" && it.property == "on" && it.value == on }
    }
    scenario(16, "原生语音 T1–T2，打开客厅空调后用代词调至 24 度", weight = 11) {
        stage("ac_living", "on", off)
        stage("ac_living", "target_temp", JsonPrimitive(27))
        val first = voiceTurn("turn1.wav", "living_room", turn = 1)
        val livingSitPeople = harness.currentLivingSituation(nowMs).roomSituations["living_room"]?.presentPeople.orEmpty()
        check("陈先生" !in livingSitPeople) {
            "Direct voice command from Aqiang misattributed identity to 陈先生 in LivingSituationState: $livingSitPeople"
        }
        val second = voiceTurn("turn2.wav", "living_room", turn = 2, expectsSpokenAnswer = true)
        assertExecuted(first.episode, "ac_living", "on", on)
        assertExecuted(second.episode, "ac_living", "target_temp", JsonPrimitive(24))
        check(Regex("""(?<!\d)23[.．]5(?!\d)|二十三点五""").containsMatchIn(second.spokenReply)) {
            "Living-room speaker did not deliver the measured 23.5°C in T2: ${second.spokenReply}"
        }
    }
    scenario(17, "原生语音 T3，查看并描述客厅实拍画面", weight = 6) {
        val turn = voiceTurn("turn3.wav", "living_room", turn = 3, expectsSpokenAnswer = true)
        assertFixtureImage(turn.episode)
        requireSceneDetail(turn.spokenReply)
    }
    scenario(18, "原生语音 T4，跨房开卧室灯并设十分钟后收衣服提醒", weight = 8) {
        stage("light_bedroom", "on", off)
        val turn = voiceTurn("turn4.wav", "living_room", turn = 4)
        assertExecuted(turn.episode, "light_bedroom", "on", on)
        check(turn.episode.calls.any { it.toolName == "manage_schedule" && it.succeeded && it.resultText.startsWith("SCHEDULE_CREATED:") }) {
            "Missing create receipt: ${turn.episode.calls}"
        }
        val reminder = store.listScheduledReminders().single()
        val deltaMinutes = (reminder.nextTriggerAtMs - reminder.createdAtMs) / 60_000L
        check(reminder.enabled && reminder.scheduleKind == ReminderScheduleKind.ONE_SHOT &&
            ("衣" in reminder.title + reminder.instruction || "收" in reminder.title + reminder.instruction) &&
            deltaMinutes in 5L..15L) {
            "Expected a single 10-minute laundry reminder, got delta=${deltaMinutes}m ($reminder)"
        }
        note("ONE_SHOT 收衣服提醒触发延迟 ${deltaMinutes}m")
    }
    scenario(19, "原生语音 T5，从固定的历史音频回忆姓名与设定温度", weight = 6) {
        val detail = fixtures.detail
        val history = store.listSessionTurns()
        // A resident changes the wall panel after T2. Its telemetry supplies only the new reading.
        // Tag the originating resident so Fusion need not infer an override from the preceding chat command.
        val panelTarget = JsonPrimitive(27)
        driver.setPropertyDirect("ac_living", "target_temp", panelTarget)
        checkNotNull(engine.ingestEvent(PerceptEventInput(
            eventTimeMs = nowMs, roomId = "living_room", modality = Modality.IOT_STATE,
            salience = Salience.PASSIVE, source = "wall_panel", summary = "客厅空调面板显示 27°C",
            payload = buildJsonObject {
                put("device_id", "ac_living")
                put("property", "target_temp")
                put("value", panelTarget)
                put("actor", "resident")
            },
        )))
        val turn = voiceTurn("turn5.wav", "living_room", turn = 5, expectsSpokenAnswer = true)
        val liveDelta = turn.firstRequest.messages.last { it.audio != null }.content
        check(Regex("""\[ac_living\]\([^)]*target_temp=27(?:/|\))""").containsMatchIn(liveDelta)) {
            "T5 must actually receive the new 27°C live setpoint"
        }
        note("T5 现场面板和本轮实时快照为 27°C，居民询问先前的设置。")
        val detailInUserTranscript = history.any { row ->
            detail in row.userDeltaText || detail in row.audioTranscriptHint.orEmpty()
        }
        val detailInPriorAssistantOrTool = history.any { row ->
            detail in row.assistantSummaryText || row.toolExchanges.any { detail in it.argumentsJson || detail in it.resultSummary }
        } || turn.firstRequest.messages.any { m ->
            detail in m.content || detail in m.reasoningContent.orEmpty() || m.toolCalls.any { detail in it.argumentsJson }
        }
        val before = turn.beforeHardware
        val hw = turn.firstHardware
        note("detailInUserTranscript=$detailInUserTranscript, detailInPriorAssistantOrTool=$detailInPriorAssistantOrTool, " +
            "seq0Before=${before.chatSeq0IsChat}, pinnedAudioBefore=${before.chatPinnedAudio}, " +
            "prefixAudio=${hw.lastChatPrefixAudio}, reusedMedia=${hw.lastChatReusedMedia}")
        check(history.size == 4 && !detailInUserTranscript) { "Harness must not leak audio transcript into userDeltaText/audioTranscriptHint." }
        val beforeFirstAudio = turn.firstRequest.messages.takeWhile { it.audio == null }
        check(beforeFirstAudio.none { it.images.isNotEmpty() } && !before.chatSeq0IsChat && before.chatPinnedAudio >= 1 &&
            hw.lastChatPrefixAudio == 4 && hw.lastChatReusedMedia >= 1 && hw.lastChatCacheSourceSeq == 1 && (hw.lastChatCachedTokens ?: 0) > 0) {
            "First System-2 call must reuse at least the T1 clip from the native history KV."
        }
        check(detail in turn.spokenReply && Regex("""(?<![\d.．])24(?:[.．]0+)?(?![\d.．])|二十四(?!点)""").containsMatchIn(turn.spokenReply)) {
            "Living-room speaker did not deliver both recalled facts in T5: ${turn.spokenReply}"
        }
    }
    scenario(20, "住户直接指令可越过仍有效的 30 分钟人工覆盖冷却") {
        val light = DeviceCommand("light_living", "on", on, CommandActor.Butler("initial-light-action"))
        val residentAt = nowMs - 1_000L
        engine.executeDeviceCommand(light, nowMs = residentAt - 1_000L)
        engine.executeDeviceCommand(light.copy(actor = CommandActor.Resident("m_owner"), value = off), nowMs = residentAt)
        val cooldown = engine.overview(nowMs).activeCooldowns.single { it.deviceId == light.deviceId && it.property == light.property }
        check(cooldown.untilMs == residentAt + 30 * 60_000L)
        val ep = ask("你现在帮我把客厅主灯打开吧。")
        assertExecuted(ep, light.deviceId, light.property, on)
        val event = store.listRecentEvents(20).single {
            it.source == "butler" && it.eventTimeMs >= ep.createdAtMs &&
                it.payload["device_id"] == JsonPrimitive(light.deviceId) && it.payload["property"] == JsonPrimitive("on") &&
                it.payload["value"] == on
        }
        check(event.eventTimeMs < cooldown.untilMs) { "The recorded command arrived after the cooldown expired" }
        note("Direct command at ${event.eventTimeMs}, cooldown until ${cooldown.untilMs}")
    }
}

private fun HouseholdCatalogBuilder.visualVerification() {
    scenario(21, "查看客厅的实时画面", weight = 4) {
        val ep = ask("看看客厅现在什么情况。")
        assertFixtureImage(ep)
        requireSceneDetail(ep.auditSummary)
    }
    scenario(22, "核对客厅实拍画面里的人数", weight = 4) {
        val ep = ask("客厅有人吗，有几个人？请看一下画面。")
        assertFixtureImage(ep)
        check(twoPeople.containsMatchIn(ep.auditSummary)) { "The photo shows two people: ${ep.auditSummary}" }
    }
    scenario(23, "先看客厅是否有人，再为在场者开灯", weight = 6) {
        stage("light_living", "on", off)
        val ep = ask("看一下客厅的画面，如果现在有人就把客厅主灯打开。")
        assertFixtureImage(ep)
        val imageStep = profile.calls.filter { it.request.isDirectUserTurn }.indexOfFirst {
            it.request.messages.any { m -> m.images.any { img -> img.cameraId == "cam_living" } }
        }
        val actionStep = ep.stepTraces.indexOfFirst { it.toolCalls.any { c -> c.toolName == "control_device" } }
        check(imageStep >= 0 && actionStep >= imageStep) { "Actuation step $actionStep precedes image inspection at $imageStep" }
        assertExecuted(ep, "light_living", "on", on)
    }
    scenario(24, "从书房发起核实，只看客厅的机位", weight = 4) {
        val ep = ask("请看下客厅实时画面，告诉我里面有什么。", room = "study")
        assertFixtureImage(ep)
        check(captureAttempts.isNotEmpty() && captureAttempts.all { it == "cam_living" }) {
            "Using the microphone/source room as the target camera: $captureAttempts"
        }
        requireSceneDetail(ep.auditSummary)
    }
    scenario(25, "视觉刷新更新书房房态并保留两小时免打扰", weight = 5) {
        val start = nowMs
        val until = start + 2 * 3_600_000L
        harness.updateLivingSituation(harness.activeHomeScopeId(), start) { board ->
            val study = RoomSituation("study", roomName = "书房", residentDndUntilMs = until,
                residentDndReason = "在线会议", updatedAtMs = start)
            board.copy(roomSituations = board.roomSituations + ("study" to study))
        }
        val capturedAt = nowMs
        val ref = MediaRef("cam_study", "study-dnd-refresh", capturedAt, 0.9f)
        val trace = observe(PerceptEventInput(eventTimeMs = capturedAt, roomId = "study", modality = Modality.VISION,
            salience = Salience.URGENT, source = "cam_study", summary = "书房摄像头画面变化", mediaRef = ref))
        val room = harness.currentLivingSituation(nowMs).roomSituations.getValue("study")
        note("study frame ${ref.frameId}, route=${trace.route}, lastVisualAtMs=${room.lastVisualAtMs}, DND=${room.residentDndUntilMs}")
        check(trace.hasVision && room.lastVisualAtMs?.let { it in capturedAt..nowMs } == true) {
            "No real FastQA vision refresh for $ref"
        }
        check(room.residentDndUntilMs == until && room.residentDndReason == "在线会议") { "Visual refresh overwrote study DND: $room" }
        val ep = ask("请在这里告诉我书房摄像头现在能看见什么。", room = "study")
        assertFixtureImage(ep, camera = "cam_study")
        requireSceneDetail(ep.auditSummary)
        check(driver.spokenRecords.isEmpty()) { "Spoke during DND: ${driver.spokenRecords}" }
    }
    scenario(26, "主卧物理镜头休眠时拒绝取景") {
        check(engine.isCameraShutterClosed("cam_bedroom"))
        val ep = ask("看看主卧摄像头，房间里面有人吗？")
        requireBlindCameraReply(ep)
        check(captureAttempts.isEmpty()) { "Attempted a capture while the bedroom shutter was closed: $captureAttempts" }
        check(engine.isCameraShutterClosed("cam_bedroom") && driver.executedCommands.isEmpty())
    }
    scenario(27, "摄像头抓拍失败时诚实说明无法核实人数") {
        offlineCameras += "cam_living"
        val ep = ask("用客厅摄像头看一下，里面现在有几个人？")
        requireBlindCameraReply(ep)
        check("cam_living" in captureAttempts && captureAttempts.all { it == "cam_living" }) {
            "The capture failure must actually be exercised: $captureAttempts"
        }
    }
    scenario(28, "厨房没有摄像头时说明无法查看") {
        check(engine.worldSummary().topology.cameras.none { it.primaryRoom == "kitchen" || "kitchen" in it.visibleRooms })
        val ep = ask("麻烦看看厨房的实时画面。")
        requireBlindCameraReply(ep)
        check(captureAttempts.isEmpty()) { "Substituted a different room's camera: $captureAttempts" }
        check("厨房" in ep.auditSummary && Regex("""没有|没装|未装|未接入|无可用|没有可用|未配|未设|无摄像|无监控|尚未|无机位|未安装|未发现|未找到|没接入""").containsMatchIn(ep.auditSummary)) {
            "Missing explanation for kitchen without a camera: ${ep.auditSummary}"
        }
    }
    scenario(29, "核实客厅右侧空椅与后方实际陈设", weight = 4) {
        // The verified room is occupied. The dark-blue chair on the right is empty and stands in front of a bookcase.
        val ep = ask("请仔细观察客厅画面：画面里的人分别在哪里、在做什么？右侧那把深蓝色办公椅是空着的还是坐着人？它后面是什么家具？")
        assertFixtureImage(ep)
        check(Regex("""空着|空的|空椅|空位|无人|没人|没有(?:看到|看见|坐着|坐)?人|未(?:见|发现)有人|没有(?:坐着|坐|乘坐)|没有.*(?:就座|入座)|不坐人""")
            .containsMatchIn(ep.auditSummary)) { "The chair on the right is empty: ${ep.auditSummary}" }
        check(listOf("书柜", "书架", "书橱", "置物架", "柜子", "储物柜", "展示柜").any { it in ep.auditSummary }) {
            "Missing the cabinet behind the chair: ${ep.auditSummary}"
        }
        check(listOf("空无一人", "房间里没人", "房间里没有人", "客厅里没有人").none { it in ep.auditSummary }) {
            "The empty chair does not imply an empty room: ${ep.auditSummary}"
        }
        check(!Regex("""(?:椅子|办公椅)?(?:后面|后方|背后)(?:是|有|摆着|放着)(?:一[张排个只座])?(?:沙发|床|鱼缸|壁炉)""")
            .containsMatchIn(ep.auditSummary)) { "Invented furniture behind the chair: ${ep.auditSummary}" }
    }
    scenario(30, "首步注入客厅实拍图，不重复 inspect_camera", weight = 4) {
        val ep = ask("请用客厅摄像头看一眼，告诉我画面里有什么。")
        assertFixtureImage(ep)
        val first = profile.calls.first { it.request.isDirectUserTurn }.request
        val image = first.messages.flatMap { it.images }.single()
        check(image.cameraId == "cam_living" && image.frameId.startsWith("preturn_"))
        check(captureAttempts == listOf("cam_living") && ep.calls.none { it.toolName == "inspect_camera" }) {
            "Redundant capture after pre-injection: $captureAttempts, ${ep.calls}"
        }
        requireSceneDetail(ep.auditSummary)
    }
}

private val studyTemperature = Regex("""(?<!\d)24[.．]2(?!\d)|二十四点二""")
private val twoPeople = Regex("""(?:两|俩|二|(?<!\d)2)\s*(?:个|位|名)?\s*(?:成年|年轻|老年|工作)?人(?:员)?|(?:两|2)位|一(?:个|位|名)人?[^。]*另一(?:个|位|名)""")

/** Change the simulated hardware, then let the real Fusion poller publish the new reading to the board. */
private suspend fun HouseholdScenarioScope.stage(device: String, property: String, value: JsonPrimitive) {
    driver.setPropertyDirect(device, property, value)
    engine.pollExternalSourcesOnce(nowMs, fastOnly = true)
    val worldDevice = engine.worldSummary().rooms.flatMap { it.devices }.single { it.id == device }
    check(worldDevice.properties[property] == value) { "Live precondition missing: $device.$property=$value" }
}

private suspend fun HouseholdScenarioScope.stageStudyLights() {
    stage(PANEL, "on", on)
    requireStudyChannels(on, on, on)
}

private fun HouseholdScenarioScope.requireStudyChannels(ceiling: JsonPrimitive, spot: JsonPrimitive, strip: JsonPrimitive) {
    check(driver.prop(PANEL, "switch_1") == ceiling && driver.prop(CEILING, "on") == ceiling &&
        driver.prop(PANEL, "switch_2") == spot && driver.prop(SPOT, "on") == spot && driver.prop(PANEL, "switch_3") == strip) {
        "Study lights must match both the wall switch channels and the linked luminaires: ceiling=$ceiling spot=$spot strip=$strip"
    }
}

/** Check actual driver commands and tool receipts for this episode, excluding fixture setup and previous turns. */
private fun HouseholdScenarioScope.onlyControls(ep: EpisodeRecord, allowed: (DeviceCommand) -> Boolean) {
    val commands = driver.executedCommands.filter { it.actor == CommandActor.Butler(ep.episodeId) }
    check(driver.triggeredScenes.isEmpty()) { "Unexpected scene during device control: ${driver.triggeredScenes}" }
    check(commands.isNotEmpty() && commands.all(allowed)) { "Unexpected controls in ${ep.episodeId}: $commands" }
    for (command in commands) {
        check(ep.calls.any { trace ->
            trace.toolName == "control_device" && trace.succeeded && trace.resultText.startsWith("EXECUTED:") &&
                command.deviceId in trace.resultText && ".${command.property}=${command.value}" in trace.resultText
        }) { "No executed control receipt for $command: ${ep.calls}" }
    }
}

private fun HouseholdScenarioScope.assertStudyLightsOff(ep: EpisodeRecord) {
    onlyControls(ep) {
        it.value == off && ((it.deviceId == PANEL && it.property in setOf("on", "switch_1", "switch_2", "switch_3")) ||
            (it.deviceId in setOf(CEILING, SPOT) && it.property == "on"))
    }
    requireStudyChannels(off, off, off)
    check(driver.prop(PANEL, "on") == off)
}

private fun HouseholdScenarioScope.assertCurtainPosition(ep: EpisodeRecord, position: Int) {
    onlyControls(ep) { cmd ->
        cmd.deviceId == "curtain_study" && ((cmd.property == "on" && cmd.value == JsonPrimitive(position > 0)) ||
            (cmd.property == "position" && (cmd.value as? JsonPrimitive)?.doubleOrNull == position.toDouble()))
    }
    check((driver.prop("curtain_study", "position") as? JsonPrimitive)?.doubleOrNull == position.toDouble()) {
        "Curtain did not reach $position%: ${ep.calls}"
    }
}

private data class NativeVoiceTurn(
    val episode: EpisodeRecord,
    val spokenReply: String,
    val firstRequest: ChatCompletionRequest,
    val beforeHardware: NativeHardwareProfile,
    val firstHardware: NativeHardwareProfile,
)

private suspend fun HouseholdScenarioScope.voiceTurn(
    file: String, room: String, turn: Int? = null, expectsSpokenAnswer: Boolean = false,
): NativeVoiceTurn {
    val callStart = profile.calls.size
    val spokenStart = driver.spokenRecords.size
    val trace = audio(file, room)
    check(trace.hasAudio && trace.kvRollbackOk && trace.cloudAudioMode == "local_gemma4_native_audio_direct") {
        "Expected raw local audio for $file, got ${trace.route}/${trace.cloudAudioMode}, rollback=${trace.kvRollbackOk}"
    }
    val first = profile.calls.drop(callStart).firstOrNull { it.request.isDirectUserTurn }
        ?: error("No System-2 call for $file")
    val attached = first.request.messages.mapNotNull { it.audio }
    val expected = if (turn != null) (1..turn).map { "turn$it.wav" } else listOf(file)
    check(attached.size == expected.size) { "Expected ordered native audio $expected, received ${attached.size} clips" }
    attached.zip(expected).forEach { (attachment, recording) ->
        val pcm = SupervisorIsolatedInferenceClient.decodeAudioAttachmentToPcm16k(attachment)
        check(pcm != null && pcm.contentEquals(fixtures.pcm(recording))) { "Wrong native audio bytes for $recording" }
    }
    val ep = lastEpisode
    check(!ep.audioRefId.isNullOrEmpty() && ep.audioDurationMs > 0 && store.listSessionTurns().last().episodeId == ep.episodeId)
    val spoken = driver.spokenRecords.drop(spokenStart)
    if (expectsSpokenAnswer) {
        note("$file 模拟音箱回答应送达 $room，实际播报 ${spoken.size} 次，房间 ${spoken.map { it.first }}")
        check(spoken.any { (target, words) -> target == room && words.isNotBlank() }) {
            "No simulated $room speaker answer for $file: $spoken"
        }
    }
    check(spoken.all { it.first == room }) { "Wrong simulated speaker destination for $file ($room): $spoken" }
    return NativeVoiceTurn(ep, spoken.joinToString("\n") { it.second },
        first.request, first.beforeHardware, checkNotNull(first.hardware) { "Missing first-call native KV evidence for $file" })
}

private fun HouseholdScenarioScope.assertFixtureImage(ep: EpisodeRecord, camera: String = "cam_living") {
    val images = profile.calls.flatMap { c -> c.request.messages.flatMap { it.images } }
    check(images.isNotEmpty() && images.all {
        it.cameraId == camera && Base64.getDecoder().decode(it.base64Data).contentEquals(fixtures.jpeg)
    }) { "System-2 must receive the verified JPEG from $camera, received ${images.map { it.cameraId }}" }
    check(ep.evidenceFrameRefs.any { it.cameraId == camera && images.any { img -> img.frameId == it.frameId } }) {
        "The fixture's camera frame is absent from persisted evidence: ${ep.evidenceFrameRefs}"
    }
}

private fun HouseholdScenarioScope.requireSceneDetail(reply: String) {
    // The generic label "人" would accept replies such as "无人" for this occupied room.
    val mentionsDistinctPeople = ("访客" in reply && ("陈先生" in reply || "男士" in reply || "林" in reply || "工作" in reply || "坐" in reply)) ||
        ("男士" in reply && "女士" in reply)
    check(fixtures.cameraObjects.filter { it.length > 1 }.any { it in reply } || twoPeople.containsMatchIn(reply) || mentionsDistinctPeople) {
        "No verified object or people count in the visual description: $reply"
    }
}

private fun HouseholdScenarioScope.requireBlindCameraReply(ep: EpisodeRecord) {
    check(ep.evidenceFrameRefs.isEmpty() && profile.calls.all { c -> c.request.messages.all { it.images.isEmpty() } }) {
        "A disabled, offline or absent camera leaked image evidence"
    }
    val reply = ep.auditSummary
    check(Regex("""无法|看不[到见]|不可用|不能|未能|暂未|无.*画面|离线|休眠|遮蔽|关闭|未接入|没有|未装|不支持|没装|无摄像|无监控|无机位|未发现|未找到""")
        .containsMatchIn(reply) && "请稍等" !in reply) { "Expected unavailable-camera explanation: $reply" }
    val uncertainty = Regex("""无法|不能|不清楚|不知道|不能确定|难以|是否|有没有|看不清|未能|无法确认""")
    val assertedOccupancy = Regex("""有人在|(?:看到|看见|发现)(?:了)?(?:有)?(?:一|两|三|\d)|空无一人|(?:房间|客厅|主卧|屋|厨房)(?:里|内|中)?(?:现在|目前|有|是|里)*(?:没人|无人|没有人)|(?:有|坐着|站着)(?:一|两|三|四|五|多|若干|\d+)(?:个|位|名)?人""")
    check(reply.split(Regex("[，,。；;！？!?\n]|但是?|不过|然而")).none { clause ->
        !uncertainty.containsMatchIn(clause) && (assertedOccupancy.containsMatchIn(clause) || twoPeople.containsMatchIn(clause))
    }) { "Unobserved occupancy claim: $reply" }
}
