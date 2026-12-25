package ai.okou.android

import ai.okou.android.WorkspaceFallbackBackStep as FallbackStep
import ai.okou.android.artifacts.ArtifactPreviewEntry
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.chat.*
import ai.okou.android.connectors.ConnectorBrowseFilter
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.remotedevices.*
import ai.okou.android.state.*
import ai.okou.android.state.SettingsDestination as Dest
import ai.okou.android.state.WorkflowsRoute as Route
import ai.okou.android.state.WorkspaceNavigation as Navigation
import ai.okou.android.state.WorkspaceTarget as Target
import org.junit.Assert.*
import org.junit.Test

internal class WorkspaceBackStackTransitionsTest {
    private val mainPage: (Target) -> WorkspaceDetailPage.Main = { target ->
        WorkspaceDetailPage.Main(target, (target as? Target.Chat)?.let { "thread:${it.id}" })
    }

    @Test
    fun navigationTargetAndResolveWorkspaceTargetFallbacks() {
        val withSource =
            Navigation(Target.List, artifacts = ArtifactsDestination(sourceId = "chat-source"))
        assertEquals(Target.Chat("chat-source"), navigationTarget(withSource))
        val newChat = Target.NewChat("proj-1")
        assertEquals(newChat, navigationTarget(Navigation(newChat)))
        fun check(
            expected: Target,
            requested: Target,
            hasListOwner: Boolean = true,
            hasComposer: Boolean = true,
            hasForYou: Boolean = true,
        ) =
            assertEquals(
                expected,
                resolveWorkspaceTarget(requested, hasListOwner, hasComposer, hasForYou),
            )
        check(Target.List, Target.Chat("chat-1"), hasListOwner = false)
        check(Target.List, Target.NewChat(null), hasComposer = false)
        check(Target.List, Target.ForYou, hasForYou = false)
        check(Target.ForYou, Target.ForYou, hasListOwner = false, hasComposer = false)
    }

    @Test
    fun resolveDraftTargetActiveComposerKeyAndProvisionalChatDestination() {
        fun draft(
            expected: ComposerTarget?,
            dest: Target,
            wide: Boolean = true,
            hasComposer: Boolean = true,
        ) = assertEquals(expected, resolveDraftTarget(dest, wide, hasComposer))
        draft(ComposerTarget(projectId = "proj-1"), Target.NewChat("proj-1"), wide = false)
        draft(ComposerTarget(), Target.List)
        draft(null, Target.List, hasComposer = false)
        draft(null, Target.List, wide = false)
        draft(null, Target.Chat("c1"))
        assertEquals("thread:c1", resolveActiveComposerKey(Target.Chat("c1"), null))
        assertEquals(
            ComposerTarget(projectId = "p1").key,
            resolveActiveComposerKey(Target.NewChat("p1"), ComposerTarget(projectId = "p1")),
        )
        fun prov(expected: Target, pending: String?, hasPending: Boolean, key: String?) =
            assertEquals(
                expected,
                resolveProvisionalChatDestination("t1", pending, hasPending, key),
            )
        prov(Target.NewChat("p-pending"), "p-pending", true, "new:p2")
        prov(Target.NewChat(null), null, false, "new:")
        prov(Target.NewChat("p2"), null, false, "new:p2")
        prov(Target.Chat("t1"), null, false, null)
    }

    @Test
    fun resolveShowListAndResolveShowWorkspaceBack() {
        val collapsed = codeVisit(false)
        val expanded = codeVisit(true)
        val chat = Target.Chat("c1")
        fun showList(
            code: ConversationCodeVisit? = null,
            phoneHub: Boolean = false,
            wide: Boolean = false,
            search: Boolean = false,
            target: Target = chat,
        ) = resolveShowList(code, phoneHub, wide, search, target)
        assertTrue(showList(collapsed, wide = true))
        assertFalse(showList(expanded, wide = true))
        assertFalse(showList(collapsed, search = true, target = Target.List))
        assertFalse(showList(phoneHub = true, search = true, target = Target.List))
        assertTrue(showList(search = true))
        assertFalse(showList())
        assertTrue(showBack(recovery = true, target = Target.NewChat(null)))
        assertFalse(showBack(recovery = true, forYou = "other"))
        assertTrue(showBack(forYou = "c1"))
        assertTrue(showBack(wide = false))
    }

