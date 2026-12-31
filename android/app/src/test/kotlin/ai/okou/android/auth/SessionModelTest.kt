@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.auth

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.*
import ai.okou.android.chat.*
import ai.okou.android.chat.ChatListFilter as Filter
import ai.okou.android.chat.RemoteDeviceActionModel as ActionModel
import ai.okou.android.connectors.*
import ai.okou.android.entry.AppEntryAction
import ai.okou.android.entry.AppEntryInbox
import ai.okou.android.entry.AppEntryRequest
import ai.okou.android.instructions.*
import ai.okou.android.preferences.*
import ai.okou.android.push.*
import ai.okou.android.remotedevices.RemoteDeviceDuration
import ai.okou.android.settings.*
import ai.okou.android.share.IncomingShare
import ai.okou.android.share.IncomingShareInbox
import androidx.lifecycle.*
import java.io.*
import java.util.concurrent.*
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test

class SessionWorkspaceSendTest : SessionModelTestFixture() {
    private fun failingComposerService(
        onSend: (SendRequestVariant4) -> Unit = {},
        onObserve: (String, String) -> TextDisposition? = { _, _ -> null },
    ) =
        object : ChatComposerService by TestChatComposerService() {
            override suspend fun newChatReady() = true

            override suspend fun saveComposerDraft(target: ServerDraftTarget, text: String) = Unit

            override suspend fun sendFirstInput(request: SendRequestVariant4): AcceptedInput {
                onSend(request)
                throw httpError(503)
            }

            override suspend fun observeInput(threadId: String, eventId: String) =
                InputObservation(threadId, eventId, onObserve(threadId, eventId))
        }

    private fun TestScope.openAndSend(model: SessionModel, target: ComposerTarget, text: String) =
        model.readyWorkspace().composer.also { composer ->
            step { composer.open(target) }
            step {
                composer.edit(target, text)
                composer.send(target)
            }
        }

    @Test
    fun workspaceDenialEndsPendingFirstSendEvenWhenTheSameSessionRecovers() {
        var denyOrganization = false
        verifyFirstSendEndsOnAccessLoss(
            Stage.AccessRemoved,
            configure = { resource ->
                resource.update = { throw httpError(401) }
                resource.verifyOrganization = {
                    if (denyOrganization) throw httpError(403, "FORBIDDEN")
                    testOrganization(resource.identity.workspaceId)
                }
            },
            beforeRetry = { denyOrganization = false },
        ) { model, _ ->
            denyOrganization = true
            model.selectBlueHorizon()
        }
    }

    @Test
    fun missingMembershipEndsPendingFirstSendEvenWhenTheSameSessionRecovers() =
        verifyFirstSendEndsOnAccessLoss(Stage.ChooseWorkspace) { _, auth ->
            auth.available = emptyList()
            auth.setAccess()
        }

    @Test
    fun deferredMembershipListEndsPendingFirstSendWhenItRemovesTheOpenWorkspace() {
        val auth = memberAuth()
        val memberships = CompletableDeferred<List<WorkspaceMembership>>()
        auth.membershipsAction = { memberships.await() }
        verifyFirstSendEndsOnAccessLoss(Stage.ChooseWorkspace, auth) { _, current ->
            current.membershipsAction = { current.available }
            memberships.complete(current.available.filter { it.id != "org-a" })
        }
    }

    private fun verifyFirstSendEndsOnAccessLoss(
        expectedStage: Stage,
        auth: TestAuthentication = TestAuthentication(),
        configure: (Resource) -> Unit = {},
        beforeRetry: () -> Unit = {},
        loseAccess: (SessionModel, TestAuthentication) -> Unit,
    ) {
        val memberships = auth.available
        val submissions = mutableListOf<SendRequestVariant4>()
        val observations = mutableListOf<Pair<String, String>>()
        val service =
            failingComposerService(onSend = { submissions += it }) { threadId, eventId ->
                observations += threadId to eventId
                null
            }
        check(auth, configure, composerService = service) { model, _ ->
            runCurrent()
            val original = model.readyWorkspace()
            val target = ComposerTarget()
            val composer = openAndSend(model, target, "Original message")
            val first = submissions.single()
            assertEquals(first.clientEventId, composer.uiState.value.entry(target).pending?.eventId)
            step { composer.edit(target, "Newer draft") }
            step { loseAccess(model, auth) }
            val _ = model.assertRetired(expectedStage)
            auth.available = memberships
            beforeRetry()
            step { model.retry() }
            val recovered = model.readyWorkspace()
            assertEquals(original.identity.sessionId, recovered.identity.sessionId)
            step { recovered.composer.open(target) }
            advanceAndRun(6_000)
            val entry = recovered.composer.uiState.value.entry(target)
            assertEquals("Newer draft", entry.text)
            assertNull(entry.pending)
            assertEquals(listOf(first), submissions)
            assertTrue(observations.isEmpty())
        }
    }
}

class SessionWorkspaceIntegrationTest : SessionModelTestFixture() {
    private fun <T : ViewModel> T.trackIn(jobs: MutableList<Job>) = also {
        viewModelScope.coroutineContext[Job]?.let(jobs::add)
    }

    private val codexResetRequest =
        CodexResetRequest(
            "22222222-2222-4222-8222-222222222222",
            "33333333-3333-4333-8333-333333333333",
        )
    private val codexSubscriptionPath = "/api/me/subscriptions/${codexResetRequest.accountId}"
    private val codexResetPath =
        "/api/me/model-provider-accounts/${codexResetRequest.accountId}/subscription-reset"

    @Test
    fun reauthorizationReloadsCanonicalAccountStateAfterInterruptedSubmission() {
        ChatListApiFixture().use { fixture ->
            val submissionStarted = CompletableDeferred<Unit>()
            val releaseSubmission = CountDownLatch(1)
            val writes = CopyOnWriteArrayList<String>()
            fixture.commandResponse = { call ->
                when (call.path) {
                    codexSubscriptionPath -> codexSubscription(if (writes.isEmpty()) 1 else 0)
                    codexResetPath -> {
                        writes += resetKey(call)
                        if (writes.size == 1) {
                            submissionStarted.complete(Unit)
                            check(releaseSubmission.await(5, TimeUnit.SECONDS))
                        }
                        """{"outcome":"alreadyRedeemed"}""".toJsonResponse()
                    }
                    else -> null
                }
            }
            val trackedScopes = mutableListOf<Job>()
            check(
                configure = {
                    it.conversationActions = fixture.service.conversationActions
                    it.update = { throw ApiFailure.Unauthenticated() }
                },
                afterClear = { fixture.close() },
                extraScopes = { trackedScopes },
            ) { model, _ ->
                releaseLatches(releaseSubmission) {
                    runCurrent()
                    val original = model.readyWorkspace()
                    val originalCards = requireNotNull(original.actionCards).trackIn(trackedScopes)
                    val actions = requireNotNull(originalCards.codexResets)
                    actions.reset(
                        codexResetRequest,
                        requireNotNull(actions.readAccount().readyReview),
                    )
                    submissionStarted.await()

                    runStep { original.preferences.selectColorTheme(MemberColorTheme.BLUE_HORIZON) }
                    assertEquals(SessionStage.AccessRemoved, model.uiState.value.stage)
                    step { model.retry() }
                    val ready = model.readyWorkspace()
                    assertEquals(original.identity, ready.identity)
                    val readyCards = requireNotNull(ready.actionCards).trackIn(trackedScopes)
                    val resumed =
                        requireNotNull(readyCards.codexResets).also { assertNotSame(actions, it) }
                    releaseSubmission.countDown()
                    val reloaded = resumed.readAccount()
                    assertEquals(CodexResetModel.Phase.Ready, reloaded.phase)
                    assertEquals(0L, reloaded.account?.subscriptionResetCredits)
                    assertEquals(listOf(codexResetRequest.idempotencyKey), writes.toList())
                }
            }
        }
    }

    private suspend fun CodexResetModel.readAccount(): CodexResetModel.Entry {
        activate(codexResetRequest)
        return observe(codexResetRequest).first { it.phase != CodexResetModel.Phase.Reading }
    }

    private fun resetKey(call: RecordedRequest): String =
        parseJsonObject(call.body.readUtf8()).str("idempotencyKey")

    private fun codexSubscription(credits: Int) =
        """{"id":"${codexResetRequest.accountId}","type":"codex-oauth-token","framework":"codex","accountEmail":"codex@example.test","createdAt":"2026-12-07T00:00:00Z","updatedAt":"2026-12-08T00:00:00Z","needsReconnect":false,"lastRefreshErrorCode":null,"subscriptionResetSupported":true,"subscriptionResetCredits":$credits}"""
            .toJsonResponse()

    private fun instructionsSnapshot(content: String) =
        PersonalInstructions("org-a", "user-a", content, "2026-12-07T00:00:00Z", "v1")

    private fun TestScope.primeInstructions(model: SessionModel, expected: String): ReadyWorkspace {
        step { model.foregroundChanged(true) }
        return model.readyWorkspace().also { ready ->
            step { ready.instructions.open() }
            assertEquals(expected, ready.instructions.uiState.value.saved?.content)
            ready.instructions.closePanel()
        }
    }

    private fun TestScope.assertInstructionsEvictedAndReloaded(
        model: SessionModel,
        reloaded: PersonalInstructions,
        setHeld: (CompletableDeferred<PersonalInstructions>) -> Unit,
        checkStartedAt: Boolean = false,
        closeAfter: Boolean = false,
        recover: () -> Unit,
    ) {
        val reload = CompletableDeferred<PersonalInstructions>()
        setHeld(reload)
        step { recover() }
        val instructions = model.readyWorkspace().instructions
        step { instructions.open() }
        assertNull(instructions.uiState.value.saved)
        assertEquals(InstructionsPhase.Loading, instructions.uiState.value.phase)
        if (checkStartedAt) assertNotNull(instructions.uiState.value.initialReadStartedAt)
        step { reload.complete(reloaded) }
        assertEquals(reloaded.content, instructions.uiState.value.saved?.content)
        if (closeAfter) instructions.closePanel()
    }

    @Test
    fun workspaceSessionFailureEvictsApplicationScopedInstructionsMemorySnapshot() {
        val auth = memberAuth()
        val savedInstructions = instructionsSnapshot("Cached instructions")
        var heldInstructions: CompletableDeferred<PersonalInstructions>? = null
        var rejectPreferenceWrite = false
        check(
            auth,
            configure = { resource ->
                resource.personalInstructions.read = {
                    heldInstructions?.await() ?: savedInstructions
                }
                resource.update = { if (rejectPreferenceWrite) throw ApiFailure.Unauthenticated() }
            },
        ) { model, _ ->
            val ready = primeInstructions(model, "Cached instructions")

            // Confirmed session loss on an unrelated workspace surface retires the session and
            // evicts the application-scoped PersonalInstructionsDraftStore 10-minute snapshot.
            rejectPreferenceWrite = true
            step { ready.preferences.selectColorTheme(MemberColorTheme.BLUE_HORIZON) }
            assertEquals(SessionStage.AccessRemoved, model.uiState.value.stage)

            rejectPreferenceWrite = false
            assertInstructionsEvictedAndReloaded(
                model,
                savedInstructions.copy(content = "Reloaded instructions", version = "v2"),
                { heldInstructions = it },
                checkStartedAt = true,
            ) {
                model.retry()
            }
        }
    }

