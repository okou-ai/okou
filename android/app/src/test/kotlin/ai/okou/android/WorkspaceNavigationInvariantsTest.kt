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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

        val stepChat = buildDetailBackStack(baseMain.page, baseMain, baseMain, emptyList())
        val stepFind = buildDetailBackStack(findRoute.page, findRoute, baseMain, emptyList())
        val stepMatch =
            buildDetailBackStack(
                detailPage = findMatchMain.page,
                detailRoute = findMatchMain,
                mainRoute = baseMain,
                baseDetailAncestors = emptyList(),
                findRoute = findRoute,
                findMatchMainRoute = findMatchMain,
            )
        val stepMatchResources =
            buildDetailBackStack(
                detailPage = resourcesRoute.page,
                detailRoute = resourcesRoute,
                mainRoute = baseMain,
                baseDetailAncestors = emptyList(),
                findRoute = findRoute,
                findMatchMainRoute = findMatchMain,
            )
        val stepMatchCode =
            buildDetailBackStack(
                detailPage = codeRoute.page,
                detailRoute = codeRoute,
                mainRoute = baseMain,
                baseDetailAncestors = emptyList(),
                findRoute = findRoute,
                findMatchMainRoute = findMatchMain,
            )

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
                    ownerKey = baseMain.key,
                    link = "art-1",
                    threadId = chatA.id,
                ),
            )
        val source = ConversationLinkSource("source-1", null)

        val stepChat = buildDetailBackStack(baseMain.page, baseMain, baseMain, emptyList())
        val stepResources = buildDetailBackStack(resources.page, resources, baseMain, emptyList())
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

        val stepInline = buildDetailBackStack(inline.page, inline, baseMain, emptyList())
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
        assertDetailPushPopRoundTrip(stepChat, stepInline)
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
        val chatFromForYou = detailRoute(mainPage(chatA), origin = WorkspaceDetailOrigin.ForYou)
        val recoveryFromForYou =
            detailRoute(mainPage(newChat), origin = WorkspaceDetailOrigin.Recovery(chatA))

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
        val chatFromHub = detailRoute(mainPage(chatA), origin = WorkspaceDetailOrigin.HubArtifact)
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
            buildOuterBackStack(
                screen = screen,
                workflowRoute = workflowRoute,
                workflowOriginSearchOpen = false,
                searchOpen = false,
                workflowDepth = 1,
                workspaceDepth = 2,
                settingsReturnDirectly = direct,
                chatFromWorkflows = true,
                wide = false,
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

        val stepRoot =
            buildOuterBackStack(
                screen = rootWorkspace,
                workflowRoute = workflowDir,
                workflowOriginSearchOpen = false,
                searchOpen = false,
                workflowDepth = 1,
                workspaceDepth = 0,
                settingsReturnDirectly = false,
                chatFromWorkflows = false,
                wide = false,
            )
        val stepWorkflow =
            buildOuterBackStack(
                screen = directWorkflow,
                workflowRoute = workflowDir,
                workflowOriginSearchOpen = false,
                searchOpen = false,
                workflowDepth = 1,
                workspaceDepth = 0,
                settingsReturnDirectly = false,
                chatFromWorkflows = false,
                wide = false,
            )
        val stepWorkflowChat =
            buildOuterBackStack(
                screen = wfChatWorkspace,
                workflowRoute = workflowChat,
                workflowOriginSearchOpen = false,
                searchOpen = false,
                workflowDepth = 1,
                workspaceDepth = 2,
                settingsReturnDirectly = false,
                chatFromWorkflows = true,
                wide = false,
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
        val compactStart =
            buildWorkspacePaneBackStack(
                pane = WorkspacePane.Start,
                composerKey = "c1",
                listWidth = null,
                showDetail = false,
                previousPane = null,
            )
        val compactDetail =
            buildWorkspacePaneBackStack(
                pane = WorkspacePane.Detail,
                composerKey = "c1",
                listWidth = null,
                showDetail = true,
                previousPane = WorkspacePane.Start,
            )
        val compactImage =
            buildWorkspacePaneBackStack(
                pane = WorkspacePane.ImagePreview,
                composerKey = "c1",
                listWidth = null,
                showDetail = true,
                previousPane = WorkspacePane.Start,
            )
        val compactHubDetail =
            buildWorkspacePaneBackStack(
                pane = WorkspacePane.HubDetail,
                composerKey = "c1",
                listWidth = null,
                showDetail = true,
                previousPane = WorkspacePane.Start,
            )

        assertPanePushPopRoundTrip(compactStart, compactDetail, WorkspacePageMotion.Standard)
        assertPanePushPopRoundTrip(compactStart, compactHubDetail, WorkspacePageMotion.Standard)
        assertPanePushPopRoundTrip(compactStart, compactImage, WorkspacePageMotion.ImageViewer)

        val wideBase =
            buildWorkspacePaneBackStack(
                pane = WorkspacePane.Start,
                composerKey = "c1",
                listWidth = 320,
                showDetail = true,
                previousPane = null,
            )
        val wideExpanded =
            buildWorkspacePaneBackStack(
                pane = WorkspacePane.ExpandedCode,
                composerKey = "c1",
                listWidth = 320,
                showDetail = true,
                previousPane = WorkspacePane.Start,
            )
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

    private fun detailRoute(
        page: WorkspaceDetailPage,
        linkDepth: Int = 0,
        linkGeneration: Int = 0,
        origin: WorkspaceDetailOrigin? = null,
    ) = WorkspaceDetailRoute(page, linkDepth, linkGeneration, origin)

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
        return buildDetailBackStack(mainRoute.page, mainRoute, mainRoute, ancestors)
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
        return buildDetailBackStack(route.page, route, route, ancestors)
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
}
