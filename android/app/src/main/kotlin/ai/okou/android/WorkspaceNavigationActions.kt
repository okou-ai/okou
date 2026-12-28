package ai.okou.android

import ai.okou.android.chat.ChatRowAction
import ai.okou.android.chat.ComposerFeedbackSelection
import ai.okou.android.chat.ComposerPrefillResult
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ConversationLinkSource
import ai.okou.android.chat.ConversationShareVisit
import ai.okou.android.chat.HistoryMessage
import ai.okou.android.chat.ProjectMoveFocus
import ai.okou.android.chat.WorkspaceRenameTarget
import ai.okou.android.chat.startFork
import ai.okou.android.state.SavedStatePolicy
import ai.okou.android.state.SearchRoute
import ai.okou.android.state.SettingsDestination
import ai.okou.android.state.WorkflowChatReturn
import ai.okou.android.state.WorkflowConnectorVisit
import ai.okou.android.state.WorkflowDraftAction
import ai.okou.android.state.WorkflowTab
import ai.okou.android.state.WorkflowsMode
import ai.okou.android.state.WorkflowsRoute
import ai.okou.android.state.WorkspaceTarget
import androidx.compose.runtime.Stable

@Stable
internal class WorkspaceNavigationActions(private val state: WorkspaceState) {
    private val models
        get() = state.models

    private val chrome
        get() = state.chrome

    private val platform
        get() = state.platform

    fun dismissComposerOptionsFor(composerKey: String?) {
        state.dismissedComposerOptions =
            appendDismissedComposerOption(
                state.dismissedComposerOptions,
                composerKey,
                SavedStatePolicy.CONVERSATION_STATES,
            )
    }

    fun syncWorkflowDestination(route: WorkflowsRoute, open: Boolean) {
        val retainCurrentVisit =
            state.showingDirectConnector || (open && state.workflowConnectionReturn != null)
        val selectedId = route.id.takeUnless { route.mode == WorkflowsMode.Chat }
        models.workflows?.let {
            if (open) {
                it.select(selectedId, route.tab)
                it.visibilityChanged(true, retainCurrentVisit = retainCurrentVisit)
            } else {
                it.visibilityChanged(false, retainCurrentVisit = retainCurrentVisit)
                if (!retainCurrentVisit && selectedId == null) {
                    it.select(null)
                }
            }
        }
    }

    fun changeWorkflowRoute(route: WorkflowsRoute) {
        if (route != state.workflowRoute) state.workflowConnectionReturn = null
        val routeOpen =
            isWorkflowDestinationOpen(
                route = route,
                showingDirectConnector = state.showingDirectConnector,
                searchActive = state.hub.searchActive,
                searchType = state.activeHubSearch.type,
                searchOpen = state.navigation.search.isOpen,
            )
        syncWorkflowDestination(route, routeOpen)
        state.workflowRoute = route
    }

    fun retainWorkflowPage(id: String): Boolean =
        state.workflowRoute.id == id || state.workflowChatReturns.any { it.route.id == id }

    fun removeSavedWorkflowDetail(id: String?) {
        if (id != null && state.workflowChatReturns.none { it.route.id == id }) {
            chrome.workflowPageState.removeState("workflow:$id")
        }
    }

    fun replaceWorkflowReturns(returns: List<WorkflowChatReturn>, depth: Int = 0) {
        val retired = state.workflowChatReturns
        state.workflowChatReturns = returns
        state.workflowReturnDepth = depth
        for (entry in retired) {
            val id = entry.route.id ?: continue
            if (!retainWorkflowPage(id)) chrome.workflowPageState.removeState("workflow:$id")
        }
    }

    fun clearWorkflowDraftReturn(draftReturn: WorkflowDraftAction?) {
        val route = state.workflowRoute
        if (
            route.mode == WorkflowsMode.Directory &&
                draftReturn != null &&
                route.draftReturn == draftReturn
        ) {
            state.workflowRoute = route.copy(draftReturn = null)
        }
    }

    fun cancelWorkflowDraftHandoff() {
        clearWorkflowDraftReturn(models.workflows?.cancelDraftHandoff()?.draftReturn)
    }

    fun closeCodeReader() {
        platform.cancelNotificationRouting()
        state.codeReading.close()
        if (state.listWidth == null && state.hub.searchActive) {
            state.hubActions.releaseSearchFocus()
            state.navigation = state.navigation.copy(search = SearchRoute.ReturnOnBack)
        }
    }

