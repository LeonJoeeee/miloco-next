package com.miloco.core.miot

import com.miloco.core.domain.ActuationRisk
import com.miloco.core.domain.CommandReceipt
import com.miloco.core.domain.DeviceCategory
import com.miloco.core.domain.DeviceCommand
import com.miloco.core.domain.DeviceInfo
import com.miloco.core.domain.DriverAuthHealth
import com.miloco.core.domain.DriverAuthHealthState
import com.miloco.core.domain.HomeDriver
import com.miloco.core.domain.HomeScene
import com.miloco.core.domain.MilocoException
import com.miloco.core.domain.Modality
import com.miloco.core.domain.PerceptEventInput
import com.miloco.core.domain.Salience
import com.miloco.core.domain.booleanOrNullCompat
import com.miloco.core.domain.classifyActuationRisk
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

@Serializable
data class HomeAssistantConfig(
    val baseUrl: String,
    val accessToken: String,
) {
    override fun toString(): String = "HomeAssistantConfig(baseUrl=$baseUrl, accessToken=***)"
}

/**
 * 100% Apache-2.0 clean-room `HomeAssistantDriver` (`HomeDriver`).
 * Connects to any local Home Assistant instance (including users running `XiaoMi/ha_xiaomi_home` inside HA)
 * via standard `/api/states` & `/api/services/<domain>/<service>`.
 */
