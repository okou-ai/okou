@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.*
import ai.okou.android.api.generated.CreateThreadRequestReasoningEffort as ReasoningEffort
import ai.okou.android.api.generated.SendRequestVariant4DestinationVariant2 as ProjectDest
import ai.okou.android.api.generated.SendRequestVariant4DestinationVariant3 as NewProjectDest
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ComposerEntry as Entry
import ai.okou.android.chat.ComposerInlineMention as Mention
import ai.okou.android.chat.ComposerPrefillResult as PrefillResult
import ai.okou.android.chat.TextDisposition as Disposition
import android.app.Application
import android.content.*
import android.content.pm.ProviderInfo
import android.database.*
import android.net.Uri
import androidx.lifecycle.*
import androidx.test.core.app.ApplicationProvider
import java.io.*
import java.net.ConnectException
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowContentResolver

private val homeTarget = ComposerTarget()
private val projectTarget = ComposerTarget(projectId = CHAT_PROJECT)
private val workspaceDraft = ServerDraftTarget()
private val existingRemote = ServerDraftTarget(CHAT_PERSONAL)
private val cardTarget = ComposerTarget(suggestionId = "card")

private val SendRequestVariant4.eventKey
    get() = clientThreadId to clientEventId

private fun TestScope.assertAtBoundary(ms: Long, before: Int, after: Int, count: () -> Int) {
    advanceAndRun(ms - 1)
    assertEquals(before, count())
    advanceAndRun(1)
    assertEquals(after, count())
}

private fun draftAttachment(
    key: String,
    filename: String,
    size: Long = 0,
    staged: Boolean = false,
    reference: ChatAttachmentReference? = null,
    failure: AttachmentFailure? = null,
) = DraftChatAttachment(key, filename, "text/plain", size, staged, reference, failure)

private fun textAttachmentRef(
    filename: String = "ready.txt",
    id: String = "12391eff-72d2-4c18-ac1a-acbb18e471c0",
    size: Long = 2,
    path: String = "/artifacts/b5e27f6a307e428f8144c897a5b4ef10.txt",
) = ChatAttachmentReference(id, filename, "text/plain", size, path)

private fun ComposerJournalStore.stageFile(
    identity: WorkspaceIdentity,
    key: String,
    content: String,
) = attachmentDirectory(identity).apply { mkdirs() }.resolve(key).apply { writeText(content) }

private fun ChatComposerModel.draftInputFor(target: ComposerTarget) =
    draftInput(uiState.value.draftKey(target), target.key)

private suspend fun ChatComposerModel.sendCustom(
    target: ComposerTarget = cardTarget,
    threadId: String = CHAT_PERSONAL,
    skip: AttachmentSkip? = null,
    parts: (ComposerState) -> List<JsonObject> = { draft ->
        listOf(textDraftPart(draft.entry(target).text))
            .withDraftFiles(draft.attachments(target).mapNotNull { it.reference })
    },
) = sendSuggestion(target, threadId, "Direction", "custom", skip = skip, parts = parts)

private suspend fun ChatComposerModel.sendPreset(target: ComposerTarget = cardTarget) =
    sendSuggestion(target, null, "Recommendation", "preset") {
        listOf(textDraftPart("Follow the recommendation"))
    }

internal fun ComposerJournalStore.registerAttachment(
    name: String,
    content: String = "notes",
    authority: String = "test-attachment",
): Uri = registerAttachment(name, content.byteInputStream(), authority)

internal fun ComposerJournalStore.registerAttachment(
    name: String,
    stream: InputStream,
    authority: String = "test-attachment",
): Uri =
    Uri.parse("content://$authority/$name").also {
        shadowOf(contentResolver).registerInputStream(it, stream)
    }

internal abstract class ChatComposerModelTestFixture : AppFilesFixture() {
    protected val app: Application
        get() = ApplicationProvider.getApplicationContext()

    protected val identity =
        WorkspaceIdentity("https://api.example/", "user-a", "session-a", "org-a")
    protected val existing = ComposerTarget(threadId = CHAT_PERSONAL)
    protected val foreground = MutableStateFlow(true)

    protected fun forwardedChatSource() =
        parseJsonObject(
            """{"type":"chat_thread","threadId":"$CHAT_PERSONAL","runId":"$CHAT_EVENT","titleSnapshot":"Original"}""",
        )

    protected fun registerStubProvider(authority: String, provider: ContentProvider) {
        provider.attachInfo(app, ProviderInfo().apply { this.authority = authority })
        ShadowContentResolver.registerProviderInternal(authority, provider)
    }

    // Simulate an immediate picker result through the same draft binding as the system picker.
    protected fun ChatComposerModel.addAttachments(
        draftKey: String,
        source: String,
        uris: List<Uri>,
        replacing: String? = null,
    ) = addAttachments(draftInput(draftKey, source), uris, replacing)

    protected class StorageGate {
        private var holdNextRead = false
        private var resumeRead: (() -> Unit)? = null

        fun holdingNextRead(start: () -> Unit, duringHold: () -> Unit) {
            holdNextRead = true
            start()
            try {
                duringHold()
            } finally {
                checkNotNull(resumeRead).invoke()
            }
        }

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

    protected class Service : ChatComposerService {
        override suspend fun projectSkills(
            projectId: String,
        ): ai.okou.android.api.generated.ProjectSkills = error("No project skills in this fixture")

        override var attachmentService: ChatAttachmentService? = null
        val requests = mutableListOf<SendRequestVariant1>()
        val creates = mutableListOf<CreateThreadRequest>()
        val observations = mutableListOf<Pair<String, String>>()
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
        private val acceptWrite: suspend (SendRequestVariant1) -> AcceptedInput = { request ->
            accepted[checkNotNull(request.clientEventId)] = request
            AcceptedInput(checkNotNull(request.threadId))
        }
        var write: suspend (SendRequestVariant1) -> AcceptedInput = acceptWrite
        var read: suspend (String, String) -> InputObservation = { thread, event ->
            InputObservation(thread, event, if (event in accepted) Disposition.Queued else null)
        }

        override suspend fun newChatReady(): Boolean {
            readinessFailure?.let { throw it }
            return true
        }

        override suspend fun composerDraft(target: ServerDraftTarget) = draftRead(target)

        var draftCommit: suspend (ServerDraftTarget, JsonObject) -> DraftReceipt = { _, _ ->
            error("Unexpected realtime draft commit")
        }

