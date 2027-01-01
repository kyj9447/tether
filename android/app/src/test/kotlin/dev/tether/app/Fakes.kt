package dev.tether.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.tether.app.data.*
import dev.tether.core.keys.*
import dev.tether.core.model.*
import dev.tether.core.ssh.*
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import java.security.GeneralSecurityException

/** JVM 에는 AndroidKeyStore 가 없다. 실제 Keystore 는 기기 시험(DeviceTest)이 확인한다. */
class XorBox : SecretBox {
    override fun seal(plain: ByteArray, context: String) = context.toByteArray().let { c -> byteArrayOf(c.size.toByte()) + c + ByteArray(plain.size) { (plain[it].toInt() xor 0x5A).toByte() } }
    override fun open(sealed: ByteArray, context: String): ByteArray {
        val n = sealed[0].toInt()
        if (String(sealed, 1, n) != context) throw GeneralSecurityException("context")
        return ByteArray(sealed.size - 1 - n) { (sealed[it + 1 + n].toInt() xor 0x5A).toByte() }
    }
}

class HangingConnector : SshConnector { override suspend fun connect(target: SshTarget, credentials: SshCredentials, pinned: HostKey?): SshConnection = awaitCancellation() }

val ctx: Context get() = ApplicationProvider.getApplicationContext()
fun json(s: String) = TetherJson.parseToJsonElement(s) as kotlinx.serialization.json.JsonObject
val PIN = HostKey("ssh-ed25519", "AAAA", "SHA256:Jq9NCnjSNe65CGpgebFMMQp9pVJs8L2abseM3oyrLrM")

const val CONFIG = """{"revision":7,"pending_restart":[],"document":{"schema":1,"default_catalog_id":"qwen","backends":[
 {"id":"lfm","name":"LFM2.5-8B Q4_K_M","adapter":"snowllm","settings":{"recipe":"b/lfm"}},
 {"id":"llama","name":"Qwen 코딩 35B","adapter":"llama_cpp","settings":{"model_path":"/data/models/qwen.gguf","slots":2,"context_per_slot":65536,"cache_type_k":"f16","auto_start":true,"extra_args":["--flash-attn"]}}],
 "catalog":[{"id":"qwen","name":"Qwen 코딩 35B","description":"로컬 코딩용","backend_id":"llama","model":"qwen","order":0,"hidden":false,"capabilities":{"tools":true,"images":false,"reasoning":true},"default_effort":"high",
  "efforts":[{"id":"low","label":"낮음","context_limit":32768,"max_output_tokens":4096,"compact_at":24576,"params":{}},{"id":"high","label":"높음","context_limit":65536,"max_output_tokens":16384,"compact_at":49152,"params":{"reasoning_effort":"high"}}],"sampling":{"temperature":0.6,"top_p":null},"instructions":""},
  {"id":"lfm","name":"LFM2.5-8B Q4_K_M","description":"SnowLLM","backend_id":"lfm","model":"lfm","order":1,"hidden":false,"capabilities":{"tools":true},"default_effort":"low","efforts":[{"id":"low","label":"낮음","context_limit":32768,"max_output_tokens":8192,"compact_at":24576,"params":{}}],"sampling":{},"instructions":""}]}}"""
const val ADAPTERS = """[{"id":"snowllm","name":"SnowLLM","managed":true,"description":"","fields":[]},
 {"id":"llama_cpp","name":"llama.cpp","managed":true,"description":"GGUF 모델을 폭넓게 지원하는 범용 엔진","fields":[
 {"key":"model_path","label":"모델 파일","help":"","type":"fixed","required":true,"default":null,"options":null,"min":null,"max":null,"apply":"restart","group":"실행"},
 {"key":"extra_args","label":"추가 인자","help":"","type":"string_list","required":false,"default":[],"options":null,"min":null,"max":null,"apply":"restart","group":"실행"},
 {"key":"slots","label":"슬롯 수","help":"동시에 처리할 대화 수","type":"int","required":false,"default":1,"options":null,"min":1,"max":64,"apply":"restart","group":"자원"},
 {"key":"context_per_slot","label":"슬롯당 컨텍스트","help":"","type":"int","required":false,"default":32768,"options":null,"min":512,"max":null,"apply":"restart","group":"자원"},
 {"key":"cache_type_k","label":"K 캐시 형식","help":"","type":"enum","required":false,"default":"f16","options":[{"value":"f16","label":"f16"},{"value":"q8_0","label":"q8_0"}],"min":null,"max":null,"apply":"restart","group":"자원"},
 {"key":"auto_start","label":"필요할 때 자동 시작","help":"","type":"bool","required":false,"default":false,"options":null,"min":null,"max":null,"apply":"immediate","group":"동작"}]}]"""

fun ev(seq: Long, type: String, data: String, thread: String = "t1") = ThreadEvent(thread, seq, 1_700_000_000_000 + seq * 900, "turn1", type, json(data))

