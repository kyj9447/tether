package dev.tether.core.rpc

import dev.tether.core.model.*
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.*

/** 계약 4장의 메서드를 그대로 옮긴 형식 있는 포장. */
class TetherApi(private val rpc: RpcClient) {
    private suspend fun call(method: String, timeoutMs: Long = 30_000, params: JsonObjectBuilder.() -> Unit = {}): JsonObject =
        rpc.request(method, buildJsonObject(params), timeoutMs) as? JsonObject
            ?: throw RpcException.Remote(-32603, "서버 응답 형식이 잘못됐습니다. ($method)", "internal", emptyList())

    private fun <T> JsonElement.decode(s: DeserializationStrategy<T>): T = try {
        TetherJson.decodeFromJsonElement(s, this)
    } catch (e: SerializationException) {
        throw RpcException.Remote(-32603, "서버 응답을 해석하지 못했습니다.", "internal", emptyList())
    }

    @Serializable private class Adapters(val adapters: List<Adapter> = emptyList())
    @Serializable private class History(val items: List<HistoryItem> = emptyList())
    @Serializable private class Names(val names: List<String> = emptyList())
    @Serializable private class Statuses(val items: List<ProfileStatus> = emptyList())
    @Serializable private class Lines(val lines: List<String> = emptyList())
    @Serializable private class Engines(val items: List<Engine> = emptyList())
    @Serializable private class Models(val items: List<InstalledModel> = emptyList())
    @Serializable private class Jobs(val items: List<ServerJob> = emptyList())
    @Serializable private class JobReply(val job: ServerJob)
    @Serializable private class Projects(val items: List<Project> = emptyList())

    /** 서버에게 지금 업데이트를 확인하게 한다. 작업이 있으면 끝난 뒤 바꾼다. */
    suspend fun requestUpdate() { call("system.update") }
    suspend fun hello(clientVersion: String): Hello = call("system.hello") {
        put("client", "tether-android"); put("client_version", clientVersion); put("protocol", PROTOCOL_VERSION)
    }.decode(Hello.serializer())
    suspend fun status() = call("system.status").decode(SystemStatus.serializer())

    suspend fun adapters() = call("adapter.list").decode(Adapters.serializer()).adapters
    suspend fun config() = call("config.get").decode(ConfigSnapshot.serializer())
    suspend fun validate(document: JsonObject) = call("config.validate", 60_000) { put("document", document) }.decode(ValidateResult.serializer())
    suspend fun apply(baseRevision: Long, document: JsonObject, restartNow: Boolean, force: Boolean) = call("config.apply", 180_000) {
        put("base_revision", baseRevision); put("document", document); put("restart", if (restartNow) "now" else "next_start")
        if (force) put("force", true)
    }.decode(ApplyResult.serializer())
    suspend fun history(limit: Int = 50) = call("config.history") { put("limit", limit) }.decode(History.serializer()).items
    suspend fun rollback(revision: Long, restartNow: Boolean, force: Boolean) = call("config.rollback", 180_000) {
        put("revision", revision); put("restart", if (restartNow) "now" else "next_start")
        if (force) put("force", true)
    }.decode(ApplyResult.serializer())

    suspend fun setSecret(name: String, value: String) { call("secret.set") { put("name", name); put("value", value) } }
    suspend fun secrets() = call("secret.list").decode(Names.serializer()).names
    suspend fun deleteSecret(name: String) { call("secret.delete") { put("name", name) } }

    suspend fun profileStatus() = call("profile.status").decode(Statuses.serializer()).items
    suspend fun startProfile(id: String) = call("profile.start", 180_000) { put("id", id) }.str("state") ?: "unknown"
    suspend fun stopProfile(id: String, force: Boolean) = call("profile.stop", 60_000) { put("id", id); put("force", force) }.str("state") ?: "unknown"
    suspend fun testProfile(id: String) = call("profile.test", 300_000) { put("id", id); put("level", "inference") }.decode(TestResult.serializer())
    suspend fun profileLogs(id: String, limit: Int = 500) = call("profile.logs") { put("id", id); put("limit", limit) }.decode(Lines.serializer()).lines

    suspend fun host() = call("host.info").decode(HostInfo.serializer())
    suspend fun monitor() = call("system.monitor").decode(Monitor.serializer())

