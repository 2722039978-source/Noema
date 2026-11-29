package dev.noema.office

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class OfficeEngineTest {
    @Test fun nativeContentSurvivesWriteReopenEditAndSaveAsInEveryFormat() {
        for (format in OfficeFormat.entries) {
            val source = OfficeArguments(format, "sample", listOf(OfficePage("Report", listOf(listOf("One & two", "42")))))
            val first = OfficeEngine.generate(source)
            val before = OfficeEngine.verify(format, first)
            assertEquals(source.pages, before.pages)

            val edited = OfficeEngine.edit(format, first, "已编辑 <示例>")
            val after = OfficeEngine.verify(format, edited)
            assertNotEquals(first.contentHashCode(), edited.contentHashCode())
            if (format == OfficeFormat.Xlsx) assertEquals("已编辑 <示例>", after.pages.first().rows.first().first())
            else assertEquals("已编辑 <示例>", after.pages.first().title)
            assertEquals("42", after.pages.first().rows.first()[1])
            assertEquals(source.pages, OfficeEngine.verify(format, first).pages)
        }
    }

    @Test fun anExternalRelationshipAndDocumentTypeAreRejectedBeforeOpen() {
        val args = OfficeArguments(OfficeFormat.Docx, "sample", listOf(OfficePage("Title", listOf(listOf("Text")))))
        val bytes = OfficeEngine.generate(args)
        val external = rewrite(bytes, "_rels/.rels") { original -> original.replace("</Relationships>",
            "<Relationship Id=\"bad\" Type=\"urn:test\" Target=\"https://example.org/data\" TargetMode=\"External\"/></Relationships>") }
        val dtd = rewrite(bytes, "word/document.xml") { original ->
            original.replace("?>", "?><!DOCTYPE w:document [<!ENTITY x SYSTEM 'file:///etc/passwd'>]>")
        }
        assertThrows(IllegalArgumentException::class.java) { OfficeEngine.verify(OfficeFormat.Docx, external) }
        assertThrows(IllegalArgumentException::class.java) { OfficeEngine.verify(OfficeFormat.Docx, dtd) }
    }

    private fun rewrite(input: ByteArray, path: String, update: (String) -> String): ByteArray {
        val output = ByteArrayOutputStream()
        ZipInputStream(input.inputStream()).use { original ->
            ZipOutputStream(output).use { edited ->
                while (true) {
                    val entry = original.nextEntry ?: break
                    val bytes = original.readBytes()
                    edited.putNextEntry(ZipEntry(entry.name))
                    edited.write(if (entry.name == path) update(bytes.decodeToString()).encodeToByteArray() else bytes)
                    edited.closeEntry()
                }
            }
        }
        return output.toByteArray()
    }
}
