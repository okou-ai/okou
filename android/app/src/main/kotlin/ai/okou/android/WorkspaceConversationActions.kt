package ai.okou.android

import ai.okou.android.artifacts.ArtifactChatSourceRequest
import ai.okou.android.artifacts.ArtifactDocumentChatOrigin
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.chat.ComposerPrefillResult
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationFindTarget
import ai.okou.android.chat.ConversationFindVisit
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.ConversationLinkPosition
import ai.okou.android.chat.ConversationLinkSource
import ai.okou.android.chat.ProvisionalChat
import ai.okou.android.chat.SearchMessageAnchor
import ai.okou.android.chat.SearchMessageHit
import ai.okou.android.chat.ThreadResolution
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.chat.triggerFocusMessage
import ai.okou.android.remotedevices.activeCloudChatRowKey
import ai.okou.android.state.ArtifactsDestination
import ai.okou.android.state.ConversationLinkReturn
import ai.okou.android.state.DirectoryOpeningRow
import ai.okou.android.state.SearchRoute
import ai.okou.android.state.SettingsDestination
import ai.okou.android.state.WorkflowTab
import ai.okou.android.state.WorkspaceNavigation
import ai.okou.android.state.WorkspaceTarget
import ai.okou.android.state.inlineArtifactPageKey
import androidx.compose.runtime.Stable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

@Stable
internal class WorkspaceConversationActions(private val state: WorkspaceState) {
    private val models
        get() = state.models

    private val chrome
        get() = state.chrome

    private val platform
        get() = state.platform

    fun openListChat(chat: ConfirmedChat) {
        val leftWorkflowChat =
            state.target != WorkspaceTarget.Chat(chat.id) && state.actions.leaveWorkflowChat()
        openChat(chat, leftWorkflowChat = leftWorkflowChat)
    }

    /** Back from the list to the chat it was opened from, or to New chat without one, as on iOS. */
    fun returnToChat() {
        val last = chrome.conversations.lastId
        val chat = last?.let(state.inputs.listState.value.threads::visibleChat)
        if (chat != null) openListChat(chat)
        else
            startNewChat(
                last?.takeIf { it.startsWith("new:") }?.removePrefix("new:")?.ifEmpty { null },
                resetDestination = false,
            )
    }

    fun openHubChat(chat: ConfirmedChat) {
        val leftWorkflowChat = state.actions.leaveWorkflowChat()
        openChat(chat, fromSearch = true, leftWorkflowChat = leftWorkflowChat)
    }

    fun openCloudActiveChat(chat: ConfirmedChat) {
        val rowKey = activeCloudChatRowKey(chat.id)
        val row =
            chrome.computersPosition.layoutInfo.visibleItemsInfo.firstOrNull {
                it.key == rowKey
            }
        val openingRow = row?.let { DirectoryOpeningRow(it.index, it.offset) }
        openHubChat(chat)
        if (models.listOwner != null) {
            chrome.computersOpeningRow = openingRow
        }
    }

    suspend fun openUsageChat(threadId: String): String? {
        if (models.listOwner == null) return platform.strings.missingChat
        val chat =
            state.inputs.threadsState.value.visibleChat(threadId)
                ?: run {
                    val chats = models.chats ?: return platform.strings.missingChat
                    val resolved = chats.resolveThread(threadId)
                    if (
                        models.chats !== chats ||
                            models.listOwner == null ||
                            state.navigation.settings != SettingsDestination.CreditUsage
                    ) {
                        return null
                    }
                    when (resolved) {
                        is ThreadResolution.Found -> resolved.chat
                        ThreadResolution.Missing -> return platform.strings.missingChat
                        ThreadResolution.ReadFailed -> return platform.strings.historyFailed
                    }
                }
        val leftWorkflowChat = state.actions.leaveWorkflowChat()
        openChat(chat, leftWorkflowChat = leftWorkflowChat)
        return null
    }

    fun openSearchMessage(hit: SearchMessageHit) {
        val activeChats = models.chats ?: return
        val result = activeChats.uiState.value.threads.visibleChat(hit.threadId) ?: return
        val leftWorkflowChat = state.actions.leaveWorkflowChat()
        openConversation(
            threadId = result.id,
            destination = WorkspaceTarget.Chat(result.id),
            fromSearch = true,
            searchMessageAnchor = SearchMessageAnchor(hit.seqId, hit.sourceRange),
            leftWorkflowChat = leftWorkflowChat,
        )
        models.composer?.acknowledge(result.id)
        checkNotNull(models.history).open(result)
    }

