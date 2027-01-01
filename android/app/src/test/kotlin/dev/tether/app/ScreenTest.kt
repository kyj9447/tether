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
import dev.tether.core.keys.KeyKind
import dev.tether.core.ssh.*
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
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h869dp-xxhdpi")
class ScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun show(app: AppState, dark: Boolean, vararg stack: Screen): Navigator {
        val nav = Navigator(stack.toList())
        rule.setContent { TetherTheme(dark) { if (stack.isEmpty()) TetherRoot(app) else RootWith(app, nav) } }
        rule.waitForIdle()
        return nav
    }
    private fun shot(name: String) {
        rule.waitForIdle()
        rule.onAllNodes(isRoot()).onLast().captureRoboImage("build/screens/$name.png", RoborazziOptions(taskType = RoborazziTaskType.Record))
    }
    private fun fresh(c: SshConnector = HangingConnector()) = AppState(ctx, AppDb(ctx, null), XorBox(), c)
    private fun wait(text: String) = rule.waitUntil(15_000) { rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }

    @Test fun `첫 화면은 SSH 연결이고 키 두 방식이 나란히 있다`() {
        show(fresh(), false)
        val a = rule.onNodeWithText("새 키 만들기").assertIsDisplayed().getUnclippedBoundsInRoot(); val b = rule.onNodeWithText("기존 키 가져오기").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals(a.top, b.top)
        rule.onAllNodesWithText("비밀번호", substring = true).assertCountEquals(0)
        shot("01-first-light")
    }
    @Test fun `키를 만들고 등록 안내까지 간다`() {
        val app = fresh(); show(app, true)
        rule.onNodeWithText("호스트").performTextInput("10.0.0.8"); rule.onNodeWithText("사용자").performTextInput("dev")
        rule.onNodeWithText("새 키 만들기").performClick(); rule.waitForIdle(); shot("02-newkey-dark")
        rule.onAllNodesWithText("키 만들기").onLast().performScrollTo().performClick()
        wait("서버에서 실행할 명령"); shot("03-register-dark")
        assertNotNull(app.form.keyId); assertNull(app.form.problem)
        rule.onAllNodesWithText("PRIVATE", substring = true).assertCountEquals(0)
        rule.onNodeWithText("등록 완료, 접속 시험").performScrollTo().performClick(); wait("SSH 접속"); shot("04-setup-dark")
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
        rule.onNodeWithText("공개키 등록하기").assertIsDisplayed()
        step = SshException.HostKeyChanged(PIN, PIN.copy(keyBase64 = "BBBB", fingerprint = "SHA256:other"))
        rule.onNodeWithText("다시 시도").performClick(); wait("바뀌어 차단했습니다"); shot("07-changed-light")
        rule.onAllNodesWithText("다시 시도").assertCountEquals(0)
    }
    @Test fun `세션 목록`() { show(seeded(), false, Screen.Home); wait("회전하면"); shot("10-home-light") }
    @Test fun `세션 목록 어두운 테마`() { show(seeded(), true, Screen.Home); wait("회전하면"); shot("11-home-dark") }
    @Test fun `대화`() { show(seeded(), false, Screen.Home, Screen.Chat("t1")); wait("승인 필요"); rule.onNodeWithText("이번 작업에서 같은 도구는 계속 승인").assertIsDisplayed(); shot("12-chat-light") }
    @Test fun `대화 어두운 테마와 카드 펼치기`() {
        show(seeded(), true, Screen.Home, Screen.Chat("t1")); wait("승인 필요"); shot("13-chat-dark")
        rule.onNode(hasScrollAction() and hasAnyDescendant(hasText("명령 실행"))).performScrollToNode(hasText("파일 고치기")); rule.onNodeWithText("파일 고치기").performClick(); shot("14-chat-diff-dark")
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
    @Test fun `프로파일과 thinking 고르기`() {
        val app = seeded(); show(app, false, Screen.Home, Screen.NewChat("pr")); wait("Qwen 코딩"); rule.onNodeWithText("Qwen 코딩").performClick(); wait("프로파일 관리"); shot("16-profiles-light")
        rule.onAllNodesWithText("FLUX", substring = true).assertCountEquals(0)
        rule.onNodeWithText("생각 안 함").performClick(); assertEquals("qwen" to "off", app.active.value!!.choice["new"])
        rule.onNodeWithText("빠른 답변").performClick(); assertEquals("quick" to "off", app.active.value!!.choice["new"])
    }
    @Test fun `설정은 연결 아래에 백엔드, 프로파일 순서다`() {
        val app = seeded(FakeServer()); show(app, false, Screen.Home, Screen.Settings); app.onForeground(); wait("업데이트 있음"); shot("20-settings-light")
        rule.onNodeWithText("llama.cpp").performScrollTo().performClick(); wait("프로파일 2개"); wait("등록되지 않은 파일"); shot("21-backend-light")
        rule.onNodeWithText("Qwen3.5 35B Q4_K_M").performScrollTo().performClick(); wait("acme/Qwen3.5-35B-GGUF"); shot("22-model-light")
        rule.onNodeWithText("빠른 답변").performScrollTo().performClick(); wait("허용 thinking"); shot("23-profile-light")
    }
    @Test fun `프로파일을 더하고 연산 장치와 허용 thinking 을 바꾼다`() {
        val app = seeded(); show(app, false, Screen.Settings, Screen.Model("llama")); wait("프로파일 추가")
        rule.onNodeWithText("프로파일 추가").performScrollTo().performClick(); wait("적용하면 켜고"); wait("아직 적용하지 않은")
        fun added() = app.active.value!!.draft.state.value!!.document.let { dev.tether.core.model.ConfigDoc.profiles(it).last() }
        assertEquals("\"빠른 답변 2\"", added()["name"].toString())
        rule.onNodeWithText("CPU 만").performScrollTo().performClick(); rule.onAllNodesWithText("GPU").onLast().performClick(); assertTrue(added()["settings"].toString().contains("\"device\":\"gpu\""))
        rule.onNodeWithText("생각").performScrollTo().performClick(); assertEquals("""["off","on"]""", added()["thinking"].toString()); shot("24-profile-added-light")
        // 모델의 값은 그대로 두고 프로파일에만 쓴다
        assertEquals("""{"model_path":"/data/models/qwen.gguf"}""", dev.tether.core.model.ConfigDoc.model(app.active.value!!.draft.state.value!!.document, "llama")!!["settings"].toString())
        rule.onNodeWithText("32768").performScrollTo().performTextReplacement("10"); wait("512 이상이어야 합니다")
    }
    @Test fun `이미지 프로파일에는 대화 설정이 없다`() { show(seeded(), true, Screen.Settings, Screen.Profile("flux")); wait("생성 단계"); rule.onAllNodesWithText("허용 thinking").assertCountEquals(0); rule.onAllNodesWithText("응답 시험").assertCountEquals(0); shot("25-media-profile-dark") }
    @Test fun `연결이 없어도 프로파일을 본다`() { show(seeded(), true, Screen.Settings, Screen.Profiles); wait("빠른 답변"); shot("27-profiles-offline-dark") }
    @Test fun `맞는 백엔드를 먼저, 못 쓰는 것은 이유를 보인다`() {
        val server = FakeServer(); val app = seeded(server); show(app, false, Screen.Home, Screen.AddBackend); app.onForeground(); wait("설치됨, 관리하기"); wait("workstation")
        rule.onAllNodesWithText("halogen").assertCountEquals(0); rule.onNodeWithText("이 서버에서 쓸 수 없는 백엔드 1개").performScrollTo().performClick(); wait("gfx1151"); shot("45-add-backend-light")
        rule.onNodeWithText("설치 (약 20 GB)").performScrollTo().performClick()
        rule.waitUntil(5_000) { server.calls.any { it.first == "engine.install" && it.second["id"].toString() == "\"snowllm\"" } }
    }
    @Test fun `권한이 필요한 백엔드는 sudo 암호를 받아 처리하고 이어서 설치한다`() {
        val server = FakeServer(); val app = seeded(server); val p = app.profiles.profiles.value.single()
        app.profiles.save(p.copy(id = "p2", name = "관리자", user = "boss")); app.profiles.save(p.copy(id = "p3", name = "다른 서버", user = "x", host = "10.0.0.9"))
        show(app, false, Screen.Home, Screen.AddBackend); app.onForeground(); wait("FastFlowLM")
        rule.onNodeWithText("권한 설정하고 설치 (약 1 GB)").performScrollTo().performClick(); wait("관리자 권한이 필요합니다")
        rule.onNodeWithText("실행할 명령 보기").performScrollTo().performClick(); wait("90-tether-dev.conf")
        assertEquals(listOf("dev", "boss"), app.active.value!!.admin.accounts().map { it.user })
        fun enter(t: String) { rule.onNodeWithText("dev 의 sudo 암호").performScrollTo().performTextInput(t); rule.onNodeWithText("관리자 권한으로 실행").performScrollTo().performClick() }
        enter("wrong"); wait("암호가 맞지 않습니다"); rule.onAllNodesWithText("wrong", substring = true).assertCountEquals(0); shot("47-sudo-light")
        assertTrue(server.calls.none { it.first == "engine.install" })
        enter("right"); rule.waitUntil(10_000) { server.calls.any { it.first == "engine.install" && it.second["id"].toString() == "\"flm\"" } }
        assertEquals(listOf("wrong", "right"), server.passwords.toList()); assertTrue(server.commands.none { "right" in it || "wrong" in it })
    }
    @Test fun `저장된 키가 있으면 새 연결에서 골라 둔다`() {
        val app = seeded(); show(app, false, Screen.Connections)
        rule.onNodeWithText("SSH 연결 추가").performScrollTo().performClick(); wait("다른 키 사용"); shot("08-new-connection-light")
        assertEquals(app.profiles.profiles.value.single().keyId, app.form.keyId); assertNull(app.form.id)
        rule.onAllNodesWithText("새 키 만들기").assertCountEquals(0)
        rule.onNodeWithText("다른 키 사용").performClick(); wait("키 가져오기"); rule.onNodeWithText("새 키 만들기").assertIsDisplayed()
    }
    @Test fun `모든 배포처에서 찾아 크기를 고르고 설치한다`() {
        val server = FakeServer(); val app = seeded(server); show(app, false, Screen.Home, Screen.Settings, Screen.Backend("llama_cpp"), Screen.FindModel("llama_cpp")); app.onForeground()
        wait("ModelScope, mirror"); wait("동의 필요"); shot("41-find-light")
        rule.onNodeWithText("모델 찾기").performTextInput("tiny"); rule.waitUntil(5_000) { server.calls.any { it.first == "model.search" && it.second["query"].toString() == "\"tiny\"" } }
        wait("ModelScope, mirror"); rule.onNodeWithText("ModelScope, mirror", substring = true).performScrollTo().performClick()
        wait("크기 고르기"); wait("큰 3개는 뺐습니다"); rule.onAllNodesWithText("Q2_K").assertCountEquals(0); shot("42-files-light")
        rule.onNodeWithText("다른 크기 2개 보기").performScrollTo().performClick(); rule.onNodeWithText("BF16").performScrollTo().performClick(); wait("지금은 메모리가 부족합니다")
        rule.onNodeWithText("Q4_K_M").performScrollTo().performClick(); rule.onNodeWithText("설치 (", substring = true).performScrollTo().performClick()
        wait("Tiny-GGUF 내려받기"); shot("44-backend-job-light")
        assertEquals(json("""{"engine":"llama_cpp","source":"modelscope","id":"acme/Tiny-GGUF","variant":"q4"}"""), server.calls.last { it.first == "model.install" }.second)
    }
    @Test fun `상태 모니터`() {
        val server = FakeServer(); val app = seeded(server); show(app, false, Screen.Home, Screen.Monitor); app.onForeground(); wait("Tether 합계")
        rule.mainClock.autoAdvance = true
        repeat(25) { rule.mainClock.advanceTimeBy(2_000); rule.waitUntil(5_000) { synchronized(server.calls) { server.calls.count { c -> c.first == "system.monitor" } } > it } }
        shot("50-monitor-light"); rule.onNodeWithText("실행 중인 모델").performScrollTo(); rule.onNodeWithText("작업 1개").assertExists(); shot("51-monitor-bottom-light")
    }
    @Test fun `상태 모니터 어두운 테마`() { val app = seeded(FakeServer()); show(app, true, Screen.Home, Screen.Monitor); app.onForeground(); wait("Tether 합계"); shot("52-monitor-dark") }
    @Test fun `서버 정보`() { val app = seeded(FakeServer()); show(app, false, Screen.Home, Screen.ServerStatus); app.onForeground(); wait("전용 할당(UMA)"); shot("53-host-light") }
    @Test fun `서브에이전트의 승인과 만든 영상`() {
        val app = seeded(); runBlocking { app.active.value!!.session.store.append("t2", listOf(
            ev(1, "turn.started", """{"text":"표지 영상을 만들고 글을 정리해 줘","client_id":"z"}""", "t2"),
            ev(2, "tool.started", """{"item_id":"v","name":"generate_video","arguments":{"prompt":"호수 위의 안개"},"summary":"영상 만들기: 호수 위의 안개"}""", "t2"),
            ev(3, "tool.completed", """{"item_id":"v","ok":true,"output":"Saved generated/video.webm","files":[{"path":"/home/dev/blog/generated/video.webm","kind":"video"}]}""", "t2"),
            ev(4, "tool.started", """{"item_id":"s","name":"subagent","arguments":{"task":"연도별로 글을 묶어"},"summary":"서브에이전트: 연도별로 글을 묶어"}""", "t2"),
            ev(5, "subagent.started", """{"item_id":"s","thread_id":"c1","profile_id":"quick","profile":"빠른 답변","thinking":"off"}""", "t2"),
            ev(6, "approval.requested", """{"approval_id":"q","item_id":"s","subagent":"c1","name":"shell","summary":"ls posts","arguments":{"command":"ls posts"},"diff":null}""", "t2"))) }
        val nav = show(app, false, Screen.Home, Screen.Chat("t2")); wait("서브에이전트의 요청: 명령 실행"); wait("$ ls posts"); wait("video.webm"); shot("18-subagent-light")
        rule.onNodeWithText("작업 과정 보기").performScrollTo().performClick(); wait("지시는 원래 세션에서"); assertEquals(Screen.Subagent("c1", "빠른 답변", "pr2"), nav.top)
        rule.onAllNodesWithContentDescription("보내기").assertCountEquals(0)
    }
    @Test fun `키 관리와 사용 중 경고`() { show(seeded(), false, Screen.Keys()); wait("사용 중: 작업용 서버"); shot("24-keys-light"); rule.onNodeWithContentDescription("삭제").performClick(); wait("작업용 서버 (dev@10.0.0.8)"); shot("25-key-inuse-light") }
    @Test fun `프로젝트 편집`() { show(seeded(), false, Screen.Home, Screen.EditProject("pr")); wait("승인 방식"); shot("26-project-light") }
    @Test @Config(qualifiers = "w869dp-h411dp-land-xxhdpi") fun `가로 화면`() { show(seeded(), false, Screen.Home, Screen.Chat("t1")); wait("승인 필요"); shot("30-chat-land-light") }
    @Test @Config(fontScale = 1.8f) fun `큰 글자`() { show(seeded(), false, Screen.Home); wait("회전하면"); shot("31-home-bigfont-light") }
}
