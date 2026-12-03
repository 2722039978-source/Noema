package dev.noema.app

import android.content.Context
import android.graphics.pdf.PdfRenderer
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import java.io.IOException

/** PdfRenderer needs a seekable descriptor. Serve the frozen bytes without creating a disk copy. */
internal fun pdfPageCount(context: Context, bytes: ByteArray): Int? {
    val storage = context.getSystemService(StorageManager::class.java) ?: return null
    val worker = HandlerThread("pdf-pages").apply { start() }
    return try {
        val source = object : ProxyFileDescriptorCallback() {
            override fun onGetSize() = bytes.size.toLong()
            override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                if (offset !in 0 until bytes.size.toLong()) return 0
                val start = offset.toInt()
                val count = minOf(size, data.size, bytes.size - start)
                bytes.copyInto(data, 0, start, start + count)
                return count
            }
            override fun onRelease() = Unit
        }
        storage.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, source, Handler(worker.looper)).use { fd ->
            PdfRenderer(fd).use { it.pageCount }
        }
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: SecurityException) {
        null
    } finally {
        worker.quitSafely()
    }
}
