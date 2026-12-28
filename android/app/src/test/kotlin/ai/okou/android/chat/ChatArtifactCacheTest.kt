package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.artifacts.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ChatArtifactCacheTest : ChatCacheStoreFixture() {
    private val first = ArtifactItem("first", "First", ArtifactKind.File, 2_000)
    private val second = ArtifactItem("second", "Second", ArtifactKind.Presentation, 1_000)
    private val prefix = ConfirmedArtifactCatalog(ArtifactPage(listOf(first), "page-2"), 3_000)
    private val all = prefix.copy(page = ArtifactPage(listOf(first, second), null))

    @Test
    fun artifactCatalogReopensConfirmedItemsCursorAndEmptyResultOnlyInTheirAuthorizedScope() =
        runTest {
            val root = temporary.newFolder()
            val empty = ConfirmedArtifactCatalog(ArtifactPage(emptyList(), null), 4_000)
            val items =
                listOf(
                    RelatedChatResource(CHAT_PROJECT, "Related chat", CHAT_DATE, true),
                )
            val relations = ConfirmedRelatedChats(created = ConfirmedRelatedChatRead(items, 4_000))
            val workflows =
                ConfirmedWorkflowResources(listOf(WorkflowResource("workflow", "Release")), 5_000)
            withArtifactCache(root) { artifacts ->
                assertNull(artifacts.loadArtifactCatalog(CHAT_PERSONAL))
                artifacts.saveArtifactCatalog(CHAT_PERSONAL, prefix, appendedTo = null)
                artifacts.saveArtifactCatalog(CHAT_PERSONAL, all, appendedTo = prefix)
                artifacts.saveArtifactCatalog(CHAT_PROJECT, empty, appendedTo = null)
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
                assertNull("$owner", artifacts.loadArtifactCatalog(CHAT_PERSONAL))
                assertNull("$owner", artifacts.loadRelatedResources(CHAT_PERSONAL))
                assertNull("$owner", artifacts.loadWorkflowResources())
            }
            reopened.withLease(identity.copy(sessionId = "new")) {
                val artifacts = ChatArtifactCache(it)
                assertEquals(all, artifacts.loadArtifactCatalog(CHAT_PERSONAL))
                assertEquals(relations, artifacts.loadRelatedResources(CHAT_PERSONAL))
                assertEquals(workflows, artifacts.loadWorkflowResources())
                artifacts.saveRelatedResources(CHAT_PERSONAL, null)
                assertNull(artifacts.loadRelatedResources(CHAT_PERSONAL))
                assertEquals(workflows, artifacts.loadWorkflowResources())
                artifacts.deleteRelatedResources(CHAT_PERSONAL)
                assertNull(artifacts.loadRelatedResources(CHAT_PERSONAL))
                assertEquals(workflows, artifacts.loadWorkflowResources())
                artifacts.saveWorkflowResources(null)
                assertNull(artifacts.loadWorkflowResources())
                assertEquals(empty, artifacts.loadArtifactCatalog(CHAT_PROJECT))
                artifacts.invalidateArtifactCatalogs(setOf(second.id))
                assertNull(artifacts.loadArtifactCatalog(CHAT_PERSONAL))
                assertEquals(empty, artifacts.loadArtifactCatalog(CHAT_PROJECT))
                artifacts.saveArtifactCatalog(CHAT_PERSONAL, prefix, appendedTo = null)
                artifacts.deleteArtifactCatalog(CHAT_PERSONAL)
                assertNull(artifacts.loadArtifactCatalog(CHAT_PERSONAL))
                assertEquals(empty, artifacts.loadArtifactCatalog(CHAT_PROJECT))
                artifacts.deleteArtifactCatalog()
                assertNull(artifacts.loadArtifactCatalog(CHAT_PROJECT))
            }
        }

    @Test
    fun artifactAppendWritesOnlyTheTailWhenTheStoredPrefixMatches() = runTest {
        val root = temporary.newFolder()
        withArtifactCache(root) { it.saveArtifactCatalog(CHAT_PERSONAL, prefix, appendedTo = null) }
        // Make a redundant rewrite observable even when it would restore identical rows.
        execSql(
            root,
            "CREATE TRIGGER keep_prefix BEFORE INSERT ON chat_artifact_items " +
                "WHEN NEW.position = 0 BEGIN SELECT RAISE(ABORT, 'rewrote prefix'); END",
        )
        withArtifactCache(root) { it.saveArtifactCatalog(CHAT_PERSONAL, all, appendedTo = prefix) }
        withArtifactCache(root) { assertEquals(all, it.loadArtifactCatalog(CHAT_PERSONAL)) }
    }

    @Test
    fun artifactAppendReplacesTheWholePageWhenTheStoredPrefixHasChanged() = runTest {
        val previous = prefix.copy(page = prefix.page.copy(items = listOf(first.copy(id = "old"))))
        val store = cache()

        for ((owner, stored) in
            listOf(
                identity.copy(authorizationScope = "admin") to previous,
                identity to previous.copy(confirmedAt = 2_999),
                identity to previous.copy(page = previous.page.copy(nextCursor = "other")),
            )) {
            store.withLease(owner) {
                ChatArtifactCache(it).saveArtifactCatalog(CHAT_PERSONAL, stored, appendedTo = null)
            }
            store.withLease {
                val artifacts = ChatArtifactCache(it)
                artifacts.saveArtifactCatalog(CHAT_PERSONAL, all, appendedTo = prefix)
                assertEquals("$owner $stored", all, artifacts.loadArtifactCatalog(CHAT_PERSONAL))
            }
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

    @Test
    fun freshRelationsCanReplaceAnUnreadableCacheAndPreserveEachOthersData() = runTest {
        val root = temporary.newFolder()
        val workflows =
            ConfirmedWorkflowResources(listOf(WorkflowResource("workflow", "Release")), 5_000)
        val related = ConfirmedRelatedChats(created = ConfirmedRelatedChatRead(emptyList(), 6_000))
        withArtifactCache(root) {
            it.saveRelatedResources(CHAT_PERSONAL, related)
            it.saveWorkflowResources(workflows)
        }
        execSql(root, "UPDATE chat_related_resources SET payload = '{'")

        withArtifactCache(root) {
            assertNull(it.loadRelatedResources(CHAT_PERSONAL))
            assertEquals(workflows, it.loadWorkflowResources())
            it.saveRelatedResources(CHAT_PERSONAL, related)
        }
        withArtifactCache(root) {
            assertEquals(related, it.loadRelatedResources(CHAT_PERSONAL))
            assertEquals(workflows, it.loadWorkflowResources())
        }
    }
}
