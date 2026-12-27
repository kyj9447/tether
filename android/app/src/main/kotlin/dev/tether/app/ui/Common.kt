package dev.tether.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.tether.app.ActiveProfile
import dev.tether.app.AppState
import dev.tether.core.rpc.RpcException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

val LocalApp = staticCompositionLocalOf<AppState> { error("AppState") }
val LocalNav = staticCompositionLocalOf<Navigator> { error("Navigator") }
val LocalProfile = compositionLocalOf<ActiveProfile> { error("ActiveProfile") }

/** 버튼 하나의 비동기 동작. 중복 실행을 막고 오류를 화면에 남긴다. */
@Stable
class Action(private val scope: CoroutineScope) {
    var busy by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null)
    fun run(block: suspend () -> Unit) {
        if (busy) return
        busy = true; error = null
        scope.launch {
            try { block() } catch (e: CancellationException) { throw e } catch (e: Exception) { error = describe(e) } finally { busy = false }
        }
    }
}
@Composable fun rememberAction(): Action { val s = rememberCoroutineScope(); return remember { Action(s) } }

fun describe(e: Throwable): String = when (e) {
    is RpcException.Remote -> if (e.issues.isEmpty()) e.message.orEmpty() else e.issues.joinToString("\n") { it.message }
    else -> e.message ?: e.javaClass.simpleName
}

/** 서버에서 읽어 오는 화면용. [keys] 가 바뀌거나 reload 하면 다시 읽는다. */
class Loaded<T>(initial: T?) {
    var value by mutableStateOf(initial)
    var error by mutableStateOf<String?>(null)
    var loading by mutableStateOf(false)
    var tick by mutableIntStateOf(0)
    fun reload() { tick++ }
}
@Composable fun <T> rememberLoaded(vararg keys: Any?, load: suspend () -> T): Loaded<T> {
    val s = remember(*keys) { Loaded<T>(null) }
    LaunchedEffect(s, s.tick) {
        s.loading = true
        try { s.value = load(); s.error = null } catch (e: CancellationException) { throw e } catch (e: Exception) { s.error = describe(e) } finally { s.loading = false }
    }
    return s
}

