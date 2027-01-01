package dev.tether.app.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tether.app.ActiveProfile
import dev.tether.app.BuildConfig
import dev.tether.app.ProfileForm
import dev.tether.app.appUpdateUrl
import dev.tether.app.canUpdate
import dev.tether.app.serverOutdated
import dev.tether.core.model.Project
import dev.tether.core.model.ThreadInfo
import dev.tether.core.ssh.SshException
import dev.tether.core.sync.*
import kotlinx.coroutines.withTimeoutOrNull

@Composable
fun ConnDot(state: ConnState) {
    val c = when (state) { is ConnState.Online -> LocalExtra.current.ok; is ConnState.Blocked -> MaterialTheme.colorScheme.error; ConnState.Offline -> MaterialTheme.colorScheme.outline; else -> Color(0xFFE0A030) }
    Box(Modifier.size(8.dp).clip(CircleShape).background(c))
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
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    when (e) {
                        is NotInstalledException -> SoftButton("서버 설치", { nav.go(Screen.Setup()) })
                        is ServerOutdatedException -> SoftButton("서버 업데이트", { nav.go(Screen.Setup()) })
                        is AppOutdatedException -> AppUpdateButton(e)
                        is SshException.AuthFailed -> SoftButton("공개키 등록", { active.profile?.let { p -> app.form = ProfileForm(p.id, p.name, p.host, p.port.toString(), p.user, p.keyId); nav.go(Screen.RegisterKey(p.keyId, true)) } })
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
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(Modifier.padding(start = 12.dp, top = 6.dp, bottom = 6.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Spinner(14.dp); Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) { Text(text, style = MaterialTheme.typography.bodySmall); if (detail != null) Hint(detail) }
            if (onRetry != null) TextButton(onRetry) { Text("지금 연결") }
        }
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
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                navigationIcon = { if (nav.stack.size > 1) IconButton({ nav.back() }) { Icon(Ico.Back, "SSH 연결 목록") } },
                title = {
                    Column {
                        Text(active.profile?.name ?: "Tether", style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Row(verticalAlignment = Alignment.CenterVertically) { ConnDot(conn); Spacer(Modifier.width(6.dp)); Hint(connLabel(conn)) }
                    }
                },
                actions = {
                    IconButton({ nav.go(Screen.Monitor) }) { Icon(Ico.Chart, "서버 상태") }
                    IconButton({ nav.go(Screen.Settings) }) { Icon(Ico.Settings, "설정") }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background))
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            Column(Modifier.padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp)) {
                ConnBanner(active)
                VersionNotice(active)
                if (conn is ConnState.Online) syncError?.let { Notice(it, error = true) { SoftButton("다시 읽기", { act.run { session.refreshAll() } }, busy = act.busy) } }
                ErrorNotice(act)
            }
            if (projects.isEmpty()) Empty("첫 워크스페이스를 만드세요", "워크스페이스는 서버의 폴더 하나입니다. 모델은 그 폴더에서 파일을 읽고 고칩니다.", "워크스페이스 만들기", conn is ConnState.Online) { nav.go(Screen.EditProject(null)) }
            else LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 32.dp)) {
                groups.forEach { (p, list) ->
                    val open = p.id !in closed
                    item(key = "w${p.id}") { WorkspaceRow(p, open, { closed = if (open) closed + p.id else closed - p.id }, { nav.go(Screen.EditProject(p.id)) }) { nav.go(Screen.NewChat(p.id)) } }
                    if (open) {
                        // 진행 중인 것은 접지 않는다
                        val shown = if (p.id in all) list else list.take(maxOf(FEW, list.count { it.active }))
                        items(shown, key = { it.id }) { t -> ThreadRow(t, pending.any { it.threadId == t.id && it.state != PendingState.ACCEPTED }, act) { nav.go(Screen.Chat(t.id)) } }
                        if (list.isEmpty()) item(key = "e${p.id}") { Hint(if (archived) "보관한 세션이 없습니다" else "아직 세션이 없습니다", Modifier.padding(start = 54.dp, bottom = 10.dp)) }
                        if (shown.size < list.size) item(key = "m${p.id}") { TextButton({ all = all + p.id }, Modifier.padding(start = 42.dp)) { Text("이전 세션 ${list.size - shown.size}개 더 보기") } }
                    }
                }
                item(key = "add") {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), Arrangement.spacedBy(4.dp)) {
                        SoftButton("워크스페이스 추가", { nav.go(Screen.EditProject(null)) }, Modifier.fillMaxWidth(), Ico.Add, enabled = conn is ConnState.Online)
                        if (archived || threads.any { it.archived }) TextButton({ archived = !archived }, Modifier.fillMaxWidth()) { Text(if (archived) "보관함 닫기" else "보관한 세션 보기") }
                    }
                }
            }
        }
    }
}

