package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.expectFailure
import ai.okou.android.artifacts.*
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.workspaceStorageKey
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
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

    @Test
    fun queuedWithdrawalSurvivesLeaseAndPresentationRetirementBehindBusyWrite() =
        runChatApiTest { api ->
            val root = temporary.newFolder()
            val otherAccount = identity.copy(userId = "other")
            val otherWorkspace = identity.copy(workspaceId = "org-b")
            api.historyThreadIds += CHAT_PROJECT
            withArtifactCache(root) {
                it.seed(CHAT_PERSONAL)
                it.seed(CHAT_PROJECT)
            }
            withArtifactCache(root, otherAccount) { it.seed(CHAT_PERSONAL) }
            withArtifactCache(root, otherWorkspace) { it.seed(CHAT_PERSONAL) }

            val store = cache(root)
            withTestMain(StandardTestDispatcher(testScheduler)) {
                val writeStarted = CompletableDeferred<Unit>()
                val releaseWrite = CompletableDeferred<Unit>()
                val writeCancelled = CompletableDeferred<Unit>()
                val unavailable = MutableStateFlow(emptySet<String>())
                val lease1 = store.open(identity) { true }
                val gated =
                    GatedArtifactCatalogCache(
                        ChatArtifactCache(lease1),
                        onSaveCatalog = { threadId ->
                            if (threadId == CHAT_IN_PROJECT) {
                                writeStarted.complete(Unit)
                                try {
                                    releaseWrite.await()
                                } catch (cancelled: CancellationException) {
                                    writeCancelled.complete(Unit)
                                    throw cancelled
                                }
                            }
                        },
                    )
                val owners1 = ViewModelStore()
                val model1 =
                    owners1.own(
                        "catalog",
                        ArtifactCatalogModel(
                            api.service.artifacts,
                            cache = gated,
                            unavailableThreads = unavailable,
                        ) {
                            throw it
                        },
                    )
                val jobs1 = owners1.viewModelScopeJobs()
                try {
                    model1.setActive(true, ArtifactQuery(chatThreadId = CHAT_IN_PROJECT))
                    writeStarted.await()

                    unavailable.value = setOf(CHAT_PERSONAL)
                    runCurrent()
                    assertEquals(
                        ArtifactCatalogFailure.ChatUnavailable,
                        model1
                            .observeCatalog(ArtifactQuery(chatThreadId = CHAT_PERSONAL))
                            .value
                            .failedRead,
                    )

                    // Retire the lease and presentation before releasing the unrelated write.
                    lease1.close()
                    owners1.clear()
                    writeCancelled.await()
                } finally {
                    releaseWrite.complete(Unit)
                    lease1.close()
                    owners1.clear()
                    drainScopeJobs(jobs1)
                }

                assertReopenedWithdrawalState(api, store, identity.copy(sessionId = "replacement"))
            }

            withArtifactCache(root, otherAccount) {
                assertEquals(page, it.loadArtifactCatalog(CHAT_PERSONAL))
                assertEquals(related, it.loadRelatedResources(CHAT_PERSONAL))
            }
            withArtifactCache(root, otherWorkspace) {
                assertEquals(page, it.loadArtifactCatalog(CHAT_PERSONAL))
                assertEquals(related, it.loadRelatedResources(CHAT_PERSONAL))
            }
        }

    @Test
    fun retirementBetweenDeletionCallsStillWithdrawsBothSections() = runChatApiTest { api ->
        val root = temporary.newFolder()
        api.historyThreadIds += CHAT_PROJECT
        withArtifactCache(root) {
            it.seed(CHAT_PERSONAL)
            it.seed(CHAT_PROJECT)
        }

        val store = cache(root)
        withTestMain(StandardTestDispatcher(testScheduler)) {
            val catalogDeleted = CompletableDeferred<Unit>()
            val releaseAfterCatalogDelete = CompletableDeferred<Unit>()
            val unavailable = MutableStateFlow(emptySet<String>())
            val lease1 = store.open(identity) { true }
            val gated =
                GatedArtifactCatalogCache(
                    ChatArtifactCache(lease1),
                    afterDeleteCatalog = { threadId ->
                        if (threadId == CHAT_PERSONAL) {
                            catalogDeleted.complete(Unit)
                            releaseAfterCatalogDelete.await()
                        }
                    },
                )
            val owners1 = ViewModelStore()
            owners1.own(
                "catalog",
                ArtifactCatalogModel(
                    api.service.artifacts,
                    cache = gated,
                    unavailableThreads = unavailable,
                ) {
                    throw it
                },
            )
            val jobs1 = owners1.viewModelScopeJobs()
            try {
                runCurrent()
                unavailable.value = setOf(CHAT_PERSONAL)
                catalogDeleted.await()

                // Retire after the first deletion ran, before it returns to the caller.
                lease1.close()
                owners1.clear()
            } finally {
                releaseAfterCatalogDelete.complete(Unit)
                lease1.close()
                owners1.clear()
                drainScopeJobs(jobs1)
            }

            assertReopenedWithdrawalState(api, store, identity.copy(sessionId = "replacement"))
        }
    }

    @Test
    fun restoringAfterRetiredCatalogWritesPreservesTheSnapshotForTheNextOwner() =
        runChatApiTest { api ->
            val root = temporary.newFolder()
            withArtifactCache(root) { it.seed(CHAT_PERSONAL) }
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store =
                ChatCacheStore(ApplicationProvider.getApplicationContext(), root, dispatcher)
            val snapshot = ChatCacheSnapshot(root, store)
            store.useCache {
                withTestMain(dispatcher) {
                    val owners = ViewModelStore()
                    val lease = store.open(identity) { true }
                    val model =
                        owners.own(
                            "catalog",
                            ArtifactCatalogModel(api.service.artifacts, ChatArtifactCache(lease)) {
                                throw it
                            },
                        )
                    val writer = model.scope.coroutineContext.job
                    // Retire before the dispatcher runs the accepted disk removals.
                    try {
                        model.evictDeniedCatalogs()
                    } finally {
                        lease.close()
                        owners.clear()
                    }
                    val pendingAtRetirement = writer.isCancelled && !writer.isCompleted
                    writer.join()
                    assertTrue("A withdrawal must outlive retirement", pendingAtRetirement)
                }
                store.withLease { lease ->
                    val cleared = ChatArtifactCache(lease)
                    assertNull(cleared.loadArtifactCatalog(CHAT_PERSONAL))
                    assertNull(cleared.loadRelatedResources(CHAT_PERSONAL))
                }
                snapshot.restore()
            }
            withArtifactCache(root) {
                assertEquals(page, it.loadArtifactCatalog(CHAT_PERSONAL))
                assertEquals(related, it.loadRelatedResources(CHAT_PERSONAL))
            }
        }

    @Test
    fun queuedWorkspaceDenialAndReplacementSavesRespectOwnerOrderAndBoundaries() =
        runChatApiTest { api ->
            val root = temporary.newFolder()
            val otherWorkspace = identity.copy(workspaceId = "org-b")
            val workflows =
                ConfirmedWorkflowResources(listOf(WorkflowResource("wf-old", "Old")), 2_000)
            val freshWorkflows =
                ConfirmedWorkflowResources(listOf(WorkflowResource("wf-fresh", "Fresh")), 3_000)
            val freshRelated =
                ConfirmedRelatedChats(
                    created =
                        ConfirmedRelatedChatRead(
                            listOf(
                                RelatedChatResource(CHAT_PROJECT, "Fresh chat", CHAT_DATE, true),
                            ),
                            3_000,
                        ),
                )
            withArtifactCache(root) {
                it.seed(CHAT_PERSONAL)
                it.saveWorkflowResources(workflows)
            }
            withArtifactCache(root, otherWorkspace) {
                it.seed(CHAT_PERSONAL)
                it.saveWorkflowResources(workflows)
            }

            val dispatcher = StandardTestDispatcher(testScheduler)
            withTestMain(dispatcher) {
                ChatCacheStore(ApplicationProvider.getApplicationContext(), root, dispatcher)
                    .useCache { store ->
                        val lease1 = store.open(identity) { true }
                        val owners1 = ViewModelStore()
                        val model1 =
                            owners1.own(
                                "catalog",
                                ArtifactCatalogModel(
                                    api.service.artifacts,
                                    ChatArtifactCache(lease1),
                                ) {
                                    throw it
                                },
                            )
                        val jobs1 = owners1.viewModelScopeJobs()
                        val busyWrite =
                            launch(start = CoroutineStart.UNDISPATCHED) {
                                ChatArtifactCache(lease1)
                                    .saveArtifactCatalog(CHAT_IN_PROJECT, fresh, appendedTo = null)
                            }
                        model1.evictDeniedCatalogs()
                        lease1.close()
                        owners1.clear()

                        val lease2 = store.open(identity.copy(sessionId = "replacement")) { true }
                        val cache2 = ChatArtifactCache(lease2)
                        val owners2 = ViewModelStore()
                        var jobs2: List<Job> = emptyList()
                        try {
                            assertNull(cache2.loadArtifactCatalog(CHAT_PERSONAL))
                            assertNull(cache2.loadRelatedResources(CHAT_PERSONAL))
                            assertNull(cache2.loadWorkflowResources())
                            busyWrite.join()
                            drainScopeJobs(jobs1)

                            cache2.seed(CHAT_PERSONAL)
                            cache2.saveWorkflowResources(workflows)
                            val model2 =
                                owners2.own(
                                    "catalog",
                                    ArtifactCatalogModel(api.service.artifacts, cache2) {
                                        throw it
                                    },
                                )
                            jobs2 = owners2.viewModelScopeJobs()
                            model2.evictDeniedCatalogs()
                            lease2.close()
                            owners2.clear()

                            store.withLease(identity.copy(sessionId = "authorized")) { lease3 ->
                                val cache3 = ChatArtifactCache(lease3)
                                cache3.saveArtifactCatalog(CHAT_PERSONAL, fresh, appendedTo = null)
                                cache3.saveRelatedResources(CHAT_PERSONAL, freshRelated)
                                cache3.saveWorkflowResources(freshWorkflows)
                                model2.evictDeniedCatalogs()
                                drainScopeJobs(jobs2)
                                assertEquals(fresh, cache3.loadArtifactCatalog(CHAT_PERSONAL))
                                assertEquals(
                                    freshRelated,
                                    cache3.loadRelatedResources(CHAT_PERSONAL),
                                )
                                assertEquals(freshWorkflows, cache3.loadWorkflowResources())
                            }
                        } finally {
                            lease2.close()
                            owners2.clear()
                            drainScopeJobs(jobs2)
                            lease1.close()
                            owners1.clear()
                            drainScopeJobs(jobs1)
                        }
                    }
            }

            withArtifactCache(root, otherWorkspace) {
                assertEquals(page, it.loadArtifactCatalog(CHAT_PERSONAL))
                assertEquals(related, it.loadRelatedResources(CHAT_PERSONAL))
                assertEquals(workflows, it.loadWorkflowResources())
            }
        }

    private suspend fun TestScope.assertReopenedWithdrawalState(
        api: ChatListApiFixture,
        store: ChatCacheStore,
        owner: WorkspaceIdentity,
    ) {
        val personalQuery = ArtifactQuery(chatThreadId = CHAT_PERSONAL)
        val unaffectedQuery = ArtifactQuery(chatThreadId = CHAT_PROJECT)
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        api.interceptCommand { request ->
            if (
                request.requestUrl?.encodedPath == "/api/artifacts/catalog" &&
                    request.requestUrl?.queryParameter("chatThreadId") == CHAT_PERSONAL
            ) {
                started.complete(Unit)
            }
            release.waitOrFail()
            httpStatusResponse(503)
        }
        store.withLease(owner) { lease ->
            val owners = ViewModelStore()
            val model =
                owners.own(
                    "catalog",
                    ArtifactCatalogModel(api.service.artifacts, ChatArtifactCache(lease)) {
                        throw it
                    },
                )
            val jobs = owners.viewModelScopeJobs()
            val states = model.observeCatalog(personalQuery)
            val unaffected = model.observeCatalog(unaffectedQuery)
            try {
                releaseLatches(release) {
                    model.setActive(true, personalQuery)
                    started.await()
                    val held = states.first { it.relatedChats.checking }
                    assertNull(held.page)
                    assertNull(held.relatedChats.confirmed)

                    model.query(unaffectedQuery, debounce = false)
                    val warm = unaffected.first {
                        it.page != null && it.relatedChats.confirmed != null
                    }
                    assertEquals(page.page, warm.page)
                    assertEquals(related, warm.relatedChats.confirmed)
                }
            } finally {
                owners.clear()
                drainScopeJobs(jobs)
            }
        }
    }
}

private class GatedArtifactCatalogCache(
    private val delegate: ArtifactCatalogCache,
    private val onSaveCatalog: (suspend (String) -> Unit)? = null,
    private val afterDeleteCatalog: (suspend (String?) -> Unit)? = null,
) : ArtifactCatalogCache by delegate {
    override suspend fun saveArtifactCatalog(
        threadId: String,
        snapshot: ConfirmedArtifactCatalog,
        appendedTo: ConfirmedArtifactCatalog?,
    ) {
        onSaveCatalog?.invoke(threadId)
        delegate.saveArtifactCatalog(threadId, snapshot, appendedTo)
    }

    override suspend fun deleteArtifactCatalog(threadId: String?) {
        delegate.deleteArtifactCatalog(threadId)
        afterDeleteCatalog?.invoke(threadId)
    }
}
