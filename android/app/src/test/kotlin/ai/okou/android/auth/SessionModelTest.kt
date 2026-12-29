@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.auth

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.*
import ai.okou.android.chat.*
import ai.okou.android.chat.ChatListFilter as Filter
import ai.okou.android.chat.HistoryCursor as Cursor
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
import ai.okou.android.state.SettingsDestination
import androidx.lifecycle.*
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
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
    fun workspaceDenialEndsPendingFirstSendEvenWhenTheSameSessionRecovers() =
        verifyFirstSendEndsOnAccessLoss(Stage.AccessRemoved) { model, _ ->
            model.selectBlueHorizon()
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
        check(auth, { it.update = { throw httpError(403) } }, composerService = service) { model, _
            ->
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

    @Test
    fun cachedDraftSurvivesMetadataRetryAndSendsOnlyOnExplicitSubmit() {
        val verification = gate()
        val auth = memberAuth().apply { refreshAction = { verification.await() } }
        val submissions = mutableListOf<SendRequestVariant4>()
        var organizations = 0
        var preferences = 0
        check(
            auth,
            configure = { resource ->
                resource.verifyOrganization = {
                    organizations++
                    testOrganization()
                }
                resource.loadPreferences = {
                    if (++preferences == 1) throw httpError(400)
                    testPreferences()
                }
            },
            composerService = failingComposerService(onSend = { submissions += it }),
        ) { model, resources ->
            runCurrent()
            val cached = model.state.opening as OpeningWorkspace.Cached
            val draft = checkNotNull(model.state.workspaceModels()?.composer)
            assertSame(cached.draftComposer, draft)
            val target = ComposerTarget()
            step { draft.open(target) }
            step { draft.edit(target, "Before verification") }
            open(verification)
            assertEquals(Stage.Unavailable, model.stage)
            val opened = model.state.opening as OpeningWorkspace.Authorized
            val retrying = checkNotNull(model.state.workspaceModels())
            assertSame(opened.composer, retrying.composer)
            assertSame(opened.history, retrying.authorizedHistory)
            step { opened.composer.open(target) }
            step {
                model.retry()
                model.retry()
            }
            val ready = model.readyWorkspace()
            assertSame(opened.chats, ready.chats)
            assertSame(opened.history, ready.history)
            val composer = ready.composer
            assertSame(opened.composer, composer)
            assertEquals("Before verification", composer.uiState.value.entry(target).text)
            assertEquals(1, organizations)
            assertEquals(2, preferences)
            assertTrue(submissions.isEmpty())
            step { composer.send(target) }
            assertEquals(
                submissions.single().clientEventId,
                composer.uiState.value.entry(target).pending?.eventId,
            )
            step { ready.updates.foreground(true) }
            assertEquals(1, resources.single().realtime.opened.get())
        }
    }

    @Test
    fun foregroundReturnConfirmsOnlyTheCurrentProcessFirstSend() {
        val journalDir = temporary.newFolder()
        val observations = mutableListOf<String>()
        val service = failingComposerService { _, eventId ->
            observations += eventId
            TextDisposition.Consumed
        }
        check(composerService = service, journalDirectory = journalDir) { model, _ ->
            runCurrent()
            val target = ComposerTarget()
            val actual =
                openAndSend(model, target, "Prior-process message")
                    .uiState
                    .value
                    .entry(target)
                    .pending
            assertNotNull(actual)
        }
        // A new process restores drafts, not an earlier process's pending first input.
        check(composerService = service, journalDirectory = journalDir) { model, _ ->
            var acceptedSignals = 0
            val collector =
                backgroundScope.launch(StandardTestDispatcher(testScheduler)) {
                    model.messageAccepted.collect { acceptedSignals++ }
                }
            step { model.foregroundChanged(true) }
            advanceAndRun(4_000)
            val composer = model.readyWorkspace().composer
            val target = ComposerTarget()
            step { composer.open(target) }
            assertNull(composer.uiState.value.entry(target).pending)
            assertTrue(observations.isEmpty())
            assertEquals(0, acceptedSignals)
            step {
                composer.edit(target, "Interactive recovered message")
                composer.send(target)
            }
            step { model.foregroundChanged(false) }
            advanceAndRun(4_000)
            assertEquals(0, acceptedSignals)
            val pending = checkNotNull(composer.uiState.value.entry(target).pending)
            assertTrue(observations.isEmpty())
            step { model.foregroundChanged(true) }
            assertEquals(listOf(pending.eventId), observations)
            assertEquals(1, acceptedSignals)
            collector.cancel()
        }
    }

    @Test
    fun sendingToTheSelectedChatRefreshesItsHistoryAndSwitchingCancelsItsDetail() {
        val refreshing = gate()
        val cancelled = gate()
        var accepted: HistoryEvent? = null
        val composer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun saveComposerDraft(target: ServerDraftTarget, text: String) =
                    Unit

                override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
                    val eventId = checkNotNull(request.clientEventId)
                    accepted = HistoryEvent.decode(promptEventWire(eventId, 1, "Hello"))
                    return AcceptedInput(checkNotNull(request.threadId))
                }
            }
        val factory = WorkspaceSessionFactory { identity, tokens ->
            val chats =
                object : TestChatService() {
                    override suspend fun historySnapshot(threadId: String): HistorySnapshot =
                        throw httpError(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND")

                    override suspend fun historyRows(
                        threadId: String,
                        cursor: Cursor,
                    ): HistoryPage {
                        val event =
                            accepted?.takeIf { it.seqId > cursor.seqId }
                                ?: return HistoryPage(emptyList(), cursor, false)
                        return HistoryPage(listOf(event), Cursor(event.id, event.seqId), false)
                    }

                    override suspend fun threadDetail(threadId: String): ThreadDetail {
                        if (accepted == null) return ThreadDetail(null)
                        refreshing.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            cancelled.complete(Unit)
                        }
                    }
                }
            Resource(identity, tokens, composer, chats = chats)
        }
        check(workspaceFactory = factory) { session, _ ->
            runCurrent()
            val history = session.readyWorkspace().history
            history.open(testConfirmedChat())
            history.uiState.first {
                it.phase == HistoryPhase.Ready && it.detailPhase == ChatReadPhase.Ready
            }
            openAndSend(session, ComposerTarget(threadId = CHAT_PERSONAL), "Hello")
            refreshing.await()
            val event = checkNotNull(accepted)
            history.uiState.first { event.id in it.transcript?.persistedIds.orEmpty() }

            step { session.chooseWorkspace("org-b") }
            assertTrue(cancelled.isCompleted)
            assertAllNull(history.uiState.value.thread, history.uiState.value.transcript)
            assertEquals("org-b", session.readyWorkspaceId)
            assertNull(session.readyWorkspace().history.uiState.value.thread)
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
                    it.update = { throw httpError(401) }
                },
                afterClear = { fixture.close() },
                extraScopes = { trackedScopes },
            ) { model, _ ->
                releaseLatches(releaseSubmission) {
                    runCurrent()
                    val original = model.readyWorkspace()
                    val originalCards = requireNotNull(original.actionCards).trackIn(trackedScopes)
                    val actions = requireNotNull(originalCards.codexResets)
                    actions.reset(codexResetRequest, requireNotNull(actions.readAccount().account))
                    submissionStarted.await()

                    runStep { original.preferences.selectColorTheme(MemberColorTheme.BLUE_HORIZON) }
                    assertEquals(SessionStage.Unavailable, model.uiState.value.stage)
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

    @Test
    fun transcriptAndMailInvalidateSharedDirectoryAfterAuthorization(): Unit =
        ConnectorApiFixture().use { fixture ->
            val trackedScopes = mutableListOf<Job>()
            check(
                configure = {
                    it.connectors = fixture.service
                    it.enableMailDrafts()
                },
                afterClear = { fixture.close() },
                extraScopes = { trackedScopes },
            ) { model, _ ->
                runCurrent()
                val ready = model.readyWorkspace()
                val directory = checkNotNull(ready.connectors).trackIn(trackedScopes)
                val transcript =
                    checkNotNull(ready.actionCards?.connectors?.authorization)
                        .authorization
                        .trackIn(trackedScopes)
                val mail = checkNotNull(ready.actionCards.mailReconnectAuthorization)
                assertSame(transcript, mail)
                assertNotSame(directory, transcript)
                for ((index, authorization) in listOf(transcript, mail).withIndex()) {
                    val slug = if (index == 0) CONNECTOR_CALENDAR else "gmail"
                    val target = ConnectorTarget.Builtin(slug)
                    val id =
                        if (index == 0) CONNECTOR_CALENDAR_SECONDARY else CONNECTOR_GMAIL_ACCOUNT
                    directory.setOpen(true, loadBrowse = false)
                    directory.select(target)
                    directory.uiState.first {
                        it.slug == slug && it.accounts.data != null && it.connected.data != null
                    }
                    directory.setOpen(false)
                    assertNotNull(directory.uiState.value.accounts.data)
                    if (index == 0)
                        assertNotNull(directory.uiState.value.connected.data?.get(target))
                    authorization.setOpen(true, loadBrowse = false)
                    authorization.select(target)
                    authorization.uiState.first {
                        it.detail.data != null && it.accounts.data != null
                    }
                    authorization.startAuthorization(id.takeIf { index == 0 }, "oauth", emptyMap())
                    val started = authorization.uiState.first { it.action?.busy != true }
                    assertTrue(
                        "Expected browser authorization for $slug",
                        started.action?.authorization is ConnectorAuthorization.Browser,
                    )
                    authorization.openBrowser { url ->
                        assertEquals(CONNECTOR_AUTHORIZATION_URL, url.toString())
                        true
                    }
                    if (index == 0) fixture.reauthorizeCalendar() else fixture.authorizeGmail()
                    authorization.checkAuthorization()
                    val authorized =
                        authorization.uiState.first {
                            it.action?.result == ConnectorResult.Authorized
                        }
                    assertEquals(id, authorized.action?.target?.connectionId)
                    assertNull(directory.uiState.value.accounts.data)
                    assertNull(directory.uiState.value.connected.data?.get(target))
                    authorization.setOpen(false)
                }
            }
        }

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
                resource.readInstructions = { heldInstructions?.await() ?: savedInstructions }
                resource.update = { if (rejectPreferenceWrite) throw httpError(401) }
            },
        ) { model, _ ->
            val ready = primeInstructions(model, "Cached instructions")

            // A 401 on an unrelated workspace surface retires the session and evicts the
            // application-scoped PersonalInstructionsDraftStore 10-minute snapshot.
            rejectPreferenceWrite = true
            step { ready.preferences.selectColorTheme(MemberColorTheme.BLUE_HORIZON) }
            assertEquals(SessionStage.Unavailable, model.uiState.value.stage)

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
                resource.readInstructions = { heldInstructions?.await() ?: savedInstructions }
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
    fun aLateDirectoryMutationCannotRefreshTheReplacementWorkspaceCard() {
        val reply = gate()
        val device = ownedDevice().copy(id = remoteDeviceRequest.deviceId)
        val replacement = DeviceBackend(device.id)
        check(
            configure = { resource ->
                val original = resource.identity.workspaceId == "org-a"
                if (!original) resource.remoteDevices = replacement
                resource.remoteDeviceDirectory =
                    StubDirectoryService(
                        devices = listOf(device),
                        renameHandler = { _, name ->
                            if (original) withContext(NonCancellable) { reply.await() }
                            name
                        },
                    )
            },
        ) { model, _ ->
            runCurrent()
            val previous = checkNotNull(model.readyWorkspace().computers)
            step { previous.setOpen(true) }
            step { previous.renameDevice(device.id, "Old desktop") }
            try {
                assertTrue(device.id in previous.uiState.value.pendingRenameDeviceIds)
                step { model.chooseWorkspace("org-b") }
                val current = model.readyWorkspace()
                val actions = checkNotNull(current.actionCards?.remoteDeviceActions)
                val directory = checkNotNull(current.computers)
                step { directory.setOpen(true) }
                step { actions.activate(remoteDeviceRequest) }
                assertEquals(
                    ActionModel.Status.Ready,
                    actions.currentState(remoteDeviceRequest).status,
                )

                // A directory refresh would now expose the new grant on the card.
                replacement.accessAllowed = true
                open(reply)
                assertTrue(previous.uiState.value.pendingRenameDeviceIds.isEmpty())
                assertEquals(
                    ActionModel.Status.Ready,
                    actions.currentState(remoteDeviceRequest).status,
                )

                step { directory.renameDevice(device.id, "New desktop") }
                assertEquals(
                    ActionModel.Status.Allowed,
                    actions.currentState(remoteDeviceRequest).status,
                )
            } finally {
                reply.complete(Unit)
            }
        }
    }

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

            auth.refreshAction = { throw httpError(503) }
            model.foregroundChanged(false)
            step { model.foregroundChanged(true) }
            assertEquals(SessionStage.Unavailable, model.uiState.value.stage)

            auth.refreshAction = {}
            backend.recoverAuthorization()
            model.foregroundChanged(false)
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
                it.update = { throw httpError(401) }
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
            assertEquals(SessionStage.Unavailable, model.uiState.value.stage)
            assertTrue(resources.single().closed)
            grantResponse.complete(Unit)
            backend.accessAllowed = true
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
            backend.accessAllowed = false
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
        assertEquals(SessionStage.Unavailable, model.uiState.value.stage)
        return ready
    }

    private class DeviceBackend(private val deviceId: String) :
        RemoteDeviceActionService, ChatComposerService by TestChatComposerService() {
        val grants = mutableListOf<String>()
        val sends = mutableListOf<String>()
        var beforeGrantResponse: suspend () -> Unit = {}
        var accessAllowed = false
        private var acceptsFollowup = false

        override suspend fun remoteDeviceDirectory() =
            RemoteDeviceDirectorySnapshot(
                listOf(RemoteDeviceDirectoryEntry(deviceId, "Desktop", accessAllowed)),
            )

        override suspend fun hostPresence(hostId: String) = error("Unexpected host $hostId")

        override suspend fun approveRemoteConnection(
            threadId: String,
            deviceId: String,
            requireCurrent: () -> Unit,
        ): ApprovedRemoteDevice {
            requireCurrent()
            grants += deviceId
            beforeGrantResponse()
            accessAllowed = true
            return ApprovedRemoteDevice(deviceId, "Desktop", true)
        }

        override suspend fun approveRemoteDeviceService(
            deviceId: String,
            target: RemoteDeviceAccessTarget,
            threadId: String,
            duration: RemoteDeviceDuration,
            batch: RemoteDeviceRequest?,
            requireCurrent: () -> Unit,
        ) {
            error("Unexpected service grant")
        }

        override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
            val eventId = requireNotNull(request.clientEventId)
            sends += eventId
            if (!acceptsFollowup) throw httpError(401)
            return AcceptedInput(requireNotNull(request.threadId))
        }

        fun recoverAuthorization() {
            acceptsFollowup = true
        }
    }

    @Test
    fun reconnectRefreshesOnlyTheActiveDraftAndMergesExplicitTargets() {
        val context = CompletableDeferred<Boolean>()
        val reads = mutableListOf<ServerDraftTarget>()
        val remote = mutableMapOf<ServerDraftTarget, String>()
        val service =
            object : TestChatComposerService() {
                override suspend fun newChatReady() = context.await()

                override suspend fun composerDraft(target: ServerDraftTarget) =
                    plainDraftDocument(remote[target].orEmpty()).also { reads += target }
            }
        check(composerService = service, immediateMain = true) { session, resources ->
            runCurrent()
            val ready = session.readyWorkspace()
            val composer = ready.composer
            val realtime = resources.single().realtime
            val project = ComposerTarget(projectId = CHAT_PROJECT)
            val workspace = ServerDraftTarget()
            step {
                composer.open(project)
                ready.updates.foreground(true)
                realtime.invalidate()
            }
            assertTrue(reads.isEmpty())
            remote[workspace] = "Shared draft"
            step { context.complete(true) }
            assertEquals(listOf(workspace), reads)
            assertEquals("Shared draft", composer.uiState.value.entry(project).text)

            reads.clear()
            remote[workspace] = "Changed on Web"
            step { realtime.invalidate() }
            assertEquals(listOf(workspace), reads)
            assertEquals("Changed on Web", composer.uiState.value.entry(ComposerTarget()).text)

            val chat = ComposerTarget(threadId = CHAT_PERSONAL)
            val thread = ServerDraftTarget(CHAT_PERSONAL)
            step {
                composer.pause(project)
                composer.open(chat)
            }
            reads.clear()
            remote[thread] = "First remote edit"
            // An explicit notification alone still needs a saved draft or selected history.
            step { realtime.invalidate(ChatChanges(draftTargets = setOf(CHAT_PERSONAL))) }
            assertTrue(reads.isEmpty())
            assertEquals("", composer.uiState.value.entry(chat).text)

            step { realtime.invalidate() }
            assertEquals(listOf(thread), reads)
            assertEquals("First remote edit", composer.uiState.value.entry(chat).text)

            reads.clear()
            remote[thread] = "Reply"
            remote[workspace] = "Explicit update"
            step {
                val chatChanges =
                    ChatChanges(resync = true, draftTargets = setOf(CHAT_PERSONAL, "new"))
                realtime.invalidate(chatChanges)
            }
            assertEquals(2, reads.size)
            assertEquals(setOf(thread, workspace), reads.toSet())
            assertEquals("Reply", composer.uiState.value.entry(chat).text)
            assertEquals("Explicit update", composer.uiState.value.entry(project).text)
        }
    }

    @Test
    fun realtimeRefreshesOnlyEligibleDraftsOnceInTheCurrentWorkspace() {
        val reads = mutableListOf<ServerDraftTarget>()
        var remoteText = "Original"
        var holdRead: CompletableDeferred<Unit>? = null
        val service =
            object : TestChatComposerService() {
                override suspend fun newChatReady() = true

                override suspend fun composerDraft(target: ServerDraftTarget) =
                    plainDraftDocument(remoteText).also {
                        reads += target
                        holdRead?.let { gate -> withContext(NonCancellable) { gate.await() } }
                    }
            }
        check(composerService = service) { session, resources ->
            runCurrent()
            val target = ComposerTarget()
            fun openDraft(): ReadyWorkspace {
                val ready = session.readyWorkspace()
                step {
                    ready.composer.open(target)
                    ready.updates.foreground(true)
                }
                assertEquals(remoteText, ready.composer.uiState.value.entry(target).text)
                reads.clear()
                return ready
            }

            val first = openDraft()
            val original = resources.single().realtime
            val changed = ChatChanges(draftTargets = setOf("new", CHAT_PERSONAL))
            remoteText = "Edited elsewhere"
            step { original.invalidate(changed) }
            assertEquals(listOf(ServerDraftTarget()), reads)
            assertEquals(remoteText, first.composer.uiState.value.entry(target).text)

            reads.clear()
            remoteText = "Late edit"
            val stale = CompletableDeferred<Unit>()
            val second =
                try {
                    holdRead = stale
                    step { original.invalidate() }
                    assertEquals(listOf(ServerDraftTarget()), reads)
                    step { session.chooseWorkspace("org-b", session.uiState.value.generation) }
                    assertEquals(1, original.closed.get())
                    holdRead = null
                    remoteText = "Another workspace"
                    openDraft()
                } finally {
                    stale.complete(Unit)
                }
            runCurrent()
            assertEquals("Edited elsewhere", first.composer.uiState.value.entry(target).text)
            assertEquals("Another workspace", second.composer.uiState.value.entry(target).text)
            val replacement = resources.last().realtime
            assertEquals(1, replacement.opened.get())
            remoteText = "Second workspace"
            step {
                first.updates.foreground(true)
                original.invalidate(changed)
            }
            assertTrue(reads.isEmpty())
            assertEquals(1, original.opened.get())
            step { replacement.invalidate(changed) }
            assertEquals(listOf(ServerDraftTarget()), reads)
            assertEquals(remoteText, second.composer.uiState.value.entry(target).text)
        }
    }

    @Test
    fun usageEventsForMultipleThreadsRefreshOnlyTheVisiblePersonalBalanceOnce() {
        var credits = 50L
        var packReads = 0
        var organizationReads = 0
        check(
            configure = { resource ->
                resource.verifyOrganization = {
                    organizationReads++
                    testOrganization(resource.identity.workspaceId)
                }
                resource.readUsagePack = {
                    packReads++
                    UsagePackCreditsResponse(UsagePackCredits(credits, credits, 0))
                }
            },
        ) { model, resources ->
            runStep { model.foregroundChanged(true) }
            val ready = model.readyWorkspace()
            runStep { ready.updates.foreground(true) }
            val beforeUsage = organizationReads
            val changes = ChatChanges(usageThreads = setOf(CHAT_PERSONAL, CHAT_IN_PROJECT))
            val realtime = resources.single().realtime
            val balance = ready.settings.creditBalance.state
            runStep { ready.settings.visible(SettingsDestination.CreditBalance) }
            assertEquals(50L, balance.value.usagePack.value?.totalCredits)
            assertFalse(balance.value.showWorkspaceCredits)
            credits = 35L
            runStep { realtime.invalidate(changes) }
            assertEquals(35L, balance.value.usagePack.value?.totalCredits)
            assertEquals(2, packReads)
            assertEquals(beforeUsage, organizationReads)

            ready.settings.visible(null)
            runStep { realtime.invalidate(changes) }
            assertEquals(2, packReads)
        }
    }

    @Test
    fun organizationRetryAbsorbsInvalidationsDuringBackoffOnRecoveryAndExhaustion() {
        check { model, resources ->
            step { model.foregroundChanged(true) }
            step { model.readyWorkspace().updates.foreground(true) }
            val resource = resources.single()
            for (recover in listOf(false, true)) {
                var attempts = 0
                resource.verifyOrganization = {
                    attempts++
                    if (attempts < 3 || !recover) throw httpError(503)
                    testOrganization().copy(computerLimit = 42L)
                }

                step { resource.realtime.invalidate(ChatChanges(organization = true)) }
                for (attempt in 1..2) {
                    advanceAndRun(1_000)
                    step { resource.realtime.invalidate(ChatChanges(billing = true)) }
                    expectAfter(1_999) { assertEquals(attempt, attempts) }
                    expectAfter(1) { assertEquals(attempt + 1, attempts) }
                }
                assertEquals(
                    if (recover) 42L else 5L,
                    model.readyWorkspace().organization.computerLimit,
                )
            }
        }
    }

    @Test
    fun realtimeResyncOrganizationAndBillingRefreshMetadataAndCancelOnSwitch() {
        val auth = TestAuthentication()
        var orgAReads = 0
        var orgAComputerLimit = 2L
        var orgARole = OrganizationRole.MEMBER
        var heldRefresh: CompletableDeferred<Organization>? = null
        check(
            auth,
            configure = { resource ->
                if (resource.identity.workspaceId == "org-a")
                    resource.verifyOrganization = {
                        orgAReads++
                        val gate = heldRefresh
                        if (gate != null) gate.await()
                        else
                            Organization(
                                id = "org-a",
                                name = "Workspace A",
                                tier = "pro",
                                role = orgARole,
                                computerLimit = orgAComputerLimit,
                            )
                    }
            },
        ) { model, resources ->
            step { model.foregroundChanged(true) }
            val realtime = resources.single().realtime
            assertEquals(1, orgAReads)
            // Hold the foreground resync while two reconnects arrive.
            val firstRefresh = CompletableDeferred<Organization>()
            heldRefresh = firstRefresh
            step { model.readyWorkspace().updates.foreground(true) }
            repeat(2) { step { realtime.invalidate(ChatChanges(resync = true)) } }
            assertEquals(2, orgAReads)
            assertEquals(2L, model.readyWorkspace().organization.computerLimit)
            assertEquals(OrganizationRole.MEMBER, model.readyWorkspace().organization.role)
            orgAComputerLimit = 6L
            heldRefresh = null
            runStep { firstRefresh.complete(model.readyWorkspace().organization) }
            assertEquals(3, orgAReads)
            assertEquals(6L, model.readyWorkspace().organization.computerLimit)

            // computerAccessLimitChanged -> ChatChanges(organization = true) refreshes
            // computerLimit
            orgAComputerLimit = 10L
            realtime.invalidate(ChatChanges(remoteDevices = true, organization = true))
            runCurrent()
            assertEquals(4, orgAReads)
            assertEquals(10L, model.readyWorkspace().organization.computerLimit)

            // billing:changed -> ChatChanges(billing = true) refreshes role/plan metadata
            orgAComputerLimit = 25L
            orgARole = OrganizationRole.ADMIN
            runStep { realtime.invalidate(ChatChanges(billing = true)) }
            assertEquals(5, orgAReads)
            assertEquals(25L, model.readyWorkspace().organization.computerLimit)
            assertEquals(OrganizationRole.ADMIN, model.readyWorkspace().organization.role)

            // Returning from background (e.g. after Manage limit in browser) refreshes
            // organization once without relying on realtime resync bursts
            orgAComputerLimit = 40L
            orgARole = OrganizationRole.MEMBER
            model.foregroundChanged(false)
            step { realtime.invalidate(ChatChanges(resync = true)) }
            assertEquals(5, orgAReads)
            step { model.foregroundChanged(true) }
            assertEquals(6, orgAReads)
            assertEquals(40L, model.readyWorkspace().organization.computerLimit)
            assertEquals(OrganizationRole.MEMBER, model.readyWorkspace().organization.role)

            // In-flight organization refresh is cancelled and ignored when switching workspaces
            val staleRefresh = CompletableDeferred<Organization>()
            heldRefresh = staleRefresh
            runStep { realtime.invalidate(ChatChanges(organization = true)) }
            assertEquals(7, orgAReads)

            step { model.chooseWorkspace("org-b", model.uiState.value.generation) }
            staleRefresh.complete(
                Organization(
                    id = "org-a",
                    name = "Stale Workspace A",
                    tier = "pro",
                    role = OrganizationRole.ADMIN,
                    computerLimit = 99L,
                ),
            )
            runCurrent()
            assertEquals("org-b", model.readyWorkspace().identity.workspaceId)
            assertEquals("org-b", model.readyWorkspace().organization.id)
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
            listOf(httpError(401), httpError(403), httpError(404), ApiFailure.Unauthenticated())) {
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
                val temporary = failure is ApiFailure.Http && failure.status == 401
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
    fun chooseWorkspaceNotificationSwitchSurvivesIntermediateActiveIncompleteSnapshot() {
        val sdkWorkspace = MutableStateFlow<String?>(null)
        val auth = TestAuthentication(inactiveAuthState(choosingWorkspace = true))
        auth.available =
            listOf(
                WorkspaceMembership("org-a", "Workspace A", "org:member"),
                WorkspaceMembership("org-b", "Workspace B", "org:member"),
            )
        val taps = NotificationTapInbox()
        val enteredIntermediate = gate()
        val publishComplete = gate()
        auth.selectAction = { expected, workspaceId ->
            sdkWorkspace.value = workspaceId
            // Clerk updates clientFlow (active = true, choosingWorkspace = false) before
            // isAuthFlowCompleteFlow emits complete = true.
            val nativeSession =
                NativeSession(
                    expected.userId,
                    expected.sessionId,
                    workspaceId,
                    true,
                    false,
                )
            auth.state.value = AuthenticationState(initialized = true, session = nativeSession)
            val _ = enteredIntermediate.complete(Unit)
            publishComplete.await()
            auth.state.value = auth.state.value.copy(complete = true)
            awaitClerkWorkspaceSelection(expected, workspaceId, sdkWorkspace, auth.state)
        }
        check(auth, notificationTaps = taps) { model, _ ->
            runCurrent()
            assertEquals(Stage.ChooseWorkspace, model.stage)
            val destination = notificationTap()
            step { taps.submit(destination) }
            assertTrue(enteredIntermediate.isCompleted)
            // The intermediate active-yet-incomplete tick must not discard the pending tap.
            assertEquals(destination, taps.pending.value)
            open(publishComplete)
            assertEquals(Stage.Ready, model.stage)
            assertEquals("org-b", model.readyWorkspaceId)
            assertEquals(destination, taps.pending.value)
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
            assertTrue(lease.retired)
            val replacement = checkNotNull(model.workspaceCache)
            expectFailure<CancellationException> { lease.saveUnread(unread) }
            assertNotEquals(unread, replacement.loadUnread())
        }
    }

    @Test
    fun switchingWorkspacesCancelsSnapshotRecoveryAndWarmsTheReplacementLease() {
        val recovering = gate()
        val cancelled = gate()
        val factory = WorkspaceSessionFactory { identity, tokens ->
            val chats =
                object : TestChatService() {
                    override suspend fun indicators() =
                        Indicators(
                            mapOf(CHAT_PERSONAL to IndicatorsThreadsValue.ACTIVE),
                            emptyMap(),
                        )

                    override suspend fun historyCatchUp(
                        cursors: Map<String, Cursor>,
                    ): HistoryBatch {
                        if (identity.workspaceId == "org-a")
                            return HistoryBatch(emptyMap(), cursors.keys.toList())
                        val event = HistoryEvent.decode(historyEventWire(seq = 42))
                        return HistoryBatch(mapOf(CHAT_PERSONAL to listOf(event)), emptyList())
                    }

                    override suspend fun historySnapshot(threadId: String): HistorySnapshot {
                        recovering.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            cancelled.complete(Unit)
                        }
                    }
                }
            Resource(identity, tokens, TestChatComposerService(), chats = chats)
        }
        check(workspaceFactory = factory) { model, _ ->
            step { model.foregroundChanged(true) }
            model.readyWorkspace().updates.foreground(true)
            recovering.await()

            step { model.chooseWorkspace("org-b") }
            assertTrue(cancelled.isCompleted)
            assertEquals("org-b", model.readyWorkspaceId)
            val replacement = model.readyWorkspace()
            replacement.updates.foreground(true)
            replacement.entries.warming.state.first { it.phase == ChatReadPhase.Ready }
            val history = checkNotNull(model.workspaceCache).loadHistory(CHAT_PERSONAL)
            assertEquals(42L, history?.checkpoint?.cursor?.seqId)
        }
    }

    @Test
    fun deniedVerificationReleasesTheCachedLeaseWithoutWaitingForAnotherWorkspace() {
        val verification = gate()
        check(memberAuth().apply { refreshAction = { verification.await() } }) { model, resources ->
            runCurrent()
            val lease = checkNotNull(model.workspaceCache)
            step { verification.completeExceptionally(httpError(403)) }
            val _ = model.assertRetired(Stage.AccessRemoved)
            assertNull(model.state.workspaceModels())
            assertTrue(resources.single().closed)
            assertNull(model.workspaceCache)
            assertTrue(lease.retired)
            expectFailure<CancellationException> { lease.loadUnread() }
        }
    }

    @Test
    fun existingChatDatabaseWarmsWhileAuthenticationIsPending() {
        lateinit var database: File
        fun schemaVersion(file: File): Long =
            BundledSQLiteDriver().open(file.path).use { conn ->
                conn.prepare("PRAGMA user_version").use { stmt ->
                    check(stmt.step())
                    stmt.getLong(0)
                }
            }
        check(
            TestAuthentication(AuthenticationState()),
            prepareCache = { dir ->
                database = dir.resolve("chats.db")
                assertEquals(0L, schemaVersion(database))
            },
        ) { model, resources ->
            runCurrent()
            assertEquals(Stage.Restoring, model.stage)
            assertTrue(resources.isEmpty())
            assertTrue(schemaVersion(database) > 0)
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
    fun clerkMembershipFailuresHonorRetryAfterAndPublishOnlyAConfirmedResult() {
        val auth = noWorkspaceAuth()
        var attempts = 0
        auth.membershipsAction = {
            when (++attempts) {
                1 -> throw httpError(429, retryAfter = 1L)
                2 -> throw httpError(503, retryAfter = -1L)
                3 -> throw httpError(503)
                else -> auth.available
            }
        }
        check(auth) { model, _ ->
            fun awaitRetry(delayMs: Long, before: Int) {
                expectAfter(delayMs - 1) { assertEquals(before, attempts) }
                expectAfter(1) { assertEquals(before + 1, attempts) }
            }
            step { model.foregroundChanged(true) }
            assertEquals(Stage.LoadingWorkspace, model.stage)
            awaitRetry(1_000, 1)
            assertEquals(Stage.LoadingWorkspace, model.stage)
            awaitRetry(3_000, 2)
            assertEquals(Stage.Unavailable, model.stage)
            assertTrue(model.state.entryReadFailed)
            awaitRetry(3_000, 3)
            assertEquals(Stage.ChooseWorkspace, model.stage)
            assertEquals(auth.available, model.state.memberships)
            assertFalse(model.state.entryReadFailed)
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
    fun failedPreparationAfterClerkConfirmsSelectionRestoresThePicker() {
        val allowFirstRead = gate()
        var failRead = true
        var selections = 0
        checkEntryPicker(
            configure = { resource ->
                resource.verifyOrganization = {
                    allowFirstRead.await()
                    if (failRead) throw httpError(503)
                    else testOrganization(resource.identity.workspaceId)
                }
            },
        ) { auth, model, resources, picker ->
            auth.selectAction = { _, _ -> selections++ }
            step { model.chooseWorkspace("org-a") }
            assertEquals(Stage.LoadingWorkspace, model.stage)
            step { auth.state.value = testAuthenticationState() }
            assertEquals(Stage.LoadingWorkspace, model.stage)
            assertNull(model.state.opening)
            open(allowFirstRead)
            model.assertPicker(picker.memberships, EntryFailure.Selection)
            assertTrue(resources.single().closed)
            failRead = false
            step { model.chooseWorkspace("org-a") }
            assertEquals("org-a", model.readyWorkspaceId)
            assertEquals(1, selections)
        }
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
    fun notificationTapForTheManuallySelectedEntryWorkspaceSurvivesPreparation() {
        val taps = NotificationTapInbox()
        checkEntryPicker(notificationTaps = taps) { auth, model, _, _ ->
            val refreshEntered = gate()
            val releaseRefresh = gate()
            auth.refreshAction = {
                val _ = refreshEntered.complete(Unit)
                releaseRefresh.await()
            }
            step { model.chooseWorkspace("org-a") }
            assertTrue(refreshEntered.isCompleted)
            assertEquals(Stage.LoadingWorkspace, model.stage)
            assertNull(model.state.opening)
            val tap = notificationTap("org-a", "run-1", "tap-entry-org-a")
            step { taps.submit(tap) }
            // Re-emit state while entrySelection still hides opening to verify no spurious failure.
            step { auth.setAccess(memberAccess(permissions = null)) }
            assertEquals(tap, taps.pending.value)
            assertNull(model.notificationSwitchFailureId.value)
            open(releaseRefresh)
            assertEquals("org-a", model.readyWorkspaceId)
            assertEquals(tap, taps.pending.value)
            assertNull(model.notificationSwitchFailureId.value)
        }
    }

    @Test
    fun returningToRequiredUpdateDoesNotDispatchForegroundRegistration() {
        val auth = TestAuthentication()
        val required = MutableStateFlow(false)
        var foregroundSyncs = 0
        check(
            auth,
            updatesRequired = required,
            pushRegistrar = {
                val file = temporary.newFolder().resolve("registration.preferences_pb")
                AndroidPushRegistrar(
                    authentication = auth,
                    // Keep the worker enabled to observe SessionModel's own dispatch boundary.
                    updatesRequired = MutableStateFlow(false),
                    store = AndroidPushStore.create(backgroundScope) { file },
                    service = TestAndroidPushService(),
                    tokenProvider = { PushTokenResult.Unavailable },
                    apiOrigin = "https://api.okou.ai",
                    applicationId = null,
                    notificationsEnabled = { false },
                    ensureChannel = { foregroundSyncs++ },
                    scope = backgroundScope,
                )
            },
        ) { model, _ ->
            runStep { model.foregroundChanged(true) }
            assertEquals(1, foregroundSyncs)
            model.foregroundChanged(false)
            runStep { required.value = true }
            assertEquals(Stage.UpdateRequired, model.stage)
            runStep { model.foregroundChanged(true) }
            assertEquals(1, foregroundSyncs)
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
    private fun TestAuthentication.holdInvitations(): Gate {
        val invitations = gate()
        pendingInvitationsAction = {
            invitations.await()
            emptyList()
        }
        return invitations
    }

    @Test
    fun replacingTheInitialNotificationKeepsOneMembershipReadAndOneActivation() {
        val auth = noWorkspaceAuth()
        auth.available = auth.available.filter { it.id == "org-b" }
        val memberships = gate()
        val invitations = auth.holdInvitations()
        val activation = gate()
        val taps = NotificationTapInbox()
        val first = notificationTap()
        val latest =
            notificationTap(notificationId = "another-run")
                .copy(
                    threadId = "22222222-2222-4222-8222-222222222222",
                )
        val selections = auth.recordSelections(activation)
        var reads = 0
        auth.membershipsAction = {
            reads++
            memberships.await()
            auth.available
        }
        check(auth, notificationTaps = taps) { model, resources ->
            runCurrent()
            step { taps.submit(first) }
            assertEquals(1, reads)
            assertTrue(selections.isEmpty())
            open(memberships)
            assertEquals(listOf("org-b"), selections)
            step { taps.submit(latest) }
            open(invitations)
            assertEquals(Stage.LoadingWorkspace, model.stage)
            assertTrue(model.state.working)
            assertEquals(1, reads)
            assertEquals(listOf("org-b"), selections)
            open(activation)
            assertEquals("org-b", model.readyWorkspaceId)
            assertEquals("org-b", resources.single().identity.workspaceId)
            assertEquals(latest, taps.pending.value)
            assertEquals(1, reads)
            assertEquals(listOf("org-b"), selections)
            assertNull(model.notificationSwitchFailureId.value)
        }
    }

    @Test
    fun initialChatStillChecksAccessAfterSelectingTheWorkspace() {
        val auth = noWorkspaceAuth()
        auth.available = auth.available.filter { it.id == "org-b" }
        val taps = NotificationTapInbox().apply { submit(notificationTap()) }
        auth.refreshAction = { session ->
            if (session.workspaceId == "org-b") throw httpError(403)
        }
        check(auth, notificationTaps = taps) { model, resources ->
            runCurrent()
            assertNull(model.assertRetired(Stage.AccessRemoved).opening)
            assertNull(taps.pending.value)
            assertTrue(resources.isEmpty())
        }
    }

    @Test
    fun initialChatKeepsTheRefreshedRoleWhenPermissionsAreMissing() =
        checkInitialChatRoleChange(permissions = null)

    @Test
    fun initialChatKeepsTheRefreshedRoleWhenOpeningWithCachedPermissions() =
        checkInitialChatRoleChange(permissions = emptyList())

    private fun checkInitialChatRoleChange(permissions: List<String>?) {
        val auth = noWorkspaceAuth()
        val other = WorkspaceMembership("org-a", "Workspace A", "org:admin")
        val target = WorkspaceMembership("org-b", "Workspace B", "org:admin")
        auth.available = listOf(other, target)
        val taps = NotificationTapInbox().apply { submit(notificationTap()) }
        var reads = 0
        auth.membershipsAction = {
            reads++
            auth.available
        }
        val select = auth.selectAction
        auth.selectAction = { session, id ->
            auth.available = listOf(other, target.copy(role = "org:member"))
            auth.setAccess(memberAccess(id, permissions))
            select(session, id)
        }
        check(auth, notificationTaps = taps) { model, _ ->
            runCurrent()
            assertEquals("org-b", model.readyWorkspaceId)
            assertFalse(
                model.readyWorkspace().settings.creditBalance.state.value.showWorkspaceCredits,
            )
            assertEquals(auth.available, model.state.memberships)
            assertEquals(1, reads)
        }
    }

    @Test
    fun anAppEntryTakesOverTheNotificationLookupForTheSameWorkspace() {
        val auth = TestAuthentication()
        val memberships = auth.available
        auth.available = memberships.filter { it.id == "org-a" }
        val taps = NotificationTapInbox()
        val entries = AppEntryInbox()
        val latest = AppEntryRequest(action = AppEntryAction.OpenChat("user-a", "org-b", "chat-2"))
        val lookup = gate()
        var reads = 0
        check(auth, notificationTaps = taps, appEntries = entries) { model, _ ->
            runCurrent()
            auth.membershipsAction = {
                reads++
                lookup.await()
                memberships
            }
            auth.selectAction = { _, _ -> throw IOException("Selection failed") }
            step { taps.submit(notificationTap()) }
            assertEquals(1, reads)
            step {
                taps.clear()
                entries.submit(latest)
            }
            open(lookup)
            assertEquals(1, reads)
            assertEquals(latest.id, model.notificationSwitchFailureId.value)
            assertNull(entries.pending.value)
            assertEquals("org-a", model.readyWorkspaceId)
        }
    }

    @Test
    fun initialChatFailureIsNotRetriedWhenInvitationsReturn() =
        checkInitialChatFailure(invitationsFirst = false)

    @Test
    fun queuedChatWinsOverAutomaticSelectionWhenInvitationsReturnFirst() =
        checkInitialChatFailure(invitationsFirst = true)

    private fun checkInitialChatFailure(invitationsFirst: Boolean) {
        val auth = TestAuthentication(inactiveAuthState(choosingWorkspace = true))
        auth.available = auth.available.filter { it.id == "org-b" }
        val delayed = gate()
        val activation = gate()
        val entries = AppEntryInbox()
        val request = AppEntryRequest(action = AppEntryAction.OpenChat("user-a", "org-b", "chat-b"))
        val latest = AppEntryRequest(action = AppEntryAction.OpenChat("user-a", "org-b", "chat-c"))
        val selections = mutableListOf<String>()
        var reads = 0
        auth.membershipsAction = {
            reads++
            if (invitationsFirst) delayed.await()
            auth.available
        }
        auth.pendingInvitationsAction = {
            if (!invitationsFirst) delayed.await()
            emptyList()
        }
        auth.selectAction = { _, id ->
            selections += id
            activation.await()
            throw IOException("Selection failed")
        }
        check(auth, appEntries = entries) { model, resources ->
            runCurrent()
            step { entries.submit(request) }
            if (invitationsFirst) {
                assertTrue(selections.isEmpty())
                open(delayed)
            }
            assertEquals(listOf("org-b"), selections)
            assertEquals(Stage.LoadingWorkspace, model.stage)
            assertTrue(model.state.working)
            if (invitationsFirst) {
                // The selection resumes before the collector sees the replacement.
                step {
                    activation.complete(Unit)
                    entries.submit(latest)
                }
            } else {
                step { entries.submit(latest) }
                open(activation)
            }
            assertEquals(latest.id, model.notificationSwitchFailureId.value)
            assertNull(entries.pending.value)
            model.dismissNotificationSwitchFailure(latest.id)
            if (!invitationsFirst) open(delayed)
            assertEquals(Stage.ChooseWorkspace, model.stage)
            assertEquals(auth.available, model.state.memberships)
            assertNull(model.state.entryFailure)
            assertNull(model.notificationSwitchFailureId.value)
            assertEquals(1, reads)
            assertEquals(listOf("org-b"), selections)
            assertTrue(resources.isEmpty())
        }
    }

    @Test
    fun invitationRetriesKeepThePendingSwitchForTheLatestChat() {
        val auth = noWorkspaceAuth()
        auth.available = auth.available.filter { it.id == "org-b" }
        val first = notificationTap()
        val taps = NotificationTapInbox().apply { submit(first) }
        val entries = AppEntryInbox()
        val latest = AppEntryRequest(action = AppEntryAction.OpenChat("user-a", "org-b", "chat-2"))
        val invitations = gate()
        val activation = gate()
        var attempts = 0
        auth.pendingInvitationsAction = {
            invitations.await()
            if (++attempts <= 3) throw httpError(503)
            emptyList()
        }
        val selections = auth.recordSelections(activation)
        check(auth, notificationTaps = taps, appEntries = entries) { model, _ ->
            step { model.foregroundChanged(true) }
            assertEquals(listOf("org-b"), selections)
            open(invitations)
            expectAfter(6_000) { assertTrue(model.state.entryReadFailed) }
            assertEquals(first, taps.pending.value)
            step {
                taps.clear()
                entries.submit(latest)
            }
            expectAfter(6_000) { assertEquals(4, attempts) }
            assertEquals(listOf("org-b"), selections)
            open(activation)
            assertEquals("org-b", model.readyWorkspaceId)
            assertEquals(latest, entries.pending.value)
            assertNull(model.notificationSwitchFailureId.value)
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

    @Test
    fun aTapDuringMembershipRecoveryWaitsForTheRetryAndFailsOnlyOnce() {
        val auth = noWorkspaceAuth()
        auth.available = auth.available.filter { it.id == "org-b" }
        val taps = NotificationTapInbox()
        val tap = notificationTap()
        var reads = 0
        auth.membershipsAction = {
            if (++reads <= 3) throw httpError(503)
            auth.available
        }
        val selections = mutableListOf<String>()
        auth.selectAction = { _, id ->
            selections += id
            throw IOException("Selection failed")
        }
        check(auth, notificationTaps = taps) { model, _ ->
            step { model.foregroundChanged(true) }
            expectAfter(6_000) { assertTrue(model.state.entryReadFailed) }
            step { taps.submit(tap) }
            assertEquals(3, reads)
            assertTrue(selections.isEmpty())
            expectAfter(6_000) { assertEquals(Stage.ChooseWorkspace, model.stage) }
            assertEquals(4, reads)
            assertEquals(listOf("org-b"), selections)
            assertEquals(tap.id, model.notificationSwitchFailureId.value)
            assertNull(taps.pending.value)
        }
    }

    @Test
    fun missingInitialChatMembershipWaitsForAnExplicitChoiceOfTheOnlyWorkspace() {
        val auth = noWorkspaceAuth()
        auth.available = auth.available.filter { it.id == "org-a" }
        val tap = notificationTap()
        val taps = NotificationTapInbox().apply { submit(tap) }
        val invitations = auth.holdInvitations()
        val selections = auth.recordSelections()
        check(auth, notificationTaps = taps) { model, resources ->
            runCurrent()
            assertEquals(tap.id, model.notificationSwitchFailureId.value)
            assertNull(taps.pending.value)
            model.dismissNotificationSwitchFailure(tap.id)
            open(invitations)
            assertEquals(Stage.ChooseWorkspace, model.stage)
            assertEquals(auth.available, model.state.memberships)
            assertNull(model.notificationSwitchFailureId.value)
            assertTrue(resources.isEmpty())
            assertTrue(selections.isEmpty())
            step { model.chooseWorkspace("org-a") }
            assertEquals(listOf("org-a"), selections)
            assertEquals("org-a", model.readyWorkspaceId)
        }
    }

    @Test
    fun chatQueuedAfterAnEmptyMembershipReadPreventsAutomaticCreation() {
        val auth = noWorkspaceAuth()
        auth.available = emptyList()
        auth.canCreateWorkspaceValue = true
        val entries = AppEntryInbox()
        val request = AppEntryRequest(action = AppEntryAction.OpenChat("user-a", "org-b", "chat-b"))
        val invitations = auth.holdInvitations()
        var reads = 0
        auth.membershipsAction = {
            reads++
            auth.available
        }
        val create = auth.createWorkspaceAction
        var creations = 0
        auth.createWorkspaceAction = { session, name, deterministic ->
            creations++
            create(session, name, deterministic)
        }
        check(auth, appEntries = entries) { model, resources ->
            runCurrent()
            assertEquals(1, reads)
            step {
                invitations.complete(Unit)
                entries.submit(request)
            }
            assertEquals(request.id, model.notificationSwitchFailureId.value)
            assertNull(entries.pending.value)
            assertEquals(Stage.ChooseWorkspace, model.stage)
            assertTrue(model.state.canCreateWorkspace)
            assertTrue(model.state.memberships.isEmpty())
            assertTrue(resources.isEmpty())
            assertEquals(1, reads)
            assertEquals(0, creations)
            step { model.createWorkspace(model.state.generation) }
            assertEquals(1, creations)
            assertEquals(auth.available.single().id, model.readyWorkspaceId)
        }
    }

    @Test
    fun shareAfterMissingChatMembershipResumesEntryWhenInvitationsReturn() {
        val auth = noWorkspaceAuth()
        auth.available = auth.available.filter { it.id == "org-a" }
        val tap = notificationTap()
        val taps = NotificationTapInbox().apply { submit(tap) }
        val shares = IncomingShareInbox()
        val share = IncomingShare(text = "New share")
        val invitations = auth.holdInvitations()
        check(auth, notificationTaps = taps, incomingShares = shares) { model, _ ->
            runCurrent()
            assertEquals(tap.id, model.notificationSwitchFailureId.value)
            step {
                invitations.complete(Unit)
                shares.submit(share)
            }
            assertEquals("org-a", model.readyWorkspaceId)
            assertEquals(listOf(share), shares.pending.value)
            assertNull(model.notificationSwitchFailureId.value)
        }
    }

    @Test
    fun entryRetryCancelsTheRemovedTargetBeforeInvitationsReturn() =
        checkEntryTargetRemoval(restoreAccess = false)

    @Test
    fun restoringAccessOnALaterRetryDoesNotRepeatTheFailedChatSwitch() =
        checkEntryTargetRemoval(restoreAccess = true)

    private fun checkEntryTargetRemoval(restoreAccess: Boolean) {
        val auth = noWorkspaceAuth()
        val target = auth.available.filter { it.id == "org-b" }
        auth.available = target
        auth.canCreateWorkspaceValue = true
        val first = gate()
        val retry = gate()
        val activation = gate()
        val taps = NotificationTapInbox()
        val tap = notificationTap()
        var invitations = 0
        val selections = auth.recordSelections(activation)
        auth.pendingInvitationsAction = {
            if (++invitations == 1) {
                first.await()
                throw httpError(503)
            }
            if (invitations == 2) {
                retry.await()
                if (restoreAccess) throw httpError(503)
            }
            emptyList()
        }
        check(auth, notificationTaps = taps) { model, resources ->
            step { model.foregroundChanged(true) }
            step { taps.submit(tap) }
            assertEquals(listOf("org-b"), selections)
            auth.available = emptyList()
            open(first)
            expectAfter(3_000) { assertEquals(2, invitations) }
            assertEquals(Stage.LoadingWorkspace, model.stage)
            assertTrue(model.state.memberships.isEmpty())
            assertNull(taps.pending.value)
            assertEquals(tap.id, model.notificationSwitchFailureId.value)
            open(activation)
            assertNull(auth.state.value.session?.workspaceId)
            if (restoreAccess) {
                model.dismissNotificationSwitchFailure(tap.id)
                auth.available = target
            }
            open(retry)
            if (restoreAccess) expectAfter(3_000) { assertEquals(3, invitations) }
            assertEquals(Stage.ChooseWorkspace, model.stage)
            assertEquals(auth.available, model.state.memberships)
            assertTrue(model.state.canCreateWorkspace)
            assertEquals(listOf("org-b"), selections)
            assertTrue(resources.isEmpty())
        }
    }

    @Test
    fun incomingShareSupersedesTheTapWithoutBlockingNormalWorkspaceEntry() =
        checkSupersedingShare(invitationsFirst = false)

    @Test
    fun incomingShareResumesAutomaticSelectionAfterInvitationsReturn() =
        checkSupersedingShare(invitationsFirst = true)

    private fun checkSupersedingShare(invitationsFirst: Boolean) {
        val auth = noWorkspaceAuth()
        auth.available = auth.available.filter { it.id == "org-b" }
        val invitations = auth.holdInvitations()
        val taps = NotificationTapInbox()
        val shares = IncomingShareInbox()
        val share = IncomingShare(text = "New share")
        val select = auth.selectAction
        var cancelled = false
        auth.selectAction = { _, _ ->
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        check(auth, notificationTaps = taps, incomingShares = shares) { model, resources ->
            runCurrent()
            step { taps.submit(notificationTap()) }
            if (invitationsFirst) open(invitations)
            assertEquals(Stage.LoadingWorkspace, model.stage)
            auth.selectAction = select
            step {
                taps.clear()
                shares.submit(share)
            }
            assertTrue(cancelled)
            if (!invitationsFirst) open(invitations)
            assertEquals("org-b", model.readyWorkspaceId)
            assertEquals("org-b", resources.single().identity.workspaceId)
            assertEquals(listOf(share), shares.pending.value)
            assertNull(model.notificationSwitchFailureId.value)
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
    fun chatForTheWorkspaceBeingJoinedWaitsForThePickerSelection() {
        val auth = noWorkspaceAuth()
        val invitation = WorkspaceInvitation("invite-b", "org-b", "Workspace B", "org:member")
        auth.available = emptyList()
        auth.pendingInvitationsList = listOf(invitation)
        val joining = gate()
        val accept = auth.acceptInvitationAction
        auth.acceptInvitationAction = { session, id ->
            joining.await()
            accept(session, id)
        }
        val entries = AppEntryInbox()
        val request = AppEntryRequest(action = AppEntryAction.OpenChat("user-a", "org-b", "chat-b"))
        val selections = auth.recordSelections()
        check(auth, appEntries = entries) { model, _ ->
            runCurrent()
            step { model.acceptInvitation(invitation.id, model.state.generation) }
            step { entries.submit(request) }
            assertTrue(selections.isEmpty())
            assertEquals(request, entries.pending.value)
            open(joining)
            assertEquals(listOf("org-b"), selections)
            assertEquals("org-b", model.readyWorkspaceId)
            assertEquals(request, entries.pending.value)
            assertNull(model.notificationSwitchFailureId.value)
        }
    }

    @Test
    fun replacingAChatDuringAManualSwitchKeepsTheSelectionInProgress() {
        val auth = TestAuthentication()
        val taps = NotificationTapInbox()
        val entries = AppEntryInbox()
        val latest = AppEntryRequest(action = AppEntryAction.OpenChat("user-a", "org-b", "chat-2"))
        val activation = gate()
        val selections = auth.recordSelections(activation)
        check(auth, notificationTaps = taps, appEntries = entries) { model, _ ->
            runCurrent()
            step { model.chooseWorkspace("org-b") }
            assertEquals(listOf("org-b"), selections)
            step { taps.submit(notificationTap()) }
            step {
                taps.clear()
                entries.submit(latest)
            }
            assertEquals(WorkspaceSwitch("org-b"), model.state.workspaceSwitch)
            open(activation)
            assertEquals("org-b", model.readyWorkspaceId)
            assertEquals(latest, entries.pending.value)
            assertEquals(listOf("org-b"), selections)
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
                assertTrue(lease.retired)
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
                    throw httpError(403)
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
                        throw httpError(403)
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
                assertTrue(lease.retired)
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
    fun openChatQueuedBeforeTheOriginReturnsNotFoundStillSelectsItsTargetOnce() {
        val auth = memberAuth()
        val entries = AppEntryInbox()
        val request = AppEntryRequest(action = AppEntryAction.OpenChat("user-a", "org-b", "chat-b"))
        auth.refreshAction = { session ->
            if (session.workspaceId == "org-a") {
                // Both happen on Main before the inbox collector can start the switch.
                entries.submit(request)
                throw httpError(404)
            }
        }
        check(auth, appEntries = entries) { model, resources ->
            runCurrent()
            assertEquals("org-b", model.readyWorkspaceId)
            assertEquals(listOf("org-a", "org-b"), resources.map { it.identity.workspaceId })
            assertTrue(resources.first().closed)
            assertEquals(request, entries.pending.value)
            assertNull(model.notificationSwitchFailureId.value)
        }
    }

    @Test
    fun chooserRefreshRejectsAStaleNotificationLookupBeforeInvitationsReturn() {
        val auth = TestAuthentication()
        val beforeRemoval = auth.available
        auth.available = beforeRemoval.filter { it.id == "org-a" }
        val taps = NotificationTapInbox()
        val tap = notificationTap()
        val lookup = gate()
        val invitations = gate()
        val selections = mutableListOf<String>()
        auth.selectAction = { _, id -> selections += id }
        check(auth, notificationTaps = taps) { model, resources ->
            try {
                runCurrent()
                val active = model.readyWorkspace()
                val target = ComposerTarget()
                step { active.composer.open(target) }
                step { active.composer.edit(target, "For A") }
                var reads = 0
                auth.membershipsAction = {
                    if (++reads == 1) {
                        withContext(NonCancellable) { lookup.await() }
                        beforeRemoval
                    } else auth.available
                }
                auth.pendingInvitationsAction = {
                    invitations.await()
                    emptyList()
                }
                step { taps.submit(tap) }
                assertEquals(1, reads)
                step { model.refreshWorkspaceChooser(model.state.generation) }
                assertEquals(2, reads)
                assertNull(taps.pending.value)
                assertEquals(tap.id, model.notificationSwitchFailureId.value)
                model.dismissNotificationSwitchFailure(tap.id)
                open(lookup)
                open(invitations)
                assertTrue(selections.isEmpty())
                assertNull(model.notificationSwitchFailureId.value)
                assertSame(active, model.state.ready)
                assertFalse(resources.single().closed)
                assertEquals("For A", active.composer.uiState.value.entry(target).text)
            } finally {
                lookup.complete(Unit)
            }
        }
    }

    @Test
    fun losingOnlyTheDestinationCancelsActivationAndRechecksANewChatRequest() {
        val auth = TestAuthentication()
        val entries = AppEntryInbox()
        val chat = AppEntryAction.OpenChat("user-a", "org-b", "chat-b")
        val first = AppEntryRequest(action = chat)
        val second = AppEntryRequest(action = chat)
        val activation = gate()
        val invitations = gate()
        val select = auth.selectAction
        val selections = mutableListOf<String>()
        auth.selectAction = { session, id ->
            selections += id
            activation.await()
            select(session, id)
        }
        check(auth, appEntries = entries) { model, resources ->
            runCurrent()
            val active = model.readyWorkspace()
            step { entries.submit(first) }
            assertEquals(listOf("org-b"), selections)
            auth.available = auth.available.filter { it.id == "org-a" }
            auth.pendingInvitationsAction = {
                invitations.await()
                emptyList()
            }
            step { model.refreshWorkspaceChooser(model.state.generation) }
            assertEquals(auth.available, model.state.memberships)
            assertNull(entries.pending.value)
            assertEquals(first.id, model.notificationSwitchFailureId.value)
            open(activation)
            step { entries.submit(second) }
            assertNull(entries.pending.value)
            assertEquals(second.id, model.notificationSwitchFailureId.value)
            open(invitations)
            assertEquals(listOf("org-b"), selections)
            assertEquals("org-a", auth.state.value.session?.workspaceId)
            assertSame(active, model.state.ready)
            assertFalse(resources.single().closed)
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
    fun chooserRefreshSupersedesALateStartupMembershipRemovalInTheSameSession() {
        val startup = gate()
        val auth = memberAuth()
        val shares = IncomingShareInbox()
        val share = IncomingShare(text = "For the active workspace")
        var reads = 0
        auth.membershipsAction = {
            if (++reads == 1) {
                withContext(NonCancellable) { startup.await() }
                emptyList()
            } else auth.available
        }
        check(auth, incomingShares = shares) { model, resources ->
            try {
                runCurrent()
                val workspace = model.readyWorkspace()
                shares.submit(share)
                step { model.refreshWorkspaceChooser(model.state.generation) }
                assertEquals(auth.available, model.state.memberships)
                open(startup)
                assertSame(workspace, model.state.ready)
                assertEquals(listOf(share), shares.pending.value)
                assertEquals(auth.available, model.state.memberships)
                assertFalse(resources.single().closed)
                assertEquals(2, reads)
            } finally {
                startup.complete(Unit)
            }
        }
    }

    @Test
    fun returningToForegroundRefreshesTheRetainedListWhileMetadataRetries() {
        val preferences = gate()
        var preferenceReads = 0
        var listReads = 0
        val factory = WorkspaceSessionFactory { identity, tokens ->
            val chats =
                object : TestChatService() {
                    override suspend fun chatEvents(since: Long?) =
                        super.chatEvents(since).also { listReads++ }
                }
            Resource(identity, tokens, TestChatComposerService(), chats = chats).apply {
                loadPreferences = {
                    if (++preferenceReads == 1) throw httpError(400)
                    preferences.await()
                    testPreferences()
                }
            }
        }
        check(
            memberAuth(),
            prepareCache = { seedStartupChat(testConfirmedChat()) },
            workspaceFactory = factory,
        ) { model, _ ->
            runCurrent()
            assertEquals(Stage.Unavailable, model.stage)
            val opened = model.state.opening as OpeningWorkspace.Authorized
            assertEquals(ChatListSource.Cache, opened.chats.uiState.value.source)
            assertEquals(0, listReads)

            step { model.foregroundChanged(true) }
            assertEquals(2, preferenceReads)
            assertEquals(ChatListSource.Network, opened.chats.uiState.value.source)
            open(preferences)
            assertSame(opened.chats, model.readyWorkspace().chats)
            assertEquals(1, listReads)
        }
    }

    @Test
    fun metadataRetryKeepsThePendingCacheReadForTheSameList() {
        val chat = testConfirmedChat()
        var reads = 0
        check(
            memberAuth(),
            immediateMain = true,
            prepareCache = { seedStartupChat(chat) },
            configure = { resource ->
                resource.loadPreferences = {
                    if (++reads == 1) throw httpError(400)
                    testPreferences()
                }
            },
        ) { model, _ ->
            // Main can finish the retry before the disk dispatcher runs the scoped read.
            assertEquals(Stage.Unavailable, model.stage)
            val opened = model.state.opening as OpeningWorkspace.Authorized
            assertTrue(opened.chats.uiState.value.threads.isEmpty())
            model.retry()
            val ready = model.readyWorkspace()
            assertSame(opened.chats, ready.chats)
            runCurrent()
            val list = ready.chats.uiState.value
            assertEquals(ChatListSource.Cache, list.source)
            assertEquals(chat.id, list.threads.single().id)
            assertEquals(2, reads)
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
                assertTrue(lease.retired)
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

    private fun checkHeldRefreshTransition(
        auth: TestAuthentication,
        refreshed: () -> MembershipAccess?,
        block: SessionRun.() -> Unit,
    ) {
        auth.refreshedMembership = { refreshed() }
        val verification = gate()
        var refreshResponse = verification
        auth.refreshAction = { refreshResponse.await() }
        start(auth) {
            assertTrue(model.state.opening is OpeningWorkspace.Cached)
            val cachedOwner = resources.single()
            refreshResponse = gate()
            open(verification)
            assertTrue(cachedOwner.closed)
            block()
        }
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
    fun startupPreferencesRestoreOldCacheAndPersistOnlyConfirmedRegion() {
        val cached =
            CachedMemberPreferences(
                MemberTheme.DARK,
                MemberColorTheme.DAYDREAM,
                MemberLocale.EN_US,
                "Asia/Shanghai",
            )
        val confirmed =
            CachedMemberPreferences(
                MemberTheme.LIGHT,
                MemberColorTheme.BERRY_BLUSH,
                MemberLocale.EN_US,
                "UTC",
            )
        val previousSession = WorkspaceIdentity("https://api.okou.ai", "user-a", "old", "org-a")
        val otherWorkspace = cached.copy(timezone = "Europe/Berlin")
        var preferences = gate()
        val write = gate()
        var remote =
            testPreferences()
                .copy(
                    theme = confirmed.theme,
                    colorTheme = confirmed.colorTheme,
                    timezone = confirmed.timezone,
                )
        lateinit var disk: MemberPreferencesCache
        start(
            configure = { resource ->
                resource.loadPreferences = {
                    preferences.await()
                    remote
                }
                resource.update = { write.await() }
            },
            preparePreferences = { directory ->
                disk = this
                directory
                    .resolve("${previousSession.workspaceStorageKey()}.json")
                    .writeText(
                        """{"theme":"dark","colorTheme":"daydream","locale":"en-US","timezone":"Asia/Shanghai","cloudBrowser":false}""",
                    )
                save(previousSession.copy(workspaceId = "org-b"), otherWorkspace)
            },
        ) {
            assertEquals(Stage.LoadingWorkspace, model.stage)
            assertEquals(cached, model.state.cachedPreferences)
            assertNull(model.state.ready)
            val opened = model.state.opening as OpeningWorkspace.Authorized
            open(preferences)
            val ready = model.readyWorkspace()
            assertSame(opened.composer, ready.composer)
            assertEquals(confirmed.theme, ready.preferences.uiState.value.theme)
            assertEquals(confirmed.colorTheme, ready.preferences.uiState.value.colorTheme)
            assertEquals(confirmed, disk.load(ready.identity))
            remote = remote.copy(timezone = "Asia/Tokyo")
            step { ready.preferences.selectTimezone("Asia/Tokyo") }
            assertEquals("Asia/Tokyo", ready.preferences.uiState.value.timezone)
            assertEquals(confirmed, disk.load(ready.identity))
            open(write)
            assertEquals(confirmed.copy(timezone = "Asia/Tokyo"), disk.load(ready.identity))
            preferences = gate()
            step { model.chooseWorkspace("org-b") }
            assertEquals(Stage.LoadingWorkspace, model.stage)
            assertEquals(otherWorkspace, model.state.cachedPreferences)
            step { auth.state.value = secondUserAuth("org-a") }
            assertEquals(Stage.LoadingWorkspace, model.stage)
            assertNull(model.state.cachedPreferences)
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
                        testPreferences()
                    }
            },
        ) {
            assertTrue(model.state.opening is OpeningWorkspace.Authorized)
            step { auth.state.value = secondUserAuth() }
            assertTrue(resources.first().closed)
            assertEquals("user-b", model.readyWorkspace().identity.userId)
            open(old)
            assertEquals("org-b", model.readyWorkspaceId)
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
    fun selectedWorkspaceKeepsItsCachedLogoUntilTheMembershipListIsConfirmed() {
        val cachedA =
            WorkspaceMembership("org-a", "Workspace A", "org:member", "https://images.test/old.png")
        val cachedB =
            WorkspaceMembership("org-b", "Workspace B", "org:member", "https://images.test/b.png")
        val authenticationState =
            testAuthenticationState()
                .copy(membershipAccess = listOf(cachedA, cachedB).map { memberAccess(it.id) })
        val auth = TestAuthentication(authenticationState)
        auth.cachedMembership = { s ->
            listOf(cachedA, cachedB).firstOrNull { it.id == s.workspaceId }
        }
        val confirmed = listOf(cachedA.copy(uploadedImageUrl = null), cachedB)
        var memberships = CompletableDeferred<List<WorkspaceMembership>>()
        auth.membershipsAction = { memberships.await() }
        start(auth) {
            val first = model.readyWorkspace()
            assertEquals(cachedA.id, first.identity.workspaceId)
            assertEquals(listOf(cachedA), model.state.memberships)
            step { memberships.complete(confirmed) }
            assertSame(first, model.state.ready)
            assertEquals(confirmed, model.state.memberships)
            memberships = CompletableDeferred()
            step { model.chooseWorkspace(cachedB.id) }
            assertEquals(cachedB.id, model.readyWorkspaceId)
            assertEquals(listOf(cachedB), model.state.memberships)
            step { memberships.complete(confirmed) }
            assertEquals(confirmed, model.state.memberships)
        }
    }

    @Test
    fun refreshedSelectedPermissionsOpenWorkspaceWhileThePickerReadIsHeld() {
        val auth = memberAuth(listOf("old"))
        val memberships = CompletableDeferred<List<WorkspaceMembership>>()
        auth.membershipsAction = { memberships.await() }
        checkHeldRefreshTransition(auth, refreshed = { memberAccess() }) {
            assertEquals(Stage.Ready, model.stage)
            val expected = scopeHash(listOf("org:member", "org:member", "known"))
            assertEquals(expected, resources.last().identity.authorizationScope)
            assertEquals(listOf("org-a"), model.state.memberships.map { it.id })
            step { memberships.complete(auth.available) }
            assertEquals(auth.available, model.state.memberships)
        }
    }

    @Test
    fun removedSelectedMembershipReturnsToThePickerWhileFurtherRefreshIsHeld() {
        val auth = memberAuth()
        auth.available = auth.available.filter { it.id != "org-a" }
        checkHeldRefreshTransition(auth, refreshed = { null }) {
            assertEquals(Stage.ChooseWorkspace, model.stage)
            assertNull(model.state.opening)
            assertEquals(auth.available, model.state.memberships)
        }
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
                httpError(401) to Stage.Unavailable,
                ApiFailure.UpdateRequired(RequiredUpdate("0.3.0")) to Stage.UpdateRequired,
            )) start(configure = { it.update = { throw failure } }) {
            step { model.selectBlueHorizon() }
            val _ = model.assertRetired(stage)
            assertTrue(resources.single().closed)
        }
    }

    @Test
    fun temporaryPreparationFailuresRetryWithTheSameOwnerWhileTheAppIsActive() {
        var organizations = 0
        var preferences = 0
        check(
            memberAuth(),
            configure = { resource ->
                resource.verifyOrganization = {
                    if (++organizations == 1) throw httpError(503, retryAfter = 1)
                    testOrganization(resource.identity.workspaceId)
                }
                resource.loadPreferences = {
                    if (++preferences == 1) throw httpError(503) else testPreferences()
                }
            },
        ) { model, resources ->
            step { model.foregroundChanged(true) }
            val opened = model.state.opening as OpeningWorkspace.Authorized
            val lease = checkNotNull(model.workspaceCache)
            assertEquals(Stage.Unavailable, model.stage)
            assertTrue(model.state.working)
            assertEquals(1, organizations)
            assertEquals(0, preferences)
            expectAfter(999) { assertEquals(1, organizations) }
            expectAfter(1) { assertEquals(2, organizations) }
            assertEquals(1, preferences)
            step { model.foregroundChanged(false) }
            expectAfter(10_000) { assertEquals(1, preferences) }
            step { model.foregroundChanged(true) }
            assertSame(opened.chats, model.readyWorkspace().chats)
            assertSame(opened.history, model.readyWorkspace().history)
            assertSame(opened.composer, model.readyWorkspace().composer)
            assertSame(opened.entries, model.readyWorkspace().entries)
            assertSame(lease, model.workspaceCache)
            assertEachCount(2, organizations, preferences)
            assertFalse(resources.single().closed)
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
