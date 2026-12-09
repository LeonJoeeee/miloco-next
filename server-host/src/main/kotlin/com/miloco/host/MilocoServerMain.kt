package com.miloco.host

import com.miloco.core.domain.ButlerInputChannel
import com.miloco.core.domain.DisturbanceSensitivity
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.NotificationChannel
import com.miloco.core.fusion.AdaptiveAcousticGate
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.harness.ButlerHarness
import com.miloco.core.harness.DirectFastQaExecutor
import com.miloco.core.harness.FastQaDecisionRouter
import com.miloco.core.harness.RiskRouter
import com.miloco.core.harness.ScriptedButlerBackend
import com.miloco.core.harness.WeatherService
import com.miloco.core.inference.CalibratedHeuristicGateModel
import com.miloco.core.inference.LlmGatewayConfig
import com.miloco.core.inference.NativeAcceleratorPreference
import com.miloco.core.inference.ResilientLlmRouter
import com.miloco.core.inference.UnifiedNativeInferenceEngine
import com.miloco.core.server.AiEngineSettingsDto
import com.miloco.core.server.MilocoHttpServer
import com.miloco.core.server.MiotBridgeManager
import com.miloco.core.storage.MaskedKeyframeDiskCache
import com.miloco.core.storage.MilocoStore
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable

@Serializable
private data class PersistedAiHostSettings(
    val primaryModel: String = "gpt-6.1-terra",
    val reasoningEffort: String = "auto",
    val customGatewayBaseUrl: String? = null,
    val customGatewayApiKey: String? = null,
)

private const val KV_V4_AI_SETTINGS = "v4_host_ai_settings"
private const val KV_V4_CAMERA_OPTIN_MIGRATED = "v4_camera_optin_migrated"
private const val KV_V5_SENSITIVITY_PROACTIVE_MIGRATED = "v5_sensitivity_proactive_migrated"

