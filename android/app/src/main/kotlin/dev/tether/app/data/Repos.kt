package dev.tether.app.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class ProfileRepo(private val db: AppDb) {
    private val _profiles = MutableStateFlow(db.profiles())
    val profiles: StateFlow<List<Profile>> = _profiles
    fun get(id: String?): Profile? = _profiles.value.firstOrNull { it.id == id }
    fun usersOf(keyId: String) = _profiles.value.filter { it.keyId == keyId }

    /** 주소가 바뀌면 다른 서버이므로 고정한 호스트 키와 설치 기록을 버린다. */
    fun save(p: Profile) {
        val old = get(p.id)
        val moved = old != null && (old.host != p.host || old.port != p.port || old.cloudflare != p.cloudflare)
        val otherAccount = old != null && old.user != p.user
        db.saveProfile(p.copy(pin = if (moved) null else p.pin, setupDone = p.setupDone && !moved && !otherAccount))
        _profiles.value = db.profiles()
    }
    fun delete(id: String) { db.deleteProfile(id); _profiles.value = db.profiles() }
}
