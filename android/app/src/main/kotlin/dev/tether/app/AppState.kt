package dev.tether.app

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import dev.tether.design.ThemeChoice
import dev.tether.design.ThemeMode
import dev.tether.app.data.*
import dev.tether.core.image.LinkImageRemote
import dev.tether.core.image.RemoteImages
import dev.tether.core.install.*
import dev.tether.core.model.*
import dev.tether.core.rpc.RpcException
import dev.tether.keys.*
import dev.tether.ssh.*
import dev.tether.core.sync.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class TetherApplication : Application() {
    lateinit var state: AppState private set

    override fun onCreate() {
        super.onCreate()
        state = AppState(this, AppDb(this), KeystoreBox(), JschConnector())
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = state.onForeground()
            override fun onStop(owner: LifecycleOwner) = state.onBackground()
        })
        runCatching {
            getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                private var last: Network? = null
                override fun onAvailable(network: Network) { val moved = last != null && last != network; last = network; state.onNetwork(moved) }
            })
        }
    }
}

/** 새 프로필을 만드는 동안 키 화면을 오가도 유지되는 입력값. */
data class ProfileForm(val id: String? = null, val name: String = "", val host: String = "", val port: String = "22", val user: String = "", val keyId: String? = null, val cloudflare: Boolean = false) {
    constructor(p: Profile) : this(p.id, p.name, p.host, if (p.cloudflare) "22" else p.port.toString(), p.user, p.keyId, p.cloudflare)
    /** 터널은 언제나 HTTPS 포트로 들어간다. */
    val dialPort get() = if (cloudflare) 443 else port.toInt()
    val problem: String? get() = when {
        host.isBlank() || host.any { it.isWhitespace() } -> "호스트 주소를 입력하세요."
        cloudflare && ('.' !in host || host.any { it == '/' || it == ':' }) -> "Cloudflare Tunnel 의 호스트 이름만 입력하세요. 예: ssh.example.com"
        !cloudflare && (port.toIntOrNull() ?: 0) !in 1..65535 -> "포트는 1~65535 사이의 숫자입니다."
        user.isBlank() || user.any { it.isWhitespace() || it == '@' } -> "사용자 이름을 입력하세요."
        keyId == null -> "SSH 키를 고르세요."
        else -> null
    }
}

/** 화면과 무관하게 살아 있는 앱 상태. */
class AppState(val context: Context, private val db: AppDb, box: SecretBox, val connector: SshConnector, private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)) {
    val keys = KeyManager(KeyTable(db), box)
    val profiles = ProfileRepo(db)
    val registrar = RemoteKeyRegistrar(connector, keys)
    private val prefs = context.getSharedPreferences("ui", Context.MODE_PRIVATE)
    /** 앱의 색. 연결에 속하지 않는다. */
    var theme by mutableStateOf(ThemeChoice(runCatching { ThemeMode.valueOf(prefs.getString("theme", "")!!) }.getOrDefault(ThemeMode.SYSTEM), prefs.getInt("theme_main", 0), prefs.getInt("theme_sub", 0)))
        private set
    private val _active = MutableStateFlow<ActiveProfile?>(null)
    val active: StateFlow<ActiveProfile?> = _active
    var form by mutableStateOf(ProfileForm())
    private var backgroundAt = 0L
    private var stopJob: Job? = null
    private var foreground = false

    init {
        val id = prefs.getString("profile", null)
        (profiles.get(id) ?: profiles.profiles.value.firstOrNull())?.let { activate(it.id) }
        form = newForm()
    }

    fun chooseTheme(t: ThemeChoice) {
        theme = t
        prefs.edit().putString("theme", t.mode.name).putInt("theme_main", t.main).putInt("theme_sub", t.sub).apply()
    }

    /** 새 연결의 첫 값. 쓰던 키가 있으면 골라 둔다: 지금 연결의 키, 다른 연결의 키, 마지막에 만든 키 순서. */
    fun newForm(): ProfileForm {
        val have = keys.keys.value.map { it.id }
        val used = listOfNotNull(_active.value?.profile) + profiles.profiles.value.reversed()
        return ProfileForm(keyId = used.map { it.keyId }.firstOrNull { it in have } ?: have.lastOrNull())
    }

    fun activate(id: String) {
        if (_active.value?.id == id) return
        _active.value?.close()
        prefs.edit().putString("profile", id).apply()
        val a = ActiveProfile(id, this, db.eventStore(id))
        _active.value = a
        if (foreground && a.profile?.setupDone == true) a.session.connection.start()
    }

