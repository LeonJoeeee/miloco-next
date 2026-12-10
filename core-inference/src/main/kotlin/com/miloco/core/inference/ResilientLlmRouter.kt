package com.miloco.core.inference

import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.ChatImageAttachment
import com.miloco.core.domain.ChatMessage
import com.miloco.core.domain.ChatRole
import com.miloco.core.domain.ChatToolCall
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.GateDecision
import com.miloco.core.domain.GateModel
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.InferenceCallProfile
import com.miloco.core.domain.LlmHealthState
import com.miloco.core.domain.LlmHealthStatus
import com.miloco.core.domain.MediaRef
import com.miloco.core.domain.MilocoException
import com.miloco.core.domain.TokenUsage
import com.miloco.core.domain.VisionDescriber
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.random.Random
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

data class LlmGatewayConfig(
    val baseUrl: String = "https://api.xiaomimimo.com/v1",
    val apiKey: String,
    val primaryModel: String = "mimo-v2.6-pro",
    val fallbackModels: List<String> = listOf("mimo-v2.6-flash"),
    val visionModels: List<String> = listOf("mimo-v2.6-pro", "gpt-6.1-terra", "glm-5.4"),
    val defaultReasoningEffort: String = "auto",
    val quotaCooldownMs: Long = 5 * 60 * 1_000L,
) {
    val orderedModels: List<String>
        get() = (listOf(primaryModel) + fallbackModels).map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    override fun toString(): String =
        "LlmGatewayConfig(baseUrl=$baseUrl, apiKey=***, primaryModel=$primaryModel, fallbackModels=$fallbackModels, effort=$defaultReasoningEffort)"

    companion object {
        fun fromEnvOrDotenv(dotenvCandidates: List<File> = defaultDotenvCandidates()): LlmGatewayConfig? {
            val fileMap = LinkedHashMap<String, String>()
            for (f in dotenvCandidates) {
                if (f.isFile && f.canRead()) {
                    f.readLines().forEach { raw ->
                        val line = raw.trim()
                        if (line.isNotEmpty() && !line.startsWith("#") && '=' in line) {
                            val idx = line.indexOf('=')
                            val k = line.substring(0, idx).trim()
                            val v = line.substring(idx + 1).trim().removeSurrounding("\"").removeSurrounding("'")
                            if (k.isNotEmpty() && !fileMap.containsKey(k)) {
                                fileMap[k] = v
                            }
                        }
                    }
                    break
                }
            }
            fun lookup(vararg keys: String): String? {
                for (k in keys) {
                    val envVal = System.getenv(k)?.trim()
                    if (!envVal.isNullOrEmpty()) return envVal
                    val dotVal = fileMap[k]?.trim()
                    if (!dotVal.isNullOrEmpty()) return dotVal
                }
                return null
            }

            val openAiKey = lookup("OPENAI_API_KEY")
            val legacyGatewayKey = lookup("LLM_GATEWAY_KEY")
            val (key, rawBase) = when {
                !openAiKey.isNullOrEmpty() -> openAiKey to (lookup("OPENAI_BASE_URL") ?: "https://api.xiaomimimo.com/v1")
                !legacyGatewayKey.isNullOrEmpty() -> legacyGatewayKey to (lookup("LLM_GATEWAY_BASE_URL") ?: "http://127.0.0.1:4000/v1")
                else -> return null
            }
            val normalizedBase = normalizeOpenAiV1Url(rawBase)
            val primary = lookup("MILOCO_PRIMARY_MODEL") ?: "mimo-v2.6-pro"
            val fallbacks = (lookup("MILOCO_FALLBACK_MODELS") ?: "mimo-v2.6-flash")
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            val effort = lookup("MILOCO_REASONING_EFFORT") ?: "auto"
            return LlmGatewayConfig(
                baseUrl = normalizedBase,
                apiKey = key,
                primaryModel = primary,
                fallbackModels = fallbacks,
                defaultReasoningEffort = effort,
            )
        }

        fun normalizeOpenAiV1Url(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            return when {
                trimmed.endsWith("/v1") -> trimmed
                trimmed.endsWith("/v1beta") -> trimmed.removeSuffix("/v1beta") + "/v1"
                else -> "$trimmed/v1"
            }
        }

        private fun defaultDotenvCandidates(): List<File> = listOf(
            File(".env"),
            File("../.env"),
        )
    }
}

class GatewayHttpException(
    val statusCode: Int,
    val responseBody: String,
    val model: String,
) : RuntimeException("Gateway HTTP $statusCode on model '$model': ${responseBody.take(280)}")

/**
 * Normalizes provider-specific parameter quirks across:
 * - `glm-5.3-flash` / `glm-5.3` (always-on thinking: `low | high | max`, text-only)
 * - `glm-5.4` (always-on thinking: `low | medium | high | max`, native vision)
 * - `gpt-6*` (plain-string `system`, strips `max_tokens` and `response_format`)
 * - `mimo-v2.6-*` (binary `thinking: {"type": "enabled"|"disabled"}`, strips `reasoning_effort`)
 */
object ProviderDialects {
    fun modelSupportsAudio(model: String): Boolean {
        val m = model.lowercase()
        return m.startsWith("gemini-2.5") ||
            m.startsWith("gemini-3") ||
            "gpt-4o-audio" in m ||
            "gpt-audio" in m ||
            "omni" in m ||
            "gemma-4" in m ||
            "gemma4" in m
    }

