package com.miloco.core.domain

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

@Serializable
enum class HouseMode {
    HOME,
    AWAY,
    SLEEP,
    VACATION,
    GUEST,
}

@Serializable
enum class HostRunState {
    HOME_HOST,
    STANDBY_EXPORTED,
    STANDBY_CONFLICT,
    COMPANION_CLIENT,
}

@Serializable
enum class ThermalStage {
    NORMAL,
    THROTTLED,
    CRITICAL,
}

@Serializable
enum class DeviceCategory {
    LIGHT,
    AIR_CONDITIONER,
    TELEVISION,
    LOCK,
    ALARM_PANEL,
    CONTACT_SENSOR,
    PRESENCE_RADAR,
    CLIMATE_SENSOR,
    POWER_PLUG,
    SMOKE_DETECTOR,
    GAS_DETECTOR,
    WATER_LEAK_DETECTOR,
    SPEAKER,
    CAMERA,
    CURTAIN,
    KITCHEN_APPLIANCE,
}

/**
 * Ordered strictly from lowest to highest physical actuation risk (`SAFE < CONFIRM_RECOMMENDED < IRREVERSIBLE`).
 */
@Serializable
enum class ActuationRisk {
    SAFE,
    CONFIRM_RECOMMENDED,
    IRREVERSIBLE,
}

@Serializable
enum class MemberRole {
    ADMIN,
    MEMBER,
    CHILD,
    GUEST,
    ;

    val canApproveIrreversible: Boolean
        get() = this == ADMIN || this == MEMBER
}

@Serializable
data class EgressPolicy(
    val zeroEgress: Boolean = false,
    val allowTextStateEgress: Boolean = true,
    val allowKeyframeEgress: Boolean = false,
    val allowAudioAsrEgress: Boolean = false,
    /** Decouples public read-only internet tools (weather, encyclopedia, FX) from private home data egress. */
    val allowPublicReadOnlyTools: Boolean = true,
) {
    val canSendText: Boolean get() = !zeroEgress && allowTextStateEgress
    val canSendKeyframes: Boolean get() = !zeroEgress && allowTextStateEgress && allowKeyframeEgress
    val canSendAudioAsr: Boolean get() = !zeroEgress && allowAudioAsrEgress
    val canUsePublicReadOnlyTools: Boolean get() = !zeroEgress && allowPublicReadOnlyTools
}

@Serializable
enum class DisturbanceSensitivity {
    QUIET,
    BALANCED,
    PROACTIVE,
}

@Serializable
enum class CameraHealthState {
    ONLINE,
    SHUTTER_SLEEP,
    OFFLINE_OR_IDLE,
}

@Serializable
data class CameraSpec(
    val id: String,
    val name: String,
    val primaryRoom: String,
    val visibleRooms: List<String>,
    val linkedDeviceIds: List<String> = emptyList(),
    /** Opt-in microphone default (`true` = muted until owner explicitly opts in). */
    val audioMuted: Boolean = true,
    val enabled: Boolean = true,
    /** Per-camera natural-language perception notes (<=500 chars), injected into Layer-1 `<house_atlas>`. */
    val perceptionPrompt: String = "",
)

@Serializable
data class Room(
    val id: String,
    val name: String,
    val adjacentRooms: List<String> = emptyList(),
)

@Serializable
data class DeviceInfo(
    val id: String,
    val name: String,
    val roomId: String,
    val category: DeviceCategory,
    val online: Boolean = true,
    val properties: Map<String, JsonElement> = emptyMap(),
    val writableProperties: Set<String> = emptySet(),
    val model: String = "",
    /** Human-readable labels for sub-properties (e.g. multi-gang custom button names `switch_1 -> 吸顶灯`). */
    val propertyLabels: Map<String, String> = emptyMap(),
)

@Serializable
data class HomeScene(
    val sceneId: String,
    val name: String,
    val homeId: String = "",
    val roomId: String? = null,
    val enabled: Boolean = true,
    val source: String = "miot",
)

@Serializable
enum class DriverAuthHealthState {
    OK,
    TRANSIENT_ERROR,
    AUTH_EXPIRED,
}

