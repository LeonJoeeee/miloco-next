package com.miloco.core.server

import com.miloco.core.domain.DeviceInfo
import com.miloco.core.domain.DriverAuthHealth
import com.miloco.core.domain.DriverAuthHealthState
import com.miloco.core.domain.HomeDriver
import com.miloco.core.domain.HomeScene
import com.miloco.core.domain.MockHomeDriver
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.miot.HomeAssistantConfig
import com.miloco.core.miot.HomeAssistantDriver
import com.miloco.core.miot.LanDeviceWatchTarget
import com.miloco.core.miot.LanPresenceContextSource
import com.miloco.core.miot.MiotDeviceDiagnostic
import com.miloco.core.miot.MiotHomeDriver
import com.miloco.core.miot.MiotSpecResolver
import com.miloco.core.miot.ResolvedMiotDeviceSpec
import com.miloco.core.miot.XiaomiHomeSummary
import com.miloco.core.miot.XiaomiQrAuthClient
import com.miloco.core.miot.XiaomiQrChallenge
import com.miloco.core.miot.XiaomiQrPollResult
import com.miloco.core.miot.XiaomiSessionCredentials
import com.miloco.core.storage.MilocoStore
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

@Serializable
enum class ActiveDriverKind {
    MOCK,
    MIOT_CLOUD,
    HOME_ASSISTANT,
}

@Serializable
data class MiotBridgeStatus(
    val activeDriverKind: ActiveDriverKind,
    val driverName: String,
    val xiaomiUserId: String? = null,
    val xiaomiRegion: String? = null,
    val selectedXiaomiHomeId: String? = null,
    val availableXiaomiHomes: List<XiaomiHomeSummary> = emptyList(),
    val homeAssistantUrl: String? = null,
    val discoveredDeviceCount: Int,
    val lanWatchTargets: List<LanDeviceWatchTarget>,
    val lastSyncAtMs: Long? = null,
    val lastSyncError: String? = null,
    val authHealth: DriverAuthHealth = DriverAuthHealth(),
    val manualSceneCount: Int = 0,
)

@Serializable
data class SelectHomeRequest(
    val homeId: String,
)

@Serializable
data class QrStartRequest(
    val region: String = "cn",
)

@Serializable
data class QrStartResponse(
    val challengeId: String,
    val qrContentUrl: String,
    val expiresAtMs: Long,
    val region: String,
)

@Serializable
data class QrPollRequest(
    val challengeId: String,
)

@Serializable
data class QrPollResponse(
    val state: String,
    val userId: String? = null,
    val deviceCount: Int? = null,
    val message: String,
)

@Serializable
data class HaConnectRequest(
    val baseUrl: String,
    val accessToken: String,
)

@Serializable
data class MockResetRequest(
    val clearSavedCredentials: Boolean = false,
)

@Serializable
data class LanTargetsUpdateRequest(
    val targets: List<LanDeviceWatchTarget>,
)

/**
 * Coordinates Slice 3 real-device onboarding (`MiotHomeDriver` QR OAuth2, `HomeAssistantDriver`,
 * and `LanPresenceContextSource`), persisting credentials strictly inside private `MilocoStore`
 * and never exposing tokens/secrets in status DTOs or HTTP payloads.
 */
