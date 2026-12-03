package dev.noema.cua

internal enum class CuaWindowKind { Application, Keyboard, System, Other }

internal data class CuaWindowFacts(
    val id: Int,
    val layer: Int,
    val kind: CuaWindowKind,
    val focused: Boolean,
    val packageName: String?,
    val rootVisible: Boolean,
)

internal sealed interface CuaWindowSelection {
    data class Target(val id: Int) : CuaWindowSelection
    data object ActiveRootFallback : CuaWindowSelection
    data object TargetNotVisible : CuaWindowSelection
    data object Manual : CuaWindowSelection
}

internal fun selectCuaWindow(windows: List<CuaWindowFacts>, target: String): CuaWindowSelection {
    val focused = windows.filter { it.focused && it.kind != CuaWindowKind.Keyboard }
    if (focused.any { it.kind == CuaWindowKind.System ||
            (it.kind == CuaWindowKind.Application && it.packageName?.let(CuaTargetPackagePolicy::requiresManual) == true)
        }
    ) return CuaWindowSelection.Manual
    if (focused.any { it.kind == CuaWindowKind.Other || (it.packageName != null && it.packageName != target) }) {
        return CuaWindowSelection.TargetNotVisible
    }
    if (focused.any { it.packageName == null }) return CuaWindowSelection.ActiveRootFallback
    val top = windows.filter { it.kind == CuaWindowKind.Application && it.rootVisible && it.packageName == target }
        .maxByOrNull(CuaWindowFacts::layer)
    return top?.let { CuaWindowSelection.Target(it.id) } ?: CuaWindowSelection.ActiveRootFallback
}

internal fun magnificationAllowsCoordinates(scale: Float?, activated: Boolean?): Boolean =
    scale == null || activated == false || (scale.isFinite() && scale <= 1.01f)

/** On Android 14+ an active-root fallback must still resolve to a real application window and its display. */
internal fun provesWindowSource(sdk: Int, rootId: Int, windowId: Int?, appWindow: Boolean,
    displayId: Int?, anotherDisplay: Boolean): Boolean {
    if (rootId < 0) return false
    if (windowId == null) return sdk < 34 && !anotherDisplay
    return rootId == windowId && appWindow && (sdk < 30 || displayId == 0)
}
