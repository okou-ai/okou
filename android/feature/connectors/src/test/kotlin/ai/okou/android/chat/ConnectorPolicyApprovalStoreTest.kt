@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.connectors.ConnectorAccountPolicyChoice
import ai.okou.android.connectors.PermissionDuration as Dur
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal class ConnectorTestContinuation(
    private val receipts: MutableStateFlow<FollowupDelivery?>? = null,
) : ConversationActionContinuation {
    val accepted = mutableListOf<String>()
    var rejectSend = false

    override fun recorded(threadId: String, actionId: String) = receipts?.value

    override fun observeRecorded(threadId: String, actionId: String) = receipts

    override suspend fun send(
        threadId: String,
        actionId: String,
        prompt: String,
        sortEventId: String,
    ): FollowupDelivery {
        if (rejectSend) throw ApiFailure.Http(503, null, null, null)
        accepted += actionId
        return FollowupDelivery.Sent
    }
}

class ConnectorPolicyApprovalStoreTest {
    private val threadId = "11111111-1111-4111-8111-111111111111"

    private val calendar = Permission(CONNECTOR_CALENDAR, "读取日历与日程")
    private val gmail = Permission("gmail", "读取邮件")

    private class TestClock(private val start: Instant, private val elapsed: () -> Long) : Clock {
        @Volatile var overrideNow: Instant? = null

        override fun now() = overrideNow ?: (start + elapsed().milliseconds)
    }

    private fun cardId(n: Int) = "30000000-0000-4000-8000-0000000000$n"

    private fun req(permissions: List<Permission> = listOf(calendar), prompt: String? = null) =
        ConnectorConversationRequest(
            threadId,
            prompt,
            ConnectorConversationAction.Permissions(
                permissions,
                allow = true,
                duration = Dur.Hour,
                batch = permissions.size > 1,
            ),
        )

    private fun <C : Clock> withPolicyEnv(
        isReviewingPermissions: (String) -> Boolean = { false },
        makeClock: TestScope.() -> C,
        block:
            suspend TestScope.(
                ConnectorApiFixture,
                ConnectorTestContinuation,
                ConnectorPolicyApprovalStore,
                C,
            ) -> Unit,
    ) =
        runTest(timeout = 5.seconds) {
            val clock = makeClock()
            ConnectorApiFixture().use { fixture ->
                val continuation = ConnectorTestContinuation()
                val policy =
                    ConnectorPolicyApprovalStore(
                        fixture.service,
                        continuation,
                        onAccepted = {},
                        onSessionFailure = { throw it },
                        scope = backgroundScope,
                        isReviewingPermissions = isReviewingPermissions,
                        clock = clock,
                    )
                block(fixture, continuation, policy, clock)
            }
        }

    private fun withClockPolicy(
        start: Instant = Clock.System.now(),
        block:
            suspend TestScope.(
                ConnectorApiFixture,
                ConnectorTestContinuation,
                ConnectorPolicyApprovalStore,
                TestClock,
            ) -> Unit,
    ) = withPolicyEnv(makeClock = { TestClock(start) { testScheduler.currentTime } }, block = block)

    private fun withPolicy(
        isReviewingPermissions: (String) -> Boolean = { false },
        block:
            suspend TestScope.(
                ConnectorApiFixture,
                ConnectorTestContinuation,
                ConnectorPolicyApprovalStore,
            ) -> Unit,
    ) =
        withPolicyEnv(
            isReviewingPermissions = isReviewingPermissions,
            makeClock = { Clock.System },
        ) { fixture, continuation, policy, _ ->
            block(fixture, continuation, policy)
        }

    private fun ConnectorPolicyApprovalStore.entry(id: String) = entries.value[id]

    private fun ConnectorPolicyApprovalStore.reqEntry(id: String) = entries.value.getValue(id)

    private fun ConnectorPolicyApprovalStore.notifyPerms() =
        onChatChanges(ChatChanges(connectorPermissions = true))

