package com.miloco.core.server

import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.NotificationDelegationState
import com.miloco.core.domain.NotificationMode
import com.miloco.core.harness.ButlerHarness
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.request.path
import io.ktor.server.response.respond
import io.ktor.util.AttributeKey
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.mcpStatelessStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

class McpTokenRegistry(
    initialTokens: Map<String, MemberRole> = emptyMap(),
) {
    private val tokens = ConcurrentHashMap<String, MemberRole>(initialTokens)

    fun registerToken(token: String, role: MemberRole) {
        require(token.length >= 12) { "MCP Bearer Token 长度至少 12 位" }
        tokens[token] = role
    }

    fun resolveRole(authHeader: String?): MemberRole? {
        if (authHeader.isNullOrBlank()) return null
        val prefix = "Bearer "
        if (!authHeader.startsWith(prefix, ignoreCase = true)) return null
        val token = authHeader.substring(prefix.length).trim()
        if (token.isEmpty()) return null
        return tokens[token]
    }

    companion object {
        private val rng = SecureRandom()

        fun generateRandomToken(prefix: String = "mlc_"): String {
            val bytes = ByteArray(32).also { rng.nextBytes(it) }
            return prefix + bytes.joinToString("") { "%02x".format(it) }
        }
    }
}

@Serializable
data class DelegationUpdateRequest(
    val mode: NotificationMode,
    val delegateEndpoint: String? = null,
)

/**
 * Verifies bidirectional A2A / Webhook push liveness (`docs/architecture.md` §5.5) before
 * allowing an external User Agent (e.g., Super XiaoAi / MiClaw) to take over proactive notifications (`DELEGATED`).
 * Pull-only `/mcp` clients without a live echo endpoint remain `STANDALONE` so reminders are never black-holed!
 */
class A2ADelegationVerifier(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .build(),
    private val customProbe: (suspend (endpoint: String, nonce: String) -> Boolean)? = null,
) {
    private val rng = SecureRandom()

    suspend fun verifyAndApply(
        harness: ButlerHarness,
        req: DelegationUpdateRequest,
        nowMs: Long = System.currentTimeMillis(),
    ): NotificationDelegationState {
        if (req.mode == NotificationMode.STANDALONE) {
            val next = NotificationDelegationState(mode = NotificationMode.STANDALONE)
            harness.updateNotificationDelegation(next)
            return next
        }

        val endpoint = req.delegateEndpoint?.trim().orEmpty()
        require(endpoint.startsWith("http://") || endpoint.startsWith("https://")) {
            "切换至 DELEGATED 托管通知模式必须提供有效的 A2A/Webhook URL"
        }
        val bytes = ByteArray(16).also { rng.nextBytes(it) }
        val nonce = "chal_" + bytes.joinToString("") { "%02x".format(it) }

        val probe = customProbe
        val alive = if (probe != null) {
            runCatching { probe.invoke(endpoint, nonce) }.getOrDefault(false)
        } else {
            probeHttpChallenge(endpoint, nonce)
        }
        if (!alive) {
            // Refuse delegation so proactive safety/rain/window reminders stay STANDALONE and never drop into a black hole!
            val fallback = NotificationDelegationState(mode = NotificationMode.STANDALONE)
            harness.updateNotificationDelegation(fallback)
            error("A2A 双向推送探活 Challenge 校验未通过（$endpoint 未回显 nonce），已保持 STANDALONE 防提醒黑洞")
        }

        val verified = NotificationDelegationState(
            mode = NotificationMode.DELEGATED,
            delegateEndpoint = endpoint,
            lastChallengeVerifiedAtMs = nowMs,
        )
        harness.updateNotificationDelegation(verified)
        return verified
    }

    private suspend fun probeHttpChallenge(endpoint: String, nonce: String): Boolean =
        withContext(Dispatchers.IO) {
            val payload = buildJsonObject {
                put("type", "miloco_a2a_liveness_challenge")
                put("challenge", nonce)
            }.toString()
            val req = Request.Builder()
                .url(endpoint)
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            runCatching {
                httpClient.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    resp.isSuccessful && nonce in body
                }
            }.getOrDefault(false)
        }
}

