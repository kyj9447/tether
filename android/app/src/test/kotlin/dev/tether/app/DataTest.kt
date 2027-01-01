package dev.tether.app

import dev.tether.app.data.*
import dev.tether.keys.*
import dev.tether.ssh.*
import dev.tether.core.sync.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DataTest {
    private val db = AppDb(ctx, null); private val box = XorBox()

    @Test fun `이벤트 보관은 빈틈을 거부하고 완료된 delta 를 정리한다`() = runBlocking<Unit> {
        val s = db.eventStore("p")
        s.append("t1", listOf(ev(1, "message.delta", """{"item_id":"m","text":"가"}"""), ev(2, "message.delta", """{"item_id":"m","text":"나"}""")))
        assertThrows(IllegalStateException::class.java) { runBlocking { s.append("t1", listOf(ev(4, "x", "{}"))) } }
        assertEquals(2L, s.lastSeq("t1"))
        s.append("t1", listOf(ev(3, "message.completed", """{"item_id":"m","text":"가나"}""")))
        assertEquals(listOf(3L), s.load("t1").map { it.seq }); assertEquals(3L, s.lastSeq("t1"))
        assertEquals("다른 프로필과 섞이지 않는다", 0L, db.eventStore("q").lastSeq("t1"))
        val b = TimelineBuilder(); s.load("t1").forEach(b::apply); assertEquals("가나", (b.snapshot().single() as TimelineItem.Assistant).text)
        // 3 MiB 짜리 출력도 저장하고 다시 읽을 수 있어야 한다.
        s.append("t1", listOf(ev(4, "tool.completed", """{"item_id":"x","ok":true,"output":"${"가".repeat(1_000_000)}"}""")))
        assertEquals(2, s.load("t1").size)
        s.append("t1", (5L..1500).map { ev(it, "tool.output", """{"item_id":"y","text":"$it"}""") }); assertEquals(1498, s.load("t1").size)
        s.clear("t1"); assertEquals(0L, s.lastSeq("t1"))
    }

    @Test fun `보낼 메시지는 앱이 죽어도 남는다`() = runBlocking<Unit> {
        val s = db.eventStore("p"); val t = PendingTurn("t", "c", "글", "m", null, 1, PendingState.UNKNOWN)
        s.putPending(t); s.putPending(t.copy(state = PendingState.FAILED, error = "x")); assertEquals(listOf(t.copy(state = PendingState.FAILED, error = "x")), db.eventStore("p").pending())
        s.removePending("c"); assertTrue(s.pending().isEmpty())
    }

    @Test fun `키는 암호화해 저장하고 SSH 용으로만 되돌린다`() = runBlocking<Unit> {
        val repo = KeyManager(KeyTable(db), box)
        for (kind in KeyKind.entries) {
            val k = repo.generate(kind, "", "tether")
            val raw = KeyTable(db).sealedKey(k.id)!!.first; assertFalse(String(raw, Charsets.ISO_8859_1).contains("PRIVATE KEY"))
            val back = KeyManager(KeyTable(db), box).credentials(k.id)
            assertEquals(k.fingerprint, (SshKeys.import(back.privateKey, null) as KeyImportResult.Ok).key.fingerprint)
            assertFalse(k.toString().contains("PRIVATE")); assertFalse(back.toString().contains("PRIVATE"))
        }
        assertEquals(3, repo.keys.value.map { it.name }.toSet().size)
    }

    /** 개인키를 내줄 수 있는 함수는 credentials 하나뿐이어야 한다. */
    @Test fun `개인키가 나가는 길은 SSH 자격 증명뿐이다`() {
        val exposing = KeyManager::class.java.declaredMethods.filter { java.lang.reflect.Modifier.isPublic(it.modifiers) && !it.isSynthetic }
            .filter { m -> m.returnType == ByteArray::class.java || m.genericParameterTypes.any { "SshCredentials" in it.typeName || "SshKeyMaterial>" in it.typeName } }.map { it.name }
        assertEquals(listOf("credentials"), exposing)
        assertTrue(KeyInfo::class.java.declaredFields.none { it.type == ByteArray::class.java })
    }

    @Test fun `주소가 바뀌면 고정한 호스트 키를 버린다`() = runBlocking<Unit> {
        val key = KeyManager(KeyTable(db), box).generate(KeyKind.ED25519, "k", "tether"); val r = ProfileRepo(db)
        val p = Profile("p", "n", "h", 22, "u", key.id, PIN, true); r.save(p)
        r.save(p.copy(name = "x")); assertEquals(PIN, r.get("p")!!.pin); assertTrue(r.get("p")!!.setupDone)
        r.save(p.copy(host = "h2")); assertNull(r.get("p")!!.pin); assertFalse(r.get("p")!!.setupDone)
        assertThrows("쓰는 중인 키는 지워지지 않는다", android.database.sqlite.SQLiteConstraintException::class.java) { KeyTable(db).deleteKey(key.id) }
    }

    @Test fun `이전 버전의 연결과 키는 Cloudflare 없이 그대로 이어진다`() = runBlocking<Unit> {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>(); val name = "old.db"; ctx.deleteDatabase(name)
        object : android.database.sqlite.SQLiteOpenHelper(ctx, name, null, 1) {
            override fun onCreate(d: android.database.sqlite.SQLiteDatabase) {
                d.execSQL(KeyTable.CREATE)
                d.execSQL("""CREATE TABLE profiles(id TEXT PRIMARY KEY, name TEXT NOT NULL, host TEXT NOT NULL, port INTEGER NOT NULL, user TEXT NOT NULL,
                    key_id TEXT NOT NULL REFERENCES ssh_keys(id) ON DELETE RESTRICT, pin_type TEXT, pin_key TEXT, pin_fp TEXT, setup_done INTEGER NOT NULL, created_at INTEGER NOT NULL)""")
            }
            override fun onUpgrade(d: android.database.sqlite.SQLiteDatabase, a: Int, b: Int) = Unit
        }.use { old ->
            old.writableDatabase.execSQL("INSERT INTO profiles VALUES('p','집','10.0.0.8',2222,'dev','k',?,?,?,1,5)", arrayOf<Any>(PIN.type, PIN.keyBase64, PIN.fingerprint))
        }
        AppDb(ctx, name).use { d ->
            val p = Profile("p", "집", "10.0.0.8", 2222, "dev", "k", PIN, true, cloudflare = false)
            assertEquals(listOf(p), d.profiles()); assertEquals("dev@10.0.0.8:2222", p.address)
        }
        ctx.deleteDatabase(name)
    }

    @Test fun `Cloudflare 선택을 저장하고 길이 바뀌면 지문을 다시 확인한다`() = runBlocking<Unit> {
        val key = KeyManager(KeyTable(db), box).generate(KeyKind.ED25519, "k", "tether"); val r = ProfileRepo(db)
        val p = Profile("p", "n", "ssh.example.com", 443, "u", key.id, PIN, true, cloudflare = true); r.save(p); assertEquals(p, ProfileRepo(db).get("p"))
        assertTrue(p.target.cloudflare); assertEquals("u@ssh.example.com (Cloudflare)", p.address)
        assertEquals("끄면 기본 SSH 포트로 돌아간다", 22, ProfileForm(p).copy(cloudflare = false).dialPort)
        r.save(p.copy(port = 22, cloudflare = false)); assertNull(r.get("p")!!.pin); assertFalse(r.get("p")!!.setupDone)
        val f = ProfileForm(host = "ssh.example.com", port = "", user = "u", keyId = "k", cloudflare = true)
        assertNull("포트를 묻지 않는다", f.problem); assertEquals(443, f.dialPort)
        for (bad in listOf("https://ssh.example.com", "ssh.example.com:22", "server")) assertTrue(f.copy(host = bad).problem!!.contains("호스트 이름만"))
    }

    @Test fun `저장 구조 어디에도 접속 비밀번호가 없다`() {
        val cols = db.readableDatabase.rawQuery("SELECT sql FROM sqlite_master WHERE name IN ('profiles','ssh_keys')", null).use { c -> buildString { while (c.moveToNext()) append(c.getString(0)) } }
        assertFalse(cols.contains("password", true))
        assertEquals(listOf("privateKey", "passphrase").sorted(), SshCredentials::class.java.declaredFields.map { it.name }.filter { !it.startsWith("$") }.sorted())
    }

    @Test fun `새 키는 로그인이 확인된 뒤에만 쓰고 기존 키로 등록한다`() = runBlocking<Unit> {
        val repo = KeyManager(KeyTable(db), box); val old = repo.generate(KeyKind.ED25519, "old", "tether"); val new = repo.generate(KeyKind.ED25519, "new", "tether")
        val used = ArrayList<String>(); val commands = ArrayList<String>()
        val connector = SshConnector { _, c, pin ->
            assertEquals(PIN, pin); used += (SshKeys.import(c.privateKey, null) as KeyImportResult.Ok).key.fingerprint
            object : SshConnection {
                override val isConnected = true
                override fun openExec(command: String) = object : ExecChannel { init { commands += command }
                    override val stdin = java.io.ByteArrayOutputStream(); override val stdout = "tether-key-added\n".byteInputStream(); override val stderr = "".byteInputStream(); override val exitStatus = 0; override fun close() {} }
                override suspend fun download(remotePath: String, dest: java.io.File, maxBytes: Long, onProgress: (Long) -> Unit) = Unit
                override suspend fun upload(source: UploadSource, remotePath: String, onProgress: (Long) -> Unit) = Unit
                override suspend fun removeRemote(remotePath: String) = Unit
                override fun close() = Unit
            }
        }
        val r = ProfileRepo(db); r.save(Profile("p", "n", "h", 22, "u", old.id, PIN, true))
        assertEquals(KeyRegistration.Outcome.ADDED, RemoteKeyRegistrar(connector, repo).registerAndVerify(r.get("p")!!.target, r.get("p")!!.pin!!, old.id, new) {})
        assertEquals(listOf(old.fingerprint, new.fingerprint), used); assertTrue(commands.single().contains(new.publicKeyLine.split(' ')[1]))
        assertEquals("프로필은 사용자가 고를 때까지 그대로다", old.id, r.get("p")!!.keyId)
    }

    @Test fun `변경 위치를 읽을 수 있는 말로 보인다`() {
        val doc = json(CONFIG)["document"] as kotlinx.serialization.json.JsonObject
        val adapters = dev.tether.core.model.TetherJson.decodeFromString<List<dev.tether.core.model.Adapter>>(ADAPTERS)
        fun l(p: String) = dev.tether.app.ui.pointerLabel(p, doc, adapters)
        assertEquals("프로파일 › Qwen 코딩 › 슬롯 수", l("/profiles/0/settings/slots")); assertEquals("프로파일 › Qwen 코딩 › 허용 thinking", l("/profiles/0/thinking/1"))
        assertEquals("프로파일 › Qwen 코딩 › new_key", l("/profiles/0/settings/new_key")); assertEquals("기본 프로파일", l("/default_profile_id")); assertEquals("전체", l(""))
    }

    @Test fun `메모리 나누기의 합은 전체와 같다`() {
        val s = FakeServer().answer("system.monitor").let { dev.tether.app.ui.memorySplit(dev.tether.core.model.TetherJson.decodeFromString(dev.tether.core.model.Monitor.serializer(), it)) }
        assertEquals(s.total, s.model + s.kv + s.other + s.rest + s.free); assertEquals(30212560384, s.tether); assertEquals(21500000000, s.model); assertFalse(s.estimated)
    }

    @Test fun `프로파일은 세션, 워크스페이스, 서버 기본값 순서로 고른다`() {
        val doc = json(CONFIG)["document"] as kotlinx.serialization.json.JsonObject
        val p = dev.tether.core.model.Project("p", "p", "/p", defaultProfileId = "quick"); val t = dev.tether.core.model.ThreadInfo("t", "p", profileId = "qwen", thinking = "off")
        fun pick(w: Pair<String?, String?>, t: dev.tether.core.model.ThreadInfo?, p: dev.tether.core.model.Project?) = dev.tether.app.ui.pickProfile(doc, w, t, p)!!.let { (a, b) -> a["id"].toString().trim('"') to b!!["id"].toString().trim('"') }
        assertEquals("qwen" to "on", pick(null to null, null, null)); assertEquals("quick" to "off", pick(null to null, null, p)); assertEquals("qwen" to "off", pick(null to null, t, p))
        assertEquals("그 프로파일이 허용하지 않는 thinking 은 쓰지 않는다", "quick" to "off", pick("quick" to "on", t, p)); assertEquals("이미지 프로파일로는 대화하지 않는다", "qwen" to "on", pick("flux" to null, null, null))
    }

    @Test fun `설정 초안은 서버와 같아지면 사라지고 다시 켜도 남는다`() = runBlocking<Unit> {
        val app = seeded(); val a = app.active.value!!
        waitFor { a.session.config.value != null }
        a.draft.edit { dev.tether.core.model.ConfigDoc.setDefault(it, "lfm") }
        assertEquals(7L, a.draft.state.value!!.base)
        waitFor { runBlocking { a.session.store.getCache("draft") } != null }
        a.draft.edit { dev.tether.core.model.ConfigDoc.setDefault(it, "qwen") }; assertNull(a.draft.state.value)
    }
}

fun waitFor(timeoutMs: Long = 10_000, cond: () -> Boolean) {
    val end = System.currentTimeMillis() + timeoutMs
    while (!cond()) { check(System.currentTimeMillis() < end) { "시간 초과" }; org.robolectric.shadows.ShadowLooper.idleMainLooper(); Thread.sleep(10) }
}
