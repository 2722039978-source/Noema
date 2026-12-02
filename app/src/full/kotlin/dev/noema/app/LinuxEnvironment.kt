package dev.noema.app

import android.os.SystemClock
import android.util.AtomicFile
import dev.noema.linux.ExternalSshBackend
import dev.noema.linux.LinuxGuestExecutor
import dev.noema.linux.LinuxTarget
import dev.noema.linux.QemuLinuxBackend
import dev.noema.linux.SshCredentials
import dev.noema.linux.SshEndpoint
import dev.noema.linux.SshHostKey
import dev.noema.linux.SshSessionConnector
import dev.noema.skills.SessionScope
import dev.noema.storage.CredentialBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.URI
import java.util.Base64
import java.util.UUID

@Serializable
internal data class LinuxSshProfile(
    val id: String,
    val title: String,
    val host: String,
    val port: Int,
    val user: String,
    val fingerprint: String? = null,
) {
    val binding get() = CredentialBinding.forSsh(id, host, port)
    val endpoint get() = SshEndpoint(requireNotNull(URI(binding.origin).host).removeSurrounding("[", "]"), port, user)
    val target get() = LinuxTarget(id, title, binding.origin + " · " + user, false,
        host.lowercase().removeSurrounding("[", "]") in setOf("127.0.0.1", "::1"))

    init {
        require(Id.matches(id) && title.safeMcpLabel(48))
        require(user.matches(Regex("[A-Za-z0-9_][A-Za-z0-9_.-]{0,63}")))
        require(fingerprint == null || Regex("SHA256:[A-Za-z0-9+/]{43}").matches(fingerprint))
        require(URI(binding.origin).host != null)
    }

    fun sameLogin(other: LinuxSshProfile) = binding == other.binding && user == other.user

    private companion object { val Id = Regex("[a-f0-9]{16}") }
}

@Serializable
internal data class LocalMcpProfile(
    val id: String,
    val title: String,
    val backendId: String,
    val command: String,
    val network: Boolean = false,
) {
    init {
        require(id.matches(Regex("[a-f0-9]{16}")) && title.safeMcpLabel(48) && backendId.safeMcpLabel(80))
        require(command.isNotBlank() && command.encodeToByteArray().size <= 4096 && '\u0000' !in command)
    }
}

@Serializable
internal data class LinuxSettings(
    val revision: String = UUID.randomUUID().toString(),
    val activeProfileId: String? = null,
    val allowVmNetwork: Boolean = true,
    val allowOfflineExecution: Boolean = false,
    val profiles: List<LinuxSshProfile> = emptyList(),
    val servers: List<LocalMcpProfile> = emptyList(),
) {
    init {
        require(profiles.size <= 12 && profiles.distinctBy { it.id }.size == profiles.size)
        require(servers.size <= 16 && servers.distinctBy { it.id }.size == servers.size)
        require(activeProfileId == null || profiles.any { it.id == activeProfileId })
    }

    val ssh get() = profiles.firstOrNull { it.id == activeProfileId }

    fun permitsNetwork(network: Boolean): Boolean = ssh != null || !network || allowVmNetwork
}

internal data class LinuxHostProbe(val profile: LinuxSshProfile, val key: SshHostKey, val expiresAt: Long)

internal data class LinuxImageDownloadState(val busy: Boolean = false, val message: String = "")

internal class LinuxEnvironment(private val app: NoemaApplication, private val scope: CoroutineScope) {
    val vm = QemuLinuxBackend(app, scope)
    private val file = AtomicFile(File(app.noBackupFilesDir, "linux-settings.json"))
    private val lock = Mutex()
    private val mutableSettings = MutableStateFlow(LinuxSettings())
    val settings = mutableSettings.asStateFlow()
    private val mutableStorageError = MutableStateFlow(false)
    val storageError = mutableStorageError.asStateFlow()
    private val mutableLoaded = MutableStateFlow(false)
    val loaded = mutableLoaded.asStateFlow()
    private val mutableSshReady = MutableStateFlow(false)
    val sshReady = mutableSshReady.asStateFlow()
    private val operations = LinuxOperations(::visible) { app.taskForeground.runningLease.value }
    private val mutableImageDownload = MutableStateFlow(LinuxImageDownloadState())
    val imageDownload = mutableImageDownload.asStateFlow()
    private var imageDownloadJob: Job? = null
    private val ssh = SshSessionConnector()
    private val load = scope.launch(Dispatchers.IO) {
        try {
            val bytes = file.openRead().use { it.readLinuxBytes(256 * 1024) }
            mutableSettings.value = Json.decodeFromString<LinuxSettings>(bytes.decodeToString(throwOnInvalidSequence = true))
        } catch (_: FileNotFoundException) {
            // First use starts with the built-in backend selected.
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            mutableStorageError.value = true
        }
        refreshCredentials()
        mutableLoaded.value = true
    }

