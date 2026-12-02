package dev.noema.linux

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

internal class QemuWorkspaceExchange(val directory: File) {
    fun create(): File = Files.createTempDirectory(directory.ensureDirectory().toPath(), "boot-").toFile()

    /** The guest process must have exited before walking its former export. */
    fun retire(export: File) {
        val path = export.toPath().normalize()
        require(path.parent == directory.toPath().normalize() && export.name.startsWith("boot-")) { "Unexpected Linux guest export path" }
        QemuRuntimeTreeCleanup {}.remove(path)
    }
}

/** Run under the VM lock, after the previous process and its export have been released. */
internal fun retireOrphanedLinuxRuntime(root: File, checkActive: () -> Unit) {
    fun entries(directory: File): List<File> =
        if (Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) directory.listFiles().orEmpty().toList()
        else emptyList()

    fun retire(directory: File, matches: (File) -> Boolean) {
        for (entry in entries(directory).filter(matches)) {
            try {
                QemuRuntimeTreeCleanup(checkActive).remove(entry.toPath())
            } catch (_: IOException) {
                // Leave an inaccessible orphan in place and continue with the other trees.
            }
        }
    }

    if (!Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) return
    val exchange = root.resolve("exchange")
    val images = root.resolve("images")
    retire(root) { it.name.startsWith("vm-") }
    retire(exchange) { it.name.startsWith("boot-") }
    retire(root.resolve("versions-to-share")) { true }
    if (Files.isDirectory(exchange.toPath(), LinkOption.NOFOLLOW_LINKS)) {
        retire(exchange.resolve("versions-to-share")) { true }
    }
    retire(images) { it.name.startsWith(".staging-") || it.name.startsWith(".reset-") }
    for (image in entries(images).filter { ImageDirectory.matches(it.name) }) {
        retire(image) { it.name.startsWith(".reset-") }
    }
}

private val ImageDirectory = Regex("[a-f0-9]{64}")

internal class QemuRuntimeTreeCleanup(private val checkActive: () -> Unit) : SimpleFileVisitor<Path>() {
    private var deleteFailure: IOException? = null

    fun remove(path: Path) {
        Files.walkFileTree(path, this)
        deleteFailure?.let { throw it }
    }

    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
        checkActive()
        return FileVisitResult.CONTINUE
    }

    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult = removeEntry(file)

    // A child can disappear during traversal. Try unlinking without following it, and still visit its siblings.
    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = removeEntry(file)

    override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult = removeEntry(dir)

    private fun removeEntry(path: Path): FileVisitResult {
        checkActive()
        try {
            Files.deleteIfExists(path)
        } catch (failure: IOException) {
            if (deleteFailure == null) deleteFailure = failure
        }
        return FileVisitResult.CONTINUE
    }
}
