package dev.tether.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tether.app.ui.*
import dev.tether.design.*
import dev.tether.keys.*

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = (application as TetherApplication).state
        setContent {
            val dark = androidx.compose.foundation.isSystemInDarkTheme()
            // 테마가 바뀌면 상태 표시줄 글자색도 따라간다.
            LaunchedEffect(dark) { enableEdgeToEdge() }
            TetherTheme(dark) { TetherRoot(app) }
        }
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
            val screen = nav.top
            val a = active
            key(a, screen) {
                holder.SaveableStateProvider("${a?.id}:${nav.stack.size}:$screen") {
                    if (a != null) CompositionLocalProvider(LocalProfile provides a) { Show(screen) } else Show(screen)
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
        backFromList = nav.stack.size > 2, tabs = { RootTabs(Screen.Keys()) }))
}
