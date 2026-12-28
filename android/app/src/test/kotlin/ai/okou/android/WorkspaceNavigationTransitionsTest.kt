package ai.okou.android

import ai.okou.android.MissingChatFallback as Fallback
import ai.okou.android.WorkspaceBackStep as BackStep
import ai.okou.android.artifacts.*
import ai.okou.android.chat.*
import ai.okou.android.chat.ConversationLinkSource as LinkSource
import ai.okou.android.connectors.*
import ai.okou.android.state.*
import ai.okou.android.state.SettingsDestination as Dest
import ai.okou.android.state.WorkflowsMode as Mode
import ai.okou.android.state.WorkflowsRoute as Route
import ai.okou.android.state.WorkspaceTarget as Target
import org.junit.Assert.*
import org.junit.Test

internal class WorkspaceNavigationTransitionsTest {
    @Test
    fun resolveWorkspaceBackStepRespectsFindAndSettingsHierarchy() {
        val chat = Target.Chat("chat-1")
        val actualValue =
            backStep(
                hasFind = true,
                depth = 2,
                recovery = WorkspaceNavigation(),
                target = chat,
                forYou = true,
                artifact = "chat-1",
                search = true,
                workflows = true,
            )
        assertEquals(BackStep.CloseFind, actualValue)
        val actual = backStep(hasFind = true, hasFindTarget = true, target = chat)
        assertEquals(BackStep.ReturnFindToResults, actual)
        fun check(
            next: Dest?,
            cur: Dest,
            direct: Boolean = false,
            find: Boolean = false,
            reset: Boolean = true,
            clear: Boolean = false,
        ) {
            val expected = BackStep.NavigateSettings(next, reset, clear)
            assertEquals(expected, backStep(cur, direct, find))
            val screen = WorkspaceScreen.Settings(cur, 2)
            val stack =
                testOuterStack(
                    screen,
                    wf = Route(Mode.Chat, "wf-1"),
                    wsDepth = 2,
                    direct = direct,
                    fromWf = true,
                )
            val preview =
                next?.let { WorkspaceScreen.Settings(it, 2) } ?: WorkspaceScreen.Workspace(2)
            assertEquals(preview, stack[stack.lastIndex - 1])
            assertEquals(WorkspacePageDirection.Pop, workspaceScreenDirection(screen, preview))
        }

        val detail = Dest.OpenSourceLicenseDetail
        check(Dest.OpenSourceLicenses, detail, direct = true, find = true, reset = false)
        check(Dest.DeveloperOptions, Dest.FeatureSwitches, direct = true)
        check(null, Dest.Overview, clear = true)
        check(Dest.Overview, Dest.ModelAccounts)
        check(null, Dest.ModelAccounts, direct = true)
        check(Dest.CreditBalance, Dest.MemberCreditBalances, direct = true, reset = false)
        check(null, Dest.CreditBalance, direct = true)
        check(Dest.Overview, Dest.CreditBalance)
        check(Dest.Overview, Dest.CreditUsage)
    }

    @Test
    fun dismissingInstructionsKeepsTheOverviewEntry() {
        val instructions = WorkspaceScreen.Settings(Dest.Instructions, 2)
        assertEquals("settings-Overview", instructions.key)
        assertEquals(3, instructions.depth)
        assertEquals(
            listOf(WorkspaceScreen.Workspace(2), instructions),
            testOuterStack(instructions, wsDepth = 2),
        )
        assertEquals(
            BackStep.NavigateSettings(Dest.Overview, true, false),
            backStep(Dest.Instructions),
        )
    }

    @Test
    fun resolveWorkspaceBackStepRespectsWorkspaceReturnPriority() {
        val origin = WorkspaceNavigation(target = Target.Chat("origin"))
        val chat = Target.Chat("chat-1")
        fun check(
            expected: BackStep,
            depth: Int = 0,
            recovery: WorkspaceNavigation? = null,
            target: Target = chat,
            forYou: Boolean = false,
            artifact: String? = "chat-a",
            search: Boolean = true,
            workflows: Boolean = true,
        ) =
            assertEquals(
                expected,
                backStep(
                    depth = depth,
                    recovery = recovery,
                    target = target,
                    forYou = forYou,
                    artifact = artifact,
                    search = search,
                    workflows = workflows,
                ),
            )

        check(BackStep.ReturnFromLink(3), 3, origin, Target.NewChat(null), true)
        check(BackStep.ReturnFromRecoveryNewChat(origin), 0, origin, Target.NewChat("proj-1"), true)
        check(BackStep.ReturnToForYou, 0, origin, chat, true)
        check(BackStep.ExitForYouToList, target = Target.ForYou)
        check(BackStep.ReturnFromArtifactSource, artifact = "chat-1")
        check(BackStep.CloseSearch, artifact = null)
        check(
            BackStep.ReturnToWorkflows,
            target = Target.NewChat(null),
            artifact = null,
            search = false,
        )
        check(BackStep.ReturnToList, artifact = null, search = false, workflows = false)
    }

