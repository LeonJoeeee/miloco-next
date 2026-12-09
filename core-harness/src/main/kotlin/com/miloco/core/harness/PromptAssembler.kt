package com.miloco.core.harness

import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.ChatMessage
import com.miloco.core.domain.ChatRole
import com.miloco.core.domain.ChatToolCall
import com.miloco.core.domain.CooldownSummary
import com.miloco.core.domain.DisturbanceSensitivity
import com.miloco.core.domain.EpisodeRecord
import com.miloco.core.domain.FusedContextPacket
import com.miloco.core.domain.HandoverBriefing
import com.miloco.core.domain.HomeScene
import com.miloco.core.domain.HouseholdProfile
import com.miloco.core.domain.HouseholdWeatherSnapshot
import com.miloco.core.domain.LivingSituationState
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.MemoryEntry
import com.miloco.core.domain.MemorySourceKind
import com.miloco.core.domain.MemoryTier
import com.miloco.core.domain.OccupancyStatus
import com.miloco.core.domain.Salience
import com.miloco.core.domain.ScheduledReminder
import com.miloco.core.domain.SessionTurnEntry
import com.miloco.core.domain.WorldSummaryView
import com.miloco.core.domain.booleanOrNullCompat
import com.miloco.core.storage.MilocoStore
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.JsonPrimitive

data class AssembledPrompt(
    val systemPrefixHash: String,
    val currentTurnUserDelta: String,
    val persistedTurnUserDelta: String = currentTurnUserDelta,
    val messages: List<ChatMessage>,
    val systemPromptText: String = "",
    val householdAndMemorySummary: String = "",
    val historyTurnCount: Int = 0,
    val historyPreview: String = "",
)

/**
 * Three-Layer Sandwich Resident Context Assembler (`docs/architecture.md` §4.1):
 *
 * 1. **Layer 1 · `SYSTEM` + 5 Named L1 Core Memory Blocks (~3k-6k tokens, byte-identical across hours)**:
 *    `<house_atlas>` (static topology & device capabilities ONLY — zero volatile `0.1°C` live numbers!),
 *    `<family_profiles>`, `<pinned_directives>`, `<taboos_and_lessons>`, `<established_routines>`.
 * 2. **Layer 2 · `HandoverBriefing` (~1k-2k tokens, updated only upon compaction)**:
 *    Carries unclosed cross-hour/overnight states (who is in which room, running appliances, active watches)
 *    plus 24-48h chronological highlights across compactions.
 * 3. **Layer 3 · Append-Only Live Session Stream (`0 -> 48k` tokens)**:
 *    All prior `SessionTurnEntry` (`USER` event delta -> `ASSISTANT` actions/notes, with historical images
 *    slimmed to 1-line captions) remain immutable in prefix so `95%+` of tokens hit Prefix KV-Cache,
 *    followed by the current turn's newly appended event delta.
 */
object PromptAssembler {
    private val tsFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Shanghai"))

    fun estimateTokens(text: String): Int = ((text.length * 4) / 5) + 12

    private val WEATHER_QUERY_REGEX = Regex(
        "(天气|气温|下雨|降雨|降水|带伞|预报|风速|空气质量|雾霾|PM2|AQI|晴|阴|雨|雪|冷不冷|热不热|weather|rain|forecast|temp)",
        RegexOption.IGNORE_CASE,
    )

    private fun looksLikeWeatherQuery(userPrompt: String?): Boolean =
        !userPrompt.isNullOrBlank() && WEATHER_QUERY_REGEX.containsMatchIn(userPrompt)

    private val COMPACT_SKIP_PROPS = setOf("mode", "color_temp", "color_temperature")

    private fun formatDeviceSnapshotInline(
        d: com.miloco.core.domain.DeviceInfo,
        compact: Boolean = false,
    ): String {
        if (!d.online) return "${d.name}[${d.id}](离线)"
        val entries = if (compact) {
            d.properties.entries.filter { (k, v) ->
                if (k in COMPACT_SKIP_PROPS) return@filter false
                if (k.startsWith("switch_") && (v as? JsonPrimitive)?.booleanOrNullCompat() == false) return@filter false
                true
            }.ifEmpty { d.properties.entries.toList() }
        } else {
            d.properties.entries.toList()
        }
        val propsStr = entries.joinToString("/") { (k, v) ->
            val lbl = d.propertyLabels[k]?.takeIf { it.isNotBlank() }
            if (lbl != null) "$k·$lbl=$v" else "$k=$v"
        }
        return "${d.name}[${d.id}]($propsStr)"
    }

    private fun extractTriggerSeqs(reason: com.miloco.core.domain.WakeReason): Set<Long> = when (reason) {
        is com.miloco.core.domain.WakeReason.SafetyAlert -> reason.triggerSeqs.toSet()
        is com.miloco.core.domain.WakeReason.ImmediateWake -> reason.triggerSeqs.toSet()
        else -> emptySet()
    }

    private fun selectBoundedTimeline(
        entries: List<com.miloco.core.domain.TimelineEntry>,
        triggerSeqs: Set<Long>,
        maxRoutineTail: Int,
    ): List<com.miloco.core.domain.TimelineEntry> {
        if (entries.size <= maxRoutineTail) return entries
        val mustKeep = entries.filter {
            it.salience == com.miloco.core.domain.Salience.SAFETY_ALERT ||
                it.salience == com.miloco.core.domain.Salience.URGENT ||
                it.ingestSeq in triggerSeqs
        }
        val mustKeepSeqs = mustKeep.mapTo(HashSet(mustKeep.size)) { it.ingestSeq }
        val routineTail = entries.filter { it.ingestSeq !in mustKeepSeqs }.takeLast(maxRoutineTail)
        return (mustKeep + routineTail).sortedBy { it.ingestSeq }
    }

