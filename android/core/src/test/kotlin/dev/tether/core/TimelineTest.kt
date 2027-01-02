package dev.tether.core

import dev.tether.core.model.ThreadEvent
import dev.tether.core.model.TetherJson
import dev.tether.core.sync.*
import org.junit.Assert.*
import org.junit.Test

class TimelineTest {
    private var seq = 0L
    private fun ev(type: String, data: String) = ThreadEvent("T", ++seq, seq * 100, "t1", type, json(data))

    private val turn = listOf(
        ev("turn.started", """{"text":"고쳐 줘","profile_id":"m","thinking":"low","client_id":"c"}"""),
        ev("reasoning.delta", """{"item_id":"r","text":"생각"}"""), ev("reasoning.completed", """{"item_id":"r","text":"생각 끝"}"""),
        ev("approval.requested", """{"approval_id":"a","item_id":"x","name":"shell","summary":"ls","arguments":{"command":"ls"}}"""),
        ev("approval.resolved", """{"approval_id":"a","decision":"approve"}"""),
        ev("tool.started", """{"item_id":"x","name":"shell","arguments":{"command":"ls"},"summary":"ls"}"""),
        ev("tool.output", """{"item_id":"x","text":"a\n"}"""), ev("tool.output", """{"item_id":"x","text":"b\n"}"""),
        ev("tool.completed", """{"item_id":"x","ok":true,"exit_code":0,"output":"a\nb\n","truncated":false,"diff":null}"""),
        ev("message.delta", """{"item_id":"m","text":"다 "}"""), ev("message.delta", """{"item_id":"m","text":"됐"}"""),
        ev("message.completed", """{"item_id":"m","text":"다 됐어요"}"""),
        ev("context.compacted", """{"before_tokens":100,"after_tokens":10}"""), ev("future.event", """{"x":1}"""),
        ev("turn.completed", """{"status":"completed","error":null,"usage":{"input_tokens":5,"output_tokens":7}}"""),
    )

    @Test fun `승인과 도구는 카드 하나로 합쳐진다`() {
        val b = TimelineBuilder(); turn.forEach(b::apply)
        val s = b.snapshot()
        assertEquals(6, s.size)
        val tool = s.filterIsInstance<TimelineItem.Tool>().single()
        assertEquals("approve", tool.approval!!.decision); assertEquals(0, tool.exitCode); assertFalse(tool.running); assertEquals("a\nb\n", tool.output)
        assertEquals("다 됐어요", s.filterIsInstance<TimelineItem.Assistant>().single().text)
        assertEquals(1400L, s.filterIsInstance<TimelineItem.TurnEnd>().single().durationMs)
        assertNull(b.activeTurn)
    }

    @Test fun `대기열은 시작하거나 끼워 넣거나 지우면 빠진다`() {
        val b = TimelineBuilder(); b.apply(turn[0])
        for (c in listOf("x", "y", "z")) b.apply(ev("queue.added", """{"client_id":"$c","text":"$c!","profile_id":"m","thinking":"low"}"""))
        b.apply(ev("queue.steered", """{"client_id":"y"}""")); b.apply(ev("queue.removed", """{"client_id":"x"}"""))
        assertEquals(listOf(QueuedMessage("y", "y!", true), QueuedMessage("z", "z!")), b.queue)
        b.apply(ev("turn.steered", """{"client_id":"y","text":"y!"}"""))
        assertTrue((b.snapshot().last() as TimelineItem.User).steered)
        b.apply(ev("queue.steered", """{"client_id":"z"}""")); b.apply(ev("turn.completed", """{"status":"interrupted"}"""))
        assertEquals(listOf(QueuedMessage("z", "z!")), b.queue)
        b.apply(ev("turn.started", """{"text":"z!","client_id":"z"}""")); assertEquals(emptyList<QueuedMessage>(), b.queue)
    }

    @Test fun `기다리는 이유는 풀리거나 끝나면 사라진다`() {
        val b = TimelineBuilder(); b.apply(turn[0]); assertNull(b.waitingFor)
        b.apply(ev("turn.waiting", """{"reason":"memory"}""")); assertEquals("memory", b.waitingFor)
        b.apply(ev("turn.waiting", """{"reason":null}""")); assertNull(b.waitingFor)
        b.apply(ev("turn.waiting", """{"reason":"slot"}""")); b.apply(ev("turn.completed", """{"status":"interrupted"}""")); assertNull(b.waitingFor)
    }

