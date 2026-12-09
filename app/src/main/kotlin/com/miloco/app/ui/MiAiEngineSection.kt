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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.miloco.app.ButlerBrainSource
import com.miloco.app.CuratedCloudModelCatalog
import com.miloco.app.GatewayProbeResult
import com.miloco.core.domain.CloudGatewayProfile
import com.miloco.core.domain.DecisionTrace
import com.miloco.core.domain.DisturbanceSensitivity
import com.miloco.core.domain.TokenBillingSummary
import com.miloco.core.inference.BuiltInModelCatalog
import com.miloco.core.inference.GatewayPreflightProber
import com.miloco.core.inference.LocalModelPackKind
import com.miloco.core.inference.LocalModelPackSpec
import com.miloco.core.inference.ModelDownloadProgress
import com.miloco.core.inference.NativeAcceleratorPreference
import com.miloco.core.inference.NativeHardwareProfile
import com.miloco.core.inference.VerifiedModelPackStatus

private enum class ButlerSettingsSheet {
    PERCEPTION,
    DIALOGUE,
    CLOUD_MODEL_PICKER,
    LOCAL_DIALOGUE_PICKER,
    EFFORT,
    SENSITIVITY,
    GATEWAY,
    LOCAL_MODELS,
    BILLING,
    COMPUTE,
}