val EVENTS = listOf(
    ev(1, "turn.started", """{"text":"로그인 화면이 회전하면 입력값이 사라져. 원인을 찾아서 고쳐 줘","catalog_id":"qwen","effort":"high","client_id":"c1"}"""),
    ev(2, "reasoning.completed", """{"item_id":"r1","text":"상태가 remember 에만 있다."}"""),
    ev(3, "tool.started", """{"item_id":"a","name":"search","arguments":{"pattern":"remember \\{ mutableStateOf"},"summary":"remember { mutableStateOf"}"""),
    ev(4, "tool.completed", """{"item_id":"a","ok":true,"exit_code":null,"output":"app/Login.kt:41\n","truncated":false,"diff":null}"""),
    ev(5, "tool.started", """{"item_id":"b","name":"edit_file","arguments":{"path":"app/Login.kt"},"summary":"app/Login.kt"}"""),
    ev(6, "tool.completed", """{"item_id":"b","ok":true,"exit_code":null,"output":"","truncated":false,"diff":"--- a/app/Login.kt\n+++ b/app/Login.kt\n@@ -41,1 +41,1 @@\n-    var user by remember { mutableStateOf(\"\") }\n+    var user by rememberSaveable { mutableStateOf(\"\") }\n"}"""),
    ev(7, "message.completed", """{"item_id":"m1","text":"원인은 `Login.kt` 41행입니다. 입력값을 **remember** 에만 두어 화면이 다시 만들어질 때 사라졌습니다.\n\n- `rememberSaveable` 로 바꿨습니다\n- 비밀번호 칸은 일부러 그대로 뒀습니다\n\n```kotlin\nvar user by rememberSaveable {\n    mutableStateOf(\"\")\n}\n```\n\n| 항목 | 전 | 후 |\n|---|---|---|\n| 회전 | 사라짐 | 유지 |"}"""),
    ev(8, "tool.started", """{"item_id":"c","name":"shell","arguments":{"command":"./gradlew :app:test --tests LoginTest"},"summary":"./gradlew :app:test --tests LoginTest"}"""),
    ev(9, "approval.requested", """{"approval_id":"ap1","item_id":"c","name":"shell","summary":"./gradlew :app:test --tests LoginTest","arguments":{"command":"./gradlew :app:test --tests LoginTest"}}"""),
)

