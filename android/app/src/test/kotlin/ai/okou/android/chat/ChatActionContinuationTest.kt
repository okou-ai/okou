package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ComposerApiFixture
import ai.okou.android.RecordingChatComposerService
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant1
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant7
import ai.okou.android.chat.CodexResetModel.Phase
import ai.okou.android.settings.ModelAccountFramework
import ai.okou.android.settings.ModelAccountSubscription
import ai.okou.android.settings.ModelAccountType
import ai.okou.android.settings.SubscriptionResetResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal fun historyWithInput(
    threadId: String,
    eventId: String,
    outcome: FollowupDelivery = FollowupDelivery.Sent,
) =
    ConversationUiState(
        thread =
            ConfirmedChat(
                threadId,
                title = "Chat",
                sortAt = CHAT_DATE,
                createdAt = CHAT_DATE,
                updatedAt = CHAT_DATE,
                pinnedAt = null,
                archived = false,
                renamedAt = null,
            ),
        transcript =
            HistoryTranscript(
                listOf(
                    HistoryMessage(
                        eventId,
                        null,
                        HistoryRole.User,
                        emptyList(),
                        sourceSeqId = 1,
                    ),
                ),
                HistoryExecution.Idle,
                0,
                persistedIds = setOf(eventId),
                pendingInputIds =
                    if (outcome == FollowupDelivery.Sent) setOf(eventId) else emptySet(),
                inputReceipts = mapOf(eventId to outcome),
            ),
    )

@OptIn(ExperimentalCoroutinesApi::class)
class ChatActionContinuationTest {
    // The same assistant events and wire IDs are exercised through the Web page tests.
    private val thread = "b0000000-0000-4000-a000-000000000801"
    private val context = ConversationActionContext(thread, "org_default", "test-user-123")
    private val bankingUrl =
        "https://app.okou.ai/banking/access?reason=Review+recent+cash-flow+activity&threadId=$thread&callbackPrompt=Continue+the+cash-flow+review"

    @Test
    fun webBankingReceiptOnlySettlesItsOwnMessage() = runTest {
        val block =
            classifyConversationActionUrl(bankingUrl, context) as ConversationActionBlock.Banking
        val first =
            BankingCardKey.forCard(block.request, "capability-first-assistant/0", bankingUrl)
        val next =
            BankingCardKey.forCard(block.request, "capability-second-assistant/0", bankingUrl)
        val webId = "c00ceb02-fb2b-3ed3-b87a-b59ff1f6c327"
        val webSort = "61ab6a41-090d-3b05-8d96-4e47bdf4288d"
        assertEquals(BankingCardKey(webId, webSort), first)
        ComposerApiFixture().use { api ->
            val history =
                MutableStateFlow(historyWithInput(thread, webId, FollowupDelivery.Revoked))
            val prompt = block.request.callbackPrompt
            val action = ChatActionContinuation(api.service, history)
            assertEquals(
                FollowupDelivery.Revoked,
                action.send(thread, first.clientEventId, prompt, first.sortEventId),
            )
            assertEquals(0, api.requests.count { it.method == "POST" })
            assertEquals(
                FollowupDelivery.Sent,
                action.send(thread, next.clientEventId, prompt, next.sortEventId),
            )
            assertEquals(1, api.requests.count { it.method == "POST" })
            assertEquals(
                "4c1d2b33-2b00-335a-b4c1-857c882a9bf4",
                api.inputs
                    .getValue("fbcf4413-d6be-35b9-83ea-f1b5f9430aa5")
                    .getValue("chatThreadSortEventId")
                    .jsonPrimitive
                    .content,
            )
        }
    }

    @Test
    fun exactReconnectUsesTheSameAccountLinkAndMessageAsWeb() {
        val link =
            "https://app.okou.ai/connectors/github/reconnect/f0000000-0000-4000-8000-000000000022?threadId=$thread&callbackPrompt=Continue+account+maintenance"
        val block =
            classifyConversationActionUrl(link, context) as ConversationActionBlock.Connector
        assertEquals(
            "9148b345-42a2-3383-bf30-32e5410143d0",
            connectorConversationId(block, "review-copy/0"),
        )
    }

