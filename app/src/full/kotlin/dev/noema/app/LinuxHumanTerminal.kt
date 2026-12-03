package dev.noema.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.noema.design.NoemaAction
import dev.noema.design.NoemaSettingsGroup
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography
import dev.noema.linux.LinuxUserConsole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class ConsoleConsent(val config: LinuxSettings, val guestPort: Int?)

@Composable
internal fun LinuxHumanTerminal(environment: LinuxEnvironment, config: LinuxSettings, enabled: Boolean) {
    val ui = androidx.compose.ui.platform.LocalResources.current
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    var connection by remember { mutableStateOf<LinuxUserConsole?>(null) }
    var prompt by remember { mutableStateOf<ConsoleConsent?>(null) }
    var guestPort by remember(config.revision) { mutableStateOf("") }
    var line by remember { mutableStateOf("") }
    var output by remember { mutableStateOf("") }
    var failure by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<String?>(null) }
    var previewText by remember(connection) { mutableStateOf<String?>(null) }
    var openingPreview by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    val active = job != null
    val peer = connection
    val scroll = rememberScrollState()
    DisposableEffect(config.revision) { onDispose { job?.cancel() } }
    LaunchedEffect(output) { scroll.scrollTo(scroll.maxValue) }

    fun send(signal: Boolean) {
        if (peer == null || sending) return
        val text = line
        sending = true
        scope.launch {
            try {
                if (signal) peer.interrupt() else { peer.typeLine(text); line = "" }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { failure = ui.getString(R.string.full_terminal_connection_ended); job?.cancel() }
            finally { sending = false }
        }
    }

    NoemaSettingsGroup(ui.getString(R.string.full_manual_terminal)) {
        Column(Modifier.padding(NoemaSpacing.Medium), verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
            if (!active && config.ssh == null) {
                OutlinedTextField(guestPort, { guestPort = it.filter(Char::isDigit).take(5) }, singleLine = true,
                    label = { Text(ui.getString(R.string.full_guest_preview_port_optional)) })
            }
            if (active) {
                if (peer != null && guestPort.isNotBlank() && preview == null) {
                    NoemaAction(ui.getString(R.string.full_verify_and_open_preview), {
                        openingPreview = true
                        scope.launch {
                            try { val url = peer.openApprovedPreview(); if (connection === peer) { preview = url; failure = "" } }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: dev.noema.linux.LinuxPreviewUpgradeRequired) { failure = ui.getString(R.string.full_preview_upgrade_required) }
                            catch (_: Exception) { failure = ui.getString(R.string.full_the_guest_port_is_not_listening_or_the_ssh) }
                            finally { openingPreview = false }
                        }
                    }, enabled = !openingPreview)
                }
                preview?.let { url ->
                    Text(ui.getString(R.string.full_local_preview, url), style = NoemaTypography.Code)
                    NoemaAction(ui.getString(R.string.full_show_preview_text), {
                        openingPreview = true
                        scope.launch {
                            try {
                                val page = peer?.readApprovedPreviewRoot()
                                val body = withContext(Dispatchers.Default) {
                                    when (page?.mime) {
                                        null -> null
                                        "text/html" -> android.text.Html.fromHtml(page.text, android.text.Html.FROM_HTML_MODE_COMPACT).toString()
                                        else -> page.text
                                    }?.trim()?.take(16_384)
                                }
                                if (connection === peer) previewText = body?.takeIf { it.isNotEmpty() }
                                    ?: ui.getString(R.string.full_preview_no_text)
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { if (connection === peer) previewText = ui.getString(R.string.full_preview_no_text) }
                            finally { openingPreview = false }
                        }
                    }, enabled = !openingPreview && peer != null)
                    previewText?.let { Text(it, Modifier.fillMaxWidth().heightIn(max = 200.dp)
                        .verticalScroll(rememberScrollState()), style = NoemaTypography.BodySmall) }
                }
                Text(output.ifBlank { ui.getString(R.string.full_connecting) }, Modifier.fillMaxWidth().heightIn(min = 72.dp, max = 260.dp)
                    .verticalScroll(scroll), style = NoemaTypography.Code)
                OutlinedTextField(line, { value -> line = value.filterNot(Char::isISOControl).take(2048) },
                    textStyle = NoemaTypography.Code, singleLine = true, enabled = peer != null,
                    label = { Text(ui.getString(R.string.full_command)) })
                Row {
                    NoemaAction(ui.getString(R.string.full_send), { send(false) }, enabled = peer != null && !sending)
                    TextButton({ send(true) }, enabled = peer != null && !sending) { Text("Ctrl-C") }
                    TextButton({ job?.cancel() }) { Text(ui.getString(R.string.full_disconnect)) }
                }
            } else {
                val port = guestPort.toIntOrNull()
                NoemaAction(ui.getString(R.string.full_open_terminal), { prompt = ConsoleConsent(config, port) }, enabled = enabled &&
                    environment.usable() && (guestPort.isEmpty() || port != null && port in 1024..65535))
            }
            if (failure.isNotBlank()) Text(failure, style = NoemaTypography.BodySmall)
        }
    }
    prompt?.let { consent ->
        TrustedAlertDialog(challenge = consent, onInvalidated = { prompt = null }, title = { Text(ui.getString(R.string.full_open_manual_terminal)) },
            text = { Text(buildString {
                append(environment.target(consent.config).endpoint)
                append(if (consent.config.ssh == null) ui.getString(R.string.full_the_built_in_vm_remains_offline) else ui.getString(R.string.full_authentication_follows_verification_of_the_pinned_host_key))
                consent.guestPort?.let { append(ui.getString(R.string.full_preview_access, it)) }
                append(ui.getString(R.string.full_the_terminal_and_preview_close_when_you_leave_this))
            }) }, confirmButton = { trusted -> TextButton(onClick = { trusted.approve {
                prompt = null
                if (environment.settings.value == consent.config && job == null) {
                    output = ""; failure = ""
                    scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                        try {
                            environment.withUserConsole(consent.config, consent.guestPort) { terminal ->
                                withContext(Dispatchers.Main.immediate) { connection = terminal }
                                kotlinx.coroutines.coroutineScope {
                                    val buffer = StringBuilder()
                                    val flush = launch(Dispatchers.Main.immediate) {
                                        while (true) {
                                            kotlinx.coroutines.delay(50)
                                            val batch = synchronized(buffer) { buffer.toString().also { buffer.setLength(0) } }
                                            if (batch.isNotEmpty()) output = (output + batch).takeLast(16_384)
                                        }
                                    }
                                    try {
                                        withContext(Dispatchers.IO) {
                                            while (true) {
                                                val next = terminal.read() ?: break
                                                val clean = next.filter { (!it.isISOControl() || it == '\n' || it == '\t') &&
                                                    it !in '\u202A'..'\u202E' && it !in '\u2066'..'\u2069' }
                                                synchronized(buffer) {
                                                    buffer.append(clean)
                                                    if (buffer.length > 16_384) buffer.delete(0, buffer.length - 16_384)
                                                }
                                            }
                                        }
                                    } finally { flush.cancel() }
                                }
                            }
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { failure = ui.getString(R.string.full_the_terminal_could_not_connect_or_its_authorization_expired) }
                        finally { connection = null; preview = null; job = null; line = ""; output = "" }
                    }.also { pending -> job = pending; pending.start() }
                }
            } }) { Text(ui.getString(R.string.full_connect)) } },
            dismissButton = { trusted -> TextButton(onClick = trusted::invalidate) { Text(ui.getString(R.string.full_cancel)) } })
    }
}
