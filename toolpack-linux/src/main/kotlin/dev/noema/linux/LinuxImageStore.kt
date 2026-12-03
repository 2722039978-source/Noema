package dev.noema.linux

import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

@ConsistentCopyVisibility
data class LinuxInstalledImage internal constructor(
    val id: String,
    val version: String,
    internal val directory: File,
) {
    val hasRetiredSystemDisk = Files.isRegularFile(directory.resolve("guest/overlay.qcow2").toPath(), LinkOption.NOFOLLOW_LINKS)
    val architecture: String get() = "aarch64"
    val distribution: String get() = "alpine"
    val sha256: String get() = id
}

internal class LinuxImageStore(private val root: File) {
    private data class Verification(val imageId: String, val files: Map<String, Map<String, Any>>)
    private var verified: Verification? = null
    private val images get() = root.resolve("images")
    private val pointer get() = root.resolve("active-image")

    fun current(): LinuxInstalledImage? = try {
        if (!Files.isRegularFile(pointer.toPath(), LinkOption.NOFOLLOW_LINKS) || pointer.length() != 64L) null
        else find(pointer.readText(Charsets.US_ASCII))
    } catch (_: IOException) {
        null
    }

    fun install(input: InputStream, expectedSha256: String? = null, checkActive: () -> Unit = {}): LinuxInstalledImage {
        require(expectedSha256 == null || SHA256.matches(expectedSha256)) { "Invalid expected SHA-256" }
        images.ensureDirectory()
        val stage = images.resolve(".staging-${UUID.randomUUID()}").ensureDirectory()
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val bounded = BoundedInputStream(input, MAX_ARCHIVE_BYTES)
            val observed = StrictGzipInputStream(DigestInputStream(bounded, digest)).use { gzip ->
                extract(gzip, stage, checkActive)
            }
            val sha = digest.digest().hexString()
            if (expectedSha256 != null && sha != expectedSha256) throw IOException("Linux image archive SHA-256 mismatch")
            val manifest = readManifest(stage)
            if (manifest.files != observed) throw IOException("Linux image file SHA-256 or size mismatch")
            Qcow2BaseImage.validate(stage.resolve(BASE_DISK))
            checkActive()
            val installed = images.resolve(sha)
            if (installed.exists()) {
                if (readManifest(installed) != manifest) throw IOException("Installed Linux image manifest has changed")
                validateFiles(installed, manifest, checkActive)
            } else {
                if (!stage.resolve(BASE_DISK).setReadOnly()) throw IOException("Cannot protect the guest base image")
                Files.move(stage.toPath(), installed.toPath(), StandardCopyOption.ATOMIC_MOVE)
            }
            pointer.writeAtomically(sha.toByteArray(Charsets.US_ASCII))
            return LinuxInstalledImage(sha, manifest.version, installed)
        } finally {
            stage.deleteRecursively()
        }
    }

    @Synchronized fun verify(image: LinuxInstalledImage, checkActive: () -> Unit) {
        checkActive()
        val manifest = readManifest(image.directory)
        if (manifest.version != image.version) throw IOException("Linux image manifest changed")
        val files = manifest.files.keys + MANIFEST
        val before = imageMetadata(image, files)
        if (before != null && before == verified) return
        verified = null
        validateFiles(image.directory, manifest, checkActive)
        Qcow2BaseImage.validate(image.directory.resolve(BASE_DISK))
        val after = imageMetadata(image, files)
        if (before != after) throw IOException("Linux image changed during verification")
        verified = after
    }

    /** ctime and device/inode identify replacement or same-size rewrites even when mtime was restored. */
    private fun imageMetadata(image: LinuxInstalledImage, files: Set<String>): Verification? = try {
        Verification(image.id, files.associateWith { name ->
            val path = image.directory.resolve(name).toPath()
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw IOException("Linux image entry is not a file")
            Files.readAttributes(path, "unix:dev,ino,ctime,size", LinkOption.NOFOLLOW_LINKS)
        })
    } catch (_: UnsupportedOperationException) { null } catch (_: IllegalArgumentException) { null }

    private fun find(sha: String): LinuxInstalledImage? {
        if (!SHA256.matches(sha)) return null
        val directory = images.resolve(sha)
        if (!Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        val manifest = readManifest(directory)
        return LinuxInstalledImage(sha, manifest.version, directory)
    }

    private fun validateFiles(directory: File, manifest: Manifest, checkActive: () -> Unit) {
        if (!Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) throw IOException("Invalid Linux image directory")
        for ((name, expected) in manifest.files) {
            val file = directory.resolve(name)
            if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) || file.length() != expected.size) {
                throw IOException("Linux image file has changed: $name")
            }
            val computed = file.inputStream().use { input -> readFile(input, expected.size, null, checkActive) }
            if (computed != expected) throw IOException("Linux image file has changed: $name")
        }
    }

    private fun extract(input: InputStream, stage: File, checkActive: () -> Unit): Map<String, FileIdentity> {
        val observed = linkedMapOf<String, FileIdentity>()
        val header = ByteArray(TAR_BLOCK_BYTES)
        while (true) {
            checkActive()
            input.readExactly(header, header.size)
            if (header.isZero()) {
                input.readExactly(header, header.size)
                if (!header.isZero()) throw IOException("Incomplete Linux image tar trailer")
                break
            }
            val (name, size) = tarEntry(header)
            if (name in observed) throw IOException("Duplicate Linux image archive entry: $name")
            FileOutputStream(stage.resolve(name)).use { output ->
                observed[name] = readFile(input, size, output, checkActive)
                output.fd.sync()
            }
            val padding = ((TAR_BLOCK_BYTES - size % TAR_BLOCK_BYTES) % TAR_BLOCK_BYTES).toInt()
            input.readExactly(header, padding)
            if (!header.isZero(0, padding)) throw IOException("Nonzero Linux image tar padding")
        }
        var padding = 0
        while (true) {
            val count = input.read(header)
            if (count < 0) break
            padding += count
            if (padding > MAX_TAR_PADDING || !header.isZero(0, count)) throw IOException("Unexpected data after Linux image archive")
        }
        if (observed.keys != ENTRY_LIMITS.keys) throw IOException("Missing Linux image archive files")
        observed.remove(MANIFEST)
        return observed
    }

    private fun tarEntry(header: ByteArray): Pair<String, Long> {
        if (header.copyOfRange(257, 265).toString(Charsets.US_ASCII) != "ustar\u000000" ||
            header[156] !in byteArrayOf(0, '0'.code.toByte()) || !header.isZero(157, 257) || !header.isZero(345, 500)) {
            throw IOException("Linux image must contain flat, regular USTAR files")
        }
        val checksum = header.indices.sumOf { index -> if (index in 148..155) 32 else header[index].toInt() and 0xff }
        if (header.octal(148, 156) != checksum.toLong()) throw IOException("Invalid Linux image tar checksum")
        val nameEnd = (0 until 100).firstOrNull { header[it] == 0.toByte() } ?: 100
        if (!header.isZero(nameEnd, 100)) throw IOException("Invalid Linux image tar name")
        val name = header.copyOfRange(0, nameEnd).toString(Charsets.US_ASCII)
        val limit = ENTRY_LIMITS[name] ?: throw IOException("Unexpected Linux image archive entry")
        val size = header.octal(124, 136)
        if (size !in 1..limit) throw IOException("Linux image archive entry size is out of bounds: $name")
        return name to size
    }

    private fun readFile(
        input: InputStream,
        size: Long,
        output: FileOutputStream?,
        checkActive: () -> Unit,
    ): FileIdentity {
        var remaining = size
        val buffer = ByteArray(64 * 1024)
        val digest = MessageDigest.getInstance("SHA-256")
        while (remaining > 0) {
            checkActive()
            val count = minOf(remaining, buffer.size.toLong()).toInt()
            input.readExactly(buffer, count)
            digest.update(buffer, 0, count)
            output?.write(buffer, 0, count)
            remaining -= count
        }
        return FileIdentity(size, digest.digest().hexString())
    }

    private fun readManifest(directory: File): Manifest {
        val manifest = directory.resolve(MANIFEST)
        if (!Files.isRegularFile(manifest.toPath(), LinkOption.NOFOLLOW_LINKS) || manifest.length() !in 1..ENTRY_LIMITS.getValue(MANIFEST)) {
            throw IOException("Missing or oversized Linux image manifest")
        }
        val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(manifest.readBytes())).toString()
        val json = try {
            rejectRepeatedJsonKeys(text)
            Json.parseToJsonElement(text) as? JsonObject
        } catch (failure: IllegalArgumentException) {
            throw IOException("Invalid Linux image manifest", failure)
        } ?: throw IOException("Invalid Linux image manifest")
        if (json.keys != setOf("schemaVersion", "architecture", "distribution", "version", "files") ||
            json.integer("schemaVersion") != 1L || json.string("architecture") != "aarch64" || json.string("distribution") != "alpine") {
            throw IOException("Unsupported Linux image manifest schema, distribution or architecture")
        }
        val version = json.string("version")
        if (version == null || !VERSION.matches(version)) throw IOException("Invalid Alpine version")
        val files = json["files"] as? JsonObject ?: throw IOException("Missing Linux image file manifest")
        if (files.keys != ENTRY_LIMITS.keys - MANIFEST) throw IOException("Unexpected Linux image manifest files")
        return Manifest(version, files.mapValues { (name, value) ->
            val properties = value as? JsonObject ?: throw IOException("Invalid Linux image file manifest: $name")
            val size = properties.integer("size")
            val sha = properties.string("sha256")
            if (properties.keys != setOf("size", "sha256") || size == null || size !in 1..ENTRY_LIMITS.getValue(name) ||
                sha == null || !SHA256.matches(sha)) throw IOException("Invalid Linux image file manifest: $name")
            FileIdentity(size, sha)
        })
    }

    private data class FileIdentity(val size: Long, val sha256: String)
    private data class Manifest(val version: String, val files: Map<String, FileIdentity>)

    companion object {
        const val BASE_DISK = "alpine-base.qcow2"
        const val KERNEL = "vmlinuz-virt"
        const val INITRAMFS = "initramfs-virt"
        private const val MANIFEST = "manifest.json"
        private const val MIB = 1024L * 1024
        private const val MAX_ARCHIVE_BYTES = 4_300 * MIB
        private const val TAR_BLOCK_BYTES = 512
        private const val MAX_TAR_PADDING = 64 * 1024
        private val SHA256 = Regex("[0-9a-f]{64}")
        private val VERSION = Regex("[0-9]{1,4}(\\.[0-9]{1,4}){1,3}")
        private val ENTRY_LIMITS = mapOf(BASE_DISK to (4_096 * MIB), KERNEL to (64 * MIB), INITRAMFS to (128 * MIB), MANIFEST to 16_384L)
    }
}

