package dev.tether.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tether.core.model.*
import dev.tether.core.sync.ConnState

@Composable
fun ProjectsScreen() {
    val nav = LocalNav.current; val active = LocalProfile.current
    val projects by active.session.projects.collectAsStateWithLifecycle()
    val conn by active.session.conn.collectAsStateWithLifecycle()
    Page("프로젝트") {
        ConnBanner(active)
        if (projects.isEmpty()) Hint("프로젝트가 없습니다. 서버의 폴더를 골라 추가하세요.")
        else ListPanel { projects.forEachIndexed { i, p ->
            if (i > 0) Line()
            Row2(p.name, p.path + "\n" + listOfNotNull(policyLabel(p.approvalPolicy), p.git?.branch?.let { "$it" + if (p.git?.dirty == true) " (변경 있음)" else "" }).joinToString(", "), Ico.Folder) { nav.go(Screen.EditProject(p.id)) }
        } }
        SoftButton("프로젝트 추가", { nav.go(Screen.EditProject(null)) }, Modifier.fillMaxWidth(), Ico.Add, enabled = conn is ConnState.Online)
    }
}

private val POLICIES = listOf("ask" to "매번 물어보기", "auto_edit" to "파일 수정은 자동 승인", "full" to "모두 자동 승인")
fun policyLabel(p: String) = POLICIES.firstOrNull { it.first == p }?.second ?: p
private fun policyHelp(p: String) = when (p) {
    "ask" -> "파일 쓰기, 고치기, 명령 실행 전에 항상 승인을 받습니다."
    "auto_edit" -> "프로젝트 안의 파일은 바로 고치고, 명령 실행만 승인을 받습니다."
    else -> "명령도 승인 없이 실행합니다. 명령은 서버 계정의 모든 권한을 가지므로 프로젝트 밖의 파일도 바꿀 수 있습니다."
}

@Composable
fun EditProjectScreen(id: String?) {
    val nav = LocalNav.current; val active = LocalProfile.current; val session = active.session; val act = rememberAction()
    val projects by session.projects.collectAsStateWithLifecycle(); val config by session.config.collectAsStateWithLifecycle()
    val old = projects.firstOrNull { it.id == id }
    if (id != null && old == null) { Page("프로젝트") { Hint("삭제된 프로젝트입니다.") }; return }
    var name by remember(id) { mutableStateOf(old?.name.orEmpty()) }
    var path by remember(id) { mutableStateOf(old?.path.orEmpty()) }
    var createDir by remember { mutableStateOf(false) }
    var policy by remember(id) { mutableStateOf(old?.approvalPolicy ?: "ask") }
    var model by remember(id) { mutableStateOf(old?.defaultCatalogId) }
    var effort by remember(id) { mutableStateOf(old?.defaultEffort) }
    var instructions by remember(id) { mutableStateOf(old?.instructions.orEmpty()) }
    var browse by remember { mutableStateOf(false) }; var remove by remember { mutableStateOf(false) }
    val catalog = config?.document?.let(ConfigDoc::catalog).orEmpty()

    Page(if (old == null) "프로젝트 추가" else old.name, actions = { if (old != null) IconButton({ remove = true }) { Icon(Ico.Delete, "삭제") } }) {
        ConnBanner(active)
        if (old == null) {
            Field("서버 폴더", path, { path = it }, placeholder = "/home/…", code = true, trailing = { IconButton({ browse = true }) { Icon(Ico.Folder, "폴더 고르기") } })
            SoftButton("폴더 고르기", { browse = true }, Modifier.fillMaxWidth(), Ico.Folder)
            Toggle("폴더가 없으면 만들기", createDir, { createDir = it })
        } else { Hint(old.path); old.git?.let { Hint("Git: ${it.branch ?: "분리된 HEAD"}" + if (it.dirty) ", 저장 안 된 변경 있음" else "") } }
        Field("이름", name, { name = it }, placeholder = path.trimEnd('/').substringAfterLast('/').ifEmpty { "프로젝트 이름" })
        Choice("승인 방식", POLICIES, policy, { policy = it }, policyHelp(policy))
        if (policy == "full") Notice("모델이 실행하는 모든 명령이 확인 없이 실행됩니다.")
        Choice("기본 모델", listOf("" to "서버 기본값") + catalog.map { it.str("id")!! to (it.str("name") ?: it.str("id")!!) }, model ?: "", { model = it.ifEmpty { null }; effort = null })
        val efforts = catalog.firstOrNull { it.str("id") == model }?.let(ConfigDoc::efforts).orEmpty()
        if (efforts.isNotEmpty()) Choice("기본 effort", listOf("" to "모델 기본값") + efforts.map { it.str("id")!! to (it.str("label") ?: it.str("id")!!) }, effort ?: "", { effort = it.ifEmpty { null } })
        Field("지침", instructions, { instructions = it }, lines = 4, maxLines = 12, help = "이 프로젝트의 모든 대화에 함께 전달합니다.")
        ErrorNotice(act)
        BigButton(if (old == null) "추가" else "저장", { act.run {
            val api = session.requireApi()
            val label = name.trim().ifEmpty { path.trimEnd('/').substringAfterLast('/') }
            val base = old ?: api.createProject(label, path.trim(), createDir)
            val wanted = base.copy(name = label, approvalPolicy = policy, defaultCatalogId = model, defaultEffort = effort, instructions = instructions)
            if (old != null || wanted != base) api.updateProject(wanted)
            session.refreshProjects()
            nav.back()
        } }, enabled = path.isNotBlank(), busy = act.busy)
    }
    if (browse) PathPicker(path.ifBlank { null }, dirs = true, { browse = false }) { path = it }
    if (remove && old != null) Confirm("프로젝트를 지울까요?", "Tether 의 프로젝트와 대화 목록에서만 지웁니다. 서버의 파일은 지우지 않습니다.", "삭제", { act.run { session.requireApi().deleteProject(old.id); session.refreshProjects(); session.refreshThreads(); nav.back() } }, { remove = false }, danger = true)
}

