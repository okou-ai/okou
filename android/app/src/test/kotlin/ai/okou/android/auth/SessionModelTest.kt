package ai.okou.android.auth

import ai.okou.android.TestAuthentication
import ai.okou.android.TestChatComposerService
import ai.okou.android.TestChatService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.PersonalInstructions
import ai.okou.android.api.generated.SendRequest
import ai.okou.android.api.generated.SendRequestVariant4
import ai.okou.android.api.generated.UpdatePreferencesRequest
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.api.generated.UserPreferencesLocale
import ai.okou.android.api.generated.UserPreferencesTheme
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.ChatComposerService
import ai.okou.android.chat.ChatListService
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.InputObservation
import ai.okou.android.chat.ProjectExpansionStore
import ai.okou.android.chat.RemoteDeviceActionService
import ai.okou.android.chat.RunControlOwners
import ai.okou.android.chat.ServerDraftTarget
import ai.okou.android.chat.TextDisposition
import ai.okou.android.chat.WorkspaceConversationActionService
import ai.okou.android.instructions.PersonalInstructionsDraftStore
import ai.okou.android.preferences.CachedMemberPreferences
import ai.okou.android.preferences.MemberPreferencesCache
import ai.okou.android.push.NotificationDestination
import ai.okou.android.push.NotificationTapInbox
import ai.okou.android.settings.DefaultModelStore
import ai.okou.android.testAuthenticationState
import ai.okou.android.testImageContext
import ai.okou.android.testOrganization
import ai.okou.android.testPreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.test.core.app.ApplicationProvider
import com.clerk.api.network.serialization.ClerkResult
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
abstract class SessionModelTestFixture {
    @get:Rule val temporary = TemporaryFolder()

