package ai.okou.android.settings

import ai.okou.android.ChatListApiFixture
import ai.okou.android.SettingsApiFixture
import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.parseBuildCommitSha
import ai.okou.android.state.SettingsDestination
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class DeveloperOptionsSettingsModelTest : WorkspaceSettingsModelTestFixture() {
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
    fun startupAndUnrelatedSettingsSubpagesDoNotReadFeatureSwitches() =
        withDeveloperSettings { api, fixture ->
            val model = developerSettings(api, cache = settingsCache())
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

    @Test
    fun overviewRefreshesOncePerVisitRestoresCacheOnReopenAndUpdatesWhenDisabled() =
        withDeveloperSettings { api, fixture ->
            val cache = settingsCache()
            val first = developerSettings(api, cache = cache)
            first.visible(SettingsDestination.Overview)
            first.awaitDebug(true)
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

            fixture.enabledFeatureSwitches = emptyList()
            withBlockedFeatureSwitches(api) { blockedService, _, releaseReopenRead ->
                val reopened = developerSettings(api, cache = cache, service = blockedService)
                reopened.visible(SettingsDestination.Overview)
                val restored = reopened.awaitDebug(true)
                assertEquals(ConversationSwitches(debug = true), restored.conversationOptions.value)
                assertFalse(restored.conversationOptions.initialFailure)

                releaseReopenRead.complete(Unit)
                val refreshed = reopened.awaitDebug(false)
                assertEquals(ConversationSwitches(), refreshed.conversationOptions.value)
                assertEquals(2, fixture.featureSwitchReads.get())
            }
        }

    @Test
    fun transientFailureRetainsCachedEnabledStateAnd403ClearsCache() =
        withDeveloperSettings { api, _ ->
            val cache = settingsCache()
            var failureStatus: Int? = null
            var attempts = 0
            val service = api.withFeatureSwitches {
                attempts += 1
                failureStatus?.let { throw ApiFailure.Http(it, null, null, null) }
                api.service.featureSwitches()
            }

            val first = developerSettings(api, cache = cache, service = service)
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

            withBlockedFeatureSwitches(api, { EnabledFeatureSwitches(emptyList()) }) {
                blockedService,
                readStarted,
                releaseRead ->
                val reopened = developerSettings(api, cache = cache, service = blockedService)
                reopened.visible(SettingsDestination.Overview)
                readStarted.await()
                assertNull(reopened.uiState.value.conversationOptions.value?.debug)
                releaseRead.complete(Unit)
                reopened.awaitDebug(false)
            }
        }

    @Test
    fun debugOptionsCacheIsIsolatedAcrossWorkspaces() = withDeveloperSettings { api, _ ->
        val cache = settingsCache()
        val first = developerSettings(api, cache = cache)
        first.visible(SettingsDestination.Overview)
        first.awaitDebug(true)
        first.visible(null)

        withBlockedFeatureSwitches(api, { EnabledFeatureSwitches(emptyList()) }) {
            otherService,
            otherReadStarted,
            releaseOtherRead ->
            val otherWorkspace = api.identity.copy(workspaceId = "org-other")
            val second =
                developerSettings(
                    api,
                    identity = otherWorkspace,
                    cache = cache,
                    service = otherService,
                )
            second.visible(SettingsDestination.Overview)
            otherReadStarted.await()
            assertNull(second.uiState.value.conversationOptions.value?.debug)

            releaseOtherRead.complete(Unit)
            second.awaitDebug(false)
        }
    }

    @Test
    fun conversationRestoresCachedDebugStateRefreshesOnceAndResetsOnLeave() =
        withDeveloperSettings { api, fixture ->
            val cache = settingsCache()
            val first = developerSettings(api, cache = cache)
            first.showConversation(true)
            first.awaitDebug(true)
            assertEquals(1, fixture.featureSwitchReads.get())

            // Direct ModelAccounts entry while transitioning from a conversation adds no read.
            first.visible(SettingsDestination.ModelAccounts)
            first.showConversation(false)
            runCurrent()
            assertEquals(1, fixture.featureSwitchReads.get())

            // Leaving both Settings and conversation resets the per-visit refresh latch.
            first.visible(null)
            runCurrent()

            fixture.enabledFeatureSwitches = emptyList()
            withBlockedFeatureSwitches(api) { blockedService, _, releaseReopenRead ->
                val reopened = developerSettings(api, cache = cache, service = blockedService)
                reopened.showConversation(true)
                val restored = reopened.awaitDebug(true)
                assertFalse(restored.conversationOptions.initialFailure)

                releaseReopenRead.complete(Unit)
                reopened.awaitDebug(false)
                assertEquals(2, fixture.featureSwitchReads.get())
            }
        }

    @Test
    fun directConversationToSettingsOverviewTransitionRefreshesDebugState() =
        withDeveloperSettings(enabledSwitches = emptyList()) { api, fixture ->
            val model = developerSettings(api)

            model.showConversation(true)
            model.awaitDebug(false)
            assertFalse(model.conversationSwitches.first { !it.debug }.debug)
            assertEquals(1, fixture.featureSwitchReads.get())

            // OkouApp updates Settings visibility before conversation visibility on direct
            // wide-screen transitions from an open conversation into Settings Overview.
            fixture.enabledFeatureSwitches = listOf("_debug")
            model.visible(SettingsDestination.Overview)
            model.showConversation(false)
            model.awaitDebug(true)
            assertTrue(model.conversationSwitches.first { it.debug }.debug)
            assertEquals(2, fixture.featureSwitchReads.get())

            model.visible(SettingsDestination.DeveloperOptions)
            runCurrent()
            model.visible(SettingsDestination.Overview)
            runCurrent()
            assertEquals(2, fixture.featureSwitchReads.get())
        }

    @Test
    fun directConversationToModelAccountsCancelsInFlightDebugReadWithoutLatchingSettings() =
        withDeveloperSettings { api, fixture ->
            val readStarted = CompletableDeferred<Unit>()
            val releaseRead = CompletableDeferred<Unit>()
            val readCancelled = CompletableDeferred<Unit>()
            try {
                val blockedService = api.withFeatureSwitches {
                    if (!readStarted.isCompleted) {
                        readStarted.complete(Unit)
                        try {
                            releaseRead.await()
                        } catch (cancelled: CancellationException) {
                            readCancelled.complete(Unit)
                            throw cancelled
                        }
                    }
                    api.service.featureSwitches()
                }
                val model = developerSettings(api, service = blockedService)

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
                model.awaitDebug(true)
                assertTrue(model.conversationSwitches.first { it.debug }.debug)
                assertEquals(1, fixture.featureSwitchReads.get())
            } finally {
                releaseRead.complete(Unit)
            }
        }

    @Test
    fun disablingUsageSubscriptionTokensSwitchEvictsModelUsageSnapshots() =
        withDeveloperSettings(enabledSwitches = listOf("usageSubscriptionTokens")) { api, fixture ->
            val model = developerSettings(api)

            model.visible(SettingsDestination.ModelUsage)
            model.uiState.first { it.conversationOptions.value?.usageSubscriptionTokens == true }
            model.modelUsage.show("UTC")
            model.modelUsage.state.first { it.data.value != null }

            // Resume with the page still composed while the switch refreshes.
            model.modelUsage.setForeground(false)
            model.visible(null)
            fixture.enabledFeatureSwitches = emptyList()
            model.visible(SettingsDestination.ModelUsage)
            model.uiState.first { it.conversationOptions.value?.usageSubscriptionTokens == false }
            assertNull(model.modelUsage.state.value.data.value)
            model.modelUsage.hide()

            model.visible(null)
            fixture.enabledFeatureSwitches = listOf("usageSubscriptionTokens")
            model.visible(SettingsDestination.Overview)
            model.uiState.first { it.conversationOptions.value?.usageSubscriptionTokens == true }
            model.modelUsage.show("UTC", foreground = false)
            assertNull(model.modelUsage.state.value.data.value)
        }

    private fun withDeveloperSettings(
        enabledSwitches: List<String> = listOf("_debug"),
        block: suspend TestScope.(ChatListApiFixture, SettingsApiFixture) -> Unit,
    ) = withSettingsSession { api ->
        val fixture = SettingsApiFixture(api).apply { enabledFeatureSwitches = enabledSwitches }
        block(api, fixture)
    }

    private fun TestScope.developerSettings(
        api: ChatListApiFixture,
        identity: WorkspaceIdentity = api.identity,
        cache: WorkspaceSettingsCache? = null,
        service: WorkspaceSession = api.service,
    ): WorkspaceSettingsModel =
        settings(
            api,
            cache = cache,
            service = service,
            identity = identity,
            monotonicMillis = { 0L },
        )

    private suspend fun withBlockedFeatureSwitches(
        api: ChatListApiFixture,
        result: suspend () -> EnabledFeatureSwitches = { api.service.featureSwitches() },
        block:
            suspend (
                WorkspaceSession,
                CompletableDeferred<Unit>,
                CompletableDeferred<Unit>,
            ) -> Unit,
    ) {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val service = api.withFeatureSwitches {
            started.complete(Unit)
            release.await()
            result()
        }
        try {
            block(service, started, release)
        } finally {
            release.complete(Unit)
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
}
