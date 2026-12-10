package com.miloco.core.harness

import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.ChatRole
import com.miloco.core.domain.ChatToolCall
import com.miloco.core.domain.ConversationNote
import com.miloco.core.domain.KV_LAST_DREAMING_REPORT
import com.miloco.core.domain.InferenceCallProfile
import com.miloco.core.domain.DecisionRoute
import com.miloco.core.domain.HouseholdMemberProfile
import com.miloco.core.domain.HouseholdProfile
import com.miloco.core.domain.HouseMode
import com.miloco.core.domain.OverrideRecord
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.LivingSituationState
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.MemoryCategory
import com.miloco.core.domain.MemoryEntry
import com.miloco.core.domain.MemorySourceKind
import com.miloco.core.domain.MemoryTier
import com.miloco.core.domain.TurnDecision
import com.miloco.core.fusion.AcousticSegment
import com.miloco.core.fusion.AcousticTriggerKind
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.storage.MilocoStore
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal fun shanghaiMs(local: String): Long =
    LocalDateTime.parse(local).atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli()

internal val dreamingNow = shanghaiMs("2026-12-09T03:30:00")

internal suspend fun seedDreamingHome(store: MilocoStore): List<MemoryEntry> {
    store.setKv(ButlerHarness.KV_HOUSEHOLD_PROFILE, HouseholdProfile(
        members = listOf(HouseholdMemberProfile(id = "lin", name = "林默")),
    ))
    fun note(id: String, day: String, text: String, category: MemoryCategory, room: String? = null) =
        MemoryEntry(id, MemoryTier.WORKING, content = text, category = category, subjectName = "林默",
            roomId = room, updatedAtMs = shanghaiMs("${day}T20:30:00"))
    val rows = listOf(
        note("w1", "2026-12-06", "林默每晚睡前习惯把卧室灯光调暗并关空调", MemoryCategory.ROOM_HABIT, "bedroom"),
        note("w2", "2026-12-07", "晚上睡觉前林默都会调低卧室灯亮度、关闭空调", MemoryCategory.ROOM_HABIT, "bedroom").copy(adultOnly = true),
        note("w3", "2026-12-08", "睡前林默喜欢卧室暗灯且不开空调", MemoryCategory.ROOM_HABIT, "bedroom"),
        note("trip", "2026-12-08", "林默说明天下午要飞去三亚开会", MemoryCategory.HOUSEHOLD_SCHEDULE),
        note("tea", "2026-12-08", "林默现在胃不好，已经戒掉咖啡改喝热红茶了", MemoryCategory.USER_PREFERENCE),
        MemoryEntry("coffee", MemoryTier.CONFIRMED, content = "林默喜欢在客厅喝美式咖啡", subjectName = "林默",
            category = MemoryCategory.USER_PREFERENCE, updatedAtMs = shanghaiMs("2026-11-30T12:00:00")),
        MemoryEntry("override", MemoryTier.OVERRIDE_CONSTRAINT, MemorySourceKind.OVERRIDE_DERIVED,
            content = "睡眠模式严禁自动开卧室主灯", updatedAtMs = shanghaiMs("2026-11-02T01:00:00")),
        MemoryEntry("told", MemoryTier.CONFIRMED, MemorySourceKind.USER_TOLD,
            content = "猫砂盆每天晚上八点必须保持通电", updatedAtMs = shanghaiMs("2026-11-04T01:00:00")),
    )
    store.saveMemoryEntriesAtomic(rows)
    return rows
}

class SliceCMemoryAndDreamingTest {
    private val now = dreamingNow

    private fun backend(responder: suspend (ChatCompletionRequest) -> ChatCompletionResponse) = object : InferenceBackend {
        override val backendName = "fixture"
        override val isLocalOnDevice = true
        override val supportsVision = false
        override suspend fun complete(request: ChatCompletionRequest) = responder(request)
    }

