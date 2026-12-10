package com.miloco.core.harness

import com.miloco.core.domain.DecisionRoute
import com.miloco.core.domain.DeviceCategory
import com.miloco.core.domain.DeviceInfo
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.MockHomeDriver
import com.miloco.core.domain.TimestampedCameraFrame
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.inference.CachedCompletionResult
import com.miloco.core.inference.FastQaAnswer
import com.miloco.core.inference.FastQaEvaluationResult
import com.miloco.core.inference.FastQaQuestionSpec
import com.miloco.core.inference.NativeHardwareProfile
import com.miloco.core.inference.OrderedMediaItem
import com.miloco.core.storage.MilocoStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive

class SliceBFastQaOrderedAndVetoTest {
    private val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
    private val fakePcm = ByteArray(16_000) { idx -> if (idx % 2 == 0) 0 else 6 }

    private fun hw() = NativeHardwareProfile(
        nativeLibraryLoaded = true,
        activeAccelerator = "Fake-CUDA",
        mtmdAudioReady = true,
        mtmdVisionReady = true,
    )

    private fun prob(pos: Float, valid: Boolean = true, posOpt: String = "回应", negOpt: String = "忽略") =
        FastQaAnswer(
            topOption = if (pos >= 0.5f) posOpt else negOpt,
            positiveProb = pos,
            probabilities = mapOf(posOpt to pos, negOpt to (1f - pos)),
            valid = valid,
        )

    @Test
    fun `invalid or missing p_need_react fails closed to silent no-op`() = runTest {
        val exec = object : FastQaExecutor {
            override fun isAvailable(): Boolean = true
            override fun hardwareProfile(): NativeHardwareProfile = hw()
            override suspend fun evaluateFastQa(
                systemPrompt: String,
                contextText: String,
                imageJpegs: List<ByteArray>,
                audioPcm16k: ByteArray?,
                questions: List<FastQaQuestionSpec>,
            ): FastQaEvaluationResult = error("Should call evaluateFastQaOrdered")

            override suspend fun evaluateFastQaOrdered(
                systemPrompt: String,
                contextText: String,
                mediaItems: List<OrderedMediaItem>,
                questions: List<FastQaQuestionSpec>,
            ): FastQaEvaluationResult = FastQaEvaluationResult(
                ok = true,
                cacheEpochId = 1L,
                kvRollbackOk = true,
                waves = 1,
                totalSuffixTokens = 92,
                parallelProbesMax = questions.size,
                answers = mapOf(
                    // Simulate C++ fail-closed valid=false when options collide or are un-tokenizable
                    "p_need_react" to prob(0.95f, valid = false),
                    "p_danger" to prob(0.01f, valid = true, posOpt = "有", negOpt = "无"),
                ),
            )

            override suspend fun completeFromCached(
                expectedCacheEpochId: Long,
                continuationPrompt: String,
                maxTokens: Int,
                useMtp: Boolean,
            ): CachedCompletionResult? = null

            override suspend fun completeLocal(request: com.miloco.core.domain.ChatCompletionRequest) = null
        }

        val router = FastQaDecisionRouter(exec)
        val outcome = router.evaluateAndRoute(
            input = FastQaInputBundle(
                contextText = "房间: 书房",
                roomId = "study",
                roomName = "书房",
                audioPcm16k = fakePcm,
                audioCapturedAtMs = 10_000L,
            ),
            egressPolicy = EgressPolicy(zeroEgress = true),
            nowMs = 10_200L,
        )

        assertEquals(0f, outcome.trace.vector.pNeedReact, "Invalid FastQA answer must fail-closed to 0f")
        assertEquals(DecisionRoute.SILENT_NO_OP, outcome.trace.route)
        assertEquals(1, outcome.trace.waves)
        assertEquals(92, outcome.trace.totalSuffixTokens)
    }

