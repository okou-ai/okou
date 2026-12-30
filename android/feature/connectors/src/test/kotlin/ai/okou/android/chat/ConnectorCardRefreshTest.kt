package ai.okou.android.chat

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.CONNECTOR_MANUAL_EXAMPLE
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.SuspendGate
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.httpError
import ai.okou.android.billingConnector
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.chat.ConnectorConversationAction as Action
import ai.okou.android.connectors.ConnectorAccountPolicyChoice
import ai.okou.android.connectors.ConnectorModelTestFixture
import ai.okou.android.connectors.PermissionDuration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

internal object ConnectorTestOverlays : ConnectorCardOverlays {
    override fun showAuthorization(owner: ConversationAuthorizationOwner) = true

    override fun closeAuthorization(
        owner: ConversationAuthorizationOwner,
        returnFocus: Boolean,
    ) = Unit

    override fun isReviewingPermissions(id: String) = false
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class ConnectorCardRefreshTest : ConnectorModelTestFixture() {
    private val resync = ChatChanges(resync = true)

    private fun withCards(
        check:
            suspend TestScope.(ConnectorApiFixture, ConnectorCardStores, List<ApiFailure>) -> Unit,
    ) =
        runTest(timeout = 10.seconds) {
            val main = StandardTestDispatcher(testScheduler)
            withMainModel(main, transportDispatcher = main) { api, model ->
                val failures = mutableListOf<ApiFailure>()
                val cards =
                    ConnectorCardStores(
                        api.service,
                        ConnectorTestContinuation(),
                        ConversationConnectorAuthorization(model, ConnectorTestOverlays),
                        onAccepted = { fail("Unexpected follow-up") },
                        onSessionFailure = { failures += it },
                        scope = backgroundScope,
                    )
                api.service.setAccountPolicy(
                    CONNECTOR_CALENDAR,
                    CONNECTOR_CALENDAR_PRIMARY,
                    ConnectorAccountPolicyChoice.Deny,
                )
                fun request(action: Action) = ConnectorConversationRequest("thread", null, action)
                cards.authorization.activate(
                    "auth",
                    request(Action.Authorize(CONNECTOR_CALENDAR, null)),
                )
                cards.policy.activate(
                    "member",
                    request(
                        Action.MemberApproval(
                            CONNECTOR_CALENDAR,
                            false,
                            CONNECTOR_CALENDAR_PRIMARY,
                            "member",
                        ),
                    ),
                )
                cards.policy.activate(
                    "rules",
                    request(
                        Action.Permissions(
                            listOf(
                                Permission(CONNECTOR_CALENDAR, "读取日历与日程"),
                                Permission(CONNECTOR_CALENDAR, "创建和更新日程"),
                            ),
                            allow = true,
                            duration = PermissionDuration.Hour,
                            batch = true,
                        ),
                    ),
                )
                cards.awaitReady()
                for (id in listOf("member", "rules")) {
                    cards.policy.selectDuration(id, PermissionDuration.Week)
                    assertEquals(
                        PermissionDuration.Week,
                        cards.policy.entries.value.getValue(id).chosenDuration,
                    )
                }
                assertNotNull(cards.authorization.entries.value.getValue("auth").account)
                api.chatConnectorReads.clear()
                api.firewallReads.clear()
                check(api, cards, failures)
            }
        }

    private suspend fun ConnectorCardStores.awaitReady() {
        val _ = authorization.entries.first { it["auth"]?.phase == Phase.Ready }
        val _ =
            policy.entries.first {
                it["member"]?.phase == Phase.Ready && it["rules"]?.phase == Phase.Ready
            }
    }

    private fun ConnectorApiFixture.assertCompletedReads(count: Int) {
        assertEquals(count, scopedAccountReads())
        assertEquals(
            count,
            chatConnectorReads.count { it.first == "/api/connector-account-access/policies" },
        )
        assertEquals(count, firewallReads.size)
    }

    @Test
    fun resyncDoesNotResetTheRetryAfterBudget() = withCards { api, cards, _ ->
        val attempts = mutableListOf<Long>()
        api.onToken = {
            attempts += currentTime
            throw httpError(429, retryAfter = 9)
        }
        cards.onChatChanges(resync)
        advanceTimeBy(1_000)
        cards.onChatChanges(resync)
        advanceTimeBy(17_000)
        runCurrent()
        cards.assertExhausted(attempts)
    }

    @Test fun pausePreservesRetryAfterAndBudget() = pauseDuringRetry(resumeAt = 2_000)

    @Test
    fun overdueRetryWaitsForTheCardToReturn() =
        pauseDuringRetry(resumeAt = 14_000, conflictingMemberFirst = true)

    private fun pauseDuringRetry(resumeAt: Long, conflictingMemberFirst: Boolean = false) =
        withCards { api, cards, _ ->
            val auth = cards.authorization.entries.value.getValue("auth").request
            val approvals = cards.policy.entries.value.mapValues { it.value.request }
            val attempts = mutableListOf<Long>()
            api.onToken = {
                attempts += currentTime
                throw httpError(429, retryAfter = 9)
            }
            cards.onChatChanges(resync)
            advanceTimeBy(1_000)
            cards.authorization.deactivate("auth")
            approvals.keys.forEach(cards.policy::deactivate)
            advanceTimeBy(resumeAt - currentTime)
            assertEquals(listOf(0L, 0L, 0L), attempts)

            if (conflictingMemberFirst) {
                cards.policy.activate("member", approvals.getValue("member").copy(prompt = "Other"))
                runCurrent()
                assertEquals(listOf(0L, 0L, 0L), attempts)
            }
            cards.authorization.activate("auth", auth)
            for ((id, request) in approvals) cards.policy.activate(id, request)
            val second = maxOf(9_000L, resumeAt)
            advanceTimeBy(second + 9_000 - currentTime)
            runCurrent()
            cards.assertExhausted(attempts, second)
            if (conflictingMemberFirst) cards.policy.deactivate("member")
        }

    @Test fun failingFinalAttemptDropsQueuedResync() = resyncDuringLastAttempt(fail = true)

    @Test
    fun successfulFinalAttemptFollowsUpOnQueuedResync() = resyncDuringLastAttempt(fail = false)

    private fun resyncDuringLastAttempt(fail: Boolean) = withCards { api, cards, _ ->
        val gate = SuspendGate()
        val attempts = mutableListOf<Long>()
        api.onToken = {
            attempts += currentTime
            if (currentTime < 18_000) throw httpError(429, retryAfter = 9)
            gate.hold()
            if (fail) throw httpError(429, retryAfter = 9)
        }
        cards.onChatChanges(resync)
        advanceTimeBy(18_000)
        runCurrent()
        assertEquals(9, attempts.size)
        cards.onChatChanges(resync)
        api.onToken = null
        gate.release.complete(Unit)
        if (fail) {
            runCurrent()
            cards.assertExhausted(attempts)
            // A new signal after settlement can start a fresh read.
            cards.onChatChanges(resync)
        }
        cards.awaitReady()
        api.assertCompletedReads(if (fail) 1 else 2)
    }

    private fun ConnectorCardStores.assertExhausted(attempts: List<Long>, second: Long = 9_000) {
        assertEquals(
            listOf(0L, second, second + 9_000).flatMap { time -> List(3) { time } },
            attempts,
        )
        val auth = authorization.entries.value.getValue("auth")
        assertEquals(Phase.ReadFailed, auth.phase)
        assertNotNull(auth.review)
        for (id in listOf("member", "rules")) {
            val entry = policy.entries.value.getValue(id)
            assertEquals(Phase.ReadFailed, entry.phase)
            assertEquals(PermissionDuration.Week, entry.chosenDuration)
        }
    }

    @Test fun forbiddenDropsQueuedReadsAndDetails() = accessLoss(httpError(403), Phase.Unavailable)

    @Test fun missingDropsQueuedReadsAndDetails() = accessLoss(httpError(404), Phase.Unavailable)

    @Test
    fun unauthorizedDropsQueuedReadsAndDetails() = accessLoss(httpError(401), Phase.ReadFailed)

    @Test
    fun requiredUpdateDropsQueuedReadsAndDetails() =
        accessLoss(ApiFailure.UpdateRequired(RequiredUpdate(null)), Phase.ReadFailed)

    private fun accessLoss(error: ApiFailure, phase: Phase) = withCards { api, cards, failures ->
        val gate = SuspendGate()
        var starts = 0
        api.onToken = {
            starts++
            gate.hold()
            throw error
        }
        cards.onChatChanges(resync)
        advanceTimeBy(1_000)
        assertEquals(3, starts)
        cards.onChatChanges(resync)
        gate.release.complete(Unit)
        runCurrent()
        assertEquals(3, starts)
        assertEquals(if (phase == Phase.ReadFailed) 3 else 0, failures.size)
        val auth = cards.authorization.entries.value.getValue("auth")
        assertEquals(phase, auth.phase)
        assertNull(auth.review)
        for (id in listOf("member", "rules")) {
            val entry = cards.policy.entries.value.getValue(id)
            assertEquals(phase, entry.phase)
            assertNull(entry.review)
            assertNull(entry.chosenDuration)
        }

        // A later signal can establish access again without restoring a previous choice.
        api.onToken = null
        cards.onChatChanges(resync)
        cards.awaitReady()
        api.assertCompletedReads(1)
        assertTrue(cards.policy.entries.value.values.all { it.chosenDuration == null })
    }

    private fun withAuthorization(
        continuation: ConversationActionContinuation =
            ConnectorTestContinuation().apply { rejectSend = true },
        check: suspend TestScope.(ConnectorApiFixture, ConnectorAuthorizationCardStore) -> Unit,
    ) =
        runTest(timeout = 10.seconds) {
            val main = StandardTestDispatcher(testScheduler)
            withMainModel(main, transportDispatcher = main, includeGrantExamples = true) {
                api,
                model ->
                val auth =
                    ConnectorAuthorizationCardStore(
                        api.service,
                        continuation,
                        ConversationConnectorAuthorization(model, ConnectorTestOverlays),
                        {},
                        { throw it },
                        backgroundScope,
                    )
                check(api, auth)
            }
        }

    @Test
    fun receiptRecordedJustBeforePauseCancelsTheWaitingRead() {
        val request =
            ConnectorConversationRequest(
                "thread",
                "Continue",
                Action.Authorize(CONNECTOR_CALENDAR, null),
            )
        val flows =
            mapOf(
                "auth" to MutableStateFlow<FollowupDelivery?>(null),
                "late" to MutableStateFlow<FollowupDelivery?>(null),
            )
        var pollingReceipt: FollowupDelivery? = null
        val continuation =
            object : ConversationActionContinuation {
                override fun recorded(threadId: String, actionId: String): FollowupDelivery? =
                    flows[actionId]?.value ?: pollingReceipt.takeIf { actionId == "polling" }

                override fun observeRecorded(
                    threadId: String,
                    actionId: String,
                ): Flow<FollowupDelivery?>? = flows[actionId]

                override suspend fun send(
                    threadId: String,
                    actionId: String,
                    prompt: String,
                    sortEventId: String,
                ): FollowupDelivery = error("Unexpected follow-up")
            }
        withAuthorization(continuation) { api, auth ->
            var attempts = 0
            api.onToken = {
                attempts++
                throw httpError(429, retryAfter = 9)
            }

            // Receipt becomes readable just before pause, before its observer runs.
            auth.activate("auth", request)
            advanceTimeBy(1_000)
            flows.getValue("auth").value = FollowupDelivery.Sent
            auth.deactivate("auth")
            assertEquals(FollowupState.Sent, auth.entries.value["auth"]?.followup)
            runCurrent()
            assertEquals(0, flows.getValue("auth").subscriptionCount.value)
            auth.activate("auth", request)
            advanceTimeBy(9_000)
            assertEquals(1, attempts)

            // Overdue return followed immediately by a recorded receipt must not dispatch again.
            auth.activate("late", request)
            advanceTimeBy(1_000)
            auth.deactivate("late")
            advanceTimeBy(13_000)
            auth.activate("late", request)
            flows.getValue("late").value = FollowupDelivery.Sent
            runCurrent()
            advanceTimeBy(9_000)
            assertEquals(FollowupState.Sent, auth.entries.value["late"]?.followup)
            assertEquals(2, attempts)

            // A continuation without observeRecorded still settles a paused retry on return.
            auth.activate("polling", request)
            advanceTimeBy(1_000)
            auth.deactivate("polling")
            pollingReceipt = FollowupDelivery.Sent
            advanceTimeBy(1_000)
            auth.activate("polling", request)
            advanceTimeBy(18_000)
            assertEquals(FollowupState.Sent, auth.entries.value["polling"]?.followup)
            assertEquals(3, attempts)
        }
    }

    @Test
    fun closingPermissionReviewWithAReceiptStopsThePausedRetry() =
        runTest(timeout = 10.seconds) {
            val dispatcher = StandardTestDispatcher(testScheduler)
            ConnectorApiFixture(transportDispatcher = dispatcher).use { api ->
                val receipt = MutableStateFlow<FollowupDelivery?>(null)
                val policy =
                    ConnectorPolicyApprovalStore(
                        api.service,
                        ConnectorTestContinuation(receipt),
                        { fail("Unexpected follow-up") },
                        { throw it },
                        backgroundScope,
                    )
                val request =
                    ConnectorConversationRequest(
                        "thread",
                        "Continue",
                        Action.Permissions(
                            listOf(Permission(CONNECTOR_CALENDAR, "读取日历与日程")),
                            allow = true,
                            duration = PermissionDuration.Hour,
                            batch = true,
                        ),
                    )
                policy.activate("rules", request)
                val _ = policy.entries.first { it["rules"]?.phase == Phase.Ready }
                policy.selectDuration("rules", PermissionDuration.Week)
                assertEquals(PermissionDuration.Week, policy.currentEntry("rules")?.chosenDuration)
                var attempts = 0
                api.onToken = {
                    attempts++
                    throw httpError(429, retryAfter = 9)
                }
                policy.onChatChanges(resync)
                advanceTimeBy(1_000)
                policy.deactivate("rules")
                receipt.value = FollowupDelivery.Sent
                policy.clearChosenDuration("rules")
                runCurrent()
                assertNull(policy.currentEntry("rules")?.chosenDuration)
                assertEquals(FollowupState.Sent, policy.currentEntry("rules")?.followup)
                assertEquals(0, receipt.subscriptionCount.value)
                policy.activate("rules", request)
                advanceTimeBy(9_000)
                assertEquals(1, attempts)
            }
        }

    @Test
    fun onlyConfirmationCanContinueSendingAfterTheCardLeaves() {
        val messages = ConnectorTestContinuation().apply { rejectSend = true }
        withAuthorization(messages) { api, auth ->
            val request =
                ConnectorConversationRequest(
                    "thread",
                    "Continue",
                    Action.Authorize(CONNECTOR_CALENDAR, null),
                )
            auth.activate("auth", request)
            val ready = auth.entries.first { it["auth"]?.phase == Phase.Ready }.getValue("auth")
            api.onToken = { throw httpError(429, retryAfter = 9) }
            auth.continueWithAccount("auth", ready)
            advanceTimeBy(1_000)
            auth.deactivate("auth")
            api.onToken = null
            advanceTimeBy(8_000)
            val _ = auth.entries.first { it["auth"]?.followup == FollowupState.Failed }

            auth.activate("auth", request)
            val _ = auth.entries.first { it["auth"]?.canRetryFollowup == true }
            messages.rejectSend = false
            api.onToken = { throw httpError(429, retryAfter = 9) }
            auth.retryFollowup("auth")
            advanceTimeBy(1_000)
            auth.deactivate("auth")
            api.onToken = null
            auth.activate("auth", request)
            advanceTimeBy(8_000)
            val checked = auth.entries.first { it["auth"]?.phase != Phase.Reading }.getValue("auth")
            assertTrue(checked.canRetryFollowup)
            assertTrue(messages.accepted.isEmpty())
        }
    }

    @Test
    fun customCardsCanRecoverByTheOtherConnectorIdentifier() = withAuthorization { api, auth ->
        val connector = billingConnector("20000000-0000-4000-8000-000000000001")
        val accountId = "30000000-0000-4000-8000-000000000001"
        api.addCustomConnector(connector)
        api.addCustomAccount(accountId, connector.id)

        suspend fun recover(id: String, action: Action, key: String) {
            auth.activate(id, ConnectorConversationRequest("thread", null, action))
            val _ = auth.entries.first { it[id]?.phase == Phase.Ready }
            api.onToken = { throw httpError(403) }
            auth.onChatChanges(resync)
            val denied = auth.entries.first { it[id]?.phase == Phase.Unavailable }.getValue(id)
            assertNull(denied.review)

            api.onToken = null
            auth.onChatChanges(ChatChanges(connectorSlugs = setOf(key)))
            val ready = auth.entries.first { it[id]?.phase == Phase.Ready }.getValue(id)
            assertEquals(accountId, ready.customAccount?.id)
            auth.deactivate(id)
        }
        recover("connect", Action.CustomConnect(connector.slug), "custom:${connector.id}")
        recover("reconnect", Action.CustomReconnect(connector.id, accountId), connector.slug)
    }

    @Test
    fun denialReleasesOnlyTheMatchingIdleFormAndAllowsRecovery() = withAuthorization { api, auth ->
        val connector = billingConnector("20000000-0000-4000-8000-000000000003")
        val accountId = "30000000-0000-4000-8000-000000000003"
        api.addCustomConnector(connector)
        api.addCustomAccount(accountId, connector.id)
        val id = "reconnect"
        val action = Action.CustomReconnect(connector.id, accountId)
        val request = ConnectorConversationRequest("thread", "Continue", action)
        auth.activate(id, request)
        val ready = auth.entries.first { it[id]?.phase == Phase.Ready }.getValue(id)
        assertTrue(auth.openAuthorization(id, ready))
        assertEquals(accountId, auth.customAuthorization.state.value?.connectionId)

        var attempts = 0
        api.onToken = {
            attempts++
            throw httpError(403)
        }
        auth.activate("other", request)
        val _ = auth.entries.first { it["other"]?.phase == Phase.Unavailable }
        assertEquals(id, auth.authorizing.value?.entryId)
        auth.deactivate("other")

        auth.onChatChanges(resync)
        val _ = auth.entries.first { it[id]?.phase == Phase.Unavailable }
        assertNull(auth.authorizing.value)
        assertNull(auth.customAuthorization.state.value)
        assertEquals(2, attempts)

        api.onToken = null
        auth.onChatChanges(ChatChanges(connectorSlugs = setOf(connector.slug)))
        val restored = auth.entries.first { it[id]?.phase == Phase.Ready }.getValue(id)
        assertEquals(accountId, restored.customAccount?.id)
        assertTrue(auth.openAuthorization(id, restored))
        assertTrue(api.customValuesWrites.isEmpty())
    }

    @Test
    fun deniedBuiltinFormCannotReuseDetailsOnReopen() =
        checkBuiltinReopen(closeBeforeDenial = false)

    @Test
    fun denialAfterDismissalEvictsCachedBuiltinDetails() =
        checkBuiltinReopen(closeBeforeDenial = true)

    private fun checkBuiltinReopen(closeBeforeDenial: Boolean) = withAuthorization { api, auth ->
        val action = Action.Authorize(CONNECTOR_MANUAL_EXAMPLE, null)
        auth.activate("auth", ConnectorConversationRequest("thread", null, action))
        val ready = auth.entries.first { it["auth"]?.phase == Phase.Ready }
        assertTrue(auth.openAuthorization("auth", ready.getValue("auth")))
        val _ =
            auth.authorization.uiState.first {
                it.detail.data?.entry?.slug == CONNECTOR_MANUAL_EXAMPLE
            }

        api.denyCatalogDetail = true
        auth.onChatChanges(resync)
        if (closeBeforeDenial) auth.closeAuthorization()
        val _ = auth.entries.first { it["auth"]?.phase == Phase.Unavailable }
        assertNull(auth.authorizing.value)
        assertNull(auth.authorization.uiState.value.target)

        api.denyCatalogDetail = false
        auth.onChatChanges(resync)
        val restored = auth.entries.first { it["auth"]?.phase == Phase.Ready }
        assertTrue(auth.openAuthorization("auth", restored.getValue("auth")))
        assertNull(auth.authorization.uiState.value.detail.data)
        val _ = auth.authorization.uiState.first { it.detail.data != null }
    }

    @Test
    fun deniedFormIsReleasedWhenAnInFlightSubmissionFails() = withAuthorization { api, auth ->
        val connector = billingConnector("20000000-0000-4000-8000-000000000004")
        api.addCustomConnector(connector)
        val id = "connect"
        val action = Action.CustomConnect(connector.slug)
        auth.activate(id, ConnectorConversationRequest("thread", "Continue", action))
        val ready = auth.entries.first { it[id]?.phase == Phase.Ready }.getValue(id)
        assertTrue(auth.openAuthorization(id, ready))

        val gate = SuspendGate()
        api.onToken = {
            gate.hold()
            throw httpError(400)
        }
        auth.customAuthorization.submitValues(mapOf("api_key" to "fixture-value"))
        gate.started.await()
        try {
            api.onToken = { throw httpError(403) }
            auth.onChatChanges(resync)
            val _ = auth.entries.first { it[id]?.phase == Phase.Unavailable }
            assertTrue(auth.customAuthorization.state.value?.busy == true)
        } finally {
            api.onToken = null
            gate.release.complete(Unit)
        }

        val _ = auth.authorizing.first { it == null }
        assertNull(auth.customAuthorization.state.value)
        assertEquals(Phase.Unavailable, auth.entries.value.getValue(id).phase)
        auth.onChatChanges(ChatChanges(connectorSlugs = setOf(connector.slug)))
        val restored = auth.entries.first { it[id]?.phase == Phase.Ready }.getValue(id)
        assertTrue(auth.openAuthorization(id, restored))
        assertTrue(api.customValuesWrites.isEmpty())
    }

    @Test
    fun lateCustomAuthorizationAfterDenialRequiresConfirmation() =
        checkLateAuthorization(recoverWhileBusy = false)

    @Test
    fun recoveryDuringAuthorizationCannotRestoreAutomaticContinuation() =
        checkLateAuthorization(recoverWhileBusy = true)

    private fun checkLateAuthorization(recoverWhileBusy: Boolean) = withAuthorization { api, auth ->
        val connector = billingConnector("20000000-0000-4000-8000-000000000002")
        val accountId = "30000000-0000-4000-8000-000000000002"
        api.addCustomConnector(connector)
        api.addCustomAccount(
            accountId,
            connector.id,
            reconnectReason = "configuration_incomplete",
            missingRequiredFields = listOf("api_key"),
        )
        val action = Action.CustomConnect(connector.slug)
        val id = "connect"
        auth.activate(id, ConnectorConversationRequest("thread", "Continue", action))
        val ready = auth.entries.first { it[id]?.phase == Phase.Ready }.getValue(id)
        assertTrue(auth.openAuthorization(id, ready))

        val gate = SuspendGate()
        api.onToken = { gate.hold() }
        auth.customAuthorization.submitValues(mapOf("api_key" to "fixture-value"))
        gate.started.await()
        try {
            api.onToken = { throw httpError(403) }
            auth.onChatChanges(resync)
            val denied = auth.entries.first { it[id]?.phase == Phase.Unavailable }.getValue(id)
            assertNull(denied.review)
            assertNull(denied.verifiedConnectionId)
            assertEquals(accountId, auth.authorizing.value?.connectionId)
            assertEquals(connector.id, auth.authorizing.value?.customTarget?.id)
            if (recoverWhileBusy) {
                api.onToken = null
                auth.onChatChanges(ChatChanges(connectorSlugs = setOf(connector.slug)))
                val restored = auth.entries.first { it[id]?.phase == Phase.Ready }.getValue(id)
                assertEquals(accountId, restored.customAccount?.id)
                assertTrue(auth.customAuthorization.state.value?.busy == true)
                auth.hideAuthorizationForNavigation()
                assertFalse(auth.currentCard(id).canOpenAuthorization)
                assertFalse(auth.openAuthorization(id, restored))
            }
        } finally {
            api.onToken = null
            gate.release.complete(Unit)
        }

        val _ = auth.authorizing.first { it == null }
        val restored = auth.entries.first { it[id]?.phase != Phase.Reading }.getValue(id)
        assertEquals(Phase.Ready, restored.phase)
        assertEquals(FollowupState.Idle, restored.followup)
        assertTrue(auth.currentCard(id).reuseAccount)
        assertEquals(1, api.customValuesWrites.size)
    }

    @Test
    fun denialWhenRetryingAFollowupClearsTheVerifiedAccount() = withAuthorization { api, auth ->
        val action = Action.Authorize(CONNECTOR_MANUAL_EXAMPLE, null)
        auth.activate("auth", ConnectorConversationRequest("thread", "Continue", action))
        val ready = auth.entries.first { it["auth"]?.phase == Phase.Ready }
        assertTrue(auth.openAuthorization("auth", ready.getValue("auth")))
        val _ =
            auth.authorization.uiState.first {
                it.detail.data?.entry?.slug == CONNECTOR_MANUAL_EXAMPLE && it.accounts.data != null
            }
        auth.authorization.startAuthorization(
            null,
            "manual",
            mapOf("workspace" to "Example workspace"),
        )
        val failed =
            auth.entries.first { it["auth"]?.followup == FollowupState.Failed }.getValue("auth")
        assertNotNull(failed.verifiedConnectionId)

        api.denyAccountReads = true
        auth.retryFollowup("auth")
        val denied = auth.entries.first { it["auth"]?.phase == Phase.Unavailable }.getValue("auth")
        assertNull(denied.verifiedConnectionId)
        assertNull(denied.review)
        assertEquals(1, api.manualRequests.get())
    }
}
