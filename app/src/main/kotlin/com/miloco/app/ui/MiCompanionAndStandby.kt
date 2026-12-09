package com.miloco.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.miloco.app.DiscoveredLanHost
import com.miloco.app.HostRuntime
import com.miloco.app.update.OtaCheckResult
import com.miloco.app.update.OtaDownloadProgress
import androidx.compose.material3.LinearProgressIndicator
import com.miloco.core.domain.CommandOutcome
import com.miloco.core.domain.DeviceInfo
import com.miloco.core.domain.FusedContextPacket
import com.miloco.core.domain.HomeScene
import com.miloco.core.domain.HouseMode
import com.miloco.core.domain.OverviewStatus
import com.miloco.core.domain.PendingApproval
import com.miloco.core.domain.WorldSummaryView
import com.miloco.core.server.MilocoPinnedCompanionClient
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive

/**
 * Pure-Black `#000000` OLED ambient desk-clock standby screen with pixel-shift burn-in protection.
 */
@Composable
fun MiPureBlackOledStandbyScreen(
    nowMs: Long,
    overview: OverviewStatus?,
    lastWake: FusedContextPacket?,
    onApproveClick: (PendingApproval) -> Unit,
    onExitStandby: () -> Unit,
) {
    val zone = remember { ZoneId.systemDefault() }
    val timeText = remember(nowMs / 1_000L) {
        DateTimeFormatter.ofPattern("HH:mm").format(Instant.ofEpochMilli(nowMs).atZone(zone))
    }
    val dateText = remember(nowMs / 60_000L) {
        DateTimeFormatter.ofPattern("M月d日 EEEE").format(Instant.ofEpochMilli(nowMs).atZone(zone))
    }
    // Gentle 1-minute pixel drift to prevent OLED burn-in on Redmi K90 Pro Max / AMOLED screens
    val driftIndex = ((nowMs / 60_000L) % 6L).toInt()
    val shiftX = when (driftIndex) { 0 -> -8; 1 -> 0; 2 -> 8; 3 -> 6; 4 -> 0; else -> -6 }
    val shiftY = when (driftIndex) { 0 -> -6; 1 -> -8; 2 -> -4; 3 -> 6; 4 -> 8; else -> 4 }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MiColors.OledBlack)
            .padding(28.dp),
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .offset { IntOffset(shiftX, shiftY) },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = timeText,
                fontSize = 84.sp,
                fontWeight = FontWeight.Light,
                color = Color(0xFFE5E7EB),
                letterSpacing = (-2).sp,
            )
            Text(
                text = dateText,
                fontSize = 16.sp,
                color = Color(0xFF9CA3AF),
            )
            Spacer(modifier = Modifier.height(8.dp))
            val modeZh = when (overview?.houseMode) {
                HouseMode.HOME -> "在家守护中"
                HouseMode.AWAY -> "离家布防中"
                HouseMode.SLEEP -> "睡眠轻扰模式"
                HouseMode.GUEST -> "访客模式"
                HouseMode.VACATION -> "长假离家守护"
                null -> "管家连接中"
            }
            Text(
                text = "${overview?.homeName ?: "米家管家"} · $modeZh",
                fontSize = 14.sp,
                color = MiColors.MiGreen,
                fontWeight = FontWeight.Medium,
            )
            if (lastWake != null) {
                val recentLine = lastWake.timeline.lastOrNull()?.text
                    ?: lastWake.renderedPromptPreview.lineSequence().firstOrNull().orEmpty()
                if (recentLine.isNotBlank()) {
                    Text(
                        text = "最近动态：${recentLine.take(64)}",
                        fontSize = 12.sp,
                        color = Color(0xFF6B7280),
                    )
                }
            }

            val pending = overview?.pendingApprovals.orEmpty()
            if (pending.isNotEmpty()) {
                Spacer(modifier = Modifier.height(10.dp))
                pending.forEach { appr ->
                    Button(
                        onClick = { onApproveClick(appr) },
                        colors = ButtonDefaults.buttonColors(containerColor = MiColors.MiRed),
                        shape = RoundedCornerShape(16.dp),
                    ) {
                        Text("待安全审批：${appr.deviceName}", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        TextButton(
            onClick = onExitStandby,
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            Text("轻触返回米家主屏", color = Color(0xFF6B7280), fontSize = 13.sp)
        }
    }
}

/**
 * Optional zero-background Companion Client mode (Mi Home classic warm-light styling)
 * for users who later pair a second phone to a dedicated home host.
 */
@Composable
fun MiCompanionClientScreen(
    isTabletHardware: Boolean,
    isActivityInForeground: Boolean,
    pendingDeepLinkPairUri: String?,
    onConsumeDeepLinkPairUri: () -> Unit,
    discoveredHosts: List<DiscoveredLanHost>,
    companionClient: MilocoPinnedCompanionClient?,
    modifier: Modifier = Modifier,
    onToast: (String) -> Unit,
    onSignApprovalWithBiometric: (
        (
            client: MilocoPinnedCompanionClient,
            approvalToken: String,
            title: String,
            subtitle: String,
            onSigned: (String) -> Unit,
            onError: (String) -> Unit,
        ) -> Unit
    )?,
    onSwitchBackToStandaloneHost: () -> Unit,
    otaCheckResult: OtaCheckResult? = null,
    otaChecking: Boolean = false,
    otaDownloadProgress: OtaDownloadProgress? = null,
    onManualOtaCheck: () -> Unit = {},
    onTriggerOtaInstall: (OtaCheckResult) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    var qrUriInput by remember { mutableStateOf("") }
    var hostUrlInput by remember { mutableStateOf("") }
    var certFpInput by remember { mutableStateOf("") }
    var pairingIdInput by remember { mutableStateOf("") }
    var sixDigitInput by remember { mutableStateOf("") }
    var secretInput by remember { mutableStateOf("") }
    var deviceNameInput by remember { mutableStateOf(if (isTabletHardware) "家人平板" else "我的手机") }
    var showQrCameraScanner by remember { mutableStateOf(false) }

    var remoteOverview by remember { mutableStateOf<OverviewStatus?>(null) }
    var remoteWorld by remember { mutableStateOf<WorldSummaryView?>(null) }
    var remoteScenes by remember { mutableStateOf<List<HomeScene>>(emptyList()) }
    val dreaming = remember(companionClient) { DreamingCardState(scope) }
    var triggeringRemoteSceneId by remember { mutableStateOf<String?>(null) }
    var lastSeenRemoteSeq by remember { mutableStateOf<Long?>(null) }
    var companionAskInput by remember { mutableStateOf("") }
    var fallbackPinApproval by remember { mutableStateOf<PendingApproval?>(null) }
    var fallbackPinText by remember { mutableStateOf("") }
    var activeCompanionDevice by remember { mutableStateOf<Pair<DeviceInfo, String>?>(null) }

    fun applyScannedOrPastedQrUri(raw: String) {
        qrUriInput = raw
        runCatching { MilocoPinnedCompanionClient.parsePairingQrUri(raw) }.onSuccess { parsed ->
            pairingIdInput = parsed.pairingId
            sixDigitInput = parsed.sixDigitCode
            secretInput = parsed.pairingSecret
            certFpInput = parsed.certFp
            val hostFromQr = parsed.hostBaseUrl
            if (!hostFromQr.isNullOrBlank()) {
                hostUrlInput = hostFromQr
            } else if (hostUrlInput.isBlank() && discoveredHosts.isNotEmpty()) {
                discoveredHosts.firstOrNull { it.certFp.equals(parsed.certFp, ignoreCase = true) }?.let {
                    hostUrlInput = it.httpsBaseUrl
                }
            }
            onToast("已识别主机配对二维码，点击「安全配对接入」即可连接")
        }
    }

    LaunchedEffect(pendingDeepLinkPairUri) {
        val uri = pendingDeepLinkPairUri ?: return@LaunchedEffect
        applyScannedOrPastedQrUri(uri)
        onConsumeDeepLinkPairUri()
    }

    if (showQrCameraScanner) {
        CompanionQrScannerDialog(
            onQrScanned = { scanned ->
                showQrCameraScanner = false
                applyScannedOrPastedQrUri(scanned)
            },
            onDismiss = { showQrCameraScanner = false },
        )
    }

    suspend fun refreshRemote() {
        val c = companionClient ?: return
        runCatching {
            val ov = c.fetchOverview()
            remoteOverview = ov
            lastSeenRemoteSeq = ov.latestIngestSeq
            remoteWorld = c.fetchWorld()
            remoteScenes = runCatching { c.fetchScenes() }.getOrDefault(emptyList())
        }.onFailure { e -> onToast("连接家庭主机异常：${e.message}") }
    }

    LaunchedEffect(companionClient, isActivityInForeground) {
        val c = companionClient ?: run {
            remoteOverview = null
            remoteWorld = null
            lastSeenRemoteSeq = null
            return@LaunchedEffect
        }
        if (!isActivityInForeground) return@LaunchedEffect
        val catchupFromSeq = lastSeenRemoteSeq
        refreshRemote()
        val ws = c.connectLiveWebSocket(
            sinceSeq = catchupFromSeq ?: remoteOverview?.latestIngestSeq,
            onWsEvent = { scope.launch { refreshRemote() } },
        )
        try {
            while (isActivityInForeground) {
                delay(15_000L)
                refreshRemote()
            }
        } finally {
            runCatching { ws.close() }
        }
    }

    if (activeCompanionDevice != null && companionClient != null) {
        val (staleDev, rName) = activeCompanionDevice!!
        val dev = remoteWorld?.rooms?.flatMap { it.devices }?.firstOrNull { it.id == staleDev.id } ?: staleDev
        MiDeviceControlDialog(
            device = dev,
            roomName = rName,
            onDismiss = { activeCompanionDevice = null },
            onSendCommand = { prop, v ->
                val jsonVal = when (v) {
                    is Boolean -> JsonPrimitive(v)
                    is Number -> JsonPrimitive(v)
                    else -> JsonPrimitive(v.toString())
                }
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    val result = runCatching { companionClient.executeDeviceCommand(dev.id, prop, jsonVal) }
                    result.fold(
                        onSuccess = { outcome ->
                            refreshRemote()
                            when (outcome) {
                                is CommandOutcome.Executed -> onToast("已远程调节 ${dev.name}")
                                is CommandOutcome.QueuedForApproval -> onToast("高危操作已进入审批，请点击上方指纹核身放行")
                            }
                            null
                        },
                        onFailure = { err ->
                            val msg = err.message ?: "远程控制失败"
                            onToast(msg)
                            msg
                        },
                    )
                }
            },
        )
    }

    if (fallbackPinApproval != null && companionClient != null) {
        val pending = fallbackPinApproval!!
        AlertDialog(
            onDismissRequest = { fallbackPinApproval = null; fallbackPinText = "" },
            containerColor = MiColors.CardWhite,
            shape = RoundedCornerShape(24.dp),
            title = { Text("输入安全审批码放行", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "待批准操作：${pending.deviceName}（${pending.property} → ${pending.targetValue}）",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MiColors.TextPrimary,
                    )
                    OutlinedTextField(
                        value = fallbackPinText,
                        onValueChange = { fallbackPinText = it },
                        label = { Text("成年安全审批码") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                    )
                }
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MiColors.MiGreen),
                    onClick = {
                        scope.launch {
                            runCatching {
                                companionClient.confirmPendingApproval(
                                    approvalToken = pending.token,
                                    biometricSignatureBase64 = null,
                                    adultPin = fallbackPinText.trim(),
                                )
                            }.onSuccess {
                                fallbackPinApproval = null
                                fallbackPinText = ""
                                refreshRemote()
                                onToast("已远程批准并执行：${pending.deviceName}")
                            }.onFailure { onToast(it.message ?: "审批失败") }
                        }
                    },
                ) { Text("确认放行") }
            },
            dismissButton = {
                TextButton(onClick = { fallbackPinApproval = null; fallbackPinText = "" }) { Text("取消") }
            },
        )
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(MiColors.CanvasBg)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (otaCheckResult?.updateAvailable == true || otaDownloadProgress != null) {
            item {
                Card(
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MiColors.MiGreenSoft),
                    border = BorderStroke(1.dp, MiColors.MiGreen),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val prog = otaDownloadProgress
                        if (prog != null) {
                            Text(
                                text = "正在下载 Miloco 更新：${prog.stageLabel}",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                color = MiColors.MiGreen,
                            )
                            LinearProgressIndicator(
                                progress = { prog.fraction },
                                modifier = Modifier.fillMaxWidth(),
                                color = MiColors.MiGreen,
                            )
                        } else if (otaCheckResult != null) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = "发现新版本 v${otaCheckResult.manifest.versionName}",
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = MiColors.MiGreen,
                                    )
                                    Text(
                                        text = otaCheckResult.manifest.changelog.ifBlank { "副机端同样支持局域网一键自更新" },
                                        fontSize = 12.sp,
                                        color = MiColors.TextSecondary,
                                    )
                                }
                                Button(
                                    onClick = { onTriggerOtaInstall(otaCheckResult) },
                                    colors = ButtonDefaults.buttonColors(containerColor = MiColors.MiGreen),
                                    shape = RoundedCornerShape(14.dp),
                                ) { Text("立即更新", fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
                            }
                        }
                    }
                }
            }
        }
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(enabled = !otaChecking, onClick = onManualOtaCheck) {
                    Text(
                        text = if (otaChecking) "正在检查 App 更新..." else "检查本地 App 更新",
                        fontSize = 12.sp,
                        color = MiColors.HyperBlue,
                    )
                }
            }
        }
        if (companionClient == null) {
            item {
                Card(
                    shape = RoundedCornerShape(22.dp),
                    colors = CardDefaults.cardColors(containerColor = MiColors.CardWhite),
                    border = BorderStroke(0.8.dp, MiColors.Hairline),
                ) {
                    Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("连接家中的看家主机", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = MiColors.TextPrimary)
                        Text("当前为随身副机模式（零后台耗电），扫码即可安全连接家里的主机。", fontSize = 12.sp, color = MiColors.TextSecondary)

                        if (discoveredHosts.isNotEmpty()) {
                            Text("已发现局域网主机（点击自动填入）：", fontSize = 12.sp, color = MiColors.MiGreen, fontWeight = FontWeight.Medium)
                            discoveredHosts.forEach { h ->
                                OutlinedButton(
                                    onClick = {
                                        hostUrlInput = h.httpsBaseUrl
                                        certFpInput = h.certFp
                                    },
                                    shape = RoundedCornerShape(14.dp),
                                ) { Text("${h.serviceName} · ${h.httpsBaseUrl}", fontSize = 12.sp) }
                            }
                        }

                        Button(
                            onClick = { showQrCameraScanner = true },
                            colors = ButtonDefaults.buttonColors(containerColor = MiColors.MiOrange),
                            shape = RoundedCornerShape(14.dp),
                        ) { Text("扫码配对家庭主机", fontWeight = FontWeight.SemiBold) }

                        OutlinedTextField(
                            value = qrUriInput,
                            onValueChange = ::applyScannedOrPastedQrUri,
                            label = { Text("或粘贴配对串 miloco://pair?...", fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = hostUrlInput,
                            onValueChange = { hostUrlInput = it },
                            label = { Text("主机地址", fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = certFpInput,
                            onValueChange = { certFpInput = it },
                            label = { Text("证书指纹 cert_fp", fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = pairingIdInput,
                                onValueChange = { pairingIdInput = it },
                                label = { Text("配对 ID", fontSize = 12.sp) },
                                modifier = Modifier.weight(1f),
                                singleLine = true,
                            )
                            OutlinedTextField(
                                value = sixDigitInput,
                                onValueChange = { sixDigitInput = it },
                                label = { Text("6 位核验码", fontSize = 12.sp) },
                                modifier = Modifier.weight(1f),
                                singleLine = true,
                            )
                        }
                        OutlinedTextField(
                            value = secretInput,
                            onValueChange = { secretInput = it },
                            label = { Text("一次性握手密钥", fontSize = 12.sp) },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = deviceNameInput,
                            onValueChange = { deviceNameInput = it },
                            label = { Text("本机备注名", fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                colors = ButtonDefaults.buttonColors(containerColor = MiColors.MiGreen),
                                shape = RoundedCornerShape(14.dp),
                                onClick = {
                                    scope.launch {
                                        runCatching {
                                            HostRuntime.pairAndSaveCompanion(
                                                hostBaseUrl = hostUrlInput,
                                                expectedCertFp = certFpInput,
                                                pairingId = pairingIdInput,
                                                sixDigitCode = sixDigitInput,
                                                pairingSecret = secretInput,
                                                deviceName = deviceNameInput,
                                            )
                                        }.onSuccess { onToast("已安全配对并接入家庭主机") }
                                            .onFailure { onToast(it.message ?: "配对失败") }
                                    }
                                },
                            ) { Text("安全配对接入") }
                            OutlinedButton(onClick = onSwitchBackToStandaloneHost, shape = RoundedCornerShape(14.dp)) {
                                Text("切回本机一体机")
                            }
                        }
                    }
                }
            }
        } else {
            item {
                Card(
                    shape = RoundedCornerShape(22.dp),
                    colors = CardDefaults.cardColors(containerColor = MiColors.CardWhite),
                    border = BorderStroke(0.8.dp, MiColors.Hairline),
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            "已连接 · ${remoteOverview?.homeName ?: companionClient.credentials.hostBaseUrl}",
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold,
                            color = MiColors.TextPrimary,
                        )
                        Text(
                            "随身副机模式 · 身份 ${companionClient.credentials.memberId} · 锁屏零后台耗电",
                            fontSize = 12.sp,
                            color = MiColors.TextSecondary,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { scope.launch { refreshRemote() } }, shape = RoundedCornerShape(12.dp)) {
                                Text("刷新")
                            }
                            OutlinedButton(
                                onClick = {
                                    HostRuntime.clearSavedCompanion()
                                    onToast("已解除副机配对")
                                },
                                shape = RoundedCornerShape(12.dp),
                            ) { Text("解绑", color = MiColors.MiRed) }
                            OutlinedButton(onClick = onSwitchBackToStandaloneHost, shape = RoundedCornerShape(12.dp)) {
                                Text("切回本机一体机")
                            }
                        }
                    }
                }
            }

            if (companionClient.credentials.role.canApproveIrreversible) {
                item(key = "dreaming_report") {
                    MiDreamingReportCard(
                        state = dreaming,
                        role = companionClient.credentials.role,
                        foreground = isActivityInForeground,
                        loadReport = companionClient::fetchDreamingReport,
                        runDreaming = companionClient::runDreaming,
                        resolveSuggestion = companionClient::resolveDreamingSuggestion,
                        onToast = onToast,
                    )
                }
            }

            if (remoteScenes.isNotEmpty() && companionClient.credentials.role.canApproveIrreversible) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "一键执行场景 (${remoteScenes.size})",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MiColors.TextSecondary,
                        )
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(remoteScenes, key = { it.sceneId }) { sc ->
                                val busy = triggeringRemoteSceneId == sc.sceneId
                                OutlinedButton(
                                    enabled = !busy,
                                    shape = RoundedCornerShape(14.dp),
                                    onClick = {
                                        scope.launch {
                                            triggeringRemoteSceneId = sc.sceneId
                                            runCatching { companionClient.triggerScene(sc.sceneId) }
                                                .onSuccess {
                                                    refreshRemote()
                                                    onToast("已远程执行场景「${sc.name}」")
                                                }
                                                .onFailure { onToast(it.message ?: "场景执行失败") }
                                            triggeringRemoteSceneId = null
                                        }
                                    },
                                ) {
                                    Text(if (busy) "执行中..." else "⚡ ${sc.name}", fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            }

            val pending = remoteOverview?.pendingApprovals.orEmpty()
            if (pending.isNotEmpty()) {
                item {
                    Card(
                        shape = RoundedCornerShape(22.dp),
                        colors = CardDefaults.cardColors(containerColor = MiColors.MiRedSoft),
                        border = BorderStroke(1.dp, MiColors.MiRed.copy(alpha = 0.35f)),
                    ) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("待您核身批准的高危操作 (${pending.size})", fontWeight = FontWeight.Bold, color = MiColors.MiRed)
                            pending.forEach { appr ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        "${appr.deviceName} · ${appr.property} → ${appr.targetValue}",
                                        fontSize = 13.sp,
                                        color = MiColors.TextPrimary,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Button(
                                        colors = ButtonDefaults.buttonColors(containerColor = MiColors.MiRed),
                                        shape = RoundedCornerShape(12.dp),
                                        onClick = {
                                            val bioSigner = onSignApprovalWithBiometric
                                            if (bioSigner == null) {
                                                fallbackPinApproval = appr
                                                return@Button
                                            }
                                            bioSigner(
                                                companionClient,
                                                appr.token,
                                                "指纹/面容核身批准",
                                                "${appr.deviceName}（${appr.property} → ${appr.targetValue}）",
                                                { sigB64 ->
                                                    scope.launch {
                                                        runCatching {
                                                            companionClient.confirmPendingApproval(
                                                                approvalToken = appr.token,
                                                                biometricSignatureBase64 = sigB64,
                                                            )
                                                        }.onSuccess {
                                                            refreshRemote()
                                                            onToast("已指纹核身放行：${appr.deviceName}")
                                                        }.onFailure { onToast(it.message ?: "放行失败") }
                                                    }
                                                },
                                                { err ->
                                                    onToast(err)
                                                    fallbackPinApproval = appr
                                                },
                                            )
                                        },
                                    ) { Text("指纹放行", fontSize = 12.sp) }
                                }
                            }
                        }
                    }
                }
            }

            item {
                Card(
                    shape = RoundedCornerShape(22.dp),
                    colors = CardDefaults.cardColors(containerColor = MiColors.CardWhite),
                    border = BorderStroke(0.8.dp, MiColors.Hairline),
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("远程吩咐家庭管家", fontWeight = FontWeight.SemiBold, color = MiColors.TextPrimary)
                        OutlinedTextField(
                            value = companionAskInput,
                            onValueChange = { companionAskInput = it },
                            label = { Text("例如：我快到家了先把客厅空调打开", fontSize = 12.sp) },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                        )
                        Button(
                            colors = ButtonDefaults.buttonColors(containerColor = MiColors.MiGreen),
                            shape = RoundedCornerShape(14.dp),
                            onClick = {
                                val q = companionAskInput.trim()
                                if (q.isEmpty()) return@Button
                                scope.launch {
                                    runCatching { companionClient.askButler(q) }
                                        .onSuccess { ep ->
                                            companionAskInput = ""
                                            refreshRemote()
                                            onToast("管家：${ep.auditSummary}")
                                        }
                                        .onFailure { onToast(it.message ?: "请求失败") }
                                }
                            },
                        ) { Text("发送指令") }
                    }
                }
            }

            val rooms = remoteWorld?.rooms.orEmpty()
            items(rooms, key = { it.roomId }) { room ->
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(room.roomName, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = MiColors.TextPrimary)
                    room.devices.chunked(2).forEach { pair ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            pair.forEach { dev ->
                                MiHomeDeviceTile(
                                    device = dev,
                                    roomName = room.roomName,
                                    modifier = Modifier.weight(1f),
                                    onQuickPowerToggle = {
                                        scope.launch {
                                            runCatching { companionClient.executeDeviceCommand(dev.id, "on", JsonPrimitive(!dev.isPoweredOn())) }
                                                .onSuccess { outcome ->
                                                    refreshRemote()
                                                    when (outcome) {
                                                        is CommandOutcome.Executed -> onToast("已操作 ${dev.name}")
                                                        is CommandOutcome.QueuedForApproval -> onToast("请点击上方指纹核身放行")
                                                    }
                                                }
                                                .onFailure { onToast(it.message ?: "控制失败") }
                                        }
                                    },
                                    onOpenDetail = {
                                        activeCompanionDevice = dev to room.roomName
                                    },
                                )
                            }
                            if (pair.size == 1) Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}