    fun resolveSearchMessage(
        chatTarget: WorkspaceTarget.Chat?,
        anchor: SearchMessageAnchor,
        found: Boolean,
        threadId: String,
    ) {
        val nav = state.navigation
        if (nav.target == chatTarget && nav.searchMessageAnchor == anchor) {
            state.navigation = nav.copy(searchMessageAnchor = null)
            if (!found) {
                showConversationNavigationError(threadId, platform.strings.missingMessage)
            }
        }
    }

    fun openProvisionalChat(chat: ProvisionalChat) {
        val leftWorkflowChat = state.actions.leaveWorkflowChat()
        val entry =
            models.composer?.uiState?.value?.journal?.entries?.entries?.firstOrNull {
                it.key.startsWith("new:") && it.value.createdThreadId == chat.threadId
            }
        val pending = models.composer?.uiState?.value?.pendingNewChat(chat.threadId)
        val destination =
            resolveProvisionalChatDestination(
                threadId = chat.threadId,
                pendingNewChatProjectId = pending?.projectId,
                hasPendingNewChat = pending != null,
                journalEntryKey = entry?.key,
            )
        openConversation(
            chat.threadId,
            destination,
            fromSearch = false,
            leftWorkflowChat = leftWorkflowChat,
        )
    }

    fun openChat(
        chat: ConfirmedChat,
        fromSearch: Boolean = false,
        fromLink: Boolean = false,
        keepAttachmentVisit: Boolean = false,
        refreshIfSame: Boolean = false,
        leftWorkflowChat: Boolean = false,
    ) {
        val history = models.history ?: return
        val pending =
            models.composer?.uiState?.value?.pendingNewChat(chat.id).takeIf { models.chats != null }
        val destination =
            if (pending == null) WorkspaceTarget.Chat(chat.id)
            else WorkspaceTarget.NewChat(pending.projectId)
        openConversation(
            threadId = chat.id,
            destination = destination,
            fromSearch = fromSearch,
            fromLink = fromLink,
            keepAttachmentVisit = keepAttachmentVisit,
            leftWorkflowChat = leftWorkflowChat,
        )
        if (models.chats != null && pending == null) models.composer?.acknowledge(chat.id)
        history.open(chat, refreshIfSame = refreshIfSame)
    }

    private fun openConversation(
        threadId: String,
        destination: WorkspaceTarget,
        fromSearch: Boolean,
        fromLink: Boolean = false,
        searchMessageAnchor: SearchMessageAnchor? = null,
        keepAttachmentVisit: Boolean = false,
        leftWorkflowChat: Boolean = false,
    ) {
        platform.cancelNotificationRouting()
        if (!fromLink) clearConversationLinks()
        if (!keepAttachmentVisit) closeResources(preservePage = fromLink)
        // Close Find while the source chat is still the current target.
        closeFind()
        val leavingArtifactSource = state.navigation.artifacts?.sourceId != null && !fromLink
        if (leavingArtifactSource) {
            state.hubActions.leaveArtifactSource()
        }
        val search =
            resolveConversationSearchRoute(
                currentSearch = state.navigation.search,
                fromSearch = fromSearch,
                fromLink = fromLink,
                leavingArtifactSource = leavingArtifactSource,
                wide = state.listWidth != null,
            )
        if (fromSearch) {
            state.hubActions.clearDetailsForChat()
        }
        state.hubActions.resetSearchOnExit(search, leftWorkflowChat = leftWorkflowChat)
        chrome.conversations.open(threadId)
        if (destination is WorkspaceTarget.NewChat) {
            chrome.conversations.open(ComposerTarget(projectId = destination.projectId).key)
        }
        clearConversationReturnFocus()
        val currentNav = state.navigation
        state.navigation =
            currentNav.copy(
                target = destination,
                settings = null,
                settingsReturnDirectly = false,
                search = search,
                artifacts = currentNav.artifacts.takeUnless { fromLink },
                searchMessageAnchor = searchMessageAnchor,
                forYouReturnThread = null,
            )
    }

