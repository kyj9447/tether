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

@Composable
fun ModelsScreen() {
    val nav = LocalNav.current; val active = LocalProfile.current; val session = active.session; val doc = currentDoc(active)
    val conn by session.conn.collectAsStateWithLifecycle(); val jobs by session.jobs.collectAsStateWithLifecycle()
    val adapters by session.adapters.collectAsStateWithLifecycle(); val status = rememberStatuses(); val act = rememberAction()
    val files = rememberLoaded(conn is ConnState.Online, jobs.count { it.active }) { session.requireApi().models() }
    var drop by remember { mutableStateOf<InstalledModel?>(null) }
    val list = doc?.let(ConfigDoc::catalog).orEmpty(); val ids = list.mapNotNull { it.str("id") }
    Page("모델", bottom = { DraftBar() }) {
        ConnBanner(active)
        if (list.isEmpty()) Hint("아직 받은 모델이 없습니다. 모델을 받으면 필요한 엔진까지 함께 설치하고 바로 대화할 수 있게 등록합니다.")
        BigButton("모델 받기", { nav.go(Screen.FindModel) }, enabled = conn is ConnState.Online)
        JobsPanel()
        if (list.isNotEmpty()) ListPanel { list.forEachIndexed { i, e ->
            if (i > 0) Line()
            val id = e.str("id")!!; val key = e.str("backend_id").orEmpty()
            val b = ConfigDoc.backend(doc!!, key)
            Row2(e.str("name") ?: id, listOfNotNull(engineName(b?.str("adapter"), adapters), stateLabel(status.value?.firstOrNull { it.id == key }?.state), "기본".takeIf { doc.str("default_catalog_id") == id }, "숨김".takeIf { e.bool("hidden") == true }).joinToString(", "), trailing = if (list.size < 2) null else ({
                Row {
                    IconButton({ active.draft.edit { ConfigDoc.reorder(it, ids.toMutableList().apply { add(i - 1, removeAt(i)) }) } }, enabled = i > 0) { Icon(Ico.Up, "위로") }
                    IconButton({ active.draft.edit { ConfigDoc.reorder(it, ids.toMutableList().apply { add(i + 1, removeAt(i)) }) } }, enabled = i < list.size - 1) { Icon(Ico.Down, "아래로") }
                }
            })) { nav.go(Screen.Model(key)) }
        } }
        // 받다가 그만두었거나 설정에서 빠진 파일. 디스크를 차지하므로 숨기지 않는다.
        val stray = files.value.orEmpty().filter { m -> (!m.ready || m.catalogId == null) && jobs.none { it.active && it.params.str("id") == m.id && it.params.str("variant") == m.variant } }
        if (stray.isNotEmpty()) {
            Label("등록되지 않은 파일")
            ErrorNotice(act)
            ListPanel { stray.forEachIndexed { i, m ->
                if (i > 0) Line()
                Row2(m.name, if (m.ready) "${engineName(m.engine, adapters)}, ${bytes(m.bytes)}" else "다 받지 않음, ${engineName(m.engine, adapters)}", trailing = {
                    Row {
                        TextButton({ act.run { session.mergeJob(session.requireApi().installModel(m.engine, m.id, m.variant)) } }, enabled = !act.busy) { Text(if (m.ready) "등록" else "이어받기") }
                        IconButton({ drop = m }) { Icon(Ico.Delete, "삭제") }
                    }
                })
            } }
        }
    }
    drop?.let { m -> Confirm("받은 파일을 지울까요?", "${m.name} 의 파일을 서버에서 지웁니다.", "삭제", { act.run { session.requireApi().removeModel(m.key, false); files.reload() } }, { drop = null }, danger = true) }
}

