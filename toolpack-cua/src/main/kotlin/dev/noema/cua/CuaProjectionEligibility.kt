package dev.noema.cua

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager

internal fun Context.isDebugProjectionTemplate(target: String): Boolean = isDebugProjectionTemplate(
    applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0, target,
) {
    runCatching { packageManager.checkSignatures(packageName, target) == PackageManager.SIGNATURE_MATCH }
        .getOrDefault(false)
}

internal fun isDebugProjectionTemplate(debuggable: Boolean, target: String, sameSigner: () -> Boolean): Boolean =
    debuggable && target == ProjectionFixtureTemplate.PackageName && sameSigner()
