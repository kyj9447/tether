package dev.tether.core.install

import dev.tether.core.model.TetherJson
import dev.tether.core.model.Version
import dev.tether.core.model.bool
import dev.tether.core.model.str
import dev.tether.core.ssh.SshConnection
import dev.tether.core.ssh.UploadSource
import dev.tether.core.ssh.exec
import dev.tether.core.ssh.shellQuote
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.util.Base64

/** 내장 GPU 는 [total] 이 UMA 전용 할당, [sharedTotal] 이 함께 쓰는 메모리의 한도다. */
@Serializable data class ProbeGpu(val name: String = "", val total: Long? = null, val sharedTotal: Long? = null)

@Serializable
data class Probe(
    val os: String, val arch: String, val target: String? = null, val home: String, val downloader: String? = null,
    val sha256: Boolean = true, val systemdUser: Boolean = false, val linger: Boolean = false,
    val freeBytes: Long = 0, val installedVersion: String? = null,
    val osName: String? = null, val cpu: String? = null, val threads: Int = 0, val memoryBytes: Long = 0, val gpus: List<ProbeGpu> = emptyList(), val npu: String? = null,
)

enum class InstallStep(val label: String) {
    PROBE("서버 확인"), MANIFEST("배포 목록 받기"), SIGNATURE("서명 확인"), DOWNLOAD("서버 프로그램 받기"), VERIFY("파일 검사"),
    UNPACK("설치"), ACTIVATE("버전 전환"), START("데몬 시작"), HEALTH("동작 확인"),
}
enum class StepState { WAITING, RUNNING, OK, SKIPPED, ERROR }
data class StepProgress(val step: InstallStep, val state: StepState, val message: String = "", val done: Long = 0, val total: Long = 0)

/** 앱(휴대폰)이 직접 받는 통로. 실패하면 예외를 던진다. */
interface Downloader {
    suspend fun text(url: String, maxBytes: Int): ByteArray
    /** 파일을 받아 다시 읽을 수 있는 원본으로 돌려준다. */
    suspend fun file(url: String, size: Long, sha256: String, onProgress: (Long) -> Unit): UploadSource
}

sealed interface InstallOutcome {
    data class Ready(val version: String, val alreadyInstalled: Boolean) : InstallOutcome
    /** 저장소 주소가 없고 번들도 없다. 사용자가 파일을 골라야 한다. */
    data object NeedBundle : InstallOutcome
    /** 서버가 작업 중이라 지금 버전을 그대로 두었다. 작업이 끝난 뒤 다시 부르면 된다. */
    data class Deferred(val installed: String) : InstallOutcome
    data class Failed(val step: InstallStep, val code: String, val message: String) : InstallOutcome
}

/**
 * 서버 설치 절차. 모든 단계가 멱등이라 실패하면 처음부터 다시 불러도 끝난 부분은 건너뛴다.
 * 스크립트에 넘기는 sha256 과 크기는 반드시 서명을 확인한 manifest 에서만 온다.
 */
