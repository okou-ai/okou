package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.artifacts.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ChatArtifactCacheTest : ChatCacheStoreFixture() {
    @Test
    fun relatedChatsAndWorkflowsReopenOnlyInTheirAuthorizedScope() = runTest {
        val root = temporary.newFolder()
        val items =
            listOf(
                RelatedChatResource(CHAT_PROJECT, "Related chat", CHAT_DATE, true),
            )
        val relations = ConfirmedRelatedChats(created = ConfirmedRelatedChatRead(items, 4_000))
        val workflows =
            ConfirmedWorkflowResources(listOf(WorkflowResource("workflow", "Release")), 5_000)
        withArtifactCache(root) { artifacts ->
            artifacts.saveRelatedResources(CHAT_PERSONAL, relations)
            artifacts.saveWorkflowResources(workflows)
        }
        val reopened = cache(root)
        for (owner in
            listOf(
                identity.copy(workspaceId = "different"),
                identity.copy(userId = "different"),
                identity.copy(authorizationScope = "different"),
            )) reopened.withLease(owner) {
            val artifacts = ChatArtifactCache(it)
            assertNull("$owner", artifacts.loadRelatedResources(CHAT_PERSONAL))
            assertNull("$owner", artifacts.loadWorkflowResources())
        }
        reopened.withLease(identity.copy(sessionId = "new")) {
            val artifacts = ChatArtifactCache(it)
            assertEquals(relations, artifacts.loadRelatedResources(CHAT_PERSONAL))
            assertEquals(workflows, artifacts.loadWorkflowResources())
            artifacts.deleteRelatedResources(CHAT_PERSONAL)
            assertNull(artifacts.loadRelatedResources(CHAT_PERSONAL))
            assertEquals(workflows, artifacts.loadWorkflowResources())
            artifacts.saveWorkflowResources(null)
            assertNull(artifacts.loadWorkflowResources())
        }
    }

    @Test
    fun existingRelatedRowsRestoreOnlyConfirmedSections() = runTest {
        val root = temporary.newFolder()
        val related =
            ConfirmedRelatedChats(communicating = ConfirmedRelatedChatRead(emptyList(), 4_000))
        withArtifactCache(root) {
            it.saveRelatedResources(CHAT_PERSONAL, related)
            it.saveRelatedResources(CHAT_PROJECT, related)
        }
        execSql(
            root,
            """UPDATE chat_related_resources SET payload = '{"communicating":{"items":[],"confirmedAt":4000}}' WHERE threadId = '$CHAT_PERSONAL'""",
            """UPDATE chat_related_resources SET payload = '{"created":null}' WHERE threadId = '$CHAT_PROJECT'""",
        )
        withArtifactCache(root) {
            assertEquals(related, it.loadRelatedResources(CHAT_PERSONAL))
            assertNull(it.loadRelatedResources(CHAT_PROJECT))
        }
    }
}
