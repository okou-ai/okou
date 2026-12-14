package ai.okou.android.auth

import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.testAuthenticationState
import ai.okou.android.testOrganization
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class SessionWorkspaceSetupModelTest : SessionModelTestFixture() {
    @Test
    fun initialSignInWithNoWorkspacesAndCreationEnabledAutoCreatesAndActivatesDefaultWorkspace() {
        val auth = TestAuthentication(testAuthenticationState(workspace = null))
        auth.available = emptyList()
        auth.canCreateWorkspaceValue = true
        val requests = mutableListOf<Pair<String, Boolean>>()
        val created = WorkspaceMembership("org-personal", "我的工作区", "org:admin")
        auth.createWorkspaceAction = { _, name, deterministic ->
            requests += name to deterministic
            auth.available = listOf(created)
            auth.state.value =
                auth.state.value.copy(
                    membershipAccess = listOf(MembershipAccess(created.id, created.role, null)),
                )
            created
        }
        check(auth, defaultWorkspaceName = { "我的工作区" }) { model, _ ->
            runCurrent()
            assertEquals(listOf("我的工作区" to true), requests)
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertEquals(created.id, model.uiState.value.ready?.identity?.workspaceId)
        }
    }

    @Test
    fun initialAutoCreateSlugConflictConvergesWithExistingMembershipFromAnotherDevice() {
        val auth = TestAuthentication(testAuthenticationState(workspace = null))
        auth.available = emptyList()
        auth.canCreateWorkspaceValue = true
        val existing = WorkspaceMembership("org-raced", "My Workspace", "org:admin")
        var createCalls = 0
        auth.createWorkspaceAction = { _, _, deterministic ->
            createCalls++
            assertTrue(deterministic)
            auth.available = listOf(existing)
            throw WorkspaceSlugConflictException()
        }
        check(auth) { model, _ ->
            runCurrent()
            assertEquals(1, createCalls)
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertEquals(existing.id, model.uiState.value.ready?.identity?.workspaceId)
        }
    }

    @Test
    fun initialAutoCreateSlugConflictFallsBackOnceToRandomSlugWhenStillEmpty() {
        val auth = TestAuthentication(testAuthenticationState(workspace = null))
        auth.available = emptyList()
        auth.canCreateWorkspaceValue = true
        val deterministicFlags = mutableListOf<Boolean>()
        val fallback = WorkspaceMembership("org-fallback", "My Workspace", "org:admin")
        auth.createWorkspaceAction = { _, _, deterministic ->
            deterministicFlags += deterministic
            if (deterministic) throw WorkspaceSlugConflictException()
            auth.available = listOf(fallback)
            fallback
        }
        check(auth) { model, _ ->
            runCurrent()
            assertEquals(listOf(true, false), deterministicFlags)
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertEquals(fallback.id, model.uiState.value.ready?.identity?.workspaceId)
        }
    }

    @Test
    fun initialAutoCreateRemembersCreatedWorkspaceAcrossSetActiveFailureAndAvoidsDuplicates() {
        val auth = TestAuthentication(testAuthenticationState(workspace = null))
        auth.available = emptyList()
        auth.canCreateWorkspaceValue = true
        val created = WorkspaceMembership("org-once", "My Workspace", "org:admin")
        var createCalls = 0
        auth.createWorkspaceAction = { _, _, _ ->
            createCalls++
            created
        }
        val originalSelect = auth.selectAction
        var failSelect = true
        auth.selectAction = { session, id ->
            if (failSelect) error("activation failed")
            auth.available = listOf(created)
            originalSelect(session, id)
        }
        check(auth) { model, _ ->
            runCurrent()
            val recovered = model.uiState.value
            assertEquals(1, createCalls)
            assertEquals(SessionStage.ChooseWorkspace, recovered.stage)
            assertEquals(listOf(created), recovered.memberships)
            assertEquals(SessionEntryFailure.Create, recovered.entryFailure)

            failSelect = false
            model.chooseWorkspace(created.id, recovered.generation)
            runCurrent()
            assertEquals(1, createCalls)
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertEquals(created.id, model.uiState.value.ready?.identity?.workspaceId)
        }
    }

    @Test
    fun initialAutoCreateForbiddenFallsBackQuietlyToEmptyPickerWithoutCreateAction() {
        val auth = TestAuthentication(testAuthenticationState(workspace = null))
        auth.available = emptyList()
        auth.canCreateWorkspaceValue = true
        auth.createWorkspaceAction = { _, _, _ -> throw WorkspaceCreationForbiddenException() }
        check(auth) { model, _ ->
            runCurrent()
            val state = model.uiState.value
            assertEquals(SessionStage.ChooseWorkspace, state.stage)
            assertTrue(state.memberships.isEmpty())
            assertFalse(state.canCreateWorkspace)
            assertNull(state.entryFailure)
        }
    }

    @Test
    fun initialSignInWithSingleMembershipAndNoInvitationsAutoSelectsWorkspace() {
        val auth = TestAuthentication(testAuthenticationState(workspace = null))
        val single = WorkspaceMembership("org-only", "Only Workspace", "org:member")
        auth.available = listOf(single)
        check(auth) { model, _ ->
            runCurrent()
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertEquals(single.id, model.uiState.value.ready?.identity?.workspaceId)
        }
    }

    @Test
    fun initialSignInWithPendingInvitationsNeverAutoCreatesOrAutoSelectsAndAcceptsInvitation() {
        val auth = TestAuthentication(testAuthenticationState(workspace = null))
        val existing = WorkspaceMembership("org-only", "Only Workspace", "org:member")
        val invitation = WorkspaceInvitation("inv-1", "org-invited", "Invited Team", "org:member")
        auth.available = listOf(existing)
        auth.pendingInvitationsList = listOf(invitation)
        auth.canCreateWorkspaceValue = true
        var createCalls = 0
        auth.createWorkspaceAction = { _, _, _ ->
            createCalls++
            error("Should not auto-create while invitations exist")
        }
        val acceptGate = CompletableDeferred<Unit>()
        val originalAccept = auth.acceptInvitationAction
        auth.acceptInvitationAction = { session, id ->
            acceptGate.await()
            val workspaceId = originalAccept(session, id)
            auth.state.value =
                auth.state.value.copy(
                    membershipAccess =
                        listOf(
                            MembershipAccess(existing.id, existing.role, null),
                            MembershipAccess(workspaceId, invitation.role, null),
                        ),
                )
            workspaceId
        }
        check(auth) { model, _ ->
            runCurrent()
            val picker = model.uiState.value
            assertEquals(0, createCalls)
            assertEquals(SessionStage.ChooseWorkspace, picker.stage)
            assertEquals(listOf(existing), picker.memberships)
            assertEquals(listOf(invitation), picker.invitations)
            assertTrue(picker.canCreateWorkspace)

            model.acceptInvitation(invitation.id, picker.generation)
            runCurrent()
            assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)

            acceptGate.complete(Unit)
            runCurrent()
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertEquals(invitation.workspaceId, model.uiState.value.ready?.identity?.workspaceId)
        }
    }

    @Test
    fun accessRemovedAndManualCheckNeverAutoCreateEvenWhenCreationIsEnabled() {
        val auth = TestAuthentication()
        auth.canCreateWorkspaceValue = true
        var createCalls = 0
        auth.createWorkspaceAction = { _, _, _ ->
            createCalls++
            error("Manual check must not auto-create")
        }
        var failOrganization = false
        check(
            auth,
            configure = { resource ->
                resource.verifyOrganization = {
                    if (failOrganization) throw ApiFailure.Http(403, "FORBIDDEN", null, null)
                    testOrganization(resource.identity.workspaceId)
                }
            },
        ) { model, _ ->
            runCurrent()
            assertEquals(SessionStage.Ready, model.uiState.value.stage)

            failOrganization = true
            auth.available = emptyList()
            auth.state.value =
                auth.state.value.copy(
                    membershipAccess = listOf(MembershipAccess("org-a", "org:member", emptyList())),
                )
            runCurrent()
            assertEquals(SessionStage.AccessRemoved, model.uiState.value.stage)

            auth.refreshedMembership = { null }
            model.retry(model.uiState.value.generation)
            runCurrent()
            val empty = model.uiState.value
            assertEquals(0, createCalls)
            assertEquals(SessionStage.ChooseWorkspace, empty.stage)
            assertTrue(empty.memberships.isEmpty())
            assertTrue(empty.canCreateWorkspace)

            model.retry(empty.generation)
            runCurrent()
            assertEquals(0, createCalls)
            assertEquals(SessionStage.ChooseWorkspace, model.uiState.value.stage)
        }
    }

    @Test
    fun inAppWorkspaceChooserRefreshesInvitationsJoinsAndCreatesAcrossMembershipAccessUpdates() {
        val auth =
            TestAuthentication(
                testAuthenticationState()
                    .copy(
                        membershipAccess =
                            listOf(MembershipAccess("org-a", "org:member", emptyList())),
                    ),
            )
        val invitation = WorkspaceInvitation("inv-2", "org-team", "Team Workspace", "org:member")
        auth.canCreateWorkspaceValue = true
        var invitationReads = 0
        auth.pendingInvitationsAction = {
            invitationReads++
            auth.pendingInvitationsList
        }
        val originalAccept = auth.acceptInvitationAction
        auth.acceptInvitationAction = { session, id ->
            val workspaceId = originalAccept(session, id)
            auth.state.value =
                auth.state.value.copy(
                    membershipAccess =
                        listOf(
                            MembershipAccess("org-a", "org:member", emptyList()),
                            MembershipAccess(workspaceId, invitation.role, emptyList()),
                        ),
                )
            workspaceId
        }
        val createdFlags = mutableListOf<Boolean>()
        val originalCreate = auth.createWorkspaceAction
        auth.createWorkspaceAction = { session, name, deterministic ->
            createdFlags += deterministic
            val created = originalCreate(session, name, deterministic)
            auth.state.value =
                auth.state.value.copy(
                    membershipAccess =
                        auth.state.value.membershipAccess.orEmpty() +
                            MembershipAccess(created.id, created.role, emptyList()),
                )
            created
        }
        check(auth) { model, _ ->
            runCurrent()
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertTrue(model.uiState.value.canCreateWorkspace)
            assertTrue(model.uiState.value.invitations.isEmpty())
            assertEquals(0, invitationReads)

            auth.pendingInvitationsList = listOf(invitation)
            model.refreshWorkspaceChooser(model.uiState.value.generation)
            runCurrent()
            assertEquals(1, invitationReads)
            assertEquals(listOf(invitation), model.uiState.value.invitations)

            model.acceptInvitation(invitation.id, model.uiState.value.generation)
            runCurrent()
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertEquals("org-team", model.uiState.value.ready?.identity?.workspaceId)

            model.createWorkspace(model.uiState.value.generation)
            runCurrent()
            assertEquals(listOf(false), createdFlags)
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertEquals("org-created-1", model.uiState.value.ready?.identity?.workspaceId)

            auth.createWorkspaceAction = { _, _, _ -> throw WorkspaceCreationForbiddenException() }
            model.createWorkspace(model.uiState.value.generation)
            runCurrent()
            val afterDenied = model.uiState.value
            assertEquals(SessionStage.Ready, afterDenied.stage)
            assertFalse(afterDenied.canCreateWorkspace)
            assertEquals(
                WorkspaceSwitch(
                    CREATE_WORKSPACE_TARGET,
                    failed = true,
                    kind = WorkspaceSwitchKind.Create,
                ),
                afterDenied.workspaceSwitch,
            )
        }
    }

    @Test
    fun inAppJoinActivationFailureAfterMembershipAccessUpdateKeepsActiveWorkspaceFunctional() {
        val auth =
            TestAuthentication(
                testAuthenticationState()
                    .copy(
                        membershipAccess =
                            listOf(MembershipAccess("org-a", "org:member", emptyList())),
                    ),
            )
        val invitation = WorkspaceInvitation("inv-fail", "org-team", "Team Workspace", "org:member")
        auth.pendingInvitationsList = listOf(invitation)
        val originalAccept = auth.acceptInvitationAction
        auth.acceptInvitationAction = { session, id ->
            val workspaceId = originalAccept(session, id)
            auth.state.value =
                auth.state.value.copy(
                    membershipAccess =
                        listOf(
                            MembershipAccess("org-a", "org:member", emptyList()),
                            MembershipAccess(workspaceId, invitation.role, emptyList()),
                        ),
                )
            workspaceId
        }
        val originalSelect = auth.selectAction
        var failSelect = true
        auth.selectAction = { session, workspaceId ->
            if (failSelect) error("activation failed")
            originalSelect(session, workspaceId)
        }
        check(auth) { model, resources ->
            runCurrent()
            val initial = requireNotNull(model.uiState.value.ready)
            model.refreshWorkspaceChooser(model.uiState.value.generation)
            runCurrent()
            assertEquals(listOf(invitation), model.uiState.value.invitations)

            model.acceptInvitation(invitation.id, model.uiState.value.generation)
            runCurrent()
            val failed = model.uiState.value
            assertSame(initial, failed.ready)
            assertFalse(resources.single().closed)
            assertTrue(failed.invitations.isEmpty())
            assertTrue(failed.memberships.any { it.id == "org-team" })
            assertEquals(
                WorkspaceSwitch(
                    invitationTargetKey(invitation.id),
                    failed = true,
                    kind = WorkspaceSwitchKind.Join,
                    workspaceId = "org-team",
                ),
                failed.workspaceSwitch,
            )
            assertEquals("test-token", resources.single().tokens.token())

            failSelect = false
            model.chooseWorkspace("org-team", failed.generation)
            runCurrent()
            assertTrue(resources.first().closed)
            assertEquals("org-team", model.uiState.value.ready?.identity?.workspaceId)
        }
    }

    @Test
    fun inAppCreateActivationFailureAfterMembershipAccessUpdateKeepsActiveWorkspaceFunctional() {
        val auth =
            TestAuthentication(
                testAuthenticationState()
                    .copy(
                        membershipAccess =
                            listOf(MembershipAccess("org-a", "org:member", emptyList())),
                    ),
            )
        auth.canCreateWorkspaceValue = true
        val originalCreate = auth.createWorkspaceAction
        auth.createWorkspaceAction = { session, name, deterministic ->
            val created = originalCreate(session, name, deterministic)
            auth.state.value =
                auth.state.value.copy(
                    membershipAccess =
                        auth.state.value.membershipAccess.orEmpty() +
                            MembershipAccess(created.id, created.role, emptyList()),
                )
            created
        }
        val originalSelect = auth.selectAction
        var failSelect = true
        auth.selectAction = { session, workspaceId ->
            if (failSelect) error("activation failed")
            originalSelect(session, workspaceId)
        }
        check(auth) { model, resources ->
            runCurrent()
            val initial = requireNotNull(model.uiState.value.ready)

            model.createWorkspace(model.uiState.value.generation)
            runCurrent()
            val failed = model.uiState.value
            assertSame(initial, failed.ready)
            assertFalse(resources.single().closed)
            assertTrue(failed.memberships.any { it.id == "org-created-1" })
            assertEquals(
                WorkspaceSwitch(
                    CREATE_WORKSPACE_TARGET,
                    failed = true,
                    kind = WorkspaceSwitchKind.Create,
                ),
                failed.workspaceSwitch,
            )
            assertEquals("test-token", resources.single().tokens.token())

            failSelect = false
            model.chooseWorkspace("org-created-1", failed.generation)
            runCurrent()
            assertTrue(resources.first().closed)
            assertEquals("org-created-1", model.uiState.value.ready?.identity?.workspaceId)
        }
    }

    @Test
    fun inFlightEntryCheckIgnoresCreateAndJoinActions() {
        val auth = TestAuthentication(testAuthenticationState(workspace = null))
        auth.available = emptyList()
        auth.canCreateWorkspaceValue = false
        val checkGate = CompletableDeferred<Unit>()
        var createCalls = 0
        var acceptCalls = 0
        var selectCalls = 0
        auth.createWorkspaceAction = { _, _, _ ->
            createCalls++
            error("Should not create during an in-flight check")
        }
        auth.acceptInvitationAction = { _, _ ->
            acceptCalls++
            error("Should not join during an in-flight check")
        }
        auth.selectAction = { _, _ ->
            selectCalls++
            error("Should not select during an in-flight check")
        }
        check(auth) { model, _ ->
            runCurrent()
            val empty = model.uiState.value
            assertEquals(SessionStage.ChooseWorkspace, empty.stage)

            val existing = WorkspaceMembership("org-a", "Workspace A", "org:member")
            val invitation = WorkspaceInvitation("inv-1", "org-inv", "Invited", "org:member")
            auth.available = listOf(existing)
            auth.canCreateWorkspaceValue = true
            auth.pendingInvitationsList = listOf(invitation)
            model.retry(empty.generation)
            runCurrent()
            val withActions = model.uiState.value
            assertEquals(listOf(existing), withActions.memberships)
            assertEquals(listOf(invitation), withActions.invitations)
            assertTrue(withActions.canCreateWorkspace)

            auth.refreshAction = { checkGate.await() }
            model.retry(withActions.generation)
            runCurrent()
            val checking = model.uiState.value
            assertTrue(checking.checkingWorkspace)

            model.createWorkspace(checking.generation)
            model.acceptInvitation(invitation.id, checking.generation)
            model.chooseWorkspace(existing.id, checking.generation)
            runCurrent()
            assertEquals(0, createCalls)
            assertEquals(0, acceptCalls)
            assertEquals(0, selectCalls)

            checkGate.complete(Unit)
            runCurrent()
            assertFalse(model.uiState.value.checkingWorkspace)
        }
    }

    @Test
    fun inAppCreateCancelsInFlightStartupMembershipLoadAndPreservesCreatedWorkspace() {
        val auth =
            TestAuthentication(
                testAuthenticationState()
                    .copy(
                        membershipAccess =
                            listOf(MembershipAccess("org-a", "org:member", emptyList())),
                    ),
            )
        auth.canCreateWorkspaceValue = true
        val membershipsGate = CompletableDeferred<List<WorkspaceMembership>>()
        var membershipCalls = 0
        var membershipsCancelled = false
        var invitationReads = 0
        auth.membershipsAction = {
            membershipCalls++
            try {
                membershipsGate.await()
            } catch (cancelled: CancellationException) {
                membershipsCancelled = true
                throw cancelled
            }
        }
        auth.pendingInvitationsAction = {
            invitationReads++
            auth.pendingInvitationsList
        }
        auth.selectAction = { _, _ -> error("activation failed") }
        check(auth) { model, _ ->
            runCurrent()
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertEquals(1, membershipCalls)
            assertEquals(0, invitationReads)

            model.createWorkspace(model.uiState.value.generation)
            runCurrent()
            assertTrue(membershipsCancelled)
            assertTrue(model.uiState.value.memberships.any { it.id == "org-created-1" })
            assertEquals(
                WorkspaceSwitch(
                    CREATE_WORKSPACE_TARGET,
                    failed = true,
                    kind = WorkspaceSwitchKind.Create,
                ),
                model.uiState.value.workspaceSwitch,
            )

            membershipsGate.complete(
                listOf(WorkspaceMembership("org-a", "Workspace A", "org:member")),
            )
            runCurrent()
            assertTrue(model.uiState.value.memberships.any { it.id == "org-created-1" })
            assertEquals(0, invitationReads)
        }
    }

    @Test
    fun startupMembershipRemovalFetchesPendingInvitationsForChooseWorkspace() {
        val auth =
            TestAuthentication(
                testAuthenticationState()
                    .copy(
                        membershipAccess =
                            listOf(MembershipAccess("org-a", "org:member", emptyList())),
                    ),
            )
        val invitation = WorkspaceInvitation("inv-removed", "org-next", "Next Team", "org:member")
        auth.available = emptyList()
        auth.pendingInvitationsList = listOf(invitation)
        auth.canCreateWorkspaceValue = true
        var invitationReads = 0
        auth.pendingInvitationsAction = {
            invitationReads++
            auth.pendingInvitationsList
        }
        check(auth) { model, _ ->
            runCurrent()
            val state = model.uiState.value
            assertEquals(1, invitationReads)
            assertEquals(SessionStage.ChooseWorkspace, state.stage)
            assertEquals(listOf(invitation), state.invitations)
            assertTrue(state.canCreateWorkspace)
        }
    }

    @Test
    fun inAppSwitchFailureAfterMembershipAccessUpdateKeepsActiveWorkspaceFunctional() {
        val auth =
            TestAuthentication(
                testAuthenticationState()
                    .copy(
                        membershipAccess =
                            listOf(MembershipAccess("org-a", "org:member", emptyList())),
                    ),
            )
        val originalSelect = auth.selectAction
        var failSelect = true
        auth.selectAction = { session, workspaceId ->
            if (failSelect) {
                auth.state.value =
                    auth.state.value.copy(
                        membershipAccess =
                            listOf(
                                MembershipAccess("org-a", "org:member", emptyList()),
                                MembershipAccess("org-c", "org:member", emptyList()),
                            ),
                    )
                error("switch failed")
            }
            originalSelect(session, workspaceId)
        }
        check(auth) { model, resources ->
            runCurrent()
            val initial = requireNotNull(model.uiState.value.ready)

            model.chooseWorkspace("org-b", model.uiState.value.generation)
            runCurrent()
            val failed = model.uiState.value
            assertSame(initial, failed.ready)
            assertFalse(resources.single().closed)
            assertEquals(WorkspaceSwitch("org-b", failed = true), failed.workspaceSwitch)
            assertEquals("test-token", resources.single().tokens.token())

            failSelect = false
            model.chooseWorkspace("org-b", failed.generation)
            runCurrent()
            assertTrue(resources.first().closed)
            assertEquals("org-b", model.uiState.value.ready?.identity?.workspaceId)
        }
    }

    @Test
    fun failedEntryActionReplacedByNewSignInPreservesReplacementEntryActionGuard() {
        val auth = TestAuthentication(testAuthenticationState("user-a", "session-a", null))
        val replacementState = testAuthenticationState("user-b", "session-b", null)
        auth.available = emptyList()
        auth.canCreateWorkspaceValue = true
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
                try {
                    createGateB.await()
                } catch (cancelled: CancellationException) {
                    cancelledB = true
                    throw cancelled
                }
                auth.available = listOf(createdB)
                createdB
            }
        }
        check(auth, immediateMain = true) { model, _ ->
            createGateA.complete(Unit)
            assertEquals(1, createCallsForB)

            auth.state.value =
                replacementState.copy(
                    membershipAccess = listOf(MembershipAccess("org-b", "org:admin", null)),
                )
            assertFalse(cancelledB)
            assertEquals(1, createCallsForB)

            createGateB.complete(Unit)
            runCurrent()
            assertFalse(cancelledB)
            assertEquals(1, createCallsForB)
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertEquals("org-b", model.uiState.value.ready?.identity?.workspaceId)
        }
    }

    @Test
    fun foregroundDoesNotStartDuplicateMembershipLoadWhileChooserRefreshIsActive() {
        val auth =
            TestAuthentication(
                testAuthenticationState()
                    .copy(
                        membershipAccess =
                            listOf(MembershipAccess("org-a", "org:member", emptyList())),
                    ),
            )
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
        check(auth) { model, _ ->
            runCurrent()
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertEquals(1, membershipCalls)

            model.refreshWorkspaceChooser(model.uiState.value.generation)
            runCurrent()
            assertEquals(2, membershipCalls)

            model.foregroundChanged(true)
            runCurrent()
            assertEquals(2, membershipCalls)

            chooserGate.complete(auth.available)
            runCurrent()
            assertEquals(auth.available, model.uiState.value.memberships)
            assertEquals(2, membershipCalls)
        }
    }

    @Test
    fun workspaceCreationForbiddenPersistsAcrossChooserRefreshAndSwitchUntilNewSignIn() {
        val auth = TestAuthentication()
        auth.canCreateWorkspaceValue = true
        auth.createWorkspaceAction = { _, _, _ -> throw WorkspaceCreationForbiddenException() }
        check(auth) { model, _ ->
            runCurrent()
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertTrue(model.uiState.value.canCreateWorkspace)

            model.createWorkspace(model.uiState.value.generation)
            runCurrent()
            assertFalse(model.uiState.value.canCreateWorkspace)

            model.refreshWorkspaceChooser(model.uiState.value.generation)
            runCurrent()
            assertFalse(model.uiState.value.canCreateWorkspace)

            model.chooseWorkspace("org-b", model.uiState.value.generation)
            runCurrent()
            assertEquals("org-b", model.uiState.value.ready?.identity?.workspaceId)
            assertFalse(model.uiState.value.canCreateWorkspace)

            auth.state.value = testAuthenticationState("user-a", "session-b", "org-a")
            runCurrent()
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertTrue(model.uiState.value.canCreateWorkspace)
        }
    }

    @Test
    fun emptyEntryCheckReevaluatesWorkspaceCreationEligibilityAfterForbiddenAutoCreate() {
        val auth = TestAuthentication(testAuthenticationState(workspace = null))
        auth.available = emptyList()
        auth.canCreateWorkspaceValue = true
        auth.createWorkspaceAction = { _, _, _ -> throw WorkspaceCreationForbiddenException() }
        check(auth) { model, _ ->
            runCurrent()
            val denied = model.uiState.value
            assertEquals(SessionStage.ChooseWorkspace, denied.stage)
            assertFalse(denied.canCreateWorkspace)

            auth.refreshAction = { auth.canCreateWorkspaceValue = false }
            model.retry(denied.generation)
            runCurrent()
            assertFalse(model.uiState.value.canCreateWorkspace)

            auth.refreshAction = { auth.canCreateWorkspaceValue = true }
            model.retry(model.uiState.value.generation)
            runCurrent()
            assertTrue(model.uiState.value.canCreateWorkspace)
        }
    }
}
