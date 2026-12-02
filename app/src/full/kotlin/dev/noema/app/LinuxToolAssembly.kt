package dev.noema.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import dev.noema.agent.ModelDisclosure
import dev.noema.linux.LINUX_PYTHON_MAX_CODE_BYTES
import dev.noema.linux.LinuxExecArgs
import dev.noema.linux.LinuxExecResult
import dev.noema.linux.LinuxJob
import dev.noema.linux.LinuxPackagesArgs
import dev.noema.linux.LinuxPythonArgs
import dev.noema.linux.LinuxTarget
import dev.noema.linux.LinuxTransportException
import dev.noema.linux.LinuxTransportFailure
import dev.noema.linux.linuxQuote
import dev.noema.skills.CardEnvelope
import dev.noema.skills.GalleryImage
import dev.noema.skills.ModelResult
import dev.noema.skills.PayloadKind
import dev.noema.skills.PreviewKind
import dev.noema.skills.SessionScope
import dev.noema.skills.SkillEffect
import dev.noema.skills.SkillFailureCode
import dev.noema.skills.SkillKey
import dev.noema.skills.SkillResult
import dev.noema.skills.SkillTool
import dev.noema.skills.SkillUiPayload
import dev.noema.skills.ToolEffectState
import dev.noema.skills.ToolExecutionContext
import dev.noema.skills.WorkspaceContentSource
import dev.noema.skills.managedWorkspaceIsText
import dev.noema.storage.PersistentArtifactRepository
import dev.noema.storage.WorkspaceArtifactParents
import dev.noema.storage.fileCard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import java.util.UUID
import kotlin.time.TimeSource

internal data class LinuxActionPolicy(val external: Boolean, val withoutConfirmation: Boolean)

internal fun linuxActionPolicy(builtIn: Boolean, network: Boolean, install: Boolean, offlineOptIn: Boolean): LinuxActionPolicy =
    LinuxActionPolicy(external = !builtIn || network || install,
        withoutConfirmation = builtIn && !network && !install && offlineOptIn)

private class LinuxInvocation(val boundary: ExternalToolInvocation, val config: LinuxSettings) :
    kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<LinuxInvocation>
}

internal fun AppSkillRuntime.installLinux(environment: LinuxEnvironment, artifacts: PersistentArtifactRepository) {
    installLinux({ environment.settings.value }, environment::target, environment::usable,
        LinuxToolRunner(environment, artifacts)::run)
}

