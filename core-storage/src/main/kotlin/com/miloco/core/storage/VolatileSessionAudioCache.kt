package com.miloco.core.storage

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong

/** Session PCM lives only in this process. All mutations, including expiry and revocation, share one lock. */
class VolatileSessionAudioCache(
    private val maxTotalBytes: Int = 16 * 1024 * 1024,
    private val maxClips: Int = 24,
    private val ttlMs: Long = 60L * 60L * 1000L,
    private val onPurge: () -> Unit = {},
) {
    private data class Clip(
        val pcm: ByteArray,
        val retainedAtMs: Long,
        val capturedLocalOnly: Boolean = true,
    )

    private val lock = Any()
    private val generation = AtomicLong()
    private val clips = LinkedHashMap<String, Clip>()
    private var totalBytes = 0L

    init {
        require(maxTotalBytes >= 0 && maxClips >= 0 && ttlMs >= 0)
    }

    fun currentGeneration(): Long = generation.get()

    /** Serializes final persistence of a transcript with privacy revocation of its source generation. */
    internal fun runIfCurrentGeneration(expected: Long, commit: () -> Boolean): Boolean = synchronized(lock) {
        generation.get() == expected && commit()
    }

    fun retainAudio(
        audioId: String,
        pcm16LeBytes: ByteArray,
        durationMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        expectedGeneration: Long? = null,
        capturedLocalOnly: Boolean = true,
    ): Boolean = synchronized(lock) {
        if (expectedGeneration != null && generation.get() != expectedGeneration) return false
        pruneExpired(nowMs)
        if (audioId.isBlank() || durationMs < 0 || pcm16LeBytes.isEmpty() || pcm16LeBytes.size % 2 != 0 ||
            pcm16LeBytes.size > maxTotalBytes || maxClips == 0 || ttlMs == 0L
        ) return false

        removeClip(audioId)
        while (clips.size >= maxClips || totalBytes + pcm16LeBytes.size > maxTotalBytes) {
            removeClip(clips.keys.first())
        }
        clips[audioId] = Clip(pcm16LeBytes.copyOf(), nowMs, capturedLocalOnly = capturedLocalOnly)
        totalBytes += pcm16LeBytes.size
        true
    }

    fun isClipLocalOnly(audioId: String, nowMs: Long = System.currentTimeMillis()): Boolean =
        synchronized(lock) {
            pruneExpired(nowMs)
            clips[audioId]?.capturedLocalOnly ?: true
        }

    fun readAudioWavIfCloudAllowed(audioId: String, nowMs: Long = System.currentTimeMillis()): ByteArray? =
        synchronized(lock) {
            pruneExpired(nowMs)
            val clip = clips[audioId] ?: return null
            if (clip.capturedLocalOnly) return null
            pcm16kToWavBytes(clip.pcm)
        }

    fun readAudioPcm(audioId: String, nowMs: Long = System.currentTimeMillis()): ByteArray? =
        synchronized(lock) {
            pruneExpired(nowMs)
            clips[audioId]?.pcm?.copyOf()
        }

    fun readAudioWav(audioId: String, nowMs: Long = System.currentTimeMillis()): ByteArray? =
        synchronized(lock) {
            pruneExpired(nowMs)
            clips[audioId]?.let { pcm16kToWavBytes(it.pcm) }
        }

    fun hasAudio(audioId: String, nowMs: Long = System.currentTimeMillis()): Boolean =
        synchronized(lock) {
            pruneExpired(nowMs)
            audioId in clips
        }

    fun deleteAudios(ids: Collection<String>, nowMs: Long = System.currentTimeMillis()): Int = synchronized(lock) {
        pruneExpired(nowMs)
        ids.count(::removeClip)
    }

    fun purgeAll() {
        synchronized(lock) { clearLocked() }
        onPurge()
    }

    fun bumpGenerationAndPurgeAll(): Long {
        val next = synchronized(lock) {
            clearLocked()
            generation.incrementAndGet()
        }
        onPurge()
        return next
    }

    private fun removeClip(id: String): Boolean {
        val clip = clips.remove(id) ?: return false
        totalBytes -= clip.pcm.size
        return true
    }

    private fun pruneExpired(nowMs: Long) {
        val iterator = clips.values.iterator()
        while (iterator.hasNext()) {
            val clip = iterator.next()
            if (nowMs - clip.retainedAtMs >= ttlMs) {
                iterator.remove()
                totalBytes -= clip.pcm.size
            }
        }
    }

    private fun clearLocked() {
        clips.clear()
        totalBytes = 0
    }

    companion object {
        fun pcm16kToWavBytes(pcm: ByteArray): ByteArray =
            ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt(36 + pcm.size)
                put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
                putInt(16)
                putShort(1) // Linear PCM
                putShort(1) // Mono
                putInt(16_000)
                putInt(32_000)
                putShort(2)
                putShort(16)
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(pcm.size)
                put(pcm)
            }.array()
    }
}