    @Test
    fun connectorAndPermissionCallbacksUseTheSameWireIdsAsWeb() = runTest {
        val links =
            mapOf(
                "/connectors/public-data/authorize?threadId=$thread&callbackPrompt=Resume+with+public+data" to
                    "9fff1d70-374f-3772-9dd0-dc77e7a738d1",
                "https://app.okou.ai/connectors/permissions?orgId=org_default&userId=test-user-123&connectorSlug=reports-service&permission=reports.read&action=allow&callbackPrompt=Reports+access+is+ready.+Continue+the+summary.&threadId=$thread" to
                    "210f3701-d4c4-3a96-8d0c-8aa5a444f4ef",
                "https://app.okou.ai/connectors/permissions/batch?orgId=org_default&userId=test-user-123&items=%5B%7B%22connectorSlug%22%3A%22calendar-service%22%2C%22permission%22%3A%22events%3Aread%22%7D%2C%7B%22connectorSlug%22%3A%22reports-service%22%2C%22permission%22%3A%22reports%3Aread%22%7D%5D&action=allow&threadId=$thread&callbackPrompt=Continue+the+summary" to
                    "a031a765-7f60-3fc1-a0d5-83eec0c5bd2b",
            )
        for ((link, webId) in links) {
            val block =
                classifyConversationActionUrl(link, context) as ConversationActionBlock.Connector
            val id = connectorConversationId(block, "capability-first-assistant/0")
            assertEquals(webId, id)
            val prompt = checkNotNull(block.request.prompt)
            ComposerApiFixture().use { api ->
                val history = MutableStateFlow(ConversationUiState())
                val continuation = ChatActionContinuation(api.service, history)
                assertEquals(FollowupDelivery.Sent, continuation.send(thread, id, prompt))
                assertEquals(1, api.requests.count { it.method == "POST" })
                assertEquals(
                    webId,
                    api.inputs.getValue(id).getValue("chatThreadSortEventId").jsonPrimitive.content,
                )
                history.value = historyWithInput(thread, id, FollowupDelivery.Rejected)
                assertEquals(FollowupDelivery.Rejected, continuation.send(thread, id, prompt))
                assertEquals(1, api.requests.count { it.method == "POST" })
            }
        }
    }

    @Test
    fun recordedMatchesThreadIdCaseInsensitivelyAndLowercasedReceiptKeys() = runTest {
        ComposerApiFixture().use { api ->
            val mixedActionId = "AAAAAAAA-BBBB-4CCC-8DDD-EEEEEEEEEEEE"
            val history =
                MutableStateFlow(
                    historyWithInput(
                        CHAT_PERSONAL.uppercase(),
                        mixedActionId.lowercase(),
                        FollowupDelivery.Sent,
                    ),
                )
            val continuation = ChatActionContinuation(api.service, history)
            assertEquals(
                FollowupDelivery.Sent,
                continuation.recorded(CHAT_PERSONAL, mixedActionId),
            )
        }
    }

    @Test
    fun followupStateReconcilePreservesFinalDispositionOverOlderQueuedReceipt() {
        assertEquals(FollowupState.Sent, FollowupState.Idle.reconcile(FollowupDelivery.Sent))
        assertEquals(FollowupState.Sent, FollowupState.Failed.reconcile(FollowupDelivery.Sent))
        assertEquals(
            FollowupState.Rejected,
            FollowupState.Sent.reconcile(FollowupDelivery.Rejected),
        )
        assertEquals(
            FollowupState.Rejected,
            FollowupState.Rejected.reconcile(FollowupDelivery.Sent),
        )
        assertEquals(
            FollowupState.Revoked,
            FollowupState.Revoked.reconcile(FollowupDelivery.Sent),
        )
        assertTrue(FollowupState.Idle.canSend)
        assertTrue(FollowupState.Failed.canSend)
        assertFalse(FollowupState.Sending.canSend)
        assertFalse(FollowupState.Sent.canSend)
    }

