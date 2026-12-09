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
import com.miloco.core.domain.SpeakerSpeakResult
import com.miloco.core.domain.booleanOrNullCompat
import com.miloco.core.domain.classifyActuationRisk
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Proxy
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

@Serializable
data class XiaomiHomeSummary(
    val homeId: String,
    val homeName: String,
    val deviceCount: Int,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val address: String = "",
    val cityId: String = "",
)

@Serializable
data class XiaomiSessionCredentials(
    val userId: String,
    val serviceToken: String,
    val ssecurity: String,
    val region: String = "cn",
    val targetHomeId: String? = null,
    val deviceIdTag: String = "miloco3android",
) {
    override fun toString(): String =
        "XiaomiSessionCredentials(userId=$userId, region=$region, targetHomeId=$targetHomeId, serviceToken=***, ssecurity=***)"
}

@Serializable
data class XiaomiQrChallenge(
    val loginUrl: String,
    val qrImageUrl: String,
    val longPollUrl: String,
    val createdAtMs: Long,
    val expiresAtMs: Long,
)

sealed interface XiaomiQrPollResult {
    data object WaitingForScan : XiaomiQrPollResult
    data class Authenticated(val credentials: XiaomiSessionCredentials) : XiaomiQrPollResult
    data class ExpiredOrFailed(val reason: String) : XiaomiQrPollResult
}

/**
 * Clean-room implementation of Xiaomi's application-layer request signing & RC4-drop-1024 cipher
 * based on public cryptographic specifications (zero third-party GPL/proprietary code).
 */
object MiotCrypto {
    private val rng = SecureRandom()

    fun generateNonce(nowMillis: Long = System.currentTimeMillis()): String {
        val random8 = ByteArray(8).also { rng.nextBytes(it) }
        val epochMinutes = (nowMillis / 60_000L).toInt()
        val out = ByteArrayOutputStream(12)
        out.write(random8)
        out.write(ByteBuffer.allocate(4).putInt(epochMinutes).array())
        return Base64.getEncoder().encodeToString(out.toByteArray())
    }

    fun signedNonce(ssecurityBase64: String, nonceBase64: String): String {
        val ssec = Base64.getDecoder().decode(ssecurityBase64)
        val nonce = Base64.getDecoder().decode(nonceBase64)
        val md = MessageDigest.getInstance("SHA-256")
        md.update(ssec)
        md.update(nonce)
        return Base64.getEncoder().encodeToString(md.digest())
    }

    fun sha1Base64(input: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(digest)
    }

    /**
     * Standard RC4 cipher with initial 1024-byte keystream drop (RC4-drop1024).
     */
    fun rc4Drop1024(key: ByteArray, data: ByteArray): ByteArray {
        require(key.isNotEmpty()) { "RC4 key must not be empty" }
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) {
            j = (j + s[i] + (key[i % key.size].toInt() and 0xFF)) and 0xFF
            val tmp = s[i]; s[i] = s[j]; s[j] = tmp
        }
        var x = 0
        var y = 0
        fun nextKeyByte(): Int {
            x = (x + 1) and 0xFF
            y = (y + s[x]) and 0xFF
            val tmp = s[x]; s[x] = s[y]; s[y] = tmp
            return s[(s[x] + s[y]) and 0xFF]
        }
        repeat(1024) { nextKeyByte() }
        val out = ByteArray(data.size)
        for (idx in data.indices) {
            out[idx] = ((data[idx].toInt() and 0xFF) xor nextKeyByte()).toByte()
        }
        return out
    }

    fun buildEncryptedParameters(
        method: String,
        uriPath: String,
        dataJson: String,
        ssecurityBase64: String,
        nonceBase64: String = generateNonce(),
    ): Map<String, String> {
        val sNonce = signedNonce(ssecurityBase64, nonceBase64)
        val keyBytes = Base64.getDecoder().decode(sNonce)
        val params = LinkedHashMap<String, String>()
        params["data"] = dataJson

        val preHashStr = buildSignatureString(method, uriPath, params, sNonce)
        params["rc4_hash__"] = sha1Base64(preHashStr)

        val encryptedParams = LinkedHashMap<String, String>()
        for ((k, v) in params) {
            val enc = rc4Drop1024(keyBytes, v.toByteArray(Charsets.UTF_8))
            encryptedParams[k] = Base64.getEncoder().encodeToString(enc)
        }
        val postSigStr = buildSignatureString(method, uriPath, encryptedParams, sNonce)
        encryptedParams["signature"] = sha1Base64(postSigStr)
        encryptedParams["ssecurity"] = ssecurityBase64
        encryptedParams["_nonce"] = nonceBase64
        return encryptedParams
    }

    fun decryptResponseBody(encryptedBase64: String, ssecurityBase64: String, nonceBase64: String): String {
        val sNonce = signedNonce(ssecurityBase64, nonceBase64)
        val keyBytes = Base64.getDecoder().decode(sNonce)
        val rawBytes = Base64.getDecoder().decode(encryptedBase64.trim())
        return String(rc4Drop1024(keyBytes, rawBytes), Charsets.UTF_8)
    }

    private fun buildSignatureString(
        method: String,
        uriPath: String,
        params: Map<String, String>,
        signedNonce: String,
    ): String {
        val parts = ArrayList<String>(params.size + 3)
        parts.add(method.uppercase())
        parts.add(uriPath)
        for ((k, v) in params.toSortedMap()) {
            parts.add("$k=$v")
        }
        parts.add(signedNonce)
        return parts.joinToString("&")
    }
}

/**
 * Clean-room Xiaomi Account QR Login Client (`sid=xiaomiio`, zero raw password ever touched!).
 * Uses direct `Proxy.NO_PROXY` by default so domestic `account.xiaomi.com` / `sts.api.io.mi.com`
 * connections work reliably on household Wi-Fi without foreign-proxy TLS resets.
 */
class XiaomiQrAuthClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(false)
        .build(),
) {
    private val parser = Json { ignoreUnknownKeys = true }

    suspend fun startQrLoginSession(nowMs: Long = System.currentTimeMillis()): XiaomiQrChallenge {
        val query = "?_group=DEFAULT&_qrsize=240&qs=%253Fsid%253Dxiaomiio%2526_json%253Dtrue" +
            "&callback=https://sts.api.io.mi.com/sts&_hasLogo=false&sid=xiaomiio&_locale=zh_CN&_dc=$nowMs"
        val hosts = listOf("https://account.xiaomi.com", "https://c3.account.xiaomi.com")
        var resp: RawHttpResponse? = null
        var lastErr: Throwable? = null
        for (host in hosts) {
            val req = Request.Builder()
                .url("$host/longPolling/loginUrl$query")
                .header("User-Agent", MIHOME_ANDROID_UA)
                .get()
                .build()
            try {
                val r = executeAsync(httpClient, req)
                if (r.isSuccessful) {
                    resp = r
                    break
                }
                lastErr = IllegalStateException("小米扫码会话请求失败 ($host HTTP ${r.code})")
            } catch (t: Throwable) {
                lastErr = t
            }
        }
        val okResp = resp ?: throw (lastErr ?: IllegalStateException("小米扫码会话请求失败"))
        val jsonText = okResp.body.trim().removePrefix("&&&START&&&").trim()
        val obj = parser.parseToJsonElement(jsonText).jsonObject
        val loginUrl = obj["loginUrl"]?.jsonPrimitive?.contentOrNull
            ?: error("小米扫码会话返回缺少 loginUrl")
        val qrImg = obj["qr"]?.jsonPrimitive?.contentOrNull ?: loginUrl
        val lp = obj["lp"]?.jsonPrimitive?.contentOrNull
            ?: error("小米扫码会话返回缺少长轮询地址 lp")
        val timeoutSecs = obj["timeout"]?.jsonPrimitive?.intOrNull ?: 300
        return XiaomiQrChallenge(
            loginUrl = loginUrl,
            qrImageUrl = qrImg,
            longPollUrl = lp,
            createdAtMs = nowMs,
            expiresAtMs = nowMs + timeoutSecs * 1_000L,
        )
    }

    suspend fun pollQrTicketOnce(
        challenge: XiaomiQrChallenge,
        region: String = "cn",
        nowMs: Long = System.currentTimeMillis(),
    ): XiaomiQrPollResult {
        if (nowMs >= challenge.expiresAtMs) {
            return XiaomiQrPollResult.ExpiredOrFailed("二维码已过期，请刷新重新生成")
        }
        val pollClient = httpClient.newBuilder()
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(14, TimeUnit.SECONDS)
            .build()
        val lpReq = Request.Builder()
            .url(challenge.longPollUrl)
            .header("User-Agent", MIHOME_ANDROID_UA)
            .get()
            .build()

        val lpResp = try {
            executeAsync(pollClient, lpReq)
        } catch (_: IOException) {
            // Long-poll read timeout simply means user hasn't finished scanning yet!
            return XiaomiQrPollResult.WaitingForScan
        }
        if (!lpResp.isSuccessful) {
            return XiaomiQrPollResult.ExpiredOrFailed("小米扫码轮询异常 (HTTP ${lpResp.code})")
        }

        val clean = lpResp.body.trim().removePrefix("&&&START&&&").trim()
        if (clean.isEmpty()) return XiaomiQrPollResult.WaitingForScan
        val obj = runCatching { parser.parseToJsonElement(clean).jsonObject }.getOrNull()
            ?: return XiaomiQrPollResult.WaitingForScan

        val userId = obj["userId"]?.jsonPrimitive?.contentOrNull
        val ssecurity = obj["ssecurity"]?.jsonPrimitive?.contentOrNull
        val nonce = obj["nonce"]?.jsonPrimitive?.contentOrNull
        val location = obj["location"]?.jsonPrimitive?.contentOrNull
        if (userId.isNullOrBlank() || ssecurity.isNullOrBlank() || nonce.isNullOrBlank() || location.isNullOrBlank()) {
            return XiaomiQrPollResult.WaitingForScan
        }

        // Exchange STS location + clientSign for `serviceToken` cookie
        val clientSign = java.net.URLEncoder.encode(
            MiotCrypto.sha1Base64("nonce=$nonce&$ssecurity"),
            Charsets.UTF_8.name(),
        )
        val sep = if ('?' in location) "&" else "?"
        val stsReq = Request.Builder()
            .url("$location${sep}clientSign=$clientSign")
            .header("User-Agent", MIHOME_ANDROID_UA)
            .get()
            .build()
        val stsResp = executeAsync(httpClient, stsReq)
        if (!stsResp.isSuccessful && stsResp.code !in 301..308) {
            return XiaomiQrPollResult.ExpiredOrFailed("小米 STS 令牌交换失败 (HTTP ${stsResp.code})")
        }
        val serviceToken = extractCookieValue(stsResp.setCookies, "serviceToken")
            ?: return XiaomiQrPollResult.ExpiredOrFailed("扫码成功但未能在 STS 回调中提取 serviceToken")

        return XiaomiQrPollResult.Authenticated(
            XiaomiSessionCredentials(
                userId = userId,
                serviceToken = serviceToken,
                ssecurity = ssecurity,
                region = region,
            ),
        )
    }

    companion object {
        internal const val MIHOME_ANDROID_UA =
            "Android-15-3.0.0-Xiaomi-Miloco3 APP/xiaomi.smarthome APPV/80000"

        internal data class RawHttpResponse(
            val code: Int,
            val setCookies: List<String>,
            val body: String,
        ) {
            val isSuccessful: Boolean get() = code in 200..299
        }

        internal fun extractCookieValue(setCookieHeaders: List<String>, cookieName: String): String? {
            for (hdr in setCookieHeaders) {
                val firstPart = hdr.substringBefore(';').trim()
                if (firstPart.startsWith("$cookieName=")) {
                    val v = firstPart.removePrefix("$cookieName=").trim()
                    if (v.isNotEmpty() && v != "EXPIRED") return v
                }
            }
            return null
        }

        internal suspend fun executeAsync(client: OkHttpClient, request: Request): RawHttpResponse =
            suspendCancellableCoroutine { cont ->
                val call = client.newCall(request)
                cont.invokeOnCancellation { runCatching { call.cancel() } }
                call.enqueue(
                    object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            if (cont.isActive) cont.resumeWithException(e)
                        }

                        override fun onResponse(call: Call, response: Response) {
                            response.use { resp ->
                                val cookies = resp.headers("Set-Cookie")
                                val body = runCatching { resp.body?.string().orEmpty() }.getOrDefault("")
                                if (cont.isActive) {
                                    cont.resume(RawHttpResponse(resp.code, cookies, body))
                                }
                            }
                        }
                    },
                )
            }
    }
}