    @Test
    fun membershipPermissionChangeAndWorkspaceLossInSameSignInEvictInstructionsSnapshot() {
        val initialAccess = MembershipAccess("org-a", "org:admin", listOf("org:instructions:read"))
        val updatedAccess = memberAccess()
        val baseState = testAuthenticationState().copy(membershipAccess = listOf(initialAccess))
        val auth = TestAuthentication(baseState)
        val savedInstructions = instructionsSnapshot("Admin instructions")
        var heldInstructions: CompletableDeferred<PersonalInstructions>? = null
        check(
            auth,
            configure = { resource ->
                resource.personalInstructions.read = {
                    heldInstructions?.await() ?: savedInstructions
                }
            },
        ) { model, _ ->
            primeInstructions(model, "Admin instructions")

            // Changing membershipAccess and back within the same sign-in must not restore the
            // pre-revocation confirmed snapshot from before the intermediate permission change.
            auth.state.value = baseState.copy(membershipAccess = listOf(updatedAccess))
            runCurrent()

            assertInstructionsEvictedAndReloaded(
                model,
                savedInstructions.copy(content = "Refreshed after re-grant", version = "v2"),
                { heldInstructions = it },
                closeAfter = true,
            ) {
                auth.state.value = baseState.copy(membershipAccess = listOf(initialAccess))
            }

            // Losing active workspaceId (choosingWorkspace) in the same sign-in also evicts the
            // workspace's confirmed memory snapshot.
            val choosingSession =
                checkNotNull(baseState.session).copy(workspaceId = null, choosingWorkspace = true)
            auth.state.value = baseState.copy(complete = false, session = choosingSession)
            runCurrent()
            assertEquals(SessionStage.ChooseWorkspace, model.uiState.value.stage)

            assertInstructionsEvictedAndReloaded(
                model,
                savedInstructions.copy(content = "Reloaded after workspace return", version = "v3"),
                { heldInstructions = it },
            ) {
                auth.state.value = baseState
            }
        }
    }

    private val remoteDeviceRequest =
        RemoteDeviceRequest(
            "11111111-1111-4111-8111-111111111111",
            "22222222-2222-4222-8222-222222222222",
            "33333333-3333-4333-8333-333333333333",
            "Check the desktop",
            "Continue checking the desktop",
        )

    @Test
    fun foregroundWorkspaceReauthorizationResumesTheConfirmedGrant() {
        val auth = TestAuthentication()
        val backend = DeviceBackend(remoteDeviceRequest.deviceId)
        check(auth, configure = { it.remoteDevices = backend }, composerService = backend) {
            model,
            resources ->
            val original = confirmGrantAndLoseSession(model)
            assertTrue(resources.single().closed)
            assertEquals(listOf(remoteDeviceRequest.deviceId), backend.grants)

            val signedIn = auth.state.value
            auth.refreshAction = { throw httpError(503) }
            step { model.foregroundChanged(true) }
            step { auth.state.value = signedIn.copy(failed = true) }
            step { auth.state.value = signedIn }
            assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)
            assertTrue(model.uiState.value.working)
            step { model.foregroundChanged(false) }
            step { model.foregroundChanged(true) }
            assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)
            assertTrue(model.uiState.value.working)

            auth.refreshAction = {}
            backend.recoverAuthorization()
            step { model.foregroundChanged(false) }
            step { model.foregroundChanged(true) }
            val ready = model.readyWorkspace()
            val actions = requireNotNull(ready.actionCards?.remoteDeviceActions)
            assertEquals(original.identity, ready.identity)
            assertNotSame(original.actionCards?.remoteDeviceActions, actions)

            step { actions.activate(remoteDeviceRequest) }

            val actualStatus = actions.currentState(remoteDeviceRequest).status
            assertEquals(ActionModel.Status.Allowed, actualStatus)
            step { actions.continueAccess(remoteDeviceRequest) }

