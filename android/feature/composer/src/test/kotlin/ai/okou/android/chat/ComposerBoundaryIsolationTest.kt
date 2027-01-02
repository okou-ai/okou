@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.*
import ai.okou.android.chat.ChatComposerModel as ComposerModel
import ai.okou.android.chat.ComposerInlineMention as InlineMention
import ai.okou.android.chat.ComposerJournalStore as JournalStore
import ai.okou.android.chat.ComposerWorkflowCatalogSnapshot as CatalogSnapshot
import ai.okou.android.chat.RecoveryResetOutcome as ResetOutcome
import ai.okou.android.chat.RecoverySelection as Selection
import androidx.compose.foundation.layout.*
import androidx.compose.ui.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.*
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

internal fun ActivityFileFixture.openComposerField(model: ComposerModel, target: ComposerTarget) {
    compose.runOnUiThread { model.open(target) }
    compose.setOkouContent {
        Box(Modifier.fillMaxSize(), Alignment.BottomCenter) { ChatComposerField(model, target) }
    }
}

internal class ComposerBoundaryIsolationTest : ChatComposerModelTestFixture() {
    private class FakeRecoveryAccess(
        var selection: Selection?,
        var displayed: DisplayedRecoveryAccount? =
            DisplayedRecoveryAccount("acct-1", ReviewedRecoveryAccount("acct-1")),
        var snapshot: ComposerRecoverySnapshot,
        var onValidate: suspend (Selection, Long) -> ComposerRecoverySnapshot = { _, _ ->
            snapshot
        },
        var onRequireWritable: suspend (Selection, Long) -> Unit = { _, _ -> },
        var onReset: suspend (String, String) -> ResetOutcome = { _, _ -> ResetOutcome.RESET },
    ) : ComposerRecoveryAccess {
        private val generation = 1L
        val resetCalls = mutableListOf<Pair<String, String>>()

        override fun current(threadId: String, failureId: String): ComposerRecoveryContext? =
            selection
                ?.takeIf { it.threadId == threadId && it.failureId == failureId }
                ?.let { ComposerRecoveryContext(it, generation, displayed) }

        override suspend fun validate(
            selection: Selection,
            generation: Long,
        ): ComposerRecoverySnapshot {
            if (this.selection != selection || this.generation != generation)
                throw RecoveryUnavailable()
            return onValidate(selection, generation)
        }

        override suspend fun requireWritable(selection: Selection, generation: Long) {
            if (this.selection != selection || this.generation != generation)
                throw RecoveryUnavailable()
            onRequireWritable(selection, generation)
        }

        override suspend fun resetAccount(accountId: String, idempotencyKey: String): ResetOutcome {
            resetCalls += accountId to idempotencyKey
            return onReset(accountId, idempotencyKey)
        }

        override suspend fun hasNewerMessage(selection: Selection) = false
    }

