@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.*
import ai.okou.android.api.generated.CreateThreadRequestReasoningEffort as ReasoningEffort
import ai.okou.android.api.httpError
import ai.okou.android.chat.RecoveryResetOutcome as ResetOutcome
import androidx.compose.foundation.layout.*
import androidx.compose.ui.*
import androidx.compose.ui.test.*
import androidx.lifecycle.*
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

internal fun ActivityFileFixture.openComposerField(
    model: ChatComposerModel,
    target: ComposerTarget,
) {
    compose.runOnUiThread { model.open(target) }
    compose.setOkouContent {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            ChatComposerField(model, target)
        }
    }
}

internal class ComposerBoundaryIsolationTest : ChatComposerModelTestFixture() {
    private val homeTarget = ComposerTarget()

    private class FakeRecoveryAccess(
        var selection: RecoverySelection?,
        var displayed: DisplayedRecoveryAccount? = DisplayedRecoveryAccount("acct-1", "acct-1"),
        var snapshot: ComposerRecoverySnapshot,
        var onReset: suspend (String, String) -> ResetOutcome = { _, _ ->
            ResetOutcome.RESET
        },
    ) : ComposerRecoveryAccess {
        private val generation = 1L
        val resetCalls = mutableListOf<Pair<String, String>>()

        override fun current(threadId: String, failureId: String): ComposerRecoveryContext? =
            selection
                ?.takeIf { it.threadId == threadId && it.failureId == failureId }
                ?.let { ComposerRecoveryContext(it, generation, displayed) }

        override suspend fun validate(
            selection: RecoverySelection,
            generation: Long,
        ): ComposerRecoverySnapshot {
            if (this.selection != selection || this.generation != generation) {
                throw RecoveryUnavailable()
            }
            return snapshot
        }

        override suspend fun requireWritable(selection: RecoverySelection, generation: Long) {
            if (this.selection != selection || this.generation != generation) {
                throw RecoveryUnavailable()
            }
        }

        override suspend fun resetAccount(accountId: String, idempotencyKey: String): ResetOutcome {
            resetCalls += accountId to idempotencyKey
            return onReset(accountId, idempotencyKey)
        }

        override suspend fun hasNewerMessage(selection: RecoverySelection) = false
    }

    private fun confirmedTranscript(
        eventId: String,
        pending: Boolean = false,
        checkpoint: Boolean = false,
    ) =
        ComposerHistoryEvidence(
            threadId = CHAT_PERSONAL,
            persistedIds = setOf(eventId),
            pendingInputIds = if (pending) setOf(eventId) else emptySet(),
            hasConfirmedTranscript = true,
            hasConfirmedCheckpoint = checkpoint,
        )

    private fun withIsolatedComposer(
        authorized: () -> Boolean = { true },
        recovery: ComposerRecoveryAccess? = null,
        history: MutableStateFlow<ComposerHistoryEvidence>? = null,
        sendActions: ComposerSendActions? = null,
        onWorkflowsAccepted: (Set<String>) -> Unit = {},
        skillWorkspaces: ComposerSkillWorkspaces? = null,
        accepted: (String) -> Unit = {},
        block:
            suspend TestScope.(
                Service,
                ComposerJournalStore,
                ChatComposerModel,
                ViewModelStore,
            ) -> Unit,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scopeJobs = mutableListOf<Job>()
        withTestMain(dispatcher) {
            val service = Service()
            val store =
                ComposerJournalStore(
                    ApplicationProvider.getApplicationContext(),
                    temporary.newFolder(),
                    dispatcher,
                )
            val owner = ViewModelStore()
            val composerHistory = history?.let { flow ->
                ComposerHistory(current = { flow.value }, updates = flow)
            }
            val model = owner.testModel {
                ChatComposerModel(
                    service = service,
                    store = store,
                    identity = identity,
                    authorized = authorized,
                    onFailure = {},
                    accepted = accepted,
                    recovery = recovery,
                    history = composerHistory,
                    sendActions = sendActions,
                    onWorkflowsAccepted = onWorkflowsAccepted,
                    skillWorkspaces = skillWorkspaces,
                )
            }
            model.viewModelScope.coroutineContext[Job]?.let(scopeJobs::add)
            try {
                block(service, store, model, owner)
            } finally {
                try {
                    owner.clear()
                } finally {
                    try {
                        service.gates.forEach { it.complete(Unit) }
                    } finally {
                        drainScopeJobs(scopeJobs)
                        withContext(NonCancellable) { store.close() }
                    }
                }
            }
        }
    }

    @Test
    fun firstSendUsesNarrowModelPolicyAndNotifiesAcceptedWorkflows() {
        val retained = mutableListOf<ProvisionalChat>()
        val acceptedThreads = mutableListOf<String>()
        val recordedUses = mutableListOf<Set<String>>()
        val sendActions =
            ComposerSendActions(
                showOutgoingActivity = { _, _ -> },
                acknowledgeOutgoingActivity = {},
                refreshAfterSendFailure = { _, _ -> },
                invalidateProjectMetadata = {},
                retainChat = { retained += it },
                restoreChats = {},
                missingAcceptedChats = emptyFlow(),
            )
        val policy = DraftModelPolicy { selection ->
            ResolvedDraftModel(
                model = selection.model?.removePrefix("alias:"),
                reasoningEffort = ReasoningEffort.HIGH,
                fast = selection.fast,
            )
        }
        withIsolatedComposer(
            sendActions = sendActions,
            onWorkflowsAccepted = { recordedUses += it },
            accepted = { acceptedThreads += it },
        ) { service, _, model, _ ->
            model.open(homeTarget)
            advanceUntilIdle()
            model.edit(homeTarget, "Please run /release-check now")
            model.editDraftModel(homeTarget, DraftModelSelection("alias:gpt-5", fast = true))

            settleAfter { model.send(homeTarget, policy) }

            val request = service.firstInputs.single()
            assertEquals(CanonicalOptional.Present("gpt-5"), request.model)
            val actual = request.runOptions?.reasoningEffort
            assertEquals(SendRequestVariant1RunOptionsReasoningEffort.HIGH, actual)
            val actualCodexServiceTier = request.runOptions?.codexServiceTier
            assertEquals(SendRequestVariant1RunOptionsCodexServiceTier.FAST, actualCodexServiceTier)
            assertEquals(listOf(ProvisionalChat(request.clientThreadId, null)), retained)
            assertEquals(listOf(request.clientThreadId), acceptedThreads)
            assertEquals(listOf(setOf("release-check")), recordedUses)

            val createdRequest =
                ResolvedDraftModel("gpt-5", ReasoningEffort.HIGH, fast = true)
                    .applyTo(CreateThreadRequest())
            val expected = CanonicalOptional.Present(CreateThreadRequestServiceTier.PRIORITY)
            assertEquals(expected, createdRequest.serviceTier)
        }
    }

