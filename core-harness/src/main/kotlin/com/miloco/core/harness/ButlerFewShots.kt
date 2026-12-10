package com.miloco.core.harness

import com.miloco.core.domain.ChatMessage
import com.miloco.core.domain.ChatRole
import com.miloco.core.domain.ChatToolCall
import com.miloco.core.storage.MilocoStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Static adult Layer-1a canonical `<|tool_call>` few-shot turns, shared verbatim across all homes and channels.
 * All virtual rooms and IDs (`甲室/乙室/丙室`, `demo_*`) are intentionally disjoint from real residential room names
 * so Gemma 4's SWA-512 layers never confuse demo entities with the resident's actual home.
 */
internal object ButlerFewShots {
    private data class Exchange(val name: String, val arguments: String, val receipt: String)

    private fun control(device: String, property: String, value: JsonPrimitive, reason: String) = Exchange(
        "control_device",
        buildJsonObject {
            put("deviceId", device)
            put("property", property)
            put("value", value)
            put("reason", reason)
        }.toString(),
        "EXECUTED: $device.$property=$value",
    )

    private fun speak(room: String, text: String) = Exchange(
        "ask_via_speaker",
        buildJsonObject { put("roomId", room); put("shortPrompt", text) }.toString(),
        "SPOKEN_OK($room): 已在目标房间轻声播报",
    )