    @Test
    fun silentObservationWritesOnlyValuableSummariesToBothStores() = runTest {
        val summary = "林默习惯喝温水"
        val inputs = listOf(
            """{"category":"USER_PREFERENCE","subjectName":"林默","summary":"$summary","ttlDays":45,"discard":false}""" to summary,
            "家人决定周末去露营" to "家人决定周末去露营",
            """{"category":"TRANSIENT","summary":"聊了几句","discard":false}""" to null,
            """{"category":"GENERAL","summary":"不用记下来","discard":true}""" to null,
            "谢谢！" to null,
            "家人在闲聊，没有值得记录的信息。" to null,
            "" to null,
        )
        for ((raw, expected) in inputs) {
            MilocoStore.openInMemory().use { store ->
                val engine = MilocoEngine.createWithMock(store)
                val router = FastQaDecisionRouter(StubFastQaExecutor(routineProbabilities(0.06f, 0.01f, 0.94f), raw))
                val harness = ButlerHarness(engine, backend { error("Unexpected chat inference") }, fastQaRouter = router)
                // Non-audio observation triggers p_memorize -> SILENT_MEMORIZE in single-wave FastQA.
                engine.ingestEvent(
                    com.miloco.core.domain.PerceptEventInput(
                        eventTimeMs = now,
                        roomId = "study",
                        modality = com.miloco.core.domain.Modality.VISION,
                        salience = com.miloco.core.domain.Salience.URGENT,
                        source = "cam_study",
                        summary = "书房桌上新增保温杯与露营清单",
                    ),
                )
                val t = now + 500
                val trace = assertNotNull(harness.processFastQaCycle(nowMs = t))
                assertEquals(DecisionRoute.SILENT_MEMORIZE, trace.route)
                val rows = store.listMemories(MemoryTier.WORKING, t)
                val notes = harness.currentLivingSituation(t).conversationNotes
                assertEquals(listOfNotNull(expected), rows.map { it.content }, raw)
                assertEquals(listOfNotNull(expected), notes.map { it.summary }, raw)
                assertEquals(expected, trace.recordedNote)
                if (expected != null) {
                    val entry = rows.single()
                    assertTrue(entry.adultOnly)
                    assertEquals(listOf("2026-12-09"), entry.distinctDays)
                    val structured = expected == summary
                    assertEquals(if (structured) MemoryCategory.USER_PREFERENCE else MemoryCategory.GENERAL, entry.category)
                    assertEquals(if (structured) "林默" else null, entry.subjectName)
                    assertEquals(t + (if (structured) 30 else 14) * 86_400_000L, entry.expiresAtMs)
                }
            }
        }
    }

    @Test
    fun appPrivateContextAndNotesStayAfterTheSharedPrefix() = runTest {
        MilocoStore.openInMemory().use { store ->
            val world = MilocoEngine.createWithMock(store).worldSummary()
            val privateFact = "暖手袋藏在雕花箱子"
            val workingFact = "周五取定制鞋"
            val archive = "封存的旧聊天"
            val note = "聊了本周的检查结果"
            val publicRows = (1..23).map { n -> MemoryEntry("habit-${n.toString().padStart(2, '0')}", MemoryTier.CONFIRMED,
                content = "公开偏好第${n}条", category = MemoryCategory.USER_PREFERENCE, subjectName = "林默", updatedAtMs = now) }
            val privateRows = listOf(
                MemoryEntry("p", MemoryTier.CONFIRMED, content = privateFact, adultOnly = true, updatedAtMs = now),
                MemoryEntry("w", MemoryTier.WORKING, content = workingFact, adultOnly = true, roomId = "study", updatedAtMs = now),
                MemoryEntry("a", MemoryTier.WORKING, content = archive, category = MemoryCategory.EPISODE_ARCHIVE, adultOnly = true, updatedAtMs = now),
            )
            val board = LivingSituationState(conversationNotes = listOf(ConversationNote(now, summary = note)))
            fun prompt(role: MemberRole, channel: ButlerInputChannel) = PromptAssembler.assembleContinuousSession(
                world, publicRows + privateRows, null, emptyList(), null, null, "有什么备忘？", emptyList(), emptyList(),
                now, livingSituation = board, callerRole = role, inputChannel = channel, sourceRoomId = "study",
            )
            val app = prompt(MemberRole.ADMIN, ButlerInputChannel.TEXT_CHAT)
            val ambient = prompt(MemberRole.MEMBER, ButlerInputChannel.AMBIENT_AUDIO)
            assertEquals(app.systemPrefixHash, ambient.systemPrefixHash)
            assertEquals(app.messages.take(app.persistentPrefixEndMessageIndex + 1), ambient.messages.take(ambient.persistentPrefixEndMessageIndex + 1))
            assertEquals(20, Regex("公开偏好第").findAll(app.systemPromptText).count())
            assertTrue("[成员偏好·林默]" in app.systemPromptText)
            for (role in MemberRole.entries) for (channel in listOf(ButlerInputChannel.TEXT_CHAT, ButlerInputChannel.AMBIENT_AUDIO)) {
                val p = prompt(role, channel)
                val allowed = role.canApproveIrreversible && channel == ButlerInputChannel.TEXT_CHAT
                for (secret in listOf(privateFact, workingFact, note)) {
                    assertEquals(allowed, secret in p.currentTurnUserDelta, "$role $channel $secret")
                    assertFalse(secret in p.systemPromptText || secret in p.persistedTurnUserDelta)
                }
                assertFalse(p.messages.any { archive in it.content })
            }
        }
    }

