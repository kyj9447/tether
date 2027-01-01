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

    @Test fun `첫 화면은 SSH 프로필이고 키 두 방식이 나란히 있다`() {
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
        show(app, false, Screen.EditProfile)
        rule.onNodeWithText("저장하고 접속").performScrollTo().performClick(); wait("처음 접속하는 서버"); shot("05-hostkey-light")
        step = SshException.AuthFailed("서버가 이 공개키를 받아들이지 않았습니다. dev 계정에 공개키가 등록되지 않았을 가능성이 큽니다.")
        rule.onNodeWithText("지문이 맞습니다").performClick(); wait("등록되지 않은 것 같습니다"); shot("06-authfail-light")
        assertEquals(PIN, app.profiles.profiles.value.single().pin)
        rule.onNodeWithText("공개키 등록하기").assertIsDisplayed()
        step = SshException.HostKeyChanged(PIN, PIN.copy(keyBase64 = "BBBB", fingerprint = "SHA256:other"))
        rule.onNodeWithText("다시 시도").performClick(); wait("바뀌어 차단했습니다"); shot("07-changed-light")
        rule.onAllNodesWithText("다시 시도").assertCountEquals(0)
    }
    @Test fun `대화 목록`() { show(seeded(), false, Screen.Home); wait("회전하면"); shot("10-home-light") }
    @Test fun `대화 목록 어두운 테마`() { show(seeded(), true, Screen.Home); wait("회전하면"); shot("11-home-dark") }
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
    @Test fun `진행 중인 대화가 위에 온다`() {
        show(seeded(), false, Screen.Home); wait("의존성 정리")
        fun y(t: String) = rule.onNodeWithText(t).getUnclippedBoundsInRoot().top
        assertTrue(y("글 목록을 연도별로 묶기") < y("의존성 정리"))
    }
    @Test fun `모델 고르기`() { show(seeded(), false, Screen.Home, Screen.NewChat()); wait("Qwen"); shot("15-newchat-light"); rule.onNodeWithText("Qwen 코딩 35B").performClick(); wait("모델 관리"); shot("16-models-light") }
    @Test fun `설정`() { show(seeded(), false, Screen.Settings); wait("Hugging Face 토큰"); shot("20-settings-light") }
    @Test fun `엔진 양식은 설명에서 나온다`() {
        val app = seeded(); show(app, false, Screen.Settings, Screen.Models, Screen.Model("llama"), Screen.EditBackend("llama")); wait("슬롯 수"); shot("21-backend-light")
        rule.onNodeWithText("2").performScrollTo().performTextReplacement("0"); wait("1 이상이어야 합니다"); wait("아직 적용하지 않은"); shot("22-backend-error-light")
        assertEquals(1, app.active.value!!.session.config.value!!.document.let { dev.tether.core.model.ConfigDoc.backends(it).count { b -> b["id"].toString() == "\"llama\"" } })
    }
    @Test fun `모델 편집`() { show(seeded(), true, Screen.Settings, Screen.EditEntry("qwen")); wait("Effort"); rule.onAllNodesWithText("컨텍스트 한도 (토큰)").onFirst().performScrollTo(); shot("23-entry-dark") }
    @Test fun `연결이 없어도 모델과 상태를 본다`() { show(seeded(), true, Screen.Settings, Screen.Models); wait("Qwen 코딩 35B"); rule.onNodeWithText("모델 받기").assertIsNotEnabled(); shot("27-models-offline-dark") }
    @Test fun `모델을 찾아 크기를 고르고 받는다`() {
        val server = FakeServer(); val app = seeded(server); show(app, false, Screen.Home, Screen.Settings, Screen.Models); app.onForeground()
        wait("등록되지 않은 파일"); shot("40-models-light")
        rule.onNodeWithText("모델 받기").performScrollTo().performClick(); wait("Tiny-GGUF"); wait("동의 필요"); shot("41-find-light")
        rule.onNodeWithText("Hugging Face 에서 찾기").performTextInput("tiny"); rule.waitUntil(5_000) { server.calls.any { it.first == "model.search" && it.second["query"].toString() == "\"tiny\"" } }
        wait("Tiny-GGUF"); rule.onNodeWithText("Tiny-GGUF").performScrollTo().performClick()
        wait("크기 고르기"); rule.onAllNodesWithText("Q2_K").assertCountEquals(0); shot("42-files-light")
        rule.onNodeWithText("다른 크기 2개 보기").performScrollTo().performClick(); rule.onNodeWithText("BF16").performScrollTo().performClick(); wait("서버 메모리보다 커서")
        rule.onNodeWithText("서버에 받기", substring = true).performScrollTo().assertIsNotEnabled(); shot("43-files-toobig-light")
        rule.onNodeWithText("Q4_K_M").performScrollTo().performClick(); rule.onNodeWithText("서버에 받기", substring = true).performScrollTo().performClick()
        wait("Tiny-GGUF 내려받기"); shot("44-models-job-light")
        val p = server.calls.last { it.first == "model.install" }.second
        assertEquals(json("""{"engine":"llama_cpp","id":"acme/Tiny-GGUF","variant":"q4"}"""), p)
    }
    @Test fun `쓸 수 없는 엔진은 이유를, 설치 전인 SnowLLM 은 설치를 보인다`() {
        val server = FakeServer(); val app = seeded(server); show(app, false, Screen.Home, Screen.FindModel); app.onForeground(); wait("Tiny-GGUF")
        rule.onNodeWithText("halogen").performClick(); wait("gfx1151"); rule.onAllNodesWithText("Tiny-GGUF").assertCountEquals(0)
        rule.onNodeWithText("SnowLLM").performClick(); wait("엔진 설치"); shot("45-find-engine-light"); rule.onNodeWithText("엔진 설치").performClick()
        rule.waitUntil(5_000) { server.calls.any { it.first == "engine.install" && it.second["id"].toString() == "\"snowllm\"" } }
    }
    @Test fun `엔진 관리`() {
        val app = seeded(FakeServer()); show(app, true, Screen.Home, Screen.Settings, Screen.Engines); app.onForeground(); wait("b1 설치됨"); shot("46-engines-dark")
        rule.onNodeWithText("업데이트").assertIsEnabled(); rule.onNodeWithText("설치 (약 20 GB)").performScrollTo().assertIsDisplayed()
    }
    @Test fun `모델 하나의 상태와 설정`() {
        val app = seeded(FakeServer()); show(app, false, Screen.Home, Screen.Models, Screen.Model("llama")); app.onForeground(); wait("응답 시험")
        rule.waitUntil(5_000) { runCatching { rule.onNodeWithText("중지").assertIsEnabled() }.isSuccess }; shot("47-model-light")
        rule.onNodeWithContentDescription("모델 삭제").performClick(); wait("모델을 지울까요?")
    }
    @Test fun `키 관리와 사용 중 경고`() { show(seeded(), false, Screen.Keys()); wait("사용 중: 작업용 서버"); shot("24-keys-light"); rule.onNodeWithContentDescription("삭제").performClick(); wait("작업용 서버 (dev@10.0.0.8)"); shot("25-key-inuse-light") }
    @Test fun `프로젝트 편집`() { show(seeded(), false, Screen.Projects, Screen.EditProject("pr")); wait("승인 방식"); shot("26-project-light") }
    @Test @Config(qualifiers = "w869dp-h411dp-land-xxhdpi") fun `가로 화면`() { show(seeded(), false, Screen.Home, Screen.Chat("t1")); wait("승인 필요"); shot("30-chat-land-light") }
    @Test @Config(fontScale = 1.8f) fun `큰 글자`() { show(seeded(), false, Screen.Home); wait("회전하면"); shot("31-home-bigfont-light") }
}
