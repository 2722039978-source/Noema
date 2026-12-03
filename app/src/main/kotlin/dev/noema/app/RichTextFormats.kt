package dev.noema.app

import java.net.URI

internal fun webLink(raw: String): URI? = runCatching { URI(raw) }.getOrNull()?.takeIf {
    raw.length <= 4096 && it.scheme.equals("https", true) && it.rawUserInfo == null && !it.host.isNullOrBlank() && it.port in -1..65535
}

internal val richInline = Regex("""\[(?<label>[^\]\n]{1,256})]\((?<url>https://[^)\s]{1,4096})\)|~~(?<deleted>[^~\n]{1,1024})~~|(?<![\w*])\*(?<italic>[^*\n]{1,1024})\*(?!\*)|(?<!\w)_(?<em>[^_\n]{1,1024})_(?!\w)|\$(?![\s$])(?<math>[^$\n]{1,256})(?<!\s)\$(?![\d$])""")

private val mathSymbols = mapOf("alpha" to "α", "beta" to "β", "gamma" to "γ", "delta" to "δ", "theta" to "θ",
    "pi" to "π", "omega" to "ω", "sum" to "∑", "prod" to "∏", "int" to "∫", "infty" to "∞", "cdot" to "·",
    "times" to "×", "div" to "÷", "leq" to "≤", "geq" to "≥", "neq" to "≠", "to" to "→", "pm" to "±")
internal fun basicMath(source: String): String {
    val fraction = Regex("""\\frac\{([^{}]{1,64})}\{([^{}]{1,64})}""").replace(source) { "(${it.groupValues[1]})/(${it.groupValues[2]})" }
    val root = Regex("""\\sqrt\{([^{}]{1,64})}""").replace(fraction) { "√(${it.groupValues[1]})" }
    return Regex("""\\([A-Za-z]+)""").replace(root) { mathSymbols[it.groupValues[1]] ?: it.value }
        .replace("^2", "²").replace("^3", "³").replace("^{2}", "²").replace("^{3}", "³")
}

internal enum class SyntaxKind { Keyword, StringValue, Number, Comment }
internal data class SyntaxToken(val start: Int, val end: Int, val kind: SyntaxKind)
private val common = "if else for while return break continue class import const new true false null".split(' ').toSet()
private val languages: Map<String, Set<String>> = buildMap {
    fun dialect(aliases: String, keywords: String) {
        val words = common + keywords.split(' ')
        aliases.split(' ').forEach { put(it, words) }
    }
    dialect("kt kotlin kts", "fun val var suspend when override private data object")
    dialect("java", "public static void extends interface implements throws")
    dialect("py python", "def elif from in async await None True False with pass")
    dialect("js jsx javascript ts tsx typescript", "let function async await export interface type")
    dialect("c h cpp cc c++", "include struct typedef enum int char void namespace template auto")
    dialect("cs csharp", "using namespace public string var internal async await")
    dialect("go golang", "package func defer range chan map go select")
    dialect("rs rust", "fn let mut match impl pub trait use crate enum")
    dialect("rb ruby", "def end elsif unless begin module nil do")
    dialect("sh bash zsh", "then fi do done esac case echo export")
    dialect("ps1 powershell", "function param foreach begin process end")
    dialect("sql", "select insert update delete from where group order by join into table create")
    dialect("html xml svg", "div span section html body head class id xmlns")
    dialect("css scss", "color display flex grid margin padding background font")
    dialect("json yaml yml toml", "true false null")
    dialect("swift", "func let var guard enum protocol struct throws")
    dialect("dart", "final late extends implements factory required")
}
private val tokenPattern = """"(?:\\.|[^"\\\n])*"|'(?:\\.|[^'\\\n])*'|\b(?:0x[\da-fA-F]+|\d+(?:\.\d+)?)\b|[A-Za-z_][A-Za-z_0-9]*"""
private val slashScanner = Regex("""//[^\n]*|""" + tokenPattern)
private val hashScanner = Regex("""#[^\n]*|""" + tokenPattern)
private val sqlScanner = Regex("""--[^\n]*|""" + tokenPattern)
private val plainScanner = Regex(tokenPattern)
internal fun syntaxTokens(source: String, language: String?): List<SyntaxToken> {
    val dialect = language?.lowercase() ?: return emptyList()
    val words = languages[dialect] ?: return emptyList()
    val scanner = when (dialect) {
        "sql" -> sqlScanner
        "py", "python", "rb", "ruby", "sh", "bash", "zsh", "ps1", "powershell", "yaml", "yml", "toml" -> hashScanner
        "html", "xml", "svg", "json", "css" -> plainScanner
        else -> slashScanner
    }
    return scanner.findAll(source).mapNotNull { token ->
        val value = token.value
        val kind = when {
            value.startsWith("//") || value.startsWith('#') || value.startsWith("--") -> SyntaxKind.Comment
            value.first() == '"' || value.first() == '\'' -> SyntaxKind.StringValue
            value.first().isDigit() -> SyntaxKind.Number
            value in words || language.equals("sql", true) && value.lowercase() in words -> SyntaxKind.Keyword
            else -> null
        }
        kind?.let { SyntaxToken(token.range.first, token.range.last + 1, it) }
    }.toList()
}
