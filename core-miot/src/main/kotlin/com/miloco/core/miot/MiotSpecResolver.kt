package com.miloco.core.miot

import com.miloco.core.domain.DeviceCategory
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

@Serializable
data class MiotPropertyBinding(
    val canonicalName: String,
    val siid: Int,
    val piid: Int,
    val format: String,
    val readable: Boolean,
    val writable: Boolean,
    val propSlug: String = "",
    val label: String = "",
    val valueMin: Double? = null,
    val valueMax: Double? = null,
)

@Serializable
data class MiotActionBinding(
    val canonicalName: String,
    val siid: Int,
    val aiid: Int,
    val inPiids: List<Int> = emptyList(),
)

@Serializable
data class ResolvedMiotDeviceSpec(
    val urn: String,
    val category: DeviceCategory,
    val properties: Map<String, MiotPropertyBinding>,
    val actions: Map<String, MiotActionBinding> = emptyMap(),
)

/**
 * Clean-room MIoT-Spec-v2 semantic resolver (`https://miot-spec.org/miot-spec-v2/instance?type=<urn>`).
 * Dynamically maps vendor `(siid, piid)` numeric property coordinates to Miloco's canonical semantic
 * property keys (`on`, `switch_1..4`, `brightness`, `color_temp`, `target_temp`, `mode`, `fan_level`,
 * `position`, `volume`, `locked`, `open`, `presence`, `temperature`, `humidity`, `co2`, `pm25`,
 * `power_w`, `alarm`) without hardcoding per-SKU profiles.
 *
 * When `/home/device_list` omits `spec_type`, resolves `model -> URN` via the public MIoT-Spec
 * instances directory (`status=released` -> `status=all`) and persists matched mappings.
 */
