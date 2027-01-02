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
import dev.tether.core.model.*
import dev.tether.core.rpc.RpcException
import dev.tether.core.sync.ConnState
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

fun sourceName(id: String) = when (id) { "huggingface" -> "Hugging Face"; "modelscope" -> "ModelScope"; else -> id }
private fun fitLabel(fit: String?) = when (fit) { "busy" -> "지금은 메모리 부족"; "slow" -> "느릴 수 있음"; "no" -> "메모리보다 큼"; else -> null }
@Composable private fun Waiting(text: String) = Row(verticalAlignment = Alignment.CenterVertically) { Spinner(); Spacer(Modifier.width(Tok.space.md)); Hint(text) }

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
                Column(Modifier.weight(1f)) { Text(j.title, style = Tok.text.subhead); Hint(j.step) }
                if (j.total > 0 && j.active) Hint("${bytes(j.done)} / ${bytes(j.total)}")
            }
            if (j.state == "running") { Progress(if (j.total > 0) j.done.toFloat() / j.total else null) }
            j.error?.let { Notice(it, error = true) }
            Row(horizontalArrangement = Arrangement.spacedBy(Tok.space.md)) {
                val online = conn is ConnState.Online && !act.busy
                if (!j.active) SoftButton("다시 시도", { act.run { active.session.mergeJob(active.session.requireApi().retryJob(j.id)) } }, icon = Ico.Refresh, enabled = online)
                TextBtn({ act.run { active.session.requireApi().cancelJob(j.id); active.session.refreshJobs() } }, enabled = online) { Text(if (j.active) "취소" else "목록에서 지우기") }
                if (j.log.isNotEmpty()) TextBtn({ log = !log }) { Text(if (log) "기록 닫기" else "기록") }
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
    Page("백엔드 추가", actions = { IconBtn({ engines.reload() }) { Icon(Ico.Refresh, "새로 고침") } }) {
        ConnBanner(active)
        host.value?.let { Hint("${it.hostname}: ${hostLine(it)}") }
        engines.error?.takeIf { online }?.let { Notice(it, error = true) }; ErrorNotice(act)
        JobsPanel()
        if (list == null) { if (engines.loading) Waiting("서버에서 쓸 수 있는 백엔드를 확인하는 중"); return@Page }
        val (ok, no) = list.partition { it.supported || it.installed != null || it.prepare }
        ok.forEach { e -> key(e.id) { Panel {
            var variant by remember { mutableStateOf<String?>(null) }
            val busy = jobs.any { it.active && it.kind == "engine" && it.params.str("engine") == e.id }
            Text(e.name, style = Tok.text.heading); Hint(e.description)
            e.warning?.let { Notice(it) }
            Hint("${e.source}, ${e.license}")
            PrepareHint(e)
            if (e.installed != null) SoftButton("설치됨, 관리하기", { nav.go(Screen.Backend(e.id)) }, icon = Ico.Check)
            else if (e.supported) {
                if (e.variants.size > 1) Choice("실행 방식", e.variants.map { it to variantLabel(it) + if (it == e.recommended) " (추천)" else "" }, variant ?: e.recommended, { variant = it })
                SoftButton("설치 (약 ${e.needGib} GB)", { act.run { session.mergeJob(session.requireApi().installEngine(e.id, variant)) } }, icon = Ico.Download, enabled = online && !busy && !act.busy, busy = busy)
            }
        } } }
        if (ok.isEmpty()) Notice("쓸 수 있는 백엔드 없음")
        if (no.isNotEmpty()) {
            TextBtn({ others = !others }) { Text(if (others) "쓸 수 없는 백엔드 접기" else "이 서버에서 쓸 수 없는 백엔드 ${no.size}개") }
            if (others) no.forEach { e -> Panel { Text(e.name, style = Tok.text.heading); Hint(e.description); e.reason?.let { Notice(it) } } }
        }
    }
}

