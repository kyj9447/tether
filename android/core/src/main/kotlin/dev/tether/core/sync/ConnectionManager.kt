package dev.tether.core.sync

import dev.tether.core.model.Hello
import dev.tether.core.model.PROTOCOL_VERSION
import dev.tether.core.model.Version
import dev.tether.core.model.int
import dev.tether.core.model.str
import dev.tether.core.rpc.RpcClient
import dev.tether.core.rpc.RpcException
import dev.tether.core.rpc.TetherApi
import dev.tether.core.ssh.SshConnection
import dev.tether.core.ssh.SshException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random

const val BRIDGE_COMMAND = "~/.local/share/tether/current/tether bridge"

class NotInstalledException : Exception("서버에 Tether 가 설치되어 있지 않습니다.")
/** 앱이 서버보다 낮아 연결하지 않는다. 앱을 올려야 한다. */
class AppOutdatedException(val appVersion: String, val serverVersion: String?, val updateUrl: String?) :
    Exception("앱 $appVersion 이 서버${serverVersion?.let { " $it" }.orEmpty()} 보다 낮아 연결할 수 없습니다. 앱을 업데이트하세요. 서버의 작업은 계속됩니다.")
/** 서버가 너무 오래되어 이 앱과 말이 통하지 않는다. */
class ServerOutdatedException(server: String?) : Exception("서버${server?.let { " $it" }.orEmpty()} 가 오래되어 이 앱과 연결할 수 없습니다. 서버를 업데이트하세요.")

class Link(val ssh: SshConnection, val rpc: RpcClient, val api: TetherApi, val hello: Hello) {
    fun close() { rpc.close(); ssh.close() }
}

sealed interface ConnState {
    data object Offline : ConnState
    data class Connecting(val attempt: Int) : ConnState
    class Online(val link: Link) : ConnState
    /** 잠시 뒤 자동으로 다시 시도한다. */
    data class Waiting(val attempt: Int, val delayMs: Long, val error: String) : ConnState
    /** 사용자가 조치해야 풀린다. 자동으로 재시도하지 않는다. */
    data class Blocked(val cause: Throwable) : ConnState
}

/** SSH 연결 위에 bridge 를 띄우고 hello 까지 마친다. */
suspend fun openLink(ssh: SshConnection, clientVersion: String, command: String = BRIDGE_COMMAND): Link {
    val ch = runInterruptible(Dispatchers.IO) { ssh.openExec(command) }
    val errTail = StringBuilder()
    Thread({
        runCatching {
            val buf = ByteArray(4096)
            while (true) {
                val n = ch.stderr.read(buf); if (n < 0) break
                synchronized(errTail) { errTail.append(String(buf, 0, n)); if (errTail.length > 8192) errTail.delete(0, errTail.length - 4096) }
            }
        }
    }, "tether-stderr").apply { isDaemon = true; start() }
    val rpc = RpcClient(ch.stdout, ch.stdin, onClose = { ch.close() }).start()
    val api = TetherApi(rpc)
    try {
        val hello = api.hello(clientVersion)
        if (hello.protocol != PROTOCOL_VERSION) throw if (hello.protocol > PROTOCOL_VERSION) AppOutdatedException(clientVersion, hello.serverVersion, null) else ServerOutdatedException(hello.serverVersion)
        if (Version.lower(clientVersion, hello.serverVersion)) throw AppOutdatedException(clientVersion, hello.serverVersion, null)
        return Link(ssh, rpc, api, hello)
    } catch (e: Throwable) {
        // 채널이 이미 끝났다면 종료 코드가 조금 늦게 도착할 수 있다.
        withContext(NonCancellable) { if (e is RpcException.OutcomeUnknown) withTimeoutOrNull(1000) { while (ch.exitStatus == -1) delay(20) } }
        val status = ch.exitStatus
        rpc.close()
        val err = synchronized(errTail) { errTail.toString().trim() }
        throw when {
            e is CancellationException -> e
            status == 127 || status == 126 -> NotInstalledException()
            e is RpcException.Remote && e.kind in setOf("client_outdated", "unsupported_protocol") -> {
                val server = e.data.str("server_version")
                // 부가 정보를 주지 않는 0.1.2 이하 서버는 앱보다 오래된 것이다.
                if (e.kind == "client_outdated" || (e.data.int("protocol") ?: 0) > PROTOCOL_VERSION) AppOutdatedException(clientVersion, server, e.data.str("update_url"))
                else ServerOutdatedException(server)
            }
            status > 0 -> SshException.Protocol("서버 프로그램이 종료되었습니다 (코드 $status). ${err.takeLast(300)}".trim(), e)
            else -> e
        }
    }
}

