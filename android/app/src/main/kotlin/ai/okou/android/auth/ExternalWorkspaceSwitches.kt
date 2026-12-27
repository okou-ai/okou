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

// The third transient entry failure changes the screen while the same read keeps retrying.
private val SessionUiState.retryingInitialEntry: Boolean
    get() = entryReadFailed && retrying

/** Inboxes own chat destinations. A switch only owns the work to reach their workspace. */
internal class ExternalWorkspaceSwitches(
    private val scope: CoroutineScope,
    private val auth: StateFlow<AuthenticationState>,
    private val state: StateFlow<SessionUiState>,
    private val taps: NotificationTapInbox?,
    private val entries: AppEntryInbox?,
    private val shares: IncomingShareInbox?,
    private val entryWorkspace: () -> String?,
    private val activate: suspend (NativeSession, String, (NativeSession?) -> Boolean) -> Boolean,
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
                (ui.stage != SessionStage.Unavailable || ui.working || ui.retryingInitialEntry)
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

    private enum class Outcome {
        Selected,
        Failed,
        Superseded,
    }

    private fun Source.matching(session: NativeSession, workspaceId: String): Request? =
        current()?.takeIf { it.workspaceId == workspaceId && accepts(it, session, state.value) }

    private inner class Activation(
        val session: NativeSession,
        val workspaceId: String,
        var initialMemberships: List<WorkspaceMembership>?,
    ) {
        // The collector can still be queued when a lookup or selection resumes.
        fun current(live: NativeSession? = auth.value.session): Request? {
            if (!live.sameSignIn(session)) return null
            return sources.firstNotNullOfOrNull { it.matching(session, workspaceId) }
        }

        val outcome = CompletableDeferred<Outcome>()

        fun cancel(result: Outcome = Outcome.Superseded) {
            job.cancel()
            outcome.complete(result)
        }

        val job: Job =
            scope.launch(start = CoroutineStart.LAZY) {
                val selected =
                    try {
                        activate(session, workspaceId) { current(it) != null }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    }
                currentCoroutineContext().ensureActive()
                activations.remove(workspaceId)
                outcome.complete(if (selected) Outcome.Selected else fail(current()))
            }
    }

    // At most one live target per source. Clearing one inbox must leave the other alone.
    private val activations = mutableMapOf<String, Activation>()

    private var initialSwitch: Activation? = null

    fun observe() {
        if (taps == null && entries == null) return
        // Main.immediate could see the gap between clearing the other inbox and submitting
        // the replacement in the same Activity callback. Read both after that callback.
        scope.launch(Dispatchers.Main) {
            combine(
                    taps?.pending ?: flowOf(null),
                    entries?.pending ?: flowOf(null),
                    state,
                ) { _, _, _ ->
                    Unit
                }
                .collect { update() }
        }
        if (shares != null) {
            scope.launch {
                shares.pending.collect {
                    if (shares.pending.value.isNotEmpty()) clearRequests()
                }
            }
        }
    }

    private fun selectingWorkspace(): String? {
        val switch = state.value.workspaceSwitch ?: return entryWorkspace()
        if (switch.failed) return null
        return if (switch.kind == WorkspaceSwitchKind.Switch) switch.target else switch.workspaceId
    }

    // The picker or switcher owns the error. A waiting chat must not retry its selection.
    fun selectionFailed() {
        val workspaceId = selectingWorkspace() ?: return
        val session = auth.value.session ?: return
        for (source in sources) source.matching(session, workspaceId)?.discard()
    }

    private fun update() {
        val ui = state.value
        val snapshot = auth.value
        val session = snapshot.session
        for (activation in activations.values.toList()) {
            if (activation.current() == null) {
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
            if (
                activeWorkspace == request.workspaceId ||
                    selectingWorkspace() == request.workspaceId
            )
                continue
            source.trackedId = request.id
            if (request.workspaceId in activations) continue
            val initial =
                (ui.stage == SessionStage.LoadingWorkspace || ui.retryingInitialEntry) &&
                    (!snapshot.complete || !session.active || session.workspaceId == null)
            if (initial && ui.memberships.none { it.id == request.workspaceId }) continue
            val activation =
                Activation(session, request.workspaceId, ui.memberships.takeIf { initial })
            activations[request.workspaceId] = activation
            if (initial) initialSwitch = activation
            activation.job.start()
        }
    }

    // An inbox emission may still be queued when both startup reads finish.
    suspend fun shouldResumeEntry(): Boolean {
        update()
        while (true) {
            val attempt = initialSwitch ?: return true
            val outcome = attempt.outcome.await()
            update()
            if (initialSwitch === attempt) {
                initialSwitch = null
                return outcome == Outcome.Superseded
            }
        }
    }

    fun takeInitialMemberships(session: NativeSession): List<WorkspaceMembership>? {
        val attempt = initialSwitch ?: return null
        initialSwitch = null
        if (
            !session.sameSignIn(attempt.session) ||
                session.workspaceId != attempt.workspaceId ||
                attempt.current() == null
        )
            return null
        return attempt.initialMemberships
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
        initialSwitch = null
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
        // A retry can replace the list while selection is still pending.
        initialSwitch?.initialMemberships = memberships
        for (source in sources) {
            val request = source.current() ?: continue
            if (memberships.any { it.id == request.workspaceId }) continue
            val activation = activations[request.workspaceId]
            if (source.trackedId != request.id && activation?.current()?.id != request.id) continue
            // Losing access fails the current launch even though its job must stop.
            val result = fail(request)
            activations.remove(request.workspaceId)?.cancel(result)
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
