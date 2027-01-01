package dev.tether.app.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tether.core.image.ImagePaths
import dev.tether.core.model.*
import dev.tether.core.rpc.RpcException
import dev.tether.core.sync.*
import dev.tether.core.text.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** LazyColumn 한 칸. 긴 답변을 블록마다 나눠야 보이는 부분만 그리고, 자라는 글이 위로 밀리지 않는다. */
sealed interface ChatRow {
    val key: String
    data class User(override val key: String, val text: String, val pending: PendingTurn?) : ChatRow
    data class Block(override val key: String, val block: MdBlock) : ChatRow
    data class MessageEnd(override val key: String, val text: String, val images: List<String>) : ChatRow
    data class Thinking(override val key: String, val item: TimelineItem.Reasoning) : ChatRow
    data class Tool(override val key: String, val item: TimelineItem.Tool, val images: List<String>) : ChatRow
    data class Compacted(override val key: String, val before: Long, val after: Long) : ChatRow
    data class End(override val key: String, val item: TimelineItem.TurnEnd) : ChatRow
    data class Working(override val key: String) : ChatRow
}

class RowBuilder(private val projectPath: String?) {
    private val cache = HashMap<String, Pair<TimelineItem, List<ChatRow>>>()

    fun build(view: ThreadView, pending: List<PendingTurn>): List<ChatRow> {
        val out = ArrayList<ChatRow>()
        for (it in view.items) {
            val hit = cache[it.key]
            out += if (hit != null && hit.first == it) hit.second else rows(it).also { r -> cache[it.key] = it to r }
        }
        val seen = view.items.mapNotNull { (it as? TimelineItem.User)?.clientId }.toSet()
        pending.filter { it.clientId !in seen }.forEach { out += ChatRow.User("p${it.clientId}", it.text, it) }
        val last = view.items.lastOrNull()
        if (view.activeTurn != null && !(last is TimelineItem.Assistant && !last.done) && !(last is TimelineItem.Reasoning && !last.done) && !(last is TimelineItem.Tool && (last.running || last.approval?.open == true)))
            out += ChatRow.Working("working")
        return out.asReversed().toList()
    }

    private fun rows(it: TimelineItem): List<ChatRow> = when (it) {
        is TimelineItem.User -> listOf(ChatRow.User(it.key, it.text, null))
        is TimelineItem.Assistant -> Markdown.parse(it.text).mapIndexed { i, b -> ChatRow.Block("${it.key}-$i", b) } +
            if (it.done) {
                val shown = Regex("""!\[[^\]]*]\(""").containsMatchIn(it.text)
                listOf(ChatRow.MessageEnd("${it.key}-end", it.text, if (shown) emptyList() else images(it.text)))
            } else emptyList()
        is TimelineItem.Reasoning -> listOf(ChatRow.Thinking(it.key, it))
        is TimelineItem.Tool -> listOf(ChatRow.Tool(it.key, it, if (it.files.isNotEmpty()) it.files.filterNot { f -> f.video }.map { f -> f.path } else if (it.running || it.ok == false || it.subagent != null) emptyList() else images(argument(it).orEmpty() + "\n" + if (it.name == "shell") it.output else "")))
        is TimelineItem.Compacted -> listOf(ChatRow.Compacted(it.key, it.before, it.after))
        is TimelineItem.TurnEnd -> if (it.status == "completed" && it.outputTokens == null && it.durationMs == null) emptyList() else listOf(ChatRow.End(it.key, it))
    }

    private fun images(text: String) = ImagePaths.find(text, 4).mapNotNull { ImagePaths.resolve(it, projectPath) }.distinct()
}

fun argument(t: TimelineItem.Tool): String? = listOf("command", "path", "pattern", "query", "task", "prompt").firstNotNullOfOrNull { t.arguments.str(it) }

