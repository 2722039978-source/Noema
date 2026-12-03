package dev.noema.app

import dev.noema.linux.LinuxFileInfo
import dev.noema.linux.LinuxFileType
import dev.noema.linux.LinuxSftpWorkspace
import dev.noema.skills.PreviewKind
import dev.noema.skills.WorkspaceFileRef
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LinuxWorkbookExchangeTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun publishedSnapshotAndCheckedExportReopenAsAnOpenpyxlWorkbook() = runBlocking {
        val exchange = temporary.newFolder("exchange")
        val workspace = "w-" + "a".repeat(32)
        val job = "run-" + "c".repeat(16)
        val root = File(exchange, workspace).apply { check(mkdir()) }
        val input = "station,total\nAutumn,42\n".encodeToByteArray()
        val selected = LinuxWorkspaceSnapshot(emptyList(), mapOf("source.csv" to
            LinuxWorkspaceInput(WorkspaceFileRef("local", "source"), input, input.linuxSha256())))
        val remote = ReadOnlyMappedWorkspace(root)
        val bridge = LinuxWorkspaceBridge(fullTestStrings())
        var permitted = true
        val authorize: suspend () -> Unit = { check(permitted) }
        bridge.materialize(remote, job, selected, exchange, authorize)
        assertArrayEquals(input, File(root, "$job/source.csv").readBytes())
        val generated = requireNotNull(javaClass.getResourceAsStream("/workbooks/openpyxl.xlsx")).use { it.readBytes() }
        File(root, "$job/report.xlsx").writeBytes(generated)

        suspend fun collect() = bridge.collect(remote, job, selected, null, null, false, "export",
            listOf("report.xlsx"), false, authorize = authorize)
        permitted = false
        val reads = remote.reads
        assertTrue(runCatching { collect() }.exceptionOrNull() is IllegalStateException)
        assertEquals(reads, remote.reads)
        permitted = true
        val output = collect().files.single()
        assertEquals("report.xlsx", output.path)
        assertEquals(generated.linuxSha256(), output.bytes.linuxSha256())
        val (mime, preview) = linuxFileFormat(output.path, output.bytes)
        assertEquals(PreviewKind.Workbook, preview)
        assertEquals("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", mime)
        assertTrue(requireNotNull(extractOfficeAttachment(mime, output.bytes)).contains("openpyxl\t7\t=SUM(B1:B1)"))
        assertTrue(bridge.detach9p(exchange, remote, job))
        assertFalse(File(root, job).exists())
    }

    private class ReadOnlyMappedWorkspace(private val root: File) : LinuxSftpWorkspace {
        override val rootPath = "/mnt/noema-exchange/" + root.name
        var reads = 0
        override suspend fun stat(path: String): LinuxFileInfo? {
            val file = File(root, path)
            if (!file.exists()) return null
            return LinuxFileInfo(path, if (file.isFile) LinuxFileType.File else LinuxFileType.Directory, file.length(), 0)
        }
        override suspend fun read(path: String, maxBytes: Int): ByteArray {
            val file = File(root, path)
            require(file.isFile && file.length() <= maxBytes)
            reads++
            return file.readBytes()
        }
        override suspend fun mkdirs(path: String) { require(path.isEmpty() && root.isDirectory) }
        override suspend fun list(path: String, maxEntries: Int) = error("Only explicitly exported files may be read")
        override suspend fun put(path: String, bytes: ByteArray) = error("Expected atomic tree publication")
        override suspend fun remove(path: String) = error("Expected atomic detachment")
    }
}
