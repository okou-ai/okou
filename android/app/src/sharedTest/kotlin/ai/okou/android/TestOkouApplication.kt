package ai.okou.android

import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.Organization
import ai.okou.android.api.generated.OrganizationRole
import ai.okou.android.api.generated.SendRequest
import ai.okou.android.auth.Authentication
import ai.okou.android.auth.AuthenticationState
import ai.okou.android.auth.CanonicalWorkspaceSession
import ai.okou.android.auth.MembershipAccess
import ai.okou.android.auth.NativeAccount
import ai.okou.android.auth.NativeSession
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.WorkspaceInvitation
import ai.okou.android.auth.WorkspaceMembership
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.chat.ChatComposerService
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.RealtimeService
import ai.okou.android.chat.RunControlService
import ai.okou.android.connectors.ConnectorService
import ai.okou.android.entry.OkouDynamicShortcutPublisher
import ai.okou.android.foryou.ForYouService
import ai.okou.android.instructions.PersonalInstructionsDraftStore
import ai.okou.android.instructions.PersonalInstructionsService
import ai.okou.android.preferences.MemberColorTheme
import ai.okou.android.preferences.MemberLocale
import ai.okou.android.preferences.MemberPreferences
import ai.okou.android.preferences.MemberPreferencesUpdate
import ai.okou.android.preferences.MemberTheme
import ai.okou.android.push.AndroidNotificationReconciler
import ai.okou.android.push.AndroidPushRegistrar
import ai.okou.android.push.AndroidPushService
import ai.okou.android.push.AndroidPushStore
import ai.okou.android.push.PushNotificationReconcileRequest
import ai.okou.android.push.PushNotificationReconcileResponse
import ai.okou.android.push.PushRegistrationRequest
import ai.okou.android.push.PushTokenResult
import ai.okou.android.push.PushUnregistrationRequest
import ai.okou.android.settings.DefaultModelPreference
import ai.okou.android.settings.DefaultModelPreferenceUpdate
import ai.okou.android.settings.EnabledFeatureSwitches
import ai.okou.android.settings.ModelUsageRange
import ai.okou.android.settings.UserModelCatalog
import ai.okou.android.updates.AppUpdates
import ai.okou.android.updates.UpdateInfo
import ai.okou.android.updates.UpdateRecord
import ai.okou.android.updates.UpdateRelease
import ai.okou.android.updates.UpdateService
import ai.okou.android.updates.UpdateStore
import ai.okou.android.widget.StatusChatsWidgetPublisher
import ai.okou.android.widget.WidgetSnapshotStore
import ai.okou.android.workflows.WorkflowService
import androidx.media3.common.Player
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.disk.DiskCache
import coil3.imageDecoderEnabled
import coil3.request.allowHardware
import java.io.File
import java.util.UUID
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import okio.Path.Companion.toOkioPath

internal const val TEST_APP_VERSION = "1.2.3"

internal val FILE_PROVIDER_SUFFIXES = listOf("chat-attachments", "artifact-shares")

internal fun testImageContext(): android.content.Context =
    androidx.test.core.app.ApplicationProvider.getApplicationContext()

internal open class TestAndroidPushService : AndroidPushService {
    override suspend fun register(session: NativeSession, request: PushRegistrationRequest) = Unit

    override suspend fun unregister(session: NativeSession, request: PushUnregistrationRequest) =
        Unit

    override suspend fun reconcile(
        session: NativeSession,
        request: PushNotificationReconcileRequest,
    ) = PushNotificationReconcileResponse(emptyList())
}

/** Compiled only into host/device tests. Production has no authentication bypass switch. */
open class TestOkouApplication : OkouApplication() {
    private var ownedImageLoader: coil3.ImageLoader? = null
    private var testPushScope: kotlinx.coroutines.CoroutineScope? = null
    private val testMediaDirectory by lazy { cacheDir.resolve("test-media-${UUID.randomUUID()}") }
    private val testPdfDirectory by lazy { cacheDir.resolve("test-pdfs-${UUID.randomUUID()}") }
    private val testZipDirectory by lazy { cacheDir.resolve("test-zips-${UUID.randomUUID()}") }
    var mediaPlayerFactory: ((android.content.Context, Boolean) -> Player)? = null

