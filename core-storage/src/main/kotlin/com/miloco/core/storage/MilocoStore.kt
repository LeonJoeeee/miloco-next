package com.miloco.core.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.miloco.core.domain.ActionLedgerEntry
import com.miloco.core.domain.ActionLedgerStatus
import com.miloco.core.domain.AmbientLogEntry
import com.miloco.core.domain.ApplianceState
import com.miloco.core.domain.CooldownSummary
import com.miloco.core.domain.DeviceInfo
import com.miloco.core.domain.DreamingReport
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.EmergencyRecord
import com.miloco.core.domain.EmergencyStatus
import com.miloco.core.domain.EpisodeRecord
import com.miloco.core.domain.EpisodeState
import com.miloco.core.domain.FusedContextPacket
import com.miloco.core.domain.HandoverBriefing
import com.miloco.core.domain.HostRunState
import com.miloco.core.domain.HouseMode
import com.miloco.core.domain.HouseholdProfile
import com.miloco.core.domain.HouseholdRoster
import com.miloco.core.domain.KV_HOUSEHOLD_PROFILE
import com.miloco.core.domain.KV_LAST_DREAMING_REPORT
import com.miloco.core.domain.LivingSituationState
import com.miloco.core.domain.MediaRef
import com.miloco.core.domain.MemoryCategory
import com.miloco.core.domain.MemoryEntry
import com.miloco.core.domain.MemorySourceKind
import com.miloco.core.domain.MemoryTier
import com.miloco.core.domain.MiHomeRuleProposal
import com.miloco.core.domain.MilocoException
import com.miloco.core.domain.Modality
import com.miloco.core.domain.ModelBillingBreakdown
import com.miloco.core.domain.OverrideRecord
import com.miloco.core.domain.PendingApproval
import com.miloco.core.domain.PerceptEvent
import com.miloco.core.domain.PerceptEventInput
import com.miloco.core.domain.Salience
import com.miloco.core.domain.ScheduledReminder
import com.miloco.core.domain.SemanticWatchRule
import com.miloco.core.domain.SessionToolExchange
import com.miloco.core.domain.SessionTurnEntry
import kotlinx.serialization.builtins.ListSerializer
import com.miloco.core.domain.SpatialTopology
import com.miloco.core.domain.StorageMaintenanceReport
import com.miloco.core.domain.TokenBillingSummary
import com.miloco.core.domain.TokenUsageRecord
import com.miloco.core.domain.TurnDecision
import java.io.Closeable
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/** A bounded newest-first UI page. The previous conversation is fetched only when the resident expands it. */
@Serializable
data class ChatEpisodePage(
    val episodes: List<EpisodeRecord> = emptyList(),
    val boundaryId: String? = null,
    val historyCount: Int = 0,
)

private const val CLEAR_CANDIDATE = "(instr(record_json, '\"session:clear') > 0)"
private const val CLEAR_BOUNDARY = "(json_extract(record_json, '$.triggerEventId') = 'session:clear' OR " +
    "EXISTS (SELECT 1 FROM json_each(episodes.record_json, '$.actionsTaken') WHERE value = 'session:clear'))"
private const val CHAT_CONTENT = "(nullif(trim(json_extract(record_json, '$.userPrompt')), '') IS NOT NULL OR " +
    "json_extract(record_json, '$.audioRefId') IS NOT NULL)"
private val legacyClearCommands = setOf("/clear", "/reset", "/清空", "/新对话")
private val legacyClearReceipt = Regex("""session:clear\([0-9]+\)""")

private fun EpisodeRecord.marksClearBoundary(): Boolean {
    if (triggerEventId == "session:clear" || "session:clear" in actionsTaken) return true
    val command = userPrompt?.trim()?.takeWhile { !it.isWhitespace() }?.lowercase()
    return decision == TurnDecision.ACTED && modelUsed == "system:slash-command" &&
        command in legacyClearCommands && actionsTaken.any(legacyClearReceipt::matches)
}

data class DreamingMemoryCommit(
    val upserts: List<MemoryEntry>,
    val deleteIds: Collection<String>,
    val report: DreamingReport,
)

@Serializable
data class HomeSnapshotPayload(
    val homeEpoch: Long = 1L,
    val sourceHostInstanceId: String,
    val topology: SpatialTopology,
    val roster: HouseholdRoster,
    val houseMode: HouseMode,
    val egressPolicy: EgressPolicy = EgressPolicy(),
    val devices: List<DeviceInfo>,
    val recentOverrides: List<OverrideRecord> = emptyList(),
    val activeCooldowns: List<CooldownSummary> = emptyList(),
    val memories: List<MemoryEntry> = emptyList(),
)

@Serializable
data class HomeSnapshot(
    val schemaVersion: Int = 1,
    val exportedAtMs: Long,
    val checksumSha256: String,
    val payload: HomeSnapshotPayload,
)

data class VerifiedHomeSnapshot(
    val snapshot: HomeSnapshot,
    val legacyMaskedCameraIds: List<String>,
)

@Serializable
data class MemorySearchHit(
    val memoryId: String,
    val tier: String,
    val roomId: String?,
    val content: String,
    val category: MemoryCategory = MemoryCategory.GENERAL,
    val subjectName: String? = null,
    val adultOnly: Boolean = false,
    val sourceNoteIds: List<String> = emptyList(),
    val consolidatedByDreamingAtMs: Long? = null,
    val expiresAtMs: Long? = null,
)

/**
 * Thread-safe SQLite store backed by Google's `androidx.sqlite:sqlite-bundled`,
 * guaranteeing identical modern SQLite C engine (WAL + FTS5 + JSON1 + busy_timeout=5000)
 * across JVM tests on Linux hosts and every Android 10-15 / HyperOS ROM.
 *
 * Uses a single coroutine `Mutex` over a dedicated connection so concurrent coroutines
 * never collide on non-thread-safe native `SQLiteConnection` handles or trigger `SQLITE_BUSY`.
 */
