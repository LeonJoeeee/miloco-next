package com.miloco.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.cos
import kotlin.math.sin

enum class MiIconGlyph {
    TERMINAL,
    ADD,
    BACK,
    CHEVRON_RIGHT,
    CHEVRON_DOWN,
    REFRESH,
    MIC,
    STOP,
    ARROW_UP,
    PLAY,
    BOLT,
    CLOCK,
    EYE,
    SHIELD,
    SPARKLES,
    HOME_HUB,
    PEOPLE,
    SETTINGS,
    WEATHER,
    HISTORY,
    ALERT,
    CHECK,
    CLOSE,
    LOCATION,
    LINK,
    CHEVRON_UP,
}

/**
 * Uniform 24dp monochrome vector icon library (2dp geometric strokes, zero emoji/Unicode hacks).
 */
@Composable
fun MiVectorIcon(
    glyph: MiIconGlyph,
    tint: Color,
    modifier: Modifier = Modifier.size(24.dp),
    contentDescription: String? = null,
) {
    val semMod = if (contentDescription != null) {
        modifier.semantics { this.contentDescription = contentDescription }
    } else {
        modifier
    }
    Canvas(modifier = semMod) {
        val w = size.width
        val h = size.height
        val sw = (w * 0.082f).coerceAtLeast(1.6f)
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (glyph) {
            MiIconGlyph.TERMINAL -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.12f, h * 0.18f),
                    size = Size(w * 0.76f, h * 0.64f),
                    cornerRadius = CornerRadius(w * 0.12f, w * 0.12f),
                    style = stroke,
                )
                val prompt = Path().apply {
                    moveTo(w * 0.28f, h * 0.39f)
                    lineTo(w * 0.42f, h * 0.50f)
                    lineTo(w * 0.28f, h * 0.61f)
                }
                drawPath(prompt, color = tint, style = stroke)
                drawLine(tint, Offset(w * 0.50f, h * 0.61f), Offset(w * 0.70f, h * 0.61f), strokeWidth = sw, cap = StrokeCap.Round)
            }
            MiIconGlyph.ADD -> {
                drawLine(tint, Offset(w * 0.50f, h * 0.20f), Offset(w * 0.50f, h * 0.80f), strokeWidth = sw, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.20f, h * 0.50f), Offset(w * 0.80f, h * 0.50f), strokeWidth = sw, cap = StrokeCap.Round)
            }
            MiIconGlyph.BACK -> {
                drawLine(tint, Offset(w * 0.22f, h * 0.50f), Offset(w * 0.80f, h * 0.50f), strokeWidth = sw, cap = StrokeCap.Round)
                val head = Path().apply {
                    moveTo(w * 0.45f, h * 0.25f)
                    lineTo(w * 0.20f, h * 0.50f)
                    lineTo(w * 0.45f, h * 0.75f)
                }
                drawPath(head, color = tint, style = stroke)
            }
            MiIconGlyph.CHEVRON_RIGHT -> {
                val p = Path().apply {
                    moveTo(w * 0.38f, h * 0.24f)
                    lineTo(w * 0.64f, h * 0.50f)
                    lineTo(w * 0.38f, h * 0.76f)
                }
                drawPath(p, color = tint, style = stroke)
            }
            MiIconGlyph.CHEVRON_DOWN -> {
                val p = Path().apply {
                    moveTo(w * 0.26f, h * 0.38f)
                    lineTo(w * 0.50f, h * 0.64f)
                    lineTo(w * 0.74f, h * 0.38f)
                }
                drawPath(p, color = tint, style = stroke)
            }
            MiIconGlyph.REFRESH -> {
                drawArc(
                    color = tint,
                    startAngle = -30f,
                    sweepAngle = 295f,
                    useCenter = false,
                    topLeft = Offset(w * 0.18f, h * 0.18f),
                    size = Size(w * 0.64f, h * 0.64f),
                    style = stroke,
                )
                val arrow = Path().apply {
                    moveTo(w * 0.56f, h * 0.14f)
                    lineTo(w * 0.78f, h * 0.24f)
                    lineTo(w * 0.64f, h * 0.42f)
                }
                drawPath(arrow, color = tint, style = stroke)
            }
            MiIconGlyph.MIC -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.36f, h * 0.14f),
                    size = Size(w * 0.28f, h * 0.44f),
                    cornerRadius = CornerRadius(w * 0.14f, w * 0.14f),
                    style = stroke,
                )
                drawArc(
                    color = tint,
                    startAngle = 0f,
                    sweepAngle = 180f,
                    useCenter = false,
                    topLeft = Offset(w * 0.24f, h * 0.32f),
                    size = Size(w * 0.52f, h * 0.40f),
                    style = stroke,
                )
                drawLine(tint, Offset(w * 0.50f, h * 0.72f), Offset(w * 0.50f, h * 0.86f), strokeWidth = sw, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.36f, h * 0.86f), Offset(w * 0.64f, h * 0.86f), strokeWidth = sw, cap = StrokeCap.Round)
            }
            MiIconGlyph.STOP -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.26f, h * 0.26f),
                    size = Size(w * 0.48f, h * 0.48f),
                    cornerRadius = CornerRadius(w * 0.10f, w * 0.10f),
                    style = Fill,
                )
            }
            MiIconGlyph.ARROW_UP -> {
                drawLine(tint, Offset(w * 0.50f, h * 0.78f), Offset(w * 0.50f, h * 0.24f), strokeWidth = sw * 1.1f, cap = StrokeCap.Round)
                val head = Path().apply {
                    moveTo(w * 0.26f, h * 0.46f)
                    lineTo(w * 0.50f, h * 0.22f)
                    lineTo(w * 0.74f, h * 0.46f)
                }
                drawPath(head, color = tint, style = Stroke(width = sw * 1.1f, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
            MiIconGlyph.PLAY -> {
                val tri = Path().apply {
                    moveTo(w * 0.34f, h * 0.24f)
                    lineTo(w * 0.76f, h * 0.50f)
                    lineTo(w * 0.34f, h * 0.76f)
                    close()
                }
                drawPath(tri, color = tint, style = Fill)
            }
            MiIconGlyph.BOLT -> {
                val bolt = Path().apply {
                    moveTo(w * 0.55f, h * 0.14f)
                    lineTo(w * 0.24f, h * 0.54f)
                    lineTo(w * 0.48f, h * 0.54f)
                    lineTo(w * 0.43f, h * 0.86f)
                    lineTo(w * 0.76f, h * 0.44f)
                    lineTo(w * 0.52f, h * 0.44f)
                    close()
                }
                drawPath(bolt, color = tint, style = stroke)
            }
            MiIconGlyph.CLOCK -> {
                drawCircle(color = tint, radius = w * 0.36f, center = Offset(w * 0.50f, h * 0.50f), style = stroke)
                drawLine(tint, Offset(w * 0.50f, h * 0.50f), Offset(w * 0.50f, h * 0.30f), strokeWidth = sw, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.50f, h * 0.50f), Offset(w * 0.64f, h * 0.58f), strokeWidth = sw, cap = StrokeCap.Round)
            }
            MiIconGlyph.EYE -> {
                val eye = Path().apply {
                    moveTo(w * 0.12f, h * 0.50f)
                    quadraticTo(w * 0.50f, h * 0.16f, w * 0.88f, h * 0.50f)
                    quadraticTo(w * 0.50f, h * 0.84f, w * 0.12f, h * 0.50f)
                    close()
                }
                drawPath(eye, color = tint, style = stroke)
                drawCircle(color = tint, radius = w * 0.12f, center = Offset(w * 0.50f, h * 0.50f), style = stroke)
            }
            MiIconGlyph.SHIELD -> {
                val shield = Path().apply {
                    moveTo(w * 0.50f, h * 0.14f)
                    lineTo(w * 0.82f, h * 0.26f)
                    lineTo(w * 0.82f, h * 0.50f)
                    quadraticTo(w * 0.82f, h * 0.74f, w * 0.50f, h * 0.86f)
                    quadraticTo(w * 0.18f, h * 0.74f, w * 0.18f, h * 0.50f)
                    lineTo(w * 0.18f, h * 0.26f)
                    close()
                }
                drawPath(shield, color = tint, style = stroke)
            }
            MiIconGlyph.SPARKLES -> {
                val star = Path().apply {
                    moveTo(w * 0.50f, h * 0.14f)
                    quadraticTo(w * 0.54f, h * 0.46f, w * 0.86f, h * 0.50f)
                    quadraticTo(w * 0.54f, h * 0.54f, w * 0.50f, h * 0.86f)
                    quadraticTo(w * 0.46f, h * 0.54f, w * 0.14f, h * 0.50f)
                    quadraticTo(w * 0.46f, h * 0.46f, w * 0.50f, h * 0.14f)
                    close()
                }
                drawPath(star, color = tint, style = stroke)
            }
            MiIconGlyph.HOME_HUB -> {
                val roof = Path().apply {
                    moveTo(w * 0.14f, h * 0.48f)
                    lineTo(w * 0.50f, h * 0.16f)
                    lineTo(w * 0.86f, h * 0.48f)
                }
                drawPath(roof, color = tint, style = stroke)
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.24f, h * 0.44f),
                    size = Size(w * 0.52f, h * 0.40f),
                    cornerRadius = CornerRadius(w * 0.08f, w * 0.08f),
                    style = stroke,
                )
            }
            MiIconGlyph.PEOPLE -> {
                drawCircle(color = tint, radius = w * 0.14f, center = Offset(w * 0.36f, h * 0.34f), style = stroke)
                drawArc(
                    color = tint,
                    startAngle = 195f,
                    sweepAngle = 150f,
                    useCenter = false,
                    topLeft = Offset(w * 0.10f, h * 0.56f),
                    size = Size(w * 0.52f, h * 0.40f),
                    style = stroke,
                )
                drawCircle(color = tint, radius = w * 0.11f, center = Offset(w * 0.72f, h * 0.38f), style = stroke)
                drawArc(
                    color = tint,
                    startAngle = 230f,
                    sweepAngle = 110f,
                    useCenter = false,
                    topLeft = Offset(w * 0.54f, h * 0.58f),
                    size = Size(w * 0.36f, h * 0.34f),
                    style = stroke,
                )
            }
            MiIconGlyph.SETTINGS -> {
                drawCircle(color = tint, radius = w * 0.16f, center = Offset(w * 0.50f, h * 0.50f), style = stroke)
                drawCircle(color = tint, radius = w * 0.31f, center = Offset(w * 0.50f, h * 0.50f), style = stroke)
                for (deg in listOf(0.0, 45.0, 90.0, 135.0, 180.0, 225.0, 270.0, 315.0)) {
                    val rad = Math.toRadians(deg)
                    val sx = w * 0.50f + cos(rad).toFloat() * w * 0.32f
                    val sy = h * 0.50f + sin(rad).toFloat() * h * 0.32f
                    val ex = w * 0.50f + cos(rad).toFloat() * w * 0.40f
                    val ey = h * 0.50f + sin(rad).toFloat() * h * 0.40f
                    drawLine(tint, Offset(sx, sy), Offset(ex, ey), strokeWidth = sw, cap = StrokeCap.Round)
                }
            }
            MiIconGlyph.WEATHER -> {
                drawArc(
                    color = tint,
                    startAngle = 180f,
                    sweepAngle = 180f,
                    useCenter = false,
                    topLeft = Offset(w * 0.26f, h * 0.28f),
                    size = Size(w * 0.42f, h * 0.42f),
                    style = stroke,
                )
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.16f, h * 0.48f),
                    size = Size(w * 0.68f, h * 0.28f),
                    cornerRadius = CornerRadius(w * 0.14f, w * 0.14f),
                    style = stroke,
                )
            }
            MiIconGlyph.HISTORY -> {
                drawArc(
                    color = tint,
                    startAngle = -140f,
                    sweepAngle = 300f,
                    useCenter = false,
                    topLeft = Offset(w * 0.16f, h * 0.16f),
                    size = Size(w * 0.68f, h * 0.68f),
                    style = stroke,
                )
                val arrow = Path().apply {
                    moveTo(w * 0.16f, h * 0.20f)
                    lineTo(w * 0.18f, h * 0.38f)
                    lineTo(w * 0.36f, h * 0.34f)
                }
                drawPath(arrow, color = tint, style = stroke)
                drawLine(tint, Offset(w * 0.50f, h * 0.34f), Offset(w * 0.50f, h * 0.52f), strokeWidth = sw, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.50f, h * 0.52f), Offset(w * 0.64f, h * 0.60f), strokeWidth = sw, cap = StrokeCap.Round)
            }
            MiIconGlyph.ALERT -> {
                val tri = Path().apply {
                    moveTo(w * 0.50f, h * 0.16f)
                    lineTo(w * 0.86f, h * 0.82f)
                    lineTo(w * 0.14f, h * 0.82f)
                    close()
                }
                drawPath(tri, color = tint, style = stroke)
                drawLine(tint, Offset(w * 0.50f, h * 0.40f), Offset(w * 0.50f, h * 0.60f), strokeWidth = sw, cap = StrokeCap.Round)
                drawCircle(tint, radius = w * 0.045f, center = Offset(w * 0.50f, h * 0.71f))
            }
            MiIconGlyph.CHECK -> {
                val p = Path().apply {
                    moveTo(w * 0.22f, h * 0.52f)
                    lineTo(w * 0.42f, h * 0.72f)
                    lineTo(w * 0.78f, h * 0.30f)
                }
                drawPath(p, color = tint, style = stroke)
            }
            MiIconGlyph.CLOSE -> {
                drawLine(tint, Offset(w * 0.24f, h * 0.24f), Offset(w * 0.76f, h * 0.76f), strokeWidth = sw, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.76f, h * 0.24f), Offset(w * 0.24f, h * 0.76f), strokeWidth = sw, cap = StrokeCap.Round)
            }
            MiIconGlyph.LOCATION -> {
                val pin = Path().apply {
                    moveTo(w * 0.50f, h * 0.86f)
                    quadraticTo(w * 0.20f, h * 0.58f, w * 0.20f, h * 0.40f)
                    quadraticTo(w * 0.20f, h * 0.16f, w * 0.50f, h * 0.16f)
                    quadraticTo(w * 0.80f, h * 0.16f, w * 0.80f, h * 0.40f)
                    quadraticTo(w * 0.80f, h * 0.58f, w * 0.50f, h * 0.86f)
                    close()
                }
                drawPath(pin, color = tint, style = stroke)
                drawCircle(color = tint, radius = w * 0.10f, center = Offset(w * 0.50f, h * 0.40f), style = stroke)
            }
            MiIconGlyph.LINK -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.14f, h * 0.34f),
                    size = Size(w * 0.34f, h * 0.32f),
                    cornerRadius = CornerRadius(w * 0.16f, w * 0.16f),
                    style = stroke,
                )
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.52f, h * 0.34f),
                    size = Size(w * 0.34f, h * 0.32f),
                    cornerRadius = CornerRadius(w * 0.16f, w * 0.16f),
                    style = stroke,
                )
                drawLine(tint, Offset(w * 0.38f, h * 0.50f), Offset(w * 0.62f, h * 0.50f), strokeWidth = sw, cap = StrokeCap.Round)
            }
            MiIconGlyph.CHEVRON_UP -> {
                val p = Path().apply {
                    moveTo(w * 0.26f, h * 0.62f)
                    lineTo(w * 0.50f, h * 0.36f)
                    lineTo(w * 0.74f, h * 0.62f)
                }
                drawPath(p, color = tint, style = stroke)
            }
        }
    }
}

