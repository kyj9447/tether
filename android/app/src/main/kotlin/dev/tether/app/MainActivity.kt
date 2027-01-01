package dev.tether.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.tether.app.ui.*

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
    // 첫 실행이면 SSH 프로필 화면이 맨 처음이다.
    val nav = rememberSaveable(saver = Navigator.Saver) {
        val p = app.active.value?.profile
        if (p == null) Navigator(listOf(Screen.EditProfile))
        else if (!p.setupDone) { app.form = ProfileForm(p.id, p.name, p.host, p.port.toString(), p.user, p.keyId); Navigator(listOf(Screen.EditProfile)) }
        else Navigator(listOf(Screen.Home))
    }
    RootWith(app, nav)
}

@Composable
fun RootWith(app: AppState, nav: Navigator) {
    val active by app.active.collectAsStateWithLifecycle()
    BackHandler(nav.stack.size > 1) { nav.back() }
    val holder = rememberSaveableStateHolder()
    CompositionLocalProvider(LocalApp provides app, LocalNav provides nav) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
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
        Screen.EditProfile -> EditProfileScreen()
        Screen.Profiles -> ProfilesScreen()
        is Screen.Keys -> KeysScreen(s.pick)
        is Screen.NewKey -> NewKeyScreen(s.pick)
        is Screen.ImportKey -> ImportKeyScreen(s.pick)
        is Screen.RegisterKey -> RegisterKeyScreen(s.keyId, s.pick)
        else -> if (!ready) EditProfileScreen() else when (s) {
            is Screen.Setup -> SetupScreen(s.reinstall)
            Screen.Home -> HomeScreen()
            is Screen.NewChat -> NewChatScreen(s.projectId)
            is Screen.Chat -> ChatScreen(s.threadId)
            is Screen.ImageView -> ImageScreen(s.path)
            Screen.Projects -> ProjectsScreen()
            is Screen.EditProject -> EditProjectScreen(s.id)
            Screen.Settings -> SettingsScreen()
            Screen.Engines -> EnginesScreen()
            Screen.Models -> ModelsScreen()
            Screen.FindModel -> FindModelScreen()
            is Screen.ModelFiles -> ModelFilesScreen(s.engine, s.id)
            is Screen.Model -> ModelScreen(s.key)
            is Screen.EditBackend -> EditBackendScreen(s.id)
            is Screen.EditEntry -> EditEntryScreen(s.id)
            Screen.HfToken -> HfTokenScreen()
            Screen.Review -> ReviewScreen()
            Screen.History -> HistoryScreen()
            Screen.ServerStatus -> ServerStatusScreen()
            else -> Unit
        }
    }
}
