package com.miloco.core.harness

import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.ChatToolCall
import com.miloco.core.domain.DeviceCategory
import com.miloco.core.domain.DeviceInfo
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.EpisodeState
import com.miloco.core.domain.HouseholdMemberProfile
import com.miloco.core.domain.HouseholdProfile
import com.miloco.core.domain.HouseholdWeatherSnapshot
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.MediaRef
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.Modality
import com.miloco.core.domain.PerceptEventInput
import com.miloco.core.domain.Salience
import com.miloco.core.domain.ScheduledReminder
import com.miloco.core.domain.SemanticWatchRule
import com.miloco.core.domain.TurnDecision
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.storage.MilocoStore
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class Slice4PublicToolsAndAuditTest {

    @Test
    fun `ChineseCalendarHelper accurately computes lunar dates, weekdays, and holidays offline`() {
        // 2026-02-17 is Chinese New Year (丙午马年 正月初一)
        val cny2026 = ChineseCalendarHelper.solarToLunar(LocalDate.of(2026, 2, 17))
        assertNotNull(cny2026)
        assertEquals(2026, cny2026.lunarYear)
        assertEquals(1, cny2026.lunarMonth)
        assertEquals(1, cny2026.lunarDay)
        assertEquals("丙午", cny2026.ganzhiYear)
        assertEquals("马", cny2026.zodiac)
        assertTrue(cny2026.festival?.contains("春节") == true)

        // 2026-10-01 is National Day (国庆节)
        val nat2026 = ChineseCalendarHelper.solarToLunar(LocalDate.of(2026, 10, 1))
        assertNotNull(nat2026)
        assertTrue(nat2026.festival?.contains("国庆节") == true)

        // 2026-12-09 is Wednesday (星期三)
        assertEquals("星期三", ChineseCalendarHelper.weekdayZh(LocalDate.of(2026, 12, 9)))
    }

    @Test
    fun `PublicInfoService decouples public read-only tools from private home egress and respects strict zeroEgress`() = runTest {
        val svc = PublicInfoService(
            httpGetOverride = { url ->
                when {
                    "open.er-api.com" in url -> """{"result":"success","rates":{"USD":1.0,"CNY":7.20,"JPY":150.0,"EUR":0.92}}"""
                    "baike.baidu.com" in url -> """{"title":"亚龙湾","desc":"海南三亚著名海湾","abstract":"亚龙湾位于中国海南省三亚市东郊，享有天下第一湾美誉。"}"""
                    else -> "{}"
                }
            },
        )
        // Private-local mode: allowTextStateEgress=false, allowPublicReadOnlyTools=true, zeroEgress=false!
        val privateLocalWithPublicTools = EgressPolicy(
            zeroEgress = false,
            allowTextStateEgress = false,
            allowKeyframeEgress = false,
            allowAudioAsrEgress = false,
            allowPublicReadOnlyTools = true,
        )
        assertFalse(privateLocalWithPublicTools.canSendText)
        assertTrue(privateLocalWithPublicTools.canUsePublicReadOnlyTools)

        val baikeRes = svc.lookup("三亚亚龙湾", category = "wiki", egressPolicy = privateLocalWithPublicTools)
        assertTrue("PUBLIC_INFO_OK(source=baidu_baike)" in baikeRes && "天下第一湾" in baikeRes)

        val fxRes = svc.lookup("美元和日元汇率", category = "fx", egressPolicy = privateLocalWithPublicTools)
        assertTrue("PUBLIC_INFO_OK(source=open.er-api.com)" in fxRes && "7.2000 CNY" in fxRes)

        // Strict air-gapped zeroEgress=true: calendar STILL works offline, internet queries are cleanly blocked!
        val airGapped = EgressPolicy(zeroEgress = true)
        val calRes = svc.lookup("今天农历和下一个法定节假日", egressPolicy = airGapped)
        assertTrue("PUBLIC_INFO_OK(source=offline_chinese_calendar)" in calRes && "农历" in calRes)
        val blockedRes = svc.lookup("三亚亚龙湾", egressPolicy = airGapped)
        assertTrue(blockedRes.startsWith("PUBLIC_INFO_OFFLINE:"))
    }

    @Test
    fun `Codex 3, 19, 28, 30, 34 - RBAC isolation, local mmproj watch fallback, cross-city weather honesty, readOnlyProps, fuzzy device control`() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val nowMs = 1_765_000_000_000L

            // Seed adult household profile with private details + cached Beijing home weather
            store.setKv(
                ButlerHarness.KV_HOUSEHOLD_PROFILE,
                HouseholdProfile(
                    locationCity = "北京",
                    locationDistrict = "海淀区",
                    locationLatitude = 39.9593,
                    locationLongitude = 116.2981,
                    locationTimezone = "Asia/Shanghai",
                    members = listOf(
                        HouseholdMemberProfile(id = "u_adult", name = "陈先生", role = MemberRole.ADMIN, bio = "高血压需每日服药"),
                    ),
                ),
            )
            store.setKv(
                WeatherService.KV_HOUSEHOLD_WEATHER,
                HouseholdWeatherSnapshot(
                    locationLabel = "北京·海淀区",
                    latitude = 39.9593,
                    longitude = 116.2981,
                    fetchedAtMs = nowMs - 600_000L,
                    currentTempC = 3.0,
                    currentConditionLabel = "晴",
                ),
            )

            // Codex #3: PromptAssembler isolates adult bio from CHILD callers & separates readOnlyProps (#30)!
            val world = engine.worldSummary()
            val (childSys, _) = PromptAssembler.buildSystemPrefix(
                world = world,
                memories = emptyList(),
                householdProfile = store.getKv(ButlerHarness.KV_HOUSEHOLD_PROFILE),
                callerRole = MemberRole.CHILD,
            )
            assertFalse("高血压" in childSys, "CHILD prompt MUST NOT leak adult bio!")
            assertTrue("<caller_boundary>" in childSys)

            // Codex #28: Under zeroEgress, requesting Sanya MUST NOT return cached Beijing weather!
            engine.setEgressPolicy(EgressPolicy(zeroEgress = true))
            val harness = ButlerHarness(
                engine = engine,
                llmBackend = HonestUnconfiguredBackend(),
                riskRouter = RiskRouter(store = store, verifierBackend = null),
                frameBytesLookup = { byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()) },
                localVisionDescriber = { _, _, _ -> "门外地面放着一个棕色快递纸箱" },
            )
            val sanyaOffline = harness.queryWeatherPublicReadOnly(city = "三亚", nowMs = nowMs)
            assertTrue(sanyaOffline.startsWith("WEATHER_UNAVAILABLE:"), "Must not leak Beijing cache for Sanya: $sanyaOffline")
            assertFalse("北京" in sanyaOffline)

            val homeOffline = harness.queryWeatherPublicReadOnly(city = null, nowMs = nowMs)
            assertTrue("北京" in homeOffline && "缓存于" in homeOffline)

            // Codex #19: SemanticWatchEvaluator falls back to local mmproj describer even under zeroEgress!
            store.saveSemanticWatch(
                SemanticWatchRule(
                    watchId = "sw_parcel",
                    title = "门口快递看护",
                    conditionText = "快递,纸箱",
                    keywords = listOf("快递", "纸箱"),
                    roomId = "entryway",
                    durationSecs = 0,
                    enabled = true,
                    createdAtMs = nowMs,
                    updatedAtMs = nowMs,
                ),
            )
            val visEv = engine.ingestEvent(
                PerceptEventInput(
                    eventTimeMs = nowMs + 1_000L,
                    roomId = "entryway",
                    modality = Modality.VISION,
                    salience = Salience.URGENT,
                    source = "cam_entryway",
                    summary = "玄关画面变动",
                    mediaRef = MediaRef("cam_entryway", "kf_parcel_1", nowMs + 1_000L, 0.9f, privacyMasked = true),
                ),
            )!!
            val hits = harness.evaluateSemanticWatchesForEvent(visEv, nowMs = nowMs + 1_000L)
            assertEquals(1, hits.size, "Local mmproj fallback must trigger semantic watch under zeroEgress!")

            // Codex #30 & #34: Fuzzy device name control + default watch timings on finish_turn(WATCHING) without set_watch
            var step = 0
            val fuzzyHarness = ButlerHarness(
                engine = engine,
                llmBackend = object : InferenceBackend {
                    override val backendName: String = "test-fuzzy"
                    override val supportsVision: Boolean = false
                    override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                        step += 1
                        return if (step == 1) {
                            ChatCompletionResponse(
                                modelUsed = backendName,
                                content = "",
                                toolCalls = listOf(
                                    // Pass friendly Chinese name "客厅主灯" instead of raw ID "light_living"!
                                    ChatToolCall("c1", "control_device", """{"deviceId":"客厅主灯","property":"on","value":true}"""),
                                    ChatToolCall("f1", "finish_turn", """{"decision":"WATCHING","auditSummary":"已开灯并继续观察"}"""),
                                ),
                            )
                        } else {
                            ChatCompletionResponse(modelUsed = backendName, content = "完成")
                        }
                    }
                },
                riskRouter = RiskRouter(store = store, verifierBackend = null),
            )
            val ep = fuzzyHarness.askButler("帮我把客厅主灯打开", callerRole = MemberRole.ADMIN, nowMs = nowMs + 2_000L)
            assertTrue(ep.actionsTaken.any { it.startsWith("light_living.on=true") }, "Fuzzy device name must resolve to light_living! Got: ${ep.actionsTaken}")
            assertEquals(EpisodeState.WATCHING, ep.state)
            assertNotNull(ep.checkAfterMs, "WATCHING episode without set_watch must get safe default checkAfterMs")
            assertNotNull(ep.expiresAtMs, "WATCHING episode without set_watch must get safe default expiresAtMs")
        }
    }

    @Test
    fun reviewFixesVerifyExactIcuLunarDatesAndAnonymizedExportRedactionAndNoFastQaDeadlock() = runTest {
        // 1. ICU-exact lunar calendar dates across 2025..2027 (Mid-Autumn 2025 = Oct 6, CNY 2026 = Feb 17, CNY 2027 = Feb 7)
        val midAutumn2025 = ChineseCalendarHelper.solarToLunar(LocalDate.of(2025, 10, 6))
        assertNotNull(midAutumn2025)
        assertEquals(8, midAutumn2025.lunarMonth)
        assertEquals(15, midAutumn2025.lunarDay)
        assertFalse(midAutumn2025.isLeapMonth)

        val cny2027 = ChineseCalendarHelper.solarToLunar(LocalDate.of(2027, 2, 7))
        assertNotNull(cny2027)
        assertEquals(2027, cny2027.lunarYear)
        assertEquals(1, cny2027.lunarMonth)
        assertEquals(1, cny2027.lunarDay)

        val dec2026 = ChineseCalendarHelper.solarToLunar(LocalDate.of(2026, 12, 9))
        assertNotNull(dec2026)
        assertEquals(11, dec2026.lunarMonth)
        assertEquals(1, dec2026.lunarDay)

        // 2. AnonymizedEpisodeExporter must redact DecisionTrace.recordedNote and verifierSummary
        val store1 = MilocoStore.openInMemory()
        try {
            val engine = MilocoEngine.createWithMock(store1)
            val traceWithSpeech = com.miloco.core.domain.DecisionTrace(
                traceId = "dec_redact_1",
                timestampMs = 1_796_783_400_000L,
                roomId = "study",
                sourceChannel = "AMBIENT_AUDIO",
                accelerator = "CPU",
                route = com.miloco.core.domain.DecisionRoute.SEMANTIC_DANGER_VERIFY,
                vector = com.miloco.core.domain.DecisionVector(
                    pNeedReact = 0.9f, pDanger = 0.92f, pMemorize = 0.1f, pSensitive = 0.1f, pNeedCloud = 0.1f,
                ),
                note = "语义高危",
                recordedNote = "陈先生明天早上九点飞三亚",
                verifierSummary = "疑似摔倒呼救（原声摘录：救命我摔倒了）",
            )
            store1.saveEpisode(
                com.miloco.core.domain.EpisodeRecord(
                    episodeId = "ep_redact_1",
                    roomId = "study",
                    state = EpisodeState.CLOSED,
                    decision = TurnDecision.ESCALATED,
                    auditSummary = "已触发复核",
                    actionsTaken = emptyList(),
                    modelUsed = "local:gemma4",
                    systemPrefixHash = "abc",
                    createdAtMs = 1_796_783_400_000L,
                    updatedAtMs = 1_796_783_400_000L,
                    decisionTrace = traceWithSpeech,
                ),
            )
            val exported = AnonymizedEpisodeExporter.exportDataset(engine, nowMs = 1_796_783_405_000L)
            val dt = exported.episodes.first().decisionTrace!!
            assertFalse(dt.recordedNote.orEmpty().contains("三亚"), "Exported recordedNote must not leak room speech")
            assertFalse(dt.verifierSummary.orEmpty().contains("救命"), "Exported verifierSummary must not leak room speech")
            assertTrue(dt.verifierSummary.orEmpty().startsWith("<REDACTED_VERIFIER_SUMMARY"))
        } finally {
            store1.close()
        }

        // 3. FastQA -> local System-2 handoff calling inspect_camera (which takes fastQaMutex) MUST NOT deadlock!
        val store2 = MilocoStore.openInMemory()
        try {
            val engine = MilocoEngine.createWithMock(store2)
            val nowMs = 1_796_783_400_000L
            engine.upsertCameraSpec(
                com.miloco.core.domain.CameraSpec(
                    id = "cam_living", name = "客厅全景", primaryRoom = "living_room",
                    visibleRooms = listOf("living_room"), enabled = true, audioMuted = false,
                ),
                nowMs = nowMs,
            )
            val fakeExec = object : FastQaExecutor {
                override fun isAvailable(): Boolean = true
                override fun hardwareProfile() = com.miloco.core.inference.NativeHardwareProfile(
                    nativeLibraryLoaded = true, activeAccelerator = "CPU", mtmdAudioReady = true, mtmdVisionReady = true,
                )
                override suspend fun evaluateFastQa(
                    systemPrompt: String, contextText: String, imageJpegs: List<ByteArray>,
                    audioPcm16k: ByteArray?, questions: List<com.miloco.core.inference.FastQaQuestionSpec>,
                ) = com.miloco.core.inference.FastQaEvaluationResult(
                    ok = true, cacheEpochId = 77L, kvRollbackOk = true,
                    answers = mapOf(
                        "p_need_react" to com.miloco.core.inference.FastQaAnswer("YES", 0.95f, mapOf("YES" to 0.95f, "NO" to 0.05f)),
                        "p_danger" to com.miloco.core.inference.FastQaAnswer("NO", 0.02f, mapOf("YES" to 0.02f, "NO" to 0.98f)),
                        "p_memorize" to com.miloco.core.inference.FastQaAnswer("NO", 0.10f, mapOf("YES" to 0.10f, "NO" to 0.90f)),
                        "p_sensitive" to com.miloco.core.inference.FastQaAnswer("NO", 0.02f, mapOf("YES" to 0.02f, "NO" to 0.98f)),
                        "p_need_cloud" to com.miloco.core.inference.FastQaAnswer("YES", 0.90f, mapOf("YES" to 0.90f, "NO" to 0.10f)),
                    ),
                )
                override suspend fun completeFromCached(
                    expectedCacheEpochId: Long, continuationPrompt: String, maxTokens: Int, useMtp: Boolean,
                ) = com.miloco.core.inference.CachedCompletionResult(
                    ok = true, text = "管家看看客厅摄像头", generatedTokens = 8, decodeMs = 5L,
                )
                override suspend fun completeLocal(request: ChatCompletionRequest) = null
            }
            var step = 0
            val harness = ButlerHarness(
                engine = engine,
                llmBackend = object : InferenceBackend {
                    override val backendName: String = "local:gemma4-test"
                    override val supportsVision: Boolean = false
                    override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                        step += 1
                        return if (step == 1) {
                            ChatCompletionResponse(
                                modelUsed = backendName,
                                content = "",
                                toolCalls = listOf(ChatToolCall("cam1", "inspect_camera", """{"cameraId":"cam_living"}""")),
                            )
                        } else {
                            ChatCompletionResponse(modelUsed = backendName, content = "客厅画面一切正常。")
                        }
                    }
                },
                riskRouter = RiskRouter(store = store2, verifierBackend = null),
                fastQaRouter = FastQaDecisionRouter(fakeExec),
                cameraSource = object : com.miloco.core.domain.CameraSource {
                    override val sourceName: String = "fake-cam"
                    override suspend fun captureMaskedSnapshot(cameraId: String): ByteArray = byteArrayOf(1, 2, 3, 4)
                    override suspend fun captureMaskedRoiSnapshot(cameraId: String, roiRect: List<Float>): ByteArray = byteArrayOf(1, 2, 3, 4)
                },
            )
            engine.ingestAmbientAudioSegment(
                roomId = "living_room",
                sourceId = "android_host_mic",
                segment = com.miloco.core.fusion.AcousticSegment(
                    pcm16LeBytes = ByteArray(16_000 * 2) { 3 },
                    sampleRateHz = 16_000, durationMs = 1_000L, peakRms = 1200.0, meanRms = 600.0,
                    noiseFloorRms = 200.0, triggerKind = com.miloco.core.fusion.AcousticTriggerKind.SPEECH_ACTIVITY,
                    capturedAtMs = nowMs + 100L,
                ),
                nowMs = nowMs + 100L,
            )
            // Must finish within 5 seconds (would hang forever if fastQaMutex were still held across askButler!)
            val trace = kotlinx.coroutines.withTimeout(5_000L) {
                harness.processFastQaCycle(nowMs = nowMs + 500L)
            }
            assertNotNull(trace)
            assertEquals(2, step, "System-2 inspect_camera must complete without deadlocking on fastQaMutex")
        } finally {
            store2.close()
        }
    }
}