    private fun ConnectorPolicyApprovalStore.chooseAndAssert(id: String, dur: Dur) {
        selectDuration(id, dur)
        assertEquals(dur, entry(id)?.chosenDuration)
    }

    private fun ConnectorPolicyApprovalStore.clearAndAssert(id: String) {
        clearChosenDuration(id)
        assertNull(entry(id)?.chosenDuration)
    }

    private suspend fun ConnectorPolicyApprovalStore.awaitEntry(
        id: String,
        p: (ConnectorPolicyApprovalStore.Entry) -> Boolean,
    ) = entries.first { it[id]?.let(p) == true }.getValue(id)

    private suspend fun ConnectorPolicyApprovalStore.awaitPhase(id: String, phase: Phase) =
        awaitEntry(id) { it.phase == phase }

    private suspend fun ConnectorPolicyApprovalStore.activateReady(
        id: String,
        request: ConnectorConversationRequest = req(),
    ): ConnectorPolicyApprovalStore.Entry {
        activate(id, request)
        return awaitPhase(id, Phase.Ready)
    }

    private fun assertReverted(entry: ConnectorPolicyApprovalStore.Entry, permission: Permission) {
        assertEquals(Phase.Ready, entry.phase)
        assertEquals(FollowupState.Idle, entry.followup)
        assertNull(entry.selectedDuration)
        assertEquals(setOf(permission), entry.permissionsNeedingChange)
    }

    private suspend fun withBlockedCatalog(
        fixture: ConnectorApiFixture,
        policy: ConnectorPolicyApprovalStore,
        id: String,
        failReads: Boolean = false,
        trigger: () -> Unit = { policy.notifyPerms() },
        whileBlocked: suspend () -> Unit,
    ) {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        fixture.firewallCatalogStarted = started
        fixture.firewallCatalogGate = release
        if (failReads) fixture.failPermissionReads = true
        try {
            trigger()
            withContext(Dispatchers.IO) { assertTrue(started.await(5, TimeUnit.SECONDS)) }
            assertEquals(Phase.Reading, policy.entry(id)?.phase)
            whileBlocked()
        } finally {
            release.countDown()
            fixture.firewallCatalogStarted = null
            fixture.firewallCatalogGate = null
        }
    }

    @Test
    fun staleConfirmAndRefreshCannotRepeatTheWriteOrAcceptedContinuation() =
        withPolicy { fixture, continuation, policy ->
            val id = cardId(20)
            val request = req(prompt = "Check meetings")
            val ready = policy.activateReady(id, request)
            policy.confirmPolicy(id, ready)
            policy.confirmPolicy(id, ready)
            val _ = policy.awaitEntry(id) { it.followup == FollowupState.Sent }

            policy.deactivate(id)
            policy.activate(id, request)
            policy.notifyPerms()
            policy.confirmPolicy(id, ready)
            policy.retryFollowup(id)
            runCurrent()

            assertEquals(FollowupState.Sent, policy.reqEntry(id).followup)
            assertEquals(1, fixture.firewallWrites.size)
            assertEquals(listOf(id), continuation.accepted)
        }

    @Test
    fun grantExpiringDuringAnotherWriteRequiresConfirmationBeforeFollowup() {
        withClockPolicy { fixture, continuation, policy, clock ->
            val expiry = clock.now() + 60.seconds
            fixture.authorizeGmail()
            fixture.setFirewallGrant(calendar.slug, calendar.name, "allow", expiry)
            fixture.firewallWriteStatusForSlug = {
                clock.overrideNow = expiry
                null
            }
            val id = cardId(21)
            val ready =
                policy.activateReady(id, req(listOf(calendar, gmail), "Check meetings and mail"))
            assertEquals(setOf(gmail), ready.permissionsNeedingChange)
            policy.confirmPolicy(id, ready, Dur.Day)
            val updated = policy.awaitEntry(id) { it.phase == Phase.Ready || it.followup.isReceipt }
            assertReverted(updated, calendar)
            assertEquals(1, fixture.firewallWrites.size)
            assertTrue(continuation.accepted.isEmpty())
            policy.confirmPolicy(id, updated, Dur.Hour)
            val _ = policy.awaitEntry(id) { it.followup == FollowupState.Sent }
            assertEquals(2, fixture.firewallWrites.size)
            assertEquals(listOf(id), continuation.accepted)
        }
    }

