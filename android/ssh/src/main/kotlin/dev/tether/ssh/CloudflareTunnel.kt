package dev.tether.ssh

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** 사용자에게 그대로 보여 줄 말이 담긴 오류. */
internal class TunnelException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * `cloudflared access ssh` 가 하는 일을 앱 안에서 한다: TLS 위의 WebSocket 을 열고 SSH 바이트를 바이너리 프레임에 그대로 싣는다.
 * SSH 는 이 안에서 끝과 끝으로 암호화되고, 호스트 키 확인과 공개키 인증도 직접 접속할 때와 같다.
 */
internal class CloudflareTunnel(raw: Socket, private val host: String, port: Int, tls: SSLSocketFactory) {
    val socket: Socket
    val input: InputStream
    val output: OutputStream

    init {
        val ssl = tls.createSocket(raw, host, port, true) as SSLSocket
        // 기본 SSLSocket 은 인증서의 이름을 확인하지 않는다.
        ssl.sslParameters = ssl.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        try { ssl.startHandshake() } catch (e: SSLException) { throw TunnelException("Cloudflare 주소의 TLS 인증서를 확인하지 못했습니다: $host", e) }
        val inp = BufferedInputStream(ssl.inputStream, 32 * 1024)
        upgrade(inp, ssl.outputStream)
        val frames = FrameWriter(ssl.outputStream)
        socket = ssl; input = FrameReader(inp, frames); output = frames
    }

    private fun upgrade(inp: InputStream, out: OutputStream) {
        val key = Base64.getEncoder().encodeToString(ByteArray(16).also(random::nextBytes))
        out.write(("GET / HTTP/1.1\r\nHost: $host\r\nUser-Agent: tether\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
            "Sec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
        out.flush()
        val status = line(inp).split(' ').getOrNull(1)?.toIntOrNull() ?: throw TunnelException("Cloudflare 의 응답을 이해하지 못했습니다.")
        val headers = HashMap<String, String>()
        while (true) {
            val l = line(inp); if (l.isEmpty()) break
            if (headers.size > 200) throw TunnelException("Cloudflare 의 응답이 너무 깁니다.")
            headers[l.substringBefore(':').trim().lowercase()] = l.substringAfter(':', "").trim()
        }
        if (status != 101) throw TunnelException(refusal(status, headers["location"].orEmpty()))
        val expected = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
        if (headers["sec-websocket-accept"] != expected) throw TunnelException("Cloudflare Tunnel 이 아닌 서버가 응답했습니다: $host")
    }

    private fun refusal(status: Int, location: String) = when {
        "/cdn-cgi/access/" in location || status == 401 || status == 403 ->
            "Cloudflare Access 로그인이 걸린 주소이거나 Cloudflare 가 접속을 막았습니다 (HTTP $status). 이 앱은 Access 로그인을 지원하지 않습니다."
        status == 502 -> "Cloudflare Tunnel 은 연결됐지만 서버의 SSH 에 닿지 못했습니다. 터널의 서비스 주소(ssh://localhost:22)와 sshd 를 확인하세요."
        status in 520..530 -> "Cloudflare Tunnel 이 꺼져 있습니다 (HTTP $status). 서버에서 cloudflared 가 실행 중인지 확인하세요."
        else -> "이 주소는 SSH 용 Cloudflare Tunnel 이 아닙니다 (HTTP $status). 터널의 호스트 이름과 서비스 종류(SSH)를 확인하세요."
    }

    private fun line(inp: InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val b = inp.read()
            if (b < 0) throw TunnelException("Cloudflare 가 응답하지 않고 연결을 끊었습니다.")
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length > 16 * 1024) throw TunnelException("Cloudflare 의 응답이 너무 깁니다.")
            sb.append(b.toChar())
        }
    }
}

private val random = SecureRandom()
private const val BINARY = 2; private const val CLOSE = 8; private const val PING = 9; private const val PONG = 10

