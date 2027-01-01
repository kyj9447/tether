package dev.tether.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tether.core.model.*
import dev.tether.core.rpc.RpcException
import dev.tether.core.sync.ConnState
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonPrimitive

fun sourceName(id: String) = when (id) { "huggingface" -> "Hugging Face"; "modelscope" -> "ModelScope"; else -> id }
private fun fitLabel(fit: String?) = when (fit) { "busy" -> "지금은 메모리 부족"; "no" -> "메모리보다 큼"; else -> null }
@Composable private fun Waiting(text: String) = Row(verticalAlignment = Alignment.CenterVertically) { Spinner(); Spacer(Modifier.width(10.dp)); Hint(text) }

/** 서버의 백엔드 목록. 작업이 끝나 다시 읽는 동안에도 마지막 값을 보인다. */
@Composable
fun rememberEngines(): Pair<Loaded<List<Engine>>, List<Engine>?> {
    val session = LocalProfile.current.session; val conn by session.conn.collectAsStateWithLifecycle(); val online = conn is ConnState.Online
    val jobs by session.jobs.collectAsStateWithLifecycle()
    val l = rememberLoaded(online, jobs.count { it.active }) { session.requireApi().engines() }
    var last by remember { mutableStateOf<List<Engine>?>(null) }
    SideEffect { l.value?.let { last = it } }
    return l to (l.value ?: last)
}

fun engineName(id: String?, adapters: List<Adapter>) = adapters.firstOrNull { it.id == id }?.name ?: id.orEmpty()

/** 서버에서 도는 설치와 내려받기. 앱을 닫아도 계속된다. */
@Composable
fun JobsPanel() {
    val active = LocalProfile.current; val jobs by active.session.jobs.collectAsStateWithLifecycle()
    val conn by active.session.conn.collectAsStateWithLifecycle(); val act = rememberAction()
    val shown = jobs.filter { it.state != "done" }
    if (shown.isEmpty()) return
    ErrorNotice(act)
    shown.sortedBy { it.createdAt }.forEach { j -> key(j.id) {
        var log by remember { mutableStateOf(false) }
        Panel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { Text(j.title, style = MaterialTheme.typography.titleSmall); Hint(j.step) }
                if (j.total > 0 && j.active) Hint("${bytes(j.done)} / ${bytes(j.total)}")
            }
            if (j.state == "running") { if (j.total > 0) LinearProgressIndicator({ (j.done.toFloat() / j.total).coerceIn(0f, 1f) }, Modifier.fillMaxWidth()) else LinearProgressIndicator(Modifier.fillMaxWidth()) }
            j.error?.let { Notice(it, error = true) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val online = conn is ConnState.Online && !act.busy
                if (!j.active) SoftButton("다시 시도", { act.run { active.session.mergeJob(active.session.requireApi().retryJob(j.id)) } }, icon = Ico.Refresh, enabled = online)
                TextButton({ act.run { active.session.requireApi().cancelJob(j.id); active.session.refreshJobs() } }, enabled = online) { Text(if (j.active) "취소" else "목록에서 지우기") }
                if (j.log.isNotEmpty()) TextButton({ log = !log }) { Text(if (log) "기록 닫기" else "기록") }
            }
            if (log) SelectionContainer { CodeBox(j.log.takeLast(30).joinToString("\n")) }
        }
    } }
}

