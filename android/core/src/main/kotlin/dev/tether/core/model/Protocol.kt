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
    val apply: String = "immediate", val group: String? = null, /** 이 모델들에만 있는 항목. 비어 있으면 모두 */ val models: List<String> = emptyList(),
)
/** 이미지·영상 작업과 그 일을 할 수 있는 모델 */
@Serializable data class MediaTask(val id: String, val label: String = "", val models: List<String> = emptyList())
@Serializable data class Adapter(val id: String, val name: String = "", val managed: Boolean = false, val media: Boolean = false, val description: String = "", val fields: List<AdapterField> = emptyList(), val tasks: List<MediaTask> = emptyList())

@Serializable data class ConfigSnapshot(val revision: Long, val document: JsonObject, val pendingRestart: List<String> = emptyList())
@Serializable data class Issue(val path: String = "", val severity: String = "error", val code: String = "", val message: String = "") {
    val isError get() = severity != "warning"
}
@Serializable data class RestartItem(val profileId: String, val pointers: List<String> = emptyList())
@Serializable data class MemoryEstimate(val profileId: String, val estimatedBytes: Long? = null, val basis: String = "")
@Serializable data class Plan(
    val immediate: List<String> = emptyList(), val restartRequired: List<RestartItem> = emptyList(),
    val affectedTurns: Int = 0, val memory: List<MemoryEstimate> = emptyList(),
)
@Serializable data class ValidateResult(val ok: Boolean, val issues: List<Issue> = emptyList(), val plan: Plan = Plan())
@Serializable data class ApplyResult(val revision: Long, val plan: Plan = Plan())
@Serializable data class HistoryItem(val revision: Long, val createdAt: Long = 0, val summary: String = "")

@Serializable data class ProfileStatus(
    val id: String, val state: String = "unknown", val pid: Long? = null, val error: String? = null,
    val since: Long? = null, val activeTurns: Int = 0,
    /** 같은 값이면 실행 중인 모델을 함께 쓰는 프로파일이다. */
    val instance: String? = null,
)
@Serializable data class TestStep(val name: String, val ok: Boolean, val detail: String? = null, val elapsedMs: Long = 0)
@Serializable data class TestResult(val ok: Boolean, val steps: List<TestStep> = emptyList())
/** 서버 컴퓨터의 사양. */
@Serializable data class HostGpu(val name: String = "", val integrated: Boolean = false, val total: Long? = null, val used: Long? = null, val sharedTotal: Long? = null, val sharedUsed: Long? = null, val percent: Double? = null)
@Serializable data class HostNpu(val name: String = "", val percent: Double? = null)
@Serializable data class HostDisk(val path: String = "", val total: Long = 0, val free: Long = 0)
@Serializable data class HostInfo(
    val hostname: String = "", val os: String = "", val kernel: String = "", val arch: String = "", val cpu: String = "", val threads: Int = 0,
    val memory: Long? = null, val gpus: List<HostGpu> = emptyList(), val npu: HostNpu? = null, val disk: HostDisk? = null,
)
/** [tether] 는 Tether 가 쓰는 전부, [daemon] 은 그 가운데 서버 프로그램 자신. */
@Serializable data class MonitorMemory(val total: Long = 0, val available: Long = 0, val tether: Long = 0, val daemon: Long = 0)
/** [measured] 가 거짓이면 설정으로 계산한 추정치다. 모르는 값은 null. */
@Serializable data class InstanceMemory(val total: Long? = null, val model: Long? = null, val kv: Long? = null, val other: Long? = null, val measured: Boolean = false, val splitMeasured: Boolean = false)
@Serializable data class MonitorInstance(
    val id: String, val name: String = "", val profiles: List<String> = emptyList(), val model: String = "", val engine: String = "", val device: String = "",
    val state: String = "", val activeTurns: Int = 0, val memory: InstanceMemory = InstanceMemory(),
)
@Serializable data class MediaUse(val memory: Long? = null)
@Serializable data class Monitor(
    val at: Long = 0, val cpu: Double? = null, val memory: MonitorMemory = MonitorMemory(), val gpus: List<HostGpu> = emptyList(), val npu: HostNpu? = null,
    val disk: HostDisk? = null, val instances: List<MonitorInstance> = emptyList(), val media: MediaUse? = null,
)

