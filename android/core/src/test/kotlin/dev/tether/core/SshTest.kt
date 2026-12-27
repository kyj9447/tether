package dev.tether.core

import dev.tether.core.keys.*
import dev.tether.core.ssh.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files

class SshTest {
    private val sshd = LocalSshd()
    private val key = SshKeys.generate(KeyKind.ED25519)
    private val creds = SshCredentials(key.privateKey, null)
    private val connector = JschConnector(connectTimeoutMs = 5000)
    @After fun stop() = sshd.close()

    private suspend fun pin(): HostKey = try { connector.connect(sshd.target, creds, null); throw AssertionError("확인 없이 연결됨") } catch (e: SshException.HostKeyUnknown) { e.presented }
    private inline fun <reified T : Throwable> failsWith(block: () -> Unit): T {
        try { block() } catch (e: Throwable) { if (e is T) return e; throw e }
        throw AssertionError("${T::class.simpleName} 이 나야 한다")
    }

    @Test fun `지문 확인 전에는 키를 보여 주지도 않는다`() = runBlocking {
        sshd.accept = { true }
        val p = pin()
        assertTrue(p.fingerprint.startsWith("SHA256:"))
        assertEquals("ssh-ed25519", p.type)
        assertTrue(sshd.offeredKeys.isEmpty())
        connector.connect(sshd.target, creds, p).use { assertEquals("hi\n", it.exec("echo hi").stdout) }
        assertTrue(samePublicKey(sshd.offeredKeys.first(), key.publicKeyLine))
    }

    @Test fun `호스트 키가 바뀌면 인증 전에 차단한다`() = runBlocking {
        sshd.accept = { true }
        val p = pin()
        for (type in listOf("ssh-ed25519", "ecdsa-sha2-nistp256")) {
            sshd.rotateHostKey(type); sshd.offeredKeys.clear()
            val e = failsWith<SshException.HostKeyChanged> { connector.connect(sshd.target, creds, p) }
            assertEquals(p, e.pinned); assertNotEquals(p.fingerprint, e.presented.fingerprint)
            assertTrue(sshd.offeredKeys.isEmpty())
        }
    }

    @Test fun `서버가 암호를 허용해도 공개키만 시도한다`() = runBlocking {
        sshd.allowPasswords()
        val p = pin()
        val e = failsWith<SshException.AuthFailed> { connector.connect(sshd.target, creds, p) }
        assertTrue(e.message!!.contains("등록"))
        assertEquals(0, sshd.passwordAttempts.get())
        assertEquals(0, sshd.interactiveAttempts.get())
        assertEquals(1, sshd.offeredKeys.map { it.split(' ')[1] }.distinct().size)
    }

    @Test fun `인증 없이 통과시키는 서버는 거부한다`() = runBlocking {
        sshd.server.userAuthFactories = listOf(org.apache.sshd.server.auth.UserAuthNoneFactory.INSTANCE)
        val p = pin()
        val e = failsWith<SshException.AuthFailed> { connector.connect(sshd.target, creds, p) }
        assertTrue(e.message!!.contains("인증 없이"))
    }

    @Test fun `모든 키 종류로 로그인한다`() = runBlocking {
        val p = pin()
        for (kind in KeyKind.entries) {
            val k = SshKeys.generate(kind)
            sshd.accept = { samePublicKey(it, k.publicKeyLine) }
            connector.connect(sshd.target, SshCredentials(k.privateKey, null), p).use { assertTrue(it.isConnected) }
        }
    }

    @Test fun `암호 걸린 키`() = runBlocking {
        val f = File(Files.createTempDirectory("tk").toFile(), "k")
        assertEquals(0, ProcessBuilder("ssh-keygen", "-q", "-t", "ed25519", "-N", "pw", "-f", f.path).start().waitFor())
        val pub = File(f.path + ".pub").readText()
        sshd.accept = { samePublicKey(it, pub) }
        val p = pin()
        connector.connect(sshd.target, SshCredentials(f.readBytes(), "pw".toByteArray()), p).close()
        failsWith<SshException.KeyUnusable> { connector.connect(sshd.target, SshCredentials(f.readBytes(), null), p) }
        Unit
    }

    @Test fun `네트워크 오류와 취소`() = runBlocking {
        val e = failsWith<SshException.Network> { connector.connect(SshTarget("127.0.0.1", ServerSocket(0).use { it.localPort }, "x"), creds, null) }
        assertTrue(e.message!!.contains("거부"))
        // 아무 말도 하지 않는 서버에 매달린 연결도 바로 취소된다.
        ServerSocket(0).use { s ->
            val job = launch(Dispatchers.Default) { JschConnector(connectTimeoutMs = 60_000).connect(SshTarget("127.0.0.1", s.localPort, "x"), creds, null) }
            delay(500)
            val t = System.nanoTime(); job.cancelAndJoin()
            assertTrue((System.nanoTime() - t) / 1e6 < 3000)
        }
    }

    @Test fun `SFTP 는 진행률을 알리고 이어 올리고 크기를 제한한다`() = runBlocking {
        sshd.accept = { true }
        val dir = Files.createTempDirectory("sftp").toFile()
        val data = ByteArray(3_000_000) { (it * 31).toByte() }
        val src = object : UploadSource { override val size = data.size.toLong(); override fun open() = ByteArrayInputStream(data) }
        connector.connect(sshd.target, creds, pin()).use { c ->
            val remote = File(dir, "a b/[x]*.bin")
            remote.parentFile.mkdirs(); remote.writeBytes(data.copyOf(1_000_000))
            var first = -1L; var last = 0L
            c.upload(src, remote.path) { if (first < 0) first = it; last = it }
            assertArrayEquals(data, remote.readBytes())
            assertTrue("이어 올리기: $first", first > 1_000_000); assertEquals(data.size.toLong(), last)
            c.upload(src, File(dir, "new/deep/f").path)
            val out = File(dir, "out"); var seen = 0L
            c.download(remote.path, out) { seen = it }
            assertArrayEquals(data, out.readBytes()); assertEquals(data.size.toLong(), seen)
            failsWith<SshException.RemoteFile> { c.download(remote.path, out, maxBytes = 500_000) }
            assertTrue(failsWith<SshException.RemoteFile> { c.download("/no/such", out) }.missing)
            c.removeRemote(remote.path); assertFalse(remote.exists())
        }
    }

    @Test fun `긴 명령 도중에도 다른 채널이 동작한다`() = runBlocking {
        sshd.accept = { true }
        connector.connect(sshd.target, creds, pin()).use { c ->
            val slow = async { c.exec("sleep 1; echo done") }
            assertEquals("quick\n", c.exec("echo quick").stdout)
            assertEquals("done\n", slow.await().stdout)
            assertEquals(7, c.exec("exit 7").exitCode)
            assertEquals("입력", c.exec("cat", "입력".toByteArray()).stdout.trim())
        }
    }
}
