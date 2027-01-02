package ai.okou.android.cache

import ai.okou.android.api.OkouPersistenceJson
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

// Independent writers can create this parent concurrently on first use.
fun File.ensureCacheDirectory() {
    if (!isDirectory && !mkdirs() && !isDirectory)
        throw IOException("Cannot create cache directory")
}

suspend fun AtomicFile.replace(bytes: ByteArray, checkCurrent: () -> Unit) {
    val output = startWrite()
    var committed = false
    try {
        output.write(bytes)
        currentCoroutineContext().ensureActive()
        checkCurrent()
        finishWrite(output)
        committed = true
    } finally {
        if (!committed) failWrite(output)
    }
}

@Serializable private data class AuthorizedSnapshot<T>(val authorization: String, val snapshot: T)

/** The owner holds the dataset mutex through commit and retirement cleanup. */
class AuthorizedSnapshotFile(
    private val directory: File,
    name: String,
    private val description: String,
    private val authorization: String,
    internal val checkCurrent: () -> Unit,
) {
    private val file = AtomicFile(directory.resolve(name))

    fun <T> read(serializer: KSerializer<T>): T? {
        checkCurrent()
        val record =
            try {
                OkouPersistenceJson.decodeFromString(
                    AuthorizedSnapshot.serializer(serializer),
                    file.readFully().decodeToString(),
                )
            } catch (_: FileNotFoundException) {
                return null
            } catch (_: IOException) {
                Log.w("WorkspaceSnapshot", "Could not read $description")
                return null
            } catch (_: SerializationException) {
                Log.w("WorkspaceSnapshot", "Could not decode $description")
                return null
            }
        checkCurrent()
        return record.snapshot.takeIf { record.authorization == authorization }
    }

    suspend fun <T> write(serializer: KSerializer<T>, data: T?) {
        checkCurrent()
        if (data == null) return evict()
        val encoded =
            OkouPersistenceJson.encodeToString(
                AuthorizedSnapshot.serializer(serializer),
                AuthorizedSnapshot(authorization, data),
            )
        directory.ensureCacheDirectory()
        file.replace(encoded.encodeToByteArray(), checkCurrent)
        try {
            checkCurrent()
        } catch (retired: CancellationException) {
            // The owner changed during finishWrite. Remove its commit before unlocking.
            file.delete()
            throw retired
        }
    }

    /** The owner may also need to evict a snapshot after losing access. */
    fun evict() {
        file.delete()
        if (file.baseFile.exists()) throw IOException("Could not remove $description")
    }
}

/** One directory's snapshot. Replacement owners share the same mutex. */
class WorkspaceSnapshot(
    private val file: AuthorizedSnapshotFile,
    private val dispatcher: CoroutineDispatcher,
    private val lock: Mutex,
) {
    suspend fun <T> read(serializer: KSerializer<T>): T? =
        withContext(dispatcher) { lock.withLock { file.read(serializer) } }

    suspend fun <T> write(serializer: KSerializer<T>, data: T?) =
        withContext(dispatcher) { lock.withLock { file.write(serializer, data) } }

    /** Admit a confirmed withdrawal before dispatch so a replacement cannot restore ahead of it. */
    suspend fun withdraw() {
        file.checkCurrent()
        withContext(NonCancellable) {
            lock.withLock { withContext(dispatcher) { file.evict() } }
        }
        currentCoroutineContext().ensureActive()
    }
}
