package dev.noema.linux

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import java.io.File
import java.io.IOException
import java.net.Inet6Address
import java.net.Inet4Address
import java.net.InetAddress
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class LinuxVmPhase { STOPPED, STARTING, READY, STANDBY, FAILED }

data class LinuxVmStatus(
    val phase: LinuxVmPhase,
    val image: LinuxInstalledImage?,
    val runtimeAvailable: Boolean,
    val memoryMiB: Int,
    val cores: Int,
    val networkEnabled: Boolean = false,
    val sharedWorkspaceMounted: Boolean = false,
    val detail: String? = null,
    val idleMinutes: Int = 15,
)

class QemuLinuxBackend(context: Context, private val scope: CoroutineScope) : LinuxSandboxBackend {
    private val app = context.applicationContext
    private val root = app.noBackupFilesDir.resolve("linux")
    private val store = LinuxImageStore(root)
    private val engine = QemuNativeRuntime(File(app.applicationInfo.nativeLibraryDir), root)
    private val ssh = SshSessionConnector()
    private val preferences = app.getSharedPreferences("noema-qemu-vm", Context.MODE_PRIVATE)
    private var idleMinutes = preferences.getInt("idleMinutes", 15).takeIf { it in setOf(5, 15, 30) } ?: 15
    private val lock = QemuOperationQueue()
    private val stopGeneration = AtomicLong()
    private val active = AtomicReference<Job?>()
    private var settings = loadSettings()
    private var vm: RunningGuest? = null
    private var idle: Job? = null
    private var watch: Job? = null
    @Volatile private var latestSerial = QemuSerialOutput()

    override val target = LinuxTarget("builtin", "Linux", "127.0.0.1", builtIn = true, loopback = true)
    private val exchange = QemuWorkspaceExchange(root.resolve("exchange"))
    val exchangeDirectory: File get() = exchange.directory
    private val mutableStatus = MutableStateFlow(LinuxVmStatus(LinuxVmPhase.STOPPED, store.current(), engine.available, settings.memoryMiB, settings.cores, idleMinutes = idleMinutes))
    val status: StateFlow<LinuxVmStatus> = mutableStatus.asStateFlow()

    suspend fun start() = serialized { startLocked(it); Unit }

    suspend fun <T> withUserConsole(previewPort: Int?, current: () -> Boolean, action: suspend (LinuxUserConsole) -> T): T =
        serialized { lease ->
            require(previewPort == null || previewPort in 1024..65535)
            check(current())
            val running = startLocked(lease)
            try {
                check(!mutableStatus.value.networkEnabled && current())
                withCleanWorkspace(running) {
                    connect(running, lease, current) { (it as SshGuestExecutor).withUserConsole(previewPort, action) }
                }
            } finally {
                if (vm === running) withContext(NonCancellable) { stopLocked(graceful = true) }
            }
        }

    suspend fun configureIdle(minutes: Int) = serialized {
        require(minutes in setOf(5, 15, 30))
        if (!preferences.edit().putInt("idleMinutes", minutes).commit()) throw LinuxIdleSettingsUnavailable()
        idleMinutes = minutes
        mutableStatus.value = mutableStatus.value.copy(idleMinutes = minutes)
    }

    suspend fun stop() {
        stopGeneration.incrementAndGet()
        active.get()?.cancel(CancellationException("Linux guest stopped"))
        withContext(Dispatchers.IO + NonCancellable) {
            lock.withLock { stopLocked(graceful = true) }
        }
    }

    suspend fun configure(memoryMiB: Int, cores: Int) = serialized {
        val next = QemuVmSettings(memoryMiB, cores)
        if (next == settings) return@serialized
        stopLocked(graceful = true)
        if (!preferences.edit().putInt("memoryMiB", memoryMiB).putInt("cores", cores).commit()) {
            throw IOException("Could not save Linux guest settings")
        }
        settings = next
        mutableStatus.value = mutableStatus.value.copy(memoryMiB = memoryMiB, cores = cores)
    }

    suspend fun importImage(uri: Uri, expectedSha256: String? = null): LinuxInstalledImage = withContext(Dispatchers.IO) {
        val input = app.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open Linux guest image")
        input.use { installImage(it, expectedSha256) }
    }

