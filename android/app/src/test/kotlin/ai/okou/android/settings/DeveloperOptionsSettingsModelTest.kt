package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.ChatListApiFixture as ChatApi
import ai.okou.android.api.*
import ai.okou.android.auth.*
import ai.okou.android.settings.SettingsNotice as Notice
import ai.okou.android.state.SettingsDestination
import java.net.SocketTimeoutException
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class DeveloperOptionsSettingsModelTest : WorkspaceSettingsModelTestFixture() {
    @Test
    fun packagedCommitShaBuildsGithubUrlAndRejectsMalformedValues() {
        val sha = "0123456789abcdef0123456789abcdef01234567"
        val packaged = parseBuildCommitSha("$sha\n")
        assertEquals(sha, packaged)
        val expectedText = "https://github.com/okou-ai/okou/commit/$sha"
        assertEquals(expectedText, githubCommitUrl(packaged).toString())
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

            runStep { model.visible(SettingsDestination.Account) }
            runStep { model.visible(SettingsDestination.CreditBalance) }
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

            runStep { first.visible(SettingsDestination.DeveloperOptions) }
            runStep { first.visible(SettingsDestination.Overview) }
            runStep { first.visible(SettingsDestination.Account) }
            runStep { first.visible(SettingsDestination.Overview) }
            assertEquals(1, fixture.featureSwitchReads.get())

            runStep { first.visible(null) }

            fixture.enabledFeatureSwitches = emptyList()
            withBlockedFeatureSwitches(api) { blockedService, read ->
                val reopened = developerSettings(api, cache = cache, service = blockedService)
                reopened.visible(SettingsDestination.Overview)
                val restored = reopened.awaitDebug(true)
                assertEquals(ConversationSwitches(debug = true), restored.conversationOptions.value)
                assertFalse(restored.conversationOptions.initialFailure)

                read.release.complete(Unit)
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
                failureStatus?.let { throw httpError(it) }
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
            runStep { first.visible(SettingsDestination.Overview) }
            assertEquals(attemptsAfterFailure, attempts)

            first.visible(null)
            failureStatus = 403
            first.visible(SettingsDestination.Overview)
            val denied = first.uiState.first { it.conversationOptions.initialFailure }
            assertNull(denied.conversationOptions.value?.debug)
            assertTrue(denied.conversationOptions.initialFailure)

            withBlockedFeatureSwitches(api, { EnabledFeatureSwitches(emptyList()) }) {
                blockedService,
                read ->
                val reopened = developerSettings(api, cache = cache, service = blockedService)
                reopened.visible(SettingsDestination.Overview)
                read.started.await()
                assertNull(reopened.uiState.value.conversationOptions.value?.debug)
                read.release.complete(Unit)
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
            read ->
            val otherWorkspace = api.identity.copy(workspaceId = "org-other")
            val second = developerSettings(api, otherWorkspace, cache, service = otherService)
            second.visible(SettingsDestination.Overview)
            read.started.await()
            assertNull(second.uiState.value.conversationOptions.value?.debug)

            read.release.complete(Unit)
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

            // Direct CreditBalance entry while transitioning from a conversation adds no read.
            first.visible(SettingsDestination.CreditBalance)
            runStep { first.showConversation(false) }
            assertEquals(1, fixture.featureSwitchReads.get())

            // Leaving both Settings and conversation resets the per-visit refresh latch.
            runStep { first.visible(null) }

            fixture.enabledFeatureSwitches = emptyList()
            withBlockedFeatureSwitches(api) { blockedService, read ->
                val reopened = developerSettings(api, cache = cache, service = blockedService)
                reopened.showConversation(true)
                assertFalse(reopened.awaitDebug(true).conversationOptions.initialFailure)

                read.release.complete(Unit)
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

            runStep { model.visible(SettingsDestination.DeveloperOptions) }
            runStep { model.visible(SettingsDestination.Overview) }
            assertEquals(2, fixture.featureSwitchReads.get())
        }

    @Test
    fun directConversationToCreditBalanceCancelsInFlightDebugReadWithoutLatchingSettings() =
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

                model.visible(SettingsDestination.CreditBalance)
                model.showConversation(false)
                runStep { readCancelled.await() }
                assertNull(model.uiState.value.conversationOptions.value?.debug)
                assertFalse(model.conversationSwitches.value.debug)
                assertEquals(0, fixture.featureSwitchReads.get())

                // Navigating from CreditBalance to Overview still refreshes once for Settings.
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
    fun directModelAccountsEntryRestoresCachedGoogleAiSwitchAndRefreshes() =
        withDeveloperSettings(enabledSwitches = listOf("_geminiAntigravity")) { api, fixture ->
            val cache = settingsCache()
            val first = developerSettings(api, cache = cache)
            first.visible(SettingsDestination.ModelAccounts)
            val enabled = first.uiState.first { it.conversationOptions.value?.googleAi == true }
            assertEquals(ConversationSwitches(googleAi = true), enabled.conversationOptions.value)
            assertTrue(first.conversationSwitches.first { it.googleAi }.googleAi)
            assertEquals(1, fixture.featureSwitchReads.get())
            runStep { first.visible(null) }

            fixture.enabledFeatureSwitches = emptyList()
            withBlockedFeatureSwitches(api) { blockedService, read ->
                val reopened = developerSettings(api, cache = cache, service = blockedService)
                reopened.visible(SettingsDestination.ModelAccounts)
                val restored =
                    reopened.uiState.first { it.conversationOptions.value?.googleAi == true }
                assertFalse(restored.conversationOptions.initialFailure)

                read.release.complete(Unit)
                val refreshed =
                    reopened.uiState.first { it.conversationOptions.value?.googleAi == false }
                assertEquals(ConversationSwitches(), refreshed.conversationOptions.value)
                assertEquals(2, fixture.featureSwitchReads.get())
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
    fun freshReentryIsSilentAndExpiredReentryDiffersFromForegroundRefresh() {
        val clock = TestTimeSource()
        var reads = 0
        withFeatureSwitches(
            clock = clock,
            onLab = { requestGate ->
                if (++reads == 3) requestGate.hold()
                service.labFeatureSwitches()
            },
        ) {
            model.hide()
            fixture.labReadStatus = 400
            runStep { model.show() }
            assertNotNull(model.state.value.catalog.value)
            assertFalse(model.state.value.catalog.refreshing)
            model.state.first { it.catalog.unavailable }
            clock += 11.minutes
            assertNotNull(model.state.value.catalog.value)
            model.setForeground(false)
            model.setForeground(true)
            requestGate.started.await()
            assertTrue(model.state.value.catalog.refreshing)
            assertNotNull(model.state.value.catalog.value)
            requestGate.release.complete(Unit)
            model.state.first { it.catalog.unavailable }
            assertNotNull(model.state.value.catalog.value)
            model.hide()
            model.show()
            assertNull(model.state.value.catalog.value)
            model.state.first { it.catalog.initialFailure }
            model.hide()
        }
    }

    @Test
    fun lazyCatalogAndSingleKeyPatchPreserveOtherServerValues() =
        withFeatureSwitches(
            enabled = listOf("_debug", "remoteDevices"),
            onFailure = { throw it },
            loadInitial = false,
        ) {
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

    @Test
    fun overlappingMutationsAreRejectedAndSubmittedWriteSurvivesPageClosure() {
        withFeatureSwitches(
            onFailure = { throw it },
            onUpdate = { switches, requestGate ->
                requestGate.hold()
                service.updateFeatureSwitches(switches)
            },
        ) {
            model.toggle("futureFeature", true)
            requestGate.started.await()
            model.toggle("remoteDevices", true)
            model.resetAll()
            model.hide()
            requestGate.release.complete(Unit)
            model.state.first { it.pending == null }
            assertEquals(listOf(mapOf("futureFeature" to true)), fixture.featureWrites.toList())
            assertEquals(0, fixture.featureResets.get())
            assertTrue("futureFeature" in api.service.featureSwitches().enabled)
        }
    }

    @Test
    fun confirmedWriteSurvivesFailedMetadataRefresh() = withFeatureSwitches {
        fixture.labReadStatus = 400
        model.toggle("futureFeature", true)
        val failedRefresh = model.state.first { it.catalog.unavailable }
        assertNull(failedRefresh.pending)
        assertTrue(failedRefresh.switchEnabled("futureFeature"))
        val failure = checkNotNull(failedRefresh.catalog.refreshFailure)
        assertTrue(notices.isEmpty())

        model.dismissRefreshFailure(failure)
        assertNull(model.state.value.catalog.refreshFailure)

        model.setForeground(false)
        model.setForeground(true)
        val secondFailure =
            checkNotNull(
                model.state.first { it.catalog.refreshFailure != null }.catalog.refreshFailure,
            )
        assertTrue(secondFailure !== failure)
        model.setForeground(false)
        assertNull(model.state.value.catalog.refreshFailure)

        model.setForeground(true)
        val actual = model.state.first { it.catalog.refreshFailure != null }.catalog.refreshFailure
        assertNotNull(actual)
        model.hide()
        assertNull(model.state.value.catalog.refreshFailure)
    }

    @Test
    fun unknownToggleSettlesImmediatelyAndNormalEntryRefreshCanShowTheCommittedValue() =
        withFeatureSwitches {
            fixture.featureWriteStatus = 500
            fixture.applyFeatureSwitchBeforeError = true
            fixture.labReadStatus = 400
            model.toggle("futureFeature", true)
            val failed = model.state.first { it.pending == null && notices.isNotEmpty() }
            assertFalse(failed.switchEnabled("futureFeature"))
            assertEquals(1, fixture.labReads.get())
            assertEquals(listOf(Notice.FeatureSwitchSaveFailed), notices)

            fixture.labReadStatus = 200
            model.hide()
            model.show()
            model.state.first { it.hasSwitch("futureFeature", true) }
            assertEquals(1, fixture.featureWrites.size)
        }

    @Test
    fun lostResetReceiptSettlesAgainstTheConfirmedCatalogUntilForegroundRefresh() =
        withFeatureSwitches(
            enabled = listOf("_debug", "futureFeature"),
            onReset = {
                service.resetFeatureSwitches()
                throw ApiFailure.Network(SocketTimeoutException("response lost"))
            },
        ) {
            fixture.labReadStatus = 400
            model.resetAll()
            val failed = model.state.first { it.pending == null && notices.isNotEmpty() }
            assertTrue(failed.switchEnabled("futureFeature"))
            assertEquals(listOf(Notice.FeatureSwitchSaveFailed), notices)
            assertEquals(1, fixture.labReads.get())

            fixture.labReadStatus = 200
            model.setForeground(false)
            model.setForeground(true)
            model.state.first { it.hasSwitch("futureFeature", false) }
            assertEquals(1, fixture.featureResets.get())
        }

    @Test
    fun rejectedWriteRestoresConfirmedStateAndResetUsesServerDefaults() =
        withFeatureSwitches(enabled = listOf("_debug", "futureFeature")) {
            fixture.featureWriteStatus = 400
            model.toggle("futureFeature", false)
            model.state.first { it.pending == null && Notice.FeatureSwitchSaveFailed in notices }
            assertTrue(model.state.value.switchEnabled("futureFeature"))
            fixture.featureWriteStatus = 200
            model.resetAll()
            val reset = model.state.first { it.pending == null && it.hasSwitch("_debug", false) }
            assertFalse(reset.switchEnabled("futureFeature"))
            assertEquals(listOf("remoteDevices"), api.service.featureSwitches().enabled)
            assertEquals(false, effective.last()["_debug"])
        }

    @Test
    fun retiredOwnerCannotPublishLateCatalog() {
        var authorized = true
        withFeatureSwitches(
            authorized = { authorized },
            loadInitial = false,
            onLab = { requestGate -> service.labFeatureSwitches().also { requestGate.hold() } },
        ) {
            model.show()
            requestGate.started.await()
            authorized = false
            runStep { requestGate.release.complete(Unit) }
            assertNull(model.state.value.catalog.value)
            assertTrue(effective.isEmpty())
        }
    }

    @Test
    fun retiredOwnerCannotApplyAWriteThatTheServerCompleted() {
        var authorized = true
        withFeatureSwitches(
            authorized = { authorized },
            onUpdate = { switches, requestGate ->
                service.updateFeatureSwitches(switches).also { requestGate.hold() }
            },
        ) {
            model.toggle("futureFeature", true)
            requestGate.started.await()
            authorized = false
            runStep { requestGate.release.complete(Unit) }
            assertFalse(model.state.value.switchEnabled("futureFeature"))
            assertFalse(effective.last().getValue("futureFeature"))
            assertTrue("futureFeature" in api.service.featureSwitches().enabled)
        }
    }

    @Test
    fun read403EvictsCatalogWithoutRefreshNoticeAndWrite403ClearsQueuedRefresh() {
        withFeatureSwitches(enabled = listOf("_debug", "futureFeature")) {
            fixture.labReadStatus = 403
            model.setForeground(false)
            model.setForeground(true)
            val readDenied = model.state.first { it.catalog.initialFailure }
            assertNull(readDenied.catalog.value)
            assertNull(readDenied.catalog.refreshFailure)
            assertTrue(notices.isEmpty())
        }

        var labReads = 0
        withFeatureSwitches(
            enabled = listOf("_debug", "futureFeature"),
            onLab = {
                labReads++
                service.labFeatureSwitches()
            },
            onUpdate = { _, requestGate ->
                requestGate.hold()
                throw httpError(403)
            },
        ) {
            model.toggle("futureFeature", false)
            requestGate.started.await()
            // Queue a refreshAfterWrite while the write is in flight.
            model.setForeground(false)
            model.setForeground(true)
            requestGate.release.complete(Unit)
            model.state.first { it.pending == null && Notice.FeatureSwitchSaveFailed in notices }
            runCurrent()
            val settled = model.state.value
            assertNull(settled.catalog.value)
            assertTrue(settled.catalog.initialFailure)
            assertNull(settled.catalog.initialReadStartedAt)
            assertNull(settled.catalog.refreshFailure)
            assertEquals(1, labReads)
            assertEquals(1, fixture.labReads.get())
        }
    }

    private fun withDeveloperSettings(
        enabledSwitches: List<String> = listOf("_debug"),
        block: suspend TestScope.(ChatApi, SettingsApiFixture) -> Unit,
    ) = withSettingsApi(configure = { enabledFeatureSwitches = enabledSwitches }, block = block)

    private fun TestScope.developerSettings(
        api: ChatApi,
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
        api: ChatApi,
        result: suspend () -> EnabledFeatureSwitches = { api.service.featureSwitches() },
        block: suspend (WorkspaceSession, SuspendGate) -> Unit,
    ) {
        val read = SuspendGate()
        val service = api.withFeatureSwitches {
            read.hold()
            result()
        }
        completeOnExit(read.release) { block(service, read) }
    }

    private class FeatureSwitchEnv(
        private val scope: TestScope,
        val api: ChatApi,
        val fixture: SettingsApiFixture,
        val model: FeatureSwitchSettings,
        val requestGate: SuspendGate,
        val notices: MutableList<Notice>,
        val effective: MutableList<Map<String, Boolean>>,
    ) {
        fun runCurrent() = scope.runCurrent()

        inline fun runStep(action: () -> Unit) = scope.runStep(action)
    }

    private fun withFeatureSwitches(
        enabled: List<String>? = null,
        authorized: () -> Boolean = { true },
        onFailure: (Throwable) -> Unit = {},
        clock: TestTimeSource = TestTimeSource(),
        loadInitial: Boolean = true,
        onLab: (suspend ChatApi.(SuspendGate) -> LabFeatureSwitchCatalog)? = null,
        onUpdate:
            (suspend ChatApi.(Map<String, Boolean>, SuspendGate) -> EffectiveFeatureSwitches)? =
            null,
        onReset: (suspend ChatApi.() -> Unit)? = null,
        block: suspend FeatureSwitchEnv.() -> Unit,
    ): Unit = runTest {
        val requestGate = SuspendGate()
        withSettingsOwner(arrayOf(requestGate.release)) { api, owner ->
            val fixture = SettingsApiFixture(api)
            if (enabled != null) fixture.enabledFeatureSwitches = enabled
            val notices = mutableListOf<Notice>()
            val effective = mutableListOf<Map<String, Boolean>>()
            val service =
                if (onLab == null && onUpdate == null && onReset == null) {
                    api.service
                } else {
                    object : WorkspaceSession by api.service {
                        override suspend fun labFeatureSwitches() =
                            onLab?.invoke(api, requestGate) ?: api.service.labFeatureSwitches()

                        override suspend fun updateFeatureSwitches(switches: Map<String, Boolean>) =
                            onUpdate?.invoke(api, switches, requestGate)
                                ?: api.service.updateFeatureSwitches(switches)

                        override suspend fun resetFeatureSwitches() =
                            onReset?.invoke(api) ?: api.service.resetFeatureSwitches()
                    }
                }
            val model =
                FeatureSwitchSettings(
                    owner,
                    service,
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
            FeatureSwitchEnv(this, api, fixture, model, requestGate, notices, effective).block()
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

    private fun ChatApi.withFeatureSwitches(
        read: suspend () -> EnabledFeatureSwitches,
    ): WorkspaceSession =
        object : WorkspaceSession by service {
            override suspend fun featureSwitches(): EnabledFeatureSwitches = read()
        }
}
