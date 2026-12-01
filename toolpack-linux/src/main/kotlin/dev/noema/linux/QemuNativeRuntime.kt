package dev.noema.linux

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal class QemuNativeRuntime(
    private val libraryDirectory: File,
    private val workDirectory: File,
) {
    val system = libraryDirectory.resolve("libqemu-system-aarch64.so")
    private val img = libraryDirectory.resolve("libqemu-img.so")
    val available: Boolean get() = system.isFile && system.canExecute() && img.isFile && img.canExecute()

    fun supports9p(checkActive: () -> Unit): Boolean =
        run(listOf(system.path, "-device", "help"), 15, checkActive)
            .lineSequence().any { it.startsWith("name \"virtio-9p-pci\"") }

    fun imageCommand(vararg arguments: String, checkActive: () -> Unit): String =
        run(listOf(img.path, *arguments), 60, checkActive)

    fun start(arguments: List<String>, runDirectory: File, serial: QemuSerialOutput): Process {
        val process = builder(listOf("/system/bin/sh", "-c", WATCH_OWNER, "noema-qemu") + arguments, runDirectory).start()
        thread(isDaemon = true, name = "Noema QEMU serial") {
            try {
                process.inputStream.use { input ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        serial.append(buffer, count)
                    }
                }
            } catch (_: IOException) {
                // Terminating a process also closes its stream.
            }
        }
        return process
    }

    fun terminate(process: Process) {
        runCatching { process.outputStream.close() }
        if (process.isAlive && !process.waitFor(250, TimeUnit.MILLISECONDS)) process.destroyForcibly()
        if (process.isAlive && !process.waitFor(2, TimeUnit.SECONDS)) throw IOException("QEMU process did not stop")
    }

    private fun run(arguments: List<String>, timeoutSeconds: Long, checkActive: () -> Unit): String {
        workDirectory.ensureDirectory()
        checkActive()
        val process = builder(arguments, workDirectory).start()
        val output = ByteArrayOutputStream()
        val reader = thread(isDaemon = true, name = "Noema QEMU command output") {
            try {
                process.inputStream.use { input ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (output.size() <= MAX_COMMAND_OUTPUT) output.write(buffer, 0, count)
                    }
                }
            } catch (_: IOException) {
                // The caller closes the pipe on cancellation.
            }
        }
        try {
            process.outputStream.close()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
            while (!process.waitFor(100, TimeUnit.MILLISECONDS)) {
                checkActive()
                if (System.nanoTime() >= deadline) throw IOException("QEMU command timed out")
            }
            reader.join(1000)
            if (reader.isAlive || output.size() > MAX_COMMAND_OUTPUT) throw IOException("QEMU command output exceeded its bound")
            val text = output.toString(Charsets.UTF_8.name())
            if (process.exitValue() != 0) throw IOException(text.trim().takeLast(240).ifBlank { "QEMU command failed" })
            return text
        } finally {
            terminate(process)
        }
    }

    private fun builder(arguments: List<String>, directory: File): ProcessBuilder = ProcessBuilder(arguments)
        .directory(directory)
        .redirectErrorStream(true)
        .apply {
            environment().remove("LD_PRELOAD")
            environment()["LD_LIBRARY_PATH"] = libraryDirectory.path
            environment()["HOME"] = directory.path
            environment()["TMPDIR"] = directory.path
        }

    companion object {
        private const val MAX_COMMAND_OUTPUT = 512 * 1024

        // A pipe to the app stays open for the VM's lifetime. EOF also stops a VM after app process death.
        // The process start time prevents the watcher from targeting a reused PID.
        private val WATCH_OWNER = """
            owner=${'$'}${'$'}
            read_stamp() {
                IFS= read -r process_stat < "/proc/${'$'}1/stat" || return 1
                stat_fields=${'$'}{process_stat##*) }
                set -- ${'$'}stat_fields
                [ -n "${'$'}{20}" ] || return 1
                printf '%s\n' "${'$'}{20}"
            }
            stamp=${'$'}(read_stamp "${'$'}owner") || exit 126
            exec 3<&0
            (
                IFS= read -r closed <&3
                current=${'$'}(read_stamp "${'$'}owner") || exit 0
                [ "${'$'}current" = "${'$'}stamp" ] && kill -KILL "${'$'}owner" 2>/dev/null
            ) 3<&3 &
            exec 3<&-
            exec "${'$'}@" </dev/null
        """.trimIndent()
    }
}
