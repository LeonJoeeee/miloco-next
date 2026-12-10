package com.miloco.core.server

import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.CameraSpec
import com.miloco.core.domain.CommandActor
import com.miloco.core.domain.DecisionTrace
import com.miloco.core.domain.DeviceCommand
import com.miloco.core.domain.DisturbanceSensitivity
import com.miloco.core.domain.DreamingReport
import com.miloco.core.domain.HouseMode
import com.miloco.core.domain.HouseholdProfile
import com.miloco.core.domain.KV_LAST_DREAMING_REPORT
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.MemoryTier
import com.miloco.core.domain.MilocoException
import com.miloco.core.domain.Modality
import com.miloco.core.domain.PerceptEventInput
import com.miloco.core.domain.ScheduledReminder
import com.miloco.core.domain.SemanticWatchRule
import com.miloco.core.domain.SpeakerSpeakResult
import com.miloco.core.domain.WakeReason
import com.miloco.core.ear.EarAgent
import com.miloco.core.ear.EarRoute
import com.miloco.core.ear.EarTurnResult
import com.miloco.core.fusion.AcousticMeterSnapshot
import com.miloco.core.fusion.AcousticSegment
import com.miloco.core.fusion.AcousticTriggerKind
import com.miloco.core.fusion.AdaptiveAcousticGate
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.fusion.SimulationScenario
import com.miloco.core.fusion.WsEvent
import com.miloco.core.harness.AnonymizedEpisodeExporter
import com.miloco.core.harness.ButlerHarness
import com.miloco.core.harness.ScriptedButlerBackend
import com.miloco.core.inference.NativeHardwareProfile
import com.miloco.core.storage.HomeSnapshot
import com.miloco.core.storage.MilocoStore
import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.engine.ConnectorType
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.origin
import io.ktor.server.request.contentType
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.receiveText
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writeStringUtf8
import java.util.concurrent.Semaphore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.util.AttributeKey
import io.ktor.utils.io.toByteArray
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

@Serializable
data class DeviceCommandRequest(
    val property: String,
    val value: JsonElement,
    val actor: CommandActor = CommandActor.Resident("member_owner"),
    val humanApproved: Boolean = false,
    val adultPin: String? = null,
    val reason: String? = null,
)

@Serializable
data class ApprovalConfirmRequest(
    val memberId: String = "member_owner",
    val adultPin: String? = null,
    val biometricSignatureBase64: String? = null,
)

@Serializable
data class HouseModeRequest(val mode: HouseMode)

@Serializable
data class PerceptionPausedRequest(val paused: Boolean)

@Serializable
data class DisturbanceSensitivityRequest(val sensitivity: DisturbanceSensitivity)

@Serializable
data class MemoryConfirmRequest(
    val editedContent: String? = null,
    val promoteToConfirmed: Boolean = true,
)

@Serializable
data class ThermalUpdateRequest(val tempCelsius: Float, val isCharging: Boolean = true)

@Serializable
data class ButlerAskRequest(
    val request: String,
    val inputChannel: ButlerInputChannel = ButlerInputChannel.TEXT_CHAT,
    val sourceRoomId: String? = null,
    val clientRequestId: String? = null,
    val reasoningEffort: String? = null,
)

@Serializable
data class CameraAccessUpdateRequest(
    val enabled: Boolean,
    val audioListening: Boolean = false,
)

@Serializable
data class CameraLiveStatusDto(
    val cameraId: String,
    val name: String,
    val roomId: String,
    val did: String = "",
    val model: String = "",
    val enabled: Boolean = false,
    val audioListening: Boolean = false,
    val online: Boolean = true,
    val shutterClosed: Boolean = false,
    val connected: Boolean = false,
    val protocol: String = "",
    val codec: String = "",
    val lastFrameAtMs: Long? = null,
    val error: String? = null,
)

@Serializable
data class AiEngineSettingsDto(
    val primaryModel: String,
    val fallbackModels: List<String> = emptyList(),
    val availableModels: List<String> = listOf("mimo-v2.6-pro", "mimo-v2.6-flash", "gpt-6.1-terra", "glm-5.4", "deepseek-v4.1-flash"),
    val reasoningEffort: String = "auto",
    val disturbanceSensitivity: DisturbanceSensitivity = DisturbanceSensitivity.BALANCED,
    val zeroEgress: Boolean = false,
    val allowKeyframeEgress: Boolean = false,
    val asrEngine: String = "local-sensevoice",
    val gatewayBaseUrl: String = "",
    val customGatewayConfigured: Boolean = false,
    val nativeActiveAccelerator: String = "",
    val nativeModelLoaded: String = "",
    val mtmdAudioReady: Boolean = false,
    val mtmdVisionReady: Boolean = false,
    val mtpSpeculativeReady: Boolean = false,
    val fastQaEnabled: Boolean = false,
    val hostMicDevice: String = "",
)

@Serializable
data class DecisionsOverviewDto(
    val fastQaEnabled: Boolean = false,
    val hardware: NativeHardwareProfile? = null,
    val acousticMeter: AcousticMeterSnapshot? = null,
    val traces: List<DecisionTrace> = emptyList(),
)

@Serializable
data class AiEngineSettingsUpdateDto(
    val primaryModel: String? = null,
    val reasoningEffort: String? = null,
    val disturbanceSensitivity: DisturbanceSensitivity? = null,
    val zeroEgress: Boolean? = null,
    val allowKeyframeEgress: Boolean? = null,
    val gatewayBaseUrl: String? = null,
    val gatewayApiKey: String? = null,
    val resetGatewayToDefault: Boolean = false,
)

@Serializable
data class SpeakerTestRequest(
    val roomId: String? = null,
    val deviceId: String? = null,
    val text: String,
)

@Serializable
data class ProfileLocationUpdateRequest(
    val city: String = "",
    val district: String = "",
    val resetToMiotAuto: Boolean = false,
)

@Serializable
data class WebLoginRequest(
    val passcode: String,
    val deviceName: String = "Web-Browser",
)

@Serializable
data class MemoryNoteRequest(val note: String, val roomId: String? = null, val expiresAt: String? = null)

@Serializable
data class DreamingSuggestionActionRequest(val action: String)

@Serializable
data class ProposalStatusUpdateRequest(val status: String)

private val PrincipalAttrKey = AttributeKey<AuthenticatedPrincipal>("MilocoPrincipal")

/**
 * Headless embedded `Ktor Netty` server (`:core-server`).
 *
 * Supports dual connectors:
 * - `127.0.0.1:1830` local host loopback connector;
 * - `0.0.0.0:18443` `PKCS12` self-signed TLS connector (`enableLanTls = true`) for SPKI-pinned Companion phones
 *   and LAN/Tailscale MCP clients, guarded by route-level Bearer Token + `MemberRole` RBAC.
 */
class MilocoHttpServer(
    private val milocoEngine: MilocoEngine,
    private val butlerHarness: ButlerHarness = ButlerHarness(milocoEngine, ScriptedButlerBackend()),
    val miotBridge: MiotBridgeManager = MiotBridgeManager(milocoEngine),
    val mcpTokenRegistry: McpTokenRegistry = McpTokenRegistry(
        mapOf(McpTokenRegistry.generateRandomToken("mlc_admin_") to MemberRole.ADMIN),
    ),
    val securityManager: HostSecurityManager = HostSecurityManager(milocoEngine.store, mcpTokenRegistry),
    private val delegationVerifier: A2ADelegationVerifier = A2ADelegationVerifier(),
    private val frameBytesLookup: (suspend (cameraId: String, frameId: String) -> ByteArray?)? = null,
    private val frameEvictedCheck: ((cameraId: String, frameId: String) -> Boolean)? = null,
    private val onTlsIdentityReloadRequested: (suspend () -> Unit)? = null,
    private val webUiResourceBase: String? = null,
    private val webPasscodeSha256: String? = null,
    private val cameraLiveStatusProvider: (suspend () -> List<CameraLiveStatusDto>)? = null,
    private val cameraAccessUpdater: (suspend (cameraId: String, enabled: Boolean, audioListening: Boolean) -> CameraLiveStatusDto)? = null,
    private val cameraLiveSnapshotProvider: (suspend (cameraId: String) -> ByteArray?)? = null,
    private val audioTranscribeHandler: (suspend (bytes: ByteArray, contentType: String) -> String)? = null,
    private val sharedAcousticGate: AdaptiveAcousticGate = AdaptiveAcousticGate(),
    private val ambientAudioSegmentHandler: (suspend (roomId: String, sourceId: String, segment: AcousticSegment) -> Unit)? = null,
    private val enableDebugAudio: Boolean = false,
    private val aiSettingsProvider: (suspend () -> AiEngineSettingsDto)? = null,
    private val aiSettingsUpdater: (suspend (AiEngineSettingsUpdateDto) -> AiEngineSettingsDto)? = null,
    private val speakerTestHandler: (suspend (roomId: String?, deviceId: String?, text: String) -> SpeakerSpeakResult)? = null,
    private val memberPhotoReader: (suspend (memberId: String) -> ByteArray?)? = null,
    private val memberPhotoWriter: (suspend (memberId: String, rawBytes: ByteArray) -> String)? = null,
    private val memberPhotoDeleter: (suspend (memberId: String) -> Boolean)? = null,
    private val onActiveWsCountChanged: ((Int) -> Unit)? = null,
    private val earAgent: EarAgent? = null,
    private val earBackgroundScope: kotlinx.coroutines.CoroutineScope? = null,
    private val host: String = "127.0.0.1",
    private val port: Int = 1830,
    private val enableLanTls: Boolean = false,
    private val tlsHost: String = "0.0.0.0",
    private val tlsPort: Int = 18443,
    private val requireApiBearerAuth: Boolean = enableLanTls,
) {
    private var server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>? = null

    fun start(wait: Boolean = false) {
        if (server != null) return
        val tlsMaterial = if (enableLanTls) {
            runBlocking { securityManager.ensureInitialized() }
        } else {
            runBlocking { securityManager.ensureSessionsLoaded() }
            null
        }
        server = embeddedServer(
            Netty,
            environment = applicationEnvironment(),
            configure = {
                if (this@MilocoHttpServer.port >= 0) {
                    connector {
                        this.host = this@MilocoHttpServer.host
                        this.port = this@MilocoHttpServer.port
                    }
                }
                if (enableLanTls && tlsMaterial != null) {
                    sslConnector(
                        keyStore = tlsMaterial.keyStore,
                        keyAlias = tlsMaterial.keyAlias,
                        keyStorePassword = { tlsMaterial.passwordChars.clone() },
                        privateKeyPassword = { tlsMaterial.passwordChars.clone() },
                    ) {
                        this.host = this@MilocoHttpServer.tlsHost
                        this.port = this@MilocoHttpServer.tlsPort
                    }
                }
            },
        ) {
            configureMilocoModule(
                engine = milocoEngine,
                harness = butlerHarness,
                miotBridge = miotBridge,
                mcpTokenRegistry = mcpTokenRegistry,
                securityManager = securityManager,
                delegationVerifier = delegationVerifier,
                frameBytesLookup = frameBytesLookup,
                frameEvictedCheck = frameEvictedCheck,
                onTlsIdentityReloadRequested = onTlsIdentityReloadRequested,
                webUiResourceBase = webUiResourceBase,
                webPasscodeSha256 = webPasscodeSha256,
                cameraLiveStatusProvider = cameraLiveStatusProvider,
                cameraAccessUpdater = cameraAccessUpdater,
                cameraLiveSnapshotProvider = cameraLiveSnapshotProvider,
                audioTranscribeHandler = audioTranscribeHandler,
                sharedAcousticGate = sharedAcousticGate,
                ambientAudioSegmentHandler = ambientAudioSegmentHandler,
                enableDebugAudio = enableDebugAudio,
                aiSettingsProvider = aiSettingsProvider,
                aiSettingsUpdater = aiSettingsUpdater,
                speakerTestHandler = speakerTestHandler,
                memberPhotoReader = memberPhotoReader,
                memberPhotoWriter = memberPhotoWriter,
                memberPhotoDeleter = memberPhotoDeleter,
                onActiveWsCountChanged = onActiveWsCountChanged,
                earAgent = earAgent,
                earBackgroundScope = earBackgroundScope,
                requireApiBearerAuth = requireApiBearerAuth,
            )
        }.start(wait = wait)
    }

    fun boundPorts(): List<Int> =
        runCatching { runBlocking { server?.engine?.resolvedConnectors()?.map { it.port }.orEmpty() } }
            .getOrDefault(emptyList())

    fun boundHttpsPort(): Int? =
        runCatching {
            runBlocking {
                server?.engine?.resolvedConnectors()?.firstOrNull { it.type == ConnectorType.HTTPS }?.port
            }
        }.getOrNull()

    fun stop(gracePeriodMillis: Long = 500, timeoutMillis: Long = 1_500) {
        server?.stop(gracePeriodMillis, timeoutMillis)
        server = null
    }
}

