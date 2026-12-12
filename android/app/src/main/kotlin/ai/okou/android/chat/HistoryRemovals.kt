package ai.okou.android.chat

import android.util.Log
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.encoding.Base64
import kotlinx.coroutines.CompletableDeferred

/**
 * One entry per unfinished history removal across leases. Register synchronously before yielding
 * the UI thread. Only the IO paths touch the empty files or restore them on restart. A completed
 * entry means that the old rows still need deletion or full replacement.
 */
internal class HistoryRemovals(private val directory: File) {
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val restored by lazy {
        synchronized(this) {
            directory.list()?.forEach { pending.putIfAbsent(it, CompletableDeferred(Unit)) }
        }
        pending
    }

    fun begin(id: String, removal: CompletableDeferred<Unit>) = pending.put(id, removal)

    fun running(key: String, threadId: String) =
        pending.isNotEmpty() && pending[id(key, threadId)]?.isActive == true

    fun current(key: String, threadId: String) =
        if (restored.isEmpty()) null else restored[id(key, threadId)]

    // Marker IO is serialized separately from admission. A new denial can arrive while
    // a previous repair is removing its marker.
    @Synchronized
    fun record(id: String) {
        try {
            directory.mkdirs()
            directory.resolve(id).createNewFile()
        } catch (_: IOException) {
            // Still attempt the Room delete and keep the in-process barrier on failure.
            Log.w("ChatCacheStore", "Could not record a pending history removal")
        }
    }

    @Synchronized
    fun clear(id: String, removal: CompletableDeferred<Unit>) {
        if (pending[id] !== removal) return
        val marker = directory.resolve(id)
        if (!marker.delete() && marker.exists()) {
            Log.w("ChatCacheStore", "Could not clear a history removal marker")
        }
        pending.remove(id, removal)
    }

    companion object {
        fun id(key: String, threadId: String) =
            "$key-${Base64.UrlSafe.encode(threadId.encodeToByteArray())}"
    }
}
