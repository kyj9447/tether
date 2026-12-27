package dev.tether.core.image

import dev.tether.core.model.FilePreview
import dev.tether.core.rpc.TetherApi
import dev.tether.core.ssh.SshConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.security.MessageDigest

/** 아예 시도하지 못한 경우. 이것만 재접속 뒤에 다시 요청할 수 있다. */
class OfflineException : Exception("서버에 연결되어 있지 않습니다.")

class PreviewFile(val file: File, val info: FilePreview)

interface ImageRemote {
    suspend fun preview(path: String, maxEdge: Int): FilePreview
    suspend fun download(remotePath: String, dest: File, maxBytes: Long, onProgress: (Long) -> Unit)
}

class LinkImageRemote(private val api: () -> TetherApi?, private val ssh: () -> SshConnection?) : ImageRemote {
    private fun offline(): Nothing = throw OfflineException()
    override suspend fun preview(path: String, maxEdge: Int) = (api() ?: offline()).preview(path, maxEdge)
    override suspend fun download(remotePath: String, dest: File, maxBytes: Long, onProgress: (Long) -> Unit) =
        (ssh() ?: offline()).download(remotePath, dest, maxBytes, onProgress)
}

/**
 * 원격 이미지. 목록에는 서버가 만든 축소본만 쓰고 원본은 사용자가 요청할 때만 받는다.
 *
 * - 동시에 [maxConcurrent] 개까지만 받는다.
 * - 같은 파일을 여러 곳에서 요청해도 전송은 한 번이다.
 * - 실패는 기억해 두고 자동으로 다시 시도하지 않는다. [retry] 를 불러야 다시 받는다.
 */
class RemoteImages(
    private val dir: File,
    private val scope: CoroutineScope,
    private val remote: ImageRemote,
    maxConcurrent: Int = 2,
    private val maxPreviewBytes: Long = 8L * 1024 * 1024,
) {
    private val gate = Semaphore(maxConcurrent)
    private val originalGate = Semaphore(1)
    private val previews = HashMap<String, Deferred<Result<PreviewFile>>>()
    private val originals = HashMap<String, Deferred<Result<File>>>()

    suspend fun preview(path: String, maxEdge: Int): Result<PreviewFile> = job(previews, "$maxEdge:$path") {
        gate.withPermit {
            val info = remote.preview(path, maxEdge)
            val f = File(dir, "p-" + hash("${info.previewPath}|${info.originalSize}|${info.width}x${info.height}") + ".jpg")
            if (!f.exists()) fetch(info.previewPath, f, maxPreviewBytes) {}
            f.setLastModified(System.currentTimeMillis())
            PreviewFile(f, info)
        }
    }.await()

    /** 원본을 디스크로 흘려 받는다. 메모리에는 올리지 않는다. */
    suspend fun original(path: String, info: FilePreview, onProgress: (Long) -> Unit): Result<File> = job(originals, path) {
        originalGate.withPermit {
            val ext = path.substringAfterLast('.', "bin").lowercase().filter { it.isLetterOrDigit() }.take(5)
            val f = File(dir, "o-" + hash("$path|${info.originalSize}|${info.previewPath}") + ".$ext")
            if (!f.exists()) {
                val free = dir.apply { mkdirs() }.usableSpace
                if (info.originalSize > 0 && free < info.originalSize + 50L * 1024 * 1024) throw IllegalStateException("휴대폰 저장 공간이 부족합니다.")
                fetch(path, f, Long.MAX_VALUE, onProgress)
            }
            f
        }
    }.await()

    fun retry(path: String) = synchronized(this) {
        previews.keys.filter { it.endsWith(":$path") }.forEach { previews.remove(it) }
        originals.remove(path); Unit
    }

    /** 연결이 없어서 시도조차 못 한 항목만 지운다. 받다가 실패한 것은 사용자가 눌러야 다시 받는다. */
    fun forgetOffline() = synchronized(this) {
        for (m in listOf(previews, originals)) m.values.removeAll { it.isCompleted && (it.isCancelled || it.getCompleted().exceptionOrNull() is OfflineException) }
    }

    fun cancelOriginal(path: String) { synchronized(this) { originals.remove(path) }?.cancel() }

    private fun <T> job(map: HashMap<String, Deferred<Result<T>>>, key: String, block: suspend () -> T): Deferred<Result<T>> = synchronized(this) {
        map[key]?.takeIf { !it.isCancelled } ?: scope.async {
            try { Result.success(block()) } catch (e: CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }
        }.also { map[key] = it }
    }

    private suspend fun fetch(remotePath: String, dest: File, max: Long, onProgress: (Long) -> Unit) {
        dir.mkdirs()
        val part = File.createTempFile("dl-", ".part", dir)
        try {
            remote.download(remotePath, part, max, onProgress)
            if (!part.renameTo(dest)) throw IllegalStateException("파일을 저장하지 못했습니다.")
        } finally { part.delete() }
    }

    /** 오래 안 쓴 파일부터 지워 [maxBytes] 아래로 줄인다. */
    fun trim(maxBytes: Long) {
        dir.listFiles { f -> f.name.endsWith(".part") }?.forEach { it.delete() }
        val files = dir.listFiles()?.sortedByDescending { it.lastModified() } ?: return
        var sum = 0L
        files.forEach { sum += it.length(); if (sum > maxBytes) it.delete() }
    }

    private fun hash(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).take(16).joinToString("") { "%02x".format(it) }
}

object ImagePaths {
    private val EXT = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp")
    private val IN_TEXT = Regex("""(?:~?/|\./|\.\./)?[^\s`'"()<>\[\]|,;:*]+\.(?:png|jpe?g|webp|gif|bmp)(?![\w./-])""", RegexOption.IGNORE_CASE)

    fun isImage(path: String) = path.substringAfterLast('/').substringAfterLast('.', "").lowercase() in EXT

    fun find(text: String, limit: Int = 6): List<String> =
        IN_TEXT.findAll(text.take(200_000)).map { it.value }.filter { "://" !in it && !it.startsWith("//") }.distinct().take(limit).toList()

    /** 프로젝트 기준 상대 경로를 절대 경로로 바꾼다. 홈(~)과 URL 은 서버가 풀 수 없으므로 뺀다. */
    fun resolve(path: String, projectPath: String?): String? = when {
        "://" in path && !path.startsWith("file://") -> null
        path.startsWith("file://") -> path.removePrefix("file://")
        path.startsWith("/") -> path
        path.startsWith("~") || projectPath == null -> null
        else -> {
            val parts = ArrayList<String>()
            (projectPath.trimEnd('/') + "/" + path).split('/').forEach { if (it == "..") parts.removeLastOrNull() else if (it.isNotEmpty() && it != ".") parts += it }
            "/" + parts.joinToString("/")
        }
    }
}
