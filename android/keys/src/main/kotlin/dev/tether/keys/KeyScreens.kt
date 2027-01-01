package dev.tether.keys

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tether.design.*
import dev.tether.ssh.HostKey
import dev.tether.ssh.SshTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/*
 * 키 관리. 키를 만들고, 가져오고, 지우고, 공개키를 꺼내는 일은 이 기능 안에서만 한다.
 * 밖에서는 KeyManager.keys 로 목록을 읽어 고르는 것만 한다.
 */

/** 키 관리 안의 화면. */
@Serializable
sealed interface KeysRoute {
    @Serializable data object List : KeysRoute
    @Serializable data class Key(val id: String) : KeysRoute
    @Serializable data object New : KeysRoute
    @Serializable data object Import : KeysRoute
    @Serializable data class Register(val id: String) : KeysRoute
}

/** 키를 쓰는 연결. [pin] 이 있으면 이미 접속되는 서버라서 새 공개키를 대신 등록할 수 있다. */
data class KeyUse(val id: String, val name: String, val address: String, val keyId: String, val target: SshTarget, val pin: HostKey?)

/** 키 관리가 앱에서 받는 것 전부. */
@Stable
class KeysHost(
    val keys: KeyManager, val registrar: RemoteKeyRegistrar, val uses: List<KeyUse>,
    val go: (KeysRoute) -> Unit, val replace: (KeysRoute) -> Unit, val back: () -> Unit,
    /** 첫 화면에서 돌아갈 곳이 있으면 뒤로 단추를, 없으면 [tabs] 를 보인다. */
    val backFromList: Boolean, val tabs: @Composable () -> Unit,
)

@Composable
fun KeysSection(route: KeysRoute, host: KeysHost) = when (route) {
    KeysRoute.List -> KeyList(host)
    is KeysRoute.Key -> KeyDetail(route.id, host)
    KeysRoute.New -> NewKey(host)
    KeysRoute.Import -> ImportKey(host)
    is KeysRoute.Register -> RegisterKey(route.id, host)
}

fun algorithmLabel(a: String) = when { a == "ssh-ed25519" -> "Ed25519"; a == "ssh-rsa" -> "RSA"; a.startsWith("ecdsa-sha2-nistp") -> "ECDSA P-" + a.removePrefix("ecdsa-sha2-nistp"); else -> a }
/** 종류와 출처 한 줄. */
fun keyLine(k: KeyInfo) = algorithmLabel(k.algorithm) + (if (k.generated) ", 이 휴대폰에서 생성" else ", 가져온 키") + if (k.encrypted) ", 암호 있음" else ""

@Composable
private fun KeyList(h: KeysHost) {
    val keys by h.keys.keys.collectAsStateWithLifecycle()
    PageFrame("키 관리", if (h.backFromList) h.back else null, bottom = { if (!h.backFromList) h.tabs() }) {
        if (keys.isEmpty()) Hint("저장된 키가 없습니다. 새로 만들거나 이미 서버에 등록된 키를 가져오세요.")
        ListPanel {
            keys.forEach { k ->
                val n = h.uses.count { it.keyId == k.id }
                Row2(k.name, keyLine(k) + "\n" + if (n == 0) "사용하는 연결 없음" else "연결 ${n}개에서 사용") { h.go(KeysRoute.Key(k.id)) }
                Line()
            }
            Row2("새 키 만들기", icon = Ico.Add) { h.go(KeysRoute.New) }; Line()
            Row2("기존 키 가져오기", icon = Ico.Download) { h.go(KeysRoute.Import) }
        }
        Hint("개인키는 Android Keystore 로 암호화해 이 휴대폰에만 저장하며, 꺼내 보거나 내보낼 수 없습니다.")
    }
}

