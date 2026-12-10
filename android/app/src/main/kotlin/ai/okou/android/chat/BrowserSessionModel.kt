package ai.okou.android.chat

import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.BrowserSessionQuery
import ai.okou.android.api.generated.BrowserSessionResponseBrowserVariant1
import ai.okou.android.api.generated.BrowserSessionResponseBrowserVariant2
import ai.okou.android.api.generated.browserSession
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.artifacts.ArtifactImageFiles
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal enum class BrowserSessionStatus {
    Live,
    Stopped,
    AuthorizationRequired,
}

internal data class BrowserSessionSummary(
    val status: BrowserSessionStatus,
    val name: String? = null,
    val screenshotUrl: String? = null,
)

class BrowserSessionService internal constructor(private val api: ApiClient) {
    internal suspend fun read(threadId: String): BrowserSessionSummary =
        try {
            when (
                val browser =
                    api.read { browserSession(it, threadId, BrowserSessionQuery()) }.browser
            ) {
                is BrowserSessionResponseBrowserVariant1 ->
                    BrowserSessionSummary(
                        BrowserSessionStatus.Live,
                        browser.name,
                        browser.screenshotUrl,
                    )
                is BrowserSessionResponseBrowserVariant2 ->
                    BrowserSessionSummary(
                        BrowserSessionStatus.Stopped,
                        browser.name,
                        browser.screenshotUrl,
                    )
            }
        } catch (error: ApiFailure.Http) {
            when {
                error.status == 404 -> BrowserSessionSummary(BrowserSessionStatus.Stopped)
                error.status == 403 && error.code == "BROWSER_AUTHORIZATION_REQUIRED" ->
                    BrowserSessionSummary(BrowserSessionStatus.AuthorizationRequired)
                else -> throw error
            }
        }
}

/** Read-only per-workspace owner. A mounted link never acquires or leases a browser. */
class BrowserSessionModel
internal constructor(
    private val service: BrowserSessionService,
    changes: Flow<ChatChanges>,
    private val onSessionFailure: (ApiFailure) -> Unit,
    internal val images: ArtifactImageFiles? = null,
) : ViewModel() {
    internal data class Entry(
        val summary: BrowserSessionSummary? = null,
        val reading: Boolean = true,
        val failed: Boolean = false,
    )

    private val mutable = MutableStateFlow<Map<String, Entry>>(emptyMap())
    internal val state = mutable.asStateFlow()
    private val visible = VisibleConversationCards<String>()
    private val reads = mutableMapOf<String, Job>()
    private val invalidated = mutableSetOf<String>()

    init {
        viewModelScope.launch {
            changes.collect { change ->
                for (id in visible.keys) {
                    if (change.resync || id in change.browserSessionThreads) refresh(id)
                }
            }
        }
    }

    internal fun activate(threadId: String) {
        if (visible.enter(threadId)) {
            // Retain foreground handoff content without accumulating hidden conversations.
            mutable.update { entries -> entries.filterKeys { it in visible.keys } }
            refresh(threadId)
        }
    }

    internal fun deactivate(threadId: String) {
        visible.leave(threadId)
        if (threadId !in visible.keys) {
            invalidated.remove(threadId)
            reads.remove(threadId)?.cancel()
        }
    }

    private fun refresh(threadId: String) {
        if (threadId !in visible.keys) return
        invalidated.add(threadId)
        if (reads[threadId]?.isActive == true) return
        lateinit var job: Job
        job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    while (isActive && threadId in visible.keys && invalidated.remove(threadId)) {
                        mutable.update {
                            it +
                                (threadId to
                                    (it[threadId] ?: Entry()).copy(reading = true, failed = false))
                        }
                        try {
                            val result =
                                readWithBoundedRetry({ isActive && threadId in visible.keys }) {
                                    service.read(threadId)
                                }
                            ensureActive()
                            mutable.update { it + (threadId to Entry(result, reading = false)) }
                        } catch (error: ApiFailure) {
                            ensureActive()
                            val sessionFailure = error.isWorkspaceSessionFailure()
                            mutable.update {
                                it +
                                    (threadId to
                                        (it[threadId] ?: Entry()).copy(
                                            summary =
                                                it[threadId]?.summary.takeUnless { sessionFailure },
                                            reading = false,
                                            failed = true,
                                        ))
                            }
                            if (sessionFailure) {
                                invalidated.remove(threadId)
                                onSessionFailure(error)
                                return@launch
                            }
                        }
                    }
                } finally {
                    if (reads[threadId] === job) reads.remove(threadId)
                }
            }
        reads[threadId] = job
        job.start()
    }
}
