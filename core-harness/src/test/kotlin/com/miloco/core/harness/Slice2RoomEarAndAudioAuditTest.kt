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
            val ftsHits = store.searchMemoriesFts("三亚", limit = 5)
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
}
