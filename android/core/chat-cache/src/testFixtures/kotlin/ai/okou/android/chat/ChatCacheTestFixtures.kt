package ai.okou.android.chat

import androidx.room.Room
import androidx.sqlite.SQLiteDriver
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

fun testChatCacheStore(
    root: File,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
): ChatCacheStore = ChatCacheStore(ApplicationProvider.getApplicationContext(), root, dispatcher)

fun chatCacheStoreWithDriver(
    root: File,
    driver: SQLiteDriver,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
): ChatCacheStore =
    ChatCacheStore(root, dispatcher) { file ->
        Room.databaseBuilder(
                ApplicationProvider.getApplicationContext(),
                ChatCacheDatabase::class.java,
                file.path,
            )
            .setDriver(driver)
            .setQueryCoroutineContext(dispatcher)
            .build()
    }

suspend inline fun ChatCacheStore.useCache(block: (ChatCacheStore) -> Unit) {
    try {
        block(this)
    } finally {
        withContext(NonCancellable) { close() }
    }
}

// A denied authorization check alone can cancel a read even if the session forgot to close its
// lease.
val ChatCacheStore.Lease.isRetired: Boolean
    get() = retired

suspend fun ChatCacheStore.Lease.save(checkpoint: ChatCheckpoint, confirmedAt: Long): Boolean =
    saveWithEpoch(checkpoint, confirmedAt) != null

suspend fun ChatCacheStore.Lease.saveProjects(
    checkpoint: ProjectCheckpoint,
    confirmedAt: Long,
): Boolean = saveProjectsWithEpoch(checkpoint, confirmedAt) != null

suspend fun ChatCacheStore.Lease.warmBaselineFor(threadId: String) =
    historyBaselines(listOf(threadId)).getValue(threadId)
