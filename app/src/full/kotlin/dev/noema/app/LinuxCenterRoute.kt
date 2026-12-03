package dev.noema.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography
import dev.noema.linux.LinuxExecResult
import dev.noema.linux.LinuxVmPhase
import dev.noema.linux.LinuxVmStatus
import dev.noema.linux.linuxQuote
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private data class LinuxCenterAction(
    val title: String, val detail: String, val perform: () -> Unit,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LinuxCenterRoute(app: NoemaApplication, onBack: () -> Unit) {
    val ui = androidx.compose.ui.platform.LocalResources.current
    val environment = app.flavorHost.linux
    val mcp = app.flavorHost.localMcp
    val settings by environment.settings.collectAsStateWithLifecycle()
    val loaded by environment.loaded.collectAsStateWithLifecycle()
    val storageError by environment.storageError.collectAsStateWithLifecycle()
    val status by environment.vm.status.collectAsStateWithLifecycle()
    val mcpStatus by mcp.status.collectAsStateWithLifecycle()
    val download by environment.imageDownload.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var operation by remember { mutableStateOf<Job?>(null) }
    var pageBusy by remember { mutableStateOf(false) }
    val busy = pageBusy || download.busy
    var notice by remember { mutableStateOf("") }
    var showingSsh by remember(settings.activeProfileId) { mutableStateOf(settings.ssh != null) }
    var approvedAction by remember { mutableStateOf<LinuxCenterAction?>(null) }
    var sshEditor by remember { mutableStateOf<LinuxSshProfile?>(null) }
    var addingSsh by remember { mutableStateOf(false) }
    var hostProbe by remember { mutableStateOf<LinuxHostProbe?>(null) }
    var mcpEditor by remember { mutableStateOf<LocalMcpProfile?>(null) }
    var addingMcp by remember { mutableStateOf(false) }
    var serial by remember { mutableStateOf(false) }
    var log by remember { mutableStateOf<String?>(null) }
    var snapshots by remember { mutableStateOf<List<String>?>(null) }
    var snapshotName by remember { mutableStateOf("") }

    fun perform(task: suspend () -> String) {
        if (pageBusy || environment.imageDownload.value.busy || !loaded) return
        pageBusy = true
        notice = ""
        operation = scope.launch {
            try {
                notice = task()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                notice = when {
                    failure is LinuxForegroundRequired -> ui.getString(R.string.lin_needs_foreground)
                    failure is dev.noema.linux.LinuxIdleSettingsUnavailable -> ui.getString(R.string.lin_idle_save_failed)
                    failure is LinuxReadLimitExceeded -> ui.getString(R.string.lin_input_limit)
                    failure is dev.noema.linux.LinuxTransportException && failure.failure == dev.noema.linux.LinuxTransportFailure.NoIpv4Dns ->
                        ui.getString(R.string.lin_dns)
                    else -> failure.message?.encodeToByteArray()?.linuxSummary(400) ?: ui.getString(R.string.full_operation_did_not_complete)
                }
            } finally {
                pageBusy = false
            }
        }
    }
    fun confirm(title: String, detail: String, task: suspend () -> String) {
        approvedAction = LinuxCenterAction(title, detail) { perform(task) }
    }
    val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) confirm(ui.getString(R.string.full_install_alpine_image), ui.getString(R.string.full_verify_the_archive_manifest_sha_256_and_architecture_before)) {
            val image = environment.visibleOperation { environment.vm.importImage(uri) }
            environment.update { it }
            ui.getString(R.string.full_alpine_verified, image.version, image.id.take(12))
        }
    }
    val target = environment.target(settings)
    val activeBackendShown = showingSsh == !target.builtIn

    SettingsPage(ui.getString(R.string.full_linux_environment), onBack) {
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        Column(verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Medium)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                if (showingSsh) OutlinedButton(enabled = loaded && !busy, onClick = {
                    showingSsh = false
                    perform { environment.update { it.copy(activeProfileId = null) }; ui.getString(R.string.full_switched_to_the_built_in_alpine_vm) }
                }) { Text(ui.getString(R.string.full_built_in_alpine_vm)) }
                else Button(onClick = {}, enabled = false) { Text(ui.getString(R.string.full_built_in_alpine_vm)) }
                if (showingSsh) Button(onClick = {}, enabled = false) { Text(ui.getString(R.string.full_external_linux_ssh)) }
                else OutlinedButton(enabled = loaded && !busy, onClick = {
                    showingSsh = true
                    settings.profiles.firstOrNull { it.fingerprint != null }?.let { profile ->
                        perform { environment.update { it.copy(activeProfileId = profile.id) }; ui.getString(R.string.full_profile_changed, profile.title) }
                    }
                }) { Text(ui.getString(R.string.full_external_linux_ssh)) }
            }
            dev.noema.design.NoemaSettingsGroup(ui.getString(R.string.full_connect)) {
                dev.noema.design.NoemaSettingsRow(title = target.label, subtitle = target.endpoint) {
                    dev.noema.design.StatusPill(if (target.builtIn) ui.getString(R.string.full_built_in) else "SSH", dev.noema.design.StatusTone.Active)
                }
            }
            if (activeBackendShown) LinuxHumanTerminal(environment, settings, !busy && loaded)
            if (storageError) Text(ui.getString(R.string.full_could_not_read_the_linux_configuration_save_your_settings), color = NoemaColors.Danger)
            val downloadMessage = download.label?.let { ui.getString(it, *download.arguments.toTypedArray()) }.orEmpty()
            val feedback = if (download.busy) downloadMessage else notice.ifBlank { downloadMessage }
            if (feedback.isNotBlank()) Text(feedback, style = NoemaTypography.BodySmall)
            if (busy) TextButton(onClick = {
                if (download.busy) environment.cancelImageDownload() else operation?.cancel()
            }) { Text(ui.getString(R.string.full_cancel_current_operation)) }

            if (!showingSsh) {
                LinuxVmPanel(status, settings, loaded && !busy,
                    onDownload = {
                        approvedAction = LinuxCenterAction(ui.getString(R.string.full_download_alpine_image),
                            ui.getString(R.string.full_download_image, settings.imageReleaseTag)) {
                            notice = ""
                            environment.startImageDownload()
                        }
                    },
                    onImport = { import.launch(arrayOf("*/*")) },
                    onStart = { perform { environment.startVm(); ui.getString(R.string.full_built_in_vm_ready) } },
                    onStop = { perform { environment.vm.stop(); ui.getString(R.string.full_built_in_vm_stopped) } },
                    onReset = {
                        confirm(ui.getString(R.string.full_reset_alpine_environment), ui.getString(R.string.full_erase_the_overlay_disk_installed_packages_files_and_disk)) {
                            environment.visibleOperation { environment.vm.reset() }
                            environment.update { it }
                            ui.getString(R.string.full_alpine_overlay_disk_reset)
                        }
                    },
                    onConfigure = { memory, cpus -> perform {
                        environment.visibleOperation { environment.vm.configure(memory, cpus) }
                        environment.update { it }
                        ui.getString(R.string.full_vm_resources_saved)
                    } },
                    onImageTag = { tag -> perform { environment.update { it.copy(imageReleaseTag = tag) }; ui.getString(R.string.full_image_release_tag_selected) } },
                    onIdle = { minutes -> perform { environment.visibleOperation { environment.vm.configureIdle(minutes) }; ui.getString(R.string.full_idle_timeout_saved) } },
                    onNetwork = { allowed -> perform {
                        environment.update { it.copy(allowVmNetwork = allowed) }; ui.getString(R.string.full_network_settings_saved)
                    } },
                    onOffline = { allowed ->
                        if (allowed) confirm(ui.getString(R.string.full_allow_offline_commands_without_individual_confirmation),
                            ui.getString(R.string.full_the_offline_vm_can_use_the_workspace_selected_for)) {
                            environment.update { it.copy(allowOfflineExecution = true) }
                            ui.getString(R.string.full_offline_commands_authorized)
                        } else perform {
                            environment.update { it.copy(allowOfflineExecution = false) }
                            ui.getString(R.string.full_individual_confirmation_restored_for_offline_commands)
                        }
                    },
                    onLog = { serial = true },
                    onSnapshots = { perform {
                        snapshots = environment.visibleOperation { environment.vm.snapshots() }
                        ui.getString(R.string.full_read_disk_snapshots_for_this_image)
                    } },
                    onTest = { command ->
                        val config = settings
                        confirm(ui.getString(R.string.full_run_offline_test), ui.getString(R.string.full_offline_command, command)) {
                            check(config.ssh == null) { ui.getString(R.string.full_switch_to_the_built_in_vm_first) }
                            val result = environment.withGuest(config, false) { guest ->
                                guest.exec("exec bash -c " + linuxQuote(command), 30)
                            }
                            result.consoleDisplay(ui)
                        }
                    })
            } else {
                Text(ui.getString(R.string.full_ssh_profiles), style = NoemaTypography.Title)
                for (profile in settings.profiles) {
                    OutlinedCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(NoemaSpacing.Medium), verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                            Text(profile.title, style = NoemaTypography.Body)
                            Text("${profile.user} · ${profile.binding.origin}", style = NoemaTypography.BodySmall)
                            Text(profile.fingerprint ?: ui.getString(R.string.full_host_public_key_has_not_been_pinned), style = NoemaTypography.Hash)
                            LinuxSshCredentialEditor(app, profile, onChange = {
                                scope.launch { environment.credentialsChanged() }
                            })
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                                TextButton(enabled = !busy && settings.activeProfileId != profile.id && profile.fingerprint != null,
                                    onClick = {
                                        perform { environment.update { it.copy(activeProfileId = profile.id) }; ui.getString(R.string.full_profile_changed, profile.title) }
                                    }) { Text(ui.getString(R.string.full_use_this_profile)) }
                                TextButton(enabled = !busy, onClick = { perform {
                                    val probe = environment.probeHost(profile)
                                    if (profile.fingerprint == null) hostProbe = probe
                                    ui.getString(R.string.full_host_key_read, probe.key.algorithm)
                                } }) { Text(ui.getString(R.string.full_verify_fingerprint)) }
                                TextButton(enabled = !busy && profile.fingerprint != null, onClick = {
                                    confirm(ui.getString(R.string.full_test_ssh_connection), ui.getString(R.string.full_test_host, profile.user, profile.binding.origin)) {
                                        environment.testConnection(profile).consoleDisplay(ui)
                                    }
                                }) { Text(ui.getString(R.string.full_test_connection)) }
                                TextButton(enabled = !busy, onClick = { sshEditor = profile }) { Text(ui.getString(R.string.full_edit)) }
                                TextButton(enabled = !busy, onClick = {
                                    confirm(ui.getString(R.string.full_delete_ssh_profile), ui.getString(R.string.full_delete_profile_data, profile.title)) {
                                        environment.removeProfile(profile)
                                        ui.getString(R.string.full_ssh_profile_deleted)
                                    }
                                }) { Text(ui.getString(R.string.full_delete)) }
                            }
                        }
                    }
                }
                OutlinedButton(enabled = loaded && !busy, onClick = { addingSsh = true }) { Text(ui.getString(R.string.full_add_ssh_profile)) }
            }

            HorizontalDivider()
            Text(ui.getString(R.string.full_local_stdio_mcp_servers), style = NoemaTypography.Title)
            if (!activeBackendShown) Text(ui.getString(R.string.full_select_an_ssh_profile_to_manage_its_servers), style = NoemaTypography.BodySmall)
            else {
                val current = settings.servers.filter { it.backendId == target.id }
                for (server in current) {
                    val state = mcpStatus[server.id]
                    OutlinedCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(NoemaSpacing.Medium), verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                            Text(server.title, style = NoemaTypography.Body)
                            Text(server.command, style = NoemaTypography.Hash, maxLines = 4)
                            if (state?.protocol != null) Text(ui.getString(R.string.full_mcp_protocol, state.protocol.orEmpty(), state.tools.size))
                            state?.tools?.takeIf(List<String>::isNotEmpty)?.let { Text(it.joinToString("\n"), style = NoemaTypography.BodySmall) }
                            state?.error?.let { Text(it, color = NoemaColors.Danger) }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                                TextButton(enabled = !busy && environment.usable() && settings.permitsNetwork(server.network), onClick = {
                                    confirm(ui.getString(R.string.full_start_and_detect_mcp_server),
                                        linuxTargetSummary(environment.strings, target, server.network, null) + "\n\n" + server.command) {
                                        mcp.probe(server)
                                        ui.getString(R.string.full_mcp_tool_list_refreshed)
                                    }
                                }) { Text(ui.getString(R.string.full_detect)) }
                                TextButton(enabled = !state?.stderr.isNullOrBlank(), onClick = { log = state?.stderr }) { Text(ui.getString(R.string.full_view_stderr)) }
                                TextButton(enabled = !busy, onClick = { mcpEditor = server }) { Text(ui.getString(R.string.full_edit)) }
                                TextButton(enabled = !busy, onClick = {
                                    confirm(ui.getString(R.string.full_delete_mcp_configuration), server.title) { mcp.remove(server); ui.getString(R.string.full_mcp_configuration_deleted) }
                                }) { Text(ui.getString(R.string.full_delete)) }
                            }
                        }
                    }
                }
                OutlinedButton(enabled = !busy && loaded, onClick = { addingMcp = true }) { Text(ui.getString(R.string.full_add_stdio_mcp_server)) }
            }
        }
    }

    approvedAction?.let { item ->
        TrustedAlertDialog(challenge = item, onInvalidated = { approvedAction = null }, title = { Text(item.title) },
            text = { Text(item.detail, Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) },
            confirmButton = { trusted ->
                TextButton(onClick = { trusted.approve { approvedAction = null; item.perform() } }) { Text(ui.getString(R.string.full_confirm)) }
            },
            dismissButton = { trusted -> TextButton(onClick = trusted::invalidate) { Text(ui.getString(R.string.full_cancel)) } })
    }
    hostProbe?.let { probe ->
        TrustedAlertDialog(challenge = probe, onInvalidated = { hostProbe = null }, title = { Text(ui.getString(R.string.full_pin_ssh_host_fingerprint)) },
            text = {
                Text(ui.getString(R.string.full_pin_check, probe.profile.binding.origin, probe.key.algorithm, probe.key.fingerprint))
            },
            confirmButton = { trusted ->
                TextButton(onClick = { trusted.approve {
                    hostProbe = null
                    perform { environment.trustHost(probe); ui.getString(R.string.full_host_public_key_pinned) }
                } }) { Text(ui.getString(R.string.full_fingerprints_match_pin_key)) }
            },
            dismissButton = { trusted -> TextButton(onClick = trusted::invalidate) { Text(ui.getString(R.string.full_cancel)) } })
    }
    if (sshEditor != null || addingSsh) LinuxSshProfileDialog(
        sshEditor, onCancel = { sshEditor = null; addingSsh = false },
        onSave = { profile ->
            sshEditor = null
            addingSsh = false
            perform { environment.saveProfile(profile); ui.getString(R.string.full_ssh_profile_saved) }
        })
    if (mcpEditor != null || addingMcp) LocalMcpProfileDialog(
        mcpEditor, target.id, allowNetwork = target.builtIn,
        onCancel = { mcpEditor = null; addingMcp = false },
        onSave = { profile ->
            mcpEditor = null
            addingMcp = false
            perform { mcp.save(profile); ui.getString(R.string.full_mcp_configuration_saved_detect_the_server_to_enable_it) }
        })
    if (serial) {
        var output by remember { mutableStateOf(environment.vm.serialLog()) }
        androidx.compose.runtime.LaunchedEffect(Unit) {
            while (true) { output = environment.vm.serialLog(); kotlinx.coroutines.delay(400) }
        }
        AlertDialog(onDismissRequest = { serial = false }, title = { Text(ui.getString(R.string.full_live_serial_log)) },
            text = { Text(output.takeLast(16_384).ifBlank { ui.getString(R.string.full_waiting_for_serial_output) }, Modifier.heightIn(max = 420.dp)
                .verticalScroll(rememberScrollState()), style = NoemaTypography.Code) },
            confirmButton = { TextButton(onClick = { serial = false }) { Text(ui.getString(R.string.full_close)) } })
    }
    log?.let { output ->
        AlertDialog(onDismissRequest = { log = null }, title = { Text(ui.getString(R.string.full_diagnostics)) },
            text = { Text(output, Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), style = NoemaTypography.Code) },
            confirmButton = { TextButton(onClick = { log = null }) { Text(ui.getString(R.string.full_close)) } })
    }
    snapshots?.let { items ->
        AlertDialog(onDismissRequest = { snapshots = null }, title = { Text(ui.getString(R.string.full_disk_snapshots)) },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    for (item in items) Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(item, Modifier.weight(1f))
                        TextButton(onClick = {
                            snapshots = null
                            confirm(ui.getString(R.string.full_restore_disk_snapshot), ui.getString(R.string.full_restore_confirm, item)) {
                                environment.visibleOperation { environment.vm.restoreSnapshot(item) }
                                environment.update { it }
                                ui.getString(R.string.full_snapshot_restored, item)
                            }
                        }) { Text(ui.getString(R.string.full_restore)) }
                    }
                    OutlinedTextField(snapshotName, { snapshotName = it.take(48) },
                        label = { Text(ui.getString(R.string.full_new_snapshot_name)) }, singleLine = true)
                }
            },
            confirmButton = { TextButton(enabled = snapshotName.isNotBlank() && status.phase == LinuxVmPhase.READY, onClick = {
                val name = snapshotName
                snapshots = null
                perform {
                    environment.visibleOperation { environment.vm.snapshot(name) }
                    ui.getString(R.string.full_snapshot_created, name)
                }
            }) { Text(ui.getString(R.string.full_create)) } },
            dismissButton = { TextButton(onClick = { snapshots = null }) { Text(ui.getString(R.string.full_close)) } },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LinuxVmPanel(
    status: LinuxVmStatus, settings: LinuxSettings, enabled: Boolean,
    onDownload: () -> Unit, onImport: () -> Unit, onStart: () -> Unit, onStop: () -> Unit, onReset: () -> Unit,
    onConfigure: (Int, Int) -> Unit, onImageTag: (String) -> Unit, onIdle: (Int) -> Unit, onNetwork: (Boolean) -> Unit, onOffline: (Boolean) -> Unit,
    onLog: () -> Unit, onSnapshots: () -> Unit, onTest: (String) -> Unit,
) {
    val ui = androidx.compose.ui.platform.LocalResources.current
    val ready = status.phase in setOf(LinuxVmPhase.READY, LinuxVmPhase.STANDBY)
    var imageTag by remember(settings.imageReleaseTag) { mutableStateOf(settings.imageReleaseTag) }
    val stopped = status.phase == LinuxVmPhase.STOPPED || status.phase == LinuxVmPhase.FAILED
    var memory by remember(status.memoryMiB) { mutableStateOf(status.memoryMiB.toString()) }
    var cpus by remember(status.cores) { mutableStateOf(status.cores.toString()) }
    var command by remember { mutableStateOf("uname -m && python3 --version") }
    OutlinedTextField(imageTag, { imageTag = it.take(64) }, label = { Text(ui.getString(R.string.full_github_image_release_tag)) }, singleLine = true)
    dev.noema.design.NoemaAction(ui.getString(R.string.full_save_image_tag), { onImageTag(imageTag) },
        enabled = enabled && validLinuxImageTag(imageTag) && imageTag != settings.imageReleaseTag)
    Text(if (status.runtimeAvailable) "QEMU · arm64-v8a" else ui.getString(R.string.full_the_arm64_qemu_engine_is_unavailable_on_this_device),
        style = NoemaTypography.BodySmall)
    Text(status.image?.let { "Alpine ${it.version} · ${it.id.take(12)}" } ?: ui.getString(R.string.full_alpine_image_is_not_installed),
        style = NoemaTypography.BodySmall)
    if (status.image?.hasRetiredSystemDisk == true) {
        Text(ui.getString(R.string.full_linux_isolated_disk_upgrade), style = NoemaTypography.BodySmall)
    }
    Text(when (status.phase) {
        LinuxVmPhase.STOPPED -> ui.getString(R.string.full_stopped)
        LinuxVmPhase.STARTING -> ui.getString(R.string.full_starting)
        LinuxVmPhase.READY -> if (status.sharedWorkspaceMounted) ui.getString(R.string.full_ready_9p_workspace) else ui.getString(R.string.full_ready_sftp_workspace)
        LinuxVmPhase.STANDBY -> ui.getString(R.string.full_suspended)
        LinuxVmPhase.FAILED -> ui.getString(R.string.full_startup_failed)
    } + if (status.networkEnabled) ui.getString(R.string.full_nat_enabled) else ui.getString(R.string.full_nat_disconnected), style = NoemaTypography.BodySmall)
    status.detail?.let { Text(it, style = NoemaTypography.BodySmall) }
    Text(ui.getString(R.string.full_suspend_after_30_idle_seconds_and_power_off_after), style = NoemaTypography.BodySmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        for (minutes in listOf(5, 15, 30)) dev.noema.design.NoemaAction(ui.getString(R.string.full_idle_minutes, minutes), { onIdle(minutes) },
            enabled = enabled && minutes != status.idleMinutes)
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        OutlinedButton(enabled = enabled && stopped, onClick = onDownload) { Text(ui.getString(R.string.full_verify_download)) }
        OutlinedButton(enabled = enabled && stopped, onClick = onImport) { Text(ui.getString(R.string.full_import_image)) }
        Button(enabled = enabled && (stopped || status.phase == LinuxVmPhase.STANDBY) && status.runtimeAvailable && status.image != null, onClick = onStart) { Text(ui.getString(R.string.full_start)) }
        OutlinedButton(enabled = !stopped, onClick = onStop) { Text(ui.getString(R.string.full_stop)) }
        OutlinedButton(enabled = enabled && status.image != null, onClick = onReset) { Text(ui.getString(R.string.full_reset)) }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        OutlinedTextField(memory, { memory = it.filter(Char::isDigit).take(4) }, Modifier.weight(1f),
            label = { Text(ui.getString(R.string.full_memory_mib)) }, singleLine = true, enabled = enabled && stopped)
        OutlinedTextField(cpus, { cpus = it.filter(Char::isDigit).take(1) }, Modifier.weight(1f),
            label = { Text(ui.getString(R.string.full_cpu_cores)) }, singleLine = true, enabled = enabled && stopped)
    }
    val mem = memory.toIntOrNull()
    val cpu = cpus.toIntOrNull()
    TextButton(enabled = enabled && stopped && mem != null && mem in 512..4096 && cpu != null && cpu in 1..4,
        onClick = { onConfigure(requireNotNull(mem), requireNotNull(cpu)) }) { Text(ui.getString(R.string.full_save_resource_settings)) }
    LinuxToggle(ui.getString(R.string.full_allow_nat_after_confirmation), settings.allowVmNetwork, enabled, onNetwork)
    LinuxToggle(ui.getString(R.string.full_allow_offline_linux_commands_without_individual_confirmation), settings.allowOfflineExecution, enabled, onOffline)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        TextButton(onClick = onLog) { Text(ui.getString(R.string.full_view_serial_log)) }
        TextButton(enabled = enabled && status.image != null, onClick = onSnapshots) { Text(ui.getString(R.string.full_disk_snapshots)) }
    }
    OutlinedTextField(command, { command = it.take(4096) }, Modifier.fillMaxWidth(),
        label = { Text(ui.getString(R.string.full_offline_test_command)) }, maxLines = 4)
    OutlinedButton(enabled = enabled && (ready || status.runtimeAvailable && status.image != null) &&
        command.isNotBlank() && '\u0000' !in command, onClick = { onTest(command) }) { Text(ui.getString(R.string.full_run_test)) }
}

