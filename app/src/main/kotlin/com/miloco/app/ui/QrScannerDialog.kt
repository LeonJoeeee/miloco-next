package com.miloco.app.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight zero-PreviewView `CameraX` + `ZXing` `QRCodeReader` pairing scanner dialog:
 * analyzes live back-camera frames in-memory and immediately returns `miloco://pair?...` on first hit,
 * releasing the camera hardware the instant the dialog closes.
 */
@Composable
fun CompanionQrScannerDialog(
    onQrScanned: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var hasCameraPerm by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED,
        )
    }
    var statusText by remember { mutableStateOf("正在打开后置镜头识别主机配对二维码...") }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasCameraPerm = granted
        if (!granted) {
            statusText = "未授予相机权限，你也可以使用系统相机直接扫码（支持 miloco://pair 唤起）或手动粘贴配对串。"
        }
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPerm) {
            permLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    DisposableEffect(hasCameraPerm, lifecycleOwner) {
        if (!hasCameraPerm) {
            return@DisposableEffect onDispose {}
        }
        val executor = Executors.newSingleThreadExecutor()
        val matched = AtomicBoolean(false)
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener(
            {
                runCatching {
                    val provider = future.get()
                    provider.unbindAll()
                    val reader = QRCodeReader()
                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                    analysis.setAnalyzer(executor) { proxy ->
                        proxy.use { img ->
                            if (matched.get()) return@use
                            val bmp = runCatching { img.toBitmap() }.getOrNull() ?: return@use
                            val w = bmp.width
                            val h = bmp.height
                            val pixels = IntArray(w * h)
                            bmp.getPixels(pixels, 0, w, 0, 0, w, h)
                            bmp.recycle()

                            val decoded = runCatching {
                                val lum = RGBLuminanceSource(w, h, pixels)
                                reader.decode(BinaryBitmap(HybridBinarizer(lum))).text
                            }.getOrNull()?.trim()
                            reader.reset()

                            if (!decoded.isNullOrBlank() && decoded.startsWith("miloco://pair") && matched.compareAndSet(false, true)) {
                                ContextCompat.getMainExecutor(context).execute {
                                    onQrScanned(decoded)
                                }
                            }
                        }
                    }
                    val selector = if (provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                        CameraSelector.DEFAULT_BACK_CAMERA
                    } else {
                        CameraSelector.DEFAULT_FRONT_CAMERA
                    }
                    provider.bindToLifecycle(lifecycleOwner, selector, analysis)
                    statusText = "请将手机镜头对准主机屏幕上的 Miloco 配对二维码..."
                }.onFailure { e ->
                    statusText = "启动扫码相机失败：${e.message}"
                }
            },
            ContextCompat.getMainExecutor(context),
        )

        onDispose {
            runCatching { future.get().unbindAll() }
            executor.shutdown()
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MiColors.CardWhite,
        title = { Text("扫描家庭主机配对二维码", color = MiColors.TextPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(statusText, fontSize = 13.sp, color = MiColors.HyperBlue)
                Text(
                    "提示：亦可使用小米系统相机直接扫码，系统会自动通过 miloco://pair 唤起本应用并填入全部参数。",
                    fontSize = 11.sp,
                    color = MiColors.TextSecondary,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭", color = MiColors.MiGreen) }
        },
    )
}