@Serializable
data class DriverAuthHealth(
    val state: DriverAuthHealthState = DriverAuthHealthState.OK,
    val message: String? = null,
    val sinceMs: Long? = null,
    val lastCheckedAtMs: Long? = null,
)

@Serializable
data class StorageMaintenanceReport(
    val deletedEvents: Int = 0,
    val deletedWakes: Int = 0,
    val deletedEpisodes: Int = 0,
    val deletedLedgerEntries: Int = 0,
    val deletedEmergencies: Int = 0,
    val freelistBefore: Int = 0,
    val freelistAfter: Int = 0,
    val ranIncrementalVacuum: Boolean = false,
)

@Serializable
data class HouseholdMemberProfile(
    val id: String,
    val name: String,
    val nickname: String = "",
    val role: MemberRole = MemberRole.MEMBER,
    val avatarPath: String? = null,
    val bio: String = "",
    val linkedDeviceTag: String = "",
    val relationTag: String = "",
    val appearanceNotes: String = "",
    val referencePhotoId: String? = null,
    /** Owner-accepted Dreaming suggestions, visible to authenticated adult chat. */
    val preferences: List<String> = emptyList(),
)

@Serializable
data class RoomConnection(
    val fromRoom: String,
    val toRoom: String,
    val note: String = "相邻连通",
)

/**
 * Editable Household Knowledge Base ("家庭档案"):
 * persisted in SQLite KV (`household_profile_v1`) and rendered deterministically into Layer-1
 * KV-Cache prompt prefix so the Butler truly knows family members, spatial layout, routines,
 * switch-to-light labels, never-power-off devices, pets/care needs, and emergency contacts.
 */
@Serializable
data class WeatherHourlyForecast(
    val time: String, // YYYY-MM-DDTHH:00
    val weatherCode: Int = 0,
    val conditionLabel: String = "",
    val tempC: Double = 0.0,
    val precipProbPct: Int? = null,
)

@Serializable
data class WeatherDailyForecast(
    val date: String, // YYYY-MM-DD
    val weatherCode: Int = 0,
    val conditionLabel: String = "",
    val tempMinC: Double = 0.0,
    val tempMaxC: Double = 0.0,
    val precipProbPct: Int? = null,
)