    override fun mediaCacheDirectory(): File = testMediaDirectory

    override fun pdfCacheDirectory(): File = testPdfDirectory

    override fun zipCacheDirectory(): File = testZipDirectory

    override fun createMediaPlayer(context: android.content.Context, video: Boolean): Player =
        mediaPlayerFactory?.invoke(context, video) ?: super.createMediaPlayer(context, video)

    @OptIn(DelicateCoilApi::class)
    override fun onCreate() {
        // Robolectric recreates applications within a JVM; Coil's singleton is process-global.
        SingletonImageLoader.reset()
        super.onCreate()
        prepareTestApplicationPermissions(this)
        if (!isIsolatedProcess()) attachTestFileProviders()
    }

    private fun attachTestFileProviders() {
        // FileProvider caches paths statically across Robolectric tests despite fresh cacheDirs.
        for (suffix in FILE_PROVIDER_SUFFIXES) {
            val authority = "$packageName.$suffix"
            checkNotNull(contentResolver.acquireContentProviderClient(authority)).close()
        }
    }

    override fun newImageLoader(context: android.content.Context): coil3.ImageLoader =
        super.newImageLoader(context).also { ownedImageLoader = it }

    @OptIn(DelicateCoilApi::class)
    override fun onTerminate() {
        incomingShares.clear()
        notificationTaps.clear()
        appEntries.clear()
        shutdownHomeScreenSyncIfInitialized()
        dynamicShortcutsOverride = null
        widgetSnapshotStoreOverride = null
        widgetSnapshotPublisherOverride = null
        pushRegistrarOverride = null
        notificationReconcilerOverride = null
        testPushScope?.cancel()
        testPushScope = null
        releaseMediaCacheIfInitialized()
        shutdownPdfDiskCacheIfInitialized()
        shutdownZipDiskCacheIfInitialized()
        ownedImageLoader?.shutdown()
        ownedImageLoader?.diskCache?.shutdown()
        SingletonImageLoader.reset()
        super.onTerminate()
    }

    override fun configureImageLoader(
        builder: coil3.ImageLoader.Builder,
    ): coil3.ImageLoader.Builder =
        builder.imageDecoderEnabled(false).allowHardware(false).diskCache {
            DiskCache.Builder()
                .directory(cacheDir.resolve("test-images-${UUID.randomUUID()}").toOkioPath())
                .maxSizeBytes(256L * 1024 * 1024)
                .build()
        }

    override fun startCrashReporting() = Unit

    override fun startPushRegistration() = Unit

    private fun ensureTestPushScope(): kotlinx.coroutines.CoroutineScope =
        testPushScope
            ?: kotlinx.coroutines
                .CoroutineScope(
                    kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO,
                )
                .also { testPushScope = it }

    var pushRegistrarOverride: AndroidPushRegistrar? = null
    override val pushRegistrar: AndroidPushRegistrar
        get() = pushRegistrarOverride ?: super.pushRegistrar

    var dynamicShortcutsOverride: OkouDynamicShortcutPublisher? = null
    override val dynamicShortcuts: OkouDynamicShortcutPublisher
        get() = dynamicShortcutsOverride ?: super.dynamicShortcuts

    var widgetSnapshotStoreOverride: WidgetSnapshotStore? = null
    override val widgetSnapshotStore: WidgetSnapshotStore
        get() = widgetSnapshotStoreOverride ?: super.widgetSnapshotStore

    var widgetSnapshotPublisherOverride: StatusChatsWidgetPublisher? = null
    override val widgetSnapshotPublisher: StatusChatsWidgetPublisher
        get() = widgetSnapshotPublisherOverride ?: super.widgetSnapshotPublisher