/** 요청에 정해진 답을 하는 서버. 실제 SSH 대신 bridge 의 양 끝을 흉내 낸다. */
class FakeServer : SshConnector {
    val calls = java.util.Collections.synchronizedList(ArrayList<Pair<String, kotlinx.serialization.json.JsonObject>>())
    private val engines = """{"items":[
      {"id":"llama_cpp","name":"llama.cpp","description":"GGUF 모델을 폭넓게 지원하는 범용 엔진","homepage":"https://github.com/ggml-org/llama.cpp","source":"GitHub 공식 릴리스","license":"MIT","need_gib":2,"supported":true,"variants":["vulkan","cpu"],"recommended":"vulkan","installed":{"version":"b1","variant":"vulkan"},"latest":"b2","models":1},
      {"id":"halogen","name":"halogen","description":"AMD Strix Halo 전용 고속 엔진","homepage":"https://github.com/peonist-ai/halogen-flash-server","source":"공식 컨테이너 이미지 (ghcr.io)","license":"halogen EULA","need_gib":15,"supported":false,"reason":"AMD Strix Halo(gfx1151) 가 필요합니다","variants":[],"recommended":"","latest":"0.25.0","models":0},
      {"id":"snowllm","name":"SnowLLM","description":"AMD Ryzen 내장 GPU 용 고속 엔진","homepage":"https://github.com/SnowLLM/SnowLLM","source":"PyPI, AMD ROCm 패키지","license":"Apache-2.0","need_gib":20,"supported":true,"variants":["rocm"],"recommended":"rocm","latest":"0.4.13","models":0}]}"""
    private val job = """{"id":"jb1","kind":"model","title":"Tiny-GGUF 받기","params":{"engine":"llama_cpp","id":"acme/Tiny-GGUF","variant":"q4"},"state":"running","step":"Tiny-GGUF 내려받기","done":1200000000,"total":2740937888,"error":null,"log":[],"created_at":5}"""
    fun answer(m: String): String = when (m) {
        "system.hello" -> """{"protocol":1,"server_version":"${dev.tether.app.BuildConfig.VERSION_NAME}","server_id":"s1","active_turns":0,"capabilities":[]}"""
        "config.get" -> CONFIG; "adapter.list" -> """{"adapters":$ADAPTERS}"""
        "project.list", "thread.list", "job.list" -> """{"items":[]}"""
        "engine.list" -> engines
        "backend.status" -> """{"items":[{"id":"llama","state":"ready","active_turns":0},{"id":"lfm","state":"stopped"}]}"""
        "model.list" -> """{"items":[{"key":"half","engine":"llama_cpp","id":"acme/Half","variant":"q8","name":"Half","ready":false}]}"""
        "model.search" -> """{"items":[{"id":"acme/Tiny-GGUF","name":"Tiny-GGUF","author":"acme","downloads":1234567,"likes":3,"gated":false,"tools":true},{"id":"acme/Old-GGUF","name":"Old-GGUF","author":"acme","downloads":90,"gated":true,"tools":false}],"next_cursor":"n"}"""
        "model.files" -> """{"id":"acme/Tiny-GGUF","url":"https://huggingface.co/acme/Tiny-GGUF","license":"apache-2.0","gated":false,"context":262144,"tools":true,"variants":[{"id":"q2","label":"Q2_K","bytes":1500000000,"fit":"ok"},{"id":"q4","label":"Q4_K_M","bytes":2740937888,"fit":"ok","recommended":true},{"id":"f16","label":"BF16","bytes":84243936320,"fit":"no"}]}"""
        "model.install", "engine.install" -> """{"job":$job}"""
        "secret.list" -> """{"names":[]}"""
        else -> "{}"
    }
    override suspend fun connect(target: SshTarget, credentials: SshCredentials, pinned: HostKey?): SshConnection = object : SshConnection {
        @Volatile override var isConnected = true
        private val open = java.util.concurrent.CopyOnWriteArrayList<ExecChannel>()
        override fun openExec(command: String): ExecChannel = bridge().also { open += it }
        override suspend fun download(remotePath: String, dest: java.io.File, maxBytes: Long, onProgress: (Long) -> Unit) = throw NotImplementedError()
        override suspend fun upload(source: UploadSource, remotePath: String, onProgress: (Long) -> Unit) = throw NotImplementedError()
        override suspend fun removeRemote(remotePath: String) {}
        override fun close() { isConnected = false; open.forEach { it.close() } }
    }
    private fun bridge(): ExecChannel {
        val up = java.io.PipedOutputStream(); val upIn = java.io.PipedInputStream(up, 1 shl 16)
        // 줄을 여러 스레드가 쓰고 읽으므로 끝을 스레드 수명과 묶는 Piped 대신 큐를 쓴다
        val down = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
        val out = object : java.io.InputStream() {
            var cur = ByteArray(0); var at = 0
            private fun fill(): Boolean { while (at >= cur.size) { cur = down.take(); at = 0; if (cur.isEmpty()) { down.put(cur); return false } }; return true }
            override fun read(): Int = if (fill()) cur[at++].toInt() and 0xff else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int { if (!fill()) return -1; val n = minOf(len, cur.size - at); cur.copyInto(b, off, at, at + n); at += n; return n }
        }
        Thread({
            runCatching { upIn.bufferedReader().forEachLine { l ->
                val r = json(l); val id = r["id"] ?: return@forEachLine; val m = (r["method"] as kotlinx.serialization.json.JsonPrimitive).content
                calls += m to (r["params"] as? kotlinx.serialization.json.JsonObject ?: json("{}"))
                down.put("""{"jsonrpc":"2.0","id":$id,"result":${answer(m).replace("\n", " ")}}""".plus("\n").toByteArray())
            } }
            down.put(ByteArray(0))
        }, "fake-bridge").apply { isDaemon = true; start() }
        return object : ExecChannel {
            override val stdin = up; override val stdout = out; override val stderr = java.io.ByteArrayInputStream(ByteArray(0)); override val exitStatus = -1
            override fun close() { runCatching { up.close() }; down.put(ByteArray(0)) }
        }
    }
}

/** 서버에 한 번 연결했던 것과 같은 캐시를 넣은 앱 상태. */
fun seeded(connector: SshConnector = HangingConnector()): AppState {
    val db = AppDb(ctx, null); val box = XorBox()
    val key = runBlocking { KeyRepo(db, box).generate(KeyKind.ED25519, "내 키", "tether") }
    db.saveProfile(Profile("p1", "작업용 서버", "10.0.0.8", 22, "dev", key.id, PIN, true))
    val s = db.eventStore("p1")
    runBlocking {
        val now = System.currentTimeMillis()
        s.putCache("config", CONFIG); s.putCache("adapters", ADAPTERS)
        s.putCache("projects", """[{"id":"pr","name":"메모 앱","path":"/home/dev/memo","approval_policy":"ask","git":{"branch":"main","dirty":true},"created_at":1},{"id":"pr2","name":"블로그","path":"/home/dev/blog","approval_policy":"auto_edit","created_at":2}]""")
        s.putCache("threads", """[{"id":"t1","project_id":"pr","title":"회전하면 입력값이 사라지는 문제","state":"waiting_approval","last_seq":9,"updated_at":$now},
          {"id":"t2","project_id":"pr2","title":"글 목록을 연도별로 묶기","state":"running","last_seq":4,"updated_at":${now - 300_000}},{"id":"t3","project_id":"pr","title":"의존성 정리","state":"idle","last_seq":4,"updated_at":${now - 90_000_000}}]""")
        s.append("t1", EVENTS)
    }
    return AppState(ctx, db, box, connector)
}
