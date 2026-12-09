package com.miloco.core.harness

import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.DecisionRoute
import com.miloco.core.domain.DecisionTrace
import com.miloco.core.domain.DecisionVector
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.MediaRef
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.Modality
import com.miloco.core.domain.PerceptEventInput
import com.miloco.core.domain.Salience
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.inference.CachedCompletionResult
import com.miloco.core.inference.FastQaEvaluationResult
import com.miloco.core.inference.FastQaQuestionSpec
import com.miloco.core.inference.NativeHardwareProfile
import com.miloco.core.storage.MilocoStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class Slice3DualModeAndContextBreakdownTest {

    @Test
    fun `TurnContextBreakdown is persisted on EpisodeRecord and unconsumed frames are never misattributed`() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())

            // Ingest a VISION event carrying a masked keyframe BEFORE a text-only chat turn
            engine.ingestEvent(
                PerceptEventInput(
                    eventTimeMs = 10_000L,
                    roomId = "living_room",
                    modality = Modality.VISION,
                    salience = Salience.URGENT,
                    source = "cam_living",
                    summary = "客厅画面变化",
                    mediaRef = MediaRef(
                        cameraId = "cam_living",
                        frameId = "frame_unconsumed_1",
                        capturedAtMs = 10_000L,
                        privacyMasked = true,
                        salienceScore = 0.8f,
                    ),
                ),
            )

            // Text-only backend (supportsVision = false, no visionDescriber): the pre-turn frame is NEVER consumed!
            val textOnlyBackend = object : InferenceBackend {
                override val backendName: String = "local:gemma-4-E4B-it-Q4_0.gguf"
                override val supportsVision: Boolean = false
                override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse =
                    ChatCompletionResponse(modelUsed = backendName, content = "客厅现在温度舒适，灯光已关闭。")
            }
            val harness = ButlerHarness(
                engine = engine,
                llmBackend = textOnlyBackend,
                riskRouter = RiskRouter(store = store, verifierBackend = null),
                frameBytesLookup = { fakeJpeg },
            )

            val ep = harness.askButler(
                userRequest = "客厅现在怎么样？",
                callerRole = MemberRole.ADMIN,
                nowMs = 15_000L,
            )

            // Codex #32: unconsumed pre-turn frame MUST NOT be falsely recorded in evidenceFrameRefs!
            assertTrue(
                ep.evidenceFrameRefs.isEmpty(),
                "Unconsumed pre-turn keyframe must NOT be misattributed to evidenceFrameRefs: ${ep.evidenceFrameRefs}",
            )

            // Slice 3: Full structured TurnContextBreakdown MUST be populated and round-tripped from SQLite!
            val stored = store.listRecentEpisodes(limit = 5).firstOrNull { it.episodeId == ep.episodeId }
            assertNotNull(stored)
            val cb = stored.contextBreakdown
            assertNotNull(cb, "TurnContextBreakdown must be persisted on EpisodeRecord")
            assertTrue(cb.systemPrompt.contains("<house_atlas"), "System prompt breakdown must include house_atlas")
            assertTrue(cb.toolDeclarations.contains("inspect_camera"), "Tool declarations must list mounted tools")
            assertTrue(cb.currentTurnDelta.contains("客厅现在怎么样"), "Current turn delta must include user turn")
            assertEquals("ADMIN", cb.callerRole)
            assertEquals("TEXT_CHAT", cb.inputChannel)
            assertTrue(cb.thinkingEnabled)
            assertTrue(cb.kvPrefixHash.isNotBlank())
        }
    }

    @Test
    fun `FastQaDecisionRouter ring buffer retains up to 256 traces with recordedNote and verifierSummary`() {
        val dummyExec = object : FastQaExecutor {
            override fun isAvailable(): Boolean = false
            override fun hardwareProfile(): NativeHardwareProfile? = null
            override suspend fun evaluateFastQa(
                systemPrompt: String,
                contextText: String,
                imageJpegs: List<ByteArray>,
                audioPcm16k: ByteArray?,
                questions: List<FastQaQuestionSpec>,
            ): FastQaEvaluationResult? = null
            override suspend fun completeFromCached(
                expectedCacheEpochId: Long,
                continuationPrompt: String,
                maxTokens: Int,
                useMtp: Boolean,
            ): CachedCompletionResult? = null
            override suspend fun completeLocal(request: ChatCompletionRequest): ChatCompletionResponse? = null
        }
        val router = FastQaDecisionRouter(dummyExec)
        for (i in 1..270) {
            router.recordTrace(
                DecisionTrace(
                    traceId = "tr_$i",
                    timestampMs = i * 1000L,
                    sourceChannel = "AMBIENT_AUDIO",
                    route = DecisionRoute.SILENT_MEMORIZE,
                    vector = DecisionVector(pMemorize = 0.9f),
                    recordedNote = "静默记录第 $i 条",
                ),
            )
        }
        val all = router.recentTraces(limit = 300)
        assertEquals(256, all.size, "DecisionTrace ring buffer must retain 256 traces")
        assertEquals("静默记录第 270 条", all.first().recordedNote)
    }
}