    @Test
    fun `gray-zone contemporaneous pass2 sends inline labeled image before audio, vetoes false wake, and keeps danger non-downgrading`() = runTest {
        val capturedMediaPerPass = mutableListOf<List<OrderedMediaItem>>()
        val capturedContexts = mutableListOf<String>()
        val exec = object : FastQaExecutor {
            override fun isAvailable(): Boolean = true
            override fun hardwareProfile(): NativeHardwareProfile = hw()
            override suspend fun evaluateFastQa(
                systemPrompt: String,
                contextText: String,
                imageJpegs: List<ByteArray>,
                audioPcm16k: ByteArray?,
                questions: List<FastQaQuestionSpec>,
            ): FastQaEvaluationResult = error("Should call evaluateFastQaOrdered")

            override suspend fun evaluateFastQaOrdered(
                systemPrompt: String,
                contextText: String,
                mediaItems: List<OrderedMediaItem>,
                questions: List<FastQaQuestionSpec>,
            ): FastQaEvaluationResult {
                capturedMediaPerPass += mediaItems
                capturedContexts += contextText
                val isPass2 = mediaItems.any { it.type == OrderedMediaItem.IMAGE }
                return if (!isPass2) {
                    FastQaEvaluationResult(
                        ok = true,
                        cacheEpochId = 10L,
                        kvRollbackOk = true,
                        mediaCount = mediaItems.size,
                        waves = 1,
                        totalSuffixTokens = 104,
                        parallelProbesMax = questions.size,
                        answers = mapOf(
                            "p_need_react" to prob(0.66f),
                            "p_danger" to prob(0.54f, posOpt = "有", negOpt = "无"),
                            "p_need_think" to prob(0.18f, posOpt = "需要", negOpt = "直接"),
                            "p_need_ambient_ctx" to prob(0.22f, posOpt = "是", negOpt = "否"),
                        ),
                    )
                } else {
                    FastQaEvaluationResult(
                        ok = true,
                        cacheEpochId = 11L,
                        kvRollbackOk = true,
                        mediaCount = mediaItems.size,
                        waves = 1,
                        totalSuffixTokens = 44,
                        parallelProbesMax = questions.size,
                        answers = mapOf(
                            // Vision vetoes addressee false wake (0.66 -> 0.11), while lower p_danger (0.20) MUST NOT downgrade 0.54!
                            "p_need_react" to prob(0.11f),
                            "p_danger" to prob(0.20f, posOpt = "有", negOpt = "无"),
                        ),
                    )
                }
            }

            override suspend fun completeFromCached(
                expectedCacheEpochId: Long,
                continuationPrompt: String,
                maxTokens: Int,
                useMtp: Boolean,
            ): CachedCompletionResult? = null

            override suspend fun completeLocal(request: com.miloco.core.domain.ChatCompletionRequest) = null
        }

        val router = FastQaDecisionRouter(exec)
        val outcome = router.evaluateAndRoute(
            input = FastQaInputBundle(
                contextText = "房间: 书房",
                roomId = "study",
                roomName = "书房",
                audioPcm16k = fakePcm,
                audioCapturedAtMs = 50_000L,
                roomHasAuthorizedCamera = true,
                roomLiveStateText = "书房此刻设备状态：24.7°C｜吸顶灯=开｜空调=关",
            ),
            egressPolicy = EgressPolicy(zeroEgress = true),
            onDemandTimestampedFramePuller = { TimestampedCameraFrame(fakeJpeg, capturedAtMs = 51_500L) },
            nowMs = 51_600L,
        )

        assertEquals(2, capturedMediaPerPass.size)
        assertEquals(listOf(OrderedMediaItem.AUDIO), capturedMediaPerPass[0].map { it.type })
        assertEquals(listOf(OrderedMediaItem.AUDIO, OrderedMediaItem.IMAGE), capturedMediaPerPass[1].map { it.type })
        assertTrue("书房麦克风刚录到的语音" in capturedMediaPerPass[1][0].label)
        assertTrue("书房此刻摄像头画面" in capturedMediaPerPass[1][1].label)
        assertTrue("书房此刻设备状态：24.7°C｜吸顶灯=开｜空调=关" in capturedContexts[0])
        assertTrue(outcome.trace.pass2VisionVetoed)
        assertTrue(outcome.trace.hasVision)
        assertTrue(outcome.trace.visionPulledOnDemand)
        assertEquals(0.11f, outcome.trace.vector.pNeedReact)
        assertEquals(0.54f, outcome.trace.vector.pDanger, "Pass-2 vision must never downgrade acoustic p_danger!")
        assertEquals(DecisionRoute.SEMANTIC_DANGER_CHECK, outcome.trace.route)
        assertEquals(104, outcome.trace.totalSuffixTokens, "Pass-1 max suffix tokens must be preserved across Pass-2!")
        assertEquals(1, outcome.trace.waves)
    }

