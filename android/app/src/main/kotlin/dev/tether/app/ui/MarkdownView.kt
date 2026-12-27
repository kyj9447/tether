package dev.tether.app.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tether.core.text.MdBlock
import dev.tether.core.text.MdSpan

/** 코드 블록이 이보다 길면 앞부분만 그리고 전체 보기로 넘긴다. */
const val MAX_INLINE_CODE_LINES = 200

@Composable
fun annotated(spans: List<MdSpan>): AnnotatedString {
    val link = MaterialTheme.colorScheme.primary; val codeBg = MaterialTheme.colorScheme.surfaceContainerHigh
    return remember(spans, link, codeBg) {
        buildAnnotatedString {
            for (s in spans) {
                val style = SpanStyle(fontWeight = if (s.bold) FontWeight.SemiBold else null, fontStyle = if (s.italic) FontStyle.Italic else null,
                    fontFamily = if (s.code) FontFamily.Monospace else null, fontSize = if (s.code) 14.sp else androidx.compose.ui.unit.TextUnit.Unspecified,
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
    val c = MaterialTheme.colorScheme; val t = MaterialTheme.typography
    when (b) {
        is MdBlock.Heading -> Text(annotated(b.text), Modifier.padding(top = 6.dp), style = (when (b.level) { 1 -> t.titleLarge; 2 -> t.titleLarge.copy(fontSize = 18.sp); 3 -> t.titleMedium.copy(fontSize = 17.sp); else -> t.titleMedium }))
        is MdBlock.Paragraph -> Text(annotated(b.text), style = t.bodyLarge)
        is MdBlock.Item -> Row(Modifier.padding(start = (b.depth * 16).dp)) {
            Text(when (b.checked) { true -> "☑"; false -> "☐"; null -> b.marker }, Modifier.widthIn(min = 22.dp), style = t.bodyLarge, color = c.onSurfaceVariant)
            Text(annotated(b.text), style = t.bodyLarge)
        }
        is MdBlock.Quote -> {
            val line = c.outlineVariant
            Column(Modifier.drawBehind { drawRect(line, Offset.Zero, Size(3.dp.toPx(), size.height)) }.padding(start = 14.dp), Arrangement.spacedBy(6.dp)) { b.blocks.forEach { MdBlockView(it, onOpenText, image) } }
        }
        is MdBlock.Code -> CodeBlock(b.language, b.code, onOpenText)
        is MdBlock.Table -> Column(Modifier.horizontalScroll(rememberScrollState())) {
            val cols = b.header.size.coerceAtMost(12)
            Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                for (i in 0 until cols) Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(annotated(b.header[i]), Modifier.widthIn(max = 260.dp), style = t.labelLarge)
                    b.rows.take(200).forEach { r -> Text(annotated(r[i]), Modifier.widthIn(max = 260.dp), style = t.bodyMedium, maxLines = 1) }
                }
            }
        }
        is MdBlock.Image -> image(b.path, b.alt)
        MdBlock.Rule -> HorizontalDivider(Modifier.padding(vertical = 6.dp), color = c.outlineVariant)
    }
}

@Composable
fun CodeBlock(language: String, code: String, onOpenText: (String, String) -> Unit) {
    val context = ctx()
    val lines = remember(code) { code.count { it == '\n' } + 1 }
    val shown = remember(code) { if (lines <= MAX_INLINE_CODE_LINES) code else code.lineSequence().take(MAX_INLINE_CODE_LINES).joinToString("\n") }
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column {
            Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(language.ifEmpty { "코드" }, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (lines > 30) TextButton({ onOpenText(language.ifEmpty { "코드" }, code) }) { Text("전체 보기", style = MaterialTheme.typography.labelMedium) }
                IconButton({ copyText(context, code) }, Modifier.size(40.dp)) { Icon(Ico.Copy, "코드 복사", Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            Text(shown, Modifier.horizontalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, bottom = 12.dp), style = Mono, softWrap = false)
            if (shown.length < code.length) Hint("… 외 ${lines - MAX_INLINE_CODE_LINES}줄", Modifier.padding(start = 12.dp, bottom = 10.dp))
        }
    }
}
