package dev.tether.core

import dev.tether.core.forms.*
import dev.tether.core.install.*
import dev.tether.keys.*
import dev.tether.core.model.*
import dev.tether.core.rpc.RpcException
import dev.tether.ssh.*
import dev.tether.core.sync.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.experimental.categories.Category
import org.junit.runners.MethodSorters
import java.io.File
import java.nio.file.Files

/** 진짜 OpenSSH 컨테이너와 진짜 tether 서버를 상대로 하는 전체 흐름. 순서대로 돈다. */
@Category(RealSsh::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class RealSshTest {
    companion object {
        private val script = System.getProperty("tether.box")
        private val bundleDir = File(System.getProperty("tether.bundleDir").ifEmpty { error("-Ptether.bundleDir=<배포 묶음 폴더> 가 필요합니다") })
        private val installer = File(System.getProperty("tether.installer"))
        private lateinit var target: SshTarget
        private lateinit var creds: SshCredentials
        private lateinit var pin: HostKey
        private lateinit var fingerprint: String
        private lateinit var container: String
        private val connector = JschConnector()

        fun sh(vararg cmd: String): String {
            val p = ProcessBuilder(*cmd).redirectError(ProcessBuilder.Redirect.INHERIT).start()
            val out = p.inputStream.bufferedReader().readText()
            check(p.waitFor() == 0) { cmd.joinToString(" ") }
            return out
        }
        fun box(c: String) = sh(script, c, "it")
        fun inside(c: String) = sh("podman", "exec", "-u", "dev", "-w", "/home/dev", container, "sh", "-c", c)

        @BeforeClass @JvmStatic fun up() = runBlocking {
            val i = json(box("start").trim().lines().last())
            container = i.str("container")!!; fingerprint = i.str("fingerprint")!!
            target = SshTarget("127.0.0.1", i.int("port")!!, "dev")
            creds = SshCredentials(File(i.str("key")!!).readBytes(), null)
            pin = try { connector.connect(target, creds, null); error("확인 없이 연결됨") } catch (e: SshException.HostKeyUnknown) { e.presented }
        }
        @AfterClass @JvmStatic fun down() { box("stop") }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @After fun stop() = scope.cancel()

    private class Src(private val f: File) : dev.tether.ssh.UploadSource { override val size = f.length(); override fun open() = f.inputStream() }
    private fun bundle(tamper: Boolean = false) = object : ReleaseBundle {
        override val manifest = File(bundleDir, "manifest.json").readBytes().also { if (tamper) it[20] = (it[20] + 1).toByte() }
        override val signature = File(bundleDir, "manifest.json.sig").readText()
        override fun artifact(name: String) = File(bundleDir, name).takeIf { it.exists() }?.let(::Src)
    }
    private val noNet = object : Downloader {
        override suspend fun text(url: String, maxBytes: Int): ByteArray = error("오프라인")
        override suspend fun file(url: String, size: Long, sha256: String, onProgress: (Long) -> Unit): UploadSource = error("오프라인")
    }
    private suspend fun install(b: ReleaseBundle?, steps: MutableList<StepProgress> = ArrayList()): InstallOutcome = connector.connect(target, creds, pin).use {
        Installer(it, File(installer, "bootstrap.sh").readBytes(), ReleaseVerifier(File(installer, "dev-signing.pub").readText()), "", "", b, noNet) { p -> steps += p }.run()
    }
    private fun session(store: EventStore = MemoryEventStore()) = TetherSession(scope, store, ConnectionManager(scope, {
        val c = connector.connect(target, creds, pin); try { openLink(c, "test") } catch (e: Throwable) { c.close(); throw e }
    })).also { it.connection.start() }
    private suspend fun TetherSession.online() = withTimeout(20_000) { (conn.first { it is ConnState.Online } as ConnState.Online).link }

    /** 제품에는 없는 가짜 모델. 시험용 컨테이너의 서버만 이 종류를 받아 준다. */
    private val mockModel = """{"id":"mock","name":"가짜 모델","engine":"mock","model":"mock","settings":{"scenario":"echo"},"tools":true,"vision":false,"thinking":[{"id":"low","label":"낮음","params":{}}]}"""
    private val mockProfile = """{"id":"mock-chat","model_id":"mock","name":"가짜 모델","order":0,"hidden":false,"settings":{"context_per_slot":32768},"thinking":["low"],"default_thinking":"low","max_output_tokens":4096,"compact_at":24576,"sampling":{"temperature":null,"top_p":null},"instructions":""}"""
    private fun obj(s: String) = TetherJson.parseToJsonElement(s) as JsonObject
    private fun JsonObject.plus(model: JsonObject, profile: JsonObject) = ConfigDoc.putProfile(with("models", JsonArray(ConfigDoc.models(this) + model)), profile)
    private suspend fun ensureMock(s: TetherSession) {
        val c = s.refreshConfig(); if (ConfigDoc.model(c.document, "mock") != null) return
        s.requireApi().apply(c.revision, ConfigDoc.setDefault(c.document.plus(obj(mockModel), obj(mockProfile)), "mock-chat"), restartNow = true, force = false)
    }

    private suspend fun scenario(s: TetherSession, name: String, delayMs: Int = 5) {
        ensureMock(s); val c = s.refreshConfig(); val p = ConfigDoc.profile(c.document, "mock-chat")!!
        val next = p.with("settings", p.obj("settings").with("scenario", JsonPrimitive(name)).with("token_delay_ms", JsonPrimitive(delayMs)))
        s.requireApi().apply(c.revision, ConfigDoc.putProfile(c.document, next), restartNow = true, force = false)
        s.refreshConfig()
    }
    private suspend fun model(s: TetherSession): Pair<String, String> { ensureMock(s); return "mock-chat" to "low" }
    private suspend fun thread(s: TetherSession): ThreadInfo {
        val p = s.requireApi().projects().firstOrNull() ?: s.requireApi().createProject("시험", "/home/dev/proj", true)
        return s.createThread(p.id)
    }

    @Test fun `01 지문과 인증 실패`() = runBlocking {
        assertEquals(fingerprint, pin.fingerprint)
        val stranger = SshKeys.generate(KeyKind.ED25519)
        val e = runCatching { connector.connect(target, SshCredentials(stranger.privateKey, null), pin) }.exceptionOrNull()
        assertTrue("$e", e is SshException.AuthFailed)
    }

    @Test fun `02 생성한 키를 등록하고 그 키로 로그인한다`() = runBlocking {
        inside("printf '# 기존 메모\\nno-pty ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOther other' >> .ssh/authorized_keys")
        val before = inside("cat .ssh/authorized_keys")
        val added = ArrayList<String>()
        connector.connect(target, creds, pin).use { c ->
            for (kind in KeyKind.entries) {
                val k = SshKeys.generate(kind)
                assertTrue(runCatching { connector.connect(target, SshCredentials(k.privateKey, null), pin) }.exceptionOrNull() is SshException.AuthFailed)
                assertEquals(KeyRegistration.Outcome.ADDED, KeyRegistration.register(c, k.publicKeyLine))
                assertEquals(KeyRegistration.Outcome.ALREADY_PRESENT, KeyRegistration.register(c, k.publicKeyLine))
                connector.connect(target, SshCredentials(k.privateKey, null), pin).use { assertEquals("dev", it.exec("id -un").stdout.trim()) }
                added += k.publicKeyLine
            }
        }
        assertEquals(before + "\n" + added.joinToString("") { it + "\n" }, inside("cat .ssh/authorized_keys"))
        connector.connect(target, creds, pin).close()
    }

    @Test fun `03 설치 전에는 미설치로 알리고 묶음을 요구한다`() = runBlocking {
        val m = session().connection
        withTimeout(20_000) { assertTrue((m.state.first { it is ConnState.Blocked } as ConnState.Blocked).cause is NotInstalledException) }
        assertEquals(InstallOutcome.NeedBundle, install(null))
    }

    @Test fun `04 서명이 틀리면 아무것도 올리지 않는다`() = runBlocking {
        val r = install(bundle(tamper = true)) as InstallOutcome.Failed
        assertEquals(InstallStep.SIGNATURE, r.step)
        assertEquals("", inside("ls .local/share/tether 2>/dev/null || true").trim())
    }

    @Test fun `05 설치하고 다시 부르면 건너뛴다`() = runBlocking {
        // 올리다 끊긴 조각이 있어도 이어서 끝난다.
        val art = ReleaseVerifier(File(installer, "dev-signing.pub").readText()).verify(bundle().manifest, bundle().signature).artifacts.first { it.target.startsWith("x86_64") }
        connector.connect(target, creds, pin).use { c ->
            val part = Files.createTempFile("p", "").toFile().apply { writeBytes(File(bundleDir, art.file).readBytes().copyOf(1_000_000)) }
            c.upload(Src(part), "/home/dev/.local/share/tether/incoming/${art.file}-${art.sha256.take(12)}")
        }
        val steps = ArrayList<StepProgress>()
        val r = install(bundle(), steps) as? InstallOutcome.Ready ?: throw AssertionError(steps.filter { it.state == StepState.ERROR }.toString())
        assertFalse(r.alreadyInstalled)
        assertTrue(steps.any { it.step == InstallStep.HEALTH && it.state == StepState.OK })
        assertTrue("이어 올리기", steps.first { it.done > 0 }.done > 1_000_000)
        assertEquals("올린 파일은 지운다", "", inside("ls .local/share/tether/incoming").trim())
        assertTrue((install(bundle()) as InstallOutcome.Ready).alreadyInstalled)
        assertTrue((install(null) as InstallOutcome.Ready).alreadyInstalled)
    }

    /** 컨테이너 안의 HTTP 서버를 배포 주소로 쓴다. 폰 쪽 Downloader 는 묶음 폴더에서 읽는다. */
    @Test fun `05b 서버가 직접 받고 못 받으면 앱이 받아서 올린다`() = runBlocking<Unit> {
        val m = ReleaseVerifier(File(installer, "dev-signing.pub").readText()).verify(bundle().manifest, bundle().signature)
        inside("mkdir -p www/v${m.version}"); bundleDir.listFiles()!!.forEach { sh("podman", "cp", it.path, "$container:/home/dev/www/v${m.version}/") }
        sh("podman", "exec", container, "chown", "-R", "dev:dev", "/home/dev/www")
        sh("podman", "exec", "-d", "-u", "dev", container, "python3", "-m", "http.server", "-b", "127.0.0.1", "-d", "/home/dev/www", "18099"); delay(1000)
        val fetched = ArrayList<String>()
        val phone = object : Downloader {
            override suspend fun text(url: String, maxBytes: Int) = File(bundleDir, url.substringAfterLast('/')).readBytes()
            override suspend fun file(url: String, size: Long, sha256: String, onProgress: (Long) -> Unit): UploadSource { fetched += url; return Src(File(bundleDir, url.substringAfterLast('/'))) }
        }
        val gone = "rm -rf .local/share/tether/versions/${m.version}" // 이미 있으면 스크립트가 받기를 건너뛴다
        suspend fun from(base: String, version: String = m.version) = inside(gone).let { connector.connect(target, creds, pin).use { Installer(it, File(installer, "bootstrap.sh").readBytes(), ReleaseVerifier(File(installer, "dev-signing.pub").readText()), base, version, null, phone) {}.run(reinstall = true) } }
        assertEquals(InstallOutcome.Ready(m.version, false), from("http://127.0.0.1:18099")); assertTrue("서버가 직접 받았다", fetched.isEmpty())
        assertEquals(InstallOutcome.Ready(m.version, false), from("http://127.0.0.1:18098")); assertEquals("앱이 받아 올렸다", 1, fetched.size)
        // 내용이 바뀐 파일(길이는 같음)은 앱으로 우회하지 않고 멈추며, 설치되지도 않는다.
        val bin = "www/v${m.version}/tether-x86_64-unknown-linux-musl"
        inside("printf X | dd of=$bin bs=1 seek=100000 conv=notrunc 2>/dev/null")
        val bad = from("http://127.0.0.1:18099") as InstallOutcome.Failed
        assertEquals("hash_mismatch", bad.code); assertEquals(1, fetched.size)
        assertEquals("", inside("ls .local/share/tether/versions/${m.version} 2>/dev/null || true").trim())
        // 길이가 다르면 서버는 받기 실패로 본다. 앱이 서명으로 확인한 파일을 대신 올린다.
        inside("printf x >> $bin")
        assertEquals(InstallOutcome.Ready(m.version, false), from("http://127.0.0.1:18099")); assertEquals(2, fetched.size)
        assertEquals(m.artifacts.first { it.target.startsWith("x86_64") }.sha256, inside("sha256sum .local/share/tether/versions/${m.version}/tether").substringBefore(' '))
        assertEquals("version", (from("http://127.0.0.1:18099", "9.9.9") as InstallOutcome.Failed).code)
        inside("rm -rf www"); assertEquals(InstallOutcome.Ready(m.version, false), install(bundle()))
    }

    @Test fun `06 설정은 서버 설명만으로 만들고 검사 적용 되돌리기가 된다`() = runBlocking {
        val s = session(); val api = s.online().api
        val adapters = api.adapters()
        assertTrue(adapters.map { it.id }.containsAll(listOf("mock", "openai", "llama_cpp", "halogen", "snowllm", "strata", "flm", "sdcpp")))
        val known = setOf("string", "int", "float", "bool", "enum", "path", "fixed", "secret", "string_list", "string_map")
        adapters.forEach { a -> a.fields.forEach { assertTrue("${a.id}.${it.key}: ${it.type}", it.type in known); val d = AdapterForm.defaults(a); if (!it.required) assertNull("${a.id}.${it.key}", AdapterForm.check(it, d)) } }
        val base = api.config()
        val openai = adapters.first { it.id == "openai" }
        fun add(url: String) = base.document.plus(
            obj(mockModel).with("id", JsonPrimitive("gw")).with("name", JsonPrimitive("게이트웨이")).with("engine", JsonPrimitive("openai")).with("settings", JsonObject(emptyMap())),
            obj(mockProfile).with("id", JsonPrimitive("gw")).with("model_id", JsonPrimitive("gw")).with("name", JsonPrimitive("게이트웨이"))
                .with("settings", AdapterForm.write(openai.fields.first { it.key == "base_url" }, FieldValue.Text(url), JsonObject(emptyMap()))))
        val bad = api.validate(add("이상한 주소"))
        assertFalse(bad.ok); assertTrue(bad.issues.toString(), AdapterForm.issuesAt(bad.issues, "/profiles/${ConfigDoc.profiles(base.document).size}").isNotEmpty())
        assertTrue(api.validate(add("http://127.0.0.1:9/v1")).also { println(it) }.ok)
        val applied = api.apply(base.revision, add("http://127.0.0.1:9/v1"), false, false)
        val stale = runCatching { api.apply(base.revision, base.document, false, false) }.exceptionOrNull() as RpcException.Remote
        assertEquals("conflict", stale.kind)
        val t = api.testProfile("gw"); assertFalse(t.ok); assertTrue(t.steps.isNotEmpty())
        api.setSecret("k1", "s3cret"); assertEquals(listOf("k1"), api.secrets()); api.deleteSecret("k1")
        val back = api.rollback(base.revision, false, false); assertTrue(back.revision > applied.revision)
        assertEquals(base.document, api.config().document); assertTrue(api.history().size >= 3)
        assertNotNull(api.status().memory)
        val h = api.host(); assertTrue(h.cpu.isNotBlank() && h.threads > 0); val m = api.monitor(); assertTrue(m.memory.total > 0 && m.memory.daemon > 0)
        s.connection.stop()
    }

    @Test fun `07 모든 가짜 시나리오와 승인`() = runBlocking {
        val s = session(); s.online()
        for (name in listOf("echo", "markdown", "tool_read", "tool_shell", "tool_edit", "error", "disconnect")) {
            scenario(s, name)
            val t = thread(s); val sync = s.open(t.id); val (m, e) = model(s)
            s.send(t.id, "안녕 $name", m, e)
            var approvals = 0
            withTimeout(30_000) {
                while (true) {
                    val v = sync.view.value
                    val open = v.items.filterIsInstance<TimelineItem.Tool>().firstOrNull { it.approval?.open == true }
                    if (open != null) {
                        approvals++; s.requireApi().respond(open.approval!!.id, "approve")
                        sync.view.first { x -> x.items.filterIsInstance<TimelineItem.Tool>().none { it.approval?.id == open.approval!!.id && it.approval!!.open } }
                    }
                    if (v.items.lastOrNull() is TimelineItem.TurnEnd) break
                    delay(20)
                }
            }
            val v = sync.view.value; val end = v.items.last() as TimelineItem.TurnEnd
            println("$name: ${end.status} ${end.error.orEmpty()} 승인 $approvals, " + v.items.joinToString { it.javaClass.simpleName + ((it as? TimelineItem.Tool)?.let { t -> "(${t.name} ok=${t.ok} diff=${t.diff != null})" } ?: "") })
            assertEquals(name, if (name == "error" || name == "disconnect") "failed" else "completed", end.status)
            if (name == "tool_shell" || name == "tool_edit") assertTrue(name, approvals > 0)
            if (name == "tool_edit") assertTrue(v.items.filterIsInstance<TimelineItem.Tool>().any { it.diff != null })
            assertTrue(s.pending.value.isEmpty())
            s.release(t.id)
        }
        s.connection.stop()
    }

    @Test fun `08 작업 중에 SSH 를 거듭 끊어도 빠짐과 중복이 없다`() = runBlocking {
        val s = session(); s.online(); scenario(s, "long", 20)
        val store = s.store; val t = thread(s); val sync = s.open(t.id); val (m, e) = model(s)
        s.send(t.id, "길게", m, e)
        repeat(3) { n ->
            val at = sync.view.value.lastSeq
            eventually("진행 $n", 20_000) { sync.view.value.lastSeq > at + 5 || sync.view.value.items.lastOrNull() is TimelineItem.TurnEnd }
            assertFalse("끊기 전에 끝남", sync.view.value.items.last() is TimelineItem.TurnEnd)
            box("cut")
            eventually("끊김 감지 $n") { s.conn.value !is ConnState.Online }
            eventually("재접속 $n", 20_000) { s.conn.value is ConnState.Online }
        }
        eventually("완료", 90_000) { sync.view.value.items.lastOrNull() is TimelineItem.TurnEnd }
        assertEquals((1..sync.view.value.lastSeq).toList(), store.load(t.id).map { it.seq })
        // 처음부터 새로 받은 기록과 완전히 같아야 한다.
        val fresh = session(); fresh.online(); val f = fresh.open(t.id)
        eventually("새로 받기", 20_000) { f.view.value.lastSeq == sync.view.value.lastSeq }
        assertEquals(f.view.value.items, sync.view.value.items)
        val text = sync.view.value.items.filterIsInstance<TimelineItem.Assistant>().joinToString("") { it.text }
        val deltas = store.load(t.id).filter { it.type == "message.delta" }.joinToString("") { it.data.str("text").orEmpty() }
        println("long: ${sync.view.value.lastSeq} 이벤트, ${text.length} 글자"); assertEquals(text, deltas)
        s.connection.stop(); fresh.connection.stop()
    }

    @Test fun `09 같은 client_id 는 한 번만 실행되고 중단이 된다`() = runBlocking {
        val s = session(); val api = s.online().api; scenario(s, "long", 30)
        val t = thread(s); val sync = s.open(t.id); val (m, e) = model(s)
        val a = api.startTurn(t.id, "cid", "x", m, e); assertEquals(a, api.startTurn(t.id, "cid", "x", m, e))
        api.startTurn(t.id, "other", "다음 일", m, e); api.startTurn(t.id, "gone", "뺄 일", m, e)
        eventually("대기열") { sync.view.value.activeTurn != null && sync.view.value.queue.map { it.text } == listOf("다음 일", "뺄 일") }
        api.dequeue(t.id, "gone"); eventually("대기열에서 뺌") { sync.view.value.queue.map { it.text } == listOf("다음 일") }
        api.interrupt(t.id)
        eventually("중단") { (sync.view.value.items.lastOrNull() as? TimelineItem.TurnEnd)?.status == "interrupted" }
        assertEquals(1, sync.view.value.items.count { it is TimelineItem.User })
        // 중단한 뒤에는 저절로 시작하지 않고, 누르면 시작한다
        assertEquals(1, sync.view.value.queue.size); api.steer(t.id, "other")
        eventually("대기하던 일 시작") { sync.view.value.queue.isEmpty() && sync.view.value.activeTurn != null && sync.view.value.items.count { it is TimelineItem.User } == 2 }
        api.interrupt(t.id); eventually("다시 중단") { sync.view.value.activeTurn == null }
        s.connection.stop()
    }

    @Test fun `09b 작업 중에 처음 접속한 앱이 지금 상태를 그대로 이어받는다`() = runBlocking {
        val a = session(); a.online(); scenario(a, "long", 20)
        val t = thread(a); val one = a.open(t.id); val (m, e) = model(a)
        a.send(t.id, "길게", m, e)
        eventually("진행") { one.view.value.lastSeq > 20 }
        a.connection.stop()
        // 캐시가 전혀 없는 다른 휴대폰
        val b = session(); val link = b.online(); assertEquals(1, link.hello.activeTurns)
        eventually("목록") { b.refreshes.value > 0 }; assertTrue(b.threads.value.first { it.id == t.id }.active)
        val two = b.open(t.id)
        eventually("도중 상태") { two.view.value.activeTurn != null && two.view.value.items.any { it is TimelineItem.Assistant && !it.done && it.text.isNotEmpty() } }
        val at = two.view.value.lastSeq; eventually("이어서 받기") { two.view.value.lastSeq > at + 5 }
        // 작업 중에는 서버를 바꾸지 않고, 설치 절차도 실패로 끝나지 않는다.
        assertEquals(version(), (install(bundle()) as InstallOutcome.Ready).version)
        link.api.interrupt(t.id); eventually("중단") { (two.view.value.items.lastOrNull() as? TimelineItem.TurnEnd)?.status == "interrupted" }

        scenario(b, "tool_shell"); val t2 = thread(b); b.send(t2.id, "승인", m, e)
        eventually("승인 대기") { b.threads.value.any { it.id == t2.id && it.state == "waiting_approval" } }
        b.connection.stop()
        val c = session(); c.online(); val three = c.open(t2.id)
        fun ask() = three.view.value.items.filterIsInstance<TimelineItem.Tool>().firstOrNull { it.approval?.open == true }?.approval
        eventually("승인 복원") { ask() != null }
        c.requireApi().respond(ask()!!.id, "approve")
        eventually("완료", 20_000) { (three.view.value.items.lastOrNull() as? TimelineItem.TurnEnd)?.status == "completed" }
        c.connection.stop()
    }

    private fun version() = ReleaseVerifier(File(installer, "dev-signing.pub").readText()).verify(bundle().manifest, bundle().signature).version

    @Test fun `09c 서버보다 낮은 앱은 링크와 함께 거절된다`() = runBlocking {
        suspend fun hello(v: String) = connector.connect(target, creds, pin).use { runCatching { openLink(it, v) }.also { r -> r.getOrNull()?.close() } }
        val e = hello("0.0.9").exceptionOrNull() as AppOutdatedException
        assertEquals(version(), e.serverVersion); assertTrue(e.updateUrl!!.startsWith("https://")); assertTrue(ConnectionManager.isFatal(e))
        assertTrue(hello(version()).isSuccess); assertTrue(hello("99.99.0").isSuccess)
    }

    @Test fun `09d 서버의 더 새 버전은 다시 설치해도 낮추지 않는다`() = runBlocking {
        val r = connector.connect(target, creds, pin).use {
            Installer(it, File(installer, "bootstrap.sh").readBytes(), ReleaseVerifier(File(installer, "dev-signing.pub").readText()), "http://127.0.0.1:9", "0.0.9", null, noNet) {}.run(reinstall = true)
        }
        assertEquals(InstallOutcome.Ready(version(), true), r)
    }

    @Test fun `10 큰 PNG 는 축소본만 받고 원본은 흘려 받는다`() = runBlocking {
        inside("""python3 - <<'P'
import zlib,struct,os
w=h=4000
def c(t,d): return struct.pack('>I',len(d))+t+d+struct.pack('>I',zlib.crc32(t+d))
row=os.urandom(w*3)
z=zlib.compressobj(1); body=b''.join(z.compress(b'\0'+os.urandom(6000)+row[6000:]) for _ in range(h))+z.flush()
open('/home/dev/proj/big.png','wb').write(b'\x89PNG\r\n\x1a\n'+c(b'IHDR',struct.pack('>IIBBBBB',w,h,8,2,0,0,0))+c(b'IDAT',body)+c(b'IEND',b''))
P""")
        val s = session(); val link = s.online()
        val dir = Files.createTempDirectory("img").toFile()
        val im = dev.tether.core.image.RemoteImages(dir, scope, dev.tether.core.image.LinkImageRemote({ link.api }, { link.ssh }))
        val p = im.preview("/home/dev/proj/big.png", 1024).getOrThrow()
        println("원본 ${p.info.originalSize} → 축소본 ${p.file.length()} (${p.info.width}x${p.info.height})")
        assertTrue(p.info.originalSize > 20_000_000); assertTrue(p.file.length() < 3_000_000); assertEquals(1024, maxOf(p.info.width, p.info.height))
        var calls = 0
        val o = im.original("/home/dev/proj/big.png", p.info) { calls++ }.getOrThrow()
        assertEquals(p.info.originalSize, o.length()); assertTrue(calls > 10)
        s.connection.stop()
    }

    @Test fun `99 호스트 키가 바뀌면 차단한다`() = runBlocking {
        box("rotate-host"); delay(500)
        val e = runCatching { connector.connect(target, creds, pin) }.exceptionOrNull()
        assertTrue("$e", e is SshException.HostKeyChanged)
    }
}
