package dev.tether.app.ui

import dev.tether.design.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tether.core.forms.AdapterForm
import dev.tether.core.forms.FieldValue
import dev.tether.core.model.*
import dev.tether.core.rpc.RpcException
import dev.tether.core.sync.ConnState
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*

fun stateLabel(s: String?) = when (s) { "stopped" -> "꺼짐"; "starting" -> "시작하는 중"; "ready" -> "준비됨"; "stopping" -> "끄는 중"; "failed" -> "실패"; null, "unknown" -> "확인 안 됨"; else -> s }

@Composable
fun rememberStatuses(): Loaded<List<ProfileStatus>> {
    val active = LocalProfile.current; val conn by active.session.conn.collectAsStateWithLifecycle()
    val s = rememberLoaded(conn is ConnState.Online) { active.session.requireApi().profileStatus() }
    LaunchedEffect(s) { while (true) { delay(if (s.value.orEmpty().any { it.state == "starting" || it.state == "stopping" }) 1_000 else 5_000); if (conn is ConnState.Online) s.reload() } }
    return s
}

private val MAIN_GROUPS = listOf("연산", "컨텍스트", "생성")
fun deviceLabel(d: String?) = when (d) { "auto" -> "자동"; "gpu" -> "GPU"; "cpu" -> "CPU"; "npu" -> "NPU"; null, "" -> null; else -> d }
/** 목록에 쓰는 한 줄 요약. */
fun profileLine(doc: JsonObject, p: JsonObject): String {
    val s = ConfigDoc.settings(doc, p)
    return listOfNotNull(deviceLabel(s.str("device")), s.int("context_per_slot")?.let { "컨텍스트 ${tokens(it)}" }, ConfigDoc.thinking(doc, p).takeIf { it.size > 1 }?.joinToString("/") { it.str("label") ?: it.str("id")!! }).joinToString(", ")
}

/** 모든 프로파일의 순서와 기본값. */
@Composable
fun ProfileListScreen() {
    val nav = LocalNav.current; val active = LocalProfile.current; val doc = currentDoc(active)
    val list = doc?.let(ConfigDoc::profiles).orEmpty(); val ids = list.mapNotNull { it.str("id") }
    Page("프로파일", bottom = { DraftBar() }) {
        ConnBanner(active)
        if (list.isNotEmpty()) ListPanel { list.forEachIndexed { i, p ->
            if (i > 0) Line()
            Row2(p.str("name") ?: ids[i], listOfNotNull(ConfigDoc.modelOf(doc!!, p)?.str("name"), "기본".takeIf { doc.str("default_profile_id") == ids[i] }, "숨김".takeIf { p.bool("hidden") == true }).joinToString(", "), trailing = {
                Row {
                    IconBtn({ active.draft.edit { ConfigDoc.reorder(it, ids.toMutableList().apply { add(i - 1, removeAt(i)) }) } }, enabled = i > 0) { Icon(Ico.Up, "위로") }
                    IconBtn({ active.draft.edit { ConfigDoc.reorder(it, ids.toMutableList().apply { add(i + 1, removeAt(i)) }) } }, enabled = i < list.size - 1) { Icon(Ico.Down, "아래로") }
                }
            }) { nav.go(Screen.Profile(ids[i])) }
        } }
    }
}

@Composable
private fun NumberField(label: String, value: JsonElement?, modifier: Modifier = Modifier, decimal: Boolean = false, help: String? = null, error: String? = null, onChange: (JsonElement) -> Unit) {
    var text by remember { mutableStateOf((value as? JsonPrimitive)?.contentOrNull.orEmpty()) }
    fun parse(t: String): JsonElement = when { t.isBlank() -> JsonNull; decimal -> t.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { JsonPrimitive(it) } ?: JsonPrimitive(t); else -> t.toLongOrNull()?.let { JsonPrimitive(it) } ?: JsonPrimitive(t) }
    Field(label, text, { text = it.trim(); onChange(parse(text)) }, modifier, number = !decimal, decimal = decimal, help = help, error = error)
}

