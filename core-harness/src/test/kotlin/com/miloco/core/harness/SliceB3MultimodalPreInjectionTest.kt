package com.miloco.core.harness

import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.CameraSource
import com.miloco.core.domain.CameraSpec
import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.ChatRole
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.SchedulerConfig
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SliceB3MultimodalPreInjectionTest {
    private val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0xFF.toByte(), 0xD9.toByte())

    private fun stubFastQaExecutor(
        pNeedVision: Float = 0.92f,
        pNeedThink: Float = 0.12f,
        pNeedReact: Float = 0.96f,
        kvRollbackOk: Boolean = true,
        cachedTranscript: String = "管家，帮我把客厅空调关掉。",
    ): Pair<FastQaExecutor, () -> Int> {
        var cachedContCalls = 0
        val exec = object : FastQaExecutor {
            override fun isAvailable(): Boolean = true
            override fun isAvailableForAudio(): Boolean = true
            override fun hardwareProfile(): NativeHardwareProfile = NativeHardwareProfile(
                nativeLibraryLoaded = true,
                activeAccelerator = "TEST_NPU",
                mtmdAudioReady = true,
                mtmdVisionReady = true,
                loadedButlerModelFile = "gemma-4-E4B-it-Q4_0.gguf",
            )

            override suspend fun evaluateFastQa(
                systemPrompt: String,
                contextText: String,
                imageJpegs: List<ByteArray>,
                audioPcm16k: ByteArray?,
                questions: List<FastQaQuestionSpec>,
            ): FastQaEvaluationResult {
                val ans = LinkedHashMap<String, FastQaAnswer>()
                for (q in questions) {
                    val p = when (q.id) {
                        "p_need_vision" -> pNeedVision
                        "p_need_think" -> pNeedThink
                        "p_need_react" -> pNeedReact
                        "p_danger", "p_sensitive", "p_need_cloud", "p_memorize" -> 0.05f
                        else -> 0.5f
                    }
                    ans[q.id] = FastQaAnswer(
                        topOption = if (p >= 0.5f) q.options.first() else q.options.last(),
                        positiveProb = p,
                        probabilities = mapOf(q.options.first() to p, q.options.last() to (1f - p)),
                    )
                }
                return FastQaEvaluationResult(
                    ok = true,
                    cacheEpochId = 7L,
                    basePos = 100,
                    kvRollbackOk = kvRollbackOk,
                    prefillMs = 15L,
                    fastQaMs = 10L,
                    answers = ans,
                )
            }

            override suspend fun completeFromCached(
                expectedCacheEpochId: Long,
                continuationPrompt: String,
                maxTokens: Int,
                useMtp: Boolean,
            ): CachedCompletionResult {
                cachedContCalls += 1
                return CachedCompletionResult(ok = true, text = cachedTranscript)
            }

            override suspend fun completeLocal(request: ChatCompletionRequest): ChatCompletionResponse? = null
        }
        return exec to { cachedContCalls }
    }

    @Test
    fun targetCameraResolverStrictlyHonorsExplicitDisabledRoomAndNeverLeaksOtherRoom() = runTest {
        val store = MilocoStore.openInMemory()
        try {
            val engine = MilocoEngine.createWithMock(store, SchedulerConfig(periodicTickSecs = 60))
            // Keep only study camera enabled; disable living room & bedroom cameras!
            val world0 = engine.worldSummary()
            for (c in world0.topology.cameras) {
                engine.upsertCameraSpec(c.copy(enabled = false))
            }
            engine.upsertCameraSpec(
                CameraSpec(
                    id = "cam_study",
                    name = "书房全景",
                    primaryRoom = "study",
                    visibleRooms = listOf("study"),
                    enabled = true,
                ),
            )
            engine.upsertCameraSpec(
                CameraSpec(
                    id = "cam_bedroom",
                    name = "主卧相机",
                    primaryRoom = "bedroom",
                    visibleRooms = listOf("bedroom"),
                    enabled = false,
                ),
            )
            val world = engine.worldSummary()

            // Explicit disabled room -> MUST NOT fall back to cam_study!
            val bedroomTargets = ButlerHarness.resolveTargetCamerasForDirectVision(
                userRequest = "卧室现在有几个人？",
                sourceRoomId = "study",
                world = world,
                isCameraShutterClosed = { false },
            )
            assertTrue(bedroomTargets.isEmpty(), "Disabled bedroom must yield empty list, got=$bedroomTargets")

            // Generic unmapped room -> MUST NOT leak cam_study!
            val kitchenTargets = ButlerHarness.resolveTargetCamerasForDirectVision(
                userRequest = "看看厨房里灶台关了没",
                sourceRoomId = null,
                world = world,
                isCameraShutterClosed = { false },
            )
            assertTrue(kitchenTargets.isEmpty(), "Unmapped kitchen must yield empty list, got=$kitchenTargets")

            // Explicit enabled study -> cam_study
            val studyTargets = ButlerHarness.resolveTargetCamerasForDirectVision(
                userRequest = "书房现在有几个人？",
                sourceRoomId = null,
                world = world,
                isCameraShutterClosed = { false },
            )
            assertEquals(listOf("cam_study"), studyTargets.map { it.id })

            // Single enabled camera home with no room named -> cam_study
            val singleCamTargets = ButlerHarness.resolveTargetCamerasForDirectVision(
                userRequest = "现在画面里有几个人？",
                sourceRoomId = null,
                world = world,
                isCameraShutterClosed = { false },
            )
            assertEquals(listOf("cam_study"), singleCamTargets.map { it.id })
        } finally {
            store.close()
        }
    }

    @Test
    fun directChatPreInjectsEphemeralFrameInOneStepAndRespectsChildRbacAndLocalOnlyEgressClamp() = runTest {
        val store = MilocoStore.openInMemory()
        try {
            val engine = MilocoEngine.createWithMock(store, SchedulerConfig(periodicTickSecs = 60))
            engine.setEgressPolicy(EgressPolicy(zeroEgress = true, allowKeyframeEgress = false))
            for (c in engine.worldSummary().topology.cameras) {
                engine.upsertCameraSpec(c.copy(enabled = c.id == "cam_living"))
            }
            var captureCount = 0
            val camSource = object : CameraSource {
                override val sourceName: String = "test-cam"
                override suspend fun captureSnapshot(cameraId: String): ByteArray? {
                    captureCount += 1
                    return if (cameraId == "cam_living") fakeJpeg else null
                }
            }
            val capturedRequests = ArrayList<ChatCompletionRequest>()
            val localMultimodalBackend = object : InferenceBackend {
                override val backendName: String = "local:gemma-4-E4B-it-Q4_0.gguf"
                override val supportsVision: Boolean = true
                override val supportsAudio: Boolean = true
                override val isLocalOnDevice: Boolean = true
                override val prefersLocalInference: Boolean = true
                override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                    capturedRequests.add(request)
                    return ChatCompletionResponse(
                        modelUsed = backendName,
                        content = "客厅画面里现在有两个人。",
                        finishReason = "stop",
                    )
                }
            }
            val (exec, _) = stubFastQaExecutor(pNeedVision = 0.94f, pNeedThink = 0.10f)
            val harness = ButlerHarness(
                engine = engine,
                llmBackend = localMultimodalBackend,
                cameraSource = camSource,
                fastQaRouter = FastQaDecisionRouter(exec),
            )

            // 1. Adult direct chat -> 1 step, 0 inspect_camera calls, ephemeral image attached, local-only egress clamped!
            val ep = harness.askButler("客厅现在有几个人？", callerRole = MemberRole.ADMIN, nowMs = 1_765_300_000_000L)
            assertEquals(1, ep.stepTraces.size, "Pre-attached image must answer in 1 step")
            assertEquals(0, ep.stepTraces.flatMap { it.toolCalls }.size, "Should require 0 inspect_camera calls")
            assertEquals(1, captureCount, "Should capture exactly 1 live frame")
            val lastUser = capturedRequests.last().messages.last { it.role == ChatRole.USER }
            assertEquals(1, lastUser.images.size, "Current user message must carry ephemeral frame")
            assertFalse(capturedRequests.last().egressPolicy.allowKeyframeEgress, "Local-only frame must clamp allowKeyframeEgress=false")
            // Session history MUST NOT persist base64 image data
            val turns = store.listSessionTurns()
            assertTrue(turns.none { "data:image" in it.userDeltaText || "preturn_" in it.userDeltaText })

            // 2. CHILD caller -> MUST NEVER pre-inject camera frames!
            val capturesBeforeChild = captureCount
            harness.askButler("客厅现在有几个人？", callerRole = MemberRole.CHILD, nowMs = 1_765_300_030_000L)
            assertEquals(capturesBeforeChild, captureCount, "CHILD RBAC must never capture or pre-inject camera frames")
            assertTrue(capturedRequests.last().messages.last { it.role == ChatRole.USER }.images.isEmpty())
        } finally {
            store.close()
        }
    }

    @Test
    fun ambientAudioFallbackFeedsRawVoiceDirectlyToLocalSystem2WhenKvRollbackUnavailable() = runTest {
        val store = MilocoStore.openInMemory()
        try {
            val engine = MilocoEngine.createWithMock(store, SchedulerConfig(periodicTickSecs = 60))
            engine.setEgressPolicy(EgressPolicy(zeroEgress = true, allowAudioAsrEgress = false))
            val capturedRequests = ArrayList<ChatCompletionRequest>()
            val localMultimodalBackend = object : InferenceBackend {
                override val backendName: String = "local:gemma-4-E4B-it-Q4_0.gguf"
                override val supportsVision: Boolean = true
                override val supportsAudio: Boolean = true
                override val isLocalOnDevice: Boolean = true
                override val prefersLocalInference: Boolean = true
                override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                    capturedRequests.add(request)
                    return ChatCompletionResponse(
                        modelUsed = backendName,
                        content = "客厅现在 24 度，湿度 52%。",
                        finishReason = "stop",
                    )
                }
            }
            val (exec, cachedContCount) = stubFastQaExecutor(
                pNeedVision = 0.05f,
                pNeedThink = 0.08f,
                pNeedReact = 0.97f,
                kvRollbackOk = false,
            )
            val harness = ButlerHarness(
                engine = engine,
                llmBackend = localMultimodalBackend,
                fastQaRouter = FastQaDecisionRouter(exec),
            )

            val pcm = ByteArray(16_000 * 2) { (it % 64).toByte() } // 1.0s 16kHz PCM
            val trace = harness.ingestAndProcessFastQaCycle(
                ingestBlock = {
                    engine.ingestAmbientAudioSegment(
                        roomId = "living_room",
                        sourceId = "test_mic",
                        segment = AcousticSegment(
                            pcm16LeBytes = pcm,
                            durationMs = 1_000L,
                            peakRms = 1200.0,
                            meanRms = 800.0,
                            noiseFloorRms = 150.0,
                            triggerKind = AcousticTriggerKind.SPEECH_ACTIVITY,
                            capturedAtMs = 1_765_300_100_000L,
                        ),
                        nowMs = 1_765_300_100_000L,
                    )
                },
                roomIdHint = "living_room",
                nowMs = 1_765_300_100_000L,
            )
            assertNotNull(trace)
            assertEquals(0, cachedContCount(), "Must skip generateCachedLocalHandoff when kvRollbackOk=false and fall back directly to local native audio!")
            assertEquals(1, capturedRequests.size, "System-2 must receive the ambient audio turn directly")
            val userMsg = capturedRequests.single().messages.last { it.role == ChatRole.USER }
            assertNotNull(userMsg.audio, "Raw WAV audio must be attached directly to System-2 user turn")
            assertEquals("wav", userMsg.audio!!.format)
            assertFalse(capturedRequests.single().egressPolicy.allowAudioAsrEgress, "Local-only audio must clamp allowAudioAsrEgress=false")

            // Persisted turn should show honest voice badge rather than third-person LLM paraphrase "用户要求..."
            val turns = store.listSessionTurns()
            assertTrue(turns.any { "现场语音" in it.userDeltaText }, "Expected voice display label in session turns, got=$turns")
            assertTrue(turns.none { "用户要求" in it.userDeltaText }, "Must not persist LLM third-person paraphrase")
        } finally {
            store.close()
        }
    }

    @Test
    fun multiStepLocalRawAudioPreservesOriginalVoiceAcrossToolStepsAndBypassesCloudHandoffWhenLocalOnDevice() = runTest {
        val store = MilocoStore.openInMemory()
        try {
            val engine = MilocoEngine.createWithMock(store, SchedulerConfig(periodicTickSecs = 60))
            // Default egress policy: zeroEgress=false, allowTextStateEgress=true, allowAudioAsrEgress=false!
            engine.setEgressPolicy(EgressPolicy(zeroEgress = false, allowTextStateEgress = true, allowAudioAsrEgress = false))
            val capturedRequests = ArrayList<ChatCompletionRequest>()
            var step = 0
            val localMultimodalBackend = object : InferenceBackend {
                override val backendName: String = "local:gemma-4-E4B-it-Q4_0.gguf"
                override val supportsVision: Boolean = true
                override val supportsAudio: Boolean = true
                override val isLocalOnDevice: Boolean = true
                override val prefersLocalInference: Boolean = true
                override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                    capturedRequests.add(request)
                    step += 1
                    return if (step == 1) {
                        ChatCompletionResponse(
                            modelUsed = backendName,
                            content = "",
                            toolCalls = listOf(
                                com.miloco.core.domain.ChatToolCall(
                                    id = "tc_q1",
                                    name = "query_world_state",
                                    argumentsJson = """{"roomId":"living_room"}""",
                                ),
                            ),
                            finishReason = "tool_calls",
                        )
                    } else {
                        ChatCompletionResponse(
                            modelUsed = backendName,
                            content = "客厅现在 23.5 度，不需要开风扇。",
                            finishReason = "stop",
                        )
                    }
                }
            }
            // High p_need_cloud=0.92 with default egress policy must STILL stay on direct local raw audio (0 transcription decodes!)
            var cachedContCalls = 0
            val highCloudExec = object : FastQaExecutor {
                override fun isAvailable(): Boolean = true
                override fun isAvailableForAudio(): Boolean = true
                override fun hardwareProfile(): NativeHardwareProfile = NativeHardwareProfile(
                    nativeLibraryLoaded = true,
                    activeAccelerator = "TEST_NPU",
                    mtmdAudioReady = true,
                    mtmdVisionReady = true,
                    loadedButlerModelFile = "gemma-4-E4B-it-Q4_0.gguf",
                )
                override suspend fun evaluateFastQa(
                    systemPrompt: String,
                    contextText: String,
                    imageJpegs: List<ByteArray>,
                    audioPcm16k: ByteArray?,
                    questions: List<FastQaQuestionSpec>,
                ): FastQaEvaluationResult {
                    val ans = questions.associate { q ->
                        val p = when (q.id) {
                            "p_need_react" -> 0.96f
                            "p_need_cloud" -> 0.92f
                            else -> 0.05f
                        }
                        q.id to FastQaAnswer(
                            topOption = if (p >= 0.5f) q.options.first() else q.options.last(),
                            positiveProb = p,
                            probabilities = mapOf(q.options.first() to p, q.options.last() to (1f - p)),
                        )
                    }
                    return FastQaEvaluationResult(ok = true, cacheEpochId = 9L, basePos = 80, kvRollbackOk = false, answers = ans)
                }
                override suspend fun completeFromCached(expectedCacheEpochId: Long, continuationPrompt: String, maxTokens: Int, useMtp: Boolean): CachedCompletionResult {
                    cachedContCalls += 1
                    return CachedCompletionResult(ok = true, text = "should not run")
                }
                override suspend fun completeLocal(request: ChatCompletionRequest): ChatCompletionResponse? = null
            }
            val harness = ButlerHarness(
                engine = engine,
                llmBackend = localMultimodalBackend,
                fastQaRouter = FastQaDecisionRouter(highCloudExec),
            )
            val pcm = ByteArray(16_000 * 2) { (it % 48).toByte() }
            harness.ingestAndProcessFastQaCycle(
                ingestBlock = {
                    engine.ingestAmbientAudioSegment(
                        roomId = "living_room",
                        sourceId = "test_mic",
                        segment = AcousticSegment(
                            pcm16LeBytes = pcm,
                            durationMs = 1_000L,
                            peakRms = 1100.0,
                            meanRms = 750.0,
                            noiseFloorRms = 150.0,
                            triggerKind = AcousticTriggerKind.SPEECH_ACTIVITY,
                            capturedAtMs = 1_765_300_200_000L,
                        ),
                        nowMs = 1_765_300_200_000L,
                    )
                },
                roomIdHint = "living_room",
                nowMs = 1_765_300_200_000L,
            )
            assertEquals(0, cachedContCalls, "Local on-device System-2 must not waste LLM decode via CLOUD_LOCAL_HANDOFF even when p_need_cloud is high")
            assertEquals(2, capturedRequests.size, "Must execute both Step 1 and Step 2")
            assertNotNull(capturedRequests[0].messages.last { it.role == ChatRole.USER }.audio, "Step 1 must carry raw audio")
            assertNotNull(capturedRequests[1].messages.last { it.role == ChatRole.USER }.audio, "Step 2 after tool call must retain local raw audio so full spoken intent survives")
        } finally {
            store.close()
        }
    }
}
