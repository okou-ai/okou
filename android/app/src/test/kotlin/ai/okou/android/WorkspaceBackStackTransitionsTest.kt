package ai.okou.android

import ai.okou.android.WorkspaceFallbackBackStep as FallbackStep
import ai.okou.android.artifacts.*
import ai.okou.android.chat.*
import ai.okou.android.connectors.*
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
    fun connectorBrowseFilterRespectsScopeAndKeyword() {
        fun directoryFilter(scope: ConnectorDirectoryScope, open: Boolean = true) =
            connectorFilter(open, WorkspaceSearchType.Connectors, scope = scope)
        assertNull(directoryFilter(ConnectorDirectoryScope.All, open = false))
        val expected = ConnectorBrowseFilter.of("", "dev")
        assertEquals(expected, directoryFilter(ConnectorDirectoryScope.Connected))
        assertNull(directoryFilter(ConnectorDirectoryScope.Custom))
        assertEquals(ConnectorBrowseFilter.of("git", null), connectorFilter())
        assertNull(connectorFilter(keyword = ""))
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
        assertEquals(expectedList, testOuterStack(conn, wf))
        assertEquals(listOf(root, conn), testOuterStack(conn, wf, search = true))
        assertEquals(listOf(root, overview, licenses, detail), testOuterStack(detail))
        assertEquals(listOf(root, licenses, detail), testOuterStack(detail, direct = true))
        assertEquals(listOf(root, overview, usage), testOuterStack(usage))
        assertEquals(listOf(root, overview, balance, members), testOuterStack(members))
        assertEquals(listOf(root, balance, members), testOuterStack(members, direct = true))
        assertEquals(
            listOf(WorkspaceScreen.DirectWorkflow(wf, 1), wfChat),
            testOuterStack(wfChat, Route(WorkflowsMode.Chat, "wf-1"), wsDepth = 2, fromWf = true),
        )
    }

    @Test
    fun resolveContextualBackPagesAndBuildDetailBackStack() {
        val origin = Navigation(Target.Chat("chat-origin"))
        val expectedValue = emptyList<WorkspaceDetailPage>()
        assertEquals(expectedValue, contextualBack(linked = true, recovery = origin, forYou = true))
        val expectedList = listOf(mainPage(Target.Chat("chat-origin")))
        assertEquals(expectedList, contextualBack(recovery = origin, forYou = true))
        assertEquals(
            listOf(mainPage(Target.ForYou), mainPage(Target.Chat("chat-origin"))),
            contextualBack(
                recovery = origin.copy(forYouReturnThread = "chat-origin"),
                forYou = true,
            ),
        )
        val expected = listOf(WorkspaceDetailPage.Hub(HubDetailKind.Artifact))
        assertEquals(expected, contextualBack(target = Target.Chat("chat-a")))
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
        val navigation = Navigation(chatResourcesId = "chat-a")
        val resEntry = plain.copy(navigation = navigation, fromPreview = true, preview = visit)
        val expected = WorkspaceDetailPage.Resources("chat-a", retainedPreviewVisit = visit)
        assertEquals(expected, linkReturnPage(resEntry))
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
        val entries = listOf(ArtifactPreviewEntry(MermaidChatImageSource, "diagram"))
        val visit = ArtifactPreviewVisit("chat-a", entries, 0)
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
    fun predictiveAndFallbackBackPredicatesAndStepResolution() {

        val editing = WorkspaceWorkflowGuards(editing = true, writing = false, dirty = false)
        assertTrue(searchPredictiveBack(wide = true, find = true, guards = editing))
        assertFalse(searchPredictiveBack(wide = false, find = true))
        // Search's own exit follows the gesture only from its first page.
        assertFalse(searchPredictiveBack(wide = true, find = true, guards = editing, all = false))
        assertFalse(
            searchPredictiveBack(wide = true, find = false, guards = editing.copy(dirty = true)),
        )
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
        checkStep(FallbackStep.CloseHubComputerDetail, hub = HubDetailKind.Computer, all = false)
        checkStep(FallbackStep.CloseSearch)
        checkStep(FallbackStep.ShowAllSearch, all = false)
        checkStep(FallbackStep.CloseHubConnectorDetail, hub = HubDetailKind.Connector, all = false)
        checkStep(FallbackStep.Back, search = false, owns = false)
    }

    @Test
    fun computeWorkspaceHubVisibilityTracksComputersCatalogSearchAndSelection() {
        val computersDir = ComputersDirectoryState(deviceId = "dev-1")
        val catalog = hubVisibility(computersDirectory = computersDir, wide = false)
        assertTrue(catalog.searchComputersAvailable)
        assertEquals("dev-1", catalog.hubSelectedComputerId)
        assertEquals(HubDetailKind.Computer, catalog.selectedHubDetail)
        assertAllTrue(catalog.phoneHubDetailVisible, catalog.computersCatalogOpen)
        assertAllFalse(catalog.computersDirectoryVisible, catalog.computersAllSearchOpen)
        assertTrue(catalog.computersHubOpen)
        val phoneList = hubVisibility(wide = false)
        assertAllTrue(phoneList.computersCatalogOpen, phoneList.computersDirectoryVisible)
        val wideDetail = hubVisibility(computersDirectory = computersDir, wide = true)
        assertAllTrue(wideDetail.computersCatalogOpen, wideDetail.computersDirectoryVisible)
        val allSearch =
            hubVisibility(searchType = WorkspaceSearchType.All, keyword = "studio", wide = true)
        assertAllFalse(allSearch.computersCatalogOpen, allSearch.computersDirectoryVisible)
        assertAllTrue(allSearch.computersAllSearchOpen, allSearch.computersHubOpen)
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
        val actualValue =
            RemoteDeviceDirectoryUiState(directoryFailure = RemoteDeviceReadFailure.Transient)
                .searchCatalog("mac")
        assertEquals(SearchRead.Failed, actualValue)
        val observed =
            RemoteDeviceDirectoryUiState(directoryFailure = RemoteDeviceReadFailure.Unavailable)
                .searchCatalog("mac")
        assertEquals(SearchRead.AccessLost, observed)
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

    private fun connectorFilter(
        open: Boolean = true,
        type: WorkspaceSearchType = WorkspaceSearchType.All,
        keyword: String = "git",
        scope: ConnectorDirectoryScope = ConnectorDirectoryScope.All,
    ) = resolveConnectorBrowseFilter(open, type, keyword, scope, "dev")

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
}