@Composable
fun Page(title: String, back: Boolean = true, actions: @Composable RowScope.() -> Unit = {}, bottom: @Composable () -> Unit = {}, scroll: Boolean = true, content: @Composable ColumnScope.() -> Unit) {
    val nav = LocalNav.current
    Scaffold(
        topBar = {
            TopAppBar(title = { Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { if (back && nav.stack.size > 1) IconButton({ nav.back() }) { Icon(Ico.Back, "뒤로") } }, actions = actions,
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background))
        },
        bottomBar = { Box(Modifier.navigationBarsPadding().imePadding()) { bottom() } },
        containerColor = MaterialTheme.colorScheme.background,
    ) { pad ->
        val m = Modifier.fillMaxSize().padding(pad).consumeWindowInsets(pad).imePadding()
        Column((if (scroll) m.verticalScroll(rememberScrollState()) else m).padding(horizontal = 16.dp), Arrangement.spacedBy(12.dp)) {
            content()
            if (scroll) Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
fun Panel(modifier: Modifier = Modifier, onClick: (() -> Unit)? = null, color: Color = MaterialTheme.colorScheme.surfaceContainerLow, content: @Composable ColumnScope.() -> Unit) {
    val m = modifier.fillMaxWidth()
    val body: @Composable () -> Unit = { Column(Modifier.padding(16.dp), Arrangement.spacedBy(10.dp), content = content) }
    if (onClick != null) Surface(onClick, m, shape = MaterialTheme.shapes.medium, color = color, content = body)
    else Surface(m, shape = MaterialTheme.shapes.medium, color = color, content = body)
}

@Composable fun Label(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier.padding(start = 4.dp, top = 8.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
@Composable fun Hint(text: String, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) =
    Text(text, modifier, style = MaterialTheme.typography.bodySmall, color = color)

@Composable
fun Notice(text: String, error: Boolean = false, modifier: Modifier = Modifier, action: (@Composable () -> Unit)? = null) {
    val c = MaterialTheme.colorScheme
    Surface(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.small, color = if (error) c.errorContainer else c.tertiaryContainer, contentColor = if (error) c.onErrorContainer else c.onTertiaryContainer) {
        Column(Modifier.padding(12.dp), Arrangement.spacedBy(8.dp)) {
            Text(text, style = MaterialTheme.typography.bodyMedium)
            action?.invoke()
        }
    }
}
@Composable fun ErrorNotice(a: Action) { a.error?.let { Notice(it, error = true) } }

@Composable
fun Row2(title: String, subtitle: String? = null, icon: ImageVector? = null, trailing: (@Composable () -> Unit)? = null, onClick: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(horizontal = 16.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) { Icon(icon, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant); Spacer(Modifier.width(14.dp)) }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (!subtitle.isNullOrEmpty()) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(8.dp))
        if (trailing != null) trailing() else if (onClick != null) Icon(Ico.Right, null, tint = MaterialTheme.colorScheme.outline)
    }
}
@Composable fun ListPanel(content: @Composable ColumnScope.() -> Unit) =
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow) { Column(content = content) }
@Composable fun Line() = HorizontalDivider(Modifier.padding(start = 16.dp), color = MaterialTheme.colorScheme.outlineVariant)

@Composable
fun Field(label: String, value: String, onChange: (String) -> Unit, modifier: Modifier = Modifier, help: String? = null, error: String? = null, placeholder: String? = null,
          number: Boolean = false, decimal: Boolean = false, lines: Int = 1, maxLines: Int = lines, code: Boolean = false, enabled: Boolean = true, mask: VisualTransformation = VisualTransformation.None,
          secret: Boolean = false, trailing: (@Composable () -> Unit)? = null) {
    OutlinedTextField(value, onChange, modifier.fillMaxWidth(), enabled = enabled, label = { Text(label) }, placeholder = placeholder?.let { { Text(it) } },
        supportingText = (error ?: help)?.takeIf { it.isNotBlank() }?.let { { Text(it) } }, isError = error != null,
        singleLine = maxLines == 1, minLines = lines, maxLines = maxLines, visualTransformation = mask, trailingIcon = trailing,
        textStyle = if (code) Mono.copy(color = MaterialTheme.colorScheme.onSurface) else TextStyle(fontSize = MaterialTheme.typography.bodyLarge.fontSize),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = !(code || secret),
            keyboardType = when { number -> KeyboardType.Number; decimal -> KeyboardType.Decimal; secret -> KeyboardType.Password; code -> KeyboardType.Ascii; else -> KeyboardType.Text }),
        shape = MaterialTheme.shapes.small)
}

@Composable
fun Choice(label: String, options: List<Pair<String, String>>, selected: String?, onSelect: (String) -> Unit, help: String? = null, error: String? = null, empty: String = "선택 안 함") {
    var open by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(open, { open = it }) {
        OutlinedTextField(options.firstOrNull { it.first == selected }?.second ?: selected?.takeIf { it.isNotEmpty() } ?: empty, {}, readOnly = true, singleLine = true,
            label = { Text(label) }, trailingIcon = { Icon(if (open) Ico.Up else Ico.Down, null) }, isError = error != null,
            supportingText = (error ?: help)?.takeIf { it.isNotBlank() }?.let { { Text(it) } },
            modifier = Modifier.menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable).fillMaxWidth(), shape = MaterialTheme.shapes.small)
        ExposedDropdownMenu(open, { open = false }) {
            options.forEach { (v, l) -> DropdownMenuItem({ Text(l) }, { onSelect(v); open = false }, trailingIcon = { if (v == selected) Icon(Ico.Check, null) }) }
        }
    }
}

@Composable
fun Toggle(label: String, value: Boolean, onChange: (Boolean) -> Unit, help: String? = null) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!value) }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { Text(label, style = MaterialTheme.typography.bodyLarge); if (!help.isNullOrBlank()) Hint(help) }
        Spacer(Modifier.width(12.dp)); Switch(value, onChange)
    }
}

