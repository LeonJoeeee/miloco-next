package com.miloco.app.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.miloco.app.HostRuntime
import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.EpisodeRecord
import com.miloco.core.domain.HandoverBriefing
import com.miloco.core.domain.LiveButlerProgress
import com.miloco.core.domain.TurnDecision
import com.miloco.core.storage.ChatEpisodePage
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

private val tracePrettyJson = Json {
    prettyPrint = true
    encodeDefaults = true
}

private val chatSlashCommands = listOf(
    listOf("/clear") to "新会话",
    listOf("/compact") to "压缩历史",
    listOf("/dreaming", "/整理记忆", "/做梦") to "整理记忆",
    listOf("/init") to "家庭建档",
)

fun friendlyModelDisplayLabel(rawModel: String?): String {
    val clean = rawModel?.trim().orEmpty()
    return when {
        clean.isEmpty() || clean == "none" -> "未知模型"
        clean == "scripted-offline-butler" -> "本地规则"
        clean.startsWith("local:") -> "本地 · ${clean.removePrefix("local:").removeSuffix(".gguf")}"
        clean.startsWith("isolated-local-llama-ipc") -> "本地模型"
        else -> clean
    }
}

/**
 * Gemini-inspired minimalist Butler chat canvas:
 * 1. Single-row 56dp top bar: "管家" (22sp SemiBold) on left, single 48dp Terminal icon on right;
 *    subtle hairline divider appears only while scrolled past top.
 * 2. Grouped turns: user pill + assistant prose live inside the same LazyColumn item (12dp intra-turn,
 *    24dp inter-turn), preserving clean visual pairing.
 * 3. Flat tonal pill composer with 48dp circular Brand ArrowUp send action — NO ambiguous continuous ambient mic button
 *    (ambient room listening is explicitly managed inside Engineering Workbench -> 音频 with persistent Switch state).
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun MiButlerChatScreen(
    chatPage: ChatEpisodePage,
    loadHistoryPage: suspend (offset: Int) -> ChatEpisodePage?,
    butlerThinking: Boolean,
    pendingUserMessage: String?,
    failedUserMessage: String? = null,
    onRetryFailedMessage: (() -> Unit)? = null,
    onEditFailedMessage: (() -> Unit)? = null,
    onDismissFailedMessage: (() -> Unit)? = null,
    draftInput: String,
    onDraftChange: (String) -> Unit,
    onSendMessage: (text: String, reasoningEffortOverride: String?) -> Unit,
    onOpenEngineeringSheet: (EngineeringInspectorTab) -> Unit,
    onOpenCameraSettings: () -> Unit = {},
    hostMicEnabled: Boolean = false,
    hostMicRoomId: String = "living_room",
    hostMicRoomName: String = "客厅",
    hostMicStatus: HostRuntime.HostMicStatus = HostRuntime.HostMicStatus(),
    perceptionPaused: Boolean = false,
    availableRoomsForEar: List<Triple<String, String, Boolean>> = emptyList(), // (roomId, roomName, hasOnlineSpeaker)
    onToggleHostMic: (Boolean) -> Unit = {},
    onSelectHostMicRoom: (String) -> Unit = {},
    engineeringMode: Boolean = false,
    onToggleEngineeringMode: (Boolean) -> Unit = {},
    liveProgress: LiveButlerProgress? = null,
    nowTickMs: Long = System.currentTimeMillis(),
    urgentAlertSlot: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    var showRoomEarSheet by remember { mutableStateOf(false) }
    val chatEpisodes = chatPage.episodes.asReversed()
    val boundaryId = chatPage.boundaryId
    var showHistory by remember(boundaryId) { mutableStateOf(false) }
    var history by remember(boundaryId) { mutableStateOf(emptyList<EpisodeRecord>()) }
    var historyLoading by remember(boundaryId) { mutableStateOf(false) }
    var historyLoadFailed by remember(boundaryId) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun loadOlderHistory() {
        if (historyLoading) return
        historyLoading = true
        historyLoadFailed = false
        scope.launch {
            try {
                val page = loadHistoryPage(history.size)
                if (page == null) historyLoadFailed = true
                else if (page.boundaryId == boundaryId) history = (history + page.episodes).distinctBy { it.episodeId }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                historyLoadFailed = true
            } finally {
                historyLoading = false
            }
        }
    }
    val playingAudioId by HostRuntime.playingAudioRefId.collectAsState()
    val listState = rememberLazyListState()
    var initialScrollDone by remember { mutableStateOf(false) }
    val showTopDivider by remember {
        derivedStateOf { listState.canScrollBackward }
    }

    // Smart scroll: scroll to the trailing bottom anchor on initial history load, when user sends a turn,
    // or when already following near the bottom so long replies always open at their end.
    // Wait until chat history or a live turn exists before marking initialScrollDone so the empty greeting
    // never prematurely locks the viewport at the oldest message before SQLite history arrives.
    LaunchedEffect(chatEpisodes.lastOrNull()?.episodeId, boundaryId, butlerThinking, failedUserMessage) {
        val hasContent = chatEpisodes.isNotEmpty() || butlerThinking || !failedUserMessage.isNullOrBlank()
        val totalItems = listState.layoutInfo.totalItemsCount
        if (hasContent && totalItems > 0) {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            val nearBottom = lastVisible >= totalItems - 3
            if (!initialScrollDone) {
                listState.scrollToItem(totalItems - 1)
                initialScrollDone = true
            } else if (butlerThinking || failedUserMessage != null || nearBottom) {
                listState.animateScrollToItem(totalItems - 1)
            }
        }
    }

    val canvasSurface = if (LocalMiPalette.current.isDark) MiColors.CanvasBg else MiColors.CardWhite

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(canvasSurface),
    ) {
        // 1. Minimal 56dp Top Bar with Dual Mode switch ("普通 ⇄ 工程") + Room Ear status pill + Workbench icon
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .padding(start = 18.dp, end = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "管家",
                    fontSize = 21.sp,
                    lineHeight = 26.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MiColors.TextPrimary,
                )
                // Persistent Dual Mode Switch: 普通模式 ⇄ 工程模式
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MiColors.CardSoft,
                ) {
                    Row(
                        modifier = Modifier.padding(2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = if (!engineeringMode) MiColors.CardWhite else androidx.compose.ui.graphics.Color.Transparent,
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .clickable { onToggleEngineeringMode(false) },
                        ) {
                            Text(
                                text = "普通",
                                fontSize = 12.sp,
                                fontWeight = if (!engineeringMode) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (!engineeringMode) MiColors.TextPrimary else MiColors.TextMuted,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = if (engineeringMode) MiColors.BrandSoft else androidx.compose.ui.graphics.Color.Transparent,
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .clickable { onToggleEngineeringMode(true) },
                        ) {
                            Text(
                                text = "工程",
                                fontSize = 12.sp,
                                fontWeight = if (engineeringMode) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (engineeringMode) MiColors.Brand else MiColors.TextMuted,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                // Prominent 1-tap Temporary Room Ear ("临时环境耳") Pill
                val earDotColor = when {
                    perceptionPaused -> MiColors.TextMuted
                    !hostMicEnabled -> MiColors.TextMuted
                    hostMicStatus.state == HostRuntime.HostMicRuntimeState.FAILED -> MiColors.Danger
                    hostMicStatus.state == HostRuntime.HostMicRuntimeState.STARTING -> MiColors.Warn
                    else -> MiColors.Brand
                }
                val earLabel = when {
                    perceptionPaused -> "休眠"
                    !hostMicEnabled -> "环境耳"
                    hostMicStatus.state == HostRuntime.HostMicRuntimeState.FAILED -> "收音异常"
                    else -> "耳·${hostMicRoomName.take(4)}"
                }
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (hostMicEnabled && !perceptionPaused) MiColors.BrandSoft else MiColors.CardSoft,
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .clickable { showRoomEarSheet = true },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(earDotColor),
                        )
                        Text(
                            text = earLabel,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (hostMicEnabled && !perceptionPaused) MiColors.Brand else MiColors.TextSecondary,
                            maxLines = 1,
                        )
                    }
                }
                MiIconActionButton(
                    glyph = MiIconGlyph.TERMINAL,
                    contentDescription = "打开工程台",
                    tint = MiColors.TextPrimary,
                    badgeDotColor = if (hostMicEnabled) MiColors.Brand else null,
                    onClick = { onOpenEngineeringSheet(EngineeringInspectorTab.TRACES) },
                )
            }
        }
        if (showRoomEarSheet) {
            ModalBottomSheet(
                onDismissRequest = { showRoomEarSheet = false },
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                containerColor = MiColors.CardWhite,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp)
                        .padding(bottom = 28.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(
                                text = "手机临时环境耳",
                                fontSize = 18.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MiColors.TextPrimary,
                            )
                            Text(
                                text = when {
                                    perceptionPaused -> "当前处于感知休眠，恢复感知后可开启监听"
                                    !hostMicEnabled -> "未开启 · 开启后把手机放桌面，作为管家的临时房间耳朵"
                                    hostMicStatus.state == HostRuntime.HostMicRuntimeState.FAILED ->
                                        "录音失败：${hostMicStatus.errorMessage ?: "请检查麦克风权限"}"
                                    hostMicStatus.state == HostRuntime.HostMicRuntimeState.STARTING ->
                                        "正在启动「$hostMicRoomName」环境监听…"
                                    else -> "正在「$hostMicRoomName」静默监听 · 仅内存不落盘"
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

                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MiColors.CardSoft,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "工作方式：平时家人聊天时管家保持静默、只做背景理解和静默记忆，不会随意插嘴；只有明确叫管家、追问或出现安全险情时，才通过当前房间的在线小爱音箱回应。",
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = MiColors.TextSecondary,
                            modifier = Modifier.padding(12.dp),
                        )
                    }

                    if (availableRoomsForEar.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = "这部手机现在放在哪个房间？",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = MiColors.TextPrimary,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                availableRoomsForEar.forEach { (rId, rName, hasSpeaker) ->
                                    val selected = rId == hostMicRoomId
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = if (selected) MiColors.BrandSoft else MiColors.CardSoft,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(12.dp))
                                            .clickable { onSelectHostMicRoom(rId) },
                                    ) {
                                        Text(
                                            text = if (hasSpeaker) "$rName · 音箱在线" else rName,
                                            fontSize = 13.sp,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (selected) MiColors.Brand else MiColors.TextPrimary,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(
                            onClick = {
                                showRoomEarSheet = false
                                onOpenEngineeringSheet(EngineeringInspectorTab.EARS)
                            },
                        ) {
                            Text("查看实时音量与听觉流", color = MiColors.Brand, fontSize = 13.sp)
                        }
                    }
                }
            }
        }
        if (showTopDivider) {
            HorizontalDivider(thickness = 0.6.dp, color = MiColors.Hairline)
        }

        // Optional inline urgent alert (only visible when real approval or config error exists)
        urgentAlertSlot?.invoke()

        // 2. Spacious Reading Canvas (12dp intra-turn pairing, 24dp inter-turn separation)
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            if (chatPage.historyCount > 0) {
                item(key = "audit_toggle") {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        TextButton(onClick = {
                            showHistory = !showHistory
                            if (showHistory && history.isEmpty()) loadOlderHistory()
                        }) {
                            Text(if (showHistory) "收起历史审计记录" else "查看清空前的历史审计记录 (${chatPage.historyCount} 条)")
                        }
                    }
                }
            }
            if (showHistory) {
                if (history.size < chatPage.historyCount) {
                    item(key = "audit_older") {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            TextButton(onClick = ::loadOlderHistory, enabled = !historyLoading) {
                                Text(when {
                                    historyLoading -> "正在读取历史记录…"
                                    historyLoadFailed -> "读取失败，点此重试"
                                    else -> "查看更多历史记录"
                                })
                            }
                        }
                    }
                }
                items(history.asReversed(), key = { "turn_${it.episodeId}" }) { ep ->
                    ChatEpisodeTurn(ep, playingAudioId, nowTickMs, perceptionPaused, engineeringMode, onOpenCameraSettings)
                }
            }
            if (boundaryId != null) {
                item(key = "clear_$boundaryId") {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Surface(shape = RoundedCornerShape(999.dp), color = MiColors.CardSoft) {
                            Text("已开启全新会话", Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                                fontSize = 12.sp, color = MiColors.TextSecondary)
                        }
                    }
                }
            }
            if (boundaryId == null && chatEpisodes.isEmpty() && !butlerThinking) {
                item(key = "empty_greeting") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 48.dp, bottom = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(24.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = "你好，有什么可以帮你？",
                                fontSize = 26.sp,
                                lineHeight = 34.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MiColors.TextPrimary,
                            )
                            Text(
                                text = "查房间状态、控家、设提醒，直接说就好。",
                                fontSize = 15.sp,
                                lineHeight = 22.sp,
                                color = MiColors.TextSecondary,
                            )
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(
                                "各房间现在温湿度怎么样？",
                                "现在家里哪些灯是开着的？",
                                "晚上 11 点后别自动开卧室灯",
                            ).forEach { prompt ->
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = MiColors.CardSoft,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(16.dp))
                                        .clickable { onSendMessage(prompt, null) },
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 16.dp, vertical = 14.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = prompt,
                                            fontSize = 15.sp,
                                            lineHeight = 22.sp,
                                            color = MiColors.TextPrimary,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        MiVectorIcon(
                                            glyph = MiIconGlyph.CHEVRON_RIGHT,
                                            tint = MiColors.TextMuted,
                                            modifier = Modifier.size(16.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            items(chatEpisodes, key = { "turn_${it.episodeId}" }) { ep ->
                ChatEpisodeTurn(ep, playingAudioId, nowTickMs, perceptionPaused, engineeringMode, onOpenCameraSettings)
            }

            if (butlerThinking) {
                item(key = "pending_turn") {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        pendingUserMessage?.takeIf { it.isNotBlank() }?.let { pendingText ->
                            UserChatPill(text = pendingText)
                        }
                        LiveButlerThinkingRow(
                            liveProgress = liveProgress,
                            nowTickMs = nowTickMs,
                        )
                    }
                }
            }

            if (!butlerThinking && !failedUserMessage.isNullOrBlank()) {
                item(key = "failed_turn") {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        UserChatPill(text = failedUserMessage)
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MiColors.DangerSoft,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "未收到完整回复，消息已保留（若涉及控家请先确认设备状态）",
                                    fontSize = 13.sp,
                                    color = MiColors.Danger,
                                    modifier = Modifier.weight(1f),
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    if (onEditFailedMessage != null) {
                                        TextButton(onClick = onEditFailedMessage) {
                                            Text("编辑后重发", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = MiColors.Brand)
                                        }
                                    }
                                    if (onDismissFailedMessage != null) {
                                        TextButton(onClick = onDismissFailedMessage) {
                                            Text("清除", fontSize = 13.sp, color = MiColors.TextSecondary)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item(key = "chat_bottom_anchor") {
                Spacer(modifier = Modifier.height(1.dp))
            }
        }

        // 3. Flat Tonal Floating Pill Composer (28dp radius, 48dp Send target, inline slash command picker)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!butlerThinking && draftInput.trimStart().startsWith("/")) {
                val query = draftInput.trim().lowercase()
                val slashOptions = chatSlashCommands.mapNotNull { (commands, description) ->
                    commands.firstOrNull { it.startsWith(query) }?.let { it to description }
                }
                if (slashOptions.isNotEmpty()) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        slashOptions.forEach { (cmd, title) ->
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = MiColors.CardSoft,
                                border = androidx.compose.foundation.BorderStroke(0.8.dp, MiColors.Hairline),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(16.dp))
                                    .clickable {
                                        onDraftChange("")
                                        onSendMessage(cmd, null)
                                    },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = cmd,
                                        fontSize = 13.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MiColors.Brand,
                                    )
                                    Text(
                                        text = title,
                                        fontSize = 12.sp,
                                        color = MiColors.TextSecondary,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            val composerBg = MiColors.CardSoft
            val canSend = !butlerThinking && draftInput.isNotBlank()
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = composerBg,
                shadowElevation = 0.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 56.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 18.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = 48.dp)
                            .padding(vertical = 12.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (draftInput.isEmpty()) {
                            Text(
                                text = "向管家发消息",
                                fontSize = 16.sp,
                                lineHeight = 24.sp,
                                maxLines = 1,
                                color = MiColors.TextMuted,
                            )
                        }
                        BasicTextField(
                            value = draftInput,
                            onValueChange = onDraftChange,
                            textStyle = TextStyle(
                                fontSize = 16.sp,
                                lineHeight = 24.sp,
                                color = MiColors.TextPrimary,
                            ),
                            cursorBrush = SolidColor(MiColors.Brand),
                            maxLines = 4,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(
                                onSend = {
                                    if (canSend) onSendMessage(draftInput, null)
                                },
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics { contentDescription = "向管家发消息" },
                        )
                    }

                    // 48x48dp accessible touch target around 38dp circular upward Send button
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .clickable(enabled = canSend, role = Role.Button) {
                                onSendMessage(draftInput, null)
                            }
                            .semantics { contentDescription = "发送消息" },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(if (canSend) MiColors.Brand else MiColors.Hairline),
                            contentAlignment = Alignment.Center,
                        ) {
                            MiVectorIcon(
                                glyph = MiIconGlyph.ARROW_UP,
                                tint = if (canSend) MiColors.OnBrand else MiColors.TextMuted,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InlineEngineeringContextCard(episode: EpisodeRecord) {
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    var expanded by remember(episode.episodeId) { mutableStateOf(false) }
    var activeSection by remember(episode.episodeId) { mutableStateOf<String?>(null) }
    var copiedFeedback by remember(episode.episodeId) { mutableStateOf(false) }
    val cb = episode.contextBreakdown
    val cachePct = if (episode.usage.promptTokens > 0) {
        (episode.usage.cachedPromptTokens * 100) / episode.usage.promptTokens
    } else 0
    val thinkLabel = when {
        cb != null -> if (cb.thinkingEnabled) "think=${cb.reasoningEffort}" else "think=off"
        !episode.reasoningEffortUsed.isNullOrBlank() -> "effort=${episode.reasoningEffortUsed}"
        else -> "auto"
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MiColors.CardSoft,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "工程透视 · ${friendlyModelDisplayLabel(episode.modelUsed)} · $thinkLabel",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MiColors.Brand,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "in=${episode.usage.promptTokens} (KV命中 $cachePct%) · out=${episode.usage.completionTokens} · ${episode.stepsUsed}步 · ${episode.latencyMs ?: 0}ms",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MiColors.TextSecondary,
                    )
                }
                MiVectorIcon(
                    glyph = if (expanded) MiIconGlyph.CHEVRON_UP else MiIconGlyph.CHEVRON_DOWN,
                    tint = MiColors.TextMuted,
                    modifier = Modifier.size(16.dp),
                )
            }

            if (expanded) {
                HorizontalDivider(thickness = 0.6.dp, color = MiColors.Hairline)

                // System-1 Decision Trace (if any)
                episode.decisionTrace?.let { tr ->
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MiColors.CardWhite,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = "System-1 Decisions · ${tr.route.name} · prefill=${tr.prefillMs}ms · FastQA=${tr.fastQaMs}ms",
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Medium,
                                color = MiColors.Brand,
                            )
                            val thinkSegment = tr.vector.pNeedThink?.let { " · p_think=${"%.2f".format(it)}" }.orEmpty()
                            Text(
                                text = "p_react=${"%.2f".format(tr.vector.pNeedReact)} · p_danger=${"%.2f".format(tr.vector.pDanger)} · p_mem=${"%.2f".format(tr.vector.pMemorize)} · p_cloud=${"%.2f".format(tr.vector.pNeedCloud)}$thinkSegment",
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = MiColors.TextSecondary,
                            )
                            tr.recordedNote?.takeIf { it.isNotBlank() }?.let { note ->
                                Text("静默记忆原文：$note", fontSize = 12.sp, color = MiColors.TextPrimary)
                            }
                            tr.verifierSummary?.takeIf { it.isNotBlank() }?.let { vs ->
                                Text("安全核验详情：$vs", fontSize = 12.sp, color = MiColors.Danger)
                            }
                            if (tr.note.isNotBlank()) {
                                Text(tr.note, fontSize = 11.sp, color = MiColors.TextMuted)
                            }
                        }
                    }
                }

                // Structured Context Breakdown Sections
                if (cb != null) {
                    val sections = listOf(
                        "sys" to ("1. System Prompt & 房屋图谱 (${cb.systemPrompt.length}字)" to cb.systemPrompt),
                        "tools" to ("2. 挂载 Tools (${cb.toolDeclarations.size}个)" to cb.toolDeclarations.joinToString(", ")),
                        "mem" to ("3. 家庭档案 / 家规 / 记忆 / 情景认知" to cb.householdAndMemoryBlock.ifBlank { "（空）" }),
                        "hist" to ("4. 历史会话与 KV 边界 (${cb.historyTurnCount}轮 · hash=${cb.kvPrefixHash})" to cb.historyPreview.ifBlank { "（无历史轮次）" }),
                        "delta" to ("5. 本轮实时快照与输入增量 (${cb.inputChannel} / ${cb.callerRole})" to cb.currentTurnDelta),
                        "media" to ("6. 实际送入媒体清单 (${cb.attachedMediaRefs.size})" to if (cb.attachedMediaRefs.isEmpty()) "（纯文本，无图片/音频）" else cb.attachedMediaRefs.joinToString("\n")),
                    )
                    sections.forEach { (key, titleAndBody) ->
                        val (title, bodyText) = titleAndBody
                        val open = activeSection == key
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MiColors.CardWhite,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { activeSection = if (open) null else key },
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = title,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = MiColors.TextPrimary,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        text = if (open) "收起" else "展开",
                                        fontSize = 11.sp,
                                        color = MiColors.Brand,
                                    )
                                }
                                if (open) {
                                    Text(
                                        text = bodyText,
                                        fontSize = 11.sp,
                                        lineHeight = 16.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = MiColors.TextSecondary,
                                    )
                                }
                            }
                        }
                    }
                } else if (!episode.turnContextPreview.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MiColors.CardWhite,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "本轮上下文预览：\n${episode.turnContextPreview}",
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            fontFamily = FontFamily.Monospace,
                            color = MiColors.TextSecondary,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }

                // System-2 Per-step Reasoning & Tool Calls
                if (episode.stepTraces.isNotEmpty()) {
                    episode.stepTraces.forEach { st ->
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MiColors.CardWhite,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = "Step ${st.stepIndex} · ${st.llmLatencyMs}ms · ${st.finishReason} · in=${st.promptTokens}(cache=${st.cachedPromptTokens}) out=${st.completionTokens}",
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Medium,
                                    color = MiColors.TextPrimary,
                                )
                                st.reasoningContent?.takeIf { it.isNotBlank() }?.let { thought ->
                                    Text(
                                        text = "思考链：$thought",
                                        fontSize = 11.sp,
                                        lineHeight = 16.sp,
                                        color = MiColors.TextSecondary,
                                    )
                                }
                                st.toolCalls.forEach { tc ->
                                    Text(
                                        text = "${if (tc.succeeded) "OK" else "ERR"} ${tc.toolName}(${tc.argumentsJson.take(180)}) -> ${tc.resultText.take(220)} [${tc.durationMs}ms]",
                                        fontSize = 11.sp,
                                        lineHeight = 15.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = if (tc.succeeded) MiColors.Brand else MiColors.Danger,
                                    )
                                }
                                st.rawModelOutput?.let { RawModelOutput(it) }
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(
                        onClick = {
                            val fullJson = runCatching {
                                tracePrettyJson.encodeToString(EpisodeRecord.serializer(), episode)
                            }.getOrElse { episode.toString() }
                            clipboard.setText(AnnotatedString(fullJson))
                            copiedFeedback = true
                        },
                    ) {
                        Text(
                            text = if (copiedFeedback) "已复制完整 Context JSON" else "复制本轮完整 Context JSON",
                            fontSize = 12.sp,
                            color = MiColors.Brand,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatEpisodeTurn(
    episode: EpisodeRecord,
    playingAudioId: String?,
    nowMs: Long,
    perceptionPaused: Boolean,
    engineeringMode: Boolean,
    onOpenCameraSettings: () -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        val audioId = episode.audioRefId
        if (audioId == null) {
            episode.userPrompt?.takeIf { it.isNotBlank() }?.let { UserChatPill(text = it) }
        } else {
            val available = remember(audioId, nowMs, perceptionPaused, playingAudioId) {
                !perceptionPaused && HostRuntime.hasSessionAudio(audioId)
            }
            val playing = playingAudioId == audioId
            UserChatPill(
                text = episode.audioTranscriptHint ?: if (episode.contextBreakdown?.inputChannel == ButlerInputChannel.AMBIENT_AUDIO.name) {
                    ""
                } else episode.userPrompt.orEmpty(),
                audioLabel = when {
                    !available -> "语音已过期"
                    playing -> "⏹ 播放中..."
                    else -> String.format(Locale.ROOT, "▶ 现场语音 %.1fs", episode.audioDurationMs / 1_000.0)
                },
                audioAvailable = available,
                onAudioClick = {
                    if (playing) HostRuntime.stopSessionAudioPlayback() else HostRuntime.playSessionAudio(audioId, episode.audioDurationMs)
                },
            )
        }
        ButlerProseReply(episode = episode, onOpenCameraSettings = onOpenCameraSettings)
        if (engineeringMode) InlineEngineeringContextCard(episode = episode)
    }
}

@Composable
private fun UserChatPill(
    text: String,
    audioLabel: String? = null,
    audioAvailable: Boolean = false,
    onAudioClick: () -> Unit = {},
) {
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val maxBubbleWidth = maxWidth * 0.80f
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            Surface(
                shape = RoundedCornerShape(20.dp, 20.dp, 6.dp, 20.dp),
                color = MiColors.CardSoft,
                modifier = Modifier.widthIn(max = maxBubbleWidth),
            ) {
                Column(
                    modifier = Modifier
                        .then(if (audioLabel != null) Modifier.clickable(enabled = audioAvailable, role = Role.Button, onClick = onAudioClick) else Modifier)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (audioLabel != null) {
                        Text(
                            text = audioLabel,
                            fontSize = 16.sp,
                            color = if (audioAvailable) MiColors.TextPrimary else MiColors.TextMuted,
                        )
                    }
                    if (text.isNotBlank()) {
                        Text(text = text, fontSize = 16.sp, lineHeight = 24.sp, color = MiColors.TextPrimary)
                    }
                }
            }
        }
    }
}

private val markdownHeadingRegex = Regex("^#{1,6}\\s+(.+)$")
private val markdownBulletRegex = Regex("^(\\s*)[*-]\\s+(.+)$")

internal fun renderButlerMarkdown(raw: String): AnnotatedString = buildAnnotatedString {
    val lines = raw.lines()
    lines.forEachIndexed { lineIdx, rawLine ->
        if (lineIdx > 0) append('\n')
        val headingMatch = markdownHeadingRegex.matchEntire(rawLine.trim())
        if (headingMatch != null) {
            withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                appendButlerInlineMarkdown(headingMatch.groupValues[1].trim())
            }
            return@forEachIndexed
        }
        val bulletMatch = markdownBulletRegex.matchEntire(rawLine)
        if (bulletMatch != null) {
            val indent = bulletMatch.groupValues[1]
            val bullet = if (indent.length >= 2) "  ◦ " else "• "
            append(bullet)
            appendButlerInlineMarkdown(bulletMatch.groupValues[2].trim())
            return@forEachIndexed
        }
        appendButlerInlineMarkdown(rawLine)
    }
}

private fun AnnotatedString.Builder.appendButlerInlineMarkdown(line: String) {
    var i = 0
    val n = line.length
    while (i < n) {
        if (i + 1 < n && line[i] == '*' && line[i + 1] == '*') {
            val close = line.indexOf("**", i + 2)
            if (close > i + 2) {
                withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                    append(line.substring(i + 2, close))
                }
                i = close + 2
                continue
            }
        }
        if (line[i] == '`') {
            val close = line.indexOf('`', i + 1)
            if (close > i + 1) {
                withStyle(SpanStyle(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium)) {
                    append(line.substring(i + 1, close))
                }
                i = close + 1
                continue
            }
        }
        append(line[i])
        i += 1
    }
}

@Composable
private fun ButlerProseReply(
    episode: EpisodeRecord,
    onOpenCameraSettings: () -> Unit,
) {
    val displayReply = remember(episode.auditSummary) {
        episode.auditSummary
            .replace(Regex("^\\[(NO_OP|ACTED|WATCHING|ESCALATED|AWAITING_APPROVAL)\\]\\s*"), "")
            .trim()
    }
    val formattedReply = remember(displayReply) { renderButlerMarkdown(displayReply) }
    val (queuedApprovals, executedActions) = remember(episode.actionsTaken) {
        episode.actionsTaken.partition { it.startsWith("QUEUED_APPROVAL:") }
    }
    val hasFailedCameraTool = remember(episode.stepTraces, displayReply) {
        val toolFailed = episode.stepTraces.any { st ->
            st.toolCalls.any { tc ->
                tc.toolName.contains("camera", ignoreCase = true) ||
                    tc.toolName.contains("frame", ignoreCase = true) ||
                    tc.toolName.contains("snapshot", ignoreCase = true)
            }
        }
        val mentionsNoFrame = displayReply.contains("摄像头") &&
            (displayReply.contains("看不到") || displayReply.contains("无法查看") || displayReply.contains("快照地址") || displayReply.contains("画面流"))
        toolFailed && episode.evidenceFrameRefs.isEmpty() || mentionsNoFrame
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = formattedReply,
            fontSize = 16.sp,
            lineHeight = 24.sp,
            color = MiColors.TextPrimary,
        )

        if (executedActions.isNotEmpty()) {
            Text(
                text = "已执行：${executedActions.joinToString("、")}",
                fontSize = 13.sp,
                lineHeight = 19.sp,
                color = MiColors.Brand,
            )
        }

        if (queuedApprovals.isNotEmpty()) {
            val clean = queuedApprovals.joinToString("、") { it.removePrefix("QUEUED_APPROVAL:") }
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MiColors.WarnSoft,
            ) {
                Text(
                    text = "等待安全审批：$clean",
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = MiColors.Warn,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }

        if (episode.decision == TurnDecision.WATCHING && !episode.goal.isNullOrBlank()) {
            Text(
                text = "已设盯守：${episode.goal}",
                fontSize = 13.sp,
                lineHeight = 19.sp,
                color = MiColors.TextSecondary,
            )
        }

        if (hasFailedCameraTool) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MiColors.CardSoft,
                modifier = Modifier
                    .defaultMinSize(minHeight = 40.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(onClick = onOpenCameraSettings),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MiVectorIcon(
                        glyph = MiIconGlyph.EYE,
                        tint = MiColors.TextPrimary,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = "查看摄像头与隐私",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = MiColors.TextPrimary,
                    )
                }
            }
        }
    }
}

@Composable
private fun LiveButlerThinkingRow(
    liveProgress: LiveButlerProgress?,
    nowTickMs: Long,
) {
    val elapsedSec = liveProgress?.let {
        ((nowTickMs - it.startedAtMs).coerceAtLeast(0L) / 1000.0)
    }
    val label = liveProgress?.phaseLabel ?: "正在思考…"
    val secSuffix = elapsedSec?.takeIf { it >= 1.0 }?.let { " · ${"%.0f".format(it)}s" }.orEmpty()
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(MiColors.Brand),
        )
        Text(
            text = "$label$secSuffix",
            fontSize = 15.sp,
            lineHeight = 22.sp,
            color = MiColors.TextSecondary,
        )
    }
}

private sealed class ActivityTimelineItem {
    data class Single(val episode: EpisodeRecord) : ActivityTimelineItem()
    data class SilentGroup(val id: String, val episodes: List<EpisodeRecord>) : ActivityTimelineItem()
}

/**
 * Date-grouped Activity Log timeline (hosted cleanly under Smart -> 活动记录):
 * - Clean underline filter bar (全部记录 / 已执行 / 安全与审批 / 持续关注);
 * - Groups consecutive silent NO_OP patrols in the same room into a collapsible single line
 *   while NEVER collapsing ACTED / ESCALATED / AWAITING_APPROVAL / WATCHING events;
 * - Tapping any event opens a focused detail ModalBottomSheet with evidence frames, "纠偏反馈",
 *   "复制摘要", and "复制技术记录 (JSON)".
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MiActivityLogView(
    episodes: List<EpisodeRecord>,
    handoverBriefing: HandoverBriefing?,
    onLoadEvidenceFrame: (cameraId: String, frameId: String) -> ByteArray?,
    onIsEvidenceFrameEvicted: (cameraId: String, frameId: String) -> Boolean,
    onSubmitCorrectionFeedback: (episode: EpisodeRecord, correctionRule: String, alsoShareDiagPack: Boolean) -> Unit,
    onCopyTraceJson: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var patrolTypeFilter by remember { mutableStateOf("ALL") }
    var inspectingEpisode by remember { mutableStateOf<EpisodeRecord?>(null) }
    var feedbackEpisode by remember { mutableStateOf<EpisodeRecord?>(null) }
    var expandedGroupIds by remember { mutableStateOf<Set<String>>(emptySet()) }

    val zone = remember { ZoneId.systemDefault() }
    val todayDate = remember { LocalDate.now(zone) }
    val timeFmt = remember { DateTimeFormatter.ofPattern("HH:mm") }
    val dateFmt = remember { DateTimeFormatter.ofPattern("MM月dd日") }

    val patrolEpisodes = remember(episodes, patrolTypeFilter) {
        episodes.filter { ep ->
            if (!ep.userPrompt.isNullOrBlank() || ep.audioRefId != null) return@filter false
            when (patrolTypeFilter) {
                "ACTED" -> ep.decision == TurnDecision.ACTED
                "SAFETY" -> ep.decision == TurnDecision.ESCALATED || ep.decision == TurnDecision.AWAITING_APPROVAL
                "WATCH" -> ep.decision == TurnDecision.WATCHING
                else -> true
            }
        }.sortedByDescending { it.updatedAtMs }
    }

    // Group by calendar date, collapsing ALL consecutive NO_OP no-action checks on the same date into one
    // calm expandable summary so real actions, alerts, approvals & watches stand out immediately!
    val groupedByDate = remember(patrolEpisodes) {
        val byDay = linkedMapOf<LocalDate, MutableList<EpisodeRecord>>()
        patrolEpisodes.forEach { ep ->
            val d = Instant.ofEpochMilli(ep.updatedAtMs).atZone(zone).toLocalDate()
            byDay.getOrPut(d) { mutableListOf() }.add(ep)
        }
        byDay.map { (day, list) ->
            val items = mutableListOf<ActivityTimelineItem>()
            var i = 0
            while (i < list.size) {
                val cur = list[i]
                if (cur.decision == TurnDecision.NO_OP && cur.actionsTaken.isEmpty() && cur.evidenceFrameRefs.isEmpty()) {
                    val batch = mutableListOf(cur)
                    var j = i + 1
                    while (j < list.size) {
                        val nxt = list[j]
                        if (nxt.decision == TurnDecision.NO_OP &&
                            nxt.actionsTaken.isEmpty() &&
                            nxt.evidenceFrameRefs.isEmpty()
                        ) {
                            batch.add(nxt)
                            j++
                        } else {
                            break
                        }
                    }
                    if (batch.size >= 2) {
                        items.add(ActivityTimelineItem.SilentGroup("grp_${cur.episodeId}", batch))
                    } else {
                        items.add(ActivityTimelineItem.Single(cur))
                    }
                    i = j
                } else {
                    items.add(ActivityTimelineItem.Single(cur))
                    i++
                }
            }
            day to items
        }
    }

    // Event detail ModalBottomSheet
    inspectingEpisode?.let { ep ->
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val fullTime = remember(ep.updatedAtMs) {
            DateTimeFormatter.ofPattern("MM-dd HH:mm").format(Instant.ofEpochMilli(ep.updatedAtMs).atZone(zone))
        }
        val (queuedApprovals, executedActions) = remember(ep.actionsTaken) {
            ep.actionsTaken.partition { it.startsWith("QUEUED_APPROVAL:") }
        }
        ModalBottomSheet(
            onDismissRequest = { inspectingEpisode = null },
            sheetState = sheetState,
            containerColor = MiColors.CardWhite,
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = activityDecisionLabel(ep.decision),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MiColors.TextPrimary,
                    )
                    Text(
                        text = fullTime,
                        fontSize = 13.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MiColors.TextMuted,
                    )
                }
                Text(
                    text = ep.auditSummary.replace(Regex("^\\[[A-Z_]+]\\s*"), "").trim(),
                    fontSize = 15.sp,
                    lineHeight = 22.sp,
                    color = MiColors.TextPrimary,
                )

                if (executedActions.isNotEmpty()) {
                    Text("已执行：${executedActions.joinToString("、")}", fontSize = 13.sp, color = MiColors.Brand)
                }
                if (queuedApprovals.isNotEmpty()) {
                    Text(
                        "待审批：${queuedApprovals.joinToString("、") { it.removePrefix("QUEUED_APPROVAL:") }}",
                        fontSize = 13.sp,
                        color = MiColors.Warn,
                    )
                }

                if (ep.evidenceFrameRefs.isNotEmpty()) {
                    ep.evidenceFrameRefs.forEach { ref ->
                        val bytes = remember(ref.cameraId, ref.frameId) { onLoadEvidenceFrame(ref.cameraId, ref.frameId) }
                        val bmp = remember(bytes) {
                            bytes?.let { runCatching { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }.getOrNull() }
                        }
                        if (bmp != null) {
                            Image(
                                bitmap = bmp,
                                contentDescription = "摄像头画面",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(16f / 9f)
                                    .clip(RoundedCornerShape(12.dp)),
                            )
                        } else {
                            val evicted = onIsEvidenceFrameEvicted(ref.cameraId, ref.frameId)
                            Text(
                                text = if (evicted) "画面已自动清理" else "本地暂无缓存画面",
                                fontSize = 13.sp,
                                color = MiColors.TextMuted,
                            )
                        }
                    }
                } else {
                    Text("本次记录未附带摄像头画面", fontSize = 12.sp, color = MiColors.TextMuted)
                }

                HorizontalDivider(thickness = 0.6.dp, color = MiColors.Hairline)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            onCopyTraceJson(ep.auditSummary.replace(Regex("^\\[[A-Z_]+]\\s*"), "").trim())
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f),
                    ) { Text("复制摘要", fontSize = 13.sp, color = MiColors.TextPrimary) }
                    Button(
                        onClick = {
                            val target = ep
                            inspectingEpisode = null
                            feedbackEpisode = target
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f),
                    ) { Text("以后应该怎么处理", fontSize = 13.sp) }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    TextButton(
                        onClick = {
                            val raw = runCatching {
                                tracePrettyJson.encodeToString(EpisodeRecord.serializer(), ep)
                            }.getOrDefault(ep.toString())
                            onCopyTraceJson(raw)
                        },
                    ) { Text("复制技术记录 (JSON)", fontSize = 12.sp, color = MiColors.TextSecondary) }
                }
            }
        }
    }

    feedbackEpisode?.let { targetEp ->
        var lessonText by remember(targetEp.episodeId) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { feedbackEpisode = null },
            containerColor = MiColors.CardWhite,
            shape = RoundedCornerShape(24.dp),
            title = { Text("反馈与纠偏", fontWeight = FontWeight.SemiBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        targetEp.auditSummary,
                        fontSize = 13.sp,
                        color = MiColors.TextSecondary,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    OutlinedTextField(
                        value = lessonText,
                        onValueChange = { lessonText = it },
                        label = { Text("以后应该怎么处理") },
                        placeholder = { Text("如：书房 23 点后别自动关灯", fontSize = 13.sp) },
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        enabled = lessonText.isNotBlank(),
                        onClick = {
                            onSubmitCorrectionFeedback(targetEp, lessonText.trim(), true)
                            feedbackEpisode = null
                        },
                    ) { Text("记住并导出诊断", fontSize = 12.sp) }
                    Button(
                        enabled = lessonText.isNotBlank(),
                        colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                        onClick = {
                            onSubmitCorrectionFeedback(targetEp, lessonText.trim(), false)
                            feedbackEpisode = null
                        },
                    ) { Text("记住", fontSize = 13.sp) }
                }
            },
            dismissButton = {
                TextButton(onClick = { feedbackEpisode = null }) { Text("取消") }
            },
        )
    }

    val filterItems = listOf(
        "ALL" to "全部",
        "ACTED" to "已执行",
        "SAFETY" to "安全与审批",
        "WATCH" to "关注中",
    )
    val selectedIdx = filterItems.indexOfFirst { it.first == patrolTypeFilter }.coerceAtLeast(0)

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item(key = "activity_filters") {
            MiUnderlineTabRow(
                labels = filterItems.map { it.second },
                selectedIndex = selectedIdx,
                onSelect = { idx -> patrolTypeFilter = filterItems[idx].first },
                scrollable = true,
            )
        }

        handoverBriefing?.let { brief ->
            val body = listOf(brief.unclosedStatesSummary, brief.timelineHighlights)
                .filter { it.isNotBlank() }
                .joinToString("\n")
            if (body.isNotBlank()) {
                item(key = "handover_brief") {
                    MiGroupCard {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text("看家简报", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = MiColors.TextPrimary)
                            Text(body, fontSize = 13.sp, lineHeight = 20.sp, color = MiColors.TextSecondary)
                        }
                    }
                }
            }
        }

        if (groupedByDate.isEmpty()) {
            item(key = "empty_patrol") {
                MiGroupCard {
                    Text(
                        text = "当前筛选下暂无自主活动记录",
                        fontSize = 14.sp,
                        color = MiColors.TextSecondary,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        } else {
            groupedByDate.forEach { (day, timelineItems) ->
                val dayHeading = when (day) {
                    todayDate -> "今天"
                    todayDate.minusDays(1) -> "昨天"
                    else -> day.format(dateFmt)
                }
                item(key = "day_$day") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        MiSectionLabel(dayHeading)
                        MiGroupCard {
                            timelineItems.forEachIndexed { idx, entry ->
                                if (idx > 0) MiInsetDivider(startIndent = 16.dp)
                                when (entry) {
                                    is ActivityTimelineItem.Single -> {
                                        ActivityTimelineRow(
                                            ep = entry.episode,
                                            timeLabel = Instant.ofEpochMilli(entry.episode.updatedAtMs).atZone(zone).format(timeFmt),
                                            onClick = { inspectingEpisode = entry.episode },
                                        )
                                    }
                                    is ActivityTimelineItem.SilentGroup -> {
                                        val expanded = entry.id in expandedGroupIds
                                        val newest = entry.episodes.first()
                                        val oldest = entry.episodes.last()
                                        val tNewest = Instant.ofEpochMilli(newest.updatedAtMs).atZone(zone).format(timeFmt)
                                        val tOldest = Instant.ofEpochMilli(oldest.updatedAtMs).atZone(zone).format(timeFmt)
                                        val rangeStr = if (tOldest == tNewest) tNewest else "$tOldest–$tNewest"
                                        MiListRow(
                                            title = "${entry.episodes.size} 次检查，未操作设备",
                                            subtitle = "$rangeStr · 点击展开逐条记录",
                                            trailingContent = {
                                                MiVectorIcon(
                                                    glyph = if (expanded) MiIconGlyph.CHEVRON_UP else MiIconGlyph.CHEVRON_DOWN,
                                                    tint = MiColors.TextMuted,
                                                    modifier = Modifier.size(16.dp),
                                                )
                                            },
                                            onClick = {
                                                expandedGroupIds = if (expanded) {
                                                    expandedGroupIds - entry.id
                                                } else {
                                                    expandedGroupIds + entry.id
                                                }
                                            },
                                        )
                                        if (expanded) {
                                            entry.episodes.forEach { child ->
                                                MiInsetDivider(startIndent = 28.dp)
                                                ActivityTimelineRow(
                                                    ep = child,
                                                    timeLabel = Instant.ofEpochMilli(child.updatedAtMs).atZone(zone).format(timeFmt),
                                                    onClick = { inspectingEpisode = child },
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
        }
    }
}

private fun activityDecisionLabel(decision: TurnDecision): String = when (decision) {
    TurnDecision.IGNORED -> "已静默忽略"
    TurnDecision.ACTED -> "已执行"
    TurnDecision.WATCHING -> "关注中"
    TurnDecision.ESCALATED -> "安全提醒"
    TurnDecision.AWAITING_APPROVAL -> "等待审批"
    TurnDecision.NO_OP -> "未操作设备"
}

@Composable
private fun ActivityTimelineRow(
    ep: EpisodeRecord,
    timeLabel: String,
    onClick: () -> Unit,
) {
    val cleanSummary = remember(ep.auditSummary) {
        val raw = ep.auditSummary.replace(Regex("^\\[[A-Z_]+]\\s*"), "").trim()
        // Keep headline focused on the primary event clause so rows stay crisp and scannable
        raw.substringBefore("。").takeIf { it.isNotBlank() } ?: raw
    }
    val outcomeColor = when (ep.decision) {
        TurnDecision.ACTED -> MiColors.Brand
        TurnDecision.ESCALATED -> MiColors.Danger
        TurnDecision.AWAITING_APPROVAL -> MiColors.Warn
        else -> MiColors.TextSecondary
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = timeLabel,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
            color = MiColors.TextMuted,
            modifier = Modifier.padding(top = 3.dp),
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = cleanSummary,
                fontSize = 15.sp,
                lineHeight = 21.sp,
                fontWeight = FontWeight.Medium,
                color = MiColors.TextPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (ep.decision != TurnDecision.NO_OP || ep.evidenceFrameRefs.isNotEmpty()) {
                val meta = buildList {
                    add(activityDecisionLabel(ep.decision))
                    if (ep.evidenceFrameRefs.isNotEmpty()) add("含画面")
                }.joinToString(" · ")
                Text(
                    text = meta,
                    fontSize = 12.sp,
                    color = outcomeColor,
                )
            }
        }
        MiVectorIcon(
            glyph = MiIconGlyph.CHEVRON_RIGHT,
            tint = MiColors.TextMuted,
            modifier = Modifier
                .padding(top = 3.dp)
                .size(16.dp),
        )
    }
}
