package dev.tether.core

import dev.tether.core.forms.*
import dev.tether.core.image.*
import dev.tether.core.install.*
import dev.tether.core.model.*
import dev.tether.core.text.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger

class FormsTest {
    private val adapter = TetherJson.decodeFromString(Adapter.serializer(), """{"id":"zz","name":"처음 보는 어댑터","managed":true,"description":"","new_field":1,"fields":[
      {"key":"url","label":"주소","help":"h","type":"string","required":true,"default":null,"options":null,"min":null,"max":null,"apply":"immediate","group":"연결"},
      {"key":"n","label":"수","help":"","type":"int","required":false,"default":2,"options":null,"min":1,"max":8,"apply":"restart","group":"자원"},
      {"key":"f","label":"","help":"","type":"float","required":false,"default":null,"options":null,"min":0,"max":2,"apply":"immediate","group":"자원"},
      {"key":"b","label":"","help":"","type":"bool","required":false,"default":true,"options":null,"min":null,"max":null,"apply":"immediate","group":"자원"},
      {"key":"e","label":"","help":"","type":"enum","required":false,"default":"a","options":[{"value":"a","label":"A"},{"value":3,"label":"셋"}],"min":null,"max":null,"apply":"immediate","group":"자원"},
      {"key":"l","label":"","help":"","type":"string_list","required":false,"default":[],"options":null,"min":null,"max":null,"apply":"restart","group":"고급"},
      {"key":"m","label":"","help":"","type":"string_map","required":false,"default":{},"options":null,"min":null,"max":null,"apply":"restart","group":"고급"}]}""")
    private fun f(k: String) = adapter.fields.first { it.key == k }

    @Test fun `모르는 어댑터도 설명만으로 양식이 된다`() {
        assertEquals(listOf("연결", "자원", "고급"), AdapterForm.groups(adapter).map { it.first })
        var s = AdapterForm.defaults(adapter).with("unknown", JsonPrimitive("keep"))
        assertEquals("필수 항목입니다.", AdapterForm.check(f("url"), s))
        s = AdapterForm.write(f("url"), FieldValue.Text("http://x"), s)
        s = AdapterForm.write(f("n"), FieldValue.Text("4"), s)
        s = AdapterForm.write(f("e"), FieldValue.Text("3"), s)
        s = AdapterForm.write(f("l"), FieldValue.Items(listOf("-a", "b c")), s)
        s = AdapterForm.write(f("m"), FieldValue.Pairs(listOf("K" to "v", "" to "무시")), s)
        s = AdapterForm.write(f("b"), FieldValue.Bool(false), s)
        assertEquals(json("""{"n":4,"b":false,"e":3,"l":["-a","b c"],"m":{"K":"v"},"unknown":"keep","url":"http://x"}"""), s)
        assertTrue(adapter.fields.all { AdapterForm.check(it, s) == null })
        for (x in adapter.fields) assertEquals(x.key, s, AdapterForm.write(x, AdapterForm.read(x, s), s))
    }

    @Test fun `범위와 형식 검사`() {
        fun chk(k: String, t: String) = AdapterForm.check(f(k), AdapterForm.write(f(k), FieldValue.Text(t), JsonObject(emptyMap())))
        assertEquals("1 이상이어야 합니다.", chk("n", "0")); assertEquals("8 이하여야 합니다.", chk("n", "9")); assertEquals("정수를 입력하세요.", chk("n", "4x"))
        assertNull(chk("n", "")); assertEquals("숫자를 입력하세요.", chk("f", "NaN")); assertNull(chk("f", "0.5")); assertNotNull(chk("e", "zzz"))
    }

    @Test fun `문제 위치 연결`() {
        val i = listOf(Issue("/profiles/1/settings/url"), Issue("/profiles/10/settings/url"))
        assertEquals(1, AdapterForm.issuesAt(i, "/profiles/1").size)
    }

