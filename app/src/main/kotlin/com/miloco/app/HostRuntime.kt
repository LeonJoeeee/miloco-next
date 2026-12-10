package com.miloco.app

import android.app.Notification
import android.app.NotificationChannel as AndroidNotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.ToneGenerator
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.Uri
import android.os.IBinder
import android.os.Process
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.miloco.app.service.HostForegroundService
import com.miloco.app.service.InferenceWorkerService
import com.miloco.app.ui.AppThemeMode
import com.miloco.core.domain.CloudGatewayProfile
import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.HouseholdProfile
import com.miloco.core.domain.HouseholdWeatherSnapshot
import com.miloco.core.domain.InferenceBackend
import com.miloco.core.domain.DecisionTrace
import com.miloco.core.domain.LlmHealthState
import com.miloco.core.domain.LlmHealthStatus
import com.miloco.core.domain.MemberRole
import com.miloco.core.domain.NotificationChannel
import com.miloco.core.domain.SpatialTopology
import com.miloco.core.domain.SpeechTranscriber
import com.miloco.core.domain.ThermalStage
import com.miloco.core.ear.EarAgent
import com.miloco.core.ear.EarGate
import com.miloco.core.ear.EarInterventionMode
import com.miloco.core.ear.EarMemoryStore
import com.miloco.core.ear.EarRoute
import com.miloco.core.ear.IsolatedEarFastQaExecutor
import com.miloco.core.fusion.AcousticSegment
import com.miloco.core.fusion.AdaptiveAcousticGate
import com.miloco.core.fusion.HostSpeakerEchoGuard
import com.miloco.core.fusion.MilocoEngine
import com.miloco.core.harness.AnonymizedDiagnosticPack
import com.miloco.core.harness.AnonymizedEpisodeExporter
import com.miloco.core.harness.ButlerHarness
import com.miloco.core.harness.FastQaDecisionRouter
import com.miloco.core.harness.IsolatedFastQaExecutor
import com.miloco.core.harness.ScriptedButlerBackend
import com.miloco.core.harness.WeatherService
import com.miloco.core.inference.BuiltInModelCatalog
import com.miloco.core.inference.CalibratedHeuristicGateModel
import com.miloco.core.inference.GatewayPreflightProber
import com.miloco.core.inference.GatewaySpeechTranscriber
import com.miloco.core.inference.GatewayVisionDescriber
import com.miloco.core.inference.IpcStreamEndpoint
import com.miloco.core.inference.LlmGatewayConfig
import com.miloco.core.inference.LocalModelPackSpec
import com.miloco.core.inference.ModelDownloadProgress
import com.miloco.core.inference.NativeAcceleratorPreference
import com.miloco.core.inference.NativeHardwareProfile
import com.miloco.core.inference.OnDemandModelPackManager
import com.miloco.core.inference.ResilientLlmRouter
import com.miloco.core.inference.ShadowGateSummary
import com.miloco.core.inference.SupervisorIsolatedInferenceClient
import com.miloco.core.inference.VerifiedModelPackStatus
import com.miloco.core.media.AndroidCameraHub
import com.miloco.core.media.AndroidMediaCodecKeyframeDecoder
import com.miloco.core.server.CompanionPairingCredentials
import com.miloco.core.server.EarHomeContextProvider
import com.miloco.core.server.EarServerAdapter
import com.miloco.core.server.EncryptedHomeSnapshotV2
import com.miloco.core.server.HostSecurityManager
import com.miloco.core.server.McpTokenRegistry
import com.miloco.core.server.MilocoHttpServer
import com.miloco.core.server.MilocoPinnedCompanionClient
import com.miloco.core.server.MiotBridgeManager
import com.miloco.core.server.MiotMissCameraHub
import com.miloco.core.storage.KeyframeDiskCache
import com.miloco.core.storage.MilocoStore
import com.miloco.core.storage.VolatileSessionAudioCache
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.jsonArray
import okhttp3.OkHttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Request

enum class LocalRolePreference {
    UNDECIDED,
    HOME_HOST,
    COMPANION_CLIENT,
}

enum class ButlerBrainSource {
    CLOUD_GATEWAY,
    LOCAL_GGUF,
}

data class CuratedCloudModelOption(
    val modelId: String,
    val displayName: String,
    val note: String,
)

object CuratedCloudModelCatalog {
    val OPTIONS: List<CuratedCloudModelOption> = listOf(
        CuratedCloudModelOption("mimo-v2.6-pro", "小米 MiMo-V2.6 Pro", "通用对话与设备控制"),
        CuratedCloudModelOption("mimo-v2.6-flash", "小米 MiMo-V2.6 Flash", "轻量快速对话"),
        CuratedCloudModelOption("deepseek-v4.1-flash", "DeepSeek V4.1 Flash", "长上下文对话与工具调用"),
        CuratedCloudModelOption("gpt-6.1-terra", "GPT-6.1 Terra", "1M 上下文 · 复杂多步任务"),
        CuratedCloudModelOption("glm-5.4", "GLM-5.4 视觉版", "支持图像理解与推理"),
        CuratedCloudModelOption("glm-5.3-flash", "GLM-5.3 Flash", "轻量备用对话模型"),
    )
    const val DEFAULT_MODEL_ID = "mimo-v2.6-pro"
}

data class GatewayProbeResult(
    val ok: Boolean,
    val latencyMs: Long,
    val message: String,
    val modelCount: Int = 0,
)

/**
 * Coordinates the single-APK dual-mode lifecycle:
 * - On first launch (`UNDECIDED`) or in `COMPANION_CLIENT` mode, zero local SQLite / Ktor / ForegroundService
 *   resources run (0 background battery drain on family members' personal phones).
 * - In `HOME_HOST` mode, `HostForegroundService` hosts `MilocoEngine` + `ButlerHarness` + dual-connector `Ktor Netty`
 *   (`127.0.0.1:1830` + `0.0.0.0:18443` `PKCS12` TLS) + `NsdManager` `_miloco._tcp.` + `AndroidCameraHub`.
 */
object HostRuntime {
    private const val TAG = "MilocoHostRuntime"
    private const val PREFS_NAME = "miloco_boot_prefs"
    private const val KEY_ROLE = "local_role"
    private const val KEY_GATEWAY_URL = "gateway_base_url"
    private const val KEY_GATEWAY_TOKEN = "gateway_api_key"
    private const val KEY_GATEWAY_PROFILES = "gateway_profiles_v1"
    private const val KEY_ACTIVE_GATEWAY_PROFILE_ID = "active_gateway_profile_id"
    private const val KEY_PROFILE_TOKEN_PREFIX = "gateway_profile_key_"
    private const val KEY_COMPANION_CREDS = "companion_pairing_creds_sealed"
    private const val KEY_ROUTING_MODE = "engine_routing_mode"
    private const val KEY_BRAIN_SOURCE = "butler_brain_source"
    private const val KEY_CLOUD_MODEL = "selected_cloud_model"
    private const val KEY_LOCAL_PACK_ID = "selected_local_pack_id"
    private const val KEY_SYSTEM1_PACK_ID = "selected_system1_pack_id"
    private const val KEY_REASONING_EFFORT = "system2_reasoning_effort"
    private const val KEY_JEV_GATE_ENABLED = "jev_gate_enabled"
    private const val KEY_CLOUD_LOCAL_FALLBACK = "cloud_fallback_to_local"
    private const val KEY_ACCEL_PREF = "native_accel_pref"
    private const val KEY_DEMO_SANDBOX = "demo_sandbox_enabled"
    private const val KEY_THEME_MODE = "app_theme_mode"
    private const val KEY_CACHED_REAL_ACCOUNT = "cached_has_real_account_v1"
    private const val KEY_CACHED_HOME_NAME = "cached_home_name_v1"
    private const val KEY_HOST_MIC_ENABLED = "host_mic_enabled_v1"
    private const val KEY_HOST_MIC_ROOM_ID = "host_mic_room_id_v1"
    private const val KEY_ENGINEERING_CHAT_MODE = "engineering_chat_mode_v1"
    private const val KEY_EAR_FIRST_MODE = "ear_first_mode_v1"
    private const val KEY_EAR_LOCAL_TTS_ENABLED = "ear_local_tts_enabled_v1"
    private const val KV_LAN_CAMERA_URLS = "lan_camera_snapshot_urls"

    private lateinit var appContext: Context
    private var nsdCoordinator: MilocoNsdCoordinator? = null
    private val runtimeMutex = Mutex()
    private val runtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var store: MilocoStore? = null
    private var engine: MilocoEngine? = null
    private var harness: ButlerHarness? = null
    private var earAgent: EarAgent? = null
    private var earMaintenanceJob: Job? = null
    private var earAudioDispatchJob: Job? = null
    private var earAudioChannel: Channel<Pair<String, AcousticSegment>>? = null
    @Volatile
    private var localTts: TextToSpeech? = null
    @Volatile
    private var localTtsReady: Boolean = false
    private val pendingLocalTts = AtomicReference<Pair<String, String>?>(null)
    private val activeLocalTtsMute = AtomicReference<HostSpeakerEchoGuard.PlaybackMute?>(null)
    private val _earFirstModeFlow = MutableStateFlow(true)
    val earFirstModeFlow: StateFlow<Boolean> = _earFirstModeFlow.asStateFlow()
    private val _earLocalTtsEnabledFlow = MutableStateFlow(true)
    val earLocalTtsEnabledFlow: StateFlow<Boolean> = _earLocalTtsEnabledFlow.asStateFlow()
    private val _earAgentFlow = MutableStateFlow<EarAgent?>(null)
    val earAgentFlow: StateFlow<EarAgent?> = _earAgentFlow.asStateFlow()
    private val _earUpdateSeqFlow = MutableStateFlow(0L)
    val earUpdateSeqFlow: StateFlow<Long> = _earUpdateSeqFlow.asStateFlow()
    private val _recentEarTracesFlow = MutableStateFlow<List<DecisionTrace>>(emptyList())
    private var miotBridge: MiotBridgeManager? = null
    private var securityManager: HostSecurityManager? = null
    private var cameraHub: AndroidCameraHub? = null
    private var miotCameraHub: MiotMissCameraHub? = null
    private var hybridCameraSource: com.miloco.core.domain.CameraSource? = null
    private var keyframeDiskCache: KeyframeDiskCache? = null
    private var speechTranscriber: SpeechTranscriber? = null
    private var isolatedInferenceClient: SupervisorIsolatedInferenceClient? = null
    private var httpServer: MilocoHttpServer? = null
    private var schedulerJob: Job? = null
    private var networkCameraSamplerJob: Job? = null
    private var miotCameraSyncJob: Job? = null
    private var butlerProgressForwardJob: Job? = null
    private var bootLiveSyncJob: Job? = null

    private val _roleFlow = MutableStateFlow(LocalRolePreference.HOME_HOST)
    val roleFlow: StateFlow<LocalRolePreference> = _roleFlow.asStateFlow()

    private val _brainSourceFlow = MutableStateFlow(ButlerBrainSource.CLOUD_GATEWAY)
    val brainSourceFlow: StateFlow<ButlerBrainSource> = _brainSourceFlow.asStateFlow()

    private val _selectedCloudModelFlow = MutableStateFlow(CuratedCloudModelCatalog.DEFAULT_MODEL_ID)
    val selectedCloudModelFlow: StateFlow<String> = _selectedCloudModelFlow.asStateFlow()

    private val _selectedLocalPackIdFlow = MutableStateFlow<String?>(null)
    val selectedLocalPackIdFlow: StateFlow<String?> = _selectedLocalPackIdFlow.asStateFlow()

    private val _selectedSystem1PackIdFlow = MutableStateFlow<String?>(null)
    val selectedSystem1PackIdFlow: StateFlow<String?> = _selectedSystem1PackIdFlow.asStateFlow()

    private val _reasoningEffortFlow = MutableStateFlow("auto")
    val reasoningEffortFlow: StateFlow<String> = _reasoningEffortFlow.asStateFlow()

    private val _butlerProgressFlow = MutableStateFlow<com.miloco.core.domain.LiveButlerProgress?>(null)
    val butlerProgressFlow: StateFlow<com.miloco.core.domain.LiveButlerProgress?> = _butlerProgressFlow.asStateFlow()

    private val _jevGateEnabledFlow = MutableStateFlow(true)
    val jevGateEnabledFlow: StateFlow<Boolean> = _jevGateEnabledFlow.asStateFlow()

    private val _cloudFallbackToLocalFlow = MutableStateFlow(true)
    val cloudFallbackToLocalFlow: StateFlow<Boolean> = _cloudFallbackToLocalFlow.asStateFlow()

    private val _hasGatewayKeyFlow = MutableStateFlow(false)
    val hasGatewayKeyFlow: StateFlow<Boolean> = _hasGatewayKeyFlow.asStateFlow()

    private val _gatewayProfilesFlow = MutableStateFlow<List<CloudGatewayProfile>>(emptyList())
    val gatewayProfilesFlow: StateFlow<List<CloudGatewayProfile>> = _gatewayProfilesFlow.asStateFlow()

    private val _activeGatewayProfileIdFlow = MutableStateFlow("default")
    val activeGatewayProfileIdFlow: StateFlow<String> = _activeGatewayProfileIdFlow.asStateFlow()

    private val _llmHealthFlow = MutableStateFlow(LlmHealthStatus())
    val llmHealthFlow: StateFlow<LlmHealthStatus> = _llmHealthFlow.asStateFlow()

    private val _acceleratorPreferenceFlow = MutableStateFlow(NativeAcceleratorPreference.AUTO_BEST)
    val acceleratorPreferenceFlow: StateFlow<NativeAcceleratorPreference> = _acceleratorPreferenceFlow.asStateFlow()

    private val _verifiedModelPacksFlow = MutableStateFlow<List<VerifiedModelPackStatus>>(emptyList())
    val verifiedModelPacksFlow: StateFlow<List<VerifiedModelPackStatus>> = _verifiedModelPacksFlow.asStateFlow()

    private val _activeDownloadProgressFlow = MutableStateFlow<ModelDownloadProgress?>(null)
    val activeDownloadProgressFlow: StateFlow<ModelDownloadProgress?> = _activeDownloadProgressFlow.asStateFlow()

    private val _hardwareProfileFlow = MutableStateFlow<NativeHardwareProfile?>(null)
    val hardwareProfileFlow: StateFlow<NativeHardwareProfile?> = _hardwareProfileFlow.asStateFlow()

    private val _demoSandboxEnabledFlow = MutableStateFlow(false)
    val demoSandboxEnabledFlow: StateFlow<Boolean> = _demoSandboxEnabledFlow.asStateFlow()

    private val _themeModeFlow = MutableStateFlow(AppThemeMode.SYSTEM)
    val themeModeFlow: StateFlow<AppThemeMode> = _themeModeFlow.asStateFlow()

    private val downloadMutex = Mutex()

    private val _inForegroundFlow = MutableStateFlow(false)
    val inForegroundFlow: StateFlow<Boolean> = _inForegroundFlow.asStateFlow()

    private val _pendingDeepLinkPairUriFlow = MutableStateFlow<String?>(null)
    val pendingDeepLinkPairUriFlow: StateFlow<String?> = _pendingDeepLinkPairUriFlow.asStateFlow()

    private val _engineFlow = MutableStateFlow<MilocoEngine?>(null)
    val engineFlow: StateFlow<MilocoEngine?> = _engineFlow.asStateFlow()

    private val _harnessFlow = MutableStateFlow<ButlerHarness?>(null)
    val harnessFlow: StateFlow<ButlerHarness?> = _harnessFlow.asStateFlow()

