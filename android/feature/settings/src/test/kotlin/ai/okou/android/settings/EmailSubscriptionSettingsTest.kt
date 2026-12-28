package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.api.httpError
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.settings.EmailSubscriptionSettings as EmailSettings
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class EmailSubscriptionSettingsTest {
    @get:Rule val temporary = TemporaryFolder()
    private val workspace =
        WorkspaceIdentity("https://example.test/", "user-a", "session-a", "workspace-a")
    private val fixture = EmailSubscriptionApiFixture()
    private val notices = mutableListOf<SettingsNotice>()
    private val initial =
        EmailSubscription(
            false,
            EmailSubscriptionApiFixture.emailAddress,
            EmailDeliveryStatus.AVAILABLE,
        )

    @Test
    fun quickDismissAndReentryStillReadsTheSubscription() =
        runSettingsApiTest(fixture::respond) { api ->
            val model = model(api.service, api.identity)
            model.visible(true)
            model.visible(false)
            model.visible(true)
            assertEquals(initial, model.state.first { it.read.value != null }.read.value)
            assertEquals(1, fixture.reads.get())
        }

    @Test
    fun ambiguousHttpWriteRollsBackUntilThePanelReadsNormally() =
        runSettingsApiTest(fixture::respond) { api ->
            val model = model(api.service, api.identity)
            runCurrent()
            assertEquals(0, fixture.reads.get())
            assertNull(model.state.value.checked)

            model.setOpen(true)
            assertEquals(initial, model.state.first { it.read.value != null }.read.value)
            fixture.statusAfterWrite = 503
            model.subscribe(true)
            assertEquals(true, model.state.value.checked)
            assertTrue(model.state.value.canChange)
            assertEquals(initial, model.state.value.read.value)
            val rolledBack = model.state.first { it.saveFailure != null }
            assertEquals(false, rolledBack.checked)
            assertTrue(rolledBack.canChange)
            assertEquals(SettingsNotice.EmailSubscriptionFailed, rolledBack.saveFailure?.value)
            assertEquals(1, fixture.reads.get())
            model.setOpen(false)
            assertNull(model.state.value.saveFailure)
            model.setOpen(true)
            val confirmed = model.state.first { it.read.value?.subscribed == true }
            assertAllNull(confirmed.desired, confirmed.saveFailure)
            assertEquals(listOf(true), fixture.writes)
            assertEquals(2, fixture.reads.get())
            assertTrue(notices.isEmpty())
        }

    @Test
    fun pendingToggleStaysEnabledAndCanFinishAfterThePanelCloses() = runTest {
        val writes = mutableListOf<Boolean>()
        val release = CompletableDeferred<Unit>()
        var server = initial
        val service =
            emailService(onRead = { server }) { subscribed ->
                writes += subscribed
                if (subscribed) release.await()
                server = server.copy(subscribed = subscribed)
                EmailSubscriptionUpdate(subscribed)
            }
        val model = openModel(service)
        runStep { model.subscribe(true) }
        assertEquals(true, model.state.value.checked)
        assertTrue(model.state.value.canChange)
        assertEquals(listOf(true), writes)

        model.setOpen(false)
        runStep { release.complete(Unit) }
        assertEquals(listOf(true), writes)
        assertEquals(initial.copy(subscribed = true), server)
        assertSettled(model, checked = true)
    }

    @Test
    fun consecutiveTogglesCoalesceDuringInFlightWriteAndRollBackToLatestConfirmedValue() = runTest {
        val writes = mutableListOf<Boolean>()
        var firstRelease = CompletableDeferred<Unit>()
        val secondRelease = CompletableDeferred<Unit>()
        val service = emailService { subscribed ->
            writes += subscribed
            when (writes.size) {
                2 -> {
                    secondRelease.await()
                    throw httpError(400)
                }
                else -> {
                    firstRelease.await()
                    EmailSubscriptionUpdate(subscribed)
                }
            }
        }
        val model = openModel(service)

        // ON -> OFF while ON is in flight. ON confirms, then follow-up OFF fails and rolls back
        // to the latest confirmed value (ON).
        runStep { model.subscribe(true) }
        assertEquals(listOf(true), writes)
        assertTrue(model.state.value.canChange)

        model.subscribe(false)
        assertEquals(false, model.state.value.checked)
        assertEquals(false, model.state.value.desired)
        assertEquals(listOf(true), writes)

        runStep { firstRelease.complete(Unit) }
        assertEquals(listOf(true, false), writes)
        assertEquals(true, model.state.value.read.value?.subscribed)
        assertEquals(false, model.state.value.checked)
        assertNull(model.state.value.saveFailure)

        runStep { secondRelease.complete(Unit) }
        assertEquals(true, model.state.value.checked)
        assertNull(model.state.value.desired)
        val actual = checkNotNull(model.state.value.saveFailure).value
        assertEquals(SettingsNotice.EmailSubscriptionFailed, actual)
        assertTrue(notices.isEmpty())

        // OFF -> ON -> OFF while OFF is in flight settles in a single write when OFF confirms.
        firstRelease = CompletableDeferred()
        runStep { model.subscribe(false) }
        assertNull(model.state.value.saveFailure)
        assertEquals(listOf(true, false, false), writes)
        model.subscribe(true)
        model.subscribe(false)
        assertEquals(false, model.state.value.checked)

        runStep { firstRelease.complete(Unit) }
        assertEquals(listOf(true, false, false), writes)
        assertEquals(false, model.state.value.read.value?.subscribed)
        assertSettled(model, checked = false)
    }

    @Test
    fun toggleBackDuringRejectedWriteSkipsRedundantRequestWithoutError() =
        verifyToggleBackDuringFailedWrite(400, listOf(true))

    @Test
    fun toggleBackDuringUnresolvedWriteSendsFollowUpToConverge() =
        verifyToggleBackDuringFailedWrite(503, listOf(true, false))

    @Test
    fun ambiguousToggleRollsBackAndReportsFailureOnceWhereTheUserIs() = runTest {
        var release = CompletableDeferred<Unit>()
        val service = emailService {
            release.await()
            throw httpError(503)
        }
        val model = openModel(service)

        subscribeAndRelease(model, release)
        assertEquals(false, model.state.value.checked)
        assertTrue(model.state.value.canChange)
        val panelFailure = checkNotNull(model.state.value.saveFailure)
        assertEquals(SettingsNotice.EmailSubscriptionFailed, panelFailure.value)
        assertTrue(notices.isEmpty())

        // Dismissing consumes the receipt so closing and reopening does not replay it.
        model.dismissSaveFailure(panelFailure)
        assertNull(model.state.value.saveFailure)
        reopen(model)
        assertNull(model.state.value.saveFailure)
        assertTrue(notices.isEmpty())

        // Failure after closing the panel routes once to Settings and never replays in panel.
        release = CompletableDeferred()
        subscribeAndRelease(model, release, closeBeforeRelease = true)
        assertEquals(false, model.state.value.checked)
        assertTrue(model.state.value.canChange)
        assertNull(model.state.value.saveFailure)
        assertEquals(listOf(SettingsNotice.EmailSubscriptionFailed), notices)

        runStep { model.setOpen(true) }
        assertNull(model.state.value.saveFailure)
        assertEquals(listOf(SettingsNotice.EmailSubscriptionFailed), notices)
    }

    @Test
    fun writeForbiddenClearsConfirmedStateAndCacheAndReportsOnce() = runTest {
        val cache = seededCache()
        var release = CompletableDeferred<Unit>()
        val service = emailService {
            release.await()
            throw httpError(403)
        }
        val model = openModel(service, cache = cache)

        subscribeAndRelease(model, release)
        assertForbiddenWrite(model, cache, panelOpen = true)

        // Panel-closed 403 write clears confirmed state/cache and notifies Settings once.
        reopen(model)
        release = CompletableDeferred()
        subscribeAndRelease(model, release, closeBeforeRelease = true)
        assertForbiddenWrite(model, cache, panelOpen = false)
    }

    @Test
    fun restoresOnlyTheSameAccountAcrossWorkspacesAndKeepsStaleStateBetweenRetries() = runTest {
        val cache = seededCache()
        val otherWorkspace = workspace.copy(workspaceId = "workspace-b", sessionId = "session-b")
        assertEquals(initial, cache.loadEmail(otherWorkspace)?.value)
        assertNull(cache.loadEmail(otherWorkspace.copy(userId = "other-account")))
        assertNull(
            cache.loadEmail(otherWorkspace.copy(apiOrigin = "https://another.example.com/")),
        )
        val reads = mutableListOf<Long>()
        var readFailure = 503
        val service =
            emailService(
                onRead = {
                    reads += testScheduler.currentTime
                    throw httpError(readFailure)
                },
            )
        val model = model(service, otherWorkspace, cache) { 600_002L }
        model.setOpen(true)
        assertEquals(initial, model.state.first { it.read.value != null }.read.value)
        runCurrent()
        assertTrue(model.state.value.read.refreshing)
        assertNull(model.state.value.read.refreshFailure)
        advanceAndRun(5_999)
        assertEquals(listOf(0L, 3_000L), reads)
        assertTrue(model.state.value.read.refreshing)
        assertEquals(initial, model.state.value.read.value)
        advanceAndRun(1)
        assertEquals(listOf(0L, 3_000L, 6_000L), reads)
        assertTrue(model.state.value.read.unavailable)
        assertFalse(model.state.value.read.refreshing)
        assertEquals(initial, model.state.value.read.value)
        assertTrue(model.state.value.read.refreshFailure != null)
        model.setPanelOpen(false)
        assertNull(model.state.value.read.refreshFailure)
        model.visible(false)
        readFailure = 403
        runStep { model.setOpen(true) }
        assertTrue(model.state.value.read.initialFailure)
        assertAllNull(model.state.value.read.refreshFailure, model.state.value.checked)
        assertNull(cache.loadEmail(otherWorkspace))
    }

    @Test
    fun retiredOwnerCannotPublishALateRecipientAndSuppressedDeliveryCannotBeToggled() {
        fixture.delivery = "suppressed"
        runSettingsApiTest(fixture::respond) { api ->
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val delayed =
                emailService(
                    onRead = {
                        entered.complete(Unit)
                        withContext(NonCancellable) { release.await() }
                        initial
                    },
                )
            var authorized = true
            val retired = model(delayed, api.identity, authorized = { authorized })
            retired.visible(true)
            entered.await()
            authorized = false
            runStep { release.complete(Unit) }
            assertNull(retired.state.value.read.value)

            val active = model(api.service, api.identity)
            active.visible(true)
            val loaded = active.state.first { it.read.value != null }
            assertEquals(EmailDeliveryStatus.SUPPRESSED, loaded.read.value?.deliveryStatus)
            assertFalse(loaded.canChange)
            runStep { active.subscribe(true) }
        }
        assertTrue(fixture.writes.isEmpty())
    }

    private fun verifyToggleBackDuringFailedWrite(
        firstWriteStatus: Int,
        expectedWrites: List<Boolean>,
    ) = runTest {
        val writes = mutableListOf<Boolean>()
        val releaseFirst = CompletableDeferred<Unit>()
        val service = emailService { subscribed ->
            writes += subscribed
            if (writes.size == 1) {
                releaseFirst.await()
                throw httpError(firstWriteStatus)
            }
            EmailSubscriptionUpdate(subscribed)
        }
        val model = openModel(service)

        runStep { model.subscribe(true) }
        model.subscribe(false)
        assertEquals(false, model.state.value.checked)

        runStep { releaseFirst.complete(Unit) }
        assertEquals(expectedWrites, writes)
        assertSettled(model, checked = false)
    }

    private fun TestScope.subscribeAndRelease(
        model: EmailSettings,
        release: CompletableDeferred<Unit>,
        closeBeforeRelease: Boolean = false,
    ) {
        runStep { model.subscribe(true) }
        if (closeBeforeRelease) model.setOpen(false)
        runStep { release.complete(Unit) }
    }

    private fun assertSettled(model: EmailSettings, checked: Boolean) {
        val state = model.state.value
        assertEquals(checked, state.checked)
        assertAllNull(state.desired, state.saveFailure)
        assertAllTrue(state.canChange, notices.isEmpty())
    }

    private suspend fun assertForbiddenWrite(
        model: EmailSettings,
        cache: WorkspaceSettingsCache,
        panelOpen: Boolean,
    ) {
        val state = model.state.value
        assertTrue(state.read.initialFailure)
        assertNull(state.checked)
        assertFalse(state.canChange)
        assertNull(state.desired)
        if (panelOpen) {
            assertEquals(SettingsNotice.EmailSubscriptionFailed, state.saveFailure?.value)
            assertTrue(notices.isEmpty())
        } else {
            assertNull(state.saveFailure)
            assertEquals(listOf(SettingsNotice.EmailSubscriptionFailed), notices)
        }
        assertNull(cache.loadEmail(workspace))
    }

    private fun emailService(
        onRead: suspend () -> EmailSubscription = { initial },
        onUpdate: suspend (Boolean) -> EmailSubscriptionUpdate = {
            error("Unexpected email update")
        },
    ): EmailSubscriptionService =
        object : EmailSubscriptionService {
            override suspend fun emailSubscription() = onRead()

            override suspend fun updateEmailSubscription(subscribed: Boolean) = onUpdate(subscribed)
        }

    private fun TestScope.seededCache() =
        settingsCache(temporary).also { it.saveEmail(workspace, ConfirmedSetting(initial, 1L)) }

    private fun EmailSettings.setOpen(open: Boolean) {
        setPanelOpen(open)
        visible(open)
    }

    private fun TestScope.reopen(model: EmailSettings) {
        model.setOpen(false)
        runStep { model.setOpen(true) }
    }

    private fun TestScope.openModel(
        service: EmailSubscriptionService,
        cache: WorkspaceSettingsCache? = null,
    ) =
        model(service, cache = cache).also {
            runStep { it.setOpen(true) }
        }

    private fun TestScope.model(
        service: EmailSubscriptionService,
        identity: WorkspaceIdentity = workspace,
        cache: WorkspaceSettingsCache? = null,
        authorized: () -> Boolean = { true },
        nowMillis: () -> Long = { testScheduler.currentTime },
    ) = EmailSettings(this, service, identity, cache, authorized, {}, nowMillis, notices::add)
}
