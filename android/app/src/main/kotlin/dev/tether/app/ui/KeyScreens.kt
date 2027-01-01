package dev.tether.app.ui

import android.app.Activity
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tether.app.BuildConfig
import dev.tether.app.data.Bundles
import dev.tether.app.data.KeyInfo
import dev.tether.app.data.Profile
import dev.tether.core.keys.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun KeysScreen(pick: Boolean) {
    val app = LocalApp.current; val nav = LocalNav.current
    val keys by app.keys.keys.collectAsStateWithLifecycle()
    val profiles by app.profiles.profiles.collectAsStateWithLifecycle()
    var rename by remember { mutableStateOf<KeyInfo?>(null) }
    var remove by remember { mutableStateOf<KeyInfo?>(null) }
    val act = rememberAction()
    Page(if (pick) "키 고르기" else "SSH 키") {
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp)) {
            SoftButton("새 키 만들기", { nav.go(Screen.NewKey(pick)) }, Modifier.weight(1f), Ico.Add)
            SoftButton("키 가져오기", { nav.go(Screen.ImportKey(pick)) }, Modifier.weight(1f), Ico.Key)
        }
        ErrorNotice(act)
        if (keys.isEmpty()) Hint("저장된 키가 없습니다.")
        keys.forEach { k ->
            val users = profiles.filter { it.keyId == k.id }
            KeySummary(k) {
                Hint(if (users.isEmpty()) "사용하는 연결 없음" else "사용 중: " + users.joinToString { it.name })
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (pick) SoftButton("이 키 사용", { app.form = app.form.copy(keyId = k.id); nav.backTo<Screen.EditConnection>() })
                    else SoftButton("공개키와 등록", { nav.go(Screen.RegisterKey(k.id)) })
                    Spacer(Modifier.weight(1f))
                    IconButton({ rename = k }) { Icon(Ico.Edit, "이름 바꾸기") }
                    IconButton({ remove = k }) { Icon(Ico.Delete, "삭제") }
                }
            }
        }
        Hint("개인키는 Android Keystore 로 암호화해 이 휴대폰에만 저장하며, 꺼내 보거나 내보낼 수 없습니다. 하나의 키를 여러 연결에서 쓸 수 있습니다.")
    }
    rename?.let { k ->
        var name by remember(k.id) { mutableStateOf(k.name) }
        Confirm("키 이름 바꾸기", "", "저장", { act.run { app.keys.rename(k.id, name, k.publicKeyLine.split(' ', limit = 3).getOrElse(2) { "" }) } }, { rename = null }) { Field("이름", name, { name = it }) }
    }
    remove?.let { k ->
        val users = profiles.filter { it.keyId == k.id }
        if (users.isNotEmpty()) AlertDialog({ remove = null }, title = { Text("사용 중인 키입니다") },
            text = { Text("다음 연결이 이 키로 접속합니다.\n\n${users.joinToString("\n") { "• ${it.name} (${it.address})" }}\n\n먼저 연결 편집에서 다른 키를 고르거나 연결을 지우세요.") },
            confirmButton = { TextButton({ remove = null }) { Text("확인") } })
        else Confirm("'${k.name}' 키를 지울까요?", "지운 개인키는 되살릴 수 없습니다. 서버에 등록된 공개키는 그대로 남습니다.", "삭제", { act.run { app.keys.delete(k.id) } }, { remove = null }, danger = true)
    }
}

@Composable
fun NewKeyScreen(pick: Boolean) {
    val app = LocalApp.current; val nav = LocalNav.current; val act = rememberAction()
    var kind by remember { mutableStateOf(KeyKind.ED25519) }
    var name by remember { mutableStateOf("") }
    var comment by remember { mutableStateOf(SshKeys.DEFAULT_COMMENT) }
    Page("새 키 만들기") {
        Label("종류")
        ListPanel {
            KeyKind.entries.forEachIndexed { i, k ->
                if (i > 0) Line()
                Row(Modifier.fillMaxWidth().clickable(enabled = !act.busy) { kind = k }.padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(kind == k, null, Modifier.padding(8.dp)); Column { Text(k.label, style = MaterialTheme.typography.bodyLarge); Hint(k.detail) }
                }
            }
        }
        Field("키 이름", name, { name = it }, placeholder = "내 키", help = "이 휴대폰에서만 보입니다.")
        Field("공개키 주석", comment, { comment = it }, help = "서버의 authorized_keys 에 남는 메모입니다. 나중에 바꿀 수 있습니다.")
        ErrorNotice(act)
        BigButton(if (act.busy) "만드는 중…" else "키 만들기", { act.run {
            val k = app.keys.generate(kind, name, comment)
            if (pick) app.form = app.form.copy(keyId = k.id)
            nav.replace(Screen.RegisterKey(k.id, pick))
        } }, busy = act.busy)
        Hint("키는 이 휴대폰에서 만들어지고 개인키는 밖으로 나가지 않습니다.")
    }
}

