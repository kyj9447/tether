package dev.tether.core

import dev.tether.core.admin.*
import dev.tether.core.model.*
import dev.tether.core.ssh.*
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.experimental.categories.Category
import java.io.File

class AdminTest {
    @Test fun `서버가 보낸 문자열은 명령이 되지 않는다`() {
        assertEquals(emptyList<AdminTask>(), AdminTasks.of(listOf("rm -rf /", "pkg:evil", "pkg:unzip; id", "gpu; id", ""), "dev"))
        for (u in listOf("a b", "x;id", "\$(id)", "", "-x", "a\nb", "a'b")) assertEquals(emptyList<AdminTask>(), AdminTasks.of(listOf("gpu", "memlock", "linger", "pkg:podman"), u))
        val t = AdminTasks.of(listOf("gpu", "pkg:podman", "pkg:unzip", "gpu", "memlock"), "andy")
        assertEquals(listOf("gpu", "memlock", "pkg"), t.map { it.id })
        assertTrue(AdminTasks.script(t).endsWith("install -y podman unzip"))
    }
}

/** systemd 가 도는 컨테이너에서 진짜 sudo 로 확인한다. TETHER_TEST_BASE 로 sudo-rs 를 쓰는 배포판도 시험한다. */
@Category(RealSsh::class)
class AdminSshTest {
    companion object {
        private val NAME = "admin" + if (System.getenv("TETHER_TEST_BASE").isNullOrEmpty()) "" else "-other"
        private lateinit var target: SshTarget; private lateinit var creds: SshCredentials; private lateinit var pin: HostKey; private lateinit var box: String
        private fun sh(vararg c: String): String { val p = ProcessBuilder(*c).redirectError(ProcessBuilder.Redirect.INHERIT).start(); val o = p.inputStream.bufferedReader().readText(); check(p.waitFor() == 0) { c.joinToString(" ") }; return o }
        private val script = File(File(System.getProperty("tether.installer")).parentFile, "server/testing/sshd.sh").path
        private fun root(c: String) = sh("podman", "exec", box, "sh", "-c", c)
        @BeforeClass @JvmStatic fun up() = runBlocking {
            val i = json(sh(script, "start", "--name", NAME, "--systemd").trim().lines().last())
            box = i.str("container")!!; target = SshTarget("127.0.0.1", i.int("port")!!, "dev"); creds = SshCredentials(File(i.str("key")!!).readBytes(), null)
            pin = try { JschConnector().connect(target, creds, null); error("확인 없이 연결됨") } catch (e: SshException.HostKeyUnknown) { e.presented }
        }
        @AfterClass @JvmStatic fun down() { sh(script, "stop", "--name", NAME) }
    }
    private fun run(script: String, pw: String, log: MutableList<String> = ArrayList()) = runBlocking {
        val bytes = pw.toByteArray()
        JschConnector().connect(target, creds, pin).use { Admin.run(it, script, bytes) { l -> log += l } }.also { assertTrue("암호를 지우지 않음", bytes.all { b -> b == 0.toByte() }) }
    }
    private fun exec(c: String) = runBlocking { JschConnector().connect(target, creds, pin).use { it.exec(c) } }

    @Test fun `sudo 로 정해진 일을 하고 암호를 남기지 않는다`() {
        val secret = "s3cret 'q\"\$x 암호"
        // 암호가 없는 계정
        assertNotEquals(AdminResult.Ok, run("id", secret))
        root("printf '%s\\n' 'dev:s3cret '\\''q\"\$x 암호' | chpasswd")
        val denied = run("id", secret)
        assertTrue("$denied", denied == AdminResult.NotAllowed)
        root("echo 'dev ALL=(ALL:ALL) ALL' >/etc/sudoers.d/dev; chmod 440 /etc/sudoers.d/dev")
        assertEquals(AdminResult.WrongPassword, run("id", "틀림"))
        assertEquals(AdminResult.PasswordNeeded, run("id", ""))
        val log = ArrayList<String>()
        assertEquals(AdminResult.Ok, run("id -u; cat; echo 끝 >&2", secret, log))
        assertEquals(listOf("0", "끝"), log)
        assertEquals("인증을 재사용하지 않는다", AdminResult.WrongPassword, run("id", "틀림"))
        assertTrue(run("false; echo 계속", secret) is AdminResult.Failed)

        // 로그아웃해도 유지
        assertNotEquals(0, exec(AdminTasks.LINGER_CHECK).exitCode)
        assertEquals(AdminResult.Ok, run(AdminTasks.script(AdminTasks.of(listOf("linger"), "dev")), secret))
        assertEquals(0, exec(AdminTasks.LINGER_CHECK).exitCode)

        // 권한 없는 컨테이너에서는 장치 파일과 메모리 한도를 바꿀 수 없다. 그래도 나머지는 적용되고 실패로 끝나지 않아야 한다
        root("getent group render >/dev/null || groupadd render")
        val r = ArrayList<String>()
        assertEquals("$r", AdminResult.Ok, run(AdminTasks.script(AdminTasks.of(listOf("gpu", "npu", "memlock"), "dev")), secret, r))
        assertTrue("render" in exec("id -nG dev").stdout.trim().split(' '))
        assertEquals("dev - memlock unlimited\n", root("cat /etc/security/limits.d/90-tether-dev.conf"))

        // 패키지
        assertNotEquals(0, exec("command -v unzip").exitCode)
        assertEquals(AdminResult.Ok, run(AdminTasks.script(AdminTasks.of(listOf("pkg:unzip"), "dev")), secret))
        assertEquals(0, exec("command -v unzip").exitCode)

        // 암호 없이 sudo 를 쓰는 서버. 쓸데없이 보낸 암호가 명령이나 출력으로 새지 않는다
        root("echo 'dev ALL=(ALL:ALL) NOPASSWD: ALL' >/etc/sudoers.d/dev")
        assertEquals(AdminResult.Ok, run("id", ""))
        val quiet = ArrayList<String>(); assertEquals(AdminResult.Ok, run("cat", secret, quiet)); assertEquals(emptyList<String>(), quiet)
        assertEquals("", root("journalctl --no-pager 2>/dev/null | grep -F s3cret || true; grep -rlF s3cret /var/log /home 2>/dev/null || true"))
    }
}
