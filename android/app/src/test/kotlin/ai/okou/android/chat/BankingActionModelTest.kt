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
    fun recoveredSaveKeepsItsComparisonProofWithoutRetainingAccountData() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            BankingApiFixture().use { api ->
                val initial = bankingStatusFixture(granted = true)
                api.status =
                    initial.copy(
                        connection =
                            initial.connection!!.copy(
                                accounts =
                                    initial.connection.accounts +
                                        initial.connection.accounts
                                            .first()
                                            .copy(
                                                id = BANK_REPAIR_ACCOUNT,
                                                name = "Second checking",
                                            ),
                            ),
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
                model.saveGrant(
                    key,
                    bankingRequest,
                    setOf(BANK_ACCOUNT, BANK_REPAIR_ACCOUNT),
                    SaveBankingGrantRequestDuration.VALUE_1H,
                )
                model.state.first { !it.busy }
                val recovered = model.recoverEntries()
                assertFalse(recovered.toString().contains(BANK_ACCOUNT))
                assertFalse(recovered.toString().contains(BANK_REASON))
                store.clear()
                jobs.forEach { it.join() }
                api.status =
                    api.status.copy(
                        grant =
                            api.status.grant!!.copy(
                                accountIds = listOf(BANK_REPAIR_ACCOUNT, BANK_ACCOUNT),
                            ),
                    )
                val replacement =
                    BankingActionModel(
                        api.service,
                        api.composer.service,
                        MutableSharedFlow(),
                        {},
                        { throw it },
                        recovered,
                    )
                track(store, replacement)
                replacement.activate(key, bankingRequest)
                replacement.state.first { !it.reading }
                assertEquals(BankingWrite.Save, replacement.state.value.unconfirmed)
                api.status =
                    api.status.copy(
                        grant = api.status.grant!!.copy(expiresAt = "2027-02-10T00:00:00Z"),
                    )
                replacement.refresh()
                replacement.state.first {
                    it.status?.grant?.expiresAt == "2027-02-10T00:00:00Z" && !it.reading
                }
                assertNull(replacement.state.value.unconfirmed)
                assertTrue(replacement.recoverEntries().isEmpty())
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
                    BankingContinuation.Ready,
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
                        setOf(BANK_ACCOUNT),
                        SaveBankingGrantRequestDuration.VALUE_7D,
                    )
                    model.state.first { !it.busy }
                    assertTrue(model.state.value.writeFailed)
                    assertNull(model.state.value.unconfirmed)
                }
                api.mutationStatus = 200
                model.saveGrant(
                    key,
                    bankingRequest,
                    setOf(BANK_ACCOUNT),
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
    fun reauthorizationReconcilesRevocationUsingOnlyTheRecoveredOpaqueFlag() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            BankingApiFixture().use { api ->
                val recovered =
                    mapOf(
                        key.clientEventId to
                            BankingRecovery(write = BankingPendingWrite(BankingWrite.Revoke)),
                    )
                val model =
                    BankingActionModel(
                        api.service,
                        api.composer.service,
                        MutableSharedFlow(),
                        {},
                        { throw it },
                        recovered,
                    )
                track(store, model)
                model.activate(key, bankingRequest)
                model.state.first { !it.reading }
                assertNull(model.state.value.unconfirmed)
                assertTrue(model.recoverEntries().isEmpty())
                assertTrue(api.requests.none { it.method == "POST" })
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
                    it.continuations[key.clientEventId] == BankingContinuation.Sent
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
                    it.continuations[key.clientEventId] == BankingContinuation.Sent
                }
                recreated.continueRequest(key, bankingRequest)
                assertEquals(1, api.composer.inputs.size)
                assertEquals(1, accepted.get())
                recreated.revokeGrant(key)
                recreated.state.first { !it.busy && it.activeGrant == null }
                assertNull(recreated.state.value.unconfirmed)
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
                    setOf(BANK_ACCOUNT),
                    SaveBankingGrantRequestDuration.VALUE_24H,
                )
                model.state.first { !it.busy }
                assertTrue(model.state.value.matches(bankingRequest))
                assertNull(model.state.value.unconfirmed)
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
    fun ambiguousDurationOnlyFailureCannotBeConfirmedByTheUnchangedGrant() = runTest {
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
                model.state.first { !it.reading }
                model.saveGrant(
                    key,
                    bankingRequest,
                    setOf(BANK_ACCOUNT),
                    SaveBankingGrantRequestDuration.VALUE_1H,
                )
                model.state.first { !it.busy }
                assertEquals(BankingWrite.Save, model.state.value.unconfirmed)
                model.saveGrant(
                    key,
                    bankingRequest,
                    setOf(BANK_ACCOUNT),
                    SaveBankingGrantRequestDuration.VALUE_1H,
                )
                model.revokeGrant(key)
                model.continueRequest(key, bankingRequest)
                model.refresh()
                model.state.first { !it.reading }
                assertEquals(1, api.requests.count { it.method == "POST" })
                assertTrue(api.composer.inputs.isEmpty())
                val recovered = model.recoverEntries()
                assertEquals(setOf(key.clientEventId), recovered.keys)
                assertEquals(BankingWrite.Save, recovered.getValue(key.clientEventId).write?.kind)
                assertFalse(recovered.toString().contains(BANK_ACCOUNT))
                assertFalse(recovered.toString().contains(BANK_REASON))
                store.clear()
            }
        } finally {
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun uncertainRevokeBlocksWritesUntilCanonicalRevocationArrives() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            BankingApiFixture().use { api ->
                api.status = bankingStatusFixture(granted = true)
                api.mutationStatus = 502
                val changes = MutableSharedFlow<Unit>()
                val model =
                    BankingActionModel(api.service, api.composer.service, changes, {}, { throw it })
                track(store, model)
                model.activate(key, bankingRequest)
                model.state.first { !it.reading }
                model.revokeGrant(key)
                model.state.first { !it.busy }
                assertEquals(BankingWrite.Revoke, model.state.value.unconfirmed)
                model.revokeGrant(key)
                model.continueRequest(key, bankingRequest)
                assertEquals(1, api.requests.count { it.method == "POST" })
                api.status = api.status.copy(grant = null)
                changes.emit(Unit)
                model.state.first { it.unconfirmed == null && !it.reading }
                assertNull(model.state.value.activeGrant)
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
                api.status = bankingStatusFixture(repair = true)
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
                    setOf(BANK_REPAIR_ACCOUNT),
                    SaveBankingGrantRequestDuration.VALUE_7D,
                )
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
}
