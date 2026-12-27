package ai.okou.android.auth

import ai.okou.android.BuildConfig
import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.SignedTransferClient
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.ChatMessageSearchResponseResultsItemMatchedMessageRole
import ai.okou.android.api.generated.CreateConversationShareRequest
import ai.okou.android.api.generated.FollowupSuggestionFollowupKind
import ai.okou.android.api.generated.FollowupSuggestionStatus
import ai.okou.android.api.generated.OrgMembersMembersItemRole
import ai.okou.android.api.generated.Organization
import ai.okou.android.api.generated.RelatedCommunicatingChatsItemsItemStatus
import ai.okou.android.api.generated.RelatedCreatedChatsItemsItemStatus
import ai.okou.android.api.generated.RunActivitySummaryStatus
import ai.okou.android.api.generated.SendRequest
import ai.okou.android.api.generated.UpdateConversationShareVisibilityRequest
import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.artifacts.ArtifactService
import ai.okou.android.artifacts.ArtifactWorkspaceResources
import ai.okou.android.artifacts.ChatUploadGrant
import ai.okou.android.artifacts.RelatedChatResource
import ai.okou.android.artifacts.WorkflowResource
import ai.okou.android.chat.ArtifactMarkdownDocument
import ai.okou.android.chat.AssistantRecoveryService
import ai.okou.android.chat.CanonicalChatComposerService
import ai.okou.android.chat.CanonicalChatListService
import ai.okou.android.chat.CanonicalRealtimeService
import ai.okou.android.chat.CanonicalRemoteDeviceActionService
import ai.okou.android.chat.ChatComposerService
import ai.okou.android.chat.ChatHistoryWarmingService
import ai.okou.android.chat.ChatListService
import ai.okou.android.chat.ChromeProfileDiscovery
import ai.okou.android.chat.ComposerWorkspaceFile
import ai.okou.android.chat.ComputerChromeProfile
import ai.okou.android.chat.ConversationFollowup
import ai.okou.android.chat.ConversationFollowupKind
import ai.okou.android.chat.ConversationRunUsageService
import ai.okou.android.chat.ConversationShareService
import ai.okou.android.chat.HistoryBatch
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.chat.HistoryPage
import ai.okou.android.chat.RealtimeService
import ai.okou.android.chat.RemoteDeviceActionService
import ai.okou.android.chat.ResponseFeedbackService
import ai.okou.android.chat.RunControlService
import ai.okou.android.chat.SearchArtifactHit
import ai.okou.android.chat.SearchArtifactPage
import ai.okou.android.chat.SearchMessageHit
import ai.okou.android.chat.WorkspaceConversationActionService
import ai.okou.android.chat.WorkspaceFileSearch
import ai.okou.android.chat.WorkspaceSearchService
import ai.okou.android.chat.downloadChatArchive
import ai.okou.android.chat.markdownTimeFormat
import ai.okou.android.chat.readHistoryNdjson
import ai.okou.android.chat.toHistoryBatch
import ai.okou.android.chat.toHistoryPage
import ai.okou.android.chat.workspaceSearchMessageExcerpt
import ai.okou.android.connectors.ConnectorService
import ai.okou.android.instructions.PersonalInstructionsService
import ai.okou.android.preferences.MemberLocale
import ai.okou.android.preferences.MemberPreferencesService
import ai.okou.android.preferences.initialLocale
import ai.okou.android.remotedevices.AndroidNodeHostController
import ai.okou.android.remotedevices.AppHostVisibilityTracker
import ai.okou.android.remotedevices.CanonicalRemoteDeviceDirectoryService
import ai.okou.android.remotedevices.CloudComputersMemberUsage
import ai.okou.android.remotedevices.CloudComputersUsage
import ai.okou.android.remotedevices.RemoteDeviceDirectoryService
import ai.okou.android.remotedevices.RemoteDeviceWorkspaceResources
import ai.okou.android.remotedevices.ThisPhone
import ai.okou.android.remotedevices.WorkspaceMemberSummary
import ai.okou.android.settings.BuiltInToolsService
import ai.okou.android.settings.CanonicalWorkspaceSettingsService
import ai.okou.android.settings.ProactivePreferencesService
import ai.okou.android.settings.WorkspaceMemberProfile
import ai.okou.android.settings.WorkspaceSettingsService
import ai.okou.android.workflows.WorkflowService
import ai.okou.android.workflows.workflowDisplayTitle
import java.io.Closeable
import java.util.Locale
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl

