package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.*
import ai.okou.android.jsonResponse
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BankingActionModelTest {
    private val jobs = mutableListOf<Job>()

    private fun createModel(
        store: ViewModelStore,
        api: BankingApiFixture,
        changes: Flow<ChatChanges> = emptyFlow(),
        clock: Clock = Clock.System,
        history: StateFlow<ConversationUiState>? = null,
        onAccepted: (String) -> Unit = {},
        onSessionFailure: (ApiFailure) -> Unit = { throw it },
    ): BankingActionModel {
        val cards =
            ConversationActionCards.forTesting(changes) { scope ->
                ConversationActionCardStores(
                    bankingActions =
                        BankingActionModel(
                            api.service,
                            api.composer.service,
                            onAccepted,
                            onSessionFailure,
                            scope,
                            clock = clock,
                            history = history,
                        ),
                )
            }
        jobs += checkNotNull(cards.viewModelScope.coroutineContext[Job])
        store.put("cards", cards)
        return checkNotNull(cards.bankingActions)
    }

    private val key = BankingCardKey.forCard(bankingRequest, "message", bankingBlock.originalUrl)

    @Test
    fun continueRejectsAnActiveResponseWhoseDeadlineHasPassed() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        var now = Instant.parse("2026-12-01T00:00:00Z")
        val clock =
            object : Clock {
                override fun now() = now
            }
        try {
            BankingApiFixture().use { api ->
                val base = bankingStatusFixture(granted = true)
                api.status =
                    base.copy(grant = base.grant!!.copy(expiresAt = (now + 30.seconds).toString()))
                val model = createModel(store, api, clock = clock)
                model.activate(key)
                model.state.first { !it.reading }
                assertTrue(model.state.value.matches(bankingRequest))
                now += 30.seconds
                model.continueRequest(key, bankingRequest)
                model.state.first { !it.busy }
                assertTrue(model.state.value.grantExpired)
                assertFalse(model.state.value.matches(bankingRequest))
                assertEquals(
                    FollowupState.Idle,
                    model.currentCard(key, bankingRequest).followup,
                )
                assertTrue(api.composer.inputs.isEmpty())
            }
        } finally {
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun rejectedSaveRemainsEditableAndTheNextExplicitSaveIsANewAttempt() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            BankingApiFixture().use { api ->
                val model = createModel(store, api)
                model.activate(key)
                model.state.first { !it.reading }
                for (status in listOf(400, 409, 502)) {
                    api.mutationStatus = status
                    model.saveGrant(
                        bankingRequest,
                        setOf(BANK_ACCOUNT),
                        SaveBankingGrantRequestDuration.VALUE_7D,
                    )
                    model.state.first { !it.busy }
                    assertTrue(model.state.value.writeFailed)
                }
                api.mutationStatus = 200
                model.saveGrant(
                    bankingRequest,
                    setOf(BANK_ACCOUNT),
                    SaveBankingGrantRequestDuration.VALUE_7D,
                )
                model.state.first { !it.busy }
                assertTrue(model.state.value.matches(bankingRequest))
                assertFalse(model.state.value.writeFailed)
                assertEquals(4, api.requests.count { it.method == "POST" })
                store.clear()
            }
        } finally {
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun savesAndRevokesUseCanonicalStatusAndDistinctFollowupIdsOnceAcrossRecreation() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            BankingApiFixture().use { api ->
                val accepted = AtomicInteger()
                val history = MutableStateFlow(ConversationUiState())
                fun model() =
                    createModel(
                        store,
                        api,
                        history = history,
                        onAccepted = { accepted.incrementAndGet() },
                    )
                val model = model()
                model.activate(key)
                model.state.first { !it.reading }
                model.saveGrant(
                    bankingRequest,
                    setOf(BANK_ACCOUNT),
                    SaveBankingGrantRequestDuration.VALUE_7D,
                )
                model.state.first { !it.busy && it.matches(bankingRequest) }
                assertEquals(
                    "POST",
                    api.requests.single { it.path == "/api/banking/workspace/grant" }.method,
                )
                model.continueRequest(key, bankingRequest)
                model.continueRequest(key, bankingRequest)
                model.state.first {
                    it.continuations[key.clientEventId] == FollowupState.Sent
                }
                assertEquals(1, api.composer.inputs.size)
                val input = api.composer.inputs.getValue(key.clientEventId)
                assertEquals(
                    key.sortEventId,
                    input.getValue("chatThreadSortEventId").toString().trim('"'),
                )
                assertNotEquals(key.clientEventId, key.sortEventId)
                history.value =
                    historyWithInput(
                        bankingRequest.threadId,
                        key.clientEventId,
                        FollowupDelivery.Sent,
                    )
                val recreated = model()
                recreated.activate(key)
                recreated.observe(key, bankingRequest).first {
                    it.followup == FollowupState.Sent && !it.workspace.reading
                }
                recreated.continueRequest(key, bankingRequest)
                assertEquals(1, api.composer.inputs.size)
                assertEquals(1, accepted.get())
                recreated.revokeGrant(checkNotNull(recreated.state.value.activeGrant))
                recreated.state.first { !it.busy && it.activeGrant == null }
                assertFalse(recreated.state.value.writeFailed)
                store.clear()
            }
        } finally {
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun failedRevokeAndConnectReportWriteFailedAndRemainRetryable() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            BankingApiFixture().use { api ->
                api.status = bankingStatusFixture(granted = true)
                api.mutationStatus = 502
                val model = createModel(store, api)
                model.activate(key)
                val grant = checkNotNull(model.state.first { !it.reading }.activeGrant)
                model.revokeGrant(grant)
                model.state.first { !it.busy }
                assertTrue(model.state.value.writeFailed)
                assertEquals(api.status.grant, model.state.value.activeGrant)
                assertEquals(1, api.requests.count { it.method == "POST" })

                api.mutationStatus = 200
                model.revokeGrant(checkNotNull(model.state.value.activeGrant))
                model.state.first { !it.busy }
                assertNull(model.state.value.activeGrant)
                assertFalse(model.state.value.writeFailed)
                assertEquals(2, api.requests.count { it.method == "POST" })
                store.clear()
            }
            BankingApiFixture().use { api ->
                api.status = bankingStatusFixture(connected = false)
                api.mutationStatus = 503
                val model = createModel(store, api)
                model.activate(key)
                model.state.first { !it.reading }
                model.startConnect(key)
                model.state.first { !it.busy }
                assertTrue(model.state.value.writeFailed)
                assertFalse(model.state.value.pendingConnection)
                assertEquals(1, api.requests.count { it.method == "POST" })

                api.mutationStatus = 200
                model.startConnect(key)
                val launch = model.state.first { it.connectLaunch != null }.connectLaunch!!
                assertEquals(
                    "https://connect.finicity.com/fixture",
                    model.consumeConnectLaunch(launch.sessionId)?.url.toString(),
                )
                model.state.first { !it.busy }
                assertEquals(2, api.requests.count { it.method == "POST" })
                store.clear()
            }
        } finally {
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun featureDisabledIsLocalWhileAuthenticationLossRetiresSensitiveContent() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            BankingApiFixture().use { api ->
                val errors = mutableListOf<ApiFailure>()
                val model = createModel(store, api, onSessionFailure = errors::add)
                model.activate(key)
                model.state.first { !it.reading }
                api.readStatus = 403
                model.refresh()
                model.state.first { it.disabled }
                assertTrue(errors.isEmpty())
                assertNull(model.state.value.status)
                api.readStatus = 200
                model.refresh()
                model.state.first { !it.reading && it.status != null }
                api.readStatus = 401
                model.refresh()
                model.state.first { it.failed }
                assertNull(model.state.value.status)
                assertEquals(1, errors.size)
                store.clear()
            }
        } finally {
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun connectsConsumeOneValidatedUrlAndRejectRepairAccounts() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            BankingApiFixture().use { api ->
                val broken = bankingStatusFixture(repair = true)
                val accounts = broken.connection!!.accounts.map { it.copy(repairRequired = false) }
                api.status =
                    api.status.copy(connection = api.status.connection!!.copy(accounts = accounts))
                val model = createModel(store, api)
                model.activate(key)
                model.state.first { !it.reading }
                api.status = broken
                model.refresh()
                model.state.first { !it.reading && it.status == broken }
                model.saveGrant(
                    bankingRequest,
                    setOf(BANK_REPAIR_ACCOUNT),
                    SaveBankingGrantRequestDuration.VALUE_7D,
                )
                model.state.first { !it.busy }
                assertTrue(api.requests.none { it.method == "POST" })
                model.startConnect(key, "institution-login")
                val launch = model.state.first { it.connectLaunch != null }.connectLaunch!!
                assertEquals(
                    "https://connect.finicity.com/fixture",
                    model.consumeConnectLaunch(launch.sessionId)?.url.toString(),
                )
                assertNull(model.consumeConnectLaunch(launch.sessionId))
                model.state.first { !it.busy }
                assertTrue(
                    api.requests
                        .single { it.method == "POST" }
                        .body
                        .clone()
                        .readUtf8()
                        .contains("\"fix\""),
                )
                store.clear()
            }
        } finally {
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun failedFollowupRemainsRetryableWithSameIdempotentId() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            BankingApiFixture().use { api ->
                api.status = bankingStatusFixture(granted = true)
                val originalHandler = api.composer.chats.commandResponse
                api.failFollowupWithUnavailable()
                val accepted = AtomicInteger()
                val model = createModel(store, api, onAccepted = { accepted.incrementAndGet() })
                model.activate(key)
                model.state.first { !it.reading }
                model.continueRequest(key, bankingRequest)
                model.state.first { !it.busy }
                assertEquals(
                    FollowupState.Failed,
                    model.state.value.continuations[key.clientEventId],
                )
                assertFalse(model.state.value.writeFailed)
                assertFalse(model.state.value.failed)
                assertEquals(0, accepted.get())

                api.composer.chats.commandResponse = originalHandler
                model.continueRequest(key, bankingRequest)
                model.state.first {
                    it.continuations[key.clientEventId] == FollowupState.Sent && !it.busy
                }
                assertEquals(1, accepted.get())
                assertEquals(setOf(key.clientEventId), api.composer.inputs.keys)
                assertEquals(
                    key.sortEventId,
                    api.composer.inputs
                        .getValue(key.clientEventId)
                        .getValue("chatThreadSortEventId")
                        .toString()
                        .trim('"'),
                )
                store.clear()
            }
        } finally {
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun disabledOrUnauthenticatedWritesStopFollowupReadsAnd429DoesNotLock() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            BankingApiFixture().use { api ->
                val sessionErrors = mutableListOf<ApiFailure>()
                val model = createModel(store, api, onSessionFailure = sessionErrors::add)
                model.activate(key)
                model.state.first { !it.reading }
                val readsBefore = api.requests.count { it.method == "GET" }

                api.mutationStatus = 429
                model.saveGrant(
                    bankingRequest,
                    setOf(BANK_ACCOUNT),
                    SaveBankingGrantRequestDuration.VALUE_7D,
                )
                model.state.first { !it.busy }
                assertTrue(model.state.value.writeFailed)

                api.mutationStatus = 403
                val readsBefore403 = api.requests.count { it.method == "GET" }
                model.saveGrant(
                    bankingRequest,
                    setOf(BANK_ACCOUNT),
                    SaveBankingGrantRequestDuration.VALUE_7D,
                )
                model.state.first { !it.busy }
                assertTrue(model.state.value.disabled)
                assertTrue(sessionErrors.isEmpty())
                assertEquals(readsBefore403, api.requests.count { it.method == "GET" })

                api.readStatus = 200
                model.refresh()
                model.state.first { !it.reading && it.status != null }
                api.mutationStatus = 401
                val readsBefore401 = api.requests.count { it.method == "GET" }
                model.saveGrant(
                    bankingRequest,
                    setOf(BANK_ACCOUNT),
                    SaveBankingGrantRequestDuration.VALUE_7D,
                )
                model.state.first { !it.busy }
                assertEquals(1, sessionErrors.size)
                assertEquals(readsBefore401, api.requests.count { it.method == "GET" })
                assertTrue(readsBefore >= 1)
                store.clear()
            }
        } finally {
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun grantCountExcludesRepairAccountsAndRequiresMatchingPurpose() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            BankingApiFixture().use { api ->
                val base = bankingStatusFixture(granted = true, repair = true)
                api.status =
                    base.copy(
                        grant =
                            base.grant!!.copy(
                                accountIds = listOf(BANK_ACCOUNT, BANK_REPAIR_ACCOUNT),
                            ),
                    )
                val model = createModel(store, api)
                model.activate(key)
                model.state.first { !it.reading }
                assertFalse(model.state.value.disabled)
                assertEquals(setOf(BANK_ACCOUNT), model.state.value.activeGrantAccountIds)
                assertTrue(model.state.value.matches(bankingRequest))
                assertFalse(
                    model.state.value.matches(bankingRequest.copy(reason = "Review tax records")),
                )
                store.clear()
            }
        } finally {
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun successfulWritesSkipDuplicateReadsAndLaterRefreshClearsWriteFailed() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            BankingApiFixture().use { api ->
                val changes = MutableSharedFlow<ChatChanges>()
                val model = createModel(store, api, changes)
                model.activate(key)
                model.state.first { !it.reading }
                val readsAfterInit = api.requests.count { it.method == "GET" }

                model.saveGrant(
                    bankingRequest,
                    setOf(BANK_ACCOUNT),
                    SaveBankingGrantRequestDuration.VALUE_7D,
                )
                model.state.first { !it.busy && it.matches(bankingRequest) }
                assertEquals(readsAfterInit, api.requests.count { it.method == "GET" })

                api.mutationStatus = 400
                model.saveGrant(
                    bankingRequest,
                    setOf(BANK_ACCOUNT),
                    SaveBankingGrantRequestDuration.VALUE_7D,
                )
                model.state.first { !it.busy }
                assertTrue(model.state.value.writeFailed)

                api.mutationStatus = 200
                changes.emit(ChatChanges(bankingAccess = true))
                model.state.first { !it.writeFailed && !it.reading }
                assertFalse(model.state.value.writeFailed)
                store.clear()
            }
        } finally {
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun failedFollowupClearsWhenGrantChangesOrExpiresWhilePreservingReceipts() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        var now = Clock.System.now()
        val clock =
            object : Clock {
                override fun now() = now
            }
        val other =
            BankingCardKey.forCard(bankingRequest, "other-message", bankingBlock.originalUrl)
        try {
            BankingApiFixture().use { api ->
                api.status = bankingStatusFixture(granted = true)
                val model = createModel(store, api, clock = clock)
                model.activate(key)
                model.activate(other)
                model.state.first { !it.reading && it.status != null }

                model.continueRequest(other, bankingRequest)
                model.state.first {
                    it.continuations[other.clientEventId] == FollowupState.Sent && !it.busy
                }

                api.failFollowupWithUnavailable()
                model.continueRequest(key, bankingRequest)
                model.state.first { !it.busy }
                assertEquals(FollowupState.Failed, model.currentCard(key, bankingRequest).followup)
                assertEquals(FollowupState.Sent, model.currentCard(other, bankingRequest).followup)

                val refreshRead = CompletableDeferred<Unit>()
                api.beforeRead = { refreshRead.complete(Unit) }
                model.refresh()
                refreshRead.await()
                model.state.first { !it.reading }
                api.beforeRead = {}
                assertEquals(FollowupState.Failed, model.currentCard(key, bankingRequest).followup)
                assertEquals(FollowupState.Sent, model.currentCard(other, bankingRequest).followup)

                api.mutationStatus = 400
                model.saveGrant(
                    bankingRequest,
                    setOf(BANK_ACCOUNT),
                    SaveBankingGrantRequestDuration.VALUE_1H,
                )
                model.state.first { !it.busy }
                assertTrue(model.state.value.writeFailed)

                api.mutationStatus = 200
                model.saveGrant(
                    bankingRequest,
                    setOf(BANK_ACCOUNT),
                    SaveBankingGrantRequestDuration.VALUE_1H,
                )
                model.state.first { !it.busy }
                assertFalse(model.state.value.writeFailed)
                assertEquals(FollowupState.Idle, model.currentCard(key, bankingRequest).followup)
                assertEquals(FollowupState.Sent, model.currentCard(other, bankingRequest).followup)

                model.continueRequest(key, bankingRequest)
                model.state.first { !it.busy }
                assertEquals(FollowupState.Failed, model.currentCard(key, bankingRequest).followup)

                now = Instant.parse(checkNotNull(model.state.value.activeGrant?.expiresAt))
                model.continueRequest(key, bankingRequest)
                model.state.first { !it.busy }
                assertTrue(model.state.value.grantExpired)
                assertEquals(FollowupState.Idle, model.currentCard(key, bankingRequest).followup)
                assertEquals(FollowupState.Sent, model.currentCard(other, bankingRequest).followup)

                api.status = bankingStatusFixture(granted = true)
                now = Clock.System.now()
                model.refresh()
                model.state.first { !it.reading && it.matches(bankingRequest) }
                model.continueRequest(key, bankingRequest)
                model.state.first { !it.busy }
                assertEquals(FollowupState.Failed, model.currentCard(key, bankingRequest).followup)

                api.status =
                    api.status.copy(
                        grant =
                            api.status.grant!!.copy(
                                status = BankingWorkspaceStatusGrantStatus.EXPIRED,
                            ),
                    )
                model.refresh()
                model.state.first { !it.reading && it.grantExpired }
                assertEquals(FollowupState.Idle, model.currentCard(key, bankingRequest).followup)
                assertEquals(FollowupState.Sent, model.currentCard(other, bankingRequest).followup)
                store.clear()
            }
        } finally {
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun failedFollowupWithRecordedReceiptPersistsRevocationAcrossHistorySwitch() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val history = MutableStateFlow(ConversationUiState())
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        try {
            BankingApiFixture().use { api ->
                api.status = bankingStatusFixture(granted = true)
                val previous = api.composer.chats.commandResponse
                api.composer.chats.commandResponse = { request ->
                    if (
                        request.method == "POST" &&
                            request.requestUrl?.encodedPath == "/api/chat/events"
                    ) {
                        entered.complete(Unit)
                        check(release.await(5, TimeUnit.SECONDS))
                        jsonResponse(
                                """{"error":{"code":"SERVICE_UNAVAILABLE","message":"Down"}}""",
                            )
                            .setResponseCode(503)
                    } else {
                        previous(request)
                    }
                }
                val model = createModel(store, api, history = history)
                model.activate(key)
                model.state.first { !it.reading && it.status != null }
                model.continueRequest(key, bankingRequest)
                entered.await()
                history.value =
                    historyWithInput(
                        bankingRequest.threadId,
                        key.clientEventId,
                        FollowupDelivery.Revoked,
                    )
                release.countDown()
                model.state.first { !it.busy }

                history.value = ConversationUiState()
                val other =
                    BankingCardKey.forCard(bankingRequest, "other-card", bankingBlock.originalUrl)
                model.deactivate(key)
                model.activate(other)
                model.state.first { !it.reading }
                assertEquals(
                    FollowupState.Revoked,
                    model.state.value.continuations[key.clientEventId],
                )
                assertEquals(
                    FollowupState.Revoked,
                    model.currentCard(key, bankingRequest).followup,
                )
                store.clear()
            }
        } finally {
            release.countDown()
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun offscreenContinuationFailuresAndReceiptsSurviveOtherCardsWithinRetentionBound() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            BankingApiFixture().use { api ->
                api.status = bankingStatusFixture(granted = true)
                val model = createModel(store, api)
                val sentKey =
                    BankingCardKey.forCard(bankingRequest, "sent-card", bankingBlock.originalUrl)
                val failedKey =
                    BankingCardKey.forCard(bankingRequest, "failed-card", bankingBlock.originalUrl)
                val otherKey =
                    BankingCardKey.forCard(bankingRequest, "other-card", bankingBlock.originalUrl)

                model.activate(sentKey)
                model.state.first { !it.reading && it.status != null }
                model.continueRequest(sentKey, bankingRequest)
                model.state.first {
                    !it.busy && it.continuations[sentKey.clientEventId] == FollowupState.Sent
                }

                api.failFollowupWithUnavailable()
                model.activate(failedKey)
                model.continueRequest(failedKey, bankingRequest)
                model.state.first {
                    !it.busy && it.continuations[failedKey.clientEventId] == FollowupState.Failed
                }

                model.deactivate(sentKey)
                model.deactivate(failedKey)
                model.activate(otherKey)
                model.state.first { !it.reading }
                assertEquals(
                    FollowupState.Sent,
                    model.currentCard(sentKey, bankingRequest).followup,
                )
                assertEquals(
                    FollowupState.Failed,
                    model.currentCard(failedKey, bankingRequest).followup,
                )

                val overflow =
                    (1..ConversationCardTracker.DEFAULT_MAX_RETAINED).map { index ->
                        BankingCardKey.forCard(
                            bankingRequest,
                            "overflow-$index",
                            bankingBlock.originalUrl,
                        )
                    }
                for (card in overflow) {
                    model.continueRequest(card, bankingRequest)
                    model.state.first { !it.busy }
                }
                assertNull(model.state.value.continuations[sentKey.clientEventId])
                assertNull(model.state.value.continuations[failedKey.clientEventId])
                assertEquals(
                    ConversationCardTracker.DEFAULT_MAX_RETAINED,
                    model.state.value.continuations.size,
                )
                assertEquals(
                    FollowupState.Failed,
                    model.state.value.continuations[overflow.last().clientEventId],
                )
                store.clear()
            }
        } finally {
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun activeWriteAndFailedWriteDistinguishSaveConnectAndRevoke() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            BankingApiFixture().use { api ->
                api.status = bankingStatusFixture(connected = false)
                val model = createModel(store, api)
                model.activate(key)
                model.state.first { !it.reading && it.status != null }

                val connectEntered = CompletableDeferred<Unit>()
                val releaseConnect = CountDownLatch(1)
                api.mutationStatus = 503
                api.beforeWrite = {
                    connectEntered.complete(Unit)
                    assertTrue(releaseConnect.await(5, TimeUnit.SECONDS))
                }
                model.startConnect(key)
                connectEntered.await()
                assertEquals(BankingWrite.Connect, model.state.value.activeWrite)
                assertTrue(model.state.value.busy)
                releaseConnect.countDown()
                model.state.first { !it.busy }
                assertNull(model.state.value.activeWrite)
                assertEquals(BankingWrite.Connect, model.state.value.failedWrite)

                api.beforeWrite = {}
                api.status = bankingStatusFixture(connected = true)
                model.refresh()
                model.state.first { !it.reading && it.status?.connection != null }
                api.mutationStatus = 400
                model.saveGrant(
                    bankingRequest,
                    setOf(BANK_ACCOUNT),
                    SaveBankingGrantRequestDuration.VALUE_7D,
                )
                model.state.first { !it.busy }
                assertNull(model.state.value.activeWrite)
                assertEquals(BankingWrite.Save, model.state.value.failedWrite)

                api.status = bankingStatusFixture(granted = true)
                model.refresh()
                model.state.first { !it.reading && it.activeGrant != null }
                api.mutationStatus = 502
                model.revokeGrant(checkNotNull(model.state.value.activeGrant))
                model.state.first { !it.busy }
                assertNull(model.state.value.activeWrite)
                assertEquals(BankingWrite.Revoke, model.state.value.failedWrite)
                store.clear()
            }
        } finally {
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun revokeConfirmationHoistsInEditorAndClearsOnDismissChangeReplacementOrExpiry() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        var now = Clock.System.now()
        val clock =
            object : Clock {
                override fun now() = now
            }
        try {
            BankingApiFixture().use { api ->
                api.status = bankingStatusFixture(granted = true)
                val model = createModel(store, api, clock = clock)
                model.activate(key)
                model.state.first { !it.reading && it.activeGrant != null }
                val grant = checkNotNull(model.state.value.activeGrant)

                assertTrue(model.openEditor(key, bankingRequest))
                assertNull(model.state.value.editor?.confirmingRevoke)

                model.beginRevoke(key, grant)
                assertEquals(grant, model.state.value.editor?.confirmingRevoke)

                model.dismissRevoke(key)
                assertNull(model.state.value.editor?.confirmingRevoke)

                model.beginRevoke(key, grant)
                model.beginChange(key, grant)
                assertNull(model.state.value.editor?.confirmingRevoke)

                // Server grant replacement clears confirmingRevoke on refresh.
                model.closeEditor(key)
                assertTrue(model.openEditor(key, bankingRequest))
                model.beginRevoke(key, grant)
                assertEquals(grant, model.state.value.editor?.confirmingRevoke)
                val replaced = grant.copy(purpose = "Review tax records")
                api.status = api.status.copy(grant = replaced)
                model.refresh()
                model.state.first { !it.reading && it.activeGrant == replaced }
                assertNull(model.state.value.editor?.confirmingRevoke)

                // Deadline expiry clears confirmingRevoke and blocks confirmRevoke from posting.
                api.status = bankingStatusFixture(granted = true)
                model.closeEditor(key)
                model.refresh()
                model.state.first { !it.reading && it.matches(bankingRequest) }
                val expiringGrant = checkNotNull(model.state.value.activeGrant)
                assertTrue(model.openEditor(key, bankingRequest))
                model.beginRevoke(key, expiringGrant)
                assertEquals(expiringGrant, model.state.value.editor?.confirmingRevoke)

                now = Instant.parse(checkNotNull(expiringGrant.expiresAt))
                model.confirmRevoke(key, expiringGrant)
                assertNull(model.state.value.editor?.confirmingRevoke)
                assertTrue(model.state.value.grantExpired)
                assertTrue(api.requests.none { it.method == "POST" })
                store.clear()
            }
        } finally {
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }
}
