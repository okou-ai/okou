package ai.okou.android.chat

import ai.okou.android.AppFilesFixture
import ai.okou.android.artifacts.ArtifactCatalogCache
import ai.okou.android.auth.WorkspaceIdentity
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After

abstract class ChatCacheStoreFixture : AppFilesFixture() {
    protected val identity =
        WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member")
    private val caches = mutableListOf<ChatCacheStore>()

    protected fun cache(root: File) = testChatCacheStore(root).also { caches += it }

    @After fun closeCaches() = runBlocking { caches.forEach { it.close() } }

    internal suspend fun <T> ChatCacheStore.withLease(
        owner: WorkspaceIdentity = identity,
        block: suspend (ChatCacheStore.Lease) -> T,
    ): T = open(owner) { true }.use { block(it) }

    internal suspend fun withArtifactCache(
        root: File,
        owner: WorkspaceIdentity = identity,
        block: suspend (ArtifactCatalogCache) -> Unit,
    ) =
        testChatCacheStore(root).useCache { store ->
            store.withLease(owner) { block(ChatArtifactCache(it)) }
        }
}