/** 서버 관리자가 미리 해 둘 일이 남았다. 앱은 안내만 하고 권한을 바꾸지 않는다. */
@Composable
private fun PrepareHint(e: Engine) {
    if (!e.prepare) return
    val context = ctx()
    Notice(if (e.supported) "지금은 CPU 전용. GPU 는 서버 사전 준비 필요" else e.reason.orEmpty()) {
        SoftButton("서버 사전 준비 보기", { openLink(context, PREPARE_URL) })
    }
}
private const val PREPARE_URL = "https://github.com/kyj9447/tether#서버-사전-준비"
private fun variantLabel(v: String) = when { v == "vulkan" -> "GPU (Vulkan)"; v == "cuda" -> "NVIDIA GPU (CUDA)"; v.startsWith("cuda") -> "NVIDIA GPU (${v.uppercase()})"; v == "rocm" -> "AMD GPU (ROCm)"; v == "cpu" -> "CPU 만"; v == "podman" || v == "docker" -> "컨테이너 ($v)"; v == "npu" -> "NPU"; else -> v }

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
    Page(e?.name ?: engineName(id, adapters), bottom = { DraftBar() }, actions = { IconBtn({ remove = true }, enabled = online && e?.installed != null && e.models == 0 && !busy && !act.busy) { Icon(Ico.Delete, "백엔드 삭제") } }) {
        ConnBanner(active); ErrorNotice(act); engines.error?.takeIf { online }?.let { Notice(it, error = true) }
        JobsPanel()
        Label("모델")
        if (models.isEmpty()) Hint("설치한 모델 없음")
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
                        TextBtn({ act.run { session.mergeJob(session.requireApi().installModel(m.engine, m.source, m.id, m.variant)) } }, enabled = !act.busy) { Text(if (m.ready) "등록" else "이어받기") }
                        IconBtn({ drop = m }) { Icon(Ico.Delete, "삭제") }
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
            if (!e.supported && !e.prepare) e.reason?.let { Notice(it) }
            PrepareHint(e)
            if (e.supported && e.variants.size > 1) Choice("실행 방식", e.variants.map { it to variantLabel(it) + if (it == e.recommended) " (추천)" else "" }, variant ?: e.installed?.variant ?: e.recommended, { variant = it })
            val change = variant != null && variant != e.installed?.variant
            if (e.supported && (e.installed == null || e.outdated || change)) SoftButton(when { e.installed == null -> "설치 (약 ${e.needGib} GB)"; change -> "바꾸기"; else -> "업데이트" }, { act.run { session.mergeJob(session.requireApi().installEngine(e.id, variant)) } }, icon = Ico.Download, enabled = online && !busy && !act.busy, busy = busy)
            if (e.installed != null && e.models > 0) Hint("모델을 모두 지워야 삭제 가능")
            TextBtn({ openLink(context, e.homepage) }, contentPadding = Tok.pad.none) { Text("프로젝트 페이지") }
        }
    }
    if (remove) Confirm("'${e?.name}' 백엔드를 지울까요?", "", "삭제", { act.run { session.requireApi().removeEngine(id); nav.back() } }, { remove = false }, danger = true)
    drop?.let { m -> Confirm("받은 파일을 지울까요?", m.name, "삭제", { act.run { session.requireApi().removeModel(m.key, false); files.reload() } }, { drop = null }, danger = true) }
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
        Field("모델 찾기", query, { query = it }, placeholder = when (engine) { "llama_cpp" -> "예: qwen3.5 coder"; "sdcpp" -> "예: sdxl, flux, wan"; else -> "이름으로 거르기" }, trailing = { Icon(Ico.Search, null, Modifier.padding(end = Tok.space.md).size(Tok.size.iconS), tint = Tok.color.sub) })
        found.error?.let { Notice(it, error = true) { SoftButton("다시 시도", { found.reload() }) } }
        found.value?.warnings?.forEach { Notice(it) }
        if (found.loading) Waiting("배포처에서 이 서버에 맞는 모델을 찾는 중")
        val items = (found.value?.items.orEmpty() + extra).distinctBy { it.source to it.id }
        if (found.value != null && !found.loading && items.isEmpty()) Hint("맞는 모델 없음")
        if (items.isNotEmpty()) ListPanel { items.forEachIndexed { i, m ->
            if (i > 0) Line()
            Row2(m.name.ifBlank { m.id }, listOfNotNull(m.summary, sourceName(m.source), m.author.ifBlank { null }, m.params?.let(::paramCount), m.downloads?.let { "받은 횟수 ${count(it)}" }, fitLabel(m.fit), "동의 필요".takeIf { m.gated }, "도구 사용 안 됨".takeIf { m.tools == false }).joinToString(", ")) { nav.go(Screen.ModelFiles(engine, m.source, m.id)) }
        } }
        ErrorNotice(more)
        cursor?.let { c -> SoftButton("더 보기", { more.run { val p = session.requireApi().searchModels(engine, query.trim(), c); extra = extra + p.items; cursor = p.nextCursor } }, Modifier.fillMaxWidth(), busy = more.busy) }
    }
}
private fun count(n: Long) = when { n >= 100_000_000 -> "%.1f억".format(n / 1e8); n >= 10_000 -> "%.1f만".format(n / 1e4); else -> "$n" }