    private suspend fun whileSavingFirstGroup(
        fixture: ConnectorApiFixture,
        policy: ConnectorPolicyApprovalStore,
        id: String,
        ready: ConnectorPolicyApprovalStore.Entry,
        change: () -> Unit,
    ) {
        val release = CountDownLatch(1)
        fixture.firewallWriteGate = release
        try {
            policy.confirmPolicy(id, ready)
            withContext(Dispatchers.IO) {
                assertTrue(fixture.firewallWriteStarted.await(5, TimeUnit.SECONDS))
            }
            change()
            policy.notifyPerms()
        } finally {
            release.countDown()
            fixture.firewallWriteGate = null
        }
    }

    @Test
    fun saveResponseRevokingAnotherPermissionStopsTheBatchWithoutANotification() =
        withPolicy { fixture, continuation, policy ->
            fixture.authorizeGmail()
            val sendMail = Permission(gmail.slug, "起草与发送邮件")
            fixture.setFirewallGrant(gmail.slug, gmail.name, "allow")
            val id = cardId(41)
            val ready =
                policy.activateReady(id, req(listOf(gmail, sendMail, calendar), "Check all"))
            assertEquals(setOf(sendMail, calendar), ready.permissionsNeedingChange)

            // The save response can show a concurrent revocation before the workspace event.
            fixture.firewallWriteStatusForSlug = { slug ->
                if (slug == gmail.slug) fixture.setFirewallGrant(slug, gmail.name, "deny")
                null
            }
            policy.confirmPolicy(id, ready)
            val updated = policy.awaitEntry(id) { it.phase == Phase.Ready || it.followup.isReceipt }
            assertEquals(Phase.Ready, updated.phase)
            assertEquals(setOf(gmail, calendar), updated.permissionsNeedingChange)
            assertEquals(false, updated.permissions.single { it.permission == gmail }.allowed)
            assertEquals(1, fixture.firewallWrites.size)
            assertEquals(2, fixture.firewallReads.size)
            assertTrue(continuation.accepted.isEmpty())
        }

    @Test
    fun grantRevokedDuringAnotherWriteRequiresReviewBeforeFollowup() =
        withPolicy { fixture, continuation, policy ->
            fixture.authorizeGmail()
            fixture.setFirewallGrant(gmail.slug, gmail.name, "allow")
            val id = cardId(27)
            val ready = policy.activateReady(id, req(listOf(calendar, gmail), "Check both"))
            assertEquals(setOf(calendar), ready.permissionsNeedingChange)

            whileSavingFirstGroup(fixture, policy, id, ready) {
                fixture.setFirewallGrant(gmail.slug, gmail.name, "deny")
            }

            val updated = policy.awaitEntry(id) { it.phase == Phase.Ready || it.followup.isReceipt }
            assertReverted(updated, gmail)
            policy.confirmPolicy(id, ready)
            runCurrent()
            assertEquals(1, fixture.firewallWrites.size)
            assertTrue(continuation.accepted.isEmpty())

            policy.confirmPolicy(id, updated)
            val _ = policy.awaitEntry(id) { it.followup == FollowupState.Sent }
            assertEquals(2, fixture.firewallWrites.size)
            assertEquals(listOf(id), continuation.accepted)
        }

