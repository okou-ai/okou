@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.expectFailure
import ai.okou.android.api.generated.SaveThreadDraft
import ai.okou.android.api.generated.SendRequestVariant1UserMessage
import ai.okou.android.api.httpError
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.workspaceStorageKey
import ai.okou.android.workflows.*
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test

internal abstract class ComposerJournalTestFixture : AppFilesFixture() {
    protected val target = ComposerTarget(threadId = CHAT_PERSONAL)

    protected class Fixture(val root: File, private val dispatcher: TestDispatcher) {
        val api = ComposerApiFixture()
        val releaseSend = CountDownLatch(1)
        private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        var store = ComposerJournalStore(context, root, dispatcher)
            private set

        private val owners = mutableMapOf<ViewModelStore, Job>()

        fun model(
            identity: WorkspaceIdentity = api.identity,
            service: ChatComposerService? = api.service,
        ): ChatComposerModel {
            val owner = ViewModelStore()
            val vm = owner.testModel {
                ChatComposerModel(service, store, identity, { true }, {}, {})
            }
            owners[owner] = vm.viewModelScope.coroutineContext.job
            return vm
        }

        fun open(
            dest: ComposerTarget = ComposerTarget(threadId = CHAT_PERSONAL),
            identity: WorkspaceIdentity = api.identity,
            service: ChatComposerService? = api.service,
        ) = model(identity, service).also { it.open(dest) }

        private suspend fun clearModels() {
            try {
                runAllCleanups(owners.keys.map { it::clear })
            } finally {
                // Run detached editors without advancing the debounce clock on a local restart.
                dispatcher.scheduler.runCurrent()
                if (owners.values.any { !it.isCompleted }) cancelAndJoinFixtureJobs(owners.values)
                owners.clear()
            }
        }

        private suspend fun closeJournal() =
            withContext(NonCancellable) {
                try {
                    clearModels()
                } finally {
                    withTimeout(5_000) { store.close() }
                }
            }

        suspend fun reopen() {
            closeJournal()
            store = ComposerJournalStore(context, root, dispatcher)
        }

        suspend fun close() {
            releaseSend.countDown()
            try {
                closeJournal()
            } finally {
                api.close()
            }
        }

        fun journalFile() = root.resolve("${api.identity.workspaceStorageKey()}.json")

        fun file() = checkNotNull(root.listFiles()).single { it.extension == "json" }

        suspend fun journal() = store.load(api.identity).journal

        suspend fun serverText(threadId: String? = CHAT_PERSONAL) =
            api.service.composerDraft(ServerDraftTarget(threadId)).plainText()

        fun posts() = api.requests.count { it.method == "POST" }
    }

    protected fun check(action: suspend TestScope.(Fixture) -> Unit) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        withTestMain(dispatcher) {
            val fixture = Fixture(temporary.newFolder(), dispatcher)
            try {
                action(fixture)
            } finally {
                fixture.close()
            }
        }
    }

    protected suspend fun Fixture.openSynced() = open().also { it.awaitSync() }

    protected suspend fun ChatComposerModel.awaitPersistence(
        p: ComposerPersistence = ComposerPersistence.Durable,
    ) = uiState.first { it.persistence == p }

    protected suspend fun ChatComposerModel.awaitLoaded() = uiState.first { it.journal != null }

    protected suspend fun ChatComposerModel.awaitSync(
        sync: ComposerSync = ComposerSync.Saved,
        durable: Boolean = false,
        vararg dests: ComposerTarget = arrayOf(target),
    ) = uiState.first { s ->
        dests.all { s.sync(it) == sync } &&
            (!durable || s.persistence == ComposerPersistence.Durable)
    }

    protected suspend fun ChatComposerModel.editDurable(
        text: String,
        dest: ComposerTarget = target,
    ) {
        edit(dest, text)
        awaitPersistence()
    }

    protected fun ChatComposerModel.entry(dest: ComposerTarget = target) = uiState.value.entry(dest)

    protected suspend fun Fixture.holdSend(model: ChatComposerModel) {
        val posting = CompletableDeferred<Unit>()
        api.beforeSendReturn = {
            posting.complete(Unit)
            check(releaseSend.await(15, TimeUnit.SECONDS))
        }
        model.send(target)
        posting.await()
    }

    protected fun syncSnapshot(revision: Int, epoch: Int = 1) =
        Json.parseToJsonElement(
            """{"epoch":$epoch,"revision":$revision,"ydoc":"AAA=","signature":"${"a".repeat(64)}"}""",
        )

    protected fun Fixture.acceptSyncedDrafts(
        path: String,
        receipt: (JsonObject) -> JsonElement = { it.getValue("sync") },
    ) {
        api.chats.interceptCommandPath(path, "PUT") { request ->
            api.requests += request
            jsonResponse("""{"sync":${receipt(request.jsonBody())},"refresh":false}""")
        }
    }
}

internal class ComposerJournalPersistenceTest : ComposerJournalTestFixture() {
    @Test
    fun offlineEditsCoalesceAndLifecycleFlushCommitsTheLatestDraft() = check { f ->
        val model = f.model(service = null)
        model.awaitLoaded()
        val file = f.journalFile()
        fun savedText() =
            Json.decodeFromString<ComposerJournal>(file.readText()).drafts[target.key]?.text

        model.edit(target, "a")
        advanceTimeBy(200)
        model.edit(target, "ab")
        advanceTimeBy(200)
        assertFalse(file.exists())
        assertEquals("ab", model.entry().text)
        advanceAndRun(50)
        assertEquals("ab", savedText())

        // A write-only staging file can be replaced but cannot be decoded on the commit path.
        val staging = File(file.path + ".new")
        assertTrue(staging.createNewFile())
        assertTrue(staging.setReadable(false, false))
        runStep { model.edit(target, "abc") }
        assertEquals("ab", savedText())
        runStep { f.store.flush() }
        assertEquals(ComposerPersistence.Durable, model.uiState.value.persistence)
        assertTrue(file.setReadable(true))
        assertEquals("abc", savedText())
    }

    @Test
    fun loadStructuralChangesAndCloseDoNotWaitForTyping() = check { f ->
        val id = f.api.identity
        val store = f.store
        fun draft(text: String) =
            ComposerJournal(3, drafts = mapOf(target.key to EditableComposerDraft(text)))
        val start = testScheduler.currentTime
        val first = store.persist(id, draft("load"), debounce = true)
        assertEquals(draft("load"), f.journal())
        assertEquals(ComposerCommit.Committed, first.await())
        val pending = store.persist(id, draft("pending"), debounce = true)
        runCurrent()
        val immediate = store.persist(id, draft("send"))
        assertEquals(ComposerCommit.Superseded, pending.await())
        assertEquals(ComposerCommit.Committed, immediate.await())
        val last = store.persist(id, draft("close"), debounce = true)
        runCurrent()
        f.reopen()
        assertEquals(start, testScheduler.currentTime)
        assertEquals(ComposerCommit.Committed, last.await())
        assertEquals(draft("close"), f.journal())
    }

    @Test
    fun failedReplacementPreservesLegacyBackupAndACommittedDraftWinsOnReopen() = check { f ->
        val id = f.api.identity
        val file = f.journalFile()
        val backup = File(file.path + ".bak")
        val original = ComposerJournal(3)
        val updated = original.copy(drafts = mapOf(target.key to EditableComposerDraft("new")))
        backup.writeText(Json.encodeToString(original))
        assertEquals(original, f.journal())
        assertTrue(file.mkdir())
        expectFailure<IOException> { f.store.persist(id, updated).await() }
        assertTrue(backup.exists())
        assertFalse(f.store.load(id).durable)
        assertTrue(file.delete())
        assertEquals(ComposerCommit.Committed, f.store.persist(id, updated).await())
        assertFalse(backup.exists())
        // Simulate a process interruption between successful rename and backup cleanup.
        backup.writeText(Json.encodeToString(original))
        f.reopen()
        assertEquals(updated, f.journal())
    }

    @Test
    fun editsMadeBeforeLocalReadFinishesSurviveReopening() = check { f ->
        val workspace = ComposerTarget()
        val other = ComposerTarget(CHAT_IN_PROJECT)
        val initial = f.model()
        initial.awaitLoaded()
        initial.edit(target, "Earlier content")
        initial.editDurable("Other draft", other)
        f.reopen()

        val opening = f.model()
        opening.edit(target, "Typed immediately")
        opening.edit(workspace, "New chat input")
        assertNull(opening.uiState.value.journal)
        assertEquals("Typed immediately", opening.entry().text)
        assertEquals("New chat input", opening.entry(ComposerTarget(projectId = CHAT_PROJECT)).text)
        f.reopen()

        val restored = f.model().awaitLoaded()
        assertEquals("Typed immediately", restored.entry(target).text)
        assertEquals("New chat input", restored.entry(workspace).text)
        assertEquals("Other draft", restored.entry(other).text)
    }

    @Test
    fun startingANewChatDuringLoadKeepsItsInputSeparateFromTheAcceptedChat() = check { f ->
        val project = ComposerTarget(projectId = CHAT_PROJECT)
        val sender = f.open(project)
        sender.uiState.first { it.context == ComposerContext.Ready }
        sender.edit(project, "Start the previous conversation")
        sender.send(project)
        val previous =
            checkNotNull(
                sender.uiState
                    .first { it.entry(project).createdThreadId != null }
                    .entry(project)
                    .createdThreadId,
            )
        val prevTarget = ComposerTarget(previous)
        f.reopen()

        val returning = f.model()
        returning.edit(project, "Input on passive return")
        val resumed = returning.awaitLoaded()
        assertEquals(previous, resumed.entry(project).createdThreadId)
        assertEquals("Input on passive return", resumed.entry(prevTarget).text)
        f.reopen()

        val opening = f.open(project)
        opening.edit(project, "Follow-up to the accepted chat")
        opening.beginNew(CHAT_PROJECT)
        opening.open(project)
        opening.edit(project, "First input for a different chat")
        assertNull(opening.uiState.value.journal)
        val restored = opening.awaitLoaded()
        assertNull(restored.entry(project).createdThreadId)
        assertEquals("Follow-up to the accepted chat", restored.entry(prevTarget).text)
        assertEquals("First input for a different chat", restored.entry(ComposerTarget()).text)
        assertTrue(restored.canSend(project))

        opening.awaitSync(dests = arrayOf(project, prevTarget))
        assertEquals("First input for a different chat", f.serverText(null))
        assertEquals("Follow-up to the accepted chat", f.serverText(previous))
    }

