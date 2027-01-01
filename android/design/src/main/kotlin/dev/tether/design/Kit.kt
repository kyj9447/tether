package dev.tether.design

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp

/*
 * 화면 부품. 면과 그림자 대신 여백, 가는 선, 글자 굵기로 나눈다.
 * Material 은 글자 모양과 색 이름, 대화상자와 메뉴의 동작에만 쓴다.
 */

/** 왼쪽의 가는 세로줄. 카드 대신 묶음과 강조를 나타낸다. */
fun Modifier.rule(color: Color, width: Dp = Tok.stroke.strong, gap: Dp = Tok.space.lg) =
    drawBehind { drawRect(color, Offset.Zero, Size(width.toPx(), size.height)) }.padding(start = width + gap)

/** 페이지 좌우 여백을 넘어 화면 끝까지 넓힌다. */
private fun Modifier.bleed() = layout { m, c ->
    val e = Tok.space.edge.roundToPx()
    if (!c.hasBoundedWidth) { val p = m.measure(c); return@layout layout(p.width, p.height) { p.place(0, 0) } }
    val w = c.maxWidth + e * 2
    val p = m.measure(c.copy(minWidth = w, maxWidth = w))
    layout(c.maxWidth, p.height) { p.place(-e, 0) }
}

@Composable fun Hairline(modifier: Modifier = Modifier) = HorizontalDivider(modifier, Tok.stroke.line, Tok.color.line)

@Composable
fun Header(title: String, onBack: (() -> Unit)? = null, backLabel: String = "뒤로", sub: (@Composable () -> Unit)? = null, actions: @Composable RowScope.() -> Unit = {}) {
    Column(Modifier.background(Tok.color.bg).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))) {
        Row(Modifier.fillMaxWidth().heightIn(min = Tok.size.bar).padding(start = if (onBack == null) Tok.space.edge else Tok.space.xxs, end = Tok.space.xs), verticalAlignment = Alignment.CenterVertically) {
            if (onBack != null) IconBtn(onBack) { Icon(Ico.Back, backLabel) }
            Column(Modifier.weight(1f).padding(vertical = Tok.space.sm)) {
                Text(title, Modifier.semantics { heading() }, style = Tok.text.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                sub?.invoke()
            }
            actions()
        }
        Hairline()
    }
}

// ---- 묶음 ----

/** 관련된 내용 한 덩어리. 면 없이 아래 선으로만 끝낸다. [accent] 를 주면 눈에 띄어야 하는 덩어리다. */
@Composable
fun Panel(modifier: Modifier = Modifier, accent: Color? = null, content: @Composable ColumnScope.() -> Unit) {
    if (accent != null) Column(modifier.fillMaxWidth().padding(vertical = Tok.space.xs).rule(accent), Arrangement.spacedBy(Tok.space.md), content = content)
    else Column(modifier.fillMaxWidth()) {
        Column(Modifier.padding(top = Tok.space.xs, bottom = Tok.space.lg), Arrangement.spacedBy(Tok.space.md), content = content)
        Hairline()
    }
}
@Composable fun ListPanel(content: @Composable ColumnScope.() -> Unit) = Column(Modifier.bleed().fillMaxWidth(), content = content)
@Composable fun Line() = Hairline(Modifier.padding(start = Tok.space.edge))

@Composable fun Label(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier.padding(top = Tok.space.lg).semantics { heading() }, style = Tok.text.button, color = Tok.color.sub)
@Composable fun Hint(text: String, modifier: Modifier = Modifier, color: Color = Tok.color.sub) =
    Text(text, modifier, style = Tok.text.hint, color = color)

@Composable
fun Notice(text: String, error: Boolean = false, modifier: Modifier = Modifier, action: (@Composable () -> Unit)? = null) {
    val c = Tok.color
    Column(modifier.fillMaxWidth().padding(vertical = Tok.space.xxs).rule(if (error) c.error else c.faint), Arrangement.spacedBy(Tok.space.md)) {
        Text(text, style = Tok.text.note, color = if (error) c.error else c.ink)
        action?.invoke()
    }
}
@Composable fun ErrorNotice(a: Action) { a.error?.let { Notice(it, error = true) } }

