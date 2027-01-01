package dev.tether.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tether.app.*
import dev.tether.app.data.Bundles
import dev.tether.core.install.StepState
import dev.tether.core.ssh.SshException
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
        active.profile?.let { p -> app.form = ProfileForm(p.id, p.name, p.host, p.port.toString(), p.user, p.keyId) }
        nav.popTo { it is Screen.EditConnection }
        if (nav.top !is Screen.EditConnection) nav.go(Screen.EditConnection)
    }

    Page(if (reinstall) "서버 프로그램 설치" else "서버 준비") {
        active.profile?.let { Hint(if (it.address.startsWith(it.name)) it.address else "${it.name}, ${it.address}") }
        when (val p = s.phase) {
            is SetupPhase.ConfirmHost -> Panel(color = MaterialTheme.colorScheme.tertiaryContainer) {
                Text("처음 접속하는 서버입니다", style = MaterialTheme.typography.titleMedium)
                Text("아래 지문이 서버의 것과 같은지 확인하세요. 확인하면 이 키를 고정하고, 나중에 바뀌면 접속을 차단합니다.", style = MaterialTheme.typography.bodyMedium)
                Text("${algorithmLabel(p.key.type)}\n${p.key.fingerprint}", style = Mono)
                Hint("서버에서 확인: ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub", color = MaterialTheme.colorScheme.onTertiaryContainer)
                BigButton("지문이 맞습니다", { active.setup.confirmHost(p.key) })
                TextButton({ active.setup.cancel(); nav.back() }) { Text("취소") }
            }
            is SetupPhase.NeedPassphrase -> PassphrasePanel(p.keyId) { active.setup.start(reinstall) }
            is SetupPhase.NeedAdmin -> {
                AdminPanel(listOf(dev.tether.core.admin.AdminTasks.LINGER), "휴대폰 연결이 끊겨도 서버에서 작업이 이어지게 하려면 관리자 권한이 한 번 필요합니다.") { active.setup.start(reinstall, true) }
                TextButton({ active.admin.reset(); active.setup.start(reinstall, true) }, Modifier.fillMaxWidth()) { Text("건너뛰기") }
                Hint("건너뛰면 백그라운드 프로세스로 실행합니다. 서버를 재부팅한 뒤에는 앱이 접속할 때 다시 시작합니다.")
            }
            is SetupPhase.NeedBundle -> Panel {
                Text("설치 파일이 필요합니다", style = MaterialTheme.typography.titleMedium)
                Text("이 앱에는 아직 배포 저장소 주소가 없습니다. 배포 묶음의 파일들(manifest.json, manifest.json.sig, tether-…)을 함께 고르거나, 이들을 담은 zip 하나를 고르세요. 서명을 확인한 뒤 SFTP 로 올립니다.", style = MaterialTheme.typography.bodyMedium)
                ErrorNotice(act)
                BigButton("설치 파일 고르기", { picker.launch(arrayOf("*/*")) }, busy = act.busy)
            }
            is SetupPhase.Failed -> FailedPanel(p, onRetry = { active.setup.start(reinstall) }, onPick = { picker.launch(arrayOf("*/*")) }, onEdit = ::editProfile, onRegister = {
                active.profile?.let { pr -> app.form = ProfileForm(pr.id, pr.name, pr.host, pr.port.toString(), pr.user, pr.keyId); nav.go(Screen.RegisterKey(pr.keyId, true)) }
            })
            is SetupPhase.Done -> Panel(color = MaterialTheme.colorScheme.primaryContainer) {
                Text("준비가 끝났습니다", style = MaterialTheme.typography.titleMedium)
                Text(if (p.models > 0) "서버 ${p.version} 이 실행 중입니다. 바로 대화를 시작할 수 있습니다." else "서버 ${p.version} 이 실행 중입니다. 다음은 이 서버에 맞는 백엔드를 고르고, 거기에 모델을 설치하는 단계입니다.", style = MaterialTheme.typography.bodyMedium)
                p.note?.let { Hint(it, color = MaterialTheme.colorScheme.onPrimaryContainer) }
                if (p.models == 0) BigButton("백엔드 추가", { active.setup.cancel(); nav.reset(Screen.Connections, Screen.Home, Screen.Settings, Screen.AddBackend) })
                TextButton({ active.setup.cancel(); nav.reset(Screen.Connections, Screen.Home) }, Modifier.fillMaxWidth()) { Text("워크스페이스로") }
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
        if (s.phase is SetupPhase.Running) TextButton({ active.setup.cancel(); nav.back() }) { Text("중단") }
    }
}

@Composable
private fun FailedPanel(p: SetupPhase.Failed, onRetry: () -> Unit, onPick: () -> Unit, onEdit: () -> Unit, onRegister: () -> Unit) {
    val changed = p.cause as? SshException.HostKeyChanged
    Panel(color = MaterialTheme.colorScheme.errorContainer) {
        Text(when { changed != null -> "호스트 키가 바뀌어 차단했습니다"; p.cause is SshException.AuthFailed -> "공개키가 등록되지 않은 것 같습니다"; p.cause is AppOutdatedException -> "앱을 업데이트해야 합니다"; else -> "진행하지 못했습니다" }, style = MaterialTheme.typography.titleMedium)
        if (changed != null) {
            Text("서버를 다시 설치한 적이 없다면 누군가 연결을 가로채는 것일 수 있습니다. 이유를 확인하기 전에는 접속하지 마세요.", style = MaterialTheme.typography.bodyMedium)
            Text("고정: ${changed.pinned.fingerprint}\n지금: ${changed.presented.fingerprint}", style = Mono)
            Hint("바뀐 것이 확실하면 연결 편집에서 고정을 해제할 수 있습니다.", color = MaterialTheme.colorScheme.onErrorContainer)
            SoftButton("연결 편집", onEdit)
        } else {
            Text(p.message, style = MaterialTheme.typography.bodyMedium)
            (p.cause as? AppOutdatedException)?.let { AppUpdateButton(it) }
            if (p.cause is SshException.AuthFailed) BigButton("공개키 등록하기", onRegister)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SoftButton("다시 시도", onRetry, icon = Ico.Refresh)
                if (p.cause is SshException) SoftButton("연결 편집", onEdit)
                if (p.code == "missing" || p.code == "no_artifact" || p.code == "error" || p.code == "size") SoftButton("다른 파일", onPick)
            }
            if (p.code != null) Hint("끝난 단계는 건너뛰고 이어서 진행합니다.", color = MaterialTheme.colorScheme.onErrorContainer)
        }
    }
}

