package com.miloco.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

enum class AppThemeMode {
    SYSTEM,
    LIGHT,
    DARK,
}

/**
 * Refined Mi Home (HyperOS) + Google Material 3 tonal palette:
 * - Neutral light/dark canvas with borderless elevated cards (zero 0.8dp hairline noise);
 * - ONE restrained brand accent (`brand`: deep emerald `#006B50` light / mint `#81D8B4` dark);
 * - Error/warning colors reserved strictly for verified safety alarms and actionable errors.
 */
data class MiColorPalette(
    val isDark: Boolean,
    val canvasBg: Color,
    val cardWhite: Color,
    val cardSoft: Color,
    val hairline: Color,
    val brand: Color,
    val onBrand: Color,
    val brandSoft: Color,
    val danger: Color,
    val onDanger: Color,
    val dangerSoft: Color,
    val warn: Color,
    val warnSoft: Color,
    val miGreenSoft: Color,
    val miOrangeSoft: Color,
    val hyperBlueSoft: Color,
    val miRedSoft: Color,
    val miAmberSoft: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val tileOffBg: Color,
    val tileOffIcon: Color,
)

private val LightMiPalette = MiColorPalette(
    isDark = false,
    canvasBg = Color(0xFFF5F6F7),
    cardWhite = Color(0xFFFFFFFF),
    cardSoft = Color(0xFFEFF1F2),
    hairline = Color(0xFFE2E6E3),
    brand = Color(0xFF006B50),
    onBrand = Color(0xFFFFFFFF),
    brandSoft = Color(0xFFDCEFE7),
    danger = Color(0xFFB3261E),
    onDanger = Color(0xFFFFFFFF),
    dangerSoft = Color(0xFFFCECEB),
    warn = Color(0xFF8C5300),
    warnSoft = Color(0xFFFDF3E1),
    miGreenSoft = Color(0xFFDCEFE7),
    miOrangeSoft = Color(0xFFFDF3E1),
    hyperBlueSoft = Color(0xFFE8F0EE),
    miRedSoft = Color(0xFFFCECEB),
    miAmberSoft = Color(0xFFFDF3E1),
    textPrimary = Color(0xFF191C1B),
    textSecondary = Color(0xFF59615E),
    textMuted = Color(0xFF646E69),
    tileOffBg = Color(0xFFEFF1F2),
    tileOffIcon = Color(0xFF59615E),
)

private val DarkMiPalette = MiColorPalette(
    isDark = true,
    canvasBg = Color(0xFF111413),
    cardWhite = Color(0xFF1B201E),
    cardSoft = Color(0xFF272D2A),
    hairline = Color(0xFF2E3532),
    brand = Color(0xFF81D8B4),
    onBrand = Color(0xFF003828),
    brandSoft = Color(0xFF213E33),
    danger = Color(0xFFFFB4AB),
    onDanger = Color(0xFF690005),
    dangerSoft = Color(0xFF421917),
    warn = Color(0xFFF3C376),
    warnSoft = Color(0xFF382A14),
    miGreenSoft = Color(0xFF213E33),
    miOrangeSoft = Color(0xFF382A14),
    hyperBlueSoft = Color(0xFF1F302D),
    miRedSoft = Color(0xFF421917),
    miAmberSoft = Color(0xFF382A14),
    textPrimary = Color(0xFFF0F3F1),
    textSecondary = Color(0xFFBAC3BE),
    textMuted = Color(0xFF9AA49F),
    tileOffBg = Color(0xFF272D2A),
    tileOffIcon = Color(0xFFBAC3BE),
)

val LocalMiPalette = staticCompositionLocalOf { LightMiPalette }

object MiColors {
    // Non-composable constants retained for Canvas/drawScope & legacy compatibility
    val MiGreen = Color(0xFF006B50)
    val MiOrange = Color(0xFF9A5B00)
    val HyperBlue = Color(0xFF006B50)
    val MiRed = Color(0xFFB3261E)
    val MiAmber = Color(0xFF9A5B00)
    val OledBlack = Color(0xFF000000)

    // Primary adaptive semantic tokens (Light + Dark)
    val Brand: Color @Composable @ReadOnlyComposable get() = LocalMiPalette.current.brand
    val OnBrand: Color @Composable @ReadOnlyComposable get() = LocalMiPalette.current.onBrand
    val BrandSoft: Color @Composable @ReadOnlyComposable get() = LocalMiPalette.current.brandSoft
    val Danger: Color @Composable @ReadOnlyComposable get() = LocalMiPalette.current.danger
    val OnDanger: Color @Composable @ReadOnlyComposable get() = LocalMiPalette.current.onDanger
    val DangerSoft: Color @Composable @ReadOnlyComposable get() = LocalMiPalette.current.dangerSoft
    val Warn: Color @Composable @ReadOnlyComposable get() = LocalMiPalette.current.warn
    val WarnSoft: Color @Composable @ReadOnlyComposable get() = LocalMiPalette.current.warnSoft

