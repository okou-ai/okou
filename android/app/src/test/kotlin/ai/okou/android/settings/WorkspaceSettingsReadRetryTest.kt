package ai.okou.android.settings

import ai.okou.android.ChatListApiFixture
import ai.okou.android.SettingsApiFixture
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.RecoveryBilling
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.state.SettingsDestination
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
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
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceSettingsReadRetryTest {
    @get:Rule val temporary = TemporaryFolder()
    private val presentationJobs = mutableListOf<Job>()

    @Test
    fun reopeningImmediatelyProducesDistinctInitialReadMarks() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val hold = CompletableDeferred<Unit>()
                val service =
                    object : WorkspaceSession by api.service {
                        override suspend fun usagePackCredits() =
                            hold.await().let { api.service.usagePackCredits() }
                    }
                val model = settings(store, api, service = service)
                model.visible(SettingsDestination.CreditBalance)
                runCurrent()
                val first = checkNotNull(model.uiState.value.usagePack.initialReadStartedAt)

                model.visible(null)
                runCurrent()
                assertNull(model.uiState.value.usagePack.initialReadStartedAt)
                model.visible(SettingsDestination.CreditBalance)
                runCurrent()
                val second = checkNotNull(model.uiState.value.usagePack.initialReadStartedAt)
                assertNotSame(first, second)
            }
        } finally {
            closeOwners(store)
        }
    }

    @Test
    fun billingRetryReusesConfirmedAdminRoleAndClearsCacheOn403() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                SettingsApiFixture(api)
                val file = temporary.newFolder().resolve("workspace-settings.preferences_pb")
                val cache = WorkspaceSettingsCache.create(backgroundScope) { file }
                var roleChecks = 0
                val firstBillingAttempt = CompletableDeferred<Unit>()
                val billingAttempts = mutableListOf<Long>()
                var rejectWith403 = false
                val service =
                    object : WorkspaceSession by api.service {
                        override suspend fun recoveryBilling(): RecoveryBilling {
                            billingAttempts += testScheduler.currentTime
                            firstBillingAttempt.complete(Unit)
                            if (rejectWith403) throw ApiFailure.Http(403, null, null, null)
                            if (billingAttempts.size <= 2) {
                                throw ApiFailure.Http(503, null, null, null)
                            }
                            return api.service.recoveryBilling()
                        }
                    }
                val model =
                    settings(
                        store,
                        api,
                        admin = true,
                        cache = cache,
                        service = service,
                        readWorkspaceAdmin = {
                            roleChecks++
                            true
                        },
                        nowMillis = { testScheduler.currentTime },
                    )
                model.visible(SettingsDestination.CreditBalance)
                firstBillingAttempt.await()
                runCurrent()
                assertEquals(listOf(0L), billingAttempts)
                advanceTimeBy(3_000L)
                runCurrent()
                assertEquals(listOf(0L, 3_000L), billingAttempts)
                advanceTimeBy(3_000L)
                model.uiState.first { it.workspaceCredits.value != null }

                assertEquals(1, roleChecks)
                assertEquals(listOf(0L, 3_000L, 6_000L), billingAttempts)
                assertTrue(
                    cache.load(
                        api.identity,
                        "workspace-credits",
                        WorkspaceCreditSummary.serializer(),
                    ) != null,
                )

                rejectWith403 = true
                model.visible(null)
                model.visible(SettingsDestination.CreditBalance)
                model.uiState.first { it.workspaceCredits.initialFailure }
                assertEquals(2, roleChecks)
                assertEquals(4, billingAttempts.size)
                assertNull(model.uiState.value.workspaceCredits.value)
                assertNull(
                    cache.load(
                        api.identity,
                        "workspace-credits",
                        WorkspaceCreditSummary.serializer(),
                    ),
                )
            }
        } finally {
            closeOwners(store)
        }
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
        admin: Boolean = false,
        cache: WorkspaceSettingsCache? = null,
        service: WorkspaceSession = api.service,
        readWorkspaceAdmin: suspend () -> Boolean = { admin },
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
                            admin,
                            readWorkspaceAdmin,
                            { true },
                            { throw it },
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