internal fun AppSkillRuntime.installLinux(
    settings: () -> LinuxSettings,
    target: (LinuxSettings) -> LinuxTarget,
    usable: (SessionScope.Persistent) -> Boolean,
    run: suspend (LinuxJob, ToolExecutionContext<*>) -> SkillResult,
) {
    fun policy(packages: Boolean): AppToolPolicy {
        fun network(args: JsonObject) = if (packages) args.string("action") == "install"
            else (args["network"] as? JsonPrimitive)?.booleanOrNull == true
        fun workspace(args: JsonObject, roots: Set<String>) =
            roots.singleOrNull()?.takeUnless { packages || (args["syncWorkspace"] as? JsonPrimitive)?.booleanOrNull == false }
        fun decision(args: JsonObject): LinuxActionPolicy {
            val current = settings()
            return linuxActionPolicy(current.ssh == null, network(args), packages && network(args),
                current.allowOfflineExecution)
        }
        return AppToolPolicy(
            action = "LinuxExecute",
            verifyTarget = { args, roots, owner ->
                val config = settings()
                val needsNetwork = network(args)
                if (owner !is SessionScope.Persistent || !config.permitsNetwork(needsNetwork)) null
                else linuxTargetSummary(target(config), needsNetwork, workspace(args, roots)) + "\n配置 ${config.revision}"
            },
            scopeAvailable = { it is SessionScope.Persistent && usable(it) },
            workspaceInput = ::workspace,
            sharesWithExternalDestination = { args, _ -> decision(args).external },
            allowsWithoutConfirmation = { args, _ -> decision(args).withoutConfirmation },
            disclosure = ModelDisclosure.ConfirmForRequest,
            resultPermitsOtherDestinations = true,
            showCompleteArguments = true,
            indexWhenAvailable = true,
            approvalTarget = { it.substringBeforeLast("\n配置 ") },
            externalDispatch = { invocation, operation ->
                val config = settings()
                if (!invocation.isCurrent() || !invocation.revalidate()) linuxDenied()
                else withContext(LinuxInvocation(invocation, config)) { operation() }
            },
        )
    }
    val jobPolicy = policy(packages = false)
    val kinds = setOf(PayloadKind.DeliverableFile, PayloadKind.CodeDiffSummary, PayloadKind.ImageGallery)
    install("linux", listOf(
        packSkill("linux", "linux.exec", "运行 Linux 命令", "执行 Bash、Git、curl、jq、SQLite 或编译命令",
            setOf("Linux", "终端", "bash", "git", "curl", "jq", "sqlite3", "gcc"), SkillEffect.Unknown, kinds, execSchema,
            "命令在当前 Linux 环境的工作目录执行。默认离线，联网需 network=true 和本机确认。" +
                "默认同步已选工作区，相对路径导出用 exportPaths。读取实际退出码与输出，只有本机核验的文件和回写进入结果卡片。",
            jobPolicy) { LinuxSkill(it, LinuxExecArgs.serializer(), run) },
        packSkill("linux", "linux.python", "运行 Linux Python", "执行 Python 脚本、处理数据并导出图表",
            setOf("Linux", "Python", "数据处理", "绘图", "CSV"), SkillEffect.Unknown, kinds, pythonSchema,
            "提交完整 Python 代码及可选 arguments 数组。代码通过临时文件执行。将输出写到相对路径后在 exportPaths 指定。",
            jobPolicy.copy(completeArgumentsMaxBytes = 36 * 1024)) { LinuxSkill(it, LinuxPythonArgs.serializer(), run) },
        packSkill("linux", "linux.packages", "管理 Linux 软件包", "列出或安装 Linux 系统包和 Python 包",
            setOf("Linux", "apk", "apt", "pip", "安装", "依赖"), SkillEffect.Unknown, setOf(PayloadKind.DeliverableFile),
            packageSchema, "manager=auto 检测 apk 或 apt。Python 包使用 manager=pip。" +
                "install 只接收明确的软件包名，开启联网并逐次确认。list 使用本机软件包数据库。",
            policy(packages = true)) { LinuxSkill(it, LinuxPackagesArgs.serializer(), run) },
    ))
}

internal fun linuxTargetSummary(target: LinuxTarget, network: Boolean, workspaceId: String?): String = buildString {
    append(target.label).append(" · ").append(target.endpoint)
    appendLine()
    append(when {
        !target.builtIn -> "命令将发送到此 SSH 主机。该主机可按自身网络策略出站。"
        network -> "本次启用虚拟机 NAT。程序可以向网络发出请求，并读取来宾磁盘中已有的数据。"
        else -> "本次内置虚拟机保持离线。"
    })
    appendLine()
    if (workspaceId != null) append("同步工作区 $workspaceId 的文件到执行环境。")
    else append("使用会话独立的执行目录。")
}

private class LinuxSkill<A : LinuxJob>(
    override val key: SkillKey, override val arguments: KSerializer<A>,
    private val run: suspend (LinuxJob, ToolExecutionContext<*>) -> SkillResult,
) : SkillTool<A> {
    override suspend fun execute(arguments: A, context: ToolExecutionContext<*>): SkillResult = run(arguments, context)
}

