package dev.tether.core

import dev.tether.core.model.*
import dev.tether.core.ssh.*
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.PublicKeyEntry
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.keyboard.DefaultKeyboardInteractiveAuthenticator
import org.apache.sshd.server.session.ServerSession
import org.apache.sshd.server.command.CommandFactory
import org.apache.sshd.server.shell.ProcessShellFactory
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.security.KeyPair
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** 실제 sshd 컨테이너가 필요한 시험 표시. */
interface RealSsh

fun json(s: String) = TetherJson.parseToJsonElement(s).jsonObject
fun b64(b: ByteArray): String = Base64.getEncoder().encodeToString(b)
fun samePublicKey(a: String, b: String) = a.split(' ').take(2) == b.split(' ').take(2)

suspend fun eventually(what: String, timeoutMs: Long = 10_000, cond: suspend () -> Boolean) {
    try { withTimeout(timeoutMs) { while (!cond()) delay(10) } } catch (e: TimeoutCancellationException) { throw AssertionError("시간 초과: $what") }
}

/** 프로세스 안에서 도는 진짜 SSH 서버. 인증 시도를 모두 기록한다. */
class LocalSshd : AutoCloseable {
    val passwordAttempts = AtomicInteger()
    val interactiveAttempts = AtomicInteger()
    val offeredKeys = CopyOnWriteArrayList<String>()
    @Volatile var accept: (String) -> Boolean = { false }
    val server: SshServer = SshServer.setUpDefaultServer()

    init {
        server.host = "127.0.0.1"
        server.port = 0
        rotateHostKey("ssh-ed25519")
        server.setPublickeyAuthenticator { _, key, _ ->
            val line = PublicKeyEntry.toString(key)
            offeredKeys += line
            accept(line)
        }
        // 실제 sshd 처럼 셸을 거쳐 실행한다.
        server.commandFactory = CommandFactory { ch, cmd -> ProcessShellFactory(cmd, "/bin/sh", "-c", cmd).createShell(ch) }
        server.subsystemFactories = listOf(SftpSubsystemFactory())
        server.start()
    }
    fun allowPasswords() {
        server.setPasswordAuthenticator { _, _, _ -> passwordAttempts.incrementAndGet(); true }
        server.keyboardInteractiveAuthenticator = object : DefaultKeyboardInteractiveAuthenticator() {
            override fun authenticate(s: ServerSession?, u: String?, r: MutableList<String>?): Boolean { interactiveAttempts.incrementAndGet(); return true }
        }
    }
    fun rotateHostKey(type: String) {
        val pair: KeyPair = KeyUtils.generateKeyPair(type, 256)
        server.keyPairProvider = KeyPairProvider.wrap(pair)
    }
    val target get() = SshTarget("127.0.0.1", server.port, "tester")
    override fun close() { server.stop(true) }
}

/** 계약대로 답하는 메모리 안의 서버. 빠뜨림·중복·끊김을 일부러 만들 수 있다. */
class FakeDaemon {
    private val events = LinkedHashMap<String, MutableList<ThreadEvent>>()
    val turnsStarted = CopyOnWriteArrayList<String>()
    private val turnByClient = HashMap<String, String>()
    val subscribeCalls = CopyOnWriteArrayList<Long>()
    val connections = CopyOnWriteArrayList<Conn>()
    @Volatile var dropOnce: Long? = null
    @Volatile var dropAlways: Long? = null
    @Volatile var duplicate = false
    /** turn.start 를 처리한 뒤 응답하지 않고 끊는다. */
    @Volatile var cutAfterTurnStart = false
    @Volatile var rejectTurn: Pair<String, String>? = null

