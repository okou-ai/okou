package ai.okou.android

import ai.okou.android.chat.ConversationCodeTarget
import ai.okou.android.chat.ConversationCodeVisit
import ai.okou.android.chat.ConversationFindVisit
import ai.okou.android.chat.ConversationLinkSource
import ai.okou.android.state.ArtifactsDestination
import ai.okou.android.state.ConversationLinkReturn
import ai.okou.android.state.SettingsDestination
import ai.okou.android.state.WorkflowsMode
import ai.okou.android.state.WorkflowsRoute
import ai.okou.android.state.WorkspaceNavigation
import ai.okou.android.state.WorkspaceTarget
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.scene.SceneStrategyScope
import androidx.navigation3.scene.SinglePaneSceneStrategy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Structural navigation invariants guarding against back-stack truncation, inverted push/pop
 * directions, predictive-back underlay mismatches, and duplicate scene keys across Android hosts.
 */
internal class WorkspaceNavigationInvariantsTest {
    private val mainPage: (WorkspaceTarget) -> WorkspaceDetailPage.Main = { target ->
        WorkspaceDetailPage.Main(
            target = target,
            composerKey = (target as? WorkspaceTarget.Chat)?.let { "thread:${it.id}" },
        )
    }

    @Test
    fun findFlowMaintainsStrictPrefixGrowthPushPopAndBackTargetInvariant() {
        val chatA = WorkspaceTarget.Chat("chat-a")
        val baseMain = detailRoute(mainPage(chatA))
        val findVisit =
            ConversationFindVisit(
                transcript = null,
                rows = emptyList(),
                artifactCards = false,
                restoreActionsFocus = false,
                threadId = chatA.id,
            )
        val findRoute = detailRoute(WorkspaceDetailPage.Find(findVisit))
        val findMatchMain = detailRoute(mainPage(chatA).copy(findMatch = true))
        val resourcesRoute = detailRoute(WorkspaceDetailPage.Resources(chatA.id))
        val codeRoute =
            detailRoute(
                WorkspaceDetailPage.FullCode(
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
        assertEquals(
            listOf(baseMain.key, findRoute.key, findMatchMain.key),
            stepMatch.map(WorkspaceDetailRoute::key),
        )
        assertEquals(findRoute.key, stepMatch[stepMatch.lastIndex - 1].key)
    }

    @Test
    fun closingFindDirectlyFromMatchOrClearingCyclicLinksSnapsInPlace() {
        val chatA = WorkspaceTarget.Chat("chat-a")
        val baseMain = detailRoute(mainPage(chatA))
        val findMatchMain = detailRoute(mainPage(chatA).copy(findMatch = true))

        assertNull(workspaceDetailTransition(findMatchMain, baseMain, WorkspacePageDirection.Pop))
        assertNull(workspaceDetailTransition(findMatchMain, baseMain, null))

        val cyclicTop =
            detailRoute(mainPage(chatA), linkDepth = 2, linkGeneration = 0)
                .copy(stackOccurrence = 1)
        val clearedSameChat = detailRoute(mainPage(chatA), linkDepth = 0, linkGeneration = 1)
        assertNull(
            workspaceDetailTransition(cyclicTop, clearedSameChat, WorkspacePageDirection.Pop),
        )
        assertNull(workspaceDetailTransition(cyclicTop, clearedSameChat, null))
    }

    @Test
    fun cyclicConversationLinksPreserveStrictPrefixStacksViaSlotKeys() {
        val chatA = WorkspaceTarget.Chat("chat-a")
        val chatB = WorkspaceTarget.Chat("chat-b")
        val source = ConversationLinkSource("link-1", null)
        val retA =
            ConversationLinkReturn(
                navigation = WorkspaceNavigation(target = chatA),
                threadId = chatA.id,
                source = source,
            )
        val retB =
            ConversationLinkReturn(
                navigation = WorkspaceNavigation(target = chatB),
                threadId = chatB.id,
                source = source,
            )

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
        val chatA = WorkspaceTarget.Chat("chat-a")
        val baseMain = detailRoute(mainPage(chatA))
        val resources = detailRoute(WorkspaceDetailPage.Resources(chatA.id))
        val inline =
            detailRoute(
                WorkspaceDetailPage.InlineArtifact(
                    stateKey = "chat-artifact-link:art-1",
                    link = "art-1",
                    threadId = chatA.id,
                ),
            )
        val source = ConversationLinkSource("source-1", null)

        val stepChat = detailStack(baseMain)
        val stepResources = detailStack(resources, baseMain)
        val resourcesLinkReturn =
            ConversationLinkReturn(
                navigation = WorkspaceNavigation(target = chatA, chatResourcesId = chatA.id),
                threadId = chatA.id,
                source = source,
                fromPreview = true,
            )
        val stepResourcesSource =
            detailStackForLinks(
                target = chatA,
                linkReturns = listOf(resourcesLinkReturn),
                resolveLinkPage = { WorkspaceDetailPage.Resources(it.threadId) },
            )
        assertDetailPushPopRoundTrip(stepChat, stepResources)
        assertDetailPushPopRoundTrip(stepResources, stepResourcesSource)
        assertEquals(
            listOf(baseMain.key, resources.key, BackStackSlotKey(baseMain.key, 1)),
            stepResourcesSource.map(WorkspaceDetailRoute::key),
        )

        val stepInline = detailStack(inline, baseMain)
        val inlineLinkReturn =
            ConversationLinkReturn(
                navigation = WorkspaceNavigation(target = chatA, chatArtifactLink = "art-1"),
                threadId = chatA.id,
                source = source,
                fromPreview = true,
            )
        val stepInlineSource =
            detailStackForLinks(
                target = chatA,
                linkReturns = listOf(inlineLinkReturn),
                resolveLinkPage = { inline.page },
            )
        assertDetailPushPopRoundTrip(stepChat, stepInline, WorkspacePageMotion.Preview)
        assertDetailPushPopRoundTrip(stepInline, stepInlineSource)
        assertEquals(
            listOf(baseMain.key, inline.key, BackStackSlotKey(baseMain.key, 1)),
            stepInlineSource.map(WorkspaceDetailRoute::key),
        )

        // Same-chat anchor jump without Resources/InlineArtifact keeps identical single-slot key.
        val anchorReturn =
            ConversationLinkReturn(
                navigation = WorkspaceNavigation(target = chatA),
                threadId = chatA.id,
                source = source,
            )
        val anchorStack = detailStackForLinks(chatA, listOf(anchorReturn))
        assertEquals(listOf(baseMain.key), anchorStack.map(WorkspaceDetailRoute::key))
    }

    @Test
    fun recoveryNewChatPreservesForYouAndHubArtifactRootAncestors() {
        val chatA = WorkspaceTarget.Chat("chat-a")
        val newChat = WorkspaceTarget.NewChat(null)

        val forYouMain = detailRoute(mainPage(WorkspaceTarget.ForYou))
        val chatFromForYou = detailRoute(mainPage(chatA))
        val recoveryFromForYou = detailRoute(mainPage(newChat))

        val stepForYou = listOf(forYouMain)
        val stepForYouChat =
            contextualDetailStack(
                target = chatA,
                route = chatFromForYou,
                returnsToForYou = true,
            )
        val stepForYouRecovery =
            contextualDetailStack(
                target = newChat,
                route = recoveryFromForYou,
                recoveryOrigin = WorkspaceNavigation(target = chatA, forYouReturnThread = chatA.id),
            )
        assertDetailPushPopRoundTrip(stepForYou, stepForYouChat)
        assertDetailPushPopRoundTrip(stepForYouChat, stepForYouRecovery)

        val hubArtifact = detailRoute(WorkspaceDetailPage.Hub(HubDetailKind.Artifact))
        val chatFromHub = detailRoute(mainPage(chatA))
        val stepHub = listOf(hubArtifact)
        val stepHubChat =
            contextualDetailStack(
                target = chatA,
                route = chatFromHub,
                artifactSource = chatA.id,
            )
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
        val wfChat = WorkspaceScreen.Workspace(depth = 2)
        val overview = WorkspaceScreen.Settings(SettingsDestination.Overview, baseDepth = 2)
        val licenses =
            WorkspaceScreen.Settings(SettingsDestination.OpenSourceLicenses, baseDepth = 2)
        val licenseDetail =
            WorkspaceScreen.Settings(SettingsDestination.OpenSourceLicenseDetail, baseDepth = 2)

        fun stack(screen: WorkspaceScreen, direct: Boolean = false) =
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
        assertEquals(
            listOf("direct-workflow:wf-1", "workspace", "settings-Overview"),
            stepOverview.map(WorkspaceScreen::key),
        )

        val stepDirectLicenses = stack(licenses, direct = true)
        val stepDirectDetail = stack(licenseDetail, direct = true)
        assertOuterPushPopRoundTrip(stepWfChat, stepDirectLicenses)
        assertOuterPushPopRoundTrip(stepDirectLicenses, stepDirectDetail)
    }

    @Test
    fun outerSingletonWorkspaceWorkflowRoundTripPreservesSingleKeyAndExplicitDirection() {
        val workflowDir = WorkflowsRoute(mode = WorkflowsMode.Directory, id = "wf-1")
        val workflowChat = WorkflowsRoute(mode = WorkflowsMode.Chat, id = "wf-1")
        val rootWorkspace = WorkspaceScreen.Workspace(depth = 0)
        val directWorkflow = WorkspaceScreen.DirectWorkflow(workflowDir, depth = 1)
        val wfChatWorkspace = WorkspaceScreen.Workspace(depth = 2)

        val stepRoot = outerStack(rootWorkspace, workflowDir)
        val stepWorkflow = outerStack(directWorkflow, workflowDir)
        val stepWorkflowChat =
            outerStack(
                wfChatWorkspace,
                workflowChat,
                workspaceDepth = 2,
                chatFromWorkflows = true,
            )

        assertOuterPushPopRoundTrip(stepRoot, stepWorkflow)
        assertEquals(
            listOf("direct-workflow:wf-1", "workspace"),
            stepWorkflowChat.map(WorkspaceScreen::key),
        )
        // Singleton `"workspace"` key cannot appear twice in one stack, so stackDirection is null
        // while explicit depth direction resolves Push forward and Pop back (and predictive back
        // underlay matches DirectWorkflow).
        assertNull(
            resolveStackDirection(
                stepWorkflow.map(WorkspaceScreen::key),
                stepWorkflowChat.map(WorkspaceScreen::key),
            ),
        )
        assertEquals(
            WorkspacePageDirection.Push,
            workspaceScreenDirection(stepWorkflow.last(), stepWorkflowChat.last()),
        )
        assertEquals(
            WorkspacePageDirection.Pop,
            workspaceScreenDirection(stepWorkflowChat.last(), stepWorkflow.last()),
        )
        assertEquals(
            stepWorkflow.last().key,
            stepWorkflowChat[stepWorkflowChat.lastIndex - 1].key,
        )
    }

    @Test
    fun linkGenerationIncrementSuppressesSpuriousPopWhenSidebarSelectsAncestor() {
        val chatA = WorkspaceTarget.Chat("chat-a")
        val chatB = WorkspaceTarget.Chat("chat-b")
        val retA =
            ConversationLinkReturn(
                navigation = WorkspaceNavigation(target = chatA),
                threadId = chatA.id,
                source = ConversationLinkSource("link-1", null),
            )
        val linkedStack = detailStackForLinks(chatB, listOf(retA), linkGeneration = 0)
        val peerSelectedStack =
            listOf(detailRoute(mainPage(chatA), linkDepth = 0, linkGeneration = 1))

        val stackDirection =
            resolveStackDirection(
                linkedStack.map(WorkspaceDetailRoute::key),
                peerSelectedStack.map(WorkspaceDetailRoute::key),
            )
        assertEquals(WorkspacePageDirection.Pop, stackDirection)
        assertNull(
            workspaceDetailTransition(
                from = linkedStack.last(),
                to = peerSelectedStack.last(),
                stackDirection = stackDirection,
            ),
        )
    }

    @Test
    fun compactAndWidePhonePaneBackStacksMaintainStrictPrefixPushPop() {
        val compactStart = paneStack(WorkspacePane.Start, showDetail = false, previousPane = null)
        val compactDetail = paneStack(WorkspacePane.Detail)
        val compactPreview = paneStack(WorkspacePane.Preview)
        val compactHubDetail = paneStack(WorkspacePane.HubDetail)

        assertPanePushPopRoundTrip(compactStart, compactDetail, WorkspacePageMotion.Standard)
        assertPanePushPopRoundTrip(compactStart, compactHubDetail, WorkspacePageMotion.Standard)
        assertPanePushPopRoundTrip(compactStart, compactPreview, WorkspacePageMotion.Preview)

        val wideBase = paneStack(WorkspacePane.Start, listWidth = 320, previousPane = null)
        val wideExpanded = paneStack(WorkspacePane.ExpandedCode, listWidth = 320)
        val wideStart = wideBase.first()
        for ((from, to, direction) in
            listOf(
                Triple(compactHubDetail.last(), compactPreview.last(), null),
                Triple(compactStart.last(), compactDetail.last(), null),
                Triple(wideStart, compactDetail.last(), WorkspacePageDirection.Push),
                Triple(compactStart.last(), wideStart, WorkspacePageDirection.Pop),
            )) {
            assertNull("$from -> $to", workspacePhoneTransition(from, to, direction))
        }
        assertEquals(
            WorkspacePageDirection.Push,
            resolveStackDirection(
                wideBase.map(WorkspacePaneEntry::contentKey),
                wideExpanded.map(WorkspacePaneEntry::contentKey),
            ),
        )
        assertEquals(
            WorkspacePageDirection.Pop,
            resolveStackDirection(
                wideExpanded.map(WorkspacePaneEntry::contentKey),
                wideBase.map(WorkspacePaneEntry::contentKey),
            ),
        )
    }

    @Test
    fun buildWorkspacePaneBackStackBuildsCompactWideAndExpandedCodeStacks() {
        val compactStart = listEntry(WorkspacePane.Start)
        val compactDetail = detailEntry(WorkspacePane.Detail)
        val wideStart = listEntry(WorkspacePane.Start, wide = true)
        val wideDetail = detailEntry(WorkspacePane.Start, wide = true)

        assertEquals(
            listOf(compactStart, compactDetail),
            paneBackStack(WorkspacePane.Detail, previous = WorkspacePane.Start),
        )
        val hubDetail = paneBackStack(WorkspacePane.HubDetail, previous = WorkspacePane.Start)
        assertEquals(listOf(compactStart, detailEntry(WorkspacePane.HubDetail)), hubDetail)
        assertEquals(listOf("list", "detail"), hubDetail.map { it.contentKey })
        assertEquals(
            listOf(compactStart, detailEntry(WorkspacePane.HubDetail)),
            paneBackStack(WorkspacePane.HubDetail, previous = null),
        )
        assertEquals(
            listOf(compactStart, detailEntry(WorkspacePane.Preview)),
            paneBackStack(WorkspacePane.Preview, previous = null),
        )
        assertEquals(
            listOf(wideStart, wideDetail),
            paneBackStack(WorkspacePane.Start, listWidth = 320, previous = null),
        )
        assertEquals(
            listOf(wideStart),
            paneBackStack(
                WorkspacePane.Start,
                listWidth = 320,
                showDetail = false,
                previous = null,
            ),
        )
        assertEquals(
            listOf(wideStart, wideDetail, WorkspacePaneEntry.ExpandedCode("chat-1")),
            paneBackStack(
                WorkspacePane.ExpandedCode,
                listWidth = 320,
                previous = WorkspacePane.Start,
            ),
        )
        assertEquals(
            listOf(WorkspacePaneEntry.ExpandedCode("chat-1")),
            paneBackStack(WorkspacePane.ExpandedCode, listWidth = 320, previous = null),
        )
    }

    @Test
    fun sceneStrategyPairsWideListAndDetailAndDeclinesCompactAndExpandedCode() {
        val expandHost = WideDetailExpandHost()
        val wideStrategy = WorkspaceTwoPaneSceneStrategy(listWidth = 320, expandHost = expandHost)
        val compactStrategy =
            WorkspaceTwoPaneSceneStrategy(listWidth = null, expandHost = expandHost)
        val singlePane = SinglePaneSceneStrategy<WorkspacePaneEntry>()
        val scope = SceneStrategyScope<WorkspacePaneEntry>()

        val wideList = navEntry(listEntry(WorkspacePane.Start, wide = true, key = "c1"))
        val wideDetail = navEntry(detailEntry(WorkspacePane.Start, wide = true, key = "c1"))
        val expanded = navEntry(WorkspacePaneEntry.ExpandedCode("c1"))
        val compactList = navEntry(listEntry(WorkspacePane.Start, key = "c1"))
        val compactDetail = navEntry(detailEntry(WorkspacePane.Detail, key = "c1"))

        val twoPane =
            checkNotNull(
                with(wideStrategy) { scope.calculateScene(listOf(wideList, wideDetail)) }
                    as? WorkspaceTwoPaneScene,
            )
        assertEquals(WorkspacePane.Start, twoPane.key)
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
        val original = WorkspaceTarget.Chat("original")
        val peer = WorkspaceTarget.Chat("peer")
        val origin = directionMain(original, linkDepth = 16)
        assertDirectionPushPop(origin, directionMain(peer, linkDepth = 17), stackDriven = false)
        assertDirectionInPlace(origin, directionMain(peer, linkGeneration = 1))
        assertNull(
            workspaceDetailTransition(
                origin,
                directionMain(peer, linkGeneration = 1),
                WorkspacePageDirection.Pop,
            ),
        )
    }

    @Test
    fun peerSelectionAnchorAndComposerHandoffUpdateInPlace() {
        val original = WorkspaceTarget.Chat("original")
        val peer = WorkspaceTarget.Chat("peer")
        val origin = directionMain(original)
        assertDirectionInPlace(origin, directionMain(peer), directionMain(original, linkDepth = 1))
        assertNull(
            workspaceDetailTransition(
                origin,
                directionMain(original, linkDepth = 1),
                WorkspacePageDirection.Push,
            ),
        )
        val draft = directionMain(WorkspaceTarget.NewChat(null), composerKey = "draft")
        val confirmed = directionMain(original, composerKey = "draft")
        assertEquals(draft.key, confirmed.key)
        assertDirectionInPlace(draft, confirmed)
    }

    @Test
    fun aPreviewOfAnyKindRisesOnlyAgainstItsOpeningConversation() {
        val original = WorkspaceTarget.Chat("original")
        val peer = WorkspaceTarget.Chat("peer")
        val chat = directionMain(original)
        val preview = chat.inlineArtifact("https://files.example/report.pdf", stateKey = "preview")
        assertDirectionPushPop(chat, preview, WorkspacePageMotion.Preview)
        assertDirectionInPlace(preview, directionMain(peer))
        val catalog = chat.copy(page = WorkspaceDetailPage.Hub(HubDetailKind.Artifact))
        assertDirectionPushPop(catalog, directionMain(peer), WorkspacePageMotion.Standard)
    }

    private fun detailRoute(
        page: WorkspaceDetailPage,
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
        screen: WorkspaceScreen,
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
        pane: WorkspacePane,
        listWidth: Int? = null,
        showDetail: Boolean = true,
        previousPane: WorkspacePane? = WorkspacePane.Start,
    ) =
        buildWorkspacePaneBackStack(
            pane = pane,
            composerKey = "c1",
            listWidth = listWidth,
            showDetail = showDetail,
            previousPane = previousPane,
        )

    private fun detailStackForLinks(
        target: WorkspaceTarget.Chat,
        linkReturns: List<ConversationLinkReturn>,
        linkGeneration: Int = 0,
        resolveLinkPage: (ConversationLinkReturn) -> WorkspaceDetailPage? = {
            mainPage(WorkspaceTarget.Chat(it.threadId))
        },
    ): List<WorkspaceDetailRoute> {
        val mainRoute =
            detailRoute(
                mainPage(target),
                linkDepth = linkReturns.size,
                linkGeneration = linkGeneration,
            )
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
        val beforeKeys = before.map(WorkspaceDetailRoute::key)
        val afterKeys = after.map(WorkspaceDetailRoute::key)
        assertEquals(afterKeys.distinct().size, afterKeys.size)
        val pushDir = resolveStackDirection(beforeKeys, afterKeys)
        val popDir = resolveStackDirection(afterKeys, beforeKeys)
        assertEquals(WorkspacePageDirection.Push, pushDir)
        assertEquals(WorkspacePageDirection.Pop, popDir)
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Push, motion),
            workspaceDetailTransition(before.last(), after.last(), pushDir),
        )
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Pop, motion),
            workspaceDetailTransition(after.last(), before.last(), popDir),
        )
        assertEquals(before.last().key, after[after.lastIndex - 1].key)
    }

    private fun assertOuterPushPopRoundTrip(
        before: List<WorkspaceScreen>,
        after: List<WorkspaceScreen>,
    ) {
        val beforeKeys = before.map(WorkspaceScreen::key)
        val afterKeys = after.map(WorkspaceScreen::key)
        assertEquals(afterKeys.distinct().size, afterKeys.size)
        val pushDir = resolveStackDirection(beforeKeys, afterKeys)
        val popDir = resolveStackDirection(afterKeys, beforeKeys)
        assertEquals(WorkspacePageDirection.Push, pushDir)
        assertEquals(WorkspacePageDirection.Pop, popDir)
        assertEquals(before.last().key, after[after.lastIndex - 1].key)
    }

    private fun assertPanePushPopRoundTrip(
        before: List<WorkspacePaneEntry>,
        after: List<WorkspacePaneEntry>,
        motion: WorkspacePageMotion,
    ) {
        val beforeKeys = before.map(WorkspacePaneEntry::contentKey)
        val afterKeys = after.map(WorkspacePaneEntry::contentKey)
        val pushDir = resolveStackDirection(beforeKeys, afterKeys)
        val popDir = resolveStackDirection(afterKeys, beforeKeys)
        assertEquals(WorkspacePageDirection.Push, pushDir)
        assertEquals(WorkspacePageDirection.Pop, popDir)
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Push, motion),
            workspacePhoneTransition(before.last(), after.last(), pushDir),
        )
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Pop, motion),
            workspacePhoneTransition(after.last(), before.last(), popDir),
        )
        assertEquals(before.last().contentKey, after[after.lastIndex - 1].contentKey)
    }

    private fun listEntry(pane: WorkspacePane, wide: Boolean = false, key: String? = "chat-1") =
        WorkspacePaneEntry.List(pane, key, wide = wide)

    private fun detailEntry(
        pane: WorkspacePane,
        wide: Boolean = false,
        key: String? = "chat-1",
    ) = WorkspacePaneEntry.Detail(pane, key, wide = wide)

    private fun paneBackStack(
        pane: WorkspacePane,
        listWidth: Int? = null,
        showDetail: Boolean = true,
        previous: WorkspacePane? = null,
    ) =
        buildWorkspacePaneBackStack(
            listWidth = listWidth,
            pane = pane,
            showDetail = showDetail,
            composerKey = "chat-1",
            previousPane = previous,
        )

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
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Push, motion),
            workspaceDetailTransition(
                from,
                to,
                if (stackDriven) WorkspacePageDirection.Push else null,
            ),
        )
        assertEquals(
            WorkspacePageTransition(WorkspacePageDirection.Pop, motion),
            workspaceDetailTransition(
                to,
                from,
                if (stackDriven) WorkspacePageDirection.Pop else null,
            ),
        )
    }

    private fun assertDirectionInPlace(
        from: WorkspaceDetailRoute,
        vararg destinations: WorkspaceDetailRoute,
    ) {
        destinations.forEach { destination ->
            assertNull(
                "Expected in-place transition from $from to $destination",
                workspaceDetailTransition(from, destination, null),
            )
        }
    }

    private fun WorkspaceDetailRoute.inlineArtifact(
        link: String,
        stateKey: String = "chat-artifact-link:$link",
    ) =
        copy(
            page =
                WorkspaceDetailPage.InlineArtifact(
                    stateKey = stateKey,
                    link = link,
                ),
        )

    private fun directionMain(
        target: WorkspaceTarget,
        linkDepth: Int = 0,
        linkGeneration: Int = 0,
        composerKey: String? = target.toString(),
    ) =
        WorkspaceDetailRoute(
            WorkspaceDetailPage.Main(target, composerKey),
            linkDepth,
            linkGeneration,
        )
}