/** 조사한 사양에 맞는 백엔드를 먼저, 쓸 수 없는 것은 이유와 함께 접어서 보인다. */
@Composable
fun AddBackendScreen() {
    val active = LocalProfile.current; val session = active.session; val nav = LocalNav.current; val act = rememberAction()
    val conn by session.conn.collectAsStateWithLifecycle(); val online = conn is ConnState.Online; val jobs by session.jobs.collectAsStateWithLifecycle()
    val (engines, list) = rememberEngines(); var others by remember { mutableStateOf(false) }
    val host = rememberLoaded(online) { if (online) session.requireApi().host() else null }
    Page("백엔드 추가", actions = { IconButton({ engines.reload() }) { Icon(Ico.Refresh, "새로 고침") } }) {
        ConnBanner(active)
        host.value?.let { Hint("${it.hostname}: ${hostLine(it)}") }
        engines.error?.takeIf { online }?.let { Notice(it, error = true) }; ErrorNotice(act)
        JobsPanel()
        if (list == null) { if (engines.loading) Waiting("서버에서 쓸 수 있는 백엔드를 확인하는 중"); return@Page }
        val (ok, no) = list.partition { it.supported || it.installed != null || active.admin.tasks(it.fixes).isNotEmpty() }
        ok.forEach { e -> key(e.id) { Panel {
            var variant by remember { mutableStateOf<String?>(null) }
            val busy = jobs.any { it.active && it.kind == "engine" && it.params.str("engine") == e.id }
            Text(e.name, style = MaterialTheme.typography.titleMedium); Hint(e.description)
            e.warning?.let { Notice(it) }
            Hint("${e.source}, ${e.license}")
            EngineFixes(e, { engines.reload() }, install = e.installed == null)
            if (e.installed != null) SoftButton("설치됨, 관리하기", { nav.go(Screen.Backend(e.id)) }, icon = Ico.Check)
            else if (e.supported) {
                if (e.variants.size > 1) Choice("실행 방식", e.variants.map { it to variantLabel(it) + if (it == e.recommended) " (추천)" else "" }, variant ?: e.recommended, { variant = it })
                SoftButton("설치 (약 ${e.needGib} GB)", { act.run { session.mergeJob(session.requireApi().installEngine(e.id, variant)) } }, icon = Ico.Download, enabled = online && !busy && !act.busy, busy = busy)
            }
        } } }
        if (ok.isEmpty()) Notice("이 서버에서 쓸 수 있는 백엔드가 없습니다.")
        if (no.isNotEmpty()) {
            TextButton({ others = !others }) { Text(if (others) "쓸 수 없는 백엔드 접기" else "이 서버에서 쓸 수 없는 백엔드 ${no.size}개") }
            if (others) no.forEach { e -> Panel { Text(e.name, style = MaterialTheme.typography.titleMedium); Hint(e.description); e.reason?.let { Notice(it) }; e.hint?.let { SelectionContainer { CodeBox(it) } } } }
        }
        Hint("백엔드는 서버의 사용자 폴더에 설치합니다. 관리자 권한은 장치 권한이나 시스템 패키지가 필요할 때만 묻습니다.")
    }
}

/** 관리자 권한이 있으면 풀리는 문제. 누르면 암호를 받아 처리하고, 못 쓰던 백엔드는 이어서 설치한다. */
@Composable
private fun EngineFixes(e: Engine, reload: () -> Unit, install: Boolean) {
    val active = LocalProfile.current; val session = active.session; var open by remember { mutableStateOf(false) }
    if (active.admin.tasks(e.fixes).isEmpty()) return
    if (!open) {
        if (!e.supported) Hint(e.reason.orEmpty()) else Hint("지금은 CPU 로만 실행할 수 있습니다.")
        SoftButton(if (e.supported) "GPU 사용 설정" else if (install) "권한 설정하고 설치 (약 ${e.needGib} GB)" else "권한 설정", { active.admin.reset(); open = true }, icon = Ico.Key)
        return
    }
    AdminPanel(e.fixes, e.reason ?: "GPU 를 쓰려면 관리자 권한이 한 번 필요합니다.") {
        val api = session.requireApi(); val now = api.engines().first { it.id == e.id }
        reload()
        if (now.fixes.any { it in e.fixes }) throw IllegalStateException("설정했지만 아직 적용되지 않았습니다. 서버를 재부팅한 뒤 다시 확인하세요.")
        if (!now.supported) throw IllegalStateException(now.reason ?: "아직 쓸 수 없습니다.")
        if (install && !e.supported) session.mergeJob(api.installEngine(e.id, null))
    }
    TextButton({ open = false }, enabled = !active.admin.state.collectAsStateWithLifecycle().value.running) { Text("닫기") }
}
private fun variantLabel(v: String) = when { v == "vulkan" -> "GPU (Vulkan)"; v.startsWith("cuda") -> "NVIDIA GPU (${v.uppercase()})"; v == "rocm" -> "AMD GPU (ROCm)"; v == "cpu" -> "CPU 만"; v == "podman" || v == "docker" -> "컨테이너 ($v)"; v == "npu" -> "NPU"; else -> v }