            val actual = actions.currentState(remoteDeviceRequest).status
            assertEquals(ActionModel.Status.Allowed, actual)
            assertEquals(FollowupState.Sent, actions.currentState(remoteDeviceRequest).followup)
            assertEquals(listOf(remoteDeviceRequest.deviceId), backend.grants)
            val expected = listOf(remoteDeviceRequest.actionId, remoteDeviceRequest.actionId)
            assertEquals(expected, backend.sends)
        }
    }

    @Test
    fun reauthorizationRecoversCanonicalGrantStateFromServer() {
        val grantResponse = CompletableDeferred<Unit>()
        val backend =
            DeviceBackend(remoteDeviceRequest.deviceId).apply {
                beforeGrantResponse = { grantResponse.await() }
            }
        check(
            configure = {
                it.remoteDevices = backend
                it.update = { throw ApiFailure.Unauthenticated() }
            },
            composerService = backend,
        ) { model, resources ->
            runCurrent()
            val original = model.readyWorkspace()
            val actions = requireNotNull(original.actionCards?.remoteDeviceActions)
            step { actions.activate(remoteDeviceRequest) }
            step { actions.allow(actions.currentState(remoteDeviceRequest).choice) }
            val actualStatus = actions.currentState(remoteDeviceRequest).status
            assertEquals(ActionModel.Status.Approving, actualStatus)

            step { original.preferences.selectColorTheme(MemberColorTheme.BLUE_HORIZON) }
            assertEquals(SessionStage.AccessRemoved, model.uiState.value.stage)
            assertTrue(resources.single().closed)
            grantResponse.complete(Unit)
            backend.policy = RemoteDevicePolicyAction.ALLOW
            step { model.retry() }

            val ready = model.readyWorkspace()
            val recovered = requireNotNull(ready.actionCards?.remoteDeviceActions)
            assertEquals(original.identity, ready.identity)
            step { recovered.activate(remoteDeviceRequest) }
            val actual = recovered.currentState(remoteDeviceRequest).status
            assertEquals(ActionModel.Status.Allowed, actual)
            assertEquals(listOf(remoteDeviceRequest.deviceId), backend.grants)
            assertTrue(backend.sends.isEmpty())
        }
    }

    @Test
    fun authorizationScopeChangeDiscardsTheOldGrantOutcome() {
        val auth = TestAuthentication()
        val backend = DeviceBackend(remoteDeviceRequest.deviceId)
        check(auth, configure = { it.remoteDevices = backend }, composerService = backend) {
            model,
            _ ->
            val original = confirmGrantAndLoseSession(model)
            backend.recoverAuthorization()
            backend.policy = RemoteDevicePolicyAction.ASK
            step { auth.setAccess(memberAccess()) }

            val ready = model.readyWorkspace()
            val actions = requireNotNull(ready.actionCards?.remoteDeviceActions)
            assertNotEquals(original.identity.authorizationScope, ready.identity.authorizationScope)
            step { actions.activate(remoteDeviceRequest) }

            assertEquals(ActionModel.Status.Ready, actions.currentState(remoteDeviceRequest).status)
            assertEquals(listOf(remoteDeviceRequest.actionId), backend.sends)
        }
    }

    private fun TestScope.confirmGrantAndLoseSession(model: SessionModel): ReadyWorkspace {
        runCurrent()
        val ready = model.readyWorkspace()
        val actions = requireNotNull(ready.actionCards?.remoteDeviceActions)
        step { actions.activate(remoteDeviceRequest) }
        step { actions.allow(actions.currentState(remoteDeviceRequest).choice) }
        assertEquals(SessionStage.AccessRemoved, model.uiState.value.stage)
        return ready
    }

    private class DeviceBackend(private val deviceId: String) :
        RemoteDeviceActionService, ChatComposerService by TestChatComposerService() {
        val grants = mutableListOf<String>()
        val sends = mutableListOf<String>()
        var beforeGrantResponse: suspend () -> Unit = {}
        var policy = RemoteDevicePolicyAction.ASK
        private var acceptsFollowup = false

        override suspend fun remoteDeviceDirectory() =
            RemoteDeviceDirectorySnapshot(
                listOf(testControlDevice(deviceId, action = policy)),
            )

        override suspend fun hostPresence(hostId: String) = error("Unexpected host $hostId")

        override suspend fun approveAccess(
            request: RemoteDeviceRequest,
            target: RemoteDeviceAccessTarget,
            duration: RemoteDeviceDuration,
            requireCurrent: () -> Unit,
        ) {
            requireCurrent()
            assertEquals(RemoteDeviceAccessTarget.CONTROL, target)
            assertNull(request.batch)
            grants += request.deviceId
            beforeGrantResponse()
            policy = RemoteDevicePolicyAction.ALLOW
        }

        override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
            val eventId = requireNotNull(request.clientEventId)
            sends += eventId
            if (!acceptsFollowup) throw ApiFailure.Unauthenticated()
            return AcceptedInput(requireNotNull(request.threadId))
        }

        fun recoverAuthorization() {
            acceptsFollowup = true
        }
    }

    @Test
    fun signOutIncompleteSignInAndReplacementDiscardWorkspaceMemory() {
        val signedIn = testAuthenticationState()
        val intervening =
            listOf(
                signedOut(),
                signedIn.copy(complete = false),
                testAuthenticationState(session = "replacement-session"),
                testAuthenticationState(user = "replacement-user"),
            )
        for (snapshot in intervening) {
            val auth = TestAuthentication(signedIn)
            check(auth, configure = { it.update = { awaitCancellation() } }) { model, _ ->
                runCurrent()
                rememberWorkspace(model)
                step { auth.state.value = snapshot }
                step { auth.state.value = signedIn }
                assertWorkspaceMemory(model, retained = false)
            }
        }
    }

    @Test
    fun sameSignInRetainsWorkspaceMemoryAcrossSwitchAndTransientFailure() {
        val auth = TestAuthentication()
        check(auth, configure = { it.update = { awaitCancellation() } }) { model, _ ->
            runCurrent()
            rememberWorkspace(model)
            val signedIn = auth.state.value
            step { auth.state.value = signedIn.copy(failed = true) }
            assertEquals(SessionStage.Unavailable, model.uiState.value.stage)
            step { auth.state.value = testAuthenticationState(workspace = "org-b") }
            assertWorkspaceMemory(model, retained = false)
            step { auth.state.value = signedIn }
            assertWorkspaceMemory(model, retained = true)
        }
    }

    @Test
    fun workspaceDenialEvictsOnlyThatWorkspaceAndUnauthenticatedEvictsTheWholeSignIn() {
        for (failure in
            listOf(
                httpError(401),
                httpError(403),
                httpError(404),
                httpError(403, "FORBIDDEN"),
                httpError(404, "NOT_FOUND"),
                ApiFailure.Unauthenticated(),
            )) {
            val auth = TestAuthentication()
            var deny = false
            check(
                auth,
                configure = { resource ->
                    resource.update = { awaitCancellation() }
                    resource.verifyOrganization = {
                        if (deny && resource.identity.workspaceId == "org-a") throw failure
                        testOrganization(resource.identity.workspaceId)
                    }
                },
            ) { model, _ ->
                runCurrent()
                val other = testAuthenticationState(workspace = "org-b")
                step { auth.state.value = other }
                rememberWorkspace(model)
                val original = testAuthenticationState()
                step { auth.state.value = original }
                rememberWorkspace(model)

                deny = true
                step { auth.state.value = original.copy(membershipAccess = emptyList()) }
                val temporary = failure is ApiFailure.Http && failure.code == null
                assertEquals(
                    if (temporary) SessionStage.Unavailable else SessionStage.AccessRemoved,
                    model.uiState.value.stage,
                )
                deny = false
                step { auth.state.value = original }
                assertWorkspaceMemory(model, retained = temporary)
                step { auth.state.value = other }
                assertWorkspaceMemory(model, retained = failure !is ApiFailure.Unauthenticated)
            }
        }
    }

    @Test
    fun authoritativeMembershipsPruneRevokedWorkspaceMemoryOnBothPreparationPaths() {
        for (useFastAccess in listOf(false, true)) {
            val auth = TestAuthentication()
            val initial = auth.state.value
            val memberships = auth.available
            check(auth, configure = { it.update = { awaitCancellation() } }) { model, _ ->
                runCurrent()
                rememberWorkspace(model)
                auth.available = memberships.filterNot { it.id == "org-a" }
                auth.state.value =
                    if (useFastAccess) initial.copy(membershipAccess = listOf(memberAccess()))
                    else testAuthenticationState(workspace = "org-b")
                runCurrent()
                assertEquals(
                    if (useFastAccess) SessionStage.ChooseWorkspace else SessionStage.Ready,
                    model.uiState.value.stage,
                )
                auth.available = memberships
                step { auth.state.value = initial }
                assertWorkspaceMemory(model, retained = false)
            }
        }
    }

    private fun TestScope.rememberWorkspace(model: SessionModel) {
        val ready = model.readyWorkspace()
        ready.chats.selectFilter(Filter.Muted)
        step { ready.preferences.selectTimezone("Asia/Tokyo") }
        ready.preferences.selectTimezone("Asia/Shanghai")
        assertWorkspaceMemory(model, retained = true)
    }

    private fun assertWorkspaceMemory(model: SessionModel, retained: Boolean) {
        val ready = model.readyWorkspace()
        assertEquals(if (retained) Filter.Muted else Filter.Inbox, ready.chats.uiState.value.filter)
        val expected = if (retained) "Asia/Shanghai" else "UTC"
        assertEquals(expected, ready.preferences.uiState.value.timezone)
    }

    private class RecordingPushService : TestAndroidPushService() {
        val registered = mutableListOf<Pair<NativeSession, PushRegistrationRequest>>()
        var registerAction: suspend (NativeSession, PushRegistrationRequest) -> Unit = { _, _ -> }
        var unregisterAction: suspend (NativeSession, PushUnregistrationRequest) -> Unit = { _, _ ->
        }

        override suspend fun register(session: NativeSession, request: PushRegistrationRequest) {
            registered += session to request
            registerAction(session, request)
        }

        override suspend fun unregister(
            session: NativeSession,
            request: PushUnregistrationRequest,
        ): Unit = unregisterAction(session, request)
    }

    @Test
    fun sessionModelSignOutFencesDeleteBeforeAuthSignOutAndDoesNotTrapOfflineUsers() {
        val events = mutableListOf<String>()
        val auth = TestAuthentication(testAuthenticationState("user-a", "sess-a"))
        val service = RecordingPushService()
        val foreground = PushForegroundTracker()
        lateinit var store: AndroidPushStore
        lateinit var registrar: AndroidPushRegistrar
        check(
            auth,
            pushRegistrar = {
                val storeFile = temporary.newFolder().resolve("push-signout.preferences_pb")
                store =
                    AndroidPushStore.create(backgroundScope, { "install-signout" }) { storeFile }
                registrar =
                    AndroidPushRegistrar(
                        authentication = auth,
                        updatesRequired = MutableStateFlow(false),
                        store = store,
                        service = service,
                        tokenProvider = { PushTokenResult.Available("tok-a") },
                        apiOrigin = "https://api.okou.ai",
                        applicationId = PushApplicationId.AI_OKOU_ANDROID,
                        notificationsEnabled = { true },
                        ensureChannel = {},
                        scope = backgroundScope,
                        signOutTimeoutMillis = 1_000L,
                    )
                registrar.syncNow()
                assertEquals(1, service.registered.size)
                service.unregisterAction = { _, req -> events += "delete:${req.revision}" }
                auth.signOutAction = {
                    events += "auth-signout"
                    auth.state.value = signedOut()
                }
                registrar
            },
            pushForeground = foreground,
        ) { model, _ ->
            step { model.foregroundChanged(true) }
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertTrue(foreground.shouldSuppress("user-a", "org-a"))
            assertNotNull(foreground.warmerFor("user-a", "org-a"))

            // Hold Clerk sign-out open after DELETE completes: while signingOut is true,
            // foreground suppression and warmers are detached, and concurrent onForeground /
            // onNewToken calls must not re-register over the sign-out DELETE tombstone.
            val signOutGate = SuspendGate()
            auth.signOutAction = {
                events += "auth-signout"
                signOutGate.hold()
                auth.state.value = signedOut()
            }
            step { model.signOut() }
            assertAllTrue(signOutGate.started.isCompleted, model.uiState.value.signingOut)
            assertFalse(foreground.shouldSuppress("user-a", "org-a"))
            assertNull(foreground.warmerFor("user-a", "org-a"))

            model.foregroundChanged(true)
            step { registrar.onNewToken("tok-during-signout") }
            assertEquals(1, service.registered.size)

            step { signOutGate.release.complete(Unit) }
            assertEquals(SessionStage.SignIn, model.uiState.value.stage)
            assertEquals(listOf("delete:2", "auth-signout"), events)
            assertNull(store.read().confirmed)

            // Re-sign in and test rejected Clerk sign-out: registration and foreground
            // suppression recover when the session stays active.
            step { auth.state.value = testAuthenticationState("user-b", "sess-b", "org-b") }
            assertEquals("user-b", model.uiState.value.ready?.identity?.userId)
            assertTrue(foreground.shouldSuppress("user-b", "org-b"))
            registrar.syncNow()
            assertEquals(3L, service.registered.last().second.revision)
            service.registerAction = { _, _ -> }
            // Even when the sign-out DELETE loses its HTTP response (leaving confirmed.revision = 3
            // behind store.revision = 4), a rejected Clerk sign-out must re-POST at revision 5.
            service.unregisterAction = { _, _ ->
                throw ApiFailure.Network(IOException("lost signout delete response"))
            }
            auth.signOutAction = { throw IllegalStateException("clerk signout rejected") }
            step { model.signOut() }
            assertFalse(model.uiState.value.signingOut)
            assertNotNull(model.uiState.value.entryFailure)
            assertTrue(foreground.shouldSuppress("user-b", "org-b"))
            assertNotNull(foreground.warmerFor("user-b", "org-b"))
            val expected = PushRegistrationState.Registered("install-signout", 5L)
            assertEquals(expected, registrar.state.value)
            assertEquals(5L, service.registered.last().second.revision)

            // An in-flight onNewToken POST is cancelled immediately when Sign Out starts so it
            // cannot hold operationMutex past signOutTimeoutMillis.
            val rotatePostEntered = CompletableDeferred<Unit>()
            service.registerAction = { _, _ ->
                rotatePostEntered.complete(Unit)
                delay(10_000L)
            }
            val rotateInFlight = launch { registrar.onNewToken("tok-hanging-rotate") }
            runCurrent()
            assertTrue(rotatePostEntered.isCompleted)
            val signOutDeleteRevisions = mutableListOf<Long>()
            service.unregisterAction = { _, req -> signOutDeleteRevisions += req.revision }
            auth.signOutAction = { throw IllegalStateException("keep session for offline check") }
            step { model.signOut() }
            assertTrue(rotateInFlight.isCompleted)
            assertEquals(listOf(7L), signOutDeleteRevisions)

            // Offline/hanging DELETE times out cleanly without trapping Sign Out.
            service.registerAction = { _, _ -> }
            val hangingDelete = CompletableDeferred<Unit>()
            service.unregisterAction = { _, _ ->
                hangingDelete.complete(Unit)
                delay(10_000L)
                throw ApiFailure.Network(IOException("offline"))
            }
            auth.signOutAction = { auth.state.value = signedOut() }
            step { model.signOut() }
            assertAllTrue(hangingDelete.isCompleted, model.uiState.value.signingOut)
            expectAfter(1_500L) { assertEquals(SessionStage.SignIn, model.uiState.value.stage) }

            // A workspace stuck in SessionStage.Unavailable must not suppress foreground banners.
            auth.refreshAction = { throw ApiFailure.IncompatibleResponse() }
            step { auth.state.value = testAuthenticationState("user-c", "sess-c") }
            assertEquals(SessionStage.Unavailable, model.uiState.value.stage)
            assertFalse(foreground.shouldSuppress("user-c", "org-a"))
        }
    }
}

class SessionEntryModelTest : SessionModelTestFixture() {
    private fun checkInitialMembershipFailures(
        failLimit: Int = Int.MAX_VALUE,
        signOutAction: (suspend (NativeSession) -> Unit)? = null,
        block: suspend TestScope.(SessionModel, TestAuthentication, () -> Int) -> Unit,
    ) {
        val auth = noWorkspaceAuth()
        var attempts = 0
        auth.membershipsAction = {
            if (++attempts <= failLimit) throw httpError(503) else auth.available
        }
        if (signOutAction != null) auth.signOutAction = signOutAction
        check(auth) { model, _ ->
            step { model.foregroundChanged(true) }
            expectAfter(6_000) { assertEquals(3, attempts) }
            assertTrue(model.state.entryReadFailed)
            block(model, auth) { attempts }
        }
    }

