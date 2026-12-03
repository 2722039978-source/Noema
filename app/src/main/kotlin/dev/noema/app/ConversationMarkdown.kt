package dev.noema.app

internal sealed interface ConversationMarkdownBlock {
    data class Paragraph(val text: String) : ConversationMarkdownBlock
    data class Heading(val level: Int, val text: String) : ConversationMarkdownBlock
    data class ListItem(val marker: String, val depth: Int, val text: String) : ConversationMarkdownBlock
    data class Quote(val depth: Int, val text: String) : ConversationMarkdownBlock
    data class Code(val language: String?, val text: String) : ConversationMarkdownBlock
    data object Divider : ConversationMarkdownBlock
    data class Table(val rows: List<List<String>>) : ConversationMarkdownBlock
    data class Math(val expression: String) : ConversationMarkdownBlock
}

internal data class ConversationMarkdownSpan(val text: String, val bold: Boolean = false, val code: Boolean = false,
    val link: java.net.URI? = null, val literal: Boolean = false)

private val codeFence = Regex("""^[ \t]{0,3}(`{3,}|~{3,})[ \t]*([^\s`~]*).*$""")
private val languageId = Regex("""[a-zA-Z0-9_+.#-]{1,24}""")
private val heading = Regex("""^[ \t]{0,3}(#{1,6})[ \t]+(.+)$""")
private val closingHeading = Regex("""[ \t]+#+[ \t]*$""")
private val listItem = Regex("""^([ \t]*)([-+*]|\d{1,9}[.)])[ \t]+(.*)$""")
private val quotation = Regex("""^[ \t]*((?:>[ \t]*)+)(.*)$""")

internal fun parseConversationMarkdown(source: String): List<ConversationMarkdownBlock> = buildList {
    val lines = source.lines()
    val paragraph = mutableListOf<String>()
    val listIndents = mutableListOf<Int>()
    fun flushParagraph() {
        if (paragraph.isNotEmpty()) {
            add(ConversationMarkdownBlock.Paragraph(paragraph.joinToString("\n")))
            paragraph.clear()
        }
    }

    var index = 0
    while (index < lines.size) {
        val line = lines[index++]
        if (line.trim().matches(horizontalRule)) {
            flushParagraph()
            add(ConversationMarkdownBlock.Divider)
            continue
        }
        if ('|' in line && index < lines.size && tableCells(lines[index]).let { cells ->
                cells.isNotEmpty() && cells.size == tableCells(line).size && cells.all { it.matches(tableDelimiter) }
            }) {
            flushParagraph()
            val rows = mutableListOf(tableCells(line))
            index++
            while (index < lines.size && '|' in lines[index] && lines[index].isNotBlank()) rows += tableCells(lines[index++])
            add(ConversationMarkdownBlock.Table(rows))
            continue
        }
        val trimmed = line.trim()
        if (trimmed.length > 4 && trimmed.startsWith("$$") && trimmed.endsWith("$$")) {
            flushParagraph()
            add(ConversationMarkdownBlock.Math(trimmed.substring(2, trimmed.length - 2)))
            continue
        }
        if (trimmed == "$$") {
            val end = (index until lines.size).firstOrNull { lines[it].trim() == "$$" }
            if (end != null) {
                flushParagraph()
                add(ConversationMarkdownBlock.Math(lines.subList(index, end).joinToString("\n")))
                index = end + 1
                continue
            }
        }
        if (line.isBlank()) {
            flushParagraph()
            continue
        }
        val listMatch = listItem.matchEntire(line)
        if (listMatch != null) {
            flushParagraph()
            val (indentation, marker, text) = listMatch.destructured
            val indent = indentation.fold(0) { count, char -> if (char == '\t') (count / 4 + 1) * 4 else count + 1 }
            while (listIndents.lastOrNull()?.let { it > indent } == true) listIndents.removeAt(listIndents.lastIndex)
            if (listIndents.lastOrNull() != indent) listIndents.add(indent)
            val task = taskMarker.matchEntire(text)
            val bullet = if (task != null) if (task.groupValues[1].isBlank()) "☐" else "☑" else if (marker.length == 1) "•" else marker
            add(ConversationMarkdownBlock.ListItem(bullet, listIndents.lastIndex, task?.groupValues?.get(2) ?: text))
            continue
        }
        listIndents.clear()
        val fence = codeFence.matchEntire(line)
        val headingMatch = heading.matchEntire(line)
        val quote = quotation.matchEntire(line)
        when {
            fence != null -> {
                flushParagraph()
                val (marker, info) = fence.destructured
                val start = index
                while (index < lines.size && !lines[index].closesFence(marker)) index++
                val language = info.takeIf(languageId::matches)
                add(ConversationMarkdownBlock.Code(language, lines.subList(start, index).joinToString("\n")))
                if (index < lines.size) index++
            }
            headingMatch != null -> {
                flushParagraph()
                val (marker, text) = headingMatch.destructured
                add(ConversationMarkdownBlock.Heading(marker.length, text.replace(closingHeading, "").trimEnd()))
            }
            quote != null -> {
                flushParagraph()
                val depth = quote.quoteDepth()
                val text = buildString {
                    append(quote.groupValues[2])
                    while (index < lines.size) {
                        val next = quotation.matchEntire(lines[index]) ?: break
                        if (next.quoteDepth() != depth) break
                        append('\n').append(next.groupValues[2])
                        index++
                    }
                }
                add(ConversationMarkdownBlock.Quote(depth, text))
            }
            else -> paragraph += line
        }
    }
    flushParagraph()
}

