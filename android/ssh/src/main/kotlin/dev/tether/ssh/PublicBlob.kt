package dev.tether.ssh

import java.security.MessageDigest
import java.util.Base64

/** SSH 공개키 blob. 호스트 키와 사용자 키에 똑같이 쓴다. */
object PublicBlob {
    fun fingerprint(blob: ByteArray): String =
        "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(blob))

    /** 첫 문자열이 키 종류다. */
    fun type(blob: ByteArray): String {
        if (blob.size < 4) return "unknown"
        val n = ((blob[0].toInt() and 255) shl 24) or ((blob[1].toInt() and 255) shl 16) or ((blob[2].toInt() and 255) shl 8) or (blob[3].toInt() and 255)
        if (n !in 1..64 || blob.size < 4 + n) return "unknown"
        return String(blob, 4, n, Charsets.US_ASCII)
    }
}
