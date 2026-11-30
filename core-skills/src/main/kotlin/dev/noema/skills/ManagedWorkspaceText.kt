package dev.noema.skills

const val ManagedWorkspaceTextLimit = 128 * 1024

fun managedWorkspacePathParts(path: String): List<String>? {
    if (path.length !in 1..240) return null
    return path.split('/').takeIf { parts ->
        parts.size <= 12 && parts.all { part ->
            part.length in 1..160 && part.isNotBlank() && part == part.trim() &&
                part != "." && part != ".." && part.none { it == '\\' || it == ':' || it.isISOControl() }
        }
    }
}

fun managedWorkspaceIsText(bytes: ByteArray): Boolean = try {
    bytes.decodeToString(throwOnInvalidSequence = true).none { it.isISOControl() && it !in "\t\n\r" }
} catch (_: CharacterCodingException) {
    false
}
