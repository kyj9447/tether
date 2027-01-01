package dev.tether.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import dev.tether.design.*

/** 연결과 무관하게 이 휴대폰의 앱에만 적용되는 설정. */
@Composable
fun AppSettingsScreen() {
    val app = LocalApp.current; val t = app.theme; val shown = Tok.color.bg
    Page("설정", back = false, bottom = { RootTabs(Screen.AppSettings) }) {
        Label("테마")
        ListPanel {
            listOf(ThemeMode.SYSTEM to "시스템", ThemeMode.LIGHT to "라이트",
                ThemeMode.DARK to "다크", ThemeMode.CUSTOM to "커스텀").forEachIndexed { i, (mode, name) ->
                if (i > 0) Line()
                // 처음 고르면 지금 보던 바탕에서 시작한다.
                Row2(name, trailing = { Mark(t.mode == mode) }) { app.chooseTheme(t.copy(mode = mode, sub = if (mode == ThemeMode.CUSTOM && t.sub == 0) shown.toArgb() else t.sub)) }
            }
        }
        if (t.mode == ThemeMode.CUSTOM) {
            var sub by remember { mutableStateOf(false) }
            Label("색상")
            Row(horizontalArrangement = Arrangement.spacedBy(Tok.space.md)) { Pick("메인 색상", !sub, { sub = false }); Pick("서브 색상", sub, { sub = true }) }
            Hint(if (sub) "바탕" else "버튼, 선택, 링크")
            key(sub) { ColorPicker(if (sub) t.subColor else t.mainColor, if (sub) Swatches.sub else Swatches.main) { c: Color -> app.chooseTheme(if (sub) app.theme.copy(sub = c.toArgb()) else app.theme.copy(main = c.toArgb())) } }
        }
    }
}
