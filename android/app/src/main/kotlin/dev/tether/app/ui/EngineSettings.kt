package dev.tether.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tether.core.forms.AdapterForm
import dev.tether.core.forms.FieldValue
import dev.tether.core.model.*
import dev.tether.core.sync.ConnState
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject

fun stateLabel(s: String?) = when (s) { "stopped" -> "꺼짐"; "starting" -> "시작하는 중"; "ready" -> "준비됨"; "stopping" -> "끄는 중"; "failed" -> "실패"; null, "unknown" -> "확인 안 됨"; else -> s }

@Composable
fun rememberStatuses(): Loaded<List<BackendStatus>> {
    val active = LocalProfile.current; val conn by active.session.conn.collectAsStateWithLifecycle()
    val s = rememberLoaded(conn is ConnState.Online) { active.session.requireApi().backendStatus() }
    LaunchedEffect(s) { while (true) { delay(if (s.value.orEmpty().any { it.state == "starting" || it.state == "stopping" }) 1_000 else 5_000); if (conn is ConnState.Online) s.reload() } }
    return s
}

@Composable
fun EditBackendScreen(id: String) {
    val active = LocalProfile.current; val doc = currentDoc(active); val session = active.session
    val adapters by session.adapters.collectAsStateWithLifecycle(); val conn by session.conn.collectAsStateWithLifecycle()
    val b = doc?.let { ConfigDoc.backend(it, id) }
    if (b == null) { Page("엔진 설정") { Hint("삭제된 모델입니다.") }; return }
    val index = doc.objects("backends").indexOf(b)
    val adapter = adapters.firstOrNull { it.id == b.str("adapter") }
    val issues = rememberLoaded(doc, conn is ConnState.Online) { delay(600); if (conn is ConnState.Online) session.requireApi().validate(doc).issues else emptyList() }
    fun put(next: JsonObject) = active.draft.edit { ConfigDoc.putBackend(it, id, next) }

    Page("엔진 설정", bottom = { DraftBar() }) {
        Text("${b.str("name") ?: id}, ${adapter?.name ?: b.str("adapter").orEmpty()}", style = MaterialTheme.typography.titleMedium)
        if (adapter == null) Notice("서버가 이 엔진의 설정을 설명하지 않아 고칠 수 없습니다.")
        else AdapterFields(adapter, b.obj("settings"), "/backends/$index/settings", issues.value.orEmpty()) { put(b.with("settings", it)) }
        val rest = AdapterForm.issuesAt(issues.value.orEmpty(), "/backends/$index").filter { i -> adapter?.fields.orEmpty().none { i.path.startsWith("/backends/$index/settings/${it.key}") } }
        IssueList(rest, doc)
    }
}

/** 서버가 알려 준 필드 설명으로 그리는 양식. 어댑터별 분기는 없다. */
@Composable
fun AdapterFields(adapter: Adapter, settings: JsonObject, pointer: String, issues: List<Issue>, onChange: (JsonObject) -> Unit) {
    AdapterForm.groups(adapter).forEach { (group, fields) ->
        if (group.isNotBlank()) Label(group)
        fields.forEach { f -> AdapterFieldView(f, settings, AdapterForm.check(f, settings) ?: AdapterForm.issuesAt(issues, "$pointer/${f.key}").firstOrNull()?.message, onChange) }
    }
}

@Composable
private fun AdapterFieldView(f: AdapterField, settings: JsonObject, error: String?, onChange: (JsonObject) -> Unit) {
    val v = AdapterForm.read(f, settings)
    val label = (f.label.ifBlank { f.key }) + if (f.required) " *" else ""
    val help = listOfNotNull(f.help?.ifBlank { null }, "재시작 필요".takeIf { f.apply == "restart" }).joinToString(", ").ifEmpty { null }
    fun set(x: FieldValue) = onChange(AdapterForm.write(f, x, settings))
    when (v) {
        is FieldValue.Bool -> Column { Toggle(label, v.value, { set(FieldValue.Bool(it)) }, help); error?.let { Hint(it, color = MaterialTheme.colorScheme.error) } }
        is FieldValue.Items -> {
            var text by remember(f.key) { mutableStateOf(v.items.joinToString("\n")) }
            Field(label, text, { text = it; set(FieldValue.Items(it.split('\n').filter(String::isNotEmpty))) }, lines = 2, maxLines = 10, code = true, help = listOfNotNull(help, "한 줄에 하나씩").joinToString(", "), error = error)
        }
        is FieldValue.Pairs -> {
            var text by remember(f.key) { mutableStateOf(v.pairs.joinToString("\n") { "${it.first}=${it.second}" }) }
            Field(label, text, { text = it; set(FieldValue.Pairs(it.split('\n').filter(String::isNotBlank).map { l -> l.substringBefore('=').trim() to l.substringAfter('=', "") })) }, lines = 2, maxLines = 10, code = true, help = listOfNotNull(help, "한 줄에 이름=값").joinToString(", "), error = error)
        }
        is FieldValue.Text -> when (f.type) {
            "enum" -> Choice(label, f.options.orEmpty().map { AdapterForm.optionText(it.value) to it.label.ifBlank { AdapterForm.optionText(it.value) } }, v.text, { set(FieldValue.Text(it)) }, help, error)
            "fixed" -> Pair2(f.label.ifBlank { f.key }, v.text)
            "path" -> {
                var browse by remember { mutableStateOf(false) }
                Field(label, v.text, { set(FieldValue.Text(it)) }, help = help, error = error, code = true, trailing = { IconButton({ browse = true }) { Icon(Ico.Folder, "서버에서 고르기") } })
                if (browse) PathPicker(v.text.ifBlank { null }, dirs = false, { browse = false }) { set(FieldValue.Text(it)) }
            }
            else -> {
                // 숫자는 입력하는 중간 상태("-", "1.")를 지우지 않도록 글자를 따로 들고 있는다.
                var text by remember(f.key) { mutableStateOf(v.text) }
                LaunchedEffect(v.text) { if (AdapterForm.write(f, FieldValue.Text(text), settings)[f.key] != settings[f.key]) text = v.text }
                Field(label, text, { text = it; set(FieldValue.Text(it)) }, help = help, error = error, code = f.type == "string", number = f.type == "int" && (f.min ?: -1.0) >= 0, decimal = f.type == "float")
            }
        }
    }
}
