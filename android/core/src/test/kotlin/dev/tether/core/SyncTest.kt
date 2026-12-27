package dev.tether.core

import dev.tether.core.model.*
import dev.tether.core.rpc.*
import dev.tether.core.ssh.SshException
import dev.tether.core.sync.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class SyncTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val daemon = FakeDaemon()
    @After fun stop() = scope.cancel()

    private fun manager() = ConnectionManager(scope, {
        val (i, o) = daemon.connect()
        val rpc = RpcClient(i, o, onClose = { runCatching { o.close() } }).start()
        val api = TetherApi(rpc)
        Link(NoSsh, rpc, api, api.hello("t"))
    }, baseDelayMs = 40, maxDelayMs = 100, stableMs = 50)
    private fun session(store: EventStore = MemoryEventStore()) = TetherSession(scope, store, manager()).also { it.connection.start() }

    private fun delta(s: String) = daemon.emit("T", "message.delta") { put("item_id", "m"); put("text", s) }
    private fun ThreadSync.text() = view.value.items.filterIsInstance<TimelineItem.Assistant>().joinToString("") { it.text }
    private suspend fun EventStore.assertComplete(n: Int) = assertEquals((1L..n).toList(), load("T").map { it.seq })

    @Test fun `재생과 실시간이 빈틈없이 이어진다`() = runBlocking {
        repeat(50) { delta("a") }
        val store = MemoryEventStore(); val t = session(store).open("T")
        launch(Dispatchers.Default) { repeat(500) { delta("b"); if (it % 50 == 0) delay(1) } }.join()
        eventually("550개") { t.view.value.lastSeq == 550L && t.view.value.sync == SyncState.LIVE }
        assertEquals("a".repeat(50) + "b".repeat(500), t.text())
        store.assertComplete(550)
    }

    @Test fun `중복은 한 번만 반영한다`() = runBlocking {
        daemon.duplicate = true
        val store = MemoryEventStore(); val t = session(store).open("T")
        repeat(100) { delta("$it,") }
        eventually("100개") { t.view.value.lastSeq == 100L }
        assertEquals((0 until 100).joinToString("") { "$it," }, t.text()); store.assertComplete(100)
    }

    @Test fun `빠진 seq 를 찾으면 다시 구독해 메운다`() = runBlocking {
        val store = MemoryEventStore(); val t = session(store).open("T")
        eventually("구독") { t.view.value.sync == SyncState.LIVE }
        repeat(5) { delta("x") }
        eventually("5") { t.view.value.lastSeq == 5L }
        daemon.dropOnce = 7
        repeat(10) { delta("$it") }
        eventually("15") { t.view.value.lastSeq == 15L }
        assertEquals("xxxxx0123456789", t.text()); store.assertComplete(15)
        assertTrue(daemon.subscribeCalls.contains(6L))
    }

    @Test fun `꼬리가 사라져도 last_seq 로 알아챈다`() = runBlocking {
        lateinit var t: ThreadSync
        var calls = 0
        val feed = object : EventFeed {
            override suspend fun subscribe(threadId: String, afterSeq: Long): Long {
                if (++calls > 1) for (i in afterSeq + 1..3) t.onEvent(ThreadEvent("T", i, type = "message.delta"))
                return 3 // 첫 구독에서는 아무것도 보내지 않는다.
            }
            override suspend fun unsubscribe(threadId: String) = Unit
        }
        t = ThreadSync("T", MemoryEventStore(), scope, stallMs = 80)
        t.attach(feed)
        eventually("꼬리") { t.view.value.lastSeq == 3L && t.view.value.sync == SyncState.LIVE }
        assertEquals(2, calls)
    }

    @Test fun `계속 빠지면 무한히 되풀이하지 않고 알린다`() = runBlocking {
        lateinit var t: ThreadSync
        var calls = 0
        val feed = object : EventFeed {
            override suspend fun subscribe(threadId: String, afterSeq: Long): Long {
                calls++; scope.launch { delay(5); t.onEvent(ThreadEvent("T", 2, type = "message.delta")) }; return 2
            }
            override suspend fun unsubscribe(threadId: String) = Unit
        }
        t = ThreadSync("T", MemoryEventStore(), scope, stallMs = 30, retryBaseMs = 5)
        t.attach(feed)
        eventually("오류 표시") { t.view.value.sync == SyncState.ERROR }
        val n = calls
        delay(300)
        assertEquals(n, calls); assertTrue(n <= 8)
    }

    @Test fun `끊겼다 붙어도 마지막 seq 부터 이어 받는다`() = runBlocking {
        val store = MemoryEventStore(); val t = session(store).open("T")
        eventually("구독") { t.view.value.sync == SyncState.LIVE }
        repeat(20) { delta("a") }
        eventually("20") { t.view.value.lastSeq == 20L }
        repeat(5) { round ->
            daemon.connections.forEach { it.cut() }
            repeat(20) { delta("$round") }
            eventually("round $round") { t.view.value.lastSeq == 20L + (round + 1) * 20 }
        }
        store.assertComplete(120)
        assertEquals("a".repeat(20) + (0 until 5).joinToString("") { "$it".repeat(20) }, t.text())
        assertTrue("처음부터 다시 받지 않는다", daemon.subscribeCalls.drop(1).all { it >= 20 })
    }

    @Test fun `앱을 다시 켜면 저장한 곳부터 이어 받는다`() = runBlocking {
        val store = MemoryEventStore()
        repeat(10) { delta("a") }
        val a = session(store); val t = a.open("T"); eventually("10") { t.view.value.lastSeq == 10L }
        a.connection.stop(); t.close(); daemon.subscribeCalls.clear()
        repeat(3) { delta("b") }
        val t2 = session(store).open("T")
        eventually("13") { t2.view.value.lastSeq == 13L }
        assertEquals("aaaaaaaaaabbb", t2.text()); assertEquals(listOf(10L), daemon.subscribeCalls.toList())
    }

    @Test fun `서버 기록이 초기화되면 캐시를 버린다`() = runBlocking {
        val store = MemoryEventStore()
        store.append("T", (1L..9).map { ThreadEvent("T", it, type = "message.delta") })
        delta("new")
        val t = session(store).open("T")
        eventually("초기화") { t.view.value.lastSeq == 1L && t.text() == "new" }
    }

    @Test fun `결과를 모르면 같은 client_id 로 다시 보내 한 번만 실행된다`() = runBlocking {
        val store = MemoryEventStore(); val s = session(store); val t = s.open("T")
        eventually("온라인") { s.api != null && t.view.value.sync == SyncState.LIVE }
        daemon.cutAfterTurnStart = true
        s.send("T", "안녕", "mock", "low")
        eventually("확인") { s.pending.value.isEmpty() && t.view.value.items.size == 1 }
        assertEquals(1, daemon.turnsStarted.size)
        assertEquals("안녕", (t.view.value.items.single() as TimelineItem.User).text)
        assertTrue(store.pending().isEmpty())
    }

    @Test fun `꺼진 동안 보낸 메시지와 앱 종료 직전 메시지`() = runBlocking {
        val store = MemoryEventStore()
        store.putPending(PendingTurn("T", "cid-1", "먼저", "mock", "low", 1, PendingState.SENDING))
        val s = TetherSession(scope, store, manager()); val t = s.open("T")
        s.send("T", "나중", "mock", "low")
        assertTrue(s.pending.value.all { it.state == PendingState.UNKNOWN })
        s.connection.start()
        eventually("둘 다") { t.view.value.items.size == 2 && s.pending.value.isEmpty() }
        assertEquals(listOf("먼저", "나중"), t.view.value.items.map { (it as TimelineItem.User).text })
    }

    @Test fun `다른 기기에서 지운 대화는 목록과 캐시에서 사라진다`() = runBlocking {
        val store = MemoryEventStore(); repeat(3) { delta("a") }
        val s = session(store); val t = s.open("T"); eventually("받음") { t.view.value.lastSeq == 3L }
        daemon.changed("T"); eventually("목록에 보임") { s.threads.value.any { it.id == "T" } }
        daemon.changed("T", deleted = true); eventually("사라짐") { s.threads.value.none { it.id == "T" } && runBlocking { store.lastSeq("T") } == 0L }
    }

    @Test fun `거절된 메시지는 실패로 남고 되찾을 수 있다`() = runBlocking {
        val s = session(); eventually("온라인") { s.api != null }
        daemon.rejectTurn = "busy" to "x"
        s.send("T", "글", null, null)
        val p = s.pending.value.single(); assertEquals(PendingState.FAILED, p.state)
        assertEquals("글", s.discard(p.clientId)!!.text); assertTrue(s.pending.value.isEmpty())
    }

    @Test fun `풀 수 없는 오류는 자동 재시도하지 않는다`() = runBlocking {
        var n = 0
        val m = ConnectionManager(scope, { n++; throw SshException.AuthFailed("x") }, baseDelayMs = 5, maxDelayMs = 10)
        m.start(); eventually("차단") { m.state.value is ConnState.Blocked }
        delay(200); assertEquals(1, n)
        m.start(); eventually("다시") { n == 2 }
        var k = 0
        val w = ConnectionManager(scope, { k++; throw SshException.Network("x", null) }, baseDelayMs = 5, maxDelayMs = 10)
        w.start(); eventually("계속") { k > 5 }; w.stop()
        assertEquals(ConnState.Offline, w.state.value)
    }
}
