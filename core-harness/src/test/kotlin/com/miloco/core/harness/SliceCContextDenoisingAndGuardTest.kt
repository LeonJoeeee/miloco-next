package com.miloco.core.harness

import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.CameraSource
import com.miloco.core.domain.CameraSpec
import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.ChatRole
import com.miloco.core.domain.ChatToolCall
import com.miloco.core.domain.HandoverBriefing
import com.miloco.core.domain.HomeScene
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.SessionToolExchange
import com.miloco.core.domain.SessionTurnEntry
import com.miloco.core.domain.SpatialTopology
import com.miloco.core.domain.TurnDecision
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.inference.SupervisorIsolatedInferenceClient
import com.miloco.core.storage.MilocoStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive

class SliceCContextDenoisingAndGuardTest {
    @Test
    fun `disabled cameras are hidden from callable house_atlas lines and L1b L2 coaching prose is gone`() = runTest {
        MilocoStore.openInMemory().use { store ->
            val driver = SimulatedRichHomeDriver()
            store.setKv(
                "topology",
                SpatialTopology(
                    homeId = "slice_c_home",
                    homeName = "测试家",
                    rooms = SimulatedRichHomeDriver.topology.rooms,
                    cameras = listOf(
                        CameraSpec("cam_living", "客厅全景", "living_room", listOf("living_room"), enabled = false),
                        CameraSpec("cam_study", "书房全景", "study", listOf("study"), enabled = true),
                    ),
                ),
            )
            val engine = MilocoEngine.createWithDriver(store, driver)
            val world = engine.worldSummary()
            val assembled = PromptAssembler.assembleContinuousSession(
                world = world,
                memories = emptyList(),
                handoverBriefing = HandoverBriefing(100L, 1, "待办", "前情摘要"),
                priorSessionTurns = emptyList(),
                resumedWatchEpisode = null,
                packet = null,
                directUserRequest = "书房多少度",
                visionCaptions = emptyList(),
                activeCooldowns = emptyList(),
                nowMs = 1_000L,
                callerRole = MemberRole.ADMIN,
                inputChannel = ButlerInputChannel.TEXT_CHAT,
            )

            assertFalse("camera cam_living" in assembled.systemPromptText, "Disabled camera ID must NOT be exposed as callable camera line!")
            assertTrue("room living_room (客厅)" in assembled.systemPromptText && "camera=disabled" in assembled.systemPromptText)
            assertTrue("camera cam_study (书房全景)" in assembled.systemPromptText)
            val staticMsgs = assembled.messages.filter { it.isStaticContext }
            assertEquals(2, staticMsgs.size)
            assertFalse("直接调用工具" in staticMsgs.joinToString("\n") { it.content }, "L1b must not contain tool-calling coaching nudge!")
            val briefingAck = assembled.messages.first { it.role == ChatRole.ASSISTANT && "交接简报" in it.content }
            assertFalse("我叫什么" in briefingAck.content, "L2 assistant ack must not contain fake '我叫什么' coaching!")

            // Seq-1 invariant: adult TEXT_CHAT and AMBIENT_AUDIO must stay byte-identical on static prefix!
            val ambient = PromptAssembler.assembleContinuousSession(
                world = world,
                memories = emptyList(),
                handoverBriefing = null,
                priorSessionTurns = emptyList(),
                resumedWatchEpisode = null,
                packet = null,
                directUserRequest = "测试",
                visionCaptions = emptyList(),
                activeCooldowns = emptyList(),
                nowMs = 1_000L,
                callerRole = MemberRole.MEMBER,
                inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                sourceRoomId = "study",
            )
            assertEquals(assembled.systemPrefixHash, ambient.systemPrefixHash)
        }
    }

