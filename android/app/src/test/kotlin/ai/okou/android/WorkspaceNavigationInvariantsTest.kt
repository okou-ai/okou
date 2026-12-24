package ai.okou.android

import ai.okou.android.WorkspaceDetailPage as DetailPage
import ai.okou.android.WorkspacePageDirection as Direction
import ai.okou.android.WorkspacePageTransition as PageTransition
import ai.okou.android.WorkspacePane as Pane
import ai.okou.android.WorkspaceScreen as Screen
import ai.okou.android.chat.*
import ai.okou.android.state.*
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.scene.SceneStrategyScope
import androidx.navigation3.scene.SinglePaneSceneStrategy
import org.junit.Assert.*
import org.junit.Test

/**
 * Structural navigation invariants guarding against back-stack truncation, inverted push/pop
 * directions, predictive-back underlay mismatches, and duplicate scene keys across Android hosts.
 */
internal class WorkspaceNavigationInvariantsTest {
    private val mainPage: (WorkspaceTarget) -> DetailPage.Main = { target ->
        DetailPage.Main(target, (target as? WorkspaceTarget.Chat)?.let { "thread:${it.id}" })
    }
    private val chatA = WorkspaceTarget.Chat("chat-a")
    private val chatB = WorkspaceTarget.Chat("chat-b")

    private fun linkReturn(
        chat: WorkspaceTarget.Chat,
        source: ConversationLinkSource,
        navigation: WorkspaceNavigation = WorkspaceNavigation(target = chat),
        fromPreview: Boolean = false,
    ) = ConversationLinkReturn(navigation, chat.id, source, fromPreview = fromPreview)

    private val baseMain = detailRoute(mainPage(chatA))
    private val findMatchMain = detailRoute(mainPage(chatA).copy(findMatch = true))
    private val original = WorkspaceTarget.Chat("original")
    private val peer = WorkspaceTarget.Chat("peer")

    @Test
    fun findFlowMaintainsStrictPrefixGrowthPushPopAndBackTargetInvariant() {
        val findVisit =
            ConversationFindVisit(
                transcript = null,
                rows = emptyList(),
                artifactCards = false,
                restoreActionsFocus = false,
                threadId = chatA.id,
            )
        val findRoute = detailRoute(DetailPage.Find(findVisit))
        val resourcesRoute = detailRoute(DetailPage.Resources(chatA.id))
        val codeRoute =
            detailRoute(
                DetailPage.FullCode(
                    ConversationCodeVisit(
                        chatA.id,
                        ConversationCodeTarget("msg-1", 0, "0"),
                        null,
                        0,
                    ),
                ),
            )
        val stepChat = detailStack(baseMain)
        val stepFind = detailStack(findRoute, baseMain)
        fun underMatch(route: WorkspaceDetailRoute) =
            detailStack(route, baseMain, findRoute = findRoute, findMatchMainRoute = findMatchMain)
        val stepMatch = underMatch(findMatchMain)
        val stepMatchResources = underMatch(resourcesRoute)
        val stepMatchCode = underMatch(codeRoute)
        assertDetailPushPopRoundTrip(stepChat, stepFind)
        assertDetailPushPopRoundTrip(stepFind, stepMatch)
        assertDetailPushPopRoundTrip(stepMatch, stepMatchResources)
        assertDetailPushPopRoundTrip(stepMatch, stepMatchCode)
        val expected = listOf(baseMain.key, findRoute.key, findMatchMain.key)
        assertEquals(expected, stepMatch.map(WorkspaceDetailRoute::key))
        assertEquals(findRoute.key, stepMatch[stepMatch.lastIndex - 1].key)
    }

    @Test
    fun closingFindDirectlyFromMatchOrClearingCyclicLinksSnapsInPlace() {
        assertNull(workspaceDetailTransition(findMatchMain, baseMain, Direction.Pop))
        assertNull(workspaceDetailTransition(findMatchMain, baseMain, null))
        val cyclicTop = detailRoute(mainPage(chatA), linkDepth = 2).copy(stackOccurrence = 1)
        val clearedSameChat = detailRoute(mainPage(chatA), linkGeneration = 1)
        assertNull(workspaceDetailTransition(cyclicTop, clearedSameChat, Direction.Pop))
        assertNull(workspaceDetailTransition(cyclicTop, clearedSameChat, null))
    }

