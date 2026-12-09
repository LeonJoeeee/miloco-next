package com.miloco.app

import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color as AndroidColor
import android.os.Bundle
import android.view.WindowManager
import androidx.core.view.WindowCompat
import androidx.activity.compose.setContent
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.window.layout.WindowMetricsCalculator
import com.miloco.app.service.HostForegroundService
import com.miloco.app.ui.AppThemeMode
import com.miloco.app.ui.MilocoAppRoot
import com.miloco.core.server.HostSecurityManager
import com.miloco.core.server.MilocoPinnedCompanionClient
import java.util.Base64
import kotlin.math.min

class MainActivity : FragmentActivity() {
    private var isTabletHardware: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isTabletHardware = applyPhysicalDeviceOrientationPolicy()
        HostRuntime.onDeepLinkPairUriReceived(intent?.dataString)

        setContent {
            val role by HostRuntime.roleFlow.collectAsState()
            val inForeground by HostRuntime.inForegroundFlow.collectAsState()
            val deepLinkPairUri by HostRuntime.pendingDeepLinkPairUriFlow.collectAsState()
            val engine by HostRuntime.engineFlow.collectAsState()
            val harness by HostRuntime.harnessFlow.collectAsState()
            val miotBridge by HostRuntime.miotBridgeFlow.collectAsState()
            val securityManager by HostRuntime.securityManagerFlow.collectAsState()
            val cameraHub by HostRuntime.cameraHubFlow.collectAsState()
            val discoveredHosts by HostRuntime.discoveredHostsFlow.collectAsState()
            val companionClient by HostRuntime.companionClientFlow.collectAsState()
            val startupError by HostRuntime.startupErrorFlow.collectAsState()
            val themeMode by HostRuntime.themeModeFlow.collectAsState()
            val systemDark = isSystemInDarkTheme()
            val isDarkUi = when (themeMode) {
                AppThemeMode.SYSTEM -> systemDark
                AppThemeMode.LIGHT -> false
                AppThemeMode.DARK -> true
            }
            var standbyKeepAwake by remember { mutableStateOf(false) }
            var statusBarWhiteInLight by remember { mutableStateOf(true) }

            LaunchedEffect(role) {
                if (role == LocalRolePreference.HOME_HOST) {
                    runCatching { HostRuntime.ensureHostEngineStarted() }
                        .onSuccess {
                            runCatching {
                                ContextCompat.startForegroundService(
                                    this@MainActivity,
                                    Intent(this@MainActivity, HostForegroundService::class.java),
                                )
                            }
                        }
                }
            }

            LaunchedEffect(standbyKeepAwake, isDarkUi, statusBarWhiteInLight) {
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                if (standbyKeepAwake) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    @Suppress("DEPRECATION")
                    window.statusBarColor = AndroidColor.BLACK
                    @Suppress("DEPRECATION")
                    window.navigationBarColor = AndroidColor.BLACK
                    controller.isAppearanceLightStatusBars = false
                    controller.isAppearanceLightNavigationBars = false
                } else if (isDarkUi) {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    @Suppress("DEPRECATION")
                    window.statusBarColor = 0xFF111413.toInt()
                    @Suppress("DEPRECATION")
                    window.navigationBarColor = 0xFF1B201E.toInt()
                    controller.isAppearanceLightStatusBars = false
                    controller.isAppearanceLightNavigationBars = false
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    @Suppress("DEPRECATION")
                    window.statusBarColor = if (statusBarWhiteInLight) AndroidColor.WHITE else 0xFFF5F6F7.toInt()
                    @Suppress("DEPRECATION")
                    window.navigationBarColor = AndroidColor.WHITE
                    controller.isAppearanceLightStatusBars = true
                    controller.isAppearanceLightNavigationBars = true
                }
            }

            MilocoAppRoot(
                isTabletHardware = isTabletHardware,
                localRole = role,
                isActivityInForeground = inForeground,
                pendingDeepLinkPairUri = deepLinkPairUri,
                onConsumeDeepLinkPairUri = { HostRuntime.consumeDeepLinkPairUri() },
                engine = engine,
                harness = harness,
                miotBridge = miotBridge,
                securityManager = securityManager,
                cameraHub = cameraHub,
                discoveredHosts = discoveredHosts,
                companionClient = companionClient,
                startupError = startupError,
                onStandbyModeChanged = { standbyKeepAwake = it },
                onStatusBarWhiteSurfaceChanged = { statusBarWhiteInLight = it },
                onSwitchRole = { targetRole -> HostRuntime.switchRole(targetRole) },
                onSignApprovalWithBiometric = { client, approvalToken, title, subtitle, onSigned, onError ->
                    signApprovalWithPersonalBiometric(client, approvalToken, title, subtitle, onSigned, onError)
                },
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        HostRuntime.onDeepLinkPairUriReceived(intent.dataString)
    }

    override fun onStart() {
        super.onStart()
        HostRuntime.onActivityForegroundChanged(true)
    }

    override fun onStop() {
        HostRuntime.onActivityForegroundChanged(false)
        super.onStop()
    }

    private fun signApprovalWithPersonalBiometric(
        client: MilocoPinnedCompanionClient,
        approvalToken: String,
        title: String,
        subtitle: String,
        onSigned: (signatureBase64: String) -> Unit,
        onError: (String) -> Unit,
    ) {
        val mgr = BiometricManager.from(this)
        val authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG
        val canAuth = mgr.canAuthenticate(authenticators)
        if (canAuth != BiometricManager.BIOMETRIC_SUCCESS) {
            onError("本机未启用强生物识别 (code=$canAuth)，请改用管理员成年审批 PIN 确认")
            return
        }

        val hwSignature = if (client.credentials.usesHardwareKeystoreApprovalKey) {
            AndroidKeystoreCrypto.initHardwareBiometricSignature()
        } else {
            null
        }
        if (client.credentials.usesHardwareKeystoreApprovalKey && hwSignature == null) {
            onError("硬件 Keystore 生物签名密钥不可用，请改用成年审批 PIN 或重新配对")
            return
        }

        val payloadBytes = HostSecurityManager.buildApprovalSigningPayload(approvalToken, client.credentials.sessionId)
        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(
            this,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    runCatching {
                        val unlockedSig = result.cryptoObject?.signature
                        if (unlockedSig != null) {
                            unlockedSig.update(payloadBytes)
                            Base64.getEncoder().encodeToString(unlockedSig.sign())
                        } else {
                            client.signApprovalWithSoftwareKey(approvalToken)
                        }
                    }.onSuccess(onSigned)
                        .onFailure { e -> onError("生成核身签名失败: ${e.message}") }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    onError(errString.toString())
                }

                override fun onAuthenticationFailed() {
                    onError("生物特征未匹配，请重试")
                }
            },
        )
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .setAllowedAuthenticators(authenticators)
            .setNegativeButtonText("改用 PIN 或取消")
            .build()

        if (hwSignature != null) {
            prompt.authenticate(info, BiometricPrompt.CryptoObject(hwSignature))
        } else {
            prompt.authenticate(info)
        }
    }

    private fun applyPhysicalDeviceOrientationPolicy(): Boolean {
        val maxMetrics = WindowMetricsCalculator.getOrCreate().computeMaximumWindowMetrics(this)
        val bounds = maxMetrics.bounds
        val density = resources.displayMetrics.density.coerceAtLeast(1.0f)
        val physicalShortestDp = min(bounds.width(), bounds.height()) / density
        val isTablet = physicalShortestDp >= 600f
        requestedOrientation = if (isTablet) {
            ActivityInfo.SCREEN_ORIENTATION_FULL_USER
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        return isTablet
    }
}