@Composable
fun ChatScreen(threadId: String, sub: Screen.Subagent? = null) {
    val nav = LocalNav.current; val active = LocalProfile.current; val session = active.session
    val threads by session.threads.collectAsStateWithLifecycle()
    val projects by session.projects.collectAsStateWithLifecycle()
    val conn by session.conn.collectAsStateWithLifecycle()
    val thread = threads.firstOrNull { it.id == threadId }
    val app = LocalApp.current
    if (sub == null) LaunchedEffect(threadId) { app.setLastThread(active.id, threadId) }
    val project = projects.firstOrNull { it.id == (thread?.projectId ?: sub?.projectId) }
    val sync by produceState<ThreadSync?>(null, threadId) {
        value = session.open(threadId)
        try { kotlinx.coroutines.awaitCancellation() } finally { active.release(threadId) }
    }

    val view by (sync?.view ?: remember { kotlinx.coroutines.flow.MutableStateFlow(ThreadView()) }).collectAsStateWithLifecycle()
    val rows by produceState<List<ChatRow>?>(null, sync, project?.path) {
        val s = sync ?: return@produceState
        val builder = RowBuilder(project?.path)
        combine(s.view, session.pending.map { l -> l.filter { it.threadId == threadId } }) { v, p -> v to p }.conflate()
            .map { (v, p) -> if (v.loaded) builder.build(v, p) else null }.flowOn(Dispatchers.Default).collect { value = it }
    }
    var menu by remember { mutableStateOf(false) }
    var full by remember { mutableStateOf<Pair<String, String>?>(null) }
    val act = rememberAction(); val stop = rememberAction()
    val running = view.activeTurn != null

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(sub?.let { "서브에이전트: ${it.name}" } ?: thread?.title?.ifBlank { null } ?: "새 세션", style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            ConnDot(conn); Spacer(Modifier.width(6.dp))
                            Hint(if (conn is ConnState.Online && view.sync == SyncState.SYNCING) "기록을 맞추는 중" else listOfNotNull(project?.name, connLabel(conn).takeIf { conn !is ConnState.Online }).joinToString(", "))
                        }
                    }
                },
                navigationIcon = { IconButton({ nav.back() }) { Icon(Ico.Back, "뒤로") } },
                actions = { Box { IconButton({ menu = true }) { Icon(Ico.More, "메뉴") }; thread?.let { ThreadMenu(it, menu, { menu = false }, act) { nav.popTo { s -> s is Screen.Home } } } } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background))
        },
        bottomBar = {
            Column(Modifier.navigationBarsPadding().imePadding().padding(horizontal = 12.dp, vertical = 8.dp), Arrangement.spacedBy(8.dp)) {
                ConnBanner(active)
                if (view.sync == SyncState.ERROR) Notice(view.error.orEmpty(), error = true) { SoftButton("다시 맞추기", { act.run { sync?.retry() } }) }
                ErrorNotice(act); ErrorNotice(stop)
                if (sub != null) Hint("서브에이전트의 작업 기록입니다. 지시는 원래 세션에서 합니다.", Modifier.padding(4.dp))
                else Composer(threadId, thread, project, running, stopping = stop.busy, onStop = { stop.run { session.requireApi().interrupt(threadId) } }) { text, profile, thinking -> active.launchSend { session.send(threadId, text, profile, thinking) } }
            }
        },
    ) { pad ->
        val list = rows
        if (list == null) Box(Modifier.padding(pad).fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
        else MessageList(list, Modifier.padding(pad), onOpenText = { t, s -> full = t to s }, projectPath = project?.path, session = session, projectId = project?.id)
    }
    full?.let { (t, s) -> TextViewer(t, s) { full = null } }
}