    private val _miotBridgeFlow = MutableStateFlow<MiotBridgeManager?>(null)
    val miotBridgeFlow: StateFlow<MiotBridgeManager?> = _miotBridgeFlow.asStateFlow()

    private val _securityManagerFlow = MutableStateFlow<HostSecurityManager?>(null)
    val securityManagerFlow: StateFlow<HostSecurityManager?> = _securityManagerFlow.asStateFlow()

    private val _cameraHubFlow = MutableStateFlow<AndroidCameraHub?>(null)
    val cameraHubFlow: StateFlow<AndroidCameraHub?> = _cameraHubFlow.asStateFlow()

    val hostAcousticGate: AdaptiveAcousticGate = AdaptiveAcousticGate()

    private const val SESSION_WAV_HEADER_BYTES = 44
    private const val SESSION_SAMPLE_RATE = 16_000
    private data class PlayingAudio(val track: AudioTrack, val mute: HostSpeakerEchoGuard.PlaybackMute)

    private val playbackLock = Any()
    private var playbackJob: Job? = null
    private var playingAudio: PlayingAudio? = null
    private val _playingAudioRefId = MutableStateFlow<String?>(null)
    val playingAudioRefId: StateFlow<String?> = _playingAudioRefId.asStateFlow()

    fun hasSessionAudio(audioId: String): Boolean = harnessFlow.value?.audioCache?.hasAudio(audioId) == true