private class LinuxToolRunner(
    private val environment: LinuxEnvironment, private val artifacts: PersistentArtifactRepository,
) {
    private val bridge = LinuxWorkspaceBridge()

    suspend fun run(job: LinuxJob, context: ToolExecutionContext<*>): SkillResult = withContext(Dispatchers.IO) {
        val owner = context.scope as? SessionScope.Persistent ?: return@withContext linuxDenied()
        val invocation = currentCoroutineContext()[LinuxInvocation] ?: return@withContext linuxDenied()
        val boundary = invocation.boundary
        if (boundary.context != context || !boundary.isCurrent()) return@withContext linuxDenied()
        var executed = false
        var result: LinuxExecResult? = null
        val started = TimeSource.Monotonic.markNow()
        try {
            val workspaceId = boundary.workspaceId
            val access = context.workspace
            if (workspaceId != null && access == null) return@withContext linuxDenied()
            suspend fun authorize() {
                currentCoroutineContext().ensureActive()
                if (!boundary.isCurrent() || !boundary.revalidate()) throw SecurityException("Linux 执行授权已失效")
            }
            authorize()
            val baseline = if (workspaceId != null) bridge.capture(requireNotNull(access), workspaceId) else LinuxWorkspaceSnapshot.Empty
            val guestWorkspaceId = "w-" + (workspaceId ?: owner.turn.conversationId)
                .encodeToByteArray().linuxSha256().take(32)
            val directory = if (workspaceId == null) "" else "run-${linuxConfigurationId()}"
            val pythonFile = (job as? LinuxPythonArgs)?.let { LinuxWorkspaceBridge.PythonPrefix + linuxConfigurationId() + ".py" }
            var cleaned = true
            val (process, changes) = environment.withGuest(invocation.config, job.network, boundary.isCurrent, owner) { guest ->
                guest.withSftp(guestWorkspaceId) { remote ->
                    val workdir = LinuxWorkspaceBridge.under(remote.rootPath, directory).trimEnd('/')
                    try {
                        bridge.materialize(remote, directory, baseline, guest.sharedWorkspaceRoot, ::authorize)
                        val script = when (job) {
                            is LinuxExecArgs -> linuxShellCommand(job.command, builtIn = invocation.config.ssh == null)
                            is LinuxPackagesArgs -> job.command()
                            is LinuxPythonArgs -> {
                                val file = requireNotNull(pythonFile)
                                remote.put(LinuxWorkspaceBridge.under(directory, file), job.code.encodeToByteArray())
                                job.command("./$file")
                            }
                        }
                        authorize()
                        val completed = guest.exec("cd ${linuxQuote(workdir)} && $script", job.timeoutSec)
                        executed = true
                        result = completed
                        authorize()
                        completed to bridge.collect(remote, directory, baseline, access, workspaceId,
                            boundary.workspaceIsManaged, context.callId, job.exportPaths, completed.exitCode == 0, ::authorize)
                    } finally {
                        cleaned = withContext(NonCancellable) {
                            val complete = withTimeoutOrNull(5_000) {
                                try {
                                    if (directory.isNotEmpty()) {
                                        if (guest.sharedWorkspaceRoot?.let { bridge.detach9p(it, remote, directory) } != true) {
                                            bridge.clean(remote, directory)
                                        }
                                    }
                                    else if (pythonFile != null) remote.remove(pythonFile)
                                    true
                                } catch (_: Exception) {
                                    false
                                }
                            } ?: false
                            if (!complete && invocation.config.ssh == null) environment.vm.markWorkspaceCleanupPending()
                            complete
                        }
                    }
                }
            }
            authorize()
            val notes = if (cleaned) changes.notes else changes.notes + "Linux 临时执行目录未确认清理"
            val parents = bridge.parents(baseline)
            val provenance = workspaceId?.let { WorkspaceArtifactParents(it, parents, boundary.sourceRefs.sorted()) }
            val stored = artifacts.writeOwned(owner, context.callId, "Linux 执行日志.txt", "text/plain", PreviewKind.Text,
                linuxLog(process, started.elapsedNow().inWholeMilliseconds, notes), parents = provenance).fileCard()
            val payloads = mutableListOf<SkillUiPayload>(stored)
            payloads.addAll(changes.diffs)
            payloads.addAll(writeExports(artifacts, owner, context, changes.files, provenance, ::authorize))
            linuxSuccess(context, payloads, stored.artifactId, buildString {
                appendLine("Linux 退出码 ${process.exitCode}。已回读日志 SHA-256 ${stored.sha256}。")
                if (process.stdoutTruncated || process.stderrTruncated) appendLine("输出达到捕获上限。")
                if (notes.isNotEmpty()) appendLine(notes.take(10).joinToString("\n").take(1600))
                process.stdout.linuxSummary(1_200).takeIf(String::isNotBlank)?.let { appendLine("stdout\n$it") }
                process.stderr.linuxSummary(700).takeIf(String::isNotBlank)?.let { append("stderr\n$it") }
            }, parents, history = "Linux 已退出，退出码 ${process.exitCode}")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val unknown = executed || (failure as? LinuxTransportException)?.effectUnknown == true
            val log = result?.takeIf { boundary.isCurrent() }?.let { receipt ->
                try {
                    artifacts.write(context, "Linux 执行日志.txt", "text/plain", PreviewKind.Text,
                        linuxLog(receipt, started.elapsedNow().inWholeMilliseconds, listOf("结果回收未完整结束")))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) { null }
            }
            SkillResult.Failure(if (unknown) SkillFailureCode.EffectUnknown else SkillFailureCode.Unavailable,
                when {
                    unknown -> "Linux 效果或结果回收未得到完整回执，请检查环境和工作区"
                    (failure as? LinuxTransportException)?.failure == LinuxTransportFailure.NoIpv4Dns -> requireNotNull(failure.message)
                    else -> "Linux 暂不可执行，请检查环境状态"
                },
                if (unknown) ToolEffectState.EffectUnknown else ToolEffectState.NotDispatched,
                recoveryAction = dev.noema.skills.DeepLinkTarget.LinuxCenter, receiptRef = log?.artifactId)
        }
    }
}