@Composable
fun MessageList(rows: List<ChatRow>, modifier: Modifier, onOpenText: (String, String) -> Unit, projectPath: String?, session: TetherSession?, projectId: String? = null) {
    val state = rememberLazyListState()
    var stick by remember { mutableStateOf(true) }
    // 사용자가 손으로 올렸으면 새 글이 와도 끌어내리지 않는다.
    LaunchedEffect(state) {
        snapshotFlow { Triple(state.isScrollInProgress, state.firstVisibleItemIndex, state.firstVisibleItemScrollOffset) }.collect { (moving, i, o) ->
            if (moving) stick = i == 0 && o < 120
            // 새 줄이 붙으면 목록은 보던 줄을 지키려고 위에 머문다. 맨 아래를 따라가는 중이면 배치가 끝난 뒤에도 다시 내린다.
            else if (stick && (i != 0 || o != 0)) state.requestScrollToItem(0)
        }
    }
    if (stick) SideEffect { if (!state.isScrollInProgress && rows.isNotEmpty() && (state.firstVisibleItemIndex != 0 || state.firstVisibleItemScrollOffset != 0)) state.requestScrollToItem(0) }
    LaunchedEffect(rows.firstOrNull { it is ChatRow.User }?.key) { stick = true }
    val scope = rememberCoroutineScope()
    Box(modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), state, contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp), reverseLayout = true) {
            items(rows, key = { it.key }, contentType = { it::class }) { r -> Box(Modifier.fillMaxWidth().padding(vertical = 5.dp)) { RowView(r, onOpenText, projectPath, session, projectId) } }
        }
        if (!stick) SmallFloatingActionButton({ stick = true; scope.launch { state.scrollToItem(0) } }, Modifier.align(Alignment.BottomEnd).padding(12.dp), shape = CircleShape, containerColor = MaterialTheme.colorScheme.surfaceContainerHighest) { Icon(Ico.Down, "맨 아래로") }
    }
}

@Composable
private fun RowView(r: ChatRow, onOpenText: (String, String) -> Unit, projectPath: String?, session: TetherSession?, projectId: String?) {
    val context = ctx()
    when (r) {
        is ChatRow.User -> Column(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalAlignment = Alignment.End) {
            Surface(shape = RoundedCornerShape(20.dp, 20.dp, 6.dp, 20.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.widthIn(max = 320.dp)) {
                SelectionContainer { Text(r.text, Modifier.padding(horizontal = 16.dp, vertical = 11.dp), style = MaterialTheme.typography.bodyLarge) }
            }
            val p = r.pending
            if (p != null) when (p.state) {
                PendingState.SENDING, PendingState.ACCEPTED -> Hint("보내는 중…", Modifier.padding(top = 4.dp))
                PendingState.UNKNOWN -> Hint("전달됐는지 확인하는 중입니다. 다시 연결되면 자동으로 이어집니다.", Modifier.padding(top = 4.dp))
                PendingState.FAILED -> FailedSend(p, session)
            }
        }
        is ChatRow.Block -> SelectionContainer { MdBlockView(r.block, onOpenText) { path, alt -> ImagePaths.resolve(path, projectPath)?.takeIf { ImagePaths.isImage(it) }?.let { RemoteImage(it, alt) } ?: Hint("[$alt] $path") } }
        is ChatRow.MessageEnd -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            r.images.forEach { RemoteImage(it, "") }
            if (r.text.isNotBlank()) IconButton({ copyText(context, r.text) }, Modifier.size(32.dp).offset(x = (-8).dp)) { Icon(Ico.Copy, "답변 복사", Modifier.size(16.dp), tint = MaterialTheme.colorScheme.outline) }
        }
        is ChatRow.Thinking -> ThinkingRow(r.item)
        is ChatRow.Tool -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { ToolCard(r.item, onOpenText, session, projectId); r.images.forEach { RemoteImage(it, "") }; r.item.files.filter { it.video }.forEach { VideoCard(it.path) } }
        is ChatRow.Compacted -> Divided("대화를 요약해 문맥을 줄였습니다 (${tokens(r.before.toInt())} → ${tokens(r.after.toInt())} 토큰)")
        is ChatRow.End -> EndRow(r.item)
        is ChatRow.Working -> Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp); Spacer(Modifier.width(10.dp)); Hint("작업 중") }
    }
}

@Composable
private fun FailedSend(p: PendingTurn, session: TetherSession?) {
    val active = LocalProfile.current
    Column(horizontalAlignment = Alignment.End) {
        Hint(p.error ?: "보내지 못했습니다.", Modifier.padding(top = 4.dp), MaterialTheme.colorScheme.error)
        Row {
            TextButton({ active.launchSend { session?.discard(p.clientId) } }) { Text("삭제") }
            TextButton({ active.launchSend { session?.discard(p.clientId)?.let { t -> active.composer[t.threadId] = t.text; active.composerTick.value++ } } }) { Text("고쳐 쓰기") }
            TextButton({ active.launchSend { session?.retry(p.clientId) } }) { Text("다시 보내기") }
        }
    }
}