    fun playSessionAudio(audioId: String, durationMs: Long) {
        synchronized(playbackLock) {
            stopSessionAudioPlayback()
            val cache = harnessFlow.value?.audioCache ?: return
            if (!cache.hasAudio(audioId)) return
            playbackJob = runtimeScope.launch(Dispatchers.IO) {
                val ownJob = coroutineContext[Job]
                try {
                    playCachedWave(cache, audioId, durationMs)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "本机语音回放失败", e)
                } finally {
                    synchronized(playbackLock) {
                        if (playbackJob === ownJob) {
                            playbackJob = null
                            _playingAudioRefId.value = null
                        }
                    }
                }
            }
        }
    }

    private suspend fun playCachedWave(cache: VolatileSessionAudioCache, audioId: String, durationMs: Long) {
        val playbackContext = currentCoroutineContext()
        val wav = cache.readAudioWav(audioId) ?: return
        // readAudioWav constructs a canonical PCM16LE mono RIFF header in memory.
        val pcmSize = wav.size - SESSION_WAV_HEADER_BYTES
        if (pcmSize <= 0 || pcmSize % 2 != 0) return
        val frames = pcmSize / 2
        val sampleDurationMs = (frames * 1_000L + SESSION_SAMPLE_RATE - 1) / SESSION_SAMPLE_RATE
        val format = AudioFormat.Builder()
            .setSampleRate(SESSION_SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val track = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(pcmSize)
            .build()
        try {
            check(track.write(wav, SESSION_WAV_HEADER_BYTES, pcmSize) == pcmSize)
            val mute = synchronized(playbackLock) {
                if (!playbackContext.isActive || !cache.hasAudio(audioId)) return
                hostAcousticGate.echoGuard.muteForPlaybackMs(maxOf(durationMs, sampleDurationMs)).also {
                    playingAudio = PlayingAudio(track, it)
                    track.play()
                    _playingAudioRefId.value = audioId
                }
            }
            // Drain the hardware buffer, extending the tail for slow output routes.
            withTimeoutOrNull(sampleDurationMs + 2_000L) {
                while (track.playbackHeadPosition < frames && cache.hasAudio(audioId)) {
                    mute.extendFor(HostSpeakerEchoGuard.PLAYBACK_TAIL_MS)
                    delay(50L)
                }
            }
        } finally {
            synchronized(playbackLock) {
                if (playingAudio?.track === track) pausePlayingTrackLocked()
            }
            track.release()
        }
    }

    fun stopSessionAudioPlayback() {
        synchronized(playbackLock) {
            playbackJob?.cancel()
            playbackJob = null
            pausePlayingTrackLocked()
            _playingAudioRefId.value = null
        }
    }

    private fun pausePlayingTrackLocked() {
        val playback = playingAudio ?: return
        runCatching { playback.track.pause() }.onFailure { runCatching { playback.track.stop() } }
        playback.mute.finishWithTail()
        playingAudio = null
    }

    fun recentDecisionTraces(limit: Int = 20): List<DecisionTrace> =
        if (_earFirstModeFlow.value && earAgent != null) {
            _recentEarTracesFlow.value.take(limit.coerceAtLeast(1))
        } else {
            harness?.recentFastQaTraces(limit).orEmpty()
        }

    fun isEarFirstMode(): Boolean = _earFirstModeFlow.value

    suspend fun setEarFirstMode(enabled: Boolean) {
        _earFirstModeFlow.value = enabled
        if (::appContext.isInitialized) {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_EAR_FIRST_MODE, enabled)
                .apply()
        }
        restartHostEngineIfRunning()
    }

    fun setEarLocalTtsEnabled(enabled: Boolean) {
        _earLocalTtsEnabledFlow.value = enabled
        if (::appContext.isInitialized) {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_EAR_LOCAL_TTS_ENABLED, enabled)
                .apply()
        }
        if (!enabled) {
            runCatching { localTts?.stop() }
        }
    }

    private fun ensureLocalTtsInitialized(fallbackEngineIndex: Int = -1) {
        if (!::appContext.isInitialized) return
        if (fallbackEngineIndex < 0 && localTts != null) return
        runCatching {
            val candidateEngines = appContext.packageManager
                .queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0)
                .mapNotNull { it.serviceInfo?.packageName?.trim()?.takeIf { p -> p.isNotEmpty() } }
                .distinct()
            val explicitEngine = if (fallbackEngineIndex >= 0) candidateEngines.getOrNull(fallbackEngineIndex) else null
            if (fallbackEngineIndex >= 0 && explicitEngine == null) {
                Log.w(TAG, "Local Android TTS exhausted all installed engines ($candidateEngines)")
                return
            }

            if (fallbackEngineIndex >= 0) {
                runCatching { localTts?.shutdown() }
                localTts = null
                localTtsReady = false
            }

            var failedSynchronously = false
            lateinit var tts: TextToSpeech
            val listener = TextToSpeech.OnInitListener { status ->
                if (status == TextToSpeech.SUCCESS) {
                    localTts = tts
                    val defEngine = explicitEngine ?: runCatching { tts.defaultEngine }.getOrNull()
                    val res = runCatching { tts.setLanguage(Locale.SIMPLIFIED_CHINESE) }.getOrDefault(TextToSpeech.LANG_MISSING_DATA)
                    if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                        runCatching { tts.setLanguage(Locale.CHINESE) }
                    }
                    runCatching {
                        tts.setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build(),
                        )
                    }
                    runCatching { tts.setSpeechRate(1.08f) }
                    localTtsReady = true
                    Log.i(TAG, "Local Android TTS ready (engine=$defEngine, installed=$candidateEngines, langRes=$res)")
                    pendingLocalTts.getAndSet(null)?.let { (rId, txt) ->
                        speakOnPhoneTts(rId, txt)
                    }
                } else {
                    failedSynchronously = true
                    localTtsReady = false
                    Log.w(TAG, "Local Android TTS init failed (engine=${explicitEngine ?: "default"}, status=$status); trying fallback from $candidateEngines")
                    val nextIdx = fallbackEngineIndex + 1
                    if (nextIdx < candidateEngines.size) {
                        ensureLocalTtsInitialized(fallbackEngineIndex = nextIdx)
                    }
                }
            }
            tts = if (explicitEngine != null) {
                TextToSpeech(appContext, listener, explicitEngine)
            } else {
                TextToSpeech(appContext, listener)
            }
            if (!failedSynchronously) {
                tts.setOnUtteranceProgressListener(
                    object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            Log.i(TAG, "Local Android TTS playback started: $utteranceId")
                        }
                        override fun onDone(utteranceId: String?) {
                            Log.i(TAG, "Local Android TTS playback done: $utteranceId")
                            // Release long estimate immediately and leave only a short 300ms tail guard so follow-up speech is never deafened.
                            activeLocalTtsMute.getAndSet(null)?.finishWithTail(tailMs = 300L)
                        }
                        @Deprecated("Deprecated in Java")
                        @Suppress("DEPRECATION")
                        override fun onError(utteranceId: String?) {
                            Log.w(TAG, "Local Android TTS playback error: $utteranceId")
                            activeLocalTtsMute.getAndSet(null)?.finishWithTail(tailMs = 0L)
                        }
                    },
                )
                localTts = tts
            }
        }.onFailure {
            Log.w(TAG, "Local Android TTS init failed: ${it.message}")
        }
    }

    private fun speakOnPhoneTts(roomId: String, text: String) {
        if (!_earLocalTtsEnabledFlow.value) return
        val clean = text.trim().take(160)
        if (clean.isEmpty()) return
        ensureLocalTtsInitialized()
        val tts = localTts ?: return
        if (!localTtsReady) {
            pendingLocalTts.set(roomId to clean)
            Log.i(TAG, "Local Android TTS warming up; queued utterance (${clean.length} chars)")
            return
        }
        val estMs = (clean.length * 230L + 900L).coerceIn(1_500L, 25_000L)
        activeLocalTtsMute.getAndSet(null)?.finishWithTail(tailMs = 0L)
        hostAcousticGate.echoGuard.recordSpeakerPlayback(clean, roomId = roomId, openFollowUpWindow = false)
        activeLocalTtsMute.set(hostAcousticGate.echoGuard.muteForPlaybackMs(estMs, roomId = roomId))
        val uttId = "ear_tts_${System.currentTimeMillis()}"
        val params = android.os.Bundle().apply {
            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }
        val code = runCatching {
            tts.speak(clean, TextToSpeech.QUEUE_FLUSH, params, uttId)
        }.onFailure {
            Log.w(TAG, "Local Android TTS speak failed: ${it.message}")
            activeLocalTtsMute.getAndSet(null)?.finishWithTail(tailMs = 0L)
        }.getOrDefault(TextToSpeech.ERROR)
        Log.i(TAG, "Local Android TTS speak($uttId) rc=$code chars=${clean.length}")
        if (code != TextToSpeech.SUCCESS) {
            activeLocalTtsMute.getAndSet(null)?.finishWithTail(tailMs = 0L)
        }
    }

    suspend fun askFromAppChat(
        text: String,
        reasoningEffortOverride: String? = null,
    ): com.miloco.core.domain.EpisodeRecord {
        val activeEar = if (_earFirstModeFlow.value) earAgent else null
        val eng = engine
        if (activeEar != null && eng != null) {
            val roomId = _hostMicRoomIdFlow.value.ifBlank { "room_default" }
            val res = activeEar.chat(
                userText = text,
                roomId = roomId,
                backgroundScope = runtimeScope,
                allowAdminCommands = true,
                includePrivateMemory = true,
            )
            val ep = EarServerAdapter.toEpisodeRecord(
                result = res,
                userPrompt = text,
                accelerator = _hardwareProfileFlow.value?.activeAccelerator.orEmpty(),
            )
            eng.store.saveEpisode(ep)
            _earUpdateSeqFlow.value = _earUpdateSeqFlow.value + 1L
            return ep
        }
        val h = harness ?: error("管家引擎尚未就绪")
        return h.askButler(text, reasoningEffortOverride = reasoningEffortOverride)
    }

    private fun enqueueEarAudioSegment(roomId: String, segment: AcousticSegment) {
        if (engine?.isPerceptionPaused() == true) return
        earAudioChannel?.trySend(roomId to segment)
    }

    enum class HostMicRuntimeState {
        STOPPED,
        STARTING,
        RECORDING,
        FAILED,
    }

    data class HostMicStatus(
        val state: HostMicRuntimeState = HostMicRuntimeState.STOPPED,
        val roomId: String = "living_room",
        val errorMessage: String? = null,
    )

    private val _hostMicEnabledFlow = MutableStateFlow(false)
    val hostMicEnabledFlow: StateFlow<Boolean> = _hostMicEnabledFlow.asStateFlow()
    private val _hostMicRoomIdFlow = MutableStateFlow("living_room")
    val hostMicRoomIdFlow: StateFlow<String> = _hostMicRoomIdFlow.asStateFlow()
    private val _hostMicStatusFlow = MutableStateFlow(HostMicStatus())
    val hostMicStatusFlow: StateFlow<HostMicStatus> = _hostMicStatusFlow.asStateFlow()
    private val _engineeringChatModeFlow = MutableStateFlow(false)
    val engineeringChatModeFlow: StateFlow<Boolean> = _engineeringChatModeFlow.asStateFlow()
    private var hostMicLoopJob: Job? = null
    @Volatile
    private var inferenceWorkerBound: Boolean = false
    private val inferenceWorkerGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    private val inferenceWorkerConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            inferenceWorkerBound = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            // Keep `inferenceWorkerBound = true`: Android retains the BIND_AUTO_CREATE registration
            // across process death until `unbindService()` is explicitly called.
        }

        override fun onBindingDied(name: ComponentName?) {
            unbindInferenceWorker()
        }
    }

    private fun bindInferenceWorkerImportant(intent: Intent) {
        runCatching {
            val ok = appContext.bindService(
                intent,
                inferenceWorkerConnection,
                Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT,
            )
            if (ok) inferenceWorkerBound = true
        }.onFailure { err ->
            Log.w(TAG, "Failed to bind InferenceWorkerService with BIND_IMPORTANT: ${err.message}")
        }
    }

    private fun unbindInferenceWorker() {
        if (inferenceWorkerBound) {
            runCatching { appContext.unbindService(inferenceWorkerConnection) }
            inferenceWorkerBound = false
        }
    }

    fun isHostMicEnabled(): Boolean = _hostMicEnabledFlow.value

    fun currentHostMicRoomId(): String = _hostMicRoomIdFlow.value

    @Volatile
    private var cachedHostMicRoomLabel: String = "客厅"

    fun currentHostMicRoomLabel(): String = cachedHostMicRoomLabel.ifBlank { _hostMicRoomIdFlow.value }

    fun setEngineeringChatMode(enabled: Boolean) {
        _engineeringChatModeFlow.value = enabled
        if (::appContext.isInitialized) {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_ENGINEERING_CHAT_MODE, enabled)
                .apply()
        }
    }

    fun setHostMicRoomId(roomId: String, roomLabel: String? = null) {
        val clean = roomId.trim().ifEmpty { return }
        _hostMicRoomIdFlow.value = clean
        cachedHostMicRoomLabel = roomLabel?.trim()?.takeIf { it.isNotEmpty() } ?: clean
        _hostMicStatusFlow.value = _hostMicStatusFlow.value.copy(roomId = clean)
        if (::appContext.isInitialized) {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_HOST_MIC_ROOM_ID, clean)
                .apply()
        }
        if (_hostMicEnabledFlow.value) {
            setHostMicEnabled(true, clean)
        }
    }

    fun setHostMicEnabled(enabled: Boolean, roomId: String? = null) {
        val effectiveRoom = roomId?.trim()?.takeIf { it.isNotEmpty() } ?: _hostMicRoomIdFlow.value
        _hostMicRoomIdFlow.value = effectiveRoom
        _hostMicEnabledFlow.value = enabled
        val ctx = if (::appContext.isInitialized) appContext else return
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_HOST_MIC_ENABLED, enabled)
            .putString(KEY_HOST_MIC_ROOM_ID, effectiveRoom)
            .apply()
        HostForegroundService.requestRefreshForegroundTypes(ctx)
        hostMicLoopJob?.cancel()
        hostMicLoopJob = null
        // Always flush buffered PCM across mic session boundaries so stale audio never leaks into a later session!
        hostAcousticGate.reset()
        if (!enabled) {
            _hostMicStatusFlow.value = HostMicStatus(
                state = HostMicRuntimeState.STOPPED,
                roomId = effectiveRoom,
                errorMessage = null,
            )
            return
        }
        val hub = cameraHub
        val eng = engine
        if (hub == null || eng == null) {
            _hostMicStatusFlow.value = HostMicStatus(
                state = HostMicRuntimeState.STARTING,
                roomId = effectiveRoom,
                errorMessage = null,
            )
            return
        }
        _hostMicStatusFlow.value = HostMicStatus(
            state = HostMicRuntimeState.STARTING,
            roomId = effectiveRoom,
            errorMessage = null,
        )
        hostMicLoopJob = hub.launchHostAcousticGateLoop(
            scope = runtimeScope,
            context = ctx,
            acousticGate = hostAcousticGate,
            sourceId = "android_host_mic",
            roomId = effectiveRoom,
            enabledProvider = { _hostMicEnabledFlow.value },
            onRecorderStateChanged = { recording, errMsg ->
                _hostMicStatusFlow.value = when {
                    !_hostMicEnabledFlow.value -> HostMicStatus(
                        state = HostMicRuntimeState.STOPPED,
                        roomId = effectiveRoom,
                        errorMessage = null,
                    )
                    recording -> HostMicStatus(
                        state = HostMicRuntimeState.RECORDING,
                        roomId = effectiveRoom,
                        errorMessage = null,
                    )
                    !errMsg.isNullOrBlank() -> HostMicStatus(
                        state = HostMicRuntimeState.FAILED,
                        roomId = effectiveRoom,
                        errorMessage = errMsg,
                    )
                    else -> HostMicStatus(
                        state = HostMicRuntimeState.STARTING,
                        roomId = effectiveRoom,
                        errorMessage = null,
                    )
                }
            },
            onAcousticSegment = { rId, srcId, seg ->
                if (_earFirstModeFlow.value && earAgent != null) {
                    enqueueEarAudioSegment(rId, seg)
                } else {
                    miotCameraHub?.notifyRoomVoiceActivity(rId, seg.capturedAtMs)
                    eng.ingestAmbientAudioSegment(roomId = rId, sourceId = srcId, segment = seg)
                }
            },
        )
    }

    suspend fun captureLiveCameraSnapshot(cameraId: String): ByteArray? =
        hybridCameraSource?.captureSnapshot(cameraId)
            ?: miotCameraHub?.captureSnapshot(cameraId)
            ?: cameraHub?.captureSnapshot(cameraId)

    fun cameraLiveStatusLabel(cameraId: String): String? =
        miotCameraHub?.liveStatusLabel(cameraId)

    fun isMiotCameraFresh(cameraId: String): Boolean =
        miotCameraHub?.hasFreshFrame(cameraId) == true

    fun triggerCameraStreamSyncAsync() {
        runtimeScope.launch(Dispatchers.IO) {
            runCatching { miotCameraHub?.syncStreamsWithTopology() }
        }
    }

    private val _discoveredHostsFlow = MutableStateFlow<List<DiscoveredLanHost>>(emptyList())
    val discoveredHostsFlow: StateFlow<List<DiscoveredLanHost>> = _discoveredHostsFlow.asStateFlow()

    private val _companionClientFlow = MutableStateFlow<MilocoPinnedCompanionClient?>(null)
    val companionClientFlow: StateFlow<MilocoPinnedCompanionClient?> = _companionClientFlow.asStateFlow()

    private val _startupErrorFlow = MutableStateFlow<String?>(null)
    val startupErrorFlow: StateFlow<String?> = _startupErrorFlow.asStateFlow()

    private val _mcpAdminTokenFlow = MutableStateFlow<String?>(null)
    val mcpAdminTokenFlow: StateFlow<String?> = _mcpAdminTokenFlow.asStateFlow()

    private val _bootSyncingCloudFlow = MutableStateFlow(false)
    val bootSyncingCloudFlow: StateFlow<Boolean> = _bootSyncingCloudFlow.asStateFlow()

    private val _hasCachedRealAccountFlow = MutableStateFlow(false)
    val hasCachedRealAccountFlow: StateFlow<Boolean> = _hasCachedRealAccountFlow.asStateFlow()

    private val _cachedHomeNameFlow = MutableStateFlow<String?>(null)
    val cachedHomeNameFlow: StateFlow<String?> = _cachedHomeNameFlow.asStateFlow()

    private val _weatherFlow = MutableStateFlow<HouseholdWeatherSnapshot?>(null)
    val weatherFlow: StateFlow<HouseholdWeatherSnapshot?> = _weatherFlow.asStateFlow()

    fun initAppContext(context: Context) {
        appContext = context.applicationContext
        migrateLegacyRoutingPrefsIfNeeded()
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val initialRole = savedRole(appContext)
        _roleFlow.value = initialRole
        _brainSourceFlow.value = savedBrainSource()
        _selectedCloudModelFlow.value = savedCloudModel()
        _selectedLocalPackIdFlow.value = savedLocalPackId()
        _selectedSystem1PackIdFlow.value = savedSystem1PackId()
        _reasoningEffortFlow.value = savedReasoningEffort()
        _jevGateEnabledFlow.value = savedJevGateEnabled()
        _cloudFallbackToLocalFlow.value = savedCloudFallbackToLocal()
        ensureDefaultGatewayProfileInitialized()
        _gatewayProfilesFlow.value = loadGatewayProfiles()
        _activeGatewayProfileIdFlow.value = activeGatewayProfileId()
        _acceleratorPreferenceFlow.value = savedAcceleratorPreference()
        _demoSandboxEnabledFlow.value = prefs.getBoolean(KEY_DEMO_SANDBOX, false)
        _themeModeFlow.value = savedThemeMode()
        _hasCachedRealAccountFlow.value = prefs.getBoolean(KEY_CACHED_REAL_ACCOUNT, false)
        _cachedHomeNameFlow.value = prefs.getString(KEY_CACHED_HOME_NAME, null)?.takeIf { it.isNotBlank() }
        _hostMicRoomIdFlow.value = prefs.getString(KEY_HOST_MIC_ROOM_ID, "living_room")?.takeIf { it.isNotBlank() } ?: "living_room"
        _engineeringChatModeFlow.value = prefs.getBoolean(KEY_ENGINEERING_CHAT_MODE, false)
        _earFirstModeFlow.value = prefs.getBoolean(KEY_EAR_FIRST_MODE, true)
        _earLocalTtsEnabledFlow.value = prefs.getBoolean(KEY_EAR_LOCAL_TTS_ENABLED, true)
        if (_earFirstModeFlow.value && _earLocalTtsEnabledFlow.value) {
            ensureLocalTtsInitialized()
        }
        val savedMicOn = prefs.getBoolean(KEY_HOST_MIC_ENABLED, false)
        val hasMicPerm = ContextCompat.checkSelfPermission(appContext, android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        _hostMicEnabledFlow.value = savedMicOn && hasMicPerm

        val nsd = MilocoNsdCoordinator(appContext)
        nsdCoordinator = nsd
        runtimeScope.launch {
            nsd.discoveredFlow.collect { peers ->
                _discoveredHostsFlow.value = peers
                autoFollowMigratedOrDhcpHost(peers)
            }
        }
        // Move Keystore unsealing, model directory scans, companion restore, and Host SQLite pre-warm off Main Thread
        // so Application.onCreate returns in <10ms and cold start renders cached devices & chats immediately!
        runtimeScope.launch(Dispatchers.IO) {
            _hasGatewayKeyFlow.value = hasGatewayKeyConfigured()
            _verifiedModelPacksFlow.value = modelPackManager().listVerifiedPacks()
            restoreSavedCompanionClient()
            if (initialRole == LocalRolePreference.HOME_HOST) {
                runCatching { ensureHostEngineStarted() }
            }
        }
    }

    internal fun updateCachedBootHints(hasRealAccount: Boolean, homeName: String?) {
        val cleanName = homeName?.trim()?.takeIf { it.isNotEmpty() }
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_CACHED_REAL_ACCOUNT, hasRealAccount)
            .apply {
                if (cleanName != null) putString(KEY_CACHED_HOME_NAME, cleanName)
                else if (!hasRealAccount) remove(KEY_CACHED_HOME_NAME)
            }
            .apply()
        _hasCachedRealAccountFlow.value = hasRealAccount
        if (cleanName != null || !hasRealAccount) {
            _cachedHomeNameFlow.value = cleanName
        }
    }

    private fun migrateLegacyRoutingPrefsIfNeeded() {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.contains(KEY_BRAIN_SOURCE)) return
        val legacy = prefs.getString(KEY_ROUTING_MODE, null) ?: return
        val ed = prefs.edit()
        when (legacy) {
            "PURE_LOCAL_LLM" -> {
                ed.putString(KEY_BRAIN_SOURCE, ButlerBrainSource.LOCAL_GGUF.name)
                ed.putBoolean(KEY_JEV_GATE_ENABLED, true)
            }
            "CLOUD_LIGHTWEIGHT" -> {
                ed.putString(KEY_BRAIN_SOURCE, ButlerBrainSource.CLOUD_GATEWAY.name)
                ed.putBoolean(KEY_JEV_GATE_ENABLED, false)
                ed.putBoolean(KEY_CLOUD_LOCAL_FALLBACK, false)
            }
            else -> {
                ed.putString(KEY_BRAIN_SOURCE, ButlerBrainSource.CLOUD_GATEWAY.name)
                ed.putBoolean(KEY_JEV_GATE_ENABLED, true)
                ed.putBoolean(KEY_CLOUD_LOCAL_FALLBACK, true)
            }
        }
        ed.apply()
    }

    private fun modelPackManager(): OnDemandModelPackManager =
        OnDemandModelPackManager(File(appContext.filesDir, "models").apply { mkdirs() })

    fun savedBrainSource(): ButlerBrainSource {
        val raw = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_BRAIN_SOURCE, ButlerBrainSource.CLOUD_GATEWAY.name)
        return runCatching { ButlerBrainSource.valueOf(raw!!) }.getOrDefault(ButlerBrainSource.CLOUD_GATEWAY)
    }

    fun savedCloudModel(): String {
        val raw = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CLOUD_MODEL, CuratedCloudModelCatalog.DEFAULT_MODEL_ID)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: CuratedCloudModelCatalog.DEFAULT_MODEL_ID
        // Auto-migrate legacy `deepseek-flash` (fails OpenAI tool calls with HTTP 422 via Anthropic shim)
        return if (raw == "deepseek-flash") CuratedCloudModelCatalog.DEFAULT_MODEL_ID else raw
    }

    fun savedLocalPackId(): String? =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LOCAL_PACK_ID, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    fun savedSystem1PackId(): String? =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SYSTEM1_PACK_ID, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    fun savedReasoningEffort(): String {
        val raw = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_REASONING_EFFORT, "auto")
            ?.trim()
            ?.lowercase()
        return if (raw in setOf("auto", "low", "medium", "high")) raw!! else "auto"
    }

    fun setReasoningEffort(effort: String) {
        val clean = effort.trim().lowercase().takeIf { it in setOf("auto", "low", "medium", "high") } ?: "auto"
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_REASONING_EFFORT, clean)
            .apply()
        _reasoningEffortFlow.value = clean
    }

    fun effectiveWorkerPackId(
        brainSource: ButlerBrainSource = savedBrainSource(),
        jevEnabled: Boolean = savedJevGateEnabled(),
        system2PackId: String? = savedLocalPackId(),
        system1PackId: String? = savedSystem1PackId(),
    ): String? = when {
        brainSource == ButlerBrainSource.LOCAL_GGUF -> system2PackId ?: system1PackId
        jevEnabled -> system1PackId ?: system2PackId
        else -> system2PackId
    }

    fun savedJevGateEnabled(): Boolean =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_JEV_GATE_ENABLED, true)

    fun savedCloudFallbackToLocal(): Boolean =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_CLOUD_LOCAL_FALLBACK, true)

    fun needsLocalInferenceWorker(
        brainSource: ButlerBrainSource = savedBrainSource(),
        jevEnabled: Boolean = savedJevGateEnabled(),
        cloudFallback: Boolean = savedCloudFallbackToLocal(),
    ): Boolean = brainSource == ButlerBrainSource.LOCAL_GGUF || jevEnabled || cloudFallback

    fun savedAcceleratorPreference(): NativeAcceleratorPreference {
        val raw = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ACCEL_PREF, NativeAcceleratorPreference.AUTO_BEST.name)
        return runCatching { NativeAcceleratorPreference.valueOf(raw!!) }.getOrDefault(NativeAcceleratorPreference.AUTO_BEST)
    }

    fun setDemoSandboxEnabled(enabled: Boolean) {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_DEMO_SANDBOX, enabled)
            .apply()
        _demoSandboxEnabledFlow.value = enabled
    }

    fun savedThemeMode(): AppThemeMode {
        val raw = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_THEME_MODE, AppThemeMode.SYSTEM.name)
        return runCatching { AppThemeMode.valueOf(raw!!) }.getOrDefault(AppThemeMode.SYSTEM)
    }

    fun setThemeMode(mode: AppThemeMode) {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_THEME_MODE, mode.name)
            .apply()
        _themeModeFlow.value = mode
    }

    fun readEvidenceFrame(cameraId: String, frameId: String): ByteArray? =
        cameraHub?.pipeline?.ringBuffer?.findFrameBytes(cameraId, frameId)
            ?: keyframeDiskCache?.readKeyframe(cameraId, frameId)

    fun wasEvidenceFrameEvicted(cameraId: String, frameId: String): Boolean =
        keyframeDiskCache?.wasEvictedByQuota(cameraId, frameId) == true

    fun keyframeCacheSummary(): Pair<Int, Long> {
        val cache = keyframeDiskCache ?: return 0 to 0L
        return cache.retainedFrameCount() to cache.totalUsageBytes()
    }

    suspend fun exportAndShareDiagnosticPack(
        context: Context,
        appVersion: String,
        userFeedbackNote: String = "",
        includeRecentEpisodes: Boolean = false,
    ): File {
        val eng = engine ?: _engineFlow.value ?: error("主机引擎未运行")
        val pack = AnonymizedEpisodeExporter.exportDiagnosticPack(
            engine = eng,
            appVersion = appVersion,
            llmHealthState = _llmHealthFlow.value.state.name,
            driverAuthHealthState = eng.driverAuthHealth().state.name,
            userFeedbackNote = userFeedbackNote,
            includeRecentEpisodes = includeRecentEpisodes,
        )
        val diagDir = File(context.cacheDir, "diagnostics").apply { mkdirs() }
        // Keep only the 3 newest diagnostic bundles in cacheDir
        diagDir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(2)?.forEach { it.delete() }
        val outFile = File(diagDir, "miloco-diagnostic-${System.currentTimeMillis()}.json")
        withContext(Dispatchers.IO) {
            outFile.writeText(MilocoStore.json.encodeToString(AnonymizedDiagnosticPack.serializer(), pack))
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "application/json"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Miloco 脱敏诊断反馈包 ($appVersion)")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val chooser = Intent.createChooser(shareIntent, "分享脱敏诊断反馈包").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
        return outFile
    }

    suspend fun setBrainSource(source: ButlerBrainSource) {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_BRAIN_SOURCE, source.name)
            .apply()
        _brainSourceFlow.value = source
        restartHostEngineIfRunning()
    }

    suspend fun setSelectedCloudModel(modelId: String) {
        val clean = modelId.trim().ifEmpty { CuratedCloudModelCatalog.DEFAULT_MODEL_ID }
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CLOUD_MODEL, clean)
            .apply()
        // Keep active CloudGatewayProfile.primaryModel in sync so switching profiles & back never reverts the chosen model!
        val activeId = activeGatewayProfileId()
        val profiles = loadGatewayProfiles()
        if (profiles.any { it.profileId == activeId }) {
            saveGatewayProfilesList(
                profiles.map { p ->
                    if (p.profileId == activeId) p.copy(primaryModel = clean, updatedAtMs = System.currentTimeMillis()) else p
                },
            )
        }
        _selectedCloudModelFlow.value = clean
        restartHostEngineIfRunning()
    }

    suspend fun setSelectedLocalPackId(packId: String?): NativeHardwareProfile? {
        val clean = packId?.trim()?.takeIf { it.isNotEmpty() }
        val previousPackId = _selectedLocalPackIdFlow.value
        val targetSpec = clean?.let { id -> BuiltInModelCatalog.ALL_CURATED_PACKS.firstOrNull { it.packId == id } }
        val client = isolatedInferenceClient
        val nextEffectivePack = effectiveWorkerPackId(
            brainSource = _brainSourceFlow.value,
            jevEnabled = _jevGateEnabledFlow.value,
            system2PackId = clean,
            system1PackId = _selectedSystem1PackIdFlow.value,
        )
        val shouldReloadWorker = client != null && (
            _brainSourceFlow.value == ButlerBrainSource.LOCAL_GGUF ||
                !_jevGateEnabledFlow.value ||
                _selectedSystem1PackIdFlow.value == null
            )
        if (shouldReloadWorker) {
            val resp = client!!.reloadWorkerModels(_acceleratorPreferenceFlow.value, nextEffectivePack)
            val hw = resp?.hardwareProfile
            val loadedOk = resp != null && resp.ok && hw != null && (
                targetSpec == null ||
                    hw.loadedButlerModelFile == targetSpec.fileName ||
                    hw.loadedJevModelFile == targetSpec.fileName ||
                    hw.loadedOfflineAsrModelFile == targetSpec.fileName
                )
            if (!loadedOk) {
                // Best-effort rollback to previously working local GGUF so the worker isn't left unloaded!
                val rollbackPack = effectiveWorkerPackId(
                    brainSource = _brainSourceFlow.value,
                    jevEnabled = _jevGateEnabledFlow.value,
                    system2PackId = previousPackId,
                    system1PackId = _selectedSystem1PackIdFlow.value,
                )
                val rollbackResp = runCatching {
                    client.reloadWorkerModels(_acceleratorPreferenceFlow.value, rollbackPack)
                }.getOrNull()
                (rollbackResp?.hardwareProfile ?: hw)?.let { _hardwareProfileFlow.value = it }
                val label = targetSpec?.displayTitle ?: clean ?: "本地权重"
                error("权重「$label」未能载入内存（可能是设备剩余内存不足或 IPC 超时），已尝试恢复原模型状态")
            }
            _hardwareProfileFlow.value = hw!!
        }
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LOCAL_PACK_ID, clean)
            .apply()
        _selectedLocalPackIdFlow.value = clean
        return _hardwareProfileFlow.value
    }

    suspend fun setSelectedSystem1PackId(packId: String?): NativeHardwareProfile? {
        val clean = packId?.trim()?.takeIf { it.isNotEmpty() }
        val previousPackId = _selectedSystem1PackIdFlow.value
        val targetSpec = clean?.let { id -> BuiltInModelCatalog.ALL_CURATED_PACKS.firstOrNull { it.packId == id } }
        val client = isolatedInferenceClient
        // When System 2 is Cloud (or has no dedicated local pack yet), reload the local worker immediately with System 1's pack!
        val shouldReloadWorker = client != null && _jevGateEnabledFlow.value &&
            (_brainSourceFlow.value != ButlerBrainSource.LOCAL_GGUF || _selectedLocalPackIdFlow.value == null)
        if (shouldReloadWorker) {
            val resp = client!!.reloadWorkerModels(_acceleratorPreferenceFlow.value, clean)
            val hw = resp?.hardwareProfile
            val loadedOk = resp != null && resp.ok && hw != null && (
                targetSpec == null ||
                    hw.loadedJevModelFile == targetSpec.fileName ||
                    hw.loadedButlerModelFile == targetSpec.fileName
                )
            if (!loadedOk) {
                val rollbackResp = runCatching {
                    client.reloadWorkerModels(_acceleratorPreferenceFlow.value, previousPackId)
                }.getOrNull()
                (rollbackResp?.hardwareProfile ?: hw)?.let { _hardwareProfileFlow.value = it }
                val label = targetSpec?.displayTitle ?: clean ?: "System 1 本地小模型"
                error("System 1 权重「$label」载入失败，已恢复原状态")
            }
            _hardwareProfileFlow.value = hw!!
        }
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SYSTEM1_PACK_ID, clean)
            .apply()
        _selectedSystem1PackIdFlow.value = clean
        return _hardwareProfileFlow.value
    }

    suspend fun setJevGateEnabled(enabled: Boolean) {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_JEV_GATE_ENABLED, enabled)
            .apply()
        _jevGateEnabledFlow.value = enabled
        restartHostEngineIfRunning()
    }

    suspend fun setCloudFallbackToLocal(enabled: Boolean) {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_CLOUD_LOCAL_FALLBACK, enabled)
            .apply()
        _cloudFallbackToLocalFlow.value = enabled
        restartHostEngineIfRunning()
    }

    private suspend fun restartHostEngineIfRunning() {
        if (_roleFlow.value == LocalRolePreference.HOME_HOST) {
            stopHostEngine()
            ensureHostEngineStarted()
        }
    }

    suspend fun setAcceleratorPreference(pref: NativeAcceleratorPreference): NativeHardwareProfile? {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ACCEL_PREF, pref.name)
            .apply()
        _acceleratorPreferenceFlow.value = pref
        val activePack = effectiveWorkerPackId(
            brainSource = _brainSourceFlow.value,
            jevEnabled = _jevGateEnabledFlow.value,
            system2PackId = _selectedLocalPackIdFlow.value,
            system1PackId = _selectedSystem1PackIdFlow.value,
        )
        val resp = isolatedInferenceClient?.reloadWorkerModels(pref, activePack)
        resp?.hardwareProfile?.let { _hardwareProfileFlow.value = it }
        return _hardwareProfileFlow.value
    }

    suspend fun refreshInferenceWorkerStatus(): NativeHardwareProfile? {
        _verifiedModelPacksFlow.value = modelPackManager().listVerifiedPacks()
        val resp = isolatedInferenceClient?.pingWorker()
        resp?.hardwareProfile?.let { _hardwareProfileFlow.value = it }
        return _hardwareProfileFlow.value
    }

    suspend fun loadHouseholdProfile(): HouseholdProfile {
        val st = store ?: _engineFlow.value?.store ?: return HouseholdProfile()
        return st.getKv<HouseholdProfile>(ButlerHarness.KV_HOUSEHOLD_PROFILE) ?: HouseholdProfile()
    }

    suspend fun saveHouseholdProfile(profile: HouseholdProfile) {
        val st = store ?: _engineFlow.value?.store ?: return
        st.updateHouseholdProfile { current ->
            val members = current.members.associateBy { it.id }
            profile.copy(members = profile.members.map { it.copy(preferences = members[it.id]?.preferences.orEmpty()) })
        }
    }

    suspend fun setHomeLocationByCityQuery(cityQuery: String): Pair<HouseholdProfile, HouseholdWeatherSnapshot?> =
        withContext(Dispatchers.IO) {
            val clean = cityQuery.trim()
            require(clean.isNotEmpty()) { "请输入城市名称（如：北京海淀 / 上海 / 深圳）" }
            val h = harness ?: _harnessFlow.value
            val ws = h?.weatherService ?: WeatherService()
            val policy = (engine ?: _engineFlow.value)?.currentEgressPolicy() ?: EgressPolicy()
            val geo = ws.resolveLocation(clean, allowRemoteLookup = !policy.zeroEgress)
            if (geo == null && !policy.zeroEgress) {
                error("未能解析城市「$clean」，请尝试输入标准城市名（如：北京 / 上海 / 深圳 / 杭州）")
            }
            val cur = loadHouseholdProfile()
            val updated = cur.copy(
                locationCity = geo?.city ?: clean,
                locationDistrict = geo?.district ?: "",
                locationLatitude = geo?.latitude,
                locationLongitude = geo?.longitude,
                locationTimezone = geo?.timezone ?: cur.locationTimezone,
                locationSource = "manual",
            )
            saveHouseholdProfile(updated)
            val st = store ?: _engineFlow.value?.store
            runCatching { st?.deleteKv(WeatherService.KV_HOUSEHOLD_WEATHER) }
            _weatherFlow.value = null
            val snap = refreshHomeWeather(forceRefresh = true)
            updated to snap
        }

    suspend fun setHomeLocationByCoordinates(
        latitude: Double,
        longitude: Double,
        labelCity: String = "",
        labelDistrict: String = "",
    ): Pair<HouseholdProfile, HouseholdWeatherSnapshot?> =
        withContext(Dispatchers.IO) {
            val cur = loadHouseholdProfile()
            val cityText = labelCity.trim().ifEmpty { cur.locationCity.ifBlank { "当前位置" } }
            val updated = cur.copy(
                locationCity = cityText,
                locationDistrict = labelDistrict.trim(),
                locationLatitude = latitude,
                locationLongitude = longitude,
                locationSource = "manual",
            )
            saveHouseholdProfile(updated)
            val st = store ?: _engineFlow.value?.store
            runCatching { st?.deleteKv(WeatherService.KV_HOUSEHOLD_WEATHER) }
            _weatherFlow.value = null
            val snap = refreshHomeWeather(forceRefresh = true)
            updated to snap
        }

    internal fun publishCachedWeather(snapshot: HouseholdWeatherSnapshot?) {
        if (snapshot != null && snapshot != _weatherFlow.value) {
            _weatherFlow.value = snapshot
        }
    }

    suspend fun refreshHomeWeather(forceRefresh: Boolean = false): HouseholdWeatherSnapshot? =
        withContext(Dispatchers.IO) {
            val st = store ?: _engineFlow.value?.store ?: return@withContext _weatherFlow.value
            val h = harness ?: _harnessFlow.value
            val ws = h?.weatherService ?: WeatherService()
            val prof = st.getKv<HouseholdProfile>(ButlerHarness.KV_HOUSEHOLD_PROFILE)
            val policy = (engine ?: _engineFlow.value)?.currentEgressPolicy() ?: EgressPolicy()
            val snap = ws.getOrRefreshHomeWeather(
                store = st,
                profile = prof,
                egressPolicy = policy,
                forceRefresh = forceRefresh,
            )
            _weatherFlow.value = snap
            snap
        }

    suspend fun registerNetworkCameraSnapshotUrl(cameraId: String, httpSnapshotUrl: String) {
        val hub = cameraHub ?: _cameraHubFlow.value
        hub?.registerSnapshotUrl(cameraId, httpSnapshotUrl)
        val st = store ?: _engineFlow.value?.store ?: return
        val existing = st.getKv<Map<String, String>>(KV_LAN_CAMERA_URLS).orEmpty().toMutableMap()
        val clean = httpSnapshotUrl.trim()
        if (clean.isEmpty()) existing.remove(cameraId) else existing[cameraId] = clean
        st.setKv(KV_LAN_CAMERA_URLS, existing)
    }

    suspend fun copyMemberAvatarToPrivateStorage(sourceUri: Uri, memberId: String): String =
        withContext(Dispatchers.IO) {
            val dir = File(appContext.filesDir, "avatars").apply { mkdirs() }
            val safeId = memberId.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.ifEmpty { "member" }
            val dst = File(dir, "${safeId}_${System.currentTimeMillis()}.jpg")
            appContext.contentResolver.openInputStream(sourceUri)?.use { input ->
                dst.outputStream().use { out -> input.copyTo(out) }
            } ?: error("无法读取所选照片")
            dst.absolutePath
        }

    fun currentBrainBadge(
        brainSource: ButlerBrainSource = _brainSourceFlow.value,
        cloudModel: String = _selectedCloudModelFlow.value,
        hasKey: Boolean = _hasGatewayKeyFlow.value,
        hw: NativeHardwareProfile? = _hardwareProfileFlow.value,
    ): String {
        val localModel = hw?.loadedButlerModelFile ?: hw?.loadedJevModelFile
        val accelShort = when {
            hw == null -> ""
            "Hexagon" in hw.activeAccelerator -> "Hexagon NPU"
            "Adreno" in hw.activeAccelerator -> "Adreno GPU"
            "Vulkan" in hw.activeAccelerator -> "Vulkan GPU"
            else -> "CPU"
        }
        return when (brainSource) {
            ButlerBrainSource.CLOUD_GATEWAY -> {
                if (hasKey) {
                    "云端 · $cloudModel"
                } else if (localModel != null) {
                    "未填云端 Key · 暂用本地 ${localModel.removeSuffix(".gguf")} ($accelShort)"
                } else {
                    "未配置模型（点此去填云端 Key 或下本地模型）"
                }
            }
            ButlerBrainSource.LOCAL_GGUF -> {
                if (localModel != null) {
                    "本地 · ${localModel.removeSuffix(".gguf")} ($accelShort)"
                } else {
                    "本地模式 · 尚未下载模型（点此去下载）"
                }
            }
        }
    }

    suspend fun downloadCuratedModelPack(spec: LocalModelPackSpec): VerifiedModelPackStatus =
        downloadMutex.withLock {
            val mgr = modelPackManager()
            _activeDownloadProgressFlow.value = ModelDownloadProgress(spec.packId, 0L, spec.approximateSizeBytes, "正在连接镜像节点...")
            try {
                val status = mgr.downloadAndVerifyPack(spec) { prog ->
                    _activeDownloadProgressFlow.value = prog
                }
                _verifiedModelPacksFlow.value = mgr.listVerifiedPacks()
                _activeDownloadProgressFlow.value = ModelDownloadProgress(
                    spec.packId,
                    status.sizeBytes,
                    status.sizeBytes,
                    "正在加载至本地推理引擎...",
                )
                val activePack = effectiveWorkerPackId(
                    brainSource = _brainSourceFlow.value,
                    jevEnabled = _jevGateEnabledFlow.value,
                    system2PackId = _selectedLocalPackIdFlow.value,
                    system1PackId = _selectedSystem1PackIdFlow.value,
                )
                val reloadResp = isolatedInferenceClient?.reloadWorkerModels(
                    _acceleratorPreferenceFlow.value,
                    activePack,
                )
                reloadResp?.hardwareProfile?.let { _hardwareProfileFlow.value = it }
                status
            } finally {
                _activeDownloadProgressFlow.value = null
            }
        }

    suspend fun deleteModelPack(packId: String): Boolean = downloadMutex.withLock {
        val mgr = modelPackManager()
        val deleted = mgr.deletePack(packId)
        _verifiedModelPacksFlow.value = mgr.listVerifiedPacks()
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (_selectedLocalPackIdFlow.value == packId) {
            prefs.edit().remove(KEY_LOCAL_PACK_ID).apply()
            _selectedLocalPackIdFlow.value = null
        }
        if (_selectedSystem1PackIdFlow.value == packId) {
            prefs.edit().remove(KEY_SYSTEM1_PACK_ID).apply()
            _selectedSystem1PackIdFlow.value = null
        }
        val activePack = effectiveWorkerPackId(
            brainSource = _brainSourceFlow.value,
            jevEnabled = _jevGateEnabledFlow.value,
            system2PackId = _selectedLocalPackIdFlow.value,
            system1PackId = _selectedSystem1PackIdFlow.value,
        )
        val reloadResp = isolatedInferenceClient?.reloadWorkerModels(
            _acceleratorPreferenceFlow.value,
            activePack,
        )
        reloadResp?.hardwareProfile?.let { _hardwareProfileFlow.value = it }
        deleted
    }

    suspend fun probeGatewayConnectivity(
        baseUrl: String,
        apiKeyInput: String,
        modelId: String = _selectedCloudModelFlow.value,
    ): GatewayProbeResult =
        withContext(Dispatchers.IO) {
            val cleanUrl = LlmGatewayConfig.normalizeOpenAiV1Url(baseUrl.trim().ifEmpty { savedGatewayUrl() })
            val inputKey = apiKeyInput.trim()
            val resolvedKey = if (inputKey.isNotEmpty()) {
                inputKey
            } else {
                // Atomically pair the active profile's own saved URL with its own sealed key (never cross-pair on concurrent switches!)
                val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val activeId = prefs.getString(KEY_ACTIVE_GATEWAY_PROFILE_ID, "default")?.takeIf { it.isNotBlank() } ?: "default"
                val profiles = loadGatewayProfiles()
                val activeProfile = profiles.firstOrNull { it.profileId == activeId }
                val activeUrl = activeProfile?.baseUrl ?: savedGatewayUrl()
                val rawSealed = prefs.getString("${KEY_PROFILE_TOKEN_PREFIX}$activeId", null)?.trim()
                    ?: prefs.getString(KEY_GATEWAY_TOKEN, null)?.trim()
                val activeUnsealed = rawSealed
                    ?.let { runCatching { AndroidKeystoreCrypto.unsealString(it) }.getOrDefault(it) }
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }

                if (activeUnsealed != null) {
                    if (!GatewayPreflightProber.sameOrigin(activeUrl, cleanUrl)) {
                        return@withContext GatewayProbeResult(
                            ok = false,
                            latencyMs = 0L,
                            message = "网关地址已变更为新主机，为防止旧 Key 泄露给第三方，请先填入新网关对应的 API Key 再测试",
                        )
                    }
                    activeUnsealed
                } else {
                    val envCfg = LlmGatewayConfig.fromEnvOrDotenv()
                    if (envCfg != null && GatewayPreflightProber.sameOrigin(envCfg.baseUrl, cleanUrl)) {
                        envCfg.apiKey
                    } else {
                        ""
                    }
                }
            }
            if (resolvedKey.isEmpty()) {
                return@withContext GatewayProbeResult(false, 0L, "尚未填写网关 API Key（或已更换网关主机，请填入新 Key）")
            }
            val preflight = GatewayPreflightProber.probeTwoStage(
                baseUrl = cleanUrl,
                apiKey = resolvedKey,
                modelId = modelId,
            )
            // Ad-hoc test probes report inline in MiAiEngineSection and NEVER overwrite the active router's global health banner!
            GatewayProbeResult(
                ok = preflight.ok,
                latencyMs = preflight.latencyMs,
                message = preflight.message,
                modelCount = preflight.modelCount,
            )
        }

    fun onActivityForegroundChanged(inForeground: Boolean) {
        _inForegroundFlow.value = inForeground
        val role = _roleFlow.value
        if (role != LocalRolePreference.HOME_HOST) {
            if (inForeground) {
                nsdCoordinator?.startForegroundDiscovery()
            } else {
                nsdCoordinator?.stopForegroundDiscoveryIfNotAdvertising()
            }
        }
    }

    fun onDeepLinkPairUriReceived(uriString: String?) {
        val clean = uriString?.trim()?.takeIf { it.startsWith("miloco://pair") } ?: return
        _pendingDeepLinkPairUriFlow.value = clean
        if (_roleFlow.value != LocalRolePreference.COMPANION_CLIENT) {
            runtimeScope.launch { switchRole(LocalRolePreference.COMPANION_CLIENT) }
        }
    }

    fun consumeDeepLinkPairUri() {
        _pendingDeepLinkPairUriFlow.value = null
    }

    fun currentShadowGateSummary(): ShadowGateSummary? = isolatedInferenceClient?.shadowStats()

    private fun autoFollowMigratedOrDhcpHost(peers: List<DiscoveredLanHost>) {
        val activeClient = _companionClientFlow.value ?: return
        val creds = activeClient.credentials
        val matched = peers.firstOrNull {
            it.certFp.equals(creds.certFp, ignoreCase = true) &&
                it.httpsBaseUrl != creds.hostBaseUrl
        } ?: return

        val updatedCreds = creds.copy(hostBaseUrl = matched.httpsBaseUrl)
        persistCompanionCredentials(updatedCreds)
        _companionClientFlow.value?.close()
        _companionClientFlow.value = runCatching { MilocoPinnedCompanionClient(updatedCreds) }.getOrNull()
    }

    private fun restoreSavedCompanionClient() {
        val sealedRaw = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_COMPANION_CREDS, null) ?: return
        val creds = runCatching {
            val plain = AndroidKeystoreCrypto.unsealString(sealedRaw)
            MilocoStore.json.decodeFromString(CompanionPairingCredentials.serializer(), plain)
        }.getOrNull() ?: return
        _companionClientFlow.value?.close()
        _companionClientFlow.value = runCatching { MilocoPinnedCompanionClient(creds) }.getOrNull()
    }

    private fun persistCompanionCredentials(creds: CompanionPairingCredentials) {
        val plain = MilocoStore.json.encodeToString(CompanionPairingCredentials.serializer(), creds)
        val sealed = AndroidKeystoreCrypto.sealString(plain)
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_COMPANION_CREDS, sealed)
            .apply()
    }

    suspend fun pairAndSaveCompanion(
        hostBaseUrl: String,
        expectedCertFp: String,
        pairingId: String,
        sixDigitCode: String,
        pairingSecret: String,
        deviceName: String,
    ): MilocoPinnedCompanionClient {
        val hwPubKeyB64 = AndroidKeystoreCrypto.getOrCreateBiometricApprovalPublicKeySpkiBase64()
        val creds = MilocoPinnedCompanionClient.pairWithHost(
            hostBaseUrl = hostBaseUrl,
            expectedCertFp = expectedCertFp,
            pairingId = pairingId,
            sixDigitCode = sixDigitCode,
            pairingSecret = pairingSecret,
            deviceName = deviceName,
            hardwareKeystorePublicKeySpkiBase64 = hwPubKeyB64,
        )
        persistCompanionCredentials(creds)
        _companionClientFlow.value?.close()
        val client = MilocoPinnedCompanionClient(creds)
        _companionClientFlow.value = client
        if (_roleFlow.value != LocalRolePreference.COMPANION_CLIENT) {
            switchRole(LocalRolePreference.COMPANION_CLIENT)
        }
        return client
    }

    fun clearSavedCompanion() {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_COMPANION_CREDS)
            .apply()
        _companionClientFlow.value?.close()
        _companionClientFlow.value = null
    }

    suspend fun importEncryptedMigrationAndReload(
        bundle: EncryptedHomeSnapshotV2,
        passphrase: String,
    ) {
        val eng = engine ?: error("主机引擎未运行")
        val sec = securityManager ?: error("安全管理器未初始化")
        sec.importEncryptedSnapshotV2(
            engine = eng,
            encrypted = bundle,
            passphrase = passphrase,
        )
        stopHostEngine()
        ensureHostEngineStarted()
    }

    fun savedRole(context: Context): LocalRolePreference {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ROLE, LocalRolePreference.HOME_HOST.name)
        val parsed = runCatching { LocalRolePreference.valueOf(raw!!) }
            .getOrDefault(LocalRolePreference.HOME_HOST)
        return if (parsed == LocalRolePreference.UNDECIDED) LocalRolePreference.HOME_HOST else parsed
    }

    private fun ensureDefaultGatewayProfileInitialized() {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getString(KEY_GATEWAY_PROFILES, null).isNullOrBlank()) return
        val existingUrl = savedGatewayUrl()
        val existingToken = prefs.getString(KEY_GATEWAY_TOKEN, null)?.trim()
        val hasKey = !existingToken.isNullOrBlank()
        val defaultProf = CloudGatewayProfile(
            profileId = "default",
            name = "默认云端网关",
            baseUrl = existingUrl,
            primaryModel = savedCloudModel(),
            hasApiKey = hasKey,
            updatedAtMs = System.currentTimeMillis(),
        )
        val ed = prefs.edit()
            .putString(KEY_GATEWAY_PROFILES, MilocoStore.json.encodeToString(ListSerializer(CloudGatewayProfile.serializer()), listOf(defaultProf)))
            .putString(KEY_ACTIVE_GATEWAY_PROFILE_ID, "default")
        if (!existingToken.isNullOrBlank()) {
            ed.putString("${KEY_PROFILE_TOKEN_PREFIX}default", existingToken)
        }
        ed.apply()
    }

    private fun loadGatewayProfiles(): List<CloudGatewayProfile> {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_GATEWAY_PROFILES, null)?.takeIf { it.isNotBlank() } ?: return emptyList()
        val parsed = runCatching {
            MilocoStore.json.decodeFromString(ListSerializer(CloudGatewayProfile.serializer()), raw)
        }.getOrDefault(emptyList())
        return parsed.map { p ->
            val hasSealed = !prefs.getString("${KEY_PROFILE_TOKEN_PREFIX}${p.profileId}", null).isNullOrBlank()
            p.copy(hasApiKey = hasSealed)
        }
    }

    private fun saveGatewayProfilesList(profiles: List<CloudGatewayProfile>) {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_GATEWAY_PROFILES, MilocoStore.json.encodeToString(ListSerializer(CloudGatewayProfile.serializer()), profiles))
            .apply()
        _gatewayProfilesFlow.value = profiles
    }

    fun activeGatewayProfileId(): String =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE_GATEWAY_PROFILE_ID, "default")
            ?.takeIf { it.isNotBlank() } ?: "default"

    private fun unsealActiveGatewayKey(): String? {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val activeId = activeGatewayProfileId()
        val raw = prefs.getString("${KEY_PROFILE_TOKEN_PREFIX}$activeId", null)?.trim()
            ?: prefs.getString(KEY_GATEWAY_TOKEN, null)?.trim()
            ?: return null
        return runCatching { AndroidKeystoreCrypto.unsealString(raw) }.getOrDefault(raw).trim().takeIf { it.isNotEmpty() }
    }

    fun savedGatewayUrl(): String =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_GATEWAY_URL, "https://api.xiaomimimo.com/v1")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: "https://api.xiaomimimo.com/v1"

    fun hasGatewayKeyConfigured(): Boolean =
        unsealActiveGatewayKey() != null || LlmGatewayConfig.fromEnvOrDotenv() != null

    suspend fun updateGatewayCredentials(baseUrl: String, apiKey: String) {
        val activeId = activeGatewayProfileId()
        val profiles = loadGatewayProfiles()
        val cur = profiles.firstOrNull { it.profileId == activeId }
        saveGatewayProfile(
            profileId = activeId,
            name = cur?.name ?: "默认云端网关",
            baseUrl = baseUrl,
            primaryModel = _selectedCloudModelFlow.value,
            apiKeyInput = apiKey,
            activateNow = true,
        )
    }

    suspend fun saveGatewayProfile(
        profileId: String? = null,
        name: String,
        baseUrl: String,
        primaryModel: String = _selectedCloudModelFlow.value,
        apiKeyInput: String,
        activateNow: Boolean = true,
    ): CloudGatewayProfile {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val normalizedUrl = LlmGatewayConfig.normalizeOpenAiV1Url(baseUrl)
        val trimmedKey = apiKeyInput.trim()
        val cleanName = name.trim().ifEmpty { "云端档案" }
        val cleanModel = primaryModel.trim().ifEmpty { CuratedCloudModelCatalog.DEFAULT_MODEL_ID }
        val profiles = loadGatewayProfiles().toMutableList()
        val existing = profileId?.let { id -> profiles.firstOrNull { it.profileId == id } }
        val id = existing?.profileId ?: "prof_${UUID.randomUUID().toString().take(6)}"

        // Anti-phishing hard rule: changing baseUrl host/origin ALWAYS forbids reusing an old profile's API key!
        val sealedKeyToStore: String = if (trimmedKey.isNotEmpty()) {
            AndroidKeystoreCrypto.sealString(trimmedKey)
        } else if (existing != null) {
            require(GatewayPreflightProber.sameOrigin(existing.baseUrl, normalizedUrl)) {
                "已更换网关主机地址，为防止 API Key 泄露给第三方主机，请重新粘贴新网关对应的 API Key"
            }
            prefs.getString("${KEY_PROFILE_TOKEN_PREFIX}${existing.profileId}", null)
                ?: prefs.getString(KEY_GATEWAY_TOKEN, null)
                ?: throw IllegalArgumentException("请先填入网关 API Key")
        } else {
            throw IllegalArgumentException("新建云端档案必须填写 API Key")
        }

        val updated = CloudGatewayProfile(
            profileId = id,
            name = cleanName,
            baseUrl = normalizedUrl,
            primaryModel = cleanModel,
            hasApiKey = true,
            updatedAtMs = System.currentTimeMillis(),
        )
        val idx = profiles.indexOfFirst { it.profileId == id }
        if (idx >= 0) profiles[idx] = updated else profiles.add(updated)

        val ed = prefs.edit()
            .putString("${KEY_PROFILE_TOKEN_PREFIX}$id", sealedKeyToStore)
        if (activateNow) {
            ed.putString(KEY_ACTIVE_GATEWAY_PROFILE_ID, id)
            ed.putString(KEY_GATEWAY_URL, normalizedUrl)
            ed.putString(KEY_GATEWAY_TOKEN, sealedKeyToStore)
            ed.putString(KEY_CLOUD_MODEL, cleanModel)
        }
        ed.apply()
        saveGatewayProfilesList(profiles)
        if (activateNow) {
            _activeGatewayProfileIdFlow.value = id
            _selectedCloudModelFlow.value = cleanModel
            _hasGatewayKeyFlow.value = hasGatewayKeyConfigured()
            _llmHealthFlow.value = LlmHealthStatus(state = LlmHealthState.HEALTHY, model = cleanModel, updatedAtMs = System.currentTimeMillis())
            restartHostEngineIfRunning()
        }
        return updated
    }

    suspend fun switchGatewayProfile(profileId: String) {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val profiles = loadGatewayProfiles()
        val target = profiles.firstOrNull { it.profileId == profileId } ?: error("找不到云端档案 $profileId")
        val sealedKey = prefs.getString("${KEY_PROFILE_TOKEN_PREFIX}${target.profileId}", null)
        val ed = prefs.edit()
            .putString(KEY_ACTIVE_GATEWAY_PROFILE_ID, target.profileId)
            .putString(KEY_GATEWAY_URL, target.baseUrl)
            .putString(KEY_CLOUD_MODEL, target.primaryModel)
        if (!sealedKey.isNullOrBlank()) {
            ed.putString(KEY_GATEWAY_TOKEN, sealedKey)
        } else {
            ed.remove(KEY_GATEWAY_TOKEN)
        }
        ed.apply()
        _activeGatewayProfileIdFlow.value = target.profileId
        _selectedCloudModelFlow.value = target.primaryModel
        _hasGatewayKeyFlow.value = hasGatewayKeyConfigured()
        _llmHealthFlow.value = LlmHealthStatus(state = LlmHealthState.HEALTHY, model = target.primaryModel, updatedAtMs = System.currentTimeMillis())
        restartHostEngineIfRunning()
    }

    suspend fun deleteGatewayProfile(profileId: String) {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val profiles = loadGatewayProfiles()
        require(profiles.size > 1) { "至少需保留 1 个云端网关档案" }
        val remaining = profiles.filterNot { it.profileId == profileId }
        prefs.edit().remove("${KEY_PROFILE_TOKEN_PREFIX}$profileId").apply()
        saveGatewayProfilesList(remaining)
        if (activeGatewayProfileId() == profileId) {
            switchGatewayProfile(remaining.first().profileId)
        }
    }

    suspend fun switchRole(role: LocalRolePreference) {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ROLE, role.name)
            .apply()
        _roleFlow.value = role

        if (role == LocalRolePreference.HOME_HOST) {
            ensureHostEngineStarted()
            val intent = Intent(appContext, HostForegroundService::class.java)
            runCatching { ContextCompat.startForegroundService(appContext, intent) }
        } else {
            runCatching { appContext.stopService(Intent(appContext, HostForegroundService::class.java)) }
            stopHostEngine()
        }
    }

    suspend fun ensureHostEngineStarted(): MilocoEngine = withContext(Dispatchers.IO) {
        runtimeMutex.withLock {
        engine?.let { return@withLock it }

        val dbFile = File(appContext.filesDir, "miloco3.db")
        val openedStore = MilocoStore.openFile(dbFile)
        try {
            val createdEngine = MilocoEngine.createWithMock(openedStore)
            val createdBridge = MiotBridgeManager(
                engine = createdEngine,
                store = openedStore,
                onActiveHomeSynced = { homeSummary ->
                    runtimeScope.launch {
                        runCatching {
                            val ws = harness?.weatherService ?: WeatherService()
                            ws.syncHomeLocationFromMiot(
                                store = openedStore,
                                homeName = homeSummary.homeName,
                                latitude = homeSummary.latitude,
                                longitude = homeSummary.longitude,
                                rawAddress = homeSummary.address,
                                egressPolicy = createdEngine.currentEgressPolicy(),
                            )
                            refreshHomeWeather(forceRefresh = false)
                        }
                    }
                },
            )
            val createdKeyframeCache = KeyframeDiskCache(
                // Keep existing evidence addresses and apply the same quota across upgrades.
                rootDir = File(appContext.filesDir, "masked_keyframes"),
                maxQuotaBytes = 50L * 1024L * 1024L,
            )
            val createdCameraHub = AndroidCameraHub(
                // Read authoritative @Volatile topology & thermal state directly from MilocoEngine (zero leaked collector!)
                topologyProvider = { createdEngine.latestTopologySnapshot() },
                thermalStageProvider = { createdEngine.currentThermalStage() },
                perceptionPausedProvider = { createdEngine.isPerceptionPaused() },
                perceptionGenerationProvider = createdEngine::currentPerceptionGeneration,
                cameraShutterClosedProvider = { camId -> createdEngine.isCameraShutterClosed(camId) },
                onSignificantFrameEvent = { ev, generation -> createdEngine.ingestEvent(ev, generation) },
            )
            val createdMiotCameraHub = MiotMissCameraHub(
                engine = createdEngine,
                miotBridge = createdBridge,
                decoder = AndroidMediaCodecKeyframeDecoder(),
                keyframeCache = createdKeyframeCache,
            )
            val createdHybridCameraSource = object : com.miloco.core.domain.CameraSource {
                override val sourceName: String = "android-hybrid-miss-and-local-camera"
                override suspend fun captureSnapshot(cameraId: String): ByteArray? =
                    captureTimestampedSnapshot(cameraId)?.jpegBytes

                override suspend fun captureTimestampedSnapshot(
                    cameraId: String,
                    nowMs: Long,
                ): com.miloco.core.domain.TimestampedCameraFrame? {
                    if (!createdCameraHub.listRegisteredSnapshotUrls()[cameraId].isNullOrBlank()) {
                        createdCameraHub.captureTimestampedSnapshot(cameraId, nowMs)?.let { return it }
                    }
                    val spec = createdEngine.latestTopologySnapshot().cameras.firstOrNull { it.id == cameraId }
                    if (spec != null && createdMiotCameraHub.isMiotCameraSpec(spec)) {
                        createdMiotCameraHub.captureTimestampedSnapshot(cameraId, nowMs)?.let { return it }
                    }
                    return createdCameraHub.captureTimestampedSnapshot(cameraId, nowMs)
                }

                override suspend fun captureRoiSnapshot(cameraId: String, roiRect: List<Float>): ByteArray? {
                    if (!createdCameraHub.listRegisteredSnapshotUrls()[cameraId].isNullOrBlank()) {
                        createdCameraHub.captureRoiSnapshot(cameraId, roiRect)?.let { return it }
                    }
                    val spec = createdEngine.latestTopologySnapshot().cameras.firstOrNull { it.id == cameraId }
                    if (spec != null && createdMiotCameraHub.isMiotCameraSpec(spec)) {
                        createdMiotCameraHub.captureRoiSnapshot(cameraId, roiRect)?.let { return it }
                    }
                    return createdCameraHub.captureRoiSnapshot(cameraId, roiRect)
                }
            }
            val memberRefDir = File(appContext.filesDir, "member_refs").apply { mkdirs() }
            // Restore persisted LAN camera snapshot URLs so AI-setting restarts and reboots never drop camera feeds!
            val savedCamUrls = runCatching { openedStore.getKv<Map<String, String>>(KV_LAN_CAMERA_URLS) }.getOrNull().orEmpty()
            for ((camId, url) in savedCamUrls) {
                createdCameraHub.registerSnapshotUrl(camId, url)
            }
            createdEngine.registerSnapshotImportedListener {
                createdKeyframeCache.purgeAll()
                createdCameraHub.onSnapshotImported()
                createdMiotCameraHub.clearStreams()
                val restoredUrls = openedStore.getKv<Map<String, String>>(KV_LAN_CAMERA_URLS).orEmpty()
                for ((camId, url) in restoredUrls) {
                    createdCameraHub.registerSnapshotUrl(camId, url)
                }
                runtimeScope.launch(Dispatchers.IO) {
                    createdMiotCameraHub.syncStreamsWithTopology()
                }
            }
            // Stop LAN polling, MISS P2P worker, purge disk frames, and remove persisted LAN URL whenever a camera is removed!
            createdEngine.registerCameraRemovedListener { camId ->
                createdCameraHub.onCameraRemoved(camId)
                createdMiotCameraHub.onCameraRemoved(camId)
                createdKeyframeCache.purgeCamera(camId)
                runtimeScope.launch {
                    runCatching {
                        val existing = openedStore.getKv<Map<String, String>>(KV_LAN_CAMERA_URLS).orEmpty().toMutableMap()
                        if (existing.remove(camId) != null) {
                            openedStore.setKv(KV_LAN_CAMERA_URLS, existing)
                        }
                    }
                }
            }
            createdEngine.registerPerceptionPausedListener { paused ->
                if (paused) {
                    createdKeyframeCache.invalidateInFlightWrites()
                    createdCameraHub.clearFrames()
                    createdMiotCameraHub.clearStreams()
                }
                runtimeScope.launch(Dispatchers.IO) {
                    runCatching { createdMiotCameraHub.syncStreamsWithTopology() }
                }
            }

            val brainSource = savedBrainSource()
            val jevEnabled = savedJevGateEnabled()
            val cloudFallback = savedCloudFallbackToLocal()
            val spawnLocalWorker = needsLocalInferenceWorker(brainSource, jevEnabled, cloudFallback)
            val createdIsolatedClient: SupervisorIsolatedInferenceClient?
            val activeGateModel: com.miloco.core.domain.GateModel
            if (!spawnLocalWorker) {
                // Pure cloud with JEV gate off & local fallback off: zero `:inference` process spawn & zero RAM footprint!
                inferenceWorkerGeneration.incrementAndGet()
                unbindInferenceWorker()
                runCatching { appContext.stopService(Intent(appContext, InferenceWorkerService::class.java)) }
                createdIsolatedClient = null
                _hardwareProfileFlow.value = NativeHardwareProfile(
                    nativeLibraryLoaded = false,
                    engineLabel = "cloud-only-zero-local-ram",
                    activeAccelerator = "纯云端运行（已关闭本地 JEV 与端侧推理进程）",
                )
                activeGateModel = CalibratedHeuristicGateModel()
            } else {
                val modelsDir = File(appContext.filesDir, "models").apply { mkdirs() }
                val ipcSocketName = "miloco3_inf_${Process.myUid()}_${UUID.randomUUID().toString().replace("-", "").take(10)}"
                val ipcAuthToken = McpTokenRegistry.generateRandomToken("ipc_")
                fun buildWorkerIntent(): Intent = Intent(appContext, InferenceWorkerService::class.java).apply {
                    putExtra(InferenceWorkerService.EXTRA_SOCKET_NAME, ipcSocketName)
                    putExtra(InferenceWorkerService.EXTRA_IPC_AUTH_TOKEN, ipcAuthToken)
                    putExtra(InferenceWorkerService.EXTRA_MODELS_DIR, modelsDir.absolutePath)
                    putExtra(InferenceWorkerService.EXTRA_ACCEL_PREF, _acceleratorPreferenceFlow.value.name)
                    effectiveWorkerPackId(brainSource, jevEnabled, _selectedLocalPackIdFlow.value, _selectedSystem1PackIdFlow.value)?.let {
                        putExtra(InferenceWorkerService.EXTRA_PREFERRED_PACK_ID, it)
                    }
                }
                val activeWorkerGen = inferenceWorkerGeneration.incrementAndGet()
                val initWorkerIntent = buildWorkerIntent()
                bindInferenceWorkerImportant(initWorkerIntent)
                runCatching { appContext.startService(initWorkerIntent) }

                val client = SupervisorIsolatedInferenceClient(
                    ipcAuthToken = ipcAuthToken,
                    connectEndpoint = {
                        val sock = LocalSocket()
                        sock.connect(LocalSocketAddress(ipcSocketName, LocalSocketAddress.Namespace.ABSTRACT))
                        // Generous 120s IPC timeout for multi-GB GGUF loads & long 128K cold prefills; coroutine cancellation closes socket immediately.
                        sock.soTimeout = 120_000
                        object : IpcStreamEndpoint {
                            override val input: InputStream get() = sock.inputStream
                            override val output: OutputStream get() = sock.outputStream
                            override fun close() = runCatching { sock.close() }.getOrDefault(Unit)
                        }
                    },
                    onRespawnWorker = {
                        if (inferenceWorkerGeneration.get() != activeWorkerGen) return@SupervisorIsolatedInferenceClient
                        val respawnIntent = buildWorkerIntent()
                        unbindInferenceWorker()
                        bindInferenceWorkerImportant(respawnIntent)
                        runCatching { appContext.startService(respawnIntent) }
                        delay(350L)
                    },
                    unconfiguredChatFallback = if (_demoSandboxEnabledFlow.value) {
                        ScriptedButlerBackend()
                    } else {
                        com.miloco.core.harness.HonestUnconfiguredBackend()
                    },
                    thermalStageProvider = { createdEngine.currentThermalStage() },
                )
                createdIsolatedClient = client
                // Honor the independent JEV gate toggle: when disabled, use zero-NPU heuristic gate!
                activeGateModel = if (jevEnabled) client else CalibratedHeuristicGateModel()
                // Warm up isolated `:inference` worker IPC & load verified models with saved accelerator + pack selection
                runtimeScope.launch {
                    val pref = savedAcceleratorPreference()
                    val packId = effectiveWorkerPackId(brainSource, jevEnabled, savedLocalPackId(), savedSystem1PackId())
                    val resp = runCatching { client.reloadWorkerModels(pref, packId) }.getOrNull()
                        ?: runCatching { client.pingWorker() }.getOrNull()
                    resp?.hardwareProfile?.let { _hardwareProfileFlow.value = it }
                    _verifiedModelPacksFlow.value = modelPackManager().listVerifiedPacks()
                }
            }

            val (llmBackend, visionDescriber, createdAsr) = buildConfiguredBackend(
                brainSource = brainSource,
                selectedCloudModel = savedCloudModel(),
                cloudFallbackToLocal = cloudFallback,
                localOfflineFallback = createdIsolatedClient,
                egressPolicyProvider = { createdEngine.currentEgressPolicy() },
            )
            val dreamingCloudBackend = if (llmBackend.prefersLocalInference) {
                buildOptionalCloudDreamingBackend(
                    selectedCloudModel = savedCloudModel(),
                    egressPolicyProvider = { createdEngine.currentEgressPolicy() },
                )
            } else {
                null
            }
            val createdFastQaRouter = if (jevEnabled && createdIsolatedClient != null) {
                FastQaDecisionRouter(
                    IsolatedFastQaExecutor(
                        client = createdIsolatedClient,
                        thermalStageProvider = { createdEngine.currentThermalStage() },
                    ),
                )
            } else {
                null
            }
            val localVisionHelperRouter = createdFastQaRouter ?: createdIsolatedClient?.let { client ->
                FastQaDecisionRouter(
                    IsolatedFastQaExecutor(
                        client = client,
                        thermalStageProvider = { createdEngine.currentThermalStage() },
                    ),
                )
            }
            val createdRiskRouter = com.miloco.core.harness.RiskRouter(
                store = createdEngine.store,
                verifierBackendProvider = { (llmBackend as? ResilientLlmRouter) },
                channels = listOf(
                    buildAndroidHostSirenChannel(),
                    buildMiotSpeakerAlertChannel(createdEngine),
                ),
            )
            val createdHarness = ButlerHarness(
                engine = createdEngine,
                llmBackend = llmBackend,
                volatileAudioCache = VolatileSessionAudioCache(onPurge = ::stopSessionAudioPlayback),
                riskRouter = createdRiskRouter,
                visionDescriber = visionDescriber,
                cameraSource = createdHybridCameraSource,
                frameBytesLookup = { ref ->
                    createdCameraHub.pipeline.ringBuffer.findFrameBytesByRef(ref)
                        ?: createdKeyframeCache.readKeyframe(ref.cameraId, ref.frameId)
                },
                keyframeDiskCache = createdKeyframeCache,
                speakerAskHandler = { roomId, prompt ->
                    // Pre-mute during MIoT RPC so speaker playback starting before HTTP return cannot leak into room mic;
                    // release the pre-mute immediately if no speaker actually spoke so the room mic is never deafened.
                    val wasMutedBefore = hostAcousticGate.echoGuard.isMutedByTts(roomId = roomId)
                    hostAcousticGate.echoGuard.recordSpeakerPlayback(prompt, roomId = roomId, openFollowUpWindow = false)
                    val res = createdEngine.speakViaRoomSpeakerDetailed(roomId = roomId, text = prompt, strictRoomMatch = false)
                    if (res.spoken) {
                        if (!wasMutedBefore && res.actualRoomId != null && res.actualRoomId != roomId) {
                            hostAcousticGate.echoGuard.clearMute(roomId)
                        }
                        hostAcousticGate.echoGuard.recordSpeakerPlayback(prompt, roomId = res.actualRoomId ?: roomId, openFollowUpWindow = true)
                        ""
                    } else {
                        if (!wasMutedBefore) hostAcousticGate.echoGuard.clearMute(roomId)
                        null
                    }
                },
                voiceReplySpeakerHandler = { roomId, text ->
                    val wasMutedBefore = hostAcousticGate.echoGuard.isMutedByTts(roomId = roomId)
                    hostAcousticGate.echoGuard.recordSpeakerPlayback(text, roomId = roomId, openFollowUpWindow = false)
                    val res = createdEngine.speakViaRoomSpeakerDetailed(roomId = roomId, text = text, strictRoomMatch = true)
                    if (res.spoken) {
                        hostAcousticGate.echoGuard.recordSpeakerPlayback(text, roomId = res.actualRoomId ?: roomId, openFollowUpWindow = true)
                    } else if (!wasMutedBefore) {
                        hostAcousticGate.echoGuard.clearMute(roomId)
                    }
                    res
                },
                memberPhotoLookup = { memberId ->
                    val f = File(memberRefDir, "$memberId.jpg")
                    if (f.isFile) runCatching { f.readBytes() }.getOrNull() else null
                },
                homeScopeIdProvider = {
                    createdBridge.status().selectedXiaomiHomeId?.trim()?.takeIf { it.isNotEmpty() }
                },
                defaultReasoningEffortProvider = { _reasoningEffortFlow.value },
                hasActiveClientsProvider = { _inForegroundFlow.value },
                fastQaRouter = createdFastQaRouter,
                localVisionDescriber = localVisionHelperRouter?.let { r ->
                    { jpg, label, q -> r.describeLocalImage(jpegBytes = jpg, cameraLabel = label, userQuestion = q) }
                },
                echoGuardProvider = { hostAcousticGate.echoGuard },
                dreamingCloudBackend = dreamingCloudBackend,
            )
            butlerProgressForwardJob?.cancel()
            butlerProgressForwardJob = runtimeScope.launch {
                createdHarness.liveProgressFlow.collect { prog ->
                    _butlerProgressFlow.value = prog
                }
            }

            val earModeEnabled = _earFirstModeFlow.value
            val earVoiceEpisodesByEntryId = java.util.concurrent.ConcurrentHashMap<String, com.miloco.core.domain.EpisodeRecord>()
            val earBackfilledTranscripts = java.util.concurrent.ConcurrentHashMap<String, String>()
            val createdEarAgent: EarAgent? = if (earModeEnabled) {
                val earStore = EarMemoryStore(openedStore)
                val earExecutor = createdIsolatedClient?.let { IsolatedEarFastQaExecutor(it) }
                val staleRefreshInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
                val earContextProvider = EarHomeContextProvider(
                    engine = createdEngine,
                    weatherService = createdHarness.weatherService,
                    onStaleDevicesHint = {
                        if (staleRefreshInFlight.compareAndSet(false, true)) {
                            runtimeScope.launch(Dispatchers.IO) {
                                try {
                                    createdBridge.syncActiveDriverLive()
                                } finally {
                                    staleRefreshInFlight.set(false)
                                }
                            }
                        }
                    },
                )
                EarAgent(
                    memoryStore = earStore,
                    gate = EarGate(earExecutor),
                    chatBackendProvider = { llmBackend },
                    localAudioBackendProvider = { createdIsolatedClient ?: llmBackend },
                    // When brainSource is local-first (or zeroEgress), run Dreaming straight on local HTP0 (~2.5s)
                    // instead of waiting on an unreachable cloud gateway timeout!
                    dreamingCloudBackendProvider = {
                        if (brainSource == ButlerBrainSource.LOCAL_GGUF || createdEngine.currentEgressPolicy().zeroEgress) {
                            null
                        } else {
                            dreamingCloudBackend
                        }
                    },
                    roomNameResolver = { rId ->
                        createdEngine.worldSummary().topology.roomName(rId).ifBlank {
                            if (rId == "living_room") "客厅" else if (rId == "study" || rId == "room_default") "书房" else rId
                        }
                    },
                    onReplyReady = { rId, replyText, fromAmbientAudio ->
                        if (fromAmbientAudio) {
                            speakOnPhoneTts(rId, replyText)
                        }
                    },
                    onDemandContextProvider = { needs, rId, uText, ts ->
                        earContextProvider.resolve(needs, rId, uText, ts)
                    },
                    onWorkingTranscriptBackfilled = { entry ->
                        val existingEp = earVoiceEpisodesByEntryId.remove(entry.id)
                        if (existingEp != null) {
                            runCatching {
                                createdEngine.store.saveEpisode(existingEp.copy(userPrompt = entry.text))
                            }
                        } else {
                            if (earBackfilledTranscripts.size > 32) {
                                earBackfilledTranscripts.keys.firstOrNull()?.let { earBackfilledTranscripts.remove(it) }
                            }
                            earBackfilledTranscripts[entry.id] = entry.text
                        }
                        _earUpdateSeqFlow.value = _earUpdateSeqFlow.value + 1L
                    },
                )
            } else {
                null
            }

            // Start supervisor only in legacy full-harness mode; in ear-first mode we run the lean EarAgent
            // background maintenance without legacy camera polling or periodic device wakes.
            val sched: Job? = if (!earModeEnabled) {
                createdHarness.launchHarnessSupervisor(runtimeScope, gateModel = activeGateModel)
            } else {
                null
            }
            // Always restore cached Mi Home device/sensor topology (<10ms local SQLite read) so
            // Decisions on-demand `DEVICES` queries return real indoor temperatures immediately.
            runCatching { createdBridge.restorePersistedConnection(deferNetworkSync = true) }
                .onFailure { Log.w(TAG, "Deferred real-driver cache restore on boot: ${it.message}") }
            val cachedBridgeStatus = runCatching { createdBridge.status() }.getOrNull()
            if (cachedBridgeStatus != null) {
                val hasReal = cachedBridgeStatus.activeDriverKind != com.miloco.core.server.ActiveDriverKind.MOCK
                val homeLabel = cachedBridgeStatus.availableXiaomiHomes
                    .firstOrNull { it.homeId == cachedBridgeStatus.selectedXiaomiHomeId }?.homeName
                updateCachedBootHints(hasReal, homeLabel)
            }

            val persistedMcpToken = openedStore.getKv<String>("mcp_admin_token")
                ?: McpTokenRegistry.generateRandomToken("mlc_admin_").also {
                    openedStore.setKv("mcp_admin_token", it)
                }
            val tokenRegistry = McpTokenRegistry(mapOf(persistedMcpToken to MemberRole.ADMIN))
            val createdSecurity = HostSecurityManager(
                store = openedStore,
                secretSealer = AndroidKeystoreCrypto::sealString,
                secretUnsealer = AndroidKeystoreCrypto::unsealString,
            )
            val tlsMaterial = createdSecurity.ensureInitialized()

            val isDebuggable = (appContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
            val debugTokenFile = File(appContext.filesDir, ".debug_loopback_token")
            if (isDebuggable) {
                runCatching {
                    debugTokenFile.writeText(createdSecurity.localHostAdminBearerToken, Charsets.UTF_8)
                    debugTokenFile.setReadable(false, false)
                    debugTokenFile.setReadable(true, true)
                    debugTokenFile.setWritable(false, false)
                    debugTokenFile.setWritable(true, true)
                }
            } else {
                runCatching { if (debugTokenFile.exists()) debugTokenFile.delete() }
            }

            val server = MilocoHttpServer(
                milocoEngine = createdEngine,
                butlerHarness = createdHarness,
                miotBridge = createdBridge,
                mcpTokenRegistry = tokenRegistry,
                securityManager = createdSecurity,
                frameBytesLookup = { camId, frameId ->
                    createdCameraHub.pipeline.ringBuffer.findFrameBytes(camId, frameId)
                        ?: createdKeyframeCache.readKeyframe(camId, frameId)
                },
                frameEvictedCheck = { camId, frameId ->
                    createdKeyframeCache.wasEvictedByQuota(camId, frameId)
                },
                cameraLiveStatusProvider = { createdMiotCameraHub.listCameraStatuses() },
                cameraAccessUpdater = { camId, enabled, audio ->
                    createdMiotCameraHub.updateCameraAccess(camId, enabled, audio)
                },
                cameraLiveSnapshotProvider = { camId -> createdHybridCameraSource.captureSnapshot(camId) },
                memberPhotoReader = { memberId ->
                    val f = File(memberRefDir, "$memberId.jpg")
                    if (f.isFile) runCatching { f.readBytes() }.getOrNull() else null
                },
                memberPhotoWriter = { memberId, bytes ->
                    val decoded = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        ?: error("无法解码参考人像，请上传有效的 JPG/PNG/WebP 图片")
                    val scaled = try {
                        val maxSide = maxOf(decoded.width, decoded.height)
                        val target = if (maxSide > 384) {
                            val scale = 384.0 / maxSide.toDouble()
                            android.graphics.Bitmap.createScaledBitmap(
                                decoded,
                                maxOf(1, (decoded.width * scale).toInt()),
                                maxOf(1, (decoded.height * scale).toInt()),
                                true,
                            )
                        } else {
                            decoded
                        }
                        try {
                            val baos = java.io.ByteArrayOutputStream()
                            target.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, baos)
                            baos.toByteArray()
                        } finally {
                            if (target !== decoded) target.recycle()
                        }
                    } finally {
                        decoded.recycle()
                    }
                    File(memberRefDir, "$memberId.jpg").writeBytes(scaled)
                    "ref_${memberId}_${System.currentTimeMillis()}"
                },
                memberPhotoDeleter = { memberId ->
                    val f = File(memberRefDir, "$memberId.jpg")
                    if (f.isFile) f.delete() else false
                },
                speakerTestHandler = { roomId, deviceId, text ->
                    val res = createdEngine.speakViaRoomSpeakerDetailed(roomId = roomId, text = text, deviceId = deviceId)
                    if (res.spoken) {
                        hostAcousticGate.echoGuard.recordSpeakerPlayback(text, roomId = res.actualRoomId ?: roomId, openFollowUpWindow = false)
                    }
                    res
                },
                onTlsIdentityReloadRequested = {
                    runtimeScope.launch {
                        stopHostEngine()
                        ensureHostEngineStarted()
                    }
                },
                sharedAcousticGate = hostAcousticGate,
                ambientAudioSegmentHandler = { rId, srcId, seg ->
                    if (createdEarAgent != null) {
                        enqueueEarAudioSegment(rId, seg)
                    } else {
                        createdMiotCameraHub.notifyRoomVoiceActivity(rId, seg.capturedAtMs)
                        createdEngine.ingestAmbientAudioSegment(roomId = rId, sourceId = srcId, segment = seg)
                    }
                },
                enableDebugAudio = isDebuggable,
                earAgent = createdEarAgent,
                earBackgroundScope = runtimeScope,
                host = "127.0.0.1",
                port = 1830,
                enableLanTls = true,
                tlsHost = "0.0.0.0",
                tlsPort = 18443,
                requireApiBearerAuth = true,
            )
            try {
                server.start(wait = false)
            } catch (t: Throwable) {
                sched?.cancel()
                runCatching { server.stop() }
                throw t
            }

            val ov = createdEngine.overview()
            val world = createdEngine.worldSummary()
            val myCertFp = tlsMaterial.certFp
            nsdCoordinator?.startHostAdvertising(
                homeId = world.topology.homeId,
                homeEpoch = ov.homeEpoch,
                hostInstanceId = ov.hostInstanceId,
                certFp = myCertFp,
                tlsPort = 18443,
                onPeerObserved = { peer ->
                    runtimeScope.launch {
                        verifyAndDemoteIfPeerOwnsPinnedHome(
                            engine = createdEngine,
                            peer = peer,
                            expectedCertFp = myCertFp,
                        )
                    }
                },
            )

            // One-time v4 privacy migration (parity with desktop MilocoServerMain): reset legacy v3 auto-discovered
            // `cam_miot_*` cameras (`enabled=true && audioMuted=true`) to explicit opt-in (`enabled=false`) before
            // starting Android MISS+CS2 streams so upgraded databases never auto-stream unapproved rooms.
            if (runCatching { openedStore.getKv<Boolean>("v4_camera_optin_migrated") }.getOrNull() != true) {
                for (cam in createdEngine.worldSummary().topology.cameras) {
                    if (cam.id.startsWith("cam_miot_") && cam.enabled && cam.audioMuted) {
                        runCatching { createdEngine.upsertCameraSpec(cam.copy(enabled = false)) }
                    }
                }
                runCatching { openedStore.setKv("v4_camera_optin_migrated", true) }
            }

            val netCamJob: Job? = if (!earModeEnabled) {
                createdCameraHub.launchNetworkCameraSampler(runtimeScope)
            } else {
                null
            }
            val missSyncJob: Job? = if (!earModeEnabled) {
                runtimeScope.launch(Dispatchers.IO) {
                    runCatching { createdMiotCameraHub.syncStreamsWithTopology() }
                    while (true) {
                        delay(15_000L)
                        runCatching { createdMiotCameraHub.syncStreamsWithTopology() }
                    }
                }
            } else {
                null
            }
            val newEarChannel: Channel<Pair<String, AcousticSegment>>? = if (createdEarAgent != null) {
                Channel(capacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
            } else {
                null
            }
            val newEarMaintJob: Job? = createdEarAgent?.launchBackgroundMaintenance(runtimeScope)
            val newEarDispatchJob: Job? = if (createdEarAgent != null && newEarChannel != null) {
                runtimeScope.launch(Dispatchers.Default) {
                    for ((rId, seg) in newEarChannel) {
                        if (createdEngine.isPerceptionPaused()) continue
                        val res = runCatching {
                            createdEarAgent.processAmbientAudio(
                                roomId = rId,
                                pcm16k = seg.pcm16LeBytes,
                                nowMs = seg.capturedAtMs,
                                backgroundScope = runtimeScope,
                            )
                        }.onFailure {
                            Log.w(TAG, "EarAgent ambient audio processing failed: ${it.message}")
                        }.getOrNull() ?: continue
                        val accel = _hardwareProfileFlow.value?.activeAccelerator.orEmpty()
                        val recent = runCatching {
                            createdEarAgent.memoryStore.recentGateDecisions(24).map {
                                EarServerAdapter.toDecisionTrace(it, accel)
                            }
                        }.getOrDefault(emptyList())
                        _recentEarTracesFlow.value = recent
                        if (res.route == EarRoute.REPLY && res.replyText.isNotBlank()) {
                            val earlyTranscript = res.userWorkingEntryId?.let { earBackfilledTranscripts.remove(it) }
                            val ep = EarServerAdapter.toEpisodeRecord(
                                result = res,
                                userPrompt = earlyTranscript ?: "（现场语音 ${"%.1f".format(seg.durationMs / 1000.0)}s）",
                                nowMs = seg.capturedAtMs,
                                accelerator = accel,
                            )
                            if (earlyTranscript == null) {
                                res.userWorkingEntryId?.let { uId ->
                                    if (earVoiceEpisodesByEntryId.size > 32) {
                                        earVoiceEpisodesByEntryId.keys.firstOrNull()?.let { earVoiceEpisodesByEntryId.remove(it) }
                                    }
                                    earVoiceEpisodesByEntryId[uId] = ep
                                }
                            }
                            runCatching { createdEngine.store.saveEpisode(ep) }
                        }
                        _earUpdateSeqFlow.value = _earUpdateSeqFlow.value + 1L
                    }
                }
            } else {
                null
            }
            store = openedStore
            engine = createdEngine
            harness = createdHarness
            earAgent = createdEarAgent
            earAudioChannel = newEarChannel
            earMaintenanceJob = newEarMaintJob
            earAudioDispatchJob = newEarDispatchJob
            miotBridge = createdBridge
            securityManager = createdSecurity
            cameraHub = createdCameraHub
            miotCameraHub = createdMiotCameraHub
            hybridCameraSource = createdHybridCameraSource
            keyframeDiskCache = createdKeyframeCache
            speechTranscriber = createdAsr
            isolatedInferenceClient = createdIsolatedClient
            httpServer = server
            networkCameraSamplerJob = netCamJob
            miotCameraSyncJob = missSyncJob
            schedulerJob = sched
            _startupErrorFlow.value = null
            _mcpAdminTokenFlow.value = persistedMcpToken
            _engineFlow.value = createdEngine
            _harnessFlow.value = createdHarness
            _earAgentFlow.value = createdEarAgent
            _miotBridgeFlow.value = createdBridge
            _securityManagerFlow.value = createdSecurity
            _cameraHubFlow.value = createdCameraHub
            // Ensure persisted host mic room still exists; if no explicit room was saved yet and current room has no
            // online speaker, default cleanly to a room that has an online speaker so replies actually play!
            val prefsForMic = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val savedRoom = prefsForMic.getString(KEY_HOST_MIC_ROOM_ID, null)?.trim()?.takeIf { it.isNotEmpty() }
            val knownRoomIds = world.topology.rooms.map { it.id }.toSet()
            val curMicRoom = _hostMicRoomIdFlow.value
            val effectiveStartRoom = if (savedRoom == null || curMicRoom !in knownRoomIds) {
                val onlineSpeakerRoom = world.rooms.firstOrNull { room ->
                    room.devices.any { it.category == com.miloco.core.domain.DeviceCategory.SPEAKER && it.online }
                }?.roomId
                onlineSpeakerRoom ?: world.topology.rooms.firstOrNull()?.id ?: curMicRoom
            } else {
                curMicRoom
            }
            _hostMicRoomIdFlow.value = effectiveStartRoom
            _hostMicStatusFlow.value = _hostMicStatusFlow.value.copy(roomId = effectiveStartRoom)
            cachedHostMicRoomLabel = world.topology.roomName(effectiveStartRoom).ifBlank { effectiveStartRoom }
            // Re-attach host ambient microphone loop to the fresh engine/cameraHub using persisted room binding!
            if (_hostMicEnabledFlow.value) {
                setHostMicEnabled(true, _hostMicRoomIdFlow.value)
            }
            // Immediately emit locally cached weather (<1ms) so cold start renders weather with zero wait!
            _weatherFlow.value = runCatching {
                openedStore.getKv<HouseholdWeatherSnapshot>(WeatherService.KV_HOUSEHOLD_WEATHER)
            }.getOrNull()

            // Phase-2 silent background read-only sync: refreshes Mi Home sensor readings & weather once on boot
            // (in ear-first mode, strictly skips camera stream syncing so zero cameras ever spin up).
            bootLiveSyncJob?.cancel()
            bootLiveSyncJob = runtimeScope.launch(Dispatchers.IO) {
                val st = runCatching { createdBridge.status() }.getOrNull()
                if (st != null && st.activeDriverKind != com.miloco.core.server.ActiveDriverKind.MOCK) {
                    _bootSyncingCloudFlow.value = true
                    try {
                        createdBridge.syncActiveDriverLive()
                        if (!earModeEnabled) {
                            runCatching { createdMiotCameraHub.syncStreamsWithTopology() }
                        }
                        val updatedSt = runCatching { createdBridge.status() }.getOrNull()
                        if (updatedSt != null) {
                            val homeLabel = updatedSt.availableXiaomiHomes
                                .firstOrNull { it.homeId == updatedSt.selectedXiaomiHomeId }?.homeName
                            updateCachedBootHints(
                                hasRealAccount = updatedSt.activeDriverKind != com.miloco.core.server.ActiveDriverKind.MOCK,
                                homeName = homeLabel,
                            )
                        }
                    } finally {
                        _bootSyncingCloudFlow.value = false
                    }
                }
                // Opportunistic weather refresh if location is configured & cache is older than 30 min
                runCatching { refreshHomeWeather(forceRefresh = false) }
            }
            createdEngine
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start Home Host engine or Ktor Netty server", t)
            _startupErrorFlow.value = t.message ?: t::class.simpleName ?: "主机服务启动失败"
            runCatching { openedStore.close() }
            throw t
        }
        }
    }

    /**
     * Prevents unauthenticated LAN mDNS spoofing DoS: requires the peer to prove possession of the home's
     * pinned `PKCS12` TLS private key (`expectedCertFp`) over an actual TLS handshake on `/api/health`
     * before stepping down to `STANDBY_CONFLICT`!
     */
    private suspend fun verifyAndDemoteIfPeerOwnsPinnedHome(
        engine: MilocoEngine,
        peer: DiscoveredLanHost,
        expectedCertFp: String,
    ) {
        val localOv = engine.overview()
        val localHomeId = engine.worldSummary().topology.homeId
        if (peer.homeId != localHomeId || peer.hostInstanceId == localOv.hostInstanceId) return
        if (!peer.certFp.equals(expectedCertFp, ignoreCase = true)) return
        val potentiallyNewer = peer.homeEpoch > localOv.homeEpoch ||
            (peer.homeEpoch == localOv.homeEpoch && peer.hostInstanceId > localOv.hostInstanceId)
        if (!potentiallyNewer) return

        val verifiedHealth = withContext(Dispatchers.IO) {
            runCatching {
                val pinned = HostSecurityManager.buildPinnedOkHttpClient(
                    expectedCertFpHex = expectedCertFp,
                    connectTimeoutSecs = 2,
                    readTimeoutSecs = 3,
                )
                val req = Request.Builder().url("${peer.httpsBaseUrl}/api/health").get().build()
                pinned.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) null else resp.body?.string()
                }
            }.getOrNull()
        } ?: return

        val obj = runCatching { MilocoStore.json.parseToJsonElement(verifiedHealth).jsonObject }.getOrNull() ?: return
        val verifiedHomeId = obj["homeId"]?.jsonPrimitive?.content ?: return
        val verifiedEpoch = obj["homeEpoch"]?.jsonPrimitive?.longOrNull ?: return
        val verifiedInstanceId = obj["hostInstanceId"]?.jsonPrimitive?.content ?: return

        engine.demoteOnPeerEpochConflict(
            peerHomeId = verifiedHomeId,
            peerEpoch = verifiedEpoch,
            peerInstanceId = verifiedInstanceId,
        )
    }

    private fun buildOptionalCloudDreamingBackend(
        selectedCloudModel: String,
        egressPolicyProvider: () -> EgressPolicy,
    ): InferenceBackend? {
        val unsealedKey = unsealActiveGatewayKey()
        val savedUrl = savedGatewayUrl()
        val primary = selectedCloudModel.trim().ifEmpty { CuratedCloudModelCatalog.DEFAULT_MODEL_ID }
        val fallbacks = listOf("mimo-v2.6-pro", "mimo-v2.6-flash", "deepseek-v4.1-flash", "gpt-6.1-terra")
            .filter { it != primary }
        val cfg = if (!unsealedKey.isNullOrEmpty()) {
            LlmGatewayConfig(
                baseUrl = LlmGatewayConfig.normalizeOpenAiV1Url(savedUrl),
                apiKey = unsealedKey,
                primaryModel = primary,
                fallbackModels = fallbacks,
                defaultReasoningEffort = "high",
            )
        } else {
            LlmGatewayConfig.fromEnvOrDotenv()?.copy(primaryModel = primary, fallbackModels = fallbacks)
        } ?: return null
        return ResilientLlmRouter(
            config = cfg,
            localFallbackBackend = null,
            liveEgressPolicyProvider = egressPolicyProvider,
        )
    }

    private fun buildConfiguredBackend(
        brainSource: ButlerBrainSource,
        selectedCloudModel: String,
        cloudFallbackToLocal: Boolean,
        localOfflineFallback: InferenceBackend?,
        egressPolicyProvider: () -> EgressPolicy,
    ): Triple<InferenceBackend, GatewayVisionDescriber?, SpeechTranscriber?> {
        if (brainSource == ButlerBrainSource.LOCAL_GGUF && localOfflineFallback != null) {
            _llmHealthFlow.value = LlmHealthStatus(state = LlmHealthState.HEALTHY, model = "local", updatedAtMs = System.currentTimeMillis())
            return Triple(localOfflineFallback, null, null)
        }
        val unsealedKey = unsealActiveGatewayKey()
        val savedUrl = savedGatewayUrl()
        val primary = selectedCloudModel.trim().ifEmpty { CuratedCloudModelCatalog.DEFAULT_MODEL_ID }
        val fallbacks = listOf("mimo-v2.6-pro", "mimo-v2.6-flash", "deepseek-v4.1-flash", "gpt-6.1-terra")
            .filter { it != primary }
        val cfg = if (!unsealedKey.isNullOrEmpty()) {
            LlmGatewayConfig(
                baseUrl = LlmGatewayConfig.normalizeOpenAiV1Url(savedUrl),
                apiKey = unsealedKey,
                primaryModel = primary,
                fallbackModels = fallbacks,
                defaultReasoningEffort = "high",
            )
        } else {
            LlmGatewayConfig.fromEnvOrDotenv()?.copy(primaryModel = primary, fallbackModels = fallbacks)
        }
        return if (cfg != null) {
            val routerFallback = if (cloudFallbackToLocal) localOfflineFallback else null
            Triple(
                ResilientLlmRouter(
                    config = cfg,
                    localFallbackBackend = routerFallback,
                    onHealthChanged = { status -> _llmHealthFlow.value = status },
                    liveEgressPolicyProvider = egressPolicyProvider,
                ),
                GatewayVisionDescriber(cfg, liveEgressPolicyProvider = egressPolicyProvider),
                GatewaySpeechTranscriber(cfg, egressPolicyProvider),
            )
        } else {
            // Respect the explicit `cloudFallbackToLocal` toggle even when cloud gateway key is not configured yet!
            val fallbackBackend = if (cloudFallbackToLocal) localOfflineFallback else null
            val defaultUnconfigured = if (_demoSandboxEnabledFlow.value) {
                ScriptedButlerBackend()
            } else {
                com.miloco.core.harness.HonestUnconfiguredBackend()
            }
            Triple(fallbackBackend ?: defaultUnconfigured, null, null)
        }
    }

    private fun buildMiotSpeakerAlertChannel(activeEngine: MilocoEngine): NotificationChannel = object : NotificationChannel {
        override val channelName: String = "lan_miot_speaker_siren"
        // Currently routes through Mi Home Cloud TTS (until official Fork plugs local LAN MIPS hub speaker)
        override val worksOfflineLan: Boolean = false

        override suspend fun deliverAlert(severity: String, title: String, body: String) {
            val speech = buildString {
                if (severity.contains("EMERGENCY", ignoreCase = true) || severity.contains("CRITICAL", ignoreCase = true)) {
                    append("紧急警报！")
                }
                append(title.trim())
                if (body.isNotBlank()) {
                    append("，")
                    append(body.trim())
                }
            }.take(90)
            val res = activeEngine.speakViaRoomSpeakerDetailed(roomId = null, text = speech, strictRoomMatch = false)
            if (!res.spoken) {
                error("当前无在线可播报音箱或云端暂不可达，音箱播报未送达")
            }
            hostAcousticGate.echoGuard.recordSpeakerPlayback(speech, roomId = res.actualRoomId, openFollowUpWindow = false)
        }
    }

    private fun buildAndroidHostSirenChannel(): NotificationChannel = object : NotificationChannel {
        override val channelName: String = "local_host_siren_red_flash"
        override val worksOfflineLan: Boolean = true

        override suspend fun deliverAlert(severity: String, title: String, body: String) {
            val isEmergency = severity.contains("EMERGENCY", ignoreCase = true) ||
                severity.contains("CRITICAL", ignoreCase = true) ||
                severity.contains("ALARM", ignoreCase = true)
            val mgr = appContext.getSystemService(NotificationManager::class.java)
                ?: error("Android NotificationManager 不可用，无法送达本机提醒")
            val chId = if (isEmergency) "miloco_emergency_siren" else "miloco_butler_important"
            val chName = if (isEmergency) "Miloco 紧急安防声光警报" else "Miloco 家庭管家重要提醒"
            mgr.createNotificationChannel(
                AndroidNotificationChannel(chId, chName, NotificationManager.IMPORTANCE_HIGH),
            )
            val prefix = if (isEmergency) "【紧急警报】" else "【管家提醒】"
            val notif = Notification.Builder(appContext, chId)
                .setSmallIcon(if (isEmergency) android.R.drawable.ic_dialog_alert else android.R.drawable.ic_dialog_info)
                .setContentTitle("$prefix$title")
                .setContentText(body)
                .setAutoCancel(true)
                .build()
            mgr.notify((System.currentTimeMillis() % 100_000).toInt() + 5000, notif)
            if (isEmergency) {
                runCatching {
                    val tone = ToneGenerator(AudioManager.STREAM_ALARM, 100)
                    tone.startTone(ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK, 1_500)
                }
            }
        }
    }

    suspend fun stopHostEngine() = withContext(Dispatchers.IO) {
        runtimeMutex.withLock {
        _harnessFlow.value = null
        _earAgentFlow.value = null
        _recentEarTracesFlow.value = emptyList()
        stopSessionAudioPlayback()
        runCatching { localTts?.stop() }
        activeLocalTtsMute.getAndSet(null)?.finishWithTail(tailMs = 0L)
        earMaintenanceJob?.cancel()
        earMaintenanceJob = null
        earAudioDispatchJob?.cancel()
        earAudioDispatchJob = null
        earAudioChannel?.close()
        earAudioChannel = null
        earAgent?.memoryStore?.purgeVolatileAudio()
        earAgent = null
        harness?.audioCache?.bumpGenerationAndPurgeAll()
        nsdCoordinator?.stopHostAdvertising()
        bootLiveSyncJob?.cancel()
        bootLiveSyncJob = null
        _bootSyncingCloudFlow.value = false
        hostMicLoopJob?.cancel()
        hostMicLoopJob = null
        hostAcousticGate.reset()
        networkCameraSamplerJob?.cancel()
        networkCameraSamplerJob = null
        miotCameraSyncJob?.cancel()
        miotCameraSyncJob = null
        schedulerJob?.cancel()
        schedulerJob = null
        butlerProgressForwardJob?.cancel()
        butlerProgressForwardJob = null
        _butlerProgressFlow.value = null
        runCatching { httpServer?.stop() }
        httpServer = null
        inferenceWorkerGeneration.incrementAndGet()
        unbindInferenceWorker()
        runCatching { appContext.stopService(Intent(appContext, InferenceWorkerService::class.java)) }
        isolatedInferenceClient = null
        speechTranscriber = null
        harness = null
        runCatching { miotBridge?.close() }
        miotBridge = null
        _miotBridgeFlow.value = null
        securityManager = null
        _securityManagerFlow.value = null
        runCatching { miotCameraHub?.close() }
        miotCameraHub = null
        hybridCameraSource = null
        runCatching { cameraHub?.close() }
        cameraHub = null
        _cameraHubFlow.value = null
        keyframeDiskCache = null
        engine = null
        _engineFlow.value = null
        _mcpAdminTokenFlow.value = null
        _startupErrorFlow.value = null
        runCatching { store?.close() }
        store = null
        }
    }
}
