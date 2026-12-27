package dev.tether.core.keys

import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.KeyPair
import dev.tether.core.ssh.SshCrypto
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64

/** 검사를 통과한 개인키. [privateKey] 는 가져온 원문 그대로이며 암호가 걸려 있으면 그대로 유지된다. */
class SshKeyMaterial(
    val privateKey: ByteArray,
    val algorithm: String,
    val publicKeyLine: String,
    val fingerprint: String,
    val encrypted: Boolean,
) {
    // 실수로 로그에 찍혀도 개인키가 드러나지 않게 한다.
    override fun toString() = "SshKeyMaterial($algorithm $fingerprint)"
}

sealed interface KeyImportResult {
    data class Ok(val key: SshKeyMaterial) : KeyImportResult
    /** 키 자체의 암호가 필요하다. [wrong] 이면 입력한 암호가 틀렸다. */
    data class NeedPassphrase(val wrong: Boolean) : KeyImportResult
    data class Error(val message: String) : KeyImportResult
}

enum class KeyKind(val id: String, val label: String, val detail: String) {
    ED25519("ed25519", "Ed25519", "권장. 짧고 빠르며 안전합니다."),
    ECDSA_P256("ecdsa-p256", "ECDSA P-256", "Ed25519 를 지원하지 않는 서버용."),
    RSA_4096("rsa-4096", "RSA 4096", "아주 오래된 서버용. 만드는 데 시간이 걸립니다."),
}

object SshKeys {
    const val DEFAULT_COMMENT = "tether"
    private const val MAX_KEY_BYTES = 64 * 1024

    fun import(raw: ByteArray, passphrase: String?): KeyImportResult {
        if (raw.isEmpty()) return KeyImportResult.Error("키 내용이 비어 있습니다.")
        if (raw.size > MAX_KEY_BYTES) return KeyImportResult.Error("파일이 너무 큽니다. SSH 개인키 파일을 선택하세요.")
        val bytes = normalize(raw)
        val text = String(bytes, Charsets.ISO_8859_1)
        if (Regex("^(ssh-|ecdsa-|sk-)\\S+ AAAA").containsMatchIn(text) || text.startsWith("---- BEGIN SSH2 PUBLIC"))
            return KeyImportResult.Error("이것은 공개키입니다. .pub 이 아닌 개인키 파일을 선택하세요.")
        if (!text.contains("PRIVATE KEY") && !text.startsWith("PuTTY-User-Key-File"))
            return KeyImportResult.Error("SSH 개인키 형식이 아닙니다. '-----BEGIN OPENSSH PRIVATE KEY-----' 로 시작해야 합니다.")
        SshCrypto.init()
        val unreadable = KeyImportResult.Error("개인키를 읽지 못했습니다. 손상되었거나 지원하지 않는 형식입니다.")
        val pair = try {
            KeyPair.load(JSch(), bytes, null)
        } catch (e: JSchException) {
            return unreadable
        } catch (e: RuntimeException) {
            return unreadable
        }
        try {
            val encrypted = pair.isEncrypted
            if (encrypted) {
                if (passphrase.isNullOrEmpty()) return KeyImportResult.NeedPassphrase(wrong = false)
                val ok = try { pair.decrypt(passphrase.toByteArray(Charsets.UTF_8)) } catch (e: RuntimeException) { false }
                if (!ok) return KeyImportResult.NeedPassphrase(wrong = true)
            }
            val blob = pair.publicKeyBlob ?: return KeyImportResult.Error("개인키에서 공개키를 계산하지 못했습니다.")
            val algorithm = blobType(blob)
            if (algorithm != "ssh-ed25519" && algorithm != "ssh-rsa" && !algorithm.startsWith("ecdsa-sha2-"))
                return KeyImportResult.Error("지원하지 않는 키 종류입니다: $algorithm (ed25519, ecdsa, rsa 만 지원)")
            if (!canSign(pair, algorithm)) return KeyImportResult.Error("이 키로 서명하지 못했습니다. 키가 손상되었을 수 있습니다.")
            return KeyImportResult.Ok(SshKeyMaterial(bytes, algorithm, publicLine(blob, DEFAULT_COMMENT), sha256Fingerprint(blob), encrypted))
        } finally {
            pair.dispose()
        }
    }