    @Test
    fun threadEditsMadeWhileCheckingAccessSyncAfterOpeningAnotherChat() = check { f ->
        val other = ComposerTarget(CHAT_IN_PROJECT)
        val opening = f.open(service = null)
        opening.edit(target, "Typed before the journal loaded")
        opening.awaitLoaded()
        opening.open(other)
        opening.edit(other, "Typed while checking access")
        assertTrue(f.api.requests.isEmpty())

        f.open(ComposerTarget()).awaitSync(dests = arrayOf(target, other))
        assertEquals("Typed before the journal loaded", f.serverText(CHAT_PERSONAL))
        assertEquals("Typed while checking access", f.serverText(CHAT_IN_PROJECT))
    }

    @Test
    fun localDraftWriteRetriesAndDoesNotBlockSendAfterExhaustion() = check { f ->
        val model = f.openSynced()
        val backup = File(f.root.parentFile, "journal-backup")
        fun block() {
            assertTrue(f.root.renameTo(backup))
            f.root.writeText("Test fixture blocks writes")
        }
        fun restore() {
            assertTrue(f.root.delete())
            assertTrue(backup.renameTo(f.root))
        }
        block()
        try {
            runStep { model.edit(target, "Recoverable local write") }
            assertEquals(ComposerPersistence.Pending, model.uiState.value.persistence)
            advanceAndRun(3_000)
            assertEquals(ComposerPersistence.Pending, model.uiState.value.persistence)
            restore()
            advanceTimeBy(3_000)
            model.awaitPersistence()
            assertEquals("Recoverable local write", f.journal().drafts[target.key]?.text)

            block()
            model.edit(target, "Send after local write failure")
            model.awaitPersistence(ComposerPersistence.Failed)
            assertTrue(model.uiState.value.canSend(target))
            assertEquals("Send after local write failure", model.entry().text)
            model.send(target)
            model.uiState.first { it.entry(target).receipt != null }
            assertEquals(1, f.posts())
        } finally {
            if (backup.isDirectory) restore()
        }
    }
}

internal class ComposerDraftReadTest : ComposerJournalTestFixture() {
    private val path = "/api/chat-threads/$CHAT_PERSONAL/draft"

    private suspend fun sendDuringDraftRead(
        f: Fixture,
        rejected: Boolean,
        readFirst: Boolean,
        refresh: Boolean = false,
    ) {
        val model = f.model()
        if (refresh) {
            f.api.drafts[path] =
                JsonObject(plainDraftDocument("Original") + ("sync" to syncSnapshot(2)))
            model.open(target)
            model.awaitSync()
        }
        val snapshot = syncSnapshot(4)
        f.api.drafts[path] = JsonObject(plainDraftDocument("From Web") + ("sync" to snapshot))
        f.acceptSyncedDrafts(path)
        val reading = RequestBarrier(timeoutSeconds = 15)
        f.api.beforeDraftRead = { reading.hold() }
        val posting = CompletableDeferred<Unit>()
        f.api.rejectSend = rejected
        f.api.beforeSendReturn = {
            posting.complete(Unit)
            if (readFirst) check(f.releaseSend.await(15, TimeUnit.SECONDS))
        }
        model.open(target)
        releaseLatches(reading.latch, f.releaseSend) {
            reading.await()
            if (!refresh) model.edit(target, "Quick reply")
            model.send(target)
            val marked = setOf(CHAT_PERSONAL)
            val markers = draftThreadIdsFromFlags(marked, model.uiState.value.listDraftFlags())
            assertEquals(!refresh, CHAT_PERSONAL in markers)
            posting.await()
            if (readFirst) {
                reading.release()
                assertNotNull(model.awaitSync().entry(target).pending)
            } else {
                model.uiState.first { it.entry(target).receipt != null }
            }
        }
        val state =
            model.uiState.first {
                it.entry(target).receipt != null &&
                    it.sync(target) == ComposerSync.Saved &&
                    it.persistence == ComposerPersistence.Durable
            }
        val outcome = if (rejected) TextDisposition.Rejected else TextDisposition.Accepted
        assertEquals(outcome, state.entry(target).receipt?.disposition)
        assertEquals("From Web", state.entry(target).text)
        assertEquals(
            setOf(CHAT_PERSONAL),
            draftThreadIdsFromFlags(setOf(CHAT_PERSONAL), state.listDraftFlags()),
        )
        assertEquals(snapshot, state.draft(target)?.sync)
        assertTrue(f.api.requests.none { it.method == "PUT" || it.method == "PATCH" })
    }

    @Test
    fun rejectionBeforeFirstDraftReadKeepsUnseenDraft() = check { f ->
        sendDuringDraftRead(f, rejected = true, readFirst = false)
    }

    @Test
    fun firstDraftReadBeforeRejectionKeepsUnseenDraft() = check { f ->
        sendDuringDraftRead(f, rejected = true, readFirst = true)
    }

    @Test
    fun acceptanceBeforeFirstDraftReadKeepsUnseenDraft() = check { f ->
        sendDuringDraftRead(f, rejected = false, readFirst = false)
    }

    @Test
    fun firstDraftReadBeforeAcceptanceKeepsUnseenDraft() = check { f ->
        sendDuringDraftRead(f, rejected = false, readFirst = true)
    }

    @Test
    fun newerVersionReadDuringSendSurvivesAcceptance() = check { f ->
        sendDuringDraftRead(f, rejected = false, readFirst = true, refresh = true)
    }

    @Test
    fun newerVersionReadAfterAcceptanceSupersedesThePendingReset() = check { f ->
        sendDuringDraftRead(f, rejected = false, readFirst = false, refresh = true)
    }

    @Test
    fun supersededResetDoesNotHideANewerListDraftWhileRefreshing() = check { f ->
        f.api.drafts[path] =
            JsonObject(plainDraftDocument("Original") + ("sync" to syncSnapshot(2)))
        val model = f.openSynced()
        val oldList = ChatDraftOrder.current()
        val newer = syncSnapshot(5, epoch = 2)
        val listDuringReset = CompletableDeferred<Long>()
        f.api.chats.interceptCommandPath(path, "PUT") { request ->
            f.api.requests += request
            f.api.drafts[path] = JsonObject(plainDraftDocument("From Web") + ("sync" to newer))
            listDuringReset.complete(ChatDraftOrder.current())
            jsonResponse("""{"sync":$newer,"refresh":true}""")
        }
        val refreshing = RequestBarrier(timeoutSeconds = 15)
        f.api.beforeDraftRead = { refreshing.hold() }
        val marked = setOf(CHAT_PERSONAL)
        refreshing.run {
            model.send(target)
            val newerList = listDuringReset.await()
            refreshing.await()
            val flags = model.uiState.value.listDraftFlags()
            assertTrue(draftThreadIdsFromFlags(marked, flags, oldList).isEmpty())
            assertEquals(marked, draftThreadIdsFromFlags(marked, flags, newerList))
        }
        val refreshed = model.awaitSync()
        assertEquals("From Web", refreshed.entry(target).text)
        assertEquals(
            marked,
            draftThreadIdsFromFlags(emptySet(), refreshed.listDraftFlags(), oldList),
        )
    }

    @Test
    fun interruptedSendAfterFailedReadReopensTheUnseenDraftWithoutWriting() = check { f ->
        f.api.drafts[path] =
            JsonObject(plainDraftDocument("From Web") + ("sync" to syncSnapshot(4)))
        f.acceptSyncedDrafts(path)
        f.api.draftReadStatus = 503
        val model = f.open()
        model.awaitSync(ComposerSync.Failed)
        val sending = CompletableDeferred<Unit>()
        f.api.beforeSendReturn = {
            sending.complete(Unit)
            check(f.releaseSend.await(15, TimeUnit.SECONDS))
        }
        model.edit(target, "Quick reply")
        model.send(target)
        sending.await()
        model.awaitPersistence()
        f.reopen()
        f.releaseSend.countDown()
        f.api.draftReadStatus = 200
        val restored = f.open().awaitSync(durable = true)
        assertEquals("From Web", restored.entry(target).text)
        assertNull(restored.entry(target).pending)
        assertEquals(1, f.posts())
        assertTrue(f.api.requests.none { it.method == "PUT" || it.method == "PATCH" })
    }

    private suspend fun Fixture.refreshDuringSend(
        model: ChatComposerModel,
        readFirst: Boolean,
        whileReading: () -> Unit = {},
    ): EditableComposerDraft {
        holdSend(model)
        val reading = RequestBarrier(timeoutSeconds = 15)
        api.beforeDraftRead = { reading.hold() }
        releaseLatches(reading.latch, releaseSend) {
            model.open(target)
            reading.await()
            whileReading()
            if (readFirst) {
                reading.release()
                assertNotNull(model.awaitSync().entry(target).pending)
            } else {
                releaseSend.countDown()
                model.uiState.first { it.entry(target).receipt != null }
            }
        }
        val state =
            model.uiState.first {
                it.entry(target).receipt?.disposition == TextDisposition.Accepted &&
                    it.sync(target) == ComposerSync.Saved &&
                    it.draft(target)?.needsSave == false &&
                    it.persistence == ComposerPersistence.Durable
            }
        val draft = checkNotNull(state.draft(target))
        assertEquals(draft, journal().drafts[target.key])
        return draft
    }

