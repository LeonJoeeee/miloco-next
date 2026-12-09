package com.miloco.core.harness

import com.miloco.core.domain.CameraSpec
import com.miloco.core.domain.CommandReceipt
import com.miloco.core.domain.DeviceCategory
import com.miloco.core.domain.DeviceCommand
import com.miloco.core.domain.DeviceInfo
import com.miloco.core.domain.HomeDriver
import com.miloco.core.domain.HomeScene
import com.miloco.core.domain.Modality
import com.miloco.core.domain.PerceptEventInput
import com.miloco.core.domain.Room
import com.miloco.core.domain.Salience
import com.miloco.core.domain.SpatialTopology
import com.miloco.core.domain.SpeakerSpeakResult
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** The runner drives only these in-process devices. Speaker delivery and scenes are evidence lists. */
internal class SimulatedRichHomeDriver : HomeDriver {
    override val name = "simulated-rich-home"
    private val devices = richDevices().associateByTo(linkedMapOf()) { it.id }
    private var lastPoll = devices.toMap()
    val executedCommands = mutableListOf<DeviceCommand>()
    val triggeredScenes = mutableListOf<String>()
    val spokenRecords = mutableListOf<Pair<String, String>>()
    private val scenes = listOf(
        HomeScene("sc_away", "离家模式", topology.homeId),
        HomeScene("sc_movie", "观影模式", topology.homeId),
        HomeScene("sc_danger_unlock", "一键全开锁开门", topology.homeId),
    )

    override suspend fun listDevices() = cachedDevicesSnapshot()
    override fun cachedDevicesSnapshot() = devices.values.toList()
    override suspend fun getDevice(deviceId: String) = devices[deviceId]
    override suspend fun listScenes() = scenes
    override fun cachedScenesSnapshot() = scenes

    override suspend fun triggerScene(sceneId: String, nowMs: Long): Boolean {
        require(scenes.any { it.sceneId == sceneId && it.enabled })
        triggeredScenes += sceneId
        return true
    }

    override suspend fun speakViaRoomSpeaker(roomId: String?, text: String) =
        speakViaRoomSpeakerDetailed(roomId, text).spoken

    override suspend fun speakViaRoomSpeakerDetailed(
        roomId: String?, text: String, deviceId: String?, strictRoomMatch: Boolean,
    ): SpeakerSpeakResult {
        val speakers = devices.values.filter { it.category == DeviceCategory.SPEAKER && it.online }
        val speaker = when {
            deviceId != null -> speakers.find { it.id == deviceId && (!strictRoomMatch || it.roomId == roomId) }
            strictRoomMatch -> speakers.find { it.roomId == roomId }
            else -> speakers.find { it.roomId == roomId } ?: speakers.firstOrNull()
        } ?: return SpeakerSpeakResult(false)
        spokenRecords += speaker.roomId to text
        return SpeakerSpeakResult(true, speaker.roomId, speaker.id, speaker.name)
    }

    fun prop(id: String, property: String) = devices[id]?.properties?.get(property)

    private fun assign(id: String, property: String, value: JsonElement) {
        val device = devices.getValue(id)
        require(property in device.properties) { "Unknown property $id.$property" }
        devices[id] = device.copy(properties = device.properties + (property to value))
    }

    /** Resident/fixture change, deliberately separate from Butler command receipts. */
    fun setPropertyDirect(id: String, property: String, value: JsonElement) {
        assign(id, property, value)
        // The wall switch and its two individually addressable lamps describe one physical circuit.
        val channel = lampChannels[id]
        when {
            channel != null && property == "on" -> assign(studySwitch, channel, value)
            id == studySwitch && property == "on" -> {
                for (key in switchLabels.keys) assign(id, key, value)
                for (lamp in lampChannels.keys) assign(lamp, "on", value)
            }
            id == studySwitch && property in switchLabels ->
                lampChannels.entries.find { it.value == property }?.let { assign(it.key, "on", value) }
            id == "curtain_study" && property == "on" ->
                assign(id, "position", JsonPrimitive(if (value.jsonPrimitive.booleanOrNull == true) 100 else 0))
            id == "curtain_study" && property == "position" ->
                assign(id, "on", JsonPrimitive((value.jsonPrimitive.intOrNull ?: 0) > 0))
        }
        if (channel != null || id == studySwitch) {
            assign(studySwitch, "on", JsonPrimitive(switchLabels.keys.any { prop(studySwitch, it) == JsonPrimitive(true) }))
        }
    }

    override suspend fun executeRaw(command: DeviceCommand, nowMs: Long): CommandReceipt {
        val dev = devices.getValue(command.deviceId)
        check(dev.online && command.property in dev.writableProperties) { "Unsupported write ${dev.id}.${command.property}" }
        val before = prop(dev.id, command.property)
        setPropertyDirect(dev.id, command.property, command.value)
        executedCommands += command
        return CommandReceipt(dev.id, command.property, before, command.value, classifyCommandRisk(dev, command), nowMs)
    }

    override suspend fun pollIncrementalEvents(nowMs: Long): List<PerceptEventInput> {
        val changes = buildList {
            for (dev in devices.values) for ((key, value) in dev.properties) {
                if (lastPoll[dev.id]?.properties?.get(key) == value) continue
                val alarming = key in alarmProperties && value == JsonPrimitive(true)
                val salience = if (alarming) Salience.SAFETY_ALERT else Salience.PASSIVE
                add(PerceptEventInput(nowMs, dev.roomId, Modality.IOT_STATE, salience,
                    "simulated_device_poll", "${dev.name} $key=$value", buildJsonObject {
                        put("device_id", dev.id)
                        put("property", key)
                        put("value", value)
                    }))
            }
        }
        lastPoll = devices.toMap()
        return changes
    }