    private fun checkEntryPicker(
        configure: (Resource) -> Unit = {},
        notificationTaps: NotificationTapInbox? = null,
        block:
            suspend TestScope.(
                TestAuthentication,
                SessionModel,
                List<Resource>,
                SessionUiState,
            ) -> Unit,
    ) {
        val auth = noWorkspaceAuth()
        check(auth, configure = configure, notificationTaps = notificationTaps) { model, resources
            ->
            runCurrent()
            val picker = model.state
            assertEquals(Stage.ChooseWorkspace, picker.stage)
            block(auth, model, resources, picker)
        }
    }

    @Test
    fun tappingTheCurrentWorkspaceSupersedesAnEarlierNotificationSwitch() {
        val auth = TestAuthentication()
        val taps = NotificationTapInbox()
        val allowSwitch = gate()
        val select = auth.selectAction
        var selecting = false
        auth.selectAction = { session, id ->
            selecting = true
            allowSwitch.await()
            select(session, id)
        }
        check(auth, notificationTaps = taps) { model, _ ->
            runCurrent()
            val destination = notificationTap()
            step { taps.submit(destination) }
            assertTrue(selecting)
            val current = destination.copy(id = "second-tap", workspaceId = "org-a")
            step { taps.submit(current) }
            open(allowSwitch)
            assertEquals("org-a", model.readyWorkspaceId)
            assertEquals(current, taps.pending.value)
            assertNull(model.notificationSwitchFailureId.value)
        }
    }

    @Test
    fun sameWorkspaceNotificationTapClearsWhenWorkspaceStartupBecomesUnavailable() {
        val auth = TestAuthentication(testAuthenticationState("user-a", "session-a"))
        auth.refreshAction = { throw IOException("offline") }
        val taps = NotificationTapInbox().apply { submit(notificationTap(workspaceId = "org-a")) }
        check(auth, notificationTaps = taps) { model, _ ->
            runCurrent()
            expectAfter(10_000) { assertEquals(Stage.Unavailable, model.stage) }
            assertFalse(model.state.working)
            assertNull(taps.pending.value)
        }
    }

    @Test
    fun cachedStartupSharesTheLeaseThroughVerificationAndRetiresItOnSwitch() {
        val verification = gate()
        val auth = memberAuth().apply { refreshAction = { verification.await() } }
        val unread = CachedUnread(1234, mapOf(CHAT_PERSONAL to CHAT_DATE))
        val chat = testConfirmedChat()
        check(
            auth,
            prepareCache = { seedStartupChat(chat, unread) },
        ) { model, _ ->
            runCurrent()
            val cached = model.state.opening as OpeningWorkspace.Cached
            val lease = checkNotNull(model.workspaceCache)
            val display = checkNotNull(model.state.workspaceModels())
            assertSame(cached.chats, display.cachedStartupChats)
            assertSame(cached.history, display.history)
            assertNull(display.authorizedHistory)
            assertEquals(chat.id, cached.chats.uiState.value.threads.single().id)
            assertEquals(unread.unreadAt, cached.chats.uiState.value.displayUnreadAt)

            open(verification)
            val ready = model.readyWorkspace()
            assertSame(cached.chats, ready.chats)
            assertSame(cached.history, ready.history)
            assertSame(cached.entries, ready.entries)
            assertNotSame(ready.artifacts, ready.chatArtifacts)
            assertSame(lease, model.workspaceCache)
            assertNotNull(lease.load())

            step { model.chooseWorkspace("org-b") }
            assertEquals("org-b", model.readyWorkspaceId)
            val selected = checkNotNull(model.state.workspaceModels())
            assertEquals("org-b", selected.identity.workspaceId)
            assertSame(model.readyWorkspace().history, selected.authorizedHistory)
            assertNotSame(display.history, selected.history)
            assertNotSame(ready.composer, selected.composer)
            assertNotSame(ready.entries, model.readyWorkspace().entries)
            assertNotSame(ready.entries.realtime, model.readyWorkspace().entries.realtime)
            assertTrue(lease.isRetired)
            val replacement = checkNotNull(model.workspaceCache)
            expectFailure<CancellationException> { lease.saveUnread(unread) }
            assertNotEquals(unread, replacement.loadUnread())
        }
    }

    @Test
    fun deniedVerificationReleasesTheCachedLeaseWithoutWaitingForAnotherWorkspace() {
        val verification = gate()
        check(memberAuth().apply { refreshAction = { verification.await() } }) { model, resources ->
            runCurrent()
            val lease = checkNotNull(model.workspaceCache)
            step { verification.completeExceptionally(httpError(403, "FORBIDDEN")) }
            val _ = model.assertRetired(Stage.AccessRemoved)
            assertNull(model.state.workspaceModels())
            assertTrue(resources.single().closed)
            assertNull(model.workspaceCache)
            assertTrue(lease.isRetired)
            expectFailure<CancellationException> { lease.loadUnread() }
        }
    }

    @Test
    fun pendingAuthenticationAndSignedOutNeverOpenWorkspaceResources() {
        val auth = TestAuthentication(AuthenticationState())
        lateinit var database: File
        check(auth, prepareCache = { database = it.resolve("chats.db") }) { model, resources ->
            runCurrent()
            assertEquals(Stage.Restoring, model.stage)
            assertTrue(resources.isEmpty())
            assertFalse(database.exists())
            step { auth.state.value = signedOut() }
            assertEquals(Stage.SignIn, model.stage)
            assertTrue(resources.isEmpty())
        }
    }

    @Test
    fun initialMembershipRetrySurvivesRejectedSignOutAndWaitsForForeground() {
        val signOutResult = gate()
        checkInitialMembershipFailures(failLimit = 3, signOutAction = { signOutResult.await() }) {
            model,
            auth,
            attempts ->
            step { model.signOut() }
            assertTrue(model.state.signingOut)
            expectAfter(6_000) { assertEquals(3, attempts()) }
            model.foregroundChanged(false)
            step { signOutResult.completeExceptionally(IllegalStateException("sign-out rejected")) }
            val recovered = model.state
            assertEquals(Stage.Unavailable, recovered.stage)
            assertTrue(recovered.entryReadFailed)
            assertFalse(recovered.signingOut)
            assertEquals(EntryFailure.SignOut, recovered.entryFailure)
            assertEquals(3, attempts())
            step { model.foregroundChanged(true) }
            assertEquals(4, attempts())
            assertEquals(Stage.ChooseWorkspace, model.stage)
            assertEquals(auth.available, model.state.memberships)
            assertEquals(EntryFailure.SignOut, model.state.entryFailure)
        }
    }

    @Test
    fun confirmedSignOutCancelsTheScheduledInitialMembershipRetry() =
        checkInitialMembershipFailures { model, _, attempts ->
            step { model.signOut() }
            assertEquals(Stage.SignIn, model.stage)
            expectAfter(48_000) { assertEquals(3, attempts()) }
        }

    @Test
    fun rejectedSignOutSupersedesAnExplicitWorkspaceRecheck() =
        checkEntryPicker { auth, model, _, picker ->
            val check = gate()
            auth.refreshAction = { check.await() }
            step { model.retry() }
            assertTrue(model.state.checkingWorkspace)
            auth.signOutAction = { error("sign-out rejected") }
            step { model.signOut() }
            open(check)
            model.assertPicker(picker.memberships, EntryFailure.SignOut)
            assertFalse(model.state.checkingWorkspace)
        }

    @Test
    fun failedFirstSelectionAndSignOutRestoreTheSameWorkspacePicker() =
        checkEntryPicker { auth, model, _, picker ->
            auth.selectAction = { _, _ -> error("selection rejected") }
            step { model.chooseWorkspace(picker.memberships.first().id) }
            model.assertPicker(picker.memberships, EntryFailure.Selection)
            auth.signOutAction = { error("sign-out rejected") }
            step { model.signOut() }
            model.assertPicker(picker.memberships, EntryFailure.SignOut)
        }

    @Test
    fun firstSelectionRecoversItsPickerAfterMembershipUpdatesForTheSameSession() =
        checkEntryPicker { auth, model, _, picker ->
            val activation = gate()
            auth.selectAction = { _, _ -> activation.await() }
            step { model.chooseWorkspace(picker.memberships.first().id) }
            assertEquals(Stage.LoadingWorkspace, model.stage)
            val access = memberAccess(permissions = null)
            step { auth.setAccess(access) }
            assertEquals(Stage.LoadingWorkspace, model.stage)
            val _ = activation.completeExceptionally(IllegalStateException("selection rejected"))
            step { auth.setAccess(access.copy(permissions = emptyList())) }
            model.assertPicker(picker.memberships, EntryFailure.Selection)
        }

    @Test
    fun notificationSwitchFailureClearsOnWorkspaceSwitchAndSessionRetirement() {
        val auth = TestAuthentication()
        val taps = NotificationTapInbox()
        var failOrganization = false
        check(
            auth,
            configure = { resource ->
                resource.verifyOrganization = {
                    if (failOrganization) throw httpError(403, "FORBIDDEN")
                    testOrganization(resource.identity.workspaceId)
                }
            },
            notificationTaps = taps,
        ) { model, _ ->
            runCurrent()
            val unauthorized = notificationTap("org-missing", "run-1", "tap-unauthorized-1")
            fun assertUnauthorizedTap(id: String) {
                step { taps.submit(unauthorized.copy(id = id)) }
                assertEquals(id, model.notificationSwitchFailureId.value)
            }
            assertUnauthorizedTap("tap-unauthorized-1")
            step { taps.submit(unauthorized.copy(id = "tap-org-b", workspaceId = "org-b")) }
            assertEquals("org-b", model.readyWorkspaceId)
            assertNull(model.notificationSwitchFailureId.value)
            assertUnauthorizedTap("tap-unauthorized-2")
            step { auth.state.value = inactiveAuthState() }
            assertEquals(Stage.SignIn, model.stage)
            assertNull(model.notificationSwitchFailureId.value)
            step { auth.state.value = testAuthenticationState() }
            assertUnauthorizedTap("tap-unauthorized-3")
            failOrganization = true
            step { auth.setAccess(memberAccess()) }
            assertEquals(Stage.AccessRemoved, model.stage)
            assertNull(model.notificationSwitchFailureId.value)
        }
    }

    @Test
    fun restoredBlockPreventsOpeningAnAlreadyAuthenticatedWorkspace() {
        val required = MutableStateFlow<Boolean?>(null)
        check(memberAuth(), updatesRequired = required) { model, resources ->
            runCurrent()
            assertEquals(Stage.Restoring, model.stage)
            runStep { required.value = true }
            assertEquals(Stage.UpdateRequired, model.stage)
            assertTrue(resources.isEmpty())
        }
    }

    @Test
    fun allowedVersionOpensWorkspaceAndLiveRejectionRetiresIt() {
        val required = MutableStateFlow<Boolean?>(null)
        check(memberAuth(), updatesRequired = required) { model, resources ->
            runCurrent()
            assertEquals(Stage.Restoring, model.stage)
            runStep { required.value = false }
            assertEquals(Stage.Ready, model.stage)
            runStep { required.value = true }
            assertEquals(Stage.UpdateRequired, model.stage)
            assertTrue(resources.single().closed)
        }
    }
}

