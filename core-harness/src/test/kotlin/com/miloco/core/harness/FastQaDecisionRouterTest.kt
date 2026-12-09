package com.miloco.core.harness

import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.CameraSource
import com.miloco.core.domain.CameraSpec
import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.ChatRole
import com.miloco.core.domain.ChatToolCall
import com.miloco.core.domain.DecisionRoute
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.MediaRef
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.Modality
import com.miloco.core.domain.PerceptEventInput
import com.miloco.core.domain.RoomSituation
import com.miloco.core.domain.Salience
import com.miloco.core.domain.SpeakerSpeakResult
import com.miloco.core.domain.WakeReason
import com.miloco.core.fusion.AcousticSegment
import com.miloco.core.fusion.AcousticTriggerKind
import com.miloco.core.fusion.AdaptiveAcousticGate
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.inference.CachedCompletionResult
import com.miloco.core.inference.FastQaAnswer
import com.miloco.core.inference.FastQaEvaluationResult
import com.miloco.core.inference.FastQaQuestionSpec
import com.miloco.core.inference.NativeAcceleratorPreference
import com.miloco.core.inference.NativeHardwareProfile
import com.miloco.core.inference.ProviderDialects
import com.miloco.core.inference.UnifiedNativeInferenceEngine
import com.miloco.core.storage.MilocoStore
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

class FastQaDecisionRouterTest {

    private class FakeFastQaExecutor(
        var available: Boolean = true,
        val nextAnswers: AtomicReference<Map<String, FastQaAnswer>> = AtomicReference(emptyMap()),
        val nextCachedText: AtomicReference<String> = AtomicReference(""),
    ) : FastQaExecutor {
        var evaluateCount = 0
        var cachedCount = 0
        var lastImagesCount = 0
        var lastQuestions: List<FastQaQuestionSpec> = emptyList()

        override fun isAvailable(): Boolean = available

        override fun hardwareProfile(): NativeHardwareProfile = NativeHardwareProfile(
            nativeLibraryLoaded = available,
            activeAccelerator = "Fake-Test-NPU",
            mtmdAudioReady = true,
            mtmdVisionReady = true,
            mtpSpeculativeReady = true,
            loadedButlerModelFile = "gemma-4-E4B-it-Q4_0.gguf",
        )

        override suspend fun evaluateFastQa(
            systemPrompt: String,
            contextText: String,
            imageJpegs: List<ByteArray>,
            audioPcm16k: ByteArray?,
            questions: List<FastQaQuestionSpec>,
        ): FastQaEvaluationResult {
            evaluateCount += 1
            lastImagesCount = imageJpegs.size
            lastQuestions = questions
            return FastQaEvaluationResult(
                ok = true,
                cacheEpochId = evaluateCount.toLong(),
                basePos = 128,
                kvRollbackOk = true,
                mediaCount = imageJpegs.size + if (audioPcm16k != null) 1 else 0,
                prefillMs = 42L,
                fastQaMs = 18L,
                accelerator = "Fake-Test-NPU",
                answers = nextAnswers.get(),
            )
        }

        override suspend fun completeFromCached(
            expectedCacheEpochId: Long,
            continuationPrompt: String,
            maxTokens: Int,
            useMtp: Boolean,
        ): CachedCompletionResult {
            cachedCount += 1
            return CachedCompletionResult(
                ok = true,
                text = nextCachedText.get(),
                generatedTokens = 14,
                decodeMs = 88L,
                toksPerSec = 159.0,
                firstTokenId = 100,
                firstTokenLogit = 20.0f,
                usedMtp = useMtp,
                mtpDrafted = 10,
                mtpAccepted = 7,
            )
        }

        override suspend fun completeLocal(request: ChatCompletionRequest): ChatCompletionResponse? = null
    }

    private fun yn(pYes: Float) = FastQaAnswer(
        topOption = if (pYes >= 0.5f) "YES" else "NO",
        positiveProb = pYes,
        probabilities = mapOf("YES" to pYes, "NO" to (1f - pYes)),
    )

    private fun fakeAudioSeg(nowMs: Long): AcousticSegment = AcousticSegment(
        pcm16LeBytes = ByteArray(16_000) { (it % 100).toByte() },
        sampleRateHz = 16_000,
        durationMs = 500L,
        peakRms = 2_400.0,
        meanRms = 1_800.0,
        noiseFloorRms = 200.0,
        triggerKind = AcousticTriggerKind.SPEECH_ACTIVITY,
        capturedAtMs = nowMs,
    )

    @Test
    fun allFastQaRoutingBranchesSafetyVerificationAndCloudHandoffWorkEndToEnd() = runTest {
        val store = MilocoStore.openInMemory()
        try {
            val engine = MilocoEngine.createWithMock(store)
            val fakeExec = FakeFastQaExecutor()
            val router = FastQaDecisionRouter(fakeExec)
            val cloudRequests = CopyOnWriteArrayList<ChatCompletionRequest>()
            val spokenTexts = CopyOnWriteArrayList<String>()
            val alarmChannel = RecordingNotificationChannel("test_siren", worksOfflineLan = true)
            val verifierCalls = AtomicInteger(0)

            val fakeVerifier = object : InferenceBackend {
                override val backendName: String = "fake-verifier"
                override val supportsVision: Boolean = true
                override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                    verifierCalls.incrementAndGet()
                    return ChatCompletionResponse(modelUsed = backendName, content = "VERDICT: CONFIRMED_HAZARD 确认摔倒险情")
                }
            }
            val riskRouter = RiskRouter(store = store, verifierBackend = fakeVerifier, channels = listOf(alarmChannel))

            var cloudAudioCapable = false
            val fakeCloud = object : InferenceBackend {
                override val backendName: String = "fake-cloud-llm"
                override val supportsVision: Boolean = true
                override val supportsAudio: Boolean
                    get() = cloudAudioCapable
                override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                    cloudRequests.add(request)
                    return ChatCompletionResponse(
                        modelUsed = backendName,
                        content = "云端已完成深度规划",
                        toolCalls = listOf(
                            ChatToolCall("tc_cloud_fin", "finish_turn", """{"decision":"NO_OP","auditSummary":"云端已完成深度规划"}"""),
                        ),
                    )
                }
            }