    var notificationReconcilerOverride: AndroidNotificationReconciler? = null
    override val notificationReconciler: AndroidNotificationReconciler
        get() = notificationReconcilerOverride ?: super.notificationReconciler

    private val testPushService = TestAndroidPushService()

    override fun createPushRegistrar(): AndroidPushRegistrar {
        val scope = ensureTestPushScope()
        return AndroidPushRegistrar(
            authentication = authentication,
            store =
                AndroidPushStore.create(scope) {
                    noBackupFilesDir.resolve("test-push-${UUID.randomUUID()}.preferences_pb")
                },
            service = testPushService,
            tokenProvider = { PushTokenResult.Unavailable },
            apiOrigin = BuildConfig.API_ORIGIN,
            applicationId = null,
            notificationsEnabled = { false },
            ensureChannel = {},
            scope = scope,
        )
    }

    override fun createNotificationReconciler(): AndroidNotificationReconciler =
        AndroidNotificationReconciler(
            authentication = authentication,
            service = testPushService,
            tray = notificationTray,
            scope = ensureTestPushScope(),
        )

    var updateService: UpdateService? = null
    var updateOwner: AppUpdates? = null
    override val updates
        get() = updateOwner ?: testUpdates

    private val testUpdates by lazy {
        val service =
            object : UpdateService {
                override suspend fun initialize(retainedRelease: UpdateRelease?) {
                    updateService?.initialize(retainedRelease)
                }

                override suspend fun check() =
                    updateService?.check()
                        ?: UpdateInfo(
                            null,
                            UpdateRelease(
                                installedVersion.name,
                                24,
                                1,
                                "0".repeat(64),
                                "https://static.okou.io/unused",
                                "",
                            ),
                        )

                override suspend fun recover(release: UpdateRelease) =
                    updateService?.recover(release)

                override suspend fun download(
                    release: UpdateRelease,
                    progress: (Long) -> Unit,
                ): File = checkNotNull(updateService).download(release, progress)

                override fun close() {
                    updateService?.close()
                }
            }
        AppUpdates(
            service,
            object : UpdateStore {
                override suspend fun load(): UpdateRecord? = null

                override suspend fun save(record: UpdateRecord) = Unit
            },
            installedVersion.name,
            android.os.Build.VERSION.SDK_INT,
        )
    }
    var chatService: WorkspaceSession? = null
    var captureSearch: ai.okou.android.chat.WorkspaceFileSearch? = null
    protected var testChats: TestChatBackend = TestChatService()
    var forYouService: ForYouService? = null
    var workflows: WorkflowService? = null
    var initialPreferences: MemberPreferences? = null
    internal var preferenceWrite:
        suspend (MemberPreferencesUpdate, () -> MemberPreferences) -> MemberPreferences =
        { _, save ->
            save()
        }
    var workspaceRole = OrganizationRole.MEMBER
    var workspaceComputerLimit = 5L
    var remoteDeviceDirectoryService: ai.okou.android.remotedevices.RemoteDeviceDirectoryService? =
        null
    var connectorService: ConnectorService? = null
    var searchService: ai.okou.android.chat.WorkspaceSearchService = EmptyWorkspaceSearchService
    var realtimeService: RealtimeService = TestRealtimeService()
    var composerService: ChatComposerService = TestChatComposerService()
    var journalStore: ComposerJournalStore? = null
    var controlService: RunControlService? = null
    var recoveryService: ai.okou.android.chat.AssistantRecoveryService =
        TestAssistantRecoveryService()
    override val composerJournal
        get() = journalStore ?: super.composerJournal

    var instructionsService: PersonalInstructionsService? = null
    internal var proactivePreferencesService:
        ai.okou.android.settings.ProactivePreferencesService? =
        null
    var instructionsStore: PersonalInstructionsDraftStore? = null
    override val instructionsDrafts
        get() = instructionsStore ?: super.instructionsDrafts

    // External API fixture data survives a new Activity/session owner, as the real server does.
    private val preferences = mutableMapOf<Triple<String, String, String>, MemberPreferences>()

