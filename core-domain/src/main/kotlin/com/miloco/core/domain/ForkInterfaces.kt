package com.miloco.core.domain

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

import kotlinx.serialization.Serializable

@Serializable
data class SpeakerSpeakResult(
    val spoken: Boolean,
    val actualRoomId: String? = null,
    val speakerId: String? = null,
    val speakerName: String? = null,
)

/**
 * 1. HomeDriver — Fork seam for MIoT Cloud/Central-Hub mTLS, Home Assistant, or internal Xiaomi SDK.
 */
interface HomeDriver {
    val name: String
    suspend fun listDevices(): List<DeviceInfo>
    suspend fun getDevice(deviceId: String): DeviceInfo?
    suspend fun executeRaw(command: DeviceCommand, nowMs: Long = System.currentTimeMillis()): CommandReceipt

    /**
     * Optional incremental device-state poller for cloud/LAN/REST drivers (full topology + properties).
     */
    suspend fun pollIncrementalEvents(nowMs: Long = System.currentTimeMillis()): List<PerceptEventInput> = emptyList()

    /**
     * Lightweight batched property-only delta poller (avoids re-fetching home/device topology every few seconds).
     */
    suspend fun pollFastPropertyDeltas(nowMs: Long = System.currentTimeMillis()): List<PerceptEventInput> =
        pollIncrementalEvents(nowMs)

    /**
     * Non-blocking snapshot of the driver's most recently discovered devices (if cached).
     */
    fun cachedDevicesSnapshot(): List<DeviceInfo> = emptyList()

    /**
     * Human-readable display names for any dynamically discovered rooms (`roomId -> displayName`).
     */
    fun discoveredRoomDisplayNames(): Map<String, String> = emptyMap()

    /**
     * Discovers manual tap-to-run scenes (e.g. Mi Home manual scenes or Home Assistant `scene.*` / `script.*`).
     */
    suspend fun listScenes(): List<HomeScene> = emptyList()

    /**
     * Non-blocking snapshot of the most recently discovered manual scenes.
     */
    fun cachedScenesSnapshot(): List<HomeScene> = emptyList()

    /**
     * Executes a manual scene by ID (e.g. Mi Home tap-to-run scene or Home Assistant scene/script).
     */
    suspend fun triggerScene(sceneId: String, nowMs: Long = System.currentTimeMillis()): Boolean =
        error("当前驱动 $name 暂不支持一键场景触发 ($sceneId)")

    /**
     * Speaks a short announcement on at most ONE online speaker (preferring `roomId`, never multi-speaker chorus).
     */
    suspend fun speakViaRoomSpeaker(roomId: String?, text: String): Boolean = false

    /**
     * Detailed speaker announcement returning the exact speaker & room used (for accurate echo suppression).
     */
    suspend fun speakViaRoomSpeakerDetailed(
        roomId: String?,
        text: String,
        deviceId: String? = null,
        strictRoomMatch: Boolean = false,
    ): SpeakerSpeakResult {
        val ok = speakViaRoomSpeaker(roomId, text)
        return SpeakerSpeakResult(spoken = ok, actualRoomId = if (ok) roomId else null)
    }

    /**
     * Reports whether the underlying cloud/LAN authentication is healthy, transiently failing, or permanently expired.
     */
    fun authHealth(): DriverAuthHealth = DriverAuthHealth()

    /**
     * Optional lifecycle cleanup hook when hot-swapping away from a persistent WebSocket/LAN driver.
     */
    fun close() {}

    /**
     * Vendor/driver-specific risk classification hook.
     * Kernel enforces `maxOf(classifyActuationRisk(...), driver.classifyCommandRisk(...))`
     * so forked drivers can tighten risk without ever weakening the Fail-Closed baseline.
     */
    fun classifyCommandRisk(device: DeviceInfo, command: DeviceCommand): ActuationRisk =
        classifyActuationRisk(device.category, command.property, command.value)
}

/**
 * Fail-Closed physical risk classifier:
 * - On `DeviceCategory.LOCK`, ONLY explicit locking actions are `CONFIRM_RECOMMENDED`;
 *   every other property or value defaults to `ActuationRisk.IRREVERSIBLE`.
 * - Security disarming (`armed=false`, `security_mode="disarmed"`, etc.), emergency calling,
 *   and gas valve opening are always `ActuationRisk.IRREVERSIBLE`.
 */