fun main(args: Array<String>) = runBlocking {
    val parsedArgs = parseCliArgs(args)
    val host = parsedArgs["host"] ?: System.getenv("MILOCO_HOST")?.trim()?.ifEmpty { null } ?: "0.0.0.0"
    val port = (parsedArgs["port"] ?: System.getenv("MILOCO_PORT"))?.toIntOrNull() ?: 18300
    val defaultDataDir = File(System.getProperty("user.home"), ".local/share/miloco4").apply { mkdirs() }
    val dbPath = parsedArgs["db"] ?: System.getenv("MILOCO_DB_PATH")?.trim()?.ifEmpty { null }
        ?: File(defaultDataDir, "miloco.db").absolutePath
    val dbFile = File(dbPath).apply { parentFile?.mkdirs() }
    val keyframeDir = File(dbFile.parentFile ?: defaultDataDir, "masked_keyframes").apply { mkdirs() }
    val memberRefDir = File(dbFile.parentFile ?: defaultDataDir, "member_refs").apply { mkdirs() }

    val dotenvCandidates = buildList {
        parsedArgs["env"]?.let { add(File(it)) }
        add(File(".env"))
        add(File("../.env"))
    }
    val dotenvMap = loadFirstDotenvMap(dotenvCandidates)
    fun optValue(cliKey: String, envKey: String): String? =
        (parsedArgs[cliKey] ?: System.getenv(envKey) ?: dotenvMap[envKey])?.trim()?.takeIf { it.isNotEmpty() }

    val rawGatewayConfig = LlmGatewayConfig.fromEnvOrDotenv(dotenvCandidates)
    val webPasscode = optValue("passcode", "MILOCO_WEB_PASSCODE")
    val webPasscodeSha256 = webPasscode?.let { MilocoStore.sha256Hex(it) }
    val initialAdultPin = optValue("adult-pin", "MILOCO_ADULT_PIN")?.takeIf { it.length >= 4 }
    val enableTls = optValue("tls", "MILOCO_ENABLE_TLS")?.equals("true", ignoreCase = true) == true
    val tlsPort = optValue("tls-port", "MILOCO_TLS_PORT")?.toIntOrNull() ?: 18443
    val enableDebugAudio = optValue("enable-debug-audio", "MILOCO_ENABLE_DEBUG_AUDIO")?.equals("true", ignoreCase = true) == true
    val legacyCameraAsr = optValue("legacy-camera-asr", "MILOCO_LEGACY_CAMERA_ASR")?.equals("true", ignoreCase = true) == true
    val hostMicDevice = optValue("mic-device", "MILOCO_MIC_DEVICE")
    val hostMicRoom = optValue("mic-room", "MILOCO_MIC_ROOM") ?: "living_room"
    val nativeAccelRaw = optValue("native-accel", "MILOCO_NATIVE_ACCEL")?.lowercase() ?: "auto"
    val modelDirOverride = optValue("model-dir", "MILOCO_MODEL_DIR")
    val nativeLibDirOverride = optValue("native-lib-dir", "MILOCO_NATIVE_LIB_DIR")
    parsedArgs["cuda-device"]?.trim()?.takeIf { it.isNotEmpty() }?.let { wantedGpu ->
        val visible = System.getenv("CUDA_VISIBLE_DEVICES")?.trim().orEmpty()
        require(visible == wantedGpu) {
            "请通过进程环境变量 `CUDA_VISIBLE_DEVICES=$wantedGpu` 指定目标 GPU（ggml-cuda 在加载时读取环境变量，不支持启动后再切换）。"
        }
    }

    val store = MilocoStore.openFile(dbFile)
    val keyframeCache = MaskedKeyframeDiskCache(keyframeDir)
    val engine = MilocoEngine.createWithMock(store)
    if (initialAdultPin != null && !engine.overview().adultPinConfigured) {
        runCatching { engine.setAdultApprovalPin(newPin = initialAdultPin) }
    }
    val weatherService = WeatherService()
    val hostScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Unified Gemma 4 E4B multimodal native inference engine (CUDA GPU / x86 CPU) for zero-generation FastQA!
    val nativeAccelPref: NativeAcceleratorPreference? = when (nativeAccelRaw) {
        "off", "none", "disabled" -> null
        "cuda", "gpu" -> NativeAcceleratorPreference.CUDA_GPU
        "cpu" -> NativeAcceleratorPreference.CPU_ONLY
        else -> NativeAcceleratorPreference.AUTO_BEST
    }
    val resolvedNativeLibDir = discoverNativeLibDir(nativeLibDirOverride)
    val resolvedModelDir = discoverModelDir(modelDirOverride, defaultDataDir)
    val resolvedTriad = resolvedModelDir?.let { UnifiedNativeInferenceEngine.discoverGemma4Triad(it) }
    val localNativeEngine: UnifiedNativeInferenceEngine? = if (nativeAccelPref != null && resolvedNativeLibDir != null && resolvedTriad != null) {
        runCatching { UnifiedNativeInferenceEngine(resolvedNativeLibDir.absolutePath) }
            .onFailure { println("[MilocoNative] 原生引擎初始化失败（已降级纯云端）：${it.message}") }
            .getOrNull()
            ?.takeIf { it.isNativeReady() }
    } else {
        null
    }
    val fastQaRouter: FastQaDecisionRouter? = localNativeEngine?.let { eng ->
        FastQaDecisionRouter(DirectFastQaExecutor(eng))
    }

    // Restore persisted AI settings (defaulting to gpt-6.1-terra + auto reasoning effort)
    val savedAi = runCatching { store.getKv<PersistedAiHostSettings>(KV_V4_AI_SETTINGS) }.getOrNull()
    val initialPrimaryModel = savedAi?.primaryModel?.takeIf { it.isNotBlank() }
        ?: rawGatewayConfig?.primaryModel?.takeIf { it.isNotBlank() }
        ?: "gpt-6.1-terra"
    val initialEffort = savedAi?.reasoningEffort?.takeIf { it.isNotBlank() }
        ?: rawGatewayConfig?.defaultReasoningEffort?.takeIf { it.isNotBlank() }
        ?: "auto"

    val effortRef = AtomicReference(initialEffort)
    val initialCustomUrl = savedAi?.customGatewayBaseUrl?.trim()?.takeIf { it.isNotEmpty() }
    val initialBaseUrl = initialCustomUrl ?: rawGatewayConfig?.baseUrl
    // NEVER leak `.env` default gateway API key into a custom third-party / local gateway URL!
    val initialApiKey = if (initialCustomUrl != null) {
        savedAi?.customGatewayApiKey?.trim().orEmpty()
    } else {
        savedAi?.customGatewayApiKey?.trim()?.takeIf { it.isNotEmpty() } ?: rawGatewayConfig?.apiKey.orEmpty()
    }
    val localChatBackend: com.miloco.core.domain.InferenceBackend? = localNativeEngine?.let { eng ->
        com.miloco.core.inference.UnifiedLocalChatBackend(
            engine = eng,
            thermalStageProvider = { engine.currentThermalStage() },
        )
    }
    val initialRouter: ResilientLlmRouter? = initialBaseUrl?.let { baseUrl ->
        val baseCfg = rawGatewayConfig ?: LlmGatewayConfig(baseUrl = baseUrl, apiKey = initialApiKey)
        ResilientLlmRouter(
            config = baseCfg.copy(
                baseUrl = baseUrl,
                apiKey = initialApiKey,
                primaryModel = initialPrimaryModel,
                defaultReasoningEffort = initialEffort,
            ),
            localFallbackBackend = localChatBackend,
            liveEgressPolicyProvider = { engine.currentEgressPolicy() },
        )
    }
    val llmRouterRef = AtomicReference<ResilientLlmRouter?>(initialRouter)
    val scriptedFallbackBackend = ScriptedButlerBackend()
    val llmBackend = object : com.miloco.core.domain.InferenceBackend {
        private fun active(): com.miloco.core.domain.InferenceBackend {
            val router = llmRouterRef.get()
            if (router != null) return router
            val hw = localNativeEngine?.hardwareProfile()
            if (localChatBackend != null && (hw?.loadedButlerModelFile != null || hw?.loadedJevModelFile != null)) {
                return localChatBackend
            }
            return scriptedFallbackBackend
        }
        override val backendName: String
            get() = active().backendName
        override val supportsVision: Boolean
            get() = active().supportsVision
        override val supportsAudio: Boolean
            get() = active().supportsAudio
        override suspend fun complete(request: com.miloco.core.domain.ChatCompletionRequest): com.miloco.core.domain.ChatCompletionResponse =
            active().complete(request)
    }

    // Shared zero-model AdaptiveAcousticGate + SpeakerEchoGuard (replaces legacy 12.8kbps camera single-mic ASR by default)
    val hostAcousticGate = AdaptiveAcousticGate()

    // Legacy SenseVoice offline ASR kept strictly opt-in (`--legacy-camera-asr`) for backward compatibility
    val speechTranscriber = LocalSenseVoiceTranscriber(
        fallbackTranscriber = null,
        hotwordsProvider = {
            val words = ArrayList<String>()
            runCatching {
                val w = engine.worldSummary()
                w.topology.rooms.forEach { r -> if (r.name.isNotBlank()) words.add(r.name) }
                w.rooms.flatMap { it.devices }.take(32).forEach { d ->
                    val shortName = d.name.substringBefore("（").substringBefore("(").trim()
                    if (shortName.length in 2..12) words.add(shortName)
                }
                val prof = store.getKv<com.miloco.core.domain.HouseholdProfile>(ButlerHarness.KV_HOUSEHOLD_PROFILE)
                prof?.members?.forEach { m ->
                    if (m.name.isNotBlank()) words.add(m.name)
                    if (m.nickname.isNotBlank()) words.add(m.nickname)
                }
            }
            words
        },
    )
    val ffmpegDecoder = FfmpegCameraDecoder()
    val activeWsCount = AtomicInteger(0)

    val miotBridge = MiotBridgeManager(
        engine = engine,
        store = store,
        onActiveHomeSynced = { homeSummary ->
            hostScope.launch {
                runCatching {
                    weatherService.syncHomeLocationFromMiot(
                        store = store,
                        homeName = homeSummary.homeName,
                        latitude = homeSummary.latitude,
                        longitude = homeSummary.longitude,
                        rawAddress = homeSummary.address,
                        egressPolicy = engine.worldSummary().egressPolicy,
                    )
                }
            }
        },
    )

    lateinit var butlerHarness: ButlerHarness
    val cameraHub = LiveCameraMediaHub(
        engine = engine,
        miotBridge = miotBridge,
        decoder = ffmpegDecoder,
        transcriber = speechTranscriber,
        keyframeCache = keyframeCache,
        enableLegacyCameraAudioAsr = legacyCameraAsr,
        onPassiveConversationReady = {
            runCatching { butlerHarness.runPassiveSituationDigest() }
        },
        onVoiceWakeCommand = { roomId, camId, transcript ->
            println("[Miloco VoiceWake] room=$roomId cam=$camId transcript=$transcript")
            butlerHarness.askButler(
                userRequest = transcript,
                callerRole = MemberRole.MEMBER,
                inputChannel = ButlerInputChannel.VOICE_CAMERA,
                sourceRoomId = roomId,
            )
        },
    )

    // Purge cached evidence JPEGs immediately on privacy mask edits, snapshot resets, or camera removal
    engine.registerPrivacyMasksListener { camId, _ ->
        if (camId == MilocoEngine.ALL_CAMERAS_MASK_RESET) {
            cameraHub.onAllPrivacyMasksReset()
            keyframeCache.purgeAll()
        } else {
            cameraHub.onPrivacyMasksChanged(camId)
            keyframeCache.purgeCamera(camId)
        }
    }
    engine.registerCameraRemovedListener { camId ->
        cameraHub.onCameraRemoved(camId)
        keyframeCache.purgeCamera(camId)
    }
    engine.registerPerceptionPausedListener {
        hostScope.launch {
            runCatching { cameraHub.syncStreamsWithTopology() }
        }
    }

    // Real desktop RiskRouter: NEVER pass ScriptedButlerBackend as emergency verifier (prevents rule-based FALSE_ALARM),
    // and replace dummy RecordingNotificationChannel entries with real speaker / local-host / WS delivery channels!
    val desktopRiskRouter = RiskRouter(
        store = engine.store,
        verifierBackendProvider = { llmRouterRef.get() },
        channels = listOf(
            object : NotificationChannel {
                override val channelName: String = "lan_miot_speaker_siren"
                override val worksOfflineLan: Boolean = false
                override suspend fun deliverAlert(severity: String, title: String, body: String) {
                    val text = "紧急警报：$title。$body".take(90)
                    val res = engine.speakViaRoomSpeakerDetailed(roomId = null, text = text, strictRoomMatch = false)
                    if (!res.spoken) error("无在线小爱音箱可执行语音警报播报")
                    cameraHub.echoGuard.recordSpeakerPlayback(text, roomId = res.actualRoomId, openFollowUpWindow = false)
                    hostAcousticGate.echoGuard.recordSpeakerPlayback(text, roomId = res.actualRoomId, openFollowUpWindow = false)
                }
            },
            object : NotificationChannel {
                override val channelName: String = "local_host_siren_red_flash"
                override val worksOfflineLan: Boolean = true
                override suspend fun deliverAlert(severity: String, title: String, body: String) {
                    System.err.println("\u0007[MILOCO EMERGENCY][$severity] $title — $body")
                    runCatching {
                        ProcessBuilder("notify-send", "-u", "critical", "Miloco 紧急警报：$title", body)
                            .redirectErrorStream(true)
                            .start()
                    }
                }
            },
        ),
    )

    butlerHarness = ButlerHarness(
        engine = engine,
        llmBackend = llmBackend,
        riskRouter = desktopRiskRouter,
        weatherService = weatherService,
        cameraSource = cameraHub,
        keyframeDiskCache = keyframeCache,
        frameBytesLookup = { ref -> keyframeCache.readMaskedKeyframe(ref.cameraId, ref.frameId) },
        speakerAskHandler = { roomId, text ->
            val res = engine.speakViaRoomSpeakerDetailed(roomId = roomId, text = text, strictRoomMatch = false)
            if (res.spoken) {
                cameraHub.echoGuard.recordSpeakerPlayback(text, roomId = res.actualRoomId ?: roomId, openFollowUpWindow = true)
                hostAcousticGate.echoGuard.recordSpeakerPlayback(text, roomId = res.actualRoomId ?: roomId, openFollowUpWindow = true)
                ""
            } else {
                null
            }
        },
        voiceReplySpeakerHandler = { roomId, text ->
            val res = engine.speakViaRoomSpeakerDetailed(roomId = roomId, text = text, strictRoomMatch = true)
            if (res.spoken) {
                cameraHub.echoGuard.recordSpeakerPlayback(text, roomId = res.actualRoomId ?: roomId, openFollowUpWindow = true)
                hostAcousticGate.echoGuard.recordSpeakerPlayback(text, roomId = res.actualRoomId ?: roomId, openFollowUpWindow = true)
            }
            res
        },
        memberPhotoLookup = { memberId ->
            val f = File(memberRefDir, "$memberId.jpg")
            if (f.isFile) runCatching { f.readBytes() }.getOrNull() else null
        },
        homeScopeIdProvider = {
            miotBridge.status().selectedXiaomiHomeId?.trim()?.takeIf { it.isNotEmpty() }
        },
        defaultReasoningEffortProvider = { effortRef.get() },
        hasActiveClientsProvider = { activeWsCount.get() > 0 },
        fastQaRouter = fastQaRouter,
        echoGuardProvider = { hostAcousticGate.echoGuard },
    )

    // Restore persisted Mi Home / HA connection (cache-first for instant boot, then live cloud sync!)
    miotBridge.restorePersistedConnection(deferNetworkSync = true)

    // One-time v4 privacy migration: reset legacy v3 auto-discovered `cam_miot_*` cameras (`enabled=true && audioMuted=true`)
    // to explicit opt-in (`enabled=false`) once on first v4 boot so upgraded v3 databases never auto-stream unapproved rooms.
    if (runCatching { store.getKv<Boolean>(KV_V4_CAMERA_OPTIN_MIGRATED) }.getOrNull() != true) {
        for (cam in engine.worldSummary().topology.cameras) {
            if (cam.id.startsWith("cam_miot_") && cam.enabled && cam.audioMuted) {
                runCatching { engine.upsertCameraSpec(cam.copy(enabled = false)) }
            }
        }
        runCatching { store.setKv(KV_V4_CAMERA_OPTIN_MIGRATED, true) }
    }

    // One-time v5 default warmth migration: start on PROACTIVE ("热心主动关怀") ONLY when no explicit
    // sensitivity has been saved yet (preserving any existing user choice of QUIET or BALANCED!).
    if (runCatching { store.getKv<Boolean>(KV_V5_SENSITIVITY_PROACTIVE_MIGRATED) }.getOrNull() != true) {
        val existingPref = runCatching { store.getKv<String>("disturbance_sensitivity") }.getOrNull()
        if (existingPref.isNullOrBlank()) {
            runCatching { engine.setDisturbanceSensitivity(DisturbanceSensitivity.PROACTIVE) }
        }
        runCatching { store.setKv(KV_V5_SENSITIVITY_PROACTIVE_MIGRATED, true) }
    }

    // Launch ButlerHarness supervisor BEFORE live Mi Home sync so physical smoke/gas/water alarms
    // discovered during initial sync can never miss the replay-free safety fast-track subscription!
    butlerHarness.launchHarnessSupervisor(scope = hostScope, gateModel = CalibratedHeuristicGateModel())

    cameraHub.syncStreamsWithTopology()

    // Background live Mi Home sync + unified Gemma 4 E4B model load + optional legacy ASR warmup
    if (localNativeEngine != null && resolvedTriad != null && nativeAccelPref != null) {
        hostScope.launch {
            val (mainGguf, mmprojGguf, mtpGguf) = resolvedTriad
            println("[MilocoNative] 正在加载统一多模态底座 Gemma 4 E4B (${mainGguf.name}, accel=$nativeAccelPref)...")
            runCatching {
                val hw = localNativeEngine.reloadDirectPaths(
                    ggufPath = mainGguf.absolutePath,
                    mmprojPath = mmprojGguf?.absolutePath.orEmpty(),
                    mtpPath = mtpGguf?.absolutePath.orEmpty(),
                    isButlerCapable = true,
                    acceleratorPreference = nativeAccelPref,
                )
                println(
                    "[MilocoNative] Gemma 4 E4B 就绪：accel=${hw.activeAccelerator} " +
                        "audio=${hw.mtmdAudioReady} vision=${hw.mtmdVisionReady} mtp=${hw.mtpSpeculativeReady}",
                )
            }.onFailure { err ->
                println("[MilocoNative] Gemma 4 E4B 加载失败（已回退云端直连）：${err.message}")
            }
        }
    }
    hostScope.launch {
        val synced = miotBridge.syncActiveDriverLive()
        if (synced) {
            cameraHub.syncStreamsWithTopology()
            miotBridge.activeMiotDriverRef()?.activeHomeSummary()?.let { h ->
                runCatching {
                    weatherService.syncHomeLocationFromMiot(
                        store = store,
                        homeName = h.homeName,
                        latitude = h.latitude,
                        longitude = h.longitude,
                        rawAddress = h.address,
                        egressPolicy = engine.worldSummary().egressPolicy,
                    )
                }
            }
        }
    }
    if (legacyCameraAsr) {
        hostScope.launch {
            runCatching { speechTranscriber.warmupAsync() }
        }
    }
    val hostMicCapture = hostMicDevice?.let { dev ->
        LinuxHostMicCapture(
            micDevice = dev,
            roomId = hostMicRoom,
            acousticGate = hostAcousticGate,
            perceptionPausedProvider = { engine.isPerceptionPaused() },
            thermalStageProvider = { engine.currentThermalStage() },
            onAcousticSegment = { rId, srcId, seg ->
                engine.ingestAmbientAudioSegment(roomId = rId, sourceId = srcId, segment = seg)
            },
        ).also { it.launch(hostScope) }
    }
    hostScope.launch {
        while (isActive) {
            delay(15_000L)
            runCatching { cameraHub.syncStreamsWithTopology() }
        }
    }

    val httpServer = MilocoHttpServer(
        milocoEngine = engine,
        butlerHarness = butlerHarness,
        miotBridge = miotBridge,
        frameBytesLookup = { camId, frmId -> keyframeCache.readMaskedKeyframe(camId, frmId) },
        frameEvictedCheck = { camId, frmId -> keyframeCache.wasEvictedByQuota(camId, frmId) },
        webUiResourceBase = "web",
        webPasscodeSha256 = webPasscodeSha256,
        cameraLiveStatusProvider = { cameraHub.listCameraStatuses() },
        cameraAccessUpdater = { camId, enabled, audio ->
            cameraHub.updateCameraAccess(camId, enabled, audio)
        },
        cameraLiveSnapshotProvider = { camId -> cameraHub.captureMaskedSnapshot(camId) },
        audioTranscribeHandler = { bytes, _ ->
            val pcm16k = ffmpegDecoder.transcodeAudioToPcm16k(bytes)
                ?: error("无法解码上传音频")
            if (!legacyCameraAsr && localNativeEngine != null && localNativeEngine.hardwareProfile().mtmdAudioReady) {
                val nativeTranscript = butlerHarness.withFastQaLock {
                    val eval = localNativeEngine.evaluateFastQa(
                        systemPrompt = FastQaDecisionRouter.FAST_QA_SYSTEM_PROMPT,
                        contextText = "请准确转写上方用户的中文语音内容。",
                        audioPcm16k = pcm16k,
                        questions = emptyList(),
                    )
                    if (eval != null && eval.ok) {
                        val comp = localNativeEngine.completeFromCached(
                            expectedCacheEpochId = eval.cacheEpochId,
                            continuationPrompt = "请只输出上方语音的逐字转写文本，不要任何多余解释。",
                            maxTokens = 128,
                            useMtp = true,
                        )
                        if (comp != null && comp.ok && comp.text.isNotBlank()) comp.text.trim() else null
                    } else {
                        null
                    }
                }
                nativeTranscript ?: speechTranscriber.transcribePcm16k(pcm16k)
            } else {
                speechTranscriber.transcribePcm16k(pcm16k)
            }
        },
        sharedAcousticGate = hostAcousticGate,
        ambientAudioSegmentHandler = { rId, srcId, seg ->
            engine.ingestAmbientAudioSegment(roomId = rId, sourceId = srcId, segment = seg)
        },
        enableDebugAudio = enableDebugAudio,
        aiSettingsProvider = {
            val curCfg = llmRouterRef.get()?.currentConfig()
            val savedCustom = runCatching { store.getKv<PersistedAiHostSettings>(KV_V4_AI_SETTINGS) }.getOrNull()
            val hw = localNativeEngine?.hardwareProfile()
            AiEngineSettingsDto(
                primaryModel = curCfg?.primaryModel ?: "scripted-offline",
                fallbackModels = curCfg?.fallbackModels.orEmpty(),
                reasoningEffort = effortRef.get(),
                disturbanceSensitivity = engine.currentDisturbanceSensitivity(),
                zeroEgress = engine.worldSummary().egressPolicy.zeroEgress,
                asrEngine = if (!legacyCameraAsr && hw?.mtmdAudioReady == true) "gemma4-e4b-mtmd-native-audio" else speechTranscriber.transcriberName,
                gatewayBaseUrl = curCfg?.baseUrl.orEmpty(),
                customGatewayConfigured = !savedCustom?.customGatewayBaseUrl.isNullOrBlank(),
                nativeActiveAccelerator = hw?.activeAccelerator.orEmpty(),
                nativeModelLoaded = hw?.loadedButlerModelFile.orEmpty(),
                mtmdAudioReady = hw?.mtmdAudioReady == true,
                mtmdVisionReady = hw?.mtmdVisionReady == true,
                mtpSpeculativeReady = hw?.mtpSpeculativeReady == true,
                fastQaEnabled = fastQaRouter?.isAvailable() == true,
                hostMicDevice = hostMicDevice.orEmpty(),
            )
        },
        aiSettingsUpdater = { req ->
            req.disturbanceSensitivity?.let { engine.setDisturbanceSensitivity(it) }
            req.zeroEgress?.let { z ->
                val cur = engine.worldSummary().egressPolicy
                engine.setEgressPolicy(cur.copy(zeroEgress = z))
            }
            val nextEffort = req.reasoningEffort?.trim()?.lowercase()
                ?.takeIf { it in setOf("auto", "none", "low", "medium", "high", "xhigh", "max") }
                ?: effortRef.get()
            effortRef.set(nextEffort)

            val prevSaved = runCatching { store.getKv<PersistedAiHostSettings>(KV_V4_AI_SETTINGS) }.getOrNull()
            val prevCustomUrl = prevSaved?.customGatewayBaseUrl
            var nextCustomUrl = prevCustomUrl
            var nextCustomKey = prevSaved?.customGatewayApiKey
            if (req.resetGatewayToDefault) {
                nextCustomUrl = null
                nextCustomKey = null
            } else {
                req.gatewayBaseUrl?.trim()?.let { rawUrl ->
                    if (rawUrl.isEmpty()) {
                        nextCustomUrl = null
                        nextCustomKey = null
                    } else {
                        require(rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) {
                            "网关地址必须以 http:// 或 https:// 开头"
                        }
                        val normalizedUrl = rawUrl.trimEnd('/')
                        // Switching to a different URL without supplying a new key MUST clear any prior key so tokens never leak!
                        if (normalizedUrl != prevCustomUrl && req.gatewayApiKey.isNullOrBlank()) {
                            nextCustomKey = null
                        }
                        nextCustomUrl = normalizedUrl
                    }
                }
                req.gatewayApiKey?.trim()?.takeIf { it.isNotEmpty() }?.let { k ->
                    nextCustomKey = k
                }
            }

            val nextModel = req.primaryModel?.trim()?.takeIf { it.isNotEmpty() }
                ?: llmRouterRef.get()?.currentConfig()?.primaryModel
                ?: "gpt-6.1-terra"
            val effectiveBase = nextCustomUrl ?: rawGatewayConfig?.baseUrl
            // NEVER forward default `.env` API key to a custom URL!
            val effectiveKey = if (nextCustomUrl != null) {
                nextCustomKey.orEmpty()
            } else {
                nextCustomKey ?: rawGatewayConfig?.apiKey.orEmpty()
            }

            if (effectiveBase != null) {
                val existingRouter = llmRouterRef.get()
                if (existingRouter != null) {
                    val cur = existingRouter.currentConfig()
                    existingRouter.updateConfig(
                        cur.copy(
                            baseUrl = effectiveBase,
                            apiKey = effectiveKey,
                            primaryModel = nextModel,
                            defaultReasoningEffort = nextEffort,
                        ),
                    )
                } else {
                    llmRouterRef.set(
                        ResilientLlmRouter(
                            config = LlmGatewayConfig(
                                baseUrl = effectiveBase,
                                apiKey = effectiveKey,
                                primaryModel = nextModel,
                                fallbackModels = emptyList(),
                                defaultReasoningEffort = nextEffort,
                            ),
                            localFallbackBackend = localChatBackend,
                            liveEgressPolicyProvider = { engine.currentEgressPolicy() },
                        ),
                    )
                }
            } else {
                llmRouterRef.set(null)
            }

            store.setKv(
                KV_V4_AI_SETTINGS,
                PersistedAiHostSettings(
                    primaryModel = nextModel,
                    reasoningEffort = nextEffort,
                    customGatewayBaseUrl = nextCustomUrl,
                    customGatewayApiKey = nextCustomKey,
                ),
            )
            val finalCfg = llmRouterRef.get()?.currentConfig()
            val hw = localNativeEngine?.hardwareProfile()
            AiEngineSettingsDto(
                primaryModel = finalCfg?.primaryModel ?: "scripted-offline",
                fallbackModels = finalCfg?.fallbackModels.orEmpty(),
                reasoningEffort = effortRef.get(),
                disturbanceSensitivity = engine.currentDisturbanceSensitivity(),
                zeroEgress = engine.worldSummary().egressPolicy.zeroEgress,
                asrEngine = if (!legacyCameraAsr && hw?.mtmdAudioReady == true) "gemma4-e4b-mtmd-native-audio" else speechTranscriber.transcriberName,
                gatewayBaseUrl = finalCfg?.baseUrl.orEmpty(),
                customGatewayConfigured = !nextCustomUrl.isNullOrBlank(),
                nativeActiveAccelerator = hw?.activeAccelerator.orEmpty(),
                nativeModelLoaded = hw?.loadedButlerModelFile.orEmpty(),
                mtmdAudioReady = hw?.mtmdAudioReady == true,
                mtmdVisionReady = hw?.mtmdVisionReady == true,
                mtpSpeculativeReady = hw?.mtpSpeculativeReady == true,
                fastQaEnabled = fastQaRouter?.isAvailable() == true,
                hostMicDevice = hostMicDevice.orEmpty(),
            )
        },
        speakerTestHandler = { roomId, deviceId, text ->
            val res = engine.speakViaRoomSpeakerDetailed(roomId = roomId, text = text, deviceId = deviceId)
            if (res.spoken) {
                cameraHub.echoGuard.recordSpeakerPlayback(text, roomId = res.actualRoomId ?: roomId, openFollowUpWindow = false)
                hostAcousticGate.echoGuard.recordSpeakerPlayback(text, roomId = res.actualRoomId ?: roomId, openFollowUpWindow = false)
            }
            res
        },
        memberPhotoReader = { memberId ->
            val f = File(memberRefDir, "$memberId.jpg")
            if (f.isFile) f.readBytes() else null
        },
        memberPhotoWriter = { memberId, rawBytes ->
            val scaled = ffmpegDecoder.transcodePortraitToJpeg384(rawBytes)
                ?: error("无法解码或缩放参考人像，请上传有效的 JPG/PNG/WebP 图片")
            val f = File(memberRefDir, "$memberId.jpg")
            f.writeBytes(scaled)
            "ref_${memberId}_${System.currentTimeMillis()}"
        },
        memberPhotoDeleter = { memberId ->
            val f = File(memberRefDir, "$memberId.jpg")
            f.exists() && f.delete()
        },
        onActiveWsCountChanged = { count -> activeWsCount.set(count) },
        host = host,
        port = port,
        enableLanTls = enableTls,
        tlsHost = host,
        tlsPort = tlsPort,
        requireApiBearerAuth = false,
    )

    Runtime.getRuntime().addShutdownHook(
        Thread {
            runCatching { hostMicCapture?.close() }
            runCatching { cameraHub.close() }
            runCatching { speechTranscriber.close() }
            runCatching { localNativeEngine?.close() }
            runCatching { httpServer.stop(300, 1_000) }
            runCatching { hostScope.cancel() }
            runCatching { store.close() }
        },
    )

    httpServer.start(wait = false)
    val ips = discoverLocalIpv4Addresses()
    println("============================================================")
    println("Miloco v6 Living Butler Host 已启动 (Unified Gemma 4 FastQA)")
    println("  DB:      ${dbFile.absolutePath}")
    println("  Cloud:   ${llmRouterRef.get()?.currentConfig()?.primaryModel ?: "scripted-offline"} (effort=${effortRef.get()})")
    println(
        "  Local:   " + if (localNativeEngine != null && resolvedTriad != null) {
            "${resolvedTriad.first.name} (accel=$nativeAccelPref, jni=${resolvedNativeLibDir?.absolutePath})"
        } else {
            "未启用或未找到 Gemma 4 模型包（native-accel=$nativeAccelRaw，纯云端直连）"
        },
    )
    println("  Mic:     ${hostMicDevice?.let { "$it (room=$hostMicRoom)" } ?: "未配置本机 --mic-device（可通过 Web UI 浏览器麦 WS /ws/audio-in 或 --mic-device 接入）"}")
    println("  Auth:    ${if (webPasscodeSha256 != null) "局域网口令保护已开启 (Cookie + Bearer)" else "家庭私网免密模式（非信任局域网建议启动时配置 --passcode 或 MILOCO_WEB_PASSCODE）"}")
    println("  URL:     http://127.0.0.1:$port/")
    for (ip in ips) {
        println("  Network: http://$ip:$port/")
    }
    println("============================================================")

    // Keep main coroutine alive until interrupted
    while (true) {
        delay(60_000L)
    }
}