class MilocoStore private constructor(
    private val connection: SQLiteConnection,
) : Closeable {
    private val dbMutex = Mutex()
    private val snapshotMutex = Mutex()

    /** A short group of store operations that must all refer to the same imported home. */
    suspend fun <T> withStableHousehold(block: suspend () -> T): T = snapshotMutex.withLock { block() }

    companion object {
        private const val MEMORY_HIT_COLUMNS = """m.memory_id, m.tier, m.room_id, m.content,
            m.category, m.subject_name, m.adult_only, m.source_note_ids_json, m.consolidated_by_dreaming_at_ms, m.expires_at_ms"""

        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }

        private val linuxStdCppPreloaded = java.util.concurrent.atomic.AtomicBoolean(false)

        /**
         * `androidx.sqlite:sqlite-bundled-jvm` (`libsqliteJni.so` on Linux x86_64) statically links an
         * older `libstdc++` that exports `STB_GNU_UNIQUE` `std::num_get::id` facet symbols globally.
         * If `libsqliteJni.so` loads BEFORE the system `libstdc++.so.6`, subsequent JNI libraries
         * (`libllama.so`, `libmiloco_native_inference.so`) crash with SIGSEGV inside `std::ifstream`.
         * Preloading the host's `libstdc++.so.6` first ensures system facet IDs win the unique table.
         */
        private fun ensureLinuxSystemLibStdCppPreloaded() {
            if (!linuxStdCppPreloaded.compareAndSet(false, true)) return
            val osName = System.getProperty("os.name").orEmpty()
            val vmName = System.getProperty("java.vm.name").orEmpty()
            val vendor = System.getProperty("java.vendor").orEmpty()
            if (!osName.contains("Linux", ignoreCase = true) ||
                vmName.contains("Dalvik", ignoreCase = true) ||
                vendor.contains("Android", ignoreCase = true)
            ) {
                return
            }
            val candidates = listOf(
                "/lib/x86_64-linux-gnu/libstdc++.so.6",
                "/usr/lib/x86_64-linux-gnu/libstdc++.so.6",
                "/lib/aarch64-linux-gnu/libstdc++.so.6",
                "/usr/lib/aarch64-linux-gnu/libstdc++.so.6",
                "/usr/lib64/libstdc++.so.6",
                "/usr/lib/libstdc++.so.6",
            )
            for (path in candidates) {
                val f = File(path)
                if (f.isFile) {
                    runCatching { System.load(f.absolutePath) }
                    return
                }
            }
        }

        fun openFile(file: File): MilocoStore {
            ensureLinuxSystemLibStdCppPreloaded()
            file.parentFile?.mkdirs()
            val conn = BundledSQLiteDriver().open(file.absolutePath)
            return MilocoStore(conn).also { it.initSchemaSync() }
        }

        fun openInMemory(): MilocoStore {
            ensureLinuxSystemLibStdCppPreloaded()
            val conn = BundledSQLiteDriver().open(":memory:")
            return MilocoStore(conn).also { it.initSchemaSync() }
        }

        fun sha256Hex(input: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input)
            return digest.joinToString("") { "%02x".format(it) }
        }

        fun sha256Hex(text: String): String = sha256Hex(text.encodeToByteArray())

        fun buildSnapshot(payload: HomeSnapshotPayload, nowMs: Long = System.currentTimeMillis()): HomeSnapshot {
            val canonical = json.encodeToString(payload).encodeToByteArray()
            return HomeSnapshot(
                schemaVersion = 1,
                exportedAtMs = nowMs,
                checksumSha256 = sha256Hex(canonical),
                payload = payload,
            )
        }

        fun decodeVerifiedSnapshot(raw: String): VerifiedHomeSnapshot {
            val snapshot = try {
                json.parseToJsonElement(raw) as? JsonObject
            } catch (_: SerializationException) {
                null
            } ?: throw MilocoException.InvalidSnapshot("快照 JSON 格式无效")
            return decodeVerifiedSnapshot(snapshot)
        }

        fun decodeVerifiedSnapshot(raw: JsonObject): VerifiedHomeSnapshot {
            val schemaVersion = raw["schemaVersion"]?.let { (it as? JsonPrimitive)?.intOrNull }
            if ("schemaVersion" in raw && schemaVersion != 1) {
                throw MilocoException.InvalidSnapshot("不支持的 schemaVersion=$schemaVersion")
            }
            val rawPayload = raw["payload"] as? JsonObject
                ?: throw MilocoException.InvalidSnapshot("快照 payload 格式无效")
            val checksum = (raw["checksumSha256"] as? JsonPrimitive)?.takeIf { it.isString }?.content

            // Compact the original JSON using the export codec so retired fields remain covered by the checksum.
            if (sha256Hex(json.encodeToString(rawPayload)) != checksum) {
                throw MilocoException.InvalidSnapshot("SHA-256 校验和不匹配")
            }

            val snapshot = try {
                json.decodeFromJsonElement(HomeSnapshot.serializer(), raw)
            } catch (_: IllegalArgumentException) {
                throw MilocoException.InvalidSnapshot("快照内容格式无效")
            }
            val payload = snapshot.payload
            val rawTopology = rawPayload.getValue("topology").jsonObject
            val affectedCameraIds = legacyMaskedCameraIds(payload.topology, rawTopology, payload.egressPolicy)
            val migrated = if (affectedCameraIds.isEmpty()) payload else payload.copy(
                egressPolicy = payload.egressPolicy.copy(allowKeyframeEgress = false),
            )
            return VerifiedHomeSnapshot(buildSnapshot(migrated, snapshot.exportedAtMs), affectedCameraIds)
        }

        private fun legacyMaskedCameraIds(
            topology: SpatialTopology,
            rawTopology: JsonObject,
            policy: EgressPolicy?,
        ): List<String> {
            if (policy?.allowKeyframeEgress != true) return emptyList()
            val rawCameras = rawTopology.getValue("cameras").jsonArray
            return topology.cameras.zip(rawCameras).mapNotNull { (camera, rawCamera) ->
                val masks = rawCamera.jsonObject["privacyMasks"] as? JsonArray
                camera.id.takeIf { !masks.isNullOrEmpty() }
            }
        }

        fun verifySnapshot(snapshot: HomeSnapshot) {
            if (snapshot.schemaVersion != 1) {
                throw MilocoException.InvalidSnapshot("不支持的 schemaVersion=${snapshot.schemaVersion}")
            }
            val canonical = json.encodeToString(snapshot.payload).encodeToByteArray()
            val actual = sha256Hex(canonical)
            if (actual == snapshot.checksumSha256) return

            // Backward-compatibility across v3.1..v3.4 snapshots (older schemas omitted `perceptionPrompt`,
            // `propertyLabels`, `writableProperties`, and/or `model` defaults):
            for (stripCameraPrompt in listOf(false, true)) {
                for (stripV33Labels in listOf(false, true)) {
                    for (stripV32Fields in listOf(false, true)) {
                        if (!stripCameraPrompt && !stripV33Labels && !stripV32Fields) continue
                        val candidate = buildLegacyCanonicalPayloadJson(
                            payload = snapshot.payload,
                            stripCameraPrompt = stripCameraPrompt,
                            stripV33Labels = stripV33Labels,
                            stripV32Fields = stripV32Fields,
                        ).encodeToByteArray()
                        if (sha256Hex(candidate) == snapshot.checksumSha256) return
                    }
                }
            }

            throw MilocoException.InvalidSnapshot("SHA-256 校验和不匹配")
        }

        private fun buildLegacyCanonicalPayloadJson(
            payload: HomeSnapshotPayload,
            stripCameraPrompt: Boolean,
            stripV33Labels: Boolean,
            stripV32Fields: Boolean,
        ): String {
            val root = json.encodeToJsonElement(HomeSnapshotPayload.serializer(), payload).jsonObject
            val updatedRoot = LinkedHashMap<String, JsonElement>(root.size).apply { putAll(root) }

            val topoEl = root["topology"] as? JsonObject
            val camsEl = topoEl?.get("cameras") as? JsonArray
            if (stripCameraPrompt && topoEl != null && camsEl != null) {
                val strippedCams = JsonArray(
                    camsEl.map { item ->
                        val obj = item.jsonObject
                        val filtered = LinkedHashMap<String, JsonElement>(obj.size)
                        for ((k, v) in obj) {
                            val isDefaultPrompt = k == "perceptionPrompt" && v is JsonPrimitive && v.isString && v.content.isEmpty()
                            if (!isDefaultPrompt) filtered[k] = v
                        }
                        JsonObject(filtered)
                    },
                )
                val nextTopo = LinkedHashMap<String, JsonElement>(topoEl.size).apply {
                    putAll(topoEl)
                    put("cameras", strippedCams)
                }
                updatedRoot["topology"] = JsonObject(nextTopo)
            }

            val devicesEl = root["devices"] as? JsonArray
            if (devicesEl != null && (stripV33Labels || stripV32Fields)) {
                val strippedDevices = JsonArray(
                    devicesEl.map { item ->
                        val obj = item.jsonObject
                        val filtered = LinkedHashMap<String, JsonElement>(obj.size)
                        for ((k, v) in obj) {
                            val isDefaultLabels = stripV33Labels && k == "propertyLabels" && v is JsonObject && v.isEmpty()
                            val isDefaultWritable = stripV32Fields && k == "writableProperties" && v is JsonArray && v.isEmpty()
                            val isDefaultModel = stripV32Fields && k == "model" && v is JsonPrimitive && v.isString && v.content.isEmpty()
                            if (!isDefaultLabels && !isDefaultWritable && !isDefaultModel) {
                                filtered[k] = v
                            }
                        }
                        JsonObject(filtered)
                    },
                )
                updatedRoot["devices"] = strippedDevices
            }
            return json.encodeToString(JsonObject.serializer(), JsonObject(updatedRoot))
        }
    }

    private fun migrateMemoryColumns() = inTransaction {
        val columns = buildSet {
            connection.prepare("PRAGMA table_info(memories)").use { stmt ->
                while (stmt.step()) add(stmt.getText(1))
            }
        }
        val backfills = mutableListOf<String>()
        fun addColumn(name: String, declaration: String, legacyValue: String? = null) {
            if (name in columns) return
            connection.execSQL("ALTER TABLE memories ADD COLUMN $name $declaration")
            if (legacyValue != null) backfills += "$name = $legacyValue"
        }
        addColumn("entry_json", "TEXT")
        addColumn("expires_at_ms", "INTEGER", "json_extract(entry_json, '$.expiresAtMs')")
        addColumn("category", "TEXT NOT NULL DEFAULT 'GENERAL'", "coalesce(json_extract(entry_json, '$.category'), 'GENERAL')")
        addColumn("subject_name", "TEXT", "json_extract(entry_json, '$.subjectName')")
        addColumn("adult_only", "INTEGER NOT NULL DEFAULT 0", "coalesce(json_extract(entry_json, '$.adultOnly'), 0)")
        addColumn("source_note_ids_json", "TEXT NOT NULL DEFAULT '[]'", "coalesce(json_extract(entry_json, '$.sourceNoteIds'), '[]')")
        addColumn("consolidated_by_dreaming_at_ms", "INTEGER", "json_extract(entry_json, '$.consolidatedByDreamingAtMs')")
        if (backfills.isNotEmpty()) {
            connection.execSQL("UPDATE memories SET ${backfills.joinToString()} WHERE json_valid(entry_json)")
        }
        classifyLegacyWorkingNotesRaw()
    }

    /** Match both the producer's ID format and content prefix. Other working observations may be public. */
    private fun classifyLegacyWorkingNotesRaw() {
        connection.execSQL("""
            UPDATE memories SET adult_only = 1
            WHERE tier = 'WORKING' AND adult_only = 0 AND memory_id GLOB 'mem_silent_*'
              AND instr(content, '[环境静默感知] ') = 1
        """.trimIndent())
        connection.execSQL("""
            UPDATE memories SET category = 'EPISODE_ARCHIVE', adult_only = 1
            WHERE tier = 'WORKING' AND category = 'GENERAL' AND memory_id GLOB 'diary_[0-9]*_[0-9]*'
              AND instr(content, '阶段家庭情景归档 (#1..#') = 1
        """.trimIndent())
    }

    private fun initSchemaSync() {
        // Set incremental auto_vacuum BEFORE creating tables on fresh DBs so 7x24 hosts reclaim space safely!
        runCatching { connection.execSQL("PRAGMA auto_vacuum = INCREMENTAL;") }
        connection.execSQL("PRAGMA journal_mode = WAL;")
        connection.execSQL("PRAGMA synchronous = NORMAL;")
        connection.execSQL("PRAGMA foreign_keys = ON;")
        connection.execSQL("PRAGMA busy_timeout = 5000;")

        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS events (
                ingest_seq INTEGER PRIMARY KEY AUTOINCREMENT,
                event_time_ms INTEGER NOT NULL,
                ingested_at_ms INTEGER NOT NULL,
                room_id TEXT,
                modality TEXT NOT NULL,
                salience TEXT NOT NULL,
                source TEXT NOT NULL,
                summary TEXT NOT NULL,
                payload_json TEXT NOT NULL,
                media_ref_json TEXT
            );
            """.trimIndent(),
        )
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_events_event_time ON events(event_time_ms);",
        )
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS wakes (
                wake_id TEXT PRIMARY KEY,
                created_at_ms INTEGER NOT NULL,
                butler_from_seq INTEGER NOT NULL,
                to_seq INTEGER NOT NULL,
                packet_json TEXT NOT NULL
            );
            """.trimIndent(),
        )
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS overrides (
                id TEXT PRIMARY KEY,
                detected_at_ms INTEGER NOT NULL,
                device_id TEXT NOT NULL,
                property TEXT NOT NULL,
                record_json TEXT NOT NULL
            );
            """.trimIndent(),
        )
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS action_ledger (
                base_butler_seq INTEGER NOT NULL,
                action_kind TEXT NOT NULL,
                target_key TEXT NOT NULL,
                target_value_json TEXT NOT NULL,
                status TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                PRIMARY KEY (base_butler_seq, action_kind, target_key)
            );
            """.trimIndent(),
        )
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS pending_approvals (
                token TEXT PRIMARY KEY,
                expires_at_ms INTEGER NOT NULL,
                approval_json TEXT NOT NULL
            );
            """.trimIndent(),
        )
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS memories (
                memory_id TEXT PRIMARY KEY,
                tier TEXT NOT NULL,
                room_id TEXT,
                content TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                entry_json TEXT,
                expires_at_ms INTEGER,
                category TEXT NOT NULL DEFAULT 'GENERAL',
                subject_name TEXT,
                adult_only INTEGER NOT NULL DEFAULT 0,
                source_note_ids_json TEXT NOT NULL DEFAULT '[]',
                consolidated_by_dreaming_at_ms INTEGER
            );
            """.trimIndent(),
        )
        migrateMemoryColumns()
        connection.execSQL(
            """
            CREATE VIRTUAL TABLE IF NOT EXISTS memories_fts USING fts5(
                memory_id UNINDEXED,
                tier UNINDEXED,
                room_id,
                raw_content UNINDEXED,
                indexed_tokens
            );
            """.trimIndent(),
        )
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS episodes (
                episode_id TEXT PRIMARY KEY,
                room_id TEXT,
                state TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                record_json TEXT NOT NULL
            );
            """.trimIndent(),
        )
        // SQLite orders equal index keys by rowid. Both partial indexes support an indexed rowid range scan.
        connection.execSQL("CREATE INDEX IF NOT EXISTS idx_session_boundaries ON episodes($CLEAR_CANDIDATE) WHERE $CLEAR_CANDIDATE = 1")
        connection.execSQL("CREATE INDEX IF NOT EXISTS idx_chat_timeline ON episodes($CHAT_CONTENT) WHERE $CHAT_CONTENT = 1")
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS pending_emergencies (
                emergency_id TEXT PRIMARY KEY,
                status TEXT NOT NULL,
                deadline_ms INTEGER NOT NULL,
                created_at_ms INTEGER NOT NULL,
                record_json TEXT NOT NULL
            );
            """.trimIndent(),
        )
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS mihome_proposals (
                proposal_id TEXT PRIMARY KEY,
                created_at_ms INTEGER NOT NULL,
                record_json TEXT NOT NULL
            );
            """.trimIndent(),
        )
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS ambient_logs (
                log_id TEXT PRIMARY KEY,
                day_key TEXT NOT NULL,
                room_id TEXT NOT NULL,
                room_name TEXT NOT NULL DEFAULT '',
                started_at_ms INTEGER NOT NULL,
                ended_at_ms INTEGER NOT NULL,
                summary_text TEXT NOT NULL,
                adult_only INTEGER NOT NULL DEFAULT 0,
                dreamed_at_ms INTEGER,
                created_at_ms INTEGER NOT NULL
            );
            """.trimIndent(),
        )
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_ambient_logs_day_ended ON ambient_logs(day_key, ended_at_ms);",
        )
        connection.execSQL(
            """
            CREATE VIRTUAL TABLE IF NOT EXISTS ambient_logs_fts USING fts5(
                log_id UNINDEXED,
                day_key UNINDEXED,
                room_id,
                summary_text UNINDEXED,
                indexed_tokens
            );
            """.trimIndent(),
        )
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS session_turns (
                turn_seq INTEGER PRIMARY KEY AUTOINCREMENT,
                episode_id TEXT NOT NULL,
                created_at_ms INTEGER NOT NULL,
                est_tokens INTEGER NOT NULL,
                user_delta_text TEXT NOT NULL,
                assistant_summary_text TEXT NOT NULL,
                tool_exchanges_json TEXT,
                input_channel TEXT,
                source_room_id TEXT,
                audio_ref_id TEXT,
                audio_duration_ms INTEGER NOT NULL DEFAULT 0,
                audio_transcript_hint TEXT,
                used_private_context INTEGER NOT NULL DEFAULT 0,
                captured_local_only_audio INTEGER NOT NULL DEFAULT 1
            );
            """.trimIndent(),
        )
        inTransaction {
            val columns = buildSet {
                connection.prepare("PRAGMA table_info(session_turns)").use { stmt ->
                    while (stmt.step()) add(stmt.getText(1))
                }
            }
            val migrations = mapOf(
                "tool_exchanges_json" to "TEXT",
                "input_channel" to "TEXT",
                "source_room_id" to "TEXT",
                "audio_ref_id" to "TEXT",
                "audio_duration_ms" to "INTEGER NOT NULL DEFAULT 0",
                "audio_transcript_hint" to "TEXT",
                "used_private_context" to "INTEGER NOT NULL DEFAULT 0",
                "captured_local_only_audio" to "INTEGER NOT NULL DEFAULT 1",
            )
            for ((column, type) in migrations) {
                if (column !in columns) {
                    connection.execSQL("ALTER TABLE session_turns ADD COLUMN $column $type;")
                }
            }
        }
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS kv_state (
                key TEXT PRIMARY KEY,
                value_json TEXT NOT NULL
            );
            """.trimIndent(),
        )
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS scheduled_reminders (
                reminder_id TEXT PRIMARY KEY,
                enabled INTEGER NOT NULL,
                next_trigger_at_ms INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                reminder_json TEXT NOT NULL
            );
            """.trimIndent(),
        )
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS semantic_watches (
                watch_id TEXT PRIMARY KEY,
                enabled INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                watch_json TEXT NOT NULL
            );
            """.trimIndent(),
        )
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS token_usage_raw (
                record_id TEXT PRIMARY KEY,
                recorded_at_ms INTEGER NOT NULL,
                day_key TEXT NOT NULL,
                model_id TEXT NOT NULL,
                prompt_tokens INTEGER NOT NULL,
                cached_prompt_tokens INTEGER NOT NULL,
                completion_tokens INTEGER NOT NULL,
                total_tokens INTEGER NOT NULL,
                estimated_cost_usd REAL NOT NULL
            );
            """.trimIndent(),
        )
        connection.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_token_raw_ts ON token_usage_raw(recorded_at_ms);",
        )
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS token_usage_daily (
                day_key TEXT NOT NULL,
                model_id TEXT NOT NULL,
                turn_count INTEGER NOT NULL,
                prompt_tokens INTEGER NOT NULL,
                cached_prompt_tokens INTEGER NOT NULL,
                completion_tokens INTEGER NOT NULL,
                total_tokens INTEGER NOT NULL,
                estimated_cost_usd REAL NOT NULL,
                PRIMARY KEY (day_key, model_id)
            );
            """.trimIndent(),
        )
    }

    override fun close() {
        connection.close()
    }

    suspend fun appendEvent(
        input: PerceptEventInput,
        ingestedAtMs: Long = System.currentTimeMillis(),
    ): PerceptEvent = dbMutex.withLock {
        appendEventRaw(input, ingestedAtMs)
    }

    suspend fun updateEventSummary(ingestSeq: Long, summary: String): Boolean = dbMutex.withLock {
        if (ingestSeq <= 0L || summary.isBlank()) return@withLock false
        connection.prepare("UPDATE events SET summary = ? WHERE ingest_seq = ?").use { stmt ->
            stmt.bindText(1, summary)
            stmt.bindLong(2, ingestSeq)
            stmt.step()
        }
        true
    }

    private fun appendEventRaw(input: PerceptEventInput, ingestedAtMs: Long): PerceptEvent {
        val payloadJson = json.encodeToString(JsonObject.serializer(), input.payload)
        val mediaJson = input.mediaRef?.let { json.encodeToString(MediaRef.serializer(), it) }

        connection.prepare(
            """
            INSERT INTO events (
                event_time_ms, ingested_at_ms, room_id, modality, salience,
                source, summary, payload_json, media_ref_json
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindLong(1, input.eventTimeMs)
            stmt.bindLong(2, ingestedAtMs)
            if (input.roomId != null) stmt.bindText(3, input.roomId!!) else stmt.bindNull(3)
            stmt.bindText(4, input.modality.name)
            stmt.bindText(5, input.salience.name)
            stmt.bindText(6, input.source)
            stmt.bindText(7, input.summary)
            stmt.bindText(8, payloadJson)
            if (mediaJson != null) stmt.bindText(9, mediaJson) else stmt.bindNull(9)
            stmt.step()
        }

        val seq = connection.prepare("SELECT last_insert_rowid()").use { stmt ->
            check(stmt.step())
            stmt.getLong(0)
        }

        return PerceptEvent(
            ingestSeq = seq,
            eventTimeMs = input.eventTimeMs,
            ingestedAtMs = ingestedAtMs,
            roomId = input.roomId,
            modality = input.modality,
            salience = input.salience,
            source = input.source,
            summary = input.summary,
            payload = input.payload,
            mediaRef = input.mediaRef,
        )
    }

    suspend fun eventsInSeqRange(
        afterSeqExclusive: Long,
        upToSeqInclusive: Long = Long.MAX_VALUE,
        limit: Int = 500,
    ): List<PerceptEvent> = dbMutex.withLock {
        connection.prepare(
            """
            SELECT ingest_seq, event_time_ms, ingested_at_ms, room_id, modality, salience,
                   source, summary, payload_json, media_ref_json
            FROM events
            WHERE ingest_seq > ? AND ingest_seq <= ?
            ORDER BY ingest_seq ASC
            LIMIT ?
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindLong(1, afterSeqExclusive)
            stmt.bindLong(2, upToSeqInclusive)
            stmt.bindLong(3, limit.toLong())
            val out = ArrayList<PerceptEvent>()
            while (stmt.step()) {
                out.add(readEventRow(stmt))
            }
            out
        }
    }

    /**
     * Returns the NEWEST `limit` events in `(afterSeqExclusive..upToSeqInclusive]` in chronological (`ASC`) order,
     * ensuring causal lookback in busy homes always preserves the latest lead-up right before `butlerFrom`!
     */
    suspend fun tailEventsInSeqRange(
        afterSeqExclusive: Long,
        upToSeqInclusive: Long,
        limit: Int = 120,
    ): List<PerceptEvent> = dbMutex.withLock {
        connection.prepare(
            """
            SELECT ingest_seq, event_time_ms, ingested_at_ms, room_id, modality, salience,
                   source, summary, payload_json, media_ref_json
            FROM events
            WHERE ingest_seq > ? AND ingest_seq <= ?
            ORDER BY ingest_seq DESC
            LIMIT ?
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindLong(1, afterSeqExclusive)
            stmt.bindLong(2, upToSeqInclusive)
            stmt.bindLong(3, limit.toLong())
            val out = ArrayList<PerceptEvent>()
            while (stmt.step()) {
                out.add(readEventRow(stmt))
            }
            out.asReversed()
        }
    }

    /**
     * Recovers ALL unconsumed `SAFETY_ALERT` and `URGENT` sequence numbers after `afterSeqExclusive`,
     * regardless of how many passive telemetry heartbeats sit ahead of them!
     */
    suspend fun unconsumedPrioritySeqs(afterSeqExclusive: Long): Pair<List<Long>, List<Long>> = dbMutex.withLock {
        connection.prepare(
            """
            SELECT ingest_seq, salience
            FROM events
            WHERE ingest_seq > ? AND salience IN ('SAFETY_ALERT', 'URGENT')
            ORDER BY ingest_seq ASC
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindLong(1, afterSeqExclusive)
            val safety = ArrayList<Long>()
            val urgent = ArrayList<Long>()
            while (stmt.step()) {
                val seq = stmt.getLong(0)
                when (stmt.getText(1)) {
                    Salience.SAFETY_ALERT.name -> safety.add(seq)
                    Salience.URGENT.name -> urgent.add(seq)
                }
            }
            safety to urgent
        }
    }

    /**
     * Finds the causal lookback lower-bound sequence (`ingest_seq - 1` of earliest event `>= sinceTimeMs`),
     * allowing Interval B `[lookbackStart..butlerSeq]` to surface recent already-read lead-up context.
     */
    suspend fun seqBeforeTime(sinceTimeMs: Long, fallbackSeq: Long): Long = dbMutex.withLock {
        connection.prepare(
            "SELECT MIN(ingest_seq) FROM events WHERE event_time_ms >= ?",
        ).use { stmt ->
            stmt.bindLong(1, sinceTimeMs)
            if (stmt.step() && !stmt.isNull(0)) {
                (stmt.getLong(0) - 1L).coerceAtLeast(0L)
            } else {
                fallbackSeq
            }
        }
    }

    suspend fun listRecentEvents(limit: Int): List<PerceptEvent> = dbMutex.withLock {
        connection.prepare(
            """
            SELECT ingest_seq, event_time_ms, ingested_at_ms, room_id, modality, salience,
                   source, summary, payload_json, media_ref_json
            FROM events
            ORDER BY ingest_seq DESC
            LIMIT ?
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindLong(1, limit.toLong())
            val out = ArrayList<PerceptEvent>()
            while (stmt.step()) {
                out.add(readEventRow(stmt))
            }
            out
        }
    }

    /**
     * Queries the newest `limit` events inside `[startTimeMsInclusive..endTimeMsInclusive]` in chronological (`ASC`) order,
     * ensuring flywheel episode export aligns each historical episode's trigger events even after hundreds of newer heartbeats.
     */
    suspend fun eventsInTimeWindow(
        startTimeMsInclusive: Long,
        endTimeMsInclusive: Long,
        limit: Int = 20,
    ): List<PerceptEvent> = dbMutex.withLock {
        connection.prepare(
            """
            SELECT ingest_seq, event_time_ms, ingested_at_ms, room_id, modality, salience,
                   source, summary, payload_json, media_ref_json
            FROM events
            WHERE event_time_ms >= ? AND event_time_ms <= ?
            ORDER BY event_time_ms DESC, ingest_seq DESC
            LIMIT ?
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindLong(1, startTimeMsInclusive)
            stmt.bindLong(2, endTimeMsInclusive)
            stmt.bindLong(3, limit.toLong())
            val out = ArrayList<PerceptEvent>()
            while (stmt.step()) {
                out.add(readEventRow(stmt))
            }
            out.asReversed()
        }
    }

    suspend fun latestIngestSeq(): Long = dbMutex.withLock {
        queryLatestIngestSeqRaw()
    }

    private fun queryLatestIngestSeqRaw(): Long =
        connection.prepare("SELECT MAX(ingest_seq) FROM events").use { stmt ->
            if (stmt.step() && !stmt.isNull(0)) stmt.getLong(0) else 0L
        }

    /**
     * Advances ONLY `gate_seq` (leaving `butler_seq` untouched so skipped lead-up events remain
     * available as causal context when Tier 2 wakes later).
     */
    suspend fun commitGateCursor(newGateSeq: Long, gateChecksCount: Int) = dbMutex.withLock {
        inTransaction {
            upsertKvRaw("gate_seq", newGateSeq.toString())
            upsertKvRaw("total_gate_checks", gateChecksCount.toString())
        }
    }

    /**
     * Atomically commits a Tier 2 Butler wake packet AND advances both `butler_seq` and `gate_seq`.
     */
    suspend fun commitButlerWakeAndCursors(packet: FusedContextPacket, newGateSeq: Long) = dbMutex.withLock {
        val packetJson = json.encodeToString(FusedContextPacket.serializer(), packet)
        inTransaction {
            connection.prepare(
                """
                INSERT OR REPLACE INTO wakes (wake_id, created_at_ms, butler_from_seq, to_seq, packet_json)
                VALUES (?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { stmt ->
                stmt.bindText(1, packet.wakeId)
                stmt.bindLong(2, packet.createdAtMs)
                stmt.bindLong(3, packet.butlerFromSeq)
                stmt.bindLong(4, packet.toSeq)
                stmt.bindText(5, packetJson)
                stmt.step()
            }
            upsertKvRaw("butler_seq", packet.toSeq.toString())
            upsertKvRaw("gate_seq", maxOf(newGateSeq, packet.toSeq).toString())
        }
    }

    suspend fun countWakes(): Int = dbMutex.withLock {
        connection.prepare("SELECT COUNT(*) FROM wakes").use { stmt ->
            if (stmt.step()) stmt.getLong(0).toInt() else 0
        }
    }

    suspend fun listRecentWakes(limit: Int): List<FusedContextPacket> = dbMutex.withLock {
        connection.prepare(
            "SELECT packet_json FROM wakes ORDER BY created_at_ms DESC LIMIT ?",
        ).use { stmt ->
            stmt.bindLong(1, limit.toLong())
            val out = ArrayList<FusedContextPacket>()
            while (stmt.step()) {
                out.add(json.decodeFromString(FusedContextPacket.serializer(), stmt.getText(0)))
            }
            out
        }
    }

    suspend fun saveOverride(record: OverrideRecord) = dbMutex.withLock {
        val encoded = json.encodeToString(OverrideRecord.serializer(), record)
        connection.prepare(
            """
            INSERT OR REPLACE INTO overrides (id, detected_at_ms, device_id, property, record_json)
            VALUES (?, ?, ?, ?, ?)
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindText(1, record.id)
            stmt.bindLong(2, record.detectedAtMs)
            stmt.bindText(3, record.deviceId)
            stmt.bindText(4, record.property)
            stmt.bindText(5, encoded)
            stmt.step()
        }
    }

    suspend fun listRecentOverrides(limit: Int): List<OverrideRecord> = dbMutex.withLock {
        connection.prepare(
            "SELECT record_json FROM overrides ORDER BY detected_at_ms DESC LIMIT ?",
        ).use { stmt ->
            stmt.bindLong(1, limit.toLong())
            val out = ArrayList<OverrideRecord>()
            while (stmt.step()) {
                out.add(json.decodeFromString(OverrideRecord.serializer(), stmt.getText(0)))
            }
            out
        }
    }

    suspend fun upsertActionLedger(entry: ActionLedgerEntry) = dbMutex.withLock {
        val valJson = json.encodeToString(JsonElement.serializer(), entry.targetValue)
        connection.prepare(
            """
            INSERT OR REPLACE INTO action_ledger (
                base_butler_seq, action_kind, target_key, target_value_json, status, updated_at_ms
            ) VALUES (?, ?, ?, ?, ?, ?)
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindLong(1, entry.baseButlerSeq)
            stmt.bindText(2, entry.actionKind)
            stmt.bindText(3, entry.targetKey)
            stmt.bindText(4, valJson)
            stmt.bindText(5, entry.status.name)
            stmt.bindLong(6, entry.updatedAtMs)
            stmt.step()
        }
    }

    suspend fun getActionLedger(
        baseButlerSeq: Long,
        actionKind: String,
        targetKey: String,
    ): ActionLedgerEntry? = dbMutex.withLock {
        connection.prepare(
            """
            SELECT target_value_json, status, updated_at_ms
            FROM action_ledger
            WHERE base_butler_seq = ? AND action_kind = ? AND target_key = ?
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindLong(1, baseButlerSeq)
            stmt.bindText(2, actionKind)
            stmt.bindText(3, targetKey)
            if (!stmt.step()) return@use null
            ActionLedgerEntry(
                baseButlerSeq = baseButlerSeq,
                actionKind = actionKind,
                targetKey = targetKey,
                targetValue = json.decodeFromString(JsonElement.serializer(), stmt.getText(0)),
                status = ActionLedgerStatus.valueOf(stmt.getText(1)),
                updatedAtMs = stmt.getLong(2),
            )
        }
    }

    suspend fun savePendingApproval(approval: PendingApproval) = dbMutex.withLock {
        val encoded = json.encodeToString(PendingApproval.serializer(), approval)
        connection.prepare(
            "INSERT OR REPLACE INTO pending_approvals (token, expires_at_ms, approval_json) VALUES (?, ?, ?)",
        ).use { stmt ->
            stmt.bindText(1, approval.token)
            stmt.bindLong(2, approval.expiresAtMs)
            stmt.bindText(3, encoded)
            stmt.step()
        }
    }

    suspend fun removePendingApproval(token: String) = dbMutex.withLock {
        connection.prepare("DELETE FROM pending_approvals WHERE token = ?").use { stmt ->
            stmt.bindText(1, token)
            stmt.step()
        }
    }

    suspend fun clearPendingApprovals() = dbMutex.withLock {
        connection.execSQL("DELETE FROM pending_approvals;")
    }

    suspend fun listActiveApprovals(nowMs: Long = System.currentTimeMillis()): List<PendingApproval> = dbMutex.withLock {
        connection.prepare("DELETE FROM pending_approvals WHERE expires_at_ms <= ?").use { stmt ->
            stmt.bindLong(1, nowMs)
            stmt.step()
        }
        connection.prepare(
            "SELECT approval_json FROM pending_approvals WHERE expires_at_ms > ? ORDER BY expires_at_ms ASC",
        ).use { stmt ->
            stmt.bindLong(1, nowMs)
            val out = ArrayList<PendingApproval>()
            while (stmt.step()) {
                out.add(json.decodeFromString(PendingApproval.serializer(), stmt.getText(0)))
            }
            out
        }
    }

    /**
     * FTS5 full-text memory indexing & retrieval (proving `sqlite-bundled` FTS5 works identically on JVM & Android,
     * with CJK character-segmented phrase indexing so 2-char/N-char Chinese terms like "走廊" or "电影" match accurately).
     */
    suspend fun upsertMemoryFts(
        memoryId: String,
        tier: String,
        roomId: String?,
        content: String,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val tierEnum = runCatching { MemoryTier.valueOf(tier) }.getOrDefault(MemoryTier.CONFIRMED)
        saveMemoryEntry(
            MemoryEntry(
                memoryId = memoryId,
                tier = tierEnum,
                sourceKind = MemorySourceKind.OBSERVED,
                roomId = roomId,
                content = content,
                updatedAtMs = nowMs,
            ),
        )
    }

    suspend fun saveMemoryEntry(entry: MemoryEntry) = saveMemoryEntriesAtomic(listOf(entry))

    suspend fun saveSilentObservation(
        entry: MemoryEntry,
        situationKey: String,
        situation: LivingSituationState,
    ) = dbMutex.withLock {
        inTransaction {
            val exists = connection.prepare("SELECT 1 FROM memories WHERE memory_id = ?").use { stmt ->
                stmt.bindText(1, entry.memoryId)
                stmt.step()
            }
            if (!exists) upsertMemoryEntryRaw(entry)
            upsertKvRaw(situationKey, json.encodeToString(situation))
        }
    }

    suspend fun saveMemoryEntriesAtomic(upserts: List<MemoryEntry>, deleteIds: Collection<String> = emptyList()) = dbMutex.withLock {
        inTransaction {
            saveMemoryEntriesRaw(upserts, deleteIds)
        }
    }

    /** The evidence, FTS, pending suggestions and audit survive interruption as one unit. */
    suspend fun saveMemoryEntriesAtomic(
        nowMs: Long,
        prepare: (List<MemoryEntry>, HouseholdProfile, DreamingReport?) -> DreamingMemoryCommit,
    ): DreamingReport = dbMutex.withLock {
        inTransaction {
            val previous = readKvRaw(KV_LAST_DREAMING_REPORT)?.let { json.decodeFromString<DreamingReport>(it) }
            val (upserts, deletes, report) = prepare(listMemoriesRaw(null, nowMs), readHouseholdProfileRaw(), previous)
            saveMemoryEntriesRaw(upserts, deletes)
            upsertKvRaw(KV_LAST_DREAMING_REPORT, json.encodeToString(report))
            report
        }
    }

    private fun saveMemoryEntriesRaw(upserts: List<MemoryEntry>, deleteIds: Collection<String> = emptyList()) {
        // A replacement wins if the same ID is also retired as a source note in this batch.
        for (id in deleteIds) {
            connection.prepare("DELETE FROM memories WHERE memory_id = ?").use { stmt ->
                stmt.bindText(1, id)
                stmt.step()
            }
            connection.prepare("DELETE FROM memories_fts WHERE memory_id = ?").use { stmt ->
                stmt.bindText(1, id)
                stmt.step()
            }
        }
        upserts.forEach(::upsertMemoryEntryRaw)
    }

    private fun upsertMemoryEntryRaw(entry: MemoryEntry) {
        val segmented = segmentCjkForFtsIndex(entry.content)
        val entryJson = json.encodeToString(MemoryEntry.serializer(), entry)
        connection.prepare(
            """
            INSERT OR REPLACE INTO memories (
                memory_id, tier, room_id, content, updated_at_ms, entry_json, expires_at_ms, category,
                subject_name, adult_only, source_note_ids_json, consolidated_by_dreaming_at_ms
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindText(1, entry.memoryId)
            stmt.bindText(2, entry.tier.name)
            val entryRoom = entry.roomId
            if (entryRoom != null) stmt.bindText(3, entryRoom) else stmt.bindNull(3)
            stmt.bindText(4, entry.content)
            stmt.bindLong(5, entry.updatedAtMs)
            stmt.bindText(6, entryJson)
            entry.expiresAtMs?.let { stmt.bindLong(7, it) } ?: stmt.bindNull(7)
            stmt.bindText(8, entry.category.name)
            entry.subjectName?.let { stmt.bindText(9, it) } ?: stmt.bindNull(9)
            stmt.bindLong(10, if (entry.adultOnly) 1L else 0L)
            stmt.bindText(11, json.encodeToString(entry.sourceNoteIds))
            entry.consolidatedByDreamingAtMs?.let { stmt.bindLong(12, it) } ?: stmt.bindNull(12)
            stmt.step()
        }
        connection.prepare("DELETE FROM memories_fts WHERE memory_id = ?").use { stmt ->
            stmt.bindText(1, entry.memoryId)
            stmt.step()
        }
        connection.prepare(
            "INSERT INTO memories_fts (memory_id, tier, room_id, raw_content, indexed_tokens) VALUES (?, ?, ?, ?, ?)",
        ).use { stmt ->
            stmt.bindText(1, entry.memoryId)
            stmt.bindText(2, entry.tier.name)
            stmt.bindText(3, entry.roomId ?: "")
            stmt.bindText(4, entry.content)
            stmt.bindText(5, segmented)
            stmt.step()
        }
    }

    suspend fun deleteMemory(memoryId: String) = saveMemoryEntriesAtomic(emptyList(), listOf(memoryId))

    private fun readMemoryHit(stmt: SQLiteStatement) = MemorySearchHit(
        memoryId = stmt.getText(0),
        tier = stmt.getText(1),
        roomId = if (stmt.isNull(2)) null else stmt.getText(2),
        content = stmt.getText(3),
        category = MemoryCategory.valueOf(stmt.getText(4)),
        subjectName = if (stmt.isNull(5)) null else stmt.getText(5),
        adultOnly = stmt.getLong(6) != 0L,
        sourceNoteIds = json.decodeFromString<List<String>>(stmt.getText(7)),
        consolidatedByDreamingAtMs = if (stmt.isNull(8)) null else stmt.getLong(8),
        expiresAtMs = if (stmt.isNull(9)) null else stmt.getLong(9),
    )

    suspend fun listMemories(tier: MemoryTier? = null, nowMs: Long = System.currentTimeMillis()): List<MemoryEntry> = dbMutex.withLock {
        listMemoriesRaw(tier, nowMs)
    }

    suspend fun updateMemoryEntry(
        id: String, nowMs: Long, transform: (MemoryEntry?) -> MemoryEntry?,
    ): MemoryEntry? = dbMutex.withLock {
        inTransaction {
            val current = listMemoriesRaw(null, nowMs, id).singleOrNull()
            transform(current)?.also { next ->
                require(next.memoryId == id)
                if (next != current) upsertMemoryEntryRaw(next)
            }
        }
    }

    private fun listMemoriesRaw(tier: MemoryTier?, nowMs: Long, id: String? = null): List<MemoryEntry> {
        val tierFilter = if (tier == null) "" else "AND m.tier = ?"
        val idFilter = if (id == null) "" else "AND m.memory_id = ?"
        val sql = """
            SELECT $MEMORY_HIT_COLUMNS, m.updated_at_ms, m.entry_json FROM memories m
            WHERE (m.expires_at_ms IS NULL OR m.expires_at_ms > ?) $tierFilter $idFilter ORDER BY m.updated_at_ms DESC
        """.trimIndent()
        return connection.prepare(sql).use { stmt ->
            stmt.bindLong(1, nowMs)
            if (tier != null) stmt.bindText(2, tier.name)
            if (id != null) stmt.bindText(if (tier == null) 2 else 3, id)
            val out = ArrayList<MemoryEntry>()
            while (stmt.step()) {
                val hit = readMemoryHit(stmt)
                val entryJson = if (stmt.isNull(11)) null else stmt.getText(11)
                val parsed = if (!entryJson.isNullOrBlank()) {
                    json.decodeFromString(MemoryEntry.serializer(), entryJson)
                } else {
                    MemoryEntry(
                        memoryId = hit.memoryId,
                        tier = runCatching { MemoryTier.valueOf(hit.tier) }.getOrDefault(MemoryTier.CONFIRMED),
                        roomId = hit.roomId,
                        content = hit.content,
                        updatedAtMs = stmt.getLong(10),
                    )
                }
                out.add(parsed.copy(
                    category = hit.category,
                    subjectName = hit.subjectName,
                    adultOnly = hit.adultOnly,
                    sourceNoteIds = hit.sourceNoteIds,
                    consolidatedByDreamingAtMs = hit.consolidatedByDreamingAtMs,
                    expiresAtMs = hit.expiresAtMs,
                ))
            }
            out
        }
    }

    suspend fun pruneExpiredMemories(nowMs: Long = System.currentTimeMillis()): Int = dbMutex.withLock {
        inTransaction {
            val expired = buildList {
                connection.prepare("SELECT memory_id FROM memories WHERE expires_at_ms <= ?").use { stmt ->
                    stmt.bindLong(1, nowMs)
                    while (stmt.step()) add(stmt.getText(0))
                }
            }
            saveMemoryEntriesRaw(emptyList(), expired)
            expired.size
        }
    }

    suspend fun saveEpisode(record: EpisodeRecord) = dbMutex.withLock {
        saveEpisodeRaw(record)
    }

    private fun saveEpisodeRaw(record: EpisodeRecord): Boolean {
        val encoded = json.encodeToString(EpisodeRecord.serializer(), record)
        return connection.prepare(
            """
            INSERT INTO episodes (episode_id, room_id, state, updated_at_ms, record_json) VALUES (?, ?, ?, ?, ?)
            ON CONFLICT(episode_id) DO UPDATE SET room_id = excluded.room_id, state = excluded.state,
                updated_at_ms = excluded.updated_at_ms, record_json = excluded.record_json
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindText(1, record.episodeId)
            val epRoom = record.roomId
            if (epRoom != null) stmt.bindText(2, epRoom) else stmt.bindNull(2)
            stmt.bindText(3, record.state.name)
            stmt.bindLong(4, record.updatedAtMs)
            stmt.bindText(5, encoded)
            stmt.step()
        }
    }

    suspend fun listRecentEpisodes(limit: Int = 20): List<EpisodeRecord> = dbMutex.withLock {
        connection.prepare(
            "SELECT record_json FROM episodes ORDER BY updated_at_ms DESC, rowid DESC LIMIT ?",
        ).use { stmt ->
            stmt.bindLong(1, limit.toLong())
            val out = ArrayList<EpisodeRecord>()
            while (stmt.step()) {
                out.add(json.decodeFromString(EpisodeRecord.serializer(), stmt.getText(0)))
            }
            out
        }
    }

    /**
     * Queries direct user chat episodes independently from autonomous patrol episodes so heavy background
     * patrol activity cannot push the resident's conversation history out of the chat window.
     * SQLite streams rows lazily on `stmt.step()` and stops as soon as [limit] matching rows are collected.
     */
    suspend fun listRecentChatEpisodes(limit: Int = 50): List<EpisodeRecord> = dbMutex.withLock {
        connection.prepare(
            "SELECT record_json FROM episodes ORDER BY updated_at_ms DESC, rowid DESC",
        ).use { stmt ->
            val out = ArrayList<EpisodeRecord>(limit.coerceAtMost(64))
            while (stmt.step() && out.size < limit) {
                val ep = json.decodeFromString(EpisodeRecord.serializer(), stmt.getText(0))
                if (ep.audioRefId != null || !ep.userPrompt.isNullOrBlank()) out.add(ep)
            }
            out
        }
    }

    private fun latestChatBoundaryRaw(): Pair<String, Long>? =
        connection.prepare(
            "SELECT record_json, rowid FROM episodes WHERE $CLEAR_CANDIDATE = 1 ORDER BY rowid DESC",
        ).use { stmt ->
            while (stmt.step()) {
                val candidate = json.decodeFromString(EpisodeRecord.serializer(), stmt.getText(0))
                if (candidate.marksClearBoundary()) return@use candidate.episodeId to stmt.getLong(1)
            }
            null
        }

    /** Persisted insertion order survives wall-clock adjustments and updates to an existing watch/episode. */
    suspend fun readChatEpisodePage(limit: Int = 50, historyOffset: Int? = null): ChatEpisodePage = dbMutex.withLock {
        val boundary = latestChatBoundaryRaw()
        if (boundary == null && historyOffset != null) return@withLock ChatEpisodePage()

        // Count ordinary chat using its partial index, without fetching potentially large inference traces.
        // An older marker-only record can appear in the second index and is checked against its exact fields.
        fun selectChats(columns: String, history: Boolean): String {
            val side = if (history) "<" else ">"
            val range = "rowid $side ?1"
            return """
                SELECT $columns FROM episodes WHERE $CHAT_CONTENT = 1 AND $range
                UNION ALL
                SELECT $columns FROM episodes WHERE $CLEAR_CANDIDATE = 1 AND NOT $CHAT_CONTENT AND $CLEAR_BOUNDARY AND $range
            """.trimIndent()
        }
        val historyCount = if (boundary == null) 0 else connection.prepare(
            "SELECT COUNT(*) FROM (${selectChats("1", history = true)})",
        ).use { stmt ->
            stmt.bindLong(1, boundary.second)
            stmt.step()
            stmt.getLong(0).toInt()
        }
        val rows = selectChats("record_json, rowid AS insertion_order", historyOffset != null)
        val episodes = connection.prepare(
            "$rows ORDER BY insertion_order DESC LIMIT ?2 OFFSET ?3",
        ).use { stmt ->
            stmt.bindLong(1, boundary?.second ?: Long.MIN_VALUE)
            stmt.bindLong(2, limit.coerceIn(1, 200).toLong())
            stmt.bindLong(3, historyOffset?.coerceAtLeast(0)?.toLong() ?: 0L)
            buildList { while (stmt.step()) add(json.decodeFromString(EpisodeRecord.serializer(), stmt.getText(0))) }
        }
        ChatEpisodePage(episodes, boundary?.first, historyCount)
    }

    /**
     * Queries autonomous (non-chat) activity episodes independently from direct user chat turns so busy
     * conversations cannot evict safety/approval/patrol activity logs.
     */
    suspend fun listRecentActivityEpisodes(limit: Int = 60): List<EpisodeRecord> = dbMutex.withLock {
        connection.prepare(
            "SELECT record_json FROM episodes ORDER BY updated_at_ms DESC",
        ).use { stmt ->
            val out = ArrayList<EpisodeRecord>(limit.coerceAtMost(64))
            while (stmt.step() && out.size < limit) {
                val ep = json.decodeFromString(EpisodeRecord.serializer(), stmt.getText(0))
                if (ep.audioRefId == null && ep.userPrompt.isNullOrBlank()) out.add(ep)
            }
            out
        }
    }

    suspend fun listEpisodesByState(state: EpisodeState): List<EpisodeRecord> = dbMutex.withLock {
        connection.prepare(
            "SELECT record_json FROM episodes WHERE state = ? ORDER BY updated_at_ms ASC",
        ).use { stmt ->
            stmt.bindText(1, state.name)
            val out = ArrayList<EpisodeRecord>()
            while (stmt.step()) {
                out.add(json.decodeFromString(EpisodeRecord.serializer(), stmt.getText(0)))
            }
            out
        }
    }

    suspend fun saveEmergency(record: EmergencyRecord) = dbMutex.withLock {
        val encoded = json.encodeToString(EmergencyRecord.serializer(), record)
        connection.prepare(
            """
            INSERT OR REPLACE INTO pending_emergencies (emergency_id, status, deadline_ms, created_at_ms, record_json)
            VALUES (?, ?, ?, ?, ?)
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindText(1, record.emergencyId)
            stmt.bindText(2, record.status.name)
            stmt.bindLong(3, record.deadlineMs)
            stmt.bindLong(4, record.createdAtMs)
            stmt.bindText(5, encoded)
            stmt.step()
        }
    }

    suspend fun listPendingEmergencies(): List<EmergencyRecord> = dbMutex.withLock {
        connection.prepare(
            "SELECT record_json FROM pending_emergencies WHERE status = ? ORDER BY deadline_ms ASC",
        ).use { stmt ->
            stmt.bindText(1, EmergencyStatus.PENDING_REVIEW.name)
            val out = ArrayList<EmergencyRecord>()
            while (stmt.step()) {
                out.add(json.decodeFromString(EmergencyRecord.serializer(), stmt.getText(0)))
            }
            out
        }
    }

    suspend fun listRecentEmergencies(limit: Int = 20): List<EmergencyRecord> = dbMutex.withLock {
        connection.prepare(
            "SELECT record_json FROM pending_emergencies ORDER BY created_at_ms DESC LIMIT ?",
        ).use { stmt ->
            stmt.bindLong(1, limit.toLong())
            val out = ArrayList<EmergencyRecord>()
            while (stmt.step()) {
                out.add(json.decodeFromString(EmergencyRecord.serializer(), stmt.getText(0)))
            }
            out
        }
    }

    suspend fun saveRuleProposal(proposal: MiHomeRuleProposal) = dbMutex.withLock {
        val encoded = json.encodeToString(MiHomeRuleProposal.serializer(), proposal)
        connection.prepare(
            "INSERT OR REPLACE INTO mihome_proposals (proposal_id, created_at_ms, record_json) VALUES (?, ?, ?)",
        ).use { stmt ->
            stmt.bindText(1, proposal.proposalId)
            stmt.bindLong(2, proposal.createdAtMs)
            stmt.bindText(3, encoded)
            stmt.step()
        }
    }

    suspend fun listRuleProposals(limit: Int = 20): List<MiHomeRuleProposal> = dbMutex.withLock {
        connection.prepare(
            "SELECT record_json FROM mihome_proposals ORDER BY created_at_ms DESC LIMIT ?",
        ).use { stmt ->
            stmt.bindLong(1, limit.toLong())
            val out = ArrayList<MiHomeRuleProposal>()
            while (stmt.step()) {
                out.add(json.decodeFromString(MiHomeRuleProposal.serializer(), stmt.getText(0)))
            }
            out
        }
    }

    suspend fun updateRuleProposalStatus(proposalId: String, newStatus: String): MiHomeRuleProposal? = dbMutex.withLock {
        val existingJson = connection.prepare(
            "SELECT record_json FROM mihome_proposals WHERE proposal_id = ?",
        ).use { stmt ->
            stmt.bindText(1, proposalId)
            if (stmt.step()) stmt.getText(0) else null
        } ?: return@withLock null

        val current = json.decodeFromString(MiHomeRuleProposal.serializer(), existingJson)
        val updated = current.copy(status = newStatus)
        val encoded = json.encodeToString(MiHomeRuleProposal.serializer(), updated)
        connection.prepare(
            "INSERT OR REPLACE INTO mihome_proposals (proposal_id, created_at_ms, record_json) VALUES (?, ?, ?)",
        ).use { stmt ->
            stmt.bindText(1, updated.proposalId)
            stmt.bindLong(2, updated.createdAtMs)
            stmt.bindText(3, encoded)
            stmt.step()
        }
        updated
    }

    suspend fun appendSessionTurn(
        episodeId: String,
        createdAtMs: Long,
        estimatedTokens: Int,
        userDeltaText: String,
        assistantSummaryText: String,
        toolExchanges: List<SessionToolExchange> = emptyList(),
        inputChannel: String? = null,
        sourceRoomId: String? = null,
        audioRefId: String? = null,
        audioDurationMs: Long = 0L,
        audioTranscriptHint: String? = null,
        usedPrivateContext: Boolean = false,
        capturedLocalOnlyAudio: Boolean = true,
    ): SessionTurnEntry = dbMutex.withLock {
        var seq = 0L
        val toolJson = if (toolExchanges.isNotEmpty()) {
            json.encodeToString(ListSerializer(SessionToolExchange.serializer()), toolExchanges)
        } else {
            null
        }
        inTransaction {
            connection.prepare(
                """
                INSERT INTO session_turns (
                    episode_id, created_at_ms, est_tokens, user_delta_text, assistant_summary_text,
                    tool_exchanges_json, input_channel, source_room_id, audio_ref_id, audio_duration_ms,
                    audio_transcript_hint, used_private_context, captured_local_only_audio
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { stmt ->
                stmt.bindText(1, episodeId)
                stmt.bindLong(2, createdAtMs)
                stmt.bindLong(3, estimatedTokens.toLong())
                stmt.bindText(4, userDeltaText)
                stmt.bindText(5, assistantSummaryText)
                if (toolJson != null) stmt.bindText(6, toolJson) else stmt.bindNull(6)
                if (inputChannel != null) stmt.bindText(7, inputChannel) else stmt.bindNull(7)
                if (sourceRoomId != null) stmt.bindText(8, sourceRoomId) else stmt.bindNull(8)
                if (audioRefId != null) stmt.bindText(9, audioRefId) else stmt.bindNull(9)
                stmt.bindLong(10, audioDurationMs)
                if (audioTranscriptHint != null) stmt.bindText(11, audioTranscriptHint) else stmt.bindNull(11)
                stmt.bindLong(12, if (usedPrivateContext) 1L else 0L)
                stmt.bindLong(13, if (capturedLocalOnlyAudio) 1L else 0L)
                stmt.step()
            }
            connection.prepare("SELECT last_insert_rowid()").use { stmt ->
                check(stmt.step())
                seq = stmt.getLong(0)
            }
        }
        SessionTurnEntry(
            turnSeq = seq,
            episodeId = episodeId,
            createdAtMs = createdAtMs,
            estimatedTokens = estimatedTokens,
            userDeltaText = userDeltaText,
            assistantSummaryText = assistantSummaryText,
            toolExchanges = toolExchanges,
            inputChannel = inputChannel,
            sourceRoomId = sourceRoomId,
            audioRefId = audioRefId,
            audioDurationMs = audioDurationMs,
            audioTranscriptHint = audioTranscriptHint,
            usedPrivateContext = usedPrivateContext,
            capturedLocalOnlyAudio = capturedLocalOnlyAudio,
        )
    }

    suspend fun listSessionTurns(): List<SessionTurnEntry> = dbMutex.withLock {
        connection.prepare(
            """
            SELECT turn_seq, episode_id, created_at_ms, est_tokens, user_delta_text, assistant_summary_text,
                   tool_exchanges_json, input_channel, source_room_id, audio_ref_id, audio_duration_ms,
                   audio_transcript_hint, used_private_context, captured_local_only_audio
            FROM session_turns
            ORDER BY turn_seq ASC
            """.trimIndent(),
        ).use { stmt ->
            val out = ArrayList<SessionTurnEntry>()
            while (stmt.step()) {
                val rawToolJson = if (stmt.isNull(6)) null else stmt.getText(6)
                val decodedTools = rawToolJson?.takeIf { it.isNotBlank() }?.let { raw ->
                    runCatching {
                        json.decodeFromString(ListSerializer(SessionToolExchange.serializer()), raw)
                    }.getOrDefault(emptyList())
                }.orEmpty()
                out.add(
                    SessionTurnEntry(
                        turnSeq = stmt.getLong(0),
                        episodeId = stmt.getText(1),
                        createdAtMs = stmt.getLong(2),
                        estimatedTokens = stmt.getLong(3).toInt(),
                        userDeltaText = stmt.getText(4),
                        assistantSummaryText = stmt.getText(5),
                        toolExchanges = decodedTools,
                        inputChannel = if (stmt.isNull(7)) null else stmt.getText(7),
                        sourceRoomId = if (stmt.isNull(8)) null else stmt.getText(8),
                        audioRefId = if (stmt.isNull(9)) null else stmt.getText(9),
                        audioDurationMs = stmt.getLong(10),
                        audioTranscriptHint = if (stmt.isNull(11)) null else stmt.getText(11),
                        usedPrivateContext = stmt.getLong(12) != 0L,
                        capturedLocalOnlyAudio = stmt.isNull(13) || stmt.getLong(13) != 0L,
                    ),
                )
            }
            out
        }
    }

    suspend fun deleteSessionTurnsUpTo(maxTurnSeqInclusive: Long) = dbMutex.withLock {
        deleteSessionTurnsUpToRaw(maxTurnSeqInclusive)
    }

    private fun deleteSessionTurnsUpToRaw(maxTurnSeqInclusive: Long) =
        connection.prepare("DELETE FROM session_turns WHERE turn_seq <= ?").use { stmt ->
            stmt.bindLong(1, maxTurnSeqInclusive)
            stmt.step()
        }

    /**
     * Model inference runs outside the database lock. Commit only if the exact prefix still exists,
     * so a slow completion cannot restore a cleared session or archive the same turns twice.
     */
    suspend fun commitSessionCompaction(
        briefing: HandoverBriefing,
        archive: MemoryEntry?,
        expectedTurns: List<SessionTurnEntry>,
        audioCache: VolatileSessionAudioCache? = null,
        expectedAudioGeneration: Long? = null,
    ): Boolean = dbMutex.withLock {
        val cutoff = briefing.compactedThroughTurnSeq
        require(expectedTurns.isNotEmpty() && expectedTurns.last().turnSeq == cutoff &&
            briefing.compactedTurnCount == expectedTurns.size)
        fun commit(): Boolean = inTransaction {
            val matches = connection.prepare(
                "SELECT turn_seq, episode_id FROM session_turns WHERE turn_seq <= ? ORDER BY turn_seq",
            ).use { stmt ->
                stmt.bindLong(1, cutoff)
                expectedTurns.all { turn ->
                    stmt.step() && stmt.getLong(0) == turn.turnSeq && stmt.getText(1) == turn.episodeId
                } && !stmt.step()
            }
            if (!matches) return@inTransaction false
            if (archive != null) saveMemoryEntriesRaw(listOf(archive))
            upsertKvRaw("handover_briefing", json.encodeToString(briefing))
            deleteSessionTurnsUpToRaw(cutoff)
            true
        }
        // DB mutex first, then cache monitor. Nothing in this synchronous transaction takes the DB mutex again.
        if (audioCache != null && expectedAudioGeneration != null) {
            audioCache.runIfCurrentGeneration(expectedAudioGeneration, ::commit)
        } else {
            commit()
        }
    }

    /** Commits the live turn, briefing, home-scoped situation and UI audit boundary as one unit. */
    suspend fun clearLiveSessionContext(
        situationKey: String? = null,
        boundary: EpisodeRecord? = null,
        nowMs: Long = System.currentTimeMillis(),
        appliances: List<ApplianceState> = emptyList(),
    ): Int = dbMutex.withLock {
        inTransaction {
            connection.execSQL("DELETE FROM session_turns;")
            val cleared = queryChangesRaw()
            connection.prepare("DELETE FROM kv_state WHERE key = 'handover_briefing'").use { it.step() }
            upsertKvRaw("ambient_log_hot_cutoff_ms", nowMs.toString())
            if (situationKey != null) {
                readKvRaw(situationKey)?.let { raw ->
                    val current = json.decodeFromString<LivingSituationState>(raw)
                    upsertKvRaw(situationKey, json.encodeToString(current.clearEphemeralChatContext(nowMs, appliances)))
                }
            }
            if (boundary != null) saveEpisodeRaw(boundary)
            cleared
        }
    }

    suspend fun getAmbientLogHotCutoffMs(): Long =
        getKvRaw("ambient_log_hot_cutoff_ms")?.toLongOrNull() ?: 0L

    suspend fun appendAmbientLog(entry: AmbientLogEntry) = dbMutex.withLock {
        val clean = entry.summaryText.trim()
        if (clean.isEmpty()) return@withLock
        inTransaction {
            appendAmbientLogRaw(entry, clean)
        }
    }

    /**
     * Atomically appends an [AmbientLogEntry] only if the household epoch and caller-supplied
     * revocation guard (audio/perception generation, pause state) still match INSIDE `withStableHousehold`
     * + `dbMutex`, preventing a revoked or pre-snapshot-import digest from leaking into another household's DB.
     */
    suspend fun appendAmbientLogIfUnchanged(
        entry: AmbientLogEntry,
        expectedHomeEpoch: String?,
        guard: () -> Boolean = { true },
    ): Boolean = withStableHousehold {
        val clean = entry.summaryText.trim()
        if (clean.isEmpty()) return@withStableHousehold false
        dbMutex.withLock {
            inTransaction {
                if (readKvRaw("home_epoch") != expectedHomeEpoch || !guard()) {
                    return@inTransaction false
                }
                appendAmbientLogRaw(entry, clean)
                true
            }
        }
    }

    private fun appendAmbientLogRaw(entry: AmbientLogEntry, clean: String) {
        connection.prepare(
            """
            INSERT INTO ambient_logs(
                log_id, day_key, room_id, room_name, started_at_ms, ended_at_ms,
                summary_text, adult_only, dreamed_at_ms, created_at_ms
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(log_id) DO UPDATE SET
                summary_text = excluded.summary_text,
                adult_only = MAX(ambient_logs.adult_only, excluded.adult_only),
                ended_at_ms = MAX(ambient_logs.ended_at_ms, excluded.ended_at_ms)
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindText(1, entry.logId)
            stmt.bindText(2, entry.dayKey)
            stmt.bindText(3, entry.roomId)
            stmt.bindText(4, entry.roomName)
            stmt.bindLong(5, entry.startedAtMs)
            stmt.bindLong(6, entry.endedAtMs)
            stmt.bindText(7, clean)
            stmt.bindLong(8, if (entry.adultOnly) 1L else 0L)
            entry.dreamedAtMs?.let { stmt.bindLong(9, it) } ?: stmt.bindNull(9)
            stmt.bindLong(10, entry.createdAtMs)
            stmt.step()
        }
        connection.prepare("DELETE FROM ambient_logs_fts WHERE log_id = ?").use { stmt ->
            stmt.bindText(1, entry.logId)
            stmt.step()
        }
        connection.prepare(
            "INSERT INTO ambient_logs_fts(log_id, day_key, room_id, summary_text, indexed_tokens) VALUES (?, ?, ?, ?, ?)",
        ).use { stmt ->
            stmt.bindText(1, entry.logId)
            stmt.bindText(2, entry.dayKey)
            stmt.bindText(3, entry.roomId)
            stmt.bindText(4, clean)
            stmt.bindText(5, segmentCjkForFtsIndex("${entry.roomName} $clean"))
            stmt.step()
        }
    }

    suspend fun listAmbientLogsForDay(
        dayKey: String,
        includeAdultOnly: Boolean = true,
        afterEndedAtMs: Long = 0L,
        limit: Int = 200,
    ): List<AmbientLogEntry> = dbMutex.withLock {
        connection.prepare(
            """
            SELECT log_id, day_key, room_id, room_name, started_at_ms, ended_at_ms,
                   summary_text, adult_only, dreamed_at_ms, created_at_ms
            FROM (
                SELECT log_id, day_key, room_id, room_name, started_at_ms, ended_at_ms,
                       summary_text, adult_only, dreamed_at_ms, created_at_ms
                FROM ambient_logs
                WHERE day_key = ?
                  AND ended_at_ms > ?
                  AND (? = 1 OR adult_only = 0)
                ORDER BY ended_at_ms DESC, log_id DESC
                LIMIT ?
            )
            ORDER BY ended_at_ms ASC, log_id ASC
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindText(1, dayKey)
            stmt.bindLong(2, afterEndedAtMs)
            stmt.bindLong(3, if (includeAdultOnly) 1L else 0L)
            stmt.bindLong(4, limit.toLong())
            val out = ArrayList<AmbientLogEntry>()
            while (stmt.step()) out.add(readAmbientLogRow(stmt))
            out
        }
    }

    suspend fun listUndreamedAmbientLogs(
        sinceDayKey: String,
        includeAdultOnly: Boolean = true,
        limit: Int = 400,
    ): List<AmbientLogEntry> = dbMutex.withLock {
        connection.prepare(
            """
            SELECT log_id, day_key, room_id, room_name, started_at_ms, ended_at_ms,
                   summary_text, adult_only, dreamed_at_ms, created_at_ms
            FROM ambient_logs
            WHERE dreamed_at_ms IS NULL
              AND day_key >= ?
              AND (? = 1 OR adult_only = 0)
            ORDER BY day_key ASC, ended_at_ms ASC, log_id ASC
            LIMIT ?
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindText(1, sinceDayKey)
            stmt.bindLong(2, if (includeAdultOnly) 1L else 0L)
            stmt.bindLong(3, limit.toLong())
            val out = ArrayList<AmbientLogEntry>()
            while (stmt.step()) out.add(readAmbientLogRow(stmt))
            out
        }
    }

    suspend fun markAmbientLogsDreamed(logIds: Collection<String>, dreamedAtMs: Long) = dbMutex.withLock {
        if (logIds.isEmpty()) return@withLock
        inTransaction {
            for (id in logIds) {
                connection.prepare("UPDATE ambient_logs SET dreamed_at_ms = ? WHERE log_id = ? AND dreamed_at_ms IS NULL").use { stmt ->
                    stmt.bindLong(1, dreamedAtMs)
                    stmt.bindText(2, id)
                    stmt.step()
                }
            }
        }
    }

    suspend fun searchAmbientLogsFts(
        query: String,
        limit: Int = 8,
        roomId: String? = null,
        includeAdultOnly: Boolean = true,
        afterEndedAtMs: Long = 0L,
    ): List<AmbientLogEntry> = dbMutex.withLock {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return@withLock emptyList()
        val normalizedQuery = transformCjkFtsQuery(cleanQuery)
        connection.prepare(
            """
            SELECT a.log_id, a.day_key, a.room_id, a.room_name, a.started_at_ms, a.ended_at_ms,
                   a.summary_text, a.adult_only, a.dreamed_at_ms, a.created_at_ms
            FROM ambient_logs_fts f JOIN ambient_logs a ON a.log_id = f.log_id
            WHERE ambient_logs_fts MATCH ?
              AND a.ended_at_ms > ?
              AND (? = 1 OR a.adult_only = 0)
              AND (a.room_id = COALESCE(?, a.room_id))
            ORDER BY a.ended_at_ms DESC
            LIMIT ?
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindText(1, normalizedQuery)
            stmt.bindLong(2, afterEndedAtMs)
            stmt.bindLong(3, if (includeAdultOnly) 1L else 0L)
            if (roomId.isNullOrBlank()) stmt.bindNull(4) else stmt.bindText(4, roomId)
            stmt.bindLong(5, limit.toLong())
            val out = ArrayList<AmbientLogEntry>()
            while (stmt.step()) out.add(readAmbientLogRow(stmt))
            out
        }
    }

    private fun readAmbientLogRow(stmt: SQLiteStatement): AmbientLogEntry = AmbientLogEntry(
        logId = stmt.getText(0),
        dayKey = stmt.getText(1),
        roomId = stmt.getText(2),
        roomName = stmt.getText(3),
        startedAtMs = stmt.getLong(4),
        endedAtMs = stmt.getLong(5),
        summaryText = stmt.getText(6),
        adultOnly = stmt.getLong(7) != 0L,
        dreamedAtMs = if (stmt.isNull(8)) null else stmt.getLong(8),
        createdAtMs = stmt.getLong(9),
    )

    suspend fun saveHandoverBriefing(briefing: HandoverBriefing) {
        setKv("handover_briefing", briefing)
    }

    suspend fun getHandoverBriefing(): HandoverBriefing? =
        getKv<HandoverBriefing>("handover_briefing")

    suspend fun searchMemoriesFts(
        query: String,
        limit: Int = 8,
        nowMs: Long = System.currentTimeMillis(),
        includeAdultOnly: Boolean = true,
        includeEpisodeArchives: Boolean = true,
        includeConsumedWorking: Boolean = true,
        includeWorking: Boolean = true,
        roomId: String? = null,
    ): List<MemorySearchHit> = dbMutex.withLock {
        val normalizedQuery = transformCjkFtsQuery(query)
        connection.prepare(
            """
            SELECT $MEMORY_HIT_COLUMNS
            FROM memories_fts JOIN memories m ON m.memory_id = memories_fts.memory_id
            WHERE memories_fts MATCH ?
              AND (m.expires_at_ms IS NULL OR m.expires_at_ms > ?)
              AND (? = 1 OR m.adult_only = 0)
              AND (? = 1 OR m.category <> 'EPISODE_ARCHIVE')
              AND (? = 1 OR m.tier <> 'WORKING' OR m.consolidated_by_dreaming_at_ms IS NULL)
              AND (? = 1 OR m.tier <> 'WORKING')
              AND (m.room_id IS NULL OR m.room_id = COALESCE(?, m.room_id))
            LIMIT ?
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindText(1, normalizedQuery)
            stmt.bindLong(2, nowMs)
            stmt.bindLong(3, if (includeAdultOnly) 1L else 0L)
            stmt.bindLong(4, if (includeEpisodeArchives) 1L else 0L)
            stmt.bindLong(5, if (includeConsumedWorking) 1L else 0L)
            stmt.bindLong(6, if (includeWorking) 1L else 0L)
            if (roomId.isNullOrBlank()) stmt.bindNull(7) else stmt.bindText(7, roomId)
            stmt.bindLong(8, limit.toLong())
            val out = ArrayList<MemorySearchHit>()
            while (stmt.step()) out.add(readMemoryHit(stmt))
            out
        }
    }

    private fun isCjkCodePoint(cp: Int): Boolean =
        cp in 0x4E00..0x9FFF || cp in 0x3400..0x4DBF || cp in 0xF900..0xFAFF

    private fun segmentCjkForFtsIndex(text: String): String = buildString(text.length * 2) {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (isCjkCodePoint(cp)) {
                append(' ')
                appendCodePoint(cp)
                append(' ')
            } else {
                appendCodePoint(cp)
            }
            i += Character.charCount(cp)
        }
    }

    private fun transformCjkFtsQuery(query: String): String {
        val cjkRunRegex = Regex("[\\u3400-\\u4DBF\\u4E00-\\u9FFF\\uF900-\\uFAFF]+")
        return cjkRunRegex.replace(query) { match ->
            val chars = match.value.codePoints().toArray().joinToString(" ") { String(Character.toChars(it)) }
            "\"$chars\""
        }
    }

    /**
     * Atomically imports a whole-home snapshot:
     * - Generates a brand-new `newHostInstanceId` and bumps `newHomeEpoch`
     * - Wipes destination host's stale `events`, `wakes`, `action_ledger`, `pending_approvals`, and `overrides`
     *   so pre-import household histories never pollute causal lookback or restart replay
     * - Resets `gate_seq` and `butler_seq` cleanly inside ONE transaction.
     */
    suspend fun commitSnapshotImport(
        payload: HomeSnapshotPayload,
        newHomeEpoch: Long,
        newHostInstanceId: String = "host_${UUID.randomUUID().toString().take(8)}",
        extraKvRaw: Map<String, String> = emptyMap(),
        extraKvDeletes: Set<String> = emptySet(),
        scheduledReminders: List<ScheduledReminder> = emptyList(),
        semanticWatches: List<SemanticWatchRule> = emptyList(),
        legacyMaskedCameraIds: List<String> = emptyList(),
        nowMs: Long = System.currentTimeMillis(),
    ): Pair<Long, String> = dbMutex.withLock {
        val topologyJson = json.encodeToString(SpatialTopology.serializer(), payload.topology)
        val rosterJson = json.encodeToString(HouseholdRoster.serializer(), payload.roster)
        val modeJson = json.encodeToString(HouseMode.serializer(), payload.houseMode)
        val egressJson = json.encodeToString(EgressPolicy.serializer(), payload.egressPolicy)
        val devicesJson = json.encodeToString(payload.devices)
        val cooldownsJson = json.encodeToString(payload.activeCooldowns)
        val stateJson = json.encodeToString(HostRunState.serializer(), HostRunState.HOME_HOST)

        inTransaction {
            connection.execSQL("DELETE FROM events;")
            connection.execSQL("DELETE FROM wakes;")
            connection.execSQL("DELETE FROM action_ledger;")
            connection.execSQL("DELETE FROM pending_approvals;")
            connection.execSQL("DELETE FROM overrides;")
            connection.execSQL("DELETE FROM episodes;")
            connection.execSQL("DELETE FROM pending_emergencies;")
            connection.execSQL("DELETE FROM mihome_proposals;")
            connection.execSQL("DELETE FROM session_turns;")
            connection.execSQL("DELETE FROM ambient_logs;")
            connection.execSQL("DELETE FROM ambient_logs_fts;")
            connection.execSQL("DELETE FROM memories;")
            connection.execSQL("DELETE FROM memories_fts;")
            connection.execSQL("DELETE FROM scheduled_reminders;")
            connection.execSQL("DELETE FROM semantic_watches;")
            connection.prepare("DELETE FROM kv_state WHERE key IN ('handover_briefing', 'ambient_log_hot_cutoff_ms')").use { it.step() }

            if (legacyMaskedCameraIds.isNotEmpty()) {
                recordLegacyKeyframeEgressReset(payload.topology, legacyMaskedCameraIds, nowMs)
            }
            val resetSeq = queryLatestIngestSeqRaw()
            upsertKvRaw("home_epoch", newHomeEpoch.toString())
            upsertKvRaw("host_instance_id", json.encodeToString(newHostInstanceId))
            upsertKvRaw("host_run_state", stateJson)
            upsertKvRaw("topology", topologyJson)
            upsertKvRaw("roster", rosterJson)
            upsertKvRaw("house_mode", modeJson)
            upsertKvRaw("egress_policy", egressJson)
            upsertKvRaw("devices", devicesJson)
            upsertKvRaw("gate_seq", resetSeq.toString())
            upsertKvRaw("butler_seq", resetSeq.toString())
            upsertKvRaw("active_cooldowns", cooldownsJson)

            for (delKey in extraKvDeletes) {
                connection.prepare("DELETE FROM kv_state WHERE key = ?").use { stmt ->
                    stmt.bindText(1, delKey)
                    stmt.step()
                }
            }
            for ((k, rawVal) in extraKvRaw) {
                upsertKvRaw(k, rawVal)
            }

            for (mem in payload.memories) {
                upsertMemoryEntryRaw(mem)
            }
            classifyLegacyWorkingNotesRaw()
            for (rec in payload.recentOverrides) {
                val recJson = json.encodeToString(OverrideRecord.serializer(), rec)
                connection.prepare(
                    """
                    INSERT INTO overrides (id, detected_at_ms, device_id, property, record_json)
                    VALUES (?, ?, ?, ?, ?)
                    """.trimIndent(),
                ).use { stmt ->
                    stmt.bindText(1, rec.id)
                    stmt.bindLong(2, rec.detectedAtMs)
                    stmt.bindText(3, rec.deviceId)
                    stmt.bindText(4, rec.property)
                    stmt.bindText(5, recJson)
                    stmt.step()
                }
            }
            for (rem in scheduledReminders) {
                val raw = json.encodeToString(ScheduledReminder.serializer(), rem)
                connection.prepare(
                    """
                    INSERT OR REPLACE INTO scheduled_reminders (
                        reminder_id, enabled, next_trigger_at_ms, updated_at_ms, reminder_json
                    ) VALUES (?, ?, ?, ?, ?)
                    """.trimIndent(),
                ).use { stmt ->
                    stmt.bindText(1, rem.reminderId)
                    stmt.bindLong(2, if (rem.enabled) 1L else 0L)
                    stmt.bindLong(3, rem.nextTriggerAtMs)
                    stmt.bindLong(4, rem.updatedAtMs)
                    stmt.bindText(5, raw)
                    stmt.step()
                }
            }
            for (rule in semanticWatches) {
                val raw = json.encodeToString(SemanticWatchRule.serializer(), rule)
                connection.prepare(
                    """
                    INSERT OR REPLACE INTO semantic_watches (
                        watch_id, enabled, updated_at_ms, watch_json
                    ) VALUES (?, ?, ?, ?)
                    """.trimIndent(),
                ).use { stmt ->
                    stmt.bindText(1, rule.watchId)
                    stmt.bindLong(2, if (rule.enabled) 1L else 0L)
                    stmt.bindLong(3, rule.updatedAtMs)
                    stmt.bindText(4, raw)
                    stmt.step()
                }
            }
        }
        val finalSeq = queryLatestIngestSeqRaw()
        finalSeq to newHostInstanceId
    }

    suspend fun setKvRaw(key: String, rawJson: String) = dbMutex.withLock {
        upsertKvRaw(key, rawJson)
    }

    suspend fun getKvRaw(key: String): String? = dbMutex.withLock {
        readKvRaw(key)
    }

    suspend fun updateHouseholdProfile(
        initial: HouseholdProfile = HouseholdProfile(),
        transform: (HouseholdProfile) -> HouseholdProfile,
    ): HouseholdProfile = dbMutex.withLock {
        inTransaction {
            val current = readHouseholdProfileRaw(initial)
            transform(current).also { if (it != current) upsertKvRaw(KV_HOUSEHOLD_PROFILE, json.encodeToString(it)) }
        }
    }

    private fun readHouseholdProfileRaw(initial: HouseholdProfile = HouseholdProfile()): HouseholdProfile =
        readKvRaw(KV_HOUSEHOLD_PROFILE)?.let { json.decodeFromString<HouseholdProfile>(it) } ?: initial

    suspend fun resolveDreamingSuggestion(suggestionId: String, action: String): DreamingReport? = dbMutex.withLock {
        inTransaction {
            val status = when (action) {
                "ACCEPT" -> "ACCEPTED"
                "DISMISS" -> "DISMISSED"
                else -> return@inTransaction null
            }
            val report = readKvRaw(KV_LAST_DREAMING_REPORT)?.let { json.decodeFromString<DreamingReport>(it) }
                ?: return@inTransaction null
            val hint = report.profileSuggestions.singleOrNull { it.suggestionId == suggestionId } ?: return@inTransaction null
            if (hint.status != "PENDING") return@inTransaction report.takeIf { hint.status == status }
            if (action == "ACCEPT") {
                val profile = readHouseholdProfileRaw()
                val member = profile.members.singleOrNull {
                    if (hint.memberId != null) it.id == hint.memberId else it.name == hint.memberName
                } ?: return@inTransaction null
                val next = member.copy(preferences = (member.preferences + hint.suggestedTrait).distinct())
                upsertKvRaw(KV_HOUSEHOLD_PROFILE, json.encodeToString(profile.copy(
                    members = profile.members.map { if (it.id == member.id) next else it },
                )))
            }
            report.copy(profileSuggestions = report.profileSuggestions.map {
                if (it.suggestionId == suggestionId) it.copy(status = status) else it
            }).also { upsertKvRaw(KV_LAST_DREAMING_REPORT, json.encodeToString(it)) }
        }
    }

    private fun readKvRaw(key: String): String? =
        connection.prepare("SELECT value_json FROM kv_state WHERE key = ?").use { stmt ->
            stmt.bindText(1, key)
            if (stmt.step()) stmt.getText(0) else null
        }

    suspend fun loadTopologyAndEgressPolicy(
        nowMs: Long = System.currentTimeMillis(),
    ): Pair<SpatialTopology?, EgressPolicy?> = dbMutex.withLock {
        inTransaction {
            val policy = readKvRaw("egress_policy")?.let { json.decodeFromString<EgressPolicy>(it) }
            val rawTopology = readKvRaw("topology")?.let { json.parseToJsonElement(it).jsonObject }
                ?: return@inTransaction null to policy
            val topology = json.decodeFromJsonElement(SpatialTopology.serializer(), rawTopology)
            val rawCameras = rawTopology.getValue("cameras").jsonArray.map { it.jsonObject }
            if (rawCameras.none { "privacyMasks" in it }) return@inTransaction topology to policy

            val affectedCameraIds = legacyMaskedCameraIds(topology, rawTopology, policy)
            val camerasWithoutMasks = JsonArray(rawCameras.map { JsonObject(it - "privacyMasks") })
            val newTopology = JsonObject(rawTopology + ("cameras" to camerasWithoutMasks))
            upsertKvRaw("topology", json.encodeToString(newTopology))
            val newPolicy = if (affectedCameraIds.isNotEmpty() && policy != null) {
                policy.copy(allowKeyframeEgress = false).also {
                    upsertKvRaw("egress_policy", json.encodeToString(it))
                    recordLegacyKeyframeEgressReset(topology, affectedCameraIds, nowMs)
                }
            } else {
                policy
            }
            topology to newPolicy
        }
    }

    private fun recordLegacyKeyframeEgressReset(topology: SpatialTopology, cameraIds: List<String>, nowMs: Long) {
        val affectedCameras = topology.cameras.filter { it.id in cameraIds }
            .joinToString("、") { "「${it.name}」(${it.id})" }
        appendEventRaw(
            input = PerceptEventInput(
                eventTimeMs = nowMs,
                modality = Modality.SYSTEM,
                salience = Salience.PASSIVE,
                source = "camera_governance",
                summary = "机位 $affectedCameras 曾配置隐私遮罩，已关闭全家云端看图授权。",
                payload = JsonObject(mapOf("camera_ids" to JsonArray(cameraIds.map(::JsonPrimitive)))),
            ),
            ingestedAtMs = nowMs,
        )
    }

    suspend fun deleteKv(key: String) = dbMutex.withLock {
        connection.prepare("DELETE FROM kv_state WHERE key = ?").use { stmt ->
            stmt.bindText(1, key)
            stmt.step()
        }
    }

    suspend fun saveScheduledReminder(reminder: ScheduledReminder) = dbMutex.withLock {
        val raw = json.encodeToString(ScheduledReminder.serializer(), reminder)
        connection.prepare(
            """
            INSERT OR REPLACE INTO scheduled_reminders (
                reminder_id, enabled, next_trigger_at_ms, updated_at_ms, reminder_json
            ) VALUES (?, ?, ?, ?, ?)
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindText(1, reminder.reminderId)
            stmt.bindLong(2, if (reminder.enabled) 1L else 0L)
            stmt.bindLong(3, reminder.nextTriggerAtMs)
            stmt.bindLong(4, reminder.updatedAtMs)
            stmt.bindText(5, raw)
            stmt.step()
        }
    }

    suspend fun listScheduledReminders(onlyEnabled: Boolean = false): List<ScheduledReminder> = dbMutex.withLock {
        val sql = if (onlyEnabled) {
            "SELECT reminder_json FROM scheduled_reminders WHERE enabled = 1 ORDER BY next_trigger_at_ms ASC"
        } else {
            "SELECT reminder_json FROM scheduled_reminders ORDER BY enabled DESC, next_trigger_at_ms ASC"
        }
        val out = ArrayList<ScheduledReminder>()
        connection.prepare(sql).use { stmt ->
            while (stmt.step()) {
                runCatching { json.decodeFromString(ScheduledReminder.serializer(), stmt.getText(0)) }
                    .getOrNull()?.let(out::add)
            }
        }
        out
    }

    suspend fun deleteScheduledReminder(reminderId: String): Boolean = dbMutex.withLock {
        connection.prepare("DELETE FROM scheduled_reminders WHERE reminder_id = ?").use { stmt ->
            stmt.bindText(1, reminderId)
            stmt.step()
        }
        queryChangesRaw() > 0
    }

    suspend fun saveSemanticWatch(rule: SemanticWatchRule) = dbMutex.withLock {
        val raw = json.encodeToString(SemanticWatchRule.serializer(), rule)
        connection.prepare(
            """
            INSERT OR REPLACE INTO semantic_watches (
                watch_id, enabled, updated_at_ms, watch_json
            ) VALUES (?, ?, ?, ?)
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindText(1, rule.watchId)
            stmt.bindLong(2, if (rule.enabled) 1L else 0L)
            stmt.bindLong(3, rule.updatedAtMs)
            stmt.bindText(4, raw)
            stmt.step()
        }
    }

    suspend fun listSemanticWatches(onlyEnabled: Boolean = false): List<SemanticWatchRule> = dbMutex.withLock {
        val sql = if (onlyEnabled) {
            "SELECT watch_json FROM semantic_watches WHERE enabled = 1 ORDER BY updated_at_ms DESC"
        } else {
            "SELECT watch_json FROM semantic_watches ORDER BY enabled DESC, updated_at_ms DESC"
        }
        val out = ArrayList<SemanticWatchRule>()
        connection.prepare(sql).use { stmt ->
            while (stmt.step()) {
                runCatching { json.decodeFromString(SemanticWatchRule.serializer(), stmt.getText(0)) }
                    .getOrNull()?.let(out::add)
            }
        }
        out
    }

    suspend fun deleteSemanticWatch(watchId: String): Boolean = dbMutex.withLock {
        connection.prepare("DELETE FROM semantic_watches WHERE watch_id = ?").use { stmt ->
            stmt.bindText(1, watchId)
            stmt.step()
        }
        queryChangesRaw() > 0
    }

    /**
     * Records a single LLM turn into both the 3-day raw token ledger (`token_usage_raw`)
     * and the long-term daily aggregate ledger (`token_usage_daily`) atomically.
     */
    suspend fun recordTokenUsage(record: TokenUsageRecord) = dbMutex.withLock {
        if (record.totalTokens <= 0 && record.promptTokens <= 0 && record.completionTokens <= 0) return@withLock
        inTransaction<Unit> {
            connection.prepare(
                """
                INSERT OR REPLACE INTO token_usage_raw (
                    record_id, recorded_at_ms, day_key, model_id,
                    prompt_tokens, cached_prompt_tokens, completion_tokens, total_tokens, estimated_cost_usd
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { stmt ->
                stmt.bindText(1, record.recordId)
                stmt.bindLong(2, record.recordedAtMs)
                stmt.bindText(3, record.dayKey)
                stmt.bindText(4, record.modelId)
                stmt.bindLong(5, record.promptTokens.toLong())
                stmt.bindLong(6, record.cachedPromptTokens.toLong())
                stmt.bindLong(7, record.completionTokens.toLong())
                stmt.bindLong(8, record.totalTokens.toLong())
                stmt.bindDouble(9, record.estimatedCostUsd)
                stmt.step()
            }
            connection.prepare(
                """
                INSERT INTO token_usage_daily (
                    day_key, model_id, turn_count, prompt_tokens, cached_prompt_tokens,
                    completion_tokens, total_tokens, estimated_cost_usd
                ) VALUES (?, ?, 1, ?, ?, ?, ?, ?)
                ON CONFLICT(day_key, model_id) DO UPDATE SET
                    turn_count = turn_count + 1,
                    prompt_tokens = prompt_tokens + excluded.prompt_tokens,
                    cached_prompt_tokens = cached_prompt_tokens + excluded.cached_prompt_tokens,
                    completion_tokens = completion_tokens + excluded.completion_tokens,
                    total_tokens = total_tokens + excluded.total_tokens,
                    estimated_cost_usd = estimated_cost_usd + excluded.estimated_cost_usd
                """.trimIndent(),
            ).use { stmt ->
                stmt.bindText(1, record.dayKey)
                stmt.bindText(2, record.modelId)
                stmt.bindLong(3, record.promptTokens.toLong())
                stmt.bindLong(4, record.cachedPromptTokens.toLong())
                stmt.bindLong(5, record.completionTokens.toLong())
                stmt.bindLong(6, record.totalTokens.toLong())
                stmt.bindDouble(7, record.estimatedCostUsd)
                stmt.step()
            }
        }
    }

    suspend fun getTokenBillingSummary(
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): TokenBillingSummary = dbMutex.withLock {
        val today = LocalDate.ofInstant(Instant.ofEpochMilli(nowMs), zoneId)
        val todayKey = today.format(DateTimeFormatter.ISO_LOCAL_DATE)
        val weekCutoff = today.minusDays(6).format(DateTimeFormatter.ISO_LOCAL_DATE)
        val monthCutoff = today.minusDays(29).format(DateTimeFormatter.ISO_LOCAL_DATE)

        var todayTurns = 0
        var todayCloudTurns = 0
        var todayTotal = 0L
        var todayPrompt = 0L
        var todayCached = 0L
        var todayCost = 0.0

        var w7Turns = 0
        var w7CloudTurns = 0
        var w7Total = 0L
        var w7Prompt = 0L
        var w7Cached = 0L
        var w7Cost = 0.0

        var d30Total = 0L
        var d30Cost = 0.0

        val modelBuckets = LinkedHashMap<String, ModelBillingBreakdown>()

        connection.prepare(
            """
            SELECT day_key, model_id, turn_count, prompt_tokens, cached_prompt_tokens,
                   completion_tokens, total_tokens, estimated_cost_usd
            FROM token_usage_daily
            WHERE day_key >= ?
            ORDER BY day_key DESC
            """.trimIndent(),
        ).use { stmt ->
            stmt.bindText(1, monthCutoff)
            while (stmt.step()) {
                val dk = stmt.getText(0)
                val mid = stmt.getText(1)
                val tc = stmt.getLong(2).toInt()
                val pt = stmt.getLong(3)
                val ct = stmt.getLong(4)
                val comp = stmt.getLong(5)
                val tot = stmt.getLong(6)
                val cost = stmt.getDouble(7)

                val isCloudModel = !TokenBillingSummary.isLocalModelId(mid)

                d30Total += tot
                d30Cost += cost

                if (dk >= weekCutoff) {
                    w7Turns += tc
                    if (isCloudModel) w7CloudTurns += tc
                    w7Total += tot
                    w7Prompt += pt
                    w7Cached += ct
                    w7Cost += cost

                    val prev = modelBuckets[mid]
                    modelBuckets[mid] = if (prev == null) {
                        ModelBillingBreakdown(mid, tc, pt, ct, comp, tot, cost)
                    } else {
                        prev.copy(
                            turnCount = prev.turnCount + tc,
                            promptTokens = prev.promptTokens + pt,
                            cachedPromptTokens = prev.cachedPromptTokens + ct,
                            completionTokens = prev.completionTokens + comp,
                            totalTokens = prev.totalTokens + tot,
                            estimatedCostUsd = prev.estimatedCostUsd + cost,
                        )
                    }
                }
                if (dk == todayKey) {
                    todayTurns += tc
                    if (isCloudModel) todayCloudTurns += tc
                    todayTotal += tot
                    todayPrompt += pt
                    todayCached += ct
                    todayCost += cost
                }
            }
        }

        TokenBillingSummary(
            todayDayKey = todayKey,
            todayTurns = todayTurns,
            todayCloudTurns = todayCloudTurns,
            todayTotalTokens = todayTotal,
            todayPromptTokens = todayPrompt,
            todayCachedTokens = todayCached,
            todayEstimatedCostUsd = todayCost,
            last7dTurns = w7Turns,
            last7dCloudTurns = w7CloudTurns,
            last7dTotalTokens = w7Total,
            last7dPromptTokens = w7Prompt,
            last7dCachedTokens = w7Cached,
            last7dEstimatedCostUsd = w7Cost,
            last30dTotalTokens = d30Total,
            last30dEstimatedCostUsd = d30Cost,
            last7dByModel = modelBuckets.values.sortedByDescending { it.totalTokens },
        )
    }

    suspend fun countRawTokenRecords(): Int = dbMutex.withLock {
        connection.prepare("SELECT COUNT(*) FROM token_usage_raw").use { stmt ->
            if (stmt.step()) stmt.getLong(0).toInt() else 0
        }
    }

    /**
     * Periodic TTL retention cleanup + bounded `PRAGMA incremental_vacuum` for 7x24 Android hosts:
     * - Never deletes unconsumed events (`ingest_seq > min(gateSeq, butlerSeq)`);
     * - Never deletes active `WATCHING`/`AWAITING_APPROVAL` episodes or `PENDING_REVIEW` emergencies;
     * - Reclaims freed SQLite pages in bounded chunks (`maxVacuumPages`) to avoid long write locks.
     */
    suspend fun runStorageMaintenance(
        nowMs: Long = System.currentTimeMillis(),
        eventRetentionDays: Int = 14,
        wakeRetentionDays: Int = 14,
        episodeRetentionDays: Int = 30,
        ledgerRetentionDays: Int = 14,
        maxVacuumPages: Int = 200,
    ): StorageMaintenanceReport = dbMutex.withLock {
        val dayMs = 86_400_000L
        val eventCutoff = nowMs - eventRetentionDays.coerceAtLeast(1) * dayMs
        val wakeCutoff = nowMs - wakeRetentionDays.coerceAtLeast(1) * dayMs
        val episodeCutoff = nowMs - episodeRetentionDays.coerceAtLeast(1) * dayMs
        val ledgerCutoff = nowMs - ledgerRetentionDays.coerceAtLeast(1) * dayMs

        val gateSeq = queryKvLongRaw("gate_seq") ?: 0L
        val butlerSeq = queryKvLongRaw("butler_seq") ?: 0L
        val safeConsumedSeq = minOf(gateSeq, butlerSeq)

        var deletedEvents = 0
        var deletedWakes = 0
        var deletedEpisodes = 0
        var deletedLedger = 0
        var deletedEmergencies = 0

        inTransaction {
            connection.prepare("DELETE FROM events WHERE ingested_at_ms < ? AND ingest_seq <= ?").use { stmt ->
                stmt.bindLong(1, eventCutoff)
                stmt.bindLong(2, safeConsumedSeq)
                stmt.step()
            }
            deletedEvents = queryChangesRaw()

            connection.prepare("DELETE FROM wakes WHERE created_at_ms < ?").use { stmt ->
                stmt.bindLong(1, wakeCutoff)
                stmt.step()
            }
            deletedWakes = queryChangesRaw()

            // An old watch or a newer audit timestamp may outlive the boundary. Keep the marker while such
            // earlier records survive, so normal retention can never move them into the resident's fresh chat.
            val latestBoundaryRow = latestChatBoundaryRaw()?.second
            connection.prepare("""
                DELETE FROM episodes WHERE state = 'CLOSED' AND updated_at_ms < ?1
                  AND (rowid IS NOT ?2 OR NOT EXISTS (
                      SELECT 1 FROM episodes older WHERE older.rowid < ?2
                        AND (older.state != 'CLOSED' OR older.updated_at_ms >= ?1)
                  ))
            """.trimIndent()).use { stmt ->
                stmt.bindLong(1, episodeCutoff)
                if (latestBoundaryRow != null) stmt.bindLong(2, latestBoundaryRow) else stmt.bindNull(2)
                stmt.step()
            }
            deletedEpisodes = queryChangesRaw()

            connection.prepare("DELETE FROM action_ledger WHERE updated_at_ms < ?").use { stmt ->
                stmt.bindLong(1, ledgerCutoff)
                stmt.step()
            }
            deletedLedger = queryChangesRaw()

            connection.prepare("DELETE FROM pending_emergencies WHERE status != 'PENDING_REVIEW' AND created_at_ms < ?").use { stmt ->
                stmt.bindLong(1, episodeCutoff)
                stmt.step()
            }
            deletedEmergencies = queryChangesRaw()

            // Two-tier token ledger retention: keep 3 days raw per-turn records and 90 days daily aggregates
            val rawTokenCutoff = nowMs - 3L * dayMs
            connection.prepare("DELETE FROM token_usage_raw WHERE recorded_at_ms < ?").use { stmt ->
                stmt.bindLong(1, rawTokenCutoff)
                stmt.step()
            }
            val dailyCutoffKey = LocalDate.ofInstant(Instant.ofEpochMilli(nowMs), ZoneId.systemDefault())
                .minusDays(90)
                .format(DateTimeFormatter.ISO_LOCAL_DATE)
            connection.prepare("DELETE FROM token_usage_daily WHERE day_key < ?").use { stmt ->
                stmt.bindText(1, dailyCutoffKey)
                stmt.step()
            }
        }

        val autoVacuumMode = querySingleIntPragmaRaw("PRAGMA auto_vacuum;")
        val freelistBefore = querySingleIntPragmaRaw("PRAGMA freelist_count;")
        var ranVacuum = false
        if (autoVacuumMode == 2 && freelistBefore > 0 && maxVacuumPages > 0) {
            runCatching {
                // `PRAGMA incremental_vacuum(N)` yields one row per freed page; step until SQLITE_DONE!
                connection.prepare("PRAGMA incremental_vacuum($maxVacuumPages);").use { stmt ->
                    while (stmt.step()) {
                        // Consume every freed-page step up to `maxVacuumPages`
                    }
                }
                ranVacuum = true
            }
        }
        val freelistAfter = querySingleIntPragmaRaw("PRAGMA freelist_count;")

        StorageMaintenanceReport(
            deletedEvents = deletedEvents,
            deletedWakes = deletedWakes,
            deletedEpisodes = deletedEpisodes,
            deletedLedgerEntries = deletedLedger,
            deletedEmergencies = deletedEmergencies,
            freelistBefore = freelistBefore,
            freelistAfter = freelistAfter,
            ranIncrementalVacuum = ranVacuum,
        )
    }

    private fun queryKvLongRaw(key: String): Long? =
        connection.prepare("SELECT value_json FROM kv_state WHERE key = ?").use { stmt ->
            stmt.bindText(1, key)
            if (stmt.step()) stmt.getText(0).trim().toLongOrNull() else null
        }

    private fun queryChangesRaw(): Int =
        connection.prepare("SELECT changes()").use { stmt ->
            if (stmt.step()) stmt.getLong(0).toInt() else 0
        }

    private fun querySingleIntPragmaRaw(pragmaSql: String): Int =
        runCatching {
            connection.prepare(pragmaSql).use { stmt ->
                if (stmt.step()) stmt.getLong(0).toInt() else 0
            }
        }.getOrDefault(0)

    suspend inline fun <reified T> setKv(key: String, value: T) {
        setKvRaw(key, json.encodeToString(value))
    }

    suspend inline fun <reified T> getKv(key: String): T? =
        getKvRaw(key)?.let { json.decodeFromString<T>(it) }

    private fun upsertKvRaw(key: String, rawJson: String) {
        connection.prepare(
            "INSERT OR REPLACE INTO kv_state (key, value_json) VALUES (?, ?)",
        ).use { stmt ->
            stmt.bindText(1, key)
            stmt.bindText(2, rawJson)
            stmt.step()
        }
    }

    private inline fun <T> inTransaction(block: () -> T): T {
        connection.execSQL("BEGIN IMMEDIATE TRANSACTION;")
        try {
            val result = block()
            connection.execSQL("COMMIT;")
            return result
        } catch (t: Throwable) {
            runCatching { connection.execSQL("ROLLBACK;") }
            throw t
        }
    }

    private fun readEventRow(stmt: androidx.sqlite.SQLiteStatement): PerceptEvent {
        val seq = stmt.getLong(0)
        val eventTimeMs = stmt.getLong(1)
        val ingestedAtMs = stmt.getLong(2)
        val roomId = if (stmt.isNull(3)) null else stmt.getText(3)
        val modality = Modality.valueOf(stmt.getText(4))
        val salience = Salience.valueOf(stmt.getText(5))
        val source = stmt.getText(6)
        val summary = stmt.getText(7)
        val payload = json.decodeFromString(JsonObject.serializer(), stmt.getText(8))
        val media = if (stmt.isNull(9)) {
            null
        } else {
            json.decodeFromString(MediaRef.serializer(), stmt.getText(9))
        }
        return PerceptEvent(
            ingestSeq = seq,
            eventTimeMs = eventTimeMs,
            ingestedAtMs = ingestedAtMs,
            roomId = roomId,
            modality = modality,
            salience = salience,
            source = source,
            summary = summary,
            payload = payload,
            mediaRef = media,
        )
    }
}
