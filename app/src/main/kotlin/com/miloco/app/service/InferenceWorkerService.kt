package com.miloco.app.service

import android.app.Service
import android.content.Intent
import android.net.LocalServerSocket
import android.os.Binder
import android.os.IBinder
import android.os.Process
import android.util.Log
import com.miloco.app.inference.AndroidNativeInferenceEngine
import com.miloco.core.domain.ThermalStage
import com.miloco.core.inference.InferenceWorkerDispatcher
import com.miloco.core.inference.IsolatedInferenceProtocol
import com.miloco.core.inference.IsolatedInferenceRequest
import com.miloco.core.inference.IsolatedOpKind
import com.miloco.core.inference.NativeAcceleratorPreference
import com.miloco.core.inference.OnDemandModelPackManager
import java.io.File
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Isolated `:inference` worker process service (`android:process=":inference"`).
 *
 * Hosts framed `LocalServerSocket` IPC (`Namespace.ABSTRACT`) for JEV single-forward gate scoring,
 * on-demand SHA-256 verified GGUF (`llama.cpp`) & ONNX (`Sherpa-ONNX`) engines, strictly isolated from
 * `HostForegroundService` so native NDK faults or LMKD kills never disrupt core IoT/safety monitoring.
 */
class InferenceWorkerService : Service() {
    private val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val serviceBinder = Binder()
    private var acceptJob: Job? = null
    private var serverSocket: LocalServerSocket? = null
    private var boundSocketName: String? = null
    private var nativeEngine: AndroidNativeInferenceEngine? = null
    @Volatile
    private var preloadReady: CompletableDeferred<Unit> = CompletableDeferred<Unit>().apply { complete(Unit) }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val socketName = intent?.getStringExtra(EXTRA_SOCKET_NAME)?.trim().orEmpty()
        val authToken = intent?.getStringExtra(EXTRA_IPC_AUTH_TOKEN)?.trim().orEmpty()
        val modelsPath = intent?.getStringExtra(EXTRA_MODELS_DIR)?.trim().orEmpty()
        val accelPref = intent?.getStringExtra(EXTRA_ACCEL_PREF)?.let {
            runCatching { NativeAcceleratorPreference.valueOf(it) }.getOrNull()
        } ?: NativeAcceleratorPreference.AUTO_BEST
        val preferredPackId = intent?.getStringExtra(EXTRA_PREFERRED_PACK_ID)?.trim()?.takeIf { it.isNotEmpty() }
        if (socketName.isNotEmpty() && authToken.isNotEmpty()) {
            // Initialize native engine & LocalServerSocket off the Android Service main thread to prevent boot ANRs!
            workerScope.launch {
                ensureSocketServerRunning(
                    socketName = socketName,
                    authToken = authToken,
                    modelsDir = if (modelsPath.isNotEmpty()) File(modelsPath) else File(filesDir, "models"),
                    accelPref = accelPref,
                    preferredPackId = preferredPackId,
                )
            }
        }
        return START_NOT_STICKY
    }

    @Synchronized
    private fun ensureSocketServerRunning(
        socketName: String,
        authToken: String,
        modelsDir: File,
        accelPref: NativeAcceleratorPreference,
        preferredPackId: String?,
    ) {
        if (boundSocketName == socketName && acceptJob?.isActive == true) return
        stopSocketServerLocked()

        val srv = try {
            LocalServerSocket(socketName)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to bind isolated LocalServerSocket '$socketName'", t)
            return
        }
        val packManager = OnDemandModelPackManager(modelsDir)
        val hook = nativeEngine ?: AndroidNativeInferenceEngine(applicationInfo.nativeLibraryDir).also {
            nativeEngine = it
        }
        val dispatcher = InferenceWorkerDispatcher(
            expectedAuthToken = authToken,
            modelPackManager = packManager,
            workerTag = "android-snapdragon-inference-pid-${Process.myPid()}",
            nativeHook = hook,
        )
        serverSocket = srv
        boundSocketName = socketName
        val myUid = Process.myUid()

        // Start the accept loop FIRST so incoming PING/IPC calls never block in the kernel backlog during
        // multi-GB cold GGUF loading; run startup preload in a sibling coroutine and gate inference ops on
        // `preloadReady` so requests arriving right after startup/respawn never race into `model_not_loaded`!
        val currentPreload = CompletableDeferred<Unit>()
        preloadReady = currentPreload
        acceptJob = workerScope.launch {
            launch {
                try {
                    val verifiedPacks = runCatching { packManager.listVerifiedPacks() }.getOrDefault(emptyList())
                    if (verifiedPacks.isNotEmpty() && isActive) {
                        runCatching {
                            hook.reloadVerifiedModels(
                                packs = verifiedPacks,
                                thermalStage = ThermalStage.NORMAL,
                                acceleratorPreference = accelPref,
                                preferredLocalPackId = preferredPackId,
                            )
                        }.onFailure { err ->
                            Log.w(TAG, "Deferred eager model preload on worker startup: ${err.message}")
                        }
                    }
                } finally {
                    currentPreload.complete(Unit)
                }
            }
            while (isActive) {
                val client = try {
                    srv.accept()
                } catch (_: Throwable) {
                    break
                }
                launch {
                    client.use { sock ->
                        // Hard UID boundary: reject any cross-app connection in abstract UNIX socket namespace!
                        val peerUid = runCatching { sock.peerCredentials.uid }.getOrDefault(-1)
                        if (peerUid != myUid) {
                            Log.w(TAG, "Rejected cross-UID LocalSocket connection from uid=$peerUid (expected=$myUid)")
                            return@use
                        }
                        val reqFrame = runCatching { IsolatedInferenceProtocol.readFrame(sock.inputStream) }.getOrNull()
                            ?: return@use
                        val parsedOp = runCatching {
                            IsolatedInferenceProtocol.json.decodeFromString(
                                IsolatedInferenceRequest.serializer(),
                                String(reqFrame, StandardCharsets.UTF_8),
                            ).op
                        }.getOrNull()
                        if (parsedOp != null && parsedOp != IsolatedOpKind.PING && parsedOp != IsolatedOpKind.RELOAD_MODELS) {
                            withTimeoutOrNull(45_000L) { currentPreload.await() }
                        }
                        val respFrame = dispatcher.handleFrameBytes(reqFrame)
                        runCatching { IsolatedInferenceProtocol.writeFrame(sock.outputStream, respFrame) }
                    }
                }
            }
        }
    }

    @Synchronized
    private fun stopSocketServerLocked() {
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        boundSocketName = null
    }

    override fun onDestroy() {
        stopSocketServerLocked()
        // Explicitly release multi-GB native GGUF / KV / mmproj / MTP allocations OFF the Android main thread
        // so switching to pure cloud returns RAM without risking a Service teardown ANR if JNI holds `g_state.mu`.
        val engineToClose = nativeEngine
        nativeEngine = null
        if (engineToClose != null) {
            Thread(
                { runCatching { engineToClose.close() } },
                "miloco-native-unload",
            ).apply {
                isDaemon = true
                start()
            }
        }
        workerScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder = serviceBinder

    companion object {
        private const val TAG = "MilocoInferenceWorker"
        const val EXTRA_SOCKET_NAME = "ipc_socket_name"
        const val EXTRA_IPC_AUTH_TOKEN = "ipc_auth_token"
        const val EXTRA_MODELS_DIR = "models_dir_path"
        const val EXTRA_ACCEL_PREF = "accel_pref"
        const val EXTRA_PREFERRED_PACK_ID = "preferred_pack_id"
    }
}