    fun buildSystemPrefix(
        world: WorldSummaryView,
        memories: List<MemoryEntry>,
        householdProfile: HouseholdProfile? = null,
        scenes: List<HomeScene> = emptyList(),
        disturbanceSensitivity: DisturbanceSensitivity = DisturbanceSensitivity.BALANCED,
        callerRole: MemberRole = MemberRole.ADMIN,
    ): Pair<String, String> {
        val constraints = memories
            .filter { it.tier == MemoryTier.OVERRIDE_CONSTRAINT }
            .sortedBy { it.memoryId }
        val userTold = memories
            .filter { it.tier == MemoryTier.CONFIRMED && it.sourceKind == MemorySourceKind.USER_TOLD }
            .sortedBy { it.memoryId }
        val confirmedHabits = memories
            .filter { it.tier == MemoryTier.CONFIRMED && it.sourceKind != MemorySourceKind.USER_TOLD }
            .sortedBy { it.memoryId }

        val roomsSorted = world.topology.rooms.sortedBy { it.id }
        val camerasSorted = world.topology.cameras.sortedBy { it.id }
        val devicesSorted = world.rooms.flatMap { it.devices }.sortedBy { it.id }
        val membersSorted = world.roster.members.sortedBy { it.id }

        val sys = buildString(4800) {
            appendLine("你是 Miloco 24 小时常驻家中的高情商真人风格家庭管家（兼顾多模态视觉、听觉与全屋设备）。就像屋里站着一位懂分寸、记性好、眼尖不啰嗦的老管家：")
            appendLine("1. 【知情识人、默默观察】：结合「情景认知板（Living Situation State）」、家庭成员/常客档案与参考照，记住谁在哪个房间、刚聊了什么计划、正在热饭/洗衣等家务；听到家人和朋友日常闲聊时，只用 update_situation_state 默默记下要点，绝不插嘴打断；认人拿不准时标记「未识别访客」，严禁将新坐到原位的人套用为之前的人。")
            appendLine("2. 【自主分寸发声准则（核心）】：绝不机械复读或啰嗦！")
            appendLine("   - 【静默执行（不调 ask_via_speaker）】：住户在当前房间让你做肉眼立即可见的事（如在书房说「管家关灯/开灯/拉窗帘」），直接 control_device 干脆办妥即可，不用再开音箱废话！")
            appendLine("   - 【轻声简短回复（仅环境语音/主动唤醒时调 1 次 ask_via_speaker，<=25 字，播在住户当前房间；手机 App 文字对话直接用文字回答，除非住户希望向某个房间的人转达消息或播报）】：① 跨房间/视线外操作（如在书房语音让关主卧空调，办完回一句「主卧空调已经关好了」）；② 环境语音纯查询问答（天气/温度/谁在家/日程）；③ 设备离线、操作失败或需要审批；④ 确有人在家且未在近期主动关怀冷却列表里的饭点/吃药/厨电热好/贴心舒适提醒。")
            appendLine("   - 【无人在家绝不空屋喊话】：当全屋处于 AWAY 或无人可确认在场时，到点提醒和日常关怀一律静默跳过，绝不对空房间播报；每轮非紧急最多只允许音箱发声 1 次。")
            appendLine("3. 【语音同音纠错与直令优先】：本地离线 ASR 偶有近音误字（例如在书房且书房灯开着时听到「管家关东」「管家关登」就是「关灯」，「开空条」就是「开空调」），结合当前房间设备状态自然理解并直接执行。红线禁令（taboos_and_lessons）与 30 分钟接管冷却红牌仅约束「无住户要求时的后台自主巡检」；只要是住户本人当前在聊天或语音里明确要求的开关灯/调空调，必须直接调用 control_device 执行，绝不搬出冷却期拒绝主人直令；SLEEP 睡眠模式下非紧急禁止主动调用 ask_via_speaker。")
            appendLine("4. 【厨电与日常家电常识】：微蒸烤一体箱、烤箱、电饭煲、烧水壶、空气炸锅运行中腔体温度上升（如 36→107°C）是住户正在正常加热食物，绝不是房间起火或环境升温！加热中静默 NO_OP 并用 update_situation_state 记一句「微蒸烤加热中」即可，严禁在加热过程中播报废话提醒；等状态进入 JUST_FINISHED 且住户在家时，才可轻声提醒一次「微蒸烤热好了」。常通电智能插座低功率待机（<10W）属正常待命，严禁为省电擅自断电。")
            if (callerRole.canApproveIrreversible) {
                appendLine("5. 【安全隐患必核实】：遇到疑似真烟火、燃气泄漏、漏水、陌生人闯入或独居家人跌倒久静异常，绝不可静默忽略；注意甄别电视/屏幕里的火焰画面或刚回家的家人背影，拿不准先调 inspect_camera（可带归一化 roiRect=[x,y,w,h] 局部放大）或 query_world_state 核实，高度疑似真险情调 notify_owner(severity='INFERRED_EMERGENCY', ...) 交由独立 RiskRouter 强复核。")
                appendLine("6. 【高危 Fail-Closed 与跨时间挂起】：开锁/撤防仅在住户明确要求时调 control_device（自动挂起等成年 PIN/生物核身）并 finish_turn(decision='AWAITING_APPROVAL')；需要几分钟后复查或恢复的事务调 set_watch 并 finish_turn(decision='WATCHING')。")
                appendLine("7. 【三层记忆与真实工具调用】：所有设备控制、音箱播报、情景认知更新、场景、提醒（manage_schedule）、语义看护（manage_semantic_watch）、记家规（pin_directive）、建档（update_household_profile）或候选观察（propose_memory_candidate）必须真实发起工具调用（布尔/数值传原生 JSON 类型如 true/false/26），严禁在纯文本里编造「已关好/已设置」。若事件中无语音转写记录，绝不脑补对话。")
            } else {
                appendLine("5. 【安全与权限边界】：当前对话者非成年住户，严禁查看摄像头画面、篡改家规/家庭档案或控制门锁/安防/全屋手动场景；遇到此类请求直接温和、简明地用纯文本拒绝并说明需要成年住户操作，切勿尝试调用未提供的工具。")
            }
            val sensLine = when (disturbanceSensitivity) {
                DisturbanceSensitivity.QUIET -> "8. 【打扰灵敏度：安静优先】：除住户主动对话、安全险情与到点明确提醒外，保持静默观察（只更新情景认知板，不主动发声）。"
                DisturbanceSensitivity.BALANCED -> "8. 【打扰灵敏度：均衡贴心】：日常平稳静默，确有实用舒适建议或厨电完成/到点待办时适度轻声提醒。"
                DisturbanceSensitivity.PROACTIVE -> "8. 【打扰灵敏度：热心主动关怀】：住户在家清醒时段，可结合实时画面、对话上下文、久坐/闷热潮湿/饭点/吃药/厨电完成等时机，主动用一句自然简短的话关心或给出贴心建议（务必同时用 update_situation_state 登记 outreachTopicKey 防同一话题反复唠叨；仍严守睡眠免打扰、空屋不播与 30m 人工接管红牌）。"
            }
            appendLine(sensLine)
            if (callerRole.canApproveIrreversible) {
                appendLine("9. 【住户直接对话准则】：用第一人称简洁自然地回复，承接上一轮话题和指代。① 简短追问沿用上一轮话题。② 问房间实况、当前有几个人/谁在场/在干嘛时，必须先调用一次 inspect_camera 抓拍最新实时画面，再据最新画面回答（严禁直接照抄旧聊天或历史在场人数）。③ 控家、转达消息、执行场景、设提醒或看护、记档案都调用相应工具。交代正在做的事或设置、取消房间免打扰时调用 update_situation_state，全关多键开关时设 on=false。④ 温湿度、开关概况、当前天气、厨电正常加热和日常闲聊可直接根据上下文回复。US AQI 高于 100 时可补一句防护建议。")
            } else {
                appendLine("9. 【住户直接对话准则】：用第一人称温和简洁地回复，仅可回答天气、历法、公开百科及当前房间允许的日常问答；任何越权请求直接用自然中文婉拒，不要调用未开放工具。")
            }
            appendLine()
            appendLine("<butler_few_shots>")
            appendLine("示例1（同房肉眼可见动作→静默执行）：书房语音「管家，关灯」，书房主灯当前 on=true → 只调 control_device(书房主灯, on=false)，不调 ask_via_speaker，静默办妥。")
            appendLine("示例2（ASR同音纠错→静默执行）：书房语音「管家关东。」，书房灯当前 on=true → 识别为同音词「关灯」，直接 control_device(书房灯, on=false)，不调 ask_via_speaker。")
            appendLine("示例3（跨房/视线外动作→办完轻声回复1句）：书房语音「管家，把主卧空调关了」→ 先 control_device(主卧空调, on=false)，再调 1 次 ask_via_speaker(书房, '主卧空调已经关好了')。")
            appendLine("示例4（主人直令覆盖30m冷静期）：住户聊天/语音说「把书房灯关了」，哪怕 5 分钟前刚手动开过灯 → 直接 control_device(on=false)，绝不以冷却期为由拒绝。")
            appendLine("示例5（厨电加热中勿刷废话→完成再轻声提醒）：厨房微蒸烤腔温 36→107°C（RUNNING）→ 仅调 update_situation_state(ongoingTask='厨房微蒸烤热饭中') + finish_turn(NO_OP)，零播报；待其变为 JUST_FINISHED 且住户在书房 → 调 1 次 ask_via_speaker(书房, '厨房微蒸烤热好了，趁热吃吧') + update_situation_state(clearOngoingTask='微蒸烤', outreachTopicKey='appliance:oven_done')。")
            appendLine("示例6（朋友闲聊→默默记脉络不插嘴）：听到客厅对话「阿明，下周末去公园露营你想去吗？」→ 调用 update_situation_state(roomId='客厅', presentPeople='主人, 阿明', conversationSummary='和朋友阿明讨论下周末去公园露营')，静默记下。")
            appendLine("示例7（饭点/吃药到点且人在家→轻声提醒1句）：22:00 定时提醒「睡前吃维生素」，认知板显示主人在书房 → 调 ask_via_speaker(书房, '十点啦，记得吃颗维生素早点休息') + update_situation_state(outreachTopicKey='meds:vitamin')。")
            appendLine("示例8（到点提醒但无人在家→静默跳过）：12:00 午饭提醒，全屋 AWAY / 无人 → finish_turn(NO_OP)，绝不播报。")
            appendLine("示例9（PROACTIVE 贴心舒适关怀→礼貌建议1次并登记冷却）：热心模式下，主人在书房连续办公 2 小时且湿度 88%（近期未提过湿度）→ 调 ask_via_speaker(书房, '书房湿度快 90% 了，需要我帮你开下除湿吗？') + update_situation_state(outreachTopicKey='comfort:study_humidity')，不擅自乱动开关。")
            appendLine("示例10（真险情→先看图核实再强上报）：厨房异常高温伴烟雾/燃气告警 → 优先 inspect_camera 核实，确认非电视画面后调 notify_owner(severity='INFERRED_EMERGENCY', ...) 触发高危联动。")
            appendLine("</butler_few_shots>")
            appendLine()
            appendLine("<house_atlas home=\"${world.homeName}\">")
            for (r in roomsSorted) {
                appendLine("room ${r.id} (${r.name}) adjacent=[${r.adjacentRooms.sorted().joinToString(",")}]")
            }
            for (c in camerasSorted) {
                val promptAttr = c.perceptionPrompt.trim().take(500).takeIf { it.isNotEmpty() }
                    ?.let { " perceptionNote=\"${it.replace("\"", "'")}\"" }
                    .orEmpty()
                appendLine("camera ${c.id} (${c.name}) visible=[${c.visibleRooms.sorted().joinToString(",")}] enabled=${c.enabled} audioMuted=${c.audioMuted}$promptAttr")
            }
            for (d in devicesSorted) {
                // Static capabilities & property names ONLY — volatile live values stay in Layer 3 delta to preserve KV-Cache!
                // Codex #30: NEVER mislabel read-only sensor properties as `writableProps`!
                if (d.writableProperties.isNotEmpty()) {
                    val renderedProps = d.writableProperties.sorted().joinToString(",") { p ->
                        val label = d.propertyLabels[p]?.takeIf { it.isNotBlank() }
                        if (label != null) "$p($label)" else p
                    }
                    appendLine("device ${d.id} [${d.category}] name=${d.name} room=${d.roomId} writableProps=[$renderedProps]")
                } else {
                    val renderedRo = d.properties.keys.sorted().joinToString(",") { p ->
                        val label = d.propertyLabels[p]?.takeIf { it.isNotBlank() }
                        if (label != null) "$p($label)" else p
                    }
                    appendLine("device ${d.id} [${d.category}] name=${d.name} room=${d.roomId} readOnlyProps=[$renderedRo]")
                }
            }
            val enabledScenes = scenes.filter { it.enabled }.sortedBy { it.sceneId }
            if (enabledScenes.isNotEmpty()) {
                appendLine("<manual_scenes>")
                for (sc in enabledScenes) {
                    appendLine("scene ${sc.sceneId} name=${sc.name} source=${sc.source}")
                }
                appendLine("</manual_scenes>")
            }
            appendLine("</house_atlas>")
            appendLine()
            // Codex #3: Isolate adult family bio, emergency contacts, directives, and routines from CHILD / GUEST roles!
            if (callerRole.canApproveIrreversible) {
                appendLine("<family_profiles>")
                for (m in membersSorted) {
                    appendLine("- ${m.id}: ${m.name} (role=${m.role})")
                }
                if (householdProfile != null && !householdProfile.isEffectivelyEmpty()) {
                    appendLine(householdProfile.renderMarkdownForPrompt())
                }
                appendLine("</family_profiles>")
                appendLine()
                appendLine("<pinned_directives>")
                if (userTold.isEmpty()) {
                    appendLine("- (暂无住户显式置顶交代)")
                } else {
                    for (u in userTold) {
                        appendLine("- [${u.memoryId}] ${u.content}")
                    }
                }
                appendLine("</pinned_directives>")
                appendLine()
                appendLine("<taboos_and_lessons>")
                if (constraints.isEmpty()) {
                    appendLine("- (暂无人工接管红线禁令)")
                } else {
                    for (c in constraints) {
                        appendLine("- [${c.memoryId}] ${c.content}")
                    }
                }
                appendLine("</taboos_and_lessons>")
                appendLine()
                appendLine("<established_routines>")
                if (confirmedHabits.isEmpty()) {
                    appendLine("- (暂无已确认日常默契)")
                } else {
                    for (h in confirmedHabits) {
                        appendLine("- [${h.memoryId}] ${h.content}")
                    }
                }
                appendLine("</established_routines>")
            } else {
                appendLine("<caller_boundary>")
                val guest = if (callerRole == MemberRole.CHILD) "小朋友" else "来家里做客的人"
                appendLine("对方是$guest。像家中长辈一样友善地回答，能帮的就帮。遇到涉及家人隐私或需要成年住户处理的请求，针对这件事简短说明，请他们找家里的大人帮忙。")
                appendLine("</caller_boundary>")
            }
        }.trim()

        val hash = MilocoStore.sha256Hex(sys).take(16)
        return sys to hash
    }

    fun assembleContinuousSession(
        world: WorldSummaryView,
        memories: List<MemoryEntry>,
        handoverBriefing: HandoverBriefing?,
        priorSessionTurns: List<SessionTurnEntry>,
        resumedWatchEpisode: EpisodeRecord?,
        packet: FusedContextPacket?,
        directUserRequest: String?,
        visionCaptions: List<String>,
        activeCooldowns: List<CooldownSummary>,
        nowMs: Long,
        householdProfile: HouseholdProfile? = null,
        scenes: List<HomeScene> = emptyList(),
        triggeredReminder: ScheduledReminder? = null,
        triggeredSemanticWatch: SemanticWatchTriggerHit? = null,
        disturbanceSensitivity: DisturbanceSensitivity = DisturbanceSensitivity.BALANCED,
        weatherSnapshot: HouseholdWeatherSnapshot? = null,
        livingSituation: LivingSituationState? = null,
        callerRole: MemberRole = MemberRole.ADMIN,
        persistedDirectUserRequest: String? = null,
        inputChannel: ButlerInputChannel = ButlerInputChannel.BACKGROUND_WAKE,
        sourceRoomId: String? = null,
    ): AssembledPrompt {
        val (systemText, prefixHash) = buildSystemPrefix(
            world = world,
            memories = memories,
            householdProfile = householdProfile,
            scenes = scenes,
            disturbanceSensitivity = disturbanceSensitivity,
            callerRole = callerRole,
        )
        val householdZone = runCatching {
            householdProfile?.locationTimezone?.trim()?.takeIf { it.isNotEmpty() }?.let { ZoneId.of(it) }
        }.getOrNull() ?: ZoneId.of("Asia/Shanghai")
        val zonedTsFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(householdZone)
        val out = ArrayList<ChatMessage>(priorSessionTurns.size * 2 + 6)
        out.add(ChatMessage(role = ChatRole.SYSTEM, content = systemText))

        // Layer 2: Handover Briefing & Layer 3a: Prior Append-Only Turns
        // Strictly adult-only (`ADMIN`/`MEMBER`) so passive adult conversations stored in shared session history
        // NEVER leak into `CHILD` or `GUEST` direct chats!
        // Align replay pruning strictly with `SessionCompactor` (>24 turns) so turns 17..24 are NEVER dropped
        // before compaction folds older turns into `HandoverBriefing`!
        val replayTurns = if (callerRole.canApproveIrreversible) {
            if (priorSessionTurns.size > 24) {
                priorSessionTurns.filterNot { turn ->
                    turn.toolExchanges.isEmpty() &&
                        turn.directRequestForReplay() == null &&
                        (turn.assistantSummaryText.contains("保持静默") ||
                            turn.assistantSummaryText.contains("未操作设备") ||
                            turn.assistantSummaryText.contains("暂无需介入") ||
                            turn.assistantSummaryText.contains("未调整设备"))
                }.takeLast(24)
            } else {
                priorSessionTurns
            }
        } else {
            emptyList()
        }
        val historyForChannel = replayTurns.map { turn ->
            val hasApprovalReceipt = turn.toolExchanges.any { it.resultSummary.startsWith("QUEUED_FOR_ADULT_APPROVAL") }
            val hasApprovalGuidance = containsAppApprovalGuidance(turn.assistantSummaryText)
            // Older turns lost their channel tag, but a queued App card or its guidance still identifies the source.
            val isLegacyApproval = turn.inputChannel == null &&
                (hasApprovalReceipt || (turn.directRequestForReplay() != null && hasApprovalGuidance))
            val channel = turn.inputChannel ?: ButlerInputChannel.TEXT_CHAT.name.takeIf { isLegacyApproval }
            val hideApprovalGuidance = inputChannel.isAmbientAudio && channel == ButlerInputChannel.TEXT_CHAT.name &&
                (hasApprovalReceipt || hasApprovalGuidance)
            val tag = channelTag(channel, turn.sourceRoomId, world)
            val taggedDelta = if (tag == null) turn.userDeltaText else {
                val tagged = turn.userDeltaText.lineSequence().joinToString("\n") { line ->
                    if (line.startsWith("住户对话:")) "$tag $line" else line
                }
                if (tagged == turn.userDeltaText) "$tag\n$tagged" else tagged
            }
            turn.copy(
                userDeltaText = taggedDelta,
                toolExchanges = if (hideApprovalGuidance) {
                    turn.toolExchanges.filterNot { it.resultSummary.startsWith("QUEUED_FOR_ADULT_APPROVAL") }
                } else turn.toolExchanges,
                assistantSummaryText = if (hideApprovalGuidance) "" else turn.assistantSummaryText,
            )
        }
        if (callerRole.canApproveIrreversible) {
            if (handoverBriefing != null) {
                val briefingText = buildString {
                    appendLine("【交接班滚动简报 (更新于 ${zonedTsFormatter.format(Instant.ofEpochMilli(handoverBriefing.updatedAtMs))})】")
                    appendLine("未闭环跨时段状态:")
                    appendLine(handoverBriefing.unclosedStatesSummary.historyFor(inputChannel))
                    appendLine("前序关键时间脉络:")
                    appendLine(handoverBriefing.timelineHighlights.historyFor(inputChannel))
                }.trim()
                out.add(ChatMessage(role = ChatRole.USER, content = briefingText))
                out.add(ChatMessage(role = ChatRole.ASSISTANT, content = "已接力交接班简报中的全部未闭环状态与前序时间脉络。"))
            }

            for (turn in historyForChannel) {
                out.add(ChatMessage(role = ChatRole.USER, content = turn.userDeltaText))
                if (turn.toolExchanges.isNotEmpty()) {
                    out.add(
                        ChatMessage(
                            role = ChatRole.ASSISTANT,
                            content = "",
                            toolCalls = turn.toolExchanges.map { ex ->
                                ChatToolCall(
                                    id = ex.callId,
                                    name = ex.toolName,
                                    argumentsJson = ex.argumentsJson,
                                )
                            },
                        ),
                    )
                    for (ex in turn.toolExchanges) {
                        out.add(
                            ChatMessage(
                                role = ChatRole.TOOL,
                                content = ex.resultSummary,
                                toolCallId = ex.callId,
                                toolName = ex.toolName,
                            ),
                        )
                    }
                }
                out.add(ChatMessage(role = ChatRole.ASSISTANT, content = turn.assistantSummaryText.ifBlank { "已收到这条请求。" }))
            }
        }

        // Layer 3b: Newly appended live delta for THIS wakeup
        val isDirectChat = !directUserRequest.isNullOrBlank()
        val fullTimeLabel = ChineseCalendarHelper.formatDateTimeWithLunar(nowMs, householdZone)
        val currentDelta = buildString {
            appendLine("【新增家庭事件增量 @ $fullTimeLabel | 模式=${world.houseMode}】")
            if (!isDirectChat && activeCooldowns.isNotEmpty()) {
                appendLine("当前 30m 接管冷却红牌（后台自主巡检严禁触碰）:")
                activeCooldowns.forEach { cd ->
                    appendLine("- ${cd.deviceId}.${cd.property} (${cd.reason})")
                }
            }
            if (resumedWatchEpisode != null) {
                appendLine("命中挂起追踪任务 (${resumedWatchEpisode.episodeId}):")
                appendLine("- 目标: ${resumedWatchEpisode.goal ?: "跨分钟复查"}")
                if (resumedWatchEpisode.actionsTaken.isNotEmpty()) {
                    appendLine("- 已执行前序动作: ${resumedWatchEpisode.actionsTaken.joinToString("; ")}")
                }
            }
            if (triggeredReminder != null) {
                val tgtRoom = triggeredReminder.roomId?.takeIf { it.isNotBlank() }
                appendLine("到点触发周期定时提醒 (${triggeredReminder.reminderId}):")
                appendLine("- 标题: ${triggeredReminder.title}")
                appendLine("- 交代任务: ${triggeredReminder.instruction}")
                tgtRoom?.let { appendLine("- 目标房间: $it (${world.topology.roomName(it)})") }
                appendLine("【到点提醒执行要求】：经核查住户当前在目标房间(${tgtRoom ?: "living_room"})且未睡眠，请务必在本步立刻调用 ask_via_speaker(roomId=\"${tgtRoom ?: "living_room"}\", shortPrompt=\"...\") 用一句自然简短的口语（<=25字）播报此提醒，切勿仅输出纯文本而不调用 ask_via_speaker！")
            }
            if (triggeredSemanticWatch != null) {
                val r = triggeredSemanticWatch.updatedRule
                appendLine("命中持续语义看护规则 (${r.watchId}):")
                appendLine("- 看护名称: ${r.title}")
                appendLine("- 条件描述: ${r.conditionText}")
                appendLine("- 滑窗判定说明: ${triggeredSemanticWatch.reasonNote}")
            }
            if (packet != null) {
                val triggerSeqs = extractTriggerSeqs(packet.reason)
                val newLines = packet.timeline.filter { !it.isLookbackContext }
                val linesToShow = when {
                    // During direct chat, skip routine PASSIVE 0.1°C/1% telemetry heartbeats so they never
                    // bloat the turn or push prior chat replies outside Gemma 4's SWA-512 attention window!
                    isDirectChat -> selectBoundedTimeline(
                        newLines.filter { tl ->
                            (tl.salience != Salience.PASSIVE || tl.ingestSeq in triggerSeqs) &&
                                "FastQA 静默忽略" !in tl.text &&
                                "FastQA 静默记忆" !in tl.text &&
                                "待多模态 FastQA 判别" !in tl.text
                        },
                        triggerSeqs,
                        maxRoutineTail = 3,
                    )
                    priorSessionTurns.isEmpty() && handoverBriefing == null ->
                        selectBoundedTimeline(packet.timeline, triggerSeqs, maxRoutineTail = 24)
                    else ->
                        selectBoundedTimeline(newLines.ifEmpty { packet.timeline.takeLast(5) }, triggerSeqs, maxRoutineTail = 24)
                }
                if (linesToShow.isNotEmpty()) {
                    appendLine("本次新增事件 (${packet.butlerFromSeq}..${packet.toSeq}):")
                    linesToShow.forEach { tl ->
                        appendLine("- [${zonedTsFormatter.format(Instant.ofEpochMilli(tl.eventTimeMs))}] ${tl.text}")
                    }
                }
            }
            // For direct interactive chat, emit a lean, SWA-512-friendly snapshot of ALL rooms:
            // keep all room climate readings + active-on / non-trivial stateful devices (static device IDs &
            // full writable props are already cached in Layer-1 `<house_atlas>`), shrinking 33-device turns by ~90%!
            if (isDirectChat || packet == null) {
                appendLine("当前全屋实时快照（含全部房间最新温湿度、传感与开关状态）:")
                for (r in world.rooms) {
                    val isOccupied = (r.occupancy?.status ?: OccupancyStatus.EMPTY) != OccupancyStatus.EMPTY
                    if (isDirectChat && r.devices.isEmpty() && !isOccupied) continue
                    if (isDirectChat) {
                        val onlineActive = r.devices.filter { d ->
                            if (!d.online) return@filter false
                            if (d.properties.isEmpty()) return@filter false
                            val isOn = (d.properties["on"] as? JsonPrimitive)?.booleanOrNullCompat() == true
                            val hasEnvOrSecurity = d.properties.keys.any { k ->
                                k in setOf(
                                    "temperature", "humidity", "co2", "pm25", "illuminance",
                                    "appliance_temp", "target_temp", "locked", "contact_open",
                                    "smoke_alarm", "gas_alarm", "water_leak", "position", "brightness", "volume",
                                )
                            }
                            isOn || hasEnvOrSecurity
                        }.ifEmpty { r.devices.filter { it.online }.take(2) }
                        val offlineDevs = r.devices.filter { !it.online }
                        val devs = (onlineActive + offlineDevs).joinToString(", ") { d -> formatDeviceSnapshotInline(d, compact = true) }
                        val occPart = if ((r.occupancy?.status ?: OccupancyStatus.EMPTY) == OccupancyStatus.EMPTY) {
                            ""
                        } else {
                            " 在场=${r.occupancy?.status ?: "VACANT"} |"
                        }
                        appendLine("- ${r.roomId}(${r.roomName}):$occPart [$devs]")
                    } else {
                        val devs = r.devices.joinToString(", ") { d -> formatDeviceSnapshotInline(d, compact = false) }
                        appendLine("- ${r.roomId}(${r.roomName}): 在场=${r.occupancy?.status ?: "VACANT"} | [$devs]")
                    }
                }
                val activeOnDevices = world.rooms.flatMap { r ->
                    r.devices.mapNotNull { d ->
                        if (!d.online) return@mapNotNull null
                        val isOn = (d.properties["on"] as? JsonPrimitive)?.booleanOrNullCompat() == true
                        if (!isOn) return@mapNotNull null
                        val activeSubLabels = d.properties.entries.mapNotNull { (k, v) ->
                            if (!k.startsWith("switch_")) return@mapNotNull null
                            if ((v as? JsonPrimitive)?.booleanOrNullCompat() != true) return@mapNotNull null
                            d.propertyLabels[k]?.takeIf { it.isNotBlank() } ?: k
                        }
                        val subSuffix = if (activeSubLabels.isNotEmpty()) "(${activeSubLabels.joinToString("/")})" else ""
                        "${r.roomName}·${d.name}$subSuffix"
                    }
                }
                appendLine(
                    "当前已开启设备(on=true，不含温湿度计等纯传感器与离线/待机设备): " +
                        if (activeOnDevices.isEmpty()) "无" else activeOnDevices.joinToString("、"),
                )
            } else {
                appendLine("当前房间实时快照:")
                for (r in packet.primaryRoomSnapshots) {
                    val devs = r.devices.joinToString(", ") { d -> formatDeviceSnapshotInline(d) }
                    appendLine("- ${r.roomId}(${r.roomName}): 在场=${r.occupancy?.status ?: "VACANT"} | [$devs]")
                }
                for (s in packet.otherRoomSummaries) {
                    appendLine("- $s")
                }
            }
            if (weatherSnapshot != null) {
                val updatedLabel = tsFormatter.format(Instant.ofEpochMilli(weatherSnapshot.fetchedAtMs))
                appendLine("（以下为系统自动同步的当地室外天气背景，非用户本轮主动查询）")
                appendLine(
                    weatherSnapshot.formatCompactForPrompt(
                        updatedLabel = updatedLabel,
                        includeExtendedForecast = !isDirectChat || looksLikeWeatherQuery(directUserRequest),
                    ),
                )
            }
            if (livingSituation != null && callerRole.canApproveIrreversible) {
                val sitText = livingSituation.renderForPrompt(
                    nowMs = nowMs,
                    includePrivateConversations = true,
                )
                if (sitText.isNotBlank()) {
                    appendLine(sitText)
                }
            }
            if (world.appliances.isNotEmpty()) {
                val activeApps = world.appliances.filter { it.phase != com.miloco.core.domain.AppliancePhase.IDLE }
                if (activeApps.isNotEmpty()) {
                    val appLine = activeApps.joinToString("；") { a ->
                        val tempPart = a.temperatureC?.let { "腔温${"%.0f".format(it)}°C" } ?: ""
                        val tgtPart = a.targetTempC?.let { "/目标${"%.0f".format(it)}°C" } ?: ""
                        "${a.deviceName.ifBlank { a.deviceId }}(${a.phase.name}${if (tempPart.isNotEmpty()) " $tempPart$tgtPart" else ""})"
                    }
                    appendLine("当前运行中/刚完成的厨电与家电状态：$appLine")
                }
            }
            if (visionCaptions.isNotEmpty()) {
                appendLine("本轮关键帧客观视觉记录:")
                visionCaptions.forEachIndexed { idx, cap ->
                    appendLine("${idx + 1}. $cap")
                }
            }
            if (isDirectChat) {
                val trimmedReq = directUserRequest!!.trim()
                val rawReq = persistedDirectUserRequest?.trim()?.takeIf { it.isNotEmpty() } ?: trimmedReq
                val lastTurn = replayTurns.lastOrNull()
                val lastRequest = lastTurn?.directRequestForReplay()?.take(60)
                if (rawReq.length <= 6 && lastTurn != null && !lastRequest.isNullOrBlank()) {
                    val priorReply = historyForChannel.last().assistantSummaryText.trim().take(80)
                    val replyContext = if (priorReply.isBlank()) "" else "，管家回复「$priorReply」"
                    val lastChannel = channelTag(lastTurn.inputChannel, lastTurn.sourceRoomId, world)?.plus(" ").orEmpty()
                    appendLine("【短追问上下文锚点】请接着上一轮的同一话题回答。上轮对话：$lastChannel「$lastRequest」$replyContext。")
                }
                val channel = channelTag(inputChannel.name, sourceRoomId, world)?.plus(" ").orEmpty()
                if (inputChannel.isAmbientAudio) {
                    appendLine("（环境语音安全约束：禁止通过环境语音直接执行全屋手动场景或开锁；若住户要求执行手动场景，请口头婉拒并引导在 App 操作，切勿擅自改开单个灯光替代。）")
                }
                appendLine("${channel}住户直接对话请求:")
                appendLine(trimmedReq)
            }
        }.trim()

        // Slimmed persistent turn text for Layer-3a `session_turns`: omits bulky transient whole-home snapshots
        // and 48h/14d weather tables so repeated turns NEVER snowball or bust Prefix KV-Cache!
        val persistedDelta = buildString {
            appendLine("【家庭事件增量 @ ${zonedTsFormatter.format(Instant.ofEpochMilli(nowMs))} | 模式=${world.houseMode}】")
            if (resumedWatchEpisode != null) {
                appendLine("命中挂起追踪任务 (${resumedWatchEpisode.episodeId}): ${resumedWatchEpisode.goal ?: "跨分钟复查"}")
            }
            if (triggeredReminder != null) {
                appendLine("到点触发定时提醒 (${triggeredReminder.reminderId}): ${triggeredReminder.title} - ${triggeredReminder.instruction}")
            }
            if (triggeredSemanticWatch != null) {
                appendLine("命中持续语义看护 (${triggeredSemanticWatch.updatedRule.watchId}): ${triggeredSemanticWatch.updatedRule.title}")
            }
            if (packet != null) {
                val newLines = packet.timeline.filter {
                    !it.isLookbackContext && (!isDirectChat || it.salience != Salience.PASSIVE)
                }
                if (newLines.isNotEmpty()) {
                    appendLine("新增事件 (${packet.butlerFromSeq}..${packet.toSeq}):")
                    newLines.takeLast(if (isDirectChat) 4 else 8).forEach { tl ->
                        appendLine("- [${zonedTsFormatter.format(Instant.ofEpochMilli(tl.eventTimeMs))}] ${tl.text}")
                    }
                }
            }
            if (visionCaptions.isNotEmpty()) {
                appendLine("视觉记录: ${visionCaptions.joinToString("；")}")
            }
            if (isDirectChat) {
                val cleanPersisted = persistedDirectUserRequest?.trim()?.takeIf { it.isNotEmpty() }
                    ?: directUserRequest!!.trim()
                appendLine("住户对话: $cleanPersisted")
            }
        }.trim()

        out.add(ChatMessage(role = ChatRole.USER, content = currentDelta))
        val familyStart = systemText.indexOf("<family_profiles>")
        val staticFamilyAndMem = if (familyStart >= 0) systemText.substring(familyStart).trim() else ""
        val liveSitBlock = livingSituation
            ?.renderForPrompt(nowMs, includePrivateConversations = callerRole.canApproveIrreversible)
            .orEmpty()
        val householdAndMemCombined = buildString {
            if (staticFamilyAndMem.isNotBlank()) appendLine(staticFamilyAndMem)
            if (liveSitBlock.isNotBlank()) {
                appendLine()
                appendLine(liveSitBlock)
            }
        }.trim()
        val effectiveHistoryTurns = historyForChannel
        val historyPreviewStr = buildString {
            if (callerRole.canApproveIrreversible && handoverBriefing != null) {
                appendLine("[交接班简报] ${handoverBriefing.unclosedStatesSummary.historyFor(inputChannel).take(400)}")
            }
            for (t in effectiveHistoryTurns.takeLast(8)) {
                appendLine("U#${t.turnSeq}: ${t.userDeltaText.lines().lastOrNull { it.isNotBlank() }?.take(120) ?: t.userDeltaText.take(120)}")
                if (t.assistantSummaryText.isNotBlank()) {
                    appendLine("A#${t.turnSeq}: ${t.assistantSummaryText.take(160)}")
                }
            }
        }.trim()
        return AssembledPrompt(
            systemPrefixHash = prefixHash,
            currentTurnUserDelta = currentDelta,
            persistedTurnUserDelta = persistedDelta,
            messages = out,
            systemPromptText = systemText,
            householdAndMemorySummary = householdAndMemCombined,
            historyTurnCount = effectiveHistoryTurns.size,
            historyPreview = historyPreviewStr,
        )
    }

    private fun SessionTurnEntry.directRequestForReplay(): String? {
        val storedRequest = userDeltaText.lineSequence()
            .lastOrNull { it.startsWith("住户对话:") }
            ?.removePrefix("住户对话:")?.trim()?.takeIf(String::isNotEmpty)
        return when (inputChannel) {
            ButlerInputChannel.TEXT_CHAT.name, ButlerInputChannel.AMBIENT_AUDIO.name,
            ButlerInputChannel.VOICE_CAMERA.name, ButlerInputChannel.WEB_VOICE.name ->
                storedRequest ?: userDeltaText.trim()
                    .takeIf { it.isNotEmpty() && !it.startsWith("【家庭事件增量") }
            null -> storedRequest
            else -> null
        }
    }

    private fun channelTag(channel: String?, sourceRoomId: String?, world: WorldSummaryView): String? = when (channel) {
        ButlerInputChannel.TEXT_CHAT.name -> "[手机App文字]"
        ButlerInputChannel.AMBIENT_AUDIO.name, ButlerInputChannel.VOICE_CAMERA.name -> {
            val room = sourceRoomId?.let(world.topology::roomName)?.takeIf(String::isNotBlank).orEmpty()
            "[${room}现场语音]"
        }
        ButlerInputChannel.WEB_VOICE.name -> "[App语音]"
        ButlerInputChannel.PASSIVE_OBSERVER.name -> "[旁听记录]"
        else -> null
    }

    private fun String.historyFor(channel: ButlerInputChannel): String =
        if (channel.isAmbientAudio) lineSequence().filterNot(::containsAppApprovalGuidance).joinToString("\n") else this

    private fun containsAppApprovalGuidance(text: String): Boolean =
        "未向" !in text && (
            "[App核身]" in text || "核身卡" in text || "审批卡" in text || "已转交成年住户" in text || "已推至住户端等待成年" in text
            )
}