/**
 * 연결을 유지한다. 일시적인 실패는 1초에서 30초까지 늘려 가며 계속 시도하고, 호스트 키 변경·인증 실패·미설치처럼
 * 다시 해도 소용없는 실패는 멈추고 이유를 보여 준다.
 */
class ConnectionManager(
    private val scope: CoroutineScope,
    private val connect: suspend () -> Link,
    private val baseDelayMs: Long = 1_000,
    private val maxDelayMs: Long = 30_000,
    private val stableMs: Long = 10_000,
    private val random: Random = Random.Default,
) {
    private val _state = MutableStateFlow<ConnState>(ConnState.Offline)
    val state: StateFlow<ConnState> = _state
    private val kick = Channel<Unit>(Channel.CONFLATED)
    private var job: Job? = null

    /** 켜져 있지 않으면 시작하고, 기다리는 중이면 즉시 다시 시도한다. */
    @Synchronized fun start() {
        if (job?.isActive == true) { if (_state.value is ConnState.Waiting || _state.value is ConnState.Blocked) kick.trySend(Unit); return }
        while (kick.tryReceive().isSuccess) Unit
        job = scope.launch { run() }
    }

    @Synchronized fun stop() {
        job?.cancel(); job = null
        (_state.value as? ConnState.Online)?.link?.close()
        _state.value = ConnState.Offline
    }

    /** 네트워크가 바뀌는 등 지금 연결이 의심스러울 때 끊고 곧바로 다시 잇는다. */
    fun reconnect() {
        (_state.value as? ConnState.Online)?.link?.close()
        start()
        kick.trySend(Unit)
    }

    private suspend fun run() {
        var failures = 0
        while (true) {
            _state.value = ConnState.Connecting(failures + 1)
            val error: Throwable? = try {
                val link = connect()
                try {
                    _state.value = ConnState.Online(link)
                    val stable = withTimeoutOrNull(stableMs) { link.rpc.awaitClosed(); false } ?: true
                    if (stable) failures = 0
                    link.rpc.awaitClosed()
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) { link.close() }
                }
            } catch (e: CancellationException) { throw e } catch (e: Throwable) { e }
            if (error != null && isFatal(error)) {
                _state.value = ConnState.Blocked(error)
                while (kick.tryReceive().isSuccess) Unit
                kick.receive()
                failures = 0
                continue
            }
            failures++
            // 잘 쓰다가 끊긴 첫 번째는 바로 다시 붙는다.
            val base = if (failures == 1) baseDelayMs / 4 else (baseDelayMs shl (failures - 2).coerceAtMost(10)).coerceAtMost(maxDelayMs)
            val wait = base + random.nextLong(base / 4 + 1)
            _state.value = ConnState.Waiting(failures, wait, error?.message ?: "연결이 끊겼습니다.")
            withTimeoutOrNull(wait) { kick.receive() }
        }
    }

    companion object {
        fun isFatal(e: Throwable) = e is SshException.HostKeyUnknown || e is SshException.HostKeyChanged || e is SshException.AuthFailed ||
            e is SshException.KeyUnusable || e is SshException.PassphraseNeeded || e is NotInstalledException || e is AppOutdatedException || e is ServerOutdatedException
    }
}
