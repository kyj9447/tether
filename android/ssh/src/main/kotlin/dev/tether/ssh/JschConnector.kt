package dev.tether.ssh

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpException
import com.jcraft.jsch.SftpProgressMonitor
import com.jcraft.jsch.SocketFactory
import com.jcraft.jsch.UserInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Base64
import javax.net.ssl.SSLSocketFactory

class JschConnector(
    private val connectTimeoutMs: Int = 15_000,
    private val keepAliveMs: Int = 15_000,
    private val keepAliveMisses: Int = 2,
    private val tls: () -> SSLSocketFactory = { SSLSocketFactory.getDefault() as SSLSocketFactory },
) : SshConnector {

    override suspend fun connect(target: SshTarget, credentials: SshCredentials, pinned: HostKey?): SshConnection {
        SshCrypto.init()
        val jsch = JSch()
        val pins = PinnedRepository(pinned)
        jsch.hostKeyRepository = pins
        try {
            jsch.addIdentity("tether", credentials.privateKey, null, credentials.passphrase)
        } catch (e: JSchException) {
            throw SshException.KeyUnusable("저장된 개인키를 읽지 못했습니다.")
        }
        val identity = jsch.identityRepository.identities.firstOrNull()
        if (identity == null || identity.isEncrypted) throw SshException.KeyUnusable("개인키의 암호가 필요합니다.")

        val session = jsch.getSession(target.user, target.host, target.port)
        val sockets = TrackingSocketFactory(connectTimeoutMs, if (target.cloudflare) tls else null)
        session.setSocketFactory(sockets)
        session.setConfig("PreferredAuthentications", "publickey")
        session.setConfig("StrictHostKeyChecking", "yes")
        session.setConfig("prefer_known_host_key_types", "yes")
        session.serverAliveInterval = keepAliveMs
        session.serverAliveCountMax = keepAliveMisses
        session.setDaemonThread(true)

        val job = currentCoroutineContext()[Job]
        // 취소되면 소켓을 닫아 막힌 connect 를 깨운다.
        val handle = job.onCancelling { sockets.close() }
        try {
            withContext(Dispatchers.IO) { session.connect(connectTimeoutMs) }
        } catch (e: Throwable) {
            session.disconnect()
            sockets.close()
            if (job?.isCancelled == true) throw CancellationException("연결 취소")
            throw classify(e, pins, target)
        } finally {
            handle?.dispose()
        }
        return JschConnection(session)
    }

    private fun classify(e: Throwable, pins: PinnedRepository, target: SshTarget): Throwable {
        if (e is CancellationException) return e
        val presented = pins.presented
        if (pins.rejected && presented != null) {
            val pinned = pins.pinned ?: return SshException.HostKeyUnknown(presented)
            return SshException.HostKeyChanged(pinned, presented)
        }
        val chain = generateSequence(e) { it.cause }.take(8).toList()
        chain.filterIsInstance<RefusedAuthException>().firstOrNull()?.let { return SshException.AuthFailed(it.message!!) }
        chain.filterIsInstance<TunnelException>().firstOrNull()?.let { return SshException.Network(it.message!!, e) }
        val msg = e.message.orEmpty()
        return when {
            msg.startsWith("Auth fail") || msg.contains("Auth cancel") || msg.contains("Too many authentication failures") || msg.contains("USERAUTH") ->
                SshException.AuthFailed("서버가 이 공개키를 받아들이지 않았습니다. ${target.user} 계정에 공개키가 등록되지 않았을 가능성이 큽니다.")
            chain.any { it is java.net.UnknownHostException } -> SshException.Network("호스트를 찾을 수 없습니다: ${target.host}", e)
            msg.contains("Algorithm negotiation fail") -> SshException.Protocol("서버와 공통으로 지원하는 암호 방식이 없습니다. (${msg.take(200)})", e)
            msg.contains("timeout", true) || msg.contains("timed out", true) -> SshException.Network("연결 시간이 초과되었습니다.", e)
            msg.contains("refused", true) -> SshException.Network("서버가 연결을 거부했습니다. 주소와 포트를 확인하세요.", e)
            else -> SshException.Network("SSH 연결에 실패했습니다: ${msg.ifEmpty { e.javaClass.simpleName }.take(200)}", e)
        }
    }
}

@OptIn(InternalCoroutinesApi::class)
private fun Job?.onCancelling(block: () -> Unit) =
    this?.invokeOnCompletion(onCancelling = true) { if (it != null) block() }

/** 고정한 키 하나만 아는 저장소. 처음 보는 키는 기록만 하고 거부하므로 확인 전에는 인증까지 가지 않는다. */
private class PinnedRepository(val pinned: HostKey?) : HostKeyRepository {
    @Volatile var presented: HostKey? = null
    @Volatile var rejected = false

    override fun check(host: String?, key: ByteArray): Int {
        val seen = HostKey(PublicBlob.type(key), Base64.getEncoder().encodeToString(key), PublicBlob.fingerprint(key))
        presented = seen
        if (pinned != null && pinned.keyBase64 == seen.keyBase64) return HostKeyRepository.OK
        rejected = true
        return if (pinned == null) HostKeyRepository.NOT_INCLUDED else HostKeyRepository.CHANGED
    }

    override fun add(hostkey: com.jcraft.jsch.HostKey?, ui: UserInfo?) = Unit
    override fun remove(host: String?, type: String?) = Unit
    override fun remove(host: String?, type: String?, key: ByteArray?) = Unit
    override fun getKnownHostsRepositoryID() = "tether-pin"
    override fun getHostKey(): Array<com.jcraft.jsch.HostKey> = getHostKey(null, null)
    override fun getHostKey(host: String?, type: String?): Array<com.jcraft.jsch.HostKey> {
        val p = pinned ?: return emptyArray()
        if (type != null && type != p.type) return emptyArray()
        return arrayOf(com.jcraft.jsch.HostKey(host ?: "pinned", Base64.getDecoder().decode(p.keyBase64)))
    }
}