internal fun linuxDenied() = SkillResult.Failure(
    SkillFailureCode.Denied, "Linux 调用或工作区授权已失效", ToolEffectState.NotDispatched, modelSafe = true,
)

internal fun linuxShellCommand(command: String, builtIn: Boolean): String {
    val script = linuxQuote(command)
    return if (builtIn) "exec bash -c $script"
    else "if command -v bash >/dev/null 2>&1; then exec bash -c $script; else exec sh -c $script; fi"
}

internal fun linuxSuccess(
    context: ToolExecutionContext<*>, payloads: List<SkillUiPayload>, receipt: String, facts: String,
    parents: List<WorkspaceContentSource> = emptyList(), history: String,
): SkillResult.Success = SkillResult.Success(
    ModelResult(facts, listOf("linux-result:$receipt"), parents, historySummary = history),
    payloads.map { payload ->
        CardEnvelope(1, 0, payload.kind, UUID.randomUUID().toString(), 0, context.scope.turn.turnId,
            context.scope.turn.runId, context.callId, context.key.skillId, payload)
    },
    receipt,
)

internal fun ByteArray.linuxSummary(limit: Int): String = decodeToString().asSequence()
    .filter { (!it.isISOControl() || it in "\n\r\t") && it !in '\u202A'..'\u202E' && it !in '\u2066'..'\u2069' }
    .take(limit).joinToString("").trimEnd { it.isHighSurrogate() }

private fun linuxLog(process: LinuxExecResult, elapsedMs: Long, notes: List<String>): ByteArray {
    fun rendered(bytes: ByteArray): String =
        if (managedWorkspaceIsText(bytes)) bytes.decodeToString() else "[base64] " + Base64.getEncoder().encodeToString(bytes)
    return buildString {
        appendLine("exit=${process.exitCode} elapsedMs=$elapsedMs")
        appendLine("stdout truncated=${process.stdoutTruncated} bytes=${process.stdout.size}")
        appendLine(rendered(process.stdout))
        appendLine("stderr truncated=${process.stderrTruncated} bytes=${process.stderr.size}")
        appendLine(rendered(process.stderr))
        notes.forEach(::appendLine)
    }.encodeToByteArray()
}

private data class LinuxPicture(val bytes: ByteArray, val width: Int, val height: Int, val name: String)

