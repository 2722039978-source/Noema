package dev.noema.linux

import java.io.File
import java.nio.file.NoSuchFileException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class QemuRuntimeCleanupTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun startupRetiresWorkspaceAndImageDebrisOnly() {
        val root = temp.newFolder("linux")
        val digest = "a".repeat(64)
        val orphans = listOf("vm-crashed", "exchange/boot-crashed", "versions-to-share/old",
            "exchange/versions-to-share/retired-1", "images/.staging-1", "images/.reset-1", "images/$digest/.reset-1")
        val keep = listOf("settings", "exchange/notes", "images/$digest/guest", "images/custom/.reset-1")
        orphans.forEach { root.marker(it, "orphan") }
        keep.forEach { root.marker(it, "keep") }
        root.resolve("active-image").writeText(digest)

        repeat(2) { retireOrphanedLinuxRuntime(root) {} }

        orphans.forEach { assertFalse(it, root.resolve(it).exists()) }
        keep.forEach { assertEquals("keep", root.resolve("$it/data").readText()) }
        assertEquals(digest, root.resolve("active-image").readText())
    }

    @Test fun missingChildDoesNotPreventOtherFilesFromBeingRemoved() {
        val root = temp.newFolder("exchange")
        val exchange = QemuWorkspaceExchange(root)
        val export = exchange.create()
        export.marker("present", "can be removed")
        val missing = export.resolve("vanished").toPath()

        val visitor = QemuRuntimeTreeCleanup {}
        visitor.visitFileFailed(missing, NoSuchFileException(missing.toString()))
        visitor.remove(export.toPath())
        assertFalse(export.exists())
        exchange.retire(export)
        assertTrue(root.isDirectory)
    }

    private fun File.marker(directory: String, content: String) {
        resolve(directory).apply { assertTrue(mkdirs()) }.resolve("data").writeText(content)
    }
}