    @Test
    fun backAfterLinkEvictionRestoresOnlyRetainedChatsAndResetsDepth() {
        val a = linkReturn("chat-a")
        val b = linkReturn("chat-b")
        val c = linkReturn("chat-c")
        val first = pushLinkReturn(emptyList(), 0, a, 2)
        assertEquals(LinkReturnPushResult(listOf(a), emptyList(), 1), first)
        val second = pushLinkReturn(first.kept, first.nextDepth, b, 2)
        assertEquals(LinkReturnPushResult(listOf(a, b), emptyList(), 2), second)
        val third = pushLinkReturn(second.kept, second.nextDepth, c, 2)
        assertEquals(LinkReturnPushResult(listOf(b, c), listOf(a), 3), third)

        val current = WorkspaceNavigation(target = Target.Chat("chat-d"))
        val previous = popLinkReturn(third.kept, third.nextDepth, current)
        assertEquals(c.navigation, previous.nextNavigation)
        assertEquals(2, previous.nextDepth)
        val last = popLinkReturn(previous.remaining, previous.nextDepth, previous.nextNavigation)
        assertEquals(b.navigation, last.nextNavigation)
        assertTrue(last.remaining.isEmpty())
        assertEquals(0, last.nextDepth)
    }

    @Test
    fun popLinkReturnRestoresOpenBeforeLinkSearchAndSourcePosition() {
        val first = linkReturn("chat-a", SearchRoute.Open)
        val second = linkReturn("chat-b", SearchRoute.ReturnOnBack)
        val nav =
            WorkspaceNavigation(
                target = Target.Chat("chat-c"),
                settings = Dest.Account,
                settingsReturnDirectly = true,
                search = SearchRoute.OpenBeforeLink,
            )

        val popped = popLinkReturn(listOf(first, second), 5, nav)
        assertEquals(second, popped.source)
        assertEquals(listOf(first), popped.remaining)
        assertEquals(4, popped.nextDepth)
        val expected =
            WorkspaceNavigation(
                target = Target.Chat("chat-b"),
                settings = Dest.Account,
                settingsReturnDirectly = true,
                search = SearchRoute.ReturnOnBack,
            )
        assertEquals(expected, popped.nextNavigation)
        assertNull(popped.restorePosition?.destination)
        assertEquals(second.source, popped.restorePosition?.source)
        assertEquals(second.source.key, popped.restoreFocusKey)
        assertNull(popped.fallbackArtifactId)

        val last = popLinkReturn(listOf(first), 1, nav.copy(search = SearchRoute.Closed))
        assertEquals(emptyList<ConversationLinkReturn>(), last.remaining)
        assertEquals(0, last.nextDepth)
        assertEquals(SearchRoute.Closed, last.nextNavigation.search)
    }

    @Test
    fun popLinkReturnFromPreviewSuppressesFocusAndResolvesFallbackArtifact() {
        val visit =
            ArtifactPreviewVisit(
                "chat-a",
                listOf(
                    ArtifactPreviewEntry("artifact://one", "one"),
                    ArtifactPreviewEntry("artifact://two", "two"),
                ),
                1,
            )
        val fromVisit =
            linkReturn("chat-a", key = "link-1", art = "artifact://fallback", preview = visit)
        fun check(entry: ConversationLinkReturn, expectedFallback: String) {
            val popped = popLinkReturn(listOf(entry), 1, WorkspaceNavigation())
            assertAllNull(popped.restorePosition, popped.restoreFocusKey)
            assertEquals(expectedFallback, popped.fallbackArtifactId)
        }
        check(fromVisit, "artifact://two")
        check(fromVisit.copy(preview = null), "artifact://fallback")
    }

