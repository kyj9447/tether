package dev.tether.app.ui

import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tether.core.admin.AdminTasks

/** 무엇을 관리자 권한으로 실행하는지 그대로 보여 주고 sudo 암호를 받는다. 암호는 이 칸에만 있다가 보내는 즉시 지운다. */
@Composable
fun AdminPanel(ids: List<String>, why: String, then: suspend () -> Unit) {
    val active = LocalProfile.current; val s by active.admin.state.collectAsStateWithLifecycle()
    val tasks = active.admin.tasks(ids); val accounts = remember(active) { active.admin.accounts() }
    var user by remember { mutableStateOf(accounts.firstOrNull()?.user) }
    var password by remember { mutableStateOf("") }
    var detail by remember { mutableStateOf(false) }
    val account = accounts.firstOrNull { it.user == user } ?: return
    Panel(color = MaterialTheme.colorScheme.secondaryContainer) {
        Text("관리자 권한이 필요합니다", style = MaterialTheme.typography.titleMedium)
        Text(why, style = MaterialTheme.typography.bodyMedium)
        tasks.forEach { Text("• ${it.title}", style = MaterialTheme.typography.bodyMedium) }
        TextButton({ detail = !detail }) { Text(if (detail) "명령 접기" else "실행할 명령 보기") }
        if (detail) SelectionContainer { CodeBox(AdminTasks.script(tasks)) }
        if (accounts.size > 1) Choice("인증할 계정", accounts.map { it.user to it.user + if (it.id == active.id) " (지금 계정)" else "" }, user, { user = it; password = "" }, help = "sudo 를 쓸 수 있는 계정을 고르세요.")
        Field("${account.user} 의 sudo 암호", password, { password = it }, secret = true, mask = PasswordVisualTransformation(), enabled = !s.running,
            help = "서버의 sudo 에만 SSH 로 전달하고 저장하지 않습니다. 암호 없이 sudo 를 쓰는 서버면 비워 두세요.")
        if (s.log.isNotEmpty()) CodeBox(s.log.takeLast(12).joinToString("\n"))
        s.error?.let { Notice(it, error = true) }
        BigButton("관리자 권한으로 실행", { val p = password.toByteArray(); password = ""; active.admin.start(ids, account, p, then) }, busy = s.running)
    }
}