    @Test
    fun `stale contemporaneous frame over 5s and failed pass2 never override or fabricate vision`() = runTest {
        var calls = 0
        var failPass2 = false
        val exec = object : FastQaExecutor {
            override fun isAvailable(): Boolean = true
            override fun hardwareProfile(): NativeHardwareProfile = hw()
            override suspend fun evaluateFastQa(
                systemPrompt: String,
                contextText: String,
                imageJpegs: List<ByteArray>,
                audioPcm16k: ByteArray?,
                questions: List<FastQaQuestionSpec>,
            ): FastQaEvaluationResult = error("Should call evaluateFastQaOrdered")

            override suspend fun evaluateFastQaOrdered(
                systemPrompt: String,
                contextText: String,
                mediaItems: List<OrderedMediaItem>,
                questions: List<FastQaQuestionSpec>,
            ): FastQaEvaluationResult {
                calls += 1
                val isPass2 = mediaItems.any { it.type == OrderedMediaItem.IMAGE }
                if (isPass2 && failPass2) {
                    return FastQaEvaluationResult(ok = false, error = "mtmd_vision_failed")
                }
                return FastQaEvaluationResult(
                    ok = true,
                    cacheEpochId = calls.toLong(),
                    kvRollbackOk = true,
                    mediaCount = mediaItems.size,
                    waves = 1,
                    totalSuffixTokens = 98,
                    parallelProbesMax = questions.size,
                    answers = mapOf(
                        "p_need_react" to prob(0.58f),
                        "p_danger" to prob(0.01f, posOpt = "有", negOpt = "无"),
                        "p_need_think" to prob(0.10f, posOpt = "需要", negOpt = "直接"),
                        "p_need_ambient_ctx" to prob(0.10f, posOpt = "是", negOpt = "否"),
                    ),
                )
            }

            override suspend fun completeFromCached(
                expectedCacheEpochId: Long,
                continuationPrompt: String,
                maxTokens: Int,
                useMtp: Boolean,
            ): CachedCompletionResult? = null

            override suspend fun completeLocal(request: com.miloco.core.domain.ChatCompletionRequest) = null
        }

        val router = FastQaDecisionRouter(exec)

        // Case A: Stale frame (9s older than audio) -> rejected BEFORE Pass-2 inference!
        val staleOutcome = router.evaluateAndRoute(
            input = FastQaInputBundle(
                contextText = "房间: 书房",
                roomId = "study",
                roomName = "书房",
                audioPcm16k = fakePcm,
                audioCapturedAtMs = 60_000L,
                roomHasAuthorizedCamera = true,
            ),
            egressPolicy = EgressPolicy(zeroEgress = true),
            onDemandTimestampedFramePuller = { TimestampedCameraFrame(fakeJpeg, capturedAtMs = 51_000L) },
            nowMs = 60_200L,
        )
        assertEquals(1, calls, "Stale frame (>5s) must skip Pass-2 inference completely")
        assertFalse(staleOutcome.trace.hasVision)
        assertFalse(staleOutcome.trace.visionPulledOnDemand)
        assertTrue("同期帧过期" in staleOutcome.trace.note)
        assertEquals(0.58f, staleOutcome.trace.vector.pNeedReact)

        // Case B: Fresh frame, but Pass-2 inference fails -> never fabricates hasVision=true or drops Pass-1 verdict
        failPass2 = true
        calls = 0
        val failedOutcome = router.evaluateAndRoute(
            input = FastQaInputBundle(
                contextText = "房间: 书房",
                roomId = "study",
                roomName = "书房",
                audioPcm16k = fakePcm,
                audioCapturedAtMs = 70_000L,
                roomHasAuthorizedCamera = true,
            ),
            egressPolicy = EgressPolicy(zeroEgress = true),
            onDemandTimestampedFramePuller = { TimestampedCameraFrame(fakeJpeg, capturedAtMs = 70_400L) },
            nowMs = 70_500L,
        )
        assertEquals(2, calls)
        assertFalse(failedOutcome.trace.hasVision, "Failed Pass-2 must NOT fabricate hasVision=true")
        assertFalse(failedOutcome.trace.visionPulledOnDemand)
        assertTrue("同期视觉复判失败" in failedOutcome.trace.note)
        assertEquals(0.58f, failedOutcome.trace.vector.pNeedReact)
        assertEquals(DecisionRoute.LOCAL_SHARED_KV, failedOutcome.trace.route)
    }

