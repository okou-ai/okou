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

            cache(root).withLeaseAndCloseStore { lease ->
                lease.saveArtifactCatalog(CHAT_PERSONAL, catalog, appendedTo = null)
                lease.saveArtifactCatalog(CHAT_PROJECT, catalog, appendedTo = null)
                lease.saveRelatedResources(CHAT_PERSONAL, related)
                lease.saveRelatedResources(CHAT_PROJECT, related)
                lease.saveWorkflowResources(launch)
            }
            cache(root).withLeaseAndCloseStore(differentRole) { lease ->
                assertNull(lease.loadWorkflowResources())
            }
            for (owner in isolatedWorkspaces) {
                cache(root).withLeaseAndCloseStore(owner) { lease ->
                    assertNull("$owner", lease.loadWorkflowResources())
                    lease.saveWorkflowResources(otherWorkflow)
                }
            }

            // Deleting one chat's related resources preserves workspace workflows for other chats.
            cache(root).withLeaseAndCloseStore { lease ->
                lease.deleteRelatedResources(CHAT_PERSONAL)
                lease.deleteArtifactCatalog(CHAT_PERSONAL)
                assertEquals(launch, lease.loadWorkflowResources())
                assertEquals(related, lease.loadRelatedResources(CHAT_PROJECT))
                assertEquals(catalog, lease.loadArtifactCatalog(CHAT_PROJECT))
            }

            // Clearing workflows on 403 leaves unrelated sections and other accounts untouched.
            cache(root).withLeaseAndCloseStore { lease -> lease.saveWorkflowResources(null) }
            cache(root).withLeaseAndCloseStore { lease ->
                assertNull(lease.loadWorkflowResources())
                assertEquals(related, lease.loadRelatedResources(CHAT_PROJECT))
                assertEquals(catalog, lease.loadArtifactCatalog(CHAT_PROJECT))
            }
            for (owner in isolatedWorkspaces) {
                cache(root).withLeaseAndCloseStore(owner) { lease ->
                    assertEquals("$owner", otherWorkflow, lease.loadWorkflowResources())
                }
            }

            // An authoritative empty list replaces the workspace snapshot across reopen.
            cache(root).withLeaseAndCloseStore { lease ->
                lease.saveWorkflowResources(launch)
                lease.saveWorkflowResources(emptyWorkflows)
            }
            cache(root).withLeaseAndCloseStore { lease ->
                assertEquals(emptyWorkflows, lease.loadWorkflowResources())
            }
        }

    @Test
    fun corruptWorkflowCacheFileReturnsNullAndCanBeReplacedWithoutTouchingRelatedChats() = runTest {
        val root = temporary.newFolder()
        val related = ConfirmedRelatedChats(created = ConfirmedRelatedChatRead(emptyList(), 4_000))
        cache(root).withLeaseAndCloseStore { lease ->
            lease.saveRelatedResources(CHAT_PERSONAL, related)
            lease.saveWorkflowResources(launch)
        }
        root.resolve("${identity.workspaceStorageKey()}-workflows.json").writeText("{")

        cache(root).withLeaseAndCloseStore { lease ->
            assertNull(lease.loadWorkflowResources())
            assertEquals(related, lease.loadRelatedResources(CHAT_PERSONAL))
            lease.saveWorkflowResources(otherWorkflow)
        }
        cache(root).withLease { lease ->
            assertEquals(otherWorkflow, lease.loadWorkflowResources())
            assertEquals(related, lease.loadRelatedResources(CHAT_PERSONAL))
        }
    }

    @Test
    fun unauthorizedEvictionDeletesActiveLeaseWorkflowsWhileRetiredLeaseCannotMutate() = runTest {
        val root = temporary.newFolder()
        val store = cache(root)
        val authorized = AtomicBoolean(true)
        val first = store.open(identity) { authorized.get() }
        first.saveWorkflowResources(launch)
        assertEquals(launch, first.loadWorkflowResources())

        authorized.set(false)
        expectFailure<CancellationException> { first.saveWorkflowResources(otherWorkflow) }
        // 401/403 eviction still removes the persisted snapshot while this lease remains active.
        first.saveWorkflowResources(null)
        assertFalse(root.resolve("${identity.workspaceStorageKey()}-workflows.json").exists())

        val second = store.open(identity.copy(sessionId = "session-b")) { true }
        second.saveWorkflowResources(launch)
        expectFailure<CancellationException> { first.saveWorkflowResources(null) }
        expectFailure<CancellationException> { first.loadWorkflowResources() }
        assertEquals(launch, second.loadWorkflowResources())
        second.close()
    }

    @Test
    fun legacyPerChatWorkflowPayloadInRelatedResourcesIsIgnoredOnDecode() = runTest {
        val root = temporary.newFolder()
        val related = ConfirmedRelatedChats(created = ConfirmedRelatedChatRead(emptyList(), 4_000))
        cache(root).withLeaseAndCloseStore { lease ->
            lease.saveRelatedResources(CHAT_PERSONAL, related)
        }
        val legacyPayload =
            """{"created":{"items":[],"confirmedAt":4000},"communicating":null,"workflows":{"items":[{"id":"wf-launch","title":"Launch"}],"confirmedAt":5000}}"""
        execSql(root, "UPDATE chat_related_resources SET payload = '$legacyPayload'")

        cache(root).withLease { lease ->
            assertEquals(related, lease.loadRelatedResources(CHAT_PERSONAL))
            assertNull(lease.loadWorkflowResources())
        }
    }
}
