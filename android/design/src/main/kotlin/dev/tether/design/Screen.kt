package dev.tether.design

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** 오류를 화면의 글로 바꾸는 방법. 앱이 서버 오류까지 풀어 쓰게 바꿔 끼운다. */
val LocalErrorText = staticCompositionLocalOf<(Throwable) -> String> { { it.message ?: it.javaClass.simpleName } }

/** 버튼 하나의 비동기 동작. 중복 실행을 막고 오류를 화면에 남긴다. */
@Stable
class Action(private val scope: CoroutineScope, private val describe: (Throwable) -> String) {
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
@Composable fun rememberAction(): Action { val s = rememberCoroutineScope(); val d = LocalErrorText.current; return remember { Action(s, d) } }

/** 모든 화면의 틀: 제목, 내용, 아래 고정 영역. */
@Composable
fun PageFrame(title: String, onBack: (() -> Unit)?, actions: @Composable RowScope.() -> Unit = {}, bottom: @Composable () -> Unit = {}, scroll: Boolean = true, content: @Composable ColumnScope.() -> Unit) {
    Scaffold(
        topBar = { Header(title, onBack, actions = actions) },
        bottomBar = { Box(Modifier.navigationBarsPadding().imePadding()) { bottom() } },
        containerColor = Tok.color.bg,
    ) { pad ->
        val m = Modifier.fillMaxSize().padding(pad).consumeWindowInsets(pad).imePadding()
        Column((if (scroll) m.verticalScroll(rememberScrollState()) else m).padding(horizontal = Tok.space.xl), Arrangement.spacedBy(Tok.space.lg)) {
            Spacer(Modifier.height(Tok.space.xxs))
            content()
            if (scroll) Spacer(Modifier.height(Tok.space.xxl))
        }
    }
}

/** 이름과 값 한 줄. */
@Composable fun Pair2(k: String, v: String) = Row(Modifier.fillMaxWidth()) { Hint(k, Modifier.width(Tok.size.keyColumn)); Text(v, style = Tok.text.note) }

fun copyText(context: Context, text: String, label: String = "Tether") {
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, text))
    // Android 13 부터는 시스템이 직접 알려 준다.
    if (android.os.Build.VERSION.SDK_INT < 33) Toast.makeText(context, "복사했습니다", Toast.LENGTH_SHORT).show()
}
fun shareText(context: Context, text: String) = context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null))

fun dateTime(at: Long): String = java.text.SimpleDateFormat("M월 d일 HH:mm", java.util.Locale.KOREA).format(java.util.Date(at))
@Composable fun ctx(): Context = LocalContext.current
