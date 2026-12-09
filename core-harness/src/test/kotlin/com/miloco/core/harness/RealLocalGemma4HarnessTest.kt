package com.miloco.core.harness

import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.CameraSource
import com.miloco.core.domain.CameraSpec
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.SchedulerConfig
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.inference.NativeAcceleratorPreference
import com.miloco.core.inference.UnifiedLocalChatBackend
import com.miloco.core.inference.UnifiedNativeInferenceEngine
import com.miloco.core.storage.MilocoStore
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RealLocalGemma4HarnessTest {
    private fun syntheticBrightRoomJpeg(): ByteArray {
        val img = BufferedImage(320, 240, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.color = Color(230, 225, 210)
        g.fillRect(0, 0, 320, 240)
        g.color = Color(120, 80, 40)
        g.fillRect(80, 140, 160, 80) // desk
        g.dispose()
        val out = ByteArrayOutputStream()
        ImageIO.write(img, "jpg", out)
        return out.toByteArray()
    }

    @Test
    fun realLocalGemma4EndToEndMultiTurnContextCameraVisionAndDeviceControl() = runTest {
        val modelDirPath = System.getProperty("miloco.test.model.dir")?.trim().orEmpty()
        if (modelDirPath.isEmpty()) return@runTest
        val modelDir = File(modelDirPath)
        val triad = UnifiedNativeInferenceEngine.discoverGemma4Triad(modelDir) ?: return@runTest
        val jniDir = System.getProperty("miloco.host.jni.dir")?.trim().orEmpty()

        val engineNative = UnifiedNativeInferenceEngine(nativeLibraryDir = jniDir)
        try {
            val (mainFile, mmprojFile, mtpFile) = triad
            val prof = engineNative.reloadDirectPaths(
                ggufPath = mainFile.absolutePath,
                mmprojPath = mmprojFile?.absolutePath.orEmpty(),
                mtpPath = mtpFile?.absolutePath.orEmpty(),
                isButlerCapable = true,
                acceleratorPreference = NativeAcceleratorPreference.CUDA_GPU,
            )
            assertTrue(!prof.loadedButlerModelFile.isNullOrBlank(), "Failed to load Gemma 4 E4B triad")

            val store = MilocoStore.openInMemory()
            try {
                val engine = MilocoEngine.createWithMock(store, SchedulerConfig(periodicTickSecs = 60))
                engine.setEgressPolicy(EgressPolicy(zeroEgress = true))
                engine.upsertCameraSpec(
                    CameraSpec(
                        id = "cam_study_offline",
                        name = "书房全景",
                        primaryRoom = "bedroom",
                        visibleRooms = listOf("bedroom"),
                        enabled = true,
                        audioMuted = true,
                    ),
                )

                val sampleJpeg = syntheticBrightRoomJpeg()
                val hybridCamSource = object : CameraSource {
                    override val sourceName: String = "test-local-cam-source"
                    override suspend fun captureSnapshot(cameraId: String): ByteArray? =
                        if (cameraId == "cam_living") sampleJpeg else null
                    override suspend fun captureRoiSnapshot(cameraId: String, roiRect: List<Float>): ByteArray? =
                        if (cameraId == "cam_living") sampleJpeg else null
                }

                val localBackend = UnifiedLocalChatBackend(engineNative)
                val fastQaRouter = FastQaDecisionRouter(DirectFastQaExecutor(engineNative))
                val harness = ButlerHarness(
                    engine = engine,
                    llmBackend = localBackend,
                    cameraSource = hybridCamSource,
                    fastQaRouter = fastQaRouter,
                )

                val t0 = 1_765_200_000_000L
                // Turn 1: Establish personal context + live indoor query
                val ep1 = harness.askButler("我叫小明，今晚 10 点准备去夜跑，先帮我看看客厅现在温度湿度多少？", callerRole = MemberRole.ADMIN, nowMs = t0)
                println("=== T1 === reply=${ep1.auditSummary} | pTok=${ep1.stepTraces.sumOf { it.promptTokens }} cTok=${ep1.stepTraces.sumOf { it.cachedPromptTokens }}")

                // A room voice follow-up between two App turns must reuse the same native prefix.
                val ep2 = harness.askButler(
                    "我刚才说我叫什么名字、今晚几点要去干嘛？",
                    callerRole = MemberRole.MEMBER,
                    nowMs = t0 + 30_000L,
                    inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                    sourceRoomId = "living_room",
                )
                println("=== T2 === reply=${ep2.auditSummary} | pTok=${ep2.stepTraces.sumOf { it.promptTokens }} cTok=${ep2.stepTraces.sumOf { it.cachedPromptTokens }}")

                // Turn 3: Leon's EXACT question on camera with NO live frame -> MUST call inspect_camera and honestly report unavailable (NEVER dangling "请稍等"!)
                val ep3 = harness.askButler("玄关的图像你看得到吗？", callerRole = MemberRole.ADMIN, nowMs = t0 + 60_000L)
                println("=== T3 (cam no frame) === reply=${ep3.auditSummary} | tools=${ep3.stepTraces.flatMap { it.toolCalls }.map { "${it.toolName}->${it.resultText.take(40)}" }}")

                // Turn 4: Leon's EXACT "？" follow-up -> MUST follow up on Turn 3 (camera), NOT dump generic weather/environment summary!
                val ep4 = harness.askButler("？", callerRole = MemberRole.ADMIN, nowMs = t0 + 90_000L)
                println("=== T4 ('？' follow-up) === reply=${ep4.auditSummary} | pTok=${ep4.stepTraces.sumOf { it.promptTokens }} cTok=${ep4.stepTraces.sumOf { it.cachedPromptTokens }}")

                // Turn 5: Camera WITH real local JPEG under zeroEgress=true -> MUST call inspect_camera and use LOCAL mmproj vision!
                val ep5 = harness.askButler("那你帮我看一下客厅摄像头现在的画面里有什么？", callerRole = MemberRole.ADMIN, nowMs = t0 + 120_000L)
                println("=== T5 (cam local mmproj) === reply=${ep5.auditSummary} | tools=${ep5.stepTraces.flatMap { it.toolCalls }.map { "${it.toolName}->${it.resultText.take(60)}" }}")

                // Turn 6: Device control -> MUST actually invoke control_device!
                val ep6 = harness.askButler("帮我把客厅主灯打开", callerRole = MemberRole.ADMIN, nowMs = t0 + 150_000L)
                println("=== T6 (control_device) === reply=${ep6.auditSummary} | actions=${ep6.actionsTaken} | tools=${ep6.stepTraces.flatMap { it.toolCalls }.map { "${it.toolName}(${it.argumentsJson})" }}")

                // Turn 7: Context follow-up on previous action
                val ep7 = harness.askButler("我上一句让你操作的是哪个设备？", callerRole = MemberRole.ADMIN, nowMs = t0 + 180_000L)
                println("=== T7 (action recall) === reply=${ep7.auditSummary} | pTok=${ep7.stepTraces.sumOf { it.promptTokens }} cTok=${ep7.stepTraces.sumOf { it.cachedPromptTokens }}")

                assertEquals(1, listOf(ep1, ep2, ep3).map { it.systemPrefixHash }.distinct().size)
                assertTrue(ep2.stepTraces.first().cachedPromptTokens > 0, "The App prefix must be cached for room voice")
                assertTrue(ep3.stepTraces.first().cachedPromptTokens > 0, "The room voice prefix must be cached for the next App turn")
                assertTrue("小明" in ep2.auditSummary && "跑" in ep2.auditSummary, "T2 must recall T1 context: ${ep2.auditSummary}")
                val t3Tools = ep3.stepTraces.flatMap { it.toolCalls }.map { it.toolName }
                assertTrue("inspect_camera" in t3Tools, "T3 must actually call inspect_camera, got tools=$t3Tools reply=${ep3.auditSummary}")
                assertFalse("请稍等" in ep3.auditSummary || "正在尝试查看" in ep3.auditSummary, "T3 must not leave dangling '请稍等': ${ep3.auditSummary}")
                assertFalse("没有提出具体问题" in ep4.auditSummary, "T4 '？' must not lose Turn 3 context: ${ep4.auditSummary}")
                val t5Results = ep5.stepTraces.flatMap { it.toolCalls }.map { it.resultText }
                assertTrue(t5Results.any { it.startsWith("CAMERA_SNAPSHOT_LOCAL") }, "T5 must use local mmproj vision under zeroEgress=true, got=$t5Results reply=${ep5.auditSummary}")
                val t6Tools = ep6.stepTraces.flatMap { it.toolCalls }.map { it.toolName }
                assertTrue("control_device" in t6Tools, "T6 must actually call control_device, got tools=$t6Tools reply=${ep6.auditSummary}")
                val lightAfter = engine.worldSummary().rooms.flatMap { it.devices }.first { it.id == "light_living" }.properties["on"]
                assertTrue(lightAfter == JsonPrimitive(true), "T6 must physically turn light_living on, got=$lightAfter")
                assertTrue("客厅" in ep7.auditSummary && "灯" in ep7.auditSummary, "T7 must recall T6 action: ${ep7.auditSummary}")
            } finally {
                store.close()
            }
        } finally {
            engineNative.close()
        }
    }
}
