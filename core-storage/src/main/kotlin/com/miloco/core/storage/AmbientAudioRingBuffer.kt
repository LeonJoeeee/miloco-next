package com.miloco.core.storage

import java.io.ByteArrayOutputStream

/**
 * Pure-RAM rolling per-room ambient audio ring buffer (3–5 min window, NEVER persisted to disk).
 *
 * Bridges two complementary continuous-listening paths:
 * 1. **Immediate Mid-Conversation Wake**: When a resident speaks to the butler mid-conversation before
 *    background text distillation runs, returns chronological `<= 28s` PCM chunks from this room so
 *    System-2 hears the exact preceding dialogue alongside the wake utterance.
 * 2. **Background Text Stream Distillation**: When a room goes silent for `>= 25s` or accumulates
 *    `>= 45s` of undigested speech, yields chronological `<= 28s` PCM chunks for local Gemma 4 to
 *    distill into permanent daily `<ambient_log>` entries.
 *
 * Shares the atomic generation fence with [VolatileSessionAudioCache] so `/clear`, privacy purge,
 * and perception pause immediately evict every raw PCM byte in RAM.
 */
class AmbientAudioRingBuffer(
    private val generationProvider: () -> Long = { 0L },
    private val maxWindowMs: Long = 300_000L,          // 5 minutes rolling window
    private val maxRoomBytes: Int = 9_600_000,         // ~5 min @ 16kHz mono 16-bit (32 KB/s)
    private val maxTotalBytes: Int = 24_000_000,       // <= 24 MB across all rooms
    private val maxSingleChunkBytes: Int = 896_000,    // <= 28s @ 32 KB/s (safe inside Gemma 4 30s Conformer cap)
) {
    private data class Segment(
        val roomId: String,
        val pcm: ByteArray,
        val capturedAtMs: Long,
        val durationMs: Long,
        val capturedLocalOnly: Boolean,
        var digested: Boolean = false,
    )

    data class PackedAudioChunk(
        val pcm16LeBytes: ByteArray,
        val durationMs: Long,
        val startedAtMs: Long,
        val endedAtMs: Long,
        val capturedLocalOnly: Boolean,
    )

    data class DigestCandidateBatch(
        val roomId: String,
        val generation: Long,
        val chunks: List<PackedAudioChunk>,
        val startedAtMs: Long,
        val throughCapturedAtMs: Long,
        val totalDurationMs: Long,
        val capturedLocalOnly: Boolean,
    )

    private val lock = Any()
    private val rooms = LinkedHashMap<String, ArrayDeque<Segment>>()
    private var totalBytes = 0L

    init {
        require(maxWindowMs > 0 && maxRoomBytes > 0 && maxTotalBytes > 0 && maxSingleChunkBytes >= 32_000)
    }

    fun appendSegment(
        roomId: String,
        pcm16LeBytes: ByteArray,
        capturedAtMs: Long,
        capturedLocalOnly: Boolean = true,
        expectedGeneration: Long? = null,
    ): Boolean = synchronized(lock) {
        if (expectedGeneration != null && generationProvider() != expectedGeneration) return false
        if (roomId.isBlank() || pcm16LeBytes.size < 2 || pcm16LeBytes.size % 2 != 0) return false
        pruneExpiredLocked(capturedAtMs)

        // Bound any single oversized segment to maxRoomBytes (keep tail so latest speech survives)
        val boundedPcm = if (pcm16LeBytes.size > maxRoomBytes) {
            val start = (pcm16LeBytes.size - maxRoomBytes).let { it - (it % 2) }
            pcm16LeBytes.copyOfRange(start, pcm16LeBytes.size)
        } else {
            pcm16LeBytes.copyOf()
        }
        val durationMs = (boundedPcm.size / 32L).coerceAtLeast(1L)
        val deque = rooms.getOrPut(roomId) { ArrayDeque() }
        deque.addLast(
            Segment(
                roomId = roomId,
                pcm = boundedPcm,
                capturedAtMs = capturedAtMs,
                durationMs = durationMs,
                capturedLocalOnly = capturedLocalOnly,
            ),
        )
        totalBytes += boundedPcm.size

        // Enforce per-room RAM cap
        var roomBytes = deque.sumOf { it.pcm.size }
        while (roomBytes > maxRoomBytes && deque.size > 1) {
            val evicted = deque.removeFirst()
            roomBytes -= evicted.pcm.size
            totalBytes -= evicted.pcm.size
        }
        // Enforce global RAM cap by evicting the oldest segment across all rooms
        while (totalBytes > maxTotalBytes) {
            val oldestRoomEntry = rooms.entries
                .filter { it.value.isNotEmpty() }
                .minByOrNull { it.value.first().capturedAtMs }
                ?: break
            val evicted = oldestRoomEntry.value.removeFirst()
            totalBytes -= evicted.pcm.size
            if (oldestRoomEntry.value.isEmpty()) rooms.remove(oldestRoomEntry.key)
        }
        true
    }

    /**
     * Snapshots recent chronological pre-wake PCM chunks for [roomId] (packed `<= 28s` each,
     * capped to [maxTotalDurationMs] total audio) excluding segments at or after [excludeCapturedAtOrAfterMs].
     * Defaults to undigested segments first so already-distilled `<ambient_log>` speech is not re-sent as raw audio,
     * unless [includeDigested] is true.
     */
    fun snapshotRecentWindow(
        roomId: String,
        nowMs: Long,
        maxTotalDurationMs: Long = 90_000L,
        excludeCapturedAtOrAfterMs: Long = Long.MAX_VALUE,
        includeDigested: Boolean = false,
        maxAgeMs: Long = maxWindowMs,
    ): List<PackedAudioChunk> = synchronized(lock) {
        pruneExpiredLocked(nowMs)
        val deque = rooms[roomId] ?: return emptyList()
        val ageCutoff = nowMs - maxAgeMs.coerceAtLeast(1L)
        val eligible = deque.filter { seg ->
            seg.capturedAtMs >= ageCutoff &&
                seg.capturedAtMs < excludeCapturedAtOrAfterMs &&
                (includeDigested || !seg.digested)
        }
        if (eligible.isEmpty() || maxTotalDurationMs <= 0L) return emptyList()

        val selectedRev = ArrayList<Segment>()
        var accDur = 0L
        for (i in eligible.indices.reversed()) {
            val seg = eligible[i]
            if (selectedRev.isNotEmpty() && accDur + seg.durationMs > maxTotalDurationMs) break
            selectedRev.add(seg)
            accDur += seg.durationMs
        }
        packChronologicalChunks(selectedRev.asReversed())
    }

    /**
     * Inspects all rooms with undigested speech and returns batches ready for background text distillation:
     * ready when room silence >= [silenceTriggerMs] OR accumulated undigested speech >= [activeDurationTriggerMs]
     * OR [forceFlush] is true.
     */
    fun peekReadyDigestBatches(
        nowMs: Long,
        roomIdFilter: String? = null,
        silenceTriggerMs: Long = 25_000L,
        activeDurationTriggerMs: Long = 45_000L,
        forceFlush: Boolean = false,
        dayKeyOf: ((Long) -> String)? = null,
    ): List<DigestCandidateBatch> = synchronized(lock) {
        pruneExpiredLocked(nowMs)
        val gen = generationProvider()
        val nowDayKey = dayKeyOf?.invoke(nowMs)
        val out = ArrayList<DigestCandidateBatch>()
        for ((rId, deque) in rooms) {
            if (roomIdFilter != null && rId != roomIdFilter) continue
            val undigested = deque.filter { !it.digested }
            if (undigested.isEmpty()) continue
            // Split contiguous segments along local calendar day boundaries so a cross-midnight batch
            // never assigns pre-midnight speech (e.g. "tomorrow") to the following calendar day.
            val dayRuns = if (dayKeyOf == null) {
                listOf(null to undigested)
            } else {
                val runs = ArrayList<Pair<String?, MutableList<Segment>>>()
                for (seg in undigested) {
                    val segDay = dayKeyOf(seg.capturedAtMs)
                    if (runs.isEmpty() || runs.last().first != segDay) {
                        runs.add(segDay to mutableListOf(seg))
                    } else {
                        runs.last().second.add(seg)
                    }
                }
                runs
            }
            for ((runDay, runSegments) in dayRuns) {
                val totalDur = runSegments.sumOf { it.durationMs }
                val lastTs = runSegments.last().capturedAtMs
                val idleMs = (nowMs - lastTs).coerceAtLeast(0L)
                val isCompletedPriorDay = runDay != null && nowDayKey != null && runDay != nowDayKey
                if (forceFlush || isCompletedPriorDay || idleMs >= silenceTriggerMs || totalDur >= activeDurationTriggerMs) {
                    val chunks = packChronologicalChunks(runSegments)
                    if (chunks.isNotEmpty()) {
                        out.add(
                            DigestCandidateBatch(
                                roomId = rId,
                                generation = gen,
                                chunks = chunks,
                                startedAtMs = chunks.first().startedAtMs,
                                throughCapturedAtMs = runSegments.last().capturedAtMs,
                                totalDurationMs = chunks.sumOf { it.durationMs },
                                capturedLocalOnly = runSegments.any { it.capturedLocalOnly },
                            ),
                        )
                    }
                }
            }
        }
        out
    }

    fun markDigested(
        roomId: String,
        throughCapturedAtMs: Long,
        expectedGeneration: Long? = null,
    ): Int = synchronized(lock) {
        if (expectedGeneration != null && generationProvider() != expectedGeneration) return 0
        val deque = rooms[roomId] ?: return 0
        var count = 0
        for (seg in deque) {
            if (!seg.digested && seg.capturedAtMs <= throughCapturedAtMs) {
                seg.digested = true
                count += 1
            }
        }
        count
    }

    fun totalBufferedBytes(nowMs: Long = System.currentTimeMillis()): Long = synchronized(lock) {
        pruneExpiredLocked(nowMs)
        totalBytes
    }

    fun bufferedSegmentCount(roomId: String? = null, nowMs: Long = System.currentTimeMillis()): Int = synchronized(lock) {
        pruneExpiredLocked(nowMs)
        if (roomId == null) rooms.values.sumOf { it.size } else rooms[roomId]?.size ?: 0
    }

    fun purgeRoom(roomId: String) = synchronized(lock) {
        val removed = rooms.remove(roomId) ?: return
        totalBytes -= removed.sumOf { it.pcm.size.toLong() }
        if (totalBytes < 0L) totalBytes = 0L
    }

    fun purgeAll() = synchronized(lock) {
        rooms.clear()
        totalBytes = 0L
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        val cutoff = nowMs - maxWindowMs
        val iter = rooms.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            val q = entry.value
            while (q.isNotEmpty() && q.first().capturedAtMs < cutoff) {
                totalBytes -= q.removeFirst().pcm.size
            }
            if (q.isEmpty()) iter.remove()
        }
        if (totalBytes < 0L) totalBytes = 0L
    }

    private fun packChronologicalChunks(segments: List<Segment>): List<PackedAudioChunk> {
        if (segments.isEmpty()) return emptyList()
        val silenceGapBytes = ByteArray(4_800) // 150ms silence separator between distinct utterances
        val out = ArrayList<PackedAudioChunk>()
        var buf = ByteArrayOutputStream()
        var chunkStart = 0L
        var chunkEnd = 0L
        var chunkLocalOnly = false

        fun flush() {
            if (buf.size() >= 2) {
                val bytes = buf.toByteArray()
                out.add(
                    PackedAudioChunk(
                        pcm16LeBytes = bytes,
                        durationMs = (bytes.size / 32L).coerceAtLeast(1L),
                        startedAtMs = chunkStart,
                        endedAtMs = chunkEnd,
                        capturedLocalOnly = chunkLocalOnly,
                    ),
                )
            }
            buf = ByteArrayOutputStream()
            chunkStart = 0L
            chunkEnd = 0L
            chunkLocalOnly = false
        }

        for (seg in segments) {
            val segStart = (seg.capturedAtMs - seg.durationMs).coerceAtLeast(0L)
            if (seg.pcm.size >= maxSingleChunkBytes) {
                flush()
                var offset = 0
                while (offset < seg.pcm.size) {
                    val end = minOf(seg.pcm.size, offset + maxSingleChunkBytes).let { it - ((it - offset) % 2) }
                    if (end <= offset) break
                    val slice = seg.pcm.copyOfRange(offset, end)
                    val sliceStart = segStart + (offset / 32L)
                    val sliceEnd = segStart + (end / 32L)
                    out.add(
                        PackedAudioChunk(
                            pcm16LeBytes = slice,
                            durationMs = (slice.size / 32L).coerceAtLeast(1L),
                            startedAtMs = sliceStart,
                            endedAtMs = sliceEnd,
                            capturedLocalOnly = seg.capturedLocalOnly,
                        ),
                    )
                    offset = end
                }
                continue
            }
            val needed = seg.pcm.size + if (buf.size() > 0) silenceGapBytes.size else 0
            if (buf.size() > 0 && buf.size() + needed > maxSingleChunkBytes) {
                flush()
            }
            if (buf.size() == 0) {
                chunkStart = segStart
            } else {
                buf.write(silenceGapBytes)
            }
            buf.write(seg.pcm)
            chunkEnd = seg.capturedAtMs
            chunkLocalOnly = chunkLocalOnly || seg.capturedLocalOnly
        }
        flush()
        return out
    }
}