/**
 * 48x48dp accessible monochrome icon action button (borderless, crisp ripple).
 */
@Composable
fun MiIconActionButton(
    glyph: MiIconGlyph,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = MiColors.TextPrimary,
    iconSize: Dp = 24.dp,
    badgeDotColor: Color? = null,
    enabled: Boolean = true,
) {
    Box(
        modifier = modifier
            .size(48.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        MiVectorIcon(
            glyph = glyph,
            tint = if (enabled) tint else MiColors.TextMuted,
            modifier = Modifier.size(iconSize),
            contentDescription = contentDescription,
        )
        if (badgeDotColor != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 10.dp, end = 10.dp)
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(badgeDotColor),
            )
        }
    }
}

/**
 * Borderless elevated Mi Home / Material 3 surface card (no 0.8dp hairline noise).
 */
@Composable
fun MiGroupCard(
    modifier: Modifier = Modifier,
    shape: RoundedCornerShape = RoundedCornerShape(20.dp),
    containerColor: Color = MiColors.CardWhite,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        color = containerColor,
        shadowElevation = 0.dp,
    ) {
        Column(modifier = Modifier.fillMaxWidth(), content = content)
    }
}

/**
 * Subtle inset hairline divider starting from text alignment (or 16dp when iconless).
 */
