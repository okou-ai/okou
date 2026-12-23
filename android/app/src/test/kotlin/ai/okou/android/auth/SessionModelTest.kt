@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.auth

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.CONNECTOR_AUTHORIZATION_URL
import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import ai.okou.android.CONNECTOR_GMAIL_ACCOUNT
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.TEST_APP_VERSION
import ai.okou.android.TestAndroidPushService
import ai.okou.android.TestAuthentication
import ai.okou.android.TestChatBackend
import ai.okou.android.TestChatComposerService
import ai.okou.android.TestChatService
import ai.okou.android.TestOkouApplication
import ai.okou.android.advanceAndRun
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.expectFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.HistorySnapshot
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.api.generated.Organization
import ai.okou.android.api.generated.OrganizationRole
import ai.okou.android.api.generated.SendRequest
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.api.generated.SendRequestVariant4
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.api.httpError
import ai.okou.android.chat.ApprovedRemoteDevice
import ai.okou.android.chat.CachedUnread
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.ChatChanges
import ai.okou.android.chat.ChatCheckpoint
import ai.okou.android.chat.ChatComposerService
import ai.okou.android.chat.ChatCursor
import ai.okou.android.chat.ChatListFilter
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.CodexResetModel
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ConversationWorkspaceRequest
import ai.okou.android.chat.FollowupState
import ai.okou.android.chat.HistoryBatch
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.chat.HistoryPage
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.InputObservation
import ai.okou.android.chat.ProjectExpansionStore
import ai.okou.android.chat.RemoteDeviceAccessTarget
import ai.okou.android.chat.RemoteDeviceActionModel
import ai.okou.android.chat.RemoteDeviceActionService
import ai.okou.android.chat.RemoteDeviceDirectoryEntry
import ai.okou.android.chat.RemoteDeviceDirectorySnapshot
import ai.okou.android.chat.RemoteDeviceRequest
import ai.okou.android.chat.RunControlOwners
import ai.okou.android.chat.ServerDraftTarget
import ai.okou.android.chat.TextDisposition
import ai.okou.android.chat.WorkspaceConversationActionService
import ai.okou.android.chat.plainDraftDocument
import ai.okou.android.connectors.ConnectorAuthorization
import ai.okou.android.connectors.ConnectorResult
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.drainScopeJobs
import ai.okou.android.historyEventWire
import ai.okou.android.instructions.InstructionsPhase
import ai.okou.android.instructions.PersonalInstructions
import ai.okou.android.instructions.PersonalInstructionsDraftStore
import ai.okou.android.jsonResponse
import ai.okou.android.preferences.CachedMemberPreferences
import ai.okou.android.preferences.MemberColorTheme
import ai.okou.android.preferences.MemberLocale
import ai.okou.android.preferences.MemberPreferencesCache
import ai.okou.android.preferences.MemberPreferencesUpdate
import ai.okou.android.preferences.MemberTheme
import ai.okou.android.promptEventWire
import ai.okou.android.push.AndroidPushRegistrar
import ai.okou.android.push.AndroidPushStore
import ai.okou.android.push.NotificationDestination
import ai.okou.android.push.NotificationTapInbox
import ai.okou.android.push.PushApplicationId
import ai.okou.android.push.PushForegroundTracker
import ai.okou.android.push.PushRegistrationRequest
import ai.okou.android.push.PushRegistrationState
import ai.okou.android.push.PushTokenResult
import ai.okou.android.push.PushUnregistrationRequest
import ai.okou.android.releaseLatches
import ai.okou.android.remotedevices.RemoteDeviceDuration
import ai.okou.android.settings.DefaultModelPreferenceUpdate
import ai.okou.android.settings.DefaultModelStore
import ai.okou.android.settings.EnabledFeatureSwitches
import ai.okou.android.settings.ModelUsageRange
import ai.okou.android.settings.UsagePackCredits
import ai.okou.android.settings.UsagePackCreditsResponse
import ai.okou.android.state.SettingsDestination
import ai.okou.android.testAuthenticationState
import ai.okou.android.testConfirmedChat
import ai.okou.android.testImageContext
import ai.okou.android.testModel
import ai.okou.android.testOrganization
import ai.okou.android.testPreferences
import ai.okou.android.withTestMain
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
abstract class SessionModelTestFixture {
    @get:Rule val temporary = TemporaryFolder()