@Composable
fun BigButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, busy: Boolean = false, danger: Boolean = false) {
    Button(onClick, modifier.fillMaxWidth().heightIn(min = 50.dp), enabled = enabled && !busy, shape = MaterialTheme.shapes.medium,
        colors = if (danger) ButtonDefaults.buttonColors(MaterialTheme.colorScheme.error, MaterialTheme.colorScheme.onError) else ButtonDefaults.buttonColors()) {
        if (busy) { Spinner(18.dp); Spacer(Modifier.width(10.dp)) }
        Text(text)
    }
}
@Composable fun SoftButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null, enabled: Boolean = true, busy: Boolean = false) {
    FilledTonalButton(onClick, modifier.heightIn(min = 44.dp), enabled = enabled && !busy, shape = MaterialTheme.shapes.medium, contentPadding = PaddingValues(horizontal = 14.dp)) {
        if (busy) { Spinner(16.dp); Spacer(Modifier.width(8.dp)) } else if (icon != null) { Icon(icon, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)) }
        Text(text, maxLines = 1)
    }
}
@Composable fun Spinner(size: Dp = 18.dp) = CircularProgressIndicator(Modifier.size(size), strokeWidth = 2.dp, color = LocalContentColor.current)

@Composable
fun Confirm(title: String, text: String, confirm: String, onConfirm: () -> Unit, onDismiss: () -> Unit, danger: Boolean = false, extra: (@Composable ColumnScope.() -> Unit)? = null) {
    AlertDialog(onDismiss, title = { Text(title, style = MaterialTheme.typography.titleLarge) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(10.dp)) { if (text.isNotEmpty()) Text(text, style = MaterialTheme.typography.bodyMedium); extra?.invoke(this) } },
        confirmButton = { TextButton({ onDismiss(); onConfirm() }, colors = if (danger) ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error) else ButtonDefaults.textButtonColors()) { Text(confirm) } },
        dismissButton = { TextButton(onDismiss) { Text("취소") } })
}

@Composable
fun CodeBox(text: String, modifier: Modifier = Modifier, wrap: Boolean = true) {
    Surface(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Text(text, (if (wrap) Modifier else Modifier.horizontalScroll(rememberScrollState())).padding(12.dp), style = Mono, softWrap = wrap)
    }
}

fun copyText(context: Context, text: String, label: String = "Tether") {
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, text))
    // Android 13 부터는 시스템이 직접 알려 준다.
    if (android.os.Build.VERSION.SDK_INT < 33) Toast.makeText(context, "복사했습니다", Toast.LENGTH_SHORT).show()
}
fun shareText(context: Context, text: String) = context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null))

fun bytes(n: Long?): String = when {
    n == null -> "알 수 없음"
    n >= 1L shl 30 -> "%.1f GB".format(n / (1024.0 * 1024 * 1024))
    n >= 1L shl 20 -> "%.1f MB".format(n / (1024.0 * 1024))
    n >= 1024 -> "%d KB".format(n / 1024)
    else -> "$n B"
}
fun tokens(n: Int?): String = when { n == null -> "?"; n % 1024 == 0 -> "${n / 1024}K"; n >= 10_000 -> "${n / 1000}K"; else -> n.toString() }
fun ago(at: Long, now: Long = System.currentTimeMillis()): String {
    val s = (now - at) / 1000
    return when { at <= 0 -> ""; s < 60 -> "방금"; s < 3600 -> "${s / 60}분 전"; s < 86400 -> "${s / 3600}시간 전"; s < 86400 * 7 -> "${s / 86400}일 전"
        else -> java.text.SimpleDateFormat("yyyy. M. d.", java.util.Locale.KOREA).format(java.util.Date(at)) }
}
fun dateTime(at: Long): String = java.text.SimpleDateFormat("M월 d일 HH:mm", java.util.Locale.KOREA).format(java.util.Date(at))
fun duration(ms: Long): String = if (ms < 60_000) "%.1f초".format(ms / 1000.0) else "${ms / 60_000}분 ${ms / 1000 % 60}초"
fun openLink(context: Context, url: String) {
    try { context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
    catch (_: android.content.ActivityNotFoundException) { shareText(context, url) }
}
@Composable fun ctx(): Context = LocalContext.current
