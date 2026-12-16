package ai.okou.android.chat

import ai.okou.android.ConnectorApiFixture
import ai.okou.android.TestChatComposerService
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RemoteDeviceAccessTarget
import ai.okou.android.api.generated.BrowserAuthorizationRequest
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemControlInputType as InputType
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemFieldKind as FieldKind
import ai.okou.android.api.generated.BrowserUserActionResponseState as ActionState
import ai.okou.android.api.generated.MailDraftBatch
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItem
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemFramework
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemType
import ai.okou.android.api.generated.RemoteDevice
import ai.okou.android.api.generated.RemoteDeviceDirectory
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItem
import ai.okou.android.api.generated.ResetSubscriptionResult
import ai.okou.android.api.generated.SendMailDraftsResponse
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.connectors.ConnectorModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationActionCardsTest {
    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val deviceId = "11111111-1111-4111-8111-111111111111"
    private val actionId = "22222222-2222-4222-8222-222222222222"
    private val browserId = "33333333-3333-4333-8333-333333333333"

    @Test
    fun chatChangesRoutesTargetedFlagsToMatchingVisibleStoresOnly() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        var ownerJob: Job? = null
        try {
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 8)
            var featureSwitchReads = 0
            val switches =
                WorkspaceFeatureSwitches({
                        featureSwitchReads++
                        setOf("mailBatchSend")
                    })
                    .also { store.put("switches", it) }

            var remoteReads = 0
            var codexReads = 0
            var browserAuthReads = 0
            var handoffReads = 0
            var mailReads = 0

            val remoteService =
                object : RemoteDeviceActionService {
                    override suspend fun remoteDeviceDirectory(): RemoteDeviceDirectory {
                        remoteReads++
                        return RemoteDeviceDirectory(
                            listOf(
                                RemoteDeviceDirectoryDevicesItem(
                                    deviceId,
                                    "Desktop",
                                    false,
                                    null,
                                    emptyList(),
                                ),
                            ),
                        )
                    }

                    override suspend fun approveRemoteConnection(
                        threadId: String,
                        deviceId: String,
                    ): RemoteDevice = error("Unexpected grant")

                    override suspend fun approveRemoteDeviceService(
                        deviceId: String,
                        target: RemoteDeviceAccessTarget,
                        threadId: String,
                    ) = error("Unexpected service grant")
                }
            val codexService =
                object : CodexResetService {
                    override suspend fun subscription(accountId: String) =
                        RecoverySubscriptionsSubscriptionsItem(
                                id = accountId,
                                type = RecoverySubscriptionsSubscriptionsItemType.CODEX_OAUTH_TOKEN,
                                framework = RecoverySubscriptionsSubscriptionsItemFramework.CODEX,
                                accountEmail = "$accountId@example.test",
                                createdAt = "2026-12-07T00:00:00Z",
                                updatedAt = "2026-12-07T00:00:00Z",
                                needsReconnect = false,
                                lastRefreshErrorCode = null,
                                subscriptionResetSupported = true,
                                subscriptionResetCredits = 1,
                            )
                            .also { codexReads++ }

                    override suspend fun resetSubscription(
                        accountId: String,
                        idempotencyKey: String,
                    ): ResetSubscriptionResult = error("Unexpected reset")
                }
            val browserAuthService =
                object : BrowserAuthorizationService {
                    override suspend fun browserRequest(
                        token: String,
                    ): BrowserAuthorizationRequest {
                        browserAuthReads++
                        return BrowserAuthorizationRequest(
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
                object : MailDraftService {
                    override suspend fun get(id: String): MailDraft {
                        mailReads++
                        return mailDraft()
                    }

                    override suspend fun getBatch(id: String): MailDraftBatch =
                        error("Unexpected batch")

                    override suspend fun send(id: String): MailDraft = error("Unexpected send")

                    override suspend fun sendBatch(ids: List<String>): SendMailDraftsResponse =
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

            val cards =
                ConversationActionCards.forTesting(changes) { scope ->
                    ConversationActionCardStores(
                        remoteDeviceActions =
                            RemoteDeviceActionModel(
                                remoteService,
                                TestChatComposerService(),
                                scope,
                                onContinuationAccepted = {},
                                onSessionFailure = { throw it },
                            ),
                        codexResets = CodexResetModel(codexService, { throw it }, scope = scope),
                        browserAuthorizations =
                            BrowserAuthorizationModel(
                                browserAuthService,
                                TestChatComposerService(),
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
                        mailDrafts =
                            MailDraftModel(
                                mailService,
                                featureSwitches = switches,
                                onSessionFailure = { throw it },
                                scope = scope,
                            ),
                    )
                }
            ownerJob = checkNotNull(cards.viewModelScope.coroutineContext[Job])
            store.put("cards", cards)

            val remoteReq = RemoteDeviceRequest(threadId, deviceId, actionId, "Check build", null)
            val codexReq = ConversationWorkspaceRequest.Reset("account-1", "op-1")
            val browserReq = ConversationWorkspaceRequest.Browser("browser-token", threadId, null)
            val handoffReq =
                ConversationHandoff.Spend(
                    "https://app.link.com/activity/approve/example?signature=a%2Bb_",
                    threadId,
                )

            checkNotNull(cards.remoteDeviceActions).activate(remoteReq)
            checkNotNull(cards.codexResets).activate(codexReq)
            checkNotNull(cards.browserAuthorizations).activate(browserReq)
            checkNotNull(cards.conversationHandoffs).activate(handoffReq)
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

            assertEquals(listOf(1, 1, 1, 1, 1, 1), readCounts())

            // Remote device invalidation refreshes only remote devices.
            changes.emit(ChatChanges(remoteDevices = true))
            runCurrent()
            assertEquals(listOf(2, 1, 1, 1, 1, 1), readCounts())

            // Model invalidation refreshes only Codex resets.
            changes.emit(ChatChanges(runModels = true))
            runCurrent()
            assertEquals(listOf(2, 2, 1, 1, 1, 1), readCounts())

            // Wallet invalidation refreshes only conversation handoffs.
            changes.emit(ChatChanges(wallet = true))
            runCurrent()
            assertEquals(listOf(2, 2, 1, 2, 1, 1), readCounts())

            // Mail draft invalidation refreshes only matching mail drafts.
            changes.emit(ChatChanges(mailDraftIds = setOf(firstMailId)))
            runCurrent()
            assertEquals(listOf(2, 2, 1, 2, 2, 1), readCounts())

            // Resync fans out to all visible card stores, including browser authorizations.
            changes.emit(ChatChanges(resync = true))
            runCurrent()
            assertEquals(listOf(3, 3, 2, 3, 3, 2), readCounts())
        } finally {
            store.clear()
            runCurrent()
            ownerJob?.join()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun oneEditorRemainsOpenUntilTheConversationChangesOrNavigationDismissesIt() =
        runTest(timeout = 5.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val store = ViewModelStore()
            var ownerJob: Job? = null
            try {
                BrowserUserActionFixture().use { browserApi ->
                    browserApi.response =
                        browserInputResponse(
                            state = ActionState.PENDING,
                            fields =
                                listOf(
                                    browserInputField(
                                        "password",
                                        FieldKind.PASSWORD,
                                        InputType.PASSWORD,
                                    ),
                                ),
                        )
                    val history = MutableStateFlow(ConversationUiState())
                    val cards = ConversationActionCards.forTesting { scope ->
                        ConversationActionCardStores(
                            browserUserActions =
                                BrowserUserActionModel(
                                    browserApi.service,
                                    browserApi.composer.service,
                                    {},
                                    { throw it },
                                    scope = scope,
                                ),
                            elicitationActions =
                                ElicitationActionModel(
                                    ElicitationTestComposer(),
                                    history,
                                    {},
                                    { throw it },
                                    scope = scope,
                                ),
                        )
                    }
                    ownerJob = checkNotNull(cards.viewModelScope.coroutineContext[Job])
                    store.put("cards", cards)

                    val browserModel = checkNotNull(cards.browserUserActions)
                    browserModel.activate(browserInputRequest)
                    browserModel.observe(browserInputRequest).first {
                        it != null && it.operation == null && it.action != null
                    }
                    cards.onConversationChanged(browserInputRequest.threadId)
                    val browser = ConversationCardOverlay.Browser(browserInputRequest)
                    assertTrue(cards.showOverlay(browser))
                    assertFalse(
                        cards.showOverlay(ConversationCardOverlay.Browser(browserInputRequest)),
                    )
                    browserModel.observe(browserInputRequest).first { it?.editor?.form != null }

                    val form =
                        elicitationFixtureRequest(
                            """"name":{"type":"string","title":"Display name"}""",
                            """"name"""",
                        )
                    val elicitationModel = checkNotNull(cards.elicitationActions)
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
            } finally {
                store.clear()
                runCurrent()
                withContext(NonCancellable) { ownerJob?.join() }
                Dispatchers.resetMain()
            }
        }

    @Test
    fun dismissOverlaysHidesConnectorAuthorizationAndMailReconnect() =
        runTest(timeout = 5.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val store = ViewModelStore()
            val jobs = mutableListOf<Job>()
            try {
                ConnectorApiFixture().use { connectorApi ->
                    val connectorModel =
                        ConnectorModel(
                                connectorApi.service,
                                authorized = { true },
                                snapshotClock = TimeSource.Monotonic,
                                sessionFailure = { throw it },
                            )
                            .also {
                                store.put("connectors", it)
                                jobs += checkNotNull(it.viewModelScope.coroutineContext[Job])
                            }
                    val overlays = ConversationCardOverlaySlot()
                    val overlay = ConversationConnectorAuthorization(connectorModel, overlays)
                    val switches =
                        WorkspaceFeatureSwitches({ setOf("mailBatchSend") }).also {
                            store.put("switches", it)
                        }
                    val draft = mailDraft()
                    val mailService =
                        object : MailDraftService {
                            override suspend fun get(id: String): MailDraft = draft

                            override suspend fun getBatch(id: String): MailDraftBatch =
                                error("Unexpected batch")

                            override suspend fun send(id: String): MailDraft =
                                error("Unexpected send")

                            override suspend fun sendBatch(
                                ids: List<String>,
                            ): SendMailDraftsResponse = error("Unexpected sendBatch")

                            override suspend fun delete(id: String) = error("Unexpected delete")

                            override suspend fun part(
                                id: String,
                                partId: String,
                                maxBytes: Long,
                            ) = error("Unexpected part")

                            override suspend fun downloadPart(
                                id: String,
                                partId: String,
                                file: File,
                                maxBytes: Long,
                            ) = error("Unexpected download")
                        }

                    val cards =
                        ConversationActionCards.forTesting(overlays = overlays) { scope ->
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
                                    MailDraftModel(
                                        mailService,
                                        featureSwitches = switches,
                                        onSessionFailure = { throw it },
                                        scope = scope,
                                        overlayAuthorization = overlay,
                                    ),
                            )
                        }
                    store.put("cards", cards)
                    jobs += checkNotNull(cards.viewModelScope.coroutineContext[Job])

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
                        connectorCards.entries.first {
                            it[authId]?.phase == ConnectorCardPhase.Ready
                        }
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
                    connectorCards.openAuthorization(
                        authId,
                        ready.getValue(authId).account,
                    )
                    connectorCards.authorizing.first { it?.entryId == authId }
                    assertFalse(cards.showOverlay(permissionReview))

                    cards.dismissOverlays()
                    assertNull(connectorCards.authorizing.value)

                    val mailDrafts = checkNotNull(cards.mailDrafts)
                    mailDrafts.activate(listOf(firstMailId))
                    mailDrafts.state.first { it[firstMailId]?.draft == draft }
                    mailDrafts.openReconnect(firstMailId, draft)
                    assertNotNull(mailDrafts.reconnect.value)
                    assertFalse(cards.showOverlay(permissionReview))

                    cards.dismissOverlays()
                    assertNull(mailDrafts.reconnect.value)
                }
            } finally {
                store.clear()
                runCurrent()
                withContext(NonCancellable) { jobs.joinAll() }
                Dispatchers.resetMain()
            }
        }

    @Test
    fun clearingViewModelStoreCancelsSharedScopeAndClearsStatefulStores() =
        runTest(timeout = 5.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val store = ViewModelStore()
            var ownerJob: Job? = null
            try {
                BrowserUserActionFixture().use { browserApi ->
                    browserApi.response =
                        browserInputResponse(
                            state = ActionState.PENDING,
                            fields =
                                listOf(
                                    browserInputField(
                                        "password",
                                        FieldKind.PASSWORD,
                                        InputType.PASSWORD,
                                    ),
                                ),
                        )
                    val composer = ElicitationTestComposer()
                    composer.send = { awaitCancellation() }
                    val history = MutableStateFlow(ConversationUiState())
                    val cards = ConversationActionCards.forTesting { scope ->
                        ConversationActionCardStores(
                            browserUserActions =
                                BrowserUserActionModel(
                                    browserApi.service,
                                    browserApi.composer.service,
                                    {},
                                    { throw it },
                                    scope = scope,
                                ),
                            elicitationActions =
                                ElicitationActionModel(
                                    composer,
                                    history,
                                    {},
                                    { throw it },
                                    scope = scope,
                                ),
                        )
                    }
                    ownerJob = checkNotNull(cards.viewModelScope.coroutineContext[Job])
                    store.put("cards", cards)

                    val browserModel = checkNotNull(cards.browserUserActions)
                    browserModel.activate(browserInputRequest)
                    browserModel.observe(browserInputRequest).first { it?.action != null }

                    val elicitationModel = checkNotNull(cards.elicitationActions)
                    val request = elicitationFixtureRequest()
                    elicitationModel.activate(request)
                    elicitationModel.submit(request)
                    runCurrent()
                    assertEquals(
                        FollowupState.Sending,
                        elicitationModel.observe(request).first().entry,
                    )

                    store.clear()
                    runCurrent()
                    withContext(NonCancellable) { ownerJob.join() }

                    assertTrue(ownerJob.isCancelled)
                    assertEquals(
                        FollowupState.Idle,
                        elicitationModel.observe(request).first().entry,
                    )
                    assertNull(elicitationModel.observe(request).first().editor)
                    assertNull(browserModel.observe(browserInputRequest).first())
                }
            } finally {
                store.clear()
                runCurrent()
                withContext(NonCancellable) { ownerJob?.join() }
                Dispatchers.resetMain()
            }
        }

    @Test
    fun directStoresFactoryDispatchesChatChangesWhenOtherSlotsAreNull() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        var ownerJob: Job? = null
        try {
            var reads = 0
            val codexService =
                object : CodexResetService {
                    override suspend fun subscription(accountId: String) =
                        RecoverySubscriptionsSubscriptionsItem(
                                id = accountId,
                                type = RecoverySubscriptionsSubscriptionsItemType.CODEX_OAUTH_TOKEN,
                                framework = RecoverySubscriptionsSubscriptionsItemFramework.CODEX,
                                accountEmail = "$accountId@example.test",
                                createdAt = "2026-12-07T00:00:00Z",
                                updatedAt = "2026-12-07T00:00:00Z",
                                needsReconnect = false,
                                lastRefreshErrorCode = null,
                                subscriptionResetSupported = true,
                                subscriptionResetCredits = 1,
                            )
                            .also { reads++ }

                    override suspend fun resetSubscription(
                        accountId: String,
                        idempotencyKey: String,
                    ): ResetSubscriptionResult = error("Unexpected reset")
                }
            val codex = CodexResetModel(codexService, { throw it }, scope = scope)
            val cards =
                ConversationActionCards.forTesting(
                    ConversationActionCardStores(codexResets = codex),
                )
            ownerJob = checkNotNull(cards.viewModelScope.coroutineContext[Job])
            store.put("cards", cards)

            val request = ConversationWorkspaceRequest.Reset("account-1", "op-1")
            codex.activate(request)
            runCurrent()
            assertEquals(1, reads)

            cards.onChatChanges(ChatChanges(runModels = true))
            runCurrent()
            assertEquals(2, reads)
            cards.dismissOverlays()
        } finally {
            scope.cancel()
            store.clear()
            runCurrent()
            ownerJob?.join()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun effectFreeOverlayValidityClosesInvalidatedOverlaysWithoutHostComposition() =
        runTest(timeout = 5.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val store = ViewModelStore()
            var ownerJob: Job? = null
            try {
                BrowserUserActionFixture().use { browserApi ->
                    BankingApiFixture().use { bankingApi ->
                        browserApi.response =
                            browserInputResponse(
                                state = ActionState.PENDING,
                                fields =
                                    listOf(
                                        browserInputField(
                                            "name",
                                            FieldKind.TEXT,
                                            InputType.TEXT,
                                        ),
                                    ),
                            )
                        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 4)
                        val history = MutableStateFlow(ConversationUiState())
                        val switches =
                            WorkspaceFeatureSwitches({ setOf("mcpFormElicitation") }).also {
                                store.put("switches", it)
                            }
                        var codexUnavailable = false
                        val codexAccount =
                            RecoverySubscriptionsSubscriptionsItem(
                                id = "account-1",
                                type = RecoverySubscriptionsSubscriptionsItemType.CODEX_OAUTH_TOKEN,
                                framework = RecoverySubscriptionsSubscriptionsItemFramework.CODEX,
                                accountEmail = "account-1@example.test",
                                createdAt = "2026-12-07T00:00:00Z",
                                updatedAt = "2026-12-07T00:00:00Z",
                                needsReconnect = false,
                                lastRefreshErrorCode = null,
                                subscriptionResetSupported = true,
                                subscriptionResetCredits = 1,
                            )
                        val codexService =
                            object : CodexResetService {
                                override suspend fun subscription(accountId: String) =
                                    if (codexUnavailable)
                                        throw ApiFailure.Http(404, null, null, null)
                                    else codexAccount

                                override suspend fun resetSubscription(
                                    accountId: String,
                                    idempotencyKey: String,
                                ): ResetSubscriptionResult = error("Unexpected reset")
                            }
                        val cards =
                            ConversationActionCards.forTesting(changes) { scope ->
                                ConversationActionCardStores(
                                    browserUserActions =
                                        BrowserUserActionModel(
                                            browserApi.service,
                                            browserApi.composer.service,
                                            {},
                                            { throw it },
                                            scope = scope,
                                        ),
                                    elicitationActions =
                                        ElicitationActionModel(
                                            ElicitationTestComposer(),
                                            switches,
                                            history,
                                            {},
                                            { throw it },
                                            scope = scope,
                                        ),
                                    bankingActions =
                                        BankingActionModel(
                                            bankingApi.service,
                                            bankingApi.composer.service,
                                            {},
                                            { throw it },
                                            scope = scope,
                                        ),
                                    codexResets =
                                        CodexResetModel(codexService, { throw it }, scope = scope),
                                )
                            }
                        ownerJob = checkNotNull(cards.viewModelScope.coroutineContext[Job])
                        store.put("cards", cards)

                        // Browser overlay closes when editor is cleared.
                        val browserModel = checkNotNull(cards.browserUserActions)
                        browserModel.activate(browserInputRequest)
                        browserModel.observe(browserInputRequest).first { it?.action != null }
                        assertTrue(
                            cards.showOverlay(ConversationCardOverlay.Browser(browserInputRequest)),
                        )
                        runCurrent()
                        assertTrue(cards.activeOverlay is ConversationCardOverlay.Browser)
                        browserModel.closeEditor(browserInputRequest)
                        runCurrent()
                        assertNull(cards.activeOverlay)

                        // Form overlay closes when a transcript receipt arrives.
                        val form =
                            elicitationFixtureRequest(
                                """"name":{"type":"string","title":"Display name"}""",
                                """"name"""",
                            )
                        val elicitationModel = checkNotNull(cards.elicitationActions)
                        elicitationModel.activate(form)
                        runCurrent()
                        assertTrue(cards.showOverlay(ConversationCardOverlay.Form(form)))
                        runCurrent()
                        assertTrue(cards.activeOverlay is ConversationCardOverlay.Form)
                        history.value =
                            historyWithInput(form.threadId, form.requestId, FollowupDelivery.Sent)
                        runCurrent()
                        assertNull(cards.activeOverlay)
                        assertNull(elicitationModel.currentCard(form).editor)

                        // Banking overlay closes when banking becomes disabled.
                        val bankingKey =
                            BankingCardKey.forCard(
                                bankingRequest,
                                "message",
                                bankingBlock.originalUrl,
                            )
                        val bankingModel = checkNotNull(cards.bankingActions)
                        bankingModel.activate(bankingKey)
                        bankingModel.state.first { !it.reading && it.status != null }
                        assertTrue(
                            cards.showOverlay(
                                ConversationCardOverlay.Banking(bankingKey, bankingRequest),
                            ),
                        )
                        runCurrent()
                        assertTrue(cards.activeOverlay is ConversationCardOverlay.Banking)
                        bankingApi.readStatus = 403
                        changes.emit(ChatChanges(bankingAccess = true))
                        runCurrent()
                        bankingModel.state.first { it.disabled }
                        runCurrent()
                        assertNull(cards.activeOverlay)
                        assertNull(bankingModel.state.value.editor)

                        // Reset overlay closes when subscription becomes unavailable.
                        val codexRequest = ConversationWorkspaceRequest.Reset("account-1", "op-1")
                        val codexModel = checkNotNull(cards.codexResets)
                        codexModel.activate(codexRequest)
                        runCurrent()
                        assertTrue(
                            cards.showOverlay(
                                ConversationCardOverlay.Reset(codexRequest, codexAccount),
                            ),
                        )
                        runCurrent()
                        assertTrue(cards.activeOverlay is ConversationCardOverlay.Reset)
                        codexUnavailable = true
                        changes.emit(ChatChanges(runModels = true))
                        runCurrent()
                        assertNull(cards.activeOverlay)
                    }
                }
            } finally {
                store.clear()
                runCurrent()
                withContext(NonCancellable) { ownerJob?.join() }
                Dispatchers.resetMain()
            }
        }

    @Test
    fun mailReviewBlocksOtherOverlaysAllowsMailDraftStackingAndRestoresOnClose() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        var ownerJob: Job? = null
        try {
            val overlays = ConversationCardOverlaySlot()
            val cards =
                ConversationActionCards.forTesting(
                    ConversationActionCardStores(),
                    overlays = overlays,
                )
            ownerJob = checkNotNull(cards.viewModelScope.coroutineContext[Job])
            store.put("cards", cards)

            val mailReview = ConversationCardOverlay.MailReview(MailReviewLink.Single(firstMailId))
            assertTrue(cards.showMailReview(mailReview))
            assertTrue(cards.isMailReviewActive(mailReview))
            assertFalse(cards.showOverlay(ConversationCardOverlay.RecoveryReset("reset-1")))

            // MailDraft reconnect may stack over MailReview and restores it when closed.
            assertTrue(overlays.show(ConversationAuthorizationOwner.MailDraft))
            assertTrue(cards.activeOverlay === ConversationAuthorizationOwner.MailDraft)
            assertTrue(cards.isMailReviewActive(mailReview))
            assertTrue(
                overlays.close(ConversationAuthorizationOwner.MailDraft, returnFocus = true),
            )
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
        } finally {
            store.clear()
            runCurrent()
            withContext(NonCancellable) { ownerJob?.join() }
            Dispatchers.resetMain()
        }
    }
}
