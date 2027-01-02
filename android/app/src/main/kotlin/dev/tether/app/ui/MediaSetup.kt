package dev.tether.app.ui

import dev.tether.design.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tether.core.model.*
import dev.tether.core.sync.ConnState
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*

/** Hugging Face 에서 부품("part")이나 LoRA("lora") 파일 하나를 고른다. */
@Composable
private fun HubFilePicker(title: String, kind: String, start: String, onDismiss: () -> Unit, onPick: (String, ModelVariant) -> Unit) {
    val session = LocalProfile.current.session
    var query by remember { mutableStateOf(start) }; var repo by remember { mutableStateOf<String?>(null) }
    val found = rememberLoaded(query) { delay(450); session.requireApi().searchModels("sdcpp", query.trim(), null, kind) }
    val files = rememberLoaded(repo) { repo?.let { session.requireApi().modelFiles("sdcpp", "huggingface", it, kind) } }
    Dialog({ if (repo != null) repo = null else onDismiss() }, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = Tok.color.bg) {
            Column(Modifier.systemBarsPadding().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(Tok.space.xs), verticalAlignment = Alignment.CenterVertically) {
                    IconBtn({ if (repo != null) repo = null else onDismiss() }) { Icon(if (repo != null) Ico.Back else Ico.Close, if (repo != null) "뒤로" else "닫기") }
                    Text(repo?.substringAfterLast('/') ?: title, Modifier.weight(1f), style = Tok.text.heading, maxLines = 1)
                }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = Tok.space.edge), verticalArrangement = Arrangement.spacedBy(Tok.space.lg)) {
                    val r = repo; val loading = if (r == null) found.loading else files.loading
                    if (r == null) Field("저장소 찾기", query, { query = it })
                    (if (r == null) found.error else files.error)?.let { Notice(it, error = true) { SoftButton("다시 시도", { if (r == null) found.reload() else files.reload() }) } }
                    if (loading) Row(verticalAlignment = Alignment.CenterVertically) { Spinner(); Spacer(Modifier.width(Tok.space.md)); Hint("찾는 중") }
                    else if (r == null) {
                        val items = found.value?.items.orEmpty()
                        if (items.isEmpty() && found.error == null) Hint("맞는 저장소 없음")
                        ListPanel { items.forEachIndexed { i, m -> if (i > 0) Line(); Row2(m.name.ifBlank { m.id }, listOfNotNull(m.summary, m.author.ifBlank { null }, "동의 필요".takeIf { m.gated }).joinToString(", ")) { repo = m.id } } }
                    } else ListPanel { files.value?.variants.orEmpty().forEachIndexed { i, v ->
                        if (i > 0) Line()
                        Row2(v.label, listOfNotNull(bytes(v.bytes), "받음".takeIf { v.installed }).joinToString(", "), Ico.File) { onPick(r, v); onDismiss() }
                    } }
                }
            }
        }
    }
}

/** 모델의 계열과 함께 쓸 부품. [parts] 에는 기본값과 다른 것만 담는다. */
@Composable
fun MediaSetup(f: ModelFiles, parts: JsonObject, onFamily: (String) -> Unit, onParts: (JsonObject) -> Unit) {
    if (f.families.isNotEmpty()) Choice("계열", f.families.map { it.id to "${it.name} (${it.summary})" }, f.family, onFamily)
    if (f.parts.isEmpty()) return
    var picking by remember { mutableStateOf<MediaPart?>(null) }; var menu by remember { mutableStateOf<String?>(null) }
    Label("함께 쓰는 파일")
    ListPanel { f.parts.forEachIndexed { i, p ->
        if (i > 0) Line()
        val own = parts[p.role]
        val now = when (own) { null -> "${p.path.substringAfterLast('/')}, ${bytes(p.bytes)}"; is JsonObject -> "${own.str("path").orEmpty().substringAfterLast('/')}, 바꿈"; else -> "모델에 든 것" }
        Box {
            Row2(p.label, now, Ico.File) { menu = p.role }
            Menu(menu == p.role, { menu = null }) {
                DropdownMenuItem({ Text("다른 파일 고르기") }, { menu = null; picking = p })
                if (p.optional && own !is JsonNull) DropdownMenuItem({ Text("모델에 든 것 쓰기") }, { menu = null; onParts(JsonObject(parts + (p.role to JsonNull))) })
                if (own != null) DropdownMenuItem({ Text("기본값으로") }, { menu = null; onParts(JsonObject(parts - p.role)) })
            }
        }
    } }
    picking?.let { p -> HubFilePicker(p.label, "part", p.id.substringAfterLast('/'), { picking = null }) { repo, v ->
        onParts(JsonObject(parts + (p.role to buildJsonObject { put("id", repo); put("path", v.id) })))
    } }
}