private suspend fun ChatCacheStore.seedStartupChat(
    chat: ConfirmedChat,
    unread: CachedUnread? = null,
) {
    val identity =
        WorkspaceIdentity(
            "https://api.okou.ai/",
            "user-a",
            "previous-session",
            "org-a",
            scopeHash(listOf("org:member", "org:member", "known")),
        )
    open(identity) { true }
        .use { lease ->
            val archive = ChatArchive(listOf(chat))
            val checkpoint = ChatCheckpoint(archive, ChatCursor(), emptyList(), ChatCursor())
            assertTrue(lease.save(checkpoint, 1234))
            if (unread != null) assertTrue(lease.saveUnread(unread))
        }
}

private fun TestAuthentication.recordSelections(activation: Gate? = null): List<String> {
    val selections = mutableListOf<String>()
    val select = selectAction
    selectAction = { session, id ->
        selections += id
        activation?.await()
        select(session, id)
    }
    return selections
}

class SessionInitialChatLaunchTest : SessionModelTestFixture() {
    @Test
    fun initialChatStillChecksAccessAfterSelectingTheWorkspace() {
        val auth = noWorkspaceAuth()
        auth.available = auth.available.filter { it.id == "org-b" }
        val taps = NotificationTapInbox().apply { submit(notificationTap()) }
        auth.refreshAction = { session ->
            if (session.workspaceId == "org-b") throw httpError(403, "FORBIDDEN")
        }
        check(auth, notificationTaps = taps) { model, resources ->
            runCurrent()
            assertNull(model.assertRetired(Stage.AccessRemoved).opening)
            assertNull(taps.pending.value)
            assertTrue(resources.isEmpty())
        }
    }

    @Test
    fun signingOutWhileEntryWaitsForTheChatDoesNotSelectAgain() =
        checkSignOutDuringChatLaunch(invitationsFirst = true)

    @Test
    fun signOutRejectionBeforeInvitationsReturnKeepsThePickerAndError() =
        checkSignOutDuringChatLaunch(invitationsFirst = false)

    private fun checkSignOutDuringChatLaunch(invitationsFirst: Boolean) {
        val auth = noWorkspaceAuth()
        auth.available = auth.available.filter { it.id == "org-b" }
        val taps = NotificationTapInbox().apply { submit(notificationTap()) }
        val activation = gate()
        val selections = auth.recordSelections(activation)
        val firstRead = gate()
        val invitations = gate()
        var attempts = 0
        auth.pendingInvitationsAction = {
            firstRead.await()
            if (++attempts <= 3) throw httpError(503)
            invitations.await()
            emptyList()
        }
        val signOut = gate()
        auth.signOutAction = { signOut.await() }
        check(auth, notificationTaps = taps) { model, resources ->
            step { model.foregroundChanged(true) }
            assertEquals(listOf("org-b"), selections)
            open(firstRead)
            expectAfter(12_000) { assertEquals(4, attempts) }
            assertTrue(model.state.entryReadFailed)
            if (invitationsFirst) open(invitations)
            step { model.signOut() }
            assertTrue(model.state.signingOut)
            assertNull(taps.pending.value)
            assertEquals(listOf("org-b"), selections)
            step { signOut.completeExceptionally(IllegalStateException("sign-out rejected")) }
            if (!invitationsFirst) open(invitations)
            open(activation)
            model.assertPicker(auth.available, EntryFailure.SignOut)
            assertEquals(listOf("org-b"), selections)
            assertNull(model.notificationSwitchFailureId.value)
            assertTrue(resources.isEmpty())
            step { model.chooseWorkspace("org-b") }
            assertEquals("org-b", model.readyWorkspaceId)
        }
    }
}

class SessionChatDuringSelectionTest : SessionModelTestFixture() {
    @Test
    fun chatForAnotherWorkspaceChecksMembershipWithTheSessionAfterPickerSelection() {
        val auth = noWorkspaceAuth()
        auth.setAccess(memberAccess())
        val selection = gate()
        val selections = auth.recordSelections(selection)
        val memberships = gate()
        val taps = NotificationTapInbox()
        val tap = notificationTap()
        check(auth, notificationTaps = taps) { model, _ ->
            runCurrent()
            assertEquals(Stage.ChooseWorkspace, model.stage)
            auth.membershipsAction = { expected ->
                // Clerk requires the active organization to match even within the same sign-in.
                if (expected.workspaceId != auth.state.value.session?.workspaceId)
                    throw ApiFailure.Unauthenticated()
                memberships.await()
                auth.available
            }
            step { model.chooseWorkspace("org-a") }
            step { taps.submit(tap) }
            assertEquals(listOf("org-a"), selections)
            open(selection)
            assertEquals("org-a", model.readyWorkspaceId)
            assertEquals(tap, taps.pending.value)
            open(memberships)
            assertEquals(listOf("org-a", "org-b"), selections)
            assertEquals("org-b", model.readyWorkspaceId)
            assertEquals(tap, taps.pending.value)
            assertNull(model.notificationSwitchFailureId.value)
        }
    }

    @Test
    fun failedManualSwitchConsumesOnlyTheWaitingChatAndAllowsANewTap() {
        val auth = TestAuthentication()
        val taps = NotificationTapInbox()
        val activation = gate()
        val select = auth.selectAction
        var attempts = 0
        auth.selectAction = { _, _ ->
            attempts++
            activation.await()
            throw IOException("Selection failed")
        }
        check(auth, notificationTaps = taps) { model, _ ->
            runCurrent()
            step { model.chooseWorkspace("org-b") }
            step {
                activation.complete(Unit)
                taps.submit(notificationTap())
            }
            assertEquals(1, attempts)
            assertEquals("org-a", model.readyWorkspaceId)
            assertEquals(WorkspaceSwitch("org-b", failed = true), model.state.workspaceSwitch)
            assertNull(taps.pending.value)
            assertNull(model.notificationSwitchFailureId.value)
            auth.selectAction = select
            val retry = notificationTap(notificationId = "retry")
            step { taps.submit(retry) }
            assertEquals("org-b", model.readyWorkspaceId)
            assertEquals(retry, taps.pending.value)
        }
    }

    @Test
    fun failedAutomaticSelectionDoesNotRetryForAWaitingChat() =
        checkFailedSelectionWithWaitingChat(automatic = true)

    @Test
    fun failedPickerSelectionDoesNotRetryForAWaitingChat() =
        checkFailedSelectionWithWaitingChat(automatic = false)

    private fun checkFailedSelectionWithWaitingChat(automatic: Boolean) {
        val auth = noWorkspaceAuth()
        if (automatic) auth.available = auth.available.filter { it.id == "org-b" }
        val entries = AppEntryInbox()
        val chat = AppEntryRequest(action = AppEntryAction.OpenChat("user-a", "org-b", "chat-1"))
        val activation = gate()
        val selections = mutableListOf<String>()
        auth.selectAction = { _, id ->
            selections += id
            activation.await()
            throw IOException("Selection failed")
        }
        check(auth, appEntries = entries) { model, resources ->
            runCurrent()
            if (!automatic) step { model.chooseWorkspace("org-b") }
            assertEquals(listOf("org-b"), selections)
            step { entries.submit(chat) }
            open(activation)
            model.assertPicker(auth.available, EntryFailure.Selection)
            assertNull(entries.pending.value)
            assertNull(model.notificationSwitchFailureId.value)
            assertEquals(listOf("org-b"), selections)
            assertTrue(resources.isEmpty())
        }
    }
}

class SessionWorkspaceOpeningTest : SessionModelTestFixture() {
    @Test
    fun missingColdMembershipWithdrawsTheStartupDraftWhileInvitationsArePending() {
        val memberships = gate()
        val invitations = gate()
        val entries = AppEntryInbox()
        val auth = TestAuthentication()
        auth.available = auth.available.filterNot { it.id == "org-a" }
        auth.membershipsAction = {
            memberships.await()
            auth.available
        }
        auth.pendingInvitationsAction = {
            invitations.await()
            emptyList()
        }
        check(auth, appEntries = entries) { model, resources ->
            runCurrent()
            val initial = model.state
            assertNotNull((initial.opening as OpeningWorkspace.CheckingAccess).draftComposer)
            entries.submit(AppEntryRequest(action = AppEntryAction.TakePhoto))
            open(memberships)
            val loading = model.assertRetired(Stage.LoadingWorkspace)
            assertNull(entries.pending.value)
            assertNull(loading.opening)
            assertNull(loading.cachedPreferences)
            assertFalse(model.isPresentationCurrent(initial.generation))
            assertTrue(resources.isEmpty())
            open(invitations)
            assertEquals(auth.available, model.assertRetired(Stage.ChooseWorkspace).memberships)
        }
    }

    @Test
    fun membershipRemovalRetiresTheOpeningBeforeInvitationsOrLatePreferencesReturn() {
        val memberships = gate()
        val preferences = gate()
        val invitations = gate()
        val shares = IncomingShareInbox()
        val invitation = WorkspaceInvitation("inv-1", "org-c", "Workspace C", "org:member")
        val auth = memberAuth()
        val remaining = auth.available.filterNot { it.id == "org-a" }
        var membershipReads = 0
        var invitationReads = 0
        auth.membershipsAction = {
            membershipReads++
            memberships.await()
            remaining
        }
        auth.pendingInvitationsAction = {
            invitationReads++
            invitations.await()
            listOf(invitation)
        }
        check(
            auth,
            incomingShares = shares,
            configure = { resource ->
                resource.loadPreferences = {
                    withContext(NonCancellable) { preferences.await() }
                    testPreferences()
                }
            },
        ) { model, resources ->
            try {
                runCurrent()
                assertTrue(model.state.opening is OpeningWorkspace.Authorized)
                val lease = checkNotNull(model.workspaceCache)
                shares.submit(IncomingShare(text = "For the removed workspace"))
                open(memberships)
                assertTrue(shares.pending.value.isEmpty())
                assertEquals(1, invitationReads)
                assertTrue(resources.single().closed)
                assertTrue(lease.isRetired)
                val loading = model.assertRetired(Stage.LoadingWorkspace)
                assertNull(loading.opening)
                open(preferences)
                assertSame(loading, model.state)

                val next = IncomingShare(text = "While choosing a workspace")
                shares.submit(next)
                open(invitations)
                val picker = model.assertRetired(Stage.ChooseWorkspace)
                assertEquals(listOf(next), shares.pending.value)
                assertEquals(remaining, picker.memberships)
                assertEquals(listOf(invitation), picker.invitations)
                assertEachCount(1, membershipReads, invitationReads)
            } finally {
                preferences.complete(Unit)
            }
        }
    }

