package com.pixhawk.gcslab.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Design tokens. Deep neutral blacks, translucent "glass" chrome over the live view,
 * one blue accent, and traffic-light status colours.
 */
object GcsColors {
    val Background = Color(0xFF050506)
    val Surface = Color(0xFF141416)       // grouped list background
    val SurfaceHigh = Color(0xFF1F1F23)   // rows / pressed
    val SurfaceTop = Color(0xFF2A2A2F)
    val Outline = Color(0x1FFFFFFF)       // 12 % white hairline
    val Glass = Color(0x8C0A0A0C)         // 55 % black chrome over the live view
    val GlassStrong = Color(0xE60E0E10)
    val Text = Color(0xFFF5F6F8)
    val TextDim = Color(0x99F5F6F8)       // 60 %
    val TextFaint = Color(0x61F5F6F8)     // 38 %
    val Accent = Color(0xFF3D8BFF)
    val AccentSoft = Color(0x333D8BFF)
    val Good = Color(0xFF34C759)
    val Warn = Color(0xFFFFB020)
    val Bad = Color(0xFFFF453A)
    val Sky = Color(0xFF2F6FB5)
    val Ground = Color(0xFF6B4A2B)
    val Mission = Color(0xFFFFB020)
    val Fence = Color(0xFFFF453A)
    val Rally = Color(0xFFBF5AF2)
}

object GcsType {
    /** Big telemetry numbers: light weight, tabular figures so digits don't jump. */
    val Number = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.Light, fontFeatureSettings = "tnum", color = GcsColors.Text)
    val NumberSmall = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.Normal, fontFeatureSettings = "tnum", color = GcsColors.Text)
    val Label = TextStyle(fontSize = 10.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.6.sp, color = GcsColors.TextDim)
    val Caption = TextStyle(fontSize = 12.sp, color = GcsColors.TextDim)
    val Body = TextStyle(fontSize = 14.sp, color = GcsColors.Text)
    val Title = TextStyle(fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = GcsColors.Text)
    val Hero = TextStyle(fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = GcsColors.Text)
}

private val scheme = darkColorScheme(
    primary = GcsColors.Accent,
    onPrimary = Color.White,
    primaryContainer = GcsColors.AccentSoft,
    onPrimaryContainer = GcsColors.Text,
    secondary = GcsColors.Text,
    onSecondary = Color.Black,
    secondaryContainer = GcsColors.SurfaceTop,
    onSecondaryContainer = GcsColors.Text,
    background = GcsColors.Background,
    onBackground = GcsColors.Text,
    surface = GcsColors.Surface,
    onSurface = GcsColors.Text,
    surfaceVariant = GcsColors.SurfaceHigh,
    onSurfaceVariant = GcsColors.TextDim,
    surfaceContainerLowest = GcsColors.Background,
    surfaceContainerLow = GcsColors.Surface,
    surfaceContainer = GcsColors.Surface,
    surfaceContainerHigh = GcsColors.SurfaceHigh,
    surfaceContainerHighest = GcsColors.SurfaceTop,
    outline = Color(0x33FFFFFF),
    outlineVariant = GcsColors.Outline,
    error = GcsColors.Bad,
)

private val shapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun GcsTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = scheme, typography = Typography(), shapes = shapes) {
        // Text outside a Surface would otherwise default to black.
        androidx.compose.runtime.CompositionLocalProvider(
            androidx.compose.material3.LocalContentColor provides GcsColors.Text,
            content = content,
        )
    }
}