fun Application.configureMilocoModule(
    engine: MilocoEngine,
    harness: ButlerHarness = ButlerHarness(engine, ScriptedButlerBackend()),
    miotBridge: MiotBridgeManager = MiotBridgeManager(engine),
    mcpTokenRegistry: McpTokenRegistry = McpTokenRegistry(
        mapOf(McpTokenRegistry.generateRandomToken("mlc_admin_") to MemberRole.ADMIN),
    ),
    securityManager: HostSecurityManager = HostSecurityManager(engine.store, mcpTokenRegistry),
    delegationVerifier: A2ADelegationVerifier = A2ADelegationVerifier(),
    frameBytesLookup: (suspend (cameraId: String, frameId: String) -> ByteArray?)? = null,
    frameEvictedCheck: ((cameraId: String, frameId: String) -> Boolean)? = null,
    onTlsIdentityReloadRequested: (suspend () -> Unit)? = null,
    webUiResourceBase: String? = null,
    webPasscodeSha256: String? = null,
    cameraLiveStatusProvider: (suspend () -> List<CameraLiveStatusDto>)? = null,
    cameraAccessUpdater: (suspend (cameraId: String, enabled: Boolean, audioListening: Boolean) -> CameraLiveStatusDto)? = null,
    cameraLiveSnapshotProvider: (suspend (cameraId: String) -> ByteArray?)? = null,
    audioTranscribeHandler: (suspend (bytes: ByteArray, contentType: String) -> String)? = null,
    sharedAcousticGate: AdaptiveAcousticGate = AdaptiveAcousticGate(),
    ambientAudioSegmentHandler: (suspend (roomId: String, sourceId: String, segment: AcousticSegment) -> Unit)? = null,
    enableDebugAudio: Boolean = false,
    aiSettingsProvider: (suspend () -> AiEngineSettingsDto)? = null,
    aiSettingsUpdater: (suspend (AiEngineSettingsUpdateDto) -> AiEngineSettingsDto)? = null,
    speakerTestHandler: (suspend (roomId: String?, deviceId: String?, text: String) -> SpeakerSpeakResult)? = null,
    memberPhotoReader: (suspend (memberId: String) -> ByteArray?)? = null,
    memberPhotoWriter: (suspend (memberId: String, rawBytes: ByteArray) -> String)? = null,
    memberPhotoDeleter: (suspend (memberId: String) -> Boolean)? = null,
    onActiveWsCountChanged: ((Int) -> Unit)? = null,
    earAgent: EarAgent? = null,
    earBackgroundScope: kotlinx.coroutines.CoroutineScope? = null,
    requireApiBearerAuth: Boolean = false,
) {
    val activeWsClients = AtomicInteger(0)
    val mjpegStreamSemaphore = Semaphore(4)
    install(ContentNegotiation) {
        json(MilocoStore.json)
    }
    install(WebSockets)
    installOfficialMilocoMcp(harness = harness, tokenRegistry = mcpTokenRegistry)

    // Fail-Closed Route-level Bearer/Cookie Token + MemberRole RBAC gate across ALL non-`/mcp` endpoints!
    intercept(ApplicationCallPipeline.Plugins) {
        val rawPath = call.request.uri.substringBefore('?')
        val normalizedPath = normalizeAndDecodeHttpPath(rawPath)
        if (normalizedPath == null) {
            call.respond(HttpStatusCode.BadRequest, buildJsonObject { put("error", "malformed request path") })
            finish()
            return@intercept
        }
        val method = call.request.httpMethod
        if (normalizedPath == "/mcp") {
            return@intercept
        }
        val isStaticWebShell = webUiResourceBase != null && method == HttpMethod.Get && (
            normalizedPath == "/" ||
                normalizedPath == "/index.html" ||
                normalizedPath == "/manifest.json" ||
                normalizedPath == "/icon.svg" ||
                normalizedPath.startsWith("/assets/")
            )
        if (
            isStaticWebShell ||
            (normalizedPath == "/api/health" && method == HttpMethod.Get) ||
            (normalizedPath == "/api/pair/exchange" && method == HttpMethod.Post) ||
            (normalizedPath == "/api/auth/status" && method == HttpMethod.Get) ||
            (normalizedPath == "/api/auth/login" && method == HttpMethod.Post)
        ) {
            return@intercept
        }

        val authHdr = call.request.headers[HttpHeaders.Authorization]
        val cookieToken = call.request.cookies[WEB_SESSION_COOKIE]?.trim()?.takeIf { it.isNotEmpty() }
        val effectiveAuthHdr = authHdr ?: cookieToken?.let { "Bearer $it" }
        val remoteHost = call.request.origin.remoteAddress
        val isLoopback = remoteHost == "127.0.0.1" || remoteHost == "::1" || remoteHost == "0:0:0:0:0:0:0:1"
        val passcodeRequired = !webPasscodeSha256.isNullOrBlank() && !isLoopback

        val defaultAdminMemberId: suspend () -> String = {
            engine.worldSummary().roster.members.firstOrNull { it.role == MemberRole.ADMIN }?.id ?: "member_owner"
        }

        val sessionAudioRead = method == HttpMethod.Get && normalizedPath.startsWith("/api/audio/")
        val principal = securityManager.authenticateBearerHeader(effectiveAuthHdr)
            ?: if (!requireApiBearerAuth && !passcodeRequired && !sessionAudioRead && effectiveAuthHdr.isNullOrBlank()) {
                AuthenticatedPrincipal(
                    sessionId = "loopback_unauth_compat",
                    memberId = defaultAdminMemberId(),
                    role = MemberRole.ADMIN,
                    isPersonalDevice = false,
                )
            } else {
                call.respond(
                    HttpStatusCode.Unauthorized,
                    buildJsonObject { put("error", "需要有效的会话认证 (Bearer Token 或浏览器登录会话)") },
                )
                finish()
                return@intercept
            }

        if (!isRouteAllowedForRole(normalizedPath, method, principal.role)) {
            call.respond(
                HttpStatusCode.Forbidden,
                buildJsonObject { put("error", "RBAC 权限不足：当前角色 ${principal.role} 禁止访问 $method $normalizedPath") },
            )
            finish()
            return@intercept
        }
        call.attributes.put(PrincipalAttrKey, principal)
    }

    routing {
        if (webUiResourceBase != null) {
            get("/") { serveWebResource(call, webUiResourceBase, "index.html") }
            get("/index.html") { serveWebResource(call, webUiResourceBase, "index.html") }
            get("/manifest.json") { serveWebResource(call, webUiResourceBase, "manifest.json") }
            get("/icon.svg") { serveWebResource(call, webUiResourceBase, "icon.svg") }
            get("/assets/{file}") {
                val f = call.parameters["file"].orEmpty()
                if (f.isEmpty() || '/' in f || '\\' in f || ".." in f) {
                    call.respond(HttpStatusCode.BadRequest, buildJsonObject { put("error", "invalid asset") })
                } else {
                    serveWebResource(call, webUiResourceBase, "assets/$f")
                }
            }
        }

        get("/api/auth/status") {
            val remoteHost = call.request.origin.remoteAddress
            val isLoopback = remoteHost == "127.0.0.1" || remoteHost == "::1" || remoteHost == "0:0:0:0:0:0:0:1"
            val cookieToken = call.request.cookies[WEB_SESSION_COOKIE]?.trim()?.takeIf { it.isNotEmpty() }
            val authHdr = call.request.headers[HttpHeaders.Authorization] ?: cookieToken?.let { "Bearer $it" }
            val principal = securityManager.authenticateBearerHeader(authHdr)
            val passcodeRequired = !webPasscodeSha256.isNullOrBlank() && !isLoopback
            val authenticated = principal != null || (!requireApiBearerAuth && !passcodeRequired && authHdr.isNullOrBlank())
            call.respond(
                buildJsonObject {
                    put("authenticated", authenticated)
                    put("passcodeRequired", passcodeRequired)
                    put("role", (principal?.role ?: MemberRole.ADMIN).name)
                },
            )
        }

        post("/api/auth/login") {
            val expectedHash = webPasscodeSha256?.trim().orEmpty()
            if (expectedHash.isEmpty()) {
                call.respond(HttpStatusCode.OK, buildJsonObject { put("ok", true) })
                return@post
            }
            val req = runCatching { call.receive<WebLoginRequest>() }.getOrNull()
            if (req == null || MilocoStore.sha256Hex(req.passcode.trim()) != expectedHash) {
                call.respond(HttpStatusCode.Unauthorized, buildJsonObject { put("error", "主机访问口令错误") })
                return@post
            }
            val (_, token) = securityManager.issueWebBrowserSession(deviceName = req.deviceName.ifBlank { "Web-Browser" })
            call.response.cookies.append(
                Cookie(
                    name = WEB_SESSION_COOKIE,
                    value = token,
                    httpOnly = true,
                    path = "/",
                    extensions = mapOf("SameSite" to "Lax"),
                ),
            )
            call.respond(HttpStatusCode.OK, buildJsonObject { put("ok", true) })
        }
        get("/api/health") {
            val ov = engine.overview()
            val world = engine.worldSummary()
            val fp = securityManager.currentCertFingerprint()
            val nowMs = System.currentTimeMillis()
            val lastPoll = engine.lastExternalPollAtMs
            val livenessState = when {
                ov.hostRunState != com.miloco.core.domain.HostRunState.HOME_HOST -> "STANDBY"
                ov.perceptionPaused -> "PAUSED"
                lastPoll != null && (nowMs - lastPoll) > 5 * 60_000L -> "STALLED"
                else -> "OK"
            }
            call.respond(
                buildJsonObject {
                    put("status", "ok")
                    put("livenessState", livenessState)
                    put("service", "miloco3-android-headless")
                    put("engine", "ktor-netty")
                    put("homeId", world.topology.homeId)
                    put("homeEpoch", ov.homeEpoch)
                    put("hostInstanceId", ov.hostInstanceId)
                    put("certFp", fp)
                },
            )
        }

        get("/api/overview") {
            val principal = call.requirePrincipal(requireApiBearerAuth)
            respondGuarded(call) {
                val ov = engine.overview()
                if (principal.role.canApproveIrreversible) ov else ov.copy(pendingApprovals = emptyList())
            }
        }

        get("/api/world") {
            call.requirePrincipal(requireApiBearerAuth)
            respondGuarded(call) { engine.worldSummary() }
        }

        post("/api/house-mode") {
            call.requirePrincipal(requireApiBearerAuth)
            respondGuarded(call) {
                val req = call.receive<HouseModeRequest>()
                engine.setHouseMode(req.mode)
                buildJsonObject { put("ok", true); put("houseMode", req.mode.name) }
            }
        }

        get("/api/scenes") {
            call.requirePrincipal(requireApiBearerAuth)
            respondGuarded(call) {
                val cached = engine.cachedScenes()
                if (cached.isNotEmpty()) cached else runCatching { engine.listScenes() }.getOrDefault(emptyList())
            }
        }

        post("/api/scenes/{id}/trigger") {
            val principal = call.requirePrincipal(requireApiBearerAuth)
            respondGuarded(call) {
                val sceneId = call.parameters["id"].orEmpty()
                val actor = if (principal.sessionId == "loopback_unauth_compat") {
                    CommandActor.Resident("member_owner")
                } else {
                    CommandActor.Resident(principal.memberId)
                }
                val triggered = engine.executeScene(sceneId = sceneId, actor = actor)
                buildJsonObject {
                    put("ok", true)
                    put("sceneId", triggered.sceneId)
                    put("name", triggered.name)
                }
            }
        }

        post("/api/devices/{id}/command") {
            val principal = call.requirePrincipal(requireApiBearerAuth)
            respondGuarded(call) {
                val deviceId = call.parameters["id"] ?: throw MilocoException.DeviceNotFound("")
                val req = call.receive<DeviceCommandRequest>()
                val effectiveActor = if (principal.sessionId == "loopback_unauth_compat") {
                    req.actor
                } else {
                    CommandActor.Resident(principal.memberId)
                }
                engine.executeDeviceCommand(
                    command = DeviceCommand(
                        deviceId = deviceId,
                        property = req.property,
                        value = req.value,
                        actor = effectiveActor,
                        humanApproved = req.humanApproved,
                        reason = req.reason,
                    ),
                    adultPin = req.adultPin,
                )
            }
        }

        get("/api/approvals") {
            val principal = call.requirePrincipal(requireApiBearerAuth)
            respondGuarded(call) {
                if (principal.role.canApproveIrreversible) engine.overview().pendingApprovals else emptyList()
            }
        }

        post("/api/approvals/{token}/confirm") {
            val principal = call.requirePrincipal(requireApiBearerAuth)
            respondGuarded(call) {
                val token = call.parameters["token"].orEmpty()
                val req = call.receive<ApprovalConfirmRequest>()
                val primaryAdmin = engine.worldSummary().roster.members.firstOrNull { it.role == MemberRole.ADMIN }?.id ?: "member_owner"
                val rawMemberId = if (principal.sessionId == "loopback_unauth_compat") req.memberId else principal.memberId
                val effectiveMemberId = if (engine.worldSummary().roster.findMember(rawMemberId) != null) {
                    rawMemberId
                } else if (principal.role == MemberRole.ADMIN) {
                    primaryAdmin
                } else {
                    rawMemberId
                }
                val cryptographicallyVerifiedBiometric = securityManager.verifyPersonalApprovalSignature(
                    sessionId = principal.sessionId,
                    approvalToken = token,
                    biometricSignatureBase64 = req.biometricSignatureBase64,
                )
                engine.confirmPendingApproval(
                    token = token,
                    approvingMemberId = effectiveMemberId,
                    adultPin = req.adultPin,
                    personalBiometricVerified = cryptographicallyVerifiedBiometric,
                )
            }
        }

        get("/api/events") {
            respondGuarded(call) {
                val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 500) ?: 80
                engine.recentEvents(limit)
            }
        }

        post("/api/events") {
            respondGuarded(call) {
                val input = call.receive<PerceptEventInput>()
                val ev = engine.ingestEvent(input)
                buildJsonObject {
                    put("ok", true)
                    put("swallowedOrDropped", ev == null)
                    if (ev != null) put("ingestSeq", ev.ingestSeq)
                }
            }
        }

        get("/api/triggers") {
            respondGuarded(call) {
                val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 200) ?: 30
                engine.recentWakes(limit)
            }
        }

        post("/api/trigger/tick") {
            respondGuarded(call) { engine.runButlerWakePass(WakeReason.ManualTick) }
        }

        get("/api/overrides") {
            respondGuarded(call) {
                val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 200) ?: 50
                engine.recentOverrides(limit)
            }
        }

        post("/api/thermal") {
            respondGuarded(call) {
                val req = call.receive<ThermalUpdateRequest>()
                val stage = engine.updateBatteryThermalState(req.tempCelsius, req.isCharging)
                buildJsonObject { put("ok", true); put("thermalStage", stage.name) }
            }
        }

        post("/api/simulate") {
            respondGuarded(call) {
                val scenario = call.receive<SimulationScenario>()
                engine.runSimulation(scenario)
            }
        }

        get("/api/snapshot/export") {
            respondGuardedText(call) {
                val handover = call.request.queryParameters["handover"]?.toBooleanStrictOrNull() ?: false
                val snap = engine.exportSnapshot(handoverDecommission = handover)
                MilocoStore.json.encodeToString(HomeSnapshot.serializer(), snap)
            }
        }

        post("/api/snapshot/import") {
            respondGuarded(call) {
                val raw = call.receiveText()
                val verified = MilocoStore.decodeVerifiedSnapshot(raw)
                engine.importSnapshot(verified.snapshot, legacyMaskedCameraIds = verified.legacyMaskedCameraIds)
                buildJsonObject { put("ok", true) }
            }
        }

        post("/api/butler/ask") {
            val principal = call.requirePrincipal(requireApiBearerAuth)
            val req = call.receive<ButlerAskRequest>()
            if (!req.inputChannel.isAppChat) {
                call.respond(HttpStatusCode.BadRequest, buildJsonObject {
                    put("error", "此入口接受文字对话和交互语音，房间麦克风请使用 /ws/audio-in")
                })
                return@post
            }
            respondGuarded(call) {
                val ep = if (earAgent != null) {
                    val roomId = req.sourceRoomId?.trim()?.takeIf { it.isNotEmpty() } ?: "room_default"
                    val isAdult = principal.role.canApproveIrreversible
                    val res = earAgent.chat(
                        userText = req.request,
                        roomId = roomId,
                        backgroundScope = earBackgroundScope,
                        allowAdminCommands = principal.role == MemberRole.ADMIN,
                        includePrivateMemory = isAdult,
                    )
                    val record = EarServerAdapter.toEpisodeRecord(
                        result = res,
                        userPrompt = req.request,
                        accelerator = harness.fastQaHardwareProfile()?.activeAccelerator.orEmpty(),
                    )
                    if (isAdult) {
                        engine.store.saveEpisode(record)
                    }
                    record
                } else {
                    harness.askButler(
                        userRequest = req.request,
                        callerRole = principal.role,
                        reasoningEffortOverride = req.reasoningEffort,
                        inputChannel = req.inputChannel,
                        sourceRoomId = req.sourceRoomId,
                        clientRequestId = req.clientRequestId,
                    )
                }
                // Enforce adult-only audit/engineering trace boundary: CHILD/GUEST never receive household event
                // snapshots, internal reasoning traces, raw tool outputs, or evidence frame references!
                if (principal.role.canApproveIrreversible) {
                    ep
                } else {
                    ep.copy(
                        stepTraces = emptyList(),
                        turnContextPreview = null,
                        contextBreakdown = null,
                        decisionTrace = null,
                        evidenceFrameRefs = emptyList(),
                    )
                }
            }
        }

        get("/api/weather") {
            respondGuarded(call) {
                val force = call.request.queryParameters["refresh"]?.equals("true", ignoreCase = true) == true
                val profile = engine.store.getKv<HouseholdProfile>(ButlerHarness.KV_HOUSEHOLD_PROFILE)
                val egress = engine.worldSummary().egressPolicy
                val snap = if (profile != null && profile.hasLocationConfigured()) {
                    harness.weatherService.getOrRefreshHomeWeather(
                        store = engine.store,
                        profile = profile,
                        egressPolicy = egress,
                        forceRefresh = force,
                    )
                } else {
                    val activeHome = miotBridge.activeMiotDriverRef()?.activeHomeSummary()
                    if (activeHome != null && activeHome.latitude != null && activeHome.longitude != null) {
                        harness.weatherService.syncHomeLocationFromMiot(
                            store = engine.store,
                            homeName = activeHome.homeName,
                            latitude = activeHome.latitude,
                            longitude = activeHome.longitude,
                            rawAddress = activeHome.address,
                            egressPolicy = egress,
                        )
                    } else {
                        null
                    }
                }
                if (snap != null) {
                    MilocoStore.json.encodeToJsonElement(
                        com.miloco.core.domain.HouseholdWeatherSnapshot.serializer(),
                        snap,
                    )
                } else {
                    buildJsonObject { put("available", false) }
                }
            }
        }

        get("/api/profile") {
            respondGuarded(call) {
                engine.store.getKv<HouseholdProfile>(ButlerHarness.KV_HOUSEHOLD_PROFILE) ?: HouseholdProfile()
            }
        }

        post("/api/profile") {
            respondGuarded(call) {
                val incoming = call.receive<HouseholdProfile>()
                val removedIds = mutableListOf<String>()
                val merged = engine.store.updateHouseholdProfile { cur ->
                    val sanitizedMembers = incoming.members.mapNotNull { m ->
                        val cleanName = m.name.trim()
                        if (cleanName.isEmpty()) return@mapNotNull null
                        val cleanId = m.id.trim().takeIf { MEMBER_ID_SAFE_REGEX.matches(it) }
                            ?: "m_${MilocoStore.sha256Hex(cleanName).take(8)}"
                        val prev = cur.members.firstOrNull { it.id == cleanId }
                        m.copy(
                            id = cleanId,
                            name = cleanName,
                            nickname = m.nickname.trim(),
                            relationTag = m.relationTag.trim(),
                            appearanceNotes = m.appearanceNotes.trim(),
                            bio = m.bio.trim(),
                            preferences = prev?.preferences.orEmpty(),
                            linkedDeviceTag = m.linkedDeviceTag.trim(),
                            referencePhotoId = m.referencePhotoId?.takeIf { it.isNotBlank() } ?: prev?.referencePhotoId,
                        )
                    }.distinctBy { it.id }
                    val keptIds = sanitizedMembers.map { it.id }.toSet()
                    removedIds.addAll(cur.members.map { it.id }.filterNot { it in keptIds })
                    incoming.copy(
                        members = sanitizedMembers,
                        locationCity = incoming.locationCity.ifBlank { cur.locationCity },
                        locationDistrict = incoming.locationDistrict.ifBlank { cur.locationDistrict },
                        locationLatitude = incoming.locationLatitude ?: cur.locationLatitude,
                        locationLongitude = incoming.locationLongitude ?: cur.locationLongitude,
                        locationTimezone = incoming.locationTimezone.ifBlank { cur.locationTimezone },
                        locationSource = incoming.locationSource.ifBlank { cur.locationSource },
                    )
                }
                removedIds.forEach { id -> runCatching { memberPhotoDeleter?.invoke(id) } }
                merged
            }
        }

        post("/api/profile/location") {
            respondGuarded(call) {
                val req = call.receive<ProfileLocationUpdateRequest>()
                val egress = engine.worldSummary().egressPolicy
                if (req.resetToMiotAuto) {
                    val activeHome = miotBridge.activeMiotDriverRef()?.activeHomeSummary()
                    engine.store.updateHouseholdProfile { it.copy(locationSource = "") }
                    engine.store.deleteKv(com.miloco.core.harness.WeatherService.KV_HOUSEHOLD_WEATHER)
                    if (activeHome != null && activeHome.latitude != null && activeHome.longitude != null) {
                        harness.weatherService.syncHomeLocationFromMiot(
                            store = engine.store,
                            homeName = activeHome.homeName,
                            latitude = activeHome.latitude,
                            longitude = activeHome.longitude,
                            rawAddress = activeHome.address,
                            egressPolicy = egress,
                        )
                    }
                } else {
                    val q = listOf(req.city.trim(), req.district.trim()).filter { it.isNotEmpty() }.joinToString(" ")
                    require(q.isNotEmpty()) { "请输入城市名称" }
                    val geo = harness.weatherService.resolveLocation(q, allowRemoteLookup = !egress.zeroEgress)
                        ?: error("未能识别城市：$q")
                    val updated = engine.store.updateHouseholdProfile { cur ->
                        cur.copy(
                            locationCity = geo.city,
                            locationDistrict = geo.district,
                            locationLatitude = geo.latitude,
                            locationLongitude = geo.longitude,
                            locationTimezone = geo.timezone,
                            locationSource = "manual",
                        )
                    }
                    engine.store.deleteKv(com.miloco.core.harness.WeatherService.KV_HOUSEHOLD_WEATHER)
                    harness.weatherService.getOrRefreshHomeWeather(engine.store, updated, egress, forceRefresh = true)
                }
                engine.store.getKv<HouseholdProfile>(ButlerHarness.KV_HOUSEHOLD_PROFILE) ?: HouseholdProfile()
            }
        }

        get("/api/situation") {
            respondGuarded(call) {
                harness.currentLivingSituation()
            }
        }

        get("/api/profile/members/{memberId}/photo") {
            val memberId = call.parameters["memberId"].orEmpty().trim()
            if (!MEMBER_ID_SAFE_REGEX.matches(memberId)) {
                call.respond(HttpStatusCode.BadRequest, buildJsonObject { put("error", "invalid memberId") })
                return@get
            }
            val curProfile = engine.store.getKv<HouseholdProfile>(ButlerHarness.KV_HOUSEHOLD_PROFILE)
            if (curProfile == null || curProfile.members.none { it.id == memberId && !it.referencePhotoId.isNullOrBlank() }) {
                call.respond(HttpStatusCode.NotFound, buildJsonObject { put("error", "该成员未在当前档案中或未启用参考照") })
                return@get
            }
            val bytes = runCatching { memberPhotoReader?.invoke(memberId) }.getOrNull()
            if (bytes == null || bytes.isEmpty()) {
                call.respond(HttpStatusCode.NotFound, buildJsonObject { put("error", "未上传成员参考照") })
            } else {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respondBytes(bytes, ContentType.Image.JPEG, HttpStatusCode.OK)
            }
        }

        post("/api/profile/members/{memberId}/photo") {
            val memberId = call.parameters["memberId"].orEmpty().trim()
            if (!MEMBER_ID_SAFE_REGEX.matches(memberId)) {
                call.respond(HttpStatusCode.BadRequest, buildJsonObject { put("error", "invalid memberId") })
                return@post
            }
            val writer = memberPhotoWriter
            if (writer == null) {
                call.respond(HttpStatusCode.NotImplemented, buildJsonObject { put("error", "当前宿主未启用成员参考照存储") })
                return@post
            }
            respondGuarded(call) {
                val raw = call.receive<ByteArray>()
                require(raw.isNotEmpty() && raw.size <= 8 * 1024 * 1024) { "图片大小需在 1B ~ 8MB 之间" }
                val photoId = writer(memberId, raw)
                engine.store.updateHouseholdProfile { cur ->
                    cur.copy(members = cur.members.map { if (it.id == memberId) it.copy(referencePhotoId = photoId) else it })
                }
                buildJsonObject {
                    put("memberId", memberId)
                    put("referencePhotoId", photoId)
                }
            }
        }

        delete("/api/profile/members/{memberId}/photo") {
            val memberId = call.parameters["memberId"].orEmpty().trim()
            if (!MEMBER_ID_SAFE_REGEX.matches(memberId)) {
                call.respond(HttpStatusCode.BadRequest, buildJsonObject { put("error", "invalid memberId") })
                return@delete
            }
            respondGuarded(call) {
                val deleted = memberPhotoDeleter?.invoke(memberId) ?: false
                engine.store.updateHouseholdProfile { cur ->
                    cur.copy(members = cur.members.map { if (it.id == memberId) it.copy(referencePhotoId = null) else it })
                }
                buildJsonObject {
                    put("memberId", memberId)
                    put("deleted", deleted)
                }
            }
        }

        get("/api/cameras/live") {
            respondGuarded(call) {
                cameraLiveStatusProvider?.invoke() ?: engine.worldSummary().topology.cameras.map { cam ->
                    CameraLiveStatusDto(
                        cameraId = cam.id,
                        name = cam.name,
                        roomId = cam.primaryRoom,
                        did = cam.linkedDeviceIds.firstOrNull().orEmpty(),
                        enabled = cam.enabled,
                        audioListening = !cam.audioMuted,
                        shutterClosed = engine.isCameraShutterClosed(cam.id),
                    )
                }
            }
        }

        post("/api/cameras/{cameraId}/access") {
            respondGuarded(call) {
                val camId = call.parameters["cameraId"].orEmpty()
                val req = call.receive<CameraAccessUpdateRequest>()
                val updater = cameraAccessUpdater
                if (updater != null) {
                    updater(camId, req.enabled, req.audioListening)
                } else {
                    val existing = engine.worldSummary().topology.cameras.firstOrNull { it.id == camId }
                        ?: throw MilocoException.DeviceNotFound(camId)
                    val updated = existing.copy(enabled = req.enabled, audioMuted = !req.audioListening)
                    engine.upsertCameraSpec(updated)
                    CameraLiveStatusDto(
                        cameraId = updated.id,
                        name = updated.name,
                        roomId = updated.primaryRoom,
                        did = updated.linkedDeviceIds.firstOrNull().orEmpty(),
                        enabled = updated.enabled,
                        audioListening = !updated.audioMuted,
                    )
                }
            }
        }

        get("/api/cameras/{cameraId}/snapshot.jpg") {
            val camId = call.parameters["cameraId"].orEmpty()
            val generation = engine.currentPerceptionGeneration()
            if (engine.isPerceptionPaused()) {
                call.respond(HttpStatusCode.Conflict, buildJsonObject { put("error", "感知隐私休眠中，已暂停摄像头画面访问") })
                return@get
            }
            val bytes = runCatching { cameraLiveSnapshotProvider?.invoke(camId) }.getOrNull()
            if (bytes == null || bytes.isEmpty() || generation != engine.currentPerceptionGeneration()) {
                call.respond(HttpStatusCode.NotFound, buildJsonObject { put("error", "暂无实时画面，请先勾选接入该摄像头") })
            } else {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respondBytes(bytes, ContentType.Image.JPEG, HttpStatusCode.OK)
            }
        }

        get("/api/cameras/{cameraId}/stream.mjpg") {
            val principal = call.requirePrincipal(requireApiBearerAuth)
            val camId = call.parameters["cameraId"].orEmpty().trim()
            val generation = engine.currentPerceptionGeneration()
            if (engine.isPerceptionPaused()) {
                call.respond(HttpStatusCode.Conflict, buildJsonObject { put("error", "感知隐私休眠中，已暂停实时视频流") })
                return@get
            }
            val camSpec = engine.worldSummary().topology.cameras.firstOrNull { it.id == camId }
            if (camSpec == null || !camSpec.enabled) {
                call.respond(HttpStatusCode.NotFound, buildJsonObject { put("error", "摄像头未接入或不存在") })
                return@get
            }
            if (engine.isCameraShutterClosed(camId)) {
                call.respond(HttpStatusCode.Conflict, buildJsonObject { put("error", "摄像头当前处于物理遮蔽/休眠状态") })
                return@get
            }
            if (!mjpegStreamSemaphore.tryAcquire()) {
                call.respond(HttpStatusCode.TooManyRequests, buildJsonObject { put("error", "实时视频流并发数已达上限（最多 4 路）") })
                return@get
            }
            val streamJob = currentCoroutineContext()[Job]
            val streamCloser: suspend () -> Unit = {
                streamJob?.cancel(CancellationException("Session revoked"))
            }
            securityManager.registerWebSocketCloser(principal.sessionId, streamCloser)
            try {
                call.response.header(HttpHeaders.CacheControl, "no-store, no-cache, must-revalidate")
                call.response.header(HttpHeaders.Pragma, "no-cache")
                call.response.header("X-Accel-Buffering", "no")
                call.respondBytesWriter(
                    contentType = ContentType.parse("multipart/x-mixed-replace; boundary=frame"),
                    status = HttpStatusCode.OK,
                ) {
                    var consecutiveMisses = 0
                    while (currentCoroutineContext().isActive) {
                        if (generation != engine.currentPerceptionGeneration()) break
                        if (principal.sessionId != "loopback_unauth_compat" && !securityManager.isSessionActive(principal.sessionId)) {
                            break
                        }
                        val liveCam = engine.worldSummary().topology.cameras.firstOrNull { it.id == camId }
                        if (liveCam == null || !liveCam.enabled || engine.isPerceptionPaused() || engine.isCameraShutterClosed(camId)) {
                            break
                        }
                        val bytes = runCatching { cameraLiveSnapshotProvider?.invoke(camId) }.getOrNull()
                        if (generation != engine.currentPerceptionGeneration()) break
                        if (bytes != null && bytes.isNotEmpty()) {
                            consecutiveMisses = 0
                            writeStringUtf8(
                                "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${bytes.size}\r\n\r\n",
                            )
                            writeFully(bytes)
                            writeStringUtf8("\r\n")
                            flush()
                        } else {
                            consecutiveMisses += 1
                            if (consecutiveMisses > 45) break
                        }
                        delay(650L)
                    }
                }
            } catch (_: CancellationException) {
                // Normal disconnect or session revocation
            } catch (_: Throwable) {
                // Client closed MJPEG connection cleanly
            } finally {
                securityManager.unregisterWebSocketCloser(principal.sessionId, streamCloser)
                mjpegStreamSemaphore.release()
            }
        }

        get("/api/audio/{audioId}") {
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            val wav = harness.audioCache.readAudioWav(call.parameters["audioId"].orEmpty())
            if (wav == null) {
                call.respond(HttpStatusCode.NotFound)
            } else {
                call.respondBytes(wav, ContentType("audio", "wav"))
            }
        }

        post("/api/audio/transcribe") {
            val handler = audioTranscribeHandler
            if (handler == null) {
                call.respond(HttpStatusCode.NotImplemented, buildJsonObject { put("error", "当前宿主未启用语音转写服务") })
                return@post
            }
            val rawBytes = call.receiveChannel().toByteArray()
            if (rawBytes.isEmpty() || rawBytes.size > 10 * 1024 * 1024) {
                call.respond(HttpStatusCode.BadRequest, buildJsonObject { put("error", "音频为空或超出 10MB 限制") })
                return@post
            }
            val ctype = call.request.contentType().toString()
            val text = runCatching { handler(rawBytes, ctype) }.getOrElse { e ->
                call.respond(HttpStatusCode.BadGateway, buildJsonObject { put("error", "转写失败: ${e.message}") })
                return@post
            }
            call.respond(HttpStatusCode.OK, buildJsonObject { put("text", text) })
        }

        get("/api/settings/ai") {
            respondGuarded(call) {
                val hw = harness.fastQaHardwareProfile()
                aiSettingsProvider?.invoke() ?: AiEngineSettingsDto(
                    primaryModel = "gpt-6.1-terra",
                    disturbanceSensitivity = engine.currentDisturbanceSensitivity(),
                    zeroEgress = engine.worldSummary().egressPolicy.zeroEgress,
                    allowKeyframeEgress = engine.worldSummary().egressPolicy.allowKeyframeEgress,
                    nativeActiveAccelerator = hw?.activeAccelerator.orEmpty(),
                    nativeModelLoaded = hw?.loadedButlerModelFile.orEmpty(),
                    mtmdAudioReady = hw?.mtmdAudioReady == true,
                    mtmdVisionReady = hw?.mtmdVisionReady == true,
                    mtpSpeculativeReady = hw?.mtpSpeculativeReady == true,
                    fastQaEnabled = harness.isFastQaAvailable(),
                )
            }
        }

        get("/api/decisions/recent") {
            respondGuarded(call) {
                val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 24).coerceIn(1, 64)
                val hw = harness.fastQaHardwareProfile()
                val traces = if (earAgent != null) {
                    val accel = hw?.activeAccelerator.orEmpty()
                    earAgent.memoryStore.recentGateDecisions(limit).map { EarServerAdapter.toDecisionTrace(it, accel) }
                } else {
                    harness.recentFastQaTraces(limit)
                }
                DecisionsOverviewDto(
                    fastQaEnabled = earAgent != null || harness.isFastQaAvailable(),
                    hardware = hw,
                    acousticMeter = sharedAcousticGate.meterSnapshot(),
                    traces = traces,
                )
            }
        }

        post("/api/settings/ai") {
            respondGuarded(call) {
                val req = call.receive<AiEngineSettingsUpdateDto>()
                val updater = aiSettingsUpdater
                if (updater != null) {
                    updater(req)
                } else {
                    req.disturbanceSensitivity?.let { engine.setDisturbanceSensitivity(it) }
                    req.zeroEgress?.let { z ->
                        val cur = engine.worldSummary().egressPolicy
                        engine.setEgressPolicy(cur.copy(zeroEgress = z))
                    }
                    req.allowKeyframeEgress?.let { allow ->
                        val cur = engine.worldSummary().egressPolicy
                        engine.setEgressPolicy(cur.copy(allowKeyframeEgress = allow))
                    }
                    AiEngineSettingsDto(
                        primaryModel = req.primaryModel ?: "gpt-6.1-terra",
                        reasoningEffort = req.reasoningEffort ?: "auto",
                        disturbanceSensitivity = engine.currentDisturbanceSensitivity(),
                        zeroEgress = engine.worldSummary().egressPolicy.zeroEgress,
                        allowKeyframeEgress = engine.worldSummary().egressPolicy.allowKeyframeEgress,
                    )
                }
            }
        }

        post("/api/speakers/test") {
            respondGuarded(call) {
                val req = call.receive<SpeakerTestRequest>()
                require(req.text.trim().isNotEmpty()) { "播报内容不能为空" }
                val clean = req.text.trim().take(80)
                val res = speakerTestHandler?.invoke(req.roomId, req.deviceId, clean)
                    ?: engine.speakViaRoomSpeakerDetailed(roomId = req.roomId, text = clean, deviceId = req.deviceId)
                res
            }
        }

        post("/api/miot/refresh") {
            respondGuarded(call) { miotBridge.refreshDevicesNow() }
        }

        get("/api/memories") {
            respondGuarded(call) {
                val tier = call.request.queryParameters["tier"]?.let { runCatching { MemoryTier.valueOf(it.uppercase()) }.getOrNull() }
                engine.store.listMemories(tier = tier)
            }
        }

        get("/api/dreaming/last") {
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            respondGuarded(call) {
                if (earAgent != null) {
                    earAgent.memoryStore.lastDreamingReport()?.let(EarServerAdapter::toDreamingReport)
                        ?: DreamingReport(ran = false, skipReason = "尚未运行过记忆整理", summaryNarrative = "尚未运行过记忆整理")
                } else {
                    engine.store.getKv<DreamingReport>(KV_LAST_DREAMING_REPORT)
                        ?: DreamingReport(ran = false, skipReason = "尚未运行过记忆整理", summaryNarrative = "尚未运行过记忆整理")
                }
            }
        }

        post("/api/dreaming/run") {
            respondGuarded(call) {
                if (earAgent != null) {
                    val flushed = earAgent.flushAmbientDigests(forceFlush = true, preemptible = false)
                    if (flushed.entriesAdded.isNotEmpty()) {
                        earAgent.compactNow(keepTailEntries = 0)
                    }
                    EarServerAdapter.toDreamingReport(earAgent.runDreamingNow(triggerSource = "MANUAL_API"))
                } else {
                    harness.runManualDreaming(triggerSource = "MANUAL_API")
                }
            }
        }

        get("/api/ear/state") {
            respondGuarded(call) {
                val agent = earAgent ?: throw MilocoException.InvalidSnapshot("当前未启用纯听觉模式")
                val roomId = call.request.queryParameters["roomId"]?.trim()?.takeIf { it.isNotEmpty() } ?: "room_default"
                agent.stateSnapshot(roomId)
            }
        }

        post("/api/ear/mode") {
            respondGuarded(call) {
                val agent = earAgent ?: throw MilocoException.InvalidSnapshot("当前未启用纯听觉模式")
                val req = call.receive<EarModeUpdateRequest>()
                val mode = agent.setMode(req.mode)
                buildJsonObject {
                    put("ok", true)
                    put("mode", mode.name)
                }
            }
        }

        post("/api/ear/flush") {
            respondGuarded(call) {
                val agent = earAgent ?: throw MilocoException.InvalidSnapshot("当前未启用纯听觉模式")
                val req = runCatching { call.receive<EarFlushRequest>() }.getOrDefault(EarFlushRequest())
                val flushed = agent.flushAmbientDigests(forceFlush = true, preemptible = false)
                val compacted = if (req.compactNow) agent.compactNow(keepTailEntries = 2) else null
                buildJsonObject {
                    put("ok", true)
                    put("distilledNotes", flushed.entriesAdded.size)
                    put("discardedBatches", flushed.discardedBatches)
                    put("compactedEntries", compacted?.compactedEntryCount ?: 0)
                    put("activeCompacts", agent.memoryStore.listActiveCompacts().size)
                }
            }
        }

        post("/api/ear/reset") {
            respondGuarded(call) {
                val agent = earAgent ?: throw MilocoException.InvalidSnapshot("当前未启用纯听觉模式")
                val res = agent.chat("/reset", allowAdminCommands = true)
                buildJsonObject {
                    put("ok", true)
                    put("message", res.replyText)
                }
            }
        }

        post("/api/dreaming/suggestions/{suggestionId}/resolve") {
            val request = call.receive<DreamingSuggestionActionRequest>()
            if (request.action != "ACCEPT" && request.action != "DISMISS") {
                call.respond(HttpStatusCode.BadRequest, buildJsonObject { put("error", "action 必须是 ACCEPT 或 DISMISS") })
                return@post
            }
            val report = harness.resolveDreamingSuggestion(call.parameters["suggestionId"].orEmpty(), request.action)
            if (report == null) {
                call.respond(HttpStatusCode.NotFound, buildJsonObject { put("error", "未找到可处理的画像建议") })
            } else {
                call.respond(report)
            }
        }

        post("/api/memories/note") {
            respondGuarded(call) {
                val req = call.receive<MemoryNoteRequest>()
                val expiresMs = ButlerHarness.parseOptionalExpiryIsoOrEpoch(req.expiresAt)
                harness.memoryManager.recordUserToldNote(note = req.note, roomId = req.roomId, expiresAtMs = expiresMs)
            }
        }

        delete("/api/memories/{memoryId}") {
            respondGuarded(call) {
                val memId = call.parameters["memoryId"].orEmpty()
                engine.store.deleteMemory(memId)
                buildJsonObject { put("ok", true) }
            }
        }

        post("/api/memories/{memoryId}/confirm") {
            val memId = call.parameters["memoryId"].orEmpty()
            val rawBody = runCatching { call.receiveText() }.getOrElse {
                call.respond(HttpStatusCode.BadRequest, buildJsonObject { put("error", "读取请求体失败") })
                return@post
            }.trim()
            val req = if (rawBody.isEmpty()) {
                MemoryConfirmRequest()
            } else {
                try {
                    MilocoStore.json.decodeFromString(MemoryConfirmRequest.serializer(), rawBody)
                } catch (e: Exception) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        buildJsonObject { put("error", "请求体 JSON 格式无效，未修改或提升记忆: ${e.message}") },
                    )
                    return@post
                }
            }
            respondGuarded(call) {
                harness.memoryManager.confirmOrEditMemory(
                    memoryId = memId,
                    editedContent = req.editedContent,
                    promoteToConfirmed = req.promoteToConfirmed,
                ) ?: throw MilocoException.DeviceNotFound(memId)
            }
        }

        get("/api/cameras") {
            respondGuarded(call) {
                engine.worldSummary().topology.cameras
            }
        }

        post("/api/cameras") {
            respondGuarded(call) {
                val spec = call.receive<CameraSpec>()
                engine.upsertCameraSpec(spec)
                spec
            }
        }

        delete("/api/cameras/{cameraId}") {
            respondGuarded(call) {
                val camId = call.parameters["cameraId"].orEmpty()
                val removed = engine.removeCameraSpec(camId)
                buildJsonObject { put("ok", removed); put("cameraId", camId) }
            }
        }

        post("/api/disturbance-sensitivity") {
            respondGuarded(call) {
                val req = call.receive<DisturbanceSensitivityRequest>()
                engine.setDisturbanceSensitivity(req.sensitivity)
                buildJsonObject { put("ok", true); put("sensitivity", req.sensitivity.name) }
            }
        }

        get("/api/episodes") {
            val query = call.request.queryParameters
            val limit = query["limit"]?.toIntOrNull()?.coerceIn(1, 200) ?: 30
            if (query["scope"] == "chat") {
                respondGuarded(call) { engine.store.readChatEpisodePage(limit, query["historyOffset"]?.toIntOrNull()) }
            } else {
                respondGuarded(call) { engine.store.listRecentEpisodes(limit) }
            }
        }

        get("/api/emergencies") {
            respondGuarded(call) {
                val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 100) ?: 20
                engine.store.listRecentEmergencies(limit)
            }
        }

        get("/api/proposals") {
            respondGuarded(call) {
                val recordShown = call.request.queryParameters["recordPrompt"]?.equals("true", ignoreCase = true) == true
                harness.memoryManager.listGovernanceRuleProposals(recordPromptShown = recordShown)
            }
        }

        get("/api/schedules") {
            respondGuarded(call) {
                engine.store.listScheduledReminders()
            }
        }

        post("/api/schedules") {
            respondGuarded(call) {
                val raw = call.receive<ScheduledReminder>()
                val nowMs = System.currentTimeMillis()
                val normalized = if (raw.nextTriggerAtMs <= 0L) {
                    raw.copy(
                        reminderId = raw.reminderId.ifBlank { "rem_${java.util.UUID.randomUUID().toString().take(8)}" },
                        nextTriggerAtMs = com.miloco.core.harness.ReminderScheduleCalculator.computeNextTriggerMs(raw, nowMs),
                        createdAtMs = if (raw.createdAtMs > 0L) raw.createdAtMs else nowMs,
                        updatedAtMs = nowMs,
                    )
                } else {
                    raw.copy(updatedAtMs = nowMs)
                }
                engine.store.saveScheduledReminder(normalized)
                normalized
            }
        }

        delete("/api/schedules/{id}") {
            respondGuarded(call) {
                val id = call.parameters["id"].orEmpty()
                val ok = engine.store.deleteScheduledReminder(id)
                buildJsonObject { put("ok", ok); put("id", id) }
            }
        }

        get("/api/semantic-watches") {
            respondGuarded(call) {
                engine.store.listSemanticWatches()
            }
        }

        post("/api/semantic-watches") {
            respondGuarded(call) {
                val rule = call.receive<SemanticWatchRule>()
                engine.store.saveSemanticWatch(rule)
                harness.semanticWatchEvaluator.clearStateFor(rule.watchId)
                rule
            }
        }

        delete("/api/semantic-watches/{id}") {
            respondGuarded(call) {
                val id = call.parameters["id"].orEmpty()
                harness.semanticWatchEvaluator.clearStateFor(id)
                val ok = engine.store.deleteSemanticWatch(id)
                buildJsonObject { put("ok", ok); put("id", id) }
            }
        }

        delete("/api/watches/{episodeId}") {
            respondGuarded(call) {
                val id = call.parameters["episodeId"].orEmpty()
                val ok = harness.watchRegistry.cancelWatch(id)
                buildJsonObject { put("ok", ok); put("episodeId", id) }
            }
        }

        get("/api/billing/summary") {
            respondGuarded(call) {
                engine.store.getTokenBillingSummary()
            }
        }

        post("/api/perception/paused") {
            respondGuarded(call) {
                val req = call.receive<PerceptionPausedRequest>()
                engine.setPerceptionPaused(req.paused)
                if (req.paused) {
                    earAgent?.memoryStore?.purgeVolatileAudio()
                }
                buildJsonObject { put("ok", true); put("paused", req.paused) }
            }
        }

        post("/api/proposals/{proposalId}/status") {
            respondGuarded(call) {
                val id = call.parameters["proposalId"].orEmpty()
                val req = call.receive<ProposalStatusUpdateRequest>()
                val allowed = setOf("PENDING_OWNER_REVIEW", "ACCEPTED_FOR_MIHOME", "DISMISSED")
                if (req.status !in allowed) {
                    throw MilocoException.InvalidSnapshot("不支持的规则提案状态: ${req.status}")
                }
                engine.store.updateRuleProposalStatus(id, req.status)
                    ?: throw MilocoException.DeviceNotFound(id)
            }
        }

        get("/api/flywheel/episodes/export") {
            respondGuarded(call) {
                val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 200) ?: 50
                AnonymizedEpisodeExporter.exportDataset(engine, maxEpisodes = limit)
            }
        }

        post("/api/notifications/delegation") {
            try {
                val req = call.receive<DelegationUpdateRequest>()
                val state = delegationVerifier.verifyAndApply(harness, req)
                call.respond(HttpStatusCode.OK, state)
            } catch (e: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, buildJsonObject { put("error", e.message ?: "invalid request") })
            } catch (e: IllegalStateException) {
                call.respond(HttpStatusCode.BadGateway, buildJsonObject { put("error", e.message ?: "challenge failed") })
            }
        }

        get("/api/miot/status") {
            respondGuarded(call) { miotBridge.status() }
        }

        post("/api/miot/qr/start") {
            try {
                val req = runCatching { call.receive<QrStartRequest>() }.getOrDefault(QrStartRequest())
                call.respond(HttpStatusCode.OK, miotBridge.startXiaomiQrLogin(req.region))
            } catch (e: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, buildJsonObject { put("error", e.message ?: "invalid region") })
            } catch (e: Throwable) {
                call.respond(HttpStatusCode.BadGateway, buildJsonObject { put("error", e.message ?: "qr start failed") })
            }
        }

        post("/api/miot/qr/poll") {
            try {
                val req = call.receive<QrPollRequest>()
                call.respond(HttpStatusCode.OK, miotBridge.pollXiaomiQrLogin(req.challengeId))
            } catch (e: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, buildJsonObject { put("error", e.message ?: "invalid poll request") })
            } catch (e: Throwable) {
                call.respond(HttpStatusCode.BadGateway, buildJsonObject { put("error", e.message ?: "qr poll failed") })
            }
        }

        post("/api/miot/ha/connect") {
            try {
                val req = call.receive<HaConnectRequest>()
                call.respond(HttpStatusCode.OK, miotBridge.connectHomeAssistant(req.baseUrl, req.accessToken))
            } catch (e: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, buildJsonObject { put("error", e.message ?: "invalid ha config") })
            } catch (e: IllegalStateException) {
                call.respond(HttpStatusCode.BadGateway, buildJsonObject { put("error", e.message ?: "ha connect failed") })
            }
        }

        post("/api/miot/home/select") {
            try {
                val req = call.receive<SelectHomeRequest>()
                call.respond(HttpStatusCode.OK, miotBridge.selectXiaomiHome(req.homeId))
            } catch (e: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, buildJsonObject { put("error", e.message ?: "invalid homeId") })
            } catch (e: IllegalStateException) {
                call.respond(HttpStatusCode.BadGateway, buildJsonObject { put("error", e.message ?: "home switch failed") })
            }
        }

        post("/api/miot/mock/reset") {
            respondGuarded(call) {
                val req = runCatching { call.receive<MockResetRequest>() }.getOrDefault(MockResetRequest())
                miotBridge.resetToMockSandbox(clearSavedCredentials = req.clearSavedCredentials)
            }
        }

        post("/api/miot/lan-targets") {
            try {
                val req = call.receive<LanTargetsUpdateRequest>()
                call.respond(HttpStatusCode.OK, miotBridge.updateLanWatchTargets(req.targets))
            } catch (e: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, buildJsonObject { put("error", e.message ?: "invalid lan targets") })
            }
        }

        post("/api/pair/create") {
            respondGuarded(call) {
                val req = runCatching { call.receive<PairCreateRequest>() }.getOrDefault(PairCreateRequest())
                try {
                    securityManager.createPairingChallenge(req, engine)
                } catch (e: IllegalArgumentException) {
                    throw MilocoException.InvalidSnapshot(e.message ?: "invalid pairing request")
                }
            }
        }

        post("/api/pair/exchange") {
            try {
                val req = call.receive<PairExchangeRequest>()
                call.respond(HttpStatusCode.OK, securityManager.exchangePairingChallenge(req, engine))
            } catch (e: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, buildJsonObject { put("error", e.message ?: "invalid pairing exchange") })
            } catch (e: MilocoException) {
                call.respond(e.toHttpStatus(), buildJsonObject { put("error", e.message ?: "pairing exchange failed") })
            }
        }

        get("/api/pair/sessions") {
            respondGuarded(call) { securityManager.listCompanionSessions() }
        }

        delete("/api/pair/sessions/{sessionId}") {
            respondGuarded(call) {
                val id = call.parameters["sessionId"].orEmpty()
                val removed = securityManager.revokeCompanionSession(id)
                buildJsonObject { put("ok", removed) }
            }
        }

        post("/api/snapshot/v2/export") {
            try {
                val req = call.receive<EncryptedSnapshotExportRequest>()
                val bundle = securityManager.exportEncryptedSnapshotV2(
                    engine = engine,
                    passphrase = req.passphrase,
                    handoverDecommission = req.handoverDecommission,
                    adultPin = req.adultPin,
                )
                call.respond(HttpStatusCode.OK, bundle)
            } catch (e: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, buildJsonObject { put("error", e.message ?: "invalid passphrase") })
            } catch (e: MilocoException) {
                call.respond(e.toHttpStatus(), buildJsonObject { put("error", e.message ?: "export forbidden") })
            }
        }

        post("/api/snapshot/v2/import") {
            respondGuarded(call) {
                val req = call.receive<EncryptedSnapshotImportRequest>()
                var reloadNeeded = false
                securityManager.importEncryptedSnapshotV2(
                    engine = engine,
                    encrypted = req.bundle,
                    passphrase = req.passphrase,
                    onTlsIdentityInherited = { reloadNeeded = true },
                )
                runCatching { miotBridge.restorePersistedConnection() }
                if (reloadNeeded) {
                    onTlsIdentityReloadRequested?.invoke()
                }
                buildJsonObject {
                    put("ok", true)
                    put("certFp", securityManager.currentCertFingerprint())
                    put("homeEpoch", engine.overview().homeEpoch)
                }
            }
        }

        get("/api/media/frames/{cameraId}/{frameId}") {
            val lookup = frameBytesLookup
            val camId = call.parameters["cameraId"].orEmpty()
            val frmId = call.parameters["frameId"].orEmpty()
            val generation = engine.currentPerceptionGeneration()
            val bytes = lookup?.invoke(camId, frmId)?.takeIf { generation == engine.currentPerceptionGeneration() }
            if (bytes == null) {
                if (frameEvictedCheck?.invoke(camId, frmId) == true) {
                    call.respond(
                        HttpStatusCode.Gone,
                        buildJsonObject { put("error", "该关键帧已超出 50MB 本地留存配额被自动回收") },
                    )
                } else {
                    call.respond(HttpStatusCode.NotFound, buildJsonObject { put("error", "keyframe not found in cache") })
                }
            } else {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respondBytes(bytes, ContentType.Image.JPEG, HttpStatusCode.OK)
            }
        }

        // Controlled debug WAV / PCM16LE injection endpoint: disabled by default, requires `--enable-debug-audio` + ADMIN!
        post("/api/debug/audio-inject") {
            if (!enableDebugAudio) {
                call.respond(HttpStatusCode.NotFound, buildJsonObject { put("error", "调试音频注入未启用（启动时需显式开启 --enable-debug-audio）") })
                return@post
            }
            val remoteHost = call.request.origin.remoteAddress
            val isLoopback = remoteHost == "127.0.0.1" || remoteHost == "::1" || remoteHost == "0:0:0:0:0:0:0:1"
            val principal = call.requirePrincipal(requireApiBearerAuth)
            if (principal.role != MemberRole.ADMIN || (!isLoopback && principal.sessionId == "loopback_unauth_compat")) {
                call.respond(HttpStatusCode.Forbidden, buildJsonObject { put("error", "调试音频注入仅允许管理员经环回或已鉴权会话访问") })
                return@post
            }
            val rawBytes = call.receive<ByteArray>()
            if (rawBytes.size < 320 || rawBytes.size > 4 * 1024 * 1024) {
                call.respond(HttpStatusCode.BadRequest, buildJsonObject { put("error", "音频字节长度不合法 (320B..4MB)") })
                return@post
            }
            val roomId = call.request.queryParameters["roomId"]?.trim()?.takeIf { it.isNotEmpty() } ?: "living_room"
            val sourceId = call.request.queryParameters["sourceId"]?.trim()?.takeIf { it.isNotEmpty() } ?: "debug_wav_inject"
            val bypassGate = call.request.queryParameters["bypassGate"]?.equals("true", ignoreCase = true) ?: true
            val pcm16 = try {
                AdaptiveAcousticGate.extractPcm16FromWavOrRaw(rawBytes)
            } catch (e: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, buildJsonObject { put("error", e.message ?: "不支持的 WAV 格式") })
                return@post
            }
            val nowMs = System.currentTimeMillis()
            val segments = if (bypassGate) {
                val rms = AdaptiveAcousticGate.computeRms(pcm16)
                listOf(
                    AcousticSegment(
                        pcm16LeBytes = pcm16,
                        sampleRateHz = 16_000,
                        durationMs = (pcm16.size / 2L) * 1000L / 16_000L,
                        peakRms = rms,
                        meanRms = rms,
                        noiseFloorRms = 200.0,
                        triggerKind = AcousticTriggerKind.DEBUG_INJECTED,
                        capturedAtMs = nowMs,
                    ),
                )
            } else {
                val localGate = AdaptiveAcousticGate(echoGuard = sharedAcousticGate.echoGuard)
                val out = ArrayList<AcousticSegment>()
                out.addAll(localGate.feedPcm16k(pcm16, nowMs = nowMs, roomId = roomId))
                localGate.flush(nowMs = nowMs + 1_000L)?.let { out.add(it) }
                out
            }

            val runSync = call.request.queryParameters["sync"]?.equals("true", ignoreCase = true) == true
            var lastIngestedSeq: Long? = null
            var earSyncResult: EarTurnResult? = null
            val syncTrace = if (runSync && earAgent != null) {
                var lastRes: EarTurnResult? = null
                for (seg in segments) {
                    val res = earAgent.processAmbientAudio(
                        roomId = roomId,
                        pcm16k = seg.pcm16LeBytes,
                        nowMs = seg.capturedAtMs,
                        backgroundScope = earBackgroundScope,
                    )
                    if (res.route == EarRoute.REPLY && res.replyText.isNotBlank()) {
                        val ep = EarServerAdapter.toEpisodeRecord(
                            result = res,
                            userPrompt = "（调试语音注入 ${seg.durationMs}ms）",
                            nowMs = seg.capturedAtMs,
                            accelerator = harness.fastQaHardwareProfile()?.activeAccelerator.orEmpty(),
                        )
                        engine.store.saveEpisode(ep)
                    }
                    lastRes = res
                }
                earSyncResult = lastRes
                lastRes?.gateDecision?.let {
                    EarServerAdapter.toDecisionTrace(it, harness.fastQaHardwareProfile()?.activeAccelerator.orEmpty())
                }
            } else if (runSync && harness.isFastQaAvailableForAudio()) {
                harness.ingestAndProcessFastQaCycle(
                    ingestBlock = {
                        for (seg in segments) {
                            if (ambientAudioSegmentHandler != null) {
                                ambientAudioSegmentHandler.invoke(roomId, sourceId, seg)
                            } else {
                                lastIngestedSeq = engine.ingestAmbientAudioSegment(roomId, sourceId, seg, nowMs)?.ingestSeq
                            }
                        }
                    },
                    roomIdHint = roomId,
                    nowMs = nowMs,
                )
            } else {
                for (seg in segments) {
                    if (ambientAudioSegmentHandler != null) {
                        ambientAudioSegmentHandler.invoke(roomId, sourceId, seg)
                    } else {
                        lastIngestedSeq = engine.ingestAmbientAudioSegment(roomId, sourceId, seg, nowMs)?.ingestSeq
                    }
                }
                null
            }
            call.respond(
                HttpStatusCode.OK,
                buildJsonObject {
                    put("ok", true)
                    put("segmentsCount", segments.size)
                    put("durationMs", segments.sumOf { it.durationMs })
                    lastIngestedSeq?.let { put("ingestedSeq", it) }
                    syncTrace?.let { tr ->
                        put("decisionTrace", MilocoStore.json.encodeToJsonElement(DecisionTrace.serializer(), tr))
                    }
                    earSyncResult?.let { er ->
                        put("earResult", MilocoStore.json.encodeToJsonElement(EarTurnResult.serializer(), er))
                    }
                },
            )
        }

        // Browser / companion 16kHz Mono PCM16LE ambient audio WebSocket (ADMIN / MEMBER only; blocks CHILD / GUEST!)
        webSocket("/ws/audio-in") {
            val principal = call.requirePrincipal(requireApiBearerAuth)
            if (!principal.role.canApproveIrreversible || !securityManager.isSessionActive(principal.sessionId)) {
                close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "unauthorized audio stream"))
                return@webSocket
            }
            var roomId = call.request.queryParameters["roomId"]?.trim()?.takeIf { it.isNotEmpty() } ?: "living_room"
            var sourceId = call.request.queryParameters["sourceId"]?.trim()?.takeIf { it.isNotEmpty() } ?: "web_mic_${principal.memberId}"
            val connGate = AdaptiveAcousticGate(echoGuard = sharedAcousticGate.echoGuard)
            var lastMeterPushMs = 0L

            try {
                for (frame in incoming) {
                    if (!securityManager.isSessionActive(principal.sessionId)) {
                        close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "session revoked"))
                        break
                    }
                    when (frame) {
                        is Frame.Text -> {
                            val txt = frame.readText()
                            runCatching {
                                val obj = MilocoStore.json.parseToJsonElement(txt).jsonObject
                                obj["roomId"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { roomId = it }
                                obj["sourceId"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { sourceId = it }
                            }
                        }
                        is Frame.Binary -> {
                            val bytes = frame.readBytes()
                            if (bytes.isEmpty() || bytes.size > 512 * 1024) continue
                            val nowMs = System.currentTimeMillis()
                            val segments = connGate.feedPcm16k(
                                pcmBytes = bytes,
                                nowMs = nowMs,
                                perceptionPaused = engine.isPerceptionPaused(),
                                thermalStage = engine.currentThermalStage(),
                                roomId = roomId,
                            )
                            for (seg in segments) {
                                if (ambientAudioSegmentHandler != null) {
                                    ambientAudioSegmentHandler.invoke(roomId, sourceId, seg)
                                } else {
                                    engine.ingestAmbientAudioSegment(roomId, sourceId, seg, nowMs)
                                }
                            }
                            if (nowMs - lastMeterPushMs >= 200L || segments.isNotEmpty()) {
                                lastMeterPushMs = nowMs
                                val m = connGate.meterSnapshot()
                                send(
                                    Frame.Text(
                                        buildJsonObject {
                                            put("type", "mic_level")
                                            put("dbfs", m.dbfs)
                                            put("rms", m.rms)
                                            put("noiseFloorRms", m.noiseFloorRms)
                                            put("active", m.active)
                                            put("mutedByEchoGuard", m.mutedByEchoGuard)
                                            put("segmentsEmitted", m.segmentsEmitted)
                                        }.toString(),
                                    ),
                                )
                            }
                        }
                        else -> Unit
                    }
                }
            } finally {
                connGate.reset()
            }
        }

        webSocket("/ws") {
            val principal = call.requirePrincipal(requireApiBearerAuth)
            if (!securityManager.isSessionActive(principal.sessionId)) {
                close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "session revoked"))
                return@webSocket
            }
            val wsCloser: suspend () -> Unit = {
                runCatching { close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "session revoked")) }
            }
            securityManager.registerWebSocketCloser(principal.sessionId, wsCloser)
            onActiveWsCountChanged?.invoke(activeWsClients.incrementAndGet())
            try {
                val canSeeAuditAndApprovals = principal.role.canApproveIrreversible
                val sinceSeq = call.request.queryParameters["since_seq"]?.toLongOrNull()
                if (sinceSeq != null && canSeeAuditAndApprovals) {
                    for (missed in engine.eventsSince(sinceSeq, limit = 200)) {
                        val encoded = MilocoStore.json.encodeToString<WsEvent>(WsEvent.EventIngested(missed))
                        send(Frame.Text(encoded))
                    }
                }
                engine.wsEvents.collect { wsEv ->
                    if (!securityManager.isSessionActive(principal.sessionId)) {
                        close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "session revoked"))
                        return@collect
                    }
                    if (!canSeeAuditAndApprovals) {
                        when (wsEv) {
                            is WsEvent.ApprovalQueued -> return@collect
                            is WsEvent.EventIngested -> if (wsEv.event.mediaRef != null || wsEv.event.modality == Modality.AUDIO) return@collect
                            is WsEvent.EventAnnotated -> return@collect
                            is WsEvent.WakeCompleted -> return@collect
                            is WsEvent.SessionCleared -> return@collect
                            is WsEvent.ButlerProgress -> return@collect
                            is WsEvent.CameraStatusUpdated -> return@collect
                            else -> Unit
                        }
                    }
                    val encoded = MilocoStore.json.encodeToString(WsEvent.serializer(), wsEv)
                    send(Frame.Text(encoded))
                }
            } finally {
                onActiveWsCountChanged?.invoke(activeWsClients.decrementAndGet().coerceAtLeast(0))
                securityManager.unregisterWebSocketCloser(principal.sessionId, wsCloser)
            }
        }
    }
}