/** 프로파일 하나: 별명, 연산 장치, 컨텍스트, 자동 압축, 허용 thinking. */
@Composable
fun ProfileScreen(id: String) {
    val nav = LocalNav.current; val active = LocalProfile.current; val session = active.session; val doc = currentDoc(active)
    val adapters by session.adapters.collectAsStateWithLifecycle(); val conn by session.conn.collectAsStateWithLifecycle(); val online = conn is ConnState.Online
    val draft by active.draft.state.collectAsStateWithLifecycle()
    val p = doc?.let { ConfigDoc.profile(it, id) }; val m = p?.let { ConfigDoc.modelOf(doc, it) }
    if (p == null || m == null) { Page("프로파일") { Hint("삭제된 프로파일") }; return }
    val adapter = adapters.firstOrNull { it.id == m.str("engine") }; val media = adapter?.media == true
    val at = "/profiles/${doc.objects("profiles").indexOf(p)}"; val under = "/models/${doc.objects("models").indexOf(m)}"
    val check = rememberLoaded(doc, online) { delay(600); if (online) session.requireApi().validate(doc) else null }
    val issues = check.value?.issues.orEmpty(); val mine = AdapterForm.issuesAt(issues, at)
    fun err(k: String) = mine.firstOrNull { it.isError && it.path == "$at/$k" }?.message
    fun set(k: String, v: JsonElement) = active.draft.edit { d -> ConfigDoc.profile(d, id)?.let { ConfigDoc.putProfile(d, it.with(k, v)) } ?: d }
    var remove by remember { mutableStateOf(false) }; var more by rememberSaveable { mutableStateOf(false) }

    Page(p.str("name")?.ifBlank { null } ?: "프로파일", bottom = { DraftBar() }, actions = { if (ConfigDoc.profilesOf(doc, m.str("id")!!).size > 1) IconBtn({ remove = true }) { Icon(Ico.Delete, "프로파일 삭제") } }) {
        ConnBanner(active)
        Hint("${m.str("name")}, ${adapter?.name ?: m.str("engine").orEmpty()}")
        if (!media) RunPanel(id, p, m) else adapter?.tasks.orEmpty().filter { m.str("model") in it.models }.takeIf { it.isNotEmpty() }?.let { t -> Pair2("하는 일", t.joinToString(", ") { it.label }) }
        val applied by session.config.collectAsStateWithLifecycle()
        if (media) { if (applied?.document?.let { ConfigDoc.profile(it, id) } == null) Hint("적용 후 사용 가능") else TrialPanel(id, draft != null) }
        Field("별명", p.str("name").orEmpty(), { set("name", JsonPrimitive(it)) }, error = err("name"))
        if (!media) Toggle("기본 프로파일", doc.str("default_profile_id") == id, { if (it) active.draft.edit { d -> ConfigDoc.setDefault(d, id) } })

        val own = p.obj("settings"); val merged = ConfigDoc.settings(doc, p)
        @Composable fun fields(a: Adapter, show: (AdapterField) -> Boolean) = a.fields.filter { it.type != "fixed" && (it.models.isEmpty() || m.str("model") in it.models) && show(it) }.groupBy { it.group.orEmpty() }.forEach { (g, list) ->
            if (g.isNotBlank()) Label(g)
            list.forEach { f -> key(f.key) { AdapterFieldView(f, own, merged,
                AdapterForm.check(f, merged) ?: (AdapterForm.issuesAt(issues, "$at/settings/${f.key}") + AdapterForm.issuesAt(issues, "$under/settings/${f.key}")).firstOrNull()?.message,
                m.int("max_context")?.takeIf { f.key == "context_per_slot" }?.let { "이 모델의 최대 ${tokens(it)}" }) { set("settings", it) } } }
        }
        if (adapter == null) Notice("이 백엔드는 설정을 바꿀 수 없음") else fields(adapter) { it.group in MAIN_GROUPS }
        if (!media) {
            Row(horizontalArrangement = Arrangement.spacedBy(Tok.space.md)) {
                NumberField("자동 압축 시점 (토큰)", p["compact_at"], Modifier.weight(1f), error = err("compact_at")) { set("compact_at", it) }
                NumberField("최대 출력 (토큰)", p["max_output_tokens"], Modifier.weight(1f), error = err("max_output_tokens")) { set("max_output_tokens", it) }
            }
            val levels = m.objects("thinking"); val allowed = p.strings("thinking")
            Label("허용 thinking")
            if (levels.size < 2) Hint("thinking 조절 미지원")
            else {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Tok.space.md)) { levels.forEach { l ->
                    val t = l.str("id")!!; val on = t in allowed
                    Pick(l.str("label") ?: t, on, {
                        val next = levels.mapNotNull { it.str("id") }.filter { if (it == t) !on else it in allowed }
                        active.draft.edit { d -> ConfigDoc.profile(d, id)?.let { q ->
                            val def = q.str("default_thinking")?.takeIf { it in next } ?: next.lastOrNull()
                            ConfigDoc.putProfile(d, q.with("thinking", JsonArray(next.map { JsonPrimitive(it) })).with("default_thinking", JsonPrimitive(def)))
                        } ?: d }
                    }, !on || allowed.size > 1, multiple = true)
                } }
                if (allowed.size > 1) Choice("기본 thinking", levels.filter { it.str("id") in allowed }.map { it.str("id")!! to (it.str("label") ?: it.str("id")!!) }, p.str("default_thinking"), { set("default_thinking", JsonPrimitive(it)) }, error = err("default_thinking"))
            }
            MediaPicks(id, p, doc, adapters.firstOrNull { it.tasks.isNotEmpty() })
            check.value?.plan?.memory?.firstOrNull { it.profileId == id }?.estimatedBytes?.let { Hint("예상 메모리 약 ${bytes(it)}") }
        }
        SoftButton(if (more) "고급 설정 접기" else "고급 설정", { more = !more }, Modifier.fillMaxWidth(), if (more) Ico.Up else Ico.Down)
        if (more) {
            if (!media) {
                Toggle("목록에서 숨기기", p.bool("hidden") == true, { set("hidden", JsonPrimitive(it)) })
                val s = p.obj("sampling")
                Row(horizontalArrangement = Arrangement.spacedBy(Tok.space.md)) {
                    NumberField("temperature", s["temperature"], Modifier.weight(1f), decimal = true, help = "비우면 기본값", error = err("sampling/temperature")) { set("sampling", s.with("temperature", it)) }
                    NumberField("top_p", s["top_p"], Modifier.weight(1f), decimal = true, help = "비우면 기본값", error = err("sampling/top_p")) { set("sampling", s.with("top_p", it)) }
                }
                Field("지침", p.str("instructions").orEmpty(), { set("instructions", JsonPrimitive(it)) }, lines = 3, maxLines = 10)
            }
            if (adapter != null) fields(adapter) { it.group !in MAIN_GROUPS }
        }
        val shown = setOf("name", "compact_at", "max_output_tokens", "default_thinking", "sampling/temperature", "sampling/top_p").map { "$at/$it" }
        IssueList(mine.filter { i -> i.path !in shown && adapter?.fields.orEmpty().none { i.path.startsWith("$at/settings/${it.key}") } || !i.isError && i.path in shown }, doc)
    }
    if (remove) Confirm("프로파일을 지울까요?", "모델은 유지. 적용해야 서버에 반영", "삭제", { nav.back(); active.draft.edit { ConfigDoc.removeProfile(it, id) } }, { remove = false }, danger = true)
}