private class TrackingSocketFactory(private val timeoutMs: Int, private val tls: (() -> SSLSocketFactory)?) : SocketFactory {
    private var tunnel: CloudflareTunnel? = null
    @Volatile private var socket: Socket? = null
    @Volatile private var closed = false

    override fun createSocket(host: String, port: Int): Socket {
        val s = Socket()
        socket = s
        if (closed) { s.close(); throw IOException("closed") }
        s.tcpNoDelay = true
        s.connect(InetSocketAddress(host, port), timeoutMs)
        if (tls == null) return s
        try {
            s.soTimeout = timeoutMs
            return CloudflareTunnel(s, host, port, tls.invoke()).also { tunnel = it }.socket
        } catch (e: Throwable) { s.close(); throw e }
    }
    override fun getInputStream(socket: Socket): InputStream = tunnel?.input ?: socket.getInputStream()
    override fun getOutputStream(socket: Socket): OutputStream = tunnel?.output ?: socket.getOutputStream()
    fun close() { closed = true; runCatching { socket?.close() } }
}

private class JschConnection(private val session: Session) : SshConnection {
    override val isConnected get() = session.isConnected

    override fun openExec(command: String): ExecChannel {
        try {
            val ch = session.openChannel("exec") as ChannelExec
            ch.setCommand(command)
            ch.setPty(false)
            val out = ch.outputStream
            val inp = ch.inputStream
            val err = ch.errStream
            try { ch.connect(15_000) } catch (e: JSchException) { ch.disconnect(); throw e }
            return object : ExecChannel {
                override val stdin = out
                override val stdout = inp
                override val stderr = err
                override val exitStatus get() = ch.exitStatus
                override fun close() = ch.disconnect()
            }
        } catch (e: JSchException) {
            throw SshException.Network("SSH 채널을 열지 못했습니다.", e)
        }
    }

    private suspend fun <T> sftp(block: (ChannelSftp) -> T): T {
        val job = currentCoroutineContext()[Job]
        var channel: ChannelSftp? = null
        val handle = job.onCancelling { channel?.disconnect() }
        try {
            return runInterruptible(Dispatchers.IO) {
                val ch = session.openChannel("sftp") as ChannelSftp
                channel = ch
                ch.connect(15_000)
                block(ch)
            }
        } catch (e: SftpException) {
            if (job?.isCancelled == true) throw CancellationException("전송 취소")
            if (!session.isConnected) throw SshException.Network("전송 중에 연결이 끊겼습니다.", e)
            val missing = e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE
            throw SshException.RemoteFile(if (missing) "원격 파일이 없습니다." else "SFTP 전송에 실패했습니다: ${e.message?.take(160)}", missing, e)
        } catch (e: JSchException) {
            if (job?.isCancelled == true) throw CancellationException("전송 취소")
            throw SshException.Network("SFTP 채널을 열지 못했습니다.", e)
        } finally {
            handle?.dispose()
            channel?.disconnect()
        }
    }

    override suspend fun download(remotePath: String, dest: File, maxBytes: Long, onProgress: (Long) -> Unit) = sftp { ch ->
        var over = false
        var done = 0L
        dest.outputStream().buffered(256 * 1024).use { out ->
            ch.get(glob(remotePath), out, monitor { n -> done += n; onProgress(done); over = done > maxBytes; !over })
        }
        if (over) throw SftpException(ChannelSftp.SSH_FX_FAILURE, "크기 제한을 넘었습니다")
    }

    override suspend fun upload(source: UploadSource, remotePath: String, onProgress: (Long) -> Unit) = sftp { ch ->
        mkdirs(ch, remotePath.substringBeforeLast('/', ""))
        val existing = try { ch.stat(glob(remotePath)).size } catch (e: SftpException) { 0L }
        if (existing == source.size) { onProgress(existing); return@sftp }
        val mode = if (existing in 1 until source.size) ChannelSftp.RESUME else ChannelSftp.OVERWRITE
        var done = if (mode == ChannelSftp.RESUME) existing else 0L
        source.open().use { ch.put(it, glob(remotePath), monitor { n -> done += n; onProgress(done); true }, mode) }
        val size = ch.stat(glob(remotePath)).size
        if (size != source.size) throw SftpException(ChannelSftp.SSH_FX_FAILURE, "올린 크기가 다릅니다 ($size / ${source.size})")
    }

    override suspend fun removeRemote(remotePath: String) = sftp { ch ->
        try { ch.rm(glob(remotePath)) } catch (e: SftpException) { if (e.id != ChannelSftp.SSH_FX_NO_SUCH_FILE) throw e }
    }

    private fun mkdirs(ch: ChannelSftp, dir: String) {
        if (dir.isEmpty()) return
        try { ch.stat(glob(dir)); return } catch (_: SftpException) {}
        mkdirs(ch, dir.substringBeforeLast('/', ""))
        try { ch.mkdir(glob(dir)) } catch (e: SftpException) { ch.stat(glob(dir)) }
    }

    /** JSch 는 원격 경로의 * ? \ 를 패턴으로 해석하므로 막아 둔다. */
    private fun glob(path: String) = buildString { path.forEach { if (it == '*' || it == '?' || it == '\\') append('\\'); append(it) } }

    private fun monitor(onCount: (Long) -> Boolean) = object : SftpProgressMonitor {
        override fun init(op: Int, src: String?, dest: String?, max: Long) = Unit
        override fun count(count: Long) = onCount(count)
        override fun end() = Unit
    }

    override fun close() = session.disconnect()
}
