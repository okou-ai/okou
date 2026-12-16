package ai.okou.android.chat

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import ai.okou.android.CONNECTOR_GMAIL_ACCOUNT
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.TestChatComposerService
import ai.okou.android.api.generated.BrowserUserActionResponseState as ActionState
import ai.okou.android.api.generated.MailDraftBatch
import ai.okou.android.api.generated.MailDraftResponseMailDraftAccessStatus
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.connectors.ConnectorAuthorization
import ai.okou.android.connectors.ConnectorModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationConnectorAuthorizationTest {
    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"

    @Test
    fun hiddenNonDismissibleConnectorAuthBlocksMailReconnectUntilReleased() =
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture().use { fixture ->
                Dispatchers.setMain(StandardTestDispatcher(testScheduler))
                val store = TestStore()
                try {
                    val sharedConnector =
                        store.add(
                            "shared",
                            ConnectorModel(
                                fixture.service,
                                authorized = { true },
                                snapshotClock = TimeSource.Monotonic,
                                sessionFailure = { throw it },
                            ),
                        )
                    val directory =
                        store.add(
                            "directory",
                            ConnectorModel(
                                fixture.service,
                                authorized = { true },
                                snapshotClock = TimeSource.Monotonic,
                                sessionFailure = { throw it },
                            ),
                        )
                    val overlays = ConversationCardOverlaySlot()
                    val overlay = ConversationConnectorAuthorization(sharedConnector, overlays)
                    val connectorModel =
                        checkNotNull(
                            store
                                .addCards("connector", overlays = overlays) { scope ->
                                    ConversationActionCardStores(
                                        connectors =
                                            ConnectorCardStores(
                                                fixture.service,
                                                TestChatComposerService(),
                                                overlay,
                                                {},
                                                { throw it },
                                                scope,
                                            ),
                                    )
                                }
                                .connectors
                                ?.authorization,
                        )
                    val draft =
                        mailDraft()
                            .copy(
                                accessStatus = MailDraftResponseMailDraftAccessStatus.RECONNECT,
                                reconnectConnectionId = CONNECTOR_GMAIL_ACCOUNT,
                            )
                    val mailModel = store.mailModel(draft, overlay)

                    directory.setOpen(true)
                    directory.select(CONNECTOR_CALENDAR)
                    directory.uiState.first { it.slug == CONNECTOR_CALENDAR }

                    val cardId = "30000000-0000-4000-8000-000000000021"
                    val request =
                        ConnectorConversationRequest(
                            threadId,
                            null,
                            ConnectorConversationAction.Authorize("gmail", null),
                        )
                    connectorModel.activate(cardId, request)
                    val ready =
                        connectorModel.observe(cardId).first {
                            it.entry?.phase == ConnectorCardPhase.Ready
                        }
                    mailModel.activate(listOf("draft-1"))
                    mailModel.state.first { it["draft-1"]?.draft == draft }

                    connectorModel.openAuthorization(cardId, ready.entry?.account)
                    connectorModel.authorizing.first { it?.presented == true }
                    sharedConnector.uiState.first {
                        it.slug == "gmail" && it.detail.data != null && it.accounts.data != null
                    }
                    sharedConnector.startAuthorization(null, "oauth", emptyMap())
                    sharedConnector.uiState.first {
                        it.action?.authorization is ConnectorAuthorization.Browser
                    }
                    sharedConnector.openBrowser { true }
                    val verifyGate = CountDownLatch(1)
                    val checkStarted = CompletableDeferred<Unit>()
                    fixture.accountsReplyGate = verifyGate
                    try {
                        sharedConnector.checkAuthorization()
                        sharedConnector.uiState.first {
                            it.action?.canDismissConversationPanel == false
                        }
                        checkStarted.complete(Unit)
                        connectorModel.hideAuthorizationForNavigation()
                        assertEquals(false, connectorModel.authorizing.value?.presented)
                        assertEquals(
                            ConversationAuthorizationOwner.ConnectorCard,
                            overlay.owner.value,
                        )
                        assertTrue(mailModel.isOverlayOccupiedByOtherOwner())

                        mailModel.openReconnect("draft-1", draft)
                        assertNull(mailModel.reconnect.value)
                        assertEquals("gmail", sharedConnector.uiState.value.slug)

                        fixture.authorizeGmail()
                    } finally {
                        verifyGate.countDown()
                    }
                    checkStarted.await()

                    connectorModel.entries.first { it[cardId]?.phase == ConnectorCardPhase.Applied }
                    assertNull(connectorModel.authorizing.value)
                    assertNull(overlay.owner.value)
                    assertNull(sharedConnector.uiState.value.slug)
                    assertNull(sharedConnector.uiState.value.action)
                    assertFalse(mailModel.isOverlayOccupiedByOtherOwner())
                    assertEquals(CONNECTOR_CALENDAR, directory.uiState.value.slug)

                    mailModel.openReconnect("draft-1", draft)
                    assertNotNull(mailModel.reconnect.value)
                    assertEquals(ConversationAuthorizationOwner.MailDraft, overlay.owner.value)
                    assertEquals("gmail", sharedConnector.uiState.value.slug)
                } finally {
                    store.close()
                }
            }
        }

    @Test
    fun hiddenNonDismissibleMailReconnectBlocksConnectorCardUntilReleased() =
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture().use { fixture ->
                Dispatchers.setMain(StandardTestDispatcher(testScheduler))
                val store = TestStore()
                try {
                    val sharedConnector =
                        store.add(
                            "shared",
                            ConnectorModel(
                                fixture.service,
                                authorized = { true },
                                snapshotClock = TimeSource.Monotonic,
                                sessionFailure = { throw it },
                            ),
                        )
                    val overlays = ConversationCardOverlaySlot()
                    val overlay = ConversationConnectorAuthorization(sharedConnector, overlays)
                    val connectorModel =
                        checkNotNull(
                            store
                                .addCards("connector", overlays = overlays) { scope ->
                                    ConversationActionCardStores(
                                        connectors =
                                            ConnectorCardStores(
                                                fixture.service,
                                                TestChatComposerService(),
                                                overlay,
                                                {},
                                                { throw it },
                                                scope,
                                            ),
                                    )
                                }
                                .connectors
                                ?.authorization,
                        )
                    val draft =
                        mailDraft()
                            .copy(
                                accessStatus = MailDraftResponseMailDraftAccessStatus.RECONNECT,
                                reconnectConnectionId = CONNECTOR_GMAIL_ACCOUNT,
                            )
                    val mailModel = store.mailModel(draft, overlay)
                    val cardId = "30000000-0000-4000-8000-000000000022"
                    val request =
                        ConnectorConversationRequest(
                            threadId,
                            null,
                            ConnectorConversationAction.Authorize(
                                CONNECTOR_CALENDAR,
                                CONNECTOR_CALENDAR_SECONDARY,
                            ),
                        )
                    connectorModel.activate(cardId, request)
                    val ready =
                        connectorModel.observe(cardId).first {
                            it.entry?.phase == ConnectorCardPhase.Ready
                        }
                    mailModel.activate(listOf("draft-1"))
                    mailModel.state.first { it["draft-1"]?.draft == draft }

                    mailModel.openReconnect("draft-1", draft)
                    sharedConnector.uiState.first {
                        it.slug == "gmail" && it.detail.data != null && it.accounts.data != null
                    }
                    sharedConnector.startAuthorization(null, "oauth", emptyMap())
                    sharedConnector.uiState.first {
                        it.action?.authorization is ConnectorAuthorization.Browser
                    }
                    sharedConnector.openBrowser { true }
                    val verifyGate = CountDownLatch(1)
                    fixture.accountsReplyGate = verifyGate
                    try {
                        sharedConnector.checkAuthorization()
                        sharedConnector.uiState.first {
                            it.action?.canDismissConversationPanel == false
                        }
                        mailModel.hideReconnect("draft-1")
                        assertEquals(false, mailModel.reconnect.value?.presented)
                        assertEquals(ConversationAuthorizationOwner.MailDraft, overlay.owner.value)
                        assertFalse(connectorModel.currentCard(cardId).canOpenAuthorization)

                        connectorModel.openAuthorization(cardId, ready.entry?.account)
                        assertNull(connectorModel.authorizing.value)
                        assertEquals("gmail", sharedConnector.uiState.value.slug)

                        fixture.authorizeGmail()
                    } finally {
                        verifyGate.countDown()
                    }

                    mailModel.reconnect.first { it == null }
                    assertNull(overlay.owner.value)
                    assertNull(sharedConnector.uiState.value.slug)
                    assertTrue(
                        connectorModel
                            .observe(cardId)
                            .first { it.canOpenAuthorization }
                            .canOpenAuthorization,
                    )
                    connectorModel.openAuthorization(cardId, ready.entry?.account)
                    connectorModel.authorizing.first { it?.presented == true }
                    assertEquals(CONNECTOR_CALENDAR, sharedConnector.uiState.value.slug)
                } finally {
                    store.close()
                }
            }
        }

    @Test
    fun connectorObserveReconcilesHistoryInModelAndIgnoresUnrelatedEntries() =
        runTest(timeout = 5.seconds) {
            ConnectorApiFixture().use { fixture ->
                Dispatchers.setMain(StandardTestDispatcher(testScheduler))
                val store = TestStore()
                try {
                    val auth =
                        store.add(
                            "auth",
                            ConnectorModel(
                                fixture.service,
                                authorized = { true },
                                snapshotClock = TimeSource.Monotonic,
                                sessionFailure = { throw it },
                            ),
                        )
                    val composer = TestChatComposerService()
                    val history = MutableStateFlow(ConversationUiState())
                    val overlays = ConversationCardOverlaySlot()
                    val overlay = ConversationConnectorAuthorization(auth, overlays)
                    val model =
                        checkNotNull(
                            store
                                .addCards("connector", overlays = overlays) { scope ->
                                    ConversationActionCardStores(
                                        connectors =
                                            ConnectorCardStores(
                                                fixture.service,
                                                composer,
                                                overlay,
                                                {},
                                                { throw it },
                                                scope,
                                                history = history,
                                            ),
                                    )
                                }
                                .connectors
                                ?.authorization,
                        )
                    val cardA = "30000000-0000-4000-8000-000000000031"
                    val cardB = "30000000-0000-4000-8000-000000000032"
                    val requestA =
                        ConnectorConversationRequest(
                            threadId,
                            "Continue A",
                            ConnectorConversationAction.Authorize("gmail", null),
                        )
                    val requestB =
                        ConnectorConversationRequest(
                            threadId,
                            "Continue B",
                            ConnectorConversationAction.Authorize(CONNECTOR_CALENDAR, null),
                        )
                    model.activate(cardA, requestA)
                    model.observe(cardA).first {
                        it.entry?.phase == ConnectorCardPhase.Ready
                    }

                    val emissions = mutableListOf<ConnectorAuthorizationCardStore.CardState>()
                    val collector = launch { model.observe(cardA).collect { emissions += it } }
                    runCurrent()
                    val beforeUnrelated = emissions.size

                    model.activate(cardB, requestB)
                    model.observe(cardB).first {
                        it.entry?.phase == ConnectorCardPhase.Ready
                    }
                    runCurrent()
                    assertEquals(beforeUnrelated, emissions.size)

                    history.value =
                        historyWithInput(
                            "01a24a49-3810-796a-a869-67ff8a19c3ff",
                            cardA,
                            FollowupDelivery.Revoked,
                        )
                    runCurrent()
                    assertEquals(beforeUnrelated, emissions.size)
                    assertEquals(FollowupState.Idle, model.currentCard(cardA).entry?.followup)

                    history.value = historyWithInput(threadId, cardA, FollowupDelivery.Revoked)
                    val settled =
                        model.observe(cardA).first { it.entry?.followup == FollowupState.Revoked }
                    assertEquals(ConnectorCardPhase.Applied, settled.entry?.phase)
                    assertEquals(FollowupState.Revoked, model.currentCard(cardA).entry?.followup)
                    collector.cancel()
                } finally {
                    store.close()
                }
            }
        }

    @Test
    fun bankingObserveReconcilesHistoryInModelAndIgnoresUnrelatedContinuations() =
        runTest(timeout = 5.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val store = TestStore()
            try {
                BankingApiFixture().use { api ->
                    api.status = bankingStatusFixture(granted = true)
                    val history = MutableStateFlow(ConversationUiState())
                    val model =
                        checkNotNull(
                            store
                                .addCards("banking") { scope ->
                                    ConversationActionCardStores(
                                        bankingActions =
                                            BankingActionModel(
                                                api.service,
                                                api.composer.service,
                                                {},
                                                { throw it },
                                                scope,
                                                history = history,
                                            ),
                                    )
                                }
                                .bankingActions,
                        )
                    val keyA =
                        BankingCardKey.forCard(bankingRequest, "msg-a", bankingBlock.originalUrl)
                    val keyB =
                        BankingCardKey.forCard(bankingRequest, "msg-b", bankingBlock.originalUrl)
                    val keyC =
                        BankingCardKey.forCard(bankingRequest, "msg-c", bankingBlock.originalUrl)
                    model.activate(keyA)
                    model.activate(keyB)
                    model.observe(keyA, bankingRequest).first { !it.workspace.reading }

                    val emissions = mutableListOf<BankingCardState>()
                    val collector = launch {
                        model.observe(keyA, bankingRequest).collect { emissions += it }
                    }
                    runCurrent()
                    val baseline = emissions.size

                    history.value =
                        historyWithInput(
                            "01a24a49-3810-796a-a869-67ff8a19c3ff",
                            keyA.clientEventId,
                            FollowupDelivery.Rejected,
                        )
                    runCurrent()
                    assertEquals(baseline, emissions.size)
                    assertEquals(
                        FollowupState.Idle,
                        model.currentCard(keyA, bankingRequest).followup,
                    )

                    history.value =
                        historyWithInput(
                            bankingRequest.threadId,
                            keyC.clientEventId,
                            FollowupDelivery.Sent,
                        )
                    runCurrent()
                    assertEquals(baseline, emissions.size)

                    model.continueRequest(keyB, bankingRequest)
                    model.observe(keyB, bankingRequest).first { it.followup == FollowupState.Sent }
                    runCurrent()
                    // Only workspace busy transitions reach card A; card B continuation updates do
                    // not.
                    assertEquals(
                        listOf(true, false),
                        emissions.drop(baseline).map { it.workspace.busy },
                    )
                    assertTrue(
                        emissions.all {
                            it.followup == FollowupState.Idle &&
                                it.workspace.continuations.isEmpty()
                        },
                    )

                    history.value =
                        historyWithInput(
                            bankingRequest.threadId,
                            keyA.clientEventId,
                            FollowupDelivery.Rejected,
                        )
                    val reconciled =
                        model.observe(keyA, bankingRequest).first {
                            it.followup == FollowupState.Rejected
                        }
                    assertEquals(FollowupState.Rejected, reconciled.followup)
                    model.continueRequest(keyA, bankingRequest)
                    runCurrent()
                    assertEquals(1, api.composer.requests.count { it.method == "POST" })
                    collector.cancel()
                }
            } finally {
                store.close()
            }
        }

    @Test
    fun browserObserveReconcilesHistoryClearsReadFailedAndIgnoresUnrelatedEntries() =
        runTest(timeout = 5.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val store = TestStore()
            try {
                BrowserUserActionFixture().use { api ->
                    val action =
                        browserInputResponse(state = ActionState.SUCCEEDED)
                            .copy(callbackDelivered = true)
                    api.response = action
                    val history = MutableStateFlow(ConversationUiState())
                    val model =
                        checkNotNull(
                            store
                                .addCards("browser") { scope ->
                                    ConversationActionCardStores(
                                        browserUserActions =
                                            BrowserUserActionModel(
                                                api.service,
                                                api.composer.service,
                                                {},
                                                { throw it },
                                                scope,
                                                history = history,
                                            ),
                                    )
                                }
                                .browserUserActions,
                        )
                    val requestA = browserInputRequest
                    val requestB = browserInputRequest.copy(token = "other-token")
                    model.activate(requestA)
                    model.observe(requestA).first {
                        it != null && it.operation == null && it.action != null
                    }

                    api.readFailure = MockResponse().setResponseCode(422)
                    model.onChatChanges(ChatChanges(resync = true))
                    val failed =
                        model.observe(requestA).first {
                            it != null &&
                                it.operation == null &&
                                it.problem == BrowserActionProblem.ReadFailed
                        }
                    assertNotNull(failed)
                    api.readFailure = null

                    val emissions = mutableListOf<BrowserActionEntry?>()
                    val collector = launch { model.observe(requestA).collect { emissions += it } }
                    runCurrent()
                    val baseline = emissions.size

                    model.activate(requestB)
                    model.observe(requestB).first { it != null && it.operation == null }
                    runCurrent()
                    assertEquals(baseline, emissions.size)

                    history.value =
                        historyWithInput(
                            "01a24a49-3810-796a-a869-67ff8a19c3ff",
                            action.callbackIds.success.clientEventId,
                            FollowupDelivery.Revoked,
                        )
                    runCurrent()
                    assertEquals(baseline, emissions.size)
                    assertEquals(failed?.followup, model.currentEntry(requestA)?.followup)
                    assertEquals(
                        BrowserActionProblem.ReadFailed,
                        model.currentEntry(requestA)?.problem,
                    )

                    history.value =
                        historyWithInput(
                            requestA.threadId,
                            action.callbackIds.success.clientEventId,
                            FollowupDelivery.Revoked,
                        )
                    val reconciled =
                        model.observe(requestA).first { it?.followup == FollowupState.Revoked }
                    assertNull(reconciled?.problem)
                    assertEquals(FollowupState.Revoked, model.currentEntry(requestA)?.followup)
                    assertNull(model.currentEntry(requestA)?.problem)
                    model.continueRequest(requestA)
                    runCurrent()
                    assertTrue(api.composer.requests.none { it.method == "POST" })
                    collector.cancel()
                }
            } finally {
                store.close()
            }
        }

    private class TestStore {
        private val store = ViewModelStore()
        private val jobs = mutableListOf<Job>()

        fun <T : ViewModel> add(key: String, model: T): T {
            store.put(key, model)
            model.viewModelScope.coroutineContext[Job]?.let { jobs += it }
            return model
        }

        fun addCards(
            key: String,
            overlays: ConversationCardOverlaySlot = ConversationCardOverlaySlot(),
            build: (CoroutineScope) -> ConversationActionCardStores,
        ): ConversationActionCards =
            add(key, ConversationActionCards.forTesting(overlays = overlays, build = build))

        fun mailModel(
            draft: MailDraft,
            overlay: ConversationConnectorAuthorization,
        ): MailDraftModel {
            val service =
                object : MailDraftService {
                    override suspend fun get(id: String): MailDraft = draft

                    override suspend fun getBatch(id: String): MailDraftBatch =
                        error("Unexpected batch")

                    override suspend fun send(id: String): MailDraft = error("Unexpected send")

                    override suspend fun sendBatch(ids: List<String>) =
                        error("Unexpected batch send")

                    override suspend fun delete(id: String) = error("Unexpected delete")

                    override suspend fun part(id: String, partId: String, maxBytes: Long) =
                        error("Unexpected part")

                    override suspend fun downloadPart(
                        id: String,
                        partId: String,
                        file: File,
                        maxBytes: Long,
                    ) = error("Unexpected download")
                }
            val switches = add("switches", WorkspaceFeatureSwitches({ emptySet() }))
            return checkNotNull(
                addCards("mail", overlays = overlay.overlays) { scope ->
                        ConversationActionCardStores(
                            mailDrafts =
                                MailDraftModel(
                                    service,
                                    featureSwitches = switches,
                                    onSessionFailure = { throw AssertionError(it) },
                                    scope = scope,
                                    overlayAuthorization = overlay,
                                ),
                        )
                    }
                    .mailDrafts,
            )
        }

        suspend fun close() {
            store.clear()
            jobs.forEach { it.join() }
            Dispatchers.resetMain()
        }
    }
}
