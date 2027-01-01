package dev.tether.app.ui

import dev.tether.design.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tether.app.ProfileForm
import dev.tether.app.data.Profile
import dev.tether.keys.keyLine
import java.util.UUID

@Composable
fun EditConnectionScreen() {
    val app = LocalApp.current; val nav = LocalNav.current
    val keys by app.keys.keys.collectAsStateWithLifecycle()
    val form = app.form
    val profiles by app.profiles.profiles.collectAsStateWithLifecycle(); val first = profiles.isEmpty()
    val existing = app.profiles.get(form.id)
    var showProblem by remember { mutableStateOf(false) }
    var dropPin by remember { mutableStateOf(false) }; var remove by remember { mutableStateOf(false) }

    Page(if (form.id == null) "SSH 연결 추가" else "연결 편집", actions = { if (existing != null) IconBtn({ remove = true }) { Icon(Ico.Delete, "연결 삭제") } }) {
        if (first) Text("Tether 는 SSH 로만 서버에 연결합니다. 접속에 성공하면 서버 프로그램 설치부터 시험까지 자동으로 진행합니다.",
            style = Tok.text.note, color = Tok.color.sub)
        Field("이름 (선택)", form.name, { app.form = form.copy(name = it) }, placeholder = "작업용 서버")
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(Tok.space.md)) {
            Field("호스트", form.host, { app.form = form.copy(host = it.trim()) }, Modifier.weight(1f), placeholder = if (form.cloudflare) "ssh.example.com" else "주소 또는 IP", code = true)
            if (!form.cloudflare) Field("포트", form.port, { app.form = form.copy(port = it.filter(Char::isDigit).take(5)) }, Modifier.width(Tok.size.portField), number = true)
        }
        CheckRow("Cloudflare Tunnel 로 접속", form.cloudflare, { app.form = form.copy(cloudflare = it) },
            if (form.cloudflare) "서버에서 cloudflared 가 이 호스트 이름을 SSH 로 연결하고 있어야 합니다. 포트는 정하지 않습니다. Access 로그인이 걸린 주소는 지원하지 않습니다." else null)
        Field("사용자", form.user, { app.form = form.copy(user = it.trim()) }, placeholder = "서버 계정 이름", code = true)

        Label("SSH 키")
        // 키는 여기서 고르기만 한다. 만들고 가져오고 지우는 일은 키 관리의 몫이다.
        val key = keys.firstOrNull { it.id == form.keyId }
        LaunchedEffect(keys) { if (keys.none { it.id == app.form.keyId }) app.form = app.form.copy(keyId = keys.lastOrNull()?.id) }
        if (keys.isEmpty()) Notice("저장된 키가 없습니다. 키 관리에서 키를 만들거나 가져온 뒤 여기서 고르세요.") { SoftButton("키 관리 열기", { nav.go(Screen.Keys()) }, icon = Ico.Key) }
        else {
            ListPanel {
                keys.forEachIndexed { i, k ->
                    if (i > 0) Line()
                    Row2(k.name, keyLine(k) + "\n" + k.fingerprint, trailing = { Mark(k.id == key?.id) }) { app.form = app.form.copy(keyId = k.id) }
                }
            }
            Hint("고른 키의 공개키가 접속할 계정에 등록되어 있어야 합니다. 키를 추가하거나 공개키를 꺼내는 일은 키 관리에서 합니다.")
        }
        if (existing?.pin != null) Panel {
            Text("고정된 호스트 지문", style = Tok.text.subhead)
            Text(existing.pin.fingerprint, style = Tok.text.code)
            Hint("서버를 다시 설치해서 키가 바뀐 것이 확실할 때만 지우세요. 다음 접속 때 새 지문을 다시 확인합니다.")
            TextBtn({ dropPin = true }) { Text("고정 해제", color = Tok.color.error) }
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
    if (remove && existing != null) Confirm("'${existing.name}' 연결을 지울까요?", "이 휴대폰의 접속 정보와 세션 사본을 지웁니다. 서버의 세션, 모델, 파일은 그대로 남습니다. SSH 키는 키 관리에 남습니다.", "삭제", {
        app.deleteProfile(existing.id); app.form = app.newForm(); nav.reset(Screen.Connections)
    }, { remove = false }, danger = true)
}

/** 폼이 완성돼 있으면 저장하고 설치 화면으로 간다. */
fun saveAndConnect(app: dev.tether.app.AppState, nav: Navigator, form: ProfileForm) {
    val old = app.profiles.get(form.id)
    val p = Profile(form.id ?: UUID.randomUUID().toString(), form.name.trim().ifEmpty { "${form.user}@${form.host}" }, form.host, form.dialPort, form.user, form.keyId!!, old?.pin, false, form.cloudflare)
    app.saveProfile(p)
    app.form = form.copy(id = p.id, name = p.name)
    nav.reset(Screen.Connections, Screen.Setup())
}

/** 앱의 뿌리. 백엔드, 모델, 프로파일, 워크스페이스는 모두 여기서 고른 연결에 속한다. */
@Composable
fun ConnectionsScreen() {
    val app = LocalApp.current; val nav = LocalNav.current
    val list by app.profiles.profiles.collectAsStateWithLifecycle(); val active by app.active.collectAsStateWithLifecycle()
    fun form(p: Profile) { app.form = ProfileForm(p) }
    fun add() { app.form = app.newForm(); nav.go(Screen.EditConnection) }
    Page("SSH 연결", back = false, actions = { IconBtn(::add) { Icon(Ico.Add, "연결 추가") } }, bottom = { RootTabs(Screen.Connections) }) {
        if (list.isEmpty()) Hint("아직 연결이 없습니다. 서버 주소와 SSH 키로 첫 연결을 만드세요.")
        ListPanel {
            list.forEach { p -> key(p.id) {
                val a = active?.takeIf { it.id == p.id && p.setupDone }; val conn = a?.session?.conn?.collectAsStateWithLifecycle()?.value
                Row2(p.name, listOfNotNull(p.address.takeIf { it != p.name }, if (!p.setupDone) "설치 전" else conn?.let(::connLabel)).joinToString("\n"), trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) { if (conn != null) { ConnDot(conn); Spacer(Modifier.width(Tok.space.sm)) }; IconBtn({ form(p); nav.go(Screen.EditConnection) }) { Icon(Ico.Edit, "${p.name} 편집", Modifier.size(Tok.size.icon), tint = Tok.color.sub) } }
                }) { app.activate(p.id); if (p.setupDone) nav.go(Screen.Home) else { form(p); nav.go(Screen.Setup()) } }
                Line()
            } }
            Row2("SSH 연결 추가", icon = Ico.Add, onClick = ::add)
        }
        Hint("백엔드, 모델, 프로파일, 워크스페이스는 연결마다 따로 관리합니다.")
    }
}