private val McpCallerRoleAttr = AttributeKey<MemberRole>("MilocoMcpCallerRole")

/**
 * Mounts the official Kotlin MCP SDK (`io.modelcontextprotocol:kotlin-sdk-server`) Streamable HTTP `/mcp`
 * endpoint exposing ONLY the 3 high-level delegation tools (`ask_butler`, `get_home_summary`, `set_home_note`)
 * with mandatory `Authorization: Bearer <token>` RBAC and explicit `enableDnsRebindingProtection = false`
 * so LAN / Tailscale / Tunnel `Host` headers work reliably (`docs/architecture.md` §5.5).
 */
fun Application.installOfficialMilocoMcp(
    harness: ButlerHarness,
    tokenRegistry: McpTokenRegistry,
) {
    intercept(ApplicationCallPipeline.Plugins) {
        val reqPath = call.request.path()
        if (reqPath == "/mcp" || reqPath.startsWith("/mcp/")) {
            val role = tokenRegistry.resolveRole(call.request.headers[HttpHeaders.Authorization])
            if (role == null) {
                call.respond(
                    HttpStatusCode.Unauthorized,
                    buildJsonObject { put("error", "missing or invalid MCP Bearer token") },
                )
                finish()
                return@intercept
            }
            call.attributes.put(McpCallerRoleAttr, role)
        }
    }

    mcpStatelessStreamableHttp(
        enableDnsRebindingProtection = false,
    ) {
        val role = call.attributes.getOrNull(McpCallerRoleAttr) ?: MemberRole.GUEST
        buildMilocoMcpServer(harness, role)
    }
}

