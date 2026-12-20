package ai.okou.android

import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.chat.ChatDraftPreviewVisit
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ConversationCodeVisit
import ai.okou.android.chat.ConversationFindTarget
import ai.okou.android.chat.ConversationFindVisit
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.ConversationLinkPosition
import ai.okou.android.chat.ConversationLinkSource
import ai.okou.android.chat.MermaidChatImageSource
import ai.okou.android.chat.MessageLinkAnchor
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.chat.triggerFocusMessage
import ai.okou.android.connectors.ConnectorBrowseFilter
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.state.ComputersDirectoryState
import ai.okou.android.state.ConnectorDirectoryScope
import ai.okou.android.state.ConnectorDirectoryState
import ai.okou.android.state.ConversationLinkReturn
import ai.okou.android.state.RetainedExternalImagePreview
import ai.okou.android.state.SearchRoute
import ai.okou.android.state.SettingsDestination
import ai.okou.android.state.WorkflowChatReturn
import ai.okou.android.state.WorkflowConnectorVisit
import ai.okou.android.state.WorkflowDraftAction
import ai.okou.android.state.WorkflowTab
import ai.okou.android.state.WorkflowsMode
import ai.okou.android.state.WorkflowsRoute
import ai.okou.android.state.WorkspaceNavigation
import ai.okou.android.state.WorkspaceTarget
import ai.okou.android.state.inlineArtifactPageKey

internal const val MAX_LINK_RETURN_DEPTH = 16
internal const val MAX_WORKFLOW_RETURN_DEPTH = 16

internal fun navigationTarget(route: WorkspaceNavigation): WorkspaceTarget =
    route.artifacts?.sourceId?.let { WorkspaceTarget.Chat(it) } ?: route.target

internal fun resolveWorkspaceTarget(
    requested: WorkspaceTarget,
    hasListOwner: Boolean,
    hasComposer: Boolean,
    hasForYou: Boolean,
): WorkspaceTarget =
    when (requested) {
        is WorkspaceTarget.Chat -> if (!hasListOwner) WorkspaceTarget.List else requested
        is WorkspaceTarget.NewChat -> if (!hasComposer) WorkspaceTarget.List else requested
        WorkspaceTarget.ForYou -> if (!hasForYou) WorkspaceTarget.List else requested
        WorkspaceTarget.List -> requested
    }

internal fun opensWorkflowDirectly(
    route: WorkflowsRoute,
    searchOpen: Boolean,
): Boolean =
    route.mode == WorkflowsMode.Directory &&
        route.id != null &&
        (route.triggerSource != null || route.sourceReturnRow != null || !searchOpen)

internal fun isWorkflowDestinationOpen(
    route: WorkflowsRoute,
    showingDirectConnector: Boolean,
    searchActive: Boolean,
    searchType: WorkspaceSearchType,
    searchOpen: Boolean,
): Boolean =
    !showingDirectConnector &&
        (opensWorkflowDirectly(
            route = route,
            searchOpen = searchOpen,
        ) ||
            (searchActive &&
                (searchType == WorkspaceSearchType.Workflows ||
                    (route.mode == WorkflowsMode.Directory && route.id != null))))

internal fun workflowReturnRoute(route: WorkflowsRoute, wide: Boolean): WorkflowsRoute {
    val draftReturn = route.draftReturn
    val showDirectory = draftReturn?.action == WorkflowDraftAction.Create && !wide
    return route.copy(
        mode = WorkflowsMode.Directory,
        id = route.id.takeUnless { showDirectory },
        tab = if (showDirectory) WorkflowTab.Instructions else route.tab,
        draftReturn = draftReturn?.takeIf { it.restoreFocus },
    )
}

internal data class OpenWorkflowTransition(
    val nextReturns: List<WorkflowChatReturn>,
    val nextReturnDepth: Int,
    val nextOrigin: WorkspaceNavigation,
    val nextRoute: WorkflowsRoute,
    val evictedWorkflowId: String?,
)

internal fun buildOpenWorkflowTransition(
    currentRoute: WorkflowsRoute,
    currentOrigin: WorkspaceNavigation,
    currentNavigation: WorkspaceNavigation,
    currentReturns: List<WorkflowChatReturn>,
    currentReturnDepth: Int,
    workflowId: String,
    tab: WorkflowTab = WorkflowTab.Instructions,
    sourceRow: String? = null,
    triggerSource: ConversationLinkSource? = null,
    limit: Int = MAX_WORKFLOW_RETURN_DEPTH,
): OpenWorkflowTransition {
    val pushReturn =
        (triggerSource != null || sourceRow != null) && currentRoute.mode == WorkflowsMode.Chat
    val nextReturns =
        if (pushReturn) {
            (currentReturns + WorkflowChatReturn(currentOrigin, currentRoute)).takeLast(limit)
        } else {
            emptyList()
        }
    val nextReturnDepth = if (pushReturn) currentReturnDepth + 1 else 0
    return OpenWorkflowTransition(
        nextReturns = nextReturns,
        nextReturnDepth = nextReturnDepth,
        nextOrigin = currentNavigation,
        nextRoute =
            WorkflowsRoute(
                mode = WorkflowsMode.Directory,
                id = workflowId,
                tab = tab,
                sourceReturnRow = sourceRow,
                triggerSource = triggerSource,
            ),
        evictedWorkflowId = currentRoute.id.takeIf { it != workflowId },
    )
}

internal data class CloseWorkflowTransition(
    val nextOrigin: WorkspaceNavigation,
    val nextRoute: WorkflowsRoute,
    val nextReturns: List<WorkflowChatReturn>,
    val nextReturnDepth: Int,
    val restoreLinkPosition: ConversationLinkPosition?,
    val restoreLinkFocusKey: String?,
    val evictClosedId: String?,
    val finishArtifactSource: Boolean,
)

internal fun buildCloseWorkflowTransition(
    currentRoute: WorkflowsRoute,
    currentOrigin: WorkspaceNavigation,
    currentNavigation: WorkspaceNavigation,
    currentReturns: List<WorkflowChatReturn>,
    currentReturnDepth: Int,
    restoreSource: Boolean = true,
): CloseWorkflowTransition {
    val closedId = currentRoute.id
    val previous = currentReturns.lastOrNull().takeIf { restoreSource }
    val restoreLinkPosition =
        currentRoute.triggerSource
            .takeIf { restoreSource }
            ?.let {
                ConversationLinkPosition(source = it)
            }
    val restoreLinkFocusKey =
        if (restoreSource) {
            if (currentNavigation.chatResourcesId != null && currentRoute.sourceReturnRow != null) {
                currentRoute.sourceReturnRow
            } else {
                currentRoute.triggerSource?.key
            }
        } else {
            null
        }
    val remainingReturns = if (previous == null) emptyList() else currentReturns.dropLast(1)
    val nextReturnDepth =
        if (remainingReturns.isEmpty()) 0 else (currentReturnDepth - 1).coerceAtLeast(0)
    val nextRoute = previous?.route ?: WorkflowsRoute()
    return CloseWorkflowTransition(
        nextOrigin = previous?.origin ?: currentOrigin,
        nextRoute = nextRoute,
        nextReturns = remainingReturns,
        nextReturnDepth = nextReturnDepth,
        restoreLinkPosition = restoreLinkPosition,
        restoreLinkFocusKey = restoreLinkFocusKey,
        evictClosedId = closedId.takeIf { it != nextRoute.id },
        finishArtifactSource = !restoreSource,
    )
}