    @Test
    fun changedBindingInAnUnversionedDraftSurvivesAnOlderSend() = check { f ->
        fun plan(id: String): JsonObject {
            val artifact = ComposerMentionTarget.Artifact(id, "Plan")
            val mention = ComposerInlineMention(0, artifact.title.length, artifact)
            return plainDraftDocument(artifact.title, mentions = listOf(mention))
        }
        f.api.drafts[path] = plan(CHAT_EVENT)
        val model = f.openSynced()
        val newer = plan(CHAT_PROJECT)
        f.api.drafts[path] = newer
        assertEquals(newer, f.refreshDuringSend(model, readFirst = true).draftDocument())
        assertTrue(f.api.requests.none { it.method == "PUT" || it.method == "PATCH" })
    }

    @Test
    fun unversionedReadAfterAcceptanceCancelsAStaleClear() = check { f ->
        f.api.drafts[path] = plainDraftDocument("Original")
        val model = f.openSynced()
        f.api.drafts[path] = plainDraftDocument("From Web")
        assertEquals("From Web", f.refreshDuringSend(model, readFirst = false).text)
        assertTrue(f.api.requests.none { it.method == "PUT" || it.method == "PATCH" })
    }

    @Test
    fun queuedRefreshReadsTheNewDraftBeforeClearingAnAcceptedSend() = check { f ->
        f.api.drafts[path] = plainDraftDocument("Original")
        val model = f.openSynced()
        val artifact = ComposerMentionTarget.Artifact(CHAT_EVENT, "Plan")
        val mention = ComposerInlineMention(0, artifact.title.length, artifact)
        val newer = plainDraftDocument(artifact.title, mentions = listOf(mention))
        val draft =
            f.refreshDuringSend(model, readFirst = false) {
                // The first GET has already captured the old body.
                f.api.drafts[path] = newer
                runStep { model.open(target) }
            }
        assertEquals(newer, draft.draftDocument())
        assertEquals(newer, f.api.drafts[path])
        assertTrue(f.api.requests.none { it.method == "PUT" || it.method == "PATCH" })
    }

    @Test
    fun refreshDuringDebounceProtectsAnUnsupportedWebDraft() = check { f ->
        val model = f.openSynced()
        model.edit(target, "Keep locally")
        model.awaitSync(ComposerSync.Saving)
        val rich =
            Json.parseToJsonElement(
                    """{"draftUserMessage":{"version":1,"parts":[{"type":"text","text":"Web","marks":["bold"]}]},"draftAttachments":null}""",
                )
                .jsonObject
        f.api.drafts[path] = rich
        val reading = CompletableDeferred<Unit>()
        f.api.beforeDraftRead = { reading.complete(Unit) }
        model.open(target)
        reading.await()
        val state =
            model.uiState.first {
                it.sync(target) != ComposerSync.Loading &&
                    it.persistence == ComposerPersistence.Durable
            }
        assertEquals(ComposerSync.Unsupported, state.sync(target))
        assertEquals(rich, f.api.drafts[path])
        assertEquals("Keep locally", f.journal().drafts.getValue(target.key).text)
        assertTrue(f.api.requests.none { it.method == "PATCH" })
    }

    @Test
    fun queuedRefreshStillUsesTheReceiptOfAnInFlightSave() = check { f ->
        val saved = syncSnapshot(5)
        f.api.drafts[path] = JsonObject(plainDraftDocument("") + ("sync" to syncSnapshot(4)))
        val writing = RequestBarrier(timeoutSeconds = 15)
        f.acceptSyncedDrafts(path) { body ->
            val clearing = body["sent"] == JsonPrimitive(true)
            val version = if (clearing) syncSnapshot(6) else saved
            f.api.drafts[path] = JsonObject(body - "sent" + ("sync" to version))
            if (!clearing) {
                writing.hold()
            }
            version
        }
        val model = f.openSynced()
        model.edit(target, "Original")
        writing.run {
            writing.await()
            model.send(target)
            model.uiState.first {
                it.entry(target).receipt?.disposition == TextDisposition.Accepted
            }
            runStep { model.open(target) }
        }
        val draft = checkNotNull(model.awaitSync(durable = true).draft(target))
        assertFalse(draft.hasContent)
        assertFalse(draft.needsSave)
        val requests = f.api.requests.filter { it.requestUrl?.encodedPath == path }
        assertEquals(listOf("GET", "PUT", "GET", "PUT"), requests.map { it.method })
        val clear = requests.last().jsonBody()
        assertEquals(JsonPrimitive(true), clear["sent"])
        assertEquals(saved, clear["sync"])
        assertEquals(syncSnapshot(6), draft.sync)
    }

    @Test
    fun refreshOfTheLastSuccessfulPatchStillClearsTheSubmittedDraft() = check { f ->
        val model = f.openSynced()
        model.edit(target, "Local edit")
        model.uiState.first {
            it.draft(target)?.dirty == false && it.entry(target).text == "Local edit"
        }
        assertFalse(f.refreshDuringSend(model, readFirst = true).hasContent)
        val writes = f.api.requests.filter { it.method == "PATCH" }.map { it.jsonBody() }
        assertEquals(2, writes.size)
        assertEquals("Local edit", writes.first().plainText())
        assertEquals(JsonNull, writes.last()["draftUserMessage"])
    }
}

internal class ComposerDraftDeliveryTest : ComposerJournalTestFixture() {
    private val path = "/api/chat-threads/$CHAT_PERSONAL/draft"

    private val artifact = ComposerMentionTarget.Artifact(CHAT_EVENT, "Plan")
    private val mention = ComposerInlineMention(0, artifact.title.length, artifact)

    private fun Fixture.loseFollowUpResponse(replacement: JsonObject? = null) {
        val save = api.chats.commandResponse
        api.chats.interceptCommandPath(path.removeSuffix("/draft"), "PATCH") { request ->
            if (request.jsonBody()["draftUserMessage"] == JsonNull) return@interceptCommandPath null
            checkNotNull(save(request))
            if (replacement == null)
                MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
            else {
                api.drafts[path] = replacement
                MockResponse().setResponseCode(502)
            }
        }
    }

    private suspend fun Fixture.sendDuringFollowUpPatch(
        rejected: Boolean,
        patchFirst: Boolean,
    ): List<JsonObject> {
        api.drafts[path] = plainDraftDocument("First")
        val model = open()
        model.awaitSync()
        holdSend(model)
        model.edit(target, ComposerInlineContent(artifact.title, listOf(mention)))
        val saving = RequestBarrier(timeoutSeconds = 15)
        val releaseSecond = CountDownLatch(1)
        api.beforeDraftWrite = { saving.hold() }
        releaseSend.countDown()
        releaseLatches(saving.latch, releaseSecond) {
            saving.await()
            model.uiState.first { it.canSend(target) }
            api.rejectSend = rejected
            api.beforeSendReturn = { check(releaseSecond.await(15, TimeUnit.SECONDS)) }
            model.send(target)
            if (patchFirst) {
                saving.release()
                assertNotNull(model.awaitSync().entry(target).pending)
            }
            releaseSecond.countDown()
            val settled = model.uiState.first { it.entry(target).receipt != null }
            val expected = if (rejected) TextDisposition.Rejected else TextDisposition.Accepted
            assertEquals(expected, settled.entry(target).receipt?.disposition)
        }
        model.awaitSync(durable = true)
        val patches = api.requests.filter { it.method == "PATCH" }.map { it.jsonBody() }
        val followUp = plainDraftDocument(artifact.title, mentions = listOf(mention))
        assertEquals(followUp, patches.first())
        return patches
    }

    private suspend fun Fixture.assertPreserved(patchFirst: Boolean) {
        assertEquals(1, sendDuringFollowUpPatch(rejected = true, patchFirst = patchFirst).size)
        reopen()
        assertEquals(listOf(mention), open().awaitSync().mentions(target))
    }

    private suspend fun Fixture.assertCleared() {
        val patches = sendDuringFollowUpPatch(rejected = false, patchFirst = false)
        assertEquals(2, patches.size)
        assertEquals(JsonNull, patches.last()["draftUserMessage"])
    }

    @Test
    fun rejectedFollowUpSurvivesItsLatePatchReceipt() = check { f ->
        f.assertPreserved(patchFirst = false)
    }

    @Test
    fun rejectedFollowUpSurvivesAPatchCompletedWhileSending() = check { f ->
        f.assertPreserved(patchFirst = true)
    }

    @Test
    fun acceptedFollowUpStillClearsAfterItsLatePatchReceipt() = check { f ->
        f.assertCleared()
    }

    @Test
    fun rejectedFollowUpSurvivesALostPatchReceipt() = check { f ->
        f.loseFollowUpResponse()
        f.assertPreserved(patchFirst = false)
    }

    @Test
    fun acceptedFollowUpClearsAfterAReadConfirmsItsPatch() = check { f ->
        f.loseFollowUpResponse()
        f.assertCleared()
    }

    @Test
    fun lostPatchReceiptCannotClearAnotherDevicesSameTitleArtifact() = check { f ->
        val other = ComposerMentionTarget.Artifact(CHAT_IN_PROJECT, artifact.title)
        val changed = ComposerInlineMention(0, other.title.length, other)
        f.loseFollowUpResponse(plainDraftDocument(other.title, mentions = listOf(changed)))
        assertEquals(1, f.sendDuringFollowUpPatch(rejected = false, patchFirst = false).size)
        f.reopen()
        assertEquals(listOf(changed), f.open().awaitSync().mentions(target))
    }