    @Test
    fun observeEntryIsolatesSiblingUpdatesAndReconcilesHistory() = runTest {
        val state = MutableStateFlow<Map<String, FollowupState>>(emptyMap())
        val emissions = mutableListOf<FollowupState>()
        val plain = state.observeEntry("first", FollowupState.Idle)
        val plainJob = backgroundScope.launch { plain.collect { emissions += it } }
        runCurrent()
        assertEquals(listOf(FollowupState.Idle), emissions)

        state.value = mapOf("second" to FollowupState.Sending)
        runCurrent()
        assertEquals(listOf(FollowupState.Idle), emissions)

        state.value = mapOf("first" to FollowupState.Sent, "second" to FollowupState.Failed)
        runCurrent()
        assertEquals(listOf(FollowupState.Idle, FollowupState.Sent), emissions)
        plainJob.cancel()

        val history = MutableStateFlow(ConversationUiState())
        val reconciled = mutableListOf<FollowupState>()
        val actionId = "11111111-1111-4111-8111-111111111111"
        val withHistory =
            state.observeEntry("first", FollowupState.Idle, history) { entry, snapshot ->
                entry.reconcile(snapshot?.transcript?.inputReceipts?.get(actionId))
            }
        val reconciledJob = backgroundScope.launch { withHistory.collect { reconciled += it } }
        runCurrent()
        assertEquals(listOf(FollowupState.Sent), reconciled)

        state.value = state.value + ("second" to FollowupState.Sent)
        history.value = historyWithInput(thread, "other-event", FollowupDelivery.Rejected)
        runCurrent()
        assertEquals(listOf(FollowupState.Sent), reconciled)

        history.value = historyWithInput(thread, actionId, FollowupDelivery.Revoked)
        runCurrent()
        assertEquals(listOf(FollowupState.Sent, FollowupState.Revoked), reconciled)
        reconciledJob.cancel()
    }

    private val questionForm =
        elicitationFixtureRequest(
            """"name":{"type":"string","title":"Display name"}""",
            """"name"""",
        )
    private val fieldless = elicitationFixtureRequest()

    private inner class ElicitationStatusEnv(
        private val scope: TestScope,
        val api: RecordingChatComposerService,
        val model: ElicitationActionModel,
        val history: MutableStateFlow<ConversationUiState>,
        val sessionFailures: List<ApiFailure>,
    ) {
        fun runCurrent() = scope.runCurrent()

        suspend fun card(r: ElicitationActionRequest = questionForm) = model.observe(r).first()
    }

    private fun runWithElicitationModel(block: suspend ElicitationStatusEnv.() -> Unit) {
        val api = RecordingChatComposerService()
        val history = MutableStateFlow(ConversationUiState())
        val sessionFailures = mutableListOf<ApiFailure>()
        runActionCardModelTest(
            key = "elicitation-status",
            build = { scope ->
                ConversationActionCardStores(
                    elicitationActions =
                        ElicitationActionModel(
                            composer = api,
                            history = history,
                            onAccepted = {},
                            onSessionFailure = { sessionFailures += it },
                            scope = scope,
                        ),
                )
            },
        ) { cards ->
            ElicitationStatusEnv(
                    this,
                    api,
                    checkNotNull(cards.elicitationActions),
                    history,
                    sessionFailures,
                )
                .block()
        }
    }

    @Test
    fun nonMemberCardChecksInputStatusOnActivateAndUnlocksWhenPending() = runWithElicitationModel {
        val gate = CompletableDeferred<InputObservation>()
        api.observe = { _, _ -> gate.await() }

        model.activate(questionForm)
        runCurrent()
        val loading = card()
        assertEquals(ElicitationReadStatus.Loading, loading.readStatus)
        assertTrue(loading.isCheckingStatus)
        assertFalse(model.open(questionForm))

        gate.complete(InputObservation(questionForm.threadId, questionForm.requestId, null))
        runCurrent()
        val pending = card()
        assertEquals(ElicitationReadStatus.Pending, pending.readStatus)
        assertFalse(pending.isCheckingStatus)
        assertTrue(model.open(questionForm))
        assertEquals(1, api.observations.size)
    }

