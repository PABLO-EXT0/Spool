package dev.pabloext0.spool.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import java.util.Locale

object CinemaColors {
    val Ground = Color(0xFF101216)
    val Card = Color(0xFF181B22)
    val Inset = Color(0xFF13161C)
    val Border = Color(0xFF262A34)
    val Text = Color(0xFFF3F1EC)
    val Muted = Color(0xFF989DA8)
    val Gold = Color(0xFFEAB34A)
    val GoldInk = Color(0xFF14120C)
    val Emerald = Color(0xFF34D399)
    val EmeraldBg = Color(0x2910B981)
    val EmeraldBorder = Color(0x5910B981)
    val Sky = Color(0xFF60A5FA)
    val SkyBg = Color(0x293B82F6)
    val Amber = Color(0xFFFBBF24)
    val AmberBg = Color(0x2EF59E0B)
    val AmberBorder = Color(0x66F59E0B)
    val Rose = Color(0xFFF43F5E)
    val RoseBg = Color(0x26F43F5E)
    val StreamBg = Color(0x2494A3B8)
    val StreamText = Color(0xFFCBD5E1)
    val OfflineText = Color(0xFF9CA3AF)
    val OfflineBg = Color(0x299CA3AF)
}

private val CinemaDarkColorScheme = darkColorScheme(
    primary = CinemaColors.Gold,
    onPrimary = CinemaColors.GoldInk,
    primaryContainer = Color(0xFF3B2E12),
    onPrimaryContainer = CinemaColors.Gold,
    secondary = CinemaColors.Emerald,
    onSecondary = Color(0xFF062118),
    secondaryContainer = CinemaColors.EmeraldBg,
    onSecondaryContainer = CinemaColors.Emerald,
    tertiary = CinemaColors.Sky,
    onTertiary = Color(0xFF061521),
    background = CinemaColors.Ground,
    onBackground = CinemaColors.Text,
    surface = CinemaColors.Card,
    onSurface = CinemaColors.Text,
    surfaceVariant = CinemaColors.Inset,
    onSurfaceVariant = CinemaColors.Muted,
    outline = CinemaColors.Border,
    outlineVariant = CinemaColors.Border,
    error = CinemaColors.Rose,
    onError = Color.White,
)

private val CinemaTypography = Typography(
    titleLarge = TextStyle(
        fontSize = 20.sp,
        lineHeight = 26.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.2).sp,
        color = CinemaColors.Text,
    ),
    titleMedium = TextStyle(
        fontSize = 15.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.SemiBold,
        color = CinemaColors.Text,
    ),
    titleSmall = TextStyle(
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.Medium,
        color = CinemaColors.Text,
    ),
    bodyMedium = TextStyle(
        fontSize = 13.sp,
        lineHeight = 18.sp,
        color = CinemaColors.Text,
    ),
    bodySmall = TextStyle(
        fontSize = 11.sp,
        lineHeight = 15.sp,
        color = CinemaColors.Muted,
    ),
    labelMedium = TextStyle(
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.2.sp,
        color = CinemaColors.Muted,
    ),
    labelSmall = TextStyle(
        fontSize = 10.sp,
        lineHeight = 13.sp,
        fontWeight = FontWeight.Medium,
        fontFamily = FontFamily.Monospace,
        fontFeatureSettings = "tnum",
        color = CinemaColors.Muted,
    ),
)

val TabularMono = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontFeatureSettings = "tnum",
)

val TabularSans = TextStyle(
    fontFeatureSettings = "tnum",
)

@Composable
fun CinemaSheetTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = CinemaDarkColorScheme,
        typography = CinemaTypography,
        content = content,
    )
}

fun formatDuration(durationMs: Long?): String {
    if (durationMs == null || durationMs <= 0L) return "--:--"
    val totalSeconds = durationMs / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}

fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    val tb = gb * 1024.0
    return when {
        bytes >= tb -> String.format(Locale.US, "%.2f TB", bytes / tb)
        bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
        bytes >= mb -> String.format(Locale.US, "%.0f MB", bytes / mb)
        bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
        else -> "$bytes B"
    }
}

fun formatResolution(width: Int?, height: Int?): String {
    val h = height ?: return width?.let { "${it}w" } ?: "Video"
    return when {
        h >= 2100 -> "4K"
        h >= 1400 -> "1440p"
        h >= 1000 -> "1080p"
        h >= 700 -> "720p"
        h >= 460 -> "480p"
        else -> "${h}p"
    }
}

fun formatCount(count: Int): String = String.format(Locale.US, "%,d", count)
