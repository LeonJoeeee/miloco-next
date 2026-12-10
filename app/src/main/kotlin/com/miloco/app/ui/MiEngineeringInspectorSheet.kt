package com.miloco.app.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.miloco.app.HostRuntime
import com.miloco.core.domain.AppliancePhase
import com.miloco.core.domain.DecisionRoute
import com.miloco.core.domain.DecisionTrace
import com.miloco.core.domain.EpisodeRecord
import com.miloco.core.domain.EpisodeState
import com.miloco.core.domain.LivingSituationState
import com.miloco.core.domain.Modality
import com.miloco.core.domain.PerceptEvent
import com.miloco.core.domain.TurnDecision
import com.miloco.core.domain.WorldSummaryView
import com.miloco.core.fusion.AcousticMeterSnapshot
import com.miloco.core.inference.NativeHardwareProfile
import com.miloco.core.storage.MilocoStore
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

enum class EngineeringInspectorTab(val label: String) {
    MIND("概览"),
    EYES("视觉"),
    TRACES("推理"),
    EARS("音频"),
    NERVES("设备"),
}

fun formatCompactAndroidAccelerator(rawAccel: String?): String {
    val s = rawAccel.orEmpty().trim()
    if (s.isEmpty()) return "未报告"
    return when {
        s.contains("Hexagon", ignoreCase = true) || s.contains("HTP", ignoreCase = true) -> "Hexagon NPU"
        s.contains("CUDA", ignoreCase = true) -> "NVIDIA CUDA"
        s.contains("Adreno", ignoreCase = true) || s.contains("OpenCL", ignoreCase = true) -> "Adreno GPU"
        s.contains("Vulkan", ignoreCase = true) -> "Vulkan GPU"
        s.contains("CPU", ignoreCase = true) -> "CPU"
        else -> s.take(20)
    }
}

fun formatCompactLocalModelName(rawFile: String?): String {
    val f = rawFile.orEmpty().trim()
    if (f.isEmpty()) return "未加载"
    return when {
        f.contains("gemma-4-E4B", ignoreCase = true) -> "Gemma 4 E4B"
        f.contains("gemma-4-E2B", ignoreCase = true) -> "Gemma 4 E2B"
        f.contains("mimo", ignoreCase = true) -> f.removeSuffix(".gguf").take(22)
        else -> f.removeSuffix(".gguf").take(22)
    }
}

private val EngTimeFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
private val EngShortTimeFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
private val EngDateTimeFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm")

private fun fmtEngTime(ms: Long?): String {
    if (ms == null || ms <= 0L) return "--:--:--"
    return runCatching {
        Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(EngTimeFmt)
    }.getOrDefault("--:--:--")
}

private fun fmtEngSmartDateTime(ms: Long?): String {
    if (ms == null || ms <= 0L) return "—"
    return runCatching {
        val zone = ZoneId.systemDefault()
        val zdt = Instant.ofEpochMilli(ms).atZone(zone)
        val today = LocalDate.now(zone)
        if (zdt.toLocalDate() == today) zdt.format(EngShortTimeFmt) else zdt.format(EngDateTimeFmt)
    }.getOrDefault("—")
}

private fun fmtEngLatency(ms: Long?): String {
    if (ms == null || ms <= 0L) return "—"
    return if (ms >= 1000L) "${"%.2f".format(ms / 1000.0)} s" else "$ms ms"
}

private fun humanEpisodeOutcome(ep: EpisodeRecord): String = when (ep.decision) {
    TurnDecision.IGNORED -> "已静默忽略"
    TurnDecision.NO_OP -> {
        val reply = ep.auditSummary
        val hasCameraNoFrameTool = ep.stepTraces.any { st ->
            st.toolCalls.any { tc ->
                tc.resultText.contains("CAMERA_NO_LIVE_FRAME") || tc.resultText.contains("CAMERA_SNAPSHOT_EGRESS_BLOCKED")
            }
        }
        val cameraMissing = hasCameraNoFrameTool ||
            ((reply.contains("看不到") || reply.contains("没有取得") || reply.contains("无法查看") || reply.contains("未接入")) &&
                (reply.contains("画面") || reply.contains("摄像头") || reply.contains("镜头")))
        when {
            cameraMissing -> "未取得画面"
            !ep.userPrompt.isNullOrBlank() && (reply.contains("失败") || reply.contains("异常")) -> "未能完成"
            !ep.userPrompt.isNullOrBlank() -> "已回复 · 未控设备"
            else -> "未操作设备"
        }
    }
    TurnDecision.ACTED -> {
        val count = ep.actionsTaken.count { !it.startsWith("QUEUED_APPROVAL:") }
        if (count > 0) "已执行 $count 项操作" else "已执行"
    }
    TurnDecision.WATCHING -> "持续盯守"
    TurnDecision.AWAITING_APPROVAL -> "等待审批"
    TurnDecision.ESCALATED -> "安防提醒"
}

private fun humanDecisionRouteLabel(route: DecisionRoute): String = when (route) {
    DecisionRoute.HARD_SAFETY_FAST_TRACK -> "紧急安全直通"
    DecisionRoute.SEMANTIC_DANGER_VERIFY -> "语义风险核验"
    DecisionRoute.SEMANTIC_DANGER_CHECK -> "语义风险排查"
    DecisionRoute.SILENT_NO_OP -> "静默忽略"
    DecisionRoute.SILENT_MEMORIZE -> "静默记忆"
    DecisionRoute.LOCAL_SHARED_KV -> "本机直接处理"
    DecisionRoute.CLOUD_NATIVE_AUDIO -> "云端音频处理"
    DecisionRoute.CLOUD_LOCAL_HANDOFF -> "转交云端处理"
    DecisionRoute.CLOUD_ONLY_DIRECT -> "云端直接处理"
}

private fun resolveRoomDisplayName(roomId: String?, world: WorldSummaryView?): String {
    if (roomId.isNullOrBlank()) return "全屋"
    val fromRooms = world?.rooms?.firstOrNull { it.roomId == roomId }?.roomName
    if (!fromRooms.isNullOrBlank()) return fromRooms
    val fromTopo = world?.topology?.roomName(roomId)
    if (!fromTopo.isNullOrBlank() && fromTopo != roomId) return fromTopo
    return roomId
}

