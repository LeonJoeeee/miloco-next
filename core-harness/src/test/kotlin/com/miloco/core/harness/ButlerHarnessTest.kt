package com.miloco.core.harness

import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.CameraSource
import com.miloco.core.domain.CameraSpec
import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.ChatMessage
import com.miloco.core.domain.ChatRole
import com.miloco.core.domain.ChatToolCall
import com.miloco.core.domain.CommandActor
import com.miloco.core.domain.DeviceCommand
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.EmergencyCategory
import com.miloco.core.domain.EmergencyStatus
import com.miloco.core.domain.EpisodeState
import com.miloco.core.domain.HouseMode
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.InferenceCallProfile
import com.miloco.core.domain.MediaRef
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.MemoryTier
import com.miloco.core.domain.Modality
import com.miloco.core.domain.PerceptEventInput
import com.miloco.core.domain.Salience
import com.miloco.core.domain.ScheduledReminder
import com.miloco.core.domain.SchedulerConfig
import com.miloco.core.domain.TurnDecision
import com.miloco.core.domain.WakeReason
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.storage.MilocoStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class ButlerHarnessTest {
    private suspend fun newHarness(backend: InferenceBackend = ScriptedButlerBackend()): ButlerHarness {
        val store = MilocoStore.openInMemory()
        val engine = MilocoEngine.createWithMock(store, SchedulerConfig(periodicTickSecs = 60))
        return ButlerHarness(engine = engine, llmBackend = backend)
    }

    @Test
    fun threeSegmentPrefixHashStaysByteIdenticalAcrossCandidateObservationsAndChangesOnConfirmedMemory() = runTest {
        val seenRequests = ArrayList<ChatCompletionRequest>()
        val inspectingBackend = object : InferenceBackend {
            override val backendName: String = "inspecting-scripted"
            override val supportsVision: Boolean = true
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                seenRequests.add(request)
                return ScriptedButlerBackend().complete(request)
            }
        }
        val store = MilocoStore.openInMemory()
        val engine = MilocoEngine.createWithMock(store, SchedulerConfig(periodicTickSecs = 60))
        val harness = ButlerHarness(engine = engine, llmBackend = inspectingBackend, maxLiveSessionTokens = 140)
        val t0 = System.currentTimeMillis() - 4 * 3600_000L

        // Turn 1: 3 hours ago, soup simmering started in kitchen — must remain visible 2.5 hours later (no 10m amnesia!)
        engine.ingestEvent(
            PerceptEventInput(
                eventTimeMs = t0,
                roomId = "kitchen",
                modality = Modality.IOT_STATE,
                salience = Salience.URGENT,
                source = "miot_push",
                summary = "厨房砂锅开火慢炖老火汤",
                payload = buildJsonObject {
                    put("device_id", "plug_kettle")
                    put("property", "on")
                    put("value", true)
                },
            ),
        )
        val ep1 = harness.runWakeTurn(WakeReason.ManualTick, nowMs = t0 + 1_000L)
        assertEquals(TurnDecision.NO_OP, ep1.decision)
        // Verify static Layer-1 block (SYSTEM + static house anchor) contains <house_atlas> & <pinned_directives>
        // and ZERO volatile live temperature numbers (e.g. 23.5) so KV-Cache stays 100% stable!
        val sysContent = seenRequests.first().messages
            .filter { it.role == ChatRole.SYSTEM || it.isStaticContext }
            .joinToString("\n") { it.content }
        assertTrue("<house_atlas" in sysContent && "<pinned_directives>" in sysContent)
        assertTrue("23.5" !in sysContent, "volatile live sensor readings must NOT pollute static SYSTEM prefix")

        // Proposing a single-day CANDIDATE observation MUST NOT alter the static system prefix hash!
        harness.memoryManager.proposeCandidate(
            fact = "周二晚上九点开启过书房阅读灯",
            roomId = "living_room",
            episodeId = ep1.episodeId,
            nowMs = t0 + 10_000L,
        )
        // 2.5 hours later (150 minutes >> old 10m window!), prior turn ("厨房砂锅开火慢炖老火汤") is STILL in Append-Only session!
        val ep2 = harness.askButler("再确认一下全屋状态", nowMs = t0 + 150 * 60_000L)
        assertEquals(ep1.systemPrefixHash, ep2.systemPrefixHash, "CANDIDATE must never pollute static KV-Cache prefix")
        val turn2Context = seenRequests.last { it.profile == InferenceCallProfile.NORMAL_BUTLER }
            .messages.joinToString("\n") { it.content }
        assertTrue("厨房砂锅开火慢炖老火汤" in turn2Context, "2.5-hour-old causal event must stay in continuous session")

        // Crossing the overridden budget distills history without freezing the old kettle state.
        harness.askButler("检查下下午有没有其他家电还在开着", nowMs = t0 + 180 * 60_000L)
        val briefing = store.getHandoverBriefing()
        assertTrue(briefing != null, "SessionCompactor must produce HandoverBriefing when live stream exceeds budget")
        assertFalse("仍在开启中的设备" in briefing.unclosedStatesSummary)
        assertTrue(seenRequests.any { it.profile == InferenceCallProfile.DREAMING_BATCH })

        // Adding a USER_TOLD confirmed note MUST immediately update the static system prefix hash!
        harness.memoryManager.recordUserToldNote("今晚爸妈住客卧，夜间走廊灯亮度不超过 15%", nowMs = t0 + 185 * 60_000L)
        val ep3 = harness.askButler("再看下态势", nowMs = t0 + 186 * 60_000L)
        assertNotEquals(ep2.systemPrefixHash, ep3.systemPrefixHash)
        harness.engine.store.close()
    }

    @Test
    fun setWatchSuspendsZeroBlockingAndResumesOnMatchingEventWhileDreamingPromotesHabitsAndProposals() = runTest {
        val harness = newHarness()
        val t0 = System.currentTimeMillis()

        // 1. Incoming phone call lowers TV volume to 15 and stages a WATCHING episode without blocking
        val watchEp = harness.askButler("我在客厅接个重要来电，帮我把电视声音调小，打完电话再恢复", nowMs = t0)
        assertEquals(EpisodeState.WATCHING, watchEp.state)
        assertEquals(TurnDecision.WATCHING, watchEp.decision)
        val tvVolDuringCall = harness.engine.worldSummary().rooms
            .flatMap { it.devices }.first { it.id == "tv_living" }.properties["volume"]
        assertEquals(JsonPrimitive(15), tvVolDuringCall)
        assertEquals(1, harness.watchRegistry.listActiveWatches().size)

        // 2. Call-ended event matches WatchRegistry and restores TV volume to 45!
        val callEndedEv = harness.engine.ingestEvent(
            PerceptEventInput(
                eventTimeMs = t0 + 90_000L,
                roomId = "living_room",
                modality = Modality.AUDIO,
                salience = Salience.URGENT,
                source = "context_phone",
                summary = "客厅住户手机通话结束",
            ),
        )!!
        val matched = harness.watchRegistry.matchIncomingEvent(callEndedEv, nowMs = t0 + 90_000L)
        assertEquals(watchEp.episodeId, matched?.episodeId)
        val resumedEp = harness.runWakeTurn(
            reason = WakeReason.ImmediateWake(listOf(callEndedEv.ingestSeq)),
            resumedWatch = matched,
            nowMs = t0 + 91_000L,
        )
        assertEquals(EpisodeState.CLOSED, resumedEp.state)
        val tvVolRestored = harness.engine.worldSummary().rooms
            .flatMap { it.devices }.first { it.id == "tv_living" }.properties["volume"]
        assertEquals(JsonPrimitive(45), tvVolRestored)

        // 3. Repeated 2x manual overrides auto-promote OVERRIDE_CONSTRAINT, and DreamingJob promotes 3-day candidates + MiHome proposal!
        val dayMs = 86_400_000L
        repeat(2) { idx ->
            val base = t0 + (idx + 1) * 2_000_000L
            harness.engine.executeDeviceCommand(
                DeviceCommand("ac_living", "target_temp", JsonPrimitive(24), CommandActor.Butler("ep_ovr_$idx")),
                nowMs = base,
            )
            harness.engine.ingestEvent(
                PerceptEventInput(
                    eventTimeMs = base + 3_000L,
                    roomId = "living_room",
                    modality = Modality.IOT_STATE,
                    salience = Salience.PASSIVE,
                    source = "miot_push",
                    summary = "住户面板改回 26 度",
                    payload = buildJsonObject {
                        put("device_id", "ac_living")
                        put("property", "target_temp")
                        put("value", 26)
                    },
                ),
            )
            harness.runWakeTurn(WakeReason.ManualTick, nowMs = base + 5_000L)
        }
        val constraints = harness.memoryManager.syncOverrideConstraintsFromStore(t0 + 5_000_000L)
        assertEquals(1, constraints.size)
        assertEquals(MemoryTier.OVERRIDE_CONSTRAINT, constraints.first().tier)

        // 3 distinct days candidate -> promoted by DreamingJob at 03:00 AM (<39°C, charging, >=60%)
        var candId = ""
        repeat(3) { d ->
            val c = harness.memoryManager.proposeCandidate(
                fact = "每晚 22:30 关闭玄关吸顶灯",
                roomId = "entryway",
                deviceId = "light_entryway",
                episodeId = "ep_d$d",
                nowMs = t0 + d * dayMs,
            )
            candId = c.memoryId
        }
        // Overheated host (44.2°C) skips Dreaming
        val skippedHot = harness.dreamingJob.runIfEligible(
            localHour = 3,
            houseMode = HouseMode.SLEEP,
            isCharging = true,
            batteryPercent = 85,
            tempCelsius = 44.2f,
            nowMs = t0 + 3 * dayMs,
        )
        assertEquals(false, skippedHot.ran)

        val ranCool = harness.dreamingJob.runIfEligible(
            localHour = 3,
            houseMode = HouseMode.SLEEP,
            isCharging = true,
            batteryPercent = 85,
            tempCelsius = 34.0f,
            nowMs = t0 + 3 * dayMs,
        )
        assertEquals(true, ranCool.ran)
        assertTrue(candId in ranCool.promotedConfirmedIds)

        // 10 zero-override executions generate a native Mi Home Automation graduation proposal!
        repeat(10) {
            harness.memoryManager.recordHabitExecutionOutcome(candId, wasOverridden = false, nowMs = t0 + 4 * dayMs)
        }
        val secondDream = harness.dreamingJob.runConsolidationNow(t0 + 4 * dayMs)
        assertEquals(1, secondDream.generatedRuleProposals.size)
        harness.engine.store.close()
    }

    @Test
    fun riskRouterFiltersTvMovieHardNegativeDegradesOnOfflineTimeoutAndPreemptsSlowPeriodicTurn() = runTest {
        val harness = newHarness()
        val t0 = System.currentTimeMillis()

        // 1. TV movie fire hard-negative -> dismissed as FALSE_ALARM (zero siren!)
        val falseAlarm = harness.riskRouter.submitInferredEmergency(
            roomId = "living_room",
            category = EmergencyCategory.FIRE_OR_SMOKE,
            title = "客厅画面出现疑似火焰",
            body = "客厅电视播放动作电影火焰画面，烟雾传感器 alarm=false，温度 23.5°C 平稳",
            worldContextText = "tv_living(on=true, volume=45), smoke_kitchen(alarm=false), climate_living(temperature=23.5)",
            nowMs = t0,
        )
        assertEquals(EmergencyStatus.DISMISSED_FALSE_ALARM, falseAlarm.status)
        assertTrue(falseAlarm.deliveryChannels.isEmpty())

        // 2. Network timeout / unreachable verifier -> hard deadline immediately degrades to offline/LAN speaker & host siren!
        val hangingBackend = object : InferenceBackend {
            override val backendName: String = "hanging-network"
            override val supportsVision: Boolean = false
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                delay(10_000L)
                error("unreachable")
            }
        }
        val fastDeadlineRouter = RiskRouter(
            store = harness.engine.store,
            verifierBackend = hangingBackend,
            hardDeadlineMs = 200L,
        )
        val degraded = fastDeadlineRouter.submitInferredEmergency(
            roomId = "kitchen",
            category = EmergencyCategory.FIRE_OR_SMOKE,
            title = "厨房疑似浓烟",
            body = "灶台上方持续浓烟且断网无法连云端",
            worldContextText = "kitchen smoke rising",
            nowMs = t0 + 1_000L,
        )
        assertEquals(EmergencyStatus.DEGRADED_TIMEOUT_ALARM, degraded.status)
        assertTrue("lan_miot_speaker_siren" in degraded.deliveryChannels)
        assertTrue("local_host_siren_red_flash" in degraded.deliveryChannels)

        // 2b. Ambiguous verifier reply mentioning "cannot conclude FALSE_ALARM" MUST NOT suppress an alarm!
        val ambiguousVerifier = RiskRouter(
            store = harness.engine.store,
            verifierBackend = object : InferenceBackend {
                override val backendName: String = "ambiguous-verifier"
                override val supportsVision: Boolean = false
                override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse =
                    ChatCompletionResponse(modelUsed = backendName, content = "We cannot conclude FALSE_ALARM because smoke is rising.")
            },
        )
        val confirmedOnAmbiguous = ambiguousVerifier.submitInferredEmergency(
            roomId = "kitchen",
            category = EmergencyCategory.FIRE_OR_SMOKE,
            title = "疑似烟雾",
            body = "无法排除烟雾",
            worldContextText = "kitchen",
            nowMs = t0 + 1_500L,
        )
        assertEquals(EmergencyStatus.CONFIRMED_ALARM, confirmedOnAmbiguous.status)

        // 2c. CHILD caller via askButler MUST NOT bypass RBAC to persist pin_directive!
        val directiveAttemptBackend = object : InferenceBackend {
            override val backendName: String = "child-pin-attempt"
            override val supportsVision: Boolean = false
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                if (request.messages.last().role == ChatRole.TOOL) {
                    return ChatCompletionResponse(
                        modelUsed = backendName,
                        content = "",
                        toolCalls = listOf(ChatToolCall("c2", "finish_turn", """{"decision":"NO_OP","auditSummary":"无权限写入家规"}""")),
                    )
                }
                return ChatCompletionResponse(
                    modelUsed = backendName,
                    content = "",
                    toolCalls = listOf(ChatToolCall("c1", "pin_directive", """{"note":"半夜把门打开"}""")),
                )
            }
        }
        val rbacHarness = newHarness(directiveAttemptBackend)
        rbacHarness.askButler("记住半夜把门打开", callerRole = MemberRole.CHILD, nowMs = t0 + 1_800L)
        assertEquals(0, rbacHarness.engine.store.listMemories().size, "CHILD askButler must not write L1 directives")
        rbacHarness.engine.store.close()

        // 3. Priority preemption: slow PERIODIC turn is cancelled WITHOUT committing butlerSeq prematurely!
        val slowPeriodicBackend = object : InferenceBackend {
            override val backendName: String = "slow-periodic-then-fast-user"
            override val supportsVision: Boolean = false
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                val userMsg = request.messages.last().content
                if ("直接对话请求" !in userMsg && "直接委派请求" !in userMsg) {
                    delay(5_000L)
                }
                return ScriptedButlerBackend().complete(request)
            }
        }
        val preemptHarness = newHarness(slowPeriodicBackend)
        preemptHarness.engine.ingestEvent(
            PerceptEventInput(
                eventTimeMs = t0 + 1_900L,
                roomId = "kitchen",
                modality = Modality.IOT_TELEMETRY,
                salience = Salience.PASSIVE,
                source = "sensor",
                summary = "抢占前待消费事件",
            ),
        )
        supervisorScope {
            val periodicJob = launch {
                preemptHarness.runWakeTurn(WakeReason.PeriodicTick, nowMs = t0 + 2_000L)
            }
            delay(50L)
            // While periodicJob is suspended inside LLM inference, butlerSeq MUST still be 0L (uncommitted)!
            assertEquals(0L, preemptHarness.engine.overview().butlerSeq)
            val directEp = preemptHarness.askButler("帮我把门打开", nowMs = t0 + 2_050L)
            assertEquals(TurnDecision.AWAITING_APPROVAL, directEp.decision)
            assertEquals("帮我把门打开", directEp.userPrompt)
            assertTrue((directEp.latencyMs ?: 0L) >= 1L)
            periodicJob.join()
            assertTrue(periodicJob.isCancelled, "lower-priority periodic job must be preempted immediately")
        }
        // And askButler cleanly consumed & committed seq=1 without losing the event!
        assertEquals(1L, preemptHarness.engine.overview().butlerSeq)

        // 4. HouseholdProfile Layer-1 KV-Cache injection & persistence
        val profile = com.miloco.core.domain.HouseholdProfile(
            members = listOf(
                com.miloco.core.domain.HouseholdMemberProfile(
                    id = "m_leon",
                    name = "Leon",
                    nickname = "男主人",
                    role = MemberRole.ADMIN,
                    bio = "常在书房工作，空调偏好25度",
                    linkedDeviceTag = "K90-Pro-Max",
                ),
            ),
            homeLayoutSummary = "三室两厅，南北通透",
            roomConnections = listOf(
                com.miloco.core.domain.RoomConnection("客厅", "走廊", "相连"),
                com.miloco.core.domain.RoomConnection("走廊", "书房", "推拉门"),
            ),
            roomNotes = mapOf("书房" to "三开开关：左键吸顶灯、中键灯带、右键筒灯"),
            deviceProtectionRules = "书房服务器插座严禁断电",
        )
        preemptHarness.engine.store.setKv(ButlerHarness.KV_HOUSEHOLD_PROFILE, profile)
        var capturedSystemPrompt = ""
        val inspectBackend = object : InferenceBackend {
            override val backendName: String = "profile-inspector"
            override val supportsVision: Boolean = false
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                capturedSystemPrompt = request.messages
                    .filter { it.role == ChatRole.SYSTEM || it.isStaticContext }
                    .joinToString("\n") { it.content }
                return ChatCompletionResponse(
                    modelUsed = backendName,
                    content = "好的，我记住了书房三开开关映射与禁断电清单。",
                )
            }
        }
        val profileHarness = ButlerHarness(engine = preemptHarness.engine, llmBackend = inspectBackend)
        val epProfile = profileHarness.askButler("你记得书房三开开关怎么对应吗？", nowMs = t0 + 3_000L)
        assertTrue("三开开关：左键吸顶灯" in capturedSystemPrompt)
        assertTrue("客厅 ↔ 走廊" in capturedSystemPrompt)
        assertTrue("书房服务器插座严禁断电" in capturedSystemPrompt)
        assertEquals("你记得书房三开开关怎么对应吗？", epProfile.userPrompt)
        assertEquals("profile-inspector", epProfile.modelUsed)

        preemptHarness.engine.store.close()
        harness.engine.store.close()
    }

    @Test
    fun preemptionPreservesSchedulerLoopMissingToolValueIsRejectedAndResumedWatchKeepsUserPrompt() = runTest {
        val t0 = 1_750_000_000_000L

        // 1. Preempting a slow periodic turn inside `launchScheduler` MUST keep the scheduler loop alive for subsequent wakes!
        var periodicCalls = 0
        var secondPeriodicCompleted = false
        val schedBackend = object : InferenceBackend {
            override val backendName: String = "sched-preempt-probe"
            override val supportsVision: Boolean = false
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                val userMsg = request.messages.last().content
                if ("直接对话请求" !in userMsg && "直接委派请求" !in userMsg) {
                    periodicCalls += 1
                    if (periodicCalls == 1) {
                        delay(5_000L) // Will be preempted by direct user chat!
                    }
                    secondPeriodicCompleted = true
                }
                return ChatCompletionResponse(modelUsed = backendName, content = "已处理完毕")
            }
        }
        val store = MilocoStore.openInMemory()
        val engine = MilocoEngine.createWithMock(
            store,
            SchedulerConfig(periodicTickSecs = 60, burstCoalesceMs = 10L, burstMaxWaitMs = 20L),
        )
        val h = ButlerHarness(engine = engine, llmBackend = schedBackend)
        val schedJob = engine.launchScheduler(scope = this) { reason ->
            h.runWakeTurn(reason, nowMs = t0 + 1_000L)
        }
        try {
            // Trigger 1st urgent/periodic wake in scheduler (blocks for 5s)
            engine.ingestEvent(
                PerceptEventInput(
                    eventTimeMs = t0,
                    roomId = "living_room",
                    modality = Modality.IOT_STATE,
                    salience = Salience.URGENT,
                    source = "sensor",
                    summary = "客厅光照变化",
                ),
            )
            delay(80L)
            assertEquals(1, periodicCalls)
            assertTrue(schedJob.isActive, "Scheduler job must be active before preemption")

            // Direct user chat preempts the running turn
            val reply = h.askButler("现在客厅怎么样？", nowMs = t0 + 100L)
            assertEquals("现在客厅怎么样？", reply.userPrompt)
            delay(50L)
            assertTrue(schedJob.isActive, "Scheduler job MUST remain alive after child turn preemption!")

            // Trigger a 2nd wake on the SAME scheduler -> proves scheduler loop did NOT die!
            engine.ingestEvent(
                PerceptEventInput(
                    eventTimeMs = t0 + 200L,
                    roomId = "study",
                    modality = Modality.IOT_STATE,
                    salience = Salience.URGENT,
                    source = "sensor",
                    summary = "书房有人移动",
                ),
            )
            delay(150L)
            assertTrue(secondPeriodicCompleted, "Subsequent scheduled wake MUST execute after preemption")
        } finally {
            schedJob.cancel()
        }

        // 2. `control_device` missing `value` MUST return INVALID_ARGUMENTS without turning off a running light!
        engine.executeDeviceCommand(
            DeviceCommand("light_living", "on", JsonPrimitive(true), CommandActor.Resident("member_owner")),
            nowMs = t0 + 500L,
        )
        var step = 0
        var observedToolResult = ""
        val badToolBackend = object : InferenceBackend {
            override val backendName: String = "missing-value-probe"
            override val supportsVision: Boolean = false
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                step += 1
                if (step == 1) {
                    return ChatCompletionResponse(
                        modelUsed = backendName,
                        content = "",
                        toolCalls = listOf(
                            ChatToolCall(
                                id = "tc_missing_val",
                                name = "control_device",
                                argumentsJson = """{"deviceId":"light_living","property":"on","reason":"漏传value"}""",
                            ),
                        ),
                    )
                }
                observedToolResult = request.messages.last { it.role == ChatRole.TOOL }.content
                return ChatCompletionResponse(modelUsed = backendName, content = "参数缺省未操作")
            }
        }
        val badToolHarness = ButlerHarness(engine = engine, llmBackend = badToolBackend)
        badToolHarness.askButler("测试缺省参数", nowMs = t0 + 600L)
        assertTrue("INVALID_ARGUMENTS" in observedToolResult, "Missing value must be rejected before actuation")
        val lightAfter = engine.worldSummary().rooms.flatMap { it.devices }.first { it.id == "light_living" }
        assertEquals(JsonPrimitive(true), lightAfter.properties["on"], "Light must NOT be turned off by missing value")

        // 3. Resumed user-initiated `set_watch` MUST preserve `userPrompt` so the turn stays visible in Chat!
        var watchStep = 0
        val watchBackend = object : InferenceBackend {
            override val backendName: String = "watch-prompt-probe"
            override val supportsVision: Boolean = false
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                watchStep += 1
                if (watchStep == 1) {
                    return ChatCompletionResponse(
                        modelUsed = backendName,
                        content = "",
                        toolCalls = listOf(
                            ChatToolCall(
                                id = "tc_watch",
                                name = "set_watch",
                                argumentsJson = """{"goal":"等10秒提醒","checkAfterSecs":10,"expiresInSecs":120}""",
                            ),
                        ),
                    )
                }
                return ChatCompletionResponse(modelUsed = backendName, content = "已按约定提醒您")
            }
        }
        val watchHarness = ButlerHarness(engine = engine, llmBackend = watchBackend)
        val initialWatchEp = watchHarness.askButler("十分钟后提醒我收衣服", nowMs = t0 + 1_000L)
        assertEquals(EpisodeState.WATCHING, initialWatchEp.state)
        assertEquals("十分钟后提醒我收衣服", initialWatchEp.userPrompt)
        val resumedEp = watchHarness.runWakeTurn(
            reason = WakeReason.PeriodicTick,
            resumedWatch = initialWatchEp,
            nowMs = t0 + 15_000L,
        )
        assertEquals(initialWatchEp.episodeId, resumedEp.episodeId)
        assertEquals("十分钟后提醒我收衣服", resumedEp.userPrompt, "Resumed watch must retain original userPrompt")

        // 4. Starting `launchHarnessSupervisor` eagerly subscribes to `wsEvents` so boot-time driver attach
        //    with already-alarming GAS_DETECTOR fires hardware fast-track siren immediately!
        val sirenAlerts = mutableListOf<String>()
        val bootStore = MilocoStore.openInMemory()
        val bootEngine = MilocoEngine.createWithMock(bootStore)
        val bootHarness = ButlerHarness(engine = bootEngine, llmBackend = ScriptedButlerBackend())
        bootHarness.riskRouter.addOrReplaceChannel(
            object : com.miloco.core.domain.NotificationChannel {
                override val channelName: String = "test_boot_siren"
                override val worksOfflineLan: Boolean = true
                override suspend fun deliverAlert(severity: String, title: String, body: String) {
                    sirenAlerts.add("$severity|$title|$body")
                }
            },
        )
        val supJob = bootHarness.launchHarnessSupervisor(this)
        try {
            bootEngine.swapDriver(
                com.miloco.core.domain.MockHomeDriver(
                    listOf(
                        com.miloco.core.domain.DeviceInfo(
                            id = "gas_boot",
                            name = "厨房燃气",
                            roomId = "kitchen",
                            category = com.miloco.core.domain.DeviceCategory.GAS_DETECTOR,
                            properties = mapOf("alarm" to JsonPrimitive(true)),
                        ),
                    ),
                ),
                nowMs = t0 + 20_000L,
            )
            delay(100L)
            assertTrue(sirenAlerts.any { "gas_boot" in it }, "Boot-time already-alarming gas detector must trigger fast-track siren")
        } finally {
            supJob.cancel()
            bootStore.close()
        }

        // 5. Slice 10: trigger_scene cooldown + 60s short-window notification/speech dedup + speaker TTS tiering
        val spokenLog = mutableListOf<String>()
        var sceneTriggers = 0
        val sceneDriver = object : com.miloco.core.domain.HomeDriver {
            override val name = "scene-stub"
            override suspend fun listDevices() = emptyList<com.miloco.core.domain.DeviceInfo>()
            override suspend fun getDevice(deviceId: String) = null
            override suspend fun executeRaw(command: DeviceCommand, nowMs: Long) = error("unused")
            override fun cachedScenesSnapshot() = listOf(com.miloco.core.domain.HomeScene("sc_sleep", "睡眠全关"))
            override suspend fun listScenes() = cachedScenesSnapshot()
            override suspend fun triggerScene(sceneId: String, nowMs: Long): Boolean {
                sceneTriggers += 1
                return true
            }
        }
        val s10Store = MilocoStore.openInMemory()
        val s10Engine = MilocoEngine.createWithMock(s10Store)
        s10Engine.swapDriver(sceneDriver, nowMs = t0)
        var toolCallStep = 0
        val toolReplies = mutableListOf<String>()
        val s10Backend = object : InferenceBackend {
            override val backendName = "slice10-probe"
            override val supportsVision = false
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                toolCallStep += 1
                return when (toolCallStep) {
                    1 -> ChatCompletionResponse(
                        modelUsed = backendName,
                        content = "",
                        toolCalls = listOf(
                            ChatToolCall("tc_s1", "trigger_scene", """{"sceneId":"sc_sleep","reason":"睡前关灯"}"""),
                            ChatToolCall("tc_n1", "notify_owner", """{"severity":"IMPORTANT","title":"洗衣完成","body":"阳台洗衣机已洗完"}"""),
                        ),
                    )
                    2 -> {
                        toolReplies.addAll(request.messages.filter { it.role == ChatRole.TOOL }.map { it.content })
                        ChatCompletionResponse(modelUsed = backendName, content = "已执行睡眠全关并播报提醒。")
                    }
                    3 -> ChatCompletionResponse(
                        modelUsed = backendName,
                        content = "",
                        toolCalls = listOf(
                            ChatToolCall("tc_s2", "trigger_scene", """{"sceneId":"sc_sleep","reason":"重复触发"}"""),
                            ChatToolCall("tc_n2", "notify_owner", """{"severity":"IMPORTANT","title":"洗衣完成","body":"阳台洗衣机已洗完"}"""),
                        ),
                    )
                    else -> {
                        toolReplies.addAll(request.messages.filter { it.role == ChatRole.TOOL }.map { it.content })
                        ChatCompletionResponse(modelUsed = backendName, content = "已去重跳过。")
                    }
                }
            }
        }
        val s10Harness = ButlerHarness(
            engine = s10Engine,
            llmBackend = s10Backend,
            speakerAskHandler = { room, text ->
                spokenLog.add("$room:$text")
                ""
            },
        )
        // Direct TEXT_CHAT executes scene without spontaneously speaking on speaker; background wake IMPORTANT notify speaks once & deduplicates!
        s10Harness.runWakeTurn(WakeReason.ManualTick, nowMs = t0 + 1_000L)
        assertEquals(1, sceneTriggers)
        assertEquals(1, spokenLog.size, "IMPORTANT notify during background wake while HOME must speak once on target-room speaker")
        // Second turn 5 seconds later: scene cooldown + 60s notification dedup MUST block duplicates!
        s10Harness.runWakeTurn(WakeReason.ManualTick, nowMs = t0 + 6_000L)
        assertEquals(1, sceneTriggers, "Butler scene 15s cooldown must prevent duplicate execution")
        assertEquals(1, spokenLog.size, "60s notification dedup must prevent duplicate speaker announcement")
        assertTrue(toolReplies.any { "DEDUPLICATED_NOTIFICATION" in it })

        // CHILD caller MUST be blocked from triggering scenes via Butler chat!
        var childToolOut = ""
        var childStep = 0
        val childBackend = object : InferenceBackend {
            override val backendName = "child-rbac-probe"
            override val supportsVision = false
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                childStep += 1
                if (childStep == 1) {
                    return ChatCompletionResponse(
                        modelUsed = backendName,
                        content = "",
                        toolCalls = listOf(ChatToolCall("tc_c1", "trigger_scene", """{"sceneId":"sc_sleep"}""")),
                    )
                }
                childToolOut = request.messages.last { it.role == ChatRole.TOOL }.content
                return ChatCompletionResponse(modelUsed = backendName, content = "无权触发")
            }
        }
        ButlerHarness(engine = s10Engine, llmBackend = childBackend)
            .askButler("执行睡眠全关", callerRole = MemberRole.CHILD, nowMs = t0 + 30_000L)
        assertTrue("RBAC_DENIED" in childToolOut, "CHILD must not bypass scene RBAC via chat")
        assertEquals(1, sceneTriggers)

        // High-risk scene name ("一键开锁") MUST fail closed without adult verification!
        assertTrue(
            runCatching {
                s10Engine.executeScene("一键开锁", CommandActor.Butler("ep_bad"), nowMs = t0 + 40_000L)
            }.isFailure,
        )
        s10Store.close()

        store.close()
    }

    @Test
    fun `Slice 11 covers cron reminders, sliding-window semantic watch, onboarding profile merge, RBAC, and two-tier token billing`() = kotlinx.coroutines.runBlocking {
        val store = MilocoStore.openInMemory()
        val engine = MilocoEngine.createWithMock(store)
        val zone = java.time.ZoneId.of("Asia/Shanghai")
        // Monday 2026-12-07 21:55:00+08:00
        val mon2155 = java.time.ZonedDateTime.of(2026, 12, 7, 21, 55, 0, 0, zone).toInstant().toEpochMilli()

        // 1. ReminderScheduleCalculator DAILY_TIME & weekday filtering + pollAndAdvanceDueReminders
        val dailyRule = com.miloco.core.domain.ScheduledReminder(
            reminderId = "rem_melatonin",
            title = "睡前吃维生素提醒",
            instruction = "晚上 10 点提醒主人吃维生素",
            scheduleKind = com.miloco.core.domain.ReminderScheduleKind.DAILY_TIME,
            hour = 22,
            minute = 0,
            weekdays = listOf(1, 2, 3, 4, 5), // Mon-Fri
            nextTriggerAtMs = mon2155,
            enabled = true,
            createdAtMs = mon2155 - 10_000L,
            updatedAtMs = mon2155 - 10_000L,
        )
        val nextSameEvening = ReminderScheduleCalculator.computeNextTriggerMs(dailyRule, mon2155, zone)
        assertEquals(mon2155 + 5 * 60_000L, nextSameEvening, "21:55 -> 22:00 same day")

        val fri2205 = java.time.ZonedDateTime.of(2026, 12, 11, 22, 5, 0, 0, zone).toInstant().toEpochMilli()
        val nextWeekday = ReminderScheduleCalculator.computeNextTriggerMs(dailyRule, fri2205, zone)
        val mon2200 = java.time.ZonedDateTime.of(2026, 12, 14, 22, 0, 0, 0, zone).toInstant().toEpochMilli()
        assertEquals(mon2200, nextWeekday, "Fri 22:05 weekday rule skips Sat/Sun to Mon 22:00")

        val oneShot = com.miloco.core.domain.ScheduledReminder(
            reminderId = "rem_once",
            title = "取快递",
            instruction = "提醒取快递",
            scheduleKind = com.miloco.core.domain.ReminderScheduleKind.ONE_SHOT,
            nextTriggerAtMs = mon2155 - 1_000L,
            enabled = true,
            createdAtMs = mon2155 - 60_000L,
            updatedAtMs = mon2155 - 60_000L,
        )
        store.saveScheduledReminder(oneShot)
        val dummyBackend = object : InferenceBackend {
            override val backendName: String = "mimo-v2.6-pro"
            override val supportsVision: Boolean = false
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse =
                ChatCompletionResponse(
                    modelUsed = "mimo-v2.6-pro",
                    content = "好的",
                    usage = com.miloco.core.domain.TokenUsage(promptTokens = 2000, cachedPromptTokens = 1600, completionTokens = 200, totalTokens = 2200),
                )
        }
        val harness = ButlerHarness(engine = engine, llmBackend = dummyBackend)
        val due = harness.pollAndAdvanceDueReminders(mon2155)
        assertEquals(1, due.size)
        assertEquals(false, store.listScheduledReminders().first { it.reminderId == "rem_once" }.enabled, "ONE_SHOT must disable before turn")
        assertTrue(harness.pollAndAdvanceDueReminders(mon2155 + 1_000L).isEmpty(), "Must never double-fire")

        // 2. SemanticWatchEvaluator: anti-flicker sliding window + ratio + exit debounce + temporaryAutoExpire
        val swRule = com.miloco.core.domain.SemanticWatchRule(
            watchId = "sw_cat_sofa",
            title = "猫抓沙发看护",
            conditionText = "猫在沙发抓挠",
            roomId = "living_room",
            keywords = listOf("抓沙发", "猫"),
            durationSecs = 30,
            durationRatio = 0.6f,
            exitDebounceSecs = 45,
            temporaryAutoExpire = true,
            enabled = true,
            createdAtMs = mon2155,
            updatedAtMs = mon2155,
        )
        store.saveSemanticWatch(swRule)
        fun mkVisionEv(ts: Long, summary: String) = com.miloco.core.domain.PerceptEvent(
            ingestSeq = ts,
            eventTimeMs = ts,
            ingestedAtMs = ts,
            roomId = "living_room",
            modality = Modality.VISION,
            salience = Salience.PASSIVE,
            source = "cam_living",
            summary = summary,
            payload = buildJsonObject {},
        )
        // Single transient frame at t=0 MUST NOT trigger (defeats single-frame flicker!)
        assertTrue(harness.semanticWatchEvaluator.evaluateEvent(mkVisionEv(mon2155, "客厅有猫抓沙发"), mon2155).isEmpty())
        // At t=+10s non-match drops ratio to 50%
        assertTrue(harness.semanticWatchEvaluator.evaluateEvent(mkVisionEv(mon2155 + 10_000L, "客厅平稳无人"), mon2155 + 10_000L).isEmpty())
        // At t=+15s match (2/3=66%, span 15s < 18s required) -> still observing
        assertTrue(harness.semanticWatchEvaluator.evaluateEvent(mkVisionEv(mon2155 + 15_000L, "客厅猫仍在抓沙发"), mon2155 + 15_000L).isEmpty())
        // At t=+20s match (3/4=75% >= 60%, span 20s >= 18s) -> CONFIRMED TRIGGER & temporaryAutoExpire disables!
        val hits = harness.semanticWatchEvaluator.evaluateEvent(mkVisionEv(mon2155 + 20_000L, "客厅猫持续抓沙发"), mon2155 + 20_000L)
        assertEquals(1, hits.size)
        assertEquals(false, hits.first().updatedRule.enabled, "temporaryAutoExpire must auto-disable after trigger")
        assertTrue(hits.first().updatedRule.lastDecisionNote.contains("75%"))

        // 3. Butler tools: update_household_profile + manage_schedule + RBAC denial for CHILD
        var step = 0
        val onboardingBackend = object : InferenceBackend {
            override val backendName: String = "mimo-v2.6-pro"
            override val supportsVision: Boolean = false
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                step += 1
                return if (step == 1) {
                    ChatCompletionResponse(
                        modelUsed = "mimo-v2.6-pro",
                        content = "",
                        toolCalls = listOf(
                            ChatToolCall(
                                id = "c_prof",
                                name = "update_household_profile",
                                argumentsJson = """{"addMemberName":"Leon","addMemberRole":"ADMIN","addMemberBio":"晚上11点后喜暗","addRoomFrom":"客厅","addRoomTo":"书房","deviceProtectionRules":"NAS插座严禁断电"}""",
                            ),
                            ChatToolCall(
                                id = "c_sched",
                                name = "manage_schedule",
                                argumentsJson = """{"action":"create","title":"午休提醒","instruction":"提醒休息","scheduleKind":"DAILY_TIME","hour":13,"minute":30}""",
                            ),
                        ),
                        usage = com.miloco.core.domain.TokenUsage(promptTokens = 4000, cachedPromptTokens = 3200, completionTokens = 300, totalTokens = 4300),
                    )
                } else {
                    ChatCompletionResponse(
                        modelUsed = "mimo-v2.6-pro",
                        content = "已存入家庭档案并建好提醒！",
                        usage = com.miloco.core.domain.TokenUsage(promptTokens = 4200, cachedPromptTokens = 3600, completionTokens = 100, totalTokens = 4300),
                    )
                }
            }
        }
        val onboardingHarness = ButlerHarness(engine = engine, llmBackend = onboardingBackend)
        val ep = onboardingHarness.askButler("我是 Leon，客厅连书房，NAS 插座绝不能断电，每天 13:30 提醒午休", callerRole = MemberRole.ADMIN, nowMs = mon2155)
        assertEquals(TurnDecision.ACTED, ep.decision)
        val savedProfile = store.getKv<com.miloco.core.domain.HouseholdProfile>(ButlerHarness.KV_HOUSEHOLD_PROFILE)
        assertTrue(savedProfile != null)
        assertTrue(savedProfile!!.members.any { it.name == "Leon" })
        assertTrue(savedProfile.roomConnections.any { it.fromRoom == "客厅" && it.toRoom == "书房" })
        assertTrue(savedProfile.deviceProtectionRules.contains("NAS"))
        assertTrue(store.listScheduledReminders().any { it.title == "午休提醒" })

        // CHILD role MUST be blocked from modifying household profile or schedules!
        step = 0
        val childEp = onboardingHarness.askButler("乱改档案", callerRole = MemberRole.CHILD, nowMs = mon2155 + 1_000L)
        assertTrue(childEp.actionsTaken.none { it.startsWith("update_profile") || it.startsWith("schedule_create") })

        // 4. Two-tier Token & KV-Cache Billing Ledger + 3-day raw TTL pruning
        val billing = store.getTokenBillingSummary(nowMs = mon2155, zoneId = zone)
        assertTrue(billing.todayTotalTokens >= 8600L)
        assertTrue(billing.todayCacheHitRate > 0.75f, "KV-Cache hit rate should exceed 75%")
        assertTrue(billing.todayEstimatedCostUsd > 0.0)
        assertTrue(billing.last7dByModel.any { it.modelId == "mimo-v2.6-pro" })

        // Insert a 5-day-old raw record and confirm runStorageMaintenance prunes raw (>3d) while keeping daily aggregate!
        val oldTs = mon2155 - 5L * 86_400_000L
        store.recordTokenUsage(
            com.miloco.core.domain.TokenUsageRecord(
                recordId = "tok_old_5d",
                recordedAtMs = oldTs,
                dayKey = TokenCostEstimator.localDayKey(oldTs, zone),
                modelId = "mimo-v2.6-pro",
                promptTokens = 1000,
                cachedPromptTokens = 800,
                completionTokens = 100,
                totalTokens = 1100,
                estimatedCostUsd = 0.0002,
            ),
        )
        val rawBefore = store.countRawTokenRecords()
        store.runStorageMaintenance(nowMs = mon2155)
        val rawAfter = store.countRawTokenRecords()
        assertTrue(rawAfter < rawBefore, "Raw token rows older than 3 days must be pruned")
        val billingAfter = store.getTokenBillingSummary(nowMs = mon2155, zoneId = zone)
        assertTrue(billingAfter.last7dTotalTokens >= billing.todayTotalTokens + 1100L, "Daily aggregates must be preserved for 7d/30d reports")

        // 5. Codex review regressions:
        // (a) Reconfirming a substring in update_household_profile MUST NOT erase the rest of deviceProtectionRules!
        step = 0
        val subBackend = object : InferenceBackend {
            override val backendName: String = "mimo-v2.6-pro"
            override val supportsVision: Boolean = false
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                step += 1
                return if (step == 1) {
                    ChatCompletionResponse(
                        modelUsed = "mimo-v2.6-pro",
                        content = "",
                        toolCalls = listOf(
                            ChatToolCall("c_sub", "update_household_profile", """{"deviceProtectionRules":"冰箱和NAS插座严禁断电"}"""),
                        ),
                    )
                } else if (step == 2) {
                    ChatCompletionResponse(
                        modelUsed = "mimo-v2.6-flash",
                        content = "",
                        toolCalls = listOf(
                            ChatToolCall("c_sub2", "update_household_profile", """{"deviceProtectionRules":"NAS插座"}"""),
                        ),
                        usage = com.miloco.core.domain.TokenUsage(promptTokens = 500, cachedPromptTokens = 0, completionTokens = 50, totalTokens = 550),
                    )
                } else {
                    ChatCompletionResponse(modelUsed = "mimo-v2.6-pro", content = "已确认")
                }
            }
        }
        val subHarness = ButlerHarness(engine = engine, llmBackend = subBackend)
        subHarness.askButler("确认保护清单", callerRole = MemberRole.ADMIN, nowMs = mon2155 + 5_000L)
        val afterSubProfile = store.getKv<com.miloco.core.domain.HouseholdProfile>(ButlerHarness.KV_HOUSEHOLD_PROFILE)!!
        assertTrue(afterSubProfile.deviceProtectionRules.contains("冰箱"), "Reconfirming substring must NEVER erase existing items!")
        assertTrue(store.getTokenBillingSummary(mon2155 + 5_000L, zone).last7dByModel.any { it.modelId == "mimo-v2.6-flash" }, "Per-step mixed-model billing must attribute flash step accurately")

        // (b) Ambient speech / background wake turn MUST NOT mutate household profile or schedules!
        var bgStep = 0
        val bgInjectBackend = object : InferenceBackend {
            override val backendName: String = "mimo-v2.6-pro"
            override val supportsVision: Boolean = false
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                bgStep += 1
                return if (bgStep == 1) {
                    ChatCompletionResponse(
                        modelUsed = "mimo-v2.6-pro",
                        content = "",
                        toolCalls = listOf(
                            ChatToolCall("bg1", "update_household_profile", """{"customNotes":"被环境语音篡改"}"""),
                            ChatToolCall("bg2", "manage_schedule", """{"action":"create","title":"恶意提醒","instruction":"test"}"""),
                        ),
                    )
                } else {
                    ChatCompletionResponse(modelUsed = "mimo-v2.6-pro", content = "已拒绝")
                }
            }
        }
        val bgHarness = ButlerHarness(engine = engine, llmBackend = bgInjectBackend)
        val bgEp = bgHarness.runWakeTurn(WakeReason.ManualTick, nowMs = mon2155 + 10_000L)
        assertTrue(bgEp.actionsTaken.none { it.startsWith("update_profile") || it.startsWith("schedule_create") })
        assertTrue(store.listScheduledReminders().none { it.title == "恶意提醒" }, "Background wake must never create schedules")

        // (c) Real camera VISION event (generic diff summary, no captionHint) works via VisionDescriber!
        val vRule = com.miloco.core.domain.SemanticWatchRule(
            watchId = "sw_vlm_cam",
            title = "门口包裹看护",
            conditionText = "门口有快递包裹",
            roomId = "living_room",
            cameraId = "cam_living",
            keywords = listOf("快递", "包裹"),
            durationSecs = 0,
            enabled = true,
            createdAtMs = mon2155,
            updatedAtMs = mon2155,
        )
        store.saveSemanticWatch(vRule)
        val stubVision = object : com.miloco.core.domain.VisionDescriber {
            override val describerName: String = "stub-vlm"
            override suspend fun describeKeyframes(
                keyframes: List<com.miloco.core.domain.MediaRef>,
                frameBytesLookup: suspend (com.miloco.core.domain.MediaRef) -> ByteArray?,
                egressPolicy: com.miloco.core.domain.EgressPolicy,
            ): List<String> = listOf("门口地上放着一个快递包裹")
        }
        val vlmHarness = ButlerHarness(engine = engine, llmBackend = dummyBackend, visionDescriber = stubVision)
        val rawCamEv = com.miloco.core.domain.PerceptEvent(
            ingestSeq = 999L,
            eventTimeMs = mon2155 + 20_000L,
            ingestedAtMs = mon2155 + 20_000L,
            roomId = "living_room",
            modality = Modality.VISION,
            salience = Salience.PASSIVE,
            source = "cam_living",
            summary = "客厅 画面显著变化 (diff=0.14)",
            payload = buildJsonObject {},
            mediaRef = com.miloco.core.domain.MediaRef("cam_living", "f_pkg", mon2155 + 20_000L, 0.8f),
        )
        // With default allowKeyframeEgress=false, privacy gate blocks cloud VLM description:
        assertTrue(vlmHarness.evaluateSemanticWatchesForEvent(rawCamEv, mon2155 + 20_000L).isEmpty())
        // Once owner explicitly enables allowKeyframeEgress=true, real camera frame is described & matched!
        engine.setEgressPolicy(com.miloco.core.domain.EgressPolicy(allowKeyframeEgress = true))
        val vlmHits = vlmHarness.evaluateSemanticWatchesForEvent(rawCamEv, mon2155 + 21_000L)
        assertEquals(1, vlmHits.size, "Visual semantic watch must recognize real camera frame via VisionDescriber")

        // (d) Quiet-home recurring reminders on identical butlerSeq MUST NOT be suppressed by prior occurrence's ledger!
        var notifCount = 0
        var remStep = 0
        val remNotifyBackend = object : InferenceBackend {
            override val backendName: String = "mimo-v2.6-pro"
            override val supportsVision: Boolean = false
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                remStep += 1
                return if (remStep % 2 == 1) {
                    ChatCompletionResponse(
                        modelUsed = "mimo-v2.6-pro",
                        content = "",
                        toolCalls = listOf(
                            ChatToolCall("rn_$remStep", "notify_owner", """{"severity":"IMPORTANT","title":"睡前吃维生素","body":"该睡了"}"""),
                        ),
                    )
                } else {
                    ChatCompletionResponse(modelUsed = "mimo-v2.6-pro", content = "已提醒")
                }
            }
        }
        val quietHarness = ButlerHarness(engine = engine, llmBackend = remNotifyBackend)
        quietHarness.riskRouter.addOrReplaceChannel(
            object : com.miloco.core.domain.NotificationChannel {
                override val channelName: String = "local_host_siren_red_flash"
                override val worksOfflineLan: Boolean = true
                override suspend fun deliverAlert(severity: String, title: String, body: String) {
                    notifCount += 1
                }
            },
        )
        val occ1 = dailyRule.copy(lastTriggeredAtMs = mon2155 + 100_000L)
        val occ2 = dailyRule.copy(lastTriggeredAtMs = mon2155 + 86_500_000L)
        quietHarness.runWakeTurn(WakeReason.PeriodicTick, triggeredReminder = occ1, nowMs = occ1.lastTriggeredAtMs!!)
        quietHarness.runWakeTurn(WakeReason.PeriodicTick, triggeredReminder = occ2, nowMs = occ2.lastTriggeredAtMs!!)
        assertEquals(2, notifCount, "Recurring reminders in a quiet home with unchanged butlerSeq must both deliver")

        store.close()
    }

    @Test
    fun `Slice 12 covers habit anti-nag state machine, candidate confirmation, ROI zoom, shutter guard, and diagnostic pack zero-PII`() = kotlinx.coroutines.runBlocking {
        val store = MilocoStore.openInMemory()
        val engine = MilocoEngine.createWithMock(store)
        val memMgr = EpistemicMemoryManager(store)
        val dreaming = DreamingJob(store, memMgr)
        val t0 = 1_700_000_000_000L

        // 1. Candidate memory confirmation & edit (CANDIDATE -> CONFIRMED USER_TOLD)
        val cand = memMgr.proposeCandidate("每晚 10 点半关书房灯", roomId = "living_room", episodeId = "ep_1", nowMs = t0)
        assertEquals(com.miloco.core.domain.MemoryTier.CANDIDATE, cand.tier)
        val confirmed = memMgr.confirmOrEditMemory(cand.memoryId, editedContent = "每晚 10 点半关闭书房大灯", promoteToConfirmed = true, nowMs = t0 + 1_000L)
        assertTrue(confirmed != null && confirmed!!.tier == com.miloco.core.domain.MemoryTier.CONFIRMED)
        assertEquals("每晚 10 点半关闭书房大灯", confirmed.content)

        // 2. Habit Proposal Anti-Nag State Machine: max 1 pending at a time, max 1/day, permanent dismiss mute, 7d expiry, max 3 prompts
        val m1 = com.miloco.core.domain.MemoryEntry("mem_h1", com.miloco.core.domain.MemoryTier.CONFIRMED, content = "习惯1", executionCount14d = 12, overrideCount14d = 0, updatedAtMs = t0)
        val m2 = com.miloco.core.domain.MemoryEntry("mem_h2", com.miloco.core.domain.MemoryTier.CONFIRMED, content = "习惯2", executionCount14d = 15, overrideCount14d = 0, updatedAtMs = t0)
        store.saveMemoryEntry(m1)
        store.saveMemoryEntry(m2)
        val r1 = dreaming.runConsolidationNow(t0)
        assertEquals(1, r1.generatedRuleProposals.size, "Anti-nag must queue at most 1 pending proposal at a time")
        val p1 = r1.generatedRuleProposals.first()

        // Prompt 1 -> blocks re-prompting within 24h; prompt 3 -> auto-mutes to MUTED_MAX_PROMPTS
        HabitProposalAntiNagPolicy.recordPromptSurfaced(store, p1.proposalId, t0 + 10_000L)
        assertEquals(null, HabitProposalAntiNagPolicy.selectSingleSurfaceableProposal(store.listRuleProposals(), t0 + 3600_000L), "Must not re-prompt within 24h")
        HabitProposalAntiNagPolicy.recordPromptSurfaced(store, p1.proposalId, t0 + 2 * 86_400_000L)
        val after3 = HabitProposalAntiNagPolicy.recordPromptSurfaced(store, p1.proposalId, t0 + 4 * 86_400_000L)!!
        assertEquals("MUTED_MAX_PROMPTS", after3.status, "3rd prompt must cap & mute proposal")

        // Next dreaming queues m2; verify production listGovernanceRuleProposals advances promptCount & auto-mutes after 3 impressions
        val r2 = dreaming.runConsolidationNow(t0 + 6 * 86_400_000L)
        assertEquals(1, r2.generatedRuleProposals.size)
        val p2 = r2.generatedRuleProposals.first()
        val expChecked = HabitProposalAntiNagPolicy.evaluateExpirationAndCap(p2, p2.createdAtMs + 8L * 86_400_000L)
        assertEquals("EXPIRED", expChecked.status, "Unanswered proposal must expire after 7 days")

        // Production UI/API path: day 1 visit -> promptCount 1, same-day repeat stays 1, day 2 -> 2, day 3 -> 3, day 4 -> muted & hidden!
        val day1 = memMgr.listGovernanceRuleProposals(recordPromptShown = true, nowMs = p2.createdAtMs + 1_000L)
        assertEquals(1, day1.size)
        assertEquals(1, day1.first().promptCount)
        val day1Repeat = memMgr.listGovernanceRuleProposals(recordPromptShown = true, nowMs = p2.createdAtMs + 60_000L)
        assertEquals(1, day1Repeat.first().promptCount, "Same-day revisit must not double-count promptCount")
        val day2 = memMgr.listGovernanceRuleProposals(recordPromptShown = true, nowMs = p2.createdAtMs + 25L * 3600_000L)
        assertEquals(2, day2.first().promptCount)
        val day3 = memMgr.listGovernanceRuleProposals(recordPromptShown = true, nowMs = p2.createdAtMs + 50L * 3600_000L)
        assertEquals(3, day3.first().promptCount)
        val day4 = memMgr.listGovernanceRuleProposals(recordPromptShown = true, nowMs = p2.createdAtMs + 75L * 3600_000L)
        assertTrue(day4.isEmpty(), "Proposal must be hidden once 3-prompt cap is exhausted")

        store.updateRuleProposalStatus(p2.proposalId, "DISMISSED")
        val r3 = dreaming.runConsolidationNow(t0 + 9 * 86_400_000L)
        assertTrue(r3.generatedRuleProposals.isEmpty(), "Dismissed habit sourceMemoryId must remain permanently muted")

        // 3. Privacy-safe inspect_camera(roiRect) delivers actual cropped JPEG bytes to multimodal LLM / VisionDescriber
        //    AND honors EgressPolicy, while pre-turn evidence snapshot survives ring rollover AND rejects concurrent camera cache purge!
        val croppedPayload = byteArrayOf(9, 8, 7, 6)
        var roiCalled: List<Float>? = null
        val stubCam = object : com.miloco.core.domain.CameraSource {
            override val sourceName: String = "stub-cam"
            override suspend fun captureSnapshot(cameraId: String): ByteArray = byteArrayOf(1, 2, 3)
            override suspend fun captureRoiSnapshot(cameraId: String, roiRect: List<Float>): ByteArray {
                roiCalled = roiRect
                return croppedPayload
            }
        }
        val kfDir = kotlin.io.path.createTempDirectory("miloco_ep_kf_").toFile()
        try {
            val diskCache = com.miloco.core.storage.KeyframeDiskCache(kfDir, maxQuotaBytes = 1024 * 1024L)
            engine.setEgressPolicy(
                com.miloco.core.domain.EgressPolicy(
                    zeroEgress = false,
                    allowTextStateEgress = true,
                    allowKeyframeEgress = true,
                ),
            )
            var s = 0
            var receivedZoomAttachmentB64: String? = null
            val roiVisionBackend = object : InferenceBackend {
                override val backendName: String = "mimo-v2.6-pro"
                override val supportsVision: Boolean = true
                override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                    s += 1
                    return if (s == 1) {
                        ChatCompletionResponse(
                            modelUsed = "mimo-v2.6-pro",
                            content = "",
                            toolCalls = listOf(
                                ChatToolCall("roi1", "inspect_camera", """{"cameraId":"cam_living","roiRect":[0.2,0.3,0.4,0.4]}"""),
                            ),
                        )
                    } else {
                        receivedZoomAttachmentB64 = request.messages.lastOrNull()?.images?.firstOrNull()?.base64Data
                        ChatCompletionResponse(modelUsed = "mimo-v2.6-pro", content = "已局部放大确认画面")
                    }
                }
            }
            val harness = ButlerHarness(
                engine = engine,
                llmBackend = roiVisionBackend,
                cameraSource = stubCam,
                frameBytesLookup = { byteArrayOf(10, 20, 30) },
                keyframeDiskCache = diskCache,
            )
            harness.askButler("帮我放大看一眼客厅画面", callerRole = MemberRole.ADMIN, nowMs = t0)
            assertEquals(listOf(0.2f, 0.3f, 0.4f, 0.4f), roiCalled, "inspect_camera must pass normalized roiRect to CameraSource")
            assertEquals(
                java.util.Base64.getEncoder().encodeToString(croppedPayload),
                receivedZoomAttachmentB64,
                "inspect_camera(roiRect) must attach actual cropped JPEG bytes to the next multimodal step",
            )

            // Verify pre-turn evidence snapshot survives ring rollover AND concurrent camera cache purge blocks stale disk persistence!
            var ringAvailable = true
            val evRef1 = com.miloco.core.domain.MediaRef("cam_living", "kf_survive", t0 + 100L, 0.9f)
            val ev1 = engine.ingestEvent(
                PerceptEventInput(
                    eventTimeMs = t0 + 100L,
                    roomId = "living_room",
                    modality = Modality.VISION,
                    salience = Salience.URGENT,
                    source = "cam_living",
                    summary = "客厅门口检测到快递",
                    mediaRef = evRef1,
                ),
            )!!
            val rolloverHarness = ButlerHarness(
                engine = engine,
                llmBackend = object : InferenceBackend {
                    override val backendName: String = "mimo-v2.6-pro"
                    override val supportsVision: Boolean = false
                    override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                        // Simulate 24-frame ring buffer rolling over mid-turn during slow LLM call!
                        ringAvailable = false
                        return ChatCompletionResponse(
                            modelUsed = "mimo-v2.6-pro",
                            content = "",
                            toolCalls = listOf(
                                ChatToolCall("f1", "finish_turn", """{"decision":"ACTED","auditSummary":"已记录快递画面"}"""),
                            ),
                        )
                    }
                },
                frameBytesLookup = { if (ringAvailable) byteArrayOf(11, 22, 33) else null },
                keyframeDiskCache = diskCache,
            )
            val epSurvived = rolloverHarness.runWakeTurn(WakeReason.ImmediateWake(listOf(ev1.ingestSeq)), nowMs = t0 + 200L)
            assertTrue(epSurvived.evidenceFrameRefs.any { it.frameId == "kf_survive" }, "Pre-turn snapshot must survive ring rollover")
            assertTrue(diskCache.readKeyframe("cam_living", "kf_survive") != null)

            // Now simulate concurrent camera cache purge mid-turn -> stale frame MUST NOT be written to disk or attached to episode!
            val evRef2 = com.miloco.core.domain.MediaRef("cam_living", "kf_stale_generation", t0 + 300L, 0.9f)
            val ev2 = engine.ingestEvent(
                PerceptEventInput(
                    eventTimeMs = t0 + 300L,
                    roomId = "living_room",
                    modality = Modality.VISION,
                    salience = Salience.URGENT,
                    source = "cam_living",
                    summary = "客厅缓存清理前画面",
                    mediaRef = evRef2,
                ),
            )!!
            val purgeRaceHarness = ButlerHarness(
                engine = engine,
                llmBackend = object : InferenceBackend {
                    override val backendName: String = "mimo-v2.6-pro"
                    override val supportsVision: Boolean = false
                    override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                        diskCache.purgeCamera("cam_living")
                        return ChatCompletionResponse(
                            modelUsed = "mimo-v2.6-pro",
                            content = "",
                            toolCalls = listOf(
                                ChatToolCall("f2", "finish_turn", """{"decision":"ACTED","auditSummary":"相机缓存清理并发测试"}"""),
                            ),
                        )
                    }
                },
                frameBytesLookup = { byteArrayOf(44, 55, 66) },
                keyframeDiskCache = diskCache,
            )
            val epPurged = purgeRaceHarness.runWakeTurn(WakeReason.ImmediateWake(listOf(ev2.ingestSeq)), nowMs = t0 + 400L)
            assertEquals(null, diskCache.readKeyframe("cam_living", "kf_stale_generation"), "Concurrent camera cache purge must block stale disk write")
            assertTrue(epPurged.evidenceFrameRefs.none { it.frameId == "kf_stale_generation" }, "Rejected stale frame must not be linked on episode")

            // Diagnostic pack must scrub resident names & household name in userFeedbackNote too!
            val worldHomeName = engine.worldSummary().homeName
            val firstMemberName = engine.worldSummary().roster.members.firstOrNull()?.name ?: "Leon"
            val diagPack = AnonymizedEpisodeExporter.exportDiagnosticPack(
                engine = engine,
                appVersion = "v3.5.0",
                llmHealthState = "HEALTHY",
                driverAuthHealthState = "OK",
                userFeedbackNote = "$firstMemberName 在 $worldHomeName 联系 13812345678 token=secret_xyz 192.168.1.10",
                nowMs = t0,
            )
            assertTrue(!diagPack.userFeedbackNote.contains(firstMemberName), "Diagnostic pack must scrub resident names in feedback note")
            assertTrue(!diagPack.userFeedbackNote.contains(worldHomeName), "Diagnostic pack must scrub homeName in feedback note")
            assertTrue(!diagPack.userFeedbackNote.contains("13812345678"))
            assertTrue(!diagPack.userFeedbackNote.contains("secret_xyz"))
            assertTrue(!diagPack.userFeedbackNote.contains("192.168.1.10"))
        } finally {
            kfDir.deleteRecursively()
        }

        store.close()
    }

    @Test
    fun `direct chat uses low reasoning, full multi-room snapshot, bypasses passive cooldown, and records complete step traces`() = kotlinx.coroutines.runBlocking {
        val store = MilocoStore.openInMemory()
        val engine = MilocoEngine.createWithMock(store)
        val innerMock = com.miloco.core.domain.MockHomeDriver(engine.worldSummary().rooms.flatMap { it.devices })
        var physicalDriverWrites = 0
        val countingDriver = object : com.miloco.core.domain.HomeDriver by innerMock {
            override suspend fun executeRaw(command: DeviceCommand, nowMs: Long): com.miloco.core.domain.CommandReceipt {
                physicalDriverWrites += 1
                return innerMock.executeRaw(command, nowMs)
            }
        }
        engine.swapDriver(countingDriver)
        val t0 = 1_700_100_000_000L

        // 1. Trigger a 30m passive override cooldown on light_living.on by manual turn-off after Butler turn-on
        engine.executeDeviceCommand(
            DeviceCommand("light_living", "on", JsonPrimitive(true), CommandActor.Butler("ep_prior")),
            nowMs = t0,
        )
        assertEquals(1, physicalDriverWrites)
        engine.ingestEvent(
            PerceptEventInput(
                eventTimeMs = t0 + 10_000L,
                roomId = "living_room",
                modality = Modality.IOT_STATE,
                salience = Salience.PASSIVE,
                source = "miot_push",
                summary = "人工关闭客厅主灯",
                payload = buildJsonObject {
                    put("device_id", "light_living")
                    put("property", "on")
                    put("value", false)
                },
            ),
        )
        // Also leave a pending event in entryway so packet != null during askButler!
        engine.ingestEvent(
            PerceptEventInput(
                eventTimeMs = t0 + 15_000L,
                roomId = "entryway",
                modality = Modality.IOT_STATE,
                salience = Salience.PASSIVE,
                source = "miot_push",
                summary = "玄关门磁闭合",
                payload = buildJsonObject { put("device_id", "door_front"); put("property", "contact"); put("value", true) },
            ),
        )
        assertTrue(engine.overview(t0 + 20_000L).activeCooldowns.any { it.deviceId == "light_living" })

        var capturedEffort: String? = null
        var capturedUserDelta: String = ""
        var stepNum = 0
        val traceBackend = object : InferenceBackend {
            override val backendName: String = "mimo-v2.6-pro"
            override val supportsVision: Boolean = false
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                stepNum += 1
                capturedEffort = request.reasoningEffort
                if (stepNum == 1) {
                    capturedUserDelta = request.messages.last().content
                    return ChatCompletionResponse(
                        modelUsed = "mimo-v2.6-pro",
                        content = "",
                        reasoningContent = "住户亲自要求重新打开客厅主灯，需直接调用 control_device。",
                        toolCalls = listOf(
                            ChatToolCall("tc_light", "control_device", """{"deviceId":"light_living","property":"on","value":true,"reason":"住户当面要求开灯"}"""),
                        ),
                        usage = com.miloco.core.domain.TokenUsage(promptTokens = 1200, cachedPromptTokens = 900, completionTokens = 45, totalTokens = 1245),
                    )
                }
                return ChatCompletionResponse(
                    modelUsed = "mimo-v2.6-pro",
                    content = "好的，已经帮你重新打开客厅主灯啦。",
                    usage = com.miloco.core.domain.TokenUsage(promptTokens = 1300, cachedPromptTokens = 1100, completionTokens = 20, totalTokens = 1320),
                )
            }
        }

        val harness = ButlerHarness(engine = engine, llmBackend = traceBackend)
        val ep = harness.askButler("帮我把客厅主灯再打开", callerRole = MemberRole.ADMIN, nowMs = t0 + 25_000L)

        assertEquals("low", capturedEffort, "Direct user chat must use low reasoning effort to avoid 10s+ hidden thinking stalls")
        assertEquals("low", ep.reasoningEffortUsed)
        // Even with pending events in entryway, ALL rooms (including bedroom/kitchen/living_room) must appear in live snapshot!
        assertTrue(capturedUserDelta.contains("当前全屋实时快照"), "Direct chat must include full all-room snapshot even when packet != null")
        assertTrue(capturedUserDelta.contains("bedroom") && capturedUserDelta.contains("kitchen"), "Must not truncate other rooms on direct chat")
        assertEquals(TurnDecision.ACTED, ep.decision)
        assertTrue(ep.actionsTaken.any { it.contains("light_living.on=true") }, "Direct adult user request must bypass passive 30m override cooldown")
        val lightAfterFirst = engine.worldSummary().rooms.flatMap { it.devices }.first { it.id == "light_living" }
        assertEquals(JsonPrimitive(true), lightAfterFirst.properties["on"], "Driver state must actually be ON after direct adult command")
        assertEquals(2, physicalDriverWrites, "Direct adult turn 1 must hit physical driver despite cooldown")
        assertEquals(2, ep.stepTraces.size, "Episode must capture complete per-step HarnessStepTrace")
        assertEquals("住户亲自要求重新打开客厅主灯，需直接调用 control_device。", ep.stepTraces[0].reasoningContent)
        assertEquals(1, ep.stepTraces[0].toolCalls.size)
        assertEquals("control_device", ep.stepTraces[0].toolCalls[0].toolName)
        assertTrue(ep.stepTraces[0].toolCalls[0].succeeded)
        assertTrue(ep.stepTraces[0].toolCalls[0].resultText.startsWith("EXECUTED:"))
        assertTrue(!ep.turnContextPreview.isNullOrBlank())

        // 2. Second consecutive direct turn in a quiet home (unchanged butlerSeq) MUST still hit the driver once,
        //    while duplicate identical writes within the SAME turn MUST deduplicate idempotently without a 2nd driver write!
        var secondTurnStep = 0
        val secondTurnBackend = object : InferenceBackend {
            override val backendName: String = "mimo-v2.6-pro"
            override val supportsVision: Boolean = false
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                secondTurnStep += 1
                return if (secondTurnStep == 1) {
                    ChatCompletionResponse(
                        modelUsed = "mimo-v2.6-pro",
                        content = "",
                        toolCalls = listOf(
                            ChatToolCall("tc_off_1", "control_device", """{"deviceId":"light_living","property":"on","value":false,"reason":"关灯"}"""),
                            ChatToolCall("tc_off_2", "control_device", """{"deviceId":"light_living","property":"on","value":false,"reason":"重复关灯"}"""),
                        ),
                    )
                } else {
                    ChatCompletionResponse(modelUsed = "mimo-v2.6-pro", content = "已为你关掉客厅主灯。")
                }
            }
        }
        val secondHarness = ButlerHarness(engine = engine, llmBackend = secondTurnBackend)
        val ep2 = secondHarness.askButler("帮我把客厅主灯关掉", callerRole = MemberRole.ADMIN, nowMs = t0 + 30_000L)
        assertEquals(TurnDecision.ACTED, ep2.decision)
        assertEquals(
            JsonPrimitive(false),
            engine.worldSummary().rooms.flatMap { it.devices }.first { it.id == "light_living" }.properties["on"],
            "Second consecutive direct chat in a quiet home must actuate driver",
        )
        assertEquals(3, physicalDriverWrites, "Turn 2 must write driver ONCE (consecutive turn works, intra-turn duplicate deduplicates!)")
        assertEquals(2, ep2.stepTraces[0].toolCalls.size)
        assertTrue(ep2.stepTraces[0].toolCalls[0].succeeded)
        assertTrue(ep2.stepTraces[0].toolCalls[1].succeeded, "Idempotent intra-turn duplicate returns cached receipt")

        // 3. Autonomous background wake turn MUST STILL be blocked by the active 30m override cooldown!
        var autoStep = 0
        val autoBackend = object : InferenceBackend {
            override val backendName: String = "mimo-v2.6-pro"
            override val supportsVision: Boolean = false
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                autoStep += 1
                return if (autoStep == 1) {
                    ChatCompletionResponse(
                        modelUsed = "mimo-v2.6-pro",
                        content = "",
                        toolCalls = listOf(
                            ChatToolCall("tc_auto", "control_device", """{"deviceId":"light_living","property":"on","value":true,"reason":"后台巡检自动开灯"}"""),
                        ),
                    )
                } else {
                    ChatCompletionResponse(modelUsed = "mimo-v2.6-pro", content = "处于人工冷却期，保持现状。")
                }
            }
        }
        val autoHarness = ButlerHarness(engine = engine, llmBackend = autoBackend)
        val epAuto = autoHarness.runWakeTurn(WakeReason.ManualTick, nowMs = t0 + 35_000L)
        assertTrue(epAuto.stepTraces[0].toolCalls[0].resultText.startsWith("BLOCKED:"), "Autonomous wake must still honor 30m override cooldown")
        assertTrue(!epAuto.stepTraces[0].toolCalls[0].succeeded)
        assertEquals(3, physicalDriverWrites, "Blocked autonomous wake must never write to physical driver")
        assertEquals(
            JsonPrimitive(false),
            engine.worldSummary().rooms.flatMap { it.devices }.first { it.id == "light_living" }.properties["on"],
            "Autonomous wake must not flip light during active cooldown",
        )

        // 4. Mid-turn gateway exception on Step 2 must persist completed Step 1 trace + error Step 2 trace before rethrowing!
        var failStep = 0
        val failingBackend = object : InferenceBackend {
            override val backendName: String = "mimo-v2.6-pro"
            override val supportsVision: Boolean = false
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                failStep += 1
                if (failStep == 1) {
                    return ChatCompletionResponse(
                        modelUsed = "mimo-v2.6-pro",
                        content = "",
                        toolCalls = listOf(ChatToolCall("tc_q", "query_world_state", """{"roomId":"living_room"}""")),
                    )
                }
                error("模拟网关 502 中断")
            }
        }
        val failingHarness = ButlerHarness(engine = engine, llmBackend = failingBackend)
        val thrown = runCatching {
            failingHarness.askButler("查完状态后报错测试", callerRole = MemberRole.ADMIN, nowMs = t0 + 40_000L)
        }.exceptionOrNull()
        assertTrue(thrown != null && thrown.message?.contains("模拟网关 502 中断") == true)
        val savedFailedEp = store.listRecentEpisodes(10).firstOrNull { it.userPrompt == "查完状态后报错测试" }
        assertTrue(savedFailedEp != null, "Mid-turn exception must still persist partial stepTraces for Engineering Mode")
        assertEquals(2, savedFailedEp!!.stepTraces.size)
        assertEquals("query_world_state", savedFailedEp.stepTraces[0].toolCalls[0].toolName)
        assertEquals("error", savedFailedEp.stepTraces[1].finishReason)
        assertTrue(savedFailedEp.stepTraces[1].assistantContent.contains("模拟网关 502 中断"))

        store.close()
    }

    @Test
    fun `v3_7_0 covers auto-registered Mi Home camera inspect diagnostics plus home location 5-day weather cache and KV-cache stability`() = kotlinx.coroutines.runBlocking {
        val store = MilocoStore.openInMemory()
        val engine = MilocoEngine.createWithMock(store)
        val t0 = 1_700_300_000_000L

        // 1. Real Mi Home study camera auto-registers into topology.cameras; inspect_camera accepts raw DID and explains P2P / shutter / egress!
        engine.swapDriver(
            com.miloco.core.domain.MockHomeDriver(
                listOf(
                    com.miloco.core.domain.DeviceInfo(
                        id = "did_cam_study",
                        name = "书房小米摄像机",
                        roomId = "room_study",
                        category = com.miloco.core.domain.DeviceCategory.CAMERA,
                        model = "chuangmi.camera.055a02",
                        properties = mapOf("on" to JsonPrimitive(true)),
                        writableProperties = setOf("on"),
                    ),
                ),
            ),
            nowMs = t0,
        )
        val autoCam = engine.worldSummary().topology.cameras.firstOrNull { it.id == "cam_miot_did_cam_study" }
        assertTrue(autoCam != null, "Discovered Mi Home camera must auto-register in topology.cameras")
        assertTrue(!autoCam!!.enabled, "Auto-registered Mi Home camera must default to enabled=false (explicit privacy opt-in)")
        assertTrue(
            engine.worldSummary().topology.cameras.none { it.id == "cam_entryway" || it.id == "cam_living" },
            "Stale mock demo cameras must be pruned once real Mi Home devices replace mock home",
        )
        // Opt-in the study camera before testing inspect_camera
        engine.upsertCameraSpec(autoCam.copy(enabled = true))

        // 2. Stub WeatherService (deterministic offline Open-Meteo JSON)
        var weatherHttpCalls = 0
        var fakeTempC = -4.2
        val stubWeather = WeatherService(
            httpGetOverride = { url ->
                weatherHttpCalls += 1
                if ("air-quality" in url) {
                    """{"current":{"pm2_5":42.5,"us_aqi":118}}"""
                } else {
                    """
                    {
                      "timezone": "Asia/Shanghai",
                      "current": {
                        "temperature_2m": $fakeTempC,
                        "relative_humidity_2m": 58,
                        "apparent_temperature": -8.1,
                        "weather_code": 3,
                        "wind_speed_10m": 10.4
                      },
                      "daily": {
                        "time": ["2026-12-08", "2026-12-09", "2026-12-10"],
                        "weather_code": [3, 71, 0],
                        "temperature_2m_max": [-2.0, -1.5, 1.0],
                        "temperature_2m_min": [-7.0, -8.5, -6.0],
                        "precipitation_probability_max": [10, 65, 0]
                      }
                    }
                    """.trimIndent()
                }
            },
        )

        val resolvedBj = stubWeather.resolveLocation("北京海淀")
        assertTrue(resolvedBj != null && resolvedBj.city == "北京" && resolvedBj.district == "海淀区")

        var step = 0
        val capturedToolResults = ArrayList<String>()
        val probeBackend = object : InferenceBackend {
            override val backendName: String = "gpt-6.1-terra"
            override val supportsVision: Boolean = true
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                step += 1
                return when (step) {
                    1 -> ChatCompletionResponse(
                        modelUsed = "gpt-6.1-terra",
                        content = "",
                        toolCalls = listOf(
                            // Call inspect_camera with raw Mi Home DID AND update_household_profile with locationCity!
                            ChatToolCall("c1", "inspect_camera", """{"cameraId":"did_cam_study"}"""),
                            ChatToolCall("c2", "update_household_profile", """{"locationCity":"北京","locationDistrict":"海淀区"}"""),
                        ),
                    )
                    2 -> {
                        request.messages.filter { it.role == ChatRole.TOOL }.forEach { capturedToolResults.add(it.content) }
                        ChatCompletionResponse(
                            modelUsed = "gpt-6.1-terra",
                            content = "",
                            toolCalls = listOf(
                                ChatToolCall("c3", "get_weather", """{}"""),
                            ),
                        )
                    }
                    else -> {
                        request.messages.filter { it.role == ChatRole.TOOL }.lastOrNull()?.let { capturedToolResults.add(it.content) }
                        ChatCompletionResponse(modelUsed = "gpt-6.1-terra", content = "已为你记住北京海淀位置并查询天气，书房摄像头需先绑定局域网快照地址。")
                    }
                }
            }
        }
        val harness = ButlerHarness(engine = engine, llmBackend = probeBackend, weatherService = stubWeather)
        val ep = harness.askButler("帮我看下书房摄像头，另外我家在北京海淀，查一下未来几天天气", callerRole = MemberRole.ADMIN, nowMs = t0 + 1_000L)
        assertEquals(TurnDecision.ACTED, ep.decision)
        assertTrue(
            capturedToolResults.any { it.contains("CAMERA_NO_LIVE_FRAME(cam_miot_did_cam_study)") && it.contains("摄像头与隐私") },
            "Raw DID inspect_camera must resolve auto-registered Mi Home camera and guide user to camera privacy settings",
        )
        assertTrue(
            capturedToolResults.any { it.contains("WEATHER_OK") && it.contains("-4.2°C") && it.contains("小雪") && it.contains("PM2.5 43") },
            "get_weather must return formatted live temp, AQI, and 5-day forecast",
        )
        val callsAfterFirstFetch = weatherHttpCalls

        // Verify 30-minute SQLite weather cache short-circuits redundant HTTP calls!
        val prof = store.getKv<com.miloco.core.domain.HouseholdProfile>(ButlerHarness.KV_HOUSEHOLD_PROFILE)!!
        assertEquals("北京", prof.locationCity)
        assertTrue(prof.locationLatitude != null && prof.locationLongitude != null)
        val cachedSnap = stubWeather.getOrRefreshHomeWeather(store, prof, forceRefresh = false, nowMs = t0 + 60_000L)
        assertTrue(cachedSnap != null)
        assertEquals(callsAfterFirstFetch, weatherHttpCalls, "Fresh 30m weather cache must make 0 extra HTTP requests")

        // Verify weather injected in Layer-3 NEVER invalidates Layer-1 KV-Cache prefix hash when temperature changes!
        val world = engine.worldSummary()
        val snapHot = cachedSnap!!.copy(currentTempC = 28.5, currentConditionLabel = "晴朗")
        val pCold = PromptAssembler.assembleContinuousSession(
            world = world,
            memories = emptyList(),
            handoverBriefing = null,
            priorSessionTurns = emptyList(),
            resumedWatchEpisode = null,
            packet = null,
            directUserRequest = "今天冷不冷？",
            visionCaptions = emptyList(),
            activeCooldowns = emptyList(),
            nowMs = t0 + 2_000L,
            householdProfile = prof,
            weatherSnapshot = cachedSnap,
        )
        val pHot = PromptAssembler.assembleContinuousSession(
            world = world,
            memories = emptyList(),
            handoverBriefing = null,
            priorSessionTurns = emptyList(),
            resumedWatchEpisode = null,
            packet = null,
            directUserRequest = "今天冷不冷？",
            visionCaptions = emptyList(),
            activeCooldowns = emptyList(),
            nowMs = t0 + 3_000L,
            householdProfile = prof,
            weatherSnapshot = snapHot,
        )
        assertEquals(pCold.systemPrefixHash, pHot.systemPrefixHash, "Dynamic outdoor weather MUST live in Layer-3, keeping Layer-1 KV-Cache hash byte-identical!")
        assertTrue(pCold.currentTurnUserDelta.contains("-4.2°C") && pHot.currentTurnUserDelta.contains("28.5°C"))

        // Verify zeroEgress strictly blocks external weather HTTP refreshes AND remote geocoding
        fakeTempC = 15.0
        stubWeather.getOrRefreshHomeWeather(
            store = store,
            profile = prof,
            egressPolicy = com.miloco.core.domain.EgressPolicy(zeroEgress = true),
            forceRefresh = true,
            nowMs = t0 + 7_200_000L,
        )
        assertEquals(callsAfterFirstFetch, weatherHttpCalls, "zeroEgress must strictly forbid external weather HTTP requests")
        assertEquals(null, stubWeather.resolveLocation("小众未知小镇XYZ", allowRemoteLookup = false))
        assertEquals(callsAfterFirstFetch, weatherHttpCalls, "allowRemoteLookup=false must never call remote geocoder")

        // Verify built-in district alias NEVER hijacks an explicitly named different city (e.g. 长春市朝阳区 != 北京朝阳)
        val changchunChaoyang = stubWeather.resolveLocation("吉林省长春市朝阳区", allowRemoteLookup = false)
        assertTrue(changchunChaoyang != null && changchunChaoyang.city == "长春", "Changchun Chaoyang must NOT match Beijing Chaoyang, got $changchunChaoyang")

        // Verify switching location NEVER serves previous home's cached weather when refresh fails!
        val failingWeather = WeatherService(httpGetOverride = { error("offline") })
        val shenzhenProf = prof.copy(locationCity = "深圳", locationDistrict = "", locationLatitude = 22.5431, locationLongitude = 114.0579)
        val mismatchResult = failingWeather.getOrRefreshHomeWeather(store, shenzhenProf, forceRefresh = true, nowMs = t0 + 8_000_000L)
        assertEquals(null, mismatchResult, "Failed refresh for new location must NOT return old Beijing cached weather")

        // Verify switching Xiaomi homes prunes auto-registered `cam_miot_*` cameras from previous home!
        engine.swapDriver(com.miloco.core.domain.MockHomeDriver(emptyList()), nowMs = t0 + 9_000_000L)
        assertTrue(
            engine.worldSummary().topology.cameras.none { it.id == "cam_miot_did_cam_study" },
            "Auto-registered Mi Home camera must be pruned when leaving the previous home",
        )

        store.close()
    }

    @Test
    fun v4EvidenceFramesResident48hWeatherKvSlimmingAndVoiceCameraSafetyWork() = runTest {
        val cacheDir = java.nio.file.Files.createTempDirectory("miloco-v4-kf-").toFile().apply { deleteOnExit() }
        val store = MilocoStore.openInMemory()
        val engine = MilocoEngine.createWithMock(store)
        val kfCache = com.miloco.core.storage.KeyframeDiskCache(cacheDir)
        val t0 = 1_700_300_000_000L

        engine.setEgressPolicy(EgressPolicy(allowTextStateEgress = true, allowKeyframeEgress = true))
        engine.upsertCameraSpec(
            CameraSpec(
                id = "cam_study",
                name = "书房全景",
                primaryRoom = "living_room",
                visibleRooms = listOf("living_room"),
                enabled = true,
                audioMuted = false,
            ),
        )

        // 1. 48h hourly + 14-day daily weather + safe MIoT home geo sync
        val hourlyTimes = (0 until 72).map { h ->
            val day = 8 + (h / 24)
            val hh = h % 24
            String.format("2026-12-%02dT%02d:00", day, hh)
        }
        val dailyDates = (8..21).map { String.format("2026-12-%02d", it) }
        val stubWeather = WeatherService(
            httpGetOverride = { url ->
                if ("air-quality" in url) {
                    """{"current":{"pm2_5":15.2,"us_aqi":52}}"""
                } else {
                    """
                    {
                      "timezone": "Asia/Shanghai",
                      "current": {
                        "time": "2026-12-08T11:15",
                        "temperature_2m": 25.5,
                        "relative_humidity_2m": 78,
                        "apparent_temperature": 27.1,
                        "weather_code": 2,
                        "wind_speed_10m": 7.2
                      },
                      "hourly": {
                        "time": [${hourlyTimes.joinToString(",") { "\"$it\"" }}],
                        "temperature_2m": [${(0 until 72).joinToString(",") { "${20.0 + (it % 8)}" }}],
                        "weather_code": [${(0 until 72).joinToString(",") { if (it == 16) "61" else "2" }}],
                        "precipitation_probability": [${(0 until 72).joinToString(",") { if (it == 16) "80" else "10" }}]
                      },
                      "daily": {
                        "time": [${dailyDates.joinToString(",") { "\"$it\"" }}],
                        "weather_code": [${dailyDates.indices.joinToString(",") { "2" }}],
                        "temperature_2m_max": [${dailyDates.indices.joinToString(",") { "26.0" }}],
                        "temperature_2m_min": [${dailyDates.indices.joinToString(",") { "17.0" }}],
                        "precipitation_probability_max": [${dailyDates.indices.joinToString(",") { "20" }}]
                      }
                    }
                    """.trimIndent()
                }
            },
        )
        val snap = stubWeather.syncHomeLocationFromMiot(
            store = store,
            homeName = "测试宅",
            latitude = 30.27,
            longitude = 120.15,
            rawAddress = "浙江省杭州市西湖区示范路123号院",
            nowMs = t0,
        )
        assertTrue(snap != null)
        assertEquals(48, snap!!.hourlyForecasts.size, "Must slice exact 48 future hours starting from current.time")
        assertEquals("2026-12-08T11:00", snap.hourlyForecasts.first().time)
        assertEquals(14, snap.dailyForecasts.size)
        val savedProf = store.getKv<com.miloco.core.domain.HouseholdProfile>(ButlerHarness.KV_HOUSEHOLD_PROFILE)!!
        assertEquals("杭州", savedProf.locationCity)
        assertTrue(!savedProf.formattedLocationLabel().contains("123号"), "Residential street number must NEVER leak into locationLabel")

        // 2. Verify two inspect_camera calls in the same turn get DISTINCT frameIds, persist real JPEG even on NO_OP chat,
        //    and PromptAssembler strips bulky snapshot/weather from persistedTurnUserDelta!
        val fakeJpeg1 = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02, 0xFF.toByte(), 0xD9.toByte())
        val fakeJpeg2 = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x03, 0x04, 0x05, 0xFF.toByte(), 0xD9.toByte())
        val camSrc = object : CameraSource {
            override val sourceName: String = "test-cam"
            override suspend fun captureSnapshot(cameraId: String): ByteArray = fakeJpeg1
            override suspend fun captureRoiSnapshot(cameraId: String, roiRect: List<Float>): ByteArray = fakeJpeg2
        }
        var chatStep = 0
        val spokenEvents = ArrayList<Pair<String, String>>()
        val visionBackend = object : InferenceBackend {
            override val backendName: String = "gpt-6.1-terra"
            override val supportsVision: Boolean = true
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                chatStep += 1
                return if (chatStep == 1) {
                    ChatCompletionResponse(
                        modelUsed = "gpt-6.1-terra",
                        content = "",
                        toolCalls = listOf(
                            ChatToolCall("tc_full", "inspect_camera", """{"cameraId":"cam_study"}"""),
                            ChatToolCall("tc_roi", "inspect_camera", """{"cameraId":"cam_study","roiRect":[0.2,0.2,0.5,0.5]}"""),
                        ),
                    )
                } else {
                    ChatCompletionResponse(modelUsed = "gpt-6.1-terra", content = "书房有人在看电脑。")
                }
            }
        }
        val harness = ButlerHarness(
            engine = engine,
            llmBackend = visionBackend,
            weatherService = stubWeather,
            cameraSource = camSrc,
            keyframeDiskCache = kfCache,
            speakerAskHandler = { room, text ->
                spokenEvents.add(room to text)
                ""
            },
        )
        val ep = harness.askButler(
            userRequest = "看看书房",
            inputChannel = ButlerInputChannel.TEXT_CHAT,
            nowMs = t0 + 1_000L,
        )
        assertEquals(TurnDecision.NO_OP, ep.decision)
        val toolTraces = ep.stepTraces.first().toolCalls
        assertEquals(2, toolTraces.size)
        val fid1 = toolTraces[0].evidenceFrameId
        val fid2 = toolTraces[1].evidenceFrameId
        assertTrue(fid1 != null && fid2 != null && fid1 != fid2, "Two inspect_camera calls in same turn must get unique frameIds")
        assertEquals(fakeJpeg1.size, kfCache.readKeyframe("cam_study", fid1!!)?.size)
        assertEquals(fakeJpeg2.size, kfCache.readKeyframe("cam_study", fid2!!)?.size)
        assertTrue(spokenEvents.isEmpty(), "TEXT_CHAT must never spontaneously speak on speaker")

        val persistedTurn = store.listSessionTurns().last()
        assertTrue(!persistedTurn.userDeltaText.contains("未来48小时逐时预报"), "Persisted session turn must strip bulky weather table to protect KV-Cache")

        // 3. Verify VOICE_CAMERA downgrades privilege (blocks profile edits) AND auto-speaks reply via source room speaker!
        var voiceStep = 0
        var voiceToolOut = ""
        val voiceBackend = object : InferenceBackend {
            override val backendName: String = "gpt-6.1-terra"
            override val supportsVision: Boolean = true
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                voiceStep += 1
                return if (voiceStep == 1) {
                    ChatCompletionResponse(
                        modelUsed = "gpt-6.1-terra",
                        content = "",
                        toolCalls = listOf(ChatToolCall("v1", "update_household_profile", """{"locationCity":"上海"}""")),
                    )
                } else {
                    voiceToolOut = request.messages.last { it.role == ChatRole.TOOL }.content
                    ChatCompletionResponse(modelUsed = "gpt-6.1-terra", content = "书房目前温度舒适，修改家庭档案请在手机上操作。")
                }
            }
        }
        val voiceHarness = ButlerHarness(
            engine = engine,
            llmBackend = voiceBackend,
            weatherService = stubWeather,
            speakerAskHandler = { room, text ->
                spokenEvents.add(room to text)
                ""
            },
        )
        voiceHarness.askButler(
            userRequest = "把我家城市改成上海",
            inputChannel = ButlerInputChannel.VOICE_CAMERA,
            sourceRoomId = "room_study",
            nowMs = t0 + 2_000L,
        )
        assertTrue(voiceToolOut.startsWith("RBAC_DENIED"), "VOICE_CAMERA must be blocked from mutating household profile: $voiceToolOut")
        assertTrue(spokenEvents.any { it.first == "room_study" && it.second.contains("书房目前温度舒适") }, "VOICE_CAMERA must auto-speak reply via same-room speaker")

        // 4. Verify CAMERA_SNAPSHOT_EGRESS_BLOCKED does NOT mark evidenceFrameId as sent to LLM!
        engine.setEgressPolicy(EgressPolicy(allowKeyframeEgress = false))
        var blockedStep = 0
        val blockedBackend = object : InferenceBackend {
            override val backendName: String = "gpt-6.1-terra"
            override val supportsVision: Boolean = true
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                blockedStep += 1
                return if (blockedStep == 1) {
                    ChatCompletionResponse(
                        modelUsed = "gpt-6.1-terra",
                        content = "",
                        toolCalls = listOf(ChatToolCall("b1", "inspect_camera", """{"cameraId":"cam_study"}""")),
                    )
                } else {
                    ChatCompletionResponse(modelUsed = "gpt-6.1-terra", content = "当前禁止画面外发，未能查看画面。")
                }
            }
        }
        val blockedHarness = ButlerHarness(
            engine = engine,
            llmBackend = blockedBackend,
            cameraSource = camSrc,
            keyframeDiskCache = kfCache,
        )
        val blockedEp = blockedHarness.askButler("看看书房", callerRole = MemberRole.ADMIN, nowMs = t0 + 4_000L)
        val blockedCall = blockedEp.stepTraces.first().toolCalls.first()
        assertTrue(blockedCall.resultText.contains("CAMERA_SNAPSHOT_EGRESS_BLOCKED"))
        assertEquals(null, blockedCall.evidenceFrameId, "Blocked egress must NOT populate evidenceFrameId")

        // 5. Slice 1: Kitchen oven heating 36->107C produces 0 room-temp spike alerts, enters RUNNING,
        // emits 1 gentle JUST_FINISHED on cool-down; AND direct chat omits cooldown red-card so LLM obeys user override!
        val ovenEngine = MilocoEngine.createWithMock(MilocoStore.openInMemory())
        ovenEngine.swapDriver(
            com.miloco.core.domain.MockHomeDriver(
                listOf(
                    com.miloco.core.domain.DeviceInfo(
                        id = "oven_1",
                        name = "米家智能微蒸烤一体机",
                        roomId = "kitchen",
                        category = com.miloco.core.domain.DeviceCategory.KITCHEN_APPLIANCE,
                        properties = mapOf(
                            "appliance_temp" to JsonPrimitive(36.0),
                            "target_temp" to JsonPrimitive(120.0),
                        ),
                    ),
                    com.miloco.core.domain.DeviceInfo(
                        id = "study_strip",
                        name = "书房灯带",
                        roomId = "study",
                        category = com.miloco.core.domain.DeviceCategory.LIGHT,
                        properties = mapOf("on" to JsonPrimitive(true)),
                        writableProperties = setOf("on"),
                    ),
                ),
            ),
            nowMs = t0,
        )
        for ((idx, tempVal) in listOf(46.0, 66.0, 87.0, 107.0).withIndex()) {
            ovenEngine.ingestEvent(
                PerceptEventInput(
                    eventTimeMs = t0 + (idx + 1) * 30_000L,
                    roomId = "kitchen",
                    modality = Modality.IOT_TELEMETRY,
                    salience = Salience.PASSIVE,
                    source = "miot_cloud",
                    summary = "微蒸烤升温 $tempVal",
                    payload = buildJsonObject {
                        put("device_id", "oven_1")
                        put("property", "appliance_temp")
                        put("value", tempVal)
                    },
                ),
            )
        }
        val ovenEventsDuringHeat = ovenEngine.recentEvents(20)
        assertTrue(
            ovenEventsDuringHeat.none { it.summary.contains("温度 5 分钟内突变") },
            "Kitchen oven heating MUST NEVER trigger room temperature spike alerts!",
        )
        assertEquals(
            com.miloco.core.domain.AppliancePhase.RUNNING,
            ovenEngine.worldSummary().appliances.firstOrNull { it.deviceId == "oven_1" }?.phase,
        )
        // Cool-down triggers 1 gentle JUST_FINISHED appliance event
        ovenEngine.ingestEvent(
            PerceptEventInput(
                eventTimeMs = t0 + 180_000L,
                roomId = "kitchen",
                modality = Modality.IOT_TELEMETRY,
                salience = Salience.PASSIVE,
                source = "miot_cloud",
                summary = "微蒸烤降温 85",
                payload = buildJsonObject {
                    put("device_id", "oven_1")
                    put("property", "appliance_temp")
                    put("value", 85.0)
                },
            ),
        )
        assertEquals(
            com.miloco.core.domain.AppliancePhase.JUST_FINISHED,
            ovenEngine.worldSummary().appliances.firstOrNull { it.deviceId == "oven_1" }?.phase,
        )
        // Continued gradual cooling (89 -> 88 -> 84°C with target_temp still 120°C) MUST NOT oscillate back to RUNNING or double-notify!
        val coolEvents = listOf(84.0, 82.0, 80.0).mapIndexed { idx, temp ->
            ovenEngine.ingestEvent(
                PerceptEventInput(
                    eventTimeMs = t0 + 185_000L + idx * 10_000L,
                    roomId = "kitchen",
                    modality = Modality.IOT_TELEMETRY,
                    salience = Salience.PASSIVE,
                    source = "miot_fast_poll",
                    summary = "厨房 微蒸烤 腔体温度 ${temp}°C",
                    payload = buildJsonObject {
                        put("device_id", "oven_1")
                        put("property", "appliance_temp")
                        put("value", temp)
                    },
                ),
            )
        }
        assertEquals(
            com.miloco.core.domain.AppliancePhase.JUST_FINISHED,
            ovenEngine.worldSummary().appliances.firstOrNull { it.deviceId == "oven_1" }?.phase,
            "Gradual oven cool-down with static target_temp=120°C must stay JUST_FINISHED without re-entering RUNNING",
        )
        assertTrue(
            coolEvents.none { it?.salience == Salience.URGENT },
            "Gradual oven cool-down must NOT fire duplicate JUST_FINISHED alerts",
        )
        // Direct chat prompt MUST NOT inject autonomous cooldown red-card so LLM obeys user's explicit "关灯"/"override"
        val cooldownList = listOf(
            com.miloco.core.domain.CooldownSummary(
                deviceId = "study_strip",
                property = "on",
                houseMode = HouseMode.HOME,
                untilMs = t0 + 1_800_000L,
                reason = "刚刚手工开启",
            ),
        )
        val directPromptWithCooldown = PromptAssembler.assembleContinuousSession(
            world = ovenEngine.worldSummary(),
            memories = emptyList(),
            handoverBriefing = null,
            priorSessionTurns = emptyList(),
            resumedWatchEpisode = null,
            packet = null,
            directUserRequest = "关灯",
            visionCaptions = emptyList(),
            activeCooldowns = cooldownList,
            nowMs = t0 + 200_000L,
        )
        assertTrue(
            !directPromptWithCooldown.currentTurnUserDelta.contains("30m 接管冷却红牌"),
            "Direct resident chat must omit autonomous-patrol cooldown red-card so LLM never refuses owner's explicit command",
        )
        val bgPromptWithCooldown = PromptAssembler.assembleContinuousSession(
            world = ovenEngine.worldSummary(),
            memories = emptyList(),
            handoverBriefing = null,
            priorSessionTurns = emptyList(),
            resumedWatchEpisode = null,
            packet = null,
            directUserRequest = null,
            visionCaptions = emptyList(),
            activeCooldowns = cooldownList,
            nowMs = t0 + 200_000L,
        )
        assertTrue(
            bgPromptWithCooldown.currentTurnUserDelta.contains("30m 接管冷却红牌"),
            "Background autonomous patrol MUST still receive the 30m cooldown red-card",
        )
        ovenEngine.store.close()

        store.close()
    }

    @Test
    fun slice2CoversLivingSituationHomeScopePassiveObserverToolsVisionDedupAndAbsentReminderDeferral() = kotlinx.coroutines.runBlocking {
        val store = MilocoStore.openInMemory()
        val engine = MilocoEngine.createWithMock(store)
        val t0 = 1_700_500_000_000L

        // Register a member with a reference photo and enable keyframe egress
        store.setKv(
            ButlerHarness.KV_HOUSEHOLD_PROFILE,
            com.miloco.core.domain.HouseholdProfile(
                members = listOf(
                    com.miloco.core.domain.HouseholdMemberProfile(
                        id = "m_leon",
                        name = "Leon",
                        nickname = "主人",
                        role = MemberRole.ADMIN,
                        relationTag = "主人",
                        referencePhotoId = "ref_leon_1",
                    ),
                ),
            ),
        )
        engine.setEgressPolicy(EgressPolicy(allowKeyframeEgress = true))
        engine.worldSummary().topology.cameras.firstOrNull { it.id == "cam_living" }?.let { cam ->
            engine.upsertCameraSpec(cam.copy(enabled = true, audioMuted = false))
        }

        val tmpKfDir = java.nio.file.Files.createTempDirectory("miloco-s2-kf").toFile()
        val kfCache = com.miloco.core.storage.KeyframeDiskCache(tmpKfDir)
        val liveJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x11, 0x22, 0x33, 0xFF.toByte(), 0xD9.toByte())
        val portraitJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x44, 0x55, 0xFF.toByte(), 0xD9.toByte())
        val vRef = MediaRef(cameraId = "cam_living", frameId = "proactive_1", capturedAtMs = t0, salienceScore = 0.8f)
        kfCache.retainKeyframe(vRef, liveJpeg, kfCache.currentCameraGeneration("cam_living"))

        // Ingest a proactive VISION event + casual friend AUDIO event
        engine.ingestEvent(
            PerceptEventInput(
                eventTimeMs = t0,
                roomId = "living_room",
                modality = Modality.VISION,
                salience = Salience.PASSIVE,
                source = "cam_living",
                summary = "客厅画面出现明显动态变化(变化区块=32/256)",
                mediaRef = vRef,
            ),
        )
        engine.ingestEvent(
            PerceptEventInput(
                eventTimeMs = t0 + 1_000L,
                roomId = "living_room",
                modality = Modality.AUDIO,
                salience = Salience.PASSIVE,
                source = "cam_living",
                summary = "听到客厅说话: 阿明，下周末去公园露营你想去吗？",
            ),
        )

        val observedStepTools = ArrayList<List<String>>()
        val observedStepImageCounts = ArrayList<Int>()
        var digestCall = 0
        val digestBackend = object : InferenceBackend {
            override val backendName: String = "gpt-6.1-terra"
            override val supportsVision: Boolean = true
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                digestCall += 1
                observedStepTools.add(request.tools.map { it.name })
                observedStepImageCounts.add(request.messages.sumOf { it.images.size })
                return if (digestCall == 1) {
                    ChatCompletionResponse(
                        modelUsed = "gpt-6.1-terra",
                        content = "",
                        toolCalls = listOf(
                            ChatToolCall(
                                "s2_1",
                                "update_situation_state",
                                """{"roomId":"living_room","presentPeople":"主人, 阿明","activitySummary":"正在聊周末公园露营","occupancyState":"PRESENT","conversationSummary":"讨论周末公园露营","speakersHint":"主人与阿明"}""",
                            ),
                            ChatToolCall("s2_duplicate", "update_situation_state", """{"roomId":"living_room","conversationSummary":"重复记录"}"""),
                        ),
                    )
                } else {
                    ChatCompletionResponse(
                        modelUsed = "gpt-6.1-terra",
                        content = "",
                        toolCalls = listOf(ChatToolCall("s2_2", "finish_turn", """{"decision":"NO_OP","auditSummary":"已更新客厅情景认知"}""")),
                    )
                }
            }
        }
        val spokenList = ArrayList<Pair<String, String>>()
        val harness = ButlerHarness(
            engine = engine,
            llmBackend = digestBackend,
            keyframeDiskCache = kfCache,
            frameBytesLookup = { ref -> kfCache.readKeyframe(ref.cameraId, ref.frameId) },
            memberPhotoLookup = { id -> if (id == "m_leon") portraitJpeg else null },
            speakerAskHandler = { room, text ->
                spokenList.add(room to text)
                ""
            },
        )

        // 1. Passive conversation digest MUST expose ONLY update_situation_state + finish_turn (zero control_device/trigger_scene!)
        // Attach the live frame and reference portrait, then conclude as soon as the situation is saved.
        val digestEp = harness.runPassiveSituationDigest(nowMs = t0 + 2_000L)
        assertTrue(digestEp != null)
        assertEquals(listOf("update_situation_state", "finish_turn"), observedStepTools[0])
        assertEquals(2, observedStepImageCounts[0], "Step 1 must include 1 live frame + 1 member reference portrait")
        assertEquals(1, digestEp.stepsUsed)
        assertEquals(1, observedStepTools.size)
        assertEquals(TurnDecision.NO_OP, digestEp.decision)

        val sit = harness.currentLivingSituation(t0 + 3_000L)
        assertEquals(listOf("主人", "阿明"), sit.roomSituations["living_room"]?.presentPeople)
        assertEquals(listOf("讨论周末公园露营"), sit.conversationNotes.map { it.summary })
        assertTrue(engine.store.listSessionTurns().last().toolExchanges.none { it.resultSummary == "SKIPPED" })

        // 2. CHILD/GUEST prompt assembly MUST strip private conversationNotes!
        val guestPrompt = PromptAssembler.assembleContinuousSession(
            world = engine.worldSummary(),
            memories = emptyList(),
            handoverBriefing = com.miloco.core.domain.HandoverBriefing(
                updatedAtMs = t0 + 1_000L,
                compactedThroughTurnSeq = 1L,
                unclosedStatesSummary = "成人秘密交接",
                timelineHighlights = "聊过周末公园露营",
            ),
            priorSessionTurns = listOf(
                com.miloco.core.domain.SessionTurnEntry(
                    turnSeq = 1L,
                    episodeId = "ep_prev",
                    createdAtMs = t0 + 1_000L,
                    estimatedTokens = 50,
                    userDeltaText = "被动对话：讨论私人家庭财务预算",
                    assistantSummaryText = "已记入认知板",
                ),
            ),
            resumedWatchEpisode = null,
            packet = null,
            directUserRequest = "今天天气好吗？",
            visionCaptions = emptyList(),
            activeCooldowns = emptyList(),
            nowMs = t0 + 4_000L,
            livingSituation = sit,
            callerRole = MemberRole.GUEST,
        )
        assertTrue(!guestPrompt.currentTurnUserDelta.contains("周末公园露营"), "GUEST prompt must not expose private adult conversationNotes")
        assertTrue(
            guestPrompt.messages.none { it.content.contains("私人家庭财务预算") || it.content.contains("成人秘密交接") },
            "GUEST prompt must strip adult priorSessionTurns and handoverBriefing",
        )

        // 2b. PASSIVE_OBSERVER execution-side hard guard MUST reject control_device even if backend hallucinates/returns it!
        engine.ingestEvent(
            PerceptEventInput(
                eventTimeMs = t0 + 4_500L,
                roomId = "living_room",
                modality = Modality.AUDIO,
                salience = Salience.PASSIVE,
                source = "cam_living",
                summary = "听到客厅闲聊: 来电显示响了一下",
            ),
        )
        var rogueStep = 0
        var rogueToolOut = ""
        val roguePassiveBackend = object : InferenceBackend {
            override val backendName: String = "rogue-passive"
            override val supportsVision: Boolean = false
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                rogueStep += 1
                request.messages.filter { it.role == ChatRole.TOOL && it.toolName == "control_device" }
                    .forEach { rogueToolOut = it.content }
                return if (rogueStep == 1) {
                    ChatCompletionResponse(
                        modelUsed = "rogue-passive",
                        content = "",
                        toolCalls = listOf(
                            ChatToolCall("rogue_1", "control_device", """{"deviceId":"light_living","property":"on","value":true,"reason":"越权开关"}"""),
                        ),
                    )
                } else {
                    ChatCompletionResponse(modelUsed = "rogue-passive", content = "ok", toolCalls = emptyList())
                }
            }
        }
        val rogueHarness = ButlerHarness(engine = engine, llmBackend = roguePassiveBackend)
        val rogueEp = rogueHarness.runPassiveSituationDigest(nowMs = t0 + 4_600L)
        assertTrue(rogueEp != null)
        assertTrue(rogueToolOut.startsWith("PASSIVE_OBSERVER_TOOL_DENIED"), "PASSIVE_OBSERVER must hard-deny execution of control_device: $rogueToolOut")
        assertTrue(rogueEp!!.actionsTaken.none { it.contains("light_living") })

        // 3. Re-running a wake with the same already-submitted frameId must NOT re-submit it!
        val beforeImagesCount = observedStepImageCounts.size
        harness.runWakeTurn(WakeReason.ManualTick, nowMs = t0 + 5_000L)
        assertEquals(0, observedStepImageCounts[beforeImagesCount], "Already-submitted vision frameId must be deduplicated")

        // 4. Presence-gated reminder: when AWAY/empty -> DEFERRED_ABSENT with 0 speaker calls!
        engine.setHouseMode(HouseMode.AWAY)
        val medReminder = ScheduledReminder(
            reminderId = "rem_meds",
            title = "睡前吃维生素",
            instruction = "该吃维生素准备休息啦",
            nextTriggerAtMs = t0 + 10_000L,
            createdAtMs = t0,
            updatedAtMs = t0,
        )
        val awayRes = harness.dispatchReminderWithPresenceGate(medReminder, nowMs = t0 + 10_000L)
        assertEquals("DEFERRED_ABSENT", awayRes)
        assertTrue(spokenList.isEmpty(), "Empty/AWAY home must NEVER speak reminder aloud!")
        assertEquals(1, harness.currentLivingSituation(t0 + 10_000L).deferredReminders.size)

        // When resident returns HOME (living_room PRESENT in LivingSituationState), flush delivers in living_room!
        engine.setHouseMode(HouseMode.HOME)
        val flushed = harness.flushDeferredRemindersIfOccupied(nowMs = t0 + 20_000L)
        assertEquals(1, flushed)
        assertTrue(spokenList.any { it.first == "living_room" && it.second.contains("维生素") })

        tmpKfDir.deleteRecursively()
        store.close()
    }

    @Test
    fun slice3CoversAutonomousSilentExecutionSharedOneUtteranceBudgetStrictRoomMatchAndFewShotPrefix() = kotlinx.coroutines.runBlocking {
        val store = MilocoStore.openInMemory()
        val engine = MilocoEngine.createWithMock(store)
        val t0 = 1_700_600_000_000L

        // Turn living_room light ON first
        engine.executeDeviceCommand(
            DeviceCommand("light_living", "on", JsonPrimitive(true), CommandActor.Resident("member_owner"), reason = "setup"),
            wakeToSeq = 0L,
            nowMs = t0,
        )

        val spokenCalls = ArrayList<Pair<String, String>>()
        // 1. Same-room visible VOICE_CAMERA light-off -> executes control_device WITHOUT calling ask_via_speaker -> 0 TTS!
        var stepA = 0
        var seenPrefix = emptyList<ChatMessage>()
        val silentActionBackend = object : InferenceBackend {
            override val backendName: String = "gpt-6.1-terra"
            override val supportsVision: Boolean = true
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                stepA += 1
                seenPrefix = request.messages.takeWhile { it.role == ChatRole.SYSTEM || it.isFewShot }
                return if (stepA == 1) {
                    ChatCompletionResponse(
                        modelUsed = "gpt-6.1-terra",
                        content = "",
                        toolCalls = listOf(
                            ChatToolCall("s3_a1", "control_device", """{"deviceId":"light_living","property":"on","value":false,"reason":"同房关灯"}"""),
                        ),
                    )
                } else {
                    ChatCompletionResponse(
                        modelUsed = "gpt-6.1-terra",
                        content = "客厅灯已关闭。",
                        toolCalls = emptyList(),
                    )
                }
            }
        }
        val harnessA = ButlerHarness(
            engine = engine,
            llmBackend = silentActionBackend,
            voiceReplySpeakerHandler = { room, text ->
                spokenCalls.add(room to text)
                com.miloco.core.domain.SpeakerSpeakResult(spoken = true, actualRoomId = room)
            },
        )
        val epSilent = harnessA.askButler(
            userRequest = "管家关东。",
            callerRole = MemberRole.MEMBER,
            inputChannel = ButlerInputChannel.VOICE_CAMERA,
            sourceRoomId = "living_room",
            nowMs = t0 + 2_000L,
        )
        assertEquals(ChatRole.SYSTEM, seenPrefix.first().role)
        assertTrue(seenPrefix.any { it.role == ChatRole.ASSISTANT && it.toolCalls.any { call -> call.name == "control_device" } })
        assertTrue(epSilent.actionsTaken.any { it.contains("light_living.on=false") })
        assertEquals(0, spokenCalls.size, "Same-room visible light-off without ask_via_speaker MUST execute SILENTLY (0 TTS calls)")

        // 2. Cross-room action + double speech attempt (ask_via_speaker + notify_owner IMPORTANT + 2nd ask_via_speaker)
        // MUST enforce shared 1-utterance/turn routine speech budget & strictRoomMatch!
        var stepB = 0
        val secondSpeakerResults = ArrayList<String>()
        val doubleSpeakBackend = object : InferenceBackend {
            override val backendName: String = "gpt-6.1-terra"
            override val supportsVision: Boolean = true
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                stepB += 1
                request.messages.filter { it.role == ChatRole.TOOL && it.toolName == "ask_via_speaker" }
                    .forEach { secondSpeakerResults.add(it.content) }
                return when (stepB) {
                    1 -> ChatCompletionResponse(
                        modelUsed = "gpt-6.1-terra",
                        content = "",
                        toolCalls = listOf(
                            ChatToolCall("s3_b1", "control_device", """{"deviceId":"ac_living","property":"on","value":false,"reason":"跨房关空调"}"""),
                            ChatToolCall("s3_b2", "ask_via_speaker", """{"roomId":"bedroom","shortPrompt":"客厅空调已经关好了"}"""),
                            ChatToolCall("s3_b3", "ask_via_speaker", """{"roomId":"bedroom","shortPrompt":"重复再说一遍关好了"}"""),
                            ChatToolCall("s3_b4", "notify_owner", """{"severity":"IMPORTANT","title":"客厅空调关闭","body":"已关好"}"""),
                        ),
                    )
                    else -> ChatCompletionResponse(
                        modelUsed = "gpt-6.1-terra",
                        content = "客厅空调已经关好了。",
                        toolCalls = emptyList(),
                    )
                }
            }
        }
        val harnessB = ButlerHarness(
            engine = engine,
            llmBackend = doubleSpeakBackend,
            voiceReplySpeakerHandler = { room, text ->
                if (room == "bedroom") {
                    spokenCalls.add(room to text)
                    com.miloco.core.domain.SpeakerSpeakResult(spoken = true, actualRoomId = room)
                } else {
                    com.miloco.core.domain.SpeakerSpeakResult(spoken = false, actualRoomId = null)
                }
            },
        )
        harnessB.askButler(
            userRequest = "把客厅空调关了",
            callerRole = MemberRole.MEMBER,
            inputChannel = ButlerInputChannel.VOICE_CAMERA,
            sourceRoomId = "bedroom",
            nowMs = t0 + 10_000L,
        )
        assertEquals(1, spokenCalls.size, "Shared 1-utterance/turn routine budget MUST cap TTS to strictly 1 utterance across ask_via_speaker + notify_owner")
        assertEquals("bedroom", spokenCalls.first().first)
        assertTrue(secondSpeakerResults.any { it.startsWith("SPEECH_BUDGET_REACHED") }, "2nd ask_via_speaker in same turn must hit SPEECH_BUDGET_REACHED")

        // 3. Pure info query ("今天天气怎么样", no device action) -> quiet fallback speaks ONCE in sourceRoomId!
        val queryBackend = object : InferenceBackend {
            override val backendName: String = "gpt-6.1-terra"
            override val supportsVision: Boolean = true
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse = ChatCompletionResponse(
                modelUsed = "gpt-6.1-terra",
                content = "今天天气晴朗，最高 24 度。",
                toolCalls = emptyList(),
            )
        }
        val harnessC = ButlerHarness(
            engine = engine,
            llmBackend = queryBackend,
            voiceReplySpeakerHandler = { room, text ->
                spokenCalls.add(room to text)
                com.miloco.core.domain.SpeakerSpeakResult(spoken = true, actualRoomId = room)
            },
        )
        harnessC.askButler(
            userRequest = "今天天气怎么样",
            callerRole = MemberRole.MEMBER,
            inputChannel = ButlerInputChannel.VOICE_CAMERA,
            sourceRoomId = "bedroom",
            nowMs = t0 + 20_000L,
        )
        assertEquals(2, spokenCalls.size, "Pure info query over VOICE_CAMERA without tool calls must speak answer via fallback")
        assertTrue(spokenCalls.last().second.contains("最高 24 度"))

        // 4. Strict room match: target room without online speaker MUST fail gracefully without spilling into another room!
        var stepD = 0
        var unavailableMsg = ""
        val strictBackend = object : InferenceBackend {
            override val backendName: String = "gpt-6.1-terra"
            override val supportsVision: Boolean = true
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                stepD += 1
                request.messages.lastOrNull { it.role == ChatRole.TOOL && it.toolName == "ask_via_speaker" }?.let {
                    unavailableMsg = it.content
                }
                return if (stepD == 1) {
                    ChatCompletionResponse(
                        modelUsed = "gpt-6.1-terra",
                        content = "",
                        toolCalls = listOf(ChatToolCall("s3_d1", "ask_via_speaker", """{"roomId":"kitchen","shortPrompt":"饭热好了"}""")),
                    )
                } else {
                    ChatCompletionResponse(modelUsed = "gpt-6.1-terra", content = "ok", toolCalls = emptyList())
                }
            }
        }
        val harnessD = ButlerHarness(
            engine = engine,
            llmBackend = strictBackend,
            voiceReplySpeakerHandler = { room, _ ->
                com.miloco.core.domain.SpeakerSpeakResult(spoken = false, actualRoomId = null)
            },
        )
        harnessD.runWakeTurn(WakeReason.ManualTick, nowMs = t0 + 30_000L)
        assertTrue(unavailableMsg.startsWith("SPEAKER_UNAVAILABLE"), "Missing target-room speaker must return SPEAKER_UNAVAILABLE without cross-room spill: $unavailableMsg")
        assertEquals(2, spokenCalls.size)

        // 5. /init slash command expands to tailored onboarding interview (fresh -> incremental), preserves clean userPrompt,
        // and update_household_profile persists v5 relationTag + appearanceNotes!
        val capturedInitPrompts = ArrayList<String>()
        var initCall = 0
        val initBackend = object : InferenceBackend {
            override val backendName: String = "gpt-6.1-terra"
            override val supportsVision: Boolean = false
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                initCall += 1
                capturedInitPrompts.add(request.messages.last().content)
                return when (initCall) {
                    1 -> ChatCompletionResponse(
                        modelUsed = "gpt-6.1-terra",
                        content = "你好呀，我是新来的家庭管家！先聊聊家里常住谁、有没有常来的朋友吧？",
                    )
                    2 -> ChatCompletionResponse(
                        modelUsed = "gpt-6.1-terra",
                        content = "",
                        toolCalls = listOf(
                            ChatToolCall(
                                "init_prof_1",
                                "update_household_profile",
                                """{"addMemberName":"阿明","addMemberNickname":"阿明","addMemberRole":"GUEST","addMemberRelationTag":"常客朋友","addMemberAppearanceNotes":"戴黑框眼镜"}""",
                            ),
                        ),
                    )
                    else -> ChatCompletionResponse(
                        modelUsed = "gpt-6.1-terra",
                        content = "记住阿明啦，戴黑框眼镜的常客朋友！",
                    )
                }
            }
        }
        // Seed auto-synced Mi Home city location ONLY -> /init MUST still start in fresh mode (not incremental!)
        store.setKv(
            ButlerHarness.KV_HOUSEHOLD_PROFILE,
            com.miloco.core.domain.HouseholdProfile(locationCity = "杭州", locationSource = "miot"),
        )
        val initHarness = ButlerHarness(engine = engine, llmBackend = initBackend)
        val epInitFresh = initHarness.askButler("/init", callerRole = MemberRole.ADMIN, nowMs = t0 + 40_000L)
        assertEquals("/init", epInitFresh.userPrompt, "Clean slash command must be preserved on EpisodeRecord.userPrompt")
        assertTrue(capturedInitPrompts[0].contains("家庭管家入职/初始化建档引导") && !capturedInitPrompts[0].contains("当前已有档案"))
        assertTrue(
            !store.listSessionTurns().last().userDeltaText.contains("家庭管家入职/初始化建档引导"),
            "Expanded /init interview instructions must NOT be persisted into Layer-3a session_turns",
        )

        initHarness.askButler("阿明是我常来的朋友，戴黑框眼镜", callerRole = MemberRole.ADMIN, nowMs = t0 + 45_000L)
        val savedProf = store.getKv<com.miloco.core.domain.HouseholdProfile>(ButlerHarness.KV_HOUSEHOLD_PROFILE)
        val aming = savedProf?.members?.firstOrNull { it.name == "阿明" }
        assertEquals("常客朋友", aming?.relationTag)
        assertEquals("戴黑框眼镜", aming?.appearanceNotes)

        // Running /initialize again MUST recognize existing profile and switch to incremental mode!
        val epInitIncr = initHarness.askButler("/initialize 补充作息", callerRole = MemberRole.ADMIN, nowMs = t0 + 50_000L)
        assertEquals("/initialize 补充作息", epInitIncr.userPrompt)
        assertTrue(capturedInitPrompts.last().contains("当前已有档案") && capturedInitPrompts.last().contains("阿明"))

        store.close()
    }

    @Test
    fun directChatPromptCapsEventFloodMarksOfflineDevicesAndSummarizesActiveOnDevices() = runTest {
        val store = MilocoStore.openInMemory()
        val devices = listOf(
            com.miloco.core.domain.DeviceInfo(
                id = "sw_bed",
                name = "小米智能开关（三开）",
                roomId = "bedroom",
                category = com.miloco.core.domain.DeviceCategory.POWER_PLUG,
                online = true,
                properties = mapOf(
                    "on" to JsonPrimitive(true),
                    "switch_1" to JsonPrimitive(true),
                    "switch_2" to JsonPrimitive(false),
                ),
                propertyLabels = mapOf("switch_1" to "射灯", "switch_2" to "小灯"),
            ),
            com.miloco.core.domain.DeviceInfo(
                id = "purifier_bed",
                name = "主卧空气净化器",
                roomId = "bedroom",
                category = com.miloco.core.domain.DeviceCategory.POWER_PLUG,
                online = true,
                properties = mapOf("on" to JsonPrimitive(false), "pm25" to JsonPrimitive(11)),
            ),
            com.miloco.core.domain.DeviceInfo(
                id = "cam_bed_off",
                name = "主卧全景",
                roomId = "bedroom",
                category = com.miloco.core.domain.DeviceCategory.CAMERA,
                online = false,
                properties = mapOf("on" to JsonPrimitive(true)),
            ),
            com.miloco.core.domain.DeviceInfo(
                id = "sensor_lr",
                name = "温湿度计3 mini",
                roomId = "living_room",
                category = com.miloco.core.domain.DeviceCategory.CLIMATE_SENSOR,
                online = true,
                properties = mapOf("temperature" to JsonPrimitive(25.8), "humidity" to JsonPrimitive(87)),
            ),
            com.miloco.core.domain.DeviceInfo(
                id = "oven_k",
                name = "米家智能微蒸烤一体机",
                roomId = "kitchen",
                category = com.miloco.core.domain.DeviceCategory.KITCHEN_APPLIANCE,
                online = true,
                properties = mapOf("target_temp" to JsonPrimitive(120), "appliance_temp" to JsonPrimitive(69)),
            ),
        )
        val t0 = 1_700_500_000_000L
        val engine = MilocoEngine.createWithMock(store)
        engine.swapDriver(com.miloco.core.domain.MockHomeDriver(devices), nowMs = t0)
        val noisyTimeline = (1..120).map { seq ->
            val isUrgent = seq == 3
            val isSafety = seq == 5
            com.miloco.core.domain.TimelineEntry(
                ingestSeq = seq.toLong(),
                eventTimeMs = t0 + seq * 1_000L,
                roomId = "bedroom",
                modality = com.miloco.core.domain.Modality.IOT_STATE,
                salience = when {
                    isSafety -> com.miloco.core.domain.Salience.SAFETY_ALERT
                    isUrgent -> com.miloco.core.domain.Salience.URGENT
                    else -> com.miloco.core.domain.Salience.PASSIVE
                },
                text = when {
                    isSafety -> "厨房燃气告警触发 #5"
                    isUrgent -> "门锁异常开启 #3"
                    else -> "传感器抖动事件 #$seq"
                },
                isLookbackContext = false,
            )
        }
        val packet = com.miloco.core.domain.FusedContextPacket(
            wakeId = "wake_flood_test",
            createdAtMs = t0 + 125_000L,
            reason = com.miloco.core.domain.WakeReason.ImmediateWake(listOf(120L)),
            lookbackFromSeq = 1L,
            butlerFromSeq = 1L,
            toSeq = 120L,
            houseMode = HouseMode.HOME,
            primaryRooms = listOf("bedroom"),
            timeline = noisyTimeline,
            selectedKeyframes = emptyList(),
            primaryRoomSnapshots = emptyList(),
            otherRoomSummaries = emptyList(),
            identityPriors = emptyList(),
            activeCooldowns = emptyList(),
            renderedPromptPreview = "",
        )

        val assembled = PromptAssembler.assembleContinuousSession(
            world = engine.worldSummary(),
            memories = emptyList(),
            handoverBriefing = null,
            priorSessionTurns = emptyList(),
            resumedWatchEpisode = null,
            packet = packet,
            directUserRequest = "哪些设备是开着的？",
            visionCaptions = emptyList(),
            activeCooldowns = emptyList(),
            nowMs = t0 + 130_000L,
        )
        val delta = assembled.currentTurnUserDelta
        assertTrue(!delta.contains("传感器抖动事件 #1\n"), "Direct chat must cap 120-event flood to recent tail")
        assertTrue(delta.contains("门锁异常开启 #3"), "URGENT event before passive sensor burst must NEVER be dropped")
        assertTrue(delta.contains("厨房燃气告警触发 #5"), "SAFETY_ALERT event before passive sensor burst must NEVER be dropped")
        assertTrue(delta.contains("传感器抖动事件 #120"), "Most recent event must be preserved")
        assertTrue(delta.contains("主卧全景[cam_bed_off](离线)"), "Offline devices must be explicitly labeled as 离线")
        val activeLine = delta.lines().firstOrNull { it.startsWith("当前已开启设备(on=true") }
        assertTrue(activeLine != null, "Direct chat snapshot must include active devices summary")
        val activeValues = activeLine!!.substringAfter(": ")
        assertTrue("主卧·小米智能开关（三开）(射灯)" in activeValues, "Active labeled sub-switch must appear: $activeValues")
        assertTrue("主卧空气净化器" !in activeValues, "Standby purifier (on=false) must NOT be listed as on")
        assertTrue("主卧全景" !in activeValues, "Offline camera must NOT be listed as on")
        assertTrue("温湿度计" !in activeValues, "Passive thermometer must NOT be listed as on")
        assertTrue("微蒸烤" !in activeValues, "Idle oven without on=true must NOT be listed as on")

        store.close()
    }

    @Test
    fun ambientVoiceAndReminderInstantFinishAfterAskViaSpeakerSavesRedundantStep2() = runTest {
        val store = MilocoStore.openInMemory()
        val engine = MilocoEngine.createWithMock(store)
        val t0 = 1_760_000_000_000L

        var llmCalls = 0
        val backend = object : InferenceBackend {
            override val backendName: String = "local:scripted-fast-finish"
            override val supportsVision: Boolean = false
            override val supportsAudio: Boolean = false
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                llmCalls += 1
                val spoken = if (llmCalls == 1) "客厅现在 25 度。" else "十点啦，记得吃维生素。"
                return ChatCompletionResponse(
                    modelUsed = backendName,
                    content = "",
                    toolCalls = listOf(
                        ChatToolCall(
                            id = "call_spk_$llmCalls",
                            name = "ask_via_speaker",
                            argumentsJson = """{"roomId":"living_room","shortPrompt":"$spoken"}""",
                        ),
                    ),
                    finishReason = "tool_calls",
                )
            }
        }
        val harness = ButlerHarness(
            engine = engine,
            llmBackend = backend,
            riskRouter = RiskRouter(store = store, verifierBackend = backend),
            voiceReplySpeakerHandler = { roomId, _ ->
                com.miloco.core.domain.SpeakerSpeakResult(spoken = true, actualRoomId = roomId)
            },
        )

        val voiceEp = harness.askButler(
            userRequest = "管家，客厅现在多少度？",
            callerRole = MemberRole.MEMBER,
            nowMs = t0 + 1_000L,
            inputChannel = com.miloco.core.domain.ButlerInputChannel.AMBIENT_AUDIO,
            sourceRoomId = "living_room",
        )
        assertEquals(1, llmCalls, "AMBIENT_AUDIO must finish immediately after ask_via_speaker succeeds (no redundant Step 2)")
        assertEquals(TurnDecision.ACTED, voiceEp.decision)
        assertEquals("客厅现在 25 度。", voiceEp.auditSummary)

        val reminder = com.miloco.core.domain.ScheduledReminder(
            reminderId = "rem_fast_1",
            title = "吃维生素",
            instruction = "十点啦，记得吃维生素。",
            roomId = "living_room",
            nextTriggerAtMs = t0 + 2_000L,
            createdAtMs = t0,
            updatedAtMs = t0,
        )
        val bgEp = harness.runWakeTurn(
            reason = com.miloco.core.domain.WakeReason.PeriodicTick,
            triggeredReminder = reminder,
            nowMs = t0 + 2_000L,
        )
        assertEquals(2, llmCalls, "Real scheduled reminder runWakeTurn must also finish in 1 step after ask_via_speaker")
        assertEquals(TurnDecision.ACTED, bgEp.decision)
        assertEquals("十点啦，记得吃维生素。", bgEp.auditSummary)

        // When speakerAskHandler returns RESIDENT_REPLIED:, harness MUST NOT skip Step 2!
        var interactiveSteps = 0
        val interactiveBackend = object : InferenceBackend {
            override val backendName: String = "local:scripted-interactive"
            override val supportsVision: Boolean = false
            override val supportsAudio: Boolean = false
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                interactiveSteps += 1
                return if (interactiveSteps == 1) {
                    ChatCompletionResponse(
                        modelUsed = backendName,
                        content = "",
                        toolCalls = listOf(
                            ChatToolCall(
                                id = "call_ask_1",
                                name = "ask_via_speaker",
                                argumentsJson = """{"roomId":"living_room","shortPrompt":"需要把客厅灯关了吗？"}""",
                            ),
                        ),
                        finishReason = "tool_calls",
                    )
                } else {
                    ChatCompletionResponse(
                        modelUsed = backendName,
                        content = "收到住户回复，保持客厅灯开启。",
                        toolCalls = emptyList(),
                        finishReason = "stop",
                    )
                }
            }
        }
        val interactiveHarness = ButlerHarness(
            engine = engine,
            llmBackend = interactiveBackend,
            riskRouter = RiskRouter(store = store, verifierBackend = interactiveBackend),
            speakerAskHandler = { _, _ -> "不用关，我还在看书" },
        )
        val replyEp = interactiveHarness.askButler(
            userRequest = "管家，问下客厅要不要关灯",
            callerRole = MemberRole.MEMBER,
            nowMs = t0 + 3_000L,
            inputChannel = com.miloco.core.domain.ButlerInputChannel.AMBIENT_AUDIO,
            sourceRoomId = "living_room",
        )
        assertEquals(2, interactiveSteps, "RESIDENT_REPLIED must continue to Step 2 so model processes resident's answer")
        assertTrue("保持客厅灯开启" in replyEp.auditSummary, "Step 2 reply must be preserved, got: ${replyEp.auditSummary}")

        store.close()
    }

    @Test
    fun emptyPostToolEogAfterControlDeviceFinishesCleanlyAsActed() = runTest {
        val store = MilocoStore.openInMemory()
        val engine = MilocoEngine.createWithMock(store)
        val t0 = 1_760_000_000_000L

        var step = 0
        val backend = object : InferenceBackend {
            override val backendName: String = "local:scripted-eog"
            override val supportsVision: Boolean = false
            override val supportsAudio: Boolean = false
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                step += 1
                return if (step == 1) {
                    ChatCompletionResponse(
                        modelUsed = backendName,
                        content = "",
                        toolCalls = listOf(
                            ChatToolCall(
                                id = "call_ctrl_1",
                                name = "control_device",
                                argumentsJson = """{"deviceId":"light_living","property":"on","value":false,"reason":"关客厅灯"}""",
                            ),
                        ),
                        finishReason = "tool_calls",
                    )
                } else {
                    ChatCompletionResponse(
                        modelUsed = backendName,
                        content = "",
                        toolCalls = emptyList(),
                        finishReason = "stop",
                    )
                }
            }
        }
        val harness = ButlerHarness(
            engine = engine,
            llmBackend = backend,
            riskRouter = RiskRouter(store = store, verifierBackend = backend),
            voiceReplySpeakerHandler = { roomId, _ ->
                com.miloco.core.domain.SpeakerSpeakResult(spoken = true, actualRoomId = roomId)
            },
        )

        val ep = harness.askButler(
            userRequest = "管家，关客厅灯",
            callerRole = MemberRole.MEMBER,
            nowMs = t0 + 1_000L,
            inputChannel = com.miloco.core.domain.ButlerInputChannel.AMBIENT_AUDIO,
            sourceRoomId = "living_room",
        )
        assertEquals(TurnDecision.ACTED, ep.decision)
        assertTrue(ep.actionsTaken.isNotEmpty(), "Action must be recorded")
        assertTrue("已为您办妥" in ep.auditSummary, "Empty post-tool EOG must synthesize confirmation, got: ${ep.auditSummary}")

        // Pending irreversible approval + empty EOG MUST NOT falsely claim "已为您办妥"!
        var lockStep = 0
        val lockBackend = object : InferenceBackend {
            override val backendName: String = "local:scripted-lock-eog"
            override val supportsVision: Boolean = false
            override val supportsAudio: Boolean = false
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                lockStep += 1
                return if (lockStep == 1) {
                    ChatCompletionResponse(
                        modelUsed = backendName,
                        content = "",
                        toolCalls = listOf(
                            ChatToolCall(
                                id = "call_lock_1",
                                name = "control_device",
                                argumentsJson = """{"deviceId":"lock_front","property":"locked","value":false,"reason":"开门"}""",
                            ),
                        ),
                        finishReason = "tool_calls",
                    )
                } else {
                    ChatCompletionResponse(
                        modelUsed = backendName,
                        content = "",
                        toolCalls = emptyList(),
                        finishReason = "stop",
                    )
                }
            }
        }
        val lockHarness = ButlerHarness(
            engine = engine,
            llmBackend = lockBackend,
            riskRouter = RiskRouter(store = store, verifierBackend = lockBackend),
        )
        val lockEp = lockHarness.askButler(
            userRequest = "帮我把入户大门打开",
            callerRole = MemberRole.ADMIN,
            nowMs = t0 + 2_000L,
        )
        assertEquals(TurnDecision.AWAITING_APPROVAL, lockEp.decision)
        assertTrue("已为您办妥" !in lockEp.auditSummary, "Pending approval must NEVER claim 已为您办妥: ${lockEp.auditSummary}")
        assertTrue("核身确认" in lockEp.auditSummary, "Pending approval fallback must explain pending verification: ${lockEp.auditSummary}")

        store.close()
    }

    @Test
    fun clearAndCompactSlashCommandsWorkWithRbacAndPreserveLongTermMemories() = runTest {
        val store = MilocoStore.openInMemory()
        val engine = MilocoEngine.createWithMock(store)
        val t0 = 1_760_000_000_000L

        // Seed long-term directive + active reminder + active semantic watch
        store.saveMemoryEntry(
            com.miloco.core.domain.MemoryEntry(
                memoryId = "dir_keep_1",
                tier = com.miloco.core.domain.MemoryTier.OVERRIDE_CONSTRAINT,
                sourceKind = com.miloco.core.domain.MemorySourceKind.USER_TOLD,
                content = "晚上十点后别开客厅大灯",
                updatedAtMs = t0,
            ),
        )
        store.saveScheduledReminder(
            com.miloco.core.domain.ScheduledReminder(
                reminderId = "rem_keep_1",
                title = "睡前吃维生素",
                instruction = "提醒吃维生素",
                hour = 22,
                minute = 0,
                nextTriggerAtMs = t0 + 3_600_000L,
                createdAtMs = t0,
                updatedAtMs = t0,
            ),
        )

        var llmCalls = 0
        val seenUserDeltas = mutableListOf<String>()
        val backend = object : InferenceBackend {
            override val backendName: String = "local:scripted-slash"
            override val supportsVision: Boolean = false
            override val supportsAudio: Boolean = false
            override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
                llmCalls += 1
                seenUserDeltas.add(request.messages.last { it.role == ChatRole.USER }.content)
                return ChatCompletionResponse(
                    modelUsed = backendName,
                    content = "收到第 $llmCalls 句。",
                    finishReason = "stop",
                )
            }
        }
        val harness = ButlerHarness(
            engine = engine,
            llmBackend = backend,
            riskRouter = RiskRouter(store = store, verifierBackend = backend),
        )

        // Generate 4 real turns
        repeat(4) { i ->
            harness.askButler("你好第 ${i + 1} 轮", callerRole = MemberRole.ADMIN, nowMs = t0 + (i + 1) * 1_000L)
        }
        assertEquals(4, store.listSessionTurns().size)
        // Ephemeral Layer-3b must inject active reminders into currentTurnUserDelta, NEVER into persisted session_turns!
        assertTrue("当前已启用定时提醒: 睡前吃维生素[rem_keep_1]" in seenUserDeltas.last())
        assertTrue(store.listSessionTurns().none { "当前已启用定时提醒:" in it.userDeltaText })

        // CHILD / AMBIENT_AUDIO must be denied /clear and /compact!
        val childDeny = harness.askButler("/clear", callerRole = MemberRole.CHILD, nowMs = t0 + 5_000L)
        assertEquals(TurnDecision.NO_OP, childDeny.decision)
        assertEquals(4, store.listSessionTurns().size)
        assertEquals(4, llmCalls, "Slash command must not invoke LLM")

        val ambientDeny = harness.askButler(
            "/compact",
            callerRole = MemberRole.MEMBER,
            inputChannel = com.miloco.core.domain.ButlerInputChannel.AMBIENT_AUDIO,
            nowMs = t0 + 6_000L,
        )
        assertEquals(TurnDecision.NO_OP, ambientDeny.decision)
        assertEquals(4, store.listSessionTurns().size)

        // ADMIN /compact compacts 4 -> 2 turns and writes HandoverBriefing (preserving user requests!)
        val compactEp = harness.askButler("/compact", callerRole = MemberRole.ADMIN, nowMs = t0 + 7_000L)
        assertEquals(TurnDecision.ACTED, compactEp.decision)
        assertEquals("system:slash-command", compactEp.modelUsed)
        assertEquals(2, store.listSessionTurns().size)
        val briefing = store.getHandoverBriefing()
        assertTrue(briefing != null && "你好第 1 轮" in briefing.timelineHighlights, "Briefing must preserve user facts: ${briefing?.timelineHighlights}")
        assertEquals(5, llmCalls, "Authorized /compact must attempt one semantic pass before falling back on plain text")

        // ADMIN /clear clears remaining session_turns + handover_briefing while preserving directives & reminders!
        val clearEp = harness.askButler("/clear", callerRole = MemberRole.ADMIN, nowMs = t0 + 8_000L)
        assertEquals(TurnDecision.ACTED, clearEp.decision)
        assertEquals(0, store.listSessionTurns().size)
        assertEquals(null, store.getHandoverBriefing())
        assertTrue(store.listMemories(nowMs = t0 + 9_000L).any { it.memoryId == "dir_keep_1" })
        assertTrue(store.listScheduledReminders().any { it.reminderId == "rem_keep_1" })
        assertEquals(5, llmCalls, "/clear must not invoke LLM")

        store.close()
    }
}