    @Test
    fun cyclicConversationLinksPreserveStrictPrefixStacksViaSlotKeys() {
        val source = ConversationLinkSource("link-1", null)
        val retA = linkReturn(chatA, source)
        val retB = linkReturn(chatB, source)
        val stepA = detailStackForLinks(chatA, emptyList())
        val stepAB = detailStackForLinks(chatB, listOf(retA))
        val stepABA = detailStackForLinks(chatA, listOf(retA, retB))
        val stepABAB = detailStackForLinks(chatB, listOf(retA, retB, retA))
        assertDetailPushPopRoundTrip(stepA, stepAB)
        assertDetailPushPopRoundTrip(stepAB, stepABA)
        assertDetailPushPopRoundTrip(stepABA, stepABAB)
        assertEquals(
            listOf("thread:chat-a", "thread:chat-b", BackStackSlotKey("thread:chat-a", 1)),
            stepABA.map(WorkspaceDetailRoute::key),
        )
        assertEquals(stepABA.map(WorkspaceDetailRoute::key).distinct().size, stepABA.size)
    }

    @Test
    fun sameChatResourcesAndInlineArtifactSourceJumpsPreserveStrictPrefixStacks() {
        val resources = detailRoute(DetailPage.Resources(chatA.id))
        val inline =
            detailRoute(DetailPage.InlineArtifact("chat-artifact-link:art-1", "art-1", chatA.id))
        val source = ConversationLinkSource("source-1", null)
        val stepChat = detailStack(baseMain)
        val stepResources = detailStack(resources, baseMain)
        val resourcesLinkReturn =
            linkReturn(
                chatA,
                source,
                WorkspaceNavigation(target = chatA, chatResourcesId = chatA.id),
                fromPreview = true,
            )
        val stepResourcesSource =
            detailStackForLinks(
                target = chatA,
                linkReturns = listOf(resourcesLinkReturn),
                resolveLinkPage = { DetailPage.Resources(it.threadId) },
            )
        assertDetailPushPopRoundTrip(stepChat, stepResources)
        assertDetailPushPopRoundTrip(stepResources, stepResourcesSource)
        val expected = listOf(baseMain.key, resources.key, BackStackSlotKey(baseMain.key, 1))
        assertEquals(expected, stepResourcesSource.map(WorkspaceDetailRoute::key))
        val stepInline = detailStack(inline, baseMain)
        val inlineLinkReturn =
            linkReturn(
                chatA,
                source,
                WorkspaceNavigation(target = chatA, chatArtifactLink = "art-1"),
                fromPreview = true,
            )
        val stepInlineSource =
            detailStackForLinks(chatA, listOf(inlineLinkReturn), resolveLinkPage = { inline.page })
        assertDetailPushPopRoundTrip(stepChat, stepInline, WorkspacePageMotion.Preview)
        assertDetailPushPopRoundTrip(stepInline, stepInlineSource)
        val expectedList = listOf(baseMain.key, inline.key, BackStackSlotKey(baseMain.key, 1))
        assertEquals(expectedList, stepInlineSource.map(WorkspaceDetailRoute::key))
        // Same-chat anchor jump without Resources/InlineArtifact keeps identical single-slot key.
        val anchorReturn = linkReturn(chatA, source)
        val anchorStack = detailStackForLinks(chatA, listOf(anchorReturn))
        assertEquals(listOf(baseMain.key), anchorStack.map(WorkspaceDetailRoute::key))
    }