/** 설치한 백엔드 하나와 거기에 설치한 모델들. */
@Composable
fun BackendScreen(id: String) {
    val nav = LocalNav.current; val active = LocalProfile.current; val session = active.session; val context = ctx(); val doc = currentDoc(active)
    val conn by session.conn.collectAsStateWithLifecycle(); val online = conn is ConnState.Online; val jobs by session.jobs.collectAsStateWithLifecycle()
    val adapters by session.adapters.collectAsStateWithLifecycle(); val act = rememberAction()
    val (engines, list) = rememberEngines(); val e = list?.firstOrNull { it.id == id }
    val files = rememberLoaded(online, jobs.count { it.active }) { session.requireApi().models().filter { it.engine == id } }
    var remove by remember { mutableStateOf(false) }; var drop by remember { mutableStateOf<InstalledModel?>(null) }; var variant by remember { mutableStateOf<String?>(null) }
    val models = doc?.let(ConfigDoc::models).orEmpty().filter { it.str("engine") == id }
    val busy = jobs.any { it.active && it.kind == "engine" && it.params.str("engine") == id }
    Page(e?.name ?: engineName(id, adapters), bottom = { DraftBar() }, actions = { IconButton({ remove = true }, enabled = online && e?.installed != null && e.models == 0 && !busy && !act.busy) { Icon(Ico.Delete, "백엔드 삭제") } }) {
        ConnBanner(active); ErrorNotice(act); engines.error?.takeIf { online }?.let { Notice(it, error = true) }
        JobsPanel()
        Label("모델")
        if (models.isEmpty()) Hint("아직 이 백엔드에 설치한 모델이 없습니다.")
        else ListPanel { models.forEachIndexed { i, m ->
            if (i > 0) Line()
            val n = ConfigDoc.profilesOf(doc!!, m.str("id")!!).size; val f = files.value?.firstOrNull { it.key == m.str("id") }
            Row2(m.str("name") ?: m.str("id")!!, listOfNotNull("프로파일 ${n}개", f?.let { bytes(it.bytes) }, f?.let { sourceName(it.source) }).joinToString(", "), Ico.File) { nav.go(Screen.Model(m.str("id")!!)) }
        } }
        SoftButton("모델 설치", { nav.go(Screen.FindModel(id)) }, Modifier.fillMaxWidth(), Ico.Add, enabled = online && e?.installed != null)
        // 받다가 그만두었거나 설정에서 빠진 파일. 디스크를 차지하므로 숨기지 않는다.
        val known = models.mapNotNull { it.str("id") }
        val stray = files.value.orEmpty().filter { m -> (!m.ready || m.key !in known) && jobs.none { it.active && it.params.str("id") == m.id && it.params.str("variant") == m.variant } }
        if (stray.isNotEmpty()) {
            Label("등록되지 않은 파일")
            ListPanel { stray.forEachIndexed { i, m ->
                if (i > 0) Line()
                Row2(m.name, if (m.ready) bytes(m.bytes) else "다 받지 않음", trailing = {
                    Row {
                        TextButton({ act.run { session.mergeJob(session.requireApi().installModel(m.engine, m.source, m.id, m.variant)) } }, enabled = !act.busy) { Text(if (m.ready) "등록" else "이어받기") }
                        IconButton({ drop = m }) { Icon(Ico.Delete, "삭제") }
                    }
                })
            } }
        }
        Label("백엔드")
        if (e == null) { if (engines.loading) Waiting("서버를 확인하는 중"); return@Page }
        Panel {
            Hint(e.description); e.warning?.let { Notice(it) }
            Pair2("상태", e.installed?.let { "${it.version} 설치됨 (${variantLabel(it.variant)})" } ?: "설치 안 됨")
            if (e.outdated) Pair2("새 버전", e.latest!!)
            Pair2("받는 곳", e.source); Pair2("라이선스", e.license)
            if (!e.supported && e.fixes.isEmpty()) e.reason?.let { Notice(it) }
            EngineFixes(e, { engines.reload() }, install = false)
            if (e.supported && e.variants.size > 1) Choice("실행 방식", e.variants.map { it to variantLabel(it) + if (it == e.recommended) " (추천)" else "" }, variant ?: e.installed?.variant ?: e.recommended, { variant = it })
            val change = variant != null && variant != e.installed?.variant
            if (e.supported && (e.installed == null || e.outdated || change)) SoftButton(when { e.installed == null -> "설치 (약 ${e.needGib} GB)"; change -> "바꾸기"; else -> "업데이트" }, { act.run { session.mergeJob(session.requireApi().installEngine(e.id, variant)) } }, icon = Ico.Download, enabled = online && !busy && !act.busy, busy = busy)
            if (e.installed != null && e.models > 0) Hint("모델을 모두 지워야 백엔드를 지울 수 있습니다.")
            TextButton({ openLink(context, e.homepage) }, contentPadding = PaddingValues(0.dp)) { Text("프로젝트 페이지") }
        }
    }
    if (remove) Confirm("${e?.name} 을 지울까요?", "백엔드 파일만 지웁니다. 필요하면 다시 설치할 수 있습니다.", "삭제", { act.run { session.requireApi().removeEngine(id); nav.back() } }, { remove = false }, danger = true)
    drop?.let { m -> Confirm("받은 파일을 지울까요?", "${m.name} 의 파일을 서버에서 지웁니다.", "삭제", { act.run { session.requireApi().removeModel(m.key, false); files.reload() } }, { drop = null }, danger = true) }
}