    fun openWorkflows(
        id: String,
        tab: WorkflowTab = WorkflowTab.Instructions,
        sourceRow: String? = null,
        triggerSource: ConversationLinkSource? = null,
    ) {
        platform.cancelNotificationRouting()
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        val transition =
            buildOpenWorkflowTransition(
                currentRoute = state.workflowRoute,
                currentOrigin = state.workflowOrigin,
                currentNavigation = state.navigation,
                currentReturns = state.workflowChatReturns,
                currentReturnDepth = state.workflowReturnDepth,
                workflowId = id,
                tab = tab,
                sourceRow = sourceRow,
                triggerSource = triggerSource,
            )
        replaceWorkflowReturns(transition.nextReturns, transition.nextReturnDepth)
        state.workflowOrigin = transition.nextOrigin
        state.workflowDraftError = null
        transition.evictedWorkflowId?.let(::removeSavedWorkflowDetail)
        changeWorkflowRoute(transition.nextRoute)
    }

    fun finishWorkflowArtifactSource(restore: Boolean) {
        val selectedId = state.detailHubArtifactId
        if (state.hubArtifacts.finishWorkflowDraft(selectedId, restore)) {
            models.artifacts?.previewStore?.finishSourceDetour(restore)
        }
    }

    fun closeWorkflows(restoreSource: Boolean = true) {
        cancelWorkflowDraftHandoff()
        state.workflowConnectionReturn = null
        val transition =
            buildCloseWorkflowTransition(
                currentRoute = state.workflowRoute,
                currentOrigin = state.workflowOrigin,
                currentNavigation = state.navigation,
                currentReturns = state.workflowChatReturns,
                currentReturnDepth = state.workflowReturnDepth,
                restoreSource = restoreSource,
            )
        transition.restoreLinkPosition?.let { state.linkPosition = it }
        transition.restoreLinkFocusKey?.let { chrome.linkFocusKey = it }
        state.workflowOrigin = transition.nextOrigin
        changeWorkflowRoute(transition.nextRoute)
        replaceWorkflowReturns(transition.nextReturns, transition.nextReturnDepth)
        transition.evictClosedId?.let(::removeSavedWorkflowDetail)
        if (transition.finishArtifactSource) finishWorkflowArtifactSource(restore = false)
    }

    fun leaveWorkflowChat(): Boolean {
        if (!state.chatFromWorkflows) return false
        closeWorkflows(restoreSource = false)
        return true
    }

    fun returnToWorkflows() {
        if (!state.chatFromWorkflows) return
        state.conversationActions.clearConversationLinks()
        state.conversationActions.clearConversationReturnFocus()
        models.composer?.closeDraftPreview(restoreFocus = false)
        if (state.workflowOrigin.artifacts?.sourceId != null) {
            finishWorkflowArtifactSource(restore = true)
        }
        state.navigation = state.workflowOrigin
        changeWorkflowRoute(workflowReturnRoute(state.workflowRoute, state.listWidth != null))
    }

    fun finishRenameFocus(request: WorkspaceRenameTarget) {
        models.namePresentation?.finishFocus(request)
    }

    fun dismissOverlaysForDeepLink() {
        // Capture current target before closing workflows/hub state.
        val shareOriginComposerKey =
            resolveDeepLinkOriginComposerKey(
                target = state.target,
                wide = state.listWidth != null,
            )
        state.deepLinkEpoch++
        platform.dismissHostOverlays()
        state.artifactVisit.search.reset()
        state.workflowConnectorVisit = null
        state.workflowConnectionReturn = null
        if (state.workflowRoute.mode != WorkflowsMode.Closed) {
            closeWorkflows(restoreSource = false)
        }
        state.hubActions.resetDirectories()
        dismissComposerOptionsFor(shareOriginComposerKey)
        models.connectors?.select(null)
        state.conversationActions.closeConversationPages()
        state.codeReading.close()
        chrome.confirmingProjectDelete = null
        models.namePresentation?.editor?.let { models.namePresentation?.dismiss(it) }
        models.namePresentation?.projectCreation?.let { editor ->
            models.namePresentation?.dismissProjectCreation(editor, models.chats)
        }
        chrome.focusSearch = false
        state.conversationActions.clearConversationReturnFocus()
        state.restoreForYouEntry = false
        chrome.restoreShareFocus = false
        models.sharing?.let { owner -> owner.visit.value?.let(owner::close) }
        chrome.restoreSearchFocus = false
        chrome.restoreSettingsFocus = false
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        models.composer?.closeDraftPreview(restoreFocus = false)
        models.composer?.replyFork?.let { models.composer?.closeFork(it) }
        chrome.shareEpoch++
        chrome.composerOverlayDismiss++
        state.pendingComposerEntry = null
        state.navigation = dismissOverlaysNavigation(state.navigation)
    }

