@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.auth.*
import ai.okou.android.state.SettingsDestination as Dest
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.*
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.*
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.rules.TemporaryFolder

internal val testAccountProfile: @Composable (onDismiss: () -> Unit) -> Unit = { onDismiss ->
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        Button(onClick = onDismiss) { Text("Close profile") }
    }
}

internal suspend fun TestScope.withSettingsOwner(
    releases: Array<out CompletableDeferred<Unit>>,
    block: suspend (ChatListApiFixture, CoroutineScope) -> Unit,
): Unit =
    ChatListApiFixture().use { api ->
        val job = SupervisorJob(backgroundScope.coroutineContext.job)
        try {
            block(api, backgroundScope + job)
        } finally {
            releases.forEach { it.complete(Unit) }
            cancelAndJoinFixtureJobs(listOf(job))
        }
    }

internal abstract class WorkspaceSettingsModelTestFixture {
    @get:Rule val temporary = TemporaryFolder()
    internal val presentationJobs = mutableListOf<Job>()
    private val stores = mutableListOf<ViewModelStore>()

    internal fun newStore(): ViewModelStore = ViewModelStore().also { stores += it }

    internal fun withSettingsSession(
        immediateMain: Boolean = false,
        block: suspend TestScope.(ChatListApiFixture) -> Unit,
    ) = runTest {
        Dispatchers.setMain(
            if (immediateMain) UnconfinedTestDispatcher(testScheduler)
            else StandardTestDispatcher(testScheduler),
        )
        try {
            ChatListApiFixture().use { api ->
                try {
                    block(api)
                } finally {
                    try {
                        stores.forEach { it.clear() }
                    } finally {
                        cancelAndJoinFixtureJobs(presentationJobs)
                    }
                }
            }
        } finally {
            stores.clear()
            presentationJobs.clear()
            Dispatchers.resetMain()
        }
    }

    internal fun gate() = CompletableDeferred<Unit>()

    internal fun withSettingsApi(
        configure: SettingsApiFixture.() -> Unit = {},
        immediateMain: Boolean = false,
        block: suspend TestScope.(ChatListApiFixture, SettingsApiFixture) -> Unit,
    ) =
        withSettingsSession(immediateMain = immediateMain) { api ->
            block(api, SettingsApiFixture(api).apply(configure))
        }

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

    internal fun settingsFile(name: String = "workspace-settings.preferences_pb"): File =
        temporary.newFolder().resolve(name)

    internal fun TestScope.settingsCache(file: File = settingsFile()): WorkspaceSettingsCache =
        WorkspaceSettingsCache.create(backgroundScope) { file }

    internal fun TestScope.defaultModelStore(
        fileName: String = "default-model.preferences_pb",
    ): DefaultModelStore =
        DefaultModelStore(
            PreferenceDataStoreFactory.create(scope = backgroundScope) { settingsFile(fileName) },
            backgroundScope,
        )

    protected fun TestScope.realtimeSettings(
        api: ChatListApiFixture,
        service: WorkspaceSession,
        invalidations: Flow<WorkspaceSettingsRealtimeInvalidation>,
        admin: Boolean = false,
    ) = settings(api, admin = admin, service = service, realtimeInvalidations = invalidations)

    internal fun TestScope.settings(
        api: ChatListApiFixture,
        store: ViewModelStore = newStore(),
        admin: Boolean = false,
        cache: WorkspaceSettingsCache? = null,
        service: WorkspaceSession = api.service,
        identity: WorkspaceIdentity = api.identity,
        readWorkspaceAdmin: suspend () -> Boolean = { admin },
        authorized: () -> Boolean = { true },
        onSessionFailure: (Exception) -> Unit = { throw it },
        realtimeInvalidations: Flow<WorkspaceSettingsRealtimeInvalidation> = emptyFlow(),
        monotonicMillis: () -> Long = { testScheduler.currentTime },
        defaultModelStore: DefaultModelStore? = null,
        nowMillis: () -> Long = System::currentTimeMillis,
    ): WorkspaceSettingsModel =
        store
            .testModel {
                WorkspaceSettingsModel(
                    service,
                    identity,
                    defaultModelStore ?: defaultModelStore(),
                    admin,
                    readWorkspaceAdmin,
                    authorized,
                    onSessionFailure,
                    cache,
                    nowMillis,
                    monotonicMillis,
                    realtimeInvalidations = realtimeInvalidations,
                )
            }
            .also { presentationJobs += checkNotNull(it.viewModelScope.coroutineContext[Job]) }
}