    @Test
    fun permissionChangeAfterNavigationStillStopsThePendingFollowup() =
        withPolicy { fixture, continuation, policy ->
            fixture.authorizeGmail()
            fixture.setFirewallGrant(gmail.slug, gmail.name, "allow")
            val id = cardId(30)
            val request = req(listOf(calendar, gmail), "Check both")
            val ready = policy.activateReady(id, request)
            whileSavingFirstGroup(fixture, policy, id, ready) {
                policy.deactivate(id)
                fixture.setFirewallGrant(gmail.slug, gmail.name, "deny")
            }

            val _ = policy.entries.first { it[id]?.phase != Phase.Applying }
            assertTrue(continuation.accepted.isEmpty())
            assertReverted(policy.activateReady(id, request), gmail)
            assertEquals(1, fixture.firewallWrites.size)
        }

    @Test
    fun concurrentGrantSkipsTheRemainingWriteAndKeepsItsDuration() =
        withPolicy { fixture, continuation, policy ->
            fixture.authorizeGmail()
            val id = cardId(28)
            val ready = policy.activateReady(id, req(listOf(calendar, gmail), "Check both"))
            assertEquals(setOf(calendar, gmail), ready.permissionsNeedingChange)

            whileSavingFirstGroup(fixture, policy, id, ready) {
                fixture.setFirewallGrant(gmail.slug, gmail.name, "allow")
            }

            val sent = policy.awaitEntry(id) { it.followup == FollowupState.Sent }
            val grant = sent.permissions.single { it.permission == gmail }.grant
            assertNull(checkNotNull(grant).expiresAt)
            assertEquals(1, fixture.firewallWrites.size)
            assertEquals(listOf(id), continuation.accepted)
        }

    @Test
    fun failedCheckDuringSaveBlocksFurtherWritesAndFollowupUntilReview() =
        withPolicy { fixture, continuation, policy ->
            fixture.authorizeGmail()
            val id = cardId(29)
            val ready = policy.activateReady(id, req(listOf(calendar, gmail), "Check both"))
            whileSavingFirstGroup(fixture, policy, id, ready) { fixture.failPermissionReads = true }

            val failed =
                policy.awaitEntry(id) { it.phase == Phase.ReadFailed || it.followup.isReceipt }
            assertEquals(Phase.ReadFailed, failed.phase)
            policy.confirmPolicy(id, failed)
            policy.retryFollowup(id)
            runCurrent()
            assertEquals(1, fixture.firewallWrites.size)
            assertTrue(continuation.accepted.isEmpty())

            fixture.failPermissionReads = false
            policy.notifyPerms()
            val updated = policy.awaitPhase(id, Phase.Ready)
            assertEquals(setOf(gmail), updated.permissionsNeedingChange)
            policy.confirmPolicy(id, updated)
            val _ = policy.awaitEntry(id) { it.followup == FollowupState.Sent }
            assertEquals(2, fixture.firewallWrites.size)
            assertEquals(listOf(id), continuation.accepted)
        }