@Composable
private fun WorkspaceRow(p: Project, open: Boolean, onToggle: () -> Unit, onEdit: () -> Unit, onNew: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onToggle).padding(start = 16.dp, end = 6.dp, top = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Ico.Folder, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary); Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(p.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Hint(listOfNotNull(p.path, p.git?.branch?.let { it + if (p.git?.dirty == true) " (변경 있음)" else "" }).joinToString(", "))
        }
        Icon(if (open) Ico.Up else Ico.Down, if (open) "세션 접기" else "세션 펼치기", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.outline)
        IconButton(onEdit) { Icon(Ico.More, "${p.name} 설정", tint = MaterialTheme.colorScheme.onSurfaceVariant) }
        IconButton(onNew) { Icon(Ico.Add, "${p.name}에 새 세션", tint = MaterialTheme.colorScheme.primary) }
    }
}

@Composable
private fun Empty(title: String, text: String, button: String?, enabled: Boolean, onClick: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(32.dp), Arrangement.spacedBy(12.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        if (text.isNotEmpty()) Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        if (button != null) Button(onClick, enabled = enabled, shape = MaterialTheme.shapes.medium) { Text(button) }
    }
}

@Composable
private fun ThreadRow(t: ThreadInfo, unsent: Boolean, act: Action, onClick: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Box {
        Row(Modifier.fillMaxWidth().combinedClickable(onLongClick = { menu = true }, onClick = onClick).padding(start = 54.dp, end = 20.dp, top = 9.dp, bottom = 9.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(t.title?.ifBlank { null } ?: "새 세션", style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Hint(ago(t.updatedAt))
            }
            Spacer(Modifier.width(10.dp))
            when {
                unsent -> Badge("보내는 중", MaterialTheme.colorScheme.surfaceContainerHigh)
                t.state == "waiting_approval" -> Badge("승인 필요", MaterialTheme.colorScheme.tertiaryContainer)
                t.state == "running" -> CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            }
        }
        ThreadMenu(t, menu, { menu = false }, act, onGone = {})
    }
}
@Composable fun Badge(text: String, color: Color) = Surface(shape = CircleShape, color = color) { Text(text, Modifier.padding(horizontal = 10.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium) }

@Composable
fun ThreadMenu(t: ThreadInfo, open: Boolean, onDismiss: () -> Unit, act: Action, onGone: () -> Unit) {
    val session = LocalProfile.current.session
    var rename by remember { mutableStateOf(false) }; var remove by remember { mutableStateOf(false) }
    DropdownMenu(open, onDismiss) {
        DropdownMenuItem({ Text("이름 바꾸기") }, { onDismiss(); rename = true }, leadingIcon = { Icon(Ico.Edit, null) })
        DropdownMenuItem({ Text(if (t.archived) "보관 해제" else "보관") }, { onDismiss(); act.run { session.archiveThread(t.id, !t.archived) } }, leadingIcon = { Icon(Ico.Folder, null) })
        DropdownMenuItem({ Text("삭제") }, { onDismiss(); remove = true }, leadingIcon = { Icon(Ico.Delete, null) })
    }
    if (rename) {
        var title by remember { mutableStateOf(t.title.orEmpty()) }
        Confirm("세션 이름", "", "저장", { act.run { session.renameThread(t.id, title.trim()) } }, { rename = false }) { Field("이름", title, { title = it }) }
    }
    if (remove) Confirm("세션을 지울까요?", "서버에 있는 세션 기록까지 지웁니다. 워크스페이스 파일은 그대로 남습니다.", "삭제", { act.run { session.deleteThread(t.id); onGone() } }, { remove = false }, danger = true)
}