@Serializable
data class HouseholdWeatherSnapshot(
    val locationLabel: String,
    val latitude: Double,
    val longitude: Double,
    val timezone: String = "Asia/Shanghai",
    val fetchedAtMs: Long,
    val currentTempC: Double,
    val apparentTempC: Double? = null,
    val currentHumidityPct: Int? = null,
    val currentWindKmh: Double? = null,
    val currentWeatherCode: Int = 0,
    val currentConditionLabel: String = "",
    val currentPm25: Double? = null,
    val currentUsAqi: Int? = null,
    val hourlyForecasts: List<WeatherHourlyForecast> = emptyList(),
    val dailyForecasts: List<WeatherDailyForecast> = emptyList(),
) {
    fun formatCompactForPrompt(
        updatedLabel: String,
        includeExtendedForecast: Boolean = true,
    ): String = buildString {
        val apparentPart = apparentTempC?.let { "体感 ${"%.1f".format(it)}°C，" } ?: ""
        val humPart = currentHumidityPct?.let { "湿度 $it%，" } ?: ""
        val windPart = currentWindKmh?.let { "风速 ${"%.1f".format(it)}km/h" } ?: ""
        val aqiPart = buildString {
            currentPm25?.let { append("，PM2.5 ${"%.0f".format(it)}") }
            currentUsAqi?.let { append(" / US AQI $it（${usAqiTierChinese(it)}）") }
        }
        appendLine(
            "- 室外天气（$locationLabel，更新于 $updatedLabel）：当前 ${"%.1f".format(currentTempC)}°C（$apparentPart$currentConditionLabel，$humPart$windPart$aqiPart）",
        )
        if (includeExtendedForecast) {
            if (hourlyForecasts.isNotEmpty()) {
                val hourlyStr = hourlyForecasts.take(48).joinToString(" ") { h ->
                    val hh = if (h.time.length >= 13) h.time.substring(11, 13) + "h" else h.time
                    val dayPrefix = if (h.time.length >= 13 && h.time.substring(11, 13) == "00") "${h.time.substring(5, 10)}/" else ""
                    val rain = h.precipProbPct?.takeIf { it >= 20 }?.let { "(降水$it%)" } ?: ""
                    "$dayPrefix$hh:${"%.0f".format(h.tempC)}°${h.conditionLabel}$rain"
                }
                appendLine("- 未来48小时逐时预报：$hourlyStr")
            }
            if (dailyForecasts.isNotEmpty()) {
                val daysStr = dailyForecasts.take(14).joinToString("；") { d ->
                    val shortDate = if (d.date.length >= 10) d.date.substring(5) else d.date
                    val rain = d.precipProbPct?.let { "(降水$it%)" } ?: ""
                    "$shortDate ${d.conditionLabel} ${"%.0f".format(d.tempMinC)}~${"%.0f".format(d.tempMaxC)}°C$rain"
                }
                append("- 未来${dailyForecasts.take(14).size}天逐日预报：$daysStr")
            }
        } else if (dailyForecasts.isNotEmpty()) {
            val briefDays = dailyForecasts.take(3).joinToString("；") { d ->
                val shortDate = if (d.date.length >= 10) d.date.substring(5) else d.date
                val rain = d.precipProbPct?.takeIf { it >= 30 }?.let { "(降水$it%)" } ?: ""
                "$shortDate ${d.conditionLabel} ${"%.0f".format(d.tempMinC)}~${"%.0f".format(d.tempMaxC)}°C$rain"
            }
            append("- 近日天气概览（查48h/14天可调 get_weather）：$briefDays")
        }
    }.trim()

    companion object {
        fun usAqiTierChinese(aqi: Int): String = when {
            aqi <= 50 -> "优"
            aqi <= 100 -> "良"
            aqi <= 150 -> "对敏感人群不健康"
            aqi <= 200 -> "不健康·中度污染"
            aqi <= 300 -> "非常不健康·重度污染"
            else -> "危险·严重污染"
        }
    }
}