    @Test
    fun observeInputSettledDispositionsLockCardAndCloseOpenEditor() = runWithElicitationModel {
        for ((disposition, expected) in
            listOf(
                TextDisposition.Consumed to FollowupState.Sent,
                TextDisposition.Rejected to FollowupState.Rejected,
                TextDisposition.Revoked to FollowupState.Revoked,
            )) {
            val request =
                questionForm.copy(
                    requestId =
                        when (disposition) {
                            TextDisposition.Consumed -> "11111111-1111-4111-8111-111111111111"
                            TextDisposition.Rejected -> "22222222-2222-4222-8222-222222222222"
                            else -> "33333333-3333-4333-8333-333333333333"
                        },
                )
            api.observe = { threadId, eventId -> InputObservation(threadId, eventId, disposition) }
            model.activate(request)
            runCurrent()
            val state = card(request)
            assertEquals(expected, state.entry)
            assertEquals(ElicitationReadStatus.Pending, state.readStatus)
            assertNull(state.editor)
            assertFalse(model.open(request))
        }
    }

    @Test
    fun observeInput404MarksCardUnavailableClosesEditorAndRecoversOnResync() =
        runWithElicitationModel {
            model.activate(questionForm)
            runCurrent()
            assertTrue(model.open(questionForm))

            api.observe = { _, _ -> throw ApiFailure.Http(404, null, null, null) }
            model.onChatChanges(ChatChanges(resync = true))
            runCurrent()
            val unavailable = card()
            assertTrue(unavailable.isUnavailable)
            assertEquals(ElicitationReadStatus.Unavailable, unavailable.readStatus)
            assertNull(unavailable.editor)
            assertFalse(model.open(questionForm))

            api.observe = { threadId, eventId -> InputObservation(threadId, eventId, null) }
            model.onChatChanges(ChatChanges(resync = true))
            runCurrent()
            assertEquals(ElicitationReadStatus.Pending, card().readStatus)
            assertFalse(card().isUnavailable)

            // A transcript receipt takes precedence over a prior 404 Unavailable state.
            api.observe = { _, _ -> throw ApiFailure.Http(404, null, null, null) }
            model.onChatChanges(ChatChanges(resync = true))
            runCurrent()
            assertTrue(card().isUnavailable)
            history.value = historyWithInput(questionForm.threadId, questionForm.requestId)
            val settled = card()
            assertFalse(settled.isUnavailable)
            assertEquals(FollowupState.Sent, settled.entry)
            assertEquals(ElicitationReadStatus.Pending, settled.readStatus)
        }

    @Test
    fun observeInputTransientErrorSetsLoadFailedKeepsControlsInteractiveAndCancelsReadOnSubmit() =
        runWithElicitationModel {
            api.observe = { _, _ -> throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0) }
            model.activate(questionForm)
            runCurrent()
            assertEquals(3, api.observations.size)
            assertEquals(ElicitationReadStatus.LoadFailed, card().readStatus)
            assertTrue(model.open(questionForm))
            model.edit(questionForm, "name", JsonPrimitive("Ada"))

            val readStarted = CompletableDeferred<Unit>()
            val readBlocked = CompletableDeferred<InputObservation>()
            api.observe = { _, _ ->
                readStarted.complete(Unit)
                readBlocked.await()
            }
            model.onChatChanges(ChatChanges(resync = true))
            runCurrent()
            assertTrue(readStarted.isCompleted)

