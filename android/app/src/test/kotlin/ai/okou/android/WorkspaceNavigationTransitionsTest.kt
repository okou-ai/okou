package ai.okou.android

import ai.okou.android.artifacts.*
import ai.okou.android.chat.*
import ai.okou.android.chat.ConversationLinkSource as LinkSource
import ai.okou.android.connectors.*
import ai.okou.android.state.*
import ai.okou.android.state.WorkflowsMode as Mode
import ai.okou.android.state.WorkflowsRoute as Route
import ai.okou.android.state.WorkspaceTarget as Target
import org.junit.Assert.*
import org.junit.Test

internal class WorkspaceNavigationTransitionsTest {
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