    fun modelSupportsVision(model: String): Boolean {
        val m = model.lowercase()
        return m.endsWith("glm-5.4") ||
            m.endsWith("deepseek-v4.1-flash") ||
            m.startsWith("gpt-6") ||
            m.startsWith("gpt-5") ||
            m.startsWith("gpt-4o") ||
            m.startsWith("gemini") ||
            m.startsWith("claude") ||
            "-vl" in m ||
            "vl:" in m ||
            "vision" in m ||
            "llava" in m ||
            "gemma3" in m ||
            "gemma-3" in m ||
            "gemma4" in m ||
            "gemma-4" in m ||
            "minicpm-v" in m ||
            "internvl" in m ||
            "pixtral" in m
    }

    fun buildChatCompletionsPayload(
        model: String,
        request: ChatCompletionRequest,
        allowImages: Boolean,
        allowAudio: Boolean = false,
    ): JsonObject {
        val lower = model.lowercase()
        val isCodex = lower.startsWith("gpt-6")
        val isMimo = lower.startsWith("mimo-v2.6")
        val isGlm53OrDeepseek = lower.startsWith("glm-5.3") || "deepseek" in lower
        val canSendImages = allowImages && modelSupportsVision(model)
        val canSendAudio = allowAudio && modelSupportsAudio(model)

        val normalizedMessages = normalizeMessages(
            messages = request.messages,
            mergeSystemPlain = isCodex,
            includeImages = canSendImages,
            includeAudio = canSendAudio,
        )

        return buildJsonObject {
            put("model", model)
            put("messages", normalizedMessages)

            if (!isCodex && request.maxTokens > 0) {
                put("max_tokens", request.maxTokens)
            }

            when {
                isMimo -> {
                    val enabled = request.reasoningEffort.lowercase() !in setOf("none", "disabled", "low")
                    put(
                        "thinking",
                        buildJsonObject {
                            put("type", if (enabled) "enabled" else "disabled")
                        },
                    )
                }
                isGlm53OrDeepseek -> {
                    // Both glm-5.3* and deepseek* support reasoning_effort in {low, high, max}
                    if ("deepseek" in lower && request.reasoningEffort.lowercase() in setOf("none", "disabled")) {
                        put("thinking", buildJsonObject { put("type", "disabled") })
                    } else {
                        val effort = when (request.reasoningEffort.lowercase()) {
                            "max" -> "max"
                            "high", "xhigh", "medium" -> "high"
                            else -> "low"
                        }
                        put("reasoning_effort", effort)
                    }
                }
                isCodex -> {
                    val effort = when (request.reasoningEffort.lowercase()) {
                        "none" -> if (lower.contains("terra") || lower.contains("luna")) "none" else "low"
                        "low", "medium", "high", "xhigh", "max" -> request.reasoningEffort.lowercase()
                        else -> "low"
                    }
                    put("reasoning_effort", effort)
                }
                else -> {
                    // glm-5.4 / deepseek-*
                    val effort = when (request.reasoningEffort.lowercase()) {
                        "low", "medium", "high", "max" -> request.reasoningEffort.lowercase()
                        "xhigh" -> "high"
                        else -> "low"
                    }
                    put("reasoning_effort", effort)
                }
            }

            if (request.tools.isNotEmpty()) {
                put(
                    "tools",
                    buildJsonArray {
                        for (tool in request.tools) {
                            add(
                                buildJsonObject {
                                    put("type", "function")
                                    put(
                                        "function",
                                        buildJsonObject {
                                            put("name", tool.name)
                                            put("description", tool.description)
                                            put("parameters", tool.parametersSchema)
                                        },
                                    )
                                },
                            )
                        }
                    },
                )
                put("tool_choice", "auto")
            }
        }
    }

    private fun normalizeMessages(
        messages: List<ChatMessage>,
        mergeSystemPlain: Boolean,
        includeImages: Boolean,
        includeAudio: Boolean = false,
    ): JsonArray {
        val out = ArrayList<JsonObject>()
        if (mergeSystemPlain) {
            val sysJoined = messages.filter { it.role == ChatRole.SYSTEM }
                .joinToString("\n\n") { it.content }
                .trim()
            if (sysJoined.isNotEmpty()) {
                out.add(
                    buildJsonObject {
                        put("role", "system")
                        put("content", sysJoined)
                    },
                )
            }
        }

        for (msg in messages) {
            if (mergeSystemPlain && msg.role == ChatRole.SYSTEM) continue
            val roleStr = when (msg.role) {
                ChatRole.SYSTEM -> "system"
                ChatRole.USER -> "user"
                ChatRole.ASSISTANT -> "assistant"
                ChatRole.TOOL -> "tool"
            }

            out.add(
                buildJsonObject {
                    put("role", roleStr)
                    val msgAudios = if (includeAudio) msg.allAudios().filterNot { it.localOnly } else emptyList()
                    val hasImgParts = includeImages && msg.images.isNotEmpty()
                    val hasAudioPart = msgAudios.isNotEmpty()
                    if (msg.role == ChatRole.USER && (hasImgParts || hasAudioPart)) {
                        put(
                            "content",
                            buildJsonArray {
                                if (msg.content.isNotEmpty()) {
                                    add(
                                        buildJsonObject {
                                            put("type", "text")
                                            put("text", msg.content)
                                        },
                                    )
                                }
                                if (hasImgParts) {
                                    for (img in msg.images) {
                                        add(
                                            buildJsonObject {
                                                put("type", "image_url")
                                                put(
                                                    "image_url",
                                                    buildJsonObject {
                                                        put("url", "data:${img.mimeType};base64,${img.base64Data}")
                                                    },
                                                )
                                            },
                                        )
                                    }
                                }
                                if (hasAudioPart) {
                                    for (aud in msgAudios) {
                                        add(
                                            buildJsonObject {
                                                put("type", "input_audio")
                                                put(
                                                    "input_audio",
                                                    buildJsonObject {
                                                        put("data", aud.base64Data)
                                                        put("format", aud.format)
                                                    },
                                                )
                                            },
                                        )
                                    }
                                }
                            },
                        )
                    } else {
                        put("content", msg.content)
                    }

                    if (msg.role == ChatRole.ASSISTANT && msg.toolCalls.isNotEmpty()) {
                        put(
                            "tool_calls",
                            buildJsonArray {
                                for (tc in msg.toolCalls) {
                                    add(
                                        buildJsonObject {
                                            put("id", tc.id)
                                            put("type", "function")
                                            put(
                                                "function",
                                                buildJsonObject {
                                                    put("name", tc.name)
                                                    put("arguments", tc.argumentsJson)
                                                },
                                            )
                                        },
                                    )
                                }
                            },
                        )
                    }
                    if (msg.role == ChatRole.TOOL && msg.toolCallId != null) {
                        put("tool_call_id", msg.toolCallId)
                        msg.toolName?.let { put("name", it) }
                    }
                },
            )
        }
        return JsonArray(out)
    }
}