private fun normalizeAndDecodeHttpPath(rawPath: String): String? {
    if (rawPath.isEmpty() || !rawPath.startsWith("/")) return null
    val lowerRaw = rawPath.lowercase()
    // Reject encoded slash/backslash/dot traversal tricks so interceptor and router agree 100% on path segments!
    if ("%2f" in lowerRaw || "%5c" in lowerRaw || "%00" in lowerRaw) return null
    val decoded = runCatching { URLDecoder.decode(rawPath, StandardCharsets.UTF_8.name()) }.getOrNull() ?: return null
    if ('\u0000' in decoded || '\\' in decoded) return null
    val segments = decoded.split('/').filter { it.isNotEmpty() }
    if (segments.any { it == "." || it == ".." }) return null
    return "/" + segments.joinToString("/")
}

private fun io.ktor.server.application.ApplicationCall.requirePrincipal(requireApiBearerAuth: Boolean): AuthenticatedPrincipal =
    if (attributes.contains(PrincipalAttrKey)) {
        attributes[PrincipalAttrKey]
    } else if (!requireApiBearerAuth) {
        AuthenticatedPrincipal("loopback_unauth_compat", "member_owner", MemberRole.ADMIN, isPersonalDevice = false)
    } else {
        throw MilocoException.IrreversibleApprovalRequired("http", "auth", "未通过 Bearer 鉴权")
    }

