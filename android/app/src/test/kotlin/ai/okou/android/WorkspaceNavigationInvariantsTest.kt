package ai.okou.android

import ai.okou.android.WorkspaceDetailPage as DetailPage
import ai.okou.android.WorkspacePageDirection as Direction
import ai.okou.android.WorkspaceScreen as Screen
import ai.okou.android.chat.*
import ai.okou.android.state.*
import org.junit.Assert.*
import org.junit.Test

internal class WorkspaceNavigationInvariantsTest {
    private fun mainPage(target: WorkspaceTarget) =
        DetailPage.Main(target, (target as? WorkspaceTarget.Chat)?.let { "thread:${it.id}" })

    private val chatA = WorkspaceTarget.Chat("chat-a")

    private val baseMain = detailRoute(mainPage(chatA))
    private val findMatchMain = detailRoute(mainPage(chatA).copy(findMatch = true))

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
    fun sourceJumpBackToSameChatKeepsBothVisitsAndThePreviewBetweenThem() {
        val views =
            listOf(
                DetailPage.Resources(chatA.id),
                DetailPage.InlineArtifact("chat-artifact-link:art-1", "art-1", chatA.id),
            )
        val source = ConversationLinkSource("source-1", null)
        val entry =
            ConversationLinkReturn(
                WorkspaceNavigation(target = chatA),
                chatA.id,
                source,
                fromPreview = true,
            )
        for (view in views) {
            val ancestors =
                buildLinkAncestorRoutes(listOf(entry), 1, 0, baseMain.key, { view }, ::mainPage)
            val destination = baseMain.copy(linkDepth = 1)
            val stack = buildDetailBackStack(destination.page, destination, destination, ancestors)
            assertEquals(listOf(baseMain.page, view, baseMain.page), stack.map { it.page })
            assertEquals(3, stack.map { it.key }.distinct().size)
        }
    }

    @Test
    fun outerSingletonWorkspaceWorkflowRoundTripPreservesSingleKeyAndExplicitDirection() {
        val workflowDir = WorkflowsRoute(mode = WorkflowsMode.Directory, id = "wf-1")
        val workflowChat = WorkflowsRoute(mode = WorkflowsMode.Chat, id = "wf-1")
        val directWorkflow = Screen.DirectWorkflow(workflowDir, depth = 1)
        val wfChatWorkspace = Screen.Workspace(depth = 2)
        val stepWorkflow = testOuterStack(directWorkflow, workflowDir)
        val stepWorkflowChat =
            testOuterStack(wfChatWorkspace, workflowChat, wsDepth = 2, fromWf = true)
        // The repeated workspace cannot supply a prefix direction.
        assertEquals(stepWorkflow.last().key, stepWorkflowChat[stepWorkflowChat.lastIndex - 1].key)
        assertEquals(
            Direction.Push,
            workspaceScreenDirection(stepWorkflow.last(), stepWorkflowChat.last()),
        )
        assertEquals(
            Direction.Pop,
            workspaceScreenDirection(stepWorkflowChat.last(), stepWorkflow.last()),
        )
        val licenses = Screen.Settings(SettingsDestination.OpenSourceLicenses, baseDepth = 2)
        val direct =
            testOuterStack(licenses, workflowChat, wsDepth = 2, direct = true, fromWf = true)
        assertEquals(stepWorkflowChat + licenses, direct)
    }

    @Test
    fun contextualLinksPushAndPopAfterTheReturnHistoryReachesItsLimit() {
        val origin = baseMain.copy(linkDepth = 16)
        val peer = detailRoute(mainPage(WorkspaceTarget.Chat("peer")), linkDepth = 17)
        assertEquals(Direction.Push, workspaceDetailTransition(origin, peer, null))
        assertEquals(Direction.Pop, workspaceDetailTransition(peer, origin, null))
        val selected = peer.copy(linkGeneration = 1)
        assertNull(workspaceDetailTransition(origin, selected, Direction.Pop))
        assertNull(workspaceDetailTransition(origin, selected, null))
    }

    @Test
    fun peerSelectionAnchorAndComposerHandoffUpdateInPlace() {
        val peer = detailRoute(mainPage(WorkspaceTarget.Chat("peer")))
        assertNull(workspaceDetailTransition(baseMain, peer, null))
        val anchored = baseMain.copy(linkDepth = 1)
        assertNull(workspaceDetailTransition(baseMain, anchored, Direction.Push))
        val draft = detailRoute(DetailPage.Main(WorkspaceTarget.NewChat(null), "draft"))
        val confirmed = detailRoute(DetailPage.Main(chatA, "draft"))
        assertEquals(draft.key, confirmed.key)
        assertNull(workspaceDetailTransition(draft, confirmed, null))
    }

    private fun detailRoute(
        page: DetailPage,
        linkDepth: Int = 0,
        linkGeneration: Int = 0,
    ) = WorkspaceDetailRoute(page, linkDepth, linkGeneration)
}
