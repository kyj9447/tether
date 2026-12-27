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
 {"id":"mock","name":"가짜 모델","adapter":"mock","settings":{"scenario":"echo"}},
 {"id":"llama","name":"llama.cpp","adapter":"llama_server","settings":{"executable":"/opt/llama/llama-server","model_path":"/data/models/qwen.gguf","slots":2,"context_per_slot":65536,"cache_type_k":"f16","auto_start":true,"extra_args":["--flash-attn"]}}],
 "catalog":[{"id":"qwen","name":"Qwen 코딩 35B","description":"로컬 코딩용","backend_id":"llama","model":"qwen","order":0,"hidden":false,"capabilities":{"tools":true,"images":false,"reasoning":true},"default_effort":"high",
  "efforts":[{"id":"low","label":"낮음","context_limit":32768,"max_output_tokens":4096,"compact_at":24576,"params":{}},{"id":"high","label":"높음","context_limit":65536,"max_output_tokens":16384,"compact_at":49152,"params":{"reasoning_effort":"high"}}],"sampling":{"temperature":0.6,"top_p":null},"instructions":""},
  {"id":"mock-chat","name":"가짜 모델","description":"","backend_id":"mock","model":"mock","order":1,"hidden":false,"capabilities":{"tools":true},"default_effort":"low","efforts":[{"id":"low","label":"낮음","context_limit":32768,"max_output_tokens":8192,"compact_at":24576,"params":{}}],"sampling":{},"instructions":""}]}}"""
const val ADAPTERS = """[{"id":"mock","name":"가짜 모델","managed":false,"description":"모델 없이 화면과 도구를 시험합니다.","fields":[]},
 {"id":"llama_server","name":"llama.cpp 서버","managed":true,"description":"llama-server 를 직접 실행합니다.","fields":[
 {"key":"executable","label":"실행 파일","help":"","type":"path","required":true,"default":null,"options":null,"min":null,"max":null,"apply":"restart","group":"실행"},
 {"key":"model_path","label":"모델 파일","help":"","type":"path","required":true,"default":null,"options":null,"min":null,"max":null,"apply":"restart","group":"실행"},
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
