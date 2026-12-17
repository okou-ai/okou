package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.api.generated.CreateThreadRequest
import ai.okou.android.api.generated.CreateThreadRequestReasoningEffort
import ai.okou.android.api.generated.CreateThreadRequestServiceTier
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
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
internal abstract class ChatComposerModelTestFixture {
    @get:Rule val temporary = TemporaryFolder()
    protected val identity =
        WorkspaceIdentity("https://api.example/", "user-a", "session-a", "org-a")
    protected val existing = ComposerTarget(threadId = CHAT_PERSONAL)

    // Simulate an immediate picker result through the same draft binding as the system picker.
    protected fun ChatComposerModel.addAttachments(
        draftKey: String,
        source: String,
        uris: List<Uri>,
        replacing: String? = null,
    ) = addAttachments(draftInput(draftKey, source), uris, replacing)

    protected class Service : ChatComposerService {
        override var attachmentService: ChatAttachmentService? = null
        val requests = mutableListOf<SendRequestVariant1>()
        val creates = mutableListOf<CreateThreadRequest>()
        val accepted = mutableMapOf<String, SendRequestVariant1>()
        val gates = mutableListOf<CompletableDeferred<Unit>>()
        var readinessFailure: Exception? = null
        val drafts = mutableMapOf<ServerDraftTarget, ComposerDraft>()
        val saves = mutableListOf<Pair<ServerDraftTarget, String>>()
        var draftRead: suspend (ServerDraftTarget) -> ComposerDraft = {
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
                                CreateThreadRequestServiceTier.PRIORITY.takeIf {
                                    request.runOptions?.codexServiceTier != null
                                },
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
            setAttachmentService(
                upload = { file, attachment ->
                    beforeUpload(attachment)
                    ChatAttachmentReference(
                        attachment.key,
                        attachment.filename,
                        attachment.contentType,
                        file.length(),
                        "/artifacts/${attachment.key.replace("-", "")}.txt",
                    )
                },
            )
        }

        fun setAttachmentService(
            upload: suspend (File, DraftChatAttachment) -> ChatAttachmentReference,
            save: suspend (ServerDraftTarget, String, List<ChatAttachmentReference>) -> Unit =
                { target, text, attachments ->
                    drafts[target] = plainDraftDocument(text, attachments)
                },
        ) {
            attachmentService =
                object : ChatAttachmentService {
                    override suspend fun uploadChatAttachment(
                        file: File,
                        attachment: DraftChatAttachment,
                        progress: (Long) -> Unit,
                    ) = upload(file, attachment)

                    override suspend fun saveAttachmentDraft(
                        target: ServerDraftTarget,
                        text: String,
                        attachments: List<ChatAttachmentReference>,
                    ) = save(target, text, attachments)
                }
        }

        fun gate() = CompletableDeferred<Unit>().also { gates += it }

        fun holdFirstInput(): CompletableDeferred<Unit> {
            val receipt = gate()
            firstWrite = {
                receipt.await()
                AcceptedInput(it.clientThreadId)
            }
            return receipt
        }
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

    protected fun TestScope.openModel(
        create: (Boolean, WorkspaceIdentity) -> ChatComposerModel,
        target: ComposerTarget = existing,
        replace: Boolean = false,
        scope: WorkspaceIdentity = identity,
    ) =
        create(replace, scope).also {
            it.open(target)
            runCurrent()
        }