/**
 * Caller-owned resilient LLM Gateway router:
 * - Enforces `EgressPolicy` (`zeroEgress`, `allowTextStateEgress`, `allowKeyframeEgress`);
 * - Instant 0ms fallback from primary model to fallback models upon quota/weekly-cap exhaustion
 *   (`402` or `400/403/429` matching `1310` / `使用上限` / `限额` / `套餐` / `额度` / `余额` / `quota`), caching
 *   the exhausted model for `quotaCooldownMs` (default 5m) so multi-step turns don't waste repeated 429 roundtrips;
 * - Enforces `EMERGENCY_VERIFIER` hard timeouts (`<=6s` connect, `<=16s` total, `0` retries) per `docs/architecture.md` §4.5.
 */
class ResilientLlmRouter(
    config: LlmGatewayConfig,
    private val baseHttpClient: OkHttpClient = OkHttpClient(),
    private val localFallbackBackend: InferenceBackend? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onHealthChanged: ((LlmHealthStatus) -> Unit)? = null,
    private val liveEgressPolicyProvider: (() -> EgressPolicy)? = null,
) : InferenceBackend {
    private val configRef = AtomicReference(config)

    fun currentConfig(): LlmGatewayConfig = configRef.get()

    fun updateConfig(next: LlmGatewayConfig) {
        configRef.set(next)
        quotaCooldownUntilMs.clear()
        healthRef.set(LlmHealthStatus(state = LlmHealthState.HEALTHY, model = next.primaryModel, updatedAtMs = clockMs()))
    }

    private fun isLocalOnlyByLivePolicy(): Boolean {
        val fb = localFallbackBackend ?: return false
        if (!fb.isLocalOnDevice) return false
        val pol = liveEgressPolicyProvider?.invoke() ?: return false
        return pol.zeroEgress || !pol.allowTextStateEgress
    }

    override val backendName: String
        get() = "resilient-gateway(${configRef.get().orderedModels.joinToString("->")})"

    override val isLocalOnDevice: Boolean
        get() = isLocalOnlyByLivePolicy()

    override val prefersLocalInference: Boolean
        get() {
            if (isLocalOnlyByLivePolicy()) return true
            val fb = localFallbackBackend ?: return false
            if (!fb.prefersLocalInference) return false
            val h = healthRef.get()
            return h.state == LlmHealthState.RECOVERABLE_BACKOFF && h.retryAfterMs > clockMs()
        }

    override val supportsVision: Boolean
        get() = if (isLocalOnlyByLivePolicy()) {
            localFallbackBackend?.supportsVision == true
        } else {
            ProviderDialects.modelSupportsVision(configRef.get().primaryModel)
        }

    override val supportsAudio: Boolean
        get() {
            if (isLocalOnlyByLivePolicy()) {
                return localFallbackBackend?.supportsAudio == true
            }
            val now = clockMs()
            val cfg = configRef.get()
            val active = cfg.orderedModels.filter { (quotaCooldownUntilMs[it] ?: 0L) <= now }
                .ifEmpty { cfg.orderedModels }
            return ProviderDialects.modelSupportsAudio(active.first())
        }

    private val quotaCooldownUntilMs = ConcurrentHashMap<String, Long>()
    private val healthRef = AtomicReference(LlmHealthStatus(state = LlmHealthState.HEALTHY, model = config.primaryModel))

    fun currentHealthStatus(): LlmHealthStatus = healthRef.get()

    private fun updateHealth(next: LlmHealthStatus) {
        val prev = healthRef.getAndSet(next)
        if (prev.state != next.state || prev.message != next.message || prev.retryAfterMs != next.retryAfterMs) {
            runCatching { onHealthChanged?.invoke(next) }
        }
    }

    private fun recordHealthy(model: String) {
        val cur = healthRef.get()
        if (cur.state != LlmHealthState.HEALTHY || cur.consecutiveFailures > 0 || cur.model != model) {
            updateHealth(
                LlmHealthStatus(
                    state = LlmHealthState.HEALTHY,
                    message = "云端模型连接正常",
                    model = model,
                    updatedAtMs = clockMs(),
                    retryAfterMs = 0L,
                    consecutiveFailures = 0,
                ),
            )
        }
    }

    private fun recordFailure(err: Throwable, model: String) {
        val now = clockMs()
        val prevFailures = healthRef.get().consecutiveFailures + 1
        val next = when {
            err is GatewayHttpException && err.statusCode in setOf(401, 403) && !isQuotaExhausted(err.statusCode, err.responseBody) -> {
                LlmHealthStatus(
                    state = LlmHealthState.CONFIG_ERROR,
                    message = "网关鉴权失败 (HTTP ${err.statusCode})，请检查 API Key 是否有效",
                    model = model,
                    updatedAtMs = now,
                    retryAfterMs = 0L,
                    consecutiveFailures = prevFailures,
                )
            }
            err is GatewayHttpException && err.statusCode == 404 -> {
                LlmHealthStatus(
                    state = LlmHealthState.CONFIG_ERROR,
                    message = "模型「$model」不存在或网关路径有误 (HTTP 404)",
                    model = model,
                    updatedAtMs = now,
                    retryAfterMs = 0L,
                    consecutiveFailures = prevFailures,
                )
            }
            err is GatewayHttpException && isQuotaExhausted(err.statusCode, err.responseBody) -> {
                LlmHealthStatus(
                    state = LlmHealthState.RECOVERABLE_BACKOFF,
                    message = "模型「$model」额度或频次受限，已自动冷却并尝试备用通道",
                    model = model,
                    updatedAtMs = now,
                    retryAfterMs = now + configRef.get().quotaCooldownMs,
                    consecutiveFailures = prevFailures,
                )
            }
            else -> {
                val backoffMs = minOf(60_000L, 15_000L * prevFailures.coerceAtMost(4))
                LlmHealthStatus(
                    state = LlmHealthState.RECOVERABLE_BACKOFF,
                    message = "云端网关短暂波动：${err.message?.take(80) ?: err::class.simpleName}",
                    model = model,
                    updatedAtMs = now,
                    retryAfterMs = now + backoffMs,
                    consecutiveFailures = prevFailures,
                )
            }
        }
        updateHealth(next)
    }

    override suspend fun resetSessionKvCache() {
        localFallbackBackend?.resetSessionKvCache()
    }

    override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
        fun effectiveEgressPolicy(): EgressPolicy {
            val reqPol = request.egressPolicy
            val livePol = liveEgressPolicyProvider?.invoke() ?: return reqPol
            // Strictly intersect live & request policies so mid-backoff revocation takes effect immediately
            // while a later broadening can never widen an older restricted request.
            return EgressPolicy(
                zeroEgress = reqPol.zeroEgress || livePol.zeroEgress,
                allowTextStateEgress = reqPol.allowTextStateEgress && livePol.allowTextStateEgress,
                allowKeyframeEgress = reqPol.allowKeyframeEgress && livePol.allowKeyframeEgress,
                allowAudioAsrEgress = reqPol.allowAudioAsrEgress && livePol.allowAudioAsrEgress,
                allowPublicReadOnlyTools = reqPol.allowPublicReadOnlyTools && livePol.allowPublicReadOnlyTools,
            )
        }

        val hasAudioAttachment = request.messages.any { it.audio != null }
        val hasImageAttachment = request.messages.any { it.images.isNotEmpty() }
        fun localFallbackSupports(fb: InferenceBackend): Boolean =
            (!hasAudioAttachment || fb.supportsAudio) && (!hasImageAttachment || fb.supportsVision)
        fun allowsRemoteRequest(policy: EgressPolicy): Boolean =
            !policy.zeroEgress && policy.allowTextStateEgress &&
                (!hasImageAttachment || policy.canSendKeyframes) &&
                (!hasAudioAttachment || policy.canSendAudioAsr)

        suspend fun completeFallback(fallback: InferenceBackend): ChatCompletionResponse {
            val policy = effectiveEgressPolicy()
            if (hasAudioAttachment && !fallback.isLocalOnDevice && !allowsRemoteRequest(policy)) {
                throw MilocoException.PrivacyGateRejected("原始语音仅可交给本地推理，远端回退未获授权")
            }
            return fallback.complete(request.copy(egressPolicy = policy))
        }

        val initialPolicy = effectiveEgressPolicy()
        val isEmergencyVerifier = request.profile == InferenceCallProfile.EMERGENCY_VERIFIER
        if (!allowsRemoteRequest(initialPolicy)) {
            if (!isEmergencyVerifier) {
                localFallbackBackend?.takeIf { localFallbackSupports(it) }?.let { return completeFallback(it) }
            }
            throw MilocoException.PrivacyGateRejected(
                "当前 EgressPolicy 禁止本次远端请求所含数据外发 (zeroEgress=${initialPolicy.zeroEgress})",
            )
        }
        val (connectSecs, readSecs, totalBudgetMs, maxAttempts) = when (request.profile) {
            InferenceCallProfile.NORMAL_BUTLER -> Quad(5L, 45L, 120_000L, 3)
            // §4.5 & §4.7: <=6s connect/TTFB, <=16s hard total budget across ALL models combined, 0 retries!
            InferenceCallProfile.EMERGENCY_VERIFIER -> Quad(6L, 6L, 16_000L, 1)
            InferenceCallProfile.DREAMING_BATCH -> Quad(10L, 60L, 120_000L, 2)
        }

        val startedAtMs = clockMs()
        // Enforce active circuit-breaker backoff for non-emergency turns so banner & router stay 100% consistent!
        if (!isEmergencyVerifier) {
            val curHealth = healthRef.get()
            if (curHealth.state == LlmHealthState.RECOVERABLE_BACKOFF && curHealth.retryAfterMs > startedAtMs) {
                if (localFallbackBackend != null && localFallbackSupports(localFallbackBackend)) {
                    return completeFallback(localFallbackBackend)
                }
                if (curHealth.consecutiveFailures >= 2) {
                    val remSecs = ((curHealth.retryAfterMs - startedAtMs + 999L) / 1_000L).coerceAtLeast(1L)
                    throw IOException("云端网关熔断冷却中（剩余 ${remSecs}s）：${curHealth.message}")
                }
            }
        }
        val deadlineAtMs = startedAtMs + totalBudgetMs
        val now = startedAtMs
        val cfg = configRef.get()
        val allModels = cfg.orderedModels
        val activeModels = allModels.filter { (quotaCooldownUntilMs[it] ?: 0L) <= now }
            .ifEmpty { allModels }

        var lastError: Throwable? = null
        var anyFallback = activeModels.first() != cfg.primaryModel

        modelLoop@ for ((modelIdx, model) in activeModels.withIndex()) {
            if (modelIdx > 0) anyFallback = true
            val attemptPolicy = effectiveEgressPolicy()
            if (!allowsRemoteRequest(attemptPolicy)) {
                if (!isEmergencyVerifier) {
                    localFallbackBackend?.takeIf { localFallbackSupports(it) }?.let { return completeFallback(it) }
                }
                throw MilocoException.PrivacyGateRejected("外发策略在重试期间已收紧，中止远端请求")
            }
            val modelSupportsAudio = ProviderDialects.modelSupportsAudio(model)
            val currentTurnHasAudio = request.messages.lastOrNull { it.role == ChatRole.USER }?.audio != null
            // Never silently drop a live current-turn audio clip; if only prior history carried optional audio
            // clips and the primary audio-capable model failed over, allow healthy text-only fallbacks cleanly.
            if (currentTurnHasAudio && !modelSupportsAudio) {
                lastError = IOException("Model '$model' does not support native audio input; cannot silently drop audio attachment")
                continue@modelLoop
            }
            if (hasImageAttachment && !ProviderDialects.modelSupportsVision(model)) {
                lastError = IOException("Model '$model' does not support vision input; cannot silently drop image attachment")
                continue@modelLoop
            }

            for (attempt in 1..maxAttempts) {
                // Re-check live egress authorization before EVERY outbound HTTP attempt (including backoff retries)!
                val liveNow = effectiveEgressPolicy()
                if (!allowsRemoteRequest(liveNow)) {
                    if (!isEmergencyVerifier) {
                        localFallbackBackend?.takeIf { localFallbackSupports(it) }?.let { return completeFallback(it) }
                    }
                    throw MilocoException.PrivacyGateRejected("外发策略在退避期间已撤销，中止远端重试")
                }
                val remainingMs = deadlineAtMs - clockMs()
                if (remainingMs <= 150L) {
                    lastError = lastError ?: IOException("Inference total budget (${totalBudgetMs}ms) exceeded")
                    break@modelLoop
                }
                val perCallCapMs = if (isEmergencyVerifier) {
                    minOf(remainingMs, 16_000L)
                } else {
                    minOf(remainingMs, readSecs * 1_000L)
                }
                val callClient = baseHttpClient.newBuilder()
                    .connectTimeout(minOf(connectSecs * 1_000L, perCallCapMs), TimeUnit.MILLISECONDS)
                    .readTimeout(minOf(readSecs * 1_000L, perCallCapMs), TimeUnit.MILLISECONDS)
                    .writeTimeout(minOf(15_000L, perCallCapMs), TimeUnit.MILLISECONDS)
                    .callTimeout(perCallCapMs, TimeUnit.MILLISECONDS)
                    .retryOnConnectionFailure(false)
                    .build()

                try {
                    val payloadObj = ProviderDialects.buildChatCompletionsPayload(
                        model = model,
                        request = request,
                        allowImages = liveNow.canSendKeyframes,
                        allowAudio = liveNow.canSendAudioAsr && modelSupportsAudio,
                    )
                    val rawResp = executeHttpPost(callClient, cfg, payloadObj.toString(), model)
                    val parsed = parseCompletionResponse(rawResp, fallbackModel = model, fallbackTriggered = anyFallback)
                    recordHealthy(parsed.modelUsed)
                    return parsed
                } catch (httpErr: GatewayHttpException) {
                    lastError = httpErr
                    if (isQuotaExhausted(httpErr.statusCode, httpErr.responseBody)) {
                        quotaCooldownUntilMs[model] = clockMs() + cfg.quotaCooldownMs
                        break // Advance 0ms to next fallback tier!
                    }
                    if (httpErr.statusCode !in TRANSIENT_HTTP_CODES) {
                        recordFailure(httpErr, model)
                        throw httpErr // Genuine 400/401/403/422 caller/auth error -> fail fast!
                    }
                } catch (ioErr: IOException) {
                    lastError = ioErr
                    if (isEmergencyVerifier) {
                        recordFailure(ioErr, model)
                        // On emergency verification network/timeout failure, NEVER spend another 6-16s trying fallback HTTP models:
                        // fail fast so RiskRouter triggers local/LAN degraded siren immediately!
                        throw ioErr
                    }
                }

                if (attempt < maxAttempts) {
                    val backoffMs = ((1L shl (attempt - 1)) * 500L) + Random.nextLong(0L, 250L)
                    delay(backoffMs)
                }
            }
        }

        // CRITICAL SAFETY INVARIANT: Never route EMERGENCY_VERIFIER to a local/scripted fallback on gateway failure,
        // and never silently drop required media attachments when falling back to a text-only local IPC backend!
        lastError?.let { recordFailure(it, cfg.primaryModel) }
        if (!isEmergencyVerifier && localFallbackBackend != null) {
            val mediaSupportedByFallback =
                (!hasImageAttachment || localFallbackBackend.supportsVision) &&
                    (!hasAudioAttachment || localFallbackBackend.supportsAudio)
            if (mediaSupportedByFallback) {
                return completeFallback(localFallbackBackend)
            }
        }
        throw (lastError ?: IOException("All configured LLM models failed: $allModels"))
    }

    private data class Quad(val a: Long, val b: Long, val c: Long, val d: Int)

    /**
     * Cancellable async OkHttp execution: coroutine cancellation (from `withTimeoutOrNull(18_000)` or priority preemption)
     * immediately invokes `call.cancel()`, tearing down the underlying socket in 0ms!
     */
    private suspend fun executeHttpPost(
        client: OkHttpClient,
        cfg: LlmGatewayConfig,
        jsonBody: String,
        model: String,
    ): String =
        suspendCancellableCoroutine { cont ->
            val req = Request.Builder()
                .url("${cfg.baseUrl.trimEnd('/')}/chat/completions")
                .header("Authorization", "Bearer ${cfg.apiKey}")
                .header("Content-Type", "application/json")
                .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val call = client.newCall(req)
            cont.invokeOnCancellation {
                runCatching { call.cancel() }
            }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        response.use { resp ->
                            val bodyStr = runCatching { resp.body?.string().orEmpty() }.getOrDefault("")
                            if (!cont.isActive) return
                            if (!resp.isSuccessful) {
                                cont.resumeWithException(GatewayHttpException(resp.code, bodyStr, model))
                            } else {
                                cont.resume(bodyStr)
                            }
                        }
                    }
                },
            )
        }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val TRANSIENT_HTTP_CODES = setOf(408, 429, 500, 502, 503, 504)
        private val QUOTA_TOKENS = listOf(
            "1310",
            "使用上限",
            "限额",
            "套餐",
            "额度",
            "余额",
            "预扣费",
            "quota",
            "insufficient",
            "balance",
            "credit",
            "exhausted",
        )
        private val parser = Json { ignoreUnknownKeys = true }

        fun isQuotaExhausted(statusCode: Int, body: String): Boolean {
            if (statusCode == 402) return true
            if (statusCode in setOf(400, 403, 429)) {
                val lower = body.lowercase()
                return QUOTA_TOKENS.any { it in lower }
            }
            return false
        }

        fun parseCompletionResponse(
            rawBody: String,
            fallbackModel: String,
            fallbackTriggered: Boolean,
        ): ChatCompletionResponse {
            val root = parser.parseToJsonElement(rawBody).jsonObject
            val modelUsed = root["model"]?.jsonPrimitive?.contentOrNull ?: fallbackModel
            val choice = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject
                ?: error("Missing choices[0] in gateway response: ${rawBody.take(240)}")
            val finishReason = choice["finish_reason"]?.jsonPrimitive?.contentOrNull ?: "stop"
            val msg = choice["message"]?.jsonObject ?: buildJsonObject {}
            val rawText = msg["content"]?.jsonPrimitive?.contentOrNull
            val rawContent = rawText.orEmpty()
            val fieldReasoning = msg["reasoning_content"]?.jsonPrimitive?.contentOrNull
                ?.trim()?.takeIf { it.isNotEmpty() }
                ?: msg["reasoning"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

            // Separate inline `<think>...</think>` blocks if any endpoint embeds them inside `content`
            val thinkRegex = Regex("<think>([\\s\\S]*?)</think>", RegexOption.IGNORE_CASE)
            val inlineThinks = thinkRegex.findAll(rawContent).map { it.groupValues[1].trim() }.filter { it.isNotEmpty() }.toList()
            val content = if (inlineThinks.isNotEmpty()) thinkRegex.replace(rawContent, "").trim() else rawContent
            val combinedReasoning = listOfNotNull(
                fieldReasoning,
                inlineThinks.takeIf { it.isNotEmpty() }?.joinToString("\n"),
            ).joinToString("\n").trim().takeIf { it.isNotEmpty() }

            val toolCalls = msg["tool_calls"]?.jsonArray?.mapNotNull { el ->
                val obj = el.jsonObject
                val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: "call_0"
                val fn = obj["function"]?.jsonObject ?: return@mapNotNull null
                val name = fn["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val args = fn["arguments"]?.jsonPrimitive?.contentOrNull ?: "{}"
                ChatToolCall(id = id, name = name, argumentsJson = args)
            }.orEmpty()

            val usageObj = root["usage"]?.jsonObject
            val promptToks = usageObj?.get("prompt_tokens")?.jsonPrimitive?.intOrNull ?: 0
            val compToks = usageObj?.get("completion_tokens")?.jsonPrimitive?.intOrNull ?: 0
            val totalToks = usageObj?.get("total_tokens")?.jsonPrimitive?.intOrNull ?: (promptToks + compToks)
            val cachedToks = usageObj?.get("prompt_tokens_details")?.jsonObject
                ?.get("cached_tokens")?.jsonPrimitive?.intOrNull ?: 0

            return ChatCompletionResponse(
                modelUsed = modelUsed,
                content = content,
                toolCalls = toolCalls,
                finishReason = finishReason,
                usage = TokenUsage(
                    promptTokens = promptToks,
                    cachedPromptTokens = cachedToks,
                    completionTokens = compToks,
                    totalTokens = totalToks,
                ),
                fallbackTriggered = fallbackTriggered,
                reasoningContent = combinedReasoning,
                rawOutput = rawText,
            )
        }
    }
}

