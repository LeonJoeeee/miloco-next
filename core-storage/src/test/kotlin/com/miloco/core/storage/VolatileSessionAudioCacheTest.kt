package com.miloco.core.storage

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VolatileSessionAudioCacheTest {
    @Test
    fun oldestRecordIsEvictedAtEitherCapAndReadingDoesNotRefreshTtl() {
        val cache = VolatileSessionAudioCache(maxTotalBytes = 8, maxClips = 2, ttlMs = 10)
        val pair = byteArrayOf(1, 2)
        assertTrue(cache.retainAudio("a", pair, 1, 10))
        assertTrue(cache.retainAudio("b", pair, 1, 11))
        assertTrue(cache.hasAudio("a", 12))
        assertTrue(cache.retainAudio("c", pair, 1, 13))
        assertNull(cache.readAudioPcm("a", 13))
        assertTrue(cache.retainAudio("large", ByteArray(8), 1, 14))
        assertNull(cache.readAudioPcm("b", 14))
        assertNull(cache.readAudioWav("c", 14))
        assertTrue(cache.hasAudio("large", 23))
        assertFalse(cache.hasAudio("large", 24))
    }

    @Test
    fun replacementsRespectByteBudgetAndOversizeInputPreservesExistingClip() {
        val cache = VolatileSessionAudioCache(maxTotalBytes = 6)
        assertTrue(cache.retainAudio("a", ByteArray(4), 1))
        assertTrue(cache.retainAudio("a", ByteArray(2), 1))
        assertTrue(cache.retainAudio("b", ByteArray(4), 1))
        assertFalse(cache.retainAudio("a", ByteArray(8), 1))
        assertEquals(2, cache.readAudioPcm("a")?.size)
        assertEquals(4, cache.readAudioPcm("b")?.size)
    }

    @Test
    fun wavDescribesExactPcmAndNeitherInputNorReadResultsAliasCacheStorage() {
        val cache = VolatileSessionAudioCache()
        val samples = byteArrayOf(0, -128, -1, 127)
        val expected = samples.copyOf()
        assertTrue(cache.retainAudio("clip", samples, 1))
        samples.fill(0)
        assertNotNull(cache.readAudioPcm("clip")).fill(42)
        val wav = assertNotNull(cache.readAudioWav("clip"))
        val header = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        fun ascii(at: Int) = String(wav, at, 4, Charsets.US_ASCII)
        assertEquals("RIFF", ascii(0))
        assertEquals(wav.size - 8, header.getInt(4))
        assertEquals("WAVE", ascii(8))
        assertEquals("fmt ", ascii(12))
        assertEquals(16, header.getInt(16))
        assertEquals(1, header.getShort(20).toInt())
        assertEquals(1, header.getShort(22).toInt())
        assertEquals(16_000, header.getInt(24))
        assertEquals(32_000, header.getInt(28))
        assertEquals(2, header.getShort(32).toInt())
        assertEquals(16, header.getShort(34).toInt())
        assertEquals("data", ascii(36))
        assertEquals(expected.size, header.getInt(40))
        assertContentEquals(expected, wav.copyOfRange(44, wav.size))
    }

    @Test
    fun revokedCaptureCannotRepopulateEvenAfterFreshCaptureHasArrived() {
        val cache = VolatileSessionAudioCache()
        val bytes = byteArrayOf(1, 2)
        val before = cache.currentGeneration()
        assertTrue(cache.retainAudio("old", bytes, 1, expectedGeneration = before))
        val after = cache.bumpGenerationAndPurgeAll()
        assertEquals(before + 1, after)
        assertEquals(after, cache.currentGeneration())
        assertTrue(cache.retainAudio("fresh", bytes, 1, expectedGeneration = after))
        assertFalse(cache.retainAudio("late", bytes, 1, expectedGeneration = before))
        assertNull(cache.readAudioPcm("old"))
        assertNull(cache.readAudioWav("late"))
        assertTrue(cache.hasAudio("fresh"))
    }

    @Test
    fun deleteAndPurgeFreeCapacityAndTolerateMissingIds() {
        val cache = VolatileSessionAudioCache(maxClips = 2)
        val bytes = byteArrayOf(1, 2)
        cache.retainAudio("a", bytes, 1)
        cache.retainAudio("b", bytes, 1)
        cache.deleteAudios(listOf("missing", "a", "a"))
        assertFalse(cache.hasAudio("a"))
        assertTrue(cache.hasAudio("b"))
        cache.purgeAll()
        assertNull(cache.readAudioWav("b"))
        assertTrue(cache.retainAudio("b", bytes, 1))
    }
}