internal fun File.ensureDirectory(): File = also {
    if (!mkdirs() && !Files.isDirectory(toPath(), LinkOption.NOFOLLOW_LINKS)) throw IOException("Cannot create Linux sandbox directory")
}

internal fun File.writeAtomically(bytes: ByteArray) {
    val stage = parentFile!!.resolve(".writing-${UUID.randomUUID()}")
    try {
        FileOutputStream(stage).use { output ->
            output.write(bytes)
            output.fd.sync()
        }
        Files.move(stage.toPath(), toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        stage.delete()
    }
}

private fun ByteArray.octal(from: Int, to: Int): Long = copyOfRange(from, to).toString(Charsets.US_ASCII)
    .trim(' ', '\u0000').takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'7' } }?.toLongOrNull(8)
    ?: throw IOException("Invalid Linux image tar number")

private fun ByteArray.isZero(from: Int = 0, to: Int = size) = (from until to).all { this[it] == 0.toByte() }

private fun JsonObject.integer(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun ByteArray.hexString(): String = joinToString("") { "%02x".format(it) }

private fun InputStream.readExactly(bytes: ByteArray, length: Int) {
    var position = 0
    while (position < length) {
        val count = read(bytes, position, length - position)
        if (count <= 0) throw EOFException("Truncated Linux image archive")
        position += count
    }
}

private class BoundedInputStream(input: InputStream, private var remaining: Long) : FilterInputStream(input) {
    override fun read(): Int = super.read().also {
        if (it >= 0 && --remaining < 0) throw IOException("Linux image archive exceeds compressed size limit")
    }

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int = super.read(bytes, offset, minOf(length.toLong(), remaining + 1).toInt()).also {
        if (it > 0) remaining -= it
        if (remaining < 0) throw IOException("Linux image archive exceeds compressed size limit")
    }
}

// JsonObject keeps the last value of a duplicate key. Reject ambiguity before decoding the manifest.
private fun rejectRepeatedJsonKeys(text: String) {
    val scopes = mutableListOf<MutableSet<String>?>()
    var index = 0
    while (index < text.length) {
        when (text[index]) {
            '{' -> scopes.add(mutableSetOf())
            '[' -> scopes.add(null)
            '}', ']' -> if (scopes.isNotEmpty()) scopes.removeAt(scopes.lastIndex)
            '"' -> {
                val start = index++
                while (index < text.length && text[index] != '"') {
                    index += if (text[index] == '\\') 2 else 1
                }
                if (index >= text.length) throw IOException("Unterminated Linux image manifest string")
                var next = index + 1
                while (next < text.length && text[next].isWhitespace()) next++
                if (next < text.length && text[next] == ':') {
                    val key = (Json.parseToJsonElement(text.substring(start, index + 1)) as JsonPrimitive).content
                    if (scopes.lastOrNull()?.add(key) != true) throw IOException("Duplicate or misplaced Linux image manifest key")
                }
            }
        }
        if (scopes.size > 8) throw IOException("Linux image manifest is nested too deeply")
        index++
    }
}

internal object Qcow2BaseImage {
    fun validate(file: File) = RandomAccessFile(file, "r").use { input ->
        if (input.length() < 72 || input.readInt() != 0x514649fb) throw IOException("Invalid QCOW2 guest base")
        val version = input.readInt()
        if (version !in 2..3 || input.readLong() != 0L || input.readInt() != 0) throw IOException("QCOW2 base has a backing file or unsupported version")
        val clusterBits = input.readInt()
        val virtualBytes = input.readLong()
        if (clusterBits !in 9..21 || virtualBytes !in 512..(16L * 1024 * 1024 * 1024) || virtualBytes % 512 != 0L || input.readInt() != 0) {
            throw IOException("QCOW2 base is encrypted or its size is unsupported")
        }
        val clusterBytes = 1L shl clusterBits
        val l1Entries = input.readInt()
        val l1Offset = input.readLong()
        val refcountsOffset = input.readLong()
        val refcountClusters = input.readInt()
        val snapshots = input.readInt()
        val snapshotOffset = input.readLong()
        fun fits(offset: Long, size: Long): Boolean = offset >= clusterBytes && offset % clusterBytes == 0L &&
            size > 0 && offset <= input.length() && size <= input.length() - offset
        if (!fits(l1Offset, l1Entries * 8L) || !fits(refcountsOffset, refcountClusters * clusterBytes) || snapshots != 0 || snapshotOffset != 0L) {
            throw IOException("QCOW2 base has snapshots or invalid metadata extents")
        }
        if (version == 3) {
            val incompatible = input.readLong()
            val compatible = input.readLong()
            val autoclear = input.readLong()
            val refcountOrder = input.readInt()
            val headerLength = input.readInt()
            if (incompatible != 0L || compatible !in 0L..1L || autoclear != 0L || refcountOrder != 4 ||
                headerLength !in 104..clusterBytes || headerLength % 8 != 0) {
                throw IOException("QCOW2 base has unsupported features or external data")
            }
            input.seek(headerLength.toLong())
        }
        while (input.filePointer + 8 <= clusterBytes) {
            val extension = input.readInt()
            val length = input.readInt().toLong()
            if (extension == 0 && length == 0L) return@use
            // QEMU adds its feature name table to a normal, self-contained QCOW2 image.
            if (extension != 0x6803f857 || length <= 0 || length > clusterBytes - input.filePointer) {
                throw IOException("QCOW2 base contains an unsupported header extension")
            }
            input.seek(input.filePointer + ((length + 7) and -8L))
        }
        throw IOException("Invalid QCOW2 header extension boundary")
    }
}