    suspend fun startComputerChat(deviceId: String, name: String): Boolean {
        val composer = models.composer ?: return false
        val projectId = (state.target as? WorkspaceTarget.NewChat)?.projectId
        if (!state.workspaceReady || state.computersDirectory.deviceId != deviceId) return false
        if (composer.prefillComputer(deviceId, name, projectId) != ComposerPrefillResult.Ready)
            return false
        if (models.composer !== composer || state.computersDirectory.deviceId != deviceId)
            return false
        state.hubActions.closeSearchNow()
        startNewChat(projectId, resetDestination = false)
        return true
    }

    fun startNewChat(projectId: String?, resetDestination: Boolean = true) {
        val activeComposer = models.composer ?: return
        platform.cancelNotificationRouting()
        val leftWorkflowChat = state.actions.leaveWorkflowChat()
        clearConversationLinks()
        closeResources()
        clearConversationReturnFocus()
        val leavingArtifactSource = state.navigation.artifacts?.sourceId != null
        if (leavingArtifactSource) {
            state.hubActions.leaveArtifactSource()
        }
        if (resetDestination) activeComposer.beginNew(projectId)
        chrome.conversations.open(ComposerTarget(projectId = projectId).key)
        val search =
            resolveStartNewChatSearchRoute(
                currentSearch = state.navigation.search,
                leavingArtifactSource = leavingArtifactSource,
            )
        state.hubActions.resetSearchOnExit(search, leftWorkflowChat = leftWorkflowChat)
        state.navigation =
            state.navigation.copy(
                target = WorkspaceTarget.NewChat(projectId),
                search = search,
                searchMessageAnchor = null,
            )
    }

    fun openRecoveryNewChat(projectId: String?) {
        val origin = state.navigation
        startNewChat(projectId)
        state.recoveryNewChatOrigin = origin
    }

    fun returnFromRecoveryNewChat(origin: WorkspaceNavigation) {
        if (state.recoveryNewChatOrigin == null) return
        state.recoveryNewChatOrigin = null
        state.navigation = origin
        val threadId = (origin.target as? WorkspaceTarget.Chat)?.id
        threadId?.let(chrome.conversations::open)
        threadId
            ?.let { state.inputs.listState.value.threads.visibleChat(it) }
            ?.let { models.authorizedHistory?.open(it) }
    }

    fun returnToList() {
        clearConversationLinks()
        closeResources()
        clearConversationReturnFocus()
        val returningThreadId = (state.navigation.target as? WorkspaceTarget.Chat)?.id
        val search = returnSearchRoute(state.navigation.search, state.listWidth != null)
        if (
            returningThreadId != null &&
                state.navigation.search == SearchRoute.ReturnOnBack &&
                search.isOpen &&
                state.activeHubSearch.type == WorkspaceSearchType.Computers &&
                state.computersDirectory.deviceId == null
        ) {
            chrome.computersReturnFocus.returningFrom(
                activeCloudChatRowKey(returningThreadId),
                previousIndex = chrome.computersOpeningRow?.index,
                rowOffset = chrome.computersOpeningRow?.offset,
            )
            chrome.computersOpeningRow = null
        }
        state.hubActions.resetSearchOnExit(search)
        state.navigation =
            state.navigation.copy(
                target = WorkspaceTarget.List,
                search = search,
                searchMessageAnchor = null,
                forYouReturnThread = null,
            )
    }

    fun openMessageLink(link: ConversationLink, source: ConversationLinkSource) {
        val target = state.target
        when (link) {
            is ConversationLink.Mail -> {
                val threadId = (target as? WorkspaceTarget.Chat)?.id
                if (!openMailLink(platform.context, link.uri) && threadId != null) {
                    showConversationNavigationError(threadId, platform.strings.mailAppUnavailable)
                }
            }
            is ConversationLink.Workflow -> {
                val current = state.liveActiveThread() ?: return
                if (
                    link in chrome.unavailableTriggerLinks ||
                        !models.workflows?.state?.value.allowsTriggerLinks
                ) {
                    showConversationNavigationError(current.id, platform.strings.linkUnavailable)
                    return
                }
                chrome.linkFocusKey = null
                state.actions.openWorkflows(
                    link.workflowId,
                    WorkflowTab.Automations,
                    triggerSource = source,
                )
            }
            is ConversationLink.Web -> {
                val artifactLink =
                    if (
                        state.navigation.chatResourcesId == null &&
                            triggerFocusMessage(source.key) == null
                    ) {
                        models.chatArtifacts?.parseArtifact(link)?.previewLink
                    } else null
                if (artifactLink != null) {
                    openChatArtifact(artifactLink, "link/${source.key}")
                } else {
                    openConversationWebLink(
                        link.url.toString(),
                        (target as? WorkspaceTarget.Chat)?.id,
                    )
                }
            }
            is ConversationLink.Chat -> openChatLink(link, source)
        }
    }