@Serializable
data class HouseholdProfile(
    val members: List<HouseholdMemberProfile> = emptyList(),
    val homeLayoutSummary: String = "",
    val roomConnections: List<RoomConnection> = emptyList(),
    val roomNotes: Map<String, String> = emptyMap(),
    val dailyRoutines: String = "",
    val deviceProtectionRules: String = "",
    val petsAndCareNotes: String = "",
    val emergencyContacts: String = "",
    val customNotes: String = "",
    val locationCity: String = "",
    val locationDistrict: String = "",
    val locationLatitude: Double? = null,
    val locationLongitude: Double? = null,
    val locationTimezone: String = "Asia/Shanghai",
    val locationSource: String = "",
) {
    fun formattedLocationLabel(): String = listOf(locationCity.trim(), locationDistrict.trim())
        .filter { it.isNotEmpty() }
        .distinct()
        .joinToString("·")

    fun hasLocationConfigured(): Boolean =
        locationCity.isNotBlank() || (locationLatitude != null && locationLongitude != null)

    fun isEffectivelyEmpty(): Boolean =
        members.isEmpty() &&
            homeLayoutSummary.isBlank() &&
            roomConnections.isEmpty() &&
            roomNotes.values.all { it.isBlank() } &&
            dailyRoutines.isBlank() &&
            deviceProtectionRules.isBlank() &&
            petsAndCareNotes.isBlank() &&
            emergencyContacts.isBlank() &&
            customNotes.isBlank() &&
            !hasLocationConfigured()

    fun renderMarkdownForPrompt(): String = buildString {
        val locLabel = formattedLocationLabel()
        if (locLabel.isNotBlank()) {
            appendLine("家庭所在城市/位置: $locLabel")
        }
        if (members.isNotEmpty()) {
            appendLine("家庭成员详情:")
            for (m in members.sortedBy { it.id }) {
                val nick = if (m.nickname.isNotBlank()) "（称呼: ${m.nickname}）" else ""
                val rel = if (m.relationTag.isNotBlank()) "·${m.relationTag.trim()}" else ""
                val devTag = if (m.linkedDeviceTag.isNotBlank()) " | 手机标识=${m.linkedDeviceTag}" else ""
                val photoTag = if (!m.referencePhotoId.isNullOrBlank() || !m.avatarPath.isNullOrBlank()) " | 已建参考人像" else ""
                val appearText = if (m.appearanceNotes.isNotBlank()) " | 外貌特征: ${m.appearanceNotes.trim()}" else ""
                val bioText = if (m.bio.isNotBlank()) " — ${m.bio.trim()}" else ""
                appendLine("- ${m.name}$nick [${m.role}$rel]$devTag$photoTag$appearText$bioText")
            }
        }
        if (homeLayoutSummary.isNotBlank()) {
            appendLine("房屋格局概况: ${homeLayoutSummary.trim()}")
        }
        if (roomConnections.isNotEmpty()) {
            appendLine("房间连通拓扑:")
            for (c in roomConnections) {
                val notePart = if (c.note.isNotBlank()) "（${c.note.trim()}）" else ""
                appendLine("- ${c.fromRoom.trim()} ↔ ${c.toRoom.trim()}$notePart")
            }
        }
        val nonEmptyRoomNotes = roomNotes.entries.filter { it.value.isNotBlank() }.sortedBy { it.key }
        if (nonEmptyRoomNotes.isNotEmpty()) {
            appendLine("房间备注与物理开关映射:")
            for ((room, note) in nonEmptyRoomNotes) {
                appendLine("- $room: ${note.trim()}")
            }
        }
        if (dailyRoutines.isNotBlank()) {
            appendLine("日常作息与免打扰节律: ${dailyRoutines.trim()}")
        }
        if (deviceProtectionRules.isNotBlank()) {
            appendLine("设备禁断电与保护白名单: ${deviceProtectionRules.trim()}")
        }
        if (petsAndCareNotes.isNotBlank()) {
            appendLine("宠物、绿植与特殊看护: ${petsAndCareNotes.trim()}")
        }
        if (emergencyContacts.isNotBlank()) {
            appendLine("紧急联系人与应急预案: ${emergencyContacts.trim()}")
        }
        if (customNotes.isNotBlank()) {
            appendLine("其他家庭备忘: ${customNotes.trim()}")
        }
    }.trim()

    /**
     * Audience-safe home layout, switch mappings, routines, and protection rules pinned in Layer-1b (`seq_id=1`)
     * so adult `TEXT_CHAT` and `AMBIENT_AUDIO` share a byte-identical prefix without exposing private bios or
     * emergency contacts to unauthenticated room microphones.
     */
    fun renderPublicHomeProfileForPrompt(): String = buildString {
        val locLabel = formattedLocationLabel()
        if (locLabel.isNotBlank()) {
            appendLine("家庭所在城市/位置: $locLabel")
        }
        if (members.isNotEmpty()) {
            appendLine("家庭成员称呼:")
            for (m in members.sortedBy { it.id }) {
                val nick = if (m.nickname.isNotBlank()) "（称呼: ${m.nickname}）" else ""
                val rel = if (m.relationTag.isNotBlank()) "·${m.relationTag.trim()}" else ""
                val photoTag = if (!m.referencePhotoId.isNullOrBlank() || !m.avatarPath.isNullOrBlank()) " | 已建参考人像" else ""
                appendLine("- ${m.name}$nick [${m.role}$rel]$photoTag")
            }
        }
        if (homeLayoutSummary.isNotBlank()) {
            appendLine("房屋格局概况: ${homeLayoutSummary.trim()}")
        }
        if (roomConnections.isNotEmpty()) {
            appendLine("房间连通拓扑:")
            for (c in roomConnections) {
                val notePart = if (c.note.isNotBlank()) "（${c.note.trim()}）" else ""
                appendLine("- ${c.fromRoom.trim()} ↔ ${c.toRoom.trim()}$notePart")
            }
        }
        val nonEmptyRoomNotes = roomNotes.entries.filter { it.value.isNotBlank() }.sortedBy { it.key }
        if (nonEmptyRoomNotes.isNotEmpty()) {
            appendLine("房间备注与物理开关映射:")
            for ((room, note) in nonEmptyRoomNotes) {
                appendLine("- $room: ${note.trim()}")
            }
        }
        if (dailyRoutines.isNotBlank()) {
            appendLine("日常作息与免打扰节律: ${dailyRoutines.trim()}")
        }
        if (deviceProtectionRules.isNotBlank()) {
            appendLine("设备禁断电与保护白名单: ${deviceProtectionRules.trim()}")
        }
        if (petsAndCareNotes.isNotBlank()) {
            appendLine("宠物、绿植与特殊看护: ${petsAndCareNotes.trim()}")
        }
    }.trim()

    /**
     * Private member bios, linked device tags, appearance details, emergency contacts, and custom notes
     * projected strictly into authenticated adult App chats (`privateAppChat == true`).
     */
    fun renderPrivateProfileForAppPrompt(): String = buildString {
        for (m in members.sortedBy { it.id }) {
            val parts = buildList {
                if (m.linkedDeviceTag.isNotBlank()) add("手机标识=${m.linkedDeviceTag.trim()}")
                if (m.appearanceNotes.isNotBlank()) add("外貌特征: ${m.appearanceNotes.trim()}")
                if (m.bio.isNotBlank()) add("个人备注: ${m.bio.trim()}")
                if (m.preferences.isNotEmpty()) add("偏好: ${m.preferences.joinToString("；")}")
            }
            if (parts.isNotEmpty()) {
                appendLine("- ${m.name}: ${parts.joinToString(" | ")}")
            }
        }
        if (emergencyContacts.isNotBlank()) {
            appendLine("紧急联系人与应急预案: ${emergencyContacts.trim()}")
        }
        if (customNotes.isNotBlank()) {
            appendLine("其他家庭备忘: ${customNotes.trim()}")
        }
    }.trim()
}

