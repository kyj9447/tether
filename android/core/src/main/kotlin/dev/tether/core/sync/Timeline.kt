package dev.tether.core.sync

import dev.tether.core.model.ThreadEvent
import dev.tether.core.model.bool
import dev.tether.core.model.int
import dev.tether.core.model.long
import dev.tether.core.model.obj
import dev.tether.core.model.objects
import dev.tether.core.model.str
import kotlinx.serialization.json.JsonObject

data class ApprovalRequest(val name: String, val summary: String, val arguments: JsonObject, val diff: String?)
/** [request] 는 서브에이전트가 대신 요청한 승인일 때 그 도구와 인자. 도구 항목 자체는 subagent 다. */
data class ApprovalInfo(val id: String, val decision: String?, val expired: Boolean = false, val reason: String? = null, val request: ApprovalRequest? = null) {
    val open get() = decision == null && !expired
}

/** 도구가 만든 그림이나 영상. */
data class MadeFile(val path: String, val video: Boolean)
/** 도구로 부른 서브에이전트. */
data class SubagentInfo(val threadId: String, val profileId: String?, val profile: String, val thinking: String?)

sealed interface TimelineItem {
    val key: String

    data class User(override val key: String, val text: String, val clientId: String?, val profileId: String?, val thinking: String?, val at: Long, /** 작업 중에 끼워 넣은 지시 */ val steered: Boolean = false) : TimelineItem
    data class Assistant(override val key: String, val text: String, val done: Boolean) : TimelineItem
    data class Reasoning(override val key: String, val text: String, val done: Boolean, val startedAt: Long, val endedAt: Long?) : TimelineItem
    data class Tool(
        override val key: String, val name: String, val summary: String, val arguments: JsonObject,
        val output: String, val running: Boolean, val ok: Boolean?, val exitCode: Int?, val truncated: Boolean, val diff: String?,
        val approval: ApprovalInfo?, val files: List<MadeFile> = emptyList(), val subagent: SubagentInfo? = null,
    ) : TimelineItem
    data class Compacted(override val key: String, val before: Long, val after: Long) : TimelineItem
    data class TurnEnd(override val key: String, val status: String, val error: String?, val inputTokens: Long?, val outputTokens: Long?, val durationMs: Long?) : TimelineItem
}

/** 진행 중인 작업이 끝나기를 기다리는 글. [steered] 면 다음 단계에서 끼워 넣는다. */
data class QueuedMessage(val clientId: String, val text: String, val steered: Boolean = false)

/** 이벤트를 화면 항목으로 접는다. 저장된 이벤트를 다시 먹이면 항상 같은 결과가 나온다. */
class TimelineBuilder(private val maxLiveOutput: Int = 200_000) {
    private val items = ArrayList<TimelineItem>()
    private val index = HashMap<String, Int>()
    private val text = HashMap<String, StringBuilder>()
    private val dirty = HashSet<String>()
    private var turnStartedAt = 0L
    private val waiting = LinkedHashMap<String, QueuedMessage>()
    val queue: List<QueuedMessage> get() = waiting.values.toList()
    var activeTurn: String? = null; private set
    /** 진행 중인 작업이 멈춰 기다리는 이유: slot, memory, busy */
    var waitingFor: String? = null; private set