/** 서버 폴더 탐색기. [dirs] 면 폴더를, 아니면 파일을 고른다. */
@Composable
fun PathPicker(start: String?, dirs: Boolean, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    val active = LocalProfile.current
    var path by remember { mutableStateOf(if (dirs) start else start?.substringBeforeLast('/')?.ifEmpty { "/" }) }
    var hidden by remember { mutableStateOf(false) }
    val dir = remember { Loaded<FsListing>(null) }
    LaunchedEffect(path, dir.tick) {
        dir.loading = true
        try { dir.value = active.session.requireApi().listDir(path); dir.error = null }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { if (dir.value == null && path != null) path = null else dir.error = describe(e) } finally { dir.loading = false }
    }
    Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.systemBarsPadding()) {
                Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onDismiss) { Icon(Ico.Close, "닫기") }
                    Text(if (dirs) "폴더 고르기" else "파일 고르기", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TextButton({ hidden = !hidden }) { Text(if (hidden) "숨김 파일 감추기" else "숨김 파일 보기") }
                }
                val l = dir.value
                Text(l?.path.orEmpty(), Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = Mono, maxLines = 2, overflow = TextOverflow.StartEllipsis)
                Box(Modifier.height(3.dp).fillMaxWidth()) { if (dir.loading) LinearProgressIndicator(Modifier.fillMaxWidth()) }
                dir.error?.let { Notice(it, error = true, Modifier.padding(12.dp)) }
                LazyColumn(Modifier.weight(1f)) {
                    if (l?.parent != null) item { EntryRow("상위 폴더", Ico.Up, null) { path = l.parent } }
                    items(l?.entries.orEmpty().filter { hidden || !it.name.startsWith(".") }.sortedWith(compareBy({ !it.isDir }, { it.name.lowercase() })), key = { it.path }) { e ->
                        val file = !e.isDir
                        EntryRow(e.name, if (file) Ico.File else Ico.Folder, if (file) bytes(e.size) else null, enabled = !(dirs && file)) { if (file) { onPick(e.path); onDismiss() } else path = e.path }
                    }
                    if (l?.truncated == true) item { Hint("항목이 많아 일부만 표시합니다.", Modifier.padding(16.dp)) }
                }
                if (dirs) BigButton("이 폴더 선택", { l?.let { onPick(it.path); onDismiss() } }, Modifier.padding(16.dp), enabled = l != null)
            }
        }
    }
}

@Composable
private fun EntryRow(name: String, icon: androidx.compose.ui.graphics.vector.ImageVector, detail: String?, enabled: Boolean = true, onClick: () -> Unit) =
    Row(Modifier.fillMaxWidth().clickable(enabled, onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        val c = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline
        Icon(icon, null, Modifier.size(20.dp), tint = if (icon == Ico.Folder) MaterialTheme.colorScheme.primary else c); Spacer(Modifier.width(14.dp))
        Text(name, Modifier.weight(1f), color = c, maxLines = 1, overflow = TextOverflow.Ellipsis); if (detail != null) Hint(detail)
    }