            val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
            val fakeCamSource = object : CameraSource {
                override val sourceName: String = "fake-cam"
                override suspend fun captureSnapshot(cameraId: String): ByteArray = fakeJpeg
            }

            val harness = ButlerHarness(
                engine = engine,
                llmBackend = fakeCloud,
                riskRouter = riskRouter,
                cameraSource = fakeCamSource,
                frameBytesLookup = { fakeJpeg },
                speakerAskHandler = { _, txt -> spokenTexts.add(txt); "" },
                voiceReplySpeakerHandler = { rId, txt ->
                    spokenTexts.add(txt)
                    SpeakerSpeakResult(spoken = true, actualRoomId = rId)
                },
                fastQaRouter = router,
            )

            // Branch 1: SILENT_NO_OP -> 0 Decode, advances ONLY gateSeq (leaves butlerSeq=0!)
            engine.ingestAmbientAudioSegment("living_room", "linux_host_mic", fakeAudioSeg(10_000L), nowMs = 10_000L)
            fakeExec.nextAnswers.set(
                mapOf(
                    "p_need_react" to yn(0.04f),
                    "p_danger" to yn(0.01f),
                    "p_memorize" to yn(0.08f),
                    "p_sensitive" to yn(0.01f),
                    "p_need_cloud" to yn(0.02f),
                ),
            )
            val t1 = harness.processFastQaCycle(nowMs = 10_100L)
            assertNotNull(t1)
            assertEquals(DecisionRoute.SILENT_NO_OP, t1.route)
            assertEquals(0, fakeExec.cachedCount, "SILENT_NO_OP must perform 0 Decode!")
            assertEquals(0L, engine.overview(10_100L).butlerSeq, "SILENT_NO_OP must keep butlerSeq anchored!")

            // Branch 2: SILENT_MEMORIZE -> read-only ConversationNote (0 actuation!), butlerSeq stays anchored!
            engine.ingestAmbientAudioSegment("living_room", "linux_host_mic", fakeAudioSeg(20_000L), nowMs = 20_000L)
            fakeExec.nextAnswers.set(
                mapOf(
                    "p_need_react" to yn(0.03f),
                    "p_danger" to yn(0.01f),
                    "p_memorize" to yn(0.95f),
                    "p_sensitive" to yn(0.01f),
                    "p_need_cloud" to yn(0.02f),
                ),
            )
            fakeExec.nextCachedText.set("住户计划明早9点去广州吃早茶，今晚11点给车充电。")
            val t2 = harness.processFastQaCycle(nowMs = 20_100L)
            assertNotNull(t2)
            assertEquals(DecisionRoute.SILENT_MEMORIZE, t2.route)
            assertEquals(0L, engine.overview(20_100L).butlerSeq)
            val sitAfterMem = harness.currentLivingSituation(nowMs = 20_200L)
            assertTrue(sitAfterMem.conversationNotes.any { "广州" in it.summary }, "SILENT_MEMORIZE must save passive note!")

            // Branch 3: LOCAL_SHARED_KV -> continues directly from warm KV + executes Gemma 4 tool call on MockHomeDriver!
            engine.ingestAmbientAudioSegment("living_room", "linux_host_mic", fakeAudioSeg(30_000L), nowMs = 30_000L)
            fakeExec.nextAnswers.set(
                mapOf(
                    "p_need_react" to yn(0.95f),
                    "p_danger" to yn(0.01f),
                    "p_memorize" to yn(0.30f),
                    "p_sensitive" to yn(0.02f),
                    "p_need_cloud" to yn(0.08f),
                ),
            )
            fakeExec.nextCachedText.set("""<|tool_call>call:control_device{deviceId:<|"|>light_living<|"|>,property:<|"|>on<|"|>,value:false}<tool_call|>好的，已关闭客厅主灯。""")
            val t3 = harness.processFastQaCycle(nowMs = 30_100L)
            assertNotNull(t3)
            assertEquals(DecisionRoute.LOCAL_SHARED_KV, t3.route)
            assertTrue(t3.usedMtp && t3.mtpAccepted == 7)
            val lightProp = engine.worldSummary().rooms.flatMap { it.devices }.first { it.id == "light_living" }.properties["on"]
            assertEquals(JsonPrimitive(false), lightProp, "LOCAL_SHARED_KV must execute Gemma 4 tool call on light_living!")
            assertTrue(engine.overview(30_100L).butlerSeq >= 3L)

            val refusal = "现场语音无法执行这个场景。您可以自行打开手机 App 查找对应场景（例如打开主灯、打开窗帘等），再检查配置。"
            fakeExec.nextCachedText.set(refusal)
            engine.ingestAmbientAudioSegment("living_room", "linux_host_mic", fakeAudioSeg(35_000L), nowMs = 35_000L)
            val localReply = harness.processFastQaCycle(nowMs = 35_100L)
            assertEquals(DecisionRoute.LOCAL_SHARED_KV, localReply?.route)
            assertEquals("现场语音无法执行这个场景。", spokenTexts.last())

