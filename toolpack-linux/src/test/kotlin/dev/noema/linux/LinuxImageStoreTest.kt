package dev.noema.linux

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LinuxImageStoreTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun `verified archive installs atomically and survives reopening`() {
        val root = temp.newFolder()
        val store = LinuxImageStore(root)
        val bytes = archive()
        val sha = digest(bytes)
        val image = store.install(bytes.inputStream(), sha)
        assertEquals("3.23.3", image.version)
        assertEquals(sha, image.id)
        val reopened = LinuxImageStore(root).current()
        assertEquals(image, reopened)
        assertTrue(image.directory.resolve("alpine-base.qcow2").isFile)
        assertEquals(listOf(sha), root.resolve("images").list().orEmpty().toList())
    }

    @Test fun sameSizeKernelReplacementInvalidatesVerificationCache() {
        val store = LinuxImageStore(temp.newFolder())
        val installed = store.install(archive().inputStream())
        store.verify(installed) { }
        store.verify(installed) { }
        val file = installed.directory.resolve("vmlinuz-virt")
        val replacement = installed.directory.resolve("new-kernel")
        replacement.writeBytes(file.readBytes().also { it[0] = (it[0].toInt() xor 1).toByte() })
        replacement.setLastModified(file.lastModified())
        java.nio.file.Files.move(replacement.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        assertThrows(IOException::class.java) { store.verify(installed) { } }
    }

    @Test
    fun `bad outer digest or manifest digest keeps the previous image active`() {
        val store = LinuxImageStore(temp.newFolder())
        val installed = store.install(archive().inputStream())
        assertThrows(IOException::class.java) { store.install(archive().inputStream(), "0".repeat(64)) }
        val wrongDigest = archive(fileDigests = mapOf("vmlinuz-virt" to "0".repeat(64)))
        assertThrows(IOException::class.java) { store.install(wrongDigest.inputStream()) }
        assertEquals(installed, store.current())
    }

    @Test
    fun `traversal links duplicates oversized entries and appended tar payload are rejected`() {
        val root = temp.newFolder()
        val store = LinuxImageStore(root)
        val invalidArchives = listOf(
            archive(extras = listOf(Entry("../../other", byteArrayOf(1)))),
            archive(extras = listOf(Entry("initramfs-virt", byteArrayOf(1)))),
            archive(extras = listOf(Entry("vmlinuz-virt", byteArrayOf(), '2', link = "/app/secret")), remove = "vmlinuz-virt"),
            archive(extras = listOf(Entry("vmlinuz-virt", byteArrayOf(), declaredSize = 100L * 1024 * 1024)), remove = "vmlinuz-virt"),
            archive(appendPayload = true),
            archive() + byteArrayOf(1),
            archive() + archive(),
        )
        for (bytes in invalidArchives) {
            assertThrows(IOException::class.java) { store.install(bytes.inputStream()) }
            assertNull(store.current())
            assertFalse(root.resolve("other").exists())
            assertTrue(root.resolve("images").list().orEmpty().isEmpty())
        }
    }

    @Test
    fun `base image cannot point to a backing or external data file`() {
        val store = LinuxImageStore(temp.newFolder())
        val externalData = baseImage().apply { ByteBuffer.wrap(this).putLong(72, 4) }
        val externalHeader = baseImage().apply { ByteBuffer.wrap(this).putInt(104, 0x44415441).putInt(108, 8) }
        val backing = baseImage().apply { ByteBuffer.wrap(this).putLong(8, 300).putInt(16, 8) }
        for (image in listOf(externalData, externalHeader, backing)) {
            assertThrows(IOException::class.java) { store.install(archive(base = image).inputStream()) }
        }
        assertNull(store.current())
    }

    @Test
    fun `unknown manifest schema or duplicate object property is rejected`() {
        val store = LinuxImageStore(temp.newFolder())
        for (change in listOf<(String) -> String>(
            { it.replace("\"schemaVersion\":1", "\"schemaVersion\":2") },
            { it.replace("\"schemaVersion\":1", "\"schemaVersion\":1,\"schemaVersion\":1") },
        )) {
            assertThrows(IOException::class.java) { store.install(archive(manifestTransform = change).inputStream()) }
        }
    }

    @Test
    fun `guest reset removes its overlay and host pin while preserving the verified base`() {
        val root = temp.newFolder()
        val installed = LinuxImageStore(root).install(archive().inputStream())
        val disk = QemuVmDisk(installed, QemuNativeRuntime(root, root))
        val guest = disk.instance.ensureDirectory()
        guest.resolve("overlay.qcow2").writeBytes(byteArrayOf(1))
        val fingerprint = "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        disk.recordPin(fingerprint)
        disk.verifyPin(fingerprint)
        assertThrows(IOException::class.java) { disk.verifyPin(fingerprint.replace('A', 'B')) }
        disk.reset()
        assertFalse(guest.exists())
        assertEquals(installed, LinuxImageStore(root).current())
        assertTrue(disk.baseDisk.isFile)
    }

    @Test fun legacyGuestAndSnapshotsRemainPrivateAndCannotBeRestoredIntoTheNewGuest() {
        val root = temp.newFolder()
        val store = LinuxImageStore(root)
        val installed = store.install(archive().inputStream())
        assertFalse(installed.hasRetiredSystemDisk)
        val old = installed.directory.resolve("guest").ensureDirectory()
        val overlay = old.resolve("overlay.qcow2").apply { writeText("old workspace sectors and snapshots") }
        val pin = old.resolve("ssh-host-pin").apply { writeText("old fingerprint") }
        assertTrue(requireNotNull(store.current()).hasRetiredSystemDisk)
        val disk = QemuVmDisk(installed, QemuNativeRuntime(root, root))
        assertEquals(emptyList<String>(), disk.snapshots(null) {})
        assertThrows(IOException::class.java) { disk.restore("old-snapshot") {} }
        val fresh = disk.instance.ensureDirectory().resolve("overlay.qcow2").apply { writeText("fresh") }
        assertEquals(fresh, disk.prepare {})
        disk.recordPin("fresh fingerprint")
        disk.reset()
        assertFalse(fresh.exists())
        assertEquals("old workspace sectors and snapshots", overlay.readText())
        assertEquals("old fingerprint", pin.readText())
    }

    private fun archive(
        base: ByteArray = baseImage(),
        fileDigests: Map<String, String> = emptyMap(),
        extras: List<Entry> = emptyList(),
        remove: String? = null,
        appendPayload: Boolean = false,
        manifestTransform: (String) -> String = { it },
    ): ByteArray {
        val files = listOf(Entry("alpine-base.qcow2", base), Entry("vmlinuz-virt", byteArrayOf(1)), Entry("initramfs-virt", byteArrayOf(3)))
        val manifestFiles = files.joinToString(",") {
            "\"${it.name}\":{\"size\":${it.data.size},\"sha256\":\"${fileDigests[it.name] ?: digest(it.data)}\"}"
        }
        val manifest = """{"schemaVersion":1,"architecture":"aarch64","distribution":"alpine","version":"3.23.3","files":{$manifestFiles}}"""
        val stream = ByteArrayOutputStream()
        GZIPOutputStream(stream).use { gzip ->
            for (entry in files.filterNot { it.name == remove } + Entry("manifest.json", manifestTransform(manifest).toByteArray()) + extras) {
                gzip.write(entry.header())
                gzip.write(entry.data)
                gzip.write(ByteArray((512 - entry.data.size % 512) % 512))
            }
            gzip.write(ByteArray(1024))
            if (appendPayload) gzip.write(1)
        }
        return stream.toByteArray()
    }

    private data class Entry(
        val name: String,
        val data: ByteArray,
        val type: Char = '0',
        val link: String = "",
        val declaredSize: Long = data.size.toLong(),
    ) {
        fun header(): ByteArray = ByteArray(512).apply {
            name.toByteArray().copyInto(this)
            "0000600\u0000".toByteArray().copyInto(this, 100)
            declaredSize.toString(8).padStart(11, '0').toByteArray().copyInto(this, 124)
            fill(32, 148, 156)
            this[156] = type.code.toByte()
            link.toByteArray().copyInto(this, 157)
            "ustar\u000000".toByteArray().copyInto(this, 257)
            val checksum = sumOf { it.toInt() and 0xff }
            (checksum.toString(8).padStart(6, '0') + "\u0000 ").toByteArray().copyInto(this, 148)
        }
    }

    private fun baseImage(): ByteArray = ByteArray(262_144).also {
        ByteBuffer.wrap(it)
            .putInt(0, 0x514649fb).putInt(4, 3).putInt(20, 16).putLong(24, 4L * 1024 * 1024)
            .putInt(36, 1).putLong(40, 196_608).putLong(48, 65_536).putInt(56, 1)
            .putInt(96, 4).putInt(100, 104)
    }

    private fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }
}