    @Test
    fun collectRetiredLinkPageKeysSkipsStillReferencedResourcesAndArtifacts() {
        val shared = linkReturn("chat-a", key = "k1", res = "chat-a", art = "artifact://shared")
        val unique = linkReturn("chat-b", key = "k2", res = "chat-b", art = "artifact://unique")
        val remaining =
            listOf(linkReturn("chat-a", key = "k3", target = Target.List, res = "chat-a"))
        val actual =
            collectRetiredLinkPageKeys(
                listOf(shared, unique),
                WorkspaceNavigation(chatArtifactLink = "artifact://shared"),
                remaining,
            )
        val expected =
            RetiredLinkPageKeys(
                listOf("chat-b"),
                listOf(checkNotNull(unique.navigation.inlineArtifactPageKey())),
            )
        assertEquals(expected, actual)
    }

    @Test
    fun resolveUnavailableTriggerLinkRequiresConfirmedChatAndTriggerFocusKey() {
        val entry = linkReturn("origin", key = "trigger_source_msg-9")
        val dest = ConversationFindTarget("run-4", null, isRun = true)
        fun resolve(
            source: ConversationLinkReturn = entry,
            d: ConversationFindTarget? = dest,
            target: Target = Target.Chat("chat-target"),
            confirmed: Boolean = true,
        ) = resolveUnavailableTriggerLink(source, d, target, confirmed)

        val expected =
            ConversationLink.Chat("chat-target", MessageLinkAnchor("run-4", isRun = true))
        assertEquals(expected, resolve())
        assertNull(resolve(confirmed = false))
        assertNull(resolve(source = entry.copy(source = LinkSource("link-1", null))))
        assertNull(resolve(d = null))
        assertNull(resolve(target = Target.List))
    }

    @Test
    fun resolveMissingChatAndDeleteActiveChatFallbacksFollowPriority() {
        fun checkMissing(
            expected: Fallback,
            art: String? = null,
            linked: Boolean,
            wf: Boolean,
            forYou: String = "c1",
        ) = assertEquals(expected, resolveMissingChatFallback("c1", art, linked, wf, forYou))
        checkMissing(Fallback.ReturnFromArtifactSource, art = "c1", linked = true, wf = true)
        checkMissing(Fallback.ReturnFromUnavailableLink, linked = true, wf = true)
        checkMissing(Fallback.ReturnToWorkflows, linked = false, wf = true)
        checkMissing(Fallback.ReturnToForYou, linked = false, wf = false)
        checkMissing(Fallback.ReturnToListWithError, linked = false, wf = false, forYou = "other")

        fun checkDelete(
            expected: DeleteActiveChatFallback?,
            active: String = "c1",
            art: String? = null,
            wf: Boolean,
        ) = assertEquals(expected, resolveDeleteActiveChatFallback("c1", active, art, wf))
        checkDelete(null, active = "c2", art = "c1", wf = true)
        checkDelete(DeleteActiveChatFallback.ReturnFromArtifactSource, art = "c1", wf = true)
        checkDelete(DeleteActiveChatFallback.ReturnToWorkflows, wf = true)
        checkDelete(DeleteActiveChatFallback.ReturnToList, wf = false)
    }

    @Test
    fun opensWorkflowDirectlyAndIsWorkflowDestinationOpen() {
        val hub = Route(Mode.Directory, "wf-1")
        assertTrue(opensWorkflowDirectly(hub, false))
        assertFalse(opensWorkflowDirectly(hub, true))
        assertTrue(opensWorkflowDirectly(hub.copy(triggerSource = LinkSource("k", null)), true))
        assertTrue(opensWorkflowDirectly(hub.copy(sourceReturnRow = "row-1"), true))
        assertFalse(opensWorkflowDirectly(Route(Mode.Chat, "wf-1"), false))

        fun isOpen(
            route: Route = hub,
            directConn: Boolean = false,
            type: WorkspaceSearchType = WorkspaceSearchType.All,
        ) =
            isWorkflowDestinationOpen(
                route,
                showingDirectConnector = directConn,
                searchActive = true,
                searchType = type,
                searchOpen = true,
            )

        assertFalse(isOpen(directConn = true, type = WorkspaceSearchType.Workflows))
        assertTrue(isOpen(route = Route(), type = WorkspaceSearchType.Workflows))
        assertTrue(isOpen())
    }

