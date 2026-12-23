package ai.okou.android.chat

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import ai.okou.android.CONNECTOR_GMAIL_ACCOUNT
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.RecordingChatComposerService
import ai.okou.android.TestChatComposerService
import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.cancelAndJoinFixtureJobs
import ai.okou.android.chat.BrowserUserActionFieldKind as FieldKind
import ai.okou.android.chat.BrowserUserActionInputType as InputType
import ai.okou.android.chat.BrowserUserActionState as ActionState
import ai.okou.android.connectors.ConnectorAuthorization
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.connectors.PermissionDuration
import ai.okou.android.joinFixtureJobs
import ai.okou.android.remotedevices.RemoteDeviceDuration
import ai.okou.android.settings.ModelAccountFramework
import ai.okou.android.settings.ModelAccountSubscription
import ai.okou.android.settings.ModelAccountType
import ai.okou.android.settings.SubscriptionResetResult
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationActionCardsTest {
    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val otherThreadId = "01a24a49-3810-796a-a869-67ff8a19c3ff"
    private val deviceId = "11111111-1111-4111-8111-111111111111"
    private val actionId = "22222222-2222-4222-8222-222222222222"
    private val browserId = "33333333-3333-4333-8333-333333333333"

    @Test
    fun chatChangesRoutesTargetedFlagsToMatchingVisibleStoresOnly() = runCardsTest { harness ->
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 8)
        val switches = harness.switches()
        var remoteReads = 0
        var codexReads = 0
        var browserAuthReads = 0
        var handoffReads = 0
        var mailReads = 0

        val remoteService =
            testRemoteDeviceService(
                directory = {
                    remoteReads++
                    RemoteDeviceDirectorySnapshot(
                        listOf(RemoteDeviceDirectoryEntry(deviceId, "Desktop", false, null)),
                    )
                },
            )
        val codexService = codexResetService { codexReads++ }
        val browserAuthService =
            object : BrowserAuthorizationService {
                override suspend fun browserRequest(token: String): BrowserAuthorizationSnapshot {
                    browserAuthReads++
                    return BrowserAuthorizationSnapshot(
                        id = browserId,
                        chatThreadId = threadId,
                        expiresAt = "2026-12-08T01:00:00Z",
                        completedAt = null,
                        cloudBrowserEnabled = false,
                    )
                }

                override suspend fun allowBrowser(token: String) = error("Unexpected allow")
            }
        val mailService =
            testMailDraftService(
                get = {
                    mailReads++
                    mailDraft()
                },
            )
        val cards =
            harness.cards(changes) { scope ->
                ConversationActionCardStores(
                    remoteDeviceActions =
                        RemoteDeviceActionModel(
                            remoteService,
                            ChatActionContinuation(TestChatComposerService()),
                            scope,
                            onContinuationAccepted = {},
                            onSessionFailure = { throw it },
                        ),
                    codexResets = CodexResetModel(codexService, { throw it }, scope = scope),
                    browserAuthorizations =
                        BrowserAuthorizationModel(
                            browserAuthService,
                            ChatActionContinuation(TestChatComposerService()),
                            {},
                            { throw it },
                            scope = scope,
                        ),
                    conversationHandoffs =
                        ConversationHandoffModel(
                            read = {
                                handoffReads++
                                HandoffResult(HandoffStatus.Open)
                            },
                            composer = TestChatComposerService(),
                            onAccepted = {},
                            onFailure = { throw it },
                            scope = scope,
                        ),
                    mailDrafts = mailDraftModel(mailService, switches, scope),
                )
            }

        checkNotNull(cards.remoteDeviceActions)
            .activate(RemoteDeviceRequest(threadId, deviceId, actionId, "Check build", null))
        checkNotNull(cards.codexResets)
            .activate(ConversationWorkspaceRequest.Reset("account-1", "op-1"))
        checkNotNull(cards.browserAuthorizations)
            .activate(BrowserAuthorizationTarget("browser-token", threadId, null))
        checkNotNull(cards.conversationHandoffs)
            .activate(
                ConversationHandoff.Spend(
                    "https://app.link.com/activity/approve/example?signature=a%2Bb_",
                    threadId,
                ),
            )
        val mail = checkNotNull(cards.mailDrafts)
        mail.activate(listOf(firstMailId))
        runCurrent()

        fun readCounts() =
            listOf(
                remoteReads,
                codexReads,
                browserAuthReads,
                handoffReads,
                mailReads,
            )
        suspend fun expectChange(change: ChatChanges, vararg expected: Int) {
            changes.emit(change)
            runCurrent()
            assertEquals(expected.toList(), readCounts())
        }

        assertEquals(listOf(1, 1, 1, 1, 1), readCounts())
        // Targeted invalidations refresh only matching visible stores.
        expectChange(ChatChanges(remoteDevices = true), 2, 1, 1, 1, 1)
        expectChange(ChatChanges(runModels = true), 2, 2, 1, 1, 1)
        expectChange(ChatChanges(wallet = true), 2, 2, 1, 2, 1)
        expectChange(ChatChanges(mailDraftIds = setOf(firstMailId)), 2, 2, 1, 2, 2)
        // Resync fans out to all visible card stores, including browser authorizations.
        expectChange(ChatChanges(resync = true), 3, 3, 2, 3, 3)
    }

    @Test
    fun oneEditorRemainsOpenUntilTheConversationChangesOrNavigationDismissesIt() =
        runCardsWithFixture(::BrowserUserActionFixture) { api, harness ->
            withBrowserAndElicitation(api, harness) { cards, browserModel, elicitationModel ->
                browserModel.activate(browserInputRequest)
                val _ =
                    browserModel.observe(browserInputRequest).first {
                        it != null && it.operation == null && it.action != null
                    }
                cards.onConversationChanged(browserInputRequest.threadId)
                val browser = ConversationCardOverlay.Browser(browserInputRequest)
                assertTrue(cards.showOverlay(browser))
                assertFalse(cards.showOverlay(ConversationCardOverlay.Browser(browserInputRequest)))
                val _ = browserModel.observe(browserInputRequest).first { it?.editor?.form != null }

                val form =
                    elicitationFixtureRequest(
                        """"name":{"type":"string","title":"Display name"}""",
                        """"name"""",
                    )
                elicitationModel.activate(form)
                runCurrent()
                val review = ConversationCardOverlay.Form(form)
                assertFalse(cards.showOverlay(review))
                assertNull(elicitationModel.currentCard(form).editor)
                cards.onConversationChanged(browserInputRequest.threadId)
                assertNotNull(browserModel.currentEntry(browserInputRequest)?.editor)
                cards.onConversationChanged("another-thread")
                assertNull(browserModel.currentEntry(browserInputRequest)?.editor)
                assertTrue(cards.showOverlay(review))
                assertFalse(cards.closeOverlay(browser))
                assertNotNull(elicitationModel.observe(form).first().editor)

                cards.dismissOverlays()
                assertNull(browserModel.observe(browserInputRequest).first()?.editor)
                assertNull(elicitationModel.observe(form).first().editor)
            }
        }

    @Test
    fun remoteBatchOverlayEnforcesExclusivityAndClearsChosenDurationOnClose() =
        runCardsTest(timeout = 5.seconds) { harness ->
            val deviceId = "22222222-2222-4222-8222-222222222222"
            val item =
                RemoteBatchItem(
                    deviceId = deviceId,
                    service = RemoteDeviceService.CONTROL,
                    reason = "Build project",
                    operations = listOf(RemoteDeviceService.EXEC),
                )
            val batchRequest =
                RemoteDeviceRequest(
                    threadId = threadId,
                    deviceId = deviceId,
                    actionId = "batch-1",
                    reason = item.reason,
                    callbackPrompt = "Continue",
                    service = item.service,
                    batch = RemoteBatch("[]", listOf(item)),
                )
            val service =
                testRemoteDeviceService(
                    directory = {
                        RemoteDeviceDirectorySnapshot(
                            listOf(
                                RemoteDeviceDirectoryEntry(
                                    id = deviceId,
                                    displayName = "Build Mac",
                                    accessAllowed = false,
                                    batchAccess = true,
                                    services =
                                        listOf(
                                            RemoteDeviceServicePolicy(
                                                RemoteDevicePolicyService.EXEC,
                                                RemoteDevicePolicyAction.ASK,
                                                null,
                                            ),
                                        ),
                                ),
                            ),
                        )
                    },
                )
            val overlays = ConversationCardOverlaySlot()
            val cards =
                harness.cards(overlays = overlays) { scope ->
                    ConversationActionCardStores(
                        remoteDeviceActions =
                            RemoteDeviceActionModel(
                                service,
                                ChatActionContinuation(TestChatComposerService()),
                                scope,
                                {},
                                { throw it },
                            ),
                    )
                }
            val remote = checkNotNull(cards.remoteDeviceActions)
            remote.activate(batchRequest)
            runCurrent()

            val target = ConversationCardOverlay.RemoteBatch(batchRequest)
            assertTrue(cards.showOverlay(target))
            assertFalse(cards.showOverlay(ConversationCardOverlay.RemoteBatch(batchRequest)))
            assertFalse(
                cards.showMailReview(
                    ConversationCardOverlay.MailReview(MailReviewLink.Single(firstMailId)),
                ),
            )

            remote.selectDuration(batchRequest, RemoteDeviceDuration.HOURS_24)
            assertEquals(
                RemoteDeviceDuration.HOURS_24,
                remote.currentState(batchRequest).selectedDuration,
            )

            assertTrue(cards.closeOverlay(target))
            assertEquals(
                RemoteDeviceDuration.HOUR_1,
                remote.currentState(batchRequest).selectedDuration,
            )

            assertTrue(cards.showOverlay(target))
            remote.selectDuration(batchRequest, RemoteDeviceDuration.DAYS_7)
            cards.dismissOverlays()
            assertNull(cards.activeOverlay)
            assertEquals(
                RemoteDeviceDuration.HOUR_1,
                remote.currentState(batchRequest).selectedDuration,
            )
        }

    @Test
    fun dismissOverlaysHidesConnectorAuthorizationAndMailReconnect() =
        runCardsWithFixture(::ConnectorApiFixture) { connectorApi, harness ->
            val connectorModel = harness.connectorModel("connectors", connectorApi)
            val overlays = ConversationCardOverlaySlot()
            val overlay = ConversationConnectorAuthorization(connectorModel, overlays)
            val switches = harness.switches()
            val draft = mailDraft()
            val cards =
                harness.cards(overlays = overlays) { scope ->
                    ConversationActionCardStores(
                        connectors =
                            ConnectorCardStores(
                                connectorApi.service,
                                ChatActionContinuation(TestChatComposerService()),
                                overlay,
                                {},
                                { throw it },
                                scope = scope,
                            ),
                        mailDrafts =
                            mailDraftModel(
                                testMailDraftService(get = { draft }),
                                switches,
                                scope,
                                overlay,
                            ),
                    )
                }

            val connectorCards = checkNotNull(cards.connectors?.authorization)
            val authId = "auth-card"
            connectorCards.activate(
                authId,
                ConnectorConversationRequest(
                    threadId,
                    null,
                    ConnectorConversationAction.Authorize("gmail", null),
                ),
            )
            val ready =
                connectorCards.entries.first { it[authId]?.phase == ConnectorCardPhase.Ready }
            val permissionReview =
                ConversationCardOverlay.Permissions(
                    "permission-card",
                    ConnectorConversationRequest(
                        threadId,
                        null,
                        ConnectorConversationAction.Permissions(
                            listOf(Permission("github", "repo:read")),
                            allow = true,
                            duration = PermissionDuration.Day,
                            batch = false,
                        ),
                    ),
                )
            assertTrue(cards.showOverlay(permissionReview))
            assertFalse(
                overlay.tryAcquire(ConversationAuthorizationOwner.ConnectorCard, "gmail"),
            )
            assertTrue(cards.closeOverlay(permissionReview))
            connectorCards.openAuthorization(authId, ready.getValue(authId))
            val _ = connectorCards.authorizing.first { it?.entryId == authId }
            assertFalse(cards.showOverlay(permissionReview))

            cards.dismissOverlays()
            assertNull(connectorCards.authorizing.value)

            val mailDrafts = checkNotNull(cards.mailDrafts)
            mailDrafts.activate(listOf(firstMailId))
            val _ = mailDrafts.state.first { it[firstMailId]?.draft == draft }
            mailDrafts.openReconnect(firstMailId, draft)
            assertNotNull(mailDrafts.reconnect.value)
            assertFalse(cards.showOverlay(permissionReview))

            cards.dismissOverlays()
            assertNull(mailDrafts.reconnect.value)
        }

    @Test
    fun clearingViewModelStoreCancelsSharedScopeAndClearsStatefulStores() =
        runCardsWithFixture(::BrowserUserActionFixture) { api, harness ->
            val composer = RecordingChatComposerService(send = { awaitCancellation() })
            withBrowserAndElicitation(api, harness, composer) {
                cards,
                browserModel,
                elicitationModel ->
                val ownerJob = checkNotNull(cards.viewModelScope.coroutineContext[Job])

                browserModel.activate(browserInputRequest)
                val _ = browserModel.observe(browserInputRequest).first { it?.action != null }

                val request = elicitationFixtureRequest()
                elicitationModel.activate(request)
                runCurrent()
                elicitationModel.submit(request)
                runCurrent()
                assertEquals(FollowupState.Sending, elicitationModel.observe(request).first().entry)

                harness.store.clear()
                runCurrent()
                joinFixtureJobs(listOf(ownerJob))

                assertTrue(ownerJob.isCancelled)
                assertEquals(FollowupState.Idle, elicitationModel.observe(request).first().entry)
                assertNull(elicitationModel.observe(request).first().editor)
                assertNull(browserModel.observe(browserInputRequest).first())
            }
        }

    @Test
    fun mailReviewBlocksOtherOverlaysAllowsMailDraftStackingAndRestoresOnClose() =
        runCardsTest { harness ->
            val overlays = ConversationCardOverlaySlot()
            val cards = harness.cards(ConversationActionCardStores(), overlays = overlays)

            val mailReview = ConversationCardOverlay.MailReview(MailReviewLink.Single(firstMailId))
            assertTrue(cards.showMailReview(mailReview))
            assertTrue(cards.isMailReviewActive(mailReview))
            assertFalse(cards.showOverlay(ConversationCardOverlay.RecoveryReset("reset-1")))

            // MailDraft reconnect may stack over MailReview and restores it when closed.
            assertTrue(overlays.show(ConversationCardOverlay.MailAuthorization))
            assertTrue(cards.activeOverlay === ConversationCardOverlay.MailAuthorization)
            assertTrue(cards.isMailReviewActive(mailReview))
            assertTrue(
                overlays.close(ConversationCardOverlay.MailAuthorization, returnFocus = true),
            )
            assertTrue(cards.activeOverlay === mailReview)
            assertTrue(
                cards.overlayState.value.focusReturnTarget ===
                    ConversationCardOverlay.MailAuthorization,
            )

            assertTrue(cards.closeMailReview(mailReview))
            assertNull(cards.activeOverlay)
            assertFalse(cards.isMailReviewActive(mailReview))

            // dismissOverlays clears stacked MailDraft and suspendedMailReview together.
            assertTrue(cards.showMailReview(mailReview))
            assertTrue(overlays.show(ConversationCardOverlay.MailAuthorization))
            cards.dismissOverlays()
            assertNull(cards.activeOverlay)
            assertNull(cards.overlayState.value.suspendedMailReview)
            assertNull(cards.overlayState.value.focusReturnTarget)
            assertFalse(cards.isMailReviewActive(mailReview))

            val recoveryReset = ConversationCardOverlay.RecoveryReset("reset-1")
            assertTrue(cards.showOverlay(recoveryReset))
            assertFalse(cards.showMailReview(mailReview))
            assertTrue(cards.closeOverlay(recoveryReset))
            assertNull(cards.activeOverlay)
            assertTrue(cards.overlayState.value.focusReturnTarget === recoveryReset)
        }

    @Test
    fun mailReviewOverlayClearsBatchReviewOnClose() = runCardsTest { harness ->
        val overlays = ConversationCardOverlaySlot()
        val switches = harness.switches()
        val drafts = mapOf(firstMailId to mailDraft("First"), secondMailId to mailDraft("Second"))
        val mailService =
            testMailDraftService(
                get = drafts::getValue,
                getBatch = { mailBatch(drafts) },
                reviewBatch = {
                    flow {
                        for ((id, draft) in drafts) {
                            emit(MailReviewItem(id, draft.toReviewDraft()))
                        }
                    }
                },
            )
        val cards =
            harness.cards(overlays = overlays) { scope ->
                ConversationActionCardStores(
                    mailDrafts = mailDraftModel(mailService, switches, scope),
                )
            }

        val mailDrafts = checkNotNull(cards.mailDrafts)
        val batchReview =
            ConversationCardOverlay.MailReview(
                MailReviewLink.Batch(mailBatchId),
            )
        assertTrue(cards.showMailReview(batchReview))
        assertTrue(cards.overlayState.value.activeMailReview === batchReview)

        mailDrafts.activateBatch(mailBatchId, reviewing = true)
        runCurrent()
        mailDrafts.setBatchFilter(mailBatchId, MailBatchFilter.Drafts)
        mailDrafts.toggleBatchSelection(mailBatchId, firstMailId, checked = true)
        assertEquals(
            setOf(firstMailId),
            mailDrafts.batchReviews.value[mailBatchId]?.selectedIds,
        )

        assertTrue(cards.closeMailReview(batchReview))
        assertNull(cards.overlayState.value.activeMailReview)
        assertNull(mailDrafts.batchReviews.value[mailBatchId])
    }

    @Test
    fun hiddenNonDismissibleConnectorAuthBlocksMailReconnectUntilReleased() =
        runCardsWithFixture(::ConnectorApiFixture) { fixture, harness ->
            val sharedConnector = harness.connectorModel("shared", fixture)
            val directory = harness.connectorModel("directory", fixture)
            val overlay = harness.connectorAuthorization(sharedConnector)
            val connectorModel = harness.connectorAuthStore(fixture, overlay)
            val draft = reconnectDraft()
            val mailModel = harness.mailModel(draft, overlay)

            directory.setOpen(true)
            directory.select(ConnectorTarget.Builtin(CONNECTOR_CALENDAR))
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
                connectorModel.observe(cardId, request).first {
                    it.entry?.phase == ConnectorCardPhase.Ready
                }
            mailModel.activate(listOf("draft-1"))
            mailModel.state.first { it["draft-1"]?.draft == draft }

            connectorModel.openAuthorization(cardId, ready.entry)
            connectorModel.authorizing.first { it?.presented == true }
            val checkStarted = CompletableDeferred<Unit>()
            sharedConnector.startAndHoldGmailVerification(fixture) {
                fixture.selectDefaultAccount(CONNECTOR_GMAIL_ACCOUNT)
                checkStarted.complete(Unit)
                connectorModel.hideAuthorizationForNavigation()
                assertEquals(false, connectorModel.authorizing.value?.presented)
                assertEquals(ConversationAuthorizationOwner.ConnectorCard, overlay.owner.value)
                assertTrue(mailModel.isOverlayOccupiedByOtherOwner())

                mailModel.openReconnect("draft-1", draft)
                assertNull(mailModel.reconnect.value)
                assertEquals("gmail", sharedConnector.uiState.value.slug)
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
        }

    @Test
    fun returningToConnectedCardReopensPendingVerificationBeforeSending() =
        runCardsWithFixture(::ConnectorApiFixture) { fixture, harness ->
            val connector = harness.connectorModel("shared", fixture)
            val overlay = harness.connectorAuthorization(connector)
            val composer =
                RecordingChatComposerService(
                    send = { throw ApiFailure.Http(503, null, null, null) },
                )
            val model = harness.connectorAuthStore(fixture, overlay, composer = composer)
            val id = "30000000-0000-4000-8000-000000000031"
            val request =
                ConnectorConversationRequest(
                    threadId,
                    "Continue",
                    ConnectorConversationAction.Authorize("gmail", null),
                )
            model.activate(id, request)
            val ready = model.entries.awaitConnectorPhase(id, ConnectorCardPhase.Ready)
            assertTrue(model.openAuthorization(id, ready))
            connector.startGmailAuthorization()
            fixture.authorizeGmail()
            fixture.selectDefaultAccount(CONNECTOR_GMAIL_ACCOUNT)
            val gate = CountDownLatch(1)
            fixture.oauthCompletionReplyGate = gate
            try {
                connector.checkAuthorization()
                connector.uiState.first { it.action?.busy == true }
                model.hideAuthorizationForNavigation()
                assertEquals(false, model.authorizing.value?.presented)
                model.deactivate(id)
                model.activate(id, request)
                val refreshed = model.entries.awaitConnectorPhase(id, ConnectorCardPhase.Ready)
                assertTrue(refreshed.account?.connected == true)
                assertFalse(model.currentCard(id).reuseAccount)
                assertTrue(model.openAuthorization(id, refreshed))
                assertTrue(model.authorizing.value?.presented == true)
                runCurrent()
                assertTrue(composer.writes.isEmpty())
            } finally {
                gate.countDown()
            }
            model.authorizing.first { it == null }
            model.entries.awaitConnectorFollowup(id, FollowupState.Failed)
            runCurrent()
            assertEquals(listOf(id), composer.writes.map { it.clientEventId })
            assertNull(overlay.owner.value)
        }

    @Test
    fun verifiedAuthorizationSendsOneFollowupDuringACardRefresh() =
        verifyWhileRefreshing(CONNECTOR_GMAIL_ACCOUNT)

    @Test
    fun verificationFinishingBeforeRefreshCannotApproveAnotherDefault() =
        verifyWhileRefreshing("10000000-0000-4000-8000-000000000099")

    @Test fun verifiedAccountWithoutADefaultRequiresConnection() = verifyWhileRefreshing(null)

    private fun verifyWhileRefreshing(defaultId: String?) =
        runCardsWithFixture(::ConnectorApiFixture) { fixture, harness ->
            val connector = harness.connectorModel("shared", fixture)
            val overlay = harness.connectorAuthorization(connector)
            val composer = RecordingChatComposerService()
            val model = harness.connectorAuthStore(fixture, overlay, composer = composer)
            val id = "30000000-0000-4000-8000-000000000024"
            val request =
                ConnectorConversationRequest(
                    threadId,
                    "Continue",
                    ConnectorConversationAction.Authorize("gmail", null),
                )
            model.activate(id, request)
            val ready = model.entries.awaitConnectorPhase(id, ConnectorCardPhase.Ready)
            assertTrue(model.openAuthorization(id, ready))
            val refresh = CountDownLatch(1)
            try {
                connector.startAndHoldGmailVerification(fixture) {
                    if (defaultId != null) {
                        if (defaultId != CONNECTOR_GMAIL_ACCOUNT)
                            fixture.addAccount("gmail", defaultId)
                        fixture.selectDefaultAccount(defaultId)
                    }
                    fixture.detailReplyGate = refresh
                    model.onChatChanges(ChatChanges(resync = true))
                    assertEquals(ConnectorCardPhase.Reading, model.currentEntry(id)?.phase)
                }
                model.authorizing.first { it == null }
                runCurrent()
                assertTrue(composer.writes.isEmpty())
            } finally {
                refresh.countDown()
            }
            if (defaultId == CONNECTOR_GMAIL_ACCOUNT) {
                model.entries.awaitConnectorFollowup(id, FollowupState.Sent)
                model.retryFollowup(id)
                runCurrent()
                assertEquals(id, composer.writes.single().clientEventId)
            } else {
                val current = model.entries.awaitConnectorPhase(id, ConnectorCardPhase.Ready)
                assertEquals(defaultId, current.account?.id)
                assertEquals(defaultId != null, model.currentCard(id).reuseAccount)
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
            val request =
                ConnectorConversationRequest(
                    threadId,
                    "Continue",
                    ConnectorConversationAction.Authorize("gmail", null),
                )
            model.activate(id, request)
            val ready = model.entries.awaitConnectorPhase(id, ConnectorCardPhase.Ready)
            assertTrue(model.openAuthorization(id, ready))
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
            val current =
                model.entries.awaitConnectorEntry(id) { it.phase != ConnectorCardPhase.Reading }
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
            val request =
                ConnectorConversationRequest(
                    threadId,
                    "Continue",
                    ConnectorConversationAction.Authorize("gmail", null),
                )
            model.activate(id, request)
            val ready = model.entries.awaitConnectorPhase(id, ConnectorCardPhase.Ready)
            assertTrue(model.openAuthorization(id, ready))
            connector.startAndHoldGmailVerification(fixture) {
                fixture.selectDefaultAccount(CONNECTOR_GMAIL_ACCOUNT)
                fixture.denyCatalogDetail = true
                model.onChatChanges(ChatChanges(resync = true))
                model.entries.awaitConnectorPhase(id, ConnectorCardPhase.Unavailable)
                if (restore) {
                    fixture.denyCatalogDetail = false
                    model.onChatChanges(ChatChanges(resync = true))
                }
            }

            model.authorizing.first { it == null }
            model.entries.awaitConnectorPhase(
                id,
                if (restore) ConnectorCardPhase.Ready else ConnectorCardPhase.Unavailable,
            )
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
            val request =
                ConnectorConversationRequest(
                    threadId,
                    "Continue",
                    ConnectorConversationAction.Authorize("gmail", null),
                )
            model.activate(id, request)
            val ready = model.entries.awaitConnectorPhase(id, ConnectorCardPhase.Ready)
            assertTrue(model.openAuthorization(id, ready))
            connector.startAndHoldGmailVerification(fixture) {
                history.value = historyWithInput(threadId, id, FollowupDelivery.Revoked)
                runCurrent()
                model.hideAuthorizationForNavigation()
                assertEquals(false, model.authorizing.value?.presented)
                model.deactivate(id)
                history.value = historyWithInput(otherThreadId, id)
                runCurrent()
            }

            // History can settle the card before the verification request returns.
            model.authorizing.first { it == null }
            val settled = model.entries.awaitConnectorPhase(id, ConnectorCardPhase.Applied)
            assertEquals(CONNECTOR_GMAIL_ACCOUNT, settled.verifiedConnectionId)
            assertEquals(FollowupState.Revoked, settled.followup)
            assertTrue(composer.writes.isEmpty())
            assertNull(model.authorizing.value)
            assertNull(overlay.owner.value)
        }

    @Test
    fun hiddenNonDismissibleMailReconnectBlocksConnectorCardUntilReleased() =
        runCardsWithFixture(::ConnectorApiFixture) { fixture, harness ->
            val sharedConnector = harness.connectorModel("shared", fixture)
            val overlay = harness.connectorAuthorization(sharedConnector)
            val connectorModel = harness.connectorAuthStore(fixture, overlay)
            val draft = reconnectDraft()
            val mailModel = harness.mailModel(draft, overlay)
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
                connectorModel.observe(cardId, request).first {
                    it.entry?.phase == ConnectorCardPhase.Ready
                }
            mailModel.activate(listOf("draft-1"))
            mailModel.state.first { it["draft-1"]?.draft == draft }

            mailModel.openReconnect("draft-1", draft)
            sharedConnector.startAndHoldGmailVerification(fixture) {
                mailModel.hideReconnect("draft-1")
                assertEquals(false, mailModel.reconnect.value?.presented)
                assertEquals(ConversationAuthorizationOwner.MailDraft, overlay.owner.value)
                assertFalse(connectorModel.currentCard(cardId).canOpenAuthorization)

                connectorModel.openAuthorization(cardId, ready.entry)
                assertNull(connectorModel.authorizing.value)
                assertEquals("gmail", sharedConnector.uiState.value.slug)
            }

            mailModel.reconnect.first { it == null }
            assertNull(overlay.owner.value)
            assertNull(sharedConnector.uiState.value.slug)
            assertTrue(
                connectorModel
                    .observe(cardId, request)
                    .first { it.canOpenAuthorization }
                    .canOpenAuthorization,
            )
            connectorModel.openAuthorization(cardId, ready.entry)
            connectorModel.authorizing.first { it?.presented == true }
            assertEquals(CONNECTOR_CALENDAR, sharedConnector.uiState.value.slug)
        }

    @Test
    fun connectorObserveReconcilesHistoryInModelAndIgnoresUnrelatedEntries() =
        runCardsWithFixture(::ConnectorApiFixture) { fixture, harness ->
            val auth = harness.connectorModel("auth", fixture)
            val history = MutableStateFlow(ConversationUiState())
            val overlay = harness.connectorAuthorization(auth)
            val model = harness.connectorAuthStore(fixture, overlay, history = history)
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
            model.observe(cardA, requestA).first { it.entry?.phase == ConnectorCardPhase.Ready }

            val emissions = mutableListOf<ConnectorAuthorizationCardStore.CardState>()
            val collector = launch { model.observe(cardA, requestA).collect { emissions += it } }
            runCurrent()
            val beforeUnrelated = emissions.size

            model.activate(cardB, requestB)
            model.observe(cardB, requestB).first { it.entry?.phase == ConnectorCardPhase.Ready }
            runCurrent()
            assertEquals(beforeUnrelated, emissions.size)

            history.value = historyWithInput(otherThreadId, cardA, FollowupDelivery.Revoked)
            runCurrent()
            assertEquals(beforeUnrelated, emissions.size)
            assertEquals(FollowupState.Idle, model.currentCard(cardA).entry?.followup)

            history.value = historyWithInput(threadId, cardA, FollowupDelivery.Revoked)
            val settled =
                model.observe(cardA, requestA).first { it.entry?.followup == FollowupState.Revoked }
            assertEquals(ConnectorCardPhase.Applied, settled.entry?.phase)
            assertEquals(FollowupState.Revoked, model.currentCard(cardA).entry?.followup)
            collector.cancel()
        }

    @Test
    fun bankingObserveReconcilesHistoryInModelAndIgnoresUnrelatedContinuations() =
        runCardsWithFixture(::BankingApiFixture) { api, harness ->
            api.status = bankingStatusFixture(granted = true)
            val history = MutableStateFlow(ConversationUiState())
            val model =
                checkNotNull(
                    harness
                        .cards(key = "banking") { scope ->
                            ConversationActionCardStores(
                                bankingActions =
                                    BankingActionModel(
                                        api.service,
                                        ChatActionContinuation(api.composer.service, history),
                                        {},
                                        { throw it },
                                        scope,
                                    ),
                            )
                        }
                        .bankingActions,
                )
            val keyA = BankingCardKey.forCard(bankingRequest, "msg-a", bankingBlock.originalUrl)
            val keyB = BankingCardKey.forCard(bankingRequest, "msg-b", bankingBlock.originalUrl)
            val keyC = BankingCardKey.forCard(bankingRequest, "msg-c", bankingBlock.originalUrl)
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
                historyWithInput(otherThreadId, keyA.clientEventId, FollowupDelivery.Rejected)
            runCurrent()
            assertEquals(baseline, emissions.size)
            assertEquals(FollowupState.Idle, model.currentCard(keyA, bankingRequest).followup)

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
            // Only workspace busy transitions reach card A; card B continuation updates do not.
            assertEquals(
                listOf(true, false),
                emissions.drop(baseline).map { it.workspace.busy },
            )
            assertTrue(
                emissions.all {
                    it.followup == FollowupState.Idle && it.workspace.continuations.isEmpty()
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

    @Test
    fun browserObserveReconcilesHistoryClearsReadFailedAndIgnoresUnrelatedEntries() =
        runCardsWithFixture(::BrowserUserActionFixture) { api, harness ->
            val action = browserInputResponse(state = ActionState.SUCCEEDED)
            api.response = action
            val history = MutableStateFlow(ConversationUiState())
            val model =
                checkNotNull(
                    harness
                        .cards(key = "browser") { scope ->
                            ConversationActionCardStores(
                                browserUserActions =
                                    BrowserUserActionModel(
                                        api.service,
                                        ChatActionContinuation(api.composer.service, history),
                                        {},
                                        { throw it },
                                        scope,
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
                    otherThreadId,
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
            val reconciled = model.observe(requestA).first { it?.followup == FollowupState.Revoked }
            assertNull(reconciled?.problem)
            assertEquals(FollowupState.Revoked, model.currentEntry(requestA)?.followup)
            assertNull(model.currentEntry(requestA)?.problem)
            model.continueRequest(requestA)
            runCurrent()
            assertTrue(api.composer.requests.none { it.method == "POST" })
            collector.cancel()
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
        try {
            checkAuthorization()
            uiState.first { it.action?.busy == true }
            duringVerification()
        } finally {
            verifyGate.countDown()
        }
    }

    private suspend fun withBrowserAndElicitation(
        browserApi: BrowserUserActionFixture,
        harness: CardsHarness,
        composer: RecordingChatComposerService = RecordingChatComposerService(),
        block:
            suspend (
                ConversationActionCards,
                BrowserUserActionModel,
                ElicitationActionModel,
            ) -> Unit,
    ) {
        browserApi.response =
            browserInputResponse(
                state = ActionState.PENDING,
                fields =
                    listOf(
                        browserInputField("password", FieldKind.PASSWORD, InputType.PASSWORD),
                    ),
            )
        val history = MutableStateFlow(ConversationUiState())
        val cards = harness.cards { scope ->
            ConversationActionCardStores(
                browserUserActions =
                    BrowserUserActionModel(
                        browserApi.service,
                        ChatActionContinuation(browserApi.composer.service),
                        {},
                        { throw it },
                        scope = scope,
                    ),
                elicitationActions =
                    ElicitationActionModel(composer, history, {}, { throw it }, scope = scope),
            )
        }
        block(
            cards,
            checkNotNull(cards.browserUserActions),
            checkNotNull(cards.elicitationActions),
        )
    }

    private fun mailDraftModel(
        service: MailDraftService,
        switches: WorkspaceFeatureSwitches,
        scope: CoroutineScope,
        overlay: ConversationConnectorAuthorization? = null,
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
    ) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val harness = CardsHarness(this)
        try {
            block(harness)
        } finally {
            try {
                harness.close()
            } finally {
                Dispatchers.resetMain()
            }
        }
    }

    private fun runCardsTest(
        timeout: Duration? = null,
        block: suspend TestScope.(CardsHarness) -> Unit,
    ) {
        val body: suspend TestScope.() -> Unit = { withCardsHarness(block) }
        if (timeout != null) runTest(timeout = timeout, testBody = body)
        else runTest(testBody = body)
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
            ConversationConnectorAuthorization(connector, connectorOverlays)

        fun connectorAuthStore(
            fixture: ConnectorApiFixture,
            overlay: ConversationConnectorAuthorization,
            history: MutableStateFlow<ConversationUiState>? = null,
            composer: TestChatComposerService = TestChatComposerService(),
        ): ConnectorAuthorizationCardStore =
            checkNotNull(
                cards(key = "connector", overlays = connectorOverlays) { scope ->
                        ConversationActionCardStores(
                            connectors =
                                ConnectorCardStores(
                                    fixture.service,
                                    ChatActionContinuation(composer, history),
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

        fun mailModel(
            draft: MailDraft,
            overlay: ConversationConnectorAuthorization,
        ): MailDraftModel {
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
        ) = own(key, ConversationActionCards.forTesting(changes, overlays, build))

        fun cards(
            stores: ConversationActionCardStores,
            overlays: ConversationCardOverlaySlot = ConversationCardOverlaySlot(),
        ) = own("cards", ConversationActionCards.forTesting(stores, overlays = overlays))

        suspend fun close() {
            try {
                store.clear()
                scope.runCurrent()
            } finally {
                cancelAndJoinFixtureJobs(jobs)
            }
        }
    }

    private fun codexResetService(onRead: () -> Unit): CodexResetService =
        object : CodexResetService {
            override suspend fun subscription(accountId: String) =
                ModelAccountSubscription(
                        id = accountId,
                        type = ModelAccountType.CODEX_OAUTH_TOKEN,
                        framework = ModelAccountFramework.CODEX,
                        accountEmail = "$accountId@example.test",
                        createdAt = "2026-12-07T00:00:00Z",
                        updatedAt = "2026-12-07T00:00:00Z",
                        needsReconnect = false,
                        lastRefreshErrorCode = null,
                        subscriptionResetSupported = true,
                        subscriptionResetCredits = 1,
                    )
                    .also { onRead() }

            override suspend fun resetSubscription(
                accountId: String,
                idempotencyKey: String,
            ): SubscriptionResetResult = error("Unexpected reset")
        }
}
