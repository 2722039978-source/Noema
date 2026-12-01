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
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return
        Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, failure: IOException?): FileVisitResult {
                if (failure != null) throw failure
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }
}