private fun parseCliArgs(args: Array<String>): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    var i = 0
    while (i < args.size) {
        val a = args[i]
        if (a.startsWith("--")) {
            val eqIdx = a.indexOf('=')
            if (eqIdx > 2) {
                out[a.substring(2, eqIdx)] = a.substring(eqIdx + 1)
            } else if (i + 1 < args.size && !args[i + 1].startsWith("--")) {
                out[a.substring(2)] = args[i + 1]
                i += 1
            } else {
                out[a.substring(2)] = "true"
            }
        }
        i += 1
    }
    return out
}

private fun loadFirstDotenvMap(candidates: List<File>): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    for (f in candidates) {
        if (f.isFile && f.canRead()) {
            runCatching {
                f.readLines().forEach { raw ->
                    val line = raw.trim()
                    if (line.isNotEmpty() && !line.startsWith("#") && '=' in line) {
                        val idx = line.indexOf('=')
                        val k = line.substring(0, idx).trim()
                        val v = line.substring(idx + 1).trim().removeSurrounding("\"").removeSurrounding("'")
                        if (k.isNotEmpty() && !out.containsKey(k)) out[k] = v
                    }
                }
            }
            break
        }
    }
    return out
}

private fun discoverNativeLibDir(overridePath: String?): File? {
    val candidates = ArrayList<File>()
    overridePath?.let { candidates.add(File(it)) }
    System.getProperty("miloco.host.jni.dir")?.takeIf { it.isNotBlank() }?.let { candidates.add(File(it)) }
    runCatching {
        val loc = MilocoEngine::class.java.protectionDomain?.codeSource?.location?.toURI()
        if (loc != null) {
            val jarParent = File(loc).parentFile
            if (jarParent != null) {
                candidates.add(File(jarParent, "native"))
            }
        }
    }
    candidates.add(File("build/host-jni"))
    candidates.add(File("../build/host-jni"))
    candidates.add(File("server-host/build/install/server-host/lib/native"))
    return candidates.firstOrNull { dir ->
        dir.isDirectory && File(dir, "libmiloco_native_inference.so").isFile
    }
}

private fun discoverModelDir(overridePath: String?, defaultDataDir: File): File? {
    val candidates = ArrayList<File>()
    overridePath?.let { candidates.add(File(it)) }
    candidates.add(File(defaultDataDir, "models"))
    candidates.add(File(System.getProperty("user.home"), ".cache/miloco/models"))
    candidates.add(File("models"))
    return candidates.firstOrNull { dir ->
        dir.isDirectory && UnifiedNativeInferenceEngine.discoverGemma4Triad(dir) != null
    }
}

private fun discoverLocalIpv4Addresses(): List<String> = runCatching {
    val res = ArrayList<String>()
    val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
    for (ni in ifaces) {
        if (!ni.isUp || ni.isLoopback) continue
        for (addr in ni.inetAddresses) {
            if (addr is Inet4Address && !addr.isLoopbackAddress) {
                res.add(addr.hostAddress)
            }
        }
    }
    res.distinct().sorted()
}.getOrDefault(emptyList())
