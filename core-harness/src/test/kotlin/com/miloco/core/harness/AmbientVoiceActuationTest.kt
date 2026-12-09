package com.miloco.core.harness

import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.ChatRole
import com.miloco.core.domain.ChatToolCall
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.SchedulerConfig
import com.miloco.core.domain.TokenUsage
import com.miloco.core.domain.TurnDecision
import com.miloco.core.fusion.AcousticSegment
import com.miloco.core.fusion.AcousticTriggerKind
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.inference.CachedCompletionResult
import com.miloco.core.inference.FastQaAnswer
import com.miloco.core.inference.FastQaEvaluationResult
import com.miloco.core.inference.FastQaQuestionSpec
import com.miloco.core.inference.NativeHardwareProfile
import com.miloco.core.storage.MilocoStore
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AmbientVoiceActuationTest {

    private fun fakePcm16k(durationMs: Long = 1_500L): ByteArray {
        val sampleCount = ((16_000L * durationMs) / 1000L).toInt()
        val bytes = ByteArray(sampleCount * 2)
        for (i in 0 until sampleCount) {
            val v = if ((i / 16) % 2 == 0) 2000 else -2000
            bytes[i * 2] = (v and 0xFF).toByte()
            bytes[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        return bytes
    }

    private fun fakeFastQaExecutor(
        kvRollbackOk: Boolean,
        verbatimTranscript: String?,
        needThink: Float = 0.03f,
        onCachedDecode: () -> Unit = {},
    ): FastQaExecutor = object : FastQaExecutor {
        override fun isAvailable(): Boolean = true
        override fun isAvailableForAudio(): Boolean = true
        override fun hardwareProfile(): NativeHardwareProfile = NativeHardwareProfile(
            nativeLibraryLoaded = true,
            loadedButlerModelFile = "gemma-4-E4B-it-Q4_0.gguf",
            mtmdVisionReady = true,
            mtmdAudioReady = true,
        )

        override suspend fun evaluateFastQa(
            systemPrompt: String,
            contextText: String,
            imageJpegs: List<ByteArray>,
            audioPcm16k: ByteArray?,
            questions: List<FastQaQuestionSpec>,
        ): FastQaEvaluationResult {
            val answers = questions.associate { q ->
                val yesProb = when (q.id) {
                    "p_need_react" -> 0.92f
                    "p_need_cloud" -> 0.02f
                    "p_need_think" -> needThink
                    else -> 0.01f
                }
                q.id to FastQaAnswer(
                    topOption = if (yesProb >= 0.5f) q.options.first() else q.options.last(),
                    positiveProb = yesProb,
                    probabilities = mapOf(q.options.first() to yesProb, q.options.last() to (1f - yesProb)),
                )
            }
            return FastQaEvaluationResult(
                ok = true,
                accelerator = "TestNPU",
                mediaCount = if (audioPcm16k != null) 1 else 0,
                prefillMs = 120L,
                fastQaMs = 80L,
                kvRollbackOk = kvRollbackOk,
                cacheEpochId = 42L,
                answers = answers,
            )
        }

        override suspend fun completeFromCached(
            expectedCacheEpochId: Long,
            continuationPrompt: String,
            maxTokens: Int,
            useMtp: Boolean,
        ): CachedCompletionResult? {
            onCachedDecode()
            if (verbatimTranscript == null) return null
            return CachedCompletionResult(
                ok = true,
                text = verbatimTranscript,
                decodeMs = 95L,
                usedMtp = true,
                mtpDrafted = 10,
                mtpAccepted = 8,
            )
        }

        override suspend fun completeLocal(request: ChatCompletionRequest): ChatCompletionResponse? = null
    }

    @Test
    fun localAmbientAudioRunsDirectInNoThinkAndExecutesTheDeviceCall() = runTest {
        val store = MilocoStore.openInMemory()
        try {
            val engine = MilocoEngine.createWithMock(store, SchedulerConfig(periodicTickSecs = 60))
            engine.setEgressPolicy(EgressPolicy(zeroEgress = true))
            val capturedRequests = mutableListOf<ChatCompletionRequest>()
            val backend = object : InferenceBackend {
                override val backendName: String = "local:gemma-4-E4B-it-Q4_0.gguf"
                override val isLocalOnDevice: Boolean = true
                override val prefersLocalInference: Boolean = true
                override val supportsVision: Boolean = true
                override val supportsAudio: Boolean = true
                override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                    capturedRequests.add(request)
                    return if (capturedRequests.size == 1) {
                        ChatCompletionResponse(
                            content = "",
                            toolCalls = listOf(
                                ChatToolCall(
                                    id = "tc_ac_1",
                                    name = "control_device",
                                    argumentsJson = """{"deviceId":"ac_living","property":"on","value":true,"reason":"住户语音打开空调"}""",
                                ),
                            ),
                            usage = TokenUsage(100, 80, 20, 120),
                            modelUsed = backendName,
                        )
                    } else {
                        ChatCompletionResponse(
                            content = "好的，客厅空调已打开。",
                            usage = TokenUsage(120, 100, 10, 130),
                            modelUsed = backendName,
                        )
                    }
                }
            }
            val router = FastQaDecisionRouter(
                executor = fakeFastQaExecutor(
                    kvRollbackOk = true,
                    verbatimTranscript = "原话：「管家，帮我把客厅空调打开。」",
                    onCachedDecode = { error("Direct local audio must not decode an intermediate transcript") },
                ),
            )
            val harness = ButlerHarness(
                engine = engine,
                llmBackend = backend,
                fastQaRouter = router,
                defaultReasoningEffortProvider = { "low" },
            )

            val nowMs = 1_765_300_000_000L
            val trace = harness.ingestAndProcessFastQaCycle(
                ingestBlock = {
                    engine.ingestAmbientAudioSegment(
                        roomId = "living_room",
                        sourceId = "test_mic",
                        segment = AcousticSegment(
                            pcm16LeBytes = fakePcm16k(),
                            sampleRateHz = 16_000,
                            durationMs = 1_500L,
                            peakRms = 2000.0,
                            meanRms = 1400.0,
                            noiseFloorRms = 120.0,
                            triggerKind = AcousticTriggerKind.DEBUG_INJECTED,
                            capturedAtMs = nowMs,
                        ),
                        nowMs = nowMs,
                    )
                },
                roomIdHint = "living_room",
                nowMs = nowMs,
            )

            assertEquals("local_gemma4_native_audio_direct", trace?.cloudAudioMode)
            assertTrue(capturedRequests.isNotEmpty())
            val firstReq = capturedRequests.first()
            val attachment = assertNotNull(firstReq.messages.last { it.role == ChatRole.USER }.audio)
            assertEquals("pcm16", attachment.format)
            assertContentEquals(fakePcm16k(), java.util.Base64.getDecoder().decode(attachment.base64Data))
            assertEquals("low", firstReq.reasoningEffort)
            val ep = store.listRecentEpisodes(limit = 1).first()
            val ref = assertNotNull(ep.audioRefId)
            assertContentEquals(fakePcm16k(), harness.audioCache.readAudioPcm(ref, nowMs))
            assertEquals(ref, store.listSessionTurns().single().audioRefId)
            val acOn = engine.worldSummary().rooms.flatMap { it.devices }.first { it.id == "ac_living" }.properties["on"]
            assertEquals(JsonPrimitive(true), acOn, "AC must be physically turned on")
        } finally {
            store.close()
        }
    }

    @Test
    fun complexVoiceCommandUsesFastQaThinkingDecisionWithoutWarmRollback() = runTest {
        val store = MilocoStore.openInMemory()
        try {
            val engine = MilocoEngine.createWithMock(store, SchedulerConfig(periodicTickSecs = 60))
            engine.setEgressPolicy(EgressPolicy(zeroEgress = true))
            val capturedRequests = mutableListOf<ChatCompletionRequest>()
            val backend = object : InferenceBackend {
                override val backendName: String = "local:gemma-4-E4B-it-Q4_0.gguf"
                override val isLocalOnDevice: Boolean = true
                override val prefersLocalInference: Boolean = true
                override val supportsVision: Boolean = true
                override val supportsAudio: Boolean = true
                override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                    capturedRequests.add(request)
                    return ChatCompletionResponse(
                        content = "客厅现在 24 度。",
                        usage = TokenUsage(100, 0, 10, 110),
                        modelUsed = backendName,
                    )
                }
            }
            val router = FastQaDecisionRouter(
                executor = fakeFastQaExecutor(
                    kvRollbackOk = false,
                    verbatimTranscript = null,
                    needThink = 0.95f,
                ),
            )
            val harness = ButlerHarness(
                engine = engine,
                llmBackend = backend,
                fastQaRouter = router,
                defaultReasoningEffortProvider = { "low" },
            )

            val nowMs = 1_765_300_100_000L
            val trace = harness.ingestAndProcessFastQaCycle(
                ingestBlock = {
                    engine.ingestAmbientAudioSegment(
                        roomId = "living_room",
                        sourceId = "test_mic",
                        segment = AcousticSegment(
                            pcm16LeBytes = fakePcm16k(),
                            sampleRateHz = 16_000,
                            durationMs = 1_500L,
                            peakRms = 2000.0,
                            meanRms = 1400.0,
                            noiseFloorRms = 120.0,
                            triggerKind = AcousticTriggerKind.DEBUG_INJECTED,
                            capturedAtMs = nowMs,
                        ),
                        nowMs = nowMs,
                    )
                },
                roomIdHint = "living_room",
                nowMs = nowMs,
            )

            assertEquals("local_gemma4_native_audio_direct", trace?.cloudAudioMode)
            assertEquals(1, capturedRequests.size)
            assertTrue(capturedRequests.first().messages.last { it.role == ChatRole.USER }.audio != null)
            assertEquals(
                "medium",
                capturedRequests.first().reasoningEffort,
                "A high p_need_think must select Think on the same direct PCM route",
            )
        } finally {
            store.close()
        }
    }

    @Test
    fun unbackedActionPromiseTriggersSingleGroundingRetryAndActuallyExecutesControlDevice() = runTest {
        val store = MilocoStore.openInMemory()
        try {
            val engine = MilocoEngine.createWithMock(store, SchedulerConfig(periodicTickSecs = 60))
            var callCount = 0
            val backend = object : InferenceBackend {
                override val backendName: String = "local:gemma-4-E4B-it-Q4_0.gguf"
                override val isLocalOnDevice: Boolean = true
                override val prefersLocalInference: Boolean = true
                override val supportsVision: Boolean = true
                override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                    callCount += 1
                    return when (callCount) {
                        1 -> ChatCompletionResponse(
                            content = "好的，我这就打开客厅的空调。",
                            toolCalls = emptyList(),
                            usage = TokenUsage(100, 80, 10, 110),
                            modelUsed = backendName,
                        )
                        2 -> {
                            assertTrue(
                                request.messages.last().content.contains("还没有真正下发") &&
                                    request.messages.last().content.contains("control_device"),
                                "Step 2 must inject grounding correction nudge",
                            )
                            ChatCompletionResponse(
                                content = "",
                                toolCalls = listOf(
                                    ChatToolCall(
                                        id = "tc_retry_ac",
                                        name = "control_device",
                                        argumentsJson = """{"deviceId":"ac_living","property":"on","value":true,"reason":"重发打开客厅空调"}""",
                                    ),
                                ),
                                usage = TokenUsage(120, 100, 20, 140),
                                modelUsed = backendName,
                            )
                        }
                        else -> ChatCompletionResponse(
                            content = "好的，已经为您打开客厅空调。",
                            usage = TokenUsage(140, 120, 12, 152),
                            modelUsed = backendName,
                        )
                    }
                }
            }
            val harness = ButlerHarness(engine = engine, llmBackend = backend)
            val ep = harness.askButler(
                userRequest = "管家，帮我打开客厅空调",
                callerRole = MemberRole.MEMBER,
                inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                sourceRoomId = "living_room",
            )

            assertEquals(3, callCount, "Step 1 unbacked promise -> Step 2 control_device -> Step 3 final reply")
            assertEquals(TurnDecision.ACTED, ep.decision)
            val acOn = engine.worldSummary().rooms.flatMap { it.devices }.first { it.id == "ac_living" }.properties["on"]
            assertEquals(JsonPrimitive(true), acOn)
        } finally {
            store.close()
        }
    }

    @Test
    fun unbackedActionPromiseTwiceFailsHonestlyWithoutSpeakingFakeConfirmation() = runTest {
        val store = MilocoStore.openInMemory()
        try {
            val engine = MilocoEngine.createWithMock(store, SchedulerConfig(periodicTickSecs = 60))
            var callCount = 0
            val backend = object : InferenceBackend {
                override val backendName: String = "local:gemma-4-E4B-it-Q4_0.gguf"
                override val isLocalOnDevice: Boolean = true
                override val prefersLocalInference: Boolean = true
                override val supportsVision: Boolean = true
                override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                    callCount += 1
                    return ChatCompletionResponse(
                        content = "好的，我这就打开客厅的空调。",
                        toolCalls = emptyList(),
                        usage = TokenUsage(100, 80, 10, 110),
                        modelUsed = backendName,
                    )
                }
            }
            val spoken = mutableListOf<String>()
            val harness = ButlerHarness(
                engine = engine,
                llmBackend = backend,
                speakerAskHandler = { _, prompt ->
                    spoken.add(prompt)
                    ""
                },
            )
            val ep = harness.askButler(
                userRequest = "管家，帮我打开客厅空调",
                callerRole = MemberRole.MEMBER,
                inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                sourceRoomId = "living_room",
            )

            assertEquals(2, callCount, "Must retry at most ONCE then fail-honest")
            assertEquals(TurnDecision.NO_OP, ep.decision)
            assertTrue("未能成功下发" in ep.auditSummary, "Must fail honestly instead of claiming AC was turned on: ${ep.auditSummary}")
            assertTrue(spoken.none { "我这就打开" in it }, "Speaker must never announce fake actuation: $spoken")
        } finally {
            store.close()
        }
    }

    @Test
    fun finishTurnAndSpeakerRejectUnbackedActionClaimsUntilControlDeviceExecutes() = runTest {
        val store = MilocoStore.openInMemory()
        try {
            val engine = MilocoEngine.createWithMock(store, SchedulerConfig(periodicTickSecs = 60))
            var callCount = 0
            val spoken = mutableListOf<String>()
            val backend = object : InferenceBackend {
                override val backendName: String = "local:gemma-4-E4B-it-Q4_0.gguf"
                override val isLocalOnDevice: Boolean = true
                override val prefersLocalInference: Boolean = true
                override val supportsVision: Boolean = true
                override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                    callCount += 1
                    return when (callCount) {
                        1 -> ChatCompletionResponse(
                            content = "",
                            toolCalls = listOf(
                                ChatToolCall(
                                    id = "tc_spk_fake",
                                    name = "ask_via_speaker",
                                    argumentsJson = """{"roomId":"living_room","shortPrompt":"好的，客厅空调已打开。"}""",
                                ),
                                ChatToolCall(
                                    id = "tc_fin_fake",
                                    name = "finish_turn",
                                    argumentsJson = """{"decision":"ACTED","auditSummary":"好的，客厅空调已打开。"}""",
                                ),
                            ),
                            usage = TokenUsage(100, 80, 20, 120),
                            modelUsed = backendName,
                        )
                        2 -> ChatCompletionResponse(
                            content = "",
                            toolCalls = listOf(
                                ChatToolCall(
                                    id = "tc_ac_real",
                                    name = "control_device",
                                    argumentsJson = """{"deviceId":"ac_living","property":"on","value":true,"reason":"补发打开客厅空调"}""",
                                ),
                            ),
                            usage = TokenUsage(130, 100, 20, 150),
                            modelUsed = backendName,
                        )
                        else -> ChatCompletionResponse(
                            content = "好的，客厅空调已打开。",
                            usage = TokenUsage(150, 120, 10, 160),
                            modelUsed = backendName,
                        )
                    }
                }
            }
            val harness = ButlerHarness(
                engine = engine,
                llmBackend = backend,
                speakerAskHandler = { _, prompt ->
                    spoken.add(prompt)
                    ""
                },
            )
            val ep = harness.askButler(
                userRequest = "管家，打开客厅空调",
                callerRole = MemberRole.MEMBER,
                inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                sourceRoomId = "living_room",
            )
            assertEquals(3, callCount)
            assertEquals(TurnDecision.ACTED, ep.decision)
            assertTrue(spoken.isEmpty(), "Rejected fake ask_via_speaker must NOT broadcast before control_device executes")
            val acOn = engine.worldSummary().rooms.flatMap { it.devices }.first { it.id == "ac_living" }.properties["on"]
            assertEquals(JsonPrimitive(true), acOn)
        } finally {
            store.close()
        }
    }

    @Test
    fun isUnbackedActionClaimHasHighPrecisionAndNoFalsePositives() {
        assertTrue(ButlerHarness.isUnbackedActionClaim("好的，我这就打开书房的空调。"))
        assertTrue(ButlerHarness.isUnbackedActionClaim("好的，我这就去调整空调。"))
        assertTrue(ButlerHarness.isUnbackedActionClaim("好的，已为您关闭书房空调。"))
        assertTrue(ButlerHarness.isUnbackedActionClaim("好的，客厅空调已打开。"))
        assertTrue(ButlerHarness.isUnbackedActionClaim("control_device(deviceId='859038268', property='on', value='true')"))
        assertTrue(ButlerHarness.isUnbackedActionClaim("call:control_device{deviceId:\"859038268\",property:\"on\",value:true}"))

        assertFalse(ButlerHarness.isUnbackedActionClaim("书房现在是 24 度，湿度是 64%。"))
        assertFalse(ButlerHarness.isUnbackedActionClaim("客厅空调已打开，设定 26 度。"))
        assertFalse(ButlerHarness.isUnbackedActionClaim("书房里有两位在。"))
        assertFalse(ButlerHarness.isUnbackedActionClaim("我刚才为您打开的是书房的空调。"))
        assertFalse(ButlerHarness.isUnbackedActionClaim("书房空调本来就已经开着了。"))
        assertFalse(ButlerHarness.isUnbackedActionClaim("客厅空调目前离线，无法为您打开。"))
        assertFalse(ButlerHarness.isUnbackedActionClaim("请问您是想把书房的灯光全部关掉，还是想调整空调的温度？"))
    }

    @Test
    fun sanitizeVerbatimTranscriptStripsQuotesAndPrefixesCleanly() {
        assertEquals("管家，帮我打开书房的空调。", FastQaDecisionRouter.sanitizeVerbatimTranscript("原话：「管家，帮我打开书房的空调。」"))
        assertEquals("把空调调到25度", FastQaDecisionRouter.sanitizeVerbatimTranscript("“把空调调到25度”"))
        assertEquals("管家，关灯", FastQaDecisionRouter.sanitizeVerbatimTranscript("  转写：\"管家，关灯\"  "))
        assertNull(FastQaDecisionRouter.sanitizeVerbatimTranscript("   "))
    }
}