internal fun resolveSelectedHubDetail(
    hubSelectedWorkflowId: String?,
    hubSelectedConnectorTarget: ConnectorTarget?,
    hubSelectedArtifactId: String?,
    hubCreatingCustomConnector: Boolean = false,
    hubSelectedComputerId: String? = null,
): HubDetailKind? =
    when {
        hubSelectedWorkflowId != null -> HubDetailKind.Workflow
        hubSelectedConnectorTarget != null || hubCreatingCustomConnector -> HubDetailKind.Connector
        hubSelectedArtifactId != null -> HubDetailKind.Artifact
        hubSelectedComputerId != null -> HubDetailKind.Computer
        else -> null
    }

internal fun resolveActiveHubDetailKind(
    selectedHubDetail: HubDetailKind?,
    workspaceSearchOpen: Boolean,
    wide: Boolean,
    searchType: WorkspaceSearchType,
): HubDetailKind? =
    selectedHubDetail
        ?: when {
            !workspaceSearchOpen -> null
            wide && searchType == WorkspaceSearchType.Workflows -> HubDetailKind.Workflow
            wide && searchType == WorkspaceSearchType.Connectors -> HubDetailKind.Connector
            wide && searchType == WorkspaceSearchType.Artifacts -> HubDetailKind.Artifact
            wide && searchType == WorkspaceSearchType.Computers -> HubDetailKind.Computer
            else -> null
        }

internal fun resolveConnectorBrowseFilter(
    workspaceSearchOpen: Boolean,
    searchType: WorkspaceSearchType,
    keyword: String,
    scope: ConnectorDirectoryScope,
    category: String?,
): ConnectorBrowseFilter? =
    when {
        !workspaceSearchOpen -> null
        searchType == WorkspaceSearchType.Connectors ->
            when (scope) {
                ConnectorDirectoryScope.Custom -> null
                ConnectorDirectoryScope.Connected -> ConnectorBrowseFilter.of("", category)
                ConnectorDirectoryScope.All -> ConnectorBrowseFilter.of(keyword, category)
            }
        searchType == WorkspaceSearchType.All && keyword.isNotEmpty() ->
            ConnectorBrowseFilter.of(keyword, null)
        else -> null
    }

internal fun returnSearchRoute(search: SearchRoute, wide: Boolean): SearchRoute =
    when (search) {
        SearchRoute.Open,
        SearchRoute.OpenBeforeLink -> SearchRoute.Open
        SearchRoute.ReturnOnBack -> if (!wide) SearchRoute.Open else SearchRoute.Closed
        SearchRoute.Closed -> SearchRoute.Closed
    }

internal fun shouldResetSearchOnExit(
    currentSearch: SearchRoute,
    nextSearch: SearchRoute,
    workflowRouteMode: WorkflowsMode,
    workflowOriginSearchOpen: Boolean,
    chatFromWorkflows: Boolean,
): Boolean {
    if (nextSearch != SearchRoute.Closed) return false
    // A workflow draft can still return to Search even when the chat has no search route.
    if (workflowRouteMode == WorkflowsMode.Chat && workflowOriginSearchOpen) return false
    return currentSearch != SearchRoute.Closed || chatFromWorkflows
}

internal fun resolveConversationSearchRoute(
    currentSearch: SearchRoute,
    fromSearch: Boolean,
    fromLink: Boolean,
    leavingArtifactSource: Boolean,
    wide: Boolean,
): SearchRoute =
    when {
        fromLink && currentSearch.isOpen -> SearchRoute.OpenBeforeLink
        fromLink -> currentSearch
        fromSearch && !wide -> SearchRoute.ReturnOnBack
        !fromSearch && !leavingArtifactSource && currentSearch.isOpen -> SearchRoute.Open
        !fromSearch && !leavingArtifactSource && !wide -> currentSearch
        else -> SearchRoute.Closed
    }

internal fun resolveStartNewChatSearchRoute(
    currentSearch: SearchRoute,
    leavingArtifactSource: Boolean,
): SearchRoute =
    if (!leavingArtifactSource && currentSearch.isOpen) SearchRoute.Open else SearchRoute.Closed

internal fun resolveShowList(
    codeVisit: ConversationCodeVisit?,
    phoneHubDetailVisible: Boolean,
    wide: Boolean,
    workspaceSearchOpen: Boolean,
    target: WorkspaceTarget,
): Boolean =
    when {
        codeVisit != null -> wide && !codeVisit.expanded
        phoneHubDetailVisible -> false
        else -> wide || workspaceSearchOpen || target == WorkspaceTarget.List
    }

internal fun resolveShowWorkspaceBack(
    hasLinkedFrom: Boolean,
    hasRecoveryNewChatOrigin: Boolean,
    artifactSource: String?,
    chatFromWorkflows: Boolean,
    target: WorkspaceTarget,
    forYouReturnThread: String?,
    wide: Boolean,
    workspaceSearchOpen: Boolean,
): Boolean =
    hasLinkedFrom ||
        hasRecoveryNewChatOrigin && target is WorkspaceTarget.NewChat ||
        artifactSource != null ||
        chatFromWorkflows ||
        target == WorkspaceTarget.ForYou ||
        forYouReturnThread == (target as? WorkspaceTarget.Chat)?.id && forYouReturnThread != null ||
        !wide && !workspaceSearchOpen && target != WorkspaceTarget.List

internal fun resolveDraftTarget(
    destination: WorkspaceTarget,
    wide: Boolean,
    hasComposer: Boolean,
): ComposerTarget? =
    when (destination) {
        is WorkspaceTarget.NewChat -> ComposerTarget(projectId = destination.projectId)
        WorkspaceTarget.List -> if (wide && hasComposer) ComposerTarget() else null
        else -> null
    }

internal fun resolveActiveComposerKey(
    target: WorkspaceTarget,
    newTarget: ComposerTarget?,
): String? = (target as? WorkspaceTarget.Chat)?.let { "thread:${it.id}" } ?: newTarget?.key