/**
 * Automatic keyframe vision-to-text describer (`docs/architecture.md` §4.1) when the primary Tier 2
 * model (`glm-5.3-flash`) is text-only: routes keyframes through vision-capable fallback models
 * ONLY when `EgressPolicy` permits keyframe egress.
 */
class GatewayVisionDescriber(
    private val config: LlmGatewayConfig,
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val liveEgressPolicyProvider: (() -> EgressPolicy)? = null,
) : VisionDescriber {
    override val describerName: String = "gateway-vision-describer(${config.visionModels.joinToString("->")})"

    override suspend fun describeKeyframes(
        keyframes: List<MediaRef>,
        frameBytesLookup: suspend (MediaRef) -> ByteArray?,
        egressPolicy: EgressPolicy,
    ): List<String> {
        if (keyframes.isEmpty() || egressPolicy.zeroEgress || !egressPolicy.allowTextStateEgress || !egressPolicy.allowKeyframeEgress) {
            return emptyList()
        }
        val attachments = ArrayList<ChatImageAttachment>()
        for (kf in keyframes) {
            val bytes = frameBytesLookup(kf) ?: continue
            attachments.add(
                ChatImageAttachment(
                    cameraId = kf.cameraId,
                    frameId = kf.frameId,
                    base64Data = Base64.getEncoder().encodeToString(bytes),
                ),
            )
        }
        if (attachments.isEmpty()) return emptyList()

        val visionRouter = ResilientLlmRouter(
            config = config.copy(
                primaryModel = config.visionModels.firstOrNull() ?: "glm-5.4",
                fallbackModels = config.visionModels.drop(1),
            ),
            baseHttpClient = httpClient,
            liveEgressPolicyProvider = liveEgressPolicyProvider,
        )
        val resp = visionRouter.complete(
            ChatCompletionRequest(
                messages = listOf(
                    ChatMessage(
                        role = ChatRole.SYSTEM,
                        content = "你是家庭客观视觉观察器。用单句中文客观描述画面中的人/家电/烟火状态，严禁猜测身份姓名。",
                    ),
                    ChatMessage(
                        role = ChatRole.USER,
                        content = "请逐张客观描述这 ${attachments.size} 张已隐私遮蔽关键帧。",
                        images = attachments,
                    ),
                ),
                reasoningEffort = config.defaultReasoningEffort,
                maxTokens = 1024,
                egressPolicy = egressPolicy,
            ),
        )
        return listOf(resp.content.trim()).filter { it.isNotEmpty() }
    }
}