/** 프로파일에 더할 LoRA 와 강도. 값은 [{"id", "strength"}] */
@Composable
fun LoraField(value: JsonArray, error: String?, onChange: (JsonArray) -> Unit) {
    val session = LocalProfile.current.session; val conn by session.conn.collectAsStateWithLifecycle(); val online = conn is ConnState.Online
    val jobs by session.jobs.collectAsStateWithLifecycle(); val act = rememberAction(); val now by rememberUpdatedState(value)
    val all = rememberLoaded(online, jobs.count { it.active && it.kind == "lora" }) { session.requireApi().loras() }
    var find by remember { mutableStateOf(false) }; var drop by remember { mutableStateOf<LoraFile?>(null) }
    fun id(x: JsonElement) = (x as? JsonObject)?.str("id")
    fun set(k: String, s: JsonElement?) = onChange(JsonArray(
        if (s == null) now.filter { id(it) != k } else if (now.any { id(it) == k }) now.map { if (id(it) == k) (it as JsonObject).with("strength", s) else it } else now + buildJsonObject { put("id", k); put("strength", s) }))
    Label("LoRA")
    error?.let { Hint(it, color = Tok.color.error) }; ErrorNotice(act)
    jobs.filter { it.kind == "lora" && it.state != "done" }.forEach { j -> Hint("${j.title}: ${j.error ?: j.step}"); if (j.state == "running") Progress(if (j.total > 0) j.done.toFloat() / j.total else null) }
    all.value.orEmpty().forEach { l -> key(l.id) {
        val on = now.firstOrNull { id(it) == l.id } as? JsonObject
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { CheckRow(l.name, on != null, { set(l.id, if (it) JsonPrimitive(0.8) else null) }, listOfNotNull(l.family, l.trigger.ifEmpty { null }?.let { "호출어 $it" }, bytes(l.bytes)).joinToString(", ")) }
            IconBtn({ drop = l }, enabled = online && !act.busy) { Icon(Ico.Delete, "${l.name} 파일 삭제") }
        }
        if (on != null) {
            var text by remember { mutableStateOf((on["strength"] as? JsonPrimitive)?.content.orEmpty()) }
            Field("강도 (-2 ~ 2)", text, { text = it.trim(); set(l.id, text.toDoubleOrNull()?.takeIf { n -> n.isFinite() }?.let { n -> JsonPrimitive(n) } ?: JsonPrimitive(text)) }, decimal = true,
                error = "-2 에서 2 사이의 숫자".takeIf { text.toDoubleOrNull()?.let { n -> n in -2.0..2.0 } != true })
        }
    } }
    SoftButton("LoRA 받기", { find = true }, Modifier.fillMaxWidth(), Ico.Add, enabled = online)
    if (find) HubFilePicker("LoRA 받기", "lora", "", { find = false }) { repo, v -> act.run { session.mergeJob(session.requireApi().installLora(repo, v.id)) } }
    drop?.let { l -> Confirm("LoRA 파일을 지울까요?", "${l.name}. 모든 프로파일에서 빠짐", "삭제", { act.run { session.requireApi().removeLora(l.id); set(l.id, null); session.refreshConfig(); all.reload() } }, { drop = null }, danger = true) }
}

/** 이미지·영상 프로파일을 작게 한 번 실행해 결과를 확인한다. */
@Composable
fun TrialPanel(id: String, changed: Boolean) {
    val session = LocalProfile.current.session; val conn by session.conn.collectAsStateWithLifecycle(); val online = conn is ConnState.Online
    val jobs by session.jobs.collectAsStateWithLifecycle(); val act = rememberAction()
    val j = jobs.filter { it.kind == "trial" && it.params.str("id") == id }.maxByOrNull { it.createdAt }
    Panel {
        if (changed) Hint("적용 안 된 변경 있음")
        Row(horizontalArrangement = Arrangement.spacedBy(Tok.space.md)) {
            SoftButton("시험 실행", { act.run { session.mergeJob(session.requireApi().trial(id)) } }, enabled = online && j?.active != true, busy = act.busy || j?.active == true)
            if (j?.active == true) TextBtn({ act.run { session.requireApi().cancelJob(j.id); session.refreshJobs() } }, enabled = online) { Text("취소") }
        }
        ErrorNotice(act)
        if (j == null) return@Panel
        if (j.active) { Hint(j.step); if (j.state == "running") Progress(if (j.total > 0) j.done.toFloat() / j.total else null) }
        j.error?.let { Notice(it, error = true) }
        j.result?.let { r ->
            Hint("성공, ${duration(r.int("elapsed_ms")?.toLong() ?: 0)}")
            r.str("image")?.let { RemoteImage(it, "시험 결과") }
            if (r.str("kind") == "video") r.str("path")?.let { VideoRow(it) }
        }
    }
}
