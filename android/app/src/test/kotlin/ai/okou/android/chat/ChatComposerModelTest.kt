@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.AppFilesFixture
import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.TestOkouApplication
import ai.okou.android.advanceAndRun
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.expectFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.api.generated.CreateThreadRequest
import ai.okou.android.api.generated.CreateThreadRequestReasoningEffort as ReasoningEffort
import ai.okou.android.api.generated.CreateThreadRequestServiceTier
import ai.okou.android.api.generated.CreatedThread
import ai.okou.android.api.generated.DraftReceipt
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant9
import ai.okou.android.api.generated.SendRequestVariant4
import ai.okou.android.api.generated.SendRequestVariant4DestinationVariant2 as ProjectDest
import ai.okou.android.api.generated.SendRequestVariant4DestinationVariant3 as NewProjectDest
import ai.okou.android.api.httpError
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.TextDisposition as Disposition
import ai.okou.android.drainScopeJobs
import ai.okou.android.runStep
import ai.okou.android.settings.DefaultModelChoice
import ai.okou.android.settings.DefaultModelOptions
import ai.okou.android.settings.DefaultModelPreference
import ai.okou.android.settings.DefaultModelRecord
import ai.okou.android.settings.DefaultModelState
import ai.okou.android.settings.ModelEffort
import ai.okou.android.settings.ModelSetting
import ai.okou.android.settleAfter
import ai.okou.android.testModel
import ai.okou.android.withTestMain
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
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
) =
    DraftChatAttachment(
        key,
        filename,
        "text/plain",
        size,
        staged = staged,
        reference = reference,
        failure = failure,
    )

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

internal open class StubContentProvider : ContentProvider() {
    override fun onCreate() = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ) = 0
}

internal class AttachmentMetadataProvider(
    private val type: String?,
    private val displayName: String?,
    private val size: Long?,
    private val streamTypes: Array<String>? = null,
    private val failure: RuntimeException? = null,
) : StubContentProvider() {
    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        failure?.let { throw it }
        return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
            addRow(arrayOf<Any?>(displayName, size))
        }
    }

    override fun getType(uri: Uri): String? {
        failure?.let { throw it }
        return type
    }

    override fun getStreamTypes(uri: Uri, mimeTypeFilter: String): Array<String>? = streamTypes
}

internal fun stubAttachmentService(
    upload: suspend (File, DraftChatAttachment) -> ChatAttachmentReference,
    save: suspend (ServerDraftTarget, String, List<ChatAttachmentReference>) -> Unit,
): ChatAttachmentService =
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