    @Test
    fun unversionedDraftIsClearedOnlyAfterRetrySucceeds() = check { f ->
        f.api.drafts[path] = plainDraftDocument("Original")
        val model = f.openSynced()
        f.api.rejectSend = true
        model.send(target)
        val rejected =
            model.uiState.first { it.entry(target).receipt != null && target.key !in it.busy }
        val eventId = checkNotNull(rejected.entry(target).receipt).eventId
        assertTrue(f.api.requests.none { it.method == "PATCH" })
        f.acceptRetry(model, eventId)
        assertEquals(
            JsonNull,
            f.api.requests.single { it.method == "PATCH" }.jsonBody()["draftUserMessage"],
        )
    }

    @Test
    fun rejectedThreadSendResumesSyncOfTheNextDraftWithoutMarkingItSent() = check { f ->
        val sync = syncSnapshot(4)
        val artifact = ComposerMentionTarget.Artifact(CHAT_EVENT, "Plan")
        val mention = ComposerInlineMention(0, artifact.title.length, artifact)
        val remote = plainDraftDocument(artifact.title, mentions = listOf(mention))
        f.api.drafts[path] = JsonObject(remote + ("sync" to sync))
        f.acceptSyncedDrafts(path)
        f.api.rejectSend = true
        val model = f.open()
        model.awaitSync(durable = true)
        f.holdSend(model)
        model.editDurable("Keep this follow-up")
        assertTrue(f.api.requests.none { it.method == "PUT" })
        f.releaseSend.countDown()

        val state =
            model.uiState.first {
                it.entry(target).pending == null && it.draft(target)?.needsSave == false
            }
        val receipt = checkNotNull(state.entry(target).receipt)
        assertEquals(TextDisposition.Rejected, receipt.disposition)
        assertTrue(state.canRetryRejectedSend(CHAT_PERSONAL, receipt.eventId))
        val body = f.api.requests.single { it.method == "PUT" }.jsonBody()
        assertEquals(sync, body["sync"])
        assertEquals(JsonPrimitive(false), body["sent"])
        assertEquals("Keep this follow-up", body.plainText())
    }

    @Test
    fun acceptedSendResetsTheOriginalThenSavesTheFollowUpAgainstTheReceipt() = check { f ->
        val initial = syncSnapshot(4)
        val reset = syncSnapshot(5, epoch = 2)
        f.api.drafts[path] = JsonObject(plainDraftDocument("Original") + ("sync" to initial))
        f.acceptSyncedDrafts(path) { reset }
        val model = f.openSynced()
        f.holdSend(model)
        model.editDurable("Follow-up")
        f.releaseSend.countDown()
        val state =
            model.uiState.first {
                it.entry(target).receipt?.disposition == TextDisposition.Accepted &&
                    it.draft(target)?.needsSave == false
            }
        assertEquals("Follow-up", state.entry(target).text)
        val writes = f.api.requests.filter { it.method == "PUT" }.map { it.jsonBody() }
        assertEquals(2, writes.size)
        assertEquals(initial, writes.first()["sync"])
        assertEquals(JsonPrimitive(true), writes.first()["sent"])
        assertEquals(JsonNull, writes.first()["draftUserMessage"])
        assertEquals(reset, writes.last()["sync"])
        assertEquals(JsonPrimitive(false), writes.last()["sent"])
        assertEquals("Follow-up", writes.last().plainText())
    }

    @Test
    fun failedFollowUpAttachmentDoesNotBlockResetOfTheAcceptedDraft() = check { f ->
        val initial = syncSnapshot(4)
        val reset = syncSnapshot(5)
        f.api.drafts[path] = JsonObject(plainDraftDocument("Original") + ("sync" to initial))
        f.acceptSyncedDrafts(path) { reset }
        val model = f.openSynced()
        f.holdSend(model)
        model.edit(target, "Next")
        val file = f.store.registerAttachment("gone.txt", failingInputStream())
        model.addAttachments(model.draftInput(target.key, target.key), listOf(file))
        model.uiState.first {
            it.attachments(target).singleOrNull()?.failure == AttachmentFailure.SourceUnavailable
        }
        f.releaseSend.countDown()
        val state =
            model.uiState.first {
                it.entry(target).receipt?.disposition == TextDisposition.Accepted &&
                    it.sync(target) == ComposerSync.Idle &&
                    it.persistence == ComposerPersistence.Durable
            }
        val draft = checkNotNull(state.draft(target))
        assertTrue(draft.dirty)
        assertFalse(draft.resetAfterSend)
        assertEquals(reset, draft.sync)
        assertEquals("Next", draft.text)
        val clear = f.api.requests.single { it.method == "PUT" }.jsonBody()
        assertEquals(initial, clear["sync"])
        assertEquals(JsonPrimitive(true), clear["sent"])
        assertEquals(JsonNull, clear["draftUserMessage"])

        model.removeAttachment(draft.attachments.single().key)
        model.uiState.first { it.draft(target)?.needsSave == false }
        val writes = f.api.requests.filter { it.method == "PUT" }.map { it.jsonBody() }
        assertEquals(2, writes.size)
        assertEquals(reset, writes.last()["sync"])
        assertEquals(JsonPrimitive(false), writes.last()["sent"])
        assertEquals("Next", writes.last().plainText())
    }

    private suspend fun Fixture.acceptRetry(
        model: ChatComposerModel,
        eventId: String,
    ): ComposerState {
        api.rejectSend = false
        model.retryRejectedSend(CHAT_PERSONAL, eventId)
        return model.uiState.first {
            it.entry(target).receipt?.disposition == TextDisposition.Accepted &&
                it.draft(target)?.needsSave == false
        }
    }

    private fun assertSignedDraftReset(f: Fixture) {
        val reset = f.api.requests.single { it.method == "PUT" }.jsonBody()
        assertEquals(syncSnapshot(4), reset["sync"])
        assertEquals(JsonPrimitive(true), reset["sent"])
        assertEquals(JsonNull, reset["draftUserMessage"])
    }

    private suspend fun rejectOriginal(f: Fixture): Pair<ChatComposerModel, String> {
        f.api.drafts[path] =
            JsonObject(plainDraftDocument("Original") + ("sync" to syncSnapshot(4)))
        f.acceptSyncedDrafts(path)
        f.api.rejectSend = true
        val model = f.openSynced()
        model.send(target)
        val rejected =
            model.uiState.first {
                it.entry(target).receipt?.disposition == TextDisposition.Rejected &&
                    target.key !in it.busy
            }
        val eventId = checkNotNull(rejected.entry(target).receipt).eventId
        assertFalse(checkNotNull(rejected.draft(target)).needsSave)
        return model to eventId
    }

    @Test
    fun acceptedRetryClearsTheOriginalSignedDraftOnce() = check { f ->
        val (model, eventId) = rejectOriginal(f)
        f.acceptRetry(model, eventId)
        assertSignedDraftReset(f)
    }

    @Test
    fun retryAfterReadingTheSameSignedDraftClearsItOnce() = check { f ->
        val (model, eventId) = rejectOriginal(f)
        model.open(target)
        model.uiState.first { it.entry(target).text == "Original" }
        assertEquals("", f.acceptRetry(model, eventId).entry(target).text)
        assertSignedDraftReset(f)
    }

    @Test
    fun retryAfterANewerVersionWithIdenticalTextKeepsThatDraft() = check { f ->
        val (model, eventId) = rejectOriginal(f)
        val newer = syncSnapshot(4, epoch = 2)
        f.api.drafts[path] = JsonObject(plainDraftDocument("Original") + ("sync" to newer))
        model.open(target)
        model.uiState.first { it.draft(target)?.sync == newer }
        val state = f.acceptRetry(model, eventId)
        assertEquals("Original", state.entry(target).text)
        assertEquals(newer, state.draft(target)?.sync)
        assertTrue(f.api.requests.none { it.method == "PUT" || it.method == "PATCH" })
    }

    @Test
    fun retryLeavesASavedLocalEditEvenWhenTheReceiptReusesTheSameSnapshot() = check { f ->
        val (model, eventId) = rejectOriginal(f)
        model.edit(target, "Local follow-up")
        model.uiState.first { it.draft(target)?.needsSave == false }
        assertEquals("Local follow-up", f.acceptRetry(model, eventId).entry(target).text)
        val write = f.api.requests.single { it.method == "PUT" }.jsonBody()
        assertEquals(JsonPrimitive(false), write["sent"])
        assertEquals("Local follow-up", write.plainText())
    }

    private suspend fun rejectAndRefresh(f: Fixture): Pair<ChatComposerModel, String> {
        val (model, eventId) = rejectOriginal(f)
        val sync = syncSnapshot(7, epoch = 2)
        val artifact = ComposerMentionTarget.Artifact(CHAT_EVENT, "Plan")
        val mention = ComposerInlineMention(0, artifact.title.length, artifact)
        val remote = plainDraftDocument(artifact.title, mentions = listOf(mention))
        f.api.drafts[path] = JsonObject(remote + ("sync" to sync))
        model.open(target)
        val refreshed = model.uiState.first { it.draft(target)?.sync == sync }
        assertEquals(listOf(mention), refreshed.mentions(target))
        assertTrue(refreshed.canRetryRejectedSend(CHAT_PERSONAL, eventId))
        return model to eventId
    }

    @Test
    fun acceptedRetryLeavesTheNewDraftFromAnotherDeviceUntouched() = check { f ->
        val (model, eventId) = rejectAndRefresh(f)
        val state = f.acceptRetry(model, eventId)
        assertEquals("Original", f.api.inputs.getValue(eventId)["prompt"]?.jsonPrimitive?.content)
        assertEquals(
            ComposerMentionTarget.Artifact(CHAT_EVENT, "Plan"),
            state.mentions(target).single().target,
        )
        assertTrue(f.api.requests.none { it.method == "PUT" || it.method == "PATCH" })
    }

