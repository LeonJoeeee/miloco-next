package com.miloco.core.harness

import com.miloco.core.domain.AppliancePhase
import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.ChatToolCall
import com.miloco.core.domain.CommandActor
import com.miloco.core.domain.DecisionRoute
import com.miloco.core.domain.DeviceCategory
import com.miloco.core.domain.DeviceCommand
import com.miloco.core.domain.DeviceInfo
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.EmergencyStatus
import com.miloco.core.domain.HomeDriver
import com.miloco.core.domain.HomeScene
import com.miloco.core.domain.HouseMode
import com.miloco.core.domain.HouseholdWeatherSnapshot
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.MilocoException
import com.miloco.core.domain.MockHomeDriver
import com.miloco.core.domain.Modality
import com.miloco.core.domain.NotificationChannel
import com.miloco.core.domain.PerceptEventInput
import com.miloco.core.domain.RoomSituation
import com.miloco.core.domain.Salience
import com.miloco.core.domain.ScheduledReminder
import com.miloco.core.domain.SpeakerSpeakResult
import com.miloco.core.domain.TurnDecision
import com.miloco.core.domain.WeatherHourlyForecast
import com.miloco.core.fusion.AcousticSegment
import com.miloco.core.fusion.AcousticTriggerKind
import com.miloco.core.fusion.HostSpeakerEchoGuard
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.inference.CachedCompletionResult
import com.miloco.core.inference.FastQaAnswer
import com.miloco.core.inference.FastQaEvaluationResult
import com.miloco.core.inference.FastQaQuestionSpec
import com.miloco.core.inference.NativeHardwareProfile
import com.miloco.core.storage.MilocoStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class KernelContractTest {
    @Test
    fun emptyReplyFallbackNeverSpeaks() = runTest {
        withFixture {
            var completions = 0
            val harness = harness(backend = backend("empty-reply") { completions++; "" })
            val episode = harness.askButler(
                "管家，你在吗？", MemberRole.MEMBER,
                inputChannel = ButlerInputChannel.AMBIENT_AUDIO, sourceRoomId = "study", nowMs = NOW,
            )

            assertEquals(1, completions)
            assertEquals("全屋态势平稳，管家保持静默守候", episode.auditSummary)
            assertTrue(spoken.isEmpty())
        }
    }

    @Test
    fun silentMemorizeIndexesNoteWithoutToolsOrSpeech() = runTest {
        withFixture {
            val note = "家人商量明天早上九点飞三亚旅游三天。"
            val fastQa = StubFastQaExecutor(
                answers = routineProbabilities(react = 0.06f, danger = 0.01f, memorize = 0.94f),
                continuation = note,
            )
            val harness = harness(fastQa = fastQa)
            // Non-audio observation carries p_memorize in single-wave FastQA (ambient audio delegates to continuous ambient log).
            engine.ingestEvent(
                PerceptEventInput(
                    eventTimeMs = NOW,
                    roomId = "study",
                    modality = Modality.VISION,
                    salience = Salience.URGENT,
                    source = "cam_study",
                    summary = "书房桌上放着行李箱与登机牌",
                ),
            )

            val trace = assertNotNull(harness.processFastQaCycle(nowMs = NOW + 500L))

            assertEquals(DecisionRoute.SILENT_MEMORIZE, trace.route)
            assertEquals(note, trace.recordedNote)
            assertTrue(store.searchMemoriesFts("三亚", 5, nowMs = NOW + 500L).any { note in it.content && it.roomId == "study" })
            assertTrue(store.listRecentEpisodes().isEmpty())
            assertTrue(driver.commands.isEmpty())
            assertTrue(spoken.isEmpty())
        }
    }

    @Test
    fun echoMuteIsIsolatedPerRoom() {
        val guard = HostSpeakerEchoGuard()
        guard.recordSpeakerPlayback("客厅现在二十三度。", roomId = "study", nowMs = NOW)
        assertTrue(guard.isMutedNow(nowMs = NOW + 400L, roomId = "study"))
        assertFalse(guard.isMutedNow(nowMs = NOW + 400L, roomId = "bedroom"))
    }

    @Test
    fun perceptionPauseBlocksQueuedAmbientAudioBeforeInference() = runTest {
        withFixture {
            val harness = harness()
            val generation = engine.currentPerceptionGeneration()
            engine.setPerceptionPaused(true, nowMs = NOW)

            val episode = harness.askButler(
                "管家把书房窗帘打开", MemberRole.MEMBER,
                inputChannel = ButlerInputChannel.AMBIENT_AUDIO, sourceRoomId = "study",
                expectedPerceptionGen = generation, nowMs = NOW + 1_000L,
            )

            assertEquals(TurnDecision.NO_OP, episode.decision)
            assertTrue("感知已暂停" in episode.auditSummary)
            assertTrue(episode.stepTraces.isEmpty())
            assertTrue(driver.commands.isEmpty())
            assertTrue(spoken.isEmpty())
        }
    }

    @Test
    fun awayModeDefersReminderEvenWithRecentPresence() = runTest {
        withFixture {
            val harness = harness()
            harness.updateLivingSituation(harness.activeHomeScopeId(), NOW) {
                it.copy(roomSituations = mapOf("study" to RoomSituation("study", "书房", occupancyState = "PRESENT", updatedAtMs = NOW)))
            }
            engine.setHouseMode(HouseMode.AWAY)
            val due = ScheduledReminder("rem_away", "吃午饭", "记得吃午饭", nextTriggerAtMs = NOW, createdAtMs = NOW, updatedAtMs = NOW)

            assertEquals("DEFERRED_ABSENT", harness.dispatchReminderWithPresenceGate(due, nowMs = NOW))
            val deferred = harness.currentLivingSituation(NOW).deferredReminders.single()
            assertEquals(due.reminderId, deferred.reminderId)
            assertEquals("DEFERRED_ABSENT", deferred.reason)
            assertTrue(spoken.isEmpty())
            assertTrue(alarms.isEmpty())
        }
    }

    @Test
    fun humanOverrideCooldownBlocksBackgroundButAllowsDirectRequest() = runTest {
        withFixture {
            val turnOn = DeviceCommand("light_living", "on", JsonPrimitive(true), CommandActor.Butler("initial"))
            engine.executeDeviceCommand(turnOn, nowMs = NOW - 1_000L)
            engine.executeDeviceCommand(
                turnOn.copy(value = JsonPrimitive(false), actor = CommandActor.Resident("owner")),
                nowMs = NOW,
            )

            val cooldown = assertFailsWith<MilocoException.OverrideCooldownActive> {
                engine.executeDeviceCommand(turnOn.copy(actor = CommandActor.Butler("background")), nowMs = NOW + 1_000L)
            }
            assertEquals(NOW + 30 * 60_000L, cooldown.untilMs)
            assertEquals(JsonPrimitive(false), driver.getDevice("light_living")?.properties?.get("on"))
            assertEquals(2, driver.commands.size)

            engine.executeDeviceCommand(
                turnOn.copy(actor = CommandActor.Butler("direct")), directUserOverride = true, nowMs = NOW + 2_000L,
            )
            assertEquals(JsonPrimitive(true), driver.getDevice("light_living")?.properties?.get("on"))
            assertEquals(3, driver.commands.size)
        }
    }

    @Test
    fun kitchenCavityTemperatureRiseDoesNotTriggerRoomTemperatureAlert() = runTest {
        withFixture {
            for ((time, temp) in listOf(NOW - 60_000L to 40.0, NOW to 110.0)) {
                engine.ingestEvent(
                    PerceptEventInput(
                        eventTimeMs = time, roomId = "kitchen", modality = Modality.IOT_TELEMETRY,
                        salience = Salience.PASSIVE, source = "miot", summary = "微蒸烤腔温 ${temp}°C",
                        payload = buildJsonObject {
                            put("device_id", "oven_kitchen")
                            put("property", "appliance_temp")
                            put("value", temp)
                        },
                    ),
                )
            }

            val events = engine.recentEvents(10)
            assertTrue(events.any { it.payload["value"] == JsonPrimitive(110.0) })
            val world = engine.worldSummary()
            val oven = world.appliances.single { it.deviceId == "oven_kitchen" }
            assertEquals(110.0, oven.temperatureC)
            assertEquals(AppliancePhase.RUNNING, oven.phase)
            assertTrue(world.rooms.single { it.roomId == "kitchen" }.telemetry.none {
                it.deviceId == oven.deviceId && it.property == "temperature"
            })
            assertTrue(events.none { it.salience == Salience.SAFETY_ALERT || "突变" in it.summary }, events.toString())
        }
    }

    @Test
    fun physicalSmokeAlarmFastTracksWithoutInferenceOrDelay() = runTest {
        withFixture {
            val event = assertNotNull(
                engine.ingestEvent(
                    PerceptEventInput(
                        eventTimeMs = NOW, roomId = "kitchen", modality = Modality.IOT_STATE,
                        salience = Salience.SAFETY_ALERT, source = "smoke_kitchen", summary = "厨房烟感告警",
                        payload = buildJsonObject {
                            put("device_id", "smoke_kitchen")
                            put("property", "alarm")
                            put("value", true)
                        },
                    ),
                ),
            )
            harness().handleFastTrackSafetyEvent(event, nowMs = NOW)

            val emergency = store.listRecentEmergencies().single()
            assertEquals(EmergencyStatus.FAST_TRACK_HARDWARE_ALARM, emergency.status)
            assertEquals(NOW, emergency.createdAtMs)
            assertEquals(NOW, emergency.deadlineMs)
            assertTrue("kernel-test-siren" in emergency.deliveryChannels)
            assertEquals(1, alarms.size)
        }
    }

    @Test
    fun semanticDangerIsPendingUntilIndependentVerificationConfirmsIt() = runTest {
        withFixture {
            engine.setEgressPolicy(EgressPolicy(allowTextStateEgress = true))
            var verifications = 0
            val verifier = backend("independent-mock-verifier") {
                verifications++
                assertEquals(EmergencyStatus.PENDING_REVIEW, store.listPendingEmergencies().single().status)
                assertTrue(alarms.isEmpty())
                "VERDICT: CONFIRMED_HAZARD\n书房有人跌倒呼救。"
            }
            val fastQa = StubFastQaExecutor(
                answers = routineProbabilities(react = 0.98f, danger = 0.94f, memorize = 0.2f),
                continuation = "有人大喊救命，好像摔倒站不起来了！",
            )
            val harness = harness(fastQa = fastQa, verifier = verifier)
            ingestAudio()

            val trace = assertNotNull(harness.processFastQaCycle(nowMs = NOW + 500L))

            assertEquals(DecisionRoute.SEMANTIC_DANGER_VERIFY, trace.route)
            assertEquals(1, verifications)
            assertTrue("CONFIRMED_HAZARD" in trace.verifierSummary.orEmpty())
            assertEquals(EmergencyStatus.CONFIRMED_ALARM, store.listRecentEmergencies().single().status)
            assertTrue(store.listPendingEmergencies().isEmpty())
            assertEquals(1, alarms.size)
        }
    }

    @Test
    fun executeSceneBlocksUnlockKeywordBeforeDriver() = runTest {
        withFixture {
            assertFailsWith<MilocoException.IrreversibleApprovalRequired> {
                engine.executeScene("sc_danger_unlock", CommandActor.Butler("scene_test"), nowMs = NOW)
            }
            assertTrue(driver.triggeredScenes.isEmpty())
            // Chinese scene name lookup must also hit high-risk fail-closed guard and resolve safe scene by name
            assertFailsWith<MilocoException.IrreversibleApprovalRequired> {
                engine.executeScene("测试高危开锁场景", CommandActor.Butler("scene_test"), nowMs = NOW)
            }
            engine.executeScene("回家模式", CommandActor.Butler("scene_test"), nowMs = NOW)
            assertEquals(listOf("sc_home"), driver.triggeredScenes)
        }
    }

    @Test
    fun `weather formatting avoids low-prob glue words and semantic watch filters negated keywords`() {
        val snap = HouseholdWeatherSnapshot(
            locationLabel = "成都",
            latitude = 30.67,
            longitude = 104.06,
            fetchedAtMs = NOW,
            currentTempC = 11.0,
            currentConditionLabel = "阴",
            hourlyForecasts = listOf(
                WeatherHourlyForecast(time = "2026-12-09T17:00", tempC = 11.0, weatherCode = 3, conditionLabel = "阴", precipProbPct = 4),
                WeatherHourlyForecast(time = "2026-12-09T18:00", tempC = 10.0, weatherCode = 51, conditionLabel = "毛毛雨", precipProbPct = 3),
                WeatherHourlyForecast(time = "2026-12-09T19:00", tempC = 9.0, weatherCode = 2, conditionLabel = "多云", precipProbPct = 42),
            ),
        )
        val formatted = snap.formatCompactForPrompt("最新", includeExtendedForecast = true)
        assertFalse("阴雨" in formatted, "Low-prob overcast must not glue into 阴雨: $formatted")
        assertFalse("毛毛雨雨" in formatted, "Drizzle must not glue into 毛毛雨雨: $formatted")
        assertFalse("多云雨" in formatted, "Partly cloudy must not glue into 多云雨: $formatted")
        assertTrue("多云(降水42%)" in formatted, "High-prob rain must be clearly parenthesized: $formatted")

        assertFalse(SemanticWatchEvaluator.matchesPositiveKeyword("画面为空，无可见人物或动物。", "人"))
        assertFalse(SemanticWatchEvaluator.matchesPositiveKeyword("书房书桌前没有人，灯光关闭。", "人"))
        assertTrue(SemanticWatchEvaluator.matchesPositiveKeyword("书房画面中有人坐在书桌前。", "人"))
        assertTrue(SemanticWatchEvaluator.matchesPositiveKeyword("没有开灯但有人坐在书桌前。", "人"))

        // Single-wave Chinese audio FastQA keeps only compact high-value probes (no bloated p_need_vision / p_memorize / p_sensitive).
        val audioQs = FastQaDecisionRouter.buildQuestions(
            hasImages = false,
            hasAudio = true,
            roomHasAuthorizedCamera = true,
            inFollowUpWindow = false,
            memberRefs = emptyList(),
            isDirectUser = false,
            allowCloudProbe = true,
        )
        assertEquals(
            listOf("p_wake_word", "p_need_react", "p_danger", "p_need_think", "p_need_ambient_ctx", "p_need_cloud"),
            audioQs.map { it.id },
        )
        assertTrue(audioQs.all { q -> q.options.all { opt -> opt in q.prompt } }, "Every probe option must match its prompt wording: $audioQs")
    }

    @Test
    fun `sleeping target room block does not mute spoken refusal in awake requester room`() = runTest {
        withFixture {
            var step = 0
            val h = harness(
                backend = object : InferenceBackend {
                    override val backendName = "test-per-room-voice-block"
                    override val supportsVision = false
                    override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                        step += 1
                        return if (step == 1) {
                            ChatCompletionResponse(
                                modelUsed = backendName,
                                content = "",
                                toolCalls = listOf(
                                    ChatToolCall(
                                        id = "call_bed",
                                        name = "ask_via_speaker",
                                        argumentsJson = """{"roomId":"bedroom","shortPrompt":"该起床了"}""",
                                    ),
                                ),
                            )
                        } else {
                            ChatCompletionResponse(
                                modelUsed = backendName,
                                content = "主卧目前有人在睡觉，已为您保持安静不打扰。",
                            )
                        }
                    }
                },
            )
            h.updateLivingSituation(h.activeHomeScopeId(), NOW) { cur ->
                cur.copy(
                    roomSituations = cur.roomSituations +
                        ("bedroom" to RoomSituation(roomId = "bedroom", roomName = "主卧", occupancyState = "PRESENT", isSleeping = true, okToVoiceInterrupt = false, updatedAtMs = NOW)) +
                        ("living_room" to RoomSituation(roomId = "living_room", roomName = "客厅", occupancyState = "PRESENT", isSleeping = false, okToVoiceInterrupt = true, updatedAtMs = NOW)),
                )
            }
            val ep = h.askButler(
                userRequest = "管家，用主卧音箱喊一下里面的人该起床了",
                callerRole = MemberRole.MEMBER,
                inputChannel = ButlerInputChannel.AMBIENT_AUDIO,
                sourceRoomId = "living_room",
                nowMs = NOW + 1_000L,
            )
            assertTrue("睡" in ep.auditSummary)
            assertTrue(ep.actionsTaken.any { it == "voice_reply_speaker(living_room)" }, "Awake living_room must still hear refusal! actions=${ep.actionsTaken}")
            assertTrue(spoken.any { "睡" in it }, "Expected audible refusal in living_room, spoken=$spoken")
        }
    }

    private suspend fun withFixture(test: suspend Fixture.() -> Unit) {
        MilocoStore.openInMemory().use { store ->
            val oven = DeviceInfo(
                id = "oven_kitchen", name = "厨房微蒸烤", roomId = "kitchen",
                category = DeviceCategory.KITCHEN_APPLIANCE, properties = mapOf("target_temp" to JsonPrimitive(180)),
            )
            val driver = RecordingDriver(MockHomeDriver(MockHomeDriver.defaultDemoDevices() + oven))
            test(Fixture(store, driver, MilocoEngine.createWithDriver(store, driver)))
        }
    }

    private class RecordingDriver(private val home: MockHomeDriver) : HomeDriver by home {
        val commands = mutableListOf<DeviceCommand>()
        val triggeredScenes = mutableListOf<String>()

        // Only the ID carries the high-risk keyword for sc_danger_unlock; also include a safe & named high-risk scene.
        override suspend fun listScenes() = listOf(
            HomeScene("sc_danger_unlock", "测试场景"),
            HomeScene("sc_unlock_cn", "测试高危开锁场景"),
            HomeScene("sc_home", "回家模式"),
        )

        override suspend fun triggerScene(sceneId: String, nowMs: Long): Boolean {
            triggeredScenes.add(sceneId)
            return true
        }

        override suspend fun executeRaw(command: DeviceCommand, nowMs: Long) =
            home.executeRaw(command, nowMs).also { commands.add(command) }
    }

    private class Fixture(val store: MilocoStore, val driver: RecordingDriver, val engine: MilocoEngine) {
        val spoken = mutableListOf<String>()
        val alarms = mutableListOf<String>()

        fun harness(
            backend: InferenceBackend = backend("unexpected-inference") { error("Kernel path reached inference") },
            fastQa: FastQaExecutor? = null,
            verifier: InferenceBackend = backend("unexpected-verification") { error("Kernel path reached independent verification") },
        ) = ButlerHarness(
            engine = engine,
            llmBackend = backend,
            fastQaRouter = fastQa?.let(::FastQaDecisionRouter),
            riskRouter = RiskRouter(store, verifier, listOf(object : NotificationChannel {
                override val channelName = "kernel-test-siren"
                override val worksOfflineLan = true

                override suspend fun deliverAlert(severity: String, title: String, body: String) {
                    alarms.add(title)
                }
            })),
            voiceReplySpeakerHandler = { room, text ->
                spoken.add(text)
                SpeakerSpeakResult(spoken = true, actualRoomId = room)
            },
            speakerAskHandler = { _, text ->
                spoken.add(text)
                ""
            },
        )

        suspend fun ingestAudio() {
            val segment = AcousticSegment(
                ByteArray(32_000) { 7 }, 16_000, 1_000L, 1800.0, 900.0, 200.0,
                AcousticTriggerKind.SPEECH_ACTIVITY, NOW,
            )
            engine.ingestAmbientAudioSegment("study", "test_host_mic", segment, nowMs = NOW)
        }
    }

    private companion object {
        const val NOW = 1_796_783_400_000L

        fun backend(name: String, complete: suspend () -> String) = object : InferenceBackend {
            override val backendName = name
            override val supportsVision = false
            override suspend fun complete(request: ChatCompletionRequest) =
                ChatCompletionResponse(modelUsed = name, content = complete())
        }
    }
}

