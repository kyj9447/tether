package dev.tether.core.sync

import dev.tether.core.model.*
import dev.tether.core.rpc.RpcException
import dev.tether.core.rpc.TetherApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import java.util.UUID

/**
 * 프로필 하나의 앱 쪽 상태 전부. 화면은 여기의 StateFlow 만 본다.
 * 연결이 없을 때는 마지막으로 받은 목록과 이벤트를 보여 준다.
 */
class TetherSession(
    private val scope: CoroutineScope,
    val store: EventStore,
    val connection: ConnectionManager,
    private val now: () -> Long = System::currentTimeMillis,
) {
    val conn: StateFlow<ConnState> get() = connection.state

    private val _projects = MutableStateFlow<List<Project>>(emptyList())
    val projects: StateFlow<List<Project>> = _projects
    private val _threads = MutableStateFlow<List<ThreadInfo>>(emptyList())
    val threads: StateFlow<List<ThreadInfo>> = _threads
    private val _config = MutableStateFlow<ConfigSnapshot?>(null)
    val config: StateFlow<ConfigSnapshot?> = _config
    private val _adapters = MutableStateFlow<List<Adapter>>(emptyList())
    val adapters: StateFlow<List<Adapter>> = _adapters
    private val _jobs = MutableStateFlow<List<ServerJob>>(emptyList())
    /** 서버의 설치·내려받기 작업. 최근 것이 앞에 온다. */
    val jobs: StateFlow<List<ServerJob>> = _jobs
    private val _pending = MutableStateFlow<List<PendingTurn>>(emptyList())
    val pending: StateFlow<List<PendingTurn>> = _pending
    private val _syncError = MutableStateFlow<String?>(null)
    val syncError: StateFlow<String?> = _syncError

    private val _refreshes = MutableStateFlow(0)
    /** 서버에서 목록을 끝까지 받은 횟수. 0 이면 [threads] 는 지난번에 저장해 둔 것이다. */
    val refreshes: StateFlow<Int> = _refreshes

    private val syncs = java.util.concurrent.ConcurrentHashMap<String, ThreadSync>()
    private val holders = HashMap<String, Int>()
    private val syncLock = Mutex()
    private val sendLock = Mutex()
    private val loaded = CompletableDeferred<Unit>()
    private var link: Link? = null

    init {
        scope.launch {
            restore()
            loaded.complete(Unit)
            connection.state.collect { s ->
                if (s is ConnState.Online) onOnline(s.link) else if (link != null) onOffline()
            }
        }
    }

    val api: TetherApi? get() = (connection.state.value as? ConnState.Online)?.link?.api
    fun requireApi(): TetherApi = api ?: throw RpcException.OutcomeUnknown("서버에 연결되어 있지 않습니다.")

    // ---- 대화 동기화 ----

    /** 대화를 열어 동기화를 시작한다. 연 횟수만큼 [release] 해야 닫힌다. */
    suspend fun open(threadId: String): ThreadSync = syncLock.withLock {
        val s = syncs[threadId] ?: ThreadSync(threadId, store, scope, onEvents = { onStored(it) }).also { s ->
            syncs[threadId] = s
            link?.let { s.attach(feed(it.api)) }
        }
        holders[threadId] = (holders[threadId] ?: 0) + 1
        s
    }

    suspend fun release(threadId: String) = syncLock.withLock {
        val n = (holders[threadId] ?: return@withLock) - 1
        if (n > 0) holders[threadId] = n else close(threadId)
    }

    /** 구독 해제까지 잠금 안에서 끝내야, 바로 다시 연 구독을 뒤늦게 해제하는 일이 없다. */
    private suspend fun close(threadId: String) {
        holders.remove(threadId)
        val s = syncs.remove(threadId) ?: return
        s.close()
        try { api?.unsubscribe(threadId) } catch (_: RpcException) {}
    }

    private fun feed(api: TetherApi) = object : EventFeed {
        override suspend fun subscribe(threadId: String, afterSeq: Long) = api.subscribe(threadId, afterSeq)
        override suspend fun unsubscribe(threadId: String) = api.unsubscribe(threadId)
    }

    private suspend fun onStored(events: List<ThreadEvent>) {
        // 이벤트로 확인된 보낸 메시지는 보관함에서 뺀다.
        events.mapNotNull { it.clientId() }.forEach { cid ->
            if (_pending.value.any { it.clientId == cid }) { store.removePending(cid); _pending.update { l -> l.filterNot { it.clientId == cid } } }
        }
    }

    private suspend fun onOnline(l: Link) {
        link = l
        // 서버(상태 폴더)가 바뀌었으면 seq 를 비교할 수 없으므로 캐시를 버린다.
        val known = store.getCache("server_id")
        if (known != null && l.hello.serverId.isNotEmpty() && known != l.hello.serverId) {
            store.clearAll(); _pending.value = emptyList(); _threads.value = emptyList(); _projects.value = emptyList()
            syncLock.withLock { syncs.values.forEach { it.close() }; syncs.clear(); holders.clear() }
        }
        store.putCache("server_id", l.hello.serverId)

        scope.launch {
            for (n in l.rpc.notifications) when (n.method) {
                "event" -> runCatching { TetherJson.decodeFromJsonElement(ThreadEvent.serializer(), n.params) }.getOrNull()
                    ?.let { e -> syncs[e.threadId]?.onEvent(e) }
                "job.changed" -> runCatching { TetherJson.decodeFromJsonElement(ServerJob.serializer(), n.params["job"]!!) }.getOrNull()?.let { mergeJob(it) }
                "thread.changed" -> runCatching { TetherJson.decodeFromJsonElement(ThreadInfo.serializer(), n.params["thread"]!!) }.getOrNull()
                    ?.let { t -> if (n.params.obj("thread").bool("deleted") == true) forget(t.id) else { mergeThread(t); syncs[t.id]?.onRemoteSeq(t.lastSeq) } }
            }
        }
        syncLock.withLock { syncs.values.forEach { it.attach(feed(l.api)) } }
        scope.launch {
            try {
                l.api.watchThreads()
                refreshAll(l.api)
                refreshJobs(l.api)
                _syncError.value = null
            } catch (e: CancellationException) { throw e } catch (e: Exception) { _syncError.value = e.message }
        }
        scope.launch { resendUnknown() }
    }

    private suspend fun onOffline() {
        link = null
        syncLock.withLock { syncs.values.forEach { it.detach() } }
    }

    suspend fun refreshAll(api: TetherApi = requireApi()) {
        refreshProjects(api); refreshConfig(api); refreshThreads(api)
        _adapters.value = api.adapters()
        store.putCache("adapters", TetherJson.encodeToString(ListSerializer(Adapter.serializer()), _adapters.value))
        _refreshes.update { it + 1 }
    }

    suspend fun refreshProjects(api: TetherApi = requireApi()) {
        _projects.value = api.projects()
        store.putCache("projects", TetherJson.encodeToString(ListSerializer(Project.serializer()), _projects.value))
    }

    suspend fun refreshConfig(api: TetherApi = requireApi()): ConfigSnapshot = api.config().also {
        _config.value = it
        store.putCache("config", TetherJson.encodeToString(ConfigSnapshot.serializer(), it))
    }

    /** 요청한 작업이 알림보다 먼저 보이게 한다. */
    fun mergeJob(j: ServerJob) {
        val old = _jobs.value.firstOrNull { it.id == j.id }
        _jobs.update { l -> if (j.state == "deleted") l.filterNot { it.id == j.id } else if (l.any { it.id == j.id }) l.map { if (it.id == j.id) j else it } else listOf(j) + l }
        // 모델을 받으면 서버가 설정에 등록한다
        if (j.state == "done" && old?.state != "done") scope.launch { try { refreshConfig() } catch (_: RpcException) {} }
    }
    suspend fun refreshJobs(api: TetherApi = requireApi()) { _jobs.value = api.jobs() }

    /** 목록을 받는 동안 도착한 변경. 값이 null 이면 삭제다. 받은 목록보다 우선한다. */
    private val changedMeanwhile = java.util.concurrent.ConcurrentHashMap<String, java.util.Optional<ThreadInfo>>()

    suspend fun refreshThreads(api: TetherApi = requireApi()) {
        changedMeanwhile.clear()
        val all = ArrayList<ThreadInfo>()
        for (archived in listOf(false, true)) {
            var cursor: String? = null
            var pages = 0
            do {
                val p = api.threads(null, archived, 100, cursor)
                all += p.items; cursor = p.nextCursor
            } while (cursor != null && ++pages < 20)
        }
        // 목록을 받는 동안 도착한 더 새로운 알림을 덮어쓰지 않는다.
        _threads.update { cur ->
            val old = cur.associateBy { it.id }; val late = changedMeanwhile.toMap()
            (all.distinctBy { it.id }.filterNot { it.id in late }.map { n -> old[n.id]?.takeIf { it.lastSeq > n.lastSeq } ?: n } + late.values.mapNotNull { it.orElse(null) }).sortedByDescending { it.updatedAt }
        }
        saveThreads()
    }

    private suspend fun mergeThread(t: ThreadInfo) {
        changedMeanwhile[t.id] = java.util.Optional.of(t)
        _threads.update { l -> (l.filterNot { it.id == t.id } + t).sortedByDescending { it.updatedAt } }
        saveThreads()
    }

    private suspend fun saveThreads() =
        store.putCache("threads", TetherJson.encodeToString(ListSerializer(ThreadInfo.serializer()), _threads.value.take(300)))

    private suspend fun restore() {
        suspend fun <T> read(key: String, s: kotlinx.serialization.KSerializer<T>): T? =
            store.getCache(key)?.let { runCatching { TetherJson.decodeFromString(s, it) }.getOrNull() }
        read("projects", ListSerializer(Project.serializer()))?.let { _projects.value = it }
        read("threads", ListSerializer(ThreadInfo.serializer()))?.let { _threads.value = it }
        read("config", ConfigSnapshot.serializer())?.let { _config.value = it }
        read("adapters", ListSerializer(Adapter.serializer()))?.let { _adapters.value = it }
        // 앱이 죽기 전에 보내던 것은 결과를 모르는 상태로 되살린다.
        val turns = store.pending().map { if (it.state == PendingState.SENDING) it.copy(state = PendingState.UNKNOWN) else it }
        turns.forEach { store.putPending(it) }
        _pending.value = turns
    }

    // ---- 보내기 ----

    /**
     * 메시지를 보낸다. 먼저 기기에 저장하므로 결과를 모른 채 끊겨도 같은 client_id 로 다시 보낼 수 있고,
     * 서버는 같은 client_id 를 한 번만 실행한다. 작업 중이면 서버의 대기열에 들어간다.
     */
    suspend fun send(threadId: String, text: String, profileId: String?, thinking: String?) {
        loaded.await()
        val t = PendingTurn(threadId, UUID.randomUUID().toString(), text, profileId, thinking, now(), PendingState.SENDING)
        save(t)
        deliver(t)
    }

    suspend fun retry(clientId: String) {
        val t = _pending.value.firstOrNull { it.clientId == clientId } ?: return
        if (t.state == PendingState.FAILED || t.state == PendingState.UNKNOWN) deliver(t)
    }

    /** 서버가 거절한 메시지만 버릴 수 있다. 결과를 모르는 메시지는 이미 실행 중일 수 있다. */
    suspend fun discard(clientId: String): PendingTurn? {
        val t = _pending.value.firstOrNull { it.clientId == clientId && it.state == PendingState.FAILED } ?: return null
        store.removePending(clientId)
        _pending.update { l -> l.filterNot { it.clientId == clientId } }
        return t
    }

    private suspend fun resendUnknown() {
        _pending.value.filter { it.state == PendingState.UNKNOWN }.sortedBy { it.createdAt }.forEach { deliver(it) }
    }

    private suspend fun deliver(turn: PendingTurn) = sendLock.withLock {
        // 기다리는 동안 이벤트로 이미 확인됐을 수 있다.
        val t = _pending.value.firstOrNull { it.clientId == turn.clientId } ?: return@withLock
        if (t.state == PendingState.ACCEPTED) return@withLock
        val a = api
        if (a == null) { save(t.copy(state = PendingState.UNKNOWN, error = null)); return@withLock }
        save(t.copy(state = PendingState.SENDING, error = null))
        try {
            a.startTurn(t.threadId, t.clientId, t.text, t.profileId, t.thinking)
            settle(t.copy(state = PendingState.ACCEPTED, error = null))
        } catch (e: RpcException.Remote) {
            settle(t.copy(state = PendingState.FAILED, error = if (e.kind == "busy") "이 대화에서 다른 작업이 실행 중입니다." else e.message))
        } catch (e: RpcException.OutcomeUnknown) {
            settle(t.copy(state = PendingState.UNKNOWN, error = null))
        }
    }

    private suspend fun save(t: PendingTurn) {
        store.putPending(t)
        _pending.update { l -> if (l.any { it.clientId == t.clientId }) l.map { if (it.clientId == t.clientId) t else it } else l + t }
    }

    /** 응답보다 이벤트가 먼저 와서 이미 지워졌다면 되살리지 않는다. */
    private suspend fun settle(t: PendingTurn) {
        if (_pending.value.any { it.clientId == t.clientId }) {
            save(t)
        }
    }

    // ---- 목록 조작 ----

    suspend fun createThread(projectId: String): ThreadInfo = requireApi().createThread(projectId).also { mergeThread(it) }
    suspend fun renameThread(id: String, title: String) = mergeThread(requireApi().updateThread(id, title = title))
    suspend fun archiveThread(id: String, archived: Boolean) = mergeThread(requireApi().updateThread(id, archived = archived))
    suspend fun deleteThread(id: String) {
        requireApi().deleteThread(id)
        forget(id)
    }

    /** 이 앱이나 다른 기기에서 지운 대화를 휴대폰에서도 지운다. */
    private suspend fun forget(id: String) {
        changedMeanwhile[id] = java.util.Optional.empty()
        syncLock.withLock { close(id) }
        store.clear(id)
        _pending.value.filter { it.threadId == id }.forEach { store.removePending(it.clientId) }
        _pending.update { l -> l.filterNot { it.threadId == id } }
        _threads.update { l -> l.filterNot { it.id == id } }
        saveThreads()
    }

    fun setConfig(snapshot: ConfigSnapshot) { _config.value = snapshot }
}