/** 키 하나: 공개키, 쓰는 연결, 이름, 삭제. */
@Composable
private fun KeyDetail(id: String, h: KeysHost) {
    val context = ctx(); val act = rememberAction()
    val keys by h.keys.keys.collectAsStateWithLifecycle()
    var rename by remember { mutableStateOf(false) }; var remove by remember { mutableStateOf(false) }
    val k = keys.firstOrNull { it.id == id } ?: run { PageFrame("키", h.back) { Hint("삭제된 키입니다.") }; return }
    val users = h.uses.filter { it.keyId == id }
    PageFrame(k.name, h.back) {
        ErrorNotice(act)
        Column(verticalArrangement = Arrangement.spacedBy(Tok.space.md)) {
            Pair2("종류", algorithmLabel(k.algorithm)); Pair2("출처", if (k.generated) "이 휴대폰에서 생성" else "가져온 키"); Pair2("추가한 날", dateTime(k.createdAt))
            if (k.encrypted) Pair2("키 암호", if (k.passphraseSaved) "저장됨" else "앱을 켤 때마다 입력")
            Pair2("지문", ""); SelectionContainer { Text(k.fingerprint, style = Tok.text.code) }
        }
        Label("공개키")
        SelectionContainer { CodeBox(k.publicKeyLine) }
        Row(horizontalArrangement = Arrangement.spacedBy(Tok.space.md)) {
            SoftButton("복사", { copyText(context, k.publicKeyLine) }, icon = Ico.Copy); SoftButton("공유", { shareText(context, k.publicKeyLine) }, icon = Ico.Share)
        }
        Label("사용하는 연결")
        if (users.isEmpty()) Hint("없습니다.") else ListPanel { users.forEachIndexed { i, p -> if (i > 0) Line(); Row2(p.name, p.address.takeIf { it != p.name }) } }
        Label("관리")
        ListPanel {
            Row2("서버에 등록", "등록 명령을 보거나, 이미 접속되는 서버에 바로 등록합니다") { h.go(KeysRoute.Register(id)) }; Line()
            Row2("이름 바꾸기") { rename = true }; Line()
            Row2("키 삭제") { remove = true }
        }
    }
    if (rename) {
        var name by remember { mutableStateOf(k.name) }
        Confirm("키 이름 바꾸기", "", "저장", { act.run { h.keys.rename(id, name, k.comment) } }, { rename = false }) { Field("이름", name, { name = it }) }
    }
    if (remove) {
        if (users.isNotEmpty()) Confirm("사용 중인 키입니다", "다음 연결이 이 키로 접속합니다.\n\n${users.joinToString("\n") { "• ${it.name} (${it.address})" }}\n\n먼저 연결 편집에서 다른 키를 고르거나 연결을 지우세요.", "확인", {}, { remove = false }, cancel = null)
        else Confirm("'${k.name}' 키를 지울까요?", "지운 개인키는 되살릴 수 없습니다. 서버에 등록된 공개키는 그대로 남습니다.", "삭제", { act.run { h.keys.delete(id); h.back() } }, { remove = false }, danger = true)
    }
}

@Composable
private fun NewKey(h: KeysHost) {
    val act = rememberAction()
    var kind by remember { mutableStateOf(KeyKind.ED25519) }
    var name by remember { mutableStateOf("") }
    var comment by remember { mutableStateOf(SshKeys.DEFAULT_COMMENT) }
    PageFrame("새 키 만들기", h.back) {
        Label("종류")
        ListPanel {
            KeyKind.entries.forEachIndexed { i, k ->
                if (i > 0) Line()
                Row(Modifier.fillMaxWidth().clickable(enabled = !act.busy) { kind = k }.padding(horizontal = Tok.space.xl, vertical = Tok.space.lg), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Text(k.label, style = Tok.text.body); Hint(k.detail) }; Mark(kind == k)
                }
            }
        }
        Field("키 이름", name, { name = it }, placeholder = "내 키", help = "이 휴대폰에서만 보입니다.")
        Field("공개키 주석", comment, { comment = it }, help = "서버의 authorized_keys 에 남는 메모입니다. 나중에 바꿀 수 있습니다.")
        ErrorNotice(act)
        BigButton(if (act.busy) "만드는 중…" else "키 만들기", { act.run {
            val k = h.keys.generate(kind, name, comment)
            h.replace(KeysRoute.Register(k.id))
        } }, busy = act.busy)
        Hint("키는 이 휴대폰에서 만들어지고 개인키는 밖으로 나가지 않습니다.")
    }
}

