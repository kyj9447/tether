package dev.tether.app.ui

import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

@Serializable
sealed interface Screen {
    @Serializable data object EditConnection : Screen
    @Serializable data object Connections : Screen
    @Serializable data class Keys(val pick: Boolean = false) : Screen
    @Serializable data class NewKey(val pick: Boolean) : Screen
    @Serializable data class ImportKey(val pick: Boolean) : Screen
    @Serializable data class RegisterKey(val keyId: String, val pick: Boolean = false) : Screen
    @Serializable data class Setup(val reinstall: Boolean = false) : Screen
    @Serializable data object Home : Screen
    @Serializable data class NewChat(val projectId: String? = null) : Screen
    @Serializable data class Chat(val threadId: String) : Screen
    /** 서브에이전트의 기록. 읽기와 승인만 한다. */
    @Serializable data class Subagent(val threadId: String, val name: String, val projectId: String?) : Screen
    @Serializable data class ImageView(val path: String) : Screen
    @Serializable data class VideoView(val path: String) : Screen
    @Serializable data class EditProject(val id: String?) : Screen
    @Serializable data object Settings : Screen
    @Serializable data object AddBackend : Screen
    @Serializable data class Backend(val id: String) : Screen
    @Serializable data class FindModel(val engine: String) : Screen
    @Serializable data class ModelFiles(val engine: String, val source: String, val id: String) : Screen
    @Serializable data class Model(val key: String) : Screen
    /** 모델 프로파일 하나. */
    @Serializable data class Profile(val id: String) : Screen
    @Serializable data object Profiles : Screen
    @Serializable data object Monitor : Screen
    @Serializable data object HfToken : Screen
    @Serializable data object Review : Screen
    @Serializable data object History : Screen
    @Serializable data object ServerStatus : Screen
}

class Navigator(initial: List<Screen>) {
    var stack by mutableStateOf(initial); private set
    val top get() = stack.last()
    fun go(s: Screen) { if (top != s) stack = stack + s }
    fun back() { if (stack.size > 1) stack = stack.dropLast(1) }
    fun replace(s: Screen) { stack = stack.dropLast(1) + s }
    fun reset(vararg s: Screen) { stack = s.toList() }
    /** 가장 가까운 [T] 로 돌아간다. 없으면 한 칸만. */
    inline fun <reified T : Screen> backTo() { popTo { it is T } }
    fun popTo(match: (Screen) -> Boolean) {
        val i = stack.indexOfLast(match)
        if (i >= 0) stack = stack.take(i + 1) else back()
    }

    companion object {
        private val S = ListSerializer(Screen.serializer())
        val Saver = Saver<Navigator, String>({ Json.encodeToString(S, it.stack) }, { runCatching { Navigator(Json.decodeFromString(S, it)) }.getOrNull() })
    }
}