/** 적용된 설정으로 켜고 끄고 시험한다. */
@Composable
private fun RunPanel(id: String, p: JsonObject, m: JsonObject) {
    val active = LocalProfile.current; val session = active.session; val conn by session.conn.collectAsStateWithLifecycle(); val online = conn is ConnState.Online
    val server by session.config.collectAsStateWithLifecycle(); val status = rememberStatuses(); val act = rememberAction(); val test = rememberAction()
    val st = status.value?.firstOrNull { it.id == id }; val applied = server?.document?.let { ConfigDoc.profile(it, id) }
    var result by remember { mutableStateOf<TestResult?>(null) }; var stopBusy by remember { mutableStateOf(false) }; var logs by remember { mutableStateOf(false) }
    fun stop(force: Boolean) = act.run { try { session.requireApi().stopProfile(id, force) } catch (e: RpcException.Remote) { if (e.kind == "busy") stopBusy = true else throw e }; status.reload() }
    if (applied == null) { Hint("적용 후 사용 가능"); return }
    Panel {
        val running = st?.state in listOf("ready", "starting")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stateLabel(st?.state), style = Tok.text.subhead)
                Hint(listOfNotNull(st?.since?.takeIf { it > 0 }?.let { ago(it) }, st?.activeTurns?.takeIf { it > 0 }?.let { "작업 ${it}개 진행 중" }).joinToString(", ").ifEmpty { "대화 시 자동 시작" })
            }
            if (running) SoftButton("중지", { stop(false) }, enabled = online && !act.busy)
            else SoftButton("시작", { act.run { session.requireApi().startProfile(id); status.reload() } }, enabled = online, busy = act.busy)
        }
        if (applied != p || ConfigDoc.model(server!!.document, m.str("id")) != m) Hint("적용 안 된 변경 있음")
        else if (server?.pendingRestart.orEmpty().contains(id)) Hint("재시작 필요")
        st?.error?.let { Notice(it, error = true) }; ErrorNotice(act)
        Row(horizontalArrangement = Arrangement.spacedBy(Tok.space.md)) {
            TextBtn({ test.run {
                result = null
                val api = session.requireApi(); api.startProfile(id); status.reload()
                // 큰 모델은 읽는 데 몇 분 걸린다
                while (true) { val s = api.profileStatus().firstOrNull { it.id == id }; if (s?.state != "starting") break; delay(1_000) }
                result = api.testProfile(id); status.reload()
            } }, enabled = online && !test.busy) { Text("응답 시험") }
            TextBtn({ logs = !logs }, enabled = online) { Text(if (logs) "로그 닫기" else "로그 보기") }
        }
        if (test.busy) Row(verticalAlignment = Alignment.CenterVertically) { Spinner(); Spacer(Modifier.width(Tok.space.md)); Hint(if (st?.state == "starting") "모델을 메모리에 올리는 중" else "시험하는 중") }
        ErrorNotice(test)
        result?.steps?.forEach { s ->
            Row { Icon(if (s.ok) Ico.Check else Ico.Close, if (s.ok) "성공" else "실패", Modifier.size(Tok.size.iconS), tint = if (s.ok) Tok.color.ink else Tok.color.error); Spacer(Modifier.width(Tok.space.md))
                Column(Modifier.weight(1f)) { Text(when (s.name) { "config" -> "설정 검사"; "connect" -> "연결"; "inference" -> "실제 응답"; else -> s.name }, style = Tok.text.note); s.detail?.ifBlank { null }?.let { Hint(it) } }; Hint(duration(s.elapsedMs)) }
        }
        if (logs) {
            val l = rememberLoaded(id) { session.requireApi().profileLogs(id) }
            l.error?.let { Notice(it, error = true) }
            l.value?.let { v -> if (v.isEmpty()) Hint("로그 없음") else SelectionContainer { CodeBox(v.takeLast(200).joinToString("\n") { it.take(1000) }, wrap = false) } }
            TextBtn({ l.reload() }) { Text("새로 고침") }
        }
    }
    if (stopBusy) Confirm("진행 중인 작업이 있습니다", "중지하면 작업이 실패합니다.", "강제 중지", { stop(true) }, { stopBusy = false }, danger = true)
}

