package com.miloco.core.server

import com.miloco.core.domain.CommandOutcome
import com.miloco.core.domain.DeviceCategory
import com.miloco.core.domain.DeviceInfo
import com.miloco.core.domain.DreamingProfileSuggestion
import com.miloco.core.domain.DreamingReport
import com.miloco.core.domain.HostRunState
import com.miloco.core.domain.HouseholdMemberProfile
import com.miloco.core.domain.HouseholdProfile
import com.miloco.core.domain.KV_LAST_DREAMING_REPORT
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.MemoryCategory
import com.miloco.core.domain.MemoryEntry
import com.miloco.core.domain.MemoryTier
import com.miloco.core.domain.MilocoException
import com.miloco.core.domain.MockHomeDriver
import com.miloco.core.domain.NotificationMode
import com.miloco.core.domain.Salience
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.harness.ButlerHarness
import com.miloco.core.harness.ScriptedButlerBackend
import com.miloco.core.miot.HomeAssistantDriver
import com.miloco.core.storage.ChatEpisodePage
import com.miloco.core.storage.HomeSnapshotPayload
import com.miloco.core.storage.MilocoStore
import com.miloco.core.storage.VolatileSessionAudioCache
import io.ktor.client.call.body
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
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

class MilocoHttpServerTest {
    @Test
    fun invalidSessionCannotFallBackToCompatibilityAdminForDreaming() = testApplication {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            application { configureMilocoModule(engine = engine) }
            val auth = client.get("/api/auth/status") { header(HttpHeaders.Cookie, "miloco_sid=invalid") }
            assertEquals(JsonPrimitive(false), MilocoStore.json.parseToJsonElement(auth.bodyAsText()).jsonObject["authenticated"])
            val response = client.post("/api/dreaming/run") { header(HttpHeaders.Cookie, "miloco_sid=invalid") }
            assertEquals(HttpStatusCode.Unauthorized, response.status)
            assertEquals(null, store.getKv<DreamingReport>(KV_LAST_DREAMING_REPORT))
        }
    }

    @Test
    fun dreamingReportAndMutationsEnforceHouseholdRoles() = testApplication {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val harness = ButlerHarness(engine, ScriptedButlerBackend())
            val registry = McpTokenRegistry()
            val security = HostSecurityManager(store, registry)
            val sessions = MemberRole.entries.associateWith { role ->
                security.issueWebBrowserSession(memberId = role.name, role = role).second
            }
            application {
                configureMilocoModule(engine, harness, mcpTokenRegistry = registry, securityManager = security, requireApiBearerAuth = true)
            }
            suspend fun last(role: MemberRole) = client.get("/api/dreaming/last") {
                header(HttpHeaders.Cookie, "miloco_sid=${sessions.getValue(role)}")
            }
            suspend fun run(role: MemberRole) = client.post("/api/dreaming/run") {
                header(HttpHeaders.Authorization, "Bearer ${sessions.getValue(role)}")
            }
            suspend fun resolve(role: MemberRole, id: String, action: String) = client.post("/api/dreaming/suggestions/$id/resolve") {
                header(HttpHeaders.Authorization, "Bearer ${sessions.getValue(role)}")
                contentType(ContentType.Application.Json)
                setBody("""{"action":"$action"}""")
            }

            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/dreaming/last").status)
            assertEquals(HttpStatusCode.Unauthorized, client.post("/api/dreaming/run").status)
            assertEquals(HttpStatusCode.Unauthorized, client.post("/api/dreaming/suggestions/tea/resolve").status)
            for (role in listOf(MemberRole.ADMIN, MemberRole.MEMBER)) {
                val response = last(role)
                assertEquals(HttpStatusCode.OK, response.status)
                val empty = MilocoStore.json.decodeFromString<DreamingReport>(response.bodyAsText())
                assertFalse(empty.ran)
                assertEquals("尚未运行过记忆整理", empty.skipReason)
                assertEquals("尚未运行过记忆整理", empty.summaryNarrative)
            }
            val member = HouseholdMemberProfile(id = "m_chen", name = "陈晨", bio = "家庭成员")
            store.setKv(ButlerHarness.KV_HOUSEHOLD_PROFILE, HouseholdProfile(members = listOf(member)))
            val now = System.currentTimeMillis()
            val suggestion = DreamingProfileSuggestion(
                suggestionId = "tea", memberName = member.name, memberId = member.id,
                suggestedTrait = "偏好无糖红茶", evidenceSummary = "两天都选了无糖红茶",
                sourceMemoryIds = listOf("tea-evidence"), distinctDays = 2, createdAtMs = now,
            )
            val other = suggestion.copy(suggestionId = "lamp", suggestedTrait = "习惯开阅读灯", sourceMemoryIds = listOf("lamp-evidence"))
            for (item in listOf(suggestion, other)) {
                store.saveMemoryEntry(
                    MemoryEntry(
                        memoryId = item.sourceMemoryIds.single(), tier = MemoryTier.CANDIDATE,
                        category = MemoryCategory.USER_PREFERENCE, subjectName = member.name, content = item.suggestedTrait,
                        distinctDays = listOf("2026-01-03", "2026-01-04"), updatedAtMs = now,
                    ),
                )
            }
            val stored = DreamingReport(
                ran = true, usedLlm = true, ranAtMs = now, consumedWorkingCount = 7, mergedCount = 2,
                profileSuggestions = listOf(suggestion, other), summaryNarrative = "本轮整理了家庭饮食偏好。",
            )
            store.setKv(KV_LAST_DREAMING_REPORT, stored)
            for (role in listOf(MemberRole.CHILD, MemberRole.GUEST)) {
                val response = last(role)
                assertEquals(HttpStatusCode.Forbidden, response.status)
                assertFalse(response.bodyAsText().contains(suggestion.suggestedTrait))
            }
            for (role in listOf(MemberRole.MEMBER, MemberRole.CHILD, MemberRole.GUEST)) {
                assertEquals(HttpStatusCode.Forbidden, run(role).status)
                assertEquals(HttpStatusCode.Forbidden, resolve(role, "tea", "ACCEPT").status)
            }
            assertEquals(stored, MilocoStore.json.decodeFromString<DreamingReport>(last(MemberRole.MEMBER).bodyAsText()))
            assertEquals(HttpStatusCode.BadRequest, resolve(MemberRole.ADMIN, "tea", "OTHER").status)
            assertEquals(HttpStatusCode.NotFound, resolve(MemberRole.ADMIN, "missing", "ACCEPT").status)

            val accepted = resolve(MemberRole.ADMIN, "tea", "ACCEPT")
            assertEquals(HttpStatusCode.OK, accepted.status)
            assertEquals("ACCEPTED", MilocoStore.json.decodeFromString<DreamingReport>(accepted.bodyAsText()).profileSuggestions.first().status)
            val dismissed = resolve(MemberRole.ADMIN, "lamp", "DISMISS")
            assertEquals(HttpStatusCode.OK, dismissed.status)
            val report = MilocoStore.json.decodeFromString<DreamingReport>(dismissed.bodyAsText())
            assertEquals(listOf("ACCEPTED", "DISMISSED"), report.profileSuggestions.map { it.status })
            assertEquals(report, MilocoStore.json.decodeFromString<DreamingReport>(last(MemberRole.ADMIN).bodyAsText()))
            val profile = store.getKv<HouseholdProfile>(ButlerHarness.KV_HOUSEHOLD_PROFILE)!!
            assertEquals(listOf(suggestion.suggestedTrait), profile.members.single().preferences)
            assertEquals(member.bio, profile.members.single().bio)
            for (role in listOf(MemberRole.CHILD, MemberRole.GUEST)) {
                for (path in listOf("/api/profile", "/api/memories", "/api/episodes?scope=chat", "/api/decisions/recent")) {
                    val response = client.get(path) { header(HttpHeaders.Cookie, "miloco_sid=${sessions.getValue(role)}") }
                    assertEquals(HttpStatusCode.Forbidden, response.status, "$role at $path")
                }
                val world = client.get("/api/world") { header(HttpHeaders.Cookie, "miloco_sid=${sessions.getValue(role)}") }
                assertEquals(HttpStatusCode.OK, world.status)
                assertFalse(world.bodyAsText().contains(suggestion.suggestedTrait))
            }

            // Older profile editors omit the field that carries reviewed Dreaming suggestions.
            val profileEdit = client.post("/api/profile") {
                header(HttpHeaders.Cookie, "miloco_sid=${sessions.getValue(MemberRole.ADMIN)}")
                contentType(ContentType.Application.Json)
                setBody("""{"members":[{"id":"m_chen","name":"陈晨","nickname":"晨晨"}]}""")
            }
            assertEquals(HttpStatusCode.OK, profileEdit.status)
            assertEquals(listOf(suggestion.suggestedTrait), MilocoStore.json.decodeFromString<HouseholdProfile>(profileEdit.bodyAsText()).members.single().preferences)
            store.saveMemoryEntry(
                MemoryEntry(memoryId = "new-note", tier = MemoryTier.WORKING, content = "今晚去书房阅读", adultOnly = true, updatedAtMs = now),
            )
            val manual = run(MemberRole.ADMIN)
            assertEquals(HttpStatusCode.OK, manual.status)
            val result = MilocoStore.json.decodeFromString<DreamingReport>(manual.bodyAsText())
            assertTrue(result.ran)
            assertEquals("MANUAL_API", result.triggerSource)
            assertEquals(result, MilocoStore.json.decodeFromString<DreamingReport>(last(MemberRole.MEMBER).bodyAsText()))
        }
    }

    @Test
    fun personalChatCannotPromoteANoninteractiveDreamingRequestToAnAdultAppTurn() = testApplication {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val registry = McpTokenRegistry()
            val security = HostSecurityManager(store, registry)
            val admin = security.issueWebBrowserSession(memberId = "admin", role = MemberRole.ADMIN).second
            application { configureMilocoModule(engine = engine, mcpTokenRegistry = registry, securityManager = security) }
            for (channel in listOf("AMBIENT_AUDIO", "VOICE_CAMERA", "BACKGROUND_WAKE", "PASSIVE_OBSERVER")) {
                val response = client.post("/api/butler/ask") {
                    header(HttpHeaders.Authorization, "Bearer $admin")
                    contentType(ContentType.Application.Json)
                    setBody("""{"request":"/做梦","inputChannel":"$channel"}""")
                }
                assertEquals(HttpStatusCode.BadRequest, response.status, channel)
            }
            assertEquals(null, store.getKv<DreamingReport>(KV_LAST_DREAMING_REPORT))
        }
    }

    @Test
    fun chatPageSeparatesClearedAuditHistoryAndEnforcesTheEpisodeRole() = testApplication {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val harness = ButlerHarness(engine, ScriptedButlerBackend())
            val registry = McpTokenRegistry()
            val security = HostSecurityManager(store, registry)
            val member = security.issueWebBrowserSession(memberId = "member", role = MemberRole.MEMBER).second
            val child = security.issueWebBrowserSession(memberId = "child", role = MemberRole.CHILD).second
            application { configureMilocoModule(engine, harness, mcpTokenRegistry = registry, securityManager = security) }
            val old = harness.askButler("今天的票订好了")
            val boundary = harness.askButler("/clear")
            val fresh = harness.askButler("下午好")
            val route = "/api/episodes?scope=chat"
            suspend fun page(url: String): ChatEpisodePage {
                val response = client.get(url) { header(HttpHeaders.Cookie, "miloco_sid=$member") }
                assertEquals(HttpStatusCode.OK, response.status)
                return MilocoStore.json.decodeFromString<ChatEpisodePage>(response.bodyAsText())
            }
            val current = page(route)
            assertEquals(boundary.episodeId, current.boundaryId)
            assertEquals(1, current.historyCount)
            assertEquals(listOf(fresh.episodeId), current.episodes.map { it.episodeId })
            val history = "$route&historyOffset=0"
            assertEquals(listOf(old.episodeId), page(history).episodes.map { it.episodeId })
            assertEquals(HttpStatusCode.Forbidden, client.get(history) { header(HttpHeaders.Cookie, "miloco_sid=$child") }.status)
        }
    }

    @Test
    fun sessionRecordingRequiresAuthenticatedAdultEvenWithoutPasscode() = testApplication {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val cache = VolatileSessionAudioCache(ttlMs = 60_000)
            val harness = ButlerHarness(engine, ScriptedButlerBackend(), volatileAudioCache = cache)
            val registry = McpTokenRegistry()
            val security = HostSecurityManager(store, registry)
            val tokens = MemberRole.entries.associateWith { role ->
                security.issueWebBrowserSession(memberId = role.name, role = role).second
            }
            application {
                configureMilocoModule(engine, harness, mcpTokenRegistry = registry, securityManager = security)
            }

            val pcm = byteArrayOf(12, 34, 56, 78)
            assertTrue(cache.retainAudio("clip", pcm, 1, expectedGeneration = cache.currentGeneration()))
            val url = "/api/audio/clip"
            assertEquals(HttpStatusCode.Unauthorized, client.get(url).status)
            assertEquals(HttpStatusCode.Unauthorized, client.get(url) { header(HttpHeaders.Cookie, "miloco_sid=invalid") }.status)
            for (role in listOf(MemberRole.CHILD, MemberRole.GUEST)) {
                val response = client.get(url) { header(HttpHeaders.Authorization, "Bearer ${tokens.getValue(role)}") }
                assertEquals(HttpStatusCode.Forbidden, response.status)
            }
            for (role in listOf(MemberRole.ADMIN, MemberRole.MEMBER)) {
                val response = client.get(url) {
                    val token = tokens.getValue(role)
                    if (role == MemberRole.ADMIN) header(HttpHeaders.Cookie, "miloco_sid=$token")
                    else header(HttpHeaders.Authorization, "Bearer $token")
                }
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals("audio/wav", response.headers[HttpHeaders.ContentType])
                assertEquals("private, no-store", response.headers[HttpHeaders.CacheControl])
                val wav = response.body<ByteArray>()
                assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
                assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
                assertContentEquals(pcm, wav.copyOfRange(44, wav.size))
            }

            assertTrue(cache.retainAudio("expired", pcm, 1, nowMs = System.currentTimeMillis() - 60_001))
            val adult = tokens.getValue(MemberRole.MEMBER)
            for (id in listOf("missing", "expired")) {
                assertEquals(HttpStatusCode.NotFound, client.get("/api/audio/$id") { header(HttpHeaders.Authorization, "Bearer $adult") }.status)
            }
            cache.purgeAll()
            assertEquals(HttpStatusCode.NotFound, client.get(url) { header(HttpHeaders.Authorization, "Bearer $adult") }.status)
        }
    }

    @Test
    fun plainSnapshotRouteVerifiesLegacyPayloadBeforeImporting() = testApplication {
        MilocoStore.openInMemory().use { store ->
            val engine = MilocoEngine.createWithMock(store)
            val harness = ButlerHarness(engine, ScriptedButlerBackend())
            application { configureMilocoModule(engine = engine, harness = harness) }
            val payload = engine.exportSnapshot().payload
            val legacyPayload = MilocoStore.json.encodeToString(HomeSnapshotPayload.serializer(), payload)
                .replaceFirst("\"audioMuted\":true", "\"privacyMasks\":[],\"audioMuted\":true")
            val raw = """{"schemaVersion":1,"exportedAtMs":1,"checksumSha256":"${MilocoStore.sha256Hex(legacyPayload)}","payload":$legacyPayload}"""
            var importNotifications = 0
            engine.registerSnapshotImportedListener { importNotifications++ }

            val response = client.post("/api/snapshot/import") {
                contentType(ContentType.Application.Json)
                setBody(raw)
            }
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(1, importNotifications)
            assertEquals(payload.topology, engine.worldSummary().topology)
        }
    }

    @Test
    fun ktorServerRoutesMcpStreamableHttpRbacAndA2AChallengeGateWorkEndToEnd() = testApplication {
        val store = MilocoStore.openInMemory()
        val engine = MilocoEngine.createWithMock(store)
        val harness = ButlerHarness(engine, ScriptedButlerBackend())
        val adminToken = "mlc_admin_test_token_123456"
        val childToken = "mlc_child_test_token_123456"
        val registry = McpTokenRegistry(
            mapOf(
                adminToken to MemberRole.ADMIN,
                childToken to MemberRole.CHILD,
            ),
        )
        val verifier = A2ADelegationVerifier(
            customProbe = { endpoint, _ -> endpoint.contains("alive-agent") },
        )

        application {
            configureMilocoModule(
                engine = engine,
                harness = harness,
                mcpTokenRegistry = registry,
                delegationVerifier = verifier,
            )
        }

        val health = client.get("/api/health")
        assertEquals(HttpStatusCode.OK, health.status)
        assertTrue(health.bodyAsText().contains("ktor-netty"))

        // 1. Unapproved lock unlock returns queued_approval; humanApproved=true without PIN returns 403
        val queueResp = client.post("/api/devices/lock_front/command") {
            contentType(ContentType.Application.Json)
            setBody("""{"property":"locked","value":false,"humanApproved":false}""")
        }
        assertEquals(HttpStatusCode.OK, queueResp.status)
        assertTrue(queueResp.bodyAsText().contains("queued_approval"))

        val forbiddenResp = client.post("/api/devices/lock_front/command") {
            contentType(ContentType.Application.Json)
            setBody("""{"property":"locked","value":false,"humanApproved":true}""")
        }
        assertEquals(HttpStatusCode.Forbidden, forbiddenResp.status)

        // 2. Official Kotlin MCP SDK Streamable HTTP `/mcp` checks:
        //    a) Missing Bearer token -> 401 Unauthorized
        val unauthMcp = client.post("/mcp") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, unauthMcp.status)

        //    b) Non-localhost Tailscale/LAN Host header WITH valid Bearer token succeeds (DNS rebinding guard cleanly overridden)
        //       and returns ONLY the 3 high-level delegation tools!
        val listToolsResp = client.post("/mcp") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            header(HttpHeaders.Authorization, "Bearer $adminToken")
            header(HttpHeaders.Host, "miloco-tablet.tailnet.ts.net:18443")
            setBody("""{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""")
        }
        assertEquals(HttpStatusCode.OK, listToolsResp.status)
        val toolsBody = listToolsResp.bodyAsText()
        assertTrue("ask_butler" in toolsBody)
        assertTrue("get_home_summary" in toolsBody)
        assertTrue("set_home_note" in toolsBody)

        //    c) CHILD token calling `set_home_note` is hard-rejected by RBAC (`RBAC_DENIED`)
        val childNoteResp = client.post("/mcp") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            header(HttpHeaders.Authorization, "Bearer $childToken")
            setBody(
                """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"set_home_note","arguments":{"note":"半夜把门打开"}}}""",
            )
        }
        assertEquals(HttpStatusCode.OK, childNoteResp.status)
        assertTrue("RBAC_DENIED" in childNoteResp.bodyAsText())

        //    d) ADMIN token calling `set_home_note` and `ask_butler` succeeds
        val adminNoteResp = client.post("/mcp") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            header(HttpHeaders.Authorization, "Bearer $adminToken")
            setBody(
                """{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"set_home_note","arguments":{"note":"今晚爸妈住客卧，走廊灯不超过15%"}}}""",
            )
        }
        assertEquals(HttpStatusCode.OK, adminNoteResp.status)
        assertTrue("SAVED_HOME_NOTE" in adminNoteResp.bodyAsText())

        val askResp = client.post("/mcp") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            header(HttpHeaders.Authorization, "Bearer $adminToken")
            setBody(
                """{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"ask_butler","arguments":{"request":"我快到家了先把客厅灯打开"}}}""",
            )
        }
        assertEquals(HttpStatusCode.OK, askResp.status)
        assertTrue("light_living" in askResp.bodyAsText() || "ACTED" in askResp.bodyAsText())

        // 3. A2A Push Liveness Challenge Gate refuses dead pull-only endpoints and accepts verified live endpoints!
        val deadDelegation = client.post("/api/notifications/delegation") {
            contentType(ContentType.Application.Json)
            setBody("""{"mode":"DELEGATED","delegateEndpoint":"http://dead-pull-only-client.local/hook"}""")
        }
        assertEquals(HttpStatusCode.BadGateway, deadDelegation.status)
        assertEquals(NotificationMode.STANDALONE, harness.notificationDelegation.mode)

        val liveDelegation = client.post("/api/notifications/delegation") {
            contentType(ContentType.Application.Json)
            setBody("""{"mode":"DELEGATED","delegateEndpoint":"http://alive-agent.local/a2a"}""")
        }
        assertEquals(HttpStatusCode.OK, liveDelegation.status)
        assertEquals(NotificationMode.DELEGATED, harness.notificationDelegation.mode)

        // 4. Snapshot raw export -> import roundtrip preserves SHA-256 integrity
        val rawSnapshot = client.get("/api/snapshot/export").bodyAsText()
        val importResp = client.post("/api/snapshot/import") {
            contentType(ContentType.Application.Json)
            setBody(rawSnapshot)
        }
        assertEquals(HttpStatusCode.OK, importResp.status)
        store.close()
    }

    @Test
    fun slice3MiotBridgeHotSwapsHaAndLanTargetsWithoutLeakingTokensAndSurvivesOfflineReboot() = testApplication {
        val store = MilocoStore.openInMemory()
        val engine = MilocoEngine.createWithMock(store)
        val harness = ButlerHarness(engine, ScriptedButlerBackend())
        var networkOnline = true

        val bridge = MiotBridgeManager(
            engine = engine,
            store = store,
            haDriverFactory = { cfg ->
                HomeAssistantDriver(
                    config = cfg,
                    transportOverride = { method, path, _ ->
                        if (!networkOnline) error("Wi-Fi router still booting after power outage")
                        if (method == "GET" && path == "/api/states") {
                            """
                            [
                              {
                                "entity_id": "light.study_desk",
                                "state": "on",
                                "attributes": {"friendly_name": "客厅台灯", "brightness": 179}
                              },
                              {
                                "entity_id": "binary_sensor.kitchen_smoke",
                                "state": "on",
                                "attributes": {"friendly_name": "厨房烟感", "device_class": "smoke"}
                              }
                            ]
                            """.trimIndent()
                        } else {
                            "[]"
                        }
                    },
                )
            },
        )

        application {
            configureMilocoModule(
                engine = engine,
                harness = harness,
                miotBridge = bridge,
            )
        }

        // 1. Connect Home Assistant via REST API -> swaps driver & syncs live entities
        val secretHaToken = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9_SUPER_SECRET_HA_TOKEN"
        val haConnect = client.post("/api/miot/ha/connect") {
            contentType(ContentType.Application.Json)
            setBody("""{"baseUrl":"http://192.168.31.10:8123","accessToken":"$secretHaToken"}""")
        }
        assertEquals(HttpStatusCode.OK, haConnect.status)
        val statusBody = haConnect.bodyAsText()
        assertTrue("HOME_ASSISTANT" in statusBody)
        assertFalse(secretHaToken in statusBody, "Access token MUST NEVER leak in /api/miot/* responses")

        // Verify MockHomeDriver's simulated `climate_living` telemetry was wiped cleanly upon real driver swap,
        // and the already-active `binary_sensor.kitchen_smoke` (`state = "on"`) emitted an immediate SAFETY_ALERT!
        val worldAfterSwap = engine.worldSummary()
        assertFalse(worldAfterSwap.rooms.flatMap { it.telemetry }.any { it.deviceId == "climate_living" })
        assertTrue(engine.recentEvents(10).any { it.salience == Salience.SAFETY_ALERT && "kitchen_smoke" in it.summary })

        // Verify snapshot export ALSO never leaks HA/Xiaomi tokens!
        val exportedSnap = client.get("/api/snapshot/export").bodyAsText()
        assertFalse(secretHaToken in exportedSnap, "Access token MUST NEVER leak in exported HomeSnapshot")

        // 2. Configure LAN Wi-Fi presence watch targets
        val lanResp = client.post("/api/miot/lan-targets") {
            contentType(ContentType.Application.Json)
            setBody("""{"targets":[{"wifiDeviceTag":"My-Phone","hostOrIp":"192.168.31.88"}]}""")
        }
        assertEquals(HttpStatusCode.OK, lanResp.status)
        assertTrue("My-Phone" in lanResp.bodyAsText())

        // 3. Simulate host reboot during router outage (`networkOnline = false`):
        //    new engine + MiotBridgeManager restores HA driver using cached device inventory instead of reverting to Mock!
        networkOnline = false
        val rebootedEngine = MilocoEngine.createWithMock(store)
        val rebootedBridge = MiotBridgeManager(
            engine = rebootedEngine,
            store = store,
            haDriverFactory = { cfg ->
                HomeAssistantDriver(
                    config = cfg,
                    transportOverride = { _, _, _ -> error("Router still booting") },
                )
            },
        )
        rebootedBridge.restorePersistedConnection()
        assertEquals(ActiveDriverKind.HOME_ASSISTANT, rebootedBridge.status().activeDriverKind)
        assertEquals(2, rebootedBridge.status().discoveredDeviceCount)
        assertEquals(1, rebootedBridge.status().lanWatchTargets.size)
        assertTrue(rebootedBridge.status().lastSyncError?.contains("Router still booting") == true)

        store.close()
    }

    @Test
    fun slice4RealPkcs12TlsPinningRouteRbacPersonalBiometricAndEncryptedV2MigrationWorkEndToEnd() = runTest {
        val oldStore = MilocoStore.openInMemory()
        val oldEngine = MilocoEngine.createWithMock(oldStore)
        val oldHarness = ButlerHarness(oldEngine, ScriptedButlerBackend())
        val oldMcpRegistry = McpTokenRegistry(mapOf("mlc_admin_old_host" to MemberRole.ADMIN))
        val oldSecurity = HostSecurityManager(oldStore)
        val oldBridge = MiotBridgeManager(
            engine = oldEngine,
            store = oldStore,
            haDriverFactory = { cfg ->
                HomeAssistantDriver(
                    config = cfg,
                    transportOverride = { _, path, _ ->
                        if (path == "/api/states") {
                            """[{"entity_id":"lock.front","state":"locked","attributes":{"friendly_name":"入户门锁"}}]"""
                        } else {
                            "[]"
                        }
                    },
                )
            },
        )
        oldBridge.connectHomeAssistant("http://192.168.31.10:8123", "ha_long_lived_secret_token")
        oldEngine.setAdultApprovalPin("8642")

        val oldServer = MilocoHttpServer(
            milocoEngine = oldEngine,
            butlerHarness = oldHarness,
            miotBridge = oldBridge,
            mcpTokenRegistry = oldMcpRegistry,
            securityManager = oldSecurity,
            frameBytesLookup = { camId, frameId ->
                if (camId == "cam_living" && frameId == "f1") byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x42) else null
            },
            host = "127.0.0.1",
            port = 0,
            enableLanTls = true,
            tlsHost = "127.0.0.1",
            tlsPort = 0,
            requireApiBearerAuth = true,
        )
        oldServer.start(wait = false)
        try {
            val ports = oldServer.boundPorts()
            assertEquals(2, ports.size)
            val tlsPort = oldServer.boundHttpsPort()!!
            val httpsBase = "https://127.0.0.1:$tlsPort"
            val hostFp = oldSecurity.currentCertFingerprint()

            // 1. Wrong SPKI fingerprint MUST reject TLS handshake (MITM defense)
            val wrongFp = "0".repeat(64)
            val mitmClient = HostSecurityManager.buildPinnedOkHttpClient(wrongFp)
            assertFails {
                mitmClient.newCall(Request.Builder().url("$httpsBase/api/health").get().build()).execute()
            }

            // 2. Unauthenticated `/api/overview`, encoded `/%61pi/overview`, double-slash `//api/overview`,
            //    and external `/mcp` token on `/api/*` MUST ALL be rejected (zero fail-open)!
            val pinnedRawClient = HostSecurityManager.buildPinnedOkHttpClient(hostFp)
            pinnedRawClient.newCall(Request.Builder().url("$httpsBase/api/overview").get().build()).execute().use { resp ->
                assertEquals(401, resp.code)
            }
            pinnedRawClient.newCall(Request.Builder().url("$httpsBase/%61pi/overview").get().build()).execute().use { resp ->
                assertEquals(401, resp.code, "Percent-encoded /%61pi/overview MUST NOT bypass Bearer auth interceptor")
            }
            pinnedRawClient.newCall(Request.Builder().url("$httpsBase//api/overview").get().build()).execute().use { resp ->
                assertEquals(401, resp.code, "Double-slash //api/overview MUST NOT bypass Bearer auth interceptor")
            }
            pinnedRawClient.newCall(
                Request.Builder()
                    .url("$httpsBase/api/overview")
                    .header("Authorization", "Bearer mlc_admin_old_host")
                    .get()
                    .build(),
            ).execute().use { resp ->
                assertEquals(401, resp.code, "External MCP token MUST NOT authenticate /api/* administrative routes")
            }

            // 3. Shared-dashboard pairing challenge requires configured adult PIN (`8642`)!
            assertFailsWith<MilocoException.IrreversibleApprovalRequired> {
                oldSecurity.createPairingChallenge(
                    PairCreateRequest(memberId = "member_partner", role = MemberRole.MEMBER, isPersonalDevice = true),
                    oldEngine,
                )
            }
            val memberInvite = oldSecurity.createPairingChallenge(
                PairCreateRequest(
                    memberId = "member_partner",
                    role = MemberRole.MEMBER,
                    isPersonalDevice = true,
                    adultPin = "8642",
                ),
                oldEngine,
            )
            val parsedQr = MilocoPinnedCompanionClient.parsePairingQrUri(memberInvite.qrUri)
            assertEquals(hostFp, parsedQr.certFp)

            val partnerCreds = MilocoPinnedCompanionClient.pairWithHost(
                hostBaseUrl = httpsBase,
                expectedCertFp = hostFp,
                pairingId = memberInvite.pairingId,
                sixDigitCode = memberInvite.sixDigitCode,
                pairingSecret = memberInvite.pairingSecret,
                deviceName = "Partner-Xiaomi-15",
            )
            val partnerPhone = MilocoPinnedCompanionClient(partnerCreds)

            val childInvite = oldSecurity.createPairingChallenge(
                PairCreateRequest(
                    memberId = "member_kid",
                    role = MemberRole.CHILD,
                    isPersonalDevice = true,
                    adultPin = "8642",
                ),
                oldEngine,
            )
            val childCreds = MilocoPinnedCompanionClient.pairWithHost(
                hostBaseUrl = httpsBase,
                expectedCertFp = hostFp,
                pairingId = childInvite.pairingId,
                sixDigitCode = childInvite.sixDigitCode,
                pairingSecret = childInvite.pairingSecret,
                deviceName = "Kid-Watch-Phone",
            )
            val childPhone = MilocoPinnedCompanionClient(childCreds)

            // 4. Queue an irreversible lock unlock; verify CHILD cannot see approval tokens, read audit/keyframes, or approve!
            val queued = partnerPhone.executeDeviceCommand("lock.front", "locked", JsonPrimitive(false))
            val approval = assertIs<CommandOutcome.QueuedForApproval>(queued).approval
            assertTrue(childPhone.fetchOverview().pendingApprovals.isEmpty(), "CHILD must never see PendingApproval tokens")

            pinnedRawClient.newCall(
                Request.Builder()
                    .url("$httpsBase/api/events")
                    .header("Authorization", "Bearer ${childCreds.bearerToken}")
                    .get()
                    .build(),
            ).execute().use { resp ->
                assertEquals(403, resp.code, "CHILD must be denied audit log access")
            }
            pinnedRawClient.newCall(
                Request.Builder()
                    .url("$httpsBase/api/media/frames/cam_living/f1")
                    .header("Authorization", "Bearer ${childCreds.bearerToken}")
                    .get()
                    .build(),
            ).execute().use { resp ->
                assertEquals(403, resp.code, "CHILD must be denied camera keyframe access")
            }
            // Slice 11 RBAC: CHILD must be denied schedules, semantic watches, billing, and perception pause; MEMBER allowed!
            for (restrictedPath in listOf("/api/schedules", "/api/semantic-watches", "/api/billing/summary", "/api/cameras")) {
                pinnedRawClient.newCall(
                    Request.Builder()
                        .url("$httpsBase$restrictedPath")
                        .header("Authorization", "Bearer ${childCreds.bearerToken}")
                        .get()
                        .build(),
                ).execute().use { resp ->
                    assertEquals(403, resp.code, "CHILD must be denied $restrictedPath")
                }
                pinnedRawClient.newCall(
                    Request.Builder()
                        .url("$httpsBase$restrictedPath")
                        .header("Authorization", "Bearer ${partnerCreds.bearerToken}")
                        .get()
                        .build(),
                ).execute().use { resp ->
                    assertEquals(200, resp.code, "Adult MEMBER must be allowed $restrictedPath")
                }
            }
            // Slice 12: POST /api/cameras must be ADMIN-only (MEMBER denied 403), and /api/health reports livenessState
            pinnedRawClient.newCall(
                Request.Builder()
                    .url("$httpsBase/api/cameras")
                    .header("Authorization", "Bearer ${partnerCreds.bearerToken}")
                    .post("""{"id":"cam_x","name":"X","primaryRoom":"living_room","visibleRooms":["living_room"]}""".toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(403, resp.code, "Non-ADMIN MEMBER must be denied POST /api/cameras")
            }
            pinnedRawClient.newCall(
                Request.Builder().url("$httpsBase/api/health").get().build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                assertTrue(resp.body?.string().orEmpty().contains("livenessState"))
            }
            // Malformed JSON on POST /api/memories/{id}/confirm must return 400 and NEVER silently promote candidate!
            val candMem = oldHarness.memoryManager.proposeCandidate("原始待确认习惯", roomId = "living_room", episodeId = "ep_http_test")
            pinnedRawClient.newCall(
                Request.Builder()
                    .url("$httpsBase/api/memories/${candMem.memoryId}/confirm")
                    .header("Authorization", "Bearer ${partnerCreds.bearerToken}")
                    .post("""{"editedContent":"截断的未闭合""".toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(400, resp.code, "Malformed memory confirm JSON must fail with HTTP 400")
            }
            val untouched = oldStore.listMemories().first { it.memoryId == candMem.memoryId }
            assertEquals(com.miloco.core.domain.MemoryTier.CANDIDATE, untouched.tier, "Malformed request must leave memory at CANDIDATE")
            assertEquals("原始待确认习惯", untouched.content)
            // v3.6.0 RBAC: CHILD calling POST /api/butler/ask MUST receive stripped diagnostic fields (no stepTraces/turnContextPreview/evidenceFrameRefs),
            // while Adult MEMBER receives full Engineering Mode trace data!
            val askBody = """{"request":"家里现在状态怎么样"}"""
            pinnedRawClient.newCall(
                Request.Builder()
                    .url("$httpsBase/api/butler/ask")
                    .header("Authorization", "Bearer ${childCreds.bearerToken}")
                    .post(askBody.toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                val ep = MilocoStore.json.decodeFromString(com.miloco.core.domain.EpisodeRecord.serializer(), resp.body!!.string())
                assertTrue(ep.stepTraces.isEmpty(), "CHILD must not receive Engineering Mode stepTraces")
                assertEquals(null, ep.turnContextPreview, "CHILD must not receive raw multi-room turnContextPreview")
                assertTrue(ep.evidenceFrameRefs.isEmpty(), "CHILD must not receive camera evidenceFrameRefs")
            }
            pinnedRawClient.newCall(
                Request.Builder()
                    .url("$httpsBase/api/butler/ask")
                    .header("Authorization", "Bearer ${partnerCreds.bearerToken}")
                    .post(askBody.toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                val ep = MilocoStore.json.decodeFromString(com.miloco.core.domain.EpisodeRecord.serializer(), resp.body!!.string())
                assertTrue(ep.stepTraces.isNotEmpty(), "Adult MEMBER must receive Engineering Mode stepTraces")
                assertTrue(!ep.turnContextPreview.isNullOrBlank(), "Adult MEMBER must receive turnContextPreview")
            }
            assertFails {
                childPhone.confirmPendingApproval(
                    approval.token,
                    biometricSignatureBase64 = childPhone.signApprovalWithSoftwareKey(approval.token),
                )
            }

            // Forged/invalid ECDSA signature or missing signature without PIN MUST fail!
            assertFails {
                partnerPhone.confirmPendingApproval(approval.token, biometricSignatureBase64 = "Zm9yZ2VkX3NpZw==")
            }
            val sharedDashboardClient = MilocoPinnedCompanionClient(
                CompanionPairingCredentials(
                    hostBaseUrl = httpsBase,
                    certFp = hostFp,
                    bearerToken = oldSecurity.localHostAdminBearerToken,
                    sessionId = "local_host",
                    memberId = "member_owner",
                    role = MemberRole.ADMIN,
                    isPersonalDevice = false,
                    homeId = "home_default",
                ),
            )
            assertFails {
                sharedDashboardClient.confirmPendingApproval(approval.token, biometricSignatureBase64 = "Zm9yZ2VkX3NpZw==")
            }

            // Adult personal phone signs `"APPROVE|<token>|<sessionId>"` with its paired ECDSA P-256 private key -> unlocks!
            val validEcdsaSig = partnerPhone.signApprovalWithSoftwareKey(approval.token)
            val unlocked = partnerPhone.confirmPendingApproval(
                approvalToken = approval.token,
                biometricSignatureBase64 = validEcdsaSig,
            )
            assertIs<CommandOutcome.Executed>(unlocked)

            // 5. Export AES-256-GCM EncryptedHomeSnapshotV2 (`handoverDecommission = true`, requires adult PIN):
            //    old host enters `STANDBY_EXPORTED`; new host imports atomically, bumps `home_epoch`,
            //    inherits exact `certFp`, restores real Home Assistant driver, and `partnerPhone` reconnects with ZERO re-pairing!
            assertFailsWith<MilocoException.IrreversibleApprovalRequired> {
                oldSecurity.exportEncryptedSnapshotV2(
                    engine = oldEngine,
                    passphrase = "CorrectHorseBatteryStaple!",
                    handoverDecommission = true,
                )
            }
            // Seed household_profile_v1 + scheduledReminder + semanticWatch on old host so we verify v2 encrypted migration
            // preserves all of them AND clears stale rules on the destination host!
            oldStore.setKvRaw("household_profile_v1", """{"homeLayoutSummary":"示范之家三室两厅"}""")
            oldStore.saveScheduledReminder(
                com.miloco.core.domain.ScheduledReminder(
                    reminderId = "rem_mig_1",
                    title = "睡前提醒",
                    instruction = "提醒关灯",
                    nextTriggerAtMs = 999_999L,
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                ),
            )
            oldStore.saveSemanticWatch(
                com.miloco.core.domain.SemanticWatchRule(
                    watchId = "sw_mig_1",
                    title = "门口看护",
                    conditionText = "门口有人",
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                ),
            )
            val encryptedV2 = oldSecurity.exportEncryptedSnapshotV2(
                engine = oldEngine,
                passphrase = "CorrectHorseBatteryStaple!",
                handoverDecommission = true,
                adultPin = "8642",
            )
            assertEquals(HostRunState.STANDBY_EXPORTED, oldEngine.overview().hostRunState)

            val newStore = MilocoStore.openInMemory()
            newStore.setKvRaw("household_profile_v1", """{"homeLayoutSummary":"旧租客残留档案"}""")
            newStore.saveScheduledReminder(
                com.miloco.core.domain.ScheduledReminder(
                    reminderId = "rem_stale_dest",
                    title = "旧主机残留提醒",
                    instruction = "不应保留",
                    nextTriggerAtMs = 123L,
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                ),
            )
            val newEngine = MilocoEngine.createWithMock(newStore)
            val newMcpRegistry = McpTokenRegistry(mapOf("mlc_admin_new_host" to MemberRole.ADMIN))
            val newSecurity = HostSecurityManager(newStore)
            val newBridge = MiotBridgeManager(
                engine = newEngine,
                store = newStore,
                haDriverFactory = { cfg ->
                    HomeAssistantDriver(
                        config = cfg,
                        transportOverride = { _, path, _ ->
                            if (path == "/api/states") {
                                """[{"entity_id":"lock.front","state":"locked","attributes":{"friendly_name":"入户门锁"}}]"""
                            } else {
                                "[]"
                            }
                        },
                    )
                },
            )

            // Wrong passphrase MUST fail AES-256-GCM authentication
            assertFailsWith<MilocoException.InvalidSnapshot> {
                newSecurity.importEncryptedSnapshotV2(newEngine, encryptedV2, "WrongPassphrase123")
            }

            newSecurity.importEncryptedSnapshotV2(newEngine, encryptedV2, "CorrectHorseBatteryStaple!")
            assertEquals("""{"homeLayoutSummary":"示范之家三室两厅"}""", newStore.getKvRaw("household_profile_v1"))
            val migratedReminders = newStore.listScheduledReminders()
            assertTrue(migratedReminders.any { it.reminderId == "rem_mig_1" }, "Migration must carry source reminders")
            assertTrue(migratedReminders.none { it.reminderId == "rem_stale_dest" }, "Migration must wipe stale destination reminders")
            assertTrue(newStore.listSemanticWatches().any { it.watchId == "sw_mig_1" }, "Migration must carry source semantic watches")
            newBridge.restorePersistedConnection()
            assertEquals(ActiveDriverKind.HOME_ASSISTANT, newBridge.status().activeDriverKind, "Migrated host MUST restore active real driver")
            assertEquals(hostFp, newSecurity.currentCertFingerprint(), "New host MUST inherit exact TLS cert_fp")
            assertEquals(2L, newEngine.overview().homeEpoch)
            assertNotEquals(oldEngine.overview().hostInstanceId, newEngine.overview().hostInstanceId)

            val newServer = MilocoHttpServer(
                milocoEngine = newEngine,
                miotBridge = newBridge,
                mcpTokenRegistry = newMcpRegistry,
                securityManager = newSecurity,
                host = "127.0.0.1",
                port = 0,
                enableLanTls = true,
                tlsHost = "127.0.0.1",
                tlsPort = 0,
                requireApiBearerAuth = true,
            )
            newServer.start(wait = false)
            try {
                val newTlsPort = newServer.boundHttpsPort()!!
                val migratedPartnerPhone = MilocoPinnedCompanionClient(
                    partnerCreds.copy(hostBaseUrl = "https://127.0.0.1:$newTlsPort"),
                )
                val migratedOverview = migratedPartnerPhone.fetchOverview()
                assertEquals(2L, migratedOverview.homeEpoch)

                // 6. Layer-3 split-brain guard: if an even newer epoch=3 peer appears on LAN, newEngine steps down!
                val demoted = newEngine.demoteOnPeerEpochConflict(
                    peerHomeId = newEngine.worldSummary().topology.homeId,
                    peerEpoch = 3L,
                    peerInstanceId = "host_newer_tablet",
                )
                assertTrue(demoted)
                assertEquals(HostRunState.STANDBY_CONFLICT, newEngine.overview().hostRunState)
                migratedPartnerPhone.close()
            } finally {
                newServer.stop()
                newStore.close()
            }

            partnerPhone.close()
            childPhone.close()
            sharedDashboardClient.close()
        } finally {
            oldServer.stop()
            oldStore.close()
        }
    }

    @Test
    fun `cache-first cold boot hydrates account homes devices scenes and cameras with zero network calls then live-syncs in Phase 2`() = runTest {
        val dbFile = kotlin.io.path.createTempFile("miloco_cold_boot_", ".db").toFile()
        try {
            // 1. Seed a persisted MIoT Cloud account + cached devices (including a real camera + smoke sensor) + homes + scenes
            val seedStore = MilocoStore.openFile(dbFile)
            val seedCreds = com.miloco.core.miot.XiaomiSessionCredentials(
                userId = "uid_leon_99",
                serviceToken = "tok_demo",
                ssecurity = "MTIzNDU2Nzg5MDEyMzQ1Ng==",
                region = "cn",
                targetHomeId = "home_demo",
            )
            seedStore.setKv("active_driver_kind", ActiveDriverKind.MIOT_CLOUD)
            seedStore.setKv("miot_xiaomi_creds", seedCreds)
            seedStore.setKv(
                "real_driver_cached_devices",
                listOf(
                    com.miloco.core.domain.DeviceInfo(
                        id = "cam_study_real",
                        name = "书房小米智能摄像机",
                        roomId = "room_study",
                        category = com.miloco.core.domain.DeviceCategory.CAMERA,
                        model = "chuangmi.camera.055a02",
                        properties = mapOf("on" to JsonPrimitive(true)),
                        writableProperties = setOf("on"),
                    ),
                    com.miloco.core.domain.DeviceInfo(
                        id = "smoke_kitchen_real",
                        name = "厨房烟感",
                        roomId = "kitchen",
                        category = com.miloco.core.domain.DeviceCategory.SMOKE_DETECTOR,
                        model = "lumi.sensor_smoke.v1",
                        // Intentionally seed stale cached `alarm=true` to prove Phase-1/Phase-2 offline boot NEVER fires phantom sirens!
                        properties = mapOf("alarm" to JsonPrimitive(true)),
                    ),
                ),
            )
            seedStore.setKv("real_driver_cached_rooms", mapOf("room_study" to "书房", "kitchen" to "厨房"))
            seedStore.setKv(
                "real_driver_cached_homes",
                listOf(com.miloco.core.miot.XiaomiHomeSummary("home_demo", "示范之家", 2)),
            )
            seedStore.setKv(
                "real_driver_cached_scenes",
                listOf(com.miloco.core.domain.HomeScene("sc_goodnight", "晚安提醒", "home_demo")),
            )
            seedStore.close()

            // 2. Cold boot on fresh store/engine with a cloud transport that tracks network calls
            val bootStore = MilocoStore.openFile(dbFile)
            try {
                val bootEngine = MilocoEngine.createWithMock(bootStore)
                var cloudCallCount = 0
                var smokeOnline = false
                var liveSmokeAlarm = true
                val bootBridge = MiotBridgeManager(
                    engine = bootEngine,
                    store = bootStore,
                    miotDriverFactory = { creds, resolver ->
                        com.miloco.core.miot.MiotHomeDriver(
                            credentials = creds,
                            specResolver = resolver.apply {
                                putModelUrnMapping("chuangmi.camera.055a02", "urn:miot-spec-v2:device:camera:0000A01C:chuangmi-055a02:1")
                                putCached(
                                    com.miloco.core.miot.ResolvedMiotDeviceSpec(
                                        urn = "urn:miot-spec-v2:device:camera:0000A01C:chuangmi-055a02:1",
                                        category = com.miloco.core.domain.DeviceCategory.CAMERA,
                                        properties = mapOf(
                                            "on" to com.miloco.core.miot.MiotPropertyBinding("on", 2, 1, "bool", true, true, "on"),
                                        ),
                                    ),
                                )
                                putModelUrnMapping("lumi.sensor_smoke.v1", "urn:miot-spec-v2:device:smoke-sensor:0000A023:lumi-v1:1")
                                putCached(
                                    com.miloco.core.miot.ResolvedMiotDeviceSpec(
                                        urn = "urn:miot-spec-v2:device:smoke-sensor:0000A023:lumi-v1:1",
                                        category = com.miloco.core.domain.DeviceCategory.SMOKE_DETECTOR,
                                        properties = mapOf(
                                            "alarm" to com.miloco.core.miot.MiotPropertyBinding("alarm", 2, 1, "bool", true, false, "smoke-concentration"),
                                        ),
                                    ),
                                )
                            },
                            transportOverride = { path, _ ->
                                cloudCallCount += 1
                                when (path) {
                                    "/homeroom/gethome" -> kotlinx.serialization.json.buildJsonObject {
                                        put("code", JsonPrimitive(0))
                                        put(
                                            "result",
                                            kotlinx.serialization.json.buildJsonObject {
                                                put(
                                                    "homelist",
                                                    kotlinx.serialization.json.buildJsonArray {
                                                        add(
                                                            kotlinx.serialization.json.buildJsonObject {
                                                                put("id", JsonPrimitive("home_demo"))
                                                                put("name", JsonPrimitive("示范之家"))
                                                                put(
                                                                    "dids",
                                                                    kotlinx.serialization.json.buildJsonArray {
                                                                        add(JsonPrimitive("cam_study_real"))
                                                                        add(JsonPrimitive("smoke_kitchen_real"))
                                                                    },
                                                                )
                                                                put(
                                                                    "roomlist",
                                                                    kotlinx.serialization.json.buildJsonArray {
                                                                        add(
                                                                            kotlinx.serialization.json.buildJsonObject {
                                                                                put("id", JsonPrimitive("study"))
                                                                                put("name", JsonPrimitive("书房"))
                                                                                put("dids", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive("cam_study_real")) })
                                                                            },
                                                                        )
                                                                        add(
                                                                            kotlinx.serialization.json.buildJsonObject {
                                                                                put("id", JsonPrimitive("kitchen"))
                                                                                put("name", JsonPrimitive("厨房"))
                                                                                put("dids", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive("smoke_kitchen_real")) })
                                                                            },
                                                                        )
                                                                    },
                                                                )
                                                            },
                                                        )
                                                    },
                                                )
                                            },
                                        )
                                    }
                                    "/v2/home/device_list_page" -> kotlinx.serialization.json.buildJsonObject {
                                        put("code", JsonPrimitive(0))
                                        put(
                                            "result",
                                            kotlinx.serialization.json.buildJsonObject {
                                                put(
                                                    "list",
                                                    kotlinx.serialization.json.buildJsonArray {
                                                        add(
                                                            kotlinx.serialization.json.buildJsonObject {
                                                                put("did", JsonPrimitive("cam_study_real"))
                                                                put("name", JsonPrimitive("书房小米智能摄像机"))
                                                                put("model", JsonPrimitive("chuangmi.camera.055a02"))
                                                                put("isOnline", JsonPrimitive(true))
                                                            },
                                                        )
                                                        add(
                                                            kotlinx.serialization.json.buildJsonObject {
                                                                put("did", JsonPrimitive("smoke_kitchen_real"))
                                                                put("name", JsonPrimitive("厨房烟感"))
                                                                put("model", JsonPrimitive("lumi.sensor_smoke.v1"))
                                                                put("isOnline", JsonPrimitive(smokeOnline))
                                                            },
                                                        )
                                                    },
                                                )
                                                put("has_more", JsonPrimitive(false))
                                            },
                                        )
                                    }
                                    "/miotspec/prop/get" -> kotlinx.serialization.json.buildJsonObject {
                                        put("code", JsonPrimitive(0))
                                        put(
                                            "result",
                                            kotlinx.serialization.json.buildJsonArray {
                                                add(
                                                    kotlinx.serialization.json.buildJsonObject {
                                                        put("did", JsonPrimitive("cam_study_real"))
                                                        put("siid", JsonPrimitive(2))
                                                        put("piid", JsonPrimitive(1))
                                                        put("code", JsonPrimitive(0))
                                                        put("value", JsonPrimitive(true))
                                                    },
                                                )
                                                add(
                                                    kotlinx.serialization.json.buildJsonObject {
                                                        put("did", JsonPrimitive("smoke_kitchen_real"))
                                                        put("siid", JsonPrimitive(2))
                                                        put("piid", JsonPrimitive(1))
                                                        put("code", JsonPrimitive(0))
                                                        put("value", JsonPrimitive(liveSmokeAlarm))
                                                    },
                                                )
                                            },
                                        )
                                    }
                                    else -> kotlinx.serialization.json.buildJsonObject {
                                        put("code", JsonPrimitive(0))
                                        put("result", kotlinx.serialization.json.buildJsonObject {})
                                    }
                                }
                            },
                        )
                    },
                )

                // Phase 1: Instant cache-first restore MUST make ZERO cloud HTTP calls!
                bootBridge.restorePersistedConnection(deferNetworkSync = true)
                assertEquals(0, cloudCallCount, "Phase-1 cache-first cold boot must NOT block on Xiaomi cloud HTTP!")
                val cachedSt = bootBridge.status()
                assertEquals(ActiveDriverKind.MIOT_CLOUD, cachedSt.activeDriverKind)
                assertEquals("uid_leon_99", cachedSt.xiaomiUserId)
                assertEquals("home_demo", cachedSt.selectedXiaomiHomeId)
                assertEquals("示范之家", cachedSt.availableXiaomiHomes.firstOrNull()?.homeName)
                assertEquals(2, cachedSt.discoveredDeviceCount)
                assertEquals(1, cachedSt.manualSceneCount)

                // Discovered real Mi Home camera must be auto-registered into topology.cameras with privacy-first defaults!
                val autoCam = bootEngine.worldSummary().topology.cameras.firstOrNull { it.id == "cam_miot_cam_study_real" }
                assertTrue(autoCam != null, "Real Mi Home camera must be auto-registered in topology.cameras")
                assertEquals("书房小米智能摄像机", autoCam!!.name)
                assertTrue("cam_study_real" in autoCam.linkedDeviceIds)
                assertTrue(autoCam.audioMuted, "Auto-registered camera must default to audioMuted=true")

                // Phase 2a: Offline smoke sensor with stale cached `alarm=true` MUST NOT fire a phantom SAFETY_ALERT!
                val syncedOfflineOk = bootBridge.syncActiveDriverLive()
                assertTrue(syncedOfflineOk)
                assertTrue(cloudCallCount > 0, "Phase-2 sync must hit cloud transport")
                assertTrue(
                    bootEngine.recentEvents(10).none { it.salience == com.miloco.core.domain.Salience.SAFETY_ALERT },
                    "Offline smoke sensor with stale cached alarm=true must NEVER fire a phantom emergency alarm!",
                )

                // Phase 2b: Once online and live cloud reports `alarm=true`, Phase-2 live sync MUST immediately fast-track SAFETY_ALERT!
                smokeOnline = true
                val syncedOnlineOk = bootBridge.syncActiveDriverLive()
                assertTrue(syncedOnlineOk)
                assertTrue(
                    bootEngine.recentEvents(10).any { it.salience == com.miloco.core.domain.Salience.SAFETY_ALERT && it.source == "driver_attach_alarm" },
                    "Phase-2 live sync must immediately fast-track active live hardware alarms",
                )
            } finally {
                bootStore.close()
            }
        } finally {
            dbFile.delete()
        }
    }

    @Test
    fun v4RoutesEnforceStrictRbacAndCookieSessionAuth() = testApplication {
        val store = MilocoStore.openInMemory()
        val engine = MilocoEngine.createWithMock(store)
        val tokens = McpTokenRegistry(
            mapOf(McpTokenRegistry.generateRandomToken("mlc_admin_") to MemberRole.ADMIN),
        )
        val sec = HostSecurityManager(store, tokens)
        val (_, guestToken) = sec.issueWebBrowserSession(
            deviceName = "GuestPhone",
            memberId = "member_guest",
            role = MemberRole.GUEST,
        )
        val passHash = MilocoStore.sha256Hex("secret-pass-2026")
        val photoStore = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
        application {
            configureMilocoModule(
                engine = engine,
                mcpTokenRegistry = tokens,
                securityManager = sec,
                webPasscodeSha256 = passHash,
                memberPhotoReader = { id -> photoStore[id] },
                memberPhotoWriter = { id, bytes ->
                    photoStore[id] = bytes
                    "ref_${id}_1"
                },
                memberPhotoDeleter = { id -> photoStore.remove(id) != null },
                requireApiBearerAuth = true,
            )
        }

        // 1. GUEST strictly forbidden from camera live status, camera access toggle, snapshot, AI settings, speaker test, situation & member photos!
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/cameras/live") { header(HttpHeaders.Authorization, "Bearer $guestToken") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/situation") { header(HttpHeaders.Authorization, "Bearer $guestToken") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/profile/members/m1/photo") { header(HttpHeaders.Authorization, "Bearer $guestToken") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/cameras/cam_living/snapshot.jpg") { header(HttpHeaders.Authorization, "Bearer $guestToken") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/cameras/cam_living/stream.mjpg") { header(HttpHeaders.Authorization, "Bearer $guestToken") }.status)
        assertEquals(
            HttpStatusCode.Forbidden,
            client.post("/api/profile") {
                header(HttpHeaders.Authorization, "Bearer $guestToken")
                contentType(ContentType.Application.Json)
                setBody("""{"members":[]}""")
            }.status,
        )
        assertEquals(
            HttpStatusCode.Forbidden,
            client.post("/api/cameras/cam_living/access") {
                header(HttpHeaders.Authorization, "Bearer $guestToken")
                contentType(ContentType.Application.Json)
                setBody("""{"enabled":true,"audioListening":true}""")
            }.status,
        )
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/settings/ai") { header(HttpHeaders.Authorization, "Bearer $guestToken") }.status)
        assertEquals(
            HttpStatusCode.Forbidden,
            client.post("/api/speakers/test") {
                header(HttpHeaders.Authorization, "Bearer $guestToken")
                contentType(ContentType.Application.Json)
                setBody("""{"text":"hello"}""")
            }.status,
        )

        // 2. Passcode login issues HttpOnly SameSite=Lax cookie accepted on protected routes!
        val badLogin = client.post("/api/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"passcode":"wrong"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, badLogin.status)

        val okLogin = client.post("/api/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"passcode":"secret-pass-2026"}""")
        }
        assertEquals(HttpStatusCode.OK, okLogin.status)
        val setCookie = okLogin.headers[HttpHeaders.SetCookie].orEmpty()
        assertTrue(setCookie.contains("miloco_sid=") && setCookie.contains("HttpOnly", ignoreCase = true))
        val cookieVal = setCookie.substringAfter("miloco_sid=").substringBefore(";")

        val authedWithCookie = client.get("/api/cameras/live") {
            header(HttpHeaders.Cookie, "miloco_sid=$cookieVal")
        }
        assertEquals(HttpStatusCode.OK, authedWithCookie.status)

        // 2b. ADMIN POST /api/profile preserves relationTag & appearanceNotes; POST /api/schedules auto-computes nextTriggerAtMs; disabled cam stream.mjpg -> 404!
        val profSave = client.post("/api/profile") {
            header(HttpHeaders.Cookie, "miloco_sid=$cookieVal")
            contentType(ContentType.Application.Json)
            setBody("""{"members":[{"id":"m_aming","name":"阿明","nickname":"阿明","role":"GUEST","relationTag":"常客朋友","appearanceNotes":"戴黑框眼镜"}],"dailyRoutines":"晚饭19点"}""")
        }
        assertEquals(HttpStatusCode.OK, profSave.status)
        assertTrue(profSave.bodyAsText().contains("常客朋友") && profSave.bodyAsText().contains("戴黑框眼镜"))

        // Upload photo -> readable; remove member from profile -> orphan photo purged & GET returns 404!
        val upPhoto = client.post("/api/profile/members/m_aming/photo") {
            header(HttpHeaders.Cookie, "miloco_sid=$cookieVal")
            setBody(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x11, 0xFF.toByte(), 0xD9.toByte()))
        }
        assertEquals(HttpStatusCode.OK, upPhoto.status)
        assertEquals(
            HttpStatusCode.OK,
            client.get("/api/profile/members/m_aming/photo") { header(HttpHeaders.Cookie, "miloco_sid=$cookieVal") }.status,
        )
        val profRemoveMember = client.post("/api/profile") {
            header(HttpHeaders.Cookie, "miloco_sid=$cookieVal")
            contentType(ContentType.Application.Json)
            setBody("""{"members":[],"dailyRoutines":"晚饭19点"}""")
        }
        assertEquals(HttpStatusCode.OK, profRemoveMember.status)
        assertTrue(!photoStore.containsKey("m_aming"), "Removing member from profile must delete orphan reference photo")
        assertEquals(
            HttpStatusCode.NotFound,
            client.get("/api/profile/members/m_aming/photo") { header(HttpHeaders.Cookie, "miloco_sid=$cookieVal") }.status,
        )

        val schedSave = client.post("/api/schedules") {
            header(HttpHeaders.Cookie, "miloco_sid=$cookieVal")
            contentType(ContentType.Application.Json)
            setBody("""{"reminderId":"rem_s4_test","title":"睡前吃维生素","instruction":"准备睡前吃维生素","scheduleKind":"DAILY_TIME","hour":22,"minute":0,"nextTriggerAtMs":0,"enabled":true,"createdAtMs":0,"updatedAtMs":0}""")
        }
        assertEquals(HttpStatusCode.OK, schedSave.status)
        assertTrue(!schedSave.bodyAsText().contains("\"nextTriggerAtMs\":0"), "POST /api/schedules must auto-compute nextTriggerAtMs > 0")

        assertEquals(
            HttpStatusCode.NotFound,
            client.get("/api/cameras/nonexistent_cam/stream.mjpg") {
                header(HttpHeaders.Cookie, "miloco_sid=$cookieVal")
            }.status,
        )

        // 3. Restart simulation: issuing a new browser session on a freshly constructed HostSecurityManager
        // (before ensureInitialized is called) MUST preserve all previously persisted sessions!
        val countBeforeRestart = sec.listCompanionSessions().size
        assertTrue(countBeforeRestart >= 2)
        val freshSecAfterRestart = HostSecurityManager(store, tokens)
        freshSecAfterRestart.issueWebBrowserSession(deviceName = "SecondBrowser", memberId = "member_owner", role = MemberRole.ADMIN)
        assertEquals(countBeforeRestart + 1, freshSecAfterRestart.listCompanionSessions().size)

        store.close()
    }
}
