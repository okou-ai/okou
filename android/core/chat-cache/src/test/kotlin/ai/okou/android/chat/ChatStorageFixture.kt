package ai.okou.android.chat

import ai.okou.android.auth.WorkspaceIdentity
import java.io.File
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal abstract class ChatStorageFixture {
    @get:Rule val temporary = TemporaryFolder()
    protected val root: File
        get() = temporary.root

    protected val identity =
        WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member")

    protected suspend fun ChatCacheStore.withLease(
        owner: WorkspaceIdentity = identity,
        block: suspend (ChatCacheStore.Lease) -> Unit,
    ) = open(owner) { true }.use { block(it) }

    // Each call reopens the files only after the previous lease and Room instance are closed.
    protected suspend fun withCache(
        owner: WorkspaceIdentity = identity,
        directory: File = root,
        block: suspend (ChatCacheStore.Lease) -> Unit,
    ) = testChatCacheStore(directory).useCache { it.withLease(owner, block) }
}