fun classifyActuationRisk(
    category: DeviceCategory,
    property: String,
    value: JsonElement,
): ActuationRisk {
    val prop = property.lowercase()
    val prim = value as? JsonPrimitive
    val boolVal = prim?.booleanOrNullCompat()
    val strVal = if (prim?.isString == true) prim.content.lowercase() else null

    return when (category) {
        DeviceCategory.LOCK -> {
            val explicitLocking =
                (prop == "lock" && (boolVal == true || strVal == "lock" || strVal == "locked")) ||
                    (prop == "locked" && boolVal == true) ||
                    (prop == "state" && strVal == "locked")
            if (explicitLocking) ActuationRisk.CONFIRM_RECOMMENDED else ActuationRisk.IRREVERSIBLE
        }

        else -> {
            val disarmingState =
                (prop == "armed" && boolVal == false) ||
                    (
                        prop in setOf("security_mode", "alarm_mode", "arm_state", "arm_mode") &&
                            (boolVal == false || strVal == "disarmed" || strVal == "off")
                        )
            if (
                disarmingState ||
                "disarm" in prop ||
                "unlock" in prop ||
                "emergency_call" in prop ||
                "gas_valve_open" in prop
            ) {
                ActuationRisk.IRREVERSIBLE
            } else {
                ActuationRisk.SAFE
            }
        }
    }
}

data class TimestampedCameraFrame(
    val jpegBytes: ByteArray,
    val capturedAtMs: Long,
)

/**
 * 2. CameraSource — Fork seam for CameraX, RTSP/ONVIF, or internal Xiaomi Android MIoT Camera P2P SDK.
 */
interface CameraSource {
    val sourceName: String
    suspend fun captureSnapshot(cameraId: String): ByteArray?

    /**
     * Captures a snapshot together with its true capture timestamp (`capturedAtMs`).
     * Implementations backed by live keyframe buffers MUST override this to expose the real frame age
     * rather than stamping a 20-second-old keyframe with `nowMs`.
     */
    suspend fun captureTimestampedSnapshot(
        cameraId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): TimestampedCameraFrame? = captureSnapshot(cameraId)?.let { TimestampedCameraFrame(it, nowMs) }

    /** Captures a zoomed local crop (`roiRect = [x, y, w, h]` normalized in `0..1`). */
    suspend fun captureRoiSnapshot(cameraId: String, roiRect: List<Float>): ByteArray? =
        captureSnapshot(cameraId)
}

/**
 * 3. ContextSource — Fork seam for LAN Wi-Fi presence, weather, or HyperOS call/watch/EV ETA signals.
 */
interface ContextSource {
    val sourceName: String
    suspend fun pollEvents(nowMs: Long = System.currentTimeMillis()): List<PerceptEventInput>
}

/**
 * 4. GateModel — Fork seam for on-device `:inference` JEV single-prefill logit gate or heuristic fallback.
 */
data class GateDecision(
    val shouldWakeButler: Boolean,
    val calibratedProbability: Float,
    val reason: String,
)

interface GateModel {
    val modelName: String
    suspend fun evaluateWake(summaryText: String, hasVisualDiff: Boolean): GateDecision
}

/**
 * 5. InferenceBackend & VisionDescriber — Fork seam for OpenAI-compatible LLM Gateway, llama.cpp `:inference`, or QNN/NPU SDK.
 */
interface InferenceBackend {
    val backendName: String
    val supportsVision: Boolean
    val supportsAudio: Boolean
        get() = false
    /** True strictly when this backend guarantees execution stays 100% on-device with zero cloud egress. */
    val isLocalOnDevice: Boolean
        get() = false
    /** True when requests are currently expected to run on local inference (on-device backend or local failover). */
    val prefersLocalInference: Boolean
        get() = isLocalOnDevice
    suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse
    suspend fun resetSessionKvCache() = Unit
}

interface VisionDescriber {
    val describerName: String
    suspend fun describeKeyframes(
        keyframes: List<MediaRef>,
        frameBytesLookup: suspend (MediaRef) -> ByteArray?,
        egressPolicy: EgressPolicy,
    ): List<String>
}

/**
 * 6. SpeechTranscriber — Fork seam for embedded offline Sherpa-ONNX / whisper.cpp or remote ASR.
 */
interface SpeechTranscriber {
    val transcriberName: String
    val isOfflineLocal: Boolean
    suspend fun transcribePcm16k(pcmBytes: ByteArray): String
}

/**
 * 7. NotificationChannel — Fork seam for LAN speaker siren, host siren, WS push, or HyperOS/Super XiaoAi A2A wake.
 */
interface NotificationChannel {
    val channelName: String
    val worksOfflineLan: Boolean
    suspend fun deliverAlert(severity: String, title: String, body: String)
}

/**
 * Thread-safe simulated Chinese smart-home driver for Slice 1 verification, UI interaction, and `:eval` replay.
 */