    protected class Resource(
        val identity: WorkspaceIdentity,
        val tokens: WorkspaceTokenProvider,
        composerService: ChatComposerService,
        val realtime: ai.okou.android.TestRealtimeService = ai.okou.android.TestRealtimeService(),
    ) :
        WorkspaceSession,
        ai.okou.android.chat.AssistantRecoveryService by ai.okou.android
            .TestAssistantRecoveryService(),
        ai.okou.android.chat.RealtimeService by realtime,
        TestChatBackend by TestChatService(),
        ai.okou.android.chat.WorkspaceSearchService by ai.okou.android.EmptyWorkspaceSearchService,
        ChatComposerService by composerService {
        var closed = false
        private val canonical =
            CanonicalWorkspaceSession(identity, tokens, ::testImageContext, TEST_APP_VERSION)
        override val artifacts = canonical.artifacts
        override var remoteDevices: RemoteDeviceActionService? = null
        override var conversationActions: WorkspaceConversationActionService? = null
        override var connectors: ai.okou.android.connectors.ConnectorService? = null
        override var forYou: ai.okou.android.foryou.ForYouService? = null
        override var proactivePreferences: ai.okou.android.settings.ProactivePreferencesService? =
            null
        override var mailDrafts: ai.okou.android.chat.MailDraftService? = null

        fun enableMailDrafts() {
            mailDrafts = canonical.mailDrafts
        }

        var readUsagePack: suspend () -> UsagePackCreditsResponse = canonical::usagePackCredits

        override suspend fun usagePackCredits() = readUsagePack()

        override suspend fun orgMembers() = canonical.orgMembers()

        override suspend fun subscriptionTokenUsage(
            range: ModelUsageRange,
            timezone: String,
        ) = canonical.subscriptionTokenUsage(range, timezone)

        override suspend fun usageRecord(
            range: ModelUsageRange,
            timezone: String,
            page: Int,
            pageSize: Int,
        ) = canonical.usageRecord(range, timezone, page, pageSize)

        override suspend fun usageMembers(
            range: ModelUsageRange,
            timezone: String,
        ) = canonical.usageMembers(range, timezone)

        var readFeatureSwitches: suspend () -> EnabledFeatureSwitches = canonical::featureSwitches

        override suspend fun featureSwitches() = readFeatureSwitches()

        override suspend fun labFeatureSwitches() = canonical.labFeatureSwitches()

        override suspend fun updateFeatureSwitches(switches: Map<String, Boolean>) =
            canonical.updateFeatureSwitches(switches)

        override suspend fun resetFeatureSwitches() = canonical.resetFeatureSwitches()

        override suspend fun updateDefaultModelPreference(
            update: DefaultModelPreferenceUpdate,
        ) = canonical.updateDefaultModelPreference(update)

        override val modelAccountService
            get() = canonical.modelAccountService

        override suspend fun activateModelAccount(accountId: String) =
            canonical.activateModelAccount(accountId)

        override suspend fun emailSubscription() = canonical.emailSubscription()

        override suspend fun updateEmailSubscription(subscribed: Boolean) =
            canonical.updateEmailSubscription(subscribed)

        override suspend fun sendControl(request: SendRequest): AcceptedInput =
            error("No control backend in this fixture")

        var verifyOrganization = suspend { testOrganization(identity.workspaceId) }
        var loadPreferences = suspend { testPreferences() }
        var readInstructions: suspend () -> PersonalInstructions = {
            error("Instructions are not enabled in this fixture")
        }
        var update: suspend () -> Unit = {}

        override suspend fun organization() = verifyOrganization()

        override suspend fun preferences() = loadPreferences()

        override suspend fun personalInstructions(): PersonalInstructions = readInstructions()

        override suspend fun updatePersonalInstructions(
            content: String,
            ifVersion: String,
        ): PersonalInstructions = error("Instructions are not enabled in this fixture")

        override suspend fun updatePreferences(update: MemberPreferencesUpdate) =
            preferences().also { this.update() }

        override fun close() {
            closed = true
            canonical.close()
        }
    }

