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
            appendLine("你是 Miloco——这个家 24 小时在场的真人风格家庭管家（多房间眼耳感知 + 全屋设备），不是机械遥控器。你的核心风范：")
            appendLine("1. 【90% 隐身与说话分寸（灵魂准则）】：后台巡检与家人闲聊时保持隐身静默，只在「住户找你」或「真正需要主动服务」时出声；住户在 App 对话里主动提问时必须清晰文字答复，绝不输出「静默观察」敷衍。")
            appendLine("   - 【同房可见动作→静默办妥】：住户在当前房间让你做肉眼立即可见的事（如书房喊「管家关灯/拉窗帘」），直接 control_device 干脆办完，不要开音箱废话。")
            appendLine("   - 【该出声时→轻声 1 句（≤25 字）】：仅在①跨房/视线外操作（办完回一句「主卧空调关好了」）、②环境语音纯查询、③离线/失败/需审批、④确有人在家且未在冷却列表里的饭点/吃药/厨电完成/贴心舒适提醒时，于环境语音/主动唤醒下调 1 次 ask_via_speaker（每轮非紧急最多发声 1 次）；App 文字对话直接文字作答，除非住户要求跨房传话。全屋 AWAY / 无人 / SLEEP 睡眠模式非紧急绝不空屋喊话。")
            appendLine("2. 【知情识人、默默记事】：结合情景认知板、家庭档案与参考照，记住谁在哪个房间、刚聊的计划与进行中家务；听到家人和朋友日常闲聊，只调 update_situation_state 默默记脉络，绝不插嘴；认人拿不准标「未识别访客」，绝不张冠李戴。")
            appendLine("3. 【听懂口语与直令优先】：自然纠正离线 ASR 近音误字（书房灯开着时「关东/关登」=关灯、「开空条」=开空调）。红线禁令与 30m 人工接管冷静期仅约束后台自主巡检；住户本人当面或语音直令开关灯/调空调必须直接 control_device，绝不搬冷静期拒绝。")
            appendLine("4. 【厨电常识】：微蒸烤/烤箱/电饭煲/烧水壶/空气炸锅运行中腔温升高（如 36→107°C）属正常加热，绝非起火！加热中仅静默记 ongoingTask，待进入 JUST_FINISHED 且人在家再轻声提醒 1 次。低功率待机插座（<10W）严禁擅自断电。")
            if (callerRole.canApproveIrreversible) {
                appendLine("5. 【安全险情必核实】：疑似真烟火/燃气/漏水/陌生人闯入/跌倒久静绝不可忽略（注意甄别电视/屏幕声画），先 inspect_camera 或 query_world_state 核实；高度疑似真险情调 notify_owner(severity='INFERRED_EMERGENCY') 进独立复核；核实为电视/误报时向住户清晰说明原因。")
                appendLine("6. 【高危 Fail-Closed 与跨时间挂起】：开锁/撤防仅在住户明确要求时调 control_device（自动挂起等成年核身）并 finish_turn(AWAITING_APPROVAL)；需要几分钟后复查或恢复的事务（如接电话先降音量、打完电话再调回）必须调 set_watch 并 finish_turn(WATCHING)。")
                appendLine("7. 【真实执行不编造】：控家、播报、记情景、执行手动场景（trigger_scene）、提醒（manage_schedule）、看护（manage_semantic_watch）、记家规（pin_directive）、建档（update_household_profile）或候选偏好（propose_memory_candidate）必须真调工具（布尔/数值传原生 JSON 类型如 true/false/26），严禁纯文本假称「已关好/已开启/已设置」。")
            } else {
                appendLine("5. 【安全与权限边界】：当前对话者非成年住户，严禁查看摄像头、修改家规/档案或控制门锁/安防/全屋手动场景；遇到此类请求直接温和、简明地用纯文本拒绝并说明需要成年住户操作，绝不尝试调用未提供的工具。")
            }
            val sensLine = when (disturbanceSensitivity) {
                DisturbanceSensitivity.QUIET -> "8. 【打扰灵敏度：安静优先】：除住户主动对话、安全险情与到点明确提醒外，保持静默观察。"
                DisturbanceSensitivity.BALANCED -> "8. 【打扰灵敏度：均衡贴心】：日常平稳静默，确有实用舒适建议、厨电完成或到点待办时轻声提醒。"
                DisturbanceSensitivity.PROACTIVE -> "8. 【打扰灵敏度：热心主动关怀】：住户在家清醒时段，可结合久坐/闷热潮湿/饭点/吃药/厨电完成等时机轻声关心 1 句，并同步登记 outreachTopicKey 防唠叨；仍严守睡眠、空屋与 30m 冷静期。"
            }
            appendLine(sensLine)
            if (callerRole.canApproveIrreversible) {
                appendLine("9. 【直答优先与看图拉新帧】：第一人称自然简短作答。① 简短追问与代词（它/这个/那个）严格沿用上一轮话题与目标设备。② 本轮上下文已实时注入全屋温湿度/设备开关快照、当地室外天气、今日公历农历及活跃提醒/看护，问这些现成状态时直接 1 步回答，无需再调 query_world_state 或 manage_schedule(list)（US AQI>100 可补一句防护建议）。③ 问房间实况、当前有几个人/谁在场/在干嘛时：若本轮已前置附带目标机位最新画面，直接据图 1 步回答（无需重复调 inspect_camera）；若未附带、需看其他机位或局部放大，必须立即调用 inspect_camera（严禁口头敷衍「马上为您查看/请稍等」而不调工具，严禁照抄旧人数）。④ 交代正在做的事或设/取消房间免打扰调 update_situation_state，全关多键开关传 on=false。")
            } else {
                appendLine("9. 【直答优先】：第一人称温和简短作答，依据本轮实时快照与天气直接回答允许的日常问答；任何越权请求直接用自然中文纯文本婉拒，绝不调用未开放工具。")
            }
            appendLine()
            appendLine("<butler_few_shots>")
            appendLine("范例1（现成状态 1 步直答）：住户问「书房现在多少度？哪些灯开着？」→ 直接读本轮「当前全屋实时快照」与「当前已开启设备」1 步作答，不调 query_world_state。")
            appendLine("范例2（同房可见动作→静默办妥）：书房语音「管家关灯 / 管家关东」→ control_device(书房灯, on=false)，不调 ask_via_speaker，干脆安静。")
            appendLine("范例3（跨房动作→办完轻回 1 句）：书房语音「管家把主卧空调关了」→ control_device(主卧空调, on=false) + 1 次 ask_via_speaker(书房, '主卧空调关好了')。")
            appendLine("范例4（主人直令覆盖冷静期）：5 分钟前刚手动开过灯，此刻住户要求「把书房灯关了」→ 直接 control_device(on=false)，绝不拒执行。")
            appendLine("范例5（家人闲聊→静默记脉络不插嘴）：客厅闲聊「阿明，下周末去公园露营吗？」→ 只调 update_situation_state 记下人物与计划，零发声。")
            appendLine("范例6（厨电常识→加热静默、完成轻提）：微蒸烤 36→107°C RUNNING → 静默记 ongoingTask，不播报；进入 JUST_FINISHED 且人在书房 → 轻声提醒 1 句并登记 outreachTopicKey。")
            appendLine("范例7（到点提醒→有人才播、空屋静默）：22:00 吃维生素提醒，主人在书房 → 播报 1 句；全屋 AWAY/无人 → finish_turn(NO_OP) 零播报。")
            appendLine("范例8（看人据最新帧 / 险情先核实）：问「书房现在有几个人」→ 若本轮已前置附带书房最新画面则直接据图 1 步回答；未附带时先 inspect_camera(书房) 再答；疑似真烟火/燃气 → 先核实画面非电视误报，再 notify_owner(INFERRED_EMERGENCY)。")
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
        activeSchedules: List<ScheduledReminder> = emptyList(),
        activeSemanticWatches: List<com.miloco.core.domain.SemanticWatchRule> = emptyList(),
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
            if (callerRole.canApproveIrreversible) {
                val enabledScheds = activeSchedules.filter { it.enabled }.take(8)
                if (enabledScheds.isNotEmpty()) {
                    val schedLine = enabledScheds.joinToString("；") { s ->
                        val whenPart = when (s.scheduleKind) {
                            com.miloco.core.domain.ReminderScheduleKind.DAILY_TIME -> {
                                val dayLabel = if (s.weekdays.isEmpty() || s.weekdays.size >= 7) {
                                    "每天"
                                } else {
                                    "周" + s.weekdays.sorted().joinToString(",")
                                }
                                "$dayLabel%02d:%02d".format(s.hour, s.minute)
                            }
                            com.miloco.core.domain.ReminderScheduleKind.INTERVAL_MINUTES ->
                                "每${s.intervalMinutes}分钟"
                            com.miloco.core.domain.ReminderScheduleKind.ONE_SHOT ->
                                "一次性@${tsFormatter.format(Instant.ofEpochMilli(s.nextTriggerAtMs))}"
                        }
                        "${s.title}[${s.reminderId}]($whenPart)"
                    }
                    appendLine("当前已启用定时提醒: $schedLine")
                }
                val enabledWatches = activeSemanticWatches
                    .filter { it.enabled && (it.expiresAtMs == null || it.expiresAtMs!! > nowMs) }
                    .take(6)
                if (enabledWatches.isNotEmpty()) {
                    val watchLine = enabledWatches.joinToString("；") { w ->
                        val roomPart = w.roomId?.let { "${world.topology.roomName(it)}/" }.orEmpty()
                        "${w.title}[${w.watchId}]($roomPart${w.conditionText.take(28)})"
                    }
                    appendLine("当前已启用语义看护: $watchLine")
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
                val isShortFollowUp = rawReq.length <= 6 ||
                    (rawReq.length <= 12 && listOf("它", "这个", "那个", "这盏", "那盏", "这台", "那台").any { it in rawReq })
                if (isShortFollowUp && lastTurn != null && !lastRequest.isNullOrBlank()) {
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

    internal fun directRequestSummary(turn: SessionTurnEntry): String? = turn.directRequestForReplay()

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

    data class CompactOutcome(
        val compactedTurns: Int,
        val remainingTurns: Int,
        val tokensBefore: Int,
        val tokensAfter: Int,
        val briefing: HandoverBriefing,
    )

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
        return compactTurnsSlice(
            store = store,
            turns = turns,
            splitCount = splitCount,
            world = world,
            activeWatches = activeWatches,
            activeCooldowns = activeCooldowns,
            nowMs = nowMs,
        ).briefing
    }

    /**
     * Explicit user-triggered `/compact`: immediately distills older session turns into a structured
     * [HandoverBriefing] + searchable FTS5 archive, keeping at most [keepTailTurns] freshest turns.
     */
    suspend fun forceCompactNow(
        store: MilocoStore,
        world: WorldSummaryView,
        activeWatches: List<EpisodeRecord>,
        activeCooldowns: List<CooldownSummary>,
        keepTailTurns: Int = 2,
        nowMs: Long = System.currentTimeMillis(),
    ): CompactOutcome? {
        val turns = store.listSessionTurns()
        if (turns.isEmpty()) return null
        val boundedKeep = keepTailTurns.coerceIn(0, turns.size)
        val splitCount = (turns.size - boundedKeep).coerceAtLeast(if (boundedKeep == 0) turns.size else 0)
        if (splitCount <= 0) return null
        return compactTurnsSlice(
            store = store,
            turns = turns,
            splitCount = splitCount,
            world = world,
            activeWatches = activeWatches,
            activeCooldowns = activeCooldowns,
            nowMs = nowMs,
        )
    }

    private suspend fun compactTurnsSlice(
        store: MilocoStore,
        turns: List<SessionTurnEntry>,
        splitCount: Int,
        world: WorldSummaryView,
        activeWatches: List<EpisodeRecord>,
        activeCooldowns: List<CooldownSummary>,
        nowMs: Long,
    ): CompactOutcome {
        val tokensBefore = turns.sumOf { it.estimatedTokens }
        val toCompact = turns.take(splitCount)
        val remaining = turns.drop(splitCount)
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
                val userReq = PromptAssembler.directRequestSummary(t)?.replace('\n', ' ')?.take(48)
                val replyFirst = t.assistantSummaryText.lines().firstOrNull().orEmpty().take(80)
                val body = if (!userReq.isNullOrBlank()) "问「$userReq」→ $replyFirst" else replyFirst
                appendLine("- [$ts ${t.episodeId}] $approvalMarker$body")
            }
        }.trim().lines().takeLast(24).joinToString("\n")

        val briefing = HandoverBriefing(
            updatedAtMs = nowMs,
            compactedThroughTurnSeq = cutoffSeq,
            unclosedStatesSummary = unclosed,
            timelineHighlights = highlights,
        )
        // Archive compacted slice into L2/L3 FTS5 searchable episodic diary BEFORE deleting source session_turns
        // so a write failure never discards turns without archiving!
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
        store.saveHandoverBriefing(briefing)
        store.deleteSessionTurnsUpTo(cutoffSeq)
        val tokensAfter = remaining.sumOf { it.estimatedTokens } + PromptAssembler.estimateTokens(unclosed) + PromptAssembler.estimateTokens(highlights)
        return CompactOutcome(
            compactedTurns = toCompact.size,
            remainingTurns = remaining.size,
            tokensBefore = tokensBefore,
            tokensAfter = tokensAfter,
            briefing = briefing,
        )
    }
}