    @Test
    fun recallToolAndSlashCommandEnforceRoleAndChannelAtExecution() = runTest {
        for (role in MemberRole.entries) for (channel in listOf(ButlerInputChannel.TEXT_CHAT, ButlerInputChannel.AMBIENT_AUDIO)) {
            MilocoStore.openInMemory().use { store ->
                val engine = MilocoEngine.createWithMock(store)
                val secret = "保险柜在阁楼"
                store.saveMemoryEntry(MemoryEntry("hidden", MemoryTier.CONFIRMED, content = secret, adultOnly = true, updatedAtMs = now))
                val harness = ButlerHarness(engine, backend { req ->
                    if (req.messages.last().role == ChatRole.TOOL) ChatCompletionResponse("fixture", "查询结束")
                    else ChatCompletionResponse("fixture", "", listOf(ChatToolCall("q", "recall_memory", """{"ftsQuery":"保险柜"}""")))
                })
                val turn = harness.askButler("查一下保险柜", role, nowMs = now, inputChannel = channel, sourceRoomId = "study")
                val result = turn.stepTraces.flatMap { it.toolCalls }.first { it.toolName == "recall_memory" }.resultText
                if (role.canApproveIrreversible && !channel.isAmbientAudio) assertTrue(secret in result)
                else assertEquals("NO_MEMORY_MATCH", result, "$role $channel")
                for (cmd in listOf("/dreaming", "/整理记忆", "/做梦")) {
                    val slash = harness.askButler(cmd, role, nowMs = now, inputChannel = channel)
                    if (role == MemberRole.ADMIN && !channel.isAmbientAudio) {
                        assertEquals(TurnDecision.ACTED, slash.decision)
                        assertTrue("整理" in slash.auditSummary && "确定性" in slash.auditSummary)
                    } else {
                        assertEquals(listOf("RBAC_DENIED:slash:/dreaming"), slash.actionsTaken)
                    }
                }
            }
        }
    }

