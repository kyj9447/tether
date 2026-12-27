package dev.tether.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tether.core.image.OfflineException
import dev.tether.core.image.PreviewFile
import dev.tether.core.sync.ConnState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File

/** 파일에서 필요한 크기만큼만 풀어 읽는다. 원본 크기의 비트맵은 절대 만들지 않는다. */
object Decoder {
    private val gate = Semaphore(2)
    private val cache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 8).coerceAtMost(64L shl 20).toInt()) { override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount }

    fun sampleFor(width: Int, height: Int, maxEdge: Int): Int {
        var s = 1
        while (maxOf(width, height) / (s * 2) >= maxEdge) s *= 2
        // 한 변이 짧은 긴 그림도 픽셀 수 상한을 지킨다.
        while (width.toLong() / s * (height.toLong() / s) > maxEdge.toLong() * maxEdge * 2) s *= 2
        return s
    }

    suspend fun load(file: File, maxEdge: Int): Bitmap = cache["$maxEdge:${file.name}"] ?: withContext(Dispatchers.IO) {
        gate.withPermit {
            cache["$maxEdge:${file.name}"] ?: run {
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.path, o)
                if (o.outWidth <= 0 || o.outHeight <= 0) throw IllegalStateException("그림을 해석하지 못했습니다.")
                val opt = BitmapFactory.Options().apply { inSampleSize = sampleFor(o.outWidth, o.outHeight, maxEdge); inPreferredConfig = if (o.outMimeType == "image/jpeg") Bitmap.Config.RGB_565.takeIf { maxEdge <= 512 } ?: Bitmap.Config.ARGB_8888 else Bitmap.Config.ARGB_8888 }
                val b = BitmapFactory.decodeFile(file.path, opt) ?: throw IllegalStateException("그림을 해석하지 못했습니다.")
                cache.put("$maxEdge:${file.name}", b)
                b
            }
        }
    }
}

private class Shown(val bitmap: ImageBitmap, val preview: PreviewFile)

/** 대화 안의 그림. 서버가 만든 축소본만 받는다. 실패하면 멈추고 사용자가 누를 때만 다시 받는다. */
@Composable
fun RemoteImage(path: String, label: String, modifier: Modifier = Modifier) {
    val active = LocalProfile.current; val nav = LocalNav.current
    val conn by active.session.conn.collectAsStateWithLifecycle()
    val online = conn is ConnState.Online
    var shown by remember(path) { mutableStateOf<Shown?>(null) }
    var error by remember(path) { mutableStateOf<Throwable?>(null) }
    var attempt by remember(path) { mutableIntStateOf(0) }
    // 연결이 없어서 못 받은 경우에만 재접속 뒤 다시 요청한다.
    val offlineKey = if (error is OfflineException) online else null
    LaunchedEffect(path, attempt, offlineKey) {
        if (shown != null || (error != null && error !is OfflineException)) return@LaunchedEffect
        active.images.forgetOffline()
        try {
            val p = active.images.preview(path, 1024).getOrThrow()
            shown = Shown(Decoder.load(p.file, 1024).asImageBitmap(), p); error = null
        } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e }
    }
    val s = shown
    val info = s?.preview?.info
    Column(modifier) {
        Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainer) {
            if (s != null) Image(s.bitmap, label.ifEmpty { path.substringAfterLast('/') }, Modifier.heightIn(max = 340.dp).widthIn(max = 480.dp).clickable { nav.go(Screen.ImageView(path)) }, contentScale = ContentScale.Fit)
            else Column(Modifier.fillMaxWidth().height(120.dp).padding(12.dp), Arrangement.spacedBy(8.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
                val e = error
                if (e == null) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                else { Hint(describe(e)); if (e !is OfflineException) TextButton({ active.images.retry(path); error = null; attempt++ }) { Text("다시 받기") } }
            }
        }
        Hint(path.substringAfterLast('/') + (info?.let { ", ${it.originalWidth}×${it.originalHeight}, ${bytes(it.originalSize)}" } ?: ""), Modifier.padding(top = 4.dp, start = 2.dp))
    }
}