/**
 * Calibrated Tier-1 Gatekeeper (`p_wake` in `[0, 1]`, threshold `tau = 0.45f`),
 * intercepting ~90% of calm periodic ticks at 0 LLM tokens while passing 100% of
 * visual diffs, abrupt telemetry slopes, occupancy arrivals, and safety cues.
 */
class CalibratedHeuristicGateModel(
    private val wakeThreshold: Float = 0.45f,
) : GateModel {
    override val modelName: String = "calibrated-tier1-gate(tau=$wakeThreshold)"

    override suspend fun evaluateWake(summaryText: String, hasVisualDiff: Boolean): GateDecision {
        val text = summaryText.lowercase()
        val prob = when {
            listOf("烟雾", "火", "漏水", "燃气", "告警", "跌倒", "闯入", "alarm", "smoke").any { it in text } -> 0.97f
            listOf("人工接管", "突变", "运行完成", "开锁", "开门", "连入", "wifi_joined").any { it in text } -> 0.88f
            hasVisualDiff -> 0.76f
            listOf("静坐", "30m", "30 分钟", "co2", "1200").any { it in text } -> 0.72f
            text.isBlank() || listOf("平稳", "被动心跳", "常规心跳", "无新增").any { it in text } -> 0.06f
            else -> 0.14f
        }
        val wake = prob >= wakeThreshold
        val reason = if (wake) "p_wake=${"%.2f".format(prob)} >= $wakeThreshold，唤醒主脑核查" else "p_wake=${"%.2f".format(prob)} < $wakeThreshold，全屋平稳免唤醒"
        return GateDecision(shouldWakeButler = wake, calibratedProbability = prob, reason = reason)
    }
}

