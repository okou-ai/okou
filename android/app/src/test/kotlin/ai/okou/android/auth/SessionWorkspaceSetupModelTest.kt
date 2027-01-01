package ai.okou.android.auth

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.*
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SessionWorkspaceSetupModelTest : SessionModelTestFixture() {
    private val memberAccess = listOf(MembershipAccess("org-a", "org:member", emptyList()))
    private val createFailedSwitch =
        WorkspaceSwitch(CREATE_WORKSPACE_TARGET, failed = true, kind = WorkspaceSwitchKind.Create)

    private fun emptyAuth(canCreate: Boolean = true) =
        TestAuthentication(testAuthenticationState(workspace = null)).apply {
            available = emptyList()
            canCreateWorkspaceValue = canCreate
        }

    private fun memberAccessAuth(canCreate: Boolean = false) =
        TestAuthentication(testAuthenticationState().copy(membershipAccess = memberAccess)).apply {
            canCreateWorkspaceValue = canCreate
        }

    private fun TestAuthentication.forbidCreate() {
        createWorkspaceAction = { _, _, _ -> throw WorkspaceCreationForbiddenException() }
    }

    private fun TestAuthentication.failUnexpectedCreate(message: String): () -> Int {
        var calls = 0
        createWorkspaceAction = { _, _, _ -> calls++.let { error(message) } }
        return { calls }
    }

    private fun TestAuthentication.countInvitationReads(): () -> Int {
        var reads = 0
        pendingInvitationsAction = { reads++.let { pendingInvitationsList } }
        return { reads }
    }

    private fun TestAuthentication.setAccess(access: List<MembershipAccess>) {
        state.value = state.value.copy(membershipAccess = access)
    }

    private fun TestAuthentication.appendAccessOnCreate(onCreate: (Boolean) -> Unit = {}) {
        val original = createWorkspaceAction
        createWorkspaceAction = { session, name, deterministic ->
            onCreate(deterministic)
            original(session, name, deterministic).also {
                setAccess(
                    state.value.membershipAccess.orEmpty() +
                        MembershipAccess(it.id, it.role, emptyList()),
                )
            }
        }
    }

    private fun TestAuthentication.appendAccessOnAccept(
        invitation: WorkspaceInvitation,
        base: List<MembershipAccess> = memberAccess,
        permissions: List<String>? = emptyList(),
        before: suspend () -> Unit = {},
    ) {
        val original = acceptInvitationAction
        acceptInvitationAction = { session, id ->
            before()
            original(session, id).also {
                setAccess(base + MembershipAccess(it, invitation.role, permissions))
            }
        }
    }

    private fun TestAuthentication.failSelectWhile(
        shouldFail: () -> Boolean,
        message: String = "activation failed",
        onFail: () -> Unit = {},
        beforeOriginal: (String) -> Unit = {},
    ) {
        val original = selectAction
        selectAction = { session, workspaceId ->
            if (shouldFail()) {
                onFail()
                error(message)
            }
            beforeOriginal(workspaceId)
            original(session, workspaceId)
        }
    }

    private fun checkStarted(
        auth: TestAuthentication,
        defaultName: () -> String = { "My Workspace" },
        configure: (Resource) -> Unit = {},
        block: suspend TestScope.(SessionModel) -> Unit,
    ) =
        check(auth, configure = configure, defaultWorkspaceName = defaultName) { m, _ ->
            runCurrent()
            block(m)
        }

    private fun TestScope.act(m: SessionModel, action: SessionModel.(Long) -> Unit) = runStep {
        m.action(m.uiState.value.generation)
    }

    private fun <T> TestScope.completeAndRun(gate: CompletableDeferred<T>, value: T) = runStep {
        gate.complete(value)
    }

    private suspend fun <T> CompletableDeferred<T>.awaitCancel(onCancel: () -> Unit): T =
        try {
            await()
        } catch (cancelled: CancellationException) {
            onCancel()
            throw cancelled
        }

    private fun SessionModel.assertStage(stage: SessionStage) =
        assertEquals(stage, uiState.value.stage)

    private fun SessionModel.assertReady(workspaceId: String) {
        assertStage(SessionStage.Ready)
        assertEquals(workspaceId, uiState.value.ready?.identity?.workspaceId)
    }

    private fun assertActivationFailure(
        auth: TestAuthentication,
        targetId: String,
        expectedSwitch: WorkspaceSwitch,
        failMessage: String = "activation failed",
        onFail: () -> Unit = {},
        trigger: TestScope.(SessionModel) -> Unit,
        verifyFailed: (SessionUiState) -> Unit = {},
    ) {
        var failSelect = true
        auth.failSelectWhile({ failSelect }, failMessage, onFail)
        check(auth) { model, resources ->
            runCurrent()
            val initial = requireNotNull(model.uiState.value.ready)
            trigger(model)
            val failed = model.uiState.value
            assertSame(initial, failed.ready)
            assertFalse(resources.single().closed)
            verifyFailed(failed)
            assertEquals(expectedSwitch, failed.workspaceSwitch)
            assertEquals("test-token", resources.single().tokens.token())
            failSelect = false
            act(model) { chooseWorkspace(targetId, it) }
            assertTrue(resources.first().closed)
            assertEquals(targetId, model.uiState.value.ready?.identity?.workspaceId)
        }
    }

    @Test
    fun initialSignInWithNoWorkspacesAndCreationEnabledAutoCreatesAndActivatesDefaultWorkspace() {
        val auth = emptyAuth()
        val requests = mutableListOf<Pair<String, Boolean>>()
        val created = WorkspaceMembership("org-personal", "我的工作区", "org:admin")
        auth.createWorkspaceAction = { _, name, deterministic ->
            requests += name to deterministic
            auth.available = listOf(created)
            auth.setAccess(listOf(MembershipAccess(created.id, created.role, null)))
            created
        }
        checkStarted(auth, defaultName = { "我的工作区" }) { model ->
            assertEquals(listOf("我的工作区" to true), requests)
            model.assertReady(created.id)
        }
    }

    @Test
    fun initialAutoCreateSlugConflictConvergesWithExistingMembershipFromAnotherDevice() {
        val auth = emptyAuth()
        val existing = WorkspaceMembership("org-raced", "My Workspace", "org:admin")
        var createCalls = 0
        auth.createWorkspaceAction = { _, _, deterministic ->
            createCalls++
            assertTrue(deterministic)
            auth.available = listOf(existing)
            throw WorkspaceSlugConflictException()
        }
        checkStarted(auth) { model ->
            assertEquals(1, createCalls)
            model.assertReady(existing.id)
        }
    }

    @Test
    fun initialSlugConflictWithMultipleMembershipsReturnsToThePicker() {
        val auth = emptyAuth()
        val memberships =
            listOf(
                WorkspaceMembership("org-a", "A", "org:member"),
                WorkspaceMembership("org-b", "B", "org:admin"),
            )
        val attempts = mutableListOf<Boolean>()
        auth.createWorkspaceAction = { _, _, deterministic ->
            attempts += deterministic
            auth.available = memberships
            throw WorkspaceSlugConflictException()
        }
        checkStarted(auth) { model ->
            model.assertStage(SessionStage.ChooseWorkspace)
            val picker = model.uiState.value
            assertEquals(memberships, picker.memberships)
            assertTrue(picker.canCreateWorkspace)
            assertNull(picker.entryFailure)
            assertEquals(listOf(true), attempts)
        }
    }

    @Test
    fun initialAutoCreateSlugConflictFallsBackOnceToRandomSlugWhenStillEmpty() {
        val auth = emptyAuth()
        val deterministicFlags = mutableListOf<Boolean>()
        val fallback = WorkspaceMembership("org-fallback", "My Workspace", "org:admin")
        auth.createWorkspaceAction = { _, _, deterministic ->
            deterministicFlags += deterministic
            if (deterministic) throw WorkspaceSlugConflictException()
            auth.available = listOf(fallback)
            fallback
        }
        checkStarted(auth) { model ->
            assertEquals(listOf(true, false), deterministicFlags)
            model.assertReady(fallback.id)
        }
    }

    @Test
    fun initialAutoCreateRemembersCreatedWorkspaceAcrossSetActiveFailureAndAvoidsDuplicates() {
        val auth = emptyAuth()
        val created = WorkspaceMembership("org-once", "My Workspace", "org:admin")
        var createCalls = 0
        auth.createWorkspaceAction = { _, _, _ -> createCalls++.let { created } }
        var failSelect = true
        auth.failSelectWhile({ failSelect }, beforeOriginal = { auth.available = listOf(created) })
        checkStarted(auth) { model ->
            val recovered = model.uiState.value
            assertEquals(1, createCalls)
            assertEquals(SessionStage.ChooseWorkspace, recovered.stage)
            assertEquals(listOf(created), recovered.memberships)
            assertEquals(SessionEntryFailure.Create, recovered.entryFailure)
            failSelect = false
            act(model) { chooseWorkspace(created.id, it) }
            assertEquals(1, createCalls)
            model.assertReady(created.id)
        }
    }

    @Test
    fun automaticReentryAfterFailedActivationReusesCreatedWorkspaceWhileMembershipsAreEmpty() {
        val auth = emptyAuth()
        val created = WorkspaceMembership("org-fallback", "My Workspace", "org:admin")
        val attempts = mutableListOf<Boolean>()
        auth.createWorkspaceAction = { _, _, deterministic ->
            attempts += deterministic
            if (deterministic) throw WorkspaceSlugConflictException()
            created
        }
        var failSelect = true
        auth.failSelectWhile({ failSelect }, beforeOriginal = { auth.available = listOf(created) })
        checkStarted(auth) { model ->
            val picker = model.uiState.value
            assertEquals(SessionEntryFailure.Create, picker.entryFailure)
            assertEquals(listOf(created), picker.memberships)

            // Recover the same sign-in before the membership read reflects the successful write.
            val signedIn = auth.state.value
            runStep { auth.state.value = signedIn.copy(failed = true) }
            model.assertStage(SessionStage.Unavailable)
            failSelect = false
            runStep { auth.state.value = signedIn }

            model.assertReady(created.id)
            assertEquals(listOf(true, false), attempts)
        }
    }

    @Test
    fun initialSignInWithSingleMembershipAndNoInvitationsAutoSelectsWorkspace() {
        val single = WorkspaceMembership("org-only", "Only Workspace", "org:member")
        val auth =
            TestAuthentication(testAuthenticationState(workspace = null)).apply {
                available = listOf(single)
            }
        checkStarted(auth) { it.assertReady(single.id) }
    }

    @Test
    fun initialSignInWithPendingInvitationsNeverAutoCreatesOrAutoSelectsAndAcceptsInvitation() {
        val auth = emptyAuth()
        val existing = WorkspaceMembership("org-only", "Only Workspace", "org:member")
        val invitation = WorkspaceInvitation("inv-1", "org-invited", "Invited Team", "org:member")
        auth.available = listOf(existing)
        auth.pendingInvitationsList = listOf(invitation)
        val createCalls =
            auth.failUnexpectedCreate("Should not auto-create while invitations exist")
        val acceptGate = CompletableDeferred<Unit>()
        auth.appendAccessOnAccept(
            invitation,
            listOf(MembershipAccess(existing.id, existing.role, null)),
            permissions = null,
            before = { acceptGate.await() },
        )
        checkStarted(auth) { model ->
            val picker = model.uiState.value
            assertEquals(0, createCalls())
            assertEquals(SessionStage.ChooseWorkspace, picker.stage)
            assertEquals(listOf(existing), picker.memberships)
            assertEquals(listOf(invitation), picker.invitations)
            assertTrue(picker.canCreateWorkspace)
            act(model) { acceptInvitation(invitation.id, it) }
            model.assertStage(SessionStage.LoadingWorkspace)
            completeAndRun(acceptGate, Unit)
            model.assertReady(invitation.workspaceId)
        }
    }

    @Test
    fun failedActivationRestoresTheJoinedWorkspaceAndRetriesWithoutAcceptingAgain() {
        val auth = emptyAuth()
        val invite = WorkspaceInvitation("inv-1", "org-hint", "Team", "org:member")
        val joined = WorkspaceMembership("org-confirmed", invite.workspaceName, invite.role)
        auth.pendingInvitationsList = listOf(invite)
        val accepted = mutableListOf<String>()
        auth.acceptInvitationAction = { _, id ->
            accepted += id
            auth.pendingInvitationsList = emptyList()
            auth.available = listOf(joined)
            auth.setAccess(listOf(MembershipAccess(joined.id, joined.role, null)))
            joined.id
        }
        val targets = mutableListOf<String>()
        val select = auth.selectAction
        auth.selectAction = { session, id ->
            targets += id
            if (targets.size == 1) error("Activation failed")
            select(session, id)
        }
        checkStarted(auth) { model ->
            act(model) { acceptInvitation(invite.id, it) }
            model.assertStage(SessionStage.ChooseWorkspace)
            val picker = model.uiState.value
            assertEquals(SessionEntryFailure.Join, picker.entryFailure)
            assertEquals(listOf(joined), picker.memberships)
            assertTrue(picker.invitations.isEmpty())

            act(model) { acceptInvitation(invite.id, it) }
            act(model) { chooseWorkspace(joined.id, it) }
            model.assertReady(joined.id)
            assertEquals(listOf(invite.id), accepted)
            assertEquals(listOf(joined.id, joined.id), targets)
        }
    }

    @Test
    fun failedManualCreationActivationRestoresThePickerWithTheNewMembership() {
        val auth = emptyAuth()
        val invite = WorkspaceInvitation("inv-1", "org-team", "Team", "org:member")
        auth.pendingInvitationsList = listOf(invite)
        val attempts = mutableListOf<Boolean>()
        auth.appendAccessOnCreate { attempts += it }
        var fail = true
        auth.failSelectWhile({ fail })
        checkStarted(auth) { model ->
            act(model) { createWorkspace(it) }
            model.assertStage(SessionStage.ChooseWorkspace)
            val picker = model.uiState.value
            assertEquals(SessionEntryFailure.Create, picker.entryFailure)
            assertEquals(listOf(invite), picker.invitations)
            assertEquals(auth.available, picker.memberships)
            val created = picker.memberships.single()
            fail = false
            act(model) { chooseWorkspace(created.id, it) }
            model.assertReady(created.id)
            assertEquals(listOf(false), attempts)
        }
    }

    @Test
    fun lateManualCreationCannotActivateOrPublishInAReplacementAccount() {
        val auth = memberAccessAuth(canCreate = true)
        val creation = CompletableDeferred<WorkspaceMembership>()
        auth.createWorkspaceAction = { _, _, _ -> withContext(NonCancellable) { creation.await() } }
        val selections = mutableListOf<String>()
        auth.selectAction = { _, id -> selections += id }
        checkStarted(auth) { model ->
            val replacement =
                try {
                    act(model) { createWorkspace(it) }
                    assertEquals(
                        WorkspaceSwitchKind.Create,
                        model.uiState.value.workspaceSwitch?.kind,
                    )
                    runStep {
                        auth.state.value = testAuthenticationState("user-b", "session-b", "org-b")
                    }
                    model.assertReady("org-b")
                    model.uiState.value
                } finally {
                    completeAndRun(creation, WorkspaceMembership("org-late", "Late", "org:admin"))
                }
            assertTrue(selections.isEmpty())
            assertSame(replacement.ready, model.uiState.value.ready)
            assertEquals(replacement.memberships, model.uiState.value.memberships)
            assertNull(model.uiState.value.workspaceSwitch)
        }
    }

    @Test
    fun accessRemovedAndManualCheckNeverAutoCreateEvenWhenCreationIsEnabled() {
        val auth = TestAuthentication().apply { canCreateWorkspaceValue = true }
        val createCalls = auth.failUnexpectedCreate("Manual check must not auto-create")
        var failOrganization = false
        checkStarted(
            auth,
            configure = { resource ->
                resource.verifyOrganization = {
                    if (failOrganization) throw ApiFailure.Http(403, "FORBIDDEN", null, null)
                    testOrganization(resource.identity.workspaceId)
                }
            },
        ) { model ->
            model.assertStage(SessionStage.Ready)
            failOrganization = true
            auth.available = emptyList()
            runStep { auth.setAccess(memberAccess) }
            model.assertStage(SessionStage.AccessRemoved)
            auth.refreshedMembership = { null }
            act(model) { retry(it) }
            val empty = model.uiState.value
            assertEquals(0, createCalls())
            assertEquals(SessionStage.ChooseWorkspace, empty.stage)
            assertAllTrue(empty.memberships.isEmpty(), empty.canCreateWorkspace)
            act(model) { retry(it) }
            assertEquals(0, createCalls())
            model.assertStage(SessionStage.ChooseWorkspace)
        }
    }

    @Test
    fun inAppWorkspaceChooserRefreshesInvitationsJoinsAndCreatesAcrossMembershipAccessUpdates() {
        val auth = memberAccessAuth(canCreate = true)
        val invitation = WorkspaceInvitation("inv-2", "org-team", "Team Workspace", "org:member")
        val invitationReads = auth.countInvitationReads()
        auth.appendAccessOnAccept(invitation)
        val createdFlags = mutableListOf<Boolean>()
        auth.appendAccessOnCreate { createdFlags += it }
        checkStarted(auth) { model ->
            model.assertStage(SessionStage.Ready)
            assertTrue(model.uiState.value.canCreateWorkspace)
            assertTrue(model.uiState.value.invitations.isEmpty())
            assertEquals(0, invitationReads())
            auth.pendingInvitationsList = listOf(invitation)
            act(model) { refreshWorkspaceChooser(it) }
            assertEquals(1, invitationReads())
            assertEquals(listOf(invitation), model.uiState.value.invitations)
            act(model) { acceptInvitation(invitation.id, it) }
            model.assertReady("org-team")
            act(model) { createWorkspace(it) }
            assertEquals(listOf(false), createdFlags)
            model.assertReady("org-created-1")
            auth.forbidCreate()
            act(model) { createWorkspace(it) }
            val afterDenied = model.uiState.value
            assertEquals(SessionStage.Ready, afterDenied.stage)
            assertFalse(afterDenied.canCreateWorkspace)
            assertEquals(createFailedSwitch, afterDenied.workspaceSwitch)
        }
    }

    @Test
    fun inAppJoinActivationFailureAfterMembershipAccessUpdateKeepsActiveWorkspaceFunctional() {
        val invitation = WorkspaceInvitation("inv-fail", "org-team", "Team Workspace", "org:member")
        val auth =
            memberAccessAuth().apply {
                pendingInvitationsList = listOf(invitation)
                appendAccessOnAccept(invitation)
            }
        assertActivationFailure(
            auth,
            "org-team",
            WorkspaceSwitch(
                invitationTargetKey(invitation.id),
                failed = true,
                kind = WorkspaceSwitchKind.Join,
                workspaceId = "org-team",
            ),
            trigger = { model ->
                act(model) { refreshWorkspaceChooser(it) }
                assertEquals(listOf(invitation), model.uiState.value.invitations)
                act(model) { acceptInvitation(invitation.id, it) }
            },
        ) { failed ->
            assertTrue(failed.invitations.isEmpty())
            assertTrue(failed.memberships.any { it.id == "org-team" })
        }
    }

    @Test
    fun inAppCreateActivationFailureAfterMembershipAccessUpdateKeepsActiveWorkspaceFunctional() {
        assertActivationFailure(
            memberAccessAuth(canCreate = true).apply { appendAccessOnCreate() },
            "org-created-1",
            createFailedSwitch,
            trigger = { act(it) { g -> createWorkspace(g) } },
        ) { failed ->
            assertTrue(failed.memberships.any { it.id == "org-created-1" })
        }
    }

    @Test
    fun inFlightEntryCheckIgnoresCreateAndJoinActions() {
        val auth = emptyAuth(canCreate = false)
        val checkGate = CompletableDeferred<Unit>()
        val createCalls = auth.failUnexpectedCreate("Should not create during an in-flight check")
        var acceptCalls = 0
        var selectCalls = 0
        auth.acceptInvitationAction = { _, _ ->
            acceptCalls++.let { error("Should not join during an in-flight check") }
        }
        auth.selectAction = { _, _ ->
            selectCalls++.let { error("Should not select during an in-flight check") }
        }
        checkStarted(auth) { model ->
            model.assertStage(SessionStage.ChooseWorkspace)
            val existing = WorkspaceMembership("org-a", "Workspace A", "org:member")
            val invitation = WorkspaceInvitation("inv-1", "org-inv", "Invited", "org:member")
            auth.available = listOf(existing)
            auth.canCreateWorkspaceValue = true
            auth.pendingInvitationsList = listOf(invitation)
            act(model) { retry(it) }
            val withActions = model.uiState.value
            assertEquals(listOf(existing), withActions.memberships)
            assertEquals(listOf(invitation), withActions.invitations)
            assertTrue(withActions.canCreateWorkspace)
            auth.refreshAction = { checkGate.await() }
            act(model) { retry(it) }
            val checking = model.uiState.value
            assertTrue(checking.checkingWorkspace)
            model.createWorkspace(checking.generation)
            model.acceptInvitation(invitation.id, checking.generation)
            runStep { model.chooseWorkspace(existing.id, checking.generation) }
            assertEquals(0, createCalls())
            assertEachCount(0, acceptCalls, selectCalls)
            completeAndRun(checkGate, Unit)
            assertFalse(model.uiState.value.checkingWorkspace)
        }
    }

    @Test
    fun inAppCreateCancelsInFlightStartupMembershipLoadAndPreservesCreatedWorkspace() {
        val auth = memberAccessAuth(canCreate = true)
        val membershipsGate = CompletableDeferred<List<WorkspaceMembership>>()
        var membershipCalls = 0
        var membershipsCancelled = false
        val invitationReads = auth.countInvitationReads()
        auth.membershipsAction = {
            membershipCalls++
            membershipsGate.awaitCancel { membershipsCancelled = true }
        }
        auth.selectAction = { _, _ -> error("activation failed") }
        checkStarted(auth) { model ->
            model.assertStage(SessionStage.Ready)
            assertEquals(1, membershipCalls)
            assertEquals(0, invitationReads())
            act(model) { createWorkspace(it) }
            assertTrue(membershipsCancelled)
            assertTrue(model.uiState.value.memberships.any { it.id == "org-created-1" })
            assertEquals(createFailedSwitch, model.uiState.value.workspaceSwitch)
            val workspaceMemberships =
                listOf(WorkspaceMembership("org-a", "Workspace A", "org:member"))
            completeAndRun(membershipsGate, workspaceMemberships)
            assertTrue(model.uiState.value.memberships.any { it.id == "org-created-1" })
            assertEquals(0, invitationReads())
        }
    }

    @Test
    fun startupMembershipRemovalFetchesPendingInvitationsForChooseWorkspace() {
        val invitation = WorkspaceInvitation("inv-removed", "org-next", "Next Team", "org:member")
        val auth =
            memberAccessAuth(canCreate = true).apply {
                available = emptyList()
                pendingInvitationsList = listOf(invitation)
            }
        val invitationReads = auth.countInvitationReads()
        checkStarted(auth) { model ->
            val state = model.uiState.value
            assertEquals(1, invitationReads())
            assertEquals(SessionStage.ChooseWorkspace, state.stage)
            assertEquals(listOf(invitation), state.invitations)
            assertTrue(state.canCreateWorkspace)
        }
    }

    @Test
    fun inAppSwitchFailureAfterMembershipAccessUpdateKeepsActiveWorkspaceFunctional() {
        val auth = memberAccessAuth()
        assertActivationFailure(
            auth,
            "org-b",
            WorkspaceSwitch("org-b", failed = true),
            failMessage = "switch failed",
            onFail = {
                auth.setAccess(memberAccess + MembershipAccess("org-c", "org:member", emptyList()))
            },
            trigger = { act(it) { g -> chooseWorkspace("org-b", g) } },
        )
    }

    @Test
    fun failedEntryActionReplacedByNewSignInPreservesReplacementEntryActionGuard() {
        val auth =
            TestAuthentication(testAuthenticationState("user-a", "session-a", null)).apply {
                available = emptyList()
                canCreateWorkspaceValue = true
            }
        val replacementState = testAuthenticationState("user-b", "session-b", null)
        val createGateA = CompletableDeferred<Unit>()
        val createGateB = CompletableDeferred<Unit>()
        val createdB = WorkspaceMembership("org-b", "My Workspace", "org:admin")
        var createCallsForB = 0
        var cancelledB = false
        auth.createWorkspaceAction = { session, _, _ ->
            if (session.userId == "user-a") {
                createGateA.await()
                auth.state.value = replacementState
                throw ApiFailure.Unauthenticated()
            } else {
                createCallsForB++
                createGateB.awaitCancel { cancelledB = true }
                auth.available = listOf(createdB)
                createdB
            }
        }
        check(auth, immediateMain = true) { model, _ ->
            createGateA.complete(Unit)
            assertEquals(1, createCallsForB)
            val newMembershipAccess = listOf(MembershipAccess("org-b", "org:admin", null))
            auth.state.value = replacementState.copy(membershipAccess = newMembershipAccess)
            assertFalse(cancelledB)
            assertEquals(1, createCallsForB)
            completeAndRun(createGateB, Unit)
            assertFalse(cancelledB)
            assertEquals(1, createCallsForB)
            model.assertReady("org-b")
        }
    }

    @Test
    fun foregroundDoesNotStartDuplicateMembershipLoadWhileChooserRefreshIsActive() {
        val auth = memberAccessAuth()
        val startupGate = CompletableDeferred<List<WorkspaceMembership>>()
        val chooserGate = CompletableDeferred<List<WorkspaceMembership>>()
        var membershipCalls = 0
        auth.membershipsAction = {
            when (++membershipCalls) {
                1 -> startupGate.await()
                2 -> chooserGate.await()
                else -> error("Unexpected duplicate membership load #$membershipCalls")
            }
        }
        checkStarted(auth) { model ->
            model.assertStage(SessionStage.Ready)
            assertEquals(1, membershipCalls)
            act(model) { refreshWorkspaceChooser(it) }
            assertEquals(2, membershipCalls)
            runStep { model.foregroundChanged(true) }
            assertEquals(2, membershipCalls)
            completeAndRun(chooserGate, auth.available)
            assertEquals(auth.available, model.uiState.value.memberships)
            assertEquals(2, membershipCalls)
        }
    }

    @Test
    fun workspaceCreationForbiddenPersistsAcrossChooserRefreshAndSwitchUntilNewSignIn() {
        val auth =
            TestAuthentication().apply {
                canCreateWorkspaceValue = true
                forbidCreate()
            }
        checkStarted(auth) { model ->
            model.assertStage(SessionStage.Ready)
            assertTrue(model.uiState.value.canCreateWorkspace)
            act(model) { createWorkspace(it) }
            assertFalse(model.uiState.value.canCreateWorkspace)
            act(model) { refreshWorkspaceChooser(it) }
            assertFalse(model.uiState.value.canCreateWorkspace)
            act(model) { chooseWorkspace("org-b", it) }
            assertEquals("org-b", model.uiState.value.ready?.identity?.workspaceId)
            assertFalse(model.uiState.value.canCreateWorkspace)
            runStep { auth.state.value = testAuthenticationState("user-a", "session-b") }
            model.assertStage(SessionStage.Ready)
            assertTrue(model.uiState.value.canCreateWorkspace)
        }
    }

    @Test
    fun emptyEntryCheckReevaluatesWorkspaceCreationEligibilityAfterForbiddenAutoCreate() {
        val auth = emptyAuth().apply { forbidCreate() }
        checkStarted(auth) { model ->
            val denied = model.uiState.value
            assertEquals(SessionStage.ChooseWorkspace, denied.stage)
            assertTrue(denied.memberships.isEmpty())
            assertFalse(denied.canCreateWorkspace)
            assertNull(denied.entryFailure)
            auth.refreshAction = { auth.canCreateWorkspaceValue = false }
            act(model) { retry(it) }
            assertFalse(model.uiState.value.canCreateWorkspace)
            auth.refreshAction = { auth.canCreateWorkspaceValue = true }
            act(model) { retry(it) }
            assertTrue(model.uiState.value.canCreateWorkspace)
        }
    }
}