@Composable
fun FindModelScreen() {
    val nav = LocalNav.current; val active = LocalProfile.current; val session = active.session
    val conn by session.conn.collectAsStateWithLifecycle(); val online = conn is ConnState.Online
    val jobs by session.jobs.collectAsStateWithLifecycle()
    val engines = rememberLoaded(online, jobs.count { it.active && it.kind == "engine" }) { session.requireApi().engines() }
    var engine by rememberSaveable { mutableStateOf("llama_cpp") }; var query by rememberSaveable { mutableStateOf("") }
    val more = rememberAction(); val act = rememberAction()
    var extra by remember(engine, query) { mutableStateOf<List<FoundModel>>(emptyList()) }; var cursor by remember(engine, query) { mutableStateOf<String?>(null) }
    val chosen = engines.value?.firstOrNull { it.id == engine }
    // SnowLLM 은 설치된 패키지 안에 지원 목록이 들어 있다
    val blocked = chosen != null && (!chosen.supported || (engine == "snowllm" && chosen.installed == null))
    val found = rememberLoaded(online, engine, query, blocked, engines.value == null) {
        if (!online || blocked || engines.value == null) null else { if (query.isNotEmpty()) delay(450); session.requireApi().searchModels(engine, query.trim(), null).also { cursor = it.nextCursor; extra = emptyList() } }
    }
    Page("모델 받기") {
        ConnBanner(active)
        engines.error?.takeIf { online }?.let { Notice(it, error = true) }
        val list = engines.value
        if (list == null) { if (online && engines.error == null) Row(verticalAlignment = Alignment.CenterVertically) { Spinner(); Spacer(Modifier.width(10.dp)); Hint("서버가 쓸 수 있는 엔진을 확인하는 중") }; return@Page }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { list.forEach { e -> FilterChip(e.id == engine, { engine = e.id }, { Text(e.name) }) } }
        chosen?.let { e -> Hint(e.description + if (e.supported && e.installed == null) ". 모델을 받을 때 엔진도 설치합니다." else ".") }
        if (chosen != null && !chosen.supported) { Notice(listOfNotNull("이 서버에서는 쓸 수 없습니다. ${chosen.reason.orEmpty()}", chosen.hint).joinToString("\n")); return@Page }
        if (blocked) {
            val running = jobs.any { it.active && it.params.str("engine") == engine }
            Notice("${chosen!!.name} 은 엔진을 먼저 설치해야 지원하는 모델을 볼 수 있습니다. 약 ${chosen.needGib} GB 가 필요합니다.")
            ErrorNotice(act)
            if (!running) BigButton("엔진 설치", { act.run { session.mergeJob(session.requireApi().installEngine(engine)) } }, busy = act.busy, enabled = online)
            JobsPanel(); return@Page
        }
        Field("Hugging Face 에서 찾기", query, { query = it }, placeholder = if (engine == "llama_cpp") "예: qwen3.5 coder" else "이름으로 거르기", trailing = { Icon(Ico.Search, null) })
        found.error?.let { Notice(it, error = true) { SoftButton("다시 시도", { found.reload() }) } }
        if (found.loading) Row(verticalAlignment = Alignment.CenterVertically) { Spinner(); Spacer(Modifier.width(10.dp)); Hint("찾는 중") }
        val items = (found.value?.items.orEmpty() + extra).distinctBy { it.id }
        if (found.value != null && !found.loading && items.isEmpty()) Hint("찾는 모델이 없습니다. 다른 이름으로 찾아보세요.")
        if (items.isNotEmpty()) ListPanel { items.forEachIndexed { i, m ->
            if (i > 0) Line()
            Row2(m.name.ifBlank { m.id }, listOfNotNull(m.author.ifBlank { null }, m.downloads?.let { "받은 횟수 ${count(it)}" }, "동의 필요".takeIf { m.gated }, "도구 사용 안 됨".takeIf { m.tools == false }).joinToString(", ")) { nav.go(Screen.ModelFiles(engine, m.id)) }
        } }
        ErrorNotice(more)
        cursor?.let { c -> SoftButton("더 보기", { more.run { val p = session.requireApi().searchModels(engine, query.trim(), c); extra = extra + p.items; cursor = p.nextCursor } }, Modifier.fillMaxWidth(), busy = more.busy) }
    }
}
private fun count(n: Long) = when { n >= 100_000_000 -> "%.1f억".format(n / 1e8); n >= 10_000 -> "%.1f만".format(n / 1e4); else -> "$n" }