    @Test
    fun recoveryNewChatPreservesForYouAndHubArtifactRootAncestors() {
        val newChat = WorkspaceTarget.NewChat(null)
        val forYouMain = detailRoute(mainPage(WorkspaceTarget.ForYou))
        val chatFromForYou = detailRoute(mainPage(chatA))
        val recoveryFromForYou = detailRoute(mainPage(newChat))
        val stepForYou = listOf(forYouMain)
        val stepForYouChat =
            contextualDetailStack(target = chatA, route = chatFromForYou, returnsToForYou = true)
        val stepForYouRecovery =
            contextualDetailStack(
                target = newChat,
                route = recoveryFromForYou,
                recoveryOrigin = WorkspaceNavigation(target = chatA, forYouReturnThread = chatA.id),
            )
        assertDetailPushPopRoundTrip(stepForYou, stepForYouChat)
        assertDetailPushPopRoundTrip(stepForYouChat, stepForYouRecovery)
        val hubArtifact = detailRoute(DetailPage.Hub(HubDetailKind.Artifact))
        val chatFromHub = detailRoute(mainPage(chatA))
        val stepHub = listOf(hubArtifact)
        val stepHubChat =
            contextualDetailStack(target = chatA, route = chatFromHub, artifactSource = chatA.id)
        val stepHubRecovery =
            contextualDetailStack(
                target = newChat,
                route = recoveryFromForYou,
                recoveryOrigin =
                    WorkspaceNavigation(
                        target = chatA,
                        artifacts = ArtifactsDestination(sourceId = chatA.id),
                    ),
            )
        assertDetailPushPopRoundTrip(stepHub, stepHubChat)
        assertDetailPushPopRoundTrip(stepHubChat, stepHubRecovery)
    }

    @Test
    fun outerWorkflowChatSettingsFlowPreservesWorkflowAncestorForStrictPrefixPop() {
        val workflowRoute = WorkflowsRoute(mode = WorkflowsMode.Chat, id = "wf-1")
        val wfChat = Screen.Workspace(depth = 2)
        val overview = Screen.Settings(SettingsDestination.Overview, baseDepth = 2)
        val licenses = Screen.Settings(SettingsDestination.OpenSourceLicenses, baseDepth = 2)
        val licenseDetail =
            Screen.Settings(SettingsDestination.OpenSourceLicenseDetail, baseDepth = 2)
        fun stack(screen: Screen, direct: Boolean = false) =
            outerStack(
                screen = screen,
                workflowRoute = workflowRoute,
                workspaceDepth = 2,
                settingsReturnDirectly = direct,
                chatFromWorkflows = true,
            )
        val stepWfChat = stack(wfChat)
        val stepOverview = stack(overview)
        val stepLicenses = stack(licenses)
        val stepDetail = stack(licenseDetail)
        assertOuterPushPopRoundTrip(stepWfChat, stepOverview)
        assertOuterPushPopRoundTrip(stepOverview, stepLicenses)
        assertOuterPushPopRoundTrip(stepLicenses, stepDetail)
        val expected = listOf("direct-workflow:wf-1", "workspace", "settings-Overview")
        assertEquals(expected, stepOverview.map(Screen::key))
        val stepDirectLicenses = stack(licenses, direct = true)
        val stepDirectDetail = stack(licenseDetail, direct = true)
        assertOuterPushPopRoundTrip(stepWfChat, stepDirectLicenses)
        assertOuterPushPopRoundTrip(stepDirectLicenses, stepDirectDetail)
    }

