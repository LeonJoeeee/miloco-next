package com.miloco.core.server

import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.TokenUsage
import com.miloco.core.ear.EarAgent
import com.miloco.core.ear.EarGate
import com.miloco.core.ear.EarInterventionMode
import com.miloco.core.ear.EarMemoryStore
import com.miloco.core.ear.EarStateSnapshot
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.storage.MilocoStore
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EarServerIntegrationTest {
    private class StubEarBackend : InferenceBackend {
        override val backendName: String = "stub:ear"
        override val isLocalOnDevice: Boolean = true
        override val supportsVision: Boolean = false
        override val supportsAudio: Boolean = true

        override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse =
            ChatCompletionResponse(
                modelUsed = backendName,
                content = "好的，我记下了。",
                usage = TokenUsage(promptTokens = 180, cachedPromptTokens = 120, completionTokens = 10, totalTokens = 190),
            )
    }

    @Test
    fun earEndpointsWorkEndToEndAndEnforceRbac() = testApplication {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val earAgent = EarAgent(
                memoryStore = EarMemoryStore(store),
                gate = EarGate(null),
                chatBackendProvider = { StubEarBackend() },
            )
            val securityManager = HostSecurityManager(store)
            val (_, adminToken) = securityManager.issueWebBrowserSession("Admin", "member_owner", MemberRole.ADMIN)
            val (_, memberToken) = securityManager.issueWebBrowserSession("Member", "member_adult", MemberRole.MEMBER)
            val (_, childToken) = securityManager.issueWebBrowserSession("Child", "member_kid", MemberRole.CHILD)
            application {
                configureMilocoModule(
                    engine = engine,
                    securityManager = securityManager,
                    earAgent = earAgent,
                    requireApiBearerAuth = true,
                )
            }

            // 1. Admin asks butler -> routed through EarAgent
            val askResp = client.post("/api/butler/ask") {
                header(HttpHeaders.Authorization, "Bearer $adminToken")
                contentType(ContentType.Application.Json)
                setBody("""{"request":"你好米洛"}""")
            }
            assertEquals(HttpStatusCode.OK, askResp.status)
            assertTrue("好的，我记下了" in askResp.bodyAsText())

            // 2. Admin switches mode & reads full transparent L1/L2/L3 state
            val modeResp = client.post("/api/ear/mode") {
                header(HttpHeaders.Authorization, "Bearer $adminToken")
                contentType(ContentType.Application.Json)
                setBody("""{"mode":"CONSERVATIVE"}""")
            }
            assertEquals(HttpStatusCode.OK, modeResp.status)

            val stateResp = client.get("/api/ear/state") {
                header(HttpHeaders.Authorization, "Bearer $adminToken")
            }
            assertEquals(HttpStatusCode.OK, stateResp.status)
            val snap = MilocoStore.json.decodeFromString(EarStateSnapshot.serializer(), stateResp.bodyAsText())
            assertEquals(EarInterventionMode.CONSERVATIVE, snap.mode)
            assertEquals(2, snap.workingEntries.size)

            // 3. RBAC: MEMBER can read /api/ear/state but cannot mutate mode; CHILD is strictly blocked from both!
            val memberState = client.get("/api/ear/state") {
                header(HttpHeaders.Authorization, "Bearer $memberToken")
            }
            assertEquals(HttpStatusCode.OK, memberState.status)
            val memberMode = client.post("/api/ear/mode") {
                header(HttpHeaders.Authorization, "Bearer $memberToken")
                contentType(ContentType.Application.Json)
                setBody("""{"mode":"PROACTIVE"}""")
            }
            assertEquals(HttpStatusCode.Forbidden, memberMode.status)

            val childState = client.get("/api/ear/state") {
                header(HttpHeaders.Authorization, "Bearer $childToken")
            }
            assertEquals(HttpStatusCode.Forbidden, childState.status)

            val childMode = client.post("/api/ear/mode") {
                header(HttpHeaders.Authorization, "Bearer $childToken")
                contentType(ContentType.Application.Json)
                setBody("""{"mode":"PROACTIVE"}""")
            }
            assertEquals(HttpStatusCode.Forbidden, childMode.status)

            // 4. RBAC: CHILD cannot execute admin slash commands (/clear, /memory) via /api/butler/ask!
            val childClear = client.post("/api/butler/ask") {
                header(HttpHeaders.Authorization, "Bearer $childToken")
                contentType(ContentType.Application.Json)
                setBody("""{"request":"/clear all"}""")
            }
            assertEquals(HttpStatusCode.OK, childClear.status)
            assertTrue("没有管理记忆" in childClear.bodyAsText())
            assertEquals(2, earAgent.memoryStore.listWorkingEntries().size)
        }
    }
}
