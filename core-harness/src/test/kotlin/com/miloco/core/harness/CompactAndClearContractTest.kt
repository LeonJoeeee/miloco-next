package com.miloco.core.harness

import com.miloco.core.domain.AppliancePhase
import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.ChatRole
import com.miloco.core.domain.ChatToolCall
import com.miloco.core.domain.ConversationNote
import com.miloco.core.domain.DeferredReminderOccurrence
import com.miloco.core.domain.HandoverBriefing
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.InferenceCallProfile
import com.miloco.core.domain.MemoryCategory
import com.miloco.core.domain.MemoryEntry
import com.miloco.core.domain.MemorySourceKind
import com.miloco.core.domain.MemoryTier
import com.miloco.core.domain.Modality
import com.miloco.core.domain.PerceptEventInput
import com.miloco.core.domain.ProactiveOutreachRecord
import com.miloco.core.domain.RoomSituation
import com.miloco.core.domain.Salience
import com.miloco.core.domain.ScheduledReminder
import com.miloco.core.domain.SessionToolExchange
import com.miloco.core.domain.ThermalStage
import com.miloco.core.domain.TurnDecision
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.fusion.WsEvent
import com.miloco.core.inference.SupervisorIsolatedInferenceClient
import com.miloco.core.storage.MilocoStore
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class CompactAndClearContractTest {
    private val now = 1_800_000_000_000L
    private val approval = "请在手机 App 的核身卡片确认编号 A71。"
    private val structured = """
        {
          "publicSessionSummary":"林默下周三去成都出差。",
          "publicOpenCommitments":"出发前提醒带证件。",
          "adultAppOnlyNotes":"保险柜备用钥匙留给姐姐。",
          "archiveHighlights":["林默偏好靠窗座位。"]
        }
    """.trimIndent()

    private class Backend(
        override val isLocalOnDevice: Boolean = true,
        val answer: suspend (ChatCompletionRequest) -> String,
    ) : InferenceBackend {
        override val backendName = "contract"
        override val supportsVision = false
        override val supportsAudio = true
        val requests = mutableListOf<ChatCompletionRequest>()
        var resets = 0

        override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
            requests += request
            return ChatCompletionResponse(backendName, answer(request))
        }

        override suspend fun resetSessionKvCache() { resets++ }
    }

    @Test
    fun legacyBriefingsReadFromSqliteAndRenderPerChannel() = runTest {
        MilocoStore.openInMemory().use { store ->
            for (seqName in listOf("compactedThroughTurnSeq", "compactedUpToTurnSeq")) {
                store.setKvRaw("handover_briefing", """
                    {"updatedAtMs":20,"$seqName":7,"unclosedStatesSummary":"明天取快递\n- 仍在开启中的设备: 老走廊灯",
                     "timelineHighlights":"$approval\n住户喜欢茉莉茶"}
                """.trimIndent())
                val briefing = assertNotNull(store.getHandoverBriefing())
                assertEquals(7L, briefing.compactedThroughTurnSeq)
                assertFalse(briefing.compactedByLlm)
                val app = briefing.renderForChannel(ButlerInputChannel.TEXT_CHAT)
                assertTrue(approval in app)
                val audible = briefing.renderForChannel(ButlerInputChannel.AMBIENT_AUDIO)
                assertTrue("取快递" in audible && "茉莉茶" in audible)
                assertFalse("A71" in audible)
                assertFalse("老走廊灯" in app || "老走廊灯" in audible)
            }
        }
    }

    @Test
    fun semanticCompactListensToRetiredAudioAndKeepsOnlyTheLiveTail() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val backend = Backend { "```json\n$structured\n```" }
            val harness = ButlerHarness(engine, backend)
            val clip = byteArrayOf(1, 2, 3, 4)
            val nextClip = byteArrayOf(7, 8, 9, 10)
            harness.audioCache.retainAudio("first", clip, 1L, now)
            harness.audioCache.retainAudio("second", nextClip, 1L, now)
            harness.audioCache.retainAudio("tail", byteArrayOf(5, 6), 1L, now)
            store.saveHandoverBriefing(HandoverBriefing(now, 0, timelineHighlights = "上次说好一起去车站"))
            store.appendSessionTurn("old", now, 40, "住户对话: 请听我的安排", "已经预约",
                listOf(SessionToolExchange("r1", "create_scheduled_reminder", "{}", "REMINDER_CREATED: 出发前提醒带证件")),
                inputChannel = "AMBIENT_AUDIO", audioRefId = "first", audioDurationMs = 1L)
            store.appendSessionTurn("evicted", now, 10, "现场原声", "知道了", inputChannel = "AMBIENT_AUDIO",
                audioRefId = "already-evicted", audioTranscriptHint = "我偏好靠窗座位")
            store.appendSessionTurn("second", now, 10, "还有一段补充说明", "已听到",
                inputChannel = "AMBIENT_AUDIO", audioRefId = "second", audioDurationMs = 1L)
            store.appendSessionTurn("new", now + 1, 10, "住户对话: 补充说两句", "已听到",
                inputChannel = "TEXT_CHAT", audioRefId = "tail", audioDurationMs = 1L)

            val compact = harness.askButler("/compact 1", nowMs = now + 2)
            assertEquals(TurnDecision.ACTED, compact.decision)
            assertTrue(listOf("LLM 语义压缩", "压缩 3 轮", "释放 2 段语音", "已写入 EPISODE_ARCHIVE")
                .all { it in compact.auditSummary }, compact.auditSummary)
            val request = backend.requests.single()
            assertEquals(InferenceCallProfile.DREAMING_BATCH, request.profile)
            assertEquals("low", request.reasoningEffort)
            assertEquals(900, request.maxTokens)
            assertTrue(request.tools.isEmpty())
            assertTrue(request.egressPolicy.zeroEgress, "A batch containing local RAM audio must stay local")
            val input = request.messages.joinToString("\n") { it.content }
            assertTrue(listOf("一起去车站", "请听我的安排", "REMINDER_CREATED", "已经预约", "我偏好靠窗座位", "AMBIENT_AUDIO")
                .all { it in input }, input)
            assertFalse("补充说两句" in input)
            val audio = request.messages.mapNotNull { it.audio }
            assertEquals(listOf(clip.toList(), nextClip.toList()), audio.map { Base64.getDecoder().decode(it.base64Data).toList() })
            val nativePrompt = SupervisorIsolatedInferenceClient.formatGemma4MultimodalOrderedPrompt(request, 131_072)
            assertEquals(listOf(clip.toList(), nextClip.toList()), nativePrompt.mediaItems.map { it.bytes.toList() })
            assertEquals(-1, nativePrompt.pinPrefixUtf8Bytes)
            assertTrue(harness.audioCache.hasAudio("tail", now + 2))
            assertFalse(harness.audioCache.hasAudio("first", now + 2))
            assertFalse(harness.audioCache.hasAudio("second", now + 2))
            assertEquals(listOf("new"), store.listSessionTurns().map { it.episodeId })
            assertEquals(1, backend.resets)
            val firstBriefing = assertNotNull(store.getHandoverBriefing())
            assertTrue(firstBriefing.compactedByLlm)
            assertEquals(3, firstBriefing.compactedTurnCount)
            val archive = store.listMemories(nowMs = now + 2).single { it.category == MemoryCategory.EPISODE_ARCHIVE }
            assertEquals(MemoryTier.WORKING, archive.tier)
            assertTrue(archive.adultOnly)
            assertEquals(now + 2 + 14L * 86_400_000L, archive.expiresAtMs)
            assertTrue("林默" in archive.content && "靠窗座位" in archive.content)

            harness.askButler("/compact 0", nowMs = now + 3)
            assertTrue(store.listSessionTurns().isEmpty())
            assertTrue(assertNotNull(store.getHandoverBriefing()).compactedByLlm)
            assertEquals(2, backend.resets)
            assertFalse(harness.audioCache.hasAudio("tail", now + 3))
            assertTrue(backend.requests.last().messages.any { "成都" in it.content })
            suspend fun prompt(channel: ButlerInputChannel) = PromptAssembler.assembleContinuousSession(
                engine.worldSummary(), store.listMemories(nowMs = now + 4), store.getHandoverBriefing(),
                store.listSessionTurns(), null, null, "刚才谈了什么？", emptyList(), emptyList(), now + 4,
                inputChannel = channel,
            ).messages.joinToString("\n") { it.content }
            val app = prompt(ButlerInputChannel.TEXT_CHAT)
            val ambient = prompt(ButlerInputChannel.AMBIENT_AUDIO)
            assertTrue("保险柜备用钥匙" in app)
            assertFalse("保险柜备用钥匙" in ambient)
            assertTrue("成都" in ambient && "出发前提醒带证件" in ambient)
        }
    }

    @Test
    fun fallbackKeepsRequestsAndOutcomesButIsolatesApprovalAndDiscardsLiveReadings() = runTest {
        for (throws in listOf(true, false)) {
            MilocoStore.openInMemory().use { store ->
                val backend = Backend { if (throws) error("offline") else "{broken json" }
                val harness = ButlerHarness(MilocoEngine.createWithMock(store), backend)
                store.appendSessionTurn("book", now, 50,
                    "当前全屋实时快照：\n室内温度：28.7°C\n当前已开启设备：厨房射灯\n住户对话: 去湖边的车票订好了",
                    "车票已确认。", inputChannel = "TEXT_CHAT")
                store.appendSessionTurn("lock", now + 1, 30, "住户对话: 打开门锁",
                    approval, listOf(SessionToolExchange("x", "control_device", "{}", "QUEUED_FOR_ADULT_APPROVAL: A71")),
                    inputChannel = "TEXT_CHAT")
                val result = harness.askButler("/compact 0", nowMs = now + 2)
                assertEquals(TurnDecision.ACTED, result.decision)
                assertTrue("确定性" in result.auditSummary && "释放 0 段语音" in result.auditSummary)
                val brief = assertNotNull(store.getHandoverBriefing())
                assertFalse(brief.compactedByLlm)
                assertEquals(2, brief.compactedTurnCount)
                val audible = brief.renderForChannel(ButlerInputChannel.AMBIENT_AUDIO)
                assertTrue("湖边" in audible && "车票已确认" in audible, audible)
                assertFalse(listOf("A71", "核身卡片", "QUEUED_FOR_ADULT_APPROVAL",
                    "当前全屋实时快照", "室内温度", "28.7", "当前已开启设备", "厨房射灯").any { it in audible }, audible)
                assertTrue("A71" in brief.adultAppOnlyNotes)
                assertTrue(store.listMemories(nowMs = now + 2).any { it.category == MemoryCategory.EPISODE_ARCHIVE })
            }
        }
    }

    @Test
    fun clearCommitsTheAuditBoundaryAndResetsBothWorkersWhilePreservingHouseholdData() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val backend = Backend(isLocalOnDevice = false) { error("clear must not infer") }
            var fastResets = 0
            val fast = object : FastQaExecutor by StubFastQaExecutor(emptyMap()) {
                override suspend fun resetNativeCache() { fastResets++ }
            }
            val harness = ButlerHarness(engine, backend, fastQaRouter = FastQaDecisionRouter(fast))
            val generation = harness.audioCache.currentGeneration()
            harness.audioCache.retainAudio("clip", byteArrayOf(1, 2), 1, now, generation)
            store.appendSessionTurn("old", now, 3, "旧对话", "旧答复", audioRefId = "clip")
            store.saveHandoverBriefing(HandoverBriefing(now, 1, timelineHighlights = "旧简报"))
            val room = RoomSituation("kitchen", occupancyState = "PRESENT", peopleCountEstimate = "1",
                lastVisualAtMs = now, updatedAtMs = now, residentDndUntilMs = now + 60_000,
                activitySummary = "刚聊过出差", residentDndReason = "刚聊过出差", presentPeople = listOf("林默"))
            val physical = "厨房热水壶插座(plug_kettle)正在加热"
            engine.ingestEvent(PerceptEventInput(eventTimeMs = now, roomId = "kitchen", modality = Modality.IOT_TELEMETRY,
                salience = Salience.PASSIVE, source = "test_meter", summary = "厨房功率变化",
                payload = buildJsonObject { put("device_id", "plug_kettle"); put("property", "power_w"); put("value", 850) }))
            assertEquals(AppliancePhase.RUNNING, engine.worldSummary().appliances.single { it.deviceId == "plug_kettle" }.phase)
            val outreach = ProactiveOutreachRecord("kettle", "kitchen", "已提醒林默带出差材料", now)
            val deferred = DeferredReminderOccurrence("rem", "吃药", "饭后吃药", "kitchen", now, now + 60_000)
            harness.updateLivingSituation(harness.activeHomeScopeId(), now) { state ->
                state.copy(roomSituations = mapOf("kitchen" to room), ongoingTasks = listOf("$physical，林默下周三去成都", "讨论旅行路线"),
                    conversationNotes = listOf(ConversationNote(now, summary = "旧旅行细节")),
                    recentOutreach = listOf(outreach), deferredReminders = listOf(deferred))
            }
            val confirmed = MemoryEntry("habit", MemoryTier.CONFIRMED, content = "习惯六点起床", updatedAtMs = now)
            val directive = confirmed.copy(memoryId = "rule", tier = MemoryTier.OVERRIDE_CONSTRAINT,
                sourceKind = MemorySourceKind.USER_TOLD, content = "晚上不要播报")
            store.saveMemoryEntriesAtomic(listOf(confirmed, directive))
            val reminder = ScheduledReminder(reminderId = "rem", title = "吃药", instruction = "饭后吃药",
                hour = 18, minute = 30, nextTriggerAtMs = now + 90_000, createdAtMs = now, updatedAtMs = now)
            store.saveScheduledReminder(reminder)

            val clearedEvent = async(start = CoroutineStart.UNDISPATCHED) { engine.wsEvents.filterIsInstance<WsEvent.SessionCleared>().first() }
            val boundary = harness.askButler("/clear", nowMs = now + 2)
            assertEquals(boundary.episodeId, clearedEvent.await().boundaryId)
            assertTrue(store.listSessionTurns().isEmpty())
            assertNull(store.getHandoverBriefing())
            assertEquals(boundary, store.listRecentChatEpisodes().first())
            assertEquals("session:clear", boundary.triggerEventId)
            assertEquals(listOf("session:clear"), boundary.actionsTaken)
            assertEquals("/clear", boundary.userPrompt)
            assertTrue(boundary.stepTraces.isEmpty())
            val fresh = harness.currentLivingSituation(now + 2)
            assertTrue(fresh.conversationNotes.isEmpty())
            assertEquals(room.copy(activitySummary = "", presentPeople = emptyList(), residentDndReason = null),
                fresh.roomSituations["kitchen"])
            assertEquals(listOf(physical), fresh.ongoingTasks)
            assertEquals(listOf(outreach.copy(summary = "")), fresh.recentOutreach)
            assertEquals(listOf(deferred), fresh.deferredReminders)
            assertEquals(generation + 1, harness.audioCache.currentGeneration())
            assertFalse(harness.audioCache.hasAudio("clip", now + 2))
            assertEquals(1, backend.resets)
            assertEquals(1, fastResets)
            assertTrue(store.listMemories(nowMs = now + 2).containsAll(listOf(confirmed, directive)))
            assertEquals(reminder, store.listScheduledReminders().single { it.reminderId == "rem" })
        }
    }

    @Test
    fun batchUpsertsDeletesAndFiltersTheSameSqliteRowsAndIndex() = runTest {
        MilocoStore.openInMemory().use { store ->
            val public = MemoryEntry("public", MemoryTier.CONFIRMED, content = "车票 public", updatedAtMs = now)
            val private = public.copy(memoryId = "secret", category = MemoryCategory.USER_PREFERENCE,
                subjectName = "林默", adultOnly = true, sourceNoteIds = listOf("note:1", "note:2"),
                consolidatedByDreamingAtMs = now, expiresAtMs = now + 10)
            val expired = public.copy(memoryId = "old", expiresAtMs = now)
            store.saveMemoryEntriesAtomic(listOf(public, private, expired))
            assertEquals(private, store.listMemories(nowMs = now).single { it.memoryId == "secret" })
            val hits = store.searchMemoriesFts("车票", nowMs = now)
            assertEquals(setOf("public", "secret"), hits.map { it.memoryId }.toSet())
            val secret = hits.single { it.memoryId == "secret" }
            assertEquals(private.category, secret.category)
            assertEquals(private.subjectName, secret.subjectName)
            assertTrue(secret.adultOnly)
            assertEquals(private.sourceNoteIds, secret.sourceNoteIds)
            assertEquals(now, secret.consolidatedByDreamingAtMs)
            assertEquals("public", store.searchMemoriesFts("车票", nowMs = now, includeAdultOnly = false).single().memoryId)
            assertEquals("public", store.searchMemoriesFts("车票", nowMs = now + 10).single().memoryId)
            store.saveMemoryEntriesAtomic(listOf(public.copy(content = "新关键词")), deleteIds = listOf("secret", "old"))
            assertTrue(store.searchMemoriesFts("车票", nowMs = now).isEmpty())
            assertEquals("public", store.searchMemoriesFts("新关键词", nowMs = now).single().memoryId)
        }
    }

    @Test
    fun automaticThresholdsAreStrictAndUseTheActualInputMix() = runTest {
        for (audio in listOf(false, true)) {
            MilocoStore.openInMemory().use { store ->
                val world = MilocoEngine.createWithMock(store).worldSummary()
                val limit = if (audio) 12 else 20
                suspend fun append(i: Int) = store.appendSessionTurn("turn-$i", now, 1, "住户对话: 约好周三见", "收到",
                    inputChannel = if (audio) "AMBIENT_AUDIO" else "TEXT_CHAT", audioRefId = if (audio) "clip-$i" else null)
                repeat(limit) { append(it) }
                suspend fun auto() = SessionCompactor.compactIfOverBudget(store, world, emptyList(), emptyList(), nowMs = now)
                assertNull(auto())
                append(limit)
                assertTrue(assertNotNull(auto()).compactedTurnCount > 0)
            }
        }
        MilocoStore.openInMemory().use { store ->
            val world = MilocoEngine.createWithMock(store).worldSummary()
            repeat(2) { store.appendSessionTurn("turn-$it", now, 8_000, "住户对话: 还在吗", "你好") }
            assertNull(SessionCompactor.compactIfOverBudget(store, world, emptyList(), emptyList(), nowMs = now))
            store.appendSessionTurn("edge", now, 1, "住户对话: 定好车票", "收到")
            assertNotNull(SessionCompactor.compactIfOverBudget(store, world, emptyList(), emptyList(), nowMs = now))
        }
    }

    @Test
    fun cloudBatchUsesTheTranscriptAndCriticalHeatFallsBackWithoutLookingUpAudio() = runTest {
        for (critical in listOf(false, true)) {
            MilocoStore.openInMemory().use { store ->
                val world = MilocoEngine.createWithMock(store).worldSummary()
                    .copy(thermalStage = if (critical) ThermalStage.CRITICAL else ThermalStage.NORMAL)
                val backend = Backend(isLocalOnDevice = critical) { structured }
                store.appendSessionTurn("spoken", now, 1, "现场原声", "收到", audioRefId = "held",
                    audioTranscriptHint = "蓝色笔记本", inputChannel = "AMBIENT_AUDIO")
                var lookups = 0
                val result = assertNotNull(SessionCompactor.compactNow(store, world, emptyList(), emptyList(),
                    keepTailTurns = 0, nowMs = now, llmBackend = backend, audioLookup = { lookups++; null }))
                assertEquals(!critical, result.briefing.compactedByLlm)
                assertEquals(0, lookups)
                if (critical) {
                    assertTrue(backend.requests.isEmpty())
                    assertTrue("蓝色笔记本" in result.briefing.publicSessionSummary)
                } else {
                    val request = backend.requests.single()
                    assertTrue(request.messages.all { it.audio == null })
                    assertTrue(request.messages.any { "蓝色笔记本" in it.content })
                }
            }
        }
    }

    @Test
    fun freshConversationCannotRecallAnUnconsolidatedChatArchiveThroughTools() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val backend = object : InferenceBackend {
                override val backendName = "contract"
                override val supportsVision = false
                override val isLocalOnDevice = true
                override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                    val last = request.messages.last()
                    return when {
                        request.profile == InferenceCallProfile.DREAMING_BATCH -> ChatCompletionResponse(backendName, structured)
                        last.role == ChatRole.TOOL -> ChatCompletionResponse(backendName, "查到的结果是 " + last.content)
                        else -> ChatCompletionResponse(backendName, "", listOf(
                            ChatToolCall("recall", "recall_memory", """{"ftsQuery":"成都"}"""),
                        ))
                    }
                }
            }
            val harness = ButlerHarness(engine, backend)
            store.appendSessionTurn("trip", now, 10, "住户对话: 下周去成都", "收到")
            harness.askButler("/compact 0", nowMs = now)
            harness.askButler("/clear", nowMs = now + 1)
            assertTrue(store.searchMemoriesFts("成都", nowMs = now + 2).any { it.category == MemoryCategory.EPISODE_ARCHIVE })
            val fresh = harness.askButler("上次提过的行程是什么？", nowMs = now + 2)
            val receipt = fresh.stepTraces.flatMap { it.toolCalls }.single { it.toolName == "recall_memory" }
            assertTrue("NO_MEMORY_MATCH" in receipt.resultText, receipt.resultText)
        }
    }

    @Test
    fun privateMemoryReceiptAndItsAnswerStayOnTheAppAcrossBothCompactionPaths() = runTest {
        val secret = "备用钥匙在蓝色陶罐里"
        for ((publicSemantic, privateSemantic) in listOf(false to false, true to true, true to false)) {
            MilocoStore.openInMemory().use { store ->
                val engine = MilocoEngine.createWithMock(store)
                store.saveMemoryEntry(MemoryEntry("private-key", MemoryTier.CONFIRMED, adultOnly = true,
                    content = secret, updatedAtMs = now))
                val backend = object : InferenceBackend {
                    override val backendName = "contract"
                    override val isLocalOnDevice = true
                    override val supportsVision = false
                    override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                        val last = request.messages.last()
                        return when {
                            request.profile == InferenceCallProfile.DREAMING_BATCH -> {
                                val privatePass = request.messages.any { secret in it.content }
                                val text = if (privatePass) secret else "周末去公园"
                                val succeeds = if (privatePass) privateSemantic else publicSemantic
                                ChatCompletionResponse(backendName, if (succeeds) """{"publicSessionSummary":"$text"}""" else "invalid")
                            }
                            last.role == ChatRole.TOOL -> ChatCompletionResponse(backendName, secret)
                            else -> ChatCompletionResponse(backendName, "", listOf(
                                ChatToolCall("lookup", "recall_memory", """{"ftsQuery":"备用钥匙"}"""),
                            ))
                        }
                    }
                }
                val harness = ButlerHarness(engine, backend)
                val app = harness.askButler("查一下我留的备忘", inputChannel = ButlerInputChannel.WEB_VOICE, nowMs = now)
                assertTrue(secret in app.stepTraces.flatMap { it.toolCalls }.single().resultText)
                assertTrue(secret in app.auditSummary)
                store.appendSessionTurn("public", now + 1, 10, "住户对话: 周末去公园", "记好了", inputChannel = "TEXT_CHAT")
                suspend fun ambientPrompt() = PromptAssembler.assembleContinuousSession(
                    engine.worldSummary(), store.listMemories(nowMs = now), store.getHandoverBriefing(),
                    store.listSessionTurns(), null, null, "周末做什么？", emptyList(), emptyList(), now + 2,
                    inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                ).messages.joinToString("\n") { it.content }
                assertFalse(secret in ambientPrompt())
                val command = harness.askButler("/compact 0", nowMs = now + 2)
                val brief = assertNotNull(store.getHandoverBriefing())
                assertEquals(publicSemantic || privateSemantic, brief.compactedByLlm)
                if (publicSemantic && !privateSemantic) {
                    assertTrue("LLM" in command.auditSummary && "确定性" in command.auditSummary, command.auditSummary)
                }
                assertTrue(secret in brief.adultAppOnlyNotes, brief.adultAppOnlyNotes)
                assertFalse(secret in brief.publicSessionSummary || secret in ambientPrompt())
                assertTrue("公园" in brief.publicSessionSummary)
            }
        }
    }

    @Test
    fun failedSemanticPassNeverArchivesPhysicalToolObservationsAsConversationFacts() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            store.appendSessionTurn("camera", now, 20, "住户对话: 我下周去西安，顺便看看客厅", "客厅沙发上两个人，都穿着红衣服。",
                toolExchanges = listOf(SessionToolExchange("c", "inspect_camera", "{}", "画面显示沙发上有两位穿红衣的住户。")),
                inputChannel = "TEXT_CHAT")
            store.appendSessionTurn("sensor", now, 20, "住户对话: 衣帽间有人吗？", "衣帽间无人。",
                toolExchanges = listOf(SessionToolExchange("s", "query_world_state", "{}", "衣帽间：EMPTY")),
                inputChannel = "TEXT_CHAT")
            store.appendSessionTurn("temperature", now, 10, "住户对话: 客厅几度？", "客厅二十三度。", inputChannel = "TEXT_CHAT")
            val compact = assertNotNull(SessionCompactor.compactNow(store, engine.worldSummary(),
                emptyList(), emptyList(), keepTailTurns = 0, nowMs = now))
            val durable = compact.briefing.renderForChannel(ButlerInputChannel.TEXT_CHAT) +
                store.listMemories(nowMs = now).filter { it.category == MemoryCategory.EPISODE_ARCHIVE }.joinToString { it.content }
            assertTrue("西安" in durable, durable)
            for (observation in listOf("红衣", "衣帽间无人", "二十三度", "EMPTY")) assertFalse(observation in durable, durable)
        }
    }

    @Test
    fun localCompactionHearsPrivateAudioWithoutMakingItsSpokenFactPublic() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val backend = Backend { request ->
                check(request.messages.any { it.audio != null }) { "Private spoken request must reach the local model" }
                // A small model can put private information in the wrong field.
                """{"publicSessionSummary":"周四去复诊。","publicOpenCommitments":"","adultAppOnlyNotes":"","archiveHighlights":[]}"""
            }
            val harness = ButlerHarness(engine, backend)
            assertTrue(harness.audioCache.retainAudio("private-clip", byteArrayOf(1, 2), 1, now))
            store.appendSessionTurn("private", now, 25, "住户对话: 这是我的私密交代，请听原声", "我记下了",
                inputChannel = ButlerInputChannel.WEB_VOICE.name, audioRefId = "private-clip", audioDurationMs = 1)
            harness.askButler("/compact 0", nowMs = now + 1)
            assertTrue(backend.requests.any { request -> request.egressPolicy.zeroEgress && request.messages.any { it.audio != null } })
            val brief = assertNotNull(store.getHandoverBriefing())
            assertTrue(brief.compactedByLlm)
            assertTrue("复诊" in brief.adultAppOnlyNotes, brief.adultAppOnlyNotes)
            assertFalse("复诊" in brief.renderForChannel(ButlerInputChannel.AMBIENT_AUDIO))
            assertEquals(1, backend.resets)
            assertFalse(harness.audioCache.hasAudio("private-clip", now + 1))
        }
    }

    @Test
    fun fallbackAndLegacyBriefingsIsolateNaturalChineseConfidentialPhrasing() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            store.appendSessionTurn(
                "clinic",
                now,
                20,
                "住户对话: 这件事别跟家人说，我周五去复诊",
                "好的，明白了。",
                inputChannel = ButlerInputChannel.TEXT_CHAT.name,
            )
            val outcome = assertNotNull(
                SessionCompactor.compactNow(store, engine.worldSummary(), emptyList(), emptyList(), keepTailTurns = 0, nowMs = now),
            )
            assertTrue("复诊" in outcome.briefing.adultAppOnlyNotes, outcome.briefing.adultAppOnlyNotes)
            assertFalse("复诊" in outcome.briefing.renderForChannel(ButlerInputChannel.AMBIENT_AUDIO))

            val legacy = HandoverBriefing(
                updatedAtMs = now,
                compactedThroughTurnSeq = 3,
                timelineHighlights = "保密：书房抽屉放着备用钥匙\n住户喜欢乌龙茶",
            )
            val appView = legacy.renderForChannel(ButlerInputChannel.TEXT_CHAT)
            val ambientView = legacy.renderForChannel(ButlerInputChannel.AMBIENT_AUDIO)
            assertTrue("备用钥匙" in appView && "乌龙茶" in appView, appView)
            assertFalse("备用钥匙" in ambientView, ambientView)
            assertTrue("乌龙茶" in ambientView, ambientView)
        }
    }

    @Test
    fun compact4kFormattingRetainsAllRetiredTurnsInDreamingBatch() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val backend = Backend { structured }
            val harness = ButlerHarness(engine, backend)
            for (i in 1..6) {
                store.appendSessionTurn("t$i", now + i, 15, "住户对话: 第${i}轮唯一标记_MARK_$i", "已记录$i", inputChannel = "TEXT_CHAT")
            }
            harness.askButler("/compact 0", nowMs = now + 10)
            val req = backend.requests.single()
            val formatted4k = SupervisorIsolatedInferenceClient.formatGemma4MultimodalOrderedPrompt(req, 4_096)
            for (i in 1..6) {
                assertTrue("MARK_$i" in formatted4k.formattedPrompt, "Missing turn $i in 4K compaction prompt")
            }
        }
    }

    @Test
    fun compactAcceptsStructuredArchiveHighlightObjectsAndPreservesFutureDeviceCommitments() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val backend = Backend {
                """
                {
                  "publicSessionSummary": "住户林默下周三飞成都出差。",
                  "publicOpenCommitments": ["明晚提醒我关闭客卧的空调"],
                  "adultAppOnlyNotes": "",
                  "archiveHighlights": [
                    {"time": "12-10 07:22:12", "event": "林默行程记录", "detail": "下周三需飞往成都出差"}
                  ]
                }
                """.trimIndent()
            }
            val harness = ButlerHarness(engine, backend)
            store.appendSessionTurn(
                "trip",
                now,
                20,
                "住户对话: 我叫林默，下周三飞成都出差，明晚提醒我关闭客卧的空调",
                "好的，已记下。",
                inputChannel = "TEXT_CHAT",
            )
            val result = harness.askButler("/compact 0", nowMs = now + 5)
            assertEquals(TurnDecision.ACTED, result.decision)
            assertTrue("LLM 语义压缩" in result.auditSummary, result.auditSummary)
            val briefing = assertNotNull(store.getHandoverBriefing())
            assertTrue(briefing.compactedByLlm)
            assertTrue("林默" in briefing.publicSessionSummary && "成都" in briefing.publicSessionSummary, briefing.publicSessionSummary)
            assertTrue("明晚提醒我关闭客卧的空调" in briefing.publicOpenCommitments, briefing.publicOpenCommitments)
            val archives = store.listMemories(nowMs = now + 5).filter { it.category == MemoryCategory.EPISODE_ARCHIVE }
            assertTrue(archives.any { "林默行程记录：下周三需飞往成都出差" in it.content }, archives.toString())
        }
    }
}
