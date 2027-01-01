package dev.tether.core.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNamingStrategy
import kotlinx.serialization.json.JsonObject

const val PROTOCOL_VERSION = 1
const val MAX_LINE_BYTES = 4 * 1024 * 1024

/** 모르는 필드는 무시한다(계약 3장). 필드 이름은 snake_case. */
val TetherJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = true
    encodeDefaults = true
    coerceInputValues = true
    namingStrategy = JsonNamingStrategy.SnakeCase
}

@Serializable data class Hello(val protocol: Int, val serverVersion: String = "", val serverId: String = "", val activeTurns: Int = 0, val capabilities: List<String> = emptyList())
@Serializable data class MemoryInfo(val total: Long? = null, val available: Long? = null)
@Serializable data class GpuInfo(val name: String = "", val total: Long? = null, val used: Long? = null)
/** 서버가 스스로 하는 업데이트의 상태. 0.1.2 이하 서버에는 없다. */
@Serializable data class UpdateStatus(val state: String = "idle", val version: String? = null, val error: String? = null, val checkedAt: Long? = null)
@Serializable data class SystemStatus(
    val uptimeMs: Long = 0, val activeTurns: Int = 0, val persistence: String = "background",
    val warnings: List<String> = emptyList(), val update: UpdateStatus? = null, val memory: MemoryInfo? = null, val gpus: List<GpuInfo> = emptyList(),
)

@Serializable data class FieldOption(val value: JsonElement, val label: String = "")
@Serializable data class AdapterField(
    val key: String, val label: String = "", val help: String? = null, val type: String, val required: Boolean = false,
    val default: JsonElement? = null, val options: List<FieldOption>? = null, val min: Double? = null, val max: Double? = null,
    val apply: String = "immediate", val group: String? = null,
)
@Serializable data class Adapter(val id: String, val name: String = "", val managed: Boolean = false, val description: String = "", val fields: List<AdapterField> = emptyList())

@Serializable data class ConfigSnapshot(val revision: Long, val document: JsonObject, val pendingRestart: List<String> = emptyList())
@Serializable data class Issue(val path: String = "", val severity: String = "error", val code: String = "", val message: String = "") {
    val isError get() = severity != "warning"
}
@Serializable data class RestartItem(val backendId: String, val pointers: List<String> = emptyList())
@Serializable data class MemoryEstimate(val backendId: String, val estimatedBytes: Long? = null, val basis: String = "")
@Serializable data class Plan(
    val immediate: List<String> = emptyList(), val restartRequired: List<RestartItem> = emptyList(),
    val affectedTurns: Int = 0, val memory: List<MemoryEstimate> = emptyList(),
)
@Serializable data class ValidateResult(val ok: Boolean, val issues: List<Issue> = emptyList(), val plan: Plan = Plan())
@Serializable data class ApplyResult(val revision: Long, val plan: Plan = Plan())
@Serializable data class HistoryItem(val revision: Long, val createdAt: Long = 0, val summary: String = "")

@Serializable data class BackendStatus(
    val id: String, val state: String = "unknown", val pid: Long? = null, val error: String? = null,
    val since: Long? = null, val activeTurns: Int = 0,
)
@Serializable data class TestStep(val name: String, val ok: Boolean, val detail: String? = null, val elapsedMs: Long = 0)
@Serializable data class TestResult(val ok: Boolean, val steps: List<TestStep> = emptyList())
/** 서버가 설치하고 관리하는 엔진. 목록은 서버가 정한다. */
@Serializable data class EngineVersion(val version: String = "", val variant: String = "")
@Serializable data class Engine(
    val id: String, val name: String = "", val description: String = "", val homepage: String = "", val source: String = "", val license: String = "", val needGib: Int = 0,
    val supported: Boolean = false, val reason: String? = null, val hint: String? = null, val variants: List<String> = emptyList(), val recommended: String = "",
    val installed: EngineVersion? = null, val latest: String? = null, val models: Int = 0,
) {
    val outdated get() = installed != null && latest != null && installed.version != latest
}

@Serializable data class FoundModel(val id: String, val name: String = "", val author: String = "", val downloads: Long? = null, val likes: Long? = null, val gated: Boolean = false, val official: Boolean = false, val tools: Boolean? = null)
@Serializable data class ModelPage(val items: List<FoundModel> = emptyList(), val nextCursor: String? = null)
/** [fit]: ok 바로 실행 가능, busy 지금은 메모리 부족, no 이 서버에서는 불가 */
@Serializable data class ModelVariant(val id: String, val label: String = "", val bytes: Long = 0, val fit: String = "ok", val installed: Boolean = false, val recommended: Boolean = false)
@Serializable data class ModelFiles(val id: String, val url: String? = null, val license: String? = null, val gated: Boolean = false, val context: Int? = null, val tools: Boolean? = null, val variants: List<ModelVariant> = emptyList())
@Serializable data class InstalledModel(val key: String, val engine: String = "", val id: String = "", val variant: String = "", val name: String = "", val bytes: Long = 0, val ready: Boolean = false, val catalogId: String? = null)

/** 서버에서 도는 설치·내려받기. 연결이 끊겨도 계속된다. */
@Serializable data class ServerJob(
    val id: String, val kind: String = "", val title: String = "", val params: JsonObject = JsonObject(emptyMap()), val state: String = "queued", val step: String = "",
    val done: Long = 0, val total: Long = 0, val error: String? = null, val log: List<String> = emptyList(), val createdAt: Long = 0,
) {
    val active get() = state == "queued" || state == "running"
}

@Serializable data class GitInfo(val branch: String? = null, val dirty: Boolean = false)
@Serializable data class Project(
    val id: String, val name: String, val path: String, val approvalPolicy: String = "ask",
    val defaultCatalogId: String? = null, val defaultEffort: String? = null, val instructions: String? = null,
    val git: GitInfo? = null, val createdAt: Long = 0,
)
@Serializable data class FsEntry(val name: String, val path: String, val kind: String = "file", val size: Long? = null, val modifiedAt: Long? = null, val targetKind: String? = null) {
    /** 폴더이거나 폴더를 가리키는 링크. 대상 종류를 알려 주지 않는 서버의 링크는 열어 보게 둔다. */
    val isDir get() = kind == "dir" || kind == "link" && targetKind != "file"
}
@Serializable data class FsListing(val path: String, val parent: String? = null, val entries: List<FsEntry> = emptyList(), val truncated: Boolean = false)
@Serializable data class FilePreview(
    val previewPath: String, val width: Int, val height: Int,
    val originalWidth: Int = 0, val originalHeight: Int = 0, val originalSize: Long = 0,
)

@Serializable data class ThreadInfo(
    val id: String, val projectId: String, val title: String? = null, val state: String = "idle", val lastSeq: Long = 0,
    val updatedAt: Long = 0, val catalogId: String? = null, val effort: String? = null, val archived: Boolean = false,
) {
    /** 서버에서 작업 중이거나 승인을 기다린다. */
    val active get() = state == "running" || state == "waiting_approval"
}
@Serializable data class ThreadPage(val items: List<ThreadInfo> = emptyList(), val nextCursor: String? = null)

@Serializable data class ThreadEvent(
    val threadId: String, val seq: Long, val at: Long = 0, val turnId: String? = null, val type: String, val data: JsonObject = JsonObject(emptyMap()),
)