    private fun withIsolatedComposer(
        authorized: () -> Boolean = { true },
        recovery: ComposerRecoveryAccess? = null,
        history: MutableStateFlow<ComposerHistoryEvidence>? = null,
        sendActions: ComposerSendActions? = null,
        onWorkflowsAccepted: (Set<String>) -> Unit = {},
        skillWorkspaces: ComposerSkillWorkspaces? = null,
        accepted: (String) -> Unit = {},
        block: suspend TestScope.(Service, JournalStore, ComposerModel, ViewModelStore) -> Unit,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scopeJobs = mutableListOf<Job>()
        withTestMain(dispatcher) {
            val service = Service()
            val store =
                JournalStore(
                    ApplicationProvider.getApplicationContext(),
                    temporary.newFolder(),
                    dispatcher,
                )
            val owner = ViewModelStore()
            val composerHistory = history?.let { flow ->
                ComposerHistory(current = { flow.value }, updates = flow)
            }
            val model = owner.testModel {
                ComposerModel(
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
    fun interruptedRecoveryPreservesOrdinaryDraftAndUncertainResetIdempotencyKey() {
        val selection = Selection(CHAT_PERSONAL, "fail-reset", "gpt-5", priority = true)
        val snapshot =
            ComposerRecoverySnapshot(
                selection = selection,
                canSend = true,
                accountId = "acct-1",
                resetAccount = ReviewedRecoveryAccount("acct-1"),
                resetTimes = listOf("2026-12-25T00:00:00Z"),
                canResetAccount = true,
                supportsPriorityTier = true,
            )
        var failReset = true
        val recovery =
            FakeRecoveryAccess(selection = selection, snapshot = snapshot) { _, _ ->
                if (failReset) throw ApiFailure.Network(IOException("reset timeout"))
                ResetOutcome.RESET
            }
        withIsolatedComposer(recovery = recovery) { service, store, model, _ ->
            settleAfter { model.open(existing) }
            settleAfter { model.edit(existing, "Keep my ordinary unsent draft") }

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
    fun recoveryResetChecksReviewedNameAtConfirmValidateAndPreDispatchWhileKeepingUncertainRetry() {
        val selection = Selection(CHAT_PERSONAL, "fail-reset", "gpt-5", priority = false)
        val initial = ReviewedRecoveryAccount("acct-1", "live@example.test")
        var snapshot =
            ComposerRecoverySnapshot(
                selection = selection,
                canSend = true,
                accountId = "acct-1",
                resetAccount = initial,
                canResetAccount = true,
            )
        var failReset = false
        var mutateBeforeDispatch: (() -> Unit)? = null
        val recovery =
            FakeRecoveryAccess(
                selection = selection,
                displayed = DisplayedRecoveryAccount("acct-1", initial),
                snapshot = snapshot,
                onValidate = { _, _ -> snapshot },
                onRequireWritable = { _, _ -> mutateBeforeDispatch?.invoke() },
                onReset = { _, _ ->
                    if (failReset) throw ApiFailure.Network(IOException("reset timeout"))
                    ResetOutcome.ALREADYREDEEMED
                },
            )
        withIsolatedComposer(recovery = recovery) { service, store, model, _ ->
            settleAfter { model.open(existing) }

            // Stale visible name or missing label is rejected before starting validation.
            settleAfter {
                model.confirmRecoveryReset(
                    existing,
                    "fail-reset",
                    ReviewedRecoveryAccount("acct-1", "stale@example.test"),
                )
            }
            settleAfter {
                model.confirmRecoveryReset(
                    existing,
                    "fail-reset",
                    ReviewedRecoveryAccount("acct-1", null),
                )
            }
            assertTrue(recovery.resetCalls.isEmpty())
            assertTrue(service.requests.isEmpty())

            // A change first observed during validate() (new name or hidden identity) blocks write.
            snapshot = snapshot.copy(resetAccount = ReviewedRecoveryAccount("acct-1", "new@test"))
            settleAfter { model.confirmRecoveryReset(existing, "fail-reset", initial) }
            snapshot = snapshot.copy(resetAccount = ReviewedRecoveryAccount("acct-1", null))
            settleAfter { model.confirmRecoveryReset(existing, "fail-reset", initial) }
            assertTrue(recovery.resetCalls.isEmpty())
            assertNull(store.load(identity).journal.entries[existing.key]?.recovery)

            // A change observed after validate() and before dispatch aborts and restores journal.
            snapshot = snapshot.copy(resetAccount = initial)
            val preDispatch = ReviewedRecoveryAccount("acct-1", "late@example.test")
            mutateBeforeDispatch = {
                recovery.displayed = DisplayedRecoveryAccount("acct-1", preDispatch)
            }
            settleAfter { model.confirmRecoveryReset(existing, "fail-reset", initial) }
            assertTrue(recovery.resetCalls.isEmpty())
            assertNull(model.uiState.value.entry(existing).recovery)
            assertNull(store.load(identity).journal.entries[existing.key]?.recovery)

            // Fresh consent dispatches once; uncertain retry still succeeds after label removal.
            mutateBeforeDispatch = null
            snapshot = snapshot.copy(resetAccount = preDispatch)
            failReset = true
            settleAfter { model.confirmRecoveryReset(existing, "fail-reset", preDispatch) }
            val resetIntent = checkNotNull(model.uiState.value.entry(existing).recovery?.reset)
            assertEquals(1, recovery.resetCalls.size)

            failReset = false
            recovery.displayed = DisplayedRecoveryAccount("acct-1", null)
            snapshot = snapshot.copy(resetAccount = null)
            settleAfter {
                model.checkRecoveryReset(existing, "fail-reset", resetIntent.idempotencyKey)
            }
            assertEquals(2, recovery.resetCalls.size)
            assertEquals(resetIntent.idempotencyKey, recovery.resetCalls[1].second)
            assertEquals("continue", service.requests.single().prompt)
        }
    }

    @Test
    fun unavailableIntegrationsLeaveDraftsForkAndSendingWorking(): Unit =
        withIsolatedComposer { service, _, model, _ ->
            settleAfter { model.open(existing) }
            model.edit(existing, "Send without optional integrations")
            settleAfter { model.send(existing) }

            assertEquals("Send without optional integrations", service.requests.single().prompt)
            val actualDisposition = model.uiState.value.entry(existing).receipt?.disposition
            assertEquals(TextDisposition.Accepted, actualDisposition)
            assertNull(model.skillCatalog)
            assertNull(model.currentSkillWorkspace(existing))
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
            settleAfter { model.open(existing) }

            val mixedText = "/release-check /release-check /review-changes"
            val inlineMentions =
                listOf(InlineMention(0, 14, skill), InlineMention(15, 29, artifact))
            model.edit(existing, ComposerInlineContent(mixedText, inlineMentions))
            settleAfter { model.send(existing) }
            assertEquals(listOf(setOf("review-changes")), recordedUses)

            // Acknowledging the accepted thread must not emit a duplicate workflow usage record.
            settleAfter { model.acknowledge(CHAT_PERSONAL) }
            assertEquals(listOf(setOf("review-changes")), recordedUses)

            // Sending only a bound skill reference must not count as a workflow command.
            model.edit(
                existing,
                ComposerInlineContent("/release-check", listOf(InlineMention(0, 14, skill))),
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
            settleAfter { owner.clear() }
            val replacementOwner = ViewModelStore()
            val replacement = replacementOwner.testModel {
                ComposerModel(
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
                settleAfter { replacement.open(existing) }
                assertEquals(listOf(setOf("review-changes"), setOf("release-check")), recordedUses)
            } finally {
                replacementOwner.clear()
                replacementJob?.let { drainScopeJobs(listOf(it)) }
            }
        }
    }
}

@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class ComposerMentionBoundaryUiTest : ActivityFileFixture() {
    @Test
    fun unavailableMentionIntegrationsAndRetirementPreserveLocalDrafting() {
        val authorized = AtomicBoolean(true)
        var computerReads = 0
        val directory =
            object : ComposerMentionDirectory {
                private val chat = ComposerMentionTarget.Chat(CHAT_PERSONAL, "Research")
                private val snapshot =
                    ComposerMentionCatalog(ListComposerMentionLocalCatalog(listOf(chat)))

                override fun observe(destination: MentionDestination) =
                    ComposerMentionCatalogObservation(
                        initial = snapshot,
                        updates = emptyFlow(),
                    )

                override fun containsChat(target: ComposerMentionTarget.Chat) = target == chat
            }
        val invalidations = MutableSharedFlow<Unit>(extraBufferCapacity = 2)
        val mentions =
            ComposerMentions(
                directory = directory,
                loadComputers = {
                    computerReads++
                    throw httpError(403)
                },
                invalidations = invalidations,
                authorized = authorized::get,
                sessionFailure = {},
            )
        val target = ComposerTarget(projectId = CHAT_PROJECT)
        withDraftComposer(mentionSource = mentions) { model ->
            openComposerField(model, target)
            waitMainIdle { model.uiState.value.journal != null }
            val input = tag("message_input")
            input.performClick().performTextInput("@Res")
            waitDesc("Research, chat")
            waitExists(hasText("Some references are unavailable"))

            // Local chat mention still inserts even while remote integrations fail.
            desc("Research, chat").performClick()
            val expected = ComposerMentionTarget.Chat(CHAT_PERSONAL, "Research")
            assertEquals(expected, model.uiState.value.mentions(target).single().target)

            // Reopen the mention popup, then retire workspace and verify invalidations stop reads.
            input.performTextInput("@Res")
            waitDesc("Research, chat")
            waitExists(hasText("Some references are unavailable"))
            val readsBeforeRetirement = computerReads
            authorized.set(false)
            updateAndSettle {
                val sent = invalidations.tryEmit(Unit)
                assertTrue(sent)
            }
            assertEquals(readsBeforeRetirement, computerReads)
        }
    }
}

@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class ComposerWorkflowBoundaryUiTest : ActivityFileFixture() {
    private val alpha = ComposerWorkflowChoice("alpha", "deploy-alpha", "Deploy alpha")
    private val beta = ComposerWorkflowChoice("beta", "deploy-beta", "Deploy beta")
    private val review = ComposerWorkflowChoice("wf-review", "review", "Review workflow")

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
        block: (ComposerModel) -> Unit,
    ) {
        val journal = JournalStore(compose.activity, temporary.root)
        val owners = ViewModelStore()
        var modelJob: Job? = null
        try {
            val baseService = FakeDraftComposerService()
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
                        ComposerModel(
                            service = service,
                            store = journal,
                            identity = DefaultComposerFixtureIdentity,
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
        val initial = ComposerWorkflowState(CatalogSnapshot(listOf(alpha, beta), listOf(beta.id)))
        val catalog = FakeWorkflowCatalog(initial)
        withWorkflowComposer(workflowCatalog = catalog) { _ ->
            assertEachCount(0, catalog.activeSubscribers, catalog.showSuggestionsCalls)

            val input = tag("message_input")
            input.performClick().performTextInput("/")
            assertDisplayed("Recently used", "/deploy-beta", "/deploy-alpha")
            assertEachCount(1, catalog.showSuggestionsCalls, catalog.activeSubscribers)

            input.performTextInput("deploy")
            compose.waitForIdle()
            assertEquals(1, catalog.showSuggestionsCalls)

            onIdle { catalog.publish(ComposerWorkflowState(failed = true, accessGeneration = 1)) }
            waitExists(hasText("Workflows are temporarily unavailable"), 5_000)

            onIdle {
                catalog.publish(
                    ComposerWorkflowState(
                        CatalogSnapshot(listOf(alpha), emptyList()),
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
    fun switchingFromAQuoteToTheSameSlashTokenInTheBodyClearsKeyboardSelection() =
        compose.withKeyboardInput(recreate = false) {
            val catalog =
                FakeWorkflowCatalog(ComposerWorkflowState(CatalogSnapshot(listOf(review))))
            val target = ComposerTarget()
            withWorkflowComposer(catalog, target) { model ->
                val query = "/rev"
                val draft = onIdle {
                    model.edit(target, query)
                    assertTrue(model.addFeedback(target, ComposerFeedbackSelection("Excerpt")))
                    checkNotNull(model.uiState.value.draft(target))
                }
                val note = tag("composer_quote_note_${draft.feedbackBlocks.single().id}")
                val body = tag("composer_gap_${draft.textGaps.first().id}")
                waitTag("composer_feedback_blocks")
                note.performClick().performTextInput(query)
                waitExists(hasText("/review"))
                note.press(Key.DirectionDown)
                text("/review").assertIsSelected()

                body.performClick().performTextInputSelection(TextRange(query.length))
                body.assertIsFocused().assertTextContains(query)
                note.assertTextContains(query)
                awaitLabel("/review").assertIsNotSelected().performClick()
                body.assertIsFocused().assertTextContains("/review ")
                note.assertTextContains(query)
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
        val skills =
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
            )
        val skillsPayload = ProjectSkills(CHAT_PROJECT, "1:0", skills)
        val catalog =
            FakeWorkflowCatalog(ComposerWorkflowState(CatalogSnapshot(listOf(review), emptyList())))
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
                onIdle {
                    catalog.currentOverride =
                        ComposerWorkflowState(CatalogSnapshot(emptyList(), emptyList()))
                }
                node(workflowRow).performClick()
                waitGone(hasTestTag("composer-workflow-popup"), 5_000)
                assertEquals("/rev", model.uiState.value.entry(target).text)

                // Skills already cached; a late workflow must stay below the active skill.
                onIdle {
                    catalog.currentOverride = null
                    catalog.publish(ComposerWorkflowState())
                }
                input.performTextReplacement("/review")
                waitExists(reviewSkillRow, 5_000)
                val skillBounds = node(reviewSkillRow).bounds()

                onIdle {
                    catalog.publish(
                        ComposerWorkflowState(CatalogSnapshot(listOf(review), emptyList())),
                    )
                }
                waitExists(workflowRow, 5_000)
                assertEquals(skillBounds, node(reviewSkillRow).bounds())
                assertTrue(skillBounds.top < node(workflowRow).bounds().top)

                // A stale destination at skill tap time must reject insertion until valid again.
                onIdle { allowCurrentProject = false }
                node(reviewSkillRow).performClick()
                compose.waitForIdle()
                assertTrue(model.uiState.value.mentions(target).isEmpty())
                assertEquals("/review", model.uiState.value.entry(target).text)

                onIdle { allowCurrentProject = true }
                node(reviewSkillRow).performClick()
                waitGone(hasTestTag("composer-workflow-popup"), 5_000)
                assertEquals("review", model.uiState.value.mentions(target).single().target.title)

                // A retired/unauthorized workspace must reject workflow insertion.
                input.performTextReplacement("")
                input.performTextInput("/review")
                waitExists(workflowRow, 5_000)
                onIdle { authorized.set(false) }
                node(workflowRow).performClick()
                waitGone(hasTestTag("composer-workflow-popup"), 5_000)
                assertEquals("/review", model.uiState.value.entry(target).text)
            }
        } finally {
            skillGate.complete(skillsPayload)
        }
    }
}
