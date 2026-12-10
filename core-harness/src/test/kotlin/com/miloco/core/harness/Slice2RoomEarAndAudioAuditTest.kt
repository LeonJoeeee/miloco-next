package com.miloco.core.harness

import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.DecisionRoute
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.OccupancyStatus
import com.miloco.core.domain.SpeakerSpeakResult
import com.miloco.core.domain.ThermalStage
import com.miloco.core.domain.TurnDecision
import com.miloco.core.domain.WakeReason
import com.miloco.core.fusion.AcousticSegment
import com.miloco.core.fusion.AcousticTriggerKind
import com.miloco.core.fusion.AdaptiveAcousticGate
import com.miloco.core.fusion.HostSpeakerEchoGuard
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.inference.CachedCompletionResult
import com.miloco.core.inference.FastQaAnswer
import com.miloco.core.inference.FastQaEvaluationResult
import com.miloco.core.inference.FastQaQuestionSpec
import com.miloco.core.inference.NativeHardwareProfile
import com.miloco.core.storage.MilocoStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class Slice2RoomEarAndAudioAuditTest {

    private fun yn(pYes: Float): FastQaAnswer = FastQaAnswer(
        topOption = if (pYes >= 0.5f) "YES" else "NO",
        positiveProb = pYes,
        probabilities = mapOf("YES" to pYes, "NO" to (1f - pYes)),
    )

    private fun fakeAudioSeg(
        tsMs: Long,
        markerByte: Byte = 1,
        kind: AcousticTriggerKind = AcousticTriggerKind.SPEECH_ACTIVITY,
    ): AcousticSegment {
        val pcm = ByteArray(16_000 * 2) { markerByte }
        return AcousticSegment(
            pcm16LeBytes = pcm,
            sampleRateHz = 16_000,
            durationMs = 1_000L,
            peakRms = 1800.0,
            meanRms = 900.0,
            noiseFloorRms = 200.0,
            triggerKind = kind,
            capturedAtMs = tsMs,
        )
    }

    @Test
    fun `Codex 9 and 11 - FIFO ambient audio queue never drops earlier clip and text chat never swallows pending audio`() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val ev1 = engine.ingestAmbientAudioSegment("living_room", "android_host_mic", fakeAudioSeg(10_000L, markerByte = 11), nowMs = 10_000L)
            val ev2 = engine.ingestAmbientAudioSegment("bedroom", "android_host_mic", fakeAudioSeg(11_000L, markerByte = 22), nowMs = 11_000L)
            assertNotNull(ev1)
            assertNotNull(ev2)

            // Codex #11: A concurrent text chat preparing a wake packet with stopBeforePendingAmbientAudio=true MUST NOT consume ev1/ev2!
            val chatPacket = engine.prepareButlerWakePacket(
                reason = WakeReason.ManualTick,
                nowMs = 11_500L,
                stopBeforePendingAmbientAudio = true,
            )
            assertEquals(0L, chatPacket.toSeq, "Text chat must stop before pending in-memory ambient audio!")

            // Codex #9: First FastQA bundle picks EARLIEST audio (ev1 in living_room) and caps toSeq at ev1!
            val b1 = engine.prepareFastQaContextBundle(nowMs = 12_000L)
            assertEquals("living_room", b1.latestAudioRoomId)
            assertEquals(ev1.ingestSeq, b1.toSeq)
            assertEquals(11.toByte(), b1.latestAudioPcm16Le?.first())

            // After ev1 is consumed, second FastQA bundle picks ev2 in bedroom!
            engine.consumeInMemoryAudio(b1.latestAudioSegmentId!!, nowMs = 12_100L)
            engine.commitGateOnlyCursor(b1.toSeq)
            val b2 = engine.prepareFastQaContextBundle(nowMs = 12_200L)
            assertEquals("bedroom", b2.latestAudioRoomId)
            assertEquals(ev2.ingestSeq, b2.toSeq)
            assertEquals(22.toByte(), b2.latestAudioPcm16Le?.first())
        }
    }

    @Test
    fun `Codex 10 and 31 - NO_OP silence never speaks out loud and SILENT_MEMORIZE persists to FTS5 and trace`() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val spoken = ArrayList<Pair<String, String>>()
            val fakeLlm = object : InferenceBackend {
                override val backendName: String = "fake-empty-noop"
                override val supportsVision: Boolean = false
                override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                    return ChatCompletionResponse(modelUsed = backendName, content = "")
                }
            }
            val fakeExec = object : FastQaExecutor {
                override fun isAvailable(): Boolean = true
                override fun hardwareProfile(): NativeHardwareProfile = NativeHardwareProfile(
                    nativeLibraryLoaded = true,
                    activeAccelerator = "Fake-Test-NPU",
                    mtmdVisionReady = true,
                    mtmdAudioReady = true,
                )
                override suspend fun evaluateFastQa(
                    systemPrompt: String,
                    contextText: String,
                    imageJpegs: List<ByteArray>,
                    audioPcm16k: ByteArray?,
                    questions: List<FastQaQuestionSpec>,
                ): FastQaEvaluationResult = FastQaEvaluationResult(
                    ok = true,
                    cacheEpochId = 7L,
                    kvRollbackOk = true,
                    answers = mapOf(
                        "p_need_react" to yn(0.05f),
                        "p_danger" to yn(0.01f),
                        "p_memorize" to yn(0.92f),
                        "p_sensitive" to yn(0.01f),
                        "p_need_cloud" to yn(0.05f),
                    ),
                )
                override suspend fun completeFromCached(
                    expectedCacheEpochId: Long,
                    continuationPrompt: String,
                    maxTokens: Int,
                    useMtp: Boolean,
                ): CachedCompletionResult = CachedCompletionResult(
                    ok = true,
                    text = "主人和家人商量明天飞三亚旅游。",
                    generatedTokens = 14,
                    decodeMs = 35L,
                )
                override suspend fun completeLocal(request: ChatCompletionRequest): ChatCompletionResponse? = null
            }
            val router = FastQaDecisionRouter(fakeExec)
            val harness = ButlerHarness(
                engine = engine,
                llmBackend = fakeLlm,
                riskRouter = RiskRouter(store = store, verifierBackend = null),
                fastQaRouter = router,
                voiceReplySpeakerHandler = { rId, txt ->
                    spoken.add(rId to txt)
                    SpeakerSpeakResult(spoken = true, actualRoomId = rId)
                },
            )

            // 1. Regression for real-DB bug (`ep_62e0aa7f`): ambient audio turn with empty prose NO_OP MUST NOT speak!
            val ep = harness.askButler(
                userRequest = "我们三个人在书房聊管家的事",
                callerRole = MemberRole.MEMBER,
                inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                sourceRoomId = "living_room",
                nowMs = 20_000L,
            )
            assertEquals(TurnDecision.NO_OP, ep.decision)
            assertTrue(spoken.isEmpty(), "NO_OP synthetic silence fallback MUST NEVER be spoken via speaker! Got: $spoken")

            // 2. Codex #31: SILENT_MEMORIZE populates DecisionTrace.recordedNote AND persists to SQLite FTS5 memories!
            engine.ingestAmbientAudioSegment("living_room", "android_host_mic", fakeAudioSeg(30_000L), nowMs = 30_000L)
            val trace = harness.processFastQaCycle(nowMs = 30_100L)
            assertNotNull(trace)
            assertEquals(DecisionRoute.SILENT_MEMORIZE, trace.route)
            assertEquals("主人和家人商量明天飞三亚旅游。", trace.recordedNote)
            assertTrue(trace.note.contains("三亚"), "Trace note must expose recorded silent note preview")
            assertTrue(spoken.isEmpty(), "SILENT_MEMORIZE must stay 100% silent")
            val ftsHits = store.searchMemoriesFts("三亚", limit = 5, nowMs = 30_100L)
            assertTrue(ftsHits.any { "三亚" in it.content }, "SILENT_MEMORIZE must persist into SQLite FTS5 memories for long-term recall!")
        }
    }

    @Test
    fun `Codex 2 and 13 and 21 and 26 - perception revoke aborts queued audio, per-room EchoGuard isolates rooms, transient audio does not mark occupied`() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)

            // Codex #21: raw unclassified PCM / transient impulse MUST NOT falsely mark empty room OCCUPIED!
            engine.ingestAmbientAudioSegment(
                roomId = "bedroom",
                sourceId = "android_host_mic",
                segment = fakeAudioSeg(10_000L, kind = AcousticTriggerKind.TRANSIENT_IMPULSE),
                nowMs = 10_000L,
            )
            val occ = engine.worldSummary().rooms.first { it.roomId == "bedroom" }.occupancy
            assertEquals(OccupancyStatus.EMPTY, occ?.status, "Transient raw PCM must NOT falsely mark room OCCUPIED")
            val harness = ButlerHarness(
                engine = engine,
                llmBackend = object : InferenceBackend {
                    override val backendName: String = "fail-if-called"
                    override val supportsVision: Boolean = false
                    override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                        error("Should not have been invoked after perception pause!")
                    }
                },
                riskRouter = RiskRouter(store = store, verifierBackend = null),
            )
            assertNull(harness.detectActiveOccupiedRoom(nowMs = 10_500L), "Transient audio alone must not trigger active occupied room")

            // Codex #2: toggling perceptionPaused before queued ambient audio executes MUST abort BEFORE llmBackend.complete!
            val genBefore = engine.currentPerceptionGeneration()
            engine.setPerceptionPaused(true, nowMs = 11_000L)
            val aborted = harness.askButler(
                userRequest = "排队中的环境原声",
                callerRole = MemberRole.MEMBER,
                inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                sourceRoomId = "living_room",
                expectedPerceptionGen = genBefore,
                nowMs = 11_100L,
            )
            assertEquals(TurnDecision.NO_OP, aborted.decision)
            assertTrue("感知已暂停" in aborted.auditSummary)

            // Codex #13 & #26: Per-room EchoGuard isolates living_room playback from bedroom mic AND pause resets buffered PCM!
            val echoGuard = HostSpeakerEchoGuard()
            echoGuard.recordSpeakerPlayback("客厅回复播报内容", roomId = "living_room", nowMs = 50_000L)
            assertTrue(echoGuard.isMutedNow(nowMs = 50_500L, roomId = "living_room"))
            assertFalse(echoGuard.isMutedNow(nowMs = 50_500L, roomId = "bedroom"), "Living room speaker must NOT mute bedroom mic!")

            val gate = AdaptiveAcousticGate(echoGuard = echoGuard)
            val loudFrame = ByteArray(16_000 * 2) { i -> if (i % 2 == 0) 0 else 40 }
            gate.feedPcm16k(loudFrame, nowMs = 60_000L, perceptionPaused = false, thermalStage = ThermalStage.NORMAL, roomId = "bedroom")
            assertTrue(gate.meterSnapshot().active)
            gate.feedPcm16k(loudFrame, nowMs = 60_500L, perceptionPaused = true, thermalStage = ThermalStage.NORMAL, roomId = "bedroom")
            assertFalse(gate.meterSnapshot().active, "Pause must unconditionally reset acoustic gate buffer!")
        }
    }

    @Test
    fun `ambient audio FastQA normalizes quiet PCM, strips passive telemetry noise and stale refresh frames, and updates event summary`() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val capturedContexts = ArrayList<String>()
            val capturedAudioRms = ArrayList<Double>()
            val capturedImageCounts = ArrayList<Int>()

            // Ingest noisy cross-room IOT_TELEMETRY + a 0-block periodic refresh VISION frame before audio
            engine.ingestEvent(
                com.miloco.core.domain.PerceptEventInput(
                    eventTimeMs = 10_000L,
                    roomId = "bedroom",
                    modality = com.miloco.core.domain.Modality.IOT_TELEMETRY,
                    salience = com.miloco.core.domain.Salience.PASSIVE,
                    source = "miot_cloud",
                    summary = "米家设备状态更新 空气净化器.co2: 450 -> 453",
                ),
            )
            engine.ingestEvent(
                com.miloco.core.domain.PerceptEventInput(
                    eventTimeMs = 11_000L,
                    roomId = "living_room",
                    modality = com.miloco.core.domain.Modality.VISION,
                    salience = com.miloco.core.domain.Salience.PASSIVE,
                    source = "cam_living",
                    summary = "客厅画面刷新(变化区块=0/256)",
                    payload = kotlinx.serialization.json.buildJsonObject {
                        put("trigger_kind", kotlinx.serialization.json.JsonPrimitive("refresh"))
                        put("changed_blocks", kotlinx.serialization.json.JsonPrimitive(0))
                    },
                    mediaRef = com.miloco.core.domain.MediaRef("cam_living", "frm_refresh_0", 11_000L, 0.1f),
                ),
            )

            // Quiet far-field sine wave (~380 RMS, matching real desk phone mic!)
            val samples = 16_000
            val quietPcm = ByteArray(samples * 2)
            for (i in 0 until samples) {
                val v = (kotlin.math.sin(2.0 * Math.PI * 300.0 * i / 16_000.0) * 540.0).toInt()
                quietPcm[i * 2] = (v and 0xFF).toByte()
                quietPcm[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
            }
            val rawRms = AdaptiveAcousticGate.computeRms(quietPcm)
            assertTrue(rawRms in 300.0..450.0, "Expected quiet raw RMS, got $rawRms")

            val audioEv = engine.ingestAmbientAudioSegment(
                roomId = "living_room",
                sourceId = "android_host_mic",
                segment = AcousticSegment(
                    pcm16LeBytes = quietPcm,
                    sampleRateHz = 16_000,
                    durationMs = 1_000L,
                    peakRms = 540.0,
                    meanRms = rawRms,
                    noiseFloorRms = 200.0,
                    triggerKind = AcousticTriggerKind.SPEECH_ACTIVITY,
                    capturedAtMs = 12_000L,
                ),
                nowMs = 12_000L,
            )
            assertNotNull(audioEv)

            val fakeExec = object : FastQaExecutor {
                override fun isAvailable(): Boolean = true
                override fun hardwareProfile(): NativeHardwareProfile = NativeHardwareProfile(
                    nativeLibraryLoaded = true,
                    activeAccelerator = "Fake-NPU",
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
                    capturedContexts.add(contextText)
                    capturedImageCounts.add(imageJpegs.size)
                    audioPcm16k?.let { capturedAudioRms.add(AdaptiveAcousticGate.computeRms(it)) }
                    return FastQaEvaluationResult(
                        ok = true,
                        cacheEpochId = 99L,
                        kvRollbackOk = true,
                        answers = mapOf(
                            "p_need_react" to yn(0.08f),
                            "p_danger" to yn(0.01f),
                            "p_memorize" to yn(0.05f),
                            "p_sensitive" to yn(0.01f),
                            "p_need_cloud" to yn(0.02f),
                        ),
                    )
                }
                override suspend fun completeFromCached(
                    expectedCacheEpochId: Long,
                    continuationPrompt: String,
                    maxTokens: Int,
                    useMtp: Boolean,
                ): CachedCompletionResult? = null
                override suspend fun completeLocal(request: ChatCompletionRequest): ChatCompletionResponse? = null
            }

            val harness = ButlerHarness(
                engine = engine,
                llmBackend = object : InferenceBackend {
                    override val backendName: String = "local:test"
                    override val supportsVision: Boolean = false
                    override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse =
                        ChatCompletionResponse(modelUsed = backendName, content = "ok")
                },
                frameBytesLookup = { byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()) },
                fastQaRouter = FastQaDecisionRouter(fakeExec),
            )

            val trace = harness.processFastQaCycle(nowMs = 12_500L)
            assertNotNull(trace)
            assertEquals(DecisionRoute.SILENT_NO_OP, trace.route)
            assertEquals(0, capturedImageCounts.single(), "0-block refresh frame must not be attached to audio FastQA!")
            assertTrue(capturedAudioRms.single() > rawRms * 3.0, "Quiet far-field audio must be normalized before FastQA, got ${capturedAudioRms.single()} vs raw $rawRms")
            assertFalse("IOT_TELEMETRY" in capturedContexts.single(), "Passive telemetry jitter must be filtered out of audio FastQA context")
            assertFalse("待多模态 FastQA 判别" in capturedContexts.single(), "Pending placeholder must be filtered out of audio FastQA context")
            assertTrue("客厅" in capturedContexts.single(), "Room name must stay in audio FastQA context")

            val updatedAudioEv = engine.recentEvents(10).first { it.ingestSeq == audioEv.ingestSeq }
            assertFalse("待多模态 FastQA 判别" in updatedAudioEv.summary, "Audio event summary must be annotated after FastQA: ${updatedAudioEv.summary}")
            assertTrue("静默忽略" in updatedAudioEv.summary, "Expected annotated verdict in summary: ${updatedAudioEv.summary}")
        }
    }

    @Test
    fun `background vision cache_epoch_mismatch never leaks internal context into chat userPrompt and filters already-handled audio`() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val seenContexts = ArrayList<String>()
            var askButlerLlmCalled = false

            // Simulate an already-evaluated audio event followed by a concurrent VISION_FRAME
            val audioEv = engine.ingestEvent(
                com.miloco.core.domain.PerceptEventInput(
                    eventTimeMs = 10_000L,
                    roomId = "living_room",
                    modality = com.miloco.core.domain.Modality.AUDIO,
                    salience = com.miloco.core.domain.Salience.URGENT,
                    source = "android_host_mic",
                    summary = "房间环境人声片段（2400ms · FastQA 命中唤醒 · 转交管家处理 (p=0.97)）",
                ),
            )
            assertNotNull(audioEv)
            engine.ingestEvent(
                com.miloco.core.domain.PerceptEventInput(
                    eventTimeMs = 11_000L,
                    roomId = "living_room",
                    modality = com.miloco.core.domain.Modality.VISION,
                    salience = com.miloco.core.domain.Salience.URGENT,
                    source = "cam_living",
                    summary = "客厅画面出现明显动态变化(变化区块=16/256)",
                    mediaRef = com.miloco.core.domain.MediaRef("cam_living", "frm_vis_1", 11_000L, 0.8f),
                ),
            )

            val fakeExec = object : FastQaExecutor {
                override fun isAvailable(): Boolean = true
                override fun hardwareProfile(): NativeHardwareProfile = NativeHardwareProfile(
                    nativeLibraryLoaded = true,
                    activeAccelerator = "Fake-NPU",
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
                    seenContexts.add(contextText)
                    return FastQaEvaluationResult(
                        ok = true,
                        cacheEpochId = 50L,
                        kvRollbackOk = true,
                        answers = mapOf(
                            "p_need_react" to yn(0.60f),
                            "p_danger" to yn(0.01f),
                            "p_memorize" to yn(0.02f),
                            "p_sensitive" to yn(0.01f),
                            "p_need_cloud" to yn(0.05f),
                        ),
                    )
                }
                override suspend fun completeFromCached(
                    expectedCacheEpochId: Long,
                    continuationPrompt: String,
                    maxTokens: Int,
                    useMtp: Boolean,
                ): CachedCompletionResult = CachedCompletionResult(
                    ok = false,
                    error = "cache_epoch_mismatch",
                )
                override suspend fun completeLocal(request: ChatCompletionRequest): ChatCompletionResponse? = null
            }

            val harness = ButlerHarness(
                engine = engine,
                llmBackend = object : InferenceBackend {
                    override val backendName: String = "local:test"
                    override val supportsVision: Boolean = false
                    override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                        askButlerLlmCalled = true
                        return ChatCompletionResponse(modelUsed = backendName, content = "should-not-be-called")
                    }
                },
                frameBytesLookup = { byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()) },
                fastQaRouter = FastQaDecisionRouter(fakeExec),
            )

            val trace = harness.processFastQaCycle(roomIdHint = "living_room", nowMs = 11_500L)
            assertNotNull(trace)
            assertFalse("FastQA 命中唤醒" in seenContexts.single(), "Already-dispatched audio must be filtered out of subsequent VISION_FRAME FastQA context!")
            assertFalse(askButlerLlmCalled, "Non-audio cache_epoch_mismatch MUST NOT fall back into askButler with raw internal context!")
            assertTrue(store.listRecentChatEpisodes(10).isEmpty(), "No bogus chat episode with internal event log userPrompt may be created!")
        }
    }

    @Test
    fun `audio FastQA stays available during THROTTLED and replaces Step-2 meta-audit prose with spoken reply`() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            engine.updateBatteryThermalState(45.2f, charging = true) // THROTTLED

            var fastQaEvaluations = 0
            val fakeExec = object : FastQaExecutor {
                override fun isAvailable(): Boolean = engine.currentThermalStage() == ThermalStage.NORMAL
                override fun isAvailableForAudio(): Boolean = engine.currentThermalStage() != ThermalStage.CRITICAL
                override fun hardwareProfile(): NativeHardwareProfile = NativeHardwareProfile(
                    nativeLibraryLoaded = true,
                    activeAccelerator = "Hexagon NPU",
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
                    fastQaEvaluations += 1
                    return FastQaEvaluationResult(
                        ok = true,
                        cacheEpochId = 99L,
                        kvRollbackOk = true,
                        answers = mapOf(
                            "p_need_react" to yn(0.95f),
                            "p_danger" to yn(0.01f),
                            "p_memorize" to yn(0.05f),
                            "p_sensitive" to yn(0.01f),
                            "p_need_cloud" to yn(0.05f),
                            "p_need_vision" to yn(0.05f),
                        ),
                    )
                }
                override suspend fun completeFromCached(
                    expectedCacheEpochId: Long,
                    continuationPrompt: String,
                    maxTokens: Int,
                    useMtp: Boolean,
                ): CachedCompletionResult = CachedCompletionResult(ok = true, text = "用户询问客厅温度。")
                override suspend fun completeLocal(request: ChatCompletionRequest): ChatCompletionResponse? = null
            }

            val router = FastQaDecisionRouter(fakeExec)
            // 1. Background non-audio input is paused during THROTTLED
            val bgOutcome = router.evaluateAndRoute(
                FastQaInputBundle(contextText = "例行传感更新", roomId = "living_room", sourceChannel = "VISION_FRAME"),
            )
            assertEquals(DecisionRoute.SILENT_NO_OP, bgOutcome.trace.route)
            assertEquals(0, fastQaEvaluations)

            // 2. Audio input is allowed during THROTTLED and replaces Step-2 meta-audit prose with spoken reply!
            var step = 0
            val llmBackend = object : InferenceBackend {
                override val backendName: String = "local:gemma-4"
                override val supportsVision: Boolean = false
                override val isLocalOnDevice: Boolean = true
                override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                    step += 1
                    return if (step == 1) {
                        ChatCompletionResponse(
                            modelUsed = backendName,
                            content = "",
                            toolCalls = listOf(
                                com.miloco.core.domain.ChatToolCall(
                                    id = "tc_speak",
                                    name = "ask_via_speaker",
                                    argumentsJson = """{"roomId":"living_room","shortPrompt":"客厅现在的温度是 26 度，湿度是 58%。"}""",
                                ),
                            ),
                        )
                    } else {
                        ChatCompletionResponse(
                            modelUsed = backendName,
                            content = "已向住户汇报客厅的当前温度和湿度。",
                            toolCalls = emptyList(),
                        )
                    }
                }
            }

            val harness = ButlerHarness(
                engine = engine,
                llmBackend = llmBackend,
                speakerAskHandler = { _, _ -> "" },
                fastQaRouter = router,
            )

            val spokenPcm = ByteArray(16_000) { i -> if (i % 2 == 0) 0 else 4 }
            engine.ingestAmbientAudioSegment(
                roomId = "living_room",
                sourceId = "android_host_mic",
                segment = AcousticSegment(
                    pcm16LeBytes = spokenPcm,
                    sampleRateHz = 16_000,
                    durationMs = 500L,
                    peakRms = 1024.0,
                    meanRms = 800.0,
                    noiseFloorRms = 120.0,
                    triggerKind = AcousticTriggerKind.SPEECH_ACTIVITY,
                    capturedAtMs = 20_000L,
                ),
                nowMs = 20_000L,
            )

            val trace = harness.processFastQaCycle(roomIdHint = "living_room", nowMs = 20_500L)
            assertNotNull(trace)
            assertEquals(1, fastQaEvaluations, "Audio FastQA must still run during THROTTLED!")
            val episodes = store.listRecentChatEpisodes(5)
            assertEquals(1, episodes.size)
            assertEquals(
                "客厅现在的温度是 26 度，湿度是 58%。",
                episodes.single().auditSummary,
                "Chat episode auditSummary must show the real spoken answer rather than meta-audit prose!",
            )
        }
    }

    @Test
    fun `audio FastQA stays audio-only on clear wake and chatter while gray-zone pulls contemporaneous vision and can veto false wake`() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val passImageCounts = ArrayList<Int>()
            val passContexts = ArrayList<String>()
            var snapshotPulls = 0
            var evalMode = "clear_wake"

            // Recent non-refresh motion frame (21 changed blocks, 1s before audio!)
            engine.ingestEvent(
                com.miloco.core.domain.PerceptEventInput(
                    eventTimeMs = 10_000L,
                    roomId = "living_room",
                    modality = com.miloco.core.domain.Modality.VISION,
                    salience = com.miloco.core.domain.Salience.URGENT,
                    source = "cam_living",
                    summary = "客厅画面出现明显动态变化(变化区块=21/256)",
                    payload = kotlinx.serialization.json.buildJsonObject {
                        put("trigger_kind", kotlinx.serialization.json.JsonPrimitive("motion"))
                        put("changed_blocks", kotlinx.serialization.json.JsonPrimitive(21))
                    },
                    mediaRef = com.miloco.core.domain.MediaRef("cam_living", "frm_motion_21", 10_000L, 0.9f),
                ),
            )

            val fakeExec = object : FastQaExecutor {
                override fun isAvailable(): Boolean = true
                override fun hardwareProfile(): NativeHardwareProfile = NativeHardwareProfile(
                    nativeLibraryLoaded = true,
                    activeAccelerator = "Fake-CUDA",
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
                    passImageCounts.add(imageJpegs.size)
                    passContexts.add(contextText)
                    val ans = when {
                        evalMode == "clear_wake" -> mapOf(
                            // Unambiguous high-confidence wake (>0.88) skips Pass-2 vision pull completely!
                            "p_need_react" to yn(0.97f),
                            "p_danger" to yn(0.01f),
                            "p_need_think" to yn(0.10f),
                            "p_need_ambient_ctx" to yn(0.05f),
                        )
                        evalMode == "gray_zone_veto" && imageJpegs.isEmpty() -> mapOf(
                            // Ambiguous audio (0.62 in [0.20, 0.88]) triggers contemporaneous Pass-2 vision check!
                            "p_need_react" to yn(0.62f),
                            "p_danger" to yn(0.02f),
                            "p_need_think" to yn(0.15f),
                            "p_need_ambient_ctx" to yn(0.10f),
                        )
                        evalMode == "gray_zone_veto" && imageJpegs.isNotEmpty() -> mapOf(
                            // Vision confirms resident is typing toward laptop -> Pass-2 VETOES false wake!
                            "p_need_react" to yn(0.08f),
                            "p_danger" to yn(0.01f),
                        )
                        else -> mapOf(
                            // Benign background chatter (<0.20) MUST NOT pull camera!
                            "p_need_react" to yn(0.04f),
                            "p_danger" to yn(0.01f),
                            "p_need_think" to yn(0.02f),
                            "p_need_ambient_ctx" to yn(0.03f),
                        )
                    }
                    return FastQaEvaluationResult(
                        ok = true,
                        cacheEpochId = passImageCounts.size.toLong(),
                        kvRollbackOk = true,
                        waves = 1,
                        totalSuffixTokens = 96,
                        parallelProbesMax = questions.size,
                        answers = ans,
                    )
                }
                override suspend fun completeFromCached(
                    expectedCacheEpochId: Long,
                    continuationPrompt: String,
                    maxTokens: Int,
                    useMtp: Boolean,
                ): CachedCompletionResult = CachedCompletionResult(ok = true, text = "用户要求关闭客厅灯。")
                override suspend fun completeLocal(request: ChatCompletionRequest): ChatCompletionResponse? = null
            }

            val spoken = ArrayList<String>()
            val harness = ButlerHarness(
                engine = engine,
                llmBackend = object : InferenceBackend {
                    override val backendName: String = "cloud-probe"
                    override val supportsVision: Boolean = false
                    override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse =
                        ChatCompletionResponse(modelUsed = backendName, content = "ok")
                },
                cameraSource = object : com.miloco.core.domain.CameraSource {
                    override val sourceName: String = "fake-cam"
                    override suspend fun captureSnapshot(cameraId: String): ByteArray {
                        snapshotPulls += 1
                        return byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
                    }
                },
                frameBytesLookup = { byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()) },
                voiceReplySpeakerHandler = { r, txt ->
                    spoken.add("$r:$txt")
                    SpeakerSpeakResult(spoken = true, actualRoomId = r, speakerId = "spk_$r")
                },
                fastQaRouter = FastQaDecisionRouter(fakeExec),
            )

            val pcm = ByteArray(16_000) { i -> if (i % 2 == 0) 0 else 5 }
            // Case 1: Clear high-confidence wake (>0.88) stays 1-pass audio-only even with recent motion frame
            engine.ingestAmbientAudioSegment(
                roomId = "living_room",
                sourceId = "android_host_mic",
                segment = AcousticSegment(pcm, 16_000, 500L, 1200.0, 900.0, 150.0, AcousticTriggerKind.SPEECH_ACTIVITY, 11_000L),
                nowMs = 11_000L,
            )
            val activeTrace = harness.processFastQaCycle(roomIdHint = "living_room", nowMs = 11_100L)
            assertNotNull(activeTrace)
            assertEquals(listOf(0), passImageCounts, "Clear wake (p=0.97 > 0.88) must stay audio-only (0 images) even with fresh motion frame!")
            assertFalse("| VISION |" in passContexts.first(), "Passive/motion VISION text lines must be stripped from audio Pass 1 context!")
            assertEquals(0, snapshotPulls)
            assertEquals(DecisionRoute.LOCAL_SHARED_KV, activeTrace.route)
            assertTrue(activeTrace.vector.pNeedReact >= 0.95f)
            assertTrue(spoken.isNotEmpty())

            // Case 2: Gray-zone audio (0.62) pulls 1 contemporaneous frame and VETOES false wake down to 0.08!
            evalMode = "gray_zone_veto"
            passImageCounts.clear()
            spoken.clear()
            engine.ingestAmbientAudioSegment(
                roomId = "living_room",
                sourceId = "android_host_mic",
                segment = AcousticSegment(pcm, 16_000, 500L, 1200.0, 900.0, 150.0, AcousticTriggerKind.SPEECH_ACTIVITY, 16_000L),
                nowMs = 16_000L,
            )
            val vetoTrace = harness.processFastQaCycle(roomIdHint = "living_room", nowMs = 16_200L)
            assertNotNull(vetoTrace)
            assertEquals(listOf(0, 1), passImageCounts, "Gray-zone audio must pull 1 contemporaneous frame in Pass 2!")
            assertEquals(1, snapshotPulls)
            assertEquals(DecisionRoute.SILENT_NO_OP, vetoTrace.route, "Pass-2 vision must be allowed to veto gray-zone audio false wake!")
            assertTrue(vetoTrace.pass2VisionVetoed)
            assertTrue(vetoTrace.vector.pNeedReact < 0.20f)
            assertTrue(spoken.isEmpty())

            // Case 3: Silent chatter (<0.20) must NOT waste a camera pull
            evalMode = "silent_chatter"
            passImageCounts.clear()
            engine.ingestAmbientAudioSegment(
                roomId = "living_room",
                sourceId = "android_host_mic",
                segment = AcousticSegment(pcm, 16_000, 500L, 1200.0, 900.0, 150.0, AcousticTriggerKind.SPEECH_ACTIVITY, 20_000L),
                nowMs = 20_000L,
            )
            val silentTrace = harness.processFastQaCycle(roomIdHint = "living_room", nowMs = 20_100L)
            assertNotNull(silentTrace)
            assertEquals(DecisionRoute.SILENT_NO_OP, silentTrace.route)
            assertEquals(listOf(0), passImageCounts, "Benign silent chatter must NOT trigger a 2nd vision pass!")
            assertEquals(1, snapshotPulls, "Camera must not be pulled on benign silent chatter!")
        }
    }

    @Test
    fun `finish_turn promotes NO_OP to ACTED after ask_via_speaker and replaces meta-audit prose with spoken reply`() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            var step = 0
            val harness = ButlerHarness(
                engine = engine,
                llmBackend = object : InferenceBackend {
                    override val backendName: String = "local:gemma-4"
                    override val supportsVision: Boolean = false
                    override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                        step += 1
                        return if (step == 1) {
                            ChatCompletionResponse(
                                modelUsed = backendName,
                                content = "",
                                toolCalls = listOf(
                                    com.miloco.core.domain.ChatToolCall(
                                        id = "tc1",
                                        name = "ask_via_speaker",
                                        argumentsJson = """{"roomId":"living_room","shortPrompt":"书房现在温度 27.5 度，湿度 62%。"}""",
                                    ),
                                ),
                            )
                        } else {
                            ChatCompletionResponse(
                                modelUsed = backendName,
                                content = "已向住户播报书房温度和湿度。",
                                toolCalls = listOf(
                                    com.miloco.core.domain.ChatToolCall(
                                        id = "tc2",
                                        name = "finish_turn",
                                        argumentsJson = """{"decision":"NO_OP","auditSummary":"已向住户汇报书房温湿度。"}""",
                                    ),
                                ),
                            )
                        }
                    }
                },
                speakerAskHandler = { _, _ -> "" },
            )

            val ep = harness.askButler(
                userRequest = "用户询问书房温度。",
                callerRole = MemberRole.MEMBER,
                inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                sourceRoomId = "living_room",
                nowMs = 10_000L,
            )
            assertEquals(com.miloco.core.domain.TurnDecision.ACTED, ep.decision, "Spoken turn must be recorded as ACTED, not NO_OP!")
            assertEquals("书房现在温度 27.5 度，湿度 62%。", ep.auditSummary, "Meta-audit prose + finish_turn summary must be replaced by actual spoken prompt!")
        }
    }

    @Test
    fun `expired or CRITICAL-discarded audio events are annotated cleanly instead of staying stuck on pending`() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val pcm = ByteArray(16_000) { i -> if (i % 2 == 0) 0 else 4 }

            val ev1 = engine.ingestAmbientAudioSegment(
                roomId = "living_room",
                sourceId = "android_host_mic",
                segment = AcousticSegment(pcm, 16_000, 500L, 1000.0, 800.0, 120.0, AcousticTriggerKind.SPEECH_ACTIVITY, 10_000L),
                nowMs = 10_000L,
            )!!
            // Advance beyond 90s TTL: calling hasPendingInMemoryAudio() FIRST must NOT silently drop without annotating;
            // pruneExpiredInMemoryAudioAndAnnotate() must still annotate the SQLite row cleanly!
            val expiredNow = 10_000L + MilocoEngine.IN_MEMORY_AUDIO_TTL_MS + 5_000L
            assertFalse(engine.hasPendingInMemoryAudio(nowMs = expiredNow))
            assertEquals(1, engine.pruneExpiredInMemoryAudioAndAnnotate(nowMs = expiredNow))
            val expiredRow = engine.recentEvents(10).first { it.ingestSeq == ev1.ingestSeq }
            assertFalse("待多模态 FastQA 判别" in expiredRow.summary, "Expired audio event must not stay stuck on pending: ${expiredRow.summary}")
            assertTrue("过期丢弃" in expiredRow.summary, "Expected expiry reason in summary: ${expiredRow.summary}")

            // Urgent sensor/system alert lines MUST survive audio context filtering while passive telemetry jitter is stripped
            val filtered = FastQaDecisionRouter.buildAnnotatedContextText(
                rawContext = """
                    当前家居模式: HOME | 房间: 书房
                    - [seq=10 | IOT_TELEMETRY | 书房] 温度 26.1°C
                    - [seq=11 | IOT_TELEMETRY | 书房] 书房 CO2 浓度超标告警 (1850 ppm)
                    - [seq=12 | SYSTEM | 书房] 温度异常骤升警报
                    - [seq=13 | VISION | 书房] 书房画面出现明显动态变化(变化区块=21/256)
                """.trimIndent(),
                sceneImageCount = 0,
                memberRefs = emptyList(),
                hasAudio = true,
                isDirectUser = false,
                roomLabel = "书房",
            )
            assertFalse("26.1°C" in filtered, "Passive telemetry jitter should be stripped: $filtered")
            assertFalse("变化区块=21" in filtered, "Non-alert vision motion line should be stripped: $filtered")
            assertTrue("CO2 浓度超标告警" in filtered, "Urgent CO2 alert must be preserved: $filtered")
            assertTrue("温度异常骤升警报" in filtered, "Urgent system alert must be preserved: $filtered")

            val ev2 = engine.ingestAmbientAudioSegment(
                roomId = "living_room",
                sourceId = "android_host_mic",
                segment = AcousticSegment(pcm, 16_000, 500L, 1000.0, 800.0, 120.0, AcousticTriggerKind.SPEECH_ACTIVITY, 200_000L),
                nowMs = 200_000L,
            )!!
            val drainedSeq = engine.discardPendingInMemoryAudio("高温保护暂停 FastQA 判别", nowMs = 201_000L)
            assertEquals(ev2.ingestSeq, drainedSeq)
            val critRow = engine.recentEvents(10).first { it.ingestSeq == ev2.ingestSeq }
            assertTrue("高温保护暂停" in critRow.summary, "CRITICAL-discarded audio must be annotated cleanly: ${critRow.summary}")
        }
    }
}
