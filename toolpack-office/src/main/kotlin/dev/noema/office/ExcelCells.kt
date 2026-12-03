package dev.noema.office

import java.time.LocalDate
import java.time.temporal.ChronoUnit

internal fun spreadsheetCell(address: String, value: String, type: ExcelValueType?, style: ExcelStyle? = null): String {
    val styleIndex = when {
        type == ExcelValueType.Date -> { require(style == null || style == ExcelStyle.Header); if (style == null) 1 else 5 }
        style == ExcelStyle.Header -> 2
        style != null -> { require(type == ExcelValueType.Number || type == ExcelValueType.Formula); if (style == ExcelStyle.Decimal) 3 else 4 }
        else -> 0
    }
    val attributes = if (styleIndex == 0) """r="$address"""" else """r="$address" s="$styleIndex""""
    val content = when (type) {
        null -> return """<c $attributes t="inlineStr"><is><t xml:space="preserve">${xmlText(value)}</t></is></c>"""
        ExcelValueType.Number -> {
            require(value.matches(decimal) && value.toDoubleOrNull()?.isFinite() == true)
            """t="n"><v>$value</v>"""
        }
        ExcelValueType.Date -> {
            val date = requireNotNull(runCatching { LocalDate.parse(value) }.getOrNull())
            require(date.toString() == value && date.year in 1900..9999)
            val serial = ChronoUnit.DAYS.between(excelEpoch, date) + if (date >= LocalDate.of(1900, 3, 1)) 1 else 0
            """t="n"><v>$serial</v>"""
        }
        ExcelValueType.Formula -> {
            require(value.startsWith('='))
            val formula = value.drop(1)
            require(safeFormula(formula)) { "Unsupported formula" }
            """><f>${xmlText(formula)}</f>"""
        }
    }
    return """<c $attributes $content</c>"""
}

private val excelEpoch = LocalDate.of(1899, 12, 31)

internal fun displayExcelDate(number: String, date1904: Boolean): String {
    val serial = number.toBigDecimalOrNull() ?: return number
    if (serial.signum() < 0 || serial >= 2_958_466.toBigDecimal()) return number
    val day = serial.toLong()
    if (!date1904 && day == 60L) return "1900-02-29"
    val date = if (date1904) LocalDate.of(1904, 1, 1).plusDays(day)
        else excelEpoch.plusDays(if (day > 60) day - 1 else day)
    val seconds = serial.remainder(java.math.BigDecimal.ONE).multiply(86400.toBigDecimal()).toLong()
    return if (seconds == 0L) date.toString() else date.atStartOfDay().plusSeconds(seconds).toString()
}

internal val excelStyles = """<styleSheet xmlns="$SHEET"><numFmts count="1"><numFmt numFmtId="164" formatCode="yyyy-mm-dd"/></numFmts>
    <fonts count="2"><font><sz val="11"/><name val="Calibri"/></font><font><b/><sz val="11"/><color rgb="FFFFFFFF"/><name val="Calibri"/></font></fonts>
    <fills count="3"><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="gray125"/></fill>
    <fill><patternFill patternType="solid"><fgColor rgb="FF2454A3"/><bgColor indexed="64"/></patternFill></fill></fills>
    <borders count="1"><border><left/><right/><top/><bottom/><diagonal/></border></borders>
    <cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>
    <cellXfs count="6"><xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/>
    <xf numFmtId="164" fontId="0" fillId="0" borderId="0" xfId="0" applyNumberFormat="1"/>
    <xf numFmtId="0" fontId="1" fillId="2" borderId="0" xfId="0" applyFont="1" applyFill="1"/>
    <xf numFmtId="2" fontId="0" fillId="0" borderId="0" xfId="0" applyNumberFormat="1"/>
    <xf numFmtId="10" fontId="0" fillId="0" borderId="0" xfId="0" applyNumberFormat="1"/>
    <xf numFmtId="164" fontId="1" fillId="2" borderId="0" xfId="0" applyNumberFormat="1" applyFont="1" applyFill="1"/></cellXfs>
    <cellStyles count="1"><cellStyle name="Normal" xfId="0" builtinId="0"/></cellStyles></styleSheet>"""

private val decimal = Regex("""[+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[eE][+-]?[0-9]+)?""")
private val tokens = Regex("""\s+|"(?:""|[^"\r\n])*"|[A-Za-z]+[0-9]*|[0-9]+(?:\.[0-9]+)?|[(),:+*/^=<>\-]""")
private val cellRef = Regex("[A-Z]{1,3}[1-9][0-9]{0,6}")
private val functions = setOf("SUM", "AVERAGE", "IF", "VLOOKUP")

// Only local cell references, literals, operators and the supported functions can enter native Excel formulas.
private fun safeFormula(formula: String): Boolean {
    val parts = tokens.findAll(formula).map { it.value }.toList()
    if (parts.joinToString("") != formula) return false
    val symbols = parts.filterNot(String::isBlank)
    if (symbols.firstOrNull()?.uppercase() !in functions || symbols.getOrNull(1) != "(" || symbols.lastOrNull() != ")") return false
    var depth = 0
    for ((index, symbol) in symbols.withIndex()) {
        when {
            symbol == "(" -> if (++depth > 16) return false
            symbol == ")" -> if (--depth < 0 || (depth == 0 && index != symbols.lastIndex)) return false
            symbol.first().isLetter() -> {
                val id = symbol.uppercase()
                if (symbols.getOrNull(index + 1) == "(") {
                    if (id !in functions) return false
                } else if (!cellRef.matches(id) && id !in setOf("TRUE", "FALSE")) return false
            }
        }
    }
    return depth == 0
}