    @Test
    fun expiredPermissionDuringFailedFollowupRevertsInsteadOfRetrying() {
        val start = Clock.System.now()
        withClockPolicy(start) { fixture, continuation, policy, clock ->
            fixture.authorizeGmail()
            suspend fun confirmFailed(
                id: String,
                request: ConnectorConversationRequest,
            ): ConnectorPolicyApprovalStore.Entry {
                policy.confirmPolicy(id, policy.activateReady(id, request), Dur.Hour)
                return policy.awaitEntry(id) { it.followup == FollowupState.Failed }
            }
            val retryId = cardId(22)
            val calendarReq = req(listOf(calendar), "Check meetings")
            continuation.rejectSend = true
            val failedCal = confirmFailed(retryId, calendarReq)
            assertNull(failedCal.selectedDuration)
            clock.overrideNow = checkNotNull(failedCal.permissions.single().grant?.expiresAt)
            continuation.rejectSend = false
            policy.retryFollowup(retryId)
            assertReverted(policy.reqEntry(retryId), calendar)
            assertTrue(continuation.accepted.isEmpty())
            clock.overrideNow = null
            policy.deactivate(retryId)
            fixture.setFirewallGrant(calendar.slug, calendar.name, "deny")
            val offscreenId = cardId(24)
            continuation.rejectSend = true
            val failedOffscreen = confirmFailed(offscreenId, calendarReq)
            policy.deactivate(offscreenId)
            val visibleId = cardId(23)
            val failedVisible = confirmFailed(visibleId, req(listOf(gmail), "Check mail"))
            continuation.rejectSend = false
            val maxExpiry =
                maxOf(
                    checkNotNull(failedVisible.permissions.single().grant?.expiresAt),
                    checkNotNull(failedOffscreen.permissions.single().grant?.expiresAt),
                )
            advanceTimeBy(maxExpiry - start + 1.seconds)
            runCurrent()
            assertEquals(FollowupState.Failed, policy.entry(visibleId)?.followup)
            assertReverted(checkNotNull(policy.currentEntry(visibleId)), gmail)
            policy.retryFollowup(visibleId)
            assertReverted(policy.reqEntry(visibleId), gmail)
            assertEquals(FollowupState.Failed, policy.entry(offscreenId)?.followup)
            assertReverted(policy.activateReady(offscreenId, calendarReq), calendar)
            assertTrue(continuation.accepted.isEmpty())
        }
    }

    @Test
    fun revocationAfterFailedFollowupRequiresReviewBeforeRetry() =
        withPolicy { fixture, continuation, policy ->
            val id = cardId(25)
            val request = req(prompt = "Check meetings")
            continuation.rejectSend = true
            policy.confirmPolicy(id, policy.activateReady(id, request))
            val _ = policy.awaitEntry(id) { it.followup == FollowupState.Failed }
            continuation.rejectSend = false

            fixture.setFirewallGrant(calendar.slug, calendar.name, "deny")
            policy.notifyPerms()
            policy.retryFollowup(id)
            val updated = policy.awaitEntry(id) { it.phase != Phase.Reading }
            assertReverted(updated, calendar)
            policy.retryFollowup(id)
            runCurrent()
            assertTrue(continuation.accepted.isEmpty())
            assertEquals(1, fixture.firewallWrites.size)
        }

    @Test
    fun renewedGrantAfterFailedFollowupRetriesOnlyTheMessage() =
        withClockPolicy { fixture, continuation, policy, clock ->
            val id = cardId(26)
            val request = req(prompt = "Check meetings")
            continuation.rejectSend = true
            policy.confirmPolicy(id, policy.activateReady(id, request))
            val failed = policy.awaitEntry(id) { it.followup == FollowupState.Failed }
            val expiry = checkNotNull(failed.permissions.single().grant?.expiresAt)
            continuation.rejectSend = false

            fixture.failPermissionReads = true
            policy.notifyPerms()
            assertEquals(Phase.Reading, policy.reqEntry(id).phase)
            val _ = policy.awaitPhase(id, Phase.ReadFailed)
            policy.retryFollowup(id)
            runCurrent()
            assertTrue(continuation.accepted.isEmpty())

            fixture.failPermissionReads = false
            fixture.setFirewallGrant(calendar.slug, calendar.name, "allow")
            policy.notifyPerms()
            val renewed = policy.awaitPhase(id, Phase.Applied)
            assertEquals(FollowupState.Failed, renewed.followup)
            assertNull(checkNotNull(renewed.permissions.single().grant).expiresAt)
            clock.overrideNow = expiry
            policy.retryFollowup(id)
            val _ = policy.awaitEntry(id) { it.followup == FollowupState.Sent }
            assertEquals(listOf(id), continuation.accepted)
            assertEquals(1, fixture.firewallWrites.size)
        }