@Composable
private fun Divided(text: String) = Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
    HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.outlineVariant); Hint(text, Modifier.padding(horizontal = 10.dp)); HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun EndRow(e: TimelineItem.TurnEnd) {
    val stats = listOfNotNull(e.durationMs?.let(::duration), e.inputTokens?.let { "입력 ${tokens(it.toInt())}" }, e.outputTokens?.let { "출력 ${tokens(it.toInt())}" }).joinToString(", ")
    when (e.status) {
        "completed" -> Hint(stats, color = MaterialTheme.colorScheme.outline)
        "interrupted" -> Divided("중단했습니다" + if (stats.isEmpty()) "" else " ($stats)")
        else -> Notice("작업이 실패했습니다.\n${e.error.orEmpty()}".trim(), error = true)
    }
}

@Composable
private fun ThinkingRow(r: TimelineItem.Reasoning) {
    var open by remember(r.key) { mutableStateOf(false) }
    Column {
        Row(Modifier.clip(MaterialTheme.shapes.small).clickable { open = !open }.padding(vertical = 6.dp, horizontal = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            if (!r.done) { CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp)) }
            Hint(if (r.done) "생각" + (r.endedAt?.let { d -> (d - r.startedAt).takeIf { it >= 1000 }?.let { " (${duration(it)})" } } ?: "") else "생각하는 중")
            Icon(if (open) Ico.Up else Ico.Down, if (open) "접기" else "펼치기", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.outline)
        }
        if (open) SelectionContainer { Text(r.text.takeLast(20_000), Modifier.padding(start = 10.dp, bottom = 6.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

private fun toolTitle(name: String) = when (name) { "read_file" -> "파일 읽기"; "list_files" -> "목록 보기"; "search" -> "검색"; "write_file" -> "파일 쓰기"; "edit_file" -> "파일 고치기"; "shell" -> "명령 실행"
    "generate_image" -> "이미지 만들기"; "edit_image" -> "이미지 고치기"; "generate_video" -> "영상 만들기"; "view_image" -> "이미지 보기"; "subagent" -> "서브에이전트"; else -> name }
private fun toolIcon(name: String) = when (name) { "shell" -> Ico.Terminal; "search" -> Ico.Search; "list_files" -> Ico.Folder; "edit_file", "write_file" -> Ico.Edit; "generate_image", "edit_image", "view_image" -> Ico.Image; "generate_video" -> Ico.Play; "subagent" -> Ico.Agent; else -> Ico.File }

@Composable
fun ToolCard(t: TimelineItem.Tool, onOpenText: (String, String) -> Unit, session: TetherSession?, projectId: String? = null) {
    val c = MaterialTheme.colorScheme
    val waiting = t.approval?.open == true; val nav = LocalNav.current
    var open by remember(t.key) { mutableStateOf(false) }
    val diff = remember(t.diff) { t.diff?.let(Diff::parse) }
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = c.surfaceContainerLow, border = BorderStroke(1.dp, if (waiting) c.tertiary else c.outlineVariant)) {
        Column {
            Row(Modifier.fillMaxWidth().clickable { open = !open }.padding(horizontal = 12.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(toolIcon(t.name), null, Modifier.size(18.dp), tint = c.onSurfaceVariant); Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(toolTitle(t.name) + (t.subagent?.let { ": ${it.profile}" } ?: ""), style = MaterialTheme.typography.labelLarge)
                    val sub = t.summary.substringAfter(": ", t.summary).ifBlank { argument(t).orEmpty() }
                    if (sub.isNotEmpty()) Text(sub.lineSequence().first(), style = Mono, color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.width(8.dp))
                if (diff != null) { val (a, r) = Diff.stats(diff); Text("+$a", style = Mono, color = LocalExtra.current.addText); Spacer(Modifier.width(5.dp)); Text("−$r", style = Mono, color = LocalExtra.current.removeText); Spacer(Modifier.width(6.dp)) }
                when {
                    waiting -> Text("승인 필요", style = MaterialTheme.typography.labelMedium, color = c.tertiary)
                    t.running -> CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                    t.approval?.decision == "deny" -> Text(when (t.approval?.reason) { null -> "거부함"; "daemon_restart" -> "서버 재시작으로 취소"; else -> "중단됨" }, style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant)
                    t.ok == true -> Icon(Ico.Check, "성공", Modifier.size(16.dp), tint = LocalExtra.current.ok)
                    t.ok == false -> Text(t.exitCode?.let { "코드 $it" } ?: "실패", style = MaterialTheme.typography.labelMedium, color = c.error)
                    else -> Text("중단됨", style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant)
                }
                Icon(if (open) Ico.Up else Ico.Down, if (open) "접기" else "펼치기", Modifier.size(18.dp), tint = c.outline)
            }
            if (open || waiting) Column(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp), Arrangement.spacedBy(8.dp)) {
                Arguments(t)
                if (diff == null && (waiting || open)) Proposed(t, if (waiting) 40 else MAX_INLINE_CODE_LINES, onOpenText)
                if (diff != null) DiffView(diff.take(MAX_INLINE_CODE_LINES))
                if (diff != null && diff.size > MAX_INLINE_CODE_LINES) TextButton({ onOpenText("변경 내용", t.diff.orEmpty()) }) { Text("변경 전체 보기 (${diff.size}줄)") }
                if (t.output.isNotEmpty() && diff == null) OutputView(t.output, t.running, t.truncated, onOpenText)
                val ask = t.approval?.request
                // 서브에이전트가 대신 요청한 승인은 그 도구의 내용을 보여 준다
                if (waiting && ask != null) {
                    Text("서브에이전트의 요청: ${toolTitle(ask.name)}", style = MaterialTheme.typography.titleSmall)
                    val q = TimelineItem.Tool(t.key + "-ask", ask.name, ask.summary, ask.arguments, "", false, null, null, false, ask.diff, null)
                    Arguments(q); val d = remember(ask) { ask.diff?.let(Diff::parse) }
                    if (d == null) Proposed(q, 40, onOpenText) else { DiffView(d.take(MAX_INLINE_CODE_LINES)); if (d.size > MAX_INLINE_CODE_LINES) TextButton({ onOpenText("변경 내용", ask.diff.orEmpty()) }) { Text("변경 전체 보기 (${d.size}줄)") } }
                }
                if (waiting) ApprovalButtons(t, session)
                t.subagent?.let { a -> TextButton({ nav.go(Screen.Subagent(a.threadId, a.profile, projectId)) }, contentPadding = PaddingValues(0.dp)) { Text("작업 과정 보기") } }
            }
        }
    }
}

private val SHOWN_ARGUMENTS = setOf("content", "old_string", "new_string")

/** 승인하기 전에 쓸 내용과 나머지 인자를 모두 보인다. */
@Composable
private fun Proposed(t: TimelineItem.Tool, limit: Int, onOpenText: (String, String) -> Unit) {
    val lines = remember(t.arguments) { Diff.proposed(t.arguments.str("content"), t.arguments.str("old_string"), t.arguments.str("new_string")) }
    if (lines != null) {
        if (lines.isEmpty()) Hint("빈 파일을 씁니다.") else DiffView(lines.take(limit))
        if (lines.size > limit || lines.any { it.text.length > 2000 }) TextButton({ onOpenText("변경 내용", lines.joinToString("\n") { it.text }) }) { Text("전체 보기 (${lines.size}줄)") }
    }
    if (argument(t) == null) return
    val main = listOf("command", "path", "pattern", "query", "task", "prompt").first { t.arguments.str(it) != null }
    val rest = JsonObject(t.arguments.filterKeys { it != main && it !in SHOWN_ARGUMENTS })
    if (rest.isNotEmpty()) Hint(pretty(rest).take(2000))
}

@Composable
private fun Arguments(t: TimelineItem.Tool) {
    val main = argument(t)
    if (main != null && (t.name == "shell" || main.length > 40)) SelectionContainer { CodeBox(if (t.name == "shell") "$ $main" else main) }
    else if (main == null && t.arguments.isNotEmpty()) SelectionContainer { CodeBox(pretty(t.arguments).take(4000)) }
}
private fun pretty(o: JsonObject) = o.entries.joinToString("\n") { (k, v) -> "$k: ${(v as? JsonPrimitive)?.content ?: v}" }

@Composable
private fun OutputView(output: String, running: Boolean, truncated: Boolean, onOpenText: (String, String) -> Unit) {
    val lines = remember(output) { output.trimEnd('\n').split('\n') }
    val n = if (running) 12 else 40
    // 한 줄이 지나치게 길어도 글자 배치가 멈추지 않게 줄도 자른다.
    val text = remember(lines, n) { lines.takeLast(n).joinToString("\n") { if (it.length > 2000) it.take(2000) + " …" else it } }
    Column {
        if (lines.size > n) Hint("앞의 ${lines.size - n}줄 생략", Modifier.padding(bottom = 4.dp))
        SelectionContainer { CodeBox(text, wrap = false) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (lines.size > n || text.length < output.length - 1) TextButton({ onOpenText("출력", output) }) { Text("전체 보기 (${lines.size}줄)") }
            if (truncated) Hint("서버가 긴 출력을 잘랐습니다.")
        }
    }
}

@Composable
fun DiffView(lines: List<DiffLine>) {
    val x = LocalExtra.current; val c = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.small, color = c.surfaceContainer) {
        Column(Modifier.horizontalScroll(rememberScrollState()).width(IntrinsicSize.Max).padding(vertical = 8.dp)) {
            lines.forEach { l ->
                val (bg, fg) = when (l.kind) { DiffKind.ADD -> x.add to x.addText; DiffKind.REMOVE -> x.remove to x.removeText; DiffKind.HUNK -> c.surfaceContainerHighest to c.onSurfaceVariant; DiffKind.META -> c.surfaceContainer to c.outline; DiffKind.CONTEXT -> c.surfaceContainer to c.onSurface }
                Text(l.text.take(2000).ifEmpty { " " }, Modifier.fillMaxWidth().background(bg).padding(horizontal = 12.dp), style = Mono, color = fg, softWrap = false)
            }
        }
    }
}

@Composable
private fun ApprovalButtons(t: TimelineItem.Tool, session: TetherSession?) {
    val act = rememberAction(); val id = t.approval?.id ?: return
    fun answer(d: String) = act.run {
        try { session?.requireApi()?.respond(id, d) } catch (e: RpcException.Remote) { if (e.kind != "conflict") throw e } // 이미 처리됨: 곧 이벤트가 온다
    }
    if (t.name == "shell") Hint("이 명령은 워크스페이스 폴더에서 시작하지만 서버 계정의 모든 권한으로 실행됩니다.", color = MaterialTheme.colorScheme.tertiary)
    ErrorNotice(act)
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
        OutlinedButton({ answer("deny") }, Modifier.weight(1f), enabled = !act.busy, shape = MaterialTheme.shapes.medium) { Text("거부") }
        Button({ answer("approve") }, Modifier.weight(1f), enabled = !act.busy, shape = MaterialTheme.shapes.medium) { Text("승인") }
    }
    TextButton({ answer("approve_for_turn") }, Modifier.fillMaxWidth(), enabled = !act.busy) { Text("이번 작업에서 같은 도구는 계속 승인") }
}

/** 아주 긴 글도 보이는 줄만 그린다. */
@Composable
fun TextViewer(title: String, text: String, onClose: () -> Unit) {
    val context = ctx()
    val lines = remember(text) { text.split('\n').flatMap { if (it.length <= 1000) listOf(it) else it.chunked(1000) } }
    Dialog(onClose, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.systemBarsPadding()) {
                Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClose) { Icon(Ico.Close, "닫기") }; Text("$title (${lines.size}줄)", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    IconButton({ copyText(context, text.take(200_000)) }) { Icon(Ico.Copy, "복사") }
                }
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp)) { itemsIndexed(lines) { _, l -> Text(l.ifEmpty { " " }, style = Mono) } }
            }
        }
    }
}