private fun isRouteAllowedForRole(path: String, method: HttpMethod, role: MemberRole): Boolean {
    if (role == MemberRole.ADMIN) return true
    if (path.startsWith("/api/dreaming/")) {
        return role == MemberRole.MEMBER && method == HttpMethod.Get && path == "/api/dreaming/last"
    }

    // Strictly ADMIN-only routes
    if (
        path.startsWith("/api/pair/") ||
        path == "/api/cameras" && method == HttpMethod.Post ||
        path.startsWith("/api/cameras/") && (method == HttpMethod.Delete || path.endsWith("/access")) ||
        path == "/api/settings/ai" && method == HttpMethod.Post ||
        path == "/api/speakers/test" ||
        (path == "/api/profile" && method == HttpMethod.Post) ||
        path == "/api/profile/location" ||
        (path.startsWith("/api/profile/members/") && (method == HttpMethod.Post || method == HttpMethod.Delete)) ||
        path.startsWith("/api/snapshot/") ||
        path.startsWith("/api/miot/") ||
        path.startsWith("/api/flywheel/") ||
        path.startsWith("/api/debug/") ||
        path == "/api/ear/mode" ||
        path == "/api/ear/flush" ||
        path == "/api/ear/reset" ||
        path == "/api/notifications/delegation" ||
        path == "/api/thermal" ||
        path == "/api/simulate" ||
        (path == "/api/events" && method == HttpMethod.Post) ||
        (path.startsWith("/api/memories/") && method == HttpMethod.Delete)
    ) {
        return false
    }

    // Adult family member (`MEMBER`) routes — strictly forbidden for `CHILD` and `GUEST` (`docs/architecture.md` §5.3)
    if (
        path == "/api/events" ||
        path == "/api/triggers" ||
        path == "/api/trigger/tick" ||
        path == "/api/overrides" ||
        path == "/api/memories" ||
        path == "/api/memories/note" ||
        path.startsWith("/api/memories/") && method == HttpMethod.Post ||
        path == "/api/cameras" ||
        path.startsWith("/api/cameras/") ||
        path == "/api/settings/ai" ||
        path == "/api/decisions/recent" ||
        path == "/api/ear/state" ||
        path.startsWith("/api/audio/") ||
        path == "/ws/audio-in" ||
        path == "/api/profile" ||
        path.startsWith("/api/profile/") ||
        path == "/api/situation" ||
        path == "/api/disturbance-sensitivity" ||
        path == "/api/episodes" ||
        path == "/api/emergencies" ||
        path == "/api/proposals" ||
        path.startsWith("/api/proposals/") ||
        path == "/api/schedules" ||
        path.startsWith("/api/schedules/") ||
        path == "/api/semantic-watches" ||
        path.startsWith("/api/semantic-watches/") ||
        path.startsWith("/api/watches/") ||
        path.startsWith("/api/billing/") ||
        path.startsWith("/api/perception/") ||
        path == "/api/house-mode" ||
        (path.startsWith("/api/scenes/") && method == HttpMethod.Post) ||
        path.startsWith("/api/approvals/") ||
        path.startsWith("/api/media/frames/")
    ) {
        return role.canApproveIrreversible
    }

    // Allowed for all paired roles (`ADMIN`, `MEMBER`, `CHILD`, `GUEST`):
    // `/api/overview`, `/api/world`, `/api/approvals` (sanitized), `/api/devices/{id}/command`, `/api/butler/ask` (role-checked), `/ws` (filtered)
    return true
}

