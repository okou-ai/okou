package ai.okou.android.chat

import ai.okou.android.api.OkouPersistenceJson
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

private const val MAX_READING_ANCHORS = 200

// The Room writer and file writers can create this parent concurrently on first use.
internal fun File.ensureChatCacheDirectory() {
    if (!isDirectory && !mkdirs() && !isDirectory) throw IOException("Cannot create chat cache")
}

internal suspend fun AtomicFile.replace(bytes: ByteArray, checkCurrent: () -> Unit) {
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

@Serializable internal data class AuthorizedSnapshot<T>(val authorization: String, val snapshot: T)

/** The lease holds the store-wide mutex for this file through commit and retirement cleanup. */
internal class ChatSnapshotFile(
    private val directory: File,
    name: String,
    private val description: String,
) {
    private val file = AtomicFile(directory.resolve(name))

    fun <T> read(serializer: KSerializer<T>): AuthorizedSnapshot<T>? =
        try {
            OkouPersistenceJson.decodeFromString(
                AuthorizedSnapshot.serializer(serializer),
                file.readFully().decodeToString(),
            )
        } catch (_: FileNotFoundException) {
            null
        } catch (_: IOException) {
            Log.w("ChatCacheStore", "Could not read $description")
            null
        } catch (_: SerializationException) {
            Log.w("ChatCacheStore", "Could not decode $description")
            null
        }

    suspend fun <T> write(
        serializer: KSerializer<T>,
        record: AuthorizedSnapshot<T>,
        checkCurrent: () -> Unit,
    ) {
        val encoded =
            OkouPersistenceJson.encodeToString(AuthorizedSnapshot.serializer(serializer), record)
        directory.ensureChatCacheDirectory()
        file.replace(encoded.encodeToByteArray(), checkCurrent)
    }

    fun delete() = file.delete()

    fun evict() {
        delete()
        if (file.baseFile.exists()) throw IOException("Could not remove $description")
    }
}

internal class ReadingPositionFile(private val directory: File, key: String) {
    private val file = AtomicFile(directory.resolve("reading-$key.json"))
    private var cached: LinkedHashMap<String, ConversationAnchor>? = null

    // Access order is persisted on the next change, without writing on every read.
    private fun anchors(): LinkedHashMap<String, ConversationAnchor>? {
        cached?.let {
            return it
        }
        val positions = LinkedHashMap<String, ConversationAnchor>(16, 0.75f, true)
        try {
            val saved =
                OkouPersistenceJson.decodeFromString<Map<String, ConversationAnchor>>(
                    file.readFully().decodeToString(),
                )
            for ((id, anchor) in saved) {
                if (anchor.offsetDp.isFinite() && anchor.eventId.isNotEmpty())
                    positions[id] = anchor
            }
            while (positions.size > MAX_READING_ANCHORS) positions.remove(
                positions.keys.first(),
            )
        } catch (_: FileNotFoundException) {
            if (file.baseFile.exists()) return null
        } catch (_: IOException) {
            Log.w("ChatCacheStore", "Could not read conversation positions")
            return null
        } catch (_: SerializationException) {
            Log.w("ChatCacheStore", "Could not decode conversation positions")
        }
        cached = positions
        return positions
    }

    fun load(threadId: String): ConversationAnchor? = anchors()?.get(threadId)

    suspend fun save(
        threadId: String,
        anchor: ConversationAnchor?,
        checkCurrent: () -> Unit,
    ): Boolean {
        val positions = anchors() ?: return false
        if (anchor == null) {
            if (positions.remove(threadId) == null) return true
        } else {
            positions[threadId] = anchor
            if (positions.size > MAX_READING_ANCHORS) positions.remove(positions.keys.first())
        }
        // A failed rewrite must not make a later removal look complete in memory.
        cached = null
        return try {
            directory.ensureChatCacheDirectory()
            val bytes =
                OkouPersistenceJson.encodeToString<Map<String, ConversationAnchor>>(positions)
                    .encodeToByteArray()
            file.replace(bytes, checkCurrent)
            // AtomicFile can log a failed rename without throwing. Verify an
            // actual removal before lifting the history barrier.
            if (anchor == null && !file.readFully().contentEquals(bytes))
                throw IOException("Could not remove conversation position")
            cached = positions
            true
        } catch (_: IOException) {
            Log.w("ChatCacheStore", "Could not save conversation positions")
            false
        }
    }

    companion object {
        fun removeLegacyFiles(directory: File) {
            val legacy = Regex("""[0-9a-f]{64}-reading\.json(?:\.(?:bak|new))?""")
            directory.listFiles()?.forEach { if (legacy.matches(it.name) && it.isFile) it.delete() }
        }
    }
}