    fun showArtifactSource(request: ArtifactChatSourceRequest) {
        platform.cancelNotificationRouting()
        openChatLink(request.chat, ConversationLinkSource("", null), request.origin)
    }

    private fun openChatLink(
        link: ConversationLink.Chat,
        source: ConversationLinkSource,
        documentOrigin: ArtifactDocumentChatOrigin? = null,
    ) {
        val current = state.liveActiveThread() ?: return
        val destination = state.inputs.listState.value.threads.visibleChat(link.threadId)
        if (destination == null) {
            showConversationNavigationError(current.id, platform.strings.linkUnavailable)
            return
        }
        val fromPreview = documentOrigin != null
        if (destination.id == current.id && link.anchor == null && !fromPreview) return
        val preview = models.chatArtifacts?.previewVisit.takeIf { fromPreview }
        val entry =
            ConversationLinkReturn(
                navigation = state.navigation,
                threadId = current.id,
                source = source,
                fromPreview = fromPreview,
                preview = preview,
                documentOrigin = documentOrigin,
            )
        val pushed =
            pushLinkReturn(
                current = state.linkReturns,
                currentDepth = state.linkDepth,
                entry = entry,
            )
        state.linkReturns = pushed.kept
        state.linkDepth = pushed.nextDepth
        if (fromPreview) chrome.chatDocumentReturn.clearPending()
        retireLinkPages(pushed.retired)
        state.linkPosition =
            ConversationLinkPosition(
                destination = link.anchor?.let { ConversationFindTarget(it.id, null, it.isRun) },
            )
        chrome.linkFocusKey = null
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        openChat(destination, fromLink = true)
    }

    fun openConversationWebLink(url: String, threadId: String?) {
        val opened = openWebLink(platform.context, url, platform.authenticatedWebOpener)
        if (!opened && threadId != null) {
            reportBrowserUnavailable(threadId)
        }
    }

    fun openConversationBrowser(threadId: String, title: String) {
        val url = conversationBrowserSessionUrl(threadId)
        if (!openWebLink(platform.context, url, platform.authenticatedWebOpener, title)) {
            reportBrowserUnavailable(threadId)
        }
    }

    fun showConversationNavigationError(threadId: String, message: String) {
        chrome.conversationNavigationErrors.add(ConversationNavigationError(threadId, message))
    }

    fun reportBrowserUnavailable(threadId: String) {
        showConversationNavigationError(threadId, platform.strings.browserUnavailable)
    }

    fun reportNotificationRunUnavailable(
        chatTarget: WorkspaceTarget.Chat?,
        position: ConversationLinkPosition,
        threadId: String,
    ) {
        if (state.navigation.target == chatTarget && state.linkPosition === position) {
            state.linkPosition = null
            showConversationNavigationError(threadId, platform.strings.missingMessage)
        }
    }

    fun returnFromUnavailableLink(source: ConversationLinkReturn, confirmed: Boolean = false) {
        if (state.linkReturns.lastOrNull() !== source) return
        resolveUnavailableTriggerLink(
                source = source,
                destination = state.linkPosition?.destination,
                currentTarget = state.navigation.target,
                confirmed = confirmed,
            )
            ?.let { chrome.unavailableTriggerLinks += it }
        val returnedToDocument = returnFromLink(chatUnavailable = source.fromPreview)
        if (source.fromPreview && returnedToDocument) {
            return
        }
        showConversationNavigationError(source.threadId, platform.strings.linkUnavailable)
    }