private suspend inline fun <reified T : Any> respondGuarded(
    call: io.ktor.server.application.ApplicationCall,
    block: () -> T,
) {
    try {
        call.respond(HttpStatusCode.OK, block())
    } catch (e: MilocoException) {
        call.respond(e.toHttpStatus(), buildJsonObject { put("error", e.message ?: "error") })
    }
}

private suspend inline fun respondGuardedText(
    call: io.ktor.server.application.ApplicationCall,
    block: () -> String,
) {
    try {
        call.respondText(block(), ContentType.Application.Json, HttpStatusCode.OK)
    } catch (e: MilocoException) {
        call.respond(e.toHttpStatus(), buildJsonObject { put("error", e.message ?: "error") })
    }
}

private const val WEB_SESSION_COOKIE = "miloco_sid"
private val MEMBER_ID_SAFE_REGEX = Regex("^[a-zA-Z0-9_-]{1,64}$")

private suspend fun serveWebResource(
    call: io.ktor.server.application.ApplicationCall,
    resourceBase: String,
    relativePath: String,
) {
    val fullPath = "${resourceBase.trim('/')}/${relativePath.trimStart('/')}"
    val stream = Thread.currentThread().contextClassLoader.getResourceAsStream(fullPath)
    if (stream == null) {
        call.respond(HttpStatusCode.NotFound, buildJsonObject { put("error", "resource not found: $relativePath") })
        return
    }
    val bytes = stream.use { it.readBytes() }
    val contentType = when {
        relativePath.endsWith(".html") -> ContentType.Text.Html
        relativePath.endsWith(".css") -> ContentType.Text.CSS
        relativePath.endsWith(".js") -> ContentType.Application.JavaScript
        relativePath.endsWith(".json") -> ContentType.Application.Json
        relativePath.endsWith(".svg") -> ContentType.Image.SVG
        relativePath.endsWith(".png") -> ContentType.Image.PNG
        else -> ContentType.Application.OctetStream
    }
    call.respondBytes(bytes, contentType, HttpStatusCode.OK)
}

private fun MilocoException.toHttpStatus(): HttpStatusCode = when (this) {
    is MilocoException.DeviceNotFound -> HttpStatusCode.NotFound
    is MilocoException.IrreversibleApprovalRequired -> HttpStatusCode.Forbidden
    is MilocoException.StaleApproval, is MilocoException.OverrideCooldownActive, is MilocoException.HostStandbyRestricted ->
        HttpStatusCode.Conflict
    is MilocoException.PrivacyGateRejected, is MilocoException.InvalidSnapshot ->
        HttpStatusCode.BadRequest
}
