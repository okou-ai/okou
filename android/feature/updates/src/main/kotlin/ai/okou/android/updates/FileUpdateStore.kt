package ai.okou.android.updates

import ai.okou.android.api.OkouJson
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class FileUpdateStore(
    private val directory: File,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : UpdateStore {
    private val stateFile = directory.resolve("state.json")
    private val backupFile = directory.resolve("state.json.bak")

    override suspend fun load(): UpdateRecord? = withContext(dispatcher) { read(stateFile) }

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
                OkouJson.decodeFromString<UpdateRecord>(bytes.decodeToString(0, length))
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
                output.write(OkouJson.encodeToString(record).toByteArray())
                output.fd.sync()
            }
            if (!pending.renameTo(stateFile)) throw IOException("Cannot commit update state")
        } finally {
            pending.delete()
        }
    }
}
