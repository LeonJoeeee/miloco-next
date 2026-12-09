package com.miloco.core.storage

import com.miloco.core.domain.MediaRef
import java.io.File
import java.util.Collections

/**
 * Bounded disk LRU cache (default 50MB) for already privacy-masked high-value keyframes
 * (`ACTED` / `ESCALATED` / `AWAITING_APPROVAL` / `WATCHING` episodes & `SAFETY_ALERT`s).
 *
 * Security & flash-wear invariants:
 * - Zero-diff frames NEVER touch this cache (they stay purely in `MaskedFrameRingBuffer` RAM).
 * - Refuses any `MediaRef` with `privacyMasked == false` (hard privacy gate).
 * - Tracks an atomic per-camera + global purge generation under `lock` so concurrent mask updates
 *   or snapshot imports atomically reject stale in-flight writes (zero TOCTOU reappearance).
 * - Updates file mtime on reads (true LRU) and persists a bounded `.evicted_keys.txt` ledger
 *   so HTTP `410 Gone` survives host restarts cleanly.
 */
class MaskedKeyframeDiskCache(
    private val rootDir: File,
    val maxQuotaBytes: Long = 50L * 1024L * 1024L,
) {
    private val lock = Any()
    private val evictedLedgerFile = File(rootDir, ".evicted_keys.txt")
    private var generationCounter: Long = 0L
    private var globalPurgeGeneration: Long = 0L
    private val cameraPurgeGenerations = HashMap<String, Long>()
    private val evictedKeys: MutableSet<String> = Collections.newSetFromMap(
        object : LinkedHashMap<String, Boolean>(256, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
                size > MAX_EVICTED_KEYS
        },
    )

    init {
        rootDir.mkdirs()
        loadEvictedLedgerLocked()
    }

    /**
     * Captures the current monotonic purge generation for `cameraId`.
     * Pass this value as `expectedGeneration` to [retainMaskedKeyframe] so any concurrent
     * `purgeCamera` or `purgeAll` atomically rejects stale pre-mask frame writes.
     */
    fun currentCameraGeneration(cameraId: String): Long {
        val safeCam = sanitizeSegment(cameraId)
        synchronized(lock) {
            return currentGenerationLocked(safeCam)
        }
    }

    /**
     * Retains a privacy-masked JPEG on disk. Returns `null` without writing when
     * `expectedGeneration` is supplied and no longer matches the camera's current purge generation.
     */
    fun retainMaskedKeyframe(
        mediaRef: MediaRef,
        maskedJpegBytes: ByteArray,
        expectedGeneration: Long? = null,
    ): File? {
        require(mediaRef.privacyMasked) {
            "Privacy gate violation: refused to persist unmasked frame '${mediaRef.frameId}' on disk"
        }
        require(maskedJpegBytes.isNotEmpty()) { "Refused to persist empty keyframe" }
        val safeCam = sanitizeSegment(mediaRef.cameraId)
        val safeFrame = sanitizeSegment(mediaRef.frameId)
        synchronized(lock) {
            if (expectedGeneration != null && currentGenerationLocked(safeCam) != expectedGeneration) {
                return null
            }
            val camDir = File(rootDir, safeCam).apply { mkdirs() }
            val target = File(camDir, "$safeFrame.jpg")
            val tmp = File(camDir, "$safeFrame.jpg.tmp")
            tmp.writeBytes(maskedJpegBytes)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            target.setLastModified(mediaRef.capturedAtMs.coerceAtLeast(1L))
            val removedFromEvicted = evictedKeys.remove(frameKey(safeCam, safeFrame))
            val evictedAny = evictToQuotaLocked(protectFile = target)
            if (removedFromEvicted || evictedAny) {
                persistEvictedLedgerLocked()
            }
            return target
        }
    }

    fun readMaskedKeyframe(cameraId: String, frameId: String, nowMs: Long = System.currentTimeMillis()): ByteArray? {
        val safeCam = sanitizeSegment(cameraId)
        val safeFrame = sanitizeSegment(frameId)
        synchronized(lock) {
            val file = File(File(rootDir, safeCam), "$safeFrame.jpg")
            if (!file.isFile) return null
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
            // True LRU: refresh mtime on access so frequently reviewed diary frames stay retained longer
            val bumped = maxOf(file.lastModified() + 1_000L, nowMs)
            runCatching { file.setLastModified(bumped) }
            return bytes
        }
    }

    fun wasEvictedByQuota(cameraId: String, frameId: String): Boolean {
        val key = frameKey(sanitizeSegment(cameraId), sanitizeSegment(frameId))
        synchronized(lock) {
            return key in evictedKeys
        }
    }

    fun purgeCamera(cameraId: String) {
        val safeCam = sanitizeSegment(cameraId)
        synchronized(lock) {
            generationCounter += 1L
            cameraPurgeGenerations[safeCam] = generationCounter
            val camDir = File(rootDir, safeCam)
            var dirty = false
            if (camDir.isDirectory) {
                camDir.listFiles()?.forEach { f ->
                    if (f.name.endsWith(".jpg")) {
                        evictedKeys.add(frameKey(safeCam, f.name.removeSuffix(".jpg")))
                        dirty = true
                    }
                    f.delete()
                }
                camDir.delete()
            }
            if (dirty) persistEvictedLedgerLocked()
        }
    }

    /**
     * Atomically invalidates and deletes ALL retained frames across ALL cameras (e.g. on whole-home
     * snapshot import where stricter privacy masks may replace existing camera definitions).
     */
    fun purgeAll() {
        synchronized(lock) {
            generationCounter += 1L
            globalPurgeGeneration = generationCounter
            var dirty = false
            if (rootDir.isDirectory) {
                rootDir.listFiles()?.forEach { sub ->
                    if (sub.isDirectory) {
                        val safeCam = sub.name
                        sub.listFiles()?.forEach { f ->
                            if (f.name.endsWith(".jpg")) {
                                evictedKeys.add(frameKey(safeCam, f.name.removeSuffix(".jpg")))
                                dirty = true
                            }
                            f.delete()
                        }
                        sub.delete()
                    }
                }
            }
            if (dirty) persistEvictedLedgerLocked()
        }
    }

    fun totalUsageBytes(): Long = synchronized(lock) {
        listAllJpegFilesLocked().sumOf { it.length() }
    }

    fun retainedFrameCount(): Int = synchronized(lock) {
        listAllJpegFilesLocked().size
    }

    private fun currentGenerationLocked(safeCam: String): Long =
        maxOf(globalPurgeGeneration, cameraPurgeGenerations[safeCam] ?: 0L)

    private fun evictToQuotaLocked(protectFile: File?): Boolean {
        val files = listAllJpegFilesLocked().sortedBy { it.lastModified() }
        var total = files.sumOf { it.length() }
        if (total <= maxQuotaBytes) return false
        var evictedAny = false
        for (f in files) {
            if (total <= maxQuotaBytes) break
            if (protectFile != null && f.absolutePath == protectFile.absolutePath) continue
            val len = f.length()
            val camName = f.parentFile?.name.orEmpty()
            val frmName = f.name.removeSuffix(".jpg")
            if (f.delete()) {
                total -= len
                evictedKeys.add(frameKey(camName, frmName))
                evictedAny = true
            }
        }
        return evictedAny
    }

    private fun loadEvictedLedgerLocked() {
        if (!evictedLedgerFile.isFile) return
        runCatching {
            evictedLedgerFile.readLines().forEach { line ->
                val clean = line.trim()
                if (clean.isNotEmpty()) evictedKeys.add(clean)
            }
        }
    }

    private fun persistEvictedLedgerLocked() {
        runCatching {
            rootDir.mkdirs()
            val tmp = File(rootDir, ".evicted_keys.txt.tmp")
            tmp.writeText(evictedKeys.joinToString("\n"))
            if (!tmp.renameTo(evictedLedgerFile)) {
                tmp.copyTo(evictedLedgerFile, overwrite = true)
                tmp.delete()
            }
        }
    }

    private fun listAllJpegFilesLocked(): List<File> {
        if (!rootDir.isDirectory) return emptyList()
        val out = ArrayList<File>()
        rootDir.listFiles()?.forEach { sub ->
            if (sub.isDirectory) {
                sub.listFiles()?.forEach { f ->
                    if (f.isFile && f.name.endsWith(".jpg")) out.add(f)
                }
            }
        }
        return out
    }

    private fun sanitizeSegment(raw: String): String {
        val clean = raw.trim().replace(Regex("[^A-Za-z0-9_\\-]"), "_")
        require(clean.isNotEmpty() && clean != "." && clean != "..") { "Invalid keyframe path segment: '$raw'" }
        return clean.take(96)
    }

    private fun frameKey(safeCam: String, safeFrame: String): String = "$safeCam/$safeFrame"

    companion object {
        private const val MAX_EVICTED_KEYS = 1024
    }
}