    init { scope.launch { app.taskForeground.runningLease.collect { operations.cancelUnhosted() } } }

    var onChange: () -> Unit = {}

    fun target(config: LinuxSettings = settings.value): LinuxTarget = config.ssh?.target ?: vm.target

    fun usable(owner: SessionScope.Persistent? = null): Boolean = loaded.value && !storageError.value && operations.allows(owner) &&
        if (settings.value.ssh == null) vm.status.value.let { it.runtimeAvailable && it.image != null }
        else sshReady.value

    fun visible(): Boolean = app.foregroundActivity != null

    suspend fun update(change: (LinuxSettings) -> LinuxSettings) {
        load.join()
        lock.withLock { persist(change(settings.value)) }
    }

    suspend fun saveProfile(profile: LinuxSshProfile) {
        load.join()
        lock.withLock {
            val config = settings.value
            val old = config.profiles.firstOrNull { it.id == profile.id }
            val same = old?.sameLogin(profile) == true
            if (old != null && !same) check(app.credentials.remove(old.binding)) { "无法停用原 SSH 凭据" }
            val replacement = profile.copy(fingerprint = old?.fingerprint?.takeIf { same })
            val rows = if (old == null) config.profiles + replacement
                else config.profiles.map { if (it.id == old.id) replacement else it }
            persist(config.copy(profiles = rows))
        }
    }

    suspend fun removeProfile(profile: LinuxSshProfile) {
        load.join()
        lock.withLock {
            val config = settings.value
            check(config.profiles.any { it == profile }) { "SSH 配置已改变" }
            check(app.credentials.remove(profile.binding)) { "无法停用 SSH 凭据" }
            persist(config.copy(
                profiles = config.profiles.filterNot { it.id == profile.id },
                servers = config.servers.filterNot { it.backendId == profile.id },
                activeProfileId = config.activeProfileId.takeUnless { it == profile.id },
            ))
        }
    }

    suspend fun probeHost(profile: LinuxSshProfile): LinuxHostProbe = operations.track {
        check(visible() && profile in settings.value.profiles) { "SSH 配置已改变" }
        val key = ssh.probe(profile.endpoint)
        check(profile.fingerprint == null || key.fingerprint == profile.fingerprint) { "主机公钥已变更，连接已拒绝" }
        LinuxHostProbe(profile, key, SystemClock.elapsedRealtime() + 120_000)
    }

    suspend fun trustHost(probe: LinuxHostProbe) = update { config ->
        check(visible() && SystemClock.elapsedRealtime() < probe.expiresAt &&
            probe.profile in config.profiles && probe.profile.fingerprint == null) { "主机公钥确认已失效" }
        config.copy(profiles = config.profiles.map {
            if (it == probe.profile) it.copy(fingerprint = probe.key.fingerprint) else it
        })
    }

    suspend fun credentialsChanged() = update { it }

    suspend fun <T> visibleOperation(action: suspend () -> T): T = operations.track(action = action)

    suspend fun startVm() = operations.track {
        check(visible() && settings.value.ssh == null) { "请切换到可见的内置虚拟机页面" }
        vm.start()
    }

    suspend fun testConnection(profile: LinuxSshProfile) = operations.track {
        val config = settings.value
        fun current() = visible() && profile in config.profiles && settings.value == config
        check(current()) { "SSH 配置已改变" }
        external(profile, ::current).withGuest(false) { guest ->
            guest.exec("uname -s; command -v bash; command -v python3", 15)
        }
    }

    suspend fun <T> withGuest(
        config: LinuxSettings, network: Boolean, isCurrent: () -> Boolean = { true },
        owner: SessionScope.Persistent? = null,
        action: suspend (LinuxGuestExecutor) -> T,
    ): T {
        fun hosted() = operations.allows(owner)
        fun current() = hosted() && settings.value == config && config.permitsNetwork(network) && isCurrent()
        return operations.track(::hosted) {
            check(current()) { "Linux 执行授权已失效" }
            val execute: suspend (LinuxGuestExecutor) -> T = { guest ->
                check(current()) { "Linux 执行授权已失效" }
                action(guest)
            }
            val profile = config.ssh
            if (profile == null) vm.withGuest(network, ::current, execute)
            else external(profile, ::current).withGuest(network, execute)
        }
    }

    fun onHidden() = operations.cancelUnhosted()