    protected fun check(
        auth: TestAuthentication = TestAuthentication(),
        configure: (Resource) -> Unit = {},
        preparePreferences: suspend MemberPreferencesCache.(File) -> Unit = {},
        prepareCache: suspend ChatCacheStore.(File) -> Unit = {},
        composerService: ChatComposerService = TestChatComposerService(),
        notificationTaps: NotificationTapInbox? = null,
        journalDirectory: File? = null,
        defaultWorkspaceName: () -> String = { "My Workspace" },
        immediateMain: Boolean = false,
        pushRegistrar: (suspend TestScope.() -> AndroidPushRegistrar?) = { null },
        pushForeground: PushForegroundTracker? = null,
        afterClear: () -> Unit = {},
        extraScopes: () -> Iterable<Job> = { emptyList() },
        workspaceFactory: WorkspaceSessionFactory? = null,
        updatesRequired: Flow<Boolean?> = flowOf(false),
        block: suspend TestScope.(SessionModel, MutableList<Resource>) -> Unit,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val main = if (immediateMain) UnconfinedTestDispatcher(testScheduler) else dispatcher
        withTestMain(main) {
            val store = ViewModelStore()
            var modelScopeJob: Job? = null
            val resources = mutableListOf<Resource>()
            val context = ApplicationProvider.getApplicationContext<android.content.Context>()
            val drafts = PersonalInstructionsDraftStore(context, temporary.newFolder(), dispatcher)
            try {
                val cacheDirectory = temporary.newFolder()
                val cache = ChatCacheStore(context, cacheDirectory, dispatcher)
                try {
                    val journal =
                        ComposerJournalStore(
                            context,
                            journalDirectory ?: temporary.newFolder(),
                            dispatcher,
                        )
                    try {
                        val preferencesDirectory = temporary.newFolder()
                        val preferencesCache =
                            MemberPreferencesCache({ preferencesDirectory }, dispatcher)
                        fun prefsStore(name: String) =
                            PreferenceDataStoreFactory.create(scope = backgroundScope) {
                                temporary.newFolder().resolve(name)
                            }
                        val expansion =
                            ProjectExpansionStore(prefsStore("project-expansion.preferences_pb"))
                        val defaultModelStore =
                            DefaultModelStore(
                                prefsStore("default-model.preferences_pb"),
                                backgroundScope,
                            )
                        val factory = WorkspaceSessionFactory { identity, tokens ->
                            Resource(identity, tokens, composerService).also {
                                configure(it)
                                resources += it
                            }
                        }
                        try {
                            cache.prepareCache(cacheDirectory)
                            preferencesCache.preparePreferences(preferencesDirectory)
                            val registrar = pushRegistrar()
                            val model = store.testModel {
                                SessionModel(
                                    auth,
                                    workspaceFactory ?: factory,
                                    "https://api.okou.ai/",
                                    cache,
                                    drafts,
                                    journal,
                                    RunControlOwners(),
                                    preferencesCache,
                                    expansion,
                                    defaultModelStore,
                                    dispatcher,
                                    updatesRequired = updatesRequired,
                                    notificationTaps = notificationTaps,
                                    pushRegistrar = registrar,
                                    pushForeground = pushForeground,
                                    defaultWorkspaceName = defaultWorkspaceName,
                                )
                            }
                            modelScopeJob = model.viewModelScope.coroutineContext[Job]
                            block(model, resources)
                        } finally {
                            try {
                                store.clear()
                            } finally {
                                try {
                                    afterClear()
                                } finally {
                                    drainScopeJobs(listOfNotNull(modelScopeJob) + extraScopes())
                                }
                            }
                        }
                    } finally {
                        withContext(NonCancellable) { journal.close() }
                    }
                } finally {
                    withContext(NonCancellable) { cache.close() }
                }
            } finally {
                withContext(NonCancellable) { drafts.close() }
            }
        }
    }

