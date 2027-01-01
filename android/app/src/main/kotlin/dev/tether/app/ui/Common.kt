package dev.tether.app.ui

import dev.tether.design.*
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import dev.tether.app.ActiveProfile
import dev.tether.app.AppState
import dev.tether.core.rpc.RpcException
import kotlinx.coroutines.CancellationException

val LocalApp = staticCompositionLocalOf<AppState> { error("AppState") }
val LocalNav = staticCompositionLocalOf<Navigator> { error("Navigator") }
/** 이 화면이 놓인 깊이. 전환 중인 이전 화면은 nav 가 아니라 자기 깊이를 봐야 한다. */
val LocalDepth = compositionLocalOf { 1 }
val LocalProfile = compositionLocalOf<ActiveProfile> { error("ActiveProfile") }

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

/** 이동이 붙은 화면 틀. */
@Composable
fun Page(title: String, back: Boolean = true, actions: @Composable RowScope.() -> Unit = {}, bottom: @Composable () -> Unit = {}, scroll: Boolean = true, content: @Composable ColumnScope.() -> Unit) {
    val nav = LocalNav.current
    PageFrame(title, if (back && LocalDepth.current > 1) ({ nav.back() }) else null, actions, bottom, scroll, content)
}

/** 앱의 뿌리들. 키와 앱 설정은 연결에 속하지 않으므로 따로 둔다. */
@Composable
fun RootTabs(current: Screen) {
    val nav = LocalNav.current; val c = Tok.color
    Column(Modifier.background(c.bg)) {
        Hairline()
        Row(Modifier.fillMaxWidth().selectableGroup()) {
            listOf(Triple(Screen.Connections, "연결", Ico.Server), Triple(Screen.Keys(), "키 관리", Ico.Key), Triple(Screen.AppSettings, "설정", Ico.Settings)).forEach { (s, name, icon) ->
                val on = s == current; val ink = if (on) c.ink else c.faint
                Row(Modifier.weight(1f).selectable(on, role = Role.Tab) { if (!on) { if (s == Screen.Connections) nav.reset(s) else nav.reset(Screen.Connections, s) } }.heightIn(min = Tok.size.bar), Arrangement.Center, Alignment.CenterVertically) {
                    Icon(icon, null, Modifier.size(Tok.size.icon), tint = ink); Spacer(Modifier.width(Tok.space.md))
                    Text(name, style = if (on) Tok.text.button else Tok.text.labelOff, color = ink)
                }
            }
        }
    }
}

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
fun duration(ms: Long): String = if (ms < 60_000) "%.1f초".format(ms / 1000.0) else "${ms / 60_000}분 ${ms / 1000 % 60}초"
fun openLink(context: Context, url: String) {
    try { context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
    catch (_: android.content.ActivityNotFoundException) { shareText(context, url) }
}