    @Test
    fun rejectedRetrySavesDeletionOfTheLastReferenceFromAnotherDevice() = check { f ->
        val (model, eventId) = rejectAndRefresh(f)
        val retrying = CompletableDeferred<Unit>()
        f.api.beforeSendReturn = {
            retrying.complete(Unit)
            check(f.releaseSend.await(15, TimeUnit.SECONDS))
        }
        model.retryRejectedSend(CHAT_PERSONAL, eventId)
        retrying.await()
        model.editDurable("")
        assertTrue(f.api.requests.none { it.method == "PUT" })
        f.releaseSend.countDown()
        val settled =
            model.uiState.first {
                it.entry(target).pending == null && it.draft(target)?.needsSave == false
            }
        assertEquals(TextDisposition.Rejected, settled.entry(target).receipt?.disposition)
        val clear = f.api.requests.single { it.method == "PUT" }.jsonBody()
        assertEquals(syncSnapshot(7, epoch = 2), clear["sync"])
        assertEquals(JsonPrimitive(false), clear["sent"])
        assertEquals(JsonNull, clear["draftUserMessage"])
    }

    @Test
    fun interruptedSendReopensTheSignedDraftWithoutUploadingAnEmptyEdit() = check { f ->
        val artifact = ComposerMentionTarget.Artifact(CHAT_EVENT, "Plan")
        val mention = ComposerInlineMention(0, artifact.title.length, artifact)
        val remote = plainDraftDocument(artifact.title, mentions = listOf(mention))
        f.api.drafts[path] = JsonObject(remote + ("sync" to syncSnapshot(4)))
        f.acceptSyncedDrafts(path)
        val sending = CompletableDeferred<Unit>()
        f.api.beforeSendReturn = {
            sending.complete(Unit)
            check(f.releaseSend.await(15, TimeUnit.SECONDS))
        }
        val model = f.openSynced()
        model.send(target)
        sending.await()
        model.awaitPersistence()

        val read = CompletableDeferred<Unit>()
        f.api.beforeDraftRead = { read.complete(Unit) }
        model.open(target)
        read.await()
        val inFlight = model.awaitSync()
        assertNotNull(inFlight.entry(target).pending)
        assertFalse(checkNotNull(inFlight.draft(target)).hasContent)

        f.reopen()
        f.releaseSend.countDown()
        val restored = f.open().awaitSync(durable = true)
        assertEquals(listOf(mention), restored.mentions(target))
        assertNull(restored.entry(target).pending)
        assertEquals(1, f.posts())
        assertTrue(f.api.requests.none { it.method == "PUT" || it.method == "PATCH" })
    }
}

internal class ComposerDraftSaveDuringSendTest : ComposerJournalTestFixture() {
    private val path = "/api/chat-threads/$CHAT_PERSONAL/draft"

    private enum class Delivery {
        Pending,
        Accepted,
        RetryDuringRefresh,
        RetryAfterRefresh,
    }

    private suspend fun Fixture.sendDuringSupersededSave(delivery: Delivery) {
        val original = syncSnapshot(4)
        val newer = syncSnapshot(7, epoch = 2)
        api.drafts[path] = JsonObject(plainDraftDocument("Saved") + ("sync" to original))
        val saving = RequestBarrier(timeoutSeconds = 15)
        api.chats.interceptCommandPath(path, "PUT") { request ->
            api.requests += request
            saving.hold()
            jsonResponse("""{"sync":$newer,"refresh":true}""")
        }
        val model = openSynced()
        val oldList = ChatDraftOrder.current()
        val refreshing = RequestBarrier(timeoutSeconds = 15)
        fun retry() {
            val receipt = checkNotNull(model.entry().receipt)
            assertEquals(TextDisposition.Rejected, receipt.disposition)
            api.rejectSend = false
            model.retryRejectedSend(CHAT_PERSONAL, receipt.eventId)
            assertNotNull(model.entry().pending)
        }
        model.edit(target, "Original")
        releaseLatches(saving.latch, refreshing.latch, releaseSend) {
            saving.await()
            // Web sent the previous draft and started another before Android's save arrived.
            api.drafts[path] = JsonObject(plainDraftDocument("From Web") + ("sync" to newer))
            val newerList = ChatDraftOrder.current()
            api.beforeDraftRead = { refreshing.hold() }
            if (delivery == Delivery.Pending) holdSend(model)
            else {
                api.rejectSend = delivery != Delivery.Accepted
                model.send(target)
                model.uiState.first { it.entry(target).receipt != null && target.key !in it.busy }
            }
            saving.release()
            refreshing.await()
            if (delivery == Delivery.RetryDuringRefresh) retry()
            val flags = model.uiState.value.listDraftFlags()
            val marked = setOf(CHAT_PERSONAL)
            assertTrue(draftThreadIdsFromFlags(marked, flags, oldList).isEmpty())
            assertEquals(marked, draftThreadIdsFromFlags(marked, flags, newerList))
            assertTrue(draftThreadIdsFromFlags(emptySet(), flags, newerList).isEmpty())
        }

        model.awaitSync(durable = true)
        if (delivery == Delivery.RetryAfterRefresh) retry()
        val settled =
            model.uiState.first {
                it.entry(target).receipt?.disposition == TextDisposition.Accepted &&
                    it.draft(target)?.needsSave == false
            }
        assertEquals("From Web", settled.entry(target).text)
        assertEquals(newer, settled.draft(target)?.sync)
        assertEquals(
            setOf(CHAT_PERSONAL),
            draftThreadIdsFromFlags(emptySet(), settled.listDraftFlags()),
        )
        assertEquals(original, api.requests.single { it.method == "PUT" }.jsonBody()["sync"])
    }

    @Test
    fun supersededAutosaveReleasesTheListMarkerWhileSending() = check { f ->
        f.sendDuringSupersededSave(Delivery.Pending)
    }

    @Test
    fun supersededAutosavePreservesTheNewWebDraftAfterAcceptance() = check { f ->
        f.sendDuringSupersededSave(Delivery.Accepted)
    }

    @Test
    fun retryDuringRefreshDoesNotHideTheNewWebDraft() = check { f ->
        f.sendDuringSupersededSave(Delivery.RetryDuringRefresh)
    }

    @Test
    fun retryAfterASupersededAutosaveLeavesTheNewerDraftAlone() = check { f ->
        f.sendDuringSupersededSave(Delivery.RetryAfterRefresh)
    }

    @Test
    fun lateSaveAfterRejectedSendDoesNotUploadTheAutomaticClear() = check { f ->
        val saved = syncSnapshot(7)
        f.api.drafts[path] = JsonObject(plainDraftDocument("") + ("sync" to syncSnapshot(4)))
        val saving = RequestBarrier(timeoutSeconds = 15)
        f.acceptSyncedDrafts(path) {
            saving.hold()
            saved
        }
        f.api.rejectSend = true
        val model = f.openSynced()
        model.edit(target, "Original")
        saving.run {
            saving.await()
            model.send(target)
            model.uiState.first {
                it.entry(target).receipt?.disposition == TextDisposition.Rejected
            }
        }

        val draft = checkNotNull(model.awaitSync(durable = true).draft(target))
        assertEquals(saved, draft.sync)
        assertFalse(draft.needsSave)
        assertEquals(
            "Original",
            f.api.requests.single { it.method == "PUT" }.jsonBody().plainText(),
        )
    }

    @Test
    fun rejectedProjectSendRestoresReferencesAgainstTheSaveCompletedDuringSend() = check { f ->
        val project = ComposerTarget(projectId = CHAT_PROJECT)
        val path = "/api/chat-drafts/composer"
        val initial = syncSnapshot(4)
        val saved = syncSnapshot(7)
        f.api.drafts[path] = JsonObject(plainDraftDocument("") + ("sync" to initial))
        val saving = RequestBarrier(timeoutSeconds = 15)
        f.acceptSyncedDrafts(path) {
            saving.hold()
            saved
        }
        f.api.rejectSend = true
        f.api.beforeSendReturn = { check(f.releaseSend.await(15, TimeUnit.SECONDS)) }

        val model = f.open(project)
        model.awaitSync(dests = arrayOf(project))
        val artifact = ComposerMentionTarget.Artifact(CHAT_EVENT, "Plan")
        val mention = ComposerInlineMention(0, artifact.title.length, artifact)
        model.edit(project, ComposerInlineContent(artifact.title, listOf(mention)))
        saving.run {
            saving.await()
            model.send(project)
            model.edit(project, "Next")
        }
        model.awaitSync(dests = arrayOf(project))
        assertNotNull(model.entry(project).pending)
        assertEquals(initial, f.api.requests.single { it.method == "PUT" }.jsonBody()["sync"])

        f.releaseSend.countDown()
        model.uiState.first {
            it.entry(project).pending == null && it.draft(project)?.needsSave == false
        }
        val writes = f.api.requests.filter { it.method == "PUT" }
        assertEquals(2, writes.size)
        val restored = writes.last().jsonBody()
        assertEquals(saved, restored["sync"])
        val content = checkNotNull(restored.editableContent())
        assertEquals("Plan\n\nNext", content.text)
        assertEquals(listOf(mention), content.mentions)
    }
}

internal class ComposerJournalRecoveryTest : ComposerJournalTestFixture() {
    private suspend fun pending(
        f: Fixture,
        dest: ComposerTarget = target,
        initial: String = "Original input 你好 👋",
        followUp: String = "Newer draft **kept**",
        waitReady: suspend (ChatComposerModel) -> Unit = { it.awaitPersistence() },
    ): ChatComposerModel {
        val model = f.open(dest)
        waitReady(model)
        val sent = CompletableDeferred<Unit>()
        f.api.beforeSendReturn = {
            sent.complete(Unit)
            check(f.releaseSend.await(15, TimeUnit.SECONDS))
        }
        model.edit(dest, initial)
        model.send(dest)
        sent.await()
        model.editDurable(followUp, dest)
        assertEquals(1, f.posts())
        assertNotNull(model.entry(dest).pending)
        return model
    }

    private val path = "/api/chat-threads/$CHAT_PERSONAL/draft"