    @Test
    fun workflowReturnRouteCollapsesCreateDraftOnPhoneButPreservesWideAndUse() {
        val createDraft = WorkflowDraftAction.Create
        val route = Route(Mode.Chat, "wf-1", WorkflowTab.Automations, draftReturn = createDraft)
        val expected =
            Route(Mode.Directory, null, WorkflowTab.Instructions, draftReturn = createDraft)
        assertEquals(expected, workflowReturnRoute(route, false))
        val wide = workflowReturnRoute(route, true)
        assertEquals("wf-1", wide.id)
        assertEquals(WorkflowTab.Automations, wide.tab)
        val updatedRoute = route.copy(draftReturn = WorkflowDraftAction.Use)
        val use = workflowReturnRoute(updatedRoute, false)
        assertEquals("wf-1", use.id)
        assertEquals(WorkflowTab.Automations, use.tab)
        assertEquals(WorkflowDraftAction.Use, use.draftReturn)
    }

    @Test
    fun buildOpenWorkflowTransitionPushesReturnsForTriggeredChatAndCapsStack() {
        val originA = WorkspaceNavigation(target = Target.Chat("chat-a"))
        val routeA = Route(Mode.Chat, "wf-a")
        val existing = listOf(WorkflowChatReturn(WorkspaceNavigation(), Route(id = "wf-0")))
        val trigger = LinkSource("trigger_source_m1", null)
        val navB = WorkspaceNavigation(target = Target.Chat("chat-b"))
        val routeB = Route(Mode.Directory, "wf-b", WorkflowTab.Automations, triggerSource = trigger)

        val retA = WorkflowChatReturn(originA, routeA)
        assertEquals(
            OpenWorkflowTransition(listOf(retA), 2, navB, routeB, "wf-a"),
            buildOpenWorkflowTransition(
                routeA,
                originA,
                navB,
                existing,
                1,
                "wf-b",
                WorkflowTab.Automations,
                triggerSource = trigger,
                limit = 1,
            ),
        )
        val dirA = Route(Mode.Directory, "wf-a")
        assertEquals(
            OpenWorkflowTransition(emptyList(), 0, originA, dirA, null),
            buildOpenWorkflowTransition(routeA, originA, originA, existing, 2, "wf-a"),
        )
    }

    @Test
    fun buildCloseWorkflowTransitionRestoresPreviousReturnOrClearsOnNonRestore() {
        val prevOrigin = WorkspaceNavigation(target = Target.Chat("chat-prev"))
        val prevRoute = Route(Mode.Chat, "wf-prev")
        val trigger = LinkSource("trigger_source_m2", null)
        val curRoute =
            Route(Mode.Directory, "wf-cur", sourceReturnRow = "res-row-1", triggerSource = trigger)
        fun close(restore: Boolean) =
            buildCloseWorkflowTransition(
                curRoute,
                WorkspaceNavigation(),
                WorkspaceNavigation(chatResourcesId = "chat-prev"),
                listOf(WorkflowChatReturn(prevOrigin, prevRoute)),
                2,
                restore,
            )

        val restored = close(true)
        assertEquals(prevOrigin, restored.nextOrigin)
        assertEquals(prevRoute, restored.nextRoute)
        assertEquals(emptyList<WorkflowChatReturn>(), restored.nextReturns)
        assertEquals(0, restored.nextReturnDepth)
        assertNull(restored.restoreLinkPosition?.destination)
        assertEquals(trigger, restored.restoreLinkPosition?.source)
        assertEquals("res-row-1", restored.restoreLinkFocusKey)
        assertEquals("wf-cur", restored.evictClosedId)
        assertFalse(restored.finishArtifactSource)

        val discarded = close(false)
        assertEquals(Route(), discarded.nextRoute)
        assertEquals(emptyList<WorkflowChatReturn>(), discarded.nextReturns)
        assertEquals(0, discarded.nextReturnDepth)
        assertAllNull(discarded.restoreLinkPosition, discarded.restoreLinkFocusKey)
        assertTrue(discarded.finishArtifactSource)
    }

    @Test
    fun dismissOverlaysNavigationAndDeepLinkOriginComposerKey() {
        val dirty =
            WorkspaceNavigation(
                target = Target.Chat("chat-1"),
                settings = Dest.Account,
                settingsReturnDirectly = true,
                search = SearchRoute.Open,
                artifacts = ArtifactsDestination(sourceId = "chat-1"),
                chatResourcesId = "chat-1",
                chatArtifactLink = "artifact://doc",
                chatArtifactFocusKey = "link/1",
                forYouReturnThread = "chat-1",
            )
        val expected = WorkspaceNavigation(target = Target.Chat("chat-1"))
        assertEquals(expected, dismissOverlaysNavigation(dirty))
        assertEquals("thread:c1", resolveDeepLinkOriginComposerKey(Target.Chat("c1"), false))
        val expectedValue = ComposerTarget(projectId = "p1").key
        assertEquals(expectedValue, resolveDeepLinkOriginComposerKey(Target.NewChat("p1"), false))
        assertEquals(ComposerTarget().key, resolveDeepLinkOriginComposerKey(Target.List, true))
        assertNull(resolveDeepLinkOriginComposerKey(Target.List, false))
        assertEquals(listOf("b", "a"), appendDismissedComposerOption(listOf("a", "b"), "a", 3))
        assertEquals(listOf("b", "c"), appendDismissedComposerOption(listOf("a", "b"), "c", 2))
        assertEquals(listOf("a"), appendDismissedComposerOption(listOf("a"), null, 2))
    }

