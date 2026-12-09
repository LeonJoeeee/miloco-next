package com.miloco.core.server

import com.miloco.core.domain.CommandOutcome
import com.miloco.core.domain.DreamingReport
import com.miloco.core.domain.EpisodeRecord
import com.miloco.core.domain.HomeScene
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.OverviewStatus
import com.miloco.core.domain.WorldSummaryView
import com.miloco.core.fusion.WsEvent
import com.miloco.core.storage.MilocoStore
import java.io.Closeable
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

@Serializable
data class CompanionPairingCredentials(
    val hostBaseUrl: String,
    val certFp: String,
    val bearerToken: String,
    val sessionId: String,
    val memberId: String,
    val role: MemberRole,
    val isPersonalDevice: Boolean,
    val homeId: String,
    val approvalPrivateKeyPkcs8Base64: String? = null,
    val usesHardwareKeystoreApprovalKey: Boolean = false,
) {
    override fun toString(): String =
        "CompanionPairingCredentials(hostBaseUrl=$hostBaseUrl, memberId=$memberId, role=$role, certFp=$certFp, bearerToken=***, approvalKey=***)"
}

data class ParsedPairingQrPayload(
    val pairingId: String,
    val sixDigitCode: String,
    val pairingSecret: String,
    val certFp: String,
    val hostBaseUrl: String?,
)

/**
 * Pure Kotlin `OkHttp` Companion Client pinned strictly to the Home Host's SPKI `certFp`.
 * Used by personal phones (`COMPANION_CLIENT` mode, 0 background services) to control devices,
 * ask Butler, stream `/ws?since_seq=...` updates, and approve `PendingApproval` locks via `BiometricPrompt`.
 */