    protected class Resource(
        val identity: WorkspaceIdentity,
        val tokens: WorkspaceTokenProvider,
        composerService: ChatComposerService,
    ) :
        WorkspaceSession,
        ai.okou.android.chat.AssistantRecoveryService by ai.okou.android
            .TestAssistantRecoveryService(),
        ai.okou.android.chat.RealtimeService by ai.okou.android.TestRealtimeService(),
        ChatListService by TestChatService(),
        ai.okou.android.chat.WorkspaceSearchService by ai.okou.android.EmptyWorkspaceSearchService,
        ChatComposerService by composerService {
        var closed = false
        private val canonical = CanonicalWorkspaceSession(identity, tokens, ::testImageContext)
        override val artifacts = canonical.artifacts
        override var remoteDevices: RemoteDeviceActionService? = null
        override var conversationActions: WorkspaceConversationActionService? = null
        override var connectors: ai.okou.android.connectors.ConnectorService? = null
        override var mailDrafts: ai.okou.android.chat.MailDraftService? = null

        fun enableMailDrafts() {
            mailDrafts = canonical.mailDrafts
        }

        override suspend fun usagePackCredits() = canonical.usagePackCredits()

        override suspend fun subscriptionTokenUsage(
            query: ai.okou.android.api.generated.SubscriptionTokenUsageQuery,
        ) = canonical.subscriptionTokenUsage(query)

        var readFeatureSwitches:
            suspend () -> ai.okou.android.api.generated.EnabledFeatureSwitches =
            canonical::featureSwitches
        var readLabFeatureSwitches: suspend () -> ai.okou.android.api.generated.LabFeatureSwitches =
            canonical::labFeatureSwitches
        var writeFeatureSwitches:
            suspend (Map<String, Boolean>) -> ai.okou.android.api.generated.FeatureSwitches =
            canonical::updateFeatureSwitches

        override suspend fun featureSwitches() = readFeatureSwitches()

        override suspend fun labFeatureSwitches() = readLabFeatureSwitches()

        override suspend fun updateFeatureSwitches(switches: Map<String, Boolean>) =
            writeFeatureSwitches(switches)

        override suspend fun resetFeatureSwitches() = canonical.resetFeatureSwitches()

        override suspend fun updateDefaultModelPreference(
            update: ai.okou.android.api.generated.UpdateDefaultModelPreference,
        ) = canonical.updateDefaultModelPreference(update)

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

        override suspend fun updatePreferences(update: UpdatePreferencesRequest) =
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
        prepareCache: (File) -> Unit = {},
        composerService: ChatComposerService = TestChatComposerService(),
        notificationTaps: NotificationTapInbox? = null,
        journalDirectory: File? = null,
        defaultWorkspaceName: () -> String = { "My Workspace" },
        block: suspend TestScope.(SessionModel, MutableList<Resource>) -> Unit,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val resources = mutableListOf<Resource>()
        val drafts =
            PersonalInstructionsDraftStore(
                ApplicationProvider.getApplicationContext(),
                temporary.newFolder(),
                dispatcher,
            )
        val cacheDirectory = temporary.newFolder()
        val cache =
            ChatCacheStore(
                ApplicationProvider.getApplicationContext(),
                cacheDirectory,
                dispatcher,
            )
        val journal =
            ComposerJournalStore(
                ApplicationProvider.getApplicationContext(),
                journalDirectory ?: temporary.newFolder(),
                dispatcher,
            )
        val controls = RunControlOwners()
        val preferencesDirectory = temporary.newFolder()
        val preferencesCache = MemberPreferencesCache({ preferencesDirectory }, dispatcher)
        val expansionFile = temporary.newFolder().resolve("project-expansion.preferences_pb")
        val expansion =
            ProjectExpansionStore(
                PreferenceDataStoreFactory.create(scope = backgroundScope) { expansionFile },
            )
        val defaultModelFile = temporary.newFolder().resolve("default-model.preferences_pb")
        val defaultModelStore =
            DefaultModelStore(
                PreferenceDataStoreFactory.create(scope = backgroundScope) { defaultModelFile },
                backgroundScope,
            )
        try {
            prepareCache(cacheDirectory)
            preferencesCache.preparePreferences(preferencesDirectory)
            val model =
                ViewModelProvider(
                    store,
                    viewModelFactory {
                        initializer {
                            SessionModel(
                                auth,
                                WorkspaceSessionFactory { identity, tokens ->
                                    Resource(identity, tokens, composerService).also {
                                        configure(it)
                                        resources += it
                                    }
                                },
                                "https://api.okou.ai/",
                                cache,
                                drafts,
                                journal,
                                controls,
                                preferencesCache,
                                expansion,
                                defaultModelStore,
                                dispatcher,
                                notificationTaps = notificationTaps,
                                defaultWorkspaceName = defaultWorkspaceName,
                            )
                        }
                    },
                )[SessionModel::class.java]
            block(model, resources)
        } finally {
            store.clear()
            cache.close()
            drafts.close()
            journal.close()
            runCurrent()
            Dispatchers.resetMain()
        }
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class SessionComposerLifecycleTest : SessionModelTestFixture() {
    @Test
    fun workspaceDenialEndsPendingFirstSendEvenWhenTheSameSessionRecovers() =
        verifyFirstSendEndsOnAccessLoss(SessionStage.AccessRemoved) { model, _ ->
            requireNotNull(model.uiState.value.ready)
                .preferences
                .selectColorTheme(UserPreferencesColorTheme.BLUE_HORIZON)
        }

    @Test
    fun missingMembershipEndsPendingFirstSendEvenWhenTheSameSessionRecovers() =
        verifyFirstSendEndsOnAccessLoss(SessionStage.ChooseWorkspace) { _, auth ->
            auth.available = emptyList()
            auth.state.value = auth.state.value.copy(membershipAccess = emptyList())
        }

    @Test
    fun deferredMembershipListEndsPendingFirstSendWhenItRemovesTheOpenWorkspace() {
        val auth =
            TestAuthentication(
                testAuthenticationState()
                    .copy(
                        membershipAccess =
                            listOf(MembershipAccess("org-a", "org:member", emptyList())),
                    ),
            )
        val memberships = CompletableDeferred<List<WorkspaceMembership>>()
        auth.membershipsAction = { memberships.await() }
        verifyFirstSendEndsOnAccessLoss(SessionStage.ChooseWorkspace, auth) { _, current ->
            current.membershipsAction = { current.available }
            memberships.complete(current.available.filter { it.id != "org-a" })
        }
    }

    private fun verifyFirstSendEndsOnAccessLoss(
        expectedStage: SessionStage,
        auth: TestAuthentication = TestAuthentication(),
        loseAccess: (SessionModel, TestAuthentication) -> Unit,
    ) {
        val memberships = auth.available
        val submissions = mutableListOf<SendRequestVariant4>()
        val observations = mutableListOf<Pair<String, String>>()
        val service =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun newChatReady() = true

                override suspend fun saveComposerDraft(target: ServerDraftTarget, text: String) =
                    Unit

                override suspend fun sendFirstInput(request: SendRequestVariant4): AcceptedInput {
                    submissions += request
                    throw ApiFailure.Http(503, null, null, null)
                }

                override suspend fun observeInput(
                    threadId: String,
                    eventId: String,
                ): InputObservation {
                    observations += threadId to eventId
                    return InputObservation(threadId, eventId, null)
                }
            }
        check(
            auth,
            configure = { resource ->
                resource.update = { throw ApiFailure.Http(403, null, null, null) }
            },
            composerService = service,
        ) { model, _ ->
            runCurrent()
            val original = requireNotNull(model.uiState.value.ready)
            val target = ComposerTarget()
            val composer = original.composer
            composer.open(target)
            runCurrent()
            composer.edit(target, "Original message")
            composer.send(target)
            runCurrent()
            val first = submissions.single()
            assertEquals(first.clientEventId, composer.uiState.value.entry(target).pending?.eventId)
            composer.edit(target, "Newer draft")
            runCurrent()

            loseAccess(model, auth)
            runCurrent()
            val denied = model.uiState.value
            assertEquals(expectedStage, denied.stage)
            assertNull(denied.ready)

            auth.available = memberships
            model.retry(denied.generation)
            runCurrent()
            val recovered = requireNotNull(model.uiState.value.ready)
            assertEquals(original.identity.sessionId, recovered.identity.sessionId)
            recovered.composer.open(target)
            runCurrent()
            advanceTimeBy(6_000)
            runCurrent()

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
        val service =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun newChatReady() = true

                override suspend fun saveComposerDraft(target: ServerDraftTarget, text: String) =
                    Unit

                override suspend fun sendFirstInput(request: SendRequestVariant4): AcceptedInput =
                    throw ApiFailure.Http(503, null, null, null)

                override suspend fun observeInput(
                    threadId: String,
                    eventId: String,
                ): InputObservation = InputObservation(threadId, eventId, currentDisposition)
            }
        // Prior launch leaves an unconfirmed pending send in ComposerJournalStore before dying.
        check(composerService = service, journalDirectory = journalDir) { model, _ ->
            runCurrent()
            val composer = requireNotNull(model.uiState.value.ready).composer
            val target = ComposerTarget()
            composer.open(target)
            runCurrent()
            composer.edit(target, "Prior-process message")
            composer.send(target)
            runCurrent()
            assertNotNull(composer.uiState.value.entry(target).pending)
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
            advanceTimeBy(4_000)
            runCurrent()
            val composer = requireNotNull(model.uiState.value.ready).composer
            val target = ComposerTarget()
            composer.open(target)
            runCurrent()
            assertNull(composer.uiState.value.entry(target).pending)
            assertEquals(0, acceptedSignals)

            composer.edit(target, "Interactive recovered message")
            composer.send(target)
            runCurrent()
            assertEquals(0, acceptedSignals)

            advanceTimeBy(4_000)
            runCurrent()
            assertEquals(1, acceptedSignals)
            collector.cancel()
        }
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class SessionEntryModelTest : SessionModelTestFixture() {
    @Test
    fun tappingTheCurrentWorkspaceSupersedesAnEarlierNotificationSwitch() {
        val auth = TestAuthentication()
        val taps = NotificationTapInbox()
        val allowSwitch = CompletableDeferred<Unit>()
        val select = auth.selectAction
        var selecting = false
        auth.selectAction = { session, id ->
            selecting = true
            allowSwitch.await()
            select(session, id)
        }
        check(auth = auth, notificationTaps = taps) { model, _ ->
            runCurrent()
            val destination =
                NotificationDestination(
                    userId = "user-a",
                    workspaceId = "org-b",
                    threadId = "11111111-1111-4111-8111-111111111111",
                    runId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                    notificationId = "run-completed",
                )
            taps.submit(destination)
            runCurrent()
            assertTrue(selecting)
            val current = destination.copy(id = "second-tap", workspaceId = "org-a")
            taps.submit(current)
            runCurrent()
            allowSwitch.complete(Unit)
            runCurrent()
            assertEquals("org-a", model.uiState.value.ready?.identity?.workspaceId)
            assertEquals(current, taps.pending.value)
            assertNull(model.notificationSwitchFailureId.value)
        }
    }

    @Test
    fun chooseWorkspaceNotificationSwitchSurvivesIntermediateActiveIncompleteSnapshot() {
        val sdkWorkspace = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
        val initial =
            AuthenticationState(
                initialized = true,
                session =
                    NativeSession(
                        userId = "user-a",
                        sessionId = "session-a",
                        workspaceId = null,
                        active = false,
                        choosingWorkspace = true,
                    ),
                complete = false,
            )
        val auth = TestAuthentication(initial)
        auth.available =
            listOf(
                WorkspaceMembership("org-a", "Workspace A", "org:member"),
                WorkspaceMembership("org-b", "Workspace B", "org:member"),
            )
        val taps = NotificationTapInbox()
        val enteredIntermediate = CompletableDeferred<Unit>()
        val publishComplete = CompletableDeferred<Unit>()
        auth.selectAction = { expected, workspaceId ->
            sdkWorkspace.value = workspaceId
            // Clerk updates clientFlow (active = true, choosingWorkspace = false) before
            // isAuthFlowCompleteFlow emits complete = true.
            auth.state.value =
                AuthenticationState(
                    initialized = true,
                    session =
                        NativeSession(
                            userId = expected.userId,
                            sessionId = expected.sessionId,
                            workspaceId = workspaceId,
                            active = true,
                            choosingWorkspace = false,
                        ),
                    complete = false,
                )
            enteredIntermediate.complete(Unit)
            publishComplete.await()
            auth.state.value = auth.state.value.copy(complete = true)
            awaitClerkWorkspaceSelection(expected, workspaceId, sdkWorkspace, auth.state)
        }
        check(auth = auth, notificationTaps = taps) { model, _ ->
            runCurrent()
            assertEquals(SessionStage.ChooseWorkspace, model.uiState.value.stage)
            val destination =
                NotificationDestination(
                    userId = "user-a",
                    workspaceId = "org-b",
                    threadId = "11111111-1111-4111-8111-111111111111",
                    runId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                    notificationId = "run-completed",
                )
            taps.submit(destination)
            runCurrent()
            assertTrue(enteredIntermediate.isCompleted)
            // The intermediate active-yet-incomplete tick must not discard the pending tap.
            assertEquals(destination, taps.pending.value)

            publishComplete.complete(Unit)
            runCurrent()
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertEquals("org-b", model.uiState.value.ready?.identity?.workspaceId)
            assertEquals(destination, taps.pending.value)
        }
    }

    @Test
    fun sameWorkspaceNotificationTapClearsWhenWorkspaceStartupBecomesUnavailable() {
        val auth = TestAuthentication(testAuthenticationState("user-a", "session-a", "org-a"))
        auth.refreshAction = { throw java.io.IOException("offline") }
        val taps = NotificationTapInbox()
        taps.submit(
            NotificationDestination(
                userId = "user-a",
                workspaceId = "org-a",
                threadId = "11111111-1111-4111-8111-111111111111",
                runId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                notificationId = "run-completed",
            ),
        )
        check(auth = auth, notificationTaps = taps) { model, _ ->
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals(SessionStage.Unavailable, model.uiState.value.stage)
            assertFalse(model.uiState.value.working)
            assertNull(taps.pending.value)
        }
    }

    @Test
    fun existingChatDatabaseWarmsWhileAuthenticationIsPending() {
        lateinit var database: File
        fun schemaVersion(file: File): Long =
            BundledSQLiteDriver().open(file.path).use { connection ->
                connection.prepare("PRAGMA user_version").use { statement ->
                    check(statement.step())
                    statement.getLong(0)
                }
            }
        check(
            auth = TestAuthentication(AuthenticationState()),
            prepareCache = { directory ->
                database = directory.resolve("chats.db")
                assertEquals(0L, schemaVersion(database))
            },
        ) { model, resources ->
            runCurrent()
            assertEquals(SessionStage.Restoring, model.uiState.value.stage)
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
            assertEquals(SessionStage.Restoring, model.uiState.value.stage)
            assertTrue(resources.isEmpty())
            assertFalse(database.exists())
            auth.state.value = AuthenticationState(initialized = true)
            runCurrent()
            assertEquals(SessionStage.SignIn, model.uiState.value.stage)
            assertTrue(resources.isEmpty())
        }
    }

    @Test
    fun initialSignInWithNoWorkspacesAndCreationEnabledAutoCreatesAndActivatesDefaultWorkspace() {
        val auth = TestAuthentication(testAuthenticationState(workspace = null))
        auth.available = emptyList()
        auth.canCreateWorkspaceValue = true
        val requests = mutableListOf<Pair<String, Boolean>>()
        val created = WorkspaceMembership("org-personal", "我的工作区", "org:admin")
        auth.createWorkspaceAction = { _, name, deterministic ->
            requests += name to deterministic
            auth.available = listOf(created)
            auth.state.value =
                auth.state.value.copy(
                    membershipAccess = listOf(MembershipAccess(created.id, created.role, null)),
                )
            created
        }
        check(auth, defaultWorkspaceName = { "我的工作区" }) { model, _ ->
            runCurrent()
            assertEquals(listOf("我的工作区" to true), requests)
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertEquals(created.id, model.uiState.value.ready?.identity?.workspaceId)
        }
    }

    @Test
    fun initialAutoCreateSlugConflictConvergesWithExistingMembershipFromAnotherDevice() {
        val auth = TestAuthentication(testAuthenticationState(workspace = null))
        auth.available = emptyList()
        auth.canCreateWorkspaceValue = true
        val existing = WorkspaceMembership("org-raced", "My Workspace", "org:admin")
        var createCalls = 0
        auth.createWorkspaceAction = { _, _, deterministic ->
            createCalls++
            assertTrue(deterministic)
            auth.available = listOf(existing)
            throw WorkspaceSlugConflictException()
        }
        check(auth) { model, _ ->
            runCurrent()
            assertEquals(1, createCalls)
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertEquals(existing.id, model.uiState.value.ready?.identity?.workspaceId)
        }
    }

    @Test
    fun initialAutoCreateSlugConflictFallsBackOnceToRandomSlugWhenStillEmpty() {
        val auth = TestAuthentication(testAuthenticationState(workspace = null))
        auth.available = emptyList()
        auth.canCreateWorkspaceValue = true
        val deterministicFlags = mutableListOf<Boolean>()
        val fallback = WorkspaceMembership("org-fallback", "My Workspace", "org:admin")
        auth.createWorkspaceAction = { _, _, deterministic ->
            deterministicFlags += deterministic
            if (deterministic) throw WorkspaceSlugConflictException()
            auth.available = listOf(fallback)
            fallback
        }
        check(auth) { model, _ ->
            runCurrent()
            assertEquals(listOf(true, false), deterministicFlags)
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertEquals(fallback.id, model.uiState.value.ready?.identity?.workspaceId)
        }
    }

    @Test
    fun initialAutoCreateRemembersCreatedWorkspaceAcrossSetActiveFailureAndAvoidsDuplicates() {
        val auth = TestAuthentication(testAuthenticationState(workspace = null))
        auth.available = emptyList()
        auth.canCreateWorkspaceValue = true
        val created = WorkspaceMembership("org-once", "My Workspace", "org:admin")
        var createCalls = 0
        auth.createWorkspaceAction = { _, _, _ ->
            createCalls++
            created
        }
        val originalSelect = auth.selectAction
        var failSelect = true
        auth.selectAction = { session, id ->
            if (failSelect) error("activation failed")
            auth.available = listOf(created)
            originalSelect(session, id)
        }
        check(auth) { model, _ ->
            runCurrent()
            val recovered = model.uiState.value
            assertEquals(1, createCalls)
            assertEquals(SessionStage.ChooseWorkspace, recovered.stage)
            assertEquals(listOf(created), recovered.memberships)
            assertEquals(SessionEntryFailure.Create, recovered.entryFailure)

            failSelect = false
            model.chooseWorkspace(created.id, recovered.generation)
            runCurrent()
            assertEquals(1, createCalls)
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertEquals(created.id, model.uiState.value.ready?.identity?.workspaceId)
        }
    }

    @Test
    fun initialAutoCreateForbiddenFallsBackQuietlyToEmptyPickerWithoutCreateAction() {
        val auth = TestAuthentication(testAuthenticationState(workspace = null))
        auth.available = emptyList()
        auth.canCreateWorkspaceValue = true
        auth.createWorkspaceAction = { _, _, _ -> throw WorkspaceCreationForbiddenException() }
        check(auth) { model, _ ->
            runCurrent()
            val state = model.uiState.value
            assertEquals(SessionStage.ChooseWorkspace, state.stage)
            assertTrue(state.memberships.isEmpty())
            assertFalse(state.canCreateWorkspace)
            assertNull(state.entryFailure)
        }
    }

    @Test
    fun initialSignInWithSingleMembershipAndNoInvitationsAutoSelectsWorkspace() {
        val auth = TestAuthentication(testAuthenticationState(workspace = null))
        val single = WorkspaceMembership("org-only", "Only Workspace", "org:member")
        auth.available = listOf(single)
        check(auth) { model, _ ->
            runCurrent()
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertEquals(single.id, model.uiState.value.ready?.identity?.workspaceId)
        }
    }

    @Test
    fun initialSignInWithPendingInvitationsNeverAutoCreatesOrAutoSelectsAndAcceptsInvitation() {
        val auth = TestAuthentication(testAuthenticationState(workspace = null))
        val existing = WorkspaceMembership("org-only", "Only Workspace", "org:member")
        val invitation = WorkspaceInvitation("inv-1", "org-invited", "Invited Team", "org:member")
        auth.available = listOf(existing)
        auth.pendingInvitationsList = listOf(invitation)
        auth.canCreateWorkspaceValue = true
        var createCalls = 0
        auth.createWorkspaceAction = { _, _, _ ->
            createCalls++
            error("Should not auto-create while invitations exist")
        }
        val acceptGate = CompletableDeferred<Unit>()
        val originalAccept = auth.acceptInvitationAction
        auth.acceptInvitationAction = { session, id ->
            acceptGate.await()
            val workspaceId = originalAccept(session, id)
            auth.state.value =
                auth.state.value.copy(
                    membershipAccess =
                        listOf(
                            MembershipAccess(existing.id, existing.role, null),
                            MembershipAccess(workspaceId, invitation.role, null),
                        ),
                )
            workspaceId
        }
        check(auth) { model, _ ->
            runCurrent()
            val picker = model.uiState.value
            assertEquals(0, createCalls)
            assertEquals(SessionStage.ChooseWorkspace, picker.stage)
            assertEquals(listOf(existing), picker.memberships)
            assertEquals(listOf(invitation), picker.invitations)
            assertTrue(picker.canCreateWorkspace)

            model.acceptInvitation(invitation.id, picker.generation)
            runCurrent()
            assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)

            acceptGate.complete(Unit)
            runCurrent()
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertEquals(invitation.workspaceId, model.uiState.value.ready?.identity?.workspaceId)
        }
    }

    @Test
    fun accessRemovedAndManualCheckNeverAutoCreateEvenWhenCreationIsEnabled() {
        val auth = TestAuthentication()
        auth.canCreateWorkspaceValue = true
        var createCalls = 0
        auth.createWorkspaceAction = { _, _, _ ->
            createCalls++
            error("Manual check must not auto-create")
        }
        var failOrganization = false
        check(
            auth,
            configure = { resource ->
                resource.verifyOrganization = {
                    if (failOrganization) throw ApiFailure.Http(403, "FORBIDDEN", null, null)
                    testOrganization(resource.identity.workspaceId)
                }
            },
        ) { model, _ ->
            runCurrent()
            assertEquals(SessionStage.Ready, model.uiState.value.stage)

            failOrganization = true
            auth.available = emptyList()
            auth.state.value =
                auth.state.value.copy(
                    membershipAccess = listOf(MembershipAccess("org-a", "org:member", emptyList())),
                )
            runCurrent()
            assertEquals(SessionStage.AccessRemoved, model.uiState.value.stage)

            model.retry(model.uiState.value.generation)
            runCurrent()
            val empty = model.uiState.value
            assertEquals(0, createCalls)
            assertEquals(SessionStage.ChooseWorkspace, empty.stage)
            assertTrue(empty.memberships.isEmpty())
            assertTrue(empty.canCreateWorkspace)

            model.retry(empty.generation)
            runCurrent()
            assertEquals(0, createCalls)
            assertEquals(SessionStage.ChooseWorkspace, model.uiState.value.stage)
        }
    }

    @Test
    fun inAppWorkspaceChooserRefreshesInvitationsJoinsAndCreatesAcrossMembershipAccessUpdates() {
        val auth =
            TestAuthentication(
                testAuthenticationState()
                    .copy(
                        membershipAccess =
                            listOf(MembershipAccess("org-a", "org:member", emptyList())),
                    ),
            )
        val invitation = WorkspaceInvitation("inv-2", "org-team", "Team Workspace", "org:member")
        auth.canCreateWorkspaceValue = true
        val originalAccept = auth.acceptInvitationAction
        auth.acceptInvitationAction = { session, id ->
            val workspaceId = originalAccept(session, id)
            auth.state.value =
                auth.state.value.copy(
                    membershipAccess =
                        listOf(
                            MembershipAccess("org-a", "org:member", emptyList()),
                            MembershipAccess(workspaceId, invitation.role, emptyList()),
                        ),
                )
            workspaceId
        }
        val createdFlags = mutableListOf<Boolean>()
        val originalCreate = auth.createWorkspaceAction
        auth.createWorkspaceAction = { session, name, deterministic ->
            createdFlags += deterministic
            val created = originalCreate(session, name, deterministic)
            auth.state.value =
                auth.state.value.copy(
                    membershipAccess =
                        auth.state.value.membershipAccess.orEmpty() +
                            MembershipAccess(created.id, created.role, emptyList()),
                )
            created
        }
        check(auth) { model, _ ->
            runCurrent()
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertTrue(model.uiState.value.canCreateWorkspace)
            assertTrue(model.uiState.value.invitations.isEmpty())

            auth.pendingInvitationsList = listOf(invitation)
            model.refreshWorkspaceChooser(model.uiState.value.generation)
            runCurrent()
            assertEquals(listOf(invitation), model.uiState.value.invitations)

            model.acceptInvitation(invitation.id, model.uiState.value.generation)
            runCurrent()
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertEquals("org-team", model.uiState.value.ready?.identity?.workspaceId)

            model.createWorkspace(model.uiState.value.generation)
            runCurrent()
            assertEquals(listOf(false), createdFlags)
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertEquals("org-created-1", model.uiState.value.ready?.identity?.workspaceId)

            auth.createWorkspaceAction = { _, _, _ -> throw WorkspaceCreationForbiddenException() }
            model.createWorkspace(model.uiState.value.generation)
            runCurrent()
            val afterDenied = model.uiState.value
            assertEquals(SessionStage.Ready, afterDenied.stage)
            assertFalse(afterDenied.canCreateWorkspace)
            assertEquals(
                WorkspaceSwitch(
                    CREATE_WORKSPACE_TARGET,
                    failed = true,
                    kind = WorkspaceSwitchKind.Create,
                ),
                afterDenied.workspaceSwitch,
            )
        }
    }

    @Test
    fun clerkMembershipFailuresHonorRetryAfterAndPublishOnlyAConfirmedResult() {
        val auth = TestAuthentication(testAuthenticationState(workspace = null))
        val request =
            Request.Builder()
                .url("https://clerk.example.test/v1/me/organization_memberships")
                .build()
        fun rejected(status: Int, header: String): List<WorkspaceMembership> {
            val response =
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(status)
                    .message("Fixture rejection")
                    .header("Retry-After", header)
                    .build()
            val result: ClerkResult<List<WorkspaceMembership>, Unit> =
                ClerkResult.httpFailure<Unit>(status).withTags(mapOf(Response::class to response))
            return result.required()
        }
        var attempts = 0
        auth.membershipsAction = {
            when (++attempts) {
                1 -> rejected(429, "1")
                2 -> rejected(503, "-1")
                3 -> throw ApiFailure.Http(503, null, null, null)
                else -> auth.available
            }
        }
        check(auth) { model, _ ->
            model.foregroundChanged(true)
            runCurrent()
            assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)
            advanceTimeBy(999)
            runCurrent()
            assertEquals(1, attempts)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, attempts)
            assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)
            advanceTimeBy(2_999)
            runCurrent()
            assertEquals(2, attempts)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(3, attempts)
            assertEquals(SessionStage.Unavailable, model.uiState.value.stage)
            assertTrue(model.uiState.value.entryReadFailed)
            advanceTimeBy(2_999)
            runCurrent()
            assertEquals(3, attempts)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(4, attempts)
            assertEquals(SessionStage.ChooseWorkspace, model.uiState.value.stage)
            assertEquals(auth.available, model.uiState.value.memberships)
            assertFalse(model.uiState.value.entryReadFailed)
        }
    }

    @Test
    fun initialMembershipRetrySurvivesRejectedSignOutAndWaitsForForeground() {
        val auth = TestAuthentication(testAuthenticationState(workspace = null))
        val signOutResult = CompletableDeferred<Unit>()
        var attempts = 0
        auth.membershipsAction = {
            if (++attempts <= 3) throw ApiFailure.Http(503, null, null, null)
            auth.available
        }
        auth.signOutAction = { signOutResult.await() }
        check(auth) { model, _ ->
            model.foregroundChanged(true)
            runCurrent()
            advanceTimeBy(6_000)
            runCurrent()
            assertEquals(3, attempts)
            val failure = model.uiState.value
            assertTrue(failure.entryReadFailed)

            model.signOut(failure.generation)
            runCurrent()
            assertTrue(model.uiState.value.signingOut)
            advanceTimeBy(6_000)
            runCurrent()
            assertEquals(3, attempts)

            model.foregroundChanged(false)
            signOutResult.completeExceptionally(IllegalStateException("sign-out rejected"))
            runCurrent()
            val recovered = model.uiState.value
            assertEquals(SessionStage.Unavailable, recovered.stage)
            assertTrue(recovered.entryReadFailed)
            assertFalse(recovered.signingOut)
            assertEquals(SessionEntryFailure.SignOut, recovered.entryFailure)
            assertEquals(3, attempts)

            model.foregroundChanged(true)
            runCurrent()
            assertEquals(4, attempts)
            assertEquals(SessionStage.ChooseWorkspace, model.uiState.value.stage)
            assertEquals(auth.available, model.uiState.value.memberships)
            assertEquals(SessionEntryFailure.SignOut, model.uiState.value.entryFailure)
        }
    }

    @Test
    fun confirmedSignOutCancelsTheScheduledInitialMembershipRetry() {
        val auth = TestAuthentication(testAuthenticationState(workspace = null))
        var attempts = 0
        auth.membershipsAction = {
            attempts++
            throw ApiFailure.Http(503, null, null, null)
        }
        check(auth) { model, _ ->
            model.foregroundChanged(true)
            runCurrent()
            advanceTimeBy(6_000)
            runCurrent()
            assertEquals(3, attempts)
            val failure = model.uiState.value
            assertTrue(failure.entryReadFailed)

            model.signOut(failure.generation)
            runCurrent()
            assertEquals(SessionStage.SignIn, model.uiState.value.stage)
            advanceTimeBy(48_000)
            runCurrent()
            assertEquals(3, attempts)
        }
    }

    @Test
    fun failedPreparationAfterClerkConfirmsSelectionRestoresThePicker() {
        val auth = TestAuthentication(testAuthenticationState(workspace = null))
        val allowFirstRead = CompletableDeferred<Unit>()
        var failRead = true
        var selections = 0
        auth.selectAction = { _, _ -> selections++ }
        check(
            auth,
            configure = { resource ->
                resource.verifyOrganization = {
                    allowFirstRead.await()
                    if (failRead) throw ApiFailure.Http(503, null, null, null)
                    testOrganization(resource.identity.workspaceId)
                }
            },
        ) { model, resources ->
            runCurrent()
            val picker = model.uiState.value
            model.chooseWorkspace("org-a", picker.generation)
            runCurrent()
            assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)
            auth.state.value = testAuthenticationState(workspace = "org-a")
            runCurrent()
            assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)
            assertNull(model.uiState.value.opening)

            allowFirstRead.complete(Unit)
            runCurrent()
            val recovered = model.uiState.value
            assertEquals(SessionStage.ChooseWorkspace, recovered.stage)
            assertEquals(picker.memberships, recovered.memberships)
            assertEquals(SessionEntryFailure.Selection, recovered.entryFailure)
            assertTrue(resources.single().closed)

            failRead = false
            model.chooseWorkspace("org-a", recovered.generation)
            runCurrent()
            assertEquals("org-a", model.uiState.value.ready?.identity?.workspaceId)
            assertEquals(1, selections)
        }
    }

    @Test
    fun failedFirstSelectionAndSignOutRestoreTheSameWorkspacePicker() {
        val auth = TestAuthentication(testAuthenticationState(workspace = null))
        check(auth) { model, _ ->
            runCurrent()
            val picker = model.uiState.value
            auth.selectAction = { _, _ -> error("selection rejected") }
            model.chooseWorkspace(picker.memberships.first().id, picker.generation)
            runCurrent()
            val afterSelection = model.uiState.value
            assertEquals(SessionStage.ChooseWorkspace, afterSelection.stage)
            assertEquals(picker.memberships, afterSelection.memberships)
            assertEquals(SessionEntryFailure.Selection, afterSelection.entryFailure)
            auth.signOutAction = { error("sign-out rejected") }
            model.signOut(afterSelection.generation)
            runCurrent()
            val afterSignOut = model.uiState.value
            assertEquals(SessionStage.ChooseWorkspace, afterSignOut.stage)
            assertEquals(picker.memberships, afterSignOut.memberships)
            assertEquals(SessionEntryFailure.SignOut, afterSignOut.entryFailure)
        }
    }

    @Test
    fun firstSelectionRecoversItsPickerAfterMembershipUpdatesForTheSameSession() {
        val auth = TestAuthentication(testAuthenticationState(workspace = null))
        val activation = CompletableDeferred<Unit>()
        auth.selectAction = { _, _ -> activation.await() }
        check(auth) { model, _ ->
            runCurrent()
            val picker = model.uiState.value
            model.chooseWorkspace(picker.memberships.first().id, picker.generation)
            runCurrent()
            assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)

            val access = MembershipAccess("org-a", "org:member", null)
            auth.state.value = auth.state.value.copy(membershipAccess = listOf(access))
            runCurrent()
            assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)

            activation.completeExceptionally(IllegalStateException("selection rejected"))
            auth.state.value =
                auth.state.value.copy(
                    membershipAccess = listOf(access.copy(permissions = emptyList())),
                )
            runCurrent()
            val recovered = model.uiState.value
            assertEquals(SessionStage.ChooseWorkspace, recovered.stage)
            assertEquals(picker.memberships, recovered.memberships)
            assertEquals(SessionEntryFailure.Selection, recovered.entryFailure)
        }
    }

    @Test
    fun notificationSwitchFailureClearsOnWorkspaceSwitchAndSessionRetirement() {
        val auth = TestAuthentication()
        val taps = NotificationTapInbox()
        var failOrganization = false
        check(
            auth = auth,
            notificationTaps = taps,
            configure = { resource ->
                resource.verifyOrganization = {
                    if (failOrganization) throw ApiFailure.Http(403, "FORBIDDEN", null, null)
                    testOrganization(resource.identity.workspaceId)
                }
            },
        ) { model, _ ->
            runCurrent()
            val unauthorized =
                NotificationDestination(
                    id = "tap-unauthorized-1",
                    userId = "user-a",
                    workspaceId = "org-missing",
                    threadId = "11111111-1111-4111-8111-111111111111",
                    runId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                    notificationId = "run-1",
                )
            taps.submit(unauthorized)
            runCurrent()
            assertEquals("tap-unauthorized-1", model.notificationSwitchFailureId.value)

            val validSwitch = unauthorized.copy(id = "tap-org-b", workspaceId = "org-b")
            taps.submit(validSwitch)
            runCurrent()
            assertEquals("org-b", model.uiState.value.ready?.identity?.workspaceId)
            assertNull(model.notificationSwitchFailureId.value)

            val unauthorizedAgain = unauthorized.copy(id = "tap-unauthorized-2")
            taps.submit(unauthorizedAgain)
            runCurrent()
            assertEquals("tap-unauthorized-2", model.notificationSwitchFailureId.value)

            auth.state.value =
                AuthenticationState(
                    initialized = true,
                    session =
                        NativeSession(
                            userId = "user-a",
                            sessionId = "session-a",
                            workspaceId = null,
                            active = false,
                            choosingWorkspace = false,
                        ),
                    complete = false,
                )
            runCurrent()
            assertEquals(SessionStage.SignIn, model.uiState.value.stage)
            assertNull(model.notificationSwitchFailureId.value)

            auth.state.value = testAuthenticationState(workspace = "org-a")
            runCurrent()
            val unauthorizedBeforeRemoval = unauthorized.copy(id = "tap-unauthorized-3")
            taps.submit(unauthorizedBeforeRemoval)
            runCurrent()
            assertEquals("tap-unauthorized-3", model.notificationSwitchFailureId.value)

            failOrganization = true
            auth.state.value =
                auth.state.value.copy(
                    membershipAccess = listOf(MembershipAccess("org-a", "org:member", emptyList())),
                )
            runCurrent()
            assertEquals(SessionStage.AccessRemoved, model.uiState.value.stage)
            assertNull(model.notificationSwitchFailureId.value)
        }
    }

    @Test
    fun notificationTapForTheManuallySelectedEntryWorkspaceSurvivesPreparation() {
        val auth = TestAuthentication(testAuthenticationState(workspace = null))
        val taps = NotificationTapInbox()
        val refreshEntered = CompletableDeferred<Unit>()
        val releaseRefresh = CompletableDeferred<Unit>()
        var holdRefresh = false
        auth.refreshAction = {
            if (holdRefresh) {
                refreshEntered.complete(Unit)
                releaseRefresh.await()
            }
        }
        check(auth = auth, notificationTaps = taps) { model, _ ->
            runCurrent()
            val picker = model.uiState.value
            assertEquals(SessionStage.ChooseWorkspace, picker.stage)

            holdRefresh = true
            model.chooseWorkspace("org-a", picker.generation)
            runCurrent()
            assertTrue(refreshEntered.isCompleted)
            assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)
            assertNull(model.uiState.value.opening)

            val tap =
                NotificationDestination(
                    id = "tap-entry-org-a",
                    userId = "user-a",
                    workspaceId = "org-a",
                    threadId = "11111111-1111-4111-8111-111111111111",
                    runId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                    notificationId = "run-1",
                )
            taps.submit(tap)
            runCurrent()
            // Re-emit state while entrySelection still hides opening to verify no spurious failure.
            auth.state.value =
                auth.state.value.copy(
                    membershipAccess = listOf(MembershipAccess("org-a", "org:member", null)),
                )
            runCurrent()
            assertEquals(tap, taps.pending.value)
            assertNull(model.notificationSwitchFailureId.value)

            releaseRefresh.complete(Unit)
            runCurrent()
            assertEquals("org-a", model.uiState.value.ready?.identity?.workspaceId)
            assertEquals(tap, taps.pending.value)
            assertNull(model.notificationSwitchFailureId.value)
        }
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class SessionModelTest : SessionModelTestFixture() {
    @Test
    fun organizationGatesAccessAndTokenRenewalKeepsThePresentationOwner() {
        val auth = TestAuthentication()
        val gate = CompletableDeferred<Unit>()
        check(
            auth,
            configure = { resource ->
                resource.verifyOrganization = {
                    gate.await()
                    testOrganization()
                }
            },
        ) { model, resources ->
            runCurrent()
            assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)
            assertTrue(model.uiState.value.opening is OpeningWorkspace.CheckingAccess)
            assertNull(model.uiState.value.ready)
            gate.complete(Unit)
            runCurrent()
            val ready = requireNotNull(model.uiState.value.ready)
            assertEquals("org-a", ready.identity.workspaceId)
            assertEquals("test-token", resources.single().tokens.token())
            auth.tokenAction = { "renewed-token" }
            assertEquals("renewed-token", resources.single().tokens.token())
            runCurrent()
            assertSame(ready, model.uiState.value.ready)
            assertFalse(resources.single().closed)
        }
    }

    @Test
    fun startupPreferencesRestoreOldCacheAndPersistOnlyConfirmedRegion() {
        val auth = TestAuthentication()
        val cached =
            CachedMemberPreferences(
                UserPreferencesTheme.DARK,
                UserPreferencesColorTheme.DAYDREAM,
                locale = UserPreferencesLocale.EN_US,
                timezone = "Asia/Shanghai",
            )
        val confirmed =
            CachedMemberPreferences(
                UserPreferencesTheme.LIGHT,
                UserPreferencesColorTheme.BERRY_BLUSH,
                locale = UserPreferencesLocale.EN_US,
                timezone = "UTC",
            )
        val previousSession = WorkspaceIdentity("https://api.okou.ai", "user-a", "old", "org-a")
        val otherWorkspace = cached.copy(timezone = "Europe/Berlin")
        var preferences = CompletableDeferred<Unit>()
        val write = CompletableDeferred<Unit>()
        var remote =
            testPreferences()
                .copy(
                    theme = confirmed.theme,
                    colorTheme = confirmed.colorTheme,
                    timezone = confirmed.timezone,
                )
        lateinit var disk: MemberPreferencesCache
        check(
            auth,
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
        ) { model, _ ->
            runCurrent()
            assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)
            assertEquals(cached, model.uiState.value.cachedPreferences)
            assertNull(model.uiState.value.ready)
            val opened = model.uiState.value.opening as OpeningWorkspace.Authorized

            preferences.complete(Unit)
            runCurrent()
            val ready = requireNotNull(model.uiState.value.ready)
            assertSame(opened.composer, ready.composer)
            assertEquals(confirmed.theme, ready.preferences.uiState.value.theme)
            assertEquals(confirmed.colorTheme, ready.preferences.uiState.value.colorTheme)
            assertEquals(confirmed, disk.load(ready.identity))

            remote = remote.copy(timezone = "Asia/Tokyo")
            ready.preferences.selectTimezone("Asia/Tokyo")
            runCurrent()
            assertEquals("Asia/Tokyo", ready.preferences.uiState.value.timezone)
            assertEquals(confirmed, disk.load(ready.identity))
            write.complete(Unit)
            runCurrent()
            assertEquals(confirmed.copy(timezone = "Asia/Tokyo"), disk.load(ready.identity))

            preferences = CompletableDeferred()
            model.chooseWorkspace("org-b", model.uiState.value.generation)
            runCurrent()
            assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)
            assertEquals(otherWorkspace, model.uiState.value.cachedPreferences)

            auth.state.value = testAuthenticationState("user-b", "session-b", "org-a")
            runCurrent()
            assertEquals(SessionStage.LoadingWorkspace, model.uiState.value.stage)
            assertNull(model.uiState.value.cachedPreferences)
        }
    }

    @Test
    fun accountReplacementRejectsEvenNonCooperativeLatePreferences() {
        val old = CompletableDeferred<Unit>()
        val auth = TestAuthentication()
        check(
            auth,
            configure = { resource ->
                if (resource.identity.userId == "user-a")
                    resource.loadPreferences = {
                        withContext(NonCancellable) { old.await() }
                        testPreferences()
                    }
            },
        ) { model, resources ->
            runCurrent()
            assertTrue(model.uiState.value.opening is OpeningWorkspace.Authorized)
            auth.state.value = testAuthenticationState("user-b", "session-b", "org-b")
            runCurrent()
            assertTrue(resources.first().closed)
            assertEquals("user-b", requireNotNull(model.uiState.value.ready).identity.userId)
            old.complete(Unit)
            runCurrent()
            assertEquals("org-b", requireNotNull(model.uiState.value.ready).identity.workspaceId)
        }
    }

    @Test
    fun workspaceSwitchKeepsTheAuthorizedOriginOnFailureAndReplacesItOnRetry() {
        val auth = TestAuthentication()
        val activate = auth.selectAction
        val reject = CompletableDeferred<Unit>()
        var attempts = 0
        auth.selectAction = { _, _ ->
            attempts++
            reject.await()
            error("Selection failed")
        }
        check(auth) { model, resources ->
            runCurrent()
            val original = requireNotNull(model.uiState.value.ready)
            val generation = model.uiState.value.generation
            model.chooseWorkspace("org-b", generation)
            model.chooseWorkspace("org-b", generation)
            runCurrent()
            assertEquals(1, attempts)
            assertSame(original, model.uiState.value.ready)
            assertFalse(resources.first().closed)
            assertEquals(WorkspaceSwitch("org-b"), model.uiState.value.workspaceSwitch)

            reject.complete(Unit)
            runCurrent()
            assertSame(original, model.uiState.value.ready)
            assertFalse(resources.first().closed)
            assertEquals(
                WorkspaceSwitch("org-b", failed = true),
                model.uiState.value.workspaceSwitch,
            )

            auth.selectAction = activate
            model.chooseWorkspace("org-b", generation)
            runCurrent()
            val next = requireNotNull(model.uiState.value.ready)
            assertEquals("org-b", next.identity.workspaceId)
            assertTrue(original.entries !== next.entries)
            assertTrue(original.settings !== next.settings)
            assertTrue(original.search !== next.search)
            assertTrue(resources.first().closed)
            assertNull(model.uiState.value.workspaceSwitch)
        }
    }

    @Test
    fun lateTokenCannotEscapeAReplacedWorkspaceAndItsFilterRestoresOnlyOnReturn() {
        val auth = TestAuthentication()
        val token = CompletableDeferred<String>()
        check(auth) { model, resources ->
            runCurrent()
            val original = requireNotNull(model.uiState.value.ready)
            original.chats.selectFilter(ai.okou.android.chat.ChatListFilter.Muted)
            auth.tokenAction = { withContext(NonCancellable) { token.await() } }
            val request = async { runCatching { resources.first().tokens.token() } }
            runCurrent()
            model.chooseWorkspace("not-a-membership", model.uiState.value.generation)
            assertSame(original, model.uiState.value.ready)
            model.chooseWorkspace("org-b", model.uiState.value.generation)
            runCurrent()
            assertTrue(resources.first().closed)
            val next = requireNotNull(model.uiState.value.ready)
            assertNotSame(original.chats, next.chats)
            assertEquals(ai.okou.android.chat.ChatListFilter.Inbox, next.chats.uiState.value.filter)
            token.complete("old-token")
            runCurrent()
            assertTrue(request.await().exceptionOrNull() is CancellationException)
            model.chooseWorkspace("org-a", model.uiState.value.generation)
            runCurrent()
            val restored = requireNotNull(model.uiState.value.ready)
            assertEquals("org-a", restored.identity.workspaceId)
            assertNotSame(original.chats, restored.chats)
            assertEquals(
                ai.okou.android.chat.ChatListFilter.Muted,
                restored.chats.uiState.value.filter,
            )
        }
    }

    @Test
    fun additionalAuthenticationOrRevokedMembershipRetiresAccess() {
        val auth = TestAuthentication()
        check(auth) { model, resources ->
            runCurrent()
            auth.state.value = auth.state.value.copy(complete = false)
            runCurrent()
            assertEquals(SessionStage.SignIn, model.uiState.value.stage)
            assertNull(model.uiState.value.ready)
            assertTrue(resources.single().closed)
            auth.available = emptyList()
            auth.state.value = auth.state.value.copy(complete = true)
            runCurrent()
            assertEquals(SessionStage.ChooseWorkspace, model.uiState.value.stage)
            assertTrue(model.uiState.value.memberships.isEmpty())
            assertEquals(1, resources.size)
        }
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
                    .copy(
                        membershipAccess =
                            listOf(cachedA, cachedB).map {
                                MembershipAccess(it.id, it.role, emptyList())
                            },
                    ),
            )
        auth.cachedMembership = { session ->
            listOf(cachedA, cachedB).firstOrNull { it.id == session.workspaceId }
        }
        val confirmed = listOf(cachedA.copy(uploadedImageUrl = null), cachedB)
        var memberships = CompletableDeferred<List<WorkspaceMembership>>()
        auth.membershipsAction = { memberships.await() }
        check(auth) { model, _ ->
            runCurrent()
            val first = requireNotNull(model.uiState.value.ready)
            assertEquals(cachedA.id, first.identity.workspaceId)
            assertEquals(listOf(cachedA), model.uiState.value.memberships)
            memberships.complete(confirmed)
            runCurrent()
            assertSame(first, model.uiState.value.ready)
            assertEquals(confirmed, model.uiState.value.memberships)

            memberships = CompletableDeferred()
            model.chooseWorkspace(cachedB.id, model.uiState.value.generation)
            runCurrent()
            assertEquals(cachedB.id, model.uiState.value.ready?.identity?.workspaceId)
            assertEquals(listOf(cachedB), model.uiState.value.memberships)
            memberships.complete(confirmed)
            runCurrent()
            assertEquals(confirmed, model.uiState.value.memberships)
        }
    }

    @Test
    fun refreshedSelectedPermissionsOpenWorkspaceWhileThePickerReadIsHeld() {
        val auth =
            TestAuthentication(
                testAuthenticationState()
                    .copy(
                        membershipAccess =
                            listOf(MembershipAccess("org-a", "org:member", listOf("old"))),
                    ),
            )
        auth.refreshedMembership = { MembershipAccess("org-a", "org:member", emptyList()) }
        val verification = CompletableDeferred<Unit>()
        var refreshResponse = verification
        auth.refreshAction = { refreshResponse.await() }
        val memberships = CompletableDeferred<List<WorkspaceMembership>>()
        auth.membershipsAction = { memberships.await() }
        check(auth) { model, resources ->
            runCurrent()
            assertTrue(model.uiState.value.opening is OpeningWorkspace.Cached)
            val cachedOwner = resources.single()
            refreshResponse = CompletableDeferred()
            verification.complete(Unit)
            runCurrent()
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertTrue(cachedOwner.closed)
            assertEquals(
                scopeHash(listOf("org:member", "org:member", "known")),
                resources.last().identity.authorizationScope,
            )
            assertEquals(listOf("org-a"), model.uiState.value.memberships.map { it.id })
            memberships.complete(auth.available)
            runCurrent()
            assertEquals(auth.available, model.uiState.value.memberships)
        }
    }

    @Test
    fun removedSelectedMembershipReturnsToThePickerWhileFurtherRefreshIsHeld() {
        val auth =
            TestAuthentication(
                testAuthenticationState()
                    .copy(
                        membershipAccess =
                            listOf(MembershipAccess("org-a", "org:member", emptyList())),
                    ),
            )
        auth.refreshedMembership = { null }
        auth.available = auth.available.filter { it.id != "org-a" }
        val verification = CompletableDeferred<Unit>()
        var refreshResponse = verification
        auth.refreshAction = { refreshResponse.await() }
        check(auth) { model, resources ->
            runCurrent()
            assertTrue(model.uiState.value.opening is OpeningWorkspace.Cached)
            val cachedOwner = resources.single()

            refreshResponse = CompletableDeferred()
            verification.complete(Unit)
            runCurrent()

            assertTrue(cachedOwner.closed)
            val state = model.uiState.value
            assertEquals(SessionStage.ChooseWorkspace, state.stage)
            assertNull(state.opening)
            assertEquals(auth.available, state.memberships)
        }
    }

    @Test
    fun membershipRevocationWithoutAnIdentityChangeRechecksAndClosesAccess() {
        val auth =
            TestAuthentication(
                testAuthenticationState()
                    .copy(
                        membershipAccess =
                            listOf(MembershipAccess("org-a", "org:member", emptyList())),
                    ),
            )
        check(auth) { model, resources ->
            runCurrent()
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            auth.available = emptyList()
            auth.state.value = auth.state.value.copy(membershipAccess = emptyList())
            runCurrent()
            assertTrue(resources.single().closed)
            assertEquals(SessionStage.ChooseWorkspace, model.uiState.value.stage)
            assertNull(model.uiState.value.ready)
        }
    }

    @Test
    fun oldRenderedActionsCannotSwitchOrSignOutAReplacementAccount() {
        val auth = TestAuthentication()
        check(auth) { model, resources ->
            runCurrent()
            val original = model.uiState.value
            auth.state.value = testAuthenticationState("user-b", "session-b", "org-b")
            original.ready?.preferences?.selectColorTheme(UserPreferencesColorTheme.COTTON_SKY)
            // SDK state may advance before the ViewModel or Compose consumes the new snapshot.
            model.chooseWorkspace("org-a", original.generation)
            model.signOut(original.generation)
            model.retry(original.generation)
            assertSame(original, model.uiState.value)
            runCurrent()
            val replacement = model.uiState.value
            assertEquals("user-b", requireNotNull(replacement.ready).identity.userId)
            model.chooseWorkspace("org-a", original.generation)
            model.signOut(original.generation)
            model.retry(original.generation)
            runCurrent()
            assertSame(replacement, model.uiState.value)
            assertFalse(resources.last().closed)
        }
    }

    @Test
    fun concurrentRejectionsUseTheSameRenewedWorkspaceCredential() {
        val release = CompletableDeferred<Unit>()
        val auth = TestAuthentication()
        var credential = "rejected"
        var renewals = 0
        auth.tokenAction = { credential }
        auth.renewTokenAction = {
            renewals++
            release.await()
            credential = "renewed"
            credential
        }
        check(auth) { model, resources ->
            runCurrent()
            val ready = model.uiState.value.ready
            val provider = resources.single().tokens
            val first = async { provider.renew("rejected") }
            val second = async { provider.renew("rejected") }
            runCurrent()
            assertEquals(1, renewals)
            assertSame(ready, model.uiState.value.ready)
            release.complete(Unit)
            assertEquals("renewed", first.await())
            assertEquals("renewed", second.await())
            assertEquals(1, renewals)
            assertFalse(resources.single().closed)
        }
    }

    @Test
    fun postBootstrapAuthorizationAndUpgradeErrorsRetireTheWorkspace() {
        for ((failure, stage) in
            listOf(
                ApiFailure.Unauthenticated() to SessionStage.AccessRemoved,
                ApiFailure.Http(401, null, null, null) to SessionStage.Unavailable,
                ApiFailure.UpdateRequired(RequiredUpdate("0.3.0")) to SessionStage.UpdateRequired,
            )) {
            check(configure = { resource -> resource.update = { throw failure } }) {
                model,
                resources ->
                runCurrent()
                val ready = requireNotNull(model.uiState.value.ready)
                ready.preferences.selectColorTheme(UserPreferencesColorTheme.BLUE_HORIZON)
                runCurrent()
                assertEquals(stage, model.uiState.value.stage)
                assertNull(model.uiState.value.ready)
                assertTrue(resources.single().closed)
            }
        }
    }

    @Test
    fun temporaryPreparationFailuresRetryWithTheSameOwnerWhileTheAppIsActive() {
        val auth =
            TestAuthentication(
                testAuthenticationState()
                    .copy(
                        membershipAccess =
                            listOf(MembershipAccess("org-a", "org:member", emptyList())),
                    ),
            )
        var organizations = 0
        var preferences = 0
        check(
            auth,
            configure = { resource ->
                resource.verifyOrganization = {
                    if (++organizations == 1) throw ApiFailure.Http(503, null, null, 1)
                    testOrganization(resource.identity.workspaceId)
                }
                resource.loadPreferences = {
                    if (++preferences == 1) throw ApiFailure.Http(503, null, null, null)
                    testPreferences()
                }
            },
        ) { model, resources ->
            model.foregroundChanged(true)
            runCurrent()
            val opened = model.uiState.value.opening as OpeningWorkspace.Authorized
            assertEquals(SessionStage.Unavailable, model.uiState.value.stage)
            assertTrue(model.uiState.value.working)
            assertEquals(1, organizations)
            assertEquals(0, preferences)

            advanceTimeBy(999)
            runCurrent()
            assertEquals(1, organizations)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, organizations)
            assertEquals(1, preferences)

            model.foregroundChanged(false)
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals(1, preferences)

            model.foregroundChanged(true)
            runCurrent()
            val ready = requireNotNull(model.uiState.value.ready)
            assertSame(opened.chats, ready.chats)
            assertEquals(2, organizations)
            assertEquals(2, preferences)
            assertFalse(resources.single().closed)
        }
    }

    @Test
    fun failedOrganizationCheckCanRetryAndSignOutRetiresAfterClerkPublishes() {
        val auth = TestAuthentication()
        val signOut = CompletableDeferred<Unit>()
        var fail = true
        check(
            auth,
            configure = { resource ->
                resource.verifyOrganization = {
                    if (fail) error("offline")
                    testOrganization(resource.identity.workspaceId)
                }
            },
        ) { model, resources ->
            runCurrent()
            assertEquals(SessionStage.Unavailable, model.uiState.value.stage)
            assertTrue(resources.first().closed)
            fail = false
            model.retry(model.uiState.value.generation)
            runCurrent()
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            auth.signOutAction = { signOut.await() }
            model.signOut(model.uiState.value.generation)
            assertTrue(model.uiState.value.signingOut)
            assertFalse(resources.last().closed)
            signOut.complete(Unit)
            runCurrent()
            assertTrue(model.uiState.value.signingOut)
            assertFalse(resources.last().closed)
            auth.state.value = AuthenticationState(initialized = true)
            runCurrent()
            assertTrue(resources.last().closed)
            assertNull(model.uiState.value.ready)
            assertFalse(model.uiState.value.signingOut)
            assertEquals(SessionStage.SignIn, model.uiState.value.stage)
        }
    }

    @Test
    fun signOutFailureKeepsTheCachedOwnerAndItsPendingVerification() {
        val auth =
            TestAuthentication(
                testAuthenticationState()
                    .copy(
                        membershipAccess =
                            listOf(MembershipAccess("org-a", "org:member", emptyList())),
                    ),
            )
        val verification = CompletableDeferred<Unit>()
        auth.refreshAction = { verification.await() }
        val reply = CompletableDeferred<Unit>()
        auth.signOutAction = {
            reply.await()
            error("sign-out rejected")
        }
        check(auth) { model, resources ->
            runCurrent()
            val original = model.uiState.value
            val cached = original.opening as OpeningWorkspace.Cached
            model.signOut(original.generation)
            runCurrent()
            assertTrue(model.uiState.value.signingOut)

            reply.complete(Unit)
            runCurrent()
            assertEquals(
                original.copy(entryFailure = SessionEntryFailure.SignOut),
                model.uiState.value,
            )
            assertFalse(resources.single().closed)

            verification.complete(Unit)
            runCurrent()
            assertSame(cached.chats, model.uiState.value.ready?.chats)
        }
    }

    @Test
    fun signOutFailureKeepsTheAuthorizedOwnerAndAllowsAnExplicitRetry() {
        val auth = TestAuthentication()
        val reply = CompletableDeferred<Unit>()
        var calls = 0
        auth.signOutAction = {
            calls++
            reply.await()
            error("sign-out rejected")
        }
        check(auth) { model, resources ->
            runCurrent()
            val original = model.uiState.value
            model.signOut(original.generation)
            model.signOut(original.generation)
            model.chooseWorkspace("org-b", original.generation)
            model.retry(original.generation)
            runCurrent()
            assertEquals(1, calls)
            assertTrue(model.uiState.value.signingOut)
            assertSame(original.ready, model.uiState.value.ready)

            reply.complete(Unit)
            runCurrent()
            assertEquals(
                original.copy(entryFailure = SessionEntryFailure.SignOut),
                model.uiState.value,
            )
            assertFalse(resources.single().closed)

            auth.signOutAction = {
                calls++
                auth.state.value = AuthenticationState(initialized = true)
            }
            model.signOut(original.generation)
            runCurrent()
            assertEquals(2, calls)
            assertTrue(resources.single().closed)
            assertEquals(SessionStage.SignIn, model.uiState.value.stage)
        }
    }

    @Test
    fun workspaceAccessLossRetiresContentWhileSignOutKeepsWaitingForClerk() {
        val auth = TestAuthentication()
        val preferences = CompletableDeferred<Unit>()
        val signOut = CompletableDeferred<Unit>()
        var signOutRequests = 0
        auth.signOutAction = {
            signOutRequests++
            signOut.await()
            auth.state.value = AuthenticationState(initialized = true)
        }
        check(
            auth,
            configure = { resource ->
                resource.update = {
                    preferences.await()
                    throw ApiFailure.Unauthenticated()
                }
            },
        ) { model, resources ->
            runCurrent()
            val original = model.uiState.value
            requireNotNull(original.ready)
                .preferences
                .selectColorTheme(UserPreferencesColorTheme.BLUE_HORIZON)
            runCurrent()
            model.signOut(original.generation)
            runCurrent()
            assertTrue(model.uiState.value.signingOut)

            preferences.complete(Unit)
            runCurrent()
            val removed = model.uiState.value
            assertTrue(resources.single().closed)
            assertEquals(SessionStage.AccessRemoved, removed.stage)
            assertNull(removed.ready)
            assertTrue(removed.signingOut)
            model.signOut(removed.generation)
            runCurrent()
            assertEquals(1, signOutRequests)

            signOut.complete(Unit)
            runCurrent()
            assertEquals(SessionStage.SignIn, model.uiState.value.stage)
            assertFalse(model.uiState.value.signingOut)
        }
    }

    @Test
    fun signOutFailureAfterPermissionsChangeKeepsTheRevalidatedWorkspace() {
        val auth = TestAuthentication()
        val signOut = CompletableDeferred<Unit>()
        auth.signOutAction = {
            signOut.await()
            error("sign-out rejected")
        }
        check(auth) { model, resources ->
            runCurrent()
            val original = model.uiState.value
            model.signOut(original.generation)
            runCurrent()

            auth.state.value =
                auth.state.value.copy(
                    membershipAccess = listOf(MembershipAccess("org-a", "org:member", emptyList())),
                )
            runCurrent()
            val revalidated = model.uiState.value
            assertEquals(SessionStage.Ready, revalidated.stage)
            assertTrue(resources.first().closed)
            assertFalse(resources.last().closed)
            assertTrue(revalidated.signingOut)
            assertNotEquals(original.ready?.identity, revalidated.ready?.identity)

            signOut.complete(Unit)
            runCurrent()
            assertEquals(
                revalidated.copy(signingOut = false, entryFailure = SessionEntryFailure.SignOut),
                model.uiState.value,
            )
        }
    }

    @Test
    fun signOutFailureAfterAccountReplacementCannotRestoreTheOldWorkspace() {
        val auth = TestAuthentication()
        val reply = CompletableDeferred<Unit>()
        auth.signOutAction = {
            withContext(NonCancellable) { reply.await() }
            error("sign-out rejected")
        }
        check(auth) { model, resources ->
            runCurrent()
            val original = model.uiState.value
            try {
                model.signOut(original.generation)
                runCurrent()
                auth.state.value = testAuthenticationState("user-b", "session-b", "org-b")
                runCurrent()
                val replacement = model.uiState.value
                assertTrue(resources.first().closed)
                assertEquals("user-b", replacement.ready?.identity?.userId)
                assertFalse(replacement.signingOut)

                reply.complete(Unit)
                runCurrent()
                assertSame(replacement, model.uiState.value)
                assertFalse(resources.last().closed)
            } finally {
                reply.complete(Unit)
            }
        }
    }
}
