package ai.okou.android.chat

import ai.okou.android.api.OkouPersistenceJson
import ai.okou.android.cache.ensureCacheDirectory
import ai.okou.android.cache.replace
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.serialization.SerializationException

private const val MAX_READING_ANCHORS = 200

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
            directory.ensureCacheDirectory()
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
