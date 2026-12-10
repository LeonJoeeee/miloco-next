package com.miloco.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import androidx.core.content.ContextCompat
import android.location.Geocoder
import android.location.LocationManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.miloco.app.ButlerBrainSource
import com.miloco.app.CuratedCloudModelCatalog
import com.miloco.app.DiscoveredLanHost
import com.miloco.app.HostRuntime
import com.miloco.app.LocalRolePreference
import com.miloco.app.MilocoNsdCoordinator
import com.miloco.app.update.LocalOtaUpdater
import com.miloco.app.update.OtaCheckResult
import com.miloco.app.update.OtaDownloadProgress
import com.miloco.app.update.OtaInstallDispatchOutcome
import com.miloco.core.domain.CommandActor
import com.miloco.core.domain.CommandOutcome
import com.miloco.core.domain.DeviceCommand
import com.miloco.core.domain.DeviceInfo
import com.miloco.core.domain.DisturbanceSensitivity
import com.miloco.core.domain.DriverAuthHealthState
import com.miloco.core.domain.DreamingReport
import com.miloco.core.domain.EpisodeRecord
import com.miloco.core.domain.FusedContextPacket
import com.miloco.core.domain.HandoverBriefing
import com.miloco.core.domain.HomeScene
import com.miloco.core.domain.HostRunState
import com.miloco.core.domain.HouseMode
import com.miloco.core.domain.HouseholdProfile
import com.miloco.core.domain.HouseholdWeatherSnapshot
import com.miloco.core.domain.KV_LAST_DREAMING_REPORT
import com.miloco.core.domain.LlmHealthState
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.MemoryEntry
import com.miloco.core.domain.MemorySourceKind
import com.miloco.core.domain.MemoryTier
import com.miloco.core.domain.MiHomeRuleProposal
import com.miloco.core.domain.OccupancyStatus
import com.miloco.core.domain.OverviewStatus
import com.miloco.core.domain.OverrideRecord
import com.miloco.core.domain.PendingApproval
import com.miloco.core.domain.PerceptEvent
import com.miloco.core.domain.ScheduledReminder
import com.miloco.core.domain.SemanticWatchRule
import com.miloco.core.domain.ThermalStage
import com.miloco.core.domain.TokenBillingSummary
import com.miloco.core.domain.TurnDecision
import com.miloco.core.domain.WorldSummaryView
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.fusion.SimulationScenario
import com.miloco.core.fusion.WsEvent
import com.miloco.core.harness.AnonymizedEpisodeExporter
import com.miloco.core.harness.AnonymizedEvalDataset
import com.miloco.core.harness.ButlerHarness
import com.miloco.core.harness.WeatherService
import com.miloco.core.inference.ShadowGateSummary
import com.miloco.core.media.AndroidCameraHub
import com.miloco.core.miot.LanDeviceWatchTarget
import com.miloco.core.server.ActiveDriverKind
import com.miloco.core.server.CompanionSessionPublicView
import com.miloco.core.server.EncryptedHomeSnapshotV2
import com.miloco.core.server.HostSecurityManager
import com.miloco.core.server.MilocoPinnedCompanionClient
import com.miloco.core.server.MiotBridgeManager
import com.miloco.core.server.MiotBridgeStatus
import com.miloco.core.server.PairCreateRequest
import com.miloco.core.server.PairCreateResponse
import com.miloco.core.server.QrStartResponse
import com.miloco.core.storage.ChatEpisodePage
import com.miloco.core.storage.MilocoStore
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class MiNavTab(val title: String, val glyph: String) {
    BUTLER("管家", "✦"),
    HOME("设备", "⌂"),
    SMART("智能", "⚡"),
    MINE("我的", "◎"),
}

