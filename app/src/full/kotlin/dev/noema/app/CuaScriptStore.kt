package dev.noema.app

import dev.noema.cua.CuaReplayableScript
import dev.noema.cua.CuaScriptTarget
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID

internal class SavedCuaScript(val id: String, val savedAt: Long, val draft: CuaReplayableScript,
    val name: String, val description: String)

/** Single-process store below the app's no-backup directory. Only the visible CUA center may commit. */
internal class CuaScriptStore(private val directory: File) {
    @Synchronized
    fun save(draft: CuaReplayableScript, name: String = draft.targetPackage, description: String = ""): SavedCuaScript? {
        if (!targetPackageSyntax.matches(draft.targetPackage) || draft.script.steps.any { it.target is CuaScriptTarget.Node }) return null
        if (!validLabel(name, 80) || name.isBlank() || !validLabel(description, 400)) return null
        val id = UUID.randomUUID().toString()
        val savedAt = System.currentTimeMillis()
        val script = CuaScriptJson.encode(draft.script)
        if (CuaScriptJson.decode(script) == null) return null
        val bytes = buildJsonObject {
            put("version", 2)
            put("name", name.trim())
            put("description", description.trim())
            put("targetPackage", draft.targetPackage)
            put("signerSetSha256", draft.signerSetSha256)
            put("savedAt", savedAt)
            put("script", script)
        }.toString().encodeToByteArray().takeIf { it.size <= MAX_BYTES } ?: return null
        return try {
            if (!directory.isDirectory && !directory.mkdirs()) return null
            if (directory.listFiles()?.count { idSyntax.matches(it.nameWithoutExtension) && it.extension == "json" }?.let {
                    it >= MAX_SAVED_SCRIPTS
                } != false
            ) return null
            val staging = Files.createTempFile(directory.toPath(), "script-", ".tmp")
            try {
                FileOutputStream(staging.toFile()).use {
                    it.write(bytes)
                    it.fd.sync()
                }
                Files.move(staging, file(id).toPath(), ATOMIC_MOVE)
                load(id)?.takeIf { loaded -> file(id).readBytes().contentEquals(bytes) && loaded.savedAt == savedAt }
            } finally {
                Files.deleteIfExists(staging)
            }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    @Synchronized
    fun list(): List<SavedCuaScript> = directory.listFiles().orEmpty().asSequence()
        .filter { it.extension == "json" }.mapNotNull { load(it.nameWithoutExtension) }
        .sortedByDescending { it.savedAt }.take(MAX_SAVED_SCRIPTS).toList()

    @Synchronized
    fun load(id: String): SavedCuaScript? {
        if (!idSyntax.matches(id)) return null
        val data = file(id)
        if (!Files.isRegularFile(data.toPath(), NOFOLLOW_LINKS) || data.length() !in 1..MAX_BYTES) return null
        val root = try {
            Json.parseToJsonElement(data.readText()) as? JsonObject ?: return null
        } catch (_: IOException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        val legacy = root["version"] == JsonPrimitive(1)
        if (!legacy && root["version"] != JsonPrimitive(2)) return null
        val name = root.string("targetPackage")?.takeIf(targetPackageSyntax::matches) ?: return null
        val signerSetSha256 = root.string("signerSetSha256") ?: return null
        val savedAt = (root["savedAt"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 } ?: return null
        val script = (root["script"] as? JsonObject)?.let(CuaScriptJson::decode) ?: return null
        if (script.steps.any { it.target is CuaScriptTarget.Node }) return null
        val draft = runCatching { CuaReplayableScript(name, signerSetSha256, script) }.getOrNull() ?: return null
        val title = if (legacy) name else root.string("name")?.takeIf { it.isNotBlank() && validLabel(it, 80) } ?: return null
        val description = if (legacy) "" else root.string("description")?.takeIf { validLabel(it, 400) } ?: return null
        return SavedCuaScript(id, savedAt, draft, title, description)
    }

    @Synchronized
    fun remove(id: String): Boolean = idSyntax.matches(id) && file(id).delete()

    private fun validLabel(text: String, limit: Int) = text.length <= limit && text.none {
        it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt()
    }

    private fun file(id: String) = File(directory, "$id.json")

    private companion object {
        const val MAX_SAVED_SCRIPTS = 50
        const val MAX_BYTES = 160 * 1024L
        val idSyntax = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        val targetPackageSyntax = Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+")
    }
}
