package dev.tether.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tether.app.ActiveProfile
import dev.tether.app.BuildConfig
import dev.tether.core.model.*
import dev.tether.core.rpc.RpcException
import dev.tether.core.sync.ConnState
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject

/** 편집 중인 설정. 초안이 있으면 초안을, 없으면 서버 설정을 보여 준다. */
@Composable
fun currentDoc(active: ActiveProfile): JsonObject? {
    val server by active.session.config.collectAsStateWithLifecycle(); val draft by active.draft.state.collectAsStateWithLifecycle()
    return draft?.document ?: server?.document
}

@Composable
fun DraftBar() {
    val nav = LocalNav.current; val active = LocalProfile.current
    val draft by active.draft.state.collectAsStateWithLifecycle()
    if (draft != null) Surface(color = MaterialTheme.colorScheme.primaryContainer, contentColor = MaterialTheme.colorScheme.onPrimaryContainer, shape = MaterialTheme.shapes.medium, modifier = Modifier.padding(12.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("아직 적용하지 않은 변경이 있습니다", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Button({ nav.go(Screen.Review) }, shape = MaterialTheme.shapes.medium) { Text("검토") }
        }
    }
}

@Composable
fun SettingsScreen() {
    val nav = LocalNav.current; val active = LocalProfile.current; val doc = currentDoc(active)
    val config by active.session.config.collectAsStateWithLifecycle(); val conn by active.session.conn.collectAsStateWithLifecycle()
    Page("설정", bottom = { DraftBar() }) {
        ConnBanner(active)
        if ((config?.pendingRestart).orEmpty().isNotEmpty()) Notice("재시작해야 적용되는 백엔드: ${config!!.pendingRestart.joinToString()}") { SoftButton("백엔드 보기", { nav.go(Screen.Backends) }) }
        Label("모델")
        ListPanel {
            Row2("모델 백엔드", doc?.let { "${ConfigDoc.backends(it).size}개" }, Ico.Server) { nav.go(Screen.Backends) }; Line()
            Row2("모델 카탈로그", doc?.let { d -> "${ConfigDoc.catalog(d).size}개, 기본: ${d.str("default_catalog_id")?.let { ConfigDoc.entry(d, it)?.str("name") } ?: "없음"}" }, Ico.File) { nav.go(Screen.Catalog) }; Line()
            Row2("비밀값", "API 키처럼 서버에만 저장하는 값", Ico.Key) { nav.go(Screen.Secrets) }; Line()
            Row2("변경 기록", config?.let { "현재 버전 ${it.revision}" }, Ico.Refresh) { nav.go(Screen.History) }
        }
        Label("서버")
        ListPanel {
            Row2("서버 상태", (conn as? ConnState.Online)?.link?.hello?.let { "Tether ${it.serverVersion}" } ?: connLabel(conn), Ico.Terminal) { nav.go(Screen.ServerStatus) }; Line()
            Row2("프로젝트", null, Ico.Folder) { nav.go(Screen.Projects) }
        }
        Label("이 휴대폰")
        ListPanel {
            Row2("SSH 프로필", active.profile?.let { "${it.name}, ${it.address}" }, Ico.Server) { nav.go(Screen.Profiles) }; Line()
            Row2("SSH 키", null, Ico.Key) { nav.go(Screen.Keys()) }
        }
        Hint("Tether ${BuildConfig.VERSION_NAME}")
    }
}

@Composable
fun ServerStatusScreen() {
    val active = LocalProfile.current; val nav = LocalNav.current
    val conn by active.session.conn.collectAsStateWithLifecycle()
    val s = rememberLoaded(conn is ConnState.Online) { active.session.requireApi().status() }
    Page("서버 상태", actions = { IconButton({ s.reload() }) { Icon(Ico.Refresh, "새로 고침") } }) {
        ConnBanner(active)
        VersionNotice(active)
        s.error?.let { if (conn is ConnState.Online) Notice(it, error = true) }
        s.value?.let { v ->
            v.warnings.forEach { Notice(it) }
            Panel {
                (conn as? ConnState.Online)?.link?.hello?.let { Pair2("버전", it.serverVersion) }
                v.update?.let { u -> Pair2("자동 업데이트", updateLabel(u)) }
                Pair2("실행 시간", duration(v.uptimeMs)); Pair2("진행 중인 작업", "${v.activeTurns}개")
                Pair2("유지 방식", when (v.persistence) { "systemd-linger" -> "systemd (로그아웃해도 유지)"; "systemd" -> "systemd (로그아웃하면 멈출 수 있음)"; else -> "백그라운드 프로세스" })
                Pair2("메모리", "${bytes(v.memory?.available)} 사용 가능 / ${bytes(v.memory?.total)}")
                v.gpus.forEach { g -> Pair2(g.name, "${bytes(g.used)} 사용 / ${bytes(g.total)}") }
            }
        }
        SoftButton("업데이트 확인 및 설치", { nav.go(Screen.Setup()) }, Modifier.fillMaxWidth(), Ico.Download)
        SoftButton("서버 프로그램 다시 설치", { nav.go(Screen.Setup(true)) }, Modifier.fillMaxWidth())
        Hint("서버는 6시간마다 새 버전을 확인합니다. 진행 중인 작업이 있으면 버전을 바꾸지 않습니다. 새 버전이 정상 동작하지 않으면 이전 버전으로 되돌립니다.")
    }
}
private fun updateLabel(u: UpdateStatus) = when (u.state) {
    "disabled" -> "꺼짐"
    "checking" -> "확인하는 중"
    "current" -> "최신 버전" + (u.checkedAt?.let { " (${ago(it)} 확인)" } ?: "")
    "downloading" -> "${u.version} 받는 중"
    "waiting" -> "${u.version} 준비됨, 작업과 접속이 없을 때 설치"
    "installing" -> "${u.version} 설치 중"
    "failed" -> "실패: ${u.error.orEmpty()}"
    else -> "곧 확인"
}
@Composable fun Pair2(k: String, v: String) = Row(Modifier.fillMaxWidth()) { Hint(k, Modifier.width(110.dp)); Text(v, style = MaterialTheme.typography.bodyMedium) }

@Composable
fun SecretsScreen() {
    val active = LocalProfile.current; val act = rememberAction()
    val conn by active.session.conn.collectAsStateWithLifecycle()
    val names = rememberLoaded(conn is ConnState.Online) { active.session.requireApi().secrets() }
    var edit by remember { mutableStateOf<String?>(null) }; var remove by remember { mutableStateOf<String?>(null) }
    Page("비밀값") {
        ConnBanner(active)
        Hint("값은 서버에만 저장되고 다시 볼 수 없습니다. 바꾸려면 새 값을 덮어쓰세요.")
        (names.error?.takeIf { conn is ConnState.Online })?.let { Notice(it, error = true) }; ErrorNotice(act)
        if (names.value?.isNotEmpty() == true) ListPanel { names.value!!.forEachIndexed { i, n ->
            if (i > 0) Line()
            Row2(n, "••••••••", Ico.Key, trailing = { Row { IconButton({ edit = n }) { Icon(Ico.Edit, "덮어쓰기") }; IconButton({ remove = n }) { Icon(Ico.Delete, "삭제") } } })
        } }
        SoftButton("비밀값 추가", { edit = "" }, Modifier.fillMaxWidth(), Ico.Add, enabled = conn is ConnState.Online)
    }
    edit?.let { n -> SecretDialog(n, { edit = null }) { names.reload() } }
    remove?.let { n -> Confirm("'$n' 을 지울까요?", "사용 중인 비밀값은 지울 수 없습니다.", "삭제", { act.run { active.session.requireApi().deleteSecret(n); names.reload() } }, { remove = null }, danger = true) }
}

@Composable
fun SecretDialog(name: String, onDismiss: () -> Unit, onSaved: (String) -> Unit) {
    val active = LocalProfile.current; val act = rememberAction()
    var n by remember { mutableStateOf(name) }; var v by remember { mutableStateOf("") }
    AlertDialog(onDismiss, title = { Text(if (name.isEmpty()) "비밀값 추가" else "비밀값 덮어쓰기") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Field("이름", n, { n = it }, code = true, enabled = name.isEmpty(), placeholder = "gw-key")
            Field("값", v, { v = it }, secret = true, mask = PasswordVisualTransformation())
            ErrorNotice(act)
        }
    }, confirmButton = { TextButton({ act.run { active.session.requireApi().setSecret(n.trim(), v); v = ""; onSaved(n.trim()); onDismiss() } }, enabled = n.isNotBlank() && v.isNotEmpty() && !act.busy) { Text("저장") } },
        dismissButton = { TextButton(onDismiss) { Text("취소") } })
}

