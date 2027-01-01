package dev.tether.design

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*

fun hex(c: Color) = "%06X".format(c.toArgb() and 0xFFFFFF)
fun parseHex(s: String): Color? = s.trim().removePrefix("#").takeIf { it.length == 6 }?.toIntOrNull(16)?.let { Color(it or (0xFF shl 24)) }

private data class Hsv(val h: Float, val s: Float, val v: Float) { val color get() = Color.hsv(h.coerceIn(0f, 360f) % 360f, s.coerceIn(0f, 1f), v.coerceIn(0f, 1f)) }
private fun hsv(c: Color, old: Hsv? = null): Hsv {
    val f = FloatArray(3); android.graphics.Color.colorToHSV(c.toArgb(), f)
    // 무채색에는 색상이 없으므로 쓰던 색상을 지킨다.
    return Hsv(if (f[1] == 0f) old?.h ?: 0f else f[0], f[1], f[2])
}

/** 견본, 막대 셋, 코드로 색 하나를 고른다. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ColorPicker(value: Color, swatches: List<Color>, onChange: (Color) -> Unit) {
    var at by remember { mutableStateOf(hsv(value)) }
    var text by remember { mutableStateOf(hex(value)) }
    fun set(c: Color) { at = hsv(c, at); text = hex(c); onChange(c) }
    fun move(n: Hsv) { at = n; text = hex(n.color); onChange(n.color) }
    Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(Tok.space.md)) {
        FlowRow(Modifier.selectableGroup(), Arrangement.spacedBy(Tok.space.lg), Arrangement.spacedBy(Tok.space.lg)) {
            swatches.forEach { c ->
                val on = hex(c) == hex(value)
                Box(Modifier.size(Tok.size.swatch).clip(Tok.shape.button).background(c).border(if (on) Tok.stroke.strong else Tok.stroke.line, if (on) Tok.color.ink else Tok.color.edge, Tok.shape.button)
                    .selectable(on, role = Role.RadioButton) { set(c) }.semantics { contentDescription = "색 #${hex(c)}" }, Alignment.Center) {
                    if (on) Icon(Ico.Check, null, Modifier.size(Tok.size.iconS), tint = inkOn(c))
                }
            }
        }
        Slide("색상", at.h / 360f, Swatches.hues) { move(at.copy(h = it * 360f)) }
        Slide("채도", at.s, listOf(at.copy(s = 0f).color, at.copy(s = 1f).color)) { move(at.copy(s = it)) }
        Slide("밝기", at.v, listOf(at.copy(v = 0f).color, at.copy(v = 1f).color)) { move(at.copy(v = it)) }
        Field("색 코드", text, { s ->
            text = s.uppercase().filter { it.isDigit() || it in 'A'..'F' }.take(6)
            parseHex(text)?.let { at = hsv(it, at); onChange(it) }
        }, code = true, error = if (parseHex(text) == null) "여섯 자리로 적으세요. 예: 2F6FDE" else null)
    }
}

/** 끌거나 눌러 0..1 을 고르는 막대. */
@Composable
fun Slide(label: String, value: Float, track: List<Color>, onChange: (Float) -> Unit) {
    val emit by rememberUpdatedState(onChange)
    var width by remember { mutableIntStateOf(0) }; var x by remember { mutableFloatStateOf(0f) }
    val knob = with(LocalDensity.current) { Tok.size.knob.toPx() }; val span = (width - knob).coerceAtLeast(1f)
    val reach by rememberUpdatedState(span)
    fun put(px: Float) { x = px; emit(((px - knob / 2) / reach).coerceIn(0f, 1f)) }
    val at = value.coerceIn(0f, 1f)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(Tok.size.field), style = Tok.text.label, color = Tok.color.sub)
        Box(Modifier.weight(1f).height(Tok.size.control).onSizeChanged { width = it.width }
            .semantics { contentDescription = label; progressBarRangeInfo = ProgressBarRangeInfo(at, 0f..1f); setProgress { emit(it.coerceIn(0f, 1f)); true } }
            .pointerInput(Unit) { detectTapGestures { put(it.x) } }
            .draggable(rememberDraggableState { put(x + it) }, Orientation.Horizontal, onDragStarted = { put(it.x) }), Alignment.CenterStart) {
            Box(Modifier.fillMaxWidth().height(Tok.size.track).clip(Tok.shape.button).background(Brush.horizontalGradient(track)).border(Tok.stroke.line, Tok.color.edge, Tok.shape.button))
            Box(Modifier.offset { androidx.compose.ui.unit.IntOffset((at * span).toInt(), 0) }.size(Tok.size.knob).clip(Tok.shape.button).background(Tok.color.bg).border(Tok.stroke.strong, Tok.color.ink, Tok.shape.button))
        }
    }
}
