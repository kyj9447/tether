package dev.tether.core.sync

import dev.tether.core.model.ThreadEvent
import dev.tether.core.model.str
import dev.tether.core.rpc.RpcException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** 이벤트 구독에 필요한 최소 기능. 시험에서 바꿔 끼운다. */
interface EventFeed {
    suspend fun subscribe(threadId: String, afterSeq: Long): Long
    suspend fun unsubscribe(threadId: String)
}

enum class SyncState { OFFLINE, SYNCING, LIVE, ERROR }

data class ThreadView(
    val items: List<TimelineItem> = emptyList(),
    val activeTurn: String? = null,
    val lastSeq: Long = 0,
    val sync: SyncState = SyncState.OFFLINE,
    val error: String? = null,
    val loaded: Boolean = false,
    val queue: List<QueuedMessage> = emptyList(),
    val waitingFor: String? = null,
)

/**
 * 대화 하나의 이벤트를 서버와 맞춘다. 상태는 코루틴 하나만 만지므로 잠금이 없다.
 *
 * - seq 가 마지막+1 인 이벤트만 저장하고 화면에 반영한다. 그 이하는 중복으로 버린다.
 * - 건너뛴 seq 를 보면 마지막 저장 지점부터 다시 구독한다. 진전 없이 반복되면 점점 늦추고, 결국 멈추고 알린다.
 * - 서버가 알려 준 last_seq 에 오래 못 미치면(꼬리 유실) 역시 다시 구독한다.
 */