    suspend fun engines() = call("engine.list", 60_000).decode(Engines.serializer()).items
    suspend fun installEngine(id: String, variant: String? = null) = call("engine.install") { put("id", id); put("variant", variant) }.decode(JobReply.serializer()).job
    suspend fun removeEngine(id: String) { call("engine.remove", 120_000) { put("id", id) } }
    /** [kind]: null 모델, "part" 부품, "lora" */
    suspend fun searchModels(engine: String, query: String, cursor: String?, kind: String? = null) = call("model.search", 60_000) { put("engine", engine); put("query", query); put("cursor", cursor); if (kind != null) put("kind", kind) }.decode(ModelPage.serializer())
    suspend fun modelFiles(engine: String, source: String, id: String, kind: String? = null, family: String? = null) = call("model.files", 60_000) { put("engine", engine); put("source", source); put("id", id); if (kind != null) put("kind", kind); if (family != null) put("family", family) }.decode(ModelFiles.serializer())
    suspend fun installModel(engine: String, source: String, id: String, variant: String, family: String? = null, parts: JsonObject? = null) = call("model.install") { put("engine", engine); put("source", source); put("id", id); put("variant", variant); if (family != null) put("family", family); if (parts != null) put("parts", parts) }.decode(JobReply.serializer()).job
    suspend fun loras() = call("lora.list").decode(Loras.serializer()).items
    suspend fun installLora(id: String, path: String) = call("lora.install") { put("id", id); put("path", path) }.decode(JobReply.serializer()).job
    suspend fun removeLora(id: String) { call("lora.remove", 60_000) { put("id", id) } }
    /** 모델을 작게 한 번 실행한다. 결과는 작업에 담긴다. */
    suspend fun trial(id: String) = call("media.trial") { put("id", id) }.decode(JobReply.serializer()).job
    suspend fun models() = call("model.list").decode(Models.serializer()).items
    suspend fun removeModel(key: String, force: Boolean) { call("model.remove", 120_000) { put("key", key); put("force", force) } }
    suspend fun jobs() = call("job.list").decode(Jobs.serializer()).items
    suspend fun cancelJob(id: String) { call("job.cancel") { put("id", id) } }
    suspend fun retryJob(id: String) = call("job.retry") { put("id", id) }.decode(JobReply.serializer()).job

    suspend fun projects() = call("project.list").decode(Projects.serializer()).items
    suspend fun createProject(name: String, path: String, createDir: Boolean) = call("project.create") {
        put("name", name); put("path", path); put("create_dir", createDir)
    }.decode(Project.serializer())
    suspend fun updateProject(p: Project) = call("project.update") {
        put("id", p.id); put("name", p.name); put("approval_policy", p.approvalPolicy)
        put("default_profile_id", p.defaultProfileId); put("default_thinking", p.defaultThinking); put("instructions", p.instructions ?: "")
        put("write_paths", JsonArray(p.writePaths.map(::JsonPrimitive))); put("user_services", p.userServices)
    }.decode(Project.serializer())
    suspend fun deleteProject(id: String) { call("project.delete") { put("id", id) } }

    suspend fun listDir(path: String?) = call("fs.list") { if (path != null) put("path", path) }.decode(FsListing.serializer())
    suspend fun preview(path: String, maxEdge: Int) = call("file.preview", 90_000) { put("path", path); put("max_edge", maxEdge) }.decode(FilePreview.serializer())

    suspend fun threads(projectId: String?, archived: Boolean, limit: Int, cursor: String?) = call("thread.list") {
        put("project_id", projectId); put("archived", archived); put("limit", limit); put("cursor", cursor)
    }.decode(ThreadPage.serializer())
    suspend fun createThread(projectId: String, title: String? = null) = call("thread.create") {
        put("project_id", projectId); put("title", title)
    }.decode(ThreadInfo.serializer())
    suspend fun updateThread(id: String, title: String? = null, archived: Boolean? = null) = call("thread.update") {
        put("id", id); if (title != null) put("title", title); if (archived != null) put("archived", archived)
    }.decode(ThreadInfo.serializer())
    suspend fun deleteThread(id: String) { call("thread.delete") { put("id", id) } }

    suspend fun startTurn(threadId: String, clientId: String, text: String, profileId: String?, thinking: String?): String = call("turn.start") {
        put("thread_id", threadId); put("client_id", clientId); put("text", text); put("profile_id", profileId); put("thinking", thinking); put("queue", true)
    }.str("turn_id").orEmpty()
    suspend fun steer(threadId: String, clientId: String) { call("queue.steer") { put("thread_id", threadId); put("client_id", clientId) } }
    suspend fun dequeue(threadId: String, clientId: String) { call("queue.remove") { put("thread_id", threadId); put("client_id", clientId) } }
    suspend fun interrupt(threadId: String) { call("turn.interrupt") { put("thread_id", threadId) } }
    suspend fun respond(approvalId: String, decision: String) { call("approval.respond") { put("approval_id", approvalId); put("decision", decision) } }
    suspend fun subscribe(threadId: String, afterSeq: Long): Long =
        call("events.subscribe") { put("thread_id", threadId); put("after_seq", afterSeq) }.long("last_seq") ?: 0
    suspend fun unsubscribe(threadId: String) { call("events.unsubscribe") { put("thread_id", threadId) } }
    suspend fun watchThreads() { call("threads.watch") }
}