internal fun resolveProvisionalChatDestination(
    threadId: String,
    pendingNewChatProjectId: String?,
    hasPendingNewChat: Boolean,
    journalEntryKey: String?,
): WorkspaceTarget =
    when {
        hasPendingNewChat -> WorkspaceTarget.NewChat(pendingNewChatProjectId)
        journalEntryKey != null ->
            WorkspaceTarget.NewChat(journalEntryKey.removePrefix("new:").ifEmpty { null })
        else -> WorkspaceTarget.Chat(threadId)
    }

internal fun resolveDeepLinkOriginComposerKey(
    target: WorkspaceTarget,
    wide: Boolean,
): String? =
    (target as? WorkspaceTarget.Chat)?.let { "thread:${it.id}" }
        ?: (target as? WorkspaceTarget.NewChat)?.let {
            ComposerTarget(projectId = it.projectId).key
        }
        ?: ComposerTarget().key.takeIf { wide && target == WorkspaceTarget.List }

internal fun dismissOverlaysNavigation(navigation: WorkspaceNavigation): WorkspaceNavigation =
    navigation.copy(
        settings = null,
        settingsReturnDirectly = false,
        creditUsageFromBalance = false,
        search = SearchRoute.Closed,
        artifacts = null,
        chatResourcesId = null,
        chatAutomations = false,
        chatArtifactLink = null,
        chatArtifactFocusKey = null,
        searchMessageAnchor = null,
        forYouReturnThread = null,
    )

internal fun appendDismissedComposerOption(
    current: List<String>,
    composerKey: String?,
    limit: Int,
): List<String> {
    if (composerKey == null) return current
    return ((current - composerKey) + composerKey).takeLast(limit)
}

private fun settingsParentDestination(
    settings: SettingsDestination?,
    settingsReturnDirectly: Boolean,
    creditUsageFromBalance: Boolean = false,
): SettingsDestination? =
    when (settings) {
        SettingsDestination.OpenSourceLicenseDetail -> SettingsDestination.OpenSourceLicenses
        SettingsDestination.FeatureSwitches -> SettingsDestination.DeveloperOptions
        SettingsDestination.MemberCreditBalances -> SettingsDestination.CreditBalance
        SettingsDestination.CreditUsage ->
            if (creditUsageFromBalance) SettingsDestination.CreditBalance
            else SettingsDestination.Overview.takeUnless { settingsReturnDirectly }
        null,
        SettingsDestination.Overview -> null
        else -> SettingsDestination.Overview.takeUnless { settingsReturnDirectly }
    }

internal sealed interface WorkspaceBackStep {
    data object CloseFind : WorkspaceBackStep

    data object ReturnFindToResults : WorkspaceBackStep

    data class NavigateSettings(
        val next: SettingsDestination?,
        val resetReturnDirectly: Boolean,
        val clearModelAccountsFailure: Boolean,
        val resetCreditUsageFromBalance: Boolean = true,
    ) : WorkspaceBackStep

    data class ReturnFromLink(val expectedDepth: Int) : WorkspaceBackStep

    data class ReturnFromRecoveryNewChat(val origin: WorkspaceNavigation) : WorkspaceBackStep

    data object ReturnToForYou : WorkspaceBackStep

    data object ExitForYouToList : WorkspaceBackStep

    data object ReturnFromArtifactSource : WorkspaceBackStep

    data object CloseSearch : WorkspaceBackStep

    data object ReturnToWorkflows : WorkspaceBackStep

    data object ReturnToList : WorkspaceBackStep
}

internal fun resolveWorkspaceBackStep(
    settings: SettingsDestination?,
    settingsReturnDirectly: Boolean,
    hasFind: Boolean,
    hasFindTarget: Boolean,
    linkReturnDepth: Int,
    recoveryNewChatOrigin: WorkspaceNavigation?,
    target: WorkspaceTarget,
    returnsToForYou: Boolean,
    artifactSource: String?,
    searchOpen: Boolean,
    chatFromWorkflows: Boolean,
    creditUsageFromBalance: Boolean = false,
): WorkspaceBackStep {
    if (settings == null && hasFind) {
        return if (!hasFindTarget) WorkspaceBackStep.CloseFind
        else WorkspaceBackStep.ReturnFindToResults
    }
    if (settings != null) {
        return when (settings) {
            SettingsDestination.OpenSourceLicenseDetail ->
                WorkspaceBackStep.NavigateSettings(
                    next = SettingsDestination.OpenSourceLicenses,
                    resetReturnDirectly = false,
                    clearModelAccountsFailure = false,
                )
            SettingsDestination.FeatureSwitches ->
                WorkspaceBackStep.NavigateSettings(
                    next = SettingsDestination.DeveloperOptions,
                    resetReturnDirectly = true,
                    clearModelAccountsFailure = false,
                )
            SettingsDestination.MemberCreditBalances ->
                WorkspaceBackStep.NavigateSettings(
                    next = SettingsDestination.CreditBalance,
                    resetReturnDirectly = false,
                    clearModelAccountsFailure = false,
                    resetCreditUsageFromBalance = false,
                )
            SettingsDestination.CreditUsage ->
                WorkspaceBackStep.NavigateSettings(
                    next =
                        settingsParentDestination(
                            settings,
                            settingsReturnDirectly,
                            creditUsageFromBalance,
                        ),
                    resetReturnDirectly = !creditUsageFromBalance,
                    clearModelAccountsFailure = false,
                    resetCreditUsageFromBalance = true,
                )
            SettingsDestination.Overview ->
                WorkspaceBackStep.NavigateSettings(
                    next = null,
                    resetReturnDirectly = true,
                    clearModelAccountsFailure = true,
                )
            else ->
                WorkspaceBackStep.NavigateSettings(
                    next =
                        settingsParentDestination(
                            settings,
                            settingsReturnDirectly,
                            creditUsageFromBalance,
                        ),
                    resetReturnDirectly = true,
                    clearModelAccountsFailure = false,
                )
        }
    }
    return when {
        linkReturnDepth > 0 -> WorkspaceBackStep.ReturnFromLink(linkReturnDepth)
        recoveryNewChatOrigin != null && target is WorkspaceTarget.NewChat ->
            WorkspaceBackStep.ReturnFromRecoveryNewChat(recoveryNewChatOrigin)
        returnsToForYou -> WorkspaceBackStep.ReturnToForYou
        target == WorkspaceTarget.ForYou -> WorkspaceBackStep.ExitForYouToList
        artifactSource != null -> WorkspaceBackStep.ReturnFromArtifactSource
        searchOpen -> WorkspaceBackStep.CloseSearch
        chatFromWorkflows -> WorkspaceBackStep.ReturnToWorkflows
        else -> WorkspaceBackStep.ReturnToList
    }
}

