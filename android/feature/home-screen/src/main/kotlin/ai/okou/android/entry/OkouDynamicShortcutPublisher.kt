package ai.okou.android.entry

import ai.okou.android.auth.WorkspaceIdentity
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

const val MAX_DYNAMIC_SHORTCUTS = 2

data class DynamicChatShortcut(
    val userId: String,
    val workspaceId: String,
    val threadId: String,
    val title: String,
)

interface DynamicShortcutStore {
    fun setDynamicShortcuts(entries: List<DynamicChatShortcut>): Boolean

    fun clear(): Boolean

    fun clearIfMismatch(userId: String, workspaceId: String): Boolean
}

class OkouDynamicShortcutPublisher(
    private val store: DynamicShortcutStore,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val untitledLabel: () -> String,
) {
    private val access = Mutex()
    private var lastPublished: List<DynamicChatShortcut>? = null

    suspend fun publish(
        identity: WorkspaceIdentity,
        projection: PriorityChatProjection,
    ) {
        withContext(ioDispatcher) {
            val entries =
                projection.chats.take(MAX_DYNAMIC_SHORTCUTS).map { entry ->
                    DynamicChatShortcut(
                        userId = identity.userId,
                        workspaceId = identity.workspaceId,
                        threadId = entry.thread.id,
                        title =
                            entry.thread.title?.trim()?.takeIf { it.isNotEmpty() }
                                ?: untitledLabel(),
                    )
                }
            access.withLock {
                currentCoroutineContext().ensureActive()
                if (lastPublished == entries) return@withLock
                val applied =
                    if (entries.isEmpty()) {
                        store.clear()
                    } else {
                        store.setDynamicShortcuts(entries)
                    }
                if (applied) {
                    lastPublished = entries
                }
            }
        }
    }

    suspend fun clear() {
        withContext(NonCancellable + ioDispatcher) {
            access.withLock {
                if (lastPublished == emptyList<DynamicChatShortcut>()) return@withLock
                if (store.clear()) {
                    lastPublished = emptyList()
                }
            }
        }
    }

    suspend fun clearIfMismatch(identity: WorkspaceIdentity) {
        withContext(NonCancellable + ioDispatcher) {
            access.withLock {
                val published = lastPublished
                if (published != null) {
                    if (
                        published.isEmpty() ||
                            published.all {
                                it.userId == identity.userId &&
                                    it.workspaceId == identity.workspaceId
                            }
                    ) {
                        return@withLock
                    }
                    if (store.clear()) {
                        lastPublished = emptyList()
                    }
                    return@withLock
                }
                if (store.clearIfMismatch(identity.userId, identity.workspaceId)) {
                    lastPublished = emptyList()
                }
            }
        }
    }
}