@Composable
fun PlanView(plan: Plan, doc: JsonObject?) {
    fun name(id: String) = doc?.let { ConfigDoc.backend(it, id)?.str("name") } ?: id
    Panel {
        Text("적용 계획", style = MaterialTheme.typography.titleMedium)
        if (plan.immediate.isEmpty() && plan.restartRequired.isEmpty()) Hint("바뀌는 항목이 없습니다.")
        if (plan.immediate.isNotEmpty()) { Text("바로 적용", style = MaterialTheme.typography.labelLarge); plan.immediate.take(30).forEach { Hint(pointerLabel(it, doc)) } }
        plan.restartRequired.forEach { r ->
            Text("${name(r.backendId)} 재시작 필요", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.tertiary)
            r.pointers.forEach { Hint(pointerLabel(it, doc)) }
        }
        if (plan.affectedTurns > 0) Notice("지금 진행 중인 작업 ${plan.affectedTurns}개가 영향을 받습니다.")
        if (plan.memory.isNotEmpty()) {
            Text("예상 메모리", style = MaterialTheme.typography.labelLarge)
            plan.memory.forEach { m -> Column { Text("${name(m.backendId)}: ${if (m.estimatedBytes == null) "알 수 없음" else "약 " + bytes(m.estimatedBytes)}", style = MaterialTheme.typography.bodyMedium); if (m.basis.isNotBlank()) Hint(m.basis) } }
        }
    }
}