/**
 * Progressive-disclosure HyperOS / Material 3 "管家设置":
 * - First screen shows 3 calm grouped cards ("管家如何工作", "模型与连接", "高级"), answering every real resident
 *   question in seconds without exposing raw GGUF filenames, gateway IPs, API keys, or Prefill/KV jargon;
 * - Every underlying capability (System 1/2 models, multi-profile anti-phishing gateway, draft connection test,
 *   local model download/verify/assign/delete, billing breakdown, NPU/GPU/CPU selector, Engineering Workbench)
 *   lives cleanly inside focused ModalBottomSheets with WCAG-compliant Light & Dark contrast.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun MiAiEngineSection(
    hardwareProfile: NativeHardwareProfile?,
    brainSource: ButlerBrainSource,
    selectedCloudModel: String,
    selectedLocalPackId: String?,
    selectedSystem1PackId: String? = null,
    reasoningEffortPref: String = "auto",
    disturbanceSensitivity: DisturbanceSensitivity = DisturbanceSensitivity.BALANCED,
    jevGateEnabled: Boolean,
    cloudFallbackToLocal: Boolean,
    accelPreference: NativeAcceleratorPreference,
    verifiedPacks: List<VerifiedModelPackStatus>,
    activeDownload: ModelDownloadProgress?,
    gatewayUrlInitial: String,
    hasGatewayKey: Boolean,
    gatewayProfiles: List<CloudGatewayProfile> = emptyList(),
    activeGatewayProfileId: String = "default",
    billingSummary: TokenBillingSummary? = null,
    recentDecisionTraces: List<DecisionTrace> = emptyList(),
    onOpenEngineeringSheet: ((EngineeringInspectorTab) -> Unit)? = null,
    onRefreshHw: () -> Unit,
    onSelectBrainSource: (ButlerBrainSource) -> Unit,
    onSelectCloudModel: (String) -> Unit,
    onSelectLocalPackId: (String) -> Unit,
    onSelectSystem1PackId: (String) -> Unit = {},
    onSelectReasoningEffort: (String) -> Unit = {},
    onSelectDisturbanceSensitivity: (DisturbanceSensitivity) -> Unit = {},
    onToggleJevGate: (Boolean) -> Unit,
    onToggleCloudFallbackToLocal: (Boolean) -> Unit,
    onSelectAccelPreference: (NativeAcceleratorPreference) -> Unit,
    onDownloadPack: (LocalModelPackSpec) -> Unit,
    onDeletePack: (String) -> Unit,
    onProbeGateway: (url: String, key: String, onResult: (GatewayProbeResult) -> Unit) -> Unit,
    onSaveGateway: (url: String, key: String) -> Unit,
    onSwitchGatewayProfile: (String) -> Unit = {},
    onSaveNewGatewayProfile: (name: String, url: String, key: String) -> Unit = { _, _, _ -> },
    onDeleteGatewayProfile: (String) -> Unit = {},
) {
    var activeSheet by remember { mutableStateOf<ButlerSettingsSheet?>(null) }
    var showNewProfileDialog by remember { mutableStateOf(false) }

    val installedGgufPacks = remember(verifiedPacks) {
        verifiedPacks.filter {
            it.kind == LocalModelPackKind.LOCAL_BUTLER_GGUF || it.kind == LocalModelPackKind.JEV_GATE_GGUF
        }
    }
    val selectedS1Spec = remember(selectedSystem1PackId, hardwareProfile) {
        BuiltInModelCatalog.ALL_CURATED_PACKS.firstOrNull { it.packId == selectedSystem1PackId }
            ?: BuiltInModelCatalog.ALL_CURATED_PACKS.firstOrNull { it.fileName == hardwareProfile?.loadedJevModelFile }
    }
    val selectedS2LocalSpec = remember(selectedLocalPackId, hardwareProfile) {
        BuiltInModelCatalog.ALL_CURATED_PACKS.firstOrNull { it.packId == selectedLocalPackId }
            ?: BuiltInModelCatalog.ALL_CURATED_PACKS.firstOrNull { it.fileName == hardwareProfile?.loadedButlerModelFile }
    }
    val cloudModelLabel = remember(selectedCloudModel) {
        CuratedCloudModelCatalog.OPTIONS.firstOrNull { it.modelId == selectedCloudModel }?.displayName
            ?: selectedCloudModel
    }
    val activeGatewayName = remember(gatewayProfiles, activeGatewayProfileId, hasGatewayKey) {
        gatewayProfiles.firstOrNull { it.profileId == activeGatewayProfileId }?.name
            ?: if (hasGatewayKey) "已配置" else "未配置"
    }
    val effortLabel = when (reasoningEffortPref) {
        "low" -> "快速"
        "medium" -> "均衡"
        "high" -> "深入"
        else -> "自动"
    }
    val sensitivityLabel = when (disturbanceSensitivity) {
        DisturbanceSensitivity.QUIET -> "安静"
        DisturbanceSensitivity.BALANCED -> "均衡"
        DisturbanceSensitivity.PROACTIVE -> "主动"
    }
    val accelPrefLabel = when (accelPreference) {
        NativeAcceleratorPreference.AUTO_BEST -> "自动"
        NativeAcceleratorPreference.HEXAGON_NPU -> "Hexagon NPU"
        NativeAcceleratorPreference.ADRENO_GPU -> "Adreno GPU"
        NativeAcceleratorPreference.CUDA_GPU -> "CUDA GPU"
        NativeAcceleratorPreference.CPU_ONLY -> "仅 CPU"
    }
    val currentAccelShort = formatCompactAndroidAccelerator(hardwareProfile?.activeAccelerator)

    if (showNewProfileDialog) {
        var profName by remember { mutableStateOf("") }
        var profUrl by remember { mutableStateOf(gatewayUrlInitial) }
        var profKey by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showNewProfileDialog = false },
            containerColor = MiColors.CardWhite,
            shape = RoundedCornerShape(24.dp),
            title = { Text("新建云端连接", fontWeight = FontWeight.SemiBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("可保存多套网关配置并随时切换，密钥均独立加密保存。", fontSize = 13.sp, color = MiColors.TextSecondary)
                    OutlinedTextField(value = profName, onValueChange = { profName = it }, label = { Text("连接名称") }, placeholder = { Text("如：家庭网关 / 官方直连") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = profUrl, onValueChange = { profUrl = it }, label = { Text("服务地址") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = profKey, onValueChange = { profKey = it }, label = { Text("API Key") }, visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                Button(
                    enabled = profName.isNotBlank() && profUrl.isNotBlank() && profKey.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                    onClick = {
                        onSaveNewGatewayProfile(profName.trim(), profUrl.trim(), profKey.trim())
                        showNewProfileDialog = false
                    },
                ) { Text("保存并启用") }
            },
            dismissButton = {
                TextButton(onClick = { showNewProfileDialog = false }) { Text("取消") }
            },
        )
    }

    // Focused ModalBottomSheets for each setting row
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
                    ButlerSettingsSheet.PERCEPTION -> {
                        SheetTitle("日常感知", "决定家里发生声音、画面或设备变化时，由什么判断是否需要管家回应。")
                        Column(modifier = Modifier.selectableGroup()) {
                            MiRadioRow(
                                title = "基础规则",
                                subtitle = "不加载感知模型，保持物理安防与手动对话响应",
                                selected = !jevGateEnabled,
                                onSelect = { onToggleJevGate(false) },
                            )
                            MiInsetDivider(startIndent = 20.dp, endIndent = 20.dp)
                            MiRadioRow(
                                title = "本地模型判断",
                                subtitle = "在本机理解环境变化、睡眠免打扰与静默记忆",
                                selected = jevGateEnabled,
                                onSelect = { onToggleJevGate(true) },
                            )
                        }
                        if (jevGateEnabled) {
                            Spacer(Modifier.height(12.dp))
                            SheetSubHeading("本地感知模型")
                            if (installedGgufPacks.isEmpty()) {
                                Text(
                                    text = "尚未下载可用本地模型，将暂时按基础规则运行。",
                                    fontSize = 13.sp,
                                    color = MiColors.TextSecondary,
                                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                                )
                                TextButton(
                                    onClick = { activeSheet = ButlerSettingsSheet.LOCAL_MODELS },
                                    modifier = Modifier.padding(horizontal = 12.dp),
                                ) {
                                    Text("前往下载本地模型", color = MiColors.Brand, fontWeight = FontWeight.Medium)
                                }
                            } else {
                                Column(modifier = Modifier.selectableGroup()) {
                                    installedGgufPacks.forEachIndexed { idx, pack ->
                                        if (idx > 0) MiInsetDivider(startIndent = 20.dp, endIndent = 20.dp)
                                        val spec = BuiltInModelCatalog.ALL_CURATED_PACKS.firstOrNull { it.packId == pack.packId }
                                        val friendlyTitle = formatFriendlyPackTitle(spec, pack.packId)
                                        val isCurrent = (selectedSystem1PackId != null && selectedSystem1PackId == pack.packId) ||
                                            (selectedSystem1PackId == null && hardwareProfile?.loadedJevModelFile == spec?.fileName)
                                        val isLoaded = hardwareProfile?.loadedJevModelFile == spec?.fileName ||
                                            hardwareProfile?.loadedButlerModelFile == spec?.fileName
                                        val sub = buildList {
                                            if (spec?.packId == BuiltInModelCatalog.GEMMA4_E4B_OMNI_Q4_0.packId) add("支持音频与视觉")
                                            if (isLoaded) add("当前已加载")
                                        }.joinToString(" · ").ifEmpty { spec?.description }
                                        MiRadioRow(
                                            title = friendlyTitle,
                                            subtitle = sub,
                                            selected = isCurrent,
                                            onSelect = { onSelectSystem1PackId(pack.packId) },
                                        )
                                    }
                                }
                            }
                        }
                    }

                    ButlerSettingsSheet.DIALOGUE -> {
                        SheetTitle("对话处理位置", "选择日常对话与复杂任务由家庭主机还是云端服务处理。")
                        Column(modifier = Modifier.selectableGroup()) {
                            MiRadioRow(
                                title = "在家庭主机处理",
                                subtitle = "对话内容保留在家庭主机内，依赖已下载的本地模型",
                                selected = brainSource == ButlerBrainSource.LOCAL_GGUF,
                                onSelect = {
                                    if (brainSource != ButlerBrainSource.LOCAL_GGUF) {
                                        onSelectBrainSource(ButlerBrainSource.LOCAL_GGUF)
                                    }
                                },
                            )
                            MiInsetDivider(startIndent = 20.dp, endIndent = 20.dp)
                            MiRadioRow(
                                title = "使用云端服务",
                                subtitle = "通过「$activeGatewayName」处理对话文字与设备摘要",
                                selected = brainSource == ButlerBrainSource.CLOUD_GATEWAY,
                                onSelect = {
                                    if (brainSource != ButlerBrainSource.CLOUD_GATEWAY) {
                                        onSelectBrainSource(ButlerBrainSource.CLOUD_GATEWAY)
                                    }
                                },
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        MiInsetDivider(startIndent = 20.dp, endIndent = 20.dp)
                        if (brainSource == ButlerBrainSource.LOCAL_GGUF) {
                            val localLabel = selectedS2LocalSpec?.let { formatShortModelLabel(it.fileName) } ?: "未选择"
                            MiListRow(
                                title = "本机对话模型",
                                subtitle = if (installedGgufPacks.isEmpty()) "需先下载本地模型" else "点击切换当前使用的本地模型",
                                trailingText = localLabel,
                                onClick = {
                                    activeSheet = if (installedGgufPacks.isEmpty()) {
                                        ButlerSettingsSheet.LOCAL_MODELS
                                    } else {
                                        ButlerSettingsSheet.LOCAL_DIALOGUE_PICKER
                                    }
                                },
                            )
                        } else {
                            MiListRow(
                                title = "当前云端模型",
                                subtitle = "点击选择或更换云端模型",
                                trailingText = cloudModelLabel,
                                onClick = { activeSheet = ButlerSettingsSheet.CLOUD_MODEL_PICKER },
                            )
                            MiInsetDivider(startIndent = 20.dp, endIndent = 20.dp)
                            if (installedGgufPacks.isEmpty()) {
                                MiListRow(
                                    title = "断网时由本机接管",
                                    subtitle = "需先下载本地对话模型才可启用离线接管",
                                    trailingText = "去下载",
                                    trailingTextColor = MiColors.Brand,
                                    onClick = { activeSheet = ButlerSettingsSheet.LOCAL_MODELS },
                                )
                            } else {
                                val fallbackModel = selectedS2LocalSpec?.let { formatShortModelLabel(it.fileName) }
                                    ?: formatShortModelLabel(installedGgufPacks.first().packId)
                                MiListRow(
                                    title = "断网时由本机接管",
                                    subtitle = if (cloudFallbackToLocal) "已就绪 · 断网时改用 $fallbackModel" else "关闭 · 断网时仅暂停云端对话",
                                    showChevron = false,
                                    trailingContent = {
                                        MiSwitch(
                                            checked = cloudFallbackToLocal,
                                            onCheckedChange = onToggleCloudFallbackToLocal,
                                        )
                                    },
                                )
                            }
                        }
                    }

                    ButlerSettingsSheet.CLOUD_MODEL_PICKER -> {
                        SheetTitle("选择云端模型", "通过「$activeGatewayName」调用，切换后会重新载入管家会话引擎。")
                        Column(modifier = Modifier.selectableGroup()) {
                            CuratedCloudModelCatalog.OPTIONS.forEachIndexed { idx, opt ->
                                if (idx > 0) MiInsetDivider(startIndent = 20.dp, endIndent = 20.dp)
                                MiRadioRow(
                                    title = opt.displayName,
                                    subtitle = opt.note,
                                    selected = selectedCloudModel == opt.modelId,
                                    onSelect = {
                                        onSelectCloudModel(opt.modelId)
                                        activeSheet = null
                                    },
                                )
                            }
                        }
                    }

                    ButlerSettingsSheet.LOCAL_DIALOGUE_PICKER -> {
                        SheetTitle("选择本机对话模型", "选择运行在家庭主机上的对话模型。")
                        Column(modifier = Modifier.selectableGroup()) {
                            installedGgufPacks.forEachIndexed { idx, pack ->
                                if (idx > 0) MiInsetDivider(startIndent = 20.dp, endIndent = 20.dp)
                                val spec = BuiltInModelCatalog.ALL_CURATED_PACKS.firstOrNull { it.packId == pack.packId }
                                val isCurrent = (selectedLocalPackId != null && selectedLocalPackId == pack.packId) ||
                                    (selectedLocalPackId == null && hardwareProfile?.loadedButlerModelFile == spec?.fileName)
                                val isLoaded = hardwareProfile?.loadedButlerModelFile == spec?.fileName
                                MiRadioRow(
                                    title = formatFriendlyPackTitle(spec, pack.packId),
                                    subtitle = if (isLoaded) "当前已加载" else spec?.description,
                                    selected = isCurrent,
                                    onSelect = {
                                        onSelectLocalPackId(pack.packId)
                                        activeSheet = null
                                    },
                                )
                            }
                        }
                    }

                    ButlerSettingsSheet.EFFORT -> {
                        val isLocalGemma = brainSource == ButlerBrainSource.LOCAL_GGUF &&
                            (hardwareProfile?.loadedButlerModelFile?.contains("gemma", ignoreCase = true) == true ||
                                selectedS2LocalSpec?.fileName?.contains("gemma", ignoreCase = true) == true)
                        SheetTitle("回答速度与深度", "平衡日常聊天响应速度与后台推理深度，安防复核始终按安全策略执行。")
                        Column(modifier = Modifier.selectableGroup()) {
                            val effortOptions = if (isLocalGemma) {
                                listOf(
                                    Triple("auto", "自动", "直接聊天优先快速响应，后台复核与复杂决策自动开启深入思考"),
                                    Triple("low", "快速", "跳过思考过程，优先缩短等待时间，适合日常查状态与控家"),
                                    Triple("high", "深入", "开启思考链细致核对上下文与设备条件，等待时间略长"),
                                )
                            } else {
                                listOf(
                                    Triple("auto", "自动", "直接聊天优先快速响应，后台复核与复杂决策自动加深思考"),
                                    Triple("low", "快速", "优先缩短等待时间，适合日常查状态与开关设备"),
                                    Triple("medium", "均衡", "在响应速度与多步推理之间取折中"),
                                    Triple("high", "深入", "更细致地核对上下文与设备条件，等待时间略长"),
                                )
                            }
                            effortOptions.forEachIndexed { idx, (key, title, desc) ->
                                if (idx > 0) MiInsetDivider(startIndent = 20.dp, endIndent = 20.dp)
                                val selected = if (isLocalGemma && key == "high") {
                                    reasoningEffortPref == "high" || reasoningEffortPref == "medium"
                                } else {
                                    reasoningEffortPref == key
                                }
                                MiRadioRow(
                                    title = title,
                                    subtitle = desc,
                                    selected = selected,
                                    onSelect = {
                                        onSelectReasoningEffort(key)
                                        activeSheet = null
                                    },
                                )
                            }
                        }
                    }

                    ButlerSettingsSheet.SENSITIVITY -> {
                        SheetTitle("管家主动提醒", "决定日常状态变化时管家主动开口的频率，物理烟感/燃气/水浸告警始终生效。")
                        Column(modifier = Modifier.selectableGroup()) {
                            listOf(
                                Triple(DisturbanceSensitivity.QUIET, "安静", "除非明确询问或触发安防，尽量不主动提醒"),
                                Triple(DisturbanceSensitivity.BALANCED, "均衡", "在明显异常、提醒到期或需要确认时适度提醒"),
                                Triple(DisturbanceSensitivity.PROACTIVE, "主动", "更积极地给出温湿度、离家未关设备等关怀建议"),
                            ).forEachIndexed { idx, (sens, title, desc) ->
                                if (idx > 0) MiInsetDivider(startIndent = 20.dp, endIndent = 20.dp)
                                MiRadioRow(
                                    title = title,
                                    subtitle = desc,
                                    selected = disturbanceSensitivity == sens,
                                    onSelect = {
                                        onSelectDisturbanceSensitivity(sens)
                                        activeSheet = null
                                    },
                                )
                            }
                        }
                    }

                    ButlerSettingsSheet.GATEWAY -> {
                        GatewaySettingsSheetContent(
                            gatewayUrlInitial = gatewayUrlInitial,
                            hasGatewayKey = hasGatewayKey,
                            gatewayProfiles = gatewayProfiles,
                            activeGatewayProfileId = activeGatewayProfileId,
                            selectedCloudModel = selectedCloudModel,
                            onProbeGateway = onProbeGateway,
                            onSaveGateway = onSaveGateway,
                            onSwitchGatewayProfile = onSwitchGatewayProfile,
                            onOpenNewProfile = { showNewProfileDialog = true },
                            onDeleteGatewayProfile = onDeleteGatewayProfile,
                        )
                    }

                    ButlerSettingsSheet.LOCAL_MODELS -> {
                        LocalModelRepoSheetContent(
                            verifiedPacks = verifiedPacks,
                            hardwareProfile = hardwareProfile,
                            activeDownload = activeDownload,
                            onDownloadPack = onDownloadPack,
                            onSelectSystem1PackId = onSelectSystem1PackId,
                            onSelectLocalPackId = onSelectLocalPackId,
                            onDeletePack = onDeletePack,
                        )
                    }

                    ButlerSettingsSheet.BILLING -> {
                        BillingSheetContent(billingSummary = billingSummary)
                    }

                    ButlerSettingsSheet.COMPUTE -> {
                        LocalComputeSheetContent(
                            hardwareProfile = hardwareProfile,
                            accelPreference = accelPreference,
                            recentDecisionCount = recentDecisionTraces.size,
                            onRefreshHw = onRefreshHw,
                            onSelectAccelPreference = onSelectAccelPreference,
                            onOpenEngineeringSheet = onOpenEngineeringSheet?.let { cb ->
                                {
                                    activeSheet = null
                                    cb(EngineeringInspectorTab.TRACES)
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    // Clean 1-Screen HyperOS Settings Overview (Daily resident preferences FIRST, model wiring second!)
    val effortSub = when (reasoningEffortPref) {
        "low" -> "优先快速回应，适合日常查状态与控家"
        "medium" -> "在响应速度与多步推理之间取均衡"
        "high" -> "更细致地核对上下文与设备条件"
        else -> "聊天优先快速，复杂任务自动深入"
    }
    val sensitivitySub = when (disturbanceSensitivity) {
        DisturbanceSensitivity.QUIET -> "尽量少主动打扰，不关闭烟感等设备自身报警"
        DisturbanceSensitivity.PROACTIVE -> "更积极提示环境与设备异常，不关闭设备自身报警"
        DisturbanceSensitivity.BALANCED -> "适度提醒异常与到期事项，不关闭设备自身报警"
    }
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        // Group 1: How Butler Works (Resident Preferences -> Processing)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MiSectionLabel("管家如何工作")
            MiGroupCard {
                MiListRow(
                    title = "管家主动提醒",
                    subtitle = sensitivitySub,
                    trailingText = sensitivityLabel,
                    onClick = { activeSheet = ButlerSettingsSheet.SENSITIVITY },
                )
                MiInsetDivider(startIndent = 16.dp)
                MiListRow(
                    title = "回答速度与深度",
                    subtitle = effortSub,
                    trailingText = effortLabel,
                    onClick = { activeSheet = ButlerSettingsSheet.EFFORT },
                )
                MiInsetDivider(startIndent = 16.dp)
                val perceptionTrailing = if (jevGateEnabled) {
                    selectedS1Spec?.let { formatShortModelLabel(it.fileName) } ?: "本地模型"
                } else {
                    "基础规则"
                }
                MiListRow(
                    title = "日常环境判断",
                    subtitle = if (jevGateEnabled) "本地模型判断环境与免打扰" else "基础规则 · 不加载感知模型",
                    trailingText = perceptionTrailing,
                    onClick = { activeSheet = ButlerSettingsSheet.PERCEPTION },
                )
                MiInsetDivider(startIndent = 16.dp)
                val dialogueSub = if (brainSource == ButlerBrainSource.LOCAL_GGUF) {
                    val m = selectedS2LocalSpec?.let { formatShortModelLabel(it.fileName) } ?: "待下载本地模型"
                    "家庭主机 · $m"
                } else {
                    val fallbackHint = if (cloudFallbackToLocal && installedGgufPacks.isEmpty()) " · 离线接管未就绪" else ""
                    "$cloudModelLabel$fallbackHint"
                }
                MiListRow(
                    title = "对话与复杂任务",
                    subtitle = dialogueSub,
                    trailingText = if (brainSource == ButlerBrainSource.LOCAL_GGUF) "本机" else "云端",
                    onClick = { activeSheet = ButlerSettingsSheet.DIALOGUE },
                )
            }
        }

        // Group 2: Models & Connectivity
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MiSectionLabel("模型与连接")
            MiGroupCard {
                MiListRow(
                    title = "云端连接",
                    subtitle = if (hasGatewayKey) "已保存密钥 · 点击测试连接或切换档案" else "尚未配置密钥",
                    trailingText = activeGatewayName,
                    onClick = { activeSheet = ButlerSettingsSheet.GATEWAY },
                )
                MiInsetDivider(startIndent = 16.dp)
                val dlSub = activeDownload?.let { "正在下载 ${(it.fraction * 100).toInt()}%" }
                    ?: if (verifiedPacks.isEmpty()) "尚未下载本地模型" else "离线对话与环境感知模型"
                MiListRow(
                    title = "本地模型",
                    subtitle = dlSub,
                    trailingText = if (verifiedPacks.isNotEmpty()) "${verifiedPacks.size} 个已安装" else "管理",
                    onClick = { activeSheet = ButlerSettingsSheet.LOCAL_MODELS },
                )
                if (billingSummary != null) {
                    MiInsetDivider(startIndent = 16.dp)
                    val todayEst = if (billingSummary.todayEstimatedCostUsd < 0.005) {
                        "约 \$0"
                    } else {
                        "约 \$${"%.2f".format(billingSummary.todayEstimatedCostUsd)}"
                    }
                    val cloudUsageSub = if (billingSummary.todayCloudTurns > 0) {
                        "今日 ${billingSummary.todayCloudTurns} 次云端调用 · 查看近 7 天估算"
                    } else if (brainSource == ButlerBrainSource.LOCAL_GGUF) {
                        "今日 0 次云端调用 · 纯本地运行"
                    } else {
                        "今日暂无云端调用 · 查看近 7 天估算"
                    }
                    MiListRow(
                        title = "云端用量",
                        subtitle = cloudUsageSub,
                        trailingText = todayEst,
                        onClick = { activeSheet = ButlerSettingsSheet.BILLING },
                    )
                }
            }
        }

        // Group 3: Advanced Compute & Diagnostics
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MiSectionLabel("高级")
            MiGroupCard {
                MiListRow(
                    title = "本地运算与诊断",
                    subtitle = "偏好：$accelPrefLabel · 当前：$currentAccelShort",
                    onClick = { activeSheet = ButlerSettingsSheet.COMPUTE },
                )
            }
        }
    }
}

@Composable
private fun SheetTitle(title: String, subtitle: String? = null) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = title,
            fontSize = 19.sp,
            lineHeight = 26.sp,
            fontWeight = FontWeight.SemiBold,
            color = MiColors.TextPrimary,
        )
        if (!subtitle.isNullOrBlank()) {
            Text(
                text = subtitle,
                fontSize = 13.sp,
                lineHeight = 19.sp,
                color = MiColors.TextSecondary,
            )
        }
    }
}

@Composable
private fun SheetSubHeading(title: String) {
    Text(
        text = title,
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        color = MiColors.TextSecondary,
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GatewaySettingsSheetContent(
    gatewayUrlInitial: String,
    hasGatewayKey: Boolean,
    gatewayProfiles: List<CloudGatewayProfile>,
    activeGatewayProfileId: String,
    selectedCloudModel: String,
    onProbeGateway: (url: String, key: String, onResult: (GatewayProbeResult) -> Unit) -> Unit,
    onSaveGateway: (url: String, key: String) -> Unit,
    onSwitchGatewayProfile: (String) -> Unit,
    onOpenNewProfile: () -> Unit,
    onDeleteGatewayProfile: (String) -> Unit,
) {
    var editing by remember(activeGatewayProfileId) { mutableStateOf(!hasGatewayKey) }
    var gatewayUrl by remember(gatewayUrlInitial, activeGatewayProfileId) { mutableStateOf(gatewayUrlInitial) }
    var gatewayKey by remember(activeGatewayProfileId) { mutableStateOf("") }
    var probeResult by remember(activeGatewayProfileId) { mutableStateOf<GatewayProbeResult?>(null) }
    var probing by remember { mutableStateOf(false) }

    val originChanged = remember(gatewayUrlInitial, gatewayUrl) {
        !GatewayPreflightProber.sameOrigin(gatewayUrlInitial, gatewayUrl)
    }

    SheetTitle("云端连接", "选择已保存的连接档案，或测试草稿配置后再保存启用。")

    if (gatewayProfiles.isNotEmpty()) {
        Column(modifier = Modifier.selectableGroup()) {
            gatewayProfiles.forEachIndexed { idx, prof ->
                if (idx > 0) MiInsetDivider(startIndent = 20.dp, endIndent = 20.dp)
                val isActive = prof.profileId == activeGatewayProfileId
                MiRadioRow(
                    title = prof.name,
                    subtitle = if (isActive) "当前启用" else null,
                    selected = isActive,
                    onSelect = { if (!isActive) onSwitchGatewayProfile(prof.profileId) },
                )
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TextButton(onClick = onOpenNewProfile) {
                Text("新建连接", color = MiColors.Brand, fontWeight = FontWeight.Medium)
            }
            TextButton(onClick = { editing = !editing }) {
                Text(if (editing) "收起编辑" else "编辑连接", color = MiColors.TextPrimary)
            }
            if (gatewayProfiles.size > 1) {
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { onDeleteGatewayProfile(activeGatewayProfileId) }) {
                    Text("删除当前", color = MiColors.Danger)
                }
            }
        }
    }

    if (editing) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(
                    "小米 MiMo" to "https://api.xiaomimimo.com/v1",
                    "OpenAI" to "https://api.openai.com/v1",
                    "本地 Ollama" to "http://127.0.0.1:11434/v1",
                ).forEach { (label, presetUrl) ->
                    val matched = gatewayUrl.trim().trimEnd('/') == presetUrl.trimEnd('/')
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (matched) MiColors.BrandSoft else MiColors.CardSoft,
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { gatewayUrl = presetUrl },
                    ) {
                        Text(
                            text = label,
                            fontSize = 13.sp,
                            fontWeight = if (matched) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (matched) MiColors.Brand else MiColors.TextPrimary,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        )
                    }
                }
            }

            OutlinedTextField(
                value = gatewayUrl,
                onValueChange = { gatewayUrl = it },
                label = { Text("网关地址") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = gatewayKey,
                onValueChange = { gatewayKey = it },
                label = {
                    Text(
                        if (hasGatewayKey && !originChanged) "API Key（留空保持原连接密钥）" else "输入该地址对应的 API Key",
                    )
                },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            if (originChanged && hasGatewayKey && gatewayKey.isBlank()) {
                Surface(shape = RoundedCornerShape(12.dp), color = MiColors.WarnSoft, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        "目标地址已变更，系统不会沿用旧地址密钥，请输入新地址对应的 API Key。",
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = MiColors.Warn,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
        }
    }

    probeResult?.let { pr ->
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = if (pr.ok) MiColors.BrandSoft else MiColors.DangerSoft,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 6.dp),
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = if (pr.ok) "连接正常 · 模型 $selectedCloudModel 可用" else "连接检查未通过",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (pr.ok) MiColors.Brand else MiColors.Danger,
                )
                if (pr.message.isNotBlank()) {
                    Text(pr.message, fontSize = 12.sp, color = MiColors.TextSecondary)
                }
            }
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        OutlinedButton(
            enabled = !probing && gatewayUrl.isNotBlank(),
            shape = RoundedCornerShape(12.dp),
            onClick = {
                probing = true
                onProbeGateway(gatewayUrl.trim(), gatewayKey.trim()) { res ->
                    probeResult = res
                    probing = false
                }
            },
            modifier = Modifier.weight(1f),
        ) {
            Text(if (probing) "测试中…" else "测试连接", color = MiColors.TextPrimary)
        }
        if (editing) {
            Button(
                enabled = !probing && gatewayUrl.isNotBlank() && (!originChanged || gatewayKey.isNotBlank() || !hasGatewayKey),
                colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                shape = RoundedCornerShape(12.dp),
                onClick = {
                    onSaveGateway(gatewayUrl.trim(), gatewayKey.trim())
                    gatewayKey = ""
                    editing = false
                },
                modifier = Modifier.weight(1f),
            ) {
                Text("保存并启用")
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LocalModelRepoSheetContent(
    verifiedPacks: List<VerifiedModelPackStatus>,
    hardwareProfile: NativeHardwareProfile?,
    activeDownload: ModelDownloadProgress?,
    onDownloadPack: (LocalModelPackSpec) -> Unit,
    onSelectSystem1PackId: (String) -> Unit,
    onSelectLocalPackId: (String) -> Unit,
    onDeletePack: (String) -> Unit,
) {
    SheetTitle("本地模型", "下载并校验后，可指派给日常感知或本机对话使用。")
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        BuiltInModelCatalog.ALL_CURATED_PACKS.forEach { spec ->
            val installed = verifiedPacks.firstOrNull { it.packId == spec.packId }
            val isLoadedNow = hardwareProfile?.loadedButlerModelFile == spec.fileName ||
                hardwareProfile?.loadedJevModelFile == spec.fileName ||
                hardwareProfile?.loadedOfflineAsrModelFile == spec.fileName
            val roleLabel = when (spec.kind) {
                LocalModelPackKind.JEV_GATE_GGUF -> "感知"
                LocalModelPackKind.LOCAL_BUTLER_GGUF -> "对话"
                LocalModelPackKind.SHERPA_OFFLINE_ASR_ONNX -> "离线语音"
            }

            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MiColors.CardSoft,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = formatFriendlyPackTitle(spec, spec.packId),
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MiColors.TextPrimary,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (isLoadedNow) "运行中" else roleLabel,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (isLoadedNow) MiColors.Brand else MiColors.TextSecondary,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                    Text(spec.description, fontSize = 13.sp, lineHeight = 19.sp, color = MiColors.TextSecondary)
                    Text(spec.fileName, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = MiColors.TextMuted)

                    val dl = activeDownload
                    if (dl != null && dl.packId == spec.packId) {
                        val dlMb = dl.downloadedBytes / (1024.0 * 1024.0)
                        val totMb = dl.totalBytes.coerceAtLeast(1L) / (1024.0 * 1024.0)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(MiColors.Hairline),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(dl.fraction.coerceIn(0f, 1f))
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(MiColors.Brand),
                            )
                        }
                        Text(
                            text = "${dl.stageLabel} · ${"%.1f".format(dlMb)} / ${"%.1f".format(totMb)} MB (${(dl.fraction * 100).toInt()}%)",
                            fontSize = 12.sp,
                            color = MiColors.Brand,
                        )
                    } else {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (installed == null) {
                                Button(
                                    enabled = activeDownload == null,
                                    onClick = { onDownloadPack(spec) },
                                    colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                                    shape = RoundedCornerShape(12.dp),
                                ) { Text("下载并校验", fontSize = 13.sp) }
                            } else {
                                if (spec.kind != LocalModelPackKind.SHERPA_OFFLINE_ASR_ONNX) {
                                    OutlinedButton(
                                        enabled = activeDownload == null,
                                        onClick = { onSelectSystem1PackId(spec.packId) },
                                        shape = RoundedCornerShape(12.dp),
                                    ) { Text("用于感知", fontSize = 12.sp, color = MiColors.TextPrimary) }
                                    OutlinedButton(
                                        enabled = activeDownload == null,
                                        onClick = { onSelectLocalPackId(spec.packId) },
                                        shape = RoundedCornerShape(12.dp),
                                    ) { Text("用于对话", fontSize = 12.sp, color = MiColors.TextPrimary) }
                                }
                                TextButton(
                                    enabled = activeDownload == null,
                                    onClick = { onDeletePack(spec.packId) },
                                ) { Text("删除", fontSize = 12.sp, color = MiColors.Danger) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BillingSheetContent(billingSummary: TokenBillingSummary?) {
    SheetTitle("云端用量", "明细保留 3 天，按日汇总保留 90 天；本地模型不产生云端费用。")
    if (billingSummary == null) {
        Text(
            "暂无云端用量统计。",
            fontSize = 14.sp,
            color = MiColors.TextSecondary,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
        )
        return
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Surface(shape = RoundedCornerShape(16.dp), color = MiColors.CardSoft, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MetricPairRow("今日云端估算", "$${"%.4f".format(billingSummary.todayEstimatedCostUsd)}（${billingSummary.todayCloudTurns} 次云端调用）")
                MetricPairRow("近 7 天云端", "$${"%.3f".format(billingSummary.last7dEstimatedCostUsd)}（${billingSummary.last7dCloudTurns} 次）")
                MetricPairRow("近 30 天云端", "$${"%.2f".format(billingSummary.last30dEstimatedCostUsd)}")
                MetricPairRow("缓存命中率（7 天）", "${(billingSummary.last7dCacheHitRate * 100f).toInt()}%")
            }
        }

        if (billingSummary.last7dByModel.isNotEmpty()) {
            Text("按模型明细（近 7 天）", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = MiColors.TextSecondary)
            Surface(shape = RoundedCornerShape(16.dp), color = MiColors.CardSoft, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    billingSummary.last7dByModel.forEachIndexed { idx, m ->
                        if (idx > 0) HorizontalDivider(thickness = 0.6.dp, color = MiColors.Hairline)
                        val isLocal = TokenBillingSummary.isLocalModelId(m.modelId)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(m.modelId, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = MiColors.TextPrimary)
                                Text(
                                    "${m.turnCount} 次调用 · ${m.totalTokens / 1000}k tok · 缓存 ${(m.cacheHitRate * 100f).toInt()}%",
                                    fontSize = 12.sp,
                                    color = MiColors.TextSecondary,
                                )
                            }
                            Text(
                                if (isLocal) "本机免费" else "$${"%.4f".format(m.estimatedCostUsd)}",
                                fontSize = 14.sp,
                                fontFamily = if (isLocal) FontFamily.Default else FontFamily.Monospace,
                                fontWeight = FontWeight.Medium,
                                color = if (isLocal) MiColors.Brand else MiColors.TextPrimary,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LocalComputeSheetContent(
    hardwareProfile: NativeHardwareProfile?,
    accelPreference: NativeAcceleratorPreference,
    recentDecisionCount: Int,
    onRefreshHw: () -> Unit,
    onSelectAccelPreference: (NativeAcceleratorPreference) -> Unit,
    onOpenEngineeringSheet: (() -> Unit)?,
) {
    val socText = listOfNotNull(
        hardwareProfile?.socVendor?.takeIf { it.isNotBlank() },
        hardwareProfile?.socModel?.takeIf { it.isNotBlank() },
    ).joinToString(" ").ifBlank { "未报告" }
    val rawAccel = hardwareProfile?.activeAccelerator?.takeIf { it.isNotBlank() } ?: "未报告"
    val loadedModel = hardwareProfile?.loadedButlerModelFile ?: hardwareProfile?.loadedJevModelFile ?: "未加载"

    SheetTitle("本地运算与诊断", "区分硬件偏好与实际生效通道；详细概率条与推理日志在工程台查看。")
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Surface(shape = RoundedCornerShape(16.dp), color = MiColors.CardSoft, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MetricPairRow("芯片平台", socText)
                MetricPairRow("当前使用", rawAccel)
                MetricPairRow("已载入权重", loadedModel)
                MetricPairRow("音频理解", if (hardwareProfile?.mtmdAudioReady == true) "支持" else "未启用")
                MetricPairRow("视觉理解", if (hardwareProfile?.mtmdVisionReady == true) "支持" else "未启用")
                MetricPairRow("MTP 加速", if (hardwareProfile?.mtpSpeculativeReady == true) "支持" else "未启用")
                MetricPairRow("决策记录", if (recentDecisionCount > 0) "$recentDecisionCount 条" else "暂无样本")
            }
        }
    }

    Spacer(Modifier.height(10.dp))
    SheetSubHeading("算力偏好")
    Column(modifier = Modifier.selectableGroup()) {
        listOf(
            NativeAcceleratorPreference.AUTO_BEST to "自动选择（推荐）",
            NativeAcceleratorPreference.HEXAGON_NPU to "高通 Hexagon NPU",
            NativeAcceleratorPreference.ADRENO_GPU to "Adreno GPU",
            NativeAcceleratorPreference.CPU_ONLY to "仅 CPU",
        ).forEachIndexed { idx, (pref, label) ->
            if (idx > 0) MiInsetDivider(startIndent = 20.dp, endIndent = 20.dp)
            MiRadioRow(
                title = label,
                selected = accelPreference == pref,
                onSelect = { onSelectAccelPreference(pref) },
            )
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        OutlinedButton(
            onClick = onRefreshHw,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.weight(1f),
        ) {
            Text("刷新硬件状态", color = MiColors.TextPrimary)
        }
        if (onOpenEngineeringSheet != null) {
            Button(
                onClick = onOpenEngineeringSheet,
                colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.weight(1f),
            ) {
                Text("打开工程台")
            }
        }
    }
}

@Composable
private fun MetricPairRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, fontSize = 13.sp, color = MiColors.TextSecondary)
        Spacer(Modifier.width(12.dp))
        Text(
            text = value,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = MiColors.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
            textAlign = androidx.compose.ui.text.style.TextAlign.End,
        )
    }
}

private fun formatShortModelLabel(fileName: String?): String = formatCompactLocalModelName(fileName)

private fun formatFriendlyPackTitle(spec: LocalModelPackSpec?, fallbackId: String): String {
    if (spec == null) return fallbackId
    return when {
        spec.fileName.contains("gemma-4-E4B", ignoreCase = true) -> "Gemma 4 E4B（全模态）"
        spec.fileName.contains("gemma-4-E2B", ignoreCase = true) -> "Gemma 4 E2B"
        else -> spec.displayTitle
    }
}
