package dev.tether.app.ui

import dev.tether.design.*
import dev.tether.keys.KeysRoute
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tether.app.ActiveProfile
import dev.tether.app.BuildConfig
import dev.tether.app.ProfileForm
import dev.tether.app.appUpdateUrl
import dev.tether.app.canUpdate
import dev.tether.app.serverOutdated
import dev.tether.core.model.Project
import dev.tether.core.model.ThreadInfo
import dev.tether.ssh.SshException
import dev.tether.core.sync.*
import kotlinx.coroutines.withTimeoutOrNull

@Composable
fun ConnDot(state: ConnState) {
    val c = Tok.color
    // 채움 = 연결됨, 빈 원 = 끊김. 옆에 글이 함께 있다.
    val m = Modifier.size(Tok.size.dot).clip(Tok.shape.button)
    Box(when (state) { is ConnState.Online -> m.background(c.ink); is ConnState.Blocked -> m.background(c.error); ConnState.Offline -> m.border(Tok.stroke.strong, c.faint, Tok.shape.button); else -> m.background(c.faint) })
}
fun connLabel(s: ConnState) = when (s) { is ConnState.Online -> "연결됨"; is ConnState.Connecting -> "연결 중"; is ConnState.Waiting -> "다시 연결하는 중"; is ConnState.Blocked -> "연결 중단"; ConnState.Offline -> "연결 안 됨" }

/** 연결에 문제가 있을 때만 나타나는 띠. 작업이 서버에서 계속된다는 점을 알려 준다. */
@Composable
fun ConnBanner(active: ActiveProfile) {
    val s by active.session.conn.collectAsStateWithLifecycle()
    val app = LocalApp.current; val nav = LocalNav.current
    when (val c = s) {
        is ConnState.Blocked -> {
            val e = c.cause
            if (e is SshException.PassphraseNeeded) { PassphrasePanel(e.keyId) { active.session.connection.start() }; return }
            Notice(e.message.orEmpty(), error = true) {
                Row(horizontalArrangement = Arrangement.spacedBy(Tok.space.md)) {
                    when (e) {
                        is NotInstalledException -> SoftButton("서버 설치", { nav.go(Screen.Setup()) })
                        is ServerOutdatedException -> SoftButton("서버 업데이트", { nav.go(Screen.Setup()) })
                        is AppOutdatedException -> AppUpdateButton(e)
                        is SshException.AuthFailed -> SoftButton("키 관리에서 공개키 등록", { active.profile?.let { p -> nav.go(Screen.Keys(KeysRoute.Register(p.keyId))) } })
                        is SshException.HostKeyChanged, is SshException.KeyUnusable -> SoftButton("연결 확인", { nav.go(Screen.Connections) })
                        is SshException.HostKeyUnknown -> SoftButton("지문 확인", { nav.go(Screen.Setup()) })
                        else -> Unit
                    }
                    if (e !is SshException.HostKeyChanged && e !is SshException.HostKeyUnknown) SoftButton("다시 시도", { active.session.connection.start() })
                }
            }
        }
        is ConnState.Waiting -> StatusStrip("연결이 끊겼습니다. 서버의 작업은 계속됩니다.", c.error) { active.session.connection.start() }
        is ConnState.Connecting -> if (c.attempt > 1) StatusStrip("다시 연결하는 중…", null, null)
        ConnState.Offline -> StatusStrip("연결되지 않았습니다.", null) { active.session.connection.start() }
        is ConnState.Online -> Unit
    }
}

@Composable
fun AppUpdateButton(e: AppOutdatedException) {
    val context = ctx()
    appUpdateUrl(e.updateUrl)?.let { url -> SoftButton("앱 업데이트", { openLink(context, url) }, icon = Ico.Download) }
}

/** 서버가 앱보다 낮을 때의 안내. 연결과 작업은 그대로 쓸 수 있다. */
@Composable
fun VersionNotice(active: ActiveProfile) {
    val nav = LocalNav.current
    val link = (active.session.conn.collectAsStateWithLifecycle().value as? ConnState.Online)?.link ?: return
    if (!serverOutdated(link)) return
    val text = "서버 ${link.hello.serverVersion} 이 앱 ${BuildConfig.VERSION_NAME} 보다 낮습니다."
    if (link.canUpdate) Notice("$text 작업이 없을 때 서버가 스스로 업데이트합니다.")
    else Notice("$text 작업이 끝난 뒤 업데이트하세요.") { SoftButton("서버 업데이트", { nav.go(Screen.Setup()) }, icon = Ico.Download) }
}

