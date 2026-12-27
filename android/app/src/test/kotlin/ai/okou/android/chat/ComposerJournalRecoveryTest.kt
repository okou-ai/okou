@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.*
import ai.okou.android.auth.*
import ai.okou.android.chat.ChatComposerModel as ComposerModel
import ai.okou.android.workflows.*
import ai.okou.android.workflows.ComposerWorkflowSnapshot as WorkflowSnapshot
import androidx.lifecycle.*
import androidx.test.core.app.ApplicationProvider
import java.io.*
import java.util.concurrent.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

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
        expectAfter(50) { assertEquals("ab", savedText()) }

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
        val previousOrNull =
            sender.uiState
                .first { it.entry(project).createdThreadId != null }
                .entry(project)
                .createdThreadId
        val previous = checkNotNull(previousOrNull)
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
        f.api.chats.interceptCommandPath(conditionalPath, "PUT") { request ->
            f.api.requests += request
            f.api.drafts[path] = JsonObject(plainDraftDocument("From Web") + ("sync" to newer))
            listDuringReset.complete(ChatDraftOrder.current())
            """{"sync":$newer,"refresh":true}""".toJsonResponse()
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
        model: ComposerModel,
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
        val jsonText =
            """{"draftUserMessage":{"version":1,"parts":[{"type":"text","text":"Web","marks":["bold"]}]},"draftAttachments":null}"""
        val rich = parseJsonObject(jsonText)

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
            val clearing = body["sent"] == JsonPrimitive("ifUnchanged")
            val version = if (clearing) syncSnapshot(6) else saved
            f.api.drafts[path] = JsonObject(body - "sent" + ("sync" to version))
            if (!clearing) writing.hold()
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
        assertAllFalse(draft.hasContent, draft.needsSave)
        val requests =
            f.api.requests.filter { it.requestUrl?.encodedPath in listOf(path, conditionalPath) }
        assertEquals(listOf("GET", "PUT", "GET", "PUT"), requests.map { it.method })
        val clear = requests.last().jsonBody()
        assertEquals(JsonPrimitive("ifUnchanged"), clear["sent"])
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

internal class ComposerFollowUpPatchTest : ComposerJournalTestFixture() {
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

    @Test fun acceptedFollowUpStillClearsAfterItsLatePatchReceipt() = check { it.assertCleared() }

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
}

internal class ComposerDraftDeliveryTest : ComposerDraftRetryFixture() {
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
        val actual = f.api.requests.single { it.method == "PATCH" }.jsonBody()["draftUserMessage"]
        assertEquals(JsonNull, actual)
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
        assertEquals(JsonPrimitive("replaceIfUnchanged"), body["sent"])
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
        assertEquals(JsonPrimitive("ifUnchanged"), writes.first()["sent"])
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
        assertEquals(JsonPrimitive("ifUnchanged"), clear["sent"])
        assertEquals(JsonNull, clear["draftUserMessage"])

        model.removeAttachment(draft.attachments.single().key)
        model.uiState.first { it.draft(target)?.needsSave == false }
        val writes = f.api.requests.filter { it.method == "PUT" }.map { it.jsonBody() }
        assertEquals(2, writes.size)
        assertEquals(reset, writes.last()["sync"])
        assertEquals(JsonPrimitive(false), writes.last()["sent"])
        assertEquals("Next", writes.last().plainText())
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

    private suspend fun Fixture.retryWithUnseenDraft(text: String) {
        val (model, eventId) = rejectOriginal(this)
        replaceBeforeRetry(text)
        acceptRetry(model, eventId)
        assertEquals("Original", api.inputs.getValue(eventId)["prompt"]?.jsonPrimitive?.content)
        fun assertReplacement(state: ComposerState) {
            assertEquals(text, state.entry(target).text)
            assertEquals(syncSnapshot(5), state.draft(target)?.sync)
            assertEquals(
                setOf(CHAT_PERSONAL),
                draftThreadIdsFromFlags(emptySet(), state.listDraftFlags()),
            )
        }
        assertReplacement(model.awaitSync(durable = true))
        reopen()
        assertReplacement(open().awaitSync(durable = true))
        assertSignedDraftReset(this)
    }

    @Test
    fun retryPreservesANewerDraftBeforeTheChangeNotificationArrives() = check { f ->
        f.retryWithUnseenDraft("From Web")
    }

    @Test
    fun retryPreservesAnUnseenRevisionWithIdenticalText() = check { f ->
        f.retryWithUnseenDraft("Original")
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
        assertEquals(JsonPrimitive("replaceIfUnchanged"), write["sent"])
        assertEquals("Local follow-up", write.plainText())
    }

    @Test
    fun rejectedSaveDoesNotClaimIdenticalInputFromAnotherDevice() = check { f ->
        val (model, eventId) = rejectOriginal(f, "ABC")
        f.api.chats.interceptCommandPath(conditionalPath, "PUT") { request ->
            f.api.requests += request
            MockResponse().setResponseCode(400)
        }
        model.edit(target, "C")
        val failed = model.awaitSync(ComposerSync.Failed, durable = true)
        assertTrue(checkNotNull(failed.draft(target)).needsSave)
        assertEquals("ABC", f.serverText())

        f.api.drafts[path] = JsonObject(plainDraftDocument("C") + ("sync" to syncSnapshot(5)))
        f.persistNextSave(syncSnapshot(6))
        model.open(target)
        assertEquals("C\n\nC", model.awaitSync(durable = true).entry(target).text)
        assertEquals("C\n\nC", f.acceptRetry(model, eventId).entry(target).text)
        assertEquals("C\n\nC", f.serverText())
    }

    @Test
    fun aRejectedReplacementCannotClaimAnIdenticalRemoteDraftAfterRestart() = check { f ->
        val (model, _) = rejectOriginal(f, "ABC")
        f.api.chats.interceptCommandPath(conditionalPath, "PUT") {
            MockResponse().setResponseCode(400)
        }
        model.edit(target, "C")
        model.awaitSync(ComposerSync.Failed, durable = true)
        f.reopen()
        f.api.drafts[path] = JsonObject(plainDraftDocument("C") + ("sync" to syncSnapshot(5)))
        f.persistNextSave(syncSnapshot(6))
        assertEquals("C\n\nC", f.open().awaitSync(durable = true).entry(target).text)
        assertEquals("C\n\nC", f.serverText())
    }

    @Test
    fun unreadableReplacementReceiptDoesNotDuplicateTheSavedDraftOnRefresh() = check { f ->
        val (model, _) = rejectOriginal(f, "ABC")
        val saved = syncSnapshot(5)
        f.api.chats.interceptCommandPath(conditionalPath, "PUT") { request ->
            f.api.requests += request
            f.api.drafts[path] = request.jsonBody().savedReplacement(saved)
            """{"sync":$saved,"refresh":""".toJsonResponse()
        }
        model.edit(target, "C")
        val failed = model.awaitSync(ComposerSync.Failed, durable = true)
        assertTrue(checkNotNull(failed.draft(target)).needsSave)

        model.open(target)
        val confirmed = model.awaitSync(durable = true)
        assertEquals("C", confirmed.entry(target).text)
        assertEquals(saved, confirmed.draft(target)?.sync)
        assertEquals(1, f.api.requests.count { it.method == "PUT" })
    }

    @Test
    fun editsPersistedBeforeRestartContinueTheCommittedReplacement() = check { f ->
        f.reopenAfterLostReplacement("CD")
    }

    @Test
    fun erasingBeforeRestartDoesNotResurrectTheCommittedReplacement() = check { f ->
        f.reopenAfterLostReplacement("")
    }

    private suspend fun Fixture.reopenAfterLostReplacement(latest: String) {
        val (model, _) = rejectOriginal(this, "ABC")
        val saved = syncSnapshot(5)
        val saving = RequestBarrier(timeoutSeconds = 15)
        api.chats.interceptCommandPath(conditionalPath, "PUT") { request ->
            api.requests += request
            api.drafts[path] = request.jsonBody().savedReplacement(saved)
            saving.hold()
            """{"sync":$saved,"refresh":""".toJsonResponse()
        }
        saving.run {
            model.edit(target, "C")
            saving.await()
            model.editDurable(latest)
        }
        model.awaitSync(ComposerSync.Failed, durable = true)
        reopen()
        persistNextSave(syncSnapshot(6))
        val restored = open().awaitSync(durable = true)
        assertEquals(latest, restored.entry(target).text)
        assertEquals(latest, serverText())
        val edit = api.requests.single { it.method == "PUT" && it.requestUrl?.encodedPath == path }
        assertEquals(saved, edit.jsonBody()["sync"])
    }

    @Test
    fun typingDuringReopenContinuesTheDraftSavedBeforeTheLostReceipt() = check { f ->
        val (model, _) = rejectOriginal(f, "ABC")
        val saved = syncSnapshot(5)
        f.api.chats.interceptCommandPath(conditionalPath, "PUT") { request ->
            f.api.requests += request
            f.api.drafts[path] = request.jsonBody().savedReplacement(saved)
            f.api.draftReadStatus = 400
            MockResponse().setResponseCode(502)
        }
        model.edit(target, "C")
        model.awaitSync(ComposerSync.Failed, durable = true)
        f.reopen()

        f.api.draftReadStatus = 200
        f.persistNextSave(syncSnapshot(6))
        val reading = RequestBarrier(timeoutSeconds = 15)
        f.api.beforeDraftRead = { reading.hold() }
        val reopened = f.open()
        reading.run {
            reading.await()
            assertEquals("C", reopened.entry().text)
            reopened.editDurable("CD")
        }
        assertEquals("CD", reopened.awaitSync(durable = true).entry(target).text)
        assertEquals("CD", f.serverText())
        val edit =
            f.api.requests.single { it.method == "PUT" && it.requestUrl?.encodedPath == path }
        assertEquals(saved, edit.jsonBody()["sync"])
    }

    private suspend fun rejectAndRefresh(f: Fixture): Pair<ComposerModel, String> {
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
        val expectedArtifact = ComposerMentionTarget.Artifact(CHAT_EVENT, "Plan")
        assertEquals(expectedArtifact, state.mentions(target).single().target)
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

internal class ComposerDraftFollowUpTest : ComposerDraftRetryFixture() {
    private suspend fun Fixture.editDuringRetry(
        duringRefresh: Boolean,
        replacement: String,
        epoch: Int = 1,
    ) {
        // B and C each delete the character retained by the other if both edit ABC.
        val (model, eventId) = rejectOriginal(this, "ABC")
        val saved = syncSnapshot(6, epoch)
        persistNextSave(saved)
        replaceBeforeRetry(replacement, epoch)
        val blocked = RequestBarrier(timeoutSeconds = 15)
        if (duringRefresh) api.beforeDraftRead = { blocked.hold() }
        else api.beforeSendReturn = { blocked.hold() }
        api.rejectSend = false
        blocked.run {
            model.retryRejectedSend(CHAT_PERSONAL, eventId)
            blocked.await()
            model.editDurable("C")
        }
        val state =
            model.uiState.first {
                it.entry(target).receipt?.disposition == TextDisposition.Accepted &&
                    it.draft(target)?.needsSave == false &&
                    it.sync(target) == ComposerSync.Saved &&
                    it.persistence == ComposerPersistence.Durable
            }
        val expected = "$replacement\n\nC"
        assertEquals(expected, state.entry(target).text)
        assertEquals(saved, state.draft(target)?.sync)
        assertEquals("ABC", api.inputs.getValue(eventId)["prompt"]?.jsonPrimitive?.content)
        reopen()
        val reopened = open().awaitSync(durable = true)
        assertEquals(expected, reopened.entry(target).text)
        assertEquals(
            setOf(CHAT_PERSONAL),
            draftThreadIdsFromFlags(emptySet(), reopened.listDraftFlags()),
        )
        val writes = api.requests.filter { it.method == "PUT" }
        assertEquals(listOf(conditionalPath, path), writes.map { it.requestUrl?.encodedPath })
        val followUp = writes.last().jsonBody()
        assertEquals(syncSnapshot(5, epoch), followUp["sync"])
        assertEquals(JsonPrimitive(false), followUp["sent"])
        assertEquals(expected, followUp.plainText())
    }

    @Test
    fun overlappingTextDuringRetryPreservesBothDraftsAfterReopen() = check { f ->
        f.editDuringRetry(duringRefresh = false, replacement = "B")
    }

    @Test
    fun localInputDuringRefreshPreservesAnIdenticalReplacement() = check { f ->
        f.editDuringRetry(duringRefresh = true, replacement = "ABC")
    }

    @Test
    fun followUpPreservesTheNextDraftAfterAnotherDeviceSentTheOriginal() = check { f ->
        f.editDuringRetry(duringRefresh = true, replacement = "B", epoch = 2)
    }

    @Test
    fun replacementReadBeforeRetrySettlesKeepsTheFollowUpWithoutClearing() = check { f ->
        val (model, eventId) = rejectOriginal(f, "ABC")
        f.replaceBeforeRetry("B")
        val replacement = syncSnapshot(5)
        val sending = RequestBarrier(timeoutSeconds = 15)
        f.api.beforeSendReturn = { sending.hold() }
        f.api.rejectSend = false
        sending.run {
            model.retryRejectedSend(CHAT_PERSONAL, eventId)
            sending.await()
            model.editDurable("C")
            model.open(target)
            val loaded = model.uiState.first { it.draft(target)?.sync == replacement }
            assertEquals("B\n\nC", loaded.entry(target).text)
        }
        val state =
            model.uiState.first {
                it.entry(target).receipt?.disposition == TextDisposition.Accepted &&
                    it.draft(target)?.needsSave == false
            }
        assertEquals("B\n\nC", state.entry(target).text)
        val write = f.api.requests.single { it.method == "PUT" }.jsonBody()
        assertEquals(replacement, write["sync"])
        assertEquals(JsonPrimitive(false), write["sent"])
        assertEquals("B\n\nC", write.plainText())
    }

    private suspend fun Fixture.recoverInterruptedRetry(
        remote: String,
        revision: Int,
        epoch: Int = 1,
    ) {
        val (model, eventId) = rejectOriginal(this, "ABC")
        val snapshot = syncSnapshot(revision, epoch)
        api.drafts[path] = JsonObject(plainDraftDocument(remote) + ("sync" to snapshot))
        val saved = syncSnapshot(revision + 1, epoch)
        persistNextSave(saved)
        val sending = RequestBarrier(timeoutSeconds = 15)
        api.beforeSendReturn = { sending.hold() }
        api.rejectSend = false
        sending.run {
            model.retryRejectedSend(CHAT_PERSONAL, eventId)
            sending.await()
            model.editDurable("C")
            if (revision == 4) {
                // A notification about the submitted version cannot reattach the editor.
                val read = CompletableDeferred<Unit>()
                api.beforeDraftRead = { read.complete(Unit) }
                model.open(target)
                read.await()
                assertEquals("C", model.awaitSync(durable = true).entry(target).text)
            }
            assertEquals("C", journal().drafts.getValue(target.key).text)
            reopen()
        }

        val expected = "$remote\n\nC"
        val recovered = open().awaitSync(durable = true)
        assertNull(recovered.entry(target).pending)
        assertEquals(expected, recovered.entry(target).text)
        assertEquals(saved, recovered.draft(target)?.sync)
        assertEquals(expected, serverText())
        reopen()
        val reopened = open().awaitSync(durable = true)
        assertEquals(expected, reopened.entry(target).text)
        assertEquals(
            setOf(CHAT_PERSONAL),
            draftThreadIdsFromFlags(emptySet(), reopened.listDraftFlags()),
        )
        assertEquals(2, posts())
        assertEquals("ABC", api.inputs.getValue(eventId)["prompt"]?.jsonPrimitive?.content)
        val save = api.requests.single { it.method == "PUT" }
        assertEquals(path, save.requestUrl?.encodedPath)
        val body = save.jsonBody()
        assertEquals(snapshot, body["sync"])
        assertEquals(JsonPrimitive(false), body["sent"])
        assertEquals(expected, body.plainText())
    }

    @Test
    fun interruptedRetryKeepsBothOverlappingDraftsWithoutReplayingTheSend() = check { f ->
        f.recoverInterruptedRetry("B", revision = 5)
    }

    @Test
    fun interruptedRetryKeepsTheFollowUpWhenAnotherDeviceStartedTheNextDraft() = check { f ->
        f.recoverInterruptedRetry("B", revision = 6, epoch = 2)
    }

    @Test
    fun interruptedRetryReopensTheUnconfirmedOriginalAndTheFollowUpOnce() = check { f ->
        f.recoverInterruptedRetry("ABC", revision = 4)
    }

    @Test
    fun offlineEditOfALoadedDraftKeepsItsOriginalMergeBaseAfterRestart() = check { f ->
        val base = syncSnapshot(4)
        f.api.drafts[path] = JsonObject(plainDraftDocument("ABC") + ("sync" to base))
        f.open().awaitSync(durable = true)
        f.reopen()
        val offline = f.open(service = null)
        offline.awaitLoaded()
        offline.editDurable("BC")
        f.reopen()

        f.api.drafts[path] = JsonObject(plainDraftDocument("AB") + ("sync" to syncSnapshot(5)))
        f.api.chats.interceptCommandPath(path, "PUT") { request ->
            f.api.requests += request
            // Both editors started at ABC. One deleted A and the other deleted C.
            f.api.drafts[path] = JsonObject(plainDraftDocument("B") + ("sync" to syncSnapshot(6)))
            """{"sync":${syncSnapshot(6)},"refresh":true}""".toJsonResponse()
        }
        assertEquals("B", f.open().awaitSync(durable = true).entry(target).text)
        val save = f.api.requests.single { it.method == "PUT" }.jsonBody()
        assertEquals(base, save["sync"])
        assertEquals("BC", save.plainText())
    }
}

internal class ComposerDraftReplacementTest : ComposerDraftRetryFixture() {
    private suspend fun Fixture.editAfterRejection(remoteWinsDuringSave: Boolean) {
        val (model, eventId) = rejectOriginal(this, "ABC")
        val replacement = syncSnapshot(5)
        val remote = JsonObject(plainDraftDocument("B") + ("sync" to replacement))
        val saved = syncSnapshot(6)
        persistNextSave(saved)
        if (remoteWinsDuringSave) {
            api.chats.interceptCommandPath(conditionalPath, "PUT") { request ->
                api.requests += request
                // The first GET returned ABC. Web committed B before this PUT, without a signal.
                api.drafts[path] = remote
                """{"sync":$replacement,"refresh":true}""".toJsonResponse()
            }
        } else api.drafts[path] = remote
        model.edit(target, "C")
        fun assertBoth(state: ComposerState) {
            assertEquals("B\n\nC", state.entry(target).text)
            assertEquals(saved, state.draft(target)?.sync)
            assertEquals(
                setOf(CHAT_PERSONAL),
                draftThreadIdsFromFlags(emptySet(), state.listDraftFlags()),
            )
        }
        assertBoth(model.uiState.first { it.draft(target)?.needsSave == false })
        assertEquals("B\n\nC", serverText())
        assertEquals(1, posts())
        assertBoth(acceptRetry(model, eventId))
        assertEquals("ABC", api.inputs.getValue(eventId)["prompt"]?.jsonPrimitive?.content)
        reopen()
        assertBoth(open().awaitSync(durable = true))
        val writes = api.requests.filter { it.method == "PUT" }
        if (remoteWinsDuringSave) {
            assertEquals(listOf(conditionalPath, path), writes.map { it.requestUrl?.encodedPath })
            val attempted = writes.first().jsonBody()
            assertEquals(syncSnapshot(4), attempted["sync"])
            assertEquals(JsonPrimitive("replaceIfUnchanged"), attempted["sent"])
            assertEquals("C", attempted.plainText())
        } else assertEquals(path, writes.single().requestUrl?.encodedPath)
        val save = writes.last().jsonBody()
        assertEquals(replacement, save["sync"])
        assertEquals(JsonPrimitive(false), save["sent"])
        assertEquals("B\n\nC", save.plainText())
    }

    @Test
    fun editingAfterRejectionPreservesAnUnseenDraftBeforeAndAfterRetry() = check { f ->
        f.editAfterRejection(remoteWinsDuringSave = false)
    }

    @Test
    fun anotherDeviceCanSaveBetweenThePostRejectionReadAndWrite() = check { f ->
        f.editAfterRejection(remoteWinsDuringSave = true)
    }

    @Test
    fun aConcurrentQuoteKeepsThePendingSuggestionContextThroughReopen() = check { f ->
        val (model, _) = rejectOriginal(f)
        val context = parseJsonObject("""{"type":"additional_info","text":"Action context"}""")
        val suggestion =
            plainDraftDocument("Review", structuredParts = listOf(context, textDraftPart("Review")))
        val quote =
            parseJsonObject(
                """{"type":"feedback","quote":"Point","note":[{"type":"text","text":"Check"}]}""",
            )
        val remote = plainDraftDocument("B", structuredParts = listOf(quote, textDraftPart("B")))
        val winner = syncSnapshot(5)
        val saved = syncSnapshot(6)
        f.persistNextSave(saved)
        f.api.chats.interceptCommandPath(conditionalPath, "PUT") {
            f.api.drafts[path] = JsonObject(remote + ("sync" to winner))
            """{"sync":$winner,"refresh":true}""".toJsonResponse()
        }
        val reading = RequestBarrier()
        f.api.beforeDraftRead = { reading.hold() }
        val handoff = async { model.prependSuggestion("card", "preset", CHAT_PERSONAL, suggestion) }
        reading.run {
            reading.await()
            model.edit(target, "C")
        }
        handoff.await()
        model.uiState.first { it.draft(target)?.sync == saved }
        val expected =
            listOf(
                quote,
                textDraftPart("B"),
                textDraftPart("\n\n"),
                context,
                textDraftPart("Review"),
                textDraftPart("\n\n"),
                textDraftPart("C"),
            )
        assertEquals(
            JsonArray(expected),
            f.api.drafts.getValue(path).getValue("draftUserMessage").jsonObject["parts"],
        )
        f.reopen()
        val restored = checkNotNull(f.open().awaitSync(durable = true).draft(target))
        assertEquals(expected, restored.sendMessageParts())
    }

    @Test
    fun aFailedConflictReadKeepsNewerTypingForReopen() = check { f ->
        val (model, _) = rejectOriginal(f, "ABC")
        val saving = RequestBarrier(timeoutSeconds = 15)
        f.persistNextSave(syncSnapshot(6))
        f.api.chats.interceptCommandPath(conditionalPath, "PUT") { request ->
            f.api.requests += request
            saving.hold()
            """{"sync":${syncSnapshot(5)},"refresh":true}""".toJsonResponse()
        }
        saving.run {
            model.edit(target, "C")
            saving.await()
            model.editDurable("CD")
            f.api.drafts[path] = JsonObject(plainDraftDocument("B") + ("sync" to syncSnapshot(5)))
            f.api.draftReadStatus = 503
        }
        assertEquals("CD", model.awaitSync(ComposerSync.Failed, durable = true).entry(target).text)
        f.reopen()
        f.api.draftReadStatus = 200
        val restored = f.open().awaitSync(durable = true)
        assertEquals("B\n\nCD", restored.entry(target).text)
        assertEquals("B\n\nCD", f.serverText())
        assertEquals(1, f.posts())
    }

    private suspend fun Fixture.loseReplacementReceipt(
        latest: String,
        delayCommit: Boolean = false,
        remoteWinner: String? = null,
        expected: String = latest,
    ) {
        val (model, _) = rejectOriginal(this, "ABC")
        val saved = syncSnapshot(5)
        val retry = delayCommit || remoteWinner != null
        val saving = RequestBarrier(timeoutSeconds = 15)
        persistNextSave(syncSnapshot(6))
        api.chats.interceptCommandPath(conditionalPath, "PUT") { request ->
            api.requests += request
            if (!retry) api.drafts[path] = request.jsonBody().savedReplacement(saved)
            saving.hold()
            MockResponse().setResponseCode(502)
        }
        saving.run {
            model.edit(target, "C")
            saving.await()
            if (latest != "C") model.editDurable(latest)
            if (retry) {
                // The recovery GET still sees ABC. A commit wins before the retry arrives.
                val winner =
                    if (remoteWinner == null)
                        api.requests
                            .single { it.method == "PUT" }
                            .jsonBody()
                            .savedReplacement(saved)
                    else JsonObject(plainDraftDocument(remoteWinner) + ("sync" to saved))
                api.chats.interceptCommandPath(conditionalPath, "PUT") { request ->
                    api.requests += request
                    api.drafts[path] = winner
                    """{"sync":$saved,"refresh":true}""".toJsonResponse()
                }
            }
        }
        val confirmed = model.uiState.first { it.draft(target)?.needsSave == false }
        assertEquals(expected, confirmed.entry(target).text)
        assertEquals(expected, serverText())
        val writes = api.requests.filter { it.method == "PUT" }
        val attempts = writes.filter { it.requestUrl?.encodedPath == conditionalPath }
        assertEquals(
            if (retry) listOf("C", latest) else listOf("C"),
            attempts.map { it.jsonBody().plainText() },
        )
        if (retry) {
            val first = attempts.first().jsonBody().getValue("replacement").jsonObject
            val last = attempts.last().jsonBody().getValue("replacement").jsonObject
            assertEquals(first.getValue("id"), last.getValue("id"))
            assertEquals(latest == "C", first.getValue("revision") == last.getValue("revision"))
        }
        val edits = writes.filter { it.requestUrl?.encodedPath == path }
        if (expected == "C") {
            assertTrue(edits.isEmpty())
            assertEquals(saved, confirmed.draft(target)?.sync)
        } else assertEquals(saved, edits.single().jsonBody()["sync"])
    }

    @Test
    fun lostReplacementReceiptDoesNotAppendTheSavedFollowUpTwice() = check { f ->
        f.loseReplacementReceipt(latest = "C")
    }

    @Test
    fun typingDuringALostReplacementReceiptContinuesTheConfirmedDraft() = check { f ->
        f.loseReplacementReceipt(latest = "CD")
    }

    @Test
    fun replacementCanCommitAfterTheRecoveryReadButBeforeRetry() = check { f ->
        f.loseReplacementReceipt(latest = "C", delayCommit = true)
    }

    @Test
    fun newerTypingContinuesTheReplacementThatBeatItsRetry() = check { f ->
        f.loseReplacementReceipt(latest = "CD", delayCommit = true)
    }

    @Test
    fun remoteEditThatBeatTheRetryStaysAheadOfNewerTyping() = check { f ->
        f.loseReplacementReceipt(latest = "CD", remoteWinner = "B", expected = "B\n\nCD")
    }

    @Test
    fun identicalRemoteTextCannotConfirmAnUncertainReplacement() = check { f ->
        f.loseReplacementReceipt(latest = "CD", remoteWinner = "C", expected = "C\n\nCD")
    }

    @Test
    fun lostReplacementResponseWhileSendingStillClearsOnlyTheSubmittedDraft() = check { f ->
        f.sendDuringReplacementSave(acceptBeforeRead = false)
    }

    @Test
    fun acceptedReplacementStaysSentAfterLosingTheSaveResponseAndRestarting() = check { f ->
        f.sendDuringReplacementSave(acceptBeforeRead = true)
    }

    @Test
    fun sendingTheReplacementDoesNotClearIdenticalTextSavedByAnotherDevice() = check { f ->
        f.sendDuringReplacementSave(acceptBeforeRead = true, otherDevice = true)
    }

    private suspend fun Fixture.sendDuringReplacementSave(
        acceptBeforeRead: Boolean,
        otherDevice: Boolean = false,
    ) {
        val (model, _) = rejectOriginal(this, "ABC")
        api.rejectSend = false
        val saving = RequestBarrier(timeoutSeconds = 15)
        val saved = syncSnapshot(5)
        val cleared = syncSnapshot(6, epoch = 2)
        acceptSyncedDrafts(path) { body ->
            val version =
                when {
                    body["sent"] == JsonPrimitive("ifUnchanged") -> cleared
                    otherDevice -> syncSnapshot(6)
                    else -> syncSnapshot(7, epoch = 2)
                }
            api.drafts[path] = JsonObject(body - "sent" + ("sync" to version))
            version
        }
        api.chats.interceptCommandPath(conditionalPath, "PUT") { request ->
            val body = request.jsonBody()
            if (body["sent"] != JsonPrimitive("replaceIfUnchanged"))
                return@interceptCommandPath null
            api.requests += request
            api.drafts[path] =
                if (otherDevice) JsonObject(plainDraftDocument("C") + ("sync" to saved))
                else body.savedReplacement(saved)
            saving.hold()
            if (acceptBeforeRead) """{"sync":$saved,"refresh":""".toJsonResponse()
            else MockResponse().setResponseCode(502)
        }
        saving.run {
            model.edit(target, "C")
            saving.await()
            if (acceptBeforeRead) {
                model.send(target)
                model.uiState.first {
                    it.entry(target).receipt?.disposition == TextDisposition.Accepted
                }
            } else holdSend(model)
            model.editDurable("D")
        }
        val settled =
            if (acceptBeforeRead) {
                model.awaitSync(ComposerSync.Failed, durable = true)
                reopen()
                open().awaitSync(durable = true)
            } else {
                assertEquals("D", model.awaitSync(durable = true).entry(target).text)
                releaseSend.countDown()
                model.uiState.first {
                    it.entry(target).receipt?.disposition == TextDisposition.Accepted &&
                        it.draft(target)?.needsSave == false
                }
            }
        val expected = if (otherDevice) "C\n\nD" else "D"
        assertEquals(expected, settled.entry(target).text)
        assertEquals(expected, serverText())
        val writes = api.requests.filter { it.method == "PUT" }.map { it.jsonBody() }
        val resets = writes.filter { it["sent"] == JsonPrimitive("ifUnchanged") }
        if (otherDevice) assertTrue(resets.isEmpty())
        else assertEquals(saved, resets.single()["sync"])
        assertEquals(if (otherDevice) saved else cleared, writes.last()["sync"])
        assertEquals(2, posts())
    }

    @Test
    fun retryDuringTheFirstFollowUpReadDoesNotBringBackTheDeliveredText() = check { f ->
        val (model, eventId) = rejectOriginal(f, "ABC")
        val cleared = syncSnapshot(5, epoch = 2)
        f.acceptSyncedDrafts(path) { body ->
            if (body["sent"] == JsonPrimitive("ifUnchanged")) cleared
            else syncSnapshot(6, epoch = 2)
        }
        val reading = RequestBarrier(timeoutSeconds = 15)
        f.api.beforeDraftRead = { reading.hold() }
        reading.run {
            model.editDurable("C")
            reading.await()
            f.api.rejectSend = false
            model.retryRejectedSend(CHAT_PERSONAL, eventId)
            model.uiState.first {
                it.entry(target).receipt?.disposition == TextDisposition.Accepted
            }
        }
        assertEquals("C", model.awaitSync(durable = true).entry(target).text)
        val writes = f.api.requests.filter { it.method == "PUT" }
        assertEquals(listOf(conditionalPath, path), writes.map { it.requestUrl?.encodedPath })
        assertEquals(syncSnapshot(4), writes.first().jsonBody()["sync"])
        val next = writes.last().jsonBody()
        assertEquals(cleared, next["sync"])
        assertEquals("C", next.plainText())
    }

    @Test
    fun erasedFollowUpDoesNotDeleteAnUnseenReplacement() = check { f ->
        val (model, eventId) = rejectOriginal(f)
        f.replaceBeforeRetry("Original")
        val refreshing = RequestBarrier(timeoutSeconds = 15)
        f.api.beforeDraftRead = { refreshing.hold() }
        refreshing.run {
            f.acceptRetry(model, eventId)
            refreshing.await()
            model.edit(target, "Changed my mind")
            model.editDurable("")
        }
        assertEquals("Original", model.awaitSync(durable = true).entry(target).text)
        assertSignedDraftReset(f)
    }

    @Test
    fun failedReplacementReadRecoversBothDraftsOnceAcrossRestartAndMergedSave() = check { f ->
        val (model, eventId) = rejectOriginal(f, "ABC")
        f.replaceBeforeRetry("B")
        f.api.draftReadStatus = 503
        val sending = RequestBarrier(timeoutSeconds = 15)
        f.api.beforeSendReturn = { sending.hold() }
        f.api.rejectSend = false
        sending.run {
            model.retryRejectedSend(CHAT_PERSONAL, eventId)
            sending.await()
            model.editDurable("C")
        }
        assertEquals("C", model.awaitSync(ComposerSync.Failed, durable = true).entry(target).text)
        f.reopen()
        f.api.draftReadStatus = 200
        f.api.chats.interceptCommandPath(path, "PUT") { request ->
            f.api.requests += request
            // The receipt requests a new read for a concurrent edit merged on the server.
            val merged = plainDraftDocument(checkNotNull(request.jsonBody().plainText()) + "!")
            f.api.drafts[path] = JsonObject(merged + ("sync" to syncSnapshot(7)))
            """{"sync":${syncSnapshot(6)},"refresh":true}""".toJsonResponse()
        }
        val reopened = f.open().awaitSync(durable = true)
        assertEquals("B\n\nC!", reopened.entry(target).text)
        assertEquals(syncSnapshot(7), reopened.draft(target)?.sync)
        val writes = f.api.requests.filter { it.method == "PUT" }
        assertEquals(listOf(conditionalPath, path), writes.map { it.requestUrl?.encodedPath })
        assertEquals(syncSnapshot(5), writes.last().jsonBody()["sync"])
        assertEquals("B\n\nC", writes.last().jsonBody().plainText())
    }

    @Test
    fun quickSendWhileRereadingAReplacementLeavesItsListMarkerAndDraftAlone() = check { f ->
        val (model, eventId) = rejectOriginal(f)
        f.replaceBeforeRetry("From Web")
        val refreshing = RequestBarrier(timeoutSeconds = 15)
        f.api.beforeDraftRead = { refreshing.hold() }
        refreshing.run {
            f.acceptRetry(model, eventId)
            refreshing.await()
            val listOrder = ChatDraftOrder.current()
            model.edit(target, "Quick reply")
            model.uiState.first { it.canSend(target) }
            model.send(target)
            val accepted =
                model.uiState.first {
                    val receipt = it.entry(target).receipt
                    receipt != null && receipt.eventId != eventId
                }
            assertEquals(TextDisposition.Accepted, accepted.entry(target).receipt?.disposition)
            val marked = setOf(CHAT_PERSONAL)
            assertEquals(
                marked,
                draftThreadIdsFromFlags(marked, accepted.listDraftFlags(), listOrder),
            )
        }
        assertEquals("From Web", model.awaitSync(durable = true).entry(target).text)
        assertSignedDraftReset(f)
    }
}

internal class ComposerReplacementRecoveryTest : ComposerDraftRetryFixture() {
    @Test
    fun reopeningUsesTheOtherEditorsChangesWithoutAppendingTheSavedInput() = check { f ->
        f.recoverAfterEdit(remote = "CX")
    }

    @Test
    fun reopeningDoesNotRestoreACopyDeletedByTheOtherEditor() = check { f ->
        f.recoverAfterEdit(remote = "")
    }

    @Test
    fun reopeningDoesNotRestoreInputAlreadySentByAnotherDevice() = check { f ->
        f.recoverAfterEdit(remote = "", delivered = true)
    }

    @Test
    fun reopeningKeepsTheNextDraftAfterAnotherDeviceSentTheInput() = check { f ->
        f.recoverAfterEdit(remote = "B", delivered = true)
    }

    @Test
    fun localTypingAfterDeliveryUsesTheNewDraftAsItsBase() = check { f ->
        f.recoverAfterEdit(remote = "B", local = "D", expected = "B\n\nD", delivered = true)
    }

    @Test
    fun aDelayedSaveResponseKeepsTypingAfterAnotherDeviceSentTheDraft() = check { f ->
        f.recoverAfterEdit(
            remote = "B",
            local = "D",
            expected = "B\n\nD",
            delivered = true,
            lostResponse = false,
        )
    }

    @Test
    fun aDelayedSaveResponseStillMergesTypingWithinTheSameEpoch() = check { f ->
        f.recoverAfterEdit(remote = "CX", local = "CD", expected = "CXD", lostResponse = false)
    }

    @Test
    fun laterTypingMergesAgainstTheAcknowledgedVersion() = check { f ->
        f.recoverAfterEdit(remote = "CX", local = "CD", expected = "CXD")
    }

    @Test
    fun localErasureOnlyRemovesTheInputSeenByThisEditor() = check { f ->
        f.recoverAfterEdit(remote = "CX", local = "", expected = "X")
    }

    @Test
    fun anAcceptedSendDoesNotClearALaterEditOfItsSavedInput() = check { f ->
        f.recoverAfterEdit(remote = "CX", send = true)
    }

    private suspend fun Fixture.recoverAfterEdit(
        remote: String,
        local: String = "C",
        expected: String = remote,
        send: Boolean = false,
        delivered: Boolean = false,
        lostResponse: Boolean = true,
    ) {
        val (model, _) = rejectOriginal(this, "ABC")
        val saved = syncSnapshot(5)
        val epoch = if (delivered) 2 else 1
        val revision = if (delivered && remote.isNotEmpty()) 7 else 6
        val newer = syncSnapshot(revision, epoch)
        val saving = RequestBarrier(timeoutSeconds = 15)
        api.chats.interceptCommandPath(conditionalPath, "PUT") { request ->
            api.requests += request
            val body = request.jsonBody()
            val receipt =
                if (delivered) body.getValue("replacement")
                else body.savedReplacement(saved).getValue("replacement")
            api.drafts[path] =
                JsonObject(
                    plainDraftDocument(remote) + ("sync" to newer) + ("replacement" to receipt),
                )
            saving.hold()
            if (lostResponse) """{"sync":$saved,"refresh":""".toJsonResponse()
            else """{"sync":$saved,"refresh":false}""".toJsonResponse()
        }
        val merged = syncSnapshot(revision + 1, epoch)
        api.chats.interceptCommandPath(path, "PUT") { request ->
            api.requests += request
            api.drafts[path] = JsonObject(plainDraftDocument(expected) + ("sync" to merged))
            """{"sync":$merged,"refresh":true}""".toJsonResponse()
        }
        saving.run {
            model.edit(target, "C")
            saving.await()
            if (send) {
                api.rejectSend = false
                model.send(target)
                model.uiState.first {
                    it.entry(target).receipt?.disposition == TextDisposition.Accepted
                }
            } else if (local != "C") model.editDurable(local)
        }
        if (lostResponse) {
            model.awaitSync(ComposerSync.Failed, durable = true)
            assertEquals(1, api.requests.count { it.method == "PUT" })
        } else assertEquals(expected, model.awaitSync(durable = true).entry(target).text)
        val attempt =
            api.requests
                .single {
                    it.method == "PUT" && it.requestUrl?.encodedPath == conditionalPath
                }
                .jsonBody()
        val id = attempt.getValue("replacement").jsonObject.getValue("id").jsonPrimitive.content
        reopen()
        val restored = open().awaitSync(durable = true)
        val reads = api.requests.filter { it.method == "GET" && it.requestUrl?.encodedPath == path }
        assertEquals(
            listOf(id),
            reads.mapNotNull { it.requestUrl?.queryParameter("replacementId") },
        )
        val edits = api.requests.filter { it.method == "PUT" }.drop(1)
        if (local == "C") {
            assertTrue(edits.isEmpty())
            assertEquals(newer, restored.draft(target)?.sync)
        } else {
            val edit = edits.single().jsonBody()
            assertEquals(if (delivered) newer else saved, edit["sync"])
            assertEquals(JsonPrimitive(false), edit["sent"])
            assertEquals(if (delivered) expected else local, edit.plainText())
            assertEquals(merged, restored.draft(target)?.sync)
        }
        assertEquals(expected, restored.entry(target).text)
        assertEquals(expected, serverText())
        assertEquals(
            expected.isNotEmpty(),
            CHAT_PERSONAL in draftThreadIdsFromFlags(emptySet(), restored.listDraftFlags()),
        )
        assertEquals(if (send) 2 else 1, posts())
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
            """{"sync":$newer,"refresh":true}""".toJsonResponse()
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
        val expectedSet = setOf(CHAT_PERSONAL)
        assertEquals(expectedSet, draftThreadIdsFromFlags(emptySet(), settled.listDraftFlags()))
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
        f.acceptSyncedDrafts(path) { body ->
            saving.hold()
            f.api.drafts[path] = JsonObject(body - "sent" + ("sync" to saved))
            saved
        }
        f.api.rejectSend = true
        val model = f.openSynced()
        model.edit(target, "Original")
        saving.run {
            saving.await()
            model.send(target)
            model.uiState.first {
                it.entry(target).receipt?.disposition == TextDisposition.Rejected &&
                    target.key !in it.busy
            }
        }

        val draft = checkNotNull(model.awaitSync(durable = true).draft(target))
        assertEquals(saved, draft.sync)
        assertFalse(draft.needsSave)
        // Other writes committed before the late response. A retry cannot own this draft.
        assertEquals("Original", draft.text)
        f.api.rejectSend = false
        model.retryRejectedSend(CHAT_PERSONAL, checkNotNull(model.entry().receipt).eventId)
        model.uiState.first { it.entry(target).receipt?.disposition == TextDisposition.Accepted }
        assertEquals("Original", model.awaitSync(durable = true).entry(target).text)
        val actual = f.api.requests.single { it.method == "PUT" }.jsonBody().plainText()
        assertEquals("Original", actual)
    }

    @Test
    fun lateAutosaveDuringSendDoesNotAttachItsVersionToTheDurableFollowUp() = check { f ->
        f.api.drafts[path] = JsonObject(plainDraftDocument("") + ("sync" to syncSnapshot(4)))
        val saving = RequestBarrier(timeoutSeconds = 15)
        f.acceptSyncedDrafts(path) { body ->
            saving.hold()
            val saved = syncSnapshot(if (body.plainText() == "ABC") 5 else 6)
            f.api.drafts[path] = JsonObject(body - "sent" + ("sync" to saved))
            saved
        }
        val model = f.openSynced()
        model.edit(target, "ABC")
        saving.run {
            saving.await()
            f.holdSend(model)
            model.editDurable("C")
        }
        assertEquals("C", model.awaitSync(durable = true).entry(target).text)
        f.reopen()
        f.releaseSend.countDown()
        assertEquals("ABC\n\nC", f.open().awaitSync(durable = true).entry(target).text)
        val writes = f.api.requests.filter { it.method == "PUT" }
        assertEquals(listOf(path, path), writes.map { it.requestUrl?.encodedPath })
        assertEquals(syncSnapshot(5), writes.last().jsonBody()["sync"])
        assertEquals("ABC\n\nC", writes.last().jsonBody().plainText())
        assertEquals(1, f.posts())
    }

    private suspend fun Fixture.retryDuringSave(savedRevision: Int): ComposerState {
        api.drafts[path] = JsonObject(plainDraftDocument("") + ("sync" to syncSnapshot(4)))
        val saving = RequestBarrier(timeoutSeconds = 15)
        acceptSyncedDrafts(path) { body ->
            val saved =
                if (body["sent"] == JsonPrimitive(false)) {
                    saving.hold()
                    syncSnapshot(savedRevision)
                } else syncSnapshot(savedRevision + 1, epoch = 2)
            api.drafts[path] = JsonObject(body - "sent" + ("sync" to saved))
            saved
        }
        api.rejectSend = true
        val model = openSynced()
        model.edit(target, "Original")
        saving.run {
            saving.await()
            model.send(target)
            val rejected =
                model.uiState.first {
                    it.entry(target).receipt?.disposition == TextDisposition.Rejected &&
                        target.key !in it.busy
                }
            val eventId = checkNotNull(rejected.entry(target).receipt).eventId
            api.rejectSend = false
            model.retryRejectedSend(CHAT_PERSONAL, eventId)
            model.uiState.first {
                it.entry(target).receipt?.disposition == TextDisposition.Accepted
            }
            assertEquals(
                "Original",
                api.requests.single { it.method == "PUT" }.jsonBody().plainText(),
            )
        }
        return model.awaitSync(durable = true)
    }

    @Test
    fun acceptedRetryWaitsForTheSubmittedAutosaveAndClearsItsVersionOnce() = check { f ->
        val state = f.retryDuringSave(savedRevision = 5)
        val writes = f.api.requests.filter { it.method == "PUT" }
        assertEquals(listOf(path, conditionalPath), writes.map { it.requestUrl?.encodedPath })
        val reset = writes.last().jsonBody()
        assertEquals(syncSnapshot(5), reset["sync"])
        assertEquals(JsonPrimitive("ifUnchanged"), reset["sent"])
        assertEquals(JsonNull, reset["draftUserMessage"])
        assertEquals(syncSnapshot(6, epoch = 2), state.draft(target)?.sync)
        assertTrue(draftThreadIdsFromFlags(setOf(CHAT_PERSONAL), state.listDraftFlags()).isEmpty())
    }

    @Test
    fun retryPreservesAnIdenticalEditMergedIntoTheSubmittedAutosave() = check { f ->
        // Both devices saved Original from revision 4. Web committed 5 before retry.
        // The merged Android save returns 6 with refresh=false and the same text.
        val state = f.retryDuringSave(savedRevision = 6)
        assertEquals("Original", state.entry(target).text)
        assertEquals(syncSnapshot(6), state.draft(target)?.sync)
        assertEquals(
            setOf(CHAT_PERSONAL),
            draftThreadIdsFromFlags(emptySet(), state.listDraftFlags()),
        )
        f.reopen()
        assertEquals("Original", f.open().awaitSync(durable = true).entry(target).text)
        val save = f.api.requests.single { it.method == "PUT" }.jsonBody()
        assertEquals(syncSnapshot(4), save["sync"])
        assertEquals(JsonPrimitive(false), save["sent"])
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
        waitReady: suspend (ComposerModel) -> Unit = { it.awaitPersistence() },
    ): ComposerModel {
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

    private suspend fun Fixture.sendWithFailedClear(model: ComposerModel) {
        val saved = api.drafts.getValue(path)
        val previous = api.chats.commandResponse
        val signed = "sync" in saved
        val method = if (signed) "PUT" else "PATCH"
        api.chats.interceptCommandPath(
            if (signed) conditionalPath else path.removeSuffix("/draft"),
            method,
        ) { request ->
            api.requests += request
            MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
        }
        try {
            model.send(target)
            val state = model.awaitSync(ComposerSync.Failed, durable = true)
            assertEquals(TextDisposition.Accepted, state.entry(target).receipt?.disposition)
            val actual = api.requests.last { it.method == method }.jsonBody()["draftUserMessage"]
            assertEquals(JsonNull, actual)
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
        val context = parseJsonObject("""{"type":"additional_info","text":"First action"}""")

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
            parseJsonObject(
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
        val jsonObject =
            JsonObject(expected + mapOf("sync" to sync, "sent" to JsonPrimitive(false)))
        val expectedValue = Json.decodeFromJsonElement<SaveThreadDraft>(jsonObject)
        assertEquals(expectedValue, Json.decodeFromJsonElement<SaveThreadDraft>(put))
        f.reopen()
        assertEquals(expected, f.journal().drafts.getValue(target.key).draftDocument())
        assertEquals(0, f.posts())
    }

    @Test
    fun forwardedRunDraftStaysCompleteWhileNativeCandidateIsDurable() = check { f ->
        val jsonText =
            """{"draftUserMessage":{"version":1,"parts":[{"type":"text","text":"Web draft "},{"type":"chat_thread","threadId":"$CHAT_PERSONAL","runId":"$CHAT_EVENT","titleSnapshot":"Saved conversation"}]},"draftAttachments":null}"""
        val rich = parseJsonObject(jsonText)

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
        val wire = parseJsonObject(f.file().readText())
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
            val failedJournal = checkNotNull(failed.journal)
            assertTrue(label, failedJournal.entries.isEmpty())
            assertTrue(label, failedJournal.drafts.isEmpty())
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
        suspend fun ComposerModel.awaitReadySaved() = uiState.first {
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
        assertEquals("3", parseJsonObject(empty).str("format"))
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
                    recentRequested.signalAndAwait { recentResponse.await() }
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
        val saved = Json.decodeFromString<WorkflowSnapshot>(file.readText())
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
            parseJsonObject(
                """{"type":"feedback","quote":"/release-check","note":[$skill,
                        {"type":"text","text":" /review-changes"}]}""",
            )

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
                refreshStarted.signalAndAwait { refreshResponse.await() }
            }
        withWorkflowCatalog(service, file) { catalog ->
            try {
                refreshStarted.await()
                val expected = WorkflowSnapshot(listOf(reviewWorkflow), listOf(reviewWorkflow.id))
                assertEquals(expected, catalog.state.value.snapshot)
                runStep { catalog.accepted(wireMessage(listOf(textDraftPart("/release-check")))) }
            } finally {
                refreshResponse.complete(listOf(reviewWorkflow, releaseWorkflow))
            }
        }
        assertEquals(listOf(listOf(releaseWorkflow.id)), writes)
        assertEquals(0, recentReads)
        val saved = Json.decodeFromString<WorkflowSnapshot>(file.readText())
        assertEquals(listOf(releaseWorkflow.id, reviewWorkflow.id), saved.recent)
    }

    @Test
    fun failedRecentWritePromotesLocallyAndReopensWithTheConfirmedOrder() = runTest {
        val workflows = listOf(reviewWorkflow, releaseWorkflow)
        val confirmed = listOf(reviewWorkflow.id)
        val file = temporary.newFile()
        val failingWrite =
            WorkflowService(recent = { confirmed }, record = { throw httpError(503) }) { workflows }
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
                assertEquals(WorkflowSnapshot(workflows, confirmed), reopened.state.value.snapshot)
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
                    assertEquals(WorkflowSnapshot(listOf(item), listOf(item.id)), restored.snapshot)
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
            catalog.state.first { it.snapshot?.recent == listOf(releaseWorkflow.id) }
            assertEquals(listOf(listOf(releaseWorkflow.id)), writes)

            expectAfter(6_000L) { assertEquals(listOf(0L), recentAttempts) }
            assertEquals(listOf(releaseWorkflow.id), catalog.state.value.snapshot?.recent)
        }
    }

    @Test
    fun hostAdapterReadsCurrentSnapshotLazilyAndTracksRefreshDenialAndRecency() = runTest {
        val file = temporary.newFile()
        val workflowSnapshot = WorkflowSnapshot(listOf(reviewWorkflow), listOf(reviewWorkflow.id))
        file.writeText(
            Json.encodeToString(workflowSnapshot),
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
                        firstReadStarted.signalAndAwait { firstReadGate.await() }
                    }
                    denyNext -> throw httpError(403)
                    else -> listOf(reviewWorkflow, releaseWorkflow)
                }
            }
        coroutineScope {
            val repository = workflowCatalog(service, file)
            val adapter = repository.composerWorkflowCatalog()
            assertEquals(0, reads)
            assertNull(adapter.current().snapshot)

            val visit = launch { adapter.showSuggestions(CHAT_PERSONAL) }
            try {
                firstReadStarted.await()
                val expected = listOf(ComposerWorkflowChoice("review", "review-changes"))
                assertEquals(expected, adapter.current().snapshot?.workflows)
                assertEquals(listOf(reviewWorkflow.id), adapter.current().snapshot?.recent)

                val seen = mutableListOf<ComposerWorkflowState>()
                val collector = launch { adapter.updates.collect(seen::add) }
                try {
                    runStep {}
                    assertEquals(adapter.current(), seen.last())

                    firstReadGate.complete(listOf(reviewWorkflow, releaseWorkflow))
                    val loaded = adapter.updates.first { it.snapshot?.workflows?.size == 2 }
                    assertEquals(1, reads)
                    val expectedList = listOf("review", "release")
                    assertEquals(expectedList, loaded.snapshot?.workflows?.map { it.id })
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