interface WorkspaceSession :
    Closeable,
    ChatHistoryWarmingService,
    PersonalInstructionsService,
    MemberPreferencesService,
    WorkspaceSettingsService,
    RealtimeService,
    RunControlService,
    WorkspaceSearchService,
    AssistantRecoveryService {
    val chatList: ChatListService
    val artifacts: ArtifactService
    val composer: ChatComposerService
    val conversationSharing: ConversationShareService?
        get() = null

    val conversationRunUsage: ConversationRunUsageService?
        get() = null

    val forYou: ai.okou.android.foryou.ForYouService?
        get() = null

    val connectors: ConnectorService?
        get() = null

    val conversationActions: WorkspaceConversationActionService?
        get() = null

    val gmailAttachments: ai.okou.android.chat.GmailAttachmentService?
        get() = null

    val gmailTriggers: ai.okou.android.chat.GmailTriggerService?
        get() = null

    val mailDrafts: ai.okou.android.chat.MailDraftService?
        get() = null

    val browserAuthorizations: ai.okou.android.chat.BrowserAuthorizationService?
        get() = null

    val browserSessions: ai.okou.android.chat.BrowserSessionService?
        get() = null

    val browserUserActions: ai.okou.android.chat.BrowserUserActionService?
        get() = null

    val memberConfirmations: ai.okou.android.chat.MemberConfirmationService?
        get() = null

    val workflowService: WorkflowService?
        get() = null

    val remoteDevices: RemoteDeviceActionService?
        get() = null

    val remoteDeviceDirectory: RemoteDeviceDirectoryService?
        get() = null

    val workspaceFileSearch: WorkspaceFileSearch?
        get() = null

    val chromeProfileDiscovery: ChromeProfileDiscovery?
        get() = null

    val thisPhone: ThisPhone?
        get() = null

    suspend fun organization(): Organization

    /**
     * Safe to call on Main. Stop accepting work and initiate cancellation before returning.
     * Transport owners release sockets on their own workers.
     */
    override fun close()
}

fun interface WorkspaceSessionFactory {
    fun create(identity: WorkspaceIdentity, tokens: WorkspaceTokenProvider): WorkspaceSession
}

private class WorkspaceSessionCore(
    val identity: WorkspaceIdentity,
    val imageContext: () -> android.content.Context,
    val transport: ApiTransport,
    val api: ApiClient,
    val realtime: CanonicalRealtimeService,
    val settingsService: CanonicalWorkspaceSettingsService,
    val preferencesService: MemberPreferencesService,
    val instructionsService: PersonalInstructionsService,
) {
    companion object {
        fun create(
            identity: WorkspaceIdentity,
            tokens: WorkspaceTokenProvider,
            imageContext: () -> android.content.Context,
            appVersion: String,
            locale: MemberLocale,
            timezone: String?,
            onUpdateRequired: (RequiredUpdate) -> Unit,
        ): WorkspaceSessionCore {
            val apiOrigin = identity.apiOrigin.toHttpUrl()
            val transport =
                ApiTransport(
                    apiOrigin,
                    tokens,
                    version = appVersion,
                    onUpdateRequired = onUpdateRequired,
                    allowLoopbackCleartext = BuildConfig.DEBUG,
                )
            val api = ApiClient(transport)
            val realtime =
                CanonicalRealtimeService(identity.userId, identity.workspaceId, api::realtimeToken)
            val settingsService =
                CanonicalWorkspaceSettingsService(
                    transport,
                    apiOrigin,
                    readOrgMembers = {
                        api.orgMembers().members.map { member ->
                            WorkspaceMemberProfile(
                                userId = member.userId,
                                email = member.email,
                                firstName = member.firstName,
                                lastName = member.lastName,
                                imageUrl = member.imageUrl,
                            )
                        }
                    },
                )
            return WorkspaceSessionCore(
                identity = identity,
                imageContext = imageContext,
                transport = transport,
                api = api,
                realtime = realtime,
                settingsService = settingsService,
                preferencesService = settingsService.memberPreferences(locale, timezone),
                instructionsService = settingsService.personalInstructions(identity),
            )
        }
    }
}

