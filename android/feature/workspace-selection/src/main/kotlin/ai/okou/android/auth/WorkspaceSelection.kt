package ai.okou.android.auth

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

sealed interface WorkspaceChoice {
    data class Picker(val entry: EntryWorkspaces, val afterConflict: Boolean = false) :
        WorkspaceChoice

    data class Activate(
        val session: NativeSession,
        val membership: WorkspaceMembership,
        val fromSetup: Boolean,
    ) : WorkspaceChoice
}

/** One sign-in can span several workspace openings, including a failed activation. */
class WorkspaceSelection(
    private val authentication: Authentication,
    private val defaultWorkspaceName: () -> String,
) {
    private class Setup(val signIn: Pair<String, String>) {
        var pendingCreation: WorkspaceMembership? = null
        var creationDenied = false
    }

    private var setup: Setup? = null

    private val NativeSession.signIn
        get() = userId to sessionId

    private fun setupFor(session: NativeSession): Setup? = setup?.takeIf {
        it.signIn == session.signIn
    }

    private fun requireSetup(session: NativeSession): Setup =
        setupFor(session) ?: Setup(session.signIn).also { setup = it }

    fun resetSignIn() {
        setup = null
    }

    fun workspaceReady() {
        setup?.pendingCreation = null
    }

    fun accessRechecked(session: NativeSession) {
        setupFor(session)?.creationDenied = false
    }

    fun creationDenied(session: NativeSession) {
        requireSetup(session).creationDenied = true
    }

    fun canCreateWorkspace(session: NativeSession): Boolean =
        setupFor(session)?.creationDenied != true && authentication.canCreateWorkspace(session)

    suspend fun resolve(
        session: NativeSession,
        entry: EntryWorkspaces,
        automaticEntryAllowed: Boolean,
        signingOut: Boolean,
        signOutFailed: Boolean,
        isCurrent: () -> Boolean,
    ): WorkspaceChoice {
        val signIn = session.signIn

        suspend fun currentSession(): NativeSession {
            currentCoroutineContext().ensureActive()
            val live = authentication.state.value.session
            if (!isCurrent() || live == null || live.signIn != signIn) {
                throw CancellationException("Workspace opening retired")
            }
            return live
        }

        val current = currentSession()
        val decision =
            WorkspaceEntryPolicy.initial(
                entry,
                automaticEntryAllowed,
                signingOut,
                signOutFailed,
                setupFor(current)?.pendingCreation,
            )
        return when (decision) {
            WorkspaceEntryPolicy.ShowPicker -> WorkspaceChoice.Picker(entry)
            is WorkspaceEntryPolicy.Select ->
                WorkspaceChoice.Activate(current, decision.membership, fromSetup = false)
            is WorkspaceEntryPolicy.ResumeCreation ->
                WorkspaceChoice.Activate(current, decision.membership, fromSetup = true)
            WorkspaceEntryPolicy.Create -> create(current, ::currentSession)
        }
    }

    private suspend fun create(
        session: NativeSession,
        currentSession: suspend () -> NativeSession,
    ): WorkspaceChoice {
        suspend fun attempt(expected: NativeSession, deterministicSlug: Boolean): WorkspaceChoice {
            val created =
                authentication.createWorkspace(expected, defaultWorkspaceName(), deterministicSlug)
            val live = currentSession()
            // The membership list can lag behind creation even on the next opening.
            requireSetup(live).pendingCreation = created
            return WorkspaceChoice.Activate(live, created, fromSetup = true)
        }

        try {
            return attempt(session, deterministicSlug = true)
        } catch (_: WorkspaceSlugConflictException) {
            val memberships = authentication.memberships(currentSession())
            val live = currentSession()
            return when (val decision = WorkspaceEntryPolicy.afterSlugConflict(memberships)) {
                is WorkspaceEntryPolicy.Select ->
                    WorkspaceChoice.Activate(live, decision.membership, fromSetup = true)
                WorkspaceEntryPolicy.CreateWithRandomSlug ->
                    attempt(live, deterministicSlug = false)
                WorkspaceEntryPolicy.ShowPicker ->
                    WorkspaceChoice.Picker(
                        EntryWorkspaces(memberships, emptyList(), canCreateWorkspace(live)),
                        afterConflict = true,
                    )
            }
        }
    }
}
