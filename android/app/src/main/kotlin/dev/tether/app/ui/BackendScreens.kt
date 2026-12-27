package dev.tether.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tether.core.forms.AdapterForm
import dev.tether.core.forms.FieldValue
import dev.tether.core.model.*
import dev.tether.core.rpc.RpcException
import dev.tether.core.sync.ConnState
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

fun stateLabel(s: String?) = when (s) { "stopped" -> "꺼짐"; "starting" -> "시작하는 중"; "ready" -> "준비됨"; "stopping" -> "끄는 중"; "failed" -> "실패"; null, "unknown" -> "확인 안 됨"; else -> s }

@Composable
private fun rememberStatuses(): Loaded<List<BackendStatus>> {
    val active = LocalProfile.current; val conn by active.session.conn.collectAsStateWithLifecycle()
    val s = rememberLoaded(conn is ConnState.Online) { active.session.requireApi().backendStatus() }
    LaunchedEffect(s) { while (true) { delay(if (s.value.orEmpty().any { it.state == "starting" || it.state == "stopping" }) 1_000 else 5_000); if (conn is ConnState.Online) s.reload() } }
    return s
}

@Composable
fun BackendsScreen() {
    val nav = LocalNav.current; val active = LocalProfile.current; val doc = currentDoc(active)
    val adapters by active.session.adapters.collectAsStateWithLifecycle(); val status = rememberStatuses()
    var add by remember { mutableStateOf(false) }
    Page("모델 백엔드", bottom = { DraftBar() }) {
        ConnBanner(active)
        Hint("모델을 실행하거나 연결하는 방법입니다. 모델이 꺼져 있어도 모두 고칠 수 있습니다.")
        val list = doc?.let(ConfigDoc::backends).orEmpty()
        if (list.isNotEmpty()) ListPanel { list.forEachIndexed { i, b ->
            if (i > 0) Line()
            val st = status.value?.firstOrNull { it.id == b.str("id") }
            Row2(b.str("name") ?: b.str("id").orEmpty(), (adapters.firstOrNull { it.id == b.str("adapter") }?.name ?: b.str("adapter").orEmpty()) + ", " + stateLabel(st?.state), Ico.Server) { nav.go(Screen.Backend(b.str("id")!!)) }
        } }
        SoftButton("백엔드 추가", { add = true }, Modifier.fillMaxWidth(), Ico.Add, enabled = adapters.isNotEmpty() && doc != null)
    }
    if (add) AlertDialog({ add = false }, title = { Text("어떤 방식인가요?") }, confirmButton = {}, dismissButton = { TextButton({ add = false }) { Text("취소") } }, text = {
        Column { adapters.forEach { a -> Row2(a.name.ifBlank { a.id }, a.description) {
            val id = ConfigDoc.uniqueId(a.id, ConfigDoc.backends(doc!!).mapNotNull { it.str("id") })
            active.draft.edit { ConfigDoc.putBackend(it, null, buildJsonObject { put("id", id); put("name", a.name.ifBlank { a.id }); put("adapter", a.id); put("settings", AdapterForm.defaults(a)) }) }
            add = false; nav.go(Screen.EditBackend(id))
        } } }
    })
}