    @Test
    fun `inspect_camera defers same-batch control_device trigger_scene and finish_turn even when camera is disabled`() = runTest {
        MilocoStore.openInMemory().use { store ->
            val driver = SimulatedRichHomeDriver()
            store.setKv(
                "topology",
                SpatialTopology(
                    homeId = "slice_c_defer",
                    homeName = "测试家",
                    rooms = SimulatedRichHomeDriver.topology.rooms,
                    cameras = listOf(
                        CameraSpec("cam_living", "客厅全景", "living_room", listOf("living_room"), enabled = false),
                    ),
                ),
            )
            val engine = MilocoEngine.createWithDriver(store, driver)
            val stepResultsSeen = mutableListOf<List<String>>()
            var step = 0
            val backend = object : InferenceBackend {
                override val backendName = "fake-slice-c"
                override val supportsVision = false
                override val isLocalOnDevice = true
                override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                    step += 1
                    val toolMsgs = request.messages.filter { it.role == ChatRole.TOOL }.map { it.content }
                    if (toolMsgs.isNotEmpty()) stepResultsSeen += toolMsgs
                    return if (step == 1) {
                        ChatCompletionResponse(
                            modelUsed = backendName,
                            content = "",
                            toolCalls = listOf(
                                ChatToolCall("c1", "inspect_camera", """{"cameraId":"cam_living"}"""),
                                ChatToolCall("c2", "control_device", """{"deviceId":"light_living","property":"on","value":true,"reason":"盲目并发开灯"}"""),
                                ChatToolCall("c3", "trigger_scene", """{"sceneId":"sc_home","reason":"盲目并发场景"}"""),
                                ChatToolCall("c4", "finish_turn", """{"decision":"ACTED","auditSummary":"已完成"}"""),
                            ),
                        )
                    } else {
                        ChatCompletionResponse(
                            modelUsed = backendName,
                            content = "客厅摄像头未启用，未执行开灯。",
                        )
                    }
                }
            }
            val harness = ButlerHarness(
                engine = engine,
                llmBackend = backend,
                cameraSource = object : CameraSource {
                    override val sourceName = "disabled-cam"
                    override suspend fun captureSnapshot(cameraId: String): ByteArray? = null
                },
            )
            val ep = harness.askButler(
                userRequest = "看看客厅有没有人，有人就开客厅灯",
                callerRole = MemberRole.ADMIN,
                inputChannel = ButlerInputChannel.TEXT_CHAT,
                nowMs = 5_000L,
            )

            assertEquals(2, step, "Must defer mutations to step 2 after inspecting camera!")
            assertTrue(driver.executedCommands.isEmpty(), "Same-batch control_device must NOT execute before camera result is seen!")
            val firstStepTools = ep.stepTraces.first().toolCalls
            val camReceipt = firstStepTools.first { it.toolName == "inspect_camera" }.resultText
            assertTrue(camReceipt.startsWith("CAMERA_DISABLED(cam_living):"), camReceipt)
            assertFalse("请告知住户" in camReceipt, "CAMERA_DISABLED must not contain TTS-coaching prose: $camReceipt")
            val ctrlTrace = firstStepTools.first { it.toolName == "control_device" }
            assertTrue(ctrlTrace.resultText.startsWith("DEFERRED_UNTIL_CAMERA_RESULT:"), ctrlTrace.resultText)
            assertFalse(ctrlTrace.succeeded)
            val sceneTrace = firstStepTools.first { it.toolName == "trigger_scene" }
            assertTrue(sceneTrace.resultText.startsWith("DEFERRED_UNTIL_CAMERA_RESULT:"), sceneTrace.resultText)
            assertFalse(sceneTrace.succeeded)
            val finishTrace = firstStepTools.first { it.toolName == "finish_turn" }
            assertTrue(finishTrace.resultText.startsWith("DEFERRED_FINISH_TURN:"), finishTrace.resultText)
            assertFalse(finishTrace.succeeded)
            assertTrue(ep.contextBreakdown?.finalMessageRoles?.isNotEmpty() == true)
            assertEquals(TurnDecision.NO_OP.name, ep.contextBreakdown?.terminalDecision)
        }
    }

    @Test
    fun `finish_turn halts trailing serial tool calls in the same batch`() = runTest {
        MilocoStore.openInMemory().use { store ->
            val driver = SimulatedRichHomeDriver()
            val engine = MilocoEngine.createWithDriver(store, driver)
            val backend = object : InferenceBackend {
                override val backendName = "fake-halt"
                override val supportsVision = false
                override val isLocalOnDevice = true
                override suspend fun complete(request: ChatCompletionRequest) = ChatCompletionResponse(
                    modelUsed = backendName,
                    content = "",
                    toolCalls = listOf(
                        ChatToolCall("c1", "finish_turn", """{"decision":"NO_OP","auditSummary":"无需操作"}"""),
                        ChatToolCall("c2", "control_device", """{"deviceId":"ac_study","property":"on","value":true,"reason":"拖尾误执行"}"""),
                    ),
                )
            }
            val harness = ButlerHarness(engine = engine, llmBackend = backend)
            val ep = harness.askButler("现在一切正常吗？", MemberRole.ADMIN, inputChannel = ButlerInputChannel.TEXT_CHAT, nowMs = 8_000L)

            assertTrue(driver.executedCommands.isEmpty(), "Trailing control_device after finish_turn must NOT execute!")
            val trailing = ep.stepTraces.single().toolCalls.first { it.toolName == "control_device" }
            assertTrue(trailing.resultText.startsWith("SKIPPED_AFTER_FINISH_TURN"), trailing.resultText)
            assertFalse(trailing.succeeded)
            assertEquals(TurnDecision.NO_OP, ep.decision)
        }
    }

    @Test
    fun `multi-step tool exchanges preserve step order on replay and polymorphic value schema stays non-string`() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val world = engine.worldSummary()
            val multiStepTurn = SessionTurnEntry(
                turnSeq = 1L,
                episodeId = "ep_multi",
                createdAtMs = 1_000L,
                estimatedTokens = 100,
                userDeltaText = "住户对话: 看看书房有人就开灯",
                assistantSummaryText = "看到书房有人，已开灯。",
                inputChannel = ButlerInputChannel.TEXT_CHAT.name,
                toolExchanges = listOf(
                    SessionToolExchange("h1", "inspect_camera", """{"cameraId":"cam_study"}""", "CAMERA_SNAPSHOT_LOCAL: 有人", stepIndex = 1),
                    SessionToolExchange("h2", "control_device", """{"deviceId":"light_study_ceiling","property":"on","value":true,"reason":"有人"}""", "EXECUTED", stepIndex = 2),
                ),
            )
            val assembled = PromptAssembler.assembleContinuousSession(
                world = world,
                memories = emptyList(),
                handoverBriefing = null,
                priorSessionTurns = listOf(multiStepTurn),
                resumedWatchEpisode = null,
                packet = null,
                directUserRequest = "谢谢",
                visionCaptions = emptyList(),
                activeCooldowns = emptyList(),
                nowMs = 2_000L,
                callerRole = MemberRole.ADMIN,
                inputChannel = ButlerInputChannel.TEXT_CHAT,
            )
            val replayAssistantToolMsgs = assembled.messages.filter { !it.isFewShot && !it.isStaticContext && it.role == ChatRole.ASSISTANT && it.toolCalls.isNotEmpty() }
            assertEquals(2, replayAssistantToolMsgs.size, "Step 1 inspect_camera and Step 2 control_device must replay as 2 separate ASSISTANT steps!")
            assertEquals(listOf("inspect_camera"), replayAssistantToolMsgs[0].toolCalls.map { it.name })
            assertEquals(listOf("control_device"), replayAssistantToolMsgs[1].toolCalls.map { it.name })

            // Verify Gemma 4 compact tool declaration renders polymorphic union type instead of rigid STRING!
            val decls = SupervisorIsolatedInferenceClient.formatGemma4ToolDeclarations(
                ChatCompletionRequest(messages = emptyList(), tools = ButlerHarness.FULL_BUTLER_TOOLS),
                compact = true,
            )
            assertTrue("BOOLEAN|NUMBER|STRING" in decls, "control_device.value must declare union type in Gemma 4 compact schema: $decls")
            assertFalse("value:{type:<|\"|>STRING<|\"|>}" in decls, "control_device.value must NOT collapse to rigid STRING: $decls")
        }
    }
}
