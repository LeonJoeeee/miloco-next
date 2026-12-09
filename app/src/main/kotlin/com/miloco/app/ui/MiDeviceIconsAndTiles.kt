package com.miloco.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.miloco.core.domain.DeviceCategory
import com.miloco.core.domain.DeviceInfo
import com.miloco.core.domain.booleanOrNullCompat
import kotlinx.coroutines.launch
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

fun DeviceInfo.switchGangKeys(): List<String> {
    val fromWritable = writableProperties.filter { it.startsWith("switch_") }.sorted()
    if (fromWritable.size >= 2) return fromWritable
    val fromProps = properties.keys.filter { it.startsWith("switch_") }.sorted()
    return if (fromProps.size >= 2) fromProps else emptyList()
}

fun switchGangFriendlyLabel(key: String, totalGangs: Int): String {
    val idx = key.removePrefix("switch_").toIntOrNull()?.minus(1) ?: 0
    return when {
        totalGangs == 2 -> if (idx == 0) "左键" else "右键"
        totalGangs == 3 -> when (idx) {
            0 -> "左键"
            1 -> "中键"
            else -> "右键"
        }
        else -> "开关 ${idx + 1}"
    }
}

fun DeviceInfo.isPoweredOn(): Boolean {
    val gangs = switchGangKeys()
    if (gangs.isNotEmpty()) {
        return gangs.any { properties[it]?.jsonPrimitive?.booleanOrNullCompat() == true }
    }
    return properties["on"]?.jsonPrimitive?.booleanOrNullCompat() == true ||
        properties["power"]?.jsonPrimitive?.booleanOrNullCompat() == true ||
        properties["state"]?.jsonPrimitive?.content.equals("on", ignoreCase = true)
}

fun DeviceInfo.isAlarmActive(): Boolean =
    category in setOf(
        DeviceCategory.SMOKE_DETECTOR,
        DeviceCategory.GAS_DETECTOR,
        DeviceCategory.WATER_LEAK_DETECTOR,
        DeviceCategory.ALARM_PANEL,
    ) && (
        properties["alarm"]?.jsonPrimitive?.booleanOrNullCompat() == true ||
            properties["smoke_alarm"]?.jsonPrimitive?.booleanOrNullCompat() == true ||
            properties["gas_alarm"]?.jsonPrimitive?.booleanOrNullCompat() == true ||
            properties["leak"]?.jsonPrimitive?.booleanOrNullCompat() == true
        )

fun DeviceInfo.isQuickSwitchable(): Boolean {
    val gangs = switchGangKeys()
    if (gangs.isNotEmpty()) return false
    // For TVs / media players, only expose a quick power button when explicit power state is known,
    // so an online TV without a reported `on` property is never misleadingly rendered as powered OFF.
    if (category == DeviceCategory.TELEVISION &&
        !properties.containsKey("on") &&
        !properties.containsKey("power") &&
        !properties.containsKey("state")
    ) {
        return false
    }
    if (writableProperties.isNotEmpty()) {
        return "on" in writableProperties
    }
    return when (category) {
        DeviceCategory.LIGHT,
        DeviceCategory.AIR_CONDITIONER,
        DeviceCategory.TELEVISION,
        DeviceCategory.CURTAIN,
        -> true
        DeviceCategory.POWER_PLUG -> properties.containsKey("on") || properties.containsKey("power")
        else -> false
    }
}

