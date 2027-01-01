package dev.tether.design

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/*
 * 디자인 토큰. 앱의 색, 글자, 여백, 크기, 모서리, 선은 모두 이 파일에만 적는다.
 * 화면과 부품은 Tok.color.ink 처럼 이름으로 가져다 쓴다. 다른 파일에 값을 직접 적으면 TokensTest 가 실패한다.
 *
 * 색은 무채색이다. 밝은 테마는 흰색과 회색, 어두운 테마는 검은색과 회색.
 * 예외는 뜻이 있는 두 곳이다: 오류의 빨강, 변경 내용(diff)의 초록과 빨강.
 * 사용자가 고른 두 색으로 만드는 테마는 customTokens 가 계산한다.
 */
@Immutable
data class ColorTokens(
    val dark: Boolean,
    /** 바탕 → 떠 있는 것 → 입력칸과 코드 → 말풍선과 꼬리표 */
    val bg: Color, val sheet: Color, val panel: Color, val bubble: Color,
    /** 글자: 본문 → 설명 → 흐린 것 */
    val ink: Color, val sub: Color, val faint: Color,
    /** 선: 나누는 선 → 누를 수 있는 것의 테두리 */
    val line: Color, val edge: Color,
    /** 채운 버튼과 고른 것 */
    val fill: Color, val onFill: Color,
    /** 글 속의 링크. 언제나 바탕에서 읽힌다. */
    val link: Color,
    val error: Color, val onError: Color,
    val addBg: Color, val addInk: Color, val removeBg: Color, val removeInk: Color,
    val press: Color, val chartFill: Color,
    /** 메모리 막대. 진한 것부터 모델, KV, Tether 그 밖, 다른 프로그램, 남음. */
    val shades: List<Color>,
)

private fun g(v: Int) = Color(v, v, v)

val LightTokens = ColorTokens(
    dark = false,
    bg = g(0xFF), sheet = g(0xF8), panel = g(0xF4), bubble = g(0xEF),
    ink = g(0x1A), sub = g(0x5E), faint = g(0x74),
    line = g(0xE0), edge = g(0xB2),
    fill = g(0x22), onFill = g(0xFF), link = g(0x22),
    error = Color(0xFFB3261E), onError = g(0xFF),
    addBg = g(0xEA), addInk = Color(0xFF17602F), removeBg = g(0xF4), removeInk = Color(0xFF9E2A20),
    press = Color(0x14000000), chartFill = Color(0x121A1A1A),
    shades = listOf(g(0x1E), g(0x62), g(0x98), g(0xC4), g(0xEC)),
)
val DarkTokens = ColorTokens(
    dark = true,
    bg = g(0x0C), sheet = g(0x14), panel = g(0x1A), bubble = g(0x22),
    ink = g(0xE6), sub = g(0xA6), faint = g(0x8A),
    line = g(0x2C), edge = g(0x51),
    fill = g(0xE4), onFill = g(0x12), link = g(0xE4),
    error = Color(0xFFEE9A92), onError = g(0x12),
    addBg = g(0x26), addInk = Color(0xFF9AD3AB), removeBg = g(0x1A), removeInk = Color(0xFFEFA59E),
    press = Color(0x1FFFFFFF), chartFill = Color(0x12E6E6E6),
    shades = listOf(g(0xF0), g(0xAE), g(0x7C), g(0x52), g(0x22)),
)
private fun contrast(a: Color, b: Color): Float { val x = a.luminance(); val y = b.luminance(); return (maxOf(x, y) + .05f) / (minOf(x, y) + .05f) }
/** 이 색 위에 얹을 글자색 */
fun inkOn(c: Color) = if (contrast(Color.Black, c) >= contrast(Color.White, c)) Color.Black else Color.White

/**
 * 두 색으로 만든 테마. [main] 은 채운 버튼과 고른 것, [sub] 는 바탕이다.
 * 나머지는 바탕에서 이끌어 내고, 글자는 어떤 색을 골라도 읽히도록 대비가 찰 때까지 검정이나 흰색 쪽으로 옮긴다.
 */
fun customTokens(main: Color, sub: Color): ColorTokens {
    val bg = sub.copy(alpha = 1f); val end = inkOn(bg); val dark = end == Color.White
    // 중간 밝기의 바탕은 여유가 없으므로 면을 글자에서 먼 쪽으로 띄운다.
    val away = if (contrast(end, bg) >= 9f) end else if (dark) Color.Black else Color.White
    val sheet = lerp(bg, away, .03f); val panel = lerp(bg, away, .06f); val bubble = lerp(bg, away, .1f)
    val surfaces = listOf(bg, sheet, panel, bubble)
    fun readable(from: Color, ratio: Float): Color {
        for (i in 0..20) { val c = lerp(from, end, i / 20f); if (surfaces.all { contrast(c, it) >= ratio }) return c }
        return end
    }
    val m = main.copy(alpha = 1f)
    // 바탕과 거의 같은 색이면 버튼이 사라지므로 조금만 떨어뜨린다.
    val fill = (0..20).map { lerp(m, end, it / 20f) }.first { contrast(it, bg) >= 1.35f }
    val base = if (dark) DarkTokens else LightTokens
    val error = readable(base.error, 4.5f)
    return ColorTokens(
        dark = dark, bg = bg, sheet = sheet, panel = panel, bubble = bubble,
        ink = readable(lerp(end, bg, .08f), 7f), sub = readable(lerp(end, bg, .36f), 4.5f), faint = readable(lerp(end, bg, .46f), 4.3f),
        line = lerp(bg, end, .14f), edge = lerp(bg, end, .34f),
        fill = fill, onFill = inkOn(fill), link = readable(m, 4.5f), error = error, onError = inkOn(error),
        addBg = bubble, addInk = readable(base.addInk, 4.5f), removeBg = panel, removeInk = readable(base.removeInk, 4.5f),
        press = end.copy(alpha = .1f), chartFill = end.copy(alpha = .07f),
        shades = listOf(.9f, .66f, .46f, .28f, .09f).map { lerp(bg, end, it) },
    )
}