    fun returnFromLink(chatUnavailable: Boolean = false): Boolean {
        if (state.linkReturns.isEmpty()) return false
        val pop =
            popLinkReturn(
                current = state.linkReturns,
                currentDepth = state.linkDepth,
                currentNavigation = state.navigation,
            )
        state.linkReturns = pop.remaining
        state.linkDepth = pop.nextDepth
        closeFind()
        closeResources()
        clearConversationReturnFocus()
        state.linkPosition = pop.restorePosition
        chrome.linkFocusKey = pop.restoreFocusKey
        val returnedToDocument =
            if (pop.source.fromPreview) {
                val preview = pop.source.preview
                if (preview != null) models.chatArtifacts?.showArtifactVisit(preview)
                chrome.chatDocumentReturn.completeReturn(
                    origin = pop.source.documentOrigin,
                    chatUnavailable = chatUnavailable,
                    fallbackArtifactId = pop.fallbackArtifactId,
                )
            } else {
                false
            }
        state.navigation = pop.nextNavigation
        state.inputs.listState.value.threads.visibleChat(pop.source.threadId)?.let {
            models.authorizedHistory?.open(it)
        }
        return returnedToDocument
    }

    fun closeConversationPages() {
        clearConversationLinks()
        closeResources()
        closeFind()
    }

    fun clearConversationLinks() {
        state.recoveryNewChatOrigin = null
        chrome.conversationNavigationErrors.clear()
        chrome.chatDocumentReturn.clearPending()
        if (state.linkReturns.isNotEmpty()) {
            val retired = state.linkReturns
            state.linkReturns = emptyList()
            state.linkDepth = 0
            state.linkGeneration++
            retireLinkPages(retired)
        }
        state.linkPosition = null
        chrome.linkFocusKey = null
    }

    private fun retireLinkPages(links: List<ConversationLinkReturn>) {
        val keys =
            collectRetiredLinkPageKeys(
                retired = links,
                currentNavigation = state.navigation,
                remainingReturns = state.linkReturns,
            )
        for (id in keys.resourcesThreadIds) {
            chrome.resourcesPageState.removeState(resourcesPageKey(id))
        }
        for (key in keys.inlineArtifactKeys) {
            chrome.inlineArtifactPageState.removeState(key)
        }
    }

    fun openArtifactSourceFromHub(request: ArtifactChatSourceRequest) {
        val source = request.chat
        state.actions.leaveWorkflowChat()
        closeConversationPages()
        clearConversationReturnFocus()
        state.codeReading.close()
        chrome.hubChatReturn.clearPending()
        state.linkPosition =
            source.anchor?.let {
                ConversationLinkPosition(
                    destination = ConversationFindTarget(it.id, null, it.isRun),
                )
            }
        chrome.conversations.open(source.threadId)
        val nav = state.navigation
        state.navigation =
            nav.copy(
                artifacts =
                    (nav.artifacts ?: ArtifactsDestination()).copy(
                        sourceId = source.threadId,
                        documentOrigin = request.origin,
                    ),
            )
    }

    fun returnFromUnavailableDocumentLink(sourceId: String) {
        if (state.navigation.artifacts?.sourceId != sourceId) return
        returnFromArtifactSource(chatUnavailable = true)
    }

    fun returnFromArtifactSource(chatUnavailable: Boolean = false) {
        if (state.navigation.artifacts?.sourceId == null) return
        state.linkPosition = null
        closeResources()
        closeFind()
        clearConversationReturnFocus()
        state.codeReading.close()
        val nav = state.navigation
        chrome.hubChatReturn.completeReturn(
            origin = nav.artifacts?.documentOrigin,
            chatUnavailable = chatUnavailable,
            fallbackArtifactId = state.detailHubArtifactId,
        )
        state.navigation =
            nav.copy(
                artifacts =
                    nav.artifacts
                        ?.takeIf { it.searchResultId != null }
                        ?.copy(sourceId = null, documentOrigin = null),
            )
    }

    fun openChatArtifact(link: String, focusKey: String?, visit: ArtifactPreviewVisit? = null) {
        platform.cancelNotificationRouting()
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        chrome.chatDocumentReturn.clearPending()
        models.chatArtifacts?.showArtifactVisit(visit)
        state.navigation =
            state.navigation.copy(chatArtifactLink = link, chatArtifactFocusKey = focusKey)
    }

    fun clearChatArtifactFocus() {
        state.navigation =
            state.navigation.copy(chatArtifactLink = null, chatArtifactFocusKey = null)
    }