    /** 새 키 쌍. 난수는 플랫폼 SecureRandom 을 쓴다. RSA 는 수 초 걸릴 수 있으니 백그라운드에서 부른다. */
    fun generate(kind: KeyKind, comment: String = DEFAULT_COMMENT): SshKeyMaterial {
        SshCrypto.init()
        val pair = when (kind) {
            KeyKind.ED25519 -> KeyPair.genKeyPair(JSch(), KeyPair.ED25519)
            KeyKind.ECDSA_P256 -> KeyPair.genKeyPair(JSch(), KeyPair.ECDSA, 256)
            KeyKind.RSA_4096 -> KeyPair.genKeyPair(JSch(), KeyPair.RSA, 4096)
        }
        try {
            val out = ByteArrayOutputStream()
            pair.publicKeyComment = cleanComment(comment)
            pair.writeOpenSSHv1PrivateKey(out, null)
            val blob = pair.publicKeyBlob
            check(canSign(pair, blobType(blob))) { "생성한 키로 서명하지 못했습니다." }
            return SshKeyMaterial(out.toByteArray(), blobType(blob), publicLine(blob, cleanComment(comment)), sha256Fingerprint(blob), false)
        } finally {
            pair.dispose()
        }
    }

    fun withComment(publicKeyLine: String, comment: String): String {
        val parts = publicKeyLine.split(' ', limit = 3)
        return listOf(parts[0], parts[1], cleanComment(comment)).filter { it.isNotEmpty() }.joinToString(" ")
    }

    /** 공개키 주석은 셸 명령과 authorized_keys 한 줄에 들어가므로 안전한 문자만 남긴다. */
    fun cleanComment(comment: String): String =
        comment.filter { it.isLetterOrDigit() || it in " @._-+:" }.replace(Regex(" +"), " ").trim().take(80)

    fun sha256Fingerprint(blob: ByteArray): String =
        "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(blob))

    /** SSH 공개키 blob 의 첫 문자열이 키 종류다. */
    fun blobType(blob: ByteArray): String {
        if (blob.size < 4) return "unknown"
        val n = ((blob[0].toInt() and 255) shl 24) or ((blob[1].toInt() and 255) shl 16) or ((blob[2].toInt() and 255) shl 8) or (blob[3].toInt() and 255)
        if (n !in 1..64 || blob.size < 4 + n) return "unknown"
        return String(blob, 4, n, Charsets.US_ASCII)
    }

    /** 실제로 서명하고 확인해 봐야 이 기기에서 쓸 수 있는 키인지 알 수 있다. */
    private fun canSign(pair: KeyPair, type: String): Boolean = try {
        val alg = if (type == "ssh-rsa") "rsa-sha2-256" else type
        val data = "tether".toByteArray()
        val sig = pair.getSignature(data, alg)
        val verifier = pair.getVerifier(alg)
        verifier.update(data)
        verifier.verify(sig)
    } catch (e: Exception) { false }

    private fun publicLine(blob: ByteArray, comment: String) =
        "${blobType(blob)} ${Base64.getEncoder().encodeToString(blob)} $comment".trim()

    /** 붙여넣기에서 흔한 BOM·CRLF·앞뒤 공백·빠진 마지막 줄바꿈을 바로잡는다. */
    private fun normalize(raw: ByteArray): ByteArray {
        val text = String(raw, Charsets.UTF_8).removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n').trim()
        return (text.lines().joinToString("\n") { it.trim() } + "\n").toByteArray(Charsets.UTF_8)
    }
}
