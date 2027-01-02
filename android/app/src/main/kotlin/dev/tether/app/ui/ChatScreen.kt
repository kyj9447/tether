package dev.tether.app.ui

import dev.tether.design.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.style.TextOverflow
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
    data class User(override val key: String, val text: String, val pending: PendingTurn?, val steered: Boolean = false) : ChatRow
    data class Block(override val key: String, val block: MdBlock) : ChatRow
    data class MessageEnd(override val key: String, val text: String, val images: List<String>) : ChatRow
    data class Thinking(override val key: String, val item: TimelineItem.Reasoning) : ChatRow
    data class Tool(override val key: String, val item: TimelineItem.Tool, val images: List<String>) : ChatRow
    data class Compacted(override val key: String, val before: Long, val after: Long) : ChatRow
    data class End(override val key: String, val item: TimelineItem.TurnEnd) : ChatRow
    data class Working(override val key: String, val waitingFor: String?) : ChatRow
}

private fun workingLabel(reason: String?) = when (reason) { "slot" -> "모델 차례 대기 중"; "memory" -> "메모리 대기 중"; "busy" -> "모델이 바빠 다시 시도 중"; else -> "작업 중" }

class RowBuilder(private val projectPath: String?) {
    private val cache = HashMap<String, Pair<TimelineItem, List<ChatRow>>>()

    fun build(view: ThreadView, pending: List<PendingTurn>): List<ChatRow> {
        val out = ArrayList<ChatRow>()
        for (it in view.items) {
            val hit = cache[it.key]
            out += if (hit != null && hit.first == it) hit.second else rows(it).also { r -> cache[it.key] = it to r }
        }
        val seen = view.items.mapNotNull { (it as? TimelineItem.User)?.clientId }.toSet() + view.queue.map { it.clientId }
        pending.filter { it.clientId !in seen }.forEach { out += ChatRow.User("p${it.clientId}", it.text, it) }
        val last = view.items.lastOrNull()
        if (view.activeTurn != null && !(last is TimelineItem.Assistant && !last.done) && !(last is TimelineItem.Reasoning && !last.done) && !(last is TimelineItem.Tool && (last.running || last.approval?.open == true)))
            out += ChatRow.Working("working", view.waitingFor)
        return out.asReversed().toList()
    }

    private fun rows(it: TimelineItem): List<ChatRow> = when (it) {
        is TimelineItem.User -> listOf(ChatRow.User(it.key, it.text, null, it.steered))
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
        containerColor = Tok.color.bg,
        topBar = {
            Header(sub?.let { "서브에이전트: ${it.name}" } ?: thread?.title?.ifBlank { null } ?: "새 세션", { nav.back() }, sub = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ConnDot(conn); Spacer(Modifier.width(Tok.space.sm))
                    Hint(if (conn is ConnState.Online && view.sync == SyncState.SYNCING) "동기화 중" else listOfNotNull(project?.name, connLabel(conn).takeIf { conn !is ConnState.Online }).joinToString(", "))
                }
            }) { Box { IconBtn({ menu = true }) { Icon(Ico.More, "메뉴") }; thread?.let { ThreadMenu(it, menu, { menu = false }, act) { nav.popTo { s -> s is Screen.Home } } } } }
        },
        bottomBar = {
            Column(Modifier.navigationBarsPadding().imePadding().padding(horizontal = Tok.space.lg, vertical = Tok.space.md), Arrangement.spacedBy(Tok.space.md)) {
                ConnBanner(active)
                if (view.sync == SyncState.ERROR) Notice(view.error.orEmpty(), error = true) { SoftButton("다시 맞추기", { act.run { sync?.retry() } }) }
                ErrorNotice(act); ErrorNotice(stop)
                if (sub != null) Hint("서브에이전트 기록", Modifier.padding(Tok.space.xs))
                if (sub == null && view.queue.isNotEmpty()) QueuePanel(threadId, view.queue, running, online = conn is ConnState.Online)
                if (sub == null) Composer(threadId, thread, project, running, stopping = stop.busy, onStop = { stop.run { session.requireApi().interrupt(threadId) } }) { text, profile, thinking -> active.launchSend { session.send(threadId, text, profile, thinking) } }
            }
        },
    ) { pad ->
        val list = rows
        if (list == null) Box(Modifier.padding(pad).fillMaxSize(), Alignment.Center) { Spinner(Tok.size.spinnerBig) }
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
        LazyColumn(Modifier.fillMaxSize(), state, contentPadding = PaddingValues(horizontal = Tok.space.xl, vertical = Tok.space.lg), reverseLayout = true) {
            items(rows, key = { it.key }, contentType = { it::class }) { r -> Box(Modifier.fillMaxWidth().padding(vertical = Tok.space.xs)) { RowView(r, onOpenText, projectPath, session, projectId) } }
        }
        if (!stick) Box(Modifier.align(Alignment.BottomEnd).padding(Tok.space.lg).background(Tok.color.bg, Tok.shape.button).border(Tok.stroke.line, Tok.color.line, Tok.shape.button)) { IconBtn({ stick = true; scope.launch { state.scrollToItem(0) } }) { Icon(Ico.Down, "맨 아래로") } }
    }
}