@Composable
fun Row2(title: String, subtitle: String? = null, icon: ImageVector? = null, trailing: (@Composable () -> Unit)? = null, onClick: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(horizontal = Tok.space.edge, vertical = Tok.space.lg), verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) { Icon(icon, null, Modifier.size(Tok.size.icon), tint = Tok.color.sub); Spacer(Modifier.width(Tok.space.lg)) }
        Column(Modifier.weight(1f)) {
            Text(title, style = Tok.text.body, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (!subtitle.isNullOrEmpty()) Text(subtitle, style = Tok.text.hint, color = Tok.color.sub, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(Tok.space.md))
        if (trailing != null) trailing() else if (onClick != null) Icon(Ico.Right, null, Modifier.size(Tok.size.iconS), tint = Tok.color.faint)
    }
}

@Composable
fun Badge(text: String, strong: Boolean = false) {
    val c = Tok.color
    Text(text, Modifier.clip(Tok.shape.box).background(if (strong) c.fill else c.bubble).padding(horizontal = Tok.space.md, vertical = Tok.space.xxs),
        style = Tok.text.tag, color = if (strong) c.onFill else c.ink)
}

@Composable
fun CodeBox(text: String, modifier: Modifier = Modifier, wrap: Boolean = true) {
    Box(modifier.fillMaxWidth().clip(Tok.shape.box).background(Tok.color.panel)) {
        Text(text, (if (wrap) Modifier else Modifier.horizontalScroll(rememberScrollState())).padding(Tok.space.lg), style = Tok.text.code, softWrap = wrap)
    }
}

// ---- 누르는 것 ----

/** 모든 버튼의 바탕. */
@Composable
private fun Btn(onClick: () -> Unit, modifier: Modifier, enabled: Boolean, fill: Color?, ink: Color, border: Color?, minHeight: Dp, padding: PaddingValues, content: @Composable RowScope.() -> Unit) {
    val shape = Tok.shape.button
    Row(modifier.alpha(if (enabled) Tok.alpha.on else Tok.alpha.off).heightIn(min = minHeight).clip(shape).then(if (fill != null) Modifier.background(fill) else Modifier)
        .then(if (border != null) Modifier.border(Tok.stroke.line, border, shape) else Modifier).clickable(enabled, role = Role.Button, onClick = onClick).padding(padding),
        Arrangement.Center, Alignment.CenterVertically) {
        CompositionLocalProvider(LocalContentColor provides ink) { ProvideTextStyle(Tok.text.button) { content() } }
    }
}

@Composable
fun FillBtn(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, danger: Boolean = false, content: @Composable RowScope.() -> Unit) {
    val c = Tok.color
    Btn(onClick, modifier, enabled, if (danger) c.error else c.fill, if (danger) c.onError else c.onFill, null, Tok.size.control, Tok.pad.fill, content)
}
@Composable
fun LineBtn(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable RowScope.() -> Unit) =
    Btn(onClick, modifier, enabled, null, Tok.color.ink, Tok.color.edge, Tok.size.control, Tok.pad.line, content)
@Composable
fun TextBtn(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, color: Color = Tok.color.ink, contentPadding: PaddingValues = Tok.pad.text, content: @Composable RowScope.() -> Unit) =
    Btn(onClick, modifier, enabled, null, color, null, Tok.size.control, contentPadding, content)
@Composable
fun IconBtn(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, content: @Composable () -> Unit) =
    Box(modifier.minimumInteractiveComponentSize().size(Tok.size.control).alpha(if (enabled) Tok.alpha.on else Tok.alpha.off).clip(Tok.shape.button).clickable(enabled, role = Role.Button, onClick = onClick), Alignment.Center) { content() }

@Composable
fun BigButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, busy: Boolean = false, danger: Boolean = false) =
    FillBtn(onClick, modifier.fillMaxWidth().heightIn(min = Tok.size.controlBig), enabled && !busy, danger) {
        if (busy) { Spinner(); Spacer(Modifier.width(Tok.space.md)) }
        Text(text)
    }
@Composable
fun SoftButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null, enabled: Boolean = true, busy: Boolean = false) =
    LineBtn(onClick, modifier, enabled && !busy) {
        if (busy) { Spinner(); Spacer(Modifier.width(Tok.space.md)) } else if (icon != null) { Icon(icon, null, Modifier.size(Tok.size.iconS)); Spacer(Modifier.width(Tok.space.md)) }
        Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }

@Composable fun Spinner(size: Dp = Tok.size.iconS) = CircularProgressIndicator(Modifier.size(size), color = LocalContentColor.current, strokeWidth = Tok.stroke.strong, trackColor = Color.Transparent)