        override suspend fun commitDraft(target: ServerDraftTarget, document: JsonObject) =
            draftCommit(target, document)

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
                    is ProjectDest -> destination.projectId
                    is NewProjectDest -> destination.projectId
                    else -> null
                }
            val createThreadRequest =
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
                            ReasoningEffort.valueOf(it.name)
                        },
                )
            createThread(createThreadRequest)
            val sendRequestVariant1 =
                SendRequestVariant1(
                    prompt = request.prompt,
                    threadId = request.clientThreadId,
                    clientEventId = request.clientEventId,
                    userMessage = request.userMessage,
                    hasTextContent = request.hasTextContent,
                )
            sendInput(sendRequestVariant1)
        }

        override suspend fun observeInput(threadId: String, eventId: String): InputObservation {
            observations += threadId to eventId
            return read(threadId, eventId)
        }

        fun failFirstWrite(
            error: (SendRequestVariant1) -> Exception,
            beforeRetry: (SendRequestVariant1) -> Unit = {},
        ) {
            var attempts = 0
            write = { request ->
                if (++attempts == 1) throw error(request)
                beforeRetry(request)
                acceptWrite(request)
            }
        }

        fun enableAttachments(beforeUpload: (DraftChatAttachment) -> Unit = {}): Unit =
            setAttachmentService({ file, attachment ->
                beforeUpload(attachment)
                ChatAttachmentReference(
                    attachment.key,
                    attachment.filename,
                    attachment.contentType,
                    file.length(),
                    "/artifacts/${attachment.key.replace("-", "")}.txt",
                )
            })

        fun setAttachmentService(
            upload: suspend (File, DraftChatAttachment) -> ChatAttachmentReference,
            save: suspend (ServerDraftTarget, String, List<ChatAttachmentReference>) -> Unit =
                { target, text, attachments ->
                    drafts[target] = plainDraftDocument(text, attachments)
                },
        ) {
            attachmentService = stubAttachmentService(upload, save)
        }

        fun draftText(target: ServerDraftTarget = ServerDraftTarget(CHAT_PERSONAL)) =
            drafts.getValue(target).plainText()

        fun gate() = CompletableDeferred<Unit>().also { gates += it }

        fun holdWrite(result: (SendRequestVariant1) -> AcceptedInput): CompletableDeferred<Unit> {
            val receipt = gate()
            write = {
                receipt.await()
                result(it)
            }
            return receipt
        }

        fun holdFirstInput(
            result: (SendRequestVariant4) -> AcceptedInput = { AcceptedInput(it.clientThreadId) },
        ): CompletableDeferred<Unit> {
            val receipt = gate()
            firstWrite = {
                receipt.await()
                result(it)
            }
            return receipt
        }
    }

    protected fun check(
        blockedDisk: Boolean = false,
        sendClock: TimeSource? = null,
        storageDispatcher: (CoroutineDispatcher) -> CoroutineDispatcher = { it },
        wallMillis: () -> Long = System::currentTimeMillis,
        authorized: () -> Boolean = { true },
        onFailure: (Exception) -> Unit = {},
        sendActions: ComposerSendActions? = null,
        action:
            suspend TestScope.(
                Service,
                ComposerJournalStore,
                (Boolean, WorkspaceIdentity) -> ChatComposerModel,
            ) -> Unit,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scopeJobs = mutableListOf<Job>()
        withTestMain(dispatcher) {
            val service = Service()
            val store =
                ComposerJournalStore(
                    ApplicationProvider.getApplicationContext(),
                    if (blockedDisk) temporary.newFile() else temporary.newFolder(),
                    storageDispatcher(dispatcher),
                    sendClock ?: testScheduler.timeSource,
                    wallMillis,
                )
            val owners = mutableListOf<ViewModelStore>()
            fun model(replace: Boolean, scope: WorkspaceIdentity): ChatComposerModel {
                if (replace) owners.lastOrNull()?.clear()
                val owner = ViewModelStore().also { owners += it }
                return owner
                    .testModel {
                        ChatComposerModel(
                            service,
                            store,
                            scope,
                            authorized,
                            onFailure,
                            {},
                            sendActions = sendActions,
                            foreground = foreground,
                        )
                    }
                    .also { it.viewModelScope.coroutineContext[Job]?.let(scopeJobs::add) }
            }
            try {
                action(service, store, ::model)
            } finally {
                try {
                    try {
                        owners.forEach { it.clear() }
                    } finally {
                        try {
                            service.gates.forEach { it.complete(Unit) }
                        } finally {
                            drainScopeJobs(scopeJobs)
                        }
                    }
                } finally {
                    withContext(NonCancellable) { store.close() }
                }
            }
        }
    }

    protected fun checkOpened(
        target: ComposerTarget = existing,
        sendClock: TimeSource? = null,
        action: suspend TestScope.(Service, ComposerJournalStore, ChatComposerModel) -> Unit,
    ) =
        check(sendClock = sendClock) { service, store, create ->
            action(service, store, openModel(create, target))
        }

    protected fun TestScope.openModel(
        create: (Boolean, WorkspaceIdentity) -> ChatComposerModel,
        target: ComposerTarget = existing,
        replace: Boolean = false,
        scope: WorkspaceIdentity = identity,
        settle: Boolean = false,
    ) =
        create(replace, scope).also {
            it.open(target)
            if (settle) advanceUntilIdle() else runCurrent()
        }

    protected fun TestScope.openIdle(
        create: (Boolean, WorkspaceIdentity) -> ChatComposerModel,
        target: ComposerTarget = existing,
        replace: Boolean = false,
        text: String? = null,
    ) =
        openModel(create, target, replace, settle = true).also {
            if (text != null) it.edit(target, text)
        }

    protected fun TestScope.editAndSend(
        model: ChatComposerModel,
        target: ComposerTarget,
        text: String,
        destination: DraftSendDestination? = null,
    ) {
        model.edit(target, text)
        if (destination != null) model.selectDestination(target, destination)
        runStep { model.send(target) }
    }

    protected fun checkStagedUpload(
        uri: Uri,
        bytes: ByteArray,
        sharedText: String? = null,
        stage: (ChatComposerModel, Uri) -> Unit,
    ) = check { service, store, _ ->
        val uploaded = mutableListOf<String>()
        service.enableAttachments { uploaded += it.filename }
        shadowOf(store.contentResolver).registerInputStream(uri, bytes.inputStream())

        val preparingOwner = ViewModelStore()
        val readyOwner = ViewModelStore()
        val target = ComposerTarget()
        fun savedText() = service.drafts[ServerDraftTarget()]?.editableContent()?.text
        try {
            val preparing = createComposer(preparingOwner, null, store)
            stage(preparing, uri)
            val state =
                preparing.uiState.first { it.attachments(target).singleOrNull()?.staged == true }
            if (sharedText != null) assertEquals(sharedText, state.entry(target).text)
            val staged = state.attachments(target).single()
            assertEquals(uri.lastPathSegment, staged.filename)
            if (sharedText == null) assertEquals("image/png", staged.contentType)
            assertAllNull(staged.reference, staged.failure)
            assertTrue(preparing.attachmentFile(staged.key).isFile)
            assertTrue(uploaded.isEmpty())

            val ready = createComposer(readyOwner, service, store)
            ready.open(target)
            val finished =
                ready.uiState
                    .first {
                        it.attachments(target).singleOrNull()?.reference != null &&
                            (sharedText == null || savedText() == sharedText)
                    }
                    .attachments(target)
                    .single()
            advanceUntilIdle()
            assertNotNull(finished.reference)
            assertNull(finished.failure)
            assertEquals(listOf(uri.lastPathSegment), uploaded)
            if (sharedText != null) assertEquals(sharedText, savedText())
        } finally {
            readyOwner.clear()
            preparingOwner.clear()
        }
    }

    protected fun createComposer(
        owner: ViewModelStore,
        service: ChatComposerService?,
        store: ComposerJournalStore,
        authorized: () -> Boolean = { true },
    ): ChatComposerModel = owner.testModel {
        ChatComposerModel(service, store, identity, authorized, {}, {})
    }

    protected fun networkError(message: String = "lost response") =
        ApiFailure.Network(IOException(message))

    protected fun attachmentRef(
        id: String = "926dfbef-07ff-4e5d-9a76-89dd56f0f361",
        filename: String = "release.md",
    ) =
        ChatAttachmentReference(
            id,
            filename,
            "text/markdown",
            81,
            "/artifacts/cc81471c8d954c6397aca8272bedd543.md",
        )

    protected suspend fun ComposerJournalStore.persistDraft(
        target: ComposerTarget,
        text: String = "",
        attachments: List<DraftChatAttachment> = emptyList(),
        format: Int = 3,
    ) {
        val composerJournal =
            ComposerJournal(
                format,
                drafts =
                    mapOf(
                        target.key to
                            EditableComposerDraft(text, dirty = true, attachments = attachments),
                    ),
            )
        persist(identity, composerJournal).await()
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

internal class ChatComposerModelTest : ChatComposerModelTestFixture() {
    @Test
    fun refreshedCopiesOfTheSameFileStayIndependentlyRemovable() = check { service, store, create ->
        service.enableAttachments()
        val file = attachmentRef()
        service.drafts[existingRemote] = plainDraftDocument("Compare copies", listOf(file))
        val model = openModel(create)
        val original = model.attachments().single()

        service.drafts[existingRemote] = plainDraftDocument("Compare copies", listOf(file, file))
        runStep { model.open(existing) }
        val refreshed = model.attachments()
        assertEquals(listOf(file, file), refreshed.map { it.reference })
        assertEquals(original.key, refreshed.first().key)

        settleAfter { model.removeAttachment(original.key) }
        val expected = listOf(refreshed.last())
        assertEquals(expected, model.attachments())
        assertEquals(expected, store.journal().drafts.getValue(existingRemote.key).attachments)
        val expectedValue = plainDraftDocument("Compare copies", listOf(file))
        assertEquals(expectedValue, service.drafts[existingRemote])
    }

    @Test
    fun heldHydrationKeepsEditsAndDebouncesTheCanonicalFullValue() =
        check { service, store, create ->
            val gate = service.gate()
            service.draftRead = {
                gate.await()
                plainDraftDocument("Web draft")
            }
            val model = openModel(create)
            assertEquals(ComposerSync.Loading, model.sync())
            val local = "本地新输入 👋\n**verbatim**"
            runStep { model.edit(existing, local) }
            assertEquals(local, store.journal().drafts[existingRemote.key]!!.text)
            runStep { gate.complete(Unit) }
            assertEquals(local, model.entry().text)
            advanceTimeBy(250)
            runStep { model.edit(existing, "Latest input restarts the debounce") }
            advanceTimeBy(499)
            assertTrue(service.saves.isEmpty())
            advanceAndRun(1)
            assertEquals("Latest input restarts the debounce", service.draftText())
            assertFalse(store.journal().drafts[existingRemote.key]!!.dirty)
        }

    @Test
    fun computerPrefillPreservesTheProjectAndDraftAndSendsOnlyOnRequest() =
        check { service, store, create ->
            val target = ComposerMentionTarget.Computer(CHAT_PERSONAL, "Mac")
            val other = ComposerMentionTarget.Project(CHAT_PROJECT, "Notes")
            val file = attachmentRef()
            service.enableAttachments()
            service.drafts[workspaceDraft] =
                plainDraftDocument(
                    "Review @Notes",
                    listOf(file),
                    mentions = listOf(Mention(7, 13, other)),
                )
            val model = openModel(create, projectTarget)
            val actual = model.prefillComputer(CHAT_PERSONAL, "Mac", CHAT_PROJECT)
            assertEquals(PrefillResult.Ready, actual)
            advanceUntilIdle()
            val content = checkNotNull(service.drafts[workspaceDraft]?.editableContent())
            assertEquals("@Mac Review @Notes", content.text)
            assertEquals(listOf(Mention(0, 4, target), Mention(12, 18, other)), content.mentions)
            assertEquals(listOf(file), content.attachments)
            val expected = content.mentions
            assertEquals(expected, store.journal().drafts.getValue(workspaceDraft.key).mentions)
            assertTrue(service.firstInputs.isEmpty())
            val actualPrefillComputer = model.prefillComputer(CHAT_PERSONAL, "Mac", CHAT_PROJECT)
            assertEquals(PrefillResult.Ready, actualPrefillComputer)
            assertEquals(content.text, model.entry(projectTarget).text)
            settleAfter { model.send(projectTarget) }
            val sent = service.firstInputs.single()
            assertEquals(CHAT_PROJECT, (sent.destination as ProjectDest).projectId)
            val parts = composerMessageParts(content.text, content.mentions, content.attachments)
            assertEquals(wireMessage(parts), sent.userMessage)
        }

    @Test
    fun newerEditsAndClearWaitForOlderPatchWithoutLosingTheirIntent() =
        checkOpened { service, _, model ->
            val gate = service.gate()
            service.draftWrite = { target, text ->
                if (text == "older") gate.await()
                service.drafts[target] = plainDraftDocument(text)
            }
            model.edit(existing, "older")
            advanceAndRun(500)
            model.edit(existing, "newer")
            model.edit(existing, "")
            runStep { gate.complete(Unit) }
            assertEquals("", model.entry().text)
            assertEquals("", service.draftText())
            assertEquals(listOf("older", ""), service.saves.map { it.second })
        }

    @Test
    fun rejectedComputerChatKeepsTheBoundReferenceAndUnboundTextDistinct() =
        checkOpened(homeTarget) { service, _, model ->
            settleAfter { model.edit(homeTarget, "@Mac is a label") }
            assertEquals(PrefillResult.Ready, model.prefillComputer(CHAT_PERSONAL, "Mac", null))
            advanceUntilIdle()
            service.firstWrite = { throw httpError(409, "CONFLICT") }
            runStep { model.send(homeTarget) }
            assertNull(model.entry(homeTarget).pending)
            assertEquals("@Mac @Mac is a label", model.entry(homeTarget).text)
            val bound = ComposerMentionTarget.Computer(CHAT_PERSONAL, "Mac")
            assertEquals(listOf(Mention(0, 4, bound)), model.uiState.value.mentions(homeTarget))
        }

    @Test
    fun workflowPrefillWaitsForTheQueuedReadAndRequiresAReadyWorkspace() =
        check { service, _, create ->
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
            val model = openModel(create, homeTarget)
            val prefill = async { model.prefillNew("/release-review ") }
            runCurrent()
            runStep { initial.complete(Unit) }
            assertFalse(prefill.isCompleted)

            runStep { refresh.complete(Unit) }
            assertEquals(PrefillResult.Ready, prefill.await())
            assertEquals("/release-review Current draft", model.entry(homeTarget).text)
            advanceAndRun(500)

            service.readinessFailure = networkError("Could not check workspace readiness")
            val failed = async { model.prefillNew("/another-workflow ") }
            runCurrent()
            assertEquals(PrefillResult.NetworkFailed, failed.await())
            assertEquals("/release-review Current draft", model.entry(homeTarget).text)
        }

    @Test
    fun failedAndRichReadsNeverPublishEmptyOrPartialDrafts() = check { service, store, create ->
        service.draftRead = { throw IOException("offline") }
        val model = openModel(create)
        runStep { model.edit(existing, "Durable local candidate") }
        assertEquals(ComposerSync.Failed, model.sync())
        assertTrue(service.saves.isEmpty())
        assertTrue(store.journal().drafts[existing.key]!!.dirty)
        service.draftRead = {
            Json.parseToJsonElement(
                """{"draftUserMessage":{"version":1,"parts":[{"type":"text","text":"Web rich","marks":["bold"]}]},"draftAttachments":null}""",
            ) as JsonObject
        }
        runStep { model.open(existing) }
        assertEquals(ComposerSync.Unsupported, model.sync())
        assertTrue(service.saves.isEmpty())
        assertEquals("Durable local candidate", model.entry().text)
        service.draftRead = { plainDraftDocument("") }
        settleAfter { model.open(existing) }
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
            assertAtBoundary(3_000, 1, 2) { reads }
            advanceAndRun(3_000)
            assertEquals(3, reads)
            assertEquals("Saved draft", model.entry().text)

            service.draftWrite = { target, text ->
                when (text) {
                    "First edit" -> throw ApiFailure.Network(ConnectException())
                    "Throttled edit" -> throw httpError(429, retryAfter = 10)
                    else -> service.drafts[target] = plainDraftDocument(text)
                }
            }
            val edits = listOf("First edit", "Throttled edit", "Newer edit")
            for ((index, text) in edits.withIndex()) {
                model.edit(existing, text)
                advanceAndRun(500)
                assertEquals(edits.take(index + 1), service.saves.map { it.second })
            }
            assertEquals("Newer edit", service.draftText())
            assertEquals(ComposerSync.Saved, model.sync())
        }

    @Test
    fun myOkouAndProjectsShareOneWorkspaceDraftButKeepCreateContext() =
        check { service, _, create ->
            service.drafts[workspaceDraft] = plainDraftDocument("From Web")
            val model = openModel(create, homeTarget)
            assertEquals("From Web", model.entry(projectTarget).text)
            model.edit(projectTarget, "Same shared draft")
            assertEquals("Same shared draft", model.entry(homeTarget).text)
            settleAfter { model.send(projectTarget) }
            assertEquals(CHAT_PROJECT, service.creates.single().projectId)
            assertEquals("Same shared draft", service.requests.single().prompt)
            assertEquals("", service.draftText(workspaceDraft))
        }

    @Test
    fun legacyDraftRestoresOnlyIntoItsOwnEmptyComposerAndYieldsToCanonicalDraft() {
        check { service, store, create ->
            val a = ComposerTarget(projectId = "a")
            val b = ComposerTarget(projectId = "b")
            val entries = mapOf(a.key to Entry(text = "A"), b.key to Entry(text = "B"))
            store.persist(identity, ComposerJournal(entries = entries)).await()
            val model = openModel(create, a, settle = true)
            assertEquals("A", model.entry(b).text)
            assertEquals(listOf("B"), store.journal().legacyDrafts.values.toList())
            settleAfter { model.open(b) }
            assertEquals("A", model.entry(b).text)
            assertEquals("B", store.journal().legacyDrafts.getValue(b.key))
            assertTrue(service.requests.isEmpty())
        }
        check { service, store, create ->
            service.drafts[existingRemote] = plainDraftDocument("Current Web draft")
            val old = ComposerJournal(entries = mapOf(existing.key to Entry(text = "Old")))
            store.persist(identity, old).await()
            assertEquals("Current Web draft", openModel(create, settle = true).entry().text)
            assertEquals("Old", store.journal().legacyDrafts.getValue(existing.key))
            assertTrue(service.saves.isEmpty())
        }
    }

    @Test
    fun canonicalDraftWritesUseTheServerDelayAndStopAfterTwoRetries() =
        checkOpened { service, _, model ->
            service.draftWrite = { _, _ -> throw httpError(503, retryAfter = 1) }
            model.edit(existing, "Keep this draft")
            advanceAndRun(500)
            assertEquals(1, service.saves.size)
            repeat(2) { n -> assertAtBoundary(1_000, 1 + n, 2 + n) { service.saves.size } }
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
            runStep { old.edit(existing, "First workspace private draft") }
            val otherScope = identity.copy(workspaceId = "another-workspace")
            val current = openModel(create, replace = true, scope = otherScope)
            current.edit(existing, "Second workspace draft")
            settleAfter { gate.complete(Unit) }
            assertEquals("Second workspace draft", current.entry().text)
            val savedDraft = store.journal().drafts[existing.key]!!.text
            assertEquals("First workspace private draft", savedDraft)
            assertEquals(listOf("Second workspace draft"), service.saves.map { it.second })
        }

    @Test
    fun failedPatchRetainsDirtyIntentAndReopeningSavesLatestText() =
        checkOpened { service, store, model ->
            service.draftWrite = { _, _ -> throw IOException("lost save response") }
            settleAfter { model.edit(existing, "Retry this exact editable input") }
            assertEquals(ComposerSync.Failed, model.sync())
            assertTrue(store.journal().drafts[existing.key]!!.dirty)
            service.draftWrite = { t, text -> service.drafts[t] = plainDraftDocument(text) }
            settleAfter { model.open(existing) }
            assertEquals("Retry this exact editable input", service.draftText())
            assertFalse(store.journal().drafts[existing.key]!!.dirty)
            assertTrue(service.requests.isEmpty())
        }

    @Test
    fun remainingControllerKeepsWorkspaceDraftAndSavesAfterTheReaderRetires() =
        check { service, _, create ->
            val remaining = create(false, identity)
            val retiring = create(false, identity)
            retiring.open(homeTarget)
            runStep { remaining.open(homeTarget) }
            assertEquals(ComposerContext.Ready, remaining.uiState.value.context)
            val shared = "Shared input survives its fetching window"
            runStep { retiring.edit(homeTarget, shared) }
            val _ = create(true, identity)
            advanceUntilIdle()
            assertEquals(ComposerContext.Ready, remaining.uiState.value.context)
            assertTrue(remaining.canSend(homeTarget))
            assertEquals(ComposerSync.Saved, remaining.sync(homeTarget))
            assertEquals(shared, service.draftText(workspaceDraft))
        }

    private fun checkAt10s(
        onFailure: (Exception) -> Unit = {},
        action: suspend TestScope.(Service, ComposerJournalStore, ChatComposerModel) -> Unit,
    ) =
        check(wallMillis = { 10_000L }, onFailure = onFailure) { service, store, create ->
            action(service, store, create(false, identity))
        }

    @Test
    fun presetRetriesAfterCheckingStatusAndUsesReadReceiptOnLostResponse() {
        checkAt10s { service, _, model ->
            service.failFirstWrite({ httpError(503, retryAfter = 7) }) {
                assertEquals(listOf(it.threadId to it.clientEventId), service.observations)
            }
            val result = async { model.sendPreset() }
            runCurrent()
            val original = service.requests.single()
            advanceAndRun(6_999)
            assertEquals(listOf(original), service.requests)
            assertTrue(service.observations.isEmpty())
            advanceAndRun(1)
            assertTrue(result.isCompleted)
            assertEquals(Disposition.Accepted, result.await()?.disposition)
            assertEquals(listOf(original, original), service.requests)
            assertEquals(1, service.creates.size)
            assertEquals(listOf(original), service.accepted.values.toList())
        }
        checkAt10s { service, _, model ->
            service.write = { request ->
                service.accepted[checkNotNull(request.clientEventId)] = request
                throw networkError("Response was disconnected")
            }
            val result = async { model.sendPreset() }
            runCurrent()
            val original = service.requests.single()
            advanceAndRun(3_000)
            assertTrue(result.isCompleted)
            val receipt =
                TextReceipt(
                    checkNotNull(original.threadId),
                    checkNotNull(original.clientEventId),
                    Disposition.Queued,
                )
            assertEquals(receipt, result.await())
            assertEquals(listOf(original), service.requests)
            assertEquals(1, service.creates.size)
        }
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
            val entry = Entry(pending = pending, suggestionOption = "preset")
            val journal = ComposerJournal(format = 5, entries = mapOf(cardTarget.key to entry))
            store.persist(identity, journal).await()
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
            advanceAndRun(3_000)
            assertTrue(result.isCompleted)
            assertEquals(TextReceipt(CHAT_PERSONAL, eventId, Disposition.Queued), result.await())
            assertTrue(service.requests.isEmpty())
        }

    @Test
    fun presetStopsReplayingWhenWindowExpiresOrStatusIsUnreadable() {
        var now = 10_000L
        check(wallMillis = { now }) { service, _, create ->
            val model = create(false, identity)
            service.write = { throw networkError("Response was disconnected") }
            val result = async { model.sendPreset() }
            runCurrent()
            val original = service.requests.single()
            now += 30.days.inWholeMilliseconds
            advanceAndRun(6_000)
            assertFalse(result.isCompleted)
            assertEquals(2, service.observations.size)
            assertEquals(listOf(original), service.requests)
            result.cancel()
        }
        checkAt10s { service, _, model ->
            service.write = { throw networkError("Response was disconnected") }
            service.read = { _, _ -> throw httpError(404) }
            val result = async { model.sendPreset() }
            runCurrent()
            advanceAndRun(3_000)
            assertTrue(result.isCompleted)
            assertNull(result.await())
            assertEquals(1, service.observations.size)
            assertNotNull(model.entry(cardTarget).pending)
            assertEquals("preset", model.entry(cardTarget).suggestionOption)
        }
    }

    @Test
    fun presetRetriesTransientFailuresAndReleasesOnDefinitiveRejectionOrUpdateRequired() {
        val failures = mutableListOf<Exception>()
        checkAt10s(onFailure = failures::add) { service, _, model ->
            service.failFirstWrite(error = { ApiFailure.Network(ConnectException("Offline")) })
            val retried = async { model.sendPreset() }
            runCurrent()
            assertFalse(retried.isCompleted)
            val createdId = service.creates.single().clientThreadId
            advanceAndRun(3_000)
            assertTrue(retried.isCompleted)
            assertEquals(Disposition.Accepted, retried.await()?.disposition)
            assertEquals(1, service.observations.size)
            assertEquals(2, service.requests.size)
            assertEquals(createdId, service.requests.last().threadId)

            val rejectedTarget = ComposerTarget(suggestionId = "card-rejected")
            service.creates.clear()
            service.requests.clear()
            service.failFirstWrite(error = { httpError(422) })
            assertNull(model.sendPreset(rejectedTarget))
            val reusedThreadId = service.creates.single().clientThreadId
            val afterRejection = model.entry(rejectedTarget)
            assertAllNull(afterRejection.pending, afterRejection.suggestionOption)
            assertEquals(reusedThreadId, afterRejection.createdThreadId)
            assertEquals(Disposition.Accepted, model.sendPreset(rejectedTarget)?.disposition)
            assertEquals(1, service.creates.size)
            assertEquals(reusedThreadId, service.requests.last().threadId)
            assertEquals(2, service.requests.map { it.clientEventId }.distinct().size)

            val updateTarget = ComposerTarget(suggestionId = "card-update")
            service.creates.clear()
            service.requests.clear()
            service.write = { throw ApiFailure.UpdateRequired(RequiredUpdate("0.3.0")) }
            assertNull(model.sendPreset(updateTarget))
            assertEquals(1, service.requests.size)
            val afterUpdate = model.entry(updateTarget)
            assertAllNull(afterUpdate.pending, afterUpdate.suggestionOption)
            assertEquals(service.creates.single().clientThreadId, afterUpdate.createdThreadId)
            val update = failures.single() as ApiFailure.UpdateRequired
            assertEquals("0.3.0", update.requirement.minimumSupportedVersion)

            val rateLimitedTarget = ComposerTarget(suggestionId = "card-rate-limited")
            service.failFirstWrite(error = { httpError(429, retryAfter = 1) })
            val throttled = async { model.sendPreset(rateLimitedTarget) }
            runCurrent()
            assertFalse(throttled.isCompleted)
            advanceAndRun(1_000)
            assertTrue(throttled.isCompleted)
            assertEquals(Disposition.Accepted, throttled.await()?.disposition)
            assertEquals(3, service.requests.size)
        }
    }

    @Test
    fun realDiskReopenKeepsTargetsAndAccountsSeparateAndCorruptionDoesNotResetInput() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = temporary.newFolder()
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        suspend fun withJournalStore(block: suspend (ComposerJournalStore) -> Unit) {
            val store = ComposerJournalStore(context, root, dispatcher)
            try {
                block(store)
            } finally {
                withContext(NonCancellable) { store.close() }
            }
        }
        val journal =
            ComposerJournal(
                entries =
                    mapOf(
                        existing.key to Entry("saved existing"),
                        "new:$CHAT_PROJECT" to
                            Entry(
                                "项目 draft",
                                sendDestination =
                                    DraftSendDestination(
                                        projectName = "设计",
                                        folder =
                                            ProjectFolder(
                                                "studio",
                                                "/home/设计 + notes",
                                                "/home",
                                                "Studio",
                                            ),
                                    ),
                            ),
                    ),
            )
        withJournalStore { store -> runStep { store.persist(identity, journal) } }
        withJournalStore { store ->
            assertEquals(journal, store.journal(identity.copy(sessionId = "another")))
            for (other in
                listOf(
                    identity.copy(userId = "user-b"),
                    identity.copy(workspaceId = "org-b"),
                    identity.copy(apiOrigin = "https://other.example/"),
                )) assertTrue(store.journal(other).entries.isEmpty())
        }
        val file = checkNotNull(root.listFiles()).single { it.extension == "json" }
        file.writeText("broken input evidence")
        withJournalStore { store ->
            expectFailure<Exception>("Corrupt intent cannot be reset") { store.load(identity) }
            assertEquals("broken input evidence", file.readText())
        }
    }

    @Test
    fun customDirectionSkipDiscardsFailedStagedFileKeepsUploadedSiblingAndRejectsStaleSkip() =
        check(wallMillis = { 10_000L }) { service, store, create ->
            val uploadedId = "12391eff-72d2-4c18-ac1a-acbb18e471c0"
            val failedId = "84197d5f-7b0f-47c0-b5eb-50908b868c61"
            val uploadedRef = textAttachmentRef(filename = "notes.txt", id = uploadedId, size = 5)
            val uploaded =
                draftAttachment(
                    "926dfbef-07ff-4e5d-9a76-89dd56f0f361",
                    "notes.txt",
                    5,
                    staged = true,
                    reference = uploadedRef,
                )
            val failure = AttachmentFailure.UploadFailed
            val failed =
                draftAttachment(failedId, "broken.txt", 4, staged = true, failure = failure)
            val uploadedFile = store.stageFile(identity, uploaded.key, "notes")
            val failedFile = store.stageFile(identity, failedId, "fail")
            store.persistDraft(cardTarget, "Follow up", listOf(uploaded, failed), format = 5)
            val model = openModel(create, cardTarget)
            val skip = checkNotNull(model.uiState.value.attachmentSkip(cardTarget))
            assertEquals(listOf(failed), skip.attachments)

            assertNull(model.sendCustom { error("Must not build payload when skip is missing") })
            val actual =
                model.sendCustom(skip = skip.copy(targetKey = "suggestion:other")) {
                    error("Must not build payload when skip is stale")
                }
            assertNull(actual)
            assertNull(
                model.sendSuggestion(cardTarget, null, "Recommendation", "preset", skip = skip) {
                    error("Preset suggestions must not accept attachment skip confirmations")
                },
            )
            assertTrue(service.requests.isEmpty())
            assertEquals(listOf(uploaded, failed), model.attachments(cardTarget))
            assertTrue(failedFile.exists())

            service.failFirstWrite(error = { httpError(422) })
            val rejected = model.sendCustom(skip = skip)
            advanceUntilIdle()

            assertNull(rejected)
            assertEquals("Follow up", model.entry(cardTarget).text)
            assertEquals(listOf(uploaded), model.attachments(cardTarget))
            assertEquals(listOf(uploaded), store.journal().drafts[cardTarget.key]?.attachments)
            assertNull(model.uiState.value.attachmentSkip(cardTarget))
            assertTrue(uploadedFile.exists())
            assertFalse(failedFile.exists())

            assertEquals(Disposition.Accepted, model.sendCustom()?.disposition)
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

internal class ChatComposerSuggestionDraftTest : ChatComposerModelTestFixture() {
    @Test
    fun removingTheDirectionNoteKeepsTheUploadButPreventsAnAttachmentOnlySend() =
        check { service, store, create ->
            val ready = textAttachmentRef().restoredAttachment()
            store.persistDraft(cardTarget, "Follow up", listOf(ready), format = 5)
            val model = openModel(create, cardTarget)
            assertTrue(model.canSend(cardTarget))
            model.edit(cardTarget, "")
            assertFalse(model.canSend(cardTarget))
            assertNull(model.sendCustom())
            assertTrue(service.requests.isEmpty())
            assertEquals(listOf(ready), model.attachments(cardTarget))
            model.edit(cardTarget, "Updated note")
            assertTrue(model.canSend(cardTarget))
        }

    @Test
    fun malformedQuoteLeavesTheDraftAndSuggestionReceiptUntouched() = check { service, _, create ->
        val original =
            parseJsonObject(
                """{"draftAttachments":null,"draftUserMessage":{"version":1,"parts":[
                        {"type":"additional_info","text":"Context"},
                        {"type":"feedback","quote":"Q","eventId":"$CHAT_EVENT","note":[
                            {"type":"artifact","artifactId":"$CHAT_PROJECT","titleSnapshot":"Plan"}
                        ]}
                    ]}}""",
            )

        service.drafts[existingRemote] = original
        val model = openIdle(create)
        val result = runCatching {
            model.prependSuggestion("card", "preset", CHAT_PERSONAL, plainDraftDocument("Review"))
        }
        advanceUntilIdle()

        assertTrue(result.exceptionOrNull() is ApiFailure.IncompatibleResponse)
        assertNull(model.entry(cardTarget).suggestionOption)
        assertEquals(ComposerSync.Unsupported, model.sync())
        assertEquals(original, service.drafts[existingRemote])
    }

    @Test
    fun malformedPresetSourceCannotBecomeAdditionalContext() = checkOpened { service, _, model ->
        val source = parseJsonObject("""{"type":"source","kind":"slack"}""")
        val original =
            plainDraftDocument("Keep", structuredParts = listOf(textDraftPart("Keep"), source))
        service.drafts[existingRemote] = original
        val preset =
            parseJsonObject(
                """{"draftAttachments":null,"draftUserMessage":{"version":1,"parts":[
                        {"type":"source","kind":"mcp","clientId":" "},
                        {"type":"artifact","artifactId":"$CHAT_PROJECT","titleSnapshot":"Plan"}
                    ]}}""",
            )

        val result = runCatching {
            model.prependSuggestion("card", "preset", CHAT_PERSONAL, preset)
        }
        advanceUntilIdle()

        assertTrue(result.exceptionOrNull() is ApiFailure.IncompatibleResponse)
        assertNull(model.entry(cardTarget).suggestionOption)
        assertEquals(original, service.drafts[existingRemote])
    }

    @Test
    fun refreshDuringSuggestionUsesTheNewerDraftAndAppliesTheCardOnce() =
        checkOpened { service, _, model ->
            val response = service.gate()
            service.drafts[existingRemote] = plainDraftDocument("First")
            service.draftRead = { target ->
                val captured = service.drafts.getValue(target)
                response.await()
                captured
            }
            val lead = plainDraftDocument("Review")
            val handoff = async { model.prependSuggestion("card", "preset", CHAT_PERSONAL, lead) }
            runCurrent()
            service.drafts[existingRemote] = plainDraftDocument("From Web")
            runStep { model.open(existing) }
            response.complete(Unit)
            handoff.await()
            settleAfter { model.prependSuggestion("card", "preset", CHAT_PERSONAL, lead) }

            assertEquals("Review\n\nFrom Web", model.entry().text)
            assertEquals(listOf("Review\n\nFrom Web"), service.saves.map { it.second })
        }

    @Test
    fun invalidSuggestionLeavesConcurrentTypingReadyToSave() = checkOpened { service, _, model ->
        val response = service.gate()
        service.draftRead = {
            response.await()
            plainDraftDocument("Web")
        }
        val handoff = async {
            runCatching {
                model.prependSuggestion("card", "preset", CHAT_PERSONAL, JsonObject(emptyMap()))
            }
        }
        runCurrent()
        model.edit(existing, "Keep typing")
        response.complete(Unit)
        assertTrue(handoff.await().exceptionOrNull() is ApiFailure.IncompatibleResponse)
        advanceUntilIdle()

        assertNull(model.entry(cardTarget).suggestionOption)
        assertEquals("Keep typing", model.entry().text)
        assertEquals("Keep typing", service.draftText())
    }

    @Test
    fun suggestionCombinesAPausedForwardedDraftWithSeparateLocalEdits() =
        check { service, _, create ->
            val source = forwardedChatSource()
            service.drafts[existingRemote] =
                plainDraftDocument("Web", structuredParts = listOf(textDraftPart("Web"), source))
            val model = openIdle(create)
            assertEquals(ComposerSync.Unsupported, model.sync())
            settleAfter { model.edit(existing, "Local") }
            model.prependSuggestion("card", "preset", CHAT_PERSONAL, plainDraftDocument("Review"))
            advanceUntilIdle()

            assertEquals(ComposerSync.Saved, model.sync())
            assertEquals("Review\n\nWeb\n\nLocal", model.entry().text)
            val saved = service.drafts.getValue(existingRemote)
            assertEquals(listOf(source), saved.messageParts()!!.filter { it.isMessageSource() })
            assertEquals(model.entry().text, saved.structuredContent()?.text)
        }

    @Test
    fun refreshAfterRejectedSuggestionStillSavesEditsMadeDuringSend() =
        checkOpened { service, _, model ->
            val suggestion =
                Json.parseToJsonElement(
                    """{"draftUserMessage":{"version":1,"parts":[
                        {"type":"additional_info","text":"Suggested action"},
                        {"type":"artifact","artifactId":"$CHAT_EVENT","titleSnapshot":"Plan"}
                    ]},"draftAttachments":null}""",
                ) as JsonObject
            settleAfter { model.prependSuggestion("card", "preset", CHAT_PERSONAL, suggestion) }
            assertEquals(suggestion, service.drafts[existingRemote])

            val response = service.holdWrite { throw httpError(422) }
            runStep { model.send(existing) }
            model.edit(existing, "Next")
            runStep { response.complete(Unit) }
            assertEquals(Disposition.Rejected, model.entry().receipt?.disposition)
            settleAfter { model.open(existing) }

            assertEquals(ComposerSync.Saved, model.sync())
            assertEquals("Next", service.draftText())
            assertEquals(1, service.requests.size)
        }
}

internal class ChatSentDraftMarkerTest : ChatComposerModelTestFixture() {
    private val marked = setOf(CHAT_PERSONAL, CHAT_IN_PROJECT)

    private fun ChatComposerModel.markers(
        confirmed: Set<String> = marked,
        readOrder: Long = 0,
    ) = draftThreadIdsFromFlags(confirmed, uiState.value.listDraftFlags(), readOrder)

    private fun Service.holdDelivery(): CompletableDeferred<Unit> {
        val delivery = gate()
        val accept = write
        write = {
            delivery.await()
            accept(it)
        }
        return delivery
    }

    @Test
    fun editsAndQuotesHaveMarkersBeforeTheLocalJournalLoads() = check { _, _, create ->
        val model = create(false, identity)
        val other = ComposerTarget(CHAT_IN_PROJECT)
        model.edit(existing, "Typed immediately")
        model.edit(homeTarget, "New chat")
        assertEquals(setOf(CHAT_PERSONAL), model.markers(emptySet()))

        model.edit(other, "Another chat")
        model.edit(existing, "")
        assertEquals(setOf(CHAT_IN_PROJECT), model.markers(setOf(CHAT_PERSONAL)))

        assertTrue(model.addFeedback(existing, ComposerFeedbackSelection("Quote only")))
        model.edit(existing, "")
        assertNull(model.uiState.value.journal)
        assertEquals(marked, model.markers(emptySet()))

        advanceUntilIdle()
        assertTrue(model.uiState.value.hasFeedback(existing))
        assertEquals(marked, model.markers(emptySet()))
    }

    @Test
    fun emptyFirstReadSupersedesAStaleMarkerEvenAfterARejectedSend() = check { service, _, create ->
        // Web cleared the draft. The first unversioned read is empty before any local edit.
        val stale = ChatDraftOrder.current()
        val model = openModel(create)
        val other = setOf(CHAT_IN_PROJECT)
        assertEquals(other, model.markers(readOrder = stale))

        model.edit(existing, "Quick reply")
        assertEquals(marked, model.markers(other, stale))
        service.failFirstWrite({ httpError(422) })
        runStep { model.send(existing) }
        assertEquals(Disposition.Rejected, model.entry().receipt?.disposition)
        assertEquals(other, model.markers(readOrder = stale))
        assertEquals(marked, model.markers(readOrder = ChatDraftOrder.current()))
    }

    @Test
    fun backToListNeverShowsTheSentDraftWhileDeliveryResetAndListCatchUp() =
        check { service, _, create ->
            service.drafts[existingRemote] = plainDraftDocument("Send this")
            val model = openModel(create)
            val delivery = service.holdDelivery()
            val reset = service.gate()
            service.draftWrite = { target, text ->
                reset.await()
                service.drafts[target] = plainDraftDocument(text)
            }
            val other = setOf(CHAT_IN_PROJECT)
            assertEquals(marked, model.markers())
            model.send(existing)
            assertEquals(other, model.markers())
            runCurrent()
            assertEquals("Send this", service.draftText())
            assertEquals(other, model.markers())

            runStep { delivery.complete(Unit) }
            assertEquals(Disposition.Accepted, model.entry().receipt?.disposition)
            assertEquals(ComposerSync.Saving, model.sync())
            val staleRead = ChatDraftOrder.current()
            assertEquals(other, model.markers(readOrder = staleRead))
            runStep { reset.complete(Unit) }
            assertEquals("", service.draftText())
            assertEquals(other, model.markers(readOrder = staleRead))

            // A draft saved elsewhere after the reset can have the same flag as the old list.
            assertEquals(marked, model.markers(readOrder = ChatDraftOrder.current()))
        }

    @Test
    fun newerListUpdatesApplyOnceARemoteDraftReplacesThePendingSubmission() =
        check { service, _, create ->
            service.drafts[existingRemote] = plainDraftDocument("Original")
            val model = openModel(create)
            val delivery = service.holdDelivery()
            runStep { model.send(existing) }
            val other = setOf(CHAT_IN_PROJECT)

            // Rereading the submitted draft must still hide it, even for a fresh list.
            runStep { model.draftChanged(CHAT_PERSONAL) }
            assertEquals(other, model.markers(readOrder = ChatDraftOrder.current()))

            // A remote clear leaves the editor unchanged, but releases the original submission.
            service.drafts[existingRemote] = plainDraftDocument("")
            runStep { model.draftChanged(CHAT_PERSONAL) }
            assertEquals(other, model.markers())
            service.drafts[existingRemote] = plainDraftDocument("From Web")
            assertEquals(marked, model.markers(readOrder = ChatDraftOrder.current()))

            // The next deletion can reach the list before it reaches the editor.
            runStep { model.draftChanged(CHAT_PERSONAL) }
            assertEquals("From Web", model.entry().text)
            assertEquals(marked, model.markers(other))
            service.drafts[existingRemote] = plainDraftDocument("")
            val deletion = ChatDraftOrder.current()
            assertNotNull(model.entry().pending)
            assertEquals(other, model.markers(other, deletion))

            settleAfter { delivery.complete(Unit) }
            assertEquals(Disposition.Accepted, model.entry().receipt?.disposition)
            assertEquals(other, model.markers(other, deletion))
            assertTrue(service.saves.isEmpty())
        }

    @Test
    fun forwardedDraftReplacingASubmittedMessageKeepsItsOwnMarker() =
        checkReadOnlyReplacement(
            plainDraftDocument(
                "Web",
                structuredParts = listOf(textDraftPart("Web"), forwardedChatSource()),
            ),
        )

    @Test
    fun malformedChromeProfileKeepsItsMarkerWhenAnOlderSendSucceeds() =
        checkReadOnlyReplacement(malformedProfileDraft(inQuote = false))

    @Test
    fun malformedProfileInAQuoteKeepsItsMarkerThroughRejectionAndRetry() =
        checkReadOnlyReplacement(malformedProfileDraft(inQuote = true), retry = true)

    private fun malformedProfileDraft(inQuote: Boolean): JsonObject {
        val computer =
            """{"type":"text","text":"@Work Mac","remoteDeviceId":"$CHAT_PERSONAL",
                "chromeProfiles":[{"profileId":"invalid","name":"Work"}]}"""
        val part =
            if (inQuote) """{"type":"feedback","quote":"Try","note":[$computer]}""" else computer
        return parseJsonObject(
            """{"draftUserMessage":{"version":1,"parts":[$part]},"draftAttachments":null}""",
        )
    }

    private fun checkReadOnlyReplacement(replacement: JsonObject, retry: Boolean = false) =
        check { service, _, create ->
            service.drafts[existingRemote] = plainDraftDocument("Original")
            val model = openModel(create)
            if (retry) service.failFirstWrite({ httpError(422) })
            val delivery = service.holdDelivery()
            runStep { model.send(existing) }
            val other = setOf(CHAT_IN_PROJECT)
            assertEquals(other, model.markers())

            service.drafts[existingRemote] = replacement
            runStep { model.draftChanged(CHAT_PERSONAL) }
            assertEquals(ComposerSync.Unsupported, model.sync())
            assertEquals("", model.entry().text)
            assertEquals(marked, model.markers(other))
            assertEquals(marked, model.markers(readOrder = ChatDraftOrder.current()))

            settleAfter { delivery.complete(Unit) }
            if (retry) {
                val rejected = checkNotNull(model.entry().receipt)
                assertEquals(Disposition.Rejected, rejected.disposition)
                assertEquals(marked, model.markers(other))
                model.retryRejectedSend(CHAT_PERSONAL, rejected.eventId)
                assertEquals(marked, model.markers(other))
                advanceUntilIdle()
            }
            assertEquals(Disposition.Accepted, model.entry().receipt?.disposition)
            assertEquals(marked, model.markers(other))
            assertEquals(replacement, service.drafts[existingRemote])
            assertTrue(service.saves.isEmpty())

            // A later list deletion wins even before the editor can refresh.
            service.drafts[existingRemote] = plainDraftDocument("")
            assertEquals(other, model.markers(other, ChatDraftOrder.current()))
            runStep { model.draftChanged(CHAT_PERSONAL) }
            assertEquals(other, model.markers())
        }

    @Test
    fun followUpHasItsOwnMarkerDuringAndAfterSend() = check { service, _, create ->
        service.drafts[existingRemote] = plainDraftDocument("Original")
        val model = openModel(create)
        val delivery = service.holdDelivery()
        runStep { model.send(existing) }
        model.edit(existing, "New draft")
        assertEquals(marked, model.markers(setOf(CHAT_IN_PROJECT)))
        settleAfter { delivery.complete(Unit) }
        assertEquals("New draft", service.draftText())
        assertEquals(marked, model.markers(setOf(CHAT_IN_PROJECT)))
    }

    @Test
    fun rejectedSendKeepsTheMarkerUntilRetrySubmitsThatDraftAgain() = check { service, _, create ->
        service.drafts[existingRemote] = plainDraftDocument("Original")
        val beforeRead = ChatDraftOrder.current()
        val model = openModel(create)
        service.failFirstWrite({ httpError(422) })
        runStep { model.send(existing) }
        val rejected = checkNotNull(model.entry().receipt)
        assertEquals(Disposition.Rejected, rejected.disposition)
        assertEquals(marked, model.markers())
        // A draft from another device can load before the chat list has its marker.
        val other = setOf(CHAT_IN_PROJECT)
        assertEquals(marked, model.markers(other, beforeRead))
        model.retryRejectedSend(CHAT_PERSONAL, rejected.eventId)
        assertEquals(other, model.markers())
        advanceUntilIdle()
        assertEquals("", service.draftText())
    }

    @Test
    fun aSlowDraftReadCannotUndoANewerListUpdateAfterRejection() = check { service, _, create ->
        val read = service.gate()
        service.draftRead = {
            read.await()
            plainDraftDocument("Before remote deletion")
        }
        val model = openModel(create)
        val newerList = ChatDraftOrder.current()
        runStep { read.complete(Unit) }
        service.failFirstWrite({ httpError(422) })
        runStep { model.send(existing) }
        assertEquals(Disposition.Rejected, model.entry().receipt?.disposition)
        val other = setOf(CHAT_IN_PROJECT)
        assertEquals(other, model.markers(other, newerList))
    }

    @Test
    fun aSaveCompletedAfterSendKeepsTheRejectedDraftUntilTheListCatchesUp() =
        check { service, _, create ->
            val model = openModel(create)
            val save = service.gate()
            val saving = service.gate()
            service.draftWrite = { target, text ->
                saving.complete(Unit)
                save.await()
                service.drafts[target] = plainDraftDocument(text)
            }
            model.edit(existing, "Keep this")
            saving.await()
            val staleRead = ChatDraftOrder.current()
            service.failFirstWrite({ httpError(422) })
            runStep { model.send(existing) }
            assertEquals(Disposition.Rejected, model.entry().receipt?.disposition)
            runStep { save.complete(Unit) }
            assertEquals("Keep this", service.draftText())
            val other = setOf(CHAT_IN_PROJECT)
            assertEquals(marked, model.markers(other, staleRead))

            model.edit(existing, "Follow-up")
            model.edit(existing, "")
            assertEquals(other, model.markers())
        }
}

internal class ChatComposerDraftRefreshTest : ChatComposerModelTestFixture() {
    @Test
    fun replacingTheSavingConnectionDoesNotRestoreAnAcceptedMessage() =
        check { service, _, create ->
            val remaining = openModel(create)
            val writer = openModel(create)
            val receipt = service.gate()
            service.draftWrite = { target, text ->
                service.drafts[target] = plainDraftDocument(text)
                if (text.isNotEmpty()) receipt.await()
            }
            writer.edit(existing, "Send once")
            advanceAndRun(500)
            assertEquals("Send once", service.draftText())
            settleAfter { writer.send(existing) }
            assertEquals(Disposition.Accepted, writer.entry().receipt?.disposition)

            // Only the writer goes away. The other connection refreshes the same server draft.
            val _ = create(true, identity)
            advanceUntilIdle()
            assertEquals(listOf("Send once", ""), service.saves.map { it.second })
            assertEquals("", remaining.entry().text)
            assertEquals("", service.draftText())
        }

    @Test
    fun reconnectAsTheJournalLoadsSharesTheScheduledInitialRead() = check { service, _, create ->
        val reads = mutableListOf<ServerDraftTarget>()
        service.draftRead = {
            reads += it
            plainDraftDocument("Current draft")
        }
        val model = create(false, identity)
        model.open(existing)
        model.uiState.first { it.journal != null }
        assertTrue(reads.isEmpty())
        runStep { model.draftChanged(ChatChanges(resync = true)) }
        assertEquals(listOf(existingRemote), reads)
        assertEquals("Current draft", model.entry().text)
    }

    @Test
    fun reconnectDuringBackoffIsCoveredByTheScheduledDraftRetry() =
        check { service, store, create ->
            val drafts = mapOf(existing.key to EditableComposerDraft("Prior"))
            val journal = ComposerJournal(CURRENT_COMPOSER_JOURNAL_FORMAT, drafts = drafts)
            store.persist(identity, journal).await()
            var reads = 0
            service.draftRead = {
                if (++reads != 2) throw httpError(503)
                plainDraftDocument("Latest")
            }
            val model = openModel(create)
            advanceAndRun(1_000)
            runStep { model.draftChanged(ChatChanges(resync = true)) }
            assertEquals("Prior", model.entry().text)
            assertAtBoundary(2_000, 1, 2) { reads }
            assertEquals("Latest", model.entry().text)
            assertEquals(ComposerSync.Saved, model.sync())
        }

    @Test
    fun reconnectDuringBackoffKeepsTheOriginalDraftRetryLimit() = check { service, _, create ->
        var reads = 0
        service.draftRead = {
            reads++
            throw httpError(503)
        }
        val model = openModel(create)
        advanceAndRun(1_000)
        settleAfter { model.draftChanged(ChatChanges(resync = true)) }
        assertEquals(3, reads)
        assertEquals(ComposerSync.Failed, model.sync())
    }

    @Test
    fun reconnectsDuringTheInitialReadShareOneFollowUpRead() = check { service, _, create ->
        val initial = service.gate()
        var reads = 0
        service.draftRead = {
            if (++reads == 1) {
                initial.await()
                plainDraftDocument("Before disconnect")
            } else plainDraftDocument("Current draft")
        }
        val model = openModel(create)
        repeat(2) { runStep { model.draftChanged(ChatChanges(resync = true)) } }
        assertEquals(1, reads)
        assertEquals(ComposerSync.Loading, model.sync())
        runStep { initial.complete(Unit) }
        assertEquals("Current draft", model.entry().text)
        assertEquals(2, reads)
    }

    @Test
    fun reconnectDuringSaveWaitsForTheReceiptAndKeepsEditsDuringReadback() =
        checkOpened { service, store, model ->
            val save = service.gate()
            val read = service.gate()
            service.draftWrite = { target, text ->
                save.await()
                service.drafts[target] = plainDraftDocument(text)
            }
            val reads = mutableListOf<ServerDraftTarget>()
            service.draftRead = {
                reads += it
                read.await()
                plainDraftDocument("Remote edit")
            }
            model.edit(existing, "Saving")
            advanceAndRun(500)
            assertEquals("Saving", service.saves.single().second)
            runStep {
                model.draftChanged(ChatChanges(resync = true))
                model.edit(existing, "Newer edit")
            }
            assertTrue(reads.isEmpty())
            runStep { save.complete(Unit) }
            assertEquals(listOf(existingRemote), reads)
            assertEquals("Newer edit", model.entry().text)
            assertEquals(ComposerSync.Loading, model.sync())

            model.edit(existing, "Still typing")
            settleAfter { read.complete(Unit) }
            assertEquals("Still typing", model.entry().text)
            assertEquals("Still typing", service.draftText())
            assertFalse(store.journal().drafts.getValue(existing.key).dirty)
            assertEquals(listOf("Saving", "Still typing"), service.saves.map { it.second })
        }

    @Test
    fun targetedRefreshKeepsNewerTypingForTheSavedDraftAndTheNextSend() =
        check { service, store, create ->
            service.drafts[existingRemote] = plainDraftDocument("Original")
            val model = openModel(create)
            val read = service.gate()
            service.draftRead = {
                read.await()
                plainDraftDocument("Remote edit")
            }
            runStep { model.draftChanged(CHAT_PERSONAL) }
            assertEquals(ComposerSync.Loading, model.sync())
            model.edit(existing, "Keep typing")
            settleAfter { read.complete(Unit) }

            assertEquals("Keep typing", model.entry().text)
            assertEquals("Keep typing", service.draftText())
            assertFalse(store.journal().drafts.getValue(existing.key).dirty)
            runStep { model.send(existing) }
            assertEquals("Keep typing", service.requests.single().prompt)
        }
}

internal class ChatComposerForegroundDeliveryTest : ChatComposerModelTestFixture() {
    @Test
    fun handingOffAnExistingSendRestoresRecencyBeforeTheServerDeadline() {
        val chats =
            ChatReplayFixture.projection(
                testConfirmedChat(),
                testConfirmedChat(CHAT_IN_PROJECT, sortAt = ChatReplayFixture.time(1)),
            )
        val actions =
            ComposerSendActions(
                showOutgoingActivity = { thread, event -> chats.showOutgoing(event, thread) },
                acknowledgeOutgoingActivity = { chats.completeOutgoing(it) },
                refreshAfterSendFailure = { _, _ -> },
                invalidateProjectMetadata = {},
                retainChat = {},
                restoreChats = {},
                missingAcceptedChats = emptyFlow(),
            )
        check(sendActions = actions) { service, store, create ->
            service.failFirstWrite({ httpError(503, retryAfter = 9) })
            service.read = { thread, event -> InputObservation(thread, event, Disposition.Queued) }
            val owner = ViewModelStore()
            val next =
                try {
                    val original = createComposer(owner, service, store)
                    runStep { original.open(existing) }
                    editAndSend(original, existing, "Original")
                    advanceAndRun(1_000)
                    foreground.value = false
                    create(false, identity)
                } finally {
                    owner.clear()
                }
            advanceAndRun(4_000)
            runStep { foreground.value = true }
            assertEquals(CHAT_PERSONAL, chats.rows().threads.first().id)

            val other = ComposerTarget(CHAT_IN_PROJECT)
            runStep { next.open(other) }
            editAndSend(next, other, "Newer")
            assertEquals(CHAT_IN_PROJECT, chats.rows().threads.first().id)
            assertAtBoundary(4_000, 0, 1) { service.observations.size }
            assertEquals(Disposition.Queued, next.entry(existing).receipt?.disposition)
            assertEquals(CHAT_IN_PROJECT, chats.rows().threads.first().id)
        }
    }

    @Test
    fun replacingTheConnectionWhilePausedKeepsTheFirstInputServerDeadline() {
        val elapsed = TestTimeSource()
        check(sendClock = elapsed) { service, _, create ->
            fun awake(ms: Long) {
                elapsed += ms.milliseconds
                advanceAndRun(ms)
            }

            val original = openModel(create, homeTarget)
            service.firstWrite = { throw httpError(503, retryAfter = 9) }
            editAndSend(original, homeTarget, "Original")
            val request = service.firstInputs.single()
            awake(1_000)
            runStep { foreground.value = false }
            val replacement = openModel(create, homeTarget, replace = true)
            service.firstWrite = { AcceptedInput(it.clientThreadId) }
            // Only elapsed time advances while the device sleeps.
            elapsed += 4.seconds
            runStep { foreground.value = true }
            awake(3_999)
            assertTrue(service.observations.isEmpty())
            assertEquals(listOf(request), service.firstInputs)
            awake(1)
            assertEquals(listOf(request.eventKey), service.observations)
            assertEquals(listOf(request, request), service.firstInputs)
            assertEquals(request.clientThreadId, replacement.entry(homeTarget).createdThreadId)
        }
    }

    @Test
    fun existingChatWaitsForForegroundAndAcceptsAnInFlightReplayInBackground() =
        checkOpened { service, _, model ->
            val receipt = service.gate()
            service.write = { request ->
                if (service.requests.size == 1) throw networkError()
                receipt.await()
                AcceptedInput(checkNotNull(request.threadId))
            }
            editAndSend(model, existing, "Original")
            val original = service.requests.single()
            model.edit(existing, "Later draft")
            advanceAndRun(1_000)
            runStep { foreground.value = false }
            advanceAndRun(11_000)
            assertTrue(service.observations.isEmpty())
            assertEquals(listOf(original), service.requests)
            assertTrue(model.messages().single().sending)

            runStep { foreground.value = true }
            assertEquals(listOf(original.threadId to original.clientEventId), service.observations)
            assertEquals(listOf(original, original), service.requests)
            runStep { foreground.value = false }
            runStep { receipt.complete(Unit) }
            assertEquals(Disposition.Accepted, model.entry().receipt?.disposition)
            assertNull(model.entry().pending)
            assertEquals("Later draft", model.entry().text)
            runStep { foreground.value = true }
            assertEquals(listOf(original, original), service.requests)
        }

    @Test
    fun failedReplayAfterAPausedStatusReadRestartsBackoffAtThreeSeconds() =
        checkOpened { service, _, model ->
            val response = service.gate()
            service.write = { throw networkError() }
            service.read = { thread, event ->
                if (service.observations.size == 1) throw networkError()
                response.await()
                InputObservation(thread, event, null)
            }
            editAndSend(model, existing, "Original")
            val original = service.requests.single()
            // After two waits of 3 s, an uninterrupted retry would wait 6 s next.
            advanceAndRun(6_000)
            assertEquals(2, service.observations.size)
            runStep { foreground.value = false }
            runStep { response.complete(Unit) }
            assertEquals(listOf(original), service.requests)

            runStep { foreground.value = true }
            assertEquals(listOf(original, original), service.requests)
            service.read = { thread, event -> InputObservation(thread, event, Disposition.Queued) }
            assertAtBoundary(3_000, 2, 3) { service.observations.size }
            assertEquals(Disposition.Queued, model.entry().receipt?.disposition)
            assertNull(model.entry().pending)
        }

    @Test
    fun losingAccessWhilePausedPreventsStatusAndReplayOnReturn() {
        var authorized = true
        check(authorized = { authorized }) { service, _, create ->
            val model = openModel(create)
            service.write = { throw networkError() }
            editAndSend(model, existing, "Original")
            val original = service.requests.single()
            runStep { foreground.value = false }
            advanceAndRun(3_000)
            authorized = false
            runStep { foreground.value = true }
            assertTrue(service.observations.isEmpty())
            assertEquals(listOf(original), service.requests)
        }
    }

    @Test
    fun customDirectionConfirmsInBackgroundWhenTheStatusNoLongerNeedsReplay() {
        var now = 10_000L
        check(wallMillis = { now }) { service, _, create ->
            val model = openModel(create, cardTarget)
            model.edit(cardTarget, "Direction")
            val response = service.gate()
            service.write = { throw httpError(503) }
            service.read = { thread, event ->
                response.await()
                InputObservation(thread, event, Disposition.Queued)
            }
            val result = async { model.sendCustom() }
            runCurrent()
            val original = service.requests.single()
            advanceAndRun(3_000)
            runStep { foreground.value = false }
            now += 30.days.inWholeMilliseconds
            runStep { response.complete(Unit) }
            assertTrue(result.isCompleted)
            assertEquals(Disposition.Queued, result.await()?.disposition)
            assertEquals(listOf(original), service.requests)
        }
    }

    @Test
    fun presetWaitsForForegroundBetweenRetriedChatCreationAndSending() =
        check(wallMillis = { 10_000L }) { service, store, createModel ->
            val model = createModel(false, identity)
            val create = service.create
            val created = service.gate()
            service.create = { request ->
                if (service.creates.size == 1) throw networkError()
                created.await()
                create(request)
            }
            val result = async { model.sendPreset() }
            runCurrent()
            val original = service.creates.single()
            advanceAndRun(3_000)
            assertEquals(listOf(original, original), service.creates)
            runStep { foreground.value = false }
            runStep { created.complete(Unit) }
            assertTrue(service.requests.isEmpty())
            val saved = checkNotNull(store.journal().entries[cardTarget.key]?.pending)
            assertEquals(TextStage.Created, saved.stage)
            assertNull(saved.directionDispatchAtMillis)
            runStep { foreground.value = true }
            assertEquals(original.clientThreadId, service.requests.single().threadId)
            assertEquals(Disposition.Accepted, result.await()?.disposition)
        }
}

internal class ChatComposerSendModelTest : ChatComposerModelTestFixture() {
    @Test
    fun replacingAnOversizedAttachmentPreservesItsSlotAndUploadedSibling() =
        check { service, store, create ->
            service.enableAttachments()
            val oversized =
                draftAttachment(
                    "84611b2a-13a0-4339-8f44-908ee856ca0b",
                    "oversized.txt",
                    failure = AttachmentFailure.TooLarge,
                )
            val path = "/artifacts/cc81471c8d954c6397aca8272bedd543.txt"
            val ready =
                textAttachmentRef(id = "926dfbef-07ff-4e5d-9a76-89dd56f0f361", path = path)
                    .restoredAttachment()
            store.persistDraft(existing, "Keep this draft", listOf(oversized, ready))
            val model = openModel(create, settle = true)
            model.addAttachments(existing.key, existing.key, emptyList(), replacing = oversized.key)
            assertEquals(listOf(oversized, ready), model.attachments())

            val replacement = store.registerAttachment("replacement.txt")
            model.addAttachments(existing.key, existing.key, listOf(replacement), oversized.key)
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
            runStep { model.send(existing) }
            assertEquals("Keep this draft", service.requests.single().prompt)
            val expected = result.map { it.reference?.part() }
            assertEquals(expected, service.requests.single().userMessage.parts.drop(1))
        }

    private data class HeldFirstInput(
        val model: ChatComposerModel,
        val receipt: CompletableDeferred<Unit>,
        val threadId: String,
        val thread: ComposerTarget,
    )

    private fun TestScope.startHeldFirstInput(
        service: Service,
        create: (Boolean, WorkspaceIdentity) -> ChatComposerModel,
        initial: ComposerTarget,
        followUp: String,
        openNext: ComposerTarget? = null,
    ): HeldFirstInput {
        service.enableAttachments()
        val receipt = service.holdFirstInput()
        val model = openModel(create, initial)
        editAndSend(model, initial, "First")
        val threadId = service.firstInputs.single().clientThreadId
        model.edit(initial, followUp)
        if (openNext != null) runStep { model.open(openNext) }
        return HeldFirstInput(model, receipt, threadId, ComposerTarget(threadId))
    }

    @Test
    fun fileReadFollowsOrKeepsTheFollowUpDependingOnWhereThePickerStarted() {
        fun verify(initial: ComposerTarget, openNext: ComposerTarget?, keepsInPicker: Boolean) {
            val gate = StorageGate()
            check(storageDispatcher = gate::wrap) { service, store, create ->
                val (model, receipt, id, thread) =
                    startHeldFirstInput(service, create, initial, "With file", openNext)
                val uri = store.registerAttachment("notes.txt")
                val selection = model.draftInputFor(projectTarget)
                val owner = if (keepsInPicker) projectTarget else thread
                val other = if (keepsInPicker) thread else projectTarget
                gate.holdingNextRead(start = { model.addAttachments(selection, listOf(uri)) }) {
                    runStep { receipt.complete(Unit) }
                    model.acknowledge(id)
                    if (!keepsInPicker) model.edit(projectTarget, "Unrelated")
                    assertEquals("With file", model.entry(owner).text)
                    assertFalse(model.canSend(owner))
                    if (keepsInPicker) assertTrue(model.entry(other).text.isEmpty())
                    else assertTrue(model.canSend(other))
                }
                val ready = model.uiState.first { it.canSend(owner) }
                assertEquals("notes.txt", ready.attachments(owner).single().filename)
                assertTrue(ready.attachments(other).isEmpty())
            }
        }
        verify(initial = homeTarget, openNext = projectTarget, keepsInPicker = true)
        verify(initial = projectTarget, openNext = null, keepsInPicker = false)
    }

    @Test
    fun removingAnAttachmentFromHomeKeepsTheRemainingProjectNotesInNewChat() =
        check { service, store, create ->
            val (model, receipt, _, thread) =
                startHeldFirstInput(service, create, projectTarget, "Notes")
            val uri = store.registerAttachment("notes.txt")
            model.addAttachments(model.draftInputFor(projectTarget), listOf(uri))
            val ready =
                model.uiState.first {
                    it.attachments(projectTarget).singleOrNull()?.reference != null
                }
            runStep { model.open(homeTarget) }
            model.removeAttachment(ready.attachments(homeTarget).single().key, homeTarget.key)
            runStep { receipt.complete(Unit) }
            assertTrue(model.attachments(homeTarget).isEmpty())
            assertEquals("Notes", model.entry(homeTarget).text)
            assertTrue(model.entry(thread).text.isEmpty())
        }

    @Test
    fun cancellingAProjectPickerBeforeConfirmationLetsTheHomeFollowUpMove() =
        check { service, _, create ->
            val followUp = "Still for the first chat"
            val (model, receipt, _, thread) =
                startHeldFirstInput(service, create, homeTarget, followUp, projectTarget)
            model.addAttachments(model.draftInputFor(projectTarget), emptyList())
            runStep { receipt.complete(Unit) }
            assertEquals(followUp, model.entry(thread).text)
            assertTrue(model.entry(projectTarget).text.isEmpty())
        }

    @Test
    fun successivePickerResultsKeepTheirOrderWhenMetadataCompletesOutOfOrder() {
        val gate = StorageGate()
        check(storageDispatcher = gate::wrap) { service, store, create ->
            service.enableAttachments()
            val first = store.registerAttachment("first.txt", "first")
            val second = store.registerAttachment("second.txt", "second")
            val model = openModel(create, settle = true)

            gate.holdingNextRead(
                start = { model.addAttachments(existing.key, existing.key, listOf(first)) },
            ) {
                runStep { model.addAttachments(existing.key, existing.key, listOf(second)) }
                assertTrue(model.attachments().isEmpty())
                assertFalse(model.canSend())
            }

            val ready = model.uiState.first { it.canSend(existing) }
            val expectedList = listOf("first.txt", "second.txt")
            assertEquals(expectedList, ready.attachments(existing).map { it.filename })
            runStep { model.send(existing) }
            val expected = ready.attachments(existing).map { it.reference?.part() }
            assertEquals(expected, service.requests.single().userMessage.parts)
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

            val selection =
                store.registerAttachment(
                    "file.txt",
                    failingInputStream(),
                    authority = "unavailable-test-document",
                )
            model.addAttachments(existing.key, existing.key, listOf(selection))
            assertFalse(model.canSend())
            assertTrue(model.canSend(other))
            model.send(existing)
            assertTrue(service.requests.isEmpty())

            val unavailable =
                model.uiState.first { it.attachments(existing).singleOrNull()?.failure != null }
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
            runStep { model.send(existing, null, confirmation) }
            assertEquals("Include the selected file", service.requests.single().prompt)
            assertTrue(model.attachments().isEmpty())
        }

    @Test
    fun removingAnUploadingAttachmentKeepsTheSuccessfulSiblingAndRejectsTheLateResult() =
        check { service, store, create ->
            val ready = textAttachmentRef().restoredAttachment()
            val index = "84197d5f-7b0f-47c0-b5eb-50908b868c61"
            val queued = draftAttachment(index, "waiting.txt", 2, staged = true)
            val _ = store.stageFile(identity, index, "ok")
            store.persistDraft(existing, attachments = listOf(ready, queued))
            val started = service.gate()
            val release = service.gate()
            service.setAttachmentService({ file, attachment ->
                assertEquals("ok", file.readText())
                started.complete(Unit)
                withContext(NonCancellable) { release.await() }
                checkNotNull(ready.reference)
                    .copy(
                        id = "fe1f9326-c401-4866-a34f-b065a5fcddef",
                        filename = attachment.filename,
                    )
            })
            val model = create(false, identity)
            model.open(existing)
            started.await()
            assertFalse(model.canSend())
            model.removeAttachment(index)
            settleAfter { release.complete(Unit) }
            assertTrue(model.canSend())
            assertEquals(listOf(ready), model.attachments())
            assertEquals(listOf(ready), store.journal().drafts.getValue(existing.key).attachments)
        }

    @Test
    fun attachmentOnlyInputReconcilesWithoutResendingOrShowingItsTransportPrompt() =
        check { service, store, create ->
            val file = attachmentRef()
            service.drafts[existingRemote] = plainDraftDocument("", listOf(file))
            service.write = { throw networkError() }
            val model = openModel(create)
            assertTrue(model.canSend())
            val stored = store.journal().drafts.getValue(existingRemote.key).attachments.single()
            assertEquals(file, stored.reference)

            runStep { model.send(existing) }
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
                InputObservation(thread, event, Disposition.Queued)
            }
            advanceAndRun(2_999)
            assertTrue(model.messages().single().sending)
            advanceAndRun(1)
            assertEquals(listOf(frozen), service.requests)
            assertEquals(Disposition.Queued, model.messages().single().disposition)
            assertEquals(Disposition.Queued, model.entry().receipt!!.disposition)
            assertEquals("new draft", model.entry().text)
        }

    @Test
    fun processRestartLoadsTheDraftWithoutReplayingThePendingSend() =
        check { service, store, create ->
            var model = openModel(create)
            service.write = { throw networkError() }
            editAndSend(model, existing, "in-flight")
            runStep { model.edit(existing, "newer draft") }
            assertNull(store.journal().entries[existing.key]?.pending)
            model = openModel(create, replace = true)
            advanceAndRun(60_000)
            assertEquals(1, service.requests.size)
            assertNull(model.entry().pending)
            assertEquals("newer draft", model.entry().text)
        }

    @Test
    fun webWhitespaceStaysLocalAndDoesNotAuthorizeSend() = checkOpened { service, store, model ->
        val whitespace = " \t\n\u00a0\ufeff"
        model.edit(existing, whitespace)
        assertFalse(model.canSend())
        settleAfter { model.send(existing) }
        assertTrue(service.requests.isEmpty())
        assertEquals(whitespace, store.journal().drafts[existing.key]!!.text)
        assertEquals("", service.draftText())
    }

    @Test
    fun unavailableStatusRetriesFrozenRequestsAtTheDesignIntervals() =
        checkOpened { service, _, model ->
            service.write = {
                throw httpError(503, retryAfter = 1L.takeIf { service.requests.size == 1 })
            }
            service.read = { thread, event ->
                assertEquals(service.requests.first().clientEventId, event)
                if (service.observations.size == 1) throw httpError(429, retryAfter = 7)
                InputObservation(thread, event, null)
            }
            editAndSend(model, existing, "retry original")
            val frozen = service.requests.single()
            // The failed status check uses its own delay without replaying the original send.
            assertAtBoundary(1_000, 0, 1) { service.observations.size }
            assertEquals(listOf(frozen), service.requests)
            for ((index, seconds) in listOf(7L, 3L, 3L, 6L, 12L, 24L, 48L, 48L).withIndex()) {
                assertAtBoundary(seconds * 1_000, index + 1, index + 2) { service.requests.size }
                assertEquals(frozen, service.requests.last())
            }
        }

    @Test
    fun customDirectionHonorsServerDelayAndReplaysTheObservedInputForItsFeedReceipt() =
        check(wallMillis = { 10_000L }) { service, _, create ->
            val model = create(false, identity)
            val threadId = checkNotNull(existing.threadId)
            model.edit(cardTarget, "Direction")
            service.failFirstWrite({ httpError(503, retryAfter = 9) }) {
                assertEquals(listOf(threadId to it.clientEventId), service.observations)
            }
            service.read = { thread, event -> InputObservation(thread, event, Disposition.Queued) }
            val result = async {
                model.sendCustom(cardTarget, threadId) { listOf(textDraftPart("Direction")) }
            }
            runCurrent()
            val original = service.requests.single()
            val eventId = checkNotNull(original.clientEventId)
            advanceAndRun(1_000)
            runStep { foreground.value = false }
            advanceAndRun(4_000)
            runStep { foreground.value = true }
            advanceAndRun(3_999)
            assertEquals(listOf(original), service.requests)
            assertTrue(service.observations.isEmpty())
            advanceAndRun(1)
            assertEquals(listOf(original, original), service.requests)
            assertTrue(result.isCompleted)
            assertEquals(TextReceipt(threadId, eventId, Disposition.Queued), result.await())
        }

    @Test
    fun replayWindowExpiringInBackgroundDuringStatusReadLeavesOnlyStatusChecks() {
        val clock = TestTimeSource()
        checkOpened(sendClock = clock) { service, _, model ->
            val response = service.gate()
            service.write = { throw networkError() }
            service.read = { thread, event ->
                response.await()
                InputObservation(thread, event, null)
            }
            editAndSend(model, existing, "Original")
            val original = service.requests.single()
            advanceAndRun(3_000)
            assertEquals(1, service.observations.size)
            runStep { foreground.value = false }
            runStep { response.complete(Unit) }
            assertEquals(listOf(original), service.requests)
            clock += 30.days
            runStep { foreground.value = true }
            advanceAndRun(3_000)
            assertEquals(2, service.observations.size)
            assertEquals(listOf(original), service.requests)
        }
    }

    @Test
    fun definitiveRejectionClearsPendingAndPreservesANewerDraft() =
        checkOpened { service, _, model ->
            val response = service.holdWrite { throw httpError(422) }
            editAndSend(model, existing, "submitted")
            model.edit(existing, "later edit")
            runStep { response.complete(Unit) }
            assertNull(model.entry().pending)
            assertEquals("later edit", model.entry().text)
            val rejected = model.messages().single()
            assertEquals("submitted", rejected.text)
            assertEquals(Disposition.Rejected, rejected.disposition)
            advanceAndRun(60_000)
            assertEquals(1, service.requests.size)
        }

    @Test
    fun anOlderReceiptsHeldReadCannotBlockOrOverwriteTheNextSend() =
        checkOpened { service, _, model ->
            editAndSend(model, existing, "first input")
            val gate = service.gate()
            service.read = { thread, event ->
                withContext(NonCancellable) {
                    gate.await()
                    InputObservation(thread, event, Disposition.Rejected)
                }
            }
            runStep { model.observe(existing) }
            model.edit(existing, "second input")
            assertTrue(model.canSend())
            runStep { model.send(existing) }
            assertEquals(2, service.requests.size)
            val second = service.requests.last().clientEventId
            assertEquals(second, model.entry().receipt!!.eventId)
            val expected = service.requests.map { it.clientEventId }
            assertEquals(expected, model.messages().map { it.eventId })
            runStep { gate.complete(Unit) }
            assertEquals(second, model.entry().receipt!!.eventId)
            assertEquals(Disposition.Accepted, model.entry().receipt!!.disposition)
        }
}

internal class ChatComposerUploadHandoffTest : ChatComposerModelTestFixture() {
    private enum class UploadHandoff {
        BeforeDetach,
        DuringCleanup,
        AfterCleanup,
        AfterCopy,
        ReplaceSuccessor,
        RemoveFile,
    }

    @Test
    fun attachingBeforeDetachResumesPendingFilesOnceAndEnablesSend() =
        verifyUploadHandoff(UploadHandoff.BeforeDetach)

    @Test
    fun attachingDuringCleanupResumesPendingFilesOnceAndEnablesSend() =
        verifyUploadHandoff(UploadHandoff.DuringCleanup)

    @Test
    fun attachingAfterCleanupResumesPendingFilesOnceAndEnablesSend() =
        verifyUploadHandoff(UploadHandoff.AfterCleanup)

    @Test
    fun reopeningAfterTheCopyFinishesUploadsTheSiblingWhileTheFirstFileCleansUp() =
        verifyUploadHandoff(UploadHandoff.AfterCopy)

    @Test
    fun replacingTheSuccessorDuringCleanupResumesOnTheRemainingPresentation() =
        verifyUploadHandoff(UploadHandoff.ReplaceSuccessor)

    @Test
    fun removingThePendingFileDuringCleanupOnlyUploadsTheSibling() =
        verifyUploadHandoff(UploadHandoff.RemoveFile)

    private fun verifyUploadHandoff(handoff: UploadHandoff) = check { service, store, create ->
        val key = UUID.randomUUID().toString()
        val first = draftAttachment(key, "first.txt", 2, staged = true)
        val _ = store.stageFile(identity, key, "ok")
        store.persistDraft(existing, attachments = listOf(first))
        val started = service.gate()
        val release = service.gate()
        var finished = false
        val original = Service()
        original.setAttachmentService({ _, attachment ->
            started.complete(Unit)
            withContext(NonCancellable) { release.await() }
            finished = true
            textAttachmentRef(attachment.filename)
        })
        val uploaded = mutableListOf<String>()
        var overlap = false
        service.enableAttachments {
            if (it.key == key && !finished) overlap = true
            uploaded += it.filename
        }

        val owner = ViewModelStore()
        try {
            val old = createComposer(owner, original, store)
            val oldJob = old.viewModelScope.coroutineContext.job
            suspend fun finishCleanup() {
                release.complete(Unit)
                oldJob.join()
                runCurrent()
            }

            started.await()
            val other = create(false, identity.copy(workspaceId = "org-b"))
            other.uiState.first { it.journal != null }
            val input = PipedInputStream()
            val attached =
                PipedOutputStream(input).use { output ->
                    // Local copying keeps the editor alive until this pipe closes.
                    val second = store.registerAttachment("second.txt", input)
                    old.addAttachments(existing.key, existing.key, listOf(second))
                    old.uiState.first { it.attachments(existing).size == 2 }
                    val early =
                        when (handoff) {
                            UploadHandoff.BeforeDetach,
                            UploadHandoff.ReplaceSuccessor -> create(false, identity)
                            else -> null
                        }
                    owner.clear()
                    runCurrent()
                    output.write("second".toByteArray())
                    if (handoff == UploadHandoff.AfterCopy) return@use null
                    if (handoff == UploadHandoff.AfterCleanup) finishCleanup()
                    val next =
                        if (handoff == UploadHandoff.ReplaceSuccessor) create(true, identity)
                        else early ?: create(false, identity)
                    if (handoff == UploadHandoff.RemoveFile) next.removeAttachment(key)
                    assertFalse(next.canSend())
                    if (handoff != UploadHandoff.AfterCleanup) finishCleanup()
                    next
                }
            val active =
                attached
                    ?: run {
                        old.uiState.first { it.attachments(existing).last().staged }
                        val reopened = create(false, identity)
                        reopened.uiState.first {
                            it.attachments(existing).lastOrNull()?.reference != null
                        }
                        assertEquals(listOf("second.txt"), uploaded)
                        assertFalse(reopened.canSend())
                        finishCleanup()
                        reopened
                    }
            val ready = active.uiState.first { it.canSend(existing) }
            assertFalse(overlap)
            val expected =
                if (handoff == UploadHandoff.RemoveFile) listOf("second.txt")
                else listOf("first.txt", "second.txt")
            assertEquals(expected, uploaded.sorted())
            val files = ready.attachments(existing)
            assertEquals(expected, files.map { it.filename })
            assertEquals(files.map { it.key }, files.map { it.reference?.id })
            assertTrue(other.attachments().isEmpty())
        } finally {
            owner.clear()
        }
    }
}

internal class ChatComposerFirstInputModelTest : ChatComposerModelTestFixture() {
    private fun TestScope.sendToNewProject(
        model: ChatComposerModel,
        target: ComposerTarget = homeTarget,
        text: String = "Original input",
        projectName: String = "Interviews",
    ) = editAndSend(model, target, text, DraftSendDestination(projectName = projectName))

    @Test
    fun aReplacedModelCannotOverrideTheCurrentModelsSavedEffort() =
        checkOpened(homeTarget) { service, _, model ->
            val selection =
                DraftModelSelection(
                    model = "current-model",
                    efforts =
                        mapOf(
                            "current-model" to ReasoningEffort.LOW,
                            "retired-model" to ReasoningEffort.HIGH,
                        ),
                )
            val policy = DraftModelPolicy { draft ->
                ResolvedDraftModel(draft.model, draft.model?.let(draft.efforts::get), fast = false)
            }
            model.edit(homeTarget, "Use the current model's effort")
            model.editDraftModel(homeTarget, selection)
            runStep { model.send(homeTarget, policy) }
            assertEquals(ReasoningEffort.LOW, service.creates.single().reasoningEffort)
        }

    @Test
    fun rejectedCreationPreservesExplicitAutoAndInheritedDefault() {
        checkOpened(homeTarget) { service, store, model ->
            model.edit(homeTarget, "Use Auto for this draft")
            val selection = DraftModelSelection(null, mapOf("gpt-test" to ReasoningEffort.HIGH))
            runStep { model.editDraftModel(homeTarget, selection) }
            assertEquals(selection, store.journal().newChatModel)
            service.create = { throw httpError(422) }
            runStep { model.send(homeTarget) }
            val request = service.creates.single()
            assertEquals(CanonicalOptional.Present(null), request.model)
            assertEquals(CanonicalOptional.Present(null), request.serviceTier)
            assertNull(request.reasoningEffort)
            assertTrue(service.requests.isEmpty())
            assertEquals(selection, store.journal().newChatModel)
            assertEquals("Use Auto for this draft", model.entry(homeTarget).text)
        }
        checkOpened(homeTarget) { service, store, model ->
            val createThread = service.create
            service.create = { throw httpError(422) }
            editAndSend(model, homeTarget, "Use my personal default")
            assertEquals(CanonicalOptional.Absent, service.creates.single().model)
            assertNull(store.journal().newChatModel)
            assertEquals("Use my personal default", model.entry(homeTarget).text)
            service.create = createThread
            runStep { model.send(homeTarget) }
            val restored = service.creates.last()
            assertEquals(CanonicalOptional.Absent, restored.model)
            assertEquals(CanonicalOptional.Absent, restored.serviceTier)
            assertNull(restored.reasoningEffort)
            assertEquals("Use my personal default", service.requests.single().prompt)
        }
    }

    @Test
    fun olderProjectSendCannotConsumeAnotherNewChatEditorsInput() =
        checkOpened(projectTarget) { service, _, model ->
            val gate = service.gate()
            service.write = { request ->
                gate.await()
                AcceptedInput(checkNotNull(request.threadId))
            }
            editAndSend(model, projectTarget, "Frozen Project send")
            model.edit(homeTarget, "A different new conversation draft")
            settleAfter { gate.complete(Unit) }
            val created = ComposerTarget(service.creates.single().clientThreadId)
            assertEquals("A different new conversation draft", model.entry(homeTarget).text)
            assertEquals("", model.entry(created).text)
            assertEquals("A different new conversation draft", service.draftText(workspaceDraft))
        }

    @Test
    fun firstProjectInputStaysInMemoryAndHandsOffWithoutACreateCall() =
        check { service, store, create ->
            val first = openModel(create, projectTarget)
            val second = create(false, identity)
            first.edit(projectTarget, "原始 **text** 👋\nsecond line")
            val gate = service.holdFirstInput()
            first.send(projectTarget)
            second.send(projectTarget)
            runStep { first.edit(projectTarget, "Newer input stays editable") }
            assertAllTrue(service.creates.isEmpty(), service.requests.isEmpty())
            val request = service.firstInputs.single()
            val preview = second.messages(request.clientThreadId).single()
            assertTrue(preview.sending)
            assertEquals(request.clientEventId, preview.eventId)
            assertNull(store.journal().entries[projectTarget.key]?.pending)
            assertEquals(CHAT_PROJECT, (request.destination as ProjectDest).projectId)
            assertEquals(CanonicalOptional.Absent, request.model)
            assertNull(request.runOptions)
            assertEquals("原始 **text** 👋\nsecond line", request.prompt)
            runStep { gate.complete(Unit) }
            val real = ComposerTarget(request.clientThreadId, CHAT_PROJECT)
            assertEquals("Newer input stays editable", second.entry(real).text)
            assertNull(second.entry(real).pending)
            assertEquals(Disposition.Accepted, second.entry(real).receipt!!.disposition)
            assertEquals(second.uiState.value.journal, store.journal())
        }

    @Test
    fun recoveringAProjectDraftDoesNotReopenAnEarlierAcceptedChat() =
        checkOpened(homeTarget) { service, store, model ->
            editAndSend(model, homeTarget, "First chat")
            val first = service.firstInputs.single()
            val thread = ComposerTarget(first.clientThreadId)
            model.edit(homeTarget, "Follow-up for the first chat")
            model.beginNew(CHAT_PROJECT)
            runStep { model.open(projectTarget) }
            model.edit(projectTarget, "Unsent project draft")
            assertEquals(first.clientThreadId, model.entry(homeTarget).createdThreadId)

            assertTrue(model.recoverDeletedProjectDraft(projectTarget) { it == CHAT_PROJECT })
            assertEquals("Unsent project draft", model.entry(homeTarget).text)
            assertTrue(model.canSend(homeTarget))
            assertEquals("Follow-up for the first chat", model.entry(thread).text)
            assertEquals(first.clientEventId, model.entry(thread).receipt?.eventId)
            advanceUntilIdle()
            val saved = store.journal()
            assertEquals("Unsent project draft", saved.drafts.getValue(homeTarget.key).text)
            assertEquals("Follow-up for the first chat", saved.drafts.getValue(thread.key).text)
            assertNull(saved.entries[homeTarget.key]?.createdThreadId)
        }

    @Test
    fun recoveringAProjectDraftKeepsItsNewDestinationAfterAnEarlierHomeRejection() =
        checkOpened(homeTarget) { service, store, model ->
            val unavailable = "44444444-4444-4444-8444-555555555555"
            val accept = service.firstWrite
            service.firstWrite = { throw httpError(404, "PROJECT_DESTINATION_UNAVAILABLE") }
            editAndSend(model, homeTarget, "Keep this draft", DraftSendDestination(unavailable))
            assertFalse(model.recoverDeletedProjectDraft(homeTarget) { it == unavailable })
            assertFalse(model.canSend(homeTarget))

            model.beginNew(CHAT_PROJECT)
            runStep { model.open(projectTarget) }
            val selected = DraftSendDestination(projectName = "Interviews")
            model.selectDestination(projectTarget, selected)
            assertTrue(model.recoverDeletedProjectDraft(projectTarget) { it == CHAT_PROJECT })
            advanceUntilIdle()
            assertTrue(model.canSend(homeTarget))
            assertEquals(selected, store.journal().entries.getValue(homeTarget.key).sendDestination)

            service.firstWrite = accept
            runStep { model.send(homeTarget) }
            val sent = service.firstInputs.last()
            assertEquals("Keep this draft", sent.prompt)
            assertEquals("Interviews", (sent.destination as NewProjectDest).name)
        }

    @Test
    fun deletingTheDestinationDuringSendKeepsTheFirstInputAndItsFollowUpTogether() =
        checkOpened(projectTarget) { service, _, model ->
            val receipt = service.holdFirstInput()
            editAndSend(model, projectTarget, "First input")
            val request = service.firstInputs.single()
            model.edit(projectTarget, "Follow-up")
            fun recover() = model.recoverDeletedProjectDraft(projectTarget) { it == CHAT_PROJECT }
            assertFalse(recover())
            assertEquals("Follow-up", model.entry(projectTarget).text)

            runStep { receipt.complete(Unit) }
            assertFalse(recover())
            assertEquals(request.clientThreadId, model.entry(projectTarget).createdThreadId)
            assertEquals("Follow-up", model.entry(ComposerTarget(request.clientThreadId)).text)
            assertEquals(listOf(request), service.firstInputs)
        }

    @Test
    fun interruptedFirstInputRestoresItsOriginalRequestAfterOwnerReplacement() =
        check { service, _, create ->
            service.drafts[workspaceDraft] = plainDraftDocument("first prompt")
            var model = openModel(create, projectTarget)
            service.firstWrite = { throw networkError("lost first input response") }
            val folder = ProjectFolder(CHAT_PROJECT, "/home/采访 + notes", "/home", "Studio")
            val selected = DraftSendDestination(projectName = "Interview notes", folder = folder)
            editAndSend(model, projectTarget, "first prompt", selected)
            val request = service.firstInputs.single()
            val destination = request.destination as NewProjectDest
            assertEquals("Interview notes", destination.name)
            assertEquals(folder.connectionId, destination.connectionId)
            assertEquals(folder.path, destination.path)
            model.revokeDestinationFolder(projectTarget, folder)
            assertFalse(model.entry(projectTarget).destinationUnavailable)
            service.firstWrite = { AcceptedInput(it.clientThreadId) }
            runStep { foreground.value = false }
            model = openModel(create, projectTarget, replace = true)
            assertTrue(service.observations.isEmpty())
            assertEquals(listOf(request), service.firstInputs)
            runStep { foreground.value = true }
            assertEquals(listOf(request, request), service.firstInputs)
            assertEquals(request.clientThreadId, model.entry(projectTarget).createdThreadId)
            assertEquals("", service.draftText(workspaceDraft))
        }

    @Test
    fun firstInputRecoversFromOriginalStatusOnReturnAfterTheServerDeadline() =
        checkOpened(homeTarget) { service, store, model ->
            service.firstWrite = { throw httpError(503, retryAfter = 9) }
            sendToNewProject(model)
            val request = service.firstInputs.single()
            val project = request.destination as NewProjectDest
            service.read = { thread, event ->
                assertEquals(request.eventKey, thread to event)
                InputObservation(thread, event, Disposition.Queued)
            }
            advanceAndRun(1_000)
            runStep { foreground.value = false }
            advanceAndRun(11_000)
            assertTrue(service.observations.isEmpty())
            assertEquals(listOf(request), service.firstInputs)
            runStep { foreground.value = true }
            assertEquals(listOf(request.eventKey), service.observations)
            assertEquals(listOf(request), service.firstInputs)
            assertEquals(request.clientThreadId, model.entry(homeTarget).createdThreadId)
            assertEquals(
                TextReceipt(request.clientThreadId, request.clientEventId, Disposition.Queued),
                model.entry(ComposerTarget(threadId = request.clientThreadId)).receipt,
            )
            val expected =
                mapOf(project.projectId to NewProjectChild(request.clientThreadId, project.name))
            assertEquals(expected, store.journal().awaitingProjectChildren)
        }

    @Test
    fun retiredWorkspaceAndStaleChildCannotAcknowledgeAProjectIntent() =
        check { service, store, create ->
            val original = openModel(create, homeTarget)
            sendToNewProject(original, text = "First message")
            val request = service.firstInputs.single()
            val project = request.destination as NewProjectDest
            val child = NewProjectChild(request.clientThreadId, project.name)
            val intent = mapOf(project.projectId to child)
            assertEquals(intent, store.journal().awaitingProjectChildren)

            val stale = mapOf(project.projectId to child.copy(threadId = CHAT_PERSONAL))
            original.acknowledgeProjectChildren(stale)
            assertEquals(intent, store.journal().awaitingProjectChildren)

            val replacementIdentity = identity.copy(workspaceId = "org-b")
            val _ = openModel(create, homeTarget, replace = true, scope = replacementIdentity)
            original.acknowledgeProjectChildren(intent)
            assertEquals(intent, store.journal().awaitingProjectChildren)
            assertTrue(store.journal(replacementIdentity).awaitingProjectChildren.isEmpty())

            openModel(create, homeTarget, replace = true).acknowledgeProjectChildren(intent)
            assertTrue(store.journal().awaitingProjectChildren.isEmpty())
        }

    @Test
    fun ambiguousReplayConflictResumesStatusChecksImmediatelyOnReturn() =
        checkOpened(homeTarget) { service, _, model ->
            val response = service.gate()
            service.firstWrite = {
                if (service.firstInputs.size == 1) throw networkError("lost acceptance")
                throw httpError(409, "CONFLICT", retryAfter = 5)
            }
            service.read = { thread, event ->
                if (service.observations.size == 2) {
                    response.await()
                    throw httpError(404)
                }
                val disposition = if (service.observations.size == 3) Disposition.Queued else null
                InputObservation(thread, event, disposition)
            }
            sendToNewProject(model)
            val request = service.firstInputs.single()

            advanceAndRun(3_000)
            assertEquals(listOf(request, request), service.firstInputs)
            assertTrue(model.messages(request.clientThreadId).single().sending)

            assertAtBoundary(5_000, 1, 2) { service.observations.size }
            assertTrue(model.messages(request.clientThreadId).single().sending)

            runStep { foreground.value = false }
            runStep { response.complete(Unit) }
            advanceAndRun(6_000)
            assertEquals(List(2) { request.eventKey }, service.observations)
            runStep { foreground.value = true }
            assertEquals(List(3) { request.eventKey }, service.observations)
            assertEquals(listOf(request, request), service.firstInputs)
            val confirmed = model.messages(request.clientThreadId).single()
            assertEquals(request.clientEventId, confirmed.eventId)
            assertFalse(confirmed.sending)
        }

    @Test
    fun firstInputExpiringDuringAPausedStatusReadCannotReplayAfterClockCorrection() {
        val submitted = 1_800_000_000_000L
        var now = submitted
        check(wallMillis = { now }) { service, _, create ->
            val model = openModel(create, homeTarget)
            val response = service.gate()
            service.firstWrite = { throw networkError("lost acceptance") }
            service.read = { thread, event ->
                response.await()
                InputObservation(thread, event, null)
            }
            sendToNewProject(model)
            val request = service.firstInputs.single()
            advanceAndRun(3_000)
            assertEquals(listOf(request.eventKey), service.observations)

            runStep { foreground.value = false }
            now += (7.days - 5.minutes).inWholeMilliseconds
            runStep { response.complete(Unit) }
            now = submitted
            runStep { foreground.value = true }
            assertEquals(List(2) { request.eventKey }, service.observations)
            assertEquals(listOf(request), service.firstInputs)

            service.read = { thread, event -> InputObservation(thread, event, Disposition.Queued) }
            advanceAndRun(3_000)
            assertEquals(request.clientThreadId, model.entry(homeTarget).createdThreadId)
            assertEquals(listOf(request), service.firstInputs)
        }
    }

    @Test
    fun lossOfReadAccessStopsFirstSendWithoutRestoringAnUnconfirmedInput() =
        checkOpened(homeTarget) { service, _, model ->
            service.firstWrite = { throw networkError("lost acceptance") }
            editAndSend(model, homeTarget, "Original input")
            val request = service.firstInputs.single()
            service.read = { _, _ -> throw httpError(403, "FORBIDDEN") }
            model.edit(homeTarget, "Newer workspace draft")
            advanceAndRun(3_000)
            advanceAndRun(48_000)

            assertEquals("Newer workspace draft", model.entry(homeTarget).text)
            assertTrue(model.messages(request.clientThreadId).isEmpty())
            assertEquals(listOf(request.eventKey), service.observations)
            assertEquals(listOf(request), service.firstInputs)
        }

    @Test
    fun expiredRestoredFirstInputKeepsOnlyReadbackEvenAfterTheClockMovesBack() {
        val submittedAt = 1_800_000_000_000L
        var wallMillis = submittedAt
        check(wallMillis = { wallMillis }) { service, store, create ->
            var model = openModel(create, projectTarget)
            service.firstWrite = { throw networkError("lost acceptance") }
            sendToNewProject(model, projectTarget)
            val request = service.firstInputs.single()
            service.read = { _, _ -> throw httpError(404, "NOT_FOUND") }

            wallMillis += (7.days - 5.minutes).inWholeMilliseconds
            model = openModel(create, projectTarget, replace = true)
            assertEquals(listOf(request.eventKey), service.observations)
            assertEquals(listOf(request), service.firstInputs)
            assertNull(store.journal().entries[projectTarget.key]?.pending)
            val retained = model.entry(projectTarget).pending
            assertEquals(request, retained?.firstInput?.request)
            assertEquals("Original input", retained?.firstInput?.draft?.text)
            assertEquals(true, retained?.firstInput?.confirmationOnly)

            runStep { model.edit(projectTarget, "New draft after replay expires") }
            wallMillis = submittedAt
            model = openModel(create, projectTarget, replace = true)
            assertEquals("New draft after replay expires", model.entry(projectTarget).text)
            assertFalse(model.canSend(projectTarget))
            advanceAndRun(2_999)
            assertTrue(model.messages(request.clientThreadId).single().sending)
            assertEquals(2, service.observations.size)
            advanceAndRun(1)
            assertEquals(List(3) { request.eventKey }, service.observations)
            assertEquals(listOf(request), service.firstInputs)

            service.read = { thread, event ->
                assertEquals(request.eventKey, thread to event)
                InputObservation(thread, event, Disposition.Queued)
            }
            assertNotNull(model.entry(projectTarget).pending)
            val conversation = ComposerTarget(threadId = request.clientThreadId)
            service.drafts[ServerDraftTarget(request.clientThreadId)] =
                plainDraftDocument("Already edited in the accepted chat")
            runStep { model.open(conversation) }

            advanceAndRun(3_000)
            val settled = model.uiState.value
            assertNull(settled.entry(projectTarget).pending)
            assertEquals(request.clientThreadId, settled.entry(projectTarget).createdThreadId)
            val actual = settled.entry(conversation)
            assertFalse(settled.messagesFor(request.clientThreadId).single().sending)
            assertEquals("Already edited in the accepted chat", actual.text)
            assertEquals(request.clientEventId, actual.receipt?.eventId)
            assertEquals(listOf(request), service.firstInputs)
            runStep { model.acknowledge(request.clientThreadId) }
            assertEquals("New draft after replay expires", model.entry(projectTarget).text)
        }
    }

    @Test
    fun rejectedFirstAttemptDestinationPreservesDraftAndRequiresResolutionBeforeRetry() {
        check { service, store, create ->
            val file = attachmentRef(filename = "interviews.md")
            service.enableAttachments()
            service.drafts[ServerDraftTarget()] = plainDraftDocument("Original input", listOf(file))
            val model = openModel(create, homeTarget)
            val destination = DraftSendDestination(projectName = "Interviews")
            model.selectDestination(homeTarget, destination)
            service.firstWrite = { throw httpError(409, "CONFLICT") }
            runStep { model.send(homeTarget) }
            val state = model.uiState.value
            assertEquals(destination, state.entry(homeTarget).sendDestination)
            assertEquals("Original input", state.entry(homeTarget).text)
            assertEquals(file, state.attachments(homeTarget).single().reference)
            assertNull(state.entry(homeTarget).pending)
            assertTrue(state.canSend(homeTarget))
            assertTrue(store.journal().awaitingProjectChildren.isEmpty())
        }
        checkOpened(projectTarget) { service, _, model ->
            service.firstWrite = { throw httpError(404, "PROJECT_DESTINATION_UNAVAILABLE") }
            editAndSend(model, projectTarget, "Keep this draft")
            assertEquals("Keep this draft", model.entry(projectTarget).text)
            assertFalse(model.canSend(projectTarget))
            model.selectDestination(projectTarget, DraftSendDestination())
            assertTrue(model.canSend(projectTarget))
        }
    }

    @Test
    fun pickerAccessLossSurvivesRestorationAndOnlyBlocksTheMatchingBinding() =
        check { service, store, create ->
            val folder = ProjectFolder(CHAT_PROJECT, "/home/notes", "/home", "Studio")
            val selected = DraftSendDestination(projectName = "Interview notes", folder = folder)
            val model = openModel(create, homeTarget)
            model.edit(homeTarget, "Keep this draft")
            model.selectDestination(homeTarget, selected)
            model.revokeDestinationFolder(homeTarget, folder.copy(computerName = "Old name"))
            runStep { model.send(homeTarget) }
            assertTrue(service.firstInputs.isEmpty())
            assertTrue(store.journal().entries.getValue(homeTarget.key).destinationUnavailable)

            val restored = openModel(create, homeTarget, replace = true)
            assertEquals(selected, restored.entry(homeTarget).sendDestination)
            assertEquals("Keep this draft", restored.entry(homeTarget).text)
            assertFalse(restored.canSend(homeTarget))
            val replacement = folder.copy(path = "/home/new")
            restored.selectDestination(homeTarget, selected.copy(folder = replacement))
            restored.revokeDestinationFolder(homeTarget, folder)
            assertTrue(restored.canSend(homeTarget))
            runStep { restored.send(homeTarget) }
            val request = service.firstInputs.single()
            assertEquals("Keep this draft", request.prompt)
            val destination = request.destination as NewProjectDest
            assertEquals("Interview notes", destination.name)
            assertEquals(replacement.path, destination.path)
            assertEquals(replacement.connectionId, destination.connectionId)
        }

    @Test
    fun losingFolderAccessKeepsTheDraftUntilTheMemberClearsOrReplacesTheFolder() =
        checkOpened(homeTarget) { service, _, model ->
            val folder = ProjectFolder(CHAT_PROJECT, "/home/notes", "/home", "Studio")
            val selected = DraftSendDestination(projectName = "Interview notes", folder = folder)
            val accept = service.firstWrite
            service.firstWrite = { throw httpError(404, "PROJECT_DESTINATION_UNAVAILABLE") }
            editAndSend(model, homeTarget, "Keep this draft", selected)
            assertEquals(selected, model.entry(homeTarget).sendDestination)
            assertFalse(model.canSend(homeTarget))
            assertEquals("Keep this draft", model.entry(homeTarget).text)
            service.firstWrite = accept
            model.selectDestination(homeTarget, selected.copy(folder = null))
            assertTrue(model.canSend(homeTarget))
            runStep { model.send(homeTarget) }
            val retried = service.firstInputs.last().destination as NewProjectDest
            assertNull(retried.path)
            assertNull(retried.connectionId)
            assertEquals("Interview notes", retried.name)
        }

    @Test
    fun projectOrderConflictRetriesTheSameFirstInputAfterCheckingItsStatus() =
        checkOpened(homeTarget) { service, _, model ->
            service.firstWrite = { throw httpError(409, "PROJECT_ORDER_CHANGED") }
            sendToNewProject(model, text = "Keep the original input")
            val request = service.firstInputs.single()
            service.read = { _, _ -> throw httpError(404, "NOT_FOUND") }
            service.firstWrite = { AcceptedInput(it.clientThreadId) }
            advanceAndRun(3_001)
            assertEquals(listOf(request.eventKey), service.observations)
            assertEquals(listOf(request, request), service.firstInputs)
            assertEquals(request.clientThreadId, model.entry(homeTarget).createdThreadId)
        }

    @Test
    fun workspaceDraftCannotStartAnotherFirstInputUntilTheCurrentOneSettles() =
        checkOpened(projectTarget) { service, store, model ->
            val first = service.gate()
            val second = service.gate()
            service.write = { request ->
                if (service.creates.first().clientThreadId == request.threadId) first.await()
                else second.await()
                AcceptedInput(checkNotNull(request.threadId))
            }
            editAndSend(model, projectTarget, "Project input")
            runStep { model.open(homeTarget) }
            editAndSend(model, homeTarget, "Personal input")
            val aId = service.firstInputs.single().clientThreadId
            runStep { first.complete(Unit) }
            assertEquals(aId, model.entry(projectTarget).createdThreadId)
            runStep { model.send(homeTarget) }
            val bId = service.firstInputs.last().clientThreadId
            runStep { second.complete(Unit) }
            assertEquals(bId, model.entry(homeTarget).createdThreadId)
            assertEquals(bId, store.journal().entries[homeTarget.key]!!.createdThreadId)
            runStep { model.edit(homeTarget, "Typed while navigation catches up") }
            assertEquals("Typed while navigation catches up", model.entry(ComposerTarget(bId)).text)
            runStep { model.acknowledge(checkNotNull(bId)) }
            assertNull(model.entry(homeTarget).createdThreadId)
            assertEquals(aId, model.entry(projectTarget).createdThreadId)
        }
}