@Serializable
data class SpatialTopology(
    val homeId: String = "home_default",
    val homeName: String,
    val rooms: List<Room>,
    val cameras: List<CameraSpec>,
) {
    fun roomName(roomId: String): String =
        rooms.firstOrNull { it.id == roomId }?.name ?: roomId

    fun adjacentRooms(roomId: String): List<String> =
        rooms.firstOrNull { it.id == roomId }?.adjacentRooms ?: emptyList()

    /**
     * Checks whether camera audio is muted or disabled.
     * Pass `failClosedWhenMissing = true` for camera-bound audio streams (`AudioRecord` / explicit `camera_id`)
     * so deleting a camera immediately hard-mutes its microphone; standalone non-camera audio sources (e.g.
     * speaker ASR without `camera_id`) pass `failClosedWhenMissing = false`.
     */
    fun isCameraAudioMuted(cameraId: String, failClosedWhenMissing: Boolean = true): Boolean =
        cameras.firstOrNull { it.id == cameraId }?.let { it.audioMuted || !it.enabled } ?: failClosedWhenMissing

    companion object {
        fun defaultDemo(): SpatialTopology = SpatialTopology(
            homeId = "home_demo",
            homeName = "示范之家",
            rooms = listOf(
                Room(id = "entryway", name = "玄关", adjacentRooms = listOf("living_room")),
                Room(
                    id = "living_room",
                    name = "客厅",
                    adjacentRooms = listOf("entryway", "kitchen", "bedroom"),
                ),
                Room(id = "kitchen", name = "厨房", adjacentRooms = listOf("living_room")),
                Room(id = "bedroom", name = "主卧", adjacentRooms = listOf("living_room")),
            ),
            cameras = listOf(
                CameraSpec(
                    id = "cam_entryway",
                    name = "玄关摄像头",
                    primaryRoom = "entryway",
                    visibleRooms = listOf("entryway", "living_room"),
                    linkedDeviceIds = listOf("lock_front", "contact_front_door", "light_entryway"),
                ),
                CameraSpec(
                    id = "cam_living",
                    name = "客厅中控镜头",
                    primaryRoom = "living_room",
                    visibleRooms = listOf("living_room", "entryway"),
                    linkedDeviceIds = listOf("light_living", "ac_living", "tv_living", "radar_living"),
                ),
            ),
        )
    }
}

