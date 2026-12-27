package dev.tether.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tether.core.forms.AdapterForm
import dev.tether.core.model.*
import dev.tether.core.sync.ConnState
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*

@Composable
fun CatalogScreen() {
    val nav = LocalNav.current; val active = LocalProfile.current; val doc = currentDoc(active); val conn by active.session.conn.collectAsStateWithLifecycle()
    var scan by remember { mutableStateOf(false) }; var codex by remember { mutableStateOf(false) }
    val list = doc?.let(ConfigDoc::catalog).orEmpty(); val ids = list.mapNotNull { it.str("id") }
    Page("모델 카탈로그", bottom = { DraftBar() }) {
        ConnBanner(active)
        Hint("대화에서 고를 수 있는 모델입니다.")
        if (list.isNotEmpty()) ListPanel { list.forEachIndexed { i, e ->
            if (i > 0) Line()
            val id = e.str("id")!!
            Row2(e.str("name") ?: id, listOfNotNull(e.str("backend_id"), "effort ${ConfigDoc.efforts(e).size}개", "기본".takeIf { doc?.str("default_catalog_id") == id }, "숨김".takeIf { e.bool("hidden") == true }).joinToString(", "), trailing = {
                Row {
                    IconButton({ active.draft.edit { ConfigDoc.reorder(it, ids.toMutableList().apply { add(i - 1, removeAt(i)) }) } }, enabled = i > 0) { Icon(Ico.Up, "위로") }
                    IconButton({ active.draft.edit { ConfigDoc.reorder(it, ids.toMutableList().apply { add(i + 1, removeAt(i)) }) } }, enabled = i < list.size - 1) { Icon(Ico.Down, "아래로") }
                }
            }) { nav.go(Screen.EditEntry(id)) }
        } }
        val backend = doc?.let(ConfigDoc::backends)?.firstOrNull()?.str("id")
        SoftButton("모델 추가", {
            val id = ConfigDoc.uniqueId("model", ids)
            active.draft.edit { ConfigDoc.putEntry(it, null, ConfigDoc.newEntry(id, "새 모델", backend!!, "", list.size)) }; nav.go(Screen.EditEntry(id))
        }, Modifier.fillMaxWidth(), Ico.Add, enabled = backend != null)
        SoftButton("서버에서 모델 파일 찾기", { scan = true }, Modifier.fillMaxWidth(), Ico.Search, enabled = conn is ConnState.Online && doc != null)
        SoftButton("Codex 모델 목록 가져오기", { codex = true }, Modifier.fillMaxWidth(), Ico.Download, enabled = conn is ConnState.Online && backend != null)
    }
    if (scan) ScanDialog(doc!!) { scan = false }
    if (codex) CodexDialog(doc!!) { codex = false }
}

@Composable
private fun FullDialog(title: String, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) = Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false)) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.systemBarsPadding().imePadding()) {
            Row(Modifier.padding(4.dp), verticalAlignment = Alignment.CenterVertically) { IconButton(onDismiss) { Icon(Ico.Close, "닫기") }; Text(title, style = MaterialTheme.typography.titleMedium) }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), Arrangement.spacedBy(12.dp), content = content)
        }
    }
}