class MilocoPinnedCompanionClient(
    val credentials: CompanionPairingCredentials,
    private val httpClient: OkHttpClient = HostSecurityManager.buildPinnedOkHttpClient(credentials.certFp),
) {
    private val baseUrl = credentials.hostBaseUrl.trim().trimEnd('/')
    // Model-backed requests may use the engine's full two-minute inference budget.
    private val inferenceClient by lazy { httpClient.newBuilder().readTimeout(3, TimeUnit.MINUTES).build() }

    suspend fun fetchOverview(): OverviewStatus {
        val raw = getJson("/api/overview")
        return MilocoStore.json.decodeFromString(OverviewStatus.serializer(), raw)
    }

    suspend fun fetchWorld(): WorldSummaryView {
        val raw = getJson("/api/world")
        return MilocoStore.json.decodeFromString(WorldSummaryView.serializer(), raw)
    }

    suspend fun fetchDreamingReport(): DreamingReport =
        MilocoStore.json.decodeFromString<DreamingReport>(getJson("/api/dreaming/last"))

    suspend fun runDreaming(): DreamingReport =
        MilocoStore.json.decodeFromString<DreamingReport>(postJson("/api/dreaming/run", "{}", inferenceClient))

    suspend fun resolveDreamingSuggestion(suggestionId: String, action: String): DreamingReport {
        val id = java.net.URLEncoder.encode(suggestionId, "UTF-8").replace("+", "%20")
        val body = MilocoStore.json.encodeToString(DreamingSuggestionActionRequest.serializer(), DreamingSuggestionActionRequest(action))
        return MilocoStore.json.decodeFromString<DreamingReport>(postJson("/api/dreaming/suggestions/$id/resolve", body))
    }

    suspend fun fetchScenes(): List<HomeScene> {
        val raw = getJson("/api/scenes")
        return MilocoStore.json.decodeFromString(
            kotlinx.serialization.builtins.ListSerializer(HomeScene.serializer()),
            raw,
        )
    }

    suspend fun triggerScene(sceneId: String): Boolean {
        val encoded = java.net.URLEncoder.encode(sceneId, "UTF-8").replace("+", "%20")
        postJson("/api/scenes/$encoded/trigger", "{}")
        return true
    }

    suspend fun executeDeviceCommand(
        deviceId: String,
        property: String,
        value: JsonElement,
        adultPin: String? = null,
    ): CommandOutcome {
        val body = MilocoStore.json.encodeToString(
            DeviceCommandRequest.serializer(),
            DeviceCommandRequest(
                property = property,
                value = value,
                humanApproved = !adultPin.isNullOrBlank(),
                adultPin = adultPin,
            ),
        )
        val raw = postJson("/api/devices/$deviceId/command", body)
        return MilocoStore.json.decodeFromString(CommandOutcome.serializer(), raw)
    }

    suspend fun confirmPendingApproval(
        approvalToken: String,
        biometricSignatureBase64: String? = null,
        adultPin: String? = null,
    ): CommandOutcome {
        val body = MilocoStore.json.encodeToString(
            ApprovalConfirmRequest.serializer(),
            ApprovalConfirmRequest(
                memberId = credentials.memberId,
                adultPin = adultPin,
                biometricSignatureBase64 = biometricSignatureBase64,
            ),
        )
        val raw = postJson("/api/approvals/$approvalToken/confirm", body)
        return MilocoStore.json.decodeFromString(CommandOutcome.serializer(), raw)
    }

    fun signApprovalWithSoftwareKey(approvalToken: String): String {
        val pkcs8B64 = credentials.approvalPrivateKeyPkcs8Base64
            ?: error("当前伴随凭证未包含软件签名私钥（需通过 Android Keystore BiometricPrompt CryptoObject 硬件签名）")
        val privBytes = Base64.getDecoder().decode(pkcs8B64)
        val privKey = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(privBytes))
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(privKey)
        signer.update(HostSecurityManager.buildApprovalSigningPayload(approvalToken, credentials.sessionId))
        return Base64.getEncoder().encodeToString(signer.sign())
    }

    suspend fun askButler(requestText: String): EpisodeRecord {
        val body = MilocoStore.json.encodeToString(ButlerAskRequest.serializer(), ButlerAskRequest(requestText))
        val raw = postJson("/api/butler/ask", body, inferenceClient)
        return MilocoStore.json.decodeFromString(EpisodeRecord.serializer(), raw)
    }

    /**
     * Connects incremental WebSocket `/ws?since_seq=...` sending `Authorization: Bearer <token>`
     * strictly inside HTTP headers (zero token ever placed in URL query parameters).
     */
    fun connectLiveWebSocket(
        sinceSeq: Long? = null,
        onWsEvent: (WsEvent) -> Unit,
        onFailure: (String) -> Unit = {},
    ): Closeable {
        val wsBase = baseUrl
            .replaceFirst("^https://".toRegex(RegexOption.IGNORE_CASE), "wss://")
            .replaceFirst("^http://".toRegex(RegexOption.IGNORE_CASE), "ws://")
        val query = if (sinceSeq != null) "?since_seq=$sinceSeq" else ""
        val req = Request.Builder()
            .url("$wsBase/ws$query")
            .header("Authorization", "Bearer ${credentials.bearerToken}")
            .build()
        val ws = httpClient.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    runCatching { MilocoStore.json.decodeFromString(WsEvent.serializer(), text) }
                        .onSuccess(onWsEvent)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    onFailure(t.message ?: "WebSocket 连接中断")
                }
            },
        )
        return Closeable { runCatching { ws.close(1000, "closed") } }
    }

    fun close() {
        runCatching { httpClient.dispatcher.executorService.shutdown() }
        runCatching { httpClient.connectionPool.evictAll() }
    }

    private suspend fun getJson(path: String): String {
        val req = Request.Builder()
            .url("$baseUrl$path")
            .header("Authorization", "Bearer ${credentials.bearerToken}")
            .get()
            .build()
        val (code, body) = executeOkHttpAsync(httpClient, req)
        if (code !in 200..299) {
            throw IllegalStateException(extractErrorMessage(code, body))
        }
        return body
    }

    private suspend fun postJson(path: String, jsonBody: String, client: OkHttpClient = httpClient): String {
        val req = Request.Builder()
            .url("$baseUrl$path")
            .header("Authorization", "Bearer ${credentials.bearerToken}")
            .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val (code, body) = executeOkHttpAsync(client, req)
        if (code !in 200..299) {
            throw IllegalStateException(extractErrorMessage(code, body))
        }
        return body
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        suspend fun pairWithHost(
            hostBaseUrl: String,
            expectedCertFp: String,
            pairingId: String,
            sixDigitCode: String,
            pairingSecret: String,
            deviceName: String,
            hardwareKeystorePublicKeySpkiBase64: String? = null,
        ): CompanionPairingCredentials {
            val cleanBase = hostBaseUrl.trim().trimEnd('/')
            require(cleanBase.startsWith("https://", ignoreCase = true)) {
                "局域网配对必须通过 HTTPS/TLS 加密端点（如 https://192.168.31.10:18443）"
            }
            val generatedSoftwareKeyPair: KeyPair? = if (hardwareKeystorePublicKeySpkiBase64 == null) {
                KeyPairGenerator.getInstance("EC").apply {
                    initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
                }.generateKeyPair()
            } else {
                null
            }
            val pubKeySpkiB64 = hardwareKeystorePublicKeySpkiBase64
                ?: Base64.getEncoder().encodeToString(generatedSoftwareKeyPair!!.public.encoded)

            val pinnedClient = HostSecurityManager.buildPinnedOkHttpClient(expectedCertFp)
            val reqJson = MilocoStore.json.encodeToString(
                PairExchangeRequest.serializer(),
                PairExchangeRequest(
                    pairingId = pairingId.trim(),
                    pairingSecret = pairingSecret.trim(),
                    sixDigitCode = sixDigitCode.trim(),
                    deviceName = deviceName.trim(),
                    approvalPublicKeySpkiBase64 = pubKeySpkiB64,
                ),
            )
            val req = Request.Builder()
                .url("$cleanBase/api/pair/exchange")
                .post(reqJson.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val (code, body) = executeOkHttpAsync(pinnedClient, req)
            if (code !in 200..299) {
                throw IllegalStateException(extractErrorMessage(code, body))
            }
            val parsed = MilocoStore.json.decodeFromString(PairExchangeResponse.serializer(), body)
            return CompanionPairingCredentials(
                hostBaseUrl = cleanBase,
                certFp = parsed.certFp,
                bearerToken = parsed.bearerToken,
                sessionId = parsed.sessionId,
                memberId = parsed.memberId,
                role = parsed.role,
                isPersonalDevice = parsed.isPersonalDevice,
                homeId = parsed.homeId,
                approvalPrivateKeyPkcs8Base64 = generatedSoftwareKeyPair?.let {
                    Base64.getEncoder().encodeToString(it.private.encoded)
                },
                usesHardwareKeystoreApprovalKey = hardwareKeystorePublicKeySpkiBase64 != null,
            )
        }

        fun parsePairingQrUri(rawUri: String): ParsedPairingQrPayload {
            val uri = URI(rawUri.trim())
            require(uri.scheme == "miloco" && uri.host == "pair") {
                "不是有效的 Miloco 配对二维码 (miloco://pair?...)"
            }
            val params = HashMap<String, String>()
            for (part in uri.rawQuery.orEmpty().split('&')) {
                if ('=' !in part) continue
                val k = URLDecoder.decode(part.substringBefore('='), StandardCharsets.UTF_8.name())
                val v = URLDecoder.decode(part.substringAfter('='), StandardCharsets.UTF_8.name())
                params[k] = v
            }
            val pid = params["pid"].orEmpty()
            val code = params["code"].orEmpty()
            val secret = params["secret"].orEmpty()
            val fp = params["fp"].orEmpty()
            require(pid.isNotEmpty() && code.isNotEmpty() && secret.isNotEmpty() && fp.length == 64) {
                "配对二维码参数不完整"
            }
            return ParsedPairingQrPayload(
                pairingId = pid,
                sixDigitCode = code,
                pairingSecret = secret,
                certFp = fp,
                hostBaseUrl = params["host"]?.takeIf { it.isNotBlank() },
            )
        }

        private fun extractErrorMessage(code: Int, body: String): String {
            val msg = runCatching {
                MilocoStore.json.parseToJsonElement(body).jsonObject["error"]?.jsonPrimitive?.content
            }.getOrNull()
            return if (!msg.isNullOrBlank()) "HTTP $code: $msg" else "HTTP $code: $body"
        }

        private suspend fun executeOkHttpAsync(client: OkHttpClient, request: Request): Pair<Int, String> =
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
                                val text = runCatching { resp.body?.string().orEmpty() }.getOrDefault("")
                                if (cont.isActive) cont.resume(resp.code to text)
                            }
                        }
                    },
                )
            }
    }
}