    suspend fun installImage(input: InputStream, expectedSha256: String? = null): LinuxInstalledImage = serialized { lease ->
        val image = store.install(input, expectedSha256, lease::check)
        if (vm != null && vm?.image != image) stopLocked(graceful = true)
        mutableStatus.value = mutableStatus.value.copy(image = image, detail = null)
        image
    }

    suspend fun reset() = serialized { lease ->
        stopLocked(graceful = true)
        lease.check()
        val image = requireImage()
        QemuVmDisk(image, engine).reset()
        latestSerial = QemuSerialOutput()
    }

    suspend fun snapshot(name: String) = serialized { lease ->
        require(QemuVmDisk.SNAPSHOT_NAME.matches(name)) { "Invalid Linux disk snapshot name" }
        val running = startLocked(lease)
        connect(running, lease) { guest ->
            if (guest.exec("sync", 10).exitCode != 0) throw IOException("Could not synchronize Linux guest disk")
        }
        lease.check()
        try {
            running.monitor.execute("blockdev-snapshot-internal-sync", buildJsonObject {
                put("device", QemuCommandBuilder.OVERLAY_NODE)
                put("name", name)
            })
        } catch (failure: QmpCommandException) {
            throw failure
        } catch (failure: IOException) {
            val unknown = IOException("Snapshot receipt unavailable. Refresh the snapshot list before trying again.", failure)
            failClosed(running, unknown)
            throw unknown
        }
        Unit
    }

    suspend fun restoreSnapshot(name: String) = serialized { lease ->
        require(QemuVmDisk.SNAPSHOT_NAME.matches(name)) { "Invalid Linux disk snapshot name" }
        stopLocked(graceful = true)
        QemuVmDisk(requireImage(), engine).restore(name, lease::check)
    }

    suspend fun snapshots(): List<String> = serialized { lease ->
        val image = mutableStatus.value.image ?: return@serialized emptyList()
        QemuVmDisk(image, engine).snapshots(vm?.monitor, lease::check)
    }

    fun serialLog(): String = latestSerial.text()

    suspend fun stopIfIdle(shouldStop: () -> Boolean) = withContext(Dispatchers.IO) {
        lock.withLock { if (vm != null && shouldStop()) stopLocked(graceful = true) }
    }

    private suspend fun runMaintenance(running: RunningGuest, command: String) {
        ssh.withGuest(running.endpoint, running.ready.hostKeySha256, running.identity.credentials,
            expectedHostKeyAlgorithm = "ecdsa-sha2-nistp256", isCurrent = { running.process.isAlive }) {
            if (it.exec(command, 30).exitCode != 0) throw IOException("Guest maintenance failed")
        }
    }

    // Keep the VM lock through NAT teardown and cleanup. Maintenance uses a separately
    // pinned SSH session so cancelling the tool cannot revoke the cleanup connection.
    private suspend fun <T> withCleanWorkspace(running: RunningGuest, action: suspend () -> T): T =
        withFreshLinuxWorkspace(
            reset = { if (vm === running) runMaintenance(running, workspaceLeaseCommand("reset")) },
            stop = { stopLocked(graceful = true) },
            action = action,
        )

    override suspend fun <T> withGuest(network: Boolean, action: suspend (LinuxGuestExecutor) -> T): T =
        withGuest(network, { true }, action = action)

    suspend fun <T> withGuest(
        network: Boolean,
        isCurrent: () -> Boolean,
        disposableDisk: Boolean = false,
        action: suspend (LinuxGuestExecutor) -> T,
    ): T = useGuest(network, isCurrent, null, disposableDisk, action)

    suspend fun <T> withResidentOfflineGuest(
        isCurrent: () -> Boolean,
        retireWhenIdle: () -> Unit,
        action: suspend (LinuxGuestExecutor) -> T,
    ): T = useGuest(false, isCurrent, retireWhenIdle, false, action)

