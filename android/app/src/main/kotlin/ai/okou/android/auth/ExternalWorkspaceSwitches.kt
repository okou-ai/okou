package ai.okou.android.auth

import ai.okou.android.entry.AppEntryAction
import ai.okou.android.entry.AppEntryInbox
import ai.okou.android.push.NotificationTapInbox
import ai.okou.android.share.IncomingShareInbox
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

/** Inboxes own chat destinations. A switch only owns the work to reach their workspace. */
internal class ExternalWorkspaceSwitches(
    private val scope: CoroutineScope,
    private val auth: StateFlow<AuthenticationState>,
    private val state: StateFlow<SessionUiState>,
    private val taps: NotificationTapInbox?,
    private val entries: AppEntryInbox?,
    private val shares: IncomingShareInbox?,
    private val activate: suspend (Activation) -> Boolean,
) {
    private class Request(
        val id: String,
        val userId: String,
        val workspaceId: String,
        val consume: () -> Boolean,
    ) {
        fun discard() {
            val _ = consume()
        }
    }

    private class Source(val current: () -> Request?) {
        var trackedId: String? = null

        // After origin removal only a request retained at retirement can continue.
        fun accepts(request: Request, session: NativeSession, ui: SessionUiState): Boolean =
            request.userId == session.userId &&
                (ui.stage != SessionStage.AccessRemoved || trackedId == request.id) &&
                ui.canHandleChatLaunch
    }

    private val notifications = Source {
        taps?.pending?.value?.let { tap ->
            Request(tap.id, tap.userId, tap.workspaceId) { taps.consume(tap.id) != null }
        }
    }
    private val appEntries = Source {
        entries?.pending?.value?.let { entry ->
            val chat = entry.action as? AppEntryAction.OpenChat ?: return@let null
            Request(entry.id, chat.userId, chat.workspaceId) { entries.consume(entry.id) != null }
        }
    }
    private val sources = listOf(notifications, appEntries)
    private val mutableFailureId = MutableStateFlow<String?>(null)
    val failureId = mutableFailureId.asStateFlow()

    enum class Outcome {
        Selected,
        Failed,
        Superseded,
    }

    private fun Source.matching(session: NativeSession, workspaceId: String): Request? =
        current()?.takeIf { it.workspaceId == workspaceId && accepts(it, session, state.value) }

    inner class Activation(
        private val signIn: NativeSession,
        val workspaceId: String,
    ) {
        // The collector can still be queued when a lookup or selection resumes.
        private fun current(live: NativeSession?): Request? {
            if (!live.sameSignIn(signIn)) return null
            return sources.firstNotNullOfOrNull { it.matching(signIn, workspaceId) }
        }

        fun isCurrent(live: NativeSession? = auth.value.session) = current(live) != null

        private val outcome = CompletableDeferred<Outcome>()

        suspend fun awaitOutcome(): Outcome = outcome.await()

        fun start() {
            job.start()
        }

        fun reject() {
            activations.remove(workspaceId)
            job.cancel()
            outcome.complete(fail(current(auth.value.session)))
        }

        fun cancel() {
            job.cancel()
            outcome.complete(Outcome.Superseded)
        }

        private val job: Job =
            scope.launch(start = CoroutineStart.LAZY) {
                val selected =
                    try {
                        activate(this@Activation)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    }
                currentCoroutineContext().ensureActive()
                activations.remove(workspaceId)
                outcome.complete(
                    if (selected) Outcome.Selected else fail(current(auth.value.session)),
                )
            }
    }

    // At most one live target per source. Clearing one inbox must leave the other alone.
    private val activations = mutableMapOf<String, Activation>()

    val hasPendingShare: Boolean
        get() = !shares?.pending?.value.isNullOrEmpty()

    fun observe(onChange: () -> Unit) {
        if (taps == null && entries == null) return
        // Main.immediate could see the gap between clearing the other inbox and submitting
        // the replacement in the same Activity callback. Read both after that callback.
        scope.launch(Dispatchers.Main) {
            combine(
                    taps?.pending ?: flowOf(null),
                    entries?.pending ?: flowOf(null),
                    shares?.pending ?: flowOf(emptyList()),
                    state,
                ) { _, _, _, _ ->
                    Unit
                }
                .collect { onChange() }
        }
    }

    // The picker or switcher owns the error. A waiting chat must not retry its selection.
    fun selectionFailed(workspaceId: String?) {
        if (workspaceId == null) return
        val session = auth.value.session ?: return
        for (source in sources) source.matching(session, workspaceId)?.discard()
    }

    fun update(selectingWorkspace: String?, route: (Activation) -> Unit) {
        val ui = state.value
        val snapshot = auth.value
        val session = snapshot.session
        for (activation in activations.values.toList()) {
            if (!activation.isCurrent()) {
                activations.remove(activation.workspaceId)
                activation.cancel()
            }
        }
        if (ui.stage == SessionStage.UpdateRequired || ui.signingOut) return
        if (!snapshot.initialized || snapshot.failed) return
        for (source in sources) {
            val request = source.current()
            if (source.trackedId != request?.id) source.trackedId = null
            if (request == null) continue
            if (session == null || (!snapshot.complete && !session.choosingWorkspace)) {
                if (session?.active != true) request.discard()
                continue
            }
            if (!source.accepts(request, session, ui)) {
                request.discard()
                continue
            }
            if (ui.stage == SessionStage.Restoring) continue
            val activeWorkspace =
                ui.ready?.identity?.workspaceId ?: ui.opening?.identity?.workspaceId
            if (activeWorkspace == request.workspaceId || selectingWorkspace == request.workspaceId)
                continue
            source.trackedId = request.id
            route(
                activations.getOrPut(request.workspaceId) {
                    Activation(session, request.workspaceId)
                },
            )
        }
    }

    private fun fail(request: Request?): Outcome {
        if (request == null || !request.consume()) return Outcome.Superseded
        val current = auth.value
        if (!current.failed && (current.complete || current.session?.choosingWorkspace == true)) {
            mutableFailureId.value = request.id
        }
        return Outcome.Failed
    }

    fun dismissFailure(id: String) {
        mutableFailureId.compareAndSet(id, null)
    }

    fun clearFailure() {
        mutableFailureId.value = null
    }

    fun cancel() {
        sources.forEach { it.trackedId = null }
        activations.values.forEach { it.cancel() }
        activations.clear()
        clearFailure()
    }

    fun clearRequests(includeActions: Boolean = true) {
        taps?.clear()
        if (includeActions) entries?.clear() else entries?.clearOpenChat()
        cancel()
    }

    fun sessionChanged(session: NativeSession?) {
        shares?.clear()
        if (session == null) {
            clearRequests()
            return
        }
        cancel()
        taps?.clearUnlessUser(session.userId)
        entries?.clearUnlessUser(session.userId)
    }

    fun confirmMemberships(memberships: List<WorkspaceMembership>) {
        for (source in sources) {
            val request = source.current() ?: continue
            if (memberships.any { it.id == request.workspaceId }) continue
            val activation = activations[request.workspaceId]
            if (activation != null) activation.reject()
            else if (source.trackedId == request.id) fail(request)
        }
    }

    fun discardRevoked(removed: WorkspaceIdentity?) {
        shares?.clear()
        clearFailure()
        entries?.pending?.value?.let { entry ->
            if (entry.action !is AppEntryAction.OpenChat) entries.clearIfId(entry.id)
        }
        for (source in sources) {
            val request = source.current()
            if (
                request != null &&
                    removed != null &&
                    request.userId == removed.userId &&
                    request.workspaceId != removed.workspaceId
            ) {
                source.trackedId = request.id
            } else {
                source.trackedId = null
                request?.discard()
            }
        }
        if (removed == null) cancel() else activations.remove(removed.workspaceId)?.cancel()
    }
}
