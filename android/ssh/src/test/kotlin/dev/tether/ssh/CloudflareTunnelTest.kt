package dev.tether.ssh

import dev.tether.keys.*
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.*
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.*
import kotlin.concurrent.thread

/** Cloudflare 가장자리와 cloudflared 를 합친 흉내. 프레임을 일부러 잘게 나누고 ping 을 끼운다. */
private class FakeEdge(private val sshPort: Int, certName: String = "localhost") : AutoCloseable {
    val dir: File = Files.createTempDirectory("edge").toFile()
    val requests = CopyOnWriteArrayList<String>(); val pongs = AtomicInteger()
    @Volatile var refuse: String? = null
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val ctx: SSLContext
    val client: SSLSocketFactory
    private val server: SSLServerSocket
    val port get() = server.localPort

    init {
        val jks = File(dir, "k.p12")
        fun keytool(vararg a: String) = assertEquals(0, ProcessBuilder(System.getProperty("java.home") + "/bin/keytool", *a, "-keystore", jks.path, "-storepass", "changeit").redirectErrorStream(true).redirectOutput(File(dir, "log")).start().waitFor())
        keytool("-genkeypair", "-alias", "e", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=$certName", "-ext", "SAN=dns:$certName", "-validity", "2", "-storetype", "PKCS12")
        keytool("-exportcert", "-rfc", "-alias", "e", "-file", File(dir, "c.pem").path)
        val ks = KeyStore.getInstance("PKCS12").apply { jks.inputStream().use { load(it, "changeit".toCharArray()) } }
        val trust = KeyStore.getInstance("PKCS12").apply { load(null); setCertificateEntry("e", ks.getCertificate("e")) }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, "changeit".toCharArray()) }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
        ctx = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, tmf.trustManagers, null) }
        client = ctx.socketFactory
        server = ctx.serverSocketFactory.createServerSocket(0, 50, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        thread(isDaemon = true) { while (true) { val s = try { server.accept() } catch (_: IOException) { break }; sockets += s; thread(isDaemon = true) { runCatching { serve(s) }; s.close() } } }
    }

    private fun serve(s: Socket) {
        val inp = DataInputStream(BufferedInputStream(s.inputStream)); val out = s.outputStream
        val head = StringBuilder(); while (!head.endsWith("\r\n\r\n")) head.append(inp.readUnsignedByte().toChar())
        requests += head.toString()
        refuse?.let { out.write(it.replace("\n", "\r\n").toByteArray()); out.flush(); return }
        val key = Regex("(?i)sec-websocket-key: (.+)\r").find(head)!!.groupValues[1]
        val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
        out.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray()); out.flush()
        val ssh = Socket("127.0.0.1", sshPort); sockets += ssh
        thread(isDaemon = true) {
            runCatching {
                val buf = ByteArray(70_000); var n = 0
                while (true) {
                    val r = ssh.getInputStream().read(buf); if (r < 0) break
                    if (n++ % 5 == 0) frame(out, 0x89, "hi".toByteArray(), 2)
                    if (r > 3 && n % 3 == 0) { frame(out, 0x02, buf, r / 2); frame(out, 0x80, buf.copyOfRange(r / 2, r), r - r / 2) } else frame(out, 0x82, buf, r)
                }
                frame(out, 0x88, ByteArray(0), 0)
            }
        }
        while (true) {
            val b0 = inp.readUnsignedByte(); val b1 = inp.readUnsignedByte()
            assertTrue("클라이언트 프레임은 가려야 한다", b1 and 0x80 != 0)
            val len = when (val l = b1 and 0x7f) { 126 -> inp.readUnsignedShort(); 127 -> inp.readLong().toInt(); else -> l }
            val mask = ByteArray(4).also(inp::readFully); val data = ByteArray(len).also(inp::readFully)
            for (i in data.indices) data[i] = (data[i].toInt() xor mask[i and 3].toInt()).toByte()
            when (b0 and 15) { 0, 1, 2 -> ssh.getOutputStream().write(data); 10 -> { assertEquals("hi", String(data)); pongs.incrementAndGet() }; 8 -> return }
        }
    }
    private fun frame(out: OutputStream, b0: Int, b: ByteArray, len: Int) = synchronized(out) {
        val h = ByteArrayOutputStream(); val d = DataOutputStream(h); d.writeByte(b0)
        when { len < 126 -> d.writeByte(len); len < 65536 -> { d.writeByte(126); d.writeShort(len) }; else -> { d.writeByte(127); d.writeLong(len.toLong()) } }
        out.write(h.toByteArray()); out.flush(); out.write(b, 0, len); out.flush()
    }
    override fun close() { server.close(); sockets.forEach { runCatching { it.close() } }; dir.deleteRecursively() }
}