/**
 * Clean Material 3 / Google DevTools-grade 5-tab Engineering Workbench:
 * - 56dp Top Bar: Back icon, "工程台", Refresh icon;
 * - 48dp full-fit accessible 5-tab underline bar: 概览 / 视觉 / 推理 / 音频 / 设备;
 * - Honest accelerator/model reporting, clean rounded progress bars without M3 stop dots,
 *   resolved human room names, date-aware timestamps, and 2-line aligned expandable episode rows.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MiEngineeringInspectorSheet(
    initialTab: EngineeringInspectorTab = EngineeringInspectorTab.TRACES,
    world: WorldSummaryView?,
    livingSituation: LivingSituationState?,
    hardwareProfile: NativeHardwareProfile?,
    fastQaAvailable: Boolean,
    recentDecisionTraces: List<DecisionTrace>,
    activeWatchEpisodes: List<EpisodeRecord> = emptyList(),
    episodes: List<EpisodeRecord>,
    recentEvents: List<PerceptEvent>,
    cameraStatusProvider: ((String) -> String?)? = null,
    hostMicEnabled: Boolean,
    hostMicRoomId: String = "living_room",
    hostMicStatus: HostRuntime.HostMicStatus = HostRuntime.HostMicStatus(),
    perceptionPaused: Boolean,
    acousticMeterProvider: () -> AcousticMeterSnapshot,
    onToggleHostMic: (Boolean) -> Unit,
    onSelectHostMicRoom: (String) -> Unit = {},
    onOpenAiSettings: () -> Unit,
    onOpenCameraGovernance: () -> Unit,
    onRefreshNow: () -> Unit,
    onLoadEvidenceFrame: (cameraId: String, frameId: String) -> ByteArray?,
    onCopyTraceJson: (String) -> Unit,
    snackbarHost: (@Composable () -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    var activeTab by remember(initialTab) { mutableStateOf(initialTab) }
    var expandedEpisodeId by remember { mutableStateOf<String?>(null) }
    var showRuntimeDetails by remember { mutableStateOf(false) }
    var expandAllNotes by remember { mutableStateOf(false) }
    var liveMeter by remember { mutableStateOf(acousticMeterProvider()) }
    var previewRefreshEpoch by remember { mutableStateOf(0) }

    LaunchedEffect(activeTab, hostMicEnabled) {
        liveMeter = acousticMeterProvider()
        when (activeTab) {
            EngineeringInspectorTab.EARS -> {
                while (isActive) {
                    delay(250L)
                    liveMeter = acousticMeterProvider()
                }
            }
            EngineeringInspectorTab.TRACES, EngineeringInspectorTab.MIND -> {
                while (isActive) {
                    delay(2_000L)
                    onRefreshNow()
                }
            }
            else -> Unit
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MiColors.CanvasBg)
            .navigationBarsPadding(),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // 1. Clean 56dp Top Bar + 48dp Underline 5-Tab Bar (seamless status bar surface in Light & Dark)
            val engTopSurface = if (LocalMiPalette.current.isDark) MiColors.CanvasBg else MiColors.CardWhite
            Surface(color = engTopSurface, shadowElevation = 0.dp, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.statusBarsPadding()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp)
                            .padding(horizontal = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            MiIconActionButton(
                                glyph = MiIconGlyph.BACK,
                                contentDescription = "关闭工程台",
                                onClick = onDismiss,
                            )
                            Text(
                                text = "工程台",
                                fontSize = 20.sp,
                                lineHeight = 28.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MiColors.TextPrimary,
                            )
                        }
                        MiIconActionButton(
                            glyph = MiIconGlyph.REFRESH,
                            contentDescription = "刷新运行数据",
                            tint = MiColors.TextSecondary,
                            onClick = {
                                previewRefreshEpoch += 1
                                onRefreshNow()
                            },
                        )
                    }

                    MiUnderlineTabRow(
                        labels = EngineeringInspectorTab.entries.map { it.label },
                        selectedIndex = EngineeringInspectorTab.entries.indexOf(activeTab),
                        onSelect = { idx -> activeTab = EngineeringInspectorTab.entries[idx] },
                        scrollable = false,
                        modifier = Modifier.padding(horizontal = 8.dp),
                    )
                    HorizontalDivider(color = MiColors.Hairline, thickness = 0.6.dp)
                }
            }

            // 2. High-Signal Telemetry Content
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                when (activeTab) {
                    EngineeringInspectorTab.TRACES -> {
                        // Compact Runtime Summary Card (also holds empty FastQA status cleanly)
                        item(key = "eng_runtime") {
                            val accelLabel = formatCompactAndroidAccelerator(hardwareProfile?.activeAccelerator)
                            val rawAccel = hardwareProfile?.activeAccelerator?.takeIf { it.isNotBlank() } ?: "未报告"
                            val rawModelFile = hardwareProfile?.loadedButlerModelFile
                                ?: hardwareProfile?.loadedJevModelFile
                            val modelShort = formatCompactLocalModelName(rawModelFile)
                            val fastQaStateSummary = when {
                                !fastQaAvailable -> "未启用"
                                recentDecisionTraces.isEmpty() -> "引擎就绪 · 尚无记录"
                                else -> "引擎就绪 · ${recentDecisionTraces.size} 条"
                            }
                            MiGroupCard(shape = RoundedCornerShape(16.dp)) {
                                Column(
                                    modifier = Modifier.padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    EngKeyValueRow(label = "推理后端", value = accelLabel)
                                    EngKeyValueRow(label = "本地模型", value = modelShort)
                                    EngKeyValueRow(label = "FastQA", value = fastQaStateSummary)
                                    if (showRuntimeDetails) {
                                        HorizontalDivider(thickness = 0.6.dp, color = MiColors.Hairline)
                                        EngKeyValueRow(label = "原始后端", value = rawAccel, mono = true)
                                        EngKeyValueRow(label = "权重文件", value = rawModelFile ?: "—", mono = true)
                                        EngKeyValueRow(label = "音频理解", value = if (hardwareProfile?.mtmdAudioReady == true) "支持" else "未启用")
                                        EngKeyValueRow(label = "视觉理解", value = if (hardwareProfile?.mtmdVisionReady == true) "支持" else "未启用")
                                        EngKeyValueRow(label = "MTP 加速", value = if (hardwareProfile?.mtpSpeculativeReady == true) "支持" else "未启用")
                                        val ctxToks = hardwareProfile?.loadedContextTokens ?: 0
                                        if (ctxToks > 0) {
                                            val ctxLabel = if (ctxToks >= 1024 && ctxToks % 1024 == 0) "${ctxToks / 1024}K" else "$ctxToks"
                                            val kvTag = hardwareProfile?.kvCacheType?.uppercase() ?: "F16"
                                            EngKeyValueRow(label = "上下文窗口", value = "$ctxLabel · $kvTag KV", mono = true)
                                        }
                                        val lastPrompt = hardwareProfile?.lastChatPromptTokens
                                        val lastCached = hardwareProfile?.lastChatCachedTokens
                                        if (lastPrompt != null && lastPrompt > 0 && lastCached != null) {
                                            val pct = (lastCached * 100) / lastPrompt
                                            val pfMs = hardwareProfile.lastChatPrefillMs?.let { " · ${it}ms" }.orEmpty()
                                            EngKeyValueRow(label = "KV 前缀复用", value = "$lastCached/$lastPrompt ($pct%)$pfMs", mono = true)
                                        }
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.End,
                                        ) {
                                            TextButton(onClick = {
                                                onDismiss()
                                                onOpenAiSettings()
                                            }) {
                                                Text("前往管家设置", fontSize = 13.sp, color = MiColors.Brand, fontWeight = FontWeight.Medium)
                                            }
                                        }
                                    }
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable { showRuntimeDetails = !showRuntimeDetails }
                                            .padding(top = 2.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = if (showRuntimeDetails) "收起运行详情" else "运行详情",
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = MiColors.Brand,
                                        )
                                        MiVectorIcon(
                                            glyph = if (showRuntimeDetails) MiIconGlyph.CHEVRON_UP else MiIconGlyph.CHEVRON_DOWN,
                                            tint = MiColors.TextMuted,
                                            modifier = Modifier.size(16.dp),
                                        )
                                    }
                                }
                            }
                        }

                        // FastQA Decision Stream (only renders dedicated section when traces exist!)
                        if (recentDecisionTraces.isNotEmpty()) {
                            item(key = "eng_fastqa") {
                                val shownTraces = remember(recentDecisionTraces) { recentDecisionTraces.take(6) }
                                val traceCountLabel = if (recentDecisionTraces.size > shownTraces.size) {
                                    "显示最近 ${shownTraces.size} / ${recentDecisionTraces.size} 条"
                                } else {
                                    "${shownTraces.size} 条"
                                }
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    MiSectionLabel(
                                        text = "FastQA 决策流",
                                        trailing = {
                                            Text(traceCountLabel, fontSize = 12.sp, color = MiColors.TextMuted)
                                        },
                                    )
                                    shownTraces.forEach { tr ->
                                        FastQaTraceCard(
                                            trace = tr,
                                            roomDisplayName = resolveRoomDisplayName(tr.roomId, world),
                                        )
                                    }
                                }
                            }
                        }

                        // Recent Episodes — 2-line aligned expandable list directly on first screen!
                        item(key = "eng_episodes") {
                            val shownEpisodes = remember(episodes) { episodes.take(20) }
                            val countText = "最近 ${shownEpisodes.size} 条"
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                MiSectionLabel(
                                    text = "最近回合",
                                    trailing = {
                                        Text(countText, fontSize = 12.sp, color = MiColors.TextMuted)
                                    },
                                )
                                MiGroupCard(shape = RoundedCornerShape(16.dp)) {
                                    if (shownEpisodes.isEmpty()) {
                                        Text(
                                            text = "暂无推理回合记录",
                                            fontSize = 14.sp,
                                            color = MiColors.TextSecondary,
                                            modifier = Modifier.padding(16.dp),
                                        )
                                    } else {
                                        shownEpisodes.forEachIndexed { idx, ep ->
                                            if (idx > 0) MiInsetDivider(startIndent = 16.dp)
                                            val isExpanded = expandedEpisodeId == ep.episodeId
                                            val summaryTitle = (ep.userPrompt?.takeIf { it.isNotBlank() } ?: ep.auditSummary)
                                                .replace(Regex("^\\[[A-Z_]+]\\s*"), "")
                                                .trim()
                                            val outcomeText = humanEpisodeOutcome(ep)
                                            val outcomeColor = when (ep.decision) {
                                                TurnDecision.ACTED -> MiColors.Brand
                                                TurnDecision.ESCALATED -> MiColors.Danger
                                                TurnDecision.AWAITING_APPROVAL -> MiColors.Warn
                                                else -> MiColors.TextSecondary
                                            }

                                            Column(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clickable {
                                                        expandedEpisodeId = if (isExpanded) null else ep.episodeId
                                                    }
                                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    verticalAlignment = Alignment.Top,
                                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                                ) {
                                                    Column(
                                                        modifier = Modifier.weight(1f),
                                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                                    ) {
                                                        Text(
                                                            text = summaryTitle,
                                                            fontSize = 15.sp,
                                                            lineHeight = 21.sp,
                                                            fontWeight = FontWeight.Medium,
                                                            color = MiColors.TextPrimary,
                                                            maxLines = 2,
                                                            overflow = TextOverflow.Ellipsis,
                                                        )
                                                        Row(
                                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                            verticalAlignment = Alignment.CenterVertically,
                                                        ) {
                                                            Text(
                                                                text = fmtEngSmartDateTime(ep.updatedAtMs),
                                                                fontSize = 12.sp,
                                                                fontFamily = FontFamily.Monospace,
                                                                color = MiColors.TextMuted,
                                                            )
                                                            Text(
                                                                text = "·",
                                                                fontSize = 12.sp,
                                                                color = MiColors.TextMuted,
                                                            )
                                                            Text(
                                                                text = outcomeText,
                                                                fontSize = 12.sp,
                                                                color = outcomeColor,
                                                            )
                                                        }
                                                    }
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                                    ) {
                                                        Text(
                                                            text = fmtEngLatency(ep.latencyMs),
                                                            fontSize = 12.sp,
                                                            fontFamily = FontFamily.Monospace,
                                                            color = MiColors.TextSecondary,
                                                        )
                                                        MiVectorIcon(
                                                            glyph = if (isExpanded) MiIconGlyph.CHEVRON_UP else MiIconGlyph.CHEVRON_DOWN,
                                                            tint = MiColors.TextMuted,
                                                            modifier = Modifier.size(16.dp),
                                                        )
                                                    }
                                                }

                                                if (isExpanded) {
                                                    Surface(
                                                        shape = RoundedCornerShape(12.dp),
                                                        color = MiColors.CardSoft,
                                                        modifier = Modifier.fillMaxWidth(),
                                                    ) {
                                                        Column(
                                                            modifier = Modifier.padding(12.dp),
                                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                                        ) {
                                                            val cachePct = if (ep.usage.promptTokens > 0) {
                                                                (ep.usage.cachedPromptTokens * 100) / ep.usage.promptTokens
                                                            } else 0
                                                            EngKeyValueRow("模型", ep.modelUsed.ifBlank { "—" }, mono = true)
                                                            EngKeyValueRow("步骤 / 耗时", "${ep.stepsUsed} 步 · ${ep.latencyMs ?: 0} ms", mono = true)
                                                            EngKeyValueRow(
                                                                "Token / 缓存",
                                                                "${ep.usage.promptTokens} (命中 $cachePct%) · 出 ${ep.usage.completionTokens}",
                                                                mono = true,
                                                            )
                                                            ep.decisionTrace?.let { tr ->
                                                                Spacer(Modifier.height(4.dp))
                                                                FastQaTraceCard(
                                                                    trace = tr,
                                                                    roomDisplayName = resolveRoomDisplayName(tr.roomId, world),
                                                                )
                                                            }
                                                            if (!ep.userPrompt.isNullOrBlank()) {
                                                                HorizontalDivider(thickness = 0.6.dp, color = MiColors.Hairline)
                                                                Text("输入：${ep.userPrompt}", fontSize = 12.sp, color = MiColors.TextPrimary)
                                                            }
                                                            Text("输出：${ep.auditSummary}", fontSize = 12.sp, lineHeight = 18.sp, color = MiColors.TextSecondary)
                                                            ep.contextBreakdown?.let { cb ->
                                                                HorizontalDivider(thickness = 0.6.dp, color = MiColors.Hairline)
                                                                Text(
                                                                    "Context 构成 · ${cb.inputChannel} / ${cb.callerRole} · think=${if (cb.thinkingEnabled) cb.reasoningEffort else "off"} · 历史 ${cb.historyTurnCount} 轮 · 工具 ${cb.toolDeclarations.size} 个",
                                                                    fontSize = 11.sp,
                                                                    fontFamily = FontFamily.Monospace,
                                                                    color = MiColors.Brand,
                                                                )
                                                                if (cb.attachedMediaRefs.isNotEmpty()) {
                                                                    Text(
                                                                        "实际媒体：${cb.attachedMediaRefs.joinToString("，")}",
                                                                        fontSize = 11.sp,
                                                                        fontFamily = FontFamily.Monospace,
                                                                        color = MiColors.TextSecondary,
                                                                    )
                                                                }
                                                            }
                                                            ep.stepTraces.forEach { st ->
                                                                Surface(
                                                                    shape = RoundedCornerShape(10.dp),
                                                                    color = MiColors.CardWhite,
                                                                    modifier = Modifier.fillMaxWidth(),
                                                                ) {
                                                                    Column(
                                                                        modifier = Modifier.padding(10.dp),
                                                                        verticalArrangement = Arrangement.spacedBy(3.dp),
                                                                    ) {
                                                                        Text(
                                                                            "Step ${st.stepIndex} · ${st.llmLatencyMs} ms · ${st.finishReason}",
                                                                            fontSize = 11.sp,
                                                                            fontFamily = FontFamily.Monospace,
                                                                            fontWeight = FontWeight.Medium,
                                                                            color = MiColors.TextPrimary,
                                                                        )
                                                                        st.toolCalls.forEach { tc ->
                                                                            Text(
                                                                                "${if (tc.succeeded) "OK" else "ERR"} ${tc.toolName} (${tc.durationMs} ms): ${tc.resultText.take(120)}",
                                                                                fontSize = 11.sp,
                                                                                fontFamily = FontFamily.Monospace,
                                                                                color = if (tc.succeeded) MiColors.Brand else MiColors.Danger,
                                                                            )
                                                                        }
                                                                        st.rawModelOutput?.let { RawModelOutput(it) }
                                                                    }
                                                                }
                                                            }
                                                            Row(
                                                                modifier = Modifier.fillMaxWidth(),
                                                                horizontalArrangement = Arrangement.End,
                                                            ) {
                                                                TextButton(
                                                                    onClick = {
                                                                        val raw = runCatching {
                                                                            MilocoStore.json.encodeToString(EpisodeRecord.serializer(), ep)
                                                                        }.getOrDefault(ep.toString())
                                                                        onCopyTraceJson(raw)
                                                                    },
                                                                ) {
                                                                    Text("复制 JSON", fontSize = 12.sp, color = MiColors.Brand, fontWeight = FontWeight.Medium)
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
                        }
                    }

                    EngineeringInspectorTab.MIND -> {
                        item(key = "mind_rooms") {
                            val rooms = livingSituation?.roomSituations?.values?.sortedByDescending { it.updatedAtMs }.orEmpty()
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                MiSectionLabel(
                                    text = "房间情景状态",
                                    trailing = { Text("${rooms.size} 间", fontSize = 12.sp, color = MiColors.TextMuted) },
                                )
                                MiGroupCard(shape = RoundedCornerShape(16.dp)) {
                                    if (rooms.isEmpty()) {
                                        Text(
                                            text = "暂无房间在场或睡眠快照",
                                            fontSize = 14.sp,
                                            color = MiColors.TextSecondary,
                                            modifier = Modifier.padding(16.dp),
                                        )
                                    } else {
                                        rooms.forEachIndexed { idx, rs ->
                                            if (idx > 0) MiInsetDivider(startIndent = 16.dp)
                                            Column(
                                                modifier = Modifier.padding(16.dp),
                                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                            ) {
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.SpaceBetween,
                                                    verticalAlignment = Alignment.CenterVertically,
                                                ) {
                                                    Text(
                                                        rs.roomName.ifBlank { resolveRoomDisplayName(rs.roomId, world) },
                                                        fontSize = 15.sp,
                                                        fontWeight = FontWeight.Medium,
                                                        color = MiColors.TextPrimary,
                                                    )
                                                    Text(
                                                        fmtEngTime(rs.updatedAtMs),
                                                        fontSize = 12.sp,
                                                        fontFamily = FontFamily.Monospace,
                                                        color = MiColors.TextMuted,
                                                    )
                                                }
                                                val stateParts = buildList {
                                                    add(
                                                        when (rs.occupancyState) {
                                                            "PRESENT" -> "有人"
                                                            "ABSENT" -> "无人"
                                                            "RECENTLY_LEFT" -> "刚离开"
                                                            else -> "未知"
                                                        },
                                                    )
                                                    rs.peopleCountEstimate?.let { add("$it 人") }
                                                    rs.isSleeping?.let { add(if (it) "睡眠中" else "清醒") }
                                                    rs.okToVoiceInterrupt?.let { add(if (it) "可语音播报" else "静默免打扰") }
                                                }.joinToString(" · ")
                                                Text(stateParts, fontSize = 13.sp, color = MiColors.TextSecondary)
                                                if (rs.activitySummary.isNotBlank()) {
                                                    Text(rs.activitySummary, fontSize = 12.sp, color = MiColors.TextMuted)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        item(key = "mind_notes") {
                            val notes = livingSituation?.conversationNotes.orEmpty().asReversed()
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                MiSectionLabel(
                                    text = "情景记忆笔记",
                                    trailing = { Text("${notes.size} 条", fontSize = 12.sp, color = MiColors.TextMuted) },
                                )
                                MiGroupCard(shape = RoundedCornerShape(16.dp)) {
                                    if (notes.isEmpty()) {
                                        Text(
                                            text = "暂无静默沉淀笔记",
                                            fontSize = 14.sp,
                                            color = MiColors.TextSecondary,
                                            modifier = Modifier.padding(16.dp),
                                        )
                                    } else {
                                        val visibleNotes = if (expandAllNotes) notes.take(16) else notes.take(4)
                                        visibleNotes.forEachIndexed { idx, note ->
                                            if (idx > 0) MiInsetDivider(startIndent = 16.dp)
                                            Column(
                                                modifier = Modifier.padding(16.dp),
                                                verticalArrangement = Arrangement.spacedBy(3.dp),
                                            ) {
                                                Text(
                                                    "${fmtEngTime(note.timestampMs)} · ${resolveRoomDisplayName(note.roomId, world)}",
                                                    fontSize = 12.sp,
                                                    fontFamily = FontFamily.Monospace,
                                                    color = MiColors.TextMuted,
                                                )
                                                Text(note.summary, fontSize = 14.sp, color = MiColors.TextPrimary)
                                            }
                                        }
                                        if (notes.size > 4) {
                                            MiInsetDivider(startIndent = 16.dp)
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clickable { expandAllNotes = !expandAllNotes }
                                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                                horizontalArrangement = Arrangement.Center,
                                            ) {
                                                Text(
                                                    text = if (expandAllNotes) "收起笔记" else "展开其余 ${notes.size - 4} 条笔记",
                                                    fontSize = 13.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    color = MiColors.Brand,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        item(key = "mind_watches") {
                            val watches = if (activeWatchEpisodes.isNotEmpty()) {
                                activeWatchEpisodes
                            } else {
                                episodes.filter { it.state == EpisodeState.WATCHING }
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                MiSectionLabel(
                                    text = "进行中的看护",
                                    trailing = { Text("${watches.size} 项", fontSize = 12.sp, color = MiColors.TextMuted) },
                                )
                                MiGroupCard(shape = RoundedCornerShape(16.dp)) {
                                    if (watches.isEmpty()) {
                                        Text(
                                            text = "当前无挂起的看护或复查任务",
                                            fontSize = 14.sp,
                                            color = MiColors.TextSecondary,
                                            modifier = Modifier.padding(16.dp),
                                        )
                                    } else {
                                        watches.forEachIndexed { idx, w ->
                                            if (idx > 0) MiInsetDivider(startIndent = 16.dp)
                                            Column(
                                                modifier = Modifier.padding(16.dp),
                                                verticalArrangement = Arrangement.spacedBy(3.dp),
                                            ) {
                                                Text(
                                                    "${resolveRoomDisplayName(w.roomId, world)} · 复查 ${fmtEngTime(w.checkAfterMs)}",
                                                    fontSize = 12.sp,
                                                    fontFamily = FontFamily.Monospace,
                                                    color = MiColors.TextSecondary,
                                                )
                                                Text(w.auditSummary, fontSize = 14.sp, color = MiColors.TextPrimary)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    EngineeringInspectorTab.EYES -> {
                        item(key = "eyes_cameras") {
                            val cams = world?.topology?.cameras.orEmpty()
                            val allowKf = world?.egressPolicy?.canSendKeyframes == true
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                MiSectionLabel(
                                    text = "视觉机位",
                                    trailing = { Text("${cams.size} 台", fontSize = 12.sp, color = MiColors.TextMuted) },
                                )
                                MiGroupCard(shape = RoundedCornerShape(16.dp)) {
                                    Column(
                                        modifier = Modifier.padding(16.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        EngKeyValueRow("本地视觉", if (hardwareProfile?.mtmdVisionReady == true) "支持" else "未启用")
                                        EngKeyValueRow("云端看图", if (allowKf) "已允许" else "关闭（纯本地）")
                                    }
                                    cams.forEach { cam ->
                                        MiInsetDivider(startIndent = 16.dp)
                                        val liveHint = cameraStatusProvider?.invoke(cam.id)
                                        val trailingLabel = when {
                                            !cam.enabled -> "未启用"
                                            !liveHint.isNullOrBlank() -> liveHint
                                            else -> "已授权"
                                        }
                                        MiListRow(
                                            title = cam.name,
                                            subtitle = "${resolveRoomDisplayName(cam.primaryRoom, world)} · ${if (cam.audioMuted) "闭麦" else "拾音开"}",
                                            trailingText = trailingLabel,
                                            trailingTextColor = if (cam.enabled && liveHint == "画面正常") MiColors.Brand else MiColors.TextSecondary,
                                            showChevron = false,
                                        )
                                    }
                                    MiInsetDivider(startIndent = 16.dp)
                                    MiListRow(
                                        title = "摄像头与隐私设置",
                                        onClick = {
                                            onDismiss()
                                            onOpenCameraGovernance()
                                        },
                                    )
                                }
                            }
                        }

                        val evidenceRefs = episodes.flatMap { ep -> ep.evidenceFrameRefs.map { ep to it } }.take(6)
                        if (evidenceRefs.isNotEmpty()) {
                            item(key = "eyes_evidence") {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    MiSectionLabel(
                                        text = "摄像头画面证据",
                                        trailing = { Text("${evidenceRefs.size} 帧", fontSize = 12.sp, color = MiColors.TextMuted) },
                                    )
                                    MiGroupCard(shape = RoundedCornerShape(16.dp)) {
                                        Column(
                                            modifier = Modifier.padding(16.dp),
                                            verticalArrangement = Arrangement.spacedBy(12.dp),
                                        ) {
                                            evidenceRefs.forEach { (ep, ref) ->
                                                val bmp = remember(ref.cameraId, ref.frameId, previewRefreshEpoch) {
                                                    onLoadEvidenceFrame(ref.cameraId, ref.frameId)?.let { bytes ->
                                                        runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }.getOrNull()
                                                    }
                                                }
                                                if (bmp != null) {
                                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                                        Text(
                                                            "${fmtEngTime(ref.capturedAtMs)} · ${ref.cameraId} · ${ep.auditSummary.take(28)}",
                                                            fontSize = 12.sp,
                                                            color = MiColors.TextSecondary,
                                                        )
                                                        Image(
                                                            bitmap = bmp,
                                                            contentDescription = "摄像头画面证据",
                                                            contentScale = ContentScale.Crop,
                                                            modifier = Modifier
                                                                .fillMaxWidth()
                                                                .height(160.dp)
                                                                .clip(RoundedCornerShape(12.dp)),
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    EngineeringInspectorTab.EARS -> {
                        item(key = "ears_mic") {
                            val rooms = world?.topology?.rooms.orEmpty()
                            val boundRoomName = world?.topology?.roomName(hostMicRoomId) ?: hostMicRoomId
                            val boundRoomSpeakers = world?.rooms
                                ?.firstOrNull { it.roomId == hostMicRoomId }
                                ?.devices
                                ?.filter { it.category == com.miloco.core.domain.DeviceCategory.SPEAKER }
                                .orEmpty()
                            val boundRoomHasOnlineSpeaker = boundRoomSpeakers.any { it.online }
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                MiSectionLabel("手机临时环境耳（桌面房间监听）")
                                MiGroupCard(shape = RoundedCornerShape(16.dp)) {
                                    Column(
                                        modifier = Modifier.padding(16.dp),
                                        verticalArrangement = Arrangement.spacedBy(12.dp),
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                                Text("开启手机临时环境耳", fontSize = 16.sp, fontWeight = FontWeight.Medium, color = MiColors.TextPrimary)
                                                Text(
                                                    text = when {
                                                        perceptionPaused -> "感知休眠中，恢复感知后可用"
                                                        !hostMicEnabled -> "已关闭 · 家人聊天静默感知，叫管家或险情才走本房小爱音箱回应"
                                                        hostMicStatus.state == HostRuntime.HostMicRuntimeState.FAILED ->
                                                            "录音异常：${hostMicStatus.errorMessage ?: "无法初始化麦克风"}"
                                                        hostMicStatus.state == HostRuntime.HostMicRuntimeState.STARTING ->
                                                            "正在初始化「$boundRoomName」16 kHz 易失内存监听…"
                                                        else -> "「$boundRoomName」静默监听中 · 仅内存不落盘 · 必要时走本房音箱"
                                                    },
                                                    fontSize = 13.sp,
                                                    color = if (hostMicEnabled && hostMicStatus.state == HostRuntime.HostMicRuntimeState.FAILED) MiColors.Danger else MiColors.TextSecondary,
                                                )
                                            }
                                            MiSwitch(
                                                checked = hostMicEnabled && !perceptionPaused,
                                                enabled = !perceptionPaused,
                                                onCheckedChange = onToggleHostMic,
                                            )
                                        }

                                        if (rooms.isNotEmpty()) {
                                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                                Text(
                                                    text = "绑定监听房间（当前：$boundRoomName" +
                                                        if (boundRoomHasOnlineSpeaker) " · 本房小爱音箱在线）" else " · 提示：本房暂无在线音箱）",
                                                    fontSize = 12.sp,
                                                    color = if (boundRoomHasOnlineSpeaker) MiColors.TextSecondary else MiColors.Warn,
                                                )
                                                FlowRow(
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                                ) {
                                                    rooms.forEach { r ->
                                                        val selected = r.id == hostMicRoomId
                                                        val hasSpeaker = world?.rooms
                                                            ?.firstOrNull { it.roomId == r.id }
                                                            ?.devices
                                                            ?.any { it.category == com.miloco.core.domain.DeviceCategory.SPEAKER && it.online } == true
                                                        Surface(
                                                            shape = RoundedCornerShape(10.dp),
                                                            color = if (selected) MiColors.BrandSoft else MiColors.CardSoft,
                                                            modifier = Modifier
                                                                .clip(RoundedCornerShape(10.dp))
                                                                .clickable { onSelectHostMicRoom(r.id) },
                                                        ) {
                                                            Text(
                                                                text = if (hasSpeaker) "${r.name} · 音箱" else r.name,
                                                                fontSize = 12.sp,
                                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                                                color = if (selected) MiColors.Brand else MiColors.TextPrimary,
                                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }

                                        val listening = hostMicEnabled && !perceptionPaused &&
                                            hostMicStatus.state != HostRuntime.HostMicRuntimeState.FAILED
                                        val normProgress = (((liveMeter.dbfs + 72.0) / 72.0).toFloat()).coerceIn(0f, 1f)
                                        CleanBarMeter(
                                            fraction = if (listening) normProgress else 0f,
                                            barColor = if (liveMeter.mutedByEchoGuard) MiColors.TextMuted else MiColors.Brand,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            Text(
                                                text = if (listening) {
                                                    val stateText = when {
                                                        hostMicStatus.state == HostRuntime.HostMicRuntimeState.STARTING -> "启动中"
                                                        liveMeter.mutedByEchoGuard -> "回声保护静音"
                                                        liveMeter.active -> "检出声音"
                                                        else -> "静默监听"
                                                    }
                                                    "${"%.1f".format(liveMeter.dbfs)} dBFS · $stateText"
                                                } else if (hostMicEnabled && hostMicStatus.state == HostRuntime.HostMicRuntimeState.FAILED) {
                                                    "录音失败（请检查麦克风权限或系统占用）"
                                                } else {
                                                    "未采集（—）"
                                                },
                                                fontSize = 12.sp,
                                                fontFamily = FontFamily.Monospace,
                                                color = when {
                                                    hostMicEnabled && hostMicStatus.state == HostRuntime.HostMicRuntimeState.FAILED -> MiColors.Danger
                                                    listening -> MiColors.Brand
                                                    else -> MiColors.TextMuted
                                                },
                                            )
                                            Text(
                                                text = if (listening) {
                                                    "底噪 ${"%.0f".format(liveMeter.noiseFloorRms)} · 切段 ${liveMeter.segmentsEmitted}"
                                                } else {
                                                    "未开启监听"
                                                },
                                                fontSize = 12.sp,
                                                fontFamily = if (listening) FontFamily.Monospace else FontFamily.Default,
                                                color = MiColors.TextMuted,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        item(key = "ears_events") {
                            val audioEvents = recentEvents.filter { it.modality == Modality.AUDIO }
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                MiSectionLabel(
                                    text = "听觉事件流",
                                    trailing = { Text("${audioEvents.size} 条", fontSize = 12.sp, color = MiColors.TextMuted) },
                                )
                                MiGroupCard(shape = RoundedCornerShape(16.dp)) {
                                    if (audioEvents.isEmpty()) {
                                        Text(
                                            text = "暂无听觉切段记录",
                                            fontSize = 14.sp,
                                            color = MiColors.TextSecondary,
                                            modifier = Modifier.padding(16.dp),
                                        )
                                    } else {
                                        audioEvents.take(20).forEachIndexed { idx, ev ->
                                            if (idx > 0) MiInsetDivider(startIndent = 16.dp)
                                            EngEventRow(ev)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    EngineeringInspectorTab.NERVES -> {
                        item(key = "nerves_appliances") {
                            val apps = world?.appliances.orEmpty().sortedByDescending { it.updatedAtMs }
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                MiSectionLabel(
                                    text = "厨电与热源状态",
                                    trailing = { Text("${apps.size} 台", fontSize = 12.sp, color = MiColors.TextMuted) },
                                )
                                MiGroupCard(shape = RoundedCornerShape(16.dp)) {
                                    if (apps.isEmpty()) {
                                        Text(
                                            text = "暂无厨电或高温电器运行记录",
                                            fontSize = 14.sp,
                                            color = MiColors.TextSecondary,
                                            modifier = Modifier.padding(16.dp),
                                        )
                                    } else {
                                        apps.forEachIndexed { idx, st ->
                                            if (idx > 0) MiInsetDivider(startIndent = 16.dp)
                                            val phaseZh = when (st.phase) {
                                                AppliancePhase.IDLE -> "待机"
                                                AppliancePhase.RUNNING -> "运行中"
                                                AppliancePhase.JUST_FINISHED -> "刚结束"
                                            }
                                            val tempPart = st.temperatureC?.let { "腔温 ${"%.0f".format(it)}°C" }
                                                ?: if (st.powerW > 0.5) "${"%.0f".format(st.powerW)} W" else "—"
                                            val targetPart = st.targetTempC?.let { " / 目标 ${"%.0f".format(it)}°C" }.orEmpty()
                                            MiListRow(
                                                title = st.deviceName.ifBlank { st.deviceId },
                                                subtitle = "$tempPart$targetPart",
                                                trailingText = phaseZh,
                                                trailingTextColor = if (st.phase == AppliancePhase.RUNNING) MiColors.Brand else MiColors.TextSecondary,
                                                showChevron = false,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        item(key = "nerves_iot") {
                            val iotEvents = recentEvents.filter {
                                it.modality == Modality.IOT_STATE ||
                                    it.modality == Modality.IOT_TELEMETRY ||
                                    it.modality == Modality.HUMAN_OVERRIDE
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                MiSectionLabel(
                                    text = "设备状态增量",
                                    trailing = { Text("${iotEvents.size} 条", fontSize = 12.sp, color = MiColors.TextMuted) },
                                )
                                MiGroupCard(shape = RoundedCornerShape(16.dp)) {
                                    if (iotEvents.isEmpty()) {
                                        Text(
                                            text = "暂无设备增量事件",
                                            fontSize = 14.sp,
                                            color = MiColors.TextSecondary,
                                            modifier = Modifier.padding(16.dp),
                                        )
                                    } else {
                                        iotEvents.take(30).forEachIndexed { idx, ev ->
                                            if (idx > 0) MiInsetDivider(startIndent = 16.dp)
                                            EngEventRow(ev)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (snackbarHost != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 12.dp),
            ) {
                snackbarHost()
            }
        }
    }
}

@Composable
private fun EngKeyValueRow(
    label: String,
    value: String,
    mono: Boolean = false,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            fontSize = 14.sp,
            color = MiColors.TextSecondary,
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = value,
            fontSize = 14.sp,
            fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
            fontWeight = FontWeight.Medium,
            color = MiColors.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f),
        )
    }
}

private val MiotDeltaRegex = Regex("""^(?:米家设备状态更新\s+)?(.+?)\([^)]+\)\.([a-zA-Z0-9_]+):\s*(.+)$""")

private fun formatReadableEngEventSummary(raw: String): String {
    val m = MiotDeltaRegex.matchEntire(raw.trim()) ?: return raw
    val devName = m.groupValues[1].trim()
    val prop = m.groupValues[2].trim().lowercase()
    val rawVal = m.groupValues[3].trim().replace("->", "→")
    val (propZh, unit) = when (prop) {
        "temperature" -> "温度" to "°C"
        "humidity" -> "湿度" to "%"
        "pm25" -> "PM2.5" to " μg/m³"
        "co2" -> "CO₂" to " ppm"
        "tvoc" -> "TVOC" to ""
        "on" -> "开关" to ""
        "brightness" -> "亮度" to "%"
        "color_temp" -> "色温" to "K"
        "target_temp" -> "目标温度" to "°C"
        "volume" -> "音量" to ""
        "battery" -> "电量" to "%"
        else -> prop to ""
    }
    val valueWithUnit = if (unit.isNotEmpty() && !rawVal.endsWith(unit)) "$rawVal$unit" else rawVal
    return "$devName · $propZh $valueWithUnit"
}

@Composable
private fun EngEventRow(ev: PerceptEvent) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = fmtEngTime(ev.eventTimeMs),
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
            color = MiColors.TextMuted,
        )
        Text(
            text = formatReadableEngEventSummary(ev.summary),
            fontSize = 13.sp,
            lineHeight = 19.sp,
            color = MiColors.TextPrimary,
            modifier = Modifier.weight(1f),
        )
    }
}

/**
 * Clean flat rounded progress bar with zero M3 end-stop dots.
 */