    private suspend fun <T> useGuest(
        network: Boolean, isCurrent: () -> Boolean, retireWhenIdle: (() -> Unit)?, disposableDisk: Boolean,
        action: suspend (LinuxGuestExecutor) -> T,
    ): T = serialized(retireWhenIdle) { lease ->
        if (!isCurrent()) throw LinuxTransportException(LinuxTransportFailure.CredentialsRevoked)
        val running = startLocked(lease, disposableDisk)
        try {
            val upstream = if (network) refreshGuestDns(running.work) else emptyList()
            lease.check()
            if (!isCurrent()) throw LinuxTransportException(LinuxTransportFailure.CredentialsRevoked)
            withCleanWorkspace(running) {
                val resolverCommand = if (network) {
                    val names = listOfNotNull(
                        "nameserver 10.0.3.3".takeIf { upstream.any { it is Inet4Address } },
                        "nameserver fd42:4e6f:656d:6100::3".takeIf { upstream.any { it is Inet6Address } },
                    )
                    val write = "printf '%s\\n' " + names.joinToString(" ") { "'$it'" }
                    runMaintenance(running, "$write > /run/noema-lease-resolv.new && mv /run/noema-lease-resolv.new /run/noema-lease-resolv")
                    "$write > /etc/resolv.conf"
                } else null
                lease.check()
                if (!isCurrent()) throw LinuxTransportException(LinuxTransportFailure.CredentialsRevoked)
                running.network.withLease(network, { up ->
                    mutableStatus.value = mutableStatus.value.copy(networkEnabled = up)
                }, { failure -> failClosed(running, failure) }) {
                    connect(running, lease, isCurrent) { guest ->
                        if (resolverCommand != null) {
                            if (guest.exec(WAIT_FOR_GUEST_NETWORK, 15).exitCode != 0)
                                throw IOException("Linux guest NAT did not obtain its network configuration")
                            if (upstream.any { it is Inet6Address } && guest.exec(WAIT_FOR_IPV6_ROUTE, 15).exitCode != 0)
                                throw IOException("Linux guest NAT did not obtain its IPv6 default route")
                            // Older guests only install IPv4 DNS during DHCP.
                            if (guest.exec(resolverCommand, 5).exitCode != 0) throw IOException("Guest DNS setup failed")
                        }
                        val share = running.share?.takeIf { guest.exec(if (running.movedShare) CHECK_MOVED_SHARE else CHECK_WORKSPACE_MOUNT, 5).exitCode == 0 }
                        mutableStatus.value = mutableStatus.value.copy(sharedWorkspaceMounted = share != null)
                        action(object : LinuxGuestExecutor by guest {
                            override val sharedWorkspaceRoot = share
                            override val hasDiskWorkspace = true
                        })
                    }
                }
            }
        } finally {
            if (vm === running && disposableDisk) {
                // The writable disk is already unlinked. Terminate and reap the whole guest,
                // including detached processes, before releasing the lock to another call.
                withContext(NonCancellable) { disposeLocked(running, null) }
            } else if (vm === running && retireWhenIdle != null) {
                // An SSH channel close cannot prove that a server and its descendants stopped.
                // Keep the VM lock through verified shutdown, before granting any network lease.
                withContext(NonCancellable) { stopLocked(graceful = true) }
            } else if (vm === running && (!lease.current() || !isCurrent())) {
                // Finish shutdown under the same lock, before a different task can acquire the guest.
                withContext(NonCancellable) { runCatching { stopLocked(graceful = true) } }
            }
        }
    }

    private suspend fun <T> connect(
        running: RunningGuest,
        lease: VmLease,
        isCurrent: () -> Boolean = { true },
        action: suspend (LinuxGuestExecutor) -> T,
    ): T =
        ssh.withGuest(running.endpoint, running.ready.hostKeySha256, running.identity.credentials,
            workspaceRoot = if (running.movedShare) "/mnt/noema-exchange" else "/workspace", sharedWorkspaceRoot = running.share,
            expectedHostKeyAlgorithm = "ecdsa-sha2-nistp256",
            isCurrent = { lease.current() && running.process.isAlive && isCurrent() }, action = action)

