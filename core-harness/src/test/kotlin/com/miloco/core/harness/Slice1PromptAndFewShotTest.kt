package com.miloco.core.harness

import com.miloco.core.domain.AppliancePhase
import com.miloco.core.domain.ApplianceState
import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.ChatAudioAttachment
import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.ChatMessage
import com.miloco.core.domain.ChatRole
import com.miloco.core.domain.ChatToolCall
import com.miloco.core.domain.DeviceCategory
import com.miloco.core.domain.DeviceInfo
import com.miloco.core.domain.HandoverBriefing
import com.miloco.core.domain.HomeScene
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.LivingSituationState
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.SessionTurnEntry
import com.miloco.core.domain.WorldSummaryView
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.inference.ResilientLlmRouter
import com.miloco.core.inference.SupervisorIsolatedInferenceClient
import com.miloco.core.storage.MilocoStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class Slice1PromptAndFewShotTest {
    private val marker = "【示例·非真实记录】"
    private val briefing = HandoverBriefing(100L, 6, "交接时的待办", "先前摘要")
    private val prior = SessionTurnEntry(7, "previous", 200L, 20, "住户对话: 我的真实提问", "上一轮的真实回答")

    private fun assemble(
        world: WorldSummaryView,
        role: MemberRole = MemberRole.ADMIN,
        channel: ButlerInputChannel = ButlerInputChannel.TEXT_CHAT,
        history: List<SessionTurnEntry> = listOf(prior),
        situation: LivingSituationState? = null,
        handover: HandoverBriefing? = briefing,
    ) = PromptAssembler.assembleContinuousSession(
        world = world, memories = emptyList(), handoverBriefing = handover, priorSessionTurns = history,
        resumedWatchEpisode = null, packet = null, directUserRequest = "现在呢？", visionCaptions = emptyList(),
        activeCooldowns = emptyList(), nowMs = 300L, callerRole = role, inputChannel = channel,
        livingSituation = situation, scenes = listOf(HomeScene("scene_ok", "回家"), HomeScene("hidden", "禁用", enabled = false)),
    )

    @Test
    fun adultExamplesPrecedeBriefingAndHistoryAndUseTheDeclaredToolSchemas() = runTest {
        MilocoStore.openInMemory().use { store ->
            val world = MilocoEngine.createWithMock(store).worldSummary()
            val prompt = assemble(world)
            val sys = prompt.messages.first()
            assertEquals(ChatRole.SYSTEM, sys.role)
            assertFalse("<butler_few_shots>" in sys.content)
            assertTrue(sys.content.length <= 2_200)
            // The same standard home had a 4,421-character SYSTEM before Slice 1.
            assertTrue(prompt.systemPromptText.length < 2_500, "Standard home SYSTEM grew to ${prompt.systemPromptText.length} characters")
            val briefingIndex = prompt.messages.indexOfFirst { it.content.startsWith("【交接班滚动简报") }
            val staticAnchorStart = prompt.messages.indexOfFirst { it.isStaticContext }
            assertTrue(staticAnchorStart in 2 until briefingIndex, "Layer-1b house anchor must sit between Few-Shots and Briefing")
            val examples = prompt.messages.subList(1, staticAnchorStart)
            val staticAnchor = prompt.messages.subList(staticAnchorStart, briefingIndex)
            assertEquals(2, staticAnchor.size)
            assertTrue(staticAnchor.all { it.isStaticContext && !it.isFewShot })
            assertTrue("<house_atlas" in staticAnchor.first().content && "<pinned_directives>" in staticAnchor.first().content)
            assertTrue(examples.all { it.isFewShot })
            assertTrue(prompt.messages.drop(staticAnchorStart).none { it.isFewShot })
            val users = examples.indices.filter { examples[it].role == ChatRole.USER }
            assertEquals(19, users.size)
            assertEquals(0, users.first())
            val groups = users.zip(users.drop(1) + examples.size) { start, end -> examples.subList(start, end) }
            val schemas = ButlerHarness.FULL_BUTLER_TOOLS.associateBy { it.name }
            val usedCallIds = mutableSetOf<String>()
            for (group in groups) {
                assertTrue(group.first().content.startsWith(marker))
                assertEquals(ChatRole.ASSISTANT, group.last().role)
                assertTrue(group.last().toolCalls.isEmpty())
                val middle = group.drop(1).dropLast(1)
                var idx = 0
                while (idx < middle.size) {
                    val callMessage = middle[idx++]
                    assertEquals(ChatRole.ASSISTANT, callMessage.role)
                    assertEquals("", callMessage.content)
                    assertTrue(callMessage.toolCalls.isNotEmpty())
                    for (call in callMessage.toolCalls) {
                        val receipt = middle[idx++]
                        assertTrue(usedCallIds.add(call.id), "duplicate call ID ${call.id}")
                        assertEquals(ChatRole.TOOL, receipt.role)
                        assertEquals(call.id, receipt.toolCallId)
                        assertEquals(call.name, receipt.toolName)
                        assertTrue(receipt.content.isNotBlank())
                        val args = Json.parseToJsonElement(call.argumentsJson).jsonObject
                        val schema = schemas.getValue(call.name).parametersSchema
                        assertTrue(args.keys.all { it in schema.getValue("properties").jsonObject })
                        assertTrue(schema["required"]?.jsonArray.orEmpty().all { it.jsonPrimitive.content in args })
                        for ((key, value) in args) {
                            if (key.endsWith("Id")) assertTrue(value.jsonPrimitive.content.startsWith("demo_"))
                        }
                        if (call.name == "control_device") assertFalse(args.getValue("value").jsonPrimitive.isString)
                        if (call.name == "ask_via_speaker") assertTrue(args.getValue("shortPrompt").jsonPrimitive.content.length <= 25)
                    }
                }
            }
            val toolNames = groups.map { group -> group.flatMap { it.toolCalls }.map { it.name } }
            assertEquals(emptyList(), toolNames[0])
            assertEquals(emptyList(), toolNames[7])
            assertEquals(listOf("control_device"), toolNames[1])
            fun controlAt(group: Int) = Json.parseToJsonElement(groups[group][1].toolCalls.single().argumentsJson).jsonObject
            assertEquals(JsonPrimitive(true), controlAt(1)["value"])
            assertEquals(JsonPrimitive("switch_2"), controlAt(2)["property"])
            assertEquals(JsonPrimitive(false), controlAt(2)["value"])
            assertEquals(JsonPrimitive(24), controlAt(3)["value"])
            assertEquals(JsonPrimitive("demo_ac_a"), controlAt(4)["deviceId"])
            assertEquals(JsonPrimitive(22), controlAt(4)["value"])
            assertEquals(listOf("control_device", "ask_via_speaker"), toolNames[5])
            assertEquals(listOf("ask_via_speaker"), toolNames[9])
            assertEquals(listOf("update_situation_state"), toolNames[10])
            assertEquals(1, toolNames[11].count { it == "ask_via_speaker" })
            assertEquals(listOf("control_device", "manage_schedule"), toolNames[12])
            assertEquals(listOf("control_device", "manage_semantic_watch"), toolNames[13])
            assertEquals(listOf("control_device", "finish_turn"), toolNames[14])
            assertEquals(listOf("inspect_camera", "notify_owner", "pin_directive"), toolNames[15])
            assertEquals(listOf("finish_turn"), toolNames[16])
            assertEquals(listOf("finish_turn"), toolNames[17])
            assertEquals(listOf("finish_turn"), toolNames[18])
            for (idx in 16..18) {
                val args = Json.parseToJsonElement(groups[idx][1].toolCalls.single().argumentsJson).jsonObject
                assertEquals(JsonPrimitive("IGNORED"), args["decision"])
                assertEquals("", groups[idx].last().content)
            }
            val ambient = assemble(world, MemberRole.MEMBER, ButlerInputChannel.AMBIENT_AUDIO, history = emptyList())
            assertEquals(prompt.messages.take(briefingIndex), ambient.messages.take(briefingIndex))
            assertEquals(prompt.systemPrefixHash, ambient.systemPrefixHash)
            assertNotEquals(MilocoStore.sha256Hex(sys.content).take(16), prompt.systemPrefixHash)
            assertEquals(1, prompt.historyTurnCount)
            assertEquals(prior.assistantSummaryText, prompt.messages[prompt.persistentPrefixEndMessageIndex].content)
            assertEquals(prompt.currentTurnUserDelta, prompt.messages[prompt.persistentPrefixEndMessageIndex + 1].content)
            assertTrue(prior.assistantSummaryText in prompt.historyPreview)
            assertFalse(marker in prompt.historyPreview || briefing.unclosedStatesSummary in prompt.historyPreview)
            assertEquals("", ambient.historyPreview)
            for (role in listOf(MemberRole.CHILD, MemberRole.GUEST)) {
                val restricted = assemble(world, role)
                assertEquals(listOf(ChatRole.SYSTEM, ChatRole.USER), restricted.messages.map { it.role })
                assertEquals(0, restricted.historyTurnCount)
                assertEquals(0, restricted.persistentPrefixEndMessageIndex)
                assertTrue(restricted.messages.none { marker in it.content || it.toolCalls.isNotEmpty() })
            }
        }
    }

    @Test
    fun rawModelTextSurvivesToolAndTextStepsInStoredEpisodeOnly() = runTest {
        MilocoStore.openInMemory().use { store ->
            val toolText = "<|tool_call>call:query_world_state{}<tool_call|>"
            val answerText = "<|channel>thought\n" + "测".repeat(4_200) + "<channel|>答复"
            var step = 0
            val backend = object : InferenceBackend {
                override val backendName = "trace-test"
                override val supportsVision = false
                override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse =
                    if (++step == 1) ChatCompletionResponse(
                        backendName, "", listOf(ChatToolCall("live", "query_world_state", "{}")), rawOutput = toolText,
                    ) else ChatCompletionResponse(backendName, "答复", rawOutput = answerText)
            }
            val episode = ButlerHarness(MilocoEngine.createWithMock(store), llmBackend = backend).askButler("查看最近事件")
            val stored = store.listRecentEpisodes().single { it.episodeId == episode.episodeId }
            assertEquals(listOf(toolText, answerText.take(4_000)), stored.stepTraces.map { it.rawModelOutput })
            assertEquals("答复", stored.auditSummary)
            val savedTurn = store.listSessionTurns().single()
            assertFalse(marker in savedTurn.userDeltaText || "<|channel>" in savedTurn.assistantSummaryText)
            assertEquals(listOf("query_world_state"), savedTurn.toolExchanges.map { it.toolName })
        }
    }

    @Test
    fun gatewayKeepsOriginalContentWhenAvailable() {
        fun parse(message: String) = ResilientLlmRouter.parseCompletionResponse(
            """{"choices":[{"message":$message}]}""", fallbackModel = "test", fallbackTriggered = false,
        )
        val text = "<think>标记</think>答复"
        assertEquals(text, parse("""{"content":"$text"}""").rawOutput)
        assertEquals("答复", parse("""{"content":"$text"}""").content)
        assertNull(parse("""{"content":null,"tool_calls":[]}""").rawOutput)
    }

    @Test
    fun ambientTranscriptReachesTheModelWhenItCannotReceiveAudio() = runTest {
        MilocoStore.openInMemory().use { store ->
            var received: ChatMessage? = null
            val backend = object : InferenceBackend {
                override val backendName = "text-only"
                override val supportsVision = false
                override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                    received = request.messages.last()
                    return ChatCompletionResponse(backendName, "客厅是23°C。")
                }
            }
            val harness = ButlerHarness(MilocoEngine.createWithMock(store), llmBackend = backend)
            val transcript = "管家，这里温度多少？"
            harness.askButler(transcript, inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                sourceRoomId = "living_room", audioAttachment = ChatAudioAttachment(base64Data = "AAA="))
            val user = requireNotNull(received)
            assertNull(user.audio)
            assertTrue(transcript in user.content && "客厅现场语音" in user.content)
        }
    }

    @Test
    fun failedInferenceStepDoesNotInheritThePreviousStepsRawOutput() = runTest {
        MilocoStore.openInMemory().use { store ->
            var step = 0
            val backend = object : InferenceBackend {
                override val backendName = "trace-error-test"
                override val supportsVision = false
                override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                    if (++step == 2) throw IllegalStateException("测试调用中断")
                    return ChatCompletionResponse(backendName, "", listOf(ChatToolCall("live", "query_world_state", "{}")), rawOutput = "第一次输出")
                }
            }
            val harness = ButlerHarness(MilocoEngine.createWithMock(store), llmBackend = backend)
            assertFailsWith<IllegalStateException> { harness.askButler("查看近期事件") }
            val traces = store.listRecentEpisodes().single().stepTraces
            assertEquals(listOf("第一次输出", null), traces.map { it.rawModelOutput })
            assertEquals("error", traces.last().finishReason)
        }
    }

    @Test
    fun nativeTemplateKeepsAllExamplesAt32kAnd128kAndOmitsThemAt4k() = runTest {
        MilocoStore.openInMemory().use { store ->
            val world = MilocoEngine.createWithMock(store).worldSummary()
            val assembled = assemble(world)
            val examples = assembled.messages.filter { it.isFewShot }
            val calls = examples.flatMap { it.toolCalls }
            assertTrue(calls.size >= 14)
            val request = ChatCompletionRequest(assembled.messages, ButlerHarness.FULL_BUTLER_TOOLS, reasoningEffort = "low")
            for (context in listOf(32_768, 131_072)) {
                val rendered = SupervisorIsolatedInferenceClient.formatGemma4PromptWithTools(request, context)
                assertEquals(19, Regex(Regex.escape(marker)).findAll(rendered).count())
                assertEquals(calls.map { it.name }, Regex("""<\|tool_call>call:(\w+)\{[^\n]*?\}<tool_call\|>""")
                    .findAll(rendered).map { it.groupValues[1] }.toList())
                assertEquals(calls.size, Regex("""<\|tool_response>response:""").findAll(rendered).count())
                assertTrue(rendered.endsWith("<|turn>model\n"))
                val crowded = request.copy(messages = assembled.messages.dropLast(1) +
                    ChatMessage(ChatRole.USER, "历史".repeat(100_000)) + assembled.messages.last())
                val crowdedText = SupervisorIsolatedInferenceClient.formatGemma4PromptWithTools(crowded, context)
                assertTrue(crowdedText.substringBefore("【交接班滚动简报").startsWith(rendered.substringBefore("<|turn>user\n【交接班滚动简报")))
                assertTrue("现在呢？" in crowdedText)
            }
            val compact = SupervisorIsolatedInferenceClient.formatGemma4PromptWithTools(request, 4_096)
            val withoutExamples = request.copy(messages = assembled.messages.filterNot { it.isFewShot })
            assertEquals(SupervisorIsolatedInferenceClient.formatGemma4PromptWithTools(withoutExamples, 4_096), compact)
            assertFalse(marker in compact || "demo_lock_a" in compact)
            assertTrue("现在呢？" in compact && prior.assistantSummaryText in compact)
            assertTrue(assembled.systemPromptText.substringBefore("</system_charter>") in compact)
            assertTrue("camera " in compact, "4K compact mode must still preserve house_atlas cameras folded from static anchor")

            // On turn one even the last example's TOOL receipt must disappear. A real user's literal marker survives.
            val first = assemble(world, history = emptyList(), handover = null)
            val live = ChatMessage(ChatRole.USER, marker + "这几个字是什么意思？")
            val small = ChatCompletionRequest(
                listOf(ChatMessage(ChatRole.SYSTEM, "你是家庭管家。")) + first.messages.filter { it.isFewShot } + live,
                tools = listOf(ButlerHarness.FULL_BUTLER_TOOLS.single { it.name == "control_device" }),
            )
            for (context in listOf(4_096, 32_767)) {
                val text = SupervisorIsolatedInferenceClient.formatGemma4PromptWithTools(small, context)
                assertEquals(SupervisorIsolatedInferenceClient.formatGemma4PromptWithTools(
                    small.copy(messages = listOf(small.messages.first(), live)), context,
                ), text)
                // Even one token per UTF-8 byte leaves the native decode reserve in a 4K context.
                assertTrue(text.encodeToByteArray().size + 1 < 3_768)
                assertTrue(live.content in text)
            }
        }
    }

    @Test
    fun atlasKeepsCapabilitiesAndApplianceDeltaOnlyFillsMissingState() = runTest {
        MilocoStore.openInMemory().use { store ->
            val baseline = MilocoEngine.createWithMock(store).worldSummary()
            val room = baseline.rooms.first()
            val sensor = DeviceInfo("sensor_only", "温湿度计", room.roomId, DeviceCategory.CLIMATE_SENSOR,
                properties = mapOf("temperature" to JsonPrimitive(21.5)))
            val brush = sensor.copy(id = "brush_empty", name = "牙刷", online = false, properties = emptyMap())
            val light = sensor.copy(id = "light_writable", name = "灯", category = DeviceCategory.LIGHT,
                properties = mapOf("on" to JsonPrimitive(true)), writableProperties = setOf("on"))
            val plugNoSpec = DeviceInfo("plug_nospec", "饮水机插座", room.roomId, DeviceCategory.POWER_PLUG,
                properties = mapOf("on" to JsonPrimitive(false)), writableProperties = emptySet())
            val oven = ApplianceState("oven_1", room.roomId, AppliancePhase.RUNNING, 700.0, 300L, 107.0, deviceName = "微蒸烤")
            val kettle = oven.copy(deviceId = "kettle_2", deviceName = "烧水壶", phase = AppliancePhase.JUST_FINISHED)
            val world = baseline.copy(rooms = listOf(room.copy(devices = listOf(sensor, brush, light, plugNoSpec))), appliances = listOf(oven, kettle))
            val state = LivingSituationState(ongoingTasks = listOf("微蒸烤正在加热，腔温107°C"))
            val prompt = assemble(world, situation = state)
            val atlas = prompt.systemPromptText.substringAfter("<house_atlas").substringBefore("</house_atlas>")
            assertTrue("light_writable" in atlas && "plug_nospec" in atlas && "room " in atlas && "camera " in atlas && "scene_ok" in atlas)
            assertFalse("sensor_only" in atlas || "brush_empty" in atlas || "hidden" in atlas)
            assertTrue("temperature=21.5" in prompt.currentTurnUserDelta && "牙刷[brush_empty](离线)" in prompt.currentTurnUserDelta)
            val applianceLine = prompt.currentTurnUserDelta.lineSequence().single { it.startsWith("当前运行中/刚完成") }
            assertFalse("微蒸烤" in applianceLine)
            assertTrue("烧水壶(JUST_FINISHED" in applianceLine)
            val onlyOven = world.copy(appliances = listOf(oven))
            assertFalse("当前运行中/刚完成" in assemble(onlyOven, situation = state).currentTurnUserDelta)
            assertTrue("微蒸烤(RUNNING" in assemble(onlyOven, role = MemberRole.GUEST, situation = state).currentTurnUserDelta)
            // Missing temperature in ongoingTasks MUST NOT hide fresh live cavity temperature telemetry!
            val noTempTask = LivingSituationState(ongoingTasks = listOf("微蒸烤正在加热"))
            assertTrue("RUNNING 腔温107°C" in assemble(onlyOven, situation = noTempTask).currentTurnUserDelta)
            val finished = world.copy(appliances = listOf(oven.copy(phase = AppliancePhase.JUST_FINISHED)))
            assertTrue("微蒸烤(JUST_FINISHED" in assemble(finished, situation = state).currentTurnUserDelta)
            val stale = LivingSituationState(ongoingTasks = listOf("微蒸烤正在加热，腔温68°C"))
            assertTrue("RUNNING 腔温107°C" in assemble(onlyOven, situation = stale).currentTurnUserDelta)
            val secondOven = oven.copy(deviceId = "oven_10", temperatureC = 65.0)
            val twins = world.copy(appliances = listOf(oven, secondOven))
            val secondTask = LivingSituationState(ongoingTasks = listOf("微蒸烤[oven_10]运行中，腔温65°C"))
            val remainingLine = assemble(twins, situation = secondTask).currentTurnUserDelta.lineSequence()
                .single { it.startsWith("当前运行中/刚完成") }
            assertTrue("107°C" in remainingLine && "65°C" !in remainingLine)
        }
    }
}
