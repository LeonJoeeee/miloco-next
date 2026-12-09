package com.miloco.core.harness

import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.ChatRole
import com.miloco.core.domain.ChatToolCall
import com.miloco.core.domain.HandoverBriefing
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.SessionToolExchange
import com.miloco.core.domain.SessionTurnEntry
import com.miloco.core.domain.SpeakerSpeakResult
import com.miloco.core.domain.TokenUsage
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.storage.MilocoStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class HarnessChannelRegressionTest {
    @Test
    fun appCanAskForAnIndirectSpeakerAnnouncement() = runTest {
        val store = MilocoStore.openInMemory()
        try {
            val engine = MilocoEngine.createWithMock(store)
            val spoken = mutableListOf<Pair<String, String>>()
            val harness = ButlerHarness(
                engine = engine,
                llmBackend = backend { request ->
                    if (request.messages.last().role == ChatRole.TOOL) reply("我已经叫他下来吃饭了。")
                    else tool("ask_via_speaker", """{"roomId":"bedroom","shortPrompt":"下来吃饭啦。"}""")
                },
                voiceReplySpeakerHandler = { room, text ->
                    spoken.add(room to text)
                    SpeakerSpeakResult(spoken = true, actualRoomId = room)
                },
            )

            harness.askButler("叫楼下儿子下来吃饭", callerRole = MemberRole.ADMIN)
            assertEquals(listOf("bedroom" to "下来吃饭啦。"), spoken)
        } finally {
            store.close()
        }
    }

    @Test
    fun ambientLockDenialDoesNotReplayAppApprovalAndKeepsOtherAppExchanges() = runTest {
        val store = MilocoStore.openInMemory()
        try {
            val engine = MilocoEngine.createWithMock(store)
            val requests = mutableListOf<ChatCompletionRequest>()
            val appInstructions = "请在手机 App 的安全核身卡片上确认。"
            val spoken = mutableListOf<String>()
            val harness = ButlerHarness(
                engine = engine,
                llmBackend = backend { request ->
                    requests.add(request)
                    when {
                        request.messages.last().role == ChatRole.USER ->
                            tool("control_device", """{"deviceId":"lock_front","property":"locked","value":false}""")
                        request.messages.last().content.startsWith("QUEUED_FOR_ADULT_APPROVAL") -> reply(appInstructions)
                        else -> reply("请打开手机 App 或用密码开锁。")
                    }
                },
                voiceReplySpeakerHandler = { room, text ->
                    spoken.add(text)
                    SpeakerSpeakResult(spoken = true, actualRoomId = room)
                },
            )
            val start = System.currentTimeMillis()
            store.appendSessionTurn(
                episodeId = "legacy_approval",
                createdAtMs = start - 1_000L,
                userDeltaText = "住户对话: 上次试试看开门。",
                assistantSummaryText = "旧版提示：请去手机 App 上的安全核身卡片解锁。",
                estimatedTokens = 50,
                toolExchanges = listOf(
                    SessionToolExchange("legacy_weather", "get_weather", "{}", "WEATHER_OK: 晴"),
                    SessionToolExchange("legacy_approval", "control_device", "{}", "QUEUED_FOR_ADULT_APPROVAL: legacy-card"),
                ),
            )
            store.saveHandoverBriefing(
                HandoverBriefing(
                    updatedAtMs = start - 1_000L,
                    compactedThroughTurnSeq = 0L,
                    unclosedStatesSummary = "旧任务：已在当前 App 界面弹出安全核身卡片",
                    timelineHighlights = "旧记录：已转交成年住户等待核身确认\n客厅主灯开启",
                ),
            )
            val app = harness.askButler("打开玄关门锁", callerRole = MemberRole.ADMIN, nowMs = start)
            assertTrue(engine.overview(start).pendingApprovals.isNotEmpty())
            assertTrue(app.stepTraces.flatMap { it.toolCalls }.single().resultText.contains("已在当前 App 界面弹出安全核身卡片"))

            val ambient = harness.askButler(
                "打开玄关门锁",
                callerRole = MemberRole.MEMBER,
                nowMs = start + 1_000L,
                inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                sourceRoomId = "bedroom",
            )
            val ambientRequest = requests[2]
            assertTrue(ambientRequest.messages.any { "[手机App文字]" in it.content && "打开玄关门锁" in it.content })
            assertTrue(ambientRequest.messages.any { it.content == "WEATHER_OK: 晴" })
            assertTrue(ambientRequest.messages.any { "客厅主灯开启" in it.content })
            assertTrue(ambientRequest.messages.filterNot { it.isFewShot }.none {
                "核身卡片" in it.content || "QUEUED_FOR_ADULT_APPROVAL" in it.content || "已转交成年住户" in it.content
            })
            assertTrue(ambientRequest.messages.flatMap { it.toolCalls }.none { it.id == "legacy_approval" })
            val denial = ambient.stepTraces.flatMap { it.toolCalls }.single().resultText
            assertTrue(denial.startsWith("RBAC_DENIED"))
            assertTrue("未向手机 App 发送任何核身卡片" in denial)
            assertTrue(spoken.single().length <= 25)
            assertEquals(1, engine.overview(start + 1_000L).pendingApprovals.size)

            val history = store.listSessionTurns().takeLast(2)
            assertEquals(listOf("TEXT_CHAT", "AMBIENT_AUDIO"), history.map { it.inputChannel })
            assertEquals(listOf(null, "bedroom"), history.map { it.sourceRoomId })
            assertTrue(history.all { "住户对话:" in it.userDeltaText })
        } finally {
            store.close()
        }
    }

    @Test
    fun appTurnSeesAmbientScopeAndAmbientFallbackKeepsACompleteRefusal() = runTest {
        val store = MilocoStore.openInMemory()
        try {
            val engine = MilocoEngine.createWithMock(store)
            val requests = mutableListOf<ChatCompletionRequest>()
            val spoken = mutableListOf<String>()
            val refusal = "现场语音无法执行这个场景。请您先在手机 App 找到对应场景并检查配置（比如开灯、开窗帘等操作是否已授权）。"
            val harness = ButlerHarness(
                engine = engine,
                llmBackend = backend { request ->
                    requests.add(request)
                    when {
                        request.messages.last().content.startsWith("RBAC_DENIED") -> reply(refusal)
                        request.messages.last().content.contains("的现场语音指令") ->
                            tool("trigger_scene", """{"sceneId":"scene_away","reason":"住户请求"}""")
                        else -> reply("我在 App 帮您核对场景。")
                    }
                },
                voiceReplySpeakerHandler = { room, text ->
                    spoken.add(text)
                    SpeakerSpeakResult(spoken = true, actualRoomId = room)
                },
            )

            val ambient = harness.askButler(
                "管家，执行离家场景",
                callerRole = MemberRole.MEMBER,
                inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                sourceRoomId = "bedroom",
            )
            assertEquals(refusal, ambient.auditSummary)
            assertEquals(listOf("现场语音无法执行这个场景。"), spoken)
            assertTrue(ambient.stepTraces.flatMap { it.toolCalls }.single().resultText.startsWith("RBAC_DENIED"))

            harness.askButler("在手机上执行离家场景", callerRole = MemberRole.ADMIN)
            val appTurn = requests.last().messages
            val voiceTag = "[${engine.worldSummary().topology.roomName("bedroom")}现场语音]"
            assertTrue(appTurn.any { "$voiceTag 住户对话: 管家，执行离家场景" in it.content })
            assertTrue(appTurn.last().content.contains("[手机App文字]"))
            assertEquals(1, spoken.size)
        } finally {
            store.close()
        }
    }

    @Test
    fun adultPrefixAndToolsAreStableAcrossChannelsAndRestrictedRolesHaveAnExactToolSet() = runTest {
        val store = MilocoStore.openInMemory()
        try {
            val engine = MilocoEngine.createWithMock(store)
            val seen = mutableListOf<ChatCompletionRequest>()
            val harness = ButlerHarness(engine = engine, llmBackend = backend { request ->
                val samePrefix = seen.lastOrNull()?.let {
                    it.tools == request.tools && it.messages.first() == request.messages.first()
                } == true
                seen.add(request)
                reply("我听到了。", cachedTokens = if (samePrefix) 512 else 0)
            })
            val first = harness.askButler("现在温度多少？", callerRole = MemberRole.ADMIN)
            val ambient = harness.askButler("现在湿度多少？", MemberRole.MEMBER, inputChannel = ButlerInputChannel.AMBIENT_AUDIO)
            val last = harness.askButler("空调开了吗？", callerRole = MemberRole.ADMIN)
            assertEquals(1, seen.take(3).map { it.tools }.distinct().size)
            assertEquals(1, listOf(first, ambient, last).map { it.systemPrefixHash }.distinct().size)
            assertEquals(listOf(0, 512, 512), listOf(first, ambient, last).map { it.usage.cachedPromptTokens })

            val restricted = listOf("inspect_camera", "pin_directive", "update_household_profile", "manage_schedule", "manage_semantic_watch", "trigger_scene", "update_situation_state")
            val allowed = seen.first().tools.map { it.name }.filterNot { it in restricted }
            for (role in listOf(MemberRole.CHILD, MemberRole.GUEST)) {
                harness.askButler("现在温度多少？", callerRole = role)
                assertEquals(allowed, seen.last().tools.map { it.name })
                assertFalse("核心家规、家庭档案及日程设置" in seen.last().messages.first().content)
                harness.askButler("客厅有人在聊天", callerRole = role, inputChannel = ButlerInputChannel.PASSIVE_OBSERVER)
                assertEquals(listOf("finish_turn"), seen.last().tools.map { it.name })
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun shortFollowUpUsesStructuredOrLegacyCameraQuestionAsAnchor() = runTest {
        val store = MilocoStore.openInMemory()
        try {
            val engine = MilocoEngine.createWithMock(store)
            val question = "玄关摄像头有画面吗？"
            val priorReply = "这次没能取得玄关的实时画面。"
            val legacy = SessionTurnEntry(
                episodeId = "previous_camera_question",
                createdAtMs = 100_000L,
                estimatedTokens = 50,
                userDeltaText = "住户对话: $question",
                assistantSummaryText = priorReply,
            )
            val structured = legacy.copy(inputChannel = "TEXT_CHAT", userDeltaText = question)
            for (entry in listOf(legacy, structured)) {
                val prompt = PromptAssembler.assembleContinuousSession(
                    world = engine.worldSummary(),
                    memories = emptyList(),
                    handoverBriefing = null,
                    priorSessionTurns = listOf(entry),
                    resumedWatchEpisode = null,
                    packet = null,
                    directUserRequest = "？",
                    visionCaptions = emptyList(),
                    activeCooldowns = emptyList(),
                    nowMs = 101_000L,
                    inputChannel = ButlerInputChannel.TEXT_CHAT,
                )
                val anchor = prompt.currentTurnUserDelta.lineSequence().single { "短追问上下文锚点" in it }
                assertTrue(question in anchor && priorReply in anchor)
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun spokenTextPrefersCompletedSentencesThenClausesOutsideParentheses() {
        assertEquals("先说第一句。", truncateForSpokenTts("先说第一句。第二句，后续解释很长。", maxChars = 10))
        assertEquals("当前没有在线音箱。", truncateForSpokenTts("当前没有在线音箱、您可以检查客厅的连接设置", maxChars = 15))
        assertEquals("请在 App 查看。", truncateForSpokenTts("请在 App 查看，（比如开灯、开窗帘等具体配置）。", maxChars = 17))
        assertEquals("请在 App 查看", truncateForSpokenTts("请在 App 查看（比如开灯"))
        assertEquals("请打开手机", truncateForSpokenTts("请打开手机管理里面的设置", maxChars = 5))
        assertEquals("Please check", truncateForSpokenTts("Please check settings before trying again", maxChars = 16))
        assertEquals("已完成", truncateForSpokenTts("已完成👨‍👩‍👦请查看详细信息", maxChars = 5))
    }

    @Test
    fun reviewDeepRegressionsHoldForApprovalRetryDndRoomValidationAndSensorAnchor() = runTest {
        val store = MilocoStore.openInMemory()
        try {
            val engine = MilocoEngine.createWithMock(store)
            val genBefore = engine.currentPerceptionGeneration()
            engine.setPerceptionPaused(false)
            assertEquals(genBefore, engine.currentPerceptionGeneration(), "idempotent resume must not bump generation")

            var step = 0
            val harness = ButlerHarness(
                engine = engine,
                llmBackend = backend {
                    step += 1
                    when (step) {
                        1, 2 -> tool("control_device", """{"deviceId":"lock_front","property":"locked","value":false}""")
                        else -> reply("已弹出核身卡片，请确认。")
                    }
                },
            )
            val unlockRec = harness.askButler("帮我开门", callerRole = MemberRole.ADMIN)
            val toolReceipts = unlockRec.stepTraces.flatMap { it.toolCalls }.map { it.resultText }
            assertTrue(toolReceipts[0].startsWith("QUEUED_FOR_ADULT_APPROVAL"))
            assertTrue(toolReceipts[1].startsWith("ALREADY_QUEUED_FOR_APPROVAL_IN_THIS_TURN"))
            assertFalse("本轮已成功执行" in toolReceipts[1])

            // Unrecognized explicit room name must NOT mute the caller's microphone room.
            var dndStep = 0
            val dndHarness = ButlerHarness(
                engine = engine,
                llmBackend = backend {
                    dndStep += 1
                    when (dndStep) {
                        1 -> tool("update_situation_state", """{"roomId":"不存在的阁楼","doNotDisturb":true,"doNotDisturbMinutes":60}""")
                        2 -> tool("update_situation_state", """{"roomId":"bedroom","ongoingTask":"核对账单"}""")
                        3 -> tool("update_situation_state", """{"roomId":"bedroom","ongoingTask":"整理行李"}""")
                        else -> reply("好的。")
                    }
                },
            )
            val dndRec = dndHarness.askButler(
                "阁楼别打扰，顺便记两件事",
                callerRole = MemberRole.ADMIN,
                inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                sourceRoomId = "bedroom",
            )
            val dndReceipts = dndRec.stepTraces.flatMap { it.toolCalls }.map { it.resultText }
            assertTrue(dndReceipts[0].startsWith("INVALID_ARGUMENTS"))
            assertFalse(dndReceipts[1].startsWith("ALREADY_UPDATED"))
            assertFalse(dndReceipts[2].startsWith("ALREADY_UPDATED"))

            // Sensor wake turn without "住户对话:" must NOT become an S57 follow-up anchor.
            val wakeEntry = SessionTurnEntry(
                episodeId = "sensor_wake",
                createdAtMs = 200_000L,
                estimatedTokens = 40,
                userDeltaText = "【家庭事件增量 @ 10:00 | 模式=HOME】\n新增事件 (1..2):\n- [10:00] 客厅有人移动",
                assistantSummaryText = "保持静默",
                inputChannel = ButlerInputChannel.AMBIENT_AUDIO.name,
                sourceRoomId = "living_room",
            )
            val prompt = PromptAssembler.assembleContinuousSession(
                world = engine.worldSummary(),
                memories = emptyList(),
                handoverBriefing = null,
                priorSessionTurns = listOf(wakeEntry),
                resumedWatchEpisode = null,
                packet = null,
                directUserRequest = "？",
                visionCaptions = emptyList(),
                activeCooldowns = emptyList(),
                nowMs = 201_000L,
                inputChannel = ButlerInputChannel.TEXT_CHAT,
            )
            assertFalse("短追问上下文锚点" in prompt.currentTurnUserDelta)
        } finally {
            store.close()
        }
    }

    private fun backend(respond: (ChatCompletionRequest) -> ChatCompletionResponse): InferenceBackend =
        object : InferenceBackend {
            override val backendName: String = "local:channel-regression"
            override val supportsVision: Boolean = false
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse = respond(request)
        }

    private fun reply(content: String, cachedTokens: Int = 0) =
        ChatCompletionResponse(modelUsed = "channel-regression", content = content, usage = TokenUsage(cachedPromptTokens = cachedTokens))

    private fun tool(name: String, arguments: String) =
        ChatCompletionResponse(modelUsed = "channel-regression", content = "", toolCalls = listOf(ChatToolCall("test-tool", name, arguments)))
}
