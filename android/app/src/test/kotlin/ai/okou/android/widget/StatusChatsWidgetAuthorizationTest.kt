package ai.okou.android.widget

import ai.okou.android.R
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.auth.AuthenticationState
import ai.okou.android.testAuthenticationState
import android.appwidget.AppWidgetManager
import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.emptyPreferences
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS")
class StatusChatsWidgetAuthorizationTest {
    private val app: TestOkouApplication
        get() = ApplicationProvider.getApplicationContext()

    private val auth: TestAuthentication
        get() = app.authentication as TestAuthentication

    @get:Rule val temp = TemporaryFolder()

    @After
    fun tearDown() {
        app.widgetSnapshotStoreOverride = null
        app.widgetSnapshotPublisherOverride = null
        auth.state.value = testAuthenticationState()
    }

    private fun publisher(store: WidgetSnapshotStore): StatusChatsWidgetPublisher =
        StatusChatsWidgetPublisher(
            store = store,
            untitledLabel = { "New chat" },
            onChanged = { snapshot -> StatusChatsWidgetProvider.refreshAll(app, snapshot) },
            authentication = app.authentication,
        )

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
                        threadId = "11111111-1111-4111-8111-111111111111",
                        title = "private-A",
                        state = WidgetChatState.Unread,
                        hasDraft = false,
                        sortAtMillis = 1_765_972_740_000L,
                    ),
                ),
            unreadThreadIds = setOf("11111111-1111-4111-8111-111111111111"),
            workingThreadIds = emptySet(),
        )

    private suspend fun persistWithFailedClear(file: File, snapshot: StatusChatsWidgetSnapshot) {
        val job = SupervisorJob()
        val scope = CoroutineScope(Dispatchers.IO + job)
        try {
            val raw =
                PreferenceDataStoreFactory.create(
                    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
                    scope = scope,
                    produceFile = { file },
                )
            val faultStore = FaultInjectingDataStore(raw)
            val store = DataStoreWidgetSnapshotStore(faultStore)
            assertTrue(store.write(snapshot))
            faultStore.failWrites = true
            assertFalse(store.clear())
            assertNull(store.read())
        } finally {
            withContext(NonCancellable) { job.cancelAndJoin() }
        }
    }

    private suspend fun withColdStore(
        file: File,
        block: suspend (DataStoreWidgetSnapshotStore) -> Unit,
    ) {
        val job = SupervisorJob()
        val scope = CoroutineScope(Dispatchers.IO + job)
        try {
            block(DataStoreWidgetSnapshotStore.create(scope) { file })
        } finally {
            withContext(NonCancellable) { job.cancelAndJoin() }
        }
    }

    private fun View.assertSignedOutPlaceholder() {
        assertNotNull(findViewById<View>(R.id.widget_sc_signed_out_title))
        assertNull(findViewById<View>(R.id.widget_sc_small_title))
        assertNull(findViewById<View>(R.id.widget_sc_header_title))
    }

    private fun View.assertRenderedPrivateTitle() {
        assertNull(findViewById<View>(R.id.widget_sc_signed_out_title))
        val title =
            findViewById<TextView>(R.id.widget_sc_small_title)?.text?.toString()
                ?: findViewById<TextView>(R.id.widget_sc_header_title)?.text?.toString()
        assertNotNull(title)
        assertTrue(
            "Expected authorized title or busy summary, got $title",
            title == "private-A" || title == "1 unread",
        )
    }

    @Test
    @Config(sdk = [28, 35])
    fun coldStartProviderHidesPrivateTitlesAndClearsDiskWhenSignedOutSwitchedOrRevoked() =
        runBlocking {
            val manager = AppWidgetManager.getInstance(app)
            val shadowManager = shadowOf(manager)
            val widgetId =
                shadowManager.createWidget(
                    StatusChatsWidgetProvider::class.java,
                    R.layout.widget_status_chats_signed_out,
                )
            val compactOptions =
                Bundle().apply {
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 110)
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 110)
                }
            val snapshot = privateSnapshot()
            val unauthorizedStates =
                listOf(
                    AuthenticationState(initialized = true),
                    testAuthenticationState(user = "user-b"),
                    testAuthenticationState(session = "session-b"),
                    testAuthenticationState(workspace = "org-b"),
                    testAuthenticationState().copy(membershipAccess = emptyList()),
                )

            for ((index, state) in unauthorizedStates.withIndex()) {
                val file = temp.newFolder().resolve("provider-unauth-$index.preferences_pb")
                persistWithFailedClear(file, snapshot)
                auth.state.value = state
                var finished = false
                withColdStore(file) { coldStore ->
                    StatusChatsWidgetProvider.launchUpdate(
                            scope = app.applicationScope,
                            publisher = publisher(coldStore),
                            context = app,
                            appWidgetManager = manager,
                            appWidgetIds = intArrayOf(widgetId),
                            explicitOptions = compactOptions,
                            onFinish = { finished = true },
                        )
                        .join()
                }
                assertTrue(finished)
                shadowManager.getViewFor(widgetId).assertSignedOutPlaceholder()
                withColdStore(file) { verified -> assertNull(verified.read()) }
            }

            val authorizedFile = temp.newFolder().resolve("provider-auth.preferences_pb")
            persistWithFailedClear(authorizedFile, snapshot)
            auth.state.value = testAuthenticationState()
            withColdStore(authorizedFile) { coldStore ->
                StatusChatsWidgetProvider.launchUpdate(
                        scope = app.applicationScope,
                        publisher = publisher(coldStore),
                        context = app,
                        appWidgetManager = manager,
                        appWidgetIds = intArrayOf(widgetId),
                        explicitOptions = compactOptions,
                        onFinish = {},
                    )
                    .join()
            }
            shadowManager.getViewFor(widgetId).assertRenderedPrivateTitle()
        }

    @Test
    fun coldStartProviderFailsClosedOnAuthFailureAndUninitializedTimeout() = runBlocking {
        val manager = AppWidgetManager.getInstance(app)
        val shadowManager = shadowOf(manager)
        val widgetId =
            shadowManager.createWidget(
                StatusChatsWidgetProvider::class.java,
                R.layout.widget_status_chats_signed_out,
            )
        val file = temp.newFolder().resolve("provider-fail-closed.preferences_pb")
        persistWithFailedClear(file, privateSnapshot())

        auth.state.value = AuthenticationState(failed = true)
        withColdStore(file) { coldStore ->
            StatusChatsWidgetProvider.launchUpdate(
                    scope = app.applicationScope,
                    publisher = publisher(coldStore),
                    context = app,
                    appWidgetManager = manager,
                    appWidgetIds = intArrayOf(widgetId),
                    onFinish = {},
                )
                .join()
        }
        shadowManager.getViewFor(widgetId).assertSignedOutPlaceholder()

        auth.state.value = AuthenticationState(initialized = false)
        withColdStore(file) { coldStore ->
            StatusChatsWidgetProvider.launchUpdate(
                    scope = app.applicationScope,
                    publisher = publisher(coldStore),
                    context = app,
                    appWidgetManager = manager,
                    appWidgetIds = intArrayOf(widgetId),
                    authReadyTimeoutMillis = 25L,
                    onFinish = {},
                )
                .join()
        }
        shadowManager.getViewFor(widgetId).assertSignedOutPlaceholder()

        // Persisted snapshot was preserved across auth errors and displays once authorized.
        auth.state.value = testAuthenticationState()
        withColdStore(file) { coldStore ->
            StatusChatsWidgetProvider.launchUpdate(
                    scope = app.applicationScope,
                    publisher = publisher(coldStore),
                    context = app,
                    appWidgetManager = manager,
                    appWidgetIds = intArrayOf(widgetId),
                    onFinish = {},
                )
                .join()
        }
        shadowManager.getViewFor(widgetId).assertRenderedPrivateTitle()
    }

    @Test
    @Config(sdk = [28])
    fun coldStartLegacyRemoteViewsFactoryHidesRowsAndClearsDiskWhenUnauthorized() = runBlocking {
        val manager = AppWidgetManager.getInstance(app)
        val shadowManager = shadowOf(manager)
        val snapshot = privateSnapshot()
        val unauthorizedStates =
            listOf(
                AuthenticationState(initialized = true),
                testAuthenticationState(workspace = "org-b"),
                testAuthenticationState(session = "session-b"),
                testAuthenticationState().copy(membershipAccess = emptyList()),
            )

        for ((index, state) in unauthorizedStates.withIndex()) {
            val iterationWidgetId =
                shadowManager.createWidget(
                    StatusChatsWidgetProvider::class.java,
                    R.layout.widget_status_chats_list,
                )
            val file = temp.newFolder().resolve("legacy-unauth-$index.preferences_pb")
            persistWithFailedClear(file, snapshot)
            auth.state.value = state
            withColdStore(file) { coldStore ->
                app.widgetSnapshotPublisherOverride = publisher(coldStore)
                val factory = StatusChatsRemoteViewsFactory(app)
                factory.onCreate()
                factory.onDataSetChanged()
                assertEquals(0, factory.count)
                assertNull(factory.getViewAt(0))
                factory.onDestroy()
            }
            app.widgetSnapshotPublisherOverride = null
            shadowManager.getViewFor(iterationWidgetId).assertSignedOutPlaceholder()
            withColdStore(file) { verified -> assertNull(verified.read()) }
        }

        val failedAuthFile = temp.newFolder().resolve("legacy-auth-failed.preferences_pb")
        persistWithFailedClear(failedAuthFile, snapshot)
        auth.state.value = AuthenticationState(failed = true)
        withColdStore(failedAuthFile) { coldStore ->
            app.widgetSnapshotPublisherOverride = publisher(coldStore)
            val factory = StatusChatsRemoteViewsFactory(app)
            factory.onCreate()
            factory.onDataSetChanged()
            assertEquals(0, factory.count)
            factory.onDestroy()
        }
        app.widgetSnapshotPublisherOverride = null

        auth.state.value = testAuthenticationState()
        withColdStore(failedAuthFile) { coldStore ->
            app.widgetSnapshotPublisherOverride = publisher(coldStore)
            val factory = StatusChatsRemoteViewsFactory(app)
            factory.onCreate()
            factory.onDataSetChanged()
            assertEquals(1, factory.count)
            val row = checkNotNull(factory.getViewAt(0)).apply(app, FrameLayout(app))
            assertEquals(
                "private-A",
                row.findViewById<TextView>(R.id.widget_sc_item_title).text.toString(),
            )
            factory.onDestroy()
        }
    }

    @Test
    fun cachedProviderOnUpdateRejectsUnauthorizedAndUninitializedCachedSnapshots() = runBlocking {
        val store = InMemoryWidgetSnapshotStore()
        assertTrue(store.write(privateSnapshot()))
        app.widgetSnapshotStoreOverride = store
        app.widgetSnapshotPublisherOverride = publisher(store)
        val manager = AppWidgetManager.getInstance(app)
        val shadowManager = shadowOf(manager)
        val widgetId =
            shadowManager.createWidget(
                StatusChatsWidgetProvider::class.java,
                R.layout.widget_status_chats_signed_out,
            )
        val provider = StatusChatsWidgetProvider()

        for (blockedState in
            listOf(
                AuthenticationState(initialized = true),
                AuthenticationState(initialized = false),
                AuthenticationState(failed = true),
                testAuthenticationState(workspace = "org-b"),
                testAuthenticationState().copy(membershipAccess = emptyList()),
            )) {
            auth.state.value = blockedState
            provider.onUpdate(app, manager, intArrayOf(widgetId))
            shadowManager.getViewFor(widgetId).assertSignedOutPlaceholder()
        }

        auth.state.value = testAuthenticationState()
        provider.onUpdate(app, manager, intArrayOf(widgetId))
        shadowManager.getViewFor(widgetId).assertRenderedPrivateTitle()

        // Async broadcast dispatch with cached unauthorized snapshot clears store and renders null.
        auth.state.value = testAuthenticationState(workspace = "org-b")
        var finished = false
        val updateJob =
            checkNotNull(
                provider.dispatchUpdate(
                    context = app,
                    appWidgetManager = manager,
                    appWidgetIds = intArrayOf(widgetId),
                    beginAsync = { { finished = true } },
                ),
            )
        updateJob.join()
        assertTrue(finished)
        shadowManager.getViewFor(widgetId).assertSignedOutPlaceholder()
        assertNull(store.read())
    }

    @Test
    @Config(sdk = [28])
    fun coldStartLegacyFactoryRetriesFailedDiskClearWhenStorageRecovers() = runBlocking {
        val manager = AppWidgetManager.getInstance(app)
        val shadowManager = shadowOf(manager)
        val widgetId =
            shadowManager.createWidget(
                StatusChatsWidgetProvider::class.java,
                R.layout.widget_status_chats_list,
            )
        val file = temp.newFolder().resolve("legacy-clear-retry.preferences_pb")
        persistWithFailedClear(file, privateSnapshot())
        auth.state.value = AuthenticationState(initialized = true)

        val job = SupervisorJob()
        val scope = CoroutineScope(Dispatchers.IO + job)
        try {
            val raw =
                PreferenceDataStoreFactory.create(
                    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
                    scope = scope,
                    produceFile = { file },
                )
            val faultStore = FaultInjectingDataStore(raw)
            val coldStore = DataStoreWidgetSnapshotStore(faultStore)
            app.widgetSnapshotPublisherOverride = publisher(coldStore)

            faultStore.failWrites = true
            val factory = StatusChatsRemoteViewsFactory(app)
            factory.onCreate()
            factory.onDataSetChanged()
            assertEquals(0, factory.count)
            assertEquals(1, faultStore.updateCalls)
            shadowManager.getViewFor(widgetId).assertSignedOutPlaceholder()

            faultStore.failWrites = false
            factory.onDataSetChanged()
            assertEquals(0, factory.count)
            assertEquals(2, faultStore.updateCalls)
            factory.onDataSetChanged()
            assertEquals(2, faultStore.updateCalls)
            factory.onDestroy()
        } finally {
            app.widgetSnapshotPublisherOverride = null
            withContext(NonCancellable) { job.cancelAndJoin() }
        }
        withColdStore(file) { verified -> assertNull(verified.read()) }
    }
}
