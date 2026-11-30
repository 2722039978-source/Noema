/*
 * Copyright Android-Auto-Api contributors (Krosxx, Vove).
 * Licensed under the Apache License, Version 2.0.
 *
 * Adapted from ViewNode.kt and ViewFinder.kt's depth-first traversal and waitFor,
 * and SmartFinder.kt's combined property matching. Only projected fields are reachable here.
 */
package dev.noema.cua

internal class CuaViewFinder(private val roots: List<UiNodeSnapshot>) {
    fun findFirst(selector: ElementSelector): PublicNodeFields? = matching(selector).drop(selector.index ?: 0).firstOrNull()

    fun findAll(selector: ElementSelector): List<PublicNodeFields> = matching(selector).toList()

    private fun matching(selector: ElementSelector): Sequence<PublicNodeFields> = sequence {
        suspend fun SequenceScope<PublicNodeFields>.visit(node: UiNodeSnapshot) {
            if (node is UiNodeSnapshot.Visible) {
                val fields = node.fields
                if (fields.matches(selector)) yield(fields)
                for (child in node.children) visit(child)
            }
        }
        for (root in roots) visit(root)
    }

    private fun PublicNodeFields.matches(selector: ElementSelector): Boolean =
        (selector.text == null || selector.text == text) &&
            (selector.textContains == null || text?.contains(selector.textContains) == true) &&
            (selector.contentDesc == null || selector.contentDesc == contentDesc) &&
            (selector.id == null || selector.id == resourceId || selector.id == resourceId?.substringAfterLast('/')) &&
            (selector.role == null || selector.role.equals(role, ignoreCase = true))

    companion object {
        /** Find again on each fresh window. A terminal safety result is returned without retrying. */
        suspend fun <T : Any> waitFor(
            timeoutMs: Long, now: () -> Long, pause: suspend (Long) -> Unit, findFirst: suspend () -> T?,
        ): T? {
            val deadline = now() + timeoutMs
            while (true) {
                findFirst()?.let { return it }
                val remaining = deadline - now()
                if (remaining <= 0) return null
                pause(minOf(160L, remaining))
            }
        }
    }
}