    /** 프로필 내용(주소·키)이 바뀌면 연결을 새로 만든다. */
    fun saveProfile(p: Profile) {
        profiles.save(p)
        if (_active.value?.id == p.id) { _active.value?.close(); _active.value = null }
        activate(p.id)
    }

    fun deleteProfile(id: String) {
        if (_active.value?.id == id) { _active.value?.close(); _active.value = null }
        profiles.delete(id)
        prefs.edit().remove("thread/$id").apply()
        File(context.cacheDir, "images/$id").deleteRecursively()
        profiles.profiles.value.firstOrNull()?.let { activate(it.id) }
    }

    fun onForeground() {
        foreground = true
        stopJob?.cancel()
        val a = _active.value ?: return
        if (a.profile?.setupDone != true) return
        a.session.connection.start()
        if (System.currentTimeMillis() - backgroundAt > 10_000) a.checkAlive()
    }

    /** 푸시 알림을 쓰지 않으므로 뒤에 오래 있으면 연결을 놓는다. 작업은 서버에서 계속된다. */
    fun onBackground() {
        foreground = false
        backgroundAt = System.currentTimeMillis()
        stopJob?.cancel()
        stopJob = scope.launch { delay(120_000); if (!foreground) _active.value?.session?.connection?.stop() }
    }

    fun onNetwork(moved: Boolean) {
        scope.launch {
            val a = _active.value ?: return@launch
            if (!foreground || a.profile?.setupDone != true) return@launch
            if (moved) a.checkAlive() else if (a.session.conn.value is ConnState.Waiting) a.session.connection.start()
        }
    }

    /** 이 프로필에서 마지막으로 본 대화. 앱을 다시 켰을 때 이어서 연다. */
    fun lastThread(profile: String): String? = prefs.getString("thread/$profile", null)
    fun setLastThread(profile: String, thread: String) = prefs.edit().putString("thread/$profile", thread).apply()

    fun asset(name: String): ByteArray = context.assets.open(name).use { it.readBytes() }
}

fun serverOutdated(l: Link) = Version.lower(l.hello.serverVersion, BuildConfig.SERVER_VERSION)
val Link.canUpdate get() = "system.update" in hello.capabilities

/** 앱을 받을 수 있는 페이지. 앱에 정해 둔 저장소를 먼저 쓰고, 없으면 서버가 알려 준 https 주소를 쓴다. */
fun appUpdateUrl(fromServer: String?): String? =
    BuildConfig.RELEASE_BASE_URL.takeIf { it.endsWith("/download") }?.let { it.removeSuffix("/download") + "/latest" } ?: fromServer?.takeIf { it.startsWith("https://") }

/** 지금 쓰고 있는 프로필의 연결·대화·설정 초안·이미지. */
class ActiveProfile(val id: String, private val app: AppState, store: EventStore) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> android.util.Log.w("tether", "작업 실패: ${e.javaClass.simpleName}") })
    val profile get() = app.profiles.get(id)

    private suspend fun openSsh(): SshConnection {
        val p = profile ?: throw SshException.KeyUnusable("연결이 삭제되었습니다.")
        return app.connector.connect(p.target, app.keys.credentials(p.keyId), p.pin)
    }

    val session = TetherSession(scope, store, ConnectionManager(scope, {
        val ssh = openSsh()
        try { openLink(ssh, BuildConfig.VERSION_NAME) } catch (e: Throwable) { ssh.close(); throw e }
    }))
    private val link get() = (session.conn.value as? ConnState.Online)?.link
    val images = RemoteImages(File(app.context.cacheDir, "images/$id"), scope, LinkImageRemote({ link?.api }, { link?.ssh }))
    val draft = ConfigDraft(session, store, scope)
    val setup = SetupController(app, this, ::openSsh)
    /** 대화별로 쓰다 만 글. */
    val composer = ConcurrentHashMap<String, String>()
    /** composer 를 화면 밖에서 바꿨을 때 올린다. */
    val composerTick = MutableStateFlow(0)
    /** 세션별로 고른 프로파일과 thinking. */
    val choice = ConcurrentHashMap<String, Pair<String?, String?>>()

    /** 화면이 닫혀도 끝까지 가야 하는 보내기 작업. */
    fun launchSend(block: suspend () -> Unit) { scope.launch { block() } }
    fun release(threadId: String) { scope.launch { session.release(threadId) } }

    /** 앱을 켜고 처음 목록을 볼 때 한 번만, 서버에서 진행 중인 대화로 데려간다. */
    var resumeArmed = true
    /** 이어서 볼 대화: 마지막에 보던 것이 진행 중이면 그것, 아니면 하나뿐인 진행 중 대화. */
    suspend fun activeThread(): String? {
        session.refreshes.first { it > 0 }
        val on = session.threads.value.filter { it.active && !it.archived }
        return (on.firstOrNull { it.id == app.lastThread(id) } ?: on.singleOrNull())?.id
    }

    /** 서버가 앱보다 낮으면 알린다. 스스로 올릴 수 있는 서버에는 바로 요청한다. */
    init {
        scope.launch {
            session.conn.collect { c ->
                val l = (c as? ConnState.Online)?.link ?: return@collect
                if (serverOutdated(l) && l.canUpdate) try { l.api.requestUpdate() } catch (_: RpcException) {}
            }
        }
    }

    init { scope.launch(Dispatchers.IO) { images.trim(300L * 1024 * 1024) } }

    /** 살아 있는 척하는 연결을 빨리 가려낸다. */
    fun checkAlive() {
        val l = link ?: run { session.connection.start(); return }
        scope.launch {
            val ok = try { withTimeoutOrNull(4_000) { l.api.status() } != null } catch (e: RpcException.Remote) { true } catch (e: RpcException) { false }
            if (!ok && link === l) session.connection.reconnect()
        }
    }

    fun close() { session.connection.stop(); scope.cancel() }
}