@Composable
private fun CleanBarMeter(
    fraction: Float,
    barColor: Color,
    modifier: Modifier = Modifier,
) {
    val clamped = fraction.coerceIn(0f, 1f)
    val trackColor = if (LocalMiPalette.current.isDark) Color(0xFF333B37) else Color(0xFFDDE3E0)
    Box(
        modifier = modifier
            .height(6.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(trackColor),
    ) {
        if (clamped > 0.005f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(clamped)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(999.dp))
                    .background(barColor),
            )
        }
    }
}

@Composable
fun FastQaTraceCard(
    trace: DecisionTrace,
    roomDisplayName: String? = null,
) {
    val routeAlert = trace.route == DecisionRoute.HARD_SAFETY_FAST_TRACK ||
        trace.route == DecisionRoute.SEMANTIC_DANGER_VERIFY ||
        trace.route == DecisionRoute.SEMANTIC_DANGER_CHECK
    val isSilentRoute = trace.route == DecisionRoute.SILENT_NO_OP || trace.route == DecisionRoute.SILENT_MEMORIZE
    val vec = trace.vector
    val dangerHigh = vec.pDanger >= 0.50f
    val roomLabel = roomDisplayName?.takeIf { it.isNotBlank() } ?: trace.roomId ?: "全屋"
    val hasAuditPayload = !trace.recordedNote.isNullOrBlank() || !trace.verifierSummary.isNullOrBlank()
    var expanded by remember(trace.traceId) { mutableStateOf(routeAlert || dangerHigh || !isSilentRoute || hasAuditPayload) }

    val primarySummary = when (trace.route) {
        DecisionRoute.SILENT_MEMORIZE -> {
            val rec = trace.recordedNote?.takeIf { it.isNotBlank() }
            if (rec != null) "已静默记下：「$rec」" else "记忆概率 ${"%.2f".format(vec.pMemorize)} · 本轮未控制设备"
        }
        DecisionRoute.SILENT_NO_OP -> "无需响应 · 本轮未控制设备"
        DecisionRoute.HARD_SAFETY_FAST_TRACK -> "触发物理安全直通"
        DecisionRoute.SEMANTIC_DANGER_VERIFY, DecisionRoute.SEMANTIC_DANGER_CHECK ->
            trace.verifierSummary?.takeIf { it.isNotBlank() }
                ?: "风险概率 ${"%.2f".format(vec.pDanger)} · 进入核验"
        DecisionRoute.LOCAL_SHARED_KV -> "响应概率 ${"%.2f".format(vec.pNeedReact)} · 本机处理"
        else -> "上云概率 ${"%.2f".format(vec.pNeedCloud)} · 云端处理"
    }

    MiGroupCard(shape = RoundedCornerShape(16.dp)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = humanDecisionRouteLabel(trace.route),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (routeAlert || dangerHigh) MiColors.Danger else MiColors.Brand,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "${fmtEngTime(trace.timestampMs)} · $roomLabel",
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MiColors.TextMuted,
                    )
                    MiVectorIcon(
                        glyph = if (expanded) MiIconGlyph.CHEVRON_UP else MiIconGlyph.CHEVRON_DOWN,
                        tint = MiColors.TextMuted,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
            Text(
                text = primarySummary,
                fontSize = 13.sp,
                color = MiColors.TextPrimary,
            )
            if (trace.note.isNotBlank() && !expanded) {
                Text(
                    text = trace.note,
                    fontSize = 12.sp,
                    color = MiColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (expanded) {
                HorizontalDivider(thickness = 0.6.dp, color = MiColors.Hairline)
                Text(
                    text = trace.route.name,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = MiColors.TextMuted,
                )
                ProbMeterRow("需回应", vec.pNeedReact, isAlert = false)
                ProbMeterRow(if (dangerHigh) "危险度（超阈值）" else "危险度", vec.pDanger, isAlert = dangerHigh)
                ProbMeterRow("需记忆", vec.pMemorize, isAlert = false)
                ProbMeterRow("敏感操作", vec.pSensitive, isAlert = false)
                ProbMeterRow("需上云", vec.pNeedCloud, isAlert = false)
                vec.pNeedThink?.let { pThink ->
                    ProbMeterRow("深度思考", pThink, isAlert = false)
                }

                val hasInterruptEval = vec.pSleeping != null || vec.pOkToVoiceInterrupt != null
                val interruptStatus = when {
                    !hasInterruptEval -> "打扰评估：未评估"
                    vec.voiceInterruptAllowed -> "打扰评估：允许播报"
                    else -> "打扰评估：免打扰"
                }
                val actionStatus = if (isSilentRoute) "本轮未播报" else "已触发处理"
                val situationNote = buildList {
                    add(actionStatus)
                    add(interruptStatus)
                    vec.peopleCountLabel?.let { add("人数 $it") }
                    vec.pSleeping?.let { add(if (it >= 0.65f) "睡眠中" else "清醒") }
                    if (trace.visionPulledOnDemand) add("按需拉图")
                }.joinToString(" · ")
                Text(situationNote, fontSize = 12.sp, color = MiColors.TextSecondary)

                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "prefill ${trace.prefillMs} ms · FastQA ${trace.fastQaMs} ms · decode ${trace.decodeMs} ms",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MiColors.TextMuted,
                    )
                    if (trace.usedMtp) {
                        Text(
                            text = "MTP ${trace.mtpAccepted}/${trace.mtpDrafted}",
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = MiColors.TextMuted,
                        )
                    }
                }
                trace.recordedNote?.takeIf { it.isNotBlank() }?.let { rec ->
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MiColors.BrandSoft,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "静默记录原文：$rec",
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = MiColors.TextPrimary,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        )
                    }
                }
                trace.verifierSummary?.takeIf { it.isNotBlank() }?.let { vs ->
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MiColors.DangerSoft,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "安全复核详情：$vs",
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = MiColors.Danger,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        )
                    }
                }
                if (trace.note.isNotBlank()) {
                    Text(trace.note, fontSize = 12.sp, color = MiColors.TextSecondary)
                }
            }
        }
    }
}

