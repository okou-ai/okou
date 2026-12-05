package ai.okou.android.settings

import ai.okou.android.ChatListApiFixture
import ai.okou.android.SettingsApiFixture
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.EmailSubscription
import ai.okou.android.api.generated.EmailSubscriptionDeliveryStatus
import ai.okou.android.api.generated.EmailSubscriptionUpdate
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.WorkspaceSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class EmailSubscriptionSettingsTest {
    @get:Rule val temporary = TemporaryFolder()
    private val notices = mutableListOf<SettingsNotice>()
    private val initial =
        EmailSubscription(
            false,
            SettingsApiFixture.emailAddress,
            EmailSubscriptionDeliveryStatus.AVAILABLE,
        )

    @Test
    fun quickDismissAndReentryStillReadsTheSubscription() = runTest {
        ChatListApiFixture().use { api ->
            val fixture = SettingsApiFixture(api)
            val model = model(api)
            model.visible(true)
            model.visible(false)
            model.visible(true)
            assertEquals(initial, model.state.first { it.read.value != null }.read.value)
            assertEquals(1, fixture.emailReads.get())
        }
    }

    @Test
    fun ambiguousHttpWriteRollsBackUntilThePanelReadsNormally() = runTest {
        ChatListApiFixture().use { api ->
            val fixture = SettingsApiFixture(api)
            val model = model(api)
            runCurrent()
            assertEquals(0, fixture.emailReads.get())
            assertNull(model.state.value.checked)

            model.setPanelOpen(true)
            model.visible(true)
            assertEquals(initial, model.state.first { it.read.value != null }.read.value)
            fixture.emailWriteStatus = 503
            fixture.applySubscriptionBeforeError = true
            model.subscribe(true)
            assertEquals(true, model.state.value.checked)
            assertTrue(model.state.value.canChange)
            assertEquals(initial, model.state.value.read.value)
            val rolledBack = model.state.first { it.saveFailure != null }
            assertEquals(false, rolledBack.checked)
            assertTrue(rolledBack.canChange)
            assertEquals(SettingsNotice.EmailSubscriptionFailed, rolledBack.saveFailure?.value)
            assertEquals(1, fixture.emailReads.get())
            model.setPanelOpen(false)
            model.visible(false)
            assertNull(model.state.value.saveFailure)
            model.setPanelOpen(true)
            model.visible(true)
            val confirmed = model.state.first { it.read.value?.subscribed == true }
            assertNull(confirmed.desired)
            assertNull(confirmed.saveFailure)
            assertEquals(listOf(true), fixture.emailWrites)
            assertEquals(2, fixture.emailReads.get())
            assertTrue(notices.isEmpty())
        }
    }

    @Test
    fun throttledToggleUsesTheServerDelayBeforeResending() = runTest {
        ChatListApiFixture().use { api ->
            val attempts = mutableListOf<Long>()
            val service =
                object : WorkspaceSession by api.service {
                    override suspend fun emailSubscription() = initial

                    override suspend fun updateEmailSubscription(
                        subscribed: Boolean,
                    ): EmailSubscriptionUpdate {
                        attempts += testScheduler.currentTime
                        if (attempts.size == 1) throw ApiFailure.Http(429, null, null, 1L)
                        return EmailSubscriptionUpdate(subscribed)
                    }
                }
            val model = model(api, service)
            model.visible(true)
            runCurrent()
            model.subscribe(true)
            runCurrent()
            assertTrue(model.state.value.canChange)
            advanceTimeBy(999L)
            runCurrent()
            assertEquals(listOf(0L), attempts)
            assertEquals(initial, model.state.value.read.value)
            advanceTimeBy(1L)
            runCurrent()
            assertEquals(listOf(0L, 1_000L), attempts)
            assertEquals(initial.copy(subscribed = true), model.state.value.read.value)
        }
    }

    @Test
    fun pendingToggleStaysEnabledAndCanFinishAfterThePanelCloses() = runTest {
        ChatListApiFixture().use { api ->
            val writes = mutableListOf<Boolean>()
            val release = CompletableDeferred<Unit>()
            var server = initial
            val service =
                object : WorkspaceSession by api.service {
                    override suspend fun emailSubscription() = server

                    override suspend fun updateEmailSubscription(
                        subscribed: Boolean,
                    ): EmailSubscriptionUpdate {
                        writes += subscribed
                        if (subscribed) release.await()
                        server = server.copy(subscribed = subscribed)
                        return EmailSubscriptionUpdate(subscribed)
                    }
                }
            val model = model(api, service)
            model.setPanelOpen(true)
            model.visible(true)
            runCurrent()
            model.subscribe(true)
            runCurrent()
            assertEquals(true, model.state.value.checked)
            assertTrue(model.state.value.canChange)
            assertEquals(listOf(true), writes)

            model.setPanelOpen(false)
            model.visible(false)
            release.complete(Unit)
            runCurrent()
            assertEquals(listOf(true), writes)
            assertEquals(initial.copy(subscribed = true), server)
            assertEquals(true, model.state.value.checked)
            assertNull(model.state.value.desired)
            assertNull(model.state.value.saveFailure)
            assertTrue(model.state.value.canChange)
            assertTrue(notices.isEmpty())
        }
    }

    @Test
    fun consecutiveTogglesCoalesceDuringInFlightWriteAndRollBackToLatestConfirmedValue() = runTest {
        ChatListApiFixture().use { api ->
            val writes = mutableListOf<Boolean>()
            var firstRelease = CompletableDeferred<Unit>()
            var secondRelease = CompletableDeferred<Unit>()
            var failSecond = true
            val service =
                object : WorkspaceSession by api.service {
                    override suspend fun emailSubscription() = initial

                    override suspend fun updateEmailSubscription(
                        subscribed: Boolean,
                    ): EmailSubscriptionUpdate {
                        writes += subscribed
                        when (writes.size) {
                            1 -> {
                                firstRelease.await()
                                return EmailSubscriptionUpdate(subscribed)
                            }
                            2 -> {
                                secondRelease.await()
                                if (failSecond) throw ApiFailure.Http(400, null, null, null)
                                return EmailSubscriptionUpdate(subscribed)
                            }
                            else -> {
                                firstRelease.await()
                                return EmailSubscriptionUpdate(subscribed)
                            }
                        }
                    }
                }
            val model = model(api, service)
            model.setPanelOpen(true)
            model.visible(true)
            runCurrent()

            // ON -> OFF while ON is in flight; ON confirms, then follow-up OFF fails and rolls back
            // to the latest confirmed value (ON).
            model.subscribe(true)
            runCurrent()
            assertEquals(listOf(true), writes)
            assertTrue(model.state.value.canChange)

            model.subscribe(false)
            assertEquals(false, model.state.value.checked)
            assertEquals(false, model.state.value.desired)
            assertEquals(listOf(true), writes)

            firstRelease.complete(Unit)
            runCurrent()
            assertEquals(listOf(true, false), writes)
            assertEquals(true, model.state.value.read.value?.subscribed)
            assertEquals(false, model.state.value.checked)
            assertNull(model.state.value.saveFailure)

            secondRelease.complete(Unit)
            runCurrent()
            assertEquals(true, model.state.value.checked)
            assertNull(model.state.value.desired)
            val failure = checkNotNull(model.state.value.saveFailure)
            assertEquals(SettingsNotice.EmailSubscriptionFailed, failure.value)
            assertTrue(notices.isEmpty())

            // OFF -> ON -> OFF while OFF is in flight settles in a single write when OFF confirms.
            firstRelease = CompletableDeferred()
            failSecond = false
            model.subscribe(false)
            runCurrent()
            assertNull(model.state.value.saveFailure)
            assertEquals(listOf(true, false, false), writes)
            model.subscribe(true)
            model.subscribe(false)
            assertEquals(false, model.state.value.checked)

            firstRelease.complete(Unit)
            runCurrent()
            assertEquals(listOf(true, false, false), writes)
            assertEquals(false, model.state.value.read.value?.subscribed)
            assertEquals(false, model.state.value.checked)
            assertNull(model.state.value.desired)
            assertNull(model.state.value.saveFailure)
        }
    }

    @Test
    fun toggleBackDuringRejectedWriteSkipsRedundantRequestWithoutError() = runTest {
        ChatListApiFixture().use { api ->
            val writes = mutableListOf<Boolean>()
            val release = CompletableDeferred<Unit>()
            val service =
                object : WorkspaceSession by api.service {
                    override suspend fun emailSubscription() = initial

                    override suspend fun updateEmailSubscription(subscribed: Boolean): Nothing {
                        writes += subscribed
                        release.await()
                        throw ApiFailure.Http(400, null, null, null)
                    }
                }
            val model = model(api, service)
            model.setPanelOpen(true)
            model.visible(true)
            runCurrent()

            model.subscribe(true)
            runCurrent()
            model.subscribe(false)
            assertEquals(false, model.state.value.checked)

            release.complete(Unit)
            runCurrent()
            assertEquals(listOf(true), writes)
            assertEquals(false, model.state.value.checked)
            assertNull(model.state.value.desired)
            assertNull(model.state.value.saveFailure)
            assertTrue(notices.isEmpty())
        }
    }

    @Test
    fun toggleBackDuringUnresolvedWriteSendsFollowUpToConverge() = runTest {
        ChatListApiFixture().use { api ->
            val writes = mutableListOf<Boolean>()
            val releaseFirst = CompletableDeferred<Unit>()
            val service =
                object : WorkspaceSession by api.service {
                    override suspend fun emailSubscription() = initial

                    override suspend fun updateEmailSubscription(
                        subscribed: Boolean,
                    ): EmailSubscriptionUpdate {
                        writes += subscribed
                        if (writes.size == 1) {
                            releaseFirst.await()
                            throw ApiFailure.Http(503, null, null, null)
                        }
                        return EmailSubscriptionUpdate(subscribed)
                    }
                }
            val model = model(api, service)
            model.setPanelOpen(true)
            model.visible(true)
            runCurrent()

            model.subscribe(true)
            runCurrent()
            model.subscribe(false)
            releaseFirst.complete(Unit)
            runCurrent()

            assertEquals(listOf(true, false), writes)
            assertEquals(false, model.state.value.checked)
            assertNull(model.state.value.desired)
            assertNull(model.state.value.saveFailure)
            assertTrue(notices.isEmpty())
        }
    }

    @Test
    fun toggleBackDuringRetryBackoffCancelsPendingRetryWithoutExtraWrite() = runTest {
        ChatListApiFixture().use { api ->
            val writes = mutableListOf<Boolean>()
            val service =
                object : WorkspaceSession by api.service {
                    override suspend fun emailSubscription() = initial

                    override suspend fun updateEmailSubscription(
                        subscribed: Boolean,
                    ): EmailSubscriptionUpdate {
                        writes += subscribed
                        throw ApiFailure.Http(429, null, null, 5L)
                    }
                }
            val model = model(api, service)
            model.setPanelOpen(true)
            model.visible(true)
            runCurrent()

            model.subscribe(true)
            runCurrent()
            assertEquals(listOf(true), writes)

            advanceTimeBy(100L)
            model.subscribe(false)
            runCurrent()
            assertNull(model.state.value.desired)
            assertEquals(false, model.state.value.checked)
            assertNull(model.state.value.saveFailure)

            advanceTimeBy(10_000L)
            runCurrent()
            assertEquals(listOf(true), writes)
            assertNull(model.state.value.saveFailure)
            assertTrue(notices.isEmpty())
        }
    }

    @Test
    fun ambiguousToggleRollsBackAndReportsFailureOnceWhereTheUserIs() = runTest {
        ChatListApiFixture().use { api ->
            var release = CompletableDeferred<Unit>()
            val service =
                object : WorkspaceSession by api.service {
                    override suspend fun emailSubscription() = initial

                    override suspend fun updateEmailSubscription(subscribed: Boolean): Nothing {
                        release.await()
                        throw ApiFailure.Http(503, null, null, null)
                    }
                }
            val model = model(api, service)
            model.setPanelOpen(true)
            model.visible(true)
            runCurrent()

            model.subscribe(true)
            runCurrent()
            release.complete(Unit)
            runCurrent()
            assertEquals(false, model.state.value.checked)
            assertTrue(model.state.value.canChange)
            val panelFailure = checkNotNull(model.state.value.saveFailure)
            assertEquals(SettingsNotice.EmailSubscriptionFailed, panelFailure.value)
            assertTrue(notices.isEmpty())

            // Dismissing consumes the receipt so closing and reopening does not replay it.
            model.dismissSaveFailure(panelFailure)
            assertNull(model.state.value.saveFailure)
            model.setPanelOpen(false)
            model.visible(false)
            model.setPanelOpen(true)
            model.visible(true)
            runCurrent()
            assertNull(model.state.value.saveFailure)
            assertTrue(notices.isEmpty())

            // Closing the panel clears an undismissed panel failure without re-emitting to
            // Settings.
            release = CompletableDeferred()
            model.subscribe(true)
            runCurrent()
            release.complete(Unit)
            runCurrent()
            assertNotNull(model.state.value.saveFailure)
            model.setPanelOpen(false)
            model.visible(false)
            assertNull(model.state.value.saveFailure)
            assertTrue(notices.isEmpty())

            // Failure after closing the panel routes once to Settings and never replays in panel.
            model.setPanelOpen(true)
            model.visible(true)
            runCurrent()
            release = CompletableDeferred()
            model.subscribe(true)
            runCurrent()
            model.setPanelOpen(false)
            model.visible(false)
            release.complete(Unit)
            runCurrent()
            assertEquals(false, model.state.value.checked)
            assertTrue(model.state.value.canChange)
            assertNull(model.state.value.saveFailure)
            assertEquals(listOf(SettingsNotice.EmailSubscriptionFailed), notices)

            model.setPanelOpen(true)
            model.visible(true)
            runCurrent()
            assertNull(model.state.value.saveFailure)
            assertEquals(listOf(SettingsNotice.EmailSubscriptionFailed), notices)
        }
    }

    @Test
    fun writeForbiddenClearsConfirmedStateAndCacheAndReportsOnce() = runTest {
        ChatListApiFixture().use { api ->
            val path = temporary.newFolder().resolve("settings.preferences_pb")
            val cache = WorkspaceSettingsCache.create(backgroundScope) { path }
            cache.saveEmail(api.identity, ConfirmedSetting(initial, 1L))
            var release = CompletableDeferred<Unit>()
            val service =
                object : WorkspaceSession by api.service {
                    override suspend fun emailSubscription() = initial

                    override suspend fun updateEmailSubscription(subscribed: Boolean): Nothing {
                        release.await()
                        throw ApiFailure.Http(403, null, null, null)
                    }
                }
            val model = model(api, service, cache = cache)
            model.setPanelOpen(true)
            model.visible(true)
            runCurrent()

            model.subscribe(true)
            runCurrent()
            release.complete(Unit)
            runCurrent()
            assertTrue(model.state.value.read.initialFailure)
            assertNull(model.state.value.checked)
            assertFalse(model.state.value.canChange)
            assertNull(model.state.value.desired)
            assertEquals(
                SettingsNotice.EmailSubscriptionFailed,
                model.state.value.saveFailure?.value,
            )
            assertNull(cache.loadEmail(api.identity))
            assertTrue(notices.isEmpty())

            // Panel-closed 403 write clears confirmed state/cache and notifies Settings once.
            model.setPanelOpen(false)
            model.visible(false)
            model.setPanelOpen(true)
            model.visible(true)
            runCurrent()
            release = CompletableDeferred()
            model.subscribe(true)
            runCurrent()
            model.setPanelOpen(false)
            model.visible(false)
            release.complete(Unit)
            runCurrent()
            assertTrue(model.state.value.read.initialFailure)
            assertNull(model.state.value.checked)
            assertFalse(model.state.value.canChange)
            assertNull(model.state.value.saveFailure)
            assertNull(cache.loadEmail(api.identity))
            assertEquals(listOf(SettingsNotice.EmailSubscriptionFailed), notices)
        }
    }

    @Test
    fun restoresOnlyTheSameAccountAcrossWorkspacesAndKeepsStaleStateBetweenRetries() = runTest {
        ChatListApiFixture().use { api ->
            val path = temporary.newFolder().resolve("settings.preferences_pb")
            val cache = WorkspaceSettingsCache.create(backgroundScope) { path }
            cache.saveEmail(api.identity, ConfirmedSetting(initial, 1L))
            val otherWorkspace =
                api.identity.copy(workspaceId = "workspace-b", sessionId = "session-b")
            assertEquals(initial, cache.loadEmail(otherWorkspace)?.value)
            assertNull(cache.loadEmail(otherWorkspace.copy(userId = "other-account")))
            assertNull(
                cache.loadEmail(otherWorkspace.copy(apiOrigin = "https://another.example.com/")),
            )
            val reads = mutableListOf<Long>()
            var readFailure = 503
            val service =
                object : WorkspaceSession by api.service {
                    override suspend fun emailSubscription(): EmailSubscription {
                        reads += testScheduler.currentTime
                        throw ApiFailure.Http(readFailure, null, null, null)
                    }
                }
            val model = model(api, service, otherWorkspace, cache) { 600_002L }
            model.setPanelOpen(true)
            model.visible(true)
            assertEquals(initial, model.state.first { it.read.value != null }.read.value)
            runCurrent()
            assertTrue(model.state.value.read.refreshing)
            assertNull(model.state.value.read.refreshFailure)
            advanceTimeBy(5_999)
            runCurrent()
            assertEquals(listOf(0L, 3_000L), reads)
            assertTrue(model.state.value.read.refreshing)
            assertEquals(initial, model.state.value.read.value)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(listOf(0L, 3_000L, 6_000L), reads)
            assertTrue(model.state.value.read.unavailable)
            assertFalse(model.state.value.read.refreshing)
            assertEquals(initial, model.state.value.read.value)
            assertTrue(model.state.value.read.refreshFailure != null)
            model.setPanelOpen(false)
            assertNull(model.state.value.read.refreshFailure)
            model.visible(false)
            readFailure = 403
            model.setPanelOpen(true)
            model.visible(true)
            runCurrent()
            assertTrue(model.state.value.read.initialFailure)
            assertNull(model.state.value.read.refreshFailure)
            assertNull(model.state.value.checked)
            assertNull(cache.loadEmail(otherWorkspace))
        }
    }

    @Test
    fun readHonorsRetryAfterAndStopsWhenTheOwnerRetiresDuringBackoff() = runTest {
        ChatListApiFixture().use { api ->
            val reads = mutableListOf<Long>()
            val service =
                object : WorkspaceSession by api.service {
                    override suspend fun emailSubscription(): EmailSubscription {
                        reads += currentTime
                        throw ApiFailure.Http(429, null, null, 1)
                    }
                }
            var authorized = true
            val model = model(api, service, authorized = { authorized })
            model.visible(true)
            runCurrent()
            assertEquals(listOf(0L), reads)

            advanceTimeBy(999)
            runCurrent()
            assertEquals(listOf(0L), reads)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(listOf(0L, 1_000L), reads)

            authorized = false
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(listOf(0L, 1_000L), reads)
            val settled = model.state.value.read
            assertNull(settled.initialReadStartedAt)
            assertFalse(settled.unavailable)
        }
    }

    @Test
    fun retiredOwnerCannotPublishALateRecipientAndSuppressedDeliveryCannotBeToggled() = runTest {
        ChatListApiFixture().use { api ->
            val fixture = SettingsApiFixture(api)
            fixture.emailDelivery = "suppressed"
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val delayed =
                object : WorkspaceSession by api.service {
                    override suspend fun emailSubscription(): EmailSubscription {
                        entered.complete(Unit)
                        withContext(NonCancellable) { release.await() }
                        return initial
                    }
                }
            var authorized = true
            val retired = model(api, delayed, authorized = { authorized })
            retired.visible(true)
            entered.await()
            authorized = false
            release.complete(Unit)
            runCurrent()
            assertNull(retired.state.value.read.value)

            val active = model(api)
            active.visible(true)
            val loaded = active.state.first { it.read.value != null }
            assertEquals(
                EmailSubscriptionDeliveryStatus.SUPPRESSED,
                loaded.read.value?.deliveryStatus,
            )
            assertFalse(loaded.canChange)
            active.subscribe(true)
            runCurrent()
            assertTrue(fixture.emailWrites.isEmpty())
        }
    }

    private fun TestScope.model(
        api: ChatListApiFixture,
        service: WorkspaceSession = api.service,
        identity: WorkspaceIdentity = api.identity,
        cache: WorkspaceSettingsCache? = null,
        authorized: () -> Boolean = { true },
        nowMillis: () -> Long = { testScheduler.currentTime },
    ) =
        EmailSubscriptionSettings(
            this,
            service,
            identity,
            cache,
            authorized,
            {},
            nowMillis,
            notices::add,
        )
}