@Composable
fun MiInsetDivider(
    startIndent: Dp = 56.dp,
    endIndent: Dp = 16.dp,
) {
    HorizontalDivider(
        modifier = Modifier.padding(start = startIndent, end = endIndent),
        thickness = 0.8.dp,
        color = MiColors.Hairline,
    )
}

@Composable
fun MiSectionLabel(
    text: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            fontSize = 13.sp,
            lineHeight = 18.sp,
            fontWeight = FontWeight.Medium,
            color = MiColors.TextSecondary,
        )
        trailing?.invoke()
    }
}

/**
 * Unified HyperOS / Material 3 settings & automation list row:
 * [24dp monochrome icon] --16dp-- [Column(weight=1f): 16sp title + optional 13sp subtitle] -- [trailing or ChevronRight]
 * Guaranteed min height 56dp (single-line) / 72dp (with subtitle), zero cramped badges!
 */
@Composable
fun MiListRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    leadingGlyph: MiIconGlyph? = null,
    leadingTint: Color = MiColors.TextSecondary,
    trailingText: String? = null,
    trailingTextColor: Color = MiColors.TextSecondary,
    showChevron: Boolean = true,
    trailingContent: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    val minH = if (subtitle.isNullOrBlank()) 56.dp else 72.dp
    val clickMod = if (onClick != null) modifier.clickable(onClick = onClick) else modifier
    Row(
        modifier = clickMod
            .fillMaxWidth()
            .defaultMinSize(minHeight = minH)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leadingGlyph != null) {
            MiVectorIcon(
                glyph = leadingGlyph,
                tint = leadingTint,
                modifier = Modifier.size(24.dp),
            )
            Spacer(modifier = Modifier.width(16.dp))
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                fontSize = 16.sp,
                lineHeight = 22.sp,
                fontWeight = FontWeight.Medium,
                color = MiColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = MiColors.TextSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (trailingContent != null) {
            Spacer(modifier = Modifier.width(12.dp))
            trailingContent()
        } else {
            if (!trailingText.isNullOrBlank()) {
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = trailingText,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = trailingTextColor,
                    maxLines = 1,
                    softWrap = false,
                )
            }
            if (showChevron) {
                Spacer(modifier = Modifier.width(6.dp))
                MiVectorIcon(
                    glyph = MiIconGlyph.CHEVRON_RIGHT,
                    tint = MiColors.TextMuted,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

/**
 * Clean 48dp text-only underline tab strip (HyperOS / Material 3 style — zero boxed FilterChip borders).
 */
@Composable
fun MiUnderlineTabRow(
    labels: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    scrollable: Boolean = true,
) {
    val rowMod = if (scrollable) {
        modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
    } else {
        modifier.fillMaxWidth()
    }
    Row(
        modifier = rowMod
            .height(48.dp)
            .selectableGroup(),
        horizontalArrangement = if (scrollable) Arrangement.spacedBy(20.dp) else Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        labels.forEachIndexed { idx, label ->
            val selected = idx == selectedIndex
            Column(
                modifier = (if (scrollable) Modifier else Modifier.weight(1f))
                    .height(48.dp)
                    .selectable(selected = selected, role = Role.Tab, onClick = { onSelect(idx) })
                    .padding(horizontal = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = label,
                    fontSize = 15.sp,
                    lineHeight = 20.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (selected) MiColors.TextPrimary else MiColors.TextSecondary,
                    maxLines = 1,
                    softWrap = false,
                )
                Box(
                    modifier = Modifier
                        .width(20.dp)
                        .height(2.5.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (selected) MiColors.Brand else Color.Transparent),
                )
            }
        }
    }
}

/**
 * Clean 64dp bottom navigation bar (no oversized green indicator capsules — crisp filled vs outlined monochrome vector icons).
 */
@Composable
fun MiBottomNavigationBar(
    items: List<Pair<String, String>>, // tabKey to title
    selectedKey: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MiColors.CardWhite,
        shadowElevation = 0.dp,
    ) {
        Column {
            HorizontalDivider(thickness = 0.6.dp, color = MiColors.Hairline)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .height(64.dp)
                    .selectableGroup(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                items.forEach { (key, title) ->
                    val selected = key == selectedKey
                    val tint = if (selected) MiColors.Brand else MiColors.TextSecondary
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .height(64.dp)
                            .selectable(selected = selected, role = Role.Tab) { onSelect(key) },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        MiNavVectorIcon(
                            tabKey = key,
                            tint = tint,
                            filled = selected,
                            modifier = Modifier.size(24.dp),
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = title,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = tint,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun CapabilityBadgeChip(label: String, active: Boolean, warn: Boolean = false) {
    val bg = when {
        warn -> MiColors.WarnSoft
        active -> MiColors.BrandSoft
        else -> MiColors.CardSoft
    }
    val fg = when {
        warn -> MiColors.Warn
        active -> MiColors.Brand
        else -> MiColors.TextSecondary
    }
    Surface(shape = RoundedCornerShape(8.dp), color = bg) {
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            color = fg,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

/**
 * Accessible radio selection row for ModalBottomSheet option pickers:
 * full-row selectable with Role.RadioButton, crisp title + 1-line consequence subtitle + Brand checkmark.
 */
@Composable
fun MiRadioRow(
    title: String,
    selected: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    enabled: Boolean = true,
) {
    val minH = if (subtitle.isNullOrBlank()) 56.dp else 68.dp
    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = minH)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                fontSize = 16.sp,
                lineHeight = 22.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = when {
                    !enabled -> MiColors.TextMuted
                    selected -> MiColors.Brand
                    else -> MiColors.TextPrimary
                },
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = MiColors.TextSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (selected) {
            Spacer(Modifier.width(12.dp))
            MiVectorIcon(
                glyph = MiIconGlyph.CHECK,
                tint = MiColors.Brand,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

/**
 * High-contrast neutral Xiaomi HyperOS / Material 3 Switch:
 * Eliminates default M3 lavender tint and guarantees >= 3:1 clear visual affordance
 * between enabled-off and disabled-off states in BOTH Light and Dark modes.
 */
@Composable
fun MiSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val isDark = LocalMiPalette.current.isDark
    val uncheckedTrack = if (isDark) Color(0xFF2B312E) else Color(0xFFE3E7E5)
    val uncheckedBorder = if (isDark) Color(0xFF8B9590) else Color(0xFF6B7570)
    val uncheckedThumb = if (isDark) Color(0xFFD0D8D4) else Color(0xFF4D5652)
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        enabled = enabled,
        modifier = modifier,
        colors = SwitchDefaults.colors(
            checkedThumbColor = MiColors.OnBrand,
            checkedTrackColor = MiColors.Brand,
            checkedBorderColor = MiColors.Brand,
            uncheckedThumbColor = uncheckedThumb,
            uncheckedTrackColor = uncheckedTrack,
            uncheckedBorderColor = uncheckedBorder,
            disabledCheckedTrackColor = MiColors.Brand.copy(alpha = 0.38f),
            disabledCheckedThumbColor = MiColors.OnBrand.copy(alpha = 0.7f),
            disabledUncheckedTrackColor = uncheckedTrack.copy(alpha = 0.45f),
            disabledUncheckedBorderColor = uncheckedBorder.copy(alpha = 0.35f),
            disabledUncheckedThumbColor = uncheckedThumb.copy(alpha = 0.40f),
        ),
    )
}
