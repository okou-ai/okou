package ai.okou.android.settings

import ai.okou.android.ChatListApiFixture
import ai.okou.android.SettingsApiFixture
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.RecoverySubscriptions
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItem
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemFramework
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemType
import ai.okou.android.api.generated.ResetSubscriptionResult
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.state.SettingsDestination
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class ModelAccountResetModelTest {
    @get:Rule val temporary = TemporaryFolder()
    private val presentationJobs = mutableListOf<Job>()

    @Test
    fun resetsActiveAndStandbyCodexAccountsPersistsCacheAndRefreshesWithoutSuccessNotice() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val store = ViewModelStore()
            val reopenedStore = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    val fixture = SettingsApiFixture(api)
                    fixture.resetCreditsByAccount[SettingsApiFixture.primaryAccount] = 2L
                    fixture.resetCreditsByAccount[SettingsApiFixture.alternateAccount] = 1L
                    fixture.resetExpiryByAccount[SettingsApiFixture.primaryAccount] =
                        "2030-12-12T20:00:00Z"
                    fixture.resetExpiryByAccount[SettingsApiFixture.alternateAccount] =
                        "2030-12-10T10:00:00Z"

                    val resetStarted = CompletableDeferred<Unit>()
                    val continueReset = CompletableDeferred<Unit>()
                    var holdFirstReset = true
                    val service =
                        object : WorkspaceSession by api.service {
                            override suspend fun resetSubscription(
                                accountId: String,
                                idempotencyKey: String,
                            ): ResetSubscriptionResult {
                                if (holdFirstReset) {
                                    holdFirstReset = false
                                    resetStarted.complete(Unit)
                                    continueReset.await()
                                }
                                return api.service.resetSubscription(accountId, idempotencyKey)
                            }
                        }

                    val file = temporary.newFolder().resolve("workspace-settings.preferences_pb")
                    val cache = WorkspaceSettingsCache.create(backgroundScope) { file }
                    val model = settings(store, api, cache = cache, service = service)
                    model.visible(SettingsDestination.ModelAccounts)
                    model.uiState.first { it.accounts.value != null }

                    // Reset inactive standby account without switching active account.
                    model.reset(SettingsApiFixture.alternateAccount)
                    model.reset(SettingsApiFixture.alternateAccount)
                    resetStarted.await()
                    assertEquals(
                        setOf(SettingsApiFixture.alternateAccount),
                        model.uiState.value.resetting,
                    )
                    continueReset.complete(Unit)

                    val afterStandby =
                        model.uiState.first { state ->
                            state.resetting.isEmpty() &&
                                state.accounts.value
                                    .orEmpty()
                                    .single { it.id == SettingsApiFixture.alternateAccount }
                                    .subscriptionUsage
                                    ?.weekly
                                    ?.remainingPercent == 100.0
                        }
                    val standby =
                        afterStandby.accounts.value!!.single {
                            it.id == SettingsApiFixture.alternateAccount
                        }
                    assertEquals(0L, standby.subscriptionResetCredits)
                    assertNull(standby.subscriptionResetCreditsNextExpiresAt)
                    assertFalse(standby.isActive == true)
                    assertTrue(
                        afterStandby.accounts.value!!
                            .single { it.id == SettingsApiFixture.primaryAccount }
                            .isActive == true,
                    )
                    assertTrue(afterStandby.actionFailures.isEmpty())
                    assertEquals(1, fixture.resetRequests.size)
                    assertTrue(fixture.activations.isEmpty())

                    // Reset active primary account as well (2 -> 1).
                    model.reset(SettingsApiFixture.primaryAccount)
                    val afterPrimary =
                        model.uiState.first { state ->
                            state.resetting.isEmpty() &&
                                state.accounts.value
                                    .orEmpty()
                                    .single { it.id == SettingsApiFixture.primaryAccount }
                                    .subscriptionResetCredits == 1L &&
                                state.accounts.value
                                    .orEmpty()
                                    .single { it.id == SettingsApiFixture.primaryAccount }
                                    .subscriptionUsage
                                    ?.fiveHour
                                    ?.remainingPercent == 100.0
                        }
                    assertTrue(afterPrimary.actionFailures.isEmpty())
                    assertEquals(2, fixture.resetRequests.size)

                    store.clear()
                    val reopened = settings(reopenedStore, api, cache = cache)
                    reopened.visible(SettingsDestination.ModelAccounts)
                    val restored = reopened.uiState.first { it.accounts.value != null }
                    assertEquals(
                        1L,
                        restored.accounts.value!!
                            .single { it.id == SettingsApiFixture.primaryAccount }
                            .subscriptionResetCredits,
                    )
                    assertEquals(
                        0L,
                        restored.accounts.value!!
                            .single { it.id == SettingsApiFixture.alternateAccount }
                            .subscriptionResetCredits,
                    )
                }
            } finally {
                closeOwners(store, reopenedStore)
            }
        }

    @Test
    fun failedRefreshAfterConfirmedResetReportsRefreshFailureNotResetFailure() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = SettingsApiFixture(api)
                fixture.resetCreditsByAccount[SettingsApiFixture.primaryAccount] = 2L
                var failRefresh = false
                val service =
                    object : WorkspaceSession by api.service {
                        override suspend fun recoverySubscriptions(): RecoverySubscriptions {
                            if (failRefresh) throw ApiFailure.Http(400, null, null, null)
                            return api.service.recoverySubscriptions()
                        }
                    }

                val model = settings(store, api, service = service)
                model.visible(SettingsDestination.ModelAccounts)
                model.uiState.first { it.accounts.value != null }

                failRefresh = true
                model.reset(SettingsApiFixture.primaryAccount)
                val settled =
                    model.uiState.first {
                        it.resetting.isEmpty() && it.accounts.refreshFailure != null
                    }
                assertEquals(
                    1L,
                    settled.accounts.value!!
                        .single { it.id == SettingsApiFixture.primaryAccount }
                        .subscriptionResetCredits,
                )
                assertTrue(settled.actionFailures.isEmpty())

                // Next explicit reset uses a fresh idempotency key since the first settled.
                failRefresh = false
                model.reset(SettingsApiFixture.primaryAccount)
                val second =
                    model.uiState.first { state ->
                        state.resetting.isEmpty() &&
                            state.accounts.value
                                .orEmpty()
                                .single { it.id == SettingsApiFixture.primaryAccount }
                                .subscriptionResetCredits == 0L
                    }
                assertTrue(second.actionFailures.isEmpty())
                assertEquals(2, fixture.resetRequests.size)
                assertNotEquals(fixture.resetRequests[0].second, fixture.resetRequests[1].second)
            }
        } finally {
            closeOwners(store)
        }
    }

    @Test
    fun uncertainResetFailureRetainsIdempotencyKeyAndRetryConvergesOnAlreadyRedeemed() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = SettingsApiFixture(api)
                fixture.resetCreditsByAccount[SettingsApiFixture.primaryAccount] = 2L
                fixture.resetStatus = 500
                fixture.resetBeforeError = true

                var failRefresh = false
                val service =
                    object : WorkspaceSession by api.service {
                        override suspend fun recoverySubscriptions(): RecoverySubscriptions {
                            if (failRefresh) throw ApiFailure.Http(400, null, null, null)
                            return api.service.recoverySubscriptions()
                        }
                    }

                val model = settings(store, api, service = service)
                model.visible(SettingsDestination.ModelAccounts)
                model.uiState.first { it.accounts.value != null }

                model.reset(SettingsApiFixture.primaryAccount)
                val failed = model.uiState.first { it.actionFailures.isNotEmpty() }
                assertTrue(failed.resetting.isEmpty())
                assertEquals(
                    SettingsNotice.ModelAccountResetFailed,
                    failed.actionFailures.single().value,
                )
                assertEquals(
                    2L,
                    failed.accounts.value!!
                        .single { it.id == SettingsApiFixture.primaryAccount }
                        .subscriptionResetCredits,
                )
                assertEquals(1, fixture.accountReads.get())
                model.dismissActionFailure(failed.actionFailures.single())

                // Retrying reuses the exact same idempotencyKey and immediately reconciles the
                // spent credit on alreadyRedeemed even if the follow-up refresh fails.
                fixture.resetStatus = 200
                failRefresh = true
                model.reset(SettingsApiFixture.primaryAccount)
                val reconciled =
                    model.uiState.first { state ->
                        state.resetting.isEmpty() && state.accounts.refreshFailure != null
                    }
                assertTrue(reconciled.actionFailures.isEmpty())
                assertEquals(
                    1L,
                    reconciled.accounts.value!!
                        .single { it.id == SettingsApiFixture.primaryAccount }
                        .subscriptionResetCredits,
                )
                assertEquals(2, fixture.resetRequests.size)
                assertEquals(fixture.resetRequests[0].second, fixture.resetRequests[1].second)
                failRefresh = false

                // If another uncertain failure actually consumes a credit and a subsequent refresh
                // observes the lower credit count, the next explicit reset gets a fresh key.
                fixture.resetCreditsByAccount[SettingsApiFixture.primaryAccount] = 2L
                model.visible(null)
                model.visible(SettingsDestination.ModelAccounts)
                model.uiState.first { state ->
                    state.accounts.value
                        .orEmpty()
                        .single { it.id == SettingsApiFixture.primaryAccount }
                        .subscriptionResetCredits == 2L
                }
                fixture.resetStatus = 500
                fixture.resetBeforeError = true
                model.reset(SettingsApiFixture.primaryAccount)
                val secondFailure = model.uiState.first { it.actionFailures.isNotEmpty() }
                model.dismissActionFailure(secondFailure.actionFailures.single())

                fixture.resetStatus = 200
                model.visible(null)
                model.visible(SettingsDestination.ModelAccounts)
                model.uiState.first { state ->
                    state.accounts.value
                        .orEmpty()
                        .single { it.id == SettingsApiFixture.primaryAccount }
                        .subscriptionResetCredits == 1L
                }

                model.reset(SettingsApiFixture.primaryAccount)
                model.uiState.first { state ->
                    state.resetting.isEmpty() &&
                        state.accounts.value
                            .orEmpty()
                            .single { it.id == SettingsApiFixture.primaryAccount }
                            .subscriptionResetCredits == 0L
                }
                assertEquals(4, fixture.resetRequests.size)
                assertNotEquals(fixture.resetRequests[2].second, fixture.resetRequests[3].second)
            }
        } finally {
            closeOwners(store)
        }
    }

    @Test
    fun nothingToResetAndNoCreditOutcomesShowExpectedNoticesAndUpdateCache() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = SettingsApiFixture(api)
                fixture.resetCreditsByAccount[SettingsApiFixture.primaryAccount] = 2L
                fixture.resetExpiryByAccount[SettingsApiFixture.primaryAccount] =
                    "2030-12-12T20:00:00Z"

                val model = settings(store, api)
                model.visible(SettingsDestination.ModelAccounts)
                model.uiState.first { it.accounts.value != null }

                fixture.resetOutcome = "nothingToReset"
                model.reset(SettingsApiFixture.primaryAccount)
                val nothing = model.uiState.first { it.actionFailures.isNotEmpty() }
                assertEquals(
                    SettingsNotice.ModelAccountResetNothingToReset,
                    nothing.actionFailures.single().value,
                )
                assertEquals(
                    2L,
                    nothing.accounts.value!!
                        .single { it.id == SettingsApiFixture.primaryAccount }
                        .subscriptionResetCredits,
                )
                model.dismissActionFailure(nothing.actionFailures.single())

                fixture.resetOutcome = "noCredit"
                fixture.resetCreditsByAccount[SettingsApiFixture.primaryAccount] = 0L
                fixture.resetExpiryByAccount.remove(SettingsApiFixture.primaryAccount)
                model.reset(SettingsApiFixture.primaryAccount)
                val noCredit = model.uiState.first { it.actionFailures.isNotEmpty() }
                assertEquals(
                    SettingsNotice.ModelAccountResetNoCredit,
                    noCredit.actionFailures.single().value,
                )
                val updated =
                    noCredit.accounts.value!!.single { it.id == SettingsApiFixture.primaryAccount }
                assertEquals(0L, updated.subscriptionResetCredits)
                assertNull(updated.subscriptionResetCreditsNextExpiresAt)
                assertNotEquals(fixture.resetRequests[0].second, fixture.resetRequests[1].second)
            }
        } finally {
            closeOwners(store)
        }
    }

    @Test
    fun notFoundClearsIdempotencyKeyAndUnauthorizedNotifiesSessionFailure() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = SettingsApiFixture(api)
                fixture.resetCreditsByAccount[SettingsApiFixture.primaryAccount] = 2L
                var sessionFailure: Exception? = null
                val model = settings(store, api, onSessionFailure = { sessionFailure = it })
                model.visible(SettingsDestination.ModelAccounts)
                model.uiState.first { it.accounts.value != null }

                fixture.resetStatus = 404
                model.reset(SettingsApiFixture.primaryAccount)
                val notFound =
                    model.uiState.first {
                        it.resetting.isEmpty() && it.actionFailures.isNotEmpty()
                    }
                assertEquals(
                    SettingsNotice.ModelAccountResetFailed,
                    notFound.actionFailures.single().value,
                )
                model.dismissActionFailure(notFound.actionFailures.single())

                // A later attempt gets a fresh key because 404 cleared the unsettled key.
                fixture.resetStatus = 200
                model.reset(SettingsApiFixture.primaryAccount)
                model.uiState.first { state ->
                    state.resetting.isEmpty() &&
                        state.accounts.value
                            .orEmpty()
                            .single { it.id == SettingsApiFixture.primaryAccount }
                            .subscriptionResetCredits == 1L
                }
                assertEquals(2, fixture.resetRequests.size)
                assertNotEquals(fixture.resetRequests[0].second, fixture.resetRequests[1].second)

                fixture.resetStatus = 401
                model.reset(SettingsApiFixture.primaryAccount)
                model.uiState.first { it.resetting.isEmpty() && sessionFailure != null }
                assertTrue(sessionFailure is ApiFailure.Http)
                assertEquals(401, (sessionFailure as ApiFailure.Http).status)
            }
        } finally {
            closeOwners(store)
        }
    }

    @Test
    fun resetDefersConcurrentRefreshAndIgnoresIneligibleAccountsAndPastExpiry() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = SettingsApiFixture(api)
                fixture.googleAiLinked = true
                fixture.resetCreditsByAccount[SettingsApiFixture.primaryAccount] = 2L
                fixture.resetCreditsByAccount[SettingsApiFixture.alternateAccount] = 0L

                val resetStarted = CompletableDeferred<Unit>()
                val continueReset = CompletableDeferred<Unit>()
                val rereadStarted = CompletableDeferred<Unit>()
                val continueRead = CompletableDeferred<Unit>()
                val service =
                    object : WorkspaceSession by api.service {
                        override suspend fun recoverySubscriptions(): RecoverySubscriptions {
                            if (fixture.accountReads.get() != 0) {
                                rereadStarted.complete(Unit)
                                continueRead.await()
                            }
                            return api.service.recoverySubscriptions()
                        }

                        override suspend fun resetSubscription(
                            accountId: String,
                            idempotencyKey: String,
                        ): ResetSubscriptionResult {
                            resetStarted.complete(Unit)
                            continueReset.await()
                            return api.service.resetSubscription(accountId, idempotencyKey)
                        }
                    }

                val model =
                    settings(
                        store,
                        api,
                        service = service,
                        nowMillis = { testScheduler.currentTime },
                    )
                model.visible(SettingsDestination.ModelAccounts)
                model.uiState.first { it.accounts.value != null }

                // Ineligible accounts are ignored without issuing reset requests.
                model.reset(SettingsApiFixture.alternateAccount) // 0 credits
                model.reset(SettingsApiFixture.claudeAccount) // unsupported provider
                model.reset(SettingsApiFixture.primaryGoogleAiAccount) // unsupported provider
                runCurrent()
                assertTrue(fixture.resetRequests.isEmpty())

                // Refresh triggered while reset is in flight waits until reset settles.
                model.reset(SettingsApiFixture.primaryAccount)
                resetStarted.await()
                model.visible(null)
                model.visible(SettingsDestination.ModelAccounts)
                runCurrent()
                assertFalse(rereadStarted.isCompleted)

                continueReset.complete(Unit)
                rereadStarted.await()
                advanceTimeBy(1)
                continueRead.complete(Unit)
                model.uiState.first { state ->
                    state.resetting.isEmpty() &&
                        state.accounts.value
                            .orEmpty()
                            .single { it.id == SettingsApiFixture.primaryAccount }
                            .subscriptionUsage
                            ?.fiveHour
                            ?.remainingPercent == 100.0
                }
                assertEquals(1, fixture.resetRequests.size)

                // Pure helper checks for expiry filtering and eligibility.
                val now = 1_700_000_000_000L
                val base =
                    RecoverySubscriptionsSubscriptionsItem(
                        id = "acct",
                        isActive = true,
                        type = RecoverySubscriptionsSubscriptionsItemType.CODEX_OAUTH_TOKEN,
                        framework = RecoverySubscriptionsSubscriptionsItemFramework.CODEX,
                        createdAt = "2026-01-01T00:00:00Z",
                        updatedAt = "2026-01-01T00:00:00Z",
                        needsReconnect = false,
                        lastRefreshErrorCode = null,
                        subscriptionResetSupported = true,
                        subscriptionResetCredits = 1L,
                        subscriptionResetCreditsNextExpiresAt = "2023-11-15T00:00:00Z",
                    )
                assertEquals(1L, base.availableResetCredits())
                assertNotNull(base.resetCreditExpiresAt(now))
                assertNull(
                    base
                        .copy(subscriptionResetCreditsNextExpiresAt = "2023-11-14T22:13:20Z")
                        .resetCreditExpiresAt(now),
                )
                assertNull(
                    base
                        .copy(subscriptionResetCreditsNextExpiresAt = "not-an-instant")
                        .resetCreditExpiresAt(now),
                )
                assertNull(base.copy(needsReconnect = true).availableResetCredits())
                assertNull(base.copy(subscriptionResetSupported = false).availableResetCredits())
                assertNull(base.copy(subscriptionResetCredits = 0L).availableResetCredits())
                assertNull(base.copy(subscriptionResetCredits = null).availableResetCredits())
            }
        } finally {
            closeOwners(store)
        }
    }

    @Test
    fun resetCreditExpiringSoonUses24HourDurationThreshold() {
        val now = 1_700_000_000_000L // 2023-11-14T22:13:20Z
        val nowInstant = Instant.fromEpochMilliseconds(now)
        assertFalse((nowInstant - 1.milliseconds).isResetCreditExpiringSoon(now))
        assertFalse(nowInstant.isResetCreditExpiringSoon(now))
        assertTrue((nowInstant + 1.milliseconds).isResetCreditExpiringSoon(now))
        // Cross-midnight UTC (22:13:20Z -> 00:00:00Z next day) is within 24 hours.
        assertTrue(Instant.parse("2023-11-15T00:00:00Z").isResetCreditExpiringSoon(now))
        assertTrue((nowInstant + 24.hours).isResetCreditExpiringSoon(now))
        assertFalse((nowInstant + 24.hours + 1.milliseconds).isResetCreditExpiringSoon(now))
        assertFalse(Instant.DISTANT_PAST.isResetCreditExpiringSoon(now))
        assertFalse(Instant.DISTANT_FUTURE.isResetCreditExpiringSoon(now))
    }

    private suspend fun closeOwners(vararg stores: ViewModelStore) {
        try {
            withContext(NonCancellable) {
                stores.forEach { it.clear() }
                presentationJobs.joinAll()
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun TestScope.settings(
        store: ViewModelStore,
        api: ChatListApiFixture,
        cache: WorkspaceSettingsCache? = null,
        service: WorkspaceSession = api.service,
        onSessionFailure: (Exception) -> Unit = { throw it },
        nowMillis: () -> Long = System::currentTimeMillis,
    ): WorkspaceSettingsModel =
        ViewModelProvider(
                store,
                viewModelFactory {
                    initializer {
                        val file = temporary.newFolder().resolve("default-model.preferences_pb")
                        val defaultModelStore =
                            DefaultModelStore(
                                PreferenceDataStoreFactory.create(scope = backgroundScope) { file },
                                backgroundScope,
                            )
                        WorkspaceSettingsModel(
                            service,
                            api.identity,
                            defaultModelStore,
                            false,
                            { false },
                            { true },
                            onSessionFailure,
                            cache,
                            nowMillis,
                        )
                    }
                },
            )[WorkspaceSettingsModel::class.java]
            .also {
                presentationJobs += checkNotNull(it.viewModelScope.coroutineContext[Job])
            }
}