/** 서버가 알려 준 설명으로 그리는 입력칸. 값은 [merged] 에서 읽고 바꾼 것만 [own] 에 쓴다. */
/** 대화에서 이미지·영상 작업마다 쓸 모델. */
@Composable
private fun MediaPicks(id: String, p: JsonObject, doc: JsonObject, a: Adapter?) {
    if (a == null) return
    val nav = LocalNav.current; val active = LocalProfile.current; val pins = p.obj("media")
    val (ready, none) = a.tasks.map { it to ConfigDoc.mediaProfiles(doc, it) }.partition { it.second.isNotEmpty() }
    Label("이미지·영상 모델")
    ready.forEach { (t, list) -> key(t.id) {
        val first = list.first().str("name").orEmpty()
        Choice(t.label, listOf("" to "자동 ($first)") + list.map { it.str("id")!! to (it.str("name") ?: it.str("id")!!) } + ("off" to "사용 안 함"), pins.str(t.id) ?: "", { to -> active.draft.edit { d -> ConfigDoc.pinMedia(d, id, t.id, to.ifEmpty { null }) } })
    } }
    if (none.isNotEmpty()) {
        Hint("모델 없음: ${none.joinToString(", ") { it.first.label }}")
        SoftButton("이미지·영상 모델 설치", { nav.go(Screen.Backend(a.id)) }, Modifier.fillMaxWidth(), Ico.Add)
    }
}

@Composable
private fun AdapterFieldView(f: AdapterField, own: JsonObject, merged: JsonObject, error: String?, note: String?, onChange: (JsonObject) -> Unit) {
    if (f.type == "loras") { LoraField(merged[f.key] as? JsonArray ?: JsonArray(emptyList()), error) { onChange(own.with(f.key, it)) }; return }
    val v = AdapterForm.read(f, merged)
    val label = (f.label.ifBlank { f.key }) + if (f.required) " *" else ""
    val help = listOfNotNull(f.help?.ifBlank { null }, note, "재시작 필요".takeIf { f.apply == "restart" }).joinToString(", ").ifEmpty { null }
    fun set(x: FieldValue) = onChange(AdapterForm.write(f, x, own))
    when (v) {
        is FieldValue.Bool -> Column { Toggle(label, v.value, { set(FieldValue.Bool(it)) }, help); error?.let { Hint(it, color = Tok.color.error) } }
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
                Field(label, v.text, { set(FieldValue.Text(it)) }, help = help, error = error, code = true, trailing = { IconBtn({ browse = true }) { Icon(Ico.Folder, "서버에서 고르기") } })
                if (browse) PathPicker(v.text.ifBlank { null }, dirs = false, { browse = false }) { set(FieldValue.Text(it)) }
            }
            else -> {
                // 숫자는 입력하는 중간 상태("-", "1.")를 지우지 않도록 글자를 따로 들고 있는다.
                var text by remember(f.key) { mutableStateOf(v.text) }
                LaunchedEffect(v.text) { if (AdapterForm.write(f, FieldValue.Text(text), merged)[f.key] != merged[f.key]) text = v.text }
                Field(label, text, { text = it; set(FieldValue.Text(it)) }, help = help, error = error, code = f.type == "string", number = f.type == "int" && (f.min ?: -1.0) >= 0, decimal = f.type == "float")
            }
        }
    }
}
