package dev.tether.core

import dev.tether.core.model.*
import dev.tether.core.rpc.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream

class RpcTest {
    /** 바이트를 임의의 조각으로 나눠 준다. */
    private class Chunked(private val data: ByteArray, private val n: Int) : InputStream() {
        private var p = 0
        override fun read() = if (p < data.size) data[p++].toInt() and 255 else -1
        override fun read(b: ByteArray, off: Int, len: Int): Int { if (p >= data.size) return -1; val c = minOf(n, len, data.size - p); data.copyInto(b, off, p, p + c); p += c; return c }
    }

    @Test fun `줄 나누기는 조각 크기와 무관하다`() {
        val text = "{\"a\":\"한글🙂\"}\n\n{\"b\":2}\r\n잘린 조각"
        for (n in 1..40) {
            val r = LineReader(Chunked(text.toByteArray(), n), 1000)
            assertEquals("{\"a\":\"한글🙂\"}", r.readLine()); assertEquals("", r.readLine()); assertEquals("{\"b\":2}", r.readLine()); assertNull(r.readLine())
        }
    }

    @Test fun `줄 길이 제한`() {
        val max = MAX_LINE_BYTES
        val exact = ByteArray(max) { 'x'.code.toByte() }
        assertEquals(max, LineReader(ByteArrayInputStream(exact + '\n'.code.toByte()), max).readLine()!!.length)
        // 끝나지 않는 줄도 한계 근처에서 멈춰야 한다.
        var served = 0L
        val endless = object : InputStream() {
            override fun read() = 'x'.code
            override fun read(b: ByteArray, off: Int, len: Int): Int { b.fill('x'.code.toByte(), off, off + len); served += len; return len }
        }
        assertThrows(FramingException::class.java) { LineReader(endless, max).readLine() }
        assertTrue(served < max + 200_000)
        assertThrows(FramingException::class.java) { LineReader(ByteArrayInputStream(byteArrayOf(0xC3.toByte(), 0x28, 10)), max).readLine() }
    }

    private class Pipe {
        val toClient = PipedOutputStream(); private val clientIn = PipedInputStream(toClient, 65536)
        private val fromClient = PipedOutputStream(); private val serverIn = PipedInputStream(fromClient, 65536)
        val client = RpcClient(clientIn, fromClient).start()
        val reader = serverIn.bufferedReader()
        fun say(s: String) { toClient.write((s + "\n").toByteArray()); toClient.flush() }
    }
    private val none = JsonObject(emptyMap())

    @Test fun `응답 순서가 바뀌어도 id 로 짝을 맞춘다`() = runBlocking {
        val p = Pipe()
        val a = async(Dispatchers.Default) { runCatching { p.client.request("a", none) } }
        val la = json(p.reader.readLine())
        val b = async(Dispatchers.Default) { p.client.request("b", none) }
        val lb = json(p.reader.readLine())
        assertEquals("2.0", la.str("jsonrpc")); assertTrue(la.long("id")!! < lb.long("id")!!)
        p.say("Welcome to host") // 셸 인사말
        p.say("""{"jsonrpc":"2.0","id":${lb.long("id")},"result":{"v":"B"}}""")
        p.say("""{"jsonrpc":"2.0","method":"event","params":{"x":1}}""")
        p.say("""{"jsonrpc":"2.0","id":${la.long("id")},"error":{"code":-1,"message":"안 됨","data":{"kind":"validation_failed","issues":[{"path":"/models/0/url","severity":"error","code":"c","message":"m"}]}}}""")
        assertEquals("B", b.await().jsonObject.str("v"))
        val e = a.await().exceptionOrNull() as RpcException.Remote
        assertEquals("validation_failed", e.kind); assertEquals("/models/0/url", e.issues.single().path)
        assertEquals("event", p.client.notifications.receive().method)
    }

    @Test fun `끊기면 기다리던 요청은 결과 불명이 된다`() = runBlocking {
        val p = Pipe()
        val a = async(Dispatchers.Default) { runCatching { p.client.request("a", none) } }
        p.reader.readLine(); p.toClient.close()
        assertTrue(a.await().exceptionOrNull() is RpcException.OutcomeUnknown)
        assertTrue(runCatching { p.client.request("b", none) }.exceptionOrNull() is RpcException.OutcomeUnknown)
    }

    @Test fun `시간 초과와 너무 큰 요청`() = runBlocking {
        val p = Pipe()
        assertTrue(runCatching { p.client.request("a", none, 100) }.exceptionOrNull() is RpcException.OutcomeUnknown)
        val big = buildJsonObject { put("t", "x".repeat(MAX_LINE_BYTES)) }
        assertEquals("invalid_params", (runCatching { p.client.request("a", big) }.exceptionOrNull() as RpcException.Remote).kind)
    }

    @Test fun `깨진 JSON 은 연결을 끝낸다`() = runBlocking {
        val p = Pipe(); p.say("""{"jsonrpc":"2.0","method":"x","params":{}}"""); p.say("{깨짐")
        assertTrue(withTimeout(5000) { p.client.awaitClosed() } is FramingException)
    }

    /** replies/ 는 실제 서버 0.2.0 의 응답이다. 형식이 바뀌면 `tether cli rpc 메서드` 로 다시 받는다. */
    @Test fun `실제 서버의 응답을 모두 읽는다`() = runBlocking {
        val p = Pipe(); val api = TetherApi(p.client)
        suspend fun <T> ask(file: String, f: suspend TetherApi.() -> T): T = coroutineScope {
            val r = async(Dispatchers.Default) { api.f() }
            val id = TetherJson.parseToJsonElement(withContext(Dispatchers.IO) { p.reader.readLine() }).jsonObject.long("id")
            val body = TetherJson.parseToJsonElement(javaClass.getResource("/replies/$file.json")!!.readText())
            p.say("""{"jsonrpc":"2.0","id":$id,"result":$body}"""); r.await()
        }
        ask("host.info") { host() }.let { assertTrue(it.memory!! > 1L shl 36); assertEquals(32, it.threads); assertEquals(1L shl 30, it.gpus.single().total); assertNotNull(it.npu); assertTrue(it.disk!!.free > 0) }
        ask("system.monitor") { monitor() }.let { assertTrue(it.memory.total > 0 && it.memory.daemon > 0); assertNotNull(it.cpu) }
        ask("engine.list") { engines() }.let { l -> assertEquals(5, l.size); assertEquals("b13865", l.first().installed!!.version); assertTrue(l.any { it.hint != null }) }
        assertEquals("ready", ask("profile.status") { profileStatus() }.single().state)
        assertEquals("done", ask("job.list") { jobs() }.single().state)
        assertTrue(ask("adapter.list") { adapters() }.any { it.media }); assertEquals(1, ConfigDoc.profiles(ask("config.get") { config() }.document).size)
        assertNotNull(ask("system.status") { status() }.update)
        ask("model.search") { searchModels("llama_cpp", "x", null) }.let { assertEquals(setOf("huggingface", "modelscope"), it.items.map { m -> m.source }.toSet()); assertEquals(752393024L, it.items.first().params) }
        assertEquals(262144, ask("model.files") { modelFiles("llama_cpp", "huggingface", "x") }.context)
        assertEquals(3, ask("model.files.modelscope") { modelFiles("llama_cpp", "modelscope", "x") }.variants.size)
    }
}