    @Test
    fun consolidatesAcrossShanghaiDatesAndRejectsUnsupportedModelEdits() = runTest {
        MilocoStore.openInMemory().use { store ->
            val baseline = seedDreamingHome(store)
            val archive = MemoryEntry("archive", MemoryTier.WORKING, content = "归档时提到三亚行程",
                category = MemoryCategory.EPISODE_ARCHIVE, adultOnly = true, updatedAtMs = now - 10_000)
            val expired = archive.copy(memoryId = "expired", expiresAtMs = now)
            val transient = archive.copy(memoryId = "idle", category = MemoryCategory.GENERAL, content = "普通寒暄")
            store.saveMemoryEntriesAtomic(listOf(archive, expired, transient))
            var calls = 0
            val model = backend { request ->
                calls++
                assertEquals(InferenceCallProfile.DREAMING_BATCH, request.profile)
                assertEquals(-1, request.persistentPrefixEndMessageIndex)
                assertTrue(request.tools.isEmpty())
                val prompt = request.messages.joinToString { it.content }
                assertTrue(listOf("2026-12-09", "2026-12-08", "林默", "archive", "EPISODE_ARCHIVE", "override", "told").all { it in prompt })
                ChatCompletionResponse("fixture", """
                    ```json
                    {"consolidations":[
                      {"targetMemoryId":null,"sourceIds":["w1","w2","w3"],"category":"ROOM_HABIT","roomId":"bedroom","subjectName":"林默","content":"林默睡前调暗卧室灯并关闭空调"},
                      {"sourceIds":["trip","archive"],"category":"HOUSEHOLD_SCHEDULE","content":"林默2026-12-09下午前往三亚开会","expiresOnDate":"2026-12-09"},
                      {"sourceIds":["tea"],"category":"USER_PREFERENCE","subjectName":"林默","content":"林默已戒咖啡，改喝热红茶","supersedesIds":["coffee","override","told"]},
                      {"targetMemoryId":"told","sourceIds":["override"],"content":"覆盖免疫条目"}
                    ],"discardIds":["idle","override","told"],"profileSuggestions":[
                      {"memberName":"林默","suggestedTrait":"偏好柔和的入睡照明","evidenceSummary":"三晚都有观察","sourceMemoryIds":["w1","w2","w3"]},
                      {"memberName":"林默","suggestedTrait":"仅一天的线索","evidenceSummary":"一次","sourceMemoryIds":["tea","tea"]},
                      {"memberName":"虚构成员","suggestedTrait":"编造的线索","evidenceSummary":"无","sourceMemoryIds":["w1","w2"]}
                    ],"narrative":"整理了卧室习惯与行程。"}
                    ```
                """.trimIndent())
            }
            val job = DreamingJob(store, EpistemicMemoryManager(store), model)
            val report = job.runConsolidationNow(now, "MANUAL_API")
            assertTrue(report.ran && report.usedLlm)
            assertEquals(7, report.consumedWorkingCount)
            assertEquals(3, report.mergedCount)
            assertEquals(1, report.prunedExpiredCount)
            val after = store.listMemories(nowMs = now)
            val habit = after.single { it.tier == MemoryTier.CONFIRMED && it.category == MemoryCategory.ROOM_HABIT }
            assertEquals(listOf("2026-12-06", "2026-12-07", "2026-12-08"), habit.distinctDays)
            assertEquals(setOf("w1", "w2", "w3"), habit.sourceNoteIds.toSet())
            assertTrue(habit.adultOnly)
            assertEquals(listOf(habit.memoryId), report.promotedConfirmedIds)
            val trip = after.single { it.tier == MemoryTier.CANDIDATE && it.category == MemoryCategory.HOUSEHOLD_SCHEDULE }
            assertEquals(shanghaiMs("2026-12-11T00:00:00"), trip.expiresAtMs)
            assertTrue("2026-12-09" in trip.content && trip.adultOnly)
            assertEquals(setOf("coffee"), report.demotedOrSupersededIds.toSet())
            assertFalse(after.any { it.memoryId in setOf("idle", "expired", "coffee") })
            assertTrue(store.searchMemoriesFts("美式咖啡", nowMs = now).isEmpty())
            baseline.takeLast(2).forEach { assertEquals(it, after.single { row -> row.memoryId == it.memoryId }) }
            assertTrue(after.filter { it.tier == MemoryTier.WORKING }.all { it.consolidatedByDreamingAtMs == now })
            val suggestion = report.profileSuggestions.single()
            assertEquals("lin", suggestion.memberId)
            assertEquals(3, suggestion.distinctDays)
            assertEquals("PENDING", suggestion.status)
            assertEquals(report, store.getKv<DreamingReport>(KV_LAST_DREAMING_REPORT))
            assertNotNull(report.storageMaintenance)
            val second = DreamingJob(store, EpistemicMemoryManager(store), model).runConsolidationNow(now + 60_000)
            assertFalse(second.usedLlm)
            assertEquals(0, second.consumedWorkingCount)
            assertEquals(0, second.mergedCount)
            assertTrue(second.promotedConfirmedIds.isEmpty())
            assertEquals(report.profileSuggestions, second.profileSuggestions)
            assertEquals(after, store.listMemories(nowMs = now + 60_000))
            assertEquals(1, calls)
        }
    }

    @Test
    fun candidateParaphrasesAndLaterIdenticalFactAccumulateOnlyTheirOwnDays() = runTest {
        MilocoStore.openInMemory().use { store ->
            val habit = "睡前会关闭客厅加湿器"
            val first = MemoryEntry("first", MemoryTier.CANDIDATE, content = habit, category = MemoryCategory.ROOM_HABIT,
                roomId = "lounge", updatedAtMs = shanghaiMs("2026-12-06T22:20:00"))
            store.saveMemoryEntriesAtomic(listOf(first, first.copy(memoryId = "second", content = "临睡前把加湿器关了",
                adultOnly = true, updatedAtMs = shanghaiMs("2026-12-07T21:30:00"))))
            var runs = 0
            val job = DreamingJob(store, EpistemicMemoryManager(store), backend {
                val ids = if (++runs == 1) """["first","second"]""" else """["third"]"""
                ChatCompletionResponse("fixture", """{"consolidations":[{"sourceIds":$ids,"category":"ROOM_HABIT","roomId":"lounge","content":"$habit"}]}""")
            })
            assertTrue(job.runConsolidationNow(now).promotedConfirmedIds.isEmpty())
            val candidate = store.listMemories(MemoryTier.CANDIDATE, now).single()
            assertTrue(candidate.adultOnly)
            store.saveMemoryEntry(first.copy(memoryId = "third", tier = MemoryTier.WORKING, updatedAtMs = now + 1))
            val next = job.runConsolidationNow(now + 2)
            assertEquals(listOf(candidate.memoryId), next.promotedConfirmedIds)
            val confirmed = store.listMemories(MemoryTier.CONFIRMED, now + 2).single()
            assertEquals(3, confirmed.distinctDays.size)
            assertTrue(confirmed.adultOnly)
            assertFalse(job.runConsolidationNow(now + 3).usedLlm)
            assertEquals(2, runs)
        }
    }

