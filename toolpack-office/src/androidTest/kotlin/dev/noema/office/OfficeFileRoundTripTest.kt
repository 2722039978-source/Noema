package dev.noema.office

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
class OfficeFileRoundTripTest {
    @Test fun threeFormatsReadBackAndEditIntoNewPrivateFiles() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val folder = Files.createTempDirectory(context.cacheDir.toPath(), "office-round-trip-").toFile()
        try {
            for (format in OfficeFormat.entries) {
                val page = OfficePage("Sample", listOf(listOf("Revenue", "36")))
                val initial = OfficeEngine.generate(OfficeArguments(format, "sample", listOf(page)))
                val original = File(folder, "sample.${format.extension}")
                original.writeBytes(initial)
                val actual = original.readBytes()
                assertEquals(digest(initial), digest(actual))
                assertEquals(listOf(page), OfficeEngine.verify(format, actual).pages)

                val modified = OfficeEngine.edit(format, actual, "Updated")
                val copy = File(folder, "updated.${format.extension}")
                copy.writeBytes(modified)
                val reopened = copy.readBytes()
                assertEquals(digest(modified), digest(reopened))
                val edited = OfficeEngine.verify(format, reopened).pages.single()
                assertEquals("Updated", if (format == OfficeFormat.Xlsx) edited.rows.first().first() else edited.title)
                assertFalse(actual.contentEquals(reopened))
                assertEquals(listOf(page), OfficeEngine.verify(format, original.readBytes()).pages)
            }
        } finally {
            folder.deleteRecursively()
        }
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
