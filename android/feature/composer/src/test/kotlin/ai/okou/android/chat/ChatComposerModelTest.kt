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
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowContentResolver

private val homeTarget = ComposerTarget()
private val projectTarget = ComposerTarget(projectId = CHAT_PROJECT)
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
}

internal class ChatComposerSendModelTest : ChatComposerModelTestFixture() {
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
    @Test
    fun clearingBeforeSwitchingWorkspacesDeletesTheFileAfterTheUploadStops() =
        check { service, store, create ->
            val started = service.gate()
            val release = service.gate()
            service.setAttachmentService({ _, attachment ->
                started.complete(Unit)
                withContext(NonCancellable) { release.await() }
                textAttachmentRef(attachment.filename)
            })
            val model = openIdle(create)
            val oldJob = model.viewModelScope.coroutineContext.job
            val uri = store.registerAttachment("discard.txt")
            model.addAttachments(existing.key, existing.key, listOf(uri))
            started.await()
            val file = model.attachmentFile(model.attachments().single().key)

            model.clearAttachments(existing)
            val other =
                openModel(create, replace = true, scope = identity.copy(workspaceId = "org-b"))
            assertTrue(file.isFile)
            release.complete(Unit)
            oldJob.join()
            runCurrent()
            assertFalse(file.exists())
            assertTrue(other.attachments().isEmpty())
        }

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
            assertEquals(replacement.deviceId, destination.deviceId)
        }
}