    fun snapshotApiPreferences() = preferences.toMap()

    fun restoreApiPreferences(saved: Map<Triple<String, String, String>, MemberPreferences>) {
        preferences.clear()
        preferences.putAll(saved)
    }

    override fun createAuthentication(): Authentication = TestAuthentication()

    override fun createWorkspaceSession(
        identity: WorkspaceIdentity,
        tokens: WorkspaceTokenProvider,
    ): WorkspaceSession {
        val key = Triple(identity.apiOrigin, identity.userId, identity.workspaceId)
        fun stored() = preferences.getOrPut(key) { initialPreferences ?: testPreferences() }
        val fixture = chatService
        val chats =
            if (fixture == null) testChats
            else object : TestChatBackend, WorkspaceSession by fixture {}
        val canonical = lazy {
            CanonicalWorkspaceSession(identity, tokens, { this }, installedVersion.name)
        }
        return object :
            WorkspaceSession,
            ai.okou.android.chat.AssistantRecoveryService by recoveryService,
            RealtimeService by realtimeService,
            TestChatBackend by chats,
            ai.okou.android.chat.WorkspaceSearchService by searchService,
            ChatComposerService by composerService {

            override val artifacts = (fixture ?: canonical.value).artifacts
            override val conversationSharing = fixture?.conversationSharing
            override val conversationRunUsage = fixture?.conversationRunUsage
            override val forYou = forYouService
            override val workflowService = workflows
            override val connectors = connectorService
            override val conversationActions = fixture?.conversationActions
            override val mailDrafts = fixture?.mailDrafts
            override val browserAuthorizations = fixture?.browserAuthorizations
            override val browserSessions = fixture?.browserSessions
            override val browserUserActions = fixture?.browserUserActions
            override val bankingActions = fixture?.bankingActions
            override val memberConfirmations = fixture?.memberConfirmations
            override val remoteDevices = fixture?.remoteDevices
            override val remoteDeviceDirectory = remoteDeviceDirectoryService
            override val workspaceFileSearch = captureSearch
            override val proactivePreferences = proactivePreferencesService

            override suspend fun usagePackCredits() =
                (fixture ?: canonical.value).usagePackCredits()

            override suspend fun orgMembers() = (fixture ?: canonical.value).orgMembers()

            override suspend fun subscriptionTokenUsage(
                range: ModelUsageRange,
                timezone: String,
            ) = (fixture ?: canonical.value).subscriptionTokenUsage(range, timezone)

            override suspend fun usageRecord(
                range: ModelUsageRange,
                timezone: String,
                page: Int,
                pageSize: Int,
            ) = (fixture ?: canonical.value).usageRecord(range, timezone, page, pageSize)

            override suspend fun usageMembers(
                range: ModelUsageRange,
                timezone: String,
            ) = (fixture ?: canonical.value).usageMembers(range, timezone)

            override suspend fun userModels() =
                if (recoveryService !is TestAssistantRecoveryService) recoveryService.userModels()
                else
                    fixture?.userModels()
                        ?: UserModelCatalog(
                            DefaultModelPreference(
                                null,
                                null,
                                emptyMap(),
                            ),
                            emptyList(),
                        )

            override suspend fun updateDefaultModelPreference(
                update: DefaultModelPreferenceUpdate,
            ) = (fixture ?: canonical.value).updateDefaultModelPreference(update)

            override suspend fun featureSwitches() =
                fixture?.featureSwitches() ?: EnabledFeatureSwitches(emptyList())

            override suspend fun labFeatureSwitches() =
                (fixture ?: canonical.value).labFeatureSwitches()

            override suspend fun updateFeatureSwitches(switches: Map<String, Boolean>) =
                (fixture ?: canonical.value).updateFeatureSwitches(switches)

            override suspend fun resetFeatureSwitches() =
                (fixture ?: canonical.value).resetFeatureSwitches()

            override val modelAccountService
                get() = (fixture ?: canonical.value).modelAccountService

            override suspend fun activateModelAccount(accountId: String) =
                (fixture ?: canonical.value).activateModelAccount(accountId)

            override suspend fun emailSubscription() =
                checkNotNull(fixture) { "No email subscription backend in this fixture" }
                    .emailSubscription()

            override suspend fun updateEmailSubscription(subscribed: Boolean) =
                checkNotNull(fixture) { "No email subscription backend in this fixture" }
                    .updateEmailSubscription(subscribed)

            override suspend fun sendControl(request: SendRequest) =
                checkNotNull(controlService) { "No control backend in this external fixture" }
                    .sendControl(request)

            override suspend fun personalInstructions() =
                checkNotNull(instructionsService).personalInstructions()

            override suspend fun updatePersonalInstructions(content: String, ifVersion: String) =
                checkNotNull(instructionsService).updatePersonalInstructions(content, ifVersion)

            override suspend fun organization() =
                testOrganization(identity.workspaceId)
                    .copy(role = workspaceRole, computerLimit = workspaceComputerLimit)

            override suspend fun preferences() = stored()

            override suspend fun updatePreferences(
                update: MemberPreferencesUpdate,
            ): MemberPreferences =
                preferenceWrite(update) {
                    val updated =
                        stored()
                            .copy(
                                timezone = update.timezone ?: stored().timezone,
                                colorTheme = update.colorTheme ?: stored().colorTheme,
                                locale = update.locale ?: stored().locale,
                                theme = update.theme ?: stored().theme,
                            )
                    preferences[key] = updated
                    updated
                }

            override fun close() {
                if (canonical.isInitialized()) canonical.value.close()
            }
        }
    }
}