    private suspend fun Fixture.sendWithFailedClear(model: ChatComposerModel) {
        val saved = api.drafts.getValue(path)
        val previous = api.chats.commandResponse
        val signed = "sync" in saved
        val method = if (signed) "PUT" else "PATCH"
        api.chats.interceptCommandPath(
            if (signed) path else path.removeSuffix("/draft"),
            method,
        ) { request ->
            api.requests += request
            MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
        }
        try {
            model.send(target)
            val state = model.awaitSync(ComposerSync.Failed, durable = true)
            assertEquals(TextDisposition.Accepted, state.entry(target).receipt?.disposition)
            assertEquals(
                JsonNull,
                api.requests.last { it.method == method }.jsonBody()["draftUserMessage"],
            )
            assertEquals(saved, api.drafts[path])
        } finally {
            api.chats.commandResponse = previous
        }
    }

    @Test
    fun suggestionKeepsTheNewWebReferenceAfterAnUnversionedClearFails() = check { f ->
        fun plan(id: String) = ComposerMentionTarget.Artifact(id, "Plan")
        val old = ComposerInlineMention(0, 4, plan(CHAT_EVENT))
        f.api.drafts[path] = plainDraftDocument("Plan", mentions = listOf(old))
        val model = f.openSynced()
        f.sendWithFailedClear(model)

        val replacement = ComposerInlineMention(0, 4, plan(CHAT_PROJECT))
        f.api.drafts[path] = plainDraftDocument("Plan", mentions = listOf(replacement))
        model.prependSuggestion("card", "preset", CHAT_PERSONAL, plainDraftDocument("Review"))
        val expected =
            plainDraftDocument("Review\n\nPlan", mentions = listOf(replacement.shiftedBy(8)))
        assertEquals(expected, model.awaitSync().draft(target)?.draftDocument())
        assertEquals(expected, f.api.drafts[path])
    }

    @Test
    fun suggestionDoesNotRestoreTheSentHandoffAfterItsClearFails() = check { f ->
        val model = f.model()
        val context =
            Json.parseToJsonElement("""{"type":"additional_info","text":"First action"}""")
                .jsonObject
        val first =
            plainDraftDocument("First", structuredParts = listOf(context, textDraftPart("First")))
        model.prependSuggestion("first", "preset", CHAT_PERSONAL, first)
        model.awaitSync()
        assertEquals(first, f.api.drafts[path])
        f.sendWithFailedClear(model)

        val next = plainDraftDocument("Next")
        model.prependSuggestion("second", "preset", CHAT_PERSONAL, next)
        assertEquals(next, model.awaitSync().draft(target)?.draftDocument())
        assertEquals(next, f.api.drafts[path])
    }

    @Test
    fun suggestionAfterRestartUsesTheNewSignedDraftWithoutClearingIt() = check { f ->
        f.api.drafts[path] = JsonObject(plainDraftDocument("First") + ("sync" to syncSnapshot(4)))
        val model = f.openSynced()
        f.sendWithFailedClear(model)
        f.reopen()

        val newer = syncSnapshot(7)
        f.api.drafts[path] = JsonObject(plainDraftDocument("Web") + ("sync" to newer))
        f.acceptSyncedDrafts(path)
        val start = f.api.requests.size
        val restored = f.model()
        restored.prependSuggestion("card", "preset", CHAT_PERSONAL, plainDraftDocument("Next"))
        assertEquals("Next\n\nWeb", restored.awaitSync().entry(target).text)
        val save = f.api.requests.drop(start).single { it.method == "PUT" }.jsonBody()
        assertEquals(newer, save["sync"])
        assertEquals(JsonPrimitive(false), save["sent"])
        assertEquals("Next\n\nWeb", save.plainText())
    }

    @Test
    fun suggestionUsesTheDestinationSnapshotOnFirstReadAndAfterAnotherDeviceEdits() = check { f ->
        f.acceptSyncedDrafts(path)
        val model = f.model()
        for (revision in listOf(4, 7)) {
            val sync = syncSnapshot(revision)
            val artifact = ComposerMentionTarget.Artifact(CHAT_EVENT, "Plan $revision")
            val mention = ComposerInlineMention(0, artifact.title.length, artifact)
            val remote = plainDraftDocument(artifact.title, mentions = listOf(mention))
            f.api.drafts[path] = JsonObject(remote + ("sync" to sync))
            model.prependSuggestion(
                "card-$revision",
                "preset",
                CHAT_PERSONAL,
                plainDraftDocument("Compare"),
            )
            model.uiState.first {
                it.sync(target) == ComposerSync.Saved && it.draft(target)?.needsSave == false
            }

            val write = f.api.requests.last { it.method != "GET" }
            assertEquals("PUT", write.method)
            val body = write.jsonBody()
            assertEquals(sync, body["sync"])
            val content = checkNotNull(body.editableContent())
            assertEquals("Compare\n\n${artifact.title}", content.text)
            assertEquals(artifact, content.mentions.single().target)
        }
    }

    @Test
    fun webReferencesSurviveQuoteEditsSyncAndReopeningTheJournal() = check { f ->
        val sync = syncSnapshot(4)
        val first =
            """{"type":"file","fileId":"first","filenameSnapshot":"Notes","contentType":"text/plain"}"""
        fun snapshot(suffix: String, leadingFile: Boolean) =
            Json.parseToJsonElement(
                    """{"draftUserMessage":{"version":1,"parts":[
                ${if (leadingFile) "$first," else ""}
                {"type":"artifact","artifactId":"$CHAT_EVENT","titleSnapshot":"Spec"},
                {"type":"feedback","quote":"Check","note":[
                    {"type":"workspace_skill","workspaceId":"$CHAT_PROJECT","name":"review","path":"review/SKILL.md","scope":"workspace"},
                    {"type":"text","text":"$suffix"}
                ]},
                ${if (leadingFile) "" else "$first,"}
                {"type":"file","fileId":"last","filenameSnapshot":"Plan","contentType":"text/plain"}
            ]},"draftAttachments":[
                {"id":"first","filename":"Notes","contentType":"text/plain","size":8,"url":"/artifacts/notes"},
                {"id":"last","filename":"Plan","contentType":"text/plain","size":7,"url":"/artifacts/plan"}
            ]}""",
                )
                .jsonObject
        f.api.drafts[path] = JsonObject(snapshot(" it", leadingFile = true) + ("sync" to sync))
        f.acceptSyncedDrafts(path)
        val model = f.open()
        val draft = checkNotNull(model.awaitSync(durable = true).draft(target))
        assertEquals("Spec", draft.textGaps.first().text)
        val block = draft.feedbackBlocks.single()
        assertEquals("/review it", block.noteText)
        model.edit(target, block.note.copy(text = block.noteText + "!"), block.id)
        model.awaitSync(durable = true)
        val expected = snapshot(" it!", leadingFile = false)
        val put = f.api.requests.single { it.method == "PUT" }.jsonBody()
        // The API models attachment sizes as Double, while the journal stores byte counts as Long.
        assertEquals(
            Json.decodeFromJsonElement<SaveThreadDraft>(
                JsonObject(expected + mapOf("sync" to sync, "sent" to JsonPrimitive(false))),
            ),
            Json.decodeFromJsonElement<SaveThreadDraft>(put),
        )
        f.reopen()
        assertEquals(expected, f.journal().drafts.getValue(target.key).draftDocument())
        assertEquals(0, f.posts())
    }

    @Test
    fun forwardedRunDraftStaysCompleteWhileNativeCandidateIsDurable() = check { f ->
        val rich =
            Json.parseToJsonElement(
                    """{"draftUserMessage":{"version":1,"parts":[{"type":"text","text":"Web draft "},{"type":"chat_thread","threadId":"$CHAT_PERSONAL","runId":"$CHAT_EVENT","titleSnapshot":"Saved conversation"}]},"draftAttachments":null}""",
                )
                .jsonObject
        f.api.drafts["/api/chat-threads/$CHAT_PERSONAL/draft"] = rich
        val model = f.open()
        model.awaitSync(ComposerSync.Unsupported)
        model.edit(target, "A separate native candidate")
        model.awaitSync(ComposerSync.Unsupported, durable = true)
        assertEquals(rich, f.api.service.composerDraft(ServerDraftTarget(CHAT_PERSONAL)))
        assertEquals("A separate native candidate", f.journal().drafts[target.key]!!.text)
        assertEquals(0, f.posts())
    }

    @Test
    fun offlineEditableDraftReopensAndSynchronizesWithoutReplayingAnySend() = check { f ->
        f.api.draftReadStatus = 503
        val first = f.open()
        first.awaitLoaded()
        val text = "Offline input retained across process owners 👋"
        first.edit(target, text)
        first.awaitSync(ComposerSync.Failed, durable = true)
        val original = first.uiState.value.journal!!.drafts[target.key]
        f.reopen()
        val restored = f.open()
        restored.uiState.first { it.journal != null && it.sync(target) == ComposerSync.Failed }
        assertEquals(original, restored.uiState.value.journal!!.drafts[target.key])
        assertEquals(text, restored.entry().text)
        assertEquals(0, f.posts())
        f.api.draftReadStatus = 200
        restored.open(target)
        restored.awaitSync(durable = true)
        assertEquals(text, f.serverText())
        assertEquals(0, f.posts())
    }

