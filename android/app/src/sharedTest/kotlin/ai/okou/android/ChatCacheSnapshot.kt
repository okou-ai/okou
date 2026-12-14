package ai.okou.android

import ai.okou.android.chat.ChatCacheStore
import java.io.File
import kotlinx.coroutines.runBlocking

/** Close SQLite before copying or restoring files, with its consumers stopped. */
class ChatCacheSnapshot(private val directory: File, private val cache: ChatCacheStore) {
    init {
        runBlocking { cache.close() }
    }

    private data class Saved(val file: File, val bytes: ByteArray?, val modified: Long)

    // Include directories and unfinished removal markers alongside the Room files.
    private val entries =
        directory
            .walkTopDown()
            .onFail { _, error -> throw error }
            .map {
                Saved(it, if (it.isDirectory) null else it.readBytes(), it.lastModified())
            }
            .toList()

    fun restore() {
        runBlocking { cache.close() }
        check(directory.deleteRecursively())
        for ((file, bytes, modified) in entries) {
            if (bytes == null) check(file.mkdirs())
            else {
                file.writeBytes(bytes)
                check(file.setLastModified(modified))
            }
        }
    }
}
