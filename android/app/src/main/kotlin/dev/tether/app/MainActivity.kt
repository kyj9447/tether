package dev.tether.app

import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterExitState
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tether.app.ui.*
import dev.tether.design.*
import dev.tether.keys.*

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = (application as TetherApplication).state
        paintWindow(app.theme.tokens(resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES))
        setContent {
            val dark = isSystemInDarkTheme(); val theme = app.theme
            val colors = remember(theme, dark) { theme.tokens(dark) }
            LaunchedEffect(colors) { paintWindow(colors) }
            TetherTheme(colors) { TetherRoot(app) }
        }
    }

    /** 시스템 막대의 글자색과 화면이 뜨기 전의 바탕도 고른 테마를 따른다. */
    private fun paintWindow(c: ColorTokens) {
        val bg = c.bg.toArgb(); val bar = SystemBarStyle.auto(bg, bg) { c.dark }
        enableEdgeToEdge(bar, bar)
        window.setBackgroundDrawable(ColorDrawable(bg))
    }
}

@Composable
fun TetherRoot(app: AppState) {
    // 첫 실행이면 SSH 연결을 만드는 화면이 맨 처음이다.
    val nav = rememberSaveable(saver = Navigator.Saver) {
        val p = app.active.value?.profile
        if (p == null) Navigator(listOf(Screen.Connections, Screen.EditConnection)) else if (!p.setupDone) Navigator(listOf(Screen.Connections)) else Navigator(listOf(Screen.Connections, Screen.Home))
    }
    RootWith(app, nav)
}

@Composable
fun RootWith(app: AppState, nav: Navigator) {
    val active by app.active.collectAsStateWithLifecycle()
    BackHandler(nav.stack.size > 1) { nav.back() }
    val holder = rememberSaveableStateHolder()
    CompositionLocalProvider(LocalApp provides app, LocalNav provides nav, LocalErrorText provides ::describe) {
        Box(Modifier.fillMaxSize().background(Tok.color.bg)) {
            AnimatedContent(Place(active, nav.top, nav.stack.size), transitionSpec = { screenMotion(initialState, targetState) }, contentKey = { it.key }, label = "screen") { v ->
                val a = v.active
                Box(Modifier.fillMaxSize().leaving(transition.targetState == EnterExitState.PostExit)) {
                    key(a) {
                        holder.SaveableStateProvider(v.key) {
                            CompositionLocalProvider(LocalDepth provides v.depth) {
                                if (a != null) CompositionLocalProvider(LocalProfile provides a) { Show(v.screen) } else Show(v.screen)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Show(s: Screen) {
    val current by LocalApp.current.active.collectAsStateWithLifecycle()
    val ready = current != null
    when (s) {
        Screen.EditConnection -> EditConnectionScreen()
        Screen.Connections -> ConnectionsScreen()
        is Screen.Keys -> Keys(s.route)
        Screen.AppSettings -> AppSettingsScreen()
        else -> if (!ready) ConnectionsScreen() else when (s) {
            is Screen.Setup -> SetupScreen(s.reinstall)
            Screen.Home -> HomeScreen()
            is Screen.NewChat -> NewChatScreen(s.projectId)
            is Screen.Chat -> ChatScreen(s.threadId)
            is Screen.Subagent -> ChatScreen(s.threadId, s)
            is Screen.ImageView -> ImageScreen(s.path)
            is Screen.VideoView -> VideoScreen(s.path)
            is Screen.EditProject -> EditProjectScreen(s.id)
            Screen.Settings -> SettingsScreen()
            Screen.AddBackend -> AddBackendScreen()
            is Screen.Backend -> BackendScreen(s.id)
            is Screen.FindModel -> FindModelScreen(s.engine)
            is Screen.ModelFiles -> ModelFilesScreen(s.engine, s.source, s.id)
            is Screen.Model -> ModelScreen(s.key)
            is Screen.Profile -> ProfileScreen(s.id)
            Screen.Profiles -> ProfileListScreen()
            Screen.Monitor -> MonitorScreen()
            Screen.HfToken -> HfTokenScreen()
            Screen.Review -> ReviewScreen()
            Screen.History -> HistoryScreen()
            Screen.ServerStatus -> ServerStatusScreen()
            else -> Unit
        }
    }
}

/** 키 관리에 넘겨주는 것: 키를 쓰는 연결의 목록과 화면 이동. */
@Composable
private fun Keys(route: KeysRoute) {
    val app = LocalApp.current; val nav = LocalNav.current
    val profiles by app.profiles.profiles.collectAsStateWithLifecycle()
    KeysSection(route, KeysHost(app.keys, app.registrar, profiles.map { p -> KeyUse(p.id, p.name, p.address, p.keyId, p.target, p.pin?.takeIf { p.setupDone }) },
        go = { nav.go(Screen.Keys(it)) }, replace = { nav.replace(Screen.Keys(it)) }, back = nav::back,
        backFromList = LocalDepth.current > 2, tabs = { RootTabs(Screen.Keys()) }))
}