private suspend fun writeExports(
    artifacts: PersistentArtifactRepository, owner: SessionScope.Persistent, context: ToolExecutionContext<*>,
    exports: List<LinuxExport>, parents: WorkspaceArtifactParents?, authorize: suspend () -> Unit,
): List<SkillUiPayload> {
    val result = mutableListOf<SkillUiPayload>()
    val images = mutableListOf<LinuxPicture>()
    for ((path, bytes) in exports) {
        authorize()
        val name = path.substringAfterLast('/')
        val picture = sanitizeLinuxPicture(name, bytes)
        if (picture != null && images.sumOf { it.bytes.size.toLong() } + picture.bytes.size <= 24 * 1024 * 1024) {
            images += picture
        } else {
            val (mime, kind) = linuxFileFormat(name, bytes)
            result += artifacts.writeOwned(owner, context.callId, name, mime, kind, bytes, parents = parents).fileCard()
        }
    }
    if (images.isNotEmpty()) {
        authorize()
        val id = UUID.randomUUID().toString()
        val items = artifacts.writeGallery(owner, context.callId, id, images.map { it.name to it.bytes })
            .zip(images).map { (record, image) -> GalleryImage(record.artifactId, record.artifactId, image.width, image.height, image.name) }
        result += SkillUiPayload.ImageGallery(id, items, items.size)
    }
    return result
}

private fun sanitizeLinuxPicture(name: String, bytes: ByteArray): LinuxPicture? {
    if (name.substringAfterLast('.').lowercase() !in setOf("png", "jpg", "jpeg", "webp", "gif", "bmp")) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth !in 1..4096 || bounds.outHeight !in 1..4096 ||
        bounds.outWidth.toLong() * bounds.outHeight > 4_000_000) return null
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
    return try {
        val output = ByteArrayOutputStream()
        if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, output) && output.size() <= 16 * 1024 * 1024) {
            LinuxPicture(output.toByteArray(), bitmap.width, bitmap.height, name.substringBeforeLast('.') + ".png")
        } else null
    } finally {
        bitmap.recycle()
    }
}

private suspend fun linuxFileFormat(name: String, bytes: ByteArray): Pair<String, PreviewKind> {
    val file = when (name.substringAfterLast('.').lowercase()) {
        "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation" to PreviewKind.Slides
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to PreviewKind.Document
        "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" to PreviewKind.Workbook
        else -> null
    }
    if (file != null && verifyDeliveredFormat(file.first, bytes)) return file
    if (managedWorkspaceIsText(bytes)) return (if (name.endsWith(".csv", ignoreCase = true)) "text/csv" else "text/plain") to PreviewKind.Text
    return "application/octet-stream" to PreviewKind.Binary
}

private const val commonFields = """
    "timeoutSec":{"type":"integer","minimum":1,"maximum":300},
    "network":{"type":"boolean"},"syncWorkspace":{"type":"boolean"},
    "exportPaths":{"type":"array","maxItems":8,"items":{"type":"string","minLength":1,"maxLength":512}}
"""
private val execSchema = schema("""{"type":"object","properties":{
    "command":{"type":"string","minLength":1,"maxLength":4096},$commonFields
},"required":["command"],"additionalProperties":false}""")
private val pythonSchema = schema("""{"type":"object","properties":{
    "code":{"type":"string","minLength":1,"maxLength":$LINUX_PYTHON_MAX_CODE_BYTES},
    "arguments":{"type":"array","maxItems":24,"items":{"type":"string","maxLength":256}},$commonFields
},"required":["code"],"additionalProperties":false}""")
private val packageSchema = schema("""{"type":"object","properties":{
    "action":{"type":"string","enum":["list","install"]},
    "manager":{"type":"string","enum":["auto","apk","apt","pip"]},
    "packages":{"type":"array","maxItems":24,"items":{"type":"string","minLength":1,"maxLength":100}},
    "timeoutSec":{"type":"integer","minimum":1,"maximum":300}
},"required":["action"],"additionalProperties":false}""")

private fun schema(raw: String) = Json.parseToJsonElement(raw) as JsonObject
