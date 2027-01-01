package dev.tether.app.ui

import dev.tether.design.*
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import dev.tether.core.text.MdBlock
import dev.tether.core.text.MdSpan

/** 코드 블록이 이보다 길면 앞부분만 그리고 전체 보기로 넘긴다. */
const val MAX_INLINE_CODE_LINES = 200

@Composable
fun annotated(spans: List<MdSpan>): AnnotatedString {
    val link = Tok.color.fill; val codeBg = Tok.color.bubble
    return remember(spans, link, codeBg) {
        buildAnnotatedString {
            for (s in spans) {
                val style = SpanStyle(fontWeight = if (s.bold) Tok.text.strong else null, fontStyle = if (s.italic) FontStyle.Italic else null,
                    fontFamily = if (s.code) FontFamily.Monospace else null, fontSize = if (s.code) Tok.text.inlineCode else androidx.compose.ui.unit.TextUnit.Unspecified,
                    background = if (s.code) codeBg else androidx.compose.ui.graphics.Color.Unspecified, textDecoration = if (s.strike) TextDecoration.LineThrough else null)
                val url = s.link
                if (url != null && (url.startsWith("https://") || url.startsWith("http://")))
                    withLink(LinkAnnotation.Url(url, TextLinkStyles(style.copy(color = link, textDecoration = TextDecoration.Underline)))) { append(s.text) }
                else withStyle(style) { append(s.text) }
            }
        }
    }
}

@Composable
fun MdBlockView(b: MdBlock, onOpenText: (String, String) -> Unit, image: @Composable (String, String) -> Unit) {
    val c = Tok.color; val t = Tok.text
    when (b) {
        is MdBlock.Heading -> Text(annotated(b.text), Modifier.padding(top = Tok.space.sm), style = (when (b.level) { 1, 2 -> t.title; else -> t.heading }))
        is MdBlock.Paragraph -> Text(annotated(b.text), style = t.body)
        is MdBlock.Item -> Row(Modifier.padding(start = Tok.space.xl * b.depth)) {
            Text(when (b.checked) { true -> "☑"; false -> "☐"; null -> b.marker }, Modifier.widthIn(min = Tok.size.listMarker), style = t.body, color = c.sub)
            Text(annotated(b.text), style = t.body)
        }
        is MdBlock.Quote -> {
            val line = c.line
            Column(Modifier.drawBehind { drawRect(line, Offset.Zero, Size(Tok.stroke.strong.toPx(), size.height)) }.padding(start = Tok.space.lg), Arrangement.spacedBy(Tok.space.sm)) { b.blocks.forEach { MdBlockView(it, onOpenText, image) } }
        }
        is MdBlock.Code -> CodeBlock(b.language, b.code, onOpenText)
        is MdBlock.Table -> Column(Modifier.horizontalScroll(rememberScrollState())) {
            val cols = b.header.size.coerceAtMost(12)
            Row(horizontalArrangement = Arrangement.spacedBy(Tok.space.xl)) {
                for (i in 0 until cols) Column(verticalArrangement = Arrangement.spacedBy(Tok.space.sm)) {
                    Text(annotated(b.header[i]), Modifier.widthIn(max = Tok.size.tableCellMax), style = t.label)
                    b.rows.take(200).forEach { r -> Text(annotated(r[i]), Modifier.widthIn(max = Tok.size.tableCellMax), style = t.note, maxLines = 1) }
                }
            }
        }
        is MdBlock.Image -> image(b.path, b.alt)
        MdBlock.Rule -> HorizontalDivider(Modifier.padding(vertical = Tok.space.sm), color = c.line)
    }
}

@Composable
fun CodeBlock(language: String, code: String, onOpenText: (String, String) -> Unit) {
    val context = ctx()
    val lines = remember(code) { code.count { it == '\n' } + 1 }
    val shown = remember(code) { if (lines <= MAX_INLINE_CODE_LINES) code else code.lineSequence().take(MAX_INLINE_CODE_LINES).joinToString("\n") }
    Box(Modifier.fillMaxWidth().clip(Tok.shape.box).background(Tok.color.panel)) {
        Column {
            Row(Modifier.fillMaxWidth().padding(start = Tok.space.lg), verticalAlignment = Alignment.CenterVertically) {
                Text(language.ifEmpty { "코드" }, Modifier.weight(1f), style = Tok.text.tag, color = Tok.color.sub)
                if (lines > 30) TextBtn({ onOpenText(language.ifEmpty { "코드" }, code) }) { Text("전체 보기", style = Tok.text.tag) }
                IconBtn({ copyText(context, code) }, Modifier.size(Tok.size.control)) { Icon(Ico.Copy, "코드 복사", Modifier.size(Tok.size.iconS), tint = Tok.color.sub) }
            }
            Text(shown, Modifier.horizontalScroll(rememberScrollState()).padding(start = Tok.space.lg, end = Tok.space.lg, bottom = Tok.space.lg), style = Tok.text.code, softWrap = false)
            if (shown.length < code.length) Hint("… 외 ${lines - MAX_INLINE_CODE_LINES}줄", Modifier.padding(start = Tok.space.lg, bottom = Tok.space.md))
        }
    }
}
