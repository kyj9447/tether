package dev.tether.app.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import dev.tether.core.install.Downloader
import dev.tether.core.install.ReleaseBundle
import dev.tether.core.install.ReleaseException
import dev.tether.core.ssh.UploadSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlin.coroutines.coroutineContext

class FileSource(private val file: File) : UploadSource {
    override val size get() = file.length()
    override fun open(): InputStream = file.inputStream()
}

/** 폴더에 풀어 둔 배포 묶음. */
class DirBundle(private val dir: File) : ReleaseBundle {
    override val manifest get() = File(dir, "manifest.json").readBytes()
    override val signature get() = File(dir, "manifest.json.sig").readText()
    override fun artifact(name: String): UploadSource? = File(dir, name).takeIf { it.isFile && it.parentFile == dir }?.let(::FileSource)
}

object Bundles {
    private const val MAX = 512L * 1024 * 1024
    private val NAME = Regex("manifest\\.json(\\.sig)?|tether-[0-9A-Za-z._-]+")

    fun picked(context: Context) = File(context.noBackupFilesDir, "bundle").takeIf { File(it, "manifest.json").exists() && File(it, "manifest.json.sig").exists() }?.let(::DirBundle)

    /** 디버그 빌드에 넣어 둔 묶음. 자산은 압축될 수 있어 파일로 한 번 풀어 쓴다. */
    suspend fun fromAssets(context: Context): ReleaseBundle? = withContext(Dispatchers.IO) {
        val names = context.assets.list("bundle").orEmpty()
        if ("manifest.json" !in names || "manifest.json.sig" !in names) return@withContext null
        val dir = File(context.cacheDir, "asset-bundle").apply { deleteRecursively(); mkdirs() }
        names.forEach { n -> context.assets.open("bundle/$n").use { i -> File(dir, n).outputStream().use(i::copyTo) } }
        DirBundle(dir)
    }

    /** 사용자가 고른 파일들(zip 하나 또는 낱개 파일)을 앱 저장소로 복사한다. */
    suspend fun import(context: Context, uris: List<Uri>): ReleaseBundle = withContext(Dispatchers.IO) {
        val tmp = File(context.noBackupFilesDir, "bundle.new").apply { deleteRecursively(); mkdirs() }
        try {
            for (u in uris) {
                val name = displayName(context, u)
                val input = context.contentResolver.openInputStream(u) ?: throw ReleaseException("파일을 열지 못했습니다.")
                input.use { i ->
                    if (name.endsWith(".zip", true)) ZipInputStream(i.buffered()).use { z ->
                        while (true) { val e = z.nextEntry ?: break; val n = e.name.substringAfterLast('/'); if (!e.isDirectory && NAME.matches(n)) copy(z, File(tmp, n)) }
                    } else if (NAME.matches(name)) copy(i, File(tmp, name))
                }
            }
            if (!File(tmp, "manifest.json").exists() || !File(tmp, "manifest.json.sig").exists())
                throw ReleaseException("manifest.json 과 manifest.json.sig, 서버 파일(tether-…)을 함께 고르거나 이들을 담은 zip 을 고르세요.")
            val dir = File(context.noBackupFilesDir, "bundle").apply { deleteRecursively() }
            if (!tmp.renameTo(dir)) throw ReleaseException("파일을 저장하지 못했습니다.")
            DirBundle(dir)
        } finally { tmp.deleteRecursively() }
    }

    private fun copy(i: InputStream, f: File) {
        var n = 0L
        f.outputStream().use { o ->
            val buf = ByteArray(65536)
            while (true) { val r = i.read(buf); if (r < 0) break; n += r; if (n > MAX) throw ReleaseException("파일이 너무 큽니다."); o.write(buf, 0, r) }
        }
    }

    fun displayName(context: Context, uri: Uri): String = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/').orEmpty()
}

class HttpDownloader(private val dir: File) : Downloader {
    private fun open(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000; readTimeout = 30_000; instanceFollowRedirects = true
        if (responseCode != 200) { disconnect(); throw ReleaseException("받지 못했습니다 (HTTP $responseCode).") }
    }

    override suspend fun text(url: String, maxBytes: Int): ByteArray = withContext(Dispatchers.IO) {
        val c = open(url)
        try {
            val out = ByteArrayOutputStream(); val buf = ByteArray(8192)
            c.inputStream.use { while (true) { val n = it.read(buf); if (n < 0) break; out.write(buf, 0, n); if (out.size() > maxBytes) throw ReleaseException("내용이 너무 큽니다.") } }
            out.toByteArray()
        } finally { c.disconnect() }
    }

    override suspend fun file(url: String, size: Long, sha256: String, onProgress: (Long) -> Unit): UploadSource = withContext(Dispatchers.IO) {
        dir.mkdirs()
        val dest = File(dir, "tether-$sha256")
        if (dest.length() == size && hash(dest) == sha256) return@withContext FileSource(dest)
        val part = File(dir, "tether-$sha256.part")
        val c = open(url)
        try {
            c.inputStream.use { i -> part.outputStream().use { o ->
                val buf = ByteArray(65536); var n = 0L
                while (true) { coroutineContext.ensureActive(); val r = i.read(buf); if (r < 0) break; n += r; if (n > size) throw ReleaseException("파일이 배포 목록보다 큽니다."); o.write(buf, 0, r); onProgress(n) }
            } }
        } finally { c.disconnect() }
        if (hash(part) != sha256) { part.delete(); throw ReleaseException("받은 파일이 배포 목록과 다릅니다.") }
        if (!part.renameTo(dest)) throw ReleaseException("파일을 저장하지 못했습니다.")
        FileSource(dest)
    }

    private fun hash(f: File): String {
        val md = MessageDigest.getInstance("SHA-256"); val buf = ByteArray(65536)
        f.inputStream().use { while (true) { val n = it.read(buf); if (n < 0) break; md.update(buf, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
