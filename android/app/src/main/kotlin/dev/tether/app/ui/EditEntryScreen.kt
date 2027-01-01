package dev.tether.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tether.core.forms.AdapterForm
import dev.tether.core.model.*
import dev.tether.core.sync.ConnState
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*

@Composable
private fun NumberField(label: String, value: JsonElement?, modifier: Modifier = Modifier, decimal: Boolean = false, help: String? = null, error: String? = null, onChange: (JsonElement) -> Unit) {
    var text by remember { mutableStateOf((value as? JsonPrimitive)?.contentOrNull.orEmpty()) }
    fun parse(t: String): JsonElement = when { t.isBlank() -> JsonNull; decimal -> t.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { JsonPrimitive(it) } ?: JsonPrimitive(t); else -> t.toLongOrNull()?.let { JsonPrimitive(it) } ?: JsonPrimitive(t) }
    Field(label, text, { text = it.trim(); onChange(parse(text)) }, modifier, number = !decimal, decimal = decimal, help = help, error = error)
}

@Composable
fun EditEntryScreen(id: String) {
    val nav = LocalNav.current; val active = LocalProfile.current; val session = active.session; val doc = currentDoc(active); val conn by session.conn.collectAsStateWithLifecycle()
    val current = id; var remove by remember { mutableStateOf(false) }
    val e = doc?.let { ConfigDoc.entry(it, current) }
    if (e == null) { Page("대화 설정") { Hint("삭제된 모델입니다.") }; return }
    val index = doc.objects("catalog").indexOf(e)
    val check = rememberLoaded(doc, conn is ConnState.Online) { delay(600); if (conn is ConnState.Online) session.requireApi().validate(doc).issues else emptyList() }
    val issues = AdapterForm.issuesAt(check.value.orEmpty(), "/catalog/$index")
    fun err(p: String) = issues.firstOrNull { it.isError && it.path == "/catalog/$index/$p" }?.message
    fun put(next: JsonObject) = active.draft.edit { ConfigDoc.putEntry(it, current, next) }
    fun set(k: String, v: JsonElement) = put(e.with(k, v))
    val efforts = ConfigDoc.efforts(e)

    // 한 모델에 설정이 하나뿐이면 지우는 대신 모델을 지우게 한다
    val alone = ConfigDoc.catalog(doc).count { it.str("backend_id") == e.str("backend_id") } < 2
    Page("대화 설정", bottom = { DraftBar() }, actions = { if (!alone) IconButton({ remove = true }) { Icon(Ico.Delete, "삭제") } }) {
        Field("이름", e.str("name").orEmpty(), { set("name", JsonPrimitive(it)) }, error = err("name"))
        Field("설명", e.str("description").orEmpty(), { set("description", JsonPrimitive(it)) })
        ListPanel { Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
            Toggle("기본 모델", doc.str("default_catalog_id") == current, { if (it) active.draft.edit { d -> ConfigDoc.setDefault(d, current) } })
            Toggle("목록에서 숨기기", e.bool("hidden") == true, { set("hidden", JsonPrimitive(it)) })
            val cap = e.obj("capabilities")
            listOf("tools" to "도구 사용", "reasoning" to "생각 과정").forEach { (k, l) -> Toggle(l, cap.bool(k) == true, { v -> set("capabilities", cap.with(k, JsonPrimitive(v))) }) }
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
    if (remove) Confirm("이 설정을 지울까요?", "모델과 다른 설정은 그대로 남습니다. 검토 후 적용하기 전까지는 서버에 반영되지 않습니다.", "삭제", { active.draft.edit { ConfigDoc.removeEntry(it, current) }; nav.popTo { it is Screen.Model } }, { remove = false }, danger = true)
}

/** 엔진으로 그대로 넘기는 추가 요청 값(JSON). */
@Composable
private fun ParamsField(value: JsonObject, error: String?, onChange: (JsonObject) -> Unit) {
    var text by remember { mutableStateOf(if (value.isEmpty()) "" else value.toString()) }; var bad by remember { mutableStateOf(false) }
    Field("추가 요청 값 (JSON)", text, { t ->
        text = t
        val o = if (t.isBlank()) JsonObject(emptyMap()) else runCatching { Json.parseToJsonElement(t) as? JsonObject }.getOrNull()
        bad = o == null; if (o != null) onChange(o)
    }, code = true, maxLines = 6, placeholder = "{\"reasoning_effort\":\"high\"}", error = if (bad) "JSON 객체 형식이 아닙니다. 고칠 때까지 저장되지 않습니다." else error)
}
