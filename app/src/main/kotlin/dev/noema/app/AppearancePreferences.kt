package dev.noema.app

import androidx.core.content.edit

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.LocaleList
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.noema.design.NoemaTheme

internal fun Context.appearancePreferences() = getSharedPreferences("noema-appearance", Context.MODE_PRIVATE)

internal fun Context.inAppLocale(): Context {
    if (Build.VERSION.SDK_INT >= 33) return this
    val tag = appearancePreferences().getString("language", "").orEmpty()
    if (tag.isEmpty()) return this
    val configuration = Configuration(resources.configuration).apply { setLocales(LocaleList.forLanguageTags(tag)) }
    return createConfigurationContext(configuration)
}

internal fun ComponentActivity.selectLanguage(tag: String) {
    require(tag in setOf("", "en", "zh-CN"))
    if (Build.VERSION.SDK_INT >= 33) requireNotNull(getSystemService(LocaleManager::class.java)).applicationLocales = LocaleList.forLanguageTags(tag)
    else {
        appearancePreferences().edit { putString("language", tag) }
        recreate()
    }
}

internal fun Context.appLanguage(): String = if (Build.VERSION.SDK_INT >= 33)
    requireNotNull(getSystemService(LocaleManager::class.java)).applicationLocales.toLanguageTags() else appearancePreferences().getString("language", "").orEmpty()

@Composable
internal fun ComponentActivity.ApplicationTheme(content: @Composable () -> Unit) {
    val preferences = remember { appearancePreferences() }
    var selected by remember { mutableStateOf(preferences.getString("theme", "system")) }
    DisposableEffect(preferences) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { store, key ->
            if (key == "theme") selected = store.getString(key, "system")
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val dark = when (selected) { "dark" -> true; "light" -> false; else -> isSystemInDarkTheme() }
    SideEffect {
        val bars = if (dark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.BLACK)
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
    }
    NoemaTheme(dark, content)
}
