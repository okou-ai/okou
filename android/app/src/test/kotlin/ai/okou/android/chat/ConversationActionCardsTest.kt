package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.chat.ConnectorConversationAction as CardAction
import ai.okou.android.chat.ConnectorConversationRequest as CardRequest
import ai.okou.android.chat.ConversationActionCards as Cards
import ai.okou.android.chat.ConversationConnectorAuthorization as Authorization
import ai.okou.android.chat.FollowupDelivery as Delivery
import ai.okou.android.connectors.*
import androidx.lifecycle.*
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import kotlin.time.*
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationActionCardsTest {
    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val otherThreadId = "01a24a49-3810-796a-a869-67ff8a19c3ff"

    private fun gmailRequest(prompt: String?) =
        CardRequest(threadId, prompt, CardAction.Authorize("gmail", null))

    private suspend fun ConnectorAuthorizationCardStore.openGmail(id: String): CardRequest {
        val request = gmailRequest("Continue")
        activate(id, request)
        val ready = entries.awaitConnectorPhase(id, Phase.Ready)
        assertTrue(openAuthorization(id, ready))
        return request
    }

    @Test
    fun verifiedAuthorizationSendsOneFollowupDuringACardRefresh() =
        verifyWhileRefreshing(CONNECTOR_GMAIL_ACCOUNT)

    @Test
    fun verificationFinishingBeforeRefreshCannotApproveAnotherDefault() =
        verifyWhileRefreshing("10000000-0000-4000-8000-000000000099")

    @Test fun verificationWithoutADefaultStopsBeforeContinuation() = verifyWhileRefreshing(null)

    private fun verifyWhileRefreshing(defaultId: String?) =
        runCardsWithFixture(::ConnectorApiFixture) { fixture, harness ->
            val connector = harness.connectorModel("shared", fixture)
            val overlay = harness.connectorAuthorization(connector)
            val composer = RecordingChatComposerService()
            val model = harness.connectorAuthStore(fixture, overlay, composer = composer)
            val id = "30000000-0000-4000-8000-000000000024"
            val _ = model.openGmail(id)
            val refresh = CountDownLatch(1)
            releaseLatches(refresh) {
                connector.startAndHoldGmailVerification(fixture) {
                    if (defaultId != null) {
                        if (defaultId != CONNECTOR_GMAIL_ACCOUNT)
                            fixture.addAccount("gmail", defaultId)
                        fixture.selectDefaultAccount(defaultId)
                    }
                    fixture.detailReplyGate = refresh
                    model.onChatChanges(ChatChanges(resync = true))
                    assertEquals(Phase.Reading, model.currentEntry(id)?.phase)
                }
                model.authorizing.first { it == null }
                runCurrent()
                assertTrue(composer.writes.isEmpty())
            }
            if (defaultId == CONNECTOR_GMAIL_ACCOUNT) {
                model.entries.awaitConnectorFollowup(id, FollowupState.Sent)
                runStep { model.retryFollowup(id) }
                assertEquals(id, composer.writes.single().clientEventId)
            } else if (defaultId == null) {
                model.entries.awaitConnectorPhase(id, Phase.ReadFailed)
                assertFalse(model.currentCard(id).reuseAccount)
                assertTrue(composer.writes.isEmpty())
            } else {
                val current = model.entries.awaitConnectorPhase(id, Phase.Ready)
                assertEquals(defaultId, current.account?.id)
                assertTrue(model.currentCard(id).reuseAccount)
                assertTrue(composer.writes.isEmpty())
            }
            assertNull(overlay.owner.value)
        }

    @Test
    fun gmailVerificationCannotContinueWithANewDefaultWithoutConfirmation() =
        runCardsWithFixture(::ConnectorApiFixture) { fixture, harness ->
            val connector = harness.connectorModel("shared", fixture)
            val overlay = harness.connectorAuthorization(connector)
            val composer = RecordingChatComposerService()
            val model = harness.connectorAuthStore(fixture, overlay, composer = composer)
            val id = "30000000-0000-4000-8000-000000000033"
            val other = "10000000-0000-4000-8000-000000000099"
            val request = model.openGmail(id)
            connector.startGmailAuthorization()
            fixture.authorizeGmail()
            fixture.addAccount("gmail", other, "Work")
            fixture.selectDefaultAccount(other)
            val gate = CountDownLatch(1)
            fixture.oauthCompletionReplyGate = gate
            val pending =
                try {
                    connector.checkAuthorization()
                    connector.uiState.first { it.action?.busy == true }
                    model.hideAuthorizationForNavigation()
                    model.onChatChanges(ChatChanges(connectorSlugs = setOf("gmail")))
                    model.observe(id, request).first { it.entry?.account?.id == other }
                } finally {
                    gate.countDown()
                }
            assertTrue(pending.canOpenAuthorization)
            assertFalse(pending.reuseAccount)

            model.authorizing.first { it == null }
            val current = model.entries.awaitConnectorEntry(id) { it.phase != Phase.Reading }
            runCurrent()
            assertTrue(composer.writes.isEmpty())
            assertNull(overlay.owner.value)
            assertEquals(other, current.account?.id)
            assertTrue(model.currentCard(id).reuseAccount)
            assertEquals(current, pending.entry)
            assertFalse(model.openAuthorization(id, pending.entry))
            runCurrent()
            assertTrue(composer.writes.isEmpty())

            repeat(2) { model.continueWithAccount(id, current) }
            model.entries.awaitConnectorFollowup(id, FollowupState.Sent)
            assertEquals(id, composer.writes.single().clientEventId)
        }

    @Test
    fun lateAuthorizationCannotRestoreACardAfterAccessLoss() =
        verifyAfterAccessLoss(restore = false)

    @Test
    fun accessRestoredBeforeVerificationFinishesStillRequiresConfirmation() =
        verifyAfterAccessLoss(restore = true)

    private fun verifyAfterAccessLoss(restore: Boolean) =
        runCardsWithFixture(::ConnectorApiFixture) { fixture, harness ->
            val connector = harness.connectorModel("shared", fixture)
            val overlay = harness.connectorAuthorization(connector)
            val composer = RecordingChatComposerService()
            val model = harness.connectorAuthStore(fixture, overlay, composer = composer)
            val id = "30000000-0000-4000-8000-000000000032"
            val _ = model.openGmail(id)
            connector.startAndHoldGmailVerification(fixture) {
                fixture.selectDefaultAccount(CONNECTOR_GMAIL_ACCOUNT)
                fixture.denyCatalogDetail = true
                model.onChatChanges(ChatChanges(resync = true))
                model.entries.awaitConnectorPhase(id, Phase.Unavailable)
                if (restore) {
                    fixture.denyCatalogDetail = false
                    model.onChatChanges(ChatChanges(resync = true))
                }
            }

            model.authorizing.first { it == null }
            model.entries.awaitConnectorPhase(id, if (restore) Phase.Ready else Phase.Unavailable)
            assertEquals(restore, model.currentCard(id).reuseAccount)
            assertTrue(composer.writes.isEmpty())
            assertNull(overlay.owner.value)
        }

    @Test
    fun hiddenAuthorizationKeepsTheOriginalChatsRevocationAfterNavigation() =
        runCardsWithFixture(::ConnectorApiFixture) { fixture, harness ->
            val connector = harness.connectorModel("shared", fixture)
            val overlay = harness.connectorAuthorization(connector)
            val history = MutableStateFlow(ConversationUiState())
            val composer = RecordingChatComposerService()
            val model = harness.connectorAuthStore(fixture, overlay, history, composer)
            val id = "30000000-0000-4000-8000-000000000023"
            val _ = model.openGmail(id)
            connector.startAndHoldGmailVerification(fixture) {
                runStep { history.value = historyWithInput(threadId, id, Delivery.Revoked) }
                model.hideAuthorizationForNavigation()
                assertEquals(false, model.authorizing.value?.presented)
                model.deactivate(id)
                runStep { history.value = historyWithInput(otherThreadId, id) }
            }

            // History can settle the card before the verification request returns.
            model.authorizing.first { it == null }
            val settled = model.entries.awaitConnectorPhase(id, Phase.Applied)
            assertEquals(CONNECTOR_GMAIL_ACCOUNT, settled.verifiedConnectionId)
            assertEquals(FollowupState.Revoked, settled.followup)
            assertTrue(composer.writes.isEmpty())
            assertAllNull(model.authorizing.value, overlay.owner.value)
        }

    private suspend fun ConnectorModel.startGmailAuthorization() {
        uiState.first { it.slug == "gmail" && it.detail.data != null && it.accounts.data != null }
        startAuthorization(null, "oauth", emptyMap())
        uiState.first { it.action?.authorization is ConnectorAuthorization.Browser }
        openBrowser { true }
    }

    private suspend fun ConnectorModel.startAndHoldGmailVerification(
        fixture: ConnectorApiFixture,
        duringVerification: suspend () -> Unit,
    ) {
        startGmailAuthorization()
        fixture.authorizeGmail()
        val verifyGate = CountDownLatch(1)
        fixture.accountsReplyGate = verifyGate
        releaseLatches(verifyGate) {
            checkAuthorization()
            uiState.first { it.action?.busy == true }
            duringVerification()
        }
    }

    private fun mailDraftModel(
        service: MailDraftService,
        switches: WorkspaceFeatureSwitches,
        scope: CoroutineScope,
        overlay: Authorization? = null,
    ) =
        MailDraftModel(
            service,
            switches,
            { throw it },
            scope,
            reconnectHost = overlay?.let(::ConversationMailReconnectHost),
        )

    private suspend fun TestScope.withCardsHarness(
        block: suspend TestScope.(CardsHarness) -> Unit,
    ) =
        withTestMain(StandardTestDispatcher(testScheduler)) {
            val harness = CardsHarness(this)
            try {
                block(harness)
            } finally {
                harness.close()
            }
        }

    private fun <F : Closeable> runCardsWithFixture(
        createFixture: () -> F,
        block: suspend TestScope.(F, CardsHarness) -> Unit,
    ) =
        runTest(timeout = 5.seconds) {
            createFixture().use { fixture ->
                withCardsHarness { harness -> block(fixture, harness) }
            }
        }

    private inner class CardsHarness(private val scope: TestScope) {
        val store = ViewModelStore()
        private val jobs = mutableListOf<Job>()

        private fun <T : ViewModel> own(key: String, model: T): T {
            store.put(key, model)
            jobs += model.viewModelScope.coroutineContext.job
            return model
        }

        fun switches() = own("switches", WorkspaceFeatureSwitches({ emptySet() }))

        fun connectorModel(key: String, fixture: ConnectorApiFixture): ConnectorModel =
            own(
                key,
                ConnectorModel(
                    fixture.service,
                    authorized = { true },
                    snapshotClock = TimeSource.Monotonic,
                    sessionFailure = { throw it },
                ),
            )

        private val connectorOverlays = ConversationCardOverlaySlot()

        fun connectorAuthorization(connector: ConnectorModel) =
            Authorization(connector, connectorOverlays)

        fun connectorAuthStore(
            fixture: ConnectorApiFixture,
            overlay: Authorization,
            history: MutableStateFlow<ConversationUiState>? = null,
            composer: TestChatComposerService = TestChatComposerService(),
        ): ConnectorAuthorizationCardStore =
            checkNotNull(
                cards(key = "connector", overlays = connectorOverlays) { scope ->
                        val connectorCardStores =
                            ConnectorCardStores(
                                fixture.service,
                                ChatActionContinuation(composer, history),
                                overlay,
                                {},
                                { throw it },
                                scope,
                            )
                        ConversationActionCardStores(connectors = connectorCardStores)
                    }
                    .connectors
                    ?.authorization,
            )

        fun mailModel(draft: MailDraft, overlay: Authorization): MailDraftModel {
            val switches = switches()
            return checkNotNull(
                cards(key = "mail", overlays = connectorOverlays) { scope ->
                        ConversationActionCardStores(
                            mailDrafts =
                                mailDraftModel(
                                    testMailDraftService(get = { draft }),
                                    switches,
                                    scope,
                                    overlay,
                                ),
                        )
                    }
                    .mailDrafts,
            )
        }

        fun cards(
            changes: Flow<ChatChanges> = emptyFlow(),
            overlays: ConversationCardOverlaySlot = ConversationCardOverlaySlot(),
            key: String = "cards",
            build: (CoroutineScope) -> ConversationActionCardStores,
        ) = own(key, Cards.forTesting(changes, overlays, build))

        fun cards(
            stores: ConversationActionCardStores,
            overlays: ConversationCardOverlaySlot = ConversationCardOverlaySlot(),
        ) = own("cards", Cards.forTesting(stores, overlays = overlays))

        suspend fun close() {
            try {
                store.clear()
                scope.runCurrent()
            } finally {
                cancelAndJoinFixtureJobs(jobs)
            }
        }
    }
}