@Composable
private fun LinuxToggle(label: String, enabled: Boolean, editable: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = NoemaTypography.BodySmall)
        Switch(checked = enabled, onCheckedChange = change, enabled = editable)
    }
}

@Composable
private fun LinuxSshProfileDialog(original: LinuxSshProfile?, onCancel: () -> Unit, onSave: (LinuxSshProfile) -> Unit) {
    val ui = androidx.compose.ui.platform.LocalResources.current
    var title by remember { mutableStateOf(original?.title.orEmpty()) }
    var host by remember { mutableStateOf(original?.host.orEmpty()) }
    var port by remember { mutableStateOf(original?.port?.toString() ?: "22") }
    var user by remember { mutableStateOf(original?.user.orEmpty()) }
    val id = remember { original?.id ?: linuxConfigurationId() }
    val value = runCatching { LinuxSshProfile(id, title.trim(), host.trim(), requireNotNull(port.toIntOrNull()), user.trim()) }.getOrNull()
    AlertDialog(onDismissRequest = onCancel, title = { Text(ui.getString(R.string.full_ssh_profiles)) }, text = {
        Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
            OutlinedTextField(title, { title = it.take(48) }, label = { Text(ui.getString(R.string.full_name)) }, singleLine = true)
            OutlinedTextField(host, { host = it.take(253) }, label = { Text(ui.getString(R.string.full_hostname_or_ip)) }, singleLine = true)
            OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) }, label = { Text(ui.getString(R.string.full_port)) }, singleLine = true)
            OutlinedTextField(user, { user = it.take(64) }, label = { Text(ui.getString(R.string.full_username)) }, singleLine = true)
        }
    }, confirmButton = { TextButton(enabled = value != null, onClick = { value?.let(onSave) }) { Text(ui.getString(R.string.full_save)) } },
        dismissButton = { TextButton(onClick = onCancel) { Text(ui.getString(R.string.full_cancel)) } })
}

