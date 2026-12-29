package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.expectFailure
import ai.okou.android.artifacts.*
import ai.okou.android.auth.workspaceStorageKey
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ChatResourceRemovalTest : ChatCacheStoreFixture() {
    private val item = ArtifactItem("old", "Old", ArtifactKind.File, 1_000)
    private val page = ConfirmedArtifactCatalog(ArtifactPage(listOf(item), "next"), 2_000)
    private val fresh = page.copy(page = ArtifactPage(listOf(item.copy(id = "fresh")), "next"))
    private val related =
        ConfirmedRelatedChats(
            created =
                ConfirmedRelatedChatRead(
                    listOf(RelatedChatResource(CHAT_PROJECT, "Old chat", CHAT_DATE, true)),
                    2_000,
                ),
        )

    private suspend fun ArtifactCatalogCache.seed(threadId: String) {
        saveArtifactCatalog(threadId, page, appendedTo = null)
        saveRelatedResources(threadId, related)
    }

    private fun failDeletes(root: File) =
        execSql(
            root,
            "CREATE TRIGGER fail_catalog BEFORE DELETE ON chat_artifact_catalogs " +
                "BEGIN SELECT RAISE(ABORT, 'catalog delete failed'); END",
            "CREATE TRIGGER fail_related BEFORE DELETE ON chat_related_resources " +
                "BEGIN SELECT RAISE(ABORT, 'related delete failed'); END",
        )

    private fun allowDeletes(root: File) =
        execSql(root, "DROP TRIGGER fail_catalog", "DROP TRIGGER fail_related")

    @Test
    fun reopenedOwnerKeepsWithdrawnResourcesHiddenDuringRetriesAndAcceptsFreshResults() =
        runChatApiTest { api ->
            val root = temporary.newFolder()
            withArtifactCache(root) { it.seed(CHAT_PERSONAL) }
            failDeletes(root)
            withArtifactCache(root) {
                it.deleteArtifactCatalog(CHAT_PERSONAL)
                it.deleteRelatedResources(CHAT_PERSONAL)
            }
            allowDeletes(root)
            withArtifactCache(root, identity.copy(sessionId = "new")) { cache ->
                withTestMain(StandardTestDispatcher(testScheduler)) {
                    val started = CompletableDeferred<Unit>()
                    val release = CountDownLatch(1)
                    api.interceptCommand { request ->
                        if (request.requestUrl?.encodedPath == "/api/artifacts/catalog")
                            started.complete(Unit)
                        release.waitOrFail()
                        httpStatusResponse(503)
                    }
                    val query = ArtifactQuery(chatThreadId = CHAT_PERSONAL)
                    val owners = ViewModelStore()
                    val model =
                        owners.own(
                            "catalog",
                            ArtifactCatalogModel(api.service.artifacts, cache) { throw it },
                        )
                    val jobs = owners.viewModelScopeJobs()
                    val states = model.observeCatalog(query)
                    try {
                        releaseLatches(release) {
                            model.setActive(true, query)
                            started.await()
                            val held = states.first { it.relatedChats.checking }
                            assertNull(held.page)
                            assertNull(held.relatedChats.confirmed)
                        }
                        val failed = states.first {
                            it.reading == null && !it.relatedChats.checking
                        }
                        assertEquals(ArtifactCatalogFailure.Initial, failed.failedRead)
                        assertEquals(RelatedChatReadFailure.Temporary, failed.relatedChats.failure)
                        assertNull(failed.page)
                        assertNull(failed.relatedChats.confirmed)

                        api.commandResponse = { null }
                        model.pause()
                        model.resume()
                        val recovered = states.first {
                            it.page != null && it.relatedChats.confirmed != null
                        }
                        assertTrue(checkNotNull(recovered.page).items.isEmpty())
                        assertTrue(checkNotNull(recovered.relatedChats.confirmed).rows().isEmpty())
                    } finally {
                        owners.clear()
                        drainScopeJobs(jobs)
                    }
                }
            }
        }

    @Test
    fun threadRecoveryReplacesEvenAMatchingPrefixWithoutReleasingAnotherRemoval() = runTest {
        val root = temporary.newFolder()
        withArtifactCache(root) {
            it.seed(CHAT_PERSONAL)
            it.seed(CHAT_IN_PROJECT)
        }
        failDeletes(root)
        withArtifactCache(root) {
            it.deleteArtifactCatalog(CHAT_PERSONAL)
            it.deleteRelatedResources(CHAT_IN_PROJECT)
        }
        allowDeletes(root)
        val appended =
            fresh.copy(page = ArtifactPage(fresh.page.items + item.copy(id = "tail"), null))
        withArtifactCache(root) {
            assertNull(it.loadArtifactCatalog(CHAT_PERSONAL))
            assertEquals(related, it.loadRelatedResources(CHAT_PERSONAL))
            assertEquals(page, it.loadArtifactCatalog(CHAT_IN_PROJECT))
            assertNull(it.loadRelatedResources(CHAT_IN_PROJECT))
            it.saveArtifactCatalog(CHAT_PERSONAL, appended, appendedTo = fresh)
        }
        withArtifactCache(root) {
            assertEquals(appended, it.loadArtifactCatalog(CHAT_PERSONAL))
            assertNull(it.loadRelatedResources(CHAT_IN_PROJECT))
            it.saveRelatedResources(CHAT_IN_PROJECT, related)
        }
        withArtifactCache(root) { assertEquals(related, it.loadRelatedResources(CHAT_IN_PROJECT)) }
    }

    @Test
    fun workspaceRepairCannotReleaseOldRowsInOtherChatsOrAffectAnotherAccount() = runTest {
        val root = temporary.newFolder()
        val other = identity.copy(userId = "other")
        withArtifactCache(root, other) { it.seed(CHAT_PERSONAL) }
        withArtifactCache(root) {
            it.seed(CHAT_PERSONAL)
            it.seed(CHAT_IN_PROJECT)
        }
        failDeletes(root)
        withArtifactCache(root) {
            it.deleteArtifactCatalog()
            it.deleteRelatedResources(null)
            // A rolled-back repair cannot release the other chat's page on the next open.
            assertTrue(runCatching { it.saveArtifactCatalog(CHAT_PERSONAL, fresh, null) }.isFailure)
        }
        allowDeletes(root)
        withArtifactCache(root) {
            assertNull(it.loadArtifactCatalog(CHAT_PERSONAL))
            assertNull(it.loadRelatedResources(CHAT_IN_PROJECT))
            it.saveArtifactCatalog(CHAT_PERSONAL, fresh, appendedTo = null)
            it.saveRelatedResources(CHAT_IN_PROJECT, related)
        }
        withArtifactCache(root) {
            assertEquals(fresh, it.loadArtifactCatalog(CHAT_PERSONAL))
            assertNull(it.loadArtifactCatalog(CHAT_IN_PROJECT))
            assertEquals(related, it.loadRelatedResources(CHAT_IN_PROJECT))
            assertNull(it.loadRelatedResources(CHAT_PERSONAL))
        }
        withArtifactCache(root, other) {
            assertEquals(page, it.loadArtifactCatalog(CHAT_PERSONAL))
            assertEquals(related, it.loadRelatedResources(CHAT_PERSONAL))
        }
    }

    @Test
    fun withdrawnItemExcludesOnlyMatchingPagesUntilTheyAreRemovedTogether() = runTest {
        val root = temporary.newFolder()
        withArtifactCache(root) {
            it.seed(CHAT_PERSONAL)
            it.seed(CHAT_IN_PROJECT)
            it.saveArtifactCatalog(CHAT_PROJECT, fresh, appendedTo = null)
        }
        failDeletes(root)
        withArtifactCache(root) { it.invalidateArtifactCatalogs(setOf(item.id)) }
        allowDeletes(root)
        withArtifactCache(root) {
            assertNull(it.loadArtifactCatalog(CHAT_PERSONAL))
            assertNull(it.loadArtifactCatalog(CHAT_IN_PROJECT))
            assertEquals(related, it.loadRelatedResources(CHAT_PERSONAL))
            assertEquals(fresh, it.loadArtifactCatalog(CHAT_PROJECT))
            it.saveArtifactCatalog(CHAT_PERSONAL, page, appendedTo = null)
        }
        withArtifactCache(root) {
            assertEquals(page, it.loadArtifactCatalog(CHAT_PERSONAL))
            assertNull(it.loadArtifactCatalog(CHAT_IN_PROJECT))
            assertEquals(fresh, it.loadArtifactCatalog(CHAT_PROJECT))
        }
    }

    @Test
    fun unreadableRemovalRecordBlocksOnlyItsDatasetUntilFreshDataIsSaved() = runTest {
        val root = temporary.newFolder()
        withArtifactCache(root) {
            it.seed(CHAT_PERSONAL)
            it.seed(CHAT_IN_PROJECT)
        }
        val record = root.resolve("${identity.workspaceStorageKey()}-catalog-removals.json")
        val withdrawal = """{"threads":["$CHAT_PERSONAL"],"artifacts":[]}"""
        val brokenId = withdrawal.encodeToByteArray()
        brokenId[withdrawal.indexOf(CHAT_PERSONAL)] = -1
        for (bytes in
            listOf(
                "{".encodeToByteArray(),
                withdrawal.replace("threads", "Threads").encodeToByteArray(),
                """{"threads":[],"Artifacts":["old"]}""".encodeToByteArray(),
                brokenId,
            )) {
            record.writeBytes(bytes)
            withArtifactCache(root) {
                assertNull(it.loadArtifactCatalog(CHAT_PERSONAL))
                assertNull(it.loadArtifactCatalog(CHAT_IN_PROJECT))
                assertEquals(related, it.loadRelatedResources(CHAT_PERSONAL))
            }
        }
        withArtifactCache(root) {
            it.saveArtifactCatalog(CHAT_PERSONAL, fresh, appendedTo = null)
        }
        withArtifactCache(root) {
            assertEquals(fresh, it.loadArtifactCatalog(CHAT_PERSONAL))
            assertNull(it.loadArtifactCatalog(CHAT_IN_PROJECT))
        }
    }

    @Test
    fun removalWaitingForAnOlderOwnerSurvivesRetirementAndFailedDeletes() = runTest {
        val root = temporary.newFolder()
        withArtifactCache(root) {
            it.seed(CHAT_PERSONAL)
            it.seed(CHAT_IN_PROJECT)
        }
        failDeletes(root)
        val dispatcher = StandardTestDispatcher(testScheduler)
        ChatCacheStore(ApplicationProvider.getApplicationContext(), root, dispatcher).useCache {
            store ->
            // Enter both deletions before the dispatcher starts the first owner's disk IO.
            val first = ChatArtifactCache(store.open(identity) { true })
            val earlier =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    first.deleteArtifactCatalog(CHAT_PERSONAL)
                }
            val second = ChatArtifactCache(store.open(identity.copy(sessionId = "second")) { true })
            val waiting =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    second.deleteArtifactCatalog(CHAT_IN_PROJECT)
                }
            store.withLease(identity.copy(sessionId = "replacement")) {
                waiting.cancel()
                assertNull(ChatArtifactCache(it).loadArtifactCatalog(CHAT_IN_PROJECT))
            }
            earlier.join()
            waiting.join()
        }
        allowDeletes(root)
        withArtifactCache(root) {
            assertNull(it.loadArtifactCatalog(CHAT_PERSONAL))
            assertNull(it.loadArtifactCatalog(CHAT_IN_PROJECT))
            assertEquals(related, it.loadRelatedResources(CHAT_IN_PROJECT))
        }
    }

    @Test
    fun activeDeniedLeaseStillWithdrawsAcrossOwnersWhenNeitherStorageWriteCanSucceed() = runTest {
        val root = temporary.newFolder()
        withArtifactCache(root) {
            it.seed(CHAT_PERSONAL)
            it.seed(CHAT_IN_PROJECT)
        }
        failDeletes(root)
        val staging = root.resolve("${identity.workspaceStorageKey()}-catalog-removals.json.new")
        assertTrue(staging.mkdir())
        val store = cache(root)
        val authorized = AtomicBoolean(true)
        val denied = ChatArtifactCache(store.open(identity) { authorized.get() })
        authorized.set(false)
        denied.deleteArtifactCatalog(CHAT_PERSONAL)
        store.withLease(identity.copy(sessionId = "new")) {
            val reopened = ChatArtifactCache(it)
            expectFailure<CancellationException> { denied.deleteArtifactCatalog(CHAT_IN_PROJECT) }
            assertNull(reopened.loadArtifactCatalog(CHAT_PERSONAL))
            assertEquals(page, reopened.loadArtifactCatalog(CHAT_IN_PROJECT))
        }
    }
}
