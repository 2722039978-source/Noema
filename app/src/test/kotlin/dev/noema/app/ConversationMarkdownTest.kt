package dev.noema.app

import org.junit.Assert.assertEquals
import org.junit.Test

class ConversationMarkdownTest {
    @Test
    fun headingsNestedListAndQuotesKeepTheirOrder() {
        val blocks = parseConversationMarkdown(
            """
            # 分析结果

            - 第一项
                1. 子项
            - 下一项
            > 一行
            > 另一行 **重点**
            """.trimIndent(),
        )
        assertEquals(
            listOf(
                ConversationMarkdownBlock.Heading(1, "分析结果"),
                ConversationMarkdownBlock.ListItem("•", 0, "第一项"),
                ConversationMarkdownBlock.ListItem("1.", 1, "子项"),
                ConversationMarkdownBlock.ListItem("•", 0, "下一项"),
                ConversationMarkdownBlock.Quote(1, "一行\n另一行 **重点**"),
            ),
            blocks,
        )
    }

    @Test
    fun unfinishedStreamingFencePreservesSourceWhitespaceAndLanguage() {
        val partial = "说明\n````kotlin\n    val example = \"```\"\n"
        assertEquals(
            listOf(
                ConversationMarkdownBlock.Paragraph("说明"),
                ConversationMarkdownBlock.Code("kotlin", "    val example = \"```\"\n"),
            ),
            parseConversationMarkdown(partial),
        )
        assertEquals(
            listOf(
                ConversationMarkdownBlock.Code(null, "# 保留代码\n  1. 保留缩进"),
                ConversationMarkdownBlock.Heading(2, "继续"),
            ),
            parseConversationMarkdown("~~~\n# 保留代码\n  1. 保留缩进\n~~~\n## 继续"),
        )
    }

    @Test
    fun inlineCodeKeepsLiteralMarkersAndBoldMayContainCode() {
        assertEquals(
            listOf(
                ConversationMarkdownSpan("先 "),
                ConversationMarkdownSpan("运行 ", bold = true),
                ConversationMarkdownSpan("a ** b", bold = true, code = true),
                ConversationMarkdownSpan("，保留 **未闭合"),
            ),
            parseConversationMarkdownSpans("先 **运行 `a ** b`**，保留 **未闭合"),
        )
    }
}