    @Test
    fun searchRouteTransitionsOnConversationOpenNewChatAndReturn() {
        assertEquals(SearchRoute.Open, returnSearchRoute(SearchRoute.Open, true))
        assertEquals(SearchRoute.Open, returnSearchRoute(SearchRoute.OpenBeforeLink, true))
        assertEquals(SearchRoute.Open, returnSearchRoute(SearchRoute.ReturnOnBack, false))
        assertEquals(SearchRoute.Closed, returnSearchRoute(SearchRoute.ReturnOnBack, true))
        assertEquals(SearchRoute.Closed, returnSearchRoute(SearchRoute.Closed, false))

        fun conv(fromSearch: Boolean = false, fromLink: Boolean = false, wide: Boolean) =
            resolveConversationSearchRoute(
                SearchRoute.Open,
                fromSearch = fromSearch,
                fromLink = fromLink,
                leavingArtifactSource = false,
                wide = wide,
            )

        assertEquals(SearchRoute.OpenBeforeLink, conv(fromLink = true, wide = true))
        assertEquals(SearchRoute.ReturnOnBack, conv(fromSearch = true, wide = false))
        assertEquals(SearchRoute.Closed, conv(fromSearch = true, wide = true))
        assertEquals(SearchRoute.Open, resolveStartNewChatSearchRoute(SearchRoute.Open, false))
        assertEquals(SearchRoute.Closed, resolveStartNewChatSearchRoute(SearchRoute.Open, true))
        val reset =
            shouldResetSearchOnExit(
                SearchRoute.Open,
                SearchRoute.Closed,
                Mode.Chat,
                workflowOriginSearchOpen = true,
                chatFromWorkflows = true,
            )
        assertFalse(reset)
        assertTrue(
            shouldResetSearchOnExit(
                SearchRoute.Closed,
                SearchRoute.Closed,
                Mode.Closed,
                workflowOriginSearchOpen = false,
                chatFromWorkflows = true,
            ),
        )
    }

    @Test
    fun wideSearchShowsTheDirectoryPaneUntilAResultIsSelected() {
        fun pane(
            type: WorkspaceSearchType,
            selected: HubDetailKind? = null,
            open: Boolean = true,
            wide: Boolean = true,
        ) = resolveActiveHubDetailKind(selected, open, wide, type)

        assertNull(pane(WorkspaceSearchType.All))
        assertNull(pane(WorkspaceSearchType.Chats))
        assertNull(pane(WorkspaceSearchType.Messages))
        assertEquals(HubDetailKind.Workflow, pane(WorkspaceSearchType.Workflows))
        assertEquals(HubDetailKind.Artifact, pane(WorkspaceSearchType.Artifacts))
        assertEquals(HubDetailKind.Connector, pane(WorkspaceSearchType.Connectors))
        assertEquals(HubDetailKind.Computer, pane(WorkspaceSearchType.Computers))
        assertNull(pane(WorkspaceSearchType.Computers, wide = false))
        assertNull(pane(WorkspaceSearchType.Workflows, open = false))
        assertEquals(
            HubDetailKind.Artifact,
            pane(WorkspaceSearchType.All, HubDetailKind.Artifact, wide = false),
        )
        assertEquals(
            HubDetailKind.Connector,
            pane(WorkspaceSearchType.Workflows, HubDetailKind.Connector),
        )
    }

