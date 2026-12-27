package dev.tether.core.install

import dev.tether.core.model.PROTOCOL_VERSION
import dev.tether.core.model.TetherJson
import dev.tether.core.ssh.UploadSource
import kotlinx.serialization.Serializable
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.util.Base64

@Serializable data class Artifact(val target: String, val file: String, val sha256: String, val size: Long)
@Serializable data class Manifest(val schema: Int, val version: String, val protocol: Int, val artifacts: List<Artifact>)

class ReleaseException(message: String) : Exception(message)

/** manifest 의 Ed25519 서명을 앱 안에서 확인한다. 확인 전에는 내용을 해석하지도 않는다. */
class ReleaseVerifier(publicKeyBase64: String) {
    private val key: Ed25519PublicKeyParameters = run {
        val raw = Base64.getDecoder().decode(publicKeyBase64.trim())
        require(raw.size == 32) { "서명 공개키는 32바이트여야 합니다" }
        Ed25519PublicKeyParameters(raw, 0)
    }

    fun verify(manifest: ByteArray, signatureBase64: String): Manifest {
        val sig = try { Base64.getMimeDecoder().decode(signatureBase64.trim()) } catch (e: IllegalArgumentException) { ByteArray(0) }
        val ok = sig.size == 64 && Ed25519Signer().run { init(false, key); update(manifest, 0, manifest.size); verifySignature(sig) }
        if (!ok) throw ReleaseException("서명이 올바르지 않습니다. 변조되었거나 다른 곳에서 만든 배포본이므로 설치하지 않습니다.")
        val m = try { TetherJson.decodeFromString(Manifest.serializer(), manifest.toString(Charsets.UTF_8)) } catch (e: Exception) {
            throw ReleaseException("배포 목록(manifest)을 해석하지 못했습니다.")
        }
        if (m.schema != 1) throw ReleaseException("지원하지 않는 배포 형식입니다. 앱을 업데이트하세요.")
        if (m.protocol != PROTOCOL_VERSION) throw ReleaseException("이 배포본은 앱과 프로토콜 버전이 다릅니다 (서버 ${m.protocol}, 앱 $PROTOCOL_VERSION).")
        if (!Regex("[0-9A-Za-z][0-9A-Za-z.+-]{0,63}").matches(m.version) || ".." in m.version) throw ReleaseException("버전 표기가 잘못됐습니다.")
        m.artifacts.forEach {
            if (!Regex("[0-9a-f]{64}").matches(it.sha256) || it.size !in 1..(1L shl 30) || !Regex("[0-9A-Za-z._-]+").matches(it.file) || it.file.startsWith("."))
                throw ReleaseException("배포 목록에 잘못된 항목이 있습니다.")
        }
        return m
    }
}

/** 사용자가 고른 파일이나 앱 자산으로 만든 설치 묶음. */
interface ReleaseBundle {
    val manifest: ByteArray
    val signature: String
    fun artifact(name: String): UploadSource?
}
