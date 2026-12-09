package com.miloco.eval

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.miloco.core.domain.CommandActor
import com.miloco.core.domain.CommandOutcome
import com.miloco.core.domain.DeviceCommand
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.harness.ButlerHarness
import com.miloco.core.harness.ScriptedButlerBackend
import com.miloco.core.inference.LlmGatewayConfig
import com.miloco.core.inference.ResilientLlmRouter
import com.miloco.core.server.ActiveDriverKind
import com.miloco.core.server.MiotBridgeManager
import com.miloco.core.server.QrStartResponse
import com.miloco.core.storage.MilocoStore
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private val prettyJson = Json {
    prettyPrint = true
    encodeDefaults = true
    ignoreUnknownKeys = true
}

/**
 * Local developer harness running the EXACT `:core-miot` + `:core-fusion` + `:core-harness` + `:core-server`
 * stack on a Linux/macOS workstation so real Mi Home QR onboarding, MIoT-Spec resolution, multi-gang switches,
 * and live LLM Butler conversations can be verified end-to-end before packaging Android APKs.
 */
fun main() = runBlocking {
    val port = System.getenv("MILOCO_LIVE_PORT")?.toIntOrNull() ?: 18391
    val dbPath = System.getenv("MILOCO_LIVE_DB")?.takeIf { it.isNotBlank() }
        ?: File(System.getProperty("java.io.tmpdir"), "miloco_live_debug.db").absolutePath
    val dbFile = File(dbPath)
    dbFile.parentFile?.mkdirs()

    val store = MilocoStore.openFile(dbFile)
    runCatching {
        Files.setPosixFilePermissions(dbFile.toPath(), PosixFilePermissions.fromString("rw-------"))
    }

    val engine = MilocoEngine.createWithMock(store)
    val bridge = MiotBridgeManager(engine = engine, store = store)
    runCatching { bridge.restorePersistedConnection() }
        .onFailure { println("[LiveDebug] Restore note: ${it.message}") }

    val gwCfg = LlmGatewayConfig.fromEnvOrDotenv()
    val llmBackend = if (gwCfg != null) {
        println("[LiveDebug] LLM Gateway loaded: baseUrl=${gwCfg.baseUrl} primary=${gwCfg.primaryModel}")
        ResilientLlmRouter(gwCfg)
    } else {
        println("[LiveDebug] No LLM_GATEWAY_KEY found; using ScriptedButlerBackend")
        ScriptedButlerBackend()
    }
    val harness = ButlerHarness(engine = engine, llmBackend = llmBackend)

    val activeQrRef = AtomicReference<QrStartResponse?>(null)
    val sessionTokenBytes = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
    val sessionToken = sessionTokenBytes.joinToString("") { "%02x".format(it) }

    fun isLoopback(ex: HttpExchange): Boolean {
        val addr = ex.remoteAddress?.address ?: return false
        return addr.isLoopbackAddress
    }

    fun isAuthorizedDebugClient(ex: HttpExchange): Boolean {
        if (isLoopback(ex)) return true
        val provided = ex.requestHeaders.getFirst("X-Debug-Token")?.trim()
            ?: parseQueryParam(ex.requestURI.rawQuery, "token")?.trim()
            ?: return false
        return java.security.MessageDigest.isEqual(
            provided.toByteArray(StandardCharsets.UTF_8),
            sessionToken.toByteArray(StandardCharsets.UTF_8),
        )
    }

    fun sendResponse(ex: HttpExchange, status: Int, contentType: String, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        ex.responseHeaders.set("Content-Type", "$contentType; charset=utf-8")
        ex.responseHeaders.set("Cache-Control", "no-store")
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    val server = HttpServer.create(InetSocketAddress("0.0.0.0", port), 0)
    server.executor = Executors.newCachedThreadPool()

    // 1. Clean QR Onboarding Page (LAN / Tailscale reachable with per-run random session token)
    server.createContext("/") { ex ->
        if (!isAuthorizedDebugClient(ex)) {
            sendResponse(ex, 403, "text/plain", "Forbidden: append ?token=<session_token> from server stdout")
            return@createContext
        }
        val html = """
            <!doctype html>
            <html lang="zh-CN">
            <head>
              <meta charset="utf-8" />
              <meta name="viewport" content="width=device-width,initial-scale=1" />
              <title>Miloco 本地米家联调扫码</title>
              <style>
                body { font-family: -apple-system, BlinkMacSystemFont, "PingFang SC", sans-serif; background: #f5f6f8; color: #191c1e; margin: 0; padding: 24px; }
                .card { max-width: 520px; margin: 0 auto; background: #fff; border-radius: 22px; padding: 24px; box-shadow: 0 4px 20px rgba(0,0,0,0.06); }
                h1 { font-size: 20px; margin: 0 0 8px; }
                p { font-size: 14px; color: #5b636a; line-height: 1.5; }
                .qr-box { display: flex; justify-content: center; align-items: center; min-height: 240px; margin: 16px 0; background: #fafafa; border-radius: 16px; padding: 12px; }
                .btn { background: #ff6900; color: #fff; border: 0; border-radius: 14px; padding: 12px 18px; font-size: 14px; font-weight: 600; cursor: pointer; }
                .btn.green { background: #00b578; }
                .status { margin-top: 12px; padding: 12px; border-radius: 12px; background: #e8f8f1; color: #007a52; font-size: 13px; white-space: pre-wrap; }
                .warn { background: #fff3e6; color: #c45100; }
                .homes { margin-top: 12px; display: flex; gap: 8px; flex-wrap: wrap; }
              </style>
            </head>
            <body>
              <div class="card">
                <h1>Miloco · 本地联调米家授权</h1>
                <p>请用手机上的 <b>米家 App</b>（右上角「+」→「扫一扫」）扫描下方二维码。授权仅保存在本机 <code>chmod 600</code> 临时调试库，用于逐台修复真实米家设备规格与多键开关控制。</p>
                <div class="qr-box" id="qrBox">正在生成小米登录二维码...</div>
                <div style="display:flex; gap:10px; flex-wrap:wrap;">
                  <button class="btn" onclick="startQr()">刷新二维码</button>
                  <button class="btn green" onclick="checkStatus()">查看已同步状态</button>
                </div>
                <div class="status" id="statusBox">初始化中...</div>
                <div class="homes" id="homesBox"></div>
              </div>
              <script>
                const SESSION_TOKEN = new URLSearchParams(location.search).get('token') || '';
                const AUTH_HEADERS = SESSION_TOKEN ? { 'X-Debug-Token': SESSION_TOKEN } : {};
                let activeChallengeId = null;
                let pollTimer = null;

                async function checkStatus() {
                  const r = await fetch('/qr/status', { headers: AUTH_HEADERS });
                  const d = await r.json();
                  const box = document.getElementById('statusBox');
                  if (d.activeDriverKind === 'MIOT_CLOUD') {
                    box.className = 'status';
                    box.textContent = '✅ 已接入真实米家账号 (UID: ' + (d.xiaomiUserId || '') + ')\n已同步设备数: ' + d.discoveredDeviceCount + ' 台\n可直接在对话中告诉我「已扫完」，我马上逐台诊断并调通！';
                    const hb = document.getElementById('homesBox');
                    hb.innerHTML = '';
                    (d.availableXiaomiHomes || []).forEach(h => {
                      const b = document.createElement('button');
                      b.className = 'btn ' + (h.homeId === d.selectedXiaomiHomeId ? 'green' : '');
                      b.textContent = (h.homeId === d.selectedXiaomiHomeId ? '✓ ' : '') + h.homeName + ' (' + h.deviceCount + ')';
                      b.onclick = async () => {
                        box.textContent = '正在切换到家庭：' + h.homeName + '...';
                        await fetch('/qr/select-home?homeId=' + encodeURIComponent(h.homeId), { method: 'POST', headers: AUTH_HEADERS });
                        await checkStatus();
                      };
                      hb.appendChild(b);
                    });
                    return true;
                  }
                  return false;
                }

                async function startQr() {
                  if (pollTimer) clearInterval(pollTimer);
                  document.getElementById('qrBox').textContent = '正在请求小米登录二维码...';
                  const r = await fetch('/qr/start', { method: 'POST', headers: AUTH_HEADERS });
                  const d = await r.json();
                  if (!r.ok || d.error) {
                    document.getElementById('statusBox').className = 'status warn';
                    document.getElementById('statusBox').textContent = '生成失败：' + (d.error || r.status);
                    return;
                  }
                  activeChallengeId = d.challengeId;
                  document.getElementById('qrBox').innerHTML = d.svg;
                  document.getElementById('statusBox').className = 'status';
                  document.getElementById('statusBox').textContent = '等待米家 App 扫码确认...';
                  pollTimer = setInterval(async () => {
                    if (!activeChallengeId) return;
                    const pr = await fetch('/qr/poll?challengeId=' + encodeURIComponent(activeChallengeId), { headers: AUTH_HEADERS });
                    const pd = await pr.json();
                    document.getElementById('statusBox').textContent = pd.message || pd.state;
                    if (pd.state === 'AUTHENTICATED') {
                      clearInterval(pollTimer);
                      activeChallengeId = null;
                      await checkStatus();
                    } else if (pd.state === 'EXPIRED_OR_FAILED') {
                      clearInterval(pollTimer);
                      document.getElementById('statusBox').className = 'status warn';
                    }
                  }, 1500);
                }

                (async () => {
                  const connected = await checkStatus();
                  if (!connected) await startQr();
                  else document.getElementById('qrBox').textContent = '当前已授权连接，如需重登请点「刷新二维码」';
                })();
              </script>
            </body>
            </html>
        """.trimIndent()
        sendResponse(ex, 200, "text/html", html)
    }

    server.createContext("/qr/start") { ex ->
        if (!isAuthorizedDebugClient(ex)) {
            sendResponse(ex, 403, "application/json", """{"error":"forbidden"}""")
            return@createContext
        }
        runBlocking {
            runCatching {
                val qr = bridge.startXiaomiQrLogin("cn")
                activeQrRef.set(qr)
                val svg = renderQrSvg(qr.qrContentUrl, 240)
                buildJsonObject {
                    put("challengeId", qr.challengeId)
                    put("expiresAtMs", qr.expiresAtMs)
                    put("svg", svg)
                }.toString()
            }.onSuccess { sendResponse(ex, 200, "application/json", it) }
                .onFailure { sendResponse(ex, 500, "application/json", buildJsonObject { put("error", it.message ?: "failed") }.toString()) }
        }
    }

    server.createContext("/qr/poll") { ex ->
        if (!isAuthorizedDebugClient(ex)) {
            sendResponse(ex, 403, "application/json", """{"error":"forbidden"}""")
            return@createContext
        }
        runBlocking {
            val cid = parseQueryParam(ex.requestURI.rawQuery, "challengeId") ?: activeQrRef.get()?.challengeId.orEmpty()
            runCatching {
                val res = bridge.pollXiaomiQrLogin(cid)
                prettyJson.encodeToString(res)
            }.onSuccess { sendResponse(ex, 200, "application/json", it) }
                .onFailure { sendResponse(ex, 500, "application/json", buildJsonObject { put("state", "EXPIRED_OR_FAILED"); put("message", it.message ?: "error") }.toString()) }
        }
    }

    server.createContext("/qr/status") { ex ->
        if (!isAuthorizedDebugClient(ex)) {
            sendResponse(ex, 403, "application/json", """{"error":"forbidden"}""")
            return@createContext
        }
        runBlocking {
            val st = bridge.status()
            sendResponse(ex, 200, "application/json", prettyJson.encodeToString(st))
        }
    }

    server.createContext("/qr/select-home") { ex ->
        if (!isAuthorizedDebugClient(ex)) {
            sendResponse(ex, 403, "application/json", """{"error":"forbidden"}""")
            return@createContext
        }
        runBlocking {
            val hid = parseQueryParam(ex.requestURI.rawQuery, "homeId").orEmpty()
            runCatching {
                val st = bridge.selectXiaomiHome(hid)
                prettyJson.encodeToString(st)
            }.onSuccess { sendResponse(ex, 200, "application/json", it) }
                .onFailure { sendResponse(ex, 400, "application/json", buildJsonObject { put("error", it.message ?: "failed") }.toString()) }
        }
    }

    // 2. Loopback-only developer diagnostic & verification endpoints
    server.createContext("/api/diag") { ex ->
        if (!isLoopback(ex)) {
            sendResponse(ex, 403, "application/json", """{"error":"loopback_only"}""")
            return@createContext
        }
        runBlocking {
            val st = bridge.status()
            val world = engine.worldSummary()
            val specs = bridge.diagnosticMiotSpecs()
            val out = buildJsonObject {
                put("activeDriverKind", st.activeDriverKind.name)
                put("xiaomiUserId", st.xiaomiUserId ?: "")
                put("selectedHomeId", st.selectedXiaomiHomeId ?: "")
                put("deviceCount", st.discoveredDeviceCount)
                put("manualSceneCount", st.manualSceneCount)
                put("authHealth", st.authHealth.state.name)
                put("lastSyncError", st.lastSyncError ?: "")
                put(
                    "scenes",
                    buildJsonArray {
                        for (sc in engine.cachedScenes()) {
                            add(buildJsonObject {
                                put("sceneId", sc.sceneId)
                                put("name", sc.name)
                                put("source", sc.source)
                            })
                        }
                    },
                )
                put(
                    "customSwitchLabels",
                    buildJsonObject {
                        for (dev in world.rooms.flatMap { it.devices }) {
                            if (dev.propertyLabels.isNotEmpty()) {
                                put(dev.name, dev.propertyLabels.entries.joinToString(", ") { "${it.key}=${it.value}" })
                            }
                        }
                    },
                )
                put("resolvedSpecsCount", specs.count { ":fallback:" !in it.specUrn && it.writableProperties.isNotEmpty() || it.readableProperties.isNotEmpty() })
                put("fallbackSpecsCount", specs.count { ":fallback:" in it.specUrn })
                put(
                    "rooms",
                    buildJsonArray {
                        for (r in world.rooms) {
                            add(buildJsonObject {
                                put("roomId", r.roomId)
                                put("roomName", r.roomName)
                                put("deviceCount", r.devices.size)
                            })
                        }
                    },
                )
                put(
                    "devices",
                    buildJsonArray {
                        for (d in specs) {
                            add(buildJsonObject {
                                put("did", d.did)
                                put("name", d.name)
                                put("roomId", d.roomId)
                                put("roomName", world.topology.roomName(d.roomId))
                                put("model", d.model)
                                put("specUrn", d.specUrn)
                                put("category", d.category.name)
                                put("online", d.online)
                                put("writable", buildJsonArray { d.writableProperties.forEach { add(JsonPrimitive(it)) } })
                                put("readable", buildJsonArray { d.readableProperties.forEach { add(JsonPrimitive(it)) } })
                                put("actions", buildJsonArray { d.actions.forEach { add(JsonPrimitive(it)) } })
                                put("currentProps", buildJsonObject { d.currentProps.forEach { (k, v) -> put(k, v) } })
                            })
                        }
                    },
                )
            }
            sendResponse(ex, 200, "application/json", prettyJson.encodeToString(out))
        }
    }

    server.createContext("/api/refresh") { ex ->
        if (!isLoopback(ex)) {
            sendResponse(ex, 403, "application/json", """{"error":"loopback_only"}""")
            return@createContext
        }
        runBlocking {
            runCatching {
                val st = bridge.refreshDevicesNow()
                prettyJson.encodeToString(st)
            }.onSuccess { sendResponse(ex, 200, "application/json", it) }
                .onFailure { sendResponse(ex, 500, "application/json", buildJsonObject { put("error", it.message ?: "failed") }.toString()) }
        }
    }

    server.createContext("/api/chat") { ex ->
        if (!isLoopback(ex)) {
            sendResponse(ex, 403, "application/json", """{"error":"loopback_only"}""")
            return@createContext
        }
        runBlocking {
            val raw = ex.requestBody.readBytes().toString(StandardCharsets.UTF_8)
            val prompt = runCatching { prettyJson.parseToJsonElement(raw).jsonObject["prompt"]?.jsonPrimitive?.contentOrNull }.getOrNull()
                ?: raw.trim()
            runCatching {
                val ep = harness.askButler(prompt)
                prettyJson.encodeToString(ep)
            }.onSuccess { sendResponse(ex, 200, "application/json", it) }
                .onFailure { sendResponse(ex, 500, "application/json", buildJsonObject { put("error", it.message ?: "failed") }.toString()) }
        }
    }

    server.createContext("/api/control") { ex ->
        if (!isLoopback(ex)) {
            sendResponse(ex, 403, "application/json", """{"error":"loopback_only"}""")
            return@createContext
        }
        runBlocking {
            val raw = ex.requestBody.readBytes().toString(StandardCharsets.UTF_8)
            runCatching {
                val obj = prettyJson.parseToJsonElement(raw).jsonObject
                val did = obj["deviceId"]!!.jsonPrimitive.content
                val prop = obj["property"]!!.jsonPrimitive.content
                val valueEl = obj["value"]!!
                val out = engine.executeDeviceCommand(
                    DeviceCommand(
                        deviceId = did,
                        property = prop,
                        value = valueEl,
                        actor = CommandActor.Resident("member_owner"),
                        humanApproved = false,
                    ),
                )
                buildJsonObject {
                    put("outcome", when (out) {
                        is CommandOutcome.Executed -> "EXECUTED"
                        is CommandOutcome.QueuedForApproval -> "QUEUED_FOR_APPROVAL"
                    })
                    if (out is CommandOutcome.Executed) {
                        put("previous", out.receipt.previousValue?.toString() ?: "null")
                        put("new", out.receipt.newValue.toString())
                    }
                }.toString()
            }.onSuccess { sendResponse(ex, 200, "application/json", it) }
                .onFailure { sendResponse(ex, 500, "application/json", buildJsonObject { put("error", it.message ?: "failed") }.toString()) }
        }
    }

    server.start()
    val st = bridge.status()
    println("[LiveDebug] Ready on http://0.0.0.0:$port/?token=$sessionToken (driver=${st.activeDriverKind}, devices=${st.discoveredDeviceCount})")
    Thread.currentThread().join()
}

private fun parseQueryParam(rawQuery: String?, key: String): String? {
    if (rawQuery.isNullOrBlank()) return null
    return rawQuery.split('&').mapNotNull { part ->
        val idx = part.indexOf('=')
        if (idx <= 0) null else part.substring(0, idx) to java.net.URLDecoder.decode(part.substring(idx + 1), StandardCharsets.UTF_8)
    }.firstOrNull { it.first == key }?.second
}

private fun renderQrSvg(content: String, sizePx: Int): String {
    val hints = mapOf(
        EncodeHintType.CHARACTER_SET to "UTF-8",
        EncodeHintType.MARGIN to 2,
    )
    val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 0, 0, hints)
    val w = matrix.width
    val h = matrix.height
    val sb = StringBuilder()
    sb.append("""<svg xmlns="http://www.w3.org/2000/svg" width="$sizePx" height="$sizePx" viewBox="0 0 $w $h" shape-rendering="crispEdges">""")
    sb.append("""<rect width="$w" height="$h" fill="#ffffff"/>""")
    sb.append("""<path fill="#111111" d="""")
    for (y in 0 until h) {
        for (x in 0 until w) {
            if (matrix.get(x, y)) {
                sb.append("M$x,${y}h1v1h-1z")
            }
        }
    }
    sb.append(""""/></svg>""")
    return sb.toString()
}