@Composable
private fun RowView(r: ChatRow, onOpenText: (String, String) -> Unit, projectPath: String?, session: TetherSession?, projectId: String?) {
    val context = ctx()
    when (r) {
        is ChatRow.User -> Column(Modifier.fillMaxWidth().padding(top = Tok.space.md), horizontalAlignment = Alignment.End) {
            Box(Modifier.widthIn(max = Tok.size.bubbleMax).clip(Tok.shape.sheet).background(Tok.color.bubble)) {
                SelectionContainer { Text(r.text, Modifier.padding(horizontal = Tok.space.lg, vertical = Tok.space.md), style = Tok.text.body) }
            }
            if (r.steered) Hint("작업 중에 전달함", Modifier.padding(top = Tok.space.xs))
            val p = r.pending
            if (p != null) when (p.state) {
                PendingState.SENDING, PendingState.ACCEPTED -> Hint("보내는 중…", Modifier.padding(top = Tok.space.xs))
                PendingState.UNKNOWN -> Hint("전달 확인 중", Modifier.padding(top = Tok.space.xs))
                PendingState.FAILED -> FailedSend(p, session)
            }
        }
        is ChatRow.Block -> SelectionContainer { MdBlockView(r.block, onOpenText) { path, alt -> ImagePaths.resolve(path, projectPath)?.takeIf { ImagePaths.isImage(it) }?.let { RemoteImage(it, alt) } ?: Hint("[$alt] $path") } }
        is ChatRow.MessageEnd -> Column(verticalArrangement = Arrangement.spacedBy(Tok.space.md)) {
            r.images.forEach { RemoteImage(it, "") }
            if (r.text.isNotBlank()) IconBtn({ copyText(context, r.text) }, Modifier.size(Tok.size.controlSmall).offset(x = -Tok.space.md)) { Icon(Ico.Copy, "답변 복사", Modifier.size(Tok.size.iconS), tint = Tok.color.faint) }
        }
        is ChatRow.Thinking -> ThinkingRow(r.item)
        is ChatRow.Tool -> Column(verticalArrangement = Arrangement.spacedBy(Tok.space.md)) { ToolRow(r.item, onOpenText, session, projectId); r.images.forEach { RemoteImage(it, "") }; r.item.files.filter { it.video }.forEach { VideoRow(it.path) } }
        is ChatRow.Compacted -> Divided("대화 요약 (${tokens(r.before.toInt())} → ${tokens(r.after.toInt())} 토큰)")
        is ChatRow.End -> EndRow(r.item)
        is ChatRow.Working -> Row(verticalAlignment = Alignment.CenterVertically) { Spinner(); Spacer(Modifier.width(Tok.space.md)); Hint(workingLabel(r.waitingFor)) }
    }
}