    @Test
    fun aNewTapAfterOriginRemovalCannotInheritTheRetainedLookup() {
        val auth = memberAuth()
        val memberships = auth.available
        auth.available = memberships.filter { it.id == "org-a" }
        val taps = NotificationTapInbox()
        val retained = notificationTap()
        val organization = gate()
        val lookup = SuspendGate()
        val selections = mutableListOf<String>()
        auth.selectAction = { _, id -> selections += id }
        check(
            auth,
            notificationTaps = taps,
            configure = { resource ->
                resource.verifyOrganization = {
                    organization.await()
                    throw httpError(403, "FORBIDDEN")
                }
            },
        ) { model, _ ->
            runCurrent()
            auth.membershipsAction = {
                lookup.hold()
                memberships
            }
            step { taps.submit(retained) }
            assertTrue(lookup.started.isCompleted)
            open(organization)
            assertEquals(Stage.AccessRemoved, model.stage)
            assertEquals(retained, taps.pending.value)
            // Resume the old lookup before the collector sees the new ID.
            step {
                lookup.release.complete(Unit)
                taps.submit(notificationTap(notificationId = "later"))
            }
            assertTrue(selections.isEmpty())
            assertNull(taps.pending.value)
            assertNull(model.notificationSwitchFailureId.value)
            assertEquals(Stage.AccessRemoved, model.stage)
        }
    }

    @Test
    fun notificationSwitchSurvivesOriginDenialBeforeTheMembershipList() =
        checkSwitchDuringRemoval(organizationFirst = true)

    @Test
    fun notificationSwitchSurvivesOriginDenialAfterTheMembershipList() =
        checkSwitchDuringRemoval(organizationFirst = false)

    private fun checkSwitchDuringRemoval(organizationFirst: Boolean) {
        val auth = memberAuth()
        val taps = NotificationTapInbox()
        val destination = notificationTap()
        val memberships = gate()
        val organization = gate()
        val activation = gate()
        val select = auth.selectAction
        val selections = mutableListOf<String>()
        auth.available = auth.available.filterNot { it.id == "org-a" }
        auth.membershipsAction = {
            withContext(NonCancellable) { memberships.await() }
            auth.available
        }
        auth.selectAction = { session, id ->
            selections += id
            activation.await()
            select(session, id)
        }
        check(
            auth,
            notificationTaps = taps,
            configure = { resource ->
                if (resource.identity.workspaceId == "org-a") {
                    resource.verifyOrganization = {
                        withContext(NonCancellable) { organization.await() }
                        throw httpError(403, "FORBIDDEN")
                    }
                }
            },
        ) { model, resources ->
            try {
                runCurrent()
                assertTrue(model.state.opening is OpeningWorkspace.Authorized)
                val lease = checkNotNull(model.workspaceCache)
                // Leave the startup read pending while the tap validates its own target.
                auth.membershipsAction = { auth.available }
                step { taps.submit(destination) }
                assertEquals(listOf("org-b"), selections)

                open(if (organizationFirst) organization else memberships)
                val retired =
                    model.assertRetired(
                        if (organizationFirst) Stage.AccessRemoved else Stage.ChooseWorkspace,
                    )
                assertNull(retired.opening)
                assertTrue(resources.single().closed)
                assertTrue(lease.isRetired)
                assertEquals(destination, taps.pending.value)

                open(activation)
                val replacement = model.readyWorkspace()
                assertEquals("org-b", replacement.identity.workspaceId)
                open(if (organizationFirst) memberships else organization)
                assertSame(replacement, model.state.ready)
                assertEquals(listOf("org-b"), selections)
                assertEquals(destination, taps.pending.value)
                assertNull(model.notificationSwitchFailureId.value)
            } finally {
                memberships.complete(Unit)
                organization.complete(Unit)
            }
        }
    }

    @Test
    fun removingTheActiveWorkspacePreservesAnOpenChatForAnotherMembership() =
        checkOpenChatDuringRemoval(Stage.ChooseWorkspace, expectSwitch = true) {
            available.filterNot { it.id == "org-a" }
        }

    @Test
    fun losingTheTargetMembershipCancelsAnOpenChatSwitch() =
        checkOpenChatDuringRemoval(Stage.ChooseWorkspace, expectSwitch = false) { emptyList() }

    @Test
    fun losingTheSignInCancelsAnOpenChatSwitch() =
        checkOpenChatDuringRemoval(Stage.AccessRemoved, expectSwitch = false) {
            throw ApiFailure.Unauthenticated()
        }

    private fun checkOpenChatDuringRemoval(
        expectedStage: Stage,
        expectSwitch: Boolean,
        readMemberships: TestAuthentication.() -> List<WorkspaceMembership>,
    ) {
        val entries = AppEntryInbox()
        val request = AppEntryRequest(action = AppEntryAction.OpenChat("user-a", "org-b", "chat-b"))
        val auth = TestAuthentication()
        val activation = gate()
        val select = auth.selectAction
        val selections = mutableListOf<String>()
        auth.selectAction = { session, id ->
            selections += id
            activation.await()
            select(session, id)
        }
        check(auth, appEntries = entries) { model, resources ->
            runCurrent()
            step { entries.submit(request) }
            assertEquals(listOf("org-b"), selections)
            auth.membershipsAction = { auth.readMemberships() }
            step { model.refreshWorkspaceChooser(model.state.generation) }
            val retired = model.assertRetired(expectedStage)
            assertTrue(resources.single().closed)
            open(activation)
            assertEquals(listOf("org-b"), selections)
            if (expectSwitch) {
                assertEquals("org-b", model.readyWorkspaceId)
                assertEquals(request, entries.pending.value)
                assertNull(model.notificationSwitchFailureId.value)
            } else {
                assertSame(retired, model.state)
                assertNull(entries.pending.value)
                assertEquals("org-a", auth.state.value.session?.workspaceId)
                assertEquals(1, resources.size)
                val failure = if (expectedStage == Stage.ChooseWorkspace) request.id else null
                assertEquals(failure, model.notificationSwitchFailureId.value)
            }
        }
    }

    @Test
    fun lateInvitationsAfterMembershipRemovalCannotReplaceAnotherAccount() {
        val invitations = gate()
        val auth = memberAuth()
        var invitationReads = 0
        auth.available = auth.available.filterNot { it.id == "org-a" }
        auth.pendingInvitationsAction = {
            invitationReads++
            withContext(NonCancellable) { invitations.await() }
            listOf(WorkspaceInvitation("inv-1", "org-c", "Workspace C", "org:member"))
        }
        check(auth) { model, resources ->
            try {
                runCurrent()
                assertTrue(resources.single().closed)
                assertEquals(1, invitationReads)
                step { auth.state.value = secondUserAuth() }
                val replacement = model.readyWorkspace()
                assertEquals("user-b", replacement.identity.userId)
                open(invitations)
                assertSame(replacement, model.state.ready)
                assertTrue(model.state.invitations.isEmpty())
            } finally {
                invitations.complete(Unit)
            }
        }
    }

    @Test
    fun replacingCachedAccessCancelsWaitingCredentialsBeforeLateVerificationReturns() {
        val delayed = gate()
        val refreshes = mutableListOf<String?>()
        val auth = memberAuth()
        auth.refreshAction = { session ->
            refreshes += session.workspaceId
            if (session.workspaceId == "org-a") withContext(NonCancellable) { delayed.await() }
        }
        auth.refreshedMembership = { memberAccess(checkNotNull(it.workspaceId)) }
        check(auth) { model, resources ->
            try {
                runCurrent()
                val cached = model.state.opening as OpeningWorkspace.Cached
                val original = resources.single()
                val lease = checkNotNull(model.workspaceCache)
                val token = step { async { original.tokens.token() } }
                assertFalse(token.isCompleted)

                step { auth.state.value = testAuthenticationState(workspace = "org-b") }
                val replacement = model.readyWorkspace()
                assertEquals("org-b", replacement.identity.workspaceId)
                assertNotSame(cached.chats, replacement.chats)
                assertTrue(original.closed)
                assertTrue(lease.isRetired)
                assertTrue(token.isCancelled)

                open(delayed)
                assertSame(replacement, model.state.ready)
                assertEquals(listOf("org-a", "org-b"), refreshes)
                assertEquals(2, resources.size)
                assertEquals(0, original.realtime.opened.get())
            } finally {
                delayed.complete(Unit)
            }
        }
    }

    @Test
    fun immediatePermissionChangeKeepsTheReplacementCancellableUntilSignOut() {
        val auth = memberAuth(listOf("old"))
        var refreshes = 0
        auth.refreshAction = { refreshes++ }
        auth.refreshedMembership = { memberAccess() }
        val cancelled = gate()
        check(
            auth,
            immediateMain = true,
            configure = { resource ->
                resource.loadPreferences = {
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled.complete(Unit)
                    }
                }
            },
        ) { model, resources ->
            runCurrent()
            val opened = model.state.opening as OpeningWorkspace.Authorized
            assertEquals(
                scopeHash(listOf("org:member", "org:member", "known")),
                opened.identity.authorizationScope,
            )
            assertEquals(1, refreshes)
            assertEquals(2, resources.size)
            assertTrue(resources.first().closed)
            assertFalse(cancelled.isCompleted)
            step { model.signOut() }
            val _ = model.assertRetired(Stage.SignIn)
            assertTrue(cancelled.isCompleted)
            assertTrue(resources.last().closed)
        }
    }
}

class SessionModelTest : SessionModelTestFixture() {
    private inner class SessionRun(
        val scope: TestScope,
        val auth: TestAuthentication,
        val model: SessionModel,
        val resources: MutableList<Resource>,
    ) : CoroutineScope by scope {
        fun runCurrent() = scope.runCurrent()

        inline fun <T> step(action: () -> T): T = scope.step(action)

        fun open(gate: Gate) = scope.open(gate)
    }

    private fun start(
        auth: TestAuthentication = TestAuthentication(),
        configure: (Resource) -> Unit = {},
        preparePreferences: suspend MemberPreferencesCache.(File) -> Unit = {},
        block: suspend SessionRun.() -> Unit,
    ) =
        check(auth, configure, preparePreferences) { model, resources ->
            runCurrent()
            SessionRun(this, auth, model, resources).block()
        }

    private fun checkSignOutRejection(
        auth: TestAuthentication = TestAuthentication(),
        nonCancellable: Boolean = false,
        onStart: () -> Unit = {},
        block: suspend SessionRun.(SessionUiState, Gate) -> Unit,
    ) {
        val reply = gate()
        auth.signOutAction = {
            onStart()
            if (nonCancellable) withContext(NonCancellable) { reply.await() } else reply.await()
            error("sign-out rejected")
        }
        start(auth) {
            try {
                block(model.state, reply)
            } finally {
                val _ = reply.complete(Unit)
            }
        }
    }

