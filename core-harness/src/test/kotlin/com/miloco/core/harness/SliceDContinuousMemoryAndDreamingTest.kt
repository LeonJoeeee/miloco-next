package com.miloco.core.harness

import com.miloco.core.domain.AmbientLogEntry
import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.ChatAudioAttachment
import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.ChatMessage
import com.miloco.core.domain.ChatRole
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.HouseholdMemberProfile
import com.miloco.core.domain.HouseholdProfile
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.MemoryCategory
import com.miloco.core.domain.MemoryTier
import com.miloco.core.domain.ThermalStage
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.inference.CachedCompletionResult
import com.miloco.core.inference.FastQaEvaluationResult
import com.miloco.core.inference.FastQaQuestionSpec
import com.miloco.core.inference.NativeAcceleratorPreference
import com.miloco.core.inference.NativeHardwareProfile
import com.miloco.core.inference.OrderedMediaItem
import com.miloco.core.inference.SupervisorIsolatedInferenceClient
import com.miloco.core.inference.UnifiedNativeInferenceEngine
import com.miloco.core.storage.AmbientAudioRingBuffer
import com.miloco.core.storage.MilocoStore
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SliceDContinuousMemoryAndDreamingTest {
    private val now = 1_765_300_000_000L // 2025-12-09 (Asia/Shanghai)

    private class FakeBackend(
        override val backendName: String,
        override val isLocalOnDevice: Boolean,
        override val prefersLocalInference: Boolean = isLocalOnDevice,
        override val supportsVision: Boolean = false,
        override val supportsAudio: Boolean = isLocalOnDevice,
        private val responder: suspend (ChatCompletionRequest) -> String,
    ) : InferenceBackend {
        val requests = mutableListOf<ChatCompletionRequest>()
        var resets = 0
        override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
            requests += request
            return ChatCompletionResponse(content = responder(request), modelUsed = backendName)
        }
        override suspend fun resetSessionKvCache() {
            resets += 1
        }
    }

    @Test
    fun ambientAudioRingBufferEnforcesCapsPacksUnder28sAndPurgesOnClearOrPause() = runTest {
        val gen = AtomicLong(1L)
        val ring = AmbientAudioRingBuffer(
            generationProvider = gen::get,
            maxWindowMs = 300_000L,
            maxRoomBytes = 1_200_000,
            maxTotalBytes = 1_600_000,
            maxSingleChunkBytes = 896_000, // 28s @ 32 KB/s
        )
        // Three 12s segments = 36s total -> must pack into 2 chunks, each <= 28s!
        val seg12s = ByteArray(12 * 32_000) { 1 }
        assertTrue(ring.appendSegment("living_room", seg12s, now - 40_000L, capturedLocalOnly = true, expectedGeneration = 1L))
        assertTrue(ring.appendSegment("living_room", seg12s, now - 25_000L, capturedLocalOnly = true, expectedGeneration = 1L))
        assertTrue(ring.appendSegment("living_room", seg12s, now - 10_000L, capturedLocalOnly = true, expectedGeneration = 1L))
        // Stale generation write must be rejected
        assertFalse(ring.appendSegment("living_room", seg12s, now - 5_000L, expectedGeneration = 99L))

        val preWake = ring.snapshotRecentWindow(
            roomId = "living_room",
            nowMs = now,
            maxTotalDurationMs = 90_000L,
            excludeCapturedAtOrAfterMs = now - 10_000L,
        )
        assertEquals(1, preWake.size, "Two 12s segments + 150ms gap = 24.15s <= 28s, packs into 1 chunk")
        assertTrue(preWake.all { it.pcm16LeBytes.size <= 896_000 })

        val ready = ring.peekReadyDigestBatches(nowMs = now, silenceTriggerMs = 25_000L, activeDurationTriggerMs = 30_000L)
        assertEquals(1, ready.size)
        assertEquals(2, ready.single().chunks.size, "36s total must pack into 2 chunks <= 28s each")
        assertTrue(ready.single().chunks.all { it.pcm16LeBytes.size <= 896_000 })

        // Mark digested -> excluded from snapshotRecentWindow(includeDigested = false)
        assertEquals(3, ring.markDigested("living_room", now - 10_000L, expectedGeneration = 1L))
        assertTrue(ring.snapshotRecentWindow("living_room", now, includeDigested = false).isEmpty())
        assertTrue(ring.snapshotRecentWindow("living_room", now, includeDigested = true).isNotEmpty())

        // Global RAM cap across rooms
        val seg20s = ByteArray(20 * 32_000) { 2 }
        ring.appendSegment("study", seg20s, now - 2_000L)
        ring.appendSegment("bedroom", seg20s, now - 1_000L)
        assertTrue(ring.totalBufferedBytes(now) <= 1_600_000L)

        // End-to-end privacy purge via MilocoEngine: perception pause AND /clear immediately wipe RAM ring!
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val backend = FakeBackend("local", isLocalOnDevice = true) { """{"discard":true,"summary":""}""" }
            val harness = ButlerHarness(engine, backend)
            harness.ambientAudioRing.appendSegment("study", ByteArray(64_000) { 3 }, now)
            assertTrue(harness.ambientAudioRing.totalBufferedBytes(now) > 0L)
            engine.setPerceptionPaused(true, now + 1000L)
            assertEquals(0L, harness.ambientAudioRing.totalBufferedBytes(now + 1000L))

            engine.setPerceptionPaused(false, now + 2000L)
            harness.ambientAudioRing.appendSegment("study", ByteArray(64_000) { 4 }, now + 2500L)
            assertTrue(harness.ambientAudioRing.totalBufferedBytes(now + 2500L) > 0L)
            harness.askButler("/clear", callerRole = MemberRole.ADMIN, nowMs = now + 3000L)
            assertEquals(0L, harness.ambientAudioRing.totalBufferedBytes(now + 3000L))
        }
    }

    @Test
    fun ambientLogsPersistSearchRespectClearHotCutoffAndAudienceIsolation() = runTest {
        MilocoStore.openInMemory().use { store ->
            val dayKey = dreamingDate(now).toString()
            val pubLog = AmbientLogEntry(
                logId = "amb_pub_1", dayKey = dayKey, roomId = "living_room", roomName = "客厅",
                startedAtMs = now - 60_000L, endedAtMs = now - 30_000L,
                summaryText = "讨论晚饭否决了面条和火锅，最终决定去吃手工水饺",
                adultOnly = false, createdAtMs = now - 20_000L,
            )
            val privLog = AmbientLogEntry(
                logId = "amb_priv_1", dayKey = dayKey, roomId = "study", roomName = "书房",
                startedAtMs = now - 20_000L, endedAtMs = now - 10_000L,
                summaryText = "提到银行保险箱备用密码与体检报告",
                adultOnly = true, createdAtMs = now - 5_000L,
            )
            store.appendAmbientLog(pubLog)
            store.appendAmbientLog(privLog)

            // Audience isolation on list & FTS search
            assertEquals(listOf("amb_pub_1"), store.listAmbientLogsForDay(dayKey, includeAdultOnly = false).map { it.logId })
            assertEquals(listOf("amb_pub_1", "amb_priv_1"), store.listAmbientLogsForDay(dayKey, includeAdultOnly = true).map { it.logId })
            assertTrue(store.searchAmbientLogsFts("水饺", includeAdultOnly = false).any { it.logId == "amb_pub_1" })
            assertTrue(store.searchAmbientLogsFts("保险箱", includeAdultOnly = false).isEmpty())
            assertTrue(store.searchAmbientLogsFts("保险箱", includeAdultOnly = true).any { it.logId == "amb_priv_1" })

            // PromptAssembler Layer-1c audience isolation & usedPrivateContext tainting
            val engine = MilocoEngine.createWithMock(store)
            val world = engine.worldSummary()
            val ambientPrompt = PromptAssembler.assembleContinuousSession(
                world = world, memories = emptyList(), handoverBriefing = null, priorSessionTurns = emptyList(),
                resumedWatchEpisode = null, packet = null, directUserRequest = "帮我找餐厅",
                visionCaptions = emptyList(), activeCooldowns = emptyList(), nowMs = now,
                callerRole = MemberRole.MEMBER, inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                dailyAmbientLogs = listOf(pubLog, privLog),
            )
            val ambientPrefix = ambientPrompt.messages.take(ambientPrompt.persistentPrefixEndMessageIndex + 1).joinToString("\n") { it.content }
            assertTrue("<ambient_log" in ambientPrefix && "手工水饺" in ambientPrefix)
            assertFalse("保险箱" in ambientPrefix)
            assertFalse(ambientPrompt.usedPrivateContext)

            val appPrompt = PromptAssembler.assembleContinuousSession(
                world = world, memories = emptyList(), handoverBriefing = null, priorSessionTurns = emptyList(),
                resumedWatchEpisode = null, packet = null, directUserRequest = "刚才聊了什么",
                visionCaptions = emptyList(), activeCooldowns = emptyList(), nowMs = now,
                callerRole = MemberRole.ADMIN, inputChannel = ButlerInputChannel.TEXT_CHAT,
                dailyAmbientLogs = listOf(pubLog, privLog),
            )
            val appPrefix = appPrompt.messages.take(appPrompt.persistentPrefixEndMessageIndex + 1).joinToString("\n") { it.content }
            assertTrue("手工水饺" in appPrefix && "保险箱" in appPrefix)
            assertTrue(appPrompt.usedPrivateContext, "Rendering adultOnly ambient log on App chat must taint usedPrivateContext")

            // /clear advances hot cutoff watermark (excluding prior logs from hot Layer-1c)
            // while preserving permanent SQLite rows for FTS recall & Dreaming!
            store.clearLiveSessionContext(nowMs = now)
            assertTrue(store.getAmbientLogHotCutoffMs() >= now)
            assertTrue(store.listAmbientLogsForDay(dayKey, includeAdultOnly = true, afterEndedAtMs = store.getAmbientLogHotCutoffMs()).isEmpty())
            assertEquals(2, store.listUndreamedAmbientLogs(sinceDayKey = dayKey).size)
            assertTrue(store.searchAmbientLogsFts("水饺", includeAdultOnly = false).isNotEmpty())
        }
    }

    @Test
    fun compactUnder32kPreservesAllLiveAudiosAndNeverDeadlocksOnExpiredAudio() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val backend = FakeBackend("local-4k", isLocalOnDevice = true) {
                """{"publicSessionSummary":"保留了全部原声计划","publicOpenCommitments":"","adultAppOnlyNotes":"","archiveHighlights":["计划吃水饺"]}"""
            }
            val harness = ButlerHarness(engine, backend)
            val clip1 = ByteArray(32_000) { 11 } // 1s
            val clip2 = ByteArray(32_000) { 22 } // 1s
            harness.audioCache.retainAudio("a1", clip1, 1000L, now)
            harness.audioCache.retainAudio("a2", clip2, 1000L, now)
            store.appendSessionTurn("t1", now - 3000L, 40, "🎤 客厅现场语音", "好的", inputChannel = "AMBIENT_AUDIO", audioRefId = "a1", audioDurationMs = 1000L)
            store.appendSessionTurn("t2", now - 2000L, 40, "🎤 客厅现场语音", "明白", inputChannel = "AMBIENT_AUDIO", audioRefId = "expired_ref", audioDurationMs = 1000L)
            store.appendSessionTurn("t3", now - 1000L, 40, "🎤 客厅现场语音", "收到", inputChannel = "AMBIENT_AUDIO", audioRefId = "a2", audioDurationMs = 1000L)
            store.appendSessionTurn("t4", now, 40, "住户对话: 保留尾轮", "已保留", inputChannel = "TEXT_CHAT")

            val outcome = SessionCompactor.compactNow(
                store = store,
                world = engine.worldSummary(),
                activeWatches = emptyList(),
                activeCooldowns = emptyList(),
                keepTailTurns = 1,
                nowMs = now + 1000L,
                llmBackend = backend,
                audioLookup = { turn ->
                    turn.audioRefId?.let { id ->
                        harness.audioCache.readAudioPcm(id, now + 1000L)?.let {
                            ChatAudioAttachment("pcm16", Base64.getEncoder().encodeToString(it), turn.audioDurationMs, localOnly = true)
                        }
                    }
                },
                audioCache = harness.audioCache,
                maxLocalContextTokens = 4_096,
            )
            assertNotNull(outcome)
            assertEquals(3, outcome.compactedTurns)
            assertEquals(1, outcome.remainingTurns)
            val req = backend.requests.single()
            // Packed into [SYSTEM, single USER] so 4K compact context NEVER drops earlier turns or live audio!
            assertEquals(2, req.messages.size)
            val userMsg = req.messages.last()
            assertEquals(2, userMsg.allAudios().size)
            assertTrue("EXPIRED_UNAVAILABLE" in userMsg.content && "[原声已过期不可回放]" in userMsg.content)
            val formatted = SupervisorIsolatedInferenceClient.formatGemma4MultimodalOrderedPrompt(req, 4_096)
            assertEquals(2, formatted.mediaItems.size, "Both live audio clips MUST survive <32K formatting")

            // Pure-expired audio turns (PERMANENTLY_UNAVAILABLE) must compact cleanly without deadlock
            store.appendSessionTurn("t5", now + 2000L, 40, "🎤 客厅现场语音", "收到", inputChannel = "AMBIENT_AUDIO", audioRefId = "expired_only", audioDurationMs = 1000L)
            val expiredOnlyOutcome = SessionCompactor.compactNow(
                store = store,
                world = engine.worldSummary(),
                activeWatches = emptyList(),
                activeCooldowns = emptyList(),
                keepTailTurns = 0,
                nowMs = now + 3000L,
                llmBackend = backend,
                audioLookup = { null },
                audioCache = harness.audioCache,
                maxLocalContextTokens = 4_096,
            )
            assertNotNull(expiredOnlyOutcome)
            assertEquals(0, store.listSessionTurns().size)
        }
    }

    @Test
    fun dreamingPrefersCloudFallsBackToLocalAndIngestsAmbientLogsPerDay() = runTest {
        MilocoStore.openInMemory().use { store ->
            store.setKv(
                ButlerHarness.KV_HOUSEHOLD_PROFILE,
                HouseholdProfile(members = listOf(HouseholdMemberProfile("m1", "林女士", role = MemberRole.MEMBER))),
            )
            store.setKv("egress_policy", EgressPolicy(zeroEgress = false, allowTextStateEgress = true))
            val d1 = "2025-12-07"
            val d2 = "2025-12-08"
            val d3 = "2025-12-09"
            store.appendAmbientLog(AmbientLogEntry("log_d1", d1, "living_room", "客厅", now - 2 * 86_400_000L, now - 2 * 86_400_000L + 5000L, "林女士说晚饭习惯喝无糖豆浆", adultOnly = false, createdAtMs = now))
            store.appendAmbientLog(AmbientLogEntry("log_d2", d2, "living_room", "客厅", now - 86_400_000L, now - 86_400_000L + 5000L, "林女士再次提到只喝无糖豆浆", adultOnly = true, createdAtMs = now))
            store.appendAmbientLog(AmbientLogEntry("log_d3", d3, "living_room", "客厅", now - 3600_000L, now - 3595_000L, "林女士坚持喝无糖豆浆", adultOnly = false, createdAtMs = now))

            val cloudCalls = AtomicInteger(0)
            val localCalls = AtomicInteger(0)
            val planJson = """
                {
                  "consolidations": [{
                    "targetMemoryId": null,
                    "sourceIds": ["amblog_log_d1", "amblog_log_d2", "amblog_log_d3"],
                    "category": "USER_PREFERENCE",
                    "roomId": "living_room",
                    "subjectName": "林女士",
                    "content": "林女士习惯喝无糖豆浆",
                    "expiresOnDate": null,
                    "supersedesIds": []
                  }],
                  "discardIds": [],
                  "profileSuggestions": [],
                  "narrative": "已整合跨三天无糖豆浆习惯。"
                }
            """.trimIndent()
            val cloudBackend = FakeBackend("cloud-strong", isLocalOnDevice = false) {
                cloudCalls.incrementAndGet()
                planJson
            }
            val localBackend = FakeBackend("local-gemma4", isLocalOnDevice = true) {
                localCalls.incrementAndGet()
                planJson
            }
            val job = DreamingJob(store, EpistemicMemoryManager(store), llmBackend = localBackend, cloudPreferredBackend = cloudBackend)
            val report = job.runConsolidationNow(nowMs = now, triggerSource = "MANUAL_API")
            assertTrue(report.ran && report.usedLlm)
            assertEquals(1, cloudCalls.get(), "Dreaming MUST prefer cloud backend when egress is allowed")
            assertEquals(0, localCalls.get(), "Local backend should not be called when cloud succeeded")
            assertTrue(store.listUndreamedAmbientLogs(sinceDayKey = "2025-12-01").isEmpty(), "Consumed ambient logs must be marked dreamed")
            val mems = store.listMemories(nowMs = now)
            assertTrue(mems.none { it.memoryId.startsWith("amblog_") }, "Synthetic ambient log IDs must never pollute memories table")
            val promoted = mems.single { "无糖豆浆" in it.content }
            assertEquals(MemoryTier.CONFIRMED, promoted.tier)
            assertEquals(listOf(d1, d2, d3), promoted.distinctDays)
            assertTrue(promoted.adultOnly, "Taint from adultOnly log_d2 MUST propagate to consolidated memory")

            // Now test offline cloud failure -> seamless fallback to local!
            store.appendAmbientLog(AmbientLogEntry("log_d4", d3, "study", "书房", now + 1000L, now + 2000L, "聊完项目安排", adultOnly = false, createdAtMs = now + 2000L))
            val failingCloud = FakeBackend("cloud-down", isLocalOnDevice = false) { throw IOException("cloud offline") }
            val fallbackLocal = FakeBackend("local-fallback", isLocalOnDevice = true) {
                """{"consolidations":[],"discardIds":["amblog_log_d4"],"profileSuggestions":[],"narrative":"本地兜底完成。"}"""
            }
            val fallbackJob = DreamingJob(store, EpistemicMemoryManager(store), llmBackend = fallbackLocal, cloudPreferredBackend = failingCloud)
            val fbReport = fallbackJob.runConsolidationNow(nowMs = now + 5000L, triggerSource = "NIGHTLY")
            assertTrue(fbReport.ran && fbReport.usedLlm)
            assertEquals(1, fallbackLocal.requests.size)
            assertTrue(fallbackLocal.requests.single().isBackgroundPreemptible, "Nightly local Dreaming must be preemptible")
            assertTrue(store.listUndreamedAmbientLogs(sinceDayKey = "2025-12-01").isEmpty())

            // Now test zeroEgress = true -> cloud MUST NEVER be called!
            store.setKv("egress_policy", EgressPolicy(zeroEgress = true))
            store.appendAmbientLog(AmbientLogEntry("log_d5", d3, "study", "书房", now + 6000L, now + 7000L, "离线测试记录", adultOnly = false, createdAtMs = now + 7000L))
            val neverCloudCalls = AtomicInteger(0)
            val blockedCloud = FakeBackend("cloud-blocked", isLocalOnDevice = false) {
                neverCloudCalls.incrementAndGet()
                error("must not call cloud under zeroEgress")
            }
            val zeroEgressLocal = FakeBackend("local-zero", isLocalOnDevice = true) {
                """{"consolidations":[],"discardIds":["amblog_log_d5"],"profileSuggestions":[],"narrative":"离线整理完成。"}"""
            }
            val zeroJob = DreamingJob(store, EpistemicMemoryManager(store), llmBackend = zeroEgressLocal, cloudPreferredBackend = blockedCloud)
            val zReport = zeroJob.runConsolidationNow(nowMs = now + 10_000L, triggerSource = "MANUAL_API")
            assertTrue(zReport.ran && zReport.usedLlm)
            assertEquals(0, neverCloudCalls.get())
            assertEquals(1, zeroEgressLocal.requests.size)
        }
    }

    @Test
    fun ambientDigestWorkerYieldsToFastQaAndHonorsGenerationRevocation() = runTest {
        MilocoStore.openInMemory().use { store ->
            val gen = AtomicLong(1L)
            val paused = AtomicBoolean(false)
            val ring = AmbientAudioRingBuffer(generationProvider = gen::get)
            val fqMutex = Mutex()
            val backend = FakeBackend("local-digest", isLocalOnDevice = true) { req ->
                assertTrue(req.isBackgroundPreemptible)
                assertTrue(req.egressPolicy.zeroEgress)
                assertEquals(-1, req.persistentPrefixEndMessageIndex)
                """{"discard":false,"adultOnly":false,"summary":"两人商量周末活动否决了爬山，决定去植物园"}"""
            }
            val worker = AmbientConversationDigestWorker(
                store = store,
                ringBuffer = ring,
                localBackendProvider = { backend },
                roomNameResolver = { "客厅" },
                isPerceptionPaused = paused::get,
                currentAudioGeneration = gen::get,
                fastQaMutex = fqMutex,
            )
            ring.appendSegment("living_room", ByteArray(64_000) { 9 }, now - 40_000L, expectedGeneration = 1L)

            // When FastQA mutex is held, worker yields immediately without calling backend
            fqMutex.lock()
            try {
                val yielded = worker.flushReadyDigests(nowMs = now)
                assertEquals(1, yielded.preemptedOrSkipped)
                assertEquals(0, backend.requests.size)
            } finally {
                fqMutex.unlock()
            }

            // Now succeeds and writes permanent SQLite ambient_log
            val ok = worker.flushReadyDigests(nowMs = now)
            assertEquals(1, ok.logsWritten.size)
            assertTrue("植物园" in ok.logsWritten.single().summaryText)
            assertEquals(1, store.listAmbientLogsForDay(dreamingDate(now).toString()).size)

            // Generation bump mid-flight prevents commit
            ring.appendSegment("living_room", ByteArray(64_000) { 8 }, now + 1000L, expectedGeneration = 1L)
            val revokingBackend = FakeBackend("local-revoke", isLocalOnDevice = true) {
                gen.incrementAndGet()
                """{"discard":false,"adultOnly":false,"summary":"不应写入的记录"}"""
            }
            val worker2 = AmbientConversationDigestWorker(
                store = store,
                ringBuffer = ring,
                localBackendProvider = { revokingBackend },
                roomNameResolver = { "客厅" },
                isPerceptionPaused = paused::get,
                currentAudioGeneration = gen::get,
            )
            val revoked = worker2.flushReadyDigests(nowMs = now + 50_000L, forceFlush = true)
            assertEquals(0, revoked.logsWritten.size)
            assertEquals(1, revoked.preemptedOrSkipped)
            assertEquals(1, store.listAmbientLogsForDay(dreamingDate(now).toString()).size)
        }
    }

    @Test
    fun realNativeBackgroundDigestIsPreemptedByLiveFastQaUnder500ms() = runBlocking {
        val enabled = System.getProperty("miloco.homebench.enabled", "false").equals("true", ignoreCase = true) ||
            System.getProperty("miloco.real.local.gemma4.enabled", "false").equals("true", ignoreCase = true)
        if (!enabled) return@runBlocking
        val modelDirPath = System.getProperty("miloco.test.model.dir")?.takeIf { it.isNotBlank() } ?: return@runBlocking
        val triad = UnifiedNativeInferenceEngine.discoverGemma4Triad(File(modelDirPath)) ?: return@runBlocking
        val jniDir = System.getProperty("miloco.host.jni.dir")?.trim().orEmpty()

        val native = UnifiedNativeInferenceEngine(nativeLibraryDir = jniDir)
        try {
            val (mainFile, mmprojFile, mtpFile) = triad
            val prof = native.reloadDirectPaths(
                ggufPath = mainFile.absolutePath,
                mmprojPath = mmprojFile?.absolutePath.orEmpty(),
                mtpPath = mtpFile?.absolutePath.orEmpty(),
                isButlerCapable = true,
                acceleratorPreference = NativeAcceleratorPreference.CUDA_GPU,
            )
            assertFalse(prof.loadedButlerModelFile.isNullOrBlank())

            // Start a heavy background decode (isBackground = true) generating 512 tokens
            val bgPrompt = "<|turn>system\n请写一篇详细的家庭节能百科指南，不少于500字。<turn|>\n<|turn>user\n开始详细展开，分十个章节介绍每个房间的省电细节。<turn|>\n<|turn>model\n<|thought>\n<thought|>"
            val bgStartedAt = System.currentTimeMillis()
            val bgJob = async(Dispatchers.IO) {
                native.completeLocalMultimodalOrdered(
                    prompt = bgPrompt,
                    mediaItems = emptyList(),
                    pinPrefixUtf8Bytes = -1,
                    thermalStage = ThermalStage.NORMAL,
                    maxTokens = 512,
                    isBackground = true,
                )
            }
            // Wait 80ms so background decode is actively inside C++ token generation loop holding g_state.mu
            delay(80L)
            val liveT0 = System.currentTimeMillis()
            val liveRes = native.evaluateFastQaOrdered(
                systemPrompt = FastQaDecisionRouter.FAST_QA_SYSTEM_PROMPT,
                contextText = "房间：书房\n住户直接说：管家，把书房灯关了",
                mediaItems = emptyList(),
                questions = listOf(
                    FastQaQuestionSpec("p_need_react", "Is the speaker addressing the butler? Answer YES or NO.", listOf("YES", "NO")),
                ),
                thermalStage = ThermalStage.NORMAL,
            )
            val liveLatencyMs = System.currentTimeMillis() - liveT0
            val bgReply = bgJob.await()
            val bgElapsedMs = System.currentTimeMillis() - bgStartedAt
            println("[PreemptionTest] bgReply=${if (bgReply == null) "PREEMPTED(null)" else "completed(${bgReply.length} chars)"} bgElapsedMs=$bgElapsedMs liveLatencyMs=$liveLatencyMs liveOk=${liveRes?.ok} pReact=${liveRes?.answers?.get("p_need_react")?.probabilities?.get("YES")}")
            assertNull(bgReply, "Active background decode MUST abort and return null when live FastQA arrives!")
            assertNotNull(liveRes)
            assertTrue(liveRes.ok, "Live FastQA must succeed immediately after preempting background call: ${liveRes.error}")
            assertTrue(liveLatencyMs < 500L, "Live FastQA preemption latency must be < 500ms (was ${liveLatencyMs}ms)")
        } finally {
            native.close()
        }
    }

    @Test
    fun reviewFixesCoverEpochAtomicWriteFailClosedParsingPrivateAnchorTaintAndLatest200Logs() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val dayKey = dreamingDate(now).toString()

            // Finding #1: household home_epoch mismatch rejects ambient log commit atomically
            val epochBefore = store.getKvRaw("home_epoch")
            store.setKvRaw("home_epoch", "99999")
            val staleEntry = AmbientLogEntry(
                logId = "amb_stale", dayKey = dayKey, roomId = "living_room", roomName = "客厅",
                startedAtMs = now - 5000L, endedAtMs = now - 1000L,
                summaryText = "旧家庭对话不应写入新家庭", adultOnly = false, createdAtMs = now,
            )
            assertFalse(store.appendAmbientLogIfUnchanged(staleEntry, expectedHomeEpoch = epochBefore))
            assertTrue(store.listAmbientLogsForDay(dayKey, includeAdultOnly = true).isEmpty())

            // Finding #2: missing adultOnly or plain-text fallback fails closed to adultOnly = true
            val dummyWorker = AmbientConversationDigestWorker(
                store = store,
                ringBuffer = AmbientAudioRingBuffer(),
                localBackendProvider = { null },
                roomNameResolver = { it },
            )
            val explicitPublic = dummyWorker.parseDigestPayload("""{"discard":false,"adultOnly":false,"summary":"决定晚上吃饺子"}""")
            assertNotNull(explicitPublic)
            assertFalse(explicitPublic.adultOnly)
            val omittedFlag = dummyWorker.parseDigestPayload("""{"discard":false,"summary":"医生说需要复查血常规"}""")
            assertNotNull(omittedFlag)
            assertTrue(omittedFlag.adultOnly, "JSON omitting adultOnly MUST fail-closed to adultOnly = true")
            val plainFallback = dummyWorker.parseDigestPayload("医生说需要复查血常规并控制血糖")
            assertNotNull(plainFallback)
            assertTrue(plainFallback.adultOnly, "Plain-text fallback MUST fail-closed to adultOnly = true")

            // Finding #4: room-specific recency anchor outside 12K Layer-1c window still taints usedPrivateContext
            val oldPrivateStudyLog = AmbientLogEntry(
                logId = "amb_priv_study", dayKey = dayKey, roomId = "study", roomName = "书房",
                startedAtMs = now - 7_200_000L, endedAtMs = now - 7_190_000L,
                summaryText = "书房私密医疗诊断记录", adultOnly = true, createdAtMs = now - 7_190_000L,
            )
            val newerPublicLivingLogs = (1..12).map { i ->
                AmbientLogEntry(
                    logId = "amb_pub_$i", dayKey = dayKey, roomId = "living_room", roomName = "客厅",
                    startedAtMs = now - (13 - i) * 60_000L, endedAtMs = now - (13 - i) * 60_000L + 5000L,
                    summaryText = "客厅日常讨论第${i}段：" + "聊周末家务与天气安排".repeat(12),
                    adultOnly = false, createdAtMs = now - (13 - i) * 60_000L + 5000L,
                )
            }
            val assembled = PromptAssembler.assembleContinuousSession(
                world = engine.worldSummary(), memories = emptyList(), handoverBriefing = null, priorSessionTurns = emptyList(),
                resumedWatchEpisode = null, packet = null, directUserRequest = "书房刚才说了啥",
                visionCaptions = emptyList(), activeCooldowns = emptyList(), nowMs = now,
                callerRole = MemberRole.ADMIN, inputChannel = ButlerInputChannel.TEXT_CHAT,
                sourceRoomId = "study",
                dailyAmbientLogs = listOf(oldPrivateStudyLog) + newerPublicLivingLogs,
                maxDailyAmbientLogChars = 400, // Forces oldPrivateStudyLog outside Layer-1c keptRev!
            )
            assertTrue("书房私密医疗诊断记录" in assembled.currentTurnUserDelta)
            assertTrue(assembled.usedPrivateContext, "Private log surfaced only in room recency anchor MUST taint usedPrivateContext")

            // Finding #9: cross-midnight segments split into separate per-day batches
            val zone = java.time.ZoneId.of("Asia/Shanghai")
            val dayFmt = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(zone)
            val beforeMidnight = java.time.ZonedDateTime.of(2025, 12, 9, 23, 59, 30, 0, zone).toInstant().toEpochMilli()
            val afterMidnight = java.time.ZonedDateTime.of(2025, 12, 10, 0, 0, 20, 0, zone).toInstant().toEpochMilli()
            val ring = AmbientAudioRingBuffer()
            ring.appendSegment("living_room", ByteArray(64_000) { 1 }, beforeMidnight)
            ring.appendSegment("living_room", ByteArray(64_000) { 2 }, afterMidnight)
            val splitBatches = ring.peekReadyDigestBatches(
                nowMs = afterMidnight + 5_000L, // Only 5s idle after midnight; prior day MUST still flush alone!
                silenceTriggerMs = 25_000L,
                dayKeyOf = { ts -> dayFmt.format(java.time.Instant.ofEpochMilli(ts)) },
            )
            assertEquals(1, splitBatches.size, "Only completed prior day batch should flush before post-midnight silence trigger")
            assertEquals("2025-12-09", dayFmt.format(java.time.Instant.ofEpochMilli(splitBatches.single().throughCapturedAtMs)))

            // Finding #10: listAmbientLogsForDay returns LATEST N entries in chronological ASC order
            for (i in 1..8) {
                store.appendAmbientLog(
                    AmbientLogEntry(
                        logId = "amb_seq_$i", dayKey = dayKey, roomId = "living_room", roomName = "客厅",
                        startedAtMs = now + i * 1000L, endedAtMs = now + i * 1000L + 500L,
                        summaryText = "第${i}条记录", adultOnly = false, createdAtMs = now + i * 1000L + 500L,
                    ),
                )
            }
            val latest3 = store.listAmbientLogsForDay(dayKey, includeAdultOnly = true, limit = 3)
            assertEquals(listOf("amb_seq_6", "amb_seq_7", "amb_seq_8"), latest3.map { it.logId })
        }
    }

    @Test
    fun reviewFixesCoverCompactAllMultiBatchNoSilentFoldNightlyPreemptibleAndCloudHostFallback() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val harnessBackend = FakeBackend("local-4k", isLocalOnDevice = true) {
                """{"publicSessionSummary":"分批交接完成","publicOpenCommitments":"","adultAppOnlyNotes":"","archiveHighlights":["多轮归档"]}"""
            }
            val harness = ButlerHarness(engine, harnessBackend)
            // Findings #5 & #11: 6 bulky turns (~1,100 chars each) on 4K context must compact in multiple batches
            // WITHOUT silent middle-folding and drain all the way down to 0 remaining turns!
            for (i in 1..6) {
                val payload = "住户对话: 第${i}轮详细安排_" + "记录内容ABCDEF".repeat(90)
                store.appendSessionTurn("ep_$i", now + i * 1000L, 600, payload, "好的已记录第${i}轮", inputChannel = "TEXT_CHAT")
            }
            val multiOutcome = SessionCompactor.compactNow(
                store = store,
                world = engine.worldSummary(),
                activeWatches = emptyList(),
                activeCooldowns = emptyList(),
                keepTailTurns = 0,
                nowMs = now + 10_000L,
                llmBackend = harnessBackend,
                audioCache = harness.audioCache,
                maxLocalContextTokens = 4_096,
            )
            assertNotNull(multiOutcome)
            assertEquals(6, multiOutcome.compactedTurns, "/compact all must compact ALL 6 turns across multiple batches")
            assertEquals(0, multiOutcome.remainingTurns)
            assertEquals(0, store.listSessionTurns().size)
            assertTrue(harnessBackend.requests.size >= 2, "4K context budget must split 6 bulky turns into >= 2 batches (was ${harnessBackend.requests.size})")
            assertTrue(harnessBackend.requests.all { req ->
                val formatted = SupervisorIsolatedInferenceClient.formatGemma4MultimodalOrderedPrompt(req, 4_096)
                !formatted.formattedPrompt.contains("部分中间房间快照因上下文长度折叠")
            })

            // Finding #6: 4K text-only isBackgroundPreemptible Gemma 4 request MUST route to ordered path,
            // and NIGHTLY local Dreaming MUST NOT call backend.resetSessionKvCache() outside fastQaMutex!
            val bgTextReq = ChatCompletionRequest(
                messages = listOf(ChatMessage(ChatRole.SYSTEM, "sys"), ChatMessage(ChatRole.USER, "nightly dream")),
                tools = emptyList(),
                profile = com.miloco.core.domain.InferenceCallProfile.DREAMING_BATCH,
                isBackgroundPreemptible = true,
            )
            val fmt4k = SupervisorIsolatedInferenceClient.formatMultimodalPromptForModel(
                request = bgTextReq,
                modelFileName = "gemma-4-E4B-it-Q4_0.gguf",
                maxContextTokens = 4_096,
                allowVisionMedia = false,
                allowAudioMedia = false,
                hasMmproj = false,
            )
            assertNotNull(fmt4k.ordered, "Nightly preemptible Gemma 4 text request on 4K MUST use ordered path for C++ preemption")

            store.appendAmbientLog(
                AmbientLogEntry("amb_n1", dreamingDate(now).toString(), "study", "书房", now, now + 1000L, "测试夜间不重置全局KV", adultOnly = false, createdAtMs = now),
            )
            val nightlyLocal = FakeBackend("local-nightly", isLocalOnDevice = true) {
                """{"consolidations":[],"discardIds":["amblog_amb_n1"],"profileSuggestions":[],"narrative":"ok"}"""
            }
            val nightlyJob = DreamingJob(store, EpistemicMemoryManager(store), llmBackend = nightlyLocal, fastQaMutex = Mutex())
            val nightlyReport = nightlyJob.runConsolidationNow(nowMs = now + 20_000L, triggerSource = "NIGHTLY")
            assertTrue(nightlyReport.ran && nightlyReport.usedLlm)
            assertEquals(0, nightlyLocal.resets, "Nightly preemptible Dreaming must NOT call full resetSessionKvCache() (native scrubs seq_id=0 atomically)")

            // Finding #7: Cloud-primary ButlerHarness with local FastQA executor still runs ambient digest & local Dreaming fallback!
            store.setKv("egress_policy", EgressPolicy(zeroEgress = false, allowTextStateEgress = true))
            val fakeExecCalls = AtomicInteger(0)
            val fakeFastQaExecutor = object : FastQaExecutor {
                override fun isAvailable(): Boolean = true
                override fun hardwareProfile(): NativeHardwareProfile = NativeHardwareProfile(
                    nativeLibraryLoaded = true,
                    loadedButlerModelFile = "gemma-4-E4B-it-Q4_0.gguf",
                    mtmdAudioReady = true,
                    mtmdVisionReady = true,
                    loadedContextTokens = 32_768,
                )
                override suspend fun evaluateFastQa(systemPrompt: String, contextText: String, imageJpegs: List<ByteArray>, audioPcm16k: ByteArray?, questions: List<FastQaQuestionSpec>): FastQaEvaluationResult? = null
                override suspend fun completeFromCached(expectedCacheEpochId: Long, continuationPrompt: String, maxTokens: Int, useMtp: Boolean): CachedCompletionResult? = null
                override suspend fun completeLocal(request: ChatCompletionRequest): ChatCompletionResponse {
                    val call = fakeExecCalls.incrementAndGet()
                    val reply = if (request.messages.last().allAudios().isNotEmpty()) {
                        """{"discard":false,"adultOnly":false,"summary":"云端主脑主机仍通过本地 Gemma 提炼旁听纪要"}"""
                    } else {
                        """{"consolidations":[],"discardIds":["amblog_amb_cloud_fb"],"profileSuggestions":[],"narrative":"云端畸形JSON后已本地兜底"}"""
                    }
                    return ChatCompletionResponse(content = reply, modelUsed = "local:fake-gemma4#$call")
                }
            }
            val malformedCloud = FakeBackend("cloud-primary", isLocalOnDevice = false) { "NOT_JSON_AT_ALL" }
            val cloudHarness = ButlerHarness(
                engine = engine,
                llmBackend = malformedCloud,
                fastQaRouter = FastQaDecisionRouter(fakeFastQaExecutor),
            )
            cloudHarness.ambientAudioRing.appendSegment("living_room", ByteArray(64_000) { 7 }, now - 40_000L)
            val digestRes = cloudHarness.flushPendingAmbientDigests(nowMs = now, forceFlush = true)
            assertEquals(1, digestRes.logsWritten.size, "Cloud-primary host MUST still run local ambient distillation via FastQA executor")

            store.appendAmbientLog(
                AmbientLogEntry("amb_cloud_fb", dreamingDate(now).toString(), "living_room", "客厅", now + 2000L, now + 3000L, "待云端兜底测试", adultOnly = false, createdAtMs = now + 3000L),
            )
            val fbReport = cloudHarness.dreamingJob.runConsolidationNow(nowMs = now + 30_000L, triggerSource = "MANUAL_API")
            assertTrue(fbReport.ran && fbReport.usedLlm, "DreamingJob MUST fall back to local Gemma when cloud returns malformed JSON")
            assertTrue(fakeExecCalls.get() >= 2)
        }
    }
}
