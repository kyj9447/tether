package dev.tether.app

import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.tether.app.data.*
import dev.tether.keys.*
import dev.tether.ssh.*
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.Security

/**
 * 실제 기기의 Keystore 와 암호 공급자를 확인한다. testing/device.sh 가 시험용 키와 포트를 인자로 넘긴다.
 * 앱의 실제 데이터베이스와 Keystore 항목은 건드리지 않는다.
 */
@RunWith(AndroidJUnit4::class)
class DeviceTest {
    private val args = InstrumentationRegistry.getArguments()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val db = AppDb(context, null)
    private val box = KeystoreBox("tether-test")
    private val repo = KeyManager(KeyTable(db), box)
    @After fun clean() { db.close(); java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("tether-test") } }
    private fun key(name: String) = args.getString(name)?.let { Base64.decode(it, Base64.DEFAULT) }

    @Test fun keystoreRoundTrip() {
        val plain = ByteArray(5000) { it.toByte() }
        val a = box.seal(plain, "x"); val b = box.seal(plain, "x")
        assertArrayEquals(plain, box.open(a, "x")); assertFalse(a.contentEquals(b))
        assertThrows(java.security.GeneralSecurityException::class.java) { box.open(a, "y") }
        assertThrows(java.security.GeneralSecurityException::class.java) { box.open(a.copyOf().also { it[a.size - 1] = (it[a.size - 1] + 1).toByte() }, "x") }
    }

    @Test fun generateStoreAndLoginEveryKind() = runBlocking {
        val before = Security.getProviders().map { it.name + it.javaClass.name }
        val port = args.getString("port")?.toInt()
        for (kind in KeyKind.entries) {
            val t = System.nanoTime()
            val k = repo.generate(kind, kind.label, "tether")
            android.util.Log.i("tether-test", "${kind.id} 생성 ${(System.nanoTime() - t) / 1_000_000} ms")
            val creds = repo.credentials(k.id)
            assertTrue(SshKeys.import(creds.privateKey, null) is KeyImportResult.Ok)
            val (sealed, _) = db.sealedKey(k.id)!!
            assertFalse(String(sealed, Charsets.ISO_8859_1).contains("OPENSSH"))
            if (port != null) registerAndLogin(port, k, creds)
        }
        assertEquals("보안 공급자를 바꾸지 않는다", before, Security.getProviders().map { it.name + it.javaClass.name })
    }

    private suspend fun registerAndLogin(port: Int, k: KeyInfo, creds: SshCredentials) {
        val c = JschConnector(); val target = SshTarget("127.0.0.1", port, "dev"); val admin = SshCredentials(key("admin")!!, null)
        val pin = try { c.connect(target, admin, null); throw AssertionError() } catch (e: SshException.HostKeyUnknown) { e.presented }
        assertEquals(args.getString("fingerprint"), pin.fingerprint)
        try { c.connect(target, creds, pin).close(); fail("등록 전에 로그인됨") } catch (_: SshException.AuthFailed) {}
        c.connect(target, admin, pin).use { assertEquals(KeyRegistration.Outcome.ADDED, KeyRegistration.register(it, k.publicKeyLine)) }
        c.connect(target, creds, pin).use { assertEquals("dev", it.exec("id -un").stdout.trim()) }
    }

    @Test fun importKeysMadeByOpenSsh() = runBlocking {
        val names = listOf("ed25519", "ecdsa256", "ecdsa521", "rsa", "ed25519_enc", "ecdsa_enc", "rsa_enc")
        assumeTrue("testing/device.sh 로 실행해야 한다", key(names[0]) != null)
        for (n in names) {
            val raw = key(n)!!; val enc = n.endsWith("_enc")
            if (enc) { assertEquals(KeyImportResult.NeedPassphrase(false), SshKeys.import(raw, null)); assertEquals(KeyImportResult.NeedPassphrase(true), SshKeys.import(raw, "x")) }
            val r = SshKeys.import(raw, if (enc) "pw" else null)
            assertTrue("$n: $r", r is KeyImportResult.Ok)
            val k = repo.add((r as KeyImportResult.Ok).key, n, if (enc) "pw" else null, savePass = n != "rsa_enc")
            assertEquals(n, args.getString("fp_$n"), k.fingerprint)
            assertNotNull(repo.credentials(k.id))
            if (enc) {
                val again = KeyManager(KeyTable(db), box) // 앱을 다시 켠 것과 같다.
                if (n == "rsa_enc") {
                    try { again.credentials(k.id); fail() } catch (_: SshException.PassphraseNeeded) {}
                    assertFalse(again.unlock(k.id, "x")); assertTrue(again.unlock(k.id, "pw"))
                }
                assertEquals("pw", String(again.credentials(k.id).passphrase!!))
            }
        }
    }
}