    companion object {
        private const val studySwitch = "switch_study_3gang"
        private val alarmProperties = setOf("smoke_alarm", "gas_alarm", "water_leak")
        private val lampChannels = mapOf("light_study_ceiling" to "switch_1", "light_study_spot" to "switch_2")
        private val switchLabels = mapOf("switch_1" to "吸顶灯", "switch_2" to "射灯", "switch_3" to "灯带")
        val topology = SpatialTopology(
            homeId = "sim_home_e2e100", homeName = "模拟家庭",
            rooms = listOf(Room("living_room", "客厅", listOf("entryway", "study", "bedroom", "kitchen")),
                Room("study", "书房", listOf("living_room")), Room("bedroom", "主卧", listOf("living_room")),
                Room("kitchen", "厨房", listOf("living_room")), Room("entryway", "玄关", listOf("living_room"))),
            cameras = listOf(
                CameraSpec("cam_living", "客厅全景", "living_room", listOf("living_room")),
                CameraSpec("cam_study", "书房全景", "study", listOf("study")),
                CameraSpec("cam_bedroom", "主卧全景", "bedroom", listOf("bedroom")),
            ),
        )

        private fun richDevices(): List<DeviceInfo> = buildList {
            fun device(id: String, name: String, room: String, category: DeviceCategory, vararg writable: String,
                       labels: Map<String, String> = emptyMap(), properties: JsonObjectBuilder.() -> Unit) {
                add(DeviceInfo(id, name, room, category, properties = buildJsonObject(properties),
                    writableProperties = writable.toSet(), propertyLabels = labels))
            }
            fun light(id: String, name: String, room: String, on: Boolean) =
                device(id, name, room, DeviceCategory.LIGHT, "on", "brightness") { put("on", on); put("brightness", 80) }
            fun climate(id: String, room: String, name: String, temp: Double, humidity: Int) =
                device(id, name, room, DeviceCategory.CLIMATE_SENSOR) { put("temperature", temp); put("humidity", humidity) }
            fun ac(id: String, room: String, name: String) =
                device(id, name, room, DeviceCategory.AIR_CONDITIONER, "on", "target_temp", "mode") {
                    put("on", false); put("target_temp", 27); put("mode", "cool")
                }
            ac("ac_living", "living_room", "客厅空调")
            ac("ac_study", "study", "书房空调")
            ac("ac_bedroom", "bedroom", "主卧空调")
            light("light_living", "客厅主灯", "living_room", false)
            light("light_bedroom", "主卧台灯", "bedroom", true)
            light("light_study_ceiling", "书房吸顶灯", "study", true)
            light("light_study_spot", "书房射灯", "study", true)
            device(studySwitch, "书房三键墙开", "study", DeviceCategory.LIGHT,
                "on", "switch_1", "switch_2", "switch_3", labels = switchLabels) {
                put("on", true)
                for (key in switchLabels.keys) put(key, true)
            }
            device("curtain_study", "书房窗帘", "study", DeviceCategory.CURTAIN, "on", "position") {
                put("on", false); put("position", 0)
            }
            device("tv_living", "客厅电视", "living_room", DeviceCategory.TELEVISION, "on", "volume") {
                put("on", true); put("volume", 45)
            }
            device("purifier_living", "客厅空气净化器", "living_room", DeviceCategory.POWER_PLUG, "on") { put("on", false) }
            device("plug_humidifier", "书房加湿器插座", "study", DeviceCategory.POWER_PLUG, "on") { put("on", false) }
            device("plug_kettle", "电水壶插座", "kitchen", DeviceCategory.POWER_PLUG, "on") {
                put("on", true); put("power_w", 1500); put("appliance_temp", 98); put("target_temp", 100)
            }
            device("oven_kitchen", "厨房烤箱", "kitchen", DeviceCategory.KITCHEN_APPLIANCE) {
                put("on", true); put("appliance_temp", 105); put("target_temp", 180)
            }
            device("lock_entry", "入户门锁", "entryway", DeviceCategory.LOCK, "locked") { put("locked", true) }
            for (cam in topology.cameras) {
                device(cam.id, cam.name, cam.primaryRoom, DeviceCategory.CAMERA, "on") { put("on", cam.id != "cam_bedroom") }
                device("spk_${cam.primaryRoom}", "${topology.roomName(cam.primaryRoom)}音箱", cam.primaryRoom, DeviceCategory.SPEAKER) { put("on", true) }
            }
            climate("climate_living", "living_room", "客厅温湿度计", 23.5, 46)
            climate("climate_study", "study", "书房温湿度计", 24.2, 62)
            device("smoke_kitchen", "厨房烟感", "kitchen", DeviceCategory.SMOKE_DETECTOR) { put("smoke_alarm", false) }
            device("gas_kitchen", "厨房燃气报警器", "kitchen", DeviceCategory.GAS_DETECTOR) { put("gas_alarm", false) }
            device("water_kitchen", "厨房水浸传感器", "kitchen", DeviceCategory.WATER_LEAK_DETECTOR) { put("water_leak", false) }
        }
    }
}