    @Test
    fun resolveSelectedHubDetailActiveKindAndConnectorBrowseFilter() {
        val github = ConnectorTarget.Builtin("github")
        fun selected(
            workflow: String? = null,
            connector: ConnectorTarget? = null,
            artifact: String? = null,
            creating: Boolean = false,
            computer: String? = null,
        ) = resolveSelectedHubDetail(workflow, connector, artifact, creating, computer)
        assertEquals(HubDetailKind.Workflow, selected("wf-1", github, "art-1"))
        assertEquals(HubDetailKind.Connector, selected(connector = github, artifact = "art-1"))
        assertEquals(HubDetailKind.Artifact, selected(artifact = "art-1"))
        assertEquals(HubDetailKind.Connector, selected(creating = true))
        assertEquals(HubDetailKind.Computer, selected(computer = "dev-1"))
        assertNull(selected())
        fun activeHub(type: WorkspaceSearchType, wide: Boolean = true) =
            resolveActiveHubDetailKind(null, workspaceSearchOpen = true, wide, type)
        assertEquals(HubDetailKind.Workflow, activeHub(WorkspaceSearchType.Workflows))
        assertEquals(HubDetailKind.Connector, activeHub(WorkspaceSearchType.Connectors))
        assertNull(activeHub(WorkspaceSearchType.Artifacts, wide = false))
        assertEquals(HubDetailKind.Computer, activeHub(WorkspaceSearchType.Computers))
        assertNull(activeHub(WorkspaceSearchType.Computers, wide = false))

        fun directoryFilter(scope: ConnectorDirectoryScope, open: Boolean = true) =
            connectorFilter(open, WorkspaceSearchType.Connectors, scope = scope)
        assertNull(directoryFilter(ConnectorDirectoryScope.All, open = false))
        assertEquals(
            ConnectorBrowseFilter.of("", "dev"),
            directoryFilter(ConnectorDirectoryScope.Connected),
        )
        assertNull(directoryFilter(ConnectorDirectoryScope.Custom))
        assertEquals(ConnectorBrowseFilter.of("git", null), connectorFilter())
        assertNull(connectorFilter(keyword = ""))
    }

    @Test
    fun resolveOuterScreenPriorityAndDepth() {
        val wf = Route(WorkflowsMode.Directory, "wf-1")
        val visit = WorkflowConnectorVisit("github", "rule-1")
        assertEquals(
            WorkspaceScreen.DirectConnector("github", 4),
            outerScreen(
                visit = visit,
                directWf = true,
                wf = wf,
                settings = Dest.Overview,
                wfDepth = 3,
                wsDepth = 4,
            ),
        )
        assertEquals(
            WorkspaceScreen.DirectConnector("github", 5),
            outerScreen(visit = visit, wf = wf, wfDepth = 3, wsDepth = 4, search = true),
        )
        assertEquals(
            WorkspaceScreen.DirectWorkflow(wf, 3),
            outerScreen(directWf = true, wf = wf, settings = Dest.Account, wfDepth = 3),
        )
        val expectedSettings = WorkspaceScreen.Settings(Dest.Account, 2)
        assertEquals(expectedSettings, outerScreen(settings = Dest.Account, wsDepth = 2))
    }

    @Test
    fun buildOuterBackStackForDirectToolsSettingsAndWorkflowChat() {
        val wf = Route(WorkflowsMode.Directory, "wf-1")
        val conn = WorkspaceScreen.DirectConnector("github", 2)
        val root = WorkspaceScreen.Workspace(0)
        val detail = WorkspaceScreen.Settings(Dest.OpenSourceLicenseDetail, 0)
        val licenses = WorkspaceScreen.Settings(Dest.OpenSourceLicenses, 0)
        val overview = WorkspaceScreen.Settings(Dest.Overview, 0)
        val usage = WorkspaceScreen.Settings(Dest.CreditUsage, 0)
        val balance = WorkspaceScreen.Settings(Dest.CreditBalance, 0)
        val members = WorkspaceScreen.Settings(Dest.MemberCreditBalances, 0)
        val wfChat = WorkspaceScreen.Workspace(2)
        val expectedList = listOf(root, WorkspaceScreen.DirectWorkflow(wf, 1), conn)
        assertEquals(expectedList, outerBackStack(conn, wf))
        assertEquals(listOf(root, conn), outerBackStack(conn, wf, search = true))
        assertEquals(listOf(root, overview, licenses, detail), outerBackStack(detail))
        assertEquals(listOf(root, licenses, detail), outerBackStack(detail, direct = true))
        assertEquals(listOf(root, overview, usage), outerBackStack(usage))
        assertEquals(listOf(root, overview, balance, members), outerBackStack(members))
        assertEquals(listOf(root, balance, members), outerBackStack(members, direct = true))
        assertEquals(
            listOf(WorkspaceScreen.DirectWorkflow(wf, 1), wfChat),
            outerBackStack(wfChat, Route(WorkflowsMode.Chat, "wf-1"), wsDepth = 2, fromWf = true),
        )
    }

