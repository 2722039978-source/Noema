package dev.noema.workspace

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

data class FileDigest(val byteCount: Long, val sha256: String)
enum class DiffLineKind { Context, Added, Removed }
enum class LineEnding { Lf, CrLf, Cr, None }
enum class DiffPreviewLimit { NonText, Size }

data class WorkspaceDiffLine(
    val kind: DiffLineKind,
    val oldNumber: Int?,
    val newNumber: Int?,
    val text: String,
    val ending: LineEnding,
)

sealed interface WorkspaceComparison {
    val before: FileDigest?
    val after: FileDigest?

    data class Text(
        override val before: FileDigest?,
        override val after: FileDigest?,
        val lines: List<WorkspaceDiffLine>,
    ) : WorkspaceComparison {
        val addedLines = lines.count { it.kind == DiffLineKind.Added }
        val removedLines = lines.count { it.kind == DiffLineKind.Removed }
    }

    data class Summary(
        override val before: FileDigest?,
        override val after: FileDigest?,
        val reason: DiffPreviewLimit,
    ) : WorkspaceComparison
}

object WorkspaceDiff {
    const val MaxTextBytes = 512 * 1024
    private const val MaxLines = 12_000
    private const val MaxLineLength = 16_384
    private const val MaxMatrixCells = 2_000_000

    fun compare(before: ByteArray?, after: ByteArray?): WorkspaceComparison {
        val base = before?.digest()
        val proposed = after?.digest()
        if ((before?.size ?: 0) > MaxTextBytes || (after?.size ?: 0) > MaxTextBytes) {
            return WorkspaceComparison.Summary(base, proposed, DiffPreviewLimit.Size)
        }
        val oldText = before?.let(::readText)
        val newText = after?.let(::readText)
        if ((before != null && oldText == null) || (after != null && newText == null)) {
            return WorkspaceComparison.Summary(base, proposed, DiffPreviewLimit.NonText)
        }
        val originals = lines(oldText.orEmpty()) ?: return WorkspaceComparison.Summary(base, proposed, DiffPreviewLimit.Size)
        val updates = lines(newText.orEmpty()) ?: return WorkspaceComparison.Summary(base, proposed, DiffPreviewLimit.Size)
        val aligned = align(originals, updates) ?: return WorkspaceComparison.Summary(base, proposed, DiffPreviewLimit.Size)
        return WorkspaceComparison.Text(base, proposed, aligned)
    }

    internal fun readText(bytes: ByteArray): String? {
        val (charset, bom) = when {
            bytes.startsWith(0xEF, 0xBB, 0xBF) -> Charsets.UTF_8 to 3
            bytes.startsWith(0xFF, 0xFE) -> Charsets.UTF_16LE to 2
            bytes.startsWith(0xFE, 0xFF) -> Charsets.UTF_16BE to 2
            else -> Charsets.UTF_8 to 0
        }
        val text = try {
            charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, bom, bytes.size - bom))
                .toString()
        } catch (_: CharacterCodingException) {
            return null
        }
        return text.takeUnless { value ->
            value.any { it.isISOControl() && it != '\t' && it != '\n' && it != '\r' }
        }
    }

    private fun lines(text: String): List<Line>? {
        val result = ArrayList<Line>()
        var start = 0
        var cursor = 0
        while (cursor < text.length) {
            if (cursor - start > MaxLineLength || result.size >= MaxLines) return null
            val ending = when (text[cursor]) {
                '\n' -> LineEnding.Lf
                '\r' -> if (text.getOrNull(cursor + 1) == '\n') LineEnding.CrLf else LineEnding.Cr
                else -> {
                    cursor++
                    continue
                }
            }
            result += Line(text.substring(start, cursor), ending)
            cursor += if (ending == LineEnding.CrLf) 2 else 1
            start = cursor
        }
        if (start < text.length) {
            if (text.length - start > MaxLineLength || result.size >= MaxLines) return null
            result += Line(text.substring(start), LineEnding.None)
        }
        return result
    }

    private fun align(before: List<Line>, after: List<Line>): List<WorkspaceDiffLine>? {
        var head = 0
        val shortest = minOf(before.size, after.size)
        while (head < shortest && before[head] == after[head]) head++
        var tail = 0
        while (tail < shortest - head && before[before.lastIndex - tail] == after[after.lastIndex - tail]) tail++
        val oldEnd = before.size - tail
        val newEnd = after.size - tail
        val oldCount = oldEnd - head
        val newCount = newEnd - head
        val columnCount = newCount + 1
        val cells = (oldCount + 1L) * columnCount
        if (cells > MaxMatrixCells) return null
        val match = IntArray(cells.toInt())
        for (i in oldCount - 1 downTo 0) {
            for (j in newCount - 1 downTo 0) {
                val index = i * columnCount + j
                match[index] = if (before[head + i] == after[head + j]) {
                    match[index + columnCount + 1] + 1
                } else {
                    maxOf(match[index + columnCount], match[index + 1])
                }
            }
        }

        val output = ArrayList<WorkspaceDiffLine>()
        for (i in 0 until head) output += before[i].row(DiffLineKind.Context, i + 1, i + 1)
        var old = 0
        var new = 0
        while (old < oldCount || new < newCount) {
            val oldIndex = head + old
            val newIndex = head + new
            val index = old * columnCount + new
            when {
                old < oldCount && new < newCount && before[oldIndex] == after[newIndex] -> {
                    output += before[oldIndex].row(DiffLineKind.Context, oldIndex + 1, newIndex + 1)
                    old++
                    new++
                }
                old < oldCount && (new == newCount || match[index + columnCount] >= match[index + 1]) -> {
                    output += before[oldIndex].row(DiffLineKind.Removed, oldIndex + 1, null)
                    old++
                }
                else -> {
                    output += after[newIndex].row(DiffLineKind.Added, null, newIndex + 1)
                    new++
                }
            }
        }
        for (offset in 0 until tail) {
            val i = oldEnd + offset
            output += before[i].row(DiffLineKind.Context, i + 1, newEnd + offset + 1)
        }
        return output
    }

    private data class Line(val text: String, val ending: LineEnding) {
        fun row(kind: DiffLineKind, old: Int?, new: Int?) = WorkspaceDiffLine(kind, old, new, text, ending)
    }
}

internal fun ByteArray.digest(): FileDigest = FileDigest(
    size.toLong(), MessageDigest.getInstance("SHA-256").digest(this).joinToString("") { "%02x".format(it) },
)

private fun ByteArray.startsWith(vararg prefix: Int): Boolean =
    size >= prefix.size && prefix.indices.all { (this[it].toInt() and 0xff) == prefix[it] }