@Composable
internal fun RawModelOutput(output: String) {
    var expanded by remember(output) { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxWidth()) {
        TextButton(onClick = { expanded = !expanded }) {
            Text("模型原始输出（Raw Output）", fontSize = 12.sp, color = MiColors.Brand)
            MiVectorIcon(
                glyph = if (expanded) MiIconGlyph.CHEVRON_UP else MiIconGlyph.CHEVRON_DOWN,
                tint = MiColors.Brand,
                modifier = Modifier.size(16.dp),
            )
        }
        if (expanded) {
            Surface(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(8.dp), color = MiColors.CardSoft) {
                SelectionContainer {
                    Text(
                        text = output.ifEmpty { "（空输出）" },
                        modifier = Modifier.padding(10.dp),
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MiColors.TextPrimary,
                    )
                }
            }
        }
    }
}

@Composable
private fun ProbMeterRow(
    label: String,
    value: Float,
    isAlert: Boolean,
) {
    val clamped = value.coerceIn(0f, 1f)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            color = if (isAlert) MiColors.Danger else MiColors.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(0.36f),
        )
        CleanBarMeter(
            fraction = clamped,
            barColor = if (isAlert) MiColors.Danger else MiColors.Brand,
            modifier = Modifier.weight(0.48f),
        )
        Text(
            text = "${"%.2f".format(clamped)}",
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
            color = if (isAlert) MiColors.Danger else MiColors.TextPrimary,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(0.16f),
        )
    }
}
