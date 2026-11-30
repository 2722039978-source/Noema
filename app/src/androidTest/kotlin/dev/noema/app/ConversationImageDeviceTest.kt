package dev.noema.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.system.Os
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.noema.storage.MaxTurnImageBytes
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class ConversationImageDeviceTest {
    @Test
    fun cameraOutputIsReencodedWithinBoundsAndThePrivateFileIsRemoved() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val capture = CameraPhoto.create(context)
        val file = File(File(context.cacheDir, "conversation-camera"), requireNotNull(capture.uri.lastPathSegment))
        try {
            assertEquals("content", capture.uri.scheme)
            assertTrue(file.isFile)
            val fixture = Bitmap.createBitmap(2400, 1200, Bitmap.Config.ARGB_8888)
            try {
                requireNotNull(context.contentResolver.openOutputStream(capture.uri)).use {
                    assertTrue(fixture.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally {
                fixture.recycle()
            }
            val imported = capture.awaitImage()
            val restored = requireNotNull(CameraPhoto.restore(context, capture.uri))
            assertSame(imported, restored.awaitImage())
            assertEquals("image/png", imported.mime)
            assertTrue(imported.bytes.size in 1..MaxTurnImageBytes)
            val decoded = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(imported.bytes, 0, imported.bytes.size, decoded)
            assertTrue(decoded.outWidth in 1..2048 && decoded.outHeight in 1..2048)
            assertEquals(2f, decoded.outWidth.toFloat() / decoded.outHeight, .01f)
        } finally {
            capture.release()
        }
        assertFalse(file.exists())
    }

    @Test fun startupPreservesFreshOutputFromAnEarlierCameraProcess() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = previousProcessOutput(context)
        try {
            file.writeText("camera output")
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)

            CameraPhoto.clearStale(context)
            assertTrue(file.isFile)
            val restored = requireNotNull(CameraPhoto.restore(context, uri))
            assertEquals(uri, restored.uri)
            assertEquals("camera output", file.readText())
            restored.release()
            assertFalse(file.exists())
        } finally {
            file.delete()
        }
    }

    @Test fun expiredCameraOutputCannotBeRestoredAndIsPurgedAtStartup() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = previousProcessOutput(context)
        try {
            file.writeText("abandoned camera output")
            assertTrue(file.setLastModified(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(2)))
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)

            assertNull(CameraPhoto.restore(context, uri))
            CameraPhoto.clearStale(context)
            assertFalse(file.exists())
        } finally {
            file.delete()
        }
    }

    @Test fun restoredUriCannotAliasAnUnownedFile() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = previousProcessOutput(context)
        val outside = File.createTempFile("camera-target-", ".txt", context.cacheDir)
        val unowned = File(file.parentFile, "unowned-${UUID.randomUUID()}.jpg")
        try {
            unowned.writeText("unowned camera file")
            assertNull(CameraPhoto.restore(context, FileProvider.getUriForFile(context, "${context.packageName}.files", unowned)))
            outside.writeText("unrelated cache file")
            Os.symlink(outside.absolutePath, file.absolutePath)
            val uri = Uri.Builder().scheme("content").authority("${context.packageName}.files")
                .appendPath("conversation_camera").appendPath(file.name).build()

            assertNull(CameraPhoto.restore(context, uri))
            assertEquals("unrelated cache file", outside.readText())
        } finally {
            file.delete()
            outside.delete()
            unowned.delete()
        }
    }

    private fun previousProcessOutput(context: Context): File {
        val directory = File(context.cacheDir, "conversation-camera")
        check(directory.isDirectory || directory.mkdirs())
        return File(directory, "${UUID.randomUUID()}-123456.jpg")
    }
}
