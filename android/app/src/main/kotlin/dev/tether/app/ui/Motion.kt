package dev.tether.app.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import dev.tether.app.ActiveProfile
import dev.tether.design.Tok
import dev.tether.keys.KeysRoute

/** 지금 보이는 화면 하나. [key] 가 같으면 같은 화면이므로 움직이지 않는다. */
data class Place(val active: ActiveProfile?, val screen: Screen, val depth: Int) {
    val key get() = "${active?.id}:$depth:$screen"
    val isTab get() = screen == Screen.Connections || screen == Screen.AppSettings || screen is Screen.Keys && screen.route == KeysRoute.List && depth <= 2
}

enum class Move { PUSH, POP, FADE }

/** 깊어지면 들어가고 얕아지면 나온다. 탭끼리와 같은 깊이의 교체는 제자리에서 바뀐다. */
fun moveOf(from: Place, to: Place): Move = when {
    from.isTab && to.isTab || from.depth == to.depth -> Move.FADE
    to.depth > from.depth -> Move.PUSH
    else -> Move.POP
}

fun screenMotion(from: Place, to: Place): ContentTransform {
    val slide = tween<androidx.compose.ui.unit.IntOffset>(Tok.motion.push, easing = Tok.motion.ease)
    return when (moveOf(from, to)) {
        Move.PUSH -> ContentTransform(slideInHorizontally(slide) { it }, slideOutHorizontally(slide) { -it / Tok.motion.parallax }, 1f, null)
        // 나오는 화면이 위에서 걷히고 아래 화면이 따라온다.
        Move.POP -> ContentTransform(slideInHorizontally(slide) { -it / Tok.motion.parallax }, slideOutHorizontally(slide) { it }, -1f, null)
        // 새 화면만 위에 떠오르므로 그대로인 아래 탭은 깜박이지 않는다.
        Move.FADE -> ContentTransform(fadeIn(tween(Tok.motion.fade)), fadeOut(snap(Tok.motion.fade)), 1f, null)
    }
}

/** 떠나는 화면은 누를 수 없고 화면 낭독기에도 보이지 않는다. */
fun Modifier.leaving(on: Boolean) = if (!on) this else clearAndSetSemantics {}.pointerInput(Unit) {
    awaitPointerEventScope { while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() } }
}