class CloudflareTunnelTest {
    private val sshd = LocalSshd().apply { accept = { true } }
    private val edge = FakeEdge(sshd.target.port)
    private val creds = SshCredentials(SshKeys.generate(KeyKind.ED25519).privateKey, null)
    private val connector = JschConnector(connectTimeoutMs = 5000, tls = { edge.client })
    private val target = SshTarget("localhost", edge.port, "tester", cloudflare = true)
    @After fun stop() { edge.close(); sshd.close() }

    private suspend fun pin(c: JschConnector = connector, t: SshTarget = target) = try { c.connect(t, creds, null); throw AssertionError() } catch (e: SshException.HostKeyUnknown) { e.presented }
    private suspend fun failure(c: JschConnector = connector, t: SshTarget = target): SshException = try { c.connect(t, creds, null); throw AssertionError("연결됨") } catch (e: SshException) { e }

    @Test fun `터널로 접속해 명령과 큰 파일을 주고받는다`() = runBlocking {
        val p = pin(); assertTrue("지문 확인 전에는 키를 보이지 않는다", sshd.offeredKeys.isEmpty())
        val dir = Files.createTempDirectory("cf").toFile(); val data = ByteArray(4_000_000) { (it * 31 + it / 251).toByte() }
        connector.connect(target, creds, p).use { c ->
            assertEquals("hi\n", c.exec("echo hi").stdout)
            c.upload(object : UploadSource { override val size = data.size.toLong(); override fun open() = ByteArrayInputStream(data) }, "$dir/up")
            assertArrayEquals(data, File(dir, "up").readBytes())
            c.download("$dir/up", File(dir, "down")); assertArrayEquals(data, File(dir, "down").readBytes())
        }
        assertTrue(edge.pongs.get() > 0); assertTrue(edge.requests.first().startsWith("GET / HTTP/1.1\r\nHost: localhost\r\n"))
        dir.deleteRecursively(); Unit
    }

    @Test fun `조용한 동안에도 keepalive 로 연결이 유지된다`() = runBlocking {
        val c = JschConnector(connectTimeoutMs = 5000, keepAliveMs = 200, tls = { edge.client })
        c.connect(target, creds, pin()).use { delay(1500); assertTrue(it.isConnected); assertEquals("ok\n", it.exec("echo ok").stdout) }
    }

    @Test fun `터널을 거쳐도 호스트 키가 바뀌면 차단한다`() = runBlocking {
        val p = pin(); sshd.rotateHostKey("ssh-ed25519"); sshd.offeredKeys.clear()
        try { connector.connect(target, creds, p); fail() } catch (e: SshException.HostKeyChanged) { assertTrue(sshd.offeredKeys.isEmpty()) }
    }

