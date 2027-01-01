package dev.tether.core.sync

import dev.tether.core.model.ThreadEvent
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames

enum class PendingState { SENDING, UNKNOWN, ACCEPTED, FAILED }

/** 아직 이벤트로 확인되지 않은 보낸 메시지. 같은 [clientId] 로만 다시 보내므로 두 번 실행되지 않는다. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class PendingTurn(
    val threadId: String, val clientId: String, val text: String,
    // 0.1 버전이 저장해 둔 것도 읽는다
    @JsonNames("catalog_id") val profileId: String? = null, @JsonNames("effort") val thinking: String? = null,
    val createdAt: Long, val state: PendingState, val error: String? = null,
)

/** 기기 안의 이벤트 보관소. 구현은 append 를 한 트랜잭션으로 처리해야 한다. */
interface EventStore {
    suspend fun lastSeq(threadId: String): Long
    suspend fun load(threadId: String): List<ThreadEvent>
    /** [events] 는 lastSeq+1 부터 빈틈없이 이어진다. */
    suspend fun append(threadId: String, events: List<ThreadEvent>)
    suspend fun clear(threadId: String)

    suspend fun pending(): List<PendingTurn>
    suspend fun putPending(turn: PendingTurn)
    suspend fun removePending(clientId: String)

    /** 목록·설정 등 오프라인 표시용 JSON 캐시. */
    suspend fun getCache(key: String): String?
    suspend fun putCache(key: String, value: String?)
    /** 서버가 바뀌었을 때 모두 지운다. */
    suspend fun clearAll()
}

/** 완료 이벤트가 전체 본문을 담으므로 그 전의 delta 는 보관할 필요가 없다. */
fun supersededDeltaType(type: String): String? = when (type) {
    "message.completed" -> "message.delta"
    "reasoning.completed" -> "reasoning.delta"
    "tool.completed" -> "tool.output"
    else -> null
}

class MemoryEventStore : EventStore {
    private val events = HashMap<String, MutableList<ThreadEvent>>()
    private val last = HashMap<String, Long>()
    private val turns = LinkedHashMap<String, PendingTurn>()
    private val cache = HashMap<String, String>()

    override suspend fun lastSeq(threadId: String) = synchronized(this) { last[threadId] ?: 0 }
    override suspend fun load(threadId: String) = synchronized(this) { events[threadId].orEmpty().toList() }
    override suspend fun append(threadId: String, events: List<ThreadEvent>) = synchronized(this) {
        var expect = (last[threadId] ?: 0) + 1
        events.forEach { check(it.seq == expect++) { "seq 불연속" } }
        this.events.getOrPut(threadId) { ArrayList() }.addAll(events)
        if (events.isNotEmpty()) last[threadId] = events.last().seq
    }
    override suspend fun clear(threadId: String) = synchronized(this) { events.remove(threadId); last.remove(threadId); Unit }
    override suspend fun pending() = synchronized(this) { turns.values.toList() }
    override suspend fun putPending(turn: PendingTurn) = synchronized(this) { turns[turn.clientId] = turn }
    override suspend fun removePending(clientId: String) = synchronized(this) { turns.remove(clientId); Unit }
    override suspend fun getCache(key: String) = synchronized(this) { cache[key] }
    override suspend fun putCache(key: String, value: String?) = synchronized(this) { if (value == null) cache.remove(key) else cache[key] = value; Unit }
    override suspend fun clearAll() = synchronized(this) { events.clear(); last.clear(); turns.clear(); cache.clear() }
}
