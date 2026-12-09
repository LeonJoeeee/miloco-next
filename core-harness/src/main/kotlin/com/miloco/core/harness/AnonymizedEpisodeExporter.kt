package com.miloco.core.harness

import com.miloco.core.domain.DecisionTrace
import com.miloco.core.domain.EpisodeState
import com.miloco.core.domain.Modality
import com.miloco.core.domain.Salience
import com.miloco.core.domain.TurnDecision
import com.miloco.core.fusion.MilocoEngine
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonIgnoreUnknownKeys
import kotlinx.serialization.json.JsonNames

// Replay datasets may carry event metadata produced by earlier exporters.
@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
data class SanitizedFlywheelEvent(
    val ingestSeq: Long,
    val relativeOffsetMs: Long,
    val roomId: String?,
    val modality: Modality,
    val salience: Salience,
    val sanitizedSummary: String,
    @JsonNames("hadPrivacyMaskedKeyframe")
    val hadKeyframe: Boolean = false,
)

@Serializable
data class SanitizedFlywheelEpisode(
    val episodeTag: String,
    val roomId: String?,
    val state: EpisodeState,
    val decision: TurnDecision,
    val actionsSummary: List<String>,
    val sanitizedAuditSummary: String,
    val triggerEvents: List<SanitizedFlywheelEvent>,
    val decisionTrace: DecisionTrace? = null,
)

@Serializable
data class AnonymizedEvalDataset(
    val schemaVersion: Int = 1,
    val exportedAtMs: Long,
    val episodeCount: Int,
    val episodes: List<SanitizedFlywheelEpisode>,
)

@Serializable
data class AnonymizedDiagnosticPack(
    val schemaVersion: Int = 1,
    val exportedAtMs: Long,
    val appVersion: String,
    val hostRunState: String,
    val thermalStage: String,
    val perceptionPaused: Boolean,
    val disturbanceSensitivity: String,
    val llmHealthState: String,
    val driverAuthHealthState: String,
    val deviceCount: Int,
    val cameraCount: Int,
    val todayTotalTokens: Long,
    val last7dCacheHitPercent: Int,
    val flywheel: AnonymizedEvalDataset,
    val userFeedbackNote: String = "",
)

/**
 * Slice 5 Real-Household Data Flywheel Exporter (`docs/architecture.md` §7.2):
 * Exports real `EpisodeRecord`s and aligned `PerceptEvent` context into a PII-scrubbed `:eval` benchmark bundle.
 * Deterministically redacts resident display names, member IDs, Wi-Fi phone tags, lock fingerprint IDs,
 * IPv4 addresses, and numeric account/device UIDs (`>= 6` digits), while stripping all raw media references.
 */
object AnonymizedEpisodeExporter {
    private val IPV4_REGEX = Regex("\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b")
    private val EMAIL_REGEX = Regex("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}")
    private val PHONE_REGEX = Regex("(?<!\\d)(?:\\+?86[-\\s]?)?1[3-9]\\d[-\\s]?\\d{4}[-\\s]?\\d{4}(?!\\d)")
    private val LONG_DIGIT_UID_REGEX = Regex("\\b\\d{6,}\\b")
    private val TOKEN_KV_REGEX = Regex("(?i)(token|secret|password|ssecurity|api_key)\\s*[=:]\\s*\\S+")
    private val QUOTED_UTTERANCE_REGEX = Regex("「[^」]{1,240}」|“[^”]{1,240}”")

    private fun buildScrubber(world: com.miloco.core.domain.WorldSummaryView): (String) -> String {
        val replacements = LinkedHashMap<String, String>()
        if (world.homeName.isNotBlank()) {
            replacements[world.homeName] = "HOME_ANON"
        }
        world.roster.members.forEachIndexed { idx, m ->
            val alias = "RESIDENT_${idx + 1}"
            if (m.name.isNotBlank()) replacements[m.name] = alias
            if (m.id.isNotBlank()) replacements[m.id] = alias.lowercase()
            m.wifiDeviceNames.forEachIndexed { wIdx, tag ->
                if (tag.isNotBlank()) replacements[tag] = "${alias}_PHONE_${wIdx + 1}"
            }
            m.lockKeyIds.forEachIndexed { kIdx, keyId ->
                if (keyId.isNotBlank()) replacements[keyId] = "${alias}_KEY_${kIdx + 1}"
            }
        }
        // Replace longest tokens first so partial substrings never leave fragments
        val sortedRules = replacements.entries.sortedByDescending { it.key.length }

        return { raw: String ->
            var s = raw
            for ((needle, alias) in sortedRules) {
                s = s.replace(needle, alias, ignoreCase = true)
            }
            s = TOKEN_KV_REGEX.replace(s, "$1=<REDACTED>")
            s = EMAIL_REGEX.replace(s, "<EMAIL_ANON>")
            s = PHONE_REGEX.replace(s, "<PHONE_ANON>")
            s = IPV4_REGEX.replace(s, "<LAN_IP>")
            s = LONG_DIGIT_UID_REGEX.replace(s, "<UID_ANON>")
            s = QUOTED_UTTERANCE_REGEX.replace(s, "「<SPEECH_REDACTED>」")
            s
        }
    }