fun DeviceInfo.humanReadableStatus(): String {
    if (!online) return "设备离线"
    if (isAlarmActive()) return "告警触发中"
    val gangs = switchGangKeys()
    if (gangs.isNotEmpty()) {
        val onCount = gangs.count { properties[it]?.jsonPrimitive?.booleanOrNullCompat() == true }
        val knownCount = gangs.count { properties[it]?.jsonPrimitive?.booleanOrNullCompat() != null }
        if (knownCount == 0) return "状态待更新"
        return when {
            onCount == 0 -> "全部关闭"
            onCount == gangs.size -> "全部开启 (${gangs.size}键)"
            else -> {
                val activeNames = gangs
                    .filter { properties[it]?.jsonPrimitive?.booleanOrNullCompat() == true }
                    .map { switchGangFriendlyLabel(it, gangs.size) }
                "已开 ${activeNames.joinToString("/")}"
            }
        }
    }
    val hasExplicitPower = properties.containsKey("on") || properties.containsKey("power") || properties.containsKey("state")
    val on = isPoweredOn()
    return when (category) {
        DeviceCategory.LIGHT -> {
            val bri = properties["brightness"]?.jsonPrimitive?.intOrNull
            when {
                on && bri != null -> "已开启 · 亮度 $bri%"
                on -> "已开启"
                hasExplicitPower -> "已关闭"
                else -> "状态待更新"
            }
        }
        DeviceCategory.AIR_CONDITIONER -> {
            val target = properties["target_temp"]?.jsonPrimitive?.intOrNull
            val roomTemp = properties["temperature"]?.jsonPrimitive?.doubleOrNull
            when {
                on && target != null -> "运行中 · ${target}°C"
                on -> "已开启"
                roomTemp != null -> "已关闭 · 室温 ${"%.1f".format(roomTemp)}°C"
                "on" in writableProperties && properties.isEmpty() -> "红外遥控就绪"
                hasExplicitPower -> "已关闭"
                else -> "状态待更新"
            }
        }
        DeviceCategory.LOCK -> {
            val locked = properties["locked"]?.jsonPrimitive?.booleanOrNullCompat()
            when (locked) {
                true -> "已上锁"
                false -> "未上锁"
                null -> "状态待更新"
            }
        }
        DeviceCategory.CONTACT_SENSOR -> {
            val open = properties["open"]?.jsonPrimitive?.booleanOrNullCompat()
            when (open) {
                true -> "门已打开"
                false -> "门已关闭"
                null -> "状态待更新"
            }
        }
        DeviceCategory.CLIMATE_SENSOR -> {
            val temp = properties["temperature"]?.jsonPrimitive?.doubleOrNull
            val hum = properties["humidity"]?.jsonPrimitive?.intOrNull
            val co2 = properties["co2"]?.jsonPrimitive?.intOrNull
                ?: properties["co2_ppm"]?.jsonPrimitive?.intOrNull
            buildList {
                if (temp != null) add("${"%.1f".format(temp)}°C")
                if (hum != null) add("湿度 $hum%")
                if (co2 != null) add("CO₂ $co2")
            }.joinToString(" · ").ifEmpty { "状态待更新" }
        }
        DeviceCategory.PRESENCE_RADAR -> {
            val present = properties["presence"]?.jsonPrimitive?.booleanOrNullCompat()
            when (present) {
                true -> "感应到有人"
                false -> "区域无人"
                null -> "状态待更新"
            }
        }
        DeviceCategory.SMOKE_DETECTOR, DeviceCategory.GAS_DETECTOR, DeviceCategory.WATER_LEAK_DETECTOR, DeviceCategory.ALARM_PANEL -> {
            if (properties.isEmpty()) "在线 · 待读数" else "守护正常"
        }
        DeviceCategory.TELEVISION, DeviceCategory.SPEAKER -> {
            val vol = properties["volume"]?.jsonPrimitive?.intOrNull
            when {
                on && vol != null -> "已开启 · 音量 $vol"
                hasExplicitPower && !on && vol != null -> "待机 · 音量 $vol"
                vol != null -> "在线 · 音量 $vol"
                on -> "已开启"
                hasExplicitPower -> "待机"
                else -> "在线 · 电源状态未知"
            }
        }
        DeviceCategory.CURTAIN -> {
            val pos = properties["position"]?.jsonPrimitive?.intOrNull
            when {
                pos != null -> "开合 $pos%"
                on -> "已打开"
                hasExplicitPower -> "已合拢"
                else -> "状态待更新"
            }
        }
        DeviceCategory.CAMERA -> when {
            on -> "镜头已开启"
            hasExplicitPower -> "镜头休眠"
            else -> "状态待更新"
        }
        DeviceCategory.KITCHEN_APPLIANCE -> {
            val appTemp = properties["appliance_temp"]?.jsonPrimitive?.doubleOrNull
                ?: properties["temperature"]?.jsonPrimitive?.doubleOrNull
            val powerW = properties["power_w"]?.jsonPrimitive?.doubleOrNull
                ?: properties["power_watts"]?.jsonPrimitive?.doubleOrNull
            val confirmedActive = on || (powerW != null && powerW >= 25.0)
            when {
                confirmedActive && appTemp != null -> "运行中 · ${appTemp.roundToInt()}°C"
                appTemp != null && appTemp >= 40.0 -> "腔温 ${appTemp.roundToInt()}°C"
                confirmedActive -> "运行中"
                else -> "待机"
            }
        }
        else -> {
            val pm25 = properties["pm25"]?.jsonPrimitive?.intOrNull
            val co2 = properties["co2"]?.jsonPrimitive?.intOrNull
            val temp = properties["temperature"]?.jsonPrimitive?.doubleOrNull
            val targetTemp = properties["target_temp"]?.jsonPrimitive?.intOrNull
            val powerW = properties["power_w"]?.jsonPrimitive?.intOrNull
                ?: properties["power_watts"]?.jsonPrimitive?.intOrNull
            when {
                pm25 != null -> {
                    val prefix = if (on) "净化中" else "待机"
                    val co2Part = co2?.let { " · CO₂ $it" }.orEmpty()
                    "$prefix · PM2.5 $pm25$co2Part"
                }
                temp != null && targetTemp != null -> "当前 ${temp.roundToInt()}°C · 目标 ${targetTemp}°C"
                on && powerW != null -> "运行中 · ${powerW}W"
                on -> "已开启"
                isQuickSwitchable() && hasExplicitPower -> "已关闭"
                else -> "在线"
            }
        }
    }
}