@Serializable
data class Member(
    val id: String,
    val name: String,
    val role: MemberRole,
    val wifiDeviceNames: List<String> = emptyList(),
    val lockKeyIds: List<String> = emptyList(),
)

@Serializable
data class Pet(
    val id: String,
    val name: String,
    val species: String,
    val appearanceNote: String = "",
)

@Serializable
data class HouseholdRoster(
    val members: List<Member>,
    val pets: List<Pet> = emptyList(),
) {
    fun findMember(memberId: String): Member? =
        members.firstOrNull { it.id == memberId }

    fun findByWifiDevice(deviceName: String): Member? =
        members.firstOrNull { member ->
            member.wifiDeviceNames.any { it.equals(deviceName, ignoreCase = true) }
        }

    fun findByLockKey(keyId: String): Member? =
        members.firstOrNull { member -> keyId in member.lockKeyIds }

    companion object {
        fun defaultDemo(): HouseholdRoster = HouseholdRoster(
            members = listOf(
                Member(
                    id = "member_owner",
                    name = "主人",
                    role = MemberRole.ADMIN,
                    wifiDeviceNames = listOf("My-Phone", "Xiaomi-Pad"),
                    lockKeyIds = listOf("fp_1"),
                ),
            ),
        )
    }
}

@Serializable
enum class Modality {
    VISION,
    AUDIO,
    IOT_STATE,
    IOT_TELEMETRY,
    PRESENCE,
    EXTERNAL,
    HUMAN_OVERRIDE,
    USER_COMMAND,
    SYSTEM,
}

@Serializable
enum class Salience {
    PASSIVE,
    URGENT,
    SAFETY_ALERT,
}

@Serializable
data class MediaRef(
    val cameraId: String,
    val frameId: String,
    val capturedAtMs: Long,
    val salienceScore: Float,
    val captionHint: String? = null,
)

@Serializable
data class PerceptEventInput(
    val eventTimeMs: Long,
    val roomId: String? = null,
    val modality: Modality,
    val salience: Salience,
    val source: String,
    val summary: String,
    val payload: JsonObject = buildJsonObject {},
    val mediaRef: MediaRef? = null,
)

@Serializable
data class PerceptEvent(
    val ingestSeq: Long,
    val eventTimeMs: Long,
    val ingestedAtMs: Long,
    val roomId: String? = null,
    val modality: Modality,
    val salience: Salience,
    val source: String,
    val summary: String,
    val payload: JsonObject,
    val mediaRef: MediaRef? = null,
)

@Serializable
enum class OccupancyStatus {
    OCCUPIED,
    UNCERTAIN,
    EMPTY,
}

@Serializable
data class RoomOccupancy(
    val roomId: String,
    val status: OccupancyStatus,
    val confidence: Float,
    val likelyMembers: List<String>,
    val sinceMs: Long,
    val lastActivityMs: Long,
    val evidence: List<String>,
)

@Serializable
data class IdentityPrior(
    val memberId: String,
    val memberName: String,
    val roomId: String?,
    val confidence: Float,
    val sources: List<String>,
    val updatedAtMs: Long,
)

@Serializable
data class TelemetryMetric(
    val deviceId: String,
    val roomId: String,
    val property: String,
    val value: Double,
    val unit: String,
    val delta5m: Double?,
    val delta30m: Double?,
    val updatedAtMs: Long,
)

@Serializable
enum class AppliancePhase {
    IDLE,
    RUNNING,
    JUST_FINISHED,
}

@Serializable
data class ApplianceState(
    val deviceId: String,
    val roomId: String,
    val phase: AppliancePhase,
    val powerW: Double,
    val updatedAtMs: Long,
    val temperatureC: Double? = null,
    val targetTempC: Double? = null,
    val deviceName: String = "",
)