private enum class MineSubPage(val title: String) {
    OVERVIEW("我的"),
    AI_ENGINE("管家设置"),
    CAMERAS("摄像头与隐私"),
    PAIRING_AND_CLOCK("家人设备"),
    SYSTEM_SETTINGS("系统设置"),
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MilocoAppRoot(
    isTabletHardware: Boolean,
    localRole: LocalRolePreference,
    isActivityInForeground: Boolean,
    pendingDeepLinkPairUri: String?,
    onConsumeDeepLinkPairUri: () -> Unit,
    engine: MilocoEngine?,
    harness: ButlerHarness?,
    miotBridge: MiotBridgeManager?,
    securityManager: HostSecurityManager?,
    cameraHub: AndroidCameraHub?,
    discoveredHosts: List<DiscoveredLanHost>,
    companionClient: MilocoPinnedCompanionClient?,
    startupError: String?,
    onStandbyModeChanged: (Boolean) -> Unit,
    onStatusBarWhiteSurfaceChanged: (Boolean) -> Unit = {},
    onSwitchRole: suspend (LocalRolePreference) -> Unit,
    onSignApprovalWithBiometric: (
        (
            client: MilocoPinnedCompanionClient,
            approvalToken: String,
            title: String,
            subtitle: String,
            onSigned: (String) -> Unit,
            onError: (String) -> Unit,
        ) -> Unit
    )? = null,
) {
    val themeMode by HostRuntime.themeModeFlow.collectAsState()
    MiHomeTheme(themeMode = themeMode) {
        val scope = rememberCoroutineScope()
        val dreaming = remember(engine, harness) { DreamingCardState(scope) }
        val context = LocalContext.current
        val lifecycleOwner = LocalLifecycleOwner.current
        val snackbarHostState = remember { SnackbarHostState() }

        val brainSource by HostRuntime.brainSourceFlow.collectAsState()
        val selectedCloudModel by HostRuntime.selectedCloudModelFlow.collectAsState()
        val selectedLocalPackId by HostRuntime.selectedLocalPackIdFlow.collectAsState()
        val selectedSystem1PackId by HostRuntime.selectedSystem1PackIdFlow.collectAsState()
        val reasoningEffortPref by HostRuntime.reasoningEffortFlow.collectAsState()
        val butlerLiveProgress by HostRuntime.butlerProgressFlow.collectAsState()
        val jevGateEnabled by HostRuntime.jevGateEnabledFlow.collectAsState()
        val cloudFallbackToLocal by HostRuntime.cloudFallbackToLocalFlow.collectAsState()
        val hasGatewayKey by HostRuntime.hasGatewayKeyFlow.collectAsState()
        val gatewayProfiles by HostRuntime.gatewayProfilesFlow.collectAsState()
        val activeGatewayProfileId by HostRuntime.activeGatewayProfileIdFlow.collectAsState()
        val llmHealth by HostRuntime.llmHealthFlow.collectAsState()
        val accelPreference by HostRuntime.acceleratorPreferenceFlow.collectAsState()
        val verifiedPacks by HostRuntime.verifiedModelPacksFlow.collectAsState()
        val activeDownload by HostRuntime.activeDownloadProgressFlow.collectAsState()
        val hardwareProfile by HostRuntime.hardwareProfileFlow.collectAsState()
        val demoSandboxEnabled by HostRuntime.demoSandboxEnabledFlow.collectAsState()
        val bootSyncingCloud by HostRuntime.bootSyncingCloudFlow.collectAsState()
        val hasCachedRealAccount by HostRuntime.hasCachedRealAccountFlow.collectAsState()
        val cachedHomeName by HostRuntime.cachedHomeNameFlow.collectAsState()
        val weatherSnapshot by HostRuntime.weatherFlow.collectAsState()
        val mcpAdminToken by HostRuntime.mcpAdminTokenFlow.collectAsState()

        var selectedTab by remember { mutableStateOf(MiNavTab.BUTLER) }
        var mineSubPage by remember { mutableStateOf(MineSubPage.OVERVIEW) }
        var smartSubPage by remember { mutableStateOf(SmartSubPage.OVERVIEW) }
        var standbyClockActive by remember { mutableStateOf(false) }
        var selectedRoomFilter by remember { mutableStateOf("ALL") }

        var overview by remember { mutableStateOf<OverviewStatus?>(null) }
        var world by remember { mutableStateOf<WorldSummaryView?>(null) }
        var recentEvents by remember { mutableStateOf<List<PerceptEvent>>(emptyList()) }
        var recentWakes by remember { mutableStateOf<List<FusedContextPacket>>(emptyList()) }
        var recentOverrides by remember { mutableStateOf<List<OverrideRecord>>(emptyList()) }
        var memories by remember { mutableStateOf<List<MemoryEntry>>(emptyList()) }
        var episodes by remember { mutableStateOf<List<EpisodeRecord>>(emptyList()) }
        var chatPage by remember { mutableStateOf(ChatEpisodePage()) }
        val chatReadRevision = remember { AtomicLong() }
        var activityEpisodes by remember { mutableStateOf<List<EpisodeRecord>>(emptyList()) }
        var activeWatchEpisodes by remember { mutableStateOf<List<EpisodeRecord>>(emptyList()) }
        var recentDecisionTraces by remember { mutableStateOf<List<com.miloco.core.domain.DecisionTrace>>(emptyList()) }
        var livingSituation by remember { mutableStateOf<com.miloco.core.domain.LivingSituationState?>(null) }
        var showEngineeringSheet by remember { mutableStateOf(false) }
        var engineeringInitialTab by remember { mutableStateOf(EngineeringInspectorTab.TRACES) }
        val hostMicEnabled by HostRuntime.hostMicEnabledFlow.collectAsState()
        val hostMicRoomId by HostRuntime.hostMicRoomIdFlow.collectAsState()
        val hostMicStatus by HostRuntime.hostMicStatusFlow.collectAsState()
        val engineeringChatMode by HostRuntime.engineeringChatModeFlow.collectAsState()
        var proposals by remember { mutableStateOf<List<MiHomeRuleProposal>>(emptyList()) }
        var handoverBriefing by remember { mutableStateOf<HandoverBriefing?>(null) }
        var householdProfile by remember { mutableStateOf(HouseholdProfile()) }
        var miotStatus by remember { mutableStateOf<MiotBridgeStatus?>(null) }
        var shadowGateStats by remember { mutableStateOf<ShadowGateSummary?>(null) }
        var hostCertFp by remember { mutableStateOf<String?>(null) }
        var pairedSessions by remember { mutableStateOf<List<CompanionSessionPublicView>>(emptyList()) }

        var quickAskInput by remember { mutableStateOf("") }
        var pendingUserMessage by remember { mutableStateOf<String?>(null) }
        var failedUserMessage by remember { mutableStateOf<String?>(null) }
        var butlerThinking by remember { mutableStateOf(false) }
        var activeDeviceControlId by remember { mutableStateOf<String?>(null) }
        var activePinApproval by remember { mutableStateOf<PendingApproval?>(null) }
        var pinInput by remember { mutableStateOf("") }

        // Local 1-tap OTA update state
        val (curAppVersionCode, curAppVersionName) = remember { LocalOtaUpdater.currentAppVersion(context) }
        var otaServerUrlInput by remember { mutableStateOf(LocalOtaUpdater.savedCustomBaseUrl(context)) }
        var otaChecking by remember { mutableStateOf(false) }
        var otaCheckResult by remember { mutableStateOf<OtaCheckResult?>(null) }
        var otaError by remember { mutableStateOf<String?>(null) }
        var otaDownloadProgress by remember { mutableStateOf<OtaDownloadProgress?>(null) }
        var otaDownloadedApkPath by remember { mutableStateOf<String?>(null) }
        var otaDownloadedVersionCode by remember { mutableStateOf<Long?>(null) }
        var refreshingDevices by remember { mutableStateOf(false) }
        var manualScenes by remember { mutableStateOf<List<HomeScene>>(emptyList()) }
        var inFlightSceneIds by remember { mutableStateOf<Set<String>>(emptySet()) }
        var scheduledReminders by remember { mutableStateOf<List<ScheduledReminder>>(emptyList()) }
        var semanticWatches by remember { mutableStateOf<List<SemanticWatchRule>>(emptyList()) }
        var billingSummary by remember { mutableStateOf<TokenBillingSummary?>(null) }
        var showWatchesAndSchedulesDialog by remember { mutableStateOf(false) }
        var showHomeSwitcherDialog by remember { mutableStateOf(false) }
        var switchingHomeId by remember { mutableStateOf<String?>(null) }

        var showMiotConnectDialog by remember { mutableStateOf(false) }
        var activeQrSession by remember { mutableStateOf<QrStartResponse?>(null) }
        var qrPollHint by remember { mutableStateOf<String?>(null) }
        var qrGenerating by remember { mutableStateOf(false) }
        var haUrlInput by remember { mutableStateOf("") }
        var haTokenInput by remember { mutableStateOf("") }
        var lanTagInput by remember { mutableStateOf("My-Phone") }
        var lanIpInput by remember { mutableStateOf("") }

        var showPinSetupDialog by remember { mutableStateOf(false) }
        var currentPinForChange by remember { mutableStateOf("") }
        var newPinForSetup by remember { mutableStateOf("") }

        var showFamilyPairDialog by remember { mutableStateOf(false) }
        var showHostMigrationDialog by remember { mutableStateOf(false) }
        var activePairingInvite by remember { mutableStateOf<PairCreateResponse?>(null) }
        var adminActionPinInput by remember { mutableStateOf("") }
        var migrationPassphrase by remember { mutableStateOf("") }
        var encryptedMigrationJson by remember { mutableStateOf("") }

        var localSensorsEnabled by remember { mutableStateOf(false) }
        var rtspSnapshotUrlInput by remember { mutableStateOf("") }
        var showDevLab by remember { mutableStateOf(false) }
        var flywheelExportJson by remember { mutableStateOf<String?>(null) }
        var newHouseRuleInput by remember { mutableStateOf("") }
        var inspectingMemory by remember { mutableStateOf<MemoryEntry?>(null) }
        var nowTickMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

        suspend fun refreshSnapshot() {
            // Always read live HostRuntime flows & execute ALL SQLite queries on Dispatchers.IO in one batch
            // so cold start and WebSocket event bursts NEVER stall the Main UI Thread!
            val eng = HostRuntime.engineFlow.value ?: engine ?: return
            val revision = chatReadRevision.incrementAndGet()
            val bridge = HostRuntime.miotBridgeFlow.value ?: miotBridge
            val sec = HostRuntime.securityManagerFlow.value ?: securityManager
            val h = HostRuntime.harnessFlow.value ?: harness
            data class SnapshotBatch(
                val ov: OverviewStatus,
                val w: WorldSummaryView,
                val evs: List<PerceptEvent>,
                val wks: List<FusedContextPacket>,
                val ovr: List<OverrideRecord>,
                val mems: List<MemoryEntry>,
                val eps: List<EpisodeRecord>,
                val chatPage: ChatEpisodePage,
                val actEps: List<EpisodeRecord>,
                val props: List<MiHomeRuleProposal>,
                val hb: HandoverBriefing?,
                val hp: HouseholdProfile,
                val ms: MiotBridgeStatus?,
                val scs: List<HomeScene>,
                val rems: List<ScheduledReminder>,
                val sws: List<SemanticWatchRule>,
                val bill: TokenBillingSummary,
                val sg: ShadowGateSummary?,
                val fp: String?,
                val sess: List<CompanionSessionPublicView>?,
                val weather: HouseholdWeatherSnapshot?,
                val decisionTraces: List<com.miloco.core.domain.DecisionTrace>,
                val sit: com.miloco.core.domain.LivingSituationState?,
                val activeWatches: List<EpisodeRecord>,
            )
            val batch = withContext(Dispatchers.IO) {
                runCatching {
                    SnapshotBatch(
                        ov = eng.overview(),
                        w = eng.worldSummary(),
                        evs = eng.recentEvents(30),
                        wks = eng.recentWakes(12),
                        ovr = eng.recentOverrides(20),
                        mems = eng.store.listMemories(),
                        eps = eng.store.listRecentEpisodes(30),
                        chatPage = eng.store.readChatEpisodePage(),
                        actEps = eng.store.listRecentActivityEpisodes(60),
                        props = h?.memoryManager?.listGovernanceRuleProposals(recordPromptShown = false)
                            ?: eng.store.listRuleProposals(12),
                        hb = eng.store.getHandoverBriefing(),
                        hp = HostRuntime.loadHouseholdProfile(),
                        ms = bridge?.status(),
                        scs = eng.cachedScenes(),
                        rems = eng.store.listScheduledReminders(),
                        sws = eng.store.listSemanticWatches(),
                        bill = eng.store.getTokenBillingSummary(),
                        sg = HostRuntime.currentShadowGateSummary(),
                        fp = sec?.currentCertFingerprint(),
                        sess = sec?.listCompanionSessions(),
                        weather = runCatching { eng.store.getKv<HouseholdWeatherSnapshot>(WeatherService.KV_HOUSEHOLD_WEATHER) }.getOrNull(),
                        decisionTraces = HostRuntime.recentDecisionTraces(24),
                        sit = runCatching { h?.currentLivingSituation() }.getOrNull(),
                        activeWatches = runCatching { eng.store.listEpisodesByState(com.miloco.core.domain.EpisodeState.WATCHING) }.getOrDefault(emptyList()),
                    )
                }.getOrNull()
            } ?: return
            overview = batch.ov
            world = batch.w
            recentEvents = batch.evs
            recentWakes = batch.wks
            recentOverrides = batch.ovr
            memories = batch.mems
            episodes = batch.eps
            if (chatReadRevision.get() == revision) chatPage = batch.chatPage
            activityEpisodes = batch.actEps
            activeWatchEpisodes = batch.activeWatches
            recentDecisionTraces = batch.decisionTraces
            livingSituation = batch.sit
            proposals = batch.props
            handoverBriefing = batch.hb
            householdProfile = batch.hp
            miotStatus = batch.ms
            manualScenes = batch.scs
            scheduledReminders = batch.rems
            semanticWatches = batch.sws
            billingSummary = batch.bill
            shadowGateStats = batch.sg
            batch.fp?.let { hostCertFp = it }
            batch.sess?.let { pairedSessions = it }
            HostRuntime.publishCachedWeather(batch.weather)
            batch.ms?.let { st ->
                val isReal = st.activeDriverKind != ActiveDriverKind.MOCK
                val hName = st.availableXiaomiHomes.firstOrNull { it.homeId == st.selectedXiaomiHomeId }?.homeName
                HostRuntime.updateCachedBootHints(isReal, hName)
            }
        }

        fun toast(msg: String) {
            scope.launch { snackbarHostState.showSnackbar(msg) }
        }

        LaunchedEffect(standbyClockActive) {
            onStandbyModeChanged(standbyClockActive)
        }
        LaunchedEffect(selectedTab, showEngineeringSheet, standbyClockActive) {
            onStatusBarWhiteSurfaceChanged(!standbyClockActive && (selectedTab == MiNavTab.BUTLER || showEngineeringSheet))
        }

        // Silent non-blocking OTA check once on launch
        LaunchedEffect(Unit) {
            runCatching { LocalOtaUpdater.checkForUpdate(context) }
                .onSuccess { res ->
                    otaCheckResult = res
                    otaError = null
                }
        }

        LaunchedEffect(Unit) {
            while (true) {
                nowTickMs = System.currentTimeMillis()
                delay(1_000L)
            }
        }

        LaunchedEffect(engine) {
            if (engine != null) {
                refreshSnapshot()
                engine.wsEvents.collectLatest { event ->
                    if (event is WsEvent.SessionCleared && chatPage.boundaryId != event.boundaryId) {
                        chatPage = ChatEpisodePage(boundaryId = event.boundaryId)
                    }
                    refreshSnapshot()
                }
            } else {
                overview = null
                world = null
            }
        }

        // Refresh UI right when Phase-2 background cloud sync completes!
        LaunchedEffect(bootSyncingCloud) {
            if (!bootSyncingCloud && (HostRuntime.engineFlow.value ?: engine) != null) {
                refreshSnapshot()
            }
        }

        // Refresh chat bubbles & engineering traces immediately whenever EarAgent handles live room speech!
        val earUpdateSeq by HostRuntime.earUpdateSeqFlow.collectAsState()
        LaunchedEffect(earUpdateSeq) {
            if (earUpdateSeq > 0L && (HostRuntime.engineFlow.value ?: engine) != null) {
                refreshSnapshot()
            }
        }

        fun ensureLocalPhoneCameraRegisteredAndEnable() {
            val eng = HostRuntime.engineFlow.value ?: engine
            localSensorsEnabled = true
            if (eng != null) {
                scope.launch {
                    val curWorld = eng.worldSummary()
                    val existing = curWorld.topology.cameras.firstOrNull { it.id == "cam_living" }
                    if (existing == null || !existing.enabled) {
                        val defaultRoom = curWorld.rooms.firstOrNull()?.roomId ?: "living_room"
                        val spec = existing?.copy(enabled = true) ?: com.miloco.core.domain.CameraSpec(
                            id = "cam_living",
                            name = "本机摄像头",
                            primaryRoom = defaultRoom,
                            visibleRooms = listOf(defaultRoom),
                            linkedDeviceIds = emptyList(),
                            audioMuted = true,
                            enabled = true,
                        )
                        runCatching { eng.upsertCameraSpec(spec) }
                        refreshSnapshot()
                    }
                    toast("已开启本机前台摄像头感知")
                }
            } else {
                toast("已开启本机前台摄像头感知")
            }
        }

        val cameraOnlyPermLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { camOk ->
            if (camOk) {
                ensureLocalPhoneCameraRegisteredAndEnable()
            } else {
                localSensorsEnabled = false
                toast("未授予本机摄像头权限")
            }
        }

        val micOnlyPermLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { granted ->
            if (granted) {
                HostRuntime.setHostMicEnabled(overview?.perceptionPaused != true)
                toast("已开启本机环境麦克风（16 kHz 内存收音，不落盘）")
            } else {
                HostRuntime.setHostMicEnabled(false)
                toast("未授予麦克风权限，无法开启环境麦克风")
            }
        }

        fun toggleHostMic(enable: Boolean) {
            if (!enable) {
                HostRuntime.setHostMicEnabled(false)
                toast("已关闭本机环境麦克风")
            } else {
                val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
                if (hasMic) {
                    HostRuntime.setHostMicEnabled(overview?.perceptionPaused != true)
                    toast("已开启本机环境麦克风（16 kHz 内存收音，不落盘）")
                } else {
                    micOnlyPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
        }

        @SuppressLint("MissingPermission")
        val coarseLocationPermLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { granted ->
            if (!granted) {
                toast("未授予粗略位置权限，也可以直接手动输入城市名（如：北京海淀）")
                return@rememberLauncherForActivityResult
            }
            scope.launch {
                val locResult = withContext(Dispatchers.IO) {
                    runCatching {
                        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
                        val providers = listOf(
                            LocationManager.NETWORK_PROVIDER,
                            LocationManager.PASSIVE_PROVIDER,
                            LocationManager.GPS_PROVIDER,
                        )
                        val loc = providers.firstNotNullOfOrNull { p ->
                            runCatching { lm?.getLastKnownLocation(p) }.getOrNull()
                        } ?: return@runCatching null
                        var city = ""
                        var district = ""
                        runCatching {
                            @Suppress("DEPRECATION")
                            val addrs = Geocoder(context, Locale.CHINA).getFromLocation(loc.latitude, loc.longitude, 1)
                            val a = addrs?.firstOrNull()
                            city = (a?.locality ?: a?.adminArea).orEmpty().removeSuffix("市")
                            district = a?.subLocality.orEmpty()
                        }
                        Triple(loc.latitude, loc.longitude, city to district)
                    }.getOrNull()
                }
                if (locResult == null) {
                    toast("暂未获取到系统上次定位缓存，请直接输入所在城市名")
                } else {
                    val (lat, lon, labels) = locResult
                    runCatching {
                        HostRuntime.setHomeLocationByCoordinates(lat, lon, labels.first, labels.second)
                    }.onSuccess { (updated, snap) ->
                        householdProfile = updated
                        val msg = snap?.let { "已定位并刷新天气：${it.locationLabel} ${it.currentConditionLabel} ${"%.1f".format(it.currentTempC)}°C" }
                            ?: "已保存家庭位置坐标"
                        toast(msg)
                    }.onFailure { toast(it.message ?: "定位天气拉取失败") }
                }
            }
        }

        // Enforce HabitProposalAntiNagPolicy when the resident visits Smart overview or Rules subpage:
        // records at most 1 prompt impression per 24h and auto-mutes after 3 ignored prompts!
        LaunchedEffect(selectedTab, smartSubPage, harness) {
            if (selectedTab == MiNavTab.SMART && (smartSubPage == SmartSubPage.OVERVIEW || smartSubPage == SmartSubPage.RULES_AND_MEMORIES)) {
                val h = HostRuntime.harnessFlow.value ?: harness ?: return@LaunchedEffect
                runCatching {
                    proposals = h.memoryManager.listGovernanceRuleProposals(recordPromptShown = true)
                }
            }
        }

        val perceptionPaused = overview?.perceptionPaused == true
        val localCamActive = world?.topology?.cameras?.any { it.id == "cam_living" && it.enabled } == true
        // Host ambient mic (`launchHostAcousticGateLoop`) automatically stops AudioRecord + resets buffered PCM
        // during perceptionPaused / CRITICAL thermal and resumes automatically once perception unpauses.

        DisposableEffect(localSensorsEnabled, localCamActive, perceptionPaused, isActivityInForeground, cameraHub, engine, lifecycleOwner) {
            val hub = cameraHub
            val eng = engine
            if (!localSensorsEnabled || !localCamActive || perceptionPaused || !isActivityInForeground || hub == null || eng == null) {
                return@DisposableEffect onDispose {}
            }
            hub.bindForegroundCameraX(
                context = context,
                lifecycleOwner = lifecycleOwner,
                scope = scope,
                cameraId = "cam_living",
                onStatus = { toast(it) },
            )
            onDispose {
                hub.unbindForegroundCameraX(context)
            }
        }

        // Poll Xiaomi QR Login status while dialog is open
        LaunchedEffect(showMiotConnectDialog, activeQrSession?.challengeId, miotBridge) {
            val qr = activeQrSession
            val bridge = miotBridge
            if (!showMiotConnectDialog || qr == null || bridge == null) return@LaunchedEffect
            while (showMiotConnectDialog && activeQrSession?.challengeId == qr.challengeId) {
                val res = runCatching { bridge.pollXiaomiQrLogin(qr.challengeId) }.getOrNull()
                if (res == null) {
                    delay(1_500L)
                    continue
                }
                when (res.state) {
                    "AUTHENTICATED" -> {
                        activeQrSession = null
                        qrPollHint = res.message
                        refreshSnapshot()
                        toast(res.message)
                        break
                    }
                    "EXPIRED_OR_FAILED" -> {
                        activeQrSession = null
                        qrPollHint = res.message
                        break
                    }
                    else -> {
                        qrPollHint = res.message
                        delay(1_200L)
                    }
                }
            }
        }

        suspend fun sendDeviceControlResult(device: DeviceInfo, prop: String, value: Any): String? {
            val eng = engine ?: return "家庭主机尚未就绪"
            // Run device execution under NonCancellable so dismissing the control dialog mid-write
            // never cancels an already-submitted physical command or loses its confirmation toast.
            return withContext(kotlinx.coroutines.NonCancellable) {
                runCatching {
                    eng.executeDeviceCommand(
                        DeviceCommand(
                            deviceId = device.id,
                            property = prop,
                            value = MilocoStore.json.parseToJsonElement(
                                when (value) {
                                    is String -> "\"${value.replace("\"", "\\\"")}\""
                                    else -> value.toString()
                                },
                            ),
                            actor = CommandActor.Resident(world?.roster?.members?.firstOrNull { it.role == MemberRole.ADMIN }?.id ?: "member_owner"),
                            humanApproved = false,
                        ),
                    )
                }.fold(
                    onSuccess = { outcome ->
                        refreshSnapshot()
                        when (outcome) {
                            is CommandOutcome.Executed -> toast("已调节 ${device.name}")
                            is CommandOutcome.QueuedForApproval -> {
                                activePinApproval = outcome.approval
                                toast("高危操作需输入安全审批码确认")
                            }
                        }
                        null
                    },
                    onFailure = { err ->
                        val msg = err.message ?: "设备控制失败"
                        toast(msg)
                        msg
                    },
                )
            }
        }

        fun sendDeviceControl(device: DeviceInfo, prop: String, value: Any) {
            scope.launch { sendDeviceControlResult(device, prop, value) }
        }

        fun submitAskButler(text: String, reasoningEffortOverride: String? = null) {
            val clean = text.trim()
            if ((HostRuntime.earAgentFlow.value == null && (HostRuntime.harnessFlow.value ?: harness) == null)) return
            if (clean.isEmpty() || butlerThinking) return
            scope.launch {
                butlerThinking = true
                failedUserMessage = null
                pendingUserMessage = clean
                quickAskInput = ""
                try {
                    runCatching { HostRuntime.askFromAppChat(clean, reasoningEffortOverride = reasoningEffortOverride) }
                        .onSuccess {
                            refreshSnapshot()
                        }
                        .onFailure {
                            failedUserMessage = clean
                            toast(it.message ?: "管家响应失败")
                        }
                } finally {
                    pendingUserMessage = null
                    butlerThinking = false
                }
            }
        }

        fun startOnboardingInterview() {
            selectedTab = MiNavTab.BUTLER
            val roomList = world?.rooms?.filter { it.devices.isNotEmpty() }?.map { it.roomName }.orEmpty()
            val roomsHint = if (roomList.isNotEmpty()) "目前同步到的房间有：${roomList.joinToString("、")}。" else ""
            val prompt = "我想通过聊天填写家庭档案，请用轻松聊天的口吻分步引导我，每次只问 1-2 个简短问题，不要一次抛出一大段表格，也不要擅自查看摄像头画面。$roomsHint 我们依次聊：1）家里有哪些成员及常用作息；2）户型概况与各房间怎么连通；3）哪些插座或设备不要自动断电；4）有没有宠物或需要特别留意的照护事项。每聊完一小段经我确认后，再帮我调用 update_household_profile 存进家庭档案。现在先问我第一个问题吧。"
            submitAskButler(prompt)
        }

        fun runOtaCheck(manual: Boolean) {
            if (otaChecking) return
            scope.launch {
                otaChecking = true
                otaError = null
                LocalOtaUpdater.saveCustomBaseUrl(context, otaServerUrlInput)
                runCatching { LocalOtaUpdater.checkForUpdate(context, otaServerUrlInput) }
                    .onSuccess { res ->
                        otaCheckResult = res
                        if (res.updateAvailable && otaDownloadedVersionCode != res.manifest.versionCode) {
                            otaDownloadedApkPath = null
                            otaDownloadedVersionCode = null
                        }
                        if (manual) {
                            if (res.updateAvailable) {
                                toast("发现新版本 v${res.manifest.versionName}，可一键更新")
                            } else {
                                toast("当前已是最新版本 (v${res.currentVersionName})")
                            }
                        }
                    }
                    .onFailure { err ->
                        otaCheckResult = null
                        otaError = err.message ?: "检查更新失败"
                        if (manual) toast(otaError!!)
                    }
                otaChecking = false
            }
        }

        fun runOtaDownloadAndInstall(check: OtaCheckResult) {
            if (otaDownloadProgress != null) return
            scope.launch {
                otaError = null
                runCatching {
                    val apkFile = LocalOtaUpdater.downloadAndVerifyApk(context, check) { prog ->
                        otaDownloadProgress = prog
                    }
                    otaDownloadedApkPath = apkFile.absolutePath
                    otaDownloadedVersionCode = check.manifest.versionCode
                    LocalOtaUpdater.dispatchApkInstall(context, apkFile)
                }.onSuccess { outcome ->
                    when (outcome) {
                        OtaInstallDispatchOutcome.INSTALLER_LAUNCHED ->
                            toast("已校验通过，请在系统弹窗确认覆盖安装")
                        OtaInstallDispatchOutcome.NEED_UNKNOWN_SOURCES_PERMISSION ->
                            toast("请先开启「允许安装未知应用」，返回后再次点击安装即可")
                    }
                }.onFailure { err ->
                    otaError = err.message ?: "下载或校验失败"
                    toast(otaError!!)
                }
                otaDownloadProgress = null
            }
        }

        // --- Dialogs ---
        inspectingMemory?.let { targetMem ->
            var draftContent by remember(targetMem.memoryId) { mutableStateOf(targetMem.content) }
            val isCandidate = targetMem.tier == MemoryTier.CANDIDATE
            AlertDialog(
                onDismissRequest = { inspectingMemory = null },
                containerColor = MiColors.CardWhite,
                shape = RoundedCornerShape(24.dp),
                title = { Text(if (isCandidate) "候选习惯证据详情" else "编辑长期家规 / 记忆", fontWeight = FontWeight.Bold) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        val daysSummary = if (targetMem.distinctDays.isNotEmpty()) {
                            "观测日期：${targetMem.distinctDays.first()} ~ ${targetMem.distinctDays.last()}（共 ${targetMem.distinctDays.size} 天）"
                        } else {
                            "来源：住户直接设定或接管提炼"
                        }
                        Surface(shape = RoundedCornerShape(12.dp), color = MiColors.CanvasBg, modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(daysSummary, fontSize = 11.sp, color = MiColors.TextSecondary)
                                Text(
                                    "支持证据 ${targetMem.supportCount} 次 · 反例 ${targetMem.contradictCount} 次 · 关联事件 ${targetMem.episodeIds.size} 条",
                                    fontSize = 11.sp,
                                    color = MiColors.TextSecondary,
                                )
                            }
                        }
                        OutlinedTextField(
                            value = draftContent,
                            onValueChange = { draftContent = it },
                            label = { Text("记忆正文（可直接修改）") },
                            minLines = 2,
                            maxLines = 5,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                },
                confirmButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TextButton(
                            onClick = {
                                val eng = HostRuntime.engineFlow.value ?: engine ?: return@TextButton
                                scope.launch {
                                    eng.store.deleteMemory(targetMem.memoryId)
                                    inspectingMemory = null
                                    refreshSnapshot()
                                    toast("已忽略并删除该条记录")
                                }
                            },
                        ) { Text("忽略删除", color = MiColors.Danger) }
                        Button(
                            enabled = draftContent.isNotBlank(),
                            colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                            onClick = {
                                val h = HostRuntime.harnessFlow.value ?: harness
                                val eng = HostRuntime.engineFlow.value ?: engine ?: return@Button
                                scope.launch {
                                    if (h != null) {
                                        h.memoryManager.confirmOrEditMemory(
                                            memoryId = targetMem.memoryId,
                                            editedContent = draftContent.trim(),
                                            promoteToConfirmed = isCandidate,
                                        )
                                    } else {
                                        eng.store.saveMemoryEntry(
                                            targetMem.copy(
                                                tier = if (isCandidate) MemoryTier.CONFIRMED else targetMem.tier,
                                                sourceKind = if (isCandidate) MemorySourceKind.USER_TOLD else targetMem.sourceKind,
                                                content = draftContent.trim(),
                                                updatedAtMs = System.currentTimeMillis(),
                                            ),
                                        )
                                    }
                                    inspectingMemory = null
                                    refreshSnapshot()
                                    toast(if (isCandidate) "已确认收下并转正为长期家规" else "已保存记忆修改")
                                }
                            },
                        ) { Text(if (isCandidate) "确认收下(转正)" else "保存修改") }
                    }
                },
                dismissButton = {
                    TextButton(onClick = { inspectingMemory = null }) { Text("关闭") }
                },
            )
        }