private fun buildMilocoMcpServer(
    harness: ButlerHarness,
    callerRole: MemberRole,
): Server {
    val server = Server(
        serverInfo = Implementation(name = "miloco3-butler", version = "3.0.0"),
        options = ServerOptions(
            capabilities = ServerCapabilities(
                tools = ServerCapabilities.Tools(listChanged = false),
            ),
        ),
    )

    // Tool 1: ask_butler(request: String)
    server.addTool(
        name = "ask_butler",
        description = "向家庭管家委派跨房间控家、情境调节或现场核实任务（严禁把底层几十个家电直接暴露给个人助手）。",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                put(
                    "request",
                    buildJsonObject {
                        put("type", "string")
                        put("description", "自然语言控家或核实指令，如‘帮我看下厨房火关没关’或‘我快到家了先把客厅灯打开’")
                    },
                )
            },
            required = listOf("request"),
        ),
    ) { req ->
        val askText = req.arguments?.get("request")?.jsonPrimitive?.contentOrNull.orEmpty().trim()
        if (askText.isEmpty()) {
            CallToolResult(
                content = listOf(TextContent("ERROR: request 参数不能为空")),
                isError = true,
            )
        } else {
            val ep = harness.askButler(askText, callerRole = callerRole)
            val reply = buildJsonObject {
                put("episodeId", ep.episodeId)
                put("decision", ep.decision.name)
                put("state", ep.state.name)
                put("auditSummary", ep.auditSummary)
                put("actionsTaken", JsonPrimitive(ep.actionsTaken.joinToString("; ")))
            }.toString()
            CallToolResult(
                content = listOf(TextContent(reply)),
                isError = false,
            )
        }
    }

    // Tool 2: get_home_summary(scope?: String)
    server.addTool(
        name = "get_home_summary",
        description = "获取紧凑全屋态势、房间在场与设备概况（CHILD/GUEST 角色自动脱敏审计细节）。",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                put(
                    "scope",
                    buildJsonObject {
                        put("type", "string")
                        put("description", "可选房间 ID（如 living_room / kitchen），留空返回全屋概况")
                    },
                )
            },
            required = emptyList(),
        ),
    ) { req ->
        val scopeRoom = req.arguments?.get("scope")?.jsonPrimitive?.contentOrNull?.trim()
        val world = harness.engine.worldSummary()
        val ov = harness.engine.overview()
        val rooms = if (scopeRoom.isNullOrEmpty()) world.rooms else world.rooms.filter { it.roomId == scopeRoom }
        val text = buildString {
            appendLine("家庭: ${world.homeName} | 模式: ${world.houseMode} | 温控: ${world.thermalStage}")
            for (r in rooms) {
                val devs = r.devices.joinToString(", ") { d -> "${d.id}:${d.properties}" }
                appendLine("- ${r.roomId}(${r.roomName}): 在场=${r.occupancy?.status ?: "VACANT"} | 设备=[$devs]")
            }
            if (callerRole == MemberRole.ADMIN || callerRole == MemberRole.MEMBER) {
                appendLine("活跃退让冷却: ${ov.activeCooldowns.size} 项 | 待核身审批: ${ov.pendingApprovals.size} 项")
            }
        }.trim()
        CallToolResult(content = listOf(TextContent(text)), isError = false)
    }

    // Tool 4: get_weather(city?: String) — read-only public weather tool respecting EgressPolicy
    server.addTool(
        name = "get_weather",
        description = "查询家庭所在地或指定城市的实时天气、空气质量及未来预报（公开只读，遵循零出网/只读联网策略）。",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                put(
                    "city",
                    buildJsonObject {
                        put("type", "string")
                        put("description", "可选目标城市名（如 三亚 / 北京海淀 / 东京），留空查询家庭所在地天气")
                    },
                )
            },
            required = emptyList(),
        ),
    ) { req ->
        val city = req.arguments?.get("city")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val weatherText = harness.queryWeatherPublicReadOnly(city = city.ifEmpty { null })
        CallToolResult(
            content = listOf(TextContent(weatherText)),
            isError = weatherText.startsWith("WEATHER_UNAVAILABLE") || weatherText.startsWith("WEATHER_LOCATION_NOT_FOUND"),
        )
    }

    // Tool 3: set_home_note(note: String, expiresAt?: String)
    server.addTool(
        name = "set_home_note",
        description = "写入临时或长期家庭交代记忆（仅限 ADMIN 或成年 MEMBER 角色 Token 调用，CHILD/GUEST 硬拒绝）。",
        inputSchema = ToolSchema(
            properties = buildJsonObject {
                put(
                    "note",
                    buildJsonObject {
                        put("type", "string")
                        put("description", "家庭交代内容，如‘今晚爸妈住客卧，半夜起夜走廊灯调到 15%’")
                    },
                )
                put(
                    "expiresAt",
                    buildJsonObject {
                        put("type", "string")
                        put("description", "可选过期时间（ISO-8601 或如 12h / 30m）")
                    },
                )
            },
            required = listOf("note"),
        ),
    ) { req ->
        if (callerRole != MemberRole.ADMIN && callerRole != MemberRole.MEMBER) {
            return@addTool CallToolResult(
                content = listOf(TextContent("RBAC_DENIED: 当前角色 $callerRole 无权调用 set_home_note 修改家庭记忆规则")),
                isError = true,
            )
        }
        val note = req.arguments?.get("note")?.jsonPrimitive?.contentOrNull.orEmpty().trim()
        val expiresRaw = req.arguments?.get("expiresAt")?.jsonPrimitive?.contentOrNull
        if (note.isEmpty()) {
            CallToolResult(content = listOf(TextContent("ERROR: note 不能为空")), isError = true)
        } else {
            val expiresMs = ButlerHarness.parseOptionalExpiryIsoOrEpoch(expiresRaw)
            val saved = harness.memoryManager.recordUserToldNote(note = note, expiresAtMs = expiresMs)
            CallToolResult(
                content = listOf(TextContent("SAVED_HOME_NOTE: id=${saved.memoryId}, tier=${saved.tier}, content=${saved.content}")),
                isError = false,
            )
        }
    }

    return server
}