    @Test
    fun unreadableJournalFallsBackSilentlyInMemoryWithoutTouchingIdleFile() = check { f ->
        pending(f)
        val wire = Json.parseToJsonElement(f.file().readText()).jsonObject
        f.api.beforeSendReturn = {}
        f.releaseSend.countDown()
        var expectedPosts = 1
        for ((dest, broken) in
            listOf(target to "{}", ComposerTarget() to JsonObject(wire - "format").toString())) {
            val label = "destination=$dest"
            f.reopen()
            f.file().writeText(broken)
            val model = f.open(dest, f.api.identity.copy(sessionId = "renewed"))
            val failed = model.uiState.first { it.persistence != ComposerPersistence.Loading }
            assertEquals(label, ComposerPersistence.Failed, failed.persistence)
            assertTrue(label, checkNotNull(failed.journal).entries.isEmpty())
            assertTrue(label, failed.journal.drafts.isEmpty())
            assertFalse(label, failed.canSend(dest))
            runStep { model.observe(dest) }
            assertEquals(label, broken, f.file().readText())
            assertEquals(label, expectedPosts, f.posts())

            model.edit(dest, "Editable after read failure")
            assertTrue(label, model.uiState.value.canSend(dest))
            model.send(dest)
            model.uiState.first {
                val e = it.entry(dest)
                if (dest.threadId == null) e.createdThreadId != null else e.receipt != null
            }
            assertEquals(label, ++expectedPosts, f.posts())
        }
    }

    @Test
    fun reopeningExposesTheNewerDraftAndNeverReplaysThePreviousProcessSend() = check { f ->
        val original = pending(f).entry().copy(pending = null)
        assertNull(f.journal().entries[target.key]?.pending)
        f.reopen()
        val model = f.open(identity = f.api.identity.copy(sessionId = "renewed"))
        model.awaitPersistence()
        assertEquals(original, model.entry())
        assertEquals(1, f.posts())
        for (other in
            listOf(
                f.api.identity.copy(userId = "other-user"),
                f.api.identity.copy(workspaceId = "other-workspace"),
                f.api.identity.copy(apiOrigin = "https://other.example/"),
            )) {
            val state = f.open(identity = other).awaitPersistence()
            assertTrue("$other", checkNotNull(state.journal).entries.isEmpty())
            assertFalse("$other", state.canSend(target))
        }
        f.releaseSend.countDown()
        runStep { model.observe(target) }
        assertEquals(1, f.posts())
        assertEquals("Newer draft **kept**", model.entry().text)
        assertNull(model.entry().pending)
        assertNull(model.entry().receipt)
    }

    @Test
    fun openingAnOlderRecoveryJournalDiscardsTheSendAndKeepsTheResetAndDraft() = check { f ->
        val id = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
        val send =
            """{"threadId":"$CHAT_PERSONAL","prompt":"continue","clientEventId":"$id","hasTextContent":true,"userMessage":{"version":1,"parts":[{"type":"text","text":"continue"}]}}"""
        for (confirmed in listOf(false, true)) {
            val label = "confirmed=$confirmed"
            val outcome = if (confirmed) "\"reset\"" else "null"
            val entry =
                """{"pending":{"eventId":"$id","threadId":"$CHAT_PERSONAL","create":null,"send":$send,"stage":"Sending"},"recovery":{"selection":{"threadId":"$CHAT_PERSONAL","failureId":"failure","model":null,"priority":false},"send":$send,"reset":{"accountId":"account","idempotencyKey":"original-reset","windows":[]},"outcome":$outcome}}"""
            f.journalFile()
                .writeText(
                    """{"format":4,"entries":{"${target.key}":$entry},"drafts":{"${target.key}":{"text":"Still editing","dirty":true}}}""",
                )
            val state = f.open().awaitPersistence()
            assertEquals(label, "Still editing", state.entry(target).text)
            assertTrue(label, state.messagesFor(CHAT_PERSONAL).isEmpty())
            val migrated = f.journal().entries.getValue(target.key)
            assertNull(label, migrated.pending)
            assertNull(label, migrated.recovery?.send)
            assertEquals(label, "original-reset", migrated.recovery?.reset?.idempotencyKey)
            assertEquals(label, confirmed, migrated.recovery?.outcome != null)
            assertEquals(label, 0, f.posts())
            f.reopen()
        }
    }

    @Test
    fun firstSendStopsAtProcessRestartWhileTheNewerDraftSurvives() = check { f ->
        val dest = ComposerTarget()
        suspend fun ChatComposerModel.awaitReadySaved() = uiState.first {
            it.context == ComposerContext.Ready && it.sync(dest) == ComposerSync.Saved
        }
        pending(f, dest, "First message in flight", "Newer workspace draft") {
            it.awaitReadySaved()
        }
        assertNull(f.journal().entries[dest.key]?.pending)

        f.reopen()
        f.releaseSend.countDown()
        val state = f.open(dest).awaitReadySaved()
        assertEquals("Newer workspace draft", state.entry(dest).text)
        assertNull(state.entry(dest).pending)
        assertEquals(1, f.posts())
        assertEquals(1, f.api.inputs.size)
    }

    @Test
    fun missingFileAndWriterProducedEmptyJournalBothAllowNormalUse() = check { f ->
        val model = f.open()
        assertTrue(checkNotNull(model.awaitPersistence().journal).entries.isEmpty())
        assertTrue(checkNotNull(f.root.listFiles()).isEmpty())
        model.editDurable("An editable draft")
        model.editDurable("")
        val empty = f.file().readText()
        assertEquals(
            "3",
            Json.parseToJsonElement(empty).jsonObject.getValue("format").jsonPrimitive.content,
        )
        f.reopen()
        val restored = f.open()
        assertTrue(checkNotNull(restored.awaitPersistence().journal).entries.isEmpty())
        assertEquals(empty, f.file().readText())
        restored.edit(target, "Send after reopening an empty journal")
        assertTrue(restored.uiState.value.canSend(target))
        restored.send(target)
        restored.uiState.first { it.entry(target).receipt != null }
        assertEquals(1, f.posts())
    }
}

class ComposerWorkflowCatalogTest : AppFilesFixture() {

    private val reviewWorkflow = ComposerWorkflow("review", "review-changes", null, null)
    private val releaseWorkflow = ComposerWorkflow("release", "release-check", null, null)

    private fun WorkflowRepository.accepted(message: SendRequestVariant1UserMessage) =
        recordUse(sentWorkflowNames(message))

    private fun CoroutineScope.workflowCatalog(
        service: ComposerWorkflowService,
        file: File = temporary.newFile(),
    ) = WorkflowRepository(service, file, this, { true }, { throw it })

    private suspend fun withWorkflowCatalog(
        service: ComposerWorkflowService,
        file: File = temporary.newFile(),
        block: suspend CoroutineScope.(WorkflowRepository) -> Unit = {},
    ) = coroutineScope {
        val catalog = workflowCatalog(service, file)
        catalog.refresh()
        block(catalog)
    }

    @Test
    fun showsTheCatalogWhileRecentHistoryIsStillLoading() = runTest {
        val recentRequested = CompletableDeferred<Unit>()
        val recentResponse = CompletableDeferred<List<String>>()
        val service =
            WorkflowService(
                recent = {
                    recentRequested.complete(Unit)
                    recentResponse.await()
                },
            ) {
                listOf(releaseWorkflow)
            }
        withWorkflowCatalog(service) { catalog ->
            try {
                recentRequested.await()
                assertEquals(listOf(releaseWorkflow), catalog.state.value.snapshot?.workflows)
            } finally {
                recentResponse.complete(listOf(releaseWorkflow.id))
            }
            assertEquals(
                listOf(releaseWorkflow.id),
                catalog.state.first { it.snapshot?.recent?.isNotEmpty() == true }.snapshot?.recent,
            )
        }
    }

    @Test
    fun pathsInAcceptedMessagesDoNotRefreshTheWorkflowCatalog() = runTest {
        val file = temporary.newFile()
        var reads = 0
        val service =
            WorkflowService(recent = { emptyList() }) {
                reads++
                listOf(releaseWorkflow)
            }
        withWorkflowCatalog(service, file) { catalog ->
            catalog.state.first { it.snapshot != null }
            catalog.accepted(wireMessage(listOf(textDraftPart("Inspect /tmp/build.log"))))
            catalog.accepted(wireMessage(listOf(textDraftPart("/release-check /usr/bin/env"))))
        }
        val saved = Json.decodeFromString<ComposerWorkflowSnapshot>(file.readText())
        assertEquals(listOf(releaseWorkflow.id), saved.recent)
        assertEquals(1, reads)
    }

    @Test
    fun recordsOnlyCommandsTypedInTheBodyAndQuoteNotes() = runTest {
        val writes = mutableListOf<List<String>>()
        var reads = 0
        val service =
            WorkflowService(
                recent = { emptyList() },
                record = { ids ->
                    writes += ids
                    ids
                },
            ) {
                reads++
                listOf(releaseWorkflow, reviewWorkflow)
            }
        val skill =
            ComposerMentionTarget.WorkspaceSkill(
                    CHAT_PROJECT,
                    "release-check",
                    "release-check/SKILL.md",
                    "workspace",
                )
                .messagePart()
        val title = ComposerMentionTarget.Artifact(CHAT_PERSONAL, "/release-check").messagePart()
        val quote =
            Json.parseToJsonElement(
                    """{"type":"feedback","quote":"/release-check","note":[$skill,
                        {"type":"text","text":" /review-changes"}]}""",
                )
                .jsonObject
        withWorkflowCatalog(service) { catalog ->
            catalog.state.first { it.snapshot != null }
            catalog.accepted(wireMessage(listOf(skill, textDraftPart(" "), title)))
            catalog.accepted(wireMessage(listOf(title, textDraftPart("/release-check"), quote)))
            catalog.accepted(wireMessage(listOf(skill, textDraftPart(" /release-check"))))
        }

        assertEquals(listOf(listOf(reviewWorkflow.id), listOf(releaseWorkflow.id)), writes)
        assertEquals(1, reads)
    }

