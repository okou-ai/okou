@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.auth

import ai.okou.android.TEST_APP_VERSION
import ai.okou.android.TestAuthentication
import ai.okou.android.TestChatComposerService
import ai.okou.android.TestChatService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequest
import ai.okou.android.api.generated.SendRequestVariant4
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.ChatComposerService
import ai.okou.android.chat.ChatListFilter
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
import ai.okou.android.instructions.PersonalInstructions
import ai.okou.android.instructions.PersonalInstructionsDraftStore
import ai.okou.android.preferences.CachedMemberPreferences
import ai.okou.android.preferences.MemberColorTheme
import ai.okou.android.preferences.MemberLocale
import ai.okou.android.preferences.MemberPreferencesCache
import ai.okou.android.preferences.MemberPreferencesUpdate
import ai.okou.android.preferences.MemberTheme
import ai.okou.android.push.NotificationDestination
import ai.okou.android.push.NotificationTapInbox
import ai.okou.android.settings.DefaultModelPreferenceUpdate
import ai.okou.android.settings.DefaultModelStore
import ai.okou.android.settings.EffectiveFeatureSwitches
import ai.okou.android.settings.EnabledFeatureSwitches
import ai.okou.android.settings.LabFeatureSwitchCatalog
import ai.okou.android.settings.ModelUsageRange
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
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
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
        private val canonical =
            CanonicalWorkspaceSession(identity, tokens, ::testImageContext, TEST_APP_VERSION)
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
            range: ModelUsageRange,
            timezone: String,
        ) = canonical.subscriptionTokenUsage(range, timezone)

        var readFeatureSwitches: suspend () -> EnabledFeatureSwitches = canonical::featureSwitches
        var readLabFeatureSwitches: suspend () -> LabFeatureSwitchCatalog =
            canonical::labFeatureSwitches
        var writeFeatureSwitches: suspend (Map<String, Boolean>) -> EffectiveFeatureSwitches =
            canonical::updateFeatureSwitches

        override suspend fun featureSwitches() = readFeatureSwitches()

        override suspend fun labFeatureSwitches() = readLabFeatureSwitches()

        override suspend fun updateFeatureSwitches(switches: Map<String, Boolean>) =
            writeFeatureSwitches(switches)

        override suspend fun resetFeatureSwitches() = canonical.resetFeatureSwitches()

        override suspend fun updateDefaultModelPreference(
            update: DefaultModelPreferenceUpdate,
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
        prepareCache: (File) -> Unit = {},
        composerService: ChatComposerService = TestChatComposerService(),
        notificationTaps: NotificationTapInbox? = null,
        journalDirectory: File? = null,
        defaultWorkspaceName: () -> String = { "My Workspace" },
        immediateMain: Boolean = false,
        block: suspend TestScope.(SessionModel, MutableList<Resource>) -> Unit,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val main = if (immediateMain) UnconfinedTestDispatcher(testScheduler) else dispatcher
        Dispatchers.setMain(main)
        val store = ViewModelStore()
        val resources = mutableListOf<Resource>()
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val drafts = PersonalInstructionsDraftStore(context, temporary.newFolder(), dispatcher)
        val cacheDirectory = temporary.newFolder()
        val cache = ChatCacheStore(context, cacheDirectory, dispatcher)
        val journal =
            ComposerJournalStore(context, journalDirectory ?: temporary.newFolder(), dispatcher)
        val preferencesDirectory = temporary.newFolder()
        val preferencesCache = MemberPreferencesCache({ preferencesDirectory }, dispatcher)
        fun prefsStore(name: String) =
            PreferenceDataStoreFactory.create(scope = backgroundScope) {
                temporary.newFolder().resolve(name)
            }
        val expansion = ProjectExpansionStore(prefsStore("project-expansion.preferences_pb"))
        val defaultModelStore =
            DefaultModelStore(prefsStore("default-model.preferences_pb"), backgroundScope)
        val factory = WorkspaceSessionFactory { identity, tokens ->
            Resource(identity, tokens, composerService).also {
                configure(it)
                resources += it
            }
        }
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
                                factory,
                                "https://api.okou.ai/",
                                cache,
                                drafts,
                                journal,
                                RunControlOwners(),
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

    protected fun httpError(code: Int, retryAfter: Long? = null, errorCode: String? = null) =
        ApiFailure.Http(code, errorCode, null, retryAfter)

    protected fun TestScope.advance(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    protected fun SessionModel.readyWorkspace() = requireNotNull(uiState.value.ready)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class SessionComposerLifecycleTest : SessionModelTestFixture() {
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
            val denied = model.assertRetired(expectedStage)
            auth.available = memberships
            step { model.retry(denied.generation) }
            val recovered = model.readyWorkspace()
            assertEquals(original.identity.sessionId, recovered.identity.sessionId)
            step { recovered.composer.open(target) }
            advance(6_000)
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
            advance(4_000)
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
            advance(4_000)
            assertEquals(1, acceptedSignals)
            collector.cancel()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class SessionEntryModelTest : SessionModelTestFixture() {
    private fun checkInitialMembershipFailures(
        failLimit: Int = Int.MAX_VALUE,
        signOutAction: (suspend () -> Unit)? = null,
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
            advance(6_000)
            assertEquals(3, attempts)
            assertTrue(model.state.entryReadFailed)
            block(model, auth) { attempts }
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
            step { allowSwitch.complete(Unit) }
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
            enteredIntermediate.complete(Unit)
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
            step { publishComplete.complete(Unit) }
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
            advance(10_000)
            assertEquals(Stage.Unavailable, model.stage)
            assertFalse(model.state.working)
            assertNull(taps.pending.value)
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
            step { auth.state.value = AuthenticationState(initialized = true) }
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
                advance(delayMs - 1)
                assertEquals(before, attempts)
                advance(1)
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
            step { model.signOut(model.state.generation) }
            assertTrue(model.state.signingOut)
            advance(6_000)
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
            step { model.signOut(model.state.generation) }
            assertEquals(Stage.SignIn, model.stage)
            advance(48_000)
            assertEquals(3, attempts())
        }

    @Test
    fun failedPreparationAfterClerkConfirmsSelectionRestoresThePicker() {
        val auth = noWorkspaceAuth()
        val allowFirstRead = gate()
        var failRead = true
        var selections = 0
        auth.selectAction = { _, _ -> selections++ }
        check(
            auth,
            configure = { resource ->
                resource.verifyOrganization = {
                    allowFirstRead.await()
                    if (failRead) throw httpError(503)
                    else testOrganization(resource.identity.workspaceId)
                }
            },
        ) { model, resources ->
            runCurrent()
            val picker = model.state
            step { model.chooseWorkspace("org-a", picker.generation) }
            assertEquals(Stage.LoadingWorkspace, model.stage)
            step { auth.state.value = testAuthenticationState(workspace = "org-a") }
            assertEquals(Stage.LoadingWorkspace, model.stage)
            assertNull(model.state.opening)
            step { allowFirstRead.complete(Unit) }
            val recovered = model.assertPicker(picker.memberships, EntryFailure.Selection)
            assertTrue(resources.single().closed)
            failRead = false
            step { model.chooseWorkspace("org-a", recovered.generation) }
            assertEquals("org-a", model.readyWorkspaceId)
            assertEquals(1, selections)
        }
    }

    @Test
    fun failedFirstSelectionAndSignOutRestoreTheSameWorkspacePicker() {
        val auth = noWorkspaceAuth()
        check(auth) { model, _ ->
            runCurrent()
            val picker = model.state
            auth.selectAction = { _, _ -> error("selection rejected") }
            step { model.chooseWorkspace(picker.memberships.first().id, picker.generation) }
            val afterSelection = model.assertPicker(picker.memberships, EntryFailure.Selection)
            auth.signOutAction = { error("sign-out rejected") }
            step { model.signOut(afterSelection.generation) }
            model.assertPicker(picker.memberships, EntryFailure.SignOut)
        }
    }

    @Test
    fun firstSelectionRecoversItsPickerAfterMembershipUpdatesForTheSameSession() {
        val auth = noWorkspaceAuth()
        val activation = gate()
        auth.selectAction = { _, _ -> activation.await() }
        check(auth) { model, _ ->
            runCurrent()
            val picker = model.state
            step { model.chooseWorkspace(picker.memberships.first().id, picker.generation) }
            assertEquals(Stage.LoadingWorkspace, model.stage)
            val access = memberAccess(permissions = null)
            step { auth.setAccess(access) }
            assertEquals(Stage.LoadingWorkspace, model.stage)
            activation.completeExceptionally(IllegalStateException("selection rejected"))
            step { auth.setAccess(access.copy(permissions = emptyList())) }
            model.assertPicker(picker.memberships, EntryFailure.Selection)
        }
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
                    if (failOrganization) throw httpError(403, errorCode = "FORBIDDEN")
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
        val auth = noWorkspaceAuth()
        val taps = NotificationTapInbox()
        val refreshEntered = gate()
        val releaseRefresh = gate()
        var holdRefresh = false
        auth.refreshAction = {
            if (holdRefresh) {
                refreshEntered.complete(Unit)
                releaseRefresh.await()
            }
        }
        check(auth, notificationTaps = taps) { model, _ ->
            runCurrent()
            val picker = model.state
            assertEquals(Stage.ChooseWorkspace, picker.stage)
            holdRefresh = true
            step { model.chooseWorkspace("org-a", picker.generation) }
            assertTrue(refreshEntered.isCompleted)
            assertEquals(Stage.LoadingWorkspace, model.stage)
            assertNull(model.state.opening)
            val tap = notificationTap("org-a", "run-1", "tap-entry-org-a")
            step { taps.submit(tap) }
            // Re-emit state while entrySelection still hides opening to verify no spurious failure.
            step { auth.setAccess(memberAccess(permissions = null)) }
            assertEquals(tap, taps.pending.value)
            assertNull(model.notificationSwitchFailureId.value)
            step { releaseRefresh.complete(Unit) }
            assertEquals("org-a", model.readyWorkspaceId)
            assertEquals(tap, taps.pending.value)
            assertNull(model.notificationSwitchFailureId.value)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class SessionModelTest : SessionModelTestFixture() {
    private fun start(
        auth: TestAuthentication = TestAuthentication(),
        configure: (Resource) -> Unit = {},
        preparePreferences: suspend MemberPreferencesCache.(File) -> Unit = {},
        block: suspend TestScope.(SessionModel, MutableList<Resource>) -> Unit,
    ) =
        check(auth, configure, preparePreferences) { model, resources ->
            runCurrent()
            block(model, resources)
        }

    private fun checkHeldRefreshTransition(
        auth: TestAuthentication,
        refreshed: () -> MembershipAccess?,
        block: TestScope.(SessionModel, List<Resource>) -> Unit,
    ) {
        auth.refreshedMembership = { refreshed() }
        val verification = gate()
        var refreshResponse = verification
        auth.refreshAction = { refreshResponse.await() }
        start(auth) { model, resources ->
            assertTrue(model.state.opening is OpeningWorkspace.Cached)
            val cachedOwner = resources.single()
            refreshResponse = gate()
            step { verification.complete(Unit) }
            assertTrue(cachedOwner.closed)
            block(model, resources)
        }
    }

    private fun checkSignOutRejection(
        auth: TestAuthentication,
        nonCancellable: Boolean = false,
        onStart: () -> Unit = {},
        block: suspend TestScope.(SessionModel, List<Resource>, SessionUiState, Gate) -> Unit,
    ) {
        val reply = gate()
        auth.signOutAction = {
            onStart()
            if (nonCancellable) withContext(NonCancellable) { reply.await() } else reply.await()
            error("sign-out rejected")
        }
        start(auth) { model, resources ->
            try {
                block(model, resources, model.state, reply)
            } finally {
                reply.complete(Unit)
            }
        }
    }

    @Test
    fun organizationGatesAccessAndTokenRenewalKeepsThePresentationOwner() {
        val auth = TestAuthentication()
        val gate = gate()
        start(
            auth,
            {
                it.verifyOrganization = {
                    gate.await()
                    testOrganization()
                }
            },
        ) { model, resources ->
            assertEquals(Stage.LoadingWorkspace, model.stage)
            assertTrue(model.state.opening is OpeningWorkspace.CheckingAccess)
            assertNull(model.state.ready)
            step { gate.complete(Unit) }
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
        val auth = TestAuthentication()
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
            assertEquals(Stage.LoadingWorkspace, model.stage)
            assertEquals(cached, model.state.cachedPreferences)
            assertNull(model.state.ready)
            val opened = model.state.opening as OpeningWorkspace.Authorized
            step { preferences.complete(Unit) }
            val ready = model.readyWorkspace()
            assertSame(opened.composer, ready.composer)
            assertEquals(confirmed.theme, ready.preferences.uiState.value.theme)
            assertEquals(confirmed.colorTheme, ready.preferences.uiState.value.colorTheme)
            assertEquals(confirmed, disk.load(ready.identity))
            remote = remote.copy(timezone = "Asia/Tokyo")
            step { ready.preferences.selectTimezone("Asia/Tokyo") }
            assertEquals("Asia/Tokyo", ready.preferences.uiState.value.timezone)
            assertEquals(confirmed, disk.load(ready.identity))
            step { write.complete(Unit) }
            assertEquals(confirmed.copy(timezone = "Asia/Tokyo"), disk.load(ready.identity))
            preferences = gate()
            step { model.chooseWorkspace("org-b", model.state.generation) }
            assertEquals(Stage.LoadingWorkspace, model.stage)
            assertEquals(otherWorkspace, model.state.cachedPreferences)
            step { auth.state.value = testAuthenticationState("user-b", "session-b", "org-a") }
            assertEquals(Stage.LoadingWorkspace, model.stage)
            assertNull(model.state.cachedPreferences)
        }
    }

    @Test
    fun accountReplacementRejectsEvenNonCooperativeLatePreferences() {
        val old = gate()
        val auth = TestAuthentication()
        start(
            auth,
            configure = { resource ->
                if (resource.identity.userId == "user-a")
                    resource.loadPreferences = {
                        withContext(NonCancellable) { old.await() }
                        testPreferences()
                    }
            },
        ) { model, resources ->
            assertTrue(model.state.opening is OpeningWorkspace.Authorized)
            step { auth.state.value = testAuthenticationState("user-b", "session-b", "org-b") }
            assertTrue(resources.first().closed)
            assertEquals("user-b", model.readyWorkspace().identity.userId)
            step { old.complete(Unit) }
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
        start(auth) { model, resources ->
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
            step { reject.complete(Unit) }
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
        val auth = TestAuthentication()
        val token = CompletableDeferred<String>()
        start(auth) { model, resources ->
            val original = model.readyWorkspace()
            original.chats.selectFilter(ChatListFilter.Muted)
            auth.tokenAction = { withContext(NonCancellable) { token.await() } }
            val request = step { async { runCatching { resources.first().tokens.token() } } }
            model.chooseWorkspace("not-a-membership", model.state.generation)
            assertSame(original, model.state.ready)
            step { model.chooseWorkspace("org-b", model.state.generation) }
            assertTrue(resources.first().closed)
            val next = model.readyWorkspace()
            assertNotSame(original.chats, next.chats)
            assertEquals(ChatListFilter.Inbox, next.chats.uiState.value.filter)
            step { token.complete("old-token") }
            assertTrue(request.await().exceptionOrNull() is CancellationException)
            step { model.chooseWorkspace("org-a", model.state.generation) }
            val restored = model.readyWorkspace()
            assertEquals("org-a", restored.identity.workspaceId)
            assertNotSame(original.chats, restored.chats)
            assertEquals(ChatListFilter.Muted, restored.chats.uiState.value.filter)
        }
    }

    @Test
    fun additionalAuthenticationOrRevokedMembershipRetiresAccess() {
        val auth = TestAuthentication()
        start(auth) { model, resources ->
            step { auth.state.value = auth.state.value.copy(complete = false) }
            model.assertRetired(Stage.SignIn)
            assertTrue(resources.single().closed)
            auth.available = emptyList()
            step { auth.state.value = auth.state.value.copy(complete = true) }
            assertEquals(Stage.ChooseWorkspace, model.stage)
            assertTrue(model.state.memberships.isEmpty())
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
                    .copy(membershipAccess = listOf(cachedA, cachedB).map { memberAccess(it.id) }),
            )
        auth.cachedMembership = { s ->
            listOf(cachedA, cachedB).firstOrNull { it.id == s.workspaceId }
        }
        val confirmed = listOf(cachedA.copy(uploadedImageUrl = null), cachedB)
        var memberships = CompletableDeferred<List<WorkspaceMembership>>()
        auth.membershipsAction = { memberships.await() }
        start(auth) { model, _ ->
            val first = model.readyWorkspace()
            assertEquals(cachedA.id, first.identity.workspaceId)
            assertEquals(listOf(cachedA), model.state.memberships)
            step { memberships.complete(confirmed) }
            assertSame(first, model.state.ready)
            assertEquals(confirmed, model.state.memberships)
            memberships = CompletableDeferred()
            step { model.chooseWorkspace(cachedB.id, model.state.generation) }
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
        checkHeldRefreshTransition(auth, refreshed = { memberAccess() }) { model, resources ->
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
        checkHeldRefreshTransition(auth, refreshed = { null }) { model, _ ->
            assertEquals(Stage.ChooseWorkspace, model.stage)
            assertNull(model.state.opening)
            assertEquals(auth.available, model.state.memberships)
        }
    }

    @Test
    fun membershipRevocationWithoutAnIdentityChangeRechecksAndClosesAccess() {
        val auth = memberAuth()
        start(auth) { model, resources ->
            assertEquals(Stage.Ready, model.stage)
            auth.available = emptyList()
            step { auth.setAccess() }
            assertTrue(resources.single().closed)
            model.assertRetired(Stage.ChooseWorkspace)
        }
    }

    @Test
    fun oldRenderedActionsCannotSwitchOrSignOutAReplacementAccount() {
        val auth = TestAuthentication()
        start(auth) { model, resources ->
            val original = model.state
            fun dispatchStaleActions() {
                model.chooseWorkspace("org-a", original.generation)
                model.signOut(original.generation)
                model.retry(original.generation)
            }
            auth.state.value = testAuthenticationState("user-b", "session-b", "org-b")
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
    }

    @Test
    fun concurrentRejectionsUseTheSameRenewedWorkspaceCredential() {
        val release = gate()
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
        start(auth) { model, resources ->
            val ready = model.state.ready
            val provider = resources.single().tokens
            val first = async { provider.renew("rejected") }
            val second = async { provider.renew("rejected") }
            runCurrent()
            assertEquals(1, renewals)
            assertSame(ready, model.state.ready)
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
                ApiFailure.Unauthenticated() to Stage.AccessRemoved,
                httpError(401) to Stage.Unavailable,
                ApiFailure.UpdateRequired(RequiredUpdate("0.3.0")) to Stage.UpdateRequired,
            )) {
            start(configure = { it.update = { throw failure } }) { model, resources ->
                step { model.selectBlueHorizon() }
                model.assertRetired(stage)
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
            assertEquals(Stage.Unavailable, model.stage)
            assertTrue(model.state.working)
            assertEquals(1, organizations)
            assertEquals(0, preferences)
            advance(999)
            assertEquals(1, organizations)
            advance(1)
            assertEquals(2, organizations)
            assertEquals(1, preferences)
            step { model.foregroundChanged(false) }
            advance(10_000)
            assertEquals(1, preferences)
            step { model.foregroundChanged(true) }
            assertSame(opened.chats, model.readyWorkspace().chats)
            assertEquals(2, organizations)
            assertEquals(2, preferences)
            assertFalse(resources.single().closed)
        }
    }

    @Test
    fun failedOrganizationCheckCanRetryAndSignOutRetiresAfterClerkPublishes() {
        val auth = TestAuthentication()
        val signOut = gate()
        var fail = true
        start(
            auth,
            configure = { resource ->
                resource.verifyOrganization = {
                    if (fail) error("offline") else testOrganization(resource.identity.workspaceId)
                }
            },
        ) { model, resources ->
            assertEquals(Stage.Unavailable, model.stage)
            assertTrue(resources.first().closed)
            fail = false
            step { model.retry(model.state.generation) }
            assertEquals(Stage.Ready, model.stage)
            auth.signOutAction = { signOut.await() }
            model.signOut(model.state.generation)
            assertTrue(model.state.signingOut)
            assertFalse(resources.last().closed)
            step { signOut.complete(Unit) }
            assertTrue(model.state.signingOut)
            assertFalse(resources.last().closed)
            step { auth.state.value = AuthenticationState(initialized = true) }
            assertTrue(resources.last().closed)
            model.assertRetired(Stage.SignIn)
            assertFalse(model.state.signingOut)
        }
    }

    @Test
    fun signOutFailureKeepsTheCachedOwnerAndItsPendingVerification() {
        val auth = memberAuth()
        val verification = gate()
        auth.refreshAction = { verification.await() }
        checkSignOutRejection(auth) { model, resources, original, reply ->
            val cached = original.opening as OpeningWorkspace.Cached
            step { model.signOut(original.generation) }
            assertTrue(model.state.signingOut)
            step { reply.complete(Unit) }
            model.assertSignOutFailure(original)
            assertFalse(resources.single().closed)
            step { verification.complete(Unit) }
            assertSame(cached.chats, model.state.ready?.chats)
        }
    }

    @Test
    fun signOutFailureKeepsTheAuthorizedOwnerAndAllowsAnExplicitRetry() {
        val auth = TestAuthentication()
        var calls = 0
        checkSignOutRejection(auth, onStart = { calls++ }) { model, resources, original, reply ->
            step {
                model.signOut(original.generation)
                model.signOut(original.generation)
                model.chooseWorkspace("org-b", original.generation)
                model.retry(original.generation)
            }
            assertEquals(1, calls)
            assertTrue(model.state.signingOut)
            assertSame(original.ready, model.state.ready)
            step { reply.complete(Unit) }
            model.assertSignOutFailure(original)
            assertFalse(resources.single().closed)
            auth.signOutAction = {
                calls++
                auth.state.value = AuthenticationState(initialized = true)
            }
            step { model.signOut(original.generation) }
            assertEquals(2, calls)
            assertTrue(resources.single().closed)
            assertEquals(Stage.SignIn, model.stage)
        }
    }

    @Test
    fun workspaceAccessLossRetiresContentWhileSignOutKeepsWaitingForClerk() {
        val auth = TestAuthentication()
        val preferences = gate()
        val signOut = gate()
        var signOutRequests = 0
        auth.signOutAction = {
            signOutRequests++
            signOut.await()
            auth.state.value = AuthenticationState(initialized = true)
        }
        start(
            auth,
            configure = {
                it.update = {
                    preferences.await()
                    throw ApiFailure.Unauthenticated()
                }
            },
        ) { model, resources ->
            val original = model.state
            step { model.selectBlueHorizon() }
            step { model.signOut(original.generation) }
            assertTrue(model.state.signingOut)
            step { preferences.complete(Unit) }
            val removed = model.assertRetired(Stage.AccessRemoved)
            assertTrue(resources.single().closed)
            assertTrue(removed.signingOut)
            step { model.signOut(removed.generation) }
            assertEquals(1, signOutRequests)
            step { signOut.complete(Unit) }
            assertEquals(Stage.SignIn, model.stage)
            assertFalse(model.state.signingOut)
        }
    }

    @Test
    fun signOutFailureAfterPermissionsChangeKeepsTheRevalidatedWorkspace() {
        val auth = TestAuthentication()
        checkSignOutRejection(auth) { model, resources, original, signOut ->
            step { model.signOut(original.generation) }
            step { auth.setAccess(memberAccess()) }
            val revalidated = model.state
            assertEquals(Stage.Ready, revalidated.stage)
            assertTrue(resources.first().closed)
            assertFalse(resources.last().closed)
            assertTrue(revalidated.signingOut)
            assertNotEquals(original.ready?.identity, revalidated.ready?.identity)
            step { signOut.complete(Unit) }
            model.assertSignOutFailure(revalidated)
        }
    }

    @Test
    fun signOutFailureAfterAccountReplacementCannotRestoreTheOldWorkspace() {
        val auth = TestAuthentication()
        checkSignOutRejection(auth, nonCancellable = true) { model, resources, original, reply ->
            step { model.signOut(original.generation) }
            step { auth.state.value = testAuthenticationState("user-b", "session-b", "org-b") }
            val replacement = model.state
            assertTrue(resources.first().closed)
            assertEquals("user-b", replacement.ready?.identity?.userId)
            assertFalse(replacement.signingOut)
            step { reply.complete(Unit) }
            assertSame(replacement, model.state)
            assertFalse(resources.last().closed)
        }
    }
}

private typealias Stage = SessionStage

private typealias EntryFailure = SessionEntryFailure

private typealias Gate = CompletableDeferred<Unit>

private fun gate(): Gate = CompletableDeferred()

private fun <T> TestScope.step(action: () -> T): T = action().also { runCurrent() }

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
): SessionUiState = state.also {
    assertEquals(Stage.ChooseWorkspace, it.stage)
    assertEquals(expectedMemberships, it.memberships)
    assertEquals(expectedFailure, it.entryFailure)
}

private fun SessionModel.assertRetired(expectedStage: Stage): SessionUiState = state.also {
    assertEquals(expectedStage, it.stage)
    assertNull(it.ready)
}

private fun SessionModel.assertSignOutFailure(expected: SessionUiState) =
    assertEquals(expected.copy(signingOut = false, entryFailure = EntryFailure.SignOut), state)
