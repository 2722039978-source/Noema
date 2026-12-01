package dev.noema.linux

import java.io.IOException
import java.io.InputStream
import java.io.PushbackInputStream
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/** Unpacks one gzip member and verifies the trailer, including bytes buffered past deflate. */
internal class StrictGzipInputStream(input: InputStream) :
    InflaterInputStream(PushbackInputStream(input, BUFFER_SIZE), Inflater(true), BUFFER_SIZE) {
    private val source = `in` as PushbackInputStream
    private val checksum = CRC32()
    private var total = 0L
    private var finished = false

    init {
        try {
            readHeader()
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        if (finished) return -1
        val count = super.read(bytes, offset, length)
        if (count > 0) {
            checksum.update(bytes, offset, count)
            total += count
        } else if (count < 0) {
            if (!inf.finished()) throw IOException("Truncated Linux image gzip data")
            source.unread(buf, len - inf.remaining, inf.remaining)
            if (readWord(4) != checksum.value || readWord(4) != (total and 0xffffffffL) || source.read() != -1) {
                throw IOException("Invalid Linux image gzip trailer")
            }
            finished = true
        }
        return count
    }

    override fun close() {
        try {
            super.close()
        } finally {
            inf.end()
        }
    }

    private fun readHeader() {
        val headerCrc = CRC32()
        fun next() = readByte().also(headerCrc::update)
        if (next() != 0x1f || next() != 0x8b || next() != 8) throw IOException("Linux image requires gzip compression")
        val flags = next()
        if (flags and 0xe0 != 0) throw IOException("Invalid Linux image gzip header flags")
        repeat(6) { next() }
        if (flags and 4 != 0) {
            val size = next() or (next() shl 8)
            repeat(size) { next() }
        }
        for (flag in listOf(8, 16)) {
            if (flags and flag == 0) continue
            var length = 0
            while (next() != 0) {
                if (++length > 4096) throw IOException("Oversized Linux image gzip header field")
            }
        }
        if (flags and 2 != 0 && readWord(2) != (headerCrc.value and 0xffffL)) throw IOException("Invalid Linux image gzip header checksum")
    }

    private fun readWord(bytes: Int): Long = (0 until bytes).sumOf { readByte().toLong() shl (it * 8) }

    private fun readByte(): Int = source.read().also { if (it < 0) throw IOException("Truncated Linux image gzip stream") }

    companion object {
        private const val BUFFER_SIZE = 64 * 1024
    }
}
