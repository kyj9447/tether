package dev.tether.keys

import dev.tether.ssh.PublicBlob
import dev.tether.ssh.SshConnection
import dev.tether.ssh.exec
import java.util.Base64

/** 공개키를 서버의 authorized_keys 에 추가하는 명령. 기존 줄은 절대 지우거나 고치지 않는다. */
object KeyRegistration {
    private val LINE = Regex("""^(ssh-ed25519|ssh-rsa|ecdsa-sha2-nistp(?:256|384|521)) ([A-Za-z0-9+/]+={0,2})(?: ([^'"\\$`!\p{Cntrl}]*))?$""")

    /**
     * 터미널에 붙여 넣어도, SSH exec 로 보내도 되는 한 줄 명령.
     * 로그인 셸이 무엇이든 같게 돌도록 `sh -c '...'` 로 감싼다. 스크립트 안에는 작은따옴표가 없다.
     */
    fun command(publicKeyLine: String): String {
        val m = requireNotNull(LINE.matchEntire(publicKeyLine)) { "안전하지 않은 공개키 줄" }
        val blob = Base64.getDecoder().decode(m.groupValues[2])
        require(PublicBlob.type(blob) == m.groupValues[1]) { "공개키 종류가 맞지 않습니다" }
        val key = "${m.groupValues[1]} ${m.groupValues[2]}"
        val script = listOf(
            "umask 077",
            "d=\"\$HOME/.ssh\"; f=\"\$d/authorized_keys\"",
            "mkdir -p \"\$d\" && chmod 700 \"\$d\" && touch \"\$f\" && chmod 600 \"\$f\" || exit 1",
            // 주석 처리된 줄은 등록된 것으로 치지 않는다.
            "if grep -v \"^[[:space:]]*#\" \"\$f\" | grep -qF \"$key\"; then echo tether-key-exists; exit 0; fi",
            // 마지막 줄에 줄바꿈이 없으면 이어 붙지 않게 먼저 넣는다.
            "if [ -s \"\$f\" ] && [ \"\$(tail -c 1 \"\$f\" | wc -l)\" -eq 0 ]; then echo >> \"\$f\"; fi",
            "echo \"$publicKeyLine\" >> \"\$f\" && echo tether-key-added",
        ).joinToString("; ")
        check('\'' !in script)
        return "sh -c '$script'"
    }

    enum class Outcome { ADDED, ALREADY_PRESENT }

    /** 이미 인증된 연결로 등록한다. 호출 전에 사용자 확인을 받아야 한다. */
    suspend fun register(connection: SshConnection, publicKeyLine: String): Outcome {
        val r = connection.exec(command(publicKeyLine))
        return when {
            r.exitCode == 0 && r.stdout.contains("tether-key-added") -> Outcome.ADDED
            r.exitCode == 0 && r.stdout.contains("tether-key-exists") -> Outcome.ALREADY_PRESENT
            else -> error("공개키를 등록하지 못했습니다: ${r.stderr.ifBlank { r.stdout }.trim().take(300)}")
        }
    }
}