@Composable
fun BackendScreen(id: String) {
    val nav = LocalNav.current; val active = LocalProfile.current; val session = active.session; val doc = currentDoc(active)
    val adapters by session.adapters.collectAsStateWithLifecycle(); val conn by session.conn.collectAsStateWithLifecycle(); val server by session.config.collectAsStateWithLifecycle()
    val status = rememberStatuses(); val act = rememberAction(); val test = rememberAction()
    val b = doc?.let { ConfigDoc.backend(it, id) }
    if (b == null) { Page("백엔드") { Hint("삭제된 백엔드입니다.") }; return }
    val adapter = adapters.firstOrNull { it.id == b.str("adapter") }; val st = status.value?.firstOrNull { it.id == id }
    val saved = server?.document?.let { ConfigDoc.backend(it, id) }
    val online = conn is ConnState.Online && saved != null
    val models = server?.document?.let(ConfigDoc::catalog).orEmpty().filter { it.str("backend_id") == id }
    var model by remember { mutableStateOf<String?>(null) }; var result by remember { mutableStateOf<TestResult?>(null) }; var stopBusy by remember { mutableStateOf(false) }
    var showLogs by remember { mutableStateOf(false) }
    fun stop(force: Boolean) = act.run { try { session.requireApi().backendStop(id, force) } catch (e: RpcException.Remote) { if (e.kind == "busy") stopBusy = true else throw e }; status.reload() }

    Page(b.str("name") ?: id, bottom = { DraftBar() }, actions = { IconButton({ nav.go(Screen.EditBackend(id)) }) { Icon(Ico.Edit, "편집") } }) {
        ConnBanner(active)
        if (saved == null) Notice("아직 적용하지 않은 백엔드입니다. 적용한 뒤에 시작하고 시험할 수 있습니다.")
        else if (saved != b) Notice("편집본이 아직 적용되지 않았습니다. 시작과 시험은 서버에 적용된 설정으로 합니다.")
        if (server?.pendingRestart.orEmpty().contains(id)) Notice("재시작해야 적용되는 변경이 있습니다.")
        Panel {
            Pair2("방식", adapter?.name ?: b.str("adapter").orEmpty()); Pair2("상태", stateLabel(st?.state) + (st?.since?.takeIf { it > 0 }?.let { " (${ago(it)})" } ?: ""))
            st?.pid?.let { Pair2("프로세스", "$it") }; if ((st?.activeTurns ?: 0) > 0) Pair2("진행 중", "작업 ${st!!.activeTurns}개")
            st?.error?.let { Notice(it, error = true) }
            if (adapter?.managed == true) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val running = st?.state in listOf("ready", "starting")
                SoftButton("시작", { act.run { session.requireApi().backendStart(id); status.reload() } }, Modifier.weight(1f), enabled = online && !running, busy = act.busy && !running)
                SoftButton("중지", { stop(false) }, Modifier.weight(1f), enabled = online && running && !act.busy)
            } else if (adapter != null) Hint("이 방식은 Tether 가 켜고 끄지 않습니다.")
            ErrorNotice(act)
        }
        Panel {
            Text("시험", style = MaterialTheme.typography.titleMedium)
            if (models.isNotEmpty()) Choice("모델", listOf("" to "지정 안 함") + models.map { it.str("id")!! to (it.str("name") ?: it.str("id")!!) }, model ?: "", { model = it.ifEmpty { null } })
            fun run(level: String) = test.run { result = null; result = session.requireApi().backendTest(id, model ?: models.firstOrNull()?.str("id").takeIf { level == "inference" }, level) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SoftButton("설정 검사", { run("config") }, enabled = online && !test.busy); SoftButton("연결 확인", { run("connect") }, enabled = online && !test.busy); SoftButton("실제 응답", { run("inference") }, enabled = online && !test.busy)
            }
            Hint("설정 검사는 모델이 꺼져 있어도 할 수 있습니다.")
            if (test.busy) Row(verticalAlignment = Alignment.CenterVertically) { Spinner(); Spacer(Modifier.width(10.dp)); Hint("시험하는 중") }
            ErrorNotice(test)
            result?.let { r -> r.steps.forEach { s ->
                Row { Icon(if (s.ok) Ico.Check else Ico.Close, if (s.ok) "성공" else "실패", Modifier.size(18.dp), tint = if (s.ok) LocalExtra.current.ok else MaterialTheme.colorScheme.error); Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) { Text(when (s.name) { "config" -> "설정 검사"; "connect" -> "연결 확인"; "inference" -> "실제 응답"; else -> s.name }, style = MaterialTheme.typography.bodyMedium); s.detail?.ifBlank { null }?.let { Hint(it) } }; Hint(duration(s.elapsedMs)) }
            } }
        }
        SoftButton(if (showLogs) "로그 닫기" else "로그 보기", { showLogs = !showLogs }, Modifier.fillMaxWidth(), Ico.Terminal, enabled = online)
        if (showLogs) {
            val logs = rememberLoaded(id) { session.requireApi().backendLogs(id) }
            logs.error?.let { Notice(it, error = true) }
            logs.value?.let { l -> if (l.isEmpty()) Hint("로그가 없습니다.") else SelectionContainer { CodeBox(l.takeLast(200).joinToString("\n") { it.take(1000) }, wrap = false) } }
            TextButton({ logs.reload() }) { Text("새로 고침") }
        }
    }
    if (stopBusy) Confirm("진행 중인 작업이 있습니다", "중지하면 진행 중인 작업이 실패합니다.", "강제 중지", { stop(true) }, { stopBusy = false }, danger = true)
}

