package dev.noema.storage

import android.system.Os
import android.system.OsConstants
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

/** Published by ordinary settings writers. Private chat reads only this nonsecret configuration. */
internal class ModelProfileSnapshot private constructor(private val database: File) {
    private val gate = Mutex()
    private val file = File(database.parentFile, database.name + ".profiles")

    @Serializable private data class Snapshot(val device: Long, val inode: Long, val rows: List<ModelProfileEntity>)

    val onPersistentOpen = object : RoomDatabase.Callback() {
        override fun onOpen(db: SupportSQLiteDatabase) {
            if (!gate.tryLock()) return
            try {
                val rows = db.query("SELECT * FROM model_profile WHERE enabled = 1 ORDER BY selected DESC, title COLLATE NOCASE, profileId")
                    .use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.profile()) } }
                publish(rows)
            } finally { gate.unlock() }
        }
    }

    suspend fun <T> mutate(action: suspend () -> T, current: suspend () -> List<ModelProfileEntity>): T =
        gate.withLock {
            withContext(Dispatchers.IO) { if (file.exists()) publish(emptyList()) }
            val result = action()
            val rows = current()
            withContext(Dispatchers.IO) { publish(rows) }
            result
        }

    fun read(): List<ModelProfileEntity>? {
        if (!file.isFile) return null
        return try {
            val metadata = Os.stat(database.path)
            val saved = Json.decodeFromString<Snapshot>(file.readText())
            saved.rows.takeIf { saved.device == metadata.st_dev && saved.inode == metadata.st_ino } ?: emptyList()
        } catch (_: IOException) { emptyList() }
        catch (_: android.system.ErrnoException) { emptyList() }
        catch (_: IllegalArgumentException) { emptyList() }
    }

    private fun publish(rows: List<ModelProfileEntity>) {
        val stat = Os.stat(database.path)
        val directory = requireNotNull(file.parentFile)
        val temporary = File.createTempFile("models-", ".new", directory)
        try {
            temporary.outputStream().use {
                it.write(Json.encodeToString(Snapshot(stat.st_dev, stat.st_ino, rows)).encodeToByteArray())
                it.fd.sync()
            }
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            val fd = Os.open(directory.path, OsConstants.O_RDONLY, 0)
            try { Os.fsync(fd) } finally { Os.close(fd) }
        } finally { temporary.delete() }
    }

    companion object {
        private val instances = ConcurrentHashMap<File, ModelProfileSnapshot>()
        fun forDatabase(database: File): ModelProfileSnapshot = instances.computeIfAbsent(database.absoluteFile, ::ModelProfileSnapshot)
    }
}