    @Test
    fun computeWorkspaceHubVisibilityDerivesSearchHubAndDirectStates() {
        val dir = ConnectorDirectoryState(ConnectorTarget.Builtin("github"), category = "dev")
        fun vis(
            nav: WorkspaceNavigation = WorkspaceNavigation(search = SearchRoute.Open),
            wf: Route = Route(),
            art: String? = null,
            directory: ConnectorDirectoryState = dir,
            type: WorkspaceSearchType = WorkspaceSearchType.Connectors,
            kw: String = "",
            direct: Boolean = false,
            slug: String? = null,
            wide: Boolean = false,
            creatingCustom: Boolean = false,
            pendingCreated: ConnectorTarget? = null,
        ) =
            computeWorkspaceHubVisibility(
                navigation = nav,
                workflowRoute = wf,
                artifactSelectedId = art,
                connectorDirectory = directory,
                activeHubSearchType = type,
                activeHubSearchKeyword = kw,
                showingDirectConnector = direct,
                directConnectorSlug = slug,
                wide = wide,
                hasWorkflows = true,
                hasArtifacts = true,
                hasConnectors = true,
                hasListOwner = true,
                hubCreatingCustomConnector = creatingCustom,
                pendingCreatedCustomConnector = pendingCreated,
            )

        val hub = vis(kw = "git")
        assertAllTrue(hub.workspaceActive, hub.workspaceSearchOpen, hub.searchActive)
        assertEquals(ConnectorTarget.Builtin("github"), hub.hubSelectedConnectorTarget)
        assertEquals(HubDetailKind.Connector, hub.selectedHubDetail)
        assertEquals(HubDetailKind.Connector, hub.activeHubDetailKind)
        assertAllTrue(hub.phoneHubDetailVisible, hub.connectorsOpen)
        assertFalse(hub.connectorDirectoryVisible)
        assertEquals(ConnectorBrowseFilter.of("git", "dev"), hub.connectorBrowseFilter)

        val artifacts = ArtifactsDestination(sourceId = "chat-1")
        val direct =
            vis(
                WorkspaceNavigation(search = SearchRoute.Open, artifacts = artifacts),
                Route(Mode.Directory, "wf-1"),
                art = "art-1",
                type = WorkspaceSearchType.All,
                kw = "query",
                direct = true,
                slug = "slack",
                wide = true,
            )
        assertTrue(direct.showingDirectConnector)
        assertAllFalse(direct.showingDirectWorkflow, direct.workspaceActive)
        assertFalse(direct.workspaceSearchOpen)
        assertTrue(direct.connectorsOpen)
        assertEquals(ConnectorTarget.Builtin("slack"), direct.selectedConnector)

        val customDir = ConnectorDirectoryState(scope = ConnectorDirectoryScope.Custom)
        val creating = vis(directory = customDir, creatingCustom = true)
        assertTrue(creating.hubCreatingCustomConnector)
        assertEquals(HubDetailKind.Connector, creating.selectedHubDetail)
        assertAllTrue(creating.phoneHubDetailVisible, creating.connectorsOpen)
        assertFalse(creating.connectorDirectoryVisible)

        val pendingTarget = ConnectorTarget.Custom("60000000-0000-4000-8000-000000000001")
        val handoff = vis(directory = customDir, pendingCreated = pendingTarget)
        assertEquals(pendingTarget, handoff.hubSelectedConnectorTarget)
        assertEquals(pendingTarget, handoff.selectedConnector)
        assertEquals(HubDetailKind.Connector, handoff.selectedHubDetail)
        assertTrue(handoff.phoneHubDetailVisible)
    }

    private fun backStep(
        settings: Dest? = null,
        direct: Boolean = false,
        hasFind: Boolean = false,
        hasFindTarget: Boolean = false,
        depth: Int = 0,
        recovery: WorkspaceNavigation? = null,
        target: Target = Target.List,
        forYou: Boolean = false,
        artifact: String? = null,
        search: Boolean = false,
        workflows: Boolean = false,
    ) =
        resolveWorkspaceBackStep(
            settings = settings,
            settingsReturnDirectly = direct,
            hasFind = hasFind,
            hasFindTarget = hasFindTarget,
            linkReturnDepth = depth,
            recoveryNewChatOrigin = recovery,
            target = target,
            returnsToForYou = forYou,
            artifactSource = artifact,
            searchOpen = search,
            chatFromWorkflows = workflows,
        )

    private fun linkReturn(
        threadId: String,
        search: SearchRoute = SearchRoute.Closed,
        key: String = "key-$threadId",
        target: Target = Target.Chat(threadId),
        res: String? = null,
        art: String? = null,
        preview: ArtifactPreviewVisit? = null,
    ) =
        ConversationLinkReturn(
            WorkspaceNavigation(
                target = target,
                search = search,
                chatResourcesId = res,
                chatArtifactLink = art,
            ),
            threadId,
            LinkSource(key, null),
            preview != null,
            preview,
        )
}
