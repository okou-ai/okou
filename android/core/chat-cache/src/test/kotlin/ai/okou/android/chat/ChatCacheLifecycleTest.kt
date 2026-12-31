package ai.okou.android.chat

import ai.okou.android.ChatReplayFixture
import ai.okou.android.api.expectFailure
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.testConfirmedChat
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatCacheLifecycleTest {
    @Test
    fun replacementFencesTheOldWriterAndReopenRestoresTheConfirmedCheckpoint() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val identity = WorkspaceIdentity("https://api.okou.ai/", "user", "first", "org", "member")
        val renewed = identity.copy(sessionId = "second")
        val checkpoint = ChatReplayFixture.snapshot(listOf(testConfirmedChat()))

        ChatCacheStore(context).useCache { store ->
            val first = store.open(identity) { true }
            assertNotNull(first.saveWithEpoch(checkpoint, 1234))
            store
                .open(renewed) { true }
                .use { replacement ->
                    expectFailure<CancellationException> { first.saveWithEpoch(checkpoint, 2345) }
                    assertEquals(checkpoint, replacement.load()?.checkpoint)
                }
        }

        ChatCacheStore(context).useCache { reopened ->
            reopened
                .open(renewed) { true }
                .use { lease ->
                    assertEquals(CachedChats(checkpoint, 1234, lease.databaseEpoch), lease.load())
                }
        }
    }
}