    @Test
    fun malformedBatchPreservesWorkingEvidenceAndStillPromotesByVoteRate() = runTest {
        MilocoStore.openInMemory().use { store ->
            val primary = MemoryEntry("candidate", MemoryTier.CANDIDATE, content = "每晚调暗灯光",
                distinctDays = listOf("2026-12-05", "2026-12-06", "2026-12-07"), supportCount = 17,
                contradictCount = 2, updatedAtMs = now)
            store.saveMemoryEntriesAtomic(listOf(primary, primary.copy(memoryId = "high", contradictCount = 3),
                primary.copy(memoryId = "duplicate", distinctDays = listOf("2026-12-05", "2026-12-05", "", "2026-02-30")),
                MemoryEntry("raw", MemoryTier.WORKING, content = "明天下午去理发", updatedAtMs = now)))
            val job = DreamingJob(store, EpistemicMemoryManager(store), backend { ChatCompletionResponse("bad", "{truncated") })
            val report = job.runConsolidationNow(now)
            assertEquals(listOf("candidate"), report.promotedConfirmedIds)
            assertFalse(report.usedLlm)
            assertEquals(0, report.consumedWorkingCount)
            assertNull(store.listMemories(MemoryTier.WORKING, now).single().consolidatedByDreamingAtMs)
            assertEquals(setOf("high", "duplicate"), store.listMemories(MemoryTier.CANDIDATE, now).map { it.memoryId }.toSet())
        }
    }