/** 클라이언트 프레임은 규약에 따라 반드시 가린다(RFC 6455 5.3). */
internal class FrameWriter(private val out: OutputStream) : OutputStream() {
    override fun write(b: Int) = write(byteArrayOf(b.toByte()))
    override fun write(b: ByteArray, off: Int, len: Int) { if (len > 0) frame(BINARY, b, off, len) }
    override fun flush() = synchronized(this) { out.flush() }

    fun frame(op: Int, b: ByteArray, off: Int, len: Int) {
        val head = when { len < 126 -> 2; len < 65536 -> 4; else -> 10 }
        val f = ByteArray(head + 4 + len)
        f[0] = (0x80 or op).toByte()
        when (head) {
            2 -> f[1] = (0x80 or len).toByte()
            4 -> { f[1] = (0x80 or 126).toByte(); f[2] = (len shr 8).toByte(); f[3] = len.toByte() }
            else -> { f[1] = (0x80 or 127).toByte(); for (i in 0 until 4) f[6 + i] = (len ushr (24 - 8 * i)).toByte() }
        }
        val mask = ByteArray(4).also(random::nextBytes); mask.copyInto(f, head)
        for (i in 0 until len) f[head + 4 + i] = (b[off + i].toInt() xor mask[i and 3].toInt()).toByte()
        synchronized(this) { out.write(f); out.flush() }
    }
}

/**
 * 프레임을 벗겨 SSH 바이트만 내준다.
 * JSch 는 읽기 시간 초과로 깨어나 keepalive 를 보낸 뒤 다시 읽으므로, 프레임 중간에 끊겨도 읽던 자리를 잃지 않아야 한다.
 */
internal class FrameReader(private val inp: InputStream, private val writer: FrameWriter) : InputStream() {
    private val head = ByteArray(14); private var got = 0
    private var inPayload = false; private var op = 0; private var left = 0L
    private var control = ByteArray(0); private var controlGot = 0
    private var ended = false

    override fun read(): Int { val one = ByteArray(1); return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (!ended) {
            if (!inPayload && !header()) { ended = true; break }
            if (op >= CLOSE) { if (!control()) ended = true; continue }
            if (left == 0L) { inPayload = false; continue }
            val n = inp.read(b, off, minOf(len.toLong(), left).toInt())
            if (n < 0) throw EOFException("Cloudflare 연결이 끊겼습니다.")
            left -= n; if (left == 0L) inPayload = false
            return n
        }
        return -1
    }

    override fun available() = if (inPayload && op < CLOSE) minOf(left, inp.available().toLong()).toInt() else 0

    /** 머리를 다 읽으면 true, 프레임 경계에서 스트림이 끝나면 false. */
    private fun header(): Boolean {
        while (true) {
            val need = if (got < 2) 2 else when (head[1].toInt() and 0x7f) { 126 -> 4; 127 -> 10; else -> 2 }
            if (got == need && got >= 2) break
            val n = inp.read(head, got, need - got)
            if (n < 0) { if (got == 0) return false; throw EOFException("Cloudflare 연결이 끊겼습니다.") }
            got += n
        }
        if (head[1].toInt() and 0x80 != 0 || head[0].toInt() and 0x70 != 0) throw IOException("잘못된 WebSocket 프레임")
        op = head[0].toInt() and 0x0f
        left = when (val l = head[1].toInt() and 0x7f) { 126 -> number(4); 127 -> number(10); else -> l.toLong() }
        if (left < 0 || op >= CLOSE && left > 125) throw IOException("잘못된 WebSocket 프레임")
        if (op >= CLOSE) { control = ByteArray(left.toInt()); controlGot = 0 }
        got = 0; inPayload = true
        return true
    }
    private fun number(end: Int): Long { var v = 0L; for (i in 2 until end) v = (v shl 8) or (head[i].toLong() and 0xff); return v }

    /** 닫힘이면 false. */
    private fun control(): Boolean {
        while (controlGot < control.size) {
            val n = inp.read(control, controlGot, control.size - controlGot)
            if (n < 0) throw EOFException("Cloudflare 연결이 끊겼습니다.")
            controlGot += n
        }
        inPayload = false
        when (op) { PING -> writer.frame(PONG, control, 0, control.size); CLOSE -> return false }
        return true
    }
}
