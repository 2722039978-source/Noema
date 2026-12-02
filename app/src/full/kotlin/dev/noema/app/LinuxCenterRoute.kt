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
                notice = failure.message?.encodeToByteArray()?.linuxSummary(400) ?: "操作未完成"
            } finally {
                pageBusy = false
            }
        }
    }
    fun confirm(title: String, detail: String, task: suspend () -> String) {
        approvedAction = LinuxCenterAction(title, detail) { perform(task) }
    }
    val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) confirm("安装 Alpine 镜像", "核验选定归档的清单、SHA-256 与架构后启用该镜像。") {
            val image = environment.visibleOperation { environment.vm.importImage(uri) }
            environment.update { it }
            "已校验 Alpine ${image.version} · ${image.id.take(12)}"
        }
    }
    val target = environment.target(settings)
    val activeBackendShown = showingSsh == !target.builtIn

    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = NoemaSpacing.Medium),
            verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("返回") }
            Text("Linux 环境", style = NoemaTypography.Title)
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(NoemaSpacing.Medium),
            verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Medium)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                if (showingSsh) OutlinedButton(enabled = loaded && !busy, onClick = {
                    showingSsh = false
                    perform { environment.update { it.copy(activeProfileId = null) }; "已切换到内置 Alpine 虚拟机" }
                }) { Text("内置 Alpine 虚拟机") }
                else Button(onClick = {}, enabled = false) { Text("内置 Alpine 虚拟机") }
                if (showingSsh) Button(onClick = {}, enabled = false) { Text("外部 Linux (SSH)") }
                else OutlinedButton(enabled = loaded && !busy, onClick = {
                    showingSsh = true
                    settings.profiles.firstOrNull { it.fingerprint != null }?.let { profile ->
                        perform { environment.update { it.copy(activeProfileId = profile.id) }; "已切换到 ${profile.title}" }
                    }
                }) { Text("外部 Linux (SSH)") }
            }
            Text("当前执行环境 ${target.label}", style = NoemaTypography.BodySmall)
            if (storageError) Text("无法读取 Linux 环境配置。请在此页重新保存配置。", color = NoemaColors.Danger)
            val feedback = if (download.busy) download.message else notice.ifBlank { download.message }
            if (feedback.isNotBlank()) Text(feedback, style = NoemaTypography.BodySmall)
            if (busy) TextButton(onClick = {
                if (download.busy) environment.cancelImageDownload() else operation?.cancel()
            }) { Text("取消当前操作") }

            if (!showingSsh) {
                LinuxVmPanel(status, settings, loaded && !busy,
                    onDownload = {
                        approvedAction = LinuxCenterAction("下载 Alpine 镜像",
                            "沿用 Noema $LinuxImageReleaseTag 已验签的 Alpine 镜像。从 GitHub 下载后核对发布摘要。") {
                            notice = ""
                            environment.startImageDownload()
                        }
                    },
                    onImport = { import.launch(arrayOf("*/*")) },
                    onStart = { perform { environment.startVm(); "内置虚拟机已就绪" } },
                    onStop = { perform { environment.vm.stop(); "内置虚拟机已停止" } },
                    onReset = {
                        confirm("重置 Alpine 环境", "清除当前镜像的覆盖盘、已安装的软件包、文件和磁盘快照。") {
                            environment.visibleOperation { environment.vm.reset() }
                            environment.update { it }
                            "已重置 Alpine 覆盖盘"
                        }
                    },
                    onConfigure = { memory, cpus -> perform {
                        environment.visibleOperation { environment.vm.configure(memory, cpus) }
                        environment.update { it }
                        "已保存虚拟机资源设置"
                    } },
                    onNetwork = { allowed -> perform {
                        environment.update { it.copy(allowVmNetwork = allowed) }; "已保存联网设置"
                    } },
                    onOffline = { allowed ->
                        if (allowed) confirm("允许离线命令免逐次确认",
                            "当前会话选定的工作区可以交给离线 VM 执行，受版本和 SHA-256 回写约束。联网与装包仍需逐次确认。") {
                            environment.update { it.copy(allowOfflineExecution = true) }
                            "已允许离线命令免逐次确认"
                        } else perform {
                            environment.update { it.copy(allowOfflineExecution = false) }
                            "已恢复离线命令逐次确认"
                        }
                    },
                    onLog = { log = environment.vm.serialLog().ifBlank { "当前没有串口记录" } },
                    onSnapshots = { perform {
                        snapshots = environment.visibleOperation { environment.vm.snapshots() }
                        "已读取当前镜像的磁盘快照"
                    } },
                    onTest = { command ->
                        val config = settings
                        confirm("执行离线测试", "内置虚拟机 · 工作区不随测试同步\n\n$command") {
                            check(config.ssh == null) { "请切换到内置虚拟机" }
                            val result = environment.withGuest(config, false) { guest ->
                                guest.exec("exec bash -c " + linuxQuote(command), 30)
                            }
                            result.consoleDisplay()
                        }
                    })
            } else {
                Text("SSH 配置", style = NoemaTypography.Title)
                for (profile in settings.profiles) {
                    OutlinedCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(NoemaSpacing.Medium), verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                            Text(profile.title, style = NoemaTypography.Body)
                            Text("${profile.user} · ${profile.binding.origin}", style = NoemaTypography.BodySmall)
                            Text(profile.fingerprint ?: "尚未固定主机公钥", style = NoemaTypography.Hash)
                            LinuxSshCredentialEditor(app, profile, onChange = {
                                scope.launch { environment.credentialsChanged() }
                            })
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                                TextButton(enabled = !busy && settings.activeProfileId != profile.id && profile.fingerprint != null,
                                    onClick = {
                                        perform { environment.update { it.copy(activeProfileId = profile.id) }; "已切换到 ${profile.title}" }
                                    }) { Text("使用此配置") }
                                TextButton(enabled = !busy, onClick = { perform {
                                    val probe = environment.probeHost(profile)
                                    if (profile.fingerprint == null) hostProbe = probe
                                    "已读取 ${probe.key.algorithm} 主机公钥"
                                } }) { Text("核验指纹") }
                                TextButton(enabled = !busy && profile.fingerprint != null, onClick = {
                                    confirm("测试 SSH 连接", "${profile.user} · ${profile.binding.origin}\n核验公钥后发送该配置的认证凭据。") {
                                        environment.testConnection(profile).consoleDisplay()
                                    }
                                }) { Text("测试连接") }
                                TextButton(enabled = !busy, onClick = { sshEditor = profile }) { Text("编辑") }
                                TextButton(enabled = !busy, onClick = {
                                    confirm("删除 SSH 配置", "${profile.title} 的已保存凭据和关联 MCP 配置会一并删除。") {
                                        environment.removeProfile(profile)
                                        "已删除 SSH 配置"
                                    }
                                }) { Text("删除") }
                            }
                        }
                    }
                }
                OutlinedButton(enabled = loaded && !busy, onClick = { addingSsh = true }) { Text("添加 SSH 配置") }
            }

            HorizontalDivider()
            Text("本地 stdio MCP Server", style = NoemaTypography.Title)
            if (!activeBackendShown) Text("选择一个 SSH 配置后管理该后端的 Server。", style = NoemaTypography.BodySmall)
            else {
                val current = settings.servers.filter { it.backendId == target.id }
                for (server in current) {
                    val state = mcpStatus[server.id]
                    OutlinedCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(NoemaSpacing.Medium), verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                            Text(server.title, style = NoemaTypography.Body)
                            Text(server.command, style = NoemaTypography.Hash, maxLines = 4)
                            if (state?.protocol != null) Text("协议 ${state.protocol} · ${state.tools.size} 个工具")
                            state?.tools?.takeIf(List<String>::isNotEmpty)?.let { Text(it.joinToString("\n"), style = NoemaTypography.BodySmall) }
                            state?.error?.let { Text(it, color = NoemaColors.Danger) }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                                TextButton(enabled = !busy && environment.usable() && settings.permitsNetwork(server.network), onClick = {
                                    confirm("启动并探测 MCP Server",
                                        linuxTargetSummary(target, server.network, null) + "\n\n" + server.command) {
                                        mcp.probe(server)
                                        "已更新 MCP 工具列表"
                                    }
                                }) { Text("探测") }
                                TextButton(enabled = !state?.stderr.isNullOrBlank(), onClick = { log = state?.stderr }) { Text("查看 stderr") }
                                TextButton(enabled = !busy, onClick = { mcpEditor = server }) { Text("编辑") }
                                TextButton(enabled = !busy, onClick = {
                                    confirm("删除 MCP 配置", server.title) { mcp.remove(server); "已删除 MCP 配置" }
                                }) { Text("删除") }
                            }
                        }
                    }
                }
                OutlinedButton(enabled = !busy && loaded, onClick = { addingMcp = true }) { Text("添加 stdio MCP Server") }
            }
        }
    }

    approvedAction?.let { item ->
        TrustedAlertDialog(challenge = item, onInvalidated = { approvedAction = null }, title = { Text(item.title) },
            text = { Text(item.detail, Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) },
            confirmButton = { trusted ->
                TextButton(onClick = { trusted.approve { approvedAction = null; item.perform() } }) { Text("确认") }
            },
            dismissButton = { trusted -> TextButton(onClick = trusted::invalidate) { Text("取消") } })
    }
    hostProbe?.let { probe ->
        TrustedAlertDialog(challenge = probe, onInvalidated = { hostProbe = null }, title = { Text("首次固定 SSH 主机指纹") },
            text = {
                Text("${probe.profile.binding.origin}\n\n${probe.key.algorithm}\n${probe.key.fingerprint}\n\n请与该主机公布的公钥指纹比对。")
            },
            confirmButton = { trusted ->
                TextButton(onClick = { trusted.approve {
                    hostProbe = null
                    perform { environment.trustHost(probe); "已固定主机公钥" }
                } }) { Text("比对一致，固定指纹") }
            },
            dismissButton = { trusted -> TextButton(onClick = trusted::invalidate) { Text("取消") } })
    }
    if (sshEditor != null || addingSsh) LinuxSshProfileDialog(
        sshEditor, onCancel = { sshEditor = null; addingSsh = false },
        onSave = { profile ->
            sshEditor = null
            addingSsh = false
            perform { environment.saveProfile(profile); "已保存 SSH 配置" }
        })
    if (mcpEditor != null || addingMcp) LocalMcpProfileDialog(
        mcpEditor, target.id, allowNetwork = target.builtIn,
        onCancel = { mcpEditor = null; addingMcp = false },
        onSave = { profile ->
            mcpEditor = null
            addingMcp = false
            perform { mcp.save(profile); "已保存 MCP 配置，探测后可用" }
        })
    log?.let { output ->
        AlertDialog(onDismissRequest = { log = null }, title = { Text("运行诊断") },
            text = { Text(output, Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), fontFamily = FontFamily.Monospace) },
            confirmButton = { TextButton(onClick = { log = null }) { Text("关闭") } })
    }
    snapshots?.let { items ->
        AlertDialog(onDismissRequest = { snapshots = null }, title = { Text("磁盘快照") },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    for (item in items) Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(item, Modifier.weight(1f))
                        TextButton(onClick = {
                            snapshots = null
                            confirm("恢复磁盘快照", "停止 VM 并恢复到快照 $item。") {
                                environment.visibleOperation { environment.vm.restoreSnapshot(item) }
                                environment.update { it }
                                "已恢复快照 $item"
                            }
                        }) { Text("恢复") }
                    }
                    OutlinedTextField(snapshotName, { snapshotName = it.take(48) },
                        label = { Text("新快照名称") }, singleLine = true)
                }
            },
            confirmButton = { TextButton(enabled = snapshotName.isNotBlank() && status.phase == LinuxVmPhase.READY, onClick = {
                val name = snapshotName
                snapshots = null
                perform {
                    environment.visibleOperation { environment.vm.snapshot(name) }
                    "已创建磁盘快照 $name"
                }
            }) { Text("创建") } },
            dismissButton = { TextButton(onClick = { snapshots = null }) { Text("关闭") } },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LinuxVmPanel(
    status: LinuxVmStatus, settings: LinuxSettings, enabled: Boolean,
    onDownload: () -> Unit, onImport: () -> Unit, onStart: () -> Unit, onStop: () -> Unit, onReset: () -> Unit,
    onConfigure: (Int, Int) -> Unit, onNetwork: (Boolean) -> Unit, onOffline: (Boolean) -> Unit,
    onLog: () -> Unit, onSnapshots: () -> Unit, onTest: (String) -> Unit,
) {
    val ready = status.phase == LinuxVmPhase.READY
    val stopped = status.phase == LinuxVmPhase.STOPPED || status.phase == LinuxVmPhase.FAILED
    var memory by remember(status.memoryMiB) { mutableStateOf(status.memoryMiB.toString()) }
    var cpus by remember(status.cores) { mutableStateOf(status.cores.toString()) }
    var command by remember { mutableStateOf("uname -m && python3 --version") }
    Text(if (status.runtimeAvailable) "QEMU · arm64-v8a" else "此设备或构建缺少 ARM64 QEMU 引擎",
        style = NoemaTypography.BodySmall)
    Text(status.image?.let { "Alpine ${it.version} · ${it.id.take(12)}" } ?: "未安装 Alpine 镜像",
        style = NoemaTypography.BodySmall)
    Text(when (status.phase) {
        LinuxVmPhase.STOPPED -> "已停止"
        LinuxVmPhase.STARTING -> "正在启动"
        LinuxVmPhase.READY -> if (status.sharedWorkspaceMounted) "已就绪 · 9p 工作区" else "已就绪 · SFTP 工作区"
        LinuxVmPhase.FAILED -> "启动失败"
    } + if (status.networkEnabled) " · NAT 已启用" else " · NAT 已断开", style = NoemaTypography.BodySmall)
    status.detail?.let { Text(it, style = NoemaTypography.BodySmall) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        OutlinedButton(enabled = enabled && stopped, onClick = onDownload) { Text("校验下载") }
        OutlinedButton(enabled = enabled && stopped, onClick = onImport) { Text("导入镜像") }
        Button(enabled = enabled && stopped && status.runtimeAvailable && status.image != null, onClick = onStart) { Text("启动") }
        OutlinedButton(enabled = !stopped, onClick = onStop) { Text("停止") }
        OutlinedButton(enabled = enabled && status.image != null, onClick = onReset) { Text("重置") }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        OutlinedTextField(memory, { memory = it.filter(Char::isDigit).take(4) }, Modifier.weight(1f),
            label = { Text("内存 MiB") }, singleLine = true, enabled = enabled && stopped)
        OutlinedTextField(cpus, { cpus = it.filter(Char::isDigit).take(1) }, Modifier.weight(1f),
            label = { Text("CPU 核数") }, singleLine = true, enabled = enabled && stopped)
    }
    val mem = memory.toIntOrNull()
    val cpu = cpus.toIntOrNull()
    TextButton(enabled = enabled && stopped && mem != null && mem in 512..4096 && cpu != null && cpu in 1..4,
        onClick = { onConfigure(requireNotNull(mem), requireNotNull(cpu)) }) { Text("保存资源设置") }
    LinuxToggle("允许逐次确认后启用 NAT", settings.allowVmNetwork, enabled, onNetwork)
    LinuxToggle("离线 Linux 免逐次确认", settings.allowOfflineExecution, enabled, onOffline)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        TextButton(onClick = onLog) { Text("查看串口日志") }
        TextButton(enabled = enabled && status.image != null, onClick = onSnapshots) { Text("磁盘快照") }
    }
    OutlinedTextField(command, { command = it.take(4096) }, Modifier.fillMaxWidth(),
        label = { Text("离线测试命令") }, maxLines = 4)
    OutlinedButton(enabled = enabled && (ready || status.runtimeAvailable && status.image != null) &&
        command.isNotBlank() && '\u0000' !in command, onClick = { onTest(command) }) { Text("运行测试") }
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
    var title by remember { mutableStateOf(original?.title.orEmpty()) }
    var host by remember { mutableStateOf(original?.host.orEmpty()) }
    var port by remember { mutableStateOf(original?.port?.toString() ?: "22") }
    var user by remember { mutableStateOf(original?.user.orEmpty()) }
    val id = remember { original?.id ?: linuxConfigurationId() }
    val value = runCatching { LinuxSshProfile(id, title.trim(), host.trim(), requireNotNull(port.toIntOrNull()), user.trim()) }.getOrNull()
    AlertDialog(onDismissRequest = onCancel, title = { Text("SSH 配置") }, text = {
        Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
            OutlinedTextField(title, { title = it.take(48) }, label = { Text("名称") }, singleLine = true)
            OutlinedTextField(host, { host = it.take(253) }, label = { Text("主机名或 IP") }, singleLine = true)
            OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) }, label = { Text("端口") }, singleLine = true)
            OutlinedTextField(user, { user = it.take(64) }, label = { Text("用户名") }, singleLine = true)
        }
    }, confirmButton = { TextButton(enabled = value != null, onClick = { value?.let(onSave) }) { Text("保存") } },
        dismissButton = { TextButton(onClick = onCancel) { Text("取消") } })
}