internal enum class WorkspaceFallbackBackStep {
    CloseCodeReader,
    CloseHubArtifactDetail,
    CloseHubConnectorDetail,
    CloseHubComputerDetail,
    CloseSearch,
    Back,
}

internal fun resolveFallbackBackStep(
    codeVisible: Boolean,
    searchActive: Boolean,
    selectedHubDetail: HubDetailKind?,
    searchOwnsFallbackBack: Boolean,
): WorkspaceFallbackBackStep =
    when {
        codeVisible -> WorkspaceFallbackBackStep.CloseCodeReader
        searchActive && selectedHubDetail == HubDetailKind.Artifact ->
            WorkspaceFallbackBackStep.CloseHubArtifactDetail
        searchActive && selectedHubDetail == HubDetailKind.Connector ->
            WorkspaceFallbackBackStep.CloseHubConnectorDetail
        searchActive && selectedHubDetail == HubDetailKind.Computer ->
            WorkspaceFallbackBackStep.CloseHubComputerDetail
        searchOwnsFallbackBack -> WorkspaceFallbackBackStep.CloseSearch
        else -> WorkspaceFallbackBackStep.Back
    }

internal fun isFallbackBackEnabled(
    directTool: Boolean,
    hasActiveShare: Boolean,
    hasOuterBackAction: Boolean,
    hasPanePredictiveBack: Boolean,
    hasDetailBackAction: Boolean,
    searchPredictiveBackEnabled: Boolean,
    connectorPermissionsOpen: Boolean,
    hubWorkflowHandlesBack: Boolean,
    codeVisible: Boolean,
    hasSettings: Boolean,
    showWorkspaceBack: Boolean,
    searchActive: Boolean,
    hasFindVisit: Boolean,
    connectorEditorOwnsBack: Boolean = false,
): Boolean =
    !directTool &&
        !hasActiveShare &&
        !hasOuterBackAction &&
        !hasPanePredictiveBack &&
        !hasDetailBackAction &&
        !searchPredictiveBackEnabled &&
        !connectorPermissionsOpen &&
        !connectorEditorOwnsBack &&
        !hubWorkflowHandlesBack &&
        (codeVisible || hasSettings || showWorkspaceBack || searchActive || hasFindVisit)

internal fun isPhoneDetailReturnsToStart(
    phonePage: Boolean,
    target: WorkspaceTarget,
    searchActive: Boolean,
    hasActiveShare: Boolean,
    hasCodeVisit: Boolean,
    hasFindVisit: Boolean,
    hasResources: Boolean,
    hasInlineArtifact: Boolean,
    hasDraftPreview: Boolean,
    hasLinkReturns: Boolean,
    hasArtifactSource: Boolean,
    returnsToForYou: Boolean,
    hasRecoveryNewChatOrigin: Boolean,
    chatFromWorkflows: Boolean,
): Boolean =
    phonePage &&
        target != WorkspaceTarget.List &&
        !searchActive &&
        !hasActiveShare &&
        !hasCodeVisit &&
        !hasFindVisit &&
        !hasResources &&
        !hasInlineArtifact &&
        !hasDraftPreview &&
        !hasLinkReturns &&
        !hasArtifactSource &&
        !returnsToForYou &&
        !(hasRecoveryNewChatOrigin && target is WorkspaceTarget.NewChat) &&
        !chatFromWorkflows

internal fun isSearchPredictiveBackEnabled(
    searchOwnsFallbackBack: Boolean,
    selectedHubDetail: HubDetailKind?,
    showList: Boolean,
    hasActiveShare: Boolean,
    hasCodeVisit: Boolean,
    wide: Boolean,
    hasFindVisit: Boolean,
    hasResources: Boolean,
    hasInlineArtifact: Boolean,
    hasDraftPreview: Boolean,
    workflowGuards: WorkspaceWorkflowGuards?,
): Boolean =
    searchOwnsFallbackBack &&
        selectedHubDetail == null &&
        showList &&
        !hasActiveShare &&
        !hasCodeVisit &&
        // Wide Search still owns Back when Find has results or an open match.
        (wide || !hasFindVisit) &&
        !hasResources &&
        !hasInlineArtifact &&
        !hasDraftPreview &&
        workflowGuards?.let { !it.writing && !it.dirty } != false

internal data class LinkReturnPushResult(
    val kept: List<ConversationLinkReturn>,
    val retired: List<ConversationLinkReturn>,
    val nextDepth: Int,
)

internal fun pushLinkReturn(
    current: List<ConversationLinkReturn>,
    currentDepth: Int,
    entry: ConversationLinkReturn,
    limit: Int = MAX_LINK_RETURN_DEPTH,
): LinkReturnPushResult {
    val next = current + entry
    return LinkReturnPushResult(
        kept = next.takeLast(limit),
        retired = next.dropLast(limit),
        nextDepth = currentDepth + 1,
    )
}

internal data class LinkReturnPopResult(
    val source: ConversationLinkReturn,
    val remaining: List<ConversationLinkReturn>,
    val nextDepth: Int,
    val nextNavigation: WorkspaceNavigation,
    val restorePosition: ConversationLinkPosition?,
    val restoreFocusKey: String?,
    val fallbackArtifactId: String?,
)

internal fun popLinkReturn(
    current: List<ConversationLinkReturn>,
    currentDepth: Int,
    currentNavigation: WorkspaceNavigation,
): LinkReturnPopResult {
    val source = current.last()
    val remaining = current.dropLast(1)
    val nextDepth = if (remaining.isEmpty()) 0 else (currentDepth - 1).coerceAtLeast(0)
    val search =
        if (currentNavigation.search == SearchRoute.OpenBeforeLink) source.navigation.search
        else currentNavigation.search
    val nextNavigation =
        source.navigation.copy(
            settings = currentNavigation.settings,
            settingsReturnDirectly = currentNavigation.settingsReturnDirectly,
            creditUsageFromBalance = currentNavigation.creditUsageFromBalance,
            search = search,
        )
    val fallbackArtifactId =
        if (source.fromPreview) {
            source.preview?.let { it.entries.getOrNull(it.selectedIndex)?.source }
                ?: source.navigation.chatArtifactLink
        } else {
            null
        }
    return LinkReturnPopResult(
        source = source,
        remaining = remaining,
        nextDepth = nextDepth,
        nextNavigation = nextNavigation,
        restorePosition =
            ConversationLinkPosition(source = source.source).takeUnless {
                source.fromPreview
            },
        restoreFocusKey = source.source.key.takeUnless { source.fromPreview },
        fallbackArtifactId = fallbackArtifactId,
    )
}

