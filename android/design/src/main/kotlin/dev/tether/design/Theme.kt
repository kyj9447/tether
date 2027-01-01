package dev.tether.design

import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.invalidateDraw
import kotlinx.coroutines.launch

/* 토큰을 Compose 에 연결한다. 값은 Tokens.kt 에만 있다. */

/** 물결 대신 누르는 동안만 살짝 어두워진다. */
private data class Press(val color: Color) : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode = Node(interactionSource, color)
    private class Node(private val source: InteractionSource, private val color: Color) : Modifier.Node(), DrawModifierNode {
        private var down = 0
        override fun onAttach() {
            coroutineScope.launch {
                source.interactions.collect {
                    when (it) { is PressInteraction.Press -> down++; is PressInteraction.Release, is PressInteraction.Cancel -> down = (down - 1).coerceAtLeast(0) }
                    invalidateDraw()
                }
            }
        }
        override fun ContentDrawScope.draw() { drawContent(); if (down > 0) drawRect(color) }
    }
}

/** Material 부품(대화상자, 메뉴, 아래 시트)도 같은 토큰을 쓰게 옮겨 준다. */
private fun material(c: ColorTokens) = (if (c.dark) darkColorScheme() else lightColorScheme()).copy(
    primary = c.fill, onPrimary = c.onFill, primaryContainer = c.bubble, onPrimaryContainer = c.ink, inversePrimary = c.bg,
    secondary = c.sub, onSecondary = c.onFill, secondaryContainer = c.bubble, onSecondaryContainer = c.ink,
    tertiary = c.ink, onTertiary = c.onFill, tertiaryContainer = c.bubble, onTertiaryContainer = c.ink,
    background = c.bg, onBackground = c.ink, surface = c.bg, onSurface = c.ink, surfaceTint = c.bg, surfaceVariant = c.bubble, onSurfaceVariant = c.sub,
    outline = c.faint, outlineVariant = c.line, inverseSurface = c.ink, inverseOnSurface = c.bg, surfaceBright = c.bg, surfaceDim = c.bubble,
    surfaceContainerLowest = c.bg, surfaceContainerLow = c.sheet, surfaceContainer = c.panel, surfaceContainerHigh = c.bubble, surfaceContainerHighest = c.bubble,
    error = c.error, onError = c.onError, errorContainer = c.panel, onErrorContainer = c.ink,
)
private val type = Typography(
    headlineSmall = Tok.text.figure, titleLarge = Tok.text.title, titleMedium = Tok.text.heading, titleSmall = Tok.text.subhead,
    bodyLarge = Tok.text.body, bodyMedium = Tok.text.note, bodySmall = Tok.text.hint, labelLarge = Tok.text.label, labelMedium = Tok.text.tag,
)
private val shapes = Shapes(extraSmall = Tok.shape.box, small = Tok.shape.box, medium = Tok.shape.sheet, large = Tok.shape.sheet, extraLarge = Tok.shape.sheet)

enum class ThemeMode { SYSTEM, LIGHT, DARK, CUSTOM }

/** 사용자가 고른 테마. 색은 ARGB 이고 0 이면 아직 고르지 않은 것이다. */
data class ThemeChoice(val mode: ThemeMode = ThemeMode.SYSTEM, val main: Int = 0, val sub: Int = 0) {
    val mainColor get() = if (main == 0) Swatches.main.first() else Color(main)
    val subColor get() = if (sub == 0) Swatches.sub.first() else Color(sub)
    fun tokens(systemDark: Boolean) = when (mode) {
        ThemeMode.SYSTEM -> if (systemDark) DarkTokens else LightTokens
        ThemeMode.LIGHT -> LightTokens
        ThemeMode.DARK -> DarkTokens
        ThemeMode.CUSTOM -> customTokens(mainColor, subColor)
    }
}

@Composable
fun TetherTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) = TetherTheme(if (dark) DarkTokens else LightTokens, content)

@Composable
fun TetherTheme(c: ColorTokens, content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = remember(c) { material(c) }, typography = type, shapes = shapes) {
        CompositionLocalProvider(LocalColors provides c, LocalIndication provides Press(c.press), content = content)
    }
}