    @Test
    fun selectDurationPersistsChoiceAndClearsOnCompletionAndExpiry() {
        val start = Clock.System.now()
        withClockPolicy(start) { fixture, continuation, policy, _ ->
            val id = cardId(31)
            val request = req()
            assertNull(policy.activateReady(id, request).chosenDuration)
            val visible = policy.observeEntry(id, request).stateIn(backgroundScope)
            policy.chooseAndAssert(id, Dur.Week)
            policy.confirmPolicy(id, policy.reqEntry(id), Dur.Week)
            val applied = checkNotNull(visible.first { it?.phase == Phase.Applied })
            assertNull(applied.chosenDuration)
            val expiry = checkNotNull(applied.permissions.single().grant?.expiresAt)
            advanceTimeBy(expiry - start + 1.seconds)
            runCurrent()
            val expired = checkNotNull(visible.value)
            assertReverted(expired, calendar)
            assertEquals(policy.currentEntry(id), expired)
            assertNull(expired.chosenDuration)

            // Reopen Review while the original inline card is still visible.
            policy.activate(id, request)
            policy.chooseAndAssert(id, Dur.Day)
            runCurrent()
            assertEquals(Dur.Day, visible.value?.chosenDuration)
            policy.clearAndAssert(id)
            policy.deactivate(id)
            assertEquals(1, fixture.firewallReads.size)
            assertEquals(1, fixture.firewallWrites.size)
            assertTrue(continuation.accepted.isEmpty())
        }
    }

    @Test
    fun openBatchReviewExpiresEachGrantWithoutPollingOrSending() {
        withClockPolicy { fixture, continuation, policy, clock ->
            val start = clock.now()
            fixture.authorizeGmail()
            fixture.setFirewallGrant(calendar.slug, calendar.name, "allow", start + 60.seconds)
            fixture.setFirewallGrant(gmail.slug, gmail.name, "allow", start + 120.seconds)
            val id = cardId(33)
            val request = req(listOf(calendar, gmail), "Continue")
            val ready = policy.activateReady(id, request)
            val visible = policy.observeEntry(id, request).stateIn(backgroundScope)
            assertFalse(ready.needsPolicyChange)

            fun advanceMinute() {
                advanceTimeBy(60.seconds)
                runCurrent()
            }

            advanceMinute()
            assertEquals(setOf(calendar), visible.value?.permissionsNeedingChange)
            advanceMinute()
            assertEquals(setOf(calendar, gmail), visible.value?.permissionsNeedingChange)
            policy.confirmPolicy(id, ready)
            runCurrent()
            assertEquals(2, fixture.firewallReads.size)
            assertTrue(fixture.firewallWrites.isEmpty())
            assertTrue(continuation.accepted.isEmpty())
        }
    }

    @Test
    fun deactivateCancelsInFlightReadAndRestoresPreviousPhase() {
        var reviewId: String? = null
        withPolicy(isReviewingPermissions = { it == reviewId }) { fixture, _, policy ->
            val request = req()
            val initialId = cardId(32)
            withBlockedCatalog(
                fixture,
                policy,
                initialId,
                trigger = { policy.activate(initialId, request) },
            ) {
                policy.deactivate(initialId)
                runCurrent()
                assertNull(policy.entry(initialId))
            }
            val refreshId = cardId(33)
            val _ = policy.activateReady(refreshId, request)
            reviewId = refreshId
            withBlockedCatalog(fixture, policy, refreshId) {
                policy.deactivate(refreshId)
                runCurrent()
                assertEquals(Phase.Ready, policy.entry(refreshId)?.phase)
            }
            runCurrent()
            assertEquals(Phase.Ready, policy.entry(refreshId)?.phase)
        }
    }

