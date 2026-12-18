package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.*
import ai.okou.android.chat.BankingWrite.*
import ai.okou.android.chat.FollowupState.*
import ai.okou.android.jsonResponse
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BankingActionModelTest {
    private val jobs = mutableListOf<Job>()
    private val key = cardKey("message")

    private fun cardKey(id: String) =
        BankingCardKey.forCard(bankingRequest, id, bankingBlock.originalUrl)

    private fun granted() = bankingStatusFixture(granted = true)

    private fun testClock(get: () -> Instant) =
        object : Clock {
            override fun now() = get()
        }

    private class Gate {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)

        fun hold() {
            entered.complete(Unit)
            check(release.await(5, TimeUnit.SECONDS))
        }
    }

    private inner class Env(
        val api: BankingApiFixture,
        val model: BankingActionModel,
        val accepted: AtomicInteger,
        val recreate: () -> Env,
    ) {
        fun st() = model.state.value

        fun count(method: String) = api.requests.count { it.method == method }

        fun followup(card: BankingCardKey = key) = model.currentCard(card, bankingRequest).followup

        fun sortEventId() =
            api.composer.inputs
                .getValue(key.clientEventId)
                .getValue("chatThreadSortEventId")
                .toString()
                .trim('"')

        suspend fun awaitState(pred: (BankingState) -> Boolean) {
            val _ = model.state.first(pred)
        }

        suspend fun awaitIdle() = awaitState { !it.busy }

        suspend fun awaitFollowup(expected: FollowupState, card: BankingCardKey = key) =
            awaitState {
                !it.busy && it.continuations[card.clientEventId] == expected
            }

        suspend fun activateAndAwait(card: BankingCardKey) {
            model.activate(card)
            awaitState { !it.reading }
        }

        suspend fun refresh(pred: (BankingState) -> Boolean) {
            model.refresh()
            awaitState { !it.reading && pred(it) }
        }

        suspend fun save(
            accounts: Set<String> = setOf(BANK_ACCOUNT),
            duration: SaveBankingGrantRequestDuration = SaveBankingGrantRequestDuration.VALUE_7D,
        ) {
            model.saveGrant(bankingRequest, accounts, duration)
            awaitIdle()
        }

        suspend fun cont(card: BankingCardKey = key) {
            model.continueRequest(card, bankingRequest)
            awaitIdle()
        }

        suspend fun revoke() {
            model.revokeGrant(checkNotNull(st().activeGrant))
            awaitIdle()
        }

        suspend fun consumeConnect(institutionId: String? = null): String {
            if (institutionId != null) model.startConnect(key, institutionId)
            else model.startConnect(key)
            val id =
                checkNotNull(model.state.first { it.connectLaunch != null }.connectLaunch).sessionId
            assertEquals(
                "https://connect.finicity.com/fixture",
                model.consumeConnectLaunch(id)?.url.toString(),
            )
            return id
        }
    }

    private fun bankingTest(
        status: BankingWorkspaceStatus? = null,
        changes: Flow<ChatChanges> = emptyFlow(),
        clock: Clock = Clock.System,
        history: StateFlow<ConversationUiState>? = null,
        onFail: (ApiFailure) -> Unit = { throw it },
        activate: BankingCardKey? = key,
        block: suspend Env.() -> Unit,
    ) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val accepted = AtomicInteger()
        try {
            BankingApiFixture().use { api ->
                fun makeEnv(): Env {
                    val cards =
                        ConversationActionCards.forTesting(changes) {
                            val m =
                                BankingActionModel(
                                    api.service,
                                    api.composer.service,
                                    {
                                        val _ = accepted.incrementAndGet()
                                    },
                                    onFail,
                                    it,
                                    clock = clock,
                                    history = history,
                                )
                            ConversationActionCardStores(bankingActions = m)
                        }
                    jobs += checkNotNull(cards.viewModelScope.coroutineContext[Job])
                    store.put("cards", cards)
                    return Env(api, checkNotNull(cards.bankingActions), accepted, ::makeEnv)
                }
                try {
                    if (status != null) api.status = status
                    val env = makeEnv()
                    if (activate != null) env.activateAndAwait(activate)
                    env.block()
                } finally {
                    store.clear()
                }
            }
        } finally {
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun continueRejectsAnActiveResponseWhoseDeadlineHasPassed() {
        var now = Instant.parse("2026-12-01T00:00:00Z")
        val base = granted()
        bankingTest(
            base.copy(grant = base.grant!!.copy(expiresAt = (now + 30.seconds).toString())),
            clock = testClock { now },
        ) {
            assertTrue(st().matches(bankingRequest))
            now += 30.seconds
            cont()
            assertTrue(st().grantExpired)
            assertFalse(st().matches(bankingRequest))
            assertEquals(Idle, followup())
            assertTrue(api.composer.inputs.isEmpty())
        }
    }

    @Test
    fun rejectedSaveRemainsEditableAndTheNextExplicitSaveIsANewAttempt() = bankingTest {
        for (code in listOf(400, 409, 502)) {
            api.mutationStatus = code
            save()
            assertTrue("status $code", st().writeFailed)
        }
        api.mutationStatus = 200
        save()
        assertTrue(st().matches(bankingRequest))
        assertFalse(st().writeFailed)
        assertEquals(4, count("POST"))
    }

    @Test
    fun savesAndRevokesUseCanonicalStatusAndDistinctFollowupIdsOnceAcrossRecreation() {
        val history = MutableStateFlow(ConversationUiState())
        bankingTest(history = history) {
            save()
            assertTrue(st().matches(bankingRequest))
            assertEquals(
                "POST",
                api.requests.single { it.path == "/api/banking/workspace/grant" }.method,
            )
            model.continueRequest(key, bankingRequest)
            model.continueRequest(key, bankingRequest)
            awaitState { it.continuations[key.clientEventId] == Sent }
            assertEquals(1, api.composer.inputs.size)
            assertEquals(key.sortEventId, sortEventId())
            assertNotEquals(key.clientEventId, key.sortEventId)

            history.value =
                historyWithInput(bankingRequest.threadId, key.clientEventId, FollowupDelivery.Sent)
            val next = recreate()
            next.model.activate(key)
            val _ =
                next.model.observe(key, bankingRequest).first {
                    it.followup == Sent && !it.workspace.reading
                }
            next.model.continueRequest(key, bankingRequest)
            assertEquals(1, api.composer.inputs.size)
            assertEquals(1, accepted.get())
            next.revoke()
            assertNull(next.st().activeGrant)
            assertFalse(next.st().writeFailed)
        }
    }

    @Test
    fun failedRevokeAndConnectReportWriteFailedAndRemainRetryable() {
        bankingTest(granted()) {
            api.mutationStatus = 502
            revoke()
            assertTrue(st().writeFailed)
            assertEquals(api.status.grant, st().activeGrant)
            assertEquals(1, count("POST"))
            api.mutationStatus = 200
            revoke()
            assertNull(st().activeGrant)
            assertFalse(st().writeFailed)
            assertEquals(2, count("POST"))
        }
        bankingTest(bankingStatusFixture(connected = false)) {
            api.mutationStatus = 503
            model.startConnect(key)
            awaitIdle()
            assertTrue(st().writeFailed)
            assertFalse(st().pendingConnection)
            assertEquals(1, count("POST"))
            api.mutationStatus = 200
            val _ = consumeConnect()
            awaitIdle()
            assertEquals(2, count("POST"))
        }
    }

    @Test
    fun featureDisabledIsLocalWhileAuthenticationLossRetiresSensitiveContent() {
        val errors = mutableListOf<ApiFailure>()
        bankingTest(onFail = { errors += it }) {
            api.readStatus = 403
            model.refresh()
            awaitState { it.disabled }
            assertTrue(errors.isEmpty())
            assertNull(st().status)
            api.readStatus = 200
            refresh { it.status != null }
            api.readStatus = 401
            model.refresh()
            awaitState { it.failed }
            assertNull(st().status)
            assertEquals(1, errors.size)
        }
    }

    @Test
    fun connectsConsumeOneValidatedUrlAndRejectRepairAccounts() {
        val broken = bankingStatusFixture(repair = true)
        val initial = bankingStatusFixture()
        val healthy = broken.connection!!.accounts.map { it.copy(repairRequired = false) }
        bankingTest(initial.copy(connection = initial.connection!!.copy(accounts = healthy))) {
            api.status = broken
            refresh { it.status == broken }
            save(setOf(BANK_REPAIR_ACCOUNT))
            assertEquals(0, count("POST"))
            assertNull(model.consumeConnectLaunch(consumeConnect("institution-login")))
            awaitIdle()
            assertTrue(
                api.requests
                    .single { it.method == "POST" }
                    .body
                    .clone()
                    .readUtf8()
                    .contains("\"fix\""),
            )
        }
    }

    @Test
    fun failedFollowupRemainsRetryableWithSameIdempotentId() =
        bankingTest(granted()) {
            val original = api.composer.chats.commandResponse
            api.failFollowupWithUnavailable()
            cont()
            assertEquals(Failed, st().continuations[key.clientEventId])
            assertFalse(st().writeFailed)
            assertFalse(st().failed)
            assertEquals(0, accepted.get())

            api.composer.chats.commandResponse = original
            model.continueRequest(key, bankingRequest)
            awaitFollowup(Sent)
            assertEquals(1, accepted.get())
            assertEquals(setOf(key.clientEventId), api.composer.inputs.keys)
            assertEquals(key.sortEventId, sortEventId())
        }

    @Test
    fun disabledOrUnauthenticatedWritesStopFollowupReadsAnd429DoesNotLock() {
        val errors = mutableListOf<ApiFailure>()
        bankingTest(onFail = { errors += it }) {
            val readsBefore = count("GET")
            api.mutationStatus = 429
            save()
            assertTrue(st().writeFailed)

            api.mutationStatus = 403
            val before403 = count("GET")
            save()
            assertTrue(st().disabled)
            assertTrue(errors.isEmpty())
            assertEquals(before403, count("GET"))

            api.readStatus = 200
            refresh { it.status != null }
            api.mutationStatus = 401
            val before401 = count("GET")
            save()
            assertEquals(1, errors.size)
            assertEquals(before401, count("GET"))
            assertTrue(readsBefore >= 1)
        }
    }

    @Test
    fun grantCountExcludesRepairAccountsAndRequiresMatchingPurpose() {
        val base = bankingStatusFixture(granted = true, repair = true)
        bankingTest(
            base.copy(
                grant = base.grant!!.copy(accountIds = listOf(BANK_ACCOUNT, BANK_REPAIR_ACCOUNT)),
            ),
        ) {
            assertFalse(st().disabled)
            assertEquals(setOf(BANK_ACCOUNT), st().activeGrantAccountIds)
            assertTrue(st().matches(bankingRequest))
            assertFalse(st().matches(bankingRequest.copy(reason = "Review tax records")))
        }
    }

    @Test
    fun successfulWritesSkipDuplicateReadsAndLaterRefreshClearsWriteFailed() {
        val changes = MutableSharedFlow<ChatChanges>()
        bankingTest(changes = changes) {
            val readsAfterInit = count("GET")
            save()
            assertTrue(st().matches(bankingRequest))
            assertEquals(readsAfterInit, count("GET"))
            api.mutationStatus = 400
            save()
            assertTrue(st().writeFailed)
            api.mutationStatus = 200
            changes.emit(ChatChanges(bankingAccess = true))
            awaitState { !it.writeFailed && !it.reading }
            assertFalse(st().writeFailed)
        }
    }

    @Test
    fun failedFollowupClearsWhenGrantChangesOrExpiresWhilePreservingReceipts() {
        var now = Clock.System.now()
        val other = cardKey("other-message")
        bankingTest(granted(), clock = testClock { now }, activate = null) {
            fun assertFollowups(expectedKey: FollowupState) {
                assertEquals(expectedKey, followup(key))
                assertEquals(Sent, followup(other))
            }
            model.activate(key)
            model.activate(other)
            awaitState { !it.reading && it.status != null }
            model.continueRequest(other, bankingRequest)
            awaitFollowup(Sent, other)

            api.failFollowupWithUnavailable()
            cont()
            assertFollowups(Failed)

            val refreshRead = CompletableDeferred<Unit>()
            api.beforeRead = { refreshRead.complete(Unit) }
            model.refresh()
            refreshRead.await()
            awaitState { !it.reading }
            api.beforeRead = {}
            assertFollowups(Failed)

            api.mutationStatus = 400
            save(duration = SaveBankingGrantRequestDuration.VALUE_1H)
            assertTrue(st().writeFailed)
            api.mutationStatus = 200
            save(duration = SaveBankingGrantRequestDuration.VALUE_1H)
            assertFalse(st().writeFailed)
            assertFollowups(Idle)

            cont()
            assertEquals(Failed, followup())
            now = Instant.parse(checkNotNull(st().activeGrant?.expiresAt))
            cont()
            assertTrue(st().grantExpired)
            assertFollowups(Idle)

            api.status = granted()
            now = Clock.System.now()
            refresh { it.matches(bankingRequest) }
            cont()
            assertEquals(Failed, followup())
            api.status =
                api.status.copy(
                    grant =
                        api.status.grant!!.copy(status = BankingWorkspaceStatusGrantStatus.EXPIRED),
                )
            refresh { it.grantExpired }
            assertFollowups(Idle)
        }
    }

    @Test
    fun failedFollowupWithRecordedReceiptPersistsRevocationAcrossHistorySwitch() {
        val history = MutableStateFlow(ConversationUiState())
        bankingTest(granted(), history = history) {
            val gate = Gate()
            try {
                val prev = api.composer.chats.commandResponse
                api.composer.chats.commandResponse = { req ->
                    if (req.method == "POST" && req.requestUrl?.encodedPath == "/api/chat/events") {
                        gate.hold()
                        jsonResponse(
                                """{"error":{"code":"SERVICE_UNAVAILABLE","message":"Down"}}""",
                            )
                            .setResponseCode(503)
                    } else prev(req)
                }
                model.continueRequest(key, bankingRequest)
                gate.entered.await()
                history.value =
                    historyWithInput(
                        bankingRequest.threadId,
                        key.clientEventId,
                        FollowupDelivery.Revoked,
                    )
                gate.release.countDown()
                awaitIdle()

                history.value = ConversationUiState()
                model.deactivate(key)
                activateAndAwait(cardKey("other-card"))
                assertEquals(Revoked, st().continuations[key.clientEventId])
                assertEquals(Revoked, followup())
            } finally {
                gate.release.countDown()
            }
        }
    }

    @Test
    fun offscreenContinuationFailuresAndReceiptsSurviveOtherCardsWithinRetentionBound() {
        val sentKey = cardKey("sent-card")
        val failedKey = cardKey("failed-card")
        bankingTest(granted(), activate = sentKey) {
            model.continueRequest(sentKey, bankingRequest)
            awaitFollowup(Sent, sentKey)
            api.failFollowupWithUnavailable()
            model.activate(failedKey)
            model.continueRequest(failedKey, bankingRequest)
            awaitFollowup(Failed, failedKey)

            model.deactivate(sentKey)
            model.deactivate(failedKey)
            activateAndAwait(cardKey("other-card"))
            assertEquals(Sent, followup(sentKey))
            assertEquals(Failed, followup(failedKey))

            val overflow =
                (1..ConversationCardTracker.DEFAULT_MAX_RETAINED).map { cardKey("overflow-$it") }
            for (card in overflow) cont(card)
            assertNull(st().continuations[sentKey.clientEventId])
            assertNull(st().continuations[failedKey.clientEventId])
            assertEquals(ConversationCardTracker.DEFAULT_MAX_RETAINED, st().continuations.size)
            assertEquals(Failed, st().continuations[overflow.last().clientEventId])
        }
    }

    @Test
    fun activeWriteAndFailedWriteDistinguishSaveConnectAndRevoke() =
        bankingTest(bankingStatusFixture(connected = false)) {
            fun assertFailedWrite(write: BankingWrite) {
                assertNull(st().activeWrite)
                assertEquals(write, st().failedWrite)
            }
            val gate = Gate()
            api.mutationStatus = 503
            api.beforeWrite = gate::hold
            try {
                model.startConnect(key)
                gate.entered.await()
                assertEquals(Connect, st().activeWrite)
                assertTrue(st().busy)
            } finally {
                gate.release.countDown()
            }
            awaitIdle()
            assertFailedWrite(Connect)

            api.beforeWrite = {}
            api.status = bankingStatusFixture(connected = true)
            refresh { it.status?.connection != null }
            api.mutationStatus = 400
            save()
            assertFailedWrite(Save)

            api.status = granted()
            refresh { it.activeGrant != null }
            api.mutationStatus = 502
            revoke()
            assertFailedWrite(Revoke)
        }

    @Test
    fun revokeConfirmationHoistsInEditorAndClearsOnDismissChangeReplacementOrExpiry() {
        var now = Clock.System.now()
        bankingTest(granted(), clock = testClock { now }) {
            fun confirming() = st().editor?.confirmingRevoke
            fun openAndBegin(g: BankingWorkspaceStatusGrant) {
                assertTrue(model.openEditor(key, bankingRequest))
                model.beginRevoke(key, g)
                assertEquals(g, confirming())
            }
            val grant = checkNotNull(st().activeGrant)
            assertTrue(model.openEditor(key, bankingRequest))
            assertNull(confirming())
            model.beginRevoke(key, grant)
            assertEquals(grant, confirming())
            model.dismissRevoke(key)
            assertNull(confirming())
            model.beginRevoke(key, grant)
            model.beginChange(key, grant)
            assertNull(confirming())

            // Server grant replacement clears confirmingRevoke on refresh.
            model.closeEditor(key)
            openAndBegin(grant)
            val replaced = grant.copy(purpose = "Review tax records")
            api.status = api.status.copy(grant = replaced)
            refresh { it.activeGrant == replaced }
            assertNull(confirming())

            // Deadline expiry clears confirmingRevoke and blocks confirmRevoke from posting.
            api.status = granted()
            model.closeEditor(key)
            refresh { it.matches(bankingRequest) }
            val expiring = checkNotNull(st().activeGrant)
            openAndBegin(expiring)
            now = Instant.parse(checkNotNull(expiring.expiresAt))
            model.confirmRevoke(key, expiring)
            assertNull(confirming())
            assertTrue(st().grantExpired)
            assertEquals(0, count("POST"))
        }
    }
}