    @Test
    fun organizationGatesAccessAndTokenRenewalKeepsThePresentationOwner() {
        val gate = gate()
        start(
            configure = {
                it.verifyOrganization = {
                    gate.await()
                    testOrganization()
                }
            },
        ) {
            assertEquals(Stage.LoadingWorkspace, model.stage)
            assertTrue(model.state.opening is OpeningWorkspace.CheckingAccess)
            assertNull(model.state.ready)
            open(gate)
            val ready = model.readyWorkspace()
            assertEquals("org-a", ready.identity.workspaceId)
            assertEquals("test-token", resources.single().tokens.token())
            auth.tokenAction = { "renewed-token" }
            assertEquals("renewed-token", resources.single().tokens.token())
            runCurrent()
            assertSame(ready, model.state.ready)
            assertFalse(resources.single().closed)
        }
    }

    @Test
    fun accountReplacementRejectsEvenNonCooperativeLatePreferences() {
        val old = gate()
        start(
            configure = { resource ->
                if (resource.identity.userId == "user-a")
                    resource.loadPreferences = {
                        withContext(NonCancellable) { old.await() }
                        testPreferences().copy(timezone = "Asia/Tokyo")
                    }
            },
        ) {
            assertTrue(model.state.opening is OpeningWorkspace.Authorized)
            step { auth.state.value = secondUserAuth() }
            assertTrue(resources.first().closed)
            assertEquals("user-b", model.readyWorkspace().identity.userId)
            open(old)
            assertEquals("org-b", model.readyWorkspaceId)
            assertEquals("UTC", model.readyWorkspace().preferences.uiState.value.timezone)
        }
    }

    @Test
    fun workspaceSwitchKeepsTheAuthorizedOriginOnFailureAndReplacesItOnRetry() {
        val auth = TestAuthentication()
        val activate = auth.selectAction
        val reject = gate()
        var attempts = 0
        auth.selectAction = { _, _ ->
            attempts++
            reject.await()
            error("Selection failed")
        }
        start(auth) {
            val original = model.readyWorkspace()
            val generation = model.state.generation
            step {
                model.chooseWorkspace("org-b", generation)
                model.chooseWorkspace("org-b", generation)
            }
            assertEquals(1, attempts)
            assertSame(original, model.state.ready)
            assertFalse(resources.first().closed)
            assertEquals(WorkspaceSwitch("org-b"), model.state.workspaceSwitch)
            open(reject)
            assertSame(original, model.state.ready)
            assertFalse(resources.first().closed)
            assertEquals(WorkspaceSwitch("org-b", failed = true), model.state.workspaceSwitch)
            auth.selectAction = activate
            step { model.chooseWorkspace("org-b", generation) }
            val next = model.readyWorkspace()
            assertEquals("org-b", next.identity.workspaceId)
            assertAllTrue(original.entries !== next.entries, original.settings !== next.settings)
            assertTrue(original.search !== next.search)
            assertTrue(resources.first().closed)
            assertNull(model.state.workspaceSwitch)
        }
    }

    @Test
    fun lateTokenCannotEscapeAReplacedWorkspaceAndItsFilterRestoresOnlyOnReturn() {
        val token = CompletableDeferred<String>()
        start {
            val original = model.readyWorkspace()
            original.chats.selectFilter(Filter.Muted)
            auth.tokenAction = { withContext(NonCancellable) { token.await() } }
            val request = step { async { runCatching { resources.first().tokens.token() } } }
            model.chooseWorkspace("not-a-membership")
            assertSame(original, model.state.ready)
            step { model.chooseWorkspace("org-b") }
            assertTrue(resources.first().closed)
            val next = model.readyWorkspace()
            assertNotSame(original.chats, next.chats)
            assertEquals(Filter.Inbox, next.chats.uiState.value.filter)
            step { token.complete("old-token") }
            assertTrue(request.await().exceptionOrNull() is CancellationException)
            step { model.chooseWorkspace("org-a") }
            val restored = model.readyWorkspace()
            assertEquals("org-a", restored.identity.workspaceId)
            assertNotSame(original.chats, restored.chats)
            assertEquals(Filter.Muted, restored.chats.uiState.value.filter)
        }
    }

    @Test
    fun additionalAuthenticationOrRevokedMembershipRetiresAccess() = start {
        step { auth.state.value = auth.state.value.copy(complete = false) }
        val _ = model.assertRetired(Stage.SignIn)
        assertTrue(resources.single().closed)
        auth.available = emptyList()
        step { auth.state.value = auth.state.value.copy(complete = true) }
        assertEquals(Stage.ChooseWorkspace, model.stage)
        assertTrue(model.state.memberships.isEmpty())
        assertEquals(1, resources.size)
    }

    @Test
    fun membershipRevocationWithoutAnIdentityChangeRechecksAndClosesAccess() =
        start(memberAuth()) {
            assertEquals(Stage.Ready, model.stage)
            auth.available = emptyList()
            step { auth.setAccess() }
            assertTrue(resources.single().closed)
            val _ = model.assertRetired(Stage.ChooseWorkspace)
        }

    @Test
    fun oldRenderedActionsCannotSwitchOrSignOutAReplacementAccount() = start {
        val original = model.state
        fun dispatchStaleActions() {
            model.chooseWorkspace("org-a", original.generation)
            model.signOut(original.generation)
            model.retry(original.generation)
        }
        auth.state.value = secondUserAuth()
        original.ready?.preferences?.selectColorTheme(MemberColorTheme.COTTON_SKY)
        // SDK state may advance before the ViewModel or Compose consumes the new snapshot.
        dispatchStaleActions()
        assertSame(original, model.state)
        runCurrent()
        val replacement = model.state
        assertEquals("user-b", requireNotNull(replacement.ready).identity.userId)
        step(::dispatchStaleActions)
        assertSame(replacement, model.state)
        assertFalse(resources.last().closed)
    }

    @Test
    fun concurrentRejectionsUseTheSameRenewedWorkspaceCredential() = start {
        val release = gate()
        var credential = "rejected"
        var renewals = 0
        auth.tokenAction = { credential }
        auth.renewTokenAction = {
            renewals++
            release.await()
            credential = "renewed"
            credential
        }
        val ready = model.state.ready
        val provider = resources.single().tokens
        val first = async { provider.renew("rejected") }
        val second = async { provider.renew("rejected") }
        runCurrent()
        assertEquals(1, renewals)
        assertSame(ready, model.state.ready)
        val _ = release.complete(Unit)
        assertEquals("renewed", first.await())
        assertEquals("renewed", second.await())
        assertEquals(1, renewals)
        assertFalse(resources.single().closed)
    }

    @Test
    fun postBootstrapAuthorizationAndUpgradeErrorsRetireTheWorkspace() {
        for ((failure, stage) in
            listOf(
                ApiFailure.Unauthenticated() to Stage.AccessRemoved,
                ApiFailure.UpdateRequired(RequiredUpdate("0.3.0")) to Stage.UpdateRequired,
            )) start(configure = { it.update = { throw failure } }) {
            step { model.selectBlueHorizon() }
            val _ = model.assertRetired(stage)
            assertTrue(resources.single().closed)
        }
    }

    @Test
    fun failedOrganizationCheckCanRetryAndSignOutRetiresAfterClerkPublishes() {
        val signOut = gate()
        var fail = true
        start(
            configure = { resource ->
                resource.verifyOrganization = {
                    if (fail) error("offline") else testOrganization(resource.identity.workspaceId)
                }
            },
        ) {
            assertEquals(Stage.Unavailable, model.stage)
            assertTrue(resources.first().closed)
            fail = false
            step { model.retry() }
            assertEquals(Stage.Ready, model.stage)
            auth.signOutAction = { signOut.await() }
            model.signOut()
            assertTrue(model.state.signingOut)
            assertFalse(resources.last().closed)
            open(signOut)
            assertTrue(model.state.signingOut)
            assertFalse(resources.last().closed)
            step { auth.state.value = signedOut() }
            assertTrue(resources.last().closed)
            val _ = model.assertRetired(Stage.SignIn)
            assertFalse(model.state.signingOut)
        }
    }

    @Test
    fun signOutFailureKeepsTheCachedOwnerAndItsPendingVerification() {
        val auth = memberAuth()
        val verification = gate()
        auth.refreshAction = { verification.await() }
        checkSignOutRejection(auth) { original, reply ->
            val cached = original.opening as OpeningWorkspace.Cached
            step { model.signOut() }
            assertTrue(model.state.signingOut)
            open(reply)
            model.assertSignOutFailure(original)
            assertFalse(resources.single().closed)
            open(verification)
            assertSame(cached.chats, model.state.ready?.chats)
        }
    }

    @Test
    fun signOutFailureKeepsTheAuthorizedOwnerAndAllowsAnExplicitRetry() {
        var calls = 0
        checkSignOutRejection(onStart = { calls++ }) { original, reply ->
            step {
                model.signOut()
                model.signOut()
                model.chooseWorkspace("org-b")
                model.retry()
            }
            assertEquals(1, calls)
            assertTrue(model.state.signingOut)
            assertSame(original.ready, model.state.ready)
            open(reply)
            model.assertSignOutFailure(original)
            assertFalse(resources.single().closed)
            auth.signOutAction = {
                calls++
                auth.state.value = signedOut()
            }
            step { model.signOut(original.generation) }
            assertEquals(2, calls)
            assertTrue(resources.single().closed)
            assertEquals(Stage.SignIn, model.stage)
        }
    }

    @Test
    fun workspaceAccessLossRetiresContentWhileSignOutKeepsWaitingForClerk() {
        val preferences = gate()
        val signOut = gate()
        var signOutRequests = 0
        start(
            configure = {
                it.update = {
                    preferences.await()
                    throw ApiFailure.Unauthenticated()
                }
            },
        ) {
            auth.signOutAction = {
                signOutRequests++
                signOut.await()
                auth.state.value = signedOut()
            }
            step { model.selectBlueHorizon() }
            step { model.signOut() }
            assertTrue(model.state.signingOut)
            open(preferences)
            val removed = model.assertRetired(Stage.AccessRemoved)
            assertTrue(resources.single().closed)
            assertTrue(removed.signingOut)
            step { model.signOut() }
            assertEquals(1, signOutRequests)
            open(signOut)
            assertEquals(Stage.SignIn, model.stage)
            assertFalse(model.state.signingOut)
        }
    }

    @Test
    fun signOutFailureAfterPermissionsChangeKeepsTheRevalidatedWorkspace() =
        checkSignOutRejection { original, signOut ->
            step { model.signOut() }
            step { auth.setAccess(memberAccess()) }
            val revalidated = model.state
            assertEquals(Stage.Ready, revalidated.stage)
            assertTrue(resources.first().closed)
            assertFalse(resources.last().closed)
            assertTrue(revalidated.signingOut)
            assertNotEquals(original.ready?.identity, revalidated.ready?.identity)
            open(signOut)
            model.assertSignOutFailure(revalidated)
        }