data class GatewayPreflightResult(
    val ok: Boolean,
    val latencyMs: Long,
    val message: String,
    val modelCount: Int = 0,
    val completionVerified: Boolean = false,
    val healthState: LlmHealthState = if (ok) LlmHealthState.HEALTHY else LlmHealthState.RECOVERABLE_BACKOFF,
)

/**
 * Two-stage OpenAI-compatible gateway preflight prober & anti-phishing origin comparator:
 * 1. `GET /models` verifying valid OpenAI JSON `data` array;
 * 2. Minimal `POST /chat/completions` (`max_tokens = 1`) confirming the API key & chosen model
 *    genuinely complete requests and distinguishing `CONFIG_ERROR` (401/403/404) from `RECOVERABLE_BACKOFF`.
 */
object GatewayPreflightProber {
    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    /**
     * Strict fail-closed origin comparison (`scheme://host:effectivePort`) used to prevent
     * reusing a saved API key when a user edits the gateway URL to a different host.
     */
    fun sameOrigin(urlA: String, urlB: String): Boolean {
        val a = canonicalOrigin(urlA) ?: return false
        val b = canonicalOrigin(urlB) ?: return false
        return a == b
    }

    fun canonicalOrigin(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase()?.takeIf { it == "http" || it == "https" } ?: return null
        val host = uri.host?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
        val port = when {
            uri.port > 0 -> uri.port
            scheme == "https" -> 443
            else -> 80
        }
        return "$scheme://$host:$port"
    }

