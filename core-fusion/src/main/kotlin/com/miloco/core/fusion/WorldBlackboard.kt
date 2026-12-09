package com.miloco.core.fusion

import com.miloco.core.domain.AppliancePhase
import com.miloco.core.domain.ApplianceState
import com.miloco.core.domain.CameraSpec
import com.miloco.core.domain.CooldownSummary
import com.miloco.core.domain.DeviceCategory
import com.miloco.core.domain.DeviceInfo
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.FusedContextPacket
import com.miloco.core.domain.HostRunState
import com.miloco.core.domain.HouseMode
import com.miloco.core.domain.HouseholdRoster
import com.miloco.core.domain.IdentityPrior
import com.miloco.core.domain.MediaRef
import com.miloco.core.domain.Modality
import com.miloco.core.domain.OccupancyStatus
import com.miloco.core.domain.PerceptEvent
import com.miloco.core.domain.PrivacyMask
import com.miloco.core.domain.Room
import com.miloco.core.domain.RoomOccupancy
import com.miloco.core.domain.RoomSnapshot
import com.miloco.core.domain.Salience
import com.miloco.core.domain.SpatialTopology
import com.miloco.core.domain.TelemetryMetric
import com.miloco.core.domain.ThermalStage
import com.miloco.core.domain.TimelineEntry
import com.miloco.core.domain.WakeReason
import com.miloco.core.domain.WorldSummaryView
import com.miloco.core.domain.booleanOrNullCompat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import java.util.TreeMap
import java.util.TreeSet
import java.util.UUID
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

data class FusionEffects(
    val promotedAlerts: List<Pair<String?, String>> = emptyList(),
)

/**
 * Enforces `EgressPolicy` per-modality stripping before any remote LLM/VLM/Verifier HTTP egress.
 */
object EgressGate {
    fun sanitizePacketForRemote(packet: FusedContextPacket, policy: EgressPolicy): FusedContextPacket? {
        if (!policy.canSendText) return null
        if (policy.canSendKeyframes) return packet
        return packet.copy(
            selectedKeyframes = emptyList(),
            timeline = packet.timeline.map { it.copy(mediaRef = null) },
        )
    }
}

/**
 * 0-Token in-memory World Blackboard maintaining exact-type live device properties
 * (guarded by per-property monotonic `eventTimeMs`), rolling telemetry slopes across sparse
 * intervals, room occupancy confidence with exact-value debounce, cross-modal identity priors,
 * and bounded per-camera privacy-masked keyframe ring buffers.
 */
