package ai.okou.android.widget

import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.entry.HomeScreenSync
import ai.okou.android.entry.homeSurfaceChat
import ai.okou.android.entry.homeSurfaceIdentity
import ai.okou.android.entry.homeSurfaceProjection
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HomeScreenWidgetClearTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun failedClearClearsVisiblyDoesNotBlockSignOutAndRecoversAfterStorageRestores() = runTest {
        val file = temp.newFolder().resolve("widget-clear-recovery.preferences_pb")
        val privateChats =
            homeSurfaceProjection(
                threads = listOf(homeSurfaceChat("t-private", "10:00:00", title = "private-A")),
                indicators = mapOf("t-private" to IndicatorsThreadsValue.UNREAD),
            )
        val dispatcher = StandardTestDispatcher(testScheduler)
        val owner = Any()

        // Scenario 1: direct publisher.clear() retry after HomeScreenSync.clearAndAwait failed I/O.
        withFaultStore(file) { faultStore, snapshotStore ->
            val refreshes = mutableListOf<StatusChatsWidgetSnapshot?>()
            val publisher =
                StatusChatsWidgetPublisher(
                    snapshotStore,
                    { "New chat" },
                    { refreshes += it },
                    ioDispatcher = dispatcher,
                )
            val sync = HomeScreenSync(backgroundScope, { null }, { publisher }, dispatcher)
            try {
                publisher.publish(homeSurfaceIdentity, privateChats)
                assertEquals(1, faultStore.updateCalls)
                assertEquals("private-A", snapshotStore.read()?.chats?.single()?.title)

                faultStore.failWrites = true
                sync.clearAndAwait(owner)
                assertEquals(2, faultStore.updateCalls)
                assertNull(refreshes.last())
                assertNull(snapshotStore.peekCached())
                assertNull(snapshotStore.read())

                // Once I/O recovers, publisher.clear() retries persistence and deduplicates after.
                faultStore.failWrites = false
                assertTrue(publisher.clear())
                assertEquals(3, faultStore.updateCalls)
                assertTrue(publisher.clear())
                assertEquals(3, faultStore.updateCalls)
                assertEquals(
                    listOf("private-A", null),
                    refreshes.map { it?.chats?.single()?.title },
                )
            } finally {
                sync.close()
            }
        }
        withWidgetStore(file) { reopened -> assertNull(reopened.read()) }

        // Scenario 2: repeated HomeScreenSync Clear (e.g. signingOut -> SignIn) retries disk wipe.
        val syncRetryFile = temp.newFolder().resolve("widget-sync-retry.preferences_pb")
        withFaultStore(syncRetryFile) { faultStore, snapshotStore ->
            val publisher =
                StatusChatsWidgetPublisher(
                    snapshotStore,
                    { "New chat" },
                    {},
                    ioDispatcher = dispatcher,
                )
            val sync = HomeScreenSync(backgroundScope, { null }, { publisher }, dispatcher)
            try {
                publisher.publish(homeSurfaceIdentity, privateChats)
                faultStore.failWrites = true
                sync.clearAndAwait(owner)
                assertEquals(2, faultStore.updateCalls)

                faultStore.failWrites = false
                sync.clearAndAwait(owner)
                assertEquals(3, faultStore.updateCalls)
            } finally {
                sync.close()
            }
        }
        withWidgetStore(syncRetryFile) { reopened -> assertNull(reopened.read()) }
    }

    @Test
    fun repeatedSignOutRetriesOnlyTheIncompleteLauncherClear() = runTest {
        val store = InMemoryWidgetSnapshotStore()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val first = mutableListOf<String?>()
        val second = mutableListOf<String?>()
        var failSecond = false
        val subject =
            StatusChatsWidgetPublisher(
                store,
                untitledLabel = { "New chat" },
                onChanged = {
                    val title = it?.chats?.single()?.title
                    first += title
                    if (failSecond) error("Second widget update failed")
                    second += title
                },
                ioDispatcher = dispatcher,
            )
        val sync = HomeScreenSync(backgroundScope, { null }, { subject }, dispatcher)
        val owner = Any()
        try {
            val confirmed =
                homeSurfaceProjection(
                    threads = listOf(homeSurfaceChat("t1", "10:00:00", title = "Alpha")),
                    indicators = mapOf("t1" to IndicatorsThreadsValue.ACTIVE),
                )
            subject.publish(homeSurfaceIdentity, confirmed)
            failSecond = true
            sync.clearAndAwait(owner)
            assertNull(store.read())
            subject.renderCurrent { assertNull(it) }
            assertNull(first.last())
            assertEquals("Alpha", second.last())

            failSecond = false
            sync.clearAndAwait(owner)
            sync.clearAndAwait(owner)
            assertEquals(listOf("Alpha", null, null), first)
            assertEquals(listOf("Alpha", null), second)
            assertEquals(1, store.clearCount)
        } finally {
            sync.close()
        }
    }
}
