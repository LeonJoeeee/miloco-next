package com.miloco.core.storage

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.miloco.core.domain.AppliancePhase
import com.miloco.core.domain.ApplianceState
import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.ConversationNote
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.EpisodeRecord
import com.miloco.core.domain.EpisodeState
import com.miloco.core.domain.HandoverBriefing
import com.miloco.core.domain.HouseMode
import com.miloco.core.domain.HouseholdRoster
import com.miloco.core.domain.LivingSituationState
import com.miloco.core.domain.MemoryCategory
import com.miloco.core.domain.MemoryEntry
import com.miloco.core.domain.MemoryTier
import com.miloco.core.domain.MilocoException
import com.miloco.core.domain.Modality
import com.miloco.core.domain.ProactiveOutreachRecord
import com.miloco.core.domain.RoomSituation
import com.miloco.core.domain.SpatialTopology
import com.miloco.core.domain.TurnDecision
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString

class MilocoStoreMigrationTest {
    @Test
    fun memoryColumnsBackfillLegacyJsonAndFilterExpiredSearchResultsAcrossReopens() = runTest {
        val dir = createTempDirectory("miloco-legacy-memories").toFile()
        val db = dir.resolve("miloco.db")
        try {
            BundledSQLiteDriver().open(db.path).use { conn ->
                conn.execSQL("""
                    CREATE TABLE memories (memory_id TEXT PRIMARY KEY, tier TEXT NOT NULL, room_id TEXT,
                        content TEXT NOT NULL, updated_at_ms INTEGER NOT NULL, entry_json TEXT)
                """.trimIndent())
                conn.execSQL("""
                    CREATE VIRTUAL TABLE memories_fts USING fts5(
                        memory_id UNINDEXED, tier UNINDEXED, room_id, raw_content UNINDEXED, indexed_tokens)
                """.trimIndent())
                conn.execSQL("""
                    INSERT INTO memories VALUES
                        ('legacy', 'CONFIRMED', NULL, 'legacy public', 1, NULL),
                        ('expiring', 'WORKING', 'study', 'legacy note', 2,
                        '{"memoryId":"expiring","tier":"WORKING","roomId":"study","content":"legacy note","updatedAtMs":2,"expiresAtMs":100}'),
                        ('diary_7_200', 'WORKING', NULL, '阶段家庭情景归档 (#1..#7): archiveword', 3, NULL),
                        ('diary_8_201', 'WORKING', NULL, 'archiveword 普通工作记忆', 4, NULL)
                """.trimIndent())
                conn.execSQL("INSERT INTO memories_fts SELECT memory_id, tier, room_id, content, content FROM memories")
            }
            MilocoStore.openFile(db).use { store ->
                val beforeExpiry = store.listMemories(nowMs = 99)
                assertEquals(setOf("legacy", "expiring", "diary_7_200", "diary_8_201"), beforeExpiry.map { it.memoryId }.toSet())
                val archive = beforeExpiry.single { it.memoryId == "diary_7_200" }
                assertEquals(MemoryCategory.EPISODE_ARCHIVE, archive.category)
                assertTrue(archive.adultOnly)
                assertEquals("diary_8_201", store.searchMemoriesFts("archiveword", nowMs = 99, includeEpisodeArchives = false).single().memoryId)
                assertEquals("diary_8_201", store.searchMemoriesFts("archiveword", nowMs = 99, includeAdultOnly = false).single().memoryId)
                assertEquals(100L, beforeExpiry.first { it.memoryId == "expiring" }.expiresAtMs)
                assertEquals(setOf("legacy"), store.searchMemoriesFts("legacy", nowMs = 100).map { it.memoryId }.toSet())
                val legacy = store.listMemories(nowMs = 100).single { it.memoryId == "legacy" }
                assertEquals(MemoryCategory.GENERAL, legacy.category)
                assertFalse(legacy.adultOnly)
                assertTrue(legacy.sourceNoteIds.isEmpty())
                store.saveMemoryEntry(legacy.copy(
                    category = MemoryCategory.ROOM_HABIT,
                    subjectName = "住户甲",
                    adultOnly = true,
                    sourceNoteIds = listOf("first", "note with \"quotes\""),
                    consolidatedByDreamingAtMs = 101,
                ))
            }
            MilocoStore.openFile(db).use { reopened ->
                assertTrue(reopened.searchMemoriesFts("legacy", nowMs = 101, includeAdultOnly = false).isEmpty())
                val hit = reopened.searchMemoriesFts("legacy", nowMs = 101).single()
                assertEquals(MemoryCategory.ROOM_HABIT, hit.category)
                assertEquals("住户甲", hit.subjectName)
                assertTrue(hit.adultOnly)
                assertEquals(listOf("first", "note with \"quotes\""), hit.sourceNoteIds)
                assertEquals(101L, hit.consolidatedByDreamingAtMs)
                assertEquals(1, reopened.pruneExpiredMemories(101))
                assertEquals(0, reopened.pruneExpiredMemories(101))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun failedBatchAndCompactionRollBackMemoriesIndexBriefingAndTurns() = runTest {
        val dir = createTempDirectory("miloco-memory-rollback").toFile()
        val db = dir.resolve("miloco.db")
        try {
            MilocoStore.openFile(db).use { store ->
                val old = MemoryEntry("old", MemoryTier.CONFIRMED, content = "original", updatedAtMs = 1)
                store.saveMemoryEntry(old)
                val previous = HandoverBriefing(1, 0, timelineHighlights = "交班事项")
                store.saveHandoverBriefing(previous)
                val turn = store.appendSessionTurn("one", 2, 8, "住户对话", "回复")
                val briefing = HandoverBriefing(3, turn.turnSeq, publicSessionSummary = "新对话", compactedTurnCount = 1)
                val archive = MemoryEntry("archive", MemoryTier.WORKING, content = "archived", updatedAtMs = 3,
                    category = MemoryCategory.EPISODE_ARCHIVE, adultOnly = true)
                BundledSQLiteDriver().open(db.path).use { conn ->
                    conn.execSQL("""
                        CREATE TRIGGER reject_last_memory BEFORE INSERT ON memories WHEN NEW.memory_id = 'reject'
                        BEGIN SELECT RAISE(ABORT, 'injected batch failure'); END
                    """.trimIndent())
                    conn.execSQL("""
                        CREATE TRIGGER reject_retirement BEFORE DELETE ON session_turns
                        BEGIN SELECT RAISE(ABORT, 'injected retirement failure'); END
                    """.trimIndent())
                }
                val batchFailure = assertFails {
                    store.saveMemoryEntriesAtomic(listOf(archive, archive.copy(memoryId = "reject")), listOf("old"))
                }
                assertTrue(batchFailure is androidx.sqlite.SQLiteException, "actual=$batchFailure")
                val batchMsg = batchFailure.message.orEmpty()
                if (batchMsg.trim() != "Error code:") {
                    assertTrue(batchMsg.contains("injected batch failure"), "actual=$batchFailure")
                }
                assertEquals(listOf(old), store.listMemories())
                assertEquals("old", store.searchMemoriesFts("original").single().memoryId)
                assertTrue(store.searchMemoriesFts("archived").isEmpty())
                val compactFailure = assertFails { store.commitSessionCompaction(briefing, archive, listOf(turn)) }
                assertTrue(compactFailure is androidx.sqlite.SQLiteException, "actual=$compactFailure")
                val compactMsg = compactFailure.message.orEmpty()
                if (compactMsg.trim() != "Error code:") {
                    assertTrue(compactMsg.contains("injected retirement failure"), "actual=$compactFailure")
                }
                assertEquals(listOf(old), store.listMemories())
                assertTrue(store.searchMemoriesFts("archived").isEmpty())
                assertEquals(previous, store.getHandoverBriefing())
                assertEquals(listOf(turn), store.listSessionTurns())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun clearRollsBackSituationAndHistoryWhenAuditBoundaryCannotBeWritten() = runTest {
        val dir = createTempDirectory("miloco-clear-rollback").toFile()
        val db = dir.resolve("miloco.db")
        try {
            MilocoStore.openFile(db).use { store ->
                val activity = "住户下周有一个私人约会"
                val room = RoomSituation("study", presentPeople = listOf("对话中的名字"), activitySummary = activity,
                    occupancyState = "PRESENT", updatedAtMs = 5, residentDndUntilMs = 120, residentDndReason = "名字和日期都保密")
                val state = LivingSituationState(
                    roomSituations = mapOf(room.roomId to room),
                    conversationNotes = listOf(ConversationNote(5, summary = activity)),
                    ongoingTasks = listOf("旅行备忘：微蒸烤[oven_10]运行中，腔温65°C，林默下周三去成都", "购买烤箱的报销已完成"),
                    recentOutreach = listOf(ProactiveOutreachRecord("office", room.roomId, "林默下周三去成都", 5)),
                )
                val publicRoom = state.renderForPrompt(6, includePrivateConversations = false)
                assertTrue("PRESENT" in publicRoom && "免打扰" in publicRoom)
                assertFalse(activity in publicRoom || "对话中的名字" in publicRoom || "报销" in publicRoom)
                val key = "living_situation_state_v1_home"
                val turn = store.appendSessionTurn("old", 5, 4, activity, "知道了")
                val briefing = HandoverBriefing(4, 0, timelineHighlights = "之前聊过的约定")
                val boundary = EpisodeRecord("clear", state = EpisodeState.CLOSED, decision = TurnDecision.ACTED,
                    auditSummary = "已开启全新对话", createdAtMs = 10, updatedAtMs = 10,
                    userPrompt = "/clear", triggerEventId = "session:clear", actionsTaken = listOf("session:clear"))
                store.setKv(key, state)
                store.saveHandoverBriefing(briefing)
                BundledSQLiteDriver().open(db.path).use { conn ->
                    conn.execSQL("""
                        CREATE TRIGGER reject_clear BEFORE INSERT ON episodes WHEN NEW.episode_id = 'clear'
                        BEGIN SELECT RAISE(ABORT, 'injected boundary failure'); END
                    """.trimIndent())
                    val failure = assertFails { store.clearLiveSessionContext(key, boundary, 10) }
                    assertTrue(failure is androidx.sqlite.SQLiteException, "actual=$failure")
                    val clearMsg = failure.message.orEmpty()
                    if (clearMsg.trim() != "Error code:") {
                        assertTrue(clearMsg.contains("injected boundary failure"), "actual=$failure")
                    }
                    assertEquals(state, store.getKv<LivingSituationState>(key))
                    assertEquals(listOf(turn), store.listSessionTurns())
                    assertEquals(briefing, store.getHandoverBriefing())
                    assertTrue(store.listRecentChatEpisodes().isEmpty())
                    conn.execSQL("DROP TRIGGER reject_clear")
                }
                assertEquals(1, store.clearLiveSessionContext(key, boundary, 10))
                assertEquals(listOf(boundary), store.listRecentChatEpisodes())
                val cleared = store.getKv<LivingSituationState>(key)!!
                assertEquals(listOf("微蒸烤[oven_10]运行中，腔温65°C"), cleared.ongoingTasks)
                assertEquals(listOf(ProactiveOutreachRecord("office", room.roomId, "", 5)), cleared.recentOutreach)
                val clearedRoom = cleared.roomSituations.getValue("study")
                assertEquals(120L, clearedRoom.residentDndUntilMs)
                assertEquals("PRESENT", clearedRoom.occupancyState)
                assertNull(clearedRoom.residentDndReason)
                assertTrue(clearedRoom.presentPeople.isEmpty())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun clearKeepsOnlyTheHardwarePortionOfAnApplianceTask() {
        val kettle = ApplianceState("plug_kettle", "kitchen", AppliancePhase.RUNNING, 850.0, 8, deviceName = "厨房热水壶插座")
        val physical = "厨房热水壶插座(plug_kettle)正在加热"
        val state = LivingSituationState(ongoingTasks = listOf("林默说：$physical，林默下周三去成都"))
        val clean = state.clearEphemeralChatContext(9, listOf(kettle))
        assertEquals(listOf(physical), clean.ongoingTasks)
        assertFalse("林默" in clean.renderForPrompt(9))
        assertFalse("成都" in clean.renderForPrompt(9))
        assertEquals(clean, clean.clearEphemeralChatContext(9, listOf(kettle)))
    }

    @Test
    fun legacyOpenCommitmentsHideOldCompilerSnapshotsButRetainTasksAndTimeline() {
        val briefing = HandoverBriefing(
            10, 3,
            unclosedStatesSummary = """
                - 在场房间: 书房(study) 有人 (距上次动作 0m)
                - 仍在开启中的设备: 客厅主灯(light_living)
                - 活跃人工接管退让: light_living.on (住户已接管)
                - 当前无悬而未决的开启家电或挂起任务，全屋模式=HOME
                - 未完结挂起待办 [w]: 留意快递
            """.trimIndent(),
            timelineHighlights = "历史谈过客厅主灯开启",
        )
        for (channel in listOf(ButlerInputChannel.TEXT_CHAT, ButlerInputChannel.AMBIENT_AUDIO)) {
            val visible = briefing.renderForChannel(channel)
            assertTrue("留意快递" in visible && "历史谈过客厅主灯开启" in visible)
            assertFalse("仍在开启" in visible || "在场房间" in visible || "活跃人工接管" in visible || "全屋模式" in visible)
        }
    }

    @Test
    fun revokedAudioGenerationRejectsCompactionWithoutWritingArchiveBriefingOrTurns() = runTest {
        MilocoStore.openInMemory().use { store ->
            val cache = VolatileSessionAudioCache()
            val generation = cache.currentGeneration()
            val turn = store.appendSessionTurn("voice", 4, 10, "语音", "", audioRefId = "clip")
            val old = HandoverBriefing(3, 0, timelineHighlights = "已有摘要")
            val compacted = HandoverBriefing(5, turn.turnSeq, publicSessionSummary = "正在撤销", compactedTurnCount = 1)
            val note = MemoryEntry("note", MemoryTier.WORKING, content = "revoked", updatedAtMs = 5)
            store.saveHandoverBriefing(old)
            cache.bumpGenerationAndPurgeAll()
            assertFalse(store.commitSessionCompaction(compacted, note, listOf(turn), cache, generation))
            assertEquals(old, store.getHandoverBriefing())
            assertEquals(listOf(turn), store.listSessionTurns())
            assertTrue(store.listMemories().isEmpty())
            assertTrue(store.searchMemoriesFts("revoked").isEmpty())
            assertTrue(store.commitSessionCompaction(compacted, note, listOf(turn), cache, cache.currentGeneration()))
            assertEquals(compacted, store.getHandoverBriefing())
            assertEquals(listOf(note), store.listMemories())
            assertTrue(store.listSessionTurns().isEmpty())
        }
    }

    @Test
    fun staleCompactionCannotRepopulateAClearedSession() = runTest {
        MilocoStore.openInMemory().use { store ->
            val retired = store.appendSessionTurn("before", 1, 3, "旧对话", "答复")
            val briefing = HandoverBriefing(3, retired.turnSeq, publicSessionSummary = "旧对话", compactedTurnCount = 1)
            val note = MemoryEntry("old", MemoryTier.WORKING, content = "previous", updatedAtMs = 3)
            store.clearLiveSessionContext()
            val fresh = store.appendSessionTurn("after", 2, 3, "新对话", "答复")
            assertFalse(store.commitSessionCompaction(briefing, note, listOf(retired)))
            assertNull(store.getHandoverBriefing())
            assertTrue(store.listMemories().isEmpty())
            assertTrue(store.searchMemoriesFts("previous").isEmpty())
            assertEquals(listOf(fresh), store.listSessionTurns())
        }
    }

    @Test
    fun signedLegacyBackupWithMaskRelinquishesCloudFrameConsentOnImport() = runTest {
        val verified = MilocoStore.decodeVerifiedSnapshot(legacySnapshot(MASKS))
        MilocoStore.verifySnapshot(verified.snapshot)
        assertEquals(listOf("legacy_cam"), verified.legacyMaskedCameraIds)
        assertFalse(verified.snapshot.payload.egressPolicy.allowKeyframeEgress)

        MilocoStore.openInMemory().use { store ->
            store.commitSnapshotImport(
                payload = verified.snapshot.payload,
                newHomeEpoch = 2,
                legacyMaskedCameraIds = verified.legacyMaskedCameraIds,
            )
            assertFalse(store.getKv<EgressPolicy>("egress_policy")!!.allowKeyframeEgress)
            assertTrue(store.getKv<EgressPolicy>("egress_policy")!!.allowTextStateEgress)
            assertFalse(store.getKvRaw("topology")!!.contains("privacyMasks"))
            val audit = store.listRecentEvents(10).single()
            assertEquals(Modality.SYSTEM, audit.modality)
            assertTrue(audit.summary.contains("legacy_cam"))
        }
    }

    @Test
    fun signedBackupsWithEmptyOrAbsentMasksRetainCloudFrameConsentAndDisabledMasksStillRevoke() = runTest {
        val retainBackups = listOf(legacySnapshot("[]"), legacySnapshot(null))
        for (raw in retainBackups) {
            val verified = MilocoStore.decodeVerifiedSnapshot(raw)
            assertTrue(verified.legacyMaskedCameraIds.isEmpty())
            MilocoStore.openInMemory().use { store ->
                store.commitSnapshotImport(payload = verified.snapshot.payload, newHomeEpoch = 2)
                assertTrue(store.getKv<EgressPolicy>("egress_policy")!!.allowKeyframeEgress)
                assertTrue(store.listRecentEvents(10).isEmpty())
            }
        }
        val disabledMasked = MilocoStore.decodeVerifiedSnapshot(legacySnapshot(MASKS, enabled = false))
        assertEquals(listOf("legacy_cam"), disabledMasked.legacyMaskedCameraIds)
        assertFalse(disabledMasked.snapshot.payload.egressPolicy.allowKeyframeEgress)
    }

    @Test
    fun snapshotChecksumCoversRetiredFieldsBeforeTypedDecoding() {
        val insertedMaskField = legacySnapshot(null).replace("\"enabled\":true", "\"privacyMasks\":[],\"enabled\":true")
        val removedMask = legacySnapshot(MASKS).replace(MASKS, "[]")
        assertFailsWith<MilocoException.InvalidSnapshot> { MilocoStore.decodeVerifiedSnapshot(insertedMaskField) }
        assertFailsWith<MilocoException.InvalidSnapshot> { MilocoStore.decodeVerifiedSnapshot(removedMask) }
    }

    @Test
    fun sqliteUpgradeRevokesCloudFrameConsentOnceAndPersistsTheNewTopology() = runTest {
        val dir = createTempDirectory("miloco-legacy-camera-test").toFile()
        val db = dir.resolve("miloco.db")
        try {
            MilocoStore.openFile(db).use { store ->
                store.setKvRaw("topology", legacyTopology(MASKS))
                store.setKv("egress_policy", EgressPolicy(allowKeyframeEgress = true))
            }
            MilocoStore.openFile(db).use { store ->
                val (topology, policy) = store.loadTopologyAndEgressPolicy()
                assertEquals("legacy_cam", topology?.cameras?.single()?.id)
                assertEquals(false, policy?.allowKeyframeEgress)
                assertFalse(store.getKvRaw("topology")!!.contains("privacyMasks"))
            }
            MilocoStore.openFile(db).use { store ->
                assertEquals(false, store.loadTopologyAndEgressPolicy().second?.allowKeyframeEgress)
                assertEquals("camera_governance", store.listRecentEvents(10).single().source)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun sqliteUpgradePreservesTurnsCreatedBeforeChannelMetadataExisted() = runTest {
        val dir = createTempDirectory("miloco-legacy-turns-test").toFile()
        val db = dir.resolve("miloco.db")
        try {
            BundledSQLiteDriver().open(db.path).use { conn ->
                conn.execSQL(
                    """
                    CREATE TABLE session_turns (
                        turn_seq INTEGER PRIMARY KEY AUTOINCREMENT,
                        episode_id TEXT NOT NULL, created_at_ms INTEGER NOT NULL, est_tokens INTEGER NOT NULL,
                        user_delta_text TEXT NOT NULL, assistant_summary_text TEXT NOT NULL
                    );
                    """.trimIndent(),
                )
                conn.execSQL("INSERT INTO session_turns VALUES (1, 'old', 1, 3, '住户对话: 你好', '你好');")
            }
            MilocoStore.openFile(db).use { store ->
                val oldTurn = store.listSessionTurns().single()
                assertEquals("住户对话: 你好", oldTurn.userDeltaText)
                assertNull(oldTurn.inputChannel)
                assertNull(oldTurn.sourceRoomId)
                assertNull(oldTurn.audioRefId)
                assertEquals(0L, oldTurn.audioDurationMs)
                assertNull(oldTurn.audioTranscriptHint)
                val newTurn = store.appendSessionTurn(
                    episodeId = "new",
                    createdAtMs = 2,
                    estimatedTokens = 3,
                    userDeltaText = "住户对话: 还开着吗",
                    assistantSummaryText = "开着",
                    inputChannel = "AMBIENT_AUDIO",
                    sourceRoomId = "legacy_room",
                    audioRefId = "aud_test",
                    audioDurationMs = 2_400L,
                    audioTranscriptHint = "还开着吗",
                )
                assertEquals("AMBIENT_AUDIO", newTurn.inputChannel)
                assertEquals("legacy_room", newTurn.sourceRoomId)
                assertEquals(listOf(oldTurn, newTurn), store.listSessionTurns())
            }
            MilocoStore.openFile(db).use { store ->
                val newTurn = store.listSessionTurns().last()
                assertEquals("aud_test", newTurn.audioRefId)
                assertEquals(2_400L, newTurn.audioDurationMs)
                assertEquals("还开着吗", newTurn.audioTranscriptHint)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun legacySnapshot(masks: String?, enabled: Boolean = true): String {
        val topology = legacyTopology(masks, enabled)
        val payload = HomeSnapshotPayload(
            sourceHostInstanceId = "legacy_host",
            topology = MilocoStore.json.decodeFromString<SpatialTopology>(topology),
            roster = HouseholdRoster.defaultDemo(),
            houseMode = HouseMode.HOME,
            egressPolicy = EgressPolicy(zeroEgress = false, allowTextStateEgress = true, allowKeyframeEgress = true),
            devices = emptyList(),
        )
        val encoded = MilocoStore.json.encodeToString(payload)
        val withLegacyCamera = encoded.replace(MilocoStore.json.encodeToString(payload.topology), topology)
        return """{"schemaVersion":1,"exportedAtMs":2,"checksumSha256":"${MilocoStore.sha256Hex(withLegacyCamera)}","payload":$withLegacyCamera}"""
    }

    private fun legacyTopology(masks: String?, enabled: Boolean = true): String {
        val maskField = masks?.let { """"privacyMasks":$it,""" }.orEmpty()
        return """{"homeId":"legacy_home","homeName":"旧家","rooms":[{"id":"legacy_room","name":"客厅","adjacentRooms":[]}],"cameras":[{"id":"legacy_cam","name":"旧摄像头","primaryRoom":"legacy_room","visibleRooms":["legacy_room"],"linkedDeviceIds":[],$maskField"audioMuted":true,"enabled":$enabled,"perceptionPrompt":""}]}"""
    }

    private companion object {
        const val MASKS = """[{"label":"曾涂黑的区域","rect":[0.82,0.15,0.18,0.65]}]"""
    }
}