@Composable
private fun StatusStrip(text: String, detail: String?, onRetry: (() -> Unit)?) {
    Row(Modifier.fillMaxWidth().heightIn(min = Tok.size.control), verticalAlignment = Alignment.CenterVertically) {
        Spinner(); Spacer(Modifier.width(Tok.space.md))
        Column(Modifier.weight(1f)) { Text(text, style = Tok.text.hint); if (detail != null) Hint(detail) }
        if (onRetry != null) TextBtn(onRetry) { Text("지금 연결") }
    }
}

private const val FEW = 5

/** 고른 연결의 워크스페이스들과 그 아래 세션들. */
@Composable
fun HomeScreen() {
    val nav = LocalNav.current; val active = LocalProfile.current; val session = active.session
    val conn by session.conn.collectAsStateWithLifecycle()
    val threads by session.threads.collectAsStateWithLifecycle()
    val projects by session.projects.collectAsStateWithLifecycle()
    val pending by session.pending.collectAsStateWithLifecycle()
    val syncError by session.syncError.collectAsStateWithLifecycle()
    var archived by rememberSaveable { mutableStateOf(false) }
    var closed by rememberSaveable { mutableStateOf(listOf<String>()) }; var all by rememberSaveable { mutableStateOf(listOf<String>()) }
    val act = rememberAction()
    // 진행 중인 세션이 맨 위에, 그것이 있는 워크스페이스도 위에 온다.
    val groups = projects.map { p -> p to threads.filter { it.projectId == p.id && it.archived == archived }.sortedByDescending { it.active } }
        .sortedWith(compareByDescending<Pair<Project, List<ThreadInfo>>> { it.second.any { t -> t.active } }.thenByDescending { it.second.maxOfOrNull { t -> t.updatedAt } ?: it.first.createdAt })
    LaunchedEffect(active) {
        if (!active.resumeArmed) return@LaunchedEffect
        // 다른 화면으로 가거나 오래 걸리면 포기한다. 보고 있던 것을 갑자기 바꾸지 않는다.
        val id = try { withTimeoutOrNull(15_000) { active.activeThread() } } finally { active.resumeArmed = false }
        if (id != null && nav.top == Screen.Home) nav.go(Screen.Chat(id))
    }

    Scaffold(
        containerColor = Tok.color.bg,
        topBar = {
            Header(active.profile?.name ?: "Tether", if (nav.stack.size > 1) ({ nav.back() }) else null, "SSH 연결 목록",
                sub = { Row(verticalAlignment = Alignment.CenterVertically) { ConnDot(conn); Spacer(Modifier.width(Tok.space.sm)); Hint(connLabel(conn)) } }) {
                IconBtn({ nav.go(Screen.Monitor) }) { Icon(Ico.Chart, "서버 상태") }
                IconBtn({ nav.go(Screen.Settings) }) { Icon(Ico.Settings, "설정") }
            }
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            Column(Modifier.padding(horizontal = Tok.space.xl, vertical = Tok.space.xs), Arrangement.spacedBy(Tok.space.md)) {
                ConnBanner(active)
                VersionNotice(active)
                if (conn is ConnState.Online) syncError?.let { Notice(it, error = true) { SoftButton("다시 읽기", { act.run { session.refreshAll() } }, busy = act.busy) } }
                ErrorNotice(act)
            }
            if (projects.isEmpty()) Empty("첫 워크스페이스를 만드세요", "워크스페이스는 서버의 폴더 하나입니다. 모델은 그 폴더에서 파일을 읽고 고칩니다.", "워크스페이스 만들기", conn is ConnState.Online) { nav.go(Screen.EditProject(null)) }
            else LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = Tok.space.xxxl)) {
                groups.forEach { (p, list) ->
                    val open = p.id !in closed
                    item(key = "w${p.id}") { WorkspaceRow(p, open, { closed = if (open) closed + p.id else closed - p.id }, { nav.go(Screen.EditProject(p.id)) }) { nav.go(Screen.NewChat(p.id)) } }
                    if (open) {
                        // 진행 중인 것은 접지 않는다
                        val shown = if (p.id in all) list else list.take(maxOf(FEW, list.count { it.active }))
                        items(shown, key = { it.id }) { t -> ThreadRow(t, pending.any { it.threadId == t.id && it.state != PendingState.ACCEPTED }, act) { nav.go(Screen.Chat(t.id)) } }
                        if (list.isEmpty()) item(key = "e${p.id}") { Hint(if (archived) "보관한 세션이 없습니다" else "아직 세션이 없습니다", Modifier.padding(start = Tok.size.indent, bottom = Tok.space.md)) }
                        if (shown.size < list.size) item(key = "m${p.id}") { TextBtn({ all = all + p.id }, Modifier.padding(start = Tok.size.indent - Tok.space.lg)) { Text("이전 세션 ${list.size - shown.size}개 더 보기") } }
                    }
                }
                item(key = "add") {
                    Column(Modifier.padding(horizontal = Tok.space.xl, vertical = Tok.space.lg), Arrangement.spacedBy(Tok.space.xs)) {
                        SoftButton("워크스페이스 추가", { nav.go(Screen.EditProject(null)) }, Modifier.fillMaxWidth(), Ico.Add, enabled = conn is ConnState.Online)
                        if (archived || threads.any { it.archived }) TextBtn({ archived = !archived }, Modifier.fillMaxWidth()) { Text(if (archived) "보관함 닫기" else "보관한 세션 보기") }
                    }
                }
            }
        }
    }
}

