package dev.tether.app.data

import dev.tether.core.keys.KeyKind
import dev.tether.core.keys.KeyRegistration
import dev.tether.core.keys.SshKeyMaterial
import dev.tether.core.keys.SshKeys
import dev.tether.core.ssh.SshConnector
import dev.tether.core.ssh.SshCredentials
import dev.tether.core.ssh.SshException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * SSH 키 보관소. 개인키는 [credentials] 로만 나가고, 그 결과는 SSH 연결에만 쓴다.
 * 화면에 개인키를 넘기는 함수는 일부러 만들지 않았다.
 */
class KeyRepo(private val db: AppDb, private val box: SecretBox) {
    private val _keys = MutableStateFlow(db.keys())
    val keys: StateFlow<List<KeyInfo>> = _keys
    /** 저장하지 않기로 한 키 암호. 앱이 살아 있는 동안만 기억한다. */
    private val sessionPass = ConcurrentHashMap<String, ByteArray>()

    fun get(id: String?): KeyInfo? = _keys.value.firstOrNull { it.id == id }

    suspend fun generate(kind: KeyKind, name: String, comment: String): KeyInfo =
        store(withContext(Dispatchers.Default) { SshKeys.generate(kind, comment) }, name, generated = true, passphrase = null, savePass = false)

    /** 가져온 키를 저장한다. 같은 키가 이미 있으면 그것을 돌려준다. */
    suspend fun add(key: SshKeyMaterial, name: String, passphrase: String?, savePass: Boolean): KeyInfo {
        _keys.value.firstOrNull { it.fingerprint == key.fingerprint }?.let {
            if (it.encrypted && passphrase != null) sessionPass[it.id] = passphrase.toByteArray()
            return it
        }
        return store(key, name, false, passphrase, savePass)
    }

    private suspend fun store(key: SshKeyMaterial, name: String, generated: Boolean, passphrase: String?, savePass: Boolean): KeyInfo = withContext(Dispatchers.IO) {
        val id = UUID.randomUUID().toString()
        val pass = if (key.encrypted) passphrase?.toByteArray() else null
        val info = KeyInfo(id, uniqueName(name), key.algorithm, key.publicKeyLine, key.fingerprint, generated, key.encrypted, pass != null && savePass, System.currentTimeMillis())
        val sealed = box.seal(key.privateKey, "key:$id")
        db.insertKey(info, sealed, if (pass != null && savePass) box.seal(pass, "pass:$id") else null)
        key.privateKey.fill(0)
        if (pass != null && !savePass) sessionPass[id] = pass
        reload()
        info
    }

    private fun uniqueName(name: String): String {
        val base = name.trim().ifEmpty { "내 키" }
        val used = _keys.value.map { it.name }.toSet()
        return if (base !in used) base else generateSequence(2) { it + 1 }.map { "$base $it" }.first { it !in used }
    }

    suspend fun rename(id: String, name: String, comment: String) = withContext(Dispatchers.IO) {
        val k = get(id) ?: return@withContext
        db.updateKey(id, name.trim().ifEmpty { k.name }, SshKeys.withComment(k.publicKeyLine, comment)); reload()
    }

    suspend fun delete(id: String) = withContext(Dispatchers.IO) { db.deleteKey(id); sessionPass.remove(id); reload() }

    suspend fun credentials(id: String): SshCredentials = withContext(Dispatchers.IO) {
        val info = get(id) ?: throw SshException.KeyUnusable("키가 삭제되었습니다. 연결 편집에서 다른 키를 고르세요.")
        val (key, pass) = db.sealedKey(id) ?: throw SshException.KeyUnusable("키가 삭제되었습니다.")
        try {
            val p = sessionPass[id] ?: pass?.let { box.open(it, "pass:$id") }
            if (info.encrypted && p == null) throw SshException.PassphraseNeeded(id)
            SshCredentials(box.open(key, "key:$id"), p)
        } catch (e: java.security.GeneralSecurityException) {
            throw SshException.KeyUnusable("저장된 키를 풀 수 없습니다. 키를 다시 가져오거나 새로 만드세요.")
        }
    }

    /** 맞는 암호면 이번 실행 동안 기억한다. */
    suspend fun unlock(id: String, passphrase: String): Boolean = withContext(Dispatchers.Default) {
        val (key, _) = db.sealedKey(id) ?: return@withContext false
        val plain = box.open(key, "key:$id")
        val ok = SshKeys.import(plain, passphrase) is dev.tether.core.keys.KeyImportResult.Ok
        plain.fill(0)
        if (ok) sessionPass[id] = passphrase.toByteArray()
        ok
    }

    private fun reload() { _keys.value = db.keys() }
}

class ProfileRepo(private val db: AppDb) {
    private val _profiles = MutableStateFlow(db.profiles())
    val profiles: StateFlow<List<Profile>> = _profiles
    fun get(id: String?): Profile? = _profiles.value.firstOrNull { it.id == id }
    fun usersOf(keyId: String) = _profiles.value.filter { it.keyId == keyId }

    /** 주소가 바뀌면 다른 서버이므로 고정한 호스트 키와 설치 기록을 버린다. */
    fun save(p: Profile) {
        val old = get(p.id)
        val moved = old != null && (old.host != p.host || old.port != p.port)
        val otherAccount = old != null && old.user != p.user
        db.saveProfile(p.copy(pin = if (moved) null else p.pin, setupDone = p.setupDone && !moved && !otherAccount))
        _profiles.value = db.profiles()
    }
    fun delete(id: String) { db.deleteProfile(id); _profiles.value = db.profiles() }
}

/**
 * 이미 되는 키로 접속해 새 공개키를 등록하고, 새 키로 실제 로그인되는지까지 확인한다.
 * 프로필은 바꾸지 않는다. 전환은 확인이 끝난 뒤 사용자가 고른다.
 */
class RemoteKeyRegistrar(private val connector: SshConnector, private val keys: KeyRepo) {
    suspend fun registerAndVerify(profile: Profile, newKey: KeyInfo, onStep: (String) -> Unit): KeyRegistration.Outcome {
        val pin = requireNotNull(profile.pin) { "먼저 이 연결로 한 번 접속해야 합니다." }
        onStep("기존 키로 접속하는 중")
        val outcome = connector.connect(profile.target, keys.credentials(profile.keyId), pin).use {
            onStep("공개키를 등록하는 중")
            KeyRegistration.register(it, newKey.publicKeyLine)
        }
        onStep("새 키로 로그인되는지 확인하는 중")
        connector.connect(profile.target, keys.credentials(newKey.id), pin).close()
        return outcome
    }
}
