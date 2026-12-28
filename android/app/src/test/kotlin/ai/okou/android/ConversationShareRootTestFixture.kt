package ai.okou.android

import androidx.compose.ui.test.*
import okhttp3.mockwebserver.*

internal abstract class ConversationShareRootTestFixture : ArtifactCatalogRootTestFixture() {
    private val inPanel = inTag("conversation_share_panel")

    protected fun panelBack() = node(hasContentDescription("Back") and inPanel)

    protected fun scrollClick(label: String) = text(label).scrollAndClick()

    protected fun interceptSharedThreadPut(
        handler: (RecordedRequest, (RecordedRequest) -> MockResponse?) -> MockResponse?,
    ) {
        interceptCommands { req, respond ->
            val path = req.requestUrl?.encodedPath.orEmpty()
            if (req.method == "PUT" && path.startsWith("/api/shared-threads/"))
                handler(req, respond)
            else respond(req)
        }
    }

    protected fun openAccess(awaitTitle: Boolean = false) {
        tag("conversation_share_access").scrollAndClick()
        if (awaitTitle) awaitText("Manage access")
    }

    protected fun createAndAwaitLink() {
        text("Create link").clickAndExpect { awaitText("Link created") }
    }

    protected fun closeToDraft() {
        text("Done").clickAndExpect { awaitText("Keep this draft") }
    }

    protected fun openReplyLink(
        sharing: ConversationShareApiFixture = ConversationShareApiFixture(app.fixture),
        audience: String? = null,
    ): ConversationShareApiFixture = sharing.also {
        openReplyPreview()
        if (audience != null) scrollClick(audience)
        panelAction("Create link").clickAndExpect { awaitText("Link created") }
    }

    protected fun openReplyPreview() {
        openConversation()
        desc("Share reply").performClick()
        // The reply preview prepares its selection off the main thread.
        awaitText("Create link")
    }

    protected fun linkAccess(scope: String) =
        compose.onNode(hasTestTag("conversation_share_access") and hasText(scope))

    protected fun assertPreviewMessages(vararg labels: String) {
        val preview = tag("conversation_share_review_content")
        val ancestor = inTag("conversation_share_review_content")
        labels.forEach {
            preview.performScrollToNode(hasText(it))
            node(hasText(it) and ancestor).assertIsDisplayed()
        }
    }

    protected fun panelAction(label: String) = node(hasText(label) and hasClickAction() and inPanel)

    protected fun assertScopeDescriptions() {
        awaitText("Who can view")
        listOf(
                "Only me" to "Only you can open this link.",
                "People in this workspace" to "Members of Workspace A can open this link.",
                "Anyone with the link" to "Anyone with this link can open it.",
            )
            .forEach { (scope, desc) ->
                node(hasText(scope) and hasText(desc)).scrollAndAssertDisplayed()
            }
    }

    protected fun startSelection(selectAll: Boolean = false) =
        ConversationShareApiFixture(app.fixture).also { openShareSelection(selectAll) }

    protected fun openShareSelection(selectAll: Boolean = false) {
        openConversation()
        startShareSelection()
        if (selectAll) text("Select all").performClick()
    }

    protected fun openConversation() {
        app.responseGate.countDown()
        awaitAnyMatch(hasText("Personal chat")).performClick()
        awaitText(SHARE_ANSWER, partial = true)
        awaitText("Keep this draft")
    }

    protected fun startShareSelection() {
        clickThrough(desc("Chat actions"), text("Share chat"))
        awaitText("0 selected")
    }
}
