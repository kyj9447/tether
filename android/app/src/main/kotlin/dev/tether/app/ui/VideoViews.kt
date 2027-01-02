package dev.tether.app.ui

import dev.tether.design.*
import android.widget.MediaController
import android.widget.VideoView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import dev.tether.core.model.FilePreview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** 대화 안의 영상. 눌러야 받는다. */
@Composable
fun VideoRow(path: String) {
    val nav = LocalNav.current
    Surface({ nav.go(Screen.VideoView(path)) }, Modifier.fillMaxWidth(), shape = Tok.shape.box, color = Tok.color.panel) {
        Row(Modifier.padding(Tok.space.lg), verticalAlignment = Alignment.CenterVertically) { Icon(Ico.Play, null, tint = Tok.color.ink); Spacer(Modifier.width(Tok.space.lg)); Column { Text("영상 보기", style = Tok.text.subhead); Hint(path.substringAfterLast('/')) } }
    }
}

@Composable
fun VideoScreen(path: String) {
    val active = LocalProfile.current; val context = ctx(); val scope = rememberCoroutineScope()
    var file by remember { mutableStateOf<File?>(null) }; var done by remember { mutableLongStateOf(0) }; var total by remember { mutableLongStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }; var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(path, attempt) {
        try {
            val e = active.session.requireApi().listDir(path.substringBeforeLast('/').ifEmpty { "/" }).entries.firstOrNull { it.path == path } ?: throw IllegalStateException("서버에 영상 파일이 없습니다.")
            total = e.size ?: 0
            file = active.images.original(path, FilePreview("${e.modifiedAt}", 0, 0, originalSize = total)) { done = it }.getOrThrow()
        } catch (e: CancellationException) { throw e } catch (e: Exception) { error = describe(e) }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(if (path.endsWith(".webm", true)) "video/webm" else "video/mp4")) { uri ->
        val f = file
        if (uri != null && f != null) scope.launch { try { withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri)!!.use { o -> f.inputStream().use { it.copyTo(o) } } } } catch (e: Exception) { error = "저장하지 못했습니다: ${e.message}" } }
    }
    Page(path.substringAfterLast('/'), scroll = false, bottom = {
        Column(Modifier.padding(horizontal = Tok.space.xl, vertical = Tok.space.md), Arrangement.spacedBy(Tok.space.md)) {
            error?.let { Notice(it, error = true) { if (file == null) TextBtn({ error = null; active.images.retry(path); attempt++ }) { Text("다시 받기") } } }
            if (file != null) SoftButton("휴대폰에 저장", { save.launch(path.substringAfterLast('/')) }, Modifier.fillMaxWidth(), Ico.Download)
        }
    }) {
        val f = file
        Box(Modifier.fillMaxSize(), Alignment.Center) {
            if (f != null) AndroidView({ c ->
                VideoView(c).apply {
                    setMediaController(MediaController(c).also { it.setAnchorView(this) })
                    setOnPreparedListener { it.isLooping = true; start() }
                    setOnErrorListener { _, _, _ -> error = "이 휴대폰에서 재생할 수 없는 영상입니다. 저장한 뒤 다른 앱으로 여세요."; true }
                    setVideoPath(f.path)
                }
            }, Modifier.fillMaxWidth(), onRelease = { it.stopPlayback() })
            else if (error == null) Column(horizontalAlignment = Alignment.CenterHorizontally) { Spinner(Tok.size.spinnerBig); Spacer(Modifier.height(Tok.space.md)); if (total > 0) Hint("${bytes(done)} / ${bytes(total)}") }
        }
    }
}