@Composable
fun ModelFilesScreen(engine: String, source: String, id: String) {
    val nav = LocalNav.current; val active = LocalProfile.current; val session = active.session; val context = ctx(); val act = rememberAction()
    val conn by session.conn.collectAsStateWithLifecycle(); val online = conn is ConnState.Online; val jobs by session.jobs.collectAsStateWithLifecycle()
    val adapters by session.adapters.collectAsStateWithLifecycle(); val draft by active.draft.state.collectAsStateWithLifecycle()
    var family by rememberSaveable { mutableStateOf<String?>(null) }; var edited by remember(family) { mutableStateOf<JsonObject?>(null) }
    val files = rememberLoaded(online, jobs.count { it.active }, family) { if (online) session.requireApi().modelFiles(engine, source, id, family = family) else null }
    var all by remember { mutableStateOf(false) }; var chosen by remember { mutableStateOf<String?>(null) }
    Page(id.substringAfterLast('/')) {
        ConnBanner(active)
        files.error?.let { Notice(it, error = true) { SoftButton("다시 시도", { files.reload() }) } }
        val f = files.value
        if (f == null) { if (files.loading) Waiting("파일을 확인하는 중"); return@Page }
        Panel {
            Pair2("백엔드", engineName(engine, adapters)); Pair2("받는 곳", sourceName(source)); Pair2("모델", id); f.summary?.let { Pair2("하는 일", it) }
            f.context?.let { Pair2("최대 컨텍스트", tokens(it)) }; f.license?.let { Pair2("라이선스", it) }
            f.url?.let { TextBtn({ openLink(context, it) }, contentPadding = Tok.pad.none) { Text("모델 설명 보기") } }
        }
        if (f.gated) Notice("${sourceName(source)} 이용 동의와 토큰 필요") { SoftButton("토큰 넣기", { nav.go(Screen.HfToken) }) }
        if (f.tools == false) Notice("도구 사용 미지원. 파일 작업 불가")
        Label("크기 고르기")
        val pick = chosen ?: f.variants.firstOrNull { it.recommended }?.id ?: f.variants.firstOrNull { it.fit == "ok" }?.id
        val short = f.variants.filter { it.recommended || it.installed || it.id == pick }.ifEmpty { f.variants }
        ListPanel { (if (all) f.variants else short).forEachIndexed { i, v ->
            if (i > 0) Line()
            Row2(v.label, listOfNotNull(bytes(v.bytes), "추천".takeIf { v.recommended }, "받음".takeIf { v.installed }, fitLabel(v.fit)).joinToString(", "), trailing = { Mark(v.id == pick) }) { chosen = v.id }
        } }
        if (!all && short.size < f.variants.size) TextBtn({ all = true }) { Text("다른 크기 ${f.variants.size - short.size}개 보기") }
        if (f.variants.isEmpty()) Notice("실행할 수 있는 크기 없음")
        if (f.hidden > 0) Hint("메모리보다 큰 ${f.hidden}개 제외")
        val v = f.variants.firstOrNull { it.id == pick }
        val free = f.families.isNotEmpty(); val old = v?.parts ?: JsonObject(emptyMap()); val parts = edited ?: old
        if (free || f.parts.isNotEmpty()) MediaSetup(f, parts, { family = it }, { edited = it })
        val rebuild = v?.installed == true && parts != old
        if (v?.fit == "slow") Notice("메모리 부족. 디스크에서 읽어 느릴 수 있음")
        if (v?.fit == "busy") Notice("지금은 메모리 부족. 다른 프로그램을 정리해야 할 수 있음")
        if (draft != null) Notice("적용 안 된 변경을 먼저 적용하거나 버리세요.") { SoftButton("변경 검토", { nav.go(Screen.Review) }) }
        ErrorNotice(act)
        BigButton(if (rebuild) "구성 바꾸기" else if (v?.installed == true) "설치됨" else "설치" + (v?.let { " (${bytes(it.bytes)})" } ?: ""), {
            act.run { session.mergeJob(session.requireApi().installModel(engine, source, id, v!!.id, f.family, parts.takeIf { f.parts.isNotEmpty() })); nav.popTo { it is Screen.Backend }; if (nav.top !is Screen.Backend) nav.replace(Screen.Backend(engine)) }
        }, enabled = online && v != null && (!v.installed || rebuild) && (!free || f.family != null) && v.fit != "no" && draft == null, busy = act.busy)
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
    if (m == null) { Page("모델") { Hint("삭제된 모델") }; return }
    val media = adapters.firstOrNull { it.id == m.str("engine") }?.media == true; val profiles = ConfigDoc.profilesOf(doc, key)
    fun delete(force: Boolean) = del.run {
        try { session.requireApi().removeModel(key, force); session.refreshConfig(); nav.back() } catch (e: RpcException.Remote) { if (e.kind == "busy" && !force) removeBusy = true else throw e }
    }
    Page(m.str("name") ?: key, bottom = { DraftBar() }, actions = { IconBtn({ remove = true }, enabled = online && draft == null && !del.busy) { Icon(Ico.Delete, "모델 삭제") } }) {
        ConnBanner(active); ErrorNotice(del); if (del.busy) Waiting("지우는 중")
        Panel {
            Pair2("백엔드", engineName(m.str("engine"), adapters))
            files.value?.let { f -> Pair2("받은 곳", "${sourceName(f.source)}, ${f.id}"); Pair2("크기", bytes(f.bytes)) }
            m.int("max_context")?.let { Pair2("최대 컨텍스트", tokens(it)) }
            Pair2("기능", if (media) adapters.flatMap { it.tasks }.filter { m.str("model") in it.models }.joinToString(", ") { it.label }.ifEmpty { "이미지·영상 생성" } else listOfNotNull("도구".takeIf { m.bool("tools") == true }, "이미지 보기".takeIf { m.bool("vision") == true }, "생각".takeIf { m.objects("thinking").size > 1 }).joinToString(", ").ifEmpty { "대화" })
        }
        Label("프로파일")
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
    if (remove) Confirm("모델을 지울까요?", "프로파일 ${profiles.size}개도 함께 삭제. 세션 기록은 유지", "삭제", { delete(false) }, { remove = false }, danger = true)
    if (removeBusy) Confirm("진행 중인 작업이 있습니다", "지우면 작업이 중단됩니다.", "중단하고 삭제", { delete(true) }, { removeBusy = false }, danger = true)
}
