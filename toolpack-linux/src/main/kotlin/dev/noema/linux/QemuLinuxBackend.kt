package dev.noema.linux

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class LinuxVmPhase { STOPPED, STARTING, READY, FAILED }

data class LinuxVmStatus(
    val phase: LinuxVmPhase,
    val image: LinuxInstalledImage?,
    val runtimeAvailable: Boolean,
    val memoryMiB: Int,
    val cores: Int,
    val networkEnabled: Boolean = false,
    val sharedWorkspaceMounted: Boolean = false,
    val detail: String? = null,
)

class QemuLinuxBackend(context: Context, private val scope: CoroutineScope) : LinuxSandboxBackend {
    private val app = context.applicationContext
    private val root = app.noBackupFilesDir.resolve("linux")
    private val store = LinuxImageStore(root)
    private val engine = QemuNativeRuntime(File(app.applicationInfo.nativeLibraryDir), root)
    private val ssh = SshSessionConnector()
    private val preferences = app.getSharedPreferences("noema-qemu-vm", Context.MODE_PRIVATE)
    private val lock = Mutex()
    private val stopGeneration = AtomicLong()
    private val active = AtomicReference<Job?>()
    private val pendingWorkspaceCleanup = AtomicBoolean()
    private var settings = loadSettings()
    private var vm: RunningGuest? = null
    private var idle: Job? = null
    private var watch: Job? = null
    @Volatile private var latestSerial = QemuSerialOutput()

    override val target = LinuxTarget("builtin", "内置 Linux", "127.0.0.1", builtIn = true, loopback = true)
    private val exchange = QemuWorkspaceExchange(root.resolve("exchange"))
    val exchangeDirectory: File get() = exchange.directory
    private val mutableStatus = MutableStateFlow(LinuxVmStatus(LinuxVmPhase.STOPPED, store.current(), engine.available, settings.memoryMiB, settings.cores))
    val status: StateFlow<LinuxVmStatus> = mutableStatus.asStateFlow()

    suspend fun start() = serialized { startLocked(it); Unit }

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

    fun markWorkspaceCleanupPending() {
        pendingWorkspaceCleanup.set(true)
    }

    override suspend fun <T> withGuest(network: Boolean, action: suspend (LinuxGuestExecutor) -> T): T =
        withGuest(network, { true }, action)