/** 얇은 진행 막대. [fraction] 이 없으면 끝을 모르는 작업이다. */
@Composable
fun Progress(fraction: Float?, modifier: Modifier = Modifier) {
    val c = Tok.color
    if (fraction == null) LinearProgressIndicator(modifier.fillMaxWidth().height(Tok.stroke.strong), c.ink, c.line)
    else Box(modifier.fillMaxWidth().height(Tok.stroke.strong).background(c.line).semantics { progressBarRangeInfo = ProgressBarRangeInfo(fraction.coerceIn(0f, 1f), 0f..1f) }) { Box(Modifier.fillMaxWidth(fraction.coerceIn(0f, 1f)).fillMaxHeight().background(c.ink)) }
}

// ---- 고르는 것 ----

/** 여럿 가운데 고른 것의 표시. 고르지 않았으면 자리만 차지한다. */
@Composable fun Mark(on: Boolean) = Box(Modifier.size(Tok.size.icon)) { if (on) Icon(Ico.Check, "선택됨") }

/** 작은 선택 단추. 고르면 채워진다. */
@Composable
fun Pick(text: String, on: Boolean, onClick: () -> Unit, enabled: Boolean = true, multiple: Boolean = false) {
    val c = Tok.color; val shape = Tok.shape.button
    Box(Modifier.heightIn(min = Tok.size.pick).clip(shape).background(if (on) c.fill else Color.Transparent).border(Tok.stroke.line, if (on) c.fill else c.edge, shape)
        .then(if (multiple) Modifier.toggleable(on, enabled, Role.Checkbox) { onClick() } else Modifier.selectable(on, enabled = enabled, role = Role.RadioButton, onClick = onClick)).padding(horizontal = Tok.space.lg), Alignment.Center) {
        Text(text, style = Tok.text.label, color = if (on) c.onFill else c.ink)
    }
}

@Composable
fun Toggle(label: String, value: Boolean, onChange: (Boolean) -> Unit, help: String? = null) {
    val c = Tok.color
    Row(Modifier.fillMaxWidth().toggleable(value, role = Role.Switch, onValueChange = onChange).padding(vertical = Tok.space.md), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { Text(label, style = Tok.text.body); if (!help.isNullOrBlank()) Hint(help) }
        Spacer(Modifier.width(Tok.space.lg))
        Box(Modifier.size(Tok.size.switchWidth, Tok.size.switchHeight).clip(Tok.shape.button).background(if (value) c.fill else Color.Transparent).border(Tok.stroke.line, if (value) c.fill else c.faint, Tok.shape.button).padding(Tok.space.xs), if (value) Alignment.CenterEnd else Alignment.CenterStart) {
            Box(Modifier.size(Tok.size.switchKnob).clip(Tok.shape.button).background(if (value) c.onFill else c.faint))
        }
    }
}

/** 켜면 아래 입력이 달라지는 선택. 바로 적용되는 설정에는 [Toggle] 을 쓴다. */
@Composable
fun CheckRow(label: String, value: Boolean, onChange: (Boolean) -> Unit, help: String? = null) {
    val c = Tok.color; val shape = Tok.shape.check
    Row(Modifier.fillMaxWidth().toggleable(value, role = Role.Checkbox, onValueChange = onChange).padding(vertical = Tok.space.md), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(Tok.size.check).clip(shape).background(if (value) c.fill else Color.Transparent).border(Tok.stroke.line, if (value) c.fill else c.faint, shape), Alignment.Center) {
            if (value) Icon(Ico.Check, null, Modifier.size(Tok.size.checkMark), tint = c.onFill)
        }
        Spacer(Modifier.width(Tok.space.md))
        Column(Modifier.weight(1f)) { Text(label, style = Tok.text.body); if (!help.isNullOrBlank()) Hint(help) }
    }
}