    private suspend fun startLocked(lease: VmLease, disposableDisk: Boolean = false): RunningGuest {
        if (disposableDisk && vm != null) stopLocked(graceful = true)
        vm?.let {
            if (it.process.isAlive && mutableStatus.value.phase == LinuxVmPhase.STANDBY) {
                try {
                    changeVmClock(it, resume = true)
                } catch (fault: IOException) {
                    failClosed(it, fault)
                    throw fault
                }
            }
            if (it.process.isAlive && mutableStatus.value.phase == LinuxVmPhase.READY) return it
            stopLocked(graceful = true)
        }
        check(engine.available) { "Packaged arm64 QEMU runtime is unavailable on this device" }
        val image = requireImage()
        mutableStatus.value = mutableStatus.value.copy(phase = LinuxVmPhase.STARTING, detail = null)
        try {
            retireOrphanedLinuxRuntime(root, lease::check)
            store.verify(image, lease::check)
            val disk = QemuVmDisk(image, engine)
            val overlay = disk.prepare(lease::check)
            val share = if (!disposableDisk && engine.supports9p(lease::check)) exchange.create() else null
            val running = try {
                launchGuest(image, disk, overlay, share, lease, disposableDisk)
            } catch (failure: QemuStartupException) {
                if (share == null || !failure.shareUnavailable) throw failure
                launchGuest(image, disk, overlay, null, lease, disposableDisk)
            }
            vm = running
            mutableStatus.value = mutableStatus.value.copy(phase = LinuxVmPhase.READY, sharedWorkspaceMounted = running.share != null)
            watch = scope.launch(Dispatchers.IO) {
                while (running.process.isAlive) delay(500)
                lock.withLock {
                    if (vm === running) {
                        watch = null
                        stopLocked(graceful = false, detail = mutableStatus.value.detail ?: "Linux guest process exited")
                    }
                }
            }
            return running
        } catch (cancelled: CancellationException) {
            mutableStatus.value = mutableStatus.value.copy(phase = LinuxVmPhase.STOPPED, detail = null)
            throw cancelled
        } catch (failure: Exception) {
            mutableStatus.value = mutableStatus.value.copy(phase = LinuxVmPhase.FAILED, detail = failure.vmDetail())
            throw failure
        }
    }

    private suspend fun launchGuest(
        image: LinuxInstalledImage,
        disk: QemuVmDisk,
        overlay: File,
        share: File?,
        lease: VmLease,
        disposableDisk: Boolean,
    ): RunningGuest {
        val work = Files.createTempDirectory(root.ensureDirectory().toPath(), "vm-").toFile()
        val serial = QemuSerialOutput().also { latestSerial = it }
        var identity: QemuGuestIdentity? = null
        var process: Process? = null
        var monitor: QmpClient? = null
        var success = false
        try {
            lease.check()
            val key = QemuGuestIdentity.generate().also { identity = it }
            val seed = work.resolve("ssh-seed.raw").apply { writeAtomically(key.seedBytes()) }
            work.resolve("resolv.conf").writeAtomically(byteArrayOf())
            val socket = work.resolve("qmp.sock")
            val scratchDisk = if (disposableDisk) work.resolve("lease.qcow2").also {
                engine.imageCommand("create", "-f", "qcow2", "-F", "qcow2", "-b", overlay.path, it.path, checkActive = lease::check)
            } else null
            val paths = QemuLaunchPaths(image.directory.resolve(LinuxImageStore.KERNEL), image.directory.resolve(LinuxImageStore.INITRAMFS),
                disk.baseDisk, scratchDisk ?: overlay, seed, socket, share, overlay.takeIf { disposableDisk })
            val command = QemuCommandBuilder(engine.system, null).build(paths, settings)
            val launched = engine.start(command, work, serial).also { process = it }
            val opened = awaitMonitor(launched, socket, serial).also { monitor = it }
            // QEMU has opened all block nodes and is still paused. POSIX unlink keeps
            // this disk accessible only to that live process, even if Android kills us.
            scratchDisk?.let { Files.delete(it.toPath()) }
            val network = QemuGuestNetwork(opened)
            lease.check()
            val port = network.startPausedGuest()
            val ready = awaitGuest(launched, serial)
            val running = RunningGuest(image, work, launched, opened, network, key, SshEndpoint("127.0.0.1", port, "root"), ready, share)
            disk.verifyPin(ready.hostKeySha256)
            connect(running, lease) { guest ->
                if (guest.exec("true", 5).exitCode != 0) throw IOException("Linux guest SSH health check failed")
                if (share != null && ready.workspaceMounted) {
                    val relocate = "mkdir -p /mnt/noema-exchange && test ! -L /mnt/noema-exchange && " +
                        "mount -o move /workspace /mnt/noema-exchange && $CHECK_MOVED_SHARE"
                    running.movedShare = guest.exec(relocate, 10).exitCode == 0
                    if (!running.movedShare && guest.exec("umount /workspace", 10).exitCode != 0)
                        throw IOException("Could not isolate legacy workspace mount")
                }
            }
            runMaintenance(running, workspaceLeaseCommand("prepare"))
            lease.check()
            if (!disposableDisk) disk.recordPin(ready.hostKeySha256)
            success = true
            return running
        } finally {
            if (!success) {
                monitor?.close()
                try {
                    process?.let(engine::terminate)
                    share?.let { runCatching { exchange.retire(it) } }
                } finally {
                    identity?.close()
                    work.deleteRecursively()
                }
            }
        }
    }

