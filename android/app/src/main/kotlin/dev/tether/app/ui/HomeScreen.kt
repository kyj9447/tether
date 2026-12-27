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
                        is SshException.HostKeyChanged, is SshException.KeyUnusable -> SoftButton("프로필 확인", { nav.go(Screen.Profiles) })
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

@Composable
fun HomeScreen() {
    val nav = LocalNav.current; val active = LocalProfile.current; val session = active.session
    val conn by session.conn.collectAsStateWithLifecycle()
    val threads by session.threads.collectAsStateWithLifecycle()
    val projects by session.projects.collectAsStateWithLifecycle()
    val pending by session.pending.collectAsStateWithLifecycle()
    val syncError by session.syncError.collectAsStateWithLifecycle()
    var filter by rememberSaveable { mutableStateOf<String?>(null) }
    var archived by rememberSaveable { mutableStateOf(false) }
    val act = rememberAction()
    if (filter != null && projects.isNotEmpty() && projects.none { it.id == filter }) filter = null
    // 진행 중인 대화가 맨 위에 온다.
    val shown = threads.filter { it.archived == archived && (filter == null || it.projectId == filter) }.sortedByDescending { it.active }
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
                title = {
                    Column(Modifier.clip(MaterialTheme.shapes.small).clickable { nav.go(Screen.Profiles) }.padding(4.dp)) {
                        Text(active.profile?.name ?: "Tether", style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Row(verticalAlignment = Alignment.CenterVertically) { ConnDot(conn); Spacer(Modifier.width(6.dp)); Hint(connLabel(conn)) }
                    }
                },
                actions = {
                    IconButton({ nav.go(Screen.Projects) }) { Icon(Ico.Folder, "프로젝트") }
                    IconButton({ nav.go(Screen.Settings) }) { Icon(Ico.Settings, "설정") }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background))
        },
        floatingActionButton = {
            if (projects.isNotEmpty()) ExtendedFloatingActionButton({ nav.go(Screen.NewChat(filter)) }, containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary) {
                Icon(Ico.Edit, null, Modifier.size(20.dp)); Spacer(Modifier.width(10.dp)); Text("새 대화")
            }
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            Column(Modifier.padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp)) {
                ConnBanner(active)
                VersionNotice(active)
                if (conn is ConnState.Online) syncError?.let { Notice(it, error = true) { SoftButton("다시 읽기", { act.run { session.refreshAll() } }, busy = act.busy) } }
                ErrorNotice(act)
            }
            if (threads.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 6.dp), Arrangement.spacedBy(8.dp)) {
                FilterChip(filter == null && !archived, { filter = null; archived = false }, { Text("전체") })
                projects.forEach { p -> FilterChip(filter == p.id, { filter = if (filter == p.id) null else p.id }, { Text(p.name) }) }
                FilterChip(archived, { archived = !archived }, { Text("보관함") })
            }
            when {
                projects.isEmpty() && threads.isEmpty() -> Empty("첫 프로젝트를 만드세요", "프로젝트는 서버의 폴더 하나입니다. 모델은 그 폴더에서 파일을 읽고 고칩니다.", "프로젝트 만들기", conn is ConnState.Online) { nav.go(Screen.EditProject(null)) }
                shown.isEmpty() -> Empty(if (archived) "보관한 대화가 없습니다" else "아직 대화가 없습니다", if (archived) "" else "새 대화를 시작하면 여기에 나타납니다.", null, false) {}
                else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 96.dp)) {
                    items(shown, key = { it.id }) { t ->
                        ThreadRow(t, projects.firstOrNull { it.id == t.projectId }?.name, pending.any { it.threadId == t.id && it.state != PendingState.ACCEPTED }, act) { nav.go(Screen.Chat(t.id)) }
                    }
                }
            }
        }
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
private fun ThreadRow(t: ThreadInfo, project: String?, unsent: Boolean, act: Action, onClick: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Box {
        Row(Modifier.fillMaxWidth().combinedClickable(onLongClick = { menu = true }, onClick = onClick).padding(horizontal = 20.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(t.title?.ifBlank { null } ?: "새 대화", style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Hint(listOfNotNull(project, ago(t.updatedAt).ifEmpty { null }).joinToString(", "))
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
        Confirm("대화 이름", "", "저장", { act.run { session.renameThread(t.id, title.trim()) } }, { rename = false }) { Field("이름", title, { title = it }) }
    }
    if (remove) Confirm("대화를 지울까요?", "서버에 있는 대화 기록까지 지웁니다. 프로젝트 파일은 그대로 남습니다.", "삭제", { act.run { session.deleteThread(t.id); onGone() } }, { remove = false }, danger = true)
}
