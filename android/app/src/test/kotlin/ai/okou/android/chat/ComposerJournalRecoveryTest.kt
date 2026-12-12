package ai.okou.android.chat

import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.ComposerApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.workspaceStorageKey
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class ComposerJournalRecoveryTest {
    @get:Rule val temporary = TemporaryFolder()
    private val target = ComposerTarget(threadId = CHAT_PERSONAL)

    private class Fixture(val root: File, private val dispatcher: TestDispatcher) {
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
            val model =
                ViewModelProvider(
                    owner,
                    viewModelFactory {
                        initializer {
                            ChatComposerModel(service, store, identity, { true }, {}, {})
                        }
                    },
                )[ChatComposerModel::class.java]
            owners[owner] = model.viewModelScope.coroutineContext.job
            return model
        }

        private suspend fun clearModels() {
            owners.keys.forEach { it.clear() }
            // Clearing the store cancels the scope. Its HTTP work can still resume from IO.
            owners.values.joinAll()
            owners.clear()
            // The detached journal editors finish cancellation on the fixture scheduler.
            dispatcher.scheduler.runCurrent()
        }

        suspend fun reopen() {
            clearModels()
            store.close()
            store = ComposerJournalStore(context, root, dispatcher)
        }

        suspend fun close() {
            releaseSend.countDown()
            try {
                clearModels()
                store.close()
            } finally {
                api.close()
            }
        }

        fun file() = checkNotNull(root.listFiles()).single { it.extension == "json" }

        fun posts() = api.requests.count { it.method == "POST" }
    }

    private fun check(action: suspend TestScope.(Fixture) -> Unit) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val fixture = Fixture(temporary.newFolder(), dispatcher)
            try {
                action(fixture)
            } finally {
                withContext(NonCancellable) { fixture.close() }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun offlineEditsCoalesceAndLifecycleFlushCommitsTheLatestDraft() = check { fixture ->
        val model = fixture.model(service = null)
        model.uiState.first { it.journal != null }
        val file = fixture.root.resolve("${fixture.api.identity.workspaceStorageKey()}.json")
        fun savedText() =
            Json.decodeFromString<ComposerJournal>(file.readText()).drafts[target.key]?.text

        model.edit(target, "a")
        advanceTimeBy(200)
        model.edit(target, "ab")
        advanceTimeBy(200)
        assertFalse(file.exists())
        assertEquals("ab", model.uiState.value.entry(target).text)
        advanceTimeBy(50)
        runCurrent()
        assertEquals("ab", savedText())

        // A write-only staging file can be replaced but cannot be decoded on the commit path.
        val staging = File(file.path + ".new")
        assertTrue(staging.createNewFile())
        assertTrue(staging.setReadable(false, false))
        model.edit(target, "abc")
        runCurrent()
        assertEquals("ab", savedText())
        fixture.store.flush()
        runCurrent()
        assertEquals(ComposerPersistence.Durable, model.uiState.value.persistence)
        assertTrue(file.setReadable(true))
        assertEquals("abc", savedText())
    }

    @Test
    fun loadStructuralChangesAndCloseDoNotWaitForTyping() = check { fixture ->
        val id = fixture.api.identity
        val store = fixture.store
        fun draft(text: String) =
            ComposerJournal(
                format = 3,
                drafts = mapOf(target.key to EditableComposerDraft(text = text)),
            )
        val start = testScheduler.currentTime
        val first = store.persist(id, draft("load"), debounce = true)
        assertEquals(draft("load"), store.load(id).journal)
        assertEquals(ComposerCommit.Committed, first.await())
        val pending = store.persist(id, draft("pending"), debounce = true)
        runCurrent()
        val immediate = store.persist(id, draft("send"))
        assertEquals(ComposerCommit.Superseded, pending.await())
        assertEquals(ComposerCommit.Committed, immediate.await())
        val last = store.persist(id, draft("close"), debounce = true)
        runCurrent()
        fixture.reopen()
        assertEquals(start, testScheduler.currentTime)
        assertEquals(ComposerCommit.Committed, last.await())
        assertEquals(draft("close"), fixture.store.load(id).journal)
    }

    @Test
    fun failedReplacementPreservesLegacyBackupAndACommittedDraftWinsOnReopen() = check { fixture ->
        val id = fixture.api.identity
        val file = fixture.root.resolve("${id.workspaceStorageKey()}.json")
        val backup = File(file.path + ".bak")
        val original = ComposerJournal(format = 3)
        val updated =
            original.copy(drafts = mapOf(target.key to EditableComposerDraft(text = "new")))
        backup.writeText(Json.encodeToString(original))
        assertEquals(original, fixture.store.load(id).journal)
        assertTrue(file.mkdir())
        assertTrue(
            runCatching { fixture.store.persist(id, updated).await() }.exceptionOrNull()
                is java.io.IOException,
        )
        assertTrue(backup.exists())
        assertFalse(fixture.store.load(id).durable)
        assertTrue(file.delete())
        assertEquals(ComposerCommit.Committed, fixture.store.persist(id, updated).await())
        assertFalse(backup.exists())
        // Simulate a process interruption between successful rename and backup cleanup.
        backup.writeText(Json.encodeToString(original))
        fixture.reopen()
        assertEquals(updated, fixture.store.load(id).journal)
    }

    @Test
    fun editsMadeBeforeLocalReadFinishesSurviveReopening() = check { fixture ->
        val workspace = ComposerTarget()
        val other = ComposerTarget(CHAT_IN_PROJECT)
        val initial = fixture.model()
        initial.uiState.first { it.journal != null }
        initial.edit(target, "Earlier content")
        initial.edit(other, "Other draft")
        initial.uiState.first { it.persistence == ComposerPersistence.Durable }
        fixture.reopen()

        val opening = fixture.model()
        opening.edit(target, "Typed immediately")
        opening.edit(workspace, "New chat input")
        assertNull(opening.uiState.value.journal)
        assertEquals("Typed immediately", opening.uiState.value.entry(target).text)
        assertEquals(
            "New chat input",
            opening.uiState.value.entry(ComposerTarget(projectId = CHAT_PROJECT)).text,
        )
        fixture.reopen()

        val restored = fixture.model().uiState.first { it.journal != null }
        assertEquals("Typed immediately", restored.entry(target).text)
        assertEquals("New chat input", restored.entry(workspace).text)
        assertEquals("Other draft", restored.entry(other).text)
    }

    @Test
    fun startingANewChatDuringLoadKeepsItsInputSeparateFromTheAcceptedChat() = check { fixture ->
        val project = ComposerTarget(projectId = CHAT_PROJECT)
        val sender = fixture.model()
        sender.open(project)
        sender.uiState.first { it.context == ComposerContext.Ready }
        sender.edit(project, "Start the previous conversation")
        sender.send(project)
        val accepted = sender.uiState.first { it.entry(project).createdThreadId != null }
        val previous = checkNotNull(accepted.entry(project).createdThreadId)
        fixture.reopen()

        val returning = fixture.model()
        returning.edit(project, "Input on passive return")
        val resumed = returning.uiState.first { it.journal != null }
        assertEquals(previous, resumed.entry(project).createdThreadId)
        assertEquals("Input on passive return", resumed.entry(ComposerTarget(previous)).text)
        fixture.reopen()

        val opening = fixture.model()
        opening.open(project)
        opening.edit(project, "Follow-up to the accepted chat")
        opening.beginNew(CHAT_PROJECT)
        opening.open(project)
        opening.edit(project, "First input for a different chat")
        assertNull(opening.uiState.value.journal)
        val restored = opening.uiState.first { it.journal != null }
        assertNull(restored.entry(project).createdThreadId)
        assertEquals(
            "Follow-up to the accepted chat",
            restored.entry(ComposerTarget(previous)).text,
        )
        assertEquals("First input for a different chat", restored.entry(ComposerTarget()).text)
        assertTrue(restored.canSend(project))

        opening.uiState.first {
            it.sync(project) == ComposerSync.Saved &&
                it.sync(ComposerTarget(previous)) == ComposerSync.Saved
        }
        assertEquals(
            "First input for a different chat",
            fixture.api.service.composerDraft(ServerDraftTarget()).plainText(),
        )
        assertEquals(
            "Follow-up to the accepted chat",
            fixture.api.service.composerDraft(ServerDraftTarget(previous)).plainText(),
        )
    }

    @Test
    fun threadEditsMadeWhileCheckingAccessSyncAfterOpeningAnotherChat() = check { fixture ->
        val other = ComposerTarget(CHAT_IN_PROJECT)
        val opening = fixture.model(service = null)
        opening.open(target)
        opening.edit(target, "Typed before the journal loaded")
        opening.uiState.first { it.journal != null }
        opening.open(other)
        opening.edit(other, "Typed while checking access")
        assertTrue(fixture.api.requests.isEmpty())

        val authorized = fixture.model()
        authorized.open(ComposerTarget())
        authorized.uiState.first {
            it.sync(target) == ComposerSync.Saved && it.sync(other) == ComposerSync.Saved
        }
        assertEquals(
            "Typed before the journal loaded",
            fixture.api.service.composerDraft(ServerDraftTarget(CHAT_PERSONAL)).plainText(),
        )
        assertEquals(
            "Typed while checking access",
            fixture.api.service.composerDraft(ServerDraftTarget(CHAT_IN_PROJECT)).plainText(),
        )
    }

    @Test
    fun localDraftWriteRetriesAndDoesNotBlockSendAfterExhaustion() = check { fixture ->
        val model = fixture.model()
        model.open(target)
        model.uiState.first { it.sync(target) == ComposerSync.Saved }
        val backup = File(fixture.root.parentFile, "journal-backup")
        assertTrue(fixture.root.renameTo(backup))
        fixture.root.writeText("Test fixture blocks writes")
        try {
            model.edit(target, "Recoverable local write")
            runCurrent()
            assertEquals(ComposerPersistence.Pending, model.uiState.value.persistence)
            advanceTimeBy(3_000)
            runCurrent()
            assertEquals(ComposerPersistence.Pending, model.uiState.value.persistence)
            assertTrue(fixture.root.delete())
            assertTrue(backup.renameTo(fixture.root))
            advanceTimeBy(3_000)
            model.uiState.first { it.persistence == ComposerPersistence.Durable }
            assertEquals(
                "Recoverable local write",
                fixture.store.load(fixture.api.identity).journal.drafts[target.key]?.text,
            )

            assertTrue(fixture.root.renameTo(backup))
            fixture.root.writeText("Test fixture blocks writes")
            model.edit(target, "Send after local write failure")
            model.uiState.first { it.persistence == ComposerPersistence.Failed }
            assertTrue(model.uiState.value.canSend(target))
            assertEquals("Send after local write failure", model.uiState.value.entry(target).text)
            model.send(target)
            model.uiState.first { it.entry(target).receipt != null }
            assertEquals(1, fixture.posts())
        } finally {
            if (backup.isDirectory) {
                assertTrue(fixture.root.delete())
                assertTrue(backup.renameTo(fixture.root))
            }
        }
    }

    private suspend fun pending(fixture: Fixture): ChatComposerModel {
        val model = fixture.model()
        model.open(target)
        model.uiState.first { it.persistence == ComposerPersistence.Durable }
        val sent = CompletableDeferred<Unit>()
        fixture.api.beforeSendReturn = {
            sent.complete(Unit)
            check(fixture.releaseSend.await(15, TimeUnit.SECONDS))
        }
        model.edit(target, "Original input 你好 👋")
        model.send(target)
        sent.await()
        model.edit(target, "Newer draft **kept**")
        model.uiState.first { it.persistence == ComposerPersistence.Durable }
        assertEquals(1, fixture.posts())
        assertNotNull(model.uiState.value.entry(target).pending)
        return model
    }

    @Test
    fun forwardedRunDraftStaysCompleteWhileNativeCandidateIsDurable() = check { fixture ->
        val path = "/api/chat-threads/$CHAT_PERSONAL/draft"
        val rich =
            Json.parseToJsonElement(
                    """{"draftUserMessage":{"version":1,"parts":[{"type":"text","text":"Web draft "},{"type":"chat_thread","threadId":"$CHAT_PERSONAL","runId":"$CHAT_EVENT","titleSnapshot":"Saved conversation"}]},"draftAttachments":null}""",
                )
                .jsonObject
        fixture.api.drafts[path] = rich
        val model = fixture.model()
        model.open(target)
        model.uiState.first { it.sync(target) == ComposerSync.Unsupported }
        model.edit(target, "A separate native candidate")
        model.uiState.first {
            it.sync(target) == ComposerSync.Unsupported &&
                it.persistence == ComposerPersistence.Durable
        }
        assertEquals(rich, fixture.api.service.composerDraft(ServerDraftTarget(CHAT_PERSONAL)))
        assertEquals(
            "A separate native candidate",
            fixture.store.load(fixture.api.identity).journal.drafts[target.key]!!.text,
        )
        assertEquals(0, fixture.posts())
    }

    @Test
    fun offlineEditableDraftReopensAndSynchronizesWithoutReplayingAnySend() = check { fixture ->
        fixture.api.draftReadStatus = 503
        val first = fixture.model()
        first.open(target)
        first.uiState.first { it.journal != null }
        first.edit(target, "Offline input retained across process owners 👋")
        first.uiState.first {
            it.persistence == ComposerPersistence.Durable && it.sync(target) == ComposerSync.Failed
        }
        val original = first.uiState.value.journal!!.drafts[target.key]
        fixture.reopen()
        val restored = fixture.model()
        restored.open(target)
        restored.uiState.first { it.journal != null && it.sync(target) == ComposerSync.Failed }
        assertEquals(original, restored.uiState.value.journal!!.drafts[target.key])
        assertEquals(
            "Offline input retained across process owners 👋",
            restored.uiState.value.entry(target).text,
        )
        assertEquals(0, fixture.posts())
        fixture.api.draftReadStatus = 200
        restored.open(target)
        restored.uiState.first {
            it.sync(target) == ComposerSync.Saved && it.persistence == ComposerPersistence.Durable
        }
        assertEquals(
            "Offline input retained across process owners 👋",
            fixture.api.service.composerDraft(ServerDraftTarget(CHAT_PERSONAL)).plainText(),
        )
        assertEquals(0, fixture.posts())
    }

    @Test
    fun unreadableJournalFallsBackSilentlyInMemoryWithoutTouchingIdleFile() = check { fixture ->
        pending(fixture)
        val wire = Json.parseToJsonElement(fixture.file().readText()).jsonObject
        fixture.api.beforeSendReturn = {}
        fixture.releaseSend.countDown()
        var expectedPosts = 1
        val cases =
            listOf(target to "{}", ComposerTarget() to JsonObject(wire - "format").toString())
        for ((destination, broken) in cases) {
            fixture.reopen()
            fixture.file().writeText(broken)
            val model = fixture.model(fixture.api.identity.copy(sessionId = "renewed"))
            model.open(destination)
            val failed = model.uiState.first { it.persistence != ComposerPersistence.Loading }
            assertEquals(ComposerPersistence.Failed, failed.persistence)
            assertTrue(checkNotNull(failed.journal).entries.isEmpty())
            assertTrue(failed.journal.drafts.isEmpty())
            assertFalse(failed.canSend(destination))
            model.observe(destination)
            runCurrent()
            assertEquals(broken, fixture.file().readText())
            assertEquals(expectedPosts, fixture.posts())

            model.edit(destination, "Editable after read failure")
            assertTrue(model.uiState.value.canSend(destination))
            model.send(destination)
            if (destination.threadId == null)
                model.uiState.first { it.entry(destination).createdThreadId != null }
            else model.uiState.first { it.entry(destination).receipt != null }
            expectedPosts += 1
            assertEquals(expectedPosts, fixture.posts())
        }
    }

    @Test
    fun reopeningExposesTheNewerDraftAndNeverReplaysThePreviousProcessSend() = check { fixture ->
        val original = pending(fixture).uiState.value.entry(target).copy(pending = null)
        assertNull(fixture.store.load(fixture.api.identity).journal.entries[target.key]?.pending)
        fixture.reopen()
        val model = fixture.model(fixture.api.identity.copy(sessionId = "renewed"))
        model.open(target)
        model.uiState.first { it.persistence == ComposerPersistence.Durable }
        assertEquals(original, model.uiState.value.entry(target))
        assertEquals(1, fixture.posts())
        for (other in
            listOf(
                fixture.api.identity.copy(userId = "other-user"),
                fixture.api.identity.copy(workspaceId = "other-workspace"),
                fixture.api.identity.copy(apiOrigin = "https://other.example/"),
            )) {
            val separate = fixture.model(other)
            separate.open(target)
            val state = separate.uiState.first { it.persistence == ComposerPersistence.Durable }
            assertTrue(checkNotNull(state.journal).entries.isEmpty())
            assertFalse(state.canSend(target))
        }
        fixture.releaseSend.countDown()
        model.observe(target)
        runCurrent()
        assertEquals(1, fixture.posts())
        assertEquals("Newer draft **kept**", model.uiState.value.entry(target).text)
        assertNull(model.uiState.value.entry(target).pending)
        assertNull(model.uiState.value.entry(target).receipt)
    }

    @Test
    fun openingAnOlderRecoveryJournalDiscardsTheSendAndKeepsTheResetAndDraft() = check { fixture ->
        val id = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
        val send =
            """{"threadId":"$CHAT_PERSONAL","prompt":"continue","clientEventId":"$id","hasTextContent":true,"userMessage":{"version":1,"parts":[{"type":"text","text":"continue"}]}}"""
        for (confirmed in listOf(false, true)) {
            val outcome = if (confirmed) "\"reset\"" else "null"
            val entry =
                """{"pending":{"eventId":"$id","threadId":"$CHAT_PERSONAL","create":null,"send":$send,"stage":"Sending"},"recovery":{"selection":{"threadId":"$CHAT_PERSONAL","failureId":"failure","model":null,"priority":false},"send":$send,"reset":{"accountId":"account","idempotencyKey":"original-reset","windows":[]},"outcome":$outcome}}"""
            val file = fixture.root.resolve("${fixture.api.identity.workspaceStorageKey()}.json")
            file.writeText(
                """{"format":4,"entries":{"${target.key}":$entry},"drafts":{"${target.key}":{"text":"Still editing","dirty":true}}}""",
            )
            val model = fixture.model()
            model.open(target)
            val state = model.uiState.first { it.persistence == ComposerPersistence.Durable }
            assertEquals("Still editing", state.entry(target).text)
            assertTrue(state.messagesFor(CHAT_PERSONAL).isEmpty())
            val migrated =
                fixture.store.load(fixture.api.identity).journal.entries.getValue(target.key)
            assertNull(migrated.pending)
            assertNull(migrated.recovery?.send)
            assertEquals("original-reset", migrated.recovery?.reset?.idempotencyKey)
            assertEquals(confirmed, migrated.recovery?.outcome != null)
            assertEquals(0, fixture.posts())
            fixture.reopen()
        }
    }

    @Test
    fun firstSendStopsAtProcessRestartWhileTheNewerDraftSurvives() = check { fixture ->
        val target = ComposerTarget()
        val model = fixture.model()
        model.open(target)
        model.uiState.first {
            it.context == ComposerContext.Ready && it.sync(target) == ComposerSync.Saved
        }
        val sent = CompletableDeferred<Unit>()
        fixture.api.beforeSendReturn = {
            sent.complete(Unit)
            check(fixture.releaseSend.await(15, TimeUnit.SECONDS))
        }
        model.edit(target, "First message in flight")
        model.send(target)
        sent.await()
        model.edit(target, "Newer workspace draft")
        model.uiState.first { it.persistence == ComposerPersistence.Durable }
        assertNotNull(model.uiState.value.entry(target).pending)
        assertNull(fixture.store.load(fixture.api.identity).journal.entries[target.key]?.pending)

        fixture.reopen()
        fixture.releaseSend.countDown()
        val restored = fixture.model()
        restored.open(target)
        val state =
            restored.uiState.first {
                it.context == ComposerContext.Ready && it.sync(target) == ComposerSync.Saved
            }
        assertEquals("Newer workspace draft", state.entry(target).text)
        assertNull(state.entry(target).pending)
        assertEquals(1, fixture.posts())
        assertEquals(1, fixture.api.inputs.size)
    }

    @Test
    fun missingFileAndWriterProducedEmptyJournalBothAllowNormalUse() = check { fixture ->
        val model = fixture.model()
        model.open(target)
        val initial = model.uiState.first { it.persistence == ComposerPersistence.Durable }
        assertTrue(checkNotNull(initial.journal).entries.isEmpty())
        assertTrue(checkNotNull(fixture.root.listFiles()).isEmpty())
        model.edit(target, "An editable draft")
        model.uiState.first { it.persistence == ComposerPersistence.Durable }
        model.edit(target, "")
        model.uiState.first { it.persistence == ComposerPersistence.Durable }
        val empty = fixture.file().readText()
        assertEquals(
            "3",
            Json.parseToJsonElement(empty).jsonObject.getValue("format").jsonPrimitive.content,
        )
        fixture.reopen()
        val restored = fixture.model()
        restored.open(target)
        val state = restored.uiState.first { it.persistence == ComposerPersistence.Durable }
        assertTrue(checkNotNull(state.journal).entries.isEmpty())
        assertEquals(empty, fixture.file().readText())
        restored.edit(target, "Send after reopening an empty journal")
        assertTrue(restored.uiState.value.canSend(target))
        restored.send(target)
        restored.uiState.first { it.entry(target).receipt != null }
        assertEquals(1, fixture.posts())
    }
}