    fun apply(e: ThreadEvent) {
        val d = e.data
        val id = d.str("item_id") ?: "seq${e.seq}"
        when (e.type) {
            "turn.started" -> {
                activeTurn = e.turnId ?: "?"
                waitingFor = null
                turnStartedAt = e.at
                waiting.remove(d.str("client_id"))
                add(TimelineItem.User("u${e.seq}", d.str("text").orEmpty(), d.str("client_id"), d.str("profile_id") ?: d.str("catalog_id"), d.str("thinking") ?: d.str("effort"), e.at))
            }
            "turn.steered" -> { waiting.remove(d.str("client_id")); add(TimelineItem.User("u${e.seq}", d.str("text").orEmpty(), d.str("client_id"), null, null, e.at, steered = true)) }
            "turn.waiting" -> waitingFor = d.str("reason")
            "queue.added" -> d.str("client_id")?.let { waiting[it] = QueuedMessage(it, d.str("text").orEmpty()) }
            "queue.steered" -> d.str("client_id")?.let { c -> waiting.computeIfPresent(c) { _, q -> q.copy(steered = true) } }
            "queue.removed" -> waiting.remove(d.str("client_id"))
            "message.delta" -> { touch("m$id") { TimelineItem.Assistant("m$id", "", false) }; stream("m$id", d.str("text")) }
            "message.completed" -> { touch("m$id") { TimelineItem.Assistant("m$id", "", false) }; finish("m$id"); update("m$id") { (it as TimelineItem.Assistant).copy(text = d.str("text").orEmpty(), done = true) } }
            "reasoning.delta" -> { touch("r$id") { TimelineItem.Reasoning("r$id", "", false, e.at, null) }; stream("r$id", d.str("text")) }
            "reasoning.completed" -> { touch("r$id") { TimelineItem.Reasoning("r$id", "", false, e.at, null) }; finish("r$id"); update("r$id") { (it as TimelineItem.Reasoning).copy(text = d.str("text").orEmpty(), done = true, endedAt = e.at) } }
            "tool.started" -> {
                touch("t$id") { newTool(id, d) }
                update("t$id") { (it as TimelineItem.Tool).copy(name = d.str("name") ?: it.name, summary = d.str("summary") ?: it.summary, arguments = d["arguments"] as? JsonObject ?: it.arguments, running = true) }
            }
            "tool.output" -> { touch("t$id") { newTool(id, d) }; stream("t$id", d.str("text")) }
            "tool.completed" -> {
                touch("t$id") { newTool(id, d) }
                finish("t$id")
                update("t$id") {
                    (it as TimelineItem.Tool).copy(output = d.str("output") ?: it.output, running = false, ok = d.bool("ok"), exitCode = d.int("exit_code"),
                        truncated = d.bool("truncated") ?: false, diff = d.str("diff")?.takeIf(String::isNotBlank),
                        files = d.objects("files").mapNotNull { f -> f.str("path")?.let { p -> MadeFile(p, f.str("kind") == "video") } })
                }
            }
            "subagent.started" -> {
                touch("t$id") { newTool(id, d) }
                update("t$id") { (it as TimelineItem.Tool).copy(subagent = SubagentInfo(d.str("thread_id").orEmpty(), d.str("profile_id"), d.str("profile").orEmpty(), d.str("thinking"))) }
            }
            "approval.requested" -> {
                touch("t$id") { newTool(id, d) }
                update("t$id") { (it as TimelineItem.Tool).copy(approval = ApprovalInfo(d.str("approval_id").orEmpty(), null, request = if (d.str("subagent") == null) null else
                    ApprovalRequest(d.str("name").orEmpty(), d.str("summary").orEmpty(), d.obj("arguments"), d.str("diff")?.takeIf(String::isNotBlank))),
                    diff = d.str("diff")?.takeIf { s -> s.isNotBlank() && d.str("subagent") == null } ?: it.diff) }
            }
            "approval.resolved" -> {
                val aid = d.str("approval_id")
                items.forEachIndexed { i, it ->
                    if (it is TimelineItem.Tool && it.approval?.id == aid) items[i] = it.copy(approval = ApprovalInfo(aid.orEmpty(), d.str("decision") ?: "deny", reason = d.str("reason")),
                        // 거부한 변경은 실제로 일어나지 않았으므로 줄 수를 완료된 것처럼 보이지 않는다.
                        diff = if (d.str("decision") == "deny") null else it.diff)
                }
            }
            "context.compacted" -> add(TimelineItem.Compacted("c${e.seq}", d.long("before_tokens") ?: 0, d.long("after_tokens") ?: 0))
            "turn.completed" -> {
                settle(e.at)
                val usage = d.obj("usage")
                add(TimelineItem.TurnEnd("e${e.seq}", d.str("status") ?: "completed", d.str("error"), usage.long("input_tokens"), usage.long("output_tokens"),
                    if (turnStartedAt > 0 && e.at >= turnStartedAt) e.at - turnStartedAt else null))
                activeTurn = null
                waitingFor = null
                waiting.replaceAll { _, q -> q.copy(steered = false) }
            }
        }
    }

    fun snapshot(): List<TimelineItem> {
        dirty.toList().forEach { flush(it) }
        dirty.clear()
        return items.toList()
    }

    /** 턴이 끝났는데 완료 이벤트가 없는 항목(중단·재시작)을 닫는다. */
    private fun settle(at: Long) {
        text.keys.toList().forEach { flush(it) }
        text.clear(); dirty.clear()
        items.forEachIndexed { i, it ->
            items[i] = when (it) {
                is TimelineItem.Assistant -> if (it.done) it else it.copy(done = true)
                is TimelineItem.Reasoning -> if (it.done) it else it.copy(done = true, endedAt = at)
                is TimelineItem.Tool -> {
                    val a = it.approval?.let { a -> if (a.open) a.copy(expired = true) else a }
                    if (it.running || a !== it.approval) it.copy(running = false, approval = a) else it
                }
                else -> it
            }
        }
    }

    private fun newTool(id: String, d: JsonObject) = TimelineItem.Tool("t$id", d.str("name") ?: "tool", d.str("summary").orEmpty(),
        d.obj("arguments"), "", false, null, null, false, null, null)

    private fun add(item: TimelineItem) { index[item.key] = items.size; items.add(item) }
    private inline fun touch(key: String, create: () -> TimelineItem) { if (key !in index) add(create()) }
    private inline fun update(key: String, f: (TimelineItem) -> TimelineItem) { val i = index.getValue(key); items[i] = f(items[i]) }
    private fun finish(key: String) { flush(key); text.remove(key); dirty.remove(key) }

    private fun stream(key: String, more: String?) {
        if (more.isNullOrEmpty()) return
        val sb = text.getOrPut(key) { StringBuilder() }
        sb.append(more)
        if (key.startsWith("t") && sb.length > maxLiveOutput * 2) sb.delete(0, sb.length - maxLiveOutput)
        dirty.add(key)
    }

    private fun flush(key: String) {
        val s = text[key]?.toString() ?: return
        update(key) {
            when (it) {
                is TimelineItem.Assistant -> it.copy(text = s)
                is TimelineItem.Reasoning -> it.copy(text = s)
                is TimelineItem.Tool -> it.copy(output = s)
                else -> it
            }
        }
    }
}
