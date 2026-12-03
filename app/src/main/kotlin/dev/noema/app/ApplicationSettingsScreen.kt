package dev.noema.app

import androidx.core.content.edit

import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.noema.agent.ModelUsage
import dev.noema.design.*
import dev.noema.storage.StorageGc
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.text.NumberFormat
import java.util.zip.ZipFile

@Composable
internal fun RouteLoading(back: () -> Unit) {
    SettingsPage(stringResource(R.string.loading), back) { CircularProgressIndicator() }
}

@Composable
internal fun FirstUseGuide(onDismiss: () -> Unit) {
    var step by rememberSaveable { mutableIntStateOf(0) }
    val titles = listOf(R.string.guide_model, R.string.guide_workspace, R.string.guide_privacy)
    val bodies = listOf(R.string.guide_model_info, R.string.guide_workspace_info, R.string.guide_privacy_info)
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text(stringResource(titles[step])) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
            Text(stringResource(R.string.guide_progress, step + 1, titles.size))
            Text(stringResource(bodies[step]))
        } },
        confirmButton = { NoemaAction(stringResource(if (step == titles.lastIndex) R.string.done else R.string.next),
            { if (step == titles.lastIndex) onDismiss() else step++ }, NoemaActionVariant.Primary) },
        dismissButton = { NoemaAction(stringResource(R.string.skip), onDismiss) })
}

internal data class UsageTotals(var input: Long = 0, var output: Long = 0, var cached: Long = 0,
    var reasoning: Long = 0, var requests: Int = 0, var priced: Int = 0, var cost: Double = 0.0)

internal suspend fun NoemaApplication.usageTotals(): UsageTotals = withContext(Dispatchers.IO) {
    val totals = UsageTotals()
    var offset = 0
    while (true) {
        val rows = database.sessionDao().usagePage(256, offset)
        for (row in rows) {
            val tokens = Json.parseToJsonElement(row).jsonObject["tokens"] ?: continue
            val usage = Json.decodeFromJsonElement(ModelUsage.serializer(), tokens)
            totals.requests++
            totals.input += usage.inputTokens ?: 0
            totals.output += usage.outputTokens ?: 0
            totals.cached += usage.cachedTokens ?: 0
            totals.reasoning += usage.reasoningTokens ?: 0
            usage.estimatedUsd?.let { totals.priced++; totals.cost += it }
        }
        if (rows.size < 256) break
        offset += rows.size
    }
    totals
}

private fun NoemaApplication.licensePaths(): List<String> = ZipFile(applicationInfo.sourceDir).use { zip ->
    zip.entries().asSequence().map { it.name }.filter {
        it in setOf("assets/NOTICE", "assets/LICENSE") || (!it.endsWith('/') && (
            it.startsWith("assets/licenses/") || it.startsWith("assets/noema-licenses/") ||
            it.startsWith("META-INF/noema-office/licenses/") || it.startsWith("assets/noema-linux/licenses/")))
    }.sorted().toList()
}