class ThreadSync(
    private val threadId: String,
    private val store: EventStore,
    private val scope: CoroutineScope,
    private val stallMs: Long = 10_000,
    private val retryBaseMs: Long = 250,
    private val frameMs: Long = 40,
    private val maxFruitless: Int = 6,
    private val onEvents: suspend (List<ThreadEvent>) -> Unit = {},
) {
    private sealed interface Msg {
        class Attach(val feed: EventFeed) : Msg
        object Detach : Msg
        class Event(val event: ThreadEvent) : Msg
        class Subscribed(val gen: Int, val result: Result<Long>) : Msg
        class RemoteSeq(val seq: Long) : Msg
        class Stalled(val gen: Int) : Msg
        object Retry : Msg
    }

    private val inbox = Channel<Msg>(1024)
    private val _view = MutableStateFlow(ThreadView())
    val view: StateFlow<ThreadView> = _view

    private var builder = TimelineBuilder()
    private var last = 0L
    private var feed: EventFeed? = null
    private var gen = 0
    private var subscribing = false
    private var target = 0L
    private var fruitless = 0
    private var subscribeJob: Job? = null
    private var stallJob: Job? = null
    private var sync = SyncState.OFFLINE
    private var error: String? = null

    private val loop = scope.launch { run() }

    suspend fun attach(feed: EventFeed) = inbox.send(Msg.Attach(feed))
    suspend fun detach() = inbox.send(Msg.Detach)
    suspend fun onEvent(e: ThreadEvent) = inbox.send(Msg.Event(e))
    suspend fun onRemoteSeq(seq: Long) = inbox.send(Msg.RemoteSeq(seq))
    suspend fun retry() = inbox.send(Msg.Retry)
    fun close() { loop.cancel(); subscribeJob?.cancel(); stallJob?.cancel(); inbox.close() }

    private suspend fun run() {
        last = store.lastSeq(threadId)
        store.load(threadId).forEach(builder::apply)
        emit(loaded = true)
        val batch = ArrayList<Msg>()
        while (true) {
            batch.clear()
            batch.add(inbox.receive())
            while (batch.size < 1000) batch.add(inbox.tryReceive().getOrNull() ?: break)
            val accepted = ArrayList<ThreadEvent>()
            for (m in batch) if (m is Msg.Event) take(m.event, accepted) else { commit(accepted); handle(m) }
            commit(accepted)
            emit(loaded = true)
            if (batch.size > 1) delay(frameMs)
        }
    }

    private fun take(e: ThreadEvent, accepted: MutableList<ThreadEvent>) {
        val expect = last + 1
        when {
            e.seq < expect -> Unit
            e.seq == expect -> { accepted.add(e); last = e.seq; fruitless = 0 }
            subscribing -> Unit // 새 구독이 빠진 구간부터 다시 보내 준다.
            else -> resubscribe()
        }
    }

    private suspend fun commit(accepted: MutableList<ThreadEvent>) {
        if (accepted.isEmpty()) return
        store.append(threadId, accepted)
        accepted.forEach(builder::apply)
        onEvents(accepted.toList())
        accepted.clear()
        if (last >= target) { stallJob?.cancel(); if (!subscribing && feed != null) sync = SyncState.LIVE } else armStall()
    }

    private suspend fun handle(m: Msg) {
        when (m) {
            is Msg.Attach -> { feed = m.feed; fruitless = 0; error = null; target = 0; subscribe(first = true, delayMs = 0) }
            Msg.Detach -> { feed = null; gen++; subscribing = false; subscribeJob?.cancel(); stallJob?.cancel(); sync = SyncState.OFFLINE }
            is Msg.Subscribed -> if (m.gen == gen) onSubscribed(m.result)
            is Msg.RemoteSeq -> { target = maxOf(target, m.seq); if (feed != null && !subscribing && last < target) armStall() }
            is Msg.Stalled -> if (m.gen == gen && feed != null && !subscribing && last < target) resubscribe()
            Msg.Retry -> if (feed != null) { fruitless = 0; error = null; subscribe(first = false, delayMs = 0) }
            is Msg.Event -> Unit
        }
    }

    private suspend fun onSubscribed(r: Result<Long>) {
        subscribing = false
        r.onSuccess { remote ->
            if (remote < last) {
                // 서버 쪽 대화가 더 짧다: 서버 기록이 초기화된 것이므로 캐시를 버리고 처음부터 받는다.
                store.clear(threadId); builder = TimelineBuilder(); last = 0
                subscribe(first = false, delayMs = 0)
                return
            }
            error = null
            target = remote
            if (last >= target) sync = SyncState.LIVE else { sync = SyncState.SYNCING; armStall() }
        }.onFailure { e ->
            if (e is RpcException.Remote) {
                if (e.kind == "not_found") { sync = SyncState.ERROR; error = "서버에서 삭제된 대화입니다." } else resubscribe(e.message)
            } // 연결이 끊긴 경우는 곧 Detach 가 온다. 응답 시간 초과라면 다시 시도한다.
            else resubscribe(e.message)
        }
    }

    private fun resubscribe(reason: String? = null) {
        if (++fruitless > maxFruitless) {
            gen++; subscribing = false; stallJob?.cancel()
            sync = SyncState.ERROR
            error = reason ?: "대화 기록을 이어 받지 못했습니다. 다시 시도해 주세요."
            return
        }
        subscribe(first = false, delayMs = if (fruitless == 1) 0 else retryBaseMs shl (fruitless - 2).coerceAtMost(6))
    }

    private fun subscribe(first: Boolean, delayMs: Long) {
        val f = feed ?: return
        val g = ++gen
        subscribing = true
        sync = SyncState.SYNCING
        stallJob?.cancel()
        subscribeJob?.cancel()
        val after = last
        subscribeJob = scope.launch {
            if (delayMs > 0) delay(delayMs)
            val r = try {
                if (!first) f.unsubscribe(threadId)
                Result.success(f.subscribe(threadId, after))
            } catch (e: CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }
            inbox.send(Msg.Subscribed(g, r))
        }
    }

    private fun armStall() {
        if (feed == null || subscribing) return
        stallJob?.cancel()
        val g = gen
        stallJob = scope.launch { delay(stallMs); inbox.send(Msg.Stalled(g)) }
    }

    private fun emit(loaded: Boolean) {
        _view.value = ThreadView(builder.snapshot(), builder.activeTurn, last, sync, error, loaded, builder.queue, builder.waitingFor)
    }
}

internal fun ThreadEvent.clientId(): String? = if (type == "turn.started" || type == "queue.added") data.str("client_id") else null
