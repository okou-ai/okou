package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.boundedTransportRetryDelayMillis
import ai.okou.android.api.generated.BrowserSessionQuery
import ai.okou.android.api.generated.BrowserSessionResponseBrowserVariant1
import ai.okou.android.api.generated.BrowserSessionResponseBrowserVariant2
import ai.okou.android.api.generated.browserSession
import ai.okou.android.api.isAllowedTransportUrl
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.api.retryBoundedRead
import ai.okou.android.artifacts.ArtifactImageFiles
import ai.okou.android.artifacts.imageVersion
import android.graphics.Bitmap
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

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

internal data class LoadedBrowserScreenshot(
    val version: String,
    val edge: Int,
    val bitmap: Bitmap,
    val newlyLoaded: Boolean,
)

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
        val screenshot: LoadedBrowserScreenshot? = null,
    )

    private data class ScreenshotTarget(val version: String, val edge: Int)

    private val mutable = MutableStateFlow<Map<String, Entry>>(emptyMap())
    internal val state = mutable.asStateFlow()
    private val cards = ConversationCardTracker<String>(scope)
    private val screenshotJobs = ConversationCardTracker<String>(scope)
    private val screenshotEdges = mutableMapOf<String, Int>()
    private val inFlightScreenshots = mutableMapOf<String, ScreenshotTarget>()

    internal fun currentEntry(threadId: String): Entry = mutable.value[threadId] ?: Entry()

    internal fun observe(threadId: String): Flow<Entry> =
        mutable.map { it[threadId] ?: Entry() }.distinctUntilChanged()

    internal fun onChatChanges(changes: ChatChanges) {
        if (!changes.resync && changes.browserSessionThreads.isEmpty()) return
        for (id in cards.visibleKeys) {
            if (changes.resync || id in changes.browserSessionThreads) refresh(id)
        }
    }

    internal fun activate(threadId: String, screenshotWidthPx: Int = 0) {
        if (cards.activate(threadId)) {
            val edge = screenshotWidthPx.coerceAtMost(2048)
            if (edge > 0) screenshotEdges[threadId] = edge
            // Retain foreground handoff content without accumulating hidden conversations.
            mutable.update { entries -> entries.filterKeys(cards::isVisible) }
            screenshotEdges.keys.retainAll(cards.visibleKeys)
            refresh(threadId)
            syncScreenshot(threadId)
        }
    }

    internal fun deactivate(threadId: String) {
        if (cards.deactivate(threadId)) {
            cards.cancel(threadId)
            cancelScreenshot(threadId)
        }
    }

    internal fun onScreenshotWidth(threadId: String, widthPx: Int) {
        val edge = widthPx.coerceAtMost(2048)
        if (screenshotEdges[threadId] == edge) return
        if (edge <= 0) screenshotEdges.remove(threadId) else screenshotEdges[threadId] = edge
        syncScreenshot(threadId)
    }

    private fun cancelScreenshot(threadId: String) {
        inFlightScreenshots.remove(threadId)
        screenshotJobs.cancel(threadId)
    }

    private fun clearScreenshot(threadId: String) {
        cancelScreenshot(threadId)
        mutable.update { entries ->
            val current = entries[threadId] ?: return@update entries
            if (current.screenshot == null) entries
            else entries + (threadId to current.copy(screenshot = null))
        }
    }

    private fun syncScreenshot(threadId: String) {
        val imageFiles = images
        val source = mutable.value[threadId]?.summary?.screenshotUrl
        val url =
            source?.toHttpUrlOrNull()?.takeIf {
                isAllowedTransportUrl(it, allowLoopbackCleartext = BuildConfig.DEBUG)
            }
        val version = url?.let { imageVersion("browser-session:$threadId", it) }
        val edge = screenshotEdges[threadId] ?: 0
        if (imageFiles == null || url == null || version == null) {
            clearScreenshot(threadId)
            return
        }
        if (edge <= 0) {
            clearScreenshot(threadId)
            return
        }
        val target = ScreenshotTarget(version, edge)
        val cached = imageFiles.cachedBitmap(version, edge)
        if (cached != null) {
            cancelScreenshot(threadId)
            val loaded = LoadedBrowserScreenshot(version, edge, cached, newlyLoaded = false)
            mutable.update { entries ->
                val current = entries[threadId] ?: return@update entries
                if (current.screenshot == loaded) entries
                else entries + (threadId to current.copy(screenshot = loaded))
            }
            return
        }
        if (!cards.isVisible(threadId)) return
        val existing = mutable.value[threadId]?.screenshot
        if (existing != null && existing.version == version && existing.edge == edge) {
            cancelScreenshot(threadId)
            return
        }
        if (screenshotJobs.hasJob(threadId) && inFlightScreenshots[threadId] == target) return
        cancelScreenshot(threadId)
        screenshotJobs.launchExclusive(
            key = threadId,
            onStarted = { inFlightScreenshots[threadId] = target },
            onFinally = {
                if (inFlightScreenshots[threadId] == target) inFlightScreenshots.remove(threadId)
            },
        ) {
            var result: Bitmap? = null
            val failure =
                retryBoundedRead(
                    canRead = { isActive && cards.isVisible(threadId) },
                    retryDelay = { error, retries ->
                        error.boundedTransportRetryDelayMillis(retries)
                    },
                ) {
                    try {
                        result = imageFiles.bitmap(url, version, edge)
                        null
                    } catch (error: IOException) {
                        error
                    }
                }
            ensureActive()
            val loaded =
                if (failure == null && result != null) {
                    LoadedBrowserScreenshot(version, edge, checkNotNull(result), newlyLoaded = true)
                } else {
                    null
                }
            mutable.update { entries ->
                val current = entries[threadId] ?: return@update entries
                val currentUrl =
                    current.summary?.screenshotUrl?.toHttpUrlOrNull()?.takeIf {
                        isAllowedTransportUrl(it, allowLoopbackCleartext = BuildConfig.DEBUG)
                    }
                val currentVersion = currentUrl?.let {
                    imageVersion("browser-session:$threadId", it)
                }
                if (currentVersion != version || (screenshotEdges[threadId] ?: 0) != edge) {
                    entries
                } else {
                    entries + (threadId to current.copy(screenshot = loaded))
                }
            }
        }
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
                mutable.update {
                    val previous = it[threadId] ?: Entry()
                    it +
                        (threadId to
                            previous.copy(summary = result, reading = false, failed = false))
                }
                syncScreenshot(threadId)
            } catch (error: ApiFailure) {
                ensureActive()
                val sessionFailure = error.isWorkspaceSessionFailure()
                if (sessionFailure) cancelScreenshot(threadId)
                mutable.update {
                    it +
                        (threadId to
                            (it[threadId] ?: Entry()).copy(
                                summary = it[threadId]?.summary.takeUnless { sessionFailure },
                                reading = false,
                                failed = true,
                                screenshot = it[threadId]?.screenshot.takeUnless { sessionFailure },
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
