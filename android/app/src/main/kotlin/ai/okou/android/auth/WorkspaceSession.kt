package ai.okou.android.auth

import ai.okou.android.BuildConfig
import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.OkouJson
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.SignedTransferClient
import ai.okou.android.api.SignedTransferHttpException
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ChatMessageSearchResponseResultsItemMatchedMessageRole
import ai.okou.android.api.generated.CreateConversationShareRequest
import ai.okou.android.api.generated.CreateThreadRequest
import ai.okou.android.api.generated.FollowupSuggestionFollowupKind
import ai.okou.android.api.generated.FollowupSuggestionStatus
import ai.okou.android.api.generated.InputStatusVariant1
import ai.okou.android.api.generated.InputStatusVariant2
import ai.okou.android.api.generated.InputStatusVariant2Status
import ai.okou.android.api.generated.InputStatusVariant3
import ai.okou.android.api.generated.InputStatusVariant3Status
import ai.okou.android.api.generated.OrgMembersMembersItemRole
import ai.okou.android.api.generated.Organization
import ai.okou.android.api.generated.ProjectArchive
import ai.okou.android.api.generated.RelatedCommunicatingChatsItemsItemStatus
import ai.okou.android.api.generated.RelatedCreatedChatsItemsItemStatus
import ai.okou.android.api.generated.ReorderProjectRequest
import ai.okou.android.api.generated.RunActivitySummaryStatus
import ai.okou.android.api.generated.SendRequest
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.api.generated.SendRequestVariant4
import ai.okou.android.api.generated.SetThreadModelRequest
import ai.okou.android.api.generated.UpdateConversationShareVisibilityRequest
import ai.okou.android.api.uploadChatAttachment
import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.artifacts.ArtifactService
import ai.okou.android.artifacts.ArtifactWorkspaceResources
import ai.okou.android.artifacts.ChatUploadGrant
import ai.okou.android.artifacts.RelatedChatResource
import ai.okou.android.artifacts.WorkflowResource
import ai.okou.android.chat.ArtifactMarkdownDocument
import ai.okou.android.chat.AssistantRecoveryService
import ai.okou.android.chat.CanonicalRealtimeService
import ai.okou.android.chat.CanonicalRemoteDeviceActionService
import ai.okou.android.chat.CanonicalVoiceService
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ChatAttachmentService
import ai.okou.android.chat.ChatComposerService
import ai.okou.android.chat.ChatHistoryWarmingService
import ai.okou.android.chat.ChatListService
import ai.okou.android.chat.ChromeProfileDiscovery
import ai.okou.android.chat.ComposerTemplateService
import ai.okou.android.chat.ComposerWorkspaceFile
import ai.okou.android.chat.ComputerChromeProfile
import ai.okou.android.chat.ConversationFollowup
import ai.okou.android.chat.ConversationFollowupKind
import ai.okou.android.chat.ConversationRunUsageService
import ai.okou.android.chat.ConversationShareService
import ai.okou.android.chat.DraftChatAttachment
import ai.okou.android.chat.HistoryBatch
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.chat.HistoryPage
import ai.okou.android.chat.InputObservation
import ai.okou.android.chat.RealtimeService
import ai.okou.android.chat.RemoteDeviceActionService
import ai.okou.android.chat.ResponseFeedbackService
import ai.okou.android.chat.RunControlService
import ai.okou.android.chat.SearchArtifactHit
import ai.okou.android.chat.SearchArtifactPage
import ai.okou.android.chat.SearchMessageHit
import ai.okou.android.chat.ServerDraftTarget
import ai.okou.android.chat.TextDisposition
import ai.okou.android.chat.VoiceService
import ai.okou.android.chat.WorkspaceConversationActionService
import ai.okou.android.chat.WorkspaceFileSearch
import ai.okou.android.chat.WorkspaceSearchService
import ai.okou.android.chat.asConfirmedProject
import ai.okou.android.chat.markdownTimeFormat
import ai.okou.android.chat.readHistoryNdjson
import ai.okou.android.chat.saveComposerDraft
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
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromStream
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

