package dev.noema.web

import okhttp3.HttpUrl
import java.util.Locale

private val tagName = Regex("^/?([a-zA-Z][a-zA-Z0-9:-]*)")
private val href = Regex("""\s+href\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
private val entities = Regex("""&(#x[0-9a-fA-F]{1,6}|#[0-9]{1,7}|amp|quot|lt|gt|nbsp|apos);""")
private val spaces = Regex("""\s+""")
private val hidden = setOf("script", "style", "head", "nav", "template", "noscript", "svg", "iframe", "form")
private fun decodeEntities(text: String) = entities.replace(text) { match ->
    val name = match.groupValues[1]
    when (name) {
        "amp" -> "&"
        "quot" -> "\""
        "apos" -> "'"
        "lt" -> "<"
        "gt" -> ">"
        "nbsp" -> " "
        else -> {
            val cp = if (name.startsWith("#x")) name.drop(2).toInt(16) else name.drop(1).toInt()
            if (Character.isValidCodePoint(cp) && cp !in 0xd800..0xdfff && !Character.isISOControl(cp))
                String(Character.toChars(cp)) else ""
        }
    }
}

/** Single forward scan. Quoted delimiters are consumed inside their tag. No DOM, scripts or asset loads. */
internal fun htmlMarkdown(html: String, base: HttpUrl): String {
    val out = StringBuilder()
    var position = 0
    var link: HttpUrl? = null
    var headerCells = 0
    var inPre = false
    fun line() {
        if (out.isNotEmpty() && out.last() != '\n') out.append('\n')
    }
    while (position < html.length) {
        require(out.length <= 1024 * 1024) { "网页正文超过上限" }
        val start = html.indexOf('<', position).let { if (it < 0) html.length else it }
        val text = decodeEntities(html.substring(position, start))
        out.append(if (inPre) text else text.replace(spaces, " "))
        if (start == html.length) break
        if (html.startsWith("<!--", start)) {
            val end = html.indexOf("-->", start + 4)
            if (end < 0) break
            position = end + 3
            continue
        }
        var i = start + 1
        if (i == html.length || !(html[i].isLetter() || html[i] in "/!?")) {
            out.append('<')
            position = i
            continue
        }
        var quote: Char? = null
        while (i < html.length) {
            val ch = html[i]
            if (quote != null) { if (ch == quote) quote = null }
            else if (ch == '"' || ch == '\'') quote = ch
            else if (ch == '>') break
            i++
        }
        if (i == html.length) break
        val tag = html.substring(start + 1, i)
        position = i + 1
        val name = tagName.find(tag)?.groupValues?.get(1)?.lowercase(Locale.ROOT) ?: continue
        val closing = tag.startsWith("/")
        if (!closing && name in hidden) {
            if (tag.trimEnd().endsWith('/')) continue
            val end = Regex("""</$name\s*>""", RegexOption.IGNORE_CASE).find(html, position) ?: break
            position = end.range.last + 1
            continue
        }
        when (name) {
            "p", "div", "br", "article", "section", "table" -> line()
            "h1","h2","h3","h4","h5","h6" -> { line(); if (!closing) out.append("#".repeat(name.last().digitToInt()) + " ") }
            "li" -> { line(); if (!closing) out.append("- ") }
            "a" -> if (closing) {
                link?.let { out.append("](" + it.toString().replace(")", "%29") + ")") }
                link = null
            } else {
                val attribute = if (tag.length <= 4096) href.find(tag)?.groupValues?.drop(1)?.firstOrNull(String::isNotEmpty) else null
                link = attribute?.let { base.resolve(decodeEntities(it)) }?.takeIf { publicUrl(it.toString()) != null }
                if (link != null) out.append('[')
            }
            "tr" -> if (closing) {
                out.append(" |\n")
                if (headerCells > 0) out.append("| --- ".repeat(headerCells) + "|\n")
                headerCells = 0
            } else line()
            "td", "th" -> if (!closing) {
                if (name == "th") headerCells++
                out.append("| ")
            }
            "pre" -> { line(); out.append("\u0060\u0060\u0060\n"); inPre = !closing }
        }
    }
    require(out.length <= 1024 * 1024) { "网页正文超过上限" }
    return out.toString().trim()
}

