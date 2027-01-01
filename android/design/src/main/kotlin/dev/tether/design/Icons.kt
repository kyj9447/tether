package dev.tether.design

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes

private fun icon(path: String, mirror: Boolean = false, width: Float = 1.6f, solid: Boolean = false): Lazy<ImageVector> = lazy {
    val ink = SolidColor(Tok.iconInk)
    ImageVector.Builder(defaultWidth = Tok.size.iconBox, defaultHeight = Tok.size.iconBox, viewportWidth = 24f, viewportHeight = 24f, autoMirror = mirror)
        .addPath(addPathNodes(path), fill = if (solid) ink else null, stroke = ink, strokeLineWidth = width, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round).build()
}

/** 같은 굵기의 선으로만 그린 아이콘. */
object Ico {
    val Back by icon("M20,12H5M11,18l-6,-6 6,-6", true)
    val Close by icon("M18,6L6,18M6,6l12,12")
    val Add by icon("M12,5v14M5,12h14")
    val More by icon("M12,5.5v.01M12,12v.01M12,18.5v.01", width = 2.6f)
    val Check by icon("M19.5,6.5L9.5,17.5l-5,-5")
    val Down by icon("M6,9.5l6,6 6,-6")
    val Up by icon("M18,14.5l-6,-6 -6,6")
    val Right by icon("M9.5,18l6,-6 -6,-6", true)
    val Folder by icon("M3.5,6.5a1,1 0,0 1,1 -1h4.5l2,2.5h8.5a1,1 0,0 1,1 1v9a1,1 0,0 1,-1 1h-15a1,1 0,0 1,-1 -1z")
    val File by icon("M13.5,3.5h-7a1,1 0,0 0,-1 1v15a1,1 0,0 0,1 1h11a1,1 0,0 0,1 -1v-11zM13.5,3.5v5h5")
    val Settings by icon("M4,8h8M18,8h2M15,5.5a2.5,2.5 0,1 0,0 5a2.5,2.5 0,1 0,0 -5M4,16h2M12,16h8M9,13.5a2.5,2.5 0,1 0,0 5a2.5,2.5 0,1 0,0 -5")
    val Send by icon("M12,19.5V5M6,11l6,-6 6,6", width = 1.9f)
    val Stop by icon("M7.5,7.5h9v9h-9z", solid = true)
    val Copy by icon("M8.5,8.5h11v11h-11zM15.5,8.5v-4h-11v11h4")
    val Edit by icon("M4.5,19.5l1,-4L16,5l3,3L8.5,18.5zM13.8,7.2l3,3")
    val Delete by icon("M4.5,7h15M9,7V4.5h6V7M6.5,7l.8,12.5h9.4L17.5,7M10.3,10.5v5.5M13.7,10.5v5.5")
    val Search by icon("M11,4.5a6.5,6.5 0,1 0,0 13a6.5,6.5 0,1 0,0 -13M19.5,19.5l-3.9,-3.9")
    val Terminal by icon("M5,7l5,5 -5,5M12.5,17.5h6.5")
    val Key by icon("M8,11.5a4,4 0,1 0,0 8a4,4 0,1 0,0 -8M10.8,12.7L19.5,4M15.5,8l3,3")
    val Warning by icon("M12,4.5L3,19.5h18zM12,10v4.5M12,17v.01")
    val Image by icon("M4,5h16v14h-16zM4,16l4.5,-4.5 4,4 2.5,-2.5 5,5M15.5,9v.01")
    val Refresh by icon("M19.5,12a7.5,7.5 0,1 1,-2.2 -5.3l2.2,2.2M19.5,4.5v4.4h-4.4")
    val Share by icon("M12,15V4M8,8l4,-4 4,4M7,12h-1.5v7.5h13V12h-1.5")
    val Download by icon("M12,4v11M7.5,10.5l4.5,4.5 4.5,-4.5M5,19.5h14")
    val Chart by icon("M5.5,19.5v-7M12,19.5v-14M18.5,19.5v-10")
    val Play by icon("M8,5.5l10.5,6.5L8,18.5z", solid = true)
    val Agent by icon("M12,4a3.7,3.7 0,1 0,0 7.4a3.7,3.7 0,1 0,0 -7.4M5,20a7,6 0,0 1,14 0")
    val Server by icon("M4,5h16v5.5h-16zM4,13.5h16v5.5h-16zM7.5,7.75v.01M7.5,16.25v.01")
}
