package ai.okou.android.chat

import ai.okou.android.AppFilesFixture
import ai.okou.android.artifacts.ArtifactCatalogCache
import ai.okou.android.auth.WorkspaceIdentity
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After

abstract class ChatCacheStoreFixture : AppFilesFixture() {
    protected val identity =
        WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member")
    protected val caches = mutableListOf<ChatCacheStore>()

    protected fun cache(root: File = temporary.newFolder()) =
        ChatCacheStore(ApplicationProvider.getApplicationContext(), root).also { caches += it }

    @After fun closeCaches() = runBlocking { caches.forEach { it.close() } }

    internal suspend fun <T> ChatCacheStore.withLease(
        owner: WorkspaceIdentity = identity,
        block: suspend (ChatCacheStore.Lease) -> T,
    ): T = open(owner) { true }.use { block(it) }

    internal suspend fun ChatCacheStore.withLeaseAndCloseStore(
        owner: WorkspaceIdentity = identity,
        block: suspend (ChatCacheStore.Lease) -> Unit,
    ) {
        try {
            withLease(owner, block)
        } finally {
            close()
        }
    }

    internal suspend fun withArtifactCache(
        root: File,
        owner: WorkspaceIdentity = identity,
        block: suspend (ArtifactCatalogCache) -> Unit,
    ) = cache(root).withLeaseAndCloseStore(owner) { block(ChatArtifactCache(it)) }

    protected fun execSql(root: File, vararg statements: String): Unit =
        BundledSQLiteDriver().open(root.resolve("chats.db").path).use { db ->
            statements.forEach { db.execSQL(it) }
        }
}