internal data class RetiredLinkPageKeys(
    val resourcesThreadIds: List<String>,
    val inlineArtifactKeys: List<String>,
)

internal fun collectRetiredLinkPageKeys(
    retired: List<ConversationLinkReturn>,
    currentNavigation: WorkspaceNavigation,
    remainingReturns: List<ConversationLinkReturn>,
): RetiredLinkPageKeys {
    val resourcesThreadIds = mutableListOf<String>()
    val inlineArtifactKeys = mutableListOf<String>()
    for (link in retired) {
        val source = link.navigation
        source.chatResourcesId?.let { id ->
            if (
                currentNavigation.chatResourcesId != id &&
                    remainingReturns.none { it.navigation.chatResourcesId == id }
            ) {
                resourcesThreadIds.add(id)
            }
        }
        source.inlineArtifactPageKey()?.let { key ->
            if (
                currentNavigation.inlineArtifactPageKey() != key &&
                    remainingReturns.none { it.navigation.inlineArtifactPageKey() == key }
            ) {
                inlineArtifactKeys.add(key)
            }
        }
    }
    return RetiredLinkPageKeys(resourcesThreadIds, inlineArtifactKeys)
}

internal fun resolveUnavailableTriggerLink(
    source: ConversationLinkReturn,
    destination: ConversationFindTarget?,
    currentTarget: WorkspaceTarget,
    confirmed: Boolean,
): ConversationLink.Chat? {
    val threadId = (currentTarget as? WorkspaceTarget.Chat)?.id
    if (
        !confirmed ||
            triggerFocusMessage(source.source.key) == null ||
            destination == null ||
            threadId == null
    ) {
        return null
    }
    return ConversationLink.Chat(
        threadId,
        MessageLinkAnchor(destination.id, destination.isRun),
    )
}

internal enum class MissingChatFallback {
    ReturnFromArtifactSource,
    ReturnFromUnavailableLink,
    ReturnToWorkflows,
    ReturnToForYou,
    ReturnToListWithError,
}

internal fun resolveMissingChatFallback(
    targetId: String,
    artifactSource: String?,
    hasLinkedFrom: Boolean,
    chatFromWorkflows: Boolean,
    forYouReturnThread: String?,
): MissingChatFallback =
    when {
        artifactSource != null -> MissingChatFallback.ReturnFromArtifactSource
        hasLinkedFrom -> MissingChatFallback.ReturnFromUnavailableLink
        chatFromWorkflows -> MissingChatFallback.ReturnToWorkflows
        forYouReturnThread == targetId -> MissingChatFallback.ReturnToForYou
        else -> MissingChatFallback.ReturnToListWithError
    }

internal enum class DeleteActiveChatFallback {
    ReturnFromArtifactSource,
    ReturnToWorkflows,
    ReturnToList,
}

internal fun resolveDeleteActiveChatFallback(
    deletedId: String,
    activeChatId: String?,
    artifactSource: String?,
    chatFromWorkflows: Boolean,
): DeleteActiveChatFallback? {
    if (activeChatId != deletedId) return null
    return when {
        artifactSource == deletedId -> DeleteActiveChatFallback.ReturnFromArtifactSource
        chatFromWorkflows -> DeleteActiveChatFallback.ReturnToWorkflows
        else -> DeleteActiveChatFallback.ReturnToList
    }
}

internal fun resolveOuterScreen(
    workflowConnectorVisit: WorkflowConnectorVisit?,
    showingDirectWorkflow: Boolean,
    workflowRoute: WorkflowsRoute,
    settings: SettingsDestination?,
    workflowDepth: Int,
    workspaceDepth: Int,
    searchOpen: Boolean,
    creditUsageFromBalance: Boolean = false,
): WorkspaceScreen =
    when {
        workflowConnectorVisit != null ->
            WorkspaceScreen.DirectConnector(
                workflowConnectorVisit.slug,
                if (opensWorkflowDirectly(route = workflowRoute, searchOpen = searchOpen))
                    workflowDepth + 1
                else workspaceDepth + 1,
            )
        showingDirectWorkflow -> WorkspaceScreen.DirectWorkflow(workflowRoute, workflowDepth)
        settings != null ->
            WorkspaceScreen.Settings(settings, workspaceDepth, creditUsageFromBalance)
        else -> WorkspaceScreen.Workspace(workspaceDepth)
    }

internal fun buildOuterBackStack(
    screen: WorkspaceScreen,
    workflowRoute: WorkflowsRoute,
    workflowOriginSearchOpen: Boolean,
    searchOpen: Boolean,
    workflowDepth: Int,
    workspaceDepth: Int,
    settingsReturnDirectly: Boolean,
    chatFromWorkflows: Boolean,
    wide: Boolean,
    creditUsageFromBalance: Boolean = false,
): List<WorkspaceScreen> =
    when (screen) {
        is WorkspaceScreen.DirectConnector -> {
            val ancestors =
                if (opensWorkflowDirectly(route = workflowRoute, searchOpen = searchOpen)) {
                    listOf(
                        WorkspaceScreen.Workspace(workspaceDepth),
                        WorkspaceScreen.DirectWorkflow(workflowRoute, workflowDepth),
                    )
                } else {
                    listOf(WorkspaceScreen.Workspace(workspaceDepth))
                }
            deduplicateBackStack(ancestors + screen, WorkspaceScreen::key)
        }
        is WorkspaceScreen.DirectWorkflow ->
            listOf(WorkspaceScreen.Workspace(workspaceDepth), screen)
        is WorkspaceScreen.Settings -> {
            val base = WorkspaceScreen.Workspace(workspaceDepth)
            val workflowBase =
                workflowReturnRoute(workflowRoute, wide)
                    .takeIf { chatFromWorkflows }
                    ?.takeIf {
                        opensWorkflowDirectly(route = it, searchOpen = workflowOriginSearchOpen)
                    }
                    ?.let { WorkspaceScreen.DirectWorkflow(it, workflowDepth) }
            val overview =
                WorkspaceScreen.Settings(SettingsDestination.Overview, workspaceDepth).takeUnless {
                    settingsReturnDirectly
                }
            val ancestors =
                when (screen.page) {
                    SettingsDestination.Overview,
                    SettingsDestination.Instructions -> listOfNotNull(workflowBase, base)
                    SettingsDestination.OpenSourceLicenseDetail ->
                        listOfNotNull(
                            workflowBase,
                            base,
                            overview,
                            WorkspaceScreen.Settings(
                                SettingsDestination.OpenSourceLicenses,
                                workspaceDepth,
                            ),
                        )
                    SettingsDestination.FeatureSwitches ->
                        listOfNotNull(
                            workflowBase,
                            base,
                            overview,
                            WorkspaceScreen.Settings(
                                SettingsDestination.DeveloperOptions,
                                workspaceDepth,
                            ),
                        )
                    SettingsDestination.MemberCreditBalances ->
                        listOfNotNull(
                            workflowBase,
                            base,
                            overview,
                            WorkspaceScreen.Settings(
                                SettingsDestination.CreditBalance,
                                workspaceDepth,
                            ),
                        )
                    SettingsDestination.CreditUsage ->
                        if (creditUsageFromBalance) {
                            listOfNotNull(
                                workflowBase,
                                base,
                                overview,
                                WorkspaceScreen.Settings(
                                    SettingsDestination.CreditBalance,
                                    workspaceDepth,
                                ),
                            )
                        } else {
                            listOfNotNull(workflowBase, base, overview)
                        }
                    else -> listOfNotNull(workflowBase, base, overview)
                }
            deduplicateBackStack(ancestors + screen, WorkspaceScreen::key)
        }
        is WorkspaceScreen.Workspace -> {
            val returnRoute = workflowReturnRoute(workflowRoute, wide).takeIf { chatFromWorkflows }
            if (
                returnRoute != null &&
                    opensWorkflowDirectly(
                        route = returnRoute,
                        searchOpen = workflowOriginSearchOpen,
                    )
            ) {
                listOf(WorkspaceScreen.DirectWorkflow(returnRoute, workflowDepth), screen)
            } else {
                listOf(screen)
            }
        }
    }