@Composable
fun EditBackendScreen(id: String) {
    val nav = LocalNav.current; val active = LocalProfile.current; val doc = currentDoc(active); val session = active.session
    val adapters by session.adapters.collectAsStateWithLifecycle(); val conn by session.conn.collectAsStateWithLifecycle()
    // id 를 고치는 동안에도 같은 항목을 가리키도록 따라간다.
    var current by remember { mutableStateOf(id) }
    val b = doc?.let { ConfigDoc.backend(it, current) }
    if (b == null) { Page("백엔드 편집") { Hint("삭제된 백엔드입니다.") }; return }
    val index = ConfigDoc.backends(doc).indexOf(b)
    val adapter = adapters.firstOrNull { it.id == b.str("adapter") }
    val issues = rememberLoaded(doc, conn is ConnState.Online) { delay(600); if (conn is ConnState.Online) session.requireApi().validate(doc).issues else emptyList() }
    var newId by remember { mutableStateOf(id) }; var remove by remember { mutableStateOf(false) }
    val used = ConfigDoc.catalog(doc).filter { it.str("backend_id") == current }
    fun put(next: JsonObject) = active.draft.edit { ConfigDoc.putBackend(it, current, next) }

    Page("백엔드 편집", bottom = { DraftBar() }, actions = { IconButton({ remove = true }) { Icon(Ico.Delete, "삭제") } }) {
        Field("이름", b.str("name").orEmpty(), { put(b.with("name", JsonPrimitive(it))) })
        val taken = newId != current && ConfigDoc.backend(doc, newId) != null
        Field("ID", newId, { v ->
            newId = v
            if (v.isNotBlank() && ConfigDoc.backend(doc, v) == null) { put(b.with("id", JsonPrimitive(v))); current = v }
        }, code = true, error = if (taken) "이미 쓰는 ID 입니다." else if (newId.isBlank()) "ID 를 입력하세요." else null)
        if (adapter == null) Notice("이 백엔드의 방식(${b.str("adapter")})을 서버가 설명하지 않아 세부 설정을 고칠 수 없습니다.")
        else {
            if (adapter.description.isNotBlank()) Hint(adapter.description)
            AdapterFields(adapter, b.obj("settings"), "/backends/$index/settings", issues.value.orEmpty()) { put(b.with("settings", it)) }
        }
        val rest = AdapterForm.issuesAt(issues.value.orEmpty(), "/backends/$index").filter { i -> adapter?.fields.orEmpty().none { i.path.startsWith("/backends/$index/settings/${it.key}") } }
        IssueList(rest, doc)
    }
    if (remove) {
        if (used.isNotEmpty()) AlertDialog({ remove = false }, title = { Text("사용 중인 백엔드입니다") }, text = { Text("다음 모델이 이 백엔드를 씁니다. 먼저 모델의 백엔드를 바꾸세요.\n\n" + used.joinToString("\n") { "• " + (it.str("name") ?: it.str("id")) }) }, confirmButton = { TextButton({ remove = false }) { Text("확인") } })
        else Confirm("백엔드를 지울까요?", "검토 후 적용하기 전까지는 서버에 반영되지 않습니다.", "삭제", { active.draft.edit { ConfigDoc.removeBackend(it, current) }; nav.popTo { it is Screen.Backends } }, { remove = false }, danger = true)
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
    val active = LocalProfile.current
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
            "secret" -> {
                val conn by active.session.conn.collectAsStateWithLifecycle()
                val names = rememberLoaded(conn is ConnState.Online) { active.session.requireApi().secrets() }
                var add by remember { mutableStateOf(false) }
                Choice(label, listOf("" to "사용 안 함") + names.value.orEmpty().map { it to it } + listOf("\u0000" to "새 비밀값 추가…"), v.text, { if (it == "\u0000") add = true else set(FieldValue.Text(it)) }, help, error)
                if (add) SecretDialog("", { add = false }) { set(FieldValue.Text(it)); names.reload() }
            }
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