/** 서버의 대기열. 작업이 잘 끝나면 위에서부터 차례로 실행되고, Steer 를 누르면 지금 하는 작업에 끼워 넣는다. */
@Composable
private fun QueuePanel(threadId: String, queue: List<QueuedMessage>, running: Boolean, online: Boolean) {
    val active = LocalProfile.current; val act = rememberAction(); val c = Tok.color
    Column {
        Column(Modifier.heightIn(max = Tok.size.queueMax).verticalScroll(rememberScrollState()).rule(c.faint)) {
            Hint(if (running) "대기열 ${queue.size}개" else "대기열 ${queue.size}개, 멈춤")
            ErrorNotice(act)
            queue.forEach { q -> key(q.clientId) { Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(q.text, style = Tok.text.note, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (q.steered) Hint("곧 전달")
                }
                val on = online && !act.busy
                if (!q.steered) TextBtn({ act.run { active.session.requireApi().steer(threadId, q.clientId) } }, enabled = on) { Text(if (running) "Steer" else "지금 실행") }
                IconBtn({ act.run { active.session.requireApi().dequeue(threadId, q.clientId); val old = active.composer[threadId].orEmpty(); active.composer[threadId] = if (old.isBlank()) q.text else "$old\n${q.text}"; active.composerTick.value++ } }, enabled = on) { Icon(Ico.Edit, "대기열에서 꺼내 고치기", Modifier.size(Tok.size.iconS)) }
                IconBtn({ act.run { active.session.requireApi().dequeue(threadId, q.clientId) } }, enabled = on) { Icon(Ico.Delete, "대기열에서 지우기", Modifier.size(Tok.size.iconS)) }
            } } }
        }
    }
}

@Composable
private fun FailedSend(p: PendingTurn, session: TetherSession?) {
    val active = LocalProfile.current
    Column(horizontalAlignment = Alignment.End) {
        Hint(p.error ?: "보내지 못했습니다.", Modifier.padding(top = Tok.space.xs), Tok.color.error)
        Row {
            TextBtn({ active.launchSend { session?.discard(p.clientId) } }) { Text("삭제") }
            TextBtn({ active.launchSend { session?.discard(p.clientId)?.let { t -> active.composer[t.threadId] = t.text; active.composerTick.value++ } } }) { Text("고쳐 쓰기") }
            TextBtn({ active.launchSend { session?.retry(p.clientId) } }) { Text("다시 보내기") }
        }
    }
}

@Composable
private fun Divided(text: String) = Row(Modifier.fillMaxWidth().padding(vertical = Tok.space.sm), verticalAlignment = Alignment.CenterVertically) {
    HorizontalDivider(Modifier.weight(1f), color = Tok.color.line); Hint(text, Modifier.padding(horizontal = Tok.space.md)); HorizontalDivider(Modifier.weight(1f), color = Tok.color.line)
}

@Composable
private fun EndRow(e: TimelineItem.TurnEnd) {
    val stats = listOfNotNull(e.durationMs?.let(::duration), e.inputTokens?.let { "입력 ${tokens(it.toInt())}" }, e.outputTokens?.let { "출력 ${tokens(it.toInt())}" }).joinToString(", ")
    when (e.status) {
        "completed" -> Hint(stats, color = Tok.color.faint)
        "interrupted" -> Divided("중단됨" + if (stats.isEmpty()) "" else " ($stats)")
        else -> Notice("작업 실패\n${e.error.orEmpty()}".trim(), error = true)
    }
}

@Composable
private fun ThinkingRow(r: TimelineItem.Reasoning) {
    var open by remember(r.key) { mutableStateOf(false) }
    Column {
        Row(Modifier.clip(Tok.shape.box).clickable { open = !open }.padding(vertical = Tok.space.sm, horizontal = Tok.space.xxs), verticalAlignment = Alignment.CenterVertically) {
            if (!r.done) { Spinner(); Spacer(Modifier.width(Tok.space.md)) }
            Hint(if (r.done) "생각" + (r.endedAt?.let { d -> (d - r.startedAt).takeIf { it >= 1000 }?.let { " (${duration(it)})" } } ?: "") else "생각하는 중")
            Icon(if (open) Ico.Up else Ico.Down, if (open) "접기" else "펼치기", Modifier.size(Tok.size.iconS), tint = Tok.color.faint)
        }
        if (open) SelectionContainer { Text(r.text.takeLast(20_000), Modifier.padding(start = Tok.space.md, bottom = Tok.space.sm), style = Tok.text.note, color = Tok.color.sub) }
    }
}

