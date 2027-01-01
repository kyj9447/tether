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
import dev.tether.app.ProfileForm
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

/** 사양 한 줄 요약. */
fun hostLine(h: HostInfo) = listOfNotNull(h.cpu.ifBlank { null }, h.memory?.let { "RAM ${bytes(it)}" }, h.gpus.firstOrNull()?.name, h.npu?.let { "NPU" }, h.disk?.let { "여유 공간 ${bytes(it.free)}" }).joinToString(", ")

@Composable
fun HostPanel(h: HostInfo) = Panel {
    Pair2("OS", listOf(h.os, h.arch).filter { it.isNotBlank() }.joinToString(", "))
    Pair2("CPU", h.cpu + if (h.threads > 0) " (스레드 ${h.threads}개)" else "")
    Pair2("RAM", bytes(h.memory))
    if (h.gpus.isEmpty()) Pair2("GPU", "없음")
    h.gpus.forEach { g ->
        Pair2("GPU", g.name + if (g.integrated) " (내장)" else "")
        if (g.total != null) Pair2(if (g.integrated) "전용 할당(UMA)" else "VRAM", bytes(g.total))
        g.sharedTotal?.let { Pair2("RAM 공유 한도", bytes(it)) }
    }
    Pair2("NPU", h.npu?.name ?: "없음")
    h.disk?.let { Pair2("저장 공간", "${bytes(it.free)} 남음" + if (it.total > 0) " / ${bytes(it.total)}" else "") }
}

/** 연결 하나의 설정 전부. 백엔드 → 모델 → 프로파일 순서로 들어간다. */
@Composable
fun SettingsScreen() {
    val nav = LocalNav.current; val active = LocalProfile.current; val doc = currentDoc(active); val app = LocalApp.current
    val config by active.session.config.collectAsStateWithLifecycle(); val conn by active.session.conn.collectAsStateWithLifecycle(); val online = conn is ConnState.Online
    val adapters by active.session.adapters.collectAsStateWithLifecycle(); val (_, engines) = rememberEngines()
    val host = rememberLoaded(online) { if (online) active.session.requireApi().host() else null }
    Page("${active.profile?.name ?: "연결"} 설정", bottom = { DraftBar() }) {
        ConnBanner(active)
        if ((config?.pendingRestart).orEmpty().isNotEmpty()) Notice("껐다 켜야 적용되는 프로파일: ${config!!.pendingRestart.joinToString { id -> doc?.let { ConfigDoc.profile(it, id)?.str("name") } ?: id }}")
        JobsPanel()
        Label("SSH 연결")
        ListPanel {
            Row2(active.profile?.address.orEmpty(), "주소, 계정, SSH 키", Ico.Server) { active.profile?.let { p -> app.form = ProfileForm(p.id, p.name, p.host, p.port.toString(), p.user, p.keyId) }; nav.go(Screen.EditConnection) }; Line()
            Row2("서버 정보", host.value?.let(::hostLine) ?: "사양, 버전, 업데이트", Ico.Terminal) { nav.go(Screen.ServerStatus) }; Line()
            Row2("상태 모니터", "메모리, CPU, GPU, NPU 사용량", Ico.Chart) { nav.go(Screen.Monitor) }
        }
        Label("백엔드")
        val models = doc?.let(ConfigDoc::models).orEmpty()
        val ids = (engines.orEmpty().filter { it.installed != null }.map { it.id } + models.mapNotNull { it.str("engine") }).distinct()
        ListPanel {
            ids.forEach { id ->
                val n = models.count { it.str("engine") == id }; val e = engines?.firstOrNull { it.id == id }
                Row2(e?.name ?: engineName(id, adapters), listOfNotNull("모델 ${n}개", e?.installed?.version, "업데이트 있음".takeIf { e?.outdated == true }).joinToString(", "), Ico.Folder) { nav.go(Screen.Backend(id)) }; Line()
            }
            Row2("백엔드 추가", if (ids.isEmpty()) "이 서버에서 쓸 수 있는 백엔드를 골라 설치합니다" else null, Ico.Add) { nav.go(Screen.AddBackend) }
        }
        Label("프로파일")
        ListPanel {
            Row2("모든 프로파일", doc?.let { d -> "${ConfigDoc.profiles(d).size}개, 기본: ${ConfigDoc.profile(d, d.str("default_profile_id"))?.str("name") ?: "없음"}" }, Ico.Settings) { nav.go(Screen.Profiles) }; Line()
            Row2("변경 기록", config?.let { "현재 버전 ${it.revision}" }, Ico.Refresh) { nav.go(Screen.History) }; Line()
            Row2("Hugging Face 토큰", "동의가 필요한 모델을 받을 때만", Ico.Key) { nav.go(Screen.HfToken) }
        }
        Hint("Tether ${BuildConfig.VERSION_NAME}")
    }
}

