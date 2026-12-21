package ai.okou.android.updates

import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

class FileUpdateStore(
    private val directory: File,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val legacyDirectory: File? = null,
) : UpdateStore {
    private val json = Json { ignoreUnknownKeys = true }
    private val stateFile = directory.resolve("state.json")
    private val backupFile = directory.resolve("state.json.bak")

    override suspend fun load(): UpdateRecord? =
        withContext(dispatcher) {
            val legacy = legacyDirectory
            if (legacy == null || !legacy.exists()) return@withContext read(stateFile)
            if (stateFile.isFile || backupFile.isFile) {
                legacy.deleteRecursively()
                return@withContext read(stateFile)
            }

            val record =
                try {
                    read(legacy.resolve(stateFile.name))
                } catch (_: IOException) {
                    null
                } catch (_: SerializationException) {
                    null
                }
            if (record != null) {
                try {
                    write(record)
                } catch (_: IOException) {
                    // Restore the decision from the retained source and retry on the next load.
                    return@withContext record
                }
            }
            legacy.deleteRecursively()
            record
        }

    override suspend fun save(record: UpdateRecord) = withContext(dispatcher) { write(record) }

    private fun read(file: File): UpdateRecord? =
        try {
            AtomicFile(file).openRead().use { input ->
                // The discovered release and the active transfer can be different snapshots.
                val bytes = ByteArray(131_073)
                var length = 0
                while (length < bytes.size) {
                    val count = input.read(bytes, length, bytes.size - length)
                    if (count < 0) break
                    length += count
                }
                if (length > 131_072) throw IOException("Update state exceeds its limit")
                json.decodeFromString<UpdateRecord>(bytes.decodeToString(0, length))
            }
        } catch (_: FileNotFoundException) {
            null
        }

    private fun write(record: UpdateRecord) {
        if (!directory.isDirectory && !directory.mkdirs())
            throw IOException("Cannot create update directory")
        // Settle a backup from AtomicFile before publishing a newer record.
        if (backupFile.exists() && (!backupFile.isFile || !backupFile.renameTo(stateFile)))
            throw IOException("Cannot restore update state backup")

        val pending = directory.resolve("state.json.new")
        try {
            pending.outputStream().use { output ->
                output.write(json.encodeToString(record).toByteArray())
                output.fd.sync()
            }
            if (!pending.renameTo(stateFile)) throw IOException("Cannot commit update state")
        } finally {
            pending.delete()
        }
    }
}