@Composable
private fun ScanDialog(doc: JsonObject, onDismiss: () -> Unit) {
    val active = LocalProfile.current; val nav = LocalNav.current; val act = rememberAction(); val context = ctx()
    val adapters by active.session.adapters.collectAsStateWithLifecycle()
    var path by remember { mutableStateOf("") }; var browse by remember { mutableStateOf(false) }
    var found by remember { mutableStateOf<Scan?>(null) }; var chosen by remember { mutableStateOf<ScanItem?>(null) }
    FullDialog("모델 파일 찾기", onDismiss) {
        Field("찾을 폴더", path, { path = it }, code = true, placeholder = "/home/…/models", trailing = { IconButton({ browse = true }) { Icon(Ico.Folder, "폴더 고르기") } })
        BigButton("찾기", { act.run { found = active.session.requireApi().scan(path.trim()) } }, enabled = path.isNotBlank(), busy = act.busy)
        ErrorNotice(act)
        found?.let { s ->
            val l = s.items
            if (l.isEmpty()) Hint("모델 파일(gguf, safetensors, hgn)을 찾지 못했습니다.")
            else ListPanel { l.forEachIndexed { i, m -> if (i > 0) Line(); Row2(m.name.ifBlank { m.path.substringAfterLast('/') }, "${m.format}, ${bytes(m.size)}\n${m.path}", Ico.File) { chosen = m } } }
            if (s.truncated) Hint("너무 많아 일부만 찾았습니다. 더 좁은 폴더를 고르세요.")
        }
    }
    if (browse) PathPicker(path.ifBlank { null }, dirs = true, { browse = false }) { path = it }
    chosen?.let { m ->
        // 파일 경로를 받는 필드가 있는 관리형 방식이면 백엔드까지 한 번에 초안으로 만든다.
        val usable = adapters.filter { a -> a.managed && a.fields.any { it.type == "path" && it.key == "model_path" } }
        AlertDialog({ chosen = null }, title = { Text(m.name.ifBlank { m.path.substringAfterLast('/') }) }, confirmButton = {}, dismissButton = { TextButton({ chosen = null }) { Text("취소") } }, text = {
            Column {
                Hint("초안만 만듭니다. 이어서 설정을 확인하고 적용하세요.")
                usable.forEach { a -> Row2("${a.name} 백엔드로 추가", a.description) {
                    val base = m.name.ifBlank { m.path.substringAfterLast('/') }.substringBeforeLast('.')
                    val bid = ConfigDoc.uniqueId(base, ConfigDoc.backends(doc).mapNotNull { it.str("id") }); val cid = ConfigDoc.uniqueId(base, ConfigDoc.catalog(doc).mapNotNull { it.str("id") })
                    active.draft.edit { d ->
                        val s = AdapterForm.defaults(a).with("model_path", JsonPrimitive(m.path))
                        ConfigDoc.putEntry(ConfigDoc.putBackend(d, null, buildJsonObject { put("id", bid); put("name", base); put("adapter", a.id); put("settings", s) }), null, ConfigDoc.newEntry(cid, base, bid, base, ConfigDoc.catalog(d).size))
                    }
                    chosen = null; onDismiss(); nav.go(Screen.EditBackend(bid))
                } }
                Row2("경로만 복사", null) { copyText(context, m.path); chosen = null }
            }
        })
    }
}

@Composable
private fun CodexDialog(doc: JsonObject, onDismiss: () -> Unit) {
    val active = LocalProfile.current; val act = rememberAction()
    val backends = ConfigDoc.backends(doc)
    var path by remember { mutableStateOf("") }; var backend by remember { mutableStateOf(backends.first().str("id")!!) }; var browse by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<ImportResult?>(null) }; var picked by remember { mutableStateOf<Set<Int>>(emptySet()) }
    FullDialog("Codex 모델 목록 가져오기", onDismiss) {
        Hint("Codex 의 모델 카탈로그 JSON 파일을 읽어 초안으로 바꿉니다. 원본 파일은 바꾸지 않습니다.")
        Field("파일", path, { path = it }, code = true, trailing = { IconButton({ browse = true }) { Icon(Ico.Folder, "파일 고르기") } })
        Choice("연결할 백엔드", backends.map { it.str("id")!! to (it.str("name") ?: it.str("id")!!) }, backend, { backend = it })
        BigButton("읽기", { act.run { result = active.session.requireApi().importCodex(path.trim(), backend).also { picked = it.entries.indices.toSet() } } }, enabled = path.isNotBlank(), busy = act.busy)
        ErrorNotice(act)
        result?.let { r ->
            IssueList(r.issues, null)
            if (r.entries.isEmpty()) Hint("가져올 모델이 없습니다.")
            else {
                ListPanel { r.entries.forEachIndexed { i, e -> if (i > 0) Line(); Row2(e.str("name") ?: e.str("id").orEmpty(), "effort ${ConfigDoc.efforts(e).size}개, " + ConfigDoc.efforts(e).joinToString { "${it.str("label") ?: it.str("id")} ${tokens(it.int("context_limit"))}" }, trailing = { Checkbox(i in picked, null) }) { picked = if (i in picked) picked - i else picked + i } } }
                BigButton("${picked.size}개를 초안에 추가", {
                    active.draft.edit { d ->
                        picked.sorted().fold(d) { acc, i ->
                            val e = r.entries[i]; val ids = ConfigDoc.catalog(acc).mapNotNull { it.str("id") }
                            ConfigDoc.putEntry(acc, null, e.with("id", JsonPrimitive(ConfigDoc.uniqueId(e.str("id") ?: "model", ids))).with("order", JsonPrimitive(ids.size)))
                        }
                    }
                    onDismiss()
                }, enabled = picked.isNotEmpty())
            }
        }
    }
    if (browse) PathPicker(path.ifBlank { null }, dirs = false, { browse = false }) { path = it }
}

