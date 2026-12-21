package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.ChatListApiFixture
import ai.okou.android.drainScopeJobs
import ai.okou.android.own
import ai.okou.android.viewModelScopeJobs
import androidx.lifecycle.ViewModelStore
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain

@OptIn(ExperimentalCoroutinesApi::class)
internal fun withArtifactCatalog(
    timeout: Duration = 60.seconds,
    unavailableThreads: Flow<Set<String>> = emptyFlow(),
    query: ArtifactQuery? = null,
    activate: Boolean = true,
    onSessionFailure: (Exception) -> Unit = { throw it },
    configure: suspend TestScope.(ChatListApiFixture) -> Unit = {},
    block: suspend TestScope.(ChatListApiFixture, ArtifactCatalogModel) -> Unit,
) =
    runTest(timeout = timeout) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            ChatListApiFixture().use { api ->
                configure(api)
                val owners = ViewModelStore()
                val model =
                    owners.own(
                        "catalog",
                        ArtifactCatalogModel(
                            api.service.artifacts,
                            unavailableThreads = unavailableThreads,
                            sessionFailure = onSessionFailure,
                        ),
                    )
                val jobs = owners.viewModelScopeJobs()
                try {
                    if (activate) {
                        if (query != null) model.setActive(true, query)
                        else model.setActive(true, showCatalog = false)
                    }
                    block(api, model)
                } finally {
                    backgroundScope.cancel()
                    owners.clear()
                    drainScopeJobs(jobs)
                }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

@OptIn(ExperimentalCoroutinesApi::class)
internal fun withArtifactCatalogFixture(
    timeout: Duration = 60.seconds,
    unavailableThreads: Flow<Set<String>> = emptyFlow(),
    query: ArtifactQuery? = null,
    activate: Boolean = true,
    onSessionFailure: (Exception) -> Unit = { throw it },
    configure: suspend TestScope.(ChatListApiFixture, ArtifactApiFixture) -> Unit = { _, _ -> },
    block: suspend TestScope.(ChatListApiFixture, ArtifactApiFixture, ArtifactCatalogModel) -> Unit,
) {
    lateinit var fixture: ArtifactApiFixture
    withArtifactCatalog(
        timeout = timeout,
        unavailableThreads = unavailableThreads,
        query = query,
        activate = activate,
        onSessionFailure = onSessionFailure,
        configure = { api ->
            fixture = ArtifactApiFixture(api).apply { install() }
            configure(api, fixture)
        },
        block = { api, model -> block(api, fixture, model) },
    )
}
