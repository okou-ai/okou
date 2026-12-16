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
    fun startupAndUnrelatedSettingsSubpagesDoNotReadFeatureSwitches() = runSettingsTest { env ->
        val model = env.settings(cache = env.cache())
        runCurrent()
        assertEquals(0, env.fixture.featureSwitchReads.get())
        assertNull(model.uiState.value.conversationOptions.value?.debug)

        model.visible(SettingsDestination.ModelAccounts)
        runCurrent()
        model.visible(SettingsDestination.CreditBalance)
        runCurrent()
        assertEquals(0, env.fixture.featureSwitchReads.get())
        assertNull(model.uiState.value.conversationOptions.value?.debug)
    }

    @Test
    fun overviewRefreshesOncePerVisitRestoresCacheOnReopenAndUpdatesWhenDisabled() =
        runSettingsTest { env ->
            val cache = env.cache()
            val first = env.settings(cache = cache)
            first.visible(SettingsDestination.Overview)
            first.awaitDebug(true)
            assertEquals(1, env.fixture.featureSwitchReads.get())

            first.visible(SettingsDestination.DeveloperOptions)
            runCurrent()
            first.visible(SettingsDestination.Overview)
            runCurrent()
            first.visible(SettingsDestination.Account)
            runCurrent()
            first.visible(SettingsDestination.Overview)
            runCurrent()
            assertEquals(1, env.fixture.featureSwitchReads.get())

            first.visible(null)
            runCurrent()

            val releaseReopenRead = CompletableDeferred<Unit>()
            env.fixture.enabledFeatureSwitches = emptyList()
            val blockedService =
                env.api.withFeatureSwitches {
                    releaseReopenRead.await()
                    env.api.service.featureSwitches()
                }
            val reopened = env.settings(cache = cache, service = blockedService)
            reopened.visible(SettingsDestination.Overview)
            val restored = reopened.awaitDebug(true)
            assertEquals(ConversationSwitches(debug = true), restored.conversationOptions.value)
            assertFalse(restored.conversationOptions.initialFailure)

            releaseReopenRead.complete(Unit)
            val refreshed = reopened.awaitDebug(false)
            assertEquals(ConversationSwitches(), refreshed.conversationOptions.value)
            assertEquals(2, env.fixture.featureSwitchReads.get())
        }

    @Test
    fun transientFailureRetainsCachedEnabledStateAnd403ClearsCache() = runSettingsTest { env ->
        val cache = env.cache()
        var failureStatus: Int? = null
        var attempts = 0
        val service =
            env.api.withFeatureSwitches {
                attempts += 1
                failureStatus?.let { throw ApiFailure.Http(it, null, null, null) }
                env.api.service.featureSwitches()
            }

        val first = env.settings(cache = cache, service = service)
        first.visible(SettingsDestination.Overview)
        first.awaitDebug(true)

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
            env.api.withFeatureSwitches {
                readStarted.complete(Unit)
                releaseRead.await()
                EnabledFeatureSwitches(emptyList())
            }
        val reopened = env.settings(cache = cache, service = blockedService)
        reopened.visible(SettingsDestination.Overview)
        readStarted.await()
        assertNull(reopened.uiState.value.conversationOptions.value?.debug)
        releaseRead.complete(Unit)
        reopened.awaitDebug(false)
    }

    @Test
    fun debugOptionsCacheIsIsolatedAcrossWorkspaces() = runSettingsTest { env ->
        val cache = env.cache()
        val first = env.settings(cache = cache)
        first.visible(SettingsDestination.Overview)
        first.awaitDebug(true)
        first.visible(null)

        val otherReadStarted = CompletableDeferred<Unit>()
        val releaseOtherRead = CompletableDeferred<Unit>()
        val otherService =
            env.api.withFeatureSwitches {
                otherReadStarted.complete(Unit)
                releaseOtherRead.await()
                EnabledFeatureSwitches(emptyList())
            }
        val otherWorkspace = env.api.identity.copy(workspaceId = "org-other")
        val second =
            env.settings(identity = otherWorkspace, cache = cache, service = otherService)
        second.visible(SettingsDestination.Overview)
        otherReadStarted.await()
        assertNull(second.uiState.value.conversationOptions.value?.debug)

        releaseOtherRead.complete(Unit)
        second.awaitDebug(false)
    }

    @Test
    fun conversationRestoresCachedDebugStateRefreshesOnceAndResetsOnLeave() =
        runSettingsTest { env ->
            val cache = env.cache()
            val first = env.settings(cache = cache)
            first.showConversation(true)
            first.awaitDebug(true)
            assertEquals(1, env.fixture.featureSwitchReads.get())

            // Direct ModelAccounts entry while transitioning from a conversation adds no read.
            first.visible(SettingsDestination.ModelAccounts)
            first.showConversation(false)
            runCurrent()
            assertEquals(1, env.fixture.featureSwitchReads.get())

            // Leaving both Settings and conversation resets the per-visit refresh latch.
            first.visible(null)
            runCurrent()

            val releaseReopenRead = CompletableDeferred<Unit>()
            env.fixture.enabledFeatureSwitches = emptyList()
            val blockedService =
                env.api.withFeatureSwitches {
                    releaseReopenRead.await()
                    env.api.service.featureSwitches()
                }
            val reopened = env.settings(cache = cache, service = blockedService)
            reopened.showConversation(true)
            val restored = reopened.awaitDebug(true)
            assertFalse(restored.conversationOptions.initialFailure)

            releaseReopenRead.complete(Unit)
            reopened.awaitDebug(false)
            assertEquals(2, env.fixture.featureSwitchReads.get())
        }

    @Test
    fun directConversationToSettingsOverviewTransitionRefreshesDebugState() =
        runSettingsTest(enabledSwitches = emptyList()) { env ->
            val model = env.settings()

            model.showConversation(true)
            model.awaitDebug(false)
            assertFalse(model.conversationSwitches.first { !it.debug }.debug)
            assertEquals(1, env.fixture.featureSwitchReads.get())

            // OkouApp updates Settings visibility before conversation visibility on direct
            // wide-screen transitions from an open conversation into Settings Overview.
            env.fixture.enabledFeatureSwitches = listOf("_debug")
            model.visible(SettingsDestination.Overview)
            model.showConversation(false)
            model.awaitDebug(true)
            assertTrue(model.conversationSwitches.first { it.debug }.debug)
            assertEquals(2, env.fixture.featureSwitchReads.get())

            model.visible(SettingsDestination.DeveloperOptions)
            runCurrent()
            model.visible(SettingsDestination.Overview)
            runCurrent()
            assertEquals(2, env.fixture.featureSwitchReads.get())
        }

    @Test
    fun directConversationToModelAccountsCancelsInFlightDebugReadWithoutLatchingSettings() =
        runSettingsTest { env ->
            val readStarted = CompletableDeferred<Unit>()
            val releaseRead = CompletableDeferred<Unit>()
            val readCancelled = CompletableDeferred<Unit>()
            val blockedService =
                env.api.withFeatureSwitches {
                    if (!readStarted.isCompleted) {
                        readStarted.complete(Unit)
                        try {
                            releaseRead.await()
                        } catch (cancelled: CancellationException) {
                            readCancelled.complete(Unit)
                            throw cancelled
                        }
                    }
                    env.api.service.featureSwitches()
                }
            val model = env.settings(service = blockedService)

            model.showConversation(true)
            readStarted.await()

            model.visible(SettingsDestination.ModelAccounts)
            model.showConversation(false)
            readCancelled.await()
            runCurrent()
            assertNull(model.uiState.value.conversationOptions.value?.debug)
            assertFalse(model.conversationSwitches.value.debug)
            assertEquals(0, env.fixture.featureSwitchReads.get())

            // Navigating from ModelAccounts to Overview still refreshes once for Settings.
            releaseRead.complete(Unit)
            model.visible(SettingsDestination.Overview)
            model.awaitDebug(true)
            assertTrue(model.conversationSwitches.first { it.debug }.debug)
            assertEquals(1, env.fixture.featureSwitchReads.get())
        }

    @Test
    fun disablingUsageSubscriptionTokensSwitchEvictsModelUsageSnapshots() =
        runSettingsTest(enabledSwitches = listOf("usageSubscriptionTokens")) { env ->
            val model = env.settings()

            model.visible(SettingsDestination.ModelUsage)
            model.uiState.first { it.conversationOptions.value?.usageSubscriptionTokens == true }
            model.modelUsage.show("UTC")
            model.modelUsage.state.first { it.data.value != null }

            // Resume with the page still composed while the switch refreshes.
            model.modelUsage.setForeground(false)
            model.visible(null)
            env.fixture.enabledFeatureSwitches = emptyList()
            model.visible(SettingsDestination.ModelUsage)
            model.uiState.first { it.conversationOptions.value?.usageSubscriptionTokens == false }
            assertNull(model.modelUsage.state.value.data.value)
            model.modelUsage.hide()

            model.visible(null)
            env.fixture.enabledFeatureSwitches = listOf("usageSubscriptionTokens")
            model.visible(SettingsDestination.Overview)
            model.uiState.first { it.conversationOptions.value?.usageSubscriptionTokens == true }
            model.modelUsage.show("UTC", foreground = false)
            assertNull(model.modelUsage.state.value.data.value)
        }

    private fun runSettingsTest(
        enabledSwitches: List<String> = listOf("_debug"),
        block: suspend TestScope.(SettingsEnv) -> Unit,
    ) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val stores = mutableListOf<ViewModelStore>()
        try {
            ChatListApiFixture().use { api ->
                val fixture = SettingsApiFixture(api)
                fixture.enabledFeatureSwitches = enabledSwitches
                block(SettingsEnv(this, api, fixture, stores))
            }
        } finally {
            closeOwners(stores)
        }
    }

    private suspend fun WorkspaceSettingsModel.awaitDebug(expected: Boolean) =
        uiState
            .first { it.conversationOptions.value?.debug == expected }
            .also { assertEquals(expected, it.conversationOptions.value?.debug) }

    private fun ChatListApiFixture.withFeatureSwitches(
        read: suspend () -> EnabledFeatureSwitches,
    ): WorkspaceSession =
        object : WorkspaceSession by service {
            override suspend fun featureSwitches(): EnabledFeatureSwitches = read()
        }

    private suspend fun closeOwners(stores: List<ViewModelStore>) {
        try {
            withContext(NonCancellable) {
                stores.forEach { it.clear() }
                presentationJobs.joinAll()
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    private inner class SettingsEnv(
        private val scope: TestScope,
        val api: ChatListApiFixture,
        val fixture: SettingsApiFixture,
        private val stores: MutableList<ViewModelStore>,
    ) {
        fun cache(): WorkspaceSettingsCache =
            WorkspaceSettingsCache.create(scope.backgroundScope) {
                temporary.newFolder().resolve("settings.preferences_pb")
            }

        fun settings(
            identity: WorkspaceIdentity = api.identity,
            cache: WorkspaceSettingsCache? = null,
            service: WorkspaceSession = api.service,
        ): WorkspaceSettingsModel {
            val store = ViewModelStore().also { stores += it }
            return ViewModelProvider(
                    store,
                    viewModelFactory {
                        initializer {
                            val file = temporary.newFolder().resolve("default-model.preferences_pb")
                            val defaultModelStore =
                                DefaultModelStore(
                                    PreferenceDataStoreFactory.create(
                                        scope = scope.backgroundScope,
                                    ) {
                                        file
                                    },
                                    scope.backgroundScope,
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
    }
}