    inner class Conn(private val input: InputStream, private val output: OutputStream) {
        val subs = HashSet<String>()
        fun run() = Thread {
            try { input.bufferedReader().forEachLine { handle(json(it)) } } catch (_: Exception) {}
            cut()
        }.apply { isDaemon = true; start() }
        fun write(o: JsonObject) = synchronized(output) { try { output.write((o.toString() + "\n").toByteArray()); output.flush() } catch (_: Exception) {} }
        fun cut() { runCatching { output.close() }; connections.remove(this) }
        fun event(e: ThreadEvent) {
            if (dropAlways == e.seq) return
            if (dropOnce == e.seq) { dropOnce = null; return }
            val n = buildJsonObject { put("jsonrpc", "2.0"); put("method", "event"); put("params", TetherJson.encodeToJsonElement(ThreadEvent.serializer(), e)) }
            write(n); if (duplicate) write(n)
        }
        private fun handle(m: JsonObject) {
            val p = m.obj("params")
            fun ok(r: JsonObjectBuilder.() -> Unit = {}) = write(buildJsonObject { put("jsonrpc", "2.0"); put("id", m["id"]!!); put("result", buildJsonObject(r)) })
            fun err(kind: String, msg: String) = write(buildJsonObject { put("jsonrpc", "2.0"); put("id", m["id"]!!); putJsonObject("error") { put("code", -32000); put("message", msg); putJsonObject("data") { put("kind", kind) } } })
            synchronized(this@FakeDaemon) {
                when (m.str("method")) {
                    "system.hello" -> ok { put("protocol", 1); put("server_version", "0.0.1"); put("server_id", "srv-1"); putJsonArray("capabilities") {}; put("future_field", 1) }
                    "project.list", "adapter.list", "thread.list" -> ok { putJsonArray("items") {}; putJsonArray("adapters") {} }
                    "config.get" -> ok { put("revision", 1); putJsonObject("document") {} }
                    "events.subscribe" -> {
                        val t = p.str("thread_id")!!; val after = p.long("after_seq")!!
                        subscribeCalls += after
                        subs += t
                        val all = events[t].orEmpty()
                        ok { put("last_seq", all.lastOrNull()?.seq ?: 0) }
                        all.filter { it.seq > after }.forEach { event(it) }
                    }
                    "events.unsubscribe" -> { subs -= p.str("thread_id")!!; ok() }
                    "turn.start" -> {
                        rejectTurn?.let { err(it.first, it.second); return }
                        val cid = p.str("client_id")!!; val t = p.str("thread_id")!!
                        val fresh = cid !in turnByClient
                        val id = turnByClient.getOrPut(cid) { "turn-${turnByClient.size + 1}" }
                        val cutNow = cutAfterTurnStart
                        if (cutNow) { cutAfterTurnStart = false; cut() }
                        if (fresh) { turnsStarted += cid; emit(t, "turn.started") { put("text", p.str("text")); put("client_id", cid) } }
                        if (!cutNow) ok { put("turn_id", id) }
                    }
                    else -> ok()
                }
            }
        }
    }

    fun changed(thread: String, deleted: Boolean = false) = connections.forEach {
        it.write(buildJsonObject { put("jsonrpc", "2.0"); put("method", "thread.changed"); putJsonObject("params") { putJsonObject("thread") { put("id", thread); put("project_id", "p"); put("title", "x"); if (deleted) { put("archived", true); put("deleted", true) } } } })
    }

    @Synchronized fun emit(thread: String, type: String, data: JsonObjectBuilder.() -> Unit = {}): ThreadEvent {
        val list = events.getOrPut(thread) { ArrayList() }
        val e = ThreadEvent(thread, (list.lastOrNull()?.seq ?: 0) + 1, 1000, "t", type, buildJsonObject(data))
        list += e
        connections.filter { thread in it.subs }.forEach { it.event(e) }
        return e
    }

    fun connect(): Pair<InputStream, OutputStream> {
        val toServer = PipedOutputStream(); val serverIn = PipedInputStream(toServer, 1 shl 20)
        val toClient = PipedOutputStream(); val clientIn = PipedInputStream(toClient, 1 shl 20)
        Conn(serverIn, toClient).also { connections += it }.run()
        return clientIn to toServer
    }
}

object NoSsh : SshConnection {
    override val isConnected = true
    override fun openExec(command: String): ExecChannel = throw UnsupportedOperationException()
    override suspend fun download(remotePath: String, dest: File, maxBytes: Long, onProgress: (Long) -> Unit) = throw UnsupportedOperationException()
    override suspend fun upload(source: UploadSource, remotePath: String, onProgress: (Long) -> Unit) = throw UnsupportedOperationException()
    override suspend fun removeRemote(remotePath: String) = throw UnsupportedOperationException()
    override fun close() = Unit
}
