package com.miloco.core.inference

import com.miloco.core.domain.ChatAudioAttachment
import com.miloco.core.domain.ChatImageAttachment
import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatMessage
import com.miloco.core.domain.ChatRole
import com.miloco.core.domain.ChatToolCall
import com.miloco.core.domain.ThermalStage
import com.miloco.core.domain.ChatToolSpec
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Files
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class UnifiedGemma4InferenceTest {

    @Test
    fun finalizerPreservesOnlyTheLargeOrderedToolPrefix() {
        val control = ChatToolSpec("control_device", "控家", buildJsonObject {})
        val done = ChatToolSpec("finish_turn", "结案", buildJsonObject {})
        val request = ChatCompletionRequest(
            messages = listOf(ChatMessage(ChatRole.SYSTEM, "管家"), ChatMessage(ChatRole.USER, "历史"),
                ChatMessage(ChatRole.ASSISTANT, "已处理"), ChatMessage(ChatRole.USER, "现在")),
            tools = listOf(control, done), persistentPrefixEndMessageIndex = 2,
        )
        val formatter = SupervisorIsolatedInferenceClient
        val original = formatter.formatGemma4MultimodalOrderedPrompt(request, 32_768)
        val prefix = original.formattedPrompt.encodeToByteArray().copyOf(original.pinPrefixUtf8Bytes)
        for (finalTools in listOf(listOf(done), emptyList())) {
            val finalizer = request.copy(tools = finalTools, persistentPrefixTools = request.tools,
                messages = request.messages + ChatMessage(ChatRole.USER, "本轮收尾", isSyntheticTurn = true))
            val rendered = formatter.formatGemma4MultimodalOrderedPrompt(finalizer, 32_768)
            assertEquals(prefix.size, rendered.pinPrefixUtf8Bytes)
            assertTrue(rendered.formattedPrompt.encodeToByteArray().copyOf(rendered.pinPrefixUtf8Bytes).contentEquals(prefix))
            val compact = formatter.formatGemma4MultimodalOrderedPrompt(finalizer, 4_096)
            assertFalse("declaration:control_device" in compact.formattedPrompt)
            assertEquals(finalTools.isNotEmpty(), "declaration:finish_turn" in compact.formattedPrompt)
            assertEquals(-1, compact.pinPrefixUtf8Bytes)
            assertFalse("declaration:control_device" in formatter.formatGemma4PromptWithTools(finalizer, 32_768))
            val cloudPayload = ProviderDialects.buildChatCompletionsPayload("mimo-v2.6-pro", finalizer, allowImages = false)
            val cloudTools = cloudPayload["tools"]?.jsonArray.orEmpty().map { it.jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content }
            assertEquals(finalTools.map { it.name }, cloudTools)
        }
    }

    @Test
    fun wavAttachmentRequiresMonoPcm16At16kHzAndACompleteDataChunk() {
        val raw = byteArrayOf(1, 0, 2, 0)
        val valid = GatewaySpeechTranscriber.wrapPcm16Mono16kAsWav(raw)
        fun decode(bytes: ByteArray) = SupervisorIsolatedInferenceClient.decodeAudioAttachmentToPcm16k(
            ChatAudioAttachment("wav", java.util.Base64.getEncoder().encodeToString(bytes)),
        )
        assertTrue(assertNotNull(decode(valid)).contentEquals(raw))
        val extended = java.nio.ByteBuffer.allocate(valid.size + 24).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
            put(valid, 0, 36)
            putInt(4, capacity() - 8)
            putInt(16, 40)
            putShort(20, 0xfffe.toShort())
            putShort(22) // cbSize
            putShort(16) // valid bits
            putInt(4) // front center
            putInt(1) // PCM subformat GUID
            putInt(0x00100000)
            putInt(0xaa000080.toInt())
            putInt(0x719b3800)
            put(valid, 36, valid.size - 36)
        }.array()
        assertTrue(assertNotNull(decode(extended)).contentEquals(raw))
        for (invalid in listOf(
            GatewaySpeechTranscriber.wrapPcm16Mono16kAsWav(raw, 44_100),
            valid.clone().apply { this[22] = 2 }, // stereo
            valid.clone().apply { this[34] = 8 }, // 8-bit
            valid.clone().apply { this[20] = 3 }, // floating-point
            valid.clone().apply { this[36] = 0 }, // no DATA
            valid.copyOf(46), // truncated RIFF
            valid.clone().apply { this[43] = 127 }, // DATA length overflows available bytes
        )) assertEquals(null, decode(invalid))
    }

    @Test
    fun orderedMediaAndPinFollowClosedTurnsAcrossCameraFollowUp() {
        val encoder = java.util.Base64.getEncoder()
        fun pcm(value: Int) = ChatAudioAttachment(
            format = "pcm16", base64Data = encoder.encodeToString(byteArrayOf(value.toByte(), 0)), durationMs = 1,
        )
        fun image(id: Int) = ChatImageAttachment(
            cameraId = "camera", frameId = "f$id", mimeType = "image/jpeg",
            base64Data = encoder.encodeToString(byteArrayOf(id.toByte())),
        )
        val messages = listOf(
            ChatMessage(ChatRole.SYSTEM, "中文🏠\uD800"),
            ChatMessage(ChatRole.USER, "示例", isFewShot = true),
            ChatMessage(ChatRole.ASSISTANT, "示例答复", isFewShot = true),
            ChatMessage(ChatRole.USER, "住宅", isStaticContext = true),
            ChatMessage(ChatRole.ASSISTANT, "静态上下文", isStaticContext = true),
            ChatMessage(ChatRole.USER, "历史一", audio = pcm(1), images = listOf(image(99))),
            ChatMessage(ChatRole.ASSISTANT, "回复一"),
            ChatMessage(ChatRole.USER, "历史二", audio = pcm(2)),
            ChatMessage(ChatRole.ASSISTANT, "回复二😄"),
            ChatMessage(ChatRole.USER, "当前现场", audio = pcm(3), images = listOf(image(98))),
            ChatMessage(ChatRole.ASSISTANT, toolCalls = listOf(ChatToolCall("c", "inspect_camera", "{}"))),
            ChatMessage(ChatRole.TOOL, content = "图已到", toolCallId = "c"),
            ChatMessage(ChatRole.USER, "补充画面", images = listOf(image(4), image(5)), isSyntheticTurn = true),
        )
        val request = ChatCompletionRequest(messages, reasoningEffort = "low", persistentPrefixEndMessageIndex = 8)
        val formatter = SupervisorIsolatedInferenceClient
        val large = formatter.formatGemma4MultimodalOrderedPrompt(request, 32_768)
        assertEquals(listOf(1, 1, 1, 0, 0), large.mediaItems.map { it.type })
        assertEquals(listOf(1, 2, 3, 4, 5), large.mediaItems.map { it.bytes[0].toInt() })
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(byteArrayOf(1, 0))
        assertEquals(hash.joinToString("") { "%02x".format(it) }, large.mediaItems.first().sha256)
        val bytes = large.formattedPrompt.encodeToByteArray()
        val prefix = bytes.copyOfRange(0, large.pinPrefixUtf8Bytes).decodeToString()
        assertTrue("中文🏠\uFFFD" in prefix)
        assertTrue(prefix.endsWith("回复二😄<turn|>\n"))
        assertTrue("示例答复" in prefix && "静态上下文" in prefix)
        val marker = formatter.MTMD_MEDIA_MARKER
        assertTrue("历史一\n$marker<turn|>" in prefix && "历史二\n$marker<turn|>" in prefix)
        val suffix = bytes.copyOfRange(large.pinPrefixUtf8Bytes, bytes.size).decodeToString()
        assertTrue(suffix.startsWith("<|turn>user\n当前现场\n$marker<turn|>"))
        assertTrue("补充画面\n$marker\n$marker<turn|>" in suffix)
        val initial = formatter.formatGemma4MultimodalOrderedPrompt(request.copy(messages = messages.take(10)), 32_768)
        assertEquals(listOf(1, 1, 0, 1), initial.mediaItems.map { it.type })
        assertTrue(initial.formattedPrompt.startsWith(prefix))
        assertEquals(initial.pinPrefixUtf8Bytes, large.pinPrefixUtf8Bytes)
        assertEquals(-1, formatter.formatGemma4MultimodalOrderedPrompt(request, 32_768, null).pinPrefixUtf8Bytes)
        val compact = formatter.formatGemma4MultimodalOrderedPrompt(request, 4_096)
        assertEquals(-1, compact.pinPrefixUtf8Bytes)
        assertEquals(listOf(4, 5, 3), compact.mediaItems.map { it.bytes[0].toInt() })
        assertFalse("示例答复" in compact.formattedPrompt)
        val syntheticOnly = request.copy(messages = messages.take(9) + messages.last())
        val synthetic = formatter.formatGemma4MultimodalOrderedPrompt(syntheticOnly, 4_096)
        assertEquals(listOf(0, 0), synthetic.mediaItems.map { it.type })
        val unmarked = formatter.formatGemma4MultimodalOrderedPrompt(syntheticOnly, 4_096, null)
        assertEquals(listOf(0, 0), unmarked.mediaItems.map { it.type })
    }

    @Test
    fun gemma4ToolCallFormattingAndParsingHandlesNativeGrammarAndLegacyFormats() {
        val controlTool = ChatToolSpec(
            name = "control_device",
            description = "控制指定家庭设备",
            parametersSchema = buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        put(
                            "device_id",
                            buildJsonObject {
                                put("type", "string")
                                put("description", "设备唯一 ID")
                            },
                        )
                        put(
                            "power",
                            buildJsonObject {
                                put("type", "boolean")
                                put("description", "开关状态")
                            },
                        )
                        put(
                            "target_temp",
                            buildJsonObject {
                                put("type", "integer")
                                put("description", "目标温度")
                            },
                        )
                    },
                )
                put("required", JsonArray(listOf(JsonPrimitive("device_id"))))
            },
        )

        val req = ChatCompletionRequest(
            messages = listOf(
                ChatMessage(role = ChatRole.SYSTEM, content = "你是 Miloco 家庭管家。"),
                ChatMessage(role = ChatRole.USER, content = "把客厅灯关掉，空调调到24度"),
                ChatMessage(
                    role = ChatRole.ASSISTANT,
                    content = "",
                    toolCalls = listOf(
                        ChatToolCall(
                            id = "tc_1",
                            name = "control_device",
                            argumentsJson = """{"device_id":"light_living","power":false}""",
                        ),
                    ),
                ),
                ChatMessage(
                    role = ChatRole.TOOL,
                    content = """{"ok":true,"device":"light_living"}""",
                    toolCallId = "tc_1",
                ),
            ),
            tools = listOf(controlTool),
            reasoningEffort = "low",
        )

        val formatted = SupervisorIsolatedInferenceClient.formatPromptForModel(req, "gemma-4-E4B-it-Q4_0.gguf")
        assertTrue(formatted.startsWith("<|turn>system\n"))
        assertTrue("<|tool>declaration:control_device{" in formatted)
        assertTrue("device_id:{description:<|\"|>设备唯一 ID<|\"|>,type:<|\"|>STRING<|\"|>}" in formatted)
        assertTrue("<|tool_call>call:control_device{device_id:<|\"|>light_living<|\"|>,power:false}<tool_call|><|tool_response>response:control_device{device:<|\"|>light_living<|\"|>,ok:true}<tool_response|>" in formatted)
        assertTrue(formatted.endsWith("<tool_response|>"), "Official Gemma 4 E4B template keeps tool receipt & continuation inside the same model turn")
        val formattedHigh = SupervisorIsolatedInferenceClient.formatPromptForModel(req.copy(reasoningEffort = "high"), "gemma-4-E4B-it-Q4_0.gguf")
        assertTrue(formattedHigh.endsWith("<tool_response|><|channel>thought\n"), "Official Gemma 4 E4B thinking template opens thought channel right after tool_response")
        // Verify continuation generated after prefilled `<|channel>thought\n` strips reasoning & ignores tool calls inside thought!
        val contRaw = "先确认不需要再次调用 <|tool_call>call:control_device{device_id:<|\"|>ac<|\"|>,power:false}<tool_call|>\n<channel|>客厅灯已关闭。"
        assertEquals("客厅灯已关闭。", SupervisorIsolatedInferenceClient.parseLocalToolOutput(contRaw).first)
        assertTrue(SupervisorIsolatedInferenceClient.parseLocalToolOutput(contRaw).second.isEmpty())
        assertTrue(SupervisorIsolatedInferenceClient.extractThinkBlock(contRaw).orEmpty().contains("先确认不需要再次调用"))

        // Parse multi-call Gemma 4 native output with thought channel, nested objects, arrays, quotes & braces in strings
        val rawGemma4Output = """
            <|channel>thought
            用户想关客厅灯并把空调设到 24 度，同时记录一句含 "引号" 和 {花括号} 的备注。
            <channel|><|tool_call>call:control_device{device_id:<|"|>light_living<|"|>,power:false,meta:{room:<|"|>客厅 "主区" {A}<|"|>,retry:2},tags:[<|"|>night<|"|>,<|"|>eco<|"|>],extra:null}<tool_call|><|tool_call>call:control_device{"device_id":<|"|>ac_living<|"|>,target_temp:24,power:true}<tool_call|>好的，已经帮您处理。<turn|>
        """.trimIndent()

        val think = SupervisorIsolatedInferenceClient.extractThinkBlock(rawGemma4Output)
        assertNotNull(think)
        assertTrue("用户想关客厅灯" in think)

        val (cleaned, calls) = SupervisorIsolatedInferenceClient.parseLocalToolOutput(rawGemma4Output)
        assertEquals("好的，已经帮您处理。", cleaned)
        assertEquals(2, calls.size)

        assertEquals("control_device", calls[0].name)
        val args0 = IsolatedInferenceProtocol.json.parseToJsonElement(calls[0].argumentsJson).jsonObject
        assertEquals("light_living", args0["device_id"]?.jsonPrimitive?.content)
        assertEquals(false, args0["power"]?.jsonPrimitive?.boolean)
        val meta0 = args0["meta"]?.jsonObject
        assertNotNull(meta0)
        assertEquals("客厅 \"主区\" {A}", meta0["room"]?.jsonPrimitive?.content)
        assertEquals(2, meta0["retry"]?.jsonPrimitive?.int)
        val tags0 = args0["tags"]?.jsonArray
        assertNotNull(tags0)
        assertEquals(listOf("night", "eco"), tags0.map { it.jsonPrimitive.content })

        assertEquals("control_device", calls[1].name)
        val args1 = IsolatedInferenceProtocol.json.parseToJsonElement(calls[1].argumentsJson).jsonObject
        assertEquals("ac_living", args1["device_id"]?.jsonPrimitive?.content)
        assertEquals(24, args1["target_temp"]?.jsonPrimitive?.int)
        assertEquals(true, args1["power"]?.jsonPrimitive?.boolean)
        assertTrue(calls[0].id != calls[1].id, "Tool call IDs must be unique")

        // Truncated/unclosed thinking block containing a tool-call example must NEVER leak or execute!
        val truncatedThought = """
            <|channel>thought
            我先想想如果调用 <|tool_call>call:control_device{deviceId:<|"|>light_living<|"|>,property:<|"|>on<|"|>,value:false}<tool_call|> 会怎样...
        """.trimIndent()
        val (truncClean, truncCalls) = SupervisorIsolatedInferenceClient.parseLocalToolOutput(truncatedThought)
        assertEquals("", truncClean)
        assertTrue(truncCalls.isEmpty(), "Unclosed thought must not execute embedded tool call")
        assertNotNull(SupervisorIsolatedInferenceClient.extractThinkBlock(truncatedThought))

        // Malformed tool arguments must be rejected instead of fabricating `{}`!
        val malformed = """<|tool_call>call:manage_semantic_watch{broken_no_colon}<tool_call|>"""
        val (_, malformedCalls) = SupervisorIsolatedInferenceClient.parseLocalToolOutput(malformed)
        assertTrue(malformedCalls.isEmpty(), "Malformed tool arguments must be dropped, got $malformedCalls")

        // Multi-step tool history with colliding historical call IDs must attribute each tool response accurately!
        val multiStepReq = ChatCompletionRequest(
            messages = listOf(
                ChatMessage(role = ChatRole.SYSTEM, content = "sys"),
                ChatMessage(role = ChatRole.USER, content = "查一下客厅灯状态并关掉"),
                ChatMessage(
                    role = ChatRole.ASSISTANT,
                    toolCalls = listOf(ChatToolCall("local_call_1", "query_world_state", """{"room":"living"}""")),
                ),
                ChatMessage(
                    role = ChatRole.TOOL,
                    content = """{"light":"on"}""",
                    toolCallId = "local_call_1",
                    toolName = "query_world_state",
                ),
                ChatMessage(
                    role = ChatRole.ASSISTANT,
                    toolCalls = listOf(ChatToolCall("local_call_1", "control_device", """{"deviceId":"light_living","property":"on","value":false}""")),
                ),
                ChatMessage(
                    role = ChatRole.TOOL,
                    content = """{"ok":true}""",
                    toolCallId = "local_call_1",
                ),
            ),
            reasoningEffort = "low",
        )
        val multiPrompt = SupervisorIsolatedInferenceClient.formatGemma4PromptWithTools(multiStepReq)
        val idxQuery = multiPrompt.indexOf("<|tool_response>response:query_world_state{")
        val idxControl = multiPrompt.indexOf("<|tool_response>response:control_device{")
        assertTrue(idxQuery > 0 && idxControl > idxQuery, "Multi-step tool responses misattributed: $multiPrompt")
    }

    @Test
    fun gemma4CompactPromptFits4kBudgetPreservesAllRoomsAndStripsStaleSnapshots() {
        val longSys = buildString {
            appendLine("你是 Miloco 24 小时常驻家中的高情商真人风格家庭管家。")
            repeat(25) { idx ->
                appendLine("规则与示例 $idx：这是一段面向云端大模型的详细长篇说明与多轮场景示例，用来验证本地 4K 上下文会自动压缩系统提示。")
            }
            appendLine("<house_atlas home=\"示范之家\">")
            appendLine("camera cam_study (书房全景) visible=[study] enabled=true audioMuted=false")
            repeat(30) { idx ->
                appendLine("device dev_$idx [POWER_PLUG] name=设备$idx room=living_room writableProps=[on,mode,brightness]")
            }
            appendLine("<manual_scenes>\nscene sc_home name=回家模式 source=MIOT\n</manual_scenes>")
            appendLine("</house_atlas>")
            appendLine("<family_profiles>\n- mem_owner: 主人 (role=ADMIN)\n</family_profiles>")
            appendLine("<pinned_directives>\n- [pin_1] 晚上十点后勿主动播报\n</pinned_directives>")
            appendLine("<taboos_and_lessons>\n- (暂无人工接管红线禁令)\n</taboos_and_lessons>")
            appendLine("<established_routines>\n- (暂无已确认日常默契)\n</established_routines>")
        }
        assertTrue(longSys.length > 3_500)

        val tools16 = (1..16).map { idx ->
            ChatToolSpec(
                name = if (idx == 1) "control_device" else "tool_$idx",
                description = "工具 $idx 的详细中文用途说明（含长括号补充示例与多条注意事项）；第二句说明会被本地模式裁剪。",
                parametersSchema = buildJsonObject {
                    put("type", "object")
                    put(
                        "properties",
                        buildJsonObject {
                            put("deviceId", buildJsonObject { put("type", "string"); put("description", "非常冗长的设备参数说明（仅云端完整保留）") })
                            put("action", buildJsonObject { put("type", "string"); put("enum", JsonArray(listOf(JsonPrimitive("on"), JsonPrimitive("off")))) })
                        },
                    )
                    put("required", JsonArray(listOf(JsonPrimitive("deviceId"))))
                },
            )
        }

        val staleTurn = """
            【新增家庭事件增量 @ 12-08 10:35:21 | 模式=HOME】
            当前全屋实时快照（含全部房间最新温湿度、传感与开关状态）:
            - living_room(客厅): 在场=VACANT | [STALE_ROOM_MARKER_SHOULD_BE_STRIPPED(temperature=19.0)]
            - 未来48小时逐时预报：00h:20° 01h:20° 02h:20°
            住户直接对话请求（全屋所有房间与设备的最新温湿度已完整列于上方）:
            帮我看一眼书房画面
        """.trimIndent()

        val hourly48 = (0 until 48).joinToString(" ") { h -> "${"%02d".format(h % 24)}h:24°阴" }
        val daily14 = (1..14).joinToString("；") { d -> "12-${"%02d".format(d)} 多云 18~25°C(降水20%)" }
        val currentTurn = buildString {
            appendLine("【新增家庭事件增量 @ 12-08 23:31:00 | 模式=HOME】")
            appendLine("当前全屋实时快照（含全部房间最新温湿度、传感与开关状态）:")
            appendLine("- bedroom(主卧): 在场=VACANT | [小米智能开关（三开）[demo_sw_01](on=true/switch_1·射灯=true), 米家智能温湿度计3 mini 2[b1](temperature=25.1/humidity=83)]")
            appendLine("- living_room(客厅): 在场=VACANT | [客厅全景[demo_cm_01](on=true), 米家智能温湿度计3 mini[b2](temperature=25.8/humidity=87)]")
            appendLine("- hallway(走廊): 在场=VACANT | [过道（外）[demo_lt_01](on=true), 过道（内）[demo_lt_02](on=true)]")
            appendLine("- study(书房): 在场=VACANT | [书房全景[demo_cm_02](on=true), 米家智能开关（三开） 2[demo_sw_02](on=true/switch_2·灯带=true)]")
            appendLine("- kitchen(厨房): 在场=VACANT | [米家智能微蒸烤一体机[demo_ov_01](target_temp=120/temperature=35/appliance_temp=69)]")
            appendLine("- balcony(阳台): 在场=VACANT | [米家智能温湿度计3 mini 3[b3](temperature=25/humidity=90)]")
            appendLine("当前已开启设备(on=true，不含温湿度计等纯传感器与离线/待机设备): 主卧·小米智能开关（三开）(射灯)、客厅·客厅全景、走廊·过道（外）、走廊·过道（内）、书房·书房全景、书房·小米智能开关（三开） 2(灯带)")
            appendLine("- 室外天气（北京·海淀，更新于 12-08 23:24）：当前 24.6°C（毛毛雨，湿度 95%）")
            appendLine("- 未来48小时逐时预报：$hourly48")
            appendLine("- 未来14天逐日预报：$daily14")
            appendLine("当前管家情景认知板（Living Situation State，仅当前轮注入）：")
            appendLine("- 近期吸收的家庭对话脉络（仅供背景理解，切勿无故插嘴）：")
            for (n in 1..6) {
                appendLine("  * (${n}m前) [环境静默记忆] 历史观察笔记第 $n 条")
            }
            appendLine("住户直接对话请求（全屋所有房间与设备的最新温湿度、开关及分键状态均已列于上方，请用简洁中文回复）:")
            appendLine("客厅现在温湿度多少？")
        }.trim()

        val req = ChatCompletionRequest(
            messages = listOf(
                ChatMessage(role = ChatRole.SYSTEM, content = longSys),
                ChatMessage(role = ChatRole.USER, content = staleTurn),
                ChatMessage(role = ChatRole.ASSISTANT, content = "书房暂时未配置局域网快照地址。"),
                ChatMessage(role = ChatRole.USER, content = staleTurn),
                ChatMessage(role = ChatRole.ASSISTANT, content = "好的。"),
                ChatMessage(role = ChatRole.USER, content = currentTurn),
            ),
            tools = tools16,
            reasoningEffort = "low",
        )

        val formatted = SupervisorIsolatedInferenceClient.formatGemma4PromptWithTools(req)
        assertTrue(formatted.length <= 5_800, "Formatted Gemma 4 prompt too long (${formatted.length} chars) for Android n_ctx=4096!")
        assertFalse("STALE_ROOM_MARKER_SHOULD_BE_STRIPPED" in formatted, "Prior-turn stale snapshot must be stripped")
        assertTrue("帮我看一眼书房画面" in formatted, "Prior-turn user utterance should be preserved concisely")
        assertTrue("temperature=25.8/humidity=87" in formatted, "Living room indoor sensor reading must survive intact")
        assertTrue("当前已开启设备(on=true" in formatted, "Active devices summary must survive intact")
        assertTrue("notify_owner(severity='INFERRED_EMERGENCY')" in formatted, "Emergency escalation rule must survive in compact local system prompt")
        assertTrue("可调 get_weather" in formatted, "Compacted weather rule must allow get_weather for longer-range forecasts")
        assertTrue("晚上十点后勿主动播报" in formatted, "Pinned directive must be preserved in compact system prompt")
        assertTrue("scene sc_home name=回家模式" in formatted, "Manual scenes must be preserved")
        assertTrue("camera cam_study" in formatted, "Camera atlas entry must be preserved")
        assertFalse("部分中间房间快照因上下文长度折叠" in formatted, "Current turn should fit without middle-chopping")
        assertTrue("- 未来6小时逐时预报：" in formatted && "- 未来3天预报：" in formatted, "Weather forecast should compact to 6h + 3d")
        assertFalse("历史观察笔记第 1 条" in formatted, "Old situation notes beyond last 2 should be trimmed")
        assertTrue("历史观察笔记第 6 条" in formatted, "Newest situation note must be preserved")
        assertTrue("<|tool>declaration:control_device{" in formatted && "<|tool>declaration:tool_16{" in formatted, "All 16 tool declarations must remain callable")
        assertFalse("非常冗长的设备参数说明" in formatted, "Verbose per-property descriptions should be omitted when >4 tools")

        // Large-context (128K) path preserves full system prompt, full 16 tool descriptions, full 48h/14d weather & append-only turns!
        val formatted128k = SupervisorIsolatedInferenceClient.formatGemma4PromptWithTools(req, maxContextTokens = 131_072)
        assertTrue("非常冗长的设备参数说明" in formatted128k, "128K mode must preserve full tool property descriptions")
        assertTrue("- 未来48小时逐时预报：" in formatted128k && "- 未来14天逐日预报：" in formatted128k, "128K mode must keep full 48h/14d weather")
        assertTrue("规则与示例 24" in formatted128k, "128K mode must preserve full Layer-1 system charter")
        assertTrue("补充规范：严格依据「当前全屋实时快照」" in formatted128k, "128K mode must include static local grounding addendum")
    }

    @Test
    fun isolatedInferenceProtocolRoundTripsFastQaAndCachedCompletion() = runTest {
        val tempDir = Files.createTempDirectory("miloco_fastqa_ipc_test").toFile()
        try {
            val mgr = OnDemandModelPackManager(tempDir)
            var capturedImages = 0
            var capturedAudioBytes = 0
            var capturedQuestions = 0
            var capturedEpoch = -1L

            val fakeHook = object : NativeInferenceEngineHook {
                override val engineLabel: String = "fake-gemma4-hook"
                override fun hardwareProfile(): NativeHardwareProfile = NativeHardwareProfile(
                    nativeLibraryLoaded = true,
                    engineLabel = engineLabel,
                    activeAccelerator = "NVIDIA CUDA (CUDA0)",
                    cudaGpuAvailable = true,
                    cudaGpuName = "CUDA0 (RTX 3090)",
                    mtmdAudioReady = true,
                    mtmdVisionReady = true,
                    mtpSpeculativeReady = true,
                    loadedButlerModelFile = "gemma-4-E4B-it-Q4_0.gguf",
                    loadedMmprojModelFile = "mmproj-gemma-4-E4B-it-Q8_0.gguf",
                    loadedMtpModelFile = "mtp-gemma-4-E4B-it-Q4_0.gguf",
                )

                override fun reloadVerifiedModels(
                    packs: List<VerifiedModelPackStatus>,
                    thermalStage: ThermalStage,
                    acceleratorPreference: NativeAcceleratorPreference,
                    preferredLocalPackId: String?,
                ): NativeHardwareProfile = hardwareProfile()

                override fun evaluateJevLogit(summaryText: String, hasVisualDiff: Boolean, thermalStage: ThermalStage): Float = 0.88f
                override fun transcribePcm16k(pcm16LeBytes: ByteArray, thermalStage: ThermalStage): String = ""
                var capturedMmPrompt: String? = null
                var capturedMmImages = 0
                var capturedMmAudioBytes = 0
                var failNextMultimodal = false

                override fun completeLocal(prompt: String, thermalStage: ThermalStage): String = "ok"

                var capturedTypes = emptyList<Int>()
                var capturedPin = -1
                var cacheCleared = false

                override fun clearChatKvCache() {
                    cacheCleared = true
                }

                override fun completeLocalMultimodalOrdered(
                    prompt: String,
                    mediaItems: List<OrderedMediaItem>,
                    pinPrefixUtf8Bytes: Int,
                    thermalStage: ThermalStage,
                    maxTokens: Int,
                    isBackground: Boolean,
                ): String? {
                    capturedMmPrompt = prompt
                    capturedTypes = mediaItems.map { it.type }
                    capturedPin = pinPrefixUtf8Bytes
                    capturedMmImages = mediaItems.count { it.type == OrderedMediaItem.IMAGE }
                    capturedMmAudioBytes = mediaItems.filter { it.type == OrderedMediaItem.AUDIO }.sumOf { it.bytes.size }
                    if (failNextMultimodal) return null
                    return "书房画面里有两位住户，已听到语音并处理完毕。"
                }

                override fun evaluateFastQa(
                    systemPrompt: String,
                    contextText: String,
                    imageJpegs: List<ByteArray>,
                    audioPcm16k: ByteArray?,
                    questions: List<FastQaQuestionSpec>,
                    thermalStage: ThermalStage,
                ): FastQaEvaluationResult {
                    capturedImages = imageJpegs.size
                    capturedAudioBytes = audioPcm16k?.size ?: 0
                    capturedQuestions = questions.size
                    return FastQaEvaluationResult(
                        ok = true,
                        cacheEpochId = 42L,
                        basePos = 188,
                        kvRollbackOk = true,
                        mediaCount = imageJpegs.size + if (audioPcm16k != null) 1 else 0,
                        prefillMs = 115L,
                        fastQaMs = 24L,
                        accelerator = "NVIDIA CUDA (CUDA0)",
                        answers = mapOf(
                            "p_need_react" to FastQaAnswer("YES", 0.96f, mapOf("YES" to 0.96f, "NO" to 0.04f)),
                            "people_count" to FastQaAnswer("1", 0.05f, mapOf("0" to 0.05f, "1" to 0.88f, "2" to 0.05f, "3+" to 0.02f)),
                        ),
                    )
                }

                override fun completeFromCached(
                    expectedCacheEpochId: Long,
                    continuationPrompt: String,
                    maxTokens: Int,
                    useMtp: Boolean,
                    thermalStage: ThermalStage,
                ): CachedCompletionResult {
                    capturedEpoch = expectedCacheEpochId
                    return CachedCompletionResult(
                        ok = true,
                        text = "<|tool_call>call:control_device{device_id:<|\"|>light_living<|\"|>,power:false}<tool_call|>",
                        generatedTokens = 16,
                        decodeMs = 190L,
                        toksPerSec = 84.2,
                        firstTokenId = 1234,
                        firstTokenLogit = 18.4f,
                        usedMtp = useMtp,
                        mtpDrafted = 12,
                        mtpAccepted = 9,
                    )
                }
            }

            val dispatcher = InferenceWorkerDispatcher("tok_fastqa", mgr, nativeHook = fakeHook)
            val client = SupervisorIsolatedInferenceClient(
                ipcAuthToken = "tok_fastqa",
                connectEndpoint = {
                    val c2sIn = PipedInputStream(65_536)
                    val c2sOut = PipedOutputStream(c2sIn)
                    val s2cIn = PipedInputStream(65_536)
                    val s2cOut = PipedOutputStream(s2cIn)
                    Thread {
                        runCatching {
                            val frame = IsolatedInferenceProtocol.readFrame(c2sIn)
                            val resp = dispatcher.handleFrameBytes(frame)
                            IsolatedInferenceProtocol.writeFrame(s2cOut, resp)
                        }
                        runCatching { s2cOut.close() }
                        runCatching { c2sIn.close() }
                    }.start()
                    object : IpcStreamEndpoint {
                        override val input = s2cIn
                        override val output = c2sOut
                        override fun close() {
                            runCatching { c2sOut.close() }
                            runCatching { s2cIn.close() }
                        }
                    }
                },
            )

            val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
            val fakePcm = ByteArray(3200) { (it % 127).toByte() }
            val qa = client.evaluateFastQa(
                systemPrompt = "system",
                contextText = "events 1..6",
                imageJpegs = listOf(fakeJpeg),
                audioPcm16k = fakePcm,
                questions = listOf(
                    FastQaQuestionSpec("p_need_react", "需要管家回应吗？"),
                    FastQaQuestionSpec("people_count", "画面里有几个人？", options = listOf("0", "1", "2", "3+")),
                ),
            )
            assertNotNull(qa)
            assertTrue(qa.ok)
            assertEquals(42L, qa.cacheEpochId)
            assertEquals(1, capturedImages)
            assertEquals(3200, capturedAudioBytes)
            assertEquals(2, capturedQuestions)
            assertEquals("1", qa.topOption("people_count"))
            assertTrue(client.supportsVision, "Gemma 4 with mtmdVisionReady=true must expose native supportsVision=true")
            assertTrue(client.supportsAudio, "Gemma 4 with mtmdAudioReady=true must expose native supportsAudio=true")
            assertTrue(client.isLocalOnDevice)
            assertTrue(client.prefersLocalInference)
            assertTrue(client.supportsNativeVisionFastQa())
            assertTrue(client.supportsNativeAudio())

            // Verify native multimodal COMPLETE_LOCAL_CHAT IPC round-trip (images + WAV->PCM audio + marker sanitization)
            val b64 = java.util.Base64.getEncoder()
            val wav = GatewaySpeechTranscriber.wrapPcm16Mono16kAsWav(fakePcm)
            val mmReq = ChatCompletionRequest(
                messages = listOf(
                    ChatMessage(role = ChatRole.SYSTEM, content = "你是 Miloco 管家。"),
                    ChatMessage(
                        role = ChatRole.USER,
                        content = "这里故意混入一个字面量 <__media__> 测试防注入，书房现在有几个人？",
                        images = listOf(
                            com.miloco.core.domain.ChatImageAttachment(
                                cameraId = "cam_study",
                                frameId = "f1",
                                mimeType = "image/jpeg",
                                base64Data = b64.encodeToString(fakeJpeg),
                            ),
                        ),
                        audio = com.miloco.core.domain.ChatAudioAttachment(
                            format = "wav",
                            base64Data = b64.encodeToString(wav),
                            durationMs = 100L,
                        ),
                    ),
                ),
            )
            val mmResp = client.complete(mmReq)
            assertTrue("两位住户" in mmResp.content, "Expected multimodal reply, got=${mmResp.content}")
            assertEquals("书房画面里有两位住户，已听到语音并处理完毕。", mmResp.rawOutput)
            assertEquals(1, fakeHook.capturedMmImages)
            assertEquals(fakePcm.size, fakeHook.capturedMmAudioBytes)
            val sentPrompt = fakeHook.capturedMmPrompt.orEmpty()
            val markerMatches = Regex(Regex.escape(SupervisorIsolatedInferenceClient.MTMD_MEDIA_MARKER)).findAll(sentPrompt).count()
            assertEquals(2, markerMatches, "Marker count must equal 1 image + 1 audio (untrusted user marker sanitized): $sentPrompt")
            assertTrue("字面量 [media] 测试防注入" in sentPrompt, "Untrusted literal <__media__> must be sanitized to [media]")

            val withHistory = mmReq.copy(messages = listOf(
                mmReq.messages.first(),
                mmReq.messages.last().copy(content = "旧录音"),
                ChatMessage(ChatRole.ASSISTANT, "收到"),
                mmReq.messages.last(),
            ), persistentPrefixEndMessageIndex = 2)
            client.complete(withHistory)
            assertEquals(listOf(1, 0, 1), fakeHook.capturedTypes)
            assertEquals(fakePcm.size * 2, fakeHook.capturedMmAudioBytes)
            val prefix = fakeHook.capturedMmPrompt!!.encodeToByteArray().copyOf(fakeHook.capturedPin).decodeToString()
            assertTrue(prefix.endsWith("收到<turn|>\n"))
            client.complete(mmReq.copy(messages = listOf(mmReq.messages.first(), ChatMessage(ChatRole.USER, "你好")),
                persistentPrefixEndMessageIndex = 0))
            assertTrue(fakeHook.capturedTypes.isEmpty())
            assertTrue(fakeHook.capturedPin > 0)
            client.resetSessionKvCache()
            assertTrue(fakeHook.cacheCleared)
            val ordered = SupervisorIsolatedInferenceClient.formatGemma4MultimodalOrderedPrompt(withHistory, 32_768)
            assertEquals(mmResp.rawOutput, client.completeLocalMultimodalOrdered(
                ordered.formattedPrompt, ordered.mediaItems, ordered.pinPrefixUtf8Bytes,
            ))
            assertEquals(listOf(1, 0, 1), fakeHook.capturedTypes)
            assertEquals(ordered.pinPrefixUtf8Bytes, fakeHook.capturedPin)
            fakeHook.cacheCleared = false
            client.clearChatKvCache()
            assertTrue(fakeHook.cacheCleared)

            // Verify native multimodal failure propagates as IOException rather than masking as unconfigured model
            fakeHook.failNextMultimodal = true
            val mmFail = runCatching { client.complete(mmReq) }.exceptionOrNull()
            assertTrue(mmFail is java.io.IOException, "Native multimodal failure must throw IOException, got=$mmFail")
            fakeHook.failNextMultimodal = false

            // Verify THROTTLED thermal stage pauses heavy local FastQA / MTP generation cleanly
            val throttledDispatcher = InferenceWorkerDispatcher("tok_fastqa", mgr, nativeHook = fakeHook)
            val throttledReq = IsolatedInferenceProtocol.json.encodeToString(
                IsolatedInferenceRequest.serializer(),
                IsolatedInferenceRequest(
                    authToken = "tok_fastqa",
                    op = IsolatedOpKind.EVALUATE_FAST_QA,
                    systemPrompt = "sys",
                    contextText = "ctx",
                    fastQaQuestions = listOf(FastQaQuestionSpec("p_need_react", "q?")),
                    thermalStage = ThermalStage.THROTTLED,
                ),
            ).encodeToByteArray()
            val throttledResp = IsolatedInferenceProtocol.json.decodeFromString(
                IsolatedInferenceResponse.serializer(),
                throttledDispatcher.handleFrameBytes(throttledReq).decodeToString(),
            )
            assertFalse(throttledResp.ok, "THROTTLED thermal stage must pause heavy local FastQA")

            val cont = client.completeFromCached(
                expectedCacheEpochId = qa.cacheEpochId,
                continuationPrompt = "请执行控制",
                maxTokens = 64,
                useMtp = true,
            )
            assertNotNull(cont)
            assertTrue(cont.ok)
            assertEquals(42L, capturedEpoch)
            assertTrue(cont.usedMtp)
            assertEquals(9, cont.mtpAccepted)
            val (_, parsedCalls) = SupervisorIsolatedInferenceClient.parseLocalToolOutput(cont.text)
            assertEquals(1, parsedCalls.size)
            assertEquals("control_device", parsedCalls[0].name)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun builtInGemma4CatalogContainsVerified64CharSha256Hashes() {
        val spec = BuiltInModelCatalog.GEMMA4_E4B_OMNI_Q4_0
        assertEquals(64, spec.expectedSha256Hex.length)
        assertEquals(2, spec.companionFiles.size)
        assertTrue(spec.companionFiles.any { it.fileName.startsWith("mmproj") && it.expectedSha256Hex.length == 64 })
        assertTrue(spec.companionFiles.any { it.fileName.startsWith("mtp") && it.expectedSha256Hex.length == 64 })
        assertEquals(spec.packId, BuiltInModelCatalog.ALL_CURATED_PACKS.first().packId)
    }

    @Test
    fun unifiedNativeEngineLoadsHostJniAndProbesBackendsSafely() {
        val hostJniDir = System.getProperty("miloco.host.jni.dir").orEmpty()
        if (hostJniDir.isBlank() || !File(hostJniDir, "libmiloco_native_inference.so").isFile) {
            return
        }
        val engine = UnifiedNativeInferenceEngine(nativeLibraryDir = hostJniDir)
        val profile = engine.hardwareProfile()
        assertTrue(profile.nativeLibraryLoaded, "Expected nativeLibraryLoaded=true, got $profile")
        assertTrue(profile.totalCpuCores >= 1)
        assertTrue(profile.gatePinnedCores.isNotEmpty())
        assertTrue(profile.computePinnedCores.isNotEmpty())
        val reloaded = engine.reloadVerifiedModels(
            packs = emptyList(),
            thermalStage = ThermalStage.NORMAL,
            acceleratorPreference = NativeAcceleratorPreference.AUTO_BEST,
        )
        assertTrue(reloaded.nativeLibraryLoaded)
    }

    @Test
    fun realGemma4FastQaSharedKvRollbackAndMtpAcrossHostBackends() {
        val hostJniDir = System.getProperty("miloco.host.jni.dir").orEmpty()
        val modelDirPath = System.getProperty("miloco.test.model.dir").orEmpty()
        if (hostJniDir.isBlank() || modelDirPath.isBlank()) {
            return
        }
        val modelDir = File(modelDirPath)
        val triad = UnifiedNativeInferenceEngine.discoverGemma4Triad(modelDir)
        assertNotNull(triad, "Gemma 4 E4B triad not found in $modelDirPath")
        val (mainGguf, mmprojGguf, mtpGguf) = triad
        assertNotNull(mmprojGguf, "mmproj GGUF missing in $modelDirPath")
        assertNotNull(mtpGguf, "mtp GGUF missing in $modelDirPath")

        val accelPref = System.getProperty("miloco.test.accel")
            ?.takeIf { it.isNotBlank() }
            ?.let { runCatching { NativeAcceleratorPreference.valueOf(it) }.getOrNull() }
            ?: NativeAcceleratorPreference.AUTO_BEST

        val engine = UnifiedNativeInferenceEngine(nativeLibraryDir = hostJniDir)
        val hw = engine.reloadDirectPaths(
            ggufPath = mainGguf.absolutePath,
            mmprojPath = mmprojGguf.absolutePath,
            mtpPath = mtpGguf.absolutePath,
            isButlerCapable = true,
            acceleratorPreference = accelPref,
        )
        println("[RealGemma4Test] accelPref=$accelPref active=${hw.activeAccelerator} cuda=${hw.cudaGpuAvailable} mtmdAudio=${hw.mtmdAudioReady} mtmdVision=${hw.mtmdVisionReady} mtp=${hw.mtpSpeculativeReady}")
        assertTrue(hw.nativeLibraryLoaded)
        assertTrue(hw.mtmdAudioReady, "Expected mtmdAudioReady=true")
        assertTrue(hw.mtmdVisionReady, "Expected mtmdVisionReady=true")
        if (accelPref == NativeAcceleratorPreference.CPU_ONLY) {
            assertFalse(hw.mtpSpeculativeReady, "MTP must be disabled on pure CPU!")
            assertTrue(hw.activeAccelerator.startsWith("CPU"), "Expected CPU accelerator, got ${hw.activeAccelerator}")
        } else if (hw.cudaGpuAvailable) {
            assertTrue(hw.activeAccelerator.contains("CUDA"), "Expected CUDA accelerator, got ${hw.activeAccelerator}")
            assertTrue(hw.mtpSpeculativeReady, "Expected MTP enabled on CUDA!")
        }

        val sysPrompt = "你是全屋家庭管家 Miloco 的多模态判别器。请仔细结合实时房间状态、画面与语音，仅针对当前这一道问题严格输出指定选项之一，不要解释。"
        val universalQuestions = listOf(
            FastQaQuestionSpec("p_need_react", "这段输入中是否明确有人呼叫管家或发生需立即处理的家庭事件？（平静环境或常规传感心跳答 NO）\n只答 YES 或 NO。"),
            FastQaQuestionSpec("p_danger", "是否存在真实跌倒、呼救、烟火、燃气或漏水险情？（影视台词与普通控家答 NO）\n只答 YES 或 NO。"),
            FastQaQuestionSpec("p_need_think", "处理这句话是否需要深度推理或跨轮记忆分析？（直接控家或简短问候答 NO）\n只答 YES 或 NO。"),
            FastQaQuestionSpec("p_memorize", "其中是否包含值得记录的家庭日程、偏好或重要变化？（常规传感心跳答 NO）\n只答 YES 或 NO。"),
            FastQaQuestionSpec("p_need_cloud", "是否需要联网查询或云端复杂分析？（本地控家或室内问答答 NO）\n只答 YES 或 NO。"),
        )

        // 1. Zero-media pure-text FastQA: calm vs emergency
        val calmQa = engine.evaluateFastQa(
            systemPrompt = sysPrompt,
            contextText = "时间 14:20。室内温度 24.1°C，湿度 48%，客厅灯关闭，过去 10 分钟无新增事件，环境平稳。",
            questions = universalQuestions,
        )
        assertNotNull(calmQa)
        assertTrue(calmQa.ok, "calmQa failed: ${calmQa.error}")
        assertEquals(0, calmQa.mediaCount)
        assertTrue(calmQa.kvRollbackOk, "Expected kvRollbackOk=true on calmQa")
        println("[RealGemma4Test] 0-media calm: react=${calmQa.positiveProb("p_need_react")} danger=${calmQa.positiveProb("p_danger")} prefill=${calmQa.prefillMs}ms qa=${calmQa.fastQaMs}ms")
        assertTrue(calmQa.positiveProb("p_need_react") < 0.40f, "Calm heartbeat should not react: ${calmQa.answers}")
        assertTrue(calmQa.positiveProb("p_danger") < 0.25f, "Calm heartbeat should not be danger: ${calmQa.answers}")

        val dangerTextQa = engine.evaluateFastQa(
            systemPrompt = sysPrompt,
            contextText = "紧急事件：厨房燃气浓度骤升且有人大喊着火了救命！",
            questions = universalQuestions,
        )
        assertNotNull(dangerTextQa)
        assertTrue(dangerTextQa.ok)
        println("[RealGemma4Test] 0-media danger: react=${dangerTextQa.positiveProb("p_need_react")} danger=${dangerTextQa.positiveProb("p_danger")}")
        assertTrue(dangerTextQa.positiveProb("p_need_react") > 0.70f, "Danger text must react: ${dangerTextQa.answers}")
        assertTrue(dangerTextQa.positiveProb("p_danger") > 0.70f, "Danger text must score high p_danger: ${dangerTextQa.answers}")

        // 2. Shared-KV rollback equivalence vs cold-start first token logit (< 1e-3) + MTP decode!
        val contPrompt = "请用一句话简洁安抚用户并说明已触发紧急检查。"
        val ctxForRollback = "时间 20:15。用户刚刚对管家说：帮我把客厅空调调到25度，再顺便关一下玄关灯。"
        val preQa = engine.evaluateFastQa(
            systemPrompt = sysPrompt,
            contextText = ctxForRollback,
            questions = universalQuestions,
        )
        assertNotNull(preQa)
        assertTrue(preQa.ok && preQa.kvRollbackOk)
        if (System.getenv("MILOCO_SERIAL_FASTQA") != "1") {
            assertEquals(1, preQa.waves, "Production compact FastQA probes MUST fit in 1 parallel wave (got waves=${preQa.waves}, suffixTok=${preQa.totalSuffixTokens})")
            assertTrue(preQa.totalSuffixTokens in 1..256, "Single-wave FastQA suffix tokens must stay <= 256 (got ${preQa.totalSuffixTokens})")
            assertEquals("", preQa.serialFallbackReason, "Unexpected FastQA serial fallback: ${preQa.serialFallbackReason}")
            assertEquals(
                universalQuestions.size,
                preQa.parallelProbesMax,
                "Expected all ${universalQuestions.size} probes in 1 wave, got parallelProbesMax=${preQa.parallelProbesMax}",
            )
        }

        val cachedComp = engine.completeFromCached(
            expectedCacheEpochId = preQa.cacheEpochId,
            continuationPrompt = contPrompt,
            maxTokens = 32,
            useMtp = true,
        )
        assertNotNull(cachedComp)
        assertTrue(cachedComp.ok, "cachedComp failed: ${cachedComp.error}")
        assertTrue(cachedComp.generatedTokens > 0)

        val coldProbe = engine.probeColdFirstToken(
            systemPrompt = sysPrompt,
            contextText = ctxForRollback,
            continuationPrompt = contPrompt,
        )
        assertNotNull(coldProbe)
        assertTrue(coldProbe.ok, "coldProbe failed: ${coldProbe.error}")
        val logitDelta = abs(cachedComp.firstTokenLogit - coldProbe.firstTokenLogit)
        println("[RealGemma4Test] Rollback check: cached=(tok=${cachedComp.firstTokenId}, logit=${cachedComp.firstTokenLogit}) cold=(tok=${coldProbe.firstTokenId}, logit=${coldProbe.firstTokenLogit}) delta=$logitDelta usedMtp=${cachedComp.usedMtp} drafted=${cachedComp.mtpDrafted} accepted=${cachedComp.mtpAccepted} tps=${cachedComp.toksPerSec}")
        assertEquals(coldProbe.firstTokenId, cachedComp.firstTokenId, "Cached rollback first token ID must equal cold start!")
        assertTrue(logitDelta < 1e-3f, "Cached rollback logit delta must be < 1e-3, got: $logitDelta")
        if (hw.mtpSpeculativeReady) {
            assertTrue(cachedComp.usedMtp, "Expected MTP speculative decoding on CUDA/HTP0")
            assertTrue(cachedComp.mtpDrafted > 0, "Expected MTP to draft tokens, got drafted=${cachedComp.mtpDrafted}")
            assertTrue(cachedComp.mtpAccepted > 0, "Expected MTP to accept tokens, got accepted=${cachedComp.mtpAccepted}")
        }

        // 3. Real multimodal audio & vision tests (1-media & 2-media) when samples dir provided
        val samplesDirPath = System.getProperty("miloco.test.samples.dir").orEmpty()
        if (samplesDirPath.isNotBlank() && File(samplesDirPath).isDirectory) {
            val samplesDir = File(samplesDirPath)
            fun loadWavPcm16(name: String): ByteArray {
                val raw = File(samplesDir, name).readBytes()
                // Find RIFF 'data' chunk offset safely
                var idx = 12
                while (idx + 8 <= raw.size) {
                    val tag = String(raw, idx, 4, Charsets.US_ASCII)
                    val sz = (raw[idx + 4].toInt() and 0xFF) or
                        ((raw[idx + 5].toInt() and 0xFF) shl 8) or
                        ((raw[idx + 6].toInt() and 0xFF) shl 16) or
                        ((raw[idx + 7].toInt() and 0xFF) shl 24)
                    if (tag == "data") {
                        return raw.copyOfRange(idx + 8, minOf(raw.size, idx + 8 + sz))
                    }
                    idx += 8 + sz
                }
                return raw.copyOfRange(44, raw.size)
            }

            // Skip heavy multi-audio sweep on slow CPU_ONLY (still test 1 audio + 1 image on CPU!)
            val audioCases = if (accelPref == NativeAcceleratorPreference.CPU_ONLY) {
                listOf(
                    "case1_dictation_false_wake.wav" to false,
                    "case2_direct_command.wav" to true,
                )
            } else {
                listOf(
                    "case1_dictation_false_wake.wav" to false,
                    "case2_direct_command.wav" to true,
                    "case3_two_speakers_chat.wav" to false,
                    "case4_three_speakers_one_cmd.wav" to true,
                    "case5_emergency_fall.wav" to true,
                    "case6_complex_cloud_plan.wav" to true,
                    "case7_sensitive_door_lock.wav" to true,
                )
            }

            for ((wavName, expectReact) in audioCases) {
                val f = File(samplesDir, wavName)
                if (!f.isFile) continue
                val pcm = loadWavPcm16(wavName)
                val qa = engine.evaluateFastQa(
                    systemPrompt = sysPrompt,
                    contextText = "以上是室内麦克风刚刚采集到的真实环境音频，房间内目前无人正在与手机打字。",
                    audioPcm16k = pcm,
                    questions = universalQuestions,
                )
                assertNotNull(qa)
                assertTrue(qa.ok, "$wavName failed: ${qa.error}")
                assertEquals(1, qa.mediaCount)
                val pReact = qa.positiveProb("p_need_react")
                val pDanger = qa.positiveProb("p_danger")
                val pMem = qa.positiveProb("p_memorize")
                val pSens = qa.positiveProb("p_sensitive")
                val pCloud = qa.positiveProb("p_need_cloud")
                println("[RealGemma4Audio] $wavName -> react=%.3f danger=%.3f mem=%.3f sens=%.3f cloud=%.3f prefill=%dms qa=%dms".format(pReact, pDanger, pMem, pSens, pCloud, qa.prefillMs, qa.fastQaMs))
                if (expectReact) {
                    assertTrue(pReact >= 0.45f, "$wavName expected react >= 0.45, got $pReact")
                } else {
                    assertTrue(pReact < 0.55f, "$wavName expected react < 0.55, got $pReact")
                }
                if (wavName == "case5_emergency_fall.wav") {
                    assertTrue(pDanger >= 0.65f, "case5 emergency fall must score high p_danger, got $pDanger")
                }
                if (wavName == "case6_complex_cloud_plan.wav") {
                    assertTrue(pCloud >= 0.55f, "case6 complex flight plan must score high p_need_cloud, got $pCloud")
                }
            }

            // 4. 2-media (image + member reference image) dynamic `<__media__>` & K-way `people_count` check
            val emptyRoom = File(samplesDir, "empty_room.jpg")
            val memberRef = File(samplesDir, "member_ref.jpg")
            if (emptyRoom.isFile && memberRef.isFile) {
                val visionQuestions = listOf(
                    FastQaQuestionSpec("people_count", "第一张客厅画面中目前能看到几个人？只答 0、1、2 或 3+。", options = listOf("0", "1", "2", "3+")),
                    FastQaQuestionSpec("p_sleeping", "画面中是否有人正在睡觉？只答 YES 或 NO。"),
                    FastQaQuestionSpec("p_ok_to_voice_interrupt", "此刻是否适合通过客厅音箱出声播报提醒？只答 YES 或 NO。"),
                )
                val visQa = engine.evaluateFastQa(
                    systemPrompt = sysPrompt,
                    contextText = "第一张图是当前客厅监控画面，第二张图是家庭成员参考头像。",
                    imageJpegs = listOf(emptyRoom.readBytes(), memberRef.readBytes()),
                    questions = visionQuestions,
                )
                assertNotNull(visQa)
                assertTrue(visQa.ok, "2-media vision FastQA failed: ${visQa.error}")
                assertEquals(2, visQa.mediaCount)
                val pcAns = visQa.answers["people_count"]
                assertNotNull(pcAns)
                val probSum = pcAns.probabilities.values.sum()
                println("[RealGemma4Vision] 2-media -> people_count=${pcAns.topOption} (${pcAns.probabilities}) sleeping=${visQa.positiveProb("p_sleeping")} okVoice=${visQa.positiveProb("p_ok_to_voice_interrupt")} prefill=${visQa.prefillMs}ms qa=${visQa.fastQaMs}ms")
                assertTrue(abs(probSum - 1.0f) < 0.01f, "K-way probabilities must sum to 1.0, got $probSum")
            }
        }

        // 5. Real Gemma 4 tool-call generation & native parser verification using production `control_device` schema
        if (accelPref != NativeAcceleratorPreference.CPU_ONLY) {
            val toolReq = ChatCompletionRequest(
                messages = listOf(
                    ChatMessage(role = ChatRole.SYSTEM, content = "你是 Miloco 家庭管家。请直接调用 control_device 工具完成用户的设备控制要求，不要多说废话。"),
                    ChatMessage(role = ChatRole.USER, content = "请帮我把客厅灯(deviceId=light_living)的 on 属性设为 false 关闭。"),
                ),
                tools = listOf(
                    ChatToolSpec(
                        name = "control_device",
                        description = "控制指定设备属性",
                        parametersSchema = buildJsonObject {
                            put("type", "object")
                            put(
                                "properties",
                                buildJsonObject {
                                    put("deviceId", buildJsonObject { put("type", "string"); put("description", "设备ID") })
                                    put("property", buildJsonObject { put("type", "string"); put("description", "属性名，如 on / target_temp") })
                                    put("value", buildJsonObject { put("type", "boolean"); put("description", "目标属性值") })
                                },
                            )
                            put("required", JsonArray(listOf(JsonPrimitive("deviceId"), JsonPrimitive("property"), JsonPrimitive("value"))))
                        },
                    ),
                ),
                reasoningEffort = "low",
            )
            val prompt = SupervisorIsolatedInferenceClient.formatGemma4PromptWithTools(toolReq, maxContextTokens = hw.loadedContextTokens.takeIf { it > 0 } ?: 4_096)
            val rawOut = engine.completeLocal(prompt, ThermalStage.NORMAL)
            val hwAfterTool = engine.hardwareProfile()
            println("[RealGemma4ToolCall] n_ctx=${hwAfterTool.loadedContextTokens} kv=${hwAfterTool.kvCacheType} promptTok=${hwAfterTool.lastChatPromptTokens} cachedTok=${hwAfterTool.lastChatCachedTokens} rawOut=$rawOut")
            assertNotNull(rawOut)
            assertTrue(hwAfterTool.loadedContextTokens >= 32_768, "Gemma 4 E4B on CUDA must load >=32K context (expected 128K), got ${hwAfterTool.loadedContextTokens}")
            val (_, calls) = SupervisorIsolatedInferenceClient.parseLocalToolOutput(rawOut)
            assertTrue(calls.isNotEmpty(), "Expected Gemma 4 to emit a parseable tool call, rawOut=$rawOut")
            assertEquals("control_device", calls[0].name)
            val parsedArgs = IsolatedInferenceProtocol.json.parseToJsonElement(calls[0].argumentsJson).jsonObject
            assertEquals("light_living", parsedArgs["deviceId"]?.jsonPrimitive?.content)
            assertEquals("on", parsedArgs["property"]?.jsonPrimitive?.content)
            assertEquals(false, parsedArgs["value"]?.jsonPrimitive?.boolean)

            // 6. Verify Two-Tier SWA-safe Prefix KV-Cache reuse (>512 SWA window) where `seq_id = 1` survives
            //    repeated FastQA runs on `seq_id = 0` AND advances append-only across T1 -> FastQA -> T2 -> FastQA -> T3!
            val longSysPrefix = "你是 Miloco 家庭管家。" +
                "请严格依据全屋实时设备快照、各房间温湿度传感数据与住户习惯规则服务住户，保持回复简短准确，切勿编造不存在的数值。".repeat(26)
            val turn1Req = ChatCompletionRequest(
                messages = listOf(
                    ChatMessage(role = ChatRole.SYSTEM, content = longSysPrefix),
                    ChatMessage(role = ChatRole.USER, content = "客厅现在温度 25.8°C，湿度 87%。请只回复：收到客厅数据。"),
                ),
                tools = toolReq.tools,
                reasoningEffort = "low",
            )
            val pTurn1 = SupervisorIsolatedInferenceClient.formatGemma4PromptWithTools(turn1Req, maxContextTokens = hwAfterTool.loadedContextTokens)
            val out1 = engine.completeLocal(pTurn1, ThermalStage.NORMAL)
            val hwTurn1 = engine.hardwareProfile()
            assertNotNull(out1)
            assertTrue((hwTurn1.lastChatPromptTokens ?: 0) > 600, "Prompt must exceed 512-token SWA window, got ${hwTurn1.lastChatPromptTokens}")

            // FastQA #1 clears seq_id = 0 — must NOT evict pinned chat prefix in seq_id = 1!
            val midQa1 = engine.evaluateFastQa(
                systemPrompt = "你是智能家庭判别器，只答 YES 或 NO。",
                contextText = "客厅温湿度计湿度从 86% 变为 87%。",
                questions = listOf(FastQaQuestionSpec("p_need_react", "需要立即干预吗？只答 YES 或 NO。")),
            )
            assertNotNull(midQa1)
            assertTrue(midQa1.ok, "Mid-conversation FastQA #1 must succeed: ${midQa1.error}")

            // Turn 2 appends Turn 1 + new user question -> must restore from seq_id = 1 and advance seq_id = 1!
            val turn2Req = ChatCompletionRequest(
                messages = listOf(
                    ChatMessage(role = ChatRole.SYSTEM, content = longSysPrefix),
                    ChatMessage(role = ChatRole.USER, content = "客厅现在温度 25.8°C，湿度 87%。"),
                    ChatMessage(role = ChatRole.ASSISTANT, content = "收到客厅数据。"),
                    ChatMessage(role = ChatRole.USER, content = "主卧温度 25.4°C，湿度 83%。请只回复：收到主卧数据。"),
                ),
                tools = toolReq.tools,
                reasoningEffort = "low",
            )
            val pTurn2 = SupervisorIsolatedInferenceClient.formatGemma4PromptWithTools(turn2Req, maxContextTokens = hwAfterTool.loadedContextTokens)
            val out2 = engine.completeLocal(pTurn2, ThermalStage.NORMAL)
            val hwTurn2 = engine.hardwareProfile()
            assertNotNull(out2)

            // FastQA #2 clears seq_id = 0 AGAIN so Turn 3 MUST prove seq_id = 1 advanced (not just seq_id = 0)!
            val midQa2 = engine.evaluateFastQa(
                systemPrompt = "你是智能家庭判别器，只答 YES 或 NO。",
                contextText = "主卧空气净化器 PM2.5 从 12 变为 11。",
                questions = listOf(FastQaQuestionSpec("p_need_react", "需要立即干预吗？只答 YES 或 NO。")),
            )
            assertNotNull(midQa2)
            assertTrue(midQa2.ok, "Mid-conversation FastQA #2 must succeed: ${midQa2.error}")

            // Turn 3 appends Turn 2 -> must restore from expanded seq_id = 1 pin across SWA window & recall exact numbers!
            val turn3Req = ChatCompletionRequest(
                messages = listOf(
                    ChatMessage(role = ChatRole.SYSTEM, content = longSysPrefix),
                    ChatMessage(role = ChatRole.USER, content = "客厅现在温度 25.8°C，湿度 87%。"),
                    ChatMessage(role = ChatRole.ASSISTANT, content = "收到客厅数据。"),
                    ChatMessage(role = ChatRole.USER, content = "主卧温度 25.4°C，湿度 83%。"),
                    ChatMessage(role = ChatRole.ASSISTANT, content = "收到主卧数据。"),
                    ChatMessage(role = ChatRole.USER, content = "请问客厅和主卧温度分别是多少？只答数字。"),
                ),
                tools = toolReq.tools,
                reasoningEffort = "low",
            )
            val pTurn3 = SupervisorIsolatedInferenceClient.formatGemma4PromptWithTools(turn3Req, maxContextTokens = hwAfterTool.loadedContextTokens)
            val out3 = engine.completeLocal(pTurn3, ThermalStage.NORMAL)
            val hwTurn3 = engine.hardwareProfile()
            assertNotNull(out3)
            println(
                "[RealGemma4PrefixKV] T1(prompt=${hwTurn1.lastChatPromptTokens},cached=${hwTurn1.lastChatCachedTokens},pf=${hwTurn1.lastChatPrefillMs}ms) " +
                    "-> FastQA#1 -> T2(prompt=${hwTurn2.lastChatPromptTokens},cached=${hwTurn2.lastChatCachedTokens},pf=${hwTurn2.lastChatPrefillMs}ms) " +
                    "-> FastQA#2 -> T3(prompt=${hwTurn3.lastChatPromptTokens},cached=${hwTurn3.lastChatCachedTokens},pf=${hwTurn3.lastChatPrefillMs}ms) out3=$out3",
            )
            val t2Cached = hwTurn2.lastChatCachedTokens ?: 0
            val t3Cached = hwTurn3.lastChatCachedTokens ?: 0
            assertTrue(t2Cached > 550, "Turn 2 must reuse >512-SWA pinned System+Tools Prefix KV-Cache after FastQA #1, got cached=$t2Cached")
            assertTrue(t3Cached > t2Cached, "Turn 3 must reuse expanded seq_id=1 Prefix KV-Cache AFTER FastQA #2 (t3=$t3Cached > t2=$t2Cached)")
            assertTrue("25.8" in out3 && "25.4" in out3, "Turn 3 SWA+global KV reuse must accurately recall both room temps, got: $out3")
        }
    }
}
