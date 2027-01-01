package dev.tether.app.ui

import dev.tether.design.*
import dev.tether.keys.KeysRoute
import dev.tether.keys.algorithmLabel
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tether.app.*
import dev.tether.app.data.Bundles
import dev.tether.core.install.StepState
import dev.tether.ssh.SshException
import dev.tether.core.sync.AppOutdatedException

@Composable
fun SetupScreen(reinstall: Boolean) {
    val app = LocalApp.current; val nav = LocalNav.current; val active = LocalProfile.current; val context = ctx()
    val s by active.setup.state.collectAsStateWithLifecycle()
    val act = rememberAction()
    LaunchedEffect(active) { if (s.phase == SetupPhase.Idle) active.setup.start(reinstall) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) act.run { Bundles.import(context, uris); active.setup.start(reinstall) }
    }
    fun editProfile() {
        active.profile?.let { p -> app.form = ProfileForm(p) }
        nav.popTo { it is Screen.EditConnection }
        if (nav.top !is Screen.EditConnection) nav.go(Screen.EditConnection)
    }

    Page(if (reinstall) "서버 프로그램 설치" else "서버 준비") {
        active.profile?.let { Hint(if (it.address.startsWith(it.name)) it.address else "${it.name}, ${it.address}") }
        when (val p = s.phase) {
            is SetupPhase.ConfirmHost -> Panel(accent = Tok.color.ink) {
                Text("처음 접속하는 서버", style = Tok.text.heading)
                Text("지문이 서버와 같은지 확인하세요.", style = Tok.text.note)
                Text("${algorithmLabel(p.key.type)}\n${p.key.fingerprint}", style = Tok.text.code)
                Hint("ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub")
                BigButton("지문이 맞습니다", { active.setup.confirmHost(p.key) })
                TextBtn({ active.setup.cancel(); nav.back() }) { Text("취소") }
            }
            is SetupPhase.NeedPassphrase -> PassphrasePanel(p.keyId) { active.setup.start(reinstall) }
            is SetupPhase.NeedBundle -> Panel {
                Text("설치 파일 필요", style = Tok.text.heading)
                Text("manifest.json, manifest.json.sig, tether-… 또는 이를 담은 zip", style = Tok.text.note)
                ErrorNotice(act)
                BigButton("설치 파일 고르기", { picker.launch(arrayOf("*/*")) }, busy = act.busy)
            }
            is SetupPhase.Failed -> FailedPanel(p, onRetry = { active.setup.start(reinstall) }, onPick = { picker.launch(arrayOf("*/*")) }, onEdit = ::editProfile, onRegister = {
                active.profile?.let { pr -> nav.go(Screen.Keys(KeysRoute.Register(pr.keyId))) }
            })
            is SetupPhase.Done -> Panel(accent = Tok.color.ink) {
                Text("준비 완료", style = Tok.text.heading)
                Text(if (p.models > 0) "서버 ${p.version}" else "서버 ${p.version}. 백엔드와 모델 설치 필요", style = Tok.text.note)
                p.note?.let { Hint(it) }
                if (p.models == 0) BigButton("백엔드 추가", { active.setup.cancel(); nav.reset(Screen.Connections, Screen.Home, Screen.Settings, Screen.AddBackend) })
                TextBtn({ active.setup.cancel(); nav.reset(Screen.Connections, Screen.Home) }, Modifier.fillMaxWidth()) { Text("워크스페이스로") }
            }
            else -> Unit
        }
        if (s.phase !is SetupPhase.Failed) ErrorNotice(act)
        s.host?.let { Label("조사한 서버 사양"); HostPanel(it); Label("진행 상황") }
        ListPanel {
            StepRow(s.connect.label, s.connect.state, s.connect.message, 0, 0)
            s.steps.forEach { StepRow(it.step.label, it.state, it.message, it.done, it.total) }
            StepRow(s.hello.label, s.hello.state, s.hello.message, 0, 0)
            StepRow(s.selfTest.label, s.selfTest.state, s.selfTest.message, 0, 0)
        }
        if (s.phase is SetupPhase.Running) TextBtn({ active.setup.cancel(); nav.back() }) { Text("중단") }
    }
}