class PendingAuthenticationApplication : TestOkouApplication() {
    override fun createAuthentication(): Authentication = TestAuthentication(AuthenticationState())
}

class TestAuthentication(initial: AuthenticationState = testAuthenticationState()) :
    Authentication {
    override val state = MutableStateFlow(initial)
    override val account = MutableStateFlow<NativeAccount?>(null)
    var available =
        listOf(
            WorkspaceMembership("org-a", "Workspace A", "org:member"),
            WorkspaceMembership("org-b", "Workspace B", "org:member"),
        )
    var refreshAction: suspend (NativeSession) -> Unit = {}
    var refreshedMembership: (NativeSession) -> MembershipAccess? = { expected ->
        state.value.membershipAccess?.firstOrNull { it.workspaceId == expected.workspaceId }
    }
    var cachedMembership: (NativeSession) -> WorkspaceMembership? = { null }
    var canCreateWorkspaceValue = false
    var canCreateWorkspaceAction: (NativeSession) -> Boolean = { canCreateWorkspaceValue }
    var membershipsAction: suspend () -> List<WorkspaceMembership> = { available }
    var pendingInvitationsList = emptyList<WorkspaceInvitation>()
    var pendingInvitationsAction: suspend (NativeSession) -> List<WorkspaceInvitation> = {
        pendingInvitationsList
    }
    private var createdWorkspaceSequence = 0
    var acceptInvitationAction: suspend (NativeSession, String) -> String = { _, invitationId ->
        val invitation =
            pendingInvitationsList.firstOrNull { it.id == invitationId }
                ?: error("Unknown invitation $invitationId")
        pendingInvitationsList = pendingInvitationsList.filterNot { it.id == invitationId }
        if (available.none { it.id == invitation.workspaceId }) {
            available =
                available +
                    WorkspaceMembership(
                        invitation.workspaceId,
                        invitation.workspaceName,
                        invitation.role,
                        invitation.uploadedImageUrl,
                    )
        }
        invitation.workspaceId
    }
    var createWorkspaceAction: suspend (NativeSession, String, Boolean) -> WorkspaceMembership =
        { _, name, _ ->
            val created =
                WorkspaceMembership(
                    id = "org-created-${++createdWorkspaceSequence}",
                    name = name,
                    role = "org:admin",
                )
            available = available + created
            created
        }
    var tokenAction: suspend (NativeSession) -> String? = { "test-token" }
    var renewTokenAction: suspend (NativeSession) -> String? = { tokenAction(it) }
    var sessionTokenAction: suspend (String, String) -> String? = { userId, sessionId ->
        super.sessionToken(userId, sessionId)
    }
    var renewSessionTokenAction: suspend (String, String) -> String? = { userId, sessionId ->
        super.renewSessionToken(userId, sessionId)
    }
    var selectAction: suspend (NativeSession, String) -> Unit = { session, id ->
        state.value =
            state.value.copy(
                session = session.copy(workspaceId = id, active = true, choosingWorkspace = false),
                complete = true,
            )
    }
    var reverifyAction: suspend (NativeSession) -> Unit = {}
    var signOutAction: suspend (NativeSession) -> Unit = {
        state.value = AuthenticationState(initialized = true)
    }
    var initializeAction: () -> Unit = {}

    override fun initialize() = initializeAction()

    override suspend fun refresh(expected: NativeSession): MembershipAccess? {
        refreshAction(expected)
        return refreshedMembership(expected)
    }

    override fun cachedWorkspaceMembership(expected: NativeSession) = cachedMembership(expected)

    override fun canCreateWorkspace(expected: NativeSession): Boolean =
        canCreateWorkspaceAction(expected)

    override suspend fun memberships(expected: NativeSession) = membershipsAction()

    override suspend fun pendingInvitations(expected: NativeSession): List<WorkspaceInvitation> =
        pendingInvitationsAction(expected)

    override suspend fun acceptInvitation(expected: NativeSession, invitationId: String): String =
        acceptInvitationAction(expected, invitationId)

    override suspend fun createWorkspace(
        expected: NativeSession,
        name: String,
        deterministicSlug: Boolean,
    ): WorkspaceMembership = createWorkspaceAction(expected, name, deterministicSlug)

    override suspend fun token(expected: NativeSession) = tokenAction(expected)

    override suspend fun renewToken(expected: NativeSession) = renewTokenAction(expected)

    override suspend fun sessionToken(userId: String, sessionId: String) =
        sessionTokenAction(userId, sessionId)

    override suspend fun renewSessionToken(userId: String, sessionId: String) =
        renewSessionTokenAction(userId, sessionId)

    override suspend fun selectWorkspace(expected: NativeSession, workspaceId: String) =
        selectAction(expected, workspaceId)

    override suspend fun reverify(expected: NativeSession) = reverifyAction(expected)

    override suspend fun signOut(expected: NativeSession) = signOutAction(expected)
}

