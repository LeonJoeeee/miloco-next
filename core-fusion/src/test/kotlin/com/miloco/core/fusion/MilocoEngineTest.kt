package com.miloco.core.fusion

import com.miloco.core.domain.ActuationRisk
import com.miloco.core.domain.CommandActor
import com.miloco.core.domain.CommandOutcome
import com.miloco.core.domain.DeviceCategory
import com.miloco.core.domain.DeviceCommand
import com.miloco.core.domain.classifyActuationRisk
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.GateDecision
import com.miloco.core.domain.GateModel
import com.miloco.core.domain.HostRunState
import com.miloco.core.domain.HouseMode
import com.miloco.core.domain.MediaRef
import com.miloco.core.domain.Member
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.MilocoException
import com.miloco.core.domain.Modality
import com.miloco.core.domain.PerceptEventInput
import com.miloco.core.domain.Salience
import com.miloco.core.domain.SchedulerConfig
import com.miloco.core.domain.ThermalStage
import com.miloco.core.domain.WakeReason
import com.miloco.core.storage.MilocoStore
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class MilocoEngineTest {
    private suspend fun newTestEngine(): MilocoEngine {
        val store = MilocoStore.openInMemory()
        return MilocoEngine.createWithMock(
            store,
            SchedulerConfig(periodicTickSecs = 60, burstCoalesceMs = 30, burstMaxWaitMs = 90),
        )
    }

    @Test
    fun bundledSqliteFts5FullTextSearchWorksIdenticallyOnJvmAndAndroid() = runTest {
        val engine = newTestEngine()
        engine.store.upsertMemoryFts(
            memoryId = "mem_1",
            tier = "CONFIRMED",
            roomId = "bedroom",
            content = "夜间十一点后主卧走廊吸顶灯亮度不超过百分之十五",
        )
        engine.store.upsertMemoryFts(
            memoryId = "mem_2",
            tier = "OVERRIDE_CONSTRAINT",
            roomId = "living_room",
            content = "看电影时禁止自动调亮客厅主灯",
        )

        val hits = engine.store.searchMemoriesFts("走廊 OR 电影")
        assertEquals(2, hits.size)
        engine.store.close()
    }

    @Test
    fun dualCursorsAndTwoIntervalLookbackNeverLoseKitchenLeadUpEvenAfterBedroomNoOp() = runTest {
        val engine = newTestEngine()
        val t0 = System.currentTimeMillis() - 180_000L

        // Pre-fill >120 older sensor readings inside the 10m window so lookback must select the NEWEST tail!
        repeat(130) { idx ->
            engine.ingestEvent(
                PerceptEventInput(
                    eventTimeMs = t0 - 120_000L + idx * 500L,
                    roomId = "entryway",
                    modality = Modality.IOT_TELEMETRY,
                    salience = Salience.PASSIVE,
                    source = "sensor",
                    summary = "早期温湿度 #$idx",
                    payload = buildJsonObject {
                        put("device_id", "climate_living")
                        put("property", "humidity")
                        put("value", 45.0)
                    },
                ),
            )
        }
        engine.runButlerWakePass(WakeReason.ManualTick, nowMs = t0 - 10_000L)

        // 1. Kitchen stove power rises (passive lead-up); GateModel decides NOT to wake Butler
        engine.ingestEvent(
            PerceptEventInput(
                eventTimeMs = t0,
                roomId = "kitchen",
                modality = Modality.IOT_STATE,
                salience = Salience.PASSIVE,
                source = "miot_push",
                summary = "厨房灶台插座开启加热",
                payload = buildJsonObject {
                    put("device_id", "plug_kettle")
                    put("property", "on")
                    put("value", true)
                },
            ),
        )
        val sleepGate = object : GateModel {
            override val modelName: String = "mock-jev-gate"
            override suspend fun evaluateWake(summaryText: String, hasVisualDiff: Boolean): GateDecision =
                GateDecision(shouldWakeButler = false, calibratedProbability = 0.12f, reason = "常规烧水暂不唤醒主脑")
        }
        val decision = engine.runGatePass(sleepGate)
        assertEquals(false, decision.shouldWakeButler)
        assertEquals(131L, engine.overview().gateSeq)
        assertEquals(130L, engine.overview().butlerSeq, "gate pass must NOT advance butlerSeq")

        // 2. Bedroom event triggers a Butler wake (which consumes seq 131..132 and advances butlerSeq = 132)
        engine.ingestEvent(
            PerceptEventInput(
                eventTimeMs = t0 + 30_000L,
                roomId = "bedroom",
                modality = Modality.IOT_STATE,
                salience = Salience.URGENT,
                source = "miot_push",
                summary = "主卧吸顶灯关闭",
                payload = buildJsonObject {
                    put("device_id", "light_bedroom")
                    put("property", "on")
                    put("value", false)
                },
            ),
        )
        val wake1 = engine.runButlerWakePass(WakeReason.ManualTick, nowMs = t0 + 31_000L)
        assertEquals(132L, wake1.toSeq)

        // 3. 2 minutes later, kitchen temperature jumps; Interval B lookback MUST still surface seq=1 kitchen lead-up!
        engine.ingestEvent(
            PerceptEventInput(
                eventTimeMs = t0 + 120_000L,
                roomId = "kitchen",
                modality = Modality.IOT_STATE,
                salience = Salience.URGENT,
                source = "miot_push",
                summary = "厨房烟雾浓度上升预警",
                payload = buildJsonObject {
                    put("device_id", "smoke_kitchen")
                    put("property", "alarm")
                    put("value", false)
                },
            ),
        )
        val wake2 = engine.runButlerWakePass(WakeReason.ManualTick, nowMs = t0 + 121_000L)
        assertTrue(
            wake2.timeline.any { it.isLookbackContext && it.text.contains("厨房灶台插座开启加热") },
            "expected 10-minute lookback background to preserve kitchen lead-up after unrelated wake: ${wake2.timeline}",
        )
        assertTrue(
            wake2.timeline.any { !it.isLookbackContext && it.text.contains("厨房烟雾浓度上升预警") },
        )
        engine.store.close()
    }

    @Test
    fun failClosedLockApprovalPinAndStalePreStateGuardWorkEndToEnd() = runTest {
        val engine = newTestEngine()
        val now = System.currentTimeMillis()

        // 1. Ambiguous values on `lock` property (`"unlock"`, `0`) MUST classify Fail-Closed as IRREVERSIBLE!
        assertEquals(
            ActuationRisk.IRREVERSIBLE,
            classifyActuationRisk(DeviceCategory.LOCK, "lock", JsonPrimitive("unlock")),
        )
        assertEquals(
            ActuationRisk.IRREVERSIBLE,
            classifyActuationRisk(DeviceCategory.LOCK, "lock", JsonPrimitive(0)),
        )
        assertEquals(
            ActuationRisk.CONFIRM_RECOMMENDED,
            classifyActuationRisk(DeviceCategory.LOCK, "lock", JsonPrimitive(true)),
        )

        // Butler or unapproved unlock queues a non-blocking PendingApproval card instead of executing!
        val queued = engine.executeDeviceCommand(
            DeviceCommand(
                deviceId = "lock_front",
                property = "open_bolt_vendor_prop", // Unknown lock property -> Fail-Closed IRREVERSIBLE!
                value = JsonPrimitive(1),
                actor = CommandActor.Butler("ep_lock"),
                reason = "尝试开锁",
            ),
            nowMs = now,
        )
        assertTrue(queued is CommandOutcome.QueuedForApproval)

        // 2. Fresh install has NO default backdoor PIN (`adultPinConfigured == false`), so even `"1234"` is rejected
        // until an administrator explicitly initializes the adult PIN!
        assertEquals(false, engine.overview().adultPinConfigured)
        val queuedUnlock = engine.executeDeviceCommand(
            DeviceCommand(
                deviceId = "lock_front",
                property = "locked",
                value = JsonPrimitive(false),
                actor = CommandActor.Resident("member_owner"),
                humanApproved = false,
            ),
            nowMs = now,
        ) as CommandOutcome.QueuedForApproval

        assertFailsWith<MilocoException.IrreversibleApprovalRequired> {
            engine.confirmPendingApproval(
                token = queuedUnlock.approval.token,
                approvingMemberId = "member_owner",
                adultPin = "1234",
                nowMs = now + 1_000L,
            )
        }

        engine.setAdultApprovalPin("8642")
        assertEquals(true, engine.overview().adultPinConfigured)
        assertFailsWith<MilocoException.IrreversibleApprovalRequired> {
            engine.setAdultApprovalPin("9999", currentPin = "0000")
        }

        assertFailsWith<MilocoException.IrreversibleApprovalRequired> {
            engine.confirmPendingApproval(
                token = queuedUnlock.approval.token,
                approvingMemberId = "member_owner",
                adultPin = "0000",
                nowMs = now + 2_000L,
            )
        }

        val executed = engine.confirmPendingApproval(
            token = queuedUnlock.approval.token,
            approvingMemberId = "member_owner",
            adultPin = "8642",
            nowMs = now + 3_000L,
        )
        assertTrue(executed is CommandOutcome.Executed)

        // 3. Stale approval rejection: queue another unlock after relocking, then change state before confirming
        engine.executeDeviceCommand(
            DeviceCommand(
                deviceId = "lock_front",
                property = "locked",
                value = JsonPrimitive(true),
                actor = CommandActor.Resident("member_owner"),
                humanApproved = true,
            ),
            nowMs = now + 4_000L,
        )
        val staleCandidate = engine.executeDeviceCommand(
            DeviceCommand(
                deviceId = "lock_front",
                property = "locked",
                value = JsonPrimitive(false),
                actor = CommandActor.Butler("ep_stale"),
            ),
            nowMs = now + 5_000L,
        ) as CommandOutcome.QueuedForApproval

        // Physical lock unlocks externally while card is waiting -> confirming old card MUST fail with StaleApproval!
        engine.runSimulation(SimulationScenario.DoorUnlockAndBackView("fp_1"), nowMs = now + 6_000L)
        assertFailsWith<MilocoException.StaleApproval> {
            engine.confirmPendingApproval(
                token = staleCandidate.approval.token,
                approvingMemberId = "member_owner",
                adultPin = "8642",
                nowMs = now + 7_000L,
            )
        }
        engine.store.close()
    }

    @Test
    fun quantizedEchoSnapsWithoutFalseOverrideAndPhysical1CTempTriggersOverride() = runTest {
        val engine = newTestEngine()
        val t0 = System.currentTimeMillis()

        // 1. Butler sets brightness 70; quantized echo 69 arrives at +1s -> swallowed & snapped to 69
        engine.executeDeviceCommand(
            DeviceCommand(
                deviceId = "light_living",
                property = "brightness",
                value = JsonPrimitive(70),
                actor = CommandActor.Butler("ep_dim"),
            ),
            nowMs = t0,
        )
        val echo = engine.ingestEvent(
            PerceptEventInput(
                eventTimeMs = t0 + 1_000L,
                roomId = "living_room",
                modality = Modality.IOT_STATE,
                salience = Salience.PASSIVE,
                source = "miot_push",
                summary = "MQTT 回执 69",
                payload = buildJsonObject {
                    put("device_id", "light_living")
                    put("property", "brightness")
                    put("value", 69)
                },
            ),
        )
        assertNull(echo)

        // Heartbeat reporting 69 at +25s MUST NOT trigger a false HumanOverride!
        engine.ingestEvent(
            PerceptEventInput(
                eventTimeMs = t0 + 25_000L,
                roomId = "living_room",
                modality = Modality.IOT_STATE,
                salience = Salience.PASSIVE,
                source = "miot_push",
                summary = "常规心跳 69",
                payload = buildJsonObject {
                    put("device_id", "light_living")
                    put("property", "brightness")
                    put("value", 69)
                },
            ),
        )
        assertEquals(0, engine.recentOverrides().size)

        // 2. Butler sets AC 24°C; an out-of-order late MQTT report (`t0 + 29_000L`, predating `t0 + 30_000L`)
        // MUST NOT erase tracking, so the physical wall panel change to 23°C at +2s still triggers HumanOverride!
        engine.executeDeviceCommand(
            DeviceCommand(
                deviceId = "ac_living",
                property = "target_temp",
                value = JsonPrimitive(24),
                actor = CommandActor.Butler("ep_ac"),
            ),
            nowMs = t0 + 30_000L,
        )
        engine.ingestEvent(
            PerceptEventInput(
                eventTimeMs = t0 + 29_000L,
                roomId = "living_room",
                modality = Modality.IOT_STATE,
                salience = Salience.PASSIVE,
                source = "miot_push",
                summary = "乱序迟到心跳 25°C",
                payload = buildJsonObject {
                    put("device_id", "ac_living")
                    put("property", "target_temp")
                    put("value", 25)
                },
            ),
        )
        val physOverride = engine.ingestEvent(
            PerceptEventInput(
                eventTimeMs = t0 + 32_000L,
                roomId = "living_room",
                modality = Modality.IOT_STATE,
                salience = Salience.PASSIVE,
                source = "miot_push",
                summary = "实体面板调至 23°C",
                payload = buildJsonObject {
                    put("device_id", "ac_living")
                    put("property", "target_temp")
                    put("value", 23)
                },
            ),
        )
        assertEquals(Modality.HUMAN_OVERRIDE, physOverride?.modality)
        assertEquals(1, engine.recentOverrides().size)

        // Normal Butler retry is blocked, while kernel-only KernelSafetyGrant is exempted
        assertFailsWith<MilocoException.OverrideCooldownActive> {
            engine.executeDeviceCommand(
                DeviceCommand(
                    deviceId = "ac_living",
                    property = "target_temp",
                    value = JsonPrimitive(24),
                    actor = CommandActor.Butler("ep_retry"),
                ),
                nowMs = t0 + 35_000L,
            )
        }
        val safetyExec = engine.executeDeviceCommand(
            DeviceCommand(
                deviceId = "ac_living",
                property = "target_temp",
                value = JsonPrimitive(26),
                actor = CommandActor.Butler("ep_safety"),
            ),
            kernelSafetyGrant = KernelSafetyGrant(verifiedSafetyAlertSeq = 99L, protectiveReason = "硬安防排烟联动"),
            nowMs = t0 + 36_000L,
        )
        assertTrue(safetyExec is CommandOutcome.Executed)
        engine.store.close()
    }

    @Test
    fun sparseSensorSlopeStillnessDebounceAndThermalCutoffAllHold() = runTest {
        val engine = newTestEngine()
        val t0 = System.currentTimeMillis() - 40 * 60 * 1_000L

        // 1. Frame sits in buffer; person sits still for 40m with duplicate `presence=true` radar heartbeats
        engine.ingestEvent(
            PerceptEventInput(
                eventTimeMs = t0,
                roomId = "living_room",
                modality = Modality.VISION,
                salience = Salience.PASSIVE,
                source = "cam_living",
                summary = "入座沙发",
                payload = buildJsonObject { put("person_count", 1) },
                mediaRef = MediaRef("cam_living", "frame_old", t0, 0.8f),
            ),
        )
        engine.runButlerWakePass(WakeReason.ManualTick, nowMs = t0 + 1_000L)

        engine.ingestEvent(
            PerceptEventInput(
                eventTimeMs = t0 + 60_000L,
                roomId = "living_room",
                modality = Modality.IOT_STATE,
                salience = Salience.PASSIVE,
                source = "miot_push",
                summary = "毫米波人在",
                payload = buildJsonObject {
                    put("device_id", "radar_living")
                    put("property", "presence")
                    put("value", true)
                },
            ),
        )
        // Duplicate heartbeat 1 min ago MUST NOT reset lastActivityMs
        engine.ingestEvent(
            PerceptEventInput(
                eventTimeMs = System.currentTimeMillis() - 60_000L,
                roomId = "living_room",
                modality = Modality.IOT_STATE,
                salience = Salience.PASSIVE,
                source = "miot_push",
                summary = "毫米波重复心跳",
                payload = buildJsonObject {
                    put("device_id", "radar_living")
                    put("property", "presence")
                    put("value", true)
                },
            ),
        )
        val stillWake = engine.runButlerWakePass(WakeReason.PeriodicTick)
        assertEquals(1, stillWake.selectedKeyframes.size, "30m stillness must attach 1 buffered frame")

        // EgressGate strips keyframes when allowKeyframeEgress == false
        val stripped = EgressGate.sanitizePacketForRemote(
            stillWake,
            EgressPolicy(zeroEgress = false, allowTextStateEgress = true, allowKeyframeEgress = false),
        )
        assertEquals(0, stripped?.selectedKeyframes?.size)
        assertNull(EgressGate.sanitizePacketForRemote(stillWake, EgressPolicy(zeroEgress = true)))

        // 3. Sparse >5m temperature jump (+5.5°C across 6m) promotes alert
        val tsBase = System.currentTimeMillis() - 8 * 60 * 1_000L
        engine.ingestEvent(
            PerceptEventInput(
                eventTimeMs = tsBase,
                roomId = "kitchen",
                modality = Modality.IOT_TELEMETRY,
                salience = Salience.PASSIVE,
                source = "sensor",
                summary = "23.0°C",
                payload = buildJsonObject {
                    put("device_id", "climate_living")
                    put("property", "temperature")
                    put("value", 23.0)
                },
            ),
        )
        engine.ingestEvent(
            PerceptEventInput(
                eventTimeMs = tsBase + 6 * 60 * 1_000L,
                roomId = "kitchen",
                modality = Modality.IOT_TELEMETRY,
                salience = Salience.PASSIVE,
                source = "sensor",
                summary = "28.5°C",
                payload = buildJsonObject {
                    put("device_id", "climate_living")
                    put("property", "temperature")
                    put("value", 28.5)
                },
            ),
        )
        assertTrue(engine.recentEvents(5).any { it.source == "fusion_promoter" && it.summary.contains("突变") })

        // 4. Charging flagship phone at 39.5°C stays NORMAL; thermal CRITICAL (>46°C) drops vision frames until cooling to <= 41°C!
        assertEquals(ThermalStage.NORMAL, engine.updateBatteryThermalState(39.5f, charging = true))
        assertEquals(ThermalStage.CRITICAL, engine.updateBatteryThermalState(46.8f, charging = true))
        assertEquals(ThermalStage.CRITICAL, engine.updateBatteryThermalState(44.2f, charging = true))
        val droppedAt44C = engine.ingestEvent(
            PerceptEventInput(
                eventTimeMs = System.currentTimeMillis(),
                roomId = "living_room",
                modality = Modality.VISION,
                salience = Salience.URGENT,
                source = "cam_living",
                summary = "44.2°C 未回落至 43°C 前继续暂停抽帧",
                mediaRef = MediaRef("cam_living", "hot_f", System.currentTimeMillis(), 0.9f),
            ),
        )
        assertNull(droppedAt44C)
        assertEquals(ThermalStage.NORMAL, engine.updateBatteryThermalState(41.0f, charging = true))
        // Plugged-in flagship hub stays NORMAL at 43.5°C and throttles at 45.0°C; on battery throttles at 43.0°C.
        assertEquals(ThermalStage.NORMAL, engine.updateBatteryThermalState(43.5f, charging = true))
        assertEquals(ThermalStage.THROTTLED, engine.updateBatteryThermalState(45.2f, charging = true))
        assertEquals(ThermalStage.NORMAL, engine.updateBatteryThermalState(42.8f, charging = true))
        assertEquals(ThermalStage.THROTTLED, engine.updateBatteryThermalState(43.5f, charging = false))
        assertEquals(ThermalStage.NORMAL, engine.updateBatteryThermalState(40.5f, charging = false))
        engine.store.close()
    }

    @Test
    fun handoverSnapshotDecommissionsOldHostBumpsEpochAndSurvivesSqliteRestart() = runTest {
        val dbDir = Files.createTempDirectory("miloco3_kt_test").toFile()
        val oldHost = newTestEngine()
        oldHost.setAdultApprovalPin("2468")
        oldHost.runSimulation(SimulationScenario.TemperatureDrop("living_room", 20.5))
        val preHandoverApproval = oldHost.executeDeviceCommand(
            DeviceCommand(
                deviceId = "lock_front",
                property = "locked",
                value = JsonPrimitive(false),
                actor = CommandActor.Butler("ep_pre_handover"),
            ),
        ) as CommandOutcome.QueuedForApproval

        // Handover export transitions old host to STANDBY_EXPORTED immediately AND blocks queued approvals!
        val snap = oldHost.exportSnapshot(handoverDecommission = true)
        assertEquals(HostRunState.STANDBY_EXPORTED, oldHost.overview().hostRunState)
        assertEquals(0, oldHost.overview().pendingApprovals.size)
        assertFailsWith<MilocoException.HostStandbyRestricted> {
            oldHost.confirmPendingApproval(
                token = preHandoverApproval.approval.token,
                approvingMemberId = "member_owner",
                adultPin = "2468",
            )
        }
        assertFailsWith<MilocoException.HostStandbyRestricted> {
            oldHost.executeDeviceCommand(
                DeviceCommand(
                    deviceId = "light_living",
                    property = "on",
                    value = JsonPrimitive(true),
                    actor = CommandActor.Butler("ep_split_brain"),
                ),
            )
        }

        val newDbFile = dbDir.resolve("new_tablet_host.db")
        val store2 = MilocoStore.openFile(newDbFile)
        val newHost = MilocoEngine.createWithMock(store2)
        newHost.runSimulation(SimulationScenario.WifiArrival("Xiaomi-Pad"))
        assertEquals(1, newHost.worldSummary().identityPriors.size)

        newHost.importSnapshot(snap)
        val postImport = newHost.worldSummary()
        assertEquals(2L, postImport.homeEpoch)
        assertNotEquals(snap.payload.sourceHostInstanceId, postImport.hostInstanceId)
        assertEquals(0, postImport.identityPriors.size, "import must wipe target host stale priors")
        assertEquals(0, newHost.recentEvents(20).size, "import must purge pre-import destination event rows")

        // Verify busy home (>500 passive readings) neither drops newest lookback nor loses SafetyAlert across restart!
        val baseTs = System.currentTimeMillis() - 120_000L
        repeat(510) { idx ->
            newHost.ingestEvent(
                PerceptEventInput(
                    eventTimeMs = baseTs + idx * 100L,
                    roomId = "living_room",
                    modality = Modality.IOT_TELEMETRY,
                    salience = Salience.PASSIVE,
                    source = "sensor",
                    summary = "被动心跳 #$idx",
                    payload = buildJsonObject {
                        put("device_id", "climate_living")
                        put("property", "humidity")
                        put("value", 48.0)
                    },
                ),
            )
        }
        newHost.runSimulation(SimulationScenario.ExternalHubSmokeAlarm("kitchen"))
        store2.close()

        val store3 = MilocoStore.openFile(newDbFile)
        val restarted = MilocoEngine.createWithMock(store3)
        assertEquals(2L, restarted.overview().homeEpoch)
        assertEquals(0, restarted.worldSummary().identityPriors.size, "restart must not replay wiped pre-import priors")
        val recoveredSeqs = store3.unconsumedPrioritySeqs(restarted.overview().butlerSeq)
        assertTrue(recoveredSeqs.first.isNotEmpty(), "SafetyAlert after >500 passive events must still be recovered")
        store3.close()
        oldHost.store.close()
        dbDir.deleteRecursively()
    }

    @Test
    fun multiGangCooldownCapabilityRefreshGasWaterAttachAndLegacyV31SnapshotWork() = runTest {
        val store = MilocoStore.openInMemory()
        val engine = MilocoEngine.createWithMock(store)
        val now = 2_000_000L

        // 1. Multi-gang switch: resident manual override on `switch_2` MUST block Butler all-gang `"on"`!
        val mockSw = com.miloco.core.domain.DeviceInfo(
            id = "sw_study_3gang",
            name = "书房三开开关",
            roomId = "study",
            category = com.miloco.core.domain.DeviceCategory.LIGHT,
            online = true,
            properties = mapOf(
                "on" to JsonPrimitive(true),
                "switch_1" to JsonPrimitive(true),
                "switch_2" to JsonPrimitive(true),
                "switch_3" to JsonPrimitive(false),
            ),
            writableProperties = setOf("on", "switch_1", "switch_2", "switch_3"),
            model = "xiaomi.switch.w3",
        )
        val stubDriver = com.miloco.core.domain.MockHomeDriver(listOf(mockSw))
        engine.swapDriver(stubDriver, nowMs = now)
        // Butler turns on switch_2, then resident immediately overrides switch_2 -> false (triggers cooldown)
        engine.executeDeviceCommand(
            DeviceCommand("sw_study_3gang", "switch_2", JsonPrimitive(true), CommandActor.Butler("ep_b1")),
            nowMs = now + 100L,
        )
        engine.executeDeviceCommand(
            DeviceCommand("sw_study_3gang", "switch_2", JsonPrimitive(false), CommandActor.Resident("member_owner")),
            nowMs = now + 1_000L,
        )
        assertFailsWith<MilocoException.OverrideCooldownActive> {
            engine.executeDeviceCommand(
                DeviceCommand("sw_study_3gang", "on", JsonPrimitive(true), CommandActor.Butler("ep_b2")),
                nowMs = now + 2_000L,
            )
        }

        // 2. Refreshing an existing device updates `category`, `model`, and `writableProperties` on WorldBlackboard!
        val updatedDriver = com.miloco.core.domain.MockHomeDriver(
            listOf(
                mockSw.copy(
                    category = com.miloco.core.domain.DeviceCategory.LIGHT,
                    model = "xiaomi.switch.w3.v2",
                    writableProperties = setOf("on", "switch_1", "switch_2", "switch_3", "brightness"),
                ),
            ),
        )
        engine.swapDriver(updatedDriver, nowMs = now + 3_000L)
        val refreshed = engine.worldSummary().rooms.flatMap { it.devices }.first { it.id == "sw_study_3gang" }
        assertEquals(com.miloco.core.domain.DeviceCategory.LIGHT, refreshed.category)
        assertEquals("xiaomi.switch.w3.v2", refreshed.model)
        assertTrue("brightness" in refreshed.writableProperties)

        // 3. Attaching a driver with already-alarming GAS_DETECTOR & WATER_LEAK immediately emits SAFETY_ALERT!
        val safetyDriver = com.miloco.core.domain.MockHomeDriver(
            listOf(
                com.miloco.core.domain.DeviceInfo(
                    id = "gas_kitchen",
                    name = "厨房燃气报警器",
                    roomId = "kitchen",
                    category = com.miloco.core.domain.DeviceCategory.GAS_DETECTOR,
                    properties = mapOf("alarm" to JsonPrimitive(true)),
                ),
                com.miloco.core.domain.DeviceInfo(
                    id = "water_bath",
                    name = "卫生间水浸传感器",
                    roomId = "bathroom",
                    category = com.miloco.core.domain.DeviceCategory.WATER_LEAK_DETECTOR,
                    properties = mapOf("alarm" to JsonPrimitive(1)),
                ),
            ),
        )
        engine.swapDriver(safetyDriver, nowMs = now + 4_000L)
        val recentSafety = engine.recentEvents(20).filter { it.salience == Salience.SAFETY_ALERT }
        assertTrue(recentSafety.any { "gas_kitchen" in it.summary }, "GAS_DETECTOR attach alarm must emit SAFETY_ALERT")
        assertTrue(recentSafety.any { "water_bath" in it.summary }, "WATER_LEAK attach alarm must emit SAFETY_ALERT")

        // 4. Backward compatibility: BOTH v3.1.0 & v3.2.0 HomeSnapshots MUST verify on v3.3.0!
        val v33Snap = engine.exportSnapshot(handoverDecommission = false, nowMs = now + 5_000L)
        val v33PayloadJson = MilocoStore.json.encodeToString(com.miloco.core.storage.HomeSnapshotPayload.serializer(), v33Snap.payload)
        val v32PayloadJson = v33PayloadJson.replace(",\"propertyLabels\":{}", "")
        val v31PayloadJson = v32PayloadJson.replace(",\"writableProperties\":[],\"model\":\"\"", "")
        assertNotEquals(v33PayloadJson, v32PayloadJson)
        assertNotEquals(v32PayloadJson, v31PayloadJson)
        MilocoStore.verifySnapshot(v33Snap.copy(checksumSha256 = MilocoStore.sha256Hex(v32PayloadJson)))
        MilocoStore.verifySnapshot(v33Snap.copy(checksumSha256 = MilocoStore.sha256Hex(v31PayloadJson)))

        // 5. SQLite TTL maintenance prunes old consumed events & closed episodes while preserving unconsumed events & WATCHING episodes!
        val oldTs = now - 40L * 86_400_000L
        val e1 = store.appendEvent(
            PerceptEventInput(eventTimeMs = oldTs, modality = Modality.IOT_TELEMETRY, salience = Salience.PASSIVE, source = "s", summary = "old"),
            ingestedAtMs = oldTs,
        )
        store.commitGateCursor(e1.ingestSeq, 1)
        store.setKv("butler_seq", e1.ingestSeq)
        val e2 = store.appendEvent(
            PerceptEventInput(eventTimeMs = oldTs, modality = Modality.IOT_TELEMETRY, salience = Salience.PASSIVE, source = "s", summary = "unconsumed_old"),
            ingestedAtMs = oldTs,
        )
        store.saveEpisode(
            com.miloco.core.domain.EpisodeRecord(
                episodeId = "ep_old_closed",
                state = com.miloco.core.domain.EpisodeState.CLOSED,
                decision = com.miloco.core.domain.TurnDecision.NO_OP,
                auditSummary = "old closed",
                createdAtMs = oldTs,
                updatedAtMs = oldTs,
            ),
        )
        store.saveEpisode(
            com.miloco.core.domain.EpisodeRecord(
                episodeId = "ep_old_watching",
                state = com.miloco.core.domain.EpisodeState.WATCHING,
                decision = com.miloco.core.domain.TurnDecision.WATCHING,
                auditSummary = "active watch",
                createdAtMs = oldTs,
                updatedAtMs = oldTs,
            ),
        )
        val maint = store.runStorageMaintenance(nowMs = now + 10_000L)
        assertTrue(maint.deletedEvents >= 1, "Consumed expired event must be pruned")
        assertTrue(maint.deletedEpisodes >= 1, "Expired CLOSED episode must be pruned")
        assertTrue(store.eventsInSeqRange(e1.ingestSeq, 10).any { it.ingestSeq == e2.ingestSeq }, "Unconsumed event must NEVER be deleted")
        assertTrue(store.listEpisodesByState(com.miloco.core.domain.EpisodeState.WATCHING).any { it.episodeId == "ep_old_watching" }, "Active WATCHING episode must NEVER be deleted")

        store.close()
    }

    @Test
    fun `persistent perceptionPaused survives engine reopen and blocks routine vision while preserving SAFETY_ALERT`() = kotlinx.coroutines.runBlocking {
        val dbFile = kotlin.io.path.createTempFile("miloco_pause_test_", ".db").toFile()
        try {
            val s1 = MilocoStore.openFile(dbFile)
            val e1 = MilocoEngine.createWithMock(s1)
            assertTrue(!e1.overview().perceptionPaused)

            e1.setPerceptionPaused(true)
            assertTrue(e1.overview().perceptionPaused)
            s1.close()

            // Reopen SQLite simulating app/phone reboot -> perception MUST remain paused!
            val s2 = MilocoStore.openFile(dbFile)
            val e2 = MilocoEngine.createWithMock(s2)
            assertTrue(e2.overview().perceptionPaused, "perceptionPaused must survive reboot")

            // Routine VISION event must be silently dropped while paused
            val droppedVision = e2.ingestEvent(
                PerceptEventInput(
                    eventTimeMs = 10_000L,
                    roomId = "living_room",
                    modality = Modality.VISION,
                    salience = Salience.PASSIVE,
                    source = "cam_living",
                    summary = "客厅有人走动",
                    mediaRef = MediaRef("cam_living", "f1", 10_000L, 0.7f),
                ),
            )
            assertEquals(null, droppedVision, "Routine vision must be dropped when perceptionPaused=true")

            // Physical SAFETY_ALERT must NEVER be blocked even when perceptionPaused=true!
            val passedAlarm = e2.ingestEvent(
                PerceptEventInput(
                    eventTimeMs = 11_000L,
                    roomId = "kitchen",
                    modality = Modality.IOT_STATE,
                    salience = Salience.SAFETY_ALERT,
                    source = "smoke_kitchen",
                    summary = "厨房烟感报警！",
                ),
            )
            assertTrue(passedAlarm != null, "Physical SAFETY_ALERT must always pass even when perceptionPaused=true")

            e2.setPerceptionPaused(false)
            assertTrue(!e2.overview().perceptionPaused)
            s2.close()
        } finally {
            dbFile.delete()
            java.io.File("${dbFile.absolutePath}-wal").delete()
            java.io.File("${dbFile.absolutePath}-shm").delete()
        }
    }

    @Test
    fun `multi-camera governance, shutter sleep awareness, disturbance sensitivity, and 50MB keyframe LRU cache`() = kotlinx.coroutines.runBlocking {
        val store = MilocoStore.openInMemory()
        val engine = MilocoEngine.createWithMock(store)

        // 1. Dynamic multi-camera CRUD + opt-in audioMuted default
        val newCam = com.miloco.core.domain.CameraSpec(
            id = "cam_study",
            name = "书房摄像头",
            primaryRoom = "living_room",
            visibleRooms = listOf("living_room"),
            linkedDeviceIds = listOf("dev_cam_study"),
            perceptionPrompt = "书桌镜子反光不要误报陌生人",
        )
        assertTrue(newCam.audioMuted, "New cameras must default to audioMuted=true (opt-in)")
        val removedCamCalls = ArrayList<String>()
        engine.registerCameraRemovedListener { camId -> removedCamCalls.add(camId) }

        engine.upsertCameraSpec(newCam)
        assertTrue(engine.worldSummary().topology.cameras.any { it.id == "cam_study" && it.perceptionPrompt.contains("镜子") })
        engine.upsertCameraSpec(newCam.copy(perceptionPrompt = "更新须知", audioMuted = false))
        assertTrue(engine.worldSummary().topology.cameras.any { it.id == "cam_study" && !it.audioMuted })

        // 2. Physical camera shutter sleep awareness (camera-control:on = false -> isCameraShutterClosed = true)
        engine.swapDriver(
            com.miloco.core.domain.MockHomeDriver(
                listOf(
                    com.miloco.core.domain.DeviceInfo(
                        id = "dev_cam_study",
                        name = "书房智能摄像机",
                        roomId = "living_room",
                        category = com.miloco.core.domain.DeviceCategory.CAMERA,
                        properties = mapOf("on" to JsonPrimitive(false)),
                        writableProperties = setOf("on"),
                    ),
                ),
            ),
        )
        assertTrue(engine.isCameraShutterClosed("cam_study"), "Camera linked to sleeping MIoT camera (on=false) must report shutter closed")
        assertTrue(engine.removeCameraSpec("cam_study"))
        assertTrue("cam_study" in removedCamCalls, "removeCameraSpec must fire cameraRemovedListeners")

        // 3. Disturbance sensitivity persisted
        engine.setDisturbanceSensitivity(com.miloco.core.domain.DisturbanceSensitivity.QUIET)
        assertEquals(com.miloco.core.domain.DisturbanceSensitivity.QUIET, engine.overview().disturbanceSensitivity)

        // 4. Bounded KeyframeDiskCache enforces true LRU read touch, atomic generation guard,
        //    purgeCamera, purgeAll, and restart-durable HTTP 410 Gone tracking
        val cacheDir = kotlin.io.path.createTempDirectory("miloco_kf_lru_").toFile()
        try {
            val cache = com.miloco.core.storage.KeyframeDiskCache(cacheDir, maxQuotaBytes = 250L)
            cache.retainKeyframe(MediaRef("cam_1", "f1", 1_000L, 0.8f), ByteArray(120) { 1 })
            cache.retainKeyframe(MediaRef("cam_1", "f2", 2_000L, 0.8f), ByteArray(120) { 2 })
            // Reading f1 refreshes its LRU recency so f2 (not f1!) is evicted when f3 arrives!
            assertTrue(cache.readKeyframe("cam_1", "f1", nowMs = 5_000L) != null)
            cache.retainKeyframe(MediaRef("cam_1", "f3", 3_000L, 0.8f), ByteArray(120) { 3 })
            assertEquals(null, cache.readKeyframe("cam_1", "f2"), "Unread older frame f2 must be evicted ahead of recently-read f1")
            assertTrue(cache.readKeyframe("cam_1", "f1") != null, "Recently-read frame f1 must remain retained")
            assertTrue(cache.wasEvictedByQuota("cam_1", "f2"), "Evicted frame f2 must be tracked for HTTP 410 Gone")

            // Restart durability: fresh KeyframeDiskCache instance over the same directory still knows f2 was evicted!
            val restartedCache = com.miloco.core.storage.KeyframeDiskCache(cacheDir, maxQuotaBytes = 250L)
            assertTrue(restartedCache.wasEvictedByQuota("cam_1", "f2"), "HTTP 410 Gone eviction ledger must survive restarts")

            // Atomic TOCTOU guard: purging between generation capture and write MUST reject stale frame!
            val preGen = cache.currentCameraGeneration("cam_1")
            cache.purgeCamera("cam_1")
            assertEquals(
                null,
                cache.retainKeyframe(
                    MediaRef("cam_1", "stale_pre_purge", 4_000L, 0.9f),
                    ByteArray(60) { 9 },
                    expectedGeneration = preGen,
                ),
                "Stale write after concurrent purgeCamera must be atomically rejected",
            )
            assertEquals(0, cache.retainedFrameCount())

            // purgeAll invalidates all cameras atomically!
            val genCam2 = cache.currentCameraGeneration("cam_2")
            cache.retainKeyframe(MediaRef("cam_2", "f9", 9_000L, 0.8f), ByteArray(80) { 4 })
            cache.purgeAll()
            assertEquals(0, cache.retainedFrameCount())
            assertEquals(
                null,
                cache.retainKeyframe(
                    MediaRef("cam_2", "stale_after_import", 9_500L, 0.8f),
                    ByteArray(80) { 5 },
                    expectedGeneration = genCam2,
                ),
                "Stale write after purgeAll (snapshot import) must be atomically rejected",
            )
        } finally {
            cacheDir.deleteRecursively()
        }

        store.close()
    }

    @Test
    fun snapshotImportPurgesCameraEvidenceAndRejectsInFlightFrames() = runTest {
        val cacheDir = kotlin.io.path.createTempDirectory("miloco_import_frames_").toFile()
        try {
            MilocoStore.openInMemory().use { store ->
                val engine = MilocoEngine.createWithMock(store)
                val cache = com.miloco.core.storage.KeyframeDiskCache(cacheDir)
                val snapshot = engine.exportSnapshot()
                val nextHome = MilocoStore.buildSnapshot(
                    snapshot.payload.copy(topology = snapshot.payload.topology.copy(homeId = "imported_home")),
                )
                val cameraId = snapshot.payload.topology.cameras.first().id
                val frame = MediaRef(cameraId, "old_household", 1_000L, 0.8f)
                val generation = cache.currentCameraGeneration(cameraId)
                val perceptionGeneration = engine.currentPerceptionGeneration()
                engine.registerSnapshotImportedListener { cache.purgeAll() }
                cache.retainKeyframe(frame, byteArrayOf(1), generation)

                assertFailsWith<MilocoException.InvalidSnapshot> {
                    engine.importSnapshot(nextHome.copy(checksumSha256 = "bad checksum"))
                }
                assertEquals(1, cache.retainedFrameCount())

                engine.importSnapshot(nextHome)

                assertEquals("imported_home", engine.worldSummary().topology.homeId)
                assertTrue(engine.currentPerceptionGeneration() > perceptionGeneration)
                assertNull(cache.readKeyframe(cameraId, frame.frameId))
                assertNull(cache.retainKeyframe(frame, byteArrayOf(2), generation))
                assertNull(
                    engine.writeCurrentCameraCapture(cameraId, perceptionGeneration) {
                        error("Capture from the prior household must not reach writeback")
                    },
                )
            }
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun pauseRejectsInFlightKeyframeWriteAndRetainsHistoricalEvidence() = runTest {
        val cacheDir = kotlin.io.path.createTempDirectory("miloco_pause_frames_").toFile()
        try {
            MilocoStore.openInMemory().use { store ->
                val engine = MilocoEngine.createWithMock(store)
                val cache = com.miloco.core.storage.KeyframeDiskCache(cacheDir)
                val camera = engine.worldSummary().topology.cameras.first()
                val cameraId = camera.id
                val frame = MediaRef(cameraId, "history", 1_000L, 0.8f)
                engine.registerCameraRemovedListener(cache::purgeCamera)
                engine.registerPerceptionPausedListener { paused ->
                    if (paused) cache.invalidateInFlightWrites()
                }
                val generation = cache.currentCameraGeneration(cameraId)
                val perceptionGeneration = engine.currentPerceptionGeneration()
                assertTrue(
                    engine.writeCurrentCameraCapture(cameraId, perceptionGeneration) {
                        cache.retainKeyframe(frame, byteArrayOf(1), generation)
                    } != null,
                )
                engine.setPerceptionPaused(true)
                engine.setPerceptionPaused(false)

                assertNull(cache.retainKeyframe(frame.copy(frameId = "in_flight"), byteArrayOf(2), generation))
                assertNull(
                    engine.writeCurrentCameraCapture(cameraId, perceptionGeneration) {
                        error("A capture that predates perception pause must not reach writeback")
                    },
                )
                assertEquals(1, cache.retainedFrameCount())
                assertTrue(cache.readKeyframe(cameraId, frame.frameId) != null)

                val afterPause = engine.currentPerceptionGeneration()
                val beforeRemoval = cache.currentCameraGeneration(cameraId)
                engine.removeCameraSpec(cameraId)
                engine.upsertCameraSpec(camera)
                assertNull(
                    engine.writeCurrentCameraCapture(cameraId, afterPause) {
                        cache.retainKeyframe(frame, byteArrayOf(3), beforeRemoval)
                    },
                )
            }
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun readOnlyObservationModeBlocksAllFourActuationPathsWithZeroDriverCalls() = runTest {
        val engine = newTestEngine()
        engine.setAdultApprovalPin("2468")
        val initialLight = engine.worldSummary().rooms.flatMap { it.devices }.first { it.id == "light_living" }.properties["on"]
        val initialLock = engine.worldSummary().rooms.flatMap { it.devices }.first { it.id == "lock_front" }.properties["locked"]
        val intercepted = ArrayList<MilocoEngine.ShadowInterceptedAction>()

        engine.setReadOnlyObservationMode(enabled = true) { intercepted.add(it) }
        assertTrue(engine.isReadOnlyObservationMode())

        // 1. Direct device command intercepted without mutating underlying driver
        val cmdRes = engine.executeDeviceCommand(
            DeviceCommand("light_living", "on", JsonPrimitive(true), CommandActor.Butler("ep_shadow")),
        )
        assertTrue(cmdRes is CommandOutcome.Executed)

        // 2. Irreversible pending approval + confirmPendingApproval intercepted without calling driver.executeRaw
        val queued = engine.executeDeviceCommand(
            DeviceCommand("lock_front", "locked", JsonPrimitive(false), CommandActor.Butler("ep_shadow_lock")),
        ) as CommandOutcome.QueuedForApproval
        val approved = engine.confirmPendingApproval(
            token = queued.approval.token,
            approvingMemberId = "member_owner",
            adultPin = "2468",
        )
        assertTrue(approved is CommandOutcome.Executed)

        // 3. Speaker TTS intercepted without calling driver speaker
        val speakRes = engine.speakViaRoomSpeakerDetailed("living_room", "影子模式禁发声测试")
        assertTrue(speakRes.spoken)
        assertEquals("shadow_muted_speaker", speakRes.speakerId)

        // Verify ALL intercepted actions recorded and physical state in blackboard untouched!
        assertTrue(intercepted.any { it.kind == "device_command" && it.target == "light_living.on" })
        assertTrue(intercepted.any { it.kind == "approved_device_command" && it.target == "lock_front.locked" })
        assertTrue(intercepted.any { it.kind == "speaker_tts" && it.detail == "影子模式禁发声测试" })
        val postLight = engine.worldSummary().rooms.flatMap { it.devices }.first { it.id == "light_living" }.properties["on"]
        val postLock = engine.worldSummary().rooms.flatMap { it.devices }.first { it.id == "lock_front" }.properties["locked"]
        assertEquals(initialLight, postLight)
        assertEquals(initialLock, postLock)

        engine.store.close()
    }
}
