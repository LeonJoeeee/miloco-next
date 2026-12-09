package com.miloco.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.miloco.app.ButlerBrainSource
import com.miloco.core.server.ActiveDriverKind
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val MineSyncTimeFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

/**
 * Clean Xiaomi HyperOS / Google Settings "我的" overview:
 * - Uniform 22sp root page header ("我的" — zero duplicate settings button);
 * - Borderless Home Summary card with truthful device count (never claims offline devices are connected);
 * - Two cohesive grouped cards ("家庭与设备" & "设置") with distinct 24dp monochrome icons and concise honest subtitles.
 */
@Composable
fun MiMineOverviewContent(
    homeName: String,
    deviceCount: Int,
    onlineDeviceCount: Int?,
    canSwitchHome: Boolean,
    driverKind: ActiveDriverKind?,
    lastSyncAtMs: Long? = null,
    lastSyncError: String? = null,
    cameraCount: Int,
    enabledCameraCount: Int,
    pairedCount: Int,
    brainSource: ButlerBrainSource,
    jevGateEnabled: Boolean,
    otaUpdateVersion: String?,
    onSwitchHome: () -> Unit,
    onOpenDeviceIntegration: () -> Unit,
    onOpenCameras: () -> Unit,
    onOpenFamilyDevices: () -> Unit,
    onOpenButlerSettings: () -> Unit,
    onOpenSystemSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val syncTimeLabel = lastSyncAtMs?.takeIf { it > 0L }?.let { ms ->
        runCatching {
            Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(MineSyncTimeFmt)
        }.getOrNull()
    }
    val connectionSummary = when (driverKind) {
        ActiveDriverKind.MIOT_CLOUD -> when {
            !lastSyncError.isNullOrBlank() -> "米家账号 · 上次同步异常"
            syncTimeLabel != null -> "米家账号 · 上次同步 $syncTimeLabel"
            else -> "通过米家账号接入"
        }
        ActiveDriverKind.HOME_ASSISTANT -> when {
            !lastSyncError.isNullOrBlank() -> "Home Assistant · 上次同步异常"
            syncTimeLabel != null -> "Home Assistant · 上次同步 $syncTimeLabel"
            else -> "通过 Home Assistant 接入"
        }
        else -> "未连接，点击接入"
    }
    val homeDeviceSubtitle = when {
        deviceCount <= 0 -> "点击接入家庭设备"
        onlineDeviceCount != null && onlineDeviceCount < deviceCount -> "$deviceCount 台设备 · $onlineDeviceCount 台在线"
        else -> "$deviceCount 台设备"
    }
    val cameraSubtitle = when {
        cameraCount <= 0 -> "尚未添加摄像头"
        enabledCameraCount > 0 -> "$cameraCount 台摄像头 · $enabledCameraCount 台已授权"
        else -> "$cameraCount 台摄像头 · 均未授权"
    }
    val familySubtitle = if (pairedCount == 0) {
        "尚未配对家人设备"
    } else {
        "已配对 $pairedCount 台家人设备"
    }
    val butlerSummary = when (brainSource) {
        ButlerBrainSource.LOCAL_GGUF -> if (jevGateEnabled) "本机感知 · 本机对话" else "基础规则 · 本机对话"
        ButlerBrainSource.CLOUD_GATEWAY -> if (jevGateEnabled) "本机感知 · 云端对话" else "基础规则 · 云端对话"
    }
    val settingsSummary = if (!otaUpdateVersion.isNullOrBlank()) {
        "发现新版本 v$otaUpdateVersion"
    } else {
        "外观、安全码、迁移与更新"
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(MiColors.CanvasBg),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // 1. Clean Top Header (22sp unified across root pages)
        item(key = "mine_hdr") {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .padding(horizontal = 4.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    text = "我的",
                    fontSize = 22.sp,
                    lineHeight = 28.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MiColors.TextPrimary,
                )
            }
        }

        // 2. Home Summary Card
        item(key = "mine_home_summary") {
            MiGroupCard {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            if (canSwitchHome) onSwitchHome() else onOpenDeviceIntegration()
                        }
                        .padding(horizontal = 16.dp, vertical = 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(MiColors.BrandSoft),
                        contentAlignment = Alignment.Center,
                    ) {
                        MiVectorIcon(
                            glyph = MiIconGlyph.HOME_HUB,
                            tint = MiColors.Brand,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = homeName,
                            fontSize = 20.sp,
                            lineHeight = 26.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MiColors.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = homeDeviceSubtitle,
                            fontSize = 13.sp,
                            lineHeight = 18.sp,
                            color = MiColors.TextSecondary,
                        )
                    }
                    if (canSwitchHome) {
                        Text(
                            text = "切换",
                            fontSize = 13.sp,
                            color = MiColors.TextSecondary,
                            maxLines = 1,
                            softWrap = false,
                        )
                        Spacer(Modifier.width(4.dp))
                    }
                    MiVectorIcon(
                        glyph = MiIconGlyph.CHEVRON_RIGHT,
                        tint = MiColors.TextMuted,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }

        // 3. Group 1: Home & Devices (distinct LINK icon for 设备接入)
        item(key = "mine_group_devices") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MiSectionLabel("家庭与设备")
                MiGroupCard {
                    MiListRow(
                        title = "设备接入",
                        subtitle = connectionSummary,
                        leadingGlyph = MiIconGlyph.LINK,
                        onClick = onOpenDeviceIntegration,
                    )
                    MiInsetDivider()
                    MiListRow(
                        title = "摄像头与隐私",
                        subtitle = cameraSubtitle,
                        leadingGlyph = MiIconGlyph.SHIELD,
                        onClick = onOpenCameras,
                    )
                    MiInsetDivider()
                    MiListRow(
                        title = "家人设备",
                        subtitle = familySubtitle,
                        leadingGlyph = MiIconGlyph.PEOPLE,
                        onClick = onOpenFamilyDevices,
                    )
                }
            }
        }

        // 4. Group 2: Unified Settings (merges Butler + System into one clean Settings group)
        item(key = "mine_group_settings") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MiSectionLabel("设置")
                MiGroupCard {
                    MiListRow(
                        title = "管家设置",
                        subtitle = butlerSummary,
                        leadingGlyph = MiIconGlyph.SPARKLES,
                        onClick = onOpenButlerSettings,
                    )
                    MiInsetDivider()
                    MiListRow(
                        title = "系统设置",
                        subtitle = settingsSummary,
                        leadingGlyph = MiIconGlyph.SETTINGS,
                        trailingText = if (!otaUpdateVersion.isNullOrBlank()) "有更新" else null,
                        trailingTextColor = MiColors.Brand,
                        onClick = onOpenSystemSettings,
                    )
                }
            }
        }
    }
}

/**
 * Clean 56dp subpage top bar with 48x48dp monochrome Back icon + concise title.
 */
@Composable
fun MiSubpageTopBar(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(56.dp)
            .padding(start = 4.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f),
        ) {
            MiIconActionButton(
                glyph = MiIconGlyph.BACK,
                contentDescription = "返回",
                onClick = onBack,
            )
            Text(
                text = title,
                fontSize = 20.sp,
                lineHeight = 28.sp,
                fontWeight = FontWeight.SemiBold,
                color = MiColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        trailing?.invoke()
    }
}
