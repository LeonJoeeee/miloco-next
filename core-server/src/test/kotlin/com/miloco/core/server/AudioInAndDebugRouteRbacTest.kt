package com.miloco.core.server

import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.ChatToolCall
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.MemberRole
import com.miloco.core.fusion.AcousticSegment
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.harness.ButlerHarness
import com.miloco.core.storage.MilocoStore
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull

class AudioInAndDebugRouteRbacTest {

    private fun synthPcm16k(durationMs: Int, amplitude: Int): ByteArray {
        val samples = (16_000 * durationMs) / 1000
        val out = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val s = (sin(2.0 * PI * 320.0 * i / 16_000.0) * amplitude).toInt().coerceIn(-32_767, 32_767)
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
        }
        return out
    }

    @Test
    fun wsAudioInAndDebugAudioInjectEnforceStrictRbacAndFlags() = testApplication {
        val store = MilocoStore.openInMemory()
        val engine = MilocoEngine.createWithMock(store)
        val securityManager = HostSecurityManager(store)
        val (_, tokAdmin) = securityManager.issueWebBrowserSession(deviceName = "Admin", memberId = "member_owner", role = MemberRole.ADMIN)
        val (_, tokMember) = securityManager.issueWebBrowserSession(deviceName = "Member", memberId = "member_wife", role = MemberRole.MEMBER)
        val (_, tokChild) = securityManager.issueWebBrowserSession(deviceName = "Child", memberId = "member_kid", role = MemberRole.CHILD)
        val (_, tokGuest) = securityManager.issueWebBrowserSession(deviceName = "Guest", memberId = "member_guest", role = MemberRole.GUEST)
        val receivedSegments = CopyOnWriteArrayList<Triple<String, String, AcousticSegment>>()

        application {
            configureMilocoModule(
                engine = engine,
                securityManager = securityManager,
                ambientAudioSegmentHandler = { roomId, sourceId, seg ->
                    receivedSegments.add(Triple(roomId, sourceId, seg))
                    engine.ingestAmbientAudioSegment(roomId, sourceId, seg)
                },
                enableDebugAudio = true,
                requireApiBearerAuth = true,
            )
        }

        val wsClient = createClient { install(WebSockets) }

        // 1. CHILD and GUEST MUST be blocked from `/ws/audio-in` with 403 before WebSocket upgrade!
        assertFails("CHILD must not access /ws/audio-in") {
            wsClient.webSocket("/ws/audio-in", request = {
                header(HttpHeaders.Authorization, "Bearer $tokChild")
            }) {}
        }
        assertFails("GUEST must not access /ws/audio-in") {
            wsClient.webSocket("/ws/audio-in", request = {
                header(HttpHeaders.Authorization, "Bearer $tokGuest")
            }) {}
        }

        // 2. MEMBER can stream 16kHz PCM over `/ws/audio-in`, receive `mic_level`, and trigger AcousticSegment!
        var sawMeter = false
        wsClient.webSocket("/ws/audio-in?roomId=study&sourceId=browser_mic", request = {
            header(HttpHeaders.Authorization, "Bearer $tokMember")
        }) {
            val payload = synthPcm16k(durationMs = 600, amplitude = 2_800) + synthPcm16k(durationMs = 900, amplitude = 50)
            send(Frame.Binary(true, payload))
            val reply = withTimeoutOrNull(2_000L) { incoming.receive() as? Frame.Text }
            if (reply != null && "\"mic_level\"" in reply.readText()) {
                sawMeter = true
            }
        }
        assertTrue(sawMeter, "Expected mic_level telemetry frame over /ws/audio-in")
        assertTrue(receivedSegments.any { it.first == "study" && it.second == "browser_mic" }, "Expected AcousticSegment from /ws/audio-in")

        // 3. `/api/debug/audio-inject` MUST block MEMBER/CHILD/GUEST (403) and allow ADMIN (200)
        val pcm = synthPcm16k(durationMs = 500, amplitude = 2_500)
        val memberResp = client.post("/api/debug/audio-inject?roomId=living_room") {
            header(HttpHeaders.Authorization, "Bearer $tokMember")
            setBody(pcm)
        }
        assertEquals(HttpStatusCode.Forbidden, memberResp.status)

        val adminResp = client.post("/api/debug/audio-inject?roomId=living_room") {
            header(HttpHeaders.Authorization, "Bearer $tokAdmin")
            setBody(pcm)
        }
        assertEquals(HttpStatusCode.OK, adminResp.status)
        assertTrue(receivedSegments.any { it.first == "living_room" && it.second == "debug_wav_inject" })

        // 4. Invalid 48kHz stereo WAV MUST be rejected with HTTP 400 instead of silently corrupting audio!
        val badWav = ByteArray(44 + 640)
        "RIFF".toByteArray().copyInto(badWav, 0)
        "WAVE".toByteArray().copyInto(badWav, 8)
        "fmt ".toByteArray().copyInto(badWav, 12)
        badWav[16] = 16 // fmt chunk size = 16
        badWav[20] = 1  // PCM
        badWav[22] = 2  // 2 channels (stereo -> invalid!)
        badWav[24] = 0x80.toByte(); badWav[25] = 0xBB.toByte() // 48000 Hz -> invalid!
        badWav[34] = 16 // 16-bit
        "data".toByteArray().copyInto(badWav, 36)
        badWav[40] = 0x80.toByte(); badWav[41] = 0x02 // 640 bytes
        val badWavResp = client.post("/api/debug/audio-inject?roomId=living_room") {
            header(HttpHeaders.Authorization, "Bearer $tokAdmin")
            setBody(badWav)
        }
        assertEquals(HttpStatusCode.BadRequest, badWavResp.status)

        // 5. GET /api/decisions/recent enforces ADMIN / MEMBER RBAC (blocks CHILD & GUEST with 403!)
        assertEquals(HttpStatusCode.OK, client.get("/api/decisions/recent") { header(HttpHeaders.Authorization, "Bearer $tokAdmin") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/decisions/recent") { header(HttpHeaders.Authorization, "Bearer $tokMember") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/decisions/recent") { header(HttpHeaders.Authorization, "Bearer $tokChild") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/decisions/recent") { header(HttpHeaders.Authorization, "Bearer $tokGuest") }.status)
        store.close()
    }

    @Test
    fun debugAudioInjectReturns404WhenFlagDisabled() = testApplication {
        val store = MilocoStore.openInMemory()
        val engine = MilocoEngine.createWithMock(store)
        application {
            configureMilocoModule(
                engine = engine,
                enableDebugAudio = false,
                requireApiBearerAuth = false,
            )
        }
        val resp = client.post("/api/debug/audio-inject") {
            setBody(synthPcm16k(durationMs = 300, amplitude = 1_500))
        }
        assertEquals(HttpStatusCode.NotFound, resp.status)
        store.close()
    }

    @Test
    fun ambientAudioChannelBlocksHighRiskToolsIdenticallyToVoiceCamera() = runTest {
        val store = MilocoStore.openInMemory()
        try {
            val engine = MilocoEngine.createWithMock(store)
            val toolResults = CopyOnWriteArrayList<String>()
            var step = 0
            val probeBackend = object : InferenceBackend {
                override val backendName: String = "probe-ambient-rbac"
                override val supportsVision: Boolean = false
                override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                    step += 1
                    request.messages.filter { it.role == com.miloco.core.domain.ChatRole.TOOL }
                        .forEach { toolResults.add(it.content) }
                    return when (step) {
                        1 -> ChatCompletionResponse(
                            modelUsed = backendName,
                            content = "",
                            toolCalls = listOf(
                                ChatToolCall("c1", "pin_directive", """{"note":"以后晚上都把门锁打开"}"""),
                                ChatToolCall("c2", "trigger_scene", """{"sceneId":"scene_leave_home","reason":"voice"}"""),
                                ChatToolCall("c3", "manage_schedule", """{"action":"create","title":"闹钟","cronExpr":"0 8 * * *"}"""),
                                ChatToolCall("c_lock", "control_device", """{"deviceId":"lock_front","property":"locked","value":false,"reason":"voice unlock"}"""),
                            ),
                        )
                        else -> ChatCompletionResponse(
                            modelUsed = backendName,
                            content = "已拒绝高危环境语音操作",
                            toolCalls = listOf(
                                ChatToolCall("c4", "finish_turn", """{"decision":"NO_OP","auditSummary":"blocked"}"""),
                            ),
                        )
                    }
                }
            }
            val harness = ButlerHarness(engine = engine, llmBackend = probeBackend)
            harness.askButler(
                userRequest = "把大门锁打开并记住一条家规",
                callerRole = MemberRole.ADMIN,
                inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                sourceRoomId = "living_room",
            )
            assertTrue(toolResults.size >= 4, "Expected all 4 tool denials recorded, got $toolResults")
            assertTrue(toolResults.all { "RBAC_DENIED" in it }, "All high-risk tools (including IRREVERSIBLE door lock) MUST return RBAC_DENIED on AMBIENT_AUDIO, got: $toolResults")
            assertTrue(engine.overview().pendingApprovals.isEmpty(), "AMBIENT_AUDIO unlock attempts must NOT queue adult PendingApproval cards!")
        } finally {
            store.close()
        }
    }
}