class MockHomeDriver(
    initialDevices: List<DeviceInfo> = defaultDemoDevices(),
) : HomeDriver {
    override val name: String = "mock-home-driver"
    private val mutex = Mutex()
    private val devices = LinkedHashMap<String, DeviceInfo>().apply {
        for (dev in initialDevices) put(dev.id, dev)
    }

    override suspend fun listDevices(): List<DeviceInfo> = mutex.withLock {
        devices.values.toList()
    }

    override suspend fun getDevice(deviceId: String): DeviceInfo? = mutex.withLock {
        devices[deviceId]
    }

    override suspend fun executeRaw(command: DeviceCommand, nowMs: Long): CommandReceipt = mutex.withLock {
        val current = devices[command.deviceId] ?: throw MilocoException.DeviceNotFound(command.deviceId)
        val prev = current.properties[command.property]
        val updatedProps = LinkedHashMap(current.properties).apply {
            put(command.property, command.value)
        }
        devices[command.deviceId] = current.copy(properties = updatedProps)
        CommandReceipt(
            deviceId = command.deviceId,
            property = command.property,
            previousValue = prev,
            newValue = command.value,
            risk = ActuationRisk.SAFE,
            executedAtMs = nowMs,
        )
    }

    suspend fun setPropertyDirect(deviceId: String, property: String, value: JsonElement) = mutex.withLock {
        val current = devices[deviceId] ?: throw MilocoException.DeviceNotFound(deviceId)
        val updatedProps = LinkedHashMap(current.properties).apply {
            put(property, value)
        }
        devices[deviceId] = current.copy(properties = updatedProps)
    }

    suspend fun replaceAll(newDevices: List<DeviceInfo>) = mutex.withLock {
        devices.clear()
        for (d in newDevices) {
            devices[d.id] = d
        }
    }

    companion object {
        fun defaultDemoDevices(): List<DeviceInfo> = listOf(
            DeviceInfo(
                id = "lock_front",
                name = "入户智能门锁",
                roomId = "entryway",
                category = DeviceCategory.LOCK,
                properties = mapOf("locked" to JsonPrimitive(true)),
            ),
            DeviceInfo(
                id = "contact_front_door",
                name = "入户门磁传感器",
                roomId = "entryway",
                category = DeviceCategory.CONTACT_SENSOR,
                properties = mapOf("open" to JsonPrimitive(false)),
            ),
            DeviceInfo(
                id = "light_entryway",
                name = "玄关吸顶灯",
                roomId = "entryway",
                category = DeviceCategory.LIGHT,
                properties = mapOf("on" to JsonPrimitive(false), "brightness" to JsonPrimitive(60)),
            ),
            DeviceInfo(
                id = "light_living",
                name = "客厅主灯",
                roomId = "living_room",
                category = DeviceCategory.LIGHT,
                properties = mapOf("on" to JsonPrimitive(false), "brightness" to JsonPrimitive(70)),
            ),
            DeviceInfo(
                id = "ac_living",
                name = "客厅空调",
                roomId = "living_room",
                category = DeviceCategory.AIR_CONDITIONER,
                properties = mapOf(
                    "on" to JsonPrimitive(false),
                    "target_temp" to JsonPrimitive(24),
                    "mode" to JsonPrimitive("cool"),
                ),
            ),
            DeviceInfo(
                id = "tv_living",
                name = "客厅小米电视",
                roomId = "living_room",
                category = DeviceCategory.TELEVISION,
                properties = mapOf("on" to JsonPrimitive(false), "volume" to JsonPrimitive(45)),
            ),
            DeviceInfo(
                id = "radar_living",
                name = "客厅毫米波人在",
                roomId = "living_room",
                category = DeviceCategory.PRESENCE_RADAR,
                properties = mapOf("presence" to JsonPrimitive(false)),
            ),
            DeviceInfo(
                id = "climate_living",
                name = "客厅温湿度CO₂计",
                roomId = "living_room",
                category = DeviceCategory.CLIMATE_SENSOR,
                properties = mapOf(
                    "temperature" to JsonPrimitive(23.5),
                    "humidity" to JsonPrimitive(52.0),
                    "co2" to JsonPrimitive(520.0),
                ),
            ),
            DeviceInfo(
                id = "speaker_living",
                name = "客厅小爱音箱",
                roomId = "living_room",
                category = DeviceCategory.SPEAKER,
                properties = mapOf("volume" to JsonPrimitive(50)),
            ),
            DeviceInfo(
                id = "smoke_kitchen",
                name = "厨房烟雾报警器",
                roomId = "kitchen",
                category = DeviceCategory.SMOKE_DETECTOR,
                properties = mapOf("alarm" to JsonPrimitive(false)),
            ),
            DeviceInfo(
                id = "plug_kettle",
                name = "厨房热水壶插座",
                roomId = "kitchen",
                category = DeviceCategory.POWER_PLUG,
                properties = mapOf("on" to JsonPrimitive(false), "power_w" to JsonPrimitive(0.0)),
            ),
            DeviceInfo(
                id = "light_bedroom",
                name = "主卧吸顶灯",
                roomId = "bedroom",
                category = DeviceCategory.LIGHT,
                properties = mapOf("on" to JsonPrimitive(false), "brightness" to JsonPrimitive(40)),
            ),
        )
    }
}