    @Test
    fun concurrentDreamsSkipAndSnapshotImportInvalidatesAnInflightBatch() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val snapshot = engine.exportSnapshot(nowMs = now)
            seedDreamingHome(store)
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val job = DreamingJob(store, EpistemicMemoryManager(store), backend {
                started.complete(Unit)
                finish.await()
                ChatCompletionResponse("slow", """{"discardIds":["w1"],"narrative":"旧家庭的整理报告"}""")
            })
            val first = async { job.runConsolidationNow(now) }
            started.await()
            assertEquals("记忆整理（Dreaming）正在进行中，请稍候。", job.runConsolidationNow(now, "MANUAL_API").skipReason)
            store.setKv(KV_LAST_DREAMING_REPORT, DreamingReport(ran = true, summaryNarrative = "旧家"))
            engine.importSnapshot(snapshot, nowMs = now + 1)
            finish.complete(Unit)
            assertFalse(first.await().ran)
            assertNull(store.getKvRaw(KV_LAST_DREAMING_REPORT))
            assertFalse(store.listMemories(nowMs = now).any { it.memoryId.startsWith("w") })
        }
    }

    @Test
    fun supersededVotesNeverSupportTheOppositeHabitAndOwnerEditsWinDuringInference() = runTest {
        MilocoStore.openInMemory().use { store ->
            val old = MemoryEntry("old", MemoryTier.CANDIDATE, content = "曾经偏好咖啡", category = MemoryCategory.USER_PREFERENCE,
                distinctDays = listOf("2026-12-02", "2026-12-03", "2026-12-04"), supportCount = 3, adultOnly = true, updatedAtMs = now - 200_000)
            val fresh = old.copy(memoryId = "tea", tier = MemoryTier.WORKING, content = "如今只喝红茶", distinctDays = emptyList(), supportCount = 1, adultOnly = false)
            val other = old.copy(memoryId = "owner-edit", content = "候选偏好")
            store.saveMemoryEntriesAtomic(listOf(old, fresh, other))
            val backend = backend {
                store.updateMemoryEntry("owner-edit", now) { it!!.copy(sourceKind = MemorySourceKind.USER_TOLD, content = "住户刚确认的交代") }
                ChatCompletionResponse("fixture", """
                    {"consolidations":[{"sourceIds":["old","tea"],"supersedesIds":["old","owner-edit"],"content":"错误裁决"},
                      {"sourceIds":["old","tea"],"supersedesIds":["old"],"content":"如今只喝红茶","category":"USER_PREFERENCE"}]}
                """.trimIndent())
            }
            val report = DreamingJob(store, EpistemicMemoryManager(store), backend).runConsolidationNow(now)
            val rows = store.listMemories(nowMs = now)
            val replacement = rows.single { it.memoryId != "tea" && it.content == "如今只喝红茶" }
            assertEquals(MemoryTier.CANDIDATE, replacement.tier)
            assertTrue(replacement.adultOnly)
            assertEquals(1, replacement.distinctDays.size)
            assertEquals(listOf("old"), report.demotedOrSupersededIds)
            assertTrue(rows.none { it.content == "错误裁决" })
            assertEquals("住户刚确认的交代", rows.single { it.memoryId == "owner-edit" }.content)
        }
    }

    @Test
    fun reviewedTwoDayPreferenceCanSuggestAProfileAndRelativeDateUsesItsUtterance() = runTest {
        MilocoStore.openInMemory().use { store ->
            store.setKv(ButlerHarness.KV_HOUSEHOLD_PROFILE, HouseholdProfile(members = listOf(HouseholdMemberProfile("lin", "林默"))))
            store.saveMemoryEntry(MemoryEntry("tea", MemoryTier.CANDIDATE, content = "林默喜欢不加糖的红茶", subjectName = "林默",
                category = MemoryCategory.USER_PREFERENCE, distinctDays = listOf("2026-12-06", "2026-12-08"), updatedAtMs = now))
            var calls = 0
            val job = DreamingJob(store, EpistemicMemoryManager(store), backend {
                val output = when (++calls) {
                    1 -> """{"profileSuggestions":[{"memberName":"林默","suggestedTrait":"喝茶不加糖","evidenceSummary":"两天均选择无糖","sourceMemoryIds":["tea"]}]}"""
                    else -> """{"consolidations":[{"sourceIds":["schedule","diary"],"category":"HOUSEHOLD_SCHEDULE","content":"明天下午开会"}]}"""
                }
                ChatCompletionResponse("fixture", output)
            })
            val first = job.runConsolidationNow(now)
            val suggestion = first.profileSuggestions.single()
            assertEquals(2, suggestion.distinctDays)
            assertFalse(job.runConsolidationNow(now + 10).usedLlm)
            assertEquals("ACCEPTED", job.resolveSuggestion(suggestion.suggestionId, "ACCEPT")?.profileSuggestions?.single()?.status)
            job.resolveSuggestion(suggestion.suggestionId, "ACCEPT")
            assertEquals(listOf("喝茶不加糖"), store.getKv<HouseholdProfile>(ButlerHarness.KV_HOUSEHOLD_PROFILE)!!.members.single().preferences)
            store.saveMemoryEntriesAtomic(listOf(
                MemoryEntry("schedule", MemoryTier.WORKING, content = "明天下午开会", updatedAtMs = shanghaiMs("2026-12-08T10:00:00")),
                MemoryEntry("diary", MemoryTier.WORKING, content = "还有开会安排", category = MemoryCategory.EPISODE_ARCHIVE, updatedAtMs = now),
            ))
            job.runConsolidationNow(now + 20)
            val fact = store.listMemories(MemoryTier.CANDIDATE, now + 20).single { "schedule" in it.sourceNoteIds }
            assertTrue("2026-12-09" in fact.content)
            assertEquals(shanghaiMs("2026-12-11T00:00:00"), fact.expiresAtMs)
            assertEquals(2, calls)
        }
    }

    @Test
    fun upgradeRetainsPrivateCaptureAndRepeatedOverrideSyncIsIdempotent() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val legacy = MemoryEntry("mem_silent_ab123456", MemoryTier.WORKING,
                content = "[环境静默感知] 周末要去看展", updatedAtMs = now)
            store.saveMemoryEntry(legacy)
            val snapshot = engine.exportSnapshot(nowMs = now)
            engine.importSnapshot(snapshot, nowMs = now)
            assertTrue(store.listMemories(nowMs = now).single { it.memoryId == legacy.memoryId }.adultOnly)
            assertTrue(store.searchMemoriesFts("看展", nowMs = now, includeAdultOnly = false).isEmpty())
            for (i in 1..2) store.saveOverride(OverrideRecord(id = "over-$i", deviceId = "lamp", roomId = "study", property = "on",
                butlerValue = JsonPrimitive(true), residentValue = JsonPrimitive(false), originatingEpisodeId = "ep-$i",
                houseMode = HouseMode.HOME, detectedAtMs = now - 1000 + i, cooldownUntilMs = now + 1000))
            val job = DreamingJob(store, EpistemicMemoryManager(store))
            job.runConsolidationNow(now)
            val rule = store.listMemories(MemoryTier.OVERRIDE_CONSTRAINT, now).single()
            val edited = rule.copy(adultOnly = true, content = "住户补充的人工接管说明")
            store.saveMemoryEntry(edited)
            job.runConsolidationNow(now + 3600)
            assertEquals(edited, store.listMemories(MemoryTier.OVERRIDE_CONSTRAINT, now + 3600).single())
        }
    }

    @Test
    fun reviewedContextStillGetsItsOwnTurnInALaterCandidatePage() = runTest {
        MilocoStore.openInMemory().use { store ->
            val rows = (1..12).map {
                MemoryEntry("observation-$it", MemoryTier.CANDIDATE, content = "客厅观察 $it",
                    category = MemoryCategory.ROOM_HABIT, roomId = "lounge", updatedAtMs = now - it)
            }
            store.saveMemoryEntriesAtomic(rows)
            val reviewed = mutableListOf<String>()
            val job = DreamingJob(store, EpistemicMemoryManager(store), backend { request ->
                val ids = request.messages.last().content.lines().single { it.startsWith("本批待审 ID ") }.substringAfter("本批待审 ID ")
                reviewed += MilocoStore.json.decodeFromString<List<String>>(ids)
                ChatCompletionResponse("fixture", """{"consolidations":[],"narrative":"各条观察尚待跨日证据。"}""")
            })
            assertTrue(job.runConsolidationNow(now).usedLlm)
            assertEquals(rows.map { it.memoryId }.sorted(), reviewed.sorted())
            assertFalse(job.runConsolidationNow(now + 10).usedLlm)
        }
    }

    @Test
    fun multipleNativeSizedPagesMergeUsingPriorPagesAndCommitOnce() = runTest {
        MilocoStore.openInMemory().use { store ->
            val notes = (1..14).map { i ->
                MemoryEntry("obs-$i", MemoryTier.WORKING, content = "每天睡前卧室灯光调暗，观察 $i",
                    category = MemoryCategory.ROOM_HABIT, roomId = "bedroom", updatedAtMs = now - i * 86_400_000L)
            }
            store.saveMemoryEntriesAtomic(notes)
            var calls = 0
            val job = DreamingJob(store, EpistemicMemoryManager(store), backend { req ->
                calls++
                assertTrue(store.listMemories(nowMs = now).all { it.tier == MemoryTier.WORKING && it.consolidatedByDreamingAtMs == null })
                val records = req.messages.last().content.lineSequence().filter { it.startsWith("{") }
                    .map { MilocoStore.json.parseToJsonElement(it).jsonObject }.toList()
                val ids = records.map { it.getValue("memoryId").jsonPrimitive.content }
                val source = ids.filter { it.startsWith("obs-") }
                assertTrue(source.size in 1..8)
                val target = ids.singleOrNull { it.startsWith("dream_") }
                ChatCompletionResponse("fixture", """{"consolidations":[{"targetMemoryId":${MilocoStore.json.encodeToString(target)},"sourceIds":${MilocoStore.json.encodeToString(source)},"category":"ROOM_HABIT","content":"睡前调暗灯光"}]}""")
            })
            val report = job.runConsolidationNow(now)
            assertTrue(calls > 1)
            assertEquals(notes.size, report.consumedWorkingCount)
            val target = store.listMemories(MemoryTier.CONFIRMED, now).single()
            assertEquals(notes.size, target.distinctDays.size)
            assertEquals(notes.map { it.memoryId }.toSet(), target.sourceNoteIds.toSet())
            assertFalse(job.runConsolidationNow(now + 1).usedLlm)
        }
    }

    @Test
    fun privateAppAnswersAndParaphrasedMemoryWritesNeverBecomeSharedHistory() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val secret = "纪念册放在松木匣里"
            store.saveMemoryEntry(MemoryEntry("private", MemoryTier.CONFIRMED, content = secret, adultOnly = true, updatedAtMs = now))
            store.saveMemoryEntry(MemoryEntry("retired-source", MemoryTier.WORKING, content = "更早的皮质相册被收起",
                consolidatedByDreamingAtMs = now, updatedAtMs = now))
            val harness = ButlerHarness(engine, backend { req ->
                val last = req.messages.last()
                when {
                    last.role == ChatRole.TOOL -> ChatCompletionResponse("fixture", secret)
                    "早先的相册" in last.content -> ChatCompletionResponse("fixture", "", listOf(ChatToolCall("q", "recall_memory", """{"ftsQuery":"皮质相册"}""")))
                    else -> ChatCompletionResponse("fixture", "", listOf(ChatToolCall("m", "propose_memory_candidate", """{"fact":"照片集保存在木盒中"}""")))
                }
            })
            val app = harness.askButler("相册放在哪里？", nowMs = now)
            assertTrue(secret in app.auditSummary)
            assertTrue(store.listMemories(MemoryTier.CANDIDATE, now).single().adultOnly)
            val history = store.listSessionTurns()
            val prompt = PromptAssembler.assembleContinuousSession(engine.worldSummary(), store.listMemories(nowMs = now),
                null, history, null, null, "刚才聊了什么？", emptyList(), emptyList(), now,
                callerRole = MemberRole.MEMBER, inputChannel = ButlerInputChannel.AMBIENT_AUDIO)
            assertTrue(prompt.messages.none { secret in it.content || "照片集" in it.content })
            val recall = harness.askButler("早先的相册在哪里？", nowMs = now + 1)
            assertEquals("NO_MEMORY_MATCH", recall.stepTraces.flatMap { it.toolCalls }.single { it.toolName == "recall_memory" }.resultText)
        }
    }

    @Test
    fun explicitTravelDatePinDirectivePublicVisibilityAndUnbackedClaimGuard() = runTest {
        assertTrue(ButlerHarness.isUnbackedActionClaim("您好，林默。我已收到您的信息。下周三您要去成都出差，我为您开启客厅主灯。"))
        MilocoStore.openInMemory().use { store ->
            // 1. Explicit ISO date in source utterance must NOT be overwritten by "今天"
            store.setKv(
                ButlerHarness.KV_HOUSEHOLD_PROFILE,
                HouseholdProfile(members = listOf(HouseholdMemberProfile(id = "lin", name = "林默"))),
            )
            store.saveMemoryEntry(
                MemoryEntry(
                    memoryId = "flight",
                    tier = MemoryTier.WORKING,
                    category = MemoryCategory.HOUSEHOLD_SCHEDULE,
                    subjectName = "林默",
                    content = "今天订好了 2026-12-20 去三亚的机票",
                    updatedAtMs = shanghaiMs("2026-12-08T18:00:00"),
                ),
            )
            val job = DreamingJob(store, EpistemicMemoryManager(store), backend {
                ChatCompletionResponse(
                    "fixture",
                    """{"consolidations":[{"sourceIds":["flight"],"category":"HOUSEHOLD_SCHEDULE","subjectName":"林默","content":"林默2026-12-20飞往三亚","expiresOnDate":"2026-12-20"}]}""",
                )
            })
            val report = job.runConsolidationNow(now)
            assertTrue(report.ran && report.usedLlm)
            val schedule = store.listMemories(MemoryTier.CANDIDATE, now).single()
            assertTrue("2026-12-20" in schedule.content, schedule.content)
            assertEquals(shanghaiMs("2026-12-22T00:00:00"), schedule.expiresAtMs)

            // 2. Public pin_directive stays visible to ambient voice even when unrelated private memories exist
            val engine = MilocoEngine.createWithMock(store)
            store.saveMemoryEntry(MemoryEntry("priv_only", MemoryTier.CONFIRMED, content = "私密偏好", adultOnly = true, updatedAtMs = now))
            val harness = ButlerHarness(engine, backend { req ->
                if (req.messages.last().role == ChatRole.TOOL) ChatCompletionResponse("fixture", "已记下这条家规。")
                else ChatCompletionResponse("fixture", "", listOf(ChatToolCall("p1", "pin_directive", """{"note":"晚上十点后不要主动语音打扰"}""")))
            })
            harness.askButler("记住一条家规：晚上十点后不要主动语音打扰", MemberRole.ADMIN, nowMs = now)
            val pinned = store.listMemories(nowMs = now).single { "晚上十点后不要主动语音打扰" in it.content }
            assertFalse(pinned.adultOnly, "Public household directive must stay visible to ambient voice")
        }
    }
}