@Serializable
sealed interface CommandActor {
    @Serializable
    @SerialName("resident")
    data class Resident(val memberId: String) : CommandActor

    @Serializable
    @SerialName("butler")
    data class Butler(val episodeId: String) : CommandActor
}

/**
 * External/Tool device command.
 * Deliberately excludes any caller-supplied cooldown-exemption boolean so an LLM
 * can never self-exempt manual override cooldowns.
 */
@Serializable
data class DeviceCommand(
    val deviceId: String,
    val property: String,
    val value: JsonElement,
    val actor: CommandActor,
    val humanApproved: Boolean = false,
    val reason: String? = null,
)

@Serializable
data class CommandReceipt(
    val deviceId: String,
    val property: String,
    val previousValue: JsonElement?,
    val newValue: JsonElement,
    val risk: ActuationRisk,
    val executedAtMs: Long,
)

@Serializable
data class PendingApproval(
    val token: String,
    val deviceId: String,
    val deviceName: String,
    val roomId: String,
    val property: String,
    val targetValue: JsonElement,
    val expectedPreState: JsonElement?,
    val requestedBy: CommandActor,
    val reason: String?,
    val createdAtMs: Long,
    val expiresAtMs: Long,
)

@Serializable
sealed interface CommandOutcome {
    @Serializable
    @SerialName("executed")
    data class Executed(val receipt: CommandReceipt) : CommandOutcome

    @Serializable
    @SerialName("queued_approval")
    data class QueuedForApproval(val approval: PendingApproval) : CommandOutcome
}

@Serializable
sealed interface WakeReason {
    @Serializable
    @SerialName("safety_alert")
    data class SafetyAlert(val triggerSeqs: List<Long>) : WakeReason

    @Serializable
    @SerialName("immediate_wake")
    data class ImmediateWake(val triggerSeqs: List<Long>) : WakeReason

    @Serializable
    @SerialName("periodic_tick")
    data object PeriodicTick : WakeReason

    @Serializable
    @SerialName("manual_tick")
    data object ManualTick : WakeReason
}

@Serializable
data class TimelineEntry(
    val ingestSeq: Long,
    val eventTimeMs: Long,
    val isLookbackContext: Boolean = false,
    val lateArrival: Boolean = false,
    val roomId: String? = null,
    val modality: Modality,
    val salience: Salience,
    val text: String,
    val mediaRef: MediaRef? = null,
)

@Serializable
data class RoomSnapshot(
    val roomId: String,
    val roomName: String,
    val occupancy: RoomOccupancy?,
    val devices: List<DeviceInfo>,
    val telemetry: List<TelemetryMetric>,
)

@Serializable
data class FusedContextPacket(
    val wakeId: String,
    val createdAtMs: Long,
    val reason: WakeReason,
    val lookbackFromSeq: Long,
    val butlerFromSeq: Long,
    val toSeq: Long,
    val houseMode: HouseMode,
    val primaryRooms: List<String>,
    val timeline: List<TimelineEntry>,
    val selectedKeyframes: List<MediaRef>,
    val primaryRoomSnapshots: List<RoomSnapshot>,
    val otherRoomSummaries: List<String>,
    val identityPriors: List<IdentityPrior>,
    val activeCooldowns: List<CooldownSummary>,
    val renderedPromptPreview: String,
)

@Serializable
data class CooldownSummary(
    val deviceId: String,
    val property: String,
    val houseMode: HouseMode,
    val untilMs: Long,
    val reason: String,
)

@Serializable
data class OverrideRecord(
    val id: String,
    val deviceId: String,
    val roomId: String,
    val property: String,
    val butlerValue: JsonElement,
    val residentValue: JsonElement,
    val originatingEpisodeId: String,
    val houseMode: HouseMode,
    val detectedAtMs: Long,
    val cooldownUntilMs: Long,
)

@Serializable
enum class ActionLedgerStatus {
    IN_FLIGHT,
    SUCCEEDED,
}