    suspend fun exportDataset(
        engine: MilocoEngine,
        maxEpisodes: Int = 50,
        nowMs: Long = System.currentTimeMillis(),
    ): AnonymizedEvalDataset {
        val world = engine.worldSummary()
        val scrub = buildScrubber(world)

        fun scrubEventSummary(modality: Modality, rawSummary: String): String = when (modality) {
            // Free-form spoken ASR transcripts and natural-language user utterances can mention arbitrary third-party
            // visitor names, street addresses, or private conversations not in `roster`; replace verbatim text cleanly!
            Modality.AUDIO, Modality.USER_COMMAND -> "<REDACTED_${modality.name} chars=${rawSummary.length}>"
            else -> scrub(rawSummary)
        }

        val rawEpisodes = engine.store.listRecentEpisodes(maxEpisodes.coerceIn(1, 200))

        val sanitizedEpisodes = rawEpisodes.mapIndexed { epIdx, ep ->
            val anchorMs = ep.createdAtMs
            val windowEvents = engine.store.eventsInTimeWindow(
                startTimeMsInclusive = anchorMs - 120_000L,
                endTimeMsInclusive = maxOf(anchorMs, ep.updatedAtMs) + 5_000L,
                limit = 12,
            ).map { ev ->
                SanitizedFlywheelEvent(
                    ingestSeq = ev.ingestSeq,
                    relativeOffsetMs = ev.eventTimeMs - anchorMs,
                    roomId = ev.roomId,
                    modality = ev.modality,
                    salience = ev.salience,
                    sanitizedSummary = scrubEventSummary(ev.modality, ev.summary),
                    hadKeyframe = ev.mediaRef != null,
                )
            }
            SanitizedFlywheelEpisode(
                episodeTag = "flywheel_ep_${epIdx + 1}",
                roomId = ep.roomId,
                state = ep.state,
                decision = ep.decision,
                actionsSummary = ep.actionsTaken.map { scrub(it) },
                sanitizedAuditSummary = scrub(ep.auditSummary),
                triggerEvents = windowEvents,
                decisionTrace = ep.decisionTrace?.copy(
                    note = scrub(ep.decisionTrace!!.note),
                    recordedNote = ep.decisionTrace!!.recordedNote?.let { "<REDACTED_SILENT_NOTE chars=${it.length}>" },
                    verifierSummary = ep.decisionTrace!!.verifierSummary?.let { "<REDACTED_VERIFIER_SUMMARY chars=${it.length}>" },
                    vector = ep.decisionTrace!!.vector.copy(
                        // Anonymize member IDs in exported flywheel vectors too!
                        memberPresentProbs = ep.decisionTrace!!.vector.memberPresentProbs.entries
                            .mapIndexed { idx, (_, v) -> "resident_${idx + 1}" to v }
                            .toMap(),
                    ),
                ),
            )
        }

        return AnonymizedEvalDataset(
            exportedAtMs = nowMs,
            episodeCount = sanitizedEpisodes.size,
            episodes = sanitizedEpisodes,
        )
    }

    suspend fun exportDiagnosticPack(
        engine: MilocoEngine,
        appVersion: String,
        llmHealthState: String,
        driverAuthHealthState: String,
        userFeedbackNote: String = "",
        maxEpisodes: Int = 30,
        includeRecentEpisodes: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
    ): AnonymizedDiagnosticPack {
        val ov = engine.overview(nowMs)
        val world = engine.worldSummary()
        val billing = engine.store.getTokenBillingSummary(nowMs)
        val flywheel = if (includeRecentEpisodes) {
            exportDataset(engine, maxEpisodes = maxEpisodes, nowMs = nowMs)
        } else {
            AnonymizedEvalDataset(
                exportedAtMs = nowMs,
                episodeCount = 0,
                episodes = emptyList(),
            )
        }
        // Redact roster member names/IDs/phones/keys + homeName + tokens/emails/IPs/UIDs consistently!
        val scrub = buildScrubber(world)
        val scrubbedFeedback = scrub(userFeedbackNote.trim())
        return AnonymizedDiagnosticPack(
            exportedAtMs = nowMs,
            appVersion = appVersion,
            hostRunState = ov.hostRunState.name,
            thermalStage = ov.thermalStage.name,
            perceptionPaused = ov.perceptionPaused,
            disturbanceSensitivity = ov.disturbanceSensitivity.name,
            llmHealthState = llmHealthState,
            driverAuthHealthState = driverAuthHealthState,
            deviceCount = world.rooms.sumOf { it.devices.size },
            cameraCount = world.topology.cameras.size,
            todayTotalTokens = billing.todayTotalTokens,
            last7dCacheHitPercent = (billing.last7dCacheHitRate * 100f).toInt(),
            flywheel = flywheel,
            userFeedbackNote = scrubbedFeedback,
        )
    }
}