/** 입력칸과 고르는 칸이 함께 쓰는 상자. */
@Composable
private fun FieldBox(label: String, focused: Boolean, error: Boolean, enabled: Boolean, modifier: Modifier = Modifier, trailing: (@Composable () -> Unit)?, content: @Composable () -> Unit) {
    val c = Tok.color; val shape = Tok.shape.box
    Column(Modifier.alpha(if (enabled) Tok.alpha.on else Tok.alpha.off), Arrangement.spacedBy(Tok.space.sm)) {
        Text(label, style = Tok.text.tag, color = c.sub)
        Row(Modifier.fillMaxWidth().heightIn(min = Tok.size.field).clip(shape).background(c.panel).border(Tok.stroke.line, if (error) c.error else if (focused) c.ink else Color.Transparent, shape).then(modifier).padding(start = Tok.space.lg, end = if (trailing == null) Tok.space.lg else Tok.space.xs), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f).padding(vertical = Tok.space.md)) { content() }
            trailing?.invoke()
        }
    }
}
@Composable private fun Below(help: String?, error: String?) { (error ?: help)?.takeIf { it.isNotBlank() }?.let { Hint(it, Modifier.padding(top = Tok.space.xs), if (error != null) Tok.color.error else Tok.color.sub) } }

@Composable
fun Field(label: String, value: String, onChange: (String) -> Unit, modifier: Modifier = Modifier, help: String? = null, error: String? = null, placeholder: String? = null,
          number: Boolean = false, decimal: Boolean = false, lines: Int = 1, maxLines: Int = lines, code: Boolean = false, enabled: Boolean = true, mask: VisualTransformation = VisualTransformation.None,
          secret: Boolean = false, trailing: (@Composable () -> Unit)? = null) {
    val c = Tok.color; val source = remember { MutableInteractionSource() }; val focused by source.collectIsFocusedAsState()
    val style = (if (code) Tok.text.codeInput else Tok.text.body).copy(color = c.ink)
    Column(modifier.fillMaxWidth()) {
        BasicTextField(value, onChange, Modifier.fillMaxWidth().semantics { if (error != null) error(error) }, enabled = enabled, textStyle = style, singleLine = maxLines == 1, minLines = lines, maxLines = maxLines,
            visualTransformation = mask, interactionSource = source, cursorBrush = SolidColor(c.ink),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = !(code || secret),
                keyboardType = when { number -> KeyboardType.Number; decimal -> KeyboardType.Decimal; secret -> KeyboardType.Password; code -> KeyboardType.Ascii; else -> KeyboardType.Text })) { inner ->
            FieldBox(label, focused, error != null, enabled, trailing = trailing) {
                if (value.isEmpty() && placeholder != null) Text(placeholder, style = style, color = c.faint, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
                inner()
            }
        }
        Below(help, error)
    }
}

@Composable
fun Choice(label: String, options: List<Pair<String, String>>, selected: String?, onSelect: (String) -> Unit, help: String? = null, error: String? = null, empty: String = "선택 안 함") {
    var open by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        Box {
            FieldBox(label, open, error != null, true, Modifier.clickable(role = Role.DropdownList) { open = true }, { Icon(Ico.Down, null, Modifier.padding(end = Tok.space.md).size(Tok.size.iconS), tint = Tok.color.sub) }) {
                Text(options.firstOrNull { it.first == selected }?.second ?: selected?.takeIf { it.isNotEmpty() } ?: empty, style = Tok.text.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Menu(open, { open = false }) { options.forEach { (v, l) -> DropdownMenuItem({ Text(l) }, { onSelect(v); open = false }, trailingIcon = { Mark(v == selected) }) } }
        }
        Below(help, error)
    }
}

// ---- 떠 있는 것 ----

@Composable
fun Menu(open: Boolean, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) =
    DropdownMenu(open, onDismiss, Modifier.widthIn(min = Tok.size.menuMin), shape = Tok.shape.sheet, containerColor = Tok.color.sheet, tonalElevation = Tok.space.none, shadowElevation = Tok.space.xxs,
        border = BorderStroke(Tok.stroke.line, Tok.color.line), content = content)

@Composable
fun Confirm(title: String, text: String, confirm: String, onConfirm: () -> Unit, onDismiss: () -> Unit, danger: Boolean = false, cancel: String? = "취소", extra: (@Composable ColumnScope.() -> Unit)? = null) {
    AlertDialog(onDismiss, title = { Text(title, style = Tok.text.title) }, shape = Tok.shape.sheet, containerColor = Tok.color.sheet, tonalElevation = Tok.space.none,
        text = { Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(Tok.space.md)) { if (text.isNotEmpty()) Text(text, style = Tok.text.note); extra?.invoke(this) } },
        confirmButton = { TextBtn({ onDismiss(); onConfirm() }, color = if (danger) Tok.color.error else Tok.color.ink) { Text(confirm) } },
        dismissButton = cancel?.let { { TextBtn(onDismiss, color = Tok.color.sub) { Text(it) } } })
}