    @Test
    fun outerSingletonWorkspaceWorkflowRoundTripPreservesSingleKeyAndExplicitDirection() {
        val workflowDir = WorkflowsRoute(mode = WorkflowsMode.Directory, id = "wf-1")
        val workflowChat = WorkflowsRoute(mode = WorkflowsMode.Chat, id = "wf-1")
        val rootWorkspace = Screen.Workspace(depth = 0)
        val directWorkflow = Screen.DirectWorkflow(workflowDir, depth = 1)
        val wfChatWorkspace = Screen.Workspace(depth = 2)
        val stepRoot = outerStack(rootWorkspace, workflowDir)
        val stepWorkflow = outerStack(directWorkflow, workflowDir)
        val stepWorkflowChat =
            outerStack(wfChatWorkspace, workflowChat, workspaceDepth = 2, chatFromWorkflows = true)
        assertOuterPushPopRoundTrip(stepRoot, stepWorkflow)
        assertEquals(listOf("direct-workflow:wf-1", "workspace"), stepWorkflowChat.map(Screen::key))
        // Singleton `"workspace"` key cannot appear twice in one stack, so stackDirection is null
        // while explicit depth direction resolves Push forward and Pop back (and predictive back
        // underlay matches DirectWorkflow).
        assertNull(
            resolveStackDirection(stepWorkflow.map(Screen::key), stepWorkflowChat.map(Screen::key)),
        )
        assertEquals(
            Direction.Push,
            workspaceScreenDirection(stepWorkflow.last(), stepWorkflowChat.last()),
        )
        assertEquals(
            Direction.Pop,
            workspaceScreenDirection(stepWorkflowChat.last(), stepWorkflow.last()),
        )
        assertEquals(stepWorkflow.last().key, stepWorkflowChat[stepWorkflowChat.lastIndex - 1].key)
    }

    @Test
    fun linkGenerationIncrementSuppressesSpuriousPopWhenSidebarSelectsAncestor() {
        val retA = linkReturn(chatA, ConversationLinkSource("link-1", null))
        val linkedStack = detailStackForLinks(chatB, listOf(retA))
        val peerSelectedStack = listOf(detailRoute(mainPage(chatA), linkGeneration = 1))
        val stackDirection =
            resolveStackDirection(
                linkedStack.map(WorkspaceDetailRoute::key),
                peerSelectedStack.map(WorkspaceDetailRoute::key),
            )
        assertEquals(Direction.Pop, stackDirection)
        assertNull(
            workspaceDetailTransition(linkedStack.last(), peerSelectedStack.last(), stackDirection),
        )
    }

    @Test
    fun compactAndWidePhonePaneBackStacksMaintainStrictPrefixPushPop() {
        val compactStart = paneStack(Pane.Start, showDetail = false, key = "c1")
        val compactDetail = paneStack(Pane.Detail, previous = Pane.Start, key = "c1")
        val compactPreview = paneStack(Pane.Preview, previous = Pane.Start, key = "c1")
        val compactHubDetail = paneStack(Pane.HubDetail, previous = Pane.Start, key = "c1")
        assertPanePushPopRoundTrip(compactStart, compactDetail, WorkspacePageMotion.Standard)
        assertPanePushPopRoundTrip(compactStart, compactHubDetail, WorkspacePageMotion.Standard)
        assertPanePushPopRoundTrip(compactStart, compactPreview, WorkspacePageMotion.Preview)
        val wideBase = paneStack(Pane.Start, listWidth = 320, key = "c1")
        val wideExpanded =
            paneStack(Pane.ExpandedCode, listWidth = 320, previous = Pane.Start, key = "c1")
        val wideStart = wideBase.first()
        for ((from, to, direction) in
            listOf(
                Triple(compactHubDetail.last(), compactPreview.last(), null),
                Triple(compactStart.last(), compactDetail.last(), null),
                Triple(wideStart, compactDetail.last(), Direction.Push),
                Triple(compactStart.last(), wideStart, Direction.Pop),
            )) {
            assertNull("$from -> $to", workspacePhoneTransition(from, to, direction))
        }
        assertStackDirections(wideBase.map { it.contentKey }, wideExpanded.map { it.contentKey })
    }

