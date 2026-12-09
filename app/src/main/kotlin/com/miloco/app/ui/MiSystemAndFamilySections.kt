package com.miloco.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.miloco.app.update.OtaCheckResult
import com.miloco.app.update.OtaDownloadProgress
import com.miloco.core.domain.OverviewStatus
import com.miloco.core.fusion.SimulationScenario
import com.miloco.core.inference.ShadowGateSummary
import com.miloco.core.server.CompanionSessionPublicView

/**
 * Clean Xiaomi HyperOS / Material 3 "家人设备" page:
 * - Strictly focused on family companion phone access (Host Migration lives separately in System Settings -> 家庭安全!);
 * - Shows empty state with 1 clear action ("配对家人手机") OR list of paired devices with inspect/revoke;
 * - Keeps a subtle shortcut to本机桌面时钟 without giving it equal card weight or over-claiming.
 */
@Composable
fun MiFamilyDevicesSection(
    pairedSessions: List<CompanionSessionPublicView>,
    onOpenPairFlow: () -> Unit,
    onRevokeSession: ((String) -> Unit)? = null,
) {
    var revokingSession by remember { mutableStateOf<CompanionSessionPublicView?>(null) }

    fun familyRoleLabelZh(role: com.miloco.core.domain.MemberRole): String = when (role) {
        com.miloco.core.domain.MemberRole.ADMIN -> "管理员"
        com.miloco.core.domain.MemberRole.MEMBER -> "成年家人"
        com.miloco.core.domain.MemberRole.CHILD -> "儿童受限"
        com.miloco.core.domain.MemberRole.GUEST -> "访客"
    }

    revokingSession?.let { sess ->
        AlertDialog(
            onDismissRequest = { revokingSession = null },
            containerColor = MiColors.CardWhite,
            shape = RoundedCornerShape(24.dp),
            title = { Text("移除「${sess.deviceName.ifBlank { "家人手机" }}」的访问权限？", fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    "移除后，该手机将无法继续查看或控制这个家的设备，如需恢复可重新扫码配对。",
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    color = MiColors.TextSecondary,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onRevokeSession?.invoke(sess.sessionId)
                        revokingSession = null
                    },
                ) { Text("确认移除", color = MiColors.Danger, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = {
                TextButton(onClick = { revokingSession = null }) { Text("取消") }
            },
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MiSectionLabel("已配对的家人设备")
            MiGroupCard {
                if (pairedSessions.isEmpty()) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = "还没有配对的家人手机",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Medium,
                            color = MiColors.TextPrimary,
                        )
                        Text(
                            text = "为家人选择权限后，让对方用手机扫码即可按对应角色加入这个家。",
                            fontSize = 13.sp,
                            lineHeight = 20.sp,
                            color = MiColors.TextSecondary,
                        )
                        Button(
                            onClick = onOpenPairFlow,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MiColors.Brand,
                                contentColor = MiColors.OnBrand,
                            ),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("配对家人手机", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                } else {
                    pairedSessions.forEachIndexed { idx, sess ->
                        if (idx > 0) MiInsetDivider(startIndent = 16.dp)
                        MiListRow(
                            title = sess.deviceName.ifBlank { "家人手机" },
                            subtitle = familyRoleLabelZh(sess.role),
                            showChevron = false,
                            trailingContent = if (onRevokeSession != null) {
                                {
                                    TextButton(onClick = { revokingSession = sess }) {
                                        Text("移除", fontSize = 14.sp, color = MiColors.Danger, fontWeight = FontWeight.Medium)
                                    }
                                }
                            } else null,
                        )
                    }
                    MiInsetDivider(startIndent = 16.dp)
                    MiListRow(
                        title = "配对新家人手机",
                        leadingGlyph = MiIconGlyph.ADD,
                        leadingTint = MiColors.Brand,
                        showChevron = false,
                        onClick = onOpenPairFlow,
                    )
                }
            }
        }
    }
}

private enum class SysSettingsSheet {
    APPEARANCE,
    OTA_UPDATE,
    DEV_TOOLS,
}

/**
 * Clean Xiaomi HyperOS / Material 3 "系统设置" with 4 full-width grouped cards:
 * 1. 本机显示 (外观 / 桌面时钟)
 * 2. 家庭安全 (成年审批码 / 迁移家庭或更换主机)
 * 3. 应用更新 (本地更新 -> Sheet with Check first, custom source collapsed)
 * 4. 诊断与开发 (导出脱敏诊断包 / 开发者工具 -> Sheet)
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun MiSystemSettingsSection(
    themeMode: AppThemeMode,
    adultPinConfigured: Boolean,
    curAppVersionName: String,
    curAppVersionCode: Long,
    otaServerUrlInput: String,
    otaCheckResult: OtaCheckResult?,
    otaChecking: Boolean,
    otaError: String?,
    otaDownloadProgress: OtaDownloadProgress?,
    otaDownloadedApkPath: String?,
    demoSandboxEnabled: Boolean,
    overview: OverviewStatus?,
    shadowGateStats: ShadowGateSummary?,
    mcpAdminToken: String?,
    recentActivityCount: Int = 0,
    onSelectThemeMode: (AppThemeMode) -> Unit,
    onOpenStandbyClock: () -> Unit,
    onOpenPinSetup: () -> Unit,
    onOpenHostMigration: () -> Unit,
    onOtaServerUrlChange: (String) -> Unit,
    onManualOtaCheck: () -> Unit,
    onTriggerOtaInstall: (OtaCheckResult) -> Unit,
    onResumeDownloadedOtaApk: (String) -> Unit,
    onExportDiagnosticPack: (includeRecentActivities: Boolean) -> Unit,
    onToggleDemoSandbox: (Boolean) -> Unit,
    onRunSimulation: (SimulationScenario, String) -> Unit,
    onCopyMcpToken: (String) -> Unit,
    onExportEvalDataset: () -> Unit,
) {
    var activeSheet by remember { mutableStateOf<SysSettingsSheet?>(null) }
    var showExportConfirm by remember { mutableStateOf(false) }
    var includeActivityInDiag by remember { mutableStateOf(false) }

    val themeLabel = when (themeMode) {
        AppThemeMode.SYSTEM -> "跟随系统"
        AppThemeMode.LIGHT -> "浅色"
        AppThemeMode.DARK -> "深色"
    }
    val otaTrailing = when {
        otaChecking -> "检查中…"
        otaError != null -> "检查失败"
        otaDownloadedApkPath != null -> "待安装"
        otaCheckResult?.updateAvailable == true -> "有新版 v${otaCheckResult.manifest.versionName}"
        otaCheckResult != null -> "已是最新"
        else -> null
    }

    if (showExportConfirm) {
        AlertDialog(
            onDismissRequest = {
                showExportConfirm = false
                includeActivityInDiag = false
            },
            containerColor = MiColors.CardWhite,
            shape = RoundedCornerShape(24.dp),
            title = { Text("导出脱敏诊断包", fontWeight = FontWeight.SemiBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = "默认仅导出基础诊断（应用版本、连接健康、设备数量与运行状态），不包含密码、API Key、摄像头画面及家庭活动记录。",
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                        color = MiColors.TextSecondary,
                    )
                    if (recentActivityCount > 0) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MiColors.CardSoft,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = "附上近期脱敏家庭活动",
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = MiColors.TextPrimary,
                                    )
                                    Text(
                                        text = "附带最近 ${recentActivityCount.coerceAtMost(30)} 条记录的房间、触发类型与处理摘要（已去姓名与原图）",
                                        fontSize = 12.sp,
                                        lineHeight = 17.sp,
                                        color = MiColors.TextSecondary,
                                    )
                                }
                                MiSwitch(
                                    checked = includeActivityInDiag,
                                    onCheckedChange = { includeActivityInDiag = it },
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                    onClick = {
                        val attach = includeActivityInDiag
                        showExportConfirm = false
                        includeActivityInDiag = false
                        onExportDiagnosticPack(attach)
                    },
                ) { Text("生成并分享") }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showExportConfirm = false
                        includeActivityInDiag = false
                    },
                ) { Text("取消") }
            },
        )
    }

    activeSheet?.let { sheet ->
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { activeSheet = null },
            sheetState = sheetState,
            containerColor = MiColors.CardWhite,
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = 28.dp),
            ) {
                when (sheet) {
                    SysSettingsSheet.APPEARANCE -> {
                        Text(
                            text = "外观",
                            fontSize = 19.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MiColors.TextPrimary,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                        )
                        Column(modifier = Modifier.selectableGroup()) {
                            listOf(
                                Triple(AppThemeMode.SYSTEM, "跟随系统", "自动匹配手机当前的深浅色外观"),
                                Triple(AppThemeMode.LIGHT, "浅色", "始终使用明亮的浅色界面"),
                                Triple(AppThemeMode.DARK, "深色", "适合夜间或暗光环境阅读"),
                            ).forEachIndexed { idx, (mode, label, desc) ->
                                if (idx > 0) MiInsetDivider(startIndent = 20.dp, endIndent = 20.dp)
                                MiRadioRow(
                                    title = label,
                                    subtitle = desc,
                                    selected = themeMode == mode,
                                    onSelect = {
                                        onSelectThemeMode(mode)
                                        activeSheet = null
                                    },
                                )
                            }
                        }
                    }

                    SysSettingsSheet.OTA_UPDATE -> {
                        var showSourceEditor by remember { mutableStateOf(false) }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text("应用更新", fontSize = 19.sp, fontWeight = FontWeight.SemiBold, color = MiColors.TextPrimary)
                            Text("当前版本：$curAppVersionName（Build $curAppVersionCode）", fontSize = 13.sp, color = MiColors.TextSecondary)

                            otaCheckResult?.let { chk ->
                                Surface(shape = RoundedCornerShape(14.dp), color = MiColors.CardSoft, modifier = Modifier.fillMaxWidth()) {
                                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(
                                            text = if (chk.updateAvailable) "发现新版本 v${chk.manifest.versionName}" else "当前已是最新版本",
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (chk.updateAvailable) MiColors.Brand else MiColors.TextPrimary,
                                        )
                                        if (chk.manifest.changelog.isNotBlank()) {
                                            Text(chk.manifest.changelog, fontSize = 13.sp, color = MiColors.TextSecondary)
                                        }
                                    }
                                }
                            }

                            otaError?.let { err ->
                                Surface(shape = RoundedCornerShape(12.dp), color = MiColors.DangerSoft, modifier = Modifier.fillMaxWidth()) {
                                    Text(err, fontSize = 13.sp, color = MiColors.Danger, modifier = Modifier.padding(12.dp))
                                }
                            }

                            otaDownloadProgress?.let { prog ->
                                val dlMb = prog.downloadedBytes / (1024.0 * 1024.0)
                                val totMb = prog.totalBytes.coerceAtLeast(1L) / (1024.0 * 1024.0)
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(6.dp)
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(MiColors.CardSoft),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth(prog.fraction.coerceIn(0f, 1f))
                                                .height(6.dp)
                                                .clip(RoundedCornerShape(999.dp))
                                                .background(MiColors.Brand),
                                        )
                                    }
                                    Text(
                                        "${prog.stageLabel} · ${"%.1f".format(dlMb)} / ${"%.1f".format(totMb)} MB (${(prog.fraction * 100).toInt()}%)",
                                        fontSize = 12.sp,
                                        color = MiColors.Brand,
                                    )
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                OutlinedButton(
                                    enabled = !otaChecking && otaDownloadProgress == null,
                                    onClick = onManualOtaCheck,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(if (otaChecking) "检查中…" else "检查更新", color = MiColors.TextPrimary)
                                }
                                val chk = otaCheckResult
                                if (otaDownloadedApkPath != null && otaDownloadProgress == null) {
                                    Button(
                                        onClick = { onResumeDownloadedOtaApk(otaDownloadedApkPath) },
                                        colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.weight(1f),
                                    ) { Text("继续安装") }
                                } else if (chk != null && chk.updateAvailable) {
                                    Button(
                                        enabled = otaDownloadProgress == null,
                                        onClick = { onTriggerOtaInstall(chk) },
                                        colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.weight(1f),
                                    ) { Text("下载并安装") }
                                }
                            }
                        }

                        MiInsetDivider(startIndent = 20.dp, endIndent = 20.dp)
                        MiListRow(
                            title = "更新来源",
                            subtitle = if (otaServerUrlInput.isBlank()) "未配置（点右侧自定义填写局域网更新服务）" else otaServerUrlInput,
                            trailingText = if (showSourceEditor) "收起" else "自定义",
                            trailingTextColor = MiColors.Brand,
                            showChevron = false,
                            onClick = { showSourceEditor = !showSourceEditor },
                        )
                        if (showSourceEditor) {
                            OutlinedTextField(
                                value = otaServerUrlInput,
                                onValueChange = onOtaServerUrlChange,
                                label = { Text("局域网 OTA 更新源地址") },
                                placeholder = { Text("http://192.168.1.100:18390") },
                                singleLine = true,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 20.dp, vertical = 6.dp),
                            )
                        }
                    }

                    SysSettingsSheet.DEV_TOOLS -> {
                        var revealToken by remember { mutableStateOf(false) }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Text("开发者工具", fontSize = 19.sp, fontWeight = FontWeight.SemiBold, color = MiColors.TextPrimary)

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("体验样板间设备", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = MiColors.TextPrimary)
                                    Text("未接入真实设备时用于演示", fontSize = 12.sp, color = MiColors.TextSecondary)
                                }
                                MiSwitch(
                                    checked = demoSandboxEnabled,
                                    onCheckedChange = onToggleDemoSandbox,
                                )
                            }

                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("仿真场景演练", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = MiColors.TextSecondary)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    listOf(
                                        SimulationScenario.WifiArrival() to "手机连 Wi-Fi 归家",
                                        SimulationScenario.DoorUnlockAndBackView() to "指纹开锁+背影",
                                        SimulationScenario.ExternalHubSmokeAlarm() to "厨房烟感告警",
                                        SimulationScenario.ButlerLightThenOverride() to "手动关灯避让",
                                        SimulationScenario.Co2Rise() to "CO₂ 升高",
                                    ).forEach { (scenario, label) ->
                                        OutlinedButton(
                                            shape = RoundedCornerShape(10.dp),
                                            onClick = { onRunSimulation(scenario, label) },
                                        ) { Text(label, fontSize = 12.sp, color = MiColors.TextPrimary) }
                                    }
                                }
                            }

                            Surface(shape = RoundedCornerShape(14.dp), color = MiColors.CardSoft, modifier = Modifier.fillMaxWidth()) {
                                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("运行统计与游标", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = MiColors.TextPrimary)
                                    Text(
                                        "ingest=${overview?.latestIngestSeq ?: 0} · gate=${overview?.gateSeq ?: 0} · butler=${overview?.butlerSeq ?: 0} · epoch=${overview?.homeEpoch ?: 1}",
                                        fontSize = 12.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = MiColors.TextSecondary,
                                    )
                                    Text(
                                        "削减率 ${((shadowGateStats?.tier2ReductionRatio ?: 0.90) * 100).toInt()}% · IPC 故障 ${shadowGateStats?.ipcFailureCount ?: 0} · 崩溃恢复 ${shadowGateStats?.workerCrashRecoveries ?: 0}",
                                        fontSize = 12.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = MiColors.TextSecondary,
                                    )
                                }
                            }

                            // Admin Bearer Token: masked by default with explicit reveal & copy
                            Surface(shape = RoundedCornerShape(14.dp), color = MiColors.CardSoft, modifier = Modifier.fillMaxWidth()) {
                                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("本机管理凭证 (/mcp)", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = MiColors.TextPrimary)
                                    val tokenDisplay = when {
                                        mcpAdminToken.isNullOrBlank() -> "主机启动后自动生成"
                                        revealToken -> mcpAdminToken
                                        else -> "••••••••••••••••••••"
                                    }
                                    Text(tokenDisplay, fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = MiColors.TextSecondary)
                                    if (!mcpAdminToken.isNullOrBlank()) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                            Text(
                                                text = if (revealToken) "隐藏" else "显示",
                                                fontSize = 13.sp,
                                                color = MiColors.TextSecondary,
                                                modifier = Modifier.clickable { revealToken = !revealToken },
                                            )
                                            Text(
                                                text = "复制凭证",
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Medium,
                                                color = MiColors.Brand,
                                                modifier = Modifier.clickable { onCopyMcpToken(mcpAdminToken) },
                                            )
                                        }
                                    }
                                }
                            }

                            OutlinedButton(
                                onClick = {
                                    activeSheet = null
                                    onExportEvalDataset()
                                },
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("导出脱敏评测集 (JSON)", color = MiColors.TextPrimary) }
                        }
                    }
                }
            }
        }
    }

    // 4 Clean Full-Width HyperOS Settings Groups
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Group 1: Local Display
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MiSectionLabel("本机显示")
            MiGroupCard {
                MiListRow(
                    title = "外观",
                    trailingText = themeLabel,
                    onClick = { activeSheet = SysSettingsSheet.APPEARANCE },
                )
                MiInsetDivider(startIndent = 16.dp)
                MiListRow(
                    title = "桌面时钟",
                    subtitle = "纯黑常亮时间看板",
                    onClick = onOpenStandbyClock,
                )
            }
        }

        // Group 2: Family Safety & Migration
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MiSectionLabel("安全与迁移")
            MiGroupCard {
                MiListRow(
                    title = "成年审批码",
                    subtitle = if (adultPinConfigured) {
                        "开锁等高风险操作需要成年人核身确认"
                    } else {
                        "尚未设置，管家无法执行开锁等高风险操作"
                    },
                    trailingText = if (adultPinConfigured) "已设置" else "去设置",
                    trailingTextColor = if (adultPinConfigured) MiColors.TextSecondary else MiColors.Brand,
                    onClick = onOpenPinSetup,
                )
                MiInsetDivider(startIndent = 16.dp)
                MiListRow(
                    title = "备份与迁移",
                    subtitle = "备份家庭数据、更换家庭主机或切为副机",
                    onClick = onOpenHostMigration,
                )
            }
        }

        // Group 3: App Updates
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MiSectionLabel("应用更新")
            MiGroupCard {
                MiListRow(
                    title = "应用更新",
                    subtitle = "当前版本 $curAppVersionName",
                    trailingText = otaTrailing,
                    trailingTextColor = if (otaCheckResult?.updateAvailable == true || otaDownloadedApkPath != null) MiColors.Brand else MiColors.TextSecondary,
                    onClick = { activeSheet = SysSettingsSheet.OTA_UPDATE },
                )
            }
        }

        // Group 4: Diagnostics & Developer
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MiSectionLabel("诊断与高级")
            MiGroupCard {
                MiListRow(
                    title = "导出脱敏诊断包",
                    subtitle = "默认仅含基础运行诊断，可选附脱敏活动",
                    onClick = { showExportConfirm = true },
                )
                MiInsetDivider(startIndent = 16.dp)
                MiListRow(
                    title = "开发者工具",
                    subtitle = "样板间、运行统计与评测集",
                    onClick = { activeSheet = SysSettingsSheet.DEV_TOOLS },
                )
            }
        }
    }
}