@Composable
internal fun ApplicationSettingsScreen(app: NoemaApplication, back: () -> Unit) {
    val activity = LocalContext.current.activity() as? ComponentActivity ?: return
    val prefs = remember(app) { app.appearancePreferences() }
    var theme by remember { mutableStateOf(prefs.getString("theme", "system")) }
    val language = activity.appLanguage()
    val scope = rememberCoroutineScope()
    var usage by remember { mutableStateOf<UsageTotals?>(null) }
    var bytes by remember { mutableLongStateOf(0) }
    var files by remember { mutableStateOf(emptyList<String>()) }
    var generation by remember { mutableIntStateOf(0) }
    var running by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var guide by remember { mutableStateOf(false) }
    var document by rememberSaveable { mutableStateOf<String?>(null) }
    var diagnostics by rememberSaveable { mutableStateOf(false) }
    var licenses by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(app, generation) {
        try {
            usage = app.usageTotals()
            files = withContext(Dispatchers.IO) { app.licensePaths() }
            bytes = withContext(Dispatchers.IO) { listOf("blobs", "drafts", "exports/verified").sumOf { dir ->
                File(app.filesDir, dir).walkTopDown().onEnter { !java.nio.file.Files.isSymbolicLink(it.toPath()) }
                    .filter { it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath()) }.sumOf { it.length() }
            } }
        } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { error = true }
    }
    if (guide) FirstUseGuide { guide = false }
    if (document != null) {
        val path = requireNotNull(document)
        var text by remember(path) { mutableStateOf<String?>(null) }
        val failed = stringResource(R.string.load_failed)
        LaunchedEffect(path) { text = withContext(Dispatchers.IO) {
            runCatching { ZipFile(app.applicationInfo.sourceDir).use { zip ->
                zip.getInputStream(requireNotNull(zip.getEntry(path))).bufferedReader().use { it.readText() }
            } }.getOrDefault(failed)
        } }
        BackHandler { document = null }
        SettingsPage(path.substringAfterLast('/'), { document = null }) {
            text?.let { SelectionContainer { Text(it, style = NoemaTypography.BodySmall, color = NoemaColors.Ink) } } ?: CircularProgressIndicator()
        }
        return
    }
    if (licenses) {
        BackHandler { licenses = false }
        SettingsPage(stringResource(R.string.licenses), { licenses = false }) {
            NoemaSettingsGroup { files.forEach { path ->
                NoemaSettingsRow(path.substringAfterLast('/'), path.substringBeforeLast('/'), onClick = { document = path })
            } }
        }
        return
    }
    SettingsPage(stringResource(R.string.settings), back) {
        NoemaSettingsGroup(stringResource(R.string.appearance)) {
            for ((value, title) in listOf("system" to R.string.system_default, "light" to R.string.light, "dark" to R.string.dark)) {
                NoemaSettingsRow(stringResource(title), onClick = { theme = value; prefs.edit { putString("theme", value) } },
                    trailing = { if (theme == value) StatusPill(stringResource(R.string.option_selected), StatusTone.Active) })
            }
        }
        NoemaSettingsGroup(stringResource(R.string.language)) {
            for ((tag, label) in listOf("" to stringResource(R.string.system_default), "en" to "English", "zh-CN" to "简体中文")) {
                NoemaSettingsRow(label, onClick = { activity.selectLanguage(tag) },
                    trailing = { if (language == tag) StatusPill(stringResource(R.string.option_selected), StatusTone.Active) })
            }
        }
        NoemaSettingsGroup(stringResource(R.string.usage)) {
            usage?.let { u ->
                NoemaSettingsRow(stringResource(R.string.tokens), stringResource(R.string.usage_counts, u.input, u.output, u.cached, u.reasoning))
                val cost = NumberFormat.getCurrencyInstance().apply { currency = java.util.Currency.getInstance("USD"); maximumFractionDigits = 6 }.format(u.cost)
                NoemaSettingsRow(stringResource(R.string.estimated_cost), stringResource(R.string.usage_cost, cost, u.priced, u.requests))
            } ?: if (!error) CircularProgressIndicator() else Text(stringResource(R.string.load_failed))
        }
        NoemaSettingsGroup(stringResource(R.string.storage)) {
            NoemaSettingsRow(stringResource(R.string.private_files), android.text.format.Formatter.formatFileSize(activity, bytes))
            NoemaAction(stringResource(R.string.cleanup), { running = true; scope.launch {
                try { StorageGc(app.database).collect(); generation++ }
                catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { error = true }
                finally { running = false }
            } }, enabled = !running)
        }
        NoemaSettingsGroup(stringResource(R.string.about)) {
            NoemaSettingsRow(stringResource(R.string.setup_guide), onClick = { guide = true })
            NoemaSettingsRow(stringResource(R.string.diagnostics), onClick = { diagnostics = !diagnostics })
            if (diagnostics) {
                val version = remember { activity.packageManager.getPackageInfo(activity.packageName, 0).versionName.orEmpty() }
                SelectionContainer { Text(stringResource(R.string.diagnostics_info, version, Build.VERSION.SDK_INT, 9), color = NoemaColors.Ink) }
            }
            NoemaSettingsRow(stringResource(R.string.licenses), onClick = { licenses = true })
        }
        if (error) Text(stringResource(R.string.load_failed))
    }
}