// ---- 입력창 ----

/** 고른 프로파일이 사라졌으면 세션 → 워크스페이스 → 서버 기본값 순서로 고른다. 결과는 (프로파일, thinking). */
fun pickProfile(doc: JsonObject?, wanted: Pair<String?, String?>, thread: ThreadInfo?, project: Project?): Pair<JsonObject, JsonObject?>? {
    val all = doc?.let(ConfigDoc::chat) ?: return null
    val id = listOf(wanted.first, thread?.profileId, project?.defaultProfileId, doc.str("default_profile_id")).firstOrNull { w -> w != null && all.any { it.str("id") == w } }
    val p = all.firstOrNull { it.str("id") == id } ?: all.firstOrNull { it.bool("hidden") != true } ?: return null
    val same = p.str("id")
    val want = listOf(wanted.second, thread?.thinking.takeIf { thread?.profileId == same }, project?.defaultThinking.takeIf { project?.defaultProfileId == same }, p.str("default_thinking"))
    val levels = ConfigDoc.thinking(doc, p)
    return p to (want.firstNotNullOfOrNull { w -> levels.firstOrNull { it.str("id") == w } } ?: levels.firstOrNull())
}

@Composable
fun Composer(draftKey: String, thread: ThreadInfo?, project: Project?, running: Boolean, stopping: Boolean, onStop: () -> Unit, enabled: Boolean = true, busy: Boolean = false, onSend: (String, String?, String?) -> Unit) {
    val active = LocalProfile.current
    val config by active.session.config.collectAsStateWithLifecycle()
    val tick by active.composerTick.collectAsStateWithLifecycle()
    var text by remember(draftKey, tick) { mutableStateOf(active.composer[draftKey].orEmpty()) }
    var wanted by remember(draftKey) { mutableStateOf(active.choice[draftKey] ?: (null to null)) }
    var picker by remember { mutableStateOf(false) }
    val pick = pickProfile(config?.document, wanted, thread, project)
    val c = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(24.dp), color = c.surfaceContainerLowest, border = BorderStroke(1.dp, c.outlineVariant), shadowElevation = 1.dp) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 8.dp)) {
            BasicTextField(text, { text = it; active.composer[draftKey] = it }, Modifier.fillMaxWidth().padding(end = 8.dp).heightIn(min = 26.dp, max = 180.dp), enabled = enabled,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = c.onSurface), cursorBrush = SolidColor(c.primary),
                decorationBox = { inner -> Box { if (text.isEmpty()) Text(if (running) "작업이 끝나면 보낼 수 있습니다" else "무엇을 할까요?", style = MaterialTheme.typography.bodyLarge, color = c.outline); inner() } })
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { Row(Modifier.clip(CircleShape).clickable { picker = true }.padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(pick?.first?.let { it.str("name") ?: it.str("id") } ?: "프로파일 없음", Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    pick?.second?.takeIf { ConfigDoc.thinking(config!!.document, pick.first).size > 1 }?.let { Text("  ${it.str("label") ?: it.str("id")}", style = MaterialTheme.typography.labelLarge, color = c.onSurfaceVariant, maxLines = 1) }
                    Icon(Ico.Down, "프로파일 고르기", Modifier.size(18.dp), tint = c.onSurfaceVariant)
                } }
                if (running) FilledIconButton(onStop, Modifier.size(42.dp), enabled = !stopping, colors = IconButtonDefaults.filledIconButtonColors(containerColor = c.onSurface, contentColor = c.surface)) { if (stopping) Spinner() else Icon(Ico.Stop, "중단") }
                else FilledIconButton({ val t = text.trim(); text = ""; active.composer.remove(draftKey); onSend(t, pick?.first?.str("id"), pick?.second?.str("id")) }, Modifier.size(42.dp), enabled = enabled && !busy && text.isNotBlank() && pick != null) { if (busy) Spinner() else Icon(Ico.Send, "보내기") }
            }
        }
    }
    if (picker) ProfileSheet(config?.document, pick, { picker = false }) { p, t -> wanted = p to t; active.choice[draftKey] = p to t }
}