    fun workflowDraft(
        prefix: String,
        workflowId: String? = null,
        draftReturn: WorkflowDraftAction? = null,
    ) {
        val activeComposer = models.composer ?: return
        val activeWorkflows = models.workflows ?: return
        if (!state.workspaceReady) return
        val route = state.workflowRoute
        val useOriginTab = route.tab.takeIf { draftReturn == WorkflowDraftAction.Use }
        val started =
            activeWorkflows.startDraftHandoff(
                workflowId,
                state.navigation,
                useOriginTab,
                draftReturn,
            ) {
                activeComposer.prefillNew(prefix) == ComposerPrefillResult.Ready
            }
        if (!started) return
        platform.cancelNotificationRouting()
        if (draftReturn != null) {
            state.workflowRoute = route.copy(draftReturn = draftReturn)
        }
        state.workflowDraftError = null
    }

    fun back(step: WorkspaceBackStep) {
        platform.cancelNotificationRouting()
        val nav = state.navigation
        when (step) {
            WorkspaceBackStep.CloseFind ->
                state.conversationActions.closeFind(returnToActions = true)
            WorkspaceBackStep.ReturnFindToResults -> {
                val find = state.findVisit
                if (find?.target != null) {
                    platform.focus.clearFocus()
                    find.returnToResults()
                }
            }
            is WorkspaceBackStep.NavigateSettings -> {
                if (step.clearModelAccountsFailure) {
                    chrome.restoreModelAccountsFailureId = null
                }
                state.navigation =
                    nav.copy(
                        settings = step.next,
                        settingsReturnDirectly =
                            if (step.resetReturnDirectly) false else nav.settingsReturnDirectly,
                    )
            }
            is WorkspaceBackStep.ReturnFromLink -> {
                if (state.linkDepth == step.expectedDepth) {
                    state.conversationActions.returnFromLink()
                }
            }
            is WorkspaceBackStep.ReturnFromRecoveryNewChat ->
                state.conversationActions.returnFromRecoveryNewChat(step.origin)
            WorkspaceBackStep.ReturnToForYou ->
                state.navigation =
                    nav.copy(target = WorkspaceTarget.ForYou, forYouReturnThread = null)
            WorkspaceBackStep.ExitForYouToList -> {
                state.restoreForYouEntry = true
                state.conversationActions.returnToList()
            }
            WorkspaceBackStep.ReturnFromArtifactSource ->
                state.conversationActions.returnFromArtifactSource()
            WorkspaceBackStep.CloseSearch -> state.hubActions.closeSearch()
            WorkspaceBackStep.ReturnToWorkflows -> returnToWorkflows()
            WorkspaceBackStep.ReturnToList -> state.conversationActions.returnToList()
        }
    }

    fun finishShare(visit: ConversationShareVisit?) {
        if (visit == null || models.sharing?.close(visit) != true) return
        if (visit.replyId == null) {
            chrome.restoreConversationActionsThreadId =
                visit.threadId.takeIf { chrome.restoreShareFocus }
            chrome.restoreShareFocus = false
        }
    }

    fun isProjectDraftTargetActive(draft: ComposerTarget): Boolean =
        when (val route = state.navigation.target) {
            is WorkspaceTarget.NewChat -> route.projectId == draft.projectId
            WorkspaceTarget.List ->
                state.listWidth != null &&
                    state.target == WorkspaceTarget.List &&
                    models.composer != null &&
                    draft.projectId == null
            else -> false
        }

    fun handOffRecoveredProjectDraft(recovered: ComposerTarget) {
        val newChat = state.target as? WorkspaceTarget.NewChat
        if (
            newChat?.projectId != null &&
                newChat.projectId == recovered.projectId &&
                state.navigation.target == newChat
        ) {
            chrome.conversations.handOffNewChat(recovered.key)
            state.navigation = state.navigation.copy(target = WorkspaceTarget.NewChat(null))
        }
    }

    fun leaveDirectConnector() {
        if (state.workflowConnectorVisit != null) {
            state.workflowConnectionReturn = state.workflowConnectorVisit
            state.workflowConnectorVisit = null
        }
    }