    @Test
    fun buildWorkspacePaneBackStackBuildsCompactWideAndExpandedCodeStacks() {
        val compactStart = listEntry(Pane.Start)
        val wideStart = listEntry(Pane.Start, wide = true)
        val wideDetail = detailEntry(Pane.Start, wide = true)
        for (pane in listOf(Pane.Detail, Pane.HubDetail)) {
            val stack = paneStack(pane, previous = Pane.Start)
            assertEquals(pane.toString(), listOf(compactStart, detailEntry(pane)), stack)
            if (pane == Pane.HubDetail)
                assertEquals(listOf("list", "detail"), stack.map { it.contentKey })
        }
        for (pane in listOf(Pane.HubDetail, Pane.Preview)) {
            assertEquals(pane.toString(), listOf(compactStart, detailEntry(pane)), paneStack(pane))
        }
        val start = Pane.Start
        val expanded = Pane.ExpandedCode
        val code = WorkspacePaneEntry.ExpandedCode("chat-1")
        assertEquals(listOf(wideStart, wideDetail), paneStack(start, listWidth = 320))
        assertEquals(listOf(wideStart), paneStack(start, listWidth = 320, showDetail = false))
        val expected = listOf(wideStart, wideDetail, code)
        assertEquals(expected, paneStack(expanded, listWidth = 320, previous = start))
        assertEquals(listOf(code), paneStack(expanded, listWidth = 320))
    }

    @Test
    fun sceneStrategyPairsWideListAndDetailAndDeclinesCompactAndExpandedCode() {
        val expandHost = WideDetailExpandHost()
        val wideStrategy = WorkspaceTwoPaneSceneStrategy(listWidth = 320, expandHost = expandHost)
        val compactStrategy =
            WorkspaceTwoPaneSceneStrategy(listWidth = null, expandHost = expandHost)
        val singlePane = SinglePaneSceneStrategy<WorkspacePaneEntry>()
        val scope = SceneStrategyScope<WorkspacePaneEntry>()
        val wideList = navEntry(listEntry(Pane.Start, wide = true, key = "c1"))
        val wideDetail = navEntry(detailEntry(Pane.Start, wide = true, key = "c1"))
        val expanded = navEntry(WorkspacePaneEntry.ExpandedCode("c1"))
        val compactList = navEntry(listEntry(Pane.Start, key = "c1"))
        val compactDetail = navEntry(detailEntry(Pane.Detail, key = "c1"))
        val twoPane =
            checkNotNull(
                with(wideStrategy) { scope.calculateScene(listOf(wideList, wideDetail)) }
                    as? WorkspaceTwoPaneScene,
            )
        assertEquals(Pane.Start, twoPane.key)
        assertEquals(320, twoPane.listWidth)
        assertEquals(listOf(wideList, wideDetail), twoPane.entries)
        assertTrue(twoPane.previousEntries.isEmpty())
        val listOnlyScene =
            checkNotNull(
                with(wideStrategy) { scope.calculateScene(listOf(wideList)) }
                    as? WorkspaceTwoPaneScene,
            )
        assertEquals(listOf(wideList), listOnlyScene.entries)
        assertNull(
            with(wideStrategy) { scope.calculateScene(listOf(wideList, wideDetail, expanded)) },
        )
        val expandedScene =
            with(singlePane) { scope.calculateScene(listOf(wideList, wideDetail, expanded)) }
        assertEquals(listOf(wideList, wideDetail), expandedScene.previousEntries)
        assertTrue(
            with(wideStrategy) { scope.calculateScene(expandedScene.previousEntries) }
                is WorkspaceTwoPaneScene,
        )
        assertNull(with(compactStrategy) { scope.calculateScene(listOf(wideList, wideDetail)) })
        assertNull(with(wideStrategy) { scope.calculateScene(listOf(compactList, compactDetail)) })
    }

    @Test
    fun contextualLinksPushAndPopAfterTheReturnHistoryReachesItsLimit() {
        val origin = directionMain(original, linkDepth = 16)
        assertDirectionPushPop(origin, directionMain(peer, linkDepth = 17), stackDriven = false)
        val replaced = directionMain(peer, linkGeneration = 1)
        assertDirectionInPlace(origin, replaced)
        assertNull(workspaceDetailTransition(origin, replaced, Direction.Pop))
    }

    @Test
    fun peerSelectionAnchorAndComposerHandoffUpdateInPlace() {
        val origin = directionMain(original)
        val anchored = directionMain(original, linkDepth = 1)
        assertDirectionInPlace(origin, directionMain(peer), anchored)
        assertNull(workspaceDetailTransition(origin, anchored, Direction.Push))
        val draft = directionMain(WorkspaceTarget.NewChat(null), composerKey = "draft")
        val confirmed = directionMain(original, composerKey = "draft")
        assertEquals(draft.key, confirmed.key)
        assertDirectionInPlace(draft, confirmed)
    }

