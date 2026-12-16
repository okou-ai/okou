package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.ComposerApiFixture
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.TestChatComposerService
import ai.okou.android.api.ApiFailure
import ai.okou.android.chat.ConnectorCardPhase as Phase
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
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
    @Test
    fun grantExpiringDuringAnotherWriteRequiresConfirmationBeforeFollowup() =
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture().use { fixture ->
                ComposerApiFixture().use { composer ->
                    val clock =
                        object : Clock {
                            @Volatile var instant = Clock.System.now()

                            override fun now() = instant
                        }
                    val calendar = Permission(CONNECTOR_CALENDAR, "读取日历与日程")
                    val gmail = Permission("gmail", "读取邮件")
                    val expiry = clock.now() + 60.seconds
                    fixture.authorizeGmail()
                    fixture.setFirewallGrant(calendar.slug, calendar.name, "allow", expiry)
                    fixture.firewallWriteStatusForSlug = {
                        clock.instant = expiry
                        null
                    }

                    val id = "30000000-0000-4000-8000-000000000021"
                    val request =
                        ConnectorConversationRequest(
                            CHAT_PERSONAL,
                            "Check meetings and mail",
                            ConnectorConversationAction.Permissions(
                                listOf(calendar, gmail),
                                allow = true,
                                duration = PermissionDuration.Hour,
                                batch = true,
                            ),
                        )
                    val policy =
                        ConnectorPolicyApprovalStore(
                            fixture.service,
                            composer.service,
                            {},
                            { throw it },
                            backgroundScope,
                            clock = clock,
                        )
                    policy.activate(id, request)
                    val ready = policy.entries.first { it[id]?.phase == Phase.Ready }.getValue(id)
                    assertEquals(setOf(gmail), ready.permissionsNeedingChange)
                    policy.confirmPolicy(id, ready, PermissionDuration.Day)

                    val updated =
                        policy.entries
                            .first {
                                it[id]?.phase == Phase.Ready || it[id]?.followup?.isReceipt == true
                            }
                            .getValue(id)
                    assertEquals(setOf(calendar), updated.permissionsNeedingChange)
                    assertEquals(FollowupState.Idle, updated.followup)
                    assertEquals(null, updated.selectedDuration)
                    assertEquals(1, fixture.firewallWrites.size)
                    assertTrue(composer.inputs.isEmpty())

                    policy.confirmPolicy(id, updated, PermissionDuration.Hour)
                    policy.entries.first { it[id]?.followup == FollowupState.Sent }
                    assertEquals(2, fixture.firewallWrites.size)
                    assertEquals(setOf(id), composer.inputs.keys)
                }
            }
        }

    @Test
    fun expiredPermissionDuringFailedFollowupRevertsInsteadOfRetrying() =
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture().use { fixture ->
                ComposerApiFixture().use { composer ->
                    val start = Clock.System.now()
                    val clock =
                        object : Clock {
                            @Volatile var overrideNow: Instant? = null

                            override fun now() =
                                overrideNow ?: (start + testScheduler.currentTime.milliseconds)
                        }
                    val calendar = Permission(CONNECTOR_CALENDAR, "读取日历与日程")
                    val gmail = Permission("gmail", "读取邮件")
                    fixture.authorizeGmail()
                    val policy =
                        ConnectorPolicyApprovalStore(
                            fixture.service,
                            composer.service,
                            {},
                            { throw it },
                            backgroundScope,
                            clock = clock,
                        )

                    val retryId = "30000000-0000-4000-8000-000000000022"
                    val calendarRequest =
                        ConnectorConversationRequest(
                            CHAT_PERSONAL,
                            "Check meetings",
                            ConnectorConversationAction.Permissions(
                                listOf(calendar),
                                allow = true,
                                duration = PermissionDuration.Hour,
                                batch = false,
                            ),
                        )
                    composer.rejectSend = true
                    policy.activate(retryId, calendarRequest)
                    val readyCalendar =
                        policy.entries.first { it[retryId]?.phase == Phase.Ready }.getValue(retryId)
                    policy.confirmPolicy(retryId, readyCalendar, PermissionDuration.Hour)
                    val failedCalendar =
                        policy.entries
                            .first { it[retryId]?.followup == FollowupState.Failed }
                            .getValue(retryId)
                    assertEquals(null, failedCalendar.selectedDuration)
                    val retryExpiry =
                        checkNotNull(failedCalendar.permissions.single().grant?.expiresAt)

                    clock.overrideNow = retryExpiry
                    composer.rejectSend = false
                    policy.retryFollowup(retryId)
                    val revertedOnRetry = policy.entries.value.getValue(retryId)
                    assertEquals(Phase.Ready, revertedOnRetry.phase)
                    assertEquals(FollowupState.Idle, revertedOnRetry.followup)
                    assertEquals(null, revertedOnRetry.selectedDuration)
                    assertEquals(setOf(calendar), revertedOnRetry.permissionsNeedingChange)
                    assertTrue(composer.inputs.isEmpty())

                    clock.overrideNow = null
                    policy.deactivate(retryId)
                    fixture.setFirewallGrant(calendar.slug, calendar.name, "deny")
                    val offscreenId = "30000000-0000-4000-8000-000000000024"
                    composer.rejectSend = true
                    policy.activate(offscreenId, calendarRequest)
                    val readyOffscreen =
                        policy.entries
                            .first { it[offscreenId]?.phase == Phase.Ready }
                            .getValue(offscreenId)
                    policy.confirmPolicy(offscreenId, readyOffscreen, PermissionDuration.Hour)
                    val failedOffscreen =
                        policy.entries
                            .first { it[offscreenId]?.followup == FollowupState.Failed }
                            .getValue(offscreenId)
                    policy.deactivate(offscreenId)

                    val visibleId = "30000000-0000-4000-8000-000000000023"
                    val gmailRequest =
                        ConnectorConversationRequest(
                            CHAT_PERSONAL,
                            "Check mail",
                            ConnectorConversationAction.Permissions(
                                listOf(gmail),
                                allow = true,
                                duration = PermissionDuration.Hour,
                                batch = false,
                            ),
                        )
                    policy.activate(visibleId, gmailRequest)
                    val readyVisible =
                        policy.entries
                            .first { it[visibleId]?.phase == Phase.Ready }
                            .getValue(visibleId)
                    policy.confirmPolicy(visibleId, readyVisible, PermissionDuration.Hour)
                    val failedVisible =
                        policy.entries
                            .first { it[visibleId]?.followup == FollowupState.Failed }
                            .getValue(visibleId)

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
                    val projectedVisible = checkNotNull(policy.currentEntry(visibleId))
                    assertEquals(Phase.Ready, projectedVisible.phase)
                    assertEquals(FollowupState.Idle, projectedVisible.followup)
                    assertEquals(null, projectedVisible.selectedDuration)
                    assertEquals(setOf(gmail), projectedVisible.permissionsNeedingChange)

                    policy.retryFollowup(visibleId)
                    val expiredVisible = policy.entries.value.getValue(visibleId)
                    assertEquals(Phase.Ready, expiredVisible.phase)
                    assertEquals(FollowupState.Idle, expiredVisible.followup)
                    assertEquals(null, expiredVisible.selectedDuration)
                    assertEquals(setOf(gmail), expiredVisible.permissionsNeedingChange)

                    assertEquals(FollowupState.Failed, policy.entries.value[offscreenId]?.followup)
                    policy.activate(offscreenId, calendarRequest)
                    val expiredOffscreen =
                        policy.entries
                            .first { it[offscreenId]?.phase == Phase.Ready }
                            .getValue(offscreenId)
                    assertEquals(Phase.Ready, expiredOffscreen.phase)
                    assertEquals(FollowupState.Idle, expiredOffscreen.followup)
                    assertEquals(null, expiredOffscreen.selectedDuration)
                    assertEquals(setOf(calendar), expiredOffscreen.permissionsNeedingChange)
                    assertTrue(composer.inputs.isEmpty())
                }
            }
        }

    @Test
    fun selectDurationPersistsChoiceAndClearsOnCompletionAndExpiry() =
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture().use { fixture ->
                ComposerApiFixture().use { composer ->
                    val start = Clock.System.now()
                    val clock =
                        object : Clock {
                            override fun now() = start + testScheduler.currentTime.milliseconds
                        }
                    val calendar = Permission(CONNECTOR_CALENDAR, "读取日历与日程")
                    val id = "30000000-0000-4000-8000-000000000031"
                    val request =
                        ConnectorConversationRequest(
                            CHAT_PERSONAL,
                            null,
                            ConnectorConversationAction.Permissions(
                                listOf(calendar),
                                allow = true,
                                duration = PermissionDuration.Hour,
                                batch = false,
                            ),
                        )
                    val policy =
                        ConnectorPolicyApprovalStore(
                            fixture.service,
                            composer.service,
                            {},
                            { throw it },
                            backgroundScope,
                            clock = clock,
                        )
                    policy.activate(id, request)
                    val ready = policy.entries.first { it[id]?.phase == Phase.Ready }.getValue(id)
                    assertNull(ready.chosenDuration)

                    policy.selectDuration(id, PermissionDuration.Week)
                    val chosen = policy.entries.value.getValue(id)
                    assertEquals(PermissionDuration.Week, chosen.chosenDuration)

                    policy.confirmPolicy(id, chosen, PermissionDuration.Week)
                    val applied =
                        policy.entries.first { it[id]?.phase == Phase.Applied }.getValue(id)
                    assertNull(applied.chosenDuration)

                    val expiry = checkNotNull(applied.permissions.single().grant?.expiresAt)
                    advanceTimeBy(expiry - start + 1.seconds)
                    runCurrent()
                    val expired = checkNotNull(policy.currentEntry(id))
                    assertEquals(Phase.Ready, expired.phase)
                    assertNull(expired.chosenDuration)
                    assertNull(expired.selectedDuration)
                }
            }
        }

    @Test
    fun deactivateCancelsInFlightReadAndRestoresPreviousPhase() =
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture().use { fixture ->
                ComposerApiFixture().use { composer ->
                    val calendar = Permission(CONNECTOR_CALENDAR, "读取日历与日程")
                    val request =
                        ConnectorConversationRequest(
                            CHAT_PERSONAL,
                            null,
                            ConnectorConversationAction.Permissions(
                                listOf(calendar),
                                allow = true,
                                duration = PermissionDuration.Hour,
                                batch = false,
                            ),
                        )
                    val overlays = ConversationCardOverlaySlot()
                    val policy =
                        ConnectorPolicyApprovalStore(
                            fixture.service,
                            composer.service,
                            {},
                            { throw it },
                            backgroundScope,
                            overlays = overlays,
                        )

                    // Initial read is cancelled and pruned immediately on deactivate.
                    val initialId = "30000000-0000-4000-8000-000000000032"
                    val initialStarted = CountDownLatch(1)
                    val initialGate = CountDownLatch(1)
                    fixture.firewallCatalogStarted = initialStarted
                    fixture.firewallCatalogGate = initialGate
                    try {
                        policy.activate(initialId, request)
                        withContext(Dispatchers.IO) {
                            assertTrue(initialStarted.await(5, TimeUnit.SECONDS))
                        }
                        assertEquals(Phase.Reading, policy.entries.value[initialId]?.phase)
                        policy.deactivate(initialId)
                        runCurrent()
                        assertNull(policy.entries.value[initialId])
                    } finally {
                        initialGate.countDown()
                    }

                    // Refresh read on a retained Ready entry cancels and restores Phase.Ready.
                    fixture.firewallCatalogStarted = null
                    fixture.firewallCatalogGate = null
                    val refreshId = "30000000-0000-4000-8000-000000000033"
                    policy.activate(refreshId, request)
                    policy.entries.first { it[refreshId]?.phase == Phase.Ready }
                    assertTrue(
                        overlays.show(ConversationCardOverlay.Permissions(refreshId, request)),
                    )

                    val refreshStarted = CountDownLatch(1)
                    val refreshGate = CountDownLatch(1)
                    fixture.firewallCatalogStarted = refreshStarted
                    fixture.firewallCatalogGate = refreshGate
                    try {
                        policy.onChatChanges(ChatChanges(connectorPermissions = true))
                        withContext(Dispatchers.IO) {
                            assertTrue(refreshStarted.await(5, TimeUnit.SECONDS))
                        }
                        assertEquals(Phase.Reading, policy.entries.value[refreshId]?.phase)
                        policy.deactivate(refreshId)
                        runCurrent()
                        assertEquals(Phase.Ready, policy.entries.value[refreshId]?.phase)
                    } finally {
                        refreshGate.countDown()
                    }
                    runCurrent()
                    assertEquals(Phase.Ready, policy.entries.value[refreshId]?.phase)
                }
            }
        }

    @Test
    fun connectorCardBookCancelledReadFailureDoesNotClobberReactivatedRead() =
        runTest(timeout = 5.seconds) {
            val calendar = Permission(CONNECTOR_CALENDAR, "读取日历与日程")
            val id = "30000000-0000-4000-8000-000000000034"
            val request =
                ConnectorConversationRequest(
                    CHAT_PERSONAL,
                    null,
                    ConnectorConversationAction.Permissions(
                        listOf(calendar),
                        allow = true,
                        duration = PermissionDuration.Hour,
                        batch = false,
                    ),
                )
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
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture().use { fixture ->
                ComposerApiFixture().use { composer ->
                    val calendar = Permission(CONNECTOR_CALENDAR, "读取日历与日程")
                    val id = "30000000-0000-4000-8000-000000000035"
                    val request =
                        ConnectorConversationRequest(
                            CHAT_PERSONAL,
                            null,
                            ConnectorConversationAction.Permissions(
                                listOf(calendar),
                                allow = true,
                                duration = PermissionDuration.Hour,
                                batch = false,
                            ),
                        )
                    val policy =
                        ConnectorPolicyApprovalStore(
                            fixture.service,
                            composer.service,
                            {},
                            { throw it },
                            backgroundScope,
                        )
                    policy.activate(id, request)
                    policy.entries.first { it[id]?.phase == Phase.Ready }

                    policy.selectDuration(id, PermissionDuration.Week)
                    assertEquals(PermissionDuration.Week, policy.entries.value[id]?.chosenDuration)

                    // Ignore duration updates during Phase.Reading.
                    val readStarted = CountDownLatch(1)
                    val readGate = CountDownLatch(1)
                    fixture.firewallCatalogStarted = readStarted
                    fixture.firewallCatalogGate = readGate
                    fixture.failPermissionReads = true
                    try {
                        policy.onChatChanges(ChatChanges(connectorPermissions = true))
                        withContext(Dispatchers.IO) {
                            assertTrue(readStarted.await(5, TimeUnit.SECONDS))
                        }
                        assertEquals(Phase.Reading, policy.entries.value[id]?.phase)
                        policy.selectDuration(id, PermissionDuration.Day)
                        assertEquals(
                            PermissionDuration.Week,
                            policy.entries.value[id]?.chosenDuration,
                        )
                    } finally {
                        readGate.countDown()
                    }

                    // Ignore duration updates during Phase.ReadFailed while keeping chosenDuration.
                    val failed =
                        policy.entries.first { it[id]?.phase == Phase.ReadFailed }.getValue(id)
                    assertEquals(PermissionDuration.Week, failed.chosenDuration)
                    policy.selectDuration(id, PermissionDuration.Hour)
                    assertEquals(PermissionDuration.Week, policy.entries.value[id]?.chosenDuration)
                }
            }
        }

    @Test
    fun confirmPolicyUsesChosenDurationWhenDurationArgumentIsOmitted() =
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture().use { fixture ->
                ComposerApiFixture().use { composer ->
                    val calendar = Permission(CONNECTOR_CALENDAR, "读取日历与日程")
                    val id = "30000000-0000-4000-8000-000000000036"
                    val request =
                        ConnectorConversationRequest(
                            CHAT_PERSONAL,
                            null,
                            ConnectorConversationAction.Permissions(
                                listOf(calendar),
                                allow = true,
                                duration = PermissionDuration.Hour,
                                batch = false,
                            ),
                        )
                    val policy =
                        ConnectorPolicyApprovalStore(
                            fixture.service,
                            composer.service,
                            {},
                            { throw it },
                            backgroundScope,
                        )
                    policy.activate(id, request)
                    policy.entries.first { it[id]?.phase == Phase.Ready }

                    policy.selectDuration(id, PermissionDuration.Week)
                    val chosen = policy.entries.value.getValue(id)
                    assertEquals(PermissionDuration.Week, chosen.chosenDuration)

                    policy.confirmPolicy(id, chosen)
                    val applied =
                        policy.entries.first { it[id]?.phase == Phase.Applied }.getValue(id)
                    assertNull(applied.chosenDuration)
                    val write = fixture.firewallWrites.single()
                    val grant = write.getValue("grants").jsonArray.single().jsonObject
                    assertEquals(JsonPrimitive("7d"), grant["expiresIn"])
                }
            }
        }

    @Test
    fun clearChosenDurationResetsUnconfirmedChoiceAndPreservesPartialSaveLock() =
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture().use { fixture ->
                ComposerApiFixture().use { composer ->
                    val calendar = Permission(CONNECTOR_CALENDAR, "读取日历与日程")
                    val gmail = Permission("gmail", "读取邮件")
                    fixture.authorizeGmail()
                    fixture.firewallWriteStatusForSlug = { if (it == "gmail") 503 else null }

                    val id = "30000000-0000-4000-8000-000000000037"
                    val request =
                        ConnectorConversationRequest(
                            CHAT_PERSONAL,
                            null,
                            ConnectorConversationAction.Permissions(
                                listOf(calendar, gmail),
                                allow = true,
                                duration = PermissionDuration.Hour,
                                batch = true,
                            ),
                        )
                    val policy =
                        ConnectorPolicyApprovalStore(
                            fixture.service,
                            composer.service,
                            {},
                            { throw it },
                            backgroundScope,
                        )
                    policy.activate(id, request)
                    policy.entries.first { it[id]?.phase == Phase.Ready }

                    // Dismissing before confirmation clears chosenDuration.
                    policy.selectDuration(id, PermissionDuration.Week)
                    assertEquals(PermissionDuration.Week, policy.entries.value[id]?.chosenDuration)
                    policy.clearChosenDuration(id)
                    assertNull(policy.entries.value[id]?.chosenDuration)

                    // Partial save locks selectedDuration; clearChosenDuration keeps it.
                    policy.selectDuration(id, PermissionDuration.Week)
                    val chosen = policy.entries.value.getValue(id)
                    policy.confirmPolicy(id, chosen)
                    val failed =
                        policy.entries.first { it[id]?.phase == Phase.ApplyFailed }.getValue(id)
                    assertEquals(PermissionDuration.Week, failed.selectedDuration)
                    assertEquals(PermissionDuration.Week, failed.chosenDuration)

                    policy.clearChosenDuration(id)
                    val dismissed = policy.entries.value.getValue(id)
                    assertNull(dismissed.chosenDuration)
                    assertEquals(PermissionDuration.Week, dismissed.selectedDuration)

                    // Once external grants satisfy all permissions, read clears selectedDuration.
                    fixture.setFirewallGrant(gmail.slug, gmail.name, "allow")
                    policy.onChatChanges(ChatChanges(connectorPermissions = true))
                    val satisfied =
                        policy.entries.first { it[id]?.phase == Phase.Ready }.getValue(id)
                    assertFalse(satisfied.needsPolicyChange)
                    assertNull(satisfied.selectedDuration)
                    assertNull(satisfied.chosenDuration)

                    // A read confirming all permissions are satisfied also clears chosenDuration.
                    fixture.setFirewallGrant(gmail.slug, gmail.name, "deny")
                    policy.onChatChanges(ChatChanges(connectorPermissions = true))
                    policy.entries.first {
                        it[id]?.phase == Phase.Ready && it[id]?.needsPolicyChange == true
                    }
                    policy.selectDuration(id, PermissionDuration.Day)
                    assertEquals(PermissionDuration.Day, policy.entries.value[id]?.chosenDuration)

                    fixture.setFirewallGrant(gmail.slug, gmail.name, "allow")
                    policy.onChatChanges(ChatChanges(connectorPermissions = true))
                    val resatisfied =
                        policy.entries
                            .first {
                                it[id]?.phase == Phase.Ready && it[id]?.needsPolicyChange == false
                            }
                            .getValue(id)
                    assertNull(resatisfied.chosenDuration)
                }
            }
        }

    @Test
    fun clearChosenDurationDuringInFlightReadIsNotResurrectedByReadResult() =
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture().use { fixture ->
                ComposerApiFixture().use { composer ->
                    val calendar = Permission(CONNECTOR_CALENDAR, "读取日历与日程")
                    val id = "30000000-0000-4000-8000-000000000038"
                    val request =
                        ConnectorConversationRequest(
                            CHAT_PERSONAL,
                            null,
                            ConnectorConversationAction.Permissions(
                                listOf(calendar),
                                allow = true,
                                duration = PermissionDuration.Hour,
                                batch = false,
                            ),
                        )
                    val policy =
                        ConnectorPolicyApprovalStore(
                            fixture.service,
                            composer.service,
                            {},
                            { throw it },
                            backgroundScope,
                        )
                    policy.activate(id, request)
                    policy.entries.first { it[id]?.phase == Phase.Ready }

                    // Dismissing while a refresh read succeeds must not resurrect chosenDuration.
                    policy.selectDuration(id, PermissionDuration.Week)
                    val successStarted = CountDownLatch(1)
                    val successGate = CountDownLatch(1)
                    fixture.firewallCatalogStarted = successStarted
                    fixture.firewallCatalogGate = successGate
                    try {
                        policy.onChatChanges(ChatChanges(connectorPermissions = true))
                        withContext(Dispatchers.IO) {
                            assertTrue(successStarted.await(5, TimeUnit.SECONDS))
                        }
                        assertEquals(Phase.Reading, policy.entries.value[id]?.phase)
                        policy.clearChosenDuration(id)
                        assertNull(policy.entries.value[id]?.chosenDuration)
                    } finally {
                        successGate.countDown()
                    }
                    val ready = policy.entries.first { it[id]?.phase == Phase.Ready }.getValue(id)
                    assertNull(ready.chosenDuration)

                    // Dismissing while a refresh read fails must not resurrect chosenDuration.
                    policy.selectDuration(id, PermissionDuration.Day)
                    val failStarted = CountDownLatch(1)
                    val failGate = CountDownLatch(1)
                    fixture.firewallCatalogStarted = failStarted
                    fixture.firewallCatalogGate = failGate
                    fixture.failPermissionReads = true
                    try {
                        policy.onChatChanges(ChatChanges(connectorPermissions = true))
                        withContext(Dispatchers.IO) {
                            assertTrue(failStarted.await(5, TimeUnit.SECONDS))
                        }
                        assertEquals(Phase.Reading, policy.entries.value[id]?.phase)
                        policy.clearChosenDuration(id)
                        assertNull(policy.entries.value[id]?.chosenDuration)
                    } finally {
                        failGate.countDown()
                    }
                    val failed =
                        policy.entries.first { it[id]?.phase == Phase.ReadFailed }.getValue(id)
                    assertNull(failed.chosenDuration)
                }
            }
        }
}