/** 정해 둔 배포처 모두에서 이 백엔드와 서버에 맞는 모델을 찾는다. */
fun paramCount(n: Long) = if (n >= 9_950_000_000) "${(n + 500_000_000) / 1_000_000_000}B" else if (n >= 950_000_000) "%.1fB".format(n / 1e9).replace(".0B", "B") else "${(n + 500_000) / 1_000_000}M"

@Composable
fun FindModelScreen(engine: String) {
    val nav = LocalNav.current; val active = LocalProfile.current; val session = active.session
    val conn by session.conn.collectAsStateWithLifecycle(); val online = conn is ConnState.Online
    val adapters by session.adapters.collectAsStateWithLifecycle(); val more = rememberAction()
    var query by rememberSaveable { mutableStateOf("") }
    var extra by remember(query) { mutableStateOf<List<FoundModel>>(emptyList()) }; var cursor by remember(query) { mutableStateOf<String?>(null) }
    val found = rememberLoaded(online, query) {
        if (!online) null else { if (query.isNotEmpty()) delay(450); session.requireApi().searchModels(engine, query.trim(), null).also { cursor = it.nextCursor; extra = emptyList() } }
    }
    Page("${engineName(engine, adapters)} 모델 설치") {
        ConnBanner(active)
        Field("모델 찾기", query, { query = it }, placeholder = if (engine == "llama_cpp") "예: qwen3.5 coder" else "이름으로 거르기", trailing = { Icon(Ico.Search, null) })
        found.error?.let { Notice(it, error = true) { SoftButton("다시 시도", { found.reload() }) } }
        found.value?.warnings?.forEach { Notice(it) }
        if (found.loading) Waiting("배포처에서 이 서버에 맞는 모델을 찾는 중")
        val items = (found.value?.items.orEmpty() + extra).distinctBy { it.source to it.id }
        if (found.value != null && !found.loading && items.isEmpty()) Hint("이 서버에 맞는 모델이 없습니다. 다른 이름으로 찾아보세요.")
        if (items.isNotEmpty()) ListPanel { items.forEachIndexed { i, m ->
            if (i > 0) Line()
            Row2(m.name.ifBlank { m.id }, listOfNotNull(sourceName(m.source), m.author.ifBlank { null }, m.params?.let(::paramCount), m.downloads?.let { "받은 횟수 ${count(it)}" }, fitLabel(m.fit), "동의 필요".takeIf { m.gated }, "도구 사용 안 됨".takeIf { m.tools == false }).joinToString(", ")) { nav.go(Screen.ModelFiles(engine, m.source, m.id)) }
        } }
        ErrorNotice(more)
        cursor?.let { c -> SoftButton("더 보기", { more.run { val p = session.requireApi().searchModels(engine, query.trim(), c); extra = extra + p.items; cursor = p.nextCursor } }, Modifier.fillMaxWidth(), busy = more.busy) }
        Hint("서버 메모리보다 커서 실행할 수 없는 모델은 목록에서 뺐습니다.")
    }
}
private fun count(n: Long) = when { n >= 100_000_000 -> "%.1f억".format(n / 1e8); n >= 10_000 -> "%.1f만".format(n / 1e4); else -> "$n" }