    @Test
    fun confirmedHistoryEvidenceReplacesPendingInputAndClearsSettledReceipt() {
        val history = MutableStateFlow(ComposerHistoryEvidence(threadId = CHAT_PERSONAL))
        withIsolatedComposer(history = history) { service, _, model, _ ->
            model.open(existing)
            advanceUntilIdle()

            val gate = service.gate()
            service.write = { request ->
                gate.await()
                AcceptedInput(checkNotNull(request.threadId))
            }

            model.edit(existing, "Confirm through narrow history")
            runStep { model.send(existing) }
            val eventId = checkNotNull(model.uiState.value.entry(existing).pending?.eventId)

            // Confirmed in history, but still pending claim by a run -> settles send while keeping
            // preview receipt until claimed.
            runStep { history.value = confirmedTranscript(eventId, pending = true) }
            assertNull(model.uiState.value.entry(existing).pending)
            assertEquals(eventId, model.uiState.value.entry(existing).receipt?.eventId)
            assertTrue(eventId in model.uiState.value.receiptMessages)

            // Once the run claims the confirmed input, the local receipt preview clears.
            runStep { history.value = confirmedTranscript(eventId) }
            assertFalse(eventId in model.uiState.value.receiptMessages)

            // Active thread ID from ComposerHistory triggers remote draft refresh on draftChanged.
            var reads = 0
            service.draftRead = { target ->
                if (target == ServerDraftTarget(CHAT_PERSONAL)) reads++
                plainDraftDocument("Synced draft")
            }
            settleAfter { model.draftChanged(CHAT_PERSONAL) }
            assertEquals(1, reads)
            assertEquals("Synced draft", model.uiState.value.entry(existing).text)
        }
    }

    @Test
    fun confirmedCheckpointEvidenceClearsSubmittedRecoveryOnlyWhenConfirmed() {
        val selection = RecoverySelection(CHAT_PERSONAL, "fail-1", "gpt-5", priority = false)
        val snapshot =
            ComposerRecoverySnapshot(
                selection = selection,
                canSend = true,
                accountId = null,
                resetAccountId = null,
            )
        val recovery = FakeRecoveryAccess(selection, displayed = null, snapshot = snapshot)
        val history = MutableStateFlow(ComposerHistoryEvidence(threadId = CHAT_PERSONAL))
        withIsolatedComposer(recovery = recovery, history = history) { _, _, model, _ ->
            model.open(existing)
            advanceUntilIdle()
            settleAfter { model.recover(existing, "fail-1", reset = false) }

            val submitted = checkNotNull(model.uiState.value.entry(existing).recovery)
            assertTrue(submitted.submitted)
            val eventId = checkNotNull(submitted.send?.clientEventId)

            // Transcript evidence without checkpoint confirmation must keep recovery intact.
            runStep { history.value = confirmedTranscript(eventId, checkpoint = false) }
            assertNotNull(model.uiState.value.entry(existing).recovery)

            // Confirmed checkpoint containing the recovery event clears recovery.
            runStep { history.value = confirmedTranscript(eventId, checkpoint = true) }
            assertNull(model.uiState.value.entry(existing).recovery)
        }
    }

    @Test
    fun interruptedRecoveryPreservesOrdinaryDraftAndUncertainResetIdempotencyKey() {
        val selection = RecoverySelection(CHAT_PERSONAL, "fail-reset", "gpt-5", priority = true)
        val snapshot =
            ComposerRecoverySnapshot(
                selection = selection,
                canSend = true,
                accountId = "acct-1",
                resetAccountId = "acct-1",
                resetTimes = listOf("2026-12-25T00:00:00Z"),
                canResetAccount = true,
                supportsPriorityTier = true,
            )
        var failReset = true
        val recovery =
            FakeRecoveryAccess(
                selection = selection,
                snapshot = snapshot,
                onReset = { _, _ ->
                    if (failReset) throw ApiFailure.Network(IOException("reset timeout"))
                    ResetOutcome.RESET
                },
            )
        withIsolatedComposer(recovery = recovery) { service, store, model, _ ->
            model.open(existing)
            advanceUntilIdle()
            model.edit(existing, "Keep my ordinary unsent draft")
            advanceUntilIdle()

            settleAfter { model.recover(existing, "fail-reset", reset = true) }

            assertEquals("Keep my ordinary unsent draft", model.uiState.value.entry(existing).text)
            val uncertain = checkNotNull(model.uiState.value.entry(existing).recovery)
            val resetIntent = checkNotNull(uncertain.reset)
            assertNull(uncertain.outcome)
            assertEquals("acct-1", resetIntent.accountId)
            assertEquals(1, recovery.resetCalls.size)
            val actualReset = store.load(identity).journal.entries[existing.key]?.recovery?.reset
            assertEquals(resetIntent, actualReset)
            assertTrue(service.requests.isEmpty())

            // Re-checking the uncertain reset reuses the exact same idempotency key and still keeps
            // the ordinary draft untouched.
            failReset = false
            settleAfter {
                model.checkRecoveryReset(existing, "fail-reset", resetIntent.idempotencyKey)
            }

            assertEquals(2, recovery.resetCalls.size)
            assertEquals(resetIntent.idempotencyKey, recovery.resetCalls[1].second)
            assertEquals(ResetOutcome.RESET, model.uiState.value.entry(existing).recovery?.outcome)
            assertEquals("continue", service.requests.single().prompt)
            assertEquals("Keep my ordinary unsent draft", model.uiState.value.entry(existing).text)
        }
    }

