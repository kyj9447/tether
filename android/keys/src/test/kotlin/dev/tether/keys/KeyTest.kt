package dev.tether.keys

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

private fun samePublicKey(a: String, b: String) = a.split(' ').take(2) == b.split(' ').take(2)

/** 시험 키는 저장소에 두지 않고 매번 ssh-keygen 으로 만든다. */
class KeyTest {
    private val dir: File = Files.createTempDirectory("tether-keys").toFile()

    private fun run(vararg cmd: String): String {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        assertEquals(cmd.joinToString(" ") + "\n" + out, 0, p.waitFor())
        return out
    }
    private fun keygen(name: String, vararg args: String): Pair<ByteArray, String> {
        val f = File(dir, name)
        run("ssh-keygen", "-q", "-C", "c", "-f", f.path, *args)
        return f.readBytes() to File(f.path + ".pub").readText().trim()
    }
    private fun ok(r: KeyImportResult) = (r as? KeyImportResult.Ok)?.key ?: throw AssertionError("가져오기 실패: $r")

    @Test fun `OpenSSH 키 종류별 가져오기`() {
        val cases = mapOf("ed" to arrayOf("-t", "ed25519"), "ec256" to arrayOf("-t", "ecdsa", "-b", "256"), "ec384" to arrayOf("-t", "ecdsa", "-b", "384"),
            "ec521" to arrayOf("-t", "ecdsa", "-b", "521"), "rsa" to arrayOf("-t", "rsa", "-b", "3072"), "rsapem" to arrayOf("-t", "rsa", "-b", "2048", "-m", "PEM"))
        for ((n, a) in cases) {
            val (priv, pub) = keygen(n, *a, "-N", "")
            val k = ok(SshKeys.import(priv, null))
            assertTrue(n, samePublicKey(pub, k.publicKeyLine))
            assertFalse(k.encrypted)
            assertTrue(run("ssh-keygen", "-lf", File(dir, "$n.pub").path).contains(k.fingerprint))
        }
    }

    @Test fun `암호가 걸린 키는 맞는 암호로만 열린다`() {
        for ((n, a) in mapOf("ed" to arrayOf("-t", "ed25519"), "ec" to arrayOf("-t", "ecdsa"), "rsa" to arrayOf("-t", "rsa", "-b", "2048"))) {
            val (priv, pub) = keygen("enc$n", *a, "-N", "비밀 pass", "-a", "4")
            assertEquals(KeyImportResult.NeedPassphrase(false), SshKeys.import(priv, null))
            assertEquals(KeyImportResult.NeedPassphrase(true), SshKeys.import(priv, "틀림"))
            val k = ok(SshKeys.import(priv, "비밀 pass"))
            assertTrue(k.encrypted)
            assertTrue(samePublicKey(pub, k.publicKeyLine))
            assertEquals("저장본도 암호가 유지된다", String(priv).trim(), String(k.privateKey).trim())
        }
    }

    @Test fun `붙여넣기 흔들림을 바로잡는다`() {
        val (priv, pub) = keygen("paste", "-t", "ed25519", "-N", "")
        val messy = "\uFEFF  " + String(priv).trim().replace("\n", "  \r\n  ")
        assertTrue(samePublicKey(pub, ok(SshKeys.import(messy.toByteArray(), null)).publicKeyLine))
    }

    @Test fun `잘못된 입력은 이유를 알려 준다`() {
        val (priv, pub) = keygen("bad", "-t", "ed25519", "-N", "")
        assertTrue((SshKeys.import(pub.toByteArray(), null) as KeyImportResult.Error).message.contains("공개키"))
        assertTrue(SshKeys.import("hello".toByteArray(), null) is KeyImportResult.Error)
        assertTrue(SshKeys.import(ByteArray(0), null) is KeyImportResult.Error)
        assertTrue(SshKeys.import(ByteArray(1 shl 20), null) is KeyImportResult.Error)
        assertTrue(SshKeys.import(String(priv).lines().filterIndexed { i, _ -> i != 2 }.joinToString("\n").toByteArray(), null) is KeyImportResult.Error)
    }

    @Test fun `생성한 키는 종류별로 ssh-keygen 이 읽고 다시 가져올 수 있다`() {
        for (kind in KeyKind.entries) {
            val k = SshKeys.generate(kind, "tether test")
            val f = File(dir, "gen-${kind.id}").apply { writeBytes(k.privateKey) }
            run("chmod", "600", f.path)
            assertTrue(kind.id, samePublicKey(run("ssh-keygen", "-y", "-f", f.path).trim(), k.publicKeyLine))
            val pub = File(dir, "gen-${kind.id}.pub").apply { writeText(k.publicKeyLine + "\n") }
            val listed = run("ssh-keygen", "-lf", pub.path)
            assertTrue(listed, listed.contains(k.fingerprint) && listed.contains("tether test"))
            if (kind == KeyKind.RSA_4096) assertTrue(listed.startsWith("4096 "))
            assertEquals(k.fingerprint, ok(SshKeys.import(k.privateKey, null)).fingerprint)
        }
    }