@Serializable
data class ActionLedgerEntry(
    val baseButlerSeq: Long,
    val actionKind: String,
    val targetKey: String,
    val targetValue: JsonElement,
    val status: ActionLedgerStatus,
    val updatedAtMs: Long,
)

@Serializable
data class WorldSummaryView(
    val homeEpoch: Long,
    val hostInstanceId: String,
    val hostRunState: HostRunState,
    val thermalStage: ThermalStage,
    val batteryTempCelsius: Float,
    val homeName: String,
    val houseMode: HouseMode,
    val topology: SpatialTopology,
    val roster: HouseholdRoster,
    val egressPolicy: EgressPolicy,
    val rooms: List<RoomSnapshot>,
    val identityPriors: List<IdentityPrior>,
    val appliances: List<ApplianceState>,
)

@Serializable
data class SchedulerConfig(
    val periodicTickSecs: Long = 120,
    val burstCoalesceMs: Long = 1_500,
    val burstMaxWaitMs: Long = 3_000,
    val lookbackWindowMs: Long = 24L * 60L * 60L * 1_000L,
)

@Serializable
data class OverviewStatus(
    val homeEpoch: Long,
    val hostInstanceId: String,
    val hostRunState: HostRunState,
    val thermalStage: ThermalStage,
    val batteryTempCelsius: Float,
    val isCharging: Boolean,
    val homeName: String,
    val driverName: String,
    val houseMode: HouseMode,
    val latestIngestSeq: Long,
    val gateSeq: Long,
    val butlerSeq: Long,
    val pendingButlerEventCount: Long,
    val totalButlerWakes: Int,
    val totalGateChecks: Int,
    val pendingApprovals: List<PendingApproval>,
    val activeCooldowns: List<CooldownSummary>,
    val scheduler: SchedulerConfig,
    val lastWakeAtMs: Long?,
    val adultPinConfigured: Boolean = false,
    val perceptionPaused: Boolean = false,
    val disturbanceSensitivity: DisturbanceSensitivity = DisturbanceSensitivity.BALANCED,
)

@Serializable
enum class LlmHealthState {
    HEALTHY,
    RECOVERABLE_BACKOFF,
    CONFIG_ERROR,
}

@Serializable
data class LlmHealthStatus(
    val state: LlmHealthState = LlmHealthState.HEALTHY,
    val message: String = "",
    val model: String = "",
    val updatedAtMs: Long = 0L,
    val retryAfterMs: Long = 0L,
    val consecutiveFailures: Int = 0,
)

@Serializable
data class CloudGatewayProfile(
    val profileId: String,
    val name: String,
    val baseUrl: String,
    val primaryModel: String,
    val hasApiKey: Boolean = false,
    val updatedAtMs: Long = 0L,
)

sealed class MilocoException(override val message: String) : RuntimeException(message) {
    class DeviceNotFound(val deviceId: String) :
        MilocoException("设备不存在: $deviceId")

    class IrreversibleApprovalRequired(val deviceId: String, val property: String, detail: String = "") :
        MilocoException("不可逆高危动作 '$deviceId.$property' 须经授权成年住户当次核身确认${if (detail.isNotEmpty()) " ($detail)" else ""}")

    class StaleApproval(val detail: String) :
        MilocoException("高危审批单已过期或设备前置状态已改变，拒绝执行过时指令: $detail")

    class OverrideCooldownActive(val deviceId: String, val property: String, val untilMs: Long) :
        MilocoException("设备 '$deviceId.$property' 处于人工接管/中枢避让冷却期（至 $untilMs）")

    class PrivacyGateRejected(val detail: String) :
        MilocoException("隐私门禁硬拒收未遮蔽或禁录媒体: $detail")

    class InvalidSnapshot(val detail: String) :
        MilocoException("整家快照校验失败: $detail")

    class HostStandbyRestricted(val state: HostRunState) :
        MilocoException("当前设备处于 $state 非主控状态，已停用控家写操作以防双主冲突")
}

fun JsonPrimitive.booleanOrNullCompat(): Boolean? =
    if (isString) null else content.toBooleanStrictOrNull()
