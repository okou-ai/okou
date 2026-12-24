@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.ActivityFileFixture
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.MentionArtifactId
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.CreateThreadRequest
import ai.okou.android.api.generated.CreateThreadRequestReasoningEffort as ReasoningEffort
import ai.okou.android.api.generated.CreateThreadRequestServiceTier
import ai.okou.android.api.generated.SendRequestVariant1RunOptionsCodexServiceTier
import ai.okou.android.api.generated.SendRequestVariant1RunOptionsReasoningEffort
import ai.okou.android.api.httpError
import ai.okou.android.drainScopeJobs
import ai.okou.android.runStep
import ai.okou.android.setOkouContent
import ai.okou.android.settleAfter
import ai.okou.android.testModel
import ai.okou.android.waitMainIdle
import ai.okou.android.withTestMain
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

internal class ComposerBoundaryIsolationTest : ChatComposerModelTestFixture() {
    private val homeTarget = ComposerTarget()

    private class FakeRecoveryAccess(
        var selection: RecoverySelection?,
        var generation: Long = 1L,
        var displayed: DisplayedRecoveryAccount? = DisplayedRecoveryAccount("acct-1", "acct-1"),
        var snapshot: ComposerRecoverySnapshot,
        var onReset: suspend (String, String) -> RecoveryResetOutcome = { _, _ ->
            RecoveryResetOutcome.RESET
        },
        var newerMessage: Boolean = false,
    ) : ComposerRecoveryAccess {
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

        override suspend fun resetAccount(
            accountId: String,
            idempotencyKey: String,
        ): RecoveryResetOutcome {
            resetCalls += accountId to idempotencyKey
            return onReset(accountId, idempotencyKey)
        }

        override suspend fun hasNewerMessage(selection: RecoverySelection): Boolean = newerMessage
    }

