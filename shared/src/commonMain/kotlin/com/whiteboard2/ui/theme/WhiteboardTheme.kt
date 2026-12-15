package com.whiteboard2.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Immutable
data class WhiteboardExtendedColors(
    val isDark: Boolean,
    val textHeading: Color,
    val textMuted: Color,
    val textFaint: Color,
    val borderDivider: Color,
    val accentSoft: Color,
    val accentBorder: Color,
    val success: Color,
    val successText: Color,
    val successSoft: Color,
    val successBorder: Color,
    val warning: Color,
    val warningText: Color,
    val warningSoft: Color,
    val warningBorder: Color,
    val danger: Color,
    val dangerText: Color,
    val dangerSoft: Color,
    val dangerBorder: Color,
    val info: Color,
    val infoText: Color,
    val infoSoft: Color,
    val infoBorder: Color,
    val whiteboardCanvasBgArgb: Int,
    val whiteboardGridArgb: Int,
    val whiteboardDefaultInkArgb: Int,
)

val WhiteboardDarkColorScheme: ColorScheme = darkColorScheme(
    primary = Color(0xFFE85D75),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFA51C30),
    onPrimaryContainer = Color(0xFFFFFFFF),
    secondary = Color(0xFF7AA2CC),
    onSecondary = Color(0xFF111214),
    secondaryContainer = Color(0xFF23262D),
    onSecondaryContainer = Color(0xFFA5C4E5),
    tertiary = Color(0xFF4ADE80),
    onTertiary = Color(0xFF111214),
    tertiaryContainer = Color(0xFF203229),
    onTertiaryContainer = Color(0xFF86EFAC),
    error = Color(0xFFF87171),
    onError = Color(0xFF111214),
    errorContainer = Color(0xFF33262B),
    onErrorContainer = Color(0xFFFCA5A5),
    background = Color(0xFF16181C),
    onBackground = Color(0xFFECEEF2),
    surface = Color(0xFF16181C),
    onSurface = Color(0xFFECEEF2),
    surfaceVariant = Color(0xFF1B1D22),
    onSurfaceVariant = Color(0xFF9DA4B0),
    surfaceContainerLowest = Color(0xFF111214),
    surfaceContainerLow = Color(0xFF121417),
    surfaceContainer = Color(0xFF1B1D22),
    surfaceContainerHigh = Color(0xFF23262D),
    surfaceContainerHighest = Color(0xFF282C34),
    outline = Color(0xFF3A404C),
    outlineVariant = Color(0xFF282C34),
    inverseSurface = Color(0xFFECEEF2),
    inverseOnSurface = Color(0xFF16181C),
    inversePrimary = Color(0xFFA51C30),
    scrim = Color(0xFF000000),
)

val WhiteboardLightColorScheme: ColorScheme = lightColorScheme(
    primary = Color(0xFFA51C30),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFF8ECEE),
    onPrimaryContainer = Color(0xFF8B1728),
    secondary = Color(0xFF4F7396),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFF2F7FA),
    onSecondaryContainer = Color(0xFF35516B),
    tertiary = Color(0xFF2D6A4F),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFE8F2EA),
    onTertiaryContainer = Color(0xFF24553F),
    error = Color(0xFFC53030),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFEF2F2),
    onErrorContainer = Color(0xFF9B2C2C),
    background = Color(0xFFFFFFFF),
    onBackground = Color(0xFF1A1A2E),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF1A1A2E),
    surfaceVariant = Color(0xFFF8F9FA),
    onSurfaceVariant = Color(0xFF495057),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF8F9FA),
    surfaceContainer = Color(0xFFF3F4F6),
    surfaceContainerHigh = Color(0xFFF2F4F8),
    surfaceContainerHighest = Color(0xFFEFF1F4),
    outline = Color(0xFFCFD6DF),
    outlineVariant = Color(0xFFE5E7EB),
    inverseSurface = Color(0xFF1A1A2E),
    inverseOnSurface = Color(0xFFF8F9FA),
    inversePrimary = Color(0xFFE85D75),
    scrim = Color(0xFF000000),
)

