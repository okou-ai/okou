package ai.okou.android.chat

import ai.okou.android.api.OkouPersistenceJson
import ai.okou.android.cache.ensureCacheDirectory
import ai.okou.android.cache.replace
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Required
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

/** A null thread covers the workspace. Artifact IDs withdraw every page containing them. */
@Serializable
internal data class ResourceRemovals(
    // The writer always includes both sets. A missing field could hide a withdrawal.
    @Required val threads: Set<String?> = emptySet(),
    @Required val artifacts: Set<String> = emptySet(),
) {
    val all
        get() = null in threads

    fun covers(threadId: String) = all || threadId in threads

    fun including(target: ResourceRemovals) =
        ResourceRemovals(threads + target.threads, artifacts + target.artifacts)

    fun excluding(target: ResourceRemovals) =
        if (target.all) ResourceRemovals()
        else ResourceRemovals(threads - target.threads, artifacts - target.artifacts)
}

/** One index per Room dataset. Writes keep the lock from admission through physical commit. */
internal class ChatResourceRemovals(private val directory: File, private val dataset: String) {
    private val lock = Mutex()
    private val pending = mutableMapOf<String, ResourceRemovals>()

    private fun file(key: String) = AtomicFile(directory.resolve("$key-$dataset-removals.json"))

    private fun current(key: String) =
        pending.getOrPut(key) {
            val file = file(key)
            try {
                OkouPersistenceJson.decodeFromString<ResourceRemovals>(
                    file.readFully().decodeToString(throwOnInvalidSequence = true),
                )
            } catch (_: FileNotFoundException) {
                if (!file.baseFile.exists()) return@getOrPut ResourceRemovals()
                unreadable()
            } catch (_: IOException) {
                unreadable()
            } catch (_: SerializationException) {
                unreadable()
            }
        }

    private fun unreadable(): ResourceRemovals {
        Log.w("ChatCacheStore", "Cannot read pending resource removals")
        return ResourceRemovals(threads = setOf(null))
    }

    private suspend fun record(key: String, value: ResourceRemovals) {
        pending[key] = value
        val file = file(key)
        if (value.threads.isEmpty() && value.artifacts.isEmpty()) {
            file.delete()
            return
        }
        try {
            directory.ensureCacheDirectory()
            val bytes = OkouPersistenceJson.encodeToString(value).encodeToByteArray()
            file.replace(bytes) {}
            if (!file.readFully().contentEquals(bytes))
                throw IOException("Removal record not saved")
        } catch (_: IOException) {
            // Also try Room. If neither write succeeds, the store still fences subsequent leases.
            Log.w("ChatCacheStore", "Could not persist pending resource removals")
        }
    }

    suspend fun snapshot(key: String) = lock.withLock { current(key) }

    suspend fun remove(
        key: String,
        target: ResourceRemovals,
        dispatcher: CoroutineDispatcher,
        delete: suspend () -> Unit,
    ) =
        withContext(NonCancellable) {
            // Queue before dispatching to IO so the next owner cannot read ahead of us.
            lock.withLock {
                withContext(dispatcher) {
                    val previous = current(key)
                    record(key, previous.including(target))
                    delete()
                    record(key, previous.excluding(target))
                }
            }
        }

    suspend fun save(
        key: String,
        threadId: String,
        write: suspend (ResourceRemovals) -> Unit,
    ) = lock.withLock {
        currentCoroutineContext().ensureActive()
        val previous = current(key)
        write(previous)
        // The transaction clears workspace and artifact-wide removals before saving this thread.
        if (previous.all) record(key, ResourceRemovals())
        else if (threadId in previous.threads || previous.artifacts.isNotEmpty()) {
            record(key, ResourceRemovals(previous.threads - threadId))
        }
    }
}
