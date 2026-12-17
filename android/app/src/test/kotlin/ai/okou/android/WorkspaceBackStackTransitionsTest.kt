package ai.okou.android

import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPreviewEntry
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.chat.ChatDraftPreviewTarget
import ai.okou.android.chat.ChatDraftPreviewVisit
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ConversationCodeTarget
import ai.okou.android.chat.ConversationCodeVisit
import ai.okou.android.chat.ConversationFindVisit
import ai.okou.android.chat.ConversationLinkSource
import ai.okou.android.chat.MermaidChatImageSource
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.connectors.ConnectorBrowseFilter
import ai.okou.android.state.ArtifactsDestination
import ai.okou.android.state.ChatConnectorVisit
import ai.okou.android.state.ConversationLinkReturn
import ai.okou.android.state.RetainedExternalImagePreview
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
        val composerKey = (target as? WorkspaceTarget.Chat)?.let { "thread:${it.id}" }
        WorkspaceDetailPage.Main(target, composerKey)
    }

    @Test
    fun navigationTargetAndResolveWorkspaceTargetFallbacks() {
        val withArtifactSource =
            WorkspaceNavigation(
                target = WorkspaceTarget.List,
                artifacts = ArtifactsDestination(sourceId = "chat-source"),
            )
        assertEquals(WorkspaceTarget.Chat("chat-source"), navigationTarget(withArtifactSource))
        assertEquals(
            WorkspaceTarget.NewChat("proj-1"),
            navigationTarget(WorkspaceNavigation(target = WorkspaceTarget.NewChat("proj-1"))),
        )

        assertEquals(
            WorkspaceTarget.List,
            resolveWorkspaceTarget(
                requested = WorkspaceTarget.Chat("chat-1"),
                hasListOwner = false,
                hasComposer = true,
                hasForYou = true,
            ),
        )
        assertEquals(
            WorkspaceTarget.List,
            resolveWorkspaceTarget(
                requested = WorkspaceTarget.NewChat(null),
                hasListOwner = true,
                hasComposer = false,
                hasForYou = true,
            ),
        )
        assertEquals(
            WorkspaceTarget.List,
            resolveWorkspaceTarget(
                requested = WorkspaceTarget.ForYou,
                hasListOwner = true,
                hasComposer = true,
                hasForYou = false,
            ),
        )
        assertEquals(
            WorkspaceTarget.ForYou,
            resolveWorkspaceTarget(
                requested = WorkspaceTarget.ForYou,
                hasListOwner = false,
                hasComposer = false,
                hasForYou = true,
            ),
        )
    }

    @Test
    fun resolveDraftTargetActiveComposerKeyAndProvisionalChatDestination() {
        assertEquals(
            ComposerTarget(projectId = "proj-1"),
            resolveDraftTarget(WorkspaceTarget.NewChat("proj-1"), wide = false, hasComposer = true),
        )
        assertEquals(
            ComposerTarget(),
            resolveDraftTarget(WorkspaceTarget.List, wide = true, hasComposer = true),
        )
        assertNull(resolveDraftTarget(WorkspaceTarget.List, wide = true, hasComposer = false))
        assertNull(resolveDraftTarget(WorkspaceTarget.List, wide = false, hasComposer = true))
        assertNull(resolveDraftTarget(WorkspaceTarget.Chat("c1"), wide = true, hasComposer = true))

        assertEquals(
            "thread:c1",
            resolveActiveComposerKey(WorkspaceTarget.Chat("c1"), newTarget = null),
        )
        assertEquals(
            ComposerTarget(projectId = "p1").key,
            resolveActiveComposerKey(
                WorkspaceTarget.NewChat("p1"),
                ComposerTarget(projectId = "p1"),
            ),
        )

        assertEquals(
            WorkspaceTarget.NewChat("p-pending"),
            resolveProvisionalChatDestination(
                "t1",
                "p-pending",
                hasPendingNewChat = true,
                "new:p2",
            ),
        )
        assertEquals(
            WorkspaceTarget.NewChat(null),
            resolveProvisionalChatDestination("t1", null, hasPendingNewChat = false, "new:"),
        )
        assertEquals(
            WorkspaceTarget.NewChat("p2"),
            resolveProvisionalChatDestination("t1", null, hasPendingNewChat = false, "new:p2"),
        )
        assertEquals(
            WorkspaceTarget.Chat("t1"),
            resolveProvisionalChatDestination("t1", null, hasPendingNewChat = false, null),
        )
    }

    @Test
    fun resolveShowListAndResolveShowWorkspaceBack() {
        val collapsedCode = codeVisit(expanded = false)
        val expandedCode = codeVisit(expanded = true)
        assertTrue(
            resolveShowList(collapsedCode, false, wide = true, false, WorkspaceTarget.Chat("c1")),
        )
        assertFalse(
            resolveShowList(expandedCode, false, wide = true, false, WorkspaceTarget.Chat("c1")),
        )
        assertFalse(resolveShowList(collapsedCode, false, wide = false, true, WorkspaceTarget.List))
        assertFalse(
            resolveShowList(null, phoneHubDetailVisible = true, false, true, WorkspaceTarget.List),
        )
        assertTrue(
            resolveShowList(
                null,
                false,
                wide = false,
                workspaceSearchOpen = true,
                WorkspaceTarget.Chat("c1"),
            ),
        )
        assertFalse(
            resolveShowList(
                null,
                false,
                wide = false,
                workspaceSearchOpen = false,
                WorkspaceTarget.Chat("c1"),
            ),
        )

        assertTrue(
            resolveShowWorkspaceBack(
                hasLinkedFrom = false,
                hasRecoveryNewChatOrigin = true,
                artifactSource = null,
                chatFromWorkflows = false,
                target = WorkspaceTarget.NewChat(null),
                forYouReturnThread = null,
                wide = true,
                workspaceSearchOpen = false,
            ),
        )
        assertFalse(
            resolveShowWorkspaceBack(
                hasLinkedFrom = false,
                hasRecoveryNewChatOrigin = true,
                artifactSource = null,
                chatFromWorkflows = false,
                target = WorkspaceTarget.Chat("c1"),
                forYouReturnThread = "other",
                wide = true,
                workspaceSearchOpen = false,
            ),
        )
        assertTrue(
            resolveShowWorkspaceBack(
                hasLinkedFrom = false,
                hasRecoveryNewChatOrigin = false,
                artifactSource = null,
                chatFromWorkflows = false,
                target = WorkspaceTarget.Chat("c1"),
                forYouReturnThread = "c1",
                wide = true,
                workspaceSearchOpen = false,
            ),
        )
        assertTrue(
            resolveShowWorkspaceBack(
                hasLinkedFrom = false,
                hasRecoveryNewChatOrigin = false,
                artifactSource = null,
                chatFromWorkflows = false,
                target = WorkspaceTarget.Chat("c1"),
                forYouReturnThread = null,
                wide = false,
                workspaceSearchOpen = false,
            ),
        )
    }

    @Test
    fun resolveSelectedHubDetailActiveKindAndConnectorBrowseFilter() {
        assertEquals(
            HubDetailKind.Workflow,
            resolveSelectedHubDetail("wf-1", "github", "art-1"),
        )
        assertEquals(
            HubDetailKind.Connector,
            resolveSelectedHubDetail(null, "github", "art-1"),
        )
        assertEquals(
            HubDetailKind.Artifact,
            resolveSelectedHubDetail(null, null, "art-1"),
        )
        assertNull(resolveSelectedHubDetail(null, null, null))

        assertEquals(
            HubDetailKind.Workflow,
            resolveActiveHubDetailKind(
                selectedHubDetail = null,
                workspaceSearchOpen = true,
                wide = true,
                searchType = WorkspaceSearchType.Workflows,
                managingChatConnectors = false,
            ),
        )
        assertEquals(
            HubDetailKind.Connector,
            resolveActiveHubDetailKind(
                selectedHubDetail = null,
                workspaceSearchOpen = true,
                wide = true,
                searchType = WorkspaceSearchType.All,
                managingChatConnectors = true,
            ),
        )
        assertNull(
            resolveActiveHubDetailKind(
                selectedHubDetail = null,
                workspaceSearchOpen = true,
                wide = false,
                searchType = WorkspaceSearchType.Artifacts,
                managingChatConnectors = false,
            ),
        )

        assertNull(
            resolveConnectorBrowseFilter(
                workspaceSearchOpen = false,
                searchType = WorkspaceSearchType.Connectors,
                keyword = "git",
                connectedOnly = false,
                category = "dev",
            ),
        )
        assertEquals(
            ConnectorBrowseFilter.of("", "dev"),
            resolveConnectorBrowseFilter(
                workspaceSearchOpen = true,
                searchType = WorkspaceSearchType.Connectors,
                keyword = "git",
                connectedOnly = true,
                category = "dev",
            ),
        )
        assertEquals(
            ConnectorBrowseFilter.of("git", null),
            resolveConnectorBrowseFilter(
                workspaceSearchOpen = true,
                searchType = WorkspaceSearchType.All,
                keyword = "git",
                connectedOnly = false,
                category = "dev",
            ),
        )
        assertNull(
            resolveConnectorBrowseFilter(
                workspaceSearchOpen = true,
                searchType = WorkspaceSearchType.All,
                keyword = "",
                connectedOnly = false,
                category = "dev",
            ),
        )
    }

    @Test
    fun resolveOuterScreenPriorityAndDepth() {
        val directWorkflow = WorkflowsRoute(mode = WorkflowsMode.Directory, id = "wf-1")
        val fromWorkflow =
            resolveOuterScreen(
                directConnectorSlug = "github",
                workflowConnectorVisit = WorkflowConnectorVisit("github", "rule-1"),
                chatConnectorVisit = ChatConnectorVisit("thread:c1", "slack", "acc-1"),
                initialConnectorPermissions = false,
                showingDirectWorkflow = true,
                workflowRoute = directWorkflow,
                settings = SettingsDestination.Overview,
                workflowDepth = 3,
                workspaceDepth = 4,
                searchOpen = false,
                managingChatConnectors = false,
            )
        assertEquals(
            WorkspaceScreen.DirectConnector(
                "github",
                accountId = null,
                depth = 4,
                openPermissions = false,
            ),
            fromWorkflow,
        )

        val fromChat =
            resolveOuterScreen(
                directConnectorSlug = "slack",
                workflowConnectorVisit = null,
                chatConnectorVisit = ChatConnectorVisit("thread:c1", "slack", "acc-1", true),
                initialConnectorPermissions = true,
                showingDirectWorkflow = false,
                workflowRoute = WorkflowsRoute(),
                settings = null,
                workflowDepth = 1,
                workspaceDepth = 2,
                searchOpen = false,
                managingChatConnectors = false,
            )
        assertEquals(
            WorkspaceScreen.DirectConnector(
                "slack",
                accountId = "acc-1",
                depth = 3,
                openPermissions = true,
            ),
            fromChat,
        )

        assertEquals(
            WorkspaceScreen.DirectWorkflow(directWorkflow, 3),
            resolveOuterScreen(
                directConnectorSlug = null,
                workflowConnectorVisit = null,
                chatConnectorVisit = null,
                initialConnectorPermissions = false,
                showingDirectWorkflow = true,
                workflowRoute = directWorkflow,
                settings = SettingsDestination.Account,
                workflowDepth = 3,
                workspaceDepth = 0,
                searchOpen = false,
                managingChatConnectors = false,
            ),
        )
        assertEquals(
            WorkspaceScreen.Settings(SettingsDestination.Account, 2),
            resolveOuterScreen(
                directConnectorSlug = null,
                workflowConnectorVisit = null,
                chatConnectorVisit = null,
                initialConnectorPermissions = false,
                showingDirectWorkflow = false,
                workflowRoute = WorkflowsRoute(),
                settings = SettingsDestination.Account,
                workflowDepth = 1,
                workspaceDepth = 2,
                searchOpen = false,
                managingChatConnectors = false,
            ),
        )
    }

    @Test
    fun buildOuterBackStackForDirectToolsSettingsAndWorkflowChat() {
        val directWorkflow = WorkflowsRoute(mode = WorkflowsMode.Directory, id = "wf-1")
        val directConnector =
            WorkspaceScreen.DirectConnector(
                "github",
                accountId = null,
                depth = 2,
                openPermissions = false,
            )
        assertEquals(
            listOf(
                WorkspaceScreen.Workspace(0),
                WorkspaceScreen.DirectWorkflow(directWorkflow, 1),
                directConnector,
            ),
            buildOuterBackStack(
                screen = directConnector,
                workflowConnectorVisit = WorkflowConnectorVisit("github", null),
                workflowRoute = directWorkflow,
                workflowOriginSearchOpen = false,
                searchOpen = false,
                managingChatConnectors = false,
                workflowDepth = 1,
                workspaceDepth = 0,
                settingsReturnDirectly = false,
                chatFromWorkflows = false,
                wide = false,
            ),
        )

        val licenseDetail = WorkspaceScreen.Settings(SettingsDestination.OpenSourceLicenseDetail, 0)
        assertEquals(
            listOf(
                WorkspaceScreen.Workspace(0),
                WorkspaceScreen.Settings(SettingsDestination.Overview, 0),
                WorkspaceScreen.Settings(SettingsDestination.OpenSourceLicenses, 0),
                licenseDetail,
            ),
            buildOuterBackStack(
                screen = licenseDetail,
                workflowConnectorVisit = null,
                workflowRoute = WorkflowsRoute(),
                workflowOriginSearchOpen = false,
                searchOpen = false,
                managingChatConnectors = false,
                workflowDepth = 1,
                workspaceDepth = 0,
                settingsReturnDirectly = false,
                chatFromWorkflows = false,
                wide = false,
            ),
        )
        assertEquals(
            listOf(
                WorkspaceScreen.Workspace(0),
                WorkspaceScreen.Settings(SettingsDestination.OpenSourceLicenses, 0),
                licenseDetail,
            ),
            buildOuterBackStack(
                screen = licenseDetail,
                workflowConnectorVisit = null,
                workflowRoute = WorkflowsRoute(),
                workflowOriginSearchOpen = false,
                searchOpen = false,
                managingChatConnectors = false,
                workflowDepth = 1,
                workspaceDepth = 0,
                settingsReturnDirectly = true,
                chatFromWorkflows = false,
                wide = false,
            ),
        )

        val workflowChat = WorkspaceScreen.Workspace(2)
        val chatRoute = WorkflowsRoute(mode = WorkflowsMode.Chat, id = "wf-1")
        assertEquals(
            listOf(
                WorkspaceScreen.DirectWorkflow(
                    WorkflowsRoute(mode = WorkflowsMode.Directory, id = "wf-1"),
                    1,
                ),
                workflowChat,
            ),
            buildOuterBackStack(
                screen = workflowChat,
                workflowConnectorVisit = null,
                workflowRoute = chatRoute,
                workflowOriginSearchOpen = false,
                searchOpen = false,
                managingChatConnectors = false,
                workflowDepth = 1,
                workspaceDepth = 2,
                settingsReturnDirectly = false,
                chatFromWorkflows = true,
                wide = false,
            ),
        )
    }

    @Test
    fun resolveContextualBackPageAndBuildDetailBackStack() {
        val recoveryOrigin = WorkspaceNavigation(target = WorkspaceTarget.Chat("chat-origin"))
        assertNull(
            resolveContextualBackPage(
                hasLinkedFrom = true,
                recoveryNewChatOrigin = recoveryOrigin,
                target = WorkspaceTarget.NewChat(null),
                returnsToForYou = true,
                artifactSource = "chat-a",
                mainPage = mainPage,
            ),
        )
        assertEquals(
            mainPage(WorkspaceTarget.Chat("chat-origin")),
            resolveContextualBackPage(
                hasLinkedFrom = false,
                recoveryNewChatOrigin = recoveryOrigin,
                target = WorkspaceTarget.NewChat(null),
                returnsToForYou = true,
                artifactSource = "chat-a",
                mainPage = mainPage,
            ),
        )
        assertEquals(
            WorkspaceDetailPage.Hub(HubDetailKind.Artifact),
            resolveContextualBackPage(
                hasLinkedFrom = false,
                recoveryNewChatOrigin = null,
                target = WorkspaceTarget.Chat("chat-a"),
                returnsToForYou = false,
                artifactSource = "chat-a",
                mainPage = mainPage,
            ),
        )

        val ancestor = WorkspaceDetailRoute(mainPage(WorkspaceTarget.ForYou), 0, 0)
        val mainRoute = WorkspaceDetailRoute(mainPage(WorkspaceTarget.Chat("chat-a")), 0, 0)
        val resourcesPage = WorkspaceDetailPage.Resources("chat-a")
        val resourcesRoute = WorkspaceDetailRoute(resourcesPage, 0, 0)
        assertEquals(
            listOf(ancestor, mainRoute, resourcesRoute),
            buildDetailBackStack(resourcesPage, resourcesRoute, mainRoute, listOf(ancestor)),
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
        val plain =
            ConversationLinkReturn(
                navigation = WorkspaceNavigation(target = WorkspaceTarget.Chat("chat-a")),
                threadId = "chat-a",
                source = ConversationLinkSource("k1", null),
            )
        assertNull(
            resolveLinkReturnPage(
                entry = plain,
                hasVisibleChat = { false },
                unavailableHistoryThreads = emptySet(),
                hasChatArtifacts = true,
                hasChats = true,
                retainedExternalImageId = { null },
                activePreviewInitialLink = { null },
                knownArtifactKind = { _, _ -> null },
                mainPage = mainPage,
            ),
        )
        assertNull(
            resolveLinkReturnPage(
                entry = plain,
                hasVisibleChat = { true },
                unavailableHistoryThreads = setOf("chat-a"),
                hasChatArtifacts = true,
                hasChats = true,
                retainedExternalImageId = { null },
                activePreviewInitialLink = { null },
                knownArtifactKind = { _, _ -> null },
                mainPage = mainPage,
            ),
        )
        assertEquals(
            mainPage(WorkspaceTarget.Chat("chat-a")),
            resolveLinkReturnPage(
                entry = plain,
                hasVisibleChat = { true },
                unavailableHistoryThreads = emptySet(),
                hasChatArtifacts = true,
                hasChats = true,
                retainedExternalImageId = { null },
                activePreviewInitialLink = { null },
                knownArtifactKind = { _, _ -> null },
                mainPage = mainPage,
            ),
        )

        val visit =
            ArtifactPreviewVisit("chat-a", listOf(ArtifactPreviewEntry("artifact://1", "a")), 0)
        val resourcesEntry =
            plain.copy(
                navigation = WorkspaceNavigation(chatResourcesId = "chat-a"),
                fromPreview = true,
                preview = visit,
            )
        assertEquals(
            WorkspaceDetailPage.Resources("chat-a", retainedPreviewVisit = visit),
            resolveLinkReturnPage(
                entry = resourcesEntry,
                hasVisibleChat = { true },
                unavailableHistoryThreads = emptySet(),
                hasChatArtifacts = true,
                hasChats = true,
                retainedExternalImageId = { null },
                activePreviewInitialLink = { null },
                knownArtifactKind = { _, _ -> null },
                mainPage = mainPage,
            ),
        )
        assertNull(
            resolveLinkReturnPage(
                entry = resourcesEntry,
                hasVisibleChat = { true },
                unavailableHistoryThreads = emptySet(),
                hasChatArtifacts = false,
                hasChats = true,
                retainedExternalImageId = { null },
                activePreviewInitialLink = { null },
                knownArtifactKind = { _, _ -> null },
                mainPage = mainPage,
            ),
        )
    }

    @Test
    fun resolveLinkReturnPageHandlesInlineArtifactExternalImageAndMermaid() {
        val externalEntry =
            ConversationLinkReturn(
                navigation =
                    WorkspaceNavigation(
                        target = WorkspaceTarget.Chat("chat-a"),
                        chatArtifactLink = RetainedExternalImagePreview,
                    ),
                threadId = "chat-a",
                source = ConversationLinkSource("k1", null),
            )
        assertNull(
            resolveLinkReturnPage(
                entry = externalEntry,
                hasVisibleChat = { true },
                unavailableHistoryThreads = emptySet(),
                hasChatArtifacts = true,
                hasChats = true,
                retainedExternalImageId = { null },
                activePreviewInitialLink = { null },
                knownArtifactKind = { _, _ -> null },
                mainPage = mainPage,
            ),
        )
        val resolvedExternal =
            resolveLinkReturnPage(
                entry = externalEntry,
                hasVisibleChat = { true },
                unavailableHistoryThreads = emptySet(),
                hasChatArtifacts = true,
                hasChats = true,
                retainedExternalImageId = { "https://img.example/1.png" },
                activePreviewInitialLink = { null },
                knownArtifactKind = { _, _ -> ArtifactKind.Image },
                mainPage = mainPage,
            )
                as WorkspaceDetailPage.InlineArtifact
        assertEquals("https://img.example/1.png", resolvedExternal.link)
        assertTrue(resolvedExternal.opensImage)

        val mermaidEntry =
            externalEntry.copy(
                navigation =
                    WorkspaceNavigation(
                        target = WorkspaceTarget.Chat("chat-a"),
                        chatArtifactLink = MermaidChatImageSource,
                    ),
            )
        assertNull(
            resolveLinkReturnPage(
                entry = mermaidEntry,
                hasVisibleChat = { true },
                unavailableHistoryThreads = emptySet(),
                hasChatArtifacts = true,
                hasChats = true,
                retainedExternalImageId = { null },
                activePreviewInitialLink = { MermaidChatImageSource },
                knownArtifactKind = { _, _ -> ArtifactKind.Image },
                mainPage = mainPage,
            ),
        )
        val mermaidVisit =
            ArtifactPreviewVisit(
                threadId = "chat-a",
                entries = listOf(ArtifactPreviewEntry(MermaidChatImageSource, "diagram")),
                start = 0,
            )
        val resolvedMermaid =
            resolveLinkReturnPage(
                entry = mermaidEntry.copy(preview = mermaidVisit),
                hasVisibleChat = { true },
                unavailableHistoryThreads = emptySet(),
                hasChatArtifacts = true,
                hasChats = true,
                retainedExternalImageId = { null },
                activePreviewInitialLink = { MermaidChatImageSource },
                knownArtifactKind = { _, _ -> null },
                mainPage = mainPage,
            )
                as WorkspaceDetailPage.InlineArtifact
        assertEquals(mermaidVisit, resolvedMermaid.visit)
    }

    @Test
    fun resolveUnderlayMainBackStateComputesBackAndPreviewLabel() {
        val recoveryOrigin =
            WorkspaceNavigation(
                target = WorkspaceTarget.Chat("chat-a"),
                artifacts = ArtifactsDestination(sourceId = "chat-a"),
            )
        assertEquals(
            UnderlayMainBackState(showsBack = true, usePreviewBackLabel = true),
            resolveUnderlayMainBackState(
                pageTarget = WorkspaceTarget.Chat("chat-a"),
                currentTarget = WorkspaceTarget.NewChat(null),
                wide = true,
                recoveryNewChatOrigin = recoveryOrigin,
                linkReturns = emptyList(),
                chatFromWorkflows = false,
            ),
        )

        val rootFromPreview =
            ConversationLinkReturn(
                navigation = WorkspaceNavigation(target = WorkspaceTarget.Chat("chat-a")),
                threadId = "chat-a",
                source = ConversationLinkSource("k1", null),
                fromPreview = true,
            )
        val secondHop =
            ConversationLinkReturn(
                navigation = WorkspaceNavigation(target = WorkspaceTarget.Chat("chat-b")),
                threadId = "chat-b",
                source = ConversationLinkSource("k2", null),
            )
        assertEquals(
            UnderlayMainBackState(showsBack = true, usePreviewBackLabel = true),
            resolveUnderlayMainBackState(
                pageTarget = WorkspaceTarget.Chat("chat-b"),
                currentTarget = WorkspaceTarget.Chat("chat-c"),
                wide = true,
                recoveryNewChatOrigin = null,
                linkReturns = listOf(rootFromPreview, secondHop),
                chatFromWorkflows = false,
            ),
        )
    }

    @Test
    fun resolveWorkspaceDetailPageRespectsSubpagePrecedenceAndMissingConversation() {
        val main = mainPage(WorkspaceTarget.Chat("chat-1"))
        val code = codeVisit(expanded = false)
        val draft =
            ChatDraftPreviewVisit(
                draftKey = "draft-1",
                target = ChatDraftPreviewTarget.Images(listOf("img-1"), 0),
                restoreKeyboard = false,
            )
        val find =
            ConversationFindVisit(
                transcript = null,
                rows = emptyList(),
                artifactCards = false,
                restoreActionsFocus = false,
                threadId = "chat-1",
            )

        assertEquals(
            WorkspaceDetailPage.Hub(HubDetailKind.Workflow),
            resolveWorkspaceDetailPage(
                activeHubDetailKind = HubDetailKind.Workflow,
                paneCodeVisit = code,
                inlineArtifactStateKey = "key",
                inlineArtifactLink = "artifact://1",
                inlineArtifactThreadId = "chat-1",
                inlineArtifactVisit = null,
                openingInlineImage = false,
                draftPreviewVisit = draft,
                conversationMissing = false,
                resourcesId = "chat-1",
                activeFindVisit = find,
                mainDetailPage = main,
            ),
        )
        assertEquals(
            WorkspaceDetailPage.FullCode(code),
            resolveWorkspaceDetailPage(
                activeHubDetailKind = null,
                paneCodeVisit = code,
                inlineArtifactStateKey = "key",
                inlineArtifactLink = "artifact://1",
                inlineArtifactThreadId = "chat-1",
                inlineArtifactVisit = null,
                openingInlineImage = false,
                draftPreviewVisit = draft,
                conversationMissing = false,
                resourcesId = "chat-1",
                activeFindVisit = find,
                mainDetailPage = main,
            ),
        )
        assertEquals(
            WorkspaceDetailPage.Resources("chat-1"),
            resolveWorkspaceDetailPage(
                activeHubDetailKind = null,
                paneCodeVisit = null,
                inlineArtifactStateKey = "key",
                inlineArtifactLink = "artifact://1",
                inlineArtifactThreadId = "chat-1",
                inlineArtifactVisit = null,
                openingInlineImage = false,
                draftPreviewVisit = draft,
                conversationMissing = true,
                resourcesId = "chat-1",
                activeFindVisit = find,
                mainDetailPage = main,
            ),
        )
        assertEquals(
            WorkspaceDetailPage.Find(find),
            resolveWorkspaceDetailPage(
                activeHubDetailKind = null,
                paneCodeVisit = null,
                inlineArtifactStateKey = null,
                inlineArtifactLink = null,
                inlineArtifactThreadId = null,
                inlineArtifactVisit = null,
                openingInlineImage = false,
                draftPreviewVisit = null,
                conversationMissing = false,
                resourcesId = null,
                activeFindVisit = find,
                mainDetailPage = main,
            ),
        )
    }

    @Test
    fun predictiveAndFallbackBackPredicatesAndStepResolution() {
        assertTrue(
            isPhoneDetailReturnsToStart(
                phonePage = true,
                target = WorkspaceTarget.Chat("c1"),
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
                hasRecoveryNewChatOrigin = false,
                chatFromWorkflows = false,
            ),
        )
        assertFalse(
            isPhoneDetailReturnsToStart(
                phonePage = true,
                target = WorkspaceTarget.NewChat(null),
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
                hasRecoveryNewChatOrigin = true,
                chatFromWorkflows = false,
            ),
        )

        assertTrue(
            isSearchPredictiveBackEnabled(
                searchOwnsFallbackBack = true,
                selectedHubDetail = null,
                managingChatConnectors = false,
                showList = true,
                hasActiveShare = false,
                hasCodeVisit = false,
                wide = true,
                hasFindVisit = true,
                hasResources = false,
                hasInlineArtifact = false,
                hasDraftPreview = false,
                workflowGuards =
                    WorkspaceWorkflowGuards(editing = true, dirty = false, writing = false),
            ),
        )
        assertFalse(
            isSearchPredictiveBackEnabled(
                searchOwnsFallbackBack = true,
                selectedHubDetail = null,
                managingChatConnectors = false,
                showList = true,
                hasActiveShare = false,
                hasCodeVisit = false,
                wide = false,
                hasFindVisit = true,
                hasResources = false,
                hasInlineArtifact = false,
                hasDraftPreview = false,
                workflowGuards = null,
            ),
        )
        assertFalse(
            isSearchPredictiveBackEnabled(
                searchOwnsFallbackBack = true,
                selectedHubDetail = null,
                managingChatConnectors = false,
                showList = true,
                hasActiveShare = false,
                hasCodeVisit = false,
                wide = true,
                hasFindVisit = false,
                hasResources = false,
                hasInlineArtifact = false,
                hasDraftPreview = false,
                workflowGuards =
                    WorkspaceWorkflowGuards(editing = true, dirty = true, writing = false),
            ),
        )

        assertTrue(
            isFallbackBackEnabled(
                directTool = false,
                hasActiveShare = false,
                hasOuterBackAction = false,
                hasPanePredictiveBack = false,
                hasDetailBackAction = false,
                searchPredictiveBackEnabled = false,
                connectorPermissionsOpen = false,
                hubWorkflowHandlesBack = false,
                codeVisible = false,
                hasSettings = false,
                showWorkspaceBack = true,
                searchActive = false,
                hasFindVisit = false,
            ),
        )
        assertFalse(
            isFallbackBackEnabled(
                directTool = false,
                hasActiveShare = false,
                hasOuterBackAction = true,
                hasPanePredictiveBack = false,
                hasDetailBackAction = false,
                searchPredictiveBackEnabled = false,
                connectorPermissionsOpen = false,
                hubWorkflowHandlesBack = false,
                codeVisible = true,
                hasSettings = false,
                showWorkspaceBack = true,
                searchActive = false,
                hasFindVisit = false,
            ),
        )

        assertEquals(
            WorkspaceFallbackBackStep.CloseCodeReader,
            resolveFallbackBackStep(true, true, HubDetailKind.Artifact, true),
        )
        assertEquals(
            WorkspaceFallbackBackStep.CloseHubArtifactDetail,
            resolveFallbackBackStep(false, true, HubDetailKind.Artifact, true),
        )
        assertEquals(
            WorkspaceFallbackBackStep.CloseHubConnectorDetail,
            resolveFallbackBackStep(false, true, HubDetailKind.Connector, true),
        )
        assertEquals(
            WorkspaceFallbackBackStep.CloseSearch,
            resolveFallbackBackStep(false, true, null, true),
        )
        assertEquals(
            WorkspaceFallbackBackStep.Back,
            resolveFallbackBackStep(false, false, null, false),
        )
    }

    private fun codeVisit(expanded: Boolean): ConversationCodeVisit =
        ConversationCodeVisit(
            threadId = "chat-1",
            target = ConversationCodeTarget("m1", 0, "0"),
            anchor = null,
            previewOffsetPx = 0,
            expanded = expanded,
        )
}
