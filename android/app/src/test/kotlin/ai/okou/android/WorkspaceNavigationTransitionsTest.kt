package ai.okou.android

import ai.okou.android.artifacts.ArtifactPreviewEntry
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ConversationFindTarget
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.ConversationLinkSource
import ai.okou.android.chat.MessageLinkAnchor
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.connectors.ConnectorBrowseFilter
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.state.ArtifactsDestination
import ai.okou.android.state.ConnectorDirectoryScope
import ai.okou.android.state.ConnectorDirectoryState
import ai.okou.android.state.ConversationLinkReturn
import ai.okou.android.state.SearchRoute
import ai.okou.android.state.SettingsDestination
import ai.okou.android.state.WorkflowChatReturn
import ai.okou.android.state.WorkflowDraftAction
import ai.okou.android.state.WorkflowDraftReturn
import ai.okou.android.state.WorkflowTab
import ai.okou.android.state.WorkflowsMode
import ai.okou.android.state.WorkflowsRoute
import ai.okou.android.state.WorkspaceNavigation
import ai.okou.android.state.WorkspaceTarget
import ai.okou.android.state.inlineArtifactPageKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class WorkspaceNavigationTransitionsTest {
    @Test
    fun resolveWorkspaceBackStepRespectsFindAndSettingsHierarchy() {
        val chat = WorkspaceTarget.Chat("chat-1")
        assertEquals(
            WorkspaceBackStep.CloseFind,
            backStep(
                hasFind = true,
                depth = 2,
                recovery = WorkspaceNavigation(),
                target = chat,
                forYou = true,
                artifact = "chat-1",
                search = true,
                workflows = true,
            ),
        )
        assertEquals(
            WorkspaceBackStep.ReturnFindToResults,
            backStep(hasFind = true, hasFindTarget = true, target = chat),
        )
        fun check(
            next: SettingsDestination?,
            cur: SettingsDestination,
            direct: Boolean = false,
            find: Boolean = false,
            reset: Boolean = true,
            clear: Boolean = false,
        ) =
            assertEquals(
                WorkspaceBackStep.NavigateSettings(next, reset, clear),
                backStep(cur, direct, find),
            )

        check(
            SettingsDestination.OpenSourceLicenses,
            SettingsDestination.OpenSourceLicenseDetail,
            direct = true,
            find = true,
            reset = false,
        )
        check(
            SettingsDestination.DeveloperOptions,
            SettingsDestination.FeatureSwitches,
            direct = true,
        )
        check(null, SettingsDestination.Overview, clear = true)
        check(SettingsDestination.Overview, SettingsDestination.ModelAccounts)
        check(null, SettingsDestination.ModelAccounts, direct = true)
        assertEquals(
            WorkspaceBackStep.NavigateSettings(
                next = SettingsDestination.CreditBalance,
                resetReturnDirectly = false,
                clearModelAccountsFailure = false,
                resetCreditUsageFromBalance = false,
            ),
            resolveWorkspaceBackStep(
                settings = SettingsDestination.MemberCreditBalances,
                settingsReturnDirectly = true,
                hasFind = false,
                hasFindTarget = false,
                linkReturnDepth = 0,
                recoveryNewChatOrigin = null,
                target = chat,
                returnsToForYou = false,
                artifactSource = null,
                searchOpen = false,
                chatFromWorkflows = false,
            ),
        )
        assertEquals(
            WorkspaceBackStep.NavigateSettings(
                next = SettingsDestination.CreditBalance,
                resetReturnDirectly = false,
                clearModelAccountsFailure = false,
                resetCreditUsageFromBalance = true,
            ),
            resolveWorkspaceBackStep(
                settings = SettingsDestination.CreditUsage,
                settingsReturnDirectly = true,
                hasFind = false,
                hasFindTarget = false,
                linkReturnDepth = 0,
                recoveryNewChatOrigin = null,
                target = chat,
                returnsToForYou = false,
                artifactSource = null,
                searchOpen = false,
                chatFromWorkflows = false,
                creditUsageFromBalance = true,
            ),
        )
        check(SettingsDestination.Overview, SettingsDestination.CreditUsage)
    }

    @Test
    fun resolveWorkspaceBackStepRespectsWorkspaceReturnPriority() {
        val origin = WorkspaceNavigation(target = WorkspaceTarget.Chat("origin"))
        val chat = WorkspaceTarget.Chat("chat-1")
        fun check(
            expected: WorkspaceBackStep,
            depth: Int = 0,
            recovery: WorkspaceNavigation? = null,
            target: WorkspaceTarget = chat,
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

        check(WorkspaceBackStep.ReturnFromLink(3), 3, origin, WorkspaceTarget.NewChat(null), true)
        check(
            WorkspaceBackStep.ReturnFromRecoveryNewChat(origin),
            0,
            origin,
            WorkspaceTarget.NewChat("proj-1"),
            true,
        )
        check(WorkspaceBackStep.ReturnToForYou, 0, origin, chat, true)
        check(WorkspaceBackStep.ExitForYouToList, target = WorkspaceTarget.ForYou)
        check(WorkspaceBackStep.ReturnFromArtifactSource, artifact = "chat-1")
        check(WorkspaceBackStep.CloseSearch, artifact = null)
        check(
            WorkspaceBackStep.ReturnToWorkflows,
            target = WorkspaceTarget.NewChat(null),
            artifact = null,
            search = false,
        )
        check(WorkspaceBackStep.ReturnToList, artifact = null, search = false, workflows = false)
    }

    @Test
    fun pushLinkReturnCapsAtLimitAndReportsRetiredEntries() {
        val e = (1..4).map { linkReturn("chat-$it") }
        val first = pushLinkReturn(emptyList(), 0, e[0], 2)
        assertEquals(LinkReturnPushResult(listOf(e[0]), emptyList(), 1), first)
        val second = pushLinkReturn(first.kept, first.nextDepth, e[1], 2)
        assertEquals(LinkReturnPushResult(listOf(e[0], e[1]), emptyList(), 2), second)
        val third = pushLinkReturn(second.kept, second.nextDepth, e[2], 2)
        assertEquals(LinkReturnPushResult(listOf(e[1], e[2]), listOf(e[0]), 3), third)
    }

    @Test
    fun popLinkReturnRestoresOpenBeforeLinkSearchAndSourcePosition() {
        val first = linkReturn("chat-a", SearchRoute.Open)
        val second = linkReturn("chat-b", SearchRoute.ReturnOnBack)
        val nav =
            WorkspaceNavigation(
                target = WorkspaceTarget.Chat("chat-c"),
                settings = SettingsDestination.Account,
                settingsReturnDirectly = true,
                search = SearchRoute.OpenBeforeLink,
            )

        val popped = popLinkReturn(listOf(first, second), 5, nav)
        assertEquals(second, popped.source)
        assertEquals(listOf(first), popped.remaining)
        assertEquals(4, popped.nextDepth)
        assertEquals(
            WorkspaceNavigation(
                target = WorkspaceTarget.Chat("chat-b"),
                settings = SettingsDestination.Account,
                settingsReturnDirectly = true,
                search = SearchRoute.ReturnOnBack,
            ),
            popped.nextNavigation,
        )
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
            linkReturn(
                "chat-a",
                sourceKey = "link-1",
                artifact = "artifact://fallback",
                fromPreview = true,
                preview = visit,
            )
        fun check(entry: ConversationLinkReturn, expectedFallback: String) {
            val popped = popLinkReturn(listOf(entry), 1, WorkspaceNavigation())
            assertNull(popped.restorePosition)
            assertNull(popped.restoreFocusKey)
            assertEquals(expectedFallback, popped.fallbackArtifactId)
        }
        check(fromVisit, "artifact://two")
        check(fromVisit.copy(preview = null), "artifact://fallback")
    }

    @Test
    fun collectRetiredLinkPageKeysSkipsStillReferencedResourcesAndArtifacts() {
        val shared =
            linkReturn(
                "chat-a",
                sourceKey = "k1",
                resourcesId = "chat-a",
                artifact = "artifact://shared",
            )
        val unique =
            linkReturn(
                "chat-b",
                sourceKey = "k2",
                resourcesId = "chat-b",
                artifact = "artifact://unique",
            )
        val remaining =
            listOf(
                linkReturn(
                    "chat-a",
                    sourceKey = "k3",
                    target = WorkspaceTarget.List,
                    resourcesId = "chat-a",
                ),
            )
        val actual =
            collectRetiredLinkPageKeys(
                listOf(shared, unique),
                WorkspaceNavigation(chatArtifactLink = "artifact://shared"),
                remaining,
            )
        assertEquals(
            RetiredLinkPageKeys(
                listOf("chat-b"),
                listOf(checkNotNull(unique.navigation.inlineArtifactPageKey())),
            ),
            actual,
        )
    }

    @Test
    fun resolveUnavailableTriggerLinkRequiresConfirmedChatAndTriggerFocusKey() {
        val entry = linkReturn("origin", sourceKey = "trigger_source_msg-9")
        val dest = ConversationFindTarget("run-4", null, isRun = true)
        fun resolve(
            source: ConversationLinkReturn = entry,
            d: ConversationFindTarget? = dest,
            target: WorkspaceTarget = WorkspaceTarget.Chat("chat-target"),
            confirmed: Boolean = true,
        ) = resolveUnavailableTriggerLink(source, d, target, confirmed)

        assertEquals(
            ConversationLink.Chat("chat-target", MessageLinkAnchor("run-4", isRun = true)),
            resolve(),
        )
        assertNull(resolve(confirmed = false))
        assertNull(resolve(source = entry.copy(source = ConversationLinkSource("link-1", null))))
        assertNull(resolve(d = null))
        assertNull(resolve(target = WorkspaceTarget.List))
    }

    @Test
    fun resolveMissingChatAndDeleteActiveChatFallbacksFollowPriority() {
        fun checkMissing(
            expected: MissingChatFallback,
            art: String?,
            linked: Boolean,
            wf: Boolean,
            forYou: String,
        ) = assertEquals(expected, resolveMissingChatFallback("c1", art, linked, wf, forYou))
        checkMissing(
            MissingChatFallback.ReturnFromArtifactSource,
            art = "c1",
            linked = true,
            wf = true,
            forYou = "c1",
        )
        checkMissing(
            MissingChatFallback.ReturnFromUnavailableLink,
            art = null,
            linked = true,
            wf = true,
            forYou = "c1",
        )
        checkMissing(
            MissingChatFallback.ReturnToWorkflows,
            art = null,
            linked = false,
            wf = true,
            forYou = "c1",
        )
        checkMissing(
            MissingChatFallback.ReturnToForYou,
            art = null,
            linked = false,
            wf = false,
            forYou = "c1",
        )
        checkMissing(
            MissingChatFallback.ReturnToListWithError,
            art = null,
            linked = false,
            wf = false,
            forYou = "other",
        )

        fun checkDelete(
            expected: DeleteActiveChatFallback?,
            active: String,
            art: String?,
            wf: Boolean,
        ) = assertEquals(expected, resolveDeleteActiveChatFallback("c1", active, art, wf))
        checkDelete(null, "c2", "c1", true)
        checkDelete(DeleteActiveChatFallback.ReturnFromArtifactSource, "c1", "c1", true)
        checkDelete(DeleteActiveChatFallback.ReturnToWorkflows, "c1", null, true)
        checkDelete(DeleteActiveChatFallback.ReturnToList, "c1", null, false)
    }

    @Test
    fun opensWorkflowDirectlyAndIsWorkflowDestinationOpen() {
        val hub = WorkflowsRoute(WorkflowsMode.Directory, "wf-1")
        assertTrue(opensWorkflowDirectly(hub, false))
        assertFalse(opensWorkflowDirectly(hub, true))
        assertTrue(
            opensWorkflowDirectly(
                hub.copy(triggerSource = ConversationLinkSource("k", null)),
                true,
            ),
        )
        assertTrue(opensWorkflowDirectly(hub.copy(sourceReturnRow = "row-1"), true))
        assertFalse(opensWorkflowDirectly(WorkflowsRoute(WorkflowsMode.Chat, "wf-1"), false))

        fun isOpen(
            route: WorkflowsRoute = hub,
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
        assertTrue(isOpen(route = WorkflowsRoute(), type = WorkspaceSearchType.Workflows))
        assertTrue(isOpen())
    }

    @Test
    fun workflowReturnRouteCollapsesCreateDraftOnPhoneButPreservesWideAndUse() {
        val createDraft = WorkflowDraftReturn(WorkflowDraftAction.Create, restoreFocus = true)
        val route =
            WorkflowsRoute(
                WorkflowsMode.Chat,
                "wf-1",
                WorkflowTab.Automations,
                draftReturn = createDraft,
            )
        assertEquals(
            WorkflowsRoute(
                WorkflowsMode.Directory,
                null,
                WorkflowTab.Instructions,
                draftReturn = createDraft,
            ),
            workflowReturnRoute(route, false),
        )
        val wide = workflowReturnRoute(route, true)
        assertEquals("wf-1", wide.id)
        assertEquals(WorkflowTab.Automations, wide.tab)
        val use =
            workflowReturnRoute(
                route.copy(draftReturn = WorkflowDraftReturn(WorkflowDraftAction.Use, false)),
                false,
            )
        assertEquals("wf-1", use.id)
        assertEquals(WorkflowTab.Automations, use.tab)
        assertNull(use.draftReturn)
    }

    @Test
    fun buildOpenWorkflowTransitionPushesReturnsForTriggeredChatAndCapsStack() {
        val originA = WorkspaceNavigation(target = WorkspaceTarget.Chat("chat-a"))
        val routeA = WorkflowsRoute(WorkflowsMode.Chat, "wf-a")
        val existing =
            listOf(WorkflowChatReturn(WorkspaceNavigation(), WorkflowsRoute(id = "wf-0")))
        val trigger = ConversationLinkSource("trigger_source_m1", null)
        val navB = WorkspaceNavigation(target = WorkspaceTarget.Chat("chat-b"))
        val routeB =
            WorkflowsRoute(
                WorkflowsMode.Directory,
                "wf-b",
                WorkflowTab.Automations,
                triggerSource = trigger,
            )

        assertEquals(
            OpenWorkflowTransition(
                listOf(WorkflowChatReturn(originA, routeA)),
                2,
                navB,
                routeB,
                "wf-a",
            ),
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
        assertEquals(
            OpenWorkflowTransition(
                emptyList(),
                0,
                originA,
                WorkflowsRoute(WorkflowsMode.Directory, "wf-a"),
                null,
            ),
            buildOpenWorkflowTransition(routeA, originA, originA, existing, 2, "wf-a"),
        )
    }

    @Test
    fun buildCloseWorkflowTransitionRestoresPreviousReturnOrClearsOnNonRestore() {
        val prevOrigin = WorkspaceNavigation(target = WorkspaceTarget.Chat("chat-prev"))
        val prevRoute = WorkflowsRoute(WorkflowsMode.Chat, "wf-prev")
        val trigger = ConversationLinkSource("trigger_source_m2", null)
        val curRoute =
            WorkflowsRoute(
                WorkflowsMode.Directory,
                "wf-cur",
                sourceReturnRow = "res-row-1",
                triggerSource = trigger,
            )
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
        assertEquals(WorkflowsRoute(), discarded.nextRoute)
        assertEquals(emptyList<WorkflowChatReturn>(), discarded.nextReturns)
        assertEquals(0, discarded.nextReturnDepth)
        assertNull(discarded.restoreLinkPosition)
        assertNull(discarded.restoreLinkFocusKey)
        assertTrue(discarded.finishArtifactSource)
    }

    @Test
    fun dismissOverlaysNavigationAndDeepLinkOriginComposerKey() {
        val dirty =
            WorkspaceNavigation(
                target = WorkspaceTarget.Chat("chat-1"),
                settings = SettingsDestination.Account,
                settingsReturnDirectly = true,
                search = SearchRoute.Open,
                artifacts = ArtifactsDestination(sourceId = "chat-1"),
                chatResourcesId = "chat-1",
                chatArtifactLink = "artifact://doc",
                chatArtifactFocusKey = "link/1",
                forYouReturnThread = "chat-1",
            )
        assertEquals(
            WorkspaceNavigation(target = WorkspaceTarget.Chat("chat-1")),
            dismissOverlaysNavigation(dirty),
        )
        assertEquals(
            "thread:c1",
            resolveDeepLinkOriginComposerKey(WorkspaceTarget.Chat("c1"), false),
        )
        assertEquals(
            ComposerTarget(projectId = "p1").key,
            resolveDeepLinkOriginComposerKey(WorkspaceTarget.NewChat("p1"), false),
        )
        assertEquals(
            ComposerTarget().key,
            resolveDeepLinkOriginComposerKey(WorkspaceTarget.List, true),
        )
        assertNull(resolveDeepLinkOriginComposerKey(WorkspaceTarget.List, false))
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
        assertFalse(
            shouldResetSearchOnExit(
                SearchRoute.Open,
                SearchRoute.Closed,
                WorkflowsMode.Chat,
                workflowOriginSearchOpen = true,
                chatFromWorkflows = true,
            ),
        )
        assertTrue(
            shouldResetSearchOnExit(
                SearchRoute.Closed,
                SearchRoute.Closed,
                WorkflowsMode.Closed,
                workflowOriginSearchOpen = false,
                chatFromWorkflows = true,
            ),
        )
    }

    @Test
    fun computeWorkspaceHubVisibilityDerivesSearchHubAndDirectStates() {
        val dir =
            ConnectorDirectoryState(
                target = ConnectorTarget.Builtin("github"),
                category = "dev",
                scope = ConnectorDirectoryScope.All,
            )
        fun vis(
            nav: WorkspaceNavigation,
            wf: WorkflowsRoute = WorkflowsRoute(),
            art: String? = null,
            directory: ConnectorDirectoryState = dir,
            type: WorkspaceSearchType,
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

        val hub =
            vis(
                WorkspaceNavigation(search = SearchRoute.Open),
                type = WorkspaceSearchType.Connectors,
                kw = "git",
            )
        assertTrue(hub.workspaceActive)
        assertTrue(hub.workspaceSearchOpen)
        assertTrue(hub.searchActive)
        assertEquals(ConnectorTarget.Builtin("github"), hub.hubSelectedConnectorTarget)
        assertEquals(HubDetailKind.Connector, hub.selectedHubDetail)
        assertEquals(HubDetailKind.Connector, hub.activeHubDetailKind)
        assertTrue(hub.phoneHubDetailVisible)
        assertTrue(hub.connectorsOpen)
        assertFalse(hub.connectorDirectoryVisible)
        assertEquals(ConnectorBrowseFilter.of("git", "dev"), hub.connectorBrowseFilter)

        val direct =
            vis(
                WorkspaceNavigation(
                    search = SearchRoute.Open,
                    artifacts = ArtifactsDestination(sourceId = "chat-1"),
                ),
                WorkflowsRoute(WorkflowsMode.Directory, "wf-1"),
                art = "art-1",
                type = WorkspaceSearchType.All,
                kw = "query",
                direct = true,
                slug = "slack",
                wide = true,
            )
        assertTrue(direct.showingDirectConnector)
        assertFalse(direct.showingDirectWorkflow)
        assertFalse(direct.workspaceActive)
        assertFalse(direct.workspaceSearchOpen)
        assertTrue(direct.connectorsOpen)
        assertEquals(ConnectorTarget.Builtin("slack"), direct.selectedConnector)

        val customDir = ConnectorDirectoryState(scope = ConnectorDirectoryScope.Custom)
        val creating =
            vis(
                WorkspaceNavigation(search = SearchRoute.Open),
                directory = customDir,
                type = WorkspaceSearchType.Connectors,
                creatingCustom = true,
            )
        assertTrue(creating.hubCreatingCustomConnector)
        assertEquals(HubDetailKind.Connector, creating.selectedHubDetail)
        assertTrue(creating.phoneHubDetailVisible)
        assertTrue(creating.connectorsOpen)
        assertFalse(creating.connectorDirectoryVisible)

        val pendingTarget = ConnectorTarget.Custom("60000000-0000-4000-8000-000000000001")
        val handoff =
            vis(
                WorkspaceNavigation(search = SearchRoute.Open),
                directory = customDir,
                type = WorkspaceSearchType.Connectors,
                pendingCreated = pendingTarget,
            )
        assertEquals(pendingTarget, handoff.hubSelectedConnectorTarget)
        assertEquals(pendingTarget, handoff.selectedConnector)
        assertEquals(HubDetailKind.Connector, handoff.selectedHubDetail)
        assertTrue(handoff.phoneHubDetailVisible)
    }

    private fun backStep(
        settings: SettingsDestination? = null,
        direct: Boolean = false,
        hasFind: Boolean = false,
        hasFindTarget: Boolean = false,
        depth: Int = 0,
        recovery: WorkspaceNavigation? = null,
        target: WorkspaceTarget = WorkspaceTarget.List,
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
        sourceKey: String = "key-$threadId",
        target: WorkspaceTarget = WorkspaceTarget.Chat(threadId),
        resourcesId: String? = null,
        artifact: String? = null,
        fromPreview: Boolean = false,
        preview: ArtifactPreviewVisit? = null,
    ) =
        ConversationLinkReturn(
            WorkspaceNavigation(
                target = target,
                search = search,
                chatResourcesId = resourcesId,
                chatArtifactLink = artifact,
            ),
            threadId,
            ConversationLinkSource(sourceKey, null),
            fromPreview,
            preview,
        )
}
