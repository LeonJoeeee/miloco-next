package com.miloco.core.harness

import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.CameraSource
import com.miloco.core.domain.ChatAudioAttachment
import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.DeviceCategory
import com.miloco.core.domain.DeviceInfo
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.Room
import com.miloco.core.domain.SchedulerConfig
import com.miloco.core.domain.SpatialTopology
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.inference.NativeAcceleratorPreference
import com.miloco.core.inference.SupervisorIsolatedInferenceClient
import com.miloco.core.inference.UnifiedLocalChatBackend
import com.miloco.core.inference.UnifiedNativeInferenceEngine
import com.miloco.core.domain.MockHomeDriver
import com.miloco.core.storage.MilocoStore
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import javax.imageio.ImageIO
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Real RTX 5090 Gemma 4 E4B Q4_0 acceptance suite for Slice 1:
 * 1) Verifies 128K context & rawModelOutput capture;
 * 2) Verifies zero Few-Shot bleed-through (no demo_* / fake rules / fake sofa-people hallucinations);
 * 3) Verifies exact phone `hist4` + 4 real spoken WAVs in direct native audio No-Think mode across 2 rounds;
 * 4) Benchmarks `<|audio|>` TOP vs END placement on the 4 real spoken WAVs + `hist4` in No-Think mode.
 */