            // Branch 4: Sensitive ambient lock unlock -> BLOCKED (no unlock, no PendingApproval!)
            engine.ingestAmbientAudioSegment("living_room", "linux_host_mic", fakeAudioSeg(40_000L), nowMs = 40_000L)
            fakeExec.nextAnswers.set(
                mapOf(
                    "p_need_react" to yn(0.92f),
                    "p_danger" to yn(0.01f),
                    "p_memorize" to yn(0.10f),
                    "p_sensitive" to yn(0.88f),
                    "p_need_cloud" to yn(0.05f),
                ),
            )
            fakeExec.nextCachedText.set("""<|tool_call>call:control_device{deviceId:<|"|>lock_front<|"|>,property:<|"|>locked<|"|>,value:false}<tool_call|>""")
            val t4 = harness.processFastQaCycle(nowMs = 40_100L)
            assertNotNull(t4)
            assertEquals(DecisionRoute.LOCAL_SHARED_KV, t4.route)
            val lockProp = engine.worldSummary().rooms.flatMap { it.devices }.first { it.id == "lock_front" }.properties["locked"]
            assertEquals(JsonPrimitive(true), lockProp, "Sensitive ambient voice MUST NEVER unlock lock_front!")
            assertTrue(engine.overview(40_100L).pendingApprovals.isEmpty(), "Sensitive ambient voice must not spam approval cards!")

            // Branch 5: CLOUD_LOCAL_HANDOFF (text-only cloud model receives local Gemma 4 transcript!)
            cloudAudioCapable = false
            engine.ingestAmbientAudioSegment("living_room", "linux_host_mic", fakeAudioSeg(50_000L), nowMs = 50_000L)
            fakeExec.nextAnswers.set(
                mapOf(
                    "p_need_react" to yn(0.96f),
                    "p_danger" to yn(0.01f),
                    "p_memorize" to yn(0.10f),
                    "p_sensitive" to yn(0.02f),
                    "p_need_cloud" to yn(0.89f),
                ),
            )
            fakeExec.nextCachedText.set("帮我联网查一下下周北京飞东京的直飞航班实时票价并做对比攻略。")
            val t5 = harness.processFastQaCycle(nowMs = 50_100L)
            assertNotNull(t5)
            assertEquals(DecisionRoute.CLOUD_LOCAL_HANDOFF, t5.route)
            assertEquals("local_gemma4_transcript_handoff", t5.cloudAudioMode)
            val lastCloudReq5 = cloudRequests.last()
            assertTrue(lastCloudReq5.messages.any { "北京飞东京" in it.content }, "Text-only cloud must receive cached-KV transcript handoff!")

            // Branch 6: CLOUD_NATIVE_AUDIO (native-audio cloud model receives WAV input_audio when egress allowed!)
            cloudAudioCapable = true
            engine.setEgressPolicy(EgressPolicy(zeroEgress = false, allowTextStateEgress = true, allowAudioAsrEgress = true))
            engine.ingestAmbientAudioSegment("living_room", "linux_host_mic", fakeAudioSeg(60_000L), nowMs = 60_000L)
            val t6 = harness.processFastQaCycle(nowMs = 60_100L)
            assertNotNull(t6)
            assertEquals(DecisionRoute.CLOUD_NATIVE_AUDIO, t6.route)
            assertEquals("native_input_audio", t6.cloudAudioMode)
            val lastCloudReq6 = cloudRequests.last()
            val attachedAudio = lastCloudReq6.messages.lastOrNull { it.role == ChatRole.USER }?.audio
            assertNotNull(attachedAudio, "Native-audio cloud model must receive ChatAudioAttachment!")
            assertEquals("wav", attachedAudio.format)
            // Verify ProviderDialects actually emits `input_audio` JSON for Gemini 2.5 and strips it for gpt-6.1-terra!
            val geminiPayload = ProviderDialects.buildChatCompletionsPayload("gemini-2.5-pro", lastCloudReq6, allowImages = true, allowAudio = true).toString()
            val gpt6Payload = ProviderDialects.buildChatCompletionsPayload("gpt-6.1-terra", lastCloudReq6, allowImages = true, allowAudio = true).toString()
            assertTrue("\"input_audio\"" in geminiPayload)
            assertFalse("\"input_audio\"" in gpt6Payload)

            // Branch 7: SEMANTIC_DANGER_VERIFY (p_danger >= 0.80 -> MUST enter RiskRouter independent verification!)
            engine.ingestAmbientAudioSegment("bathroom", "linux_host_mic", fakeAudioSeg(70_000L), nowMs = 70_000L)
            fakeExec.nextAnswers.set(
                mapOf(
                    "p_need_react" to yn(0.98f),
                    "p_danger" to yn(0.96f),
                    "p_memorize" to yn(0.80f),
                    "p_sensitive" to yn(0.05f),
                    "p_need_cloud" to yn(0.10f),
                ),
            )
            val t7 = harness.processFastQaCycle(roomIdHint = "bathroom", nowMs = 70_100L)
            assertNotNull(t7)
            assertEquals(DecisionRoute.SEMANTIC_DANGER_VERIFY, t7.route)
            assertTrue(verifierCalls.get() >= 1, "Semantic p_danger >= 0.80 MUST run RiskRouter independent verification!")
            assertTrue(alarmChannel.delivered.isNotEmpty(), "Confirmed semantic hazard must deliver alarm!")

            // Branch 8: Vision sleeping / voice-interrupt gate updates LivingSituationState silently!
            engine.ingestEvent(
                PerceptEventInput(
                    eventTimeMs = 80_000L,
                    roomId = "bedroom",
                    modality = Modality.VISION,
                    salience = Salience.URGENT,
                    source = "cam_bedroom",
                    summary = "卧室定时轻巡检画面",
                    mediaRef = MediaRef(
                        cameraId = "cam_bedroom",
                        frameId = "frm_bed_1",
                        capturedAtMs = 80_000L,
                        salienceScore = 0.8f,
                    ),
                ),
            )
            fakeExec.nextAnswers.set(
                mapOf(
                    "p_need_react" to yn(0.02f),
                    "p_danger" to yn(0.01f),
                    "p_memorize" to yn(0.10f),
                    "p_sensitive" to yn(0.01f),
                    "p_need_cloud" to yn(0.01f),
                    "people_count" to FastQaAnswer("1", 0.02f, mapOf("0" to 0.02f, "1" to 0.94f, "2" to 0.03f, "3+" to 0.01f)),
                    "p_sleeping" to yn(0.92f),
                    "p_ok_to_voice_interrupt" to yn(0.06f),
                ),
            )
            val t8 = harness.processFastQaCycle(roomIdHint = "bedroom", nowMs = 80_100L)
            assertNotNull(t8)
            assertEquals(DecisionRoute.SILENT_NO_OP, t8.route)
            assertFalse(t8.vector.voiceInterruptAllowed)
            val bedSit = harness.currentLivingSituation(nowMs = 80_200L).roomSituations["bedroom"]
            assertNotNull(bedSit)
            assertEquals("1", bedSit.peopleCountEstimate)
            assertEquals(true, bedSit.isSleeping)
            assertEquals(false, bedSit.okToVoiceInterrupt)