    @Test
    fun `invalid pass2 addressee answer still preserves elevated pass2 danger and advances native cache epoch`() = runTest {
        val exec = object : FastQaExecutor {
            override fun isAvailable(): Boolean = true
            override fun hardwareProfile(): NativeHardwareProfile = hw()
            override suspend fun evaluateFastQa(
                systemPrompt: String,
                contextText: String,
                imageJpegs: List<ByteArray>,
                audioPcm16k: ByteArray?,
                questions: List<FastQaQuestionSpec>,
            ): FastQaEvaluationResult = error("Should call evaluateFastQaOrdered")

            override suspend fun evaluateFastQaOrdered(
                systemPrompt: String,
                contextText: String,
                mediaItems: List<OrderedMediaItem>,
                questions: List<FastQaQuestionSpec>,
            ): FastQaEvaluationResult {
                val isPass2 = mediaItems.any { it.type == OrderedMediaItem.IMAGE }
                return if (!isPass2) {
                    FastQaEvaluationResult(
                        ok = true,
                        cacheEpochId = 20L,
                        kvRollbackOk = true,
                        waves = 1,
                        totalSuffixTokens = 160,
                        parallelProbesMax = questions.size,
                        answers = mapOf(
                            "p_need_react" to prob(0.60f, posOpt = "YES", negOpt = "NO"),
                            "p_danger" to prob(0.05f, posOpt = "YES", negOpt = "NO"),
                        ),
                    )
                } else {
                    FastQaEvaluationResult(
                        ok = true,
                        cacheEpochId = 21L,
                        kvRollbackOk = true,
                        waves = 1,
                        totalSuffixTokens = 70,
                        parallelProbesMax = questions.size,
                        answers = mapOf(
                            "p_need_react" to prob(0.10f, valid = false, posOpt = "YES", negOpt = "NO"),
                            "p_danger" to prob(0.92f, valid = true, posOpt = "YES", negOpt = "NO"),
                        ),
                    )
                }
            }

            override suspend fun completeFromCached(
                expectedCacheEpochId: Long,
                continuationPrompt: String,
                maxTokens: Int,
                useMtp: Boolean,
            ): CachedCompletionResult? = null

            override suspend fun completeLocal(request: com.miloco.core.domain.ChatCompletionRequest) = null
        }

        val router = FastQaDecisionRouter(exec)
        val outcome = router.evaluateAndRoute(
            input = FastQaInputBundle(
                contextText = "房间: 书房",
                roomId = "study",
                roomName = "书房",
                audioPcm16k = fakePcm,
                audioCapturedAtMs = 80_000L,
                roomHasAuthorizedCamera = true,
            ),
            egressPolicy = EgressPolicy(zeroEgress = true),
            onDemandTimestampedFramePuller = { TimestampedCameraFrame(fakeJpeg, capturedAtMs = 80_200L) },
            nowMs = 80_300L,
        )

        assertEquals(21L, outcome.trace.cacheEpochId, "Must advance cacheEpochId once native Pass-2 overwrote seq_id=0!")
        assertEquals(0.92f, outcome.trace.vector.pDanger, "Valid Pass-2 danger evidence must not be discarded!")
        assertEquals(0.60f, outcome.trace.vector.pNeedReact, "Invalid Pass-2 addressee must keep Pass-1 pNeedReact!")
        assertEquals(DecisionRoute.SEMANTIC_DANGER_VERIFY, outcome.trace.route)
        assertFalse(outcome.trace.hasVision)
        assertFalse(outcome.trace.pass2VisionVetoed)
    }

    @Test
    fun `compact room live state for FastQA renders source room TV climate and devices only`() = runTest {
        MilocoStore.openInMemory().use { store ->
            val devices = listOf(
                DeviceInfo(
                    id = "climate_living", name = "客厅温湿度", roomId = "living_room",
                    category = DeviceCategory.CLIMATE_SENSOR,
                    properties = mapOf("temperature" to JsonPrimitive(23.5), "humidity" to JsonPrimitive(48)),
                ),
                DeviceInfo(
                    id = "tv_living", name = "客厅电视", roomId = "living_room",
                    category = DeviceCategory.TELEVISION,
                    properties = mapOf("on" to JsonPrimitive(true), "volume" to JsonPrimitive(45)),
                ),
                DeviceInfo(
                    id = "light_living", name = "客厅主灯", roomId = "living_room",
                    category = DeviceCategory.LIGHT,
                    properties = mapOf("on" to JsonPrimitive(false)),
                ),
                DeviceInfo(
                    id = "ac_study", name = "书房空调", roomId = "study",
                    category = DeviceCategory.AIR_CONDITIONER,
                    properties = mapOf("on" to JsonPrimitive(true), "target_temp" to JsonPrimitive(26)),
                ),
            )
            val engine = MilocoEngine.createWithDriver(store, MockHomeDriver(devices))
            val world = engine.worldSummary()
            val livingLine = ButlerHarness.buildCompactRoomLiveStateForFastQa(world, "living_room")
            assertTrue("客厅此刻设备状态：" in livingLine, livingLine)
            assertTrue("23.5°C" in livingLine && "湿度48%" in livingLine, livingLine)
            assertTrue("客厅电视=开(音量45)" in livingLine, livingLine)
            assertTrue("客厅主灯=关" in livingLine, livingLine)
            assertFalse("书房空调" in livingLine, "Must not leak other rooms into source-room FastQA state: $livingLine")
        }
    }
}