/** 서버가 설치하고 관리하는 엔진. 목록은 서버가 정한다. */
@Serializable data class EngineVersion(val version: String = "", val variant: String = "")
@Serializable data class Engine(
    val id: String, val name: String = "", val description: String = "", val homepage: String = "", val source: String = "", val license: String = "", val needGib: Int = 0,
    val supported: Boolean = false, val reason: String? = null, /** 서버 관리자가 미리 해 둘 일이 남았다 */ val prepare: Boolean = false, val warning: String? = null, val media: Boolean = false, val variants: List<String> = emptyList(), val recommended: String = "",
    val installed: EngineVersion? = null, val latest: String? = null, val models: Int = 0,
) {
    val outdated get() = installed != null && latest != null && installed.version != latest
}

@Serializable data class FoundModel(/** 이미지·영상 모델이 하는 일 */ val summary: String? = null, val id: String, val name: String = "", val author: String = "", val downloads: Long? = null, val likes: Long? = null, val gated: Boolean = false, val official: Boolean = false, val tools: Boolean? = null,
    val source: String = "huggingface", /** 매개변수의 수 */ val params: Long? = null, val fit: String? = null)
@Serializable data class ModelPage(val items: List<FoundModel> = emptyList(), val nextCursor: String? = null, val warnings: List<String> = emptyList())
/** [fit]: ok 바로 실행 가능, busy 지금은 메모리 부족, no 이 서버에서는 불가 */
@Serializable data class ModelVariant(val id: String, val label: String = "", val bytes: Long = 0, val fit: String = "ok", val installed: Boolean = false, val recommended: Boolean = false, /** 설치할 때 바꾼 부품 */ val parts: JsonObject? = null)
/** 이미지·영상 모델의 실행 방법이 같은 묶음. */
@Serializable data class MediaFamily(val id: String, val name: String = "", val summary: String = "")
/** 본체와 함께 쓰는 파일. [optional] 이면 본체에 든 것을 쓸 수 있다. */
@Serializable data class MediaPart(val role: String, val label: String = "", val id: String = "", val path: String = "", val bytes: Long = 0, val optional: Boolean = false)
@Serializable data class LoraFile(val id: String, val name: String = "", val repo: String = "", val file: String = "", val bytes: Long = 0, val family: String? = null, /** 지시 앞에 자동으로 붙는 말 */ val trigger: String = "")
@Serializable data class Loras(val items: List<LoraFile> = emptyList())
@Serializable data class ModelFiles(val id: String, val summary: String? = null, val url: String? = null, val license: String? = null, val gated: Boolean = false, val context: Int? = null, val tools: Boolean? = null, val variants: List<ModelVariant> = emptyList(), val hidden: Int = 0,
    val family: String? = null, val families: List<MediaFamily> = emptyList(), val parts: List<MediaPart> = emptyList())
@Serializable data class InstalledModel(val key: String, val engine: String = "", val id: String = "", val variant: String = "", val name: String = "", val bytes: Long = 0, val ready: Boolean = false, val source: String = "huggingface", val profiles: List<String> = emptyList())

/** 서버에서 도는 설치·내려받기. 연결이 끊겨도 계속된다. */
@Serializable data class ServerJob(
    val id: String, val kind: String = "", val title: String = "", val params: JsonObject = JsonObject(emptyMap()), val state: String = "queued", val step: String = "",
    val done: Long = 0, val total: Long = 0, val error: String? = null, val log: List<String> = emptyList(), val createdAt: Long = 0, /** 시험 실행의 결과 */ val result: JsonObject? = null,
) {
    val active get() = state == "queued" || state == "running"
}

@Serializable data class GitInfo(val branch: String? = null, val dirty: Boolean = false)
@Serializable data class Project(
    val id: String, val name: String, val path: String, val approvalPolicy: String = "ask",
    val defaultProfileId: String? = null, val defaultThinking: String? = null, val instructions: String? = null,
    val git: GitInfo? = null, val createdAt: Long = 0,
    /** 워크스페이스 밖에서 명령이 쓸 수 있는 폴더 */
    val writePaths: List<String> = emptyList(),
    /** 명령이 `systemctl --user` 를 쓸 수 있는가. 켜면 워크스페이스 밖 쓰기를 막지 못한다. */
    val userServices: Boolean = false,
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
    val updatedAt: Long = 0, val profileId: String? = null, val thinking: String? = null, val archived: Boolean = false, val parentId: String? = null,
) {
    /** 서버에서 작업 중이거나 승인을 기다린다. */
    val active get() = state == "running" || state == "waiting_approval"
}
@Serializable data class ThreadPage(val items: List<ThreadInfo> = emptyList(), val nextCursor: String? = null)

@Serializable data class ThreadEvent(
    val threadId: String, val seq: Long, val at: Long = 0, val turnId: String? = null, val type: String, val data: JsonObject = JsonObject(emptyMap()),
)
