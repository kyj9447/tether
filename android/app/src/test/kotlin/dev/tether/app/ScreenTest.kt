package dev.tether.app

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.RoborazziTaskType
import com.github.takahirom.roborazzi.captureRoboImage
import dev.tether.app.data.AppDb
import dev.tether.app.ui.*
import dev.tether.design.*
import dev.tether.keys.KeyKind
import dev.tether.ssh.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 화면을 실제로 그려 build/screens 에 남기고, 주요 흐름을 눌러 본다. */
@OptIn(ExperimentalRoborazziApi::class)
abstract class ScreenBase {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    protected fun show(app: AppState, dark: Boolean, vararg stack: Screen): Navigator {
        val nav = Navigator(stack.toList())
        rule.setContent { TetherTheme(dark) { if (stack.isEmpty()) TetherRoot(app) else RootWith(app, nav) } }
        rule.waitForIdle()
        return nav
    }
    /** 고른 테마까지 그대로 쓰는 앱 전체. */
    protected fun whole(app: AppState, vararg stack: Screen): Navigator { val nav = Navigator(stack.toList()); rule.setContent { TetherTheme(app.theme.tokens(false)) { RootWith(app, nav) } }; rule.waitForIdle(); return nav }
    protected fun shot(name: String) {
        rule.waitForIdle()
        rule.onAllNodes(isRoot()).onLast().captureRoboImage("build/screens/$name.png", RoborazziOptions(taskType = RoborazziTaskType.Record))
    }
    /** 시계를 멈춘 채로 찍는다. */
    protected fun shot2(name: String) { rule.onAllNodes(isRoot()).onLast().captureRoboImage("build/screens/$name.png", RoborazziOptions(taskType = RoborazziTaskType.Record)) }
    protected fun fresh(c: SshConnector = HangingConnector()) = AppState(ctx, AppDb(ctx, null), XorBox(), c)
    protected fun wait(text: String) = rule.waitUntil(15_000) { rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h869dp-xxhdpi")
class ScreenTest : ScreenBase() {
    @Test fun `첫 화면은 SSH 연결이고 키는 키 관리에서만 만든다`() {
        val app = fresh(); val nav = show(app, true, Screen.Connections, Screen.EditConnection); wait("저장된 키 없음"); shot("01-first-dark")
        for (t in listOf("비밀번호", "새 키 만들기", "기존 키 가져오기")) rule.onAllNodesWithText(t, substring = true).assertCountEquals(0)
        rule.onNodeWithText("호스트").performTextInput("10.0.0.8"); rule.onNodeWithText("사용자").performTextInput("dev")
        rule.onNodeWithText("키 관리 열기").performScrollTo().performClick(); wait("기존 키 가져오기"); rule.onNodeWithText("새 키 만들기").performClick(); rule.waitForIdle(); shot("02-newkey-dark")
        rule.onAllNodesWithText("키 만들기").onLast().performScrollTo().performClick()
        wait("서버에서 실행할 명령"); shot("03-register-dark"); rule.onAllNodesWithText("PRIVATE", substring = true).assertCountEquals(0)
        rule.onNodeWithText("완료").performScrollTo().performClick(); wait("사용하는 연결 없음"); rule.onNodeWithContentDescription("뒤로").performClick(); wait("저장하고 접속")
        // 적던 주소는 그대로고 새 키가 골라져 있다
        assertEquals(app.keys.keys.value.single().id, app.form.keyId); assertNull(app.form.problem); assertEquals(Screen.EditConnection, nav.top)
        rule.onNodeWithText("저장하고 접속").performScrollTo().performClick(); wait("SSH 접속"); shot("04-setup-dark")
        assertEquals("dev@10.0.0.8", app.profiles.profiles.value.single().address)
    }
    @Test fun `처음 보는 호스트는 지문을 묻고 바뀐 키와 인증 실패를 구분한다`() {
        var step: SshException = SshException.HostKeyUnknown(PIN)
        val app = fresh { _, _, _ -> throw step }
        val k = runBlocking { app.keys.generate(KeyKind.ED25519, "k", "tether") }
        app.form = ProfileForm(null, "서버", "h", "22", "dev", k.id)
        show(app, false, Screen.EditConnection)
        rule.onNodeWithText("저장하고 접속").performScrollTo().performClick(); wait("처음 접속하는 서버"); shot("05-hostkey-light")
        step = SshException.AuthFailed("서버가 이 공개키를 받아들이지 않았습니다. dev 계정에 공개키가 등록되지 않았을 가능성이 큽니다.")
        rule.onNodeWithText("지문이 맞습니다").performClick(); wait("등록되지 않은 것 같습니다"); shot("06-authfail-light")
        assertEquals(PIN, app.profiles.profiles.value.single().pin)
        rule.onNodeWithText("키 관리에서 공개키 등록").assertIsDisplayed()
        step = SshException.HostKeyChanged(PIN, PIN.copy(keyBase64 = "BBBB", fingerprint = "SHA256:other"))
        rule.onNodeWithText("다시 시도").performClick(); wait("바뀌어 차단했습니다"); shot("07-changed-light")
        rule.onAllNodesWithText("다시 시도").assertCountEquals(0)
    }
    @Test fun `Cloudflare 를 고르면 포트가 사라지고 터널로 접속한다`() {
        val seen = ArrayList<SshTarget>(); val app = fresh { t, _, _ -> seen += t; throw SshException.Network("Cloudflare Tunnel 이 꺼져 있습니다", null) }
        val k = runBlocking { app.keys.generate(KeyKind.ED25519, "k", "tether") }
        app.form = ProfileForm(null, "", "ssh.example.com", "22", "dev", k.id); show(app, true, Screen.EditConnection)
        rule.onNodeWithText("포트").assertExists(); shot("27-cloudflare-off-dark")
        rule.onNodeWithText("Cloudflare Tunnel 로 접속").performScrollTo().performClick(); wait("Access 로그인")
        rule.onAllNodesWithText("포트").assertCountEquals(0); shot("28-cloudflare-on-dark")
        rule.onNodeWithText("저장하고 접속").performScrollTo().performClick(); wait("꺼져 있습니다")
        assertEquals(SshTarget("ssh.example.com", 443, "dev", true), seen.first())
    }
    @Test fun `설정 탭에서 테마를 고르고 커스텀 색은 저장된다`() {
        val app = fresh(); val nav = whole(app, Screen.Connections)
        rule.onNodeWithText("설정").performClick(); wait("커스텀"); assertEquals(listOf(Screen.Connections, Screen.AppSettings), nav.stack); shot("29-theme-light")
        rule.onNodeWithText("다크").performClick(); rule.waitForIdle(); assertEquals(ThemeMode.DARK, app.theme.mode); shot("30-theme-dark")
        rule.onNodeWithText("커스텀").performClick(); wait("메인 색상"); assertEquals("보던 바탕에서 시작한다", DarkTokens.bg, app.theme.tokens(false).bg)
        rule.onNodeWithContentDescription("색 #2E8B57").performScrollTo().performClick(); rule.waitForIdle(); assertEquals("2E8B57", hex(app.theme.mainColor)); shot("31-theme-custom-main")
        rule.onNodeWithText("서브 색상").performScrollTo().performClick(); rule.onNodeWithContentDescription("색 #F5F1E8").performScrollTo().performClick(); rule.waitForIdle()
        assertEquals("F5F1E8", hex(app.theme.tokens(true).bg)); assertFalse(app.theme.tokens(true).dark); shot("32-theme-custom-sub")
        rule.onNodeWithContentDescription("밝기").performScrollTo().performTouchInput { swipe(center, centerLeft, 200) }; rule.waitForIdle(); assertTrue("막대로 어두워진다", app.theme.tokens(true).dark)
        rule.onNode(hasSetTextAction()).performScrollTo().performTextReplacement("#12"); wait("여섯 자리로"); val before = app.theme
        rule.onNode(hasSetTextAction()).performTextReplacement("zz101820"); rule.waitForIdle(); assertEquals("101820", hex(app.theme.subColor)); assertNotEquals(before, app.theme)
        rule.waitUntil(5_000) { fresh().theme == app.theme }
        rule.onNodeWithText("키 관리").performClick(); wait("저장된 키 없음"); rule.onNodeWithText("설정").assertExists()
    }
    @Test fun `전환 방향은 깊이로 정하고 떠나는 화면은 눌리지 않는다`() {
        fun v(s: Screen, d: Int) = Place(null, s, d)
        assertEquals(Move.PUSH, moveOf(v(Screen.Connections, 1), v(Screen.Home, 2))); assertEquals(Move.POP, moveOf(v(Screen.Chat("t"), 3), v(Screen.Home, 2)))
        assertEquals(Move.FADE, moveOf(v(Screen.Connections, 1), v(Screen.Keys(), 2))); assertEquals(Move.FADE, moveOf(v(Screen.AppSettings, 2), v(Screen.Connections, 1)))
        assertEquals("연결 화면에서 연 키 관리는 들어가는 것이다", Move.PUSH, moveOf(v(Screen.EditConnection, 2), v(Screen.Keys(), 3)))
        val app = fresh(); val nav = show(app, true, Screen.Connections)
        rule.mainClock.autoAdvance = false
        fun step(ms: Long, go: () -> Unit) { rule.runOnUiThread { go(); androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications() }; rule.mainClock.advanceTimeBy(ms) }
        step(100) { nav.go(Screen.EditConnection) }
        rule.onNodeWithText("저장하고 접속").assertExists(); rule.onAllNodesWithText("SSH 연결").assertCountEquals(0)
        rule.onRoot().performTouchInput { down(topLeft + androidx.compose.ui.geometry.Offset(40f, 300f)); up() }
        shot2("33-push-middle-dark"); assertEquals(listOf(Screen.Connections, Screen.EditConnection), nav.stack)
        rule.mainClock.advanceTimeBy(1_000); rule.onRoot().captureRoboImage("build/screens/34-push-done-dark.png", RoborazziOptions(taskType = RoborazziTaskType.Record))
        // 전환이 끝나기 전에 거듭 오가도 멈추거나 겹치지 않는다
        repeat(3) { step(60) { nav.back() }; step(60) { nav.go(Screen.EditConnection) } }; step(60) { nav.back() }
        rule.mainClock.autoAdvance = true; rule.waitForIdle(); rule.onNodeWithText("SSH 연결").assertExists(); rule.onAllNodesWithText("저장하고 접속").assertCountEquals(0)
    }
    @Test fun `앱이 서버보다 낮으면 업데이트 링크를 보인다`() {
        val app = seeded(object : SshConnector { override suspend fun connect(target: SshTarget, credentials: SshCredentials, pinned: HostKey?): SshConnection = throw dev.tether.core.sync.AppOutdatedException("0.1.3", "0.2.0", "https://example.com/app") })
        show(app, false, Screen.Home); app.onForeground()
        wait("앱을 업데이트하세요"); rule.onNodeWithText("앱 업데이트").performClick()
        val i = org.robolectric.Shadows.shadowOf(rule.activity).nextStartedActivity
        assertEquals(android.content.Intent.ACTION_VIEW, i.action); assertTrue(i.dataString!!.startsWith("https://"))
        shot("17-app-outdated-light")
    }
    @Test fun `진행 중인 세션이 워크스페이스 안에서 위에 온다`() {
        show(seeded(), false, Screen.Home); wait("의존성 정리")
        fun y(t: String) = rule.onNodeWithText(t).getUnclippedBoundsInRoot().top
        assertTrue(y("회전하면 입력값이 사라지는 문제") < y("의존성 정리")); assertTrue(y("의존성 정리") < y("블로그"))
    }
    @Test fun `SSH 연결이 뿌리다`() {
        val app = seeded(); show(app, false); wait("회전하면")
        rule.onNodeWithContentDescription("SSH 연결 목록").performClick(); wait("SSH 연결 추가"); shot("09-connections-light")
        rule.onNodeWithText("작업용 서버").performClick(); wait("회전하면")
    }
    @Test fun `워크스페이스를 접고 거기에 새 세션을 만든다`() {
        val app = seeded(FakeServer()); show(app, false, Screen.Home); wait("의존성 정리")
        rule.onNodeWithText("메모 앱").performClick(); rule.waitForIdle(); rule.onAllNodesWithText("의존성 정리").assertCountEquals(0); rule.onNodeWithText("글 목록을 연도별로 묶기").assertIsDisplayed()
        rule.onNodeWithContentDescription("블로그에 새 세션").performClick(); wait("무엇을 할까요"); rule.onNodeWithContentDescription("선택됨").assertExists(); shot("15-newchat-light")
    }
    @Test fun `연결은 저장된 키 가운데 고르기만 한다`() {
        val app = seeded(); val other = runBlocking { app.keys.generate(KeyKind.ED25519, "회사 키", "tether") }; show(app, false, Screen.Connections)
        rule.onNodeWithText("SSH 연결 추가").performScrollTo().performClick(); wait("회사 키"); shot("08-new-connection-light")
        assertEquals(app.profiles.profiles.value.single().keyId, app.form.keyId); assertNull(app.form.id)
        for (t in listOf("새 키 만들기", "가져오기", "공유", "복사", "공개키 등록")) rule.onAllNodesWithText(t).assertCountEquals(0)
        rule.onNodeWithText("회사 키").performScrollTo().performClick(); assertEquals(other.id, app.form.keyId)
    }
    @Test fun `키 관리는 연결과 나란한 첫 화면이고 쓰는 키는 지우지 못한다`() {
        val app = seeded(); val nav = show(app, false, Screen.Connections)
        rule.onNodeWithText("키 관리").performClick(); wait("연결 1개에서 사용"); assertEquals(listOf(Screen.Connections, Screen.Keys()), nav.stack); shot("24-keys-light")
        rule.onNodeWithText("내 키").performClick(); wait("사용하는 연결"); rule.onNodeWithText("작업용 서버").assertExists(); shot("24-key-light")
        rule.onAllNodesWithText("PRIVATE", substring = true).assertCountEquals(0)
        rule.onNodeWithText("키 삭제").performScrollTo().performClick(); wait("작업용 서버 (dev@10.0.0.8)"); shot("25-key-inuse-light"); rule.onNodeWithText("확인").performClick()
        assertEquals(1, app.keys.keys.value.size)
    }
    @Test fun `연결 없이도 키를 만들고 이름을 바꾸고 지운다`() {
        val app = fresh(); val nav = show(app, true, Screen.Connections); wait("SSH 연결 추가"); shot("09-connections-empty-dark")
        rule.onNodeWithText("키 관리").performClick(); wait("저장된 키 없음"); rule.onNodeWithText("새 키 만들기").performClick()
        rule.onNodeWithText("키 이름").performTextInput("회사 노트북"); rule.onAllNodesWithText("키 만들기").onLast().performScrollTo().performClick(); wait("서버에서 실행할 명령")
        rule.runOnUiThread { nav.back() }; wait("회사 노트북"); shot("24-keys-dark")
        rule.onNodeWithText("회사 노트북").performClick(); wait("공개키"); shot("24-key-dark")
        // 입력칸이 있는 대화상자는 Robolectric 에서만 배치가 끝나지 않는다. 여는 것은 실제 휴대폰에서 확인한다.
        runBlocking { app.keys.rename(app.keys.keys.value.single().id, "집", "") }; wait("집")
        rule.onNodeWithText("키 삭제").performScrollTo().performClick(); rule.onNodeWithText("삭제").performClick(); rule.waitUntil(5_000) { app.keys.keys.value.isEmpty() }; wait("저장된 키 없음")
    }
    @Test fun `연결은 편집 화면에서 지우고 키는 남는다`() {
        val app = seeded(); show(app, false, Screen.Connections); rule.onNodeWithContentDescription("작업용 서버 편집").performClick(); wait("연결 편집"); shot("08-edit-connection-light")
        rule.onNodeWithContentDescription("연결 삭제").performClick(); wait("연결을 지울까요"); rule.onNodeWithText("삭제").performClick(); rule.waitUntil(15_000) { app.profiles.profiles.value.isEmpty() }; wait("SSH 연결 추가"); assertEquals(1, app.keys.keys.value.size)
    }
    @Test @Config(fontScale = 1.8f) fun `큰 글자`() { show(seeded(), false, Screen.Home); wait("회전하면"); shot("31-home-bigfont-light") }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h869dp-xxhdpi")
class SettingsScreenTest : ScreenBase() {
    @Test fun `설정은 연결 아래에 백엔드, 프로파일 순서다`() {
        val app = seeded(FakeServer()); show(app, false, Screen.Home, Screen.Settings); app.onForeground(); wait("업데이트 있음"); shot("20-settings-light")
        rule.onNodeWithText("llama.cpp").performScrollTo().performClick(); wait("프로파일 2개"); wait("등록되지 않은 파일"); shot("21-backend-light")
        rule.onNodeWithText("Qwen3.5 35B Q4_K_M").performScrollTo().performClick(); wait("acme/Qwen3.5-35B-GGUF"); shot("22-model-light")
        rule.onNodeWithText("빠른 답변").performScrollTo().performClick(); wait("허용 thinking"); shot("23-profile-light")
    }
    @Test fun `프로파일을 더하고 연산 장치와 허용 thinking 을 바꾼다`() {
        val app = seeded(); show(app, false, Screen.Settings, Screen.Model("llama")); wait("프로파일 추가")
        rule.onNodeWithText("프로파일 추가").performScrollTo().performClick(); wait("적용 후 사용 가능"); wait("적용 안 된 변경")
        fun added() = app.active.value!!.draft.state.value!!.document.let { dev.tether.core.model.ConfigDoc.profiles(it).last() }
        assertEquals("\"빠른 답변 2\"", added()["name"].toString())
        rule.onNodeWithText("CPU 만").performScrollTo().performClick(); rule.onAllNodesWithText("GPU").onLast().performClick(); assertTrue(added()["settings"].toString().contains("\"device\":\"gpu\""))
        rule.onNodeWithText("생각").performScrollTo().performClick(); assertEquals("""["off","on"]""", added()["thinking"].toString()); shot("24-profile-added-light")
        // 모델의 값은 그대로 두고 프로파일에만 쓴다
        assertEquals("""{"model_path":"/data/models/qwen.gguf"}""", dev.tether.core.model.ConfigDoc.model(app.active.value!!.draft.state.value!!.document, "llama")!!["settings"].toString())
        rule.onNodeWithText("32768").performScrollTo().performTextReplacement("10"); wait("512 이상이어야 합니다")
    }
    @Test fun `이미지 프로파일에는 대화 설정이 없다`() { show(seeded(), true, Screen.Settings, Screen.Profile("flux")); wait("생성 단계"); rule.onNodeWithText("이미지 생성, 이미지 수정").assertExists(); rule.onAllNodesWithText("기본 배율").assertCountEquals(0); rule.onAllNodesWithText("허용 thinking").assertCountEquals(0); rule.onAllNodesWithText("응답 시험").assertCountEquals(0); shot("25-media-profile-dark") }
    @Test fun `대화 프로파일에서 이미지와 영상 모델을 고른다`() {
        val app = seeded(); show(app, true, Screen.Settings, Screen.Profile("qwen")); wait("이미지·영상 모델")
        fun media() = dev.tether.core.model.ConfigDoc.profile(app.active.value!!.draft.state.value!!.document, "qwen")!!["media"].toString()
        rule.onNodeWithText("모델 없음: 영상 생성").performScrollTo(); shot("28-profile-media-dark")
        rule.onAllNodesWithText("자동 (FLUX.2 klein 4B)").onFirst().performScrollTo().performClick(); rule.onAllNodesWithText("FLUX.2 klein 4B").onLast().performClick()
        assertEquals("""{"image":"flux"}""", media())
        rule.onNodeWithText("자동 (FLUX.2 klein 4B)").performScrollTo().performClick(); rule.onNodeWithText("사용 안 함").performClick()
        assertEquals("""{"image":"flux","edit":"off"}""", media())
        app.active.value!!.draft.edit { dev.tether.core.model.ConfigDoc.removeProfile(it, "flux") }; assertEquals("""{"edit":"off"}""", media())
    }
    @Test fun `연결이 없어도 프로파일을 본다`() { show(seeded(), true, Screen.Settings, Screen.Profiles); wait("빠른 답변"); shot("27-profiles-offline-dark") }
    @Test fun `맞는 백엔드를 먼저, 못 쓰는 것은 이유를 보인다`() {
        val server = FakeServer(); val app = seeded(server); show(app, false, Screen.Home, Screen.AddBackend); app.onForeground(); wait("설치됨, 관리하기"); wait("workstation")
        rule.onAllNodesWithText("halogen").assertCountEquals(0); rule.onNodeWithText("이 서버에서 쓸 수 없는 백엔드 1개").performScrollTo().performClick(); wait("gfx1151"); shot("45-add-backend-light")
        rule.onNodeWithText("설치 (약 20 GB)").performScrollTo().performClick()
        rule.waitUntil(5_000) { server.calls.any { it.first == "engine.install" && it.second["id"].toString() == "\"snowllm\"" } }
    }
    @Test fun `사전 준비가 필요한 백엔드는 안내만 한다`() {
        val server = FakeServer(); val app = seeded(server); show(app, false, Screen.Home, Screen.AddBackend); app.onForeground(); wait("FastFlowLM")
        rule.onNodeWithText("고정할 권한이 없습니다", substring = true).performScrollTo().assertIsDisplayed(); rule.onNodeWithText("서버 사전 준비 보기").assertExists()
        rule.onAllNodesWithText("sudo", substring = true).assertCountEquals(0); shot("47-prepare-light")
    }
    @Test fun `모든 배포처에서 찾아 크기를 고르고 설치한다`() {
        val server = FakeServer(); val app = seeded(server); show(app, false, Screen.Home, Screen.Settings, Screen.Backend("llama_cpp"), Screen.FindModel("llama_cpp")); app.onForeground()
        wait("ModelScope, mirror"); wait("동의 필요"); shot("41-find-light")
        rule.onNodeWithText("모델 찾기").performTextInput("tiny"); rule.waitUntil(5_000) { server.calls.any { it.first == "model.search" && it.second["query"].toString() == "\"tiny\"" } }
        wait("ModelScope, mirror"); rule.onNodeWithText("ModelScope, mirror", substring = true).performScrollTo().performClick()
        wait("크기 고르기"); wait("큰 3개 제외"); rule.onAllNodesWithText("Q2_K").assertCountEquals(0); shot("42-files-light")
        rule.onNodeWithText("다른 크기 2개 보기").performScrollTo().performClick(); rule.onNodeWithText("BF16").performScrollTo().performClick(); wait("지금은 메모리 부족")
        rule.onNodeWithText("Q4_K_M").performScrollTo().performClick(); rule.onNodeWithText("설치 (", substring = true).performScrollTo().performClick()
        wait("Tiny-GGUF 내려받기"); shot("44-backend-job-light")
        assertEquals(json("""{"engine":"llama_cpp","source":"modelscope","id":"acme/Tiny-GGUF","variant":"q4"}"""), server.calls.last { it.first == "model.install" }.second)
    }
    @Test fun `이미지 모델의 계열과 부품을 고른다`() {
        val server = FakeServer().apply { media = true }; val app = seeded(server); show(app, false, Screen.Home, Screen.Settings, Screen.FindModel("sdcpp")); app.onForeground()
        wait("SDXL 계열"); rule.onNodeWithText("My-XL").performClick(); wait("함께 쓰는 파일"); shot("50-media-setup-light")
        rule.onNodeWithText("sdxl_vae.safetensors", substring = true).performScrollTo().performClick(); rule.onNodeWithText("모델에 든 것 쓰기").performClick(); wait("모델에 든 것")
        rule.onNodeWithText("my-xl").performScrollTo().performClick(); rule.onNodeWithText("설치 (", substring = true).performScrollTo().performClick()
        rule.waitUntil(5_000) { server.calls.any { it.first == "model.install" } }
        assertEquals(json("""{"engine":"sdcpp","source":"huggingface","id":"acme/My-XL","variant":"my-xl.safetensors","family":"sdxl","parts":{"vae":null}}"""), server.calls.last { it.first == "model.install" }.second)
    }
    @Test fun `LoRA 를 더하고 시험 실행한다`() {
        val server = FakeServer().apply { media = true }; val app = seeded(server); show(app, false, Screen.Home, Screen.Settings, Screen.Profile("flux")); app.onForeground()
        wait("성공, 8.2초"); wait("pixel-art-xl"); rule.onNodeWithText("시험 실행").performScrollTo().performClick()
        rule.waitUntil(5_000) { server.calls.any { it.first == "media.trial" && it.second["id"].toString() == "\"flux\"" } }; wait("차례를 기다리는 중")
        rule.onNodeWithText("pixel-art-xl").performScrollTo().performClick(); wait("강도 (-2 ~ 2)"); rule.onNodeWithText("0.8").performScrollTo().performTextReplacement("0.5"); shot("51-lora-light")
        assertEquals("""[{"id":"lora_1","strength":0.5}]""", dev.tether.core.model.ConfigDoc.profile(app.active.value!!.draft.state.value!!.document, "flux")!!.let { (it["settings"] as kotlinx.serialization.json.JsonObject)["loras"] }.toString())
    }
    @Test fun `상태 모니터`() {
        val server = FakeServer(); val app = seeded(server); show(app, false, Screen.Home, Screen.Monitor); app.onForeground(); wait("Tether 합계")
        rule.mainClock.autoAdvance = true
        repeat(25) { rule.mainClock.advanceTimeBy(2_000); rule.waitUntil(5_000) { synchronized(server.calls) { server.calls.count { c -> c.first == "system.monitor" } } > it } }
        shot("50-monitor-light"); rule.onNodeWithText("실행 중인 모델").performScrollTo(); rule.onNodeWithText("작업 1개").assertExists(); shot("51-monitor-bottom-light")
    }
    @Test fun `상태 모니터 어두운 테마`() { val app = seeded(FakeServer()); show(app, true, Screen.Home, Screen.Monitor); app.onForeground(); wait("Tether 합계"); shot("52-monitor-dark") }
    @Test fun `서버 정보`() { val app = seeded(FakeServer()); show(app, false, Screen.Home, Screen.ServerStatus); app.onForeground(); wait("전용 할당(UMA)"); shot("53-host-light") }
    @Test fun `설정 어두운 테마`() { val app = seeded(FakeServer()); show(app, true, Screen.Home, Screen.Settings); app.onForeground(); wait("업데이트 있음"); shot("20-settings-dark") }
    @Test fun `프로젝트 편집`() { show(seeded(), false, Screen.Home, Screen.EditProject("pr")); wait("승인 방식"); rule.onNodeWithText("매번 물어보기").assertExists(); shot("26-project-light") }
    @Test fun `새 워크스페이스는 모두 자동 승인이 기본이고 위험을 알린다`() {
        show(seeded(), false, Screen.Home, Screen.EditProject(null)); wait("승인 방식")
        rule.onNodeWithText("모두 자동 승인").assertExists(); rule.onNodeWithText("쓰기는 워크스페이스 안만", substring = true).assertExists(); shot("26-project-new-light")
        rule.onNodeWithText("사용자 서비스 접근").performScrollTo().assertIsOff().performClick().assertIsOn()
        rule.onNodeWithText("켜면 워크스페이스 밖 쓰기를 막지 못함", substring = true).assertExists()
        rule.onNodeWithText("쓰기는 워크스페이스 안만", substring = true).assertDoesNotExist(); shot("26-project-services-light")
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h869dp-xxhdpi")
class ChatScreenTest : ScreenBase() {
    @Test fun `세션 목록`() { show(seeded(), false, Screen.Home); wait("회전하면"); shot("10-home-light") }
    @Test fun `세션 목록 어두운 테마`() { show(seeded(), true, Screen.Home); wait("회전하면"); shot("11-home-dark") }
    @Test fun `대화`() { show(seeded(), false, Screen.Home, Screen.Chat("t1")); wait("승인 필요"); rule.onNodeWithText("이번 작업에서 같은 도구는 계속 승인").assertIsDisplayed(); shot("12-chat-light") }
    @Test fun `대화 어두운 테마와 카드 펼치기`() {
        show(seeded(), true, Screen.Home, Screen.Chat("t1")); wait("승인 필요"); shot("13-chat-dark")
        rule.onNode(hasScrollAction() and hasAnyDescendant(hasText("명령 실행"))).performTouchInput { swipeDown() }; rule.waitForIdle(); rule.onNodeWithText("파일 고치기").performClick(); shot("14-chat-diff-dark")
    }
    @Test fun `프로파일과 thinking 고르기`() {
        val app = seeded(); show(app, false, Screen.Home, Screen.NewChat("pr")); wait("Qwen 코딩"); rule.onNodeWithText("Qwen 코딩").performClick(); wait("프로파일 관리"); shot("16-profiles-light")
        rule.onAllNodesWithText("FLUX", substring = true).assertCountEquals(0)
        rule.onNodeWithText("생각 안 함").performClick(); assertEquals("qwen" to "off", app.active.value!!.choice["new"])
        rule.onNodeWithText("빠른 답변").performClick(); assertEquals("quick" to "off", app.active.value!!.choice["new"])
    }
    @Test fun `작업 중에 보낸 글은 대기열에 보이고 Steer 로 끼워 넣는다`() {
        val server = FakeServer().apply { lastSeq = 12 }; val app = seeded(server)
        runBlocking { app.active.value!!.session.open("t1").let { s -> s.view.first { it.loaded }
            s.onEvent(ev(10, "queue.added", """{"client_id":"q1","text":"끝나면 README 도 고쳐 줘"}""")); s.onEvent(ev(11, "queue.added", """{"client_id":"q2","text":"테스트 이름은 영어로"}""")); s.onEvent(ev(12, "queue.steered", """{"client_id":"q2"}""")) } }
        show(app, false, Screen.Home, Screen.Chat("t1")); app.onForeground(); wait("대기열 2개"); wait("곧 전달"); rule.waitUntil(10_000) { app.active.value!!.session.api != null }
        rule.onNodeWithContentDescription("중단").assertIsEnabled(); rule.onAllNodesWithContentDescription("대기열에 넣기").assertCountEquals(0); shot("48-queue-light")
        rule.onNodeWithText("Steer").performClick(); rule.waitUntil(5_000) { server.calls.any { it.first == "queue.steer" && it.second["client_id"].toString() == "\"q1\"" } }
        rule.waitForIdle(); rule.onAllNodesWithContentDescription("대기열에서 꺼내 고치기").onFirst().performClick(); wait("끝나면 README 도 고쳐 줘"); rule.waitUntil(5_000) { server.calls.any { it.first == "queue.remove" } }
    }
    @Test fun `모델 차례를 기다리면 이유가 보인다`() {
        val app = seeded(FakeServer().apply { lastSeq = 11 })
        val s = runBlocking { app.active.value!!.session.open("t1").also { s -> s.view.first { it.loaded }; s.onEvent(ev(10, "approval.resolved", """{"approval_id":"ap","decision":"deny"}""")) } }
        runBlocking { s.onEvent(ev(11, "turn.waiting", """{"reason":"slot"}""")); s.view.first { it.waitingFor == "slot" } }
        runBlocking { s.onEvent(ev(12, "turn.waiting", """{"reason":null}""")); s.view.first { it.lastSeq == 12L && it.waitingFor == null } }
    }
    @Test fun `단추는 하나고 글이 있으면 언제나 보낼 수 있다`() {
        val app = seeded(); show(app, false, Screen.Home, Screen.Chat("t1")); wait("승인 필요")
        fun icon(n: String) = rule.onAllNodesWithContentDescription(n, useUnmergedTree = true)
        icon("중단").assertCountEquals(1); icon("대기열에 넣기").assertCountEquals(0)
        rule.onNode(hasSetTextAction()).performTextInput("다음 일"); icon("중단").assertCountEquals(0); rule.onNodeWithContentDescription("대기열에 넣기").assertIsEnabled(); shot("49-typed-light")
        rule.onNode(hasSetTextAction()).performTextClearance(); icon("중단").assertCountEquals(1)
    }
    @Test fun `쉬고 있을 때 빈 입력칸의 보내기는 꺼져 있다`() {
        val app = seeded(); show(app, false, Screen.Home, Screen.NewChat("pr")); wait("Qwen 코딩")
        rule.onNodeWithContentDescription("보내기").assertIsNotEnabled(); rule.onNode(hasSetTextAction()).performTextInput("안녕"); rule.onNodeWithContentDescription("보내기").assertIsEnabled()
    }
    @Test fun `서브에이전트의 승인과 만든 영상`() {
        val app = seeded(); runBlocking { app.active.value!!.session.store.append("t2", listOf(
            ev(1, "turn.started", """{"text":"표지 영상을 만들고 글을 정리해 줘","client_id":"z"}""", "t2"),
            ev(2, "tool.started", """{"item_id":"v","name":"generate_video","arguments":{"prompt":"호수 위의 안개"},"summary":"영상 만들기: 호수 위의 안개"}""", "t2"),
            ev(3, "tool.completed", """{"item_id":"v","ok":true,"output":"Saved generated/video.webm","files":[{"path":"/home/dev/blog/generated/video.webm","kind":"video"}]}""", "t2"),
            ev(4, "tool.started", """{"item_id":"s","name":"subagent","arguments":{"task":"연도별로 글을 묶어"},"summary":"서브에이전트: 연도별로 글을 묶어"}""", "t2"),
            ev(5, "subagent.started", """{"item_id":"s","thread_id":"c1","profile_id":"quick","profile":"빠른 답변","thinking":"off"}""", "t2"),
            ev(6, "approval.requested", """{"approval_id":"q","item_id":"s","subagent":"c1","name":"shell","summary":"ls posts","arguments":{"command":"ls posts"},"diff":null}""", "t2"))) }
        val nav = show(app, false, Screen.Home, Screen.Chat("t2")); wait("서브에이전트의 요청: 명령 실행"); wait("$ ls posts"); wait("video.webm"); shot("18-subagent-light")
        rule.onNodeWithText("작업 과정 보기").performScrollTo().performClick(); wait("서브에이전트 기록"); assertEquals(Screen.Subagent("c1", "빠른 답변", "pr2"), nav.top)
        rule.onAllNodesWithContentDescription("보내기").assertCountEquals(0)
    }
    @Test @Config(qualifiers = "w869dp-h411dp-land-xxhdpi") fun `가로 화면`() { show(seeded(), false, Screen.Home, Screen.Chat("t1")); wait("승인 필요"); shot("30-chat-land-light") }
}