internal fun failingInputStream(message: String = "The file is unreadable"): InputStream =
    object : InputStream() {
        override fun read(): Int = throw IOException(message)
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
    protected val app: TestOkouApplication
        get() = ApplicationProvider.getApplicationContext()

    protected val identity =
        WorkspaceIdentity("https://api.example/", "user-a", "session-a", "org-a")
    protected val existing = ComposerTarget(threadId = CHAT_PERSONAL)

    protected fun forwardedChatSource() =
        Json.parseToJsonElement(
                """{"type":"chat_thread","threadId":"$CHAT_PERSONAL","runId":"$CHAT_EVENT","titleSnapshot":"Original"}""",
            )
            .jsonObject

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

    protected class Service : ChatComposerService {
        override suspend fun workspaceSkills(
            projectId: String,
        ): ai.okou.android.api.generated.WorkspaceSkills =
            error("No workspace skills in this fixture")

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
                            ReasoningEffort.valueOf(it.name)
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
            attachmentService = stubAttachmentService(upload, save)
        }

        fun draftText(target: ServerDraftTarget = ServerDraftTarget(CHAT_PERSONAL)) =
            drafts.getValue(target).plainText()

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
        val scopeJobs = mutableListOf<Job>()
        withTestMain(dispatcher) {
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
                return owner
                    .testModel {
                        ChatComposerModel(service, store, scope, authorized, onFailure, {})
                    }
                    .also {
                        it.viewModelScope.coroutineContext[Job]?.let(scopeJobs::add)
                    }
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
        sendClock: TestTimeSource = TestTimeSource(),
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
            assertNull(staged.reference)
            assertNull(staged.failure)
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
        assertEquals(
            plainDraftDocument("Compare copies", listOf(file)),
            service.drafts[existingRemote],
        )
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
                    mentions = listOf(ComposerInlineMention(7, 13, other)),
                )
            val model = openModel(create, projectTarget)
            assertEquals(
                ComposerPrefillResult.Ready,
                model.prefillComputer(CHAT_PERSONAL, "Mac", CHAT_PROJECT),
            )
            advanceUntilIdle()
            val content = checkNotNull(service.drafts[workspaceDraft]?.editableContent())
            assertEquals("@Mac Review @Notes", content.text)
            assertEquals(
                listOf(ComposerInlineMention(0, 4, target), ComposerInlineMention(12, 18, other)),
                content.mentions,
            )
            assertEquals(listOf(file), content.attachments)
            assertEquals(
                content.mentions,
                store.journal().drafts.getValue(workspaceDraft.key).mentions,
            )
            assertTrue(service.firstInputs.isEmpty())
            assertEquals(
                ComposerPrefillResult.Ready,
                model.prefillComputer(CHAT_PERSONAL, "Mac", CHAT_PROJECT),
            )
            assertEquals(content.text, model.entry(projectTarget).text)
            settleAfter { model.send(projectTarget) }
            val sent = service.firstInputs.single()
            assertEquals(CHAT_PROJECT, (sent.destination as ProjectDest).projectId)
            assertEquals(
                wireMessage(
                    composerMessageParts(content.text, content.mentions, content.attachments),
                ),
                sent.userMessage,
            )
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
            assertEquals(
                ComposerPrefillResult.Ready,
                model.prefillComputer(CHAT_PERSONAL, "Mac", null),
            )
            advanceUntilIdle()
            service.firstWrite = { throw httpError(409, "CONFLICT") }
            runStep { model.send(homeTarget) }
            assertNull(model.entry(homeTarget).pending)
            assertEquals("@Mac @Mac is a label", model.entry(homeTarget).text)
            val bound = ComposerMentionTarget.Computer(CHAT_PERSONAL, "Mac")
            assertEquals(
                listOf(ComposerInlineMention(0, 4, bound)),
                model.uiState.value.mentions(homeTarget),
            )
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
            assertEquals(ComposerPrefillResult.Ready, prefill.await())
            assertEquals("/release-review Current draft", model.entry(homeTarget).text)
            advanceAndRun(500)

            service.readinessFailure = networkError("Could not check workspace readiness")
            val failed = async { model.prefillNew("/another-workflow ") }
            runCurrent()
            assertEquals(ComposerPrefillResult.NetworkFailed, failed.await())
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
            val legacy =
                ComposerJournal(
                    entries =
                        mapOf(
                            a.key to ComposerEntry(text = "A"),
                            b.key to ComposerEntry(text = "B"),
                        ),
                )
            store.persist(identity, legacy).await()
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
            val old = ComposerJournal(entries = mapOf(existing.key to ComposerEntry(text = "Old")))
            store.persist(identity, old).await()
            val model = openModel(create, settle = true)
            assertEquals("Current Web draft", model.entry().text)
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
            val entry =
                ComposerEntry(
                    pending = PendingText(eventId, CHAT_PERSONAL, null, input, TextStage.Sending),
                    suggestionOption = "preset",
                )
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
            assertNull(afterRejection.pending)
            assertNull(afterRejection.suggestionOption)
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
            assertNull(afterUpdate.pending)
            assertNull(afterUpdate.suggestionOption)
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
                        existing.key to ComposerEntry("saved existing"),
                        "new:$CHAT_PROJECT" to ComposerEntry("项目 draft"),
                    ),
            )
        withJournalStore { store ->
            runStep { store.persist(identity, journal) }
        }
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
            val failed =
                draftAttachment(
                    failedId,
                    "broken.txt",
                    4,
                    staged = true,
                    failure = AttachmentFailure.UploadFailed,
                )
            val uploadedFile = store.stageFile(identity, uploaded.key, "notes")
            val failedFile = store.stageFile(identity, failedId, "fail")
            store.persistDraft(cardTarget, "Follow up", listOf(uploaded, failed), format = 5)
            val model = openModel(create, cardTarget)
            val skip = checkNotNull(model.uiState.value.attachmentSkip(cardTarget))
            assertEquals(listOf(failed), skip.attachments)

            assertNull(model.sendCustom { error("Must not build payload when skip is missing") })
            assertNull(
                model.sendCustom(skip = skip.copy(targetKey = "suggestion:other")) {
                    error("Must not build payload when skip is stale")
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

            service.failFirstWrite(error = { httpError(422) })
            val rejected = model.sendCustom(skip = skip)
            advanceUntilIdle()
            withContext(Dispatchers.IO) {
                val deadline = System.nanoTime() + 5_000_000_000L
                while (failedFile.exists() && System.nanoTime() < deadline) Thread.yield()
            }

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
            Json.parseToJsonElement(
                    """{"draftAttachments":null,"draftUserMessage":{"version":1,"parts":[
                        {"type":"additional_info","text":"Context"},
                        {"type":"feedback","quote":"Q","eventId":"$CHAT_EVENT","note":[
                            {"type":"artifact","artifactId":"$CHAT_PROJECT","titleSnapshot":"Plan"}
                        ]}
                    ]}}""",
                )
                .jsonObject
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
        val source = Json.parseToJsonElement("""{"type":"source","kind":"slack"}""").jsonObject
        val original =
            plainDraftDocument("Keep", structuredParts = listOf(textDraftPart("Keep"), source))
        service.drafts[existingRemote] = original
        val preset =
            Json.parseToJsonElement(
                    """{"draftAttachments":null,"draftUserMessage":{"version":1,"parts":[
                        {"type":"source","kind":"mcp","clientId":" "},
                        {"type":"artifact","artifactId":"$CHAT_PROJECT","titleSnapshot":"Plan"}
                    ]}}""",
                )
                .jsonObject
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

            val response = service.gate()
            service.write = {
                response.await()
                throw httpError(422)
            }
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
        val stale = SavedDraftMarker.currentOrder()
        val model = openModel(create)
        val other = setOf(CHAT_IN_PROJECT)
        assertEquals(other, model.markers(readOrder = stale))

        model.edit(existing, "Quick reply")
        assertEquals(marked, model.markers(other, stale))
        service.failFirstWrite({ httpError(422) })
        runStep { model.send(existing) }
        assertEquals(Disposition.Rejected, model.entry().receipt?.disposition)
        assertEquals(other, model.markers(readOrder = stale))
        assertEquals(marked, model.markers(readOrder = SavedDraftMarker.currentOrder()))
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
            val staleRead = SavedDraftMarker.currentOrder()
            assertEquals(other, model.markers(readOrder = staleRead))
            runStep { reset.complete(Unit) }
            assertEquals("", service.draftText())
            assertEquals(other, model.markers(readOrder = staleRead))

            // A draft saved elsewhere after the reset can have the same flag as the old list.
            assertEquals(marked, model.markers(readOrder = SavedDraftMarker.currentOrder()))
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
            assertEquals(other, model.markers(readOrder = SavedDraftMarker.currentOrder()))

            // A remote clear leaves the editor unchanged, but releases the original submission.
            service.drafts[existingRemote] = plainDraftDocument("")
            runStep { model.draftChanged(CHAT_PERSONAL) }
            assertEquals(other, model.markers())
            service.drafts[existingRemote] = plainDraftDocument("From Web")
            assertEquals(marked, model.markers(readOrder = SavedDraftMarker.currentOrder()))

            // The next deletion can reach the list before it reaches the editor.
            runStep { model.draftChanged(CHAT_PERSONAL) }
            assertEquals("From Web", model.entry().text)
            assertEquals(marked, model.markers(other))
            service.drafts[existingRemote] = plainDraftDocument("")
            val deletion = SavedDraftMarker.currentOrder()
            assertNotNull(model.entry().pending)
            assertEquals(other, model.markers(other, deletion))

            delivery.complete(Unit)
            advanceUntilIdle()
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
    fun computerWithChromeProfileKeepsItsMarkerWhenAnOlderSendSucceeds() =
        checkReadOnlyReplacement(profileDraft(inQuote = false))

    @Test
    fun chromeProfileInAQuoteKeepsItsMarkerThroughRejectionAndRetry() =
        checkReadOnlyReplacement(profileDraft(inQuote = true), retry = true)

    private fun profileDraft(inQuote: Boolean): JsonObject {
        val computer =
            """{"type":"text","text":"@Work Mac","remoteDeviceId":"$CHAT_PERSONAL",
                "chromeProfiles":[{"profileId":"$CHAT_EVENT","name":"Work"}]}"""
        val part =
            if (inQuote)
                """{"type":"feedback","quote":"Try","eventId":"$CHAT_EVENT","note":[$computer]}"""
            else computer
        return Json.parseToJsonElement(
                """{"draftUserMessage":{"version":1,"parts":[$part]},"draftAttachments":null}""",
            )
            .jsonObject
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
            assertEquals(marked, model.markers(readOrder = SavedDraftMarker.currentOrder()))

            delivery.complete(Unit)
            advanceUntilIdle()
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
            assertEquals(other, model.markers(other, SavedDraftMarker.currentOrder()))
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
        delivery.complete(Unit)
        advanceUntilIdle()
        assertEquals("New draft", service.draftText())
        assertEquals(marked, model.markers(setOf(CHAT_IN_PROJECT)))
    }

    @Test
    fun rejectedSendKeepsTheMarkerUntilRetrySubmitsThatDraftAgain() = check { service, _, create ->
        service.drafts[existingRemote] = plainDraftDocument("Original")
        val beforeRead = SavedDraftMarker.currentOrder()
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
        val newerList = SavedDraftMarker.currentOrder()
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
            val staleRead = SavedDraftMarker.currentOrder()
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

internal class ChatComposerSendModelTest : ChatComposerModelTestFixture() {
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
            read.complete(Unit)
            advanceUntilIdle()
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
            val ready =
                textAttachmentRef(
                        id = "926dfbef-07ff-4e5d-9a76-89dd56f0f361",
                        path = "/artifacts/cc81471c8d954c6397aca8272bedd543.txt",
                    )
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
            assertEquals(
                result.map { it.reference?.part() },
                service.requests.single().userMessage.parts.drop(1),
            )
        }

    private class StorageGate {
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
        if (openNext != null) {
            runStep { model.open(openNext) }
        }
        return HeldFirstInput(model, receipt, threadId, ComposerTarget(threadId))
    }

    @Test
    fun fileReadFollowsOrKeepsTheFollowUpDependingOnWhereThePickerStarted() {
        fun verify(
            initial: ComposerTarget,
            openNext: ComposerTarget?,
            keepsInPicker: Boolean,
        ) {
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
            assertEquals(
                listOf("first.txt", "second.txt"),
                ready.attachments(existing).map { it.filename },
            )
            runStep { model.send(existing) }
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
            service.failFirstWrite({ httpError(503, retryAfter = 7) }) {
                assertEquals(listOf(threadId to it.clientEventId), service.observations)
            }
            service.read = { thread, event -> InputObservation(thread, event, Disposition.Queued) }
            val result = async {
                model.sendCustom(cardTarget, threadId) { listOf(textDraftPart("Direction")) }
            }
            runCurrent()
            val original = service.requests.single()
            val eventId = checkNotNull(original.clientEventId)
            advanceAndRun(6_999)
            assertEquals(listOf(original), service.requests)
            assertTrue(service.observations.isEmpty())
            advanceAndRun(1)
            assertEquals(listOf(original, original), service.requests)
            assertTrue(result.isCompleted)
            assertEquals(TextReceipt(threadId, eventId, Disposition.Queued), result.await())
        }

    @Test
    fun expiredDeduplicationWindowOnlyChecksTheOriginalInput() {
        val clock = TestTimeSource()
        checkOpened(sendClock = clock) { service, _, model ->
            service.write = { throw networkError() }
            editAndSend(model, existing, "retained request")
            clock += 30.days
            advanceAndRun(6_000)
            assertEquals(2, service.observations.size)
            assertEquals(1, service.requests.size)
        }
    }

    @Test
    fun definitiveRejectionClearsPendingAndPreservesANewerDraft() =
        checkOpened { service, _, model ->
            val response = service.gate()
            service.write = {
                response.await()
                throw httpError(422)
            }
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
            assertEquals(
                service.requests.map { it.clientEventId },
                model.messages().map { it.eventId },
            )
            runStep { gate.complete(Unit) }
            assertEquals(second, model.entry().receipt!!.eventId)
            assertEquals(Disposition.Accepted, model.entry().receipt!!.disposition)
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
            val options =
                DefaultModelOptions(
                    listOf(
                        DefaultModelChoice(
                            id = "current-model",
                            label = "Current model",
                            canSelect = true,
                            efforts = listOf(ModelEffort.LOW, ModelEffort.MEDIUM, ModelEffort.HIGH),
                            defaultEffort = ModelEffort.MEDIUM,
                            fastMultiplier = null,
                        ),
                    ),
                )
            val confirmed =
                DefaultModelPreference(
                    selectedModel = "current-model",
                    serviceTier = null,
                    modelSettings =
                        mapOf(
                            "current-model" to ModelSetting(ModelEffort.LOW),
                            "retired-model" to ModelSetting(ModelEffort.HIGH),
                        ),
                )
            val defaults = DefaultModelState(DefaultModelRecord(confirmed), options = options)
            model.edit(homeTarget, "Use the current model's effort")
            model.editDraftModel(homeTarget, defaults.draftDefaults())
            runStep { model.send(homeTarget, options) }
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
            assertTrue(service.creates.isEmpty())
            assertTrue(service.requests.isEmpty())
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
            sendToNewProject(model, projectTarget, "first prompt", "Interview notes")
            val request = service.firstInputs.single()
            assertEquals("Interview notes", (request.destination as NewProjectDest).name)
            service.firstWrite = { AcceptedInput(it.clientThreadId) }
            model = openModel(create, projectTarget, replace = true)
            assertEquals(listOf(request, request), service.firstInputs)
            assertEquals(request.clientThreadId, model.entry(projectTarget).createdThreadId)
            assertEquals("", service.draftText(workspaceDraft))
        }

    @Test
    fun lostFirstInputReceiptIsRecoveredFromTheOriginalStatus() =
        checkOpened(homeTarget) { service, store, model ->
            service.firstWrite = { throw networkError("lost acceptance") }
            sendToNewProject(model)
            val request = service.firstInputs.single()
            val project = request.destination as NewProjectDest
            service.read = { thread, event ->
                assertEquals(request.eventKey, thread to event)
                InputObservation(thread, event, Disposition.Queued)
            }
            advanceAndRun(3_000)
            assertEquals(listOf(request), service.firstInputs)
            assertEquals(request.clientThreadId, model.entry(homeTarget).createdThreadId)
            assertEquals(
                TextReceipt(request.clientThreadId, request.clientEventId, Disposition.Queued),
                model.entry(ComposerTarget(threadId = request.clientThreadId)).receipt,
            )
            assertEquals(
                mapOf(project.projectId to NewProjectChild(request.clientThreadId, project.name)),
                store.journal().awaitingProjectChildren,
            )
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

            val reopened = openModel(create, homeTarget, replace = true)
            reopened.acknowledgeProjectChildren(intent)
            assertTrue(store.journal().awaitingProjectChildren.isEmpty())
        }

    @Test
    fun ambiguousReplayConflictKeepsCheckingTheOriginalFirstInputAutomatically() =
        checkOpened(homeTarget) { service, _, model ->
            service.firstWrite = {
                if (service.firstInputs.size == 1) throw networkError("lost acceptance")
                throw httpError(409, "CONFLICT", retryAfter = 5)
            }
            service.read = { thread, event ->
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

            advanceAndRun(6_000)
            assertEquals(List(3) { request.eventKey }, service.observations)
            assertEquals(listOf(request, request), service.firstInputs)
            val confirmed = model.messages(request.clientThreadId).single()
            assertEquals(request.clientEventId, confirmed.eventId)
            assertFalse(confirmed.sending)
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