@Composable
private fun ImportKey(h: KeysHost) {
    SecureWindow()
    val act = rememberAction(); val context = ctx()
    // 붙여 넣은 개인키는 저장 상태에 남기지 않는다.
    var text by remember { mutableStateOf("") }
    var file by remember { mutableStateOf<Pair<String, ByteArray>?>(null) }
    var needPass by remember { mutableStateOf(false) }
    var pass by remember { mutableStateOf("") }
    var savePass by remember { mutableStateOf(true) }
    var name by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }

    fun submit(raw: ByteArray, label: String?) = act.run {
        problem = null
        when (val r = withContext(Dispatchers.Default) { SshKeys.import(raw, pass.ifEmpty { null }) }) {
            is KeyImportResult.Error -> problem = r.message
            is KeyImportResult.NeedPassphrase -> { needPass = true; if (r.wrong) problem = "키 암호가 맞지 않습니다." }
            is KeyImportResult.Ok -> {
                val k = h.keys.add(r.key, name.ifBlank { label ?: "가져온 키" }, pass.ifEmpty { null }, savePass)
                text = ""; pass = ""; file = null
                h.replace(KeysRoute.Key(k.id))
            }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) act.run {
            val (n, b) = withContext(Dispatchers.IO) {
                val s = context.contentResolver.openInputStream(uri) ?: throw IllegalStateException("파일을 열지 못했습니다.")
                displayName(context, uri) to s.use { i -> val buf = ByteArray(65537); var n = 0; while (n < buf.size) { val r = i.read(buf, n, buf.size - n); if (r < 0) break; n += r }; buf.copyOf(n) }
            }
            file = n to b; needPass = false; pass = ""; problem = null
        }
    }
    LaunchedEffect(file) { file?.let { submit(it.second, it.first) } }

    PageFrame("기존 키 가져오기", h.back) {
        Text("서버에 이미 등록해 둔 개인키를 가져옵니다. OpenSSH 형식의 Ed25519, ECDSA, RSA 키를 지원합니다.", style = Tok.text.note, color = Tok.color.sub)
        Field("키 이름 (선택)", name, { name = it }, placeholder = "가져온 키")
        SoftButton(file?.first ?: "파일에서 고르기", { picker.launch(arrayOf("*/*")) }, Modifier.fillMaxWidth(), Ico.Folder, enabled = !act.busy)
        if (file == null) Field("또는 붙여넣기", text, { text = it; needPass = false; problem = null }, lines = 5, maxLines = 8, code = true, secret = true, placeholder = "-----BEGIN OPENSSH PRIVATE KEY-----")
        else TextBtn({ file = null; needPass = false; problem = null }) { Text("파일 대신 붙여넣기") }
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
private fun RegisterKey(keyId: String, h: KeysHost) {
    val context = ctx(); val act = rememberAction()
    val keys by h.keys.keys.collectAsStateWithLifecycle()
    val key = keys.firstOrNull { it.id == keyId }
    if (key == null) { PageFrame("공개키 등록", h.back) { Hint("삭제된 키입니다.") }; return }
    var comment by remember(keyId) { mutableStateOf(key.comment) }
    val line = SshKeys.withComment(key.publicKeyLine, comment)
    val command = remember(line) { KeyRegistration.command(line) }
    LaunchedEffect(line) { if (line != key.publicKeyLine) { kotlinx.coroutines.delay(400); h.keys.rename(key.id, key.name, comment) } }

    var target by remember { mutableStateOf<KeyUse?>(null) }
    var progress by remember { mutableStateOf<String?>(null) }
    var verified by remember { mutableStateOf<Pair<KeyUse, KeyRegistration.Outcome>?>(null) }
    val others = h.uses.filter { it.keyId != keyId && it.pin != null }

    PageFrame("공개키 등록", h.back) {
        Column { Text(key.name, style = Tok.text.heading); Hint(keyLine(key)); Text(key.fingerprint, style = Tok.text.code) }
        Panel {
            Text("공개키", style = Tok.text.subhead)
            SelectionContainer { CodeBox(line) }
            Field("주석", comment, { comment = it })
            Row(horizontalArrangement = Arrangement.spacedBy(Tok.space.md)) {
                SoftButton("복사", { copyText(context, line) }, icon = Ico.Copy); SoftButton("공유", { shareText(context, line) }, icon = Ico.Share)
            }
        }
        Panel {
            Text("서버에서 실행할 명령", style = Tok.text.subhead)
            Hint("접속할 계정으로 서버에 로그인해 한 번 실행하세요. 여러 번 실행해도 한 줄만 추가되고 기존 키는 그대로 둡니다.")
            SelectionContainer { CodeBox(command) }
            SoftButton("명령 복사", { copyText(context, command) }, icon = Ico.Copy)
        }
        if (others.isNotEmpty()) Panel {
            Text("이미 접속되는 서버에 바로 등록", style = Tok.text.subhead)
            Hint("기존 키로 접속해 이 공개키를 추가하고, 새 키로 로그인되는지 확인합니다.")
            others.forEach { p -> SoftButton("${p.name} (${p.address})", { target = p }, Modifier.fillMaxWidth(), enabled = !act.busy) }
            if (act.busy) Row(verticalAlignment = Alignment.CenterVertically) { Spinner(); Spacer(Modifier.width(Tok.space.md)); Hint(progress.orEmpty()) }
            ErrorNotice(act)
            verified?.let { (p, o) ->
                val view = remember { BringIntoViewRequester() }
                LaunchedEffect(p, o) { withFrameNanos {}; view.bringIntoView() }
                Box(Modifier.bringIntoViewRequester(view)) {
                Notice((if (o == KeyRegistration.Outcome.ADDED) "등록했고 새 키로 로그인되는 것까지 확인했습니다." else "이미 등록되어 있고 이 키로 로그인됩니다.") + "\n'${p.name}' 연결을 이 키로 바꾸려면 연결 편집에서 고르세요. 기존 공개키는 서버에 그대로 남습니다.")
                }
            }
        }
        BigButton("완료", h.back)
    }
    target?.let { p ->
        Confirm("이 서버에 공개키를 등록할까요?", "", "등록", {
            act.run {
                verified = null
                val o = h.registrar.registerAndVerify(p.target, p.pin!!, p.keyId, key.copy(publicKeyLine = line)) { progress = it }
                verified = p to o
            }
        }, { target = null }) {
            Text("계정: ${p.address}"); Text("추가할 공개키:"); Text(key.fingerprint, style = Tok.text.code)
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

private fun displayName(context: Context, uri: Uri): String = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
}.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/').orEmpty()
