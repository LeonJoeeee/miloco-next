package com.miloco.core.ear

import com.miloco.core.storage.AmbientAudioRingBuffer
import com.miloco.core.storage.MilocoStore
import com.miloco.core.storage.VolatileSessionAudioCache
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer

/**
 * Single, clean three-tier memory store for the pure ambient-audio agent.
 *
 * Uses isolated KV keys (`ear_v1_*`) inside [MilocoStore] so it never collides with or depends on
 * legacy `ButlerHarness` tables (`LivingSituationState`, `SILENT_MEMORIZE`, `session_turns`).
 *
 * Tiers:
 * - L1 Working Memory (`ear_v1_working`) + pure-RAM 5-min [AmbientAudioRingBuffer] + pure-RAM [VolatileSessionAudioCache]
 * - L2 Mid-Term Memory: at most 2 active rolling compacts (`ear_v1_compacts_active`) + daily archive (`ear_v1_compacts_archive`)
 * - L3 Long-Term Memory (`ear_v1_long_term`): persistent preferences, dislikes/taboos, habits, background
 */
class EarMemoryStore(
    private val store: MilocoStore,
    private val zoneProvider: () -> ZoneId = { ZoneId.of("Asia/Shanghai") },
) {
    private val mutex = Mutex()
    private val audioGen = AtomicLong(1L)
    private val audioIdSeq = AtomicLong(1L)

    val ringBuffer: AmbientAudioRingBuffer = AmbientAudioRingBuffer(
        generationProvider = { audioGen.get() },
    )

    /** Pure-RAM multi-turn native audio cache for active L1 dialogue turns (zero disk PCM, cleared on /clear or pause). */
    val turnAudioCache: VolatileSessionAudioCache = VolatileSessionAudioCache()

    fun currentAudioGeneration(): Long = audioGen.get()

    fun dayKey(timestampMs: Long): String =
        DateTimeFormatter.ofPattern("yyyy-MM-dd")
            .withZone(zoneProvider())
            .format(Instant.ofEpochMilli(timestampMs))

    fun timeLabel(timestampMs: Long): String =
        DateTimeFormatter.ofPattern("HH:mm")
            .withZone(zoneProvider())
            .format(Instant.ofEpochMilli(timestampMs))

    fun dateTimeLabel(timestampMs: Long): String =
        DateTimeFormatter.ofPattern("MM-dd HH:mm")
            .withZone(zoneProvider())
            .format(Instant.ofEpochMilli(timestampMs))

    fun fullDateLabel(timestampMs: Long): String {
        val zdt = Instant.ofEpochMilli(timestampMs).atZone(zoneProvider())
        val dow = "一二三四五六日"[zdt.dayOfWeek.value - 1]
        return DateTimeFormatter.ofPattern("yyyy-MM-dd").format(zdt) + " 周$dow"
    }

    fun fullTimestampLabel(timestampMs: Long): String {
        val zdt = Instant.ofEpochMilli(timestampMs).atZone(zoneProvider())
        val dow = "一二三四五六日"[zdt.dayOfWeek.value - 1]
        return DateTimeFormatter.ofPattern("yyyy-MM-dd").format(zdt) +
            " 周$dow " + DateTimeFormatter.ofPattern("HH:mm").format(zdt)
    }

    fun retainTurnAudio(pcm16k: ByteArray, nowMs: Long): String? {
        if (pcm16k.size < 320 || pcm16k.size % 2 != 0) return null
        val gen = turnAudioCache.currentGeneration()
        val durationMs = ((pcm16k.size / 2L) * 1000L / 16_000L).coerceAtLeast(1L)
        val audioId = "ear_turn_${nowMs}_${audioIdSeq.incrementAndGet()}"
        val retained = turnAudioCache.retainAudio(
            audioId = audioId,
            pcm16LeBytes = pcm16k,
            durationMs = durationMs,
            nowMs = nowMs,
            expectedGeneration = gen,
            capturedLocalOnly = true,
        )
        return if (retained) audioId else null
    }

    fun readTurnAudioPcm(audioRefId: String?, nowMs: Long = System.currentTimeMillis()): ByteArray? {
        if (audioRefId.isNullOrBlank()) return null
        return turnAudioCache.readAudioPcm(audioRefId, nowMs)
    }

    fun purgeVolatileAudio() {
        audioGen.incrementAndGet()
        ringBuffer.purgeAll()
        turnAudioCache.bumpGenerationAndPurgeAll()
    }

    suspend fun getMode(): EarInterventionMode = mutex.withLock {
        loadModeLocked()
    }

    suspend fun setMode(mode: EarInterventionMode): EarInterventionMode = mutex.withLock {
        store.setKvRaw(KEY_MODE, MilocoStore.json.encodeToString(EarInterventionMode.serializer(), mode))
        mode
    }

    suspend fun listWorkingEntries(): List<EarWorkingEntry> = mutex.withLock {
        loadWorkingLocked()
    }

    suspend fun appendWorkingEntry(entry: EarWorkingEntry): List<EarWorkingEntry> = mutex.withLock {
        val next = loadWorkingLocked() + entry
        saveWorkingLocked(next)
        next
    }

    /**
     * Backfills a spoken `USER_TURN`'s transcribed text in L1 and immediately frees its raw PCM from RAM.
     *
     * Because transcription runs right after reply generation (during TTS playback / before the next turn),
     * subsequent turns receive compact, exact Chinese text (~10 tok instead of ~85 audio tok + re-encoding),
     * while any preempted/untranscribed turn seamlessly falls back to replaying its retained in-RAM PCM!
     */
    suspend fun updateWorkingEntryTranscript(
        entryId: String,
        transcript: String,
        nowMs: Long = System.currentTimeMillis(),
    ): EarWorkingEntry? = mutex.withLock {
        val clean = transcript.trim().take(280)
        if (clean.isEmpty()) return@withLock null
        val current = loadWorkingLocked()
        val idx = current.indexOfFirst { it.id == entryId }
        if (idx < 0) return@withLock null
        val oldAudioRef = current[idx].audioRefId
        val updated = current[idx].copy(
            text = clean,
            estimatedTokens = estimateEarTokens(clean),
            audioRefId = null,
            needsTranscriptBackfill = false,
        )
        val next = current.toMutableList().apply { this[idx] = updated }
        saveWorkingLocked(next)
        if (!oldAudioRef.isNullOrBlank()) {
            turnAudioCache.deleteAudios(listOf(oldAudioRef), nowMs)
        }
        updated
    }

    suspend fun clearTranscriptBackfillFlag(entryId: String) = mutex.withLock {
        val current = loadWorkingLocked()
        val idx = current.indexOfFirst { it.id == entryId }
        if (idx < 0 || !current[idx].needsTranscriptBackfill) return@withLock
        val next = current.toMutableList().apply {
            this[idx] = current[idx].copy(needsTranscriptBackfill = false)
        }
        saveWorkingLocked(next)
    }

    suspend fun listActiveCompacts(): List<EarCompactBlock> = mutex.withLock {
        loadActiveCompactsLocked()
    }

    suspend fun listArchivedCompacts(): List<EarCompactBlock> = mutex.withLock {
        loadArchivedCompactsLocked()
    }

    /**
     * Atomically retires the compacted prefix [retiredEntryIds] from L1, archives the newly created
     * compact for offline Dreaming, and updates L2 active slots (strictly <= 2 active compacts).
     *
     * If [mergedEarlierCompact] is provided, it replaces the previous two active compacts as slot 1,
     * and [newRecentCompact] becomes slot 2.
     */
    suspend fun commitCompact(
        retiredEntryIds: Set<String>,
        newRecentCompact: EarCompactBlock,
        mergedEarlierCompact: EarCompactBlock? = null,
    ): List<EarCompactBlock> = mutex.withLock {
        val currentWorking = loadWorkingLocked()
        val retiredAudioIds = currentWorking
            .filter { it.id in retiredEntryIds }
            .mapNotNull { it.audioRefId }
        val remainingWorking = currentWorking.filterNot { it.id in retiredEntryIds }
        saveWorkingLocked(remainingWorking)
        if (retiredAudioIds.isNotEmpty()) {
            turnAudioCache.deleteAudios(retiredAudioIds, newRecentCompact.createdAtMs)
        }

        val currentActive = loadActiveCompactsLocked()
        val nextActive = when {
            mergedEarlierCompact != null -> listOf(mergedEarlierCompact, newRecentCompact)
            currentActive.isEmpty() -> listOf(newRecentCompact)
            currentActive.size == 1 -> listOf(currentActive.first(), newRecentCompact)
            else -> listOf(currentActive.last(), newRecentCompact)
        }
        saveActiveCompactsLocked(nextActive)

        val currentArchive = loadArchivedCompactsLocked()
        val nextArchive = (currentArchive.filterNot { it.compactId == newRecentCompact.compactId } + newRecentCompact)
            .takeLast(MAX_ARCHIVED_COMPACTS)
        saveArchivedCompactsLocked(nextArchive)
        nextActive
    }

    suspend fun listUndreamedArchivedCompacts(): List<EarCompactBlock> = mutex.withLock {
        loadArchivedCompactsLocked().filter { it.dreamedAtMs == null }
    }

    suspend fun listLongTermItems(): List<EarLongTermItem> = mutex.withLock {
        loadLongTermLocked()
    }

    suspend fun upsertLongTermItem(item: EarLongTermItem): List<EarLongTermItem> = mutex.withLock {
        val current = loadLongTermLocked()
        val next = (current.filterNot { it.id == item.id } + item)
            .sortedByDescending { it.updatedAtMs }
            .take(MAX_LONG_TERM_ITEMS)
        saveLongTermLocked(next)
        next
    }

    suspend fun applyDreamingOutcome(
        processedCompactIds: Set<String>,
        updatedLongTermItems: List<EarLongTermItem>,
        report: EarDreamingReport,
    ) = mutex.withLock {
        saveLongTermLocked(
            updatedLongTermItems
                .sortedByDescending { it.updatedAtMs }
                .take(MAX_LONG_TERM_ITEMS),
        )
        if (processedCompactIds.isNotEmpty()) {
            val markedArchive = loadArchivedCompactsLocked().map { block ->
                if (block.compactId in processedCompactIds) block.copy(dreamedAtMs = report.runAtMs) else block
            }
            saveArchivedCompactsLocked(markedArchive)
            val markedActive = loadActiveCompactsLocked().map { block ->
                if (block.compactId in processedCompactIds) block.copy(dreamedAtMs = report.runAtMs) else block
            }
            saveActiveCompactsLocked(markedActive)
        }
        store.setKvRaw(KEY_LAST_DREAMING, MilocoStore.json.encodeToString(EarDreamingReport.serializer(), report))
    }

    suspend fun lastDreamingReport(): EarDreamingReport? = mutex.withLock {
        loadLastDreamingLocked()
    }

    suspend fun recordGateDecision(decision: EarGateDecision) = mutex.withLock {
        val next = (loadDecisionsLocked() + decision).takeLast(MAX_GATE_DECISIONS)
        store.setKvRaw(KEY_DECISIONS, MilocoStore.json.encodeToString(ListSerializer(EarGateDecision.serializer()), next))
    }

    suspend fun recentGateDecisions(limit: Int = 20): List<EarGateDecision> = mutex.withLock {
        loadDecisionsLocked().takeLast(limit.coerceAtLeast(1)).reversed()
    }

    /**
     * Clears short-term L1 working context and pure-RAM audio ring.
     * When [includeMidTerm] is true, also clears active L2 compacts (while preserving L3 long-term memory).
     */
    suspend fun clearSession(includeMidTerm: Boolean = false) = mutex.withLock {
        audioGen.incrementAndGet()
        ringBuffer.purgeAll()
        turnAudioCache.bumpGenerationAndPurgeAll()
        saveWorkingLocked(emptyList())
        if (includeMidTerm) {
            saveActiveCompactsLocked(emptyList())
        }
    }

    suspend fun clearAllMemoryIncludingLongTerm() = mutex.withLock {
        audioGen.incrementAndGet()
        ringBuffer.purgeAll()
        turnAudioCache.bumpGenerationAndPurgeAll()
        saveWorkingLocked(emptyList())
        saveActiveCompactsLocked(emptyList())
        saveArchivedCompactsLocked(emptyList())
        saveLongTermLocked(emptyList())
        store.deleteKv(KEY_LAST_DREAMING)
    }

    suspend fun snapshot(activeRoomId: String = "room_default"): EarStateSnapshot = mutex.withLock {
        val working = loadWorkingLocked()
        val activeCompacts = loadActiveCompactsLocked()
        val archived = loadArchivedCompactsLocked()
        val longTerm = loadLongTermLocked()
        val decisions = loadDecisionsLocked().takeLast(20).reversed()
        val dreaming = loadLastDreamingLocked()
        EarStateSnapshot(
            mode = loadModeLocked(),
            activeRoomId = activeRoomId,
            workingEntries = working,
            workingEstimatedTokens = working.sumOf { it.estimatedTokens },
            activeCompacts = activeCompacts,
            archivedCompactsCount = archived.size,
            longTermItems = longTerm,
            recentDecisions = decisions,
            lastDreamingReport = dreaming,
            pendingAudioRingSegments = ringBuffer.bufferedSegmentCount(activeRoomId),
        )
    }

    private suspend fun loadModeLocked(): EarInterventionMode =
        store.getKvRaw(KEY_MODE)?.let { raw ->
            runCatching { MilocoStore.json.decodeFromString(EarInterventionMode.serializer(), raw) }.getOrNull()
        } ?: EarInterventionMode.PROACTIVE

    private suspend fun loadLastDreamingLocked(): EarDreamingReport? =
        store.getKvRaw(KEY_LAST_DREAMING)?.let { raw ->
            runCatching { MilocoStore.json.decodeFromString(EarDreamingReport.serializer(), raw) }.getOrNull()
        }

    private suspend fun loadWorkingLocked(): List<EarWorkingEntry> =
        decodeList(store.getKvRaw(KEY_WORKING), EarWorkingEntry.serializer())

    private suspend fun saveWorkingLocked(items: List<EarWorkingEntry>) {
        store.setKvRaw(KEY_WORKING, MilocoStore.json.encodeToString(ListSerializer(EarWorkingEntry.serializer()), items))
    }

    private suspend fun loadActiveCompactsLocked(): List<EarCompactBlock> =
        decodeList(store.getKvRaw(KEY_ACTIVE_COMPACTS), EarCompactBlock.serializer())

    private suspend fun saveActiveCompactsLocked(items: List<EarCompactBlock>) {
        store.setKvRaw(KEY_ACTIVE_COMPACTS, MilocoStore.json.encodeToString(ListSerializer(EarCompactBlock.serializer()), items))
    }

    private suspend fun loadArchivedCompactsLocked(): List<EarCompactBlock> =
        decodeList(store.getKvRaw(KEY_ARCHIVED_COMPACTS), EarCompactBlock.serializer())

    private suspend fun saveArchivedCompactsLocked(items: List<EarCompactBlock>) {
        store.setKvRaw(KEY_ARCHIVED_COMPACTS, MilocoStore.json.encodeToString(ListSerializer(EarCompactBlock.serializer()), items))
    }

    private suspend fun loadLongTermLocked(): List<EarLongTermItem> =
        decodeList(store.getKvRaw(KEY_LONG_TERM), EarLongTermItem.serializer())

    private suspend fun saveLongTermLocked(items: List<EarLongTermItem>) {
        store.setKvRaw(KEY_LONG_TERM, MilocoStore.json.encodeToString(ListSerializer(EarLongTermItem.serializer()), items))
    }

    private suspend fun loadDecisionsLocked(): List<EarGateDecision> =
        decodeList(store.getKvRaw(KEY_DECISIONS), EarGateDecision.serializer())

    private fun <T> decodeList(raw: String?, serializer: kotlinx.serialization.KSerializer<T>): List<T> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            MilocoStore.json.decodeFromString(ListSerializer(serializer), raw)
        }.getOrDefault(emptyList())
    }

    companion object {
        private const val KEY_MODE = "ear_v1_mode"
        private const val KEY_WORKING = "ear_v1_working"
        private const val KEY_ACTIVE_COMPACTS = "ear_v1_compacts_active"
        private const val KEY_ARCHIVED_COMPACTS = "ear_v1_compacts_archive"
        private const val KEY_LONG_TERM = "ear_v1_long_term"
        private const val KEY_LAST_DREAMING = "ear_v1_dreaming_last"
        private const val KEY_DECISIONS = "ear_v1_decisions"

        const val MAX_ACTIVE_COMPACTS = 2
        const val MAX_ARCHIVED_COMPACTS = 60
        const val MAX_LONG_TERM_ITEMS = 40
        const val MAX_GATE_DECISIONS = 50
    }
}