@Composable
fun MiDeviceVectorIcon(
    category: DeviceCategory,
    tint: Color,
    modifier: Modifier = Modifier.size(22.dp),
    deviceNameHint: String = "",
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(width = w * 0.095f, cap = StrokeCap.Round)
        when (category) {
            DeviceCategory.LIGHT -> {
                // Classic Mi bulb icon
                drawCircle(color = tint, radius = w * 0.27f, center = Offset(w * 0.5f, h * 0.42f), style = stroke)
                drawLine(tint, Offset(w * 0.38f, h * 0.78f), Offset(w * 0.62f, h * 0.78f), strokeWidth = w * 0.1f, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.42f, h * 0.90f), Offset(w * 0.58f, h * 0.90f), strokeWidth = w * 0.09f, cap = StrokeCap.Round)
                // Top rays
                for (deg in listOf(-90.0, -40.0, -140.0)) {
                    val rad = Math.toRadians(deg)
                    val sx = w * 0.5f + cos(rad).toFloat() * w * 0.36f
                    val sy = h * 0.42f + sin(rad).toFloat() * h * 0.36f
                    val ex = w * 0.5f + cos(rad).toFloat() * w * 0.46f
                    val ey = h * 0.42f + sin(rad).toFloat() * h * 0.46f
                    drawLine(tint, Offset(sx, sy), Offset(ex, ey), strokeWidth = w * 0.08f, cap = StrokeCap.Round)
                }
            }
            DeviceCategory.AIR_CONDITIONER -> {
                // Air conditioner body + airflow waves
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.12f, h * 0.20f),
                    size = Size(w * 0.76f, h * 0.38f),
                    cornerRadius = CornerRadius(w * 0.10f, w * 0.10f),
                    style = stroke,
                )
                drawLine(tint, Offset(w * 0.24f, h * 0.45f), Offset(w * 0.76f, h * 0.45f), strokeWidth = w * 0.08f, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.30f, h * 0.72f), Offset(w * 0.25f, h * 0.86f), strokeWidth = w * 0.08f, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.50f, h * 0.72f), Offset(w * 0.50f, h * 0.86f), strokeWidth = w * 0.08f, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.70f, h * 0.72f), Offset(w * 0.75f, h * 0.86f), strokeWidth = w * 0.08f, cap = StrokeCap.Round)
            }
            DeviceCategory.LOCK -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.22f, h * 0.44f),
                    size = Size(w * 0.56f, h * 0.44f),
                    cornerRadius = CornerRadius(w * 0.10f, w * 0.10f),
                    style = stroke,
                )
                drawArc(
                    color = tint,
                    startAngle = 180f,
                    sweepAngle = 180f,
                    useCenter = false,
                    topLeft = Offset(w * 0.32f, h * 0.14f),
                    size = Size(w * 0.36f, h * 0.48f),
                    style = stroke,
                )
                drawCircle(color = tint, radius = w * 0.06f, center = Offset(w * 0.5f, h * 0.66f))
            }
            DeviceCategory.TELEVISION -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.12f, h * 0.20f),
                    size = Size(w * 0.76f, h * 0.50f),
                    cornerRadius = CornerRadius(w * 0.08f, w * 0.08f),
                    style = stroke,
                )
                drawLine(tint, Offset(w * 0.34f, h * 0.84f), Offset(w * 0.66f, h * 0.84f), strokeWidth = w * 0.09f, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.50f, h * 0.70f), Offset(w * 0.50f, h * 0.84f), strokeWidth = w * 0.09f, cap = StrokeCap.Round)
            }
            DeviceCategory.SMOKE_DETECTOR, DeviceCategory.GAS_DETECTOR, DeviceCategory.WATER_LEAK_DETECTOR, DeviceCategory.ALARM_PANEL -> {
                drawCircle(color = tint, radius = w * 0.36f, center = Offset(w * 0.5f, h * 0.5f), style = stroke)
                drawCircle(color = tint, radius = w * 0.13f, center = Offset(w * 0.5f, h * 0.5f))
            }
            DeviceCategory.PRESENCE_RADAR -> {
                drawCircle(color = tint, radius = w * 0.10f, center = Offset(w * 0.5f, h * 0.5f))
                drawCircle(color = tint, radius = w * 0.24f, center = Offset(w * 0.5f, h * 0.5f), style = stroke)
                drawCircle(color = tint, radius = w * 0.38f, center = Offset(w * 0.5f, h * 0.5f), style = stroke)
            }
            DeviceCategory.CLIMATE_SENSOR -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.39f, h * 0.14f),
                    size = Size(w * 0.22f, h * 0.48f),
                    cornerRadius = CornerRadius(w * 0.11f, w * 0.11f),
                    style = stroke,
                )
                drawCircle(color = tint, radius = w * 0.18f, center = Offset(w * 0.5f, h * 0.72f), style = stroke)
                drawCircle(color = tint, radius = w * 0.08f, center = Offset(w * 0.5f, h * 0.72f))
            }
            DeviceCategory.CAMERA -> {
                drawCircle(color = tint, radius = w * 0.32f, center = Offset(w * 0.5f, h * 0.44f), style = stroke)
                drawCircle(color = tint, radius = w * 0.11f, center = Offset(w * 0.5f, h * 0.44f))
                drawLine(tint, Offset(w * 0.28f, h * 0.86f), Offset(w * 0.72f, h * 0.86f), strokeWidth = w * 0.09f, cap = StrokeCap.Round)
            }
            DeviceCategory.SPEAKER -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.24f, h * 0.14f),
                    size = Size(w * 0.52f, h * 0.72f),
                    cornerRadius = CornerRadius(w * 0.12f, w * 0.12f),
                    style = stroke,
                )
                drawCircle(color = tint, radius = w * 0.06f, center = Offset(w * 0.50f, h * 0.32f))
                drawCircle(color = tint, radius = w * 0.14f, center = Offset(w * 0.50f, h * 0.60f), style = stroke)
            }
            DeviceCategory.POWER_PLUG -> {
                // Crisp 2-gang wall switch / smart plug
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.16f, h * 0.16f),
                    size = Size(w * 0.68f, h * 0.68f),
                    cornerRadius = CornerRadius(w * 0.12f, w * 0.12f),
                    style = stroke,
                )
                drawLine(tint, Offset(w * 0.50f, h * 0.24f), Offset(w * 0.50f, h * 0.76f), strokeWidth = w * 0.07f, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.33f, h * 0.60f), Offset(w * 0.33f, h * 0.68f), strokeWidth = w * 0.08f, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.67f, h * 0.60f), Offset(w * 0.67f, h * 0.68f), strokeWidth = w * 0.08f, cap = StrokeCap.Round)
            }
            DeviceCategory.KITCHEN_APPLIANCE -> {
                val isWaterDispenser = deviceNameHint.contains("净饮") ||
                    deviceNameHint.contains("饮水") ||
                    deviceNameHint.contains("净水")
                if (isWaterDispenser) {
                    // Sleek countertop water dispenser silhouette with spout & droplet
                    drawRoundRect(
                        color = tint,
                        topLeft = Offset(w * 0.20f, h * 0.14f),
                        size = Size(w * 0.60f, h * 0.72f),
                        cornerRadius = CornerRadius(w * 0.12f, w * 0.12f),
                        style = stroke,
                    )
                    drawLine(tint, Offset(w * 0.22f, h * 0.42f), Offset(w * 0.78f, h * 0.42f), strokeWidth = w * 0.07f, cap = StrokeCap.Round)
                    drawLine(tint, Offset(w * 0.50f, h * 0.42f), Offset(w * 0.50f, h * 0.54f), strokeWidth = w * 0.08f, cap = StrokeCap.Round)
                    val drop = Path().apply {
                        moveTo(w * 0.50f, h * 0.60f)
                        quadraticTo(w * 0.39f, h * 0.72f, w * 0.50f, h * 0.77f)
                        quadraticTo(w * 0.61f, h * 0.72f, w * 0.50f, h * 0.60f)
                        close()
                    }
                    drawPath(drop, color = tint)
                } else {
                    // Sleek oven / steam cooker silhouette
                    drawRoundRect(
                        color = tint,
                        topLeft = Offset(w * 0.14f, h * 0.22f),
                        size = Size(w * 0.72f, h * 0.58f),
                        cornerRadius = CornerRadius(w * 0.10f, w * 0.10f),
                        style = stroke,
                    )
                    drawLine(tint, Offset(w * 0.26f, h * 0.36f), Offset(w * 0.74f, h * 0.36f), strokeWidth = w * 0.075f, cap = StrokeCap.Round)
                    drawRoundRect(
                        color = tint,
                        topLeft = Offset(w * 0.26f, h * 0.48f),
                        size = Size(w * 0.48f, h * 0.22f),
                        cornerRadius = CornerRadius(w * 0.05f, w * 0.05f),
                        style = stroke,
                    )
                }
            }
            DeviceCategory.CURTAIN -> {
                drawLine(tint, Offset(w * 0.14f, h * 0.20f), Offset(w * 0.86f, h * 0.20f), strokeWidth = w * 0.09f, cap = StrokeCap.Round)
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.18f, h * 0.24f),
                    size = Size(w * 0.24f, h * 0.60f),
                    cornerRadius = CornerRadius(w * 0.06f, w * 0.06f),
                    style = stroke,
                )
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.58f, h * 0.24f),
                    size = Size(w * 0.24f, h * 0.60f),
                    cornerRadius = CornerRadius(w * 0.06f, w * 0.06f),
                    style = stroke,
                )
            }
            DeviceCategory.CONTACT_SENSOR -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.22f, h * 0.16f),
                    size = Size(w * 0.32f, h * 0.68f),
                    cornerRadius = CornerRadius(w * 0.08f, w * 0.08f),
                    style = stroke,
                )
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.64f, h * 0.28f),
                    size = Size(w * 0.14f, h * 0.44f),
                    cornerRadius = CornerRadius(w * 0.06f, w * 0.06f),
                    style = stroke,
                )
            }
        }
    }
}