    @Test
    fun recoveryResetOutcomeSerializesIdenticallyToSettingsWireValues() {
        val pairs =
            listOf(
                ResetOutcome.RESET to "\"reset\"",
                ResetOutcome.NOTHINGTORESET to "\"nothingToReset\"",
                ResetOutcome.NOCREDIT to "\"noCredit\"",
                ResetOutcome.ALREADYREDEEMED to "\"alreadyRedeemed\"",
            )
        for ((outcome, wire) in pairs) {
            assertEquals(wire, Json.encodeToString(ResetOutcome.serializer(), outcome))
            assertEquals(outcome, Json.decodeFromString<ResetOutcome>(wire))
        }
        val persistedJson =
            """{"format":5,"entries":{"thread:$CHAT_PERSONAL":{"recovery":{"selection":{"threadId":"$CHAT_PERSONAL","failureId":"f1","model":"gpt-5","priority":false},"reset":{"accountId":"acct-1","idempotencyKey":"key-1","windows":[]},"outcome":"alreadyRedeemed","submitted":false}}}}"""
        val journal = Json.decodeFromString<ComposerJournal>(persistedJson)
        val actualOutcome = journal.entries.getValue("thread:$CHAT_PERSONAL").recovery?.outcome
        assertEquals(ResetOutcome.ALREADYREDEEMED, actualOutcome)
    }

    @Test
    fun unavailableIntegrationsLeaveDraftsForkAndSendingWorking(): Unit =
        withIsolatedComposer { service, _, model, _ ->
            model.open(existing)
            advanceUntilIdle()
            model.edit(existing, "Send without optional integrations")
            settleAfter { model.send(existing) }

            assertEquals("Send without optional integrations", service.requests.single().prompt)
            val actualDisposition = model.uiState.value.entry(existing).receipt?.disposition
            assertEquals(TextDisposition.Accepted, actualDisposition)
            assertNull(model.skillCatalog)
            assertNull(model.currentSkillWorkspace(existing))
        }

    @Test
    fun workspaceRetirementHaltsHistoryReconciliationRecoveryAndWorkflowRecording() {
        val authorized = AtomicBoolean(true)
        val recordedUses = mutableListOf<Set<String>>()
        val skillProject = SkillProject(CHAT_PROJECT, "conn-1", "/repo")
        val skillWorkspaces =
            object : ComposerSkillWorkspaces {
                override fun observe(destination: MentionDestination): Flow<SkillProject?> =
                    MutableStateFlow(skillProject)

                override fun current(destination: MentionDestination): SkillProject? = skillProject
            }
        val history = MutableStateFlow(ComposerHistoryEvidence(threadId = CHAT_PERSONAL))
        val recoveryTarget = ComposerTarget(threadId = CHAT_IN_PROJECT)
        val selection = RecoverySelection(CHAT_IN_PROJECT, "fail-retire", "gpt-5", priority = false)
        val validateEntered = CompletableDeferred<Unit>()
        val validateGate = CompletableDeferred<Unit>()
        val recovery =
            object : ComposerRecoveryAccess {
                val resetStarted = AtomicBoolean(false)

                override fun current(threadId: String, failureId: String) =
                    selection
                        .takeIf { it.threadId == threadId && it.failureId == failureId }
                        ?.let {
                            ComposerRecoveryContext(it, 1L, DisplayedRecoveryAccount("a1", "a1"))
                        }

                override suspend fun validate(
                    selection: RecoverySelection,
                    generation: Long,
                ): ComposerRecoverySnapshot {
                    validateEntered.complete(Unit)
                    validateGate.await()
                    return ComposerRecoverySnapshot(
                        selection = selection,
                        canSend = true,
                        accountId = "a1",
                        resetAccountId = "a1",
                        canResetAccount = true,
                    )
                }

                override suspend fun requireWritable(
                    selection: RecoverySelection,
                    generation: Long,
                ) = Unit

                override suspend fun resetAccount(
                    accountId: String,
                    idempotencyKey: String,
                ): ResetOutcome {
                    resetStarted.set(true)
                    return ResetOutcome.RESET
                }

                override suspend fun hasNewerMessage(selection: RecoverySelection) = false
            }

        withIsolatedComposer(
            authorized = authorized::get,
            recovery = recovery,
            history = history,
            onWorkflowsAccepted = { recordedUses += it },
            skillWorkspaces = skillWorkspaces,
        ) { service, _, model, owner ->
            model.open(existing)
            model.open(recoveryTarget)
            advanceUntilIdle()
            assertEquals(skillProject, model.currentSkillWorkspace(existing))

            val sendGate = service.gate()
            service.write = { request ->
                sendGate.await()
                AcceptedInput(checkNotNull(request.threadId))
            }
            model.edit(existing, "Run /release-check before retirement")
            runStep { model.send(existing) }
            val pendingId = checkNotNull(model.uiState.value.entry(existing).pending?.eventId)

            model.recover(recoveryTarget, "fail-retire", reset = true)
            validateEntered.await()

            // Retire workspace before history confirmation, recovery validation, or send finishes.
            authorized.set(false)
            assertNull(model.currentSkillWorkspace(existing))
            runStep { history.value = confirmedTranscript(pendingId, checkpoint = true) }
            assertNotNull(model.uiState.value.entry(existing).pending)

            sendGate.complete(Unit)
            validateGate.complete(Unit)
            advanceUntilIdle()
            assertTrue(recordedUses.isEmpty())
            assertFalse(recovery.resetStarted.get())
            assertEquals(1, service.requests.size)

            // Detaching the owner also retires the connection cleanly.
            owner.clear()
            advanceUntilIdle()
        }
    }