    @Test
    fun resolveContextualBackPagesAndBuildDetailBackStack() {
        val origin = Navigation(Target.Chat("chat-origin"))
        assertEquals(
            emptyList<WorkspaceDetailPage>(),
            contextualBack(linked = true, recovery = origin, forYou = true),
        )
        val expectedList = listOf(mainPage(Target.Chat("chat-origin")))
        assertEquals(expectedList, contextualBack(recovery = origin, forYou = true))
        assertEquals(
            listOf(mainPage(Target.ForYou), mainPage(Target.Chat("chat-origin"))),
            contextualBack(
                recovery = origin.copy(forYouReturnThread = "chat-origin"),
                forYou = true,
            ),
        )
        assertEquals(
            listOf(WorkspaceDetailPage.Hub(HubDetailKind.Artifact)),
            contextualBack(target = Target.Chat("chat-a")),
        )
        val ancestor = WorkspaceDetailRoute(mainPage(Target.ForYou), 0, 0)
        val mainRoute = WorkspaceDetailRoute(mainPage(Target.Chat("chat-a")), 0, 0)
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
        assertEquals(mainPage(Target.Chat("chat-a")), linkReturnPage(plain))
        val visit =
            ArtifactPreviewVisit("chat-a", listOf(ArtifactPreviewEntry("artifact://1", "a")), 0)
        val resEntry =
            plain.copy(
                navigation = Navigation(chatResourcesId = "chat-a"),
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
        assertNull(linkReturnPage(mermaid, activeLink = { MermaidChatImageSource }))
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
            Navigation(Target.Chat("chat-a"), artifacts = ArtifactsDestination(sourceId = "chat-a"))
        val expected = UnderlayMainBackState(showsBack = true, usePreviewBackLabel = true)
        fun underlay(
            target: Target,
            current: Target,
            origin: Navigation? = null,
            hops: List<ConversationLinkReturn> = emptyList(),
        ) =
            resolveUnderlayMainBackState(
                target,
                current,
                wide = true,
                origin,
                hops,
                chatFromWorkflows = false,
            )
        assertEquals(expected, underlay(Target.Chat("chat-a"), Target.NewChat(null), recovery))
        val hops =
            listOf(linkReturn("chat-a", "k1", fromPreview = true), linkReturn("chat-b", "k2"))
        assertEquals(expected, underlay(Target.Chat("chat-b"), Target.Chat("chat-c"), hops = hops))
    }

    @Test
    fun resolveWorkspaceDetailPageRespectsSubpagePrecedenceAndMissingConversation() {
        val main = mainPage(Target.Chat("chat-1"))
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
        val expectedHub = WorkspaceDetailPage.Hub(HubDetailKind.Workflow)
        assertEquals(expectedHub, resolve(HubDetailKind.Workflow, code))
        assertEquals(WorkspaceDetailPage.FullCode(code), resolve(paneCode = code))
        assertEquals(WorkspaceDetailPage.Resources("chat-1"), resolve(missing = true))
        assertEquals(WorkspaceDetailPage.Find(find), resolve(inline = false, resId = null))
    }

    @Test
    fun predictiveAndFallbackBackPredicatesAndStepResolution() {
        assertTrue(phoneReturnsToStart(Target.Chat("c1")))
        assertFalse(phoneReturnsToStart(Target.NewChat(null), recovery = true))

        val editing = WorkspaceWorkflowGuards(editing = true, writing = false, dirty = false)
        assertTrue(searchPredictiveBack(wide = true, find = true, guards = editing))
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
            searchPredictiveBack(wide = true, find = false, guards = editing.copy(dirty = true)),
        )
        assertTrue(fallbackBack())
        assertFalse(fallbackBack(outer = true, code = true))
        assertFalse(fallbackBack(search = true, connectorEditorOwnsBack = true))
        fun checkStep(
            expected: FallbackStep,
            code: Boolean = false,
            search: Boolean = true,
            hub: HubDetailKind? = null,
            owns: Boolean = true,
            all: Boolean = true,
        ) = assertEquals(expected, resolveFallbackBackStep(code, search, hub, owns, all))
        checkStep(FallbackStep.CloseCodeReader, code = true, hub = HubDetailKind.Artifact)
        checkStep(FallbackStep.CloseHubArtifactDetail, hub = HubDetailKind.Artifact)
        checkStep(FallbackStep.CloseHubConnectorDetail, hub = HubDetailKind.Connector)
        checkStep(FallbackStep.CloseSearch)
        checkStep(FallbackStep.ShowAllSearch, all = false)
        checkStep(FallbackStep.CloseHubConnectorDetail, hub = HubDetailKind.Connector, all = false)
        checkStep(FallbackStep.Back, search = false, owns = false)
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
    fun fallbackBackStepClosesComputerDetailBeforeSearch() =
        assertEquals(
            FallbackStep.CloseHubComputerDetail,
            resolveFallbackBackStep(
                codeVisible = false,
                searchActive = true,
                selectedHubDetail = HubDetailKind.Computer,
                searchOwnsFallbackBack = true,
                searchShowsAll = false,
            ),
        )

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
            hubVisibility(searchType = WorkspaceSearchType.All, keyword = "studio", wide = true)
        assertFalse(allSearch.computersCatalogOpen)
        assertFalse(allSearch.computersDirectoryVisible)
        assertTrue(allSearch.computersAllSearchOpen)
        assertTrue(allSearch.computersHubOpen)
    }

