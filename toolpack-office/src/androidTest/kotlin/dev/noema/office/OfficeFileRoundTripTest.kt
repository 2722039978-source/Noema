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
                val rows = listOf(listOf("指标", "数值", "备注"), listOf("收入", "36"))
                val page = when (format) {
                    OfficeFormat.Pptx -> OfficePage("演示文稿", rows, SlideLayout.Picture, "经营数据",
                        image = SlideImage("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGPgEpEDAABoAD1UCKP3AAAAAElFTkSuQmCC", "样本"),
                        notes = "复核趋势\n核对来源")
                    OfficeFormat.Docx -> OfficePage("经营报告", rows + listOf(listOf("结论")), subtitle = "经营数据",
                        paragraphs = listOf(WordParagraph(3, listOf(WordTextRun("结论", bold = true)), WordList.Bullet)))
                    OfficeFormat.Xlsx -> OfficePage("经营数据", rows)
                }
                val initial = OfficeEngine.generate(OfficeArguments(format, "sample", listOf(page), OfficeTheme.ForestSlate))
                val original = File(folder, "sample.${format.extension}")
                original.writeBytes(initial)
                val actual = original.readBytes()
                assertEquals(digest(initial), digest(actual))
                assertEquals(listOf(page), OfficeEngine.verify(format, actual).pages)

                val modified = OfficeEngine.edit(format, actual, "已编辑")
                val copy = File(folder, "updated.${format.extension}")
                copy.writeBytes(modified)
                val reopened = copy.readBytes()
                assertEquals(digest(modified), digest(reopened))
                val edited = OfficeEngine.verify(format, reopened).pages.single()
                val expected = if (format == OfficeFormat.Xlsx) {
                    page.copy(rows = listOf(listOf("已编辑", "数值", "备注"), rows.last()))
                } else {
                    page.copy(title = "已编辑")
                }
                assertEquals(expected, edited)
                assertFalse(actual.contentEquals(reopened))
                assertEquals(listOf(page), OfficeEngine.verify(format, original.readBytes()).pages)
            }
        } finally {
            folder.deleteRecursively()
        }
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