    private suspend fun awaitMonitor(process: Process, socket: File, serial: QemuSerialOutput): QmpClient {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            if (!process.isAlive) throw startupFailure(serial)
            if (socket.exists()) {
                try {
                    return QmpClient.open(socket)
                } catch (failure: IOException) {
                    if (!process.isAlive) throw startupFailure(serial)
                    if (failure is QmpCommandException) throw failure
                }
            }
            delay(50)
        }
        throw IOException("Timed out waiting for the local QMP socket")
    }

    private suspend fun awaitGuest(process: Process, serial: QemuSerialOutput): QemuGuestReady {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(180)
        while (System.nanoTime() < deadline) {
            if (!process.isAlive) throw startupFailure(serial)
            serial.ready()?.let { return it }
            delay(100)
        }
        throw IOException("Timed out waiting for Linux guest boot and SSH readiness")
    }

    private fun startupFailure(serial: QemuSerialOutput): QemuStartupException {
        val output = serial.text()
        val shareUnavailable = listOf("-virtfs", "virtio-9p", "fsdev").any { it in output }
        return QemuStartupException(output.lineSequence().lastOrNull { it.isNotBlank() }?.take(220)
            ?: "QEMU exited during boot", shareUnavailable)
    }

    private fun failClosed(running: RunningGuest, failure: Throwable) {
        disposeLocked(running, "Linux guest stopped because network or control state could not be confirmed: ${failure.vmDetail()}")
    }

    private suspend fun stopLocked(graceful: Boolean, detail: String? = null) {
        idle?.cancel()
        idle = null
        val running = vm
        if (running == null) {
            setStopped(detail)
            return
        }
        withContext(NonCancellable) {
            if (graceful && running.process.isAlive && !mutableStatus.value.networkEnabled) {
                stopQemuGracefully(
                    process = running.process,
                    monitor = running.monitor,
                    detail = detail,
                    resume = {
                        if (mutableStatus.value.phase == LinuxVmPhase.STANDBY) changeVmClock(running, resume = true)
                    },
                    sync = { runMaintenance(running, "sync") },
                    powerOff = {
                        ssh.withGuest(running.endpoint, running.ready.hostKeySha256, running.identity.credentials,
                            expectedHostKeyAlgorithm = "ecdsa-sha2-nistp256", isCurrent = { running.process.isAlive }) {
                            it.exec("/sbin/poweroff", 3)
                        }
                    },
                    dispose = { disposeLocked(running, it) },
                )
            } else {
                disposeLocked(running, detail)
            }
        }
    }

    private fun disposeLocked(running: RunningGuest, detail: String?) {
        try {
            engine.terminate(running.process)
        } catch (failure: IOException) {
            mutableStatus.value = mutableStatus.value.copy(phase = LinuxVmPhase.FAILED, sharedWorkspaceMounted = false,
                detail = detail ?: failure.vmDetail())
            throw failure
        } finally {
            running.monitor.close()
            running.identity.close()
        }
        running.work.deleteRecursively()
        val retired = running.export?.let { runCatching { exchange.retire(it) } }
        vm = null
        watch?.cancel()
        watch = null
        setStopped(detail ?: retired?.exceptionOrNull()?.let { "Previous Linux workspace could not be removed: ${it.vmDetail()}" })
    }

    private fun setStopped(detail: String?) {
        mutableStatus.value = mutableStatus.value.copy(phase = if (detail == null) LinuxVmPhase.STOPPED else LinuxVmPhase.FAILED,
            networkEnabled = false, sharedWorkspaceMounted = false, detail = detail)
    }

    private fun changeVmClock(running: RunningGuest, resume: Boolean) {
        check(!mutableStatus.value.networkEnabled)
        running.monitor.execute(if (resume) "cont" else "stop")
        val actual = running.monitor.execute("query-status") as? kotlinx.serialization.json.JsonObject
        val expected = if (resume) "running" else "paused"
        if ((actual?.get("status") as? kotlinx.serialization.json.JsonPrimitive)?.content != expected)
            throw IOException("QMP failed to confirm guest state: $expected")
        mutableStatus.value = mutableStatus.value.copy(phase = if (resume) LinuxVmPhase.READY else LinuxVmPhase.STANDBY)
    }

    private fun scheduleIdle() {
        val running = vm ?: return
        idle = scope.launch(Dispatchers.IO) {
            delay(TimeUnit.SECONDS.toMillis(30))
            lock.withLock {
                if (vm !== running) return@withLock
                if (mutableStatus.value.phase == LinuxVmPhase.READY) {
                    try {
                        runMaintenance(running, "sync")
                        changeVmClock(running, resume = false)
                    }
                    catch (failure: IOException) {
                        idle = null
                        stopLocked(graceful = true, detail = failure.vmDetail())
                        return@withLock
                    }
                }
            }
            delay(TimeUnit.MINUTES.toMillis(idleMinutes.toLong()) - TimeUnit.SECONDS.toMillis(30))
            lock.withLock {
                if (vm === running && mutableStatus.value.phase == LinuxVmPhase.STANDBY) {
                    idle = null
                    stopLocked(graceful = true)
                }
            }
        }
    }

    private suspend fun <T> serialized(retireWhenIdle: (() -> Unit)? = null, operation: suspend (VmLease) -> T): T = coroutineScope {
        val lease = VmLease(stopGeneration.get(), currentCoroutineContext().job)
        lock.withLock(retireWhenIdle) {
            active.set(lease.job)
            try {
                lease.check()
                idle?.cancel()
                idle = null
                withContext(Dispatchers.IO) { operation(lease) }
            } finally {
                active.compareAndSet(lease.job, null)
                if (idle == null) scheduleIdle()
            }
        }
    }

    private fun requireImage(): LinuxInstalledImage = mutableStatus.value.image ?: throw IOException("Install a verified Linux guest image first")

    private fun refreshGuestDns(work: File): List<InetAddress> {
        val connectivity = app.getSystemService(ConnectivityManager::class.java)
        val addresses = connectivity?.activeNetwork?.let { connectivity.getLinkProperties(it)?.dnsServers }.orEmpty()
        val resolvers = guestDnsAddresses(addresses)
        work.resolve("resolv.conf").writeAtomically(resolvers.joinToString("") { "nameserver "+it.hostAddress+"\n" }
            .toByteArray(Charsets.US_ASCII))
        return resolvers
    }

    private fun loadSettings(): QemuVmSettings = runCatching {
        QemuVmSettings(preferences.getInt("memoryMiB", 1024), preferences.getInt("cores", 2))
    }.getOrDefault(QemuVmSettings())

    private inner class VmLease(private val generation: Long, val job: Job) {
        fun current(): Boolean = job.isActive && generation == stopGeneration.get()
        fun check() {
            job.ensureActive()
            if (generation != stopGeneration.get()) throw CancellationException("Linux guest operation stopped")
        }
    }

    private class QemuStartupException(message: String, val shareUnavailable: Boolean) : IOException(message)

    private data class RunningGuest(
        val image: LinuxInstalledImage,
        val work: File,
        val process: Process,
        val monitor: QmpClient,
        val network: QemuGuestNetwork,
        val identity: QemuGuestIdentity,
        val endpoint: SshEndpoint,
        val ready: QemuGuestReady,
        val export: File?,
    ) {
        var movedShare = false
        val share: File? get() = export?.takeIf { movedShare }
    }

    companion object {
        private const val CHECK_MOVED_SHARE = "grep -q '^workspace /mnt/noema-exchange 9p ' /proc/mounts"
        private const val CHECK_WORKSPACE_MOUNT = "grep -q '^workspace /workspace 9p ' /proc/mounts"
        private const val WAIT_FOR_IPV6_ROUTE = "(for i in 1 2 3 4 5 6 7 8 9 10; do " +
            "ip -6 route show default | grep -q '^default' && exit 0; sleep 1; done; exit 1)"
        private val WAIT_FOR_GUEST_NETWORK = """
            for attempt in 1 2 3 4 5 6 7 8 9 10; do
                if ip -4 route show default | grep -q '^default via 10\.0\.3\.2 '; then
                    exit 0
                fi
                sleep 1
            done
            exit 1
        """.trimIndent()
    }
}