@Composable
fun ModelFilesScreen(engine: String, source: String, id: String) {
    val nav = LocalNav.current; val active = LocalProfile.current; val session = active.session; val context = ctx(); val act = rememberAction()
    val conn by session.conn.collectAsStateWithLifecycle(); val online = conn is ConnState.Online; val jobs by session.jobs.collectAsStateWithLifecycle()
    val adapters by session.adapters.collectAsStateWithLifecycle(); val draft by active.draft.state.collectAsStateWithLifecycle()
    val files = rememberLoaded(online, jobs.count { it.active }) { if (online) session.requireApi().modelFiles(engine, source, id) else null }
    var all by remember { mutableStateOf(false) }; var chosen by remember { mutableStateOf<String?>(null) }
    Page(id.substringAfterLast('/')) {
        ConnBanner(active)
        files.error?.let { Notice(it, error = true) { SoftButton("다시 시도", { files.reload() }) } }
        val f = files.value
        if (f == null) { if (files.loading) Waiting("파일을 확인하는 중"); return@Page }
        Panel {
            Pair2("백엔드", engineName(engine, adapters)); Pair2("받는 곳", sourceName(source)); Pair2("모델", id)
            f.context?.let { Pair2("최대 컨텍스트", tokens(it)) }; f.license?.let { Pair2("라이선스", it) }
            f.url?.let { TextButton({ openLink(context, it) }, contentPadding = PaddingValues(0.dp)) { Text("모델 설명 보기") } }
        }
        if (f.gated) Notice("이용 동의가 필요한 모델입니다. ${sourceName(source)} 에서 동의하고 토큰을 저장해야 받을 수 있습니다.") { SoftButton("토큰 넣기", { nav.go(Screen.HfToken) }) }
        if (f.tools == false) Notice("이 모델은 도구 사용을 지원하지 않아 파일을 읽거나 고치는 작업에는 맞지 않습니다.")
        Label("크기 고르기")
        if (f.variants.size > 1) Hint("같은 모델을 압축한 정도입니다. 클수록 정확하고 메모리를 더 씁니다.")
        val pick = chosen ?: f.variants.firstOrNull { it.recommended }?.id ?: f.variants.firstOrNull { it.fit == "ok" }?.id
        val short = f.variants.filter { it.recommended || it.installed || it.id == pick }.ifEmpty { f.variants }
        ListPanel { (if (all) f.variants else short).forEachIndexed { i, v ->
            if (i > 0) Line()
            Row2(v.label, listOfNotNull(bytes(v.bytes), "추천".takeIf { v.recommended }, "받음".takeIf { v.installed }, fitLabel(v.fit)).joinToString(", "), trailing = { RadioButton(v.id == pick, null) }) { chosen = v.id }
        } }
        if (!all && short.size < f.variants.size) TextButton({ all = true }) { Text("다른 크기 ${f.variants.size - short.size}개 보기") }
        if (f.variants.isEmpty()) Notice("이 모델에는 서버에서 실행할 수 있는 크기가 없습니다.")
        if (f.hidden > 0) Hint("서버 메모리보다 큰 ${f.hidden}개는 뺐습니다.")
        val v = f.variants.firstOrNull { it.id == pick }
        if (v?.fit == "busy") Notice("지금은 메모리가 부족합니다. 실행할 때 쓰지 않는 다른 모델을 내려 자리를 만들지만, 다른 프로그램이 쓰는 메모리는 직접 비워야 합니다.")
        if (draft != null) Notice("적용하지 않은 설정 변경이 있습니다. 먼저 적용하거나 버리세요.") { SoftButton("변경 검토", { nav.go(Screen.Review) }) }
        ErrorNotice(act)
        BigButton(if (v?.installed == true) "이미 받은 모델입니다" else "설치" + (v?.let { " (${bytes(it.bytes)})" } ?: ""), {
            act.run { session.mergeJob(session.requireApi().installModel(engine, source, id, v!!.id)); nav.popTo { it is Screen.Backend }; if (nav.top !is Screen.Backend) nav.replace(Screen.Backend(engine)) }
        }, enabled = online && v != null && !v.installed && v.fit != "no" && draft == null, busy = act.busy)
        Hint("서버가 직접 받으므로 휴대폰 데이터를 쓰지 않습니다. 앱을 닫아도 계속됩니다. 서버에 똑같은 파일이 이미 있으면 다시 받지 않고 그것을 씁니다.")
    }
}

