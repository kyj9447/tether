package dev.tether.ssh

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** [cloudflare] 면 [host] 는 Cloudflare Tunnel 의 공개 호스트 이름이고 [port] 는 그 TLS 포트(443)다. */
data class SshTarget(val host: String, val port: Int, val user: String, val cloudflare: Boolean = false)

/** 인증 수단은 개인키 하나뿐이다. [passphrase] 는 기기 안에서 키를 푸는 데만 쓰고 서버로 보내지 않는다. */
class SshCredentials(val privateKey: ByteArray, val passphrase: ByteArray?)

/** 고정한 호스트 키. blob 전체를 비교하고 지문은 표시용이다. */
data class HostKey(val type: String, val keyBase64: String, val fingerprint: String)

sealed class SshException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** 처음 보는 호스트. 사용자가 지문을 확인하기 전에는 인증을 시도하지 않는다. */
    class HostKeyUnknown(val presented: HostKey) : SshException("처음 접속하는 호스트입니다.")
    class HostKeyChanged(val pinned: HostKey, val presented: HostKey) : SshException("호스트 키가 바뀌었습니다. 연결을 차단했습니다.")
    class AuthFailed(message: String) : SshException(message)
    /** 암호가 걸린 키인데 기기에 암호를 저장하지 않았다. */
    class PassphraseNeeded(val keyId: String) : SshException("키의 암호를 입력해야 합니다.")
    class KeyUnusable(message: String) : SshException(message)
    class Network(message: String, cause: Throwable?) : SshException(message, cause)
    class Protocol(message: String, cause: Throwable? = null) : SshException(message, cause)
    class RemoteFile(message: String, val missing: Boolean, cause: Throwable?) : SshException(message, cause)
}

interface ExecChannel : Closeable {
    val stdin: OutputStream
    val stdout: InputStream
    val stderr: InputStream
    /** 채널이 닫힌 뒤의 종료 코드. 아직 모르면 -1. */
    val exitStatus: Int
}

interface SshConnection : Closeable {
    val isConnected: Boolean
    fun openExec(command: String): ExecChannel
    /** 원격 파일을 메모리에 올리지 않고 [dest] 로 흘려 쓴다. */
    suspend fun download(remotePath: String, dest: File, maxBytes: Long = Long.MAX_VALUE, onProgress: (Long) -> Unit = {})
    /** 이미 올라간 만큼은 건너뛰고 이어서 올린다. 부모 디렉터리도 만든다. */
    suspend fun upload(source: UploadSource, remotePath: String, onProgress: (Long) -> Unit = {})
    suspend fun removeRemote(remotePath: String)
}

interface UploadSource {
    val size: Long
    fun open(): InputStream
}

fun interface SshConnector {
    suspend fun connect(target: SshTarget, credentials: SshCredentials, pinned: HostKey?): SshConnection
}

class ExecResult(val exitCode: Int, val stdout: String, val stderr: String)

@OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)
/** 짧은 명령 하나를 실행하고 끝까지 기다린다. stdout 은 줄 단위로 [onLine] 에도 전달한다. */
suspend fun SshConnection.exec(
    command: String, stdin: ByteArray? = null, timeoutMs: Long = 30_000, onLine: (String) -> Unit = {},
): ExecResult = withTimeout(timeoutMs) {
    val ch = runInterruptible(Dispatchers.IO) { openExec(command) }
    val closer = coroutineContext[kotlinx.coroutines.Job]!!.invokeOnCompletion(onCancelling = true) { ch.close() }
    try {
        coroutineScope {
            val err = async(Dispatchers.IO) { runCatching { ch.stderr.readLimited(64 * 1024) }.getOrDefault("") }
            val feeder = async(Dispatchers.IO) {
                try { stdin?.let { ch.stdin.write(it); ch.stdin.flush() }; ch.stdin.close() } catch (_: IOException) {}
            }
            val out = StringBuilder()
            runInterruptible(Dispatchers.IO) {
                ch.stdout.bufferedReader().forEachLine {
                    if (out.length < 2 * 1024 * 1024) out.append(it).append('\n')
                    onLine(it)
                }
            }
            feeder.await()
            val e = err.await()
            var spins = 0
            while (ch.exitStatus == -1 && spins++ < 100) delay(20)
            ExecResult(ch.exitStatus, out.toString(), e)
        }
    } finally {
        closer.dispose()
        ch.close()
    }
}

private fun InputStream.readLimited(max: Int): String {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(8192)
    while (true) {
        val n = read(buf)
        if (n < 0) break
        if (out.size() < max) out.write(buf, 0, minOf(n, max - out.size()))
    }
    return out.toString("UTF-8")
}

/** POSIX sh 용 작은따옴표 인용. */
fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"