internal fun resolveContextualBackPages(
    hasLinkedFrom: Boolean,
    recoveryNewChatOrigin: WorkspaceNavigation?,
    target: WorkspaceTarget,
    returnsToForYou: Boolean,
    artifactSource: String?,
    mainPage: (WorkspaceTarget) -> WorkspaceDetailPage.Main,
): List<WorkspaceDetailPage> {
    if (hasLinkedFrom) return emptyList()
    return when {
        recoveryNewChatOrigin != null && target is WorkspaceTarget.NewChat -> {
            val originTarget = navigationTarget(recoveryNewChatOrigin)
            val originChatId = (originTarget as? WorkspaceTarget.Chat)?.id
            val rootOrigin =
                when {
                    recoveryNewChatOrigin.artifacts?.sourceId != null ->
                        WorkspaceDetailPage.Hub(HubDetailKind.Artifact)
                    originChatId != null &&
                        recoveryNewChatOrigin.forYouReturnThread == originChatId ->
                        mainPage(WorkspaceTarget.ForYou)
                    else -> null
                }
            listOfNotNull(rootOrigin, mainPage(originTarget))
        }
        returnsToForYou -> listOf(mainPage(WorkspaceTarget.ForYou))
        artifactSource != null -> listOf(WorkspaceDetailPage.Hub(HubDetailKind.Artifact))
        else -> emptyList()
    }
}

internal fun buildDetailBackStack(
    detailPage: WorkspaceDetailPage,
    detailRoute: WorkspaceDetailRoute,
    mainRoute: WorkspaceDetailRoute,
    baseDetailAncestors: List<WorkspaceDetailRoute>,
    findRoute: WorkspaceDetailRoute? = null,
    findMatchMainRoute: WorkspaceDetailRoute? = null,
): List<WorkspaceDetailRoute> {
    val raw =
        when (detailPage) {
            is WorkspaceDetailPage.Hub -> listOf(detailRoute)
            is WorkspaceDetailPage.Main ->
                if (detailPage.findMatch && findRoute != null) {
                    baseDetailAncestors + mainRoute + findRoute + detailRoute
                } else {
                    baseDetailAncestors + detailRoute
                }
            is WorkspaceDetailPage.Find -> baseDetailAncestors + mainRoute + detailRoute
            is WorkspaceDetailPage.FullCode,
            is WorkspaceDetailPage.InlineArtifact,
            is WorkspaceDetailPage.DraftPreview,
            is WorkspaceDetailPage.Resources ->
                if (findRoute != null && findMatchMainRoute != null) {
                    baseDetailAncestors + mainRoute + findRoute + findMatchMainRoute + detailRoute
                } else {
                    baseDetailAncestors + mainRoute + detailRoute
                }
        }
    return assignDetailRouteSlotKeys(raw)
}

internal fun resolveLinkReturnPage(
    entry: ConversationLinkReturn,
    hasVisibleChat: (String) -> Boolean,
    unavailableHistoryThreads: Set<String>,
    hasChatArtifacts: Boolean,
    hasChats: Boolean,
    retainedExternalImageId: () -> String?,
    activePreviewInitialLink: () -> String?,
    knownArtifactKind: (String, String) -> ArtifactKind?,
    mainPage: (WorkspaceTarget) -> WorkspaceDetailPage.Main,
): WorkspaceDetailPage? {
    if (!hasVisibleChat(entry.threadId) || entry.threadId in unavailableHistoryThreads) {
        return null
    }
    val sourceNav = entry.navigation
    if (sourceNav.chatResourcesId != null) {
        if (!hasChatArtifacts || !hasChats || sourceNav.chatResourcesId != entry.threadId) {
            return null
        }
        return WorkspaceDetailPage.Resources(
            threadId = entry.threadId,
            retainedPreviewVisit = entry.preview.takeIf { entry.fromPreview },
            automations = sourceNav.chatAutomations,
        )
    }
    val rawLink = sourceNav.chatArtifactLink
    if (rawLink != null) {
        if (!hasChatArtifacts) return null
        val resolvedLink =
            when (rawLink) {
                RetainedExternalImagePreview ->
                    entry.preview?.initialLink ?: retainedExternalImageId()
                MermaidChatImageSource ->
                    entry.preview?.initialLink?.takeIf { it == rawLink }
                        ?: activePreviewInitialLink()?.takeIf { it == rawLink }
                else -> rawLink
            } ?: return null
        val resolvedVisit = entry.preview?.takeIf { it.initialLink == resolvedLink }
        if (rawLink == MermaidChatImageSource && resolvedVisit == null) return null
        val stateKey = sourceNav.inlineArtifactPageKey() ?: return null
        val opensImage =
            resolvedVisit?.opensImage
                ?: (knownArtifactKind(resolvedLink, entry.threadId) == ArtifactKind.Image)
        return WorkspaceDetailPage.InlineArtifact(
            stateKey = stateKey,
            link = resolvedLink,
            threadId = entry.threadId,
            visit = resolvedVisit,
            opensImage = opensImage,
        )
    }
    return mainPage(WorkspaceTarget.Chat(entry.threadId))
}

