package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.SignedTransferHttpException
import ai.okou.android.api.boundedTransportRetryDelayMillis
import ai.okou.android.api.imageVersion
import ai.okou.android.api.isAllowedTransportUrl
import ai.okou.android.api.isAuthorizationLostFailure
import ai.okou.android.api.isTransientHttpStatus
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.rerunWhileRetriesRemain
import ai.okou.android.api.retryBoundedRead
import ai.okou.android.artifacts.ArtifactImageFiles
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
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

data class LoadedBrowserScreenshot(
    val version: String,
    val edge: Int,
    val bitmap: Bitmap,
    val newlyLoaded: Boolean,
)

/** Read-only per-workspace owner. A mounted link never acquires or leases a browser. */
class BrowserSessionModel(
    private val service: BrowserSessionService,
    private val onSessionFailure: (ApiFailure) -> Unit,
    private val scope: CoroutineScope,
    val images: ArtifactImageFiles? = null,
    private val allowLoopbackCleartext: Boolean = false,
) {
    data class Entry(
        val summary: BrowserSessionSummary? = null,
        val reading: Boolean = true,
        val failed: Boolean = false,
        val screenshot: LoadedBrowserScreenshot? = null,
    )

    private class ScreenshotRequest(val version: String, val edge: Int, var url: HttpUrl)

    private val mutable = MutableStateFlow<Map<String, Entry>>(emptyMap())
    val state = mutable.asStateFlow()
    private val visibleCards = VisibleConversationCards<String>()
    private val reads = mutableMapOf<String, CoalescedRead<BrowserSessionSummary>>()
    private val screenshotJobs = ConversationCardTracker<String>(scope)
    private val screenshotEdges = mutableMapOf<String, Int>()
    private val screenshotRequests = mutableMapOf<String, ScreenshotRequest>()

    private fun isVisible(threadId: String): Boolean = threadId in visibleCards

    fun currentEntry(threadId: String): Entry = mutable.value[threadId] ?: Entry()

    fun observe(threadId: String): Flow<Entry> =
        mutable.map { it[threadId] ?: Entry() }.distinctUntilChanged()

    fun onChatChanges(changes: ChatChanges) {
        if (!changes.resync && changes.browserSessionThreads.isEmpty()) return
        for (id in visibleCards.keys) {
            if (changes.resync || id in changes.browserSessionThreads) refresh(id)
        }
    }

    fun activate(threadId: String, screenshotWidthPx: Int = 0) {
        if (visibleCards.enter(threadId)) {
            val edge = screenshotWidthPx.coerceAtMost(2048)
            if (edge > 0) screenshotEdges[threadId] = edge
            // Retain foreground handoff content without accumulating hidden conversations.
            val visible = visibleCards.keys
            mutable.update { entries -> entries.filterKeys(visible::contains) }
            screenshotEdges.keys.retainAll(visible)
            refresh(threadId)
            syncScreenshot(threadId)
        }
    }

    fun deactivate(threadId: String) {
        visibleCards.leave(threadId)
        if (!isVisible(threadId)) {
            reads[threadId]?.cancel(keepScheduledRetry = true)
            cancelScreenshot(threadId)
        }
    }

    fun onScreenshotWidth(threadId: String, widthPx: Int) {
        val edge = widthPx.coerceAtMost(2048)
        if (screenshotEdges[threadId] == edge) return
        if (edge <= 0) screenshotEdges.remove(threadId) else screenshotEdges[threadId] = edge
        syncScreenshot(threadId)
    }

    private fun cancelScreenshot(threadId: String) {
        screenshotRequests.remove(threadId)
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
                isAllowedTransportUrl(it, allowLoopbackCleartext = allowLoopbackCleartext)
            }
        val version = url?.let { imageVersion("browser-session:$threadId", it) }
        val edge = screenshotEdges[threadId] ?: 0
        if (imageFiles == null || url == null || version == null || edge <= 0) {
            clearScreenshot(threadId)
            return
        }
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
        if (!isVisible(threadId)) return
        val existing = mutable.value[threadId]?.screenshot
        if (existing != null && existing.version == version && existing.edge == edge) {
            cancelScreenshot(threadId)
            return
        }
        val previous = screenshotRequests[threadId]
        if (previous?.version == version && previous.edge == edge) {
            // A signed URL can rotate without changing the image. Let a usable download finish.
            if (previous.url == url) return
            if (screenshotJobs.hasJob(threadId)) {
                previous.url = url
                return
            }
        }
        cancelScreenshot(threadId)
        val request = ScreenshotRequest(version, edge, url)
        var rejected = false
        screenshotJobs.launchExclusive(
            key = threadId,
            onStarted = { screenshotRequests[threadId] = request },
            // An unchanged summary must not restart a rejected transfer on this mount.
            onFinally = { if (!rejected) screenshotRequests.remove(threadId) },
        ) {
            var result: Bitmap? = null
            var attemptedUrl = url
            var failure: IOException?
            // Only a new URL received during the final attempt can start another bounded read.
            do {
                failure =
                    retryBoundedRead(
                        canRead = { isActive && isVisible(threadId) },
                        retryDelay = { error, retries ->
                            error.boundedTransportRetryDelayMillis(retries)
                        },
                    ) {
                        attemptedUrl = request.url
                        try {
                            result = imageFiles.bitmap(attemptedUrl, version, edge)
                            null
                        } catch (error: IOException) {
                            error
                        }
                    }
                ensureActive()
            } while (result == null && request.url != attemptedUrl)
            rejected =
                failure is SignedTransferHttpException && !isTransientHttpStatus(failure.status)
            val loaded = result?.let {
                LoadedBrowserScreenshot(version, edge, it, newlyLoaded = true)
            }
            updateEntry(threadId) { it.copy(screenshot = loaded) }
        }
    }

    private fun updateEntry(threadId: String, transform: (Entry) -> Entry) {
        mutable.update { entries ->
            entries + (threadId to transform(entries[threadId] ?: Entry()))
        }
    }

    private fun clearAccessLost(threadId: String) {
        cancelScreenshot(threadId)
        updateEntry(threadId) {
            it.copy(summary = null, reading = false, failed = true, screenshot = null)
        }
    }

    private fun refresh(threadId: String) {
        if (!isVisible(threadId) || !scope.isActive) return
        val slot = reads.getOrPut(threadId) { createRead(threadId) }
        slot.refresh()
        if (!slot.running && reads[threadId] === slot) reads.remove(threadId)
    }

    private fun createRead(threadId: String): CoalescedRead<BrowserSessionSummary> {
        lateinit var slot: CoalescedRead<BrowserSessionSummary>
        slot =
            CoalescedRead(
                scope = scope,
                canRead = { isVisible(threadId) },
                rerunPendingOnFailure = ::rerunWhileRetriesRemain,
                onStart = { updateEntry(threadId) { it.copy(reading = true, failed = false) } },
                read = { service.read(threadId) },
                onSuccess = { result ->
                    updateEntry(threadId) {
                        it.copy(summary = result, reading = false, failed = false)
                    }
                    syncScreenshot(threadId)
                },
                onFailure = { error, denied ->
                    when {
                        error !is ApiFailure -> throw error
                        error.isWorkspaceSessionFailure() -> Unit
                        denied -> clearAccessLost(threadId)
                        else -> updateEntry(threadId) { it.copy(reading = false, failed = true) }
                    }
                },
                onFinish = { if (reads[threadId] === slot) reads.remove(threadId) },
                onSessionFailure = { error ->
                    if (error is ApiFailure) {
                        clearAccessLost(threadId)
                        onSessionFailure(error)
                    }
                },
                isAccessDenied = Throwable::isAuthorizationLostFailure,
            )
        return slot
    }
}
