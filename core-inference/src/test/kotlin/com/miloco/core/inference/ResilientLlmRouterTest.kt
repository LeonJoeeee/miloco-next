package com.miloco.core.inference

import com.miloco.core.domain.ChatAudioAttachment
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatImageAttachment
import com.miloco.core.domain.ChatMessage
import com.miloco.core.domain.ChatRole
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.MilocoException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class ResilientLlmRouterTest {
    @Test
    fun revokedRawAudioPermissionAppliesToAllMessagesAndFallbacks() = runTest {
        val allAudio = EgressPolicy(allowTextStateEgress = true, allowAudioAsrEgress = true)
        val audio = ChatAudioAttachment(format = "pcm16k", base64Data = "AAE=")
        val historical = ChatMessage(ChatRole.USER, "语音摘要", audio = audio)
        val text = ChatMessage(ChatRole.USER, "刚才说了什么？")
        val config = LlmGatewayConfig(apiKey = "fixture", primaryModel = "gpt-audio", fallbackModels = emptyList())
        var called = false
        var reset = false
        val cloudCapableFallback = object : InferenceBackend {
            override val backendName = "cloud-capable"
            override val supportsAudio = true
            override val supportsVision = false
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                called = true
                return ChatCompletionResponse(backendName, "")
            }
            override suspend fun resetSessionKvCache() {
                reset = true
            }
        }
        val router = ResilientLlmRouter(config, localFallbackBackend = cloudCapableFallback,
            liveEgressPolicyProvider = { allAudio.copy(allowAudioAsrEgress = false) })
        for (messages in listOf(listOf(historical, text), listOf(text, historical))) {
            assertFailsWith<MilocoException.PrivacyGateRejected> {
                router.complete(ChatCompletionRequest(messages, egressPolicy = allAudio))
            }
        }
        assertFalse(called)
        router.resetSessionKvCache()
        assertTrue(reset)
    }

    @Test
    fun providerDialectsNormalizeGlm53CodexAndMimoQuirks() {
        val req = ChatCompletionRequest(
            messages = listOf(
                ChatMessage(ChatRole.SYSTEM, "宪法第一段"),
                ChatMessage(ChatRole.SYSTEM, "记忆第二段"),
                ChatMessage(ChatRole.USER, "客厅有人"),
            ),
            reasoningEffort = "medium",
            maxTokens = 1024,
        )

        // 1. glm-5.3-flash & deepseek-v4.1-flash map unsupported "medium" up to "high"
        val glm53 = ProviderDialects.buildChatCompletionsPayload("glm-5.3-flash", req, allowImages = true)
        assertEquals("high", glm53["reasoning_effort"]?.jsonPrimitive?.content)
        assertEquals(1024, glm53["max_tokens"]?.jsonPrimitive?.content?.toInt())

        val ds = ProviderDialects.buildChatCompletionsPayload(
            "deepseek-v4.1-flash",
            req.copy(reasoningEffort = "high"),
            allowImages = true,
        )
        assertEquals("high", ds["reasoning_effort"]?.jsonPrimitive?.content)
        assertTrue(ProviderDialects.modelSupportsVision("deepseek-v4.1-flash"))

        // 2. gpt-6.1-terra merges plain-string system and strips max_tokens
        val gpt6 = ProviderDialects.buildChatCompletionsPayload(
            "gpt-6.1-terra",
            req.copy(reasoningEffort = "high"),
            allowImages = true,
        )
        assertNull(gpt6["max_tokens"])
        assertEquals("high", gpt6["reasoning_effort"]?.jsonPrimitive?.content)

        // 3. MiMo maps binary thinking object and omits reasoning_effort
        val mimo = ProviderDialects.buildChatCompletionsPayload("mimo-v2.6-flash", req, allowImages = true)
        assertNull(mimo["reasoning_effort"])
        assertEquals("enabled", mimo["thinking"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
    }

    @Test
    fun quotaExhaustionDetectorMatchesGlm1310WeeklyCapAndZeroEgressHardBlocksRemote() = runTest {
        val glmWeeklyCap429 =
            """{"error":{"message":"[1310][您已达到每周/每月使用上限，您的限额将在 2026-12-11 重置。]"}}"""
        assertTrue(ResilientLlmRouter.isQuotaExhausted(429, glmWeeklyCap429))
        assertTrue(ResilientLlmRouter.isQuotaExhausted(402, "Payment Required"))
        assertFalse(ResilientLlmRouter.isQuotaExhausted(429, "Temporary upstream RPS burst, retry in 1s"))

        val router = ResilientLlmRouter(
            LlmGatewayConfig(apiKey = "test_key", primaryModel = "glm-5.3-flash", fallbackModels = listOf("glm-5.4")),
        )
        assertTrue(router.toString().isNotEmpty())
        assertFalse(LlmGatewayConfig(apiKey = "secret_123").toString().contains("secret_123"))

        // Zero-egress hard-blocks remote HTTP before touching network
        assertFailsWith<MilocoException.PrivacyGateRejected> {
            router.complete(
                ChatCompletionRequest(
                    messages = listOf(ChatMessage(ChatRole.USER, "test")),
                    egressPolicy = EgressPolicy(zeroEgress = true),
                ),
            )
        }

        // Keyframe egress is rejected when allowKeyframeEgress=false
        assertFailsWith<MilocoException.PrivacyGateRejected> {
            router.complete(
                ChatCompletionRequest(
                    messages = listOf(
                        ChatMessage(
                            role = ChatRole.USER,
                            content = "frame",
                            images = listOf(
                                ChatImageAttachment("cam_1", "f_1", base64Data = "AA=="),
                            ),
                        ),
                    ),
                    egressPolicy = EgressPolicy(zeroEgress = false, allowTextStateEgress = true, allowKeyframeEgress = false),
                ),
            )
        }

        // Budget exhaustion on NORMAL_BUTLER MUST fall through to localFallbackBackend instead of throwing!
        var fakeNow = 1000L
        val localStub = object : com.miloco.core.domain.InferenceBackend {
            override val backendName: String = "local-gguf-fallback"
            override val supportsVision: Boolean = false
            override suspend fun complete(request: ChatCompletionRequest): com.miloco.core.domain.ChatCompletionResponse =
                com.miloco.core.domain.ChatCompletionResponse(modelUsed = backendName, content = "本地兜底回复")
        }
        var calls = 0
        val budgetExhaustedRouter = ResilientLlmRouter(
            config = LlmGatewayConfig(apiKey = "test_key", primaryModel = "mimo-v2.6-pro", fallbackModels = emptyList()),
            localFallbackBackend = localStub,
            clockMs = {
                calls += 1
                if (calls == 1) fakeNow else fakeNow + 130_000L // Immediate budget exhaustion!
            },
        )
        val fallbackResp = budgetExhaustedRouter.complete(
            ChatCompletionRequest(messages = listOf(ChatMessage(ChatRole.USER, "客厅温度多少"))),
        )
        assertEquals("local-gguf-fallback", fallbackResp.modelUsed)
        assertEquals("本地兜底回复", fallbackResp.content)
    }

    @Test
    fun `anti-phishing sameOrigin and two-stage preflight prober classify CONFIG vs RECOVERABLE accurately`() = kotlinx.coroutines.runBlocking {
        // 1. Anti-phishing strict origin checks
        assertTrue(GatewayPreflightProber.sameOrigin("http://192.168.1.100:4000/v1", "http://192.168.1.100:4000/v1/models"))
        assertTrue(GatewayPreflightProber.sameOrigin("https://api.example.com/v1", "https://API.EXAMPLE.COM:443/v1beta"))
        assertFalse(GatewayPreflightProber.sameOrigin("http://192.168.1.100:4000/v1", "http://evil.attacker.com:4000/v1"))
        assertFalse(GatewayPreflightProber.sameOrigin("http://192.168.1.100:4000/v1", "http://192.168.1.100:4001/v1"))
        assertFalse(GatewayPreflightProber.sameOrigin("http://192.168.1.100:4000/v1", "not a url"))

        // 2. Local JDK HttpServer for real Stage 1 (/models) + Stage 2 (/chat/completions max_tokens=1) preflight & circuit breaker
        var stage2Status = 200
        var stage2Body = """{"model":"mimo-v2.6-pro","choices":[{"finish_reason":"length","message":{"role":"assistant","content":"p"}}],"usage":{"prompt_tokens":10,"completion_tokens":1,"total_tokens":11}}"""
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/models") { ex ->
            val bytes = """{"data":[{"id":"mimo-v2.6-pro"}]}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.createContext("/v1/chat/completions") { ex ->
            val bytes = stage2Body.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(stage2Status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}/v1"
            val okRes = GatewayPreflightProber.probeTwoStage(base, "sk-test-123", "mimo-v2.6-pro")
            assertTrue(okRes.ok && okRes.completionVerified && okRes.modelCount == 1)
            assertEquals(com.miloco.core.domain.LlmHealthState.HEALTHY, okRes.healthState)

            stage2Status = 401
            stage2Body = """{"error":"invalid api key"}"""
            val cfgErr = GatewayPreflightProber.probeTwoStage(base, "sk-bad", "mimo-v2.6-pro")
            assertFalse(cfgErr.ok)
            assertEquals(com.miloco.core.domain.LlmHealthState.CONFIG_ERROR, cfgErr.healthState)

            stage2Status = 429
            stage2Body = """{"error":"rate limit quota exceeded"}"""
            val recErr = GatewayPreflightProber.probeTwoStage(base, "sk-test-123", "mimo-v2.6-pro")
            assertFalse(recErr.ok)
            assertEquals(com.miloco.core.domain.LlmHealthState.RECOVERABLE_BACKOFF, recErr.healthState)

            // 3. ResilientLlmRouter live circuit-breaker transitions CONFIG_ERROR -> HEALTHY
            val transitions = ArrayList<com.miloco.core.domain.LlmHealthState>()
            val router = ResilientLlmRouter(
                config = LlmGatewayConfig(baseUrl = base, apiKey = "sk-bad", primaryModel = "mimo-v2.6-pro", fallbackModels = emptyList()),
                onHealthChanged = { transitions.add(it.state) },
            )
            stage2Status = 401
            stage2Body = """{"error":"unauthorized"}"""
            assertFailsWith<GatewayHttpException> {
                router.complete(ChatCompletionRequest(messages = listOf(ChatMessage(ChatRole.USER, "hi"))))
            }
            assertEquals(com.miloco.core.domain.LlmHealthState.CONFIG_ERROR, router.currentHealthStatus().state)

            stage2Status = 200
            stage2Body = """{"model":"mimo-v2.6-pro","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"ok"}}],"usage":{"prompt_tokens":10,"completion_tokens":1,"total_tokens":11}}"""
            val recovered = router.complete(ChatCompletionRequest(messages = listOf(ChatMessage(ChatRole.USER, "hi"))))
            assertEquals("ok", recovered.content)
            assertEquals(com.miloco.core.domain.LlmHealthState.HEALTHY, router.currentHealthStatus().state)
            assertTrue(transitions.contains(com.miloco.core.domain.LlmHealthState.CONFIG_ERROR))
            assertTrue(transitions.contains(com.miloco.core.domain.LlmHealthState.HEALTHY))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun cloudRouterSerializesAllChronologicalOrderedAudiosForPreWakeHandoff() = runTest {
        var capturedRequestBody = ""
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { ex ->
            capturedRequestBody = ex.requestBody.readBytes().decodeToString()
            val bytes = """{"model":"gemini-3-flash-preview","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"ok"}}],"usage":{"prompt_tokens":10,"completion_tokens":1,"total_tokens":11}}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}/v1"
            val router = ResilientLlmRouter(
                config = LlmGatewayConfig(baseUrl = base, apiKey = "sk-test", primaryModel = "gemini-3-flash-preview", fallbackModels = emptyList()),
            )
            val pre1 = ChatAudioAttachment(format = "wav", base64Data = "U0VHMTE=", durationMs = 2000L, localOnly = false)
            val localOnlySeg = ChatAudioAttachment(format = "wav", base64Data = "TE9DQUw=", durationMs = 1500L, localOnly = true)
            val wake = ChatAudioAttachment(format = "wav", base64Data = "V0FLRTE=", durationMs = 1800L, localOnly = false)
            val req = ChatCompletionRequest(
                messages = listOf(
                    ChatMessage(
                        role = ChatRole.USER,
                        content = "请结合前序讨论理解最后 1 段需求",
                        audio = wake,
                        orderedAudios = listOf(pre1, localOnlySeg, wake),
                    ),
                ),
                egressPolicy = EgressPolicy(zeroEgress = false, allowTextStateEgress = true, allowAudioAsrEgress = true),
            )
            router.complete(req)
            val bodyJson = Json.parseToJsonElement(capturedRequestBody).jsonObject
            val contentParts = bodyJson["messages"]!!.jsonArray.single().jsonObject["content"]!!.jsonArray
            val audioParts = contentParts.filter { it.jsonObject["type"]?.jsonPrimitive?.content == "input_audio" }
            assertEquals(2, audioParts.size, "Must serialize all non-localOnly orderedAudios chronologically while excluding localOnly clips")
            assertEquals("U0VHMTE=", audioParts[0].jsonObject["input_audio"]!!.jsonObject["data"]!!.jsonPrimitive.content)
            assertEquals("V0FLRTE=", audioParts[1].jsonObject["input_audio"]!!.jsonObject["data"]!!.jsonPrimitive.content)
        } finally {
            server.stop(0)
        }
    }
}
