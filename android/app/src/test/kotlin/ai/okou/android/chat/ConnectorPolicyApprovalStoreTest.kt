package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.ComposerApiFixture
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.TestChatComposerService
import ai.okou.android.api.ApiFailure
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.connectors.PermissionDuration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectorPolicyApprovalStoreTest {
    private val calendar = Permission(CONNECTOR_CALENDAR, "读取日历与日程")
    private val gmail = Permission("gmail", "读取邮件")

    private fun permissionRequest(
        permissions: List<Permission> = listOf(calendar),
        prompt: String? = null,
    ) =
        ConnectorConversationRequest(
            CHAT_PERSONAL,
            prompt,
            ConnectorConversationAction.Permissions(
                permissions,
                allow = true,
                duration = PermissionDuration.Hour,
                batch = permissions.size > 1,
            ),
        )

    private fun withPolicyFixture(
        block: suspend TestScope.(ConnectorApiFixture, ComposerApiFixture) -> Unit,
    ) =
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture().use { fixture ->
                ComposerApiFixture().use { composer -> block(fixture, composer) }
            }
        }

    private fun TestScope.policyStore(
        fixture: ConnectorApiFixture,
        composer: ComposerApiFixture,
        clock: Clock = Clock.System,
        overlays: ConversationCardOverlaySlot? = null,
    ) =
        if (overlays == null) {
            ConnectorPolicyApprovalStore(
                fixture.service,
                composer.service,
                {},
                { throw it },
                backgroundScope,
                clock = clock,
            )
        } else {
            ConnectorPolicyApprovalStore(
                fixture.service,
                composer.service,
                {},
                { throw it },
                backgroundScope,
                clock = clock,
                overlays = overlays,
            )
        }

    private suspend fun ConnectorPolicyApprovalStore.awaitEntry(
        id: String,
        predicate: (ConnectorPolicyApprovalStore.Entry) -> Boolean,
    ) = entries.first { it[id]?.let(predicate) == true }.getValue(id)

    private suspend fun ConnectorPolicyApprovalStore.awaitPhase(id: String, phase: Phase) =
        awaitEntry(id) { it.phase == phase }

    private suspend fun withBlockedCatalogRead(
        fixture: ConnectorApiFixture,
        failReads: Boolean = false,
        trigger: () -> Unit,
        whileBlocked: suspend () -> Unit,
    ) {
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        fixture.firewallCatalogStarted = started
        fixture.firewallCatalogGate = gate
        if (failReads) fixture.failPermissionReads = true
        try {
            trigger()
            withContext(Dispatchers.IO) { assertTrue(started.await(5, TimeUnit.SECONDS)) }
            whileBlocked()
        } finally {
            gate.countDown()
            fixture.firewallCatalogStarted = null
            fixture.firewallCatalogGate = null
        }
    }

    @Test
    fun grantExpiringDuringAnotherWriteRequiresConfirmationBeforeFollowup() =
        withPolicyFixture { fixture, composer ->
            val clock =
                object : Clock {
                    @Volatile var instant = Clock.System.now()

                    override fun now() = instant
                }
            val expiry = clock.now() + 60.seconds
            fixture.authorizeGmail()
            fixture.setFirewallGrant(calendar.slug, calendar.name, "allow", expiry)
            fixture.firewallWriteStatusForSlug = {
                clock.instant = expiry
                null
            }

            val id = "30000000-0000-4000-8000-000000000021"
            val request = permissionRequest(listOf(calendar, gmail), "Check meetings and mail")
            val policy = policyStore(fixture, composer, clock = clock)
            policy.activate(id, request)
            val ready = policy.awaitPhase(id, Phase.Ready)
            assertEquals(setOf(gmail), ready.permissionsNeedingChange)
            policy.confirmPolicy(id, ready, PermissionDuration.Day)

            val updated = policy.awaitEntry(id) { it.phase == Phase.Ready || it.followup.isReceipt }
            assertEquals(setOf(calendar), updated.permissionsNeedingChange)
            assertEquals(FollowupState.Idle, updated.followup)
            assertEquals(null, updated.selectedDuration)
            assertEquals(1, fixture.firewallWrites.size)
            assertTrue(composer.inputs.isEmpty())

            policy.confirmPolicy(id, updated, PermissionDuration.Hour)
            policy.awaitEntry(id) { it.followup == FollowupState.Sent }
            assertEquals(2, fixture.firewallWrites.size)
            assertEquals(setOf(id), composer.inputs.keys)
        }

    @Test
    fun expiredPermissionDuringFailedFollowupRevertsInsteadOfRetrying() =
        withPolicyFixture { fixture, composer ->
            val start = Clock.System.now()
            val clock =
                object : Clock {
                    @Volatile var overrideNow: Instant? = null

                    override fun now() =
                        overrideNow ?: (start + testScheduler.currentTime.milliseconds)
                }
            fixture.authorizeGmail()
            val policy = policyStore(fixture, composer, clock = clock)
            fun assertReverted(entry: ConnectorPolicyApprovalStore.Entry, permission: Permission) {
                assertEquals(Phase.Ready, entry.phase)
                assertEquals(FollowupState.Idle, entry.followup)
                assertEquals(null, entry.selectedDuration)
                assertEquals(setOf(permission), entry.permissionsNeedingChange)
            }
            suspend fun confirmUntilFailed(
                id: String,
                request: ConnectorConversationRequest,
            ): ConnectorPolicyApprovalStore.Entry {
                policy.activate(id, request)
                val ready = policy.awaitPhase(id, Phase.Ready)
                policy.confirmPolicy(id, ready, PermissionDuration.Hour)
                return policy.awaitEntry(id) { it.followup == FollowupState.Failed }
            }

            val retryId = "30000000-0000-4000-8000-000000000022"
            val calendarRequest = permissionRequest(listOf(calendar), "Check meetings")
            composer.rejectSend = true
            val failedCalendar = confirmUntilFailed(retryId, calendarRequest)
            assertEquals(null, failedCalendar.selectedDuration)
            val retryExpiry = checkNotNull(failedCalendar.permissions.single().grant?.expiresAt)

            clock.overrideNow = retryExpiry
            composer.rejectSend = false
            policy.retryFollowup(retryId)
            assertReverted(policy.entries.value.getValue(retryId), calendar)
            assertTrue(composer.inputs.isEmpty())

            clock.overrideNow = null
            policy.deactivate(retryId)
            fixture.setFirewallGrant(calendar.slug, calendar.name, "deny")
            val offscreenId = "30000000-0000-4000-8000-000000000024"
            composer.rejectSend = true
            val failedOffscreen = confirmUntilFailed(offscreenId, calendarRequest)
            policy.deactivate(offscreenId)

            val visibleId = "30000000-0000-4000-8000-000000000023"
            val failedVisible =
                confirmUntilFailed(visibleId, permissionRequest(listOf(gmail), "Check mail"))

            composer.rejectSend = false
            val maxExpiry =
                maxOf(
                    checkNotNull(failedVisible.permissions.single().grant?.expiresAt),
                    checkNotNull(failedOffscreen.permissions.single().grant?.expiresAt),
                )
            advanceTimeBy(maxExpiry - start + 1.seconds)
            runCurrent()

            // No background timer mutates entries while idle; reads and actions evaluate
            // expiry lazily.
            assertEquals(FollowupState.Failed, policy.entries.value[visibleId]?.followup)
            assertReverted(checkNotNull(policy.currentEntry(visibleId)), gmail)

            policy.retryFollowup(visibleId)
            assertReverted(policy.entries.value.getValue(visibleId), gmail)

            assertEquals(FollowupState.Failed, policy.entries.value[offscreenId]?.followup)
            policy.activate(offscreenId, calendarRequest)
            assertReverted(policy.awaitPhase(offscreenId, Phase.Ready), calendar)
            assertTrue(composer.inputs.isEmpty())
        }

    @Test
    fun selectDurationPersistsChoiceAndClearsOnCompletionAndExpiry() =
        withPolicyFixture { fixture, composer ->
            val start = Clock.System.now()
            val clock =
                object : Clock {
                    override fun now() = start + testScheduler.currentTime.milliseconds
                }
            val id = "30000000-0000-4000-8000-000000000031"
            val policy = policyStore(fixture, composer, clock = clock)
            policy.activate(id, permissionRequest())
            val ready = policy.awaitPhase(id, Phase.Ready)
            assertNull(ready.chosenDuration)

            policy.selectDuration(id, PermissionDuration.Week)
            val chosen = policy.entries.value.getValue(id)
            assertEquals(PermissionDuration.Week, chosen.chosenDuration)

            policy.confirmPolicy(id, chosen, PermissionDuration.Week)
            val applied = policy.awaitPhase(id, Phase.Applied)
            assertNull(applied.chosenDuration)

            val expiry = checkNotNull(applied.permissions.single().grant?.expiresAt)
            advanceTimeBy(expiry - start + 1.seconds)
            runCurrent()
            val expired = checkNotNull(policy.currentEntry(id))
            assertEquals(Phase.Ready, expired.phase)
            assertNull(expired.chosenDuration)
            assertNull(expired.selectedDuration)
        }

    @Test
    fun deactivateCancelsInFlightReadAndRestoresPreviousPhase() =
        withPolicyFixture { fixture, composer ->
            val request = permissionRequest()
            val overlays = ConversationCardOverlaySlot()
            val policy = policyStore(fixture, composer, overlays = overlays)

            // Initial read is cancelled and pruned immediately on deactivate.
            val initialId = "30000000-0000-4000-8000-000000000032"
            withBlockedCatalogRead(
                fixture,
                trigger = { policy.activate(initialId, request) },
                whileBlocked = {
                    assertEquals(Phase.Reading, policy.entries.value[initialId]?.phase)
                    policy.deactivate(initialId)
                    runCurrent()
                    assertNull(policy.entries.value[initialId])
                },
            )

            // Refresh read on a retained Ready entry cancels and restores Phase.Ready.
            val refreshId = "30000000-0000-4000-8000-000000000033"
            policy.activate(refreshId, request)
            policy.awaitPhase(refreshId, Phase.Ready)
            assertTrue(overlays.show(ConversationCardOverlay.Permissions(refreshId, request)))

            withBlockedCatalogRead(
                fixture,
                trigger = { policy.onChatChanges(ChatChanges(connectorPermissions = true)) },
                whileBlocked = {
                    assertEquals(Phase.Reading, policy.entries.value[refreshId]?.phase)
                    policy.deactivate(refreshId)
                    runCurrent()
                    assertEquals(Phase.Ready, policy.entries.value[refreshId]?.phase)
                },
            )
            runCurrent()
            assertEquals(Phase.Ready, policy.entries.value[refreshId]?.phase)
        }

    @Test
    fun connectorCardBookCancelledReadFailureDoesNotClobberReactivatedRead() =
        runTest(timeout = 5.seconds) {
            val id = "30000000-0000-4000-8000-000000000034"
            val request = permissionRequest()
            val book =
                ConnectorCardBook<ConnectorPolicyApprovalStore.Entry>(
                    composer = TestChatComposerService(),
                    onAccepted = {},
                    onSessionFailure = { throw it },
                    scope = backgroundScope,
                    history = null,
                    claims = ConnectorCardClaims(),
                    withOutcome = { entry, phase, followup ->
                        entry.copy(phase = phase, followup = followup)
                    },
                    onPrepare = { _, _ -> },
                    onPrune = {},
                )
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val secondStarted = CompletableDeferred<Unit>()
            val releaseSecond = CompletableDeferred<Unit>()

            book.cards.activate(id)
            val initial = ConnectorPolicyApprovalStore.Entry(request, phase = Phase.Ready)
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
            assertEquals(Phase.Reading, book.entries.value[id]?.phase)

            book.cards.deactivate(id)
            book.cancelRead(id)
            assertEquals(Phase.Ready, book.entries.value[id]?.phase)

            book.cards.activate(id)
            book.launchRead(id, checkNotNull(book.entries.value[id])) { entry ->
                secondStarted.complete(Unit)
                releaseSecond.await()
                entry.copy(phase = Phase.Ready)
            }
            runCurrent()
            secondStarted.await()
            assertEquals(Phase.Reading, book.entries.value[id]?.phase)

            // Cancelled first read throws ApiFailure after second read starts; must be ignored.
            releaseFirst.complete(Unit)
            runCurrent()
            assertEquals(Phase.Reading, book.entries.value[id]?.phase)

            // Second read still has its preReadPhase intact if cancelled or finishes cleanly.
            releaseSecond.complete(Unit)
            runCurrent()
            assertEquals(Phase.Ready, book.entries.value[id]?.phase)
        }

    @Test
    fun selectDurationIgnoresChangesDuringReadingAndReadFailedAndPreservesChosenDuration() =
        withPolicyFixture { fixture, composer ->
            val id = "30000000-0000-4000-8000-000000000035"
            val policy = policyStore(fixture, composer)
            policy.activate(id, permissionRequest())
            policy.awaitPhase(id, Phase.Ready)

            policy.selectDuration(id, PermissionDuration.Week)
            assertEquals(PermissionDuration.Week, policy.entries.value[id]?.chosenDuration)

            // Ignore duration updates during Phase.Reading.
            withBlockedCatalogRead(
                fixture,
                failReads = true,
                trigger = { policy.onChatChanges(ChatChanges(connectorPermissions = true)) },
                whileBlocked = {
                    assertEquals(Phase.Reading, policy.entries.value[id]?.phase)
                    policy.selectDuration(id, PermissionDuration.Day)
                    assertEquals(PermissionDuration.Week, policy.entries.value[id]?.chosenDuration)
                },
            )

            // Ignore duration updates during Phase.ReadFailed while keeping chosenDuration.
            val failed = policy.awaitPhase(id, Phase.ReadFailed)
            assertEquals(PermissionDuration.Week, failed.chosenDuration)
            policy.selectDuration(id, PermissionDuration.Hour)
            assertEquals(PermissionDuration.Week, policy.entries.value[id]?.chosenDuration)
        }

    @Test
    fun confirmPolicyUsesChosenDurationWhenDurationArgumentIsOmitted() =
        withPolicyFixture { fixture, composer ->
            val id = "30000000-0000-4000-8000-000000000036"
            val policy = policyStore(fixture, composer)
            policy.activate(id, permissionRequest())
            policy.awaitPhase(id, Phase.Ready)

            policy.selectDuration(id, PermissionDuration.Week)
            val chosen = policy.entries.value.getValue(id)
            assertEquals(PermissionDuration.Week, chosen.chosenDuration)

            policy.confirmPolicy(id, chosen)
            val applied = policy.awaitPhase(id, Phase.Applied)
            assertNull(applied.chosenDuration)
            val write = fixture.firewallWrites.single()
            val grant = write.getValue("grants").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive("7d"), grant["expiresIn"])
        }

    @Test
    fun clearChosenDurationResetsUnconfirmedChoiceAndPreservesPartialSaveLock() =
        withPolicyFixture { fixture, composer ->
            fixture.authorizeGmail()
            fixture.firewallWriteStatusForSlug = { if (it == "gmail") 503 else null }

            val id = "30000000-0000-4000-8000-000000000037"
            val policy = policyStore(fixture, composer)
            policy.activate(id, permissionRequest(listOf(calendar, gmail)))
            policy.awaitPhase(id, Phase.Ready)

            // Dismissing before confirmation clears chosenDuration.
            policy.selectDuration(id, PermissionDuration.Week)
            assertEquals(PermissionDuration.Week, policy.entries.value[id]?.chosenDuration)
            policy.clearChosenDuration(id)
            assertNull(policy.entries.value[id]?.chosenDuration)

            // Partial save locks selectedDuration; clearChosenDuration keeps it.
            policy.selectDuration(id, PermissionDuration.Week)
            val chosen = policy.entries.value.getValue(id)
            policy.confirmPolicy(id, chosen)
            val failed = policy.awaitPhase(id, Phase.ApplyFailed)
            assertEquals(PermissionDuration.Week, failed.selectedDuration)
            assertEquals(PermissionDuration.Week, failed.chosenDuration)

            policy.clearChosenDuration(id)
            val dismissed = policy.entries.value.getValue(id)
            assertNull(dismissed.chosenDuration)
            assertEquals(PermissionDuration.Week, dismissed.selectedDuration)

            // Once external grants satisfy all permissions, read clears selectedDuration.
            fixture.setFirewallGrant(gmail.slug, gmail.name, "allow")
            policy.onChatChanges(ChatChanges(connectorPermissions = true))
            val satisfied = policy.awaitPhase(id, Phase.Ready)
            assertFalse(satisfied.needsPolicyChange)
            assertNull(satisfied.selectedDuration)
            assertNull(satisfied.chosenDuration)

            // A read confirming all permissions are satisfied also clears chosenDuration.
            fixture.setFirewallGrant(gmail.slug, gmail.name, "deny")
            policy.onChatChanges(ChatChanges(connectorPermissions = true))
            policy.awaitEntry(id) { it.phase == Phase.Ready && it.needsPolicyChange }
            policy.selectDuration(id, PermissionDuration.Day)
            assertEquals(PermissionDuration.Day, policy.entries.value[id]?.chosenDuration)

            fixture.setFirewallGrant(gmail.slug, gmail.name, "allow")
            policy.onChatChanges(ChatChanges(connectorPermissions = true))
            val resatisfied =
                policy.awaitEntry(id) { it.phase == Phase.Ready && !it.needsPolicyChange }
            assertNull(resatisfied.chosenDuration)
        }

    @Test
    fun clearChosenDurationDuringInFlightReadIsNotResurrectedByReadResult() =
        withPolicyFixture { fixture, composer ->
            val id = "30000000-0000-4000-8000-000000000038"
            val policy = policyStore(fixture, composer)
            policy.activate(id, permissionRequest())
            policy.awaitPhase(id, Phase.Ready)

            // Dismissing while a refresh read succeeds must not resurrect chosenDuration.
            policy.selectDuration(id, PermissionDuration.Week)
            withBlockedCatalogRead(
                fixture,
                trigger = { policy.onChatChanges(ChatChanges(connectorPermissions = true)) },
                whileBlocked = {
                    assertEquals(Phase.Reading, policy.entries.value[id]?.phase)
                    policy.clearChosenDuration(id)
                    assertNull(policy.entries.value[id]?.chosenDuration)
                },
            )
            assertNull(policy.awaitPhase(id, Phase.Ready).chosenDuration)

            // Dismissing while a refresh read fails must not resurrect chosenDuration.
            policy.selectDuration(id, PermissionDuration.Day)
            withBlockedCatalogRead(
                fixture,
                failReads = true,
                trigger = { policy.onChatChanges(ChatChanges(connectorPermissions = true)) },
                whileBlocked = {
                    assertEquals(Phase.Reading, policy.entries.value[id]?.phase)
                    policy.clearChosenDuration(id)
                    assertNull(policy.entries.value[id]?.chosenDuration)
                },
            )
            assertNull(policy.awaitPhase(id, Phase.ReadFailed).chosenDuration)
        }

    @Test
    fun cancelledReverificationRestoresReadyPhaseAndUnlocksDuration() =
        withPolicyFixture { fixture, composer ->
            val id = "30000000-0000-4000-8000-000000000039"
            val policy = policyStore(fixture, composer)
            policy.activate(id, permissionRequest())
            policy.awaitPhase(id, Phase.Ready)

            policy.selectDuration(id, PermissionDuration.Week)
            val chosen = policy.entries.value.getValue(id)
            val reverifyAttempts = AtomicInteger()
            fixture.onReverify = {
                reverifyAttempts.incrementAndGet()
                throw CancellationException("Session reverification cancelled")
            }

            policy.confirmPolicy(id, chosen)
            assertEquals(Phase.Applying, policy.entries.value[id]?.phase)
            val restored = policy.awaitPhase(id, Phase.Ready)
            assertEquals(1, reverifyAttempts.get())
            assertNull(restored.selectedDuration)
            assertEquals(PermissionDuration.Week, restored.chosenDuration)
            assertTrue(fixture.firewallWrites.isEmpty())
            assertTrue(composer.inputs.isEmpty())

            fixture.onReverify = null
            policy.confirmPolicy(id, restored)
            assertEquals(Phase.Applied, policy.awaitPhase(id, Phase.Applied).phase)
            assertEquals(1, fixture.firewallWrites.size)
        }
}
