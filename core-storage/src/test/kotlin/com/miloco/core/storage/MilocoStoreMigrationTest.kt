package com.miloco.core.storage

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.HouseMode
import com.miloco.core.domain.HouseholdRoster
import com.miloco.core.domain.MilocoException
import com.miloco.core.domain.Modality
import com.miloco.core.domain.SpatialTopology
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString

class MilocoStoreMigrationTest {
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
