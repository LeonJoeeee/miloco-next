package com.miloco.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.miloco.core.domain.DeviceInfo
import com.miloco.core.domain.DriverAuthHealthState
import com.miloco.core.domain.HostRunState
import com.miloco.core.domain.HouseMode
import com.miloco.core.domain.HouseholdWeatherSnapshot
import com.miloco.core.domain.LivingSituationState
import com.miloco.core.domain.OccupancyStatus
import com.miloco.core.domain.PendingApproval
import com.miloco.core.domain.RoomSnapshot
import com.miloco.core.server.MiotBridgeStatus

/**
 * Authentic Mi Home / Google Home device-first screen:
 * - Compact 60dp Home Bar (Home name + weather/device subtitle + single monochrome Add button);
 * - Compact 44dp Filter Bar (House Mode bottom-sheet trigger | scrollable text room tabs);
 * - Borderless 2-column (or 3-column tablet) LazyVerticalGrid with Pull-to-Refresh occupying >= 75% of viewport;
 * - Zero duplicate chat boxes, zero promotional banners, zero rainbow buttons.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MiDevicesTabScreen(
    homeName: String,
    canQuickSwitchHome: Boolean,
    isRealConnected: Boolean,
    isBootHydrating: Boolean,
    bootSyncingCloud: Boolean,
    demoSandboxEnabled: Boolean,
    refreshingDevices: Boolean,
    deviceCols: Int,
    houseMode: HouseMode,
    perceptionPaused: Boolean,
    hostRunState: HostRunState?,
    weatherSnapshot: HouseholdWeatherSnapshot?,
    miotStatus: MiotBridgeStatus?,
    rooms: List<RoomSnapshot>,
    selectedRoomFilter: String,
    livingSituation: LivingSituationState?,
    pendingApprovals: List<PendingApproval>,
    nowTickMs: Long,
    onSelectRoomFilter: (String) -> Unit,
    onSelectHouseMode: (HouseMode) -> Unit,
    onOpenHomeSwitcher: () -> Unit,
    onOpenAddDevice: () -> Unit,
    onOpenWeatherDetail: () -> Unit,
    onRefreshDevices: () -> Unit,
    onResumePerception: () -> Unit,
    onResumeHostFromStandby: () -> Unit,
    onOpenPinApproval: (PendingApproval) -> Unit,
    onEnableDemoSandbox: () -> Unit,
    onQuickPowerToggle: (DeviceInfo) -> Unit,
    onOpenDeviceDetail: (DeviceInfo) -> Unit,
    modifier: Modifier = Modifier,
) {
    var showModeSheet by remember { mutableStateOf(false) }

    val showDevicesGrid = isRealConnected || demoSandboxEnabled
    val isHostStandby = hostRunState == HostRunState.STANDBY_EXPORTED || hostRunState == HostRunState.STANDBY_CONFLICT
    val effectiveRoomFilter = if (selectedRoomFilter == "ALL" || rooms.any { it.roomId == selectedRoomFilter }) {
        selectedRoomFilter
    } else {
        "ALL"
    }
    val filteredRooms = remember(rooms, effectiveRoomFilter) {
        if (effectiveRoomFilter == "ALL") rooms else rooms.filter { it.roomId == effectiveRoomFilter }
    }
    val totalDeviceCount = remember(rooms, miotStatus) {
        miotStatus?.discoveredDeviceCount ?: rooms.sumOf { it.devices.size }
    }
    val houseModeLabel = when (houseMode) {
        HouseMode.HOME -> "在家模式"
        HouseMode.AWAY -> "离家模式"
        HouseMode.SLEEP -> "睡眠模式"
        HouseMode.GUEST -> "访客模式"
        HouseMode.VACATION -> "假期模式"
    }

    if (showModeSheet) {
        ModalBottomSheet(
            onDismissRequest = { showModeSheet = false },
            containerColor = MiColors.CardWhite,
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 24.dp),
            ) {
                Text(
                    text = "家庭模式",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MiColors.TextPrimary,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                )
                listOf(
                    Triple(HouseMode.HOME, "在家", "正常响应日常指令与感知"),
                    Triple(HouseMode.AWAY, "离家模式", "增强安防巡检，减少误打扰"),
                    Triple(HouseMode.SLEEP, "晚安睡眠", "降低灯光与语音打扰"),
                    Triple(HouseMode.GUEST, "家里来客", "放宽公共区域活动判定"),
                ).forEach { (mode, title, desc) ->
                    val selected = houseMode == mode
                    MiListRow(
                        title = title,
                        subtitle = desc,
                        showChevron = false,
                        trailingContent = if (selected) {
                            {
                                MiVectorIcon(
                                    glyph = MiIconGlyph.CHECK,
                                    tint = MiColors.Brand,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        } else null,
                        onClick = {
                            onSelectHouseMode(mode)
                            showModeSheet = false
                        },
                    )
                }
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MiColors.CanvasBg),
    ) {
        // 1. Compact Home Bar (~60dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(60.dp)
                .padding(start = 16.dp, end = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .let { m ->
                            if (canQuickSwitchHome) m.clickable(onClick = onOpenHomeSwitcher) else m
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = homeName,
                        fontSize = 22.sp,
                        lineHeight = 28.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MiColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (canQuickSwitchHome) {
                        MiVectorIcon(
                            glyph = MiIconGlyph.CHEVRON_DOWN,
                            tint = MiColors.TextSecondary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                val subtitleText = remember(weatherSnapshot, bootSyncingCloud, isBootHydrating, isRealConnected, totalDeviceCount) {
                    when {
                        isBootHydrating -> "正在恢复设备…"
                        weatherSnapshot != null -> {
                            val pmPart = weatherSnapshot.currentPm25?.let { " · PM2.5 ${"%.0f".format(it)}" }.orEmpty()
                            "${weatherSnapshot.currentConditionLabel} · ${"%.0f".format(weatherSnapshot.currentTempC)}°$pmPart"
                        }
                        bootSyncingCloud -> "正在同步 $totalDeviceCount 台设备…"
                        isRealConnected -> "$totalDeviceCount 台设备"
                        else -> "未接入设备"
                    }
                }
                Text(
                    text = subtitleText,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = MiColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.let { m ->
                        if (weatherSnapshot != null) m.clickable(onClick = onOpenWeatherDetail) else m
                    },
                )
            }

            MiIconActionButton(
                glyph = MiIconGlyph.ADD,
                contentDescription = "添加或管理设备接入",
                tint = MiColors.TextPrimary,
                onClick = onOpenAddDevice,
            )
        }

        // 2. Compact Unified Mode + Room Filter Bar (48dp touch height, LazyRow with scroll cue)
        if (showDevicesGrid) {
            val roomListState = rememberLazyListState()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .padding(start = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MiColors.CardSoft,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { showModeSheet = true },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = houseModeLabel,
                            fontSize = 13.sp,
                            lineHeight = 18.sp,
                            fontWeight = FontWeight.Medium,
                            color = MiColors.TextPrimary,
                            maxLines = 1,
                            softWrap = false,
                        )
                        MiVectorIcon(
                            glyph = MiIconGlyph.CHEVRON_DOWN,
                            tint = MiColors.TextSecondary,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .width(1.dp)
                        .height(16.dp)
                        .background(MiColors.Hairline),
                )

                val roomFilters = remember(rooms) {
                    listOf("ALL" to "全屋") + rooms.map { it.roomId to it.roomName }
                }
                LazyRow(
                    state = roomListState,
                    modifier = Modifier
                        .weight(1f)
                        .selectableGroup(),
                    contentPadding = PaddingValues(end = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    items(roomFilters, key = { it.first }) { (rid, rname) ->
                        val active = effectiveRoomFilter == rid
                        Column(
                            modifier = Modifier
                                .height(48.dp)
                                .selectable(selected = active, role = Role.Tab, onClick = { onSelectRoomFilter(rid) }),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = rname,
                                fontSize = 15.sp,
                                lineHeight = 20.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (active) MiColors.TextPrimary else MiColors.TextSecondary,
                                maxLines = 1,
                                softWrap = false,
                            )
                            Box(
                                modifier = Modifier
                                    .width(18.dp)
                                    .height(2.5.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(if (active) MiColors.Brand else Color.Transparent),
                            )
                        }
                    }
                }
            }
        }

        // 3. Device Grid (Dominates >= 75% of viewport!) with Pull-to-Refresh
        PullToRefreshBox(
            isRefreshing = refreshingDevices || bootSyncingCloud,
            onRefresh = onRefreshDevices,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            LazyVerticalGrid(
                columns = GridCells.Fixed(deviceCols),
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // Only show urgent actionable banners when genuinely required
                if (pendingApprovals.isNotEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }, key = "banner_approvals") {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MiColors.DangerSoft,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    MiVectorIcon(MiIconGlyph.ALERT, MiColors.Danger, Modifier.size(18.dp))
                                    Text(
                                        "有 ${pendingApprovals.size} 项高危操作待审批",
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MiColors.Danger,
                                    )
                                }
                                pendingApprovals.forEach { appr ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(appr.deviceName, fontSize = 14.sp, color = MiColors.TextPrimary)
                                        TextButton(onClick = { onOpenPinApproval(appr) }) {
                                            Text("核身放行", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = MiColors.Danger)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (miotStatus?.authHealth?.state == DriverAuthHealthState.AUTH_EXPIRED) {
                    item(span = { GridItemSpan(maxLineSpan) }, key = "banner_auth_expired") {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MiColors.DangerSoft,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .clickable(onClick = onOpenAddDevice),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "设备登录已过期，点击重新授权",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = MiColors.Danger,
                                    modifier = Modifier.weight(1f),
                                )
                                MiVectorIcon(MiIconGlyph.CHEVRON_RIGHT, MiColors.Danger, Modifier.size(16.dp))
                            }
                        }
                    }
                }

                if (isHostStandby) {
                    item(span = { GridItemSpan(maxLineSpan) }, key = "banner_standby") {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MiColors.WarnSoft,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "主机已暂停值守",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = MiColors.Warn,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = onResumeHostFromStandby) {
                                    Text("恢复", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = MiColors.Warn)
                                }
                            }
                        }
                    }
                }

                if (perceptionPaused) {
                    item(span = { GridItemSpan(maxLineSpan) }, key = "banner_perception_paused") {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MiColors.CardSoft,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "背景感知已休眠（硬安防仍在线）",
                                    fontSize = 13.sp,
                                    color = MiColors.TextSecondary,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = onResumePerception) {
                                    Text("恢复", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = MiColors.Brand)
                                }
                            }
                        }
                    }
                }

                if (!showDevicesGrid && !isBootHydrating) {
                    item(span = { GridItemSpan(maxLineSpan) }, key = "onboarding_empty") {
                        MiGroupCard(modifier = Modifier.padding(top = 12.dp)) {
                            Column(
                                modifier = Modifier.padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text(
                                    text = "接入家庭设备",
                                    fontSize = 18.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MiColors.TextPrimary,
                                )
                                Text(
                                    text = "扫码同步米家账号或连接 Home Assistant，即可在这里直接控制全屋设备。",
                                    fontSize = 14.sp,
                                    lineHeight = 21.sp,
                                    color = MiColors.TextSecondary,
                                )
                                Button(
                                    onClick = onOpenAddDevice,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = MiColors.Brand,
                                        contentColor = MiColors.OnBrand,
                                    ),
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text("连接米家 / Home Assistant", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                }
                                TextButton(
                                    onClick = onEnableDemoSandbox,
                                    modifier = Modifier.align(Alignment.CenterHorizontally),
                                ) {
                                    Text("先开启样板间体验", fontSize = 13.sp, color = MiColors.TextSecondary)
                                }
                            }
                        }
                    }
                } else {
                    if (!isRealConnected && demoSandboxEnabled) {
                        item(span = { GridItemSpan(maxLineSpan) }, key = "banner_demo") {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MiColors.CardSoft,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable(onClick = onOpenAddDevice),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text("当前为体验样板间，点击接入真实设备", fontSize = 13.sp, color = MiColors.TextSecondary)
                                    MiVectorIcon(MiIconGlyph.CHEVRON_RIGHT, MiColors.TextMuted, Modifier.size(16.dp))
                                }
                            }
                        }
                    }

                    filteredRooms.forEachIndexed { roomIdx, room ->
                        item(span = { GridItemSpan(maxLineSpan) }, key = "room_hdr_${room.roomId}") {
                            val rs = livingSituation?.roomSituations?.get(room.roomId)
                            val occLastMs = room.occupancy?.lastActivityMs ?: 0L
                            val liveSensorPresent = room.occupancy?.status == OccupancyStatus.OCCUPIED &&
                                occLastMs > (rs?.updatedAtMs ?: 0L)
                            val rsFresh = rs != null && rs.updatedAtMs > 0L && (nowTickMs - rs.updatedAtMs) <= 30 * 60_000L

                            val roomStateNote = buildList {
                                when {
                                    liveSensorPresent || (rsFresh && rs.occupancyState == "PRESENT") || room.occupancy?.status == OccupancyStatus.OCCUPIED ->
                                        add("有人")
                                    room.occupancy?.status == OccupancyStatus.UNCERTAIN ->
                                        add("疑似有人")
                                }
                                if (rsFresh && rs.isSleeping == true) {
                                    add("睡眠中")
                                } else if (rsFresh && rs.okToVoiceInterrupt == false) {
                                    add("免打扰")
                                }
                            }.joinToString(" · ")

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = if (roomIdx == 0) 2.dp else 10.dp, bottom = 2.dp, start = 2.dp, end = 2.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = room.roomName,
                                    fontSize = 14.sp,
                                    lineHeight = 20.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MiColors.TextSecondary,
                                )
                                if (roomStateNote.isNotEmpty()) {
                                    Text(
                                        text = roomStateNote,
                                        fontSize = 12.sp,
                                        lineHeight = 16.sp,
                                        color = MiColors.TextMuted,
                                    )
                                }
                            }
                        }

                        items(room.devices, key = { dev -> "dev_${room.roomId}_${dev.id}" }) { dev ->
                            MiHomeDeviceTile(
                                device = dev,
                                roomName = room.roomName,
                                showRoomName = false,
                                onQuickPowerToggle = { onQuickPowerToggle(dev) },
                                onOpenDetail = { onOpenDeviceDetail(dev) },
                            )
                        }
                    }
                }
            }
        }
    }
}