    @Test
    fun replyForkOriginStartsForkWithoutHistoryMessageAndRejectsBlankRunId(): Unit =
        withIsolatedComposer { service, _, model, _ ->
            model.open(existing)
            advanceUntilIdle()

            assertFalse(model.startFork(ReplyForkOrigin(CHAT_PERSONAL, CHAT_PROJECT, "", "evt-1")))
            assertTrue(
                model.startFork(ReplyForkOrigin(CHAT_PERSONAL, CHAT_PROJECT, "run-1", "evt-1")),
            )
            val fork = checkNotNull(model.replyFork)
            assertEquals(CHAT_PROJECT, fork.projectId)
            assertEquals("run-1", fork.fork?.runId)
            assertEquals("evt-1", fork.fork?.eventId)
            // Single active fork guard holds while open.
            assertFalse(
                model.startFork(ReplyForkOrigin(CHAT_PERSONAL, CHAT_PROJECT, "run-1", "evt-2")),
            )

            model.edit(fork, "Forked follow-up")
            settleAfter { model.send(fork) }
            val request = service.firstInputs.single()
            assertEquals("run-1", request.sourceRunId)
            assertEquals("evt-1", request.sourceEventId)
            assertEquals("Forked follow-up", request.prompt)
        }

    @Test
    fun acceptedSendCountsOnlyTypedWorkflowsAndAvoidsDuplicateUsageOnRetryOrAcknowledge() {
        val recordedUses = mutableListOf<Set<String>>()
        val skill =
            ComposerMentionTarget.WorkspaceSkill(
                CHAT_PROJECT,
                "release-check",
                "release-check/SKILL.md",
                "workspace",
            )
        val artifact = ComposerMentionTarget.Artifact(CHAT_PERSONAL, "/release-check")
        withIsolatedComposer(onWorkflowsAccepted = { recordedUses += it }) {
            service,
            store,
            model,
            owner ->
            model.open(existing)
            advanceUntilIdle()

            val mixedText = "/release-check /release-check /review-changes"
            model.edit(
                existing,
                ComposerInlineContent(
                    mixedText,
                    listOf(
                        ComposerInlineMention(0, 14, skill),
                        ComposerInlineMention(15, 29, artifact),
                    ),
                ),
            )
            settleAfter { model.send(existing) }
            assertEquals(listOf(setOf("review-changes")), recordedUses)

            // Acknowledging the accepted thread must not emit a duplicate workflow usage record.
            settleAfter { model.acknowledge(CHAT_PERSONAL) }
            assertEquals(listOf(setOf("review-changes")), recordedUses)

            // Sending only a bound skill reference must not count as a workflow command.
            model.edit(
                existing,
                ComposerInlineContent(
                    "/release-check",
                    listOf(ComposerInlineMention(0, 14, skill)),
                ),
            )
            settleAfter { model.send(existing) }
            assertEquals(listOf(setOf("review-changes")), recordedUses)

            // A rejected send must not report workflow usage; retrying reports it once on success.
            service.failFirstWrite({ httpError(422) })
            model.edit(existing, "Run /release-check")
            settleAfter { model.send(existing) }
            val rejected = checkNotNull(model.uiState.value.entry(existing).receipt)
            assertEquals(TextDisposition.Rejected, rejected.disposition)
            assertEquals(listOf(setOf("review-changes")), recordedUses)

            settleAfter { model.retryRejectedSend(CHAT_PERSONAL, rejected.eventId) }
            val actual = model.uiState.value.entry(existing).receipt?.disposition
            assertEquals(TextDisposition.Accepted, actual)
            assertEquals(listOf(setOf("review-changes"), setOf("release-check")), recordedUses)

            // Restoring the persisted journal in a replacement model must not replay usage writes.
            owner.clear()
            advanceUntilIdle()
            val replacementOwner = ViewModelStore()
            val replacement = replacementOwner.testModel {
                ChatComposerModel(
                    service = service,
                    store = store,
                    identity = identity,
                    authorized = { true },
                    onFailure = {},
                    accepted = {},
                    onWorkflowsAccepted = { recordedUses += it },
                )
            }
            val replacementJob = replacement.viewModelScope.coroutineContext[Job]
            try {
                replacement.open(existing)
                advanceUntilIdle()
                val expectedList = listOf(setOf("review-changes"), setOf("release-check"))
                assertEquals(expectedList, recordedUses)
            } finally {
                replacementOwner.clear()
                replacementJob?.let { drainScopeJobs(listOf(it)) }
            }
        }
    }
}