/** 설치한 모델 하나와 그 프로파일들. [key] 는 서버의 모델 폴더이자 설정의 id 다. */
@Composable
fun ModelScreen(key: String) {
    val nav = LocalNav.current; val active = LocalProfile.current; val session = active.session; val doc = currentDoc(active)
    val adapters by session.adapters.collectAsStateWithLifecycle(); val conn by session.conn.collectAsStateWithLifecycle(); val online = conn is ConnState.Online
    val draft by active.draft.state.collectAsStateWithLifecycle(); val status = rememberStatuses(); val del = rememberAction()
    val files = rememberLoaded(online) { session.requireApi().models().firstOrNull { it.key == key } }
    var remove by remember { mutableStateOf(false) }; var removeBusy by remember { mutableStateOf(false) }
    val m = doc?.let { ConfigDoc.model(it, key) }
    if (m == null) { Page("모델") { Hint("삭제된 모델입니다.") }; return }
    val media = adapters.firstOrNull { it.id == m.str("engine") }?.media == true; val profiles = ConfigDoc.profilesOf(doc, key)
    fun delete(force: Boolean) = del.run {
        try { session.requireApi().removeModel(key, force); session.refreshConfig(); nav.back() } catch (e: RpcException.Remote) { if (e.kind == "busy" && !force) removeBusy = true else throw e }
    }
    Page(m.str("name") ?: key, bottom = { DraftBar() }, actions = { IconButton({ remove = true }, enabled = online && draft == null && !del.busy) { Icon(Ico.Delete, "모델 삭제") } }) {
        ConnBanner(active); ErrorNotice(del); if (del.busy) Waiting("지우는 중")
        Panel {
            Pair2("백엔드", engineName(m.str("engine"), adapters))
            files.value?.let { f -> Pair2("받은 곳", "${sourceName(f.source)}, ${f.id}"); Pair2("크기", bytes(f.bytes)) }
            m.int("max_context")?.let { Pair2("최대 컨텍스트", tokens(it)) }
            Pair2("기능", if (media) "이미지·영상 생성" else listOfNotNull("도구".takeIf { m.bool("tools") == true }, "이미지 보기".takeIf { m.bool("vision") == true }, "생각".takeIf { m.objects("thinking").size > 1 }).joinToString(", ").ifEmpty { "대화" })
        }
        Label("프로파일")
        Hint(if (media) "모든 세션이 이미지·영상 도구로 이 프로파일을 부릅니다." else "같은 모델을 어떤 조건으로 쓸지 정합니다. 세션과 서브에이전트에서 별명으로 고릅니다.")
        if (profiles.isNotEmpty()) ListPanel { profiles.forEachIndexed { i, p ->
            if (i > 0) Line()
            val id = p.str("id")!!
            Row2(p.str("name") ?: id, listOfNotNull(profileLine(doc, p), stateLabel(status.value?.firstOrNull { it.id == id }?.state).takeIf { !media }, "기본".takeIf { doc.str("default_profile_id") == id }).joinToString(", "), Ico.Settings) { nav.go(Screen.Profile(id)) }
        } }
        SoftButton("프로파일 추가", {
            val base = profiles.lastOrNull() ?: return@SoftButton
            val (_, id) = ConfigDoc.copyProfile(doc, base)
            active.draft.edit { d -> ConfigDoc.copyProfile(d, base).first }
            nav.go(Screen.Profile(id))
        }, Modifier.fillMaxWidth(), Ico.Add, enabled = profiles.isNotEmpty())
    }
    if (remove) Confirm("모델을 지울까요?", "모델 파일과 프로파일 ${profiles.size}개를 지웁니다. 다른 곳에서 함께 쓰는 파일은 남깁니다. 세션 기록은 남습니다.", "삭제", { delete(false) }, { remove = false }, danger = true)
    if (removeBusy) Confirm("진행 중인 작업이 있습니다", "지우면 이 모델을 쓰는 작업이 중단됩니다.", "중단하고 삭제", { delete(true) }, { removeBusy = false }, danger = true)
}