class CanonicalWorkspaceSession
private constructor(
    private val core: WorkspaceSessionCore,
    private val hostVisibility: AppHostVisibilityTracker?,
    override val responseFeedback: ResponseFeedbackService?,
) :
    WorkspaceSession,
    ConversationShareService,
    WorkspaceSettingsService by core.settingsService,
    MemberPreferencesService by core.preferencesService,
    PersonalInstructionsService by core.instructionsService,
    RealtimeService by core.realtime {
    constructor(
        identity: WorkspaceIdentity,
        tokens: WorkspaceTokenProvider,
        imageContext: () -> android.content.Context,
        appVersion: String,
        locale: MemberLocale = initialLocale(Locale.getDefault()),
        timezone: String? = initialTimezone(),
        onUpdateRequired: (RequiredUpdate) -> Unit = {},
        hostVisibility: AppHostVisibilityTracker? = null,
        responseFeedback: ResponseFeedbackService? = null,
    ) : this(
        WorkspaceSessionCore.create(
            identity = identity,
            tokens = tokens,
            imageContext = imageContext,
            appVersion = appVersion,
            locale = locale,
            timezone = timezone,
            onUpdateRequired = onUpdateRequired,
        ),
        hostVisibility = hostVisibility,
        responseFeedback = responseFeedback,
    )

    private val identity = core.identity
    private val imageContext = core.imageContext
    private val transport = core.transport
    private val api = core.api
    private val settingsService = core.settingsService

    override val forYou: ai.okou.android.foryou.ForYouService by lazy {
        ai.okou.android.foryou.CanonicalForYouService(
            api,
            workflowService::enableAutomationIfDisabled,
        )
    }

    override val conversationSharing: ConversationShareService
        get() = this

    override val conversationRunUsage = ConversationRunUsageService { threadId, runIds ->
        api.chatThreadUsage(threadId, runIds).runs.associate { it.runId to it.usage }
    }

    override val proactivePreferences: ProactivePreferencesService
        get() = settingsService.proactivePreferences

    override val builtInTools: BuiltInToolsService
        get() = settingsService.builtInTools

    override val connectors = ConnectorService(transport, api::reverify)
    override val workflowService = WorkflowService(transport)
    override val conversationActions =
        WorkspaceConversationActionService(
            api,
            readBilling = settingsService::recoveryBilling,
            readSubscription = settingsService::personalSubscription,
            resetSubscription = settingsService::resetSubscription,
        )
    override val memberConfirmations =
        ai.okou.android.chat.MemberConfirmationService(connectors.memberConfirmations)
    override val gmailAttachments = ai.okou.android.chat.GmailAttachmentService(transport)
    override val gmailTriggers = ai.okou.android.chat.GmailTriggerService(transport)
    override val mailDrafts: ai.okou.android.chat.MailDraftService =
        ai.okou.android.chat.CanonicalMailDraftService(transport)
    override val remoteDevices: RemoteDeviceActionService =
        CanonicalRemoteDeviceActionService(transport, api::reverify)
    private val remoteDeviceWorkspaceResources =
        object : RemoteDeviceWorkspaceResources {
            override suspend fun orgMembers(): List<WorkspaceMemberSummary> =
                api.orgMembers().members.map { member ->
                    WorkspaceMemberSummary(
                        userId = member.userId,
                        email = member.email,
                        firstName = member.firstName,
                        lastName = member.lastName,
                        imageUrl = member.imageUrl,
                        isAdmin = member.role == OrgMembersMembersItemRole.ADMIN,
                    )
                }

            override suspend fun cloudComputersUsage(): CloudComputersUsage {
                val concurrency = api.runsQueue().concurrency
                return CloudComputersUsage(
                    limit = concurrency.limit.toInt(),
                    active = concurrency.active.toInt(),
                    available = concurrency.available.toInt(),
                    memberUsage =
                        concurrency.memberUsage.map { usage ->
                            CloudComputersMemberUsage(
                                userId = usage.userId,
                                displayName = usage.displayName,
                                active = usage.active.toInt(),
                            )
                        },
                )
            }
        }
    override val remoteDeviceDirectory: RemoteDeviceDirectoryService =
        CanonicalRemoteDeviceDirectoryService(
            transport = transport,
            reverify = api::reverify,
            workspaceResources = remoteDeviceWorkspaceResources,
        )
    override val workspaceFileSearch = WorkspaceFileSearch { host, root, query, checkOwner ->
        checkNotNull(remoteDeviceDirectory.sessions)
            .searchWorkspaceFiles(imageContext(), host, root, query, checkOwner)
            .map { ComposerWorkspaceFile(it.path, it.kind) }
    }
    override val chromeProfileDiscovery = ChromeProfileDiscovery { host, checkOwner ->
        checkNotNull(remoteDeviceDirectory.sessions)
            .chromeProfiles(imageContext(), host, checkOwner)
            .map { ComputerChromeProfile(it.profileId, it.name) }
    }

    override val thisPhone =
        ThisPhone(
            AndroidNodeHostController.create(
                contextProvider = imageContext,
                transport = transport,
                workspaceStorageKey = identity.workspaceStorageKey(),
            ),
        )
    private val hostVisibilityRegistration = hostVisibility?.attach(thisPhone::onBackgrounded)

    private val transfers = SignedTransferClient(allowLoopbackCleartext = BuildConfig.DEBUG)
    override val chatList: ChatListService = CanonicalChatListService(api, transfers)
    private val browserServices =
        ai.okou.android.chat.CanonicalBrowserServices(
            transport,
            transfers,
            ai.okou.android.chat.BrowserInputFileSource(imageContext),
            allowLoopbackCleartext = BuildConfig.DEBUG,
        )
    override val browserAuthorizations: ai.okou.android.chat.BrowserAuthorizationService
        get() = browserServices.authorizations

    override val browserSessions: ai.okou.android.chat.BrowserSessionService
        get() = browserServices.sessions

    override val browserUserActions: ai.okou.android.chat.BrowserUserActionService
        get() = browserServices.userActions

    private val artifactWorkspaceResources =
        object : ArtifactWorkspaceResources {
            override suspend fun relatedChats(
                threadId: String,
                communicating: Boolean,
            ): List<RelatedChatResource> =
                if (communicating) {
                    api.relatedCommunicatingChats(threadId).items.map {
                        RelatedChatResource(
                            it.threadId,
                            it.title,
                            it.lastMessageAt,
                            it.status != RelatedCommunicatingChatsItemsItemStatus.UNAVAILABLE,
                        )
                    }
                } else {
                    api.relatedCreatedChats(threadId).items.map {
                        RelatedChatResource(
                            it.threadId,
                            it.title,
                            it.createdAt,
                            it.status != RelatedCreatedChatsItemsItemStatus.UNAVAILABLE,
                        )
                    }
                }

            override suspend fun visibleWorkflows(): List<WorkflowResource> =
                workflowService.visibleWorkflows().map {
                    WorkflowResource(it.id, workflowDisplayTitle(it.name, it.displayName))
                }

            override suspend fun resolveChatUpload(fileId: String): ChatUploadGrant {
                val grant = api.resolveChatUpload(fileId)
                return ChatUploadGrant(
                    url = grant.url,
                    downloadUrl = grant.downloadUrl,
                    publicUrl = grant.publicUrl,
                    previewImageUrl = grant.previewImageUrl,
                )
            }
        }
    override val artifacts =
        ArtifactService(
            transport,
            artifactWorkspaceResources,
            transfers,
            identity.apiOrigin,
            imageContext,
            webOrigin = BuildConfig.WEB_ORIGIN,
            parseMarkdown = { text ->
                ArtifactMarkdownDocument(text) { markdownTimeFormat(imageContext()) }
            },
        )

    override val composer =
        CanonicalChatComposerService(
            api,
            transfers,
            allowLoopbackCleartext = BuildConfig.DEBUG,
            onUploaded = artifacts::cacheUploadedVisual,
        )

    override suspend fun createConversationShare(
        threadId: String,
        request: CreateConversationShareRequest,
    ) = api.createConversationShare(threadId, request)

    override suspend fun conversationShareVisibility(id: String) =
        api.conversationShareVisibility(id)

    override suspend fun updateConversationShareVisibility(
        id: String,
        request: UpdateConversationShareVisibilityRequest,
    ) = api.updateConversationShareVisibility(id, request)

    override suspend fun searchArtifacts(keyword: String): SearchArtifactPage {
        val page = artifacts.page(ArtifactQuery(keyword = keyword), cursor = null, limit = 25)
        return SearchArtifactPage(
            page.items.map { SearchArtifactHit(it.id, it.title, it.kind, it.thumbnail) },
            page.nextCursor,
        )
    }

    override suspend fun searchMessages(
        keyword: String,
        htmlPreviewEnabled: Boolean,
    ): List<SearchMessageHit> {
        val results = api.searchChatMessages(keyword).results
        if (results.isEmpty()) return emptyList()
        return withContext(Dispatchers.Default) {
            results.mapNotNull { result ->
                ensureActive()
                val match = result.matchedMessage
                if (result.chatThreadId != match.chatThreadId) return@mapNotNull null
                val ranges =
                    result.matchedRanges.mapNotNull { range ->
                        if (
                            range.start < 0 ||
                                range.end <= range.start ||
                                range.end > match.content.length
                        )
                            null
                        else range.start.toInt() until range.end.toInt()
                    }
                val excerpt =
                    if (
                        match.role ==
                            ChatMessageSearchResponseResultsItemMatchedMessageRole.ASSISTANT
                    )
                        workspaceSearchMessageExcerpt(match.content, ranges, htmlPreviewEnabled)
                    else null
                SearchMessageHit(
                    match.chatThreadId,
                    match.seqId,
                    excerpt?.text ?: match.content,
                    excerpt?.ranges ?: ranges,
                    sourceRange = excerpt?.sourceRange ?: ranges.minByOrNull { it.first },
                    sentAt = Instant.parseOrNull(match.createdAt)?.toEpochMilliseconds(),
                )
            }
        }
    }

    override suspend fun sendControl(request: SendRequest) = api.sendInput(request)

    override suspend fun historySnapshot(threadId: String) = api.historySnapshot(threadId)

    override suspend fun historyCatchUp(cursors: Map<String, HistoryCursor>): HistoryBatch =
        withContext(Dispatchers.Default) { api.historyCatchUp(cursors).toHistoryBatch() }

    override suspend fun threadDetail(threadId: String) = api.threadDetail(threadId)

    override suspend fun summarizeRunActivity(threadId: String, runId: String): String? {
        val summary = api.summarizeRunActivity(threadId, runId)
        if (summary.runId != runId) throw ApiFailure.IncompatibleResponse()
        return summary.messages
            .firstOrNull { it.text.isNotBlank() }
            ?.text
            .takeIf { summary.status == RunActivitySummaryStatus.AVAILABLE }
    }

    override suspend fun suggestFollowup(
        threadId: String,
        userEventId: String,
    ): ConversationFollowup? {
        val suggestion =
            try {
                api.suggestFollowup(threadId, userEventId)
            } catch (refused: ApiFailure.Http) {
                // An inaccessible thread or key has no follow-up. Authentication still fails.
                if (refused.status == 403 || refused.status == 404) return null
                throw refused
            }
        if (suggestion.status != FollowupSuggestionStatus.AVAILABLE) return null
        val followup = suggestion.followup ?: return null
        return ConversationFollowup(
            followup.prompt,
            when (followup.kind) {
                FollowupSuggestionFollowupKind.TALK -> ConversationFollowupKind.Talk
                FollowupSuggestionFollowupKind.GENERATE -> ConversationFollowupKind.Generate
                FollowupSuggestionFollowupKind.WORKFLOW -> ConversationFollowupKind.Workflow
                FollowupSuggestionFollowupKind.EMAIL -> ConversationFollowupKind.Email
            },
        )
    }

    override suspend fun markRead(threadId: String, throughEventId: String?) =
        chatList.markRead(threadId, throughEventId)

    override suspend fun historyRows(threadId: String, cursor: HistoryCursor): HistoryPage =
        withContext(Dispatchers.Default) { api.historyRows(threadId, cursor).toHistoryPage() }

    override suspend fun historyArchive(url: String): List<HistoryEvent> =
        transfers.downloadChatArchive(url, ::readHistoryNdjson)

    override suspend fun organization(): Organization {
        val organization = api.organization()
        if (organization.id != identity.workspaceId) throw ApiFailure.Unauthenticated()
        return organization
    }

    override fun close() {
        hostVisibilityRegistration?.close()
        thisPhone.close()
        artifacts.clearUploadedVisuals()
        artifacts.images.close()
        artifacts.pdfs.close()
        artifacts.zips.close()
        try {
            transport.close()
        } finally {
            try {
                transfers.close()
            } finally {
                settingsService.close()
            }
        }
    }
}
