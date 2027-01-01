package dev.tether.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tether.app.ProfileForm
import dev.tether.app.data.KeyInfo
import dev.tether.app.data.Profile
import java.util.UUID

fun algorithmLabel(a: String) = when { a == "ssh-ed25519" -> "Ed25519"; a == "ssh-rsa" -> "RSA"; a.startsWith("ecdsa-sha2-nistp") -> "ECDSA P-" + a.removePrefix("ecdsa-sha2-nistp"); else -> a }

@Composable
fun EditConnectionScreen() {
    val app = LocalApp.current; val nav = LocalNav.current
    val keys by app.keys.keys.collectAsStateWithLifecycle()
    val form = app.form
    val first = nav.stack.size == 1
    val existing = app.profiles.get(form.id)
    var showProblem by remember { mutableStateOf(false) }
    var dropPin by remember { mutableStateOf(false) }

    Page(if (form.id == null) "SSH 연결 추가" else "연결 편집") {
        if (first) Text("Tether 는 SSH 로만 서버에 연결합니다. 접속에 성공하면 서버 프로그램 설치부터 시험까지 자동으로 진행합니다.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Field("이름 (선택)", form.name, { app.form = form.copy(name = it) }, placeholder = "작업용 서버")
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp)) {
            Field("호스트", form.host, { app.form = form.copy(host = it.trim()) }, Modifier.weight(1f), placeholder = "주소 또는 IP", code = true)
            Field("포트", form.port, { app.form = form.copy(port = it.filter(Char::isDigit).take(5)) }, Modifier.width(96.dp), number = true)
        }
        Field("사용자", form.user, { app.form = form.copy(user = it.trim()) }, placeholder = "서버 계정 이름", code = true)

        Label("SSH 키")
        val key = keys.firstOrNull { it.id == form.keyId }
        if (key != null) KeySummary(key) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SoftButton("공개키 등록", { nav.go(Screen.RegisterKey(key.id, true)) })
                SoftButton("다른 키 사용", { nav.go(Screen.Keys(true)) })
            }
        } else {
            Row(Modifier.height(IntrinsicSize.Min), Arrangement.spacedBy(10.dp)) {
                BigChoice("새 키 만들기", "이 휴대폰에서 키를 만들고 공개키만 서버에 등록합니다.", Ico.Add, Modifier.weight(1f)) { nav.go(Screen.NewKey(true)) }
                BigChoice("기존 키 가져오기", "이미 서버에 등록된 개인키를 파일이나 붙여넣기로 가져옵니다.", Ico.Key, Modifier.weight(1f)) { nav.go(Screen.ImportKey(true)) }
            }
            if (keys.isNotEmpty()) SoftButton("저장된 키에서 고르기 (${keys.size})", { nav.go(Screen.Keys(true)) }, Modifier.fillMaxWidth())
        }
        if (key != null && form.id == null) Hint("이 키의 공개키가 접속할 계정에 등록되어 있어야 합니다.")
        if (existing?.pin != null) Panel {
            Text("고정된 호스트 지문", style = MaterialTheme.typography.titleSmall)
            Text(existing.pin.fingerprint, style = Mono)
            Hint("서버를 다시 설치해서 키가 바뀐 것이 확실할 때만 지우세요. 다음 접속 때 새 지문을 다시 확인합니다.")
            TextButton({ dropPin = true }) { Text("고정 해제", color = MaterialTheme.colorScheme.error) }
        }
        if (showProblem) form.problem?.let { Notice(it, error = true) }
        BigButton("저장하고 접속", {
            if (form.problem != null) { showProblem = true; return@BigButton }
            saveAndConnect(app, nav, form)
        })
    }
    if (dropPin && existing != null) Confirm("호스트 지문 고정을 해제할까요?", "바뀐 이유를 모른다면 해제하지 마세요. 다른 컴퓨터가 서버인 척하는 것일 수 있습니다.", "해제", {
        app.saveProfile(existing.copy(pin = null, setupDone = false))
    }, { dropPin = false }, danger = true)
}