    @Test fun `주석은 안전한 문자만 남고 개인 정보 기본값이 없다`() {
        assertEquals("tether", SshKeys.DEFAULT_COMMENT)
        assertEquals("a rm -rf b", SshKeys.cleanComment("a'; rm -rf \$(b)`\"\n"))
        val k = SshKeys.generate(KeyKind.ED25519)
        val l = SshKeys.withComment(k.publicKeyLine, "x'\"\$(touch /tmp/no)\nssh-rsa AAAA")
        assertEquals(1, l.lines().size)
        KeyRegistration.command(l)
        assertThrows(IllegalArgumentException::class.java) { KeyRegistration.command(k.publicKeyLine + "\"; id; \"") }
        assertThrows(IllegalArgumentException::class.java) { KeyRegistration.command("ssh-ed25519 AAAA'; id") }
    }

    @Test fun `키 객체를 출력해도 개인키가 나오지 않는다`() {
        val k = SshKeys.generate(KeyKind.ED25519)
        assertFalse(k.toString().contains("PRIVATE"))
        assertFalse(KeyImportResult.Ok(k).toString().contains("PRIVATE"))
        assertFalse(KeyRegistration.command(k.publicKeyLine).contains("PRIVATE"))
    }

    /** 가짜 HOME 에서 여러 셸로 돌린다. 실제 ~/.ssh 는 건드리지 않는다. */
    @Test fun `등록 명령은 멱등이고 기존 줄을 보존한다`() {
        val shells = listOf("/bin/sh", "/bin/bash", "/usr/bin/fish", "/usr/bin/zsh").filter { File(it).canExecute() }
        val mine = SshKeys.generate(KeyKind.ED25519).publicKeyLine
        val other = SshKeys.generate(KeyKind.ED25519).publicKeyLine
        for (sh in shells) for ((i, before) in listOf(null, "", "$other\n", "# 메모\nfrom=\"10.0.0.0/8\" $other", "#$mine\n").withIndex()) {
            val home = File(dir, "home-${File(sh).name}-$i").apply { mkdirs() }
            val ssh = File(home, ".ssh"); val ak = File(ssh, "authorized_keys")
            if (before != null) { ssh.mkdirs(); ak.writeText(before) }
            fun exec(line: String): String {
                val p = ProcessBuilder(sh, "-c", KeyRegistration.command(line)).redirectErrorStream(true)
                p.environment()["HOME"] = home.path
                val proc = p.start(); val out = proc.inputStream.bufferedReader().readText()
                assertEquals(out, 0, proc.waitFor()); return out.trim()
            }
            assertEquals("tether-key-added", exec(mine))
            val once = ak.readText()
            assertEquals("tether-key-exists", exec(mine))
            assertEquals("주석만 달라도 같은 키다", "tether-key-exists", exec(SshKeys.withComment(mine, "other")))
            assertEquals(once, ak.readText())
            val base = before.orEmpty().let { if (it.isNotEmpty() && !it.endsWith("\n")) it + "\n" else it }
            assertEquals("$base$mine\n", once)
            assertEquals("600", run("stat", "-c", "%a", ak.path).trim())
            assertEquals("700", run("stat", "-c", "%a", ssh.path).trim())
        }
    }

    @Test fun `보관소는 암호화한 키만 맡기고 이름과 중복을 정리한다`() = runBlocking {
        val saved = LinkedHashMap<String, Triple<KeyInfo, ByteArray, ByteArray?>>()
        val store = object : KeyStore {
            override fun keys() = saved.values.map { it.first }
            override fun insertKey(k: KeyInfo, sealedKey: ByteArray, sealedPass: ByteArray?) { saved[k.id] = Triple(k, sealedKey, sealedPass) }
            override fun updateKey(id: String, name: String, publicLine: String) { saved[id] = saved[id]!!.let { it.copy(first = it.first.copy(name = name, publicKeyLine = publicLine)) } }
            override fun deleteKey(id: String) { saved.remove(id) }
            override fun sealedKey(id: String) = saved[id]?.let { it.second to it.third }
        }
        val box = object : SecretBox {
            override fun seal(plain: ByteArray, context: String) = ByteArray(plain.size) { (plain[it].toInt() xor 90).toByte() }
            override fun open(sealed: ByteArray, context: String) = seal(sealed, context)
        }
        val m = KeyManager(store, box)
        val a = m.generate(KeyKind.ED25519, "키", "tether"); val b = m.generate(KeyKind.ED25519, "키", "tether")
        assertEquals(listOf("키", "키 2"), m.keys.value.map { it.name })
        assertFalse(String(saved[a.id]!!.second).contains("PRIVATE")); assertTrue(String(m.credentials(a.id).privateKey).contains("PRIVATE"))
        assertEquals("같은 키는 한 번만", b.id, m.add(ok(SshKeys.import(m.credentials(b.id).privateKey, null)), "또", null, false).id)
        m.rename(a.id, "회사", "office"); assertEquals("회사" to "office", m.get(a.id)!!.let { it.name to it.comment })
        m.delete(a.id); assertEquals(listOf("키 2"), m.keys.value.map { it.name })
        assertThrows(dev.tether.ssh.SshException.KeyUnusable::class.java) { runBlocking { m.credentials(a.id) } }
        Unit
    }
}