class HomeAssistantDriver(
    private val config: HomeAssistantConfig,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build(),
    private val onRealtimeEvent: ((PerceptEventInput) -> Unit)? = null,
    private val transportOverride: (suspend (method: String, path: String, body: JsonObject?) -> String)? = null,
) : HomeDriver {
    override val name: String = "home-assistant-driver(${config.baseUrl})"
    private val parser = Json { ignoreUnknownKeys = true }
    private val cached = ConcurrentHashMap<String, DeviceInfo>()
    private val cachedScenes = ConcurrentHashMap<String, HomeScene>()
    private val realtimeBuffer = ConcurrentLinkedQueue<PerceptEventInput>()
    private val closed = AtomicBoolean(false)

    @Volatile
    private var activeWebSocket: WebSocket? = null

    @Volatile
    private var currentAuthHealth: DriverAuthHealth = DriverAuthHealth()

    override fun cachedDevicesSnapshot(): List<DeviceInfo> = cached.values.sortedBy { it.id }

    override fun cachedScenesSnapshot(): List<HomeScene> =
        cachedScenes.values.sortedWith(compareBy({ it.name }, { it.sceneId }))

    override fun authHealth(): DriverAuthHealth = currentAuthHealth

    override suspend fun listScenes(): List<HomeScene> {
        if (cachedScenes.isEmpty()) {
            runCatching { listDevices() }
        }
        return cachedScenesSnapshot()
    }

    override suspend fun triggerScene(sceneId: String, nowMs: Long): Boolean {
        val clean = sceneId.trim()
        val domain = clean.substringBefore('.')
        require(domain == "scene" || domain == "script") {
            "Home Assistant 仅允许触发 scene.* 或 script.* 实体 ($clean)"
        }
        requestHa("POST", "/api/services/$domain/turn_on", buildJsonObject { put("entity_id", clean) })
        return true
    }

    override fun close() {
        closed.set(true)
        runCatching { activeWebSocket?.close(1000, "driver swapped") }
        activeWebSocket = null
    }

    override suspend fun listDevices(): List<DeviceInfo> {
        ensureRealtimeWebSocketConnected()
        val raw = requestHa("GET", "/api/states", null)
        val arr = parser.parseToJsonElement(raw).jsonArray
        val parsed = arr.mapNotNull { parseEntityState(it.jsonObject) }
        val seenIds = parsed.map { it.id }.toSet()
        for (d in parsed) cached[d.id] = d
        cached.keys.retainAll(seenIds)

        val discoveredScenes = arr.mapNotNull { parseSceneOrScriptEntity(it.jsonObject) }
        cachedScenes.clear()
        for (s in discoveredScenes) cachedScenes[s.sceneId] = s
        return parsed.sortedBy { it.id }
    }

    override suspend fun getDevice(deviceId: String): DeviceInfo? {
        // Always fetch live single-entity state (never stale cache) so `confirmPendingApproval` verifies true physical state!
        val singleRaw = runCatching { requestHa("GET", "/api/states/$deviceId", null) }.getOrNull()
        if (singleRaw != null) {
            val singleElem = runCatching { parser.parseToJsonElement(singleRaw) }.getOrNull()
            if (singleElem is JsonObject) {
                val parsed = parseEntityState(singleElem)
                if (parsed != null) {
                    cached[parsed.id] = parsed
                    return parsed
                }
            }
        }
        return listDevices().firstOrNull { it.id == deviceId }
    }

    override fun classifyCommandRisk(device: DeviceInfo, command: DeviceCommand): ActuationRisk =
        classifyActuationRisk(device.category, command.property, command.value)

    override suspend fun executeRaw(command: DeviceCommand, nowMs: Long): CommandReceipt {
        val current = getDevice(command.deviceId) ?: throw MilocoException.DeviceNotFound(command.deviceId)
        val domain = command.deviceId.substringBefore('.')
        val boolVal = (command.value as? JsonPrimitive)?.booleanOrNullCompat()
        val numVal = (command.value as? JsonPrimitive)?.doubleOrNull

        val (servicePath, body) = when (domain) {
            "light" -> when (command.property) {
                "on" -> (if (boolVal == true) "/api/services/light/turn_on" else "/api/services/light/turn_off") to
                    buildJsonObject { put("entity_id", command.deviceId) }
                "brightness" -> "/api/services/light/turn_on" to buildJsonObject {
                    put("entity_id", command.deviceId)
                    put("brightness_pct", (numVal ?: 50.0).toInt().coerceIn(1, 100))
                }
                else -> error("Unsupported HA light property: ${command.property}")
            }
            "climate" -> when (command.property) {
                "on" -> (if (boolVal == true) "/api/services/climate/turn_on" else "/api/services/climate/turn_off") to
                    buildJsonObject { put("entity_id", command.deviceId) }
                "target_temp" -> "/api/services/climate/set_temperature" to buildJsonObject {
                    put("entity_id", command.deviceId)
                    put("temperature", numVal ?: 24.0)
                }
                "mode" -> "/api/services/climate/set_hvac_mode" to buildJsonObject {
                    put("entity_id", command.deviceId)
                    put("hvac_mode", (command.value as? JsonPrimitive)?.contentOrNull ?: "cool")
                }
                else -> error("Unsupported HA climate property: ${command.property}")
            }
            "lock" -> {
                if (command.property != "locked" || boolVal == null) {
                    error("Unsupported HA lock command: ${command.property}=${command.value}")
                }
                val svc = if (boolVal) "lock" else "unlock"
                "/api/services/lock/$svc" to buildJsonObject { put("entity_id", command.deviceId) }
            }
            "media_player" -> when (command.property) {
                "on" -> (if (boolVal == true) "/api/services/media_player/turn_on" else "/api/services/media_player/turn_off") to
                    buildJsonObject { put("entity_id", command.deviceId) }
                "volume" -> "/api/services/media_player/volume_set" to buildJsonObject {
                    put("entity_id", command.deviceId)
                    put("volume_level", ((numVal ?: 40.0) / 100.0).coerceIn(0.0, 1.0))
                }
                else -> error("Unsupported HA media_player property: ${command.property}")
            }
            "switch", "input_boolean", "fan" -> {
                if (command.property != "on" || boolVal == null) {
                    error("Unsupported HA $domain command: ${command.property}=${command.value}")
                }
                val svc = if (boolVal) "turn_on" else "turn_off"
                "/api/services/$domain/$svc" to buildJsonObject { put("entity_id", command.deviceId) }
            }
            else -> error("Unsupported HA entity domain: $domain")
        }

        requestHa("POST", servicePath, body)
        val prev = current.properties[command.property]
        val updated = current.copy(
            properties = LinkedHashMap(current.properties).apply { put(command.property, command.value) },
        )
        cached[current.id] = updated
        return CommandReceipt(
            deviceId = current.id,
            property = command.property,
            previousValue = prev,
            newValue = command.value,
            risk = classifyCommandRisk(current, command),
            executedAtMs = nowMs,
        )
    }

    override suspend fun pollIncrementalEvents(nowMs: Long): List<PerceptEventInput> {
        val events = ArrayList<PerceptEventInput>()
        while (true) {
            val queued = realtimeBuffer.poll() ?: break
            events.add(queued)
        }
        val before = cached.mapValues { it.value.properties }
        val latest = listDevices()
        for (cur in latest) {
            val prevProps = before[cur.id]
            events.addAll(diffDeviceEvents(cur, prevProps, nowMs))
        }
        return events
    }

    private fun diffDeviceEvents(
        cur: DeviceInfo,
        prevProps: Map<String, JsonElement>?,
        nowMs: Long,
    ): List<PerceptEventInput> {
        val out = ArrayList<PerceptEventInput>()
        for ((propName, newVal) in cur.properties) {
            val isSmokeAlarm = cur.category == DeviceCategory.SMOKE_DETECTOR &&
                propName == "alarm" &&
                (newVal as? JsonPrimitive)?.booleanOrNullCompat() == true
            if (prevProps == null) {
                if (!isSmokeAlarm) continue
            } else if (prevProps[propName] == newVal) {
                continue
            }
            val oldVal = prevProps?.get(propName)
            val isTelemetry = propName in setOf("temperature", "appliance_temp", "humidity", "co2", "power_w")
            out.add(
                PerceptEventInput(
                    eventTimeMs = nowMs,
                    roomId = cur.roomId,
                    modality = if (isTelemetry) Modality.IOT_TELEMETRY else Modality.IOT_STATE,
                    salience = if (isSmokeAlarm) Salience.SAFETY_ALERT else if (isTelemetry) Salience.PASSIVE else Salience.URGENT,
                    source = "home_assistant",
                    summary = if (isSmokeAlarm) {
                        "Home Assistant 安防传感器告警！${cur.name}(${cur.id}).$propName = $newVal"
                    } else {
                        "Home Assistant 状态更新 ${cur.name}(${cur.id}).$propName: $oldVal -> $newVal"
                    },
                    payload = buildJsonObject {
                        put("device_id", cur.id)
                        put("property", propName)
                        put("value", newVal)
                    },
                ),
            )
        }
        return out
    }

    /**
     * Sub-second WAN-independent LAN push over Home Assistant's standard `/api/websocket`
     * (`subscribe_events` -> `state_changed`), forwarding 0ms `SAFETY_ALERT` & `IOT_STATE` events!
     */
    private fun ensureRealtimeWebSocketConnected() {
        if (transportOverride != null || closed.get() || activeWebSocket != null) return
        val wsUrl = config.baseUrl.trimEnd('/')
            .replaceFirst("^https://".toRegex(RegexOption.IGNORE_CASE), "wss://")
            .replaceFirst("^http://".toRegex(RegexOption.IGNORE_CASE), "ws://") + "/api/websocket"
        val req = runCatching { Request.Builder().url(wsUrl).build() }.getOrNull() ?: return
        activeWebSocket = httpClient.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (closed.get()) return
                    val msg = runCatching { parser.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
                    when (msg["type"]?.jsonPrimitive?.contentOrNull) {
                        "auth_required" -> {
                            val auth = buildJsonObject {
                                put("type", "auth")
                                put("access_token", config.accessToken)
                            }
                            webSocket.send(auth.toString())
                        }
                        "auth_ok" -> {
                            val sub = buildJsonObject {
                                put("id", 1)
                                put("type", "subscribe_events")
                                put("event_type", "state_changed")
                            }
                            webSocket.send(sub.toString())
                        }
                        "event" -> {
                            val newState = msg["event"]?.jsonObject
                                ?.get("data")?.jsonObject
                                ?.get("new_state")?.jsonObject ?: return
                            val parsed = parseEntityState(newState) ?: return
                            val prevProps = cached.put(parsed.id, parsed)?.properties
                            val deltas = diffDeviceEvents(parsed, prevProps, System.currentTimeMillis())
                            for (ev in deltas) {
                                val cb = onRealtimeEvent
                                if (cb != null) {
                                    cb.invoke(ev)
                                } else {
                                    if (realtimeBuffer.size < 256) realtimeBuffer.offer(ev)
                                }
                            }
                        }
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (activeWebSocket === webSocket) activeWebSocket = null
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (activeWebSocket === webSocket) activeWebSocket = null
                }
            },
        )
    }

    private suspend fun requestHa(method: String, path: String, body: JsonObject?): String {
        transportOverride?.let { return it.invoke(method, path, body) }
        val url = "${config.baseUrl.trimEnd('/')}$path"
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${config.accessToken}")
            .header("Content-Type", "application/json")
        val req = if (method == "POST") {
            reqBuilder.post((body ?: buildJsonObject {}).toString().toRequestBody("application/json".toMediaType())).build()
        } else {
            reqBuilder.get().build()
        }
        val resp = try {
            XiaomiQrAuthClient.executeAsync(httpClient, req)
        } catch (t: Throwable) {
            val prev = currentAuthHealth
            if (prev.state != DriverAuthHealthState.AUTH_EXPIRED) {
                currentAuthHealth = DriverAuthHealth(
                    state = DriverAuthHealthState.TRANSIENT_ERROR,
                    message = "Home Assistant 网络暂不可达 (${t.message ?: t::class.simpleName})",
                    sinceMs = prev.sinceMs ?: System.currentTimeMillis(),
                    lastCheckedAtMs = System.currentTimeMillis(),
                )
            }
            throw t
        }
        val nowMs = System.currentTimeMillis()
        if (!resp.isSuccessful) {
            if (resp.code == 401 || resp.code == 403) {
                val prev = currentAuthHealth
                currentAuthHealth = DriverAuthHealth(
                    state = DriverAuthHealthState.AUTH_EXPIRED,
                    message = "Home Assistant 长期访问令牌失效 (HTTP ${resp.code})，请重新配置令牌",
                    sinceMs = if (prev.state == DriverAuthHealthState.AUTH_EXPIRED) prev.sinceMs ?: nowMs else nowMs,
                    lastCheckedAtMs = nowMs,
                )
            } else {
                val prev = currentAuthHealth
                if (prev.state != DriverAuthHealthState.AUTH_EXPIRED) {
                    currentAuthHealth = DriverAuthHealth(
                        state = DriverAuthHealthState.TRANSIENT_ERROR,
                        message = "Home Assistant 暂时异常 (HTTP ${resp.code})",
                        sinceMs = prev.sinceMs ?: nowMs,
                        lastCheckedAtMs = nowMs,
                    )
                }
            }
            error("Home Assistant 接口请求失败 ($method $path -> HTTP ${resp.code})")
        }
        currentAuthHealth = DriverAuthHealth(
            state = DriverAuthHealthState.OK,
            lastCheckedAtMs = nowMs,
        )
        return resp.body
    }

    private fun parseEntityState(obj: JsonObject): DeviceInfo? {
        val entityId = obj["entity_id"]?.jsonPrimitive?.contentOrNull ?: return null
        val state = obj["state"]?.jsonPrimitive?.contentOrNull ?: return null
        val attrs = obj["attributes"]?.jsonObject ?: buildJsonObject {}
        val friendlyName = attrs["friendly_name"]?.jsonPrimitive?.contentOrNull ?: entityId
        val devClass = attrs["device_class"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val domain = entityId.substringBefore('.')
        val online = state != "unavailable" && state != "unknown"
        val roomId = MiotHomeDriver.inferRoomFromName("$friendlyName $entityId")

        val props = LinkedHashMap<String, JsonElement>()
        val category = when (domain) {
            "light" -> {
                props["on"] = JsonPrimitive(state == "on")
                attrs["brightness"]?.jsonPrimitive?.intOrNull?.let { raw255 ->
                    props["brightness"] = JsonPrimitive(((raw255 * 100.0) / 255.0).roundToInt().coerceIn(0, 100))
                }
                DeviceCategory.LIGHT
            }
            "climate" -> {
                props["on"] = JsonPrimitive(state != "off")
                props["mode"] = JsonPrimitive(state)
                attrs["temperature"]?.jsonPrimitive?.doubleOrNull?.let { props["target_temp"] = JsonPrimitive(it) }
                DeviceCategory.AIR_CONDITIONER
            }
            "lock" -> {
                props["locked"] = JsonPrimitive(state == "locked")
                DeviceCategory.LOCK
            }
            "media_player" -> {
                props["on"] = JsonPrimitive(state != "off" && state != "standby")
                attrs["volume_level"]?.jsonPrimitive?.doubleOrNull?.let {
                    props["volume"] = JsonPrimitive((it * 100.0).roundToInt().coerceIn(0, 100))
                }
                if ("speaker" in entityId || "音箱" in friendlyName || "小爱" in friendlyName) {
                    DeviceCategory.SPEAKER
                } else {
                    DeviceCategory.TELEVISION
                }
            }
            "switch" -> {
                props["on"] = JsonPrimitive(state == "on")
                DeviceCategory.POWER_PLUG
            }
            "binary_sensor" -> when (devClass) {
                "smoke", "gas", "moisture" -> {
                    props["alarm"] = JsonPrimitive(state == "on")
                    DeviceCategory.SMOKE_DETECTOR
                }
                "door", "window", "opening" -> {
                    props["open"] = JsonPrimitive(state == "on")
                    DeviceCategory.CONTACT_SENSOR
                }
                "occupancy", "motion", "presence" -> {
                    props["presence"] = JsonPrimitive(state == "on")
                    DeviceCategory.PRESENCE_RADAR
                }
                else -> return null
            }
            "sensor" -> {
                val num = state.toDoubleOrNull() ?: return null
                when (devClass) {
                    "temperature" -> {
                        val unitRaw = attrs["unit_of_measurement"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                        val tempC = if (unitRaw.equals("°F", ignoreCase = true) || unitRaw.equals("F", ignoreCase = true)) {
                            ((num - 32.0) * 5.0 / 9.0)
                        } else {
                            num
                        }
                        val roundedTempC = (tempC * 10.0).roundToInt() / 10.0
                        val lowerMeta = "$entityId $friendlyName".lowercase()
                        val isKitchenOrHeatingAppliance = listOf(
                            "oven", "kettle", "stove", "cooker", "water_heater", "boiler",
                            "air_fryer", "steamer", "microwave", "rice_cooker",
                            "烤箱", "微蒸烤", "烧水壶", "热水器", "电饭煲", "蒸箱", "空气炸锅", "燃气灶",
                        ).any { it in lowerMeta }
                        if (isKitchenOrHeatingAppliance) {
                            props["appliance_temp"] = JsonPrimitive(roundedTempC)
                            DeviceCategory.KITCHEN_APPLIANCE
                        } else {
                            props["temperature"] = JsonPrimitive(roundedTempC)
                            DeviceCategory.CLIMATE_SENSOR
                        }
                    }
                    "humidity" -> {
                        props["humidity"] = JsonPrimitive(num)
                        DeviceCategory.CLIMATE_SENSOR
                    }
                    "carbon_dioxide" -> {
                        props["co2"] = JsonPrimitive(num)
                        DeviceCategory.CLIMATE_SENSOR
                    }
                    "power" -> {
                        props["power_w"] = JsonPrimitive(num)
                        DeviceCategory.POWER_PLUG
                    }
                    else -> return null
                }
            }
            else -> return null
        }

        return DeviceInfo(
            id = entityId,
            name = friendlyName,
            roomId = roomId,
            category = category,
            online = online,
            properties = props,
        )
    }

    private fun parseSceneOrScriptEntity(obj: JsonObject): HomeScene? {
        val entityId = obj["entity_id"]?.jsonPrimitive?.contentOrNull?.trim() ?: return null
        val domain = entityId.substringBefore('.')
        if (domain != "scene" && domain != "script") return null
        val state = obj["state"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
        if (state == "unavailable") return null
        val attrs = obj["attributes"]?.jsonObject ?: buildJsonObject {}
        val friendlyName = attrs["friendly_name"]?.jsonPrimitive?.contentOrNull?.trim()?.ifEmpty { null }
            ?: entityId.substringAfter('.')
        return HomeScene(
            sceneId = entityId,
            name = friendlyName,
            enabled = true,
            source = "home_assistant",
        )
    }
}
