package com.miloco.core.miot

import com.miloco.core.domain.ActuationRisk
import com.miloco.core.domain.CommandActor
import com.miloco.core.domain.DeviceCategory
import com.miloco.core.domain.DeviceCommand
import com.miloco.core.domain.Salience
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class CoreMiotTest {
    @Test
    fun miotSpecResolverMapsLightLockAcAndSmokeUrnsAndMiotCryptoRoundtripsRc4() = runTest {
        val resolver = MiotSpecResolver()
        val lampJson = """
            {
              "type": "urn:miot-spec-v2:device:light:0000A001:yeelink-lamp4:1",
              "services": [
                {
                  "iid": 1,
                  "type": "urn:miot-spec-v2:service:device-information:00007801:yeelink-lamp4:1",
                  "properties": [{"iid": 1, "type": "urn:miot-spec-v2:property:manufacturer:00000001:yeelink-lamp4:1", "format": "string", "access": ["read"]}]
                },
                {
                  "iid": 2,
                  "type": "urn:miot-spec-v2:service:light:00007802:yeelink-lamp4:1",
                  "properties": [
                    {"iid": 1, "type": "urn:miot-spec-v2:property:on:00000006:yeelink-lamp4:1", "format": "bool", "access": ["read", "write", "notify"]},
                    {"iid": 2, "type": "urn:miot-spec-v2:property:brightness:0000000D:yeelink-lamp4:1", "format": "uint8", "access": ["read", "write", "notify"]}
                  ]
                }
              ]
            }
        """.trimIndent()
        val resolvedLamp = resolver.parseSpecJson("", lampJson)
        assertEquals(DeviceCategory.LIGHT, resolvedLamp.category)
        assertEquals(2, resolvedLamp.properties["on"]?.siid)
        assertEquals(1, resolvedLamp.properties["on"]?.piid)
        assertEquals(2, resolvedLamp.properties["brightness"]?.piid)
        resolver.putCached(resolvedLamp)

        val smokeJson = """
            {
              "type": "urn:miot-spec-v2:device:smoke-sensor:0000A023:lumi-jtyj01:1",
              "services": [
                {
                  "iid": 2,
                  "type": "urn:miot-spec-v2:service:smoke-sensor:00007837:lumi-jtyj01:1",
                  "properties": [
                    {"iid": 1, "type": "urn:miot-spec-v2:property:alarm:00000012:lumi-jtyj01:1", "format": "bool", "access": ["read", "notify"]},
                    {"iid": 2, "type": "urn:miot-spec-v2:property:smoke-concentration:00000068:lumi-jtyj01:1", "format": "uint8", "access": ["read", "notify"]}
                  ]
                }
              ]
            }
        """.trimIndent()
        val resolvedSmoke = resolver.parseSpecJson("", smokeJson)
        // Scalar smoke-concentration MUST NOT overwrite or map to boolean `alarm` (preventing non-zero PPM false alarms!)
        assertEquals(1, resolvedSmoke.properties["alarm"]?.piid)
        assertNull(resolvedSmoke.properties["smoke-concentration"])
        resolver.putCached(resolvedSmoke)

        val magnetAndRadarJson = """
            {
              "type": "urn:miot-spec-v2:device:magnet-sensor:0000A016:lumi-dw2:1",
              "services": [
                {
                  "iid": 2,
                  "type": "urn:miot-spec-v2:service:magnet-sensor:00007827:lumi-dw2:1",
                  "properties": [
                    {"iid": 1, "type": "urn:miot-spec-v2:property:contact-state:0000007C:lumi-dw2:1", "format": "bool", "access": ["read", "notify"]}
                  ]
                }
              ]
            }
        """.trimIndent()
        val resolvedMagnet = resolver.parseSpecJson("", magnetAndRadarJson)
        assertEquals("contact-state", resolvedMagnet.properties["open"]?.propSlug)
        // MIoT contact-state: true = magnet in contact (door CLOSED -> open=false), false = separated (door OPEN -> open=true)
        assertEquals(
            JsonPrimitive(false),
            MiotHomeDriver.normalizeMiotReadValue(resolvedMagnet.properties.getValue("open"), JsonPrimitive(true)),
        )
        assertEquals(
            JsonPrimitive(true),
            MiotHomeDriver.normalizeMiotReadValue(resolvedMagnet.properties.getValue("open"), JsonPrimitive(false)),
        )

        // Verify RC4-drop1024 + signedNonce encryption/decryption roundtrip & secret redaction
        val creds = XiaomiSessionCredentials(
            userId = "10086",
            serviceToken = "super_secret_service_token",
            ssecurity = "MTIzNDU2Nzg5MDEyMzQ1Ng==",
        )
        assertFalse(creds.toString().contains("super_secret_service_token"))
        val nonce = MiotCrypto.generateNonce(1_700_000_000_000L)
        val params = MiotCrypto.buildEncryptedParameters("POST", "/miotspec/prop/get", """{"hello":"miloco"}""", creds.ssecurity, nonce)
        val decrypted = MiotCrypto.decryptResponseBody(params.getValue("data"), creds.ssecurity, nonce)
        assertEquals("""{"hello":"miloco"}""", decrypted)

        // Verify MiotHomeDriver device discovery, command execution, and smoke SAFETY_ALERT promotion!
        var smokeAlarmActive = false
        var lampOn = false
        val driver = MiotHomeDriver(
            credentials = creds,
            specResolver = resolver,
            transportOverride = { path, body ->
                when (path) {
                    "/homeroom/gethome" -> buildJsonObject {
                        put(
                            "result",
                            buildJsonObject {
                                put(
                                    "homelist",
                                    buildJsonArray {
                                        add(
                                            buildJsonObject {
                                                put(
                                                    "roomlist",
                                                    buildJsonArray {
                                                        add(
                                                            buildJsonObject {
                                                                put("id", "410099")
                                                                put("name", "书房")
                                                                put(
                                                                    "dids",
                                                                    buildJsonArray {
                                                                        add(JsonPrimitive("miot_lamp_1"))
                                                                        add(JsonPrimitive("miot_smoke_1"))
                                                                    },
                                                                )
                                                            },
                                                        )
                                                    },
                                                )
                                                put("id", "home_primary")
                                                put("name", "主宅")
                                            },
                                        )
                                        add(
                                            buildJsonObject {
                                                put("id", "home_parents")
                                                put("name", "父母家")
                                                put(
                                                    "roomlist",
                                                    buildJsonArray {
                                                        add(
                                                            buildJsonObject {
                                                                put("id", "990001")
                                                                put("name", "客厅")
                                                                put("dids", buildJsonArray { add(JsonPrimitive("parents_lamp_other_house")) })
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
                    "/home/device_list" -> buildJsonObject {
                        put(
                            "result",
                            buildJsonObject {
                                put(
                                    "list",
                                    buildJsonArray {
                                        add(
                                            buildJsonObject {
                                                put("did", "miot_lamp_1")
                                                put("name", "客厅吸顶灯")
                                                put("model", "yeelink.light.lamp4")
                                                put("spec_type", "urn:miot-spec-v2:device:light:0000A001:yeelink-lamp4:1")
                                                put("isOnline", true)
                                            },
                                        )
                                        add(
                                            buildJsonObject {
                                                put("did", "miot_smoke_1")
                                                put("name", "厨房烟雾报警器")
                                                put("model", "lumi.sensor_smoke")
                                                put("spec_type", "urn:miot-spec-v2:device:smoke-sensor:0000A023:lumi-jtyj01:1")
                                                put("isOnline", true)
                                            },
                                        )
                                        add(
                                            buildJsonObject {
                                                put("did", "parents_lamp_other_house")
                                                put("name", "父母家客厅灯")
                                                put("model", "yeelink.light.lamp4")
                                                put("spec_type", "urn:miot-spec-v2:device:light:0000A001:yeelink-lamp4:1")
                                                put("isOnline", true)
                                            },
                                        )
                                    },
                                )
                            },
                        )
                    }
                    "/miotspec/prop/get" -> {
                        val did = body["params"]?.jsonArray?.firstOrNull()?.jsonObject?.get("did")?.jsonPrimitive?.content
                        buildJsonObject {
                            put(
                                "result",
                                buildJsonArray {
                                    if (did == "miot_lamp_1") {
                                        add(buildJsonObject { put("did", did); put("siid", 2); put("piid", 1); put("code", 0); put("value", lampOn) })
                                        add(buildJsonObject { put("did", did); put("siid", 2); put("piid", 2); put("code", 0); put("value", 80) })
                                    } else {
                                        add(buildJsonObject { put("did", did); put("siid", 2); put("piid", 1); put("code", 0); put("value", smokeAlarmActive) })
                                    }
                                },
                            )
                        }
                    }
                    "/miotspec/prop/set" -> {
                        val p0 = body["params"]!!.jsonArray.first().jsonObject
                        if (p0["did"]?.jsonPrimitive?.content == "miot_lamp_1" && p0["piid"]?.jsonPrimitive?.intOrNull == 1) {
                            lampOn = p0["value"]!!.jsonPrimitive.content.toBoolean()
                        }
                        buildJsonObject {
                            put("result", buildJsonArray { add(buildJsonObject { put("code", 0) }) })
                        }
                    }
                    else -> buildJsonObject {}
                }
            },
        )

        val devs = driver.listDevices()
        // Multi-home isolation: `parents_lamp_other_house` from `home_parents` MUST NOT leak into `home_primary`!
        assertEquals(2, devs.size)
        assertFalse(devs.any { it.id == "parents_lamp_other_house" })
        assertEquals("home_primary", driver.selectedHomeId())
        assertEquals("room_410099", devs.first { it.id == "miot_lamp_1" }.roomId)
        assertEquals("书房", driver.discoveredRoomDisplayNames()["room_410099"])
        driver.executeRaw(DeviceCommand("miot_lamp_1", "on", JsonPrimitive(true), CommandActor.Butler("ep_1")))
        assertTrue(lampOn)

        // Unresolved fallback spec MUST fail-closed (zero fabricated `(2,1)` writable properties)!
        val unresolvedDriver = MiotHomeDriver(
            credentials = creds,
            specResolver = MiotSpecResolver(allowRemoteModelIndexLookup = false),
            transportOverride = { path, _ ->
                when (path) {
                    "/home/device_list" -> buildJsonObject {
                        put(
                            "result",
                            buildJsonObject {
                                put(
                                    "list",
                                    buildJsonArray {
                                        add(
                                            buildJsonObject {
                                                put("did", "unknown_dev")
                                                put("name", "未知新设备")
                                                put("model", "unknown.vendor.sku1")
                                                put("isOnline", true)
                                            },
                                        )
                                    },
                                )
                            },
                        )
                    }
                    else -> buildJsonObject {}
                }
            },
        )
        assertEquals(1, unresolvedDriver.listDevices().size)
        assertFailsWith<IllegalStateException> {
            unresolvedDriver.executeRaw(DeviceCommand("unknown_dev", "on", JsonPrimitive(true), CommandActor.Butler("ep_2")))
        }

        smokeAlarmActive = true
        val deltas = driver.pollIncrementalEvents()
        assertEquals(1, deltas.size)
        assertEquals(Salience.SAFETY_ALERT, deltas.first().salience)
    }

    @Test
    fun homeAssistantDriverAndLanPresenceHysteresisWorkCleanly() = runTest {
        var lastServiceCalled = ""
        val ha = HomeAssistantDriver(
            config = HomeAssistantConfig("http://192.168.1.10:8123", "secret_ha_token"),
            transportOverride = { method, path, _ ->
                if (method == "GET" && path == "/api/states") {
                    Json.encodeToString(
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("entity_id", "lock.front_door")
                                    put("state", "locked")
                                    put("attributes", buildJsonObject { put("friendly_name", "入户门锁") })
                                },
                            )
                        },
                    )
                } else {
                    lastServiceCalled = path
                    "[]"
                }
            },
        )
        val devs = ha.listDevices()
        assertEquals(1, devs.size)
        assertEquals(
            ActuationRisk.IRREVERSIBLE,
            ha.classifyCommandRisk(
                devs.first(),
                DeviceCommand("lock.front_door", "locked", JsonPrimitive(false), CommandActor.Butler("ep")),
            ),
        )
        ha.executeRaw(DeviceCommand("lock.front_door", "locked", JsonPrimitive(true), CommandActor.Resident("member_owner")))
        assertEquals("/api/services/lock/lock", lastServiceCalled)
        // Fail-Closed check: malformed lock property or value MUST throw, never default to `unlock`!
        assertFailsWith<IllegalStateException> {
            ha.executeRaw(DeviceCommand("lock.front_door", "unknown_prop", JsonPrimitive("bad"), CommandActor.Resident("member_owner")))
        }

        // LAN Wi-Fi presence: 1 hit -> wifi_joined immediately; 1-2 misses -> debounced; 3rd miss -> wifi_left!
        var pingAlive = true
        val lan = LanPresenceContextSource(
            targets = listOf(LanDeviceWatchTarget("My-Phone", "192.168.31.88")),
            offlineMissThreshold = 3,
            reachabilityProbe = { pingAlive },
        )
        val joinEvs = lan.pollEvents(1_000L)
        assertEquals(1, joinEvs.size)
        assertTrue("wifi_joined" in joinEvs.first().payload.toString())

        pingAlive = false
        assertTrue(lan.pollEvents(2_000L).isEmpty(), "1st miss must be debounced")
        assertTrue(lan.pollEvents(3_000L).isEmpty(), "2nd miss must be debounced")
        val leaveEvs = lan.pollEvents(4_000L)
        assertEquals(1, leaveEvs.size)
        assertTrue("wifi_left" in leaveEvs.first().payload.toString())
    }

    @Test
    fun realXiaomiMultiGangSwitch16BitBulbIrAcActionsAndPurifierNonAlarmWorkEndToEnd() = runTest {
        val resolver = MiotSpecResolver(allowRemoteModelIndexLookup = false)

        // 1. Xiaomi 3-gang wall switch (`xiaomi.switch.w3`): switch_1/2/3 + ignore internal PCB temperature!
        val switch3Json = """
            {
              "type": "urn:miot-spec-v2:device:switch:0000A003:xiaomi-w3:2:0000C810",
              "services": [
                {"iid": 2, "type": "urn:miot-spec-v2:service:switch:0000780C:xiaomi-w3:2", "description": "Left Switch Service", "properties": [
                  {"iid": 1, "type": "urn:miot-spec-v2:property:on:00000006:xiaomi-w3:2", "format": "bool", "access": ["read", "write", "notify"]},
                  {"iid": 7, "type": "urn:miot-spec-v2:property:temperature:00000020:xiaomi-w3:2", "format": "float", "access": ["read"]}
                ]},
                {"iid": 3, "type": "urn:miot-spec-v2:service:switch:0000780C:xiaomi-w3:2", "description": "Middle Switch Service", "properties": [
                  {"iid": 1, "type": "urn:miot-spec-v2:property:on:00000006:xiaomi-w3:2", "format": "bool", "access": ["read", "write", "notify"]}
                ]},
                {"iid": 4, "type": "urn:miot-spec-v2:service:switch:0000780C:xiaomi-w3:2", "description": "Right Switch Service", "properties": [
                  {"iid": 1, "type": "urn:miot-spec-v2:property:on:00000006:xiaomi-w3:2", "format": "bool", "access": ["read", "write", "notify"]}
                ]}
              ]
            }
        """.trimIndent()
        val swSpec = resolver.parseSpecJson("", switch3Json)
        assertEquals("左键", swSpec.properties["switch_1"]?.label)
        assertEquals("中键", swSpec.properties["switch_2"]?.label)
        assertEquals("右键", swSpec.properties["switch_3"]?.label)
        assertNull(swSpec.properties["temperature"], "Wall switch internal PCB temp must not be mapped")
        resolver.putCached(swSpec)
        resolver.putModelUrnMapping("xiaomi.switch.w3", swSpec.urn)

        // 2. Yeelight 16-bit brightness bulb (`yeelink.light.mbulb3`: value-range [1, 65535, 1])
        val bulbJson = """
            {
              "type": "urn:miot-spec-v2:device:light:0000A001:yeelink-mbulb3:1",
              "services": [
                {"iid": 2, "type": "urn:miot-spec-v2:service:light:00007802:yeelink-mbulb3:1", "properties": [
                  {"iid": 1, "type": "urn:miot-spec-v2:property:on:00000006:yeelink-mbulb3:1", "format": "bool", "access": ["read", "write", "notify"]},
                  {"iid": 2, "type": "urn:miot-spec-v2:property:brightness:0000000D:yeelink-mbulb3:1", "format": "uint16", "access": ["read", "write", "notify"], "value-range": [1, 65535, 1]},
                  {"iid": 3, "type": "urn:miot-spec-v2:property:color-temperature:0000000F:yeelink-mbulb3:1", "format": "uint32", "access": ["read", "write", "notify"], "value-range": [2700, 6500, 1]}
                ]}
              ]
            }
        """.trimIndent()
        val bulbSpec = resolver.parseSpecJson("", bulbJson)
        val briBinding = bulbSpec.properties.getValue("brightness")
        assertEquals(JsonPrimitive(80), MiotHomeDriver.normalizeMiotReadValue(briBinding, JsonPrimitive(52345)))
        assertEquals(JsonPrimitive(32768), MiotHomeDriver.denormalizeMiotWriteValue(briBinding, JsonPrimitive(50)))
        resolver.putCached(bulbSpec)
        resolver.putModelUrnMapping("yeelink.light.mbulb3", bulbSpec.urn)

        // 3. IR AC (`miir.aircondition.ir02`): action-backed turn_on / turn_off + ir-temperature
        val irAcJson = """
            {
              "type": "urn:miot-spec-v2:device:air-conditioner:0000A004:miir-ir02:1",
              "services": [
                {"iid": 2, "type": "urn:miot-spec-v2:service:ir-aircondition-control:00007824:miir-ir02:1",
                 "properties": [
                   {"iid": 1, "type": "urn:miot-spec-v2:property:ir-mode:00000051:miir-ir02:1", "format": "uint8", "access": ["write"]},
                   {"iid": 2, "type": "urn:miot-spec-v2:property:ir-temperature:00000052:miir-ir02:1", "format": "float", "access": ["write"], "value-range": [16, 30, 1]}
                 ],
                 "actions": [
                   {"iid": 5, "type": "urn:miot-spec-v2:action:turn-off:00002809:miir-ir02:1", "in": []},
                   {"iid": 6, "type": "urn:miot-spec-v2:action:turn-on:00002808:miir-ir02:1", "in": []}
                 ]}
              ]
            }
        """.trimIndent()
        val irSpec = resolver.parseSpecJson("", irAcJson)
        assertEquals(6, irSpec.actions["turn_on"]?.aiid)
        assertEquals(5, irSpec.actions["turn_off"]?.aiid)
        assertEquals(2, irSpec.properties["target_temp"]?.piid)
        resolver.putCached(irSpec)
        resolver.putModelUrnMapping("miir.aircondition.ir02", irSpec.urn)

        // 4. Air Purifier (`xiaomi.airp.ua3`): buzzer `alarm` service MUST NOT map to safety `alarm`!
        val purifierJson = """
            {
              "type": "urn:miot-spec-v2:device:air-purifier:0000A007:xiaomi-ua3:2",
              "services": [
                {"iid": 2, "type": "urn:miot-spec-v2:service:air-purifier:00007811:xiaomi-ua3:2", "properties": [
                  {"iid": 1, "type": "urn:miot-spec-v2:property:on:00000006:xiaomi-ua3:2", "format": "bool", "access": ["read", "write", "notify"]}
                ]},
                {"iid": 6, "type": "urn:miot-spec-v2:service:alarm:00007804:xiaomi-ua3:2", "properties": [
                  {"iid": 1, "type": "urn:miot-spec-v2:property:alarm:00000012:xiaomi-ua3:2", "format": "bool", "access": ["read", "write", "notify"]}
                ]}
              ]
            }
        """.trimIndent()
        val purSpec = resolver.parseSpecJson("", purifierJson)
        assertNull(purSpec.properties["alarm"], "Purifier buzzer setting must never map to safety alarm")

        // End-to-end driver execution without `spec_type` in payload (resolving via model->URN cache!)
        val creds = XiaomiSessionCredentials("10086", "tok", "MTIzNDU2Nzg5MDEyMzQ1Ng==")
        var lastSetParamsCount = 0
        var lastActionAiid = -1
        val driver = MiotHomeDriver(
            credentials = creds,
            specResolver = resolver,
            transportOverride = { path, body ->
                when (path) {
                    "/v2/home/device_list_page" -> buildJsonObject {
                        put("code", 0)
                        put("result", buildJsonObject {
                            put("has_more", false)
                            put("list", buildJsonArray {
                                add(buildJsonObject {
                                    put("did", "sw_study")
                                    put("name", "书房三开开关")
                                    put("model", "xiaomi.switch.w3")
                                    // Deliberately omit `spec_type` to verify `resolveByModel`!
                                    put("isOnline", true)
                                })
                                add(buildJsonObject {
                                    put("did", "ac_ir_master")
                                    put("name", "主卧华凌空调")
                                    put("model", "miir.aircondition.ir02")
                                    put("isOnline", true)
                                })
                            })
                        })
                    }
                    "/miotspec/prop/get" -> buildJsonObject {
                        put("result", buildJsonArray {
                            add(buildJsonObject { put("did", "sw_study"); put("siid", 2); put("piid", 1); put("code", 0); put("value", false) })
                            add(buildJsonObject { put("did", "sw_study"); put("siid", 3); put("piid", 1); put("code", 0); put("value", true) })
                            add(buildJsonObject { put("did", "sw_study"); put("siid", 4); put("piid", 1); put("code", 0); put("value", false) })
                        })
                    }
                    "/miotspec/prop/set" -> {
                        val arr = body["params"]!!.jsonArray
                        lastSetParamsCount = arr.size
                        buildJsonObject {
                            put("code", 0)
                            put("result", buildJsonArray {
                                repeat(arr.size) { add(buildJsonObject { put("code", 0) }) }
                            })
                        }
                    }
                    "/miotspec/action" -> {
                        lastActionAiid = body["params"]!!.jsonObject["aiid"]!!.jsonPrimitive.intOrNull ?: -1
                        buildJsonObject {
                            put("code", 0)
                            put("result", buildJsonObject { put("code", 0) })
                        }
                    }
                    else -> buildJsonObject {}
                }
            },
        )

        val devs = driver.listDevices()
        assertEquals(2, devs.size)
        val sw = devs.first { it.id == "sw_study" }
        assertTrue(setOf("on", "switch_1", "switch_2", "switch_3").all { it in sw.writableProperties })
        assertEquals(JsonPrimitive(true), sw.properties["on"])
        assertEquals(JsonPrimitive(true), sw.properties["switch_2"])

        // Single gang write (`switch_1=true`) -> 1 prop in `/miotspec/prop/set`
        driver.executeRaw(DeviceCommand("sw_study", "switch_1", JsonPrimitive(true), CommandActor.Resident("member_owner")))
        assertEquals(1, lastSetParamsCount)

        // All-gang toggle (`on=false`) -> all 3 gangs batched in ONE `/miotspec/prop/set`
        driver.executeRaw(DeviceCommand("sw_study", "on", JsonPrimitive(false), CommandActor.Resident("member_owner")))
        assertEquals(3, lastSetParamsCount)

        // IR AC power-on (`on=true`) -> dispatches `/miotspec/action` aiid=6 (`turn_on`)!
        val irAc = devs.first { it.id == "ac_ir_master" }
        assertTrue("on" in irAc.writableProperties)
        driver.executeRaw(DeviceCommand("ac_ir_master", "on", JsonPrimitive(true), CommandActor.Resident("member_owner")))
        assertEquals(6, lastActionAiid)
    }

    @Test
    fun singleHomeIsolationFailsClosedOnGethomeErrorAndEmptySelectedHome() = runTest {
        val resolver = MiotSpecResolver(allowRemoteModelIndexLookup = false)

        // 1. Cold-start `/homeroom/gethome` failure MUST fail closed (never leak account-wide devices!)
        val failingHomeDriver = MiotHomeDriver(
            credentials = XiaomiSessionCredentials("10086", "tok", "MTIzNDU2Nzg5MDEyMzQ1Ng==", targetHomeId = "home_a"),
            specResolver = resolver,
            transportOverride = { path, _ ->
                when (path) {
                    "/homeroom/gethome" -> throw IllegalStateException("timeout")
                    else -> buildJsonObject {
                        put("code", 0)
                        put("result", buildJsonObject {
                            put("list", buildJsonArray {
                                add(buildJsonObject { put("did", "other_home_dev"); put("name", "父母家灯"); put("model", "yeelink.light.lamp1"); put("isOnline", true) })
                            })
                        })
                    }
                }
            },
        )
        assertTrue(runCatching { failingHomeDriver.listDevices() }.isFailure, "Cold-start gethome failure must fail closed")

        // 2. Selected home with genuinely 0 devices MUST return 0 devices (never leak devices from home_b!)
        val emptyHomeDriver = MiotHomeDriver(
            credentials = XiaomiSessionCredentials("10086", "tok", "MTIzNDU2Nzg5MDEyMzQ1Ng==", targetHomeId = "home_empty"),
            specResolver = resolver,
            transportOverride = { path, _ ->
                when (path) {
                    "/homeroom/gethome" -> buildJsonObject {
                        put("code", 0)
                        put("result", buildJsonObject {
                            put("homelist", buildJsonArray {
                                add(buildJsonObject {
                                    put("id", "home_empty")
                                    put("name", "空住宅")
                                    put("dids", buildJsonArray {})
                                    put("roomlist", buildJsonArray {})
                                })
                                add(buildJsonObject {
                                    put("id", "home_other")
                                    put("name", "另一套房")
                                    put("dids", buildJsonArray { add(JsonPrimitive("other_home_lamp")) })
                                    put("roomlist", buildJsonArray {})
                                })
                            })
                        })
                    }
                    "/v2/home/device_list_page" -> buildJsonObject {
                        put("code", 0)
                        put("result", buildJsonObject {
                            put("has_more", false)
                            put("list", buildJsonArray {
                                add(buildJsonObject { put("did", "other_home_lamp"); put("name", "另一套房灯"); put("model", "yeelink.light.lamp1"); put("isOnline", true) })
                            })
                        })
                    }
                    else -> buildJsonObject { put("code", 0) }
                }
            },
        )
        assertEquals(0, emptyHomeDriver.listDevices().size, "Empty selected home must never leak devices from another home")
    }

    @Test
    fun slice10ManualScenesSplitSwitchLabelsErrorCodesAndAuthHealthWorkEndToEnd() = runTest {
        // 1. MIoT error code semantics distinguish offline, outcome-unknown timeouts, and permanent auth revocation
        val offline = MiotErrorCodes.explainMiotCode(-704042011)
        assertTrue("离线" in offline.summaryZh && !offline.isOutcomeUnknown && !offline.isAuthFailure)
        val timeout = MiotErrorCodes.explainMiotCode(-704083036)
        assertTrue(timeout.isOutcomeUnknown && !timeout.isAuthFailure)
        val authRevoked = MiotErrorCodes.explainMiotCode(-704010000)
        assertTrue(authRevoked.isAuthFailure)

        // 2. Multi-gang split child names populate `propertyLabels` without duplicating devices + manual scenes discover/trigger!
        val resolver = MiotSpecResolver(allowRemoteModelIndexLookup = false)
        val switch3Json = """
            {
              "type": "urn:miot-spec-v2:device:switch:0000A003:xiaomi-w3:2",
              "services": [
                {"iid": 2, "type": "urn:miot-spec-v2:service:switch:0000780C:xiaomi-w3:2", "properties": [
                  {"iid": 1, "type": "urn:miot-spec-v2:property:on:00000006:xiaomi-w3:2", "format": "bool", "access": ["read", "write"]}
                ]},
                {"iid": 3, "type": "urn:miot-spec-v2:service:switch:0000780C:xiaomi-w3:2", "properties": [
                  {"iid": 1, "type": "urn:miot-spec-v2:property:on:00000006:xiaomi-w3:2", "format": "bool", "access": ["read", "write"]}
                ]}
              ]
            }
        """.trimIndent()
        val swSpec = resolver.parseSpecJson("", switch3Json)
        resolver.putCached(swSpec)
        resolver.putModelUrnMapping("xiaomi.switch.w2", swSpec.urn)

        var triggeredSceneId = ""
        var failAuth = false
        val driver = MiotHomeDriver(
            credentials = XiaomiSessionCredentials("10086", "tok", "MTIzNDU2Nzg5MDEyMzQ1Ng==", targetHomeId = "home_1"),
            specResolver = resolver,
            transportOverride = { path, body ->
                if (failAuth) {
                    return@MiotHomeDriver buildJsonObject { put("code", -704010000); put("message", "unauthorized") }
                }
                when (path) {
                    "/homeroom/gethome" -> buildJsonObject {
                        put("code", 0)
                        put("result", buildJsonObject {
                            put("homelist", buildJsonArray {
                                add(buildJsonObject {
                                    put("id", "home_1")
                                    put("name", "示范之家")
                                    put("dids", buildJsonArray { add(JsonPrimitive("sw_1")) })
                                    put("roomlist", buildJsonArray {})
                                })
                            })
                        })
                    }
                    "/v2/home/device_list_page" -> buildJsonObject {
                        put("code", 0)
                        put("result", buildJsonObject {
                            put("has_more", false)
                            put("list", buildJsonArray {
                                add(buildJsonObject { put("did", "sw_1"); put("name", "书房开关"); put("model", "xiaomi.switch.w2"); put("isOnline", true) })
                                // Real Xiaomi cloud split child DIDs follow `<parentDid>.s<siid>` (siid=2, 3)!
                                add(buildJsonObject { put("did", "sw_1.s2"); put("name", "书房开关-吸顶灯"); put("model", "xiaomi.switch.w2"); put("isOnline", true) })
                                add(buildJsonObject { put("did", "sw_1.s3"); put("name", "氛围灯带"); put("model", "xiaomi.switch.w2"); put("isOnline", true) })
                            })
                        })
                    }
                    "/appgateway/miot/appsceneservice/AppSceneService/GetSceneList" -> buildJsonObject {
                        put("code", 0)
                        put("result", buildJsonObject {
                            put("scene_info_list", buildJsonArray {
                                add(buildJsonObject { put("scene_id", "sc_movie"); put("name", "影院模式"); put("home_id", "home_1"); put("scene_type", 0); put("enable", true) })
                                add(buildJsonObject { put("scene_id", "sc_auto"); put("name", "后台自动化"); put("home_id", "home_1"); put("scene_type", 1); put("enable", true) })
                                add(buildJsonObject { put("scene_id", "sc_other"); put("name", "父母家全关"); put("home_id", "home_2"); put("scene_type", 0); put("enable", true) })
                            })
                        })
                    }
                    "/appgateway/miot/appsceneservice/AppSceneService/RunScene" -> {
                        triggeredSceneId = body["scene_id"]?.jsonPrimitive?.content.orEmpty()
                        buildJsonObject { put("code", 0) }
                    }
                    else -> buildJsonObject { put("code", 0) }
                }
            },
        )

        val devs = driver.listDevices()
        assertEquals(1, devs.size, "Split child entries must NOT duplicate parent switch")
        assertEquals("吸顶灯", devs.first().propertyLabels["switch_1"])
        assertEquals("氛围灯带", devs.first().propertyLabels["switch_2"])

        val scenes = driver.cachedScenesSnapshot()
        assertEquals(1, scenes.size, "Only enabled manual scenes in active home should be exposed")
        assertEquals("sc_movie", scenes.first().sceneId)
        assertTrue(driver.triggerScene("sc_movie"))
        assertEquals("sc_movie", triggeredSceneId)
        assertTrue(runCatching { driver.triggerScene("sc_unknown_other_home") }.isFailure, "Unknown/other-home scene must fail closed")
        assertEquals(com.miloco.core.domain.DriverAuthHealthState.OK, driver.authHealth().state)

        // Auth failure flips health to AUTH_EXPIRED
        failAuth = true
        runCatching { driver.triggerScene("sc_movie") }
        assertEquals(com.miloco.core.domain.DriverAuthHealthState.AUTH_EXPIRED, driver.authHealth().state)
    }

    @Test
    fun `MiotSpecResolver binds camera physical shutter sleep strictly to camera-control on`() {
        val resolver = MiotSpecResolver(allowRemoteModelIndexLookup = false)
        val cameraSpecJson = """
            {
              "type": "urn:miot-spec-v2:device:camera:0000A01C:chuangmi:ipc029:1",
              "services": [
                {
                  "iid": 3,
                  "type": "urn:miot-spec-v2:service:motion-detection:0000784F:chuangmi:1",
                  "properties": [
                    { "iid": 1, "type": "urn:miot-spec-v2:property:on:00000006:chuangmi:1", "format": "bool", "access": ["read", "write"] }
                  ]
                },
                {
                  "iid": 2,
                  "type": "urn:miot-spec-v2:service:camera-control:0000782F:chuangmi:1",
                  "properties": [
                    { "iid": 1, "type": "urn:miot-spec-v2:property:on:00000006:chuangmi:1", "format": "bool", "access": ["read", "write", "notify"] }
                  ]
                }
              ]
            }
        """.trimIndent()
        val resolved = resolver.parseSpecJson("urn:miot-spec-v2:device:camera:0000A01C:chuangmi:ipc029:1", cameraSpecJson)
        assertEquals(com.miloco.core.domain.DeviceCategory.CAMERA, resolved.category)
        val onBinding = resolved.properties["on"]
        assertTrue(onBinding != null)
        assertEquals(2, onBinding!!.siid, "Camera 'on' must bind strictly to camera-control (siid=2), never motion-detection (siid=3)")
    }

    @Test
    fun `MiotHomeDriver treats MIoT code=1 async accepted as success on multi-gang switch and single property writes`() = kotlinx.coroutines.runBlocking {
        assertTrue(MiotErrorCodes.isWriteSuccessCode(0))
        assertTrue(MiotErrorCodes.isWriteSuccessCode(1))
        assertTrue(!MiotErrorCodes.isWriteSuccessCode(-704042011))

        val resolver = MiotSpecResolver(allowRemoteModelIndexLookup = false)
        val switch2Json = """
            {
              "type": "urn:miot-spec-v2:device:switch:0000A003:xiaomi-w2:2",
              "services": [
                {"iid": 2, "type": "urn:miot-spec-v2:service:switch:0000780C:xiaomi-w2:2", "properties": [
                  {"iid": 1, "type": "urn:miot-spec-v2:property:on:00000006:xiaomi-w2:2", "format": "bool", "access": ["read", "write"]}
                ]},
                {"iid": 3, "type": "urn:miot-spec-v2:service:switch:0000780C:xiaomi-w2:2", "properties": [
                  {"iid": 1, "type": "urn:miot-spec-v2:property:on:00000006:xiaomi-w2:2", "format": "bool", "access": ["read", "write"]}
                ]}
              ]
            }
        """.trimIndent()
        val swSpec = resolver.parseSpecJson("", switch2Json)
        resolver.putCached(swSpec)
        resolver.putModelUrnMapping("xiaomi.switch.w2", swSpec.urn)

        var setCalls = 0
        var swState = false
        val driver = MiotHomeDriver(
            credentials = XiaomiSessionCredentials("1001", "tok", "MTIzNDU2Nzg5MDEyMzQ1Ng==", targetHomeId = "home_1"),
            specResolver = resolver,
            transportOverride = { path, _ ->
                when (path) {
                    "/homeroom/gethome" -> buildJsonObject {
                        put("code", 0)
                        put(
                            "result",
                            buildJsonObject {
                                put(
                                    "homelist",
                                    buildJsonArray {
                                        add(
                                            buildJsonObject {
                                                put("id", "home_1")
                                                put("name", "测试宅")
                                                put("dids", buildJsonArray { add(JsonPrimitive("sw_study")) })
                                                put("roomlist", buildJsonArray {})
                                            },
                                        )
                                    },
                                )
                            },
                        )
                    }
                    "/v2/home/device_list_page" -> buildJsonObject {
                        put("code", 0)
                        put(
                            "result",
                            buildJsonObject {
                                put(
                                    "list",
                                    buildJsonArray {
                                        add(
                                            buildJsonObject {
                                                put("did", "sw_study")
                                                put("name", "书房双开开关")
                                                put("model", "xiaomi.switch.w2")
                                                put("isOnline", true)
                                            },
                                        )
                                    },
                                )
                                put("has_more", false)
                            },
                        )
                    }
                    "/miotspec/prop/get" -> buildJsonObject {
                        put("code", 0)
                        put(
                            "result",
                            buildJsonArray {
                                add(buildJsonObject { put("did", "sw_study"); put("siid", 2); put("piid", 1); put("code", 0); put("value", swState) })
                                add(buildJsonObject { put("did", "sw_study"); put("siid", 3); put("piid", 1); put("code", 0); put("value", swState) })
                            },
                        )
                    }
                    "/miotspec/prop/set" -> {
                        setCalls += 1
                        buildJsonObject {
                            put("code", 0)
                            put(
                                "result",
                                buildJsonArray {
                                    // BLE Mesh multi-gang switch returns MIoT code=1 (Accepted / Async executing)
                                    // while cloud readback still lags behind (`swState` remains false until settle!)
                                    add(buildJsonObject { put("did", "sw_study"); put("siid", 2); put("piid", 1); put("code", 1) })
                                    add(buildJsonObject { put("did", "sw_study"); put("siid", 3); put("piid", 1); put("code", 1) })
                                },
                            )
                        }
                    }
                    else -> buildJsonObject { put("code", 0); put("result", buildJsonObject {}) }
                }
            },
        )
        driver.listDevices()
        val tWrite = 1_700_200_000_000L
        val receipt = driver.executeRaw(
            com.miloco.core.domain.DeviceCommand(
                deviceId = "sw_study",
                property = "on",
                value = JsonPrimitive(true),
                actor = com.miloco.core.domain.CommandActor.Resident("member_owner"),
            ),
            nowMs = tWrite,
        )
        assertEquals(JsonPrimitive(true), receipt.newValue)
        assertEquals(1, setCalls)
        // Within 5s async settle grace window, stale cloud readback (`false`) MUST NOT emit a false override event!
        val eventsDuringGrace = driver.pollIncrementalEvents(nowMs = tWrite + 2_000L)
        assertTrue(eventsDuringGrace.isEmpty(), "Stale cloud readback inside 5s BLE Mesh grace window must not revert state or emit false override")
        assertEquals(JsonPrimitive(true), driver.cachedDevicesSnapshot().first { it.id == "sw_study" }.properties["on"])

        // Once 5s grace window expires, authoritative cloud state surfaces cleanly if device actually failed or was flipped back!
        val eventsAfterGrace = driver.pollIncrementalEvents(nowMs = tWrite + 6_000L)
        assertTrue(eventsAfterGrace.any { it.payload["property"] == JsonPrimitive("on") && it.payload["value"] == JsonPrimitive(false) }, "After 5s settle grace expires, authoritative cloud state must surface")

        swState = true
        val eventsSettled = driver.pollIncrementalEvents(nowMs = tWrite + 7_000L)
        assertTrue(eventsSettled.any { it.payload["property"] == JsonPrimitive("on") && it.payload["value"] == JsonPrimitive(true) })
        assertEquals(JsonPrimitive(true), driver.getDevice("sw_study")?.properties?.get("on"))
    }

    @Test
    fun missCryptoCs2ReorderAnnexBAndOggOpusWorkCleanly() {
        // 1. RFC 7748 X25519 key agreement symmetry & ChaCha20 packet roundtrip
        val alice = MissCrypto.generateX25519KeyPair()
        val bob = MissCrypto.generateX25519KeyPair()
        val keyAB = MissCrypto.computeSharedKey(bob.publicKeyHex, alice.privateKey)
        val keyBA = MissCrypto.computeSharedKey(alice.publicKeyHex, bob.privateKey)
        assertEquals(MissCrypto.toHex(keyAB), MissCrypto.toHex(keyBA))
        val msg = "hello-miss-camera-frame".toByteArray()
        val enc = MissCrypto.encodePacket(msg, keyAB)
        assertEquals(msg.size + 8, enc.size)
        assertEquals("hello-miss-camera-frame", String(MissCrypto.decodePacket(enc, keyBA)))

        // 2. CS2 UDP out-of-order reassembly & duplicate seq handling
        val outQ = java.util.concurrent.LinkedBlockingQueue<ByteArray>(16)
        val ch = Cs2DataChannel(maxReorderBuffer = 8, outputQueue = outQ)
        // Frame: length=4 (0,0,0,4) + "ABCD" split across seq 0 and seq 1, arriving out of order!
        assertEquals(0, ch.pushUdpSeq(1, byteArrayOf('A'.code.toByte(), 'B'.code.toByte(), 'C'.code.toByte(), 'D'.code.toByte())))
        assertTrue(outQ.isEmpty())
        assertEquals(2, ch.pushUdpSeq(0, byteArrayOf(0, 0, 0, 4)))
        assertEquals("ABCD", String(outQ.poll()))
        // Historical duplicate seq still returns 0 (ACKable) without duplicating output
        assertEquals(0, ch.pushUdpSeq(0, byteArrayOf(0, 0, 0, 4)))
        assertTrue(outQ.isEmpty())

        // 3. Annex-B H.265 CRA_NUT (type 21) + VPS(32)/SPS(33)/PPS(34) extraction & H.264 IDR(5)
        val extractor = AnnexBKeyframeExtractor()
        val hevcPayload = byteArrayOf(
            0, 0, 0, 1, (32 shl 1).toByte(), 0x01, 0xAA.toByte(), // VPS
            0, 0, 0, 1, (33 shl 1).toByte(), 0x01, 0xBB.toByte(), // SPS
            0, 0, 0, 1, (34 shl 1).toByte(), 0x01, 0xCC.toByte(), // PPS
            0, 0, 0, 1, (21 shl 1).toByte(), 0x01, 0xDD.toByte(), // CRA_NUT=21
        )
        val bundle = extractor.ingest(MissMediaPacket.CODEC_H265, hevcPayload, 1234L)
        assertTrue(bundle != null && bundle.codecId == MissMediaPacket.CODEC_H265 && bundle.annexBBytes.size == hevcPayload.size)

        val h264Payload = byteArrayOf(
            0, 0, 0, 1, 0x67, 0x42, // SPS (7)
            0, 0, 0, 1, 0x68, 0xCE.toByte(), // PPS (8)
            0, 0, 0, 1, 0x65, 0x88.toByte(), // IDR (5)
        )
        val h264Bundle = extractor.ingest(MissMediaPacket.CODEC_H264, h264Payload, 5678L)
        assertTrue(h264Bundle != null && h264Bundle.codecId == MissMediaPacket.CODEC_H264)

        // 4. OggOpus muxer header + page magic + G.711 A-law decoding
        val mux = OggOpusMuxer(channels = 1, inputSampleRate = 16_000)
        val hdr = mux.buildHeaderPages()
        assertTrue(String(hdr, 0, 4) == "OggS")
        val page = mux.buildAudioPage(byteArrayOf(0x50, 0x01, 0x02, 0x03), durationMs = 40)
        assertTrue(String(page, 0, 4) == "OggS")
        val pcm = G711ALawDecoder.decodeToPcm16Le(byteArrayOf(0x55, 0xD5.toByte(), 0x00))
        assertEquals(6, pcm.size)
    }

    @Test
    fun miotHomeGeoLocalIpFastPollPassiveAndSpeakerChineseRoomMatchWork() = runTest {
        var lampOn = false
        var spokenDid = ""
        var spokenText = ""
        val creds = XiaomiSessionCredentials(userId = "u1", serviceToken = "st", ssecurity = "AAAA", region = "cn")
        val specResolver = MiotSpecResolver(
            initialCache = mapOf(
                "urn:miot-spec-v2:device:light:0000A001:yeelink-mbulb3:1" to ResolvedMiotDeviceSpec(
                    urn = "urn:miot-spec-v2:device:light:0000A001:yeelink-mbulb3:1",
                    category = DeviceCategory.LIGHT,
                    properties = mapOf(
                        "on" to MiotPropertyBinding("on", 2, 1, "bool", readable = true, writable = true),
                    ),
                ),
                "urn:miot-spec-v2:device:speaker:0000A015:xiaomi-oh1m:1" to ResolvedMiotDeviceSpec(
                    urn = "urn:miot-spec-v2:device:speaker:0000A015:xiaomi-oh1m:1",
                    category = DeviceCategory.SPEAKER,
                    properties = emptyMap(),
                    actions = mapOf(
                        "play_text" to MiotActionBinding("play_text", 7, 3),
                    ),
                ),
            ),
            allowRemoteModelIndexLookup = false,
        )
        specResolver.putModelUrnMapping("yeelink.light.mbulb3", "urn:miot-spec-v2:device:light:0000A001:yeelink-mbulb3:1")
        specResolver.putModelUrnMapping("xiaomi.wifispeaker.oh1m", "urn:miot-spec-v2:device:speaker:0000A015:xiaomi-oh1m:1")

        val driver = MiotHomeDriver(
            credentials = creds,
            specResolver = specResolver,
            transportOverride = { path, body ->
                when (path) {
                    "/homeroom/gethome" -> buildJsonObject {
                        put("code", 0)
                        put(
                            "result",
                            buildJsonObject {
                                put(
                                    "homelist",
                                    buildJsonArray {
                                        add(
                                            buildJsonObject {
                                                put("id", "home_demo_1")
                                                put("name", "测试宅")
                                                put("latitude", 39.95)
                                                put("longitude", 116.30)
                                                put("address", "北京市海淀区中关村示范街道88号")
                                                put("city_id", "101010200")
                                                put(
                                                    "roomlist",
                                                    buildJsonArray {
                                                        add(
                                                            buildJsonObject {
                                                                put("id", "99001")
                                                                put("name", "书房")
                                                                put("dids", buildJsonArray { add(JsonPrimitive("did_lamp")); add(JsonPrimitive("did_spk")) })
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
                    "/v2/home/device_list_page" -> buildJsonObject {
                        put("code", 0)
                        put(
                            "result",
                            buildJsonObject {
                                put(
                                    "list",
                                    buildJsonArray {
                                        add(
                                            buildJsonObject {
                                                put("did", "did_lamp")
                                                put("name", "过道灯")
                                                put("model", "yeelink.light.mbulb3")
                                                put("localip", "192.168.1.10")
                                                put("mac", "AA:BB:CC:DD:EE:FF")
                                                put("isOnline", true)
                                            },
                                        )
                                        add(
                                            buildJsonObject {
                                                put("did", "did_spk")
                                                put("name", "书房音箱")
                                                put("model", "xiaomi.wifispeaker.oh1m")
                                                put("localip", "192.168.1.11")
                                                put("isOnline", true)
                                            },
                                        )
                                    },
                                )
                                put("has_more", false)
                            },
                        )
                    }
                    "/miotspec/prop/get" -> buildJsonObject {
                        put("code", 0)
                        put(
                            "result",
                            buildJsonArray {
                                add(buildJsonObject { put("did", "did_lamp"); put("siid", 2); put("piid", 1); put("code", 0); put("value", lampOn) })
                            },
                        )
                    }
                    "/miotspec/action" -> {
                        val p = body["params"]!!.jsonObject
                        spokenDid = p["did"]!!.jsonPrimitive.content
                        spokenText = p["in"]!!.jsonArray.first().jsonPrimitive.content
                        buildJsonObject {
                            put("code", 0)
                            put("result", buildJsonObject { put("code", 0) })
                        }
                    }
                    else -> buildJsonObject { put("code", 0); put("result", buildJsonObject {}) }
                }
            },
        )
        val devs = driver.listDevices()
        val homeSummary = driver.activeHomeSummary()!!
        assertEquals(39.95, homeSummary.latitude)
        assertEquals(116.30, homeSummary.longitude)
        assertEquals("101010200", homeSummary.cityId)

        // localip MUST stay inside private network table, NEVER inside DeviceInfo.properties!
        assertEquals("192.168.1.10", driver.getDeviceNetworkInfo("did_lamp")?.localIp)
        assertFalse(devs.first { it.id == "did_lamp" }.properties.containsKey("localip"))

        // Fast poll detects external switch change and marks routine light change PASSIVE (preventing LLM wake storm!)
        lampOn = true
        val fastDeltas = driver.pollFastPropertyDeltas(nowMs = 10_000L)
        assertEquals(1, fastDeltas.size)
        assertEquals(Salience.PASSIVE, fastDeltas.first().salience)

        // Chinese room name ("书房") MUST match `room_99001` speaker cleanly!
        val spkRes = driver.speakViaRoomSpeakerDetailed(roomId = "书房", text = "测试播报")
        assertTrue(spkRes.spoken)
        assertEquals("did_spk", spokenDid)
        assertEquals("room_99001", spkRes.actualRoomId)
        assertEquals("测试播报", spokenText)
    }

    @Test
    fun kitchenOvenMapsToKitchenApplianceAndApplianceTempTelemetry() = runTest {
        val urn = "urn:miot-spec-v2:device:oven:0000A04E:chunmi-s230:1"
        val cat = MiotSpecResolver.inferCategoryFromUrn(urn)
        assertEquals(DeviceCategory.KITCHEN_APPLIANCE, cat)
        assertEquals("appliance_temp", MiotSpecResolver.mapCanonicalPropertyName(cat, "oven", "temperature"))
        assertEquals("target_temp", MiotSpecResolver.mapCanonicalPropertyName(cat, "oven", "target-temperature"))

        var ovenTemp = 36
        val creds = XiaomiSessionCredentials(userId = "u1", serviceToken = "st", ssecurity = "AAAA", region = "cn")
        val resolver = MiotSpecResolver(
            initialCache = mapOf(
                urn to ResolvedMiotDeviceSpec(
                    urn = urn,
                    category = DeviceCategory.KITCHEN_APPLIANCE,
                    properties = mapOf(
                        "appliance_temp" to MiotPropertyBinding("appliance_temp", 2, 4, "float", readable = true, writable = false),
                        "target_temp" to MiotPropertyBinding("target_temp", 2, 3, "float", readable = true, writable = true),
                    ),
                ),
            ),
            allowRemoteModelIndexLookup = false,
        )
        resolver.putModelUrnMapping("chunmi.oven.s230", urn)
        val drv = MiotHomeDriver(
            credentials = creds,
            specResolver = resolver,
            transportOverride = { path, _ ->
                when (path) {
                    "/homeroom/gethome" -> buildJsonObject {
                        put("code", 0)
                        put(
                            "result",
                            buildJsonObject {
                                put(
                                    "homelist",
                                    buildJsonArray {
                                        add(
                                            buildJsonObject {
                                                put("id", "home_1")
                                                put("name", "测试宅")
                                                put(
                                                    "roomlist",
                                                    buildJsonArray {
                                                        add(
                                                            buildJsonObject {
                                                                put("id", "k1")
                                                                put("name", "厨房")
                                                                put("dids", buildJsonArray { add(JsonPrimitive("did_oven")) })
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
                    "/v2/home/device_list_page" -> buildJsonObject {
                        put("code", 0)
                        put(
                            "result",
                            buildJsonObject {
                                put(
                                    "list",
                                    buildJsonArray {
                                        add(
                                            buildJsonObject {
                                                put("did", "did_oven")
                                                put("name", "米家智能微蒸烤一体机")
                                                put("model", "chunmi.oven.s230")
                                                put("isOnline", true)
                                            },
                                        )
                                    },
                                )
                            },
                        )
                    }
                    "/miotspec/prop/get" -> buildJsonObject {
                        put("code", 0)
                        put(
                            "result",
                            buildJsonArray {
                                add(buildJsonObject { put("did", "did_oven"); put("siid", 2); put("piid", 4); put("code", 0); put("value", ovenTemp) })
                                add(buildJsonObject { put("did", "did_oven"); put("siid", 2); put("piid", 3); put("code", 0); put("value", 120) })
                            },
                        )
                    }
                    else -> buildJsonObject { put("code", 0); put("result", buildJsonObject {}) }
                }
            },
        )
        drv.listDevices()
        ovenTemp = 87
        val deltas = drv.pollFastPropertyDeltas(nowMs = 20_000L)
        assertEquals(1, deltas.size)
        assertEquals(com.miloco.core.domain.Modality.IOT_TELEMETRY, deltas.first().modality, "appliance_temp MUST enter IOT_TELEMETRY so WorldBlackboard updates oven state machine")
        assertEquals("appliance_temp", deltas.first().payload["property"]?.jsonPrimitive?.content)
    }
}