@Composable
fun ModelFilesScreen(engine: String, id: String) {
    val nav = LocalNav.current; val active = LocalProfile.current; val session = active.session; val context = ctx(); val act = rememberAction()
    val conn by session.conn.collectAsStateWithLifecycle(); val online = conn is ConnState.Online; val jobs by session.jobs.collectAsStateWithLifecycle()
    val adapters by session.adapters.collectAsStateWithLifecycle(); val draft by active.draft.state.collectAsStateWithLifecycle()
    val files = rememberLoaded(online, jobs.count { it.active }) { if (online) session.requireApi().modelFiles(engine, id) else null }
    var all by remember { mutableStateOf(false) }; var chosen by remember { mutableStateOf<String?>(null) }
    Page(id.substringAfterLast('/')) {
        ConnBanner(active)
        files.error?.let { Notice(it, error = true) { SoftButton("다시 시도", { files.reload() }) } }
        val f = files.value
        if (f == null) { if (files.loading) Row(verticalAlignment = Alignment.CenterVertically) { Spinner(); Spacer(Modifier.width(10.dp)); Hint("파일을 확인하는 중") }; return@Page }
        Panel {
            Pair2("엔진", engineName(engine, adapters)); Pair2("출처", if (f.url != null) f.url!!.removePrefix("https://") else id)
            f.context?.let { Pair2("최대 컨텍스트", tokens(it)) }; f.license?.let { Pair2("라이선스", it) }
            f.url?.let { TextButton({ openLink(context, it) }, contentPadding = PaddingValues(0.dp)) { Text("모델 설명 보기") } }
        }
        if (f.gated) Notice("이용 동의가 필요한 모델입니다. Hugging Face 에서 동의하고 토큰을 저장해야 받을 수 있습니다.") { SoftButton("토큰 넣기", { nav.go(Screen.HfToken) }) }
        if (f.tools == false) Notice("이 모델은 도구 사용을 지원하지 않아 파일을 읽거나 고치는 작업에는 맞지 않습니다.")
        Label("크기 고르기")
        if (f.variants.size > 1) Hint("같은 모델을 압축한 정도입니다. 클수록 정확하고 메모리를 더 씁니다.")
        val pick = chosen ?: f.variants.firstOrNull { it.recommended }?.id ?: f.variants.firstOrNull { it.fit == "ok" }?.id
        val short = f.variants.filter { it.recommended || it.installed || it.id == pick }.ifEmpty { f.variants }
        ListPanel { (if (all) f.variants else short).forEachIndexed { i, v ->
            if (i > 0) Line()
            val fit = when (v.fit) { "ok" -> null; "busy" -> "지금은 메모리가 부족함"; else -> "이 서버의 메모리보다 큼" }
            Row2(v.label, listOfNotNull(bytes(v.bytes), "추천".takeIf { v.recommended }, "받음".takeIf { v.installed }, fit).joinToString(", "), trailing = { RadioButton(v.id == pick, null) }) { chosen = v.id }
        } }
        if (!all && short.size < f.variants.size) TextButton({ all = true }) { Text("다른 크기 ${f.variants.size - short.size}개 보기") }
        val v = f.variants.firstOrNull { it.id == pick }
        if (v?.fit == "busy") Notice("받을 수는 있지만 실행하려면 서버에서 다른 프로그램이 쓰는 메모리를 비워야 합니다.")
        if (v?.fit == "no") Notice("서버 메모리보다 커서 실행할 수 없습니다. 더 작은 것을 고르세요.", error = true)
        if (draft != null) Notice("적용하지 않은 설정 변경이 있습니다. 먼저 적용하거나 버리세요.") { SoftButton("변경 검토", { nav.go(Screen.Review) }) }
        ErrorNotice(act)
        BigButton(if (v?.installed == true) "이미 받은 모델입니다" else "서버에 받기" + (v?.let { " (${bytes(it.bytes)})" } ?: ""), {
            act.run { session.mergeJob(session.requireApi().installModel(engine, id, v!!.id)); nav.popTo { it is Screen.Models }; if (nav.top != Screen.Models) nav.replace(Screen.Models) }
        }, enabled = online && v != null && !v.installed && v.fit != "no" && draft == null, busy = act.busy)
        Hint("서버가 직접 받으므로 휴대폰 데이터를 쓰지 않습니다. 앱을 닫아도 계속됩니다.")
    }
}