private data class MiotManagedDevice(
    val did: String,
    val name: String,
    val roomId: String,
    val model: String,
    val spec: ResolvedMiotDeviceSpec,
    val online: Boolean,
    val lastProps: Map<String, JsonElement>,
    val propertyLabels: Map<String, String> = emptyMap(),
)

@Serializable
data class MiotDeviceDiagnostic(
    val did: String,
    val name: String,
    val roomId: String,
    val model: String,
    val specUrn: String,
    val category: DeviceCategory,
    val online: Boolean,
    val writableProperties: List<String>,
    val readableProperties: List<String>,
    val actions: List<String> = emptyList(),
    val currentProps: Map<String, JsonElement>,
)

/**
 * Clean-room `MiotHomeDriver` (`HomeDriver`) backed by Xiaomi IoT Cloud (`api.io.mi.com/app`)
 * + `MiotSpecResolver` semantic property mapping.
 */
class MiotHomeDriver(
    private val credentials: XiaomiSessionCredentials,
    private val specResolver: MiotSpecResolver = MiotSpecResolver(),
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build(),
    private val transportOverride: (suspend (uriPath: String, dataObj: JsonObject) -> JsonObject)? = null,
) : HomeDriver {
    override val name: String = "miot-cloud-driver(${credentials.region},uid=${credentials.userId})"
    private val parser = Json { ignoreUnknownKeys = true }
    private data class AsyncPendingWrite(
        val expectedValue: JsonElement,
        val expiresAtMs: Long,
    )

    private val managedDevices = ConcurrentHashMap<String, MiotManagedDevice>()
    private val deviceNetworkMap = ConcurrentHashMap<String, MiotDeviceNetworkInfo>()
    private val discoveredRoomNames = ConcurrentHashMap<String, String>()
    private val managedScenes = ConcurrentHashMap<String, HomeScene>()
    private val asyncPendingWrites = ConcurrentHashMap<Pair<String, String>, AsyncPendingWrite>()

    @Volatile
    private var availableHomes: List<XiaomiHomeSummary> = emptyList()

    @Volatile
    private var activeHomeId: String? = credentials.targetHomeId

    @Volatile
    private var lastHomeScope: ScopedHomeDirectory? = null

    @Volatile
    private var currentAuthHealth: DriverAuthHealth = DriverAuthHealth()

    fun discoveredHomes(): List<XiaomiHomeSummary> = availableHomes
    fun selectedHomeId(): String? = activeHomeId
    fun activeHomeSummary(): XiaomiHomeSummary? =
        availableHomes.firstOrNull { it.homeId == activeHomeId } ?: availableHomes.firstOrNull()

    fun getDeviceNetworkInfo(did: String): MiotDeviceNetworkInfo? = deviceNetworkMap[did]

    /**
     * Fetches temporary Xiaomi MISS P2P credentials (`/v2/device/miss_get_vendor`) using the driver's
     * encapsulated `xiaomiio` session without ever exposing `serviceToken` or `ssecurity` to callers.
     */
    suspend fun requestMissCameraVendor(did: String, appPubKeyHex: String): MissVendorCredentials {
        val resp = callMiotApi(
            "/v2/device/miss_get_vendor",
            buildJsonObject {
                put("app_pubkey", appPubKeyHex)
                put("did", did)
                put("support_vendors", "TUTK_CS2_MTP")
            },
        )
        val code = resp["code"]?.jsonPrimitive?.intOrNull ?: -1
        if (code != 0) {
            error("获取小米摄像头 MISS 握手凭据失败 ($did): code=$code msg=${resp["message"]?.jsonPrimitive?.contentOrNull}")
        }
        val resObj = resp["result"]?.jsonObject ?: error("miss_get_vendor 返回缺少 result ($did)")
        val vendorObj = resObj["vendor"]?.jsonObject
        val vendorId = vendorObj?.get("vendor")?.jsonPrimitive?.intOrNull ?: -1
        val p2pId = vendorObj?.get("vendor_params")?.jsonObject?.get("p2p_id")?.jsonPrimitive?.contentOrNull.orEmpty()
        val devPub = resObj["public_key"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val sign = resObj["sign"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        require(devPub.length == 64 && sign.isNotEmpty()) {
            "miss_get_vendor 返回公钥或签名缺失 ($did)"
        }
        return MissVendorCredentials(
            vendorId = vendorId,
            devicePublicKeyHex = devPub,
            signHex = sign,
            p2pId = p2pId,
        )
    }

    /**
     * Hydrates the driver's in-memory device/room/home/scene directory from local SQLite caches
     * with ZERO network I/O so cold launch renders the logged-in Xiaomi account, home name,
     * all cached devices, and scenes immediately (and even accepts immediate switch commands!).
     */
    fun hydrateFromLocalCache(
        cachedDevices: List<DeviceInfo>,
        cachedRoomNames: Map<String, String> = emptyMap(),
        cachedHomes: List<XiaomiHomeSummary> = emptyList(),
        cachedScenes: List<HomeScene> = emptyList(),
    ) {
        if (cachedHomes.isNotEmpty() && availableHomes.isEmpty()) {
            availableHomes = cachedHomes
        }
        for ((rid, rname) in cachedRoomNames) {
            discoveredRoomNames.putIfAbsent(rid, rname)
        }
        for (s in cachedScenes) {
            managedScenes.putIfAbsent(s.sceneId, s)
        }
        for (d in cachedDevices) {
            if (managedDevices.containsKey(d.id)) continue
            val spec = specResolver.resolveCachedByModel(d.model) ?: fallbackSpecFromModel(d.model)
            // Never seed stale cached `alarm` values into live driver state so an offline sensor or
            // transient prop-get failure during Phase-2 sync can NEVER re-trigger a phantom emergency siren!
            val safeCachedProps = LinkedHashMap(d.properties).apply { remove("alarm") }
            managedDevices[d.id] = MiotManagedDevice(
                did = d.id,
                name = d.name,
                roomId = d.roomId,
                model = d.model,
                spec = spec,
                online = d.online,
                lastProps = safeCachedProps,
                propertyLabels = d.propertyLabels,
            )
        }
    }

    override fun authHealth(): DriverAuthHealth = currentAuthHealth

    override fun cachedScenesSnapshot(): List<HomeScene> =
        managedScenes.values.filter { it.enabled }.sortedWith(compareBy({ it.roomId.orEmpty() }, { it.name }, { it.sceneId }))

    override suspend fun listScenes(): List<HomeScene> {
        val targetHome = activeHomeId ?: credentials.targetHomeId
        val scenes = fetchManualScenesBestEffort(targetHome)
        if (scenes != null) {
            managedScenes.clear()
            for (s in scenes) {
                managedScenes[s.sceneId] = s
            }
        }
        return cachedScenesSnapshot()
    }

    override suspend fun triggerScene(sceneId: String, nowMs: Long): Boolean {
        val cleanId = sceneId.trim()
        require(cleanId.isNotEmpty()) { "sceneId 不能为空" }
        val known = managedScenes[cleanId] ?: run {
            listScenes()
            managedScenes[cleanId]
        } ?: error("未在当前已选住宅找到该手动场景 ($cleanId)，已拒绝执行以防跨宅误触发")
        // Strictly reject triggering scenes outside the active Xiaomi Home when home scoping is active!
        if (!activeHomeId.isNullOrBlank() && known.homeId.isNotBlank() && known.homeId != activeHomeId) {
            error("拒绝跨住宅执行手动场景（场景归属住宅 ${known.homeId} != 当前住宅 $activeHomeId）")
        }
        // Try modern MIoT AppSceneService first; ONLY fall back to legacy `/scene/start` when the endpoint
        // explicitly reports method/action unsupported (NEVER on timeout or outcome-unknown error to prevent double-run!).
        val modernResp = callMiotApi(
            "/appgateway/miot/appsceneservice/AppSceneService/RunScene",
            buildJsonObject {
                put("scene_id", cleanId)
                put("trigger_key", "user.click")
            },
        )
        val modernCode = modernResp["code"]?.jsonPrimitive?.intOrNull ?: 0
        if (modernCode == 0) {
            return true
        }
        val isUnsupportedEndpoint = modernCode in setOf(-704040004, -704040005, -704040999, -1, -2)
        if (!isUnsupportedEndpoint) {
            error(
                MiotErrorCodes.formatError(
                    code = modernCode,
                    contextLabel = "米家手动场景触发失败 (${known.name})",
                    serverMsg = modernResp["message"]?.jsonPrimitive?.contentOrNull,
                ),
            )
        }
        val legacyResp = callMiotApi(
            "/scene/start",
            buildJsonObject {
                put("us_id", cleanId)
                put("key", "")
            },
        )
        val legacyCode = legacyResp["code"]?.jsonPrimitive?.intOrNull ?: 0
        if (legacyCode != 0) {
            error(
                MiotErrorCodes.formatError(
                    code = legacyCode,
                    contextLabel = "米家手动场景触发失败 (${known.name})",
                    serverMsg = legacyResp["message"]?.jsonPrimitive?.contentOrNull,
                ),
            )
        }
        return true
    }

    fun diagnosticDeviceSpecs(): List<MiotDeviceDiagnostic> =
        managedDevices.values.map { d ->
            MiotDeviceDiagnostic(
                did = d.did,
                name = d.name,
                roomId = d.roomId,
                model = d.model,
                specUrn = d.spec.urn,
                category = d.spec.category,
                online = d.online,
                writableProperties = d.spec.properties.values.filter { it.writable }.map {
                    val rangeStr = if (it.valueMin != null && it.valueMax != null) "[${it.valueMin.toInt()}..${it.valueMax.toInt()}]" else ""
                    "${it.canonicalName}(${it.siid}/${it.piid}${if (it.label.isNotEmpty()) ":${it.label}" else ""}$rangeStr)"
                }.sorted(),
                readableProperties = d.spec.properties.values.filter { it.readable }.map { "${it.canonicalName}(${it.siid}/${it.piid})" }.sorted(),
                actions = d.spec.actions.values.map { "${it.canonicalName}(${it.siid}/${it.aiid})" }.sorted(),
                currentProps = d.lastProps,
            )
        }.sortedWith(compareBy({ it.roomId }, { it.name }))

    override fun cachedDevicesSnapshot(): List<DeviceInfo> =
        managedDevices.values.map { it.toDeviceInfo() }.sortedBy { it.id }

    override fun discoveredRoomDisplayNames(): Map<String, String> = HashMap(discoveredRoomNames)

    override suspend fun listDevices(): List<DeviceInfo> {
        refreshDevicesFromCloud(includeScenesRefresh = true)
        return managedDevices.values.map { it.toDeviceInfo() }.sortedBy { it.id }
    }

    override suspend fun getDevice(deviceId: String): DeviceInfo? {
        val known = managedDevices[deviceId]
        if (known != null) {
            return refreshSingleDeviceProps(known).toDeviceInfo()
        }
        refreshDevicesFromCloud()
        return managedDevices[deviceId]?.toDeviceInfo()
    }

    override fun classifyCommandRisk(device: DeviceInfo, command: DeviceCommand): ActuationRisk {
        val base = classifyActuationRisk(device.category, command.property, command.value)
        if (device.category == DeviceCategory.LOCK) {
            val boolVal = (command.value as? JsonPrimitive)?.booleanOrNullCompat()
            return if (command.property == "locked" && boolVal == true) ActuationRisk.CONFIRM_RECOMMENDED else ActuationRisk.IRREVERSIBLE
        }
        return base
    }

    override suspend fun executeRaw(command: DeviceCommand, nowMs: Long): CommandReceipt {
        var dev = managedDevices[command.deviceId] ?: run {
            refreshDevicesFromCloud()
            managedDevices[command.deviceId] ?: throw MilocoException.DeviceNotFound(command.deviceId)
        }
        // Self-heal empty fallback specs on-demand (e.g., if initial boot occurred while offline)
        if (dev.spec.properties.isEmpty() && dev.spec.actions.isEmpty()) {
            val healed = specResolver.resolveByModel(dev.model)
            if (healed != null && (healed.properties.isNotEmpty() || healed.actions.isNotEmpty())) {
                dev = dev.copy(spec = healed)
                managedDevices[dev.did] = dev
            }
        }

        // Action-backed power control for IR air conditioners (`miir.aircondition.ir02`) & TVs (`xiaomi.tv.rmh1`)
        if (command.property == "on" && dev.spec.properties["on"] == null) {
            val wantOn = (command.value as? JsonPrimitive)?.booleanOrNullCompat()
            val actionKey = when (wantOn) {
                true -> "turn_on"
                false -> "turn_off"
                null -> null
            }
            val actBinding = actionKey?.let { dev.spec.actions[it] }
            if (actBinding != null) {
                val actionCode = callMiotAction(dev.did, actBinding, emptyList())
                if (actionCode == 1) {
                    asyncPendingWrites[dev.did to "on"] = AsyncPendingWrite(command.value, nowMs + ASYNC_WRITE_SETTLE_GRACE_MS)
                } else {
                    asyncPendingWrites.remove(dev.did to "on")
                }
                val prev = dev.lastProps["on"]
                val nextProps = LinkedHashMap(dev.lastProps).apply { put("on", command.value) }
                managedDevices[dev.did] = dev.copy(lastProps = nextProps)
                return CommandReceipt(
                    deviceId = dev.did,
                    property = command.property,
                    previousValue = prev,
                    newValue = command.value,
                    risk = classifyCommandRisk(dev.toDeviceInfo(), command),
                    executedAtMs = nowMs,
                )
            }
        }

        val multiGangWritable = dev.spec.properties.entries
            .filter { it.key.startsWith("switch_") && it.value.writable }
            .sortedBy { it.key }

        // Multi-gang wall switches (e.g., Xiaomi 3-gang switch): toggling semantic "on" switches all gangs together
        if (command.property == "on" && multiGangWritable.size >= 2) {
            val setPayload = buildJsonObject {
                put(
                    "params",
                    buildJsonArray {
                        for ((_, b) in multiGangWritable) {
                            add(
                                buildJsonObject {
                                    put("did", dev.did)
                                    put("siid", b.siid)
                                    put("piid", b.piid)
                                    put("value", denormalizeMiotWriteValue(b, command.value))
                                },
                            )
                        }
                    },
                )
            }
            val resp = callMiotApi("/miotspec/prop/set", setPayload)
            val topCode = resp["code"]?.jsonPrimitive?.intOrNull ?: 0
            if (topCode != 0) {
                error(
                    MiotErrorCodes.formatError(
                        code = topCode,
                        contextLabel = "米家多键开关执行被拒 (${dev.name})",
                        serverMsg = resp["message"]?.jsonPrimitive?.contentOrNull,
                    ),
                )
            }
            val resArr = resp["result"]?.jsonArray
            if (resArr.isNullOrEmpty()) {
                error("米家设备指令执行返回缺少 result 确认 (${dev.name})")
            }
            val failedItem = resArr.firstOrNull {
                !MiotErrorCodes.isWriteSuccessCode(it.jsonObject["code"]?.jsonPrimitive?.intOrNull ?: -1)
            }?.jsonObject
            if (failedItem != null) {
                val itemCode = failedItem["code"]?.jsonPrimitive?.intOrNull ?: -1
                error(MiotErrorCodes.formatError(itemCode, "米家多键开关执行失败 (${dev.name})"))
            }
            if (resArr.size < multiGangWritable.size) {
                error("米家多键开关返回确认数量不足 (${dev.name}: ${resArr.size}/${multiGangWritable.size})")
            }
            val hasExplicitCoords = resArr.all { el ->
                val obj = el.jsonObject
                obj["siid"]?.jsonPrimitive?.intOrNull != null && obj["piid"]?.jsonPrimitive?.intOrNull != null
            }
            val codeByCoord = if (hasExplicitCoords) {
                resArr.associate { el ->
                    val obj = el.jsonObject
                    (obj["siid"]!!.jsonPrimitive.intOrNull to obj["piid"]!!.jsonPrimitive.intOrNull) to
                        (obj["code"]?.jsonPrimitive?.intOrNull ?: -1)
                }
            } else {
                multiGangWritable.mapIndexed { idx, (_, b) ->
                    (b.siid to b.piid) to (resArr[idx].jsonObject["code"]?.jsonPrimitive?.intOrNull ?: -1)
                }.toMap()
            }
            // Codex #25: Verify EVERY requested gang explicitly returned a success code!
            val missingOrFailedGangs = multiGangWritable.filter { (_, b) ->
                val c = codeByCoord[b.siid to b.piid]
                c == null || !MiotErrorCodes.isWriteSuccessCode(c)
            }
            if (missingOrFailedGangs.isNotEmpty()) {
                val detail = missingOrFailedGangs.joinToString(", ") { (k, b) ->
                    "$k(siid=${b.siid},piid=${b.piid},code=${codeByCoord[b.siid to b.piid] ?: "missing"})"
                }
                error("米家多键开关部分键位未返回成功确认 (${dev.name}): $detail")
            }
            val prev = dev.lastProps["on"]
            val nextProps = LinkedHashMap(dev.lastProps)
            for ((k, b) in multiGangWritable) {
                nextProps[k] = command.value
                val itemCode = codeByCoord[b.siid to b.piid] ?: 0
                val graceMs = if (itemCode == 1) ASYNC_WRITE_SETTLE_GRACE_MS else 3_000L
                asyncPendingWrites[dev.did to k] = AsyncPendingWrite(command.value, nowMs + graceMs)
            }
            nextProps["on"] = command.value
            managedDevices[dev.did] = dev.copy(lastProps = nextProps)
            return CommandReceipt(
                deviceId = dev.did,
                property = command.property,
                previousValue = prev,
                newValue = command.value,
                risk = classifyCommandRisk(dev.toDeviceInfo(), command),
                executedAtMs = nowMs,
            )
        }

        // Curtain convenience: map semantic "on" to writable "position" (100% open / 0% closed)
        var targetPropName = command.property
        var desiredValue = command.value
        var binding = dev.spec.properties[targetPropName]
        if (binding == null && command.property == "on" && dev.spec.category == DeviceCategory.CURTAIN) {
            val posBinding = dev.spec.properties["position"]
            if (posBinding != null && posBinding.writable) {
                val wantOpen = (command.value as? JsonPrimitive)?.booleanOrNullCompat() ?: true
                targetPropName = "position"
                desiredValue = JsonPrimitive(if (wantOpen) 100 else 0)
                binding = posBinding
            }
        }

        if (binding == null) {
            val writableKeys = dev.spec.properties.values.filter { it.writable }.map { it.canonicalName }
            val hint = if (writableKeys.isEmpty()) {
                "暂未拉取到该型号规格，请点首页「刷新设备」重试"
            } else {
                "支持属性: ${writableKeys.joinToString(", ")}"
            }
            error("设备 '${dev.name}' (${dev.model}) 不支持语义属性 '${command.property}'（$hint）")
        }
        if (!binding.writable) {
            error("设备 '${dev.name}' 属性 '${command.property}' 为只读传感属性")
        }

        val setValue = denormalizeMiotWriteValue(binding, desiredValue)
        val setPayload = buildJsonObject {
            put(
                "params",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("did", dev.did)
                            put("siid", binding.siid)
                            put("piid", binding.piid)
                            put("value", setValue)
                        },
                    )
                },
            )
        }
        val resp = callMiotApi("/miotspec/prop/set", setPayload)
        val topCode = resp["code"]?.jsonPrimitive?.intOrNull ?: 0
        if (topCode != 0) {
            error(
                MiotErrorCodes.formatError(
                    code = topCode,
                    contextLabel = "米家云端拒绝执行指令 (${dev.name})",
                    serverMsg = resp["message"]?.jsonPrimitive?.contentOrNull,
                ),
            )
        }
        val firstResult = resp["result"]?.jsonArray?.firstOrNull()?.jsonObject
            ?: error("米家设备指令执行返回缺少 result 确认 (${dev.name})")
        val itemCode = firstResult["code"]?.jsonPrimitive?.intOrNull ?: -1
        if (!MiotErrorCodes.isWriteSuccessCode(itemCode)) {
            error(MiotErrorCodes.formatError(itemCode, "米家设备指令执行失败 (${dev.name} $targetPropName)"))
        }
        // Record a short write-barrier grace even for synchronous `code == 0` writes so an in-flight
        // `pollFastPropertyDeltas` started before `executeRaw` cannot overwrite the fresh value with stale
        // pre-command cloud telemetry and trigger a false 30-minute HumanOverride cooldown!
        val graceMs = if (itemCode == 1) ASYNC_WRITE_SETTLE_GRACE_MS else 3_000L
        asyncPendingWrites[dev.did to targetPropName] = AsyncPendingWrite(desiredValue, nowMs + graceMs)

        val prev = dev.lastProps[command.property]
        val nextProps = LinkedHashMap(dev.lastProps).apply {
            put(targetPropName, desiredValue)
            if (targetPropName == "position" && dev.spec.category == DeviceCategory.CURTAIN) {
                val posInt = (desiredValue as? JsonPrimitive)?.intOrNull ?: 0
                put("on", JsonPrimitive(posInt > 0))
            }
            if (targetPropName.startsWith("switch_") && multiGangWritable.size >= 2) {
                val anyOn = multiGangWritable.any { (k, _) ->
                    (this[k] as? JsonPrimitive)?.booleanOrNullCompat() == true
                }
                put("on", JsonPrimitive(anyOn))
            }
        }
        managedDevices[dev.did] = dev.copy(lastProps = nextProps)
        return CommandReceipt(
            deviceId = dev.did,
            property = command.property,
            previousValue = prev,
            newValue = command.value,
            risk = classifyCommandRisk(dev.toDeviceInfo(), command),
            executedAtMs = nowMs,
        )
    }

    /**
     * Polls live MIoT device property updates and translates state deltas into `PerceptEventInput`s.
     * Safety alarms immediately escalate to `Salience.SAFETY_ALERT`; locks & door contacts emit `URGENT`;
     * routine polled switch/light/sensor readings emit `PASSIVE` (preventing LLM wake storms during fast polling).
     */
    override suspend fun pollIncrementalEvents(nowMs: Long): List<PerceptEventInput> {
        val before = managedDevices.mapValues { it.value.lastProps }
        // Never block incremental safety-sensor polling on manual-scene catalog requests!
        refreshDevicesFromCloud(includeScenesRefresh = false, nowMs = nowMs)
        return diffManagedDevicesToEvents(before, nowMs)
    }

    /**
     * Lightweight fast property-delta poller: skips `/homeroom/gethome` & `/device_list_page` and polls
     * ONLY readable MIoT properties of online devices in isolated ~20-item chunks so a single slow BLE
     * sub-device never stalls the whole home! Falls back to full discovery if no devices are loaded yet.
     */
    override suspend fun pollFastPropertyDeltas(nowMs: Long): List<PerceptEventInput> {
        if (managedDevices.isEmpty()) {
            return pollIncrementalEvents(nowMs)
        }
        val before = managedDevices.mapValues { it.value.lastProps }
        val targets = managedDevices.values
            .filter { it.online }
            .mapNotNull { dev ->
                val readable = dev.spec.properties.values.filter { it.readable }
                if (readable.isEmpty()) null else dev to readable
            }
        if (targets.isEmpty()) return emptyList()

        // Group online devices into chunks of <= 20 unique (siid, piid) requests for fast, isolated batching
        val batches = ArrayList<List<Pair<MiotManagedDevice, List<MiotPropertyBinding>>>>()
        var curBatch = ArrayList<Pair<MiotManagedDevice, List<MiotPropertyBinding>>>()
        var curProps = 0
        for (item in targets) {
            val uniqueCount = item.second.distinctBy { it.siid to it.piid }.size
            if (curBatch.isNotEmpty() && curProps + uniqueCount > 20) {
                batches.add(curBatch)
                curBatch = ArrayList()
                curProps = 0
            }
            curBatch.add(item)
            curProps += uniqueCount
        }
        if (curBatch.isNotEmpty()) batches.add(curBatch)

        val sem = Semaphore(4)
        val succeededBatches = java.util.concurrent.atomic.AtomicInteger(0)
        val firstFailure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        coroutineScope {
            batches.map { batch ->
                async {
                    sem.withPermit {
                        val payload = buildJsonObject {
                            put(
                                "params",
                                buildJsonArray {
                                    for ((dev, bindings) in batch) {
                                        for (b in bindings.distinctBy { it.siid to it.piid }) {
                                            add(
                                                buildJsonObject {
                                                    put("did", dev.did)
                                                    put("siid", b.siid)
                                                    put("piid", b.piid)
                                                },
                                            )
                                        }
                                    }
                                },
                            )
                        }
                        val respResult = runCatching { callMiotApi("/miotspec/prop/get", payload) }
                        val resp = respResult.getOrElse { err ->
                            firstFailure.compareAndSet(null, err)
                            return@withPermit
                        }
                        succeededBatches.incrementAndGet()
                        val resultsByDid = HashMap<String, MutableList<JsonObject>>()
                        for (el in resp["result"]?.jsonArray.orEmpty()) {
                            val obj = el.jsonObject
                            val did = obj["did"]?.jsonPrimitive?.contentOrNull ?: continue
                            resultsByDid.computeIfAbsent(did) { ArrayList() }.add(obj)
                        }
                        for ((dev, bindings) in batch) {
                            val devResults = resultsByDid[dev.did] ?: continue
                            val syntheticResp = buildJsonObject {
                                put("result", buildJsonArray { devResults.forEach { add(it) } })
                            }
                            managedDevices.computeIfPresent(dev.did) { _, latestDev ->
                                val nextProps = LinkedHashMap<String, JsonElement>(latestDev.lastProps)
                                applyPropGetResult(bindings, syntheticResp, nextProps)
                                applyAsyncSettleGrace(latestDev.did, bindings, nextProps, nowMs)
                                if (nextProps != latestDev.lastProps) latestDev.copy(lastProps = nextProps) else latestDev
                            }
                        }
                    }
                }
            }.awaitAll()
        }
        if (batches.isNotEmpty() && succeededBatches.get() == 0) {
            throw (firstFailure.get() ?: IllegalStateException("MIoT fast property poll failed across all batches"))
        }
        return diffManagedDevicesToEvents(before, nowMs)
    }

    private fun diffManagedDevicesToEvents(
        before: Map<String, Map<String, JsonElement>>,
        nowMs: Long,
    ): List<PerceptEventInput> {
        val events = ArrayList<PerceptEventInput>()
        for ((did, cur) in managedDevices) {
            val prevProps = before[did]
            for ((propName, newVal) in cur.lastProps) {
                val isSafetyCategory = cur.spec.category in setOf(
                    DeviceCategory.SMOKE_DETECTOR,
                    DeviceCategory.GAS_DETECTOR,
                    DeviceCategory.WATER_LEAK_DETECTOR,
                )
                val isSafetyAlarm = isSafetyCategory &&
                    propName == "alarm" &&
                    ((newVal as? JsonPrimitive)?.booleanOrNull == true || (newVal as? JsonPrimitive)?.intOrNull?.let { it > 0 } == true)
                if (prevProps == null) {
                    if (!isSafetyAlarm) continue
                } else {
                    val oldVal = prevProps[propName]
                    if (oldVal == newVal) continue
                }
                val oldVal = prevProps?.get(propName)
                val isTelemetry = propName in setOf("temperature", "humidity", "co2", "pm25", "power_w", "appliance_temp")
                val isHighSalienceEntry = cur.spec.category in setOf(DeviceCategory.LOCK, DeviceCategory.CONTACT_SENSOR)
                val salience = when {
                    isSafetyAlarm -> Salience.SAFETY_ALERT
                    isHighSalienceEntry -> Salience.URGENT
                    else -> Salience.PASSIVE
                }
                events.add(
                    PerceptEventInput(
                        eventTimeMs = nowMs,
                        roomId = cur.roomId,
                        modality = if (isTelemetry) Modality.IOT_TELEMETRY else Modality.IOT_STATE,
                        salience = salience,
                        source = "miot_cloud",
                        summary = if (isSafetyAlarm) {
                            "米家安防传感器告警！${cur.name}($did).$propName = $newVal"
                        } else {
                            "米家设备状态更新 ${cur.name}($did).$propName: $oldVal -> $newVal"
                        },
                        payload = buildJsonObject {
                            put("device_id", did)
                            put("property", propName)
                            put("value", newVal)
                        },
                    ),
                )
            }
        }
        return events
    }

    private data class ScopedHomeDirectory(
        val selectedHomeId: String?,
        val allowedDids: Set<String>?,
        val didToRoom: Map<String, String>,
    )

    private fun applyPropGetResult(
        readableBindings: List<MiotPropertyBinding>,
        propResp: JsonObject?,
        targetProps: LinkedHashMap<String, JsonElement>,
    ) {
        for (resEl in propResp?.get("result")?.jsonArray.orEmpty()) {
            val rObj = resEl.jsonObject
            if ((rObj["code"]?.jsonPrimitive?.intOrNull ?: -1) != 0) continue
            val s = rObj["siid"]?.jsonPrimitive?.intOrNull ?: continue
            val p = rObj["piid"]?.jsonPrimitive?.intOrNull ?: continue
            val v = rObj["value"] ?: continue
            for (match in readableBindings) {
                if (match.siid == s && match.piid == p) {
                    targetProps[match.canonicalName] = normalizeMiotReadValue(match, v)
                }
            }
        }
        val switchKeys = readableBindings.map { it.canonicalName }.filter { it.startsWith("switch_") }
        if (switchKeys.size >= 2) {
            val anyOn = switchKeys.any { k ->
                (targetProps[k] as? JsonPrimitive)?.booleanOrNullCompat() == true
            }
            targetProps["on"] = JsonPrimitive(anyOn)
        }
    }

    private fun buildUniquePropGetPayload(did: String, readableBindings: List<MiotPropertyBinding>): JsonObject {
        val uniqueCoords = readableBindings.distinctBy { it.siid to it.piid }
        return buildJsonObject {
            put(
                "params",
                buildJsonArray {
                    for (b in uniqueCoords) {
                        add(
                            buildJsonObject {
                                put("did", did)
                                put("siid", b.siid)
                                put("piid", b.piid)
                            },
                        )
                    }
                },
            )
        }
    }

    private fun applyAsyncSettleGrace(
        did: String,
        readableBindings: List<MiotPropertyBinding>,
        targetProps: LinkedHashMap<String, JsonElement>,
        nowMs: Long,
    ) {
        var heldSwitch = false
        for (b in readableBindings) {
            val key = did to b.canonicalName
            val pending = asyncPendingWrites[key] ?: continue
            val observed = targetProps[b.canonicalName]
            when {
                observed == pending.expectedValue -> asyncPendingWrites.remove(key, pending)
                nowMs < pending.expiresAtMs -> {
                    targetProps[b.canonicalName] = pending.expectedValue
                    if (b.canonicalName.startsWith("switch_")) heldSwitch = true
                    if (b.canonicalName == "position") {
                        val posInt = (pending.expectedValue as? JsonPrimitive)?.intOrNull ?: 0
                        targetProps["on"] = JsonPrimitive(posInt > 0)
                    }
                }
                else -> asyncPendingWrites.remove(key, pending)
            }
        }
        if (heldSwitch) {
            val switchKeys = readableBindings.map { it.canonicalName }.filter { it.startsWith("switch_") }
            if (switchKeys.size >= 2) {
                val anyOn = switchKeys.any { k ->
                    (targetProps[k] as? JsonPrimitive)?.booleanOrNullCompat() == true
                }
                targetProps["on"] = JsonPrimitive(anyOn)
            }
        }
    }

    private suspend fun refreshSingleDeviceProps(
        dev: MiotManagedDevice,
        nowMs: Long = System.currentTimeMillis(),
    ): MiotManagedDevice {
        val readableBindings = dev.spec.properties.values.filter { it.readable }
        if (!dev.online || readableBindings.isEmpty()) return dev
        val getPayload = buildUniquePropGetPayload(dev.did, readableBindings)
        val propResp = callMiotApi("/miotspec/prop/get", getPayload)
        val topCode = propResp["code"]?.jsonPrimitive?.intOrNull ?: 0
        if (topCode != 0) {
            error("米家设备实时状态核验失败 (${dev.did}): code=$topCode")
        }
        val nextProps = LinkedHashMap<String, JsonElement>(dev.lastProps)
        applyPropGetResult(readableBindings, propResp, nextProps)
        applyAsyncSettleGrace(dev.did, readableBindings, nextProps, nowMs)
        return dev.copy(lastProps = nextProps).also { managedDevices[dev.did] = it }
    }

    private suspend fun fetchCloudDeviceList(): List<JsonObject>? {
        // Prefer `/v2/home/device_list_page` (includes `spec_type` & pagination); fall back to `/home/device_list`.
        val paged = runCatching {
            val all = ArrayList<JsonObject>()
            var nextStartDid: String? = null
            var pages = 0
            while (pages < 10) {
                pages += 1
                val reqObj = buildJsonObject {
                    put("get_split_device", true)
                    put("support_smart_home", true)
                    put("limit", 200)
                    if (!nextStartDid.isNullOrBlank()) {
                        put("start_did", nextStartDid)
                    }
                }
                val resp = callMiotApi("/v2/home/device_list_page", reqObj)
                val code = resp["code"]?.jsonPrimitive?.intOrNull ?: 0
                if (code != 0) return@runCatching null
                val resultObj = resp["result"]?.jsonObject ?: return@runCatching null
                val arr = resultObj["list"]?.jsonArray ?: return@runCatching null
                for (el in arr) {
                    all.add(el.jsonObject)
                }
                val hasMore = resultObj["has_more"]?.jsonPrimitive?.booleanOrNull == true
                val cursor = resultObj["next_start_did"]?.jsonPrimitive?.contentOrNull?.trim()
                if (!hasMore || cursor.isNullOrBlank() || cursor == nextStartDid) break
                nextStartDid = cursor
            }
            all.takeIf { it.isNotEmpty() }
        }.getOrNull()
        if (paged != null) return paged

        val devListResp = callMiotApi(
            "/home/device_list",
            buildJsonObject {
                put("getVirtualModel", false)
                put("getHuamiDevices", 0)
            },
        )
        val topCode = devListResp["code"]?.jsonPrimitive?.intOrNull ?: 0
        if (topCode != 0) {
            error("拉取米家设备列表失败: code=$topCode msg=${devListResp["message"]?.jsonPrimitive?.contentOrNull}")
        }
        return devListResp["result"]?.jsonObject?.get("list")?.jsonArray?.map { it.jsonObject }
    }

    private suspend fun refreshDevicesFromCloud(
        includeScenesRefresh: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val homeScope = fetchScopedHomeDirectoryBestEffort()
        val listArr = fetchCloudDeviceList()

        // Extract custom user-assigned sub-switch names from split child entries (e.g. `<parentDid>.s1`, `.s2`, `.s3`)
        // so multi-gang wall switches display real labels ("书房吸顶灯") instead of generic "左键/中键/右键"!
        val splitLabelsByParent = HashMap<String, MutableMap<Int, String>>()
        val parentObjects = ArrayList<JsonObject>()
        for (obj in listArr.orEmpty()) {
            val did = obj["did"]?.jsonPrimitive?.contentOrNull ?: continue
            val splitMatch = SPLIT_DID_REGEX.matchEntire(did)
            if (splitMatch != null) {
                val parentDid = splitMatch.groupValues[1]
                val splitIdx = splitMatch.groupValues[2].toIntOrNull()
                val splitName = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (splitIdx != null && splitIdx in 1..6 && splitName.isNotEmpty()) {
                    splitLabelsByParent.computeIfAbsent(parentDid) { LinkedHashMap() }[splitIdx] = splitName
                }
                continue
            }
            parentObjects.add(obj)
        }

        val scopedObjects = ArrayList<JsonObject>()
        val seenDids = HashSet<String>()
        for (obj in parentObjects) {
            val did = obj["did"]?.jsonPrimitive?.contentOrNull ?: continue
            // Strictly isolate to the single selected Xiaomi Home when multi-home metadata is present!
            if (homeScope.allowedDids != null && did !in homeScope.allowedDids) {
                continue
            }
            seenDids.add(did)
            scopedObjects.add(obj)
        }

        val sem = Semaphore(12)
        coroutineScope {
            scopedObjects.map { obj ->
                async {
                    sem.withPermit {
                        val did = obj["did"]?.jsonPrimitive?.contentOrNull ?: return@withPermit
                        val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: did
                        val model = obj["model"]?.jsonPrimitive?.contentOrNull ?: "unknown"
                        val localIp = obj["localip"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                        val mac = obj["mac"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                        if (localIp.isNotEmpty()) {
                            deviceNetworkMap[did] = MiotDeviceNetworkInfo(
                                did = did,
                                localIp = localIp,
                                mac = mac,
                                model = model,
                            )
                        }
                        val specType = obj["spec_type"]?.jsonPrimitive?.contentOrNull?.trim()
                        val isOnline = obj["isOnline"]?.jsonPrimitive?.booleanOrNull ?: true
                        val mappedRoom = homeScope.didToRoom[did]
                        val rawRoomId = obj["room_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val roomId = when {
                            mappedRoom != null -> mappedRoom
                            rawRoomId.isNotBlank() && !rawRoomId.all { it.isDigit() } -> rawRoomId
                            else -> inferRoomFromName(name)
                        }

                        val resolvedSpec = (if (!specType.isNullOrBlank()) {
                            specResolver.putModelUrnMapping(model, specType)
                            runCatching { specResolver.resolveByUrn(specType) }.getOrNull()
                        } else {
                            null
                        }) ?: runCatching { specResolver.resolveByModel(model) }.getOrNull()
                            ?: fallbackSpecFromModel(model)

                        val prevProps = managedDevices[did]?.lastProps.orEmpty()
                        val readableBindings = resolvedSpec.properties.values.filter { it.readable }
                        val fetchedProps = LinkedHashMap<String, JsonElement>(prevProps)
                        if (isOnline && readableBindings.isNotEmpty()) {
                            val getPayload = buildUniquePropGetPayload(did, readableBindings)
                            val propResp = runCatching { callMiotApi("/miotspec/prop/get", getPayload) }.getOrNull()
                            applyPropGetResult(readableBindings, propResp, fetchedProps)
                            applyAsyncSettleGrace(did, readableBindings, fetchedProps, nowMs)
                        }

                        val labels = buildPropertyLabels(name, resolvedSpec, splitLabelsByParent[did])

                        managedDevices[did] = MiotManagedDevice(
                            did = did,
                            name = name,
                            roomId = roomId,
                            model = model,
                            spec = resolvedSpec,
                            online = isOnline,
                            lastProps = fetchedProps,
                            propertyLabels = labels,
                        )
                    }
                }
            }.awaitAll()
        }

        if (listArr != null) {
            managedDevices.keys.retainAll(seenDids)
        }
        if (includeScenesRefresh) {
            runCatching { listScenes() }
        }
    }

    private suspend fun fetchScopedHomeDirectoryBestEffort(): ScopedHomeDirectory {
        var resp: JsonObject? = null
        repeat(2) { attempt ->
            val candidate = runCatching {
                callMiotApi(
                    "/homeroom/gethome",
                    buildJsonObject {
                        put("fg", false)
                        put("fetch_share", false)
                        put("fetch_share_dev", false)
                    },
                )
            }.getOrNull()
            if (candidate != null && (candidate["code"]?.jsonPrimitive?.intOrNull ?: 0) == 0) {
                resp = candidate
                return@repeat
            }
            if (attempt == 0) kotlinx.coroutines.delay(400L)
        }
        val validResp = resp ?: return lastHomeScope
            ?: error("拉取米家住宅房间目录 (/homeroom/gethome) 失败，为防多住宅串宅已拒绝放行全账号设备")

        data class ParsedHome(
            val homeId: String,
            val homeName: String,
            val allDids: Set<String>,
            val didToRoom: Map<String, String>,
            val roomNames: Map<String, String>,
            val latitude: Double?,
            val longitude: Double?,
            val address: String,
            val cityId: String,
        )

        val parsedHomes = ArrayList<ParsedHome>()
        val homeList = validResp["result"]?.jsonObject?.get("homelist")?.jsonArray.orEmpty()
        for (homeEl in homeList) {
            val hObj = homeEl.jsonObject
            val hId = hObj["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val hName = hObj["name"]?.jsonPrimitive?.contentOrNull?.trim()?.ifEmpty { null } ?: "我的家($hId)"
            val rawLat = hObj["latitude"]?.jsonPrimitive?.doubleOrNull
                ?: hObj["latitude"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
            val rawLon = hObj["longitude"]?.jsonPrimitive?.doubleOrNull
                ?: hObj["longitude"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
            val validGeo = rawLat != null && rawLon != null &&
                (kotlin.math.abs(rawLat) > 0.001 || kotlin.math.abs(rawLon) > 0.001) &&
                rawLat in -90.0..90.0 && rawLon in -180.0..180.0
            val address = hObj["address"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val cityId = hObj["city_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val homeDids = LinkedHashSet<String>()
            for (d in hObj["dids"]?.jsonArray.orEmpty()) {
                d.jsonPrimitive.contentOrNull?.let { homeDids.add(it) }
            }
            val roomMapping = HashMap<String, String>()
            val roomDisplay = HashMap<String, String>()
            for (roomEl in hObj["roomlist"]?.jsonArray.orEmpty()) {
                val rObj = roomEl.jsonObject
                val rawId = rObj["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val rawName = rObj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (rawName.isEmpty()) continue
                val (canonicalId, displayName) = canonicalizeRoomName(rawId, rawName)
                roomDisplay[canonicalId] = displayName
                for (didEl in rObj["dids"]?.jsonArray.orEmpty()) {
                    val did = didEl.jsonPrimitive.contentOrNull ?: continue
                    homeDids.add(did)
                    roomMapping[did] = canonicalId
                }
            }
            if (hId.isNotEmpty() || roomMapping.isNotEmpty()) {
                parsedHomes.add(
                    ParsedHome(
                        homeId = hId.ifEmpty { "default" },
                        homeName = hName,
                        allDids = homeDids,
                        didToRoom = roomMapping,
                        roomNames = roomDisplay,
                        latitude = if (validGeo) rawLat else null,
                        longitude = if (validGeo) rawLon else null,
                        address = address,
                        cityId = cityId,
                    ),
                )
            }
        }

        if (parsedHomes.isEmpty()) {
            val pinnedHomeId = credentials.targetHomeId ?: activeHomeId
            if (!pinnedHomeId.isNullOrBlank()) {
                return lastHomeScope ?: ScopedHomeDirectory(pinnedHomeId, emptySet(), emptyMap())
            }
            return lastHomeScope ?: ScopedHomeDirectory(null, null, emptyMap())
        }

        availableHomes = parsedHomes.map {
            XiaomiHomeSummary(
                homeId = it.homeId,
                homeName = it.homeName,
                deviceCount = it.allDids.size,
                latitude = it.latitude,
                longitude = it.longitude,
                address = it.address,
                cityId = it.cityId,
            )
        }
        val explicitTarget = credentials.targetHomeId?.trim()?.takeIf { it.isNotEmpty() }
        if (explicitTarget != null && parsedHomes.none { it.homeId == explicitTarget }) {
            // Fail closed: never silently leak devices from a different Xiaomi Home when a specific home was pinned!
            activeHomeId = explicitTarget
            discoveredRoomNames.clear()
            return ScopedHomeDirectory(
                selectedHomeId = explicitTarget,
                allowedDids = emptySet(),
                didToRoom = emptyMap(),
            ).also { lastHomeScope = it }
        }
        val chosen = parsedHomes.firstOrNull { it.homeId == explicitTarget }
            ?: parsedHomes.firstOrNull { it.homeId == activeHomeId }
            ?: parsedHomes.firstOrNull { it.allDids.isNotEmpty() }
            ?: parsedHomes.first()

        activeHomeId = chosen.homeId
        discoveredRoomNames.clear()
        discoveredRoomNames.putAll(chosen.roomNames)
        // Always pass chosen.allDids (even when empty) so an empty selected home NEVER leaks other homes' devices!
        return ScopedHomeDirectory(
            selectedHomeId = chosen.homeId,
            allowedDids = chosen.allDids,
            didToRoom = chosen.didToRoom,
        ).also { lastHomeScope = it }
    }

    private suspend fun callMiotApi(uriPath: String, dataObj: JsonObject): JsonObject {
        val nowMs = System.currentTimeMillis()
        transportOverride?.let { override ->
            val res = try {
                override.invoke(uriPath, dataObj)
            } catch (t: Throwable) {
                recordTransientError(t.message ?: t::class.simpleName ?: "网络请求异常", nowMs)
                throw t
            }
            val code = res["code"]?.jsonPrimitive?.intOrNull ?: 0
            if (MiotErrorCodes.explainMiotCode(code).isAuthFailure) {
                recordAuthExpired("小米云端返回认证错误 (code=$code)，请重新扫码授权", nowMs)
            } else if (code == 0) {
                recordAuthHealthy(nowMs)
            }
            return res
        }

        val hostPrefix = if (credentials.region.lowercase() == "cn" || credentials.region.isBlank()) "" else "${credentials.region.lowercase()}."
        val baseUrl = "https://${hostPrefix}api.io.mi.com/app$uriPath"
        val nonce = MiotCrypto.generateNonce()
        val encryptedMap = MiotCrypto.buildEncryptedParameters(
            method = "POST",
            uriPath = uriPath,
            dataJson = dataObj.toString(),
            ssecurityBase64 = credentials.ssecurity,
            nonceBase64 = nonce,
        )
        val formBuilder = FormBody.Builder()
        for ((k, v) in encryptedMap) formBuilder.add(k, v)

        val cookieHeader = listOf(
            "userId=${credentials.userId}",
            "yetAnotherServiceToken=${credentials.serviceToken}",
            "serviceToken=${credentials.serviceToken}",
            "locale=zh_CN",
            "timezone=GMT+08:00",
            "is_daylight=0",
            "dst_offset=0",
            "channel=MI_APP_STORE",
        ).joinToString("; ")

        val req = Request.Builder()
            .url(baseUrl)
            .header("User-Agent", XiaomiQrAuthClient.MIHOME_ANDROID_UA)
            .header("x-xiaomi-protocal-flag-cli", "PROTOCAL-HTTP2")
            .header("MIOT-ENCRYPT-ALGORITHM", "ENCRYPT-RC4")
            .header("Accept-Encoding", "identity")
            .header("Cookie", cookieHeader)
            .post(formBuilder.build())
            .build()

        val resp = try {
            XiaomiQrAuthClient.executeAsync(httpClient, req)
        } catch (t: Throwable) {
            recordTransientError("米家云端网络暂不可达 (${t.message ?: t::class.simpleName})", nowMs)
            throw t
        }
        if (!resp.isSuccessful) {
            if (MiotErrorCodes.isHttpAuthFailure(resp.code)) {
                recordAuthExpired("小米登录态已失效 (HTTP ${resp.code})，请重新扫码授权", nowMs)
            } else {
                recordTransientError("米家云端暂时异常 ($uriPath HTTP ${resp.code})", nowMs)
            }
            error("小米云端接口请求失败 ($uriPath HTTP ${resp.code}，若为 401 请重新扫码刷新会话)")
        }
        val decrypted = MiotCrypto.decryptResponseBody(resp.body, credentials.ssecurity, nonce)
        val obj = parser.parseToJsonElement(decrypted).jsonObject
        val topCode = obj["code"]?.jsonPrimitive?.intOrNull ?: 0
        if (MiotErrorCodes.explainMiotCode(topCode).isAuthFailure) {
            recordAuthExpired(MiotErrorCodes.formatError(topCode, "米家账号授权校验失败"), nowMs)
        } else if (topCode == 0) {
            recordAuthHealthy(nowMs)
        }
        return obj
    }

    private fun recordAuthHealthy(nowMs: Long) {
        currentAuthHealth = DriverAuthHealth(
            state = DriverAuthHealthState.OK,
            message = null,
            sinceMs = null,
            lastCheckedAtMs = nowMs,
        )
    }

    private fun recordTransientError(msg: String, nowMs: Long) {
        val prev = currentAuthHealth
        // Never downgrade a confirmed AUTH_EXPIRED back to TRANSIENT_ERROR until a real request succeeds!
        if (prev.state == DriverAuthHealthState.AUTH_EXPIRED) {
            currentAuthHealth = prev.copy(lastCheckedAtMs = nowMs)
            return
        }
        currentAuthHealth = DriverAuthHealth(
            state = DriverAuthHealthState.TRANSIENT_ERROR,
            message = msg,
            sinceMs = prev.sinceMs ?: nowMs,
            lastCheckedAtMs = nowMs,
        )
    }

    private fun recordAuthExpired(msg: String, nowMs: Long) {
        val prev = currentAuthHealth
        currentAuthHealth = DriverAuthHealth(
            state = DriverAuthHealthState.AUTH_EXPIRED,
            message = msg,
            sinceMs = if (prev.state == DriverAuthHealthState.AUTH_EXPIRED) prev.sinceMs ?: nowMs else nowMs,
            lastCheckedAtMs = nowMs,
        )
    }

    private suspend fun fetchManualScenesBestEffort(homeId: String?): List<HomeScene>? {
        val parsed = ArrayList<HomeScene>()
        // 1. Modern MIoT AppSceneService manual scene list (scene_type = 0 -> tap-to-run manual scene)
        val modern = runCatching {
            val req = buildJsonObject {
                if (!homeId.isNullOrBlank()) put("home_id", homeId)
            }
            callMiotApi("/appgateway/miot/appsceneservice/AppSceneService/GetSceneList", req)
        }.getOrNull()
        val modernArr = modern?.get("result")?.jsonObject?.get("scene_info_list")?.jsonArray
        if (modernArr != null) {
            for (el in modernArr) {
                val obj = el.jsonObject
                val sceneType = obj["scene_type"]?.jsonPrimitive?.intOrNull ?: 0
                val enable = obj["enable"]?.jsonPrimitive?.booleanOrNull ?: true
                // Only expose manual tap-to-run scenes (scene_type == 0), never background automation rules!
                if (sceneType != 0 || !enable) continue
                val sid = obj["scene_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val sName = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val sHome = obj["home_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (sid.isEmpty() || sName.isEmpty()) continue
                if (!homeId.isNullOrBlank() && sHome.isNotEmpty() && sHome != homeId) continue
                parsed.add(
                    HomeScene(
                        sceneId = sid,
                        name = sName,
                        homeId = sHome.ifEmpty { homeId.orEmpty() },
                        roomId = obj["room_id"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() && it != "0" },
                        enabled = true,
                        source = "miot",
                    ),
                )
            }
            return parsed
        }

        // 2. Fallback legacy `/scene/list` (`st_id = "30"` -> manual scenes)
        val legacy = runCatching {
            val req = buildJsonObject {
                put("st_id", "30")
                if (!homeId.isNullOrBlank()) put("home_id", homeId)
            }
            callMiotApi("/scene/list", req)
        }.getOrNull() ?: return null
        val legacyResult = legacy["result"]?.jsonObject ?: return null
        for ((_, v) in legacyResult) {
            val obj = v as? JsonObject ?: continue
            val sid = obj["us_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val sName = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val enable = obj["enable"]?.jsonPrimitive?.booleanOrNull ?: true
            val sHome = obj["home_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (sid.isEmpty() || sName.isEmpty() || !enable) continue
            // Fail closed on legacy list when home scoping is active and scene lacks verified home ownership!
            if (!homeId.isNullOrBlank() && (sHome.isEmpty() || sHome != homeId)) continue
            parsed.add(
                HomeScene(
                    sceneId = sid,
                    name = sName,
                    homeId = sHome.ifEmpty { homeId.orEmpty() },
                    enabled = true,
                    source = "miot",
                ),
            )
        }
        return parsed
    }

    private suspend fun callMiotAction(did: String, action: MiotActionBinding, inValues: List<JsonElement>): Int {
        val payload = buildJsonObject {
            put(
                "params",
                buildJsonObject {
                    put("did", did)
                    put("siid", action.siid)
                    put("aiid", action.aiid)
                    put(
                        "in",
                        buildJsonArray {
                            for (v in inValues) add(v)
                        },
                    )
                },
            )
        }
        val resp = callMiotApi("/miotspec/action", payload)
        val topCode = resp["code"]?.jsonPrimitive?.intOrNull ?: 0
        if (topCode != 0) {
            error(
                MiotErrorCodes.formatError(
                    code = topCode,
                    contextLabel = "米家云端动作执行被拒绝 ($did ${action.canonicalName})",
                    serverMsg = resp["message"]?.jsonPrimitive?.contentOrNull,
                ),
            )
        }
        val resObj = resp["result"]?.jsonObject
        val itemCode = resObj?.get("code")?.jsonPrimitive?.intOrNull ?: 0
        if (!MiotErrorCodes.isWriteSuccessCode(itemCode)) {
            error(MiotErrorCodes.formatError(itemCode, "米家设备动作执行失败 ($did ${action.canonicalName})"))
        }
        return itemCode
    }

    override suspend fun speakViaRoomSpeaker(roomId: String?, text: String): Boolean =
        speakViaRoomSpeakerDetailed(roomId = roomId, text = text, deviceId = null).spoken

    override suspend fun speakViaRoomSpeakerDetailed(
        roomId: String?,
        text: String,
        deviceId: String?,
        strictRoomMatch: Boolean,
    ): SpeakerSpeakResult {
        val clean = text.trim()
        if (clean.isEmpty()) return SpeakerSpeakResult(spoken = false)
        val onlineSpeakers = managedDevices.values
            .filter { it.online && it.spec.actions.containsKey("play_text") }
            .sortedBy { it.did }
        if (onlineSpeakers.isEmpty()) return SpeakerSpeakResult(spoken = false)

        val query = roomId?.trim().orEmpty()
        val matched = (if (!deviceId.isNullOrBlank()) onlineSpeakers.firstOrNull { it.did == deviceId.trim() } else null)
            ?: (if (query.isNotEmpty()) {
                val exactMatch = onlineSpeakers.firstOrNull { it.roomId.equals(query, ignoreCase = true) }
                    ?: onlineSpeakers.firstOrNull { spk ->
                        val disp = discoveredRoomNames[spk.roomId].orEmpty()
                        disp.isNotEmpty() && disp.equals(query, ignoreCase = true)
                    }
                if (strictRoomMatch) {
                    // Strict room isolation: NEVER allow substring cross-room bleed (e.g. "卧" matching "主卧"/"次卧")!
                    exactMatch
                } else {
                    exactMatch
                        ?: onlineSpeakers.firstOrNull { spk ->
                            val disp = discoveredRoomNames[spk.roomId].orEmpty()
                            disp.isNotEmpty() && (disp.contains(query, ignoreCase = true) || query.contains(disp, ignoreCase = true))
                        }
                        ?: onlineSpeakers.firstOrNull { spk ->
                            spk.name.contains(query, ignoreCase = true)
                        }
                }
            } else {
                null
            })
        // When strictRoomMatch=true (e.g. camera voice auto-reply), never spill a private reply into another room!
        val speaker = matched
            ?: if (strictRoomMatch && query.isNotEmpty()) {
                return SpeakerSpeakResult(spoken = false)
            } else {
                onlineSpeakers.firstOrNull { it.roomId == "living_room" } ?: onlineSpeakers.first()
            }

        val act = speaker.spec.actions["play_text"] ?: return SpeakerSpeakResult(spoken = false)
        callMiotAction(speaker.did, act, listOf(JsonPrimitive(clean)))
        return SpeakerSpeakResult(
            spoken = true,
            actualRoomId = speaker.roomId,
            speakerId = speaker.did,
            speakerName = speaker.name,
        )
    }

    private fun MiotManagedDevice.toDeviceInfo(): DeviceInfo {
        val writable = LinkedHashSet<String>()
        for (b in spec.properties.values) {
            if (b.writable) writable.add(b.canonicalName)
        }
        if (spec.actions.containsKey("turn_on") || spec.actions.containsKey("turn_off")) {
            writable.add("on")
        }
        if (spec.category == DeviceCategory.CURTAIN && spec.properties["position"]?.writable == true) {
            writable.add("on")
        }
        return DeviceInfo(
            id = did,
            name = name,
            roomId = roomId,
            category = spec.category,
            online = online,
            properties = lastProps,
            writableProperties = writable,
            model = model,
            propertyLabels = propertyLabels,
        )
    }

    companion object {
        internal const val ASYNC_WRITE_SETTLE_GRACE_MS: Long = 5_000L
        private val SPLIT_DID_REGEX = Regex("""^(.+?)\.s(\d+)$""")

        internal fun buildPropertyLabels(
            parentDeviceName: String,
            spec: ResolvedMiotDeviceSpec,
            splitNamesByNumber: Map<Int, String>?,
        ): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            val switchEntries = spec.properties.entries
                .filter { it.key.startsWith("switch_") }
                .sortedBy { it.key }
            // Xiaomi cloud split child DIDs typically use `<parentDid>.s<siid>` (e.g. `.s2`, `.s3`, `.s4`),
            // while some legacy models use 1-based index `.s1`, `.s2`. Match by `siid` first when applicable!
            val switchSiids = switchEntries.map { it.value.siid }.toSet()
            val useSiidLookup = !splitNamesByNumber.isNullOrEmpty() &&
                splitNamesByNumber.keys.any { it in switchSiids } &&
                (1 !in splitNamesByNumber.keys || 1 in switchSiids)

            for ((propKey, binding) in spec.properties) {
                if (propKey.startsWith("switch_")) {
                    val idx = propKey.removePrefix("switch_").toIntOrNull()
                    val rawCustom = if (useSiidLookup) {
                        splitNamesByNumber?.get(binding.siid)
                    } else {
                        idx?.let { splitNamesByNumber?.get(it) } ?: splitNamesByNumber?.get(binding.siid)
                    }
                    val cleanCustom = rawCustom?.let { stripRedundantParentPrefix(it, parentDeviceName) }
                        ?.takeIf { it.isNotBlank() }
                    val finalLabel = cleanCustom ?: binding.label.takeIf { it.isNotBlank() }
                    if (finalLabel != null) {
                        out[propKey] = finalLabel
                    }
                } else if (binding.label.isNotBlank()) {
                    out[propKey] = binding.label
                }
            }
            return out
        }

        internal fun stripRedundantParentPrefix(splitName: String, parentName: String): String {
            var s = splitName.trim()
            val p = parentName.trim()
            if (p.isNotEmpty() && s.length > p.length + 1) {
                for (sep in listOf("-", " - ", "_", " ", "·")) {
                    if (s.startsWith("$p$sep")) {
                        s = s.removePrefix("$p$sep").trim()
                        break
                    }
                    if (s.endsWith("$sep$p")) {
                        s = s.removeSuffix("$sep$p").trim()
                        break
                    }
                }
            }
            return s
        }
        internal fun inferRoomFromName(name: String): String = when {
            "玄关" in name || "入户" in name || "门锁" in name -> "entryway"
            "厨房" in name || "灶" in name || "烟" in name -> "kitchen"
            "卧" in name -> "bedroom"
            else -> "living_room"
        }

        internal fun canonicalizeRoomName(rawId: String, rawName: String): Pair<String, String> = when {
            "玄关" in rawName || "入户" in rawName || "门厅" in rawName -> "entryway" to rawName
            rawName == "客厅" -> "living_room" to rawName
            "厨房" in rawName -> "kitchen" to rawName
            rawName == "主卧" || rawName == "卧室" -> "bedroom" to rawName
            else -> {
                val slug = rawId.filter { it.isLetterOrDigit() }.ifEmpty {
                    rawName.hashCode().toUInt().toString(16)
                }
                "room_$slug" to rawName
            }
        }

        internal fun normalizeMiotReadValue(binding: MiotPropertyBinding, raw: JsonElement): JsonElement {
            val prim = raw as? JsonPrimitive ?: return raw
            return when (binding.canonicalName) {
                "brightness" -> {
                    val v = prim.doubleOrNull
                    val vmax = binding.valueMax
                    if (v != null && vmax != null && vmax > 100.0) {
                        val pct = ((v / vmax) * 100.0).roundToInt().coerceIn(1, 100)
                        JsonPrimitive(pct)
                    } else {
                        raw
                    }
                }
                "presence" -> {
                    val b = prim.booleanOrNullCompat()
                    if (b != null) JsonPrimitive(b) else prim.intOrNull?.let { JsonPrimitive(it > 0) } ?: raw
                }
                "open" -> {
                    // MIoT-Spec-v2 `contact-state`: true = magnet in contact (door CLOSED), false = separated (door OPEN)
                    val b = prim.booleanOrNullCompat()
                    if (b != null && binding.propSlug == "contact-state") JsonPrimitive(!b) else raw
                }
                "alarm" -> {
                    val b = prim.booleanOrNullCompat()
                    if (b != null) JsonPrimitive(b) else prim.intOrNull?.let { JsonPrimitive(it > 0) } ?: raw
                }
                else -> raw
            }
        }

        internal fun denormalizeMiotWriteValue(binding: MiotPropertyBinding, desired: JsonElement): JsonElement {
            val prim = desired as? JsonPrimitive ?: return desired
            val isIntFormat = binding.format in setOf("uint8", "uint16", "uint32", "int8", "int16", "int32")
            if (isIntFormat && prim.booleanOrNull != null) {
                return JsonPrimitive(if (prim.booleanOrNull == true) 1 else 0)
            }
            val num = prim.doubleOrNull
            if (num != null) {
                val vmin = binding.valueMin
                val vmax = binding.valueMax
                if (binding.canonicalName == "brightness" && vmax != null && vmax > 100.0) {
                    val scaled = if (num <= 100.0) (num / 100.0) * vmax else num
                    val clamped = scaled.coerceIn(vmin ?: 1.0, vmax)
                    return if (isIntFormat) JsonPrimitive(clamped.roundToInt()) else JsonPrimitive(clamped)
                }
                if (vmin != null && vmax != null) {
                    val clamped = num.coerceIn(vmin, vmax)
                    return if (isIntFormat) JsonPrimitive(clamped.roundToInt()) else JsonPrimitive(clamped)
                }
            }
            return desired
        }

        private fun fallbackSpecFromModel(model: String): ResolvedMiotDeviceSpec {
            val lower = model.lowercase()
            val cat = when {
                "light" in lower || "lamp" in lower -> DeviceCategory.LIGHT
                "aircondition" in lower || "ac" in lower -> DeviceCategory.AIR_CONDITIONER
                "lock" in lower -> DeviceCategory.LOCK
                "tv" in lower -> DeviceCategory.TELEVISION
                "smoke" in lower || "gas" in lower -> DeviceCategory.SMOKE_DETECTOR
                "weather" in lower || "ht" in lower -> DeviceCategory.CLIMATE_SENSOR
                listOf("oven", "microwave", "steamer", "cooker", "kettle", "dispenser", "fryer").any { it in lower } ->
                    DeviceCategory.KITCHEN_APPLIANCE
                else -> DeviceCategory.POWER_PLUG
            }
            // Fail-Closed when MIoT-Spec URN resolution is unavailable: never fabricate writable `(siid=2, piid=1)` bindings!
            return ResolvedMiotDeviceSpec(
                urn = "urn:miot-spec-v2:device:fallback:0:$model:1",
                category = cat,
                properties = emptyMap(),
            )
        }
    }
}