    @Test
    fun aPreviewOfAnyKindRisesOnlyAgainstItsOpeningConversation() {
        val chat = directionMain(original)
        val preview = chat.inlineArtifact("https://files.example/report.pdf", stateKey = "preview")
        assertDirectionPushPop(chat, preview, WorkspacePageMotion.Preview)
        assertDirectionInPlace(preview, directionMain(peer))
        val catalog = chat.copy(page = DetailPage.Hub(HubDetailKind.Artifact))
        assertDirectionPushPop(catalog, directionMain(peer), WorkspacePageMotion.Standard)
    }

    private fun detailRoute(
        page: DetailPage,
        linkDepth: Int = 0,
        linkGeneration: Int = 0,
    ) = WorkspaceDetailRoute(page, linkDepth, linkGeneration)

    private fun detailStack(
        route: WorkspaceDetailRoute,
        mainRoute: WorkspaceDetailRoute = route,
        ancestors: List<WorkspaceDetailRoute> = emptyList(),
        findRoute: WorkspaceDetailRoute? = null,
        findMatchMainRoute: WorkspaceDetailRoute? = null,
    ) =
        buildDetailBackStack(
            detailPage = route.page,
            detailRoute = route,
            mainRoute = mainRoute,
            baseDetailAncestors = ancestors,
            findRoute = findRoute,
            findMatchMainRoute = findMatchMainRoute,
        )

    private fun outerStack(
        screen: Screen,
        workflowRoute: WorkflowsRoute,
        workspaceDepth: Int = 0,
        settingsReturnDirectly: Boolean = false,
        chatFromWorkflows: Boolean = false,
    ) =
        buildOuterBackStack(
            screen = screen,
            workflowRoute = workflowRoute,
            workflowOriginSearchOpen = false,
            searchOpen = false,
            workflowDepth = 1,
            workspaceDepth = workspaceDepth,
            settingsReturnDirectly = settingsReturnDirectly,
            chatFromWorkflows = chatFromWorkflows,
            wide = false,
        )

    private fun paneStack(
        pane: Pane,
        listWidth: Int? = null,
        showDetail: Boolean = true,
        previous: Pane? = null,
        key: String = "chat-1",
    ) =
        buildWorkspacePaneBackStack(
            listWidth = listWidth,
            pane = pane,
            showDetail = showDetail,
            composerKey = key,
            previousPane = previous,
        )

    private fun detailStackForLinks(
        target: WorkspaceTarget.Chat,
        linkReturns: List<ConversationLinkReturn>,
        linkGeneration: Int = 0,
        resolveLinkPage: (ConversationLinkReturn) -> DetailPage? = {
            mainPage(WorkspaceTarget.Chat(it.threadId))
        },
    ): List<WorkspaceDetailRoute> {
        val mainRoute = detailRoute(mainPage(target), linkReturns.size, linkGeneration)
        val ancestors =
            buildLinkAncestorRoutes(
                linkReturns = linkReturns,
                linkDepth = linkReturns.size,
                linkGeneration = linkGeneration,
                currentMainKey = mainRoute.key,
                resolvePage = resolveLinkPage,
                mainPage = mainPage,
            )
        return detailStack(mainRoute, ancestors = ancestors)
    }

    private fun contextualDetailStack(
        target: WorkspaceTarget,
        route: WorkspaceDetailRoute,
        recoveryOrigin: WorkspaceNavigation? = null,
        returnsToForYou: Boolean = false,
        artifactSource: String? = null,
    ): List<WorkspaceDetailRoute> {
        val ancestors =
            resolveContextualBackPages(
                    hasLinkedFrom = false,
                    recoveryNewChatOrigin = recoveryOrigin,
                    target = target,
                    returnsToForYou = returnsToForYou,
                    artifactSource = artifactSource,
                    mainPage = mainPage,
                )
                .filterNot { it.key == route.key }
                .map { detailRoute(it) }
        return detailStack(route, ancestors = ancestors)
    }