    @Test
    fun recordsAnAcceptedCommandFromTheCatalogRefreshAlreadyInFlight() = runTest {
        val refreshStarted = CompletableDeferred<Unit>()
        val refreshResponse = CompletableDeferred<List<ComposerWorkflow>>()
        val writes = mutableListOf<List<String>>()
        var recentReads = 0
        val file = temporary.newFile()
        // Snapshot persisted when the catalog serialized generated API rows directly.
        file.writeText(
            """
            {
              "workflows": [{"id":"review","name":"review-changes","displayName":null,"description":null}],
              "recent": ["review"]
            }
            """
                .trimIndent(),
        )
        val service =
            WorkflowService(
                recent = {
                    recentReads++
                    listOf(reviewWorkflow.id)
                },
                record = { ids ->
                    writes += ids
                    ids + reviewWorkflow.id
                },
            ) {
                refreshStarted.complete(Unit)
                refreshResponse.await()
            }
        withWorkflowCatalog(service, file) { catalog ->
            try {
                refreshStarted.await()
                assertEquals(
                    ComposerWorkflowSnapshot(listOf(reviewWorkflow), listOf(reviewWorkflow.id)),
                    catalog.state.value.snapshot,
                )
                runStep { catalog.accepted(wireMessage(listOf(textDraftPart("/release-check")))) }
            } finally {
                refreshResponse.complete(listOf(reviewWorkflow, releaseWorkflow))
            }
        }
        assertEquals(listOf(listOf(releaseWorkflow.id)), writes)
        assertEquals(0, recentReads)
        val saved = Json.decodeFromString<ComposerWorkflowSnapshot>(file.readText())
        assertEquals(listOf(releaseWorkflow.id, reviewWorkflow.id), saved.recent)
    }

    @Test
    fun failedRecentWritePromotesLocallyAndReopensWithTheConfirmedOrder() = runTest {
        val workflows = listOf(reviewWorkflow, releaseWorkflow)
        val confirmed = listOf(reviewWorkflow.id)
        val file = temporary.newFile()
        val failingWrite =
            WorkflowService(
                recent = { confirmed },
                record = { throw httpError(503) },
            ) {
                workflows
            }
        withWorkflowCatalog(failingWrite, file) { catalog ->
            catalog.state.first { it.snapshot?.recent == confirmed }
            catalog.accepted(wireMessage(listOf(textDraftPart("/release-check"))))
            assertEquals(
                listOf(releaseWorkflow.id, reviewWorkflow.id),
                catalog.state
                    .first { it.snapshot?.recent?.firstOrNull() == releaseWorkflow.id }
                    .snapshot
                    ?.recent,
            )
        }
        val refreshGate = SuspendGate()
        val heldRead =
            WorkflowService(recent = { confirmed }) {
                refreshGate.hold()
                workflows
            }
        withWorkflowCatalog(heldRead, file) { reopened ->
            completeOnExit(refreshGate.release) {
                refreshGate.started.await()
                assertEquals(
                    ComposerWorkflowSnapshot(workflows, confirmed),
                    reopened.state.value.snapshot,
                )
            }
        }
    }

    @Test
    fun restoresConfirmedCatalogForTheSameScopeAndClearsItOnDeniedRead() = runTest {
        val store =
            ComposerJournalStore(ApplicationProvider.getApplicationContext(), temporary.root)
        val identity =
            WorkspaceIdentity("https://api.example/", "user-a", "session-a", "org-a", "scope-a")
        val file = store.workflowCacheFile(identity)
        val item = ComposerWorkflow("workflow", "release-check", "Release check", null)
        try {
            withWorkflowCatalog(WorkflowService { listOf(item) }, file)

            val allowResponse = CompletableDeferred<Unit>()
            val reads = Channel<Unit>(4)
            val denied = WorkflowService {
                reads.send(Unit)
                allowResponse.await()
                throw httpError(403)
            }
            coroutineScope {
                val reopened =
                    workflowCatalog(
                        denied,
                        store.workflowCacheFile(identity.copy(sessionId = "session-b")),
                    )
                val otherAccount =
                    workflowCatalog(
                        denied,
                        store.workflowCacheFile(identity.copy(userId = "user-b")),
                    )
                val otherAccess =
                    workflowCatalog(
                        denied,
                        store.workflowCacheFile(identity.copy(authorizationScope = "scope-b")),
                    )
                val otherWorkspace =
                    workflowCatalog(
                        denied,
                        store.workflowCacheFile(identity.copy(workspaceId = "org-b")),
                    )
                reopened.refresh()
                otherWorkspace.refresh()
                otherAccount.refresh()
                otherAccess.refresh()
                try {
                    repeat(4) { reads.receive() }
                    val restored = reopened.state.first { it.snapshot != null }
                    assertEquals(
                        ComposerWorkflowSnapshot(listOf(item), listOf(item.id)),
                        restored.snapshot,
                    )
                    assertNull(otherAccount.state.value.snapshot)
                    assertNull(otherWorkspace.state.value.snapshot)
                    assertNull(otherAccess.state.value.snapshot)
                } finally {
                    allowResponse.complete(Unit)
                    reads.close()
                }
                assertNull(reopened.state.first { it.failed }.snapshot)
            }
            assertFalse(file.exists())
        } finally {
            withContext(NonCancellable) { withTimeout(5_000) { store.close() } }
        }
    }

    @Test
    fun acceptedCommandRunsDuringRecentHistoryRetryWithoutBeingOverwritten() = runTest {
        val firstAttempt = CompletableDeferred<Unit>()
        val recentAttempts = mutableListOf<Long>()
        val writes = mutableListOf<List<String>>()
        val service =
            WorkflowService(
                recent = {
                    recentAttempts += testScheduler.currentTime
                    firstAttempt.complete(Unit)
                    if (recentAttempts.size == 1) throw httpError(503)
                    listOf(reviewWorkflow.id)
                },
                record = { ids ->
                    writes += ids
                    ids
                },
            ) {
                listOf(reviewWorkflow, releaseWorkflow)
            }
        withWorkflowCatalog(service) { catalog ->
            runStep { firstAttempt.await() }
            assertEquals(listOf(0L), recentAttempts)

            catalog.accepted(wireMessage(listOf(textDraftPart("/release-check"))))
            assertEquals(
                listOf(releaseWorkflow.id),
                catalog.state
                    .first { it.snapshot?.recent == listOf(releaseWorkflow.id) }
                    .snapshot
                    ?.recent,
            )
            assertEquals(listOf(listOf(releaseWorkflow.id)), writes)

            advanceAndRun(6_000L)
            assertEquals(listOf(0L), recentAttempts)
            assertEquals(listOf(releaseWorkflow.id), catalog.state.value.snapshot?.recent)
        }
    }

    @Test
    fun hostAdapterReadsCurrentSnapshotLazilyAndTracksRefreshDenialAndRecency() = runTest {
        val file = temporary.newFile()
        file.writeText(
            Json.encodeToString(
                ComposerWorkflowSnapshot(listOf(reviewWorkflow), listOf(reviewWorkflow.id)),
            ),
        )
        val firstReadStarted = CompletableDeferred<Unit>()
        val firstReadGate = CompletableDeferred<List<ComposerWorkflow>>()
        var reads = 0
        var denyNext = false
        val service =
            WorkflowService(
                recent = { listOf(reviewWorkflow.id) },
                record = { ids -> ids + reviewWorkflow.id },
            ) {
                reads++
                when {
                    reads == 1 -> {
                        firstReadStarted.complete(Unit)
                        firstReadGate.await()
                    }
                    denyNext -> throw httpError(403)
                    else -> listOf(reviewWorkflow, releaseWorkflow)
                }
            }
        coroutineScope {
            val repository = workflowCatalog(service, file)
            val adapter = repository.composerWorkflowCatalog()
            assertEquals(0, repository.state.subscriptionCount.value)
            assertNull(adapter.current().snapshot)

            val visit = launch { adapter.showSuggestions(CHAT_PERSONAL) }
            try {
                firstReadStarted.await()
                assertEquals(0, repository.state.subscriptionCount.value)
                assertEquals(
                    listOf(ComposerWorkflowChoice("review", "review-changes", null, null)),
                    adapter.current().snapshot?.workflows,
                )
                assertEquals(listOf(reviewWorkflow.id), adapter.current().snapshot?.recent)

                val seen = mutableListOf<ComposerWorkflowState>()
                val collector = launch { adapter.updates.collect(seen::add) }
                try {
                    runStep {}
                    assertEquals(1, repository.state.subscriptionCount.value)
                    assertEquals(adapter.current(), seen.last())

                    firstReadGate.complete(listOf(reviewWorkflow, releaseWorkflow))
                    val loaded = adapter.updates.first { it.snapshot?.workflows?.size == 2 }
                    assertEquals(1, reads)
                    assertEquals(
                        listOf("review", "release"),
                        loaded.snapshot?.workflows?.map { it.id },
                    )
                    assertEquals(loaded, adapter.current())

                    repository.accepted(wireMessage(listOf(textDraftPart("/release-check"))))
                    val recorded =
                        adapter.updates.first {
                            it.snapshot?.recent == listOf(releaseWorkflow.id, reviewWorkflow.id)
                        }
                    assertEquals(recorded, adapter.current())

                    denyNext = true
                    repository.refresh()
                    val denied = adapter.updates.first { it.failed }
                    runStep {}
                    assertNull(denied.snapshot)
                    assertEquals(1L, denied.accessGeneration)
                    assertEquals(denied, adapter.current())
                    assertEquals(denied, seen.last())
                } finally {
                    collector.cancelAndJoin()
                }
            } finally {
                firstReadGate.complete(listOf(reviewWorkflow, releaseWorkflow))
                visit.cancelAndJoin()
            }
            assertEquals(0, repository.state.subscriptionCount.value)
        }
    }

    private class WorkflowService(
        private val recent: suspend () -> List<String> = { listOf("workflow") },
        private val record: suspend (List<String>) -> List<String> = { it },
        private val read: suspend () -> List<ComposerWorkflow>,
    ) : ComposerWorkflowService {
        override suspend fun composerWorkflows() = read()

        override suspend fun recentComposerWorkflows() = recent()

        override suspend fun recordComposerWorkflowUse(ids: List<String>) = record(ids)
    }
}
