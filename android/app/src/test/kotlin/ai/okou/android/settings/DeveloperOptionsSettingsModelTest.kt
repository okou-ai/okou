package ai.okou.android.settings

import ai.okou.android.ChatListApiFixture
import ai.okou.android.SettingsApiFixture
import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.parseBuildCommitSha
import ai.okou.android.state.SettingsDestination
import java.net.SocketTimeoutException
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class DeveloperOptionsSettingsModelTest : WorkspaceSettingsModelTestFixture() {
    @Test
    fun packagedCommitShaBuildsGithubUrlAndRejectsMalformedValues() {
        val sha = "0123456789abcdef0123456789abcdef01234567"
        val packaged = parseBuildCommitSha("$sha\n")
        assertEquals(sha, packaged)
        assertEquals(
            "https://github.com/okou-ai/okou/commit/$sha",
            githubCommitUrl(packaged).toString(),
        )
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
                failureStatus?.let { throw http(it) }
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
            val readStarted = gate()
            val releaseRead = gate()
            val readCancelled = gate()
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

    @Test
    fun freshReentryIsSilentAndExpiredReentryDiffersFromForegroundRefresh() = runTest {
        withRelease { release ->
            val clock = TestTimeSource()
            val entered = gate()
            var reads = 0
            withFeatureSwitches(
                clock = clock,
                serviceFactory = { api ->
                    object : WorkspaceSession by api.service {
                        override suspend fun labFeatureSwitches(): LabFeatureSwitchCatalog {
                            if (++reads == 3) {
                                entered.complete(Unit)
                                release.await()
                            }
                            return api.service.labFeatureSwitches()
                        }
                    }
                },
            ) { _, fixture, model ->
                model.hide()
                fixture.labReadStatus = 400
                model.show()
                runCurrent()
                assertNotNull(model.state.value.catalog.value)
                assertFalse(model.state.value.catalog.refreshing)
                model.state.first { it.catalog.unavailable }
                clock += 11.minutes
                assertNotNull(model.state.value.catalog.value)
                model.setForeground(false)
                model.setForeground(true)
                entered.await()
                assertTrue(model.state.value.catalog.refreshing)
                assertNotNull(model.state.value.catalog.value)
                release.complete(Unit)
                model.state.first { it.catalog.unavailable }
                assertNotNull(model.state.value.catalog.value)
                model.hide()
                model.show()
                assertNull(model.state.value.catalog.value)
                model.state.first { it.catalog.initialFailure }
                model.hide()
            }
        }
    }

    @Test
    fun lazyCatalogAndSingleKeyPatchPreserveOtherServerValues() = runTest {
        val effective = mutableListOf<Map<String, Boolean>>()
        withFeatureSwitches(
            enabled = listOf("_debug", "remoteDevices"),
            onFailure = { throw it },
            effective = effective,
            loadInitial = false,
        ) { api, fixture, model ->
            runCurrent()
            assertEquals(0, fixture.labReads.get())
            model.show()
            model.state.first { it.catalog.value != null }
            model.toggle("futureFeature", true)
            val confirmed =
                model.state.first { it.pending == null && it.hasSwitch("futureFeature", true) }
            assertTrue(confirmed.switchEnabled("_debug"))
            assertTrue(
                api.service
                    .featureSwitches()
                    .enabled
                    .containsAll(listOf("futureFeature", "_debug", "remoteDevices")),
            )
            assertEquals(listOf(mapOf("futureFeature" to true)), fixture.featureWrites.toList())
            assertTrue(effective.last()["_debug"] == true)
        }
    }

    @Test
    fun overlappingMutationsAreRejectedAndSubmittedWriteSurvivesPageClosure() = runTest {
        withRelease { release ->
            val entered = gate()
            withFeatureSwitches(
                onFailure = { throw it },
                serviceFactory = { api ->
                    object : WorkspaceSession by api.service {
                        override suspend fun updateFeatureSwitches(
                            switches: Map<String, Boolean>,
                        ): EffectiveFeatureSwitches {
                            entered.complete(Unit)
                            release.await()
                            return api.service.updateFeatureSwitches(switches)
                        }
                    }
                },
            ) { api, fixture, model ->
                model.toggle("futureFeature", true)
                entered.await()
                model.toggle("remoteDevices", true)
                model.resetAll()
                model.hide()
                release.complete(Unit)
                model.state.first { it.pending == null }
                assertEquals(listOf(mapOf("futureFeature" to true)), fixture.featureWrites.toList())
                assertEquals(0, fixture.featureResets.get())
                assertTrue("futureFeature" in api.service.featureSwitches().enabled)
            }
        }
    }

    @Test
    fun confirmedWriteSurvivesFailedMetadataRefresh() = runTest {
        val notices = mutableListOf<SettingsNotice>()
        withFeatureSwitches(notices = notices) { _, fixture, model ->
            fixture.labReadStatus = 400
            model.toggle("futureFeature", true)
            val failedRefresh = model.state.first { it.catalog.unavailable }
            assertNull(failedRefresh.pending)
            assertTrue(failedRefresh.switchEnabled("futureFeature"))
            val failure = checkNotNull(failedRefresh.catalog.refreshFailure)
            assertTrue(notices.isEmpty())

            model.dismissRefreshFailure(failure)
            assertNull(model.state.value.catalog.refreshFailure)
        }
    }

    @Test
    fun overlappingRefreshCoalescesAndRefreshFailureClearsOnHideOrSuccess() = runTest {
        withRelease { release ->
            var reads = 0
            withFeatureSwitches(
                loadInitial = false,
                serviceFactory = { api ->
                    object : WorkspaceSession by api.service {
                        override suspend fun labFeatureSwitches(): LabFeatureSwitchCatalog {
                            if (++reads == 1) release.await()
                            return api.service.labFeatureSwitches()
                        }
                    }
                },
            ) { _, fixture, model ->
                // Cancelling a cold read clears initialReadStartedAt synchronously.
                model.show()
                model.state.first { it.catalog.initialReadStartedAt != null }
                model.hide()
                assertNull(model.state.value.catalog.initialReadStartedAt)

                // Re-enter after cancelling the cold read and confirm initial catalog loads.
                release.complete(Unit)
                model.show()
                model.state.first { it.catalog.value != null }
                assertEquals(1, fixture.labReads.get())
            }
        }

        withRelease { release ->
            val entered = CompletableDeferred<Unit>()
            var gate: CompletableDeferred<Unit>? = null
            withFeatureSwitches(
                serviceFactory = { api ->
                    object : WorkspaceSession by api.service {
                        override suspend fun labFeatureSwitches(): LabFeatureSwitchCatalog {
                            val activeGate = gate
                            if (activeGate != null) {
                                gate = null
                                val snapshot = api.service.labFeatureSwitches()
                                entered.complete(Unit)
                                activeGate.await()
                                return snapshot
                            }
                            return api.service.labFeatureSwitches()
                        }
                    }
                },
            ) { _, fixture, model ->
                val readsBefore = fixture.labReads.get()
                gate = release
                model.refresh()
                entered.await()
                model.refresh()
                model.refresh()
                fixture.enabledFeatureSwitches = listOf("futureFeature")
                release.complete(Unit)
                model.state.first { it.hasSwitch("futureFeature", true) }
                assertEquals(readsBefore + 2, fixture.labReads.get())

                // Refresh failure clears on hide and on subsequent confirmed HTTP 200 recovery.
                fixture.labReadStatus = 400
                model.refresh()
                model.state.first { it.catalog.refreshFailure != null }
                model.hide()
                assertNull(model.state.value.catalog.refreshFailure)

                model.show()
                model.state.first { it.catalog.refreshFailure != null }
                fixture.labReadStatus = 200
                fixture.enabledFeatureSwitches = emptyList()
                model.refresh()
                val recovered =
                    model.state.first {
                        !it.catalog.unavailable &&
                            it.catalog.refreshFailure == null &&
                            it.hasSwitch("futureFeature", false)
                    }
                assertNotNull(recovered.catalog.value)
            }
        }
    }

    @Test
    fun unknownToggleSettlesImmediatelyAndNormalEntryRefreshCanShowTheCommittedValue() = runTest {
        val notices = mutableListOf<SettingsNotice>()
        withFeatureSwitches(notices = notices) { _, fixture, model ->
            fixture.featureWriteStatus = 500
            fixture.applyFeatureSwitchBeforeError = true
            fixture.labReadStatus = 400
            model.toggle("futureFeature", true)
            val failed = model.state.first { it.pending == null && notices.isNotEmpty() }
            assertFalse(failed.switchEnabled("futureFeature"))
            assertEquals(1, fixture.labReads.get())
            assertEquals(listOf(SettingsNotice.FeatureSwitchSaveFailed), notices)

            fixture.labReadStatus = 200
            model.hide()
            model.show()
            model.state.first { it.hasSwitch("futureFeature", true) }
            assertEquals(1, fixture.featureWrites.size)
        }
    }

    @Test
    fun lostResetReceiptSettlesAgainstTheConfirmedCatalogUntilForegroundRefresh() = runTest {
        val notices = mutableListOf<SettingsNotice>()
        withFeatureSwitches(
            enabled = listOf("_debug", "futureFeature"),
            notices = notices,
            serviceFactory = { api ->
                object : WorkspaceSession by api.service {
                    override suspend fun resetFeatureSwitches(): Nothing {
                        api.service.resetFeatureSwitches()
                        throw ApiFailure.Network(SocketTimeoutException("response lost"))
                    }
                }
            },
        ) { _, fixture, model ->
            fixture.labReadStatus = 400
            model.resetAll()
            val failed = model.state.first { it.pending == null && notices.isNotEmpty() }
            assertTrue(failed.switchEnabled("futureFeature"))
            assertEquals(listOf(SettingsNotice.FeatureSwitchSaveFailed), notices)
            assertEquals(1, fixture.labReads.get())

            fixture.labReadStatus = 200
            model.setForeground(false)
            model.setForeground(true)
            model.state.first { it.hasSwitch("futureFeature", false) }
            assertEquals(1, fixture.featureResets.get())
        }
    }

    @Test
    fun rejectedWriteRestoresConfirmedStateAndResetUsesServerDefaults() = runTest {
        val notices = mutableListOf<SettingsNotice>()
        val effective = mutableListOf<Map<String, Boolean>>()
        withFeatureSwitches(
            enabled = listOf("_debug", "futureFeature"),
            notices = notices,
            effective = effective,
        ) { api, fixture, model ->
            fixture.featureWriteStatus = 400
            model.toggle("futureFeature", false)
            model.state.first {
                it.pending == null && SettingsNotice.FeatureSwitchSaveFailed in notices
            }
            assertTrue(model.state.value.switchEnabled("futureFeature"))
            fixture.featureWriteStatus = 200
            model.resetAll()
            val reset = model.state.first { it.pending == null && it.hasSwitch("_debug", false) }
            assertFalse(reset.switchEnabled("futureFeature"))
            assertEquals(listOf("remoteDevices"), api.service.featureSwitches().enabled)
            assertEquals(false, effective.last()["_debug"])
        }
    }

    @Test
    fun retiredOwnerCannotPublishLateCatalog() = runTest {
        withRelease { release ->
            var authorized = true
            val entered = gate()
            val effective = mutableListOf<Map<String, Boolean>>()
            withFeatureSwitches(
                authorized = { authorized },
                effective = effective,
                loadInitial = false,
                serviceFactory = { api ->
                    object : WorkspaceSession by api.service {
                        override suspend fun labFeatureSwitches(): LabFeatureSwitchCatalog {
                            val response = api.service.labFeatureSwitches()
                            entered.complete(Unit)
                            release.await()
                            return response
                        }
                    }
                },
            ) { _, _, model ->
                model.show()
                entered.await()
                authorized = false
                release.complete(Unit)
                runCurrent()
                assertNull(model.state.value.catalog.value)
                assertTrue(effective.isEmpty())
            }
        }
    }

    @Test
    fun retiredOwnerCannotApplyAWriteThatTheServerCompleted() = runTest {
        withRelease { release ->
            var authorized = true
            val entered = gate()
            val effective = mutableListOf<Map<String, Boolean>>()
            withFeatureSwitches(
                authorized = { authorized },
                effective = effective,
                serviceFactory = { api ->
                    object : WorkspaceSession by api.service {
                        override suspend fun updateFeatureSwitches(
                            switches: Map<String, Boolean>,
                        ): EffectiveFeatureSwitches {
                            val response = api.service.updateFeatureSwitches(switches)
                            entered.complete(Unit)
                            release.await()
                            return response
                        }
                    }
                },
            ) { api, _, model ->
                model.toggle("futureFeature", true)
                entered.await()
                authorized = false
                release.complete(Unit)
                runCurrent()
                assertFalse(model.state.value.switchEnabled("futureFeature"))
                assertFalse(effective.last().getValue("futureFeature"))
                assertTrue("futureFeature" in api.service.featureSwitches().enabled)
            }
        }
    }

    @Test
    fun write403EvictsCatalogAndPreventsStaleReentryRetention() = runTest {
        withRelease { writeRelease ->
            withRelease { reentryRelease ->
                val writeEntered = CompletableDeferred<Unit>()
                var readGate: CompletableDeferred<Unit>? = null
                val notices = mutableListOf<SettingsNotice>()
                withFeatureSwitches(
                    enabled = listOf("_debug", "futureFeature"),
                    notices = notices,
                    serviceFactory = { api ->
                        object : WorkspaceSession by api.service {
                            override suspend fun labFeatureSwitches(): LabFeatureSwitchCatalog {
                                readGate?.await()
                                return api.service.labFeatureSwitches()
                            }

                            override suspend fun updateFeatureSwitches(
                                switches: Map<String, Boolean>,
                            ): EffectiveFeatureSwitches {
                                writeEntered.complete(Unit)
                                writeRelease.await()
                                return api.service.updateFeatureSwitches(switches)
                            }
                        }
                    },
                ) { _, fixture, model ->
                    fixture.featureWriteStatus = 403
                    model.toggle("futureFeature", false)
                    writeEntered.await()
                    // Queue a post-write refresh while the 403 write is in flight.
                    model.refresh()
                    writeRelease.complete(Unit)
                    val evicted =
                        model.state.first {
                            it.pending == null && SettingsNotice.FeatureSwitchSaveFailed in notices
                        }
                    runCurrent()
                    assertNull(evicted.catalog.value)
                    assertTrue(evicted.catalog.unavailable)
                    assertNull(model.state.value.catalog.initialReadStartedAt)
                    assertEquals(1, fixture.labReads.get())

                    // Re-entry must start a fresh cold read rather than retaining 403 unavailable.
                    readGate = reentryRelease
                    model.hide()
                    model.show()
                    assertFalse(model.state.value.catalog.initialFailure)
                    val reentering = model.state.first { it.catalog.initialReadStartedAt != null }
                    assertFalse(reentering.catalog.initialFailure)
                    reentryRelease.complete(Unit)
                    model.state.first { it.catalog.value != null }
                    assertEquals(2, fixture.labReads.get())
                }
            }
        }
    }

    private fun withDeveloperSettings(
        enabledSwitches: List<String> = listOf("_debug"),
        block: suspend TestScope.(ChatListApiFixture, SettingsApiFixture) -> Unit,
    ) = withSettingsApi(configure = { enabledFeatureSwitches = enabledSwitches }, block = block)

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
        val started = gate()
        val release = gate()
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

    private suspend fun withRelease(block: suspend (CompletableDeferred<Unit>) -> Unit) {
        val release = gate()
        try {
            block(release)
        } finally {
            release.complete(Unit)
        }
    }

    private suspend fun TestScope.withFeatureSwitches(
        enabled: List<String>? = null,
        authorized: () -> Boolean = { true },
        onFailure: (Throwable) -> Unit = {},
        notices: MutableList<SettingsNotice> = mutableListOf(),
        effective: MutableList<Map<String, Boolean>> = mutableListOf(),
        clock: TestTimeSource = TestTimeSource(),
        loadInitial: Boolean = true,
        serviceFactory: (ChatListApiFixture) -> WorkspaceSession = { it.service },
        block: suspend (ChatListApiFixture, SettingsApiFixture, FeatureSwitchSettings) -> Unit,
    ) {
        ChatListApiFixture().use { api ->
            val fixture = SettingsApiFixture(api)
            if (enabled != null) fixture.enabledFeatureSwitches = enabled
            val model =
                FeatureSwitchSettings(
                    backgroundScope,
                    serviceFactory(api),
                    authorized,
                    onFailure,
                    notices::add,
                    effective::add,
                    clock,
                )
            if (loadInitial) {
                model.show()
                model.state.first { it.catalog.value != null }
            }
            block(api, fixture, model)
        }
    }

    private fun FeatureSwitchState.switchEnabled(key: String): Boolean =
        catalog.value!!.items.first { it.key == key }.enabled

    private fun FeatureSwitchState.hasSwitch(key: String, enabled: Boolean): Boolean =
        catalog.value?.items?.any { it.key == key && it.enabled == enabled } == true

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