        if (showWatchesAndSchedulesDialog) {
            MiWatchesAndSchedulesDialog(
                scheduledReminders = scheduledReminders,
                semanticWatches = semanticWatches,
                activeWatchEpisodes = episodes.filter { it.state == com.miloco.core.domain.EpisodeState.WATCHING },
                nowTickMs = nowTickMs,
                onSaveReminder = { rem ->
                    val eng = HostRuntime.engineFlow.value ?: engine ?: return@MiWatchesAndSchedulesDialog
                    scope.launch {
                        eng.store.saveScheduledReminder(rem)
                        refreshSnapshot()
                        toast("已保存提醒「${rem.title}」")
                    }
                },
                onDeleteReminder = { id ->
                    val eng = HostRuntime.engineFlow.value ?: engine ?: return@MiWatchesAndSchedulesDialog
                    scope.launch {
                        eng.store.deleteScheduledReminder(id)
                        refreshSnapshot()
                        toast("已删除定时提醒")
                    }
                },
                onSaveSemanticWatch = { rule ->
                    val eng = HostRuntime.engineFlow.value ?: engine ?: return@MiWatchesAndSchedulesDialog
                    val h = HostRuntime.harnessFlow.value ?: harness
                    scope.launch {
                        eng.store.saveSemanticWatch(rule)
                        h?.semanticWatchEvaluator?.clearStateFor(rule.watchId)
                        refreshSnapshot()
                        toast("已保存语义看护「${rule.title}」")
                    }
                },
                onDeleteSemanticWatch = { id ->
                    val eng = HostRuntime.engineFlow.value ?: engine ?: return@MiWatchesAndSchedulesDialog
                    val h = HostRuntime.harnessFlow.value ?: harness
                    scope.launch {
                        h?.semanticWatchEvaluator?.clearStateFor(id)
                        eng.store.deleteSemanticWatch(id)
                        refreshSnapshot()
                        toast("已删除语义看护")
                    }
                },
                onCancelActiveWatch = { epId ->
                    val h = HostRuntime.harnessFlow.value ?: harness ?: return@MiWatchesAndSchedulesDialog
                    scope.launch {
                        h.watchRegistry.cancelWatch(epId)
                        refreshSnapshot()
                        toast("已取消该项临时盯守")
                    }
                },
                onDismiss = { showWatchesAndSchedulesDialog = false },
            )
        }