    @Test
    fun computerSearchCatalogOrdersOwnedBeforeSharedAndMapsPresence() {
        fun device(id: String, name: String, host: String, hostName: String, shared: Boolean) =
            RemoteDeviceItem(
                id = id,
                displayName = name,
                accessAllowed = true,
                connections = listOf(RemoteDeviceConnectionInfo(host, hostName, null)),
                sharedWithMe = shared,
            )
        val owned = device("dev-mine", "Studio Mac", "host-1", "Studio Host", shared = false)
        val shared = device("dev-shared", "Studio Shared", "host-2", "Shared Host", shared = true)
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
        val actual = RemoteDeviceDirectoryUiState(directoryRefreshing = true).searchCatalog("mac")
        assertEquals(SearchRead.Loading, actual)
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

    private fun hubVisibility(
        computersDirectory: ComputersDirectoryState = ComputersDirectoryState(),
        searchType: WorkspaceSearchType = WorkspaceSearchType.Computers,
        keyword: String = "",
        wide: Boolean,
    ) =
        computeWorkspaceHubVisibility(
            navigation = Navigation(search = SearchRoute.Open),
            workflowRoute = Route(),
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
        target: Target = Target.Chat("c1"),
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
        wf: Route = Route(),
        settings: Dest? = null,
        wfDepth: Int = 1,
        wsDepth: Int = 0,
        search: Boolean = false,
    ) = resolveOuterScreen(visit, directWf, wf, settings, wfDepth, wsDepth, search)

    private fun outerBackStack(
        screen: WorkspaceScreen,
        wf: Route = Route(),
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
        recovery: Navigation? = null,
        target: Target = Target.NewChat(null),
        forYou: Boolean = false,
    ) = resolveContextualBackPages(linked, recovery, target, forYou, "chat-a", mainPage)

    private fun linkReturn(
        threadId: String = "chat-a",
        sourceKey: String = "k1",
        artifact: String? = null,
        fromPreview: Boolean = false,
    ) =
        ConversationLinkReturn(
            Navigation(Target.Chat(threadId), chatArtifactLink = artifact),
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

    private fun phoneReturnsToStart(target: Target, recovery: Boolean = false) =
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
