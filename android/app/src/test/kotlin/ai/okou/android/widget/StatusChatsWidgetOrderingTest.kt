package ai.okou.android.widget

import ai.okou.android.R
import ai.okou.android.SuspendGate
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.completeOnExit
import ai.okou.android.entry.HomeScreenSync
import ai.okou.android.entry.homeSurfaceChat
import ai.okou.android.entry.homeSurfaceIdentity
import ai.okou.android.joinFixtureJobs
import ai.okou.android.widget.WidgetChatState as ChatState
import android.appwidget.AppWidgetManager
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS")
class StatusChatsWidgetOrderingTest {
    @get:Rule val temp = TemporaryFolder()

    private val app: TestOkouApplication
        get() = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        app.widgetSnapshotStoreOverride = null
        app.widgetSnapshotPublisherOverride = null
    }

    @Test
    @Config(sdk = [28, 35])
    fun clearAfterHeldProviderReadLeavesLauncherSignedOutAndCompletesBroadcast() = runTest {
        val file = temp.newFolder().resolve("status-chats-widget.preferences_pb")
        withStore(file) { writer -> writer.write(privateSnapshot()) }

        val manager = AppWidgetManager.getInstance(app)
        val shadowManager = shadowOf(manager)
        val widgetId =
            shadowManager.createWidget(
                StatusChatsWidgetProvider::class.java,
                R.layout.widget_status_chats_signed_out,
            )

        withStore(file) { realStore ->
            assertFalse(realStore.hasCachedValue)
            val dispatcher = StandardTestDispatcher(testScheduler)
            val readGate = SuspendGate()
            val gatedStore =
                FirstReadGatedStore(realStore) { loaded ->
                    assertEquals("private-A", loaded?.chats?.single()?.title)
                    readGate.hold()
                }
            val publisher =
                StatusChatsWidgetPublisher(
                    store = gatedStore,
                    untitledLabel = { "New chat" },
                    onChanged = { snapshot -> StatusChatsWidgetProvider.refreshAll(app, snapshot) },
                    ioDispatcher = dispatcher,
                )
            val sync =
                HomeScreenSync(
                    scope = backgroundScope,
                    dynamicShortcuts = { null },
                    widgetSnapshot = { publisher },
                    projectionDispatcher = dispatcher,
                )
            val owner = Any()
            val finished = AtomicBoolean(false)
            try {
                val updateJob =
                    StatusChatsWidgetProvider.launchUpdate(
                        scope = this,
                        publisher = publisher,
                        context = app,
                        appWidgetManager = manager,
                        appWidgetIds = intArrayOf(widgetId),
                        onFinish = { finished.set(true) },
                    )
                var clearJob: Job? = null
                completeOnExit(readGate.release) {
                    readGate.started.await()
                    assertTrue(realStore.hasCachedValue)
                    assertEquals("private-A", realStore.peekCached()?.chats?.single()?.title)
                    assertFalse(finished.get())

                    clearJob = launch { sync.clearAndAwait(owner) }
                    runCurrent()
                    assertTrue(checkNotNull(clearJob).isActive)
                }
                updateJob.join()
                checkNotNull(clearJob).join()

                assertTrue(finished.get())
                val finalView = shadowManager.getViewFor(widgetId)
                assertNotNull(finalView.findViewById<View>(R.id.widget_sc_signed_out_title))
                assertNull(finalView.findViewById<View>(R.id.widget_sc_small_title))
                assertNull(finalView.findViewById<View>(R.id.widget_sc_header_title))
                assertNull(realStore.peekCached())
            } finally {
                sync.close()
            }
        }

        withStore(file) { afterClear -> assertNull(afterClear.read()) }
    }

    @Test
    @Config(sdk = [28, 35])
    fun replacementAfterHeldProviderReadShowsNewerWorkspaceAndCompletesBroadcast() = runTest {
        val file = temp.newFolder().resolve("status-chats-widget.preferences_pb")
        withStore(file) { writer -> writer.write(privateSnapshot()) }

        val manager = AppWidgetManager.getInstance(app)
        val shadowManager = shadowOf(manager)
        val widgetId =
            shadowManager.createWidget(
                StatusChatsWidgetProvider::class.java,
                R.layout.widget_status_chats_signed_out,
            )

        withStore(file) { realStore ->
            assertFalse(realStore.hasCachedValue)
            val dispatcher = StandardTestDispatcher(testScheduler)
            val readGate = SuspendGate()
            val gatedStore =
                FirstReadGatedStore(realStore) { loaded ->
                    assertEquals("private-A", loaded?.chats?.single()?.title)
                    readGate.hold()
                }
            val publisher =
                StatusChatsWidgetPublisher(
                    store = gatedStore,
                    untitledLabel = { "New chat" },
                    onChanged = { snapshot -> StatusChatsWidgetProvider.refreshAll(app, snapshot) },
                    ioDispatcher = dispatcher,
                )
            val orgB = homeSurfaceIdentity.copy(workspaceId = "org-b")
            val indicators =
                mapOf(
                    "t-b1" to IndicatorsThreadsValue.UNREAD,
                    "t-b2" to IndicatorsThreadsValue.UNREAD,
                )
            val confirmedOrgB =
                ChatListUiState(
                    threads =
                        listOf(
                            homeSurfaceChat("t-b1", "11:00:00", title = "Workspace B report"),
                            homeSurfaceChat("t-b2", "10:00:00", title = "Workspace B triage"),
                        ),
                    confirmedAt = 2_000L,
                    indicators =
                        Indicators(
                            threads = indicators,
                            unreadAt = indicators.mapValues { "2026-12-17T12:00:00Z" },
                        ),
                )
            val finished = AtomicBoolean(false)
            val updateJob =
                StatusChatsWidgetProvider.launchUpdate(
                    scope = this,
                    publisher = publisher,
                    context = app,
                    appWidgetManager = manager,
                    appWidgetIds = intArrayOf(widgetId),
                    onFinish = { finished.set(true) },
                )
            var replaceJob: Job? = null
            completeOnExit(readGate.release) {
                readGate.started.await()
                assertFalse(finished.get())

                replaceJob = launch {
                    publisher.clearIfMismatch(orgB)
                    publisher.publish(orgB, confirmedOrgB)
                }
                runCurrent()
                assertTrue(checkNotNull(replaceJob).isActive)
            }
            updateJob.join()
            checkNotNull(replaceJob).join()

            assertTrue(finished.get())
            val finalView = shadowManager.getViewFor(widgetId)
            assertNull(finalView.findViewById<View>(R.id.widget_sc_signed_out_title))
            val statusText =
                (finalView.findViewById<TextView>(R.id.widget_sc_small_status)
                        ?: finalView.findViewById<TextView>(R.id.widget_sc_header_title))
                    ?.text
                    ?.toString()
            assertEquals("2 unread", statusText)
            finalView.findViewById<TextView>(R.id.widget_sc_small_title)?.let {
                assertEquals("Workspace B report", it.text.toString())
            }
            assertEquals("org-b", realStore.peekCached()?.workspaceId)
            assertEquals("Workspace B report", realStore.peekCached()?.chats?.first()?.title)
        }

        withStore(file) { afterReplace ->
            val persisted = checkNotNull(afterReplace.read())
            assertEquals("org-b", persisted.workspaceId)
            assertEquals("Workspace B report", persisted.chats.first().title)
        }
    }

    @Test
    fun cachedBroadcastDispatchCoordinatesOffMainThreadAndFinishes() = runBlocking {
        val backing = InMemoryWidgetSnapshotStore()
        backing.write(privateSnapshot())
        assertTrue(backing.hasCachedValue)

        val manager = AppWidgetManager.getInstance(app)
        val shadowManager = shadowOf(manager)
        val widgetId =
            shadowManager.createWidget(
                StatusChatsWidgetProvider::class.java,
                R.layout.widget_status_chats_signed_out,
            )
        val finished = AtomicBoolean(false)
        val executor = Executors.newSingleThreadExecutor()
        executor.asCoroutineDispatcher().use { ioDispatcher ->
            val readGate = SuspendGate()
            val readOnMainThread = AtomicBoolean(true)
            val gatedStore =
                FirstReadGatedStore(backing) {
                    readOnMainThread.set(Looper.myLooper() == Looper.getMainLooper())
                    readGate.hold()
                }
            val publisher =
                StatusChatsWidgetPublisher(
                    store = gatedStore,
                    untitledLabel = { "New chat" },
                    onChanged = { StatusChatsWidgetProvider.refreshAll(app, it) },
                    ioDispatcher = ioDispatcher,
                )
            app.widgetSnapshotStoreOverride = gatedStore
            app.widgetSnapshotPublisherOverride = publisher

            val updateJob =
                checkNotNull(
                    StatusChatsWidgetProvider()
                        .dispatchUpdate(
                            context = app,
                            appWidgetManager = manager,
                            appWidgetIds = intArrayOf(widgetId),
                            beginAsync = { { finished.set(true) } },
                        ),
                )
            val jobs = mutableListOf(updateJob)
            try {
                completeOnExit(readGate.release) {
                    readGate.started.await()
                    assertFalse(readOnMainThread.get())
                    assertFalse(finished.get())

                    val clearJob = launch(ioDispatcher) { publisher.clear() }
                    jobs += clearJob
                    // Drain the single-thread IO executor so publisher.clear() is guaranteed to
                    // enter access.withLock before the held update is released.
                    executor.submit(Runnable {}).get(5, TimeUnit.SECONDS)
                    assertTrue(clearJob.isActive)
                    assertEquals(0, backing.clearCount)
                    assertNotNull(backing.peekCached())
                }
            } finally {
                readGate.release.complete(Unit)
                joinFixtureJobs(jobs)
            }
        }

        assertTrue(finished.get())
        val finalView = shadowManager.getViewFor(widgetId)
        assertNotNull(finalView.findViewById<View>(R.id.widget_sc_signed_out_title))
        assertNull(finalView.findViewById<View>(R.id.widget_sc_small_title))
        assertNull(backing.peekCached())
    }

    private suspend fun TestScope.withStore(
        file: File,
        block: suspend (DataStoreWidgetSnapshotStore) -> Unit,
    ) {
        val job = SupervisorJob(backgroundScope.coroutineContext[Job])
        val scope = CoroutineScope(backgroundScope.coroutineContext + job)
        try {
            block(DataStoreWidgetSnapshotStore.create(scope) { file })
        } finally {
            withContext(NonCancellable) { job.cancelAndJoin() }
        }
    }

    private fun privateSnapshot(): StatusChatsWidgetSnapshot =
        StatusChatsWidgetSnapshot(
            version = STATUS_CHATS_SNAPSHOT_VERSION,
            userId = "user-a",
            sessionId = "session-a",
            workspaceId = "org-a",
            updatedAtMillis = 1_765_972_800_000L,
            chats =
                listOf(
                    WidgetChatRow(
                        threadId = "t-private-a",
                        title = "private-A",
                        state = ChatState.Unread,
                        hasDraft = false,
                        sortAtMillis = 1_765_972_740_000L,
                    ),
                ),
            unreadThreadIds = setOf("t-private-a"),
            workingThreadIds = emptySet(),
        )

    private class FirstReadGatedStore(
        private val delegate: WidgetSnapshotStore,
        private val afterFirstRead: suspend (StatusChatsWidgetSnapshot?) -> Unit,
    ) : WidgetSnapshotStore {
        private val held = AtomicBoolean(false)

        override val hasCachedValue: Boolean
            get() = delegate.hasCachedValue

        override fun peekCached(): StatusChatsWidgetSnapshot? = delegate.peekCached()

        override suspend fun read(): StatusChatsWidgetSnapshot? {
            val loaded = delegate.read()
            if (held.compareAndSet(false, true)) {
                afterFirstRead(loaded)
            }
            return loaded
        }

        override suspend fun write(snapshot: StatusChatsWidgetSnapshot) = delegate.write(snapshot)

        override suspend fun clear() = delegate.clear()
    }
}