@Composable
fun MiPowerGlyph(
    tint: Color,
    modifier: Modifier = Modifier.size(16.dp),
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(width = w * 0.13f, cap = StrokeCap.Round)
        drawArc(
            color = tint,
            startAngle = -52f,
            sweepAngle = 284f,
            useCenter = false,
            topLeft = Offset(w * 0.14f, h * 0.18f),
            size = Size(w * 0.72f, h * 0.72f),
            style = stroke,
        )
        drawLine(
            color = tint,
            start = Offset(w * 0.5f, h * 0.08f),
            end = Offset(w * 0.5f, h * 0.48f),
            strokeWidth = w * 0.13f,
            cap = StrokeCap.Round,
        )
    }
}

/**
 * Authentic borderless Mi Home / Google Home device tile:
 * - Zero hairline borders; clean white card on neutral canvas (subtle danger surface ONLY on active alarm);
 * - Single brand accent (`MiColors.Brand`) for active/on state; neutral surface for off/standby;
 * - Strict 3 elements: top-left category icon, top-right 44dp quick power toggle (switchable & online only),
 *   bottom 2 lines (device name + honest current state). Never repeats room name under a room section.
 */
@Composable
fun MiHomeDeviceTile(
    device: DeviceInfo,
    roomName: String,
    modifier: Modifier = Modifier,
    showRoomName: Boolean = false,
    onQuickPowerToggle: () -> Unit,
    onOpenDetail: () -> Unit,
) {
    val alarm = device.isAlarmActive()
    val on = device.online && device.isPoweredOn()
    val iconTint = when {
        alarm -> MiColors.Danger
        on -> MiColors.Brand
        else -> MiColors.TileOffIcon
    }
    val iconContainer = when {
        alarm -> MiColors.DangerSoft
        on -> MiColors.BrandSoft
        else -> MiColors.TileOffBg
    }

    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onOpenDetail),
        shape = RoundedCornerShape(16.dp),
        color = if (alarm) MiColors.DangerSoft else MiColors.CardWhite,
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Fixed 48dp top action track guarantees identical card heights & title baselines across paired columns
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(iconContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    MiDeviceVectorIcon(
                        category = device.category,
                        tint = iconTint,
                        modifier = Modifier.size(22.dp),
                        deviceNameHint = device.name,
                    )
                }

                if (device.isQuickSwitchable() && device.online) {
                    val toggleDesc = if (on) "关闭 ${device.name}" else "开启 ${device.name}"
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .toggleable(
                                value = on,
                                role = Role.Switch,
                                onValueChange = { onQuickPowerToggle() },
                            )
                            .semantics { contentDescription = toggleDesc },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(if (on) MiColors.Brand else MiColors.TileOffBg),
                            contentAlignment = Alignment.Center,
                        ) {
                            MiPowerGlyph(
                                tint = if (on) MiColors.OnBrand else MiColors.TileOffIcon,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                } else {
                    Spacer(modifier = Modifier.size(48.dp))
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = device.name,
                    fontSize = 15.sp,
                    lineHeight = 20.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (device.online) MiColors.TextPrimary else MiColors.TextSecondary,
                    minLines = 2,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val statusText = if (showRoomName && roomName.isNotBlank()) {
                    "$roomName · ${device.humanReadableStatus()}"
                } else {
                    device.humanReadableStatus()
                }
                Text(
                    text = statusText,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    fontWeight = FontWeight.Normal,
                    color = when {
                        alarm -> MiColors.Danger
                        !device.online -> MiColors.TextMuted
                        on -> MiColors.Brand
                        else -> MiColors.TextSecondary
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Mi Home style fine-control dialog for brightness, AC target temperature, TV volume, or safe lock trigger.
 */
@Composable
fun MiDeviceControlDialog(
    device: DeviceInfo,
    roomName: String,
    onDismiss: () -> Unit,
    onSendCommand: suspend (property: String, value: Any) -> String?,
) {
    val scope = rememberCoroutineScope()
    val canWrite = device.online
    val gangs = remember(device.id, device.writableProperties, device.properties) { device.switchGangKeys() }
    val confirmedPower = device.isPoweredOn()
    val confirmedBrightness = (device.properties["brightness"]?.jsonPrimitive?.intOrNull ?: 80).coerceIn(1, 100).toFloat()
    val confirmedColorTemp = (device.properties["color_temp"]?.jsonPrimitive?.intOrNull ?: 4000).coerceIn(2700, 6500).toFloat()
    val confirmedTargetTemp = (device.properties["target_temp"]?.jsonPrimitive?.intOrNull ?: 25).coerceIn(16, 30).toFloat()
    val confirmedVolume = (device.properties["volume"]?.jsonPrimitive?.intOrNull ?: 30).coerceIn(0, 100).toFloat()
    val confirmedCurtainPos = (device.properties["position"]?.jsonPrimitive?.intOrNull ?: 50).coerceIn(0, 100).toFloat()

    var powerState by remember(device.id, device.properties) { mutableStateOf(confirmedPower) }
    var brightness by remember(device.id, device.properties) { mutableFloatStateOf(confirmedBrightness) }
    var colorTemp by remember(device.id, device.properties) { mutableFloatStateOf(confirmedColorTemp) }
    var targetTemp by remember(device.id, device.properties) { mutableFloatStateOf(confirmedTargetTemp) }
    var volume by remember(device.id, device.properties) { mutableFloatStateOf(confirmedVolume) }
    var curtainPos by remember(device.id, device.properties) { mutableFloatStateOf(confirmedCurtainPos) }
    var sendingProp by remember(device.id) { mutableStateOf<String?>(null) }
    var inlineError by remember(device.id) { mutableStateOf<String?>(null) }

    fun canWriteProp(prop: String, fallbackAllowWhenEmpty: Boolean = true): Boolean {
        if (!canWrite) return false
        return if (device.writableProperties.isNotEmpty()) {
            prop in device.writableProperties
        } else {
            fallbackAllowWhenEmpty && device.properties.containsKey(prop)
        }
    }

    val hasColorTemp = if (device.writableProperties.isNotEmpty()) "color_temp" in device.writableProperties else device.properties.containsKey("color_temp")
    val hasBrightness = if (device.writableProperties.isNotEmpty()) "brightness" in device.writableProperties else device.properties.containsKey("brightness")
    val hasVolume = if (device.writableProperties.isNotEmpty()) "volume" in device.writableProperties else device.properties.containsKey("volume")
    val hasTargetTemp = if (device.writableProperties.isNotEmpty()) "target_temp" in device.writableProperties else device.category == DeviceCategory.AIR_CONDITIONER
    val hasCurtainPos = if (device.writableProperties.isNotEmpty()) "position" in device.writableProperties else device.category == DeviceCategory.CURTAIN
    val hasFanLevel = "fan_level" in device.writableProperties

    fun dispatchWrite(prop: String, value: Any, onReject: (() -> Unit)? = null, dismissOnSuccess: Boolean = false) {
        if (!canWrite || sendingProp != null) return
        scope.launch {
            sendingProp = prop
            inlineError = null
            val err = onSendCommand(prop, value)
            sendingProp = null
            if (err != null) {
                inlineError = err
                onReject?.invoke()
            } else if (dismissOnSuccess) {
                onDismiss()
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MiColors.CardWhite,
        shape = RoundedCornerShape(26.dp),
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(MiColors.BrandSoft),
                    contentAlignment = Alignment.Center,
                ) {
                    MiDeviceVectorIcon(
                        category = device.category,
                        tint = MiColors.Brand,
                        modifier = Modifier.size(20.dp),
                        deviceNameHint = device.name,
                    )
                }
                Column {
                    Text(device.name, fontSize = 17.sp, fontWeight = FontWeight.Bold, color = MiColors.TextPrimary)
                    Text("$roomName · ${device.humanReadableStatus()}", fontSize = 12.sp, color = MiColors.TextSecondary)
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!canWrite) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MiColors.CardSoft,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "设备当前离线，仅可查看最近同步状态，暂不支持控制。",
                            fontSize = 12.sp,
                            color = MiColors.TextSecondary,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }
                if (sendingProp != null) {
                    Text("正在下发指令…", fontSize = 12.sp, color = MiColors.Brand)
                }
                inlineError?.let { err ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MiColors.DangerSoft,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(err, fontSize = 12.sp, color = MiColors.Danger, modifier = Modifier.padding(10.dp))
                    }
                }
                if (gangs.isNotEmpty()) {
                    // Multi-gang wall switch: prefer custom Mi Home sub-switch names (`propertyLabels`), else 左键/中键/右键
                    gangs.forEach { gangKey ->
                        val gangOn = device.properties[gangKey]?.jsonPrimitive?.booleanOrNullCompat() == true
                        val gangLabel = device.propertyLabels[gangKey]?.takeIf { it.isNotBlank() }
                            ?: switchGangFriendlyLabel(gangKey, gangs.size)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(MiColors.CanvasBg)
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(gangLabel, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = MiColors.TextPrimary)
                            MiSwitch(
                                checked = gangOn,
                                enabled = canWrite && sendingProp == null,
                                onCheckedChange = { next -> dispatchWrite(gangKey, next) },
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = false,
                            enabled = canWrite && sendingProp == null,
                            onClick = { dispatchWrite("on", true) },
                            label = { Text("全部开启", fontSize = 12.sp) },
                        )
                        FilterChip(
                            selected = false,
                            enabled = canWrite && sendingProp == null,
                            onClick = { dispatchWrite("on", false) },
                            label = { Text("全部关闭", fontSize = 12.sp) },
                        )
                    }
                } else if (device.isQuickSwitchable()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(MiColors.CanvasBg)
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("电源开关", fontSize = 15.sp, fontWeight = FontWeight.Medium, color = MiColors.TextPrimary)
                        MiSwitch(
                            checked = powerState,
                            enabled = canWrite && sendingProp == null,
                            onCheckedChange = { next ->
                                val prev = powerState
                                powerState = next
                                dispatchWrite("on", next, onReject = { powerState = prev })
                            },
                        )
                    }
                }

                when (device.category) {
                    DeviceCategory.LIGHT -> {
                        if (hasBrightness) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("亮度调节", fontSize = 13.sp, color = MiColors.TextSecondary)
                                    Text("${brightness.roundToInt()}%", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = MiColors.Brand)
                                }
                                Slider(
                                    value = brightness,
                                    enabled = canWrite && sendingProp == null,
                                    onValueChange = { brightness = it },
                                    onValueChangeFinished = {
                                        dispatchWrite("brightness", brightness.roundToInt(), onReject = { brightness = confirmedBrightness })
                                    },
                                    valueRange = 1f..100f,
                                    colors = SliderDefaults.colors(
                                        thumbColor = MiColors.Brand,
                                        activeTrackColor = MiColors.Brand,
                                    ),
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    listOf("夜灯 15%" to 15, "舒适 50%" to 50, "明亮 100%" to 100).forEach { (label, pct) ->
                                        FilterChip(
                                            selected = brightness.roundToInt() == pct,
                                            enabled = canWrite && sendingProp == null,
                                            onClick = {
                                                val prev = brightness
                                                brightness = pct.toFloat()
                                                dispatchWrite("brightness", pct, onReject = { brightness = prev })
                                            },
                                            label = { Text(label, fontSize = 12.sp) },
                                            colors = FilterChipDefaults.filterChipColors(containerColor = MiColors.CanvasBg),
                                        )
                                    }
                                }
                            }
                        }
                        if (hasColorTemp) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("色温调节", fontSize = 13.sp, color = MiColors.TextSecondary)
                                    Text("${colorTemp.roundToInt()}K", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = MiColors.Brand)
                                }
                                Slider(
                                    value = colorTemp,
                                    enabled = canWrite && sendingProp == null,
                                    onValueChange = { colorTemp = it },
                                    onValueChangeFinished = {
                                        dispatchWrite("color_temp", colorTemp.roundToInt(), onReject = { colorTemp = confirmedColorTemp })
                                    },
                                    valueRange = 2700f..6500f,
                                    colors = SliderDefaults.colors(
                                        thumbColor = MiColors.Brand,
                                        activeTrackColor = MiColors.Brand,
                                    ),
                                )
                            }
                        }
                    }

                    DeviceCategory.AIR_CONDITIONER -> {
                        if (hasTargetTemp) {
                            val hasSavedTemp = device.properties["target_temp"]?.jsonPrimitive?.intOrNull != null
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    if (hasSavedTemp || canWrite) "${targetTemp.roundToInt()}°C" else "目标温度未知",
                                    fontSize = if (hasSavedTemp || canWrite) 36.sp else 20.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (canWrite) MiColors.Brand else MiColors.TextSecondary,
                                )
                                Slider(
                                    value = targetTemp,
                                    enabled = canWrite && sendingProp == null,
                                    onValueChange = { targetTemp = it },
                                    onValueChangeFinished = {
                                        dispatchWrite("target_temp", targetTemp.roundToInt(), onReject = { targetTemp = confirmedTargetTemp })
                                    },
                                    valueRange = 16f..30f,
                                    steps = 13,
                                    colors = SliderDefaults.colors(
                                        thumbColor = MiColors.Brand,
                                        activeTrackColor = MiColors.Brand,
                                    ),
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    listOf(22, 24, 26, 27).forEach { preset ->
                                        FilterChip(
                                            selected = targetTemp.roundToInt() == preset,
                                            enabled = canWrite && sendingProp == null,
                                            onClick = {
                                                val prev = targetTemp
                                                targetTemp = preset.toFloat()
                                                dispatchWrite("target_temp", preset, onReject = { targetTemp = prev })
                                            },
                                            label = { Text("${preset}°C", fontSize = 12.sp) },
                                        )
                                    }
                                }
                            }
                        }
                    }

                    DeviceCategory.CURTAIN -> {
                        if (hasCurtainPos) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("窗帘开合度", fontSize = 13.sp, color = MiColors.TextSecondary)
                                    Text("${curtainPos.roundToInt()}%", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = MiColors.Brand)
                                }
                                Slider(
                                    value = curtainPos,
                                    enabled = canWrite && sendingProp == null,
                                    onValueChange = { curtainPos = it },
                                    onValueChangeFinished = {
                                        dispatchWrite("position", curtainPos.roundToInt(), onReject = { curtainPos = confirmedCurtainPos })
                                    },
                                    valueRange = 0f..100f,
                                    colors = SliderDefaults.colors(thumbColor = MiColors.Brand, activeTrackColor = MiColors.Brand),
                                )
                            }
                        }
                    }

                    DeviceCategory.TELEVISION, DeviceCategory.SPEAKER -> {
                        if (hasVolume) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("音量控制", fontSize = 13.sp, color = MiColors.TextSecondary)
                                    Text("${volume.roundToInt()}", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = MiColors.Brand)
                                }
                                Slider(
                                    value = volume,
                                    enabled = canWrite && sendingProp == null,
                                    onValueChange = { volume = it },
                                    onValueChangeFinished = {
                                        dispatchWrite("volume", volume.roundToInt(), onReject = { volume = confirmedVolume })
                                    },
                                    valueRange = 0f..100f,
                                    colors = SliderDefaults.colors(
                                        thumbColor = MiColors.Brand,
                                        activeTrackColor = MiColors.Brand,
                                    ),
                                )
                            }
                        }
                    }

                    DeviceCategory.LOCK -> {
                        val lockedVal = device.properties["locked"]?.jsonPrimitive?.booleanOrNullCompat()
                        val isCurrentlyLocked = lockedVal != false
                        val canWriteLock = canWrite && (device.writableProperties.isEmpty() || "locked" in device.writableProperties)
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = if (!canWriteLock) MiColors.CardSoft else if (lockedVal == false) MiColors.BrandSoft else MiColors.WarnSoft,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    when {
                                        !canWriteLock && canWrite -> "当前门锁仅支持状态查看，不支持远程开锁或落锁。"
                                        lockedVal == null -> "当前未同步到实时锁舌状态。远程开锁属于高危操作，发起后会进入安全审批队列，需核身放行。"
                                        lockedVal -> "远程开锁属于高危不可逆操作，发起后会进入 120 秒安全审批队列，需核身放行才可执行。"
                                        else -> "当前门锁处于未上锁状态，可立即发起安全落锁。"
                                    },
                                    fontSize = 12.sp,
                                    color = MiColors.TextPrimary,
                                )
                                if (canWriteLock || !canWrite) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        if (isCurrentlyLocked) {
                                            Button(
                                                enabled = canWriteLock && sendingProp == null,
                                                onClick = { dispatchWrite("locked", false, dismissOnSuccess = true) },
                                                colors = ButtonDefaults.buttonColors(
                                                    containerColor = MiColors.Brand,
                                                    contentColor = MiColors.OnBrand,
                                                ),
                                                shape = RoundedCornerShape(12.dp),
                                            ) {
                                                Text("发起开锁审批")
                                            }
                                        } else {
                                            Button(
                                                enabled = canWriteLock && sendingProp == null,
                                                onClick = { dispatchWrite("locked", true, dismissOnSuccess = true) },
                                                colors = ButtonDefaults.buttonColors(
                                                    containerColor = MiColors.Brand,
                                                    contentColor = MiColors.OnBrand,
                                                ),
                                                shape = RoundedCornerShape(12.dp),
                                            ) {
                                                Text("立即上锁")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    else -> {
                        if (gangs.isEmpty()) {
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = MiColors.CanvasBg,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("设备实时状态", fontSize = 12.sp, color = MiColors.TextSecondary)
                                    Text(device.humanReadableStatus(), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = MiColors.TextPrimary)
                                }
                            }
                            if (hasFanLevel) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    listOf("低档" to 0, "中档" to 1, "高档" to 2).forEach { (label, lvl) ->
                                        val curLvl = device.properties["fan_level"]?.jsonPrimitive?.intOrNull
                                        FilterChip(
                                            selected = curLvl == lvl,
                                            enabled = canWrite && sendingProp == null,
                                            onClick = { dispatchWrite("fan_level", lvl) },
                                            label = { Text(label, fontSize = 12.sp) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (device.model.isNotBlank()) {
                    Text(
                        "型号：${device.model}",
                        fontSize = 11.sp,
                        color = MiColors.TextMuted,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("完成", color = MiColors.Brand, fontWeight = FontWeight.SemiBold)
            }
        },
    )
}

/**
 * Crisp custom Compose Canvas vector icons for bottom/rail navigation tabs (filled active / outlined inactive).
 */
@Composable
fun MiNavVectorIcon(
    tabKey: String,
    tint: Color,
    modifier: Modifier = Modifier.size(24.dp),
    filled: Boolean = false,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val sw = Stroke(width = (w * 0.082f).coerceAtLeast(1.6f), cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (tabKey) {
            "HOME" -> {
                if (filled) {
                    val house = Path().apply {
                        moveTo(w * 0.50f, h * 0.14f)
                        lineTo(w * 0.86f, h * 0.46f)
                        lineTo(w * 0.78f, h * 0.46f)
                        lineTo(w * 0.78f, h * 0.84f)
                        lineTo(w * 0.58f, h * 0.84f)
                        lineTo(w * 0.58f, h * 0.60f)
                        lineTo(w * 0.42f, h * 0.60f)
                        lineTo(w * 0.42f, h * 0.84f)
                        lineTo(w * 0.22f, h * 0.84f)
                        lineTo(w * 0.22f, h * 0.46f)
                        lineTo(w * 0.14f, h * 0.46f)
                        close()
                    }
                    drawPath(house, color = tint)
                } else {
                    val roof = Path().apply {
                        moveTo(w * 0.14f, h * 0.48f)
                        lineTo(w * 0.50f, h * 0.16f)
                        lineTo(w * 0.86f, h * 0.48f)
                    }
                    drawPath(roof, color = tint, style = sw)
                    drawRoundRect(
                        color = tint,
                        topLeft = Offset(w * 0.24f, h * 0.44f),
                        size = Size(w * 0.52f, h * 0.40f),
                        cornerRadius = CornerRadius(w * 0.08f, w * 0.08f),
                        style = sw,
                    )
                    drawLine(tint, Offset(w * 0.44f, h * 0.84f), Offset(w * 0.44f, h * 0.62f), strokeWidth = sw.width, cap = StrokeCap.Round)
                    drawLine(tint, Offset(w * 0.56f, h * 0.84f), Offset(w * 0.56f, h * 0.62f), strokeWidth = sw.width, cap = StrokeCap.Round)
                }
            }
            "BUTLER" -> {
                if (filled) {
                    drawRoundRect(
                        color = tint,
                        topLeft = Offset(w * 0.14f, h * 0.18f),
                        size = Size(w * 0.72f, h * 0.52f),
                        cornerRadius = CornerRadius(w * 0.18f, w * 0.18f),
                    )
                    val tail = Path().apply {
                        moveTo(w * 0.28f, h * 0.66f)
                        lineTo(w * 0.20f, h * 0.86f)
                        lineTo(w * 0.46f, h * 0.68f)
                        close()
                    }
                    drawPath(tail, color = tint)
                } else {
                    drawRoundRect(
                        color = tint,
                        topLeft = Offset(w * 0.14f, h * 0.18f),
                        size = Size(w * 0.72f, h * 0.52f),
                        cornerRadius = CornerRadius(w * 0.18f, w * 0.18f),
                        style = sw,
                    )
                    val tail = Path().apply {
                        moveTo(w * 0.30f, h * 0.70f)
                        lineTo(w * 0.22f, h * 0.86f)
                        lineTo(w * 0.46f, h * 0.70f)
                    }
                    drawPath(tail, color = tint, style = sw)
                    drawCircle(tint, radius = w * 0.05f, center = Offset(w * 0.38f, h * 0.44f))
                    drawCircle(tint, radius = w * 0.05f, center = Offset(w * 0.50f, h * 0.44f))
                    drawCircle(tint, radius = w * 0.05f, center = Offset(w * 0.62f, h * 0.44f))
                }
            }
            "SMART" -> {
                val bolt = Path().apply {
                    moveTo(w * 0.56f, h * 0.12f)
                    lineTo(w * 0.22f, h * 0.54f)
                    lineTo(w * 0.48f, h * 0.54f)
                    lineTo(w * 0.42f, h * 0.88f)
                    lineTo(w * 0.78f, h * 0.44f)
                    lineTo(w * 0.52f, h * 0.44f)
                    close()
                }
                if (filled) {
                    drawPath(bolt, color = tint)
                } else {
                    drawPath(bolt, color = tint, style = sw)
                }
            }
            else -> {
                if (filled) {
                    drawCircle(tint, radius = w * 0.17f, center = Offset(w * 0.50f, h * 0.32f))
                    val shoulders = Path().apply {
                        moveTo(w * 0.20f, h * 0.84f)
                        quadraticTo(w * 0.20f, h * 0.56f, w * 0.50f, h * 0.56f)
                        quadraticTo(w * 0.80f, h * 0.56f, w * 0.80f, h * 0.84f)
                        close()
                    }
                    drawPath(shoulders, color = tint)
                } else {
                    drawCircle(tint, radius = w * 0.17f, center = Offset(w * 0.50f, h * 0.32f), style = sw)
                    drawArc(
                        color = tint,
                        startAngle = 200f,
                        sweepAngle = 140f,
                        useCenter = false,
                        topLeft = Offset(w * 0.18f, h * 0.54f),
                        size = Size(w * 0.64f, h * 0.48f),
                        style = sw,
                    )
                }
            }
        }
    }
}
