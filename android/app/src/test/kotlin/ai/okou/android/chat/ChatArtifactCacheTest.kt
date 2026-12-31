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
    private val oldPrefix =
        prefix.copy(page = prefix.page.copy(items = listOf(first.copy(id = "old"))))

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
        val advanced = prefix.copy(page = prefix.page.copy(nextCursor = "page-3"))
        withArtifactCache(root) {
            it.saveArtifactCatalog(CHAT_PERSONAL, advanced, appendedTo = prefix)
        }
        withArtifactCache(root) {
            val restored = it.loadArtifactCatalog(CHAT_PERSONAL)
            assertEquals(advanced, restored)
            it.saveArtifactCatalog(CHAT_PERSONAL, all, appendedTo = restored)
        }
        withArtifactCache(root) { assertEquals(all, it.loadArtifactCatalog(CHAT_PERSONAL)) }
    }

    @Test
    fun appendReplacesTheStoredPageWhenTheCursorOrConfirmationTimeDiffers() = runTest {
        val root = temporary.newFolder()
        val otherCursor = oldPrefix.copy(page = oldPrefix.page.copy(nextCursor = "other"))
        val otherTime = oldPrefix.copy(confirmedAt = 2_500)
        withArtifactCache(root) {
            it.saveArtifactCatalog(CHAT_PERSONAL, otherCursor, appendedTo = null)
            it.saveArtifactCatalog(CHAT_PROJECT, otherTime, appendedTo = null)
            it.saveArtifactCatalog(CHAT_PERSONAL, all, appendedTo = prefix)
            it.saveArtifactCatalog(CHAT_PROJECT, all, appendedTo = prefix)
        }
        withArtifactCache(root) {
            assertEquals(all, it.loadArtifactCatalog(CHAT_PERSONAL))
            assertEquals(all, it.loadArtifactCatalog(CHAT_PROJECT))
        }
    }

    @Test
    fun appendCannotReuseAMatchingPrefixFromAnotherAuthorizationScope() = runTest {
        val root = temporary.newFolder()
        val changed = identity.copy(authorizationScope = "different")
        withArtifactCache(root) {
            it.saveArtifactCatalog(CHAT_PERSONAL, oldPrefix, appendedTo = null)
        }
        withArtifactCache(root, changed) {
            assertNull(it.loadArtifactCatalog(CHAT_PERSONAL))
            it.saveArtifactCatalog(CHAT_PERSONAL, all, appendedTo = prefix)
        }
        withArtifactCache(root, changed) {
            assertEquals(all, it.loadArtifactCatalog(CHAT_PERSONAL))
        }
        withArtifactCache(root) { assertNull(it.loadArtifactCatalog(CHAT_PERSONAL)) }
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