val DarkWhiteboardExtendedColors = WhiteboardExtendedColors(
    isDark = true,
    textHeading = Color(0xFFF4F6F9),
    textMuted = Color(0xFF6E7582),
    textFaint = Color(0xFF525864),
    borderDivider = Color(0xFF22262E),
    accentSoft = Color(0x21E85D75),
    accentBorder = Color(0x5CE85D75),
    success = Color(0xFF4ADE80),
    successText = Color(0xFF86EFAC),
    successSoft = Color(0x1C4ADE80),
    successBorder = Color(0x4D4ADE80),
    warning = Color(0xFFD4A017),
    warningText = Color(0xFFF0C966),
    warningSoft = Color(0x1FD4A017),
    warningBorder = Color(0x57D4A017),
    danger = Color(0xFFF87171),
    dangerText = Color(0xFFFCA5A5),
    dangerSoft = Color(0x1CF87171),
    dangerBorder = Color(0x57F87171),
    info = Color(0xFF7AA2CC),
    infoText = Color(0xFFA5C4E5),
    infoSoft = Color(0x216B8CAE),
    infoBorder = Color(0x576B8CAE),
    whiteboardCanvasBgArgb = 0xFF16181C.toInt(),
    whiteboardGridArgb = 0x26ECEEF2,
    whiteboardDefaultInkArgb = 0xFFECEEF2.toInt(),
)

val LightWhiteboardExtendedColors = WhiteboardExtendedColors(
    isDark = false,
    textHeading = Color(0xFF161C2D),
    textMuted = Color(0xFF6C757D),
    textFaint = Color(0xFF94A3B8),
    borderDivider = Color(0xFFECEEF2),
    accentSoft = Color(0x14A51C30),
    accentBorder = Color(0x47A51C30),
    success = Color(0xFF2D6A4F),
    successText = Color(0xFF24553F),
    successSoft = Color(0xFFE8F2EA),
    successBorder = Color(0x594A7C59),
    warning = Color(0xFFB8860B),
    warningText = Color(0xFF8A6508),
    warningSoft = Color(0xFFFDF8E6),
    warningBorder = Color(0x59B8860B),
    danger = Color(0xFFC53030),
    dangerText = Color(0xFF9B2C2C),
    dangerSoft = Color(0xFFFEF2F2),
    dangerBorder = Color(0x52C53030),
    info = Color(0xFF4F7396),
    infoText = Color(0xFF35516B),
    infoSoft = Color(0xFFF2F7FA),
    infoBorder = Color(0x524F7396),
    whiteboardCanvasBgArgb = 0xFFFFFFFF.toInt(),
    whiteboardGridArgb = 0x241A1A2E,
    whiteboardDefaultInkArgb = 0xFF1A1A2E.toInt(),
)

val LocalWhiteboardColors = staticCompositionLocalOf { DarkWhiteboardExtendedColors }

val WhiteboardTypography = Typography(
    displaySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 32.sp,
        lineHeight = 40.sp,
        letterSpacing = (-0.25).sp,
    ),
    headlineLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 28.sp,
        lineHeight = 36.sp,
        letterSpacing = (-0.2).sp,
    ),
    headlineMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 24.sp,
        lineHeight = 32.sp,
        letterSpacing = (-0.15).sp,
    ),
    headlineSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 28.sp,
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 19.sp,
        lineHeight = 26.sp,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.1.sp,
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.1.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 24.sp,
        letterSpacing = 0.15.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.15.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.25.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.1.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.4.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.4.sp,
    ),
)

val WhiteboardShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun WhiteboardTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit,
) {
    val colorScheme = if (darkTheme) WhiteboardDarkColorScheme else WhiteboardLightColorScheme
    val extendedColors = if (darkTheme) DarkWhiteboardExtendedColors else LightWhiteboardExtendedColors

    CompositionLocalProvider(LocalWhiteboardColors provides extendedColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = WhiteboardTypography,
            shapes = WhiteboardShapes,
            content = content,
        )
    }
}
