@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.settings

import ai.okou.android.SettingsApiFixture
import ai.okou.android.api.httpError
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.cancelAndJoinFixtureJobs
import ai.okou.android.state.SettingsDestination as Dest
import androidx.lifecycle.*
import androidx.lifecycle.viewmodel.*
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Rule
import org.junit.rules.TemporaryFolder

internal abstract class SettingsModelTestFixture {
    @get:Rule val temporary = TemporaryFolder()
    private val stores = mutableListOf<ViewModelStore>()
    internal val presentationJobs = mutableListOf<Job>()

    internal fun withSettingsApi(
        configure: SettingsApiFixture.() -> Unit = {},
        immediateMain: Boolean = false,
        block: suspend TestScope.(SettingsTestApi, SettingsApiFixture) -> Unit,
    ) {
        val fixture = SettingsApiFixture().apply(configure)
        runSettingsApiTest(
            respond = { fixture.commands.commandResponse(it) },
            // Directory transport and mapping belong to the app's workspace adapter.
            readOrgMembers = {
                fixture.orgMembersReads.incrementAndGet()
                if (fixture.orgMembersStatus != 200) throw httpError(fixture.orgMembersStatus)
                listOf(
                    WorkspaceMemberProfile("user-1", "alex@okou.ai", "Alex", "Chen"),
                    WorkspaceMemberProfile("user-2", "sam@okou.ai", "Sam", "Patel"),
                )
            },
        ) { api ->
            Dispatchers.setMain(
                if (immediateMain) UnconfinedTestDispatcher(testScheduler)
                else StandardTestDispatcher(testScheduler),
            )
            try {
                block(api, fixture)
            } finally {
                try {
                    stores.forEach { it.clear() }
                    cancelAndJoinFixtureJobs(presentationJobs)
                } finally {
                    Dispatchers.resetMain()
                }
            }
        }
    }

    internal fun gate() = CompletableDeferred<Unit>()

    internal fun TestScope.showAndRun(model: WorkspaceSettingsModel, page: Dest) = runStep {
        model.visible(page)
    }

    internal fun WorkspaceSettingsModel.reopen(page: Dest) {
        visible(null)
        visible(page)
    }

    internal suspend fun WorkspaceSettingsModel.openAccounts(): WorkspaceSettingsState {
        visible(Dest.ModelAccounts)
        return uiState.first { it.accounts.value != null }
    }

    internal fun WorkspaceSettingsModel.reviewReset(id: String): AccountPrompt.Reset {
        accountAccess.requestReset(id)
        return accountAccess.prompt.value as AccountPrompt.Reset
    }

    internal fun settingsFile(): File = temporary.newFolder().resolve("settings.preferences_pb")

    internal fun TestScope.settingsCache(file: File = settingsFile()): WorkspaceSettingsCache =
        WorkspaceSettingsCache.create(backgroundScope) { file }

    internal fun newStore(): ViewModelStore = ViewModelStore().also { stores += it }

    internal fun TestScope.settings(
        api: SettingsTestApi,
        store: ViewModelStore = newStore(),
        admin: Boolean = false,
        cache: WorkspaceSettingsCache? = null,
        service: WorkspaceSettingsService = api.service,
        identity: WorkspaceIdentity = api.identity,
        defaultModelStore: DefaultModelStore = temporary.modelStore(backgroundScope),
        readWorkspaceAdmin: suspend () -> Boolean = { admin },
        authorized: () -> Boolean = { true },
        onSessionFailure: (Exception) -> Unit = { throw it },
        realtimeInvalidations: Flow<WorkspaceSettingsRealtimeInvalidation> = emptyFlow(),
        monotonicMillis: () -> Long = { testScheduler.currentTime },
        nowMillis: () -> Long = System::currentTimeMillis,
        workspaceFeatureSwitches: WorkspaceFeatureSwitches? = null,
    ): WorkspaceSettingsModel {
        val factory = viewModelFactory {
            initializer {
                WorkspaceSettingsModel(
                    service,
                    identity,
                    defaultModelStore,
                    admin,
                    readWorkspaceAdmin,
                    authorized,
                    onSessionFailure,
                    cache,
                    nowMillis,
                    monotonicMillis,
                    workspaceFeatureSwitches = workspaceFeatureSwitches,
                    realtimeInvalidations = realtimeInvalidations,
                )
            }
        }
        return ViewModelProvider(store, factory)[WorkspaceSettingsModel::class.java].also {
            presentationJobs += it.viewModelScope.coroutineContext.job
        }
    }
}
