package com.miloco.core.harness

import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatMessage
import com.miloco.core.domain.ChatRole
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.EmergencyCategory
import com.miloco.core.domain.EmergencyRecord
import com.miloco.core.domain.EmergencyStatus
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.InferenceCallProfile
import com.miloco.core.domain.NotificationChannel
import com.miloco.core.storage.MilocoStore
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.withTimeoutOrNull

data class DispatchedAlert(
    val channelName: String,
    val worksOfflineLan: Boolean,
    val severity: String,
    val title: String,
    val body: String,
    val deliveredAtMs: Long,
)

class RecordingNotificationChannel(
    override val channelName: String,
    override val worksOfflineLan: Boolean,
    private val failDelivery: Boolean = false,
) : NotificationChannel {
    val delivered = CopyOnWriteArrayList<DispatchedAlert>()

    override suspend fun deliverAlert(severity: String, title: String, body: String) {
        if (failDelivery) error("channel $channelName unreachable")
        delivered.add(
            DispatchedAlert(
                channelName = channelName,
                worksOfflineLan = worksOfflineLan,
                severity = severity,
                title = title,
                body = body,
                deliveredAtMs = System.currentTimeMillis(),
            ),
        )
    }
}

/**
 * Local `RiskRouter` (`docs/architecture.md` §4.5):
 * 1. Physical `SafetyAlert` (`triggerHardwareFastTrack`) -> 0ms direct alarm across ALL channels (never waits for LLM).
 * 2. `INFERRED_EMERGENCY` (`submitInferredEmergency`):
 *    - Persists `PENDING_REVIEW` record with absolute `deadlineMs = nowMs + hardDeadlineMs` (default 18s) FIRST;
 *    - Runs independent verification using `InferenceCallProfile.EMERGENCY_VERIFIER` (`<=6s` connect, `<=16s` total, `0` retries);
 *    - Only allows non-adversarial room-speaker reassurance to cancel `FALL_OR_STILLNESS` (never `FIRE_OR_SMOKE` / `INTRUSION`!);
 *    - If confirmed OR network fails (`6s`) OR `18s` hard deadline expires without explicit `FALSE_ALARM`,
 *      immediately fires saturated offline/LAN degraded channels (`lan_speaker_max_siren`, `local_host_siren_red_flash`) + remote push!
 */