@Composable
private fun ProfileSheet(doc: JsonObject?, pick: Pair<JsonObject, JsonObject?>?, onDismiss: () -> Unit, onPick: (String, String?) -> Unit) {
    val nav = LocalNav.current
    ModalBottomSheet(onDismiss, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 20.dp)) {
            val list = doc?.let(ConfigDoc::chat).orEmpty().filter { it.bool("hidden") != true || it.str("id") == pick?.first?.str("id") }
            if (list.isEmpty()) { Hint("아직 설치한 모델이 없습니다.", Modifier.padding(horizontal = 20.dp, vertical = 12.dp)); BigButton("백엔드와 모델 설치", { onDismiss(); nav.go(Screen.Settings) }, Modifier.padding(horizontal = 20.dp)) }
            list.forEach { p ->
                val id = p.str("id")!!; val on = id == pick?.first?.str("id"); val levels = ConfigDoc.thinking(doc!!, p)
                Row(Modifier.fillMaxWidth().clickable { onPick(id, p.str("default_thinking")) }.padding(horizontal = 20.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(p.str("name") ?: id, style = MaterialTheme.typography.bodyLarge)
                        val s = ConfigDoc.settings(doc, p); Hint(listOfNotNull(ConfigDoc.modelOf(doc, p)?.str("name")?.takeIf { it != p.str("name") }, deviceLabel(s.str("device")), s.int("context_per_slot")?.let { "컨텍스트 ${tokens(it)}" }).joinToString(", "))
                    }
                    if (on) Icon(Ico.Check, "선택됨", tint = MaterialTheme.colorScheme.primary)
                }
                if (on && levels.size > 1) FlowRow(Modifier.padding(horizontal = 20.dp), Arrangement.spacedBy(8.dp)) {
                    levels.forEach { l -> FilterChip(l.str("id") == pick?.second?.str("id"), { onPick(id, l.str("id")) }, { Text(l.str("label") ?: l.str("id")!!) }) }
                }
            }
            TextButton({ onDismiss(); nav.go(Screen.Profiles) }, Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) { Text("프로파일 관리") }
        }
    }
}