@Composable
fun ImageScreen(path: String) {
    val active = LocalProfile.current; val context = ctx(); val scope = rememberCoroutineScope()
    var preview by remember { mutableStateOf<PreviewFile?>(null) }
    var bitmap by remember { mutableStateOf<ImageBitmap?>(null) }
    var original by remember { mutableStateOf<File?>(null) }
    var progress by remember { mutableStateOf<Long?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(path, attempt) {
        try { val p = active.images.preview(path, 2048).getOrThrow(); preview = p; bitmap = Decoder.load(p.file, 2048).asImageBitmap() }
        catch (e: CancellationException) { throw e } catch (e: Exception) { error = describe(e) }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val f = original
        if (uri != null && f != null) scope.launch {
            try { withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri)!!.use { o -> f.inputStream().use { it.copyTo(o, 256 * 1024) } } } } catch (e: Exception) { error = "저장하지 못했습니다: ${e.message}" }
        }
    }
    fun fetchOriginal() {
        val p = preview ?: return
        progress = 0; error = null
        scope.launch {
            var last = 0L
            try {
                val f = active.images.original(path, p.info) { n -> if (n - last > 200_000 || n >= p.info.originalSize) { last = n; progress = n } }.getOrThrow()
                bitmap = Decoder.load(f, 2560).asImageBitmap(); original = f
            } catch (e: CancellationException) { throw e } catch (e: Exception) { error = describe(e) } finally { progress = null }
        }
    }

    Page(path.substringAfterLast('/'), scroll = false, bottom = {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), Arrangement.spacedBy(8.dp)) {
            error?.let { Notice(it, error = true) { TextButton({ error = null; if (bitmap == null) { active.images.retry(path); attempt++ } else { active.images.retry(path); fetchOriginal() } }) { Text("다시 받기") } } }
            preview?.info?.let { i ->
                Hint("원본 ${i.originalWidth}×${i.originalHeight}, ${bytes(i.originalSize)}" + if (original != null) ", 원본을 받아 표시 중" else ", 축소본 표시 중")
                val p = progress
                if (p != null) {
                    LinearProgressIndicator({ if (i.originalSize > 0) (p.toFloat() / i.originalSize).coerceIn(0f, 1f) else 0f }, Modifier.fillMaxWidth())
                    Row(verticalAlignment = Alignment.CenterVertically) { Hint("${bytes(p)} / ${bytes(i.originalSize)}", Modifier.weight(1f)); TextButton({ active.images.cancelOriginal(path); progress = null }) { Text("취소") } }
                } else if (original == null) SoftButton("원본 받기 (${bytes(i.originalSize)})", ::fetchOriginal, Modifier.fillMaxWidth(), Ico.Download)
                else SoftButton("휴대폰에 저장", { save.launch(path.substringAfterLast('/')) }, Modifier.fillMaxWidth(), Ico.Download)
            }
        }
    }) {
        var scale by remember { mutableFloatStateOf(1f) }; var offset by remember { mutableStateOf(Offset.Zero) }
        val t = rememberTransformableState { z, pan, _ -> scale = (scale * z).coerceIn(1f, 8f); offset = if (scale == 1f) Offset.Zero else offset + pan }
        Box(Modifier.fillMaxSize().clipToBounds().transformable(t).pointerInput(Unit) { detectTapGestures(onDoubleTap = { if (scale > 1f) { scale = 1f; offset = Offset.Zero } else scale = 2.5f }) }, Alignment.Center) {
            val b = bitmap
            if (b != null) Image(b, path, Modifier.fillMaxSize().graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y }, contentScale = ContentScale.Fit)
            else if (error == null) CircularProgressIndicator()
        }
    }
}