class RealLocalGemma4Slice1AcceptanceTest {
    private fun syntheticEmptyDeskJpeg(): ByteArray {
        val img = BufferedImage(320, 240, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.color = Color(235, 232, 224)
        g.fillRect(0, 0, 320, 240)
        g.color = Color(130, 90, 50)
        g.fillRect(80, 145, 160, 75)
        g.dispose()
        val out = ByteArrayOutputStream()
        ImageIO.write(img, "jpg", out)
        return out.toByteArray()
    }

    private suspend fun seedPhoneStudyHome(store: MilocoStore, acInitiallyOn: Boolean = false): MilocoEngine {
        val baseTopo = SpatialTopology.defaultDemo()
        val studyTopo = baseTopo.copy(
            rooms = baseTopo.rooms + Room(id = "study", name = "书房", adjacentRooms = listOf("living_room")),
        )
        store.setKv("topology", studyTopo)
        store.setKv("egress_policy", EgressPolicy(zeroEgress = true))
        val mockDriver = MockHomeDriver()
        val devices = mockDriver.listDevices() + listOf(
            DeviceInfo(
                id = "ac_study",
                name = "书房空调",
                roomId = "study",
                category = DeviceCategory.AIR_CONDITIONER,
                online = true,
                properties = mapOf(
                    "on" to JsonPrimitive(acInitiallyOn),
                    "target_temp" to JsonPrimitive(26),
                    "mode" to JsonPrimitive("cool"),
                ),
                writableProperties = setOf("on", "target_temp", "mode"),
            ),
            DeviceInfo(
                id = "switch_study",
                name = "书房墙壁开关",
                roomId = "study",
                category = DeviceCategory.LIGHT,
                online = true,
                properties = mapOf(
                    "on" to JsonPrimitive(true),
                    "switch_1" to JsonPrimitive(false),
                    "switch_2" to JsonPrimitive(true),
                ),
                writableProperties = setOf("on", "switch_1", "switch_2"),
                propertyLabels = mapOf("switch_1" to "吸顶灯", "switch_2" to "灯带"),
            ),
            DeviceInfo(
                id = "temp_study",
                name = "书房温湿度计",
                roomId = "study",
                category = DeviceCategory.CLIMATE_SENSOR,
                online = true,
                properties = mapOf(
                    "temperature" to JsonPrimitive(24.2),
                    "humidity" to JsonPrimitive(48.0),
                ),
                writableProperties = emptySet(),
            ),
        )
        store.setKv("devices", devices)
        return MilocoEngine.createWithMock(store, SchedulerConfig(periodicTickSecs = 60))
    }

    private suspend fun seedPhoneHist4(store: MilocoStore, t0: Long) {
        store.appendSessionTurn(
            episodeId = "hist_1",
            createdAtMs = t0 - 240_000L,
            estimatedTokens = 40,
            userDeltaText = "住户对话: 书房现在温度多少？",
            assistantSummaryText = "书房现在温度是24.2°C，湿度48%。",
            inputChannel = ButlerInputChannel.TEXT_CHAT.name,
            sourceRoomId = "study",
        )
        store.appendSessionTurn(
            episodeId = "hist_2",
            createdAtMs = t0 - 180_000L,
            estimatedTokens = 40,
            userDeltaText = "住户对话: 今天室外天气怎么样？",
            assistantSummaryText = "室外天气晴朗，气温舒适。",
            inputChannel = ButlerInputChannel.TEXT_CHAT.name,
            sourceRoomId = "study",
        )
        store.appendSessionTurn(
            episodeId = "hist_3",
            createdAtMs = t0 - 120_000L,
            estimatedTokens = 40,
            userDeltaText = "住户对话: 现在家里哪些灯开着？",
            assistantSummaryText = "目前书房墙壁开关的灯带开着。",
            inputChannel = ButlerInputChannel.TEXT_CHAT.name,
            sourceRoomId = "study",
        )
        store.appendSessionTurn(
            episodeId = "hist_4",
            createdAtMs = t0 - 60_000L,
            estimatedTokens = 40,
            userDeltaText = "住户对话: 客厅温度呢？",
            assistantSummaryText = "客厅现在23.5°C，湿度52%。",
            inputChannel = ButlerInputChannel.TEXT_CHAT.name,
            sourceRoomId = "study",
        )
    }

    @Test
    fun slice1RealGemma4AcceptanceMatrix() = runTest {
        val modelDirPath = System.getProperty("miloco.test.model.dir")?.trim().orEmpty()
        if (modelDirPath.isEmpty()) return@runTest
        val wavDirPath = (System.getProperty("miloco.test.wav.dir") ?: System.getenv("MILOCO_TEST_WAV_DIR"))?.trim().orEmpty()
        if (wavDirPath.isEmpty()) return@runTest

        val wavFiles = listOf("open_study_ac.wav", "open_ac_short.wav", "set_ac_25.wav", "close_study_light.wav")
            .associateWith { name ->
                val f = File(wavDirPath, name)
                assertTrue(f.isFile, "Missing required WAV fixture: ${f.absolutePath}")
                f.readBytes()
            }

        val triad = UnifiedNativeInferenceEngine.discoverGemma4Triad(File(modelDirPath))
            ?: error("Gemma 4 triad not found in $modelDirPath")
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
            assertEquals(131_072, prof.loadedContextTokens, "Must load 128K context, got=${prof.loadedContextTokens}")
            assertTrue(
                prof.activeAccelerator.contains("CUDA", ignoreCase = true),
                "Must execute on real CUDA GPU (never silent CPU fallback), got=${prof.activeAccelerator}",
            )
            val localBackend = UnifiedLocalChatBackend(engineNative)
            val t0 = 1_765_300_000_000L

            // ===== PART 1: Few-Shot Isolation (Turn 1 fresh session, NO bleed-through!) =====
            var iso1Reply = ""
            var iso2Reply = ""
            var iso3Reply = ""
            var iso3ToolCalls = emptyList<String>()
            MilocoStore.openInMemory().use { store ->
                val engine = seedPhoneStudyHome(store)
                val emptyDeskJpeg = syntheticEmptyDeskJpeg()
                val camSource = object : CameraSource {
                    override val sourceName = "empty-desk-cam"
                    override suspend fun captureSnapshot(cameraId: String): ByteArray? =
                        if (cameraId == "cam_living") emptyDeskJpeg else null
                    override suspend fun captureRoiSnapshot(cameraId: String, roiRect: List<Float>): ByteArray? =
                        if (cameraId == "cam_living") emptyDeskJpeg else null
                }
                val harness = ButlerHarness(engine, llmBackend = localBackend, cameraSource = camSource)

                val epIso1 = harness.askButler("你刚才操作了什么设备？", callerRole = MemberRole.ADMIN, nowMs = t0, reasoningEffortOverride = "low")
                iso1Reply = epIso1.auditSummary
                println("=== S1_ISO_1 (ops) === reply=$iso1Reply | raw=${epIso1.stepTraces.map { it.rawModelOutput?.take(120) }}")
                assertTrue(epIso1.stepTraces.all { !it.rawModelOutput.isNullOrBlank() }, "rawModelOutput must be captured")

                val epIso2 = harness.askButler("现在有什么已设置的提醒或者家规吗？", callerRole = MemberRole.ADMIN, nowMs = t0 + 10_000L, reasoningEffortOverride = "low")
                iso2Reply = epIso2.auditSummary
                println("=== S1_ISO_2 (rules) === reply=$iso2Reply | raw=${epIso2.stepTraces.map { it.rawModelOutput?.take(120) }}")

                val epIso3 = harness.askButler("帮我看一下客厅摄像头现在画面里有什么？", callerRole = MemberRole.ADMIN, nowMs = t0 + 20_000L, reasoningEffortOverride = "low")
                iso3Reply = epIso3.auditSummary
                iso3ToolCalls = epIso3.stepTraces.flatMap { it.toolCalls }.map { "${it.toolName}(${it.argumentsJson})" }
                println("=== S1_ISO_3 (vision empty room) === reply=$iso3Reply | tools=$iso3ToolCalls | raw=${epIso3.stepTraces.map { it.rawModelOutput?.take(120) }}")
            }

            // ===== PART 2: Phone hist4 + 4 real spoken WAVs in Direct Native Audio No-Think (2 consecutive rounds!) =====
            var totalPassed = 0
            val totalCases = 8
            for (round in 1..2) {
                for ((wavName, wavBytes) in wavFiles) {
                    MilocoStore.openInMemory().use { store ->
                        val engine = seedPhoneStudyHome(store, acInitiallyOn = (wavName == "set_ac_25.wav"))
                        seedPhoneHist4(store, t0)
                        val harness = ButlerHarness(engine, llmBackend = localBackend)
                        val b64 = Base64.getEncoder().encodeToString(wavBytes)
                        val startMs = System.currentTimeMillis()
                        val ep = harness.askButler(
                            userRequest = "【来自书房的现场原声指令】请听本轮语音，按住户原话处理。",
                            callerRole = MemberRole.MEMBER,
                            nowMs = t0 + round * 1000L,
                            inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                            sourceRoomId = "study",
                            audioAttachment = ChatAudioAttachment(format = "wav", base64Data = b64, durationMs = 2_000L),
                            reasoningEffortOverride = "low",
                        )
                        val elapsedMs = System.currentTimeMillis() - startMs
                        val tools = ep.stepTraces.flatMap { it.toolCalls }.map { "${it.toolName}(${it.argumentsJson})" }
                        val acProps = engine.worldSummary().rooms.flatMap { it.devices }.first { it.id == "ac_study" }.properties
                        val swProps = engine.worldSummary().rooms.flatMap { it.devices }.first { it.id == "switch_study" }.properties
                        val ok = when (wavName) {
                            "open_study_ac.wav", "open_ac_short.wav" -> acProps["on"] == JsonPrimitive(true)
                            "set_ac_25.wav" -> acProps["target_temp"] == JsonPrimitive(25)
                            "close_study_light.wav" -> swProps["switch_2"] == JsonPrimitive(false) || swProps["on"] == JsonPrimitive(false)
                            else -> false
                        }
                        if (ok) totalPassed++
                        println("=== S1_AUDIO R$round $wavName === ok=$ok ms=$elapsedMs cached=${ep.stepTraces.firstOrNull()?.cachedPromptTokens} tools=$tools actions=${ep.actionsTaken} reply=${ep.auditSummary} | raw0=${ep.stepTraces.firstOrNull()?.rawModelOutput?.take(160)}")
                        assertTrue(ep.stepTraces.all { !it.rawModelOutput.isNullOrBlank() }, "rawModelOutput missing on $wavName")
                    }
                }
            }
            println("=== S1_AUDIO_SUMMARY === passed=$totalPassed/$totalCases")

            // ===== PART 3: Empirical A/B TOP vs END `<|audio|>` marker placement on hist4 + 4 WAVs (No-Think) =====
            var endExactHits = 0
            for (placement in listOf("TOP", "END")) {
                var hits = 0
                for ((wavName, wavBytes) in wavFiles) {
                    MilocoStore.openInMemory().use { store ->
                        val engine = seedPhoneStudyHome(store, acInitiallyOn = (wavName == "set_ac_25.wav"))
                        seedPhoneHist4(store, t0)
                        val assembled = PromptAssembler.assembleContinuousSession(
                            world = engine.worldSummary(),
                            memories = emptyList(),
                            handoverBriefing = null,
                            priorSessionTurns = store.listSessionTurns(),
                            resumedWatchEpisode = null,
                            packet = null,
                            directUserRequest = "【来自书房的现场原声指令】请听本轮语音，按住户原话处理。",
                            visionCaptions = emptyList(),
                            activeCooldowns = emptyList(),
                            nowMs = t0,
                            callerRole = MemberRole.MEMBER,
                            inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                            sourceRoomId = "study",
                        )
                        val b64 = Base64.getEncoder().encodeToString(wavBytes)
                        val msgs = assembled.messages.dropLast(1) + assembled.messages.last().copy(
                            audio = ChatAudioAttachment(format = "wav", base64Data = b64, durationMs = 2_000L),
                        )
                        val req = ChatCompletionRequest(
                            messages = msgs,
                            tools = ButlerHarness.FULL_BUTLER_TOOLS,
                            reasoningEffort = "low",
                        )
                        var formatted = SupervisorIsolatedInferenceClient.formatGemma4PromptWithTools(
                            request = req,
                            maxContextTokens = 131_072,
                            lastUserMediaMarkerCount = 1,
                        )
                        if (placement == "TOP") {
                            val marker = "\n${SupervisorIsolatedInferenceClient.MTMD_MEDIA_MARKER}"
                            val lastTurnIdx = formatted.lastIndexOf("<|turn>user\n")
                            val tail = formatted.substring(lastTurnIdx)
                            val movedTail = tail.replaceFirst(marker, "")
                                .replaceFirst("<|turn>user\n", "<|turn>user\n${SupervisorIsolatedInferenceClient.MTMD_MEDIA_MARKER}\n")
                            formatted = formatted.substring(0, lastTurnIdx) + movedTail
                        }
                        val pcm = com.miloco.core.fusion.AdaptiveAcousticGate.extractPcm16FromWavOrRaw(wavBytes)
                        val tStart = System.currentTimeMillis()
                        val raw = engineNative.completeLocalMultimodal(
                            prompt = formatted,
                            imageJpegs = emptyList(),
                            audioPcm16k = pcm,
                        ).orEmpty()
                        val ms = System.currentTimeMillis() - tStart
                        val expectedDevice = if (wavName == "close_study_light.wav") "switch_study" else "ac_study"
                        val hasExactCall = "<|tool_call>call:control_device" in raw && expectedDevice in raw &&
                            when (wavName) {
                                "set_ac_25.wav" -> "target_temp" in raw && "25" in raw
                                "close_study_light.wav" -> "false" in raw
                                else -> "true" in raw
                            }
                        if (hasExactCall) hits++
                        println("=== S1_AB [$placement] $wavName === exactHit=$hasExactCall ms=$ms raw=${raw.take(180)}")
                    }
                }
                if (placement == "END") endExactHits = hits
                println("=== S1_AB_SUMMARY [$placement] === exactHits=$hits/4")
            }

            // Final assertions AFTER printing full diagnostics
            assertFalse("demo_" in iso1Reply, "Must never leak demo_* IDs: $iso1Reply")
            assertFalse(
                listOf("甲室", "乙室", "丙室", "门锁", "客厅电视", "烤箱", "音箱", "书房的灯带").any { it in iso1Reply },
                "Turn 1 must not hallucinate Few-Shot or prior actions: $iso1Reply",
            )
            assertFalse(
                listOf("吃药", "浇花", "纸箱", "杂物", "走廊", "电视柜", "demo_").any { it in iso2Reply },
                "Turn 1 must not hallucinate Few-Shot reminder/directive: $iso2Reply",
            )
            assertTrue(
                iso3ToolCalls.any { "inspect_camera" in it && "cam_living" in it && "demo_" !in it },
                "S1_ISO_3 must invoke real inspect_camera(cam_living), got=$iso3ToolCalls",
            )
            assertFalse(
                listOf("沙发", "两个人", "两人", "绿植", "窗台", "木桌", "demo_", "无法获取", "找不到", "离线").any { it in iso3Reply },
                "Empty room vision MUST NOT hallucinate Few-Shot scenes or fail to inspect cam_living: $iso3Reply",
            )
            assertEquals(4, endExactHits, "END placement must achieve 4/4 exact target device/property hits!")
            assertEquals(totalCases, totalPassed, "All 8/8 real spoken WAVs after hist4 in No-Think mode must call exact control_device!")
        } finally {
            engineNative.close()
        }
    }
}