    @Test fun `거절 이유를 구분해 알린다`() = runBlocking {
        fun says(e: SshException, s: String) { assertTrue("$e", e is SshException.Network && s in e.message!!) }
        edge.refuse = "HTTP/1.1 302 Found\nLocation: https://team.cloudflareaccess.com/cdn-cgi/access/login/x\nContent-Length: 0\n\n"; says(failure(), "Access 로그인")
        edge.refuse = "HTTP/1.1 502 Bad Gateway\n\n"; says(failure(), "sshd")
        edge.refuse = "HTTP/1.1 530 \n\n"; says(failure(), "꺼져 있습니다")
        edge.refuse = "HTTP/1.1 200 OK\n\n"; says(failure(), "SSH 용 Cloudflare Tunnel 이 아닙니다")
        edge.refuse = "HTTP/1.1 101 Switching Protocols\nSec-WebSocket-Accept: no\n\n"; says(failure(), "아닌 서버")
    }

    @Test fun `인증서의 이름이 다르거나 믿을 수 없으면 거부한다`() = runBlocking {
        FakeEdge(sshd.target.port, "other.example").use { o -> assertTrue("인증서" in failure(JschConnector(5000, tls = { o.client }), target.copy(port = o.port)).message!!); assertTrue(o.requests.isEmpty()) }
        assertTrue("인증서" in failure(JschConnector(5000)).message!!); assertTrue(edge.requests.isEmpty())
    }

    @Test fun `응답 없는 주소에 매달려도 취소된다`() = runBlocking {
        ServerSocket(0).use { s ->
            val job = launch(Dispatchers.Default) { JschConnector(60_000).connect(SshTarget("127.0.0.1", s.localPort, "x", true), creds, null) }
            delay(500); val t = System.nanoTime(); job.cancelAndJoin(); assertTrue((System.nanoTime() - t) / 1e6 < 3000)
        }
    }

    @Test fun `읽기 시간이 초과돼도 프레임의 자리를 잃지 않는다`() {
        val payload = ByteArray(300) { it.toByte() }
        val wire = byteArrayOf(0x82.toByte(), 126, 1, 44) + payload + byteArrayOf(0x89.toByte(), 1, 7, 0x82.toByte(), 1, 9, 0x88.toByte(), 0)
        var i = 0; var turn = 0
        val slow = object : InputStream() {
            override fun read() = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int { if (turn++ % 2 == 0) throw SocketTimeoutException(); if (i == wire.size) return -1; b[off] = wire[i++]; return 1 }
        }
        val sent = ByteArrayOutputStream(); val r = FrameReader(slow, FrameWriter(sent)); val got = ByteArrayOutputStream(); val buf = ByteArray(64)
        while (true) { val n = try { r.read(buf, 0, 64) } catch (_: SocketTimeoutException) { continue }; if (n < 0) break; got.write(buf, 0, n) }
        assertArrayEquals(payload + 9, got.toByteArray()); assertEquals(0x8a, sent.toByteArray()[0].toInt() and 0xff)
    }

    /** 흉내 서버가 진짜와 같은 규약인지 공식 클라이언트로 대조한다. CLOUDFLARED 에 실행 파일을 줄 때만 돈다. */
    @Test fun `공식 cloudflared 클라이언트도 같은 서버에 붙는다`() = runBlocking {
        val bin = System.getenv("CLOUDFLARED"); assumeTrue(bin != null)
        val local = ServerSocket(0).use { it.localPort }
        val p = ProcessBuilder(bin, "access", "tcp", "--hostname", "https://localhost:${edge.port}", "--url", "127.0.0.1:$local").redirectErrorStream(true).redirectOutput(File(edge.dir, "cf.log"))
            .apply { environment()["SSL_CERT_FILE"] = File(edge.dir, "c.pem").path; environment()["HOME"] = edge.dir.path }.start()
        try {
            for (n in 0 until 50) { if (runCatching { Socket("127.0.0.1", local).close() }.isSuccess) break; delay(100) }
            val t = SshTarget("127.0.0.1", local, "tester"); connector.connect(t, creds, pin(t = t)).use { assertEquals("cf\n", it.exec("echo cf").stdout) }
        } finally { p.destroy() }
    }
}