fun testAuthenticationState(
    user: String = "user-a",
    session: String = "session-a",
    workspace: String? = "org-a",
) =
    AuthenticationState(
        initialized = true,
        session = NativeSession(user, session, workspace, active = true),
        complete = true,
    )

fun testOrganization(workspace: String = "org-a") =
    Organization(
        workspace,
        "Workspace ${workspace.last().uppercaseChar()}",
        tier = "pro",
        computerLimit = 5L,
        role = OrganizationRole.MEMBER,
    )

fun testPreferences() =
    MemberPreferences(
        timezone = "UTC",
        locale = MemberLocale.EN_US,
        supportedLocales = MemberLocale.entries,
        theme = MemberTheme.SYSTEM,
        colorTheme = MemberColorTheme.DEFAULT,
    )

const val TEST_PREFERENCES =
    """{"timezone":"UTC","locale":"en-US","supportedLocales":["en-US","pt-BR","ja-JP","ko-KR","id-ID","de-DE","es-ES","it-IT","fr-FR","hi-IN","zh-Hans","zh-Hant"],"sendMode":"enter","cloudBrowserEnabledByDefault":true,"theme":"system","colorTheme":"default","presentationFormat":null,"forYouCoverId":null,"debugRunUntil":null,"memoryInitialized":true}"""