            // Submitting while a resync status read is in flight cancels the read and writes
            // cleanly.
            model.submit(questionForm)
            runCurrent()
            val settled = card()
            assertEquals(FollowupState.Sent, settled.entry)
            assertEquals(ElicitationReadStatus.Pending, settled.readStatus)
            assertEquals(1, api.writes.size)
        }

    @Test
    fun observeInputSessionFailureForwardsWithoutUnlockingControls() = runWithElicitationModel {
        api.observe = { _, _ -> throw ApiFailure.Http(401, null, null, null) }
        model.activate(questionForm)
        runCurrent()
        assertEquals(1, sessionFailures.size)
        assertEquals(ElicitationReadStatus.Loading, card().readStatus)
        assertFalse(model.open(questionForm))
    }

    @Test
    fun submitAndDeclineEmitTwoPartQuestionAnswerDocumentWhileCancelAndFieldlessUsePlainText() =
        runWithElicitationModel {
            model.activate(questionForm)
            runCurrent()
            assertTrue(model.open(questionForm))
            model.edit(questionForm, "name", JsonPrimitive("Ada"))
            model.submit(
                questionForm,
                labels = ChatQuestionAnswerLabels(yes = "是", no = "否", skipped = "已跳过"),
            )
            runCurrent()

            val acceptWrite = api.writes.single()
            assertTrue(
                acceptWrite.prompt
                    .orEmpty()
                    .contains(""""action":"accept","content":{"name":"Ada"}"""),
            )
            val acceptParts = checkNotNull(acceptWrite.userMessage).parts
            assertEquals(2, acceptParts.size)
            val info = acceptParts[0] as SendRequestVariant1UserMessagePartsItemVariant7
            val text = acceptParts[1] as SendRequestVariant1UserMessagePartsItemVariant1
            assertTrue(info.text.startsWith(QuestionAnswerContextPrefix))
            assertEquals("Display name\nAda", text.text)

            val declineForm = questionForm.copy(requestId = "33333333-3333-4333-8333-333333333333")
            model.activate(declineForm)
            runCurrent()
            model.decline(
                declineForm,
                labels = ChatQuestionAnswerLabels(yes = "是", no = "否", skipped = "已跳过"),
            )
            runCurrent()
            val declineWrite = api.writes.last()
            assertTrue(declineWrite.prompt.orEmpty().contains(""""action":"decline"}"""))
            val declineParts = checkNotNull(declineWrite.userMessage).parts
            assertEquals(2, declineParts.size)
            val declineInfo = declineParts[0] as SendRequestVariant1UserMessagePartsItemVariant7
            val declineText = declineParts[1] as SendRequestVariant1UserMessagePartsItemVariant1
            assertTrue(declineInfo.text.startsWith(QuestionAnswerContextPrefix))
            assertEquals("Display name\n已跳过", declineText.text)

            val cancelForm = questionForm.copy(requestId = "44444444-4444-4444-8444-444444444444")
            model.activate(cancelForm)
            runCurrent()
            model.cancelRequest(cancelForm)
            runCurrent()
            val cancelParts = checkNotNull(api.writes.last().userMessage).parts
            assertEquals(1, cancelParts.size)
            assertTrue(cancelParts.single() is SendRequestVariant1UserMessagePartsItemVariant1)

            val plainFieldless = fieldless.copy(requestId = "55555555-5555-4555-8555-555555555555")
            model.activate(plainFieldless)
            runCurrent()
            model.submit(plainFieldless)
            runCurrent()
            val fieldlessParts = checkNotNull(api.writes.last().userMessage).parts
            assertEquals(1, fieldlessParts.size)
            assertTrue(fieldlessParts.single() is SendRequestVariant1UserMessagePartsItemVariant1)
        }

    @Test
    fun keepsUncertainResetAndCancelsOffscreenReadImmediately() = runTest {
        val loading = ConversationWorkspaceRequest.Reset("visible-account", "visible-op")
        val readStarted = CompletableDeferred<Unit>()
        val holdRead = CompletableDeferred<ModelAccountSubscription>()
        var cancelled = false
        val blockingService =
            object : CodexResetService {
                override suspend fun subscription(accountId: String): ModelAccountSubscription {
                    readStarted.complete(Unit)
                    return try {
                        holdRead.await()
                    } finally {
                        cancelled = true
                    }
                }

                override suspend fun resetSubscription(
                    accountId: String,
                    idempotencyKey: String,
                ): SubscriptionResetResult = error("unused")
            }
        withCodexResetModel(blockingService) { model ->
            model.activate(loading)
            runCurrent()
            readStarted.await()
            assertEquals(Phase.Reading, model.state.value[loading]?.phase)
            model.deactivate(loading)
            runCurrent()
            assertEquals(true, cancelled)
            assertEquals(null, model.state.value[loading])
        }

        val uncertain = ConversationWorkspaceRequest.Reset("subscription", "operation")
        val service =
            object : CodexResetService {
                override suspend fun subscription(accountId: String) =
                    codexSubscription(accountId, "$accountId@example.test")

                override suspend fun resetSubscription(
                    accountId: String,
                    idempotencyKey: String,
                ): Nothing = throw ApiFailure.Http(503, null, null, null)
            }
        withCodexResetModel(service) { model ->
            model.activate(uncertain)
            runCurrent()
            val account = requireNotNull(model.state.value[uncertain]?.account)
            model.reset(uncertain, account)
            runCurrent()
            assertEquals(Phase.RetryApply, model.state.value[uncertain]?.phase)
            model.deactivate(uncertain)
            assertEquals(Phase.RetryApply, model.state.value[uncertain]?.phase)
        }
    }

    @Test
    fun cancelledReadFailureDoesNotClobberReactivatedRead() = runTest {
        val request = ConversationWorkspaceRequest.Reset("cancel-account", "cancel-op")
        var calls = 0
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val releaseSecond = CompletableDeferred<Unit>()
        val service =
            object : CodexResetService {
                override suspend fun subscription(accountId: String): ModelAccountSubscription {
                    if (++calls == 1) {
                        firstStarted.complete(Unit)
                        withContext(NonCancellable) {
                            releaseFirst.await()
                            throw ApiFailure.Http(400, null, null, null)
                        }
                    } else {
                        secondStarted.complete(Unit)
                        releaseSecond.await()
                        return codexSubscription(accountId, "fresh@example.com")
                    }
                }

                override suspend fun resetSubscription(
                    accountId: String,
                    idempotencyKey: String,
                ): SubscriptionResetResult = error("unused")
            }
        withCodexResetModel(service) { model ->
            try {
                model.activate(request)
                runCurrent()
                firstStarted.await()

                model.deactivate(request)
                runCurrent()
                assertEquals(null, model.state.value[request])

                model.activate(request)
                runCurrent()
                secondStarted.await()
                assertEquals(Phase.Reading, model.state.value[request]?.phase)

                releaseFirst.complete(Unit)
                runCurrent()
                assertEquals(Phase.Reading, model.state.value[request]?.phase)

                releaseSecond.complete(Unit)
                runCurrent()
                assertEquals(Phase.Ready, model.state.value[request]?.phase)
                assertEquals("fresh@example.com", model.state.value[request]?.account?.accountEmail)
            } finally {
                releaseFirst.complete(Unit)
                releaseSecond.complete(Unit)
            }
        }
    }

    private fun codexSubscription(accountId: String, email: String) =
        ModelAccountSubscription(
            id = accountId,
            type = ModelAccountType.CODEX_OAUTH_TOKEN,
            framework = ModelAccountFramework.CODEX,
            accountEmail = email,
            createdAt = "2026-12-07T00:00:00Z",
            updatedAt = "2026-12-07T00:00:00Z",
            needsReconnect = false,
            lastRefreshErrorCode = null,
            subscriptionResetSupported = true,
            subscriptionResetCredits = 1,
        )

    private suspend fun TestScope.withCodexResetModel(
        service: CodexResetService,
        block: suspend (CodexResetModel) -> Unit,
    ) =
        withActionCardModels(
            build = { scope ->
                ConversationActionCardStores(
                    codexResets =
                        CodexResetModel(service = service, onFailure = { throw it }, scope = scope),
                )
            },
        ) { cards ->
            block(checkNotNull(cards.codexResets))
        }
}