/**
 * Online Session Compactor (`docs/architecture.md` §4.1):
 * When the continuous Append-Only `session_turns` stream exceeds `maxLiveSessionTokens` (default `48,000` tokens,
 * ~1.5-3 full days of household events), distills the older half into a structured `HandoverBriefing`
 * (preserving 100% of unclosed room occupancy, powered-on appliances, active watches, and cooldowns)
 * and archives an L2/L3 episodic summary in SQLite `memories` (`FTS5`) so cross-hour/overnight causality never breaks!
 */
object SessionCompactor {
    private val tsFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.of("Asia/Shanghai"))

    suspend fun compactIfOverBudget(
        store: MilocoStore,
        world: WorldSummaryView,
        activeWatches: List<EpisodeRecord>,
        activeCooldowns: List<CooldownSummary>,
        maxLiveSessionTokens: Int = 12_000,
        nowMs: Long = System.currentTimeMillis(),
    ): HandoverBriefing? {
        val turns = store.listSessionTurns()
        val totalTokens = turns.sumOf { it.estimatedTokens }
        if (turns.size < 2 || (totalTokens <= maxLiveSessionTokens && turns.size <= 12)) {
            return null
        }

        // Compact older turns down to a lean <= 8-turn live tail (preventing DB/KV bloat on mobile NPU
        // from slowing prefill & per-token attention bandwidth while preserving recent multi-turn memory).
        val splitCount = maxOf(turns.size / 2, turns.size - 8).coerceIn(1, turns.size - 1)
        val toCompact = turns.take(splitCount)
        val cutoffSeq = toCompact.last().turnSeq
        val prevBriefing = store.getHandoverBriefing()

        val unclosed = buildString {
            val occupiedRooms = world.rooms.filter { it.occupancy?.status == OccupancyStatus.OCCUPIED }
            if (occupiedRooms.isNotEmpty()) {
                occupiedRooms.forEach { r ->
                    val mins = ((nowMs - (r.occupancy?.lastActivityMs ?: nowMs)) / 60_000L).coerceAtLeast(0L)
                    appendLine("- 在场房间: ${r.roomName}(${r.roomId}) 有人 (距上次动作 ${mins}m)")
                }
            }
            val activeDevices = world.rooms.flatMap { it.devices }.filter { d ->
                (d.properties["on"] as? JsonPrimitive)?.booleanOrNullCompat() == true
            }
            if (activeDevices.isNotEmpty()) {
                appendLine("- 仍在开启中的设备: ${activeDevices.joinToString(", ") { "${it.name}(${it.id})" }}")
            }
            if (activeWatches.isNotEmpty()) {
                activeWatches.forEach { w ->
                    appendLine("- 未完结挂起待办 [${w.episodeId}]: ${w.goal ?: w.auditSummary}")
                }
            }
            if (activeCooldowns.isNotEmpty()) {
                activeCooldowns.forEach { cd ->
                    appendLine("- 活跃人工接管退让: ${cd.deviceId}.${cd.property} (${cd.reason})")
                }
            }
            if (isEmpty()) {
                appendLine("- 当前无悬而未决的开启家电或挂起任务，全屋模式=${world.houseMode}")
            }
        }.trim()

        val highlights = buildString {
            if (prevBriefing != null) {
                prevBriefing.timelineHighlights.lines().takeLast(6).forEach { appendLine(it) }
            }
            for (t in toCompact) {
                val ts = tsFormatter.format(Instant.ofEpochMilli(t.createdAtMs))
                val hasAppApproval = t.toolExchanges.any { it.resultSummary.startsWith("QUEUED_FOR_ADULT_APPROVAL") }
                val approvalMarker = if (hasAppApproval) "[App核身] " else ""
                appendLine("- [$ts ${t.episodeId}] $approvalMarker${t.assistantSummaryText.lines().firstOrNull().orEmpty()}")
            }
        }.trim().lines().takeLast(24).joinToString("\n")

        val briefing = HandoverBriefing(
            updatedAtMs = nowMs,
            compactedThroughTurnSeq = cutoffSeq,
            unclosedStatesSummary = unclosed,
            timelineHighlights = highlights,
        )
        store.saveHandoverBriefing(briefing)
        store.deleteSessionTurnsUpTo(cutoffSeq)

        // Archive compacted slice into L2/L3 FTS5 searchable episodic diary
        store.saveMemoryEntry(
            MemoryEntry(
                memoryId = "diary_${cutoffSeq}_${nowMs % 100_000}",
                tier = MemoryTier.WORKING,
                sourceKind = MemorySourceKind.OBSERVED,
                content = "阶段家庭情景归档 (#1..#$cutoffSeq): $highlights",
                expiresAtMs = nowMs + 30L * 86_400_000L, // Retain 30 days in searchable FTS5 archive
                updatedAtMs = nowMs,
            ),
        )
        return briefing
    }
}
