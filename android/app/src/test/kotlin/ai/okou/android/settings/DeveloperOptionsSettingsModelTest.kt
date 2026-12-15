package ai.okou.android.settings

import ai.okou.android.ChatListApiFixture
import ai.okou.android.SettingsApiFixture
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.EnabledFeatureSwitches
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.parseBuildCommitSha
import ai.okou.android.state.SettingsDestination
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class DeveloperOptionsSettingsModelTest {
    @get:Rule val temporary = TemporaryFolder()
    private val presentationJobs = mutableListOf<Job>()

    @Test
    fun packagedCommitShaBuildsTheExactGithubCommitUrl() {
        val sha = "0123456789abcdef0123456789abcdef01234567"
        val packaged = parseBuildCommitSha("$sha\n")
        assertEquals(sha, packaged)
        assertEquals(
            "https://github.com/okou-ai/okou/commit/$sha",
            githubCommitUrl(packaged).toString(),
        )
    }

    @Test
    fun malformedPackagedCommitShaIsRejected() {
        for (invalid in listOf("", "A".repeat(40), "x".repeat(40), "a".repeat(39))) {
            assertThrows(IllegalArgumentException::class.java) { parseBuildCommitSha(invalid) }
        }
    }

    @Test
    fun startupAndUnrelatedSettingsSubpagesDoNotReadFeatureSwitches() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = SettingsApiFixture(api)
                fixture.enabledFeatureSwitches = listOf("_debug")
                val cache =
                    WorkspaceSettingsCache.create(backgroundScope) {
                        temporary.newFolder().resolve("settings.preferences_pb")
                    }
                val model = settings(store, api, cache = cache)
                runCurrent()
                assertEquals(0, fixture.featureSwitchReads.get())
                assertNull(model.uiState.value.conversationOptions.value?.debug)

                model.visible(SettingsDestination.ModelAccounts)
                runCurrent()
                model.visible(SettingsDestination.CreditBalance)
                runCurrent()
                assertEquals(0, fixture.featureSwitchReads.get())
                assertNull(model.uiState.value.conversationOptions.value?.debug)
            }
        } finally {
            closeOwners(store)
        }
    }

    @Test
    fun overviewRefreshesOncePerVisitRestoresCacheOnReopenAndUpdatesWhenDisabled() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val firstStore = ViewModelStore()
        val secondStore = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = SettingsApiFixture(api)
                fixture.enabledFeatureSwitches = listOf("_debug")
                val cacheFile = temporary.newFolder().resolve("settings.preferences_pb")
                val cache = WorkspaceSettingsCache.create(backgroundScope) { cacheFile }

                val first = settings(firstStore, api, cache = cache)
                first.visible(SettingsDestination.Overview)
                val firstState = first.uiState.first { it.conversationOptions.value?.debug == true }
                assertEquals(true, firstState.conversationOptions.value?.debug)
                assertEquals(1, fixture.featureSwitchReads.get())

                first.visible(SettingsDestination.DeveloperOptions)
                runCurrent()
                first.visible(SettingsDestination.Overview)
                runCurrent()
                first.visible(SettingsDestination.Account)
                runCurrent()
                first.visible(SettingsDestination.Overview)
                runCurrent()
                assertEquals(1, fixture.featureSwitchReads.get())

                first.visible(null)
                runCurrent()

                val releaseReopenRead = CompletableDeferred<Unit>()
                fixture.enabledFeatureSwitches = emptyList()
                val blockedService =
                    object : WorkspaceSession by api.service {
                        override suspend fun featureSwitches(): EnabledFeatureSwitches {
                            releaseReopenRead.await()
                            return api.service.featureSwitches()
                        }
                    }
                val reopened = settings(secondStore, api, cache = cache, service = blockedService)
                reopened.visible(SettingsDestination.Overview)
                val restored =
                    reopened.uiState.first { it.conversationOptions.value?.debug == true }
                assertEquals(
                    ConversationSwitches(debug = true),
                    restored.conversationOptions.value,
                )
                assertFalse(restored.conversationOptions.initialFailure)

                releaseReopenRead.complete(Unit)
                val refreshed =
                    reopened.uiState.first { it.conversationOptions.value?.debug == false }
                assertEquals(ConversationSwitches(), refreshed.conversationOptions.value)
                assertEquals(2, fixture.featureSwitchReads.get())
            }
        } finally {
            closeOwners(firstStore, secondStore)
        }
    }

    @Test
    fun transientFailureRetainsCachedEnabledStateAnd403ClearsCache() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val firstStore = ViewModelStore()
        val secondStore = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = SettingsApiFixture(api)
                fixture.enabledFeatureSwitches = listOf("_debug")
                val cacheFile = temporary.newFolder().resolve("settings.preferences_pb")
                val cache = WorkspaceSettingsCache.create(backgroundScope) { cacheFile }

                var failureStatus: Int? = null
                var attempts = 0
                val service =
                    object : WorkspaceSession by api.service {
                        override suspend fun featureSwitches(): EnabledFeatureSwitches {
                            attempts += 1
                            failureStatus?.let { throw ApiFailure.Http(it, null, null, null) }
                            return api.service.featureSwitches()
                        }
                    }

                val first = settings(firstStore, api, cache = cache, service = service)
                first.visible(SettingsDestination.Overview)
                assertEquals(
                    true,
                    first.uiState
                        .first { it.conversationOptions.value?.debug == true }
                        .conversationOptions
                        .value
                        ?.debug,
                )

                first.visible(null)
                failureStatus = 500
                first.visible(SettingsDestination.DeveloperOptions)
                val failed = first.uiState.first { it.conversationOptions.unavailable }
                assertEquals(true, failed.conversationOptions.value?.debug)
                assertFalse(failed.conversationOptions.initialFailure)
                assertNull(failed.conversationOptions.refreshFailure)
                val attemptsAfterFailure = attempts
                first.visible(SettingsDestination.Overview)
                runCurrent()
                assertEquals(attemptsAfterFailure, attempts)

                first.visible(null)
                failureStatus = 403
                first.visible(SettingsDestination.Overview)
                val denied = first.uiState.first { it.conversationOptions.initialFailure }
                assertNull(denied.conversationOptions.value?.debug)
                assertTrue(denied.conversationOptions.initialFailure)

                val readStarted = CompletableDeferred<Unit>()
                val releaseRead = CompletableDeferred<Unit>()
                val blockedService =
                    object : WorkspaceSession by api.service {
                        override suspend fun featureSwitches(): EnabledFeatureSwitches {
                            readStarted.complete(Unit)
                            releaseRead.await()
                            return EnabledFeatureSwitches(emptyList())
                        }
                    }
                val reopened = settings(secondStore, api, cache = cache, service = blockedService)
                reopened.visible(SettingsDestination.Overview)
                readStarted.await()
                assertNull(reopened.uiState.value.conversationOptions.value?.debug)
                releaseRead.complete(Unit)
                assertEquals(
                    false,
                    reopened.uiState
                        .first { it.conversationOptions.value?.debug == false }
                        .conversationOptions
                        .value
                        ?.debug,
                )
            }
        } finally {
            closeOwners(firstStore, secondStore)
        }
    }

    @Test
    fun debugOptionsCacheIsIsolatedAcrossWorkspaces() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val firstStore = ViewModelStore()
        val secondStore = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = SettingsApiFixture(api)
                fixture.enabledFeatureSwitches = listOf("_debug")
                val cacheFile = temporary.newFolder().resolve("settings.preferences_pb")
                val cache = WorkspaceSettingsCache.create(backgroundScope) { cacheFile }

                val first = settings(firstStore, api, cache = cache)
                first.visible(SettingsDestination.Overview)
                assertEquals(
                    true,
                    first.uiState
                        .first { it.conversationOptions.value?.debug == true }
                        .conversationOptions
                        .value
                        ?.debug,
                )
                first.visible(null)

                val otherReadStarted = CompletableDeferred<Unit>()
                val releaseOtherRead = CompletableDeferred<Unit>()
                val otherService =
                    object : WorkspaceSession by api.service {
                        override suspend fun featureSwitches(): EnabledFeatureSwitches {
                            otherReadStarted.complete(Unit)
                            releaseOtherRead.await()
                            return EnabledFeatureSwitches(emptyList())
                        }
                    }
                val otherWorkspace = api.identity.copy(workspaceId = "org-other")
                val second =
                    settings(
                        secondStore,
                        api,
                        identity = otherWorkspace,
                        cache = cache,
                        service = otherService,
                    )
                second.visible(SettingsDestination.Overview)
                otherReadStarted.await()
                assertNull(second.uiState.value.conversationOptions.value?.debug)

                releaseOtherRead.complete(Unit)
                assertEquals(
                    false,
                    second.uiState
                        .first { it.conversationOptions.value?.debug == false }
                        .conversationOptions
                        .value
                        ?.debug,
                )
            }
        } finally {
            closeOwners(firstStore, secondStore)
        }
    }

    @Test
    fun conversationRestoresCachedDebugStateRefreshesOnceAndResetsOnLeave() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val firstStore = ViewModelStore()
        val secondStore = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = SettingsApiFixture(api)
                fixture.enabledFeatureSwitches = listOf("_debug")
                val cacheFile = temporary.newFolder().resolve("settings.preferences_pb")
                val cache = WorkspaceSettingsCache.create(backgroundScope) { cacheFile }

                val first = settings(firstStore, api, cache = cache)
                first.showConversation(true)
                assertEquals(
                    true,
                    first.uiState
                        .first { it.conversationOptions.value?.debug == true }
                        .conversationOptions
                        .value
                        ?.debug,
                )
                assertEquals(1, fixture.featureSwitchReads.get())

                // Direct ModelAccounts entry while transitioning from a conversation adds no read.
                first.visible(SettingsDestination.ModelAccounts)
                first.showConversation(false)
                runCurrent()
                assertEquals(1, fixture.featureSwitchReads.get())

                // Leaving both Settings and conversation resets the per-visit refresh latch.
                first.visible(null)
                runCurrent()

                val releaseReopenRead = CompletableDeferred<Unit>()
                fixture.enabledFeatureSwitches = emptyList()
                val blockedService =
                    object : WorkspaceSession by api.service {
                        override suspend fun featureSwitches(): EnabledFeatureSwitches {
                            releaseReopenRead.await()
                            return api.service.featureSwitches()
                        }
                    }
                val reopened = settings(secondStore, api, cache = cache, service = blockedService)
                reopened.showConversation(true)
                val restored =
                    reopened.uiState.first { it.conversationOptions.value?.debug == true }
                assertEquals(true, restored.conversationOptions.value?.debug)
                assertFalse(restored.conversationOptions.initialFailure)

                releaseReopenRead.complete(Unit)
                assertEquals(
                    false,
                    reopened.uiState
                        .first { it.conversationOptions.value?.debug == false }
                        .conversationOptions
                        .value
                        ?.debug,
                )
                assertEquals(2, fixture.featureSwitchReads.get())
            }
        } finally {
            closeOwners(firstStore, secondStore)
        }
    }

    @Test
    fun directConversationToSettingsOverviewTransitionRefreshesDebugState() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = SettingsApiFixture(api)
                fixture.enabledFeatureSwitches = emptyList()
                val model = settings(store, api)

                model.showConversation(true)
                assertEquals(
                    false,
                    model.uiState
                        .first { it.conversationOptions.value?.debug == false }
                        .conversationOptions
                        .value
                        ?.debug,
                )
                assertFalse(model.conversationSwitches.first { !it.debug }.debug)
                assertEquals(1, fixture.featureSwitchReads.get())

                // OkouApp updates Settings visibility before conversation visibility on direct
                // wide-screen transitions from an open conversation into Settings Overview.
                fixture.enabledFeatureSwitches = listOf("_debug")
                model.visible(SettingsDestination.Overview)
                model.showConversation(false)
                assertEquals(
                    true,
                    model.uiState
                        .first { it.conversationOptions.value?.debug == true }
                        .conversationOptions
                        .value
                        ?.debug,
                )
                assertTrue(model.conversationSwitches.first { it.debug }.debug)
                assertEquals(2, fixture.featureSwitchReads.get())

                model.visible(SettingsDestination.DeveloperOptions)
                runCurrent()
                model.visible(SettingsDestination.Overview)
                runCurrent()
                assertEquals(2, fixture.featureSwitchReads.get())
            }
        } finally {
            closeOwners(store)
        }
    }

    @Test
    fun directConversationToModelAccountsCancelsInFlightDebugReadWithoutLatchingSettings() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val store = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    val fixture = SettingsApiFixture(api)
                    fixture.enabledFeatureSwitches = listOf("_debug")
                    val readStarted = CompletableDeferred<Unit>()
                    val releaseRead = CompletableDeferred<Unit>()
                    val readCancelled = CompletableDeferred<Unit>()
                    val blockedService =
                        object : WorkspaceSession by api.service {
                            override suspend fun featureSwitches(): EnabledFeatureSwitches {
                                if (!readStarted.isCompleted) {
                                    readStarted.complete(Unit)
                                    try {
                                        releaseRead.await()
                                    } catch (cancelled: CancellationException) {
                                        readCancelled.complete(Unit)
                                        throw cancelled
                                    }
                                }
                                return api.service.featureSwitches()
                            }
                        }
                    val model = settings(store, api, service = blockedService)

                    model.showConversation(true)
                    readStarted.await()

                    model.visible(SettingsDestination.ModelAccounts)
                    model.showConversation(false)
                    readCancelled.await()
                    runCurrent()
                    assertNull(model.uiState.value.conversationOptions.value?.debug)
                    assertFalse(model.conversationSwitches.value.debug)
                    assertEquals(0, fixture.featureSwitchReads.get())

                    // Navigating from ModelAccounts to Overview still refreshes once for Settings.
                    releaseRead.complete(Unit)
                    model.visible(SettingsDestination.Overview)
                    assertEquals(
                        true,
                        model.uiState
                            .first { it.conversationOptions.value?.debug == true }
                            .conversationOptions
                            .value
                            ?.debug,
                    )
                    assertTrue(model.conversationSwitches.first { it.debug }.debug)
                    assertEquals(1, fixture.featureSwitchReads.get())
                }
            } finally {
                closeOwners(store)
            }
        }

    @Test
    fun disablingUsageSubscriptionTokensSwitchEvictsModelUsageSnapshots() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = SettingsApiFixture(api)
                fixture.enabledFeatureSwitches = listOf("usageSubscriptionTokens")
                val model = settings(store, api)

                model.visible(SettingsDestination.ModelUsage)
                model.uiState.first {
                    it.conversationOptions.value?.usageSubscriptionTokens == true
                }
                model.modelUsage.show("UTC")
                model.modelUsage.state.first { it.data.value != null }

                // Resume with the page still composed while the switch refreshes.
                model.modelUsage.setForeground(false)
                model.visible(null)
                fixture.enabledFeatureSwitches = emptyList()
                model.visible(SettingsDestination.ModelUsage)
                model.uiState.first {
                    it.conversationOptions.value?.usageSubscriptionTokens == false
                }
                assertNull(model.modelUsage.state.value.data.value)
                model.modelUsage.hide()

                model.visible(null)
                fixture.enabledFeatureSwitches = listOf("usageSubscriptionTokens")
                model.visible(SettingsDestination.Overview)
                model.uiState.first {
                    it.conversationOptions.value?.usageSubscriptionTokens == true
                }
                model.modelUsage.show("UTC", foreground = false)
                assertNull(model.modelUsage.state.value.data.value)
            }
        } finally {
            closeOwners(store)
        }
    }

    private suspend fun closeOwners(vararg stores: ViewModelStore) {
        try {
            withContext(NonCancellable) {
                stores.forEach { it.clear() }
                presentationJobs.joinAll()
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun TestScope.settings(
        store: ViewModelStore,
        api: ChatListApiFixture,
        identity: WorkspaceIdentity = api.identity,
        cache: WorkspaceSettingsCache? = null,
        service: WorkspaceSession = api.service,
    ): WorkspaceSettingsModel =
        ViewModelProvider(
                store,
                viewModelFactory {
                    initializer {
                        val file = temporary.newFolder().resolve("default-model.preferences_pb")
                        val defaultModelStore =
                            DefaultModelStore(
                                PreferenceDataStoreFactory.create(scope = backgroundScope) { file },
                                backgroundScope,
                            )
                        WorkspaceSettingsModel(
                            service,
                            identity,
                            defaultModelStore,
                            initialWorkspaceAdmin = false,
                            readWorkspaceAdmin = { false },
                            authorized = { true },
                            onSessionFailure = { throw it },
                            cache = cache,
                            monotonicMillis = { 0L },
                        )
                    }
                },
            )[WorkspaceSettingsModel::class.java]
            .also {
                presentationJobs += checkNotNull(it.viewModelScope.coroutineContext[Job])
            }
}
