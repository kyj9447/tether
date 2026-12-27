package dev.tether.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val Light = lightColorScheme(
    primary = Color(0xFF0F766E), onPrimary = Color.White, primaryContainer = Color(0xFFD5EFEB), onPrimaryContainer = Color(0xFF06423D),
    secondary = Color(0xFF52615F), onSecondary = Color.White, secondaryContainer = Color(0xFFE6ECEB), onSecondaryContainer = Color(0xFF26302F),
    tertiary = Color(0xFF9A5B13), onTertiary = Color.White, tertiaryContainer = Color(0xFFFBE8CF), onTertiaryContainer = Color(0xFF4F2D05),
    background = Color(0xFFFAFBFB), onBackground = Color(0xFF171B1B), surface = Color(0xFFFAFBFB), onSurface = Color(0xFF171B1B),
    surfaceVariant = Color(0xFFEBEFEE), onSurfaceVariant = Color(0xFF55605F), outline = Color(0xFF8A9695), outlineVariant = Color(0xFFDDE3E2),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFF4F6F6), surfaceContainer = Color(0xFFEFF2F2), surfaceContainerHigh = Color(0xFFE9EDED), surfaceContainerHighest = Color(0xFFE3E8E7),
    error = Color(0xFFB3261E), onError = Color.White, errorContainer = Color(0xFFFBE3E1), onErrorContainer = Color(0xFF5C120D),
)
private val Dark = darkColorScheme(
    primary = Color(0xFF5CCDBB), onPrimary = Color(0xFF00332D), primaryContainer = Color(0xFF13443E), onPrimaryContainer = Color(0xFFBDEFE6),
    secondary = Color(0xFFB4C4C2), onSecondary = Color(0xFF1F2B2A), secondaryContainer = Color(0xFF2B3533), onSecondaryContainer = Color(0xFFD6E1DF),
    tertiary = Color(0xFFF0B877), onTertiary = Color(0xFF442600), tertiaryContainer = Color(0xFF4A3316), onTertiaryContainer = Color(0xFFFBDDB8),
    background = Color(0xFF111415), onBackground = Color(0xFFE4E8E8), surface = Color(0xFF111415), onSurface = Color(0xFFE4E8E8),
    surfaceVariant = Color(0xFF252B2B), onSurfaceVariant = Color(0xFFA9B5B3), outline = Color(0xFF727E7D), outlineVariant = Color(0xFF2E3535),
    surfaceContainerLowest = Color(0xFF0C0F0F), surfaceContainerLow = Color(0xFF171B1C), surfaceContainer = Color(0xFF1B2021), surfaceContainerHigh = Color(0xFF222829), surfaceContainerHighest = Color(0xFF2A3131),
    error = Color(0xFFF2A9A2), onError = Color(0xFF58130E), errorContainer = Color(0xFF55201B), onErrorContainer = Color(0xFFFADAD7),
)

data class ExtraColors(val add: Color, val addText: Color, val remove: Color, val removeText: Color, val ok: Color)
val LocalExtra = staticCompositionLocalOf { ExtraColors(Color(0xFFDDF4E4), Color(0xFF12602D), Color(0xFFFBE3E1), Color(0xFF8C1D16), Color(0xFF1B7F3F)) }

val Mono = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.5.sp, lineHeight = 18.sp)

@Composable
fun TetherTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val base = Typography()
    val type = base.copy(
        titleLarge = base.titleLarge.copy(fontSize = 19.sp, fontWeight = FontWeight.SemiBold),
        titleMedium = base.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        bodyLarge = base.bodyLarge.copy(fontSize = 16.sp, lineHeight = 25.sp, letterSpacing = 0.sp),
        bodyMedium = base.bodyMedium.copy(lineHeight = 21.sp, letterSpacing = 0.sp),
        bodySmall = base.bodySmall.copy(fontSize = 12.5.sp, lineHeight = 18.sp, letterSpacing = 0.sp),
        labelLarge = base.labelLarge.copy(letterSpacing = 0.sp), labelMedium = base.labelMedium.copy(letterSpacing = 0.sp),
    )
    val extra = if (dark) ExtraColors(Color(0xFF14361F), Color(0xFF9BE0AF), Color(0xFF421B18), Color(0xFFF5B5AF), Color(0xFF7DD497)) else LocalExtra.current
    CompositionLocalProvider(LocalExtra provides extra) {
        MaterialTheme(colorScheme = if (dark) Dark else Light, typography = type,
            shapes = Shapes(small = RoundedCornerShape(10.dp), medium = RoundedCornerShape(14.dp), large = RoundedCornerShape(20.dp)), content = content)
    }
}
