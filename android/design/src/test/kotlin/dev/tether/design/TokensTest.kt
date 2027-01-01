package dev.tether.design

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** 디자인 값은 Tokens.kt 에만 있어야 한다. 시험은 design 폴더에서 돈다. */
class TokensTest {
    private val root = File("..").canonicalFile

    @Test fun `다른 파일에는 값을 직접 적지 않는다`() {
        val raw = Regex("""(?<![\w.])\d+(\.\d+)?f?\.(dp|sp)\b|\bColor\((0x|\d)|\bColor\.(White|Black|Gray|Red|Green|Blue)|\w*CornerShape\b|\bCircleShape\b|\)\.(dp|sp)\b|MaterialTheme\.|\bFontWeight\.|alpha = [.\d]""")
        val files = listOf("design", "keys", "app").flatMap { m -> File(root, "$m/src/main/kotlin").walk().filter { it.extension == "kt" } }
        assertTrue(files.size > 20)
        val bad = files.filter { it.name != "Tokens.kt" }.flatMap { f -> f.readLines().withIndex().filter { (_, l) -> !l.startsWith("import ") && raw.containsMatchIn(l) }.map { (i, l) -> "${f.name}:${i + 1}: ${l.trim().take(120)}" } }
        assertEquals("토큰을 쓰세요", "", bad.joinToString("\n"))
    }

    @Test fun `앱이 뜨기 전의 바탕색도 토큰과 같다`() {
        fun bg(dir: String) = Regex("""window_bg">#([0-9A-F]{6})""").find(File(root, "app/src/main/res/$dir/themes.xml").readText())!!.groupValues[1].toInt(16)
        fun rgb(c: androidx.compose.ui.graphics.Color) = ((c.red * 255 + .5f).toInt() shl 16) or ((c.green * 255 + .5f).toInt() shl 8) or (c.blue * 255 + .5f).toInt()
        assertEquals(rgb(LightTokens.bg), bg("values")); assertEquals(rgb(DarkTokens.bg), bg("values-night"))
    }

    @Test fun `글자는 바탕에서 읽힌다`() {
        fun lum(c: androidx.compose.ui.graphics.Color) = listOf(c.red, c.green, c.blue).map { if (it <= .04045f) it / 12.92 else Math.pow((it + .055) / 1.055, 2.4) }.let { .2126 * it[0] + .7152 * it[1] + .0722 * it[2] }
        fun ratio(a: androidx.compose.ui.graphics.Color, b: androidx.compose.ui.graphics.Color) = listOf(lum(a), lum(b)).sortedDescending().let { (it[0] + .05) / (it[1] + .05) }
        val steps = listOf(0, 64, 110, 128, 150, 200, 255); val some = steps.flatMap { r -> steps.flatMap { g -> steps.map { b -> androidx.compose.ui.graphics.Color(r, g, b) } } }
        for ((i, sub) in some.withIndex()) for (main in listOf(sub, some[(i * 37) % some.size])) {
            val t = customTokens(main, sub); val at = "$main / $sub"
            for (bg in listOf(t.bg, t.sheet, t.panel, t.bubble)) for (ink in listOf(t.ink, t.sub, t.faint, t.error, t.link)) assertTrue("$at $ink ${ratio(ink, bg)}", ratio(ink, bg) >= 4.2)
            assertTrue(at, ratio(t.onFill, t.fill) >= 4.5); assertTrue(at, ratio(t.fill, t.bg) >= 1.3); assertTrue(at, ratio(t.onError, t.error) >= 4.5)
            assertTrue(at, ratio(t.addInk, t.addBg) >= 4.2); assertTrue(at, ratio(t.removeInk, t.removeBg) >= 4.2)
        }
        for (t in listOf(LightTokens, DarkTokens)) {
            for (bg in listOf(t.bg, t.sheet, t.panel)) for (ink in listOf(t.ink, t.sub, t.faint, t.error)) assertTrue("${t.dark} $ink / $bg = ${ratio(ink, bg)}", ratio(ink, bg) >= 4.2)
            assertTrue(ratio(t.onFill, t.fill) >= 7); assertTrue(ratio(t.addInk, t.addBg) >= 4.5); assertTrue(ratio(t.removeInk, t.removeBg) >= 4.5)
        }
    }
}