internal data class UnderlayMainBackState(
    val showsBack: Boolean,
    val usePreviewBackLabel: Boolean,
)

internal fun resolveUnderlayMainBackState(
    pageTarget: WorkspaceTarget,
    currentTarget: WorkspaceTarget,
    wide: Boolean,
    recoveryNewChatOrigin: WorkspaceNavigation?,
    linkReturns: List<ConversationLinkReturn>,
    chatFromWorkflows: Boolean,
): UnderlayMainBackState {
    val chatTarget = pageTarget as? WorkspaceTarget.Chat
    val recoveryOrigin = recoveryNewChatOrigin.takeIf { currentTarget is WorkspaceTarget.NewChat }
    val recoveryChatId = (recoveryOrigin?.target as? WorkspaceTarget.Chat)?.id
    val recoveryBack =
        recoveryOrigin != null &&
            (recoveryOrigin.artifacts?.sourceId != null ||
                (recoveryChatId != null && recoveryOrigin.forYouReturnThread == recoveryChatId))
    val underlayLinkIndex =
        if (chatTarget != null && linkReturns.isNotEmpty()) {
            linkReturns.indexOfLast {
                it.threadId == chatTarget.id &&
                    it.navigation.chatResourcesId == null &&
                    it.navigation.chatArtifactLink == null
            }
        } else -1
    val underlayReturn = linkReturns.getOrNull(underlayLinkIndex)
    val underlayReturnBack =
        underlayReturn != null &&
            (underlayLinkIndex > 0 ||
                underlayReturn.navigation.artifacts?.sourceId != null ||
                chatFromWorkflows ||
                underlayReturn.navigation.forYouReturnThread == underlayReturn.threadId)
    val underlayReturnPreviewBack =
        underlayReturn != null &&
            ((underlayLinkIndex > 0 && linkReturns[underlayLinkIndex - 1].fromPreview) ||
                (underlayLinkIndex == 0 && underlayReturn.navigation.artifacts?.sourceId != null))
    return UnderlayMainBackState(
        showsBack =
            !wide || pageTarget == WorkspaceTarget.ForYou || recoveryBack || underlayReturnBack,
        usePreviewBackLabel =
            recoveryOrigin?.artifacts?.sourceId != null || underlayReturnPreviewBack,
    )
}

internal fun resolveWorkspaceDetailPage(
    activeHubDetailKind: HubDetailKind?,
    paneCodeVisit: ConversationCodeVisit?,
    inlineArtifactStateKey: String?,
    inlineArtifactLink: String?,
    inlineArtifactThreadId: String?,
    inlineArtifactVisit: ArtifactPreviewVisit?,
    openingInlineImage: Boolean,
    draftPreviewVisit: ChatDraftPreviewVisit?,
    conversationMissing: Boolean,
    resourcesId: String?,
    activeFindVisit: ConversationFindVisit?,
    mainDetailPage: WorkspaceDetailPage.Main,
    chatAutomations: Boolean = false,
): WorkspaceDetailPage =
    when {
        activeHubDetailKind != null -> WorkspaceDetailPage.Hub(activeHubDetailKind)
        paneCodeVisit != null -> WorkspaceDetailPage.FullCode(paneCodeVisit)
        inlineArtifactStateKey != null && inlineArtifactLink != null && !conversationMissing ->
            WorkspaceDetailPage.InlineArtifact(
                inlineArtifactStateKey,
                inlineArtifactLink,
                inlineArtifactThreadId,
                inlineArtifactVisit,
                openingInlineImage,
            )
        draftPreviewVisit != null && !conversationMissing ->
            WorkspaceDetailPage.DraftPreview(
                draftPreviewVisit.composerTarget,
                draftPreviewVisit,
            )
        resourcesId != null ->
            WorkspaceDetailPage.Resources(resourcesId, automations = chatAutomations)
        activeFindVisit != null -> WorkspaceDetailPage.Find(activeFindVisit)
        else -> mainDetailPage
    }

internal data class WorkspaceHubVisibility(
    val artifactSource: String?,
    val showingDirectConnector: Boolean,
    val showingDirectWorkflow: Boolean,
    val workspaceActive: Boolean,
    val workspaceSearchOpen: Boolean,
    val searchActive: Boolean,
    val searchKeyword: String,
    val searchWorkflowsAvailable: Boolean,
    val searchArtifactsAvailable: Boolean,
    val searchConnectorsAvailable: Boolean,
    val searchComputersAvailable: Boolean = false,
    val hubSelectedArtifactId: String?,
    val hubSelectedWorkflowId: String?,
    val hubSelectedConnectorTarget: ConnectorTarget?,
    val hubCreatingCustomConnector: Boolean = false,
    val hubSelectedComputerId: String? = null,
    val selectedHubDetail: HubDetailKind?,
    val activeHubDetailKind: HubDetailKind?,
    val phoneHubDetailVisible: Boolean,
    val hubShowingDirectoryDetail: Boolean,
    val workflowsFullVisible: Boolean,
    val workflowsSearchVisible: Boolean,
    val connectorBrowseFilter: ConnectorBrowseFilter?,
    val artifactsFromAllSearch: Boolean,
    val artifactsCatalogOpen: Boolean,
    val artifactsHubActive: Boolean,
    val connectorsCatalogOpen: Boolean,
    val connectorsAllSearchOpen: Boolean,
    val connectorsHubOpen: Boolean,
    val connectorsOpen: Boolean,
    val selectedConnector: ConnectorTarget?,
    val connectorDirectoryVisible: Boolean,
    val computersCatalogOpen: Boolean = false,
    val computersDirectoryVisible: Boolean = false,
    val computersAllSearchOpen: Boolean = false,
    val computersHubOpen: Boolean = false,
)

