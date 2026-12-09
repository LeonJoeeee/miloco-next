package com.miloco.app.ui

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.miloco.core.domain.HouseholdMemberProfile
import com.miloco.core.domain.HouseholdProfile
import com.miloco.core.domain.HouseholdWeatherSnapshot
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.RoomConnection
import java.io.File
import java.util.UUID
import kotlinx.coroutines.launch

private enum class ProfileSheetKind {
    MEMBERS,
    LAYOUT_AND_ROOMS,
    ROUTINES,
    DEVICE_PREFS,
    PETS_AND_CARE,
    EMERGENCY,
    CUSTOM_NOTES,
}

/**
 * Clean HyperOS / Material 3 "家庭档案" Directory:
 * - Zero raw textboxes or cramped vertical buttons on the overview;
 * - Sensitive emergency contacts show only "已填写 / 未填写" on the overview (never exposing phone numbers);
 * - Tapping any item opens a focused ModalBottomSheet where only modified fields show an active Save action.
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun MiHouseholdProfileSection(
    profile: HouseholdProfile,
    knownRoomNames: List<String>,
    weatherSnapshot: HouseholdWeatherSnapshot? = null,
    showLocationCard: Boolean = false,
    onSaveProfile: (HouseholdProfile) -> Unit,
    onSetLocationByCity: (suspend (String) -> Unit)? = null,
    onRequestCoarsePhoneLocation: (() -> Unit)? = null,
    onRefreshWeather: (suspend () -> Unit)? = null,
    onImportAvatarUri: suspend (Uri, String) -> String,
    onStartOnboardingInterview: () -> Unit = {},
    onToast: (String) -> Unit,
) {
    var activeSheet by remember { mutableStateOf<ProfileSheetKind?>(null) }
    var editingMember by remember { mutableStateOf<HouseholdMemberProfile?>(null) }
    var isNewMember by remember { mutableStateOf(false) }
    var showAddConnectionDialog by remember { mutableStateOf(false) }
    var editingRoomNoteName by remember { mutableStateOf<String?>(null) }
    var showDossierPreview by remember { mutableStateOf(false) }

    editingMember?.let { initial ->
        MemberProfileEditorDialog(
            initial = initial,
            isNew = isNewMember,
            onDismiss = { editingMember = null },
            onImportAvatarUri = onImportAvatarUri,
            onSave = { updated ->
                val nextList = if (isNewMember) {
                    profile.members + updated
                } else {
                    profile.members.map { if (it.id == updated.id) updated else it }
                }
                onSaveProfile(profile.copy(members = nextList))
                editingMember = null
                onToast("已保存成员：${updated.name}")
            },
            onDelete = if (isNewMember) null else {
                {
                    onSaveProfile(profile.copy(members = profile.members.filterNot { it.id == initial.id }))
                    editingMember = null
                    onToast("已移除成员：${initial.name}")
                }
            },
        )
    }

    if (showAddConnectionDialog) {
        var fromRoom by remember { mutableStateOf(knownRoomNames.firstOrNull() ?: "客厅") }
        var toRoom by remember { mutableStateOf(knownRoomNames.getOrNull(1) ?: "书房") }
        var note by remember { mutableStateOf("相邻连通") }
        AlertDialog(
            onDismissRequest = { showAddConnectionDialog = false },
            containerColor = MiColors.CardWhite,
            shape = RoundedCornerShape(24.dp),
            title = { Text("添加房间连通关系", fontWeight = FontWeight.SemiBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("帮助管家理解房间之间的动线关系，例如客厅与走廊相连。", fontSize = 13.sp, color = MiColors.TextSecondary)
                    if (knownRoomNames.isNotEmpty()) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            knownRoomNames.forEach { rn ->
                                val picked = fromRoom == rn || toRoom == rn
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (picked) MiColors.BrandSoft else MiColors.CardSoft,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable {
                                            if (fromRoom.isBlank() || (fromRoom != rn && toRoom == rn)) {
                                                fromRoom = rn
                                            } else if (fromRoom != rn) {
                                                toRoom = rn
                                            }
                                        },
                                ) {
                                    Text(
                                        text = rn,
                                        fontSize = 12.sp,
                                        fontWeight = if (picked) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (picked) MiColors.Brand else MiColors.TextPrimary,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    )
                                }
                            }
                        }
                    }
                    OutlinedTextField(value = fromRoom, onValueChange = { fromRoom = it }, label = { Text("房间 A") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = toRoom, onValueChange = { toRoom = it }, label = { Text("房间 B") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = note, onValueChange = { note = it }, label = { Text("连通说明（如：推拉门 / 走廊相连）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                Button(
                    enabled = fromRoom.isNotBlank() && toRoom.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                    onClick = {
                        val next = profile.roomConnections + RoomConnection(fromRoom.trim(), toRoom.trim(), note.trim())
                        onSaveProfile(profile.copy(roomConnections = next))
                        showAddConnectionDialog = false
                        onToast("已添加：${fromRoom.trim()} ↔ ${toRoom.trim()}")
                    },
                ) { Text("添加") }
            },
            dismissButton = {
                TextButton(onClick = { showAddConnectionDialog = false }) { Text("取消") }
            },
        )
    }

    editingRoomNoteName?.let { rName ->
        var draftNote by remember(rName) { mutableStateOf(profile.roomNotes[rName].orEmpty()) }
        AlertDialog(
            onDismissRequest = { editingRoomNoteName = null },
            containerColor = MiColors.CardWhite,
            shape = RoundedCornerShape(24.dp),
            title = { Text("「$rName」备注与开关对应", fontWeight = FontWeight.SemiBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "例如：三开开关左键吸顶灯、中键灯带、右键射灯，方便管家准确控制对应按键。",
                        fontSize = 13.sp,
                        color = MiColors.TextSecondary,
                    )
                    OutlinedTextField(
                        value = draftNote,
                        onValueChange = { draftNote = it },
                        label = { Text("房间备注") },
                        minLines = 3,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                    onClick = {
                        val nextMap = LinkedHashMap(profile.roomNotes)
                        if (draftNote.isBlank()) nextMap.remove(rName) else nextMap[rName] = draftNote.trim()
                        onSaveProfile(profile.copy(roomNotes = nextMap))
                        editingRoomNoteName = null
                        onToast("已更新「$rName」备注")
                    },
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { editingRoomNoteName = null }) { Text("取消") }
            },
        )
    }

    if (showDossierPreview) {
        val md = profile.renderMarkdownForPrompt().ifBlank { "尚未填写家庭档案。填写后，管家会在对话与看护中参考这些信息。" }
        AlertDialog(
            onDismissRequest = { showDossierPreview = false },
            containerColor = MiColors.CardWhite,
            shape = RoundedCornerShape(24.dp),
            title = { Text("管家可参考的档案", fontWeight = FontWeight.SemiBold) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(md, fontSize = 13.sp, lineHeight = 20.sp, color = MiColors.TextPrimary)
                }
            },
            confirmButton = {
                TextButton(onClick = { showDossierPreview = false }) { Text("关闭", color = MiColors.Brand) }
            },
        )
    }

    // Focused Sheets for Directory Items
    activeSheet?.let { kind ->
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
                when (kind) {
                    ProfileSheetKind.MEMBERS -> {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text("成员与常客", fontSize = 19.sp, fontWeight = FontWeight.SemiBold, color = MiColors.TextPrimary)
                            Text("记录称呼、角色、作息偏好与可选本地照片（照片仅存于本机）。", fontSize = 13.sp, color = MiColors.TextSecondary)
                        }
                        if (profile.members.isEmpty()) {
                            Text(
                                text = "尚未添加成员。",
                                fontSize = 14.sp,
                                color = MiColors.TextSecondary,
                                modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                            )
                        } else {
                            profile.members.forEachIndexed { idx, member ->
                                if (idx > 0) MiInsetDivider(startIndent = 20.dp, endIndent = 20.dp)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            isNewMember = false
                                            editingMember = member
                                        }
                                        .padding(horizontal = 20.dp, vertical = 12.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    MemberAvatarCircle(
                                        avatarPath = member.avatarPath,
                                        fallbackChar = member.name.firstOrNull()?.toString() ?: "家",
                                    )
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        val titleStr = listOf(
                                            member.name.ifBlank { "未命名成员" },
                                            member.nickname.takeIf { it.isNotBlank() }?.let { "($it)" },
                                        ).filterNotNull().joinToString(" ")
                                        Text(titleStr, fontSize = 16.sp, fontWeight = FontWeight.Medium, color = MiColors.TextPrimary)
                                        val sub = listOfNotNull(
                                            roleLabelZh(member.role),
                                            member.bio.takeIf { it.isNotBlank() },
                                        ).joinToString(" · ")
                                        Text(sub, fontSize = 13.sp, color = MiColors.TextSecondary, maxLines = 2)
                                    }
                                    MiVectorIcon(MiIconGlyph.CHEVRON_RIGHT, MiColors.TextMuted, Modifier.size(18.dp))
                                }
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        Button(
                            onClick = {
                                isNewMember = true
                                editingMember = HouseholdMemberProfile(
                                    id = "m_${UUID.randomUUID().toString().take(6)}",
                                    name = "",
                                )
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp),
                        ) {
                            Text("添加成员", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        }
                    }

                    ProfileSheetKind.LAYOUT_AND_ROOMS -> {
                        var layoutDraft by remember(profile.homeLayoutSummary) { mutableStateOf(profile.homeLayoutSummary) }
                        val layoutChanged = layoutDraft.trim() != profile.homeLayoutSummary.trim()
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Text("户型与房间", fontSize = 19.sp, fontWeight = FontWeight.SemiBold, color = MiColors.TextPrimary)

                            OutlinedTextField(
                                value = layoutDraft,
                                onValueChange = { layoutDraft = it },
                                label = { Text("户型概况") },
                                placeholder = { Text("如：三室两厅一厨一阳、南北通透") },
                                maxLines = 3,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            if (layoutChanged) {
                                Button(
                                    onClick = {
                                        onSaveProfile(profile.copy(homeLayoutSummary = layoutDraft.trim()))
                                        onToast("已保存户型概况")
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text("保存户型概况") }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("房间连通关系", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = MiColors.TextPrimary)
                                TextButton(onClick = { showAddConnectionDialog = true }) {
                                    Text("添加", color = MiColors.Brand, fontWeight = FontWeight.Medium)
                                }
                            }
                            if (profile.roomConnections.isEmpty()) {
                                Text("暂未设置房间连通关系。", fontSize = 13.sp, color = MiColors.TextSecondary)
                            } else {
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    profile.roomConnections.forEachIndexed { idx, conn ->
                                        Surface(
                                            shape = RoundedCornerShape(10.dp),
                                            color = MiColors.CardSoft,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(10.dp))
                                                .clickable {
                                                    val next = profile.roomConnections.filterIndexed { i, _ -> i != idx }
                                                    onSaveProfile(profile.copy(roomConnections = next))
                                                    onToast("已移除：${conn.fromRoom} ↔ ${conn.toRoom}")
                                                },
                                        ) {
                                            Text(
                                                "${conn.fromRoom} ↔ ${conn.toRoom} ×",
                                                fontSize = 13.sp,
                                                color = MiColors.TextPrimary,
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                            )
                                        }
                                    }
                                }
                            }

                            Text("各房间备注与多键开关对应", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = MiColors.TextPrimary)
                            val allRooms = (knownRoomNames + profile.roomNotes.keys).distinct()
                            if (allRooms.isEmpty()) {
                                Text("同步设备后可按房间编辑多键开关映射。", fontSize = 13.sp, color = MiColors.TextSecondary)
                            } else {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(MiColors.CardSoft),
                                ) {
                                    allRooms.forEachIndexed { idx, rName ->
                                        if (idx > 0) MiInsetDivider(startIndent = 16.dp)
                                        val note = profile.roomNotes[rName].orEmpty()
                                        MiListRow(
                                            title = rName,
                                            subtitle = note.ifBlank { "未填写备注" },
                                            onClick = { editingRoomNoteName = rName },
                                        )
                                    }
                                }
                            }
                        }
                    }

                    ProfileSheetKind.ROUTINES -> {
                        SingleTextProfileSheet(
                            title = "作息与免打扰",
                            helper = "例如：工作日 7:30 起床、23:30 睡；每周三上午阿姨来保洁。",
                            initialValue = profile.dailyRoutines,
                            onSave = { v ->
                                onSaveProfile(profile.copy(dailyRoutines = v))
                                activeSheet = null
                                onToast("已保存作息与免打扰")
                            },
                        )
                    }

                    ProfileSheetKind.DEVICE_PREFS -> {
                        SingleTextProfileSheet(
                            title = "设备使用偏好",
                            helper = "例如：书房路由器插座不要自动断电；夜间空调偏好 25–26°C。此处仅作为管家参考，不等同于硬件断电保护。",
                            initialValue = profile.deviceProtectionRules,
                            onSave = { v ->
                                onSaveProfile(profile.copy(deviceProtectionRules = v))
                                activeSheet = null
                                onToast("已保存设备使用偏好")
                            },
                        )
                    }

                    ProfileSheetKind.PETS_AND_CARE -> {
                        SingleTextProfileSheet(
                            title = "宠物与照护",
                            helper = "例如：家有猫咪，夜间客厅轻微走动不报异常；老人起夜优先开过道低亮夜灯。",
                            initialValue = profile.petsAndCareNotes,
                            onSave = { v ->
                                onSaveProfile(profile.copy(petsAndCareNotes = v))
                                activeSheet = null
                                onToast("已保存宠物与照护说明")
                            },
                        )
                    }

                    ProfileSheetKind.EMERGENCY -> {
                        SingleTextProfileSheet(
                            title = "紧急联系人与应急安排",
                            helper = "仅在应急提示时向你或家人展示参考信息，系统不会自动拨打电话。",
                            initialValue = profile.emergencyContacts,
                            onSave = { v ->
                                onSaveProfile(profile.copy(emergencyContacts = v))
                                activeSheet = null
                                onToast("已保存应急信息")
                            },
                        )
                    }

                    ProfileSheetKind.CUSTOM_NOTES -> {
                        SingleTextProfileSheet(
                            title = "其他家庭备注",
                            helper = "记录其他希望管家长期记住的家庭信息。",
                            initialValue = profile.customNotes,
                            onSave = { v ->
                                onSaveProfile(profile.copy(customNotes = v))
                                activeSheet = null
                                onToast("已保存其他家庭备注")
                            },
                        )
                    }
                }
            }
        }
    }

    val hasProfileContent = profile.members.isNotEmpty() ||
        profile.homeLayoutSummary.isNotBlank() ||
        profile.roomConnections.isNotEmpty() ||
        profile.roomNotes.isNotEmpty() ||
        profile.dailyRoutines.isNotBlank() ||
        profile.deviceProtectionRules.isNotBlank() ||
        profile.petsAndCareNotes.isNotBlank() ||
        profile.emergencyContacts.isNotBlank() ||
        profile.customNotes.isNotBlank()

    // Clean Directory Overview (ZERO raw textboxes, ZERO crushed buttons, ZERO exposed contacts!)
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        // Conversational Onboarding & Full Preview (only show preview once profile has content!)
        MiGroupCard {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onStartOnboardingInterview,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MiColors.Brand,
                        contentColor = MiColors.OnBrand,
                    ),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("通过对话填写", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                }
                Text(
                    text = "用几句聊天记录家庭情况，也可直接点下方项目单独填写。",
                    fontSize = 12.sp,
                    color = MiColors.TextSecondary,
                )
            }
            if (hasProfileContent) {
                MiInsetDivider(startIndent = 16.dp)
                MiListRow(
                    title = "管家已记住哪些家庭信息",
                    subtitle = "核对已生效的家庭档案总览",
                    onClick = { showDossierPreview = true },
                )
            }
        }

        // Group 1: Members & Home Layout
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MiSectionLabel("成员与房屋")
            MiGroupCard {
                val membersSummary = if (profile.members.isEmpty()) {
                    "供管家识别与称呼"
                } else {
                    profile.members.joinToString("、") { it.name.ifBlank { "未命名" } }
                }
                MiListRow(
                    title = "成员与常客",
                    subtitle = membersSummary,
                    trailingText = if (profile.members.isNotEmpty()) "${profile.members.size} 位" else null,
                    onClick = { activeSheet = ProfileSheetKind.MEMBERS },
                )
                MiInsetDivider(startIndent = 16.dp)
                val layoutSub = buildList {
                    if (knownRoomNames.isNotEmpty()) add("已同步 ${knownRoomNames.size} 个房间")
                    if (profile.homeLayoutSummary.isNotBlank()) add(profile.homeLayoutSummary.lineSequence().first())
                    if (profile.roomConnections.isNotEmpty()) add("${profile.roomConnections.size} 处房间连通")
                    if (profile.roomNotes.isNotEmpty()) add("${profile.roomNotes.size} 间开关备注")
                }.joinToString(" · ").takeIf { it.isNotEmpty() }
                MiListRow(
                    title = "户型与房间",
                    subtitle = layoutSub,
                    onClick = { activeSheet = ProfileSheetKind.LAYOUT_AND_ROOMS },
                )
            }
        }

        // Group 2: Living Facts, Device Preferences & Care (distinct from House Rules!)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MiSectionLabel("日常习惯与偏好")
            MiGroupCard {
                MiListRow(
                    title = "生活作息",
                    subtitle = firstSummaryLineOrNull(profile.dailyRoutines) ?: "常用起床、就寝等作息规律",
                    onClick = { activeSheet = ProfileSheetKind.ROUTINES },
                )
                MiInsetDivider(startIndent = 16.dp)
                MiListRow(
                    title = "设备使用偏好",
                    subtitle = firstSummaryLineOrNull(profile.deviceProtectionRules),
                    onClick = { activeSheet = ProfileSheetKind.DEVICE_PREFS },
                )
                MiInsetDivider(startIndent = 16.dp)
                MiListRow(
                    title = "宠物与照护",
                    subtitle = firstSummaryLineOrNull(profile.petsAndCareNotes),
                    onClick = { activeSheet = ProfileSheetKind.PETS_AND_CARE },
                )
            }
        }

        // Group 3: Emergency & Extra Notes (Privacy-safe: never exposes contact phone numbers on overview!)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MiSectionLabel("应急与备忘")
            MiGroupCard {
                MiListRow(
                    title = "紧急联系人与应急安排",
                    subtitle = if (profile.emergencyContacts.isNotBlank()) "已填写（点开查看或修改）" else null,
                    onClick = { activeSheet = ProfileSheetKind.EMERGENCY },
                )
                MiInsetDivider(startIndent = 16.dp)
                MiListRow(
                    title = "其他家庭备注",
                    subtitle = firstSummaryLineOrNull(profile.customNotes),
                    onClick = { activeSheet = ProfileSheetKind.CUSTOM_NOTES },
                )
            }
        }
    }
}

@Composable
private fun SingleTextProfileSheet(
    title: String,
    helper: String,
    initialValue: String,
    onSave: (String) -> Unit,
) {
    var draft by remember(initialValue) { mutableStateOf(initialValue) }
    val changed = draft.trim() != initialValue.trim()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(title, fontSize = 19.sp, fontWeight = FontWeight.SemiBold, color = MiColors.TextPrimary)
        Text(helper, fontSize = 13.sp, lineHeight = 19.sp, color = MiColors.TextSecondary)
        OutlinedTextField(
            value = draft,
            onValueChange = { draft = it },
            placeholder = { Text("输入内容…") },
            minLines = 3,
            maxLines = 6,
            modifier = Modifier.fillMaxWidth(),
        )
        if (changed) {
            Button(
                onClick = { onSave(draft.trim()) },
                colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("保存", fontSize = 15.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}

private fun firstSummaryLineOrNull(text: String): String? =
    text.trim().lineSequence().firstOrNull()?.takeIf { it.isNotBlank() }

@Composable
private fun MemberAvatarCircle(avatarPath: String?, fallbackChar: String) {
    val bmp = remember(avatarPath) {
        if (!avatarPath.isNullOrBlank() && File(avatarPath).isFile) {
            runCatching { BitmapFactory.decodeFile(avatarPath)?.asImageBitmap() }.getOrNull()
        } else {
            null
        }
    }
    if (bmp != null) {
        Image(
            bitmap = bmp,
            contentDescription = "成员头像",
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(44.dp)
                .clip(CircleShape),
        )
    } else {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(CircleShape)
                .background(MiColors.BrandSoft),
            contentAlignment = Alignment.Center,
        ) {
            Text(fallbackChar, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = MiColors.Brand)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MemberProfileEditorDialog(
    initial: HouseholdMemberProfile,
    isNew: Boolean,
    onDismiss: () -> Unit,
    onImportAvatarUri: suspend (Uri, String) -> String,
    onSave: (HouseholdMemberProfile) -> Unit,
    onDelete: (() -> Unit)?,
) {
    var name by remember(initial.id) { mutableStateOf(initial.name) }
    var nickname by remember(initial.id) { mutableStateOf(initial.nickname) }
    var role by remember(initial.id) { mutableStateOf(initial.role) }
    var bio by remember(initial.id) { mutableStateOf(initial.bio) }
    var linkedDevice by remember(initial.id) { mutableStateOf(initial.linkedDeviceTag) }
    var avatarPath by remember(initial.id) { mutableStateOf(initial.avatarPath) }
    var avatarStatus by remember { mutableStateOf<String?>(null) }

    val scope = rememberCoroutineScope()
    val photoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                runCatching { onImportAvatarUri(uri, initial.id) }
                    .onSuccess { savedPath ->
                        avatarPath = savedPath
                        avatarStatus = "照片已保存在本机私有目录"
                    }
                    .onFailure { avatarStatus = "导入失败：${it.message}" }
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MiColors.CardWhite,
        shape = RoundedCornerShape(24.dp),
        title = { Text(if (isNew) "添加家庭成员" else "编辑成员", fontWeight = FontWeight.SemiBold) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MemberAvatarCircle(avatarPath = avatarPath, fallbackChar = name.firstOrNull()?.toString() ?: "家")
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        OutlinedButton(
                            shape = RoundedCornerShape(12.dp),
                            onClick = {
                                photoPicker.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                                )
                            },
                        ) { Text(if (avatarPath == null) "选择本地照片" else "更换照片", fontSize = 13.sp, color = MiColors.TextPrimary) }
                        avatarStatus?.let { Text(it, fontSize = 11.sp, color = MiColors.Brand) }
                    }
                }
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("姓名") }, placeholder = { Text("如：爸爸 / 小明") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = nickname, onValueChange = { nickname = it }, label = { Text("称呼（可选）") }, placeholder = { Text("如：爸爸 / 妈妈") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Text("成员角色", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = MiColors.TextSecondary)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        MemberRole.ADMIN to "管理员",
                        MemberRole.MEMBER to "成年家人",
                        MemberRole.CHILD to "儿童",
                        MemberRole.GUEST to "访客",
                    ).forEach { (r, label) ->
                        val picked = role == r
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (picked) MiColors.BrandSoft else MiColors.CardSoft,
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { role = r },
                        ) {
                            Text(
                                text = label,
                                fontSize = 13.sp,
                                fontWeight = if (picked) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (picked) MiColors.Brand else MiColors.TextPrimary,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = bio,
                    onValueChange = { bio = it },
                    label = { Text("习惯与偏好（可选）") },
                    placeholder = { Text("如：常在书房办公、空调不低于 25°C") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (initial.preferences.isNotEmpty()) {
                    Text("已采纳的画像偏好 · 仅成年App", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = MiColors.TextSecondary)
                    initial.preferences.forEach { preference ->
                        Text(preference, fontSize = 14.sp, color = MiColors.TextPrimary)
                    }
                }
                OutlinedTextField(
                    value = linkedDevice,
                    onValueChange = { linkedDevice = it },
                    label = { Text("关联手机名称（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                enabled = name.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                onClick = {
                    onSave(
                        initial.copy(
                            name = name.trim(),
                            nickname = nickname.trim(),
                            role = role,
                            avatarPath = avatarPath,
                            bio = bio.trim(),
                            linkedDeviceTag = linkedDevice.trim(),
                        ),
                    )
                },
            ) { Text("保存") }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (onDelete != null) {
                    TextButton(onClick = onDelete) { Text("移除", color = MiColors.Danger) }
                }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        },
    )
}

private fun roleLabelZh(role: MemberRole): String = when (role) {
    MemberRole.ADMIN -> "管理员"
    MemberRole.MEMBER -> "成年家人"
    MemberRole.CHILD -> "儿童"
    MemberRole.GUEST -> "访客"
}