@Composable
private fun WorkspaceRow(p: Project, open: Boolean, onToggle: () -> Unit, onEdit: () -> Unit, onNew: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onToggle).padding(start = Tok.space.xl, end = Tok.space.sm, top = Tok.space.lg, bottom = Tok.space.xs), verticalAlignment = Alignment.CenterVertically) {
        Icon(Ico.Folder, null, Modifier.size(Tok.size.icon), tint = Tok.color.sub); Spacer(Modifier.width(Tok.space.lg))
        Column(Modifier.weight(1f)) {
            Text(p.name, style = Tok.text.heading, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Hint(listOfNotNull(p.path, p.git?.branch?.let { it + if (p.git?.dirty == true) " (변경 있음)" else "" }).joinToString(", "))
        }
        Icon(if (open) Ico.Up else Ico.Down, if (open) "세션 접기" else "세션 펼치기", Modifier.size(Tok.size.iconS), tint = Tok.color.faint)
        IconBtn(onEdit) { Icon(Ico.More, "${p.name} 설정", tint = Tok.color.sub) }
        IconBtn(onNew) { Icon(Ico.Add, "${p.name}에 새 세션", tint = Tok.color.ink) }
    }
}

@Composable
private fun Empty(title: String, text: String, button: String?, enabled: Boolean, onClick: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(Tok.space.xxxl), Arrangement.spacedBy(Tok.space.lg, Alignment.CenterVertically), Alignment.CenterHorizontally) {
        Text(title, style = Tok.text.heading)
        if (text.isNotEmpty()) Text(text, style = Tok.text.note, color = Tok.color.sub, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        if (button != null) FillBtn(onClick, enabled = enabled) { Text(button) }
    }
}

@Composable
private fun ThreadRow(t: ThreadInfo, unsent: Boolean, act: Action, onClick: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Box {
        Row(Modifier.fillMaxWidth().combinedClickable(onLongClick = { menu = true }, onClick = onClick).padding(start = Tok.size.indent, end = Tok.space.xl, top = Tok.space.md, bottom = Tok.space.md), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(t.title?.ifBlank { null } ?: "새 세션", style = Tok.text.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Hint(ago(t.updatedAt))
            }
            Spacer(Modifier.width(Tok.space.md))
            when {
                unsent -> Badge("보내는 중")
                t.state == "waiting_approval" -> Badge("승인 필요", strong = true)
                t.state == "running" -> Spinner()
            }
        }
        ThreadMenu(t, menu, { menu = false }, act, onGone = {})
    }
}

@Composable
fun ThreadMenu(t: ThreadInfo, open: Boolean, onDismiss: () -> Unit, act: Action, onGone: () -> Unit) {
    val session = LocalProfile.current.session
    var rename by remember { mutableStateOf(false) }; var remove by remember { mutableStateOf(false) }
    Menu(open, onDismiss) {
        DropdownMenuItem({ Text("이름 바꾸기") }, { onDismiss(); rename = true })
        DropdownMenuItem({ Text(if (t.archived) "보관 해제" else "보관") }, { onDismiss(); act.run { session.archiveThread(t.id, !t.archived) } })
        DropdownMenuItem({ Text("삭제") }, { onDismiss(); remove = true })
    }
    if (rename) {
        var title by remember { mutableStateOf(t.title.orEmpty()) }
        Confirm("세션 이름", "", "저장", { act.run { session.renameThread(t.id, title.trim()) } }, { rename = false }) { Field("이름", title, { title = it }) }
    }
    if (remove) Confirm("세션을 지울까요?", "서버에 있는 세션 기록까지 지웁니다. 워크스페이스 파일은 그대로 남습니다.", "삭제", { act.run { session.deleteThread(t.id); onGone() } }, { remove = false }, danger = true)
}
