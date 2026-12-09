package com.miloco.core.inference

import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.ChatMessage
import com.miloco.core.domain.ChatRole
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.InferenceCallProfile
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

class IsolatedInferenceRuntimeTest {
    @Test
    fun modelPackVerifierEnforcesSha256PreservesWorkingPackOnBadUpdateAndIsolatedIpcAutoHealsWith90PctWakeReduction() = runTest {
        val tempDir = Files.createTempDirectory("miloco_models_test").toFile()
        try {
            val packMgr = OnDemandModelPackManager(tempDir)
            val validFile = tempDir.resolve("jev_gate_0.8b.gguf")
            val originalBytes = "GGUF_FAKE_WEIGHTS_V3".encodeToByteArray()
            validFile.writeBytes(originalBytes)
            val realSha = OnDemandModelPackManager.computeFileSha256Hex(validFile)

            val verified = packMgr.verifyExistingFile(
                LocalModelPackSpec(
                    packId = "jev_0.8b",
                    kind = LocalModelPackKind.JEV_GATE_GGUF,
                    fileName = "jev_gate_0.8b.gguf",
                    expectedSha256Hex = realSha,
                ),
            )
            assertEquals("jev_0.8b", verified.packId)

            // Failed OTA update with wrong SHA-256 MUST discard `.part` BEFORE touching the existing working `jev_gate_0.8b.gguf`!
            val corruptDownloadHttp = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("TRUNCATED_CORRUPT_UPDATE".toResponseBody("application/octet-stream".toMediaType()))
                        .build()
                }
                .build()
            val updateMgr = OnDemandModelPackManager(tempDir, corruptDownloadHttp)
            assertFailsWith<SecurityException> {
                updateMgr.downloadAndVerifyPack(
                    LocalModelPackSpec(
                        packId = "jev_0.8b",
                        kind = LocalModelPackKind.JEV_GATE_GGUF,
                        fileName = "jev_gate_0.8b.gguf",
                        expectedSha256Hex = "a".repeat(64),
                        downloadHttpsUrl = "https://models.example.invalid/jev_gate_0.8b.gguf",
                    ),
                )
            }
            assertTrue(validFile.isFile, "Existing verified model file MUST survive a failed replacement download!")
            assertEquals(originalBytes.decodeToString(), validFile.readText())
            assertEquals(1, updateMgr.listVerifiedPacks().size)

            // Corrupted / tampered standalone file MUST be deleted and throw SecurityException!
            val badFile = tempDir.resolve("tampered.gguf")
            badFile.writeBytes("CORRUPTED".encodeToByteArray())
            assertFailsWith<SecurityException> {
                packMgr.verifyExistingFile(
                    LocalModelPackSpec(
                        packId = "bad_pack",
                        kind = LocalModelPackKind.LOCAL_BUTLER_GGUF,
                        fileName = "tampered.gguf",
                        expectedSha256Hex = "f".repeat(64),
                    ),
                )
            }
            assertFalse(badFile.exists(), "Tampered model artifact MUST be quarantined/deleted immediately")

            // Spin up an isolated worker socket server, simulate an abrupt worker crash, and verify auto-heal respawn!
            val secretToken = "ipc_secret_boot_token_998877"
            val dispatcher = InferenceWorkerDispatcher(
                expectedAuthToken = secretToken,
                modelPackManager = packMgr,
            )

            // Unauthorized IPC token MUST be rejected
            val unauthBytes = IsolatedInferenceProtocol.json.encodeToString(
                IsolatedInferenceRequest.serializer(),
                IsolatedInferenceRequest(authToken = "wrong_token", op = IsolatedOpKind.PING),
            ).encodeToByteArray()
            val unauthResp = IsolatedInferenceProtocol.json.decodeFromString(
                IsolatedInferenceResponse.serializer(),
                dispatcher.handleFrameBytes(unauthBytes).decodeToString(),
            )
            assertFalse(unauthResp.ok)
            assertEquals("UNAUTHORIZED_IPC", unauthResp.errorCode)

            var activeServer: ServerSocket? = null
            val simulateCrashOnNextCall = AtomicBoolean(false)

            fun startFakeWorkerProcess(): Int {
                activeServer?.close()
                val srv = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
                activeServer = srv
                thread(isDaemon = true) {
                    while (!srv.isClosed) {
                        val sock = runCatching { srv.accept() }.getOrNull() ?: break
                        sock.use { s ->
                            if (simulateCrashOnNextCall.compareAndSet(true, false)) {
                                // Simulate sudden native NDK SIGSEGV / LMKD kill mid-IPC!
                                runCatching { srv.close() }
                                return@use
                            }
                            val reqFrame = runCatching { IsolatedInferenceProtocol.readFrame(s.getInputStream()) }.getOrNull()
                                ?: return@use
                            val respFrame = dispatcher.handleFrameBytes(reqFrame)
                            IsolatedInferenceProtocol.writeFrame(s.getOutputStream(), respFrame)
                        }
                    }
                }
                return srv.localPort
            }

            var currentPort = startFakeWorkerProcess()
            val emergencyFallback = object : InferenceBackend {
                override val backendName: String = "test-safety-heuristic"
                override val supportsVision: Boolean = false
                override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse =
                    ChatCompletionResponse(modelUsed = backendName, content = "ESCALATED_SAFETY_FALLBACK")
            }
            val client = SupervisorIsolatedInferenceClient(
                ipcAuthToken = secretToken,
                connectEndpoint = {
                    val s = Socket("127.0.0.1", currentPort).apply { soTimeout = 2_000 }
                    object : IpcStreamEndpoint {
                        override val input: InputStream get() = s.getInputStream()
                        override val output: OutputStream get() = s.getOutputStream()
                        override fun close() = s.close()
                    }
                },
                onRespawnWorker = {
                    currentPort = startFakeWorkerProcess()
                },
                unconfiguredChatFallback = emergencyFallback,
            )

            val ping = client.pingWorker()
            assertNotNull(ping)
            assertTrue(ping.ok)
            assertTrue("jev_0.8b" in ping.verifiedPackIds)

            // When local GGUF Butler weights are not installed, complete() delegates to unconfiguredChatFallback!
            val chatResp = client.complete(
                ChatCompletionRequest(
                    messages = listOf(ChatMessage(role = ChatRole.USER, content = "视觉疑似烟雾")),
                ),
            )
            assertEquals("ESCALATED_SAFETY_FALLBACK", chatResp.content)

            // Trigger simulated `:inference` process crash -> Supervisor auto-respawns worker and completes the gate check!
            simulateCrashOnNextCall.set(true)
            val postCrashWake = client.evaluateWake("厨房烟感告警 alarm=true", hasVisualDiff = false)
            assertTrue(postCrashWake.shouldWakeButler)
            assertEquals(1, client.shadowStats().workerCrashRecoveries)

            // Run 18 calm passive ticks (including closed door-contact heartbeat!) -> verify >= 90% Tier-2 call reduction!
            repeat(17) {
                val calm = client.evaluateWake("mode=HOME, events=0: 全屋温湿度平稳被动心跳", hasVisualDiff = false)
                assertFalse(calm.shouldWakeButler)
            }
            val closedDoorHeartbeat = client.evaluateWake("玄关门磁闭合常规心跳", hasVisualDiff = false)
            assertFalse(closedDoorHeartbeat.shouldWakeButler, "Closed door-contact heartbeat MUST remain calm!")

            val stats = client.shadowStats()
            assertEquals(0, stats.ipcFailureCount)
            assertTrue(stats.tier2ReductionRatio >= 0.90, "Expected >=90% wake reduction, got ${stats.tier2ReductionRatio}")

            // Verify permanently dead IPC increments `ipcFailureCount` instead of counting as healthy agreement
            activeServer?.close()
            val deadClient = SupervisorIsolatedInferenceClient(
                ipcAuthToken = secretToken,
                connectEndpoint = { throw IOException("dead socket") },
            )
            deadClient.evaluateWake("全屋平稳常规心跳", hasVisualDiff = false)
            assertEquals(1, deadClient.shadowStats().ipcFailureCount)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun curatedCatalogHasValidSha256MirrorFallbackCompanionTokensAndToolCallParsing() = runTest {
        assertEquals(6, BuiltInModelCatalog.ALL_CURATED_PACKS.size)
        for (spec in BuiltInModelCatalog.ALL_CURATED_PACKS) {
            assertEquals(64, spec.expectedSha256Hex.length, "Expected 64-hex SHA-256 for ${spec.packId}")
            assertTrue(spec.downloadHttpsUrl!!.startsWith("https://hf-mirror.com/"))
            assertTrue(spec.fallbackHttpsUrls.any { it.startsWith("https://huggingface.co/") })
            for (comp in spec.companionFiles) {
                assertEquals(64, comp.expectedSha256Hex.length)
                assertTrue(comp.downloadHttpsUrl.startsWith("https://"))
            }
        }

        // Verify mirror fallback + companion file download + deletePack
        val tempDir = Files.createTempDirectory("miloco_mirror_test").toFile()
        try {
            val mainBody = "GGUF_VALID_PAYLOAD".encodeToByteArray()
            val compBody = "0 <blk>\n1 你好\n".encodeToByteArray()
            val mainSha = OnDemandModelPackManager.computeFileSha256Hex(tempDir.resolve("_m").apply { writeBytes(mainBody) })
            val compSha = OnDemandModelPackManager.computeFileSha256Hex(tempDir.resolve("_c").apply { writeBytes(compBody) })
            tempDir.resolve("_m").delete()
            tempDir.resolve("_c").delete()

            val mirrorClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val url = chain.request().url.toString()
                    when {
                        // Mirror 1 returns HTTP 200 with HTML error page (bad SHA-256!) -> MUST fall back to Mirror 2!
                        url.startsWith("https://mirror1.invalid/") -> Response.Builder()
                            .request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body("<html>502 mirror stale page</html>".toResponseBody("text/html".toMediaType())).build()
                        url.endsWith("tokens.txt") -> Response.Builder()
                            .request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body(compBody.toResponseBody("text/plain".toMediaType())).build()
                        else -> Response.Builder()
                            .request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                            .body(mainBody.toResponseBody("application/octet-stream".toMediaType())).build()
                    }
                }
                .build()

            val mgr = OnDemandModelPackManager(tempDir, mirrorClient)
            val progressStages = mutableListOf<String>()
            val verified = mgr.downloadAndVerifyPack(
                LocalModelPackSpec(
                    packId = "asr_mirror_test",
                    kind = LocalModelPackKind.SHERPA_OFFLINE_ASR_ONNX,
                    fileName = "asr.onnx",
                    expectedSha256Hex = mainSha,
                    downloadHttpsUrl = "https://mirror1.invalid/asr.onnx",
                    fallbackHttpsUrls = listOf("https://mirror2.invalid/asr.onnx"),
                    companionFiles = listOf(
                        CompanionModelFileSpec(
                            fileName = "asr.tokens.txt",
                            expectedSha256Hex = compSha,
                            downloadHttpsUrl = "https://mirror2.invalid/tokens.txt",
                        ),
                    ),
                ),
            ) { p -> progressStages += p.stageLabel }

            assertEquals(1, verified.companionFilePaths.size)
            assertTrue(progressStages.any { "校验" in it })
            assertEquals(1, mgr.listVerifiedPacks().size)

            // Verify ChatML tool-call formatting & parsing strips <think> blocks and extracts BOTH JSON and XML tool formats
            val rawOut = """
                <think>用户让我关掉客厅灯</think>
                好的，这就为您关闭客厅主灯。
                <tool_call>
                {"name": "control_device", "arguments": {"device_id": "living_light", "command": "power", "value": false}}
                </tool_call>
            """.trimIndent()
            val (cleanText, calls) = SupervisorIsolatedInferenceClient.parseChatMlToolOutput(rawOut)
            assertEquals("好的，这就为您关闭客厅主灯。", cleanText)
            assertEquals(1, calls.size)
            assertEquals("control_device", calls[0].name)
            assertTrue("living_light" in calls[0].argumentsJson)

            val xmlOut = """
                <think>准备调用控制工具</think>
                <tool_call>
                <function=control_device>
                <parameter=device_id>ac_living</parameter>
                <parameter=target_temp>25</parameter>
                <parameter=power>true</parameter>
                </function>
                </tool_call>
            """.trimIndent()
            val (xmlClean, xmlCalls) = SupervisorIsolatedInferenceClient.parseChatMlToolOutput(xmlOut)
            assertEquals("", xmlClean)
            assertEquals(1, xmlCalls.size)
            assertEquals("control_device", xmlCalls[0].name)
            assertTrue("\"ac_living\"" in xmlCalls[0].argumentsJson)
            assertTrue("25" in xmlCalls[0].argumentsJson)
            assertTrue("true" in xmlCalls[0].argumentsJson)

            // Verify long user prompt preserves full 4800-char multi-room snapshot, folds gracefully if >4800,
            // AND honors reasoningEffort="low" by pre-closing empty <think>\n</think>\n!
            val mediumSnapshot = "ROOM_LIVING " + "x".repeat(3_500) + " ROOM_STUDY 请帮我关闭主卧空调"
            val formattedLow = SupervisorIsolatedInferenceClient.formatChatMlPromptWithTools(
                ChatCompletionRequest(
                    messages = listOf(ChatMessage(role = ChatRole.USER, content = mediumSnapshot)),
                    reasoningEffort = "low",
                ),
            )
            assertTrue("ROOM_LIVING" in formattedLow && "ROOM_STUDY" in formattedLow, "Latest 3.6k snapshot must NOT be truncated")
            assertTrue(formattedLow.endsWith("<think>\n</think>\n"), "Low reasoning effort must pre-close empty think block for local Qwen3/MiMo")

            val hugePrompt = "SNAPSHOT_HEAD " + "x".repeat(5_500) + " 请帮我关闭主卧空调"
            val formattedHigh = SupervisorIsolatedInferenceClient.formatChatMlPromptWithTools(
                ChatCompletionRequest(
                    messages = listOf(ChatMessage(role = ChatRole.USER, content = hugePrompt)),
                    reasoningEffort = "high",
                ),
            )
            assertTrue("SNAPSHOT_HEAD" in formattedHigh)
            assertTrue("请帮我关闭主卧空调" in formattedHigh)
            assertTrue("折叠" in formattedHigh)
            assertFalse(formattedHigh.endsWith("<think>\n</think>\n"), "High reasoning effort must allow full local thinking")

            val extractedThink = SupervisorIsolatedInferenceClient.extractThinkBlock("<think>逐步检查全屋温湿度</think>\n客厅 24°C")
            assertEquals("逐步检查全屋温湿度", extractedThink)

            // Verify local text-only client NEVER silently dismisses EMERGENCY_VERIFIER!
            val guardClient = SupervisorIsolatedInferenceClient(
                ipcAuthToken = "tok",
                connectEndpoint = { throw IOException("unused") },
            )
            assertFailsWith<IllegalStateException> {
                guardClient.complete(
                    ChatCompletionRequest(
                        messages = listOf(ChatMessage(role = ChatRole.USER, content = "核实烟感告警")),
                        profile = InferenceCallProfile.EMERGENCY_VERIFIER,
                    ),
                )
            }

            // Verify deletePack removes both main and companion files
            assertTrue(mgr.deletePack("asr_mirror_test"))
            assertTrue(mgr.listVerifiedPacks().isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun reloadModelsPropagatesSnapdragonAcceleratorPreferenceAndHardwareProfile() = runTest {
        val tempDir = Files.createTempDirectory("miloco_hw_test").toFile()
        try {
            val mgr = OnDemandModelPackManager(tempDir)
            var capturedPref: NativeAcceleratorPreference? = null
            val fakeHook = object : NativeInferenceEngineHook {
                override val engineLabel: String = "snapdragon-test-hook"
                private var profile = NativeHardwareProfile(
                    nativeLibraryLoaded = true,
                    engineLabel = engineLabel,
                    socVendor = "QTI",
                    socModel = "SM8850",
                    activeAccelerator = "Hexagon NPU (HTP0)",
                    hexagonNpuAvailable = true,
                    hexagonNpuName = "HTP0 (Hexagon v85)",
                    hexagonNpuStatus = "active",
                    openclGpuAvailable = true,
                    openclGpuName = "QUALCOMM Adreno(TM) 840",
                    gatePinnedCores = listOf(0, 1, 2, 3),
                    computePinnedCores = listOf(2, 3, 4, 5, 6, 7),
                )

                override fun hardwareProfile(): NativeHardwareProfile = profile
                override fun reloadVerifiedModels(
                    packs: List<VerifiedModelPackStatus>,
                    thermalStage: com.miloco.core.domain.ThermalStage,
                    acceleratorPreference: NativeAcceleratorPreference,
                    preferredLocalPackId: String?,
                ): NativeHardwareProfile {
                    capturedPref = acceleratorPreference
                    profile = profile.copy(
                        activeAccelerator = when (acceleratorPreference) {
                            NativeAcceleratorPreference.ADRENO_GPU -> "Adreno OpenCL (QUALCOMM Adreno(TM) 840)"
                            NativeAcceleratorPreference.CPU_ONLY -> "CPU (Oryon)"
                            else -> "Hexagon NPU (HTP0)"
                        },
                    )
                    return profile
                }

                override fun evaluateJevLogit(summaryText: String, hasVisualDiff: Boolean, thermalStage: com.miloco.core.domain.ThermalStage): Float = 0.92f
                override fun transcribePcm16k(pcm16LeBytes: ByteArray, thermalStage: com.miloco.core.domain.ThermalStage): String = "关一下客厅灯"
                override fun completeLocal(prompt: String, thermalStage: com.miloco.core.domain.ThermalStage): String = "已关闭客厅灯"
            }

            val dispatcher = InferenceWorkerDispatcher("tok_snap", mgr, nativeHook = fakeHook)
            val reqBytes = IsolatedInferenceProtocol.json.encodeToString(
                IsolatedInferenceRequest.serializer(),
                IsolatedInferenceRequest(
                    authToken = "tok_snap",
                    op = IsolatedOpKind.RELOAD_MODELS,
                    acceleratorPreference = NativeAcceleratorPreference.HEXAGON_NPU,
                ),
            ).encodeToByteArray()
            val resp = IsolatedInferenceProtocol.json.decodeFromString(
                IsolatedInferenceResponse.serializer(),
                dispatcher.handleFrameBytes(reqBytes).decodeToString(),
            )
            assertTrue(resp.ok)
            assertEquals(NativeAcceleratorPreference.HEXAGON_NPU, capturedPref)
            assertEquals("SM8850", resp.hardwareProfile?.socModel)
            assertTrue(resp.hardwareProfile?.hexagonNpuAvailable == true)
            assertEquals("Hexagon NPU (HTP0)", resp.hardwareProfile?.activeAccelerator)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
