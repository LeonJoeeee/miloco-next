package com.miloco.core.server

import com.miloco.core.domain.AppliancePhase
import com.miloco.core.domain.DeviceInfo
import com.miloco.core.domain.HouseholdProfile
import com.miloco.core.domain.HouseholdWeatherSnapshot
import com.miloco.core.domain.KV_HOUSEHOLD_PROFILE
import com.miloco.core.domain.RoomSnapshot
import com.miloco.core.domain.TelemetryMetric
import com.miloco.core.ear.EarContextNeed
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.harness.WeatherService
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Shared 4-platform ephemeral context provider for `:core-ear` Decisions (`ctx_need`).
 *
 * Supplies on-demand per-turn context (`WEATHER`, full-home `DEVICES` + indoor sensors, `HOME_PROFILE`)
 * that is injected strictly into the current turn's prefill and NEVER persisted into L1/L2/L3 memory.
 */
class EarHomeContextProvider(
    private val engine: MilocoEngine,
    private val weatherService: WeatherService,
    private val zoneProvider: () -> ZoneId = { ZoneId.of("Asia/Shanghai") },
    private val onStaleDevicesHint: (() -> Unit)? = null,
) {
    suspend fun resolve(
        needs: Set<EarContextNeed>,
        roomId: String,
        userText: String = "",
        nowMs: Long = System.currentTimeMillis(),
    ): Map<EarContextNeed, String> {
        if (needs.isEmpty()) return emptyMap()
        val out = LinkedHashMap<EarContextNeed, String>()

        if (EarContextNeed.WEATHER in needs) {
            out[EarContextNeed.WEATHER] = resolveWeather(nowMs)
        }
        if (EarContextNeed.DEVICES in needs) {
            out[EarContextNeed.DEVICES] = resolveDevicesSnapshot(roomId, nowMs)
        }
        if (EarContextNeed.HOME_PROFILE in needs) {
            val profile = runCatching {
                engine.store.getKv<HouseholdProfile>(KV_HOUSEHOLD_PROFILE)
            }.getOrNull()
            if (profile != null && !profile.isEffectivelyEmpty()) {
                out[EarContextNeed.HOME_PROFILE] = profile.renderMarkdownForPrompt().trim().take(1_200)
            }
        }
        return out
    }

    private suspend fun resolveWeather(nowMs: Long): String {
        val store = engine.store
        val cached = runCatching {
            store.getKv<HouseholdWeatherSnapshot>(WeatherService.KV_HOUSEHOLD_WEATHER)
        }.getOrNull()
        val profile = runCatching {
            store.getKv<HouseholdProfile>(KV_HOUSEHOLD_PROFILE)
        }.getOrNull()
        val egress = engine.worldSummary().egressPolicy

        val fresh = withTimeoutOrNull(WEATHER_FETCH_TIMEOUT_MS) {
            runCatching {
                weatherService.getOrRefreshHomeWeather(
                    store = store,
                    profile = profile,
                    egressPolicy = egress,
                    nowMs = nowMs,
                )
            }.getOrNull()
        }
        val snap = fresh ?: cached
            ?: return "当前尚未配置家庭城市或暂未拉取到室外天气数据。"
        return formatWeatherForEar(snap)
    }

    internal fun formatWeatherForEar(snap: HouseholdWeatherSnapshot): String = buildString {
        val updated = DateTimeFormatter.ofPattern("MM-dd HH:mm")
            .withZone(zoneProvider())
            .format(Instant.ofEpochMilli(snap.fetchedAtMs))
        val apparentPart = snap.apparentTempC?.let { "体感 ${"%.1f".format(it)}°C，" } ?: ""
        val humPart = snap.currentHumidityPct?.let { "湿度 $it%，" } ?: ""
        val windPart = snap.currentWindKmh?.let { "风速 ${"%.1f".format(it)}km/h" } ?: ""
        val aqiPart = buildString {
            snap.currentPm25?.let { append("，PM2.5 ${"%.0f".format(it)}") }
            snap.currentUsAqi?.let { append(" / AQI $it（${HouseholdWeatherSnapshot.usAqiTierChinese(it)}）") }
        }
        appendLine("当前（${snap.locationLabel}，更新于 $updated）：${"%.1f".format(snap.currentTempC)}°C，${snap.currentConditionLabel}，$apparentPart$humPart$windPart$aqiPart")
        if (snap.hourlyForecasts.isNotEmpty()) {
            val hourlyStr = snap.hourlyForecasts.take(12).joinToString(" ") { h ->
                val hh = if (h.time.length >= 13) h.time.substring(11, 13) + "时" else h.time
                val rain = h.precipProbPct?.takeIf { it >= 20 }?.let { "(雨$it%)" } ?: ""
                "$hh:${"%.0f".format(h.tempC)}°${h.conditionLabel}$rain"
            }
            appendLine("未来12小时：$hourlyStr")
        }
        if (snap.dailyForecasts.isNotEmpty()) {
            val dayTags = listOf("今天", "明天", "后天")
            val daysStr = snap.dailyForecasts.take(5).mapIndexed { idx, d ->
                val shortDate = if (d.date.length >= 10) d.date.substring(5) else d.date
                val tag = dayTags.getOrNull(idx)?.let { "$it($shortDate)" } ?: shortDate
                val rain = d.precipProbPct?.let { "(降水$it%)" } ?: ""
                "$tag ${d.conditionLabel} ${"%.0f".format(d.tempMinC)}~${"%.0f".format(d.tempMaxC)}°C$rain"
            }.joinToString("；")
            append("未来5天：$daysStr")
        }
    }.trim()

    private suspend fun resolveDevicesSnapshot(currentRoomId: String, nowMs: Long): String {
        val world = engine.worldSummary()
        val lastPoll = engine.lastExternalPollAtMs
        if (lastPoll == null || (nowMs - lastPoll) > STALE_DEVICE_HINT_MS) {
            runCatching { onStaleDevicesHint?.invoke() }
        }
        val nonEmptyRooms = world.rooms.filter { it.devices.isNotEmpty() || it.telemetry.isNotEmpty() }
        if (nonEmptyRooms.isEmpty()) {
            return "当前尚未同步到米家设备或室内温湿度传感器数据。"
        }
        return formatRoomsSnapshot(
            rooms = nonEmptyRooms,
            currentRoomId = currentRoomId,
            activeAppliances = world.appliances.filter { it.phase != AppliancePhase.IDLE },
        )
    }

    internal fun formatRoomsSnapshot(
        rooms: List<RoomSnapshot>,
        currentRoomId: String,
        activeAppliances: List<com.miloco.core.domain.ApplianceState> = emptyList(),
    ): String = buildString {
        // Put the current room first so the 4B model immediately sees the user's room sensors.
        val ordered = rooms.sortedByDescending { it.roomId == currentRoomId }
        for (room in ordered) {
            val currentTag = if (room.roomId == currentRoomId) "（当前房间）" else ""
            append("- ${room.roomName}$currentTag：")
            val parts = ArrayList<String>()

            if (room.telemetry.isNotEmpty()) {
                val sensorStr = room.telemetry.joinToString("、") { formatTelemetry(it) }
                if (sensorStr.isNotBlank()) parts.add("环境[$sensorStr]")
            }

            for (dev in room.devices) {
                val devStr = formatDevice(dev)
                if (devStr.isNotBlank()) parts.add(devStr)
            }
            if (parts.isEmpty()) {
                appendLine("无在线设备")
            } else {
                appendLine(parts.joinToString("；"))
            }
        }
        if (activeAppliances.isNotEmpty()) {
            val appStr = activeAppliances.joinToString("；") { app ->
                val name = app.deviceName.ifBlank { app.deviceId }
                val phase = if (app.phase == AppliancePhase.RUNNING) "运行中" else "刚完成"
                val temp = app.temperatureC?.let { " ${"%.0f".format(it)}°C" } ?: ""
                "$name($phase ${"%.0f".format(app.powerW)}W$temp)"
            }
            append("家电运行：$appStr")
        }
    }.trim()

    private fun formatTelemetry(m: TelemetryMetric): String {
        val label = when (m.property.lowercase()) {
            "temperature", "temp" -> "温度"
            "humidity", "relative_humidity" -> "湿度"
            "pm25", "pm2.5" -> "PM2.5"
            "co2" -> "CO2"
            "illuminance", "lux" -> "光照"
            else -> m.property
        }
        val num = if (m.value % 1.0 == 0.0) m.value.toInt().toString() else "%.1f".format(m.value)
        return "$label$num${m.unit}"
    }

    private fun formatDevice(dev: DeviceInfo): String {
        val cleanName = dev.name.trim().ifEmpty { dev.category.name }
        if (!dev.online) return "$cleanName(离线)"

        val isPowerOff = dev.properties["on"]?.asBoolOrNull() == false
        val props = ArrayList<String>()
        for ((rawKey, elem) in dev.properties) {
            val key = rawKey.lowercase()
            if (key in IGNORED_PROP_KEYS) continue
            // Skip inactive actuator clutter (brightness/color_temp/target_temp/volume/mode) when the device is OFF,
            // while ALWAYS keeping real sensor readings (temperature/humidity/pm25/contact/motion/illuminance).
            if (isPowerOff && key in OFF_SUPPRESSED_KEYS) continue
            val formatted = formatProp(rawKey, elem, dev.propertyLabels[rawKey])
            if (formatted != null) props.add(formatted)
        }
        return if (props.isEmpty()) {
            if (isPowerOff) "$cleanName(关)" else cleanName
        } else {
            "$cleanName(${props.joinToString(",")})"
        }
    }

    private fun formatProp(key: String, elem: JsonElement, customLabel: String?): String? {
        val prim = elem as? JsonPrimitive ?: return null
        val lower = key.lowercase()
        val label = customLabel?.takeIf { it.isNotBlank() } ?: when (lower) {
            "on" -> return if (prim.booleanOrNull == true) "开" else "关"
            "temperature", "indoor_temperature", "temp" -> {
                val v = prim.doubleOrNull ?: return null
                return "温度${"%.1f".format(v)}°C"
            }
            "humidity", "relative_humidity" -> {
                val v = prim.doubleOrNull ?: return null
                return "湿度${"%.0f".format(v)}%"
            }
            "target_temperature", "target_temp" -> {
                val v = prim.doubleOrNull ?: return null
                return "设定${"%.0f".format(v)}°C"
            }
            "brightness" -> {
                val v = prim.intOrNull ?: return null
                return "亮度$v%"
            }
            "pm25", "pm2.5" -> {
                val v = prim.intOrNull ?: return null
                return "PM2.5=$v"
            }
            "co2" -> {
                val v = prim.intOrNull ?: return null
                return "CO2=${v}ppm"
            }
            "illuminance" -> {
                val v = prim.intOrNull ?: return null
                return "光照${v}lux"
            }
            "contact", "door_open" -> {
                val b = prim.booleanOrNull ?: return null
                return if (b) "打开" else "关闭"
            }
            "motion", "occupancy", "presence" -> {
                val b = prim.booleanOrNull ?: return null
                return if (b) "有人" else "无人"
            }
            "battery" -> {
                val v = prim.intOrNull ?: return null
                return if (v <= 20) "低电量$v%" else return null
            }
            "power_w", "power" -> {
                val v = prim.doubleOrNull ?: return null
                return if (v >= 5.0) "${"%.0f".format(v)}W" else return null
            }
            "mode" -> "模式"
            else -> if (lower.startsWith("switch_")) key else return null
        }
        val valStr = when {
            prim.booleanOrNull == true -> "开"
            prim.booleanOrNull == false -> "关"
            else -> prim.content.take(24)
        }
        return "$label=$valStr"
    }

    private fun JsonElement.asBoolOrNull(): Boolean? = (this as? JsonPrimitive)?.booleanOrNull

    companion object {
        private const val WEATHER_FETCH_TIMEOUT_MS = 1_800L
        private const val STALE_DEVICE_HINT_MS = 120_000L

        private val IGNORED_PROP_KEYS = setOf(
            "did", "model", "mac", "ip", "rssi", "firmware", "ssid", "token", "sn",
        )
        private val OFF_SUPPRESSED_KEYS = setOf(
            "brightness", "color_temp", "color_temperature", "rgb", "volume",
            "target_temperature", "target_temp", "fan_level", "mode", "swing",
        )
    }
}