@Composable
private fun FailedPanel(p: SetupPhase.Failed, onRetry: () -> Unit, onPick: () -> Unit, onEdit: () -> Unit, onRegister: () -> Unit) {
    val changed = p.cause as? SshException.HostKeyChanged
    Panel(accent = Tok.color.error) {
        Text(when { changed != null -> "호스트 키가 바뀌어 차단했습니다"; p.cause is SshException.AuthFailed -> "공개키가 등록되지 않은 것 같습니다"; p.cause is AppOutdatedException -> "앱을 업데이트해야 합니다"; else -> "진행하지 못했습니다" }, color = Tok.color.error, style = Tok.text.heading)
        if (changed != null) {
            Text("서버를 다시 설치한 적이 없다면 접속하지 마세요. 누군가 연결을 가로채는 것일 수 있습니다.", style = Tok.text.note)
            Text("고정: ${changed.pinned.fingerprint}\n지금: ${changed.presented.fingerprint}", style = Tok.text.code)
            Hint("고정 해제: 연결 편집")
            SoftButton("연결 편집", onEdit)
        } else {
            Text(p.message, style = Tok.text.note)
            (p.cause as? AppOutdatedException)?.let { AppUpdateButton(it) }
            if (p.cause is SshException.AuthFailed) BigButton("키 관리에서 공개키 등록", onRegister)
            Row(horizontalArrangement = Arrangement.spacedBy(Tok.space.md)) {
                SoftButton("다시 시도", onRetry, icon = Ico.Refresh)
                if (p.cause is SshException) SoftButton("연결 편집", onEdit)
                if (p.code == "missing" || p.code == "no_artifact" || p.code == "error" || p.code == "size") SoftButton("다른 파일", onPick)
            }
        }
    }
}

@Composable
fun PassphrasePanel(keyId: String, onUnlocked: () -> Unit) {
    val app = LocalApp.current; val act = rememberAction()
    var pass by remember { mutableStateOf("") }
    Panel {
        Text("'${app.keys.get(keyId)?.name}' 키의 암호", style = Tok.text.heading)
        Field("키 암호", pass, { pass = it }, secret = true, mask = PasswordVisualTransformation())
        ErrorNotice(act)
        BigButton("잠금 해제", { act.run { if (app.keys.unlock(keyId, pass)) { pass = ""; onUnlocked() } else throw IllegalArgumentException("키 암호가 맞지 않습니다.") } }, enabled = pass.isNotEmpty(), busy = act.busy)
    }
}

@Composable
private fun StepRow(label: String, state: StepState, message: String, done: Long, total: Long) {
    Column(Modifier.fillMaxWidth().padding(horizontal = Tok.space.xl, vertical = Tok.space.md)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(Tok.size.icon), Alignment.Center) {
                when (state) {
                    StepState.RUNNING -> Spinner()
                    StepState.OK -> Icon(Ico.Check, "완료", tint = Tok.color.ink)
                    StepState.SKIPPED -> Icon(Ico.Check, "건너뜀", tint = Tok.color.faint)
                    StepState.ERROR -> Icon(Ico.Close, "실패", tint = Tok.color.error)
                    StepState.WAITING -> Surface(Modifier.size(Tok.size.dot), shape = Tok.shape.button, color = Tok.color.line) {}
                }
            }
            Spacer(Modifier.width(Tok.space.lg))
            Text(label, Modifier.weight(1f), style = Tok.text.note, color = if (state == StepState.WAITING) Tok.color.faint else Tok.color.ink)
            if (total > 0 && state == StepState.RUNNING) Hint("${bytes(done)} / ${bytes(total)}")
        }
        if (message.isNotEmpty()) Hint(message, Modifier.padding(start = Tok.space.xxxl), if (state == StepState.ERROR) Tok.color.error else Tok.color.sub)
        if (total > 0 && state == StepState.RUNNING) Progress(done.toFloat() / total, Modifier.padding(start = Tok.space.xxxl, top = Tok.space.sm))
    }
}