    private fun withIsolatedComposer(
        authorized: () -> Boolean = { true },
        recovery: ComposerRecoveryAccess? = null,
        history: MutableStateFlow<ComposerHistoryEvidence>? = null,
        sendActions: ComposerSendActions? = null,
        onWorkflowsAccepted: (Set<String>) -> Unit = {},
        skillWorkspaces: ComposerSkillWorkspaces? = null,
        skillInvalidations: Flow<ChatChanges> = emptyFlow(),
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
                    skillInvalidations = skillInvalidations,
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
            assertEquals(
                SendRequestVariant1RunOptionsReasoningEffort.HIGH,
                request.runOptions?.reasoningEffort,
            )
            assertEquals(
                SendRequestVariant1RunOptionsCodexServiceTier.FAST,
                request.runOptions?.codexServiceTier,
            )
            assertEquals(listOf(ProvisionalChat(request.clientThreadId, null)), retained)
            assertEquals(listOf(request.clientThreadId), acceptedThreads)
            assertEquals(listOf(setOf("release-check")), recordedUses)

            val createdRequest =
                ResolvedDraftModel("gpt-5", ReasoningEffort.HIGH, fast = true)
                    .applyTo(CreateThreadRequest())
            assertEquals(
                CanonicalOptional.Present(CreateThreadRequestServiceTier.PRIORITY),
                createdRequest.serviceTier,
            )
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
            runStep {
                history.value =
                    ComposerHistoryEvidence(
                        threadId = CHAT_PERSONAL,
                        persistedIds = setOf(eventId),
                        pendingInputIds = setOf(eventId),
                        hasConfirmedTranscript = true,
                    )
            }
            assertNull(model.uiState.value.entry(existing).pending)
            assertEquals(eventId, model.uiState.value.entry(existing).receipt?.eventId)
            assertTrue(eventId in model.uiState.value.receiptMessages)

            // Once the run claims the confirmed input, the local receipt preview clears.
            runStep {
                history.value =
                    ComposerHistoryEvidence(
                        threadId = CHAT_PERSONAL,
                        persistedIds = setOf(eventId),
                        pendingInputIds = emptySet(),
                        hasConfirmedTranscript = true,
                    )
            }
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
            runStep {
                history.value =
                    ComposerHistoryEvidence(
                        threadId = CHAT_PERSONAL,
                        persistedIds = setOf(eventId),
                        pendingInputIds = emptySet(),
                        hasConfirmedTranscript = true,
                        hasConfirmedCheckpoint = false,
                    )
            }
            assertNotNull(model.uiState.value.entry(existing).recovery)

            // Confirmed checkpoint containing the recovery event clears recovery.
            runStep {
                history.value =
                    ComposerHistoryEvidence(
                        threadId = CHAT_PERSONAL,
                        persistedIds = setOf(eventId),
                        pendingInputIds = emptySet(),
                        hasConfirmedTranscript = true,
                        hasConfirmedCheckpoint = true,
                    )
            }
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
                    RecoveryResetOutcome.RESET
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
            assertEquals(
                resetIntent,
                store.load(identity).journal.entries[existing.key]?.recovery?.reset,
            )
            assertTrue(service.requests.isEmpty())

            // Re-checking the uncertain reset reuses the exact same idempotency key and still keeps
            // the ordinary draft untouched.
            failReset = false
            settleAfter {
                model.checkRecoveryReset(existing, "fail-reset", resetIntent.idempotencyKey)
            }

            assertEquals(2, recovery.resetCalls.size)
            assertEquals(resetIntent.idempotencyKey, recovery.resetCalls[1].second)
            assertEquals(
                RecoveryResetOutcome.RESET,
                model.uiState.value.entry(existing).recovery?.outcome,
            )
            assertEquals("continue", service.requests.single().prompt)
            assertEquals("Keep my ordinary unsent draft", model.uiState.value.entry(existing).text)
        }
    }

    @Test
    fun recoveryResetOutcomeSerializesIdenticallyToSettingsWireValues() {
        val pairs =
            listOf(
                RecoveryResetOutcome.RESET to "\"reset\"",
                RecoveryResetOutcome.NOTHINGTORESET to "\"nothingToReset\"",
                RecoveryResetOutcome.NOCREDIT to "\"noCredit\"",
                RecoveryResetOutcome.ALREADYREDEEMED to "\"alreadyRedeemed\"",
            )
        for ((outcome, wire) in pairs) {
            assertEquals(wire, Json.encodeToString(RecoveryResetOutcome.serializer(), outcome))
            assertEquals(outcome, Json.decodeFromString<RecoveryResetOutcome>(wire))
        }
        val persistedJson =
            """{"format":5,"entries":{"thread:$CHAT_PERSONAL":{"recovery":{"selection":{"threadId":"$CHAT_PERSONAL","failureId":"f1","model":"gpt-5","priority":false},"reset":{"accountId":"acct-1","idempotencyKey":"key-1","windows":[]},"outcome":"alreadyRedeemed","submitted":false}}}}"""
        val journal = Json.decodeFromString<ComposerJournal>(persistedJson)
        assertEquals(
            RecoveryResetOutcome.ALREADYREDEEMED,
            journal.entries.getValue("thread:$CHAT_PERSONAL").recovery?.outcome,
        )
    }

    @Test
    fun unavailableIntegrationsLeaveDraftsForkAndSendingWorking() {
        withIsolatedComposer { service, _, model, _ ->
            model.open(existing)
            advanceUntilIdle()
            model.edit(existing, "Send without optional integrations")
            settleAfter { model.send(existing) }

            assertEquals("Send without optional integrations", service.requests.single().prompt)
            assertEquals(
                TextDisposition.Accepted,
                model.uiState.value.entry(existing).receipt?.disposition,
            )
            assertNull(model.skillCatalog)
            assertNull(model.currentSkillWorkspace(existing))
        }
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
                ): RecoveryResetOutcome {
                    resetStarted.set(true)
                    return RecoveryResetOutcome.RESET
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
            runStep {
                history.value =
                    ComposerHistoryEvidence(
                        threadId = CHAT_PERSONAL,
                        persistedIds = setOf(pendingId),
                        pendingInputIds = emptySet(),
                        hasConfirmedTranscript = true,
                        hasConfirmedCheckpoint = true,
                    )
            }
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
    fun replyForkOriginStartsForkWithoutHistoryMessageAndRejectsBlankRunId() {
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

                override fun catalog(
                    destination: MentionDestination,
                ): Flow<ComposerMentionCatalog> {
                    catalogCalls++
                    return catalogs.map { build(it, destination) }
                }

                override fun currentCatalog(destination: MentionDestination) =
                    build(catalogs.value, destination)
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
            compose.runOnUiThread { model.open(target) }
            compose.setOkouContent {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    ChatComposerField(model, target)
                }
            }
            waitMainIdle { model.uiState.value.journal != null }
            val input = tag("message_input")
            input.performClick().performTextInput("Check @s")
            waitDesc("Alpha spec, Artifact")
            input.performTextInput("pec")
            compose.waitForIdle()
            assertEquals(1, catalogCalls)
            desc("Beta spec, Artifact").assertDoesNotExist()

            // Switch the send destination to a different project; artifact candidates follow.
            compose.runOnIdle {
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
                private val snapshot =
                    ComposerMentionCatalog(
                        projects = listOf(ComposerMentionTarget.Project(CHAT_PROJECT, "Research")),
                        chats = listOf(ComposerMentionTarget.Chat(CHAT_PERSONAL, "Personal chat")),
                        project =
                            MentionProject(CHAT_PROJECT, CHAT_IN_PROJECT, setOf(CHAT_IN_PROJECT)),
                    )

                override fun catalog(destination: MentionDestination) = MutableStateFlow(snapshot)

                override fun currentCatalog(destination: MentionDestination) = snapshot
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
            compose.runOnUiThread { model.open(target) }
            compose.setOkouContent {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    ChatComposerField(model, target)
                }
            }
            waitMainIdle { model.uiState.value.journal != null }
            val input = tag("message_input")
            input.performClick().performTextInput("@Res")
            waitDesc("Research, Project")
            waitExists(hasText("Some references are unavailable"))

            // Local project mention still inserts even while remote integrations fail.
            desc("Research, Project").performClick()
            assertEquals(
                ComposerMentionTarget.Project(CHAT_PROJECT, "Research"),
                model.uiState.value.mentions(target).single().target,
            )

            // Reopen the mention popup, then retire workspace and verify invalidations stop reads.
            input.performTextInput("@Res")
            waitDesc("Research, Project")
            waitExists(hasText("Some references are unavailable"))
            val readsBeforeRetirement = artifactReads
            authorized.set(false)
            compose.runOnIdle {
                val sent =
                    invalidations.tryEmit(ComposerMentionInvalidation(refreshAllArtifacts = true))
                assertTrue(sent)
            }
            compose.waitForIdle()
            assertEquals(readsBeforeRetirement, artifactReads)
        }
    }
}