class MiotSpecResolver(
    initialCache: Map<String, ResolvedMiotDeviceSpec> = emptyMap(),
    private val onCacheUpdated: ((Map<String, ResolvedMiotDeviceSpec>) -> Unit)? = null,
    initialModelUrnCache: Map<String, String> = emptyMap(),
    private val onModelUrnCacheUpdated: ((Map<String, String>) -> Unit)? = null,
    private val allowRemoteModelIndexLookup: Boolean = true,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build(),
) {
    private val cache = ConcurrentHashMap<String, ResolvedMiotDeviceSpec>().apply {
        for ((k, v) in initialCache) {
            if ((v.properties.isNotEmpty() || v.actions.isNotEmpty()) && ":fallback:" !in v.urn) {
                put(k, v)
            }
        }
    }
    private val modelUrnCache = ConcurrentHashMap<String, String>(initialModelUrnCache)
    private val indexMutex = Mutex()

    @Volatile
    private var releasedModelIndex: Map<String, String>? = null

    @Volatile
    private var allModelIndex: Map<String, String>? = null

    private val parser = Json { ignoreUnknownKeys = true }

    fun putCached(spec: ResolvedMiotDeviceSpec) {
        if ((spec.properties.isEmpty() && spec.actions.isEmpty()) || ":fallback:" in spec.urn) return
        cache[spec.urn] = spec
        onCacheUpdated?.invoke(HashMap(cache))
    }

    fun putModelUrnMapping(model: String, urn: String) {
        val cleanModel = model.trim()
        val cleanUrn = urn.trim()
        if (cleanModel.isEmpty() || cleanUrn.isEmpty() || ":fallback:" in cleanUrn) return
        val prev = modelUrnCache.put(cleanModel, cleanUrn)
        if (prev != cleanUrn) {
            onModelUrnCacheUpdated?.invoke(HashMap(modelUrnCache))
        }
    }

    fun exportCache(): Map<String, ResolvedMiotDeviceSpec> = HashMap(cache)

    fun exportModelUrnCache(): Map<String, String> = HashMap(modelUrnCache)

    /**
     * Zero-network local cache lookup for instant cold-boot driver hydration.
     */
    fun resolveCachedByModel(model: String): ResolvedMiotDeviceSpec? {
        val cleanModel = model.trim()
        if (cleanModel.isEmpty() || cleanModel == "unknown") return null
        val urn = modelUrnCache[cleanModel] ?: return null
        return cache[urn]
    }

    suspend fun resolveByUrn(urn: String): ResolvedMiotDeviceSpec {
        cache[urn]?.let { return it }
        val encoded = URLEncoder.encode(urn, StandardCharsets.UTF_8.name())
        val rawJson = fetchTextWithRetry("https://miot-spec.org/miot-spec-v2/instance?type=$encoded")
        return parseSpecJson(urn, rawJson).also {
            if (it.properties.isNotEmpty() || it.actions.isNotEmpty()) {
                cache[urn] = it
                onCacheUpdated?.invoke(HashMap(cache))
            }
        }
    }

    suspend fun resolveByModel(model: String): ResolvedMiotDeviceSpec? {
        val cleanModel = model.trim()
        if (cleanModel.isEmpty() || cleanModel == "unknown") return null

        modelUrnCache[cleanModel]?.let { cachedUrn ->
            return runCatching { resolveByUrn(cachedUrn) }.getOrNull()
        }
        if (!allowRemoteModelIndexLookup) return null

        val urn = lookupUrnInRemoteIndex(cleanModel) ?: return null
        putModelUrnMapping(cleanModel, urn)
        return runCatching { resolveByUrn(urn) }.getOrNull()
    }

    private suspend fun lookupUrnInRemoteIndex(model: String): String? {
        releasedModelIndex?.get(model)?.let { return it }
        allModelIndex?.get(model)?.let { return it }

        return indexMutex.withLock {
            releasedModelIndex?.get(model)?.let { return@withLock it }
            allModelIndex?.get(model)?.let { return@withLock it }

            if (releasedModelIndex == null) {
                val parsed = runCatching {
                    parseModelIndexJson(fetchTextWithRetry("https://miot-spec.org/miot-spec-v2/instances?status=released"))
                }.getOrNull()
                if (parsed != null && parsed.isNotEmpty()) {
                    releasedModelIndex = parsed
                }
            }
            releasedModelIndex?.get(model)?.let { return@withLock it }

            if (allModelIndex == null) {
                val parsedAll = runCatching {
                    parseModelIndexJson(fetchTextWithRetry("https://miot-spec.org/miot-spec-v2/instances?status=all"))
                }.getOrNull()
                if (parsedAll != null && parsedAll.isNotEmpty()) {
                    allModelIndex = parsedAll
                }
            }
            allModelIndex?.get(model)
        }
    }

    internal fun parseModelIndexJson(rawJson: String): Map<String, String> {
        val root = parser.parseToJsonElement(rawJson).jsonObject
        val arr = root["instances"]?.jsonArray.orEmpty()
        val bestVersionByModel = HashMap<String, Int>(arr.size)
        val urnByModel = HashMap<String, String>(arr.size)
        for (el in arr) {
            val obj = el.jsonObject
            val m = obj["model"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val t = obj["type"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (m.isEmpty() || t.isEmpty()) continue
            val ver = obj["version"]?.jsonPrimitive?.intOrNull ?: 1
            val prevVer = bestVersionByModel[m] ?: -1
            if (ver >= prevVer) {
                bestVersionByModel[m] = ver
                urnByModel[m] = t
            }
        }
        return urnByModel
    }

    private suspend fun fetchTextWithRetry(url: String): String = withContext(Dispatchers.IO) {
        var lastErr: Throwable? = null
        repeat(2) {
            try {
                val req = Request.Builder().url(url).get().build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("miot-spec.org HTTP ${resp.code} for $url")
                    val body = resp.body?.string().orEmpty()
                    if (body.isBlank() || body.trim() == "data not found") {
                        error("miot-spec.org empty payload for $url")
                    }
                    return@withContext body
                }
            } catch (t: Throwable) {
                lastErr = t
            }
        }
        throw lastErr ?: IllegalStateException("miot-spec.org request failed for $url")
    }

    fun parseSpecJson(fallbackUrn: String, rawJson: String): ResolvedMiotDeviceSpec {
        val root = parser.parseToJsonElement(rawJson).jsonObject
        val urn = root["type"]?.jsonPrimitive?.contentOrNull ?: fallbackUrn
        val category = inferCategoryFromUrn(urn)
        val bindings = LinkedHashMap<String, MiotPropertyBinding>()
        val actions = LinkedHashMap<String, MiotActionBinding>()

        // Track multi-gang switches (e.g., Xiaomi 2-gang / 3-gang / 4-gang wall switches with siid=2,3,4 switch services)
        data class SwitchGangCandidate(
            val siid: Int,
            val piid: Int,
            val format: String,
            val readable: Boolean,
            val writable: Boolean,
            val rawDesc: String,
        )
        val switchGangs = ArrayList<SwitchGangCandidate>()

        val services = root["services"]?.jsonArray.orEmpty()
        for (svcEl in services) {
            val svc = svcEl.jsonObject
            val siid = svc["iid"]?.jsonPrimitive?.intOrNull ?: continue
            val svcType = svc["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val svcSlug = extractUrnSlug(svcType, "service")
            val svcDesc = svc["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (svcSlug == "device-information") continue

            val props = svc["properties"]?.jsonArray.orEmpty()
            for (propEl in props) {
                val prop = propEl.jsonObject
                val piid = prop["iid"]?.jsonPrimitive?.intOrNull ?: continue
                val propType = prop["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val propSlug = extractUrnSlug(propType, "property")
                val format = prop["format"]?.jsonPrimitive?.contentOrNull ?: "string"
                val access = prop["access"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
                val readable = "read" in access || "notify" in access
                val writable = "write" in access
                val rangeArr = prop["value-range"]?.jsonArray
                val valueMin = rangeArr?.getOrNull(0)?.jsonPrimitive?.doubleOrNull
                val valueMax = rangeArr?.getOrNull(1)?.jsonPrimitive?.doubleOrNull

                if (svcSlug == "switch" && propSlug == "on") {
                    switchGangs.add(
                        SwitchGangCandidate(
                            siid = siid,
                            piid = piid,
                            format = format,
                            readable = readable,
                            writable = writable,
                            rawDesc = svcDesc,
                        ),
                    )
                }

                val canonical = mapCanonicalPropertyName(category, svcSlug, propSlug) ?: continue
                val existing = bindings[canonical]
                // Prefer writable binding over read-only binding (e.g., curtain `target-position` over `current-position`)
                val shouldReplace = existing == null || (!existing.writable && writable)
                if (shouldReplace) {
                    bindings[canonical] = MiotPropertyBinding(
                        canonicalName = canonical,
                        siid = siid,
                        piid = piid,
                        format = format,
                        readable = readable,
                        writable = writable,
                        propSlug = propSlug,
                        valueMin = valueMin,
                        valueMax = valueMax,
                    )
                }
            }

            if (svcSlug !in IGNORED_SERVICES) {
                val actArr = svc["actions"]?.jsonArray.orEmpty()
                for (actEl in actArr) {
                    val act = actEl.jsonObject
                    val aiid = act["iid"]?.jsonPrimitive?.intOrNull ?: continue
                    val actType = act["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val actSlug = extractUrnSlug(actType, "action")
                    val inPiids = act["in"]?.jsonArray?.mapNotNull { it.jsonPrimitive.intOrNull }.orEmpty()
                    val canonicalAct = mapCanonicalActionName(svcSlug, actSlug) ?: continue
                    if (!actions.containsKey(canonicalAct)) {
                        actions[canonicalAct] = MiotActionBinding(
                            canonicalName = canonicalAct,
                            siid = siid,
                            aiid = aiid,
                            inPiids = inPiids,
                        )
                    }
                }
            }
        }

        if (switchGangs.size >= 2) {
            switchGangs.forEachIndexed { idx, gang ->
                val gangKey = "switch_${idx + 1}"
                bindings[gangKey] = MiotPropertyBinding(
                    canonicalName = gangKey,
                    siid = gang.siid,
                    piid = gang.piid,
                    format = gang.format,
                    readable = gang.readable,
                    writable = gang.writable,
                    propSlug = "on",
                    label = localizeSwitchGangLabel(gang.rawDesc, idx, switchGangs.size),
                )
            }
            if (!bindings.containsKey("on")) {
                val first = switchGangs.first()
                bindings["on"] = MiotPropertyBinding(
                    canonicalName = "on",
                    siid = first.siid,
                    piid = first.piid,
                    format = first.format,
                    readable = first.readable,
                    writable = first.writable,
                    propSlug = "on",
                )
            }
        }

        return ResolvedMiotDeviceSpec(
            urn = urn,
            category = category,
            properties = bindings,
            actions = actions,
        )
    }

    companion object {
        private val IGNORED_SERVICES = setOf(
            "indicator-light",
            "physical-controls-locked",
            "power-manage",
            "screen",
            "custom-service",
            "curtain-cfg",
            "remote-cfg",
            "alarm",
            "yeelight-scene",
            "self-check",
            "filter-tag",
            "rvi",
            "air-purifier-favorite",
            "speaker-mode",
        )

        fun mapCanonicalActionName(serviceSlug: String, actionSlug: String): String? = when (actionSlug) {
            "turn-on" -> "turn_on"
            "turn-off" -> "turn_off"
            "play-text" -> if (serviceSlug == "intelligent-speaker") "play_text" else null
            "play" -> if (serviceSlug == "play-control") "play" else null
            "pause" -> if (serviceSlug == "play-control") "pause" else null
            else -> null
        }

        fun extractUrnSlug(urn: String, kind: String): String {
            // Format: urn:miot-spec-v2:<kind>:<slug>:<hex>:<vendor>:...
            val parts = urn.split(':')
            return if (parts.size >= 4 && parts[2] == kind) parts[3].lowercase() else ""
        }

        private fun localizeSwitchGangLabel(rawDesc: String, index: Int, total: Int): String {
            val lower = rawDesc.lowercase()
            return when {
                "left" in lower || "左" in rawDesc -> "左键"
                "middle" in lower || "center" in lower || "中" in rawDesc -> "中键"
                "right" in lower || "右" in rawDesc -> "右键"
                total == 2 -> if (index == 0) "左键" else "右键"
                total == 3 -> when (index) {
                    0 -> "左键"
                    1 -> "中键"
                    else -> "右键"
                }
                else -> "开关 ${index + 1}"
            }
        }

        fun inferCategoryFromUrn(urn: String): DeviceCategory {
            val slug = extractUrnSlug(urn, "device")
            return when {
                slug in setOf("light", "lamp", "night-light", "ceiling-fan-light") -> DeviceCategory.LIGHT
                slug in setOf("curtain", "curtain-motor", "window-opener") -> DeviceCategory.CURTAIN
                slug in setOf("camera", "video-doorbell", "cat-eye") -> DeviceCategory.CAMERA
                slug in setOf("air-conditioner", "thermostat", "heater", "air-condition-outlet") -> DeviceCategory.AIR_CONDITIONER
                slug in setOf("lock", "door-lock") -> DeviceCategory.LOCK
                slug in setOf("television", "tv", "projector", "tv-box") -> DeviceCategory.TELEVISION
                slug in setOf("smoke-sensor") -> DeviceCategory.SMOKE_DETECTOR
                slug in setOf("gas-sensor") -> DeviceCategory.GAS_DETECTOR
                slug in setOf("submersion-sensor", "water-leak-sensor") -> DeviceCategory.WATER_LEAK_DETECTOR
                slug in setOf("temperature-humidity-sensor", "air-monitor", "weather-sensor") -> DeviceCategory.CLIMATE_SENSOR
                slug in setOf("motion-sensor", "occupancy-sensor", "human-presence-sensor") -> DeviceCategory.PRESENCE_RADAR
                slug in setOf("magnet-sensor", "door-window-sensor") -> DeviceCategory.CONTACT_SENSOR
                slug in setOf("speaker", "soundbox") -> DeviceCategory.SPEAKER
                slug in setOf(
                    "oven",
                    "microwave-oven",
                    "steam-oven",
                    "steamer",
                    "cooker",
                    "rice-cooker",
                    "induction-cooker",
                    "pressure-cooker",
                    "kettle",
                    "water-dispenser",
                    "water-heater",
                    "water-purifier",
                    "air-fryer",
                    "coffee-machine",
                    "dishwasher",
                    "toaster",
                    "bread-maker",
                    "blender",
                ) -> DeviceCategory.KITCHEN_APPLIANCE
                else -> DeviceCategory.POWER_PLUG
            }
        }

        fun mapCanonicalPropertyName(
            category: DeviceCategory,
            serviceSlug: String,
            propSlug: String,
        ): String? {
            if (serviceSlug in IGNORED_SERVICES) return null
            if (serviceSlug == "night-light" && category != DeviceCategory.LIGHT) return null
            val isSafetyDevice = category in setOf(
                DeviceCategory.SMOKE_DETECTOR,
                DeviceCategory.GAS_DETECTOR,
                DeviceCategory.WATER_LEAK_DETECTOR,
                DeviceCategory.ALARM_PANEL,
            )
            return when (propSlug) {
                "on" -> if (category == DeviceCategory.CAMERA && serviceSlug != "camera-control") null else "on"
                "brightness" -> if (category == DeviceCategory.LIGHT || serviceSlug in setOf("light", "lamp", "night-light")) "brightness" else null
                "color-temperature" -> if (category == DeviceCategory.LIGHT || serviceSlug in setOf("light", "lamp")) "color_temp" else null
                "target-temperature", "ir-temperature" -> "target_temp"
                "temperature" -> when {
                    serviceSlug == "switch" -> null // Ignore wall switch internal PCB chip temperature
                    category == DeviceCategory.AIR_CONDITIONER && serviceSlug == "air-conditioner" -> "target_temp"
                    category == DeviceCategory.KITCHEN_APPLIANCE || serviceSlug in setOf(
                        "oven",
                        "microwave-oven",
                        "steam-oven",
                        "steamer",
                        "cooker",
                        "kettle",
                        "water-dispenser",
                        "air-fryer",
                    ) -> "appliance_temp"
                    else -> "temperature"
                }
                "relative-humidity", "humidity" -> "humidity"
                "co2-density", "co2" -> "co2"
                "pm2.5-density" -> "pm25"
                "mode", "ir-mode" -> "mode"
                "fan-level" -> "fan_level"
                "target-position", "current-position" -> if (category == DeviceCategory.CURTAIN || serviceSlug == "curtain") "position" else null
                "motor-control" -> if (category == DeviceCategory.CURTAIN || serviceSlug == "curtain") "motor_control" else null
                "volume" -> "volume"
                "electric-power", "power-consumption-rate" -> "power_w"
                "lock-status", "anti-lock" -> "locked"
                "contact-state" -> "open"
                "occupancy-status", "motion-state", "illumination-occupancy" -> "presence"
                "alarm", "submersion-state" -> if (isSafetyDevice || serviceSlug in setOf("smoke-sensor", "gas-sensor", "submersion-sensor")) "alarm" else null
                else -> null
            }
        }
    }
}
