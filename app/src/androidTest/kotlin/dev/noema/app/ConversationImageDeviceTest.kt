package dev.noema.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.noema.storage.MaxTurnImageBytes
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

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
            val imported = importConversationImage(context, capture.uri)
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
}