    suspend fun <T> withGuest(
        network: Boolean,
        isCurrent: () -> Boolean,
        action: suspend (LinuxGuestExecutor) -> T,
    ): T = serialized { lease ->
        if (!isCurrent()) throw LinuxTransportException(LinuxTransportFailure.CredentialsRevoked)
        val running = startLocked(lease)
        try {
            if (network) refreshGuestDns(running.work)
            lease.check()
            if (!isCurrent()) throw LinuxTransportException(LinuxTransportFailure.CredentialsRevoked)
            running.network.withLease(network, { up ->
                mutableStatus.value = mutableStatus.value.copy(networkEnabled = up)
            }, { failure -> failClosed(running, failure) }) {
                connect(running, lease, isCurrent) { guest ->
                    if (network && guest.exec(WAIT_FOR_GUEST_NETWORK, 15).exitCode != 0) {
                        throw IOException("Linux guest NAT did not obtain its network configuration")
                    }
                    val share = running.share?.takeIf { guest.exec(CHECK_WORKSPACE_MOUNT, 5).exitCode == 0 }
                    mutableStatus.value = mutableStatus.value.copy(sharedWorkspaceMounted = share != null)
                    action(object : LinuxGuestExecutor by guest {
                        override val sharedWorkspaceRoot = share
                    })
                }
            }
        } finally {
            if (vm === running && (!lease.current() || !isCurrent())) {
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
            workspaceRoot = "/workspace", sharedWorkspaceRoot = running.share,
            expectedHostKeyAlgorithm = "ecdsa-sha2-nistp256",
            isCurrent = { lease.current() && running.process.isAlive && isCurrent() }, action = action)

    private suspend fun startLocked(lease: VmLease): RunningGuest {
        vm?.let {
            val dirty = pendingWorkspaceCleanup.get()
            if (it.process.isAlive && mutableStatus.value.phase == LinuxVmPhase.READY && !dirty) return it
            stopLocked(graceful = dirty)
        }
        check(engine.available) { "Packaged arm64 QEMU runtime is unavailable on this device" }
        val image = requireImage()
        mutableStatus.value = mutableStatus.value.copy(phase = LinuxVmPhase.STARTING, detail = null)
        try {
            retireOrphanedLinuxRuntime(root, lease::check)
            store.verify(image, lease::check)
            val disk = QemuVmDisk(image, engine)
            val overlay = disk.prepare(lease::check)
            val share = if (engine.supports9p(lease::check)) exchange.create() else null
            val running = try {
                launchGuest(image, disk, overlay, share, lease)
            } catch (failure: QemuStartupException) {
                if (share == null || !failure.shareUnavailable) throw failure
                launchGuest(image, disk, overlay, null, lease)
            }
            vm = running
            mutableStatus.value = mutableStatus.value.copy(phase = LinuxVmPhase.READY, sharedWorkspaceMounted = running.share != null)
            watch = scope.launch(Dispatchers.IO) {
                while (running.process.isAlive) delay(500)
                lock.withLock {
                    if (vm === running) {
                        watch = null
                        stopLocked(graceful = false, detail = "Linux guest process exited")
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
            val paths = QemuLaunchPaths(image.directory.resolve(LinuxImageStore.KERNEL), image.directory.resolve(LinuxImageStore.INITRAMFS),
                disk.baseDisk, overlay, seed, socket, share)
            val command = QemuCommandBuilder(engine.system, null).build(paths, settings)
            val launched = engine.start(command, work, serial).also { process = it }
            val opened = awaitMonitor(launched, socket, serial).also { monitor = it }
            val network = QemuGuestNetwork(opened)
            lease.check()
            val port = network.startPausedGuest()
            val ready = awaitGuest(launched, serial)
            val running = RunningGuest(image, work, launched, opened, network, key, SshEndpoint("127.0.0.1", port, "root"), ready, share)
            disk.verifyPin(ready.hostKeySha256)
            connect(running, lease) { guest ->
                if (guest.exec("true", 5).exitCode != 0) throw IOException("Linux guest SSH health check failed")
            }
            lease.check()
            disk.recordPin(ready.hostKeySha256)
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
                // Direct-kernel ARM guests may not receive an emulated ACPI power button.
                withTimeoutOrNull(4_000) {
                    runCatching {
                        ssh.withGuest(running.endpoint, running.ready.hostKeySha256, running.identity.credentials,
                            expectedHostKeyAlgorithm = "ecdsa-sha2-nistp256", isCurrent = { running.process.isAlive }) {
                            it.exec("/sbin/poweroff", 3)
                        }
                    }
                }
                if (!running.process.waitFor(2_500, TimeUnit.MILLISECONDS)) {
                    runCatching { running.monitor.execute("system_powerdown") }
                    if (!running.process.waitFor(1_000, TimeUnit.MILLISECONDS)) {
                        runCatching { running.monitor.execute("quit") }
                        running.process.waitFor(500, TimeUnit.MILLISECONDS)
                    }
                }
            }
            disposeLocked(running, detail)
        }
    }

    private fun disposeLocked(running: RunningGuest, detail: String?) {
        try {
            engine.terminate(running.process)
        } catch (failure: IOException) {
            mutableStatus.value = mutableStatus.value.copy(phase = LinuxVmPhase.FAILED, sharedWorkspaceMounted = false, detail = failure.vmDetail())
            throw failure
        } finally {
            running.monitor.close()
            running.identity.close()
        }
        running.work.deleteRecursively()
        val retired = running.export?.let { runCatching { exchange.retire(it) } }
        vm = null
        pendingWorkspaceCleanup.set(false)
        watch?.cancel()
        watch = null
        setStopped(detail ?: retired?.exceptionOrNull()?.let { "Previous Linux workspace could not be removed: ${it.vmDetail()}" })
    }

    private fun setStopped(detail: String?) {
        mutableStatus.value = mutableStatus.value.copy(phase = if (detail == null) LinuxVmPhase.STOPPED else LinuxVmPhase.FAILED,
            networkEnabled = false, sharedWorkspaceMounted = false, detail = detail)
    }

    private fun scheduleIdle() {
        val running = vm ?: return
        idle = scope.launch(Dispatchers.IO) {
            delay(TimeUnit.MINUTES.toMillis(2))
            lock.withLock {
                idle = null
                if (vm === running) stopLocked(graceful = true)
            }
        }
    }

    private suspend fun <T> serialized(operation: suspend (VmLease) -> T): T = coroutineScope {
        val lease = VmLease(stopGeneration.get(), currentCoroutineContext().job)
        lock.withLock {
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

    private fun refreshGuestDns(work: File) {
        val connectivity = app.getSystemService(ConnectivityManager::class.java)
        val addresses = connectivity?.activeNetwork?.let { connectivity.getLinkProperties(it)?.dnsServers }.orEmpty()
        val resolvers = guestIpv4Resolvers(addresses)
        work.resolve("resolv.conf").writeAtomically(resolvers.toByteArray(Charsets.US_ASCII))
    }

    private fun loadSettings(): QemuVmSettings = runCatching {
        QemuVmSettings(preferences.getInt("memoryMiB", 1024), preferences.getInt("cores", 2))
    }.getOrDefault(QemuVmSettings())

    private fun Throwable.vmDetail(): String = message?.take(240)?.filter { it == '\n' || !it.isISOControl() }
        ?: javaClass.simpleName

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
        val share: File? get() = export?.takeIf { ready.workspaceMounted }
    }

    companion object {
        private const val CHECK_WORKSPACE_MOUNT = "grep -q '^workspace /workspace 9p ' /proc/mounts"
        private val WAIT_FOR_GUEST_NETWORK = """
            for attempt in 1 2 3 4 5 6 7 8 9 10; do
                if ip -4 route show default | grep -q '^default via 10\.0\.3\.2 ' &&
                    grep -qx 'nameserver 10\.0\.3\.3' /etc/resolv.conf; then
                    exit 0
                fi
                sleep 1
            done
            exit 1
        """.trimIndent()
    }
}

internal fun guestIpv4Resolvers(addresses: List<InetAddress>): String {
    val resolvers = addresses.filterIsInstance<Inet4Address>()
        .filterNot { it.isAnyLocalAddress || it.isMulticastAddress }
        .mapNotNull { it.hostAddress }.distinct().take(8)
    if (resolvers.isEmpty()) throw LinuxTransportException(LinuxTransportFailure.NoIpv4Dns)
    return resolvers.joinToString(separator = "") { "nameserver $it\n" }
}