/** 커스텀 테마에서 바로 고를 수 있는 색 */
object Swatches {
    val main = listOf(0xFF2F6FDE, 0xFF0F8A8A, 0xFF2E8B57, 0xFFD9A21B, 0xFFE0702A, 0xFFD64550, 0xFFC2479B, 0xFF7A5AE0).map { Color(it) }
    val sub = listOf(0xFFFFFFFF, 0xFFF5F1E8, 0xFFEAF1F8, 0xFFEDF4EC, 0xFF2A2A2E, 0xFF14202E, 0xFF16241D, 0xFF000000).map { Color(it) }
    /** 색상환 막대의 마디 */
    val hues = (0..6).map { Color.hsv(it * 60f % 360f, 1f, 1f) }
}
val LocalColors = staticCompositionLocalOf { LightTokens }

private fun type(size: TextUnit, line: TextUnit, weight: FontWeight = FontWeight.Normal, family: FontFamily = FontFamily.Default) =
    TextStyle(fontFamily = family, fontSize = size, lineHeight = line, fontWeight = weight, letterSpacing = 0.sp)

object Tok {
    val color: ColorTokens @Composable @ReadOnlyComposable get() = LocalColors.current

    /** 글자 */
    object text {
        val figure = type(22.sp, 30.sp, FontWeight.Medium)
        val title = type(18.sp, 24.sp, FontWeight.SemiBold)
        val heading = type(16.sp, 24.sp, FontWeight.SemiBold)
        val subhead = type(14.sp, 20.sp, FontWeight.SemiBold)
        val body = type(16.sp, 25.sp)
        val note = type(14.sp, 21.sp)
        val hint = type(12.5.sp, 18.sp)
        val button = type(14.sp, 20.sp, FontWeight.SemiBold)
        val label = type(14.sp, 20.sp, FontWeight.Medium)
        val labelOff = type(14.sp, 20.sp)
        val tag = type(12.sp, 16.sp, FontWeight.Medium)
        val code = type(12.5.sp, 18.sp, family = FontFamily.Monospace)
        val codeInput = type(14.sp, 21.sp, family = FontFamily.Monospace)
        /** 본문 속 강조와 짧은 코드 */
        val strong = FontWeight.SemiBold
        val inlineCode = 14.sp
    }

    /** 여백 */
    object space {
        val none = 0.dp; val xxs = 2.dp; val xs = 4.dp; val sm = 6.dp; val md = 8.dp; val lg = 12.dp; val xl = 16.dp; val xxl = 24.dp; val xxxl = 32.dp
        /** 화면 좌우 */
        val edge = xl
    }

    /** 모서리. 버튼과 고르는 단추는 모두 50%. */
    object shape {
        val button = RoundedCornerShape(50)
        val box = RoundedCornerShape(4.dp)
        val check = box
        val sheet = RoundedCornerShape(8.dp)
        val sheetTop = RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp)
    }

    /** 선 굵기 */
    object stroke { val line = 1.dp; val strong = 2.dp }

    /** 움직임. 길이는 ms 이고 시스템의 애니메이션 배율을 따른다. */
    object motion {
        /** 한 단계 들어가고 나올 때 / 같은 층에서 바뀔 때 */
        const val push = 320; const val fade = 180
        /** 밀려나는 화면은 이만큼(1/n)만 움직인다 */
        const val parallax = 4
        val ease = CubicBezierEasing(.2f, 0f, 0f, 1f)
    }

    /** 불투명도 */
    object alpha { const val on = 1f; const val off = .38f }

    /** 부품 크기 */
    object size {
        val bar = 54.dp; val control = 44.dp; val controlBig = 48.dp; val controlSmall = 32.dp; val pick = 40.dp; val field = 48.dp
        val iconS = 16.dp; val icon = 20.dp; val iconBox = 24.dp; val spinnerBig = 24.dp; val dot = 8.dp
        val switchWidth = 40.dp; val switchHeight = 22.dp; val switchKnob = 14.dp; val check = 22.dp; val checkMark = 16.dp
        /** 아이콘이 있는 줄에서 글이 시작하는 곳 */
        val indent = space.edge + icon + space.lg
        val bubbleMax = 320.dp; val queueMax = 220.dp; val composerMin = 26.dp; val composerMax = 180.dp; val menuMin = 180.dp
        val imageMaxHeight = 340.dp; val imageMaxWidth = 480.dp; val imagePlaceholder = 120.dp
        val tableCellMax = 260.dp; val listMarker = 22.dp; val keyColumn = 110.dp; val portField = 96.dp
        val swatch = 36.dp; val track = 14.dp; val knob = 26.dp
        val memoryBar = 16.dp; val chart = 64.dp; val chartDot = 4.dp; val chartDotRing = 6.dp
    }

    /** 부품 안쪽 여백 */
    object pad {
        val fill = PaddingValues(horizontal = 20.dp, vertical = 8.dp)
        val line = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
        val text = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
        val none = PaddingValues(0.dp)
    }

    /** 아이콘은 이 색으로 그려 두고 쓰는 곳에서 물들인다. */
    val iconInk = Color.Black
}
