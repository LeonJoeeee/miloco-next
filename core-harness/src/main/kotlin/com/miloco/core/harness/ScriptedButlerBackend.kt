package com.miloco.core.harness

import com.miloco.core.domain.ChatCompletionRequest
import com.miloco.core.domain.ChatCompletionResponse
import com.miloco.core.domain.ChatRole
import com.miloco.core.domain.ChatToolCall
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.InferenceCallProfile
import com.miloco.core.domain.TokenUsage

/**
 * Zero-key offline heuristic fallback backend (`InferenceBackend`), allowing `:app` on unconfigured
 * phones/tablets and offline unit tests to exercise the exact same `ButlerHarness` 4+1-step tool pipeline.
 */
class ScriptedButlerBackend : InferenceBackend {
    override val backendName: String = "scripted-offline-butler"
    override val supportsVision: Boolean = true

    override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
        val lastUserOrTool = request.messages.lastOrNull()
        val currentTurnUserText = request.messages.lastOrNull { it.role == ChatRole.USER }?.content.orEmpty()
        val currentTurnToolsText = request.messages.takeLastWhile { it.role != ChatRole.USER }.joinToString("\n") { it.content }

        if (request.profile == InferenceCallProfile.EMERGENCY_VERIFIER) {
            val firstLine = currentTurnUserText.lines().firstOrNull().orEmpty()
            val isTvMovieFalseAlarm = ("动作电影火焰" in currentTurnUserText || "播放动作电影" in currentTurnUserText) &&
                "alarm=false" in currentTurnUserText.replace(" ", "")
            val isArrivalFalseAlarm = ("身份先验" in currentTurnUserText && "0.9" in currentTurnUserText && "闯入" in firstLine)
            val verdict = if (isTvMovieFalseAlarm || isArrivalFalseAlarm) {
                "VERDICT: FALSE_ALARM\n多维交叉核实：传感器平稳且存在明确影视播放/家人到家先验，判定误报。"
            } else {
                "VERDICT: CONFIRMED_HAZARD\n多维指标未排除真实险情，按安全优先触发告警。"
            }
            return ChatCompletionResponse(
                modelUsed = backendName,
                content = verdict,
                usage = TokenUsage(promptTokens = 420, cachedPromptTokens = 280, completionTokens = 36, totalTokens = 456),
            )
        }

        val isIncomingCallStart = ("来电" in currentTurnUserText || "接一个重要电话" in currentTurnUserText) &&
            "手机通话结束" !in currentTurnUserText

        // If last message was a TOOL result, wrap up cleanly with finish_turn
        if (lastUserOrTool?.role == ChatRole.TOOL) {
            val toolOut = lastUserOrTool.content
            return when {
                toolOut.startsWith("QUEUED_FOR_ADULT_APPROVAL") -> toolResp(
                    "finish_turn",
                    """{"decision":"AWAITING_APPROVAL","auditSummary":"高危操作已转交成年住户 PIN/生物核身确认"}""",
                )
                toolOut.startsWith("WATCH_STAGED") -> toolResp(
                    "finish_turn",
                    """{"decision":"WATCHING","auditSummary":"已调节设备并挂起跨分钟追踪复查"}""",
                )
                toolOut.startsWith("RISK_ROUTER_VERDICT") -> {
                    val dismissed = "DISMISSED_FALSE_ALARM" in toolOut
                    if (dismissed) {
                        toolResp("finish_turn", """{"decision":"NO_OP","auditSummary":"独立强复核排除误报，保持安静不拉警笛"}""")
                    } else {
                        toolResp("finish_turn", """{"decision":"ESCALATED","auditSummary":"独立强复核确认险情，已触发多通道声光告警"}""")
                    }
                }
                toolOut.startsWith("EXECUTED:") && isIncomingCallStart && "WATCH_STAGED" !in currentTurnToolsText -> toolResp(
                    "set_watch",
                    """{"watchGoal":"通话结束后恢复客厅电视音量至 45","roomId":"living_room","keyword":"通话结束","checkAfterSecs":180,"expiresInSecs":1800}""",
                )
                toolOut.startsWith("EXECUTED:") -> toolResp(
                    "finish_turn",
                    """{"decision":"ACTED","auditSummary":"已完成情境主动调节: ${toolOut.take(60).replace("\"", "'")}"}""",
                )
                else -> toolResp(
                    "finish_turn",
                    """{"decision":"NO_OP","auditSummary":"补采核实完毕，全屋平稳无需干预"}""",
                )
            }
        }

        // Step 1 decision routing based on THIS turn's newly appended delta
        return when {
            "开锁" in currentTurnUserText || "把门打开" in currentTurnUserText || "把入户智能门锁" in currentTurnUserText -> toolResp(
                "control_device",
                """{"deviceId":"lock_front","property":"locked","value":false,"reason":"住户请求远程开门"}""",
            )
            isIncomingCallStart -> toolResp(
                "control_device",
                """{"deviceId":"tv_living","property":"volume","value":15,"reason":"客厅接听电话临时调低电视音量"}""",
            )
            "手机通话结束" in currentTurnUserText -> toolResp(
                "control_device",
                """{"deviceId":"tv_living","property":"volume","value":45,"reason":"通话结束恢复电视原音量"}""",
            )
            "火焰" in currentTurnUserText || "疑似烟雾" in currentTurnUserText -> toolResp(
                "notify_owner",
                """{"severity":"INFERRED_EMERGENCY","title":"疑似火光/烟雾复核","body":"视觉画面检测到疑似火光或烟雾，提请 RiskRouter 结合温烟传感强复核"}""",
            )
            ("到家" in currentTurnUserText || "门锁指纹开锁" in currentTurnUserText || "先把客厅灯打开" in currentTurnUserText) &&
                ("light_living(on=false" in currentTurnUserText || "[light_living](on=false" in currentTurnUserText) -> toolResp(
                "control_device",
                """{"deviceId":"light_living","property":"on","value":true,"reason":"家人回家主动点亮客厅主灯"}""",
            )
            else -> toolResp(
                "finish_turn",
                """{"decision":"NO_OP","auditSummary":"全屋温湿度与在场状态平稳，保持宁静勿动"}""",
            )
        }
    }

    private fun toolResp(toolName: String, argsJson: String): ChatCompletionResponse =
        ChatCompletionResponse(
            modelUsed = backendName,
            content = "",
            toolCalls = listOf(ChatToolCall(id = "call_${toolName}_1", name = toolName, argumentsJson = argsJson)),
            finishReason = "tool_calls",
            usage = TokenUsage(promptTokens = 680, cachedPromptTokens = 510, completionTokens = 44, totalTokens = 724),
        )
}

/**
 * Honest fail-safe backend used on real hosts when NEITHER a local GGUF model NOR a cloud gateway API key
 * is configured (Codex #16): NEVER pretends to actuate devices or run scripted demo rules on a real home!
 */
class HonestUnconfiguredBackend : InferenceBackend {
    override val backendName: String = "unconfigured-llm"
    override val supportsVision: Boolean = false

    override suspend fun complete(request: ChatCompletionRequest): ChatCompletionResponse {
        val msg = "当前尚未加载本地推理模型（如 Gemma 4 E4B），也未配置云端大模型网关，因此暂无法理解指令或控制设备。请先在「我的 -> 推理与模型设置」中下载/加载本地模型，或配置云端 API 网关。"
        return ChatCompletionResponse(
            modelUsed = backendName,
            content = msg,
            finishReason = "stop",
            usage = TokenUsage(),
        )
    }
}
