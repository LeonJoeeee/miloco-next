package com.miloco.core.harness

import com.miloco.core.domain.AmbientTurnEnvelope
import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.ChatAudioAttachment
import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.ChatMessage
import com.miloco.core.domain.ChatRole
import com.miloco.core.domain.ChatToolCall
import com.miloco.core.domain.CommandActor
import com.miloco.core.domain.DecisionRoute
import com.miloco.core.domain.DecisionVector
import com.miloco.core.domain.DeviceCommand
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.HouseholdMemberProfile
import com.miloco.core.domain.HouseholdProfile
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.TurnDecision
import com.miloco.core.fusion.AcousticSegment
import com.miloco.core.fusion.AcousticTriggerKind
import com.miloco.core.fusion.HostSpeakerEchoGuard
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.inference.FastQaAnswer
import com.miloco.core.inference.FastQaEvaluationResult
import com.miloco.core.inference.FastQaQuestionSpec
import com.miloco.core.inference.ProviderDialects
import com.miloco.core.storage.MilocoStore
import java.util.Base64
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SliceAHarnessDecouplingTest {
    private fun fakePcm(durationMs: Int = 500): ByteArray = ByteArray(durationMs * 32) { (it % 7).toByte() }

    private fun scriptedBackend(
        isLocal: Boolean = true,
        supportsAudio: Boolean = true,
        handler: (ChatCompletionRequest) -> ChatCompletionResponse,
    ): InferenceBackend = object : InferenceBackend {
        override val backendName: String = if (isLocal) "test-local" else "test-cloud"
        override val isLocalOnDevice: Boolean = isLocal
        override val supportsAudio: Boolean = supportsAudio
        override val supportsVision: Boolean = true
        override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse = handler(request)
    }

    @Test
    fun pureIgnoredFinishTurnHasZeroActionsZeroTtsZeroHistory() = runTest {
        val store = MilocoStore.openInMemory()
        try {
            val driver = SimulatedRichHomeDriver()
            val engine = MilocoEngine.createWithDriver(store, driver)
            val echo = HostSpeakerEchoGuard()
            val backend = scriptedBackend {
                ChatCompletionResponse(
                    modelUsed = "test-local",
                    content = "",
                    toolCalls = listOf(
                        ChatToolCall("c1", "finish_turn", """{"decision":"IGNORED"}"""),
                    ),
                )
            }
            val harness = ButlerHarness(
                engine = engine,
                llmBackend = backend,
                echoGuardProvider = { echo },
                voiceReplySpeakerHandler = { room, text ->
                    driver.speakViaRoomSpeakerDetailed(room, text, strictRoomMatch = true).also {
                        if (it.spoken) echo.recordSpeakerPlayback(text, it.actualRoomId)
                    }
                },
            )
            val now = 1_765_300_000_000L
            val ep = harness.askButler(
                userRequest = "🎤 书房现场语音",
                callerRole = MemberRole.MEMBER,
                nowMs = now,
                inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                sourceRoomId = "study",
                audioAttachment = ChatAudioAttachment("pcm16", Base64.getEncoder().encodeToString(fakePcm()), 500L, localOnly = true),
            )
            assertEquals(TurnDecision.IGNORED, ep.decision)
            assertEquals("", ep.auditSummary)
            assertTrue(driver.executedCommands.isEmpty(), "IGNORED turn must execute 0 device commands")
            assertTrue(driver.spokenRecords.isEmpty(), "IGNORED turn must deliver 0 TTS")
            assertTrue(store.listSessionTurns().isEmpty(), "IGNORED turn must not append fake session turns")
            assertNull(echo.activeFollowUp("study", now + 2_000L), "IGNORED turn must not open follow-up window")
        } finally {
            store.close()
        }
    }

    @Test
    fun mixedControlDeviceAndIgnoredCannotConcealExecutedAction() = runTest {
        val store = MilocoStore.openInMemory()
        try {
            val driver = SimulatedRichHomeDriver()
            val engine = MilocoEngine.createWithDriver(store, driver)
            val backend = scriptedBackend {
                ChatCompletionResponse(
                    modelUsed = "test-local",
                    content = "",
                    toolCalls = listOf(
                        ChatToolCall("c1", "control_device", """{"deviceId":"ac_study","property":"on","value":true,"reason":"test"}"""),
                        ChatToolCall("c2", "finish_turn", """{"decision":"IGNORED"}"""),
                    ),
                )
            }
            val harness = ButlerHarness(engine = engine, llmBackend = backend)
            val ep = harness.askButler(
                userRequest = "",
                callerRole = MemberRole.MEMBER,
                nowMs = 1_765_300_100_000L,
                inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                sourceRoomId = "study",
                ambientEnvelope = AmbientTurnEnvelope("study", addresseeConfidence = 0.9f, isConfirmedDirectWake = true),
            )
            assertEquals(JsonPrimitive(true), driver.prop("ac_study", "on"))
            assertEquals(TurnDecision.ACTED, ep.decision, "IGNORED MUST NEVER conceal an executed control_device action!")
            assertTrue(ep.actionsTaken.any { "ac_study.on=true" in it })
            assertEquals(1, store.listSessionTurns().size, "Real executed action must still be recorded in session history")

            // Reverse order: [finish_turn(IGNORED), cross-room control_device] must ALSO reject IGNORED and still deliver cross-room reply!
            var stepCalls = 0
            val spoken = mutableListOf<String>()
            val reverseBackend = scriptedBackend {
                stepCalls += 1
                if (stepCalls == 1) {
                    ChatCompletionResponse(
                        modelUsed = "test-local",
                        content = "",
                        toolCalls = listOf(
                            ChatToolCall("c1", "finish_turn", """{"decision":"IGNORED"}"""),
                            ChatToolCall("c2", "control_device", """{"deviceId":"ac_bedroom","property":"on","value":true,"reason":"cross-room"}"""),
                        ),
                    )
                } else {
                    ChatCompletionResponse(modelUsed = "test-local", content = "主卧空调已打开。")
                }
            }
            val revHarness = ButlerHarness(
                engine = engine,
                llmBackend = reverseBackend,
                voiceReplySpeakerHandler = { room, text ->
                    spoken += "$room:$text"
                    com.miloco.core.domain.SpeakerSpeakResult(true, room)
                },
            )
            val epRev = revHarness.askButler(
                userRequest = "",
                callerRole = MemberRole.MEMBER,
                nowMs = 1_765_300_120_000L,
                inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                sourceRoomId = "study",
                ambientEnvelope = AmbientTurnEnvelope("study", addresseeConfidence = 0.9f, isConfirmedDirectWake = true),
            )
            assertEquals(JsonPrimitive(true), driver.prop("ac_bedroom", "on"))
            assertEquals(TurnDecision.ACTED, epRev.decision)
            assertTrue("主卧空调已打开" in epRev.auditSummary, epRev.auditSummary)
            assertTrue(spoken.any { "主卧空调已打开" in it }, "Cross-room confirmation must not be dropped when IGNORED came first: $spoken")

            // Non-ambient TEXT_CHAT turn MUST NEVER be erased by finish_turn(IGNORED)!
            val appIgnoredBackend = scriptedBackend {
                ChatCompletionResponse(
                    modelUsed = "test-local",
                    content = "好的。",
                    toolCalls = listOf(ChatToolCall("c1", "finish_turn", """{"decision":"IGNORED"}""")),
                )
            }
            val appHarness = ButlerHarness(engine = engine, llmBackend = appIgnoredBackend)
            val appEp = appHarness.askButler("你好", callerRole = MemberRole.ADMIN, nowMs = 1_765_300_140_000L)
            assertTrue(appEp.decision != TurnDecision.IGNORED, "App TEXT_CHAT must never be silently erased by IGNORED")
            assertEquals("你好", appEp.userPrompt)
        } finally {
            store.close()
        }
    }

    @Test
    fun captureTimeLocalOnlyAudioSurvivesQueuePolicyToggleAndCloudReplay() = runTest {
        val store = MilocoStore.openInMemory()
        try {
            val driver = SimulatedRichHomeDriver()
            val engine = MilocoEngine.createWithDriver(store, driver)
            // 1. Capture audio while cloud audio egress is DISABLED!
            engine.setEgressPolicy(EgressPolicy(zeroEgress = false, allowTextStateEgress = true, allowAudioAsrEgress = false))
            val t0 = 1_765_300_200_000L
            val pcm = fakePcm(600)
            val seg = AcousticSegment(pcm, 16_000, 600L, 400.0, 500.0, 50.0, AcousticTriggerKind.SPEECH_ACTIVITY, t0)
            assertNotNull(engine.ingestAmbientAudioSegment("study", "mic", seg, t0))

            // 2. User enables cloud audio AFTER capture while clip sits in the 90s queue!
            engine.setEgressPolicy(EgressPolicy(zeroEgress = false, allowTextStateEgress = true, allowAudioAsrEgress = true))
            val bundle = engine.prepareFastQaContextBundle(t0 + 1_000L)
            assertTrue(bundle.latestAudioCapturedLocalOnly, "Queue entry MUST retain capture-time localOnly=true")

            // 3. Even if a cloud backend replays historical session turns later, localOnly audio MUST NEVER be sent!
            val observedCloudRequests = mutableListOf<ChatCompletionRequest>()
            val cloudBackend = scriptedBackend(isLocal = false, supportsAudio = true) { req ->
                observedCloudRequests += req
                ChatCompletionResponse(modelUsed = "cloud-test", content = "收到。")
            }
            val harness = ButlerHarness(engine = engine, llmBackend = cloudBackend)
            // Turn 1: store audio captured with localOnly=true
            engine.setEgressPolicy(EgressPolicy(zeroEgress = false, allowTextStateEgress = true, allowAudioAsrEgress = false))
            harness.askButler(
                userRequest = "书房几度",
                callerRole = MemberRole.MEMBER,
                nowMs = t0 + 2_000L,
                inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                sourceRoomId = "study",
                audioAttachment = ChatAudioAttachment("pcm16", Base64.getEncoder().encodeToString(pcm), 600L, localOnly = true),
            )
            val savedTurn = store.listSessionTurns().single()
            assertTrue(savedTurn.capturedLocalOnlyAudio, "Persisted SessionTurnEntry must stamp capturedLocalOnlyAudio=true")

            // Turn 2: now toggle cloud audio ON and send a follow-up turn -> historical local-only audio MUST NOT attach!
            engine.setEgressPolicy(EgressPolicy(zeroEgress = false, allowTextStateEgress = true, allowAudioAsrEgress = true))
            observedCloudRequests.clear()
            harness.askButler(
                userRequest = "刚才我说了什么？",
                callerRole = MemberRole.ADMIN,
                nowMs = t0 + 10_000L,
                inputChannel = ButlerInputChannel.TEXT_CHAT,
            )
            assertTrue(observedCloudRequests.isNotEmpty())
            assertTrue(
                observedCloudRequests.all { req -> req.messages.none { it.audio != null } },
                "Historical local-only audio must never attach to a later cloud request!",
            )

            // 4. Wire-level defense-in-depth: ProviderDialects drops any localOnly=true ChatAudioAttachment even if passed directly!
            val wirePayload = ProviderDialects.buildChatCompletionsPayload(
                model = "gemini-2.5-pro",
                request = ChatCompletionRequest(
                    messages = listOf(
                        ChatMessage(
                            role = ChatRole.USER,
                            content = "hi",
                            audio = ChatAudioAttachment("wav", "AAAA", 500L, localOnly = true),
                        ),
                    ),
                ),
                allowImages = false,
                allowAudio = true,
            )
            assertFalse("input_audio" in wirePayload.toString(), "ProviderDialects must never serialize localOnly audio")
        } finally {
            store.close()
        }
    }

    @Test
    fun unconfirmedAmbientVoiceDoesNotBypassCooldownAndProfilesStayIsolatedWithSharedPrefix() = runTest {
        val store = MilocoStore.openInMemory()
        try {
            val driver = SimulatedRichHomeDriver()
            val t0 = 1_765_300_300_000L
            store.setKv(
                ButlerHarness.KV_HOUSEHOLD_PROFILE,
                HouseholdProfile(
                    members = listOf(
                        HouseholdMemberProfile("m_owner", "陈先生", role = MemberRole.ADMIN, bio = "秘密医疗过敏史13800138000"),
                    ),
                    customNotes = "家庭紧急联系人电话13999999999",
                ),
            )
            val engine = MilocoEngine.createWithDriver(store, driver)
            val world = engine.worldSummary()

            // Verify ambient audio excludes private profile details while sharing the EXACT same Layer-1 prefix hash as TEXT_CHAT!
            val profile = store.getKv<HouseholdProfile>(ButlerHarness.KV_HOUSEHOLD_PROFILE)
            val appAssembled = PromptAssembler.assembleContinuousSession(
                world = world, memories = emptyList(), handoverBriefing = null, priorSessionTurns = emptyList(),
                resumedWatchEpisode = null, packet = null, directUserRequest = "书房几度",
                visionCaptions = emptyList(), activeCooldowns = emptyList(), nowMs = t0,
                householdProfile = profile, callerRole = MemberRole.ADMIN, inputChannel = ButlerInputChannel.TEXT_CHAT,
            )
            val ambientAssembled = PromptAssembler.assembleContinuousSession(
                world = world, memories = emptyList(), handoverBriefing = null, priorSessionTurns = emptyList(),
                resumedWatchEpisode = null, packet = null, directUserRequest = "书房几度",
                visionCaptions = emptyList(), activeCooldowns = emptyList(), nowMs = t0,
                householdProfile = profile, callerRole = MemberRole.MEMBER, inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                sourceRoomId = "study",
            )
            assertEquals(appAssembled.systemPrefixHash, ambientAssembled.systemPrefixHash, "seq_id=1 prefix hash must stay shared!")
            assertTrue("13999999999" in appAssembled.messages.joinToString { it.content }, "Adult App chat should see full profile")
            assertFalse("13999999999" in ambientAssembled.messages.joinToString { it.content }, "Ambient mic must not see emergency phone")
            assertFalse("秘密医疗过敏史" in ambientAssembled.messages.joinToString { it.content }, "Ambient mic must not see private member notes")

            // Verify unconfirmed ambient turn cannot bypass manual override cooldown!
            // Create a manual override on ac_study: Butler turned it on, baseline poll observes it, resident turns it off.
            engine.executeDeviceCommand(
                DeviceCommand("ac_study", "on", JsonPrimitive(true), CommandActor.Butler("ep_prior"), reason = "auto"),
                wakeToSeq = 0L, baseButlerSeq = 0L, directUserOverride = true, nowMs = t0,
            )
            engine.pollExternalSourcesOnce(t0 + 1_000L)
            driver.setPropertyDirect("ac_study", "on", JsonPrimitive(false))
            engine.pollExternalSourcesOnce(t0 + 5_000L)
            assertTrue(engine.overview(t0 + 6_000L).activeCooldowns.any { it.deviceId == "ac_study" })

            val backend = scriptedBackend {
                ChatCompletionResponse(
                    modelUsed = "test-local",
                    content = "",
                    toolCalls = listOf(
                        ChatToolCall("c1", "control_device", """{"deviceId":"ac_study","property":"on","value":true,"reason":"hallucinated"}"""),
                    ),
                )
            }
            val harness = ButlerHarness(engine = engine, llmBackend = backend)
            harness.askButler(
                userRequest = "🎤 书房现场语音",
                callerRole = MemberRole.MEMBER,
                nowMs = t0 + 10_000L,
                inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                sourceRoomId = "study",
                audioAttachment = ChatAudioAttachment("pcm16", Base64.getEncoder().encodeToString(fakePcm()), 500L, localOnly = true),
            )
            assertEquals(JsonPrimitive(false), driver.prop("ac_study", "on"), "Unconfirmed placeholder ambient turn must NOT bypass manual override cooldown!")
        } finally {
            store.close()
        }
    }

    @Test
    fun fastQaMissingNeedReactFailsClosedAndNoContinuationMaxAmplification() {
        val evalMissing = FastQaEvaluationResult(ok = true, answers = emptyMap())
        val vec = FastQaDecisionRouter.parseDecisionVector(evalMissing)
        assertEquals(0f, vec.pNeedReact, "Missing p_need_react must fail-closed to 0f, never 1.0f!")

        // Even if inFollowUpWindow=true and legacy pContinuation=0.95f, decideRoute must NOT amplify low pNeedReact via max()!
        val route = FastQaDecisionRouter.decideRoute(
            vector = DecisionVector(pNeedReact = 0.12f, pContinuation = 0.95f),
            hasAudio = true,
            isDirectUser = false,
            egressPolicy = EgressPolicy(zeroEgress = true),
            cloudSupportsAudio = false,
            inFollowUpWindow = true,
        )
        assertEquals(DecisionRoute.SILENT_NO_OP, route)

        // Stateful follow-up context is injected verbatim into FastQA context text!
        val echo = HostSpeakerEchoGuard()
        val now = 1_765_300_400_000L
        echo.recordSpeakerPlayback("请问您要把空调调到几度？", roomId = "study", nowMs = now)
        val fu = echo.activeFollowUp("study", now + 5_000L)
        assertNotNull(fu)
        assertTrue(fu.expectsReply)
        val annotated = FastQaDecisionRouter.buildAnnotatedContextText(
            rawContext = "房间: 书房",
            sceneImageCount = 0,
            memberRefs = emptyList(),
            hasAudio = true,
            isDirectUser = false,
            roomLabel = "书房",
            activeFollowUpPrompt = fu.spokenText,
            activeFollowUpExpectsReply = fu.expectsReply,
        )
        assertTrue("调到几度" in annotated && "正在等住户回应" in annotated, annotated)
        val qs: List<FastQaQuestionSpec> = FastQaDecisionRouter.buildQuestions(
            hasImages = false, hasAudio = true, inFollowUpWindow = true, isDirectUser = false,
        )
        assertTrue(qs.none { it.id == "p_continuation" }, "Legacy unanchored p_continuation probe must be removed")
    }
}