class MiotBridgeManager(
    private val engine: MilocoEngine,
    private val store: MilocoStore = engine.store,
    private val qrAuthClient: XiaomiQrAuthClient = XiaomiQrAuthClient(),
    private val miotDriverFactory: ((XiaomiSessionCredentials, MiotSpecResolver) -> HomeDriver)? = null,
    private val haDriverFactory: ((HomeAssistantConfig) -> HomeDriver)? = null,
    val lanPresenceSource: LanPresenceContextSource = LanPresenceContextSource(),
    private val onActiveHomeSynced: (suspend (XiaomiHomeSummary) -> Unit)? = null,
) : java.io.Closeable {
    override fun close() {
        runCatching { bgScope.cancel() }
        runCatching { activeDriverRef?.close() }
    }
    private data class ActiveQrSession(
        val challenge: XiaomiQrChallenge,
        val region: String,
    )

    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bridgeMutex = Mutex()
    private val activeChallenges = ConcurrentHashMap<String, ActiveQrSession>()
    private val completedPolls = ConcurrentHashMap<String, QrPollResponse>()

    @Volatile
    private var specResolver: MiotSpecResolver = MiotSpecResolver(
        onCacheUpdated = { snapshot ->
            bgScope.launch { runCatching { store.setKv(KV_SPEC_CACHE, snapshot) } }
        },
        onModelUrnCacheUpdated = { modelSnapshot ->
            bgScope.launch { runCatching { store.setKv(KV_MODEL_URN_CACHE, modelSnapshot) } }
        },
    )

    @Volatile
    private var activeMiotDriver: MiotHomeDriver? = null

    @Volatile
    private var activeDriverRef: HomeDriver? = null

    @Volatile
    private var activeKind: ActiveDriverKind = ActiveDriverKind.MOCK

    @Volatile
    private var activeXiaomiUserId: String? = null

    @Volatile
    private var activeXiaomiRegion: String? = null

    @Volatile
    private var activeHaUrl: String? = null

    @Volatile
    private var lastSyncAtMs: Long? = null

    @Volatile
    private var lastSyncError: String? = null

    init {
        engine.registerContextSource(lanPresenceSource)
    }

    private fun buildMiotDriver(creds: XiaomiSessionCredentials): HomeDriver {
        val custom = miotDriverFactory
        if (custom != null) return custom(creds, specResolver)
        return MiotHomeDriver(credentials = creds, specResolver = specResolver)
    }

    private fun buildHaDriver(cfg: HomeAssistantConfig): HomeDriver {
        val custom = haDriverFactory
        if (custom != null) return custom(cfg)
        return HomeAssistantDriver(
            config = cfg,
            onRealtimeEvent = { ev ->
                bgScope.launch { runCatching { engine.ingestEvent(ev) } }
            },
        )
    }

    /**
     * Restores persisted LAN Wi-Fi targets, cached MIoT specs, and active Xiaomi/HA driver across host restarts.
     * When `deferNetworkSync = true` (Android cold start), hydrates immediately from local SQLite caches
     * with ZERO network I/O (<50ms) so the UI renders the logged-in account, home name, devices & scenes
     * right away, then callers invoke `syncActiveDriverLive()` asynchronously in the background!
     */
    suspend fun restorePersistedConnection(
        nowMs: Long = System.currentTimeMillis(),
        deferNetworkSync: Boolean = false,
    ) = bridgeMutex.withLock {
        val savedSpecs = store.getKv<Map<String, ResolvedMiotDeviceSpec>>(KV_SPEC_CACHE)
            .orEmpty()
            .filterValues { (it.properties.isNotEmpty() || it.actions.isNotEmpty()) && ":fallback:" !in it.urn }
        val savedModelUrns = store.getKv<Map<String, String>>(KV_MODEL_URN_CACHE).orEmpty()
        if (savedSpecs.isNotEmpty() || savedModelUrns.isNotEmpty()) {
            specResolver = MiotSpecResolver(
                initialCache = savedSpecs,
                onCacheUpdated = { snapshot ->
                    bgScope.launch { runCatching { store.setKv(KV_SPEC_CACHE, snapshot) } }
                },
                initialModelUrnCache = savedModelUrns,
                onModelUrnCacheUpdated = { modelSnapshot ->
                    bgScope.launch { runCatching { store.setKv(KV_MODEL_URN_CACHE, modelSnapshot) } }
                },
            )
        }

        val savedTargets = store.getKv<List<LanDeviceWatchTarget>>(KV_LAN_TARGETS).orEmpty()
        lanPresenceSource.setTargets(savedTargets)

        val savedKind = store.getKv<ActiveDriverKind>(KV_ACTIVE_DRIVER_KIND) ?: ActiveDriverKind.MOCK
        val cachedRealDevices = store.getKv<List<DeviceInfo>>("real_driver_cached_devices").orEmpty()
        val cachedRealRooms = store.getKv<Map<String, String>>("real_driver_cached_rooms").orEmpty()
        val cachedHomes = store.getKv<List<XiaomiHomeSummary>>(KV_CACHED_HOMES).orEmpty()
        val cachedScenes = store.getKv<List<HomeScene>>(KV_CACHED_SCENES).orEmpty()

        when (savedKind) {
            ActiveDriverKind.MIOT_CLOUD -> {
                val creds = store.getKv<XiaomiSessionCredentials>(KV_XIAOMI_CREDS)
                if (creds != null) {
                    val drv = buildMiotDriver(creds)
                    (drv as? MiotHomeDriver)?.hydrateFromLocalCache(
                        cachedDevices = cachedRealDevices,
                        cachedRoomNames = cachedRealRooms,
                        cachedHomes = cachedHomes,
                        cachedScenes = cachedScenes,
                    )
                    runCatching {
                        if (deferNetworkSync) {
                            engine.attachDriverFromCache(
                                newDriver = drv,
                                cachedDevices = cachedRealDevices,
                                cachedRoomNames = cachedRealRooms,
                                nowMs = nowMs,
                            )
                        } else {
                            engine.swapDriver(
                                newDriver = drv,
                                fallbackDevicesOnOfflineBoot = cachedRealDevices,
                                nowMs = nowMs,
                            )
                        }
                    }.onSuccess {
                        activeDriverRef = drv
                        activeMiotDriver = drv as? MiotHomeDriver
                        activeKind = ActiveDriverKind.MIOT_CLOUD
                        activeXiaomiUserId = creds.userId
                        activeXiaomiRegion = creds.region
                        activeHaUrl = null
                        lastSyncAtMs = if (deferNetworkSync) lastSyncAtMs else nowMs
                        lastSyncError = engine.lastExternalPollError
                        if (!deferNetworkSync) {
                            persistMiotMetadataCachesLocked(drv as? MiotHomeDriver)
                        }
                    }.onFailure { e ->
                        lastSyncError = "恢复米家连接异常: ${e.message}"
                    }
                }
            }

            ActiveDriverKind.HOME_ASSISTANT -> {
                val cfg = store.getKv<HomeAssistantConfig>(KV_HA_CONFIG)
                if (cfg != null) {
                    val drv = buildHaDriver(cfg)
                    runCatching {
                        if (deferNetworkSync) {
                            engine.attachDriverFromCache(
                                newDriver = drv,
                                cachedDevices = cachedRealDevices,
                                cachedRoomNames = cachedRealRooms,
                                nowMs = nowMs,
                            )
                        } else {
                            engine.swapDriver(
                                newDriver = drv,
                                fallbackDevicesOnOfflineBoot = cachedRealDevices,
                                nowMs = nowMs,
                            )
                        }
                    }.onSuccess {
                        activeDriverRef = drv
                        activeMiotDriver = null
                        activeKind = ActiveDriverKind.HOME_ASSISTANT
                        activeHaUrl = cfg.baseUrl
                        activeXiaomiUserId = null
                        activeXiaomiRegion = null
                        lastSyncAtMs = if (deferNetworkSync) lastSyncAtMs else nowMs
                        lastSyncError = engine.lastExternalPollError
                    }.onFailure { e ->
                        lastSyncError = "恢复 Home Assistant 连接异常: ${e.message}"
                    }
                }
            }

            ActiveDriverKind.MOCK -> {
                activeDriverRef = null
                activeMiotDriver = null
                activeKind = ActiveDriverKind.MOCK
            }
        }
    }

    /**
     * Phase-2 background live refresh after `restorePersistedConnection(deferNetworkSync = true)`:
     * fetches live cloud/LAN state, persists updated home/scene/device caches, and updates UI seamlessly.
     */
    suspend fun syncActiveDriverLive(nowMs: Long = System.currentTimeMillis()): Boolean {
        val targetDriver = activeDriverRef ?: return false
        if (activeKind == ActiveDriverKind.MOCK) return false
        return runCatching {
            val synced = engine.syncCurrentDriverLive(expectedDriver = targetDriver, nowMs = nowMs)
            if (synced != null) {
                bridgeMutex.withLock {
                    if (activeDriverRef === targetDriver) {
                        lastSyncAtMs = nowMs
                        lastSyncError = null
                        persistMiotMetadataCachesLocked(targetDriver as? MiotHomeDriver)
                    }
                }
                true
            } else {
                false
            }
        }.onFailure { e ->
            lastSyncError = "后台同步最新状态失败（当前展示本地缓存）: ${e.message}"
        }.getOrDefault(false)
    }

    fun activeMiotDriverRef(): MiotHomeDriver? = activeMiotDriver

    private suspend fun notifyActiveHomeIfAvailable(miot: MiotHomeDriver?) {
        val summary = miot?.activeHomeSummary() ?: return
        runCatching { onActiveHomeSynced?.invoke(summary) }
    }

    private suspend fun persistMiotMetadataCachesLocked(miot: MiotHomeDriver?) {
        if (miot == null) return
        val homes = miot.discoveredHomes()
        if (homes.isNotEmpty()) {
            runCatching { store.setKv(KV_CACHED_HOMES, homes) }
        }
        val scenes = miot.cachedScenesSnapshot()
        runCatching { store.setKv(KV_CACHED_SCENES, scenes) }
        notifyActiveHomeIfAvailable(miot)
    }

    suspend fun status(nowMs: Long = System.currentTimeMillis()): MiotBridgeStatus {
        val ov = engine.overview(nowMs)
        val deviceCount = engine.worldSummary().rooms.sumOf { it.devices.size }
        val miot = activeMiotDriver
        val liveHealth = engine.driverAuthHealth()
        val persistedHealth = runCatching { store.getKv<DriverAuthHealth>(KV_AUTH_HEALTH) }.getOrNull()
        val effectiveHealth = when {
            activeKind == ActiveDriverKind.MOCK -> DriverAuthHealth(DriverAuthHealthState.OK)
            liveHealth.lastCheckedAtMs != null -> {
                if (persistedHealth?.state != liveHealth.state) {
                    runCatching { store.setKv(KV_AUTH_HEALTH, liveHealth) }
                }
                liveHealth
            }
            persistedHealth != null -> persistedHealth
            else -> liveHealth
        }
        return MiotBridgeStatus(
            activeDriverKind = activeKind,
            driverName = ov.driverName,
            xiaomiUserId = activeXiaomiUserId,
            xiaomiRegion = activeXiaomiRegion,
            selectedXiaomiHomeId = miot?.selectedHomeId(),
            availableXiaomiHomes = miot?.discoveredHomes().orEmpty(),
            homeAssistantUrl = activeHaUrl,
            discoveredDeviceCount = deviceCount,
            lanWatchTargets = lanPresenceSource.listTargets(),
            lastSyncAtMs = engine.lastExternalPollAtMs ?: lastSyncAtMs,
            lastSyncError = engine.lastExternalPollError ?: lastSyncError,
            authHealth = effectiveHealth,
            manualSceneCount = engine.cachedScenes().size,
        )
    }

    suspend fun listManualScenes(): List<HomeScene> = engine.listScenes()

    fun cachedManualScenes(): List<HomeScene> = engine.cachedScenes()

    suspend fun startXiaomiQrLogin(
        region: String = "cn",
        nowMs: Long = System.currentTimeMillis(),
    ): QrStartResponse {
        val normRegion = region.trim().lowercase().ifEmpty { "cn" }
        require(normRegion in SUPPORTED_REGIONS) {
            "不支持的小米云区域 '$region'（可选: ${SUPPORTED_REGIONS.joinToString()}）"
        }
        activeChallenges.entries.removeIf { (_, v) -> v.challenge.expiresAtMs <= nowMs }
        val challenge = qrAuthClient.startQrLoginSession(nowMs)
        val id = "qr_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        activeChallenges[id] = ActiveQrSession(challenge = challenge, region = normRegion)
        return QrStartResponse(
            challengeId = id,
            qrContentUrl = challenge.loginUrl,
            expiresAtMs = challenge.expiresAtMs,
            region = normRegion,
        )
    }

    suspend fun pollXiaomiQrLogin(
        challengeId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): QrPollResponse {
        completedPolls[challengeId]?.let { return it }
        val session = activeChallenges[challengeId]
            ?: return QrPollResponse(
                state = "EXPIRED_OR_FAILED",
                message = "扫码会话不存在或已过期，请重新生成二维码",
            )

        // Run the 12-14s Xiaomi QR long-poll OUTSIDE `bridgeMutex` so concurrent device refreshes & home switches never stall!
        val res = qrAuthClient.pollQrTicketOnce(session.challenge, session.region, nowMs)
        return when (res) {
            XiaomiQrPollResult.WaitingForScan -> QrPollResponse(
                state = "WAITING",
                message = "等待使用米家 App 或小米手机扫码确认...",
            )

            is XiaomiQrPollResult.ExpiredOrFailed -> bridgeMutex.withLock {
                completedPolls[challengeId]?.let { return@withLock it }
                if (activeChallenges.remove(challengeId) == null) {
                    return@withLock QrPollResponse(
                        state = "EXPIRED_OR_FAILED",
                        message = "扫码会话已取消或已失效，请重新生成二维码",
                    )
                }
                lastSyncError = res.reason
                QrPollResponse(
                    state = "EXPIRED_OR_FAILED",
                    message = res.reason,
                )
            }

            is XiaomiQrPollResult.Authenticated -> bridgeMutex.withLock {
                completedPolls[challengeId]?.let { return@withLock it }
                if (activeChallenges.remove(challengeId) == null) {
                    return@withLock QrPollResponse(
                        state = "EXPIRED_OR_FAILED",
                        message = "扫码会话已取消或已被重置，本次登录未生效",
                    )
                }
                val creds = res.credentials
                val driver = buildMiotDriver(creds)
                val devices = try {
                    engine.swapDriver(driver, nowMs = nowMs)
                } catch (t: Throwable) {
                    lastSyncError = t.message
                    return@withLock QrPollResponse(
                        state = "EXPIRED_OR_FAILED",
                        userId = creds.userId,
                        message = "扫码已通过，但拉取米家设备列表失败：${t.message}",
                    )
                }
                val miotDrv = driver as? MiotHomeDriver
                val pinnedCreds = creds.copy(targetHomeId = miotDrv?.selectedHomeId() ?: creds.targetHomeId)
                store.setKv(KV_XIAOMI_CREDS, pinnedCreds)
                store.setKv(KV_ACTIVE_DRIVER_KIND, ActiveDriverKind.MIOT_CLOUD)
                activeDriverRef = driver
                activeMiotDriver = miotDrv
                activeKind = ActiveDriverKind.MIOT_CLOUD
                activeXiaomiUserId = pinnedCreds.userId
                activeXiaomiRegion = pinnedCreds.region
                activeHaUrl = null
                lastSyncAtMs = nowMs
                lastSyncError = null
                persistMiotMetadataCachesLocked(miotDrv)

                QrPollResponse(
                    state = "AUTHENTICATED",
                    userId = pinnedCreds.userId,
                    deviceCount = devices.size,
                    message = "小米账号 (${pinnedCreds.userId}) 扫码接入成功，已同步本宅 ${devices.size} 台米家设备",
                ).also {
                    if (completedPolls.size > 32) completedPolls.clear()
                    completedPolls[challengeId] = it
                }
            }
        }
    }

    fun diagnosticMiotSpecs(): List<MiotDeviceDiagnostic> =
        activeMiotDriver?.diagnosticDeviceSpecs().orEmpty()

    suspend fun refreshDevicesNow(nowMs: Long = System.currentTimeMillis()): MiotBridgeStatus = bridgeMutex.withLock {
        engine.pollExternalSourcesOnce(nowMs)
        persistMiotMetadataCachesLocked(activeMiotDriver)
        lastSyncAtMs = engine.lastExternalPollAtMs ?: nowMs
        lastSyncError = engine.lastExternalPollError
        status(nowMs)
    }

    suspend fun selectXiaomiHome(
        homeId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): MiotBridgeStatus = bridgeMutex.withLock {
        val cleanHomeId = homeId.trim()
        require(cleanHomeId.isNotEmpty()) { "目标家庭 homeId 不能为空" }
        val savedCreds = store.getKv<XiaomiSessionCredentials>(KV_XIAOMI_CREDS)
            ?: error("尚未登录小米账号，无法切换米家家庭")
        val updatedCreds = savedCreds.copy(targetHomeId = cleanHomeId)
        val driver = buildMiotDriver(updatedCreds)
        engine.swapDriver(driver, nowMs = nowMs)
        store.setKv(KV_XIAOMI_CREDS, updatedCreds)
        store.setKv(KV_ACTIVE_DRIVER_KIND, ActiveDriverKind.MIOT_CLOUD)
        activeDriverRef = driver
        activeMiotDriver = driver as? MiotHomeDriver
        activeKind = ActiveDriverKind.MIOT_CLOUD
        lastSyncAtMs = nowMs
        lastSyncError = null
        persistMiotMetadataCachesLocked(driver as? MiotHomeDriver)
        status(nowMs)
    }

    suspend fun connectHomeAssistant(
        baseUrl: String,
        accessToken: String,
        nowMs: Long = System.currentTimeMillis(),
    ): MiotBridgeStatus = bridgeMutex.withLock {
        val cleanUrl = validateHaBaseUrl(baseUrl)
        val cleanToken = accessToken.trim()
        require(cleanToken.isNotEmpty()) { "Home Assistant 长期访问令牌（Access Token）不能为空" }

        val cfg = HomeAssistantConfig(baseUrl = cleanUrl, accessToken = cleanToken)
        val driver = buildHaDriver(cfg)
        try {
            engine.swapDriver(driver, nowMs = nowMs)
        } catch (t: Throwable) {
            runCatching { driver.close() }
            lastSyncError = t.message
            throw IllegalStateException("连接 Home Assistant 失败: ${t.message}", t)
        }
        store.setKv(KV_HA_CONFIG, cfg)
        store.setKv(KV_ACTIVE_DRIVER_KIND, ActiveDriverKind.HOME_ASSISTANT)
        activeDriverRef = driver
        activeMiotDriver = null
        activeKind = ActiveDriverKind.HOME_ASSISTANT
        activeHaUrl = cleanUrl
        activeXiaomiUserId = null
        activeXiaomiRegion = null
        lastSyncAtMs = nowMs
        lastSyncError = null
        status(nowMs)
    }

    suspend fun resetToMockSandbox(
        clearSavedCredentials: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): MiotBridgeStatus = bridgeMutex.withLock {
        activeChallenges.clear()
        completedPolls.clear()
        engine.swapDriver(MockHomeDriver(), nowMs = nowMs)
        store.setKv(KV_ACTIVE_DRIVER_KIND, ActiveDriverKind.MOCK)
        if (clearSavedCredentials) {
            store.deleteKv(KV_XIAOMI_CREDS)
            store.deleteKv(KV_HA_CONFIG)
            store.deleteKv("real_driver_cached_devices")
            store.deleteKv("real_driver_cached_rooms")
            store.deleteKv(KV_CACHED_HOMES)
            store.deleteKv(KV_CACHED_SCENES)
        }
        activeDriverRef = null
        activeMiotDriver = null
        activeKind = ActiveDriverKind.MOCK
        activeXiaomiUserId = null
        activeXiaomiRegion = null
        activeHaUrl = null
        lastSyncAtMs = nowMs
        lastSyncError = null
        status(nowMs)
    }

    suspend fun updateLanWatchTargets(
        targets: List<LanDeviceWatchTarget>,
        nowMs: Long = System.currentTimeMillis(),
    ): MiotBridgeStatus = bridgeMutex.withLock {
        require(targets.size <= 16) { "局域网 Wi-Fi 在场监测目标最多支持 16 台设备" }
        val cleaned = targets.map { raw ->
            val tag = raw.wifiDeviceTag.trim()
            val host = raw.hostOrIp.trim()
            require(tag.isNotEmpty()) { "家人设备标识（如 K90-Pro-Max）不能为空" }
            require(SAFE_HOST_REGEX.matches(host)) { "局域网 IP 或主机名格式不合法: '$host'" }
            LanDeviceWatchTarget(wifiDeviceTag = tag, hostOrIp = host)
        }.distinctBy { it.wifiDeviceTag }

        lanPresenceSource.setTargets(cleaned)
        store.setKv(KV_LAN_TARGETS, cleaned)
        status(nowMs)
    }

    companion object {
        private const val KV_ACTIVE_DRIVER_KIND = "active_driver_kind"
        private const val KV_XIAOMI_CREDS = "miot_xiaomi_creds"
        private const val KV_HA_CONFIG = "miot_ha_config"
        private const val KV_LAN_TARGETS = "miot_lan_targets"
        private const val KV_SPEC_CACHE = "miot_spec_cache_v3"
        private const val KV_MODEL_URN_CACHE = "miot_model_urn_cache"
        private const val KV_AUTH_HEALTH = "miot_auth_health"
        private const val KV_CACHED_HOMES = "real_driver_cached_homes"
        private const val KV_CACHED_SCENES = "real_driver_cached_scenes"
        private val SUPPORTED_REGIONS = setOf("cn", "de", "us", "ru", "tw", "sg", "in", "i2")
        private val SAFE_HOST_REGEX = Regex("^[A-Za-z0-9._:-]{1,128}$")

        internal fun validateHaBaseUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim().trimEnd('/')
            val uri = runCatching { URI(trimmed) }.getOrNull()
                ?: throw IllegalArgumentException("Home Assistant URL 格式无效")
            val scheme = uri.scheme?.lowercase()
            require(scheme == "http" || scheme == "https") {
                "Home Assistant URL 必须以 http:// 或 https:// 开头"
            }
            require(!uri.host.isNullOrBlank()) { "Home Assistant URL 缺少主机地址" }
            return trimmed
        }
    }
}
