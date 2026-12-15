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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive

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
    private val onSessionFailure: (ApiFailure) -> Unit,
    scope: CoroutineScope,
    internal val images: ArtifactImageFiles? = null,
) {
    internal data class Entry(
        val summary: BrowserSessionSummary? = null,
        val reading: Boolean = true,
        val failed: Boolean = false,
    )

    private val mutable = MutableStateFlow<Map<String, Entry>>(emptyMap())
    internal val state = mutable.asStateFlow()
    private val cards = ConversationCardTracker<String>(scope)

    internal fun onChatChanges(changes: ChatChanges) {
        if (!changes.resync && changes.browserSessionThreads.isEmpty()) return
        for (id in cards.visibleKeys) {
            if (changes.resync || id in changes.browserSessionThreads) refresh(id)
        }
    }

    internal fun activate(threadId: String) {
        if (cards.activate(threadId)) {
            // Retain foreground handoff content without accumulating hidden conversations.
            mutable.update { entries -> entries.filterKeys(cards::isVisible) }
            refresh(threadId)
        }
    }

    internal fun deactivate(threadId: String) {
        if (cards.deactivate(threadId)) cards.cancel(threadId)
    }

    private fun refresh(threadId: String) {
        if (!cards.isVisible(threadId)) return
        var sessionFailed = false
        cards.launchCoalesced(
            key = threadId,
            shouldContinue = { !sessionFailed && cards.isVisible(threadId) },
        ) {
            mutable.update {
                it + (threadId to (it[threadId] ?: Entry()).copy(reading = true, failed = false))
            }
            try {
                val result =
                    readWithBoundedRetry({ isActive && cards.isVisible(threadId) }) {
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
                                summary = it[threadId]?.summary.takeUnless { sessionFailure },
                                reading = false,
                                failed = true,
                            ))
                }
                if (sessionFailure) {
                    sessionFailed = true
                    cards.clearPending(threadId)
                    onSessionFailure(error)
                }
            }
        }
    }
}