private val POINTER_NAMES = mapOf("name" to "이름", "description" to "설명", "model" to "모델 이름", "backend_id" to "백엔드", "order" to "순서", "hidden" to "목록에서 숨기기", "capabilities" to "기능", "default_effort" to "기본 effort",
    "efforts" to "Effort", "sampling" to "샘플링", "instructions" to "지침", "label" to "표시 이름", "context_limit" to "컨텍스트 한도", "max_output_tokens" to "최대 출력", "compact_at" to "요약 시점", "params" to "추가 인자", "adapter" to "방식")

@Composable
fun pointerLabel(p: String, doc: JsonObject?): String { val a by LocalProfile.current.session.adapters.collectAsStateWithLifecycle(); return pointerLabel(p, doc, a) }

/** `/backends/0/settings/slots` 를 읽을 수 있는 말로 바꾼다. 백엔드 설정의 이름은 어댑터 설명에서 가져온다. */
fun pointerLabel(p: String, doc: JsonObject?, adapters: List<dev.tether.core.model.Adapter>): String {
    val s = p.trim('/').split('/')
    val kind = when (s.getOrNull(0)) { "backends" -> "백엔드"; "catalog" -> "모델"; "default_catalog_id" -> return "기본 모델"; else -> return p.ifEmpty { "전체" } }
    val item = s.getOrNull(1)?.toIntOrNull()?.let { i -> doc?.objects(s[0])?.getOrNull(i) }
    val rest = if (s[0] == "backends" && s.getOrNull(2) == "settings") s.drop(3).map { k -> adapters.firstOrNull { it.id == item?.str("adapter") }?.fields?.firstOrNull { it.key == k }?.label ?: k }
        else s.drop(2).mapIndexed { n, k -> if (k.toIntOrNull() != null && s.getOrNull(n + 1) == "efforts") item?.objects("efforts")?.getOrNull(k.toInt())?.let { it.str("label") ?: it.str("id") } ?: k else POINTER_NAMES[k] ?: k }
    return (listOf(kind, item?.str("name") ?: item?.str("id") ?: s.getOrNull(1).orEmpty()) + rest).filter { it.isNotEmpty() }.joinToString(" › ")
}

@Composable
fun IssueList(issues: List<Issue>, doc: JsonObject?) {
    issues.sortedBy { !it.isError }.forEach { i ->
        Notice(i.message.ifBlank { i.code }, error = i.isError) { Hint(pointerLabel(i.path, doc), color = LocalContentColor.current) }
    }
}