private fun toolTitle(name: String) = when (name) { "read_file" -> "파일 읽기"; "list_files" -> "목록 보기"; "search" -> "검색"; "write_file" -> "파일 쓰기"; "edit_file" -> "파일 고치기"; "shell" -> "명령 실행"
    "generate_image" -> "이미지 만들기"; "edit_image" -> "이미지 고치기"; "upscale_image" -> "이미지 키우기"; "generate_video" -> "영상 만들기"; "edit_video" -> "영상 고치기"; "talking_video" -> "음성 영상 만들기"; "upscale_video" -> "영상 키우기"; "view_image" -> "이미지 보기"; "subagent" -> "서브에이전트"; else -> name }
private fun toolIcon(name: String) = when (name) { "shell" -> Ico.Terminal; "search" -> Ico.Search; "list_files" -> Ico.Folder; "edit_file", "write_file" -> Ico.Edit; "generate_image", "edit_image", "upscale_image", "view_image" -> Ico.Image; "generate_video", "edit_video", "talking_video", "upscale_video" -> Ico.Play; "subagent" -> Ico.Agent; else -> Ico.File }

@Composable
fun ToolRow(t: TimelineItem.Tool, onOpenText: (String, String) -> Unit, session: TetherSession?, projectId: String? = null) {
    val c = Tok.color
    val waiting = t.approval?.open == true; val nav = LocalNav.current
    var open by remember(t.key) { mutableStateOf(false) }
    val diff = remember(t.diff) { t.diff?.let(Diff::parse) }
    Box(Modifier.fillMaxWidth().then(if (open || waiting) Modifier.rule(if (waiting) c.ink else c.line, gap = Tok.space.md) else Modifier)) {
        Column {
            Row(Modifier.fillMaxWidth().clip(Tok.shape.box).clickable { open = !open }.padding(vertical = Tok.space.md), verticalAlignment = Alignment.CenterVertically) {
                Icon(toolIcon(t.name), null, Modifier.size(Tok.size.iconS), tint = c.sub); Spacer(Modifier.width(Tok.space.md))
                Column(Modifier.weight(1f)) {
                    Text(toolTitle(t.name) + (t.subagent?.let { ": ${it.profile}" } ?: ""), style = Tok.text.label)
                    val sub = t.summary.substringAfter(": ", t.summary).ifBlank { argument(t).orEmpty() }
                    if (sub.isNotEmpty()) Text(sub.lineSequence().first(), style = Tok.text.code, color = c.sub, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.width(Tok.space.md))
                if (diff != null) { val (a, r) = Diff.stats(diff); Text("+$a", style = Tok.text.code, color = Tok.color.addInk); Spacer(Modifier.width(Tok.space.xs)); Text("−$r", style = Tok.text.code, color = Tok.color.removeInk); Spacer(Modifier.width(Tok.space.sm)) }
                when {
                    waiting -> Text("승인 필요", style = Tok.text.tag, color = c.ink)
                    t.running -> Spinner()
                    t.approval?.decision == "deny" -> Text(when (t.approval?.reason) { null -> "거부함"; "daemon_restart" -> "서버 재시작으로 취소"; else -> "중단됨" }, style = Tok.text.tag, color = c.sub)
                    t.ok == true -> Icon(Ico.Check, "성공", Modifier.size(Tok.size.iconS), tint = Tok.color.ink)
                    t.ok == false -> Text(t.exitCode?.let { "코드 $it" } ?: "실패", style = Tok.text.tag, color = c.error)
                    else -> Text("중단됨", style = Tok.text.tag, color = c.sub)
                }
                Icon(if (open) Ico.Up else Ico.Down, if (open) "접기" else "펼치기", Modifier.size(Tok.size.iconS), tint = c.faint)
            }
            if (open || waiting) Column(Modifier.padding(top = Tok.space.xxs, bottom = Tok.space.md), Arrangement.spacedBy(Tok.space.md)) {
                Arguments(t)
                if (diff == null && (waiting || open)) Proposed(t, if (waiting) 40 else MAX_INLINE_CODE_LINES, onOpenText)
                if (diff != null) DiffView(diff.take(MAX_INLINE_CODE_LINES))
                if (diff != null && diff.size > MAX_INLINE_CODE_LINES) TextBtn({ onOpenText("변경 내용", t.diff.orEmpty()) }) { Text("변경 전체 보기 (${diff.size}줄)") }
                if (t.output.isNotEmpty() && diff == null) OutputView(t.output, t.running, t.truncated, onOpenText)
                val ask = t.approval?.request
                // 서브에이전트가 대신 요청한 승인은 그 도구의 내용을 보여 준다
                if (waiting && ask != null) {
                    Text("서브에이전트의 요청: ${toolTitle(ask.name)}", style = Tok.text.subhead)
                    val q = TimelineItem.Tool(t.key + "-ask", ask.name, ask.summary, ask.arguments, "", false, null, null, false, ask.diff, null)
                    Arguments(q); val d = remember(ask) { ask.diff?.let(Diff::parse) }
                    if (d == null) Proposed(q, 40, onOpenText) else { DiffView(d.take(MAX_INLINE_CODE_LINES)); if (d.size > MAX_INLINE_CODE_LINES) TextBtn({ onOpenText("변경 내용", ask.diff.orEmpty()) }) { Text("변경 전체 보기 (${d.size}줄)") } }
                }
                if (waiting) ApprovalButtons(t, session)
                t.subagent?.let { a -> TextBtn({ nav.go(Screen.Subagent(a.threadId, a.profile, projectId)) }, contentPadding = Tok.pad.none) { Text("작업 과정 보기") } }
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
        if (lines.isEmpty()) Hint("빈 파일") else DiffView(lines.take(limit))
        if (lines.size > limit || lines.any { it.text.length > 2000 }) TextBtn({ onOpenText("변경 내용", lines.joinToString("\n") { it.text }) }) { Text("전체 보기 (${lines.size}줄)") }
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
        if (lines.size > n) Hint("앞의 ${lines.size - n}줄 생략", Modifier.padding(bottom = Tok.space.xs))
        SelectionContainer { CodeBox(text, wrap = false) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (lines.size > n || text.length < output.length - 1) TextBtn({ onOpenText("출력", output) }) { Text("전체 보기 (${lines.size}줄)") }
            if (truncated) Hint("긴 출력 일부 생략")
        }
    }
}

@Composable
fun DiffView(lines: List<DiffLine>) {
    val x = Tok.color; val c = Tok.color
    Box(Modifier.fillMaxWidth().clip(Tok.shape.box).background(c.panel)) {
        Column(Modifier.horizontalScroll(rememberScrollState()).width(IntrinsicSize.Max).padding(vertical = Tok.space.md)) {
            lines.forEach { l ->
                val (bg, fg) = when (l.kind) { DiffKind.ADD -> x.addBg to x.addInk; DiffKind.REMOVE -> x.removeBg to x.removeInk; DiffKind.HUNK -> c.bubble to c.sub; DiffKind.META -> c.panel to c.faint; DiffKind.CONTEXT -> c.panel to c.ink }
                Text(l.text.take(2000).ifEmpty { " " }, Modifier.fillMaxWidth().background(bg).padding(horizontal = Tok.space.lg), style = Tok.text.code, color = fg, softWrap = false)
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
    if (t.name == "shell") Hint("서버 계정의 모든 권한으로 실행", color = Tok.color.ink)
    ErrorNotice(act)
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(Tok.space.md)) {
        LineBtn({ answer("deny") }, Modifier.weight(1f), enabled = !act.busy) { Text("거부") }
        FillBtn({ answer("approve") }, Modifier.weight(1f), enabled = !act.busy) { Text("승인") }
    }
    TextBtn({ answer("approve_for_turn") }, Modifier.fillMaxWidth(), enabled = !act.busy) { Text("이번 작업에서 같은 도구는 계속 승인") }
}

/** 아주 긴 글도 보이는 줄만 그린다. */
@Composable
fun TextViewer(title: String, text: String, onClose: () -> Unit) {
    val context = ctx()
    val lines = remember(text) { text.split('\n').flatMap { if (it.length <= 1000) listOf(it) else it.chunked(1000) } }
    Dialog(onClose, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = Tok.color.bg) {
            Column(Modifier.systemBarsPadding()) {
                Row(Modifier.fillMaxWidth().padding(Tok.space.xs), verticalAlignment = Alignment.CenterVertically) {
                    IconBtn(onClose) { Icon(Ico.Close, "닫기") }; Text("$title (${lines.size}줄)", Modifier.weight(1f), style = Tok.text.heading)
                    IconBtn({ copyText(context, text.take(200_000)) }) { Icon(Ico.Copy, "복사") }
                }
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(Tok.space.lg)) { itemsIndexed(lines) { _, l -> Text(l.ifEmpty { " " }, style = Tok.text.code) } }
            }
        }
    }
}

// ---- 입력창 ----

@Composable
private fun RoundIcon(onClick: () -> Unit, enabled: Boolean, content: @Composable () -> Unit) {
    val c = Tok.color
    CompositionLocalProvider(LocalContentColor provides c.onFill) { IconBtn(onClick, Modifier.padding(Tok.space.xxs).background(if (enabled) c.fill else c.faint, Tok.shape.button), enabled, content) }
}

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
fun Composer(draftKey: String, thread: ThreadInfo?, project: Project?, running: Boolean, stopping: Boolean, onStop: () -> Unit, busy: Boolean = false, onSend: (String, String?, String?) -> Unit) {
    val active = LocalProfile.current
    val config by active.session.config.collectAsStateWithLifecycle()
    val tick by active.composerTick.collectAsStateWithLifecycle()
    var text by remember(draftKey, tick) { mutableStateOf(active.composer[draftKey].orEmpty()) }
    var wanted by remember(draftKey) { mutableStateOf(active.choice[draftKey] ?: (null to null)) }
    var picker by remember { mutableStateOf(false) }
    val pick = pickProfile(config?.document, wanted, thread, project)
    val c = Tok.color
    Box(Modifier.fillMaxWidth().border(Tok.stroke.line, c.edge, Tok.shape.sheet)) {
        Column(Modifier.padding(start = Tok.space.lg, end = Tok.space.sm, top = Tok.space.lg, bottom = Tok.space.sm)) {
            BasicTextField(text, { text = it; active.composer[draftKey] = it }, Modifier.fillMaxWidth().padding(end = Tok.space.md).heightIn(min = Tok.size.composerMin, max = Tok.size.composerMax),
                textStyle = Tok.text.body.copy(color = c.ink), cursorBrush = SolidColor(c.ink),
                decorationBox = { inner -> Box { if (text.isEmpty()) Text(if (running) "다음에 할 일을 대기열에 넣기" else "무엇을 할까요?", style = Tok.text.body, color = c.faint); inner() } })
            Spacer(Modifier.height(Tok.space.md))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { Row(Modifier.offset(x = -Tok.space.md).clip(Tok.shape.button).clickable { picker = true }.padding(horizontal = Tok.space.md, vertical = Tok.space.md), verticalAlignment = Alignment.CenterVertically) {
                    Text(pick?.first?.let { it.str("name") ?: it.str("id") } ?: "프로파일 없음", Modifier.weight(1f, fill = false), style = Tok.text.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    pick?.second?.takeIf { ConfigDoc.thinking(config!!.document, pick.first).size > 1 }?.let { Text("  ${it.str("label") ?: it.str("id")}", style = Tok.text.label, color = c.sub, maxLines = 1) }
                    Icon(Ico.Down, "프로파일 고르기", Modifier.size(Tok.size.iconS), tint = c.sub)
                } }
                // 단추는 하나다. 쓴 글이 있으면 언제나 보낼 수 있고, 비어 있으면 작업 중에는 중단, 아니면 꺼진 보내기다.
                val send = if (running) "대기열에 넣기" else "보내기"
                when {
                    text.isNotBlank() -> RoundIcon({
                        if (pick == null) picker = true
                        else if (!busy) { val t = text.trim(); text = ""; active.composer.remove(draftKey); onSend(t, pick.first.str("id"), pick.second?.str("id")) }
                    }, true) { Icon(Ico.Send, send) }
                    running -> RoundIcon(onStop, !stopping) { if (stopping) Spinner() else Icon(Ico.Stop, "중단") }
                    else -> RoundIcon({}, false) { if (busy) Spinner() else Icon(Ico.Send, send) }
                }
            }
        }
    }
    if (picker) ProfileSheet(config?.document, pick, { picker = false }) { p, t -> wanted = p to t; active.choice[draftKey] = p to t }
}

@Composable
private fun ProfileSheet(doc: JsonObject?, pick: Pair<JsonObject, JsonObject?>?, onDismiss: () -> Unit, onPick: (String, String?) -> Unit) {
    val nav = LocalNav.current
    ModalBottomSheet(onDismiss, shape = Tok.shape.sheetTop, containerColor = Tok.color.bg, tonalElevation = Tok.space.none, dragHandle = null) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(top = Tok.space.lg, bottom = Tok.space.xl)) {
            val list = doc?.let(ConfigDoc::chat).orEmpty().filter { it.bool("hidden") != true || it.str("id") == pick?.first?.str("id") }
            if (list.isEmpty()) { Hint("설치한 모델 없음", Modifier.padding(horizontal = Tok.space.xl, vertical = Tok.space.lg)); BigButton("백엔드와 모델 설치", { onDismiss(); nav.go(Screen.Settings) }, Modifier.padding(horizontal = Tok.space.xl)) }
            list.forEach { p ->
                val id = p.str("id")!!; val on = id == pick?.first?.str("id"); val levels = ConfigDoc.thinking(doc!!, p)
                Row(Modifier.fillMaxWidth().clickable { onPick(id, p.str("default_thinking")) }.padding(horizontal = Tok.space.xl, vertical = Tok.space.lg), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(p.str("name") ?: id, style = Tok.text.body)
                        val s = ConfigDoc.settings(doc, p); Hint(listOfNotNull(ConfigDoc.modelOf(doc, p)?.str("name")?.takeIf { it != p.str("name") }, deviceLabel(s.str("device")), s.int("context_per_slot")?.let { "컨텍스트 ${tokens(it)}" }).joinToString(", "))
                    }
                    Mark(on)
                }
                if (on && levels.size > 1) FlowRow(Modifier.padding(horizontal = Tok.space.xl), Arrangement.spacedBy(Tok.space.md)) {
                    levels.forEach { l -> Pick(l.str("label") ?: l.str("id")!!, l.str("id") == pick?.second?.str("id"), { onPick(id, l.str("id")) }) }
                }
            }
            TextBtn({ onDismiss(); nav.go(Screen.Profiles) }, Modifier.padding(horizontal = Tok.space.lg, vertical = Tok.space.sm)) { Text("프로파일 관리") }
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
        Column(Modifier.padding(horizontal = Tok.space.lg, vertical = Tok.space.md), Arrangement.spacedBy(Tok.space.md)) {
            ConnBanner(active); ErrorNotice(act)
            Composer("new", null, project, false, false, {}, busy = act.busy) { text, profile, thinking ->
                act.run {
                    val t = try { session.createThread(requireNotNull(project) { "워크스페이스를 먼저 추가하세요." }.id) } catch (e: Exception) { active.composer["new"] = text; active.composerTick.value++; throw e }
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
                Row2(p.name, p.path + (p.git?.branch?.let { "\n$it" + if (p.git?.dirty == true) ", 변경 있음" else "" } ?: ""), Ico.Folder, trailing = { Mark(p.id == project?.id) }) { chosen = p.id }
            }
        }
        if (project?.approvalPolicy == "full") Notice("모두 자동 승인")
    }
}
