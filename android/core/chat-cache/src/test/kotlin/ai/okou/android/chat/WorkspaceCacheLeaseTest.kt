package ai.okou.android.chat

import ai.okou.android.RequestBarrier
import ai.okou.android.api.expectFailure
import ai.okou.android.auth.workspaceStorageKey
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.serializer
import org.junit.Assert.*
import org.junit.Test

internal class WorkspaceCacheLeaseTest : ChatStorageFixture() {
    private val serializer = String.serializer()

    @Test
    fun directoryHandlesRestoreOnlyTheirOwnWorkspaceFiles() = runTest {
        val key = identity.workspaceStorageKey()
        for (name in listOf("computers", "artifacts", "connectors")) {
            root
                .resolve("$key-$name.json")
                .writeText("""{"authorization":"member","snapshot":"$name"}""")
        }
        withCache(identity.copy(sessionId = "renewed")) { lease ->
            assertEquals("computers", lease.computerDirectory.read(serializer))
            assertEquals("artifacts", lease.artifactDirectory.read(serializer))
            assertEquals("connectors", lease.connectorDirectory.read(serializer))
        }
        withCache(identity.copy(workspaceId = "other")) { lease ->
            assertNull(lease.computerDirectory.read(serializer))
        }
        withCache(identity.copy(authorizationScope = "restricted")) { lease ->
            assertNull(lease.connectorDirectory.read(serializer))
        }
    }

    @Test
    fun replacementWaitsForRetiredCommitCleanupAcrossDirectories() = runTest {
        val committed = RequestBarrier()
        val file = root.resolve("${identity.workspaceStorageKey()}-computers.json")
        testChatCacheStore(root).useCache { store ->
            val old =
                store.open(identity) {
                    if (!file.exists()) true
                    else {
                        committed.hold()
                        false
                    }
                }
            old.use {
                withContext(Dispatchers.IO) {
                    val writer = async { old.computerDirectory.write(serializer, "retired") }
                    committed.run {
                        committed.await()
                        store.withLease(identity.copy(sessionId = "next")) { next ->
                            val read =
                                async(start = CoroutineStart.UNDISPATCHED) {
                                    next.computerDirectory.read(serializer)
                                }
                            val other =
                                async(start = CoroutineStart.UNDISPATCHED) {
                                    next.artifactDirectory.write(serializer, "new")
                                }
                            assertFalse(read.isCompleted)
                            assertFalse(other.isCompleted)
                            committed.release()
                            expectFailure<CancellationException> { writer.await() }
                            assertNull(read.await())
                            other.await()
                            expectFailure<CancellationException> {
                                old.artifactDirectory.write(serializer, null)
                            }
                            assertEquals("new", next.artifactDirectory.read(serializer))
                        }
                    }
                }
            }
        }
    }

    @Test
    fun onlyWorkflowEvictionFinishesAfterDenialAndCancellation() = runTest {
        testChatCacheStore(root).useCache { store ->
            var authorized = true
            store
                .open(identity) { authorized }
                .use { lease ->
                    lease.writeWorkflowResources(serializer, "workflow")
                    lease.connectorDirectory.write(serializer, "connector")
                    authorized = false
                    expectFailure<CancellationException> {
                        lease.connectorDirectory.write(serializer, null)
                    }
                    val eviction = async {
                        cancel()
                        lease.writeWorkflowResources(serializer, null)
                    }
                    expectFailure<CancellationException> { eviction.await() }
                }
            store.withLease { lease ->
                assertNull(lease.readWorkflowResources(serializer))
                assertEquals("connector", lease.connectorDirectory.read(serializer))
            }
        }
    }

    @Test
    fun unreadReportsFailedStorageWhileDirectoryWritesPropagateIoErrors() = runTest {
        withCache(directory = temporary.newFile()) { lease ->
            assertFalse(lease.saveUnread(CachedUnread(1_000L, emptyMap())))
            expectFailure<IOException> { lease.artifactDirectory.write(serializer, "artifact") }
        }
    }
}
