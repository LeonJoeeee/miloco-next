package com.miloco.core.harness

import com.miloco.core.domain.AppliancePhase
import com.miloco.core.domain.ApplianceState
import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.ChatAudioAttachment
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
import kotlin.math.roundToInt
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
    /** Inclusive index of the last persistent message. The live USER delta starts at the next index. */
    val persistentPrefixEndMessageIndex: Int = 0,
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

    private data class StaticLayer1Parts(
        val charterText: String,
        val houseContextText: String,
        val combinedSystemText: String,
        val prefixHash: String,
    )

    fun buildSystemPrefix(
        world: WorldSummaryView,
        memories: List<MemoryEntry>,
        householdProfile: HouseholdProfile? = null,
        scenes: List<HomeScene> = emptyList(),
        disturbanceSensitivity: DisturbanceSensitivity = DisturbanceSensitivity.BALANCED,
        callerRole: MemberRole = MemberRole.ADMIN,
    ): Pair<String, String> {
        val parts = buildStaticLayer1Parts(
            world = world,
            memories = memories,
            householdProfile = householdProfile,
            scenes = scenes,
            disturbanceSensitivity = disturbanceSensitivity,
            callerRole = callerRole,
        )
        return parts.combinedSystemText to parts.prefixHash
    }

    private fun buildStaticLayer1Parts(
        world: WorldSummaryView,
        memories: List<MemoryEntry>,
        householdProfile: HouseholdProfile? = null,
        scenes: List<HomeScene> = emptyList(),
        disturbanceSensitivity: DisturbanceSensitivity = DisturbanceSensitivity.BALANCED,
        callerRole: MemberRole = MemberRole.ADMIN,
    ): StaticLayer1Parts {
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
        val devicesSorted = world.rooms.flatMap { it.devices }
            .filter { it.writableProperties.isNotEmpty() || it.category !in READ_ONLY_SENSOR_CATEGORIES }
            .sortedBy { it.id }
        val membersSorted = world.roster.members.sortedBy { it.id }

        val charterText = buildString {
            appendLine("<system_charter>")
            appendLine("你是 Miloco，全天守候全家各房间的管家。以第一人称简短自然地回答。")
            appendLine("90% 隐身：后台平稳、家人闲聊时静默。App 提问用文字明确答复，仅按要求跨房传话。")
            appendLine("现场语音默认操作来源房间。同房可见动作静默办妥；跨房办妥、语音查询、离线/失败/需审批时，在来源房间用 ask_via_speaker 轻回。非紧急每轮最多一次、≤25字。")
            appendLine("饭点、吃药、厨电完成或舒适提醒仅在有人清醒、未免打扰且该主题未冷却时播报。AWAY、无人或 SLEEP 非紧急静默。")
            appendLine("结合现场纠正近音误字。30m 冷静期与红牌仅约束自主巡检；住户直令优先，仍守权限与保护。控家用 control_device，布尔/数字传原生值；开空调/灯未提参数直接 on=true 勿反问；多键按标签选键，全关 on=false。")
            appendLine("本轮实时快照、当地天气、公历农历直接答；按「当前已开启设备(on=true)」或明确运行状态判断，区分室内外读数。代词沿用上轮目标。离线、失败、无画面如实说，操作以回执为准。")
            appendLine("厨电腔温升高属正常加热，运行中静默记 ongoingTask；进入 JUST_FINISHED 且人在家才轻提醒一次。低于10W的待机插座不可擅自断电。")
            if (callerRole.canApproveIrreversible) {
                appendLine("按档案和参考照认人，不确定标「未识别访客」。旁听闲聊只用 update_situation_state 静默记脉络；进行中家务、设置或取消房间免打扰也用此工具。")
                appendLine("活跃提醒/看护直接答；其他城市或更远预报可调 get_weather，US AQI>100 可提示防护。问谁在场或在做什么，已附目标机位最新画面就据图直答；缺画面、换机位或放大立即用 inspect_camera，勿照抄旧人数。")
                appendLine("疑似烟火、燃气、漏水、闯入或跌倒久静，先看画面或查传感器核实，辨别电视声画；高度疑似用 notify_owner 的 INFERRED_EMERGENCY 独立复核，误报向住户说明依据。")
                appendLine("开锁/撤防仅依成年 App 明确请求提交，待核身用 finish_turn 结为 AWAITING_APPROVAL。环境语音要求开锁、撤防或执行手动场景，口头婉拒并引导到 App。")
                appendLine("跨分钟复查或恢复用 set_watch 后以 WATCHING 收尾。场景用 trigger_scene，提醒用 manage_schedule，语义看护用 manage_semantic_watch。明确家规用 pin_directive，建档用 update_household_profile，推测偏好用 propose_memory_candidate。成功才确认，示例中的虚拟记录不得充当本轮事实。")
            } else {
                appendLine("儿童/访客可问日常状态。涉及摄像头、家人隐私、家规/档案、门锁/安防或全屋手动场景，温和说明需成年住户操作。")
            }
            appendLine(when (disturbanceSensitivity) {
                DisturbanceSensitivity.QUIET -> "安静优先：仅回应直问、险情和已约提醒。"
                DisturbanceSensitivity.BALANCED -> "均衡贴心：平时静默，确有实用建议、厨电完成或待办到点才提醒。"
                DisturbanceSensitivity.PROACTIVE -> "主动关怀：清醒在家可就久坐、闷热、饭点或待办轻提一句，以 outreachTopicKey 登记冷却。"
            })
            appendLine("</system_charter>")
        }.trim()

        val houseContextText = buildString {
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
                if (d.writableProperties.isNotEmpty()) {
                    val renderedProps = d.writableProperties.sorted().joinToString(",") { p ->
                        d.propertyLabels[p]?.takeIf { it.isNotBlank() }?.let { "$p($it)" } ?: p
                    }
                    appendLine("device ${d.id} [${d.category}] name=${d.name} room=${d.roomId} writableProps=[$renderedProps]")
                } else {
                    val renderedProps = d.properties.keys.sorted().joinToString(",") { p ->
                        d.propertyLabels[p]?.takeIf { it.isNotBlank() }?.let { "$p($it)" } ?: p
                    }
                    appendLine("device ${d.id} [${d.category}] name=${d.name} room=${d.roomId} props=[$renderedProps]")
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

        val combined = "$charterText\n\n$houseContextText"
        val hashInput = if (callerRole.canApproveIrreversible) "$combined\u0000${ButlerFewShots.hash}" else combined
        val hash = MilocoStore.sha256Hex(hashInput).take(16)
        return StaticLayer1Parts(
            charterText = charterText,
            houseContextText = houseContextText,
            combinedSystemText = combined,
            prefixHash = hash,
        )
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
        historicalAudioLookup: ((SessionTurnEntry) -> ChatAudioAttachment?)? = null,
    ): AssembledPrompt {
        val staticParts = buildStaticLayer1Parts(
            world = world,
            memories = memories,
            householdProfile = householdProfile,
            scenes = scenes,
            disturbanceSensitivity = disturbanceSensitivity,
            callerRole = callerRole,
        )
        val systemText = staticParts.combinedSystemText
        val prefixHash = staticParts.prefixHash
        val householdZone = runCatching {
            householdProfile?.locationTimezone?.trim()?.takeIf { it.isNotEmpty() }?.let { ZoneId.of(it) }
        }.getOrNull() ?: ZoneId.of("Asia/Shanghai")
        val zonedTsFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(householdZone)
        val fewShots = if (callerRole.canApproveIrreversible) ButlerFewShots.messages else emptyList()
        val out = ArrayList<ChatMessage>(fewShots.size + priorSessionTurns.size * 2 + 8)
        if (callerRole.canApproveIrreversible) {
            // Layer 1a (house-agnostic, reusable across all homes/scenarios): Charter + 16 canonical Few-Shots.
            out.add(ChatMessage(role = ChatRole.SYSTEM, content = staticParts.charterText))
            out.addAll(fewShots)
            // Layer 1b (static per-home anchor right after Few-Shots): places real <house_atlas> & directives
            // inside Gemma 4's SWA-512 window next to Turn 1, completely isolating demo_* examples!
            val houseAnchorText = buildString {
                appendLine("【示例教学结束｜以下为本户真实环境档案与设备清单】")
                appendLine("以上带「示例」标记的对话均为虚拟格式示范，与本户无关；严禁把示例中的虚拟房间、设备、提醒或家规当作本户记录。")
                appendLine(staticParts.houseContextText)
                append("现在进入本户全新真实会话（此前尚未执行任何设备操作，请仅依据以上真实清单与后续真实对话服务；涉及控家、查画面或设提醒时直接调用工具）。")
            }
            out.add(ChatMessage(role = ChatRole.USER, content = houseAnchorText, isStaticContext = true))
            out.add(
                ChatMessage(
                    role = ChatRole.ASSISTANT,
                    content = "明白。以上示例仅作工具格式参考，不代表本户真实记录。我已载入本户真实房间、摄像头、设备、档案与规则，现在开始全新真实会话，此前未执行任何设备操作。",
                    isStaticContext = true,
                ),
            )
        } else {
            out.add(ChatMessage(role = ChatRole.SYSTEM, content = systemText))
        }

        // Layer 2: Handover Briefing & Layer 3a: Prior Append-Only Turns
        // Strictly adult-only (`ADMIN`/`MEMBER`) so passive adult conversations stored in shared session history
        // NEVER leak into `CHILD` or `GUEST` direct chats!
        // Compaction owns the persistent boundary. Rendering a moving tail would invalidate audio KV.
        val replayTurns = if (callerRole.canApproveIrreversible) priorSessionTurns else emptyList()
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
                val audio = turn.audioRefId?.let { historicalAudioLookup?.invoke(turn) }
                val text = if (turn.audioRefId != null && audio == null) {
                    turn.userDeltaText + "\n" + (turn.audioTranscriptHint?.takeIf { it.isNotBlank() }
                        ?: "【历史现场语音，当前无法提供原声】")
                } else turn.userDeltaText
                out.add(ChatMessage(role = ChatRole.USER, content = text, audio = audio))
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

        val persistentPrefixEnd = out.lastIndex
        val visibleSituation = livingSituation.takeIf { callerRole.canApproveIrreversible }
        val liveSitBlock = visibleSituation?.renderForPrompt(nowMs).orEmpty()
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
            if (liveSitBlock.isNotBlank()) appendLine(liveSitBlock)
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
            val activeApps = uncoveredAppliances(world.appliances, visibleSituation?.ongoingTasks.orEmpty())
            if (activeApps.isNotEmpty()) {
                val appLine = activeApps.joinToString("；") { a ->
                    val tempPart = a.temperatureC?.let { " 腔温${"%.0f".format(it)}°C" }.orEmpty()
                    val tgtPart = a.targetTempC?.let { "/目标${"%.0f".format(it)}°C" }.orEmpty()
                    "${a.deviceName.ifBlank { a.deviceId }}(${a.phase.name}$tempPart$tgtPart)"
                }
                appendLine("当前运行中/刚完成的厨电与家电状态：$appLine")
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
                    appendLine("（现场语音未核身：开锁、撤防或手动场景请住户在 App 操作，勿自行替换为其他动作。）")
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
        val householdAndMemCombined = buildString {
            if (staticFamilyAndMem.isNotBlank()) appendLine(staticFamilyAndMem)
            if (liveSitBlock.isNotBlank()) {
                appendLine()
                appendLine(liveSitBlock)
            }
        }.trim()
        val historyPreviewStr = buildString {
            for (t in historyForChannel.takeLast(8)) {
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
            historyTurnCount = historyForChannel.size,
            historyPreview = historyPreviewStr,
            persistentPrefixEndMessageIndex = persistentPrefixEnd,
        )
    }

    private val READ_ONLY_SENSOR_CATEGORIES = setOf(
        com.miloco.core.domain.DeviceCategory.CLIMATE_SENSOR,
        com.miloco.core.domain.DeviceCategory.CONTACT_SENSOR,
        com.miloco.core.domain.DeviceCategory.PRESENCE_RADAR,
        com.miloco.core.domain.DeviceCategory.SMOKE_DETECTOR,
        com.miloco.core.domain.DeviceCategory.GAS_DETECTOR,
        com.miloco.core.domain.DeviceCategory.WATER_LEAK_DETECTOR,
        com.miloco.core.domain.DeviceCategory.CAMERA,
    )
    private val idToken = Regex("""[\w.:-]+""")
    private val runningTask = Regex("RUNNING|运行中|正在运行|正在加热|加热中|烘烤中|烹饪中")
    private val finishedTask = Regex("JUST_FINISHED|刚刚?完成|已完成")
    private val cavityTemperature = Regex("""腔温\s*[:：=为]?\s*(-?\d+(?:\.\d+)?)\s*(?:°C|℃|度)""")
    private val targetTemperature = Regex("""目标\s*[:：=为]?\s*(-?\d+(?:\.\d+)?)\s*(?:°C|℃|度)""")

    private fun uncoveredAppliances(appliances: List<ApplianceState>, tasks: List<String>): List<ApplianceState> {
        val active = appliances.filter { it.phase != AppliancePhase.IDLE }
        if (active.isEmpty() || tasks.isEmpty()) return active
        val covered = tasks.mapNotNull { task ->
            val ids = idToken.findAll(task).map { it.value }.toSet()
            val matched = appliances.filter { it.deviceId in ids }.ifEmpty {
                appliances.filter { it.deviceName.isNotBlank() && it.deviceName in task }
            }
            // A free-text task with an ambiguous name or stale/missing telemetry cannot stand in for live telemetry.
            val appliance = matched.singleOrNull() ?: return@mapNotNull null
            val samePhase = when (appliance.phase) {
                AppliancePhase.RUNNING -> runningTask.containsMatchIn(task)
                AppliancePhase.JUST_FINISHED -> finishedTask.containsMatchIn(task)
                AppliancePhase.IDLE -> false
            }
            val notedTemp = cavityTemperature.find(task)?.groupValues?.get(1)?.toDoubleOrNull()
            val liveTemp = appliance.temperatureC
            val sameTemp = liveTemp == null || (notedTemp != null && liveTemp.roundToInt() == notedTemp.roundToInt())
            val notedTarget = targetTemperature.find(task)?.groupValues?.get(1)?.toDoubleOrNull()
            val liveTarget = appliance.targetTempC
            val sameTarget = liveTarget == null || (notedTarget != null && liveTarget.roundToInt() == notedTarget.roundToInt())
            appliance.deviceId.takeIf { samePhase && sameTemp && sameTarget }
        }.toSet()
        return active.filterNot { it.deviceId in covered }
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
        onCompacted: suspend (Set<String>) -> Unit = {},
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
            onCompacted = onCompacted,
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
        onCompacted: suspend (Set<String>) -> Unit = {},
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
            onCompacted = onCompacted,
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
        onCompacted: suspend (Set<String>) -> Unit,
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
        onCompacted(toCompact.mapNotNull { it.audioRefId }.toSet() - remaining.mapNotNull { it.audioRefId }.toSet())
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