private val horizontalRule = Regex("""(?:-\s*){3,}|(?:\*\s*){3,}|(?:_\s*){3,}""")
private val tableDelimiter = Regex(""":?-{3,}:?""")
private val taskMarker = Regex("""\[([ xX])]\s+(.*)""")
private fun tableCells(line: String) = line.trim().removePrefix("|").removeSuffix("|")
    .split(Regex("""(?<!\\)\|""")).map { it.trim().replace("\\|", "|") }

private fun MatchResult.quoteDepth(): Int = groupValues[1].count { it == '>' }

private fun String.closesFence(marker: String): Boolean {
    val content = trimStart(' ', '\t')
    return length - content.length <= 3 && content.startsWith(marker) && content.trimStart(marker.first()).isBlank()
}

private val linkMarker = Regex("""\[([^\]\n]{1,256})]\((https://[^)\s]{1,4096})\)""")
private val inlineMarker = Regex("""\\[\\`*_]|\[|`+|\*\*|__""")
private val backticks = Regex("`+")

internal fun parseConversationMarkdownSpans(source: String): List<ConversationMarkdownSpan> {
    val closingTicks = mutableMapOf<Int, Int>()
    val nextTick = mutableMapOf<Int, Int>()
    backticks.findAll(source).toList().asReversed().forEach { marker ->
        val length = marker.value.length
        nextTick.put(length, marker.range.first)?.let { close -> closingTicks[marker.range.first] = close }
    }

    val spans = mutableListOf<ConversationMarkdownSpan>()
    val emphasized = mutableListOf<ConversationMarkdownSpan>()
    var boldMarker: String? = null
    val plain = StringBuilder()
    fun addSpan(text: String, code: Boolean = false, literal: Boolean = false) {
        val bold = boldMarker != null
        (if (bold) emphasized else spans).add(ConversationMarkdownSpan(text, bold, code, literal = literal))
    }
    fun flushPlain() {
        if (plain.isNotEmpty()) {
            addSpan(plain.toString())
            plain.clear()
        }
    }

    var index = 0
    while (index < source.length) {
        val match = inlineMarker.find(source, index) ?: break
        val marker = match.value
        val start = match.range.first
        val end = match.range.last + 1
        plain.append(source, index, start)
        index = end
        when (marker.first()) {
            '\\' -> {
                flushPlain()
                addSpan(marker.last().toString(), literal = true)
            }
            '[' -> {
                val matchLink = linkMarker.matchAt(source, start)
                val link = matchLink?.groupValues?.get(2)?.let(::webLink)
                if (link == null) plain.append('[') else {
                    flushPlain()
                    val label = parseConversationMarkdownSpans(matchLink.groupValues[1])
                    val destination = if (boldMarker != null) emphasized else spans
                    destination += label.map { it.copy(bold = boldMarker != null || it.bold, link = link) }
                    index = matchLink.range.last + 1
                }
            }
            '`' -> {
                val close = closingTicks[start]
                if (close != null) {
                    flushPlain()
                    addSpan(source.substring(end, close).replace('\n', ' '), code = true)
                    index = close + marker.length
                } else plain.append(marker)
            }
            else -> when {
                boldMarker == marker && source.canEmphasize(start - 1, end, marker) -> {
                    flushPlain()
                    spans.addAll(emphasized)
                    emphasized.clear()
                    boldMarker = null
                }
                boldMarker == null && source.canEmphasize(end, start - 1, marker) -> {
                    flushPlain()
                    boldMarker = marker
                }
                else -> plain.append(marker)
            }
        }
    }
    plain.append(source, index, source.length)
    flushPlain()
    boldMarker?.let { unclosed ->
        spans.add(ConversationMarkdownSpan(unclosed))
        emphasized.forEach { spans.add(it.copy(bold = false)) }
    }

    return buildList {
        val combined = StringBuilder()
        var previous: ConversationMarkdownSpan? = null
        for (span in spans) {
            val last = previous
            if (last != null && (last.bold != span.bold || last.code || span.code || last.link != span.link || last.literal != span.literal)) {
                add(last.copy(text = combined.toString()))
                combined.clear()
            }
            combined.append(span.text)
            previous = span
        }
        previous?.let { add(it.copy(text = combined.toString())) }
    }
}

private fun String.canEmphasize(inner: Int, outer: Int, marker: String): Boolean =
    getOrNull(inner)?.isWhitespace() == false && (marker == "**" || getOrNull(outer)?.isLetterOrDigit() != true)