@Composable
fun ServerStatusScreen() {
    val active = LocalProfile.current; val nav = LocalNav.current
    val conn by active.session.conn.collectAsStateWithLifecycle()
    val s = rememberLoaded(conn is ConnState.Online) { active.session.requireApi().status() }
    val host = rememberLoaded(conn is ConnState.Online) { active.session.requireApi().host() }
    Page("서버 정보", actions = { IconButton({ s.reload() }) { Icon(Ico.Refresh, "새로 고침") } }) {
        ConnBanner(active)
        VersionNotice(active)
        s.error?.let { if (conn is ConnState.Online) Notice(it, error = true) }
        host.value?.let { Label(it.hostname.ifBlank { "사양" }); HostPanel(it); Label("Tether") }
        s.value?.let { v ->
            v.warnings.forEach { Notice(it) }
            Panel {
                (conn as? ConnState.Online)?.link?.hello?.let { Pair2("버전", it.serverVersion) }
                v.update?.let { u -> Pair2("자동 업데이트", updateLabel(u)) }
                Pair2("실행 시간", duration(v.uptimeMs)); Pair2("진행 중인 작업", "${v.activeTurns}개")
                Pair2("유지 방식", when (v.persistence) { "systemd-linger" -> "systemd (로그아웃해도 유지)"; "systemd" -> "systemd (로그아웃하면 멈출 수 있음)"; else -> "백그라운드 프로세스" })
            }
        }
        s.value?.takeIf { it.persistence != "systemd-linger" }?.let { Hint("로그아웃해도 작업이 유지되게 하려면 아래에서 서버 프로그램을 다시 설치하세요. 관리자 권한이 필요하면 그때 암호를 묻습니다.") }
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

/** 이용 동의가 필요한 모델을 받을 때만 쓴다. 값은 서버에만 저장하고 다시 보여 주지 않는다. */
const val HF_TOKEN = "hf_token"

@Composable
fun HfTokenScreen() {
    val active = LocalProfile.current; val act = rememberAction(); val context = ctx()
    val conn by active.session.conn.collectAsStateWithLifecycle(); val online = conn is ConnState.Online
    val set = rememberLoaded(online) { HF_TOKEN in active.session.requireApi().secrets() }
    var v by remember { mutableStateOf("") }
    Page("Hugging Face 토큰") {
        ConnBanner(active)
        Hint("공개 모델은 토큰 없이 받을 수 있습니다. 이용 동의가 필요한 모델만 Hugging Face 에서 동의한 뒤 읽기(read) 토큰을 넣으세요.")
        Pair2("상태", when (set.value) { true -> "저장됨"; false -> "없음"; null -> "확인 중" })
        Field(if (set.value == true) "새 토큰" else "토큰", v, { v = it.trim() }, secret = true, mask = PasswordVisualTransformation(), placeholder = "hf_…", help = "서버에만 저장되며 다시 볼 수 없습니다.")
        ErrorNotice(act)
        BigButton("저장", { act.run { active.session.requireApi().setSecret(HF_TOKEN, v); v = ""; set.reload() } }, enabled = online && v.isNotEmpty(), busy = act.busy)
        if (set.value == true) SoftButton("토큰 삭제", { act.run { active.session.requireApi().deleteSecret(HF_TOKEN); set.reload() } }, Modifier.fillMaxWidth(), Ico.Delete, enabled = online && !act.busy)
        TextButton({ openLink(context, "https://huggingface.co/settings/tokens") }) { Text("토큰 만들기 (huggingface.co)") }
    }
}

@Composable
fun PlanView(plan: Plan, doc: JsonObject?) {
    fun name(id: String) = doc?.let { ConfigDoc.profile(it, id)?.str("name") } ?: id
    Panel {
        Text("적용 계획", style = MaterialTheme.typography.titleMedium)
        if (plan.immediate.isEmpty() && plan.restartRequired.isEmpty()) Hint("바뀌는 항목이 없습니다.")
        if (plan.immediate.isNotEmpty()) { Text("바로 적용", style = MaterialTheme.typography.labelLarge); plan.immediate.take(30).forEach { Hint(pointerLabel(it, doc)) } }
        plan.restartRequired.forEach { r ->
            Text("${name(r.profileId)} 재시작 필요", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.tertiary)
            r.pointers.forEach { Hint(pointerLabel(it, doc)) }
        }
        if (plan.affectedTurns > 0) Notice("지금 진행 중인 작업 ${plan.affectedTurns}개가 영향을 받습니다.")
        if (plan.memory.isNotEmpty()) {
            Text("예상 메모리", style = MaterialTheme.typography.labelLarge)
            plan.memory.forEach { m -> Column { Text("${name(m.profileId)}: ${if (m.estimatedBytes == null) "알 수 없음" else "약 " + bytes(m.estimatedBytes)}", style = MaterialTheme.typography.bodyMedium); if (m.basis.isNotBlank()) Hint(m.basis) } }
        }
    }
}

private val POINTER_NAMES = mapOf("name" to "별명", "model" to "모델", "model_id" to "모델", "engine" to "백엔드", "order" to "순서", "hidden" to "목록에서 숨기기", "thinking" to "허용 thinking", "default_thinking" to "기본 thinking",
    "sampling" to "샘플링", "instructions" to "지침", "label" to "표시 이름", "max_output_tokens" to "최대 출력", "compact_at" to "자동 압축 시점", "params" to "추가 인자", "settings" to "설정")

@Composable
fun pointerLabel(p: String, doc: JsonObject?): String { val a by LocalProfile.current.session.adapters.collectAsStateWithLifecycle(); return pointerLabel(p, doc, a) }

/** `/profiles/0/settings/slots` 를 읽을 수 있는 말로 바꾼다. 설정의 이름은 서버의 백엔드 설명에서 가져온다. */
fun pointerLabel(p: String, doc: JsonObject?, adapters: List<dev.tether.core.model.Adapter>): String {
    val s = p.trim('/').split('/')
    val kind = when (s.getOrNull(0)) { "profiles" -> "프로파일"; "models" -> "모델"; "default_profile_id" -> return "기본 프로파일"; else -> return p.ifEmpty { "전체" } }
    val item = s.getOrNull(1)?.toIntOrNull()?.let { i -> doc?.objects(s[0])?.getOrNull(i) }
    val model = if (s[0] == "models") item else item?.let { ConfigDoc.modelOf(doc!!, it) }
    val rest = if (s.getOrNull(2) == "settings" && s.size > 3) s.drop(3).map { k -> adapters.firstOrNull { it.id == model?.str("engine") }?.fields?.firstOrNull { it.key == k }?.label ?: k }
        else s.drop(2).filterIndexed { n, k -> n == 0 || k.toIntOrNull() == null }.map { POINTER_NAMES[it] ?: it }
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
            if (v.plan.restartRequired.isNotEmpty()) Toggle("모델을 지금 재시작", now, { now = it }, if (now) "모델을 다시 불러오는 동안 대화할 수 없습니다." else "끄면 다음에 시작할 때 적용됩니다.")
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
    target?.let { h -> Confirm("버전 ${h.revision} 설정으로 되돌릴까요?", "그때의 설정으로 새 버전을 만듭니다. 기록은 지워지지 않습니다.", "되돌리기", { roll(h, false) }, { target = null }) { Toggle("필요하면 모델 재시작", restart, { restart = it }) } }
    busy?.let { h -> Confirm("진행 중인 작업이 있습니다", "재시작하면 진행 중인 작업이 중단됩니다.", "중단하고 되돌리기", { roll(h, true) }, { busy = null }, danger = true) }
}