interface WorkspaceSession :
    Closeable,
    ChatListService,
    ChatHistoryWarmingService,
    PersonalInstructionsService,
    MemberPreferencesService,
    WorkspaceSettingsService,
    ChatComposerService,
    RealtimeService,
    RunControlService,
    WorkspaceSearchService,
    AssistantRecoveryService {
    val artifacts: ArtifactService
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
    ChatAttachmentService,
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

    override val attachmentService: ChatAttachmentService
        get() = this

    override val templateService =
        ComposerTemplateService(
            builtins = { api.read { builtinTemplates(it) } },
            workspace = { api.read { userTemplates(it) } },
        )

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

    private val androidNodeHost: AndroidNodeHostController =
        AndroidNodeHostController.create(
            contextProvider = imageContext,
            transport = transport,
            workspaceStorageKey = identity.workspaceStorageKey(),
        )
    override val thisPhone = ThisPhone(androidNodeHost, activationEnabled = BuildConfig.DEBUG)
    private val hostVisibilityRegistration = hostVisibility?.attach(thisPhone::onBackgrounded)

    private val transfers = SignedTransferClient(allowLoopbackCleartext = BuildConfig.DEBUG)
    override val voiceService: VoiceService = CanonicalVoiceService(api, transfers)
    private val browserServices =
        ai.okou.android.chat.CanonicalBrowserServices(
            transport,
            transfers,
            ai.okou.android.chat.BrowserInputFileSource(
                resolver = { imageContext().contentResolver },
            ),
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

            override suspend fun relatedWorkflows(ids: Set<String>): List<WorkflowResource> =
                workflowService.relatedWorkflows(ids).map {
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

    override suspend fun chatSnapshot() = api.chatSnapshot()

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

    override suspend fun chatEvents(since: Long?) = api.chatEvents(since)

    override suspend fun indicators() = api.indicators()

    override suspend fun newChatReady(): Boolean = api.onboardingStatus().hasOrg

    override suspend fun createThread(request: CreateThreadRequest) = api.createThread(request)

    override suspend fun composerDraft(target: ServerDraftTarget) = api.composerDraft(target)

    override suspend fun projectSkills(projectId: String) = api.read {
        projectSkills(it, projectId)
    }

    override suspend fun saveComposerDraft(target: ServerDraftTarget, text: String) =
        api.saveComposerDraft(target, text)

    override suspend fun commitDraft(target: ServerDraftTarget, document: JsonObject) =
        api.commitDraft(target, document)

    override suspend fun saveComposerDocument(target: ServerDraftTarget, document: JsonObject) =
        api.saveComposerDocument(target, document)

    override suspend fun saveAttachmentDraft(
        target: ServerDraftTarget,
        text: String,
        attachments: List<ChatAttachmentReference>,
    ) = api.saveComposerDraft(target, text, attachments)

    override suspend fun uploadChatAttachment(
        file: File,
        attachment: DraftChatAttachment,
        progress: (Long) -> Unit,
    ): ChatAttachmentReference {
        val uploaded =
            uploadChatAttachment(
                api,
                transfers,
                file,
                attachment.filename,
                attachment.contentType,
                checkNotNull(attachment.size),
                requirePrivateArtifact = attachment.voice,
                progress = progress,
            )
        artifacts.cacheUploadedVisual(uploaded, file)
        return uploaded
    }

    override suspend fun sendInput(request: SendRequestVariant1) = api.sendInput(request)

    override suspend fun sendFirstInput(request: SendRequestVariant4) = api.sendInput(request)

    override suspend fun sendControl(request: SendRequest) = api.sendInput(request)

    override suspend fun observeInput(threadId: String, eventId: String): InputObservation {
        val observed = api.inputStatus(threadId, eventId)
        val result =
            when (observed) {
                is InputStatusVariant1 ->
                    InputObservation(observed.threadId, observed.eventId, TextDisposition.Consumed)
                is InputStatusVariant2 ->
                    InputObservation(
                        observed.threadId,
                        observed.eventId,
                        when (observed.status) {
                            InputStatusVariant2Status.COMPLETED -> TextDisposition.Completed
                            InputStatusVariant2Status.FAILED -> TextDisposition.Failed
                            InputStatusVariant2Status.CANCELLED -> TextDisposition.Cancelled
                        },
                    )
                is InputStatusVariant3 ->
                    InputObservation(
                        observed.threadId,
                        observed.eventId,
                        when (observed.status) {
                            InputStatusVariant3Status.QUEUED -> TextDisposition.Queued
                            InputStatusVariant3Status.REJECTED -> TextDisposition.Rejected
                            InputStatusVariant3Status.REVOKED -> TextDisposition.Revoked
                            InputStatusVariant3Status.UNAVAILABLE -> null
                        },
                    )
            }
        if (result.threadId != threadId || result.eventId != eventId)
            throw ApiFailure.IncompatibleResponse()
        return result
    }

    override suspend fun projectSnapshot() = api.projectSnapshot()

    override suspend fun projectEvents(since: Long) = api.projectEvents(since)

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
        api.markRead(threadId, throughEventId)

    override suspend fun markUnread(threadId: String) = api.markUnread(threadId)

    override suspend fun markAllRead() = api.markAllRead()

    override suspend fun setMuted(threadId: String, muted: Boolean, eventId: String) =
        api.setMuted(threadId, muted, eventId)

    override suspend fun setArchived(threadId: String, archived: Boolean, eventId: String) =
        api.setArchived(threadId, archived, eventId)

    override suspend fun deleteThread(threadId: String, eventId: String) =
        api.deleteThread(threadId, eventId)

    override suspend fun createProject(projectId: String, name: String, fromThreadId: String?) =
        api.createProject(projectId, name, fromThreadId).asConfirmedProject(projectId)

    override suspend fun projectDetail(projectId: String) =
        api.projectDetail(projectId).asConfirmedProject(projectId)

    override suspend fun renameProject(projectId: String, name: String, eventId: String) =
        api.renameProject(projectId, name, eventId).asConfirmedProject(projectId)

    override suspend fun setProjectArchived(projectId: String, archived: Boolean, eventId: String) {
        api.setProjectArchived(projectId, archived, eventId).asConfirmedProject(projectId)
    }

    override suspend fun reorderProject(projectId: String, request: ReorderProjectRequest) =
        api.reorderProject(projectId, request)

    override suspend fun moveThreadToProject(
        threadId: String,
        projectId: String?,
        eventId: String,
    ) = api.moveThreadToProject(threadId, projectId, eventId)

    override suspend fun deleteProject(projectId: String, eventId: String) =
        api.deleteProject(projectId, eventId)

    override suspend fun renameThread(threadId: String, title: String, eventId: String) =
        api.renameThread(threadId, title, eventId)

    override suspend fun setThreadModel(threadId: String, request: SetThreadModelRequest) =
        api.setThreadModel(threadId, request)

    override suspend fun setPinned(threadId: String, pinOrder: String?, eventId: String) =
        api.setPinned(threadId, pinOrder, eventId)

    override suspend fun reorderPinnedThread(threadId: String, pinOrder: String, eventId: String) =
        api.reorderPinnedThread(threadId, pinOrder, eventId)

    override suspend fun historyRows(threadId: String, cursor: HistoryCursor): HistoryPage =
        withContext(Dispatchers.Default) { api.historyRows(threadId, cursor).toHistoryPage() }

    override suspend fun historyArchive(url: String): List<HistoryEvent> =
        downloadArchive(url, ::readHistoryNdjson)

    override suspend fun chatArchive(url: String): ChatArchive = archive(url)

    override suspend fun projectArchive(url: String): ProjectArchive = archive(url)

    @OptIn(ExperimentalSerializationApi::class)
    private suspend inline fun <reified T> archive(url: String): T =
        downloadArchive(url) { OkouJson.decodeFromStream<T>(it) }

    private suspend fun <T> downloadArchive(url: String, read: (InputStream) -> T): T =
        withContext(Dispatchers.IO) {
            val address = url.toHttpUrlOrNull() ?: throw ApiFailure.IncompatibleResponse()
            try {
                transfers.download(address, read)
            } catch (error: IOException) {
                if (error is SignedTransferHttpException) throw error
                throw ApiFailure.Network(error)
            } catch (_: SerializationException) {
                throw ApiFailure.IncompatibleResponse()
            } catch (_: IllegalArgumentException) {
                throw ApiFailure.IncompatibleResponse()
            }
        }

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