internal suspend fun stopQemuGracefully(
    process: Process,
    monitor: QmpClient,
    detail: String?,
    resume: () -> Unit,
    sync: suspend () -> Unit,
    powerOff: suspend () -> Unit,
    dispose: (String?) -> Unit,
) {
    var shutdownFailure: IOException? = null
    try {
        resume()
        val syncFailure = runCatching { sync() }.exceptionOrNull()
        // Direct-kernel ARM guests may not receive an emulated ACPI power button.
        withTimeoutOrNull(4_000) { runCatching { powerOff() } }
        if (process.waitFor(2_500, TimeUnit.MILLISECONDS)) return
        runCatching { monitor.execute("system_powerdown") }
        if (process.waitFor(1_000, TimeUnit.MILLISECONDS)) return
        if (syncFailure != null) throw IOException("Guest disk sync and shutdown could not be confirmed", syncFailure)
        runCatching { monitor.execute("quit") }
        process.waitFor(1_500, TimeUnit.MILLISECONDS)
    } catch (failure: IOException) {
        shutdownFailure = failure
        throw failure
    } finally {
        try {
            dispose(detail ?: shutdownFailure?.vmDetail())
        } catch (cleanupFailure: IOException) {
            val original = shutdownFailure ?: throw cleanupFailure
            original.addSuppressed(cleanupFailure)
        }
    }
}