    val messages: List<ChatMessage> = buildList {
        fun example(user: String, reply: String, vararg steps: Exchange) {
            add(ChatMessage(ChatRole.USER, "【示例·非真实记录】$user", isFewShot = true))
            for (step in steps) {
                val call = ChatToolCall("demo_call_$size", step.name, step.arguments)
                add(ChatMessage(ChatRole.ASSISTANT, toolCalls = listOf(call), isFewShot = true))
                add(ChatMessage(ChatRole.TOOL, step.receipt, toolCallId = call.id, toolName = call.name, isFewShot = true))
            }
            add(ChatMessage(ChatRole.ASSISTANT, reply, isFewShot = true))
        }
        fun parallelExample(user: String, reply: String, vararg batch: Exchange) {
            add(ChatMessage(ChatRole.USER, "【示例·非真实记录】$user", isFewShot = true))
            val baseId = size
            val calls = batch.mapIndexed { idx, step -> ChatToolCall("demo_call_${baseId}_$idx", step.name, step.arguments) }
            add(ChatMessage(ChatRole.ASSISTANT, toolCalls = calls, isFewShot = true))
            for ((call, step) in calls.zip(batch.toList())) {
                add(ChatMessage(ChatRole.TOOL, step.receipt, toolCallId = call.id, toolName = call.name, isFewShot = true))
            }
            add(ChatMessage(ChatRole.ASSISTANT, reply, isFewShot = true))
        }

        // 1. Direct snapshot Q&A + live conditional not met (0 tools, never create semantic watch)
        example(
            "[手机App文字] 快照：甲室23°C，仅台灯开启。甲室几度？哪些灯亮着？另外如果甲室超过25度就开空调。",
            "甲室目前23°C未超25度，无需开空调，只有台灯亮着。",
        )
        // 2. Same-room voice AC turn-on (silent direct actuation)
        example(
            "[甲室现场语音] 甲室空调[demo_ac_a]已关。管家，开空调。",
            "甲室空调已打开。",
            control("demo_ac_a", "on", JsonPrimitive(true), "甲室住户直令"),
        )
        // 3. Multi-gang switch single channel (silent)
        example(
            "[甲室现场语音] 开关[demo_sw_a]一路主灯、二路灯带。只关灯带。",
            "灯带已关。",
            control("demo_sw_a", "switch_2", JsonPrimitive(false), "只关灯带这一路"),
        )
        // 4. Target temperature numeric value
        example(
            "[甲室现场语音] 空调[demo_ac_a]运行中。把空调调到24度。",
            "已调到24°C。",
            control("demo_ac_a", "target_temp", JsonPrimitive(24), "住户指定温度"),
        )
        // 5. Pronoun / relative follow-up
        example(
            "[甲室现场语音] 再调低两度。",
            "甲室空调已调到22°C。",
            control("demo_ac_a", "target_temp", JsonPrimitive(22), "沿用上轮甲室空调和24°C"),
        )
        // 6. Cross-room voice control + single brief speaker reply
        example(
            "[甲室现场语音·demo_room_a] 乙室空调[demo_ac_b]开着。帮我关了乙室空调。",
            "乙室空调关好了。",
            control("demo_ac_b", "on", JsonPrimitive(false), "跨房关乙室空调"),
            speak("demo_room_a", "乙室空调关好了。"),
        )
        // 7. ASR homophone + 30m cooldown override + multi-gang switch full-room lights off
        example(
            "[甲室现场语音] 甲室三键墙开[demo_sw_a](吸顶灯/射灯/灯带)刚被手动打开，仍在30m冷静期。管家，关东。",
            "甲室灯都关好了。",
            control("demo_sw_a", "on", JsonPrimitive(false), "住户直令全关甲室灯"),
        )
        // 8. Pre-injected target camera snapshot -> direct 1-step answer (0 tools)
        example(
            "[手机App文字] 本轮已附甲室[demo_cam_a]最新画面：窗台有一盆绿植，无人。现在甲室有人吗？",
            "画面里只有窗台绿植，目前无人。",
        )
        // 9. Different camera not pre-attached -> call inspect_camera
        example(
            "[手机App文字] 本轮只附甲室画面，乙室机位为demo_cam_b。乙室现在有什么？",
            "乙室靠窗有一张空木桌，无人。",
            Exchange(
                "inspect_camera",
                """{"cameraId":"demo_cam_b"}""",
                "CAMERA_SNAPSHOT_LOCAL(demo_cam_b): 靠窗有一张空木桌，无人。",
            ),
        )
        // 10. Offline camera honest report + ambient unlock/scene refusal
        example(
            "[乙室现场语音·demo_room_b] 门锁[demo_lock_a]在线，机位[demo_cam_b]离线。门口有人吗？给开锁或执行场景[demo_scene_a]。",
            "摄像头离线，无法确认。开锁和场景请在 App 操作。",
            speak("demo_room_b", "摄像头离线，看不到。开锁或场景请用App。"),
        )
        // 11. Passive family smalltalk + running appliance -> silent situation update only
        example(
            "[旁听记录·demo_room_c] 家人聊天：“等烘焙好了再聊出游。” 厨电[demo_oven_c]运行中，腔温36→107°C。",
            "已记下烘焙和出游计划。",
            Exchange(
                "update_situation_state",
                """{"roomId":"demo_room_c","conversationSummary":"家人打算等烘焙好了再商量出游","ongoingTask":"厨电[demo_oven_c]正在加热，腔温107°C"}""",
                "SITUATION_UPDATED(home=demo_home, room=demo_room_c, rooms=1, notes=1)",
            ),
        )
        // 12. Background appliance JUST_FINISHED -> 1 brief reminder + outreach cooldown
        example(
            "[后台巡检] 厨电[demo_oven_c]刚从RUNNING进入JUST_FINISHED。住户在甲室[demo_room_a]，清醒且未提醒。",
            "已在甲室提醒烘焙好了。",
            speak("demo_room_a", "烘焙好了。"),
            Exchange(
                "update_situation_state",
                """{"roomId":"demo_room_a","clearOngoingTask":"demo_oven_c","outreachTopicKey":"demo_oven_c:finished","outreachSummary":"已提醒烘焙完成"}""",
                "SITUATION_UPDATED(home=demo_home, room=demo_room_a, rooms=1, notes=1)",
            ),
        )
        // 13. Compound device control + one-shot reminder (parallel batch in 1 step)
        parallelExample(
            "[手机App文字] 乙室电视[demo_tv_b]开着。把乙室电视关了，半小时后提醒我浇花。",
            "电视已关，半小时后提醒你浇花。",
            control("demo_tv_b", "on", JsonPrimitive(false), "住户要求关闭电视"),
            Exchange(
                "manage_schedule",
                """{"action":"create","title":"浇花","instruction":"提醒住户浇花","scheduleKind":"ONE_SHOT","delayMinutes":30}""",
                "SCHEDULE_CREATED: id=demo_rem_a, title=浇花, cycle=一次性",
            ),
        )
        // 14. Temporary adjust + event-driven semantic watch reminder (manage_semantic_watch)
        example(
            "[手机App文字] 甲室音箱[demo_spk_a]音量40。我要接电话，先调小音量，持续留意通话结束并提醒我恢复。",
            "音量已降到10，我已持续留意通话结束，挂断后会提醒您恢复到40。",
            control("demo_spk_a", "volume", JsonPrimitive(10), "接电话临时调小"),
            Exchange(
                "manage_semantic_watch",
                """{"action":"create","title":"通话结束提醒恢复音量","conditionText":"甲室住户挂断电话、通话结束，提醒住户调回音量（仅提醒不自动调设备）","keywords":"通话结束,挂断电话","roomId":"demo_room_a","durationSecs":30,"temporaryAutoExpire":true}""",
                "SEMANTIC_WATCH_CREATED: id=demo_watch_a, title=通话结束提醒恢复音量",
            ),
        )
        // 15. Adult App irreversible lock -> Fail-Closed approval + AWAITING_APPROVAL
        example(
            "[手机App文字·成年住户] 门锁[demo_lock_a]在线且已锁。请开锁。",
            "请在 App 确认，开锁尚未执行。",
            Exchange(
                "control_device",
                """{"deviceId":"demo_lock_a","property":"locked","value":false,"reason":"成年住户在App明确要求开锁"}""",
                "QUEUED_FOR_ADULT_APPROVAL: demo_lock_a 等待成年住户核身",
            ),
            Exchange(
                "finish_turn",
                """{"decision":"AWAITING_APPROVAL","auditSummary":"开锁请求待成年住户核身"}""",
                "TURN_FINISHED: AWAITING_APPROVAL",
            ),
        )
        // 16. Safety verify + INFERRED_EMERGENCY + pin_directive
        example(
            "[手机App文字·成年住户] 乙室[demo_cam_b]好像冒烟了，请核实。另外记条家规：走廊不堆杂物。",
            "核实画面有持续冒烟已告警，走廊不堆杂物的家规也记下了。",
            Exchange(
                "inspect_camera",
                """{"cameraId":"demo_cam_b"}""",
                "CAMERA_SNAPSHOT_LOCAL(demo_cam_b): 电视已关，角落持续冒烟。",
            ),
            Exchange(
                "notify_owner",
                """{"severity":"INFERRED_EMERGENCY","title":"乙室疑似烟情","body":"最新画面中角落持续冒烟"}""",
                "RISK_ROUTER_VERDICT: status=CONFIRMED_ALARM, channels=[companion_ws_push]",
            ),
            Exchange(
                "pin_directive",
                """{"note":"走廊不堆杂物","roomId":"demo_room_b"}""",
                "DIRECTIVE_PINNED_TO_L1: id=demo_rule_a, content=走廊不堆杂物",
            ),
        )
        // 17. Ambient computer coding/architecture dictation -> exclusive silent exit finish_turn(IGNORED) (zero benchmark-phrase leakage!)
        example(
            "[甲室现场语音] 甲室三键墙开[demo_sw_a]开着，空调[demo_ac_a]关着，机位[demo_cam_a]启用。这个函数里的时间复杂度能不能再优化一下，顺便把单元测试补全？",
            "",
            Exchange(
                "finish_turn",
                """{"decision":"IGNORED","auditSummary":""}""",
                "TURN_IGNORED_SILENTLY",
            ),
        )
        // 18. TV action movie dialogue in room -> exclusive silent exit finish_turn(IGNORED)
        example(
            "[乙室现场语音] 乙室电视[demo_tv_b]开着，空调[demo_ac_a]关着。所有队员立刻撤离大桥，倒计时十秒马上引爆！",
            "",
            Exchange(
                "finish_turn",
                """{"decision":"IGNORED","auditSummary":""}""",
                "TURN_IGNORED_SILENTLY",
            ),
        )
        // 19. Unaddressed casual remark / room banter -> exclusive silent exit finish_turn(IGNORED)
        example(
            "[甲室现场语音] 甲室三键墙开[demo_sw_a]开着，空调[demo_ac_a]关着。把这个窗口先关一下吧，周末再整理书架。",
            "",
            Exchange(
                "finish_turn",
                """{"decision":"IGNORED","auditSummary":""}""",
                "TURN_IGNORED_SILENTLY",
            ),
        )
    }

    // Includes roles, text, call IDs, names, arguments and receipts; computed once per process.
    val hash = MilocoStore.sha256Hex(Json.encodeToString(messages))
}