    fun startImageDownload() {
        if (!visible() || !loaded.value || imageDownloadJob?.isActive == true) return
        mutableImageDownload.value = LinuxImageDownloadState(busy = true, message = "正在下载并校验 Alpine 镜像")
        imageDownloadJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val foreground = app.taskForeground
            var lease: TaskServiceLease? = null
            try {
                val requested = foreground.startConfirmedOperation(currentCoroutineContext().job, TaskNoticeStage.Downloading)
                lease = requested
                if (requested == null) {
                    mutableImageDownload.value = LinuxImageDownloadState(busy = true,
                        message = "正在下载并校验 Alpine 镜像，请保持 Noema 可见")
                }
                val image = operations.track({ operations.allows(standalone = requested) }) { downloadImage() }
                update { it }
                mutableImageDownload.value = LinuxImageDownloadState(message = "已校验 Alpine ${image.version} · ${image.id.take(12)}")
            } catch (cancelled: CancellationException) {
                mutableImageDownload.value = LinuxImageDownloadState(message = "Alpine 镜像下载已取消")
                throw cancelled
            } catch (failure: Exception) {
                val message = failure.message?.encodeToByteArray()?.linuxSummary(400) ?: "Alpine 镜像下载未完成"
                mutableImageDownload.value = LinuxImageDownloadState(message = message)
            } finally {
                lease?.let(foreground::finishOperation)
            }
        }
    }

    fun cancelImageDownload() { imageDownloadJob?.cancel() }

    private fun external(profile: LinuxSshProfile, isCurrent: () -> Boolean) = ExternalSshBackend(
        target = profile.target, endpoint = profile.endpoint,
        pinnedFingerprint = checkNotNull(profile.fingerprint) { "请先核验并固定主机公钥" },
        credentials = {
            check(isCurrent()) { "SSH 配置已失效" }
            app.credentials.credentialFor(profile.binding)?.let { lease ->
                decodeLinuxSshSecret(lease.secret) { isCurrent() && lease.isCurrent() }
            }
        },
        connector = ssh,
    )

    private suspend fun persist(new: LinuxSettings) = withContext(Dispatchers.IO) {
        val next = new.copy(revision = UUID.randomUUID().toString())
        val bytes = Json.encodeToString(next).encodeToByteArray()
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            stream.fd.sync()
            file.finishWrite(stream)
        } catch (failure: Exception) {
            file.failWrite(stream)
            throw failure
        }
        mutableSettings.value = next
        operations.cancelAll()
        mutableStorageError.value = false
        refreshCredentials()
        onChange()
        if (next.ssh != null && vm.status.value.phase != dev.noema.linux.LinuxVmPhase.STOPPED) {
            scope.launch { if (settings.value.ssh != null) vm.stop() }
        }
    }

    private suspend fun refreshCredentials() {
        val active = settings.value.ssh
        mutableSshReady.value = active != null && active.fingerprint != null &&
            app.credentials.status(active.binding) is dev.noema.storage.CredentialStatus.Available
    }
}

internal fun linuxConfigurationId() = UUID.randomUUID().toString().replace("-", "").take(16)

internal fun encodeLinuxSshSecret(privateKey: Boolean, bytes: ByteArray, passphrase: ByteArray = byteArrayOf()): ByteArray {
    require(bytes.isNotEmpty() && bytes.size <= 10 * 1024 && passphrase.size <= 512)
    require(privateKey || passphrase.isEmpty())
    val encoder = Base64.getEncoder()
    val secret = encoder.encode(bytes)
    val pass = encoder.encode(passphrase)
    return try {
        byteArrayOf(if (privateKey) 75 else 80, 46) + secret + byteArrayOf(46) + pass
    } finally {
        secret.fill(0)
        pass.fill(0)
    }
}

internal fun decodeLinuxSshSecret(encoded: String, current: () -> Boolean): SshCredentials {
    val parts = encoded.split('.')
    require(parts.size == 3 && parts[0] in setOf("P", "K") && (parts[0] == "K" || parts[2].isEmpty()))
    val decoder = Base64.getDecoder()
    val secret = decoder.decode(parts[1])
    return try {
        require(secret.isNotEmpty() && secret.size <= 10 * 1024)
        if (parts[0] == "P") SshCredentials.Password(secret, isCurrent = current)
        else SshCredentials.PrivateKey(secret, parts[2].takeIf(String::isNotEmpty)?.let(decoder::decode), isCurrent = current)
    } catch (failure: Exception) {
        secret.fill(0)
        throw failure
    }
}

internal fun java.io.InputStream.readLinuxBytes(limit: Int): ByteArray {
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = read(buffer)
        if (count < 0) return output.toByteArray()
        if (count == 0 || output.size() > limit - count) throw IOException("文件超过 Linux 读取上限")
        output.write(buffer, 0, count)
    }
}