/** 서버 설정의 편집본. 적용 전까지는 기기에만 있고, 모델이 꺼져 있거나 오프라인이어도 고칠 수 있다. */
class ConfigDraft(private val session: TetherSession, private val store: EventStore, private val scope: CoroutineScope) {
    data class State(val base: Long, val document: JsonObject)
    private val _state = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = _state

    init {
        scope.launch {
            val rev = store.getCache("draft_rev")?.toLongOrNull()
            val doc = store.getCache("draft")?.let { runCatching { TetherJson.parseToJsonElement(it) as JsonObject }.getOrNull() }
            if (rev != null && doc != null) _state.compareAndSet(null, State(rev, doc))
        }
    }

    fun current(server: ConfigSnapshot?): JsonObject? = _state.value?.document ?: server?.document

    fun edit(change: (JsonObject) -> JsonObject) {
        val server = session.config.value
        _state.update { s ->
            val base = s ?: server?.let { State(it.revision, it.document) } ?: return
            val next = change(base.document)
            if (server != null && next == server.document) null else base.copy(document = next)
        }
        persist()
    }

    fun discard() { _state.value = null; persist() }
    /** 다른 곳에서 설정이 바뀌었을 때 내 편집본을 최신 revision 위에 다시 올린다. */
    fun rebase(revision: Long) { _state.update { it?.copy(base = revision) }; persist() }

    private fun persist() {
        scope.launch {
            val s = _state.value
            store.putCache("draft_rev", s?.base?.toString()); store.putCache("draft", s?.document?.toString())
        }
    }
}

sealed interface SetupPhase {
    data object Idle : SetupPhase
    data class Running(val label: String) : SetupPhase
    data class ConfirmHost(val key: HostKey) : SetupPhase
    data object NeedBundle : SetupPhase
    data class NeedPassphrase(val keyId: String) : SetupPhase
    data class Failed(val message: String, val cause: Throwable? = null, val code: String? = null) : SetupPhase
    data class Done(val version: String, val note: String?, val models: Int = 0) : SetupPhase
}

/** 설치 전에 조사한 사양. 설치가 끝나면 서버가 더 자세히 알려 준다. */
fun Probe.host() = if (cpu == null && memoryBytes == 0L) null else HostInfo(os = osName ?: os, arch = arch, cpu = cpu.orEmpty(), threads = threads, memory = memoryBytes,
    gpus = gpus.map { HostGpu(it.name, it.sharedTotal != null, it.total, sharedTotal = it.sharedTotal) }, npu = npu?.let { HostNpu(it) }, disk = HostDisk(home, 0, freeBytes))