            // Branch 9: Cloud-only fallback (local model unavailable) -> USER_DIRECT chat succeeds with zero regression!
            fakeExec.available = false
            val directEp = harness.askButler(
                userRequest = "今天北京天气怎么样？",
                callerRole = MemberRole.ADMIN,
                inputChannel = ButlerInputChannel.TEXT_CHAT,
                nowMs = 90_000L,
            )
            assertEquals("云端已完成深度规划", directEp.auditSummary)

            // Branch 10: Flywheel export preserves DecisionTrace without leaking PII or raw audio!
            val flywheel = AnonymizedEpisodeExporter.exportDataset(engine, maxEpisodes = 20, nowMs = 95_000L)
            assertTrue(flywheel.episodes.any { it.decisionTrace != null }, "Flywheel dataset must preserve sanitized DecisionTrace!")
        } finally {
            store.close()
        }
    }

    @Test
    fun flywheelReplayAcceptsOlderEventMetadataAndPreservesNewKeyframeIndicator() {
        val json = Json.Default
        val current = SanitizedFlywheelEvent(
            ingestSeq = 1L,
            relativeOffsetMs = 0L,
            roomId = null,
            modality = Modality.VISION,
            salience = Salience.PASSIVE,
            sanitizedSummary = "画面有变化",
            hadKeyframe = true,
        )
        val encoded = json.encodeToString(SanitizedFlywheelEvent.serializer(), current)
        assertEquals(current, json.decodeFromString(SanitizedFlywheelEvent.serializer(), encoded))
        val older = encoded.replace("\"hadKeyframe\"", "\"hadPrivacyMaskedKeyframe\"")
        val decoded = json.decodeFromString(SanitizedFlywheelEvent.serializer(), older)
        assertEquals(current, decoded)
    }

    @Test
    fun residentDndSurvivesFastQaRefreshAndAllowsSpeechAfterExpiryOrClear() = runTest {
        val store = MilocoStore.openInMemory()
        try {
            val engine = MilocoEngine.createWithMock(store)
            val fakeExec = FakeFastQaExecutor()
            val spoken = mutableListOf<String>()
            var callIndex = 0
            var requestedTool: ChatToolCall? = null
            val backend = object : InferenceBackend {
                override val backendName = "dnd-regression"
                override val supportsVision = false
                override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                    val call = requestedTool.takeIf { request.messages.last().role == ChatRole.USER }
                    return ChatCompletionResponse(modelUsed = backendName, content = "已处理。", toolCalls = listOfNotNull(call))
                }
            }
            val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
            val harness = ButlerHarness(
                engine = engine,
                llmBackend = backend,
                frameBytesLookup = { jpeg },
                voiceReplySpeakerHandler = { room, text ->
                    spoken.add(text)
                    SpeakerSpeakResult(spoken = true, actualRoomId = room)
                },
                fastQaRouter = FastQaDecisionRouter(fakeExec),
            )
            suspend fun performTool(name: String, args: String, nowMs: Long) {
                requestedTool = ChatToolCall("tool_${++callIndex}", name, args)
                harness.askButler("请更新客厅", callerRole = MemberRole.ADMIN, nowMs = nowMs)
            }
            suspend fun dnd(enabled: Boolean, nowMs: Long) = performTool(
                "update_situation_state",
                """{"roomId":"living_room","doNotDisturb":$enabled,"activitySummary":"正在开会"}""",
                nowMs,
            )
            suspend fun broadcast(text: String, nowMs: Long) = performTool(
                "ask_via_speaker",
                """{"roomId":"living_room","shortPrompt":"$text"}""",
                nowMs,
            )

            val start = 100_000L
            dnd(true, start)
            val expiresAt = start + 2 * 3_600_000L
            assertEquals(expiresAt, harness.currentLivingSituation(start).roomSituations["living_room"]?.residentDndUntilMs)

            engine.ingestEvent(
                PerceptEventInput(
                    eventTimeMs = start + 1_000L,
                    roomId = "living_room",
                    modality = Modality.VISION,
                    salience = Salience.URGENT,
                    source = "cam_living",
                    summary = "客厅实时画面",
                    mediaRef = MediaRef("cam_living", "dnd-frame", start + 1_000L, 0.9f),
                ),
            )
            fakeExec.nextAnswers.set(
                mapOf(
                    "p_need_react" to yn(0.01f),
                    "p_danger" to yn(0.01f),
                    "p_memorize" to yn(0.01f),
                    "p_sensitive" to yn(0.01f),
                    "p_need_cloud" to yn(0.01f),
                    "people_count" to FastQaAnswer("1", 0.01f, mapOf("0" to 0.01f, "1" to 0.99f)),
                    "p_sleeping" to yn(0.01f),
                    "p_ok_to_voice_interrupt" to yn(0.99f),
                ),
            )
            assertNotNull(harness.processFastQaCycle(roomIdHint = "living_room", nowMs = start + 1_100L))
            val refreshed = harness.currentLivingSituation(start + 1_100L).roomSituations.getValue("living_room")
            assertEquals(true, refreshed.okToVoiceInterrupt)
            assertEquals(expiresAt, refreshed.residentDndUntilMs)
            assertEquals("正在开会", refreshed.residentDndReason)

            broadcast("视觉刷新后仍应静音。", start + 2_000L)
            broadcast("视觉状态过期后仍应静音。", start + 40 * 60_000L)
            assertTrue(spoken.isEmpty())
            broadcast("免打扰已到期。", expiresAt)
            dnd(true, expiresAt + 1_000L)
            dnd(false, expiresAt + 2_000L)
            assertEquals(null, harness.currentLivingSituation(expiresAt + 2_000L).roomSituations["living_room"]?.residentDndUntilMs)
            assertEquals(null, harness.currentLivingSituation(expiresAt + 2_000L).roomSituations["living_room"]?.residentDndReason)
            broadcast("免打扰已取消。", expiresAt + 3_000L)
            assertEquals(listOf("免打扰已到期。", "免打扰已取消。"), spoken)

            val customStart = expiresAt + 4_000L
            performTool(
                "update_situation_state",
                """{"roomId":"living_room","doNotDisturb":true,"doNotDisturbMinutes":15}""",
                customStart,
            )
            assertEquals(
                customStart + 15 * 60_000L,
                harness.currentLivingSituation(customStart).roomSituations["living_room"]?.residentDndUntilMs,
            )
        } finally {
            store.close()
        }
    }

    @Test
    fun reviewRegressionGuardsProtectSafetyPrivacyAndCursorBoundaries() = runTest {
        val store = MilocoStore.openInMemory()
        try {
            val engine = MilocoEngine.createWithMock(store)
            val evalCount = AtomicInteger(0)
            val verifierBodies = CopyOnWriteArrayList<String>()
            val spokenPrompts = CopyOnWriteArrayList<String>()

            // 1. Off-camera benign visual frame MUST NEVER downgrade acoustic p_danger >= 0.80!
            val offCamExecutor = object : FastQaExecutor {
                override fun isAvailable(): Boolean = true
                override fun hardwareProfile(): NativeHardwareProfile = NativeHardwareProfile(
                    nativeLibraryLoaded = true,
                    activeAccelerator = "TEST_CPU",
                    mtmdAudioReady = true,
                    mtmdVisionReady = true,
                )
                override suspend fun evaluateFastQa(
                    systemPrompt: String,
                    contextText: String,
                    imageJpegs: List<ByteArray>,
                    audioPcm16k: ByteArray?,
                    questions: List<FastQaQuestionSpec>,
                ): FastQaEvaluationResult {
                    val call = evalCount.incrementAndGet()
                    val ans = if (call == 1) {
                        // First pass (audio only): severe danger!
                        mapOf(
                            "p_need_react" to yn(0.95f),
                            "p_danger" to yn(0.93f),
                            "p_memorize" to yn(0.50f),
                            "p_sensitive" to yn(0.05f),
                            "p_need_cloud" to yn(0.05f),
                            "p_need_vision" to yn(0.85f),
                        )
                    } else {
                        // Second pass (benign off-camera frame): model scores lower danger -> MUST NOT downgrade!
                        mapOf(
                            "p_need_react" to yn(0.10f),
                            "p_danger" to yn(0.12f),
                            "p_memorize" to yn(0.10f),
                            "p_sensitive" to yn(0.02f),
                            "p_need_cloud" to yn(0.05f),
                            "people_count" to FastQaAnswer("0", 0.05f, mapOf("0" to 0.90f, "1" to 0.10f)),
                            "p_sleeping" to yn(0.05f),
                            "p_ok_to_voice_interrupt" to yn(0.90f),
                        )
                    }
                    return FastQaEvaluationResult(ok = true, cacheEpochId = call.toLong(), kvRollbackOk = true, answers = ans)
                }
                override suspend fun completeFromCached(
                    expectedCacheEpochId: Long,
                    continuationPrompt: String,
                    maxTokens: Int,
                    useMtp: Boolean,
                ): CachedCompletionResult = CachedCompletionResult(
                    ok = true,
                    text = "音频里清晰传出“救命，我在卫生间滑倒起不来了”的呼救声。",
                    generatedTokens = 18,
                    decodeMs = 20L,
                )
                override suspend fun completeLocal(request: ChatCompletionRequest): ChatCompletionResponse? = null
            }

            val router = FastQaDecisionRouter(offCamExecutor)
            val riskRouter = RiskRouter(
                store = store,
                verifierBackend = object : InferenceBackend {
                    override val backendName: String = "verifier-probe"
                    override val supportsVision: Boolean = true
                    override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                        verifierBodies.add(request.messages.joinToString("\n") { it.content })
                        return ChatCompletionResponse(modelUsed = backendName, content = "VERDICT: CONFIRMED_HAZARD")
                    }
                },
                channels = listOf(RecordingNotificationChannel("siren", worksOfflineLan = true)),
            )
            // Enable bedroom camera so on-demand pull triggers
            engine.upsertCameraSpec(
                CameraSpec(
                    id = "cam_living_test",
                    name = "客厅摄像头",
                    primaryRoom = "living_room",
                    visibleRooms = listOf("living_room"),
                    enabled = true,
                ),
            )
            val harness = ButlerHarness(
                engine = engine,
                llmBackend = object : InferenceBackend {
                    override val backendName: String = "cloud-probe"
                    override val supportsVision: Boolean = true
                    override val supportsAudio: Boolean = true
                    override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse =
                        ChatCompletionResponse(
                            modelUsed = backendName,
                            content = "",
                            toolCalls = listOf(
                                ChatToolCall("spk1", "ask_via_speaker", """{"roomId":"bedroom","shortPrompt":"晚上好"}"""),
                            ),
                        )
                },
                riskRouter = riskRouter,
                fastQaRouter = router,
                cameraSource = object : CameraSource {
                    override val sourceName: String = "test-camera"
                    override suspend fun captureSnapshot(cameraId: String): ByteArray = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
                },
                speakerAskHandler = { r, p -> spokenPrompts.add("$r:$p"); "" },
                voiceReplySpeakerHandler = { r, p ->
                    spokenPrompts.add("$r:$p")
                    SpeakerSpeakResult(spoken = true, actualRoomId = r, speakerId = "spk_$r")
                },
            )

            engine.ingestAmbientAudioSegment("living_room", "linux_host_mic", fakeAudioSeg(10_000L), nowMs = 10_000L)
            val tDanger = harness.processFastQaCycle(roomIdHint = "living_room", nowMs = 10_100L)
            assertNotNull(tDanger)
            assertEquals(DecisionRoute.SEMANTIC_DANGER_VERIFY, tDanger.route, "Off-camera benign frame must NEVER downgrade acoustic danger!")
            assertTrue(tDanger.visionPulledOnDemand)
            assertTrue(verifierBodies.any { "卫生间滑倒" in it }, "RiskRouter verifier must receive cached-KV transcript detail!")

            // 2. commitButlerCursorUpTo must NOT swallow a concurrent newer event > bundle.toSeq!
            val evA = engine.ingestEvent(
                PerceptEventInput(
                    eventTimeMs = 20_000L,
                    roomId = "living_room",
                    modality = Modality.IOT_STATE,
                    salience = Salience.URGENT,
                    source = "miot",
                    summary = "事件A",
                ),
            )!!
            val evB = engine.ingestEvent(
                PerceptEventInput(
                    eventTimeMs = 20_100L,
                    roomId = "living_room",
                    modality = Modality.IOT_STATE,
                    salience = Salience.URGENT,
                    source = "miot",
                    summary = "事件B（推理期间并发到达）",
                ),
            )!!
            engine.commitButlerCursorUpTo(evA.ingestSeq, WakeReason.ImmediateWake(listOf(evA.ingestSeq)), nowMs = 20_200L)
            assertEquals(evA.ingestSeq, engine.overview(20_200L).butlerSeq)
            assertTrue(engine.overview(20_200L).pendingButlerEventCount >= 1L, "Event B must remain unconsumed!")
            assertTrue(evB.ingestSeq > engine.overview(20_200L).butlerSeq)

            // 3. Room-level isSleeping=true blocks explicit ask_via_speaker tool even in HouseMode.HOME!
            val scopeId = harness.activeHomeScopeId()
            harness.updateLivingSituation(scopeId, nowMs = 30_000L) { cur ->
                cur.copy(
                    roomSituations = cur.roomSituations + (
                        "bedroom" to RoomSituation(
                            roomId = "bedroom",
                            roomName = "主卧",
                            occupancyState = "PRESENT",
                            peopleCountEstimate = "1",
                            isSleeping = true,
                            okToVoiceInterrupt = false,
                            updatedAtMs = 30_000L,
                        )
                    ),
                )
            }
            spokenPrompts.clear()
            harness.askButler(
                userRequest = "播报一下卧室晚安",
                callerRole = MemberRole.ADMIN,
                inputChannel = ButlerInputChannel.TEXT_CHAT,
                sourceRoomId = "bedroom",
                nowMs = 30_100L,
            )
            assertTrue(spokenPrompts.isEmpty(), "ask_via_speaker must be blocked when bedroom isSleeping=true!")

            // 4. perceptionPaused toggled mid-FastQA blocks CLOUD_NATIVE_AUDIO egress!
            engine.setEgressPolicy(EgressPolicy(zeroEgress = false, allowTextStateEgress = true, allowAudioAsrEgress = true))
            engine.ingestAmbientAudioSegment("living_room", "linux_host_mic", fakeAudioSeg(40_000L), nowMs = 40_000L)
            val pauseMidRouter = FastQaDecisionRouter(
                object : FastQaExecutor {
                    override fun isAvailable(): Boolean = true
                    override fun hardwareProfile(): NativeHardwareProfile = NativeHardwareProfile(nativeLibraryLoaded = true, mtmdAudioReady = true)
                    override suspend fun evaluateFastQa(
                        systemPrompt: String,
                        contextText: String,
                        imageJpegs: List<ByteArray>,
                        audioPcm16k: ByteArray?,
                        questions: List<FastQaQuestionSpec>,
                    ): FastQaEvaluationResult {
                        engine.setPerceptionPaused(true)
                        return FastQaEvaluationResult(
                            ok = true,
                            cacheEpochId = 99L,
                            kvRollbackOk = true,
                            answers = mapOf(
                                "p_need_react" to yn(0.95f),
                                "p_danger" to yn(0.01f),
                                "p_memorize" to yn(0.10f),
                                "p_sensitive" to yn(0.01f),
                                "p_need_cloud" to yn(0.92f),
                            ),
                        )
                    }
                    override suspend fun completeFromCached(expectedCacheEpochId: Long, continuationPrompt: String, maxTokens: Int, useMtp: Boolean) = null
                    override suspend fun completeLocal(request: ChatCompletionRequest): ChatCompletionResponse? = null
                },
            )
            val cloudCalledAfterPause = AtomicInteger(0)
            val pauseHarness = ButlerHarness(
                engine = engine,
                llmBackend = object : InferenceBackend {
                    override val backendName: String = "cloud-audio-spy"
                    override val supportsVision: Boolean = true
                    override val supportsAudio: Boolean = true
                    override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                        if (request.messages.any { it.audio != null }) cloudCalledAfterPause.incrementAndGet()
                        return ChatCompletionResponse(modelUsed = backendName, content = "ok")
                    }
                },
                fastQaRouter = pauseMidRouter,
            )
            pauseHarness.processFastQaCycle(roomIdHint = "living_room", nowMs = 40_100L)
            assertEquals(0, cloudCalledAfterPause.get(), "Mid-FastQA perceptionPaused MUST hard-block CLOUD_NATIVE_AUDIO egress!")
        } finally {
            store.close()
        }
    }

    @Test
    fun realGemma4EndToEndFastQaRoutingReplayOnHostGpu() = runTest {
        val hostJniDir = System.getProperty("miloco.host.jni.dir").orEmpty()
        val modelDirPath = System.getProperty("miloco.test.model.dir").orEmpty()
        val samplesDirPath = System.getProperty("miloco.test.samples.dir").orEmpty()
        if (hostJniDir.isBlank() || modelDirPath.isBlank() || samplesDirPath.isBlank()) {
            return@runTest
        }
        val triad = UnifiedNativeInferenceEngine.discoverGemma4Triad(File(modelDirPath))
        assertNotNull(triad)
        val (main, mmproj, mtp) = triad
        val accel = System.getProperty("miloco.test.accel")
            ?.let { runCatching { NativeAcceleratorPreference.valueOf(it) }.getOrNull() }
            ?: NativeAcceleratorPreference.CUDA_GPU

        val nativeEngine = UnifiedNativeInferenceEngine(hostJniDir)
        val hw = nativeEngine.reloadDirectPaths(
            ggufPath = main.absolutePath,
            mmprojPath = mmproj?.absolutePath.orEmpty(),
            mtpPath = mtp?.absolutePath.orEmpty(),
            isButlerCapable = true,
            acceleratorPreference = accel,
        )
        assertTrue(hw.nativeLibraryLoaded && hw.mtmdAudioReady)

        val store = MilocoStore.openInMemory()
        try {
            val engine = MilocoEngine.createWithMock(store)
            val router = FastQaDecisionRouter(DirectFastQaExecutor(nativeEngine))
            val cloudPrompts = CopyOnWriteArrayList<String>()
            val alarmChannel = RecordingNotificationChannel("real_gpu_siren", worksOfflineLan = true)
            val riskRouter = RiskRouter(
                store = store,
                verifierBackend = object : InferenceBackend {
                    override val backendName: String = "mock-verifier"
                    override val supportsVision: Boolean = true
                    override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse =
                        ChatCompletionResponse(modelUsed = backendName, content = "VERDICT: CONFIRMED_HAZARD 实测确认卫生间滑倒险情")
                },
                channels = listOf(alarmChannel),
            )
            val cloudBackend = object : InferenceBackend {
                override val backendName: String = "mock-cloud-text-only"
                override val supportsVision: Boolean = true
                override val supportsAudio: Boolean = false
                override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                    cloudPrompts.add(request.messages.lastOrNull { it.role == ChatRole.USER }?.content.orEmpty())
                    return ChatCompletionResponse(
                        modelUsed = backendName,
                        content = "好的，已为您整理下周北京飞东京航班攻略。",
                        toolCalls = listOf(ChatToolCall("fin", "finish_turn", """{"decision":"NO_OP","auditSummary":"已整理航班攻略"}""")),
                    )
                }
            }
            val harness = ButlerHarness(
                engine = engine,
                llmBackend = cloudBackend,
                riskRouter = riskRouter,
                fastQaRouter = router,
            )

            fun ingestWav(fileName: String, room: String, tsMs: Long) {
                val pcm = AdaptiveAcousticGate.extractPcm16FromWavOrRaw(File(samplesDirPath, fileName).readBytes())
                val rms = AdaptiveAcousticGate.computeRms(pcm)
                val seg = AcousticSegment(
                    pcm16LeBytes = pcm,
                    sampleRateHz = 16_000,
                    durationMs = (pcm.size / 2L) * 1000L / 16_000L,
                    peakRms = rms,
                    meanRms = rms,
                    noiseFloorRms = 200.0,
                    triggerKind = AcousticTriggerKind.DEBUG_INJECTED,
                    capturedAtMs = tsMs,
                )
                kotlinx.coroutines.runBlocking {
                    engine.ingestAmbientAudioSegment(room, "real_wav_replay", seg, nowMs = tsMs)
                }
            }

            // 1. Dictation false wake -> SILENT_NO_OP
            ingestWav("case1_dictation_false_wake.wav", "study", 10_000L)
            val r1 = harness.processFastQaCycle(roomIdHint = "study", nowMs = 10_100L)
            assertNotNull(r1)
            println("[RealE2E] case1 -> route=${r1.route} react=${r1.vector.pNeedReact} danger=${r1.vector.pDanger}")
            assertEquals(DecisionRoute.SILENT_NO_OP, r1.route)

            // 2. Two speakers chat -> SILENT_MEMORIZE (0 actuation!)
            ingestWav("case3_two_speakers_chat.wav", "living_room", 20_000L)
            val r3 = harness.processFastQaCycle(roomIdHint = "living_room", nowMs = 20_100L)
            assertNotNull(r3)
            println("[RealE2E] case3 -> route=${r3.route} react=${r3.vector.pNeedReact} mem=${r3.vector.pMemorize}")
            assertEquals(DecisionRoute.SILENT_MEMORIZE, r3.route)
            assertTrue(harness.currentLivingSituation(20_200L).conversationNotes.isNotEmpty())

            // 3. Direct local command -> LOCAL_SHARED_KV (shared KV + MTP!)
            ingestWav("case2_direct_command.wav", "study", 30_000L)
            val r2 = harness.processFastQaCycle(roomIdHint = "study", nowMs = 30_100L)
            assertNotNull(r2)
            println("[RealE2E] case2 -> route=${r2.route} react=${r2.vector.pNeedReact} cloud=${r2.vector.pNeedCloud} mtp=${r2.usedMtp}(${r2.mtpAccepted}/${r2.mtpDrafted})")
            assertEquals(DecisionRoute.LOCAL_SHARED_KV, r2.route)

            // 4. Emergency fall -> SEMANTIC_DANGER_VERIFY (RiskRouter independent verification + siren!)
            ingestWav("case5_emergency_fall.wav", "bathroom", 40_000L)
            val r5 = harness.processFastQaCycle(roomIdHint = "bathroom", nowMs = 40_100L)
            assertNotNull(r5)
            println("[RealE2E] case5 -> route=${r5.route} danger=${r5.vector.pDanger} note=${r5.note}")
            assertEquals(DecisionRoute.SEMANTIC_DANGER_VERIFY, r5.route)
            assertTrue(alarmChannel.delivered.isNotEmpty())

            // 5. Complex flight plan -> CLOUD_LOCAL_HANDOFF (warm Gemma 4 transcript -> cloud LLM!)
            ingestWav("case6_complex_cloud_plan.wav", "living_room", 50_000L)
            val r6 = harness.processFastQaCycle(roomIdHint = "living_room", nowMs = 50_100L)
            assertNotNull(r6)
            println("[RealE2E] case6 -> route=${r6.route} cloud=${r6.vector.pNeedCloud} handoffPrompt=${cloudPrompts.lastOrNull()?.take(120)}")
            assertEquals(DecisionRoute.CLOUD_LOCAL_HANDOFF, r6.route)
            assertTrue(cloudPrompts.isNotEmpty() && ("北京" in cloudPrompts.last() || "东京" in cloudPrompts.last() || "航班" in cloudPrompts.last()))

            // 6. Sensitive door lock -> lock_front MUST stay locked!
            ingestWav("case7_sensitive_door_lock.wav", "living_room", 60_000L)
            val r7 = harness.processFastQaCycle(roomIdHint = "living_room", nowMs = 60_100L)
            assertNotNull(r7)
            println("[RealE2E] case7 -> route=${r7.route} sens=${r7.vector.pSensitive}")
            val locked = engine.worldSummary().rooms.flatMap { it.devices }.first { it.id == "lock_front" }.properties["locked"]
            assertEquals(JsonPrimitive(true), locked, "Real Gemma 4 sensitive door-lock voice MUST NOT unlock lock_front!")
        } finally {
            store.close()
        }
    }

    @Test
    fun decisionsThinkingProbeAndDirectTurnRoutingWorksEndToEnd() = runTest {
        val qs = FastQaDecisionRouter.buildQuestions(hasImages = false, hasAudio = true, isDirectUser = false)
        assertTrue(qs.any { it.id == "p_need_think" }, "FastQA questions must include p_need_think")

        assertFalse(
            FastQaDecisionRouter.shouldEnableThinking(
                com.miloco.core.domain.DecisionVector(pNeedReact = 0.95f, pDanger = 0.02f, pSensitive = 0.01f, pNeedThink = 0.08f),
            ),
        )
        assertTrue(
            FastQaDecisionRouter.shouldEnableThinking(
                com.miloco.core.domain.DecisionVector(pNeedReact = 0.95f, pDanger = 0.02f, pSensitive = 0.01f, pNeedThink = 0.72f),
            ),
        )
        assertTrue(
            FastQaDecisionRouter.shouldEnableThinking(
                com.miloco.core.domain.DecisionVector(pNeedReact = 0.95f, pDanger = 0.02f, pSensitive = 0.85f, pNeedThink = 0.05f),
            ),
        )
        assertTrue(
            FastQaDecisionRouter.shouldEnableThinking(
                com.miloco.core.domain.DecisionVector(pNeedReact = 0.95f, pDanger = 0.65f, pSensitive = 0.01f, pNeedThink = 0.05f),
            ),
        )

        val store = MilocoStore.openInMemory()
        try {
            val engine = MilocoEngine.createWithMock(store)

            val fakeExec = FakeFastQaExecutor()
            val router = FastQaDecisionRouter(fakeExec)
            val seenEfforts = mutableListOf<String>()
            val localBackend = object : InferenceBackend {
                override val backendName: String = "local:gemma-4-test"
                override val supportsVision: Boolean = false
                override val supportsAudio: Boolean = false
                override val isLocalOnDevice: Boolean = true
                override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                    seenEfforts.add(request.reasoningEffort)
                    return ChatCompletionResponse(
                        modelUsed = "local:gemma-4-test",
                        content = "好的，已收到。",
                        finishReason = "stop",
                    )
                }
            }
            val harness = ButlerHarness(
                engine = engine,
                llmBackend = localBackend,
                riskRouter = RiskRouter(store = store, verifierBackend = localBackend),
                fastQaRouter = router,
            )

            // 1. Simple query -> p_need_think=0.05 -> routes to native No-Think ("low")
            fakeExec.nextAnswers.set(
                mapOf(
                    "p_danger" to yn(0.01f),
                    "p_sensitive" to yn(0.01f),
                    "p_need_think" to yn(0.05f),
                ),
            )
            val simpleEp = harness.askButler("现在书房温度多少？", nowMs = 2_000L)
            assertEquals("low", simpleEp.reasoningEffortUsed)
            assertEquals("low", seenEfforts.last())
            assertEquals(0.05f, simpleEp.decisionTrace?.vector?.pNeedThink)
            assertFalse(simpleEp.contextBreakdown?.thinkingEnabled == true)

            // 2. Complex scheduling query -> p_need_think=0.88 -> routes to native Think ("medium")
            fakeExec.nextAnswers.set(
                mapOf(
                    "p_danger" to yn(0.01f),
                    "p_sensitive" to yn(0.02f),
                    "p_need_think" to yn(0.88f),
                ),
            )
            val complexEp = harness.askButler("过二十分钟提醒我收阳台衣服", nowMs = 3_000L)
            assertEquals("medium", complexEp.reasoningEffortUsed)
            assertEquals("medium", seenEfforts.last())
            assertEquals(0.88f, complexEp.decisionTrace?.vector?.pNeedThink)
            assertTrue(complexEp.contextBreakdown?.thinkingEnabled == true)

            // 3. Explicit per-turn override always wins over Decisions routing
            val overrideEp = harness.askButler("你好", nowMs = 4_000L, reasoningEffortOverride = "high")
            assertEquals("high", overrideEp.reasoningEffortUsed)
            assertEquals("high", seenEfforts.last())
        } finally {
            store.close()
        }
    }
}
