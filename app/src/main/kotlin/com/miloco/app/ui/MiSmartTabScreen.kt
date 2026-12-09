package com.miloco.app.ui

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import com.miloco.core.domain.EpisodeRecord
import com.miloco.core.domain.EpisodeState
import com.miloco.core.domain.HandoverBriefing
import com.miloco.core.domain.HomeScene
import com.miloco.core.domain.HouseholdProfile
import com.miloco.core.domain.HouseholdWeatherSnapshot
import com.miloco.core.domain.MemoryCategory
import com.miloco.core.domain.MemoryEntry
import com.miloco.core.domain.MemoryTier
import com.miloco.core.domain.MiHomeRuleProposal
import com.miloco.core.domain.ReminderScheduleKind
import com.miloco.core.domain.ScheduledReminder
import com.miloco.core.domain.SemanticWatchRule
import kotlinx.coroutines.launch

enum class SmartSubPage(val title: String) {
    OVERVIEW("智能"),
    WEATHER("室外天气"),
    PROFILE("家庭档案"),
    RULES_AND_MEMORIES("家规与习惯"),
    ACTIVITY_LOG("活动记录"),
}

/**
 * Clean Mi Home / Google Home Automations & Household screen:
 * - Zero visible text inputs on the main screen;
 * - Ordered by daily resident frequency: One-Tap Scenes -> Upcoming Reminders -> Watches & Activity -> Weather & Profile summaries;
 * - Single top-right monochrome Add icon opening a focused Create sheet;
 * - Weather detail, Household Profile, House Rules, and Activity Log open as clean full-height subpages with a 56dp Back bar.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MiSmartTabScreen(
    subPage: SmartSubPage,
    onChangeSubPage: (SmartSubPage) -> Unit,
    manualScenes: List<HomeScene>,
    inFlightSceneIds: Set<String> = emptySet(),
    scheduledReminders: List<ScheduledReminder>,
    semanticWatches: List<SemanticWatchRule>,
    activeWatchEpisodes: List<EpisodeRecord> = emptyList(),
    episodes: List<EpisodeRecord>,
    handoverBriefing: HandoverBriefing?,
    proposals: List<MiHomeRuleProposal>,
    memories: List<MemoryEntry>,
    profile: HouseholdProfile,
    knownRoomNames: List<String>,
    weatherSnapshot: HouseholdWeatherSnapshot?,
    onExecuteScene: (HomeScene) -> Unit,
    onSaveReminder: (ScheduledReminder) -> Unit,
    onDeleteReminder: (String) -> Unit,
    onSaveSemanticWatch: (SemanticWatchRule) -> Unit,
    onDeleteSemanticWatch: (String) -> Unit,
    onCancelActiveWatch: (String) -> Unit,
    onAcceptProposal: (MiHomeRuleProposal) -> Unit,
    onDismissProposal: (MiHomeRuleProposal) -> Unit,
    dreamingCard: @Composable () -> Unit,
    onAddHouseRule: (String) -> Unit,
    onInspectMemory: (MemoryEntry) -> Unit,
    onSaveProfile: (HouseholdProfile) -> Unit,
    onSetLocationByCity: suspend (String) -> Unit,
    onRequestCoarsePhoneLocation: () -> Unit,
    onRefreshWeather: suspend () -> Unit,
    onImportAvatarUri: suspend (Uri, String) -> String,
    onStartOnboardingInterview: () -> Unit,
    onLoadEvidenceFrame: (cameraId: String, frameId: String) -> ByteArray?,
    onIsEvidenceFrameEvicted: (cameraId: String, frameId: String) -> Boolean,
    onSubmitCorrectionFeedback: (EpisodeRecord, String, Boolean) -> Unit,
    onCopyTraceJson: (String) -> Unit,
    onToast: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var showCreateSheet by remember { mutableStateOf(false) }
    var showCreateReminderDialog by remember { mutableStateOf(false) }
    var showCreateWatchDialog by remember { mutableStateOf(false) }
    var showAddRuleDialog by remember { mutableStateOf(false) }
    var deletingReminder by remember { mutableStateOf<ScheduledReminder?>(null) }
    var deletingWatch by remember { mutableStateOf<SemanticWatchRule?>(null) }

    val effectiveActiveWatches = remember(activeWatchEpisodes, episodes) {
        if (activeWatchEpisodes.isNotEmpty()) activeWatchEpisodes else episodes.filter { it.state == EpisodeState.WATCHING }
    }
    val patrolCount = remember(episodes) {
        episodes.count { it.userPrompt.isNullOrBlank() }
    }
    val residentRuleCount = remember(memories) {
        memories.count { it.tier == MemoryTier.CONFIRMED || it.tier == MemoryTier.OVERRIDE_CONSTRAINT || it.tier == MemoryTier.CANDIDATE }
    }
    val pendingProposals = remember(proposals) {
        proposals.filter { it.status == "PENDING_OWNER_REVIEW" }
    }

    if (showCreateSheet) {
        ModalBottomSheet(
            onDismissRequest = { showCreateSheet = false },
            containerColor = MiColors.CardWhite,
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 24.dp),
            ) {
                Text(
                    text = "新建",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MiColors.TextPrimary,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                )
                MiListRow(
                    title = "定时提醒",
                    subtitle = "按每天时刻、工作日或固定间隔提醒",
                    leadingGlyph = MiIconGlyph.CLOCK,
                    onClick = {
                        showCreateSheet = false
                        showCreateReminderDialog = true
                    },
                )
                MiInsetDivider()
                MiListRow(
                    title = "语义看护",
                    subtitle = "持续关注画面或传感器状态变化",
                    leadingGlyph = MiIconGlyph.EYE,
                    onClick = {
                        showCreateSheet = false
                        showCreateWatchDialog = true
                    },
                )
                MiInsetDivider()
                MiListRow(
                    title = "长期家规",
                    subtitle = "让管家长期遵守一条偏好或规则",
                    leadingGlyph = MiIconGlyph.SPARKLES,
                    onClick = {
                        showCreateSheet = false
                        showAddRuleDialog = true
                    },
                )
            }
        }
    }

    if (showCreateReminderDialog) {
        CreateReminderDialog(
            onDismiss = { showCreateReminderDialog = false },
            onConfirm = { rem ->
                onSaveReminder(rem)
                showCreateReminderDialog = false
            },
        )
    }

    if (showCreateWatchDialog) {
        CreateSemanticWatchDialog(
            onDismiss = { showCreateWatchDialog = false },
            onConfirm = { rule ->
                onSaveSemanticWatch(rule)
                showCreateWatchDialog = false
            },
        )
    }

    var ruleDraftPrefill by remember { mutableStateOf("") }
    if (showAddRuleDialog) {
        var ruleDraft by remember(ruleDraftPrefill) { mutableStateOf(ruleDraftPrefill) }
        AlertDialog(
            onDismissRequest = {
                showAddRuleDialog = false
                ruleDraftPrefill = ""
            },
            containerColor = MiColors.CardWhite,
            shape = RoundedCornerShape(24.dp),
            title = { Text("添加长期家规", fontWeight = FontWeight.SemiBold) },
            text = {
                OutlinedTextField(
                    value = ruleDraft,
                    onValueChange = { ruleDraft = it },
                    label = { Text("规则内容") },
                    placeholder = { Text("如：晚上 10 点后，书房不播报普通提醒", fontSize = 13.sp) },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
                    enabled = ruleDraft.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                    onClick = {
                        onAddHouseRule(ruleDraft.trim())
                        showAddRuleDialog = false
                        ruleDraftPrefill = ""
                    },
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = {
                    showAddRuleDialog = false
                    ruleDraftPrefill = ""
                }) { Text("取消") }
            },
        )
    }

    deletingReminder?.let { rem ->
        AlertDialog(
            onDismissRequest = { deletingReminder = null },
            containerColor = MiColors.CardWhite,
            shape = RoundedCornerShape(24.dp),
            title = { Text(rem.title, fontWeight = FontWeight.SemiBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(formatReminderScheduleShort(rem), fontSize = 13.sp, color = MiColors.TextSecondary)
                    if (rem.instruction.isNotBlank()) {
                        Text(rem.instruction, fontSize = 14.sp, color = MiColors.TextPrimary)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onDeleteReminder(rem.reminderId)
                    deletingReminder = null
                }) { Text("删除", color = MiColors.Danger, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = {
                TextButton(onClick = { deletingReminder = null }) { Text("关闭") }
            },
        )
    }

    deletingWatch?.let { rule ->
        AlertDialog(
            onDismissRequest = { deletingWatch = null },
            containerColor = MiColors.CardWhite,
            shape = RoundedCornerShape(24.dp),
            title = { Text(rule.title, fontWeight = FontWeight.SemiBold) },
            text = {
                Text(rule.conditionText, fontSize = 14.sp, color = MiColors.TextPrimary)
            },
            confirmButton = {
                TextButton(onClick = {
                    onDeleteSemanticWatch(rule.watchId)
                    deletingWatch = null
                }) { Text("删除", color = MiColors.Danger, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = {
                TextButton(onClick = { deletingWatch = null }) { Text("关闭") }
            },
        )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MiColors.CanvasBg),
    ) {
        // Unified 56dp Top Bar
        if (subPage == SmartSubPage.OVERVIEW) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .padding(start = 20.dp, end = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "智能",
                    fontSize = 22.sp,
                    lineHeight = 28.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MiColors.TextPrimary,
                )
                MiIconActionButton(
                    glyph = MiIconGlyph.ADD,
                    contentDescription = "新建",
                    onClick = { showCreateSheet = true },
                )
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .padding(start = 4.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f),
                ) {
                    MiIconActionButton(
                        glyph = MiIconGlyph.BACK,
                        contentDescription = "返回智能",
                        onClick = { onChangeSubPage(SmartSubPage.OVERVIEW) },
                    )
                    Text(
                        text = subPage.title,
                        fontSize = 20.sp,
                        lineHeight = 28.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MiColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        when (subPage) {
            SmartSubPage.OVERVIEW -> {
                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    // 1. One-Tap Scenes (Single clickable row with visual Play cue + busy spinner)
                    if (manualScenes.isNotEmpty()) {
                        item(key = "sec_scenes") {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                MiSectionLabel("快捷场景")
                                MiGroupCard {
                                    manualScenes.forEachIndexed { idx, scene ->
                                        if (idx > 0) MiInsetDivider()
                                        val busy = scene.sceneId in inFlightSceneIds
                                        MiListRow(
                                            title = scene.name,
                                            leadingGlyph = MiIconGlyph.BOLT,
                                            leadingTint = MiColors.TextSecondary,
                                            showChevron = false,
                                            trailingContent = {
                                                Box(
                                                    modifier = Modifier
                                                        .size(48.dp)
                                                        .clip(CircleShape)
                                                        .clickable(enabled = !busy) { onExecuteScene(scene) }
                                                        .semantics {
                                                            contentDescription = if (busy) "正在运行场景，${scene.name}" else "运行场景，${scene.name}"
                                                        },
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    Box(
                                                        modifier = Modifier
                                                            .size(36.dp)
                                                            .clip(CircleShape)
                                                            .background(MiColors.BrandSoft),
                                                        contentAlignment = Alignment.Center,
                                                    ) {
                                                        if (busy) {
                                                            CircularProgressIndicator(
                                                                modifier = Modifier.size(16.dp),
                                                                strokeWidth = 2.dp,
                                                                color = MiColors.Brand,
                                                            )
                                                        } else {
                                                            MiVectorIcon(
                                                                glyph = MiIconGlyph.PLAY,
                                                                tint = MiColors.Brand,
                                                                modifier = Modifier.size(15.dp),
                                                            )
                                                        }
                                                    }
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // 2. Scheduled Reminders (Clearly separated from manual scenes!)
                    item(key = "sec_reminders") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            MiSectionLabel("定时提醒")
                            MiGroupCard {
                                if (scheduledReminders.isEmpty()) {
                                    MiListRow(
                                        title = "还没有定时提醒",
                                        leadingGlyph = MiIconGlyph.CLOCK,
                                        leadingTint = MiColors.TextMuted,
                                        showChevron = false,
                                        trailingText = "添加",
                                        trailingTextColor = MiColors.Brand,
                                        onClick = { showCreateReminderDialog = true },
                                    )
                                } else {
                                    scheduledReminders.forEachIndexed { idx, rem ->
                                        if (idx > 0) MiInsetDivider()
                                        MiListRow(
                                            title = rem.title,
                                            subtitle = formatReminderScheduleShort(rem),
                                            leadingGlyph = MiIconGlyph.CLOCK,
                                            leadingTint = if (rem.enabled) MiColors.Brand else MiColors.TextMuted,
                                            showChevron = false,
                                            trailingContent = {
                                                MiSwitch(
                                                    checked = rem.enabled,
                                                    onCheckedChange = { next -> onSaveReminder(rem.copy(enabled = next)) },
                                                )
                                            },
                                            onClick = { deletingReminder = rem },
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // 3. Watches, Habits & Activity Log (dynamic header so empty state never promises missing watches!)
                    item(key = "sec_watches_habits") {
                        val hasWatchOrProposal = semanticWatches.isNotEmpty() || effectiveActiveWatches.isNotEmpty() || pendingProposals.isNotEmpty()
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            MiSectionLabel(if (hasWatchOrProposal) "看护与习惯" else "家规与记录")
                            MiGroupCard {
                                var hasPrevRow = false

                                semanticWatches.forEach { rule ->
                                    if (hasPrevRow) MiInsetDivider()
                                    hasPrevRow = true
                                    MiListRow(
                                        title = rule.title,
                                        subtitle = rule.conditionText,
                                        leadingGlyph = MiIconGlyph.EYE,
                                        leadingTint = if (rule.enabled) MiColors.Brand else MiColors.TextMuted,
                                        showChevron = false,
                                        trailingContent = {
                                            MiSwitch(
                                                checked = rule.enabled,
                                                onCheckedChange = { next -> onSaveSemanticWatch(rule.copy(enabled = next)) },
                                            )
                                        },
                                        onClick = { deletingWatch = rule },
                                    )
                                }

                                effectiveActiveWatches.forEach { watchEp ->
                                    if (hasPrevRow) MiInsetDivider()
                                    hasPrevRow = true
                                    MiListRow(
                                        title = watchEp.goal?.takeIf { it.isNotBlank() } ?: "临时盯守中",
                                        subtitle = watchEp.auditSummary,
                                        leadingGlyph = MiIconGlyph.EYE,
                                        leadingTint = MiColors.Brand,
                                        showChevron = false,
                                        trailingContent = {
                                            TextButton(onClick = { onCancelActiveWatch(watchEp.episodeId) }) {
                                                Text("结束", fontSize = 13.sp, color = MiColors.TextSecondary)
                                            }
                                        },
                                    )
                                }

                                pendingProposals.forEach { prop ->
                                    if (hasPrevRow) MiInsetDivider()
                                    hasPrevRow = true
                                    MiListRow(
                                        title = prop.title,
                                        subtitle = "待确认 · ${prop.triggerCondition}",
                                        leadingGlyph = MiIconGlyph.SPARKLES,
                                        leadingTint = MiColors.Brand,
                                        showChevron = false,
                                        trailingContent = {
                                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                                TextButton(onClick = { onDismissProposal(prop) }) {
                                                    Text("忽略", fontSize = 13.sp, color = MiColors.TextSecondary)
                                                }
                                                TextButton(onClick = { onAcceptProposal(prop) }) {
                                                    Text("采纳", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = MiColors.Brand)
                                                }
                                            }
                                        },
                                    )
                                }

                                if (hasPrevRow) MiInsetDivider()
                                MiListRow(
                                    title = "家规与习惯",
                                    subtitle = if (residentRuleCount > 0) "$residentRuleCount 条家规与习惯" else "管理家里的偏好",
                                    leadingGlyph = MiIconGlyph.SPARKLES,
                                    onClick = { onChangeSubPage(SmartSubPage.RULES_AND_MEMORIES) },
                                )
                                MiInsetDivider()
                                MiListRow(
                                    title = "活动记录",
                                    subtitle = if (patrolCount > 0) "最近 $patrolCount 条自主活动" else "暂无后台巡检记录",
                                    leadingGlyph = MiIconGlyph.HISTORY,
                                    onClick = { onChangeSubPage(SmartSubPage.ACTIVITY_LOG) },
                                )
                            }
                        }
                    }

                    // 4. Household & Weather Summaries (ZERO visible text fields!)
                    item(key = "sec_home_env") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            MiSectionLabel("家庭与环境")
                            MiGroupCard {
                                val weatherTitle = weatherSnapshot?.let {
                                    "${it.locationLabel} · ${it.currentConditionLabel} ${"%.0f".format(it.currentTempC)}°"
                                } ?: "室外天气"
                                val weatherSub = weatherSnapshot?.let { ws ->
                                    val homeZone = runCatching { ZoneId.of(ws.timezone) }.getOrDefault(ZoneId.systemDefault())
                                    val homeTodayStr = LocalDate.now(homeZone).toString()
                                    val today = ws.dailyForecasts.firstOrNull { it.date.startsWith(homeTodayStr) }
                                        ?: ws.dailyForecasts.firstOrNull()
                                    val todayPrefix = if (today != null && today.date.startsWith(homeTodayStr)) "今日" else today?.date?.take(10)?.substring(5, 10)?.plus(" ") ?: ""
                                    buildList {
                                        today?.let { d ->
                                            add("${todayPrefix}${d.conditionLabel} · ${"%.0f".format(d.tempMinC)}–${"%.0f".format(d.tempMaxC)}°")
                                        }
                                        ws.currentPm25?.let { pm ->
                                            add("PM2.5 ${"%.0f".format(pm)}")
                                        }
                                    }.joinToString(" · ")
                                } ?: if (profile.formattedLocationLabel().isNotBlank()) {
                                    "${profile.formattedLocationLabel()} · 暂无天气缓存，点击刷新"
                                } else {
                                    "设置城市以获取天气与预报"
                                }
                                MiListRow(
                                    title = weatherTitle,
                                    subtitle = weatherSub,
                                    leadingGlyph = MiIconGlyph.WEATHER,
                                    onClick = { onChangeSubPage(SmartSubPage.WEATHER) },
                                )
                                MiInsetDivider()
                                val profileSub = buildList {
                                    if (profile.members.isNotEmpty()) add("${profile.members.size} 位成员")
                                    if (knownRoomNames.isNotEmpty()) add("${knownRoomNames.size} 个房间")
                                    if (profile.roomNotes.isNotEmpty()) add("${profile.roomNotes.size} 条开关备注")
                                }.joinToString(" · ").ifEmpty { "成员、户型与开关备注" }
                                MiListRow(
                                    title = "家庭档案",
                                    subtitle = profileSub,
                                    leadingGlyph = MiIconGlyph.PEOPLE,
                                    onClick = { onChangeSubPage(SmartSubPage.PROFILE) },
                                )
                            }
                        }
                    }
                }
            }

            SmartSubPage.WEATHER -> {
                MiWeatherDetailView(
                    profile = profile,
                    weatherSnapshot = weatherSnapshot,
                    onSetLocationByCity = onSetLocationByCity,
                    onRequestCoarsePhoneLocation = onRequestCoarsePhoneLocation,
                    onRefreshWeather = onRefreshWeather,
                    onToast = onToast,
                    modifier = Modifier.weight(1f),
                )
            }

            SmartSubPage.PROFILE -> {
                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    item(key = "profile_editor") {
                        MiHouseholdProfileSection(
                            profile = profile,
                            knownRoomNames = knownRoomNames,
                            weatherSnapshot = null,
                            showLocationCard = false,
                            onSaveProfile = onSaveProfile,
                            onImportAvatarUri = onImportAvatarUri,
                            onStartOnboardingInterview = onStartOnboardingInterview,
                            onToast = onToast,
                        )
                    }
                }
            }

            SmartSubPage.RULES_AND_MEMORIES -> {
                val confirmedRules = remember(memories) {
                    memories.filter { it.tier == MemoryTier.CONFIRMED || it.tier == MemoryTier.OVERRIDE_CONSTRAINT }
                }
                val candidateHabits = remember(memories) { memories.filter { it.tier == MemoryTier.CANDIDATE } }
                val hasAnything = confirmedRules.isNotEmpty() || candidateHabits.isNotEmpty() || proposals.isNotEmpty()

                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    item(key = "dreaming_report") { dreamingCard() }
                    if (!hasAnything) {
                        item(key = "rules_empty") {
                            MiGroupCard {
                                Column(
                                    modifier = Modifier.padding(20.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Text(
                                        text = "还没有家规",
                                        fontSize = 18.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MiColors.TextPrimary,
                                    )
                                    Text(
                                        text = "把希望管家长期遵守的事写在这里，也可以在聊天时告诉管家。",
                                        fontSize = 14.sp,
                                        lineHeight = 20.sp,
                                        color = MiColors.TextSecondary,
                                    )
                                    val exampleRule = "晚上 10 点后，书房不播报普通提醒"
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(MiColors.CardSoft)
                                            .clickable {
                                                ruleDraftPrefill = exampleRule
                                                showAddRuleDialog = true
                                            }
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = "示例：$exampleRule",
                                            fontSize = 13.sp,
                                            color = MiColors.TextSecondary,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Text(
                                            text = "填入",
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = MiColors.Brand,
                                        )
                                    }
                                    Button(
                                        onClick = {
                                            ruleDraftPrefill = ""
                                            showAddRuleDialog = true
                                        },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = MiColors.Brand,
                                            contentColor = MiColors.OnBrand,
                                        ),
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text("添加家规", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                                    }
                                }
                            }
                        }
                    } else {
                        // 1. Confirmed House Rules
                        item(key = "rules_confirmed_hdr") {
                            MiSectionLabel(
                                text = "我的家规",
                                trailing = {
                                    TextButton(onClick = { showAddRuleDialog = true }) {
                                        Text("添加家规", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = MiColors.Brand)
                                    }
                                },
                            )
                        }
                        item(key = "rules_confirmed_list") {
                            MiGroupCard {
                                if (confirmedRules.isEmpty()) {
                                    MiListRow(
                                        title = "还没有已生效的家规",
                                        trailingText = "添加",
                                        trailingTextColor = MiColors.Brand,
                                        showChevron = false,
                                        onClick = { showAddRuleDialog = true },
                                    )
                                } else {
                                    confirmedRules.forEachIndexed { idx, mem ->
                                        if (idx > 0) MiInsetDivider(startIndent = 16.dp)
                                        MiListRow(
                                            title = mem.content,
                                            subtitle = if (mem.tier == MemoryTier.OVERRIDE_CONSTRAINT) "纠偏约束 · 已生效" else "已生效",
                                            trailingContent = { MemoryBadges(mem) },
                                            onClick = { onInspectMemory(mem) },
                                        )
                                    }
                                }
                            }
                        }

                        // 2. Candidate Habits (awaiting resident confirmation)
                        if (candidateHabits.isNotEmpty()) {
                            item(key = "rules_candidates_hdr") { MiSectionLabel("待确认的习惯") }
                            item(key = "rules_candidates_list") {
                                MiGroupCard {
                                    candidateHabits.forEachIndexed { idx, mem ->
                                        if (idx > 0) MiInsetDivider(startIndent = 16.dp)
                                        val obsInfo = if (mem.distinctDays.isNotEmpty()) {
                                            "观察到 ${mem.distinctDays.size} 天 · 待确认"
                                        } else {
                                            "待确认"
                                        }
                                        MiListRow(
                                            title = mem.content,
                                            subtitle = obsInfo,
                                            trailingContent = { MemoryBadges(mem) },
                                            onClick = { onInspectMemory(mem) },
                                        )
                                    }
                                }
                            }
                        }

                        // 3. Automation Proposals
                        if (proposals.isNotEmpty()) {
                            item(key = "rules_proposals_hdr") { MiSectionLabel("自动化建议") }
                            item(key = "rules_proposals_card") {
                                MiGroupCard {
                                    proposals.forEachIndexed { idx, prop ->
                                        if (idx > 0) MiInsetDivider(startIndent = 16.dp)
                                        Column(
                                            modifier = Modifier.padding(16.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                Text(
                                                    prop.title,
                                                    fontSize = 15.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    color = MiColors.TextPrimary,
                                                    modifier = Modifier.weight(1f),
                                                )
                                                Text(
                                                    when (prop.status) {
                                                        "ACCEPTED_FOR_MIHOME" -> "已采纳"
                                                        "DISMISSED" -> "已忽略"
                                                        else -> "待确认"
                                                    },
                                                    fontSize = 12.sp,
                                                    color = if (prop.status == "ACCEPTED_FOR_MIHOME") MiColors.Brand else MiColors.TextSecondary,
                                                )
                                            }
                                            Text("条件：${prop.triggerCondition}", fontSize = 13.sp, color = MiColors.TextSecondary)
                                            Text("动作：${prop.targetAction}", fontSize = 13.sp, color = MiColors.TextSecondary)
                                            if (prop.status == "PENDING_OWNER_REVIEW") {
                                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                    Button(
                                                        onClick = { onAcceptProposal(prop) },
                                                        colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                                                        shape = RoundedCornerShape(12.dp),
                                                    ) { Text("采纳", fontSize = 13.sp) }
                                                    OutlinedButton(
                                                        onClick = { onDismissProposal(prop) },
                                                        shape = RoundedCornerShape(12.dp),
                                                    ) { Text("忽略", fontSize = 13.sp, color = MiColors.TextSecondary) }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            SmartSubPage.ACTIVITY_LOG -> {
                MiActivityLogView(
                    episodes = episodes,
                    handoverBriefing = handoverBriefing,
                    onLoadEvidenceFrame = onLoadEvidenceFrame,
                    onIsEvidenceFrameEvicted = onIsEvidenceFrameEvicted,
                    onSubmitCorrectionFeedback = onSubmitCorrectionFeedback,
                    onCopyTraceJson = onCopyTraceJson,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun MemoryBadges(memory: MemoryEntry) {
    val category = when (memory.category) {
        MemoryCategory.USER_PREFERENCE -> "成员偏好"
        MemoryCategory.ROOM_HABIT -> "房间习惯"
        MemoryCategory.HOUSEHOLD_SCHEDULE -> "家庭日程"
        MemoryCategory.HOUSEHOLD_RULE -> "家规"
        MemoryCategory.EPISODE_ARCHIVE -> "会话归档"
        MemoryCategory.GENERAL -> "一般记忆"
    }
    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        CapabilityBadgeChip(category, active = false)
        if (memory.adultOnly) CapabilityBadgeChip("仅成年App", active = true)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MiWeatherDetailView(
    profile: HouseholdProfile,
    weatherSnapshot: HouseholdWeatherSnapshot?,
    onSetLocationByCity: suspend (String) -> Unit,
    onRequestCoarsePhoneLocation: () -> Unit,
    onRefreshWeather: suspend () -> Unit,
    onToast: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var showEditLocationSheet by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }

    if (showEditLocationSheet) {
        var cityDraft by remember(profile.locationCity, profile.locationDistrict) {
            mutableStateOf(
                listOf(profile.locationCity, profile.locationDistrict).filter { it.isNotBlank() }.joinToString(" "),
            )
        }
        var saving by remember { mutableStateOf(false) }
        ModalBottomSheet(
            onDismissRequest = { showEditLocationSheet = false },
            containerColor = MiColors.CardWhite,
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text("编辑位置", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = MiColors.TextPrimary)
                OutlinedTextField(
                    value = cityDraft,
                    onValueChange = { cityDraft = it },
                    label = { Text("城市或城区") },
                    placeholder = { Text("如：北京海淀 / 上海浦东") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedButton(
                        enabled = !saving,
                        onClick = {
                            onRequestCoarsePhoneLocation()
                            showEditLocationSheet = false
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        MiVectorIcon(MiIconGlyph.LOCATION, MiColors.TextPrimary, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("定位本机", fontSize = 14.sp, color = MiColors.TextPrimary)
                    }
                    Button(
                        enabled = !saving && cityDraft.isNotBlank(),
                        colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                        shape = RoundedCornerShape(12.dp),
                        onClick = {
                            scope.launch {
                                saving = true
                                runCatching { onSetLocationByCity(cityDraft.trim()) }
                                    .onSuccess { showEditLocationSheet = false }
                                    .onFailure { onToast(it.message ?: "获取天气失败") }
                                saving = false
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (saving) "更新中…" else "保存位置", fontSize = 14.sp)
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }

    var showAllDays by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item(key = "weather_hero") {
            MiGroupCard {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (weatherSnapshot != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    text = weatherSnapshot.locationLabel,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = MiColors.TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "切换位置",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = MiColors.Brand,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { showEditLocationSheet = true }
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                            MiIconActionButton(
                                glyph = MiIconGlyph.REFRESH,
                                contentDescription = "刷新天气",
                                enabled = !refreshing,
                                tint = MiColors.TextSecondary,
                                onClick = {
                                    scope.launch {
                                        refreshing = true
                                        runCatching { onRefreshWeather() }
                                            .onFailure { onToast(it.message ?: "刷新失败") }
                                        refreshing = false
                                    }
                                },
                            )
                        }

                        Row(
                            verticalAlignment = Alignment.Bottom,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                text = "${"%.0f".format(weatherSnapshot.currentTempC)}°",
                                fontSize = 44.sp,
                                lineHeight = 48.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MiColors.TextPrimary,
                            )
                            Text(
                                text = weatherSnapshot.currentConditionLabel,
                                fontSize = 17.sp,
                                fontWeight = FontWeight.Medium,
                                color = MiColors.TextSecondary,
                                modifier = Modifier.padding(bottom = 6.dp),
                            )
                        }

                        val metrics = buildList {
                            weatherSnapshot.apparentTempC?.let { add("体感 ${"%.0f".format(it)}°") }
                            weatherSnapshot.currentHumidityPct?.let { add("湿度 $it%") }
                            weatherSnapshot.currentWindKmh?.let { add("风速 ${"%.0f".format(it)} km/h") }
                            weatherSnapshot.currentPm25?.let { add("PM2.5 ${"%.0f".format(it)} μg/m³") }
                        }
                        if (metrics.isNotEmpty()) {
                            @OptIn(ExperimentalLayoutApi::class)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                metrics.forEach { m ->
                                    Text(m, fontSize = 13.sp, color = MiColors.TextSecondary)
                                }
                            }
                        }

                        val updatedLabel = remember(weatherSnapshot.fetchedAtMs, weatherSnapshot.timezone) {
                            runCatching {
                                val homeZone = runCatching { ZoneId.of(weatherSnapshot.timezone) }.getOrDefault(ZoneId.systemDefault())
                                val phoneZone = ZoneId.systemDefault()
                                val fetchedZdt = Instant.ofEpochMilli(weatherSnapshot.fetchedAtMs).atZone(homeZone)
                                val homeToday = LocalDate.now(homeZone)
                                val dayWord = when (fetchedZdt.toLocalDate()) {
                                    homeToday -> "今天"
                                    homeToday.minusDays(1) -> "昨天"
                                    else -> DateTimeFormatter.ofPattern("MM月dd日").format(fetchedZdt)
                                }
                                val hhmm = DateTimeFormatter.ofPattern("HH:mm").format(fetchedZdt)
                                val tzHint = if (homeZone.id != phoneZone.id) "（住宅当地时间）" else ""
                                "$dayWord $hhmm 更新$tzHint"
                            }.getOrNull()
                        }
                        if (updatedLabel != null) {
                            Text(
                                text = updatedLabel,
                                fontSize = 12.sp,
                                color = MiColors.TextMuted,
                            )
                        }
                    } else {
                        val savedCity = profile.formattedLocationLabel()
                        if (savedCity.isNotBlank()) {
                            Text(savedCity, fontSize = 16.sp, fontWeight = FontWeight.Medium, color = MiColors.TextPrimary)
                            Text("暂未获取到实时天气数据，请检查网络或点击刷新重试。", fontSize = 13.sp, color = MiColors.TextSecondary)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    enabled = !refreshing,
                                    onClick = {
                                        scope.launch {
                                            refreshing = true
                                            onRefreshWeather()
                                            refreshing = false
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                                    shape = RoundedCornerShape(12.dp),
                                ) { Text(if (refreshing) "刷新中…" else "重新获取", fontSize = 14.sp) }
                                OutlinedButton(
                                    onClick = { showEditLocationSheet = true },
                                    shape = RoundedCornerShape(12.dp),
                                ) { Text("切换位置", fontSize = 14.sp, color = MiColors.TextPrimary) }
                            }
                        } else {
                            Text("尚未绑定城市位置", fontSize = 16.sp, fontWeight = FontWeight.Medium, color = MiColors.TextPrimary)
                            Text("绑定后自动更新本地天气与预报。", fontSize = 13.sp, color = MiColors.TextSecondary)
                            Button(
                                onClick = { showEditLocationSheet = true },
                                colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                                shape = RoundedCornerShape(12.dp),
                            ) {
                                Text("设置位置", fontSize = 14.sp)
                            }
                        }
                    }
                }
            }
        }

        // Hourly forecast strip (up to 48h, starting at home local current hour, explicit precipitation label)
        if (weatherSnapshot != null && weatherSnapshot.hourlyForecasts.isNotEmpty()) {
            val homeZone = runCatching { ZoneId.of(weatherSnapshot.timezone) }.getOrDefault(ZoneId.systemDefault())
            val nowHomeStr = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH").format(Instant.now().atZone(homeZone))
            val freshUpcoming = weatherSnapshot.hourlyForecasts.dropWhile { it.time.take(13) < nowHomeStr }
            val hourlyExpired = freshUpcoming.isEmpty()
            val upcomingHours = (if (hourlyExpired) weatherSnapshot.hourlyForecasts.takeLast(24) else freshUpcoming).take(48)
            val homeToday = LocalDate.now(homeZone)
            item(key = "weather_hourly_hdr") {
                MiSectionLabel(if (hourlyExpired) "上次缓存时段（已过期）" else "未来 ${upcomingHours.size} 小时")
            }
            item(key = "weather_hourly_card") {
                MiGroupCard {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("左滑查看更多时段", fontSize = 11.sp, color = MiColors.TextMuted)
                            Text("最末行：降水概率", fontSize = 11.sp, color = MiColors.TextMuted)
                        }
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(18.dp),
                        ) {
                            items(upcomingHours, key = { it.time }) { h ->
                                val rawHour = h.time.substringAfter("T", h.time).take(5)
                                val dateTag = if ((rawHour == "00:00" || h == upcomingHours.first()) && h.time.length >= 10) {
                                    runCatching {
                                        val d = LocalDate.parse(h.time.take(10))
                                        when (d) {
                                            homeToday -> "今天"
                                            homeToday.plusDays(1) -> "明天"
                                            homeToday.plusDays(2) -> "后天"
                                            else -> h.time.substring(5, 10)
                                        }
                                    }.getOrNull()
                                } else {
                                    null
                                }
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = dateTag ?: " ",
                                        fontSize = 10.sp,
                                        fontWeight = if (dateTag != null) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (dateTag != null) MiColors.Brand else androidx.compose.ui.graphics.Color.Transparent,
                                    )
                                    Text(
                                        text = rawHour,
                                        fontSize = 12.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = if (rawHour == "00:00") FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (rawHour == "00:00") MiColors.Brand else MiColors.TextMuted,
                                    )
                                    Text(
                                        text = "${"%.0f".format(h.tempC)}°",
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = MiColors.TextPrimary,
                                    )
                                    Text(
                                        text = h.conditionLabel.ifBlank { "—" },
                                        fontSize = 12.sp,
                                        color = MiColors.TextSecondary,
                                        maxLines = 1,
                                    )
                                    Text(
                                        text = h.precipProbPct?.let { "$it%" } ?: "—",
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = MiColors.TextMuted,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        if (weatherSnapshot != null && weatherSnapshot.dailyForecasts.isNotEmpty()) {
            val allDays = weatherSnapshot.dailyForecasts
            val visibleDays = if (showAllDays) allDays else allDays.take(5)
            val locToday = runCatching { LocalDate.now(ZoneId.of(weatherSnapshot.timezone)) }
                .getOrDefault(LocalDate.now())
            item(key = "weather_daily_hdr") { MiSectionLabel("逐日预报") }
            item(key = "weather_daily_card") {
                MiGroupCard {
                    // Explicit column header row so numbers have clear meaning
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("日期", fontSize = 12.sp, color = MiColors.TextMuted, modifier = Modifier.width(84.dp))
                        Text("天气", fontSize = 12.sp, color = MiColors.TextMuted, modifier = Modifier.weight(1f))
                        Text("降水概率", fontSize = 12.sp, color = MiColors.TextMuted, textAlign = TextAlign.End, modifier = Modifier.width(58.dp))
                        Spacer(Modifier.width(10.dp))
                        Text("最低 / 最高", fontSize = 12.sp, color = MiColors.TextMuted, textAlign = TextAlign.End, modifier = Modifier.width(84.dp))
                    }
                    MiInsetDivider(startIndent = 16.dp)
                    visibleDays.forEachIndexed { idx, d ->
                        if (idx > 0) MiInsetDivider(startIndent = 16.dp)
                        val dayLabel = runCatching {
                            val parsed = LocalDate.parse(d.date.take(10))
                            val md = d.date.substring(5, 10)
                            when (parsed) {
                                locToday -> "今天 $md"
                                locToday.plusDays(1) -> "明天 $md"
                                locToday.plusDays(2) -> "后天 $md"
                                else -> md
                            }
                        }.getOrElse { if (d.date.length >= 10) d.date.substring(5, 10) else d.date }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = dayLabel,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = MiColors.TextPrimary,
                                modifier = Modifier.width(84.dp),
                            )
                            Text(
                                text = d.conditionLabel,
                                fontSize = 14.sp,
                                color = MiColors.TextSecondary,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = d.precipProbPct?.let { "$it%" } ?: "—",
                                fontSize = 13.sp,
                                fontFamily = FontFamily.Monospace,
                                color = MiColors.TextMuted,
                                textAlign = TextAlign.End,
                                modifier = Modifier.width(58.dp),
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = "${"%.0f".format(d.tempMinC)}° / ${"%.0f".format(d.tempMaxC)}°",
                                fontSize = 14.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Medium,
                                color = MiColors.TextPrimary,
                                textAlign = TextAlign.End,
                                modifier = Modifier.width(84.dp),
                            )
                        }
                    }
                    if (allDays.size > 5) {
                        MiInsetDivider(startIndent = 16.dp)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showAllDays = !showAllDays }
                                .padding(vertical = 13.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (showAllDays) "收起预报" else "查看全部 ${allDays.size} 天",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = MiColors.Brand,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun formatReminderScheduleShort(rem: ScheduledReminder): String {
    val time = "%02d:%02d".format(rem.hour, rem.minute)
    return when (rem.scheduleKind) {
        ReminderScheduleKind.DAILY_TIME -> {
            if (rem.weekdays.isEmpty() || rem.weekdays.size == 7) {
                "每天 $time"
            } else if (rem.weekdays == listOf(1, 2, 3, 4, 5)) {
                "工作日 $time"
            } else {
                "每周指定日 $time"
            }
        }
        ReminderScheduleKind.INTERVAL_MINUTES -> "每 ${rem.intervalMinutes} 分钟"
        ReminderScheduleKind.ONE_SHOT -> "单次 $time"
    }
}
