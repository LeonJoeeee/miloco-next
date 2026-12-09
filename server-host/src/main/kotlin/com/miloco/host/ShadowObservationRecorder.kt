package com.miloco.host

import com.miloco.core.domain.DecisionTrace
import com.miloco.core.domain.EpisodeRecord
import com.miloco.core.domain.PerceptEvent
import com.miloco.core.fusion.MilocoEngine
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * Shadow-Mode Observation & Teacher-Student Distillation Dataset Collector (`--observe-only --audit-dir=<dir>`).
 *
 * Persists:
 * - `frames/<cameraId>_<ts>_<tag>.jpg` + `frames_index.jsonl` (privacy-masked study/home camera frames)
 * - `events.jsonl` (all live sensor/vision/system events)
 * - `intercepted_actions.jsonl` (any dry-run intercepted device commands, scenes, or speaker TTS)
 * - `shadow_trajectories.jsonl` (distillation-ready Student trajectories for Teacher LLM offline audit & LoRA/logit fine-tuning)
 */
class ShadowObservationRecorder(
    val auditDir: File,
    private val studentModelProvider: () -> String,
) {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val writeLock = Any()
    val framesDir: File = File(auditDir, "frames").apply { mkdirs() }
    val framesIndexFile: File = File(auditDir, "frames_index.jsonl")
    val eventsFile: File = File(auditDir, "events.jsonl")
    val interceptedFile: File = File(auditDir, "intercepted_actions.jsonl")
    val trajectoriesFile: File = File(auditDir, "shadow_trajectories.jsonl")

    private val seenTraceIds = ConcurrentHashMap.newKeySet<String>()
    private val seenEpisodeKeys = ConcurrentHashMap.newKeySet<String>()
    private val latestFrameByRoom = ConcurrentHashMap<String, String>()
    private val recentIntercepted = java.util.Collections.synchronizedList(ArrayList<InterceptedActionLog>())

    val framesCaptured = AtomicInteger(0)
    val eventsLogged = AtomicInteger(0)
    val interceptedCount = AtomicInteger(0)
    val trajectoriesLogged = AtomicInteger(0)

    @Serializable
    data class FrameIndexEntry(
        val tsMs: Long,
        val cameraId: String,
        val roomId: String,
        val trigger: String,
        val changedBlocks: Int,
        val fileName: String,
        val bytes: Int,
    )

    @Serializable
    data class EventLogEntry(
        val ingestSeq: Long,
        val eventTimeMs: Long,
        val roomId: String?,
        val modality: String,
        val salience: String,
        val source: String,
        val summary: String,
        val payload: JsonObject,
    )

    @Serializable
    data class InterceptedActionLog(
        val tsMs: Long,
        val kind: String,
        val target: String,
        val detail: String,
        val roomId: String? = null,
    )

    @Serializable
    data class ShadowTrajectoryRecord(
        val schemaVersion: String = "miloco_shadow_trajectory_v1",
        val tsMs: Long,
        val recordKind: String, // "FAST_QA_TRACE" | "EPISODE"
        val roomId: String?,
        val frameFile: String? = null,
        val studentModel: String,
        val contextText: String? = null,
        val studentDecisionTrace: DecisionTrace? = null,
        val studentEpisode: EpisodeRecord? = null,
        val interceptedActions: List<InterceptedActionLog> = emptyList(),
        val teacherLabel: String? = null,
    )

    init {
        auditDir.mkdirs()
        framesDir.mkdirs()
    }

    fun recordFrame(
        cameraId: String,
        roomId: String,
        trigger: String,
        changedBlocks: Int,
        jpegBytes: ByteArray,
        capturedAtMs: Long = System.currentTimeMillis(),
    ): String {
        val safeCam = cameraId.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.ifEmpty { "cam" }
        val safeTrig = trigger.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.ifEmpty { "frame" }
        val fileName = "${safeCam}_${capturedAtMs}_${safeTrig}_blk${changedBlocks}.jpg"
        val outFile = File(framesDir, fileName)
        runCatching { outFile.writeBytes(jpegBytes) }
        val relPath = "frames/$fileName"
        latestFrameByRoom[roomId] = relPath
        framesCaptured.incrementAndGet()
        appendJsonLine(
            framesIndexFile,
            json.encodeToString(
                FrameIndexEntry(
                    tsMs = capturedAtMs,
                    cameraId = cameraId,
                    roomId = roomId,
                    trigger = trigger,
                    changedBlocks = changedBlocks,
                    fileName = relPath,
                    bytes = jpegBytes.size,
                ),
            ),
        )
        return relPath
    }

    fun recordEvent(ev: PerceptEvent) {
        eventsLogged.incrementAndGet()
        appendJsonLine(
            eventsFile,
            json.encodeToString(
                EventLogEntry(
                    ingestSeq = ev.ingestSeq,
                    eventTimeMs = ev.eventTimeMs,
                    roomId = ev.roomId,
                    modality = ev.modality.name,
                    salience = ev.salience.name,
                    source = ev.source,
                    summary = ev.summary,
                    payload = ev.payload,
                ),
            ),
        )
    }

    fun recordInterceptedAction(action: MilocoEngine.ShadowInterceptedAction) {
        val entry = InterceptedActionLog(
            tsMs = action.tsMs,
            kind = action.kind,
            target = action.target,
            detail = action.detail,
            roomId = action.roomId,
        )
        interceptedCount.incrementAndGet()
        synchronized(recentIntercepted) {
            recentIntercepted.add(entry)
            while (recentIntercepted.size > 64) recentIntercepted.removeAt(0)
        }
        appendJsonLine(interceptedFile, json.encodeToString(entry))
    }

    fun recordDecisionTraceIfNew(trace: DecisionTrace, contextPreview: String? = null) {
        if (!seenTraceIds.add(trace.traceId)) return
        trajectoriesLogged.incrementAndGet()
        val nearbyIntercepted = snapshotInterceptedNear(trace.timestampMs)
        appendJsonLine(
            trajectoriesFile,
            json.encodeToString(
                ShadowTrajectoryRecord(
                    tsMs = trace.timestampMs,
                    recordKind = "FAST_QA_TRACE",
                    roomId = trace.roomId,
                    frameFile = trace.roomId?.let { latestFrameByRoom[it] },
                    studentModel = studentModelProvider(),
                    contextText = contextPreview ?: trace.note,
                    studentDecisionTrace = trace,
                    interceptedActions = nearbyIntercepted,
                ),
            ),
        )
    }

    fun recordEpisodeIfNew(episode: EpisodeRecord) {
        val key = "${episode.episodeId}@${episode.updatedAtMs}"
        if (!seenEpisodeKeys.add(key)) return
        trajectoriesLogged.incrementAndGet()
        val nearbyIntercepted = snapshotInterceptedNear(episode.updatedAtMs)
        appendJsonLine(
            trajectoriesFile,
            json.encodeToString(
                ShadowTrajectoryRecord(
                    tsMs = episode.updatedAtMs,
                    recordKind = "EPISODE",
                    roomId = episode.roomId,
                    frameFile = episode.roomId?.let { latestFrameByRoom[it] },
                    studentModel = episode.modelUsed.ifBlank { studentModelProvider() },
                    contextText = episode.turnContextPreview,
                    studentDecisionTrace = episode.decisionTrace,
                    studentEpisode = episode,
                    interceptedActions = nearbyIntercepted,
                ),
            ),
        )
    }

    private fun snapshotInterceptedNear(tsMs: Long): List<InterceptedActionLog> = synchronized(recentIntercepted) {
        recentIntercepted.filter { kotlin.math.abs(it.tsMs - tsMs) <= 15_000L }
    }

    private fun appendJsonLine(file: File, line: String) {
        synchronized(writeLock) {
            runCatching {
                file.appendText(line + "\n")
            }
        }
    }
}