class RiskRouter(
    private val store: MilocoStore,
    private val verifierBackendProvider: () -> InferenceBackend?,
    channels: List<NotificationChannel> = defaultOfflineAndPushChannels(),
    private val hardDeadlineMs: Long = 18_000L,
) {
    constructor(
        store: MilocoStore,
        verifierBackend: InferenceBackend?,
        channels: List<NotificationChannel> = defaultOfflineAndPushChannels(),
        hardDeadlineMs: Long = 18_000L,
    ) : this(
        store = store,
        verifierBackendProvider = { verifierBackend },
        channels = channels,
        hardDeadlineMs = hardDeadlineMs,
    )

    private val channels = CopyOnWriteArrayList(channels)

    fun registeredChannels(): List<NotificationChannel> = channels.toList()

    fun addOrReplaceChannel(channel: NotificationChannel) {
        channels.removeIf { it.channelName == channel.channelName }
        channels.add(channel)
    }

    /** The independent emergency verifier takes written evidence; it never receives resident PCM. */
    internal fun hasTextVerifier(policy: EgressPolicy): Boolean = remoteVerifier(policy) != null

    private fun remoteVerifier(policy: EgressPolicy): InferenceBackend? {
        if (!policy.canSendText) return null
        return verifierBackendProvider()?.takeUnless { backend ->
            val name = backend.backendName.lowercase()
            backend.isLocalOnDevice || name.startsWith("isolated-local") || name.startsWith("local:")
        }
    }

    /**
     * Startup crash recovery (`docs/architecture.md` §3.2.3):
     * Any `PENDING_REVIEW` emergency that expired while the process was down immediately triggers
     * offline/LAN degraded saturated alarm; any still within `deadlineMs` finishes verification under remaining budget.
     */
    suspend fun recoverPendingEmergencies(
        worldContextText: String,
        egressPolicy: EgressPolicy = EgressPolicy(),
        nowMs: Long = System.currentTimeMillis(),
    ): List<EmergencyRecord> {
        val pending = store.listPendingEmergencies()
        val resolved = ArrayList<EmergencyRecord>()
        for (rec in pending) {
            val remainingMs = rec.deadlineMs - nowMs
            if (remainingMs <= 0L) {
                val fired = fireSaturatedAlarm(
                    record = rec,
                    finalStatus = EmergencyStatus.DEGRADED_TIMEOUT_ALARM,
                    verdictNote = "主机重启恢复时复核截止时间已逾时，立即触发本机/局域网声光降级强告警",
                )
                resolved.add(fired)
            } else {
                val finished = verifyWithinBudget(
                    record = rec,
                    worldContextText = worldContextText,
                    egressPolicy = egressPolicy,
                    budgetMs = remainingMs,
                    roomCareReply = null,
                )
                resolved.add(finished)
            }
        }
        return resolved
    }

    /**
     * 0ms hardware fast-track bypass for Mi Home Central Hub physical smoke/gas/water-leak sensors.
     */
    suspend fun triggerHardwareFastTrack(
        roomId: String?,
        title: String,
        body: String,
        nowMs: Long = System.currentTimeMillis(),
        category: EmergencyCategory = EmergencyCategory.FIRE_OR_SMOKE,
    ): EmergencyRecord {
        val initial = EmergencyRecord(
            emergencyId = "emg_hw_${UUID.randomUUID().toString().take(8)}",
            roomId = roomId,
            category = category,
            title = title,
            body = body,
            createdAtMs = nowMs,
            deadlineMs = nowMs,
            status = EmergencyStatus.FAST_TRACK_HARDWARE_ALARM,
            verdictNote = "0ms 物理硬安防快轨直通告警",
        )
        store.saveEmergency(initial)
        return fireSaturatedAlarm(
            record = initial,
            finalStatus = EmergencyStatus.FAST_TRACK_HARDWARE_ALARM,
            verdictNote = initial.verdictNote,
        )
    }

    suspend fun submitInferredEmergency(
        roomId: String?,
        category: EmergencyCategory,
        title: String,
        body: String,
        worldContextText: String,
        egressPolicy: EgressPolicy = EgressPolicy(),
        roomCareReply: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): EmergencyRecord {
        // Step 1: Persist BEFORE starting timer so power loss/crash never drops a pending hazard!
        val record = EmergencyRecord(
            emergencyId = "emg_${UUID.randomUUID().toString().take(8)}",
            roomId = roomId,
            category = category,
            title = title,
            body = body,
            createdAtMs = nowMs,
            deadlineMs = nowMs + hardDeadlineMs,
            status = EmergencyStatus.PENDING_REVIEW,
        )
        store.saveEmergency(record)

        return verifyWithinBudget(
            record = record,
            worldContextText = worldContextText,
            egressPolicy = egressPolicy,
            budgetMs = hardDeadlineMs,
            roomCareReply = roomCareReply,
        )
    }

    private suspend fun verifyWithinBudget(
        record: EmergencyRecord,
        worldContextText: String,
        egressPolicy: EgressPolicy,
        budgetMs: Long,
        roomCareReply: String?,
    ): EmergencyRecord {
        // Rule §4.5.3: ONLY non-adversarial FALL_OR_STILLNESS may be dismissed by resident's explicit "我没事" reassurance;
        // unverified room audio can NEVER cancel FIRE_OR_SMOKE, GAS_OR_WATER, or INTRUSION!
        if (record.category == EmergencyCategory.FALL_OR_STILLNESS && !roomCareReply.isNullOrBlank()) {
            val safeTokens = listOf("没事", "我在看书", "正常", "不用担心", "好的", "ok")
            if (safeTokens.any { it in roomCareReply.lowercase() }) {
                val dismissed = record.copy(
                    status = EmergencyStatus.DISMISSED_FALSE_ALARM,
                    verdictNote = "关怀场景收到住户本人明确平安回应（'$roomCareReply'），结案归入反例",
                )
                store.saveEmergency(dismissed)
                return dismissed
            }
        }

        val backend = remoteVerifier(egressPolicy)
        if (backend == null) {
            return fireSaturatedAlarm(
                record = record,
                finalStatus = EmergencyStatus.DEGRADED_TIMEOUT_ALARM,
                verdictNote = "纯本地/断网无远端强复核通道，按安全优先原则触发局域网音箱与主机本机声光降级强告警",
            )
        }

        val verifierOutcome: Pair<Boolean, String>? = withTimeoutOrNull(budgetMs.coerceIn(100L, hardDeadlineMs)) {
            runCatching {
                val resp = backend.complete(
                    ChatCompletionRequest(
                        messages = listOf(
                            ChatMessage(
                                role = ChatRole.SYSTEM,
                                content = "你是 Miloco 独立安全强复核官。仔细核对全屋多维上下文，重点甄别难反例：" +
                                    "1) 若客厅电视处于开启播放状态且烟雾传感器/温升完全平稳，仅画面疑似火光多为电视电影误报；" +
                                    "2) 若前 2 分钟内有家庭成员连入 Wi-Fi 或门锁指纹开锁的身份先验，背影并非陌生人闯入。" +
                                    "若确认为明确误报，第一行必须输出 VERDICT: FALSE_ALARM 并简述理由；否则第一行输出 VERDICT: CONFIRMED_HAZARD 并简述理由。",
                            ),
                            ChatMessage(
                                role = ChatRole.USER,
                                content = "待复核险情 [${record.category}] ${record.title}: ${record.body}\n\n全屋实时上下文:\n$worldContextText",
                            ),
                        ),
                        reasoningEffort = "high",
                        maxTokens = 2048,
                        profile = InferenceCallProfile.EMERGENCY_VERIFIER, // <=6s connect, <=16s total, 0 retries!
                        egressPolicy = egressPolicy,
                    ),
                )
                val txt = resp.content.trim()
                val firstLine = txt.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
                val isFalseAlarm = EXPLICIT_FALSE_ALARM_HEAD.containsMatchIn(firstLine)
                isFalseAlarm to "[${resp.modelUsed}] ${txt.lines().joinToString(" ").take(200)}"
            }.getOrNull()
        }

        return when {
            verifierOutcome == null -> {
                fireSaturatedAlarm(
                    record = record,
                    finalStatus = EmergencyStatus.DEGRADED_TIMEOUT_ALARM,
                    verdictNote = "强复核在 ${budgetMs}ms 内超时或网络不可达（6s 探活失败），立即降级触发局域网音箱与本机警笛",
                )
            }
            verifierOutcome.first -> {
                val dismissed = record.copy(
                    status = EmergencyStatus.DISMISSED_FALSE_ALARM,
                    verdictNote = verifierOutcome.second,
                )
                store.saveEmergency(dismissed)
                dismissed
            }
            else -> {
                fireSaturatedAlarm(
                    record = record,
                    finalStatus = EmergencyStatus.CONFIRMED_ALARM,
                    verdictNote = verifierOutcome.second,
                )
            }
        }
    }

    private suspend fun fireSaturatedAlarm(
        record: EmergencyRecord,
        finalStatus: EmergencyStatus,
        verdictNote: String,
    ): EmergencyRecord {
        val succeeded = ArrayList<String>()
        // Always fire offline/LAN channels first (bedroom/living-room speakers + host tablet/phone siren)
        // so sleeping family members whose companion phones are in Android Doze are guaranteed to wake up!
        val ordered = channels.sortedByDescending { it.worksOfflineLan }
        for (ch in ordered) {
            runCatching {
                ch.deliverAlert(
                    severity = finalStatus.name,
                    title = record.title,
                    body = "${record.body}（$verdictNote）",
                )
                succeeded.add(ch.channelName)
            }
        }
        val updated = record.copy(
            status = finalStatus,
            deliveryChannels = succeeded,
            verdictNote = verdictNote,
        )
        store.saveEmergency(updated)
        return updated
    }

    companion object {
        private val EXPLICIT_FALSE_ALARM_HEAD = Regex("^\\s*VERDICT:\\s*FALSE_ALARM\\b", RegexOption.IGNORE_CASE)

        fun defaultOfflineAndPushChannels(): List<NotificationChannel> = listOf(
            RecordingNotificationChannel(channelName = "lan_miot_speaker_siren", worksOfflineLan = true),
            RecordingNotificationChannel(channelName = "local_host_siren_red_flash", worksOfflineLan = true),
            RecordingNotificationChannel(channelName = "companion_ws_push", worksOfflineLan = true),
            RecordingNotificationChannel(channelName = "remote_cloud_push", worksOfflineLan = false),
        )
    }
}
