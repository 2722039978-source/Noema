package dev.noema.app

import org.junit.Assert.assertEquals
import org.junit.Test

class ConversationMarkdownTest {
    @Test
    fun tableTasksAndDividerPreserveEscapedPipesAndFallback() {
        val blocks = parseConversationMarkdown("|A|B|\n|:---|---:|\n|left\\|right|3|\n- [x] done\n- [ ] open\n---")
        assertEquals(ConversationMarkdownBlock.Table(listOf(listOf("A", "B"), listOf("left|right", "3"))), blocks.first())
        assertEquals(listOf("☑", "☐"), blocks.filterIsInstance<ConversationMarkdownBlock.ListItem>().map { it.marker })
        assertEquals(ConversationMarkdownBlock.Divider, blocks.last())
        assertEquals(listOf(ConversationMarkdownBlock.Paragraph("A|B\n--|---")), parseConversationMarkdown("A|B\n--|---"))
    }

    @Test
    fun linkTargetsRequireHttpsAndClearHostIdentity() {
        assertEquals("docs.example.org", webLink("https://docs.example.org/article")?.host)
        for (url in listOf("file:///private/secret", "javascript:alert(1)", "http://example.org", "https://docs.org@other.test/")) {
            assertEquals(null, webLink(url))
        }
        val spans = richInline.findAll("*italic* ~~old~~ [site](https://example.org)").toList()
        assertEquals(listOf("italic", "old", "site"), listOf(
            spans[0].groups["italic"]?.value, spans[1].groups["deleted"]?.value, spans[2].groups["label"]?.value))
    }

    @Test
    fun mathRendersRecognizedNotationAndPreservesUnknownCommands() {
        assertEquals("√(x²) × (a)/(b) \\custom", basicMath("\\sqrt{x^2} \\times \\frac{a}{b} \\custom"))
        assertEquals(ConversationMarkdownBlock.Math("x^2"), parseConversationMarkdown("$$\nx^2\n$$").single())
        assertEquals(ConversationMarkdownBlock.Paragraph("$$\nx"), parseConversationMarkdown("$$\nx").single())
    }

    @Test
    fun codeHighlightKeepsSourceOffsetsAcrossLanguagesAndUnknownFences() {
        val examples = listOf("kt" to "fun", "java" to "public", "python" to "def", "js" to "let", "ts" to "interface",
            "cpp" to "namespace", "csharp" to "using", "go" to "defer", "rust" to "match", "ruby" to "unless",
            "bash" to "then", "powershell" to "param", "sql" to "SELECT", "css" to "display", "swift" to "guard",
            "dart" to "late", "html" to "div")
        for ((language, keyword) in examples) {
            val text = "$keyword 42"
            assertEquals(listOf(keyword, "42"), syntaxTokens(text, language).map { text.substring(it.start, it.end) })
        }
        assertEquals(emptyList<SyntaxToken>(), syntaxTokens("anything", "unsupported"))
    }

    @Test fun currencyEscapesBoldLinkLabelsAndLanguageSpecificComments() {
        assertEquals(null, richInline.find("$5 and $15"))
        assertEquals("x^2", richInline.find("\$x^2\$")?.groups?.get("math")?.value)
        assertEquals(ConversationMarkdownBlock.Math("a+b"), parseConversationMarkdown("\$\$a+b\$\$").single())
        assertEquals(ConversationMarkdownSpan("bold", bold = true, link = java.net.URI("https://example.org")),
            parseConversationMarkdownSpans("[**bold**](https://example.org)").single())
        assertEquals(2, parseConversationMarkdownSpans("\\*literal\\*").count { it.literal && it.text == "*" })
        assertEquals(listOf(SyntaxKind.Keyword), syntaxTokens("i--; #include", "cpp").map { it.kind })
        assertEquals(SyntaxKind.Comment, syntaxTokens("-- real", "sql").single().kind)
        assertEquals(SyntaxKind.Comment, syntaxTokens("# real", "py").single().kind)
    }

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