@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class ComposerMentionBoundaryUiTest : ActivityFileFixture() {
    private val secondProjectId = "b8287c86-6de0-4d30-a3bd-8fb19e5c8f31"
    private val secondArtifactId = "2d661a99-7cf8-4b75-97b2-538bc85b4c14"

    @Test
    fun changedMentionDestinationUpdatesProjectArtifactsAndRejectsStaleSelection() {
        val projectA = ComposerMentionTarget.Project(CHAT_PROJECT, "Spec research")
        val projectB = ComposerMentionTarget.Project(secondProjectId, "Design")
        val artifactA = ComposerArtifactMention(MentionArtifactId, "Alpha spec")
        val artifactB = ComposerArtifactMention(secondArtifactId, "Beta spec")
        val catalogs =
            MutableStateFlow(
                mapOf<String?, MentionProject?>(
                    CHAT_PROJECT to
                        MentionProject(CHAT_PROJECT, CHAT_IN_PROJECT, setOf(CHAT_IN_PROJECT)),
                    secondProjectId to
                        MentionProject(secondProjectId, CHAT_PERSONAL, setOf(CHAT_PERSONAL)),
                ),
            )
        var catalogCalls = 0
        val directory =
            object : ComposerMentionDirectory {
                private fun build(
                    map: Map<String?, MentionProject?>,
                    destination: MentionDestination,
                ): ComposerMentionCatalog {
                    return ComposerMentionCatalog(
                        projects = listOf(projectA, projectB),
                        chats = emptyList(),
                        project =
                            if (destination.unavailable) null
                            else map[destination.destination.projectId],
                    )
                }

                override fun observe(
                    destination: MentionDestination,
                ): ComposerMentionCatalogObservation {
                    catalogCalls++
                    val initial = build(catalogs.value, destination)
                    return ComposerMentionCatalogObservation(
                        initial = initial,
                        updates = catalogs.drop(1).map { build(it, destination) },
                        currentProject = { build(catalogs.value, destination).project },
                    )
                }

                override fun containsProject(target: ComposerMentionTarget.Project) =
                    target == projectA || target == projectB

                override fun containsChat(target: ComposerMentionTarget.Chat) = false
            }
        val mentions =
            ComposerMentions(
                directory = directory,
                loadComputers = null,
                loadArtifacts = { threadId, _ ->
                    if (threadId == CHAT_IN_PROJECT) {
                        ComposerArtifactMentionPage(
                            CHAT_PROJECT,
                            listOf(artifactA),
                            hasMore = false,
                        )
                    } else {
                        ComposerArtifactMentionPage(
                            secondProjectId,
                            listOf(artifactB),
                            hasMore = false,
                        )
                    }
                },
                invalidations = emptyFlow(),
                authorized = { true },
                sessionFailure = { throw it },
            )
        val target = ComposerTarget(projectId = CHAT_PROJECT)
        withDraftComposer(compose.activity, temporary.root, mentionSource = mentions) { model ->
            openComposerField(model, target)
            waitMainIdle { model.uiState.value.journal != null }
            val input = tag("message_input")
            input.performClick().performTextInput("Check @s")
            waitDesc("Alpha spec, Artifact")
            input.performTextInput("pec")
            compose.waitForIdle()
            assertEquals(1, catalogCalls)
            desc("Beta spec, Artifact").assertDoesNotExist()

            // Switch the send destination to a different project; artifact candidates follow.
            onIdle {
                model.selectDestination(target, DraftSendDestination(projectId = secondProjectId))
            }
            waitDesc("Beta spec, Artifact")
            assertEquals(2, catalogCalls)
            desc("Alpha spec, Artifact").assertDoesNotExist()

            // Clearing the project destination drops project artifacts while keeping local matches.
            compose.runOnIdle { model.selectDestination(target, DraftSendDestination()) }
            waitDesc("Spec research, Project")
            assertEquals(3, catalogCalls)
            desc("Beta spec, Artifact").assertDoesNotExist()
            input.assertIsFocused().assertTextContains("Check @spec")
        }
    }

    @Test
    fun unavailableMentionIntegrationsAndRetirementPreserveLocalDrafting() {
        val authorized = AtomicBoolean(true)
        var artifactReads = 0
        val directory =
            object : ComposerMentionDirectory {
                private val project = ComposerMentionTarget.Project(CHAT_PROJECT, "Research")
                private val chat = ComposerMentionTarget.Chat(CHAT_PERSONAL, "Personal chat")
                private val activeProject =
                    MentionProject(CHAT_PROJECT, CHAT_IN_PROJECT, setOf(CHAT_IN_PROJECT))
                private val snapshot =
                    ComposerMentionCatalog(
                        projects = listOf(project),
                        chats = listOf(chat),
                        project = activeProject,
                    )

                override fun observe(destination: MentionDestination) =
                    ComposerMentionCatalogObservation(
                        initial = snapshot,
                        updates = emptyFlow(),
                        currentProject = { activeProject },
                    )

                override fun containsProject(target: ComposerMentionTarget.Project) =
                    target == project

                override fun containsChat(target: ComposerMentionTarget.Chat) = target == chat
            }
        val invalidations = MutableSharedFlow<ComposerMentionInvalidation>(extraBufferCapacity = 2)
        val mentions =
            ComposerMentions(
                directory = directory,
                loadComputers = null,
                loadArtifacts = { _, _ ->
                    artifactReads++
                    throw httpError(403)
                },
                invalidations = invalidations,
                authorized = authorized::get,
                sessionFailure = {},
            )
        val target = ComposerTarget(projectId = CHAT_PROJECT)
        withDraftComposer(compose.activity, temporary.root, mentionSource = mentions) { model ->
            openComposerField(model, target)
            waitMainIdle { model.uiState.value.journal != null }
            val input = tag("message_input")
            input.performClick().performTextInput("@Res")
            waitDesc("Research, Project")
            waitExists(hasText("Some references are unavailable"))

            // Local project mention still inserts even while remote integrations fail.
            desc("Research, Project").performClick()
            val expected = ComposerMentionTarget.Project(CHAT_PROJECT, "Research")
            assertEquals(expected, model.uiState.value.mentions(target).single().target)

            // Reopen the mention popup, then retire workspace and verify invalidations stop reads.
            input.performTextInput("@Res")
            waitDesc("Research, Project")
            waitExists(hasText("Some references are unavailable"))
            val readsBeforeRetirement = artifactReads
            authorized.set(false)
            updateAndSettle {
                val sent =
                    invalidations.tryEmit(ComposerMentionInvalidation(refreshAllArtifacts = true))
                assertTrue(sent)
            }
            assertEquals(readsBeforeRetirement, artifactReads)
        }
    }

    @Test
    fun inlineMentionPickerReusesInitialSnapshotDeliversPreCollectionChangesAndRevalidatesRevocation() {
        val betaId = "a1b2c3d4-0000-4000-8000-000000000002"
        val gammaId = "a1b2c3d4-0000-4000-8000-000000000003"
        val project = ConfirmedProject(CHAT_PROJECT, "Research", CHAT_DATE, CHAT_DATE)
        val alphaChat = testConfirmedChat(CHAT_PERSONAL, title = "Alpha chat")
        val betaChat = testConfirmedChat(betaId, title = "Beta chat")
        val gammaChat = testConfirmedChat(gammaId, title = "Gamma chat")
        val listState =
            MutableStateFlow(
                ChatListUiState(
                    projectList = ProjectListUiState(rows = listOf(project)),
                    confirmedThreads = listOf(alphaChat, betaChat),
                ),
            )
        val rawDirectory = listState.composerMentionDirectory()
        val pauseUpdates = MutableStateFlow<CompletableDeferred<Unit>?>(null)
        var injectedBeforeCollection = false
        val directory =
            object : ComposerMentionDirectory by rawDirectory {
                override fun observe(
                    destination: MentionDestination,
                ): ComposerMentionCatalogObservation {
                    val base = rawDirectory.observe(destination)
                    if (!injectedBeforeCollection) {
                        injectedBeforeCollection = true
                        // Mutate after initial read and before collection starts.
                        listState.value =
                            listState.value.withUpdates(
                                confirmedThreads = listOf(alphaChat, betaChat, gammaChat),
                            )
                    }
                    return ComposerMentionCatalogObservation(
                        initial = base.initial,
                        updates = base.updates.onEach { pauseUpdates.value?.await() },
                        currentProject = base.currentProject,
                    )
                }
            }
        val mentions =
            ComposerMentions(
                directory = directory,
                loadComputers = null,
                loadArtifacts = null,
                invalidations = emptyFlow(),
                authorized = { true },
                sessionFailure = { throw it },
            )
        val target = ComposerTarget()
        val gate = CompletableDeferred<Unit>()
        try {
            withDraftComposer(compose.activity, temporary.root, mentionSource = mentions) { model ->
                compose.runOnUiThread { model.open(target) }
                compose.setOkouContent {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                        ChatComposerField(model, target)
                    }
                }
                waitMainIdle { model.uiState.value.journal != null }
                assertEquals(0, listState.subscriptionCount.value)

                val input = tag("message_input")
                input.performClick().performTextInput("@")
                waitDesc("Alpha chat, chat")
                // Change published between initial read and flow collection reaches the picker.
                waitDesc("Gamma chat, chat")
                assertEquals(1, listState.subscriptionCount.value)

                // Pause UI update delivery, then hide Alpha chat before tapping it.
                pauseUpdates.value = gate
                listState.value =
                    listState.value.withUpdates(
                        confirmedThreads =
                            listOf(alphaChat.copy(hidden = true), betaChat, gammaChat),
                    )
                desc("Alpha chat, chat").performClick()
                compose.waitForIdle()
                assertTrue(model.uiState.value.mentions(target).isEmpty())

                gate.complete(Unit)
                pauseUpdates.value = null
                waitMainIdle {
                    compose
                        .onAllNodesWithContentDescription("Alpha chat, chat")
                        .fetchSemanticsNodes()
                        .isEmpty()
                }
                desc("Beta chat, chat").performClick()
                waitMainIdle {
                    model.uiState.value.mentions(target).singleOrNull()?.target ==
                        ComposerMentionTarget.Chat(betaId, "Beta chat")
                }
                waitMainIdle { listState.subscriptionCount.value == 0 }
            }
        } finally {
            gate.complete(Unit)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h180dp")
    fun compactMentionSheetDeliversPreCollectionChangesAndRejectsRevokedSelection() {
        val betaId = "a1b2c3d4-0000-4000-8000-000000000012"
        val gammaId = "a1b2c3d4-0000-4000-8000-000000000013"
        val alphaChat = testConfirmedChat(CHAT_PERSONAL, title = "Alpha chat")
        val betaChat = testConfirmedChat(betaId, title = "Beta chat")
        val gammaChat = testConfirmedChat(gammaId, title = "Gamma chat")
        val listState =
            MutableStateFlow(ChatListUiState(confirmedThreads = listOf(alphaChat, betaChat)))
        val rawDirectory = listState.composerMentionDirectory()
        val pauseUpdates = MutableStateFlow<CompletableDeferred<Unit>?>(null)
        var injectedBeforeCollection = false
        val directory =
            object : ComposerMentionDirectory by rawDirectory {
                override fun observe(
                    destination: MentionDestination,
                ): ComposerMentionCatalogObservation {
                    val base = rawDirectory.observe(destination)
                    if (!injectedBeforeCollection) {
                        injectedBeforeCollection = true
                        listState.value =
                            listState.value.withUpdates(
                                confirmedThreads = listOf(alphaChat, betaChat, gammaChat),
                            )
                    }
                    return ComposerMentionCatalogObservation(
                        initial = base.initial,
                        updates = base.updates.onEach { pauseUpdates.value?.await() },
                        currentProject = base.currentProject,
                    )
                }
            }
        val mentions =
            ComposerMentions(
                directory = directory,
                loadComputers = null,
                loadArtifacts = null,
                invalidations = emptyFlow(),
                authorized = { true },
                sessionFailure = { throw it },
            )
        val target = ComposerTarget()
        val gate = CompletableDeferred<Unit>()
        try {
            withDraftComposer(compose.activity, temporary.root, mentionSource = mentions) { model ->
                compose.runOnUiThread { model.open(target) }
                compose.setOkouContent {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                        ChatComposerField(model, target)
                    }
                }
                waitMainIdle { model.uiState.value.journal != null }
                assertEquals(0, listState.subscriptionCount.value)

                val input = tag("message_input")
                input.performClick().performTextInput("@")
                waitExists(hasTestTag("composer-mention-search"))
                waitDesc("Alpha chat, chat")
                waitDesc("Gamma chat, chat")
                assertEquals(1, listState.subscriptionCount.value)

                pauseUpdates.value = gate
                listState.value =
                    listState.value.withUpdates(
                        confirmedThreads =
                            listOf(alphaChat.copy(hidden = true), betaChat, gammaChat),
                    )
                desc("Alpha chat, chat").performClick()
                compose.waitForIdle()
                assertTrue(model.uiState.value.mentions(target).isEmpty())

                gate.complete(Unit)
                pauseUpdates.value = null
                waitMainIdle {
                    compose
                        .onAllNodesWithContentDescription("Alpha chat, chat")
                        .fetchSemanticsNodes()
                        .isEmpty()
                }
                desc("Gamma chat, chat").performClick()
                waitMainIdle {
                    model.uiState.value.mentions(target).singleOrNull()?.target ==
                        ComposerMentionTarget.Chat(gammaId, "Gamma chat")
                }
                waitMainIdle { listState.subscriptionCount.value == 0 }
            }
        } finally {
            gate.complete(Unit)
        }
    }
}