    val CanvasBg: Color @Composable @ReadOnlyComposable get() = LocalMiPalette.current.canvasBg
    val CardWhite: Color @Composable @ReadOnlyComposable get() = LocalMiPalette.current.cardWhite
    val CardSoft: Color @Composable @ReadOnlyComposable get() = LocalMiPalette.current.cardSoft
    val Hairline: Color @Composable @ReadOnlyComposable get() = LocalMiPalette.current.hairline
    val MiGreenSoft: Color @Composable @ReadOnlyComposable get() = LocalMiPalette.current.miGreenSoft
    val MiOrangeSoft: Color @Composable @ReadOnlyComposable get() = LocalMiPalette.current.miOrangeSoft
    val HyperBlueSoft: Color @Composable @ReadOnlyComposable get() = LocalMiPalette.current.hyperBlueSoft
    val MiRedSoft: Color @Composable @ReadOnlyComposable get() = LocalMiPalette.current.miRedSoft
    val MiAmberSoft: Color @Composable @ReadOnlyComposable get() = LocalMiPalette.current.miAmberSoft
    val TextPrimary: Color @Composable @ReadOnlyComposable get() = LocalMiPalette.current.textPrimary
    val TextSecondary: Color @Composable @ReadOnlyComposable get() = LocalMiPalette.current.textSecondary
    val TextMuted: Color @Composable @ReadOnlyComposable get() = LocalMiPalette.current.textMuted
    val TileOffBg: Color @Composable @ReadOnlyComposable get() = LocalMiPalette.current.tileOffBg
    val TileOffIcon: Color @Composable @ReadOnlyComposable get() = LocalMiPalette.current.tileOffIcon
}

private val MiHomeLightColorScheme = lightColorScheme(
    primary = LightMiPalette.brand,
    onPrimary = LightMiPalette.onBrand,
    primaryContainer = LightMiPalette.brandSoft,
    onPrimaryContainer = Color(0xFF002116),
    secondary = Color(0xFF4C635B),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFCEE9DE),
    onSecondaryContainer = Color(0xFF092019),
    tertiary = Color(0xFF3E6373),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFC2E8FA),
    onTertiaryContainer = Color(0xFF001F29),
    background = LightMiPalette.canvasBg,
    onBackground = LightMiPalette.textPrimary,
    surface = LightMiPalette.cardWhite,
    onSurface = LightMiPalette.textPrimary,
    surfaceVariant = LightMiPalette.cardSoft,
    onSurfaceVariant = LightMiPalette.textSecondary,
    outline = Color(0xFF7B8580),
    outlineVariant = LightMiPalette.hairline,
    error = LightMiPalette.danger,
    onError = LightMiPalette.onDanger,
    errorContainer = LightMiPalette.dangerSoft,
    onErrorContainer = Color(0xFF410E0B),
)

private val MiHomeDarkColorScheme = darkColorScheme(
    primary = DarkMiPalette.brand,
    onPrimary = DarkMiPalette.onBrand,
    primaryContainer = DarkMiPalette.brandSoft,
    onPrimaryContainer = Color(0xFFC3F5DE),
    secondary = Color(0xFFB3CCC1),
    onSecondary = Color(0xFF1F352E),
    secondaryContainer = Color(0xFF354B44),
    onSecondaryContainer = Color(0xFFCEE9DE),
    tertiary = Color(0xFFA6CCDE),
    onTertiary = Color(0xFF093543),
    tertiaryContainer = Color(0xFF264B5B),
    onTertiaryContainer = Color(0xFFC2E8FA),
    background = DarkMiPalette.canvasBg,
    onBackground = DarkMiPalette.textPrimary,
    surface = DarkMiPalette.cardWhite,
    onSurface = DarkMiPalette.textPrimary,
    surfaceVariant = DarkMiPalette.cardSoft,
    onSurfaceVariant = DarkMiPalette.textSecondary,
    outline = Color(0xFF6B7570),
    outlineVariant = DarkMiPalette.hairline,
    error = DarkMiPalette.danger,
    onError = DarkMiPalette.onDanger,
    errorContainer = DarkMiPalette.dangerSoft,
    onErrorContainer = Color(0xFFFFDAD6),
)

private fun buildMiTypography() = Typography(
    headlineMedium = TextStyle(
        fontSize = 26.sp,
        lineHeight = 34.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.sp,
    ),
    headlineSmall = TextStyle(
        fontSize = 22.sp,
        lineHeight = 30.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.sp,
    ),
    titleLarge = TextStyle(
        fontSize = 20.sp,
        lineHeight = 28.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.sp,
    ),
    titleMedium = TextStyle(
        fontSize = 18.sp,
        lineHeight = 26.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.sp,
    ),
    titleSmall = TextStyle(
        fontSize = 16.sp,
        lineHeight = 24.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.sp,
    ),
    bodyLarge = TextStyle(
        fontSize = 16.sp,
        lineHeight = 24.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.sp,
    ),
    bodyMedium = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.sp,
    ),
    bodySmall = TextStyle(
        fontSize = 13.sp,
        lineHeight = 19.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.sp,
    ),
    labelMedium = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.sp,
    ),
    labelSmall = TextStyle(
        fontSize = 11.sp,
        lineHeight = 15.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.sp,
    ),
)

@Composable
fun MiHomeTheme(
    themeMode: AppThemeMode = AppThemeMode.SYSTEM,
    content: @Composable () -> Unit,
) {
    val systemDark = isSystemInDarkTheme()
    val useDark = when (themeMode) {
        AppThemeMode.SYSTEM -> systemDark
        AppThemeMode.LIGHT -> false
        AppThemeMode.DARK -> true
    }
    val palette = if (useDark) DarkMiPalette else LightMiPalette
    val colorScheme = if (useDark) MiHomeDarkColorScheme else MiHomeLightColorScheme

    CompositionLocalProvider(LocalMiPalette provides palette) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = buildMiTypography(),
            content = content,
        )
    }
}