    private fun assertDetailPushPopRoundTrip(
        before: List<WorkspaceDetailRoute>,
        after: List<WorkspaceDetailRoute>,
        motion: WorkspacePageMotion = WorkspacePageMotion.Standard,
    ) {
        assertStackRoundTrip(before.map { it.key }, after.map { it.key })
        assertDirectionPushPop(before.last(), after.last(), motion)
    }

    private fun assertOuterPushPopRoundTrip(
        before: List<Screen>,
        after: List<Screen>,
    ) {
        assertStackRoundTrip(before.map { it.key }, after.map { it.key })
    }

    private fun assertStackRoundTrip(before: List<Any>, after: List<Any>) {
        assertEquals(after.distinct().size, after.size)
        assertStackDirections(before, after)
        assertEquals(before.last(), after[after.lastIndex - 1])
    }

    private fun assertStackDirections(before: List<Any>, after: List<Any>) {
        assertEquals(Direction.Push, resolveStackDirection(before, after))
        assertEquals(Direction.Pop, resolveStackDirection(after, before))
    }

    private fun assertPanePushPopRoundTrip(
        before: List<WorkspacePaneEntry>,
        after: List<WorkspacePaneEntry>,
        motion: WorkspacePageMotion,
    ) {
        assertStackDirections(before.map { it.contentKey }, after.map { it.contentKey })
        val from = before.last()
        val to = after.last()
        val push = Direction.Push
        val pop = Direction.Pop
        assertEquals(PageTransition(push, motion), workspacePhoneTransition(from, to, push))
        assertEquals(PageTransition(pop, motion), workspacePhoneTransition(to, from, pop))
        assertEquals(from.contentKey, after[after.lastIndex - 1].contentKey)
    }

    private fun listEntry(pane: Pane, wide: Boolean = false, key: String? = "chat-1") =
        WorkspacePaneEntry.List(pane, key, wide = wide)

    private fun detailEntry(pane: Pane, wide: Boolean = false, key: String? = "chat-1") =
        WorkspacePaneEntry.Detail(pane, key, wide = wide)

    private fun navEntry(route: WorkspacePaneEntry): NavEntry<WorkspacePaneEntry> =
        NavEntry(
            key = route,
            contentKey = route.contentKey,
            metadata = mapOf(OkouNavRouteMetadataKey to route),
        ) {}

    private fun assertDirectionPushPop(
        from: WorkspaceDetailRoute,
        to: WorkspaceDetailRoute,
        motion: WorkspacePageMotion = WorkspacePageMotion.Standard,
        stackDriven: Boolean = true,
    ) {
        for (direction in listOf(Direction.Push, Direction.Pop)) {
            val push = direction == Direction.Push
            val hint = direction.takeIf { stackDriven }
            val actual =
                if (push) workspaceDetailTransition(from, to, hint)
                else workspaceDetailTransition(to, from, hint)
            assertEquals(PageTransition(direction, motion), actual)
        }
    }

    private fun assertDirectionInPlace(
        from: WorkspaceDetailRoute,
        vararg destinations: WorkspaceDetailRoute,
    ) {
        destinations.forEach { destination ->
            val diagnostic = "Expected in-place transition from $from to $destination"
            assertNull(diagnostic, workspaceDetailTransition(from, destination, null))
        }
    }

    private fun WorkspaceDetailRoute.inlineArtifact(
        link: String,
        stateKey: String = "chat-artifact-link:$link",
    ) = copy(page = DetailPage.InlineArtifact(stateKey = stateKey, link = link))

    private fun directionMain(
        target: WorkspaceTarget,
        linkDepth: Int = 0,
        linkGeneration: Int = 0,
        composerKey: String? = target.toString(),
    ) = WorkspaceDetailRoute(DetailPage.Main(target, composerKey), linkDepth, linkGeneration)
}