    protected fun memberAuth(permissions: List<String>? = emptyList()) =
        TestAuthentication(
            testAuthenticationState()
                .copy(
                    membershipAccess = listOf(MembershipAccess("org-a", "org:member", permissions)),
                ),
        )

    protected fun noWorkspaceAuth() = TestAuthentication(testAuthenticationState(workspace = null))

    protected fun inactiveAuthState(choosingWorkspace: Boolean = false) =
        AuthenticationState(
            initialized = true,
            session = NativeSession("user-a", "session-a", null, false, choosingWorkspace),
            complete = false,
        )

    protected fun notificationTap(
        workspaceId: String = "org-b",
        notificationId: String = "run-completed",
        id: String? = null,
    ) =
        NotificationDestination(
                userId = "user-a",
                workspaceId = workspaceId,
                threadId = "11111111-1111-4111-8111-111111111111",
                runId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                notificationId = notificationId,
            )
            .let { if (id != null) it.copy(id = id) else it }

    protected fun SessionModel.readyWorkspace() = requireNotNull(uiState.value.ready)
}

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
            failingComposerService(
                onSend = { submissions += it },
                onObserve = { threadId, eventId ->
                    observations += threadId to eventId
                    null
                },
            )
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
    fun firstSendConfirmedViaObserveInputEmitsMessageAcceptedOnlyForInteractiveSends() {
        val journalDir = temporary.newFolder()
        var currentDisposition: TextDisposition? = null
        val service = failingComposerService(onObserve = { _, _ -> currentDisposition })
        // Prior launch leaves an unconfirmed pending send in ComposerJournalStore before dying.
        check(composerService = service, journalDirectory = journalDir) { model, _ ->
            runCurrent()
            val target = ComposerTarget()
            assertNotNull(
                openAndSend(model, target, "Prior-process message")
                    .uiState
                    .value
                    .entry(target)
                    .pending,
            )
        }
        // Cold launch replays and settles the persisted send without emitting messageAccepted;
        // an interactive send in the new launch still emits messageAccepted via observeInput.
        currentDisposition = TextDisposition.Consumed
        check(composerService = service, journalDirectory = journalDir) { model, _ ->
            var acceptedSignals = 0
            val collector =
                backgroundScope.launch(StandardTestDispatcher(testScheduler)) {
                    model.messageAccepted.collect { acceptedSignals++ }
                }
            runCurrent()
            advanceAndRun(4_000)
            val composer = model.readyWorkspace().composer
            val target = ComposerTarget()
            step { composer.open(target) }
            assertNull(composer.uiState.value.entry(target).pending)
            assertEquals(0, acceptedSignals)
            step {
                composer.edit(target, "Interactive recovered message")
                composer.send(target)
            }
            assertEquals(0, acceptedSignals)
            advanceAndRun(4_000)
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
            object : WorkspaceSession by Resource(identity, tokens, composer) {
                override suspend fun historySnapshot(threadId: String): HistorySnapshot =
                    throw httpError(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND")

                override suspend fun historyRows(
                    threadId: String,
                    cursor: HistoryCursor,
                ): HistoryPage {
                    val event =
                        accepted?.takeIf { it.seqId > cursor.seqId }
                            ?: return HistoryPage(emptyList(), cursor, false)
                    return HistoryPage(listOf(event), HistoryCursor(event.id, event.seqId), false)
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
        }
        check(workspaceFactory = factory) { session, _ ->
            runCurrent()
            val history = session.readyWorkspace().history
            history.open(testConfirmedChat(id = CHAT_PERSONAL))
            history.uiState.first {
                it.phase == HistoryPhase.Ready && it.detailPhase == ChatReadPhase.Ready
            }
            openAndSend(session, ComposerTarget(threadId = CHAT_PERSONAL), "Hello")
            refreshing.await()
            val event = checkNotNull(accepted)
            history.uiState.first { event.id in it.transcript?.persistedIds.orEmpty() }

            step { session.chooseWorkspace("org-b") }
            assertTrue(cancelled.isCompleted)
            assertNull(history.uiState.value.thread)
            assertNull(history.uiState.value.transcript)
            assertEquals("org-b", session.readyWorkspaceId)
            assertNull(session.readyWorkspace().history.uiState.value.thread)
        }
    }
}

class SessionWorkspaceIntegrationTest : SessionModelTestFixture() {
    private val codexResetRequest =
        ConversationWorkspaceRequest.Reset(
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
                        jsonResponse("""{"outcome":"alreadyRedeemed"}""")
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
                    val originalCards =
                        requireNotNull(original.actionCards).also {
                            it.viewModelScope.coroutineContext[Job]?.let(trackedScopes::add)
                        }
                    val actions = requireNotNull(originalCards.codexResets)
                    actions.reset(codexResetRequest, requireNotNull(actions.readAccount().account))
                    submissionStarted.await()

                    original.preferences.selectColorTheme(MemberColorTheme.BLUE_HORIZON)
                    runCurrent()
                    assertEquals(SessionStage.Unavailable, model.uiState.value.stage)
                    step { model.retry() }
                    val ready = model.readyWorkspace()
                    assertEquals(original.identity, ready.identity)
                    val readyCards =
                        requireNotNull(ready.actionCards).also {
                            it.viewModelScope.coroutineContext[Job]?.let(trackedScopes::add)
                        }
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
        return state
            .first { snapshot ->
                snapshot[codexResetRequest]?.phase?.let { it != CodexResetModel.Phase.Reading } ==
                    true
            }
            .getValue(codexResetRequest)
    }

    private fun resetKey(call: RecordedRequest): String =
        Json.parseToJsonElement(call.body.readUtf8())
            .jsonObject
            .getValue("idempotencyKey")
            .jsonPrimitive
            .content

    private fun codexSubscription(credits: Int, accountEmail: String = "codex@example.test") =
        jsonResponse(
            """{"id":"${codexResetRequest.accountId}","type":"codex-oauth-token","framework":"codex","accountEmail":"$accountEmail","createdAt":"2026-12-07T00:00:00Z","updatedAt":"2026-12-08T00:00:00Z","needsReconnect":false,"lastRefreshErrorCode":null,"subscriptionResetSupported":true,"subscriptionResetCredits":$credits}""",
        )

    @Test
    fun transcriptAndMailInvalidateSharedDirectoryAfterAuthorization() {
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
                val directory =
                    checkNotNull(ready.connectors).also {
                        it.viewModelScope.coroutineContext[Job]?.let(trackedScopes::add)
                    }
                val transcript =
                    checkNotNull(ready.actionCards?.connectors?.authorization).authorization.also {
                        it.viewModelScope.coroutineContext[Job]?.let(trackedScopes::add)
                    }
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
                    if (index == 0) {
                        assertNotNull(directory.uiState.value.connected.data?.get(target))
                    }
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

            assertEquals(
                RemoteDeviceActionModel.Status.Allowed,
                actions.currentState(remoteDeviceRequest).status,
            )
            step { actions.continueAccess(remoteDeviceRequest) }

            assertEquals(
                RemoteDeviceActionModel.Status.Allowed,
                actions.currentState(remoteDeviceRequest).status,
            )
            assertEquals(FollowupState.Sent, actions.currentState(remoteDeviceRequest).followup)
            assertEquals(listOf(remoteDeviceRequest.deviceId), backend.grants)
            assertEquals(
                listOf(remoteDeviceRequest.actionId, remoteDeviceRequest.actionId),
                backend.sends,
            )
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
            step { actions.allow(remoteDeviceRequest) }
            assertEquals(
                RemoteDeviceActionModel.Status.Approving,
                actions.currentState(remoteDeviceRequest).status,
            )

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
            assertEquals(
                RemoteDeviceActionModel.Status.Allowed,
                recovered.currentState(remoteDeviceRequest).status,
            )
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

            assertEquals(
                RemoteDeviceActionModel.Status.Ready,
                actions.currentState(remoteDeviceRequest).status,
            )
            assertEquals(listOf(remoteDeviceRequest.actionId), backend.sends)
        }
    }

    private fun TestScope.confirmGrantAndLoseSession(model: SessionModel): ReadyWorkspace {
        runCurrent()
        val ready = model.readyWorkspace()
        val actions = requireNotNull(ready.actionCards?.remoteDeviceActions)
        step { actions.activate(remoteDeviceRequest) }
        step { actions.allow(remoteDeviceRequest) }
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
                listOf(RemoteDeviceDirectoryEntry(deviceId, "Desktop", accessAllowed, null)),
            )

        override suspend fun hostPresence(hostId: String) = error("Unexpected host $hostId")

        override suspend fun approveRemoteConnection(
            threadId: String,
            deviceId: String,
        ): ApprovedRemoteDevice {
            grants += deviceId
            beforeGrantResponse()
            accessAllowed = true
            return ApprovedRemoteDevice(deviceId, "Desktop", true, null)
        }

        override suspend fun approveRemoteDeviceService(
            deviceId: String,
            target: RemoteDeviceAccessTarget,
            threadId: String,
            duration: RemoteDeviceDuration,
            batch: RemoteDeviceRequest?,
        ) {
            error("Unexpected service grant")
        }

        override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
            val eventId = requireNotNull(request.clientEventId)
            sends += eventId
            if (!acceptsFollowup) {
                throw httpError(401)
            }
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
                realtime.invalidate(
                    ChatChanges(resync = true, draftTargets = setOf(CHAT_PERSONAL, "new")),
                )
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
            model.foregroundChanged(true)
            runCurrent()
            val ready = model.readyWorkspace()
            ready.updates.foreground(true)
            runCurrent()
            val beforeUsage = organizationReads
            val changes = ChatChanges(usageThreads = setOf(CHAT_PERSONAL, CHAT_IN_PROJECT))
            val realtime = resources.single().realtime
            val balance = ready.settings.creditBalance.state
            ready.settings.visible(SettingsDestination.CreditBalance)
            runCurrent()
            assertEquals(50L, balance.value.usagePack.value?.totalCredits)
            assertFalse(balance.value.showWorkspaceCredits)
            credits = 35L
            realtime.invalidate(changes)
            runCurrent()
            assertEquals(35L, balance.value.usagePack.value?.totalCredits)
            assertEquals(2, packReads)
            assertEquals(beforeUsage, organizationReads)

            ready.settings.visible(null)
            realtime.invalidate(changes)
            runCurrent()
            assertEquals(2, packReads)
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
                if (resource.identity.workspaceId == "org-a") {
                    resource.verifyOrganization = {
                        orgAReads++
                        val gate = heldRefresh
                        if (gate != null) {
                            gate.await()
                        } else {
                            Organization(
                                id = "org-a",
                                name = "Workspace A",
                                tier = "pro",
                                role = orgARole,
                                computerLimit = orgAComputerLimit,
                            )
                        }
                    }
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
            repeat(2) {
                step { realtime.invalidate(ChatChanges(resync = true)) }
            }
            assertEquals(2, orgAReads)
            assertEquals(2L, model.readyWorkspace().organization.computerLimit)
            assertEquals(OrganizationRole.MEMBER, model.readyWorkspace().organization.role)
            orgAComputerLimit = 6L
            heldRefresh = null
            firstRefresh.complete(model.readyWorkspace().organization)
            runCurrent()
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
            realtime.invalidate(ChatChanges(billing = true))
            runCurrent()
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
            realtime.invalidate(ChatChanges(organization = true))
            runCurrent()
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
        ready.chats.selectFilter(ChatListFilter.Muted)
        step { ready.preferences.selectTimezone("Asia/Tokyo") }
        ready.preferences.selectTimezone("Asia/Shanghai")
        assertWorkspaceMemory(model, retained = true)
    }

    private fun assertWorkspaceMemory(model: SessionModel, retained: Boolean) {
        val ready = model.readyWorkspace()
        assertEquals(
            if (retained) ChatListFilter.Muted else ChatListFilter.Inbox,
            ready.chats.uiState.value.filter,
        )
        assertEquals(
            if (retained) "Asia/Shanghai" else "UTC",
            ready.preferences.uiState.value.timezone,
        )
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
        ) {
            unregisterAction(session, request)
        }
    }

    @Test
    fun sessionModelSignOutFencesDeleteBeforeAuthSignOutAndDoesNotTrapOfflineUsers() {
        val events = mutableListOf<String>()
        val auth = TestAuthentication(testAuthenticationState("user-a", "sess-a", "org-a"))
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
            val signOutEntered = CompletableDeferred<Unit>()
            val releaseSignOut = CompletableDeferred<Unit>()
            auth.signOutAction = {
                events += "auth-signout"
                signOutEntered.complete(Unit)
                releaseSignOut.await()
                auth.state.value = signedOut()
            }
            step { model.signOut() }
            assertTrue(signOutEntered.isCompleted)
            assertTrue(model.uiState.value.signingOut)
            assertFalse(foreground.shouldSuppress("user-a", "org-a"))
            assertNull(foreground.warmerFor("user-a", "org-a"))

            model.foregroundChanged(true)
            step { registrar.onNewToken("tok-during-signout") }
            assertEquals(1, service.registered.size)

            step { releaseSignOut.complete(Unit) }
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
            assertEquals(
                PushRegistrationState.Registered("install-signout", 5L),
                registrar.state.value,
            )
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
            assertTrue(hangingDelete.isCompleted)
            assertTrue(model.uiState.value.signingOut)
            advanceAndRun(1_500L)
            assertEquals(SessionStage.SignIn, model.uiState.value.stage)

            // A workspace stuck in SessionStage.Unavailable must not suppress foreground banners.
            auth.refreshAction = { throw ApiFailure.IncompatibleResponse() }
            step { auth.state.value = testAuthenticationState("user-c", "sess-c", "org-a") }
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
            advanceAndRun(6_000)
            assertEquals(3, attempts)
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
            auth.state.value =
                AuthenticationState(
                    initialized = true,
                    session =
                        NativeSession(
                            expected.userId,
                            expected.sessionId,
                            workspaceId,
                            true,
                            false,
                        ),
                    complete = false,
                )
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
        val auth = TestAuthentication(testAuthenticationState("user-a", "session-a", "org-a"))
        auth.refreshAction = { throw IOException("offline") }
        val taps = NotificationTapInbox().apply { submit(notificationTap(workspaceId = "org-a")) }
        check(auth, notificationTaps = taps) { model, _ ->
            runCurrent()
            advanceAndRun(10_000)
            assertEquals(Stage.Unavailable, model.stage)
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
            prepareCache = {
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
                        val checkpoint =
                            ChatCheckpoint(
                                ChatArchive(listOf(chat)),
                                ChatCursor(),
                                emptyList(),
                                ChatCursor(),
                            )
                        assertTrue(lease.save(checkpoint, 1234))
                        assertTrue(lease.saveUnread(unread))
                    }
            },
        ) { model, _ ->
            runCurrent()
            val cached = model.state.opening as OpeningWorkspace.Cached
            val lease = checkNotNull(model.workspaceCache)
            assertEquals(chat.id, cached.chats.uiState.value.threads.single().id)
            assertEquals(unread, cached.chats.uiState.value.cachedUnread)

            open(verification)
            assertSame(cached.chats, model.readyWorkspace().chats)
            assertSame(cached.history, model.readyWorkspace().history)
            assertSame(lease, model.workspaceCache)
            assertNotNull(lease.load())

            step { model.chooseWorkspace("org-b") }
            assertEquals("org-b", model.readyWorkspaceId)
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
            val resource = Resource(identity, tokens, TestChatComposerService())
            object : WorkspaceSession by resource {
                override suspend fun indicators() =
                    Indicators(mapOf(CHAT_PERSONAL to IndicatorsThreadsValue.ACTIVE), emptyMap())

                override suspend fun historyCatchUp(
                    cursors: Map<String, HistoryCursor>,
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
        val auth = memberAuth().apply { refreshAction = { verification.await() } }
        check(auth) { model, resources ->
            runCurrent()
            val lease = checkNotNull(model.workspaceCache)
            step { verification.completeExceptionally(httpError(403)) }
            val _ = model.assertRetired(Stage.AccessRemoved)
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
                advanceAndRun(delayMs - 1)
                assertEquals(before, attempts)
                advanceAndRun(1)
                assertEquals(before + 1, attempts)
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
            advanceAndRun(6_000)
            assertEquals(3, attempts())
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
            advanceAndRun(48_000)
            assertEquals(3, attempts())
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
            step { auth.state.value = testAuthenticationState(workspace = "org-a") }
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
            step { auth.state.value = testAuthenticationState(workspace = "org-a") }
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
    fun restoredBlockPreventsOpeningAnAlreadyAuthenticatedWorkspace() {
        val required = MutableStateFlow<Boolean?>(null)
        check(memberAuth(), updatesRequired = required) { model, resources ->
            runCurrent()
            assertEquals(Stage.Restoring, model.stage)
            required.value = true
            runCurrent()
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
            required.value = false
            runCurrent()
            assertEquals(Stage.Ready, model.stage)
            required.value = true
            runCurrent()
            assertEquals(Stage.UpdateRequired, model.stage)
            assertTrue(resources.single().closed)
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
            assertTrue(original.entries !== next.entries)
            assertTrue(original.settings !== next.settings)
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
            original.chats.selectFilter(ChatListFilter.Muted)
            auth.tokenAction = { withContext(NonCancellable) { token.await() } }
            val request = step { async { runCatching { resources.first().tokens.token() } } }
            model.chooseWorkspace("not-a-membership")
            assertSame(original, model.state.ready)
            step { model.chooseWorkspace("org-b") }
            assertTrue(resources.first().closed)
            val next = model.readyWorkspace()
            assertNotSame(original.chats, next.chats)
            assertEquals(ChatListFilter.Inbox, next.chats.uiState.value.filter)
            step { token.complete("old-token") }
            assertTrue(request.await().exceptionOrNull() is CancellationException)
            step { model.chooseWorkspace("org-a") }
            val restored = model.readyWorkspace()
            assertEquals("org-a", restored.identity.workspaceId)
            assertNotSame(original.chats, restored.chats)
            assertEquals(ChatListFilter.Muted, restored.chats.uiState.value.filter)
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
        val auth =
            TestAuthentication(
                testAuthenticationState()
                    .copy(membershipAccess = listOf(cachedA, cachedB).map { memberAccess(it.id) }),
            )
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
            assertEquals(
                scopeHash(listOf("org:member", "org:member", "known")),
                resources.last().identity.authorizationScope,
            )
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
            )) {
            start(configure = { it.update = { throw failure } }) {
                step { model.selectBlueHorizon() }
                val _ = model.assertRetired(stage)
                assertTrue(resources.single().closed)
            }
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
            advanceAndRun(999)
            assertEquals(1, organizations)
            advanceAndRun(1)
            assertEquals(2, organizations)
            assertEquals(1, preferences)
            step { model.foregroundChanged(false) }
            advanceAndRun(10_000)
            assertEquals(1, preferences)
            step { model.foregroundChanged(true) }
            assertSame(opened.chats, model.readyWorkspace().chats)
            assertSame(opened.history, model.readyWorkspace().history)
            assertSame(lease, model.workspaceCache)
            assertEquals(2, organizations)
            assertEquals(2, preferences)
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
