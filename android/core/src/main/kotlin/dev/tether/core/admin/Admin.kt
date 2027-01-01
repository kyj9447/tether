package dev.tether.core.admin

import dev.tether.core.ssh.SshConnection
import dev.tether.core.ssh.exec
import dev.tether.core.ssh.shellQuote

/** 관리자 권한으로 할 일 하나. [commands] 는 화면에 보이는 그대로 실행된다. */
data class AdminTask(val id: String, val title: String, val commands: List<String>)

/**
 * 앱이 root 로 실행할 수 있는 작업의 전부.
 * 서버는 작업 이름만 알려 준다. 서버가 보낸 문자열은 어떤 것도 root 로 실행하지 않는다.
 */
object AdminTasks {
    const val LINGER = "linger"
    /** 권한 없이 켤 수 있으면 켜고, 켜져 있으면 0 으로 끝난다. */
    const val LINGER_CHECK = "/bin/sh -c 'f=/var/lib/systemd/linger/\$(id -un); [ -e \"\$f\" ] || loginctl --no-ask-password enable-linger >/dev/null 2>&1; [ -e \"\$f\" ]'"
    private val USER = Regex("[a-z_][a-z0-9_-]{0,31}")
    private val PACKAGES = mapOf(
        "podman" to "컨테이너 실행기 podman 설치", "python3-venv" to "Python 가상 환경 설치", "unzip" to "압축 도구 unzip 설치",
        "libgomp1" to "병렬 계산 라이브러리 설치", "libvulkan1" to "Vulkan 실행기 설치", "mesa-vulkan-drivers" to "Vulkan GPU 드라이버 설치",
    )

    /** 모르는 작업은 버린다. [user] 는 권한을 받을 계정이다. */
    fun of(ids: List<String>, user: String): List<AdminTask> {
        if (!USER.matches(user)) return emptyList()
        // 그룹은 다음 로그인부터, 장치 권한은 지금 바로 듣는다. 둘 다 해야 재부팅 없이 쓰고 재부팅 뒤에도 남는다.
        fun device(groups: List<String>, paths: String) = groups.map { "if getent group $it >/dev/null; then usermod -aG $it $user; fi" } +
            "for d in $paths; do if [ -c \"\$d\" ]; then setfacl -m u:$user:rw \"\$d\" || true; fi; done"
        val tasks = ids.distinct().mapNotNull { id ->
            when (id) {
                "gpu" -> AdminTask(id, "$user 계정이 GPU 를 쓰도록 허용", device(listOf("render", "video"), "/dev/kfd /dev/dri/renderD*"))
                "npu" -> AdminTask(id, "$user 계정이 NPU 를 쓰도록 허용", device(listOf("render"), "/dev/accel/accel*"))
                "memlock" -> AdminTask(id, "$user 계정이 NPU 용 메모리를 고정하도록 허용", listOf(
                    "echo '$user - memlock unlimited' >/etc/security/limits.d/90-tether-$user.conf",
                    "for p in \$(pgrep -u $user -x 'systemd|tether'); do prlimit --pid \"\$p\" --memlock=unlimited:unlimited || true; done"))
                LINGER -> AdminTask(id, "로그아웃해도 $user 계정의 작업을 유지", listOf("loginctl enable-linger $user"))
                else -> null
            }
        }
        val pkgs = ids.distinct().filter { it.startsWith("pkg:") }.map { it.removePrefix("pkg:") }.filter { it in PACKAGES }
        return tasks + if (pkgs.isEmpty()) emptyList() else listOf(AdminTask("pkg", pkgs.joinToString { PACKAGES.getValue(it) }, listOf(
            "export DEBIAN_FRONTEND=noninteractive NEEDRESTART_MODE=l",
            "apt-get -o DPkg::Lock::Timeout=120 update",
            "apt-get -o DPkg::Lock::Timeout=120 install -y ${pkgs.joinToString(" ")}")))
    }

    fun script(tasks: List<AdminTask>) = tasks.flatMap { it.commands }.joinToString("\n")
}

sealed interface AdminResult {
    data object Ok : AdminResult
    /** 암호가 틀렸거나 그 계정에 암호가 없다. */
    data object WrongPassword : AdminResult
    data object PasswordNeeded : AdminResult
    /** 이 계정은 sudo 를 쓸 수 없다. */
    data object NotAllowed : AdminResult
    data class Failed(val message: String) : AdminResult
}

object Admin {
    private const val ROOT = "tether-root-ok"
    private val DENIED = Regex("not in the sudoers|may not run|not allowed to|afraid I can't do that", RegexOption.IGNORE_CASE)
    private val WRONG = Regex("incorrect password|try again|authentication fail|no password was provided|password is required|incorrect authentication", RegexOption.IGNORE_CASE)

    /**
     * [password] 는 sudo 의 표준 입력으로만 보낸다. 명령줄, 환경 변수, 기록에는 남지 않고, 쓰고 나면 지운다.
     * 이전 인증은 재사용하지 않고(-k), 한 번에 한 번만 시도한다. 비어 있으면 암호 없이 되는지만 본다.
     */
    suspend fun run(ssh: SshConnection, script: String, password: ByteArray, onLine: (String) -> Unit): AdminResult {
        val empty = password.isEmpty()
        val input = password + '\n'.code.toByte()
        password.fill(0)
        try {
            val root = "echo $ROOT; exec </dev/null 2>&1; set -e\n$script"
            val sudo = if (empty) "sudo -n" else "sudo -S -k -p \"\""
            // 사용자 셸 설정이 바꿔치기한 sudo 를 부르지 않도록 PATH 를 고정한다.
            val outer = "export LC_ALL=C PATH=/usr/sbin:/usr/bin:/sbin:/bin:/run/wrappers/bin; " +
                "if [ \"\$(id -u)\" = 0 ]; then exec /bin/sh -c \"\$1\" tether; fi; exec $sudo -- /bin/sh -c \"\$1\" tether"
            var entered = false
            val r = ssh.exec("/bin/sh -c ${shellQuote(outer)} tether ${shellQuote(root)}", if (empty) null else input, 15 * 60_000L) { if (it == ROOT) entered = true else if (entered) onLine(it) }
            if (entered) return if (r.exitCode == 0) AdminResult.Ok else AdminResult.Failed("명령이 실패했습니다 (종료 코드 ${r.exitCode}).")
            return when {
                DENIED.containsMatchIn(r.stderr) -> AdminResult.NotAllowed
                WRONG.containsMatchIn(r.stderr) -> if (empty) AdminResult.PasswordNeeded else AdminResult.WrongPassword
                r.exitCode == 127 -> AdminResult.Failed("서버에 sudo 가 없습니다. 관리자 계정으로 직접 실행해야 합니다.")
                else -> AdminResult.Failed("sudo 를 실행하지 못했습니다: ${r.stderr.trim().take(300)}")
            }
        } finally { input.fill(0) }
    }
}
