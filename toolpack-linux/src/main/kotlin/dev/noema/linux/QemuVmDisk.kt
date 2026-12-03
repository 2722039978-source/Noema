package dev.noema.linux

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal class QemuVmDisk(image: LinuxInstalledImage, private val engine: QemuNativeRuntime) {
    // The old qcow2 and internal snapshots can contain recoverable workspace blocks.
    // Never use that disk as a backing image, including when restoring a snapshot.
    internal val instance = image.directory.resolve("guest-v2")
    private val overlay = instance.resolve("overlay.qcow2")
    private val hostPin = instance.resolve("ssh-host-pin")
    val baseDisk = image.directory.resolve(LinuxImageStore.BASE_DISK)

    fun prepare(checkActive: () -> Unit): File {
        instance.ensureDirectory()
        if (Files.exists(overlay.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(overlay.toPath(), LinkOption.NOFOLLOW_LINKS)) throw IOException("Invalid Linux guest overlay")
            return overlay
        }
        replaceOverlay { stage ->
            engine.imageCommand("create", "-f", "qcow2", "-F", "qcow2", "-b", baseDisk.path, stage.path, checkActive = checkActive)
        }
        return overlay
    }

    fun verifyPin(fingerprint: String) {
        if (!Files.exists(hostPin.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        if (!Files.isRegularFile(hostPin.toPath(), LinkOption.NOFOLLOW_LINKS) || hostPin.length() != fingerprint.length.toLong() ||
            hostPin.readText(Charsets.US_ASCII) != fingerprint) throw IOException("Linux guest host key changed; reset the guest to replace its identity")
    }

    fun recordPin(fingerprint: String) {
        verifyPin(fingerprint)
        if (!hostPin.exists()) hostPin.writeAtomically(fingerprint.toByteArray(Charsets.US_ASCII))
    }

    fun snapshots(monitor: QmpClient?, checkActive: () -> Unit): List<String> {
        val image = if (monitor != null) {
            val blocks = monitor.execute("query-block") as? JsonArray ?: throw IOException("QMP block state is missing")
            blocks.mapNotNull { (it as? JsonObject)?.obj("inserted") }
                .singleOrNull { it.text("node-name") == QemuCommandBuilder.OVERLAY_NODE }?.obj("image")
                ?: throw IOException("QMP guest disk is missing")
        } else {
            if (!Files.isRegularFile(overlay.toPath(), LinkOption.NOFOLLOW_LINKS)) return emptyList()
            val report = engine.imageCommand("info", "--output=json", "-f", "qcow2", overlay.path, checkActive = checkActive)
            try {
                Json.parseToJsonElement(report) as? JsonObject ?: throw IOException("Invalid QEMU guest disk state")
            } catch (failure: IllegalArgumentException) {
                throw IOException("Invalid QEMU guest disk state", failure)
            }
        }
        return image["snapshots"].snapshotNames()
    }

    fun restore(name: String, checkActive: () -> Unit) {
        if (name !in snapshots(null, checkActive)) throw IOException("Linux guest disk snapshot not found")
        replaceOverlay { stage ->
            overlay.inputStream().use { input ->
                stage.outputStream().use { output ->
                    val bytes = ByteArray(128 * 1024)
                    while (true) {
                        checkActive()
                        val count = input.read(bytes)
                        if (count < 0) break
                        output.write(bytes, 0, count)
                    }
                    output.fd.sync()
                }
            }
            engine.imageCommand("snapshot", "-a", name, "--image-opts", overlayFormatOption(stage), checkActive = checkActive)
        }
    }

    fun reset() {
        if (!Files.exists(instance.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        val discarded = instance.parentFile!!.resolve(".reset-${UUID.randomUUID()}")
        Files.move(instance.toPath(), discarded.toPath(), StandardCopyOption.ATOMIC_MOVE)
        discarded.deleteRecursively()
    }

    private fun replaceOverlay(write: (File) -> Unit) {
        val stage = instance.resolve(".overlay-${UUID.randomUUID()}.qcow2")
        try {
            write(stage)
            RandomAccessFile(stage, "rw").use { it.fd.sync() }
            Files.move(stage.toPath(), overlay.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            stage.delete()
        }
    }

    // qemu-img snapshot probes the format automatically. --image-opts keeps it fixed to QCOW2.
    private fun overlayFormatOption(stage: File) = "driver=qcow2,file.driver=file,file.filename=${stage.path.replace(",", ",,")}"

    private fun JsonElement?.snapshotNames(): List<String> = (this as? JsonArray).orEmpty()
        .mapNotNull { (it as? JsonObject)?.text("name")?.takeIf(SNAPSHOT_NAME::matches) }

    private fun JsonObject.obj(key: String) = get(key) as? JsonObject
    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    companion object {
        val SNAPSHOT_NAME = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,39}")
    }
}
