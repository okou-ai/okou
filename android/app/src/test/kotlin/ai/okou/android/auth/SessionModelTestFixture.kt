@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.auth

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.*
import ai.okou.android.chat.*
import ai.okou.android.entry.AppEntryInbox
import ai.okou.android.instructions.*
import ai.okou.android.preferences.*
import ai.okou.android.push.*
import ai.okou.android.remotedevices.RemoteDeviceDirectoryService
import ai.okou.android.settings.*
import ai.okou.android.share.IncomingShareInbox
import ai.okou.android.testImageContext
import ai.okou.android.web.AuthenticatedWebProfileStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.*
import androidx.test.core.app.ApplicationProvider
import java.io.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.*

@OptIn(ExperimentalCoroutinesApi::class)
abstract class SessionModelTestFixture : AppFilesFixture() {

    protected class Resource(
        val identity: WorkspaceIdentity,
        val tokens: WorkspaceTokenProvider,
        override val composer: ChatComposerService,
        override val realtime: TestRealtimeService = TestRealtimeService(),
        chats: TestChatBackend = TestChatService(),
    ) : WorkspaceSession {
        var closed = false
        private val canonical =
            CanonicalWorkspaceSession(
                identity,
                offlineWorkspaceTokens,
                ::testImageContext,
                TEST_APP_VERSION,
            )
        override val search: WorkspaceSearchService = EmptyWorkspaceSearchService
        override val chatList: ChatListService = chats
        override val conversation: RunControlService = chats
        override val historyWarming: ChatHistoryWarmingService = chats
        override val artifacts = canonical.artifacts
        override var remoteDevices: RemoteDeviceActionService? = null
        override var remoteDeviceDirectory: RemoteDeviceDirectoryService? = null
        override var conversationActions: WorkspaceConversationActionService? = null
        override var connectors: ai.okou.android.connectors.ConnectorService? = null
        override var forYou: ai.okou.android.foryou.ForYouService? = null
        override var mailDrafts: ai.okou.android.chat.MailDraftService? = null

        fun enableMailDrafts() {
            mailDrafts = canonical.mailDrafts
        }

        var verifyOrganization = suspend { testOrganization(identity.workspaceId) }
        var loadPreferences = suspend { testPreferences() }
        var update: suspend () -> Unit = {}

        override suspend fun organization() = verifyOrganization()

        override var settings: WorkspaceSettingsService =
            TestWorkspaceSettingsService(canonical.settings)
        override val personalInstructions = TestPersonalInstructionsService()
        override val memberPreferences =
            object : MemberPreferencesService {
                override suspend fun preferences() = loadPreferences()

                override suspend fun updatePreferences(update: MemberPreferencesUpdate) =
                    preferences().also { this@Resource.update() }
            }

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
        authenticatedWebProfileStore: AuthenticatedWebProfileStore? = null,
        incomingShares: IncomingShareInbox? = null,
        appEntries: AppEntryInbox? = null,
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
                testChatCacheStore(cacheDirectory, dispatcher).useCache { cache ->
                    val directory = journalDirectory ?: temporary.newFolder()
                    val journal = ComposerJournalStore(context, directory, dispatcher)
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
                        val preferences = prefsStore("default-model.preferences_pb")
                        val defaultModelStore = DefaultModelStore(preferences, backgroundScope)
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
                                    authenticatedWebProfileStore = authenticatedWebProfileStore,
                                    incomingShares = incomingShares,
                                    appEntries = appEntries,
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

internal suspend fun ViewModelStore.clearAndJoin() {
    val jobs = keys().mapNotNull { key -> get(key)?.viewModelScope?.coroutineContext?.get(Job) }
    clear()
    jobs.forEach { it.join() }
}