@Composable
private fun NumberField(label: String, value: JsonElement?, modifier: Modifier = Modifier, decimal: Boolean = false, help: String? = null, error: String? = null, onChange: (JsonElement) -> Unit) {
    var text by remember { mutableStateOf((value as? JsonPrimitive)?.contentOrNull.orEmpty()) }
    fun parse(t: String): JsonElement = when { t.isBlank() -> JsonNull; decimal -> t.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { JsonPrimitive(it) } ?: JsonPrimitive(t); else -> t.toLongOrNull()?.let { JsonPrimitive(it) } ?: JsonPrimitive(t) }
    Field(label, text, { text = it.trim(); onChange(parse(text)) }, modifier, number = !decimal, decimal = decimal, help = help, error = error)
}

@Composable
fun EditEntryScreen(id: String) {
    val nav = LocalNav.current; val active = LocalProfile.current; val session = active.session; val doc = currentDoc(active); val conn by session.conn.collectAsStateWithLifecycle()
    var current by remember { mutableStateOf(id) }; var newId by remember { mutableStateOf(id) }; var remove by remember { mutableStateOf(false) }
    val e = doc?.let { ConfigDoc.entry(it, current) }
    if (e == null) { Page("모델 편집") { Hint("삭제된 모델입니다.") }; return }
    val index = doc.objects("catalog").indexOf(e)
    val check = rememberLoaded(doc, conn is ConnState.Online) { delay(600); if (conn is ConnState.Online) session.requireApi().validate(doc).issues else emptyList() }
    val issues = AdapterForm.issuesAt(check.value.orEmpty(), "/catalog/$index")
    fun err(p: String) = issues.firstOrNull { it.isError && it.path == "/catalog/$index/$p" }?.message
    fun put(next: JsonObject) = active.draft.edit { ConfigDoc.putEntry(it, current, next) }
    fun set(k: String, v: JsonElement) = put(e.with(k, v))
    val efforts = ConfigDoc.efforts(e)

    Page("모델 편집", bottom = { DraftBar() }, actions = { IconButton({ remove = true }) { Icon(Ico.Delete, "삭제") } }) {
        Field("이름", e.str("name").orEmpty(), { set("name", JsonPrimitive(it)) }, error = err("name"))
        Field("ID", newId, { v -> newId = v; if (v.isNotBlank() && ConfigDoc.entry(doc, v) == null) { put(e.with("id", JsonPrimitive(v))); current = v } }, code = true,
            error = if (newId != current) "이미 쓰거나 비어 있는 ID 입니다." else err("id"))
        Field("설명", e.str("description").orEmpty(), { set("description", JsonPrimitive(it)) })
        Choice("백엔드", ConfigDoc.backends(doc).map { it.str("id")!! to (it.str("name") ?: it.str("id")!!) }, e.str("backend_id"), { set("backend_id", JsonPrimitive(it)) }, error = err("backend_id"))
        Field("모델 이름", e.str("model").orEmpty(), { set("model", JsonPrimitive(it)) }, code = true, help = "백엔드에 요청할 때 보내는 이름", error = err("model"))
        ListPanel { Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
            Toggle("기본 모델", doc.str("default_catalog_id") == current, { if (it) active.draft.edit { d -> ConfigDoc.setDefault(d, current) } })
            Toggle("목록에서 숨기기", e.bool("hidden") == true, { set("hidden", JsonPrimitive(it)) })
            val cap = e.obj("capabilities")
            listOf("tools" to "도구 사용", "images" to "그림 입력", "reasoning" to "생각 과정").forEach { (k, l) -> Toggle(l, cap.bool(k) == true, { v -> set("capabilities", cap.with(k, JsonPrimitive(v))) }) }
        } }

        Label("Effort 별 설정")
        Hint("같은 모델을 어떤 강도로 쓸지 정합니다. 컨텍스트 한도는 요청에 쓰는 상한이며 메모리를 미리 잡지 않습니다.")
        efforts.forEachIndexed { i, f -> key(current, i, efforts.size) {
            Panel {
                fun upd(v: JsonObject?) {
                    val l = efforts.toMutableList(); if (v == null) l.removeAt(i) else l[i] = v
                    var n = e.with("efforts", JsonArray(l))
                    if (e.str("default_effort") == f.str("id")) n = n.with("default_effort", (v ?: l.firstOrNull())?.get("id") ?: JsonNull)
                    put(n)
                }
                fun ferr(k: String) = err("efforts/$i/$k")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(e.str("default_effort") == f.str("id"), { set("default_effort", f["id"]!!) }); Text(if (e.str("default_effort") == f.str("id")) "기본 effort" else "기본으로 쓰기", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    IconButton({ upd(null) }, enabled = efforts.size > 1) { Icon(Ico.Delete, "effort 삭제") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Field("표시 이름", f.str("label").orEmpty(), { upd(f.with("label", JsonPrimitive(it))) }, Modifier.weight(1f)); Field("ID", f.str("id").orEmpty(), { upd(f.with("id", JsonPrimitive(it))) }, Modifier.weight(1f), code = true, error = ferr("id"))
                }
                NumberField("컨텍스트 한도 (토큰)", f["context_limit"], error = ferr("context_limit")) { upd(f.with("context_limit", it)) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumberField("최대 출력", f["max_output_tokens"], Modifier.weight(1f), error = ferr("max_output_tokens")) { upd(f.with("max_output_tokens", it)) }
                    NumberField("요약 시작", f["compact_at"], Modifier.weight(1f), error = ferr("compact_at")) { upd(f.with("compact_at", it)) }
                }
                ParamsField(f["params"] as? JsonObject ?: JsonObject(emptyMap()), ferr("params")) { upd(f.with("params", it)) }
            }
        } }
        SoftButton("Effort 추가", {
            val nid = ConfigDoc.uniqueId("effort", efforts.mapNotNull { it.str("id") })
            val base = efforts.lastOrNull() ?: ConfigDoc.newEffort(nid, nid)
            set("efforts", JsonArray(efforts + base.with("id", JsonPrimitive(nid)).with("label", JsonPrimitive("새 effort"))))
        }, Modifier.fillMaxWidth(), Ico.Add)

        Label("샘플링")
        val s = e.obj("sampling")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            NumberField("temperature", s["temperature"], Modifier.weight(1f), decimal = true, help = "비우면 기본값", error = err("sampling/temperature")) { set("sampling", s.with("temperature", it)) }
            NumberField("top_p", s["top_p"], Modifier.weight(1f), decimal = true, help = "비우면 기본값", error = err("sampling/top_p")) { set("sampling", s.with("top_p", it)) }
        }
        Field("모델 지침", e.str("instructions").orEmpty(), { set("instructions", JsonPrimitive(it)) }, lines = 3, maxLines = 10, help = "이 모델을 쓰는 모든 대화에 함께 전달합니다.")
        IssueList(issues, doc)
    }
    if (remove) Confirm("모델을 카탈로그에서 뺄까요?", "모델 파일은 지우지 않습니다. 검토 후 적용하기 전까지는 서버에 반영되지 않습니다.", "삭제", { active.draft.edit { ConfigDoc.removeEntry(it, current) }; nav.popTo { it is Screen.Catalog } }, { remove = false }, danger = true)
}

/** 백엔드로 그대로 넘기는 추가 요청 값(JSON). */
@Composable
private fun ParamsField(value: JsonObject, error: String?, onChange: (JsonObject) -> Unit) {
    var text by remember { mutableStateOf(if (value.isEmpty()) "" else value.toString()) }; var bad by remember { mutableStateOf(false) }
    Field("추가 요청 값 (JSON)", text, { t ->
        text = t
        val o = if (t.isBlank()) JsonObject(emptyMap()) else runCatching { Json.parseToJsonElement(t) as? JsonObject }.getOrNull()
        bad = o == null; if (o != null) onChange(o)
    }, code = true, maxLines = 6, placeholder = "{\"reasoning_effort\":\"high\"}", error = if (bad) "JSON 객체 형식이 아닙니다. 고칠 때까지 저장되지 않습니다." else error)
}
