package dev.noema.app

import android.app.Activity
import android.os.Build

@Suppress("DEPRECATION") // getDisplay() is API 30, defaultDisplay serves API 26–29.
internal fun Activity.preferHighestRefreshRate() {
    val screen = (if (Build.VERSION.SDK_INT >= 30) display else windowManager.defaultDisplay) ?: return
    val current = screen.mode
    val best = screen.supportedModes.asSequence().filter {
        it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight
    }.maxByOrNull { it.refreshRate } ?: return
    val targetId = if (best.refreshRate > current.refreshRate) best.modeId else current.modeId
    val attributes = window.attributes
    if (attributes.preferredDisplayModeId != targetId) {
        attributes.preferredDisplayModeId = targetId
        window.attributes = attributes
    }
}
