package com.miloco.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.miloco.core.domain.DreamingReport
import com.miloco.core.domain.MemberRole
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A submitted operation survives scrolling the card out of either screen's lazy list. */
internal class DreamingCardState(private val scope: CoroutineScope) {
    var busy by mutableStateOf(false)
        private set
    var running by mutableStateOf(false)
        private set
    var revision by mutableIntStateOf(0)
        private set

    fun submit(
        isRun: Boolean,
        onToast: (String) -> Unit,
        onChanged: suspend () -> Unit,
        operation: suspend () -> DreamingReport?,
    ) {
        if (busy) return
        busy = true
        running = isRun
        scope.launch {
            try {
                val result = operation()
                if (result?.ran == true) onChanged()
                else onToast(result?.skipReason ?: "画像建议不存在或已处理")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onToast(e.message ?: "记忆整理操作失败")
            } finally {
                revision++
                busy = false
                running = false
            }
        }
    }
}

@Composable
internal fun MiDreamingReportCard(
    state: DreamingCardState,
    role: MemberRole,
    foreground: Boolean,
    loadReport: suspend () -> DreamingReport?,
    runDreaming: suspend () -> DreamingReport,
    resolveSuggestion: suspend (String, String) -> DreamingReport?,
    onToast: (String) -> Unit,
    onChanged: suspend () -> Unit = {},
) {
    if (!role.canApproveIrreversible) return
    val read by rememberUpdatedState(loadReport)
    var report by remember(state) { mutableStateOf<DreamingReport?>(null) }
    var error by remember(state) { mutableStateOf<String?>(null) }
    LaunchedEffect(state, state.revision, foreground) {
        if (!foreground) return@LaunchedEffect
        while (true) {
            try {
                report = read() ?: DreamingReport(ran = false, skipReason = "尚未运行过记忆整理")
                error = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                report = null
                error = e.message ?: "读取整理报告失败"
            }
            delay(15_000)
        }
    }

    val latest = report
    val admin = role == MemberRole.ADMIN
    MiGroupCard {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("夜间记忆整理 (Dreaming)", modifier = Modifier.weight(1f), fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = MiColors.TextPrimary)
                if (latest?.ran == true) CapabilityBadgeChip(if (latest.usedLlm) "LLM 整理" else "确定性整理", active = latest.usedLlm)
            }
            if (latest?.ran == true) {
                val lastRun = remember(latest.ranAtMs) {
                    Instant.ofEpochMilli(latest.ranAtMs).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
                }
                Text("最近整理  $lastRun", fontSize = 13.sp, color = MiColors.TextSecondary)
                Text(
                    "短期记忆 ${latest.consumedWorkingCount} 条 · 合并 ${latest.mergedCount} 条 · 晋升 ${latest.promotedConfirmedIds.size} 条\n" +
                        "降级或替代 ${latest.demotedOrSupersededIds.size} 条 · 清理过期 ${latest.prunedExpiredCount} 条",
                    fontSize = 13.sp, color = MiColors.TextSecondary,
                )
                if (latest.summaryNarrative.isNotBlank()) Text(latest.summaryNarrative, fontSize = 14.sp, color = MiColors.TextPrimary)
                val pending = latest.profileSuggestions.filter { it.status == "PENDING" }
                if (pending.isNotEmpty()) Text("待采纳的成员画像建议", fontWeight = FontWeight.Medium, color = MiColors.TextPrimary)
                for (suggestion in pending) {
                    Text("${suggestion.memberName} · ${suggestion.suggestedTrait}", fontSize = 14.sp, color = MiColors.TextPrimary)
                    Text("观察到 ${suggestion.distinctDays} 天 · ${suggestion.evidenceSummary}", fontSize = 13.sp, color = MiColors.TextSecondary)
                    if (admin) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                enabled = !state.busy,
                                onClick = { state.submit(false, onToast, onChanged) { resolveSuggestion(suggestion.suggestionId, "ACCEPT") } },
                            ) { Text("采纳") }
                            TextButton(
                                enabled = !state.busy,
                                onClick = { state.submit(false, onToast, onChanged) { resolveSuggestion(suggestion.suggestionId, "DISMISS") } },
                            ) { Text("忽略") }
                        }
                    }
                }
            } else {
                Text(error ?: latest?.skipReason ?: "正在读取整理报告…", fontSize = 14.sp, color = MiColors.TextSecondary)
            }
            if (admin) {
                Button(
                    enabled = !state.busy && latest != null,
                    colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                    onClick = { state.submit(true, onToast, onChanged, runDreaming) },
                ) {
                    if (state.running) {
                        CircularProgressIndicator(modifier = Modifier.padding(end = 8.dp).size(16.dp), strokeWidth = 2.dp)
                    }
                    Text(if (state.running) "正在整理记忆…" else "立即整理记忆 (/dreaming)")
                }
            }
        }
    }
}
