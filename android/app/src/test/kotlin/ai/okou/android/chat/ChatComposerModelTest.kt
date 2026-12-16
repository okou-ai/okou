package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.CreateThreadRequest
import ai.okou.android.api.generated.CreateThreadRequestReasoningEffort
import ai.okou.android.api.generated.CreatedThread
import ai.okou.android.api.generated.DefaultModelPreference
import ai.okou.android.api.generated.DefaultModelPreferenceModelSettingsValue
import ai.okou.android.api.generated.DefaultModelPreferenceModelSettingsValueEffort
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant9
import ai.okou.android.api.generated.SendRequestVariant4
import ai.okou.android.api.generated.SendRequestVariant4DestinationVariant2
import ai.okou.android.api.generated.SendRequestVariant4DestinationVariant3
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.settings.DefaultModelChoice
import ai.okou.android.settings.DefaultModelOptions
import ai.okou.android.settings.DefaultModelRecord
import ai.okou.android.settings.DefaultModelState
import ai.okou.android.settings.ModelEffort
import android.net.Uri
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal abstract class ChatComposerModelTestFixture {
    @get:Rule val temporary = TemporaryFolder()
    protected val identity =
        WorkspaceIdentity("https://api.example/", "user-a", "session-a", "org-a")
    protected val existing = ComposerTarget(threadId = CHAT_PERSONAL)

    protected class Service : ChatComposerService {
        override var attachmentService: ChatAttachmentService? = null
        val requests = mutableListOf<SendRequestVariant1>()
        val creates = mutableListOf<CreateThreadRequest>()
        val accepted = mutableMapOf<String, SendRequestVariant1>()
        val gates = mutableListOf<CompletableDeferred<Unit>>()
        var readinessFailure: Exception? = null
        val drafts = mutableMapOf<ServerDraftTarget, ai.okou.android.api.generated.ComposerDraft>()
        val saves = mutableListOf<Pair<ServerDraftTarget, String>>()
        var draftRead: suspend (ServerDraftTarget) -> ai.okou.android.api.generated.ComposerDraft =
            {
                drafts[it] ?: plainDraftDocument("")
            }
        var draftWrite: suspend (ServerDraftTarget, String) -> Unit = { target, text ->
            drafts[target] = plainDraftDocument(text)
        }
        var create: suspend (CreateThreadRequest) -> CreatedThread = { request ->
            CreatedThread(
                checkNotNull(request.clientThreadId),
                request.projectId,
                null,
                CHAT_DATE,
                null,
                null,
            )
        }
        var write: suspend (SendRequestVariant1) -> AcceptedInput = { request ->
            accepted[checkNotNull(request.clientEventId)] = request
            AcceptedInput(checkNotNull(request.threadId))
        }
        var read: suspend (String, String) -> InputObservation = { thread, event ->
            InputObservation(thread, event, if (event in accepted) TextDisposition.Queued else null)
        }

        override suspend fun newChatReady(): Boolean {
            readinessFailure?.let { throw it }
            return true
        }

        override suspend fun composerDraft(target: ServerDraftTarget) = draftRead(target)

        override suspend fun saveComposerDraft(target: ServerDraftTarget, text: String) {
            saves += target to text
            draftWrite(target, text)
        }

        override suspend fun saveComposerDocument(target: ServerDraftTarget, document: JsonObject) {
            drafts[target] = document
        }

        override suspend fun createThread(request: CreateThreadRequest): CreatedThread {
            creates += request
            return create(request)
        }

        override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
            requests += request
            return write(request)
        }

        override suspend fun sendFirstInput(request: SendRequestVariant4): AcceptedInput {
            firstInputs += request
            return firstWrite(request)
        }

        val firstInputs = mutableListOf<SendRequestVariant4>()
        var firstWrite: suspend (SendRequestVariant4) -> AcceptedInput = { request ->
            val destination = request.destination
            val project =
                when (destination) {
                    is SendRequestVariant4DestinationVariant2 -> destination.projectId
                    is SendRequestVariant4DestinationVariant3 -> destination.projectId
                    else -> null
                }
            createThread(
                CreateThreadRequest(
                    clientThreadId = request.clientThreadId,
                    eventId = request.chatThreadEventId,
                    projectId = project,
                    model = request.model,
                    serviceTier =
                        if (request.model is CanonicalOptional.Present)
                            CanonicalOptional.Present(
                                ai.okou.android.api.generated.CreateThreadRequestServiceTier
                                    .PRIORITY
                                    .takeIf { request.runOptions?.codexServiceTier != null },
                            )
                        else CanonicalOptional.Absent,
                    reasoningEffort =
                        request.runOptions?.reasoningEffort?.let {
                            CreateThreadRequestReasoningEffort.valueOf(it.name)
                        },
                ),
            )
            sendInput(
                SendRequestVariant1(
                    prompt = request.prompt,
                    threadId = request.clientThreadId,
                    clientEventId = request.clientEventId,
                    userMessage = request.userMessage,
                    hasTextContent = request.hasTextContent,
                ),
            )
        }

        override suspend fun observeInput(threadId: String, eventId: String) =
            read(threadId, eventId)

        fun enableAttachments(beforeUpload: (DraftChatAttachment) -> Unit = {}) {
            attachmentService =
                object : ChatAttachmentService {
                    override suspend fun uploadChatAttachment(
                        file: File,
                        attachment: DraftChatAttachment,
                        progress: (Long) -> Unit,
                    ): ChatAttachmentReference {
                        beforeUpload(attachment)
                        return ChatAttachmentReference(
                            attachment.key,
                            attachment.filename,
                            attachment.contentType,
                            file.length(),
                            "/artifacts/${attachment.key.replace("-", "")}.txt",
                        )
                    }

                    override suspend fun saveAttachmentDraft(
                        target: ServerDraftTarget,
                        text: String,
                        attachments: List<ChatAttachmentReference>,
                    ) {
                        drafts[target] = plainDraftDocument(text, attachments)
                    }
                }
        }

        fun gate() = CompletableDeferred<Unit>().also { gates += it }
    }

    protected fun check(
        blockedDisk: Boolean = false,
        sendClock: TestTimeSource = TestTimeSource(),
        storageDispatcher: (CoroutineDispatcher) -> CoroutineDispatcher = { it },
        wallMillis: () -> Long = System::currentTimeMillis,
        authorized: () -> Boolean = { true },
        onFailure: (Exception) -> Unit = {},
        action:
            suspend TestScope.(
                Service,
                ComposerJournalStore,
                (Boolean, WorkspaceIdentity) -> ChatComposerModel,
            ) -> Unit,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val service = Service()
        val store =
            ComposerJournalStore(
                ApplicationProvider.getApplicationContext(),
                if (blockedDisk) temporary.newFile() else temporary.newFolder(),
                storageDispatcher(dispatcher),
                sendClock,
                wallMillis,
            )
        val owners = mutableListOf<ViewModelStore>()
        fun model(replace: Boolean, scope: WorkspaceIdentity): ChatComposerModel {
            if (replace) owners.lastOrNull()?.clear()
            val owner = ViewModelStore().also { owners += it }
            return ViewModelProvider(
                owner,
                viewModelFactory {
                    initializer {
                        ChatComposerModel(service, store, scope, authorized, onFailure, {})
                    }
                },
            )[ChatComposerModel::class.java]
        }
        try {
            action(service, store, ::model)
        } finally {
            owners.forEach { it.clear() }
            service.gates.forEach { it.complete(Unit) }
            runCurrent()
            store.close()
            Dispatchers.resetMain()
        }
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatComposerModelTest : ChatComposerModelTestFixture() {
    @Test
    fun refreshedCopiesOfTheSameFileStayIndependentlyRemovable() = check { service, store, create ->
        service.enableAttachments()
        val file =
            ChatAttachmentReference(
                "926dfbef-07ff-4e5d-9a76-89dd56f0f361",
                "release.md",
                "text/markdown",
                81,
                "/artifacts/cc81471c8d954c6397aca8272bedd543.md",
            )
        val target = ServerDraftTarget(existing.threadId)
        service.drafts[target] = plainDraftDocument("Compare copies", listOf(file))
        val model = create(false, identity)
        model.open(existing)
        runCurrent()
        val original = model.uiState.value.attachments(existing).single()

        service.drafts[target] = plainDraftDocument("Compare copies", listOf(file, file))
        model.open(existing)
        runCurrent()
        val refreshed = model.uiState.value.attachments(existing)
        assertEquals(listOf(file, file), refreshed.map { it.reference })
        assertEquals(original.key, refreshed.first().key)

        model.removeAttachment(original.key)
        advanceUntilIdle()
        assertEquals(listOf(refreshed.last()), model.uiState.value.attachments(existing))
        assertEquals(
            listOf(refreshed.last()),
            store.load(identity).journal.drafts.getValue(target.key).attachments,
        )
        assertEquals(plainDraftDocument("Compare copies", listOf(file)), service.drafts[target])
    }

    @Test
    fun heldHydrationKeepsEditsAndDebouncesTheCanonicalFullValue() =
        check { service, store, create ->
            val gate = service.gate()
            val remote = ServerDraftTarget(CHAT_PERSONAL)
            service.draftRead = {
                gate.await()
                plainDraftDocument("Web draft")
            }
            val model = create(false, identity)
            model.open(existing)
            runCurrent()
            assertEquals(ComposerSync.Loading, model.uiState.value.sync(existing))
            model.edit(existing, "本地新输入 👋\n**verbatim**")
            runCurrent()
            assertEquals(
                "本地新输入 👋\n**verbatim**",
                store.load(identity).journal.drafts[remote.key]!!.text,
            )
            gate.complete(Unit)
            runCurrent()
            assertEquals("本地新输入 👋\n**verbatim**", model.uiState.value.entry(existing).text)
            advanceTimeBy(250)
            model.edit(existing, "Latest input restarts the debounce")
            runCurrent()
            advanceTimeBy(499)
            assertTrue(service.saves.isEmpty())
            advanceTimeBy(1)
            runCurrent()
            assertEquals("Latest input restarts the debounce", service.drafts[remote]!!.plainText())
            assertFalse(store.load(identity).journal.drafts[remote.key]!!.dirty)
        }

    @Test
    fun newerEditsAndClearWaitForOlderPatchWithoutLosingTheirIntent() =
        check { service, _, create ->
            val remote = ServerDraftTarget(CHAT_PERSONAL)
            val gate = service.gate()
            service.draftWrite = { target, text ->
                if (text == "older") gate.await()
                service.drafts[target] = plainDraftDocument(text)
            }
            val model = create(false, identity)
            model.open(existing)
            runCurrent()
            model.edit(existing, "older")
            advanceTimeBy(500)
            runCurrent()
            model.edit(existing, "newer")
            model.edit(existing, "")
            gate.complete(Unit)
            runCurrent()
            assertEquals("", model.uiState.value.entry(existing).text)
            assertEquals("", service.drafts[remote]!!.plainText())
            assertEquals(listOf("older", ""), service.saves.map { it.second })
        }

    @Test
    fun workflowPrefillWaitsForTheQueuedReadAndRequiresAReadyWorkspace() =
        check { service, _, create ->
            val target = ComposerTarget()
            val initial = CompletableDeferred<Unit>()
            val refresh = CompletableDeferred<Unit>()
            var reads = 0
            service.draftRead = {
                when (++reads) {
                    1 -> {
                        initial.await()
                        plainDraftDocument("Initial draft")
                    }
                    else -> {
                        refresh.await()
                        plainDraftDocument("Current draft")
                    }
                }
            }
            val model = create(false, identity)
            model.open(target)
            runCurrent()
            val prefill = async { model.prefillNew("/release-review ") }
            runCurrent()
            initial.complete(Unit)
            runCurrent()
            assertFalse(prefill.isCompleted)

            refresh.complete(Unit)
            runCurrent()
            assertEquals(ComposerPrefillResult.Ready, prefill.await())
            assertEquals("/release-review Current draft", model.uiState.value.entry(target).text)
            advanceTimeBy(500)
            runCurrent()

            service.readinessFailure =
                ApiFailure.Network(IOException("Could not check workspace readiness"))
            val failed = async { model.prefillNew("/another-workflow ") }
            runCurrent()
            assertEquals(ComposerPrefillResult.NetworkFailed, failed.await())
            assertEquals("/release-review Current draft", model.uiState.value.entry(target).text)
        }

    @Test
    fun failedAndRichReadsNeverPublishEmptyOrPartialDrafts() = check { service, store, create ->
        val model = create(false, identity)
        service.draftRead = { throw IOException("offline") }
        model.open(existing)
        runCurrent()
        model.edit(existing, "Durable local candidate")
        runCurrent()
        assertEquals(ComposerSync.Failed, model.uiState.value.sync(existing))
        assertTrue(service.saves.isEmpty())
        assertTrue(store.load(identity).journal.drafts[existing.key]!!.dirty)
        service.draftRead = {
            kotlinx.serialization.json.Json.parseToJsonElement(
                    """{"draftUserMessage":{"version":1,"parts":[{"type":"text","text":"Web rich","marks":["bold"]}]},"draftAttachments":null}""",
                )
                .let { it as kotlinx.serialization.json.JsonObject }
        }
        model.open(existing)
        runCurrent()
        assertEquals(ComposerSync.Unsupported, model.uiState.value.sync(existing))
        assertTrue(service.saves.isEmpty())
        assertEquals("Durable local candidate", model.uiState.value.entry(existing).text)
        service.draftRead = { plainDraftDocument("") }
        model.open(existing)
        advanceUntilIdle()
        assertEquals(ComposerSync.Saved, model.uiState.value.sync(existing))
        assertEquals("Durable local candidate", service.saves.single().second)
    }

    @Test
    fun draftReadRetriesInPlaceAndANewerEditSupersedesTheFailedWrite() =
        check { service, _, create ->
            val model = create(false, identity)
            var reads = 0
            service.draftRead = {
                reads++
                if (reads < 3) throw ApiFailure.Http(503, null, null, null)
                plainDraftDocument("Saved draft")
            }
            model.open(existing)
            runCurrent()
            assertEquals(1, reads)
            advanceTimeBy(2_999)
            runCurrent()
            assertEquals(1, reads)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, reads)
            advanceTimeBy(3_000)
            runCurrent()
            assertEquals(3, reads)
            assertEquals("Saved draft", model.uiState.value.entry(existing).text)

            service.draftWrite = { target, text ->
                if (text == "First edit") throw ApiFailure.Network(ConnectException())
                service.drafts[target] = plainDraftDocument(text)
            }
            model.edit(existing, "First edit")
            runCurrent()
            advanceTimeBy(500)
            runCurrent()
            assertEquals(listOf("First edit"), service.saves.map { it.second })
            model.edit(existing, "Newer edit")
            advanceUntilIdle()
            assertEquals(listOf("First edit", "Newer edit"), service.saves.map { it.second })
            assertEquals(ComposerSync.Saved, model.uiState.value.sync(existing))
        }

    @Test
    fun myOkouAndProjectsShareOneWorkspaceDraftButKeepCreateContext() =
        check { service, _, create ->
            val personal = ComposerTarget()
            val project = ComposerTarget(projectId = CHAT_PROJECT)
            val model = create(false, identity)
            service.drafts[ServerDraftTarget()] = plainDraftDocument("From Web")
            model.open(personal)
            runCurrent()
            assertEquals("From Web", model.uiState.value.entry(project).text)
            model.edit(project, "Same shared draft")
            assertEquals("Same shared draft", model.uiState.value.entry(personal).text)
            model.send(project)
            advanceUntilIdle()
            assertEquals(CHAT_PROJECT, service.creates.single().projectId)
            assertEquals("Same shared draft", service.requests.single().prompt)
            assertEquals("", service.drafts[ServerDraftTarget()]!!.plainText())
        }

    @Test
    fun legacyProjectDraftRestoresOnlyForItsOwnEmptyComposer() = check { service, store, create ->
        val a = ComposerTarget(projectId = "a")
        val b = ComposerTarget(projectId = "b")
        store
            .persist(
                identity,
                ComposerJournal(
                    entries =
                        mapOf(
                            a.key to ComposerEntry(text = "A"),
                            b.key to ComposerEntry(text = "B"),
                        ),
                ),
            )
            .await()
        val model = create(false, identity)
        model.open(a)
        advanceUntilIdle()
        assertEquals("A", model.uiState.value.entry(b).text)
        assertEquals(listOf("B"), store.load(identity).journal.legacyDrafts.values.toList())
        model.open(b)
        advanceUntilIdle()
        assertEquals("A", model.uiState.value.entry(b).text)
        assertEquals("B", store.load(identity).journal.legacyDrafts.getValue(b.key))
        assertTrue(service.requests.isEmpty())
    }

    @Test
    fun canonicalDraftWinsOverCompatibleLegacyText() = check { service, store, create ->
        val target = ServerDraftTarget(existing.threadId)
        service.drafts[target] = plainDraftDocument("Current Web draft")
        store
            .persist(
                identity,
                ComposerJournal(entries = mapOf(existing.key to ComposerEntry(text = "Old draft"))),
            )
            .await()
        val model = create(false, identity)
        model.open(existing)
        advanceUntilIdle()
        assertEquals("Current Web draft", model.uiState.value.entry(existing).text)
        assertEquals(
            "Old draft",
            store.load(identity).journal.legacyDrafts.getValue(existing.key),
        )
        assertTrue(service.saves.isEmpty())
    }

    @Test
    fun newerEditSupersedesAThrottledCanonicalDraftWrite() = check { service, _, create ->
        val target = ServerDraftTarget(existing.threadId)
        service.draftWrite = { key, text ->
            if (text == "Earlier edit") throw ApiFailure.Http(429, null, null, 10)
            service.drafts[key] = plainDraftDocument(text)
        }
        val model = create(false, identity)
        model.open(existing)
        runCurrent()
        model.edit(existing, "Earlier edit")
        advanceTimeBy(500)
        runCurrent()
        assertEquals(listOf(target to "Earlier edit"), service.saves)
        model.edit(existing, "Current edit")
        advanceTimeBy(500)
        runCurrent()
        assertEquals(listOf(target to "Earlier edit", target to "Current edit"), service.saves)
        assertEquals("Current edit", service.drafts.getValue(target).plainText())
    }

    @Test
    fun canonicalDraftWritesUseTheServerDelayAndStopAfterTwoRetries() =
        check { service, _, create ->
            service.draftWrite = { _, _ -> throw ApiFailure.Http(503, null, null, 1) }
            val model = create(false, identity)
            model.open(existing)
            runCurrent()
            model.edit(existing, "Keep this draft")
            advanceTimeBy(500)
            runCurrent()
            assertEquals(1, service.saves.size)
            repeat(2) { retry ->
                advanceTimeBy(999)
                runCurrent()
                assertEquals(1 + retry, service.saves.size)
                advanceTimeBy(1)
                runCurrent()
                assertEquals(2 + retry, service.saves.size)
            }
            advanceUntilIdle()
            assertEquals(3, service.saves.size)
            assertEquals(ComposerSync.Failed, model.uiState.value.sync(existing))
            assertEquals("Keep this draft", model.uiState.value.entry(existing).text)
        }

    @Test
    fun retiringHydrationCannotPublishOrSaveIntoAnotherWorkspace() =
        check { service, store, create ->
            val gate = service.gate()
            var reads = 0
            service.draftRead = {
                if (++reads == 1)
                    withContext(NonCancellable) {
                        gate.await()
                        plainDraftDocument("Obsolete workspace")
                    }
                else plainDraftDocument("")
            }
            val old = create(false, identity)
            old.open(existing)
            runCurrent()
            old.edit(existing, "First workspace private draft")
            runCurrent()
            val otherIdentity = identity.copy(workspaceId = "another-workspace")
            val current = create(true, otherIdentity)
            current.open(existing)
            runCurrent()
            current.edit(existing, "Second workspace draft")
            gate.complete(Unit)
            advanceUntilIdle()
            assertEquals("Second workspace draft", current.uiState.value.entry(existing).text)
            assertEquals(
                "First workspace private draft",
                store.load(identity).journal.drafts[existing.key]!!.text,
            )
            assertEquals(listOf("Second workspace draft"), service.saves.map { it.second })
        }

    @Test
    fun failedPatchRetainsDirtyIntentAndReopeningSavesLatestText() =
        check { service, store, create ->
            val model = create(false, identity)
            model.open(existing)
            runCurrent()
            service.draftWrite = { _, _ -> throw IOException("lost save response") }
            model.edit(existing, "Retry this exact editable input")
            advanceUntilIdle()
            assertEquals(ComposerSync.Failed, model.uiState.value.sync(existing))
            assertTrue(store.load(identity).journal.drafts[existing.key]!!.dirty)
            service.draftWrite = { target, text ->
                service.drafts[target] = plainDraftDocument(text)
            }
            model.open(existing)
            advanceUntilIdle()
            assertEquals(
                "Retry this exact editable input",
                service.drafts[ServerDraftTarget(CHAT_PERSONAL)]!!.plainText(),
            )
            assertFalse(store.load(identity).journal.drafts[existing.key]!!.dirty)
            assertTrue(service.requests.isEmpty())
        }

    @Test
    fun remainingControllerKeepsWorkspaceDraftAndSavesAfterTheReaderRetires() =
        check { service, _, create ->
            val remaining = create(false, identity)
            val retiring = create(false, identity)
            val target = ComposerTarget()
            retiring.open(target)
            remaining.open(target)
            runCurrent()
            assertEquals(ComposerContext.Ready, remaining.uiState.value.context)
            retiring.edit(target, "Shared input survives its fetching window")
            runCurrent()
            val _ = create(true, identity)
            advanceUntilIdle()
            assertEquals(ComposerContext.Ready, remaining.uiState.value.context)
            assertTrue(remaining.uiState.value.canSend(target))
            assertEquals(ComposerSync.Saved, remaining.uiState.value.sync(target))
            assertEquals(
                "Shared input survives its fetching window",
                service.drafts[ServerDraftTarget()]!!.plainText(),
            )
        }

    @Test
    fun realDiskReopenKeepsTargetsAndAccountsSeparateAndCorruptionDoesNotResetInput() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = temporary.newFolder()
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        var store = ComposerJournalStore(context, root, dispatcher)
        val journal =
            ComposerJournal(
                entries =
                    mapOf(
                        existing.key to ComposerEntry("saved existing"),
                        "new:$CHAT_PROJECT" to ComposerEntry("项目 draft"),
                    ),
            )
        store.persist(identity, journal)
        runCurrent()
        store.close()
        store = ComposerJournalStore(context, root, dispatcher)
        assertEquals(journal, store.load(identity.copy(sessionId = "another")).journal)
        for (other in
            listOf(
                identity.copy(userId = "user-b"),
                identity.copy(workspaceId = "org-b"),
                identity.copy(apiOrigin = "https://other.example/"),
            )) assertTrue(store.load(other).journal.entries.isEmpty())
        store.close()
        val file = checkNotNull(root.listFiles()).single { it.extension == "json" }
        file.writeText("broken input evidence")
        store = ComposerJournalStore(context, root, dispatcher)
        try {
            store.load(identity)
            fail("Corrupt intent cannot be reset")
        } catch (_: Exception) {}
        assertEquals("broken input evidence", file.readText())
        store.close()
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatComposerSendModelTest : ChatComposerModelTestFixture() {
    @Test
    fun replacingAnOversizedAttachmentPreservesItsSlotAndUploadedSibling() =
        check { service, store, create ->
            service.enableAttachments()
            val oversized =
                DraftChatAttachment(
                    "84611b2a-13a0-4339-8f44-908ee856ca0b",
                    "oversized.txt",
                    "text/plain",
                    failure = AttachmentFailure.TooLarge,
                )
            val ready =
                ChatAttachmentReference(
                        "926dfbef-07ff-4e5d-9a76-89dd56f0f361",
                        "ready.txt",
                        "text/plain",
                        2,
                        "/artifacts/cc81471c8d954c6397aca8272bedd543.txt",
                    )
                    .restoredAttachment()
            store
                .persist(
                    identity,
                    ComposerJournal(
                        format = 3,
                        drafts =
                            mapOf(
                                existing.key to
                                    EditableComposerDraft(
                                        text = "Keep this draft",
                                        dirty = true,
                                        attachments = listOf(oversized, ready),
                                    ),
                            ),
                    ),
                )
                .await()
            val model = create(false, identity)
            model.open(existing)
            advanceUntilIdle()
            model.addAttachments(existing.key, existing.key, emptyList(), replacing = oversized.key)
            assertEquals(listOf(oversized, ready), model.uiState.value.attachments(existing))

            val replacement = Uri.parse("content://test-attachment/replacement.txt")
            shadowOf(store.contentResolver)
                .registerInputStream(replacement, "notes".byteInputStream())
            model.addAttachments(
                existing.key,
                existing.key,
                listOf(replacement),
                replacing = oversized.key,
            )
            assertFalse(model.uiState.value.canSend(existing))
            val uploaded =
                model.uiState.first { state ->
                    state.attachments(existing).firstOrNull()?.let {
                        it.filename == "replacement.txt" && it.reference != null
                    } == true
                }
            val result = uploaded.attachments(existing)
            assertEquals(listOf("replacement.txt", "ready.txt"), result.map { it.filename })
            assertEquals(ready, result.last())
            model.send(existing)
            runCurrent()
            assertEquals("Keep this draft", service.requests.single().prompt)
            assertEquals(
                result.map { it.reference?.part() },
                service.requests.single().userMessage.parts.drop(1),
            )
        }

    @Test
    fun successivePickerResultsKeepTheirOrderWhenMetadataCompletesOutOfOrder() {
        var holdNextRead = false
        var resumeFirstRead: (() -> Unit)? = null
        check(
            storageDispatcher = { dispatcher ->
                object : CoroutineDispatcher() {
                    override fun dispatch(context: CoroutineContext, block: Runnable) {
                        if (holdNextRead) {
                            holdNextRead = false
                            resumeFirstRead = { dispatcher.dispatch(context, block) }
                        } else {
                            dispatcher.dispatch(context, block)
                        }
                    }
                }
            },
        ) { service, store, create ->
            service.enableAttachments()
            val first = Uri.parse("content://test-attachment/first.txt")
            val second = Uri.parse("content://test-attachment/second.txt")
            val resolver = shadowOf(store.contentResolver)
            resolver.registerInputStream(first, "first".byteInputStream())
            resolver.registerInputStream(second, "second".byteInputStream())
            val model = create(false, identity)
            model.open(existing)
            advanceUntilIdle()

            holdNextRead = true
            model.addAttachments(existing.key, existing.key, listOf(first))
            val resume = checkNotNull(resumeFirstRead)
            try {
                model.addAttachments(existing.key, existing.key, listOf(second))
                runCurrent()
                assertTrue(model.uiState.value.attachments(existing).isEmpty())
                assertFalse(model.uiState.value.canSend(existing))
            } finally {
                resume()
            }

            val ready = model.uiState.first { it.canSend(existing) }
            assertEquals(
                listOf("first.txt", "second.txt"),
                ready.attachments(existing).map { it.filename },
            )
            model.send(existing)
            runCurrent()
            assertEquals(
                ready.attachments(existing).map { it.reference?.part() },
                service.requests.single().userMessage.parts,
            )
        }
    }

    @Test
    fun aPickerResultBlocksOnlyItsDraftUntilTheSelectionCanBeSentOrRemoved() =
        check { service, store, create ->
            service.attachmentService =
                object : ChatAttachmentService {
                    override suspend fun uploadChatAttachment(
                        file: File,
                        attachment: DraftChatAttachment,
                        progress: (Long) -> Unit,
                    ): ChatAttachmentReference = error("An unreadable selection cannot upload")

                    override suspend fun saveAttachmentDraft(
                        target: ServerDraftTarget,
                        text: String,
                        attachments: List<ChatAttachmentReference>,
                    ) = error("An unreadable selection cannot sync")
                }
            val model = create(false, identity)
            val other = ComposerTarget(threadId = CHAT_PROJECT)
            model.open(existing)
            runCurrent()
            model.edit(existing, "Include the selected file")
            model.edit(other, "Another draft")
            assertTrue(model.uiState.value.canSend(existing))

            val selection = Uri.parse("content://unavailable-test-document/file.txt")
            shadowOf(store.contentResolver)
                .registerInputStream(
                    selection,
                    object : InputStream() {
                        override fun read(): Int = throw IOException("The file is unreadable")
                    },
                )
            model.addAttachments(existing.key, existing.key, listOf(selection))
            assertFalse(model.uiState.value.canSend(existing))
            assertTrue(model.uiState.value.canSend(other))
            model.send(existing)
            assertTrue(service.requests.isEmpty())

            val unavailable =
                model.uiState.first { state ->
                    state.attachments(existing).singleOrNull()?.failure != null
                }
            val file = unavailable.attachments(existing).single()
            assertEquals(AttachmentFailure.SourceUnavailable, file.failure)
            model.send(existing)
            assertTrue(service.requests.isEmpty())
            val confirmation = checkNotNull(unavailable.attachmentSkip(existing))
            model.send(existing, null, confirmation.copy(targetKey = other.key))
            assertTrue(service.requests.isEmpty())
            model.edit(existing, "")
            assertFalse(model.uiState.value.canSend(existing))
            model.send(existing, null, confirmation)
            assertTrue(service.requests.isEmpty())
            model.edit(existing, "Include the selected file")
            model.send(existing, null, confirmation)
            runCurrent()
            assertEquals("Include the selected file", service.requests.single().prompt)
            assertTrue(model.uiState.value.attachments(existing).isEmpty())
        }

    @Test
    fun removingAnUploadingAttachmentKeepsTheSuccessfulSiblingAndRejectsTheLateResult() =
        check { service, store, create ->
            val ready =
                ChatAttachmentReference(
                        "12391eff-72d2-4c18-ac1a-acbb18e471c0",
                        "ready.txt",
                        "text/plain",
                        2,
                        "/artifacts/b5e27f6a307e428f8144c897a5b4ef10.txt",
                    )
                    .restoredAttachment()
            val index = "84197d5f-7b0f-47c0-b5eb-50908b868c61"
            val queued = DraftChatAttachment(index, "waiting.txt", "text/plain", 2, staged = true)
            val directory = store.attachmentDirectory(identity)
            directory.mkdirs()
            directory.resolve(index).writeText("ok")
            store
                .persist(
                    identity,
                    ComposerJournal(
                        format = 3,
                        drafts =
                            mapOf(
                                existing.key to
                                    EditableComposerDraft(
                                        dirty = true,
                                        attachments = listOf(ready, queued),
                                    ),
                            ),
                    ),
                )
                .await()
            val started = service.gate()
            val release = service.gate()
            service.attachmentService =
                object : ChatAttachmentService {
                    override suspend fun uploadChatAttachment(
                        file: File,
                        attachment: DraftChatAttachment,
                        progress: (Long) -> Unit,
                    ): ChatAttachmentReference {
                        assertEquals("ok", file.readText())
                        started.complete(Unit)
                        withContext(NonCancellable) { release.await() }
                        return checkNotNull(ready.reference)
                            .copy(
                                id = "fe1f9326-c401-4866-a34f-b065a5fcddef",
                                filename = attachment.filename,
                            )
                    }

                    override suspend fun saveAttachmentDraft(
                        target: ServerDraftTarget,
                        text: String,
                        attachments: List<ChatAttachmentReference>,
                    ) {
                        service.drafts[target] = plainDraftDocument(text, attachments)
                    }
                }
            val model = create(false, identity)
            model.open(existing)
            started.await()
            assertFalse(model.uiState.value.canSend(existing))
            model.removeAttachment(index)
            release.complete(Unit)
            advanceUntilIdle()
            assertTrue(model.uiState.value.canSend(existing))
            assertEquals(listOf(ready), model.uiState.value.attachments(existing))
            assertEquals(
                listOf(ready),
                store.load(identity).journal.drafts.getValue(existing.key).attachments,
            )
        }

    @Test
    fun attachmentOnlyInputReconcilesWithoutResendingOrShowingItsTransportPrompt() =
        check { service, store, create ->
            val file =
                ChatAttachmentReference(
                    "926dfbef-07ff-4e5d-9a76-89dd56f0f361",
                    "release.md",
                    "text/markdown",
                    81,
                    "/artifacts/cc81471c8d954c6397aca8272bedd543.md",
                )
            val target = ServerDraftTarget(existing.threadId)
            service.drafts[target] = plainDraftDocument("", listOf(file))
            service.write = { throw ApiFailure.Network(IOException("lost response")) }
            val model = create(false, identity)
            model.open(existing)
            runCurrent()
            assertTrue(model.uiState.value.canSend(existing))
            assertEquals(
                file,
                store
                    .load(identity)
                    .journal
                    .drafts
                    .getValue(target.key)
                    .attachments
                    .single()
                    .reference,
            )

            model.send(existing)
            runCurrent()
            val frozen = service.requests.single()
            assertEquals(false, frozen.hasTextContent)
            assertEquals(AttachmentOnlyPrompt, frozen.prompt)
            assertEquals(listOf(file.part()), frozen.userMessage.parts)
            val threadId = checkNotNull(existing.threadId)
            val pending = model.uiState.value.messagesFor(threadId).single()
            assertEquals("", pending.text)
            assertEquals(listOf(file), pending.attachments)
            assertTrue(model.uiState.value.attachments(existing).isEmpty())
            assertNull(store.load(identity).journal.entries[existing.key]?.pending)

            model.edit(existing, "new draft")
            service.read = { thread, event ->
                assertEquals(frozen.clientEventId, event)
                InputObservation(thread, event, TextDisposition.Queued)
            }
            advanceTimeBy(3_000)
            runCurrent()
            assertEquals(listOf(frozen), service.requests)
            assertEquals(
                TextDisposition.Queued,
                model.uiState.value.messagesFor(threadId).single().disposition,
            )
            assertEquals("new draft", model.uiState.value.entry(existing).text)
        }

    @Test
    fun webWhitespaceStaysLocalAndDoesNotAuthorizeSend() = check { service, store, create ->
        val model = create(false, identity)
        model.open(existing)
        runCurrent()
        val whitespace = " \t\n\u00a0\ufeff"
        model.edit(existing, whitespace)
        assertFalse(model.uiState.value.canSend(existing))
        model.send(existing)
        advanceUntilIdle()
        assertTrue(service.requests.isEmpty())
        assertEquals(whitespace, store.load(identity).journal.drafts[existing.key]!!.text)
        assertEquals("", service.drafts[ServerDraftTarget(CHAT_PERSONAL)]!!.plainText())
    }

    @Test
    fun lostAcceptanceIsReadBackBeforeAnyRetry() = check { service, store, create ->
        val model = create(false, identity)
        model.open(existing)
        runCurrent()
        model.edit(existing, "immutable submission")
        service.write = { throw ApiFailure.Network(IOException("lost response")) }
        model.send(existing)
        runCurrent()
        val frozen = service.requests.single()
        assertNull(store.load(identity).journal.entries[existing.key]?.pending)
        model.edit(existing, "next draft")
        service.read = { thread, event ->
            assertEquals(frozen.clientEventId, event)
            InputObservation(thread, event, TextDisposition.Queued)
        }
        advanceTimeBy(2_999)
        runCurrent()
        assertTrue(
            model.uiState.value.messagesFor(checkNotNull(existing.threadId)).single().sending,
        )
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, service.requests.size)
        assertEquals(
            TextDisposition.Queued,
            model.uiState.value.entry(existing).receipt!!.disposition,
        )
        assertEquals("next draft", model.uiState.value.entry(existing).text)
    }

    @Test
    fun unavailableStatusRetriesFrozenRequestsAtTheDesignIntervals() = check { service, _, create ->
        val model = create(false, identity)
        model.open(existing)
        runCurrent()
        model.edit(existing, "retry original")
        service.write = {
            val retryAfter = 1L.takeIf { service.requests.size == 1 }
            throw ApiFailure.Http(503, null, null, retryAfter)
        }
        var observations = 0
        service.read = { thread, event ->
            assertEquals(service.requests.first().clientEventId, event)
            observations++
            if (observations == 1) throw ApiFailure.Http(429, null, null, 7)
            InputObservation(thread, event, null)
        }
        model.send(existing)
        runCurrent()
        val frozen = service.requests.single()
        // The failed status check uses its own delay without replaying the original send.
        advanceTimeBy(999)
        runCurrent()
        assertEquals(0, observations)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, observations)
        assertEquals(listOf(frozen), service.requests)
        for ((index, seconds) in listOf(7L, 3L, 3L, 6L, 12L, 24L, 48L, 48L).withIndex()) {
            advanceTimeBy(seconds * 1_000 - 1)
            runCurrent()
            assertEquals(index + 1, service.requests.size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(index + 2, service.requests.size)
            assertEquals(frozen, service.requests.last())
        }
    }

    @Test
    fun customDirectionHonorsServerDelayAndReplaysTheObservedInputForItsFeedReceipt() =
        check(wallMillis = { 10_000L }) { service, _, create ->
            val model = create(false, identity)
            val threadId = checkNotNull(existing.threadId)
            val target = ComposerTarget(suggestionId = "card")
            model.edit(target, "Direction")
            val observations = mutableListOf<Pair<String, String>>()
            service.write = {
                if (service.requests.size == 1) throw ApiFailure.Http(503, null, null, 7)
                assertEquals(listOf(threadId to it.clientEventId), observations)
                AcceptedInput(threadId)
            }
            service.read = { thread, event ->
                observations += thread to event
                InputObservation(thread, event, TextDisposition.Queued)
            }

            val result = async {
                model.sendSuggestion(target, threadId, "Direction", "custom") {
                    listOf(textDraftPart("Direction"))
                }
            }
            runCurrent()
            val original = service.requests.single()
            val eventId = checkNotNull(original.clientEventId)
            advanceTimeBy(6_999)
            runCurrent()
            assertEquals(listOf(original), service.requests)
            assertTrue(observations.isEmpty())

            advanceTimeBy(1)
            runCurrent()
            assertEquals(listOf(original, original), service.requests)
            assertTrue(result.isCompleted)
            assertEquals(TextReceipt(threadId, eventId, TextDisposition.Queued), result.await())
        }

    @Test
    fun expiredDeduplicationWindowOnlyChecksTheOriginalInput() {
        val clock = TestTimeSource()
        check(sendClock = clock) { service, _, create ->
            val model = create(false, identity)
            model.open(existing)
            runCurrent()
            model.edit(existing, "retained request")
            service.write = { throw ApiFailure.Network(IOException("lost response")) }
            var reads = 0
            service.read = { thread, event ->
                reads++
                InputObservation(thread, event, null)
            }
            model.send(existing)
            runCurrent()
            clock += 30.days
            advanceTimeBy(6_000)
            runCurrent()
            assertEquals(2, reads)
            assertEquals(1, service.requests.size)
        }
    }

    @Test
    fun definitiveRejectionClearsPendingAndPreservesANewerDraft() = check { service, _, create ->
        val model = create(false, identity)
        model.open(existing)
        runCurrent()
        model.edit(existing, "submitted")
        val response = service.gate()
        service.write = {
            response.await()
            throw ApiFailure.Http(422, null, null, null)
        }
        model.send(existing)
        runCurrent()
        model.edit(existing, "later edit")
        response.complete(Unit)
        runCurrent()
        assertNull(model.uiState.value.entry(existing).pending)
        assertEquals("later edit", model.uiState.value.entry(existing).text)
        val rejected = model.uiState.value.messagesFor(checkNotNull(existing.threadId)).single()
        assertEquals("submitted", rejected.text)
        assertEquals(TextDisposition.Rejected, rejected.disposition)
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(1, service.requests.size)
    }

    @Test
    fun processRestartLoadsTheDraftWithoutReplayingThePendingSend() =
        check { service, store, create ->
            var model = create(false, identity)
            model.open(existing)
            runCurrent()
            model.edit(existing, "in-flight")
            service.write = { throw ApiFailure.Network(IOException("lost response")) }
            model.send(existing)
            runCurrent()
            model.edit(existing, "newer draft")
            runCurrent()
            assertNull(store.load(identity).journal.entries[existing.key]?.pending)
            model = create(true, identity)
            model.open(existing)
            runCurrent()
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(1, service.requests.size)
            assertNull(model.uiState.value.entry(existing).pending)
            assertEquals("newer draft", model.uiState.value.entry(existing).text)
        }

    @Test
    fun anOlderReceiptsHeldReadCannotBlockOrOverwriteTheNextSend() = check { service, _, create ->
        val model = create(false, identity)
        model.open(existing)
        runCurrent()
        model.edit(existing, "first input")
        model.send(existing)
        runCurrent()
        val gate = service.gate()
        service.read = { thread, event ->
            withContext(NonCancellable) {
                gate.await()
                InputObservation(thread, event, TextDisposition.Rejected)
            }
        }
        model.observe(existing)
        runCurrent()
        model.edit(existing, "second input")
        assertTrue(model.uiState.value.canSend(existing))
        model.send(existing)
        runCurrent()
        assertEquals(2, service.requests.size)
        val second = service.requests.last().clientEventId
        assertEquals(second, model.uiState.value.entry(existing).receipt!!.eventId)
        assertEquals(
            service.requests.map { it.clientEventId },
            model.uiState.value.messagesFor(checkNotNull(existing.threadId)).map { it.eventId },
        )
        gate.complete(Unit)
        runCurrent()
        assertEquals(second, model.uiState.value.entry(existing).receipt!!.eventId)
        assertEquals(
            TextDisposition.Accepted,
            model.uiState.value.entry(existing).receipt!!.disposition,
        )
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatComposerSuggestionModelTest : ChatComposerModelTestFixture() {
    @Test
    fun presetRetriesTheFrozenInputAfterCheckingItsStatus() =
        check(wallMillis = { 10_000L }) { service, _, create ->
            val model = create(false, identity)
            val target = ComposerTarget(suggestionId = "card")
            val accept = service.write
            val observations = mutableListOf<Pair<String, String>>()
            service.write = { request ->
                if (service.requests.size == 1) throw ApiFailure.Http(503, null, null, 7)
                assertEquals(listOf(request.threadId to request.clientEventId), observations)
                accept(request)
            }
            service.read = { thread, event ->
                observations += thread to event
                InputObservation(thread, event, null)
            }

            val result = async {
                model.sendSuggestion(target, null, "Recommendation", "preset") {
                    listOf(textDraftPart("Follow the recommendation"))
                }
            }
            runCurrent()
            val original = service.requests.single()
            advanceTimeBy(6_999)
            runCurrent()
            assertEquals(listOf(original), service.requests)
            assertTrue(observations.isEmpty())

            advanceTimeBy(1)
            runCurrent()
            assertTrue(result.isCompleted)
            assertEquals(TextDisposition.Accepted, result.await()?.disposition)
            assertEquals(listOf(original, original), service.requests)
            assertEquals(1, service.creates.size)
            assertEquals(listOf(original), service.accepted.values.toList())
        }

    @Test
    fun presetUsesTheReadReceiptAfterLosingAnAcceptedResponse() =
        check(wallMillis = { 10_000L }) { service, _, create ->
            val model = create(false, identity)
            val target = ComposerTarget(suggestionId = "card")
            service.write = { request ->
                service.accepted[checkNotNull(request.clientEventId)] = request
                throw ApiFailure.Network(IOException("Response was disconnected"))
            }

            val result = async {
                model.sendSuggestion(target, null, "Recommendation", "preset") {
                    listOf(textDraftPart("Follow the recommendation"))
                }
            }
            runCurrent()
            val original = service.requests.single()
            advanceTimeBy(3_000)
            runCurrent()

            assertTrue(result.isCompleted)
            assertEquals(
                TextReceipt(
                    checkNotNull(original.threadId),
                    checkNotNull(original.clientEventId),
                    TextDisposition.Queued,
                ),
                result.await(),
            )
            assertEquals(listOf(original), service.requests)
            assertEquals(1, service.creates.size)
        }

    @Test
    fun restoredPresetWithUnknownDispatchTimeCanConfirmButCannotReplay() =
        check(wallMillis = { 10_000L }) { service, store, create ->
            val target = ComposerTarget(suggestionId = "card")
            val eventId = CHAT_EVENT
            val prompt = "Follow the recommendation"
            val input =
                SendRequestVariant1(
                    prompt = prompt,
                    threadId = CHAT_PERSONAL,
                    clientEventId = eventId,
                    userMessage = wireMessage(listOf(textDraftPart(prompt))),
                    hasTextContent = true,
                )
            val pending = PendingText(eventId, CHAT_PERSONAL, null, input, TextStage.Sending)
            store
                .persist(
                    identity,
                    ComposerJournal(
                        format = 5,
                        entries =
                            mapOf(
                                target.key to
                                    ComposerEntry(pending = pending, suggestionOption = "preset"),
                            ),
                    ),
                )
                .await()
            val model = create(false, identity)

            val result = async {
                model.sendSuggestion(target, null, "Recommendation", "preset") {
                    error("A restored attempt must use its saved input")
                }
            }
            runCurrent()
            assertFalse(result.isCompleted)
            assertTrue(service.requests.isEmpty())

            service.accepted[eventId] = input
            advanceTimeBy(3_000)
            runCurrent()
            assertTrue(result.isCompleted)
            assertEquals(
                TextReceipt(CHAT_PERSONAL, eventId, TextDisposition.Queued),
                result.await(),
            )
            assertTrue(service.requests.isEmpty())
        }

    @Test
    fun presetExpiredReplayWindowChecksStatusWithoutResending() {
        var now = 10_000L
        check(wallMillis = { now }) { service, _, create ->
            val model = create(false, identity)
            val target = ComposerTarget(suggestionId = "card")
            service.write = { throw ApiFailure.Network(IOException("Response was disconnected")) }
            var reads = 0
            service.read = { thread, event ->
                reads++
                InputObservation(thread, event, null)
            }

            val result = async {
                model.sendSuggestion(target, null, "Recommendation", "preset") {
                    listOf(textDraftPart("Follow the recommendation"))
                }
            }
            runCurrent()
            val original = service.requests.single()
            now += 30.days.inWholeMilliseconds
            advanceTimeBy(6_000)
            runCurrent()

            assertFalse(result.isCompleted)
            assertEquals(2, reads)
            assertEquals(listOf(original), service.requests)
            result.cancel()
        }
    }

    @Test
    fun presetRetriesConnectionFailureWhileDefinitiveRejectionReleasesAndReusesCreatedChat() =
        check(wallMillis = { 10_000L }) { service, _, create ->
            val model = create(false, identity)
            val target = ComposerTarget(suggestionId = "card")
            val accept = service.write
            var writes = 0
            service.write = { request ->
                if (++writes == 1) throw ApiFailure.Network(ConnectException("Offline"))
                accept(request)
            }
            var reads = 0
            service.read = { thread, event ->
                reads++
                InputObservation(thread, event, null)
            }

            val retried = async {
                model.sendSuggestion(target, null, "Recommendation", "preset") {
                    listOf(textDraftPart("Follow the recommendation"))
                }
            }
            runCurrent()
            assertFalse(retried.isCompleted)
            val createdId = service.creates.single().clientThreadId
            advanceTimeBy(3_000)
            runCurrent()
            assertTrue(retried.isCompleted)
            assertEquals(TextDisposition.Accepted, retried.await()?.disposition)
            assertEquals(1, reads)
            assertEquals(2, service.requests.size)
            assertEquals(createdId, service.requests.last().threadId)

            val rejectedTarget = ComposerTarget(suggestionId = "card-rejected")
            service.creates.clear()
            service.requests.clear()
            var rejectedWrites = 0
            service.write = { request ->
                if (++rejectedWrites == 1) throw ApiFailure.Http(422, null, null, null)
                accept(request)
            }

            val first =
                model.sendSuggestion(rejectedTarget, null, "Recommendation", "preset") {
                    listOf(textDraftPart("Follow the recommendation"))
                }
            assertNull(first)
            val reusedThreadId = service.creates.single().clientThreadId
            val afterRejection = model.uiState.value.entry(rejectedTarget)
            assertNull(afterRejection.pending)
            assertNull(afterRejection.suggestionOption)
            assertEquals(reusedThreadId, afterRejection.createdThreadId)

            val second =
                model.sendSuggestion(rejectedTarget, null, "Recommendation", "preset") {
                    listOf(textDraftPart("Follow the recommendation"))
                }
            assertEquals(TextDisposition.Accepted, second?.disposition)
            assertEquals(1, service.creates.size)
            assertEquals(reusedThreadId, service.requests.last().threadId)
            assertNotEquals(
                service.requests.first().clientEventId,
                service.requests.last().clientEventId,
            )
        }

    @Test
    fun unreadableStatusCheckStopsRetryingWithoutClearingPendingPreset() =
        check(wallMillis = { 10_000L }) { service, _, create ->
            val model = create(false, identity)
            val target = ComposerTarget(suggestionId = "card")
            service.write = { throw ApiFailure.Network(IOException("Response was disconnected")) }
            var reads = 0
            service.read = { _, _ ->
                reads++
                throw ApiFailure.Http(404, null, null, null)
            }

            val result = async {
                model.sendSuggestion(target, null, "Recommendation", "preset") {
                    listOf(textDraftPart("Follow the recommendation"))
                }
            }
            runCurrent()
            advanceTimeBy(3_000)
            runCurrent()

            assertTrue(result.isCompleted)
            assertNull(result.await())
            assertEquals(1, reads)
            assertNotNull(model.uiState.value.entry(target).pending)
            assertEquals("preset", model.uiState.value.entry(target).suggestionOption)
        }

    @Test
    fun customDirectionSkipDiscardsFailedStagedFileKeepsUploadedSiblingAndRejectsStaleSkip() =
        check(wallMillis = { 10_000L }) { service, store, create ->
            val uploadedId = "12391eff-72d2-4c18-ac1a-acbb18e471c0"
            val failedAttachmentId = "84197d5f-7b0f-47c0-b5eb-50908b868c61"
            val uploadedRef =
                ChatAttachmentReference(
                    uploadedId,
                    "notes.txt",
                    "text/plain",
                    5,
                    "/artifacts/b5e27f6a307e428f8144c897a5b4ef10.txt",
                )
            val uploaded =
                DraftChatAttachment(
                    "926dfbef-07ff-4e5d-9a76-89dd56f0f361",
                    "notes.txt",
                    "text/plain",
                    5,
                    staged = true,
                    reference = uploadedRef,
                )
            val failed =
                DraftChatAttachment(
                    failedAttachmentId,
                    "broken.txt",
                    "text/plain",
                    4,
                    staged = true,
                    failure = AttachmentFailure.UploadFailed,
                )
            val target = ComposerTarget(suggestionId = "card")
            val directory = store.attachmentDirectory(identity).apply { mkdirs() }
            val uploadedFile = directory.resolve(uploaded.key).apply { writeText("notes") }
            val failedFile = directory.resolve(failedAttachmentId).apply { writeText("fail") }
            store
                .persist(
                    identity,
                    ComposerJournal(
                        format = 5,
                        drafts =
                            mapOf(
                                target.key to
                                    EditableComposerDraft(
                                        text = "Follow up on notes",
                                        dirty = true,
                                        attachments = listOf(uploaded, failed),
                                    ),
                            ),
                    ),
                )
                .await()

            val model = create(false, identity)
            model.open(target)
            runCurrent()
            val skip = checkNotNull(model.uiState.value.attachmentSkip(target))
            assertEquals(listOf(failed), skip.attachments)

            assertNull(
                model.sendSuggestion(target, CHAT_PERSONAL, "Direction", "custom", skip = null) {
                    error("Must not build payload when skip confirmation is missing")
                },
            )
            assertNull(
                model.sendSuggestion(
                    target,
                    CHAT_PERSONAL,
                    "Direction",
                    "custom",
                    skip = skip.copy(targetKey = "suggestion:other"),
                ) {
                    error("Must not build payload when skip confirmation is stale")
                },
            )
            assertNull(
                model.sendSuggestion(target, null, "Recommendation", "preset", skip = skip) {
                    error("Preset suggestions must not accept attachment skip confirmations")
                },
            )
            assertTrue(service.requests.isEmpty())
            assertEquals(listOf(uploaded, failed), model.uiState.value.attachments(target))
            assertTrue(failedFile.exists())

            val accept = service.write
            var writes = 0
            service.write = { request ->
                if (++writes == 1) throw ApiFailure.Http(422, null, null, null)
                accept(request)
            }
            val rejected =
                model.sendSuggestion(target, CHAT_PERSONAL, "Direction", "custom", skip = skip) {
                    draft ->
                    listOf(textDraftPart(draft.entry(target).text))
                        .withDraftFiles(draft.attachments(target).mapNotNull { it.reference })
                }
            advanceUntilIdle()
            withContext(Dispatchers.IO) {
                val deadline = System.nanoTime() + 5_000_000_000L
                while (failedFile.exists() && System.nanoTime() < deadline) Thread.yield()
            }

            assertNull(rejected)
            assertEquals("Follow up on notes", model.uiState.value.entry(target).text)
            assertEquals(listOf(uploaded), model.uiState.value.attachments(target))
            assertEquals(
                listOf(uploaded),
                store.load(identity).journal.drafts[target.key]?.attachments,
            )
            assertNull(model.uiState.value.attachmentSkip(target))
            assertTrue(uploadedFile.exists())
            assertFalse(failedFile.exists())

            val accepted =
                model.sendSuggestion(target, CHAT_PERSONAL, "Direction", "custom", skip = null) {
                    draft ->
                    listOf(textDraftPart(draft.entry(target).text))
                        .withDraftFiles(draft.attachments(target).mapNotNull { it.reference })
                }
            assertEquals(TextDisposition.Accepted, accepted?.disposition)
            assertEquals(2, service.requests.size)
            val sentFiles =
                service.requests
                    .last()
                    .userMessage
                    .parts
                    .filterIsInstance<SendRequestVariant1UserMessagePartsItemVariant9>()
            assertEquals(listOf(uploadedId), sentFiles.map { it.fileId })
        }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatComposerFirstInputModelTest : ChatComposerModelTestFixture() {
    @Test
    fun aReplacedModelCannotOverrideTheCurrentModelsSavedEffort() = check { service, _, create ->
        val target = ComposerTarget()
        val choice =
            DefaultModelChoice(
                id = "current-model",
                label = "Current model",
                canSelect = true,
                efforts = listOf(ModelEffort.LOW, ModelEffort.MEDIUM, ModelEffort.HIGH),
                defaultEffort = ModelEffort.MEDIUM,
                fastMultiplier = null,
            )
        val options = DefaultModelOptions(listOf(choice))
        val confirmed =
            DefaultModelPreference(
                selectedModel = "current-model",
                serviceTier = null,
                modelSettings =
                    mapOf(
                        "current-model" to
                            DefaultModelPreferenceModelSettingsValue(
                                DefaultModelPreferenceModelSettingsValueEffort.LOW,
                            ),
                        "retired-model" to
                            DefaultModelPreferenceModelSettingsValue(
                                DefaultModelPreferenceModelSettingsValueEffort.HIGH,
                            ),
                    ),
            )
        val defaults = DefaultModelState(record = DefaultModelRecord(confirmed), options = options)
        val model = create(false, identity)
        model.open(target)
        runCurrent()
        model.edit(target, "Use the current model's effort")
        model.editDraftModel(target, defaults.draftDefaults())
        model.send(target, options)
        runCurrent()
        assertEquals(
            CreateThreadRequestReasoningEffort.LOW,
            service.creates.single().reasoningEffort,
        )
    }

    @Test
    fun explicitAutoSurvivesRejectedCreationAndDraftRestore() = check { service, store, create ->
        val target = ComposerTarget()
        val model = create(false, identity)
        model.open(target)
        runCurrent()
        model.edit(target, "Use Auto for this draft")
        val selection =
            DraftModelSelection(null, mapOf("gpt-test" to CreateThreadRequestReasoningEffort.HIGH))
        model.editDraftModel(target, selection)
        runCurrent()
        assertEquals(selection, store.load(identity).journal.newChatModel)

        service.create = { throw ApiFailure.Http(422, null, null, null) }
        model.send(target)
        runCurrent()
        val request = service.creates.single()
        assertEquals(CanonicalOptional.Present(null), request.model)
        assertEquals(CanonicalOptional.Present(null), request.serviceTier)
        assertNull(request.reasoningEffort)
        assertTrue(service.requests.isEmpty())

        assertEquals(selection, store.load(identity).journal.newChatModel)
        assertEquals("Use Auto for this draft", model.uiState.value.entry(target).text)
    }

    @Test
    fun restoredRejectedDraftKeepsInheritingTheDefault() = check { service, store, create ->
        val target = ComposerTarget()
        val model = create(false, identity)
        model.open(target)
        runCurrent()
        model.edit(target, "Use my personal default")
        val createThread = service.create
        service.create = { throw ApiFailure.Http(422, null, null, null) }
        model.send(target)
        runCurrent()
        assertEquals(CanonicalOptional.Absent, service.creates.single().model)
        assertNull(store.load(identity).journal.newChatModel)
        assertEquals("Use my personal default", model.uiState.value.entry(target).text)
        service.create = createThread
        model.send(target)
        runCurrent()

        val restored = service.creates.last()
        assertEquals(CanonicalOptional.Absent, restored.model)
        assertEquals(CanonicalOptional.Absent, restored.serviceTier)
        assertNull(restored.reasoningEffort)
        assertEquals("Use my personal default", service.requests.single().prompt)
    }

    @Test
    fun olderProjectSendCannotConsumeAnotherNewChatEditorsInput() = check { service, _, create ->
        val model = create(false, identity)
        val project = ComposerTarget(projectId = CHAT_PROJECT)
        val personal = ComposerTarget()
        val gate = service.gate()
        service.write = { request ->
            gate.await()
            AcceptedInput(checkNotNull(request.threadId))
        }
        model.open(project)
        runCurrent()
        model.edit(project, "Frozen Project send")
        model.send(project)
        runCurrent()
        model.edit(personal, "A different new conversation draft")
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals("A different new conversation draft", model.uiState.value.entry(personal).text)
        assertEquals(
            "",
            model.uiState.value.entry(ComposerTarget(service.creates.single().clientThreadId)).text,
        )
        assertEquals(
            "A different new conversation draft",
            service.drafts[ServerDraftTarget()]!!.plainText(),
        )
    }

    @Test
    fun firstProjectInputStaysInMemoryAndHandsOffWithoutACreateCall() =
        check { service, store, create ->
            val target = ComposerTarget(projectId = CHAT_PROJECT)
            val first = create(false, identity)
            val second = create(false, identity)
            first.open(target)
            runCurrent()
            first.edit(target, "原始 **text** 👋\nsecond line")
            val gate = service.gate()
            service.firstWrite = { request ->
                gate.await()
                AcceptedInput(request.clientThreadId)
            }
            first.send(target)
            second.send(target)
            first.edit(target, "Newer input stays editable")
            runCurrent()
            assertTrue(service.creates.isEmpty())
            assertTrue(service.requests.isEmpty())
            val request = service.firstInputs.single()
            val preview = second.uiState.value.messagesFor(request.clientThreadId).single()
            assertTrue(preview.sending)
            assertEquals(request.clientEventId, preview.eventId)
            assertNull(store.load(identity).journal.entries[target.key]?.pending)
            assertEquals(
                CHAT_PROJECT,
                (request.destination as SendRequestVariant4DestinationVariant2).projectId,
            )
            assertEquals(CanonicalOptional.Absent, request.model)
            assertNull(request.runOptions)
            assertEquals("原始 **text** 👋\nsecond line", request.prompt)
            gate.complete(Unit)
            runCurrent()
            val real = ComposerTarget(request.clientThreadId, CHAT_PROJECT)
            assertEquals("Newer input stays editable", second.uiState.value.entry(real).text)
            assertNull(second.uiState.value.entry(real).pending)
            assertEquals(
                TextDisposition.Accepted,
                second.uiState.value.entry(real).receipt!!.disposition,
            )
            assertEquals(second.uiState.value.journal, store.load(identity).journal)
        }

    @Test
    fun interruptedFirstInputRestoresItsOriginalRequestAfterOwnerReplacement() =
        check { service, _, create ->
            val target = ComposerTarget(projectId = CHAT_PROJECT)
            var model = create(false, identity)
            model.open(target)
            runCurrent()
            service.firstWrite = {
                throw ApiFailure.Network(IOException("lost first input response"))
            }
            model.edit(target, "first prompt")
            model.selectDestination(target, DraftSendDestination(projectName = "Interview notes"))
            model.send(target)
            runCurrent()
            val request = service.firstInputs.single()
            assertEquals(
                "Interview notes",
                (request.destination as SendRequestVariant4DestinationVariant3).name,
            )
            service.firstWrite = { AcceptedInput(it.clientThreadId) }
            model = create(true, identity)
            model.open(target)
            runCurrent()
            assertEquals(listOf(request, request), service.firstInputs)
            assertEquals(request.clientThreadId, model.uiState.value.entry(target).createdThreadId)
        }

    @Test
    fun lostFirstInputReceiptIsRecoveredFromTheOriginalStatus() = check { service, store, create ->
        val target = ComposerTarget()
        val model = create(false, identity)
        model.open(target)
        runCurrent()
        service.firstWrite = { throw ApiFailure.Network(IOException("lost acceptance")) }
        model.edit(target, "Original input")
        model.selectDestination(target, DraftSendDestination(projectName = "Interviews"))
        model.send(target)
        runCurrent()
        val request = service.firstInputs.single()
        val project = request.destination as SendRequestVariant4DestinationVariant3
        service.read = { thread, event ->
            assertEquals(request.clientThreadId, thread)
            assertEquals(request.clientEventId, event)
            InputObservation(thread, event, TextDisposition.Queued)
        }

        advanceTimeBy(3_000)
        runCurrent()

        assertEquals(listOf(request), service.firstInputs)
        assertEquals(request.clientThreadId, model.uiState.value.entry(target).createdThreadId)
        val actual = model.uiState.value.entry(ComposerTarget(threadId = request.clientThreadId))
        assertEquals(
            TextReceipt(request.clientThreadId, request.clientEventId, TextDisposition.Queued),
            actual.receipt,
        )
        assertEquals(
            mapOf(project.projectId to NewProjectChild(request.clientThreadId, project.name)),
            store.load(identity).journal.awaitingProjectChildren,
        )
    }

    @Test
    fun retiredWorkspaceAndStaleChildCannotAcknowledgeAProjectIntent() =
        check { service, store, create ->
            val target = ComposerTarget()
            val original = create(false, identity)
            original.open(target)
            runCurrent()
            original.edit(target, "First message")
            original.selectDestination(target, DraftSendDestination(projectName = "Interviews"))
            original.send(target)
            runCurrent()
            val request = service.firstInputs.single()
            val project = request.destination as SendRequestVariant4DestinationVariant3
            val child = NewProjectChild(request.clientThreadId, project.name)
            val intent = mapOf(project.projectId to child)
            assertEquals(intent, store.load(identity).journal.awaitingProjectChildren)

            original.acknowledgeProjectChildren(
                mapOf(project.projectId to child.copy(threadId = CHAT_PERSONAL)),
            )
            assertEquals(intent, store.load(identity).journal.awaitingProjectChildren)

            val replacementIdentity = identity.copy(workspaceId = "org-b")
            val replacement = create(true, replacementIdentity)
            replacement.open(target)
            runCurrent()
            original.acknowledgeProjectChildren(intent)
            assertEquals(intent, store.load(identity).journal.awaitingProjectChildren)
            assertTrue(store.load(replacementIdentity).journal.awaitingProjectChildren.isEmpty())

            val reopened = create(true, identity)
            reopened.open(target)
            runCurrent()
            reopened.acknowledgeProjectChildren(intent)
            assertTrue(store.load(identity).journal.awaitingProjectChildren.isEmpty())
        }

    @Test
    fun ambiguousReplayConflictKeepsCheckingTheOriginalFirstInputAutomatically() =
        check { service, _, create ->
            val target = ComposerTarget()
            val model = create(false, identity)
            model.open(target)
            runCurrent()
            service.firstWrite = {
                if (service.firstInputs.size == 1)
                    throw ApiFailure.Network(IOException("lost acceptance"))
                throw ApiFailure.Http(409, "CONFLICT", null, 5)
            }
            val checks = mutableListOf<Pair<String, String>>()
            service.read = { thread, event ->
                checks += thread to event
                InputObservation(
                    thread,
                    event,
                    if (checks.size == 3) TextDisposition.Queued else null,
                )
            }
            model.edit(target, "Original input")
            model.selectDestination(target, DraftSendDestination(projectName = "Interviews"))
            model.send(target)
            runCurrent()
            val request = service.firstInputs.single()

            advanceTimeBy(3_000)
            runCurrent()
            assertEquals(listOf(request, request), service.firstInputs)
            assertTrue(model.uiState.value.messagesFor(request.clientThreadId).single().sending)

            advanceTimeBy(4_999)
            runCurrent()
            assertEquals(1, checks.size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, checks.size)
            assertTrue(model.uiState.value.messagesFor(request.clientThreadId).single().sending)

            advanceTimeBy(6_000)
            runCurrent()
            assertEquals(List(3) { request.clientThreadId to request.clientEventId }, checks)
            assertEquals(listOf(request, request), service.firstInputs)
            val confirmed = model.uiState.value.messagesFor(request.clientThreadId).single()
            assertEquals(request.clientEventId, confirmed.eventId)
            assertFalse(confirmed.sending)
        }

    @Test
    fun lossOfReadAccessStopsFirstSendWithoutRestoringAnUnconfirmedInput() =
        check { service, _, create ->
            val target = ComposerTarget()
            val model = create(false, identity)
            model.open(target)
            runCurrent()
            service.firstWrite = { throw ApiFailure.Network(IOException("lost acceptance")) }
            model.edit(target, "Original input")
            model.send(target)
            runCurrent()
            val request = service.firstInputs.single()
            var checks = 0
            service.read = { thread, event ->
                assertEquals(request.clientThreadId to request.clientEventId, thread to event)
                checks++
                throw ApiFailure.Http(403, "FORBIDDEN", null, null)
            }
            model.edit(target, "Newer workspace draft")
            advanceTimeBy(3_000)
            runCurrent()
            advanceTimeBy(48_000)
            runCurrent()

            val state = model.uiState.value
            assertEquals("Newer workspace draft", state.entry(target).text)
            assertTrue(state.messagesFor(request.clientThreadId).isEmpty())
            assertEquals(1, checks)
            assertEquals(listOf(request), service.firstInputs)
        }

    @Test
    fun expiredRestoredFirstInputKeepsOnlyReadbackEvenAfterTheClockMovesBack() {
        val submittedAt = 1_800_000_000_000L
        var wallMillis = submittedAt
        check(wallMillis = { wallMillis }) { service, store, create ->
            val target = ComposerTarget(projectId = CHAT_PROJECT)
            var model = create(false, identity)
            model.open(target)
            runCurrent()
            model.edit(target, "Original input")
            model.selectDestination(target, DraftSendDestination(projectName = "Interviews"))
            service.firstWrite = { throw ApiFailure.Network(IOException("lost acceptance")) }
            model.send(target)
            runCurrent()
            val request = service.firstInputs.single()
            val checks = mutableListOf<Pair<String, String>>()
            service.read = { thread, event ->
                checks += thread to event
                throw ApiFailure.Http(404, "NOT_FOUND", null, null)
            }

            wallMillis += (7.days - 5.minutes).inWholeMilliseconds
            model = create(true, identity)
            model.open(target)
            runCurrent()
            assertEquals(listOf(request.clientThreadId to request.clientEventId), checks)
            assertEquals(listOf(request), service.firstInputs)
            assertNull(store.load(identity).journal.entries[target.key]?.pending)
            val retained = model.uiState.value.entry(target).pending
            assertEquals(request, retained?.firstInput?.request)
            assertEquals("Original input", retained?.firstInput?.draft?.text)
            assertEquals(true, retained?.firstInput?.confirmationOnly)

            model.edit(target, "New draft after replay expires")
            runCurrent()
            wallMillis = submittedAt
            model = create(true, identity)
            model.open(target)
            runCurrent()
            assertEquals("New draft after replay expires", model.uiState.value.entry(target).text)
            assertFalse(model.uiState.value.canSend(target))
            advanceTimeBy(2_999)
            runCurrent()
            assertTrue(model.uiState.value.messagesFor(request.clientThreadId).single().sending)
            assertEquals(2, checks.size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(List(3) { request.clientThreadId to request.clientEventId }, checks)
            assertEquals(listOf(request), service.firstInputs)

            service.read = { thread, event ->
                assertEquals(request.clientThreadId to request.clientEventId, thread to event)
                InputObservation(thread, event, TextDisposition.Queued)
            }
            assertNotNull(model.uiState.value.entry(target).pending)
            val conversation = ComposerTarget(threadId = request.clientThreadId)
            service.drafts[ServerDraftTarget(request.clientThreadId)] =
                plainDraftDocument("Already edited in the accepted chat")
            model.open(conversation)
            runCurrent()

            advanceTimeBy(3_000)
            runCurrent()
            val settled = model.uiState.value
            assertNull(settled.entry(target).pending)
            assertEquals(request.clientThreadId, settled.entry(target).createdThreadId)
            val actual = settled.entry(conversation)
            assertFalse(settled.messagesFor(request.clientThreadId).single().sending)
            assertEquals("Already edited in the accepted chat", actual.text)
            assertEquals(request.clientEventId, actual.receipt?.eventId)
            assertEquals(listOf(request), service.firstInputs)
            model.acknowledge(request.clientThreadId)
            runCurrent()
            assertEquals("New draft after replay expires", model.uiState.value.entry(target).text)
        }
    }

    @Test
    fun conflictOnTheFirstAttemptRestoresTheNamedProjectAndItsDraft() =
        check { service, store, create ->
            val target = ComposerTarget()
            val file =
                ChatAttachmentReference(
                    "926dfbef-07ff-4e5d-9a76-89dd56f0f361",
                    "interviews.md",
                    "text/markdown",
                    81,
                    "/artifacts/cc81471c8d954c6397aca8272bedd543.md",
                )
            service.enableAttachments()
            service.drafts[ServerDraftTarget()] = plainDraftDocument("Original input", listOf(file))
            val model = create(false, identity)
            model.open(target)
            runCurrent()
            val destination = DraftSendDestination(projectName = "Interviews")
            model.selectDestination(target, destination)
            service.firstWrite = { throw ApiFailure.Http(409, "CONFLICT", null, null) }
            model.send(target)
            runCurrent()

            val state = model.uiState.value
            assertEquals(destination, state.entry(target).sendDestination)
            assertEquals("Original input", state.entry(target).text)
            assertEquals(file, state.attachments(target).single().reference)
            assertNull(state.entry(target).pending)
            assertTrue(state.canSend(target))
            assertTrue(store.load(identity).journal.awaitingProjectChildren.isEmpty())
        }

    @Test
    fun rejectedDestinationKeepsTheDraftAndRequiresASelectionBeforeRetry() =
        check { service, _, create ->
            val target = ComposerTarget(projectId = CHAT_PROJECT)
            val model = create(false, identity)
            model.open(target)
            runCurrent()
            model.edit(target, "Keep this draft")
            service.firstWrite = {
                throw ApiFailure.Http(404, "PROJECT_DESTINATION_UNAVAILABLE", null, null)
            }
            model.send(target)
            runCurrent()
            assertEquals("Keep this draft", model.uiState.value.entry(target).text)
            assertFalse(model.uiState.value.canSend(target))
            model.selectDestination(target, DraftSendDestination())
            assertTrue(model.uiState.value.canSend(target))
        }

    @Test
    fun projectOrderConflictRetriesTheSameFirstInputAfterCheckingItsStatus() =
        check { service, _, create ->
            val target = ComposerTarget()
            val model = create(false, identity)
            model.open(target)
            runCurrent()
            model.edit(target, "Keep the original input")
            model.selectDestination(target, DraftSendDestination(projectName = "Interviews"))
            service.firstWrite = {
                throw ApiFailure.Http(409, "PROJECT_ORDER_CHANGED", null, null)
            }
            model.send(target)
            runCurrent()
            val request = service.firstInputs.single()
            val checks = mutableListOf<Pair<String, String>>()
            service.read = { thread, event ->
                checks += thread to event
                throw ApiFailure.Http(404, "NOT_FOUND", null, null)
            }
            service.firstWrite = { AcceptedInput(it.clientThreadId) }
            advanceTimeBy(3_001)
            runCurrent()
            assertEquals(listOf(request.clientThreadId to request.clientEventId), checks)
            assertEquals(listOf(request, request), service.firstInputs)
            assertEquals(request.clientThreadId, model.uiState.value.entry(target).createdThreadId)
        }

    @Test
    fun workspaceDraftCannotStartAnotherFirstInputUntilTheCurrentOneSettles() =
        check { service, store, create ->
            val model = create(false, identity)
            val a = ComposerTarget(projectId = CHAT_PROJECT)
            val b = ComposerTarget()
            val first = service.gate()
            val second = service.gate()
            service.write = { request ->
                if (service.creates.first().clientThreadId == request.threadId) first.await()
                else second.await()
                AcceptedInput(checkNotNull(request.threadId))
            }
            model.open(a)
            runCurrent()
            model.edit(a, "Project input")
            model.send(a)
            runCurrent()
            model.open(b)
            runCurrent()
            model.edit(b, "Personal input")
            model.send(b)
            runCurrent()
            assertEquals(1, service.firstInputs.size)
            val aId = service.firstInputs.single().clientThreadId
            first.complete(Unit)
            runCurrent()
            assertEquals(aId, model.uiState.value.entry(a).createdThreadId)
            model.send(b)
            runCurrent()
            val bId = service.firstInputs.last().clientThreadId
            second.complete(Unit)
            runCurrent()
            assertEquals(bId, model.uiState.value.entry(b).createdThreadId)
            assertEquals(bId, store.load(identity).journal.entries[b.key]!!.createdThreadId)
            model.edit(b, "Typed while navigation catches up")
            runCurrent()
            assertEquals(
                "Typed while navigation catches up",
                model.uiState.value.entry(ComposerTarget(bId)).text,
            )
            model.acknowledge(checkNotNull(bId))
            runCurrent()
            assertNull(model.uiState.value.entry(b).createdThreadId)
            assertEquals(aId, model.uiState.value.entry(a).createdThreadId)
        }
}