@Composable
fun ReviewScreen() {
    val nav = LocalNav.current; val active = LocalProfile.current; val session = active.session
    val draft by active.draft.state.collectAsStateWithLifecycle(); val conn by session.conn.collectAsStateWithLifecycle(); val config by session.config.collectAsStateWithLifecycle()
    val act = rememberAction()
    var now by remember { mutableStateOf(false) }; var conflict by remember { mutableStateOf(false) }; var busy by remember { mutableStateOf(false) }; var discard by remember { mutableStateOf(false) }
    val d = draft
    if (d == null) { Page("변경 검토") { Hint("적용할 변경이 없습니다.") }; return }
    val check = rememberLoaded(d.document, conn is ConnState.Online) { delay(150); session.requireApi().validate(d.document) }
    fun apply(force: Boolean) = act.run {
        try {
            session.requireApi().apply(d.base, d.document, now, force)
            active.draft.discard()
            session.refreshConfig()
            nav.back()
        } catch (e: RpcException.Remote) {
            when (e.kind) { "conflict" -> { session.refreshConfig(); conflict = true }; "busy" -> busy = true; else -> throw e }
        }
    }
    val v = check.value
    Page("변경 검토", actions = { TextButton({ discard = true }) { Text("버리기") } }, bottom = {
        Column(Modifier.padding(16.dp)) { BigButton("적용", { apply(false) }, enabled = v?.ok == true && conn is ConnState.Online, busy = act.busy) }
    }) {
        ConnBanner(active)
        ErrorNotice(act)
        if (conn !is ConnState.Online) Hint("검사와 적용은 서버에 연결된 뒤에 할 수 있습니다. 변경은 이 휴대폰에 보관됩니다.")
        else if (check.error != null) Notice(check.error!!, error = true) { SoftButton("다시 검사", { check.reload() }) }
        else if (v == null) Row(verticalAlignment = Alignment.CenterVertically) { Spinner(); Spacer(Modifier.width(10.dp)); Text("검사하는 중") }
        else {
            if (!v.ok) Hint("오류를 고쳐야 적용할 수 있습니다.", color = MaterialTheme.colorScheme.error)
            IssueList(v.issues, d.document)
            PlanView(v.plan, d.document)
            if (v.plan.restartRequired.isNotEmpty()) Toggle("백엔드를 지금 재시작", now, { now = it }, if (now) "모델을 다시 불러오는 동안 대화할 수 없습니다." else "끄면 다음에 시작할 때 적용됩니다.")
        }
    }
    if (busy) Confirm("진행 중인 작업이 있습니다", "지금 재시작하면 진행 중인 작업이 중단됩니다.", "중단하고 적용", { apply(true) }, { busy = false }, danger = true)
    if (conflict) Confirm("서버 설정이 그사이 바뀌었습니다", "다른 곳에서 버전 ${config?.revision} 으로 바뀌었습니다. 계속하면 내 편집본이 서버 설정 전체를 덮어씁니다. 다시 검사한 뒤 적용할 수 있습니다.", "내 변경으로 계속", { config?.let { active.draft.rebase(it.revision) }; check.reload() }, { conflict = false }, danger = true)
    if (discard) Confirm("변경을 버릴까요?", "서버에 적용된 설정으로 돌아갑니다.", "버리기", { active.draft.discard(); nav.back() }, { discard = false }, danger = true)
}

@Composable
fun HistoryScreen() {
    val active = LocalProfile.current; val session = active.session; val act = rememberAction()
    val config by session.config.collectAsStateWithLifecycle(); val conn by session.conn.collectAsStateWithLifecycle(); val draft by active.draft.state.collectAsStateWithLifecycle()
    val items = rememberLoaded(conn is ConnState.Online, config?.revision) { session.requireApi().history() }
    var target by remember { mutableStateOf<HistoryItem?>(null) }; var restart by remember { mutableStateOf(false) }; var busy by remember { mutableStateOf<HistoryItem?>(null) }
    fun roll(h: HistoryItem, force: Boolean) = act.run {
        try { session.requireApi().rollback(h.revision, restart, force); session.refreshConfig() } catch (e: RpcException.Remote) { if (e.kind == "busy") busy = h else throw e }
    }
    Page("변경 기록") {
        ConnBanner(active); ErrorNotice(act)
        items.error?.takeIf { conn is ConnState.Online }?.let { Notice(it, error = true) }
        if (draft != null) Hint("되돌려도 아직 적용하지 않은 편집본은 남습니다.")
        if (items.value?.isNotEmpty() == true) ListPanel { items.value!!.forEachIndexed { i, h ->
            if (i > 0) Line()
            Row2("버전 ${h.revision}", dateTime(h.createdAt) + (h.summary.ifBlank { null }?.let { "\n$it" } ?: ""), trailing = { if (h.revision == config?.revision) Badge("현재", MaterialTheme.colorScheme.primaryContainer) else TextButton({ target = h }, enabled = !act.busy) { Text("되돌리기") } })
        } }
    }
    target?.let { h -> Confirm("버전 ${h.revision} 으로 되돌릴까요?", "그때의 설정으로 새 버전을 만듭니다. 기록은 지워지지 않습니다.", "되돌리기", { roll(h, false) }, { target = null }) { Toggle("필요하면 백엔드 재시작", restart, { restart = it }) } }
    busy?.let { h -> Confirm("진행 중인 작업이 있습니다", "재시작하면 진행 중인 작업이 중단됩니다.", "중단하고 되돌리기", { roll(h, true) }, { busy = null }, danger = true) }
}