@Composable
private fun LocalMcpProfileDialog(
    original: LocalMcpProfile?, backendId: String, allowNetwork: Boolean, onCancel: () -> Unit, onSave: (LocalMcpProfile) -> Unit,
) {
    val ui = androidx.compose.ui.platform.LocalResources.current
    var name by remember { mutableStateOf(original?.title.orEmpty()) }
    var command by remember { mutableStateOf(original?.command.orEmpty()) }
    var network by remember { mutableStateOf(original?.network == true) }
    val id = remember { original?.id ?: linuxConfigurationId() }
    val value = runCatching { LocalMcpProfile(id, name.trim(), backendId, command.trim(), allowNetwork && network) }.getOrNull()
    AlertDialog(onDismissRequest = onCancel, title = { Text(ui.getString(R.string.full_stdio_mcp_configuration)) }, text = {
        Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
            OutlinedTextField(name, { name = it.take(48) }, label = { Text(ui.getString(R.string.full_server_name)) }, singleLine = true)
            OutlinedTextField(command, { command = it.take(4096) }, label = { Text(ui.getString(R.string.full_linux_launch_command)) }, maxLines = 8)
            if (allowNetwork) LinuxToggle(ui.getString(R.string.full_request_nat_for_startup_and_calls), network, true) { network = it }
        }
    }, confirmButton = { TextButton(enabled = value != null, onClick = { value?.let(onSave) }) { Text(ui.getString(R.string.full_save)) } },
        dismissButton = { TextButton(onClick = onCancel) { Text(ui.getString(R.string.full_cancel)) } })
}

private fun LinuxExecResult.consoleDisplay(ui: android.content.res.Resources) =
    ui.getString(R.string.full_exit_status, exitCode) + stdout.linuxSummary(2400) + "\nstderr\n" + stderr.linuxSummary(1200)