    @Test fun `설정 편집은 모르는 필드와 참조를 지킨다`() {
        val doc = json("""{"schema":2,"x":9,"default_profile_id":"c","models":[{"id":"a","z":1,"settings":{"slots":1,"device":"auto"},"thinking":[{"id":"off"},{"id":"on"}]},{"id":"img","thinking":[{"id":"default"}]}],
            "profiles":[{"id":"c","model_id":"a","name":"빠름","order":0,"y":2,"settings":{"slots":3},"thinking":["on"]},{"id":"i","model_id":"img","name":"그림","order":1}]}""")
        val c = ConfigDoc.profile(doc, "c")!!
        assertEquals(3, ConfigDoc.settings(doc, c).int("slots")); assertEquals("auto", ConfigDoc.settings(doc, c).str("device"))
        assertEquals(listOf("on"), ConfigDoc.thinking(doc, c).map { it.str("id") }); assertEquals(listOf("c"), ConfigDoc.chat(doc).map { it.str("id") })
        val (d, id) = ConfigDoc.copyProfile(doc, c); assertEquals("c-2", id); assertEquals("빠름 2", ConfigDoc.profile(d, id)!!.str("name"))
        val (d2, id2) = ConfigDoc.copyProfile(d, ConfigDoc.profile(d, id)!!); assertEquals("빠름 3", ConfigDoc.profile(d2, id2)!!.str("name"))
        assertEquals(9, d2.int("x")); assertEquals(2, ConfigDoc.profile(d2, id2)!!.int("y")); assertEquals(1, ConfigDoc.model(d2, "a")!!.int("z"))
        // 기본 프로파일을 지우면 대화용 가운데 다음 것이 기본이 된다
        assertEquals("c-2", ConfigDoc.removeProfile(d, "c").str("default_profile_id")); assertEquals(JsonNull, ConfigDoc.removeProfile(doc, "c")["default_profile_id"])
        assertEquals("a-2", ConfigDoc.uniqueId("A", listOf("a")))
    }
}

class ReleaseTest {
    private val priv = Ed25519PrivateKeyParameters(SecureRandom())
    private val pub = b64(priv.generatePublicKey().encoded)
    private val hash = "ab".repeat(32)
    private fun manifest(v: String = "1.0.0", proto: Int = 1, file: String = "tether-x") =
        """{"schema":1,"version":"$v","protocol":$proto,"artifacts":[{"target":"x","file":"$file","sha256":"$hash","size":5}]}""".toByteArray()
    private fun sign(b: ByteArray, k: Ed25519PrivateKeyParameters = priv) = b64(Ed25519Signer().run { init(true, k); update(b, 0, b.size); generateSignature() })

    @Test fun `올바른 서명만 통과한다`() {
        val v = ReleaseVerifier(pub + "\n"); val m = manifest()
        assertEquals("1.0.0", v.verify(m, sign(m) + "\n").version)
        fun bad(b: ByteArray, s: String) { assertThrows(ReleaseException::class.java) { v.verify(b, s) } }
        bad(m.copyOf().also { it[30] = (it[30] + 1).toByte() }, sign(m)); bad(m, sign(m, Ed25519PrivateKeyParameters(SecureRandom())))
        bad(m, ""); bad(m, "!!!"); bad(m, b64(ByteArray(64)))
        for (x in listOf(manifest(proto = 2), manifest(v = "../x"), manifest(file = "../../etc"), "{}".toByteArray())) bad(x, sign(x))
    }

    @Test fun `기본 서명 공개키를 읽을 수 있다`() { ReleaseVerifier(File("../../installer/dev-signing.pub").readText()) }
}