class Installer(
    private val ssh: SshConnection,
    private val script: ByteArray,
    private val verifier: ReleaseVerifier,
    private val releaseBaseUrl: String,
    private val serverVersion: String,
    private val bundle: ReleaseBundle?,
    private val downloader: Downloader,
    /** 설치를 시작하기 전에 부른다. 여기서 던진 예외는 그대로 나간다. */
    private val onProbe: suspend (Probe) -> Unit = {},
    private val onProgress: (StepProgress) -> Unit,
) {
    private class StepFailure(val step: InstallStep, val code: String, message: String) : Exception(message)

    /** 서버에 더 새 버전이 있으면 [reinstall] 이어도 낮추지 않는다. */
    suspend fun run(reinstall: Boolean = false): InstallOutcome {
        var before: String? = null
        fun failed(r: StepFailure): InstallOutcome {
            val kept = before
            if (r.code != "busy" || kept == null) return InstallOutcome.Failed(r.step, r.code, r.message ?: "설치 실패")
            skipFrom(InstallStep.ACTIVATE, "작업이 진행 중이라 $kept 유지")
            return InstallOutcome.Deferred(kept)
        }
        fun newer(installed: String?, target: String) = installed != null && (Version.compare(installed, target) ?: 0) > 0
        try {
            val probe = step(InstallStep.PROBE) { probe() }
            onProgress(StepProgress(InstallStep.PROBE, StepState.OK, "${probe.os} ${probe.arch}" + (probe.installedVersion?.let { ", 설치된 버전 $it" } ?: "")))
            onProbe(probe)
            val installed = probe.installedVersion
            before = installed
            val base = releaseBaseUrl.trim().trimEnd('/')
            if (bundle == null && base.isEmpty()) {
                if (installed == null || reinstall) return InstallOutcome.NeedBundle
                skipFrom(InstallStep.MANIFEST, "이미 설치됨")
                return InstallOutcome.Ready(installed, true)
            }
            if (!reinstall && installed != null && bundle == null && installed == serverVersion) {
                skipFrom(InstallStep.MANIFEST, "이미 설치됨")
                return InstallOutcome.Ready(installed, true)
            }
            if (bundle == null && newer(installed, serverVersion)) {
                skipFrom(InstallStep.MANIFEST, "서버에 더 새 버전이 있음")
                return InstallOutcome.Ready(installed!!, true)
            }
            val target = probe.target ?: throw StepFailure(InstallStep.PROBE, "unsupported", "지원하지 않는 서버입니다: ${probe.os} ${probe.arch} (Linux x86_64, aarch64 만 지원)")
            if (!probe.sha256) throw StepFailure(InstallStep.PROBE, "no_sha256", "서버에 SHA-256 도구가 없습니다.")

            val (bytes, sig) = step(InstallStep.MANIFEST) {
                if (bundle != null) bundle.manifest to bundle.signature
                else fetch("$base/v$serverVersion/manifest.json", probe) to fetch("$base/v$serverVersion/manifest.json.sig", probe).toString(Charsets.US_ASCII)
            }
            onProgress(StepProgress(InstallStep.MANIFEST, StepState.OK, if (bundle != null) "번들 사용" else "저장소에서 받음"))
            val manifest = step(InstallStep.SIGNATURE) { verifier.verify(bytes, sig) }
            if (bundle == null && manifest.version != serverVersion) throw StepFailure(InstallStep.SIGNATURE, "version", "요청한 버전과 다른 배포본입니다: ${manifest.version}")
            onProgress(StepProgress(InstallStep.SIGNATURE, StepState.OK, "버전 ${manifest.version}"))
            if (newer(installed, manifest.version)) {
                skipFrom(InstallStep.DOWNLOAD, "서버에 더 새 버전이 있음")
                return InstallOutcome.Ready(installed!!, true)
            }
            if (!reinstall && installed == manifest.version) {
                skipFrom(InstallStep.DOWNLOAD, "이미 설치됨")
                return InstallOutcome.Ready(installed, true)
            }
            val art = manifest.artifacts.firstOrNull { it.target == target } ?: throw StepFailure(InstallStep.DOWNLOAD, "no_artifact", "이 배포본에는 $target 용 파일이 없습니다.")

            if (bundle == null && probe.downloader != null) {
                val r = install(manifest.version, art, "--url", "$base/v${manifest.version}/${art.file}")
                if (r == null) return InstallOutcome.Ready(manifest.version, false)
                // 서버가 인터넷에 못 나가는 경우만 앱이 대신 받아 올린다. 무결성 실패는 넘기지 않는다.
                if (r.code != "download_failed" && r.code != "no_downloader") return failed(r)
                onProgress(StepProgress(InstallStep.DOWNLOAD, StepState.RUNNING, "서버가 직접 받지 못해 앱이 받아서 전송합니다."))
            }
            val source = step(InstallStep.DOWNLOAD) {
                if (bundle != null) bundle.artifact(art.file) ?: throw StepFailure(InstallStep.DOWNLOAD, "missing", "번들에 ${art.file} 파일이 없습니다.")
                else downloader.file("$base/v${manifest.version}/${art.file}", art.size, art.sha256) {
                    onProgress(StepProgress(InstallStep.DOWNLOAD, StepState.RUNNING, "휴대폰으로 받는 중", it, art.size))
                }
            }
            if (source.size != art.size) throw StepFailure(InstallStep.DOWNLOAD, "size", "${art.file} 의 크기가 배포 목록과 다릅니다.")
            val remote = "${probe.home}/.local/share/tether/incoming/${art.file}-${art.sha256.take(12)}"
            step(InstallStep.DOWNLOAD) {
                ssh.upload(source, remote) { onProgress(StepProgress(InstallStep.DOWNLOAD, StepState.RUNNING, "SFTP 로 전송 중", it, art.size)) }
            }
            onProgress(StepProgress(InstallStep.DOWNLOAD, StepState.OK, "전송 완료", art.size, art.size))
            val r = install(manifest.version, art, "--file", remote)
            // 성공했거나 내용이 틀린 파일은 남겨 두지 않는다. 그 외 실패는 다시 시도할 때 재사용한다.
            if (r == null || r.code in setOf("hash_mismatch", "size_mismatch")) runCatching { ssh.removeRemote(remote) }
            return if (r == null) InstallOutcome.Ready(manifest.version, false) else failed(r)
        } catch (e: StepFailure) {
            onProgress(StepProgress(e.step, StepState.ERROR, e.message.orEmpty()))
            return InstallOutcome.Failed(e.step, e.code, e.message.orEmpty())
        }
    }

    private fun skipFrom(from: InstallStep, why: String) =
        InstallStep.entries.filter { it >= from }.forEach { onProgress(StepProgress(it, StepState.SKIPPED, why)) }

    private suspend fun <T> step(s: InstallStep, block: suspend () -> T): T {
        onProgress(StepProgress(s, StepState.RUNNING))
        return try { block() } catch (e: CancellationException) {
            if (e is kotlinx.coroutines.TimeoutCancellationException) throw StepFailure(s, "timeout", "서버가 제때 응답하지 않았습니다.")
            throw e
        } catch (e: StepFailure) { throw e } catch (e: Exception) { throw StepFailure(s, "error", e.message ?: e.javaClass.simpleName) }
    }

    private suspend fun probe(): Probe {
        val r = ssh.exec("sh -s -- probe", script)
        val line = objects(r.stdout).firstOrNull { it.str("type") == "probe" }
            ?: throw IllegalStateException("서버 확인에 실패했습니다: ${r.stderr.ifBlank { r.stdout }.trim().take(200)}")
        return TetherJson.decodeFromJsonElement(Probe.serializer(), line)
    }

    private suspend fun fetch(url: String, probe: Probe): ByteArray {
        val direct = try { return downloader.text(url, 1 shl 20) } catch (e: CancellationException) { throw e } catch (e: Exception) { e }
        if (probe.downloader == null) throw direct
        val r = ssh.exec("sh -s -- fetch-text --url ${shellQuote(url)}", script, 90_000)
        val o = objects(r.stdout).lastOrNull()
        val b64 = o?.takeIf { it.str("type") == "text" }?.str("base64")
            ?: throw IllegalStateException("휴대폰과 서버 모두 받지 못했습니다: ${o?.str("message") ?: direct.message}")
        return Base64.getMimeDecoder().decode(b64)
    }

    /** 성공하면 null. */
    private suspend fun install(version: String, art: Artifact, option: String, value: String): StepFailure? {
        val cmd = "sh -s -- install --version ${shellQuote(version)} --sha256 ${art.sha256} --size ${art.size} $option ${shellQuote(value)}"
        var current = InstallStep.DOWNLOAD
        var result: JsonObject? = null
        val r = try {
            ssh.exec(cmd, script, 30 * 60_000L) { line ->
                val o = parse(line) ?: return@exec
                when (o.str("type")) {
                    "step" -> {
                        val s = InstallStep.entries.firstOrNull { it.name.equals(o.str("name"), true) } ?: return@exec
                        current = s
                        val state = when (o.str("state")) { "ok" -> StepState.OK; "error" -> StepState.ERROR; else -> StepState.RUNNING }
                        onProgress(StepProgress(s, state, o.str("message").orEmpty()))
                    }
                    "result" -> result = o
                }
            }
        } catch (e: CancellationException) {
            if (e is kotlinx.coroutines.TimeoutCancellationException) return StepFailure(current, "timeout", "설치가 너무 오래 걸립니다.")
            throw e
        } catch (e: Exception) { return StepFailure(current, "connection", e.message ?: "연결이 끊겼습니다. 다시 시도하면 이어서 진행합니다.") }
        val res = result ?: return StepFailure(current, "connection", "설치가 끝나기 전에 연결이 끊겼습니다. 다시 시도하면 이어서 진행합니다. ${r.stderr.trim().take(200)}".trim())
        if (res.bool("ok") == true) return null
        return StepFailure(current, res.str("code") ?: "failed", res.str("message") ?: "설치에 실패했습니다.")
    }

    private fun parse(line: String): JsonObject? = if (!line.startsWith("{")) null else runCatching { TetherJson.parseToJsonElement(line) as? JsonObject }.getOrNull()
    private fun objects(out: String) = out.lineSequence().mapNotNull(::parse).toList()
}