        if (showHomeSwitcherDialog) {
            val homes = miotStatus?.availableXiaomiHomes.orEmpty()
            AlertDialog(
                onDismissRequest = { showHomeSwitcherDialog = false },
                containerColor = MiColors.CardWhite,
                shape = RoundedCornerShape(24.dp),
                title = { Text("切换米家家庭", fontWeight = FontWeight.Bold) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("不同家庭之间物理隔离，切换后将立即刷新该住宅下的设备与手动场景。", fontSize = 12.sp, color = MiColors.TextSecondary)
                        homes.forEach { h ->
                            val isSelected = h.homeId == miotStatus?.selectedXiaomiHomeId
                            val isBusy = switchingHomeId == h.homeId
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = if (isSelected) MiColors.BrandSoft else MiColors.CanvasBg,
                                border = if (isSelected) BorderStroke(1.dp, MiColors.Brand) else null,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .clickable(enabled = !isSelected && switchingHomeId == null) {
                                        val bridge = HostRuntime.miotBridgeFlow.value ?: miotBridge ?: return@clickable
                                        scope.launch {
                                            switchingHomeId = h.homeId
                                            runCatching { bridge.selectXiaomiHome(h.homeId) }
                                                .onSuccess {
                                                    selectedRoomFilter = "ALL"
                                                    refreshSnapshot()
                                                    showHomeSwitcherDialog = false
                                                    toast("已切换至「${h.homeName}」(${it.discoveredDeviceCount} 台设备)")
                                                }
                                                .onFailure { toast(it.message ?: "切换家庭失败") }
                                            switchingHomeId = null
                                        }
                                    },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column {
                                        Text(h.homeName, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = MiColors.TextPrimary)
                                        Text("${h.deviceCount} 台设备 · ID ${h.homeId}", fontSize = 11.sp, color = MiColors.TextSecondary)
                                    }
                                    Text(
                                        text = when {
                                            isBusy -> "切换中..."
                                            isSelected -> "当前"
                                            else -> "切换 ›"
                                        },
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (isSelected) MiColors.Brand else MiColors.TextSecondary,
                                    )
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showHomeSwitcherDialog = false }) { Text("关闭") }
                },
            )
        }

        val liveControlDevice = remember(activeDeviceControlId, world) {
            val wantedId = activeDeviceControlId ?: return@remember null
            world?.rooms?.flatMap { it.devices }?.firstOrNull { it.id == wantedId }
        }
        liveControlDevice?.let { dev ->
            val roomName = world?.topology?.roomName(dev.roomId) ?: dev.roomId
            MiDeviceControlDialog(
                device = dev,
                roomName = roomName,
                onDismiss = { activeDeviceControlId = null },
                onSendCommand = { prop, v -> sendDeviceControlResult(dev, prop, v) },
            )
        }

        if (activePinApproval != null) {
            val pending = activePinApproval!!
            val pinConfigured = overview?.adultPinConfigured == true
            AlertDialog(
                onDismissRequest = { activePinApproval = null; pinInput = "" },
                containerColor = MiColors.CardWhite,
                shape = RoundedCornerShape(24.dp),
                title = { Text("高危操作安全审批", fontWeight = FontWeight.Bold) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            "待执行操作：${pending.deviceName}（${pending.property} → ${pending.targetValue}）",
                            fontWeight = FontWeight.SemiBold,
                            color = MiColors.TextPrimary,
                        )
                        Text(
                            if (pinConfigured) {
                                "开锁与撤防属于高危操作，请输入你设置的成年安全审批码放行："
                            } else {
                                "你还没有设置安全审批码（默认 Fail-Closed 锁定），请先设置 4 位安全码。"
                            },
                            fontSize = 13.sp,
                            color = if (pinConfigured) MiColors.TextSecondary else MiColors.Danger,
                        )
                        if (pinConfigured) {
                            OutlinedTextField(
                                value = pinInput,
                                onValueChange = { pinInput = it },
                                label = { Text("安全审批码") },
                                visualTransformation = PasswordVisualTransformation(),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                },
                confirmButton = {
                    if (pinConfigured) {
                        Button(
                            colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                            onClick = {
                                val eng = engine ?: return@Button
                                scope.launch {
                                    runCatching {
                                        eng.confirmPendingApproval(
                                            token = pending.token,
                                            approvingMemberId = world?.roster?.members?.firstOrNull { it.role == MemberRole.ADMIN }?.id ?: "member_owner",
                                            adultPin = pinInput.trim(),
                                        )
                                    }.onSuccess {
                                        activePinApproval = null
                                        pinInput = ""
                                        refreshSnapshot()
                                        toast("已核身批准并执行：${pending.deviceName}")
                                    }.onFailure { toast(it.message ?: "安全码校验失败") }
                                }
                            },
                        ) { Text("确认放行") }
                    } else {
                        Button(
                            colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                            onClick = {
                                activePinApproval = null
                                pinInput = ""
                                showPinSetupDialog = true
                            },
                        ) { Text("立即设置安全码") }
                    }
                },
                dismissButton = {
                    TextButton(onClick = { activePinApproval = null; pinInput = "" }) { Text("取消") }
                },
            )
        }

        if (showPinSetupDialog) {
            val pinAlreadyConfigured = overview?.adultPinConfigured == true
            AlertDialog(
                onDismissRequest = { showPinSetupDialog = false; currentPinForChange = ""; newPinForSetup = "" },
                containerColor = MiColors.CardWhite,
                shape = RoundedCornerShape(24.dp),
                title = { Text(if (pinAlreadyConfigured) "修改安全审批码" else "设置 4 位安全审批码", fontWeight = FontWeight.Bold) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("用于门锁开锁、撤防及家庭快照导出前的安全确认，绝无默认密码。", fontSize = 12.sp, color = MiColors.TextSecondary)
                        if (pinAlreadyConfigured) {
                            OutlinedTextField(
                                value = currentPinForChange,
                                onValueChange = { currentPinForChange = it },
                                label = { Text("当前旧安全码") },
                                visualTransformation = PasswordVisualTransformation(),
                                singleLine = true,
                            )
                        }
                        OutlinedTextField(
                            value = newPinForSetup,
                            onValueChange = { newPinForSetup = it },
                            label = { Text("新安全码（至少 4 位数字）") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                        )
                    }
                },
                confirmButton = {
                    Button(
                        colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                        onClick = {
                            val eng = engine ?: return@Button
                            scope.launch {
                                runCatching {
                                    eng.setAdultApprovalPin(
                                        newPin = newPinForSetup.trim(),
                                        currentPin = if (pinAlreadyConfigured) currentPinForChange.trim() else null,
                                    )
                                }.onSuccess {
                                    showPinSetupDialog = false
                                    currentPinForChange = ""
                                    newPinForSetup = ""
                                    refreshSnapshot()
                                    toast("安全审批码已生效")
                                }.onFailure { toast(it.message ?: "设置失败") }
                            }
                        },
                    ) { Text("保存") }
                },
                dismissButton = {
                    TextButton(onClick = { showPinSetupDialog = false; currentPinForChange = ""; newPinForSetup = "" }) { Text("取消") }
                },
            )
        }

        if (showMiotConnectDialog) {
            val qrBitmap = remember(activeQrSession?.qrContentUrl) {
                activeQrSession?.qrContentUrl?.let { encodeQrImageBitmap(it) }
            }
            AlertDialog(
                onDismissRequest = { showMiotConnectDialog = false; activeQrSession = null; haTokenInput = "" },
                containerColor = MiColors.CardWhite,
                shape = RoundedCornerShape(26.dp),
                title = { Text("接入你的真实米家设备", fontWeight = FontWeight.Bold) },
                text = {
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        val st = miotStatus
                        Surface(shape = RoundedCornerShape(14.dp), color = MiColors.BrandSoft, modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = when (st?.activeDriverKind) {
                                    ActiveDriverKind.MIOT_CLOUD -> "已连入小米米家 · 同步 ${st.discoveredDeviceCount} 台真实设备"
                                    ActiveDriverKind.HOME_ASSISTANT -> "已连入 Home Assistant · 同步 ${st.discoveredDeviceCount} 台真实设备"
                                    else -> "当前尚未同步真实家庭设备"
                                },
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MiColors.Brand,
                                modifier = Modifier.padding(10.dp),
                            )
                        }
                        st?.lastSyncError?.let { err ->
                            Text("同步提示：$err", fontSize = 11.sp, color = MiColors.Danger)
                        }

                        Text("① 米家 App 免密扫码登录（推荐）", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = MiColors.TextPrimary)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = !qrGenerating && miotBridge != null,
                                colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                                shape = RoundedCornerShape(14.dp),
                                onClick = {
                                    val bridge = miotBridge ?: return@Button
                                    scope.launch {
                                        qrGenerating = true
                                        qrPollHint = "正在生成小米登录二维码..."
                                        runCatching { bridge.startXiaomiQrLogin("cn") }
                                            .onSuccess { resp ->
                                                activeQrSession = resp
                                                qrPollHint = "请用米家 App 或小米相机扫描下方二维码确认登录"
                                            }
                                            .onFailure { e ->
                                                activeQrSession = null
                                                qrPollHint = "生成二维码失败：${e.message}"
                                            }
                                        qrGenerating = false
                                    }
                                },
                            ) { Text(if (activeQrSession == null) "生成扫码登录码" else "刷新二维码", fontWeight = FontWeight.SemiBold) }

                            if (st?.activeDriverKind != ActiveDriverKind.MOCK) {
                                OutlinedButton(
                                    shape = RoundedCornerShape(14.dp),
                                    onClick = {
                                        val bridge = miotBridge ?: return@OutlinedButton
                                        scope.launch {
                                            runCatching { bridge.resetToMockSandbox(clearSavedCredentials = false) }
                                                .onSuccess { refreshSnapshot(); toast("已断开真实驱动") }
                                        }
                                    },
                                ) { Text("断开连接", color = MiColors.TextSecondary) }
                            }
                        }

                        if (qrBitmap != null) {
                            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                Image(
                                    bitmap = qrBitmap,
                                    contentDescription = "米家扫码登录二维码",
                                    modifier = Modifier
                                        .size(200.dp)
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(Color.White)
                                        .padding(6.dp),
                                )
                            }
                        }
                        qrPollHint?.let { hint ->
                            Text(hint, fontSize = 12.sp, color = MiColors.Brand)
                        }

                        val homes = st?.availableXiaomiHomes.orEmpty()
                        if (homes.size > 1) {
                            Text("选择要托管的米家家庭（单宅隔离防误控）：", fontSize = 12.sp, color = MiColors.TextSecondary)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                homes.forEach { h ->
                                    FilterChip(
                                        selected = h.homeId == st?.selectedXiaomiHomeId,
                                        onClick = {
                                            val bridge = miotBridge ?: return@FilterChip
                                            scope.launch {
                                                runCatching { bridge.selectXiaomiHome(h.homeId) }
                                                    .onSuccess { refreshSnapshot(); toast("已切换至 ${h.homeName}") }
                                                    .onFailure { toast(it.message ?: "切换失败") }
                                            }
                                        },
                                        label = { Text("${h.homeName} (${h.deviceCount})", fontSize = 12.sp) },
                                    )
                                }
                            }
                        }

                        HorizontalDivider(color = MiColors.Hairline)
                        Text("② Home Assistant 局域网接入（可选）", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = MiColors.TextPrimary)
                        OutlinedTextField(
                            value = haUrlInput,
                            onValueChange = { haUrlInput = it },
                            label = { Text("HA 地址（如 http://192.168.31.10:8123）", fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = haTokenInput,
                            onValueChange = { haTokenInput = it },
                            label = { Text("长期访问令牌 Token", fontSize = 12.sp) },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedButton(
                            shape = RoundedCornerShape(14.dp),
                            onClick = {
                                val bridge = miotBridge ?: return@OutlinedButton
                                scope.launch {
                                    runCatching { bridge.connectHomeAssistant(haUrlInput.trim(), haTokenInput.trim()) }
                                        .onSuccess { updated ->
                                            haTokenInput = ""
                                            refreshSnapshot()
                                            toast("已接入 Home Assistant（${updated.discoveredDeviceCount} 台设备）")
                                        }
                                        .onFailure { toast(it.message ?: "HA 连接失败") }
                                }
                            },
                        ) { Text("连接并同步 HA 设备") }

                        HorizontalDivider(color = MiColors.Hairline)
                        Text("③ 家人手机 Wi-Fi 到家探测（可选）", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = MiColors.TextPrimary)
                        val existingTargets = st?.lanWatchTargets.orEmpty()
                        existingTargets.forEach { t ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("• ${t.wifiDeviceTag} (${t.hostOrIp})", fontSize = 12.sp, color = MiColors.TextPrimary)
                                TextButton(
                                    onClick = {
                                        val bridge = miotBridge ?: return@TextButton
                                        scope.launch {
                                            runCatching { bridge.updateLanWatchTargets(existingTargets.filterNot { it.wifiDeviceTag == t.wifiDeviceTag }) }
                                                .onSuccess { refreshSnapshot() }
                                        }
                                    },
                                ) { Text("移除", fontSize = 11.sp, color = MiColors.Danger) }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = lanTagInput,
                                onValueChange = { lanTagInput = it },
                                label = { Text("设备名", fontSize = 11.sp) },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = lanIpInput,
                                onValueChange = { lanIpInput = it },
                                label = { Text("局域网 IP", fontSize = 11.sp) },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        OutlinedButton(
                            shape = RoundedCornerShape(14.dp),
                            onClick = {
                                val bridge = miotBridge ?: return@OutlinedButton
                                val ip = lanIpInput.trim()
                                val tag = lanTagInput.trim()
                                if (ip.isEmpty() || tag.isEmpty()) {
                                    toast("请填写设备名与局域网 IP")
                                    return@OutlinedButton
                                }
                                scope.launch {
                                    val next = existingTargets.filterNot { it.wifiDeviceTag == tag } + LanDeviceWatchTarget(tag, ip)
                                    runCatching { bridge.updateLanWatchTargets(next) }
                                        .onSuccess { lanIpInput = ""; refreshSnapshot(); toast("已添加 Wi-Fi 到家探测") }
                                        .onFailure { toast(it.message ?: "保存失败") }
                                }
                            },
                        ) { Text("添加手机 IP") }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showMiotConnectDialog = false; activeQrSession = null; haTokenInput = "" }) {
                        Text("完成", color = MiColors.Brand, fontWeight = FontWeight.Bold)
                    }
                },
            )
        }

        // Focused Family Companion Pairing Dialog (decoupled from Host Migration / Role Switch!)
        if (showFamilyPairDialog) {
            val pairingQrBitmap = remember(activePairingInvite?.qrUri) {
                activePairingInvite?.qrUri?.let { encodeQrImageBitmap(it) }
            }
            val allIps = remember { MilocoNsdCoordinator.detectAllHostIpv4Addresses() }
            var selectedPairIp by remember { mutableStateOf(allIps.firstOrNull()) }
            var pairMemberId by remember { mutableStateOf("member_adult") }
            var pairMemberRole by remember { mutableStateOf(MemberRole.MEMBER) }
            val chosenIp = selectedPairIp?.takeIf { it in allIps } ?: allIps.firstOrNull()
            val advertisedTlsUrl = chosenIp?.let { "https://$it:18443" }
            val pinConfigured = overview?.adultPinConfigured == true
            AlertDialog(
                onDismissRequest = { showFamilyPairDialog = false; activePairingInvite = null },
                containerColor = MiColors.CardWhite,
                shape = RoundedCornerShape(24.dp),
                title = { Text("配对家人手机", fontWeight = FontWeight.SemiBold) },
                text = {
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            "为家人生成 180 秒一次性配对二维码。家人打开应用扫码即可接入这个家。",
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                            color = MiColors.TextSecondary,
                        )
                        Text("选择权限角色", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = MiColors.TextPrimary)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(
                                Triple("member_admin_2", MemberRole.ADMIN, "管理员"),
                                Triple("member_adult", MemberRole.MEMBER, "成年家人"),
                                Triple("member_child", MemberRole.CHILD, "儿童受限"),
                                Triple("member_guest", MemberRole.GUEST, "访客/平板"),
                            ).forEach { (mId, role, label) ->
                                FilterChip(
                                    selected = pairMemberId == mId && pairMemberRole == role,
                                    onClick = { pairMemberId = mId; pairMemberRole = role },
                                    label = { Text(label, fontSize = 12.sp) },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = MiColors.BrandSoft,
                                        selectedLabelColor = MiColors.Brand,
                                    ),
                                )
                            }
                        }
                        if (allIps.size > 1) {
                            Text("连接地址", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = MiColors.TextPrimary)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                allIps.forEach { ip ->
                                    val tag = if (ip.startsWith("100.")) "Tailscale · $ip" else "局域网 · $ip"
                                    FilterChip(
                                        selected = chosenIp == ip,
                                        onClick = { selectedPairIp = ip },
                                        label = { Text(tag, fontSize = 12.sp) },
                                        colors = FilterChipDefaults.filterChipColors(
                                            selectedContainerColor = MiColors.BrandSoft,
                                            selectedLabelColor = MiColors.Brand,
                                        ),
                                    )
                                }
                            }
                        }
                        if (pinConfigured) {
                            OutlinedTextField(
                                value = adminActionPinInput,
                                onValueChange = { adminActionPinInput = it },
                                label = { Text("成年审批码") },
                                visualTransformation = PasswordVisualTransformation(),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        Button(
                            colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                val sec = securityManager ?: return@Button
                                val eng = engine ?: return@Button
                                scope.launch {
                                    runCatching {
                                        sec.createPairingChallenge(
                                            PairCreateRequest(
                                                memberId = pairMemberId,
                                                role = pairMemberRole,
                                                isPersonalDevice = pairMemberRole == MemberRole.ADMIN || pairMemberRole == MemberRole.MEMBER,
                                                advertisedHostUrl = advertisedTlsUrl,
                                                adultPin = adminActionPinInput.trim().ifEmpty { null },
                                            ),
                                            eng,
                                        )
                                    }.onSuccess { activePairingInvite = it; toast("已生成 180 秒一次性配对二维码") }
                                        .onFailure { toast(it.message ?: "生成配对码失败") }
                                }
                            },
                        ) { Text(if (activePairingInvite == null) "生成配对二维码" else "重新生成二维码", fontSize = 14.sp, fontWeight = FontWeight.Medium) }

                        activePairingInvite?.let { inv ->
                            if (pairingQrBitmap != null) {
                                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                    Image(
                                        bitmap = pairingQrBitmap,
                                        contentDescription = "配对码",
                                        modifier = Modifier
                                            .size(188.dp)
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(Color.White)
                                            .padding(6.dp),
                                    )
                                }
                            }
                            Text(
                                "6 位核验码：${inv.sixDigitCode}",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MiColors.Brand,
                            )
                        }
                        hostCertFp?.let { fp ->
                            Text("本机证书指纹：${fp.take(16)}…${fp.takeLast(8)}", fontSize = 11.sp, color = MiColors.TextMuted)
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showFamilyPairDialog = false; activePairingInvite = null }) {
                        Text("完成", color = MiColors.Brand, fontWeight = FontWeight.SemiBold)
                    }
                },
            )
        }

        // Focused Host Migration & Role Switch Dialog (strictly in System Settings -> 家庭安全!)
        if (showHostMigrationDialog) {
            val pinConfigured = overview?.adultPinConfigured == true
            AlertDialog(
                onDismissRequest = { showHostMigrationDialog = false; migrationPassphrase = "" },
                containerColor = MiColors.CardWhite,
                shape = RoundedCornerShape(24.dp),
                title = { Text("迁移家庭或更换主机", fontWeight = FontWeight.SemiBold) },
                text = {
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            "换新主机时，可将本机家庭档案、家规与记忆用 AES-256-GCM 加密导出并在新主机导入接管。",
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                            color = MiColors.TextSecondary,
                        )
                        if (pinConfigured) {
                            OutlinedTextField(
                                value = adminActionPinInput,
                                onValueChange = { adminActionPinInput = it },
                                label = { Text("成年审批码（导出前验证）") },
                                visualTransformation = PasswordVisualTransformation(),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        OutlinedTextField(
                            value = migrationPassphrase,
                            onValueChange = { migrationPassphrase = it },
                            label = { Text("加密口令（至少 8 位）") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = encryptedMigrationJson,
                            onValueChange = { encryptedMigrationJson = it },
                            label = { Text("加密快照 JSON（导出结果或待导入内容）") },
                            maxLines = 3,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        var confirmDecommissionExport by remember { mutableStateOf(false) }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton(
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp),
                                onClick = {
                                    val sec = securityManager ?: return@OutlinedButton
                                    val eng = engine ?: return@OutlinedButton
                                    scope.launch {
                                        runCatching {
                                            val v2 = sec.exportEncryptedSnapshotV2(
                                                engine = eng,
                                                passphrase = migrationPassphrase,
                                                handoverDecommission = false,
                                                adultPin = adminActionPinInput.trim().ifEmpty { null },
                                            )
                                            MilocoStore.json.encodeToString(EncryptedHomeSnapshotV2.serializer(), v2)
                                        }.onSuccess { encryptedMigrationJson = it; refreshSnapshot(); toast("已导出加密备份，本机继续正常运行") }
                                            .onFailure { toast(it.message ?: "导出备份失败") }
                                    }
                                },
                            ) { Text("导出备份", fontSize = 13.sp) }
                            Button(
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.buttonColors(containerColor = MiColors.Brand, contentColor = MiColors.OnBrand),
                                shape = RoundedCornerShape(12.dp),
                                onClick = {
                                    scope.launch {
                                        runCatching {
                                            val parsed = MilocoStore.json.decodeFromString(EncryptedHomeSnapshotV2.serializer(), encryptedMigrationJson.trim())
                                            HostRuntime.importEncryptedMigrationAndReload(parsed, migrationPassphrase)
                                        }.onSuccess { migrationPassphrase = ""; showHostMigrationDialog = false; toast("已导入并热重载") }
                                            .onFailure { toast(it.message ?: "导入失败") }
                                    }
                                },
                            ) { Text("导入接管", fontSize = 13.sp) }
                        }

                        if (!confirmDecommissionExport) {
                            TextButton(
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { confirmDecommissionExport = true },
                            ) {
                                Text("更换主机：导出快照并让本机退位待命", color = MiColors.Warn, fontSize = 12.sp)
                            }
                        } else {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MiColors.WarnSoft,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        "退位导出会清空待审批队列并让本机停止自动控家，仅在准备由新主机接管时使用。",
                                        fontSize = 12.sp,
                                        lineHeight = 17.sp,
                                        color = MiColors.Warn,
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TextButton(onClick = { confirmDecommissionExport = false }) {
                                            Text("取消", fontSize = 12.sp, color = MiColors.TextSecondary)
                                        }
                                        Button(
                                            colors = ButtonDefaults.buttonColors(containerColor = MiColors.Warn, contentColor = Color.White),
                                            shape = RoundedCornerShape(10.dp),
                                            onClick = {
                                                val sec = securityManager ?: return@Button
                                                val eng = engine ?: return@Button
                                                scope.launch {
                                                    runCatching {
                                                        val v2 = sec.exportEncryptedSnapshotV2(
                                                            engine = eng,
                                                            passphrase = migrationPassphrase,
                                                            handoverDecommission = true,
                                                            adultPin = adminActionPinInput.trim().ifEmpty { null },
                                                        )
                                                        MilocoStore.json.encodeToString(EncryptedHomeSnapshotV2.serializer(), v2)
                                                    }.onSuccess {
                                                        encryptedMigrationJson = it
                                                        confirmDecommissionExport = false
                                                        refreshSnapshot()
                                                        toast("已导出迁移快照，本机已退位待命")
                                                    }.onFailure { toast(it.message ?: "退位导出失败") }
                                                }
                                            },
                                        ) { Text("确认导出并退位", fontSize = 12.sp) }
                                    }
                                }
                            }
                        }

                        HorizontalDivider(color = MiColors.Hairline)
                        Text("将本机改为家人随身副机", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = MiColors.TextPrimary)
                        Text(
                            "仅当家中已有另一台常驻主机时使用，切换后本机不再运行看家引擎，改为扫码连接主机。",
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = MiColors.TextMuted,
                        )
                        OutlinedButton(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            onClick = {
                                showHostMigrationDialog = false
                                scope.launch { onSwitchRole(LocalRolePreference.COMPANION_CLIENT) }
                            },
                        ) { Text("切换本机为随身副机", color = MiColors.Danger, fontSize = 13.sp) }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showHostMigrationDialog = false; migrationPassphrase = "" }) {
                        Text("关闭", color = MiColors.Brand, fontWeight = FontWeight.SemiBold)
                    }
                },
            )
        }

        if (flywheelExportJson != null) {
            AlertDialog(
                onDismissRequest = { flywheelExportJson = null },
                containerColor = MiColors.CardWhite,
                shape = RoundedCornerShape(24.dp),
                title = { Text("脱敏评测集导出（零隐私 PII）", fontWeight = FontWeight.Bold) },
                text = {
                    OutlinedTextField(
                        value = flywheelExportJson.orEmpty(),
                        onValueChange = {},
                        readOnly = true,
                        maxLines = 10,
                    )
                },
                confirmButton = { TextButton(onClick = { flywheelExportJson = null }) { Text("关闭") } },
            )
        }

        // Pure-Black OLED Standby Clock Mode
        if (standbyClockActive) {
            MiPureBlackOledStandbyScreen(
                nowMs = nowTickMs,
                overview = overview,
                lastWake = recentWakes.firstOrNull(),
                onApproveClick = { activePinApproval = it },
                onExitStandby = { standbyClockActive = false },
            )
            return@MiHomeTheme
        }

        // v6 Full 5-Tab Native Engineering Inspector Sheet (Mind / Eyes / FastQA Traces / Ears + Mic Meter / Nerves + Kitchen Appliances)
        androidx.activity.compose.BackHandler(enabled = showEngineeringSheet) {
            showEngineeringSheet = false
        }
        if (showEngineeringSheet) {
            MiEngineeringInspectorSheet(
                initialTab = engineeringInitialTab,
                world = world,
                livingSituation = livingSituation,
                hardwareProfile = shadowGateStats?.hardwareProfile ?: hardwareProfile,
                fastQaAvailable = (HostRuntime.harnessFlow.value ?: harness)?.isFastQaAvailable() == true,
                recentDecisionTraces = recentDecisionTraces,
                activeWatchEpisodes = activeWatchEpisodes,
                episodes = episodes,
                recentEvents = recentEvents,
                cameraStatusProvider = { camId ->
                    val missLabel = HostRuntime.cameraLiveStatusLabel(camId)
                    if (!missLabel.isNullOrBlank()) {
                        missLabel
                    } else if (HostRuntime.isMiotCameraFresh(camId)) {
                        "画面正常"
                    } else {
                        val hub = HostRuntime.cameraHubFlow.value ?: cameraHub
                        val spec = world?.topology?.cameras?.firstOrNull { it.id == camId }
                        if (hub == null || spec == null) {
                            null
                        } else {
                            when (hub.cameraHealthState(camId, spec)) {
                                com.miloco.core.domain.CameraHealthState.ONLINE -> "画面正常"
                                com.miloco.core.domain.CameraHealthState.SHUTTER_SLEEP -> "镜头休眠"
                                com.miloco.core.domain.CameraHealthState.OFFLINE_OR_IDLE -> {
                                    val hasUrl = !hub.listRegisteredSnapshotUrls()[camId].isNullOrBlank()
                                    val isMiotCam = spec.id.startsWith("cam_miot_") || spec.linkedDeviceIds.isNotEmpty()
                                    when {
                                        isMiotCam -> "米家直连待命"
                                        hasUrl || camId == "cam_living" -> "暂无画面"
                                        else -> "未接画面"
                                    }
                                }
                            }
                        }
                    }
                },
                hostMicEnabled = hostMicEnabled,
                hostMicRoomId = hostMicRoomId,
                hostMicStatus = hostMicStatus,
                perceptionPaused = overview?.perceptionPaused == true,
                acousticMeterProvider = { HostRuntime.hostAcousticGate.meterSnapshot() },
                onToggleHostMic = ::toggleHostMic,
                onSelectHostMicRoom = { rId ->
                    val label = world?.topology?.roomName(rId) ?: rId
                    HostRuntime.setHostMicRoomId(rId, label)
                    toast("已将手机临时环境耳绑定到「$label」")
                },
                onOpenAiSettings = {
                    showEngineeringSheet = false
                    selectedTab = MiNavTab.MINE
                    mineSubPage = MineSubPage.AI_ENGINE
                },
                onOpenCameraGovernance = {
                    showEngineeringSheet = false
                    selectedTab = MiNavTab.MINE
                    mineSubPage = MineSubPage.CAMERAS
                },
                onRefreshNow = {
                    scope.launch {
                        HostRuntime.refreshInferenceWorkerStatus()
                        refreshSnapshot()
                    }
                },
                onLoadEvidenceFrame = { camId, frameId ->
                    HostRuntime.readEvidenceFrame(camId, frameId)
                },
                onCopyTraceJson = { rawJson ->
                    runCatching {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                        cm?.setPrimaryClip(android.content.ClipData.newPlainText("miloco_trace", rawJson))
                    }.onSuccess { toast("已复制完整工程追踪 JSON") }
                },
                snackbarHost = { SnackbarHost(snackbarHostState) },
                onDismiss = { showEngineeringSheet = false },
            )
            return@MiHomeTheme
        }

        // Optional Companion Client Mode
        if (localRole == LocalRolePreference.COMPANION_CLIENT) {
            Scaffold(
                containerColor = MiColors.CanvasBg,
                snackbarHost = { SnackbarHost(snackbarHostState) },
            ) { innerPadding ->
                MiCompanionClientScreen(
                    isTabletHardware = isTabletHardware,
                    isActivityInForeground = isActivityInForeground,
                    pendingDeepLinkPairUri = pendingDeepLinkPairUri,
                    onConsumeDeepLinkPairUri = onConsumeDeepLinkPairUri,
                    discoveredHosts = discoveredHosts,
                    companionClient = companionClient,
                    modifier = Modifier.padding(innerPadding),
                    onToast = ::toast,
                    onSignApprovalWithBiometric = onSignApprovalWithBiometric,
                    onSwitchBackToStandaloneHost = {
                        scope.launch {
                            runCatching { onSwitchRole(LocalRolePreference.HOME_HOST) }
                                .onFailure { toast(it.message ?: "切换失败") }
                        }
                    },
                    otaCheckResult = otaCheckResult,
                    otaChecking = otaChecking,
                    otaDownloadProgress = otaDownloadProgress,
                    onManualOtaCheck = { runOtaCheck(manual = true) },
                    onTriggerOtaInstall = { check -> runOtaDownloadAndInstall(check) },
                )
            }
            return@MiHomeTheme
        }

        // Back-press unwinds nested subpages cleanly on both Mine and Smart tabs
        androidx.activity.compose.BackHandler(enabled = selectedTab == MiNavTab.MINE && mineSubPage != MineSubPage.OVERVIEW) {
            mineSubPage = MineSubPage.OVERVIEW
        }
        androidx.activity.compose.BackHandler(enabled = selectedTab == MiNavTab.SMART && smartSubPage != SmartSubPage.OVERVIEW) {
            smartSubPage = SmartSubPage.OVERVIEW
        }

        val imeVisible = WindowInsets.isImeVisible

        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val useWideRail = maxWidth >= 600.dp
            val deviceCols = if (maxWidth >= 820.dp) 3 else 2

            Scaffold(
                containerColor = if (selectedTab == MiNavTab.BUTLER && !LocalMiPalette.current.isDark) MiColors.CardWhite else MiColors.CanvasBg,
                snackbarHost = { SnackbarHost(snackbarHostState) },
                bottomBar = {
                    val hideBottomForIme = selectedTab == MiNavTab.BUTLER && imeVisible
                    if (!useWideRail && !hideBottomForIme) {
                        MiBottomNavigationBar(
                            items = MiNavTab.entries.map { it.name to it.title },
                            selectedKey = selectedTab.name,
                            onSelect = { key ->
                                val tab = MiNavTab.valueOf(key)
                                if (tab == MiNavTab.MINE && selectedTab == MiNavTab.MINE) {
                                    mineSubPage = MineSubPage.OVERVIEW
                                }
                                if (tab == MiNavTab.SMART && selectedTab == MiNavTab.SMART) {
                                    smartSubPage = SmartSubPage.OVERVIEW
                                }
                                selectedTab = tab
                            },
                        )
                    }
                },
            ) { innerPadding ->
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                ) {
                    if (useWideRail) {
                        NavigationRail(containerColor = MiColors.CardWhite) {
                            Spacer(modifier = Modifier.height(12.dp))
                            MiNavTab.entries.forEach { tab ->
                                val isSel = selectedTab == tab
                                NavigationRailItem(
                                    selected = isSel,
                                    onClick = {
                                        if (tab == MiNavTab.MINE && selectedTab == MiNavTab.MINE) {
                                            mineSubPage = MineSubPage.OVERVIEW
                                        }
                                        if (tab == MiNavTab.SMART && selectedTab == MiNavTab.SMART) {
                                            smartSubPage = SmartSubPage.OVERVIEW
                                        }
                                        selectedTab = tab
                                    },
                                    icon = {
                                        MiNavVectorIcon(
                                            tabKey = tab.name,
                                            tint = if (isSel) MiColors.Brand else MiColors.TextSecondary,
                                            filled = isSel,
                                        )
                                    },
                                    label = { Text(tab.title, fontSize = 12.sp) },
                                    colors = NavigationRailItemDefaults.colors(
                                        selectedIconColor = MiColors.Brand,
                                        selectedTextColor = MiColors.Brand,
                                        indicatorColor = MiColors.BrandSoft,
                                        unselectedIconColor = MiColors.TextSecondary,
                                        unselectedTextColor = MiColors.TextSecondary,
                                    ),
                                )
                            }
                        }
                    }

                    val contentModifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()

                    when (selectedTab) {
                        MiNavTab.HOME -> {
                            val isBootHydrating = engine == null && hasCachedRealAccount
                            val isRealConnected = miotStatus?.activeDriverKind != null && miotStatus?.activeDriverKind != ActiveDriverKind.MOCK
                            val allRooms = world?.rooms.orEmpty()
                            val rooms = if (isRealConnected) {
                                allRooms.filter { it.devices.isNotEmpty() }.ifEmpty { allRooms }
                            } else {
                                allRooms
                            }
                            val selectedXiaomiHomeName = miotStatus?.availableXiaomiHomes
                                ?.firstOrNull { it.homeId == miotStatus?.selectedXiaomiHomeId }
                                ?.homeName
                            val availableHomes = miotStatus?.availableXiaomiHomes.orEmpty()
                            val canQuickSwitchHome = isRealConnected && availableHomes.size > 1

                            MiDevicesTabScreen(
                                homeName = selectedXiaomiHomeName ?: overview?.homeName ?: cachedHomeName ?: "我的家",
                                canQuickSwitchHome = canQuickSwitchHome,
                                isRealConnected = isRealConnected,
                                isBootHydrating = isBootHydrating,
                                bootSyncingCloud = bootSyncingCloud,
                                demoSandboxEnabled = demoSandboxEnabled,
                                refreshingDevices = refreshingDevices,
                                deviceCols = deviceCols,
                                houseMode = overview?.houseMode ?: HouseMode.HOME,
                                perceptionPaused = overview?.perceptionPaused == true,
                                hostRunState = overview?.hostRunState,
                                weatherSnapshot = weatherSnapshot,
                                miotStatus = miotStatus,
                                rooms = rooms,
                                selectedRoomFilter = selectedRoomFilter,
                                livingSituation = livingSituation,
                                pendingApprovals = overview?.pendingApprovals.orEmpty(),
                                nowTickMs = nowTickMs,
                                onSelectRoomFilter = { selectedRoomFilter = it },
                                onSelectHouseMode = { mode ->
                                    val eng = engine ?: return@MiDevicesTabScreen
                                    scope.launch {
                                        eng.setHouseMode(mode)
                                        refreshSnapshot()
                                        toast("已切换家庭模式")
                                    }
                                },
                                onOpenHomeSwitcher = { showHomeSwitcherDialog = true },
                                onOpenAddDevice = { showMiotConnectDialog = true },
                                onOpenWeatherDetail = {
                                    selectedTab = MiNavTab.SMART
                                    smartSubPage = SmartSubPage.WEATHER
                                },
                                onRefreshDevices = {
                                    val bridge = HostRuntime.miotBridgeFlow.value ?: miotBridge ?: return@MiDevicesTabScreen
                                    scope.launch {
                                        refreshingDevices = true
                                        runCatching { bridge.refreshDevicesNow() }
                                            .onSuccess {
                                                refreshSnapshot()
                                                toast("已同步 ${it.discoveredDeviceCount} 台设备")
                                            }
                                            .onFailure { toast(it.message ?: "刷新设备失败") }
                                        refreshingDevices = false
                                    }
                                },
                                onResumePerception = {
                                    val eng = HostRuntime.engineFlow.value ?: engine ?: return@MiDevicesTabScreen
                                    scope.launch {
                                        eng.setPerceptionPaused(false)
                                        refreshSnapshot()
                                        toast("已恢复背景感知")
                                    }
                                },
                                onResumeHostFromStandby = {
                                    val eng = HostRuntime.engineFlow.value ?: engine ?: return@MiDevicesTabScreen
                                    scope.launch {
                                        runCatching { eng.resumeHostFromStandby() }
                                            .onSuccess { refreshSnapshot(); toast("已恢复本机值守") }
                                            .onFailure { toast(it.message ?: "恢复失败") }
                                    }
                                },
                                onOpenPinApproval = { activePinApproval = it },
                                onEnableDemoSandbox = {
                                    HostRuntime.setDemoSandboxEnabled(true)
                                    toast("已开启样板间体验")
                                },
                                onQuickPowerToggle = { dev -> sendDeviceControl(dev, "on", !dev.isPoweredOn()) },
                                onOpenDeviceDetail = { dev -> activeDeviceControlId = dev.id },
                                modifier = contentModifier,
                            )
                        }

                        MiNavTab.BUTLER -> {
                            val pendingApprovalsButler = overview?.pendingApprovals.orEmpty()
                            val hasUrgentBanner = pendingApprovalsButler.isNotEmpty() ||
                                (brainSource == ButlerBrainSource.CLOUD_GATEWAY && llmHealth.state == LlmHealthState.CONFIG_ERROR)
                            MiButlerChatScreen(
                                chatPage = chatPage,
                                loadHistoryPage = { offset ->
                                    withContext(Dispatchers.IO) {
                                        (HostRuntime.engineFlow.value ?: engine)?.store?.readChatEpisodePage(historyOffset = offset)
                                    }
                                },
                                butlerThinking = butlerThinking,
                                pendingUserMessage = pendingUserMessage,
                                failedUserMessage = failedUserMessage,
                                onRetryFailedMessage = {
                                    failedUserMessage?.let { retryText -> submitAskButler(retryText, null) }
                                },
                                onEditFailedMessage = {
                                    failedUserMessage?.let { editText ->
                                        quickAskInput = editText
                                        failedUserMessage = null
                                    }
                                },
                                onDismissFailedMessage = { failedUserMessage = null },
                                draftInput = quickAskInput,
                                onDraftChange = { quickAskInput = it },
                                onSendMessage = { text, effOverride -> submitAskButler(text, effOverride) },
                                onOpenEngineeringSheet = { tab ->
                                    engineeringInitialTab = tab
                                    showEngineeringSheet = true
                                    scope.launch { refreshSnapshot() }
                                },
                                onOpenCameraSettings = {
                                    selectedTab = MiNavTab.MINE
                                    mineSubPage = MineSubPage.CAMERAS
                                },
                                hostMicEnabled = hostMicEnabled,
                                hostMicRoomId = hostMicRoomId,
                                hostMicRoomName = world?.topology?.roomName(hostMicRoomId) ?: hostMicRoomId,
                                hostMicStatus = hostMicStatus,
                                perceptionPaused = overview?.perceptionPaused == true,
                                availableRoomsForEar = world?.topology?.rooms.orEmpty().map { r ->
                                    val hasSpeaker = world?.rooms
                                        ?.firstOrNull { it.roomId == r.id }
                                        ?.devices
                                        ?.any { it.category == com.miloco.core.domain.DeviceCategory.SPEAKER && it.online } == true
                                    Triple(r.id, r.name, hasSpeaker)
                                },
                                onToggleHostMic = ::toggleHostMic,
                                onSelectHostMicRoom = { rId ->
                                    HostRuntime.setHostMicRoomId(rId)
                                    val label = world?.topology?.roomName(rId) ?: rId
                                    toast("已将手机临时环境耳绑定到「$label」")
                                },
                                engineeringMode = engineeringChatMode,
                                onToggleEngineeringMode = { enabled ->
                                    HostRuntime.setEngineeringChatMode(enabled)
                                    toast(if (enabled) "已切换到工程模式（显示每轮完整上下文与决策链路）" else "已切换到普通对话模式")
                                },
                                liveProgress = butlerLiveProgress,
                                nowTickMs = nowTickMs,
                                urgentAlertSlot = if (!hasUrgentBanner) null else {
                                    {
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 16.dp, vertical = 4.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            if (pendingApprovalsButler.isNotEmpty()) {
                                                val firstAppr = pendingApprovalsButler.first()
                                                Surface(
                                                    shape = RoundedCornerShape(12.dp),
                                                    color = MiColors.WarnSoft,
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .clip(RoundedCornerShape(12.dp))
                                                        .clickable { activePinApproval = firstAppr },
                                                ) {
                                                    Row(
                                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                                        horizontalArrangement = Arrangement.SpaceBetween,
                                                        verticalAlignment = Alignment.CenterVertically,
                                                    ) {
                                                        Text(
                                                            "待审批（${pendingApprovalsButler.size}）：${firstAppr.reason?.takeIf { it.isNotBlank() } ?: firstAppr.deviceName}",
                                                            fontSize = 13.sp,
                                                            fontWeight = FontWeight.Medium,
                                                            color = MiColors.Warn,
                                                            modifier = Modifier.weight(1f),
                                                        )
                                                        Text("去核身", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = MiColors.Warn)
                                                    }
                                                }
                                            }
                                            if (brainSource == ButlerBrainSource.CLOUD_GATEWAY && llmHealth.state == LlmHealthState.CONFIG_ERROR) {
                                                Surface(
                                                    shape = RoundedCornerShape(12.dp),
                                                    color = MiColors.DangerSoft,
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .clip(RoundedCornerShape(12.dp))
                                                        .clickable {
                                                            selectedTab = MiNavTab.MINE
                                                            mineSubPage = MineSubPage.AI_ENGINE
                                                        },
                                                ) {
                                                    Row(
                                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                                        horizontalArrangement = Arrangement.SpaceBetween,
                                                        verticalAlignment = Alignment.CenterVertically,
                                                    ) {
                                                        Text(
                                                            "云端模型配置异常：${llmHealth.message.ifBlank { "点此检查密钥或模型" }}",
                                                            fontSize = 13.sp,
                                                            fontWeight = FontWeight.Medium,
                                                            color = MiColors.Danger,
                                                            modifier = Modifier.weight(1f),
                                                        )
                                                        Text("去修复", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = MiColors.Danger)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                },
                                modifier = contentModifier,
                            )
                        }

                        MiNavTab.SMART -> {
                            val knownRoomNames = remember(world) {
                                world?.rooms
                                    ?.filter { it.devices.isNotEmpty() }
                                    ?.map { it.roomName }
                                    ?.ifEmpty { world?.rooms?.map { it.roomName }.orEmpty() }
                                    .orEmpty()
                            }
                            MiSmartTabScreen(
                                subPage = smartSubPage,
                                onChangeSubPage = { smartSubPage = it },
                                manualScenes = manualScenes,
                                inFlightSceneIds = inFlightSceneIds,
                                scheduledReminders = scheduledReminders,
                                semanticWatches = semanticWatches,
                                activeWatchEpisodes = activeWatchEpisodes,
                                episodes = activityEpisodes,
                                handoverBriefing = handoverBriefing,
                                proposals = proposals,
                                memories = memories,
                                profile = householdProfile,
                                knownRoomNames = knownRoomNames,
                                weatherSnapshot = weatherSnapshot,
                                onExecuteScene = { sc ->
                                    val eng = HostRuntime.engineFlow.value ?: engine ?: return@MiSmartTabScreen
                                    if (sc.sceneId in inFlightSceneIds) return@MiSmartTabScreen
                                    scope.launch {
                                        inFlightSceneIds = inFlightSceneIds + sc.sceneId
                                        try {
                                            runCatching {
                                                eng.executeScene(
                                                    sceneId = sc.sceneId,
                                                    actor = CommandActor.Resident(world?.roster?.members?.firstOrNull { it.role == MemberRole.ADMIN }?.id ?: "member_owner"),
                                                    reason = "智能页一键触发",
                                                )
                                            }.onSuccess {
                                                refreshSnapshot()
                                                toast("已执行场景「${it.name}」")
                                            }.onFailure { err ->
                                                toast(err.message ?: "场景执行失败")
                                            }
                                        } finally {
                                            inFlightSceneIds = inFlightSceneIds - sc.sceneId
                                        }
                                    }
                                },
                                onSaveReminder = { rem ->
                                    val eng = HostRuntime.engineFlow.value ?: engine ?: return@MiSmartTabScreen
                                    scope.launch {
                                        eng.store.saveScheduledReminder(rem)
                                        refreshSnapshot()
                                        toast("已保存提醒「${rem.title}」")
                                    }
                                },
                                onDeleteReminder = { id ->
                                    val eng = HostRuntime.engineFlow.value ?: engine ?: return@MiSmartTabScreen
                                    scope.launch {
                                        eng.store.deleteScheduledReminder(id)
                                        refreshSnapshot()
                                        toast("已删除定时提醒")
                                    }
                                },
                                onSaveSemanticWatch = { rule ->
                                    val eng = HostRuntime.engineFlow.value ?: engine ?: return@MiSmartTabScreen
                                    val h = HostRuntime.harnessFlow.value ?: harness
                                    scope.launch {
                                        eng.store.saveSemanticWatch(rule)
                                        h?.semanticWatchEvaluator?.clearStateFor(rule.watchId)
                                        refreshSnapshot()
                                        toast("已保存看护「${rule.title}」")
                                    }
                                },
                                onDeleteSemanticWatch = { id ->
                                    val eng = HostRuntime.engineFlow.value ?: engine ?: return@MiSmartTabScreen
                                    val h = HostRuntime.harnessFlow.value ?: harness
                                    scope.launch {
                                        h?.semanticWatchEvaluator?.clearStateFor(id)
                                        eng.store.deleteSemanticWatch(id)
                                        refreshSnapshot()
                                        toast("已删除看护规则")
                                    }
                                },
                                onCancelActiveWatch = { epId ->
                                    val h = HostRuntime.harnessFlow.value ?: harness ?: return@MiSmartTabScreen
                                    scope.launch {
                                        h.watchRegistry.cancelWatch(epId)
                                        refreshSnapshot()
                                        toast("已结束临时盯守")
                                    }
                                },
                                onAcceptProposal = { prop ->
                                    val eng = HostRuntime.engineFlow.value ?: engine ?: return@MiSmartTabScreen
                                    scope.launch {
                                        eng.store.updateRuleProposalStatus(prop.proposalId, "ACCEPTED_FOR_MIHOME")
                                        refreshSnapshot()
                                        toast("已采纳「${prop.title}」")
                                    }
                                },
                                onDismissProposal = { prop ->
                                    val eng = HostRuntime.engineFlow.value ?: engine ?: return@MiSmartTabScreen
                                    scope.launch {
                                        eng.store.updateRuleProposalStatus(prop.proposalId, "DISMISSED")
                                        refreshSnapshot()
                                    }
                                },
                                dreamingCard = {
                                    MiDreamingReportCard(
                                        state = dreaming,
                                        role = MemberRole.ADMIN,
                                        foreground = isActivityInForeground,
                                        loadReport = {
                                            val eng = HostRuntime.engineFlow.value ?: engine ?: error("家庭主机尚未就绪")
                                            withContext(Dispatchers.IO) { eng.store.getKv<DreamingReport>(KV_LAST_DREAMING_REPORT) }
                                        },
                                        runDreaming = {
                                            val h = HostRuntime.harnessFlow.value ?: harness ?: error("家庭主机尚未就绪")
                                            withContext(Dispatchers.IO) { h.runManualDreaming(triggerSource = "MANUAL_API") }
                                        },
                                        resolveSuggestion = { id, action ->
                                            val h = HostRuntime.harnessFlow.value ?: harness ?: error("家庭主机尚未就绪")
                                            withContext(Dispatchers.IO) { h.resolveDreamingSuggestion(id, action) }
                                        },
                                        onToast = ::toast,
                                        onChanged = { refreshSnapshot() },
                                    )
                                },
                                onAddHouseRule = { ruleText ->
                                    val h = HostRuntime.harnessFlow.value ?: harness
                                    val eng = HostRuntime.engineFlow.value ?: engine ?: return@MiSmartTabScreen
                                    scope.launch {
                                        if (h != null) {
                                            h.memoryManager.recordUserToldNote(ruleText)
                                        } else {
                                            eng.store.saveMemoryEntry(
                                                MemoryEntry(
                                                    memoryId = "note_${MilocoStore.sha256Hex(ruleText).take(10)}",
                                                    tier = MemoryTier.CONFIRMED,
                                                    sourceKind = MemorySourceKind.USER_TOLD,
                                                    content = ruleText,
                                                    updatedAtMs = System.currentTimeMillis(),
                                                ),
                                            )
                                        }
                                        refreshSnapshot()
                                        toast("已记住这条家规")
                                    }
                                },
                                onInspectMemory = { inspectingMemory = it },
                                onSaveProfile = { updated ->
                                    householdProfile = updated
                                    scope.launch {
                                        runCatching { HostRuntime.saveHouseholdProfile(updated) }
                                            .onFailure { toast(it.message ?: "保存家庭档案失败") }
                                    }
                                },
                                onSetLocationByCity = { query ->
                                    val (updated, snap) = HostRuntime.setHomeLocationByCityQuery(query)
                                    householdProfile = updated
                                    toast(
                                        snap?.let { "已更新天气：${it.locationLabel} ${it.currentConditionLabel} ${"%.0f".format(it.currentTempC)}°" }
                                            ?: "已保存位置「${updated.formattedLocationLabel()}」",
                                    )
                                },
                                onRequestCoarsePhoneLocation = {
                                    coarseLocationPermLauncher.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
                                },
                                onRefreshWeather = {
                                    val prevFetchedAt = weatherSnapshot?.fetchedAtMs ?: 0L
                                    val snap = HostRuntime.refreshHomeWeather(forceRefresh = true)
                                    toast(
                                        when {
                                            snap == null -> "暂时无法获取天气"
                                            snap.fetchedAtMs > prevFetchedAt -> "天气已更新：${snap.locationLabel} ${snap.currentConditionLabel} ${"%.0f".format(snap.currentTempC)}°"
                                            else -> "刷新未成功，当前显示上次缓存天气"
                                        },
                                    )
                                },
                                onImportAvatarUri = { uri, memberId ->
                                    HostRuntime.copyMemberAvatarToPrivateStorage(uri, memberId)
                                },
                                onStartOnboardingInterview = { startOnboardingInterview() },
                                onLoadEvidenceFrame = { camId, frameId -> HostRuntime.readEvidenceFrame(camId, frameId) },
                                onIsEvidenceFrameEvicted = { camId, frameId -> HostRuntime.wasEvidenceFrameEvicted(camId, frameId) },
                                onSubmitCorrectionFeedback = { ep, ruleText, sharePack ->
                                    val h = HostRuntime.harnessFlow.value ?: harness
                                    scope.launch {
                                        runCatching {
                                            h?.memoryManager?.recordUserToldNote(
                                                note = "纠偏经验（针对「${ep.auditSummary.take(28)}」）：$ruleText",
                                                roomId = ep.roomId,
                                            )
                                            refreshSnapshot()
                                            if (sharePack) {
                                                HostRuntime.exportAndShareDiagnosticPack(
                                                    context = context,
                                                    appVersion = "v$curAppVersionName",
                                                    userFeedbackNote = ruleText,
                                                )
                                            }
                                        }.onSuccess {
                                            toast(if (sharePack) "已记住家规并导出诊断包" else "已记住这条纠偏经验")
                                        }.onFailure { toast(it.message ?: "提交反馈失败") }
                                    }
                                },
                                onCopyTraceJson = { rawJson ->
                                    runCatching {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                        cm.setPrimaryClip(android.content.ClipData.newPlainText("Miloco Trace", rawJson))
                                    }.onSuccess { toast("已复制记录 JSON") }
                                        .onFailure { toast("复制失败") }
                                },
                                onToast = ::toast,
                                modifier = contentModifier,
                            )
                        }

                        MiNavTab.MINE -> {
                            val (kfCount, kfBytes) = remember(episodes.size, recentEvents.size) {
                                HostRuntime.keyframeCacheSummary()
                            }
                            val activeHomeNameMine = miotStatus?.availableXiaomiHomes
                                ?.firstOrNull { it.homeId == miotStatus?.selectedXiaomiHomeId }
                                ?.homeName
                                ?: world?.homeName
                                ?: cachedHomeName
                                ?: "我的家"
                            val allMineDevices = remember(world) {
                                world?.rooms?.flatMap { it.devices }.orEmpty()
                            }
                            val onlineDevCountMine = allMineDevices.takeIf { it.isNotEmpty() }?.count { it.online }
                            val enabledCamCountMine = world?.topology?.cameras?.count { it.enabled } ?: 0

                            if (mineSubPage == MineSubPage.OVERVIEW) {
                                MiMineOverviewContent(
                                    homeName = activeHomeNameMine,
                                    deviceCount = miotStatus?.discoveredDeviceCount ?: allMineDevices.size,
                                    onlineDeviceCount = onlineDevCountMine,
                                    canSwitchHome = (miotStatus?.availableXiaomiHomes?.size ?: 0) > 1,
                                    driverKind = miotStatus?.activeDriverKind,
                                    lastSyncAtMs = miotStatus?.lastSyncAtMs,
                                    lastSyncError = miotStatus?.lastSyncError,
                                    cameraCount = world?.topology?.cameras?.size ?: 0,
                                    enabledCameraCount = enabledCamCountMine,
                                    pairedCount = pairedSessions.size,
                                    brainSource = brainSource,
                                    jevGateEnabled = jevGateEnabled,
                                    otaUpdateVersion = otaCheckResult?.takeIf { it.updateAvailable }?.manifest?.versionName,
                                    onSwitchHome = { showHomeSwitcherDialog = true },
                                    onOpenDeviceIntegration = { showMiotConnectDialog = true },
                                    onOpenCameras = { mineSubPage = MineSubPage.CAMERAS },
                                    onOpenFamilyDevices = { mineSubPage = MineSubPage.PAIRING_AND_CLOCK },
                                    onOpenButlerSettings = { mineSubPage = MineSubPage.AI_ENGINE },
                                    onOpenSystemSettings = { mineSubPage = MineSubPage.SYSTEM_SETTINGS },
                                    modifier = contentModifier,
                                )
                            } else {
                                Column(
                                    modifier = contentModifier.background(MiColors.CanvasBg),
                                ) {
                                    MiSubpageTopBar(
                                        title = mineSubPage.title,
                                        onBack = { mineSubPage = MineSubPage.OVERVIEW },
                                    )
                                    LazyColumn(
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxWidth(),
                                        contentPadding = PaddingValues(16.dp),
                                        verticalArrangement = Arrangement.spacedBy(14.dp),
                                    ) {
                                        when (mineSubPage) {
                                            MineSubPage.OVERVIEW -> Unit
                                    MineSubPage.AI_ENGINE -> {
                                        item {
                                            MiAiEngineSection(
                                                hardwareProfile = shadowGateStats?.hardwareProfile ?: hardwareProfile,
                                                brainSource = brainSource,
                                                selectedCloudModel = selectedCloudModel,
                                                selectedLocalPackId = selectedLocalPackId,
                                                selectedSystem1PackId = selectedSystem1PackId,
                                                reasoningEffortPref = reasoningEffortPref,
                                                disturbanceSensitivity = overview?.disturbanceSensitivity ?: DisturbanceSensitivity.BALANCED,
                                                jevGateEnabled = jevGateEnabled,
                                                cloudFallbackToLocal = cloudFallbackToLocal,
                                                accelPreference = accelPreference,
                                                verifiedPacks = verifiedPacks,
                                                activeDownload = activeDownload,
                                                gatewayUrlInitial = HostRuntime.savedGatewayUrl(),
                                                hasGatewayKey = hasGatewayKey,
                                                gatewayProfiles = gatewayProfiles,
                                                activeGatewayProfileId = activeGatewayProfileId,
                                                billingSummary = billingSummary,
                                                recentDecisionTraces = recentDecisionTraces,
                                                onOpenEngineeringSheet = { tab ->
                                                    engineeringInitialTab = tab
                                                    showEngineeringSheet = true
                                                    scope.launch { refreshSnapshot() }
                                                },
                                                onRefreshHw = {
                                                    scope.launch {
                                                        HostRuntime.refreshInferenceWorkerStatus()
                                                        refreshSnapshot()
                                                        toast("已刷新本机 AI 硬件状态")
                                                    }
                                                },
                                                onSelectBrainSource = { src ->
                                                    if (src == brainSource) return@MiAiEngineSection
                                                    scope.launch {
                                                        runCatching { HostRuntime.setBrainSource(src) }
                                                            .onSuccess {
                                                                refreshSnapshot()
                                                                toast(if (src == ButlerBrainSource.CLOUD_GATEWAY) "对话已切换到云端服务" else "对话已切换到家庭主机（数据留本机）")
                                                            }
                                                            .onFailure { toast(it.message ?: "切换失败") }
                                                    }
                                                },
                                                onSelectCloudModel = { modelId ->
                                                    if (modelId == selectedCloudModel) return@MiAiEngineSection
                                                    scope.launch {
                                                        runCatching { HostRuntime.setSelectedCloudModel(modelId) }
                                                            .onSuccess { refreshSnapshot(); toast("已切换云端模型为 $modelId") }
                                                            .onFailure { toast(it.message ?: "切换模型失败") }
                                                    }
                                                },
                                                onSelectLocalPackId = { packId ->
                                                    if (packId == selectedLocalPackId) return@MiAiEngineSection
                                                    scope.launch {
                                                        runCatching { HostRuntime.setSelectedLocalPackId(packId) }
                                                            .onSuccess {
                                                                refreshSnapshot()
                                                                val hw = HostRuntime.hardwareProfileFlow.value
                                                                toast("本机对话模型已切换至 ${formatCompactAndroidAccelerator(hw?.activeAccelerator)}")
                                                            }
                                                            .onFailure { toast(it.message ?: "加载本地模型失败") }
                                                    }
                                                },
                                                onSelectSystem1PackId = { packId ->
                                                    if (packId == selectedSystem1PackId) return@MiAiEngineSection
                                                    scope.launch {
                                                        runCatching { HostRuntime.setSelectedSystem1PackId(packId) }
                                                            .onSuccess {
                                                                refreshSnapshot()
                                                                toast("已保存日常环境判断模型选择")
                                                            }
                                                            .onFailure { toast(it.message ?: "设置环境判断模型失败") }
                                                    }
                                                },
                                                onSelectReasoningEffort = { eff ->
                                                    HostRuntime.setReasoningEffort(eff)
                                                    val label = when (eff) {
                                                        "low" -> "快速"
                                                        "medium" -> "均衡"
                                                        "high" -> "深入"
                                                        else -> "自动"
                                                    }
                                                    toast("已将回答速度与深度设为「$label」")
                                                },
                                                onSelectDisturbanceSensitivity = { sens ->
                                                    val eng = HostRuntime.engineFlow.value ?: engine ?: return@MiAiEngineSection
                                                    scope.launch {
                                                        eng.setDisturbanceSensitivity(sens)
                                                        refreshSnapshot()
                                                        val label = when (sens) {
                                                            DisturbanceSensitivity.QUIET -> "安静"
                                                            DisturbanceSensitivity.BALANCED -> "均衡"
                                                            DisturbanceSensitivity.PROACTIVE -> "主动"
                                                        }
                                                        toast("已将主动提醒设为「$label」")
                                                    }
                                                },
                                                onToggleJevGate = { enabled ->
                                                    if (enabled == jevGateEnabled) return@MiAiEngineSection
                                                    scope.launch {
                                                        runCatching { HostRuntime.setJevGateEnabled(enabled) }
                                                            .onSuccess {
                                                                refreshSnapshot()
                                                                toast(if (enabled) "日常环境判断已切换为本地模型" else "日常环境判断已切换为基础规则")
                                                            }
                                                            .onFailure { toast(it.message ?: "切换环境判断方式失败") }
                                                    }
                                                },
                                                onToggleCloudFallbackToLocal = { enabled ->
                                                    scope.launch {
                                                        runCatching { HostRuntime.setCloudFallbackToLocal(enabled) }
                                                            .onSuccess { refreshSnapshot() }
                                                            .onFailure { toast(it.message ?: "设置失败") }
                                                    }
                                                },
                                                onSelectAccelPreference = { pref ->
                                                    scope.launch {
                                                        val updated = HostRuntime.setAcceleratorPreference(pref)
                                                        refreshSnapshot()
                                                        toast("当前算力通道：${updated?.activeAccelerator ?: pref.name}")
                                                    }
                                                },
                                                onDownloadPack = { spec ->
                                                    scope.launch {
                                                        runCatching { HostRuntime.downloadCuratedModelPack(spec) }
                                                            .onSuccess {
                                                                refreshSnapshot()
                                                                val hw = HostRuntime.hardwareProfileFlow.value
                                                                val loadedNow = hw?.loadedButlerModelFile == spec.fileName ||
                                                                    hw?.loadedJevModelFile == spec.fileName ||
                                                                    hw?.loadedOfflineAsrModelFile == spec.fileName
                                                                val msg = when {
                                                                    loadedNow -> "模型「${spec.displayTitle}」已校验并热加载至 ${hw?.activeAccelerator ?: "本地引擎"}"
                                                                    !HostRuntime.needsLocalInferenceWorker() ->
                                                                        "模型已校验保存（开启本地 System 1 或 System 2 后即可选用）"
                                                                    else -> "模型已校验保存，可点「设为 System 1」或「设为 System 2」立即启用"
                                                                }
                                                                toast(msg)
                                                            }
                                                            .onFailure { toast(it.message ?: "模型下载失败") }
                                                    }
                                                },
                                                onDeletePack = { packId ->
                                                    scope.launch {
                                                        HostRuntime.deleteModelPack(packId)
                                                        refreshSnapshot()
                                                        toast("已删除本地模型并释放空间")
                                                    }
                                                },
                                                onProbeGateway = { url, key, onRes ->
                                                    scope.launch {
                                                        val r = HostRuntime.probeGatewayConnectivity(url, key, selectedCloudModel)
                                                        onRes(r)
                                                    }
                                                },
                                                onSaveGateway = { url, key ->
                                                    scope.launch {
                                                        runCatching {
                                                            HostRuntime.updateGatewayCredentials(url, key)
                                                        }.onSuccess { refreshSnapshot(); toast("云端网关已保存并热重载") }
                                                            .onFailure { toast(it.message ?: "保存失败") }
                                                    }
                                                },
                                                onSwitchGatewayProfile = { profileId ->
                                                    scope.launch {
                                                        runCatching { HostRuntime.switchGatewayProfile(profileId) }
                                                            .onSuccess { refreshSnapshot(); toast("已切换云端网关档案并热重载") }
                                                            .onFailure { toast(it.message ?: "切换档案失败") }
                                                    }
                                                },
                                                onSaveNewGatewayProfile = { name, url, key ->
                                                    scope.launch {
                                                        runCatching {
                                                            HostRuntime.saveGatewayProfile(
                                                                profileId = null,
                                                                name = name,
                                                                baseUrl = url,
                                                                primaryModel = selectedCloudModel,
                                                                apiKeyInput = key,
                                                                activateNow = true,
                                                            )
                                                        }.onSuccess { refreshSnapshot(); toast("已保存并启用新档案「$name」") }
                                                            .onFailure { toast(it.message ?: "新建档案失败") }
                                                    }
                                                },
                                                onDeleteGatewayProfile = { profileId ->
                                                    scope.launch {
                                                        runCatching { HostRuntime.deleteGatewayProfile(profileId) }
                                                            .onSuccess { refreshSnapshot(); toast("已删除该云端档案") }
                                                            .onFailure { toast(it.message ?: "删除档案失败") }
                                                    }
                                                },
                                            )
                                        }
                                    }

                                    MineSubPage.CAMERAS -> {
                                        item {
                                            val knownRoomPairs = remember(world) {
                                                world?.rooms?.map { it.roomId to it.roomName }.orEmpty()
                                            }
                                            val cameraDevices = remember(world) {
                                                world?.rooms?.flatMap { it.devices }?.filter { it.category == com.miloco.core.domain.DeviceCategory.CAMERA }.orEmpty()
                                            }
                                            val activeGwNameCam = gatewayProfiles.firstOrNull { it.profileId == activeGatewayProfileId }?.name
                                                ?: "已配置云端网关"
                                            val activeCloudModelCam = CuratedCloudModelCatalog.OPTIONS
                                                .firstOrNull { it.modelId == selectedCloudModel }
                                                ?.displayName
                                                ?: selectedCloudModel
                                            MiCameraGovernanceSection(
                                                cameras = world?.topology?.cameras.orEmpty(),
                                                knownRooms = knownRoomPairs,
                                                cameraDevices = cameraDevices,
                                                cameraHub = HostRuntime.cameraHubFlow.value ?: cameraHub,
                                                localSensorsEnabled = localSensorsEnabled,
                                                hostMicEnabled = hostMicEnabled,
                                                hostMicRoomName = world?.topology?.roomName(hostMicRoomId) ?: hostMicRoomId,
                                                perceptionPaused = overview?.perceptionPaused == true,
                                                allowKeyframeEgress = world?.egressPolicy?.allowKeyframeEgress == true,
                                                zeroEgress = world?.egressPolicy?.zeroEgress == true,
                                                cloudServiceLabel = "$activeGwNameCam · $activeCloudModelCam",
                                                keyframeCacheCount = kfCount,
                                                keyframeCacheBytes = kfBytes,
                                                onTogglePerceptionPaused = { paused ->
                                                    val eng = HostRuntime.engineFlow.value ?: engine ?: return@MiCameraGovernanceSection
                                                    scope.launch {
                                                        runCatching { eng.setPerceptionPaused(paused) }
                                                            .onSuccess {
                                                                refreshSnapshot()
                                                                toast(if (paused) "已开启全屋感知休眠" else "已恢复全屋感知")
                                                            }
                                                            .onFailure { toast(it.message ?: "切换感知休眠失败") }
                                                    }
                                                },
                                                onToggleLocalSensors = { enable ->
                                                    if (enable) {
                                                        val hasCam = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                                                            PackageManager.PERMISSION_GRANTED
                                                        if (hasCam) {
                                                            ensureLocalPhoneCameraRegisteredAndEnable()
                                                        } else {
                                                            cameraOnlyPermLauncher.launch(Manifest.permission.CAMERA)
                                                        }
                                                    } else {
                                                        localSensorsEnabled = false
                                                        toast("已关闭本机前台摄像头感知")
                                                    }
                                                },
                                                onToggleHostMic = ::toggleHostMic,
                                                onToggleKeyframeEgress = { allow ->
                                                    val eng = HostRuntime.engineFlow.value ?: engine ?: return@MiCameraGovernanceSection
                                                    scope.launch {
                                                        val curWorld = eng.worldSummary()
                                                        eng.setEgressPolicy(curWorld.egressPolicy.copy(allowKeyframeEgress = allow))
                                                        refreshSnapshot()
                                                        toast(if (allow) "已开启云端看图" else "已关闭云端看图")
                                                    }
                                                },
                                                onUpsertCamera = { spec ->
                                                    val eng = HostRuntime.engineFlow.value ?: engine ?: return@MiCameraGovernanceSection
                                                    scope.launch {
                                                        runCatching { eng.upsertCameraSpec(spec) }
                                                            .onSuccess {
                                                                HostRuntime.triggerCameraStreamSyncAsync()
                                                                refreshSnapshot()
                                                                toast("已保存机位「${spec.name}」配置")
                                                            }
                                                            .onFailure { toast(it.message ?: "保存机位失败") }
                                                    }
                                                },
                                                onRemoveCamera = { camId ->
                                                    val eng = HostRuntime.engineFlow.value ?: engine ?: return@MiCameraGovernanceSection
                                                    scope.launch {
                                                        runCatching {
                                                            HostRuntime.registerNetworkCameraSnapshotUrl(camId, "")
                                                            eng.removeCameraSpec(camId)
                                                        }.onSuccess { refreshSnapshot(); toast("已移除机位并清理其画面缓存") }
                                                            .onFailure { toast(it.message ?: "移除失败") }
                                                    }
                                                },
                                                onBindSnapshotUrl = { camId, url ->
                                                    scope.launch {
                                                        runCatching { HostRuntime.registerNetworkCameraSnapshotUrl(camId, url) }
                                                            .onSuccess {
                                                                refreshSnapshot()
                                                                toast(if (url.isBlank()) "已解绑该机位网络源" else "已保存机位网络快照地址")
                                                            }
                                                            .onFailure { toast(it.message ?: "绑定失败") }
                                                    }
                                                },
                                                onToast = ::toast,
                                            )
                                        }
                                    }

                                    MineSubPage.PAIRING_AND_CLOCK -> {
                                        item {
                                            MiFamilyDevicesSection(
                                                pairedSessions = pairedSessions,
                                                onOpenPairFlow = { showFamilyPairDialog = true },
                                                onRevokeSession = { sessionId ->
                                                    scope.launch {
                                                        runCatching { securityManager?.revokeCompanionSession(sessionId) }
                                                            .onSuccess {
                                                                refreshSnapshot()
                                                                toast("已移除该设备的访问权限")
                                                            }
                                                            .onFailure { toast(it.message ?: "移除失败") }
                                                    }
                                                },
                                            )
                                        }
                                    }

                                    MineSubPage.SYSTEM_SETTINGS -> {
                                        item {
                                            MiSystemSettingsSection(
                                                themeMode = themeMode,
                                                adultPinConfigured = overview?.adultPinConfigured == true,
                                                curAppVersionName = curAppVersionName,
                                                curAppVersionCode = curAppVersionCode,
                                                otaServerUrlInput = otaServerUrlInput,
                                                otaCheckResult = otaCheckResult,
                                                otaChecking = otaChecking,
                                                otaError = otaError,
                                                otaDownloadProgress = otaDownloadProgress,
                                                otaDownloadedApkPath = otaDownloadedApkPath?.takeIf { path ->
                                                    java.io.File(path).isFile &&
                                                        (otaCheckResult?.updateAvailable != true ||
                                                            otaDownloadedVersionCode == otaCheckResult?.manifest?.versionCode)
                                                },
                                                demoSandboxEnabled = demoSandboxEnabled,
                                                overview = overview,
                                                shadowGateStats = shadowGateStats,
                                                mcpAdminToken = mcpAdminToken,
                                                recentActivityCount = episodes.size,
                                                onSelectThemeMode = { mode -> HostRuntime.setThemeMode(mode) },
                                                onOpenStandbyClock = { standbyClockActive = true },
                                                onOpenPinSetup = { showPinSetupDialog = true },
                                                onOpenHostMigration = { showHostMigrationDialog = true },
                                                onOtaServerUrlChange = { otaServerUrlInput = it },
                                                onManualOtaCheck = { runOtaCheck(manual = true) },
                                                onTriggerOtaInstall = { chk -> runOtaDownloadAndInstall(chk) },
                                                onResumeDownloadedOtaApk = { apkPath ->
                                                    val f = java.io.File(apkPath)
                                                    if (f.isFile) {
                                                        val res = LocalOtaUpdater.dispatchApkInstall(context, f)
                                                        if (res == OtaInstallDispatchOutcome.NEED_UNKNOWN_SOURCES_PERMISSION) {
                                                            toast("请先开启允许安装未知应用，返回后再点安装")
                                                        }
                                                    } else {
                                                        otaDownloadedApkPath = null
                                                        otaDownloadedVersionCode = null
                                                        toast("安装包已过期，请重新检查更新")
                                                    }
                                                },
                                                onExportDiagnosticPack = { includeActivities ->
                                                    scope.launch {
                                                        runCatching {
                                                            HostRuntime.exportAndShareDiagnosticPack(
                                                                context = context,
                                                                appVersion = "v$curAppVersionName",
                                                                includeRecentEpisodes = includeActivities,
                                                            )
                                                        }.onFailure { toast(it.message ?: "导出诊断包失败") }
                                                    }
                                                },
                                                onToggleDemoSandbox = { enabled ->
                                                    HostRuntime.setDemoSandboxEnabled(enabled)
                                                },
                                                onRunSimulation = { scenario, label ->
                                                    val eng = engine ?: return@MiSystemSettingsSection
                                                    scope.launch {
                                                        runCatching { eng.runSimulation(scenario) }
                                                            .onSuccess { refreshSnapshot(); toast("已触发演练：$label") }
                                                            .onFailure { toast(it.message ?: "演练失败") }
                                                    }
                                                },
                                                onCopyMcpToken = { token ->
                                                    runCatching {
                                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                                                        cm?.setPrimaryClip(android.content.ClipData.newPlainText("miloco_mcp_token", token))
                                                    }.onSuccess { toast("已复制本机接口访问令牌") }
                                                },
                                                onExportEvalDataset = {
                                                    val eng = engine ?: return@MiSystemSettingsSection
                                                    scope.launch {
                                                        val ds: AnonymizedEvalDataset = AnonymizedEpisodeExporter.exportDataset(eng)
                                                        flywheelExportJson = MilocoStore.json.encodeToString(AnonymizedEvalDataset.serializer(), ds)
                                                    }
                                                },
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
}

private fun encodeQrImageBitmap(content: String, sizePx: Int = 512): ImageBitmap? = runCatching {
    val hints = mapOf(EncodeHintType.MARGIN to 1, EncodeHintType.CHARACTER_SET to "UTF-8")
    val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
    val pixels = IntArray(sizePx * sizePx)
    for (y in 0 until sizePx) {
        val offset = y * sizePx
        for (x in 0 until sizePx) {
            pixels[offset + x] = if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
        }
    }
    Bitmap.createBitmap(pixels, sizePx, sizePx, Bitmap.Config.ARGB_8888).asImageBitmap()
}.getOrNull()