/** 받은 모델 하나: 상태, 시험, 설정, 삭제. [key] 는 서버의 모델 폴더이자 백엔드 id 다. */
@Composable
fun ModelScreen(key: String) {
    val nav = LocalNav.current; val active = LocalProfile.current; val session = active.session; val doc = currentDoc(active)
    val adapters by session.adapters.collectAsStateWithLifecycle(); val conn by session.conn.collectAsStateWithLifecycle(); val server by session.config.collectAsStateWithLifecycle()
    val draft by active.draft.state.collectAsStateWithLifecycle()
    val status = rememberStatuses(); val act = rememberAction(); val test = rememberAction(); val del = rememberAction()
    val b = doc?.let { ConfigDoc.backend(it, key) }
    if (b == null) { Page("모델") { Hint("삭제된 모델입니다.") }; return }
    val st = status.value?.firstOrNull { it.id == key }; val online = conn is ConnState.Online
    val entries = ConfigDoc.catalog(doc).filter { it.str("backend_id") == key }
    var result by remember { mutableStateOf<TestResult?>(null) }; var stopBusy by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf(false) }; var removeBusy by remember { mutableStateOf(false) }; var showLogs by remember { mutableStateOf(false) }
    fun stop(force: Boolean) = act.run { try { session.requireApi().backendStop(key, force) } catch (e: RpcException.Remote) { if (e.kind == "busy") stopBusy = true else throw e }; status.reload() }
    fun delete(force: Boolean) = del.run {
        try { session.requireApi().removeModel(key, force); session.refreshConfig(); nav.popTo { it is Screen.Models } } catch (e: RpcException.Remote) { if (e.kind == "busy" && !force) removeBusy = true else throw e }
    }

    Page(b.str("name") ?: key, bottom = { DraftBar() }, actions = { IconButton({ remove = true }, enabled = online && draft == null && !del.busy) { Icon(Ico.Delete, "모델 삭제") } }) {
        ConnBanner(active)
        ErrorNotice(del); if (del.busy) Row(verticalAlignment = Alignment.CenterVertically) { Spinner(); Spacer(Modifier.width(10.dp)); Hint("지우는 중") }
        if (server?.document?.let { ConfigDoc.backend(it, key) } != b) Notice("바꾼 설정이 아직 적용되지 않았습니다. 시작과 시험은 적용된 설정으로 합니다.")
        if (server?.pendingRestart.orEmpty().contains(key)) Notice("모델을 껐다 켜야 적용되는 변경이 있습니다.")
        Panel {
            Pair2("엔진", engineName(b.str("adapter"), adapters)); Pair2("상태", stateLabel(st?.state) + (st?.since?.takeIf { it > 0 }?.let { " (${ago(it)})" } ?: ""))
            if ((st?.activeTurns ?: 0) > 0) Pair2("진행 중", "작업 ${st!!.activeTurns}개")
            st?.error?.let { Notice(it, error = true) }
            val running = st?.state in listOf("ready", "starting")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SoftButton("시작", { act.run { session.requireApi().backendStart(key); status.reload() } }, Modifier.weight(1f), enabled = online && !running, busy = act.busy && !running)
                SoftButton("중지", { stop(false) }, Modifier.weight(1f), enabled = online && running && !act.busy)
            }
            ErrorNotice(act)
            Hint("꺼져 있어도 대화를 보내면 자동으로 켜집니다. 중지하면 메모리를 비웁니다.")
        }
        Panel {
            BigButton("응답 시험", { test.run {
                result = null
                val api = session.requireApi(); api.backendStart(key); status.reload()
                // 큰 모델은 읽는 데 몇 분 걸린다
                while (true) { val s = api.backendStatus().firstOrNull { it.id == key }; if (s?.state != "starting") break; delay(1_000) }
                result = api.backendTest(key, server?.document?.let(ConfigDoc::catalog)?.firstOrNull { it.str("backend_id") == key }?.str("id"), "inference"); status.reload()
            } }, enabled = online, busy = test.busy)
            if (test.busy) Hint(if (st?.state == "starting") "모델을 메모리에 올리는 중" else "시험하는 중")
            ErrorNotice(test)
            result?.steps?.forEach { s ->
                Row { Icon(if (s.ok) Ico.Check else Ico.Close, if (s.ok) "성공" else "실패", Modifier.size(18.dp), tint = if (s.ok) LocalExtra.current.ok else MaterialTheme.colorScheme.error); Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) { Text(when (s.name) { "config" -> "설정 검사"; "connect" -> "연결"; "inference" -> "실제 응답"; else -> s.name }, style = MaterialTheme.typography.bodyMedium); s.detail?.ifBlank { null }?.let { Hint(it) } }; Hint(duration(s.elapsedMs)) }
            }
        }
        Label("설정")
        ListPanel {
            entries.forEach { e -> Row2(if (entries.size > 1) "대화 설정: ${e.str("name")}" else "대화 설정", "생각 강도, 컨텍스트 한도, 샘플링, 지침", Ico.Edit) { nav.go(Screen.EditEntry(e.str("id")!!)) }; Line() }
            Row2("엔진 설정", "슬롯 수, 슬롯당 컨텍스트, 자동 종료", Ico.Settings) { nav.go(Screen.EditBackend(key)) }
        }
        entries.lastOrNull()?.let { e -> SoftButton("다른 대화 설정 추가", {
            val nid = ConfigDoc.uniqueId(e.str("id") ?: "model", ConfigDoc.catalog(doc).mapNotNull { it.str("id") })
            active.draft.edit { d -> ConfigDoc.putEntry(d, null, e.with("id", JsonPrimitive(nid)).with("name", JsonPrimitive("${e.str("name")} 2")).with("order", JsonPrimitive(ConfigDoc.catalog(d).size))) }
            nav.go(Screen.EditEntry(nid))
        }, Modifier.fillMaxWidth(), Ico.Add) }
        SoftButton(if (showLogs) "로그 닫기" else "로그 보기", { showLogs = !showLogs }, Modifier.fillMaxWidth(), Ico.Terminal, enabled = online)
        if (showLogs) {
            val logs = rememberLoaded(key) { session.requireApi().backendLogs(key) }
            logs.error?.let { Notice(it, error = true) }
            logs.value?.let { l -> if (l.isEmpty()) Hint("로그가 없습니다.") else SelectionContainer { CodeBox(l.takeLast(200).joinToString("\n") { it.take(1000) }, wrap = false) } }
            TextButton({ logs.reload() }) { Text("새로 고침") }
        }
    }
    if (stopBusy) Confirm("진행 중인 작업이 있습니다", "중지하면 진행 중인 작업이 실패합니다.", "강제 중지", { stop(true) }, { stopBusy = false }, danger = true)
    if (remove) Confirm("모델을 지울까요?", "서버에서 모델 파일과 설정을 지웁니다. 다시 쓰려면 새로 받아야 합니다. 대화 기록은 남습니다.", "삭제", { delete(false) }, { remove = false }, danger = true)
    if (removeBusy) Confirm("진행 중인 작업이 있습니다", "지우면 이 모델을 쓰는 작업이 중단됩니다.", "중단하고 삭제", { delete(true) }, { removeBusy = false }, danger = true)
}

