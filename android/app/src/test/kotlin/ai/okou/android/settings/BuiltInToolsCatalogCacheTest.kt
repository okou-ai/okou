package ai.okou.android.settings

import ai.okou.android.ChatListApiFixture
import ai.okou.android.DefaultModelApiFixture
import ai.okou.android.ProactiveSettingsApiFixture
import ai.okou.android.SettingsApiFixture
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.HttpRejection
import ai.okou.android.api.generated.DefaultModelPreference
import ai.okou.android.api.generated.UpdateDefaultModelPreference
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.state.SettingsDestination
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class BuiltInToolsCatalogCacheTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun aRetiredCatalogDenialCannotEvictTheReplacementRead() = runTest {
        val families = listOf(DataToolFamily("finance", emptyMap()))
        val oldResponse = CompletableDeferred<Unit>()
        var read: suspend () -> List<DataToolFamily> = {
            withContext(NonCancellable) {
                oldResponse.await()
                throw HttpRejection(403, null, null)
            }
        }
        val service =
            object : FixtureService() {
                override suspend fun catalog() = read()
            }
        val settings =
            BuiltInToolsSettings(
                backgroundScope,
                service,
                identity,
                cache = null,
                authorized = { true },
                onSessionFailure = {},
                catalogClock = TestTimeSource(),
                notice = {},
            )
        try {
            settings.show()
            runCurrent()
            read = { families }
            settings.refresh()
            runCurrent()
            assertEquals(families, settings.state.value.catalog.value)
            oldResponse.complete(Unit)
            runCurrent()
            assertEquals(families, settings.state.value.catalog.value)
        } finally {
            oldResponse.complete(Unit)
        }
    }

    @Test
    fun catalogUsesMonotonicClockIndependentlyOfWallClockAndRevalidatesSilentlyWhenFresh() =
        runTest {
            val clock = TestTimeSource()
            var wallMillis = 1_000L
            val initial = listOf(DataToolFamily("finance", emptyMap()))
            val refreshed = listOf(DataToolFamily("social", emptyMap()))
            var nextCatalog = CompletableDeferred(initial)
            var reads = 0
            val service =
                object : FixtureService() {
                    override suspend fun catalog(): List<DataToolFamily> {
                        reads++
                        return nextCatalog.await()
                    }
                }
            val settings =
                BuiltInToolsSettings(
                    backgroundScope,
                    service,
                    identity,
                    cache = null,
                    authorized = { true },
                    onSessionFailure = {},
                    nowMillis = { wallMillis },
                    catalogClock = clock,
                    notice = {},
                )

            settings.show()
            runCurrent()
            assertEquals(initial, settings.state.value.catalog.value)
            assertEquals(1, reads)

            // Wall clock jumps far forward, but monotonic clock is still within 10 minutes.
            wallMillis += 60 * 60_000L
            clock += 2.minutes
            nextCatalog = CompletableDeferred()
            settings.hidePage()
            settings.show()
            runCurrent()
            assertEquals(2, reads)
            assertEquals(initial, settings.state.value.catalog.value)
            assertFalse(settings.state.value.catalog.refreshing)
            assertNull(settings.state.value.catalog.initialReadStartedAt)

            nextCatalog.complete(refreshed)
            runCurrent()
            assertEquals(refreshed, settings.state.value.catalog.value)
        }

    @Test
    fun openPageRetainsExpiredCatalogAcrossForegroundResumeWhileReentryResetsToColdRead() =
        runTest {
            val clock = TestTimeSource()
            val families = listOf(DataToolFamily("finance", emptyMap()))
            var isAuthorized = true
            var nextCatalog = CompletableDeferred(families)
            val service =
                object : FixtureService() {
                    override suspend fun catalog() = nextCatalog.await()
                }
            val settings =
                BuiltInToolsSettings(
                    backgroundScope,
                    service,
                    identity,
                    cache = null,
                    authorized = { isAuthorized },
                    onSessionFailure = {},
                    catalogClock = clock,
                    notice = {},
                )

            settings.show()
            runCurrent()
            assertEquals(families, settings.state.value.catalog.value)

            // Backgrounding and returning to foreground while the page stays open keeps content.
            settings.setForeground(false)
            clock += 10.minutes
            nextCatalog = CompletableDeferred()
            settings.setForeground(true)
            runCurrent()
            assertEquals(families, settings.state.value.catalog.value)
            assertTrue(settings.state.value.catalog.refreshing)
            assertNull(settings.state.value.catalog.initialReadStartedAt)

            // Losing authorization during an expired-while-open refresh clears refreshing cleanly.
            isAuthorized = false
            nextCatalog.completeExceptionally(ApiFailure.Http(503, null, null, null))
            runCurrent()
            assertFalse(settings.state.value.catalog.refreshing)
            isAuthorized = true

            // Leaving and re-entering after expiry discards the snapshot for cold first-read.
            settings.hidePage()
            nextCatalog = CompletableDeferred()
            settings.show()
            runCurrent()
            assertNull(settings.state.value.catalog.value)
            assertFalse(settings.state.value.catalog.refreshing)
            val firstColdMark = checkNotNull(settings.state.value.catalog.initialReadStartedAt)

            // Re-entering again on the exact same monotonic tick produces a distinct TimeMark.
            settings.hidePage()
            settings.show()
            runCurrent()
            val secondColdMark = checkNotNull(settings.state.value.catalog.initialReadStartedAt)
            assertNotEquals(firstColdMark, secondColdMark)

            // Calling show(foreground = false) while already open cancels active reads cleanly.
            settings.show(foreground = false)
            runCurrent()
            assertNull(settings.state.value.catalog.initialReadStartedAt)
            assertFalse(settings.state.value.catalog.refreshing)
        }

    @Test
    fun catalog401And403EvictCachedSnapshot() = runTest {
        val clock = TestTimeSource()
        val families = listOf(DataToolFamily("finance", emptyMap()))
        for (denial in
            listOf<Exception>(
                ApiFailure.Http(403, null, null, null),
                HttpRejection(401, null, null),
                ApiFailure.Unauthenticated(),
            )) {
            var failWith: Exception? = null
            var held: CompletableDeferred<List<DataToolFamily>>? = null
            val service =
                object : FixtureService() {
                    override suspend fun catalog(): List<DataToolFamily> {
                        held?.let {
                            return it.await()
                        }
                        failWith?.let { throw it }
                        return families
                    }
                }
            val settings =
                BuiltInToolsSettings(
                    backgroundScope,
                    service,
                    identity,
                    cache = null,
                    authorized = { true },
                    onSessionFailure = {},
                    catalogClock = clock,
                    notice = {},
                )
            settings.show()
            runCurrent()
            assertEquals(families, settings.state.value.catalog.value)

            failWith = denial
            settings.refresh()
            runCurrent()
            assertNull(settings.state.value.catalog.value)
            assertTrue(settings.state.value.catalog.initialFailure)
            assertNull(settings.state.value.catalog.refreshFailure)

            // Re-entering after eviction starts a cold read rather than restoring evicted data.
            failWith = null
            val next = CompletableDeferred<List<DataToolFamily>>()
            held = next
            settings.hidePage()
            settings.show()
            runCurrent()
            assertNull(settings.state.value.catalog.value)
            assertNotNull(settings.state.value.catalog.initialReadStartedAt)
            next.complete(families)
            runCurrent()
            assertEquals(families, settings.state.value.catalog.value)
        }

        // Workspace preference 401 also evicts catalogSnapshot, cancels any concurrent pre-401
        // public catalog read, and clears savingTools even when onSessionFailure synchronously
        // flips authorized to false.
        var isAuthorized = true
        var failDisabledTools = false
        var failSetEnabled = false
        var holdCatalog: CompletableDeferred<List<DataToolFamily>>? = null
        val workspaceService =
            object : FixtureService() {
                override suspend fun catalog(): List<DataToolFamily> =
                    holdCatalog?.await() ?: families

                override suspend fun disabledTools(): Set<String> {
                    if (failDisabledTools) throw ApiFailure.Http(401, null, null, null)
                    return emptySet()
                }

                override suspend fun setEnabled(id: String, enabled: Boolean): Boolean {
                    if (failSetEnabled) throw ApiFailure.Http(401, null, null, null)
                    return enabled
                }
            }
        val workspaceTools =
            BuiltInToolsSettings(
                backgroundScope,
                workspaceService,
                identity,
                cache = null,
                authorized = { isAuthorized },
                onSessionFailure = { isAuthorized = false },
                catalogClock = clock,
                notice = {},
            )
        workspaceTools.show()
        runCurrent()
        assertEquals(families, workspaceTools.state.value.catalog.value)

        val pre401Catalog = CompletableDeferred<List<DataToolFamily>>()
        holdCatalog = pre401Catalog
        failDisabledTools = true
        workspaceTools.refresh()
        runCurrent()
        assertFalse(isAuthorized)
        assertNull(workspaceTools.state.value.catalog.value)

        // Completing the pre-401 public catalog call after re-authorizing cannot resurrect the
        // evicted snapshot before a new read is requested.
        failDisabledTools = false
        isAuthorized = true
        pre401Catalog.complete(families)
        runCurrent()
        assertNull(workspaceTools.state.value.catalog.value)

        // Recovering while the page remains open performs a cold first read rather than retaining
        // evicted catalog content as an expired-while-open refresh.
        val reloaded = CompletableDeferred<List<DataToolFamily>>()
        holdCatalog = reloaded
        workspaceTools.show()
        runCurrent()
        assertNull(workspaceTools.state.value.catalog.value)
        assertFalse(workspaceTools.state.value.catalog.refreshing)
        assertNotNull(workspaceTools.state.value.catalog.initialReadStartedAt)
        reloaded.complete(families)
        runCurrent()
        assertEquals(families, workspaceTools.state.value.catalog.value)

        // A 401 during a tool toggle evicts the catalog and clears savingTools so subsequent
        // preference refreshes are not blocked on an orphaned pending toggle.
        holdCatalog = null
        failSetEnabled = true
        workspaceTools.toggle(webSearchTool, false)
        runCurrent()
        assertFalse(isAuthorized)
        assertNull(workspaceTools.state.value.catalog.value)
        assertTrue(workspaceTools.state.value.savingTools.isEmpty())
        failSetEnabled = false
        isAuthorized = true
        workspaceTools.show()
        runCurrent()
        assertEquals(families, workspaceTools.state.value.catalog.value)
        assertEquals(true, workspaceTools.state.value.enabled(webSearchTool))
    }

    @Test
    fun persistedToolAndImageCacheTimestampsUseInjectedWallClock() = runTest {
        val file = temporary.newFolder().resolve("settings.preferences_pb")
        val cache = WorkspaceSettingsCache.create(backgroundScope) { file }
        val fixedWallMillis = 1_700_000_000_123L
        val settings =
            BuiltInToolsSettings(
                backgroundScope,
                FixtureService(),
                identity,
                cache = cache,
                authorized = { true },
                onSessionFailure = {},
                nowMillis = { fixedWallMillis },
                catalogClock = TestTimeSource(),
                notice = {},
            )
        settings.show()
        runCurrent()

        val disabled =
            cache.load(identity, "built-in-tools-disabled", SetSerializer(String.serializer()))
        val image = cache.load(identity, "image-generation-model", String.serializer())
        assertEquals(fixedWallMillis, disabled?.readAt)
        assertEquals(fixedWallMillis, image?.readAt)
    }

    @Test
    fun proactiveSettingsPersistedCacheUsesInjectedWallClock() = runTest {
        ChatListApiFixture().use { api ->
            ProactiveSettingsApiFixture(api)
            val file = temporary.newFolder().resolve("proactive.preferences_pb")
            val cache = WorkspaceSettingsCache.create(backgroundScope) { file }
            val fixedWallMillis = 1_700_000_000_456L
            val model =
                ProactiveSettingsModel(
                    backgroundScope,
                    api.service.proactivePreferences,
                    api.identity,
                    cache,
                    authorized = { true },
                    onSessionFailure = {},
                    notice = {},
                    nowMillis = { fixedWallMillis },
                )
            model.show()
            model.morningBrief.state.first { it.confirmed != null }
            val cached =
                cache.load(
                    api.identity,
                    ProactiveSetting.MorningBrief.cacheKey,
                    ProactivePreference.serializer(),
                )
            assertEquals(fixedWallMillis, cached?.readAt)
        }
    }

    @Test
    fun workspaceSettingsForwardsWallClockToDefaultModelRefresh() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val viewModels = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                DefaultModelApiFixture(api)
                val file = temporary.newFolder().resolve("default-model.preferences_pb")
                val defaultStore =
                    DefaultModelStore(
                        PreferenceDataStoreFactory.create(scope = backgroundScope) { file },
                        backgroundScope,
                    )
                val fixedWallMillis = 1_700_000_000_789L
                val families = listOf(DataToolFamily("finance", emptyMap()))
                var rejectEmail = false
                var isAuthorized = true
                val service =
                    object : WorkspaceSession by api.service {
                        override val builtInTools: BuiltInToolsService =
                            object : FixtureService() {
                                override suspend fun catalog(): List<DataToolFamily> = families
                            }

                        override suspend fun emailSubscription() =
                            if (rejectEmail) throw ApiFailure.Http(401, null, null, null)
                            else api.service.emailSubscription()
                    }
                val workspaceSettings =
                    ViewModelProvider(
                        viewModels,
                        viewModelFactory {
                            initializer {
                                WorkspaceSettingsModel(
                                    service,
                                    api.identity,
                                    defaultStore,
                                    initialWorkspaceAdmin = false,
                                    readWorkspaceAdmin = { false },
                                    authorized = { isAuthorized },
                                    onSessionFailure = { isAuthorized = false },
                                    nowMillis = { fixedWallMillis },
                                    monotonicMillis = { testScheduler.currentTime },
                                )
                            }
                        },
                    )[WorkspaceSettingsModel::class.java]
                defaultStore.save(
                    api.identity,
                    DefaultModelRecord(
                        DefaultModelPreference(null, null, emptyMap()),
                        lastRefreshMillis = null,
                    ),
                )
                workspaceSettings.defaultModel.showSettings(SettingsDestination.Overview)
                workspaceSettings.defaultModel.foreground(true)
                workspaceSettings.defaultModel.state.first { it.options != null }
                workspaceSettings.defaultModel.showSettings(null)
                val refreshed =
                    workspaceSettings.defaultModel.state.first {
                        it.record?.lastRefreshMillis != null
                    }
                assertEquals(fixedWallMillis, refreshed.record?.lastRefreshMillis)

                val tools = checkNotNull(workspaceSettings.builtInTools)
                tools.show()
                tools.state.first { it.catalog.value == families }

                // A 401 on a sibling settings resource evicts both defaultModel.options and
                // builtInTools.catalog in memory before retiring the session.
                rejectEmail = true
                workspaceSettings.emailSubscription.visible(true)
                runCurrent()
                assertFalse(isAuthorized)
                assertNull(workspaceSettings.defaultModel.state.value.options)
                assertNull(tools.state.value.catalog.value)
            }
        } finally {
            viewModels.clear()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun defaultModelCatalogEvictsOptionsOn401And403WhileKeepingCatalogOnWrite403() = runTest {
        ChatListApiFixture().use { api ->
            DefaultModelApiFixture(api)
            var catalogError: Exception? = null
            var writeError: Exception? = null
            var isAuthorized = true
            val service =
                object : WorkspaceSession by api.service {
                    override suspend fun userModels() =
                        catalogError?.let { throw it } ?: api.service.userModels()

                    override suspend fun updateDefaultModelPreference(
                        update: UpdateDefaultModelPreference,
                    ): DefaultModelPreference =
                        writeError?.let { throw it }
                            ?: api.service.updateDefaultModelPreference(update)
                }
            val file = temporary.newFolder().resolve("default-model-evict.preferences_pb")
            val defaultStore =
                DefaultModelStore(
                    PreferenceDataStoreFactory.create(scope = backgroundScope) { file },
                    backgroundScope,
                )
            val model =
                DefaultModelSettings(
                    backgroundScope,
                    service,
                    api.identity,
                    defaultStore,
                    authorized = { isAuthorized },
                    nowMillis = { testScheduler.currentTime },
                    monotonicMillis = { testScheduler.currentTime },
                ) { error ->
                    if (
                        error is ApiFailure.Unauthenticated ||
                            error is ApiFailure.Http && error.status == 401
                    ) {
                        isAuthorized = false
                    }
                }
            model.showSettings(SettingsDestination.Overview)
            model.foreground(true)
            model.state.first { it.options != null && it.record != null }

            // Catalog 403 evicts cached options without showing a stale-cache refresh snackbar.
            catalogError = ApiFailure.Http(403, null, null, null)
            model.foreground(false)
            model.foreground(true)
            runCurrent()
            assertNull(model.state.value.options)
            assertTrue(model.state.value.catalogUnavailable)
            assertNull(model.state.value.settingsCatalogRefreshFailure)

            // Recovering catalog access reloads options.
            catalogError = null
            model.foreground(false)
            model.foreground(true)
            model.state.first { it.options != null }

            // A 403 on write rolls back the save while keeping the readable model catalog intact.
            writeError = ApiFailure.Http(403, null, null, null)
            model.select("gpt-test")
            val rolledBack = model.state.first { it.saveFeedback != null }
            assertNotNull(rolledBack.options)
            assertEquals(DefaultModelNotice.SaveRolledBack, rolledBack.saveFeedback?.value)

            // A 401 on write evicts options, clears the unconfirmed pending save, and reloads
            // cleanly when re-entering Settings Overview after authorization recovers.
            writeError = ApiFailure.Http(401, null, null, null)
            model.select("claude-test")
            runCurrent()
            assertFalse(isAuthorized)
            assertNull(model.state.value.options)
            assertNull(model.state.value.pending)

            writeError = null
            isAuthorized = true
            model.showSettings(SettingsDestination.Overview)
            model.state.first { it.options != null }

            // A 401 on catalog refresh evicts options even when onFailure retires the session,
            // without marking the catalog as 403-unavailable.
            catalogError = ApiFailure.Http(401, null, null, null)
            model.foreground(false)
            model.foreground(true)
            runCurrent()
            assertFalse(isAuthorized)
            assertNull(model.state.value.options)
            assertFalse(model.state.value.catalogUnavailable)

            // Background preference refresh 401 evicts options without setting catalogUnavailable,
            // while a 403 on preference refresh evicts options and marks catalogUnavailable.
            catalogError = null
            isAuthorized = true
            model.showSettings(SettingsDestination.Overview)
            model.state.first { it.options != null }
            assertFalse(model.state.value.catalogUnavailable)

            catalogError = ApiFailure.Http(401, null, null, null)
            model.showSettings(null)
            runCurrent()
            assertFalse(isAuthorized)
            assertNull(model.state.value.options)
            assertFalse(model.state.value.catalogUnavailable)

            catalogError = null
            isAuthorized = true
            model.showSettings(SettingsDestination.Overview)
            model.state.first { it.options != null }

            catalogError = ApiFailure.Http(403, null, null, null)
            model.showSettings(null)
            runCurrent()
            assertTrue(isAuthorized)
            assertNull(model.state.value.options)
            assertTrue(model.state.value.catalogUnavailable)
        }
    }

    @Test
    fun immediateConversationCatalog401ClearsCatalogReadHandleForRecovery() = runTest {
        ChatListApiFixture().use { api ->
            DefaultModelApiFixture(api)
            var catalogError: Exception? = null
            var isAuthorized = true
            val service =
                object : WorkspaceSession by api.service {
                    override suspend fun userModels() =
                        catalogError?.let { throw it } ?: api.service.userModels()
                }
            val file = temporary.newFolder().resolve("default-model-immediate.preferences_pb")
            val defaultStore =
                DefaultModelStore(
                    PreferenceDataStoreFactory.create(scope = backgroundScope) { file },
                    backgroundScope,
                )
            val immediateScope =
                CoroutineScope(UnconfinedTestDispatcher(testScheduler) + SupervisorJob())
            try {
                val model =
                    DefaultModelSettings(
                        immediateScope,
                        service,
                        api.identity,
                        defaultStore,
                        authorized = { isAuthorized },
                        nowMillis = { testScheduler.currentTime },
                        monotonicMillis = { testScheduler.currentTime },
                    ) { error ->
                        if (
                            error is ApiFailure.Unauthenticated ||
                                error is ApiFailure.Http && error.status == 401
                        ) {
                            isAuthorized = false
                        }
                    }
                // Synchronous 401 on an immediate dispatcher (like Dispatchers.Main.immediate)
                // during conversation-only catalog visibility must not leave a stale catalogRead
                // handle blocking subsequent recovery when conversation stays visible.
                catalogError = ApiFailure.Http(401, null, null, null)
                model.foreground(true)
                model.showConversation(true)
                assertFalse(isAuthorized)
                assertNull(model.state.value.options)
                assertNull(model.state.value.catalogReadStartedAt)

                catalogError = null
                isAuthorized = true
                model.showConversation(true)
                model.state.first { it.options != null }
            } finally {
                immediateScope.cancel()
            }
        }
    }

    @Test
    fun workspaceSettings401CancelsRetryingToolAndDefaultModelWrites() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val viewModels = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                DefaultModelApiFixture(api)
                val file = temporary.newFolder().resolve("settings-cancel-writes.preferences_pb")
                val defaultStore =
                    DefaultModelStore(
                        PreferenceDataStoreFactory.create(scope = backgroundScope) { file },
                        backgroundScope,
                    )
                val families = listOf(DataToolFamily("finance", emptyMap()))
                var toolSaveCalls = 0
                var defaultModelSaveCalls = 0
                var rejectEmail = false
                var isAuthorized = true
                val service =
                    object : WorkspaceSession by api.service {
                        override val builtInTools: BuiltInToolsService =
                            object : FixtureService() {
                                override suspend fun catalog(): List<DataToolFamily> = families

                                override suspend fun setEnabled(
                                    id: String,
                                    enabled: Boolean,
                                ): Boolean {
                                    toolSaveCalls++
                                    throw ApiFailure.Http(429, null, null, retryAfterSeconds = 60)
                                }
                            }

                        override suspend fun updateDefaultModelPreference(
                            update: UpdateDefaultModelPreference,
                        ): DefaultModelPreference {
                            defaultModelSaveCalls++
                            throw ApiFailure.Http(429, null, null, retryAfterSeconds = 60)
                        }

                        override suspend fun emailSubscription() =
                            if (rejectEmail) throw ApiFailure.Http(401, null, null, null)
                            else api.service.emailSubscription()
                    }
                val workspaceSettings =
                    ViewModelProvider(
                        viewModels,
                        viewModelFactory {
                            initializer {
                                WorkspaceSettingsModel(
                                    service,
                                    api.identity,
                                    defaultStore,
                                    initialWorkspaceAdmin = false,
                                    readWorkspaceAdmin = { false },
                                    authorized = { isAuthorized },
                                    onSessionFailure = { isAuthorized = false },
                                    nowMillis = { testScheduler.currentTime },
                                    monotonicMillis = { testScheduler.currentTime },
                                )
                            }
                        },
                    )[WorkspaceSettingsModel::class.java]
                workspaceSettings.defaultModel.showSettings(SettingsDestination.Overview)
                workspaceSettings.defaultModel.foreground(true)
                workspaceSettings.defaultModel.state.first {
                    it.options != null && it.record != null
                }

                val tools = checkNotNull(workspaceSettings.builtInTools)
                tools.show()
                tools.state.first { it.catalog.value == families && it.disabled != null }

                tools.toggle(webSearchTool, false)
                workspaceSettings.defaultModel.select("gpt-test")
                runCurrent()
                assertEquals(1, toolSaveCalls)
                assertEquals(1, defaultModelSaveCalls)
                assertFalse(tools.state.value.savingTools.isEmpty())
                assertNotNull(workspaceSettings.defaultModel.state.value.pending)

                // A sibling 401 immediately cancels retrying tool and default-model writes and
                // clears their pending state without waiting for the 60s retry window.
                rejectEmail = true
                workspaceSettings.emailSubscription.visible(true)
                runCurrent()
                assertFalse(isAuthorized)
                assertNull(tools.state.value.catalog.value)
                assertTrue(tools.state.value.savingTools.isEmpty())
                assertNull(workspaceSettings.defaultModel.state.value.options)
                assertNull(workspaceSettings.defaultModel.state.value.pending)

                advanceTimeBy(120_000L)
                runCurrent()
                assertEquals(1, toolSaveCalls)
                assertEquals(1, defaultModelSaveCalls)
            }
        } finally {
            viewModels.clear()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun settings401ClearsSiblingPendingWritesAndOverviewReentryRetriesFailedModelCatalog() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val viewModels = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    SettingsApiFixture(api)
                    DefaultModelApiFixture(api)
                    val proactiveFixture = ProactiveSettingsApiFixture(api)
                    proactiveFixture.morningWriteStatus = 429
                    val file = temporary.newFolder().resolve("settings-sibling-401.preferences_pb")
                    val defaultStore =
                        DefaultModelStore(
                            PreferenceDataStoreFactory.create(scope = backgroundScope) { file },
                            backgroundScope,
                        )
                    var emailSaveCalls = 0
                    var rejectAccountSwitch401 = false
                    var failModelCatalog503 = false
                    var isAuthorized = true
                    val service =
                        object : WorkspaceSession by api.service {
                            override suspend fun updateEmailSubscription(subscribed: Boolean) =
                                run {
                                    emailSaveCalls++
                                    throw ApiFailure.Http(429, null, null, retryAfterSeconds = 60)
                                }

                            override suspend fun activateModelAccount(accountId: String) =
                                if (rejectAccountSwitch401) {
                                    throw ApiFailure.Http(401, null, null, null)
                                } else {
                                    api.service.activateModelAccount(accountId)
                                }

                            override suspend fun userModels() =
                                if (failModelCatalog503) {
                                    throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0)
                                } else {
                                    api.service.userModels()
                                }
                        }
                    val workspaceSettings =
                        ViewModelProvider(
                            viewModels,
                            viewModelFactory {
                                initializer {
                                    WorkspaceSettingsModel(
                                        service,
                                        api.identity,
                                        defaultStore,
                                        initialWorkspaceAdmin = false,
                                        readWorkspaceAdmin = { false },
                                        authorized = { isAuthorized },
                                        onSessionFailure = { isAuthorized = false },
                                        nowMillis = { testScheduler.currentTime },
                                        monotonicMillis = { testScheduler.currentTime },
                                    )
                                }
                            },
                        )[WorkspaceSettingsModel::class.java]

                    workspaceSettings.visible(SettingsDestination.ModelAccounts)
                    workspaceSettings.uiState.first { it.accounts.value != null }

                    workspaceSettings.emailSubscription.visible(true)
                    workspaceSettings.emailSubscription.state.first { it.read.value != null }
                    val initialSubscribed =
                        workspaceSettings.emailSubscription.state.value.read.value!!.subscribed

                    val proactive = checkNotNull(workspaceSettings.proactive)
                    proactive.show()
                    proactive.morningBrief.state.first { it.confirmed != null }
                    val initialMorning = proactive.morningBrief.state.value.confirmed!!.enabled

                    val proactiveWriteStarted = CountDownLatch(1)
                    val proactiveWriteRelease = CountDownLatch(1)
                    proactiveFixture.beforeMorningWrite = {
                        proactiveWriteStarted.countDown()
                        check(proactiveWriteRelease.await(10, TimeUnit.SECONDS))
                    }
                    try {
                        proactive.morningBrief.choose(!initialMorning)
                        withContext(Dispatchers.IO) {
                            assertTrue(proactiveWriteStarted.await(10, TimeUnit.SECONDS))
                        }
                        workspaceSettings.emailSubscription.subscribe(!initialSubscribed)
                        runCurrent()

                        assertEquals(1, emailSaveCalls)
                        assertEquals(1, proactiveFixture.writes.size)
                        assertNotNull(workspaceSettings.emailSubscription.state.value.desired)
                        assertNotNull(proactive.morningBrief.state.value.choice)

                        // A 401 during model-account activation clears its own switching state and
                        // immediately cancels and clears sibling pending email and proactive
                        // writes.
                        rejectAccountSwitch401 = true
                        workspaceSettings.activate(SettingsApiFixture.alternateAccount)
                        runCurrent()
                        assertFalse(isAuthorized)
                        assertTrue(workspaceSettings.uiState.value.switching.isEmpty())
                        assertNull(workspaceSettings.emailSubscription.state.value.desired)
                        assertNull(proactive.morningBrief.state.value.choice)

                        proactiveWriteRelease.countDown()
                        advanceTimeBy(120_000L)
                        runCurrent()
                        assertEquals(1, emailSaveCalls)
                        assertEquals(1, proactiveFixture.writes.size)
                    } finally {
                        proactiveWriteRelease.countDown()
                    }

                    // After a cold catalog failure on Settings Overview, navigating to
                    // Instructions and back to Overview retries and recovers the model catalog.
                    rejectAccountSwitch401 = false
                    isAuthorized = true
                    failModelCatalog503 = true
                    workspaceSettings.defaultModel.foreground(true)
                    workspaceSettings.defaultModel.showSettings(SettingsDestination.Overview)
                    runCurrent()
                    assertTrue(workspaceSettings.defaultModel.state.value.catalogUnavailable)
                    assertNull(workspaceSettings.defaultModel.state.value.options)

                    workspaceSettings.defaultModel.showSettings(SettingsDestination.Instructions)
                    runCurrent()
                    failModelCatalog503 = false
                    workspaceSettings.defaultModel.showSettings(SettingsDestination.Overview)
                    workspaceSettings.defaultModel.state.first { it.options != null }
                    assertFalse(workspaceSettings.defaultModel.state.value.catalogUnavailable)
                }
            } finally {
                viewModels.clear()
                runCurrent()
                Dispatchers.resetMain()
            }
        }

    private open class FixtureService : BuiltInToolsService {
        override suspend fun catalog(): List<DataToolFamily> = emptyList()

        override suspend fun disabledTools(): Set<String> = emptySet()

        override suspend fun setEnabled(id: String, enabled: Boolean): Boolean = enabled

        override suspend fun imageModel(): String? = "gpt-image-2"

        override suspend fun selectImageModel(id: String): String = id
    }

    private companion object {
        val identity = WorkspaceIdentity("https://api.okou.ai", "user-a", "session-a", "org-a")
    }
}
