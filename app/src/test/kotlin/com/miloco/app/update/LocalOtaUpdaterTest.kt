package com.miloco.app.update

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalOtaUpdaterTest {
    @Test
    fun parsesManifestResolvesUrlsAndVerifiesSha256() {
        val fakeHash = "a".repeat(64)
        val raw = """
            {
              "versionCode": 9,
              "versionName": "3.3.0",
              "apkFileName": "miloco-3.3.0.apk",
              "apkUrl": "/miloco-3.3.0.apk",
              "sha256": "$fakeHash",
              "sizeBytes": 80123456,
              "changelog": "新增功能"
            }
        """.trimIndent()

        val manifest = LocalOtaUpdater.parseManifest(raw)
        assertEquals(9L, manifest.versionCode)
        assertEquals("3.3.0", manifest.versionName)
        assertTrue(LocalOtaUpdater.isUpdateAvailable(currentVersionCode = 8L, remoteVersionCode = manifest.versionCode))
        assertFalse(LocalOtaUpdater.isUpdateAvailable(currentVersionCode = 9L, remoteVersionCode = manifest.versionCode))

        assertEquals(
            "http://192.168.1.100:18390/miloco-3.3.0.apk",
            LocalOtaUpdater.resolveApkDownloadUrl("http://192.168.1.100:18390/", manifest.apkUrl),
        )
        assertEquals(
            "https://example.com/app.apk",
            LocalOtaUpdater.resolveApkDownloadUrl("http://192.168.1.100:18390", "https://example.com/app.apk"),
        )
        assertEquals(
            listOf("http://192.168.1.9:18390"),
            LocalOtaUpdater.candidateBaseUrls("192.168.1.9:18390/latest.json"),
        )
        assertEquals(
            emptyList<String>(),
            LocalOtaUpdater.candidateBaseUrls(""),
        )

        val tmp = File.createTempFile("miloco_ota_test_", ".bin")
        try {
            tmp.writeText("miloco-ota-payload")
            val digest = LocalOtaUpdater.computeFileSha256(tmp)
            assertEquals(64, digest.length)
            assertEquals(digest, LocalOtaUpdater.computeFileSha256(tmp))
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun apkArchiveMetadataVerifierBlocksForeignPackageMismatchDowngradeAndWrongSigner() {
        val signerA = setOf("b79923d173af475f6998a91b2c0a357ea57cceafbdb00efc8fd433f596e80d90")
        val signerB = setOf("00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff")

        // Valid same-package, same-signer upgrade passes
        LocalOtaUpdater.validateApkArchiveMetadata(
            expectedPackageName = "com.miloco.app",
            installedVersionCode = 8L,
            expectedManifestVersionCode = 9L,
            installedSignerSha256Set = signerA,
            archivePackageName = "com.miloco.app",
            archiveVersionCode = 9L,
            archiveSignerSha256Set = signerA,
        )

        // Foreign package rejected
        assertTrue(
            runCatching {
                LocalOtaUpdater.validateApkArchiveMetadata(
                    expectedPackageName = "com.miloco.app",
                    installedVersionCode = 8L,
                    expectedManifestVersionCode = 9L,
                    installedSignerSha256Set = signerA,
                    archivePackageName = "com.evil.spoof",
                    archiveVersionCode = 9L,
                    archiveSignerSha256Set = signerA,
                )
            }.isFailure,
        )

        // Wrong signing certificate rejected
        assertTrue(
            runCatching {
                LocalOtaUpdater.validateApkArchiveMetadata(
                    expectedPackageName = "com.miloco.app",
                    installedVersionCode = 8L,
                    expectedManifestVersionCode = 9L,
                    installedSignerSha256Set = signerA,
                    archivePackageName = "com.miloco.app",
                    archiveVersionCode = 9L,
                    archiveSignerSha256Set = signerB,
                )
            }.isFailure,
        )

        // Manifest version mismatch rejected
        assertTrue(
            runCatching {
                LocalOtaUpdater.validateApkArchiveMetadata(
                    expectedPackageName = "com.miloco.app",
                    installedVersionCode = 8L,
                    expectedManifestVersionCode = 9L,
                    installedSignerSha256Set = signerA,
                    archivePackageName = "com.miloco.app",
                    archiveVersionCode = 8L,
                    archiveSignerSha256Set = signerA,
                )
            }.isFailure,
        )

        // Downgrade rejected
        assertTrue(
            runCatching {
                LocalOtaUpdater.validateApkArchiveMetadata(
                    expectedPackageName = "com.miloco.app",
                    installedVersionCode = 8L,
                    expectedManifestVersionCode = null,
                    installedSignerSha256Set = signerA,
                    archivePackageName = "com.miloco.app",
                    archiveVersionCode = 7L,
                    archiveSignerSha256Set = signerA,
                )
            }.isFailure,
        )

        // Missing signer rejected
        assertTrue(
            runCatching {
                LocalOtaUpdater.validateApkArchiveMetadata(
                    expectedPackageName = "com.miloco.app",
                    installedVersionCode = 8L,
                    expectedManifestVersionCode = 9L,
                    installedSignerSha256Set = signerA,
                    archivePackageName = "com.miloco.app",
                    archiveVersionCode = 9L,
                    archiveSignerSha256Set = emptySet(),
                )
            }.isFailure,
        )
    }
}