internal fun computeWorkspaceHubVisibility(
    navigation: WorkspaceNavigation,
    workflowRoute: WorkflowsRoute,
    artifactSelectedId: String?,
    connectorDirectory: ConnectorDirectoryState,
    computersDirectory: ComputersDirectoryState = ComputersDirectoryState(),
    activeHubSearchType: WorkspaceSearchType,
    activeHubSearchKeyword: String,
    showingDirectConnector: Boolean,
    directConnectorSlug: String?,
    wide: Boolean,
    hasWorkflows: Boolean,
    hasArtifacts: Boolean,
    hasConnectors: Boolean,
    hasComputers: Boolean = false,
    hasListOwner: Boolean,
    hubCreatingCustomConnector: Boolean = false,
    pendingCreatedCustomConnector: ConnectorTarget? = null,
): WorkspaceHubVisibility {
    val artifactSource = navigation.artifacts?.sourceId
    val showingDirectWorkflow =
        !showingDirectConnector && opensWorkflowDirectly(workflowRoute, navigation.search.isOpen)
    val workspaceActive =
        navigation.settings == null && !showingDirectConnector && !showingDirectWorkflow
    val workspaceSearchOpen = artifactSource == null && navigation.search.isOpen
    val searchActive = workspaceActive && workspaceSearchOpen
    val searchKeyword =
        activeHubSearchKeyword
            .takeIf { workspaceSearchOpen || navigation.search != SearchRoute.Closed }
            .orEmpty()
    val hubSelectedArtifactId =
        (navigation.artifacts?.searchResultId ?: artifactSelectedId).takeIf { workspaceSearchOpen }
    val hubSelectedWorkflowId =
        workflowRoute.id.takeIf {
            workspaceSearchOpen &&
                workflowRoute.mode == WorkflowsMode.Directory &&
                !opensWorkflowDirectly(workflowRoute, navigation.search.isOpen)
        }
    val hubSelectedConnectorTarget =
        (connectorDirectory.target ?: pendingCreatedCustomConnector).takeIf { workspaceSearchOpen }
    val creatingCustomConnector =
        workspaceSearchOpen && hubSelectedConnectorTarget == null && hubCreatingCustomConnector
    val hubSelectedComputerId = computersDirectory.deviceId.takeIf { workspaceSearchOpen }
    val selectedHubDetail =
        resolveSelectedHubDetail(
            hubSelectedWorkflowId,
            hubSelectedConnectorTarget,
            hubSelectedArtifactId,
            hubCreatingCustomConnector = creatingCustomConnector,
            hubSelectedComputerId = hubSelectedComputerId,
        )
    val activeHubDetailKind =
        resolveActiveHubDetailKind(
            selectedHubDetail = selectedHubDetail,
            workspaceSearchOpen = workspaceSearchOpen,
            wide = wide,
            searchType = activeHubSearchType,
        )
    val phoneHubDetailVisible = !wide && selectedHubDetail != null
    val hubShowingDirectoryDetail = activeHubDetailKind != null
    val workflowsDirectoryOpen =
        searchActive && activeHubSearchType == WorkspaceSearchType.Workflows
    val workflowsFullVisible =
        showingDirectWorkflow ||
            (searchActive && (workflowsDirectoryOpen || hubSelectedWorkflowId != null))
    val workflowsSearchVisible =
        searchActive &&
            activeHubSearchType == WorkspaceSearchType.All &&
            activeHubSearchKeyword.isNotEmpty()
    val connectorBrowseFilter =
        resolveConnectorBrowseFilter(
            workspaceSearchOpen = workspaceSearchOpen,
            searchType = activeHubSearchType,
            keyword = activeHubSearchKeyword,
            scope = connectorDirectory.scope,
            category = connectorDirectory.category,
        )
    val artifactsFromAllSearch = workspaceSearchOpen && navigation.artifacts?.searchResultId != null
    val artifactsCatalogOpen = searchActive && activeHubSearchType == WorkspaceSearchType.Artifacts
    val artifactsHubActive = artifactsCatalogOpen || (searchActive && hubSelectedArtifactId != null)
    val connectorsCatalogOpen =
        searchActive && activeHubSearchType == WorkspaceSearchType.Connectors
    val connectorsAllSearchOpen =
        searchActive &&
            activeHubSearchType == WorkspaceSearchType.All &&
            activeHubSearchKeyword.isNotEmpty()
    val connectorsHubOpen =
        searchActive &&
            (connectorsCatalogOpen ||
                connectorsAllSearchOpen ||
                hubSelectedConnectorTarget != null ||
                creatingCustomConnector)
    val connectorsOpen = connectorsHubOpen || showingDirectConnector
    val selectedConnector =
        directConnectorSlug?.let(ConnectorTarget::Builtin)
            ?: hubSelectedConnectorTarget.takeIf { searchActive }
    val connectorDirectoryVisible =
        connectorsCatalogOpen &&
            (wide || (hubSelectedConnectorTarget == null && !creatingCustomConnector))
    val computersCatalogOpen = searchActive && activeHubSearchType == WorkspaceSearchType.Computers
    val computersDirectoryVisible = computersCatalogOpen && (wide || hubSelectedComputerId == null)
    val computersAllSearchOpen =
        searchActive &&
            activeHubSearchType == WorkspaceSearchType.All &&
            activeHubSearchKeyword.isNotEmpty()
    val computersHubOpen =
        searchActive &&
            (computersCatalogOpen || computersAllSearchOpen || hubSelectedComputerId != null)
    return WorkspaceHubVisibility(
        artifactSource = artifactSource,
        showingDirectConnector = showingDirectConnector,
        showingDirectWorkflow = showingDirectWorkflow,
        workspaceActive = workspaceActive,
        workspaceSearchOpen = workspaceSearchOpen,
        searchActive = searchActive,
        searchKeyword = searchKeyword,
        searchWorkflowsAvailable = hasWorkflows || !hasListOwner,
        searchArtifactsAvailable = hasArtifacts || !hasListOwner,
        searchConnectorsAvailable = hasConnectors || !hasListOwner,
        searchComputersAvailable = hasComputers || !hasListOwner,
        hubSelectedArtifactId = hubSelectedArtifactId,
        hubSelectedWorkflowId = hubSelectedWorkflowId,
        hubSelectedConnectorTarget = hubSelectedConnectorTarget,
        hubCreatingCustomConnector = creatingCustomConnector,
        hubSelectedComputerId = hubSelectedComputerId,
        selectedHubDetail = selectedHubDetail,
        activeHubDetailKind = activeHubDetailKind,
        phoneHubDetailVisible = phoneHubDetailVisible,
        hubShowingDirectoryDetail = hubShowingDirectoryDetail,
        workflowsFullVisible = workflowsFullVisible,
        workflowsSearchVisible = workflowsSearchVisible,
        connectorBrowseFilter = connectorBrowseFilter,
        artifactsFromAllSearch = artifactsFromAllSearch,
        artifactsCatalogOpen = artifactsCatalogOpen,
        artifactsHubActive = artifactsHubActive,
        connectorsCatalogOpen = connectorsCatalogOpen,
        connectorsAllSearchOpen = connectorsAllSearchOpen,
        connectorsHubOpen = connectorsHubOpen,
        connectorsOpen = connectorsOpen,
        selectedConnector = selectedConnector,
        connectorDirectoryVisible = connectorDirectoryVisible,
        computersCatalogOpen = computersCatalogOpen,
        computersDirectoryVisible = computersDirectoryVisible,
        computersAllSearchOpen = computersAllSearchOpen,
        computersHubOpen = computersHubOpen,
    )
}
