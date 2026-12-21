package ai.okou.android.chat

import ai.okou.android.ConnectorApiFixture
import ai.okou.android.TestChatComposerService
import ai.okou.android.api.generated.*
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.chat.BrowserUserActionFieldKind as FieldKind
import ai.okou.android.chat.BrowserUserActionInputType as InputType
import ai.okou.android.chat.BrowserUserActionState as ActionState
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.PermissionDuration
import ai.okou.android.remotedevices.RemoteDeviceDuration
import ai.okou.android.settings.ModelAccountFramework
import ai.okou.android.settings.ModelAccountSubscription
import ai.okou.android.settings.ModelAccountType
import ai.okou.android.settings.SubscriptionResetResult
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationActionCardsTest {
    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val deviceId = "11111111-1111-4111-8111-111111111111"
    private val actionId = "22222222-2222-4222-8222-222222222222"
    private val browserId = "33333333-3333-4333-8333-333333333333"

    @Test
    fun chatChangesRoutesTargetedFlagsToMatchingVisibleStoresOnly() = runCardsTest { harness ->
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 8)
        var featureSwitchReads = 0
        val switches = harness.switches {
            featureSwitchReads++
            setOf("mailBatchSend")
        }
        var remoteReads = 0
        var codexReads = 0
        var browserAuthReads = 0
        var handoffReads = 0
        var mailReads = 0

        val remoteService =
            object : RemoteDeviceActionService {
                override suspend fun remoteDeviceDirectory(): RemoteDeviceDirectorySnapshot {
                    remoteReads++
                    return RemoteDeviceDirectorySnapshot(
                        listOf(
                            RemoteDeviceDirectoryEntry(
                                deviceId,
                                "Desktop",
                                false,
                                null,
                            ),
                        ),
                    )
                }

                override suspend fun approveRemoteConnection(
                    threadId: String,
                    deviceId: String,
                ): ApprovedRemoteDevice = error("Unexpected grant")

                override suspend fun approveRemoteDeviceService(
                    deviceId: String,
                    target: RemoteDeviceAccessTarget,
                    threadId: String,
                    duration: RemoteDeviceDuration,
                    batch: ai.okou.android.chat.RemoteDeviceRequest?,
                ) = error("Unexpected service grant")
            }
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
            mailDraftService(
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
                            batchEnabled = { true },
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
        mail.mountSwitches()
        mail.observeSwitches()
        runCurrent()

        fun readCounts() =
            listOf(
                remoteReads,
                codexReads,
                browserAuthReads,
                handoffReads,
                mailReads,
                featureSwitchReads,
            )
        suspend fun expectChange(change: ChatChanges, vararg expected: Int) {
            changes.emit(change)
            runCurrent()
            assertEquals(expected.toList(), readCounts())
        }

        assertEquals(listOf(1, 1, 1, 1, 1, 1), readCounts())
        // Targeted invalidations refresh only matching visible stores.
        expectChange(ChatChanges(remoteDevices = true), 2, 1, 1, 1, 1, 1)
        expectChange(ChatChanges(runModels = true), 2, 2, 1, 1, 1, 1)
        expectChange(ChatChanges(wallet = true), 2, 2, 1, 2, 1, 1)
        expectChange(ChatChanges(mailDraftIds = setOf(firstMailId)), 2, 2, 1, 2, 2, 1)
        // Resync fans out to all visible card stores, including browser authorizations.
        expectChange(ChatChanges(resync = true), 3, 3, 2, 3, 3, 2)
    }

    @Test
    fun oneEditorRemainsOpenUntilTheConversationChangesOrNavigationDismissesIt() =
        runCardsTest(timeout = 5.seconds) { harness ->
            withBrowserAndElicitation(harness) { cards, browserModel, elicitationModel ->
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
                object : RemoteDeviceActionService {
                    override suspend fun remoteDeviceDirectory() =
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

                    override suspend fun approveRemoteConnection(
                        threadId: String,
                        deviceId: String,
                    ) = error("Unexpected connection approval")

                    override suspend fun approveRemoteDeviceService(
                        deviceId: String,
                        target: RemoteDeviceAccessTarget,
                        threadId: String,
                        duration: RemoteDeviceDuration,
                        batch: RemoteDeviceRequest?,
                    ) = error("Unexpected service approval")
                }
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
                                batchEnabled = { true },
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
        runCardsTest(timeout = 5.seconds) { harness ->
            ConnectorApiFixture().use { connectorApi ->
                val connectorModel =
                    harness.own(
                        "connectors",
                        ConnectorModel(
                            connectorApi.service,
                            authorized = { true },
                            snapshotClock = TimeSource.Monotonic,
                            sessionFailure = { throw it },
                        ),
                    )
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
                                    TestChatComposerService(),
                                    overlay,
                                    {},
                                    { throw it },
                                    scope = scope,
                                ),
                            mailDrafts =
                                mailDraftModel(
                                    mailDraftService(get = { draft }),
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
                connectorCards.openAuthorization(authId, ready.getValue(authId).account)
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
        }

    @Test
    fun clearingViewModelStoreCancelsSharedScopeAndClearsStatefulStores() =
        runCardsTest(timeout = 5.seconds) { harness ->
            val composer = ElicitationTestComposer().apply { send = { awaitCancellation() } }
            withBrowserAndElicitation(harness, composer) { cards, browserModel, elicitationModel ->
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
                withContext(NonCancellable) { ownerJob.join() }

                assertTrue(ownerJob.isCancelled)
                assertEquals(FollowupState.Idle, elicitationModel.observe(request).first().entry)
                assertNull(elicitationModel.observe(request).first().editor)
                assertNull(browserModel.observe(browserInputRequest).first())
            }
        }

    @Test
    fun directStoresFactoryDispatchesChatChangesWhenOtherSlotsAreNull() = runCardsTest { harness ->
        val scope =
            harness.trackScope(
                CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)),
            )
        var reads = 0
        val codex = CodexResetModel(codexResetService { reads++ }, { throw it }, scope = scope)
        val cards = harness.cards(ConversationActionCardStores(codexResets = codex))

        codex.activate(ConversationWorkspaceRequest.Reset("account-1", "op-1"))
        runCurrent()
        assertEquals(1, reads)

        cards.onChatChanges(ChatChanges(runModels = true))
        runCurrent()
        assertEquals(2, reads)
        cards.dismissOverlays()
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
            assertTrue(overlays.show(ConversationAuthorizationOwner.MailDraft))
            assertTrue(cards.activeOverlay === ConversationAuthorizationOwner.MailDraft)
            assertTrue(cards.isMailReviewActive(mailReview))
            assertTrue(overlays.close(ConversationAuthorizationOwner.MailDraft, returnFocus = true))
            assertTrue(cards.activeOverlay === mailReview)
            assertTrue(
                cards.overlayState.value.focusReturnTarget ===
                    ConversationAuthorizationOwner.MailDraft,
            )

            assertTrue(cards.closeMailReview(mailReview))
            assertNull(cards.activeOverlay)
            assertFalse(cards.isMailReviewActive(mailReview))

            // dismissOverlays clears stacked MailDraft and suspendedMailReview together.
            assertTrue(cards.showMailReview(mailReview))
            assertTrue(overlays.show(ConversationAuthorizationOwner.MailDraft))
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
    fun mailReviewOverlayTracksBatchSwitchPendingAndClearsBatchReviewOnClose() =
        runCardsTest { harness ->
            val overlays = ConversationCardOverlaySlot()
            val switches = harness.switches()
            val drafts =
                mapOf(firstMailId to mailDraft("First"), secondMailId to mailDraft("Second"))
            val mailService =
                mailDraftService(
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
                    awaitBatchSwitch = true,
                )
            assertTrue(cards.showMailReview(batchReview))
            assertTrue(cards.overlayState.value.mailBatchSwitchPending)
            assertTrue(cards.overlayState.value.activeMailReview === batchReview)

            cards.clearMailBatchSwitchPending(batchReview)
            assertFalse(cards.overlayState.value.mailBatchSwitchPending)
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

    private suspend fun withBrowserAndElicitation(
        harness: CardsHarness,
        composer: ElicitationTestComposer = ElicitationTestComposer(),
        block:
            suspend (
                ConversationActionCards,
                BrowserUserActionModel,
                ElicitationActionModel,
            ) -> Unit,
    ) {
        BrowserUserActionFixture().use { browserApi ->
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

    private fun runCardsTest(
        timeout: Duration? = null,
        block: suspend TestScope.(CardsHarness) -> Unit,
    ) {
        val body: suspend TestScope.() -> Unit = {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val harness = CardsHarness(this)
            try {
                block(harness)
            } finally {
                harness.close()
                Dispatchers.resetMain()
            }
        }
        if (timeout != null) runTest(timeout = timeout, testBody = body)
        else runTest(testBody = body)
    }

    private class CardsHarness(private val scope: TestScope) {
        val store = ViewModelStore()
        private val jobs = mutableListOf<Job>()
        private val extraScopes = mutableListOf<CoroutineScope>()

        fun <T : ViewModel> own(key: String, model: T, trackJob: Boolean = true): T {
            store.put(key, model)
            if (trackJob) jobs += checkNotNull(model.viewModelScope.coroutineContext[Job])
            return model
        }

        fun switches(onRead: () -> Set<String> = { setOf("mailBatchSend") }) =
            own("switches", WorkspaceFeatureSwitches(onRead), trackJob = false)

        fun cards(
            changes: Flow<ChatChanges> = emptyFlow(),
            overlays: ConversationCardOverlaySlot = ConversationCardOverlaySlot(),
            build: (CoroutineScope) -> ConversationActionCardStores,
        ) = own("cards", ConversationActionCards.forTesting(changes, overlays, build))

        fun cards(
            stores: ConversationActionCardStores,
            overlays: ConversationCardOverlaySlot = ConversationCardOverlaySlot(),
        ) = own("cards", ConversationActionCards.forTesting(stores, overlays = overlays))

        fun trackScope(coroutineScope: CoroutineScope): CoroutineScope = coroutineScope.also {
            extraScopes += it
        }

        suspend fun close() {
            extraScopes.forEach { it.cancel() }
            store.clear()
            scope.runCurrent()
            withContext(NonCancellable) { jobs.joinAll() }
        }
    }

    private fun mailDraftService(
        get: suspend (String) -> MailDraft,
        getBatch: suspend (String) -> MailDraftBatch = { error("Unexpected batch") },
        reviewBatch: (String) -> Flow<MailReviewItem> = { error("Unexpected batch review") },
    ): MailDraftService =
        object : MailDraftService {
            override suspend fun get(id: String) = get(id)

            override suspend fun getBatch(id: String) = getBatch(id)

            override fun reviewBatch(id: String) = reviewBatch(id)

            override suspend fun sendReviewed(
                id: String,
                messageId: String,
                answer: GmailAnswer?,
            ): Nothing = error("Unexpected Gmail review")

            override suspend fun send(id: String): MailDraft = error("Unexpected send")

            override suspend fun sendBatch(ids: List<String>): MailDraftBatchSendResponse =
                error("Unexpected sendBatch")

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