private fun Throwable.vmDetail(): String = message?.take(240)?.filter { it == '\n' || !it.isISOControl() }
    ?: javaClass.simpleName

internal fun guestDnsAddresses(addresses: List<InetAddress>): List<InetAddress> {
    val suitable = addresses.filterNot { it.isAnyLocalAddress || it.isMulticastAddress ||
        it.isLoopbackAddress || it.isLinkLocalAddress || (it is java.net.Inet6Address && it.scopeId != 0) }.distinct()
    val servers = suitable.filterIsInstance<Inet4Address>().take(8) + suitable.filterIsInstance<java.net.Inet6Address>().take(8)
    if (servers.isEmpty()) throw LinuxTransportException(LinuxTransportFailure.NoIpv4Dns)
    return servers
}

internal suspend fun <T> withFreshLinuxWorkspace(
    reset: suspend () -> Unit, stop: suspend () -> Unit, action: suspend () -> T,
): T {
    try {
        reset()
        return action()
    } finally {
        withContext(NonCancellable) {
            try {
                reset()
            } catch (failure: Exception) {
                stop()
                throw failure
            }
        }
    }
}

internal fun workspaceLeaseCommand(mode: String): String {
    require(mode == "prepare" || mode == "reset")
    return "set -- $mode\n" + workspaceLeaseScript
}

private val workspaceLeaseScript by lazy {
    requireNotNull(QemuLinuxBackend::class.java.getResourceAsStream("/dev/noema/linux/workspace-lease.sh"))
        .bufferedReader().use { it.readLines().joinToString("\n") }
}

/** Called at each RPC boundary inside the VM lease, including reuse of an offline peer. */
suspend fun resetOfflineMcpWorkspace(guest: LinuxGuestExecutor) {
    check(guest.hasDiskWorkspace)
    if (guest.exec(workspaceLeaseCommand("reset"), 30).exitCode != 0)
        throw IOException("Could not verify an empty workspace for the offline MCP call")
}

class LinuxIdleSettingsUnavailable : IOException("Could not save standby settings")
