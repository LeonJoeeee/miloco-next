package com.miloco.core.server

import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.MilocoException
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.storage.MilocoStore
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString

class EncryptedSnapshotMigrationTest {
    @Test
    fun encryptedExportsWithCurrentTopologyRetainCloudFrameConsent() = runTest {
        MilocoStore.openInMemory().use { sourceStore ->
            sourceStore.setKv("egress_policy", EgressPolicy(allowKeyframeEgress = true))
            val source = MilocoEngine.createWithMock(sourceStore)
            val exported = HostSecurityManager(sourceStore).exportEncryptedSnapshotV2(
                engine = source,
                passphrase = PASSPHRASE,
                handoverDecommission = false,
            )

            MilocoStore.openInMemory().use { destinationStore ->
                val destination = MilocoEngine.createWithMock(destinationStore)
                HostSecurityManager(destinationStore).importEncryptedSnapshotV2(destination, exported, PASSPHRASE)
                assertEquals(source.worldSummary().topology, destination.worldSummary().topology)
                assertTrue(destination.worldSummary().egressPolicy.allowKeyframeEgress)
                assertTrue(destinationStore.listRecentEvents(10).isEmpty())
            }
        }
    }

    @Test
    fun encryptedLegacyBundleVerifiesOriginalPayloadBeforeDowngradingCloudFrames() = runTest {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val security = HostSecurityManager(store)
            val original = engine.exportSnapshot().payload
            val legacyPayload = MilocoStore.json.encodeToString(
                original.copy(egressPolicy = EgressPolicy(allowKeyframeEgress = true)),
            ).replaceFirst("\"audioMuted\":true", "\"privacyMasks\":$LEGACY_MASKS,\"audioMuted\":true")
            val originalChecksum = MilocoStore.sha256Hex(legacyPayload)
            val tlsIdentity = SelfSignedX509Pkcs12Generator.generateIdentity()

            val alteredBundle = encryptBundle(
                payload = legacyPayload.replace(LEGACY_MASKS, "[]"),
                checksum = originalChecksum,
                tlsIdentity = tlsIdentity,
            )
            val failure = assertFailsWith<MilocoException.InvalidSnapshot> {
                security.importEncryptedSnapshotV2(engine, alteredBundle, PASSPHRASE)
            }
            assertTrue(failure.detail.contains("SHA-256"))
            assertEquals(1L, engine.overview().homeEpoch)

            val legacyBundle = encryptBundle(legacyPayload, originalChecksum, tlsIdentity)
            security.importEncryptedSnapshotV2(engine, legacyBundle, PASSPHRASE)

            assertEquals(2L, engine.overview().homeEpoch)
            assertEquals(tlsIdentity.certFp, security.currentCertFingerprint())
            assertFalse(engine.worldSummary().egressPolicy.allowKeyframeEgress)
            assertFalse(store.getKvRaw("topology")!!.contains("privacyMasks"))
            assertTrue(store.listRecentEvents(10).single().summary.contains(original.topology.cameras.first().id))
        }
    }

    private fun encryptBundle(
        payload: String,
        checksum: String,
        tlsIdentity: PersistedTlsIdentity,
    ): EncryptedHomeSnapshotV2 {
        val tlsJson = MilocoStore.json.encodeToString(tlsIdentity)
        val plaintext = """{"snapshot":{"schemaVersion":1,"exportedAtMs":1,"checksumSha256":"$checksum","payload":$payload},"tlsIdentity":$tlsJson,"companionSessions":[]}"""
        val random = SecureRandom()
        val salt = ByteArray(16).also(random::nextBytes)
        val iv = ByteArray(12).also(random::nextBytes)
        val keySpec = PBEKeySpec(PASSPHRASE.toCharArray(), salt, EncryptedHomeSnapshotV2.PBKDF2_ITERATIONS, 256)
        val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(keySpec)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key.encoded, "AES"), GCMParameterSpec(128, iv))
        val encoded = Base64.getEncoder()
        return EncryptedHomeSnapshotV2(
            saltBase64 = encoded.encodeToString(salt),
            ivBase64 = encoded.encodeToString(iv),
            ciphertextBase64 = encoded.encodeToString(cipher.doFinal(plaintext.encodeToByteArray())),
            exportedAtMs = 1,
        )
    }

    private companion object {
        const val PASSPHRASE = "test-migration-passphrase"
        const val LEGACY_MASKS = """[{"label":"旧遮罩","rect":[0.82,0.15,0.18,0.65]}]"""
    }
}