@Composable
private fun LocalMcpProfileDialog(
    original: LocalMcpProfile?, backendId: String, allowNetwork: Boolean, onCancel: () -> Unit, onSave: (LocalMcpProfile) -> Unit,
) {
    var name by remember { mutableStateOf(original?.title.orEmpty()) }
    var command by remember { mutableStateOf(original?.command.orEmpty()) }
    var network by remember { mutableStateOf(original?.network == true) }
    val id = remember { original?.id ?: linuxConfigurationId() }
    val value = runCatching { LocalMcpProfile(id, name.trim(), backendId, command.trim(), allowNetwork && network) }.getOrNull()
    AlertDialog(onDismissRequest = onCancel, title = { Text("stdio MCP 配置") }, text = {
        Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
            OutlinedTextField(name, { name = it.take(48) }, label = { Text("Server 名称") }, singleLine = true)
            OutlinedTextField(command, { command = it.take(4096) }, label = { Text("Linux 启动命令") }, maxLines = 8)
            if (allowNetwork) LinuxToggle("启动和调用时申请 NAT", network, true) { network = it }
        }
    }, confirmButton = { TextButton(enabled = value != null, onClick = { value?.let(onSave) }) { Text("保存") } },
        dismissButton = { TextButton(onClick = onCancel) { Text("取消") } })
}

private fun LinuxExecResult.consoleDisplay() =
    "退出码 $exitCode\nstdout\n" + stdout.linuxSummary(2400) + "\nstderr\n" + stderr.linuxSummary(1200)
