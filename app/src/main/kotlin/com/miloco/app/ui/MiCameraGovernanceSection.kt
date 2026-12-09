package com.miloco.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.miloco.core.domain.CameraHealthState
import com.miloco.core.domain.CameraSpec
import com.miloco.core.domain.DeviceInfo
import com.miloco.core.domain.PrivacyMask
import com.miloco.core.media.AndroidMaskedCameraHub
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.launch

private val CamFrameTimeFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

/**
 * Clean Xiaomi HyperOS / Material 3 "摄像头与隐私" screen:
 * - Overview separates 3 clear questions:
 *   1. 隐私权限 (Phone foreground camera/mic vs Cloud masked frame egress with explicit opt-in confirmation);
 *   2. 家庭摄像头列表 (each camera shows plain-Chinese authorization + actual stream status + mic state, zero raw IDs);
 *   3. 画面存储摘要.
 * - Tapping any camera opens a focused single-camera sheet ordered by resident priority:
 *   Status -> Vision & Mic switches -> Privacy Mask Editor -> Collapsible Connection/Binding -> Destructive Remove.
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun MiCameraGovernanceSection(
    cameras: List<CameraSpec>,
    knownRooms: List<Pair<String, String>>, // (roomId, roomName)
    cameraDevices: List<DeviceInfo> = emptyList(),
    cameraHub: AndroidMaskedCameraHub?,
    localSensorsEnabled: Boolean,
    hostMicEnabled: Boolean = false,
    hostMicRoomName: String = "",
    perceptionPaused: Boolean = false,
    allowKeyframeEgress: Boolean = false,
    zeroEgress: Boolean = false,
    cloudServiceLabel: String = "已配置的云端模型",
    keyframeCacheCount: Int,
    keyframeCacheBytes: Long,
    onToggleLocalSensors: (Boolean) -> Unit,
    onToggleHostMic: (Boolean) -> Unit = {},
    onToggleKeyframeEgress: (Boolean) -> Unit = {},
    onUpsertCamera: (CameraSpec) -> Unit,
    onRemoveCamera: (String) -> Unit,
    onBindSnapshotUrl: (cameraId: String, url: String) -> Unit,
    onSaveMasks: (cameraId: String, masks: List<PrivacyMask>) -> Unit,
    onToast: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var inspectingCamId by remember { mutableStateOf<String?>(null) }
    var showAddCameraDialog by remember { mutableStateOf(false) }
    var showCloudEgressConfirm by remember { mutableStateOf(false) }
    var confirmingRemoveCam by remember { mutableStateOf<CameraSpec?>(null) }
    var previewTick by remember { mutableLongStateOf(0L) }

    val inspectingCam = cameras.firstOrNull { it.id == inspectingCamId }
    val roomNameMap = remember(knownRooms) { knownRooms.toMap() }
    val enabledCams = remember(cameras) { cameras.filter { it.enabled } }
    val maskedEnabledCams = remember(enabledCams) { enabledCams.filter { it.privacyMasks.isNotEmpty() } }
    val unmaskedEnabledCams = remember(enabledCams) { enabledCams.filter { it.privacyMasks.isEmpty() } }

    fun describeCameraFrameStatus(cam: CameraSpec, health: CameraHealthState): String {
        val missStatus = com.miloco.app.HostRuntime.cameraLiveStatusLabel(cam.id)
        if (!missStatus.isNullOrBlank()) return missStatus
        if (com.miloco.app.HostRuntime.isMiotCameraFresh(cam.id)) return "画面正常"
        val latest = cameraHub?.pipeline?.ringBuffer?.latestForCamera(cam.id)
        val hasUrl = !cameraHub?.listRegisteredSnapshotUrls()?.get(cam.id).isNullOrBlank()
        val isMiotCam = cam.id.startsWith("cam_miot_") || cam.linkedDeviceIds.isNotEmpty()
        return when (health) {
            CameraHealthState.ONLINE -> "画面正常"
            CameraHealthState.SHUTTER_SLEEP -> "镜头休眠"
            CameraHealthState.OFFLINE_OR_IDLE -> when {
                !cam.enabled -> "已关闭授权"
                latest != null -> {
                    val t = runCatching {
                        Instant.ofEpochMilli(latest.mediaRef.capturedAtMs)
                            .atZone(ZoneId.systemDefault())
                            .format(CamFrameTimeFmt)
                    }.getOrNull()
                    if (t != null) "上次画面 $t" else "近期无新画面"
                }
                isMiotCam -> "米家局域网直连待命"
                hasUrl || cam.id == "cam_living" -> "暂无近期画面"
                else -> "尚未配置画面地址"
            }
        }
    }

    if (showCloudEgressConfirm) {
        AlertDialog(
            onDismissRequest = { showCloudEgressConfirm = false },
            containerColor = MiColors.CardWhite,
            shape = RoundedCornerShape(24.dp),
            title = { Text("允许向云端发送摄像头画面？", fontWeight = FontWeight.SemiBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "接收服务：$cloudServiceLabel（仅发送单帧画面，不发送声音）。",
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                        color = MiColors.TextPrimary,
                    )
                    if (maskedEnabledCams.isNotEmpty()) {
                        Text(
                            text = "已设遮挡（涂黑后发送）：${maskedEnabledCams.joinToString("、") { it.name }}",
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                            color = MiColors.TextSecondary,
                        )
                    }
                    if (unmaskedEnabledCams.isNotEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MiColors.WarnSoft,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = "以下机位尚未设置隐私遮挡，开启后将发送完整画面：${unmaskedEnabledCams.joinToString("、") { it.name }}。",
                                fontSize = 13.sp,
                                lineHeight = 19.sp,
                                color = MiColors.Warn,
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (unmaskedEnabledCams.isNotEmpty()) {
                        TextButton(
                            onClick = {
                                showCloudEgressConfirm = false
                                inspectingCamId = unmaskedEnabledCams.first().id
                            },
                        ) { Text("先设遮挡", color = MiColors.Brand, fontWeight = FontWeight.Medium) }
                    }
                    Button(
                        colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                        onClick = {
                            onToggleKeyframeEgress(true)
                            showCloudEgressConfirm = false
                        },
                    ) { Text(if (unmaskedEnabledCams.isNotEmpty()) "仍允许发送" else "确认开启") }
                }
            },
            dismissButton = {
                TextButton(onClick = { showCloudEgressConfirm = false }) { Text("取消") }
            },
        )
    }

    confirmingRemoveCam?.let { target ->
        AlertDialog(
            onDismissRequest = { confirmingRemoveCam = null },
            containerColor = MiColors.CardWhite,
            shape = RoundedCornerShape(24.dp),
            title = { Text("移除「${target.name}」？", fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    "移除后，管家将不再从此摄像头获取画面，已绘制的隐私遮罩配置也会一并清除。",
                    fontSize = 14.sp,
                    lineHeight = 21.sp,
                    color = MiColors.TextSecondary,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onRemoveCamera(target.id)
                        if (inspectingCamId == target.id) inspectingCamId = null
                        confirmingRemoveCam = null
                    },
                ) { Text("确认移除", color = MiColors.Danger, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = {
                TextButton(onClick = { confirmingRemoveCam = null }) { Text("取消") }
            },
        )
    }

    if (showAddCameraDialog) {
        var newName by remember { mutableStateOf("") }
        var newRoomId by remember { mutableStateOf(knownRooms.firstOrNull()?.first ?: "living_room") }
        var newUrl by remember { mutableStateOf("") }
        var newPrompt by remember { mutableStateOf("") }

        AlertDialog(
            onDismissRequest = { showAddCameraDialog = false },
            containerColor = MiColors.CardWhite,
            shape = RoundedCornerShape(24.dp),
            title = { Text("添加摄像头", fontWeight = FontWeight.SemiBold) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("新添加的摄像头默认关闭拾音，保护家庭语音隐私。", fontSize = 12.sp, color = MiColors.TextSecondary)
                    OutlinedTextField(
                        value = newName,
                        onValueChange = { newName = it },
                        label = { Text("名称") },
                        placeholder = { Text("如：玄关猫眼 / 书房摄像头") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (knownRooms.isNotEmpty()) {
                        Text("所属房间", fontSize = 12.sp, color = MiColors.TextSecondary)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            knownRooms.take(8).forEach { (rid, rname) ->
                                val selected = newRoomId == rid
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (selected) MiColors.BrandSoft else MiColors.CardSoft,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable { newRoomId = rid },
                                ) {
                                    Text(
                                        text = rname,
                                        fontSize = 13.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (selected) MiColors.Brand else MiColors.TextPrimary,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                    )
                                }
                            }
                        }
                    }
                    OutlinedTextField(
                        value = newUrl,
                        onValueChange = { newUrl = it },
                        label = { Text("局域网快照地址（可选）") },
                        placeholder = { Text("HTTP JPEG / go2rtc 地址") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = newPrompt,
                        onValueChange = { newPrompt = it.take(500) },
                        label = { Text("画面备注（可选）") },
                        placeholder = { Text("如：鞋柜上常放快递，镜子反光勿误报") },
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = newName.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                    onClick = {
                        val slug = "cam_${System.currentTimeMillis().toString().takeLast(6)}"
                        val spec = CameraSpec(
                            id = slug,
                            name = newName.trim(),
                            primaryRoom = newRoomId,
                            visibleRooms = listOf(newRoomId),
                            linkedDeviceIds = emptyList(),
                            audioMuted = true,
                            enabled = false, // New cameras stay unauthorized until resident enables
                            perceptionPrompt = newPrompt.trim().take(500),
                        )
                        onUpsertCamera(spec)
                        if (newUrl.isNotBlank()) {
                            onBindSnapshotUrl(slug, newUrl.trim())
                        }
                        inspectingCamId = slug
                        showAddCameraDialog = false
                    },
                ) { Text("添加") }
            },
            dismissButton = {
                TextButton(onClick = { showAddCameraDialog = false }) { Text("取消") }
            },
        )
    }

    // Focused Single-Camera Detail ModalBottomSheet
    inspectingCam?.let { cam ->
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val sheetScrollState = rememberScrollState()
        val health = cameraHub?.cameraHealthState(cam.id, cam) ?: CameraHealthState.OFFLINE_OR_IDLE
        val registeredUrls = remember(cameraHub, cam.id, previewTick) {
            cameraHub?.listRegisteredSnapshotUrls().orEmpty()
        }
        var urlDraft by remember(cam.id, registeredUrls) { mutableStateOf(registeredUrls[cam.id].orEmpty()) }
        var promptDraft by remember(cam.id, cam.perceptionPrompt) { mutableStateOf(cam.perceptionPrompt) }
        var showMaskEditor by remember(cam.id) { mutableStateOf(false) }
        var showConnectionSettings by remember(cam.id) { mutableStateOf(false) }
        var testingCapture by remember(cam.id) { mutableStateOf(false) }

        val roomLabel = roomNameMap[cam.primaryRoom] ?: cam.primaryRoom
        val streamStatusText = describeCameraFrameStatus(cam, health)
        val visionSub = when {
            !cam.enabled -> "关闭后不从此摄像头读取画面"
            cam.privacyMasks.isEmpty() -> "未设置遮挡，本机可分析完整画面"
            else -> "已设 ${cam.privacyMasks.size} 处遮挡，本机涂黑后再分析"
        }

        ModalBottomSheet(
            onDismissRequest = { inspectingCamId = null },
            sheetState = sheetState,
            containerColor = MiColors.CardWhite,
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(sheetScrollState)
                    .padding(bottom = 28.dp),
            ) {
                // 1. Header: Camera Name + Room + Actual Stream Status + Direct Connection Jump
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(cam.name, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = MiColors.TextPrimary)
                        Text("$roomLabel · $streamStatusText", fontSize = 13.sp, color = MiColors.TextSecondary)
                    }
                    if (health != CameraHealthState.ONLINE && cam.enabled) {
                        TextButton(
                            onClick = {
                                showConnectionSettings = true
                                scope.launch {
                                    kotlinx.coroutines.delay(90L)
                                    sheetScrollState.animateScrollTo(sheetScrollState.maxValue)
                                }
                            },
                        ) {
                            Text("查看接入设置", fontSize = 13.sp, color = MiColors.Brand, fontWeight = FontWeight.Medium)
                        }
                    }
                }

                // 2. Two Independent Switches (Vision & Mic) — unified 20dp sheet inset!
                MiListRow(
                    title = "允许管家使用画面",
                    subtitle = visionSub,
                    showChevron = false,
                    modifier = Modifier.padding(horizontal = 4.dp),
                    trailingContent = {
                        MiSwitch(
                            checked = cam.enabled,
                            onCheckedChange = { en -> onUpsertCamera(cam.copy(enabled = en)) },
                        )
                    },
                )
                MiInsetDivider(startIndent = 20.dp, endIndent = 20.dp)
                MiListRow(
                    title = "允许管家使用此摄像头的麦克风",
                    subtitle = if (cam.audioMuted) "已闭麦，不采集此机位声音" else "已允许拾音",
                    showChevron = false,
                    modifier = Modifier.padding(horizontal = 4.dp),
                    trailingContent = {
                        MiSwitch(
                            checked = !cam.audioMuted,
                            onCheckedChange = { allowMic -> onUpsertCamera(cam.copy(audioMuted = !allowMic)) },
                        )
                    },
                )
                MiInsetDivider(startIndent = 20.dp, endIndent = 20.dp)

                // 3. Privacy Mask Canvas Row
                MiListRow(
                    title = "设置画面遮挡",
                    subtitle = if (cam.privacyMasks.isEmpty()) "未设置隐私遮挡区域" else "已设置 ${cam.privacyMasks.size} 处涂黑区域",
                    trailingText = if (showMaskEditor) "收起" else "编辑",
                    trailingTextColor = MiColors.Brand,
                    showChevron = false,
                    modifier = Modifier.padding(horizontal = 4.dp),
                    onClick = { showMaskEditor = !showMaskEditor },
                )

                var livePreviewJpeg by remember(cam.id) { mutableStateOf<ByteArray?>(null) }
                if (showMaskEditor) {
                    val previewJpeg = livePreviewJpeg
                        ?: remember(cam.id, previewTick) {
                            cameraHub?.pipeline?.ringBuffer?.latestForCamera(cam.id)?.maskedJpegBytes
                        }
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                        key(cam.id) {
                            MiPrivacyMaskEditor(
                                cameraId = cam.id,
                                cameraName = cam.name,
                                existingMasks = cam.privacyMasks,
                                latestPreviewJpeg = previewJpeg,
                                onRefreshPreview = {
                                    scope.launch {
                                        val fresh = runCatching {
                                            com.miloco.app.HostRuntime.captureLiveCameraSnapshot(cam.id)
                                        }.getOrNull()
                                        if (fresh != null && fresh.isNotEmpty()) {
                                            livePreviewJpeg = fresh
                                            previewTick += 1L
                                            onToast("已刷新最新画面（${fresh.size / 1024} KB）")
                                        } else {
                                            previewTick += 1L
                                            onToast(
                                                if (cameraHub?.pipeline?.ringBuffer?.latestForCamera(cam.id) != null) {
                                                    "已刷新最新画面"
                                                } else {
                                                    "尚未收到该机位画面，请确认已开启授权且与摄像头在同一局域网"
                                                },
                                            )
                                        }
                                    }
                                },
                                onSaveMasks = { updatedMasks ->
                                    livePreviewJpeg = null
                                    onSaveMasks(cam.id, updatedMasks)
                                    previewTick += 1L
                                },
                            )
                        }
                    }
                }

                MiInsetDivider(startIndent = 20.dp, endIndent = 20.dp)

                // 4. Collapsible Connection & Recognition Settings (Physical Binding, Snapshot URL, Test Capture, Notes)
                MiListRow(
                    title = "接入与识别设置",
                    subtitle = if (urlDraft.isNotBlank()) "已配置局域网快照地址" else "配置快照地址、物理联动与画面备注",
                    modifier = Modifier.padding(horizontal = 4.dp),
                    trailingContent = {
                        MiVectorIcon(
                            glyph = if (showConnectionSettings) MiIconGlyph.CHEVRON_UP else MiIconGlyph.CHEVRON_DOWN,
                            tint = MiColors.TextMuted,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    onClick = { showConnectionSettings = !showConnectionSettings },
                )

                if (showConnectionSettings) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if ((cam.id.startsWith("cam_miot_") || cam.linkedDeviceIds.isNotEmpty()) && urlDraft.isBlank()) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MiColors.CardSoft,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = "已内置小米摄像头局域网直连（MISS + CS2）与本机硬件解码，开启上方「允许管家看画面」后即可直接抓拍与看图；如使用第三方相机也可在此填入局域网 HTTP 快照地址。",
                                    fontSize = 12.sp,
                                    lineHeight = 18.sp,
                                    color = MiColors.TextSecondary,
                                    modifier = Modifier.padding(12.dp),
                                )
                            }
                        }

                        if (cameraDevices.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("关联物理相机（镜头休眠时自动停采）", fontSize = 13.sp, color = MiColors.TextSecondary)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    cameraDevices.forEach { dev ->
                                        val linked = dev.id in cam.linkedDeviceIds || cam.id == dev.id
                                        Surface(
                                            shape = RoundedCornerShape(10.dp),
                                            color = if (linked) MiColors.BrandSoft else MiColors.CardSoft,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(10.dp))
                                                .clickable {
                                                    val nextLinked = if (dev.id in cam.linkedDeviceIds) {
                                                        cam.linkedDeviceIds - dev.id
                                                    } else {
                                                        cam.linkedDeviceIds + dev.id
                                                    }
                                                    onUpsertCamera(cam.copy(linkedDeviceIds = nextLinked))
                                                },
                                        ) {
                                            Text(
                                                text = dev.name,
                                                fontSize = 13.sp,
                                                fontWeight = if (linked) FontWeight.SemiBold else FontWeight.Normal,
                                                color = if (linked) MiColors.Brand else MiColors.TextPrimary,
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        OutlinedTextField(
                            value = urlDraft,
                            onValueChange = { urlDraft = it },
                            label = { Text("局域网快照地址") },
                            placeholder = { Text("http://.../snapshot.jpg") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = promptDraft,
                            onValueChange = { promptDraft = it.take(500) },
                            label = { Text("画面备注（${promptDraft.length}/500）") },
                            placeholder = { Text("如：鞋柜放快递、镜子反光勿误报") },
                            maxLines = 3,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            val canCapture = urlDraft.isNotBlank() ||
                                cam.id == "cam_living" ||
                                cam.id.startsWith("cam_miot_") ||
                                cam.linkedDeviceIds.isNotEmpty()
                            OutlinedButton(
                                enabled = !testingCapture && canCapture,
                                shape = RoundedCornerShape(12.dp),
                                onClick = {
                                    scope.launch {
                                        testingCapture = true
                                        val bytes = runCatching {
                                            if (urlDraft.isNotBlank()) {
                                                cameraHub?.testDraftSnapshotUrl(cam.id, urlDraft)
                                            } else {
                                                com.miloco.app.HostRuntime.captureLiveCameraSnapshot(cam.id)
                                            }
                                        }.getOrNull()
                                        if (bytes != null && bytes.isNotEmpty()) {
                                            livePreviewJpeg = bytes
                                        }
                                        previewTick += 1L
                                        testingCapture = false
                                        if (bytes != null && bytes.isNotEmpty()) {
                                            showMaskEditor = true
                                            onToast("测试抓拍成功（${bytes.size / 1024} KB）")
                                        } else {
                                            onToast("未能收到有效画面，请确认已开启授权且与摄像头在同一局域网")
                                        }
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            ) { Text(if (testingCapture) "抓拍中…" else "测试抓拍", color = MiColors.TextPrimary) }

                            Button(
                                colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                                shape = RoundedCornerShape(12.dp),
                                onClick = {
                                    onBindSnapshotUrl(cam.id, urlDraft)
                                    onUpsertCamera(cam.copy(perceptionPrompt = promptDraft.trim().take(500)))
                                    previewTick += 1L
                                },
                                modifier = Modifier.weight(1f),
                            ) { Text("保存设置") }
                        }
                    }
                }

                // 5. Destructive Action Safely Placed Last (Always available, even for the last camera, with confirmation)
                Spacer(Modifier.height(10.dp))
                MiInsetDivider(startIndent = 20.dp, endIndent = 20.dp)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { confirmingRemoveCam = cam }
                        .padding(horizontal = 20.dp, vertical = 16.dp),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Text("移除此摄像头", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = MiColors.Danger)
                }
            }
        }
    }

    // Main Overview: Separate Phone Sensors vs Home Camera Cloud Permissions clearly!
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        // Group 1: This Phone's Sensors (Separate foreground camera vs runtime ambient mic with honest lifetimes!)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MiSectionLabel("本机传感器")
            MiGroupCard {
                MiListRow(
                    title = "使用这部手机的摄像头",
                    subtitle = "仅在应用处于前台时采集，切到后台自动停采",
                    showChevron = false,
                    trailingContent = {
                        MiSwitch(
                            checked = localSensorsEnabled,
                            onCheckedChange = onToggleLocalSensors,
                        )
                    },
                )
                MiInsetDivider(startIndent = 16.dp)
                MiListRow(
                    title = "手机临时环境耳（桌面房间监听）",
                    subtitle = when {
                        perceptionPaused -> "感知休眠中，恢复感知后可开启"
                        hostMicEnabled -> "「${hostMicRoomName.ifBlank { "当前房间" }}」静默监听中 · 仅内存不落盘 · 必要时走本房音箱"
                        else -> "关闭 · 开启后把手机放桌面充当房间耳朵（家人聊天静默感知不插嘴）"
                    },
                    showChevron = false,
                    trailingContent = {
                        MiSwitch(
                            checked = hostMicEnabled && !perceptionPaused,
                            enabled = !perceptionPaused,
                            onCheckedChange = onToggleHostMic,
                        )
                    },
                )
            }
        }

        // Group 2: Home Cameras Cloud Permission (Honest mask disclosure!)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MiSectionLabel("家庭摄像头的云端权限")
            MiGroupCard {
                val cloudSub = when {
                    zeroEgress -> "当前为纯本地策略，云端看图已锁定关闭"
                    !allowKeyframeEgress -> "关闭：所有摄像头画面仅在本机分析"
                    unmaskedEnabledCams.isEmpty() && maskedEnabledCams.isNotEmpty() ->
                        "已开启：发送前会涂黑隐私区，不含声音"
                    unmaskedEnabledCams.isNotEmpty() ->
                        "已开启：${unmaskedEnabledCams.joinToString("、") { it.name }} 未设遮挡，将发送完整画面"
                    else -> "已开启：当前尚无已授权机位"
                }
                MiListRow(
                    title = "允许向云端发送摄像头画面",
                    subtitle = cloudSub,
                    showChevron = false,
                    trailingContent = {
                        MiSwitch(
                            checked = allowKeyframeEgress && !zeroEgress,
                            enabled = !zeroEgress,
                            onCheckedChange = { enable ->
                                if (enable) showCloudEgressConfirm = true else onToggleKeyframeEgress(false)
                            },
                        )
                    },
                )
            }
        }

        // Group 3: Home Cameras List (Clear honest 3-part status per camera, ZERO raw IDs!)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MiSectionLabel(
                text = "家庭摄像头 · ${cameras.size} 台",
                trailing = {
                    Text(
                        text = "添加",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = MiColors.Brand,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { showAddCameraDialog = true }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                },
            )
            MiGroupCard {
                if (cameras.isEmpty()) {
                    MiListRow(
                        title = "尚未添加摄像头",
                        subtitle = "点右上角添加局域网或米家摄像头",
                        onClick = { showAddCameraDialog = true },
                    )
                } else {
                    cameras.forEachIndexed { idx, cam ->
                        if (idx > 0) MiInsetDivider(startIndent = 16.dp)
                        val health = cameraHub?.cameraHealthState(cam.id, cam) ?: CameraHealthState.OFFLINE_OR_IDLE
                        val authText = if (cam.enabled) "已允许看画面" else "未授权"
                        val streamText = if (cam.enabled) describeCameraFrameStatus(cam, health) else null
                        val micText = if (cam.audioMuted) "已闭麦" else "已允许拾音"
                        val summary = listOfNotNull(authText, streamText, micText).joinToString(" · ")
                        MiListRow(
                            title = cam.name,
                            subtitle = summary,
                            onClick = { inspectingCamId = cam.id },
                        )
                    }
                }
            }
        }

        // Group 4: Frame Storage Summary (Clean single-line subtitle, zero orphan wrap!)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MiSectionLabel("画面存储")
            MiGroupCard {
                val mbUsed = keyframeCacheBytes / (1024.0 * 1024.0)
                MiListRow(
                    title = "保存在本机的画面",
                    subtitle = "已用 ${"%.1f".format(mbUsed)} MB，共 50 MB · 超出自动清理",
                    trailingText = "$keyframeCacheCount 张",
                    showChevron = false,
                )
            }
        }
    }
}
