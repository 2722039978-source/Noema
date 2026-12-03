package dev.noema.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativePdfDeviceTest {
    @Test fun reopensBothGeneratedPagesUsingNativeRenderer() = runBlocking {
        val bytes = generatePdf(listOf("第一页", "Second page"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals(2, pdfPageCount(context, bytes))
        assertNull(pdfPageCount(context, "%PDF-invalid".encodeToByteArray()))
        withPdfRenderer(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, bytes) { renderer ->
            assertEquals(2, renderer.pageCount)
            renderer.openPage(1).use { page -> assertEquals(595, page.width) }
        }
    }
}
