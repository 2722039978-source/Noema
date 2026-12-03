package dev.noema.design

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

enum class NoemaIcon(internal val outline: String) {
    Model("M7 7H17V17H7Z M10 10H14V14H10Z M10 4V7 M14 4V7 M10 17V20 M14 17V20 M4 10H7 M4 14H7 M17 10H20 M17 14H20"),
    Memory("M6 3H18A2 2 0 0 1 20 5V19A2 2 0 0 1 18 21H6A2 2 0 0 1 4 19V5A2 2 0 0 1 6 3Z M8 3V21 M11 8H17 M11 12H17 M11 16H15"),
    Link("M10 13L14 9 M9 11L7 13 A3.5 3.5 0 0 0 12 18 L14 16 M10 8L12 6 A3.5 3.5 0 0 1 17 11 L15 13"),
    Key("M13.8 13.5 A5 5 0 1 0 10.5 10.2 L4 16.7V20H7.5L10.2 17.3H12.5V15Z M15 8.5H15.1"),
    Settings("M4 6H8 M12 6H20 M4 12H12 M16 12H20 M4 18H8 M12 18H20 M8 6A2 2 0 1 0 12 6A2 2 0 1 0 8 6 M12 12A2 2 0 1 0 16 12A2 2 0 1 0 12 12 M8 18A2 2 0 1 0 12 18A2 2 0 1 0 8 18"),
    ChevronRight("M9 6L15 12L9 18"),
    ChevronDown("M6 9L12 15L18 9"),
    ArrowBack("M19 12H5 M11 6L5 12L11 18"),
    Check("M5 12L10 17L19 7"),
    Warning("M12 4L21 20H3Z M12 9V13 M12 17H12.1"),
    Document("M6 3H14L19 8V21H6Z M14 3V8H19 M9 12H16 M9 16H16"),
    Folder("M3 7A2 2 0 0 1 5 5H10L12 8H19A2 2 0 0 1 21 10V17A2 2 0 0 1 19 19H5A2 2 0 0 1 3 17Z"),
    Image("M4 5H20V19H4Z M4 15L9 10L13 14L16 11L20 15 M15 8H15.1"),
    Gallery("M6 4H20V17H6Z M3 8V20H16 M6 14L10 10L14 13L16 11L20 14 M16 7H16.1"),
    Camera("M4 7H8L9.5 5H14.5L16 7H20V19H4Z M12 9A4 4 0 1 0 12 17A4 4 0 1 0 12 9"),
    Calendar("M4 6H20V20H4Z M4 10H20 M8 4V8 M16 4V8 M8 14H11 M8 17H14"),
    Shield("M12 3L20 7V12C20 16 16 20 12 21C8 20 4 16 4 12V7Z M9 12L11 14L15 10"),
    Clipboard("M8 8H20V21H8Z M16 5V3H4V16H6"),
    Retry("M18 8A7 7 0 1 0 19 15 M18 4V9H13"),
    Bell("M5 17H19L17 14V10A5 5 0 0 0 7 10V14Z M10 20H14"),
    Pencil("M4 20L5 15L16 4L20 8L9 19Z M14 6L18 10"),
    Plus("M12 5V19 M5 12H19"),
    Code("M8 7L3 12L8 17 M16 7L21 12L16 17 M14 5L10 19"),
    Trash("M4 6H20 M9 6V4H15V6 M6 6L7 20H17L18 6 M10 10V16 M14 10V16"),
    Network("M9 4H15V10H9Z M3 15H9V21H3Z M15 15H21V21H15Z M12 10V13 M6 15V13H18V15"),
    Search("M10.5 4A6.5 6.5 0 1 0 10.5 17A6.5 6.5 0 1 0 10.5 4 M15.5 15.5L20 20"),
    Diff("M7 5A2 2 0 1 0 7 9A2 2 0 1 0 7 5 M7 15A2 2 0 1 0 7 19A2 2 0 1 0 7 15 M17 15A2 2 0 1 0 17 19A2 2 0 1 0 17 15 M7 9V15 M17 15V12C17 9 14 8 12 8H9"),
    Microphone("M9 6A3 3 0 0 1 15 6V12A3 3 0 0 1 9 12Z M5 11V12A7 7 0 0 0 19 12V11 M12 19V22 M9 22H15"),
    Speaker("M3 9H7L12 5V19L7 15H3Z M15 9A4 4 0 0 1 15 15 M17 6A8 8 0 0 1 17 18"),
    Stop("M6 6H18V18H6Z"),
    More("M5 12H5.1 M12 12H12.1 M19 12H19.1"),
    Close("M6 6L18 18 M18 6L6 18"),
}

@Composable
fun IconGlyph(
    icon: NoemaIcon,
    modifier: Modifier = Modifier,
    color: Color = NoemaColors.InkMuted,
    contentDescription: String? = null,
) {
    val path = remember(icon) { PathParser().parsePathString(icon.outline).toPath() }
    val semantics = if (contentDescription == null) Modifier else Modifier.semantics {
        this.contentDescription = contentDescription
    }
    Canvas(modifier.size(20.dp).then(semantics)) {
        scale(size.width / 24f, size.height / 24f, pivot = Offset.Zero) {
            drawPath(path, color, style = Stroke(width = 1.65f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}