/** 폼이 완성돼 있으면 저장하고 설치 화면으로 간다. */
fun saveAndConnect(app: dev.tether.app.AppState, nav: Navigator, form: ProfileForm) {
    val old = app.profiles.get(form.id)
    val p = Profile(form.id ?: UUID.randomUUID().toString(), form.name.trim().ifEmpty { "${form.user}@${form.host}" }, form.host, form.port.toInt(), form.user, form.keyId!!, old?.pin, false)
    app.saveProfile(p)
    app.form = form.copy(id = p.id, name = p.name)
    nav.reset(Screen.Connections, Screen.Setup())
}

@Composable
private fun BigChoice(title: String, text: String, icon: androidx.compose.ui.graphics.vector.ImageVector, modifier: Modifier, onClick: () -> Unit) {
    Surface(onClick, modifier.fillMaxHeight(), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.primaryContainer, contentColor = MaterialTheme.colorScheme.onPrimaryContainer) {
        Column(Modifier.padding(16.dp), Arrangement.spacedBy(8.dp)) {
            Icon(icon, null); Text(title, style = MaterialTheme.typography.titleMedium); Text(text, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
fun KeySummary(key: KeyInfo, actions: @Composable () -> Unit = {}) = Panel {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(Ico.Key, null, tint = MaterialTheme.colorScheme.primary); Spacer(Modifier.width(10.dp))
        Column { Text(key.name, style = MaterialTheme.typography.titleMedium); Hint(algorithmLabel(key.algorithm) + (if (key.generated) ", 이 휴대폰에서 생성" else ", 가져온 키") + if (key.encrypted) ", 암호 있음" else "") }
    }
    Text(key.fingerprint, style = Mono)
    actions()
}

/** 앱의 뿌리. 백엔드, 모델, 프로파일, 워크스페이스는 모두 여기서 고른 연결에 속한다. */
@Composable
fun ConnectionsScreen() {
    val app = LocalApp.current; val nav = LocalNav.current
    val list by app.profiles.profiles.collectAsStateWithLifecycle(); val active by app.active.collectAsStateWithLifecycle()
    var remove by remember { mutableStateOf<Profile?>(null) }
    fun form(p: Profile) { app.form = ProfileForm(p.id, p.name, p.host, p.port.toString(), p.user, p.keyId) }
    Page("SSH 연결", actions = { IconButton({ nav.go(Screen.Keys()) }) { Icon(Ico.Key, "SSH 키") } }) {
        list.forEach { p -> key(p.id) {
            Panel(onClick = { app.activate(p.id); if (p.setupDone) nav.go(Screen.Home) else { form(p); nav.go(Screen.Setup()) } }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Ico.Server, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary); Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(p.name, style = MaterialTheme.typography.titleMedium)
                        if (p.name != p.address) Hint(p.address)
                        val a = active?.takeIf { it.id == p.id }
                        if (!p.setupDone) Hint("설치 전")
                        else if (a != null) { val c by a.session.conn.collectAsStateWithLifecycle(); Row(verticalAlignment = Alignment.CenterVertically) { ConnDot(c); Spacer(Modifier.width(6.dp)); Hint(connLabel(c)) } }
                    }
                    IconButton({ form(p); nav.go(Screen.EditConnection) }) { Icon(Ico.Edit, "편집") }
                    IconButton({ remove = p }) { Icon(Ico.Delete, "삭제") }
                }
            }
        } }
        SoftButton("SSH 연결 추가", { app.form = app.newForm(); nav.go(Screen.EditConnection) }, Modifier.fillMaxWidth(), Ico.Add)
        Hint("백엔드, 모델, 프로파일, 워크스페이스는 연결마다 따로 관리합니다.")
    }
    remove?.let { p ->
        Confirm("'${p.name}' 연결을 지울까요?", "이 휴대폰의 접속 정보와 세션 사본을 지웁니다. 서버의 세션, 모델, 파일은 그대로 남습니다.", "삭제", {
            app.deleteProfile(p.id)
            if (app.profiles.profiles.value.isEmpty()) { app.form = app.newForm(); nav.reset(Screen.EditConnection) }
        }, { remove = null }, danger = true)
    }
}
