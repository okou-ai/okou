package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.*
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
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

    private fun track(store: ViewModelStore, model: BankingActionModel) {
        jobs += checkNotNull(model.viewModelScope.coroutineContext[Job])
        store.put("bank", model)
    }

    private val key = BankingCardKey.forCard(bankingRequest, "message", bankingBlock.originalUrl)

    @Test
    fun continueRejectsAnActiveResponseWhoseDeadlineHasPassed() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            BankingApiFixture().use { api ->
                api.status = bankingStatusFixture(granted = true)
                val model =
                    BankingActionModel(
                        api.service,
                        api.composer.service,
                        MutableSharedFlow(),
                        {},
                        { throw it },
                    )
                track(store, model)
                model.activate(key, bankingRequest)
                model.state.first { !it.reading }
                assertTrue(model.state.value.matches(bankingRequest))
                api.status =
                    api.status.copy(
                        grant = api.status.grant!!.copy(expiresAt = "2020-01-01T00:00:00Z"),
                    )
                model.continueRequest(key, bankingRequest)
                model.state.first { !it.busy }
                assertFalse(model.state.value.matches(bankingRequest))
                assertEquals(
                    FollowupState.Ready,
                    model.state.value.continuations[key.clientEventId],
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
    fun continueRechecksARevokedGrantInsteadOfTrustingTheDisplayedSnapshot() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            BankingApiFixture().use { api ->
                api.status = bankingStatusFixture(granted = true)
                val model =
                    BankingActionModel(
                        api.service,
                        api.composer.service,
                        MutableSharedFlow(),
                        {},
                        { throw it },
                    )
                track(store, model)
                model.activate(key, bankingRequest)
                model.state.first { !it.reading }
                api.status = api.status.copy(grant = null)
                model.continueRequest(key, bankingRequest)
                model.state.first { !it.busy }
                assertNull(model.state.value.activeGrant)
                assertEquals(
                    FollowupState.Ready,
                    model.state.value.continuations[key.clientEventId],
                )
                assertTrue(api.composer.inputs.isEmpty())
                store.clear()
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
                val model =
                    BankingActionModel(
                        api.service,
                        api.composer.service,
                        MutableSharedFlow(),
                        {},
                        { throw it },
                    )
                track(store, model)
                model.activate(key, bankingRequest)
                model.state.first { !it.reading }
                for (status in listOf(400, 409)) {
                    api.mutationStatus = status
                    model.saveGrant(
                        key,
                        bankingRequest,
                        setOf(model.state.value.choices.getValue(BANK_ACCOUNT)),
                        SaveBankingGrantRequestDuration.VALUE_7D,
                    )
                    model.state.first { !it.busy }
                    assertTrue(model.state.value.writeFailed)
                }
                api.mutationStatus = 200
                model.saveGrant(
                    key,
                    bankingRequest,
                    setOf(model.state.value.choices.getValue(BANK_ACCOUNT)),
                    SaveBankingGrantRequestDuration.VALUE_7D,
                )
                model.state.first { !it.busy }
                assertTrue(model.state.value.matches(bankingRequest))
                assertEquals(3, api.requests.count { it.method == "POST" })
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
                val changes = MutableSharedFlow<Unit>()
                fun model() =
                    BankingActionModel(
                            api.service,
                            api.composer.service,
                            changes,
                            { accepted.incrementAndGet() },
                            { throw it },
                        )
                        .also { track(store, it) }
                val model = model()
                model.activate(key, bankingRequest)
                model.state.first { !it.reading }
                model.saveGrant(
                    key,
                    bankingRequest,
                    setOf(model.state.value.choices.getValue(BANK_ACCOUNT)),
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
                val recreated = model()
                recreated.activate(key, bankingRequest)
                recreated.state.first {
                    it.continuations[key.clientEventId] == FollowupState.Sent
                }
                recreated.continueRequest(key, bankingRequest)
                assertEquals(1, api.composer.inputs.size)
                assertEquals(1, accepted.get())
                recreated.revokeGrant(key, checkNotNull(recreated.state.value.activeGrant))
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
    fun uncertainSaveReconcilesTheChangedGrantWithoutRepeatingPost() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            BankingApiFixture().use { api ->
                api.mutationStatus = 502
                api.applyBeforeFailure = true
                val model =
                    BankingActionModel(
                        api.service,
                        api.composer.service,
                        MutableSharedFlow(),
                        {},
                        { throw it },
                    )
                track(store, model)
                model.activate(key, bankingRequest)
                model.state.first { !it.reading }
                model.saveGrant(
                    key,
                    bankingRequest,
                    setOf(model.state.value.choices.getValue(BANK_ACCOUNT)),
                    SaveBankingGrantRequestDuration.VALUE_24H,
                )
                model.state.first { !it.busy }
                assertTrue(model.state.value.matches(bankingRequest))
                assertFalse(model.state.value.writeFailed)
                assertEquals(1, model.state.value.saveRevision)
                assertEquals(1, api.requests.count { it.method == "POST" })
                store.clear()
            }
        } finally {
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun ambiguousSaveReconcilesUnchangedGrantAndRemainsRetryable() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            BankingApiFixture().use { api ->
                val initial = bankingStatusFixture(granted = true)
                val connection = initial.connection!!
                val second = connection.accounts.first()
                val extra = second.copy(id = BANK_REPAIR_ACCOUNT, name = "Second checking")
                api.status =
                    initial.copy(
                        connection = connection.copy(accounts = connection.accounts + extra),
                        grant =
                            initial.grant!!.copy(
                                accountIds = listOf(BANK_ACCOUNT, BANK_REPAIR_ACCOUNT),
                            ),
                    )
                api.mutationStatus = 502
                val model =
                    BankingActionModel(
                        api.service,
                        api.composer.service,
                        MutableSharedFlow(),
                        {},
                        { throw it },
                    )
                track(store, model)
                model.activate(key, bankingRequest)
                model.state.first { !it.reading }
                // Reordered account IDs with the same deadline must not confirm an unapplied save.
                api.status =
                    api.status.copy(
                        grant =
                            api.status.grant!!.copy(
                                accountIds = listOf(BANK_REPAIR_ACCOUNT, BANK_ACCOUNT),
                            ),
                    )
                val selection =
                    setOf(
                        model.state.value.choices.getValue(BANK_ACCOUNT),
                        model.state.value.choices.getValue(BANK_REPAIR_ACCOUNT),
                    )
                model.saveGrant(
                    key,
                    bankingRequest,
                    selection,
                    SaveBankingGrantRequestDuration.VALUE_1H,
                )
                model.state.first { !it.busy }
                assertTrue(model.state.value.writeFailed)
                assertEquals(api.status.grant, model.state.value.activeGrant)
                assertEquals(0, model.state.value.saveRevision)
                assertEquals(1, api.requests.count { it.method == "POST" })

                api.readStatus = 400
                model.saveGrant(
                    key,
                    bankingRequest,
                    selection,
                    SaveBankingGrantRequestDuration.VALUE_1H,
                )
                model.state.first { !it.busy }
                assertTrue(model.state.value.failed)
                assertFalse(model.state.value.writeFailed)

                api.readStatus = 200
                api.mutationStatus = 200
                model.saveGrant(
                    key,
                    bankingRequest,
                    selection,
                    SaveBankingGrantRequestDuration.VALUE_1H,
                )
                model.state.first { !it.busy }
                assertEquals(1, model.state.value.saveRevision)
                assertFalse(model.state.value.writeFailed)
                assertEquals(3, api.requests.count { it.method == "POST" })
                store.clear()
            }
        } finally {
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun ambiguousRevokeReconcilesAppliedRevocationAndRetiresPriorChoices() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            BankingApiFixture().use { api ->
                api.status = bankingStatusFixture(granted = true)
                api.mutationStatus = 502
                api.applyBeforeFailure = true
                val model =
                    BankingActionModel(
                        api.service,
                        api.composer.service,
                        MutableSharedFlow(),
                        {},
                        { throw it },
                    )
                track(store, model)
                model.activate(key, bankingRequest)
                val before = model.state.first { !it.reading }
                val previous = before.choices.getValue(BANK_ACCOUNT)
                val grant = checkNotNull(before.activeGrant)
                model.revokeGrant(key, grant)
                model.state.first { !it.busy }
                assertNull(model.state.value.activeGrant)
                assertFalse(model.state.value.writeFailed)
                assertEquals(1, api.requests.count { it.method == "POST" })
                // A delayed confirmation from the previous editor cannot regrant access.
                model.saveGrant(
                    key,
                    bankingRequest,
                    setOf(previous),
                    SaveBankingGrantRequestDuration.VALUE_7D,
                )
                model.state.first { !it.busy }
                assertEquals(1, api.requests.count { it.method == "POST" })
                store.clear()
            }
        } finally {
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun ambiguousRevokeWithActiveGrantReportsWriteFailedAndRemainsRetryable() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            BankingApiFixture().use { api ->
                api.status = bankingStatusFixture(granted = true)
                api.mutationStatus = 502
                val model =
                    BankingActionModel(
                        api.service,
                        api.composer.service,
                        MutableSharedFlow(),
                        {},
                        { throw it },
                    )
                track(store, model)
                model.activate(key, bankingRequest)
                val grant = checkNotNull(model.state.first { !it.reading }.activeGrant)
                model.revokeGrant(key, grant)
                model.state.first { !it.busy }
                assertTrue(model.state.value.writeFailed)
                assertEquals(api.status.grant, model.state.value.activeGrant)
                assertEquals(1, api.requests.count { it.method == "POST" })

                api.mutationStatus = 200
                model.revokeGrant(key, checkNotNull(model.state.value.activeGrant))
                model.state.first { !it.busy }
                assertNull(model.state.value.activeGrant)
                assertFalse(model.state.value.writeFailed)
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
                val model =
                    BankingActionModel(
                        api.service,
                        api.composer.service,
                        MutableSharedFlow(),
                        {},
                        errors::add,
                    )
                track(store, model)
                model.activate(key, bankingRequest)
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
                val model =
                    BankingActionModel(
                        api.service,
                        api.composer.service,
                        MutableSharedFlow(),
                        {},
                        { throw it },
                    )
                track(store, model)
                model.activate(key, bankingRequest)
                val reviewed =
                    model.state.first { !it.reading }.choices.getValue(BANK_REPAIR_ACCOUNT)
                api.status = broken
                model.refresh()
                model.state.first { !it.reading && it.status == broken }
                model.saveGrant(
                    key,
                    bankingRequest,
                    setOf(reviewed),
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
    fun unconfirmedFollowupStaysCheckableAcrossPassiveChangesAndNotifiesWhenRecorded() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            BankingApiFixture().use { api ->
                api.status = bankingStatusFixture(granted = true)
                api.failFollowupWithUnavailable()
                val accepted = AtomicInteger()
                val changes = MutableSharedFlow<Unit>()
                val model =
                    BankingActionModel(
                        api.service,
                        api.composer.service,
                        changes,
                        { accepted.incrementAndGet() },
                        { throw it },
                    )
                track(store, model)
                model.activate(key, bankingRequest)
                model.state.first { !it.reading }
                model.continueRequest(key, bankingRequest)
                model.state.first { !it.busy }
                assertEquals(
                    FollowupState.Unconfirmed,
                    model.state.value.continuations[key.clientEventId],
                )
                val passiveRead = kotlinx.coroutines.CompletableDeferred<Unit>()
                api.beforeRead = { passiveRead.complete(Unit) }
                changes.emit(Unit)
                passiveRead.await()
                api.beforeRead = {}
                model.state.first { !it.reading }
                assertEquals(
                    FollowupState.Unconfirmed,
                    model.state.value.continuations[key.clientEventId],
                )
                model.refresh()
                model.state.first {
                    it.continuations[key.clientEventId] == FollowupState.Ready && !it.reading
                }
                model.continueRequest(key, bankingRequest)
                model.state.first { !it.busy }
                assertEquals(
                    FollowupState.Unconfirmed,
                    model.state.value.continuations[key.clientEventId],
                )
                api.composer.inputs[key.clientEventId] =
                    kotlinx.serialization.json.buildJsonObject {
                        put(
                            "threadId",
                            kotlinx.serialization.json.JsonPrimitive(bankingRequest.threadId),
                        )
                    }
                model.refresh()
                model.state.first {
                    it.continuations[key.clientEventId] == FollowupState.Sent && !it.reading
                }
                assertEquals(1, accepted.get())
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
                val model =
                    BankingActionModel(
                        api.service,
                        api.composer.service,
                        MutableSharedFlow(),
                        {},
                        sessionErrors::add,
                    )
                track(store, model)
                model.activate(key, bankingRequest)
                model.state.first { !it.reading }
                val readsBefore = api.requests.count { it.method == "GET" }

                api.mutationStatus = 429
                model.saveGrant(
                    key,
                    bankingRequest,
                    setOf(model.state.value.choices.getValue(BANK_ACCOUNT)),
                    SaveBankingGrantRequestDuration.VALUE_7D,
                )
                model.state.first { !it.busy }
                assertTrue(model.state.value.writeFailed)

                api.mutationStatus = 403
                val readsBefore403 = api.requests.count { it.method == "GET" }
                model.saveGrant(
                    key,
                    bankingRequest,
                    setOf(model.state.value.choices.getValue(BANK_ACCOUNT)),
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
                    key,
                    bankingRequest,
                    setOf(model.state.value.choices.getValue(BANK_ACCOUNT)),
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
    fun receiptForbiddenDoesNotDisableBankingAndGrantCountExcludesRepairAccounts() = runTest {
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
                val previousHandler = api.composer.chats.commandResponse
                api.composer.chats.commandResponse = { request ->
                    if (request.requestUrl?.encodedPath.orEmpty().contains("/inputs/"))
                        ai.okou.android
                            .jsonResponse(
                                """{"error":{"code":"FORBIDDEN","message":"Chat forbidden"}}""",
                            )
                            .setResponseCode(403)
                    else previousHandler(request)
                }
                val model =
                    BankingActionModel(
                        api.service,
                        api.composer.service,
                        MutableSharedFlow(),
                        {},
                        { throw it },
                    )
                track(store, model)
                model.activate(key, bankingRequest)
                model.state.first { !it.reading }
                assertFalse(model.state.value.disabled)
                assertTrue(model.state.value.failed)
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
                val changes = MutableSharedFlow<Unit>()
                val model =
                    BankingActionModel(
                        api.service,
                        api.composer.service,
                        changes,
                        {},
                        { throw it },
                    )
                track(store, model)
                model.activate(key, bankingRequest)
                model.state.first { !it.reading }
                val readsAfterInit = api.requests.count { it.method == "GET" }

                model.saveGrant(
                    key,
                    bankingRequest,
                    setOf(model.state.value.choices.getValue(BANK_ACCOUNT)),
                    SaveBankingGrantRequestDuration.VALUE_7D,
                )
                model.state.first { !it.busy && it.matches(bankingRequest) }
                assertEquals(readsAfterInit, api.requests.count { it.method == "GET" })

                api.mutationStatus = 400
                model.saveGrant(
                    key,
                    bankingRequest,
                    setOf(model.state.value.choices.getValue(BANK_ACCOUNT)),
                    SaveBankingGrantRequestDuration.VALUE_7D,
                )
                model.state.first { !it.busy }
                assertTrue(model.state.value.writeFailed)

                api.mutationStatus = 200
                changes.emit(Unit)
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
    fun receiptFailureKeepsReadingUntilAllVisibleCardsFinishAndPreservesWriteFailed() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val enteredSecond = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseSecond = java.util.concurrent.CountDownLatch(1)
        try {
            BankingApiFixture().use { api ->
                val secondKey =
                    BankingCardKey.forCard(bankingRequest, "message-2", bankingBlock.originalUrl)
                api.composer.inputs[secondKey.clientEventId] =
                    kotlinx.serialization.json.buildJsonObject {
                        put(
                            "threadId",
                            kotlinx.serialization.json.JsonPrimitive(bankingRequest.threadId),
                        )
                    }
                val previousHandler = api.composer.chats.commandResponse
                var gateSecond = false
                api.composer.chats.commandResponse = { request ->
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    when {
                        gateSecond && path.contains("/inputs/${key.clientEventId}/status") ->
                            ai.okou.android
                                .jsonResponse(
                                    """{"error":{"code":"FORBIDDEN","message":"Chat forbidden"}}""",
                                )
                                .setResponseCode(403)
                        gateSecond &&
                            path.contains("/inputs/${secondKey.clientEventId}/status") -> {
                            enteredSecond.complete(Unit)
                            assertTrue(
                                releaseSecond.await(10, java.util.concurrent.TimeUnit.SECONDS),
                            )
                            previousHandler(request)
                        }
                        else -> previousHandler(request)
                    }
                }
                val model =
                    BankingActionModel(
                        api.service,
                        api.composer.service,
                        MutableSharedFlow(),
                        {},
                        { throw it },
                    )
                track(store, model)
                model.activate(key, bankingRequest)
                model.state.first { !it.reading }
                gateSecond = true
                api.connectUrl = "https://credential@connect.finicity.com/fixture"
                model.activate(secondKey, bankingRequest)
                model.startConnect(key)
                enteredSecond.await()
                assertTrue(model.state.value.reading)
                assertTrue(model.state.value.writeFailed)
                releaseSecond.countDown()
                model.state.first { !it.reading }
                assertEquals(
                    FollowupState.Sent,
                    model.state.value.continuations[secondKey.clientEventId],
                )
                assertTrue(model.state.value.writeFailed)
                assertTrue(model.state.value.failed)
                assertFalse(model.state.value.disabled)
                store.clear()
            }
        } finally {
            releaseSecond.countDown()
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun postSubmitReceiptFailureMarksOnlyThatCardUnconfirmedWithoutWriteFailed() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            BankingApiFixture().use { api ->
                api.status = bankingStatusFixture(granted = true)
                val previousHandler = api.composer.chats.commandResponse
                var failComposer = false
                api.composer.chats.commandResponse = { request ->
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    if (
                        failComposer &&
                            (path == "/api/chat/events" ||
                                path.contains("/inputs/${key.clientEventId}/status"))
                    ) {
                        ai.okou.android
                            .jsonResponse("""{"error":{"code":"UNAVAILABLE","message":"Down"}}""")
                            .setResponseCode(503)
                    } else {
                        previousHandler(request)
                    }
                }
                val model =
                    BankingActionModel(
                        api.service,
                        api.composer.service,
                        MutableSharedFlow(),
                        {},
                        { throw it },
                    )
                track(store, model)
                model.activate(key, bankingRequest)
                model.state.first { !it.reading }
                // Let the pre-submit receipt check succeed, then fail send + post-send receipt.
                var inputReads = 0
                val gated = api.composer.chats.commandResponse
                api.composer.chats.commandResponse = { request ->
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    if (path.contains("/inputs/${key.clientEventId}/status") && ++inputReads == 1) {
                        failComposer = true
                        previousHandler(request)
                    } else {
                        gated(request)
                    }
                }
                model.continueRequest(key, bankingRequest)
                model.state.first { !it.busy }
                assertEquals(
                    FollowupState.Unconfirmed,
                    model.state.value.continuations[key.clientEventId],
                )
                assertFalse(model.state.value.writeFailed)
                assertFalse(model.state.value.failed)
                store.clear()
            }
        } finally {
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun ambiguousConnectReconcilesPendingSessionAndAllowsRetryWhenMissing() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            BankingApiFixture().use { api ->
                api.status = bankingStatusFixture(connected = false)
                api.mutationStatus = 503
                val model =
                    BankingActionModel(
                        api.service,
                        api.composer.service,
                        MutableSharedFlow(),
                        {},
                        { throw it },
                    )
                track(store, model)
                model.activate(key, bankingRequest)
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
            BankingApiFixture().use { api ->
                api.status = bankingStatusFixture(connected = false)
                api.mutationStatus = 503
                api.applyBeforeFailure = true
                val model =
                    BankingActionModel(
                        api.service,
                        api.composer.service,
                        MutableSharedFlow(),
                        {},
                        { throw it },
                    )
                track(store, model)
                model.activate(key, bankingRequest)
                model.state.first { !it.reading }
                model.startConnect(key)
                model.state.first { !it.busy }
                assertTrue(model.state.value.pendingConnection)
                assertFalse(model.state.value.writeFailed)
                assertEquals(1, api.requests.count { it.method == "POST" })
                store.clear()
            }
        } finally {
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }
}