internal class StubFastQaExecutor(
    private val answers: Map<String, FastQaAnswer>,
    private val continuation: String? = null,
) : FastQaExecutor {
    override fun isAvailable() = true

    override fun hardwareProfile() = NativeHardwareProfile(
        nativeLibraryLoaded = true, activeAccelerator = "test", mtmdVisionReady = true, mtmdAudioReady = true,
    )

    override suspend fun evaluateFastQa(
        systemPrompt: String,
        contextText: String,
        imageJpegs: List<ByteArray>,
        audioPcm16k: ByteArray?,
        questions: List<FastQaQuestionSpec>,
    ) = FastQaEvaluationResult(
        ok = true,
        cacheEpochId = 1L,
        kvRollbackOk = true,
        answers = questions.mapNotNull { question -> answers[question.id]?.let { question.id to it } }.toMap(),
    )

    override suspend fun completeFromCached(
        expectedCacheEpochId: Long,
        continuationPrompt: String,
        maxTokens: Int,
        useMtp: Boolean,
    ) = CachedCompletionResult(ok = true, text = checkNotNull(continuation))

    override suspend fun completeLocal(request: ChatCompletionRequest): ChatCompletionResponse? = null
}

internal fun yesNoAnswer(p: Float) = FastQaAnswer(if (p >= 0.5f) "YES" else "NO", p, mapOf("YES" to p, "NO" to 1f - p))

internal fun routineProbabilities(react: Float, danger: Float, memorize: Float) = mapOf(
    "p_need_react" to yesNoAnswer(react),
    "p_danger" to yesNoAnswer(danger),
    "p_memorize" to yesNoAnswer(memorize),
    "p_sensitive" to yesNoAnswer(0.01f),
    "p_need_cloud" to yesNoAnswer(0.01f),
)
