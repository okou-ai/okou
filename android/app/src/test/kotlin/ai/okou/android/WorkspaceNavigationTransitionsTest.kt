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
import ai.okou.android.state.ArtifactsDestination
import ai.okou.android.state.ChatConnectorVisit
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
        assertEquals(
            WorkspaceBackStep.CloseFind,
            resolveWorkspaceBackStep(
                settings = null,
                settingsReturnDirectly = false,
                hasFind = true,
                hasFindTarget = false,
                linkReturnDepth = 2,
                recoveryNewChatOrigin = WorkspaceNavigation(),
                target = WorkspaceTarget.Chat("chat-1"),
                returnsToForYou = true,
                artifactSource = "chat-1",
                searchOpen = true,
                managingChatConnectors = true,
                chatFromWorkflows = true,
            ),
        )
        assertEquals(
            WorkspaceBackStep.ReturnFindToResults,
            resolveWorkspaceBackStep(
                settings = null,
                settingsReturnDirectly = false,
                hasFind = true,
                hasFindTarget = true,
                linkReturnDepth = 0,
                recoveryNewChatOrigin = null,
                target = WorkspaceTarget.Chat("chat-1"),
                returnsToForYou = false,
                artifactSource = null,
                searchOpen = false,
                managingChatConnectors = false,
                chatFromWorkflows = false,
            ),
        )
        assertEquals(
            WorkspaceBackStep.NavigateSettings(
                next = SettingsDestination.OpenSourceLicenses,
                resetReturnDirectly = false,
                clearModelAccountsFailure = false,
            ),
            resolveWorkspaceBackStep(
                settings = SettingsDestination.OpenSourceLicenseDetail,
                settingsReturnDirectly = true,
                hasFind = true,
                hasFindTarget = false,
                linkReturnDepth = 0,
                recoveryNewChatOrigin = null,
                target = WorkspaceTarget.List,
                returnsToForYou = false,
                artifactSource = null,
                searchOpen = false,
                managingChatConnectors = false,
                chatFromWorkflows = false,
            ),
        )
        assertEquals(
            WorkspaceBackStep.NavigateSettings(
                next = SettingsDestination.DeveloperOptions,
                resetReturnDirectly = true,
                clearModelAccountsFailure = false,
            ),
            resolveWorkspaceBackStep(
                settings = SettingsDestination.FeatureSwitches,
                settingsReturnDirectly = true,
                hasFind = false,
                hasFindTarget = false,
                linkReturnDepth = 0,
                recoveryNewChatOrigin = null,
                target = WorkspaceTarget.List,
                returnsToForYou = false,
                artifactSource = null,
                searchOpen = false,
                managingChatConnectors = false,
                chatFromWorkflows = false,
            ),
        )
        assertEquals(
            WorkspaceBackStep.NavigateSettings(
                next = null,
                resetReturnDirectly = true,
                clearModelAccountsFailure = true,
            ),
            resolveWorkspaceBackStep(
                settings = SettingsDestination.Overview,
                settingsReturnDirectly = false,
                hasFind = false,
                hasFindTarget = false,
                linkReturnDepth = 0,
                recoveryNewChatOrigin = null,
                target = WorkspaceTarget.List,
                returnsToForYou = false,
                artifactSource = null,
                searchOpen = false,
                managingChatConnectors = false,
                chatFromWorkflows = false,
            ),
        )
        assertEquals(
            WorkspaceBackStep.NavigateSettings(
                next = SettingsDestination.Overview,
                resetReturnDirectly = true,
                clearModelAccountsFailure = false,
            ),
            resolveWorkspaceBackStep(
                settings = SettingsDestination.ModelAccounts,
                settingsReturnDirectly = false,
                hasFind = false,
                hasFindTarget = false,
                linkReturnDepth = 0,
                recoveryNewChatOrigin = null,
                target = WorkspaceTarget.List,
                returnsToForYou = false,
                artifactSource = null,
                searchOpen = false,
                managingChatConnectors = false,
                chatFromWorkflows = false,
            ),
        )
        assertEquals(
            WorkspaceBackStep.NavigateSettings(
                next = null,
                resetReturnDirectly = true,
                clearModelAccountsFailure = false,
            ),
            resolveWorkspaceBackStep(
                settings = SettingsDestination.ModelAccounts,
                settingsReturnDirectly = true,
                hasFind = false,
                hasFindTarget = false,
                linkReturnDepth = 0,
                recoveryNewChatOrigin = null,
                target = WorkspaceTarget.List,
                returnsToForYou = false,
                artifactSource = null,
                searchOpen = false,
                managingChatConnectors = false,
                chatFromWorkflows = false,
            ),
        )
    }

    @Test
    fun resolveWorkspaceBackStepRespectsWorkspaceReturnPriority() {
        val origin = WorkspaceNavigation(target = WorkspaceTarget.Chat("origin"))
        assertEquals(
            WorkspaceBackStep.ReturnFromLink(expectedDepth = 3),
            resolveWorkspaceBackStep(
                settings = null,
                settingsReturnDirectly = false,
                hasFind = false,
                hasFindTarget = false,
                linkReturnDepth = 3,
                recoveryNewChatOrigin = origin,
                target = WorkspaceTarget.NewChat(null),
                returnsToForYou = true,
                artifactSource = "chat-a",
                searchOpen = true,
                managingChatConnectors = true,
                chatFromWorkflows = true,
            ),
        )
        assertEquals(
            WorkspaceBackStep.ReturnFromRecoveryNewChat(origin),
            resolveWorkspaceBackStep(
                settings = null,
                settingsReturnDirectly = false,
                hasFind = false,
                hasFindTarget = false,
                linkReturnDepth = 0,
                recoveryNewChatOrigin = origin,
                target = WorkspaceTarget.NewChat("proj-1"),
                returnsToForYou = true,
                artifactSource = "chat-a",
                searchOpen = true,
                managingChatConnectors = false,
                chatFromWorkflows = true,
            ),
        )
        assertEquals(
            WorkspaceBackStep.ReturnToForYou,
            resolveWorkspaceBackStep(
                settings = null,
                settingsReturnDirectly = false,
                hasFind = false,
                hasFindTarget = false,
                linkReturnDepth = 0,
                recoveryNewChatOrigin = origin,
                target = WorkspaceTarget.Chat("chat-1"),
                returnsToForYou = true,
                artifactSource = "chat-a",
                searchOpen = true,
                managingChatConnectors = false,
                chatFromWorkflows = true,
            ),
        )
        assertEquals(
            WorkspaceBackStep.ExitForYouToList,
            resolveWorkspaceBackStep(
                settings = null,
                settingsReturnDirectly = false,
                hasFind = false,
                hasFindTarget = false,
                linkReturnDepth = 0,
                recoveryNewChatOrigin = null,
                target = WorkspaceTarget.ForYou,
                returnsToForYou = false,
                artifactSource = "chat-a",
                searchOpen = true,
                managingChatConnectors = false,
                chatFromWorkflows = true,
            ),
        )
        assertEquals(
            WorkspaceBackStep.ReturnFromArtifactSource,
            resolveWorkspaceBackStep(
                settings = null,
                settingsReturnDirectly = false,
                hasFind = false,
                hasFindTarget = false,
                linkReturnDepth = 0,
                recoveryNewChatOrigin = null,
                target = WorkspaceTarget.Chat("chat-1"),
                returnsToForYou = false,
                artifactSource = "chat-1",
                searchOpen = true,
                managingChatConnectors = true,
                chatFromWorkflows = true,
            ),
        )
        assertEquals(
            WorkspaceBackStep.CloseSearch(managingChatConnectors = true),
            resolveWorkspaceBackStep(
                settings = null,
                settingsReturnDirectly = false,
                hasFind = false,
                hasFindTarget = false,
                linkReturnDepth = 0,
                recoveryNewChatOrigin = null,
                target = WorkspaceTarget.Chat("chat-1"),
                returnsToForYou = false,
                artifactSource = null,
                searchOpen = false,
                managingChatConnectors = true,
                chatFromWorkflows = true,
            ),
        )
        assertEquals(
            WorkspaceBackStep.CloseSearch(managingChatConnectors = false),
            resolveWorkspaceBackStep(
                settings = null,
                settingsReturnDirectly = false,
                hasFind = false,
                hasFindTarget = false,
                linkReturnDepth = 0,
                recoveryNewChatOrigin = null,
                target = WorkspaceTarget.Chat("chat-1"),
                returnsToForYou = false,
                artifactSource = null,
                searchOpen = true,
                managingChatConnectors = false,
                chatFromWorkflows = true,
            ),
        )
        assertEquals(
            WorkspaceBackStep.ReturnToWorkflows,
            resolveWorkspaceBackStep(
                settings = null,
                settingsReturnDirectly = false,
                hasFind = false,
                hasFindTarget = false,
                linkReturnDepth = 0,
                recoveryNewChatOrigin = null,
                target = WorkspaceTarget.NewChat(null),
                returnsToForYou = false,
                artifactSource = null,
                searchOpen = false,
                managingChatConnectors = false,
                chatFromWorkflows = true,
            ),
        )
        assertEquals(
            WorkspaceBackStep.ReturnToList,
            resolveWorkspaceBackStep(
                settings = null,
                settingsReturnDirectly = false,
                hasFind = false,
                hasFindTarget = false,
                linkReturnDepth = 0,
                recoveryNewChatOrigin = null,
                target = WorkspaceTarget.Chat("chat-1"),
                returnsToForYou = false,
                artifactSource = null,
                searchOpen = false,
                managingChatConnectors = false,
                chatFromWorkflows = false,
            ),
        )
    }

    @Test
    fun pushLinkReturnCapsAtLimitAndReportsRetiredEntries() {
        val entries = (1..4).map { index -> linkReturn("chat-$index") }
        val first = pushLinkReturn(emptyList(), currentDepth = 0, entry = entries[0], limit = 2)
        assertEquals(listOf(entries[0]), first.kept)
        assertEquals(emptyList<ConversationLinkReturn>(), first.retired)
        assertEquals(1, first.nextDepth)

        val second = pushLinkReturn(first.kept, first.nextDepth, entries[1], limit = 2)
        assertEquals(listOf(entries[0], entries[1]), second.kept)
        assertEquals(emptyList<ConversationLinkReturn>(), second.retired)
        assertEquals(2, second.nextDepth)

        val third = pushLinkReturn(second.kept, second.nextDepth, entries[2], limit = 2)
        assertEquals(listOf(entries[1], entries[2]), third.kept)
        assertEquals(listOf(entries[0]), third.retired)
        assertEquals(3, third.nextDepth)
    }

    @Test
    fun popLinkReturnRestoresOpenBeforeLinkSearchAndSourcePosition() {
        val first = linkReturn("chat-a", search = SearchRoute.Open)
        val second = linkReturn("chat-b", search = SearchRoute.ReturnOnBack)
        val currentNav =
            WorkspaceNavigation(
                target = WorkspaceTarget.Chat("chat-c"),
                settings = SettingsDestination.Account,
                settingsReturnDirectly = true,
                search = SearchRoute.OpenBeforeLink,
            )

        val popped = popLinkReturn(listOf(first, second), currentDepth = 5, currentNav)
        assertEquals(second, popped.source)
        assertEquals(listOf(first), popped.remaining)
        assertEquals(4, popped.nextDepth)
        assertEquals(SearchRoute.ReturnOnBack, popped.nextNavigation.search)
        assertEquals(SettingsDestination.Account, popped.nextNavigation.settings)
        assertTrue(popped.nextNavigation.settingsReturnDirectly)
        assertNull(popped.restorePosition?.destination)
        assertEquals(second.source, popped.restorePosition?.source)
        assertEquals(second.source.key, popped.restoreFocusKey)
        assertNull(popped.fallbackArtifactId)

        val preservedSearchNav = currentNav.copy(search = SearchRoute.Closed)
        val poppedLast = popLinkReturn(listOf(first), currentDepth = 1, preservedSearchNav)
        assertEquals(emptyList<ConversationLinkReturn>(), poppedLast.remaining)
        assertEquals(0, poppedLast.nextDepth)
        assertEquals(SearchRoute.Closed, poppedLast.nextNavigation.search)
    }

    @Test
    fun popLinkReturnFromPreviewSuppressesFocusAndResolvesFallbackArtifact() {
        val visit =
            ArtifactPreviewVisit(
                threadId = "chat-a",
                entries =
                    listOf(
                        ArtifactPreviewEntry("artifact://one", "one"),
                        ArtifactPreviewEntry("artifact://two", "two"),
                    ),
                start = 1,
            )
        val fromVisit =
            ConversationLinkReturn(
                navigation =
                    WorkspaceNavigation(
                        target = WorkspaceTarget.Chat("chat-a"),
                        chatArtifactLink = "artifact://fallback",
                    ),
                threadId = "chat-a",
                source = ConversationLinkSource("link-1", null),
                fromPreview = true,
                preview = visit,
            )
        val poppedWithVisit = popLinkReturn(listOf(fromVisit), 1, WorkspaceNavigation())
        assertNull(poppedWithVisit.restorePosition)
        assertNull(poppedWithVisit.restoreFocusKey)
        assertEquals("artifact://two", poppedWithVisit.fallbackArtifactId)

        val fromLinkOnly = fromVisit.copy(preview = null)
        val poppedWithoutVisit = popLinkReturn(listOf(fromLinkOnly), 1, WorkspaceNavigation())
        assertNull(poppedWithoutVisit.restorePosition)
        assertNull(poppedWithoutVisit.restoreFocusKey)
        assertEquals("artifact://fallback", poppedWithoutVisit.fallbackArtifactId)
    }

    @Test
    fun collectRetiredLinkPageKeysSkipsStillReferencedResourcesAndArtifacts() {
        val retiredShared =
            ConversationLinkReturn(
                navigation =
                    WorkspaceNavigation(
                        target = WorkspaceTarget.Chat("chat-a"),
                        chatResourcesId = "chat-a",
                        chatArtifactLink = "artifact://shared",
                    ),
                threadId = "chat-a",
                source = ConversationLinkSource("k1", null),
            )
        val retiredUnique =
            ConversationLinkReturn(
                navigation =
                    WorkspaceNavigation(
                        target = WorkspaceTarget.Chat("chat-b"),
                        chatResourcesId = "chat-b",
                        chatArtifactLink = "artifact://unique",
                    ),
                threadId = "chat-b",
                source = ConversationLinkSource("k2", null),
            )
        val remaining =
            listOf(
                ConversationLinkReturn(
                    navigation = WorkspaceNavigation(chatResourcesId = "chat-a"),
                    threadId = "chat-a",
                    source = ConversationLinkSource("k3", null),
                ),
            )
        val current = WorkspaceNavigation(chatArtifactLink = "artifact://shared")

        val keys =
            collectRetiredLinkPageKeys(
                retired = listOf(retiredShared, retiredUnique),
                currentNavigation = current,
                remainingReturns = remaining,
            )
        assertEquals(listOf("chat-b"), keys.resourcesThreadIds)
        assertEquals(
            listOf(retiredUnique.navigation.inlineArtifactPageKey()),
            keys.inlineArtifactKeys,
        )
    }

    @Test
    fun resolveUnavailableTriggerLinkRequiresConfirmedChatAndTriggerFocusKey() {
        val triggerEntry =
            ConversationLinkReturn(
                navigation = WorkspaceNavigation(target = WorkspaceTarget.Chat("origin")),
                threadId = "origin",
                source = ConversationLinkSource("trigger_source_msg-9", null),
            )
        val destination = ConversationFindTarget("run-4", null, isRun = true)
        assertEquals(
            ConversationLink.Chat("chat-target", MessageLinkAnchor("run-4", isRun = true)),
            resolveUnavailableTriggerLink(
                source = triggerEntry,
                destination = destination,
                currentTarget = WorkspaceTarget.Chat("chat-target"),
                confirmed = true,
            ),
        )
        assertNull(
            resolveUnavailableTriggerLink(
                source = triggerEntry,
                destination = destination,
                currentTarget = WorkspaceTarget.Chat("chat-target"),
                confirmed = false,
            ),
        )
        assertNull(
            resolveUnavailableTriggerLink(
                source = triggerEntry.copy(source = ConversationLinkSource("link-1", null)),
                destination = destination,
                currentTarget = WorkspaceTarget.Chat("chat-target"),
                confirmed = true,
            ),
        )
        assertNull(
            resolveUnavailableTriggerLink(
                source = triggerEntry,
                destination = null,
                currentTarget = WorkspaceTarget.Chat("chat-target"),
                confirmed = true,
            ),
        )
        assertNull(
            resolveUnavailableTriggerLink(
                source = triggerEntry,
                destination = destination,
                currentTarget = WorkspaceTarget.List,
                confirmed = true,
            ),
        )
    }

    @Test
    fun resolveMissingChatAndDeleteActiveChatFallbacksFollowPriority() {
        assertEquals(
            MissingChatFallback.ReturnFromArtifactSource,
            resolveMissingChatFallback("c1", "c1", true, true, "c1"),
        )
        assertEquals(
            MissingChatFallback.ReturnFromUnavailableLink,
            resolveMissingChatFallback("c1", null, true, true, "c1"),
        )
        assertEquals(
            MissingChatFallback.ReturnToWorkflows,
            resolveMissingChatFallback("c1", null, false, true, "c1"),
        )
        assertEquals(
            MissingChatFallback.ReturnToForYou,
            resolveMissingChatFallback("c1", null, false, false, "c1"),
        )
        assertEquals(
            MissingChatFallback.ReturnToListWithError,
            resolveMissingChatFallback("c1", null, false, false, "other"),
        )

        assertNull(resolveDeleteActiveChatFallback("c1", "c2", "c1", true))
        assertEquals(
            DeleteActiveChatFallback.ReturnFromArtifactSource,
            resolveDeleteActiveChatFallback("c1", "c1", "c1", true),
        )
        assertEquals(
            DeleteActiveChatFallback.ReturnToWorkflows,
            resolveDeleteActiveChatFallback("c1", "c1", null, true),
        )
        assertEquals(
            DeleteActiveChatFallback.ReturnToList,
            resolveDeleteActiveChatFallback("c1", "c1", null, false),
        )
    }

    @Test
    fun opensWorkflowDirectlyAndIsWorkflowDestinationOpen() {
        val hubWorkflow = WorkflowsRoute(mode = WorkflowsMode.Directory, id = "wf-1")
        assertTrue(opensWorkflowDirectly(hubWorkflow, searchOpen = false, false))
        assertFalse(opensWorkflowDirectly(hubWorkflow, searchOpen = true, false))
        assertFalse(opensWorkflowDirectly(hubWorkflow, searchOpen = false, true))
        assertTrue(
            opensWorkflowDirectly(
                hubWorkflow.copy(triggerSource = ConversationLinkSource("k", null)),
                searchOpen = true,
                managingChatConnectors = true,
            ),
        )
        assertTrue(
            opensWorkflowDirectly(
                hubWorkflow.copy(sourceReturnRow = "row-1"),
                searchOpen = true,
                managingChatConnectors = false,
            ),
        )
        assertFalse(
            opensWorkflowDirectly(
                WorkflowsRoute(mode = WorkflowsMode.Chat, id = "wf-1"),
                false,
                false,
            ),
        )

        assertFalse(
            isWorkflowDestinationOpen(
                route = hubWorkflow,
                showingDirectConnector = true,
                searchActive = true,
                searchType = WorkspaceSearchType.Workflows,
                searchOpen = true,
                managingChatConnectors = false,
            ),
        )
        assertTrue(
            isWorkflowDestinationOpen(
                route = WorkflowsRoute(),
                showingDirectConnector = false,
                searchActive = true,
                searchType = WorkspaceSearchType.Workflows,
                searchOpen = true,
                managingChatConnectors = false,
            ),
        )
        assertTrue(
            isWorkflowDestinationOpen(
                route = hubWorkflow,
                showingDirectConnector = false,
                searchActive = true,
                searchType = WorkspaceSearchType.All,
                searchOpen = true,
                managingChatConnectors = false,
            ),
        )
    }

    @Test
    fun workflowReturnRouteCollapsesCreateDraftOnPhoneButPreservesWideAndUse() {
        val createRoute =
            WorkflowsRoute(
                mode = WorkflowsMode.Chat,
                id = "wf-1",
                tab = WorkflowTab.Automations,
                draftReturn = WorkflowDraftReturn(WorkflowDraftAction.Create, restoreFocus = true),
            )
        val phoneCreate = workflowReturnRoute(createRoute, wide = false)
        assertEquals(WorkflowsMode.Directory, phoneCreate.mode)
        assertNull(phoneCreate.id)
        assertEquals(WorkflowTab.Instructions, phoneCreate.tab)
        assertEquals(createRoute.draftReturn, phoneCreate.draftReturn)

        val wideCreate = workflowReturnRoute(createRoute, wide = true)
        assertEquals("wf-1", wideCreate.id)
        assertEquals(WorkflowTab.Automations, wideCreate.tab)

        val useNoFocus =
            createRoute.copy(
                draftReturn = WorkflowDraftReturn(WorkflowDraftAction.Use, restoreFocus = false),
            )
        val phoneUse = workflowReturnRoute(useNoFocus, wide = false)
        assertEquals("wf-1", phoneUse.id)
        assertEquals(WorkflowTab.Automations, phoneUse.tab)
        assertNull(phoneUse.draftReturn)
    }

    @Test
    fun buildOpenWorkflowTransitionPushesReturnsForTriggeredChatAndCapsStack() {
        val originA = WorkspaceNavigation(target = WorkspaceTarget.Chat("chat-a"))
        val routeA = WorkflowsRoute(mode = WorkflowsMode.Chat, id = "wf-a")
        val existing =
            listOf(WorkflowChatReturn(WorkspaceNavigation(), WorkflowsRoute(id = "wf-0")))
        val trigger = ConversationLinkSource("trigger_source_m1", null)

        val triggered =
            buildOpenWorkflowTransition(
                currentRoute = routeA,
                currentOrigin = originA,
                currentNavigation = WorkspaceNavigation(target = WorkspaceTarget.Chat("chat-b")),
                currentReturns = existing,
                currentReturnDepth = 1,
                workflowId = "wf-b",
                tab = WorkflowTab.Automations,
                triggerSource = trigger,
                limit = 1,
            )
        assertEquals(listOf(WorkflowChatReturn(originA, routeA)), triggered.nextReturns)
        assertEquals(2, triggered.nextReturnDepth)
        assertEquals("wf-a", triggered.evictedWorkflowId)
        assertEquals(WorkflowsMode.Directory, triggered.nextRoute.mode)
        assertEquals("wf-b", triggered.nextRoute.id)
        assertEquals(WorkflowTab.Automations, triggered.nextRoute.tab)
        assertEquals(trigger, triggered.nextRoute.triggerSource)

        val directReset =
            buildOpenWorkflowTransition(
                currentRoute = routeA,
                currentOrigin = originA,
                currentNavigation = originA,
                currentReturns = existing,
                currentReturnDepth = 2,
                workflowId = "wf-a",
            )
        assertEquals(emptyList<WorkflowChatReturn>(), directReset.nextReturns)
        assertEquals(0, directReset.nextReturnDepth)
        assertNull(directReset.evictedWorkflowId)
    }

    @Test
    fun buildCloseWorkflowTransitionRestoresPreviousReturnOrClearsOnNonRestore() {
        val prevOrigin = WorkspaceNavigation(target = WorkspaceTarget.Chat("chat-prev"))
        val prevRoute = WorkflowsRoute(mode = WorkflowsMode.Chat, id = "wf-prev")
        val trigger = ConversationLinkSource("trigger_source_m2", null)
        val currentRoute =
            WorkflowsRoute(
                mode = WorkflowsMode.Directory,
                id = "wf-cur",
                sourceReturnRow = "res-row-1",
                triggerSource = trigger,
            )
        val resourcesNav = WorkspaceNavigation(chatResourcesId = "chat-prev")

        val restored =
            buildCloseWorkflowTransition(
                currentRoute = currentRoute,
                currentOrigin = WorkspaceNavigation(),
                currentNavigation = resourcesNav,
                currentReturns = listOf(WorkflowChatReturn(prevOrigin, prevRoute)),
                currentReturnDepth = 2,
                restoreSource = true,
            )
        assertEquals(prevOrigin, restored.nextOrigin)
        assertEquals(prevRoute, restored.nextRoute)
        assertEquals(emptyList<WorkflowChatReturn>(), restored.nextReturns)
        assertEquals(0, restored.nextReturnDepth)
        assertNull(restored.restoreLinkPosition?.destination)
        assertEquals(trigger, restored.restoreLinkPosition?.source)
        assertEquals("res-row-1", restored.restoreLinkFocusKey)
        assertEquals("wf-cur", restored.evictClosedId)
        assertFalse(restored.finishArtifactSource)

        val discarded =
            buildCloseWorkflowTransition(
                currentRoute = currentRoute,
                currentOrigin = WorkspaceNavigation(),
                currentNavigation = resourcesNav,
                currentReturns = listOf(WorkflowChatReturn(prevOrigin, prevRoute)),
                currentReturnDepth = 2,
                restoreSource = false,
            )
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
            "composer:override",
            resolveDeepLinkOriginComposerKey(
                chatConnectorVisit = ChatConnectorVisit("composer:override", null, null),
                target = WorkspaceTarget.Chat("c1"),
                wide = false,
            ),
        )
        assertEquals(
            "thread:c1",
            resolveDeepLinkOriginComposerKey(null, WorkspaceTarget.Chat("c1"), wide = false),
        )
        assertEquals(
            ComposerTarget(projectId = "p1").key,
            resolveDeepLinkOriginComposerKey(null, WorkspaceTarget.NewChat("p1"), wide = false),
        )
        assertEquals(
            ComposerTarget().key,
            resolveDeepLinkOriginComposerKey(null, WorkspaceTarget.List, wide = true),
        )
        assertNull(resolveDeepLinkOriginComposerKey(null, WorkspaceTarget.List, wide = false))

        assertEquals(
            listOf("b", "a"),
            appendDismissedComposerOption(listOf("a", "b"), "a", limit = 3),
        )
        assertEquals(
            listOf("b", "c"),
            appendDismissedComposerOption(listOf("a", "b"), "c", limit = 2),
        )
        assertEquals(
            listOf("a"),
            appendDismissedComposerOption(listOf("a"), null, limit = 2),
        )
    }

    @Test
    fun searchRouteTransitionsOnConversationOpenNewChatAndReturn() {
        assertEquals(SearchRoute.Open, returnSearchRoute(SearchRoute.Open, wide = true))
        assertEquals(SearchRoute.Open, returnSearchRoute(SearchRoute.OpenBeforeLink, wide = true))
        assertEquals(SearchRoute.Open, returnSearchRoute(SearchRoute.ReturnOnBack, wide = false))
        assertEquals(SearchRoute.Closed, returnSearchRoute(SearchRoute.ReturnOnBack, wide = true))
        assertEquals(SearchRoute.Closed, returnSearchRoute(SearchRoute.Closed, wide = false))

        assertEquals(
            SearchRoute.OpenBeforeLink,
            resolveConversationSearchRoute(
                SearchRoute.Open,
                fromSearch = false,
                fromLink = true,
                leavingArtifactSource = false,
                wide = true,
            ),
        )
        assertEquals(
            SearchRoute.ReturnOnBack,
            resolveConversationSearchRoute(
                SearchRoute.Open,
                fromSearch = true,
                fromLink = false,
                leavingArtifactSource = false,
                wide = false,
            ),
        )
        assertEquals(
            SearchRoute.Closed,
            resolveConversationSearchRoute(
                SearchRoute.Open,
                fromSearch = true,
                fromLink = false,
                leavingArtifactSource = false,
                wide = true,
            ),
        )
        assertEquals(
            SearchRoute.Open,
            resolveStartNewChatSearchRoute(SearchRoute.Open, leavingArtifactSource = false),
        )
        assertEquals(
            SearchRoute.Closed,
            resolveStartNewChatSearchRoute(SearchRoute.Open, leavingArtifactSource = true),
        )
        assertFalse(
            shouldResetSearchOnExit(
                currentSearch = SearchRoute.Open,
                nextSearch = SearchRoute.Closed,
                workflowRouteMode = WorkflowsMode.Chat,
                workflowOriginSearchOpen = true,
                chatFromWorkflows = true,
            ),
        )
        assertTrue(
            shouldResetSearchOnExit(
                currentSearch = SearchRoute.Closed,
                nextSearch = SearchRoute.Closed,
                workflowRouteMode = WorkflowsMode.Closed,
                workflowOriginSearchOpen = false,
                chatFromWorkflows = true,
            ),
        )
    }

    @Test
    fun computeWorkspaceHubVisibilityDerivesSearchHubAndDirectStates() {
        val directory =
            ConnectorDirectoryState(slug = "github", category = "dev", connected = false)
        val hubState =
            computeWorkspaceHubVisibility(
                navigation = WorkspaceNavigation(search = SearchRoute.Open),
                workflowRoute = WorkflowsRoute(),
                artifactSelectedId = null,
                connectorDirectory = directory,
                activeHubSearchType = WorkspaceSearchType.Connectors,
                activeHubSearchKeyword = "git",
                managingChatConnectors = false,
                showingDirectConnector = false,
                directConnectorSlug = null,
                wide = false,
                hasWorkflows = true,
                hasArtifacts = true,
                hasConnectors = true,
                hasListOwner = true,
            )
        assertTrue(hubState.workspaceActive)
        assertTrue(hubState.workspaceSearchOpen)
        assertTrue(hubState.searchActive)
        assertEquals("github", hubState.hubSelectedConnectorSlug)
        assertEquals(HubDetailKind.Connector, hubState.selectedHubDetail)
        assertEquals(HubDetailKind.Connector, hubState.activeHubDetailKind)
        assertTrue(hubState.phoneHubDetailVisible)
        assertTrue(hubState.connectorsOpen)
        assertFalse(hubState.connectorDirectoryVisible)
        assertEquals(ConnectorBrowseFilter.of("git", "dev"), hubState.connectorBrowseFilter)

        val directConnector =
            computeWorkspaceHubVisibility(
                navigation =
                    WorkspaceNavigation(
                        search = SearchRoute.Open,
                        artifacts = ArtifactsDestination(sourceId = "chat-1"),
                    ),
                workflowRoute = WorkflowsRoute(mode = WorkflowsMode.Directory, id = "wf-1"),
                artifactSelectedId = "art-1",
                connectorDirectory = directory,
                activeHubSearchType = WorkspaceSearchType.All,
                activeHubSearchKeyword = "query",
                managingChatConnectors = false,
                showingDirectConnector = true,
                directConnectorSlug = "slack",
                wide = true,
                hasWorkflows = true,
                hasArtifacts = true,
                hasConnectors = true,
                hasListOwner = true,
            )
        assertTrue(directConnector.showingDirectConnector)
        assertFalse(directConnector.showingDirectWorkflow)
        assertFalse(directConnector.workspaceActive)
        assertFalse(directConnector.workspaceSearchOpen)
        assertTrue(directConnector.connectorsOpen)
        assertEquals("slack", directConnector.selectedConnector)
    }

    private fun linkReturn(
        threadId: String,
        search: SearchRoute = SearchRoute.Closed,
    ): ConversationLinkReturn =
        ConversationLinkReturn(
            navigation =
                WorkspaceNavigation(target = WorkspaceTarget.Chat(threadId), search = search),
            threadId = threadId,
            source = ConversationLinkSource("key-$threadId", null),
        )
}