@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class ComposerWorkflowBoundaryUiTest : ActivityFileFixture() {
    private val alpha = ComposerWorkflowChoice("alpha", "deploy-alpha", "Deploy alpha", null)
    private val beta = ComposerWorkflowChoice("beta", "deploy-beta", "Deploy beta", null)
    private val review = ComposerWorkflowChoice("wf-review", "review", "Review workflow", null)

    private class FakeWorkflowCatalog(initial: ComposerWorkflowState) : ComposerWorkflowCatalog {
        private val mutable = MutableStateFlow(initial)
        var currentOverride: ComposerWorkflowState? = null
        var showSuggestionsCalls = 0
            private set

        var activeSubscribers = 0
            private set

        override val updates: Flow<ComposerWorkflowState> =
            mutable.onSubscription { activeSubscribers++ }.onCompletion { activeSubscribers-- }

        override fun current(): ComposerWorkflowState = currentOverride ?: mutable.value

        override suspend fun showSuggestions(threadId: String?) {
            showSuggestionsCalls++
            awaitCancellation()
        }

        fun publish(state: ComposerWorkflowState) {
            mutable.value = state
        }
    }

    private fun withWorkflowComposer(
        workflowCatalog: ComposerWorkflowCatalog,
        target: ComposerTarget = ComposerTarget(),
        authorized: () -> Boolean = { true },
        skillWorkspaces: ComposerSkillWorkspaces? = null,
        projectSkills: (suspend (String) -> ProjectSkills)? = null,
        block: (ChatComposerModel) -> Unit,
    ): Unit =
        ComposerApiFixture().use { fixture ->
            val journal = ComposerJournalStore(compose.activity, temporary.root)
            val owners = ViewModelStore()
            var modelJob: Job? = null
            try {
                val baseService = fixture.service
                val service =
                    if (projectSkills == null) baseService
                    else
                        object : ChatComposerService by baseService {
                            override suspend fun projectSkills(projectId: String): ProjectSkills =
                                projectSkills(projectId)
                        }
                val model = compose.runOnUiThread {
                    owners
                        .testModel {
                            ChatComposerModel(
                                service = service,
                                store = journal,
                                identity = fixture.identity,
                                authorized = authorized,
                                onFailure = {},
                                accepted = {},
                                workflowCatalog = workflowCatalog,
                                skillWorkspaces = skillWorkspaces,
                            )
                        }
                        .also { modelJob = it.viewModelScope.coroutineContext[Job] }
                }
                openComposerField(model, target)
                waitMainIdle(5_000) { model.uiState.value.journal != null }
                block(model)
            } finally {
                try {
                    compose.activityRule.scenario.close()
                } finally {
                    try {
                        compose.runOnUiThread { owners.clear() }
                        modelJob?.let { job -> waitMainIdle(5_000) { job.isCompleted } }
                    } finally {
                        runBlocking { journal.close() }
                    }
                }
            }
        }

    @Test
    fun cachedSlashSuggestionsRenderImmediatelyWithoutDuplicateReadsAndHandleUnavailableRecovery() {
        val snapshot = ComposerWorkflowCatalogSnapshot(listOf(alpha, beta), listOf(beta.id))
        val initial = ComposerWorkflowState(snapshot)
        val catalog = FakeWorkflowCatalog(initial)
        withWorkflowComposer(workflowCatalog = catalog) { _ ->
            assertEquals(0, catalog.activeSubscribers)
            assertEquals(0, catalog.showSuggestionsCalls)

            val input = tag("message_input")
            input.performClick().performTextInput("/")
            assertDisplayed("Recently used", "/deploy-beta", "/deploy-alpha")
            assertEquals(1, catalog.showSuggestionsCalls)
            assertEquals(1, catalog.activeSubscribers)

            input.performTextInput("deploy")
            compose.waitForIdle()
            assertEquals(1, catalog.showSuggestionsCalls)

            compose.runOnIdle {
                catalog.publish(ComposerWorkflowState(failed = true, accessGeneration = 1))
            }
            waitExists(hasText("Workflows are temporarily unavailable"), 5_000)

            compose.runOnIdle {
                catalog.publish(
                    ComposerWorkflowState(
                        ComposerWorkflowCatalogSnapshot(listOf(alpha), emptyList()),
                        failed = false,
                        accessGeneration = 1,
                    ),
                )
            }
            waitExists(hasText("/deploy-alpha"), 5_000)

            input.performTextReplacement("")
            waitGone(hasTestTag("composer-workflow-popup"), 5_000)
            compose.waitForIdle()
            assertEquals(0, catalog.activeSubscribers)
        }
    }

    @Test
    fun mixedSlashResultsPreserveOrderInEitherArrivalOrderAndRejectStaleOrUnauthorizedSelection() {
        val authorized = AtomicBoolean(true)
        val project = SkillProject(CHAT_PROJECT, "host", "/project")
        val skillProject = MutableStateFlow<SkillProject?>(project)
        var allowCurrentProject = true
        val skillWorkspaces =
            object : ComposerSkillWorkspaces {
                override fun observe(destination: MentionDestination): Flow<SkillProject?> =
                    skillProject

                override fun current(destination: MentionDestination): SkillProject? =
                    if (allowCurrentProject) skillProject.value else null
            }
        val skillGate = CompletableDeferred<ProjectSkills>()
        val skillsPayload =
            ProjectSkills(
                CHAT_PROJECT,
                "1:0",
                listOf(
                    ProjectSkillsSkillsItem(
                        "rev",
                        "Workspace rev",
                        null,
                        "rev/SKILL.md",
                        ProjectSkillsSkillsItemScope.WORKSPACE,
                    ),
                    ProjectSkillsSkillsItem(
                        "review",
                        "Workspace review",
                        null,
                        "review/SKILL.md",
                        ProjectSkillsSkillsItemScope.WORKSPACE,
                    ),
                ),
            )
        val catalog =
            FakeWorkflowCatalog(
                ComposerWorkflowState(ComposerWorkflowCatalogSnapshot(listOf(review), emptyList())),
            )
        val target = ComposerTarget(threadId = CHAT_IN_PROJECT)
        val workflowRow = hasText("/review") and hasText("Workflow")
        val revSkillRow = hasText("/rev") and hasText("Workspace skill")
        val reviewSkillRow = hasText("/review") and hasText("Workspace skill")
        try {
            withWorkflowComposer(
                workflowCatalog = catalog,
                target = target,
                authorized = authorized::get,
                skillWorkspaces = skillWorkspaces,
                projectSkills = { skillGate.await() },
            ) { model ->
                val input = tag("message_input")
                input.performClick().performTextInput("/rev")
                waitExists(workflowRow, 5_000)
                val workflowBounds = node(workflowRow).bounds()

                // Workflows arrived first; a late exact skill must stay below the active workflow.
                skillGate.complete(skillsPayload)
                waitExists(revSkillRow, 5_000)
                assertEquals(workflowBounds, node(workflowRow).bounds())
                assertTrue(workflowBounds.top < node(revSkillRow).bounds().top)

                // A stale workflow snapshot at tap time must dismiss without inserting text.
                compose.runOnIdle {
                    catalog.currentOverride =
                        ComposerWorkflowState(
                            ComposerWorkflowCatalogSnapshot(emptyList(), emptyList()),
                        )
                }
                node(workflowRow).performClick()
                waitGone(hasTestTag("composer-workflow-popup"), 5_000)
                assertEquals("/rev", model.uiState.value.entry(target).text)

                // Skills already cached; a late workflow must stay below the active skill.
                compose.runOnIdle {
                    catalog.currentOverride = null
                    catalog.publish(ComposerWorkflowState())
                }
                input.performTextReplacement("/review")
                waitExists(reviewSkillRow, 5_000)
                val skillBounds = node(reviewSkillRow).bounds()

                compose.runOnIdle {
                    catalog.publish(
                        ComposerWorkflowState(
                            ComposerWorkflowCatalogSnapshot(listOf(review), emptyList()),
                        ),
                    )
                }
                waitExists(workflowRow, 5_000)
                assertEquals(skillBounds, node(reviewSkillRow).bounds())
                assertTrue(skillBounds.top < node(workflowRow).bounds().top)

                // A stale destination at skill tap time must reject insertion until valid again.
                compose.runOnIdle { allowCurrentProject = false }
                node(reviewSkillRow).performClick()
                compose.waitForIdle()
                assertTrue(model.uiState.value.mentions(target).isEmpty())
                assertEquals("/review", model.uiState.value.entry(target).text)

                compose.runOnIdle { allowCurrentProject = true }
                node(reviewSkillRow).performClick()
                waitGone(hasTestTag("composer-workflow-popup"), 5_000)
                val actual = model.uiState.value.mentions(target).single().target.title
                assertEquals("review", actual)

                // A retired/unauthorized workspace must reject workflow insertion.
                input.performTextReplacement("")
                input.performTextInput("/review")
                waitExists(workflowRow, 5_000)
                compose.runOnIdle { authorized.set(false) }
                node(workflowRow).performClick()
                waitGone(hasTestTag("composer-workflow-popup"), 5_000)
                assertEquals("/review", model.uiState.value.entry(target).text)
            }
        } finally {
            skillGate.complete(skillsPayload)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h180dp")
    fun compactFullScreenSlashPickerRejectsStaleSelectionAndAvoidsDuplicateReads() {
        val catalog =
            FakeWorkflowCatalog(
                ComposerWorkflowState(ComposerWorkflowCatalogSnapshot(listOf(alpha), emptyList())),
            )
        val target = ComposerTarget()
        withWorkflowComposer(workflowCatalog = catalog, target = target) { model ->
            val input = tag("message_input")
            input.performClick().performTextInput("/dep")
            val search = hasTestTag("composer-workflow-search") and hasAnyAncestor(isDialog())
            waitExists(search, 5_000)
            compose.waitForIdle()
            assertEquals(1, catalog.showSuggestionsCalls)
            assertEquals(1, catalog.activeSubscribers)

            val row = hasText("/deploy-alpha") and hasAnyAncestor(isDialog())
            waitExists(row, 5_000)
            compose.runOnIdle {
                catalog.currentOverride =
                    ComposerWorkflowState(ComposerWorkflowCatalogSnapshot(emptyList(), emptyList()))
            }
            node(row).performClick()
            waitGone(search, 5_000)
            compose.waitForIdle()
            input.assertIsFocused()
            assertEquals("/dep", model.uiState.value.entry(target).text)
            assertEquals(0, catalog.activeSubscribers)

            compose.runOnIdle { catalog.currentOverride = null }
            input.performTextReplacement("/depl")
            waitExists(row, 5_000)
            compose.waitForIdle()
            assertEquals(1, catalog.activeSubscribers)
            node(row).performClick()
            waitGone(search, 5_000)
            compose.waitForIdle()
            input.assertIsFocused().assertTextContains("/deploy-alpha ")
            assertEquals(0, catalog.activeSubscribers)
        }
    }
}