    fun probeTwoStage(
        baseUrl: String,
        apiKey: String,
        modelId: String,
        httpClient: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build(),
    ): GatewayPreflightResult {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            return GatewayPreflightResult(
                ok = false,
                latencyMs = 0L,
                message = "尚未填写网关 API Key",
                healthState = LlmHealthState.CONFIG_ERROR,
            )
        }
        val cleanUrl = LlmGatewayConfig.normalizeOpenAiV1Url(baseUrl)
        val t0 = System.currentTimeMillis()
        var modelCount = 0

        // Stage 1: GET /models
        try {
            val modelsReq = Request.Builder()
                .url("$cleanUrl/models")
                .header("Authorization", "Bearer $cleanKey")
                .get()
                .build()
            httpClient.newCall(modelsReq).execute().use { resp ->
                val dt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val state = if (resp.code in setOf(401, 403, 404)) {
                        LlmHealthState.CONFIG_ERROR
                    } else {
                        LlmHealthState.RECOVERABLE_BACKOFF
                    }
                    return GatewayPreflightResult(
                        ok = false,
                        latencyMs = dt,
                        message = "阶段 1 (/models) 返回 HTTP ${resp.code}：${if (state == LlmHealthState.CONFIG_ERROR) "请检查 API Key 或网关路径" else "网关暂忙，请稍后重试"}",
                        healthState = state,
                    )
                }
                val dataArr = runCatching {
                    json.parseToJsonElement(body).jsonObject["data"]?.jsonArray
                }.getOrNull()
                if (dataArr == null) {
                    return GatewayPreflightResult(
                        ok = false,
                        latencyMs = dt,
                        message = "网关返回非 OpenAI JSON 格式（可能被代理拦截或 URL 路径有误）",
                        healthState = LlmHealthState.CONFIG_ERROR,
                    )
                }
                modelCount = dataArr.size
            }
        } catch (err: Exception) {
            val dt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
            return GatewayPreflightResult(
                ok = false,
                latencyMs = dt,
                message = "无法连上网关：${err.message ?: err::class.simpleName}",
                healthState = LlmHealthState.RECOVERABLE_BACKOFF,
            )
        }

        // Stage 2: Minimal real chat completion (`max_tokens = 1`)
        val targetModel = modelId.trim().ifEmpty { "mimo-v2.6-pro" }
        try {
            val payload = ProviderDialects.buildChatCompletionsPayload(
                model = targetModel,
                request = ChatCompletionRequest(
                    messages = listOf(ChatMessage(role = ChatRole.USER, content = "ping")),
                    reasoningEffort = "none",
                    maxTokens = 1,
                ),
                allowImages = false,
            )
            val compReq = Request.Builder()
                .url("$cleanUrl/chat/completions")
                .header("Authorization", "Bearer $cleanKey")
                .header("Content-Type", "application/json")
                .post(payload.toString().toRequestBody(jsonMediaType))
                .build()
            httpClient.newCall(compReq).execute().use { resp ->
                val dt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val isQuota = ResilientLlmRouter.isQuotaExhausted(resp.code, body)
                    val state = if (!isQuota && resp.code in setOf(400, 401, 403, 404, 422)) {
                        LlmHealthState.CONFIG_ERROR
                    } else {
                        LlmHealthState.RECOVERABLE_BACKOFF
                    }
                    return GatewayPreflightResult(
                        ok = false,
                        latencyMs = dt,
                        message = "阶段 2 真探活 ($targetModel) 失败 HTTP ${resp.code}：${if (isQuota) "模型额度或频次受限" else "请检查所选模型名或 Key 权限"}",
                        modelCount = modelCount,
                        completionVerified = false,
                        healthState = state,
                    )
                }
                val hasChoices = runCatching {
                    json.parseToJsonElement(body).jsonObject["choices"]?.jsonArray?.isNotEmpty() == true
                }.getOrDefault(false)
                if (!hasChoices) {
                    return GatewayPreflightResult(
                        ok = false,
                        latencyMs = dt,
                        message = "阶段 2 返回缺少 choices 字段，请检查网关兼容性",
                        modelCount = modelCount,
                        completionVerified = false,
                        healthState = LlmHealthState.CONFIG_ERROR,
                    )
                }
                return GatewayPreflightResult(
                    ok = true,
                    latencyMs = dt,
                    message = "双阶段真探活通过 · ${dt}ms（共 $modelCount 个模型，$targetModel 实测可用）",
                    modelCount = modelCount,
                    completionVerified = true,
                    healthState = LlmHealthState.HEALTHY,
                )
            }
        } catch (err: Exception) {
            val dt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
            return GatewayPreflightResult(
                ok = false,
                latencyMs = dt,
                message = "阶段 2 实测超时或中断：${err.message ?: err::class.simpleName}",
                modelCount = modelCount,
                completionVerified = false,
                healthState = LlmHealthState.RECOVERABLE_BACKOFF,
            )
        }
    }
}