/** 접속 → 조사 → 설치 → hello → 상태 확인을 순서대로 진행한다. 어디서 실패해도 다시 부르면 이어진다. */
class SetupController(private val app: AppState, private val active: ActiveProfile, private val openSsh: suspend () -> SshConnection) {
    data class Extra(val label: String, val state: StepState, val message: String = "")
    data class State(
        val phase: SetupPhase = SetupPhase.Idle,
        val connect: Extra = Extra("SSH 접속", StepState.WAITING),
        val steps: List<StepProgress> = InstallStep.entries.map { StepProgress(it, StepState.WAITING) },
        val hello: Extra = Extra("프로토콜 확인", StepState.WAITING),
        val selfTest: Extra = Extra("서버 상태 확인", StepState.WAITING),
        val host: HostInfo? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    private var job: Job? = null

    fun start(reinstall: Boolean = false) {
        if (job?.isActive == true) return
        _state.value = State(SetupPhase.Running("접속하는 중"))
        job = active.scope.launch { run(reinstall) }
    }
    fun cancel() { job?.cancel(); job = null; _state.value = State() }

    fun confirmHost(key: HostKey) {
        val p = active.profile ?: return
        app.profiles.save(p.copy(pin = key))
        start()
    }

    private suspend fun run(reinstall: Boolean) {
        fun fail(m: String, e: Throwable? = null, code: String? = null) = _state.update { it.copy(phase = SetupPhase.Failed(m, e, code)) }
        _state.update { it.copy(connect = it.connect.copy(state = StepState.RUNNING)) }
        val ssh = try { openSsh() } catch (e: CancellationException) { throw e } catch (e: SshException.HostKeyUnknown) {
            _state.update { it.copy(phase = SetupPhase.ConfirmHost(e.presented), connect = it.connect.copy(message = "호스트 지문 확인 필요")) }; return
        } catch (e: SshException.PassphraseNeeded) {
            _state.update { it.copy(phase = SetupPhase.NeedPassphrase(e.keyId)) }; return
        } catch (e: Exception) {
            _state.update { it.copy(connect = it.connect.copy(state = StepState.ERROR, message = e.message.orEmpty())) }
            fail(e.message ?: "접속하지 못했습니다.", e); return
        }
        val outcome = ssh.use {
            _state.update { it.copy(connect = it.connect.copy(state = StepState.OK, message = active.profile?.address.orEmpty()), phase = SetupPhase.Running("서버를 준비하는 중")) }
            try {
                val bundle = Bundles.picked(app.context) ?: if (BuildConfig.RELEASE_BASE_URL.isEmpty()) Bundles.fromAssets(app.context) else null
                Installer(ssh, app.asset("installer/bootstrap.sh"), ReleaseVerifier(app.asset("installer/signing.pub").toString(Charsets.US_ASCII)),
                    BuildConfig.RELEASE_BASE_URL, BuildConfig.SERVER_VERSION, bundle, HttpDownloader(File(app.context.cacheDir, "release")), { p -> _state.update { it.copy(host = p.host()) } }) { p ->
                    _state.update { s -> s.copy(steps = s.steps.map { if (it.step == p.step) p else it }) }
                }.run(reinstall)
            } catch (e: CancellationException) { throw e } catch (e: Exception) { fail(e.message ?: "설치에 실패했습니다.", e); return }
        }
        var deferred = false
        val version = when (outcome) {
            is InstallOutcome.NeedBundle -> { _state.update { it.copy(phase = SetupPhase.NeedBundle) }; return }
            is InstallOutcome.Failed -> { fail(outcome.message, code = outcome.code); return }
            is InstallOutcome.Ready -> outcome.version
            is InstallOutcome.Deferred -> { deferred = true; outcome.installed }
        }

        _state.update { it.copy(phase = SetupPhase.Running("서버와 대화하는 중"), hello = it.hello.copy(state = StepState.RUNNING)) }
        active.session.connection.reconnect()
        val s = withTimeoutOrNull(45_000) { active.session.conn.first { c -> c is ConnState.Online || c is ConnState.Blocked } }
        val link = (s as? ConnState.Online)?.link
        if (link == null) {
            val cause = (s as? ConnState.Blocked)?.cause
            val why = cause?.message ?: (active.session.conn.value as? ConnState.Waiting)?.error ?: "서버가 응답하지 않습니다."
            _state.update { it.copy(hello = it.hello.copy(state = StepState.ERROR, message = why)) }; fail(why, cause); return
        }
        _state.update { it.copy(hello = it.hello.copy(state = StepState.OK, message = "서버 ${link.hello.serverVersion}"), selfTest = it.selfTest.copy(state = StepState.RUNNING)) }

        try {
            val status = link.api.status()
            val models = ConfigDoc.models(active.session.refreshConfig(link.api).document).size
            _state.update { it.copy(selfTest = it.selfTest.copy(state = StepState.OK, message = "메모리 ${status.memory?.available?.let { n -> "${n shr 30} GB 사용 가능" } ?: "확인 안 됨"}")) }
            val note = (listOfNotNull("작업 중이라 서버 업데이트는 미룸".takeIf { deferred }) + status.warnings).joinToString("\n").ifBlank { null }
            active.profile?.let { app.profiles.save(it.copy(setupDone = true)) }
            _state.update { it.copy(phase = SetupPhase.Done(version, note, models)) }
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            _state.update { it.copy(selfTest = it.selfTest.copy(state = StepState.ERROR, message = e.message.orEmpty())) }
            fail(e.message ?: "상태를 확인하지 못했습니다.", e)
        }
    }
}