    fun openResources(threadId: String, automations: Boolean = false) {
        platform.cancelNotificationRouting()
        platform.focus.clearFocus()
        platform.keyboard?.hide()
        state.navigation =
            state.navigation.copy(chatResourcesId = threadId, chatAutomations = automations)
    }

    fun closeResources(
        returnToActions: Boolean = false,
        returnToCard: Boolean = false,
        preservePage: Boolean = false,
    ) {
        models.composer?.closeDraftPreview(restoreFocus = false)
        val nav = state.navigation
        if (nav.chatArtifactLink != null) {
            val pageKey = nav.inlineArtifactPageKey()
            val savedFocus = nav.chatArtifactFocusKey.takeIf { returnToCard }
            val inlineLinkFocus =
                savedFocus?.takeIf { it.startsWith("link/") }?.removePrefix("link/")
            if (inlineLinkFocus != null) chrome.linkFocusKey = inlineLinkFocus
            state.navigation =
                nav.copy(
                    chatArtifactLink = null,
                    chatArtifactFocusKey = if (inlineLinkFocus != null) null else savedFocus,
                )
            if (!preservePage) {
                clearResourcePreview()
                if (pageKey != null && !retainInlineArtifactPage(pageKey)) {
                    chrome.inlineArtifactPageState.removeState(pageKey)
                }
            }
        }
        val updatedNav = state.navigation
        if (!returnToCard && updatedNav.chatArtifactFocusKey != null) {
            state.navigation = updatedNav.copy(chatArtifactFocusKey = null)
        }
        val resourcesThread = state.navigation.chatResourcesId ?: return
        chrome.restoreConversationActionsThreadId = resourcesThread.takeIf { returnToActions }
        state.navigation = state.navigation.copy(chatResourcesId = null, chatAutomations = false)
        if (!preservePage) {
            clearResourcePreview()
            if (!retainResourcesPage(resourcesThread)) {
                chrome.resourcesPageState.removeState(resourcesPageKey(resourcesThread))
            }
        }
    }

    private fun clearResourcePreview() {
        chrome.chatDocumentReturn.clearPending()
        models.chatArtifacts?.showArtifactVisit(null)
        models.chatArtifacts?.select(null)
    }

    fun retainInlineArtifactPage(stateKey: String): Boolean =
        state.navigation.inlineArtifactPageKey() == stateKey ||
            state.linkReturns.any { it.navigation.inlineArtifactPageKey() == stateKey }

    fun retainResourcesPage(threadId: String): Boolean =
        state.navigation.chatResourcesId == threadId ||
            state.linkReturns.any { it.navigation.chatResourcesId == threadId }

    fun openFind(selected: ConfirmedChat) {
        platform.cancelNotificationRouting()
        val find = state.findVisit
        if (find != null) {
            platform.focus.clearFocus()
            find.returnToResults()
        } else {
            val history = models.authorizedHistory
            val transcript =
                history?.uiState?.value?.takeIf { it.thread?.id == selected.id }?.transcript
            val rows = history?.checkpoint(selected.id)?.rows.orEmpty()
            state.findHost.visit =
                ConversationFindVisit(
                    transcript,
                    rows,
                    models.chatArtifacts != null,
                    restoreActionsFocus = true,
                    imageNames = models.chatArtifacts?.inlineImages?.names(selected.id),
                    threadId = selected.id,
                    actionOrgId = state.inputs.actionOrgId,
                    actionUserId = state.inputs.actionUserId,
                    awaitingSnapshot = transcript == null,
                )
        }
    }

    fun closeFind(returnToActions: Boolean = false) {
        val find = state.findVisit ?: return
        if (find.inputFocused) {
            platform.focus.clearFocus()
            platform.keyboard?.hide()
        }
        if (returnToActions && find.restoreActionsFocus) {
            chrome.restoreConversationActionsThreadId = find.threadId.takeIf { it.isNotEmpty() }
        }
        state.findHost.visit = null
    }

    fun clearConversationReturnFocus() {
        chrome.restoreModelAccountsFailureId = null
        chrome.restoreConversationActionsThreadId = null
    }
}

internal fun conversationBrowserSessionUrl(
    threadId: String,
    webOrigin: String = BuildConfig.WEB_ORIGIN,
): HttpUrl =
    webOrigin.toHttpUrl().newBuilder().addPathSegment("browsers").addPathSegment(threadId).build()