@Composable
fun NewChatScreen(projectId: String?) {
    val nav = LocalNav.current; val active = LocalProfile.current; val session = active.session
    val projects by session.projects.collectAsStateWithLifecycle(); val threads by session.threads.collectAsStateWithLifecycle()
    var chosen by remember { mutableStateOf(projectId ?: threads.firstOrNull()?.projectId) }
    val project = projects.firstOrNull { it.id == chosen } ?: projects.firstOrNull()
    val act = rememberAction()
    Page("새 세션", bottom = {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), Arrangement.spacedBy(8.dp)) {
            ConnBanner(active); ErrorNotice(act)
            Composer("new", null, project, false, false, {}, enabled = project != null, busy = act.busy) { text, profile, thinking ->
                act.run {
                    val t = try { session.createThread(project!!.id) } catch (e: Exception) { active.composer["new"] = text; active.composerTick.value++; throw e }
                    active.choice[t.id] = profile to thinking
                    active.choice.remove("new")
                    active.launchSend { session.send(t.id, text, profile, thinking) }
                    nav.replace(Screen.Chat(t.id))
                }
            }
        }
    }) {
        Label("워크스페이스")
        ListPanel {
            projects.forEachIndexed { i, p ->
                if (i > 0) Line()
                Row2(p.name, p.path + (p.git?.branch?.let { "\n$it" + if (p.git?.dirty == true) ", 변경 있음" else "" } ?: ""), Ico.Folder, trailing = { if (p.id == project?.id) Icon(Ico.Check, "선택됨", tint = MaterialTheme.colorScheme.primary) }) { chosen = p.id }
            }
        }
        if (project?.approvalPolicy == "full") Notice("이 워크스페이스는 승인 없이 모든 명령을 실행하도록 설정돼 있습니다.")
    }
}