    @Test
    fun connectorCardBookCancelledReadFailureDoesNotClobberReactivatedRead() =
        runTest(timeout = 5.seconds) {
            val id = cardId(34)
            val book =
                ConnectorCardBook<ConnectorPolicyApprovalStore.Entry>(
                    continuation = ConnectorTestContinuation(),
                    onAccepted = {},
                    onSessionFailure = { throw it },
                    scope = backgroundScope,
                    claims = ConnectorCardClaims(),
                    withOutcome = { entry, phase, followup ->
                        entry.copy(phase = phase, followup = followup)
                    },
                    onPrepare = { _, _ -> },
                    onPrune = {},
                )
            fun phase() = book.entries.value[id]?.phase
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val secondStarted = CompletableDeferred<Unit>()
            val releaseSecond = CompletableDeferred<Unit>()
            book.cards.activate(id)
            val initial = ConnectorPolicyApprovalStore.Entry(req(), phase = Phase.Ready)
            book.put(id, initial)
            book.launchRead(id, initial) {
                firstStarted.complete(Unit)
                withContext(NonCancellable) {
                    releaseFirst.await()
                    throw ApiFailure.Http(400, null, null, null)
                }
            }
            runCurrent()
            firstStarted.await()
            assertEquals(Phase.Reading, phase())
            book.cards.deactivate(id)
            book.cancelRead(id)
            assertEquals(Phase.Ready, phase())
            book.cards.activate(id)
            book.launchRead(id, checkNotNull(book.entries.value[id])) { entry ->
                secondStarted.complete(Unit)
                releaseSecond.await()
                entry.copy(phase = Phase.Ready)
            }
            runCurrent()
            secondStarted.await()
            assertEquals(Phase.Reading, phase())
            releaseFirst.complete(Unit)
            runCurrent()
            assertEquals(Phase.Reading, phase())
            releaseSecond.complete(Unit)
            runCurrent()
            assertEquals(Phase.Ready, phase())
        }

    @Test
    fun selectDurationIgnoresChangesDuringReadingAndReadFailedAndPreservesChosenDuration() =
        withPolicy { fixture, _, policy ->
            val id = cardId(35)
            val _ = policy.activateReady(id)
            policy.chooseAndAssert(id, Dur.Week)
            withBlockedCatalog(fixture, policy, id, failReads = true) {
                policy.selectDuration(id, Dur.Day)
                assertEquals(Dur.Week, policy.entry(id)?.chosenDuration)
            }
            assertEquals(Dur.Week, policy.awaitPhase(id, Phase.ReadFailed).chosenDuration)
            policy.selectDuration(id, Dur.Hour)
            assertEquals(Dur.Week, policy.entry(id)?.chosenDuration)
        }

