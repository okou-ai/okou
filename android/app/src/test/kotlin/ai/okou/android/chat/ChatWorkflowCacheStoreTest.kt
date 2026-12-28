package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.expectFailure
import ai.okou.android.artifacts.*
import ai.okou.android.auth.workspaceStorageKey
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ChatWorkflowCacheStoreTest : ChatCacheStoreFixture() {
    private val launch =
        ConfirmedWorkflowResources(listOf(WorkflowResource("wf-launch", "Launch")), 5_000)
    private val emptyWorkflows = ConfirmedWorkflowResources(emptyList(), 6_000)
    private val otherWorkflow =
        ConfirmedWorkflowResources(listOf(WorkflowResource("wf-other", "Other")), 7_000)

    @Test
    fun workspaceWorkflowCacheInvalidatesAcrossChatsAndPreservesUnrelatedSectionsAndAccounts() =
        runTest {
            val root = temporary.newFolder()
            val artifact = ArtifactItem("art-1", "Summary", ArtifactKind.File, 2_000)
            val catalog = ConfirmedArtifactCatalog(ArtifactPage(listOf(artifact), null), 3_000)
            val related =
                ConfirmedRelatedChats(
                    created =
                        ConfirmedRelatedChatRead(
                            listOf(RelatedChatResource(CHAT_PROJECT, "Related", CHAT_DATE, true)),
                            4_000,
                        ),
                )
            val isolatedWorkspaces =
                listOf(
                    identity.copy(userId = "user-b"),
                    identity.copy(workspaceId = "org-b"),
                    identity.copy(apiOrigin = "https://other.okou.ai/"),
                )
            val differentRole = identity.copy(authorizationScope = "admin")

            withArtifactCache(root) { artifacts ->
                artifacts.saveArtifactCatalog(CHAT_PERSONAL, catalog, appendedTo = null)
                artifacts.saveArtifactCatalog(CHAT_PROJECT, catalog, appendedTo = null)
                artifacts.saveRelatedResources(CHAT_PERSONAL, related)
                artifacts.saveRelatedResources(CHAT_PROJECT, related)
                artifacts.saveWorkflowResources(launch)
            }
            withArtifactCache(root, differentRole) { artifacts ->
                assertNull(artifacts.loadWorkflowResources())
            }
            for (owner in isolatedWorkspaces) {
                withArtifactCache(root, owner) { artifacts ->
                    assertNull("$owner", artifacts.loadWorkflowResources())
                    artifacts.saveWorkflowResources(otherWorkflow)
                }
            }

            // Deleting one chat's related resources preserves workspace workflows for other chats.
            withArtifactCache(root) { artifacts ->
                artifacts.deleteRelatedResources(CHAT_PERSONAL)
                artifacts.deleteArtifactCatalog(CHAT_PERSONAL)
                assertEquals(launch, artifacts.loadWorkflowResources())
                assertEquals(related, artifacts.loadRelatedResources(CHAT_PROJECT))
                assertEquals(catalog, artifacts.loadArtifactCatalog(CHAT_PROJECT))
            }

            // Clearing workflows on 403 leaves unrelated sections and other accounts untouched.
            withArtifactCache(root) { it.saveWorkflowResources(null) }
            withArtifactCache(root) { artifacts ->
                assertNull(artifacts.loadWorkflowResources())
                assertEquals(related, artifacts.loadRelatedResources(CHAT_PROJECT))
                assertEquals(catalog, artifacts.loadArtifactCatalog(CHAT_PROJECT))
            }
            for (owner in isolatedWorkspaces) {
                withArtifactCache(root, owner) { artifacts ->
                    assertEquals("$owner", otherWorkflow, artifacts.loadWorkflowResources())
                }
            }

            // An authoritative empty list replaces the workspace snapshot across reopen.
            withArtifactCache(root) { artifacts ->
                artifacts.saveWorkflowResources(launch)
                artifacts.saveWorkflowResources(emptyWorkflows)
            }
            withArtifactCache(root) { artifacts ->
                assertEquals(emptyWorkflows, artifacts.loadWorkflowResources())
            }
        }

    @Test
    fun existingWorkflowFileRestoresTheConfirmedSnapshot() = runTest {
        val root = temporary.newFolder()
        root
            .resolve("${identity.workspaceStorageKey()}-workflows.json")
            .writeText(
                """{"authorization":"member","snapshot":{"items":[{"id":"wf-launch","title":"Launch"}],"confirmedAt":5000}}""",
            )
        withArtifactCache(root) { assertEquals(launch, it.loadWorkflowResources()) }
    }

    @Test
    fun corruptWorkflowCacheFileReturnsNullAndCanBeReplacedWithoutTouchingRelatedChats() = runTest {
        val root = temporary.newFolder()
        val related = ConfirmedRelatedChats(created = ConfirmedRelatedChatRead(emptyList(), 4_000))
        withArtifactCache(root) { artifacts ->
            artifacts.saveRelatedResources(CHAT_PERSONAL, related)
            artifacts.saveWorkflowResources(launch)
        }
        root.resolve("${identity.workspaceStorageKey()}-workflows.json").writeText("{")

        withArtifactCache(root) { artifacts ->
            assertNull(artifacts.loadWorkflowResources())
            assertEquals(related, artifacts.loadRelatedResources(CHAT_PERSONAL))
            artifacts.saveWorkflowResources(otherWorkflow)
        }
        withArtifactCache(root) { artifacts ->
            assertEquals(otherWorkflow, artifacts.loadWorkflowResources())
            assertEquals(related, artifacts.loadRelatedResources(CHAT_PERSONAL))
        }
    }

    @Test
    fun unauthorizedEvictionDeletesActiveLeaseWorkflowsWhileRetiredLeaseCannotMutate() = runTest {
        val root = temporary.newFolder()
        val store = cache(root)
        val authorized = AtomicBoolean(true)
        val first = ChatArtifactCache(store.open(identity) { authorized.get() })
        first.saveWorkflowResources(launch)
        assertEquals(launch, first.loadWorkflowResources())

        authorized.set(false)
        expectFailure<CancellationException> { first.saveWorkflowResources(otherWorkflow) }
        // 401/403 eviction still removes the persisted snapshot while this lease remains active.
        first.saveWorkflowResources(null)
        assertFalse(root.resolve("${identity.workspaceStorageKey()}-workflows.json").exists())

        store.withLease(identity.copy(sessionId = "session-b")) {
            val second = ChatArtifactCache(it)
            second.saveWorkflowResources(launch)
            expectFailure<CancellationException> { first.saveWorkflowResources(null) }
            expectFailure<CancellationException> { first.loadWorkflowResources() }
            assertEquals(launch, second.loadWorkflowResources())
        }
    }
}
