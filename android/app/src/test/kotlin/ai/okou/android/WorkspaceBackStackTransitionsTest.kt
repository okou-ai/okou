package ai.okou.android

import ai.okou.android.artifacts.ArtifactPreviewEntry
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.chat.ChatChanges
import ai.okou.android.chat.ChatDraftPreviewTarget
import ai.okou.android.chat.ChatDraftPreviewVisit
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ConversationCodeTarget
import ai.okou.android.chat.ConversationCodeVisit
import ai.okou.android.chat.ConversationFindVisit
import ai.okou.android.chat.ConversationLinkSource
import ai.okou.android.chat.MermaidChatImageSource
import ai.okou.android.chat.SearchRead
import ai.okou.android.chat.SearchRefresh
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.chat.chatChanges
import ai.okou.android.chat.searchCatalog
import ai.okou.android.connectors.ConnectorBrowseFilter
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.remotedevices.RemoteDeviceConnectionInfo
import ai.okou.android.remotedevices.RemoteDeviceDirectoryUiState
import ai.okou.android.remotedevices.RemoteDeviceHostLiveState
import ai.okou.android.remotedevices.RemoteDeviceHostPresence
import ai.okou.android.remotedevices.RemoteDeviceItem
import ai.okou.android.remotedevices.RemoteDeviceReadFailure
import ai.okou.android.state.ArtifactsDestination
import ai.okou.android.state.ComputersDirectoryState
import ai.okou.android.state.ConnectorDirectoryScope
import ai.okou.android.state.ConnectorDirectoryState
import ai.okou.android.state.ConversationLinkReturn
import ai.okou.android.state.RetainedExternalImagePreview
import ai.okou.android.state.SearchRoute
import ai.okou.android.state.SettingsDestination
import ai.okou.android.state.WorkflowConnectorVisit
import ai.okou.android.state.WorkflowsMode
import ai.okou.android.state.WorkflowsRoute
import ai.okou.android.state.WorkspaceNavigation
import ai.okou.android.state.WorkspaceTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class WorkspaceBackStackTransitionsTest {
    private val mainPage: (WorkspaceTarget) -> WorkspaceDetailPage.Main = { target ->
        WorkspaceDetailPage.Main(
            target,
            (target as? WorkspaceTarget.Chat)?.let { "thread:${it.id}" },
        )
    }

    @Test
    fun navigationTargetAndResolveWorkspaceTargetFallbacks() {
        val withSource =
            WorkspaceNavigation(
                WorkspaceTarget.List,
                artifacts = ArtifactsDestination(sourceId = "chat-source"),
            )
        assertEquals(WorkspaceTarget.Chat("chat-source"), navigationTarget(withSource))
        assertEquals(
            WorkspaceTarget.NewChat("proj-1"),
            navigationTarget(WorkspaceNavigation(WorkspaceTarget.NewChat("proj-1"))),
        )

        fun check(
            expected: WorkspaceTarget,
            requested: WorkspaceTarget,
            hasListOwner: Boolean,
            hasComposer: Boolean,
            hasForYou: Boolean,
        ) =
            assertEquals(
                expected,
                resolveWorkspaceTarget(requested, hasListOwner, hasComposer, hasForYou),
            )
        check(
            WorkspaceTarget.List,
            WorkspaceTarget.Chat("chat-1"),
            hasListOwner = false,
            hasComposer = true,
            hasForYou = true,
        )
        check(
            WorkspaceTarget.List,
            WorkspaceTarget.NewChat(null),
            hasListOwner = true,
            hasComposer = false,
            hasForYou = true,
        )
        check(
            WorkspaceTarget.List,
            WorkspaceTarget.ForYou,
            hasListOwner = true,
            hasComposer = true,
            hasForYou = false,
        )
        check(
            WorkspaceTarget.ForYou,
            WorkspaceTarget.ForYou,
            hasListOwner = false,
            hasComposer = false,
            hasForYou = true,
        )
    }

    @Test
    fun resolveDraftTargetActiveComposerKeyAndProvisionalChatDestination() {
        fun draft(
            expected: ComposerTarget?,
            dest: WorkspaceTarget,
            wide: Boolean,
            hasComposer: Boolean,
        ) = assertEquals(expected, resolveDraftTarget(dest, wide, hasComposer))
        draft(
            ComposerTarget(projectId = "proj-1"),
            WorkspaceTarget.NewChat("proj-1"),
            wide = false,
            hasComposer = true,
        )
        draft(ComposerTarget(), WorkspaceTarget.List, wide = true, hasComposer = true)
        draft(null, WorkspaceTarget.List, wide = true, hasComposer = false)
        draft(null, WorkspaceTarget.List, wide = false, hasComposer = true)
        draft(null, WorkspaceTarget.Chat("c1"), wide = true, hasComposer = true)

        assertEquals("thread:c1", resolveActiveComposerKey(WorkspaceTarget.Chat("c1"), null))
        assertEquals(
            ComposerTarget(projectId = "p1").key,
            resolveActiveComposerKey(
                WorkspaceTarget.NewChat("p1"),
                ComposerTarget(projectId = "p1"),
            ),
        )

        fun prov(expected: WorkspaceTarget, pending: String?, hasPending: Boolean, key: String?) =
            assertEquals(
                expected,
                resolveProvisionalChatDestination("t1", pending, hasPending, key),
            )
        prov(WorkspaceTarget.NewChat("p-pending"), "p-pending", true, "new:p2")
        prov(WorkspaceTarget.NewChat(null), null, false, "new:")
        prov(WorkspaceTarget.NewChat("p2"), null, false, "new:p2")
        prov(WorkspaceTarget.Chat("t1"), null, false, null)
    }

    @Test
    fun resolveShowListAndResolveShowWorkspaceBack() {
        val collapsed = codeVisit(false)
        val expanded = codeVisit(true)
        val chat = WorkspaceTarget.Chat("c1")
        assertTrue(
            resolveShowList(
                collapsed,
                phoneHubDetailVisible = false,
                wide = true,
                workspaceSearchOpen = false,
                target = chat,
            ),
        )
        assertFalse(
            resolveShowList(
                expanded,
                phoneHubDetailVisible = false,
                wide = true,
                workspaceSearchOpen = false,
                target = chat,
            ),
        )
        assertFalse(
            resolveShowList(
                collapsed,
                phoneHubDetailVisible = false,
                wide = false,
                workspaceSearchOpen = true,
                target = WorkspaceTarget.List,
            ),
        )
        assertFalse(
            resolveShowList(
                null,
                phoneHubDetailVisible = true,
                wide = false,
                workspaceSearchOpen = true,
                target = WorkspaceTarget.List,
            ),
        )
        assertTrue(
            resolveShowList(
                null,
                phoneHubDetailVisible = false,
                wide = false,
                workspaceSearchOpen = true,
                target = chat,
            ),
        )
        assertFalse(
            resolveShowList(
                null,
                phoneHubDetailVisible = false,
                wide = false,
                workspaceSearchOpen = false,
                target = chat,
            ),
        )

        assertTrue(showBack(recovery = true, target = WorkspaceTarget.NewChat(null)))
        assertFalse(showBack(recovery = true, forYou = "other"))
        assertTrue(showBack(forYou = "c1"))
        assertTrue(showBack(wide = false))
    }

    @Test
    fun resolveSelectedHubDetailActiveKindAndConnectorBrowseFilter() {
        assertEquals(
            HubDetailKind.Workflow,
            resolveSelectedHubDetail("wf-1", ConnectorTarget.Builtin("github"), "art-1"),
        )
        assertEquals(
            HubDetailKind.Connector,
            resolveSelectedHubDetail(null, ConnectorTarget.Builtin("github"), "art-1"),
        )
        assertEquals(HubDetailKind.Artifact, resolveSelectedHubDetail(null, null, "art-1"))
        assertEquals(
            HubDetailKind.Connector,
            resolveSelectedHubDetail(null, null, null, hubCreatingCustomConnector = true),
        )
        assertNull(resolveSelectedHubDetail(null, null, null))

        assertEquals(
            HubDetailKind.Workflow,
            resolveActiveHubDetailKind(
                selectedHubDetail = null,
                workspaceSearchOpen = true,
                wide = true,
                searchType = WorkspaceSearchType.Workflows,
            ),
        )
        assertEquals(
            HubDetailKind.Connector,
            resolveActiveHubDetailKind(
                selectedHubDetail = null,
                workspaceSearchOpen = true,
                wide = true,
                searchType = WorkspaceSearchType.Connectors,
            ),
        )
        assertNull(
            resolveActiveHubDetailKind(
                selectedHubDetail = null,
                workspaceSearchOpen = true,
                wide = false,
                searchType = WorkspaceSearchType.Artifacts,
            ),
        )

        assertNull(connectorFilter(open = false, type = WorkspaceSearchType.Connectors))
        assertEquals(
            ConnectorBrowseFilter.of("", "dev"),
            connectorFilter(
                type = WorkspaceSearchType.Connectors,
                scope = ConnectorDirectoryScope.Connected,
            ),
        )
        assertNull(
            connectorFilter(
                type = WorkspaceSearchType.Connectors,
                scope = ConnectorDirectoryScope.Custom,
            ),
        )
        assertEquals(ConnectorBrowseFilter.of("git", null), connectorFilter())
        assertNull(connectorFilter(keyword = ""))
    }

    @Test
    fun resolveOuterScreenPriorityAndDepth() {
        val wf = WorkflowsRoute(WorkflowsMode.Directory, "wf-1")
        val visit = WorkflowConnectorVisit("github", "rule-1")
        assertEquals(
            WorkspaceScreen.DirectConnector("github", 4),
            outerScreen(
                visit = visit,
                directWf = true,
                wf = wf,
                settings = SettingsDestination.Overview,
                wfDepth = 3,
                wsDepth = 4,
            ),
        )
        assertEquals(
            WorkspaceScreen.DirectConnector("github", 5),
            outerScreen(
                visit = visit,
                directWf = false,
                wf = wf,
                settings = null,
                wfDepth = 3,
                wsDepth = 4,
                search = true,
            ),
        )
        assertEquals(
            WorkspaceScreen.DirectWorkflow(wf, 3),
            outerScreen(
                directWf = true,
                wf = wf,
                settings = SettingsDestination.Account,
                wfDepth = 3,
            ),
        )
        assertEquals(
            WorkspaceScreen.Settings(SettingsDestination.Account, 2),
            outerScreen(settings = SettingsDestination.Account, wsDepth = 2),
        )
    }

    @Test
    fun buildOuterBackStackForDirectToolsSettingsAndWorkflowChat() {
        val wf = WorkflowsRoute(WorkflowsMode.Directory, "wf-1")
        val conn = WorkspaceScreen.DirectConnector("github", 2)
        val root = WorkspaceScreen.Workspace(0)
        val detail = WorkspaceScreen.Settings(SettingsDestination.OpenSourceLicenseDetail, 0)
        val licenses = WorkspaceScreen.Settings(SettingsDestination.OpenSourceLicenses, 0)
        val overview = WorkspaceScreen.Settings(SettingsDestination.Overview, 0)
        val usage = WorkspaceScreen.Settings(SettingsDestination.CreditUsage, 0)
        val balance = WorkspaceScreen.Settings(SettingsDestination.CreditBalance, 0)
        val members = WorkspaceScreen.Settings(SettingsDestination.MemberCreditBalances, 0)
        val wfChat = WorkspaceScreen.Workspace(2)

        assertEquals(
            listOf(root, WorkspaceScreen.DirectWorkflow(wf, 1), conn),
            outerBackStack(conn, wf),
        )
        assertEquals(listOf(root, conn), outerBackStack(conn, wf, search = true))
        assertEquals(listOf(root, overview, licenses, detail), outerBackStack(detail))
        assertEquals(listOf(root, licenses, detail), outerBackStack(detail, direct = true))
        assertEquals(listOf(root, overview, usage), outerBackStack(usage))
        assertEquals(listOf(root, overview, balance, members), outerBackStack(members))
        assertEquals(listOf(root, balance, members), outerBackStack(members, direct = true))
        assertEquals(
            listOf(WorkspaceScreen.DirectWorkflow(wf, 1), wfChat),
            outerBackStack(
                wfChat,
                WorkflowsRoute(WorkflowsMode.Chat, "wf-1"),
                wsDepth = 2,
                fromWf = true,
            ),
        )
    }

    @Test
    fun resolveContextualBackPagesAndBuildDetailBackStack() {
        val origin = WorkspaceNavigation(WorkspaceTarget.Chat("chat-origin"))
        assertEquals(
            emptyList<WorkspaceDetailPage>(),
            contextualBack(
                linked = true,
                recovery = origin,
                target = WorkspaceTarget.NewChat(null),
                forYou = true,
                artifact = "chat-a",
            ),
        )
        assertEquals(
            listOf(mainPage(WorkspaceTarget.Chat("chat-origin"))),
            contextualBack(
                linked = false,
                recovery = origin,
                target = WorkspaceTarget.NewChat(null),
                forYou = true,
                artifact = "chat-a",
            ),
        )
        assertEquals(
            listOf(
                mainPage(WorkspaceTarget.ForYou),
                mainPage(WorkspaceTarget.Chat("chat-origin")),
            ),
            contextualBack(
                linked = false,
                recovery = origin.copy(forYouReturnThread = "chat-origin"),
                target = WorkspaceTarget.NewChat(null),
                forYou = true,
                artifact = "chat-a",
            ),
        )
        assertEquals(
            listOf(WorkspaceDetailPage.Hub(HubDetailKind.Artifact)),
            contextualBack(target = WorkspaceTarget.Chat("chat-a"), artifact = "chat-a"),
        )

        val ancestor = WorkspaceDetailRoute(mainPage(WorkspaceTarget.ForYou), 0, 0)
        val mainRoute = WorkspaceDetailRoute(mainPage(WorkspaceTarget.Chat("chat-a")), 0, 0)
        val resPage = WorkspaceDetailPage.Resources("chat-a")
        val resRoute = WorkspaceDetailRoute(resPage, 0, 0)
        assertEquals(
            listOf(ancestor, mainRoute, resRoute),
            buildDetailBackStack(resPage, resRoute, mainRoute, listOf(ancestor)),
        )
        val hubPage = WorkspaceDetailPage.Hub(HubDetailKind.Connector)
        val hubRoute = WorkspaceDetailRoute(hubPage, 0, 0)
        assertEquals(
            listOf(hubRoute),
            buildDetailBackStack(hubPage, hubRoute, mainRoute, listOf(ancestor)),
        )
    }

    @Test
    fun resolveLinkReturnPageHandlesUnavailableResourcesAndNormalChat() {
        val plain = linkReturn()
        assertNull(linkReturnPage(plain, visible = { false }))
        assertNull(linkReturnPage(plain, unavailable = setOf("chat-a")))
        assertEquals(mainPage(WorkspaceTarget.Chat("chat-a")), linkReturnPage(plain))

        val visit =
            ArtifactPreviewVisit("chat-a", listOf(ArtifactPreviewEntry("artifact://1", "a")), 0)
        val resEntry =
            plain.copy(
                navigation = WorkspaceNavigation(chatResourcesId = "chat-a"),
                fromPreview = true,
                preview = visit,
            )
        assertEquals(
            WorkspaceDetailPage.Resources("chat-a", retainedPreviewVisit = visit),
            linkReturnPage(resEntry),
        )
        assertNull(linkReturnPage(resEntry, hasArtifacts = false))
    }

    @Test
    fun resolveLinkReturnPageHandlesInlineArtifactExternalImageAndMermaid() {
        val external = linkReturn(artifact = RetainedExternalImagePreview)
        assertNull(linkReturnPage(external))
        val resolvedExt =
            linkReturnPage(external, externalId = { "https://img.example/1.png" })
                as WorkspaceDetailPage.InlineArtifact
        assertEquals("https://img.example/1.png", resolvedExt.link)

        val mermaid = linkReturn(artifact = MermaidChatImageSource)
        assertNull(
            linkReturnPage(mermaid, activeLink = { MermaidChatImageSource }),
        )
        val visit =
            ArtifactPreviewVisit(
                "chat-a",
                listOf(ArtifactPreviewEntry(MermaidChatImageSource, "diagram")),
                0,
            )
        val resolvedMermaid =
            linkReturnPage(mermaid.copy(preview = visit), activeLink = { MermaidChatImageSource })
                as WorkspaceDetailPage.InlineArtifact
        assertEquals(visit, resolvedMermaid.visit)
    }

    @Test
    fun resolveUnderlayMainBackStateComputesBackAndPreviewLabel() {
        val recovery =
            WorkspaceNavigation(
                WorkspaceTarget.Chat("chat-a"),
                artifacts = ArtifactsDestination(sourceId = "chat-a"),
            )
        val expected = UnderlayMainBackState(showsBack = true, usePreviewBackLabel = true)
        assertEquals(
            expected,
            resolveUnderlayMainBackState(
                WorkspaceTarget.Chat("chat-a"),
                WorkspaceTarget.NewChat(null),
                wide = true,
                recovery,
                emptyList(),
                chatFromWorkflows = false,
            ),
        )
        val hops =
            listOf(linkReturn("chat-a", "k1", fromPreview = true), linkReturn("chat-b", "k2"))
        assertEquals(
            expected,
            resolveUnderlayMainBackState(
                WorkspaceTarget.Chat("chat-b"),
                WorkspaceTarget.Chat("chat-c"),
                wide = true,
                null,
                hops,
                chatFromWorkflows = false,
            ),
        )
    }

    @Test
    fun resolveWorkspaceDetailPageRespectsSubpagePrecedenceAndMissingConversation() {
        val main = mainPage(WorkspaceTarget.Chat("chat-1"))
        val code = codeVisit(false)
        val draft =
            ChatDraftPreviewVisit(
                draftKey = "draft-1",
                target = ChatDraftPreviewTarget.Images(listOf("img-1"), 0),
                restoreKeyboard = false,
            )
        val find =
            ConversationFindVisit(
                null,
                emptyList(),
                artifactCards = false,
                restoreActionsFocus = false,
                threadId = "chat-1",
            )
        fun resolve(
            hub: HubDetailKind? = null,
            paneCode: ConversationCodeVisit? = null,
            inline: Boolean = true,
            missing: Boolean = false,
            resId: String? = "chat-1",
        ) =
            resolveWorkspaceDetailPage(
                hub,
                paneCode,
                if (inline) "key" else null,
                if (inline) "artifact://1" else null,
                if (inline) "chat-1" else null,
                null,
                if (inline) draft else null,
                missing,
                resId,
                find,
                main,
            )

        assertEquals(
            WorkspaceDetailPage.Hub(HubDetailKind.Workflow),
            resolve(HubDetailKind.Workflow, code),
        )
        assertEquals(WorkspaceDetailPage.FullCode(code), resolve(paneCode = code))
        assertEquals(WorkspaceDetailPage.Resources("chat-1"), resolve(missing = true))
        assertEquals(WorkspaceDetailPage.Find(find), resolve(inline = false, resId = null))
    }

    @Test
    fun predictiveAndFallbackBackPredicatesAndStepResolution() {
        assertTrue(phoneReturnsToStart(WorkspaceTarget.Chat("c1")))
        assertFalse(phoneReturnsToStart(WorkspaceTarget.NewChat(null), recovery = true))

        assertTrue(
            searchPredictiveBack(
                wide = true,
                find = true,
                guards = WorkspaceWorkflowGuards(editing = true, writing = false, dirty = false),
            ),
        )
        assertFalse(searchPredictiveBack(wide = false, find = true))
        // Search's own exit follows the gesture only from its first page.
        assertFalse(
            searchPredictiveBack(
                wide = true,
                find = true,
                guards = WorkspaceWorkflowGuards(editing = true, writing = false, dirty = false),
                all = false,
            ),
        )
        assertFalse(
            searchPredictiveBack(
                wide = true,
                find = false,
                guards = WorkspaceWorkflowGuards(editing = true, writing = false, dirty = true),
            ),
        )

        assertTrue(fallbackBack())
        assertFalse(fallbackBack(outer = true, code = true))
        assertFalse(fallbackBack(search = true, connectorEditorOwnsBack = true))

        fun checkStep(
            expected: WorkspaceFallbackBackStep,
            code: Boolean,
            search: Boolean,
            hub: HubDetailKind?,
            owns: Boolean,
            all: Boolean = true,
        ) = assertEquals(expected, resolveFallbackBackStep(code, search, hub, owns, all))
        checkStep(
            WorkspaceFallbackBackStep.CloseCodeReader,
            code = true,
            search = true,
            hub = HubDetailKind.Artifact,
            owns = true,
        )
        checkStep(
            WorkspaceFallbackBackStep.CloseHubArtifactDetail,
            code = false,
            search = true,
            hub = HubDetailKind.Artifact,
            owns = true,
        )
        checkStep(
            WorkspaceFallbackBackStep.CloseHubConnectorDetail,
            code = false,
            search = true,
            hub = HubDetailKind.Connector,
            owns = true,
        )
        checkStep(
            WorkspaceFallbackBackStep.CloseSearch,
            code = false,
            search = true,
            hub = null,
            owns = true,
        )
        checkStep(
            WorkspaceFallbackBackStep.ShowAllSearch,
            code = false,
            search = true,
            hub = null,
            owns = true,
            all = false,
        )
        checkStep(
            WorkspaceFallbackBackStep.CloseHubConnectorDetail,
            code = false,
            search = true,
            hub = HubDetailKind.Connector,
            owns = true,
            all = false,
        )
        checkStep(
            WorkspaceFallbackBackStep.Back,
            code = false,
            search = false,
            hub = null,
            owns = false,
        )
    }

    @Test
    fun selectedAndActiveHubDetailResolveComputers() {
        assertEquals(
            HubDetailKind.Computer,
            resolveSelectedHubDetail(
                hubSelectedWorkflowId = null,
                hubSelectedConnectorTarget = null,
                hubSelectedArtifactId = null,
                hubSelectedComputerId = "dev-1",
            ),
        )
        assertEquals(
            HubDetailKind.Computer,
            resolveActiveHubDetailKind(
                selectedHubDetail = null,
                workspaceSearchOpen = true,
                wide = true,
                searchType = WorkspaceSearchType.Computers,
            ),
        )
        assertNull(
            resolveActiveHubDetailKind(
                selectedHubDetail = null,
                workspaceSearchOpen = true,
                wide = false,
                searchType = WorkspaceSearchType.Computers,
            ),
        )
    }

    @Test
    fun fallbackBackStepClosesComputerDetailBeforeSearch() {
        assertEquals(
            WorkspaceFallbackBackStep.CloseHubComputerDetail,
            resolveFallbackBackStep(
                codeVisible = false,
                searchActive = true,
                selectedHubDetail = HubDetailKind.Computer,
                searchOwnsFallbackBack = true,
                searchShowsAll = false,
            ),
        )
    }

    @Test
    fun computeWorkspaceHubVisibilityTracksComputersCatalogSearchAndSelection() {
        val computersDir = ComputersDirectoryState(deviceId = "dev-1")

        val catalog = hubVisibility(computersDirectory = computersDir, wide = false)
        assertTrue(catalog.searchComputersAvailable)
        assertEquals("dev-1", catalog.hubSelectedComputerId)
        assertEquals(HubDetailKind.Computer, catalog.selectedHubDetail)
        assertTrue(catalog.phoneHubDetailVisible)
        assertTrue(catalog.computersCatalogOpen)
        assertFalse(catalog.computersDirectoryVisible)
        assertFalse(catalog.computersAllSearchOpen)
        assertTrue(catalog.computersHubOpen)

        val phoneList = hubVisibility(wide = false)
        assertTrue(phoneList.computersCatalogOpen)
        assertTrue(phoneList.computersDirectoryVisible)

        val wideDetail = hubVisibility(computersDirectory = computersDir, wide = true)
        assertTrue(wideDetail.computersCatalogOpen)
        assertTrue(wideDetail.computersDirectoryVisible)

        val allSearch =
            hubVisibility(
                searchType = WorkspaceSearchType.All,
                keyword = "studio",
                wide = true,
            )
        assertFalse(allSearch.computersCatalogOpen)
        assertFalse(allSearch.computersDirectoryVisible)
        assertTrue(allSearch.computersAllSearchOpen)
        assertTrue(allSearch.computersHubOpen)
    }

    @Test
    fun computerSearchCatalogOrdersOwnedBeforeSharedAndMapsPresence() {
        val owned =
            RemoteDeviceItem(
                id = "dev-mine",
                displayName = "Studio Mac",
                accessAllowed = true,
                connections = listOf(RemoteDeviceConnectionInfo("host-1", "Studio Host", null)),
                sharedWithMe = false,
            )
        val shared =
            RemoteDeviceItem(
                id = "dev-shared",
                displayName = "Studio Shared",
                accessAllowed = true,
                connections = listOf(RemoteDeviceConnectionInfo("host-2", "Shared Host", null)),
                sharedWithMe = true,
            )
        val state =
            RemoteDeviceDirectoryUiState(
                devices = listOf(shared, owned),
                presenceByHostId =
                    mapOf(
                        "host-1" to RemoteDeviceHostPresence(RemoteDeviceHostLiveState.Online),
                        "host-2" to RemoteDeviceHostPresence(RemoteDeviceHostLiveState.Online),
                    ),
            )

        val ready = state.searchCatalog("studio") as SearchRead.Ready
        assertEquals(listOf("dev-mine", "dev-shared"), ready.rows.map { it.id })
        assertEquals(RemoteDeviceHostLiveState.Online, ready.rows[0].presence?.state)
        assertNull(ready.rows[1].presence)
        assertEquals(SearchRefresh.Idle, ready.refresh)
    }

    @Test
    fun computerSearchCatalogReportsLoadingFailedAndAccessLost() {
        assertEquals(
            SearchRead.Loading,
            RemoteDeviceDirectoryUiState(directoryRefreshing = true).searchCatalog("mac"),
        )
        assertEquals(
            SearchRead.Failed,
            RemoteDeviceDirectoryUiState(directoryFailure = RemoteDeviceReadFailure.Transient)
                .searchCatalog("mac"),
        )
        assertEquals(
            SearchRead.AccessLost,
            RemoteDeviceDirectoryUiState(directoryFailure = RemoteDeviceReadFailure.Unavailable)
                .searchCatalog("mac"),
        )
    }

    @Test
    fun realtimeTopicsForComputersAndRunQueueMapToChatChanges() {
        assertEquals(ChatChanges(remoteDevices = true), chatChanges("computerUseHostsChanged"))
        assertEquals(
            ChatChanges(remoteDevices = true, organization = true),
            chatChanges("computerAccessLimitChanged"),
        )
        val queue = chatChanges("runQueueChanged")
        assertEquals(ChatChanges(runQueue = true), queue)
        assertTrue((ChatChanges() + queue!!).runQueue)
    }

    private fun hubVisibility(
        computersDirectory: ComputersDirectoryState = ComputersDirectoryState(),
        searchType: WorkspaceSearchType = WorkspaceSearchType.Computers,
        keyword: String = "",
        wide: Boolean,
    ) =
        computeWorkspaceHubVisibility(
            navigation = WorkspaceNavigation(search = SearchRoute.Open),
            workflowRoute = WorkflowsRoute(),
            artifactSelectedId = null,
            connectorDirectory = ConnectorDirectoryState(),
            computersDirectory = computersDirectory,
            activeHubSearchType = searchType,
            activeHubSearchKeyword = keyword,
            showingDirectConnector = false,
            directConnectorSlug = null,
            wide = wide,
            hasWorkflows = true,
            hasArtifacts = true,
            hasConnectors = true,
            hasComputers = true,
            hasListOwner = true,
        )

    private fun showBack(
        recovery: Boolean = false,
        target: WorkspaceTarget = WorkspaceTarget.Chat("c1"),
        forYou: String? = null,
        wide: Boolean = true,
    ) =
        resolveShowWorkspaceBack(
            hasLinkedFrom = false,
            hasRecoveryNewChatOrigin = recovery,
            artifactSource = null,
            chatFromWorkflows = false,
            target = target,
            forYouReturnThread = forYou,
            wide = wide,
            workspaceSearchOpen = false,
        )

    private fun connectorFilter(
        open: Boolean = true,
        type: WorkspaceSearchType = WorkspaceSearchType.All,
        keyword: String = "git",
        scope: ConnectorDirectoryScope = ConnectorDirectoryScope.All,
    ) = resolveConnectorBrowseFilter(open, type, keyword, scope, "dev")

    private fun outerScreen(
        visit: WorkflowConnectorVisit? = null,
        directWf: Boolean = false,
        wf: WorkflowsRoute = WorkflowsRoute(),
        settings: SettingsDestination?,
        wfDepth: Int = 1,
        wsDepth: Int = 0,
        search: Boolean = false,
    ) = resolveOuterScreen(visit, directWf, wf, settings, wfDepth, wsDepth, search)

    private fun outerBackStack(
        screen: WorkspaceScreen,
        wf: WorkflowsRoute = WorkflowsRoute(),
        search: Boolean = false,
        wsDepth: Int = 0,
        direct: Boolean = false,
        fromWf: Boolean = false,
    ) =
        buildOuterBackStack(
            screen = screen,
            workflowRoute = wf,
            workflowOriginSearchOpen = false,
            searchOpen = search,
            workflowDepth = 1,
            workspaceDepth = wsDepth,
            settingsReturnDirectly = direct,
            chatFromWorkflows = fromWf,
            wide = false,
        )

    private fun contextualBack(
        linked: Boolean = false,
        recovery: WorkspaceNavigation? = null,
        target: WorkspaceTarget,
        forYou: Boolean = false,
        artifact: String?,
    ) = resolveContextualBackPages(linked, recovery, target, forYou, artifact, mainPage)

    private fun linkReturn(
        threadId: String = "chat-a",
        sourceKey: String = "k1",
        artifact: String? = null,
        fromPreview: Boolean = false,
    ) =
        ConversationLinkReturn(
            WorkspaceNavigation(WorkspaceTarget.Chat(threadId), chatArtifactLink = artifact),
            threadId,
            ConversationLinkSource(sourceKey, null),
            fromPreview,
        )

    private fun linkReturnPage(
        entry: ConversationLinkReturn,
        visible: (String) -> Boolean = { true },
        unavailable: Set<String> = emptySet(),
        hasArtifacts: Boolean = true,
        externalId: () -> String? = { null },
        activeLink: () -> String? = { null },
    ) =
        resolveLinkReturnPage(
            entry,
            visible,
            unavailable,
            hasArtifacts,
            true,
            externalId,
            activeLink,
            mainPage,
        )

    private fun phoneReturnsToStart(target: WorkspaceTarget, recovery: Boolean = false) =
        isPhoneDetailReturnsToStart(
            phonePage = true,
            target = target,
            searchActive = false,
            hasActiveShare = false,
            hasCodeVisit = false,
            hasFindVisit = false,
            hasResources = false,
            hasInlineArtifact = false,
            hasDraftPreview = false,
            hasLinkReturns = false,
            hasArtifactSource = false,
            returnsToForYou = false,
            hasRecoveryNewChatOrigin = recovery,
            chatFromWorkflows = false,
        )

    private fun searchPredictiveBack(
        wide: Boolean,
        find: Boolean,
        guards: WorkspaceWorkflowGuards? = null,
        all: Boolean = true,
    ) =
        isSearchPredictiveBackEnabled(
            searchOwnsFallbackBack = true,
            searchShowsAll = all,
            selectedHubDetail = null,
            showList = true,
            hasActiveShare = false,
            hasCodeVisit = false,
            wide = wide,
            hasFindVisit = find,
            hasResources = false,
            hasInlineArtifact = false,
            hasDraftPreview = false,
            workflowGuards = guards,
        )

    private fun fallbackBack(
        outer: Boolean = false,
        code: Boolean = false,
        search: Boolean = false,
        connectorEditorOwnsBack: Boolean = false,
    ) =
        isFallbackBackEnabled(
            directTool = false,
            hasActiveShare = false,
            hasOuterBackAction = outer,
            hasPanePredictiveBack = false,
            hasDetailBackAction = false,
            searchPredictiveBackEnabled = false,
            connectorPermissionsOpen = false,
            hubWorkflowHandlesBack = false,
            codeVisible = code,
            hasSettings = false,
            showWorkspaceBack = true,
            searchActive = search,
            hasFindVisit = false,
            connectorEditorOwnsBack = connectorEditorOwnsBack,
        )

    private fun codeVisit(expanded: Boolean) =
        ConversationCodeVisit("chat-1", ConversationCodeTarget("m1", 0, "0"), null, 0, expanded)
}
