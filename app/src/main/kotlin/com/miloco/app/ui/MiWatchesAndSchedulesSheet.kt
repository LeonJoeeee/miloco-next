package com.miloco.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.miloco.core.domain.EpisodeRecord
import com.miloco.core.domain.ReminderScheduleKind
import com.miloco.core.domain.ScheduledReminder
import com.miloco.core.domain.SemanticWatchRule
import com.miloco.core.harness.ReminderScheduleCalculator
import java.util.UUID

/**
 * Unified mobile management surface for:
 * 1. Periodic Cron / Interval / One-Shot Reminders (`ScheduledReminder`);
 * 2. Flexible Visual / Semantic Watch Rules (`SemanticWatchRule` with sliding-window ratio confirmation & debounce);
 * 3. Active Temporary `set_watch` Episodes (`EpisodeState.WATCHING`).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MiWatchesAndSchedulesSection(
    scheduledReminders: List<ScheduledReminder>,
    semanticWatches: List<SemanticWatchRule>,
    activeWatchEpisodes: List<EpisodeRecord>,
    nowTickMs: Long,
    onSaveReminder: (ScheduledReminder) -> Unit,
    onDeleteReminder: (String) -> Unit,
    onSaveSemanticWatch: (SemanticWatchRule) -> Unit,
    onDeleteSemanticWatch: (String) -> Unit,
    onCancelActiveWatch: (String) -> Unit,
) {
    var showCreateReminderDialog by remember { mutableStateOf(false) }
    var showCreateSemanticDialog by remember { mutableStateOf(false) }

    if (showCreateReminderDialog) {
        CreateReminderDialog(
            onDismiss = { showCreateReminderDialog = false },
            onConfirm = { rem ->
                onSaveReminder(rem)
                showCreateReminderDialog = false
            },
        )
    }

    if (showCreateSemanticDialog) {
        CreateSemanticWatchDialog(
            onDismiss = { showCreateSemanticDialog = false },
            onConfirm = { rule ->
                onSaveSemanticWatch(rule)
                showCreateSemanticDialog = false
            },
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // 1. Periodic Scheduled Reminders
        Card(
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(containerColor = MiColors.CardWhite),
            border = BorderStroke(0.8.dp, MiColors.Hairline),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("周期定时提醒 (${scheduledReminders.size})", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = MiColors.TextPrimary)
                        Text("按每天时刻、工作日或固定间隔准时提醒，也可直接跟管家说", fontSize = 11.sp, color = MiColors.TextSecondary)
                    }
                    Button(
                        onClick = { showCreateReminderDialog = true },
                        colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                        shape = RoundedCornerShape(12.dp),
                    ) { Text("+ 新建", fontSize = 12.sp) }
                }

                if (scheduledReminders.isEmpty()) {
                    Text(
                        "暂无周期提醒。例如：每天 22:00 提醒吃维生素、工作日 08:00 提醒带伞、每隔 60 分钟提醒喝水。",
                        fontSize = 12.sp,
                        color = MiColors.TextMuted,
                    )
                } else {
                    scheduledReminders.forEach { rem ->
                        Surface(shape = RoundedCornerShape(14.dp), color = MiColors.CanvasBg, modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Text(rem.title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = MiColors.TextPrimary)
                                        Surface(shape = RoundedCornerShape(6.dp), color = MiColors.BrandSoft) {
                                            Text(
                                                ReminderScheduleCalculator.formatScheduleLabelZh(rem),
                                                fontSize = 10.sp,
                                                color = MiColors.Brand,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                            )
                                        }
                                    }
                                    Text(rem.instruction, fontSize = 12.sp, color = MiColors.TextSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Switch(
                                        checked = rem.enabled,
                                        onCheckedChange = { on ->
                                            val now = System.currentTimeMillis()
                                            val nextMs = if (on && rem.scheduleKind != ReminderScheduleKind.ONE_SHOT) {
                                                ReminderScheduleCalculator.computeNextTriggerMs(rem, now)
                                            } else {
                                                rem.nextTriggerAtMs
                                            }
                                            onSaveReminder(rem.copy(enabled = on, nextTriggerAtMs = nextMs, updatedAtMs = now))
                                        },
                                        colors = SwitchDefaults.colors(checkedThumbColor = MiColors.OnBrand, checkedTrackColor = MiColors.Brand),
                                    )
                                    TextButton(onClick = { onDeleteReminder(rem.reminderId) }) {
                                        Text("删", fontSize = 12.sp, color = MiColors.TextMuted)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 2. Semantic / Visual Continuous Watch Rules
        Card(
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(containerColor = MiColors.CardWhite),
            border = BorderStroke(0.8.dp, MiColors.Hairline),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("视觉与语义持续看护 (${semanticWatches.size})", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = MiColors.TextPrimary)
                        Text("专管米家硬规则写不出来的画面/语音持续条件，内置滑窗防单帧误报与防抖", fontSize = 11.sp, color = MiColors.TextSecondary)
                    }
                    Button(
                        onClick = { showCreateSemanticDialog = true },
                        colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                        shape = RoundedCornerShape(12.dp),
                    ) { Text("+ 新建", fontSize = 12.sp) }
                }

                if (semanticWatches.isEmpty()) {
                    Text(
                        "暂无语义看护。例如：「宠物连续 30 秒在沙发抓挠提醒我」「门口持续有人逗留 20 秒发通知」。确定性设备联动仍建议留在米家中枢。",
                        fontSize = 12.sp,
                        color = MiColors.TextMuted,
                    )
                } else {
                    semanticWatches.forEach { rule ->
                        Surface(shape = RoundedCornerShape(14.dp), color = MiColors.CanvasBg, modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(rule.title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = MiColors.TextPrimary)
                                        Text(rule.conditionText, fontSize = 12.sp, color = MiColors.TextSecondary)
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Switch(
                                            checked = rule.enabled,
                                            onCheckedChange = { on ->
                                                onSaveSemanticWatch(rule.copy(enabled = on, updatedAtMs = System.currentTimeMillis()))
                                            },
                                            colors = SwitchDefaults.colors(checkedThumbColor = MiColors.OnBrand, checkedTrackColor = MiColors.Brand),
                                        )
                                        TextButton(onClick = { onDeleteSemanticWatch(rule.watchId) }) {
                                            Text("删", fontSize = 12.sp, color = MiColors.TextMuted)
                                        }
                                    }
                                }
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    val meta = buildList {
                                        add("滑窗 ${rule.durationSecs}s / 命中 ${(rule.durationRatio * 100).toInt()}%")
                                        add("防抖 ${rule.exitDebounceSecs}s")
                                        if (rule.temporaryAutoExpire) add("一次性触发自停")
                                        add("已触发 ${rule.triggeredCount} 次")
                                    }
                                    meta.forEach { tag ->
                                        Surface(shape = RoundedCornerShape(8.dp), color = MiColors.CardWhite) {
                                            Text(tag, fontSize = 10.sp, color = MiColors.TextSecondary, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                                        }
                                    }
                                }
                                if (rule.lastDecisionNote.isNotBlank()) {
                                    Text("最近判定：${rule.lastDecisionNote}", fontSize = 11.sp, color = MiColors.Brand)
                                }
                            }
                        }
                    }
                }
            }
        }

        // 3. Active Temporary `set_watch` Episodes
        Card(
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(containerColor = MiColors.CardWhite),
            border = BorderStroke(0.8.dp, MiColors.Hairline),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("进行中的临时盯守 (${activeWatchEpisodes.size})", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = MiColors.TextPrimary)
                if (activeWatchEpisodes.isEmpty()) {
                    Text(
                        "当前没有挂起中的跨分钟临时任务。管家在接电话降音量、烧水复查等场景下会自动挂起并显示在此。",
                        fontSize = 12.sp,
                        color = MiColors.TextMuted,
                    )
                } else {
                    activeWatchEpisodes.forEach { ep ->
                        val remSecs = ep.expiresAtMs?.let { ((it - nowTickMs) / 1000L).coerceAtLeast(0L) }
                        Surface(shape = RoundedCornerShape(14.dp), color = MiColors.BrandSoft, modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(ep.goal ?: ep.auditSummary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = MiColors.TextPrimary)
                                    val ttlText = when {
                                        remSecs == null -> "事件触发型盯守"
                                        remSecs >= 60L -> "剩余约 ${remSecs / 60} 分钟"
                                        else -> "剩余 ${remSecs} 秒"
                                    }
                                    Text(ttlText, fontSize = 11.sp, color = MiColors.Brand)
                                }
                                OutlinedButton(
                                    onClick = { onCancelActiveWatch(ep.episodeId) },
                                    shape = RoundedCornerShape(10.dp),
                                ) { Text("取消", fontSize = 12.sp, color = MiColors.TextSecondary) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun MiWatchesAndSchedulesDialog(
    scheduledReminders: List<ScheduledReminder>,
    semanticWatches: List<SemanticWatchRule>,
    activeWatchEpisodes: List<EpisodeRecord>,
    nowTickMs: Long,
    onSaveReminder: (ScheduledReminder) -> Unit,
    onDeleteReminder: (String) -> Unit,
    onSaveSemanticWatch: (SemanticWatchRule) -> Unit,
    onDeleteSemanticWatch: (String) -> Unit,
    onCancelActiveWatch: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MiColors.CanvasBg,
        shape = RoundedCornerShape(24.dp),
        title = { Text("活跃盯守与定时提醒", fontWeight = FontWeight.Bold) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                MiWatchesAndSchedulesSection(
                    scheduledReminders = scheduledReminders,
                    semanticWatches = semanticWatches,
                    activeWatchEpisodes = activeWatchEpisodes,
                    nowTickMs = nowTickMs,
                    onSaveReminder = onSaveReminder,
                    onDeleteReminder = onDeleteReminder,
                    onSaveSemanticWatch = onSaveSemanticWatch,
                    onDeleteSemanticWatch = onDeleteSemanticWatch,
                    onCancelActiveWatch = onCancelActiveWatch,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("完成", color = MiColors.Brand, fontWeight = FontWeight.Bold) }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CreateReminderDialog(
    onDismiss: () -> Unit,
    onConfirm: (ScheduledReminder) -> Unit,
) {
    var title by remember { mutableStateOf("") }
    var instruction by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf(ReminderScheduleKind.DAILY_TIME) }
    var hourText by remember { mutableStateOf("22") }
    var minuteText by remember { mutableStateOf("00") }
    var weekdaysOnly by remember { mutableStateOf(false) }
    var intervalText by remember { mutableStateOf("60") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MiColors.CardWhite,
        shape = RoundedCornerShape(24.dp),
        title = { Text("新建定时提醒", fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("标题（如：睡前提醒）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = instruction,
                    onValueChange = { instruction = it },
                    label = { Text("到点后管家要做什么（如：通过音箱播报提醒）") },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        ReminderScheduleKind.DAILY_TIME to "每日时刻",
                        ReminderScheduleKind.INTERVAL_MINUTES to "每隔 N 分钟",
                        ReminderScheduleKind.ONE_SHOT to "单次倒计时",
                    ).forEach { (k, label) ->
                        FilterChip(
                            selected = kind == k,
                            onClick = { kind = k },
                            label = { Text(label, fontSize = 12.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MiColors.BrandSoft,
                                selectedLabelColor = MiColors.Brand,
                            ),
                        )
                    }
                }
                if (kind == ReminderScheduleKind.DAILY_TIME) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = hourText,
                            onValueChange = { hourText = it.filter(Char::isDigit).take(2) },
                            label = { Text("时 (0-23)") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = minuteText,
                            onValueChange = { minuteText = it.filter(Char::isDigit).take(2) },
                            label = { Text("分 (0-59)") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("仅工作日（周一至周五）", fontSize = 13.sp, color = MiColors.TextPrimary)
                        Switch(checked = weekdaysOnly, onCheckedChange = { weekdaysOnly = it })
                    }
                } else {
                    OutlinedTextField(
                        value = intervalText,
                        onValueChange = { intervalText = it.filter(Char::isDigit).take(4) },
                        label = { Text(if (kind == ReminderScheduleKind.INTERVAL_MINUTES) "间隔分钟数" else "多少分钟后提醒") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = title.isNotBlank() && instruction.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                onClick = {
                    val now = System.currentTimeMillis()
                    val h = (hourText.toIntOrNull() ?: 22).coerceIn(0, 23)
                    val m = (minuteText.toIntOrNull() ?: 0).coerceIn(0, 59)
                    val mins = (intervalText.toIntOrNull() ?: 60).coerceIn(1, 10_080)
                    val draft = ScheduledReminder(
                        reminderId = "rem_${UUID.randomUUID().toString().take(8)}",
                        title = title.trim(),
                        instruction = instruction.trim(),
                        scheduleKind = kind,
                        hour = h,
                        minute = m,
                        weekdays = if (weekdaysOnly && kind == ReminderScheduleKind.DAILY_TIME) listOf(1, 2, 3, 4, 5) else emptyList(),
                        intervalMinutes = mins,
                        nextTriggerAtMs = if (kind == ReminderScheduleKind.ONE_SHOT) now + mins * 60_000L else now,
                        enabled = true,
                        createdAtMs = now,
                        updatedAtMs = now,
                    )
                    val computed = if (kind == ReminderScheduleKind.ONE_SHOT) {
                        draft
                    } else {
                        draft.copy(nextTriggerAtMs = ReminderScheduleCalculator.computeNextTriggerMs(draft, now))
                    }
                    onConfirm(computed)
                },
            ) { Text("创建") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
internal fun CreateSemanticWatchDialog(
    onDismiss: () -> Unit,
    onConfirm: (SemanticWatchRule) -> Unit,
) {
    var title by remember { mutableStateOf("") }
    var conditionText by remember { mutableStateOf("") }
    var keywordsText by remember { mutableStateOf("") }
    var durationSecsText by remember { mutableStateOf("30") }
    var tempAutoExpire by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MiColors.CardWhite,
        shape = RoundedCornerShape(24.dp),
        title = { Text("新建视觉/语义持续看护", fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    "适合米家普通自动化无法表达的持续视觉/语义场景（如宠物抓沙发、门口久留）；系统会自动用滑窗比例防单帧误报。",
                    fontSize = 12.sp,
                    color = MiColors.TextSecondary,
                )
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("看护名称（如：沙发防猫抓）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = conditionText,
                    onValueChange = { conditionText = it },
                    label = { Text("自然语言看护条件") },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = keywordsText,
                    onValueChange = { keywordsText = it },
                    label = { Text("匹配关键词（逗号分隔，可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = durationSecsText,
                    onValueChange = { durationSecsText = it.filter(Char::isDigit).take(3) },
                    label = { Text("持续确认窗口秒数（默认 30 秒）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("一次性看护（触发一次后自动停用）", fontSize = 13.sp, color = MiColors.TextPrimary)
                    Switch(checked = tempAutoExpire, onCheckedChange = { tempAutoExpire = it })
                }
            }
        },
        confirmButton = {
            Button(
                enabled = title.isNotBlank() && conditionText.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                onClick = {
                    val now = System.currentTimeMillis()
                    val kws = keywordsText.split(',', '，', '、', ' ')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .distinct()
                    onConfirm(
                        SemanticWatchRule(
                            watchId = "sw_${UUID.randomUUID().toString().take(8)}",
                            title = title.trim(),
                            conditionText = conditionText.trim(),
                            keywords = kws,
                            durationSecs = (durationSecsText.toIntOrNull() ?: 30).coerceIn(0, 600),
                            durationRatio = 0.6f,
                            exitDebounceSecs = 45,
                            temporaryAutoExpire = tempAutoExpire,
                            enabled = true,
                            createdAtMs = now,
                            updatedAtMs = now,
                        ),
                    )
                },
            ) { Text("创建看护") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