class MarkdownTest {
    private fun plain(s: List<MdSpan>) = s.joinToString("") { it.text }
    @Test fun `블록`() {
        val b = Markdown.parse("# 제목\n본문 **굵게** `code` snake_case_name\n\n- [x] 하나\n  - 둘\n1. 셋\n\n> 인용\n\n| a | b |\n|---|:-:|\n| 1 | 2 |\n\n---\n![그림](out/a.png)\n```kotlin\nval x = 1\n```\n끝")
        assertEquals(listOf("Heading", "Paragraph", "Item", "Item", "Item", "Quote", "Table", "Rule", "Image", "Code", "Paragraph"), b.map { it.javaClass.simpleName })
        val p = (b[1] as MdBlock.Paragraph).text
        assertTrue(p.any { it.bold && it.text == "굵게" }); assertTrue(p.any { it.code && it.text == "code" }); assertTrue(plain(p).endsWith("snake_case_name"))
        assertEquals(true, (b[2] as MdBlock.Item).checked); assertEquals(1, (b[3] as MdBlock.Item).depth)
        assertEquals(MdBlock.Code("kotlin", "val x = 1", true), b[9]); assertEquals("out/a.png", (b[8] as MdBlock.Image).path)
    }
    @Test fun `잘린 입력은 어느 지점이든 안전하다`() {
        val s = "**굵게** *기울임* `코드` [링크](http://a.b/c) ~~x~~\n```py\nprint('hi')\n```\n| a | b |\n|--|--|\n| 1 | 2 |\n> > q\n1. x"
        for (i in 0..s.length) Markdown.parse(s.substring(0, i))
        assertFalse((Markdown.parse("```py\nx").single() as MdBlock.Code).closed)
    }
    @Test fun `글과 목록과 표 속의 그림도 보인다`() {
        fun img(t: String) = Markdown.parse(t).filterIsInstance<MdBlock.Image>().map { it.path }
        assertEquals(listOf("a.png", "b c.png"), img("보기 ![그림](a.png) 와 ![둘](<b c.png>) 끝"))
        assertEquals(listOf("c.png", "d.png"), img("- 하나 ![x](c.png)\n\n| a |\n|---|\n| ![y](d.png) |"))
        assertEquals("코드 안은 그대로 글이다", emptyList<String>(), img("쓰는 법: `![x](e.png)` 와 ``![x](`f.png)``"))
        assertEquals("보기 그림 끝", plain((Markdown.parse("보기 ![그림](a.png) 끝")[0] as MdBlock.Paragraph).text))
        assertEquals("잘린 그림은 아직 그림이 아니다", emptyList<String>(), img("보기 ![그림](a.pn"))
    }
    @Test fun `링크와 주소`() {
        val p = Markdown.inline("보기 [문서](https://x.y/z) 그리고 https://a.b/c.")
        assertEquals(listOf("https://x.y/z", "https://a.b/c"), p.mapNotNull { it.link }); assertEquals("보기 문서 그리고 https://a.b/c.", plain(p))
    }
    @Test fun `변경 줄 분류`() {
        val d = Diff.parse("--- a/x\n+++ b/x\n@@ -1 +1 @@\n--- 지움\n+추가\n 그대로")
        assertEquals(listOf(DiffKind.META, DiffKind.META, DiffKind.HUNK, DiffKind.REMOVE, DiffKind.ADD, DiffKind.CONTEXT), d.map { it.kind }); assertEquals(1 to 1, Diff.stats(d))
    }
    @Test fun `승인 전 쓰기 요청도 변경 내용으로 보인다`() {
        assertEquals(listOf("+a", "+", "+b"), Diff.proposed("a\n\nb\n", null, null)!!.map { it.text })
        assertEquals(listOf(DiffKind.REMOVE, DiffKind.ADD, DiffKind.ADD), Diff.proposed(null, "x", "y\nz")!!.map { it.kind })
        assertEquals(emptyList<DiffLine>(), Diff.proposed("", null, null)); assertNull(Diff.proposed(null, null, null))
    }
    @Test fun `이미지 경로`() {
        assertEquals(listOf("/tmp/a.png", "out/b.JPG"), ImagePaths.find("저장: /tmp/a.png, `out/b.JPG` https://x/y.png a.pngx"))
        assertEquals("/p/out/b.jpg", ImagePaths.resolve("./x/../out/b.jpg", "/p")); assertNull(ImagePaths.resolve("https://a/b.png", "/p"))
    }
}

class ImagesTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private class Remote(val fail: Boolean = false, val offline: Boolean = false) : ImageRemote {
        val previews = AtomicInteger(); val downloads = AtomicInteger(); val now = AtomicInteger(); val peak = AtomicInteger()
        override suspend fun preview(path: String, maxEdge: Int): FilePreview { if (offline) throw OfflineException(); previews.incrementAndGet(); return FilePreview("/cache$path", 10, 10, 100, 100, 999) }
        override suspend fun download(remotePath: String, dest: File, maxBytes: Long, onProgress: (Long) -> Unit) {
            downloads.incrementAndGet(); val n = now.incrementAndGet(); peak.updateAndGet { maxOf(it, n) }
            delay(30); now.decrementAndGet(); if (fail) error("실패"); dest.writeText(remotePath)
        }
    }
    private fun dir() = Files.createTempDirectory("img").toFile()

    @Test fun `동시 전송 제한과 중복 제거`() = runBlocking {
        val r = Remote(); val im = RemoteImages(dir(), scope, r, maxConcurrent = 2)
        val all = (0 until 40).map { i -> async { im.preview("/a${i % 8}.png", 512) } }.awaitAll()
        assertTrue(all.all { it.isSuccess }); assertEquals(8, r.downloads.get()); assertEquals(8, r.previews.get()); assertTrue(r.peak.get() <= 2)
    }
    @Test fun `실패는 자동으로 되풀이하지 않는다`() = runBlocking {
        val d = dir(); val r = Remote(fail = true); val im = RemoteImages(d, scope, r)
        repeat(20) { assertTrue(im.preview("/a.png", 512).isFailure) }
        im.forgetOffline(); assertTrue(im.preview("/a.png", 512).isFailure)
        assertEquals(1, r.downloads.get()); assertEquals("조각 파일이 남지 않는다", 0, d.list()!!.size)
        im.retry("/a.png"); im.preview("/a.png", 512); assertEquals(2, r.downloads.get())
    }
    @Test fun `캐시 정리`() {
        val d = dir(); repeat(5) { File(d, "p-$it.jpg").apply { writeBytes(ByteArray(100)); setLastModified(1000L * it) } }; File(d, "x.part").writeText("x")
        RemoteImages(d, scope, Remote()).trim(250)
        assertEquals(setOf("p-4.jpg", "p-3.jpg"), d.list()!!.toSet())
    }
}