@Composable
fun EnginesScreen() {
    val active = LocalProfile.current; val session = active.session; val context = ctx(); val act = rememberAction()
    val conn by session.conn.collectAsStateWithLifecycle(); val online = conn is ConnState.Online; val jobs by session.jobs.collectAsStateWithLifecycle()
    val engines = rememberLoaded(online, jobs.count { it.active }) { session.requireApi().engines() }
    // 작업이 끝나 다시 읽는 동안 화면이 비지 않게 한다
    var last by remember { mutableStateOf<List<Engine>?>(null) }; engines.value?.let { last = it }
    var remove by remember { mutableStateOf<Engine?>(null) }
    Page("모델 엔진", actions = { IconButton({ engines.reload() }) { Icon(Ico.Refresh, "새로 고침") } }) {
        ConnBanner(active)
        Hint("모델을 실행하는 프로그램입니다. 서버의 사용자 폴더에 설치하며 관리자 권한은 쓰지 않습니다.")
        engines.error?.takeIf { online }?.let { Notice(it, error = true) }; ErrorNotice(act)
        JobsPanel()
        if (last == null && engines.loading) Row(verticalAlignment = Alignment.CenterVertically) { Spinner(); Spacer(Modifier.width(10.dp)); Hint("서버를 확인하는 중") }
        last?.forEach { e -> key(e.id) { Panel {
            var variant by remember { mutableStateOf<String?>(null) }
            val busy = jobs.any { it.active && it.params.str("engine") == e.id }
            Text(e.name, style = MaterialTheme.typography.titleMedium); Hint(e.description)
            Pair2("상태", when { e.installed != null -> "${e.installed!!.version} 설치됨 (${e.installed!!.variant})"; e.supported -> "설치 안 됨"; else -> "이 서버에서 쓸 수 없음" })
            if (e.outdated) Pair2("새 버전", e.latest!!)
            Pair2("받는 곳", e.source); Pair2("라이선스", e.license)
            if (e.models > 0) Pair2("모델", "${e.models}개")
            if (!e.supported) e.reason?.let { Notice(it) }; e.hint?.let { Hint(it) }
            if (e.supported && e.variants.size > 1) Choice("실행 방식", e.variants.map { it to variantLabel(it) + if (it == e.recommended) " (추천)" else "" }, variant ?: e.installed?.variant ?: e.recommended, { variant = it })
            val change = variant != null && variant != e.installed?.variant
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (e.supported && (e.installed == null || e.outdated || change)) SoftButton(when { e.installed == null -> "설치 (약 ${e.needGib} GB)"; change -> "바꾸기"; else -> "업데이트" }, { act.run { session.mergeJob(session.requireApi().installEngine(e.id, variant)) } }, icon = Ico.Download, enabled = online && !busy && !act.busy, busy = busy)
                if (e.installed != null) SoftButton("삭제", { remove = e }, enabled = online && !busy && !act.busy && e.models == 0)
            }
            if (e.installed != null && e.models > 0) Hint("이 엔진을 쓰는 모델을 모두 지워야 엔진을 지울 수 있습니다.")
            TextButton({ openLink(context, e.homepage) }, contentPadding = PaddingValues(0.dp)) { Text("프로젝트 페이지") }
        } } }
    }
    remove?.let { e -> Confirm("${e.name} 을 지울까요?", "엔진 파일만 지웁니다. 필요하면 다시 설치할 수 있습니다.", "삭제", { act.run { session.requireApi().removeEngine(e.id); engines.reload() } }, { remove = null }, danger = true) }
}
private fun variantLabel(v: String) = when { v == "vulkan" -> "GPU (Vulkan)"; v.startsWith("cuda") -> "NVIDIA GPU (${v.uppercase()})"; v == "rocm" -> "AMD GPU (ROCm)"; v == "cpu" -> "CPU 만"; else -> v }
