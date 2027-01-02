package dev.tether.app.ui

import dev.tether.design.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tether.core.model.*
import dev.tether.core.sync.ConnState

private val POLICIES = listOf("ask" to "매번 물어보기", "auto_edit" to "파일 수정은 자동 승인", "full" to "모두 자동 승인")
fun policyLabel(p: String) = POLICIES.firstOrNull { it.first == p }?.second ?: p
private fun policyHelp(p: String, services: Boolean) = when (p) {
    "ask" -> "파일 수정과 명령 모두 승인 후 실행"
    "auto_edit" -> "명령만 승인 후 실행"
    else -> if (services) "확인 없이 실행" else "확인 없이 실행. 쓰기는 워크스페이스 안만"
}

@Composable
fun EditProjectScreen(id: String?) {
    val nav = LocalNav.current; val active = LocalProfile.current; val session = active.session; val act = rememberAction()
    val projects by session.projects.collectAsStateWithLifecycle(); val config by session.config.collectAsStateWithLifecycle()
    val old = projects.firstOrNull { it.id == id }
    if (id != null && old == null) { Page("워크스페이스") { Hint("삭제된 워크스페이스") }; return }
    var name by remember(id) { mutableStateOf(old?.name.orEmpty()) }
    var path by remember(id) { mutableStateOf(old?.path.orEmpty()) }
    var createDir by remember { mutableStateOf(false) }
    // 연결을 끊어도 혼자 끝까지 진행하는 것이 기본이다. 위험은 바로 아래 안내로 알린다.
    var policy by remember(id) { mutableStateOf(old?.approvalPolicy ?: "full") }
    var profile by remember(id) { mutableStateOf(old?.defaultProfileId) }
    var thinking by remember(id) { mutableStateOf(old?.defaultThinking) }
    var instructions by remember(id) { mutableStateOf(old?.instructions.orEmpty()) }
    var writePaths by remember(id) { mutableStateOf(old?.writePaths.orEmpty()) }; var addWrite by remember { mutableStateOf(false) }
    var services by remember(id) { mutableStateOf(old?.userServices ?: false) }
    var browse by remember { mutableStateOf(false) }; var remove by remember { mutableStateOf(false) }
    val doc = config?.document; val all = doc?.let(ConfigDoc::chat).orEmpty()

    Page(if (old == null) "워크스페이스 추가" else old.name, actions = { if (old != null) IconBtn({ remove = true }) { Icon(Ico.Delete, "삭제") } }) {
        ConnBanner(active)
        if (old == null) {
            Field("서버 폴더", path, { path = it }, placeholder = "/home/…", code = true, trailing = { IconBtn({ browse = true }) { Icon(Ico.Folder, "폴더 고르기") } })
            SoftButton("폴더 고르기", { browse = true }, Modifier.fillMaxWidth(), Ico.Folder)
            Toggle("폴더가 없으면 만들기", createDir, { createDir = it })
        } else { Hint(old.path); old.git?.let { Hint("Git: ${it.branch ?: "분리된 HEAD"}" + if (it.dirty) ", 저장 안 된 변경 있음" else "") } }
        Field("이름", name, { name = it }, placeholder = path.trimEnd('/').substringAfterLast('/').ifEmpty { "워크스페이스 이름" })
        Choice("승인 방식", POLICIES, policy, { policy = it }, policyHelp(policy, services))
        Choice("기본 프로파일", listOf("" to "서버 기본값") + all.map { it.str("id")!! to (it.str("name") ?: it.str("id")!!) }, profile ?: "", { profile = it.ifEmpty { null }; thinking = null })
        val levels = all.firstOrNull { it.str("id") == profile }?.let { ConfigDoc.thinking(doc!!, it) }.orEmpty()
        if (levels.size > 1) Choice("기본 thinking", listOf("" to "프로파일 기본값") + levels.map { it.str("id")!! to (it.str("label") ?: it.str("id")!!) }, thinking ?: "", { thinking = it.ifEmpty { null } })
        Label("추가 쓰기 폴더")
        writePaths.forEach { w -> Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(w, Modifier.weight(1f), style = Tok.text.code, maxLines = 2, overflow = TextOverflow.StartEllipsis)
            IconBtn({ writePaths = writePaths - w }) { Icon(Ico.Close, "$w 빼기") }
        } }
        SoftButton("폴더 추가", { addWrite = true }, Modifier.fillMaxWidth(), Ico.Folder)
        Toggle("사용자 서비스 접근", services, { services = it }, "systemctl --user. 켜면 워크스페이스 밖 쓰기를 막지 못함")
        Field("지침", instructions, { instructions = it }, lines = 4, maxLines = 12)
        ErrorNotice(act)
        BigButton(if (old == null) "추가" else "저장", { act.run {
            val api = session.requireApi()
            val label = name.trim().ifEmpty { path.trimEnd('/').substringAfterLast('/') }
            val base = old ?: api.createProject(label, path.trim(), createDir)
            val wanted = base.copy(name = label, approvalPolicy = policy, defaultProfileId = profile, defaultThinking = thinking, instructions = instructions, writePaths = writePaths, userServices = services)
            if (old != null || wanted != base) api.updateProject(wanted)
            session.refreshProjects()
            nav.back()
        } }, enabled = path.isNotBlank(), busy = act.busy)
    }
    if (browse) PathPicker(path.ifBlank { null }, dirs = true, { browse = false }) { path = it }
    if (addWrite) PathPicker(null, dirs = true, { addWrite = false }) { if (it !in writePaths) writePaths = writePaths + it }
    if (remove && old != null) Confirm("워크스페이스를 지울까요?", "세션 목록도 함께 삭제. 서버의 파일은 유지", "삭제", { act.run { session.requireApi().deleteProject(old.id); session.refreshProjects(); session.refreshThreads(); nav.back() } }, { remove = false }, danger = true)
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
        Surface(Modifier.fillMaxSize(), color = Tok.color.bg) {
            Column(Modifier.systemBarsPadding()) {
                Row(Modifier.fillMaxWidth().padding(Tok.space.xs), verticalAlignment = Alignment.CenterVertically) {
                    IconBtn(onDismiss) { Icon(Ico.Close, "닫기") }
                    Text(if (dirs) "폴더 고르기" else "파일 고르기", Modifier.weight(1f), style = Tok.text.heading)
                    TextBtn({ hidden = !hidden }) { Text(if (hidden) "숨김 파일 감추기" else "숨김 파일 보기") }
                }
                val l = dir.value
                Text(l?.path.orEmpty(), Modifier.padding(horizontal = Tok.space.xl, vertical = Tok.space.xs), style = Tok.text.code, maxLines = 2, overflow = TextOverflow.StartEllipsis)
                Box(Modifier.height(Tok.stroke.strong).fillMaxWidth()) { if (dir.loading) Progress(null) }
                dir.error?.let { Notice(it, error = true, Modifier.padding(Tok.space.lg)) }
                LazyColumn(Modifier.weight(1f)) {
                    if (l?.parent != null) item { EntryRow("상위 폴더", Ico.Up, null) { path = l.parent } }
                    items(l?.entries.orEmpty().filter { hidden || !it.name.startsWith(".") }.sortedWith(compareBy({ !it.isDir }, { it.name.lowercase() })), key = { it.path }) { e ->
                        val file = !e.isDir
                        EntryRow(e.name, if (file) Ico.File else Ico.Folder, if (file) bytes(e.size) else null, enabled = !(dirs && file)) { if (file) { onPick(e.path); onDismiss() } else path = e.path }
                    }
                    if (l?.truncated == true) item { Hint("일부만 표시", Modifier.padding(Tok.space.xl)) }
                }
                if (dirs) BigButton("이 폴더 선택", { l?.let { onPick(it.path); onDismiss() } }, Modifier.padding(Tok.space.xl), enabled = l != null)
            }
        }
    }
}

@Composable
private fun EntryRow(name: String, icon: androidx.compose.ui.graphics.vector.ImageVector, detail: String?, enabled: Boolean = true, onClick: () -> Unit) =
    Row(Modifier.fillMaxWidth().clickable(enabled, onClick = onClick).padding(horizontal = Tok.space.xl, vertical = Tok.space.lg), verticalAlignment = Alignment.CenterVertically) {
        val c = if (enabled) Tok.color.ink else Tok.color.faint
        Icon(icon, null, Modifier.size(Tok.size.icon), tint = c); Spacer(Modifier.width(Tok.space.lg))
        Text(name, Modifier.weight(1f), color = c, maxLines = 1, overflow = TextOverflow.Ellipsis); if (detail != null) Hint(detail)
    }
