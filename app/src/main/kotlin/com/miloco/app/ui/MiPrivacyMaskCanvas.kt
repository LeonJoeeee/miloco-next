package com.miloco.app.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.miloco.core.domain.PrivacyMask
import kotlin.math.abs
import kotlin.math.min

/**
 * Interactive 16:9 touch-drag privacy masking canvas:
 * Displays the latest real buffered camera snapshot when available (or an explicit proportional grid fallback)
 * so users visually draw `#000000` hardware-level privacy zones over bedroom doors, desks, or cribs.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MiPrivacyMaskEditor(
    cameraName: String,
    existingMasks: List<PrivacyMask>,
    latestPreviewJpeg: ByteArray? = null,
    cameraId: String = cameraName,
    onRefreshPreview: () -> Unit = {},
    onSaveMasks: (List<PrivacyMask>) -> Unit,
) {
    // Key draft state by BOTH cameraId and existingMasks so switching between two cameras that share
    // equal saved masks (e.g. both empty) NEVER carries over camera A's unsaved mask draft onto camera B!
    var draftMasks by remember(cameraId, existingMasks) { mutableStateOf(existingMasks) }
    var maskLabelInput by remember(cameraId) { mutableStateOf("卧室门缝隐私区") }
    var canvasPx by remember { mutableStateOf(IntSize(1, 1)) }
    var dragStart by remember(cameraId) { mutableStateOf<Offset?>(null) }
    var dragEnd by remember(cameraId) { mutableStateOf<Offset?>(null) }

    val latestLabel by rememberUpdatedState(maskLabelInput)
    val latestMasks by rememberUpdatedState(draftMasks)
    val previewBitmap = remember(latestPreviewJpeg) {
        latestPreviewJpeg?.let { bytes ->
            runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }.getOrNull()
        }
    }

    val hasUnsavedChanges = draftMasks != existingMasks

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            if (previewBitmap != null) {
                "在下方最近缓存画面上拖动框选遮挡区（预览草稿，点击保存后立即生效并清空旧缓存）："
            } else {
                "尚未收到该机位画面，当前以 16:9 比例网格示意框选（绑定画面地址或开启本机摄像头后可预览实景，点击保存后生效）："
            },
            fontSize = 12.sp,
            color = MiColors.TextSecondary,
        )

        OutlinedTextField(
            value = maskLabelInput,
            onValueChange = { maskLabelInput = it },
            label = { Text("新建遮罩区域名称（如：卧室门缝 / 书桌屏幕）", fontSize = 12.sp) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xFF1F242D))
                .border(1.dp, MiColors.Hairline, RoundedCornerShape(16.dp))
                .onSizeChanged { canvasPx = it }
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDragStart = { start ->
                            dragStart = start
                            dragEnd = start
                        },
                        onDrag = { change, _ ->
                            change.consume()
                            dragEnd = change.position
                        },
                        onDragEnd = {
                            val s = dragStart
                            val e = dragEnd
                            val cw = canvasPx.width.toFloat()
                            val ch = canvasPx.height.toFloat()
                            if (s != null && e != null && cw > 0f && ch > 0f) {
                                val sx = s.x.coerceIn(0f, cw)
                                val sy = s.y.coerceIn(0f, ch)
                                val ex = e.x.coerceIn(0f, cw)
                                val ey = e.y.coerceIn(0f, ch)
                                val x = (min(sx, ex) / cw).coerceIn(0f, 0.98f)
                                val y = (min(sy, ey) / ch).coerceIn(0f, 0.98f)
                                val w = (abs(ex - sx) / cw).coerceIn(0f, 1f - x)
                                val h = (abs(ey - sy) / ch).coerceIn(0f, 1f - y)
                                // Allow narrow door-crack masks down to 2% width/height
                                if (w >= 0.02f && h >= 0.02f) {
                                    val label = latestLabel.trim().ifEmpty { "隐私遮罩 ${latestMasks.size + 1}" }
                                    draftMasks = latestMasks + PrivacyMask(label = label, rect = listOf(x, y, w, h))
                                }
                            }
                            dragStart = null
                            dragEnd = null
                        },
                        onDragCancel = {
                            dragStart = null
                            dragEnd = null
                        },
                    )
                },
        ) {
            if (previewBitmap != null) {
                Image(
                    bitmap = previewBitmap,
                    contentDescription = "摄像头实时画面预览",
                    contentScale = ContentScale.FillBounds,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            Canvas(modifier = Modifier.fillMaxSize()) {
                val gridColor = Color.White.copy(alpha = if (previewBitmap != null) 0.18f else 0.12f)
                for (i in 1..3) {
                    val x = size.width * i / 4f
                    drawLine(gridColor, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1f)
                }
                for (j in 1..2) {
                    val y = size.height * j / 3f
                    drawLine(gridColor, Offset(0f, y), Offset(size.width, y), strokeWidth = 1f)
                }

                // Existing solid #000000 privacy blocks
                draftMasks.forEach { mask ->
                    if (mask.rect.size == 4) {
                        val tl = Offset(mask.rect[0] * size.width, mask.rect[1] * size.height)
                        val sz = Size(mask.rect[2] * size.width, mask.rect[3] * size.height)
                        drawRect(color = Color.Black, topLeft = tl, size = sz)
                        drawRect(
                            color = MiColors.MiGreen,
                            topLeft = tl,
                            size = sz,
                            style = Stroke(width = 2.dp.toPx()),
                        )
                    }
                }

                // Live clamped drag preview rectangle
                val s = dragStart
                val e = dragEnd
                if (s != null && e != null) {
                    val sx = s.x.coerceIn(0f, size.width)
                    val sy = s.y.coerceIn(0f, size.height)
                    val ex = e.x.coerceIn(0f, size.width)
                    val ey = e.y.coerceIn(0f, size.height)
                    val tl = Offset(min(sx, ex), min(sy, ey))
                    val sz = Size(abs(ex - sx), abs(ey - sy))
                    drawRect(color = Color.Black.copy(alpha = 0.72f), topLeft = tl, size = sz)
                    drawRect(
                        color = MiColors.MiOrange,
                        topLeft = tl,
                        size = sz,
                        style = Stroke(
                            width = 2.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f)),
                        ),
                    )
                }
            }

            Text(
                text = when {
                    hasUnsavedChanges -> "$cameraName · 预览 · 保存后生效"
                    previewBitmap != null -> "$cameraName · 最近画面（拖动框选遮挡）"
                    else -> "$cameraName · 比例网格（拖动框选遮挡）"
                },
                fontSize = 11.sp,
                color = if (hasUnsavedChanges) MiColors.Warn else Color.White.copy(alpha = 0.82f),
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(10.dp),
            )
        }

        if (draftMasks.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                draftMasks.forEachIndexed { idx, mask ->
                    FilterChip(
                        selected = true,
                        onClick = { draftMasks = draftMasks.filterIndexed { i, _ -> i != idx } },
                        label = { Text("${mask.label}  ×", fontSize = 12.sp) },
                    )
                }
            }
        } else {
            Text("当前未画隐私遮罩区域", fontSize = 12.sp, color = MiColors.TextMuted)
        }

        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Button(
                onClick = { onSaveMasks(draftMasks) },
                colors = ButtonDefaults.buttonColors(
                    containerColor = MiColors.Brand,
                    contentColor = MiColors.OnBrand,
                ),
                shape = RoundedCornerShape(12.dp),
            ) {
                Text("保存遮罩并清空旧缓存", fontWeight = FontWeight.Medium, fontSize = 13.sp)
            }
            OutlinedButton(
                onClick = onRefreshPreview,
                shape = RoundedCornerShape(12.dp),
            ) {
                Text("查看最近画面", fontSize = 13.sp, color = MiColors.Brand)
            }
            if (draftMasks.isNotEmpty()) {
                OutlinedButton(
                    onClick = { draftMasks = emptyList() },
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text("全部清除", fontSize = 13.sp, color = MiColors.TextSecondary)
                }
            }
        }
    }
}