    fun rowAction(id: String, action: ChatRowAction, fromConversation: Boolean = false): Boolean {
        val nav = state.navigation
        val artifactSource = nav.artifacts?.sourceId
        val chatFromWorkflows = state.chatFromWorkflows
        val feedbackFromConversation = action == ChatRowAction.Delete && fromConversation
        val started =
            models.chats?.performRowAction(
                id,
                action,
                fromConversation,
                feedbackWorkflowId =
                    state.workflowRoute.id.takeIf {
                        feedbackFromConversation && chatFromWorkflows
                    },
                feedbackInSearch =
                    feedbackFromConversation &&
                        !chatFromWorkflows &&
                        artifactSource != id &&
                        returnSearchRoute(nav.search, state.listWidth != null).isOpen,
            ) == true
        if (started && action == ChatRowAction.Delete) {
            when (
                resolveDeleteActiveChatFallback(
                    deletedId = id,
                    activeChatId = state.activeChatId,
                    artifactSource = artifactSource,
                    chatFromWorkflows = chatFromWorkflows,
                )
            ) {
                DeleteActiveChatFallback.ReturnFromArtifactSource ->
                    state.conversationActions.returnFromArtifactSource()
                DeleteActiveChatFallback.ReturnToWorkflows -> returnToWorkflows()
                DeleteActiveChatFallback.ReturnToList -> state.conversationActions.returnToList()
                null -> Unit
            }
        }
        return started
    }

    fun moveChat(from: WorkspaceRenameTarget.Chat, destination: String?): Boolean {
        if (
            models.chats?.moveThreadToProject(
                from.id,
                destination,
                fromConversation = from.fromConversation,
            ) == true && state.showChatList && destination != null
        ) {
            chrome.moveFocus = ProjectMoveFocus(from.id, destination)
            return true
        }
        return false
    }

    fun openForYou() {
        platform.cancelNotificationRouting()
        val leftWorkflowChat = leaveWorkflowChat()
        state.conversationActions.closeConversationPages()
        state.conversationActions.clearConversationReturnFocus()
        if (state.navigation.artifacts?.sourceId != null) {
            state.hubActions.leaveArtifactSource()
        }
        state.hubActions.resetSearchOnExit(SearchRoute.Closed, leftWorkflowChat = leftWorkflowChat)
        state.navigation =
            state.navigation.copy(
                target = WorkspaceTarget.ForYou,
                search = SearchRoute.Closed,
                forYouReturnThread = null,
                searchMessageAnchor = null,
            )
    }

    fun openSettings() {
        platform.cancelNotificationRouting()
        chrome.restoreSettingsFocus = true
        state.conversationActions.clearConversationReturnFocus()
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        state.navigation =
            state.navigation.copy(
                settings = SettingsDestination.Overview,
                settingsReturnDirectly = false,
            )
    }

    fun openSettingsPage(page: SettingsDestination) {
        state.conversationActions.clearConversationReturnFocus()
        val current = state.navigation
        val keepReturnDirectly =
            (current.settings == SettingsDestination.CreditBalance &&
                page == SettingsDestination.MemberCreditBalances) ||
                (current.settings == SettingsDestination.MemberCreditBalances &&
                    page == SettingsDestination.CreditBalance) ||
                (current.settings == SettingsDestination.OpenSourceLicenses &&
                    page == SettingsDestination.OpenSourceLicenseDetail)
        state.navigation =
            current.copy(
                settings = page,
                settingsReturnDirectly = keepReturnDirectly && current.settingsReturnDirectly,
            )
    }

    fun openModelAccountsRecovery(failureId: String) {
        chrome.restoreModelAccountsFailureId = failureId
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        state.navigation =
            state.navigation.copy(
                settings = SettingsDestination.ModelAccounts,
                settingsReturnDirectly = true,
            )
    }

    fun openCreditsRecovery() {
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        state.navigation =
            state.navigation.copy(
                settings = SettingsDestination.CreditBalance,
                settingsReturnDirectly = true,
            )
    }

    fun openFork(
        threadId: String,
        reply: HistoryMessage,
        selection: ComposerFeedbackSelection?,
    ): Boolean {
        val thread = state.liveActiveThread() ?: return false
        if (thread.id != threadId || !state.workspaceReady) return false
        if (models.composer?.startFork(thread, reply, selection) != true) return false
        platform.cancelNotificationRouting()
        return true
    }

    fun openShare(threadId: String) {
        if (models.sharing?.open(threadId) != true) return
        platform.cancelNotificationRouting()
        chrome.restoreShareFocus = true
        platform.focus.clearFocus()
        platform.keyboard?.hide()
    }

    fun createWorkflow() {
        workflowDraft(
            "${platform.strings.workflowCreationPrompt}\n\n",
            draftReturn = WorkflowDraftAction.Create,
        )
    }

    fun changeWorkflowDetailTab(route: WorkflowsRoute, tab: WorkflowTab) {
        changeWorkflowRoute(route.copy(tab = tab, draftReturn = null))
    }

    fun clearWorkflowDraftFocus() {
        state.workflowRoute = state.workflowRoute.copy(draftReturn = null)
    }

    fun openWorkflowConnection(slug: String, ruleId: String?) {
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        state.workflowConnectionReturn = null
        state.workflowConnectorVisit = WorkflowConnectorVisit(slug, ruleId)
    }
}