@Composable
fun ImportKeyScreen(pick: Boolean) {
    SecureWindow()
    val app = LocalApp.current; val nav = LocalNav.current; val act = rememberAction(); val context = ctx()
    // 붙여 넣은 개인키는 저장 상태에 남기지 않는다.
    var text by remember { mutableStateOf("") }
    var file by remember { mutableStateOf<Pair<String, ByteArray>?>(null) }
    var needPass by remember { mutableStateOf(false) }
    var pass by remember { mutableStateOf("") }
    var savePass by remember { mutableStateOf(true) }
    var name by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }

    // 개인키가 보이는 화면은 화면 녹화·최근 앱 미리보기에 나오지 않게 한다.
    if (!BuildConfig.DEBUG) DisposableEffect(Unit) {
        val w = (context as? Activity)?.window
        w?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { w?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }

    fun submit(raw: ByteArray, label: String?) = act.run {
        problem = null
        when (val r = withContext(Dispatchers.Default) { SshKeys.import(raw, pass.ifEmpty { null }) }) {
            is KeyImportResult.Error -> problem = r.message
            is KeyImportResult.NeedPassphrase -> { needPass = true; if (r.wrong) problem = "키 암호가 맞지 않습니다." }
            is KeyImportResult.Ok -> {
                val k = app.keys.add(r.key, name.ifBlank { label ?: "가져온 키" }, pass.ifEmpty { null }, savePass)
                text = ""; pass = ""; file = null
                if (pick) { app.form = app.form.copy(keyId = k.id); nav.backTo<Screen.EditConnection>() } else nav.replace(Screen.RegisterKey(k.id))
            }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) act.run {
            val (n, b) = withContext(Dispatchers.IO) {
                val s = context.contentResolver.openInputStream(uri) ?: throw IllegalStateException("파일을 열지 못했습니다.")
                Bundles.displayName(context, uri) to s.use { i -> val buf = ByteArray(65537); var n = 0; while (n < buf.size) { val r = i.read(buf, n, buf.size - n); if (r < 0) break; n += r }; buf.copyOf(n) }
            }
            file = n to b; needPass = false; pass = ""; problem = null
        }
    }
    LaunchedEffect(file) { file?.let { submit(it.second, it.first) } }

    Page("기존 키 가져오기") {
        Text("서버에 이미 등록해 둔 개인키를 가져옵니다. OpenSSH 형식의 Ed25519, ECDSA, RSA 키를 지원합니다.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Field("키 이름 (선택)", name, { name = it }, placeholder = "가져온 키")
        SoftButton(file?.first ?: "파일에서 고르기", { picker.launch(arrayOf("*/*")) }, Modifier.fillMaxWidth(), Ico.Folder, enabled = !act.busy)
        if (file == null) Field("또는 붙여넣기", text, { text = it; needPass = false; problem = null }, lines = 5, maxLines = 8, code = true, secret = true, placeholder = "-----BEGIN OPENSSH PRIVATE KEY-----")
        else TextButton({ file = null; needPass = false; problem = null }) { Text("파일 대신 붙여넣기") }
        if (needPass) {
            Field("키 암호", pass, { pass = it }, secret = true, mask = PasswordVisualTransformation(), help = "이 휴대폰에서 키를 푸는 데만 쓰며 서버로 보내지 않습니다.")
            Toggle("키 암호 저장", savePass, { savePass = it }, "끄면 앱을 새로 켤 때마다 묻습니다. 저장할 때는 키와 같이 암호화합니다.")
        }
        problem?.let { Notice(it, error = true) }
        ErrorNotice(act)
        BigButton("가져오기", { submit(file?.second ?: text.toByteArray(), file?.first) }, enabled = file != null || text.isNotBlank(), busy = act.busy)
    }
}

/** 공개키 등록 안내. 접속이 거부됐을 때도 이 화면으로 다시 온다. */
@Composable
fun RegisterKeyScreen(keyId: String, pick: Boolean) {
    val app = LocalApp.current; val nav = LocalNav.current; val context = ctx(); val act = rememberAction()
    val keys by app.keys.keys.collectAsStateWithLifecycle()
    val profiles by app.profiles.profiles.collectAsStateWithLifecycle()
    val key = keys.firstOrNull { it.id == keyId }
    if (key == null) { Page("공개키 등록") { Hint("삭제된 키입니다.") }; return }
    var comment by remember(keyId) { mutableStateOf(key.publicKeyLine.split(' ', limit = 3).getOrElse(2) { "" }) }
    val line = SshKeys.withComment(key.publicKeyLine, comment)
    val command = remember(line) { KeyRegistration.command(line) }
    LaunchedEffect(line) { if (line != key.publicKeyLine) { kotlinx.coroutines.delay(400); app.keys.rename(key.id, key.name, comment) } }

    var target by remember { mutableStateOf<Profile?>(null) }
    var progress by remember { mutableStateOf<String?>(null) }
    var verified by remember { mutableStateOf<Pair<Profile, KeyRegistration.Outcome>?>(null) }
    val others = profiles.filter { it.keyId != keyId && it.pin != null && it.setupDone }

    Page("공개키 등록") {
        KeySummary(key)
        Panel {
            Text("공개키", style = MaterialTheme.typography.titleSmall)
            SelectionContainer { Text(line, style = Mono) }
            Field("주석", comment, { comment = it })
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SoftButton("복사", { copyText(context, line) }, icon = Ico.Copy); SoftButton("공유", { shareText(context, line) }, icon = Ico.Share)
            }
        }
        Panel {
            Text("서버에서 실행할 명령", style = MaterialTheme.typography.titleSmall)
            Hint("접속할 계정으로 서버에 로그인해 한 번 실행하세요. 여러 번 실행해도 한 줄만 추가되고 기존 키는 그대로 둡니다.")
            SelectionContainer { CodeBox(command) }
            SoftButton("명령 복사", { copyText(context, command) }, icon = Ico.Copy)
        }
        if (others.isNotEmpty()) Panel {
            Text("이미 접속되는 서버에 바로 등록", style = MaterialTheme.typography.titleSmall)
            Hint("기존 키로 접속해 이 공개키를 추가하고, 새 키로 로그인되는지 확인합니다.")
            others.forEach { p -> SoftButton("${p.name} (${p.address})", { target = p }, Modifier.fillMaxWidth(), enabled = !act.busy) }
            if (act.busy) Row(verticalAlignment = Alignment.CenterVertically) { Spinner(); Spacer(Modifier.width(10.dp)); Hint(progress.orEmpty()) }
            ErrorNotice(act)
            verified?.let { (p, o) ->
                val view = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
                LaunchedEffect(p, o) { androidx.compose.runtime.withFrameNanos {}; view.bringIntoView() }
                Box(Modifier.bringIntoViewRequester(view)) {
                Notice((if (o == KeyRegistration.Outcome.ADDED) "등록했고 새 키로 로그인되는 것까지 확인했습니다." else "이미 등록되어 있고 이 키로 로그인됩니다.") + "\n'${p.name}' 연결도 이 키로 바꿀까요? 기존 공개키는 서버에 그대로 남습니다.") {
                    SoftButton("이 키로 전환", { app.saveProfile(p.copy(keyId = key.id)); verified = null })
                }
                }
            }
        }
        if (app.form.keyId == key.id || pick) {
            val ready = app.form.copy(keyId = key.id)
            BigButton("등록 완료, 접속 시험", { app.form = ready; if (ready.problem == null) saveAndConnect(app, nav, ready) else nav.backTo<Screen.EditConnection>() })
            if (ready.problem != null) Hint("서버 주소와 사용자를 입력하면 바로 접속해 봅니다.")
        } else BigButton("등록 완료, 접속 시험", { app.form = dev.tether.app.ProfileForm(keyId = key.id); nav.go(Screen.EditConnection) })
    }
    target?.let { p ->
        Confirm("이 서버에 공개키를 등록할까요?", "", "등록", {
            act.run {
                verified = null
                val o = app.registrar.registerAndVerify(p, key.copy(publicKeyLine = line)) { progress = it }
                verified = p to o
            }
        }, { target = null }) {
            Text("계정: ${p.address}"); Text("추가할 공개키:"); Text(key.fingerprint, style = Mono)
            Hint("~/.ssh/authorized_keys 끝에 한 줄을 추가합니다. 기존 줄은 지우거나 고치지 않습니다.")
        }
    }
}

/** 개인키가 보이는 동안 화면 캡처와 최근 앱 미리보기를 막는다. */
@Composable
private fun SecureWindow() {
    val window = (ctx() as? android.app.Activity)?.window ?: return
    DisposableEffect(window) {
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE) }
    }
}