class WorldBlackboard private constructor(
    var homeEpoch: Long,
    var hostInstanceId: String,
    var hostRunState: HostRunState,
    var thermalStage: ThermalStage,
    var batteryTempCelsius: Float,
    @Volatile
    var topology: SpatialTopology,
    var roster: HouseholdRoster,
    var houseMode: HouseMode,
    var egressPolicy: EgressPolicy,
    initialDevices: List<DeviceInfo>,
    initNowMs: Long,
) {
    private data class TelemetrySample(val tsMs: Long, val value: Double)

    private val devices = TreeMap<String, DeviceInfo>().apply {
        for (d in initialDevices) put(d.id, d)
    }
    private val devicePropUpdatedAt = HashMap<Pair<String, String>, Long>()
    private val telemetryHistory = HashMap<Pair<String, String>, ArrayList<TelemetrySample>>()
    private val telemetryLatest = TreeMap<String, TelemetryMetric>()
    private val appliances = TreeMap<String, ApplianceState>()
    private val occupancy = TreeMap<String, RoomOccupancy>().apply {
        for (room in topology.rooms) {
            put(
                room.id,
                RoomOccupancy(
                    roomId = room.id,
                    status = OccupancyStatus.EMPTY,
                    confidence = 0.1f,
                    likelyMembers = emptyList(),
                    sinceMs = initNowMs,
                    lastActivityMs = initNowMs,
                    evidence = listOf("初始化默认无人"),
                ),
            )
        }
    }
    private val identityPriors = TreeMap<String, IdentityPrior>()
    private val cameraFrames = HashMap<String, ArrayDeque<MediaRef>>()
    private val maxFramesPerCamera = 24
    var lastWakeMaxEventTimeMs: Long? = null

    companion object {
        private val clockFmt: DateTimeFormatter =
            DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())

        fun createUnseeded(
            topology: SpatialTopology,
            roster: HouseholdRoster,
            devices: List<DeviceInfo>,
            houseMode: HouseMode,
            homeEpoch: Long = 1L,
            hostInstanceId: String = "host_default",
            hostRunState: HostRunState = HostRunState.HOME_HOST,
            egressPolicy: EgressPolicy = EgressPolicy(),
            nowMs: Long = System.currentTimeMillis(),
        ): WorldBlackboard = WorldBlackboard(
            homeEpoch = homeEpoch,
            hostInstanceId = hostInstanceId,
            hostRunState = hostRunState,
            thermalStage = ThermalStage.NORMAL,
            batteryTempCelsius = 32.0f,
            topology = topology,
            roster = roster,
            houseMode = houseMode,
            egressPolicy = egressPolicy,
            initialDevices = devices,
            initNowMs = nowMs,
        )

        fun createSeeded(
            topology: SpatialTopology,
            roster: HouseholdRoster,
            devices: List<DeviceInfo>,
            houseMode: HouseMode,
            nowMs: Long = System.currentTimeMillis(),
        ): WorldBlackboard = createUnseeded(
            topology = topology,
            roster = roster,
            devices = devices,
            houseMode = houseMode,
            nowMs = nowMs,
        ).also { it.seedMissingTelemetry(nowMs) }
    }

    fun seedMissingTelemetry(nowMs: Long) {
        val snapshot = devices.values.toList()
        for (dev in snapshot) {
            for ((prop, rawVal) in dev.properties) {
                val num = (rawVal as? JsonPrimitive)?.doubleOrNull ?: continue
                if (prop in setOf("temperature", "humidity", "co2", "power_w", "appliance_temp")) {
                    val key = "${dev.id}::$prop"
                    if (!telemetryLatest.containsKey(key)) {
                        recordScalar(dev.id, dev.roomId, prop, num, nowMs)
                    }
                }
            }
        }
    }

    fun syncDevices(newDevices: List<DeviceInfo>) {
        devices.clear()
        for (d in newDevices) {
            devices[d.id] = d
        }
    }

    fun syncDevicesAndRooms(
        newDevices: List<DeviceInfo>,
        extraRoomNames: Map<String, String> = emptyMap(),
        nowMs: Long = System.currentTimeMillis(),
    ) {
        syncDevices(newDevices)
        devicePropUpdatedAt.clear()
        telemetryLatest.clear()
        telemetryHistory.clear()
        appliances.clear()
        ensureRoomsRegistered(newDevices, extraRoomNames, nowMs)
        ensureCameraDevicesRegistered(newDevices)
        seedMissingTelemetry(nowMs)
    }

    fun reconcileAuthoritativeDevicesAndRooms(
        latestDevices: List<DeviceInfo>,
        extraRoomNames: Map<String, String> = emptyMap(),
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        var changed = ensureRoomsRegistered(latestDevices, extraRoomNames, nowMs)
        if (ensureCameraDevicesRegistered(latestDevices)) {
            changed = true
        }
        val validIds = latestDevices.map { it.id }.toSet()
        if (devices.keys.retainAll(validIds)) {
            changed = true
            telemetryLatest.keys.removeIf { it.substringBefore("::") !in validIds }
            telemetryHistory.keys.removeIf { it.first !in validIds }
            appliances.keys.retainAll(validIds)
        }
        for (d in latestDevices) {
            val existing = devices[d.id]
            if (existing == null) {
                devices[d.id] = d
                changed = true
            } else {
                val mergedProps = LinkedHashMap(existing.properties)
                for ((prop, liveVal) in d.properties) {
                    // Refresh any property without a local monotonic timestamp (e.g. stale pre-outage boot cache)!
                    if (!devicePropUpdatedAt.containsKey(d.id to prop)) {
                        mergedProps[prop] = liveVal
                    }
                }
                if (existing.online != d.online ||
                    existing.name != d.name ||
                    existing.roomId != d.roomId ||
                    existing.category != d.category ||
                    existing.model != d.model ||
                    existing.writableProperties != d.writableProperties ||
                    existing.propertyLabels != d.propertyLabels ||
                    mergedProps != existing.properties
                ) {
                    devices[d.id] = existing.copy(
                        name = d.name,
                        roomId = d.roomId,
                        category = d.category,
                        online = d.online,
                        properties = mergedProps,
                        writableProperties = d.writableProperties,
                        model = d.model,
                        propertyLabels = d.propertyLabels,
                    )
                    changed = true
                }
            }
        }
        seedMissingTelemetry(nowMs)
        return changed
    }

    private fun ensureRoomsRegistered(
        candidateDevices: List<DeviceInfo>,
        extraRoomNames: Map<String, String>,
        nowMs: Long,
    ): Boolean {
        val knownIds = topology.rooms.map { it.id }.toMutableSet()
        val addedRooms = ArrayList<Room>()
        for (d in candidateDevices) {
            if (d.roomId.isNotBlank() && knownIds.add(d.roomId)) {
                addedRooms.add(
                    Room(
                        id = d.roomId,
                        name = extraRoomNames[d.roomId] ?: d.roomId,
                    ),
                )
                occupancy.putIfAbsent(
                    d.roomId,
                    RoomOccupancy(
                        roomId = d.roomId,
                        status = OccupancyStatus.EMPTY,
                        confidence = 0.1f,
                        likelyMembers = emptyList(),
                        sinceMs = nowMs,
                        lastActivityMs = nowMs,
                        evidence = listOf("新发现房间默认无人"),
                    ),
                )
            }
        }
        if (addedRooms.isNotEmpty()) {
            topology = topology.copy(rooms = topology.rooms + addedRooms)
            return true
        }
        return false
    }

    /**
     * Automatically registers discovered physical `DeviceCategory.CAMERA` IoT devices (such as
     * Xiaomi Mi Home smart cameras) into `topology.cameras` with `linkedDeviceIds` bound so
     * physical shutter-sleep tracking, `<house_atlas>` visibility, and per-camera LAN snapshot
     * bindings work out-of-the-box without overwriting any existing user-edited camera specs.
     */
    private fun ensureCameraDevicesRegistered(candidateDevices: List<DeviceInfo>): Boolean {
        val activeDeviceIds = candidateDevices.map { it.id }.toSet()
        val activeCameraDeviceIds = candidateDevices
            .filter { it.category == DeviceCategory.CAMERA }
            .map { it.id }
            .toSet()
        var changed = false
        // Prune auto-registered `cam_miot_*` specs whose linked physical camera is no longer in the active home
        // (e.g. after switching Xiaomi homes), AND prune default mock demo cameras (`cam_entryway` / `cam_living`)
        // once a real smart-home driver replaces the mock devices (`lock_front` / `light_living`).
        val keptCams = topology.cameras.filter { cam ->
            val isStaleDemoCam = candidateDevices.isNotEmpty() &&
                ((cam.id == "cam_entryway" && "lock_front" in cam.linkedDeviceIds && "lock_front" !in activeDeviceIds) ||
                    (cam.id == "cam_living" && "light_living" in cam.linkedDeviceIds && "light_living" !in activeDeviceIds))
            if (isStaleDemoCam) {
                changed = true
                false
            } else if (cam.id.startsWith("cam_miot_") && cam.linkedDeviceIds.isNotEmpty()) {
                val stillPresent = cam.linkedDeviceIds.any { it in activeCameraDeviceIds }
                if (!stillPresent) changed = true
                stillPresent
            } else {
                true
            }
        }
        val addedCams = ArrayList<CameraSpec>()
        for (d in candidateDevices) {
            if (d.category != DeviceCategory.CAMERA) continue
            val autoId = "cam_miot_${d.id}"
            val alreadyTracked = keptCams.any { cam ->
                cam.id == d.id || cam.id == autoId || d.id in cam.linkedDeviceIds
            } || addedCams.any { it.id == autoId }
            if (!alreadyTracked) {
                addedCams.add(
                    CameraSpec(
                        id = autoId,
                        name = d.name,
                        primaryRoom = d.roomId,
                        visibleRooms = listOf(d.roomId),
                        linkedDeviceIds = listOf(d.id),
                        audioMuted = true, // Privacy-first default
                        enabled = false, // Explicit opt-in per camera (prevents auto-streaming unapproved rooms or exhausting camera P2P slots)
                    ),
                )
            }
        }
        if (changed || addedCams.isNotEmpty()) {
            topology = topology.copy(cameras = keptCams + addedCams)
            return true
        }
        return false
    }

    fun copyFrom(other: WorldBlackboard) {
        homeEpoch = other.homeEpoch
        hostInstanceId = other.hostInstanceId
        hostRunState = other.hostRunState
        thermalStage = other.thermalStage
        batteryTempCelsius = other.batteryTempCelsius
        topology = other.topology
        roster = other.roster
        houseMode = other.houseMode
        egressPolicy = other.egressPolicy
        lastWakeMaxEventTimeMs = other.lastWakeMaxEventTimeMs
        devices.clear(); devices.putAll(other.devices)
        devicePropUpdatedAt.clear(); devicePropUpdatedAt.putAll(other.devicePropUpdatedAt)
        telemetryHistory.clear(); telemetryHistory.putAll(other.telemetryHistory)
        telemetryLatest.clear(); telemetryLatest.putAll(other.telemetryLatest)
        appliances.clear(); appliances.putAll(other.appliances)
        occupancy.clear(); occupancy.putAll(other.occupancy)
        identityPriors.clear(); identityPriors.putAll(other.identityPriors)
        cameraFrames.clear(); cameraFrames.putAll(other.cameraFrames)
    }

    /**
     * Updates a camera's privacy masks and IMMEDIATELY purges its in-memory keyframe ring buffer
     * so older frames masked under narrower bounds can never be inspected or sent out.
     */
    fun updateCameraPrivacyMasks(cameraId: String, newMasks: List<PrivacyMask>) {
        topology = topology.copy(
            cameras = topology.cameras.map { cam ->
                if (cam.id == cameraId) cam.copy(privacyMasks = newMasks) else cam
            },
        )
        cameraFrames.remove(cameraId)
    }

    fun upsertCameraSpec(spec: com.miloco.core.domain.CameraSpec) {
        val cleanSpec = spec.copy(
            id = spec.id.trim(),
            name = spec.name.trim().ifEmpty { spec.id.trim() },
            perceptionPrompt = spec.perceptionPrompt.trim().take(500),
        )
        val existing = topology.cameras
        val replaced = if (existing.any { it.id == cleanSpec.id }) {
            existing.map { if (it.id == cleanSpec.id) cleanSpec else it }
        } else {
            existing + cleanSpec
        }
        topology = topology.copy(cameras = replaced)
        cameraFrames.remove(cleanSpec.id)
    }

    fun removeCameraSpec(cameraId: String): Boolean {
        val before = topology.cameras.size
        val next = topology.cameras.filterNot { it.id == cameraId }
        if (next.size == before) return false
        topology = topology.copy(cameras = next)
        cameraFrames.remove(cameraId)
        return true
    }

    fun computeSleepingCameraIds(): Set<String> {
        val sleeping = HashSet<String>()
        for (cam in topology.cameras) {
            val linked = (cam.linkedDeviceIds + cam.id).distinct()
            val anyClosed = linked.any { devId ->
                val dev = devices[devId]
                dev != null &&
                    dev.category == com.miloco.core.domain.DeviceCategory.CAMERA &&
                    (dev.properties["on"] as? JsonPrimitive)?.booleanOrNullCompat() == false
            }
            if (anyClosed) sleeping.add(cam.id)
        }
        return sleeping
    }

    /**
     * Updates a device property only if `tsMs >= lastUpdatedTs`, preventing late out-of-order
     * packets from regressing live `WorldState`. Returns `true` iff the stored value changed.
     */
    fun updateDevicePropertyAt(
        deviceId: String,
        property: String,
        value: JsonElement,
        tsMs: Long,
    ): Boolean {
        val propKey = deviceId to property
        val prevTs = devicePropUpdatedAt[propKey]
        if (prevTs != null && tsMs < prevTs) {
            return false
        }
        val dev = devices[deviceId] ?: return false
        devicePropUpdatedAt[propKey] = tsMs
        val prevVal = dev.properties[property]
        if (prevVal == value) {
            return false
        }
        val nextProps = LinkedHashMap(dev.properties).apply { put(property, value) }
        devices[deviceId] = dev.copy(properties = nextProps)
        return true
    }

    fun deviceRoom(deviceId: String): String? = devices[deviceId]?.roomId
    fun getDevice(deviceId: String): DeviceInfo? = devices[deviceId]
    fun allDevices(): List<DeviceInfo> = devices.values.toList()

    fun applyEvent(event: PerceptEvent): FusionEffects {
        val alerts = ArrayList<Pair<String?, String>>()
        event.mediaRef?.takeIf { it.privacyMasked }?.let { pushMediaFrame(it) }

        when (event.modality) {
            Modality.PRESENCE -> applyPresence(event)
            Modality.IOT_STATE -> applyIotState(event)
            Modality.IOT_TELEMETRY -> applyTelemetry(event, alerts)
            Modality.VISION -> applyVision(event)
            Modality.USER_COMMAND -> {
                event.roomId?.let { boostOccupancy(it, 0.85f, "主动交互活动", event.eventTimeMs, null) }
            }
            Modality.AUDIO -> {
                // Raw unclassified ambient acoustic segments (or transient impact impulses) may be
                // chair scrapes, slams, or TV noise — only boost confirmed occupancy once speech is
                // verified (transcript present or non-raw-PCM verified voice event).
                val isRawPcm = (event.payload["in_memory_pcm16k"] as? JsonPrimitive)?.booleanOrNullCompat() == true
                val isTransient = (event.payload["is_transient_impulse"] as? JsonPrimitive)?.booleanOrNullCompat() == true
                val hasTranscript = !event.payload["transcript"]?.jsonPrimitive?.contentOrNull.isNullOrBlank()
                if (!isTransient && (!isRawPcm || hasTranscript)) {
                    event.roomId?.let { boostOccupancy(it, 0.85f, "音频人声活动", event.eventTimeMs, null) }
                }
            }
            Modality.HUMAN_OVERRIDE -> {
                val devId = event.payload["deviceId"]?.jsonPrimitive?.contentOrNull
                val prop = event.payload["property"]?.jsonPrimitive?.contentOrNull
                val resVal = event.payload["residentValue"]
                if (devId != null && prop != null && resVal != null) {
                    updateDevicePropertyAt(devId, prop, resVal, event.eventTimeMs)
                }
                event.roomId?.let { boostOccupancy(it, 0.98f, "住户手动操作设备", event.eventTimeMs, null) }
            }
            Modality.EXTERNAL, Modality.SYSTEM -> Unit
        }
        return FusionEffects(promotedAlerts = alerts)
    }

    private fun pushMediaFrame(media: MediaRef) {
        if (!media.privacyMasked) return
        val buf = cameraFrames.getOrPut(media.cameraId) { ArrayDeque() }
        if (buf.size >= maxFramesPerCamera) {
            val lowSalience = buf.firstOrNull { it.salienceScore < 0.6f }
            if (lowSalience != null) {
                buf.remove(lowSalience)
            } else {
                buf.pollFirst()
            }
        }
        buf.addLast(media)
    }

    private fun applyPresence(event: PerceptEvent) {
        val kind = event.payload["event"]?.jsonPrimitive?.contentOrNull ?: ""
        val wifiDevice = event.payload["wifi_device"]?.jsonPrimitive?.contentOrNull ?: ""
        val member = roster.findByWifiDevice(wifiDevice) ?: return

        if (kind == "wifi_joined") {
            val existing = identityPriors[member.id]
            val mergedSources = ((existing?.sources ?: emptyList()) + "wifi_join").distinct()
            val updatedAt = maxOf(existing?.updatedAtMs ?: event.eventTimeMs, event.eventTimeMs)
            identityPriors[member.id] = IdentityPrior(
                memberId = member.id,
                memberName = member.name,
                roomId = existing?.roomId ?: "entryway",
                confidence = maxOf(existing?.confidence ?: 0f, 0.78f),
                sources = mergedSources,
                updatedAtMs = updatedAt,
            )
            if (houseMode == HouseMode.AWAY) {
                houseMode = HouseMode.HOME
            }
        } else if (kind == "wifi_left") {
            identityPriors.remove(member.id)
        }
    }

    private fun applyIotState(event: PerceptEvent) {
        val devId = event.payload["device_id"]?.jsonPrimitive?.contentOrNull ?: return
        val prop = event.payload["property"]?.jsonPrimitive?.contentOrNull ?: return
        val value = event.payload["value"] ?: return

        val changed = updateDevicePropertyAt(devId, prop, value, event.eventTimeMs)
        val roomId = event.roomId ?: deviceRoom(devId) ?: "living_room"

        val lockKeyId = event.payload["lock_key_id"]?.jsonPrimitive?.contentOrNull
        if (lockKeyId != null) {
            roster.findByLockKey(lockKeyId)?.let { member ->
                val existing = identityPriors[member.id]
                val mergedSources = ((existing?.sources ?: emptyList()) + "lock_fp").distinct()
                val conf = if ("wifi_join" in mergedSources) 0.97f else 0.92f
                identityPriors[member.id] = IdentityPrior(
                    memberId = member.id,
                    memberName = member.name,
                    roomId = roomId,
                    confidence = conf,
                    sources = mergedSources,
                    updatedAtMs = event.eventTimeMs,
                )
                boostOccupancy(roomId, 0.95f, "门锁指纹开锁", event.eventTimeMs, member.name)
            }
        }

        val boolVal = (value as? JsonPrimitive)?.booleanOrNullCompat()
        when (prop) {
            "presence" -> {
                if (boolVal == true) {
                    val alreadyOccupied = occupancy[roomId]?.status == OccupancyStatus.OCCUPIED
                    if (changed || !alreadyOccupied) {
                        boostOccupancy(roomId, 0.92f, "毫米波人在传感器", event.eventTimeMs, null)
                    }
                } else if (boolVal == false) {
                    decayOccupancy(roomId, "毫米波报告无人", event.eventTimeMs)
                }
            }
            "open" -> {
                if (boolVal == true && changed) {
                    boostOccupancy(roomId, 0.80f, "门磁打开", event.eventTimeMs, null)
                }
            }
            "on" -> {
                val isManual = event.payload["actor"]?.jsonPrimitive?.contentOrNull == "resident"
                if (boolVal == true && isManual) {
                    boostOccupancy(roomId, 0.90f, "手动开关设备", event.eventTimeMs, null)
                }
            }
        }
    }

    private fun applyTelemetry(event: PerceptEvent, alerts: MutableList<Pair<String?, String>>) {
        val devId = event.payload["device_id"]?.jsonPrimitive?.contentOrNull ?: return
        val prop = event.payload["property"]?.jsonPrimitive?.contentOrNull ?: return
        val num = (event.payload["value"] as? JsonPrimitive)?.doubleOrNull ?: return
        val roomId = event.roomId ?: deviceRoom(devId) ?: "living_room"

        updateDevicePropertyAt(devId, prop, JsonPrimitive(num), event.eventTimeMs)
        recordScalar(devId, roomId, prop, num, event.eventTimeMs)?.let { msg ->
            alerts.add(roomId to msg)
        }
    }

    private fun recordScalar(
        deviceId: String,
        roomId: String,
        property: String,
        value: Double,
        tsMs: Long,
    ): String? {
        val histKey = deviceId to property
        val latestKey = "$deviceId::$property"
        val prevVal = telemetryLatest[latestKey]?.value

        val hist = telemetryHistory.getOrPut(histKey) { ArrayList() }
        val insertIdx = hist.indexOfFirst { it.tsMs > tsMs }
        if (insertIdx < 0) {
            hist.add(TelemetrySample(tsMs, value))
        } else {
            hist.add(insertIdx, TelemetrySample(tsMs, value))
        }
        val newestTs = hist.lastOrNull()?.tsMs ?: tsMs
        val cutoff = newestTs - 35 * 60 * 1_000L
        hist.removeAll { it.tsMs < cutoff }

        val delta5m = sampleDelta(hist, tsMs, 5 * 60 * 1_000L, value)
        val delta30m = sampleDelta(hist, tsMs, 30 * 60 * 1_000L, value)

        val unit = when (property) {
            "temperature", "appliance_temp" -> "°C"
            "humidity" -> "%"
            "co2" -> "ppm"
            "power_w" -> "W"
            else -> ""
        }

        val prevMetric = telemetryLatest[latestKey]
        if (prevMetric == null || tsMs >= prevMetric.updatedAtMs) {
            telemetryLatest[latestKey] = TelemetryMetric(
                deviceId = deviceId,
                roomId = roomId,
                property = property,
                value = value,
                unit = unit,
                delta5m = delta5m,
                delta30m = delta30m,
                updatedAtMs = tsMs,
            )
        }

        if (property == "power_w") {
            val prevApp = appliances[deviceId]
            if (prevApp == null || tsMs >= prevApp.updatedAtMs) {
                val prevPhase = prevApp?.phase ?: AppliancePhase.IDLE
                val nextPhase = when {
                    value >= 300.0 -> AppliancePhase.RUNNING
                    prevPhase == AppliancePhase.RUNNING && value <= 15.0 -> AppliancePhase.JUST_FINISHED
                    value <= 15.0 -> AppliancePhase.IDLE
                    else -> prevPhase
                }
                appliances[deviceId] = ApplianceState(
                    deviceId = deviceId,
                    roomId = roomId,
                    phase = nextPhase,
                    powerW = value,
                    updatedAtMs = tsMs,
                    temperatureC = prevApp?.temperatureC,
                    targetTempC = prevApp?.targetTempC,
                    deviceName = prevApp?.deviceName ?: devices[deviceId]?.name ?: deviceId,
                )
                if (nextPhase == AppliancePhase.JUST_FINISHED) {
                    return "家电 $deviceId 功率由高负载回落至 ${"%.1f".format(value)}W，疑似刚刚运行完成"
                }
            }
        }

        if (property == "appliance_temp") {
            val dev = devices[deviceId]
            val targetTemp = (dev?.properties?.get("target_temp") as? JsonPrimitive)?.doubleOrNull
            val prevApp = appliances[deviceId]
            if (prevApp == null || tsMs >= prevApp.updatedAtMs) {
                val prevPhase = prevApp?.phase ?: AppliancePhase.IDLE
                val instantRising = prevVal != null && value >= prevVal + 2.0
                val risingTemp = instantRising || (delta5m != null && delta5m >= 4.0 && (prevVal == null || value >= prevVal))
                val isActivelyHeating = when (prevPhase) {
                    // Once JUST_FINISHED, NEVER flip back to RUNNING from static targetTemp OR stale positive 5m delta while cooling!
                    AppliancePhase.JUST_FINISHED -> value >= 48.0 && instantRising
                    else -> value >= 48.0 && (
                        risingTemp ||
                            (prevPhase == AppliancePhase.IDLE && targetTemp != null && targetTemp >= 45.0 && value >= 55.0)
                        )
                }
                val recentPeak = hist.filter { it.tsMs >= tsMs - 10 * 60_000L }.maxOfOrNull { it.value } ?: value
                val finishedCooling = prevPhase == AppliancePhase.RUNNING && (
                    value <= 42.0 ||
                        (recentPeak >= 65.0 && (recentPeak - value) >= 15.0)
                    )
                val nextPhase = when {
                    finishedCooling -> AppliancePhase.JUST_FINISHED
                    isActivelyHeating -> AppliancePhase.RUNNING
                    prevPhase == AppliancePhase.RUNNING && value >= 45.0 -> AppliancePhase.RUNNING
                    value <= 42.0 -> AppliancePhase.IDLE
                    else -> prevPhase
                }
                appliances[deviceId] = ApplianceState(
                    deviceId = deviceId,
                    roomId = roomId,
                    phase = nextPhase,
                    powerW = prevApp?.powerW ?: 0.0,
                    updatedAtMs = tsMs,
                    temperatureC = value,
                    targetTempC = targetTemp,
                    deviceName = dev?.name ?: deviceId,
                )
                if (nextPhase == AppliancePhase.JUST_FINISHED && prevPhase == AppliancePhase.RUNNING) {
                    val label = dev?.name ?: deviceId
                    return "${topology.roomName(roomId)} $label 已从加热态回落（当前 ${"%.0f".format(value)}°C），疑似刚刚加热完成"
                }
            }
            // Kitchen appliance cavity/water heating MUST NEVER trigger room temperature spike alarms!
            return null
        }

        val devCategory = devices[deviceId]?.category
        val isAmbientTempSensor = devCategory == null || devCategory == DeviceCategory.CLIMATE_SENSOR
        if (property == "temperature" && isAmbientTempSensor && delta5m != null && abs(delta5m) >= 2.5) {
            val sign = if (delta5m >= 0) "+" else ""
            return "${topology.roomName(roomId)} 温度 5 分钟内突变 $sign${"%.1f".format(delta5m)}°C（当前 ${"%.1f".format(value)}°C）"
        }
        if (property == "co2" && value >= 1200.0 && (prevVal ?: 0.0) < 1200.0) {
            return "${topology.roomName(roomId)} CO₂ 越过 1200ppm 阈值（当前 ${value.roundToInt()}ppm）"
        }
        return null
    }

    private fun sampleDelta(
        hist: List<TelemetrySample>,
        nowMs: Long,
        windowMs: Long,
        current: Double,
    ): Double? {
        val prior = hist.filter { it.tsMs < nowMs }
        if (prior.isEmpty()) return null
        val target = nowMs - windowMs
        val baseline = prior.lastOrNull { it.tsMs <= target } ?: prior.first()
        return ((current - baseline.value) * 100.0).roundToInt() / 100.0
    }

    private fun applyVision(event: PerceptEvent) {
        val room = event.roomId ?: return
        val persons = (event.payload["person_count"] as? JsonPrimitive)?.longOrNull ?: 0L
        if (persons > 0L) {
            val inferredMember = identityPriors.values
                .filter { p ->
                    (event.eventTimeMs - p.updatedAtMs) <= 120_000L &&
                        (p.roomId == room || "wifi_join" in p.sources)
                }
                .maxByOrNull { it.confidence }
                ?.let { p ->
                    "${p.memberName} (先验:${p.sources.joinToString("+")}, ${(p.confidence * 100).roundToInt()}%)"
                }
            boostOccupancy(room, 0.88f, "视觉检测到人体", event.eventTimeMs, inferredMember)
        }
    }

    private fun boostOccupancy(
        roomId: String,
        confidence: Float,
        evidenceLabel: String,
        nowMs: Long,
        likelyMember: String?,
    ) {
        val prev = occupancy[roomId]
        val wasOccupied = prev?.status == OccupancyStatus.OCCUPIED
        val since = if (wasOccupied) prev!!.sinceMs else nowMs
        val lastAct = if (!wasOccupied) nowMs else maxOf(prev!!.lastActivityMs, nowMs)
        val mergedEvidence = ((prev?.evidence ?: emptyList()) + evidenceLabel).distinct().takeLast(4)
        val mergedMembers = if (likelyMember != null) {
            ((prev?.likelyMembers ?: emptyList()) + likelyMember).distinct()
        } else {
            prev?.likelyMembers ?: emptyList()
        }
        occupancy[roomId] = RoomOccupancy(
            roomId = roomId,
            status = OccupancyStatus.OCCUPIED,
            confidence = maxOf(prev?.confidence ?: 0.1f, confidence).coerceAtMost(0.99f),
            likelyMembers = mergedMembers,
            sinceMs = since,
            lastActivityMs = lastAct,
            evidence = mergedEvidence,
        )
    }

    private fun decayOccupancy(roomId: String, evidenceLabel: String, nowMs: Long) {
        val prev = occupancy[roomId] ?: return
        val quietSecs = (nowMs - prev.lastActivityMs) / 1000L
        occupancy[roomId] = if (quietSecs > 15L) {
            prev.copy(
                status = OccupancyStatus.EMPTY,
                confidence = 0.15f,
                likelyMembers = emptyList(),
                sinceMs = nowMs,
                evidence = listOf(evidenceLabel),
            )
        } else {
            prev.copy(
                status = OccupancyStatus.UNCERTAIN,
                confidence = 0.45f,
                evidence = listOf(evidenceLabel),
            )
        }
    }

    fun worldSummary(): WorldSummaryView = WorldSummaryView(
        homeEpoch = homeEpoch,
        hostInstanceId = hostInstanceId,
        hostRunState = hostRunState,
        thermalStage = thermalStage,
        batteryTempCelsius = batteryTempCelsius,
        homeName = topology.homeName,
        houseMode = houseMode,
        topology = topology,
        roster = roster,
        egressPolicy = egressPolicy,
        rooms = topology.rooms.map { roomSnapshot(it.id) },
        identityPriors = identityPriors.values.toList(),
        appliances = appliances.values.toList(),
    )

    private fun roomSnapshot(roomId: String): RoomSnapshot = RoomSnapshot(
        roomId = roomId,
        roomName = topology.roomName(roomId),
        occupancy = occupancy[roomId],
        devices = devices.values.filter { it.roomId == roomId },
        telemetry = telemetryLatest.values.filter { it.roomId == roomId },
    )

    /**
     * Two-interval context packet builder:
     * - `lookbackEvents` (`[lookbackFromSeq..butlerFromSeq]`): read-only causal background (`[前序已读铺垫]`)
     * - `newEvents` (`(butlerFromSeq..toSeq]`): unconsumed events requiring evaluation in this wake!
     */
    fun composePacket(
        lookbackEvents: List<PerceptEvent>,
        newEvents: List<PerceptEvent>,
        reason: WakeReason,
        lookbackFromSeq: Long,
        butlerFromSeq: Long,
        toSeq: Long,
        activeCooldowns: List<CooldownSummary>,
        nowMs: Long,
    ): FusedContextPacket {
        val prevWatermark = lastWakeMaxEventTimeMs

        data class TaggedEvent(val ev: PerceptEvent, val isLookback: Boolean)
        val combined = buildList {
            for (e in lookbackEvents) add(TaggedEvent(e, isLookback = true))
            for (e in newEvents) add(TaggedEvent(e, isLookback = false))
        }.sortedWith(compareBy<TaggedEvent> { it.ev.eventTimeMs }.thenBy { it.ev.ingestSeq })

        val collapsed = ArrayList<TimelineEntry>(combined.size)
        var lastPassiveKey: Triple<String, String, Boolean>? = null
        val primaryRoomSet = TreeSet<String>()
        var visualChangeSeen = false
        var maxEventTime = prevWatermark

        for ((ev, isLookback) in combined) {
            if (!isLookback) {
                maxEventTime = maxOf(maxEventTime ?: ev.eventTimeMs, ev.eventTimeMs)
                ev.roomId?.let { primaryRoomSet.add(it) }
                if (ev.modality == Modality.VISION) {
                    visualChangeSeen = true
                }
            }

            val lateArrival = !isLookback && prevWatermark != null && ev.eventTimeMs < prevWatermark
            val passiveKey = if (ev.modality == Modality.IOT_TELEMETRY && ev.salience == Salience.PASSIVE) {
                val d = ev.payload["device_id"]?.jsonPrimitive?.contentOrNull
                val p = ev.payload["property"]?.jsonPrimitive?.contentOrNull
                if (d != null && p != null) Triple(d, p, isLookback) else null
            } else {
                null
            }

            if (passiveKey != null && passiveKey == lastPassiveKey && collapsed.isNotEmpty()) {
                val lastIdx = collapsed.lastIndex
                val prevEntry = collapsed[lastIdx]
                collapsed[lastIdx] = prevEntry.copy(
                    ingestSeq = ev.ingestSeq,
                    eventTimeMs = ev.eventTimeMs,
                    text = "${prevEntry.text} → 最新: ${ev.summary}",
                )
                continue
            }
            lastPassiveKey = passiveKey

            val textBuilder = StringBuilder()
            if (isLookback) textBuilder.append("[前序已读铺垫] ")
            textBuilder.append(ev.summary)
            if (lateArrival) textBuilder.append(" [迟到补达]")
            if (ev.modality == Modality.VISION && ev.roomId != null) {
                val members = occupancy[ev.roomId]?.likelyMembers.orEmpty()
                if (members.isNotEmpty()) {
                    textBuilder.append(" (融合先验: ${members.joinToString(", ")})")
                }
            }

            collapsed.add(
                TimelineEntry(
                    ingestSeq = ev.ingestSeq,
                    eventTimeMs = ev.eventTimeMs,
                    isLookbackContext = isLookback,
                    lateArrival = lateArrival,
                    roomId = ev.roomId,
                    modality = ev.modality,
                    salience = ev.salience,
                    text = textBuilder.toString(),
                    mediaRef = ev.mediaRef?.takeIf { it.privacyMasked },
                ),
            )
        }

        if (maxEventTime != null) {
            lastWakeMaxEventTimeMs = maxEventTime
        }

        if (primaryRoomSet.isEmpty()) {
            for (occ in occupancy.values) {
                if (occ.status == OccupancyStatus.OCCUPIED) {
                    primaryRoomSet.add(occ.roomId)
                }
            }
        }

        val primaryRooms = primaryRoomSet.toList()
        val detailedRooms = TreeSet(primaryRoomSet)
        for (r in primaryRooms) {
            detailedRooms.addAll(topology.adjacentRooms(r))
        }

        val primarySnapshots = ArrayList<RoomSnapshot>()
        val otherSummaries = ArrayList<String>()
        for (room in topology.rooms) {
            if (room.id in detailedRooms) {
                primarySnapshots.add(roomSnapshot(room.id))
            } else {
                otherSummaries.add(oneLineRoomSummary(room.id))
            }
        }

        val prolongedStillRoom = occupancy.values.firstOrNull { occ ->
            occ.status == OccupancyStatus.OCCUPIED &&
                (nowMs - occ.lastActivityMs) >= 30 * 60 * 1_000L
        }

        val activeFrameIds = cameraFrames.values.asSequence()
            .flatMap { it.asSequence() }
            .map { "${it.cameraId}::${it.frameId}" }
            .toHashSet()

        val selectedKeyframes = when {
            thermalStage == ThermalStage.CRITICAL -> emptyList()
            visualChangeSeen -> {
                newEvents
                    .mapNotNull { it.mediaRef }
                    .filter { it.privacyMasked && "${it.cameraId}::${it.frameId}" in activeFrameIds }
                    .sortedByDescending { it.salienceScore }
                    .take(4)
                    .sortedBy { it.capturedAtMs }
            }
            prolongedStillRoom != null -> {
                topology.cameras
                    .filter { it.enabled && prolongedStillRoom.roomId in it.visibleRooms }
                    .mapNotNull { cam ->
                        cameraFrames[cam.id]?.reversed()?.firstOrNull { it.privacyMasked }
                    }
                    .take(1)
            }
            else -> emptyList()
        }

        val priors = identityPriors.values.toList()
        val promptPreview = renderPromptPreview(
            reason = reason,
            houseMode = houseMode,
            timeline = collapsed,
            keyframes = selectedKeyframes,
            primaryRooms = primarySnapshots,
            otherRooms = otherSummaries,
            activeCooldowns = activeCooldowns,
        )

        return FusedContextPacket(
            wakeId = UUID.randomUUID().toString(),
            createdAtMs = nowMs,
            reason = reason,
            lookbackFromSeq = lookbackFromSeq,
            butlerFromSeq = butlerFromSeq,
            toSeq = toSeq,
            houseMode = houseMode,
            primaryRooms = primaryRooms,
            timeline = collapsed,
            selectedKeyframes = selectedKeyframes,
            primaryRoomSnapshots = primarySnapshots,
            otherRoomSummaries = otherSummaries,
            identityPriors = priors,
            activeCooldowns = activeCooldowns,
            renderedPromptPreview = promptPreview,
        )
    }

    private fun oneLineRoomSummary(roomId: String): String {
        val name = topology.roomName(roomId)
        val occ = when (occupancy[roomId]?.status) {
            OccupancyStatus.OCCUPIED -> "有人"
            OccupancyStatus.UNCERTAIN -> "待确认"
            OccupancyStatus.EMPTY, null -> "无人"
        }
        val onLights = devices.values.count { d ->
            d.roomId == roomId && (d.properties["on"] as? JsonPrimitive)?.booleanOrNullCompat() == true
        }
        val temp = telemetryLatest.values
            .firstOrNull { it.roomId == roomId && it.property == "temperature" }
            ?.let { "${"%.1f".format(it.value)}°C" } ?: "-"
        return "$name: $occ / 开启设备:$onLights / 温度:$temp"
    }

    private fun renderPromptPreview(
        reason: WakeReason,
        houseMode: HouseMode,
        timeline: List<TimelineEntry>,
        keyframes: List<MediaRef>,
        primaryRooms: List<RoomSnapshot>,
        otherRooms: List<String>,
        activeCooldowns: List<CooldownSummary>,
    ): String = buildString {
        append("=== FusedContextPacket | mode=$houseMode | reason=$reason ===\n")
        if (activeCooldowns.isNotEmpty()) {
            append("[冷却禁碰红牌] ")
            append(activeCooldowns.joinToString("; ") { "${it.deviceId}.${it.property}" })
            append('\n')
        }
        if (timeline.isEmpty()) {
            append("[时间线] 平稳期无新增事件（周期巡检世界状态）\n")
        } else {
            append("[双区间多模态压缩时间线]\n")
            for (entry in timeline) {
                val room = entry.roomId ?: "home"
                val mediaTag = entry.mediaRef?.let { " [frame:${it.frameId}]" } ?: ""
                val timeStr = clockFmt.format(Instant.ofEpochMilli(entry.eventTimeMs))
                append("  [$timeStr | seq=${entry.ingestSeq} | ${entry.modality}($room)] ${entry.text}$mediaTag\n")
            }
        }
        if (keyframes.isNotEmpty()) {
            append("[附带已涂黑显著关键帧] ${keyframes.size} 张: ")
            append(keyframes.joinToString(", ") { "${it.cameraId}:${it.frameId}" })
            append('\n')
        } else {
            append("[附带已涂黑显著关键帧] 0 张（纯文本黑板低功耗巡检）\n")
        }
        append("[重点房间详细状态]\n")
        for (r in primaryRooms) {
            val occ = r.occupancy?.let { "${it.status}(${(it.confidence * 100).roundToInt()}%)" } ?: "UNKNOWN"
            append("  • ${r.roomName} [在场: $occ]\n")
        }
        if (otherRooms.isNotEmpty()) {
            append("[其余房间摘要]\n")
            for (line in otherRooms) {
                append("  • $line\n")
            }
        }
    }
}