@Composable
fun PassphrasePanel(keyId: String, onUnlocked: () -> Unit) {
    val app = LocalApp.current; val act = rememberAction()
    var pass by remember { mutableStateOf("") }
    Panel {
        Text("'${app.keys.get(keyId)?.name}' 키의 암호", style = MaterialTheme.typography.titleMedium)
        Field("키 암호", pass, { pass = it }, secret = true, mask = PasswordVisualTransformation(), help = "키를 푸는 데만 쓰며 서버로 보내지 않습니다.")
        ErrorNotice(act)
        BigButton("잠금 해제", { act.run { if (app.keys.unlock(keyId, pass)) { pass = ""; onUnlocked() } else throw IllegalArgumentException("키 암호가 맞지 않습니다.") } }, enabled = pass.isNotEmpty(), busy = act.busy)
    }
}

@Composable
private fun StepRow(label: String, state: StepState, message: String, done: Long, total: Long) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 9.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(20.dp), Alignment.Center) {
                when (state) {
                    StepState.RUNNING -> CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    StepState.OK -> Icon(Ico.Check, "완료", tint = LocalExtra.current.ok)
                    StepState.SKIPPED -> Icon(Ico.Check, "건너뜀", tint = MaterialTheme.colorScheme.outline)
                    StepState.ERROR -> Icon(Ico.Close, "실패", tint = MaterialTheme.colorScheme.error)
                    StepState.WAITING -> Surface(Modifier.size(7.dp), shape = androidx.compose.foundation.shape.CircleShape, color = MaterialTheme.colorScheme.outlineVariant) {}
                }
            }
            Spacer(Modifier.width(12.dp))
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = if (state == StepState.WAITING) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.onSurface)
            if (total > 0 && state == StepState.RUNNING) Hint("${bytes(done)} / ${bytes(total)}")
        }
        if (message.isNotEmpty()) Hint(message, Modifier.padding(start = 32.dp), if (state == StepState.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        if (total > 0 && state == StepState.RUNNING) LinearProgressIndicator({ (done.toFloat() / total).coerceIn(0f, 1f) }, Modifier.fillMaxWidth().padding(start = 32.dp, top = 6.dp))
    }
}