    @Test fun `delta 를 지우고 재생해도 결과가 같다`() {
        val full = TimelineBuilder(); turn.forEach(full::apply)
        val pruned = TimelineBuilder(); turn.filterNot { it.type.endsWith(".delta") || it.type == "tool.output" }.forEach(pruned::apply)
        // 생각을 시작한 시각만은 첫 delta 에서 온다.
        fun norm(l: List<TimelineItem>) = l.map { if (it is TimelineItem.Reasoning) it.copy(startedAt = 0) else it }
        assertEquals(norm(full.snapshot()), norm(pruned.snapshot()))
        val step = TimelineBuilder(); turn.forEach { step.apply(it); step.snapshot() }
        assertEquals(full.snapshot(), step.snapshot())
    }

    @Test fun `중단된 턴은 열린 항목을 닫는다`() {
        val b = TimelineBuilder(); turn.take(4).forEach(b::apply)
        assertTrue(b.snapshot().filterIsInstance<TimelineItem.Tool>().single().approval!!.open)
        b.apply(ev("message.delta", """{"item_id":"z","text":"중간"}"""))
        b.apply(ev("turn.completed", """{"status":"failed","error":"데몬 재시작","usage":null}"""))
        val s = b.snapshot()
        assertFalse(s.filterIsInstance<TimelineItem.Tool>().single().approval!!.open)
        assertEquals("중간" to true, s.filterIsInstance<TimelineItem.Assistant>().single().let { it.text to it.done })
        assertEquals("데몬 재시작", (s.last() as TimelineItem.TurnEnd).error)
    }

    @Test fun `긴 도구 출력은 끝부분만 메모리에 둔다`() {
        val b = TimelineBuilder(maxLiveOutput = 1000)
        repeat(1000) { b.apply(ev("tool.output", """{"item_id":"x","text":"0123456789"}""")) }
        assertTrue(b.snapshot().filterIsInstance<TimelineItem.Tool>().single().output.length <= 2010)
    }
    @Test fun `승인 요청의 변경 내용과 거부 이유`() {
        fun build(vararg e: ThreadEvent) = TimelineBuilder().also { b -> e.forEach(b::apply) }.snapshot().filterIsInstance<TimelineItem.Tool>().single()
        fun event(n: Long, type: String, d: String) = ThreadEvent("T", n, 1, "t", type, TetherJson.parseToJsonElement(d) as kotlinx.serialization.json.JsonObject)
        val ask = event(1, "approval.requested", """{"approval_id":"a","item_id":"x","name":"edit_file","summary":"f","arguments":{},"diff":"@@ -1 +1 @@\\n-a\\n+b"}""")
        assertTrue(build(ask).diff!!.endsWith("+b"))
        val denied = build(ask, event(2, "approval.resolved", """{"approval_id":"a","decision":"deny","reason":"daemon_restart"}"""))
        assertEquals("daemon_restart", denied.approval!!.reason); assertNull("거부한 변경은 보이지 않는다", denied.diff)
    }
    @Test fun `서브에이전트의 승인은 그 요청을 담아 부모 카드에 붙는다`() {
        val b = TimelineBuilder(); seq = 0
        b.apply(ev("turn.started", """{"text":"x","catalog_id":"old","effort":"low"}"""))
        b.snapshot().first().let { it as TimelineItem.User; assertEquals("old" to "low", it.profileId to it.thinking) }
        b.apply(ev("tool.started", """{"item_id":"s","name":"subagent","arguments":{"task":"고쳐"},"summary":"고쳐"}"""))
        b.apply(ev("subagent.started", """{"item_id":"s","thread_id":"T2","profile_id":"p","profile":"빠름","thinking":"on"}"""))
        b.apply(ev("approval.requested", """{"approval_id":"a","item_id":"s","subagent":"T2","name":"shell","summary":"ls","arguments":{"command":"ls"},"diff":null}"""))
        val t = b.snapshot().filterIsInstance<TimelineItem.Tool>().single()
        assertEquals("subagent", t.name); assertEquals(SubagentInfo("T2", "p", "빠름", "on"), t.subagent); assertEquals("shell", t.approval!!.request!!.name); assertTrue(t.approval!!.open)
        b.apply(ev("approval.resolved", """{"approval_id":"a","decision":"approve"}"""))
        b.apply(ev("tool.completed", """{"item_id":"s","ok":true,"output":"끝","files":[{"path":"/p/a.png","kind":"image"},{"path":"/p/b.webm","kind":"video"}]}"""))
        val u = b.snapshot().filterIsInstance<TimelineItem.Tool>().single(); assertFalse(u.approval!!.open); assertEquals(listOf(false, true), u.files.map { it.video })
    }
    @Test fun `이전 버전이 보관한 보낸 메시지를 읽는다`() {
        val p = TetherJson.decodeFromString(PendingTurn.serializer(), """{"thread_id":"t","client_id":"c","text":"x","catalog_id":"m","effort":"low","created_at":1,"state":"UNKNOWN"}""")
        assertEquals("m" to "low", p.profileId to p.thinking)
    }
}