    @Test
    fun confirmPolicyUsesChosenDurationWhenDurationArgumentIsOmitted() =
        withPolicy { fixture, _, policy ->
            val id = cardId(36)
            val _ = policy.activateReady(id)
            policy.chooseAndAssert(id, Dur.Week)
            policy.confirmPolicy(id, policy.reqEntry(id))
            assertNull(policy.awaitPhase(id, Phase.Applied).chosenDuration)
            val grant =
                fixture.firewallWrites.single().getValue("grants").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive("7d"), grant["expiresIn"])
        }

    @Test
    fun clearChosenDurationResetsUnconfirmedChoiceAndPreservesPartialSaveLock() =
        withPolicy { fixture, _, policy ->
            fun setGmail(action: String) {
                fixture.setFirewallGrant(gmail.slug, gmail.name, action)
                policy.notifyPerms()
            }
            fixture.authorizeGmail()
            fixture.firewallWriteStatusForSlug = { if (it == "gmail") 503 else null }
            val id = cardId(37)
            val _ = policy.activateReady(id, req(listOf(calendar, gmail)))
            policy.chooseAndAssert(id, Dur.Week)
            policy.clearAndAssert(id)
            policy.selectDuration(id, Dur.Week)
            policy.confirmPolicy(id, policy.reqEntry(id))
            val failed = policy.awaitPhase(id, Phase.ApplyFailed)
            assertEquals(Dur.Week, failed.selectedDuration)
            assertEquals(Dur.Week, failed.chosenDuration)
            policy.clearAndAssert(id)
            assertEquals(Dur.Week, policy.reqEntry(id).selectedDuration)
            setGmail("allow")
            val satisfied = policy.awaitPhase(id, Phase.Ready)
            assertFalse(satisfied.needsPolicyChange)
            assertNull(satisfied.selectedDuration)
            assertNull(satisfied.chosenDuration)
            setGmail("deny")
            val _ = policy.awaitEntry(id) { it.phase == Phase.Ready && it.needsPolicyChange }
            policy.chooseAndAssert(id, Dur.Day)
            setGmail("allow")
            assertNull(
                policy
                    .awaitEntry(id) { it.phase == Phase.Ready && !it.needsPolicyChange }
                    .chosenDuration,
            )
        }

    @Test
    fun clearChosenDurationDuringInFlightReadIsNotResurrectedByReadResult() =
        withPolicy { fixture, _, policy ->
            val id = cardId(38)
            val _ = policy.activateReady(id)
            policy.selectDuration(id, Dur.Week)
            withBlockedCatalog(fixture, policy, id) { policy.clearAndAssert(id) }
            assertNull(policy.awaitPhase(id, Phase.Ready).chosenDuration)
            policy.selectDuration(id, Dur.Day)
            withBlockedCatalog(fixture, policy, id, failReads = true) { policy.clearAndAssert(id) }
            assertNull(policy.awaitPhase(id, Phase.ReadFailed).chosenDuration)
        }

    @Test
    fun cancelledReverificationRestoresReadyPhaseAndUnlocksDuration() =
        withPolicy { fixture, continuation, policy ->
            val id = cardId(39)
            val _ = policy.activateReady(id)

            policy.selectDuration(id, Dur.Week)
            val chosen = policy.reqEntry(id)
            val reverifyAttempts = AtomicInteger()
            fixture.onReverify = {
                val _ = reverifyAttempts.incrementAndGet()
                throw CancellationException("Session reverification cancelled")
            }

            policy.confirmPolicy(id, chosen)
            assertEquals(Phase.Applying, policy.entry(id)?.phase)
            val restored = policy.awaitPhase(id, Phase.Ready)
            assertEquals(1, reverifyAttempts.get())
            assertNull(restored.selectedDuration)
            assertEquals(Dur.Week, restored.chosenDuration)
            assertTrue(fixture.firewallWrites.isEmpty())
            assertTrue(continuation.accepted.isEmpty())

            fixture.onReverify = null
            policy.confirmPolicy(id, restored)
            assertEquals(Phase.Applied, policy.awaitPhase(id, Phase.Applied).phase)
            assertEquals(1, fixture.firewallWrites.size)
        }

    @Test
    fun memberApprovalDurationPersistsAcrossOffscreenAndAppliesOnConfirm() =
        withPolicy { fixture, _, policy ->
            val id = cardId(40)
            val account = CONNECTOR_CALENDAR_PRIMARY
            fixture.service.setAccountPolicy(
                CONNECTOR_CALENDAR,
                account,
                ConnectorAccountPolicyChoice.Deny,
            )
            val request =
                ConnectorConversationRequest(
                    threadId,
                    null,
                    ConnectorConversationAction.MemberApproval(
                        CONNECTOR_CALENDAR,
                        custom = false,
                        connectionId = account,
                        requestId = id,
                    ),
                )
            val ready = policy.activateReady(id, request)
            assertTrue(ready.needsPolicyChange)

            policy.chooseAndAssert(id, Dur.Week)
            policy.deactivate(id)
            val restored = policy.activateReady(id, request)
            assertEquals(Dur.Week, restored.chosenDuration)

            policy.confirmPolicy(id, restored)
            val applied = policy.awaitPhase(id, Phase.Applied)
            assertNull(applied.chosenDuration)
            assertEquals(listOf(account to "7d"), fixture.memberApprovalDurations.toList())
        }
}