    protected fun TestScope.advance(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    protected fun TestScope.editAndSend(
        model: ChatComposerModel,
        target: ComposerTarget,
        text: String,
        destination: DraftSendDestination? = null,
    ) {
        model.edit(target, text)
        if (destination != null) model.selectDestination(target, destination)
        model.send(target)
        runCurrent()
    }

    protected fun httpError(code: Int, body: String? = null, retryAfter: Long? = null) =
        ApiFailure.Http(code, body, null, retryAfter)

    protected fun networkError(message: String = "lost response") =
        ApiFailure.Network(IOException(message))

    protected fun attachmentRef(
        id: String = "926dfbef-07ff-4e5d-9a76-89dd56f0f361",
        filename: String = "release.md",
        contentType: String = "text/markdown",
        size: Long = 81,
        path: String = "/artifacts/cc81471c8d954c6397aca8272bedd543.md",
    ) = ChatAttachmentReference(id, filename, contentType, size, path)

    protected suspend fun ComposerJournalStore.persistDraft(
        target: ComposerTarget,
        text: String = "",
        attachments: List<DraftChatAttachment> = emptyList(),
        format: Int = 3,
    ) {
        persist(
                identity,
                ComposerJournal(
                    format = format,
                    drafts =
                        mapOf(
                            target.key to
                                EditableComposerDraft(
                                    text = text,
                                    dirty = true,
                                    attachments = attachments,
                                ),
                        ),
                ),
            )
            .await()
    }

    protected suspend fun ComposerJournalStore.journal(scope: WorkspaceIdentity = identity) =
        load(scope).journal

    protected fun ChatComposerModel.entry(target: ComposerTarget = existing) =
        uiState.value.entry(target)

    protected fun ChatComposerModel.sync(target: ComposerTarget = existing) =
        uiState.value.sync(target)

    protected fun ChatComposerModel.attachments(target: ComposerTarget = existing) =
        uiState.value.attachments(target)

    protected fun ChatComposerModel.canSend(target: ComposerTarget = existing) =
        uiState.value.canSend(target)

    protected fun ChatComposerModel.messages(threadId: String = checkNotNull(existing.threadId)) =
        uiState.value.messagesFor(threadId)
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatComposerModelTest : ChatComposerModelTestFixture() {
    @Test
    fun refreshedCopiesOfTheSameFileStayIndependentlyRemovable() = check { service, store, create ->
        service.enableAttachments()
        val file = attachmentRef()
        val target = ServerDraftTarget(existing.threadId)
        service.drafts[target] = plainDraftDocument("Compare copies", listOf(file))
        val model = openModel(create)
        val original = model.attachments().single()

        service.drafts[target] = plainDraftDocument("Compare copies", listOf(file, file))
        model.open(existing)
        runCurrent()
        val refreshed = model.attachments()
        assertEquals(listOf(file, file), refreshed.map { it.reference })
        assertEquals(original.key, refreshed.first().key)

        model.removeAttachment(original.key)
        advanceUntilIdle()
        assertEquals(listOf(refreshed.last()), model.attachments())
        assertEquals(
            listOf(refreshed.last()),
            store.journal().drafts.getValue(target.key).attachments,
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
            val model = openModel(create)
            assertEquals(ComposerSync.Loading, model.sync())
            model.edit(existing, "本地新输入 👋\n**verbatim**")
            runCurrent()
            assertEquals("本地新输入 👋\n**verbatim**", store.journal().drafts[remote.key]!!.text)
            gate.complete(Unit)
            runCurrent()
            assertEquals("本地新输入 👋\n**verbatim**", model.entry().text)
            advanceTimeBy(250)
            model.edit(existing, "Latest input restarts the debounce")
            runCurrent()
            advanceTimeBy(499)
            assertTrue(service.saves.isEmpty())
            advance(1)
            assertEquals("Latest input restarts the debounce", service.drafts[remote]!!.plainText())
            assertFalse(store.journal().drafts[remote.key]!!.dirty)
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
            val model = openModel(create)
            model.edit(existing, "older")
            advance(500)
            model.edit(existing, "newer")
            model.edit(existing, "")
            gate.complete(Unit)
            runCurrent()
            assertEquals("", model.entry().text)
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
                if (++reads == 1) {
                    initial.await()
                    plainDraftDocument("Initial draft")
                } else {
                    refresh.await()
                    plainDraftDocument("Current draft")
                }
            }
            val model = openModel(create, target)
            val prefill = async { model.prefillNew("/release-review ") }
            runCurrent()
            initial.complete(Unit)
            runCurrent()
            assertFalse(prefill.isCompleted)

            refresh.complete(Unit)
            runCurrent()
            assertEquals(ComposerPrefillResult.Ready, prefill.await())
            assertEquals("/release-review Current draft", model.entry(target).text)
            advance(500)

            service.readinessFailure = networkError("Could not check workspace readiness")
            val failed = async { model.prefillNew("/another-workflow ") }
            runCurrent()
            assertEquals(ComposerPrefillResult.NetworkFailed, failed.await())
            assertEquals("/release-review Current draft", model.entry(target).text)
        }

    @Test
    fun failedAndRichReadsNeverPublishEmptyOrPartialDrafts() = check { service, store, create ->
        service.draftRead = { throw IOException("offline") }
        val model = openModel(create)
        model.edit(existing, "Durable local candidate")
        runCurrent()
        assertEquals(ComposerSync.Failed, model.sync())
        assertTrue(service.saves.isEmpty())
        assertTrue(store.journal().drafts[existing.key]!!.dirty)
        service.draftRead = {
            Json.parseToJsonElement(
                """{"draftUserMessage":{"version":1,"parts":[{"type":"text","text":"Web rich","marks":["bold"]}]},"draftAttachments":null}""",
            ) as JsonObject
        }
        model.open(existing)
        runCurrent()
        assertEquals(ComposerSync.Unsupported, model.sync())
        assertTrue(service.saves.isEmpty())
        assertEquals("Durable local candidate", model.entry().text)
        service.draftRead = { plainDraftDocument("") }
        model.open(existing)
        advanceUntilIdle()
        assertEquals(ComposerSync.Saved, model.sync())
        assertEquals("Durable local candidate", service.saves.single().second)
    }

    @Test
    fun draftReadRetriesInPlaceAndANewerEditSupersedesTheFailedWrite() =
        check { service, _, create ->
            var reads = 0
            service.draftRead = {
                if (++reads < 3) throw httpError(503)
                plainDraftDocument("Saved draft")
            }
            val model = openModel(create)
            assertEquals(1, reads)
            advance(2_999)
            assertEquals(1, reads)
            advance(1)
            assertEquals(2, reads)
            advance(3_000)
            assertEquals(3, reads)
            assertEquals("Saved draft", model.entry().text)

            service.draftWrite = { target, text ->
                if (text == "First edit") throw ApiFailure.Network(ConnectException())
                service.drafts[target] = plainDraftDocument(text)
            }
            model.edit(existing, "First edit")
            runCurrent()
            advance(500)
            assertEquals(listOf("First edit"), service.saves.map { it.second })
            model.edit(existing, "Newer edit")
            advanceUntilIdle()
            assertEquals(listOf("First edit", "Newer edit"), service.saves.map { it.second })
            assertEquals(ComposerSync.Saved, model.sync())
        }

    @Test
    fun myOkouAndProjectsShareOneWorkspaceDraftButKeepCreateContext() =
        check { service, _, create ->
            val personal = ComposerTarget()
            val project = ComposerTarget(projectId = CHAT_PROJECT)
            service.drafts[ServerDraftTarget()] = plainDraftDocument("From Web")
            val model = openModel(create, personal)
            assertEquals("From Web", model.entry(project).text)
            model.edit(project, "Same shared draft")
            assertEquals("Same shared draft", model.entry(personal).text)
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
        assertEquals("A", model.entry(b).text)
        assertEquals(listOf("B"), store.journal().legacyDrafts.values.toList())
        model.open(b)
        advanceUntilIdle()
        assertEquals("A", model.entry(b).text)
        assertEquals("B", store.journal().legacyDrafts.getValue(b.key))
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
        assertEquals("Current Web draft", model.entry().text)
        assertEquals("Old draft", store.journal().legacyDrafts.getValue(existing.key))
        assertTrue(service.saves.isEmpty())
    }

    @Test
    fun newerEditSupersedesAThrottledCanonicalDraftWrite() = check { service, _, create ->
        val target = ServerDraftTarget(existing.threadId)
        service.draftWrite = { key, text ->
            if (text == "Earlier edit") throw httpError(429, retryAfter = 10)
            service.drafts[key] = plainDraftDocument(text)
        }
        val model = openModel(create)
        model.edit(existing, "Earlier edit")
        advance(500)
        assertEquals(listOf(target to "Earlier edit"), service.saves)
        model.edit(existing, "Current edit")
        advance(500)
        assertEquals(listOf(target to "Earlier edit", target to "Current edit"), service.saves)
        assertEquals("Current edit", service.drafts.getValue(target).plainText())
    }

    @Test
    fun canonicalDraftWritesUseTheServerDelayAndStopAfterTwoRetries() =
        check { service, _, create ->
            service.draftWrite = { _, _ -> throw httpError(503, retryAfter = 1) }
            val model = openModel(create)
            model.edit(existing, "Keep this draft")
            advance(500)
            assertEquals(1, service.saves.size)
            repeat(2) { retry ->
                advance(999)
                assertEquals(1 + retry, service.saves.size)
                advance(1)
                assertEquals(2 + retry, service.saves.size)
            }
            advanceUntilIdle()
            assertEquals(3, service.saves.size)
            assertEquals(ComposerSync.Failed, model.sync())
            assertEquals("Keep this draft", model.entry().text)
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
            val old = openModel(create)
            old.edit(existing, "First workspace private draft")
            runCurrent()
            val otherIdentity = identity.copy(workspaceId = "another-workspace")
            val current = openModel(create, replace = true, scope = otherIdentity)
            current.edit(existing, "Second workspace draft")
            gate.complete(Unit)
            advanceUntilIdle()
            assertEquals("Second workspace draft", current.entry().text)
            assertEquals(
                "First workspace private draft",
                store.journal().drafts[existing.key]!!.text,
            )
            assertEquals(listOf("Second workspace draft"), service.saves.map { it.second })
        }

    @Test
    fun failedPatchRetainsDirtyIntentAndReopeningSavesLatestText() =
        check { service, store, create ->
            val model = openModel(create)
            service.draftWrite = { _, _ -> throw IOException("lost save response") }
            model.edit(existing, "Retry this exact editable input")
            advanceUntilIdle()
            assertEquals(ComposerSync.Failed, model.sync())
            assertTrue(store.journal().drafts[existing.key]!!.dirty)
            service.draftWrite = { target, text ->
                service.drafts[target] = plainDraftDocument(text)
            }
            model.open(existing)
            advanceUntilIdle()
            assertEquals(
                "Retry this exact editable input",
                service.drafts[ServerDraftTarget(CHAT_PERSONAL)]!!.plainText(),
            )
            assertFalse(store.journal().drafts[existing.key]!!.dirty)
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
            assertTrue(remaining.canSend(target))
            assertEquals(ComposerSync.Saved, remaining.sync(target))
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
        assertEquals(journal, store.journal(identity.copy(sessionId = "another")))
        for (other in
            listOf(
                identity.copy(userId = "user-b"),
                identity.copy(workspaceId = "org-b"),
                identity.copy(apiOrigin = "https://other.example/"),
            )) assertTrue(store.journal(other).entries.isEmpty())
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

@OptIn(ExperimentalCoroutinesApi::class)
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
                attachmentRef(
                        filename = "ready.txt",
                        contentType = "text/plain",
                        size = 2,
                        path = "/artifacts/cc81471c8d954c6397aca8272bedd543.txt",
                    )
                    .restoredAttachment()
            store.persistDraft(existing, "Keep this draft", listOf(oversized, ready))
            val model = create(false, identity)
            model.open(existing)
            advanceUntilIdle()
            model.addAttachments(existing.key, existing.key, emptyList(), replacing = oversized.key)
            assertEquals(listOf(oversized, ready), model.attachments())

            val replacement = Uri.parse("content://test-attachment/replacement.txt")
            shadowOf(store.contentResolver)
                .registerInputStream(replacement, "notes".byteInputStream())
            model.addAttachments(
                existing.key,
                existing.key,
                listOf(replacement),
                replacing = oversized.key,
            )
            assertFalse(model.canSend())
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

    private class StorageGate {
        var holdNextRead = false
        private var resumeRead: (() -> Unit)? = null

        fun resume() = checkNotNull(resumeRead).invoke()

        fun wrap(dispatcher: CoroutineDispatcher) =
            object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    if (holdNextRead) {
                        holdNextRead = false
                        resumeRead = { dispatcher.dispatch(context, block) }
                    } else dispatcher.dispatch(context, block)
                }
            }
    }

    @Test
    fun projectPickerKeepsTheHomeFollowUpTogetherDuringMetadataRead() {
        val gate = StorageGate()
        check(storageDispatcher = gate::wrap) { service, store, create ->
            service.enableAttachments()
            val receipt = service.holdFirstInput()
            val home = ComposerTarget()
            val project = ComposerTarget(projectId = CHAT_PROJECT)
            val model = openModel(create, home)
            editAndSend(model, home, "First")
            val id = service.firstInputs.single().clientThreadId
            val thread = ComposerTarget(id)
            model.edit(home, "With file")
            model.open(project)
            runCurrent()
            val uri = Uri.parse("content://test-attachment/notes.txt")
            shadowOf(store.contentResolver).registerInputStream(uri, "notes".byteInputStream())
            val selection = model.draftInput(model.uiState.value.draftKey(project), project.key)
            gate.holdNextRead = true
            model.addAttachments(selection, listOf(uri))
            try {
                receipt.complete(Unit)
                runCurrent()
                model.acknowledge(id)
                assertEquals("With file", model.entry(project).text)
                assertFalse(model.canSend(project))
                assertTrue(model.entry(thread).text.isEmpty())
            } finally {
                gate.resume()
            }
            val ready = model.uiState.first { it.canSend(project) }
            assertEquals("notes.txt", ready.attachments(project).single().filename)
            assertTrue(ready.attachments(thread).isEmpty())
        }
    }

    @Test
    fun removingAnAttachmentFromHomeKeepsTheRemainingProjectNotesInNewChat() =
        check { service, store, create ->
            service.enableAttachments()
            val receipt = service.holdFirstInput()
            val home = ComposerTarget()
            val project = ComposerTarget(projectId = CHAT_PROJECT)
            val model = openModel(create, project)
            editAndSend(model, project, "First")
            val thread = ComposerTarget(service.firstInputs.single().clientThreadId)
            model.edit(project, "Notes")
            val uri = Uri.parse("content://test-attachment/notes.txt")
            shadowOf(store.contentResolver).registerInputStream(uri, "notes".byteInputStream())
            model.addAttachments(model.uiState.value.draftKey(project), project.key, listOf(uri))
            val ready =
                model.uiState.first { it.attachments(project).singleOrNull()?.reference != null }
            model.open(home)
            runCurrent()
            model.removeAttachment(ready.attachments(home).single().key, home.key)
            receipt.complete(Unit)
            runCurrent()
            assertTrue(model.attachments(home).isEmpty())
            assertEquals("Notes", model.entry(home).text)
            assertTrue(model.entry(thread).text.isEmpty())
        }

    @Test
    fun cancellingAProjectPickerBeforeConfirmationLetsTheHomeFollowUpMove() =
        check { service, _, create ->
            service.enableAttachments()
            val receipt = service.holdFirstInput()
            val home = ComposerTarget()
            val project = ComposerTarget(projectId = CHAT_PROJECT)
            val model = openModel(create, home)
            editAndSend(model, home, "First")
            val thread = ComposerTarget(service.firstInputs.single().clientThreadId)
            model.edit(home, "Still for the first chat")
            model.open(project)
            runCurrent()
            val selection = model.draftInput(model.uiState.value.draftKey(project), project.key)
            model.addAttachments(selection, emptyList())
            receipt.complete(Unit)
            runCurrent()
            assertEquals("Still for the first chat", model.entry(thread).text)
            assertTrue(model.entry(project).text.isEmpty())
        }

    @Test
    fun fileReadFollowsTheFirstMessageAndOnlyBlocksItsOwnDraft() {
        val gate = StorageGate()
        check(storageDispatcher = gate::wrap) { service, store, create ->
            service.enableAttachments()
            val receipt = service.holdFirstInput()
            val model = create(false, identity)
            val target = ComposerTarget(projectId = CHAT_PROJECT)
            model.open(target)
            runCurrent()
            model.edit(target, "First")
            model.send(target)
            runCurrent()
            val id = service.firstInputs.single().clientThreadId
            val thread = ComposerTarget(id)
            model.edit(target, "With file")
            val state = model.uiState.value
            val selection = model.draftInput(state.draftKey(target), target.key)
            val uri = Uri.parse("content://test-attachment/notes.txt")
            shadowOf(store.contentResolver).registerInputStream(uri, "notes".byteInputStream())
            gate.holdNextRead = true
            model.addAttachments(selection, listOf(uri))
            try {
                receipt.complete(Unit)
                runCurrent()
                model.acknowledge(id)
                model.edit(target, "Unrelated")
                assertEquals("With file", model.uiState.value.entry(thread).text)
                assertFalse(model.uiState.value.canSend(thread))
                assertTrue(model.uiState.value.canSend(target))
            } finally {
                gate.resume()
            }
            val ready = model.uiState.first { it.canSend(thread) }
            assertEquals("notes.txt", ready.attachments(thread).single().filename)
            assertTrue(ready.attachments(target).isEmpty())
        }
    }

    @Test
    fun successivePickerResultsKeepTheirOrderWhenMetadataCompletesOutOfOrder() {
        val gate = StorageGate()
        check(storageDispatcher = gate::wrap) { service, store, create ->
            service.enableAttachments()
            val first = Uri.parse("content://test-attachment/first.txt")
            val second = Uri.parse("content://test-attachment/second.txt")
            val resolver = shadowOf(store.contentResolver)
            resolver.registerInputStream(first, "first".byteInputStream())
            resolver.registerInputStream(second, "second".byteInputStream())
            val model = create(false, identity)
            model.open(existing)
            advanceUntilIdle()

            gate.holdNextRead = true
            model.addAttachments(existing.key, existing.key, listOf(first))
            try {
                model.addAttachments(existing.key, existing.key, listOf(second))
                runCurrent()
                assertTrue(model.attachments().isEmpty())
                assertFalse(model.canSend())
            } finally {
                gate.resume()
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
            service.setAttachmentService(
                upload = { _, _ -> error("An unreadable selection cannot upload") },
                save = { _, _, _ -> error("An unreadable selection cannot sync") },
            )
            val model = openModel(create)
            val other = ComposerTarget(threadId = CHAT_PROJECT)
            model.edit(existing, "Include the selected file")
            model.edit(other, "Another draft")
            assertTrue(model.canSend())

            val selection = Uri.parse("content://unavailable-test-document/file.txt")
            shadowOf(store.contentResolver)
                .registerInputStream(
                    selection,
                    object : InputStream() {
                        override fun read(): Int = throw IOException("The file is unreadable")
                    },
                )
            model.addAttachments(existing.key, existing.key, listOf(selection))
            assertFalse(model.canSend())
            assertTrue(model.canSend(other))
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
            assertFalse(model.canSend())
            model.send(existing, null, confirmation)
            assertTrue(service.requests.isEmpty())
            model.edit(existing, "Include the selected file")
            model.send(existing, null, confirmation)
            runCurrent()
            assertEquals("Include the selected file", service.requests.single().prompt)
            assertTrue(model.attachments().isEmpty())
        }

    @Test
    fun removingAnUploadingAttachmentKeepsTheSuccessfulSiblingAndRejectsTheLateResult() =
        check { service, store, create ->
            val ready =
                attachmentRef(
                        id = "12391eff-72d2-4c18-ac1a-acbb18e471c0",
                        filename = "ready.txt",
                        contentType = "text/plain",
                        size = 2,
                        path = "/artifacts/b5e27f6a307e428f8144c897a5b4ef10.txt",
                    )
                    .restoredAttachment()
            val index = "84197d5f-7b0f-47c0-b5eb-50908b868c61"
            val queued = DraftChatAttachment(index, "waiting.txt", "text/plain", 2, staged = true)
            store.attachmentDirectory(identity).apply { mkdirs() }.resolve(index).writeText("ok")
            store.persistDraft(existing, attachments = listOf(ready, queued))
            val started = service.gate()
            val release = service.gate()
            service.setAttachmentService(
                upload = { file, attachment ->
                    assertEquals("ok", file.readText())
                    started.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                    checkNotNull(ready.reference)
                        .copy(
                            id = "fe1f9326-c401-4866-a34f-b065a5fcddef",
                            filename = attachment.filename,
                        )
                },
            )
            val model = create(false, identity)
            model.open(existing)
            started.await()
            assertFalse(model.canSend())
            model.removeAttachment(index)
            release.complete(Unit)
            advanceUntilIdle()
            assertTrue(model.canSend())
            assertEquals(listOf(ready), model.attachments())
            assertEquals(listOf(ready), store.journal().drafts.getValue(existing.key).attachments)
        }

    @Test
    fun attachmentOnlyInputReconcilesWithoutResendingOrShowingItsTransportPrompt() =
        check { service, store, create ->
            val file = attachmentRef()
            val target = ServerDraftTarget(existing.threadId)
            service.drafts[target] = plainDraftDocument("", listOf(file))
            service.write = { throw networkError() }
            val model = openModel(create)
            assertTrue(model.canSend())
            assertEquals(
                file,
                store.journal().drafts.getValue(target.key).attachments.single().reference,
            )

            model.send(existing)
            runCurrent()
            val frozen = service.requests.single()
            assertEquals(false, frozen.hasTextContent)
            assertEquals(AttachmentOnlyPrompt, frozen.prompt)
            assertEquals(listOf(file.part()), frozen.userMessage.parts)
            val pending = model.messages().single()
            assertEquals("", pending.text)
            assertEquals(listOf(file), pending.attachments)
            assertTrue(model.attachments().isEmpty())
            assertNull(store.journal().entries[existing.key]?.pending)

            model.edit(existing, "new draft")
            service.read = { thread, event ->
                assertEquals(frozen.clientEventId, event)
                InputObservation(thread, event, TextDisposition.Queued)
            }
            advance(3_000)
            assertEquals(listOf(frozen), service.requests)
            assertEquals(TextDisposition.Queued, model.messages().single().disposition)
            assertEquals("new draft", model.entry().text)
        }

    @Test
    fun webWhitespaceStaysLocalAndDoesNotAuthorizeSend() = check { service, store, create ->
        val model = openModel(create)
        val whitespace = " \t\n\u00a0\ufeff"
        model.edit(existing, whitespace)
        assertFalse(model.canSend())
        model.send(existing)
        advanceUntilIdle()
        assertTrue(service.requests.isEmpty())
        assertEquals(whitespace, store.journal().drafts[existing.key]!!.text)
        assertEquals("", service.drafts[ServerDraftTarget(CHAT_PERSONAL)]!!.plainText())
    }

    @Test
    fun lostAcceptanceIsReadBackBeforeAnyRetry() = check { service, store, create ->
        val model = openModel(create)
        service.write = { throw networkError() }
        editAndSend(model, existing, "immutable submission")
        val frozen = service.requests.single()
        assertNull(store.journal().entries[existing.key]?.pending)
        model.edit(existing, "next draft")
        service.read = { thread, event ->
            assertEquals(frozen.clientEventId, event)
            InputObservation(thread, event, TextDisposition.Queued)
        }
        advance(2_999)
        assertTrue(model.messages().single().sending)
        advance(1)
        assertEquals(1, service.requests.size)
        assertEquals(TextDisposition.Queued, model.entry().receipt!!.disposition)
        assertEquals("next draft", model.entry().text)
    }

    @Test
    fun unavailableStatusRetriesFrozenRequestsAtTheDesignIntervals() = check { service, _, create ->
        val model = openModel(create)
        service.write = {
            throw httpError(503, retryAfter = 1L.takeIf { service.requests.size == 1 })
        }
        var observations = 0
        service.read = { thread, event ->
            assertEquals(service.requests.first().clientEventId, event)
            if (++observations == 1) throw httpError(429, retryAfter = 7)
            InputObservation(thread, event, null)
        }
        editAndSend(model, existing, "retry original")
        val frozen = service.requests.single()
        // The failed status check uses its own delay without replaying the original send.
        advance(999)
        assertEquals(0, observations)
        advance(1)
        assertEquals(1, observations)
        assertEquals(listOf(frozen), service.requests)
        for ((index, seconds) in listOf(7L, 3L, 3L, 6L, 12L, 24L, 48L, 48L).withIndex()) {
            advance(seconds * 1_000 - 1)
            assertEquals(index + 1, service.requests.size)
            advance(1)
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
                if (service.requests.size == 1) throw httpError(503, retryAfter = 7)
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
            advance(6_999)
            assertEquals(listOf(original), service.requests)
            assertTrue(observations.isEmpty())

            advance(1)
            assertEquals(listOf(original, original), service.requests)
            assertTrue(result.isCompleted)
            assertEquals(TextReceipt(threadId, eventId, TextDisposition.Queued), result.await())
        }

    @Test
    fun expiredDeduplicationWindowOnlyChecksTheOriginalInput() {
        val clock = TestTimeSource()
        check(sendClock = clock) { service, _, create ->
            val model = openModel(create)
            service.write = { throw networkError() }
            var reads = 0
            service.read = { thread, event ->
                reads++
                InputObservation(thread, event, null)
            }
            editAndSend(model, existing, "retained request")
            clock += 30.days
            advance(6_000)
            assertEquals(2, reads)
            assertEquals(1, service.requests.size)
        }
    }

    @Test
    fun definitiveRejectionClearsPendingAndPreservesANewerDraft() = check { service, _, create ->
        val model = openModel(create)
        val response = service.gate()
        service.write = {
            response.await()
            throw httpError(422)
        }
        editAndSend(model, existing, "submitted")
        model.edit(existing, "later edit")
        response.complete(Unit)
        runCurrent()
        assertNull(model.entry().pending)
        assertEquals("later edit", model.entry().text)
        val rejected = model.messages().single()
        assertEquals("submitted", rejected.text)
        assertEquals(TextDisposition.Rejected, rejected.disposition)
        advance(60_000)
        assertEquals(1, service.requests.size)
    }

    @Test
    fun processRestartLoadsTheDraftWithoutReplayingThePendingSend() =
        check { service, store, create ->
            var model = openModel(create)
            service.write = { throw networkError() }
            editAndSend(model, existing, "in-flight")
            model.edit(existing, "newer draft")
            runCurrent()
            assertNull(store.journal().entries[existing.key]?.pending)
            model = openModel(create, replace = true)
            advance(60_000)
            assertEquals(1, service.requests.size)
            assertNull(model.entry().pending)
            assertEquals("newer draft", model.entry().text)
        }

    @Test
    fun anOlderReceiptsHeldReadCannotBlockOrOverwriteTheNextSend() = check { service, _, create ->
        val model = openModel(create)
        editAndSend(model, existing, "first input")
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
        assertTrue(model.canSend())
        model.send(existing)
        runCurrent()
        assertEquals(2, service.requests.size)
        val second = service.requests.last().clientEventId
        assertEquals(second, model.entry().receipt!!.eventId)
        assertEquals(service.requests.map { it.clientEventId }, model.messages().map { it.eventId })
        gate.complete(Unit)
        runCurrent()
        assertEquals(second, model.entry().receipt!!.eventId)
        assertEquals(TextDisposition.Accepted, model.entry().receipt!!.disposition)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatComposerSuggestionModelTest : ChatComposerModelTestFixture() {
    private val cardTarget = ComposerTarget(suggestionId = "card")

    private suspend fun ChatComposerModel.sendPreset(target: ComposerTarget = cardTarget) =
        sendSuggestion(target, null, "Recommendation", "preset") {
            listOf(textDraftPart("Follow the recommendation"))
        }

    @Test
    fun presetRetriesTheFrozenInputAfterCheckingItsStatus() =
        check(wallMillis = { 10_000L }) { service, _, create ->
            val model = create(false, identity)
            val accept = service.write
            val observations = mutableListOf<Pair<String, String>>()
            service.write = { request ->
                if (service.requests.size == 1) throw httpError(503, retryAfter = 7)
                assertEquals(listOf(request.threadId to request.clientEventId), observations)
                accept(request)
            }
            service.read = { thread, event ->
                observations += thread to event
                InputObservation(thread, event, null)
            }

            val result = async { model.sendPreset() }
            runCurrent()
            val original = service.requests.single()
            advance(6_999)
            assertEquals(listOf(original), service.requests)
            assertTrue(observations.isEmpty())

            advance(1)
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
            service.write = { request ->
                service.accepted[checkNotNull(request.clientEventId)] = request
                throw networkError("Response was disconnected")
            }

            val result = async { model.sendPreset() }
            runCurrent()
            val original = service.requests.single()
            advance(3_000)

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
                                cardTarget.key to
                                    ComposerEntry(pending = pending, suggestionOption = "preset"),
                            ),
                    ),
                )
                .await()
            val model = create(false, identity)

            val result = async {
                model.sendSuggestion(cardTarget, null, "Recommendation", "preset") {
                    error("A restored attempt must use its saved input")
                }
            }
            runCurrent()
            assertFalse(result.isCompleted)
            assertTrue(service.requests.isEmpty())

            service.accepted[eventId] = input
            advance(3_000)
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
            service.write = { throw networkError("Response was disconnected") }
            var reads = 0
            service.read = { thread, event ->
                reads++
                InputObservation(thread, event, null)
            }

            val result = async { model.sendPreset() }
            runCurrent()
            val original = service.requests.single()
            now += 30.days.inWholeMilliseconds
            advance(6_000)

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

            val retried = async { model.sendPreset() }
            runCurrent()
            assertFalse(retried.isCompleted)
            val createdId = service.creates.single().clientThreadId
            advance(3_000)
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
                if (++rejectedWrites == 1) throw httpError(422)
                accept(request)
            }

            assertNull(model.sendPreset(rejectedTarget))
            val reusedThreadId = service.creates.single().clientThreadId
            val afterRejection = model.entry(rejectedTarget)
            assertNull(afterRejection.pending)
            assertNull(afterRejection.suggestionOption)
            assertEquals(reusedThreadId, afterRejection.createdThreadId)

            val second = model.sendPreset(rejectedTarget)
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
            service.write = { throw networkError("Response was disconnected") }
            var reads = 0
            service.read = { _, _ ->
                reads++
                throw httpError(404)
            }

            val result = async { model.sendPreset() }
            runCurrent()
            advance(3_000)

            assertTrue(result.isCompleted)
            assertNull(result.await())
            assertEquals(1, reads)
            assertNotNull(model.entry(cardTarget).pending)
            assertEquals("preset", model.entry(cardTarget).suggestionOption)
        }

    @Test
    fun customDirectionSkipDiscardsFailedStagedFileKeepsUploadedSiblingAndRejectsStaleSkip() =
        check(wallMillis = { 10_000L }) { service, store, create ->
            val uploadedId = "12391eff-72d2-4c18-ac1a-acbb18e471c0"
            val failedAttachmentId = "84197d5f-7b0f-47c0-b5eb-50908b868c61"
            val uploadedRef =
                attachmentRef(
                    id = uploadedId,
                    filename = "notes.txt",
                    contentType = "text/plain",
                    size = 5,
                    path = "/artifacts/b5e27f6a307e428f8144c897a5b4ef10.txt",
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
            val directory = store.attachmentDirectory(identity).apply { mkdirs() }
            val uploadedFile = directory.resolve(uploaded.key).apply { writeText("notes") }
            val failedFile = directory.resolve(failedAttachmentId).apply { writeText("fail") }
            store.persistDraft(
                cardTarget,
                "Follow up on notes",
                listOf(uploaded, failed),
                format = 5,
            )

            val model = openModel(create, cardTarget)
            val skip = checkNotNull(model.uiState.value.attachmentSkip(cardTarget))
            assertEquals(listOf(failed), skip.attachments)

            assertNull(
                model.sendSuggestion(
                    cardTarget,
                    CHAT_PERSONAL,
                    "Direction",
                    "custom",
                    skip = null,
                ) {
                    error("Must not build payload when skip confirmation is missing")
                },
            )
            assertNull(
                model.sendSuggestion(
                    cardTarget,
                    CHAT_PERSONAL,
                    "Direction",
                    "custom",
                    skip = skip.copy(targetKey = "suggestion:other"),
                ) {
                    error("Must not build payload when skip confirmation is stale")
                },
            )
            assertNull(
                model.sendSuggestion(cardTarget, null, "Recommendation", "preset", skip = skip) {
                    error("Preset suggestions must not accept attachment skip confirmations")
                },
            )
            assertTrue(service.requests.isEmpty())
            assertEquals(listOf(uploaded, failed), model.attachments(cardTarget))
            assertTrue(failedFile.exists())

            val accept = service.write
            var writes = 0
            service.write = { request ->
                if (++writes == 1) throw httpError(422)
                accept(request)
            }
            val rejected =
                model.sendSuggestion(
                    cardTarget,
                    CHAT_PERSONAL,
                    "Direction",
                    "custom",
                    skip = skip,
                ) { draft ->
                    listOf(textDraftPart(draft.entry(cardTarget).text))
                        .withDraftFiles(draft.attachments(cardTarget).mapNotNull { it.reference })
                }
            advanceUntilIdle()
            withContext(Dispatchers.IO) {
                val deadline = System.nanoTime() + 5_000_000_000L
                while (failedFile.exists() && System.nanoTime() < deadline) Thread.yield()
            }

            assertNull(rejected)
            assertEquals("Follow up on notes", model.entry(cardTarget).text)
            assertEquals(listOf(uploaded), model.attachments(cardTarget))
            assertEquals(listOf(uploaded), store.journal().drafts[cardTarget.key]?.attachments)
            assertNull(model.uiState.value.attachmentSkip(cardTarget))
            assertTrue(uploadedFile.exists())
            assertFalse(failedFile.exists())

            val accepted =
                model.sendSuggestion(
                    cardTarget,
                    CHAT_PERSONAL,
                    "Direction",
                    "custom",
                    skip = null,
                ) { draft ->
                    listOf(textDraftPart(draft.entry(cardTarget).text))
                        .withDraftFiles(draft.attachments(cardTarget).mapNotNull { it.reference })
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

    @Test
    fun presetUpdateRequiredReleasesPendingImmediatelyWhile429Retries() {
        val failures = mutableListOf<Exception>()
        check(wallMillis = { 10_000L }, onFailure = failures::add) { service, _, create ->
            val model = create(false, identity)
            val accept = service.write
            service.write = { throw ApiFailure.UpdateRequired(RequiredUpdate("0.3.0")) }

            assertNull(model.sendPreset())
            assertEquals(1, service.requests.size)
            val createdId = service.creates.single().clientThreadId
            val afterUpdate = model.entry(cardTarget)
            assertNull(afterUpdate.pending)
            assertNull(afterUpdate.suggestionOption)
            assertEquals(createdId, afterUpdate.createdThreadId)
            val failure = failures.single() as ApiFailure.UpdateRequired
            assertEquals("0.3.0", failure.requirement.minimumSupportedVersion)

            val rateLimitedTarget = ComposerTarget(suggestionId = "card-rate-limited")
            var attempts = 0
            service.write = { request ->
                if (++attempts == 1) throw httpError(429, retryAfter = 1)
                accept(request)
            }
            val retried = async { model.sendPreset(rateLimitedTarget) }
            runCurrent()
            assertFalse(retried.isCompleted)
            advance(1_000)
            assertTrue(retried.isCompleted)
            assertEquals(TextDisposition.Accepted, retried.await()?.disposition)
            assertEquals(2, attempts)
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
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
        val model = openModel(create, target)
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
        val model = openModel(create, target)
        model.edit(target, "Use Auto for this draft")
        val selection =
            DraftModelSelection(null, mapOf("gpt-test" to CreateThreadRequestReasoningEffort.HIGH))
        model.editDraftModel(target, selection)
        runCurrent()
        assertEquals(selection, store.journal().newChatModel)

        service.create = { throw httpError(422) }
        model.send(target)
        runCurrent()
        val request = service.creates.single()
        assertEquals(CanonicalOptional.Present(null), request.model)
        assertEquals(CanonicalOptional.Present(null), request.serviceTier)
        assertNull(request.reasoningEffort)
        assertTrue(service.requests.isEmpty())

        assertEquals(selection, store.journal().newChatModel)
        assertEquals("Use Auto for this draft", model.entry(target).text)
    }

    @Test
    fun restoredRejectedDraftKeepsInheritingTheDefault() = check { service, store, create ->
        val target = ComposerTarget()
        val model = openModel(create, target)
        val createThread = service.create
        service.create = { throw httpError(422) }
        editAndSend(model, target, "Use my personal default")
        assertEquals(CanonicalOptional.Absent, service.creates.single().model)
        assertNull(store.journal().newChatModel)
        assertEquals("Use my personal default", model.entry(target).text)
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
        val project = ComposerTarget(projectId = CHAT_PROJECT)
        val personal = ComposerTarget()
        val gate = service.gate()
        service.write = { request ->
            gate.await()
            AcceptedInput(checkNotNull(request.threadId))
        }
        val model = openModel(create, project)
        editAndSend(model, project, "Frozen Project send")
        model.edit(personal, "A different new conversation draft")
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals("A different new conversation draft", model.entry(personal).text)
        assertEquals("", model.entry(ComposerTarget(service.creates.single().clientThreadId)).text)
        assertEquals(
            "A different new conversation draft",
            service.drafts[ServerDraftTarget()]!!.plainText(),
        )
    }

    @Test
    fun firstProjectInputStaysInMemoryAndHandsOffWithoutACreateCall() =
        check { service, store, create ->
            val target = ComposerTarget(projectId = CHAT_PROJECT)
            val first = openModel(create, target)
            val second = create(false, identity)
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
            val preview = second.messages(request.clientThreadId).single()
            assertTrue(preview.sending)
            assertEquals(request.clientEventId, preview.eventId)
            assertNull(store.journal().entries[target.key]?.pending)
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
            assertEquals("Newer input stays editable", second.entry(real).text)
            assertNull(second.entry(real).pending)
            assertEquals(TextDisposition.Accepted, second.entry(real).receipt!!.disposition)
            assertEquals(second.uiState.value.journal, store.journal())
        }

    @Test
    fun interruptedFirstInputRestoresItsOriginalRequestAfterOwnerReplacement() =
        check { service, _, create ->
            val target = ComposerTarget(projectId = CHAT_PROJECT)
            var model = openModel(create, target)
            service.firstWrite = { throw networkError("lost first input response") }
            editAndSend(
                model,
                target,
                "first prompt",
                DraftSendDestination(projectName = "Interview notes"),
            )
            val request = service.firstInputs.single()
            assertEquals(
                "Interview notes",
                (request.destination as SendRequestVariant4DestinationVariant3).name,
            )
            service.firstWrite = { AcceptedInput(it.clientThreadId) }
            model = openModel(create, target, replace = true)
            assertEquals(listOf(request, request), service.firstInputs)
            assertEquals(request.clientThreadId, model.entry(target).createdThreadId)
        }

    @Test
    fun lostFirstInputReceiptIsRecoveredFromTheOriginalStatus() = check { service, store, create ->
        val target = ComposerTarget()
        val model = openModel(create, target)
        service.firstWrite = { throw networkError("lost acceptance") }
        editAndSend(
            model,
            target,
            "Original input",
            DraftSendDestination(projectName = "Interviews"),
        )
        val request = service.firstInputs.single()
        val project = request.destination as SendRequestVariant4DestinationVariant3
        service.read = { thread, event ->
            assertEquals(request.clientThreadId, thread)
            assertEquals(request.clientEventId, event)
            InputObservation(thread, event, TextDisposition.Queued)
        }

        advance(3_000)

        assertEquals(listOf(request), service.firstInputs)
        assertEquals(request.clientThreadId, model.entry(target).createdThreadId)
        val actual = model.entry(ComposerTarget(threadId = request.clientThreadId))
        assertEquals(
            TextReceipt(request.clientThreadId, request.clientEventId, TextDisposition.Queued),
            actual.receipt,
        )
        assertEquals(
            mapOf(project.projectId to NewProjectChild(request.clientThreadId, project.name)),
            store.journal().awaitingProjectChildren,
        )
    }

    @Test
    fun retiredWorkspaceAndStaleChildCannotAcknowledgeAProjectIntent() =
        check { service, store, create ->
            val target = ComposerTarget()
            val original = openModel(create, target)
            editAndSend(
                original,
                target,
                "First message",
                DraftSendDestination(projectName = "Interviews"),
            )
            val request = service.firstInputs.single()
            val project = request.destination as SendRequestVariant4DestinationVariant3
            val child = NewProjectChild(request.clientThreadId, project.name)
            val intent = mapOf(project.projectId to child)
            assertEquals(intent, store.journal().awaitingProjectChildren)

            original.acknowledgeProjectChildren(
                mapOf(project.projectId to child.copy(threadId = CHAT_PERSONAL)),
            )
            assertEquals(intent, store.journal().awaitingProjectChildren)

            val replacementIdentity = identity.copy(workspaceId = "org-b")
            openModel(create, target, replace = true, scope = replacementIdentity)
            original.acknowledgeProjectChildren(intent)
            assertEquals(intent, store.journal().awaitingProjectChildren)
            assertTrue(store.journal(replacementIdentity).awaitingProjectChildren.isEmpty())

            val reopened = openModel(create, target, replace = true)
            reopened.acknowledgeProjectChildren(intent)
            assertTrue(store.journal().awaitingProjectChildren.isEmpty())
        }

    @Test
    fun ambiguousReplayConflictKeepsCheckingTheOriginalFirstInputAutomatically() =
        check { service, _, create ->
            val target = ComposerTarget()
            val model = openModel(create, target)
            service.firstWrite = {
                if (service.firstInputs.size == 1) throw networkError("lost acceptance")
                throw httpError(409, "CONFLICT", retryAfter = 5)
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
            editAndSend(
                model,
                target,
                "Original input",
                DraftSendDestination(projectName = "Interviews"),
            )
            val request = service.firstInputs.single()

            advance(3_000)
            assertEquals(listOf(request, request), service.firstInputs)
            assertTrue(model.messages(request.clientThreadId).single().sending)

            advance(4_999)
            assertEquals(1, checks.size)
            advance(1)
            assertEquals(2, checks.size)
            assertTrue(model.messages(request.clientThreadId).single().sending)

            advance(6_000)
            assertEquals(List(3) { request.clientThreadId to request.clientEventId }, checks)
            assertEquals(listOf(request, request), service.firstInputs)
            val confirmed = model.messages(request.clientThreadId).single()
            assertEquals(request.clientEventId, confirmed.eventId)
            assertFalse(confirmed.sending)
        }

    @Test
    fun lossOfReadAccessStopsFirstSendWithoutRestoringAnUnconfirmedInput() =
        check { service, _, create ->
            val target = ComposerTarget()
            val model = openModel(create, target)
            service.firstWrite = { throw networkError("lost acceptance") }
            editAndSend(model, target, "Original input")
            val request = service.firstInputs.single()
            var checks = 0
            service.read = { thread, event ->
                assertEquals(request.clientThreadId to request.clientEventId, thread to event)
                checks++
                throw httpError(403, "FORBIDDEN")
            }
            model.edit(target, "Newer workspace draft")
            advance(3_000)
            advance(48_000)

            assertEquals("Newer workspace draft", model.entry(target).text)
            assertTrue(model.messages(request.clientThreadId).isEmpty())
            assertEquals(1, checks)
            assertEquals(listOf(request), service.firstInputs)
        }

    @Test
    fun expiredRestoredFirstInputKeepsOnlyReadbackEvenAfterTheClockMovesBack() {
        val submittedAt = 1_800_000_000_000L
        var wallMillis = submittedAt
        check(wallMillis = { wallMillis }) { service, store, create ->
            val target = ComposerTarget(projectId = CHAT_PROJECT)
            var model = openModel(create, target)
            service.firstWrite = { throw networkError("lost acceptance") }
            editAndSend(
                model,
                target,
                "Original input",
                DraftSendDestination(projectName = "Interviews"),
            )
            val request = service.firstInputs.single()
            val checks = mutableListOf<Pair<String, String>>()
            service.read = { thread, event ->
                checks += thread to event
                throw httpError(404, "NOT_FOUND")
            }

            wallMillis += (7.days - 5.minutes).inWholeMilliseconds
            model = openModel(create, target, replace = true)
            assertEquals(listOf(request.clientThreadId to request.clientEventId), checks)
            assertEquals(listOf(request), service.firstInputs)
            assertNull(store.journal().entries[target.key]?.pending)
            val retained = model.entry(target).pending
            assertEquals(request, retained?.firstInput?.request)
            assertEquals("Original input", retained?.firstInput?.draft?.text)
            assertEquals(true, retained?.firstInput?.confirmationOnly)

            model.edit(target, "New draft after replay expires")
            runCurrent()
            wallMillis = submittedAt
            model = openModel(create, target, replace = true)
            assertEquals("New draft after replay expires", model.entry(target).text)
            assertFalse(model.canSend(target))
            advance(2_999)
            assertTrue(model.messages(request.clientThreadId).single().sending)
            assertEquals(2, checks.size)
            advance(1)
            assertEquals(List(3) { request.clientThreadId to request.clientEventId }, checks)
            assertEquals(listOf(request), service.firstInputs)

            service.read = { thread, event ->
                assertEquals(request.clientThreadId to request.clientEventId, thread to event)
                InputObservation(thread, event, TextDisposition.Queued)
            }
            assertNotNull(model.entry(target).pending)
            val conversation = ComposerTarget(threadId = request.clientThreadId)
            service.drafts[ServerDraftTarget(request.clientThreadId)] =
                plainDraftDocument("Already edited in the accepted chat")
            model.open(conversation)
            runCurrent()

            advance(3_000)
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
            assertEquals("New draft after replay expires", model.entry(target).text)
        }
    }

    @Test
    fun conflictOnTheFirstAttemptRestoresTheNamedProjectAndItsDraft() =
        check { service, store, create ->
            val target = ComposerTarget()
            val file = attachmentRef(filename = "interviews.md")
            service.enableAttachments()
            service.drafts[ServerDraftTarget()] = plainDraftDocument("Original input", listOf(file))
            val model = openModel(create, target)
            val destination = DraftSendDestination(projectName = "Interviews")
            model.selectDestination(target, destination)
            service.firstWrite = { throw httpError(409, "CONFLICT") }
            model.send(target)
            runCurrent()

            val state = model.uiState.value
            assertEquals(destination, state.entry(target).sendDestination)
            assertEquals("Original input", state.entry(target).text)
            assertEquals(file, state.attachments(target).single().reference)
            assertNull(state.entry(target).pending)
            assertTrue(state.canSend(target))
            assertTrue(store.journal().awaitingProjectChildren.isEmpty())
        }

    @Test
    fun rejectedDestinationKeepsTheDraftAndRequiresASelectionBeforeRetry() =
        check { service, _, create ->
            val target = ComposerTarget(projectId = CHAT_PROJECT)
            val model = openModel(create, target)
            service.firstWrite = { throw httpError(404, "PROJECT_DESTINATION_UNAVAILABLE") }
            editAndSend(model, target, "Keep this draft")
            assertEquals("Keep this draft", model.entry(target).text)
            assertFalse(model.canSend(target))
            model.selectDestination(target, DraftSendDestination())
            assertTrue(model.canSend(target))
        }

    @Test
    fun projectOrderConflictRetriesTheSameFirstInputAfterCheckingItsStatus() =
        check { service, _, create ->
            val target = ComposerTarget()
            val model = openModel(create, target)
            service.firstWrite = { throw httpError(409, "PROJECT_ORDER_CHANGED") }
            editAndSend(
                model,
                target,
                "Keep the original input",
                DraftSendDestination(projectName = "Interviews"),
            )
            val request = service.firstInputs.single()
            val checks = mutableListOf<Pair<String, String>>()
            service.read = { thread, event ->
                checks += thread to event
                throw httpError(404, "NOT_FOUND")
            }
            service.firstWrite = { AcceptedInput(it.clientThreadId) }
            advance(3_001)
            assertEquals(listOf(request.clientThreadId to request.clientEventId), checks)
            assertEquals(listOf(request, request), service.firstInputs)
            assertEquals(request.clientThreadId, model.entry(target).createdThreadId)
        }

    @Test
    fun workspaceDraftCannotStartAnotherFirstInputUntilTheCurrentOneSettles() =
        check { service, store, create ->
            val a = ComposerTarget(projectId = CHAT_PROJECT)
            val b = ComposerTarget()
            val first = service.gate()
            val second = service.gate()
            service.write = { request ->
                if (service.creates.first().clientThreadId == request.threadId) first.await()
                else second.await()
                AcceptedInput(checkNotNull(request.threadId))
            }
            val model = openModel(create, a)
            editAndSend(model, a, "Project input")
            model.open(b)
            runCurrent()
            editAndSend(model, b, "Personal input")
            assertEquals(1, service.firstInputs.size)
            val aId = service.firstInputs.single().clientThreadId
            first.complete(Unit)
            runCurrent()
            assertEquals(aId, model.entry(a).createdThreadId)
            model.send(b)
            runCurrent()
            val bId = service.firstInputs.last().clientThreadId
            second.complete(Unit)
            runCurrent()
            assertEquals(bId, model.entry(b).createdThreadId)
            assertEquals(bId, store.journal().entries[b.key]!!.createdThreadId)
            model.edit(b, "Typed while navigation catches up")
            runCurrent()
            assertEquals("Typed while navigation catches up", model.entry(ComposerTarget(bId)).text)
            model.acknowledge(checkNotNull(bId))
            runCurrent()
            assertNull(model.entry(b).createdThreadId)
            assertEquals(aId, model.entry(a).createdThreadId)
        }
}