    @Test
    fun signOutFailureAfterAccountReplacementCannotRestoreTheOldWorkspace() =
        checkSignOutRejection(nonCancellable = true) { _, reply ->
            step { model.signOut() }
            step { auth.state.value = secondUserAuth() }
            val replacement = model.state
            assertTrue(resources.first().closed)
            assertEquals("user-b", replacement.ready?.identity?.userId)
            assertFalse(replacement.signingOut)
            open(reply)
            assertSame(replacement, model.state)
            assertFalse(resources.last().closed)
        }
}

class SessionUnauthorizedVerificationTest : SessionModelTestFixture() {
    @Test
    fun postBootstrap401KeepsWorkspaceOpenOnNetworkTransientOrUnconfirmedProxyErrors() {
        val clerkTimeout = ApiFailure.Network(IOException("clerk timeout"))
        val orgTimeout = ApiFailure.Network(IOException("org timeout"))
        val verificationErrors =
            listOf<Pair<() -> Unit, () -> Organization>>(
                { throw clerkTimeout } to { testOrganization() },
                { throw httpError(503) } to { testOrganization() },
                {} to { throw orgTimeout },
                {} to { throw httpError(403) },
                {} to { throw httpError(404) },
                {} to { throw httpError(401) },
            )
        for ((refreshError, orgError) in verificationErrors) {
            val auth = TestAuthentication()
            var postReady = false
            check(
                auth,
                configure = { resource ->
                    resource.update = { throw httpError(401) }
                    resource.verifyOrganization = {
                        if (postReady) orgError()
                        else testOrganization(resource.identity.workspaceId)
                    }
                },
            ) { model, resources ->
                runCurrent()
                val original = model.readyWorkspace()
                postReady = true
                auth.refreshAction = { refreshError() }
                step { model.selectBlueHorizon() }
                assertEquals(Stage.Ready, model.stage)
                assertSame(original, model.state.ready)
                assertFalse(resources.single().closed)
            }
        }
    }

    @Test
    fun concurrentPostBootstrap401sCoalesceIntoASingleAuthoritativeVerification() {
        val auth = memberAuth()
        val refreshGate = gate()
        var refreshCalls = 0
        var orgCalls = 0
        var updatedOrg = testOrganization()
        check(
            auth,
            configure = { resource ->
                resource.update = { throw httpError(401) }
                resource.personalInstructions.read = { throw httpError(401) }
                resource.verifyOrganization = {
                    orgCalls++
                    updatedOrg
                }
            },
        ) { model, resources ->
            runCurrent()
            val original = model.readyWorkspace()
            val baselineOrgCalls = orgCalls
            auth.refreshAction = {
                refreshCalls++
                refreshGate.await()
            }
            updatedOrg = testOrganization().copy(computerLimit = 12L)

            step {
                model.selectBlueHorizon()
                original.instructions.open()
            }
            assertEquals(1, refreshCalls)
            assertEquals(Stage.Ready, model.stage)
            assertSame(original, model.state.ready)

            open(refreshGate)
            assertEquals(1, refreshCalls)
            assertEquals(baselineOrgCalls + 1, orgCalls)
            assertEquals(Stage.Ready, model.stage)
            assertEquals(12L, model.readyWorkspace().organization.computerLimit)
            assertFalse(resources.single().closed)
        }
    }

    @Test
    fun postBootstrap401RetiresWhenClerkConfirmsSessionOrMembershipLoss() {
        val authSignedOut = TestAuthentication()
        check(authSignedOut, configure = { it.update = { throw httpError(401) } }) {
            model,
            resources ->
            runCurrent()
            authSignedOut.refreshAction = { authSignedOut.state.value = signedOut() }
            step { model.selectBlueHorizon() }
            val _ = model.assertRetired(Stage.SignIn)
            assertTrue(resources.single().closed)
        }

        val authUnauthenticated = TestAuthentication()
        check(authUnauthenticated, configure = { it.update = { throw httpError(401) } }) {
            model,
            resources ->
            runCurrent()
            authUnauthenticated.refreshAction = { throw ApiFailure.Unauthenticated() }
            step { model.selectBlueHorizon() }
            val _ = model.assertRetired(Stage.AccessRemoved)
            assertTrue(resources.single().closed)
        }

        val authRemovedMembership = TestAuthentication()
        check(authRemovedMembership, configure = { it.update = { throw httpError(401) } }) {
            model,
            resources ->
            runCurrent()
            authRemovedMembership.available =
                authRemovedMembership.available.filterNot { it.id == "org-a" }
            step { model.selectBlueHorizon() }
            val _ = model.assertRetired(Stage.ChooseWorkspace)
            assertTrue(resources.single().closed)
        }
    }

    @Test
    fun postBootstrap401RetiresToAccessRemovedOnConfirmedApiOrganizationDenial() {
        for (denial in listOf(httpError(403, "FORBIDDEN"), httpError(404, "NOT_FOUND"))) {
            var deny = false
            check(
                configure = { resource ->
                    resource.update = { throw httpError(401) }
                    resource.verifyOrganization = {
                        if (deny) throw denial else testOrganization(resource.identity.workspaceId)
                    }
                },
            ) { model, resources ->
                runCurrent()
                deny = true
                step { model.selectBlueHorizon() }
                val _ = model.assertRetired(Stage.AccessRemoved)
                assertTrue(resources.single().closed)
            }
        }
    }

    @Test
    fun workspaceRetirementCancelsInFlightUnauthorizedVerification() {
        val auth = TestAuthentication()
        val refreshGate = gate()
        check(auth, configure = { it.update = { throw httpError(401) } }) { model, resources ->
            try {
                runCurrent()
                auth.refreshAction = { session ->
                    if (session.workspaceId == "org-a") {
                        withContext(NonCancellable) { refreshGate.await() }
                        throw ApiFailure.Unauthenticated()
                    }
                }
                step { model.selectBlueHorizon() }
                step { model.chooseWorkspace("org-b") }
                val replacement = model.readyWorkspace()
                assertEquals("org-b", replacement.identity.workspaceId)
                assertTrue(resources.first().closed)

                open(refreshGate)
                assertEquals(Stage.Ready, model.stage)
                assertSame(replacement, model.state.ready)
                assertFalse(resources.last().closed)
            } finally {
                refreshGate.complete(Unit)
            }
        }
    }

    @Test
    fun businessSurface403And404ErrorsNeverRetireTheActiveWorkspace() {
        for (failure in listOf(httpError(403, "FORBIDDEN"), httpError(404, "NOT_FOUND"))) {
            val auth = TestAuthentication()
            var refreshCalls = 0
            check(
                auth,
                configure = { resource ->
                    resource.update = { throw failure }
                    resource.personalInstructions.read = { throw failure }
                },
            ) { model, resources ->
                runCurrent()
                val original = model.readyWorkspace()
                auth.refreshAction = { refreshCalls++ }
                step {
                    model.selectBlueHorizon()
                    original.instructions.open()
                }
                assertEquals(Stage.Ready, model.stage)
                assertSame(original, model.state.ready)
                assertFalse(resources.single().closed)
                assertEquals(0, refreshCalls)
            }
        }
    }

    @Test
    fun organizationObserverVerifies401IgnoresProxyDenialsAndRetiresOnConfirmedDenial() {
        val auth = TestAuthentication()
        var refreshCalls = 0
        var org: () -> Organization = { testOrganization() }
        check(auth, configure = { it.verifyOrganization = { org() } }) { model, resources ->
            runCurrent()
            val original = model.readyWorkspace()
            step {
                model.foregroundChanged(true)
                original.updates.foreground(true)
            }
            val realtime = resources.single().realtime
            auth.refreshAction = { refreshCalls++ }

            org = { throw httpError(401) }
            step { realtime.invalidate(ChatChanges(organization = true)) }
            assertEquals(1, refreshCalls)
            assertEquals(Stage.Ready, model.stage)
            assertSame(original, model.state.ready)
            assertFalse(resources.single().closed)

            for (proxyError in listOf(httpError(403), httpError(404))) {
                org = { throw proxyError }
                step { realtime.invalidate(ChatChanges(organization = true)) }
                assertEquals(1, refreshCalls)
                assertEquals(Stage.Ready, model.stage)
                assertSame(original, model.state.ready)
                assertFalse(resources.single().closed)
            }

            org = { throw httpError(403, "FORBIDDEN") }
            step { realtime.invalidate(ChatChanges(organization = true)) }
            val _ = model.assertRetired(Stage.AccessRemoved)
            assertTrue(resources.single().closed)
        }
    }
}

private typealias Stage = SessionStage

private typealias EntryFailure = SessionEntryFailure

private typealias Gate = CompletableDeferred<Unit>

private fun gate(): Gate = CompletableDeferred()

private inline fun <T> TestScope.step(action: () -> T): T = action().also { runCurrent() }

private fun TestScope.open(gate: Gate) {
    val _ = gate.complete(Unit)
    runCurrent()
}

private fun signedOut() = AuthenticationState(initialized = true)

private fun secondUserAuth(workspace: String = "org-b") =
    testAuthenticationState("user-b", "session-b", workspace)

private fun SessionModel.chooseWorkspace(workspaceId: String) =
    chooseWorkspace(workspaceId, state.generation)

private fun SessionModel.signOut() = signOut(state.generation)

private fun SessionModel.retry() = retry(state.generation)

private val SessionModel.state: SessionUiState
    get() = uiState.value

private val SessionModel.stage: Stage
    get() = uiState.value.stage

private val SessionModel.readyWorkspaceId: String?
    get() = uiState.value.ready?.identity?.workspaceId

private fun SessionModel.selectBlueHorizon() =
    requireNotNull(uiState.value.ready).preferences.selectColorTheme(MemberColorTheme.BLUE_HORIZON)

private fun memberAccess(workspaceId: String = "org-a", permissions: List<String>? = emptyList()) =
    MembershipAccess(workspaceId, "org:member", permissions)

private fun TestAuthentication.setAccess(vararg access: MembershipAccess) {
    state.value = state.value.copy(membershipAccess = access.toList())
}

private fun SessionModel.assertPicker(
    expectedMemberships: List<WorkspaceMembership>,
    expectedFailure: EntryFailure,
) {
    val current = state
    assertEquals(Stage.ChooseWorkspace, current.stage)
    assertEquals(expectedMemberships, current.memberships)
    assertEquals(expectedFailure, current.entryFailure)
}

private fun SessionModel.assertRetired(expectedStage: Stage): SessionUiState = state.also {
    assertEquals(expectedStage, it.stage)
    assertNull(it.ready)
}

private fun SessionModel.assertSignOutFailure(expected: SessionUiState) =
    assertEquals(expected.copy(signingOut = false, entryFailure = EntryFailure.SignOut), state)
