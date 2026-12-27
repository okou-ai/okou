package ai.okou.android.chat

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.api.generated.CreateThreadRequest
import ai.okou.android.api.generated.CreatedThread
import ai.okou.android.api.generated.ProjectSkills
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.api.generated.SendRequestVariant4
import ai.okou.android.artifacts.LocalFileState
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.core.ui.R as UiR
import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.OpenableColumns
import android.view.DragEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.rules.TemporaryFolder

fun failingInputStream(): InputStream =
    object : InputStream() {
        override fun read(): Int = throw IOException("The file is unreadable")
    }

open class StubContentProvider : ContentProvider() {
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

class AttachmentMetadataProvider(
    private val type: String?,
    private val displayName: String?,
    private val size: Long?,
    private val streamTypes: Array<String>? = null,
    var failure: RuntimeException? = null,
) : StubContentProvider() {
    val getTypeCalls = AtomicInteger()
    val getStreamTypesCalls = AtomicInteger()
    val queryCalls = AtomicInteger()

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        queryCalls.incrementAndGet()
        failure?.let { throw it }
        return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
            addRow(arrayOf<Any?>(displayName, size))
        }
    }

    override fun getType(uri: Uri): String? {
        getTypeCalls.incrementAndGet()
        failure?.let { throw it }
        return type
    }

    override fun getStreamTypes(uri: Uri, mimeTypeFilter: String): Array<String>? {
        getStreamTypesCalls.incrementAndGet()
        return streamTypes
    }
}

fun findAndroidComposeView(root: View): View {
    if (root.javaClass.simpleName == "AndroidComposeView") return root
    if (root is ViewGroup) {
        for (index in 0 until root.childCount) {
            val found = runCatching { findAndroidComposeView(root.getChildAt(index)) }.getOrNull()
            if (found != null) return found
        }
    }
    error("AndroidComposeView not found")
}

private fun buildDragEvent(
    action: Int,
    x: Float,
    y: Float,
    description: ClipDescription?,
    clipData: ClipData?,
): DragEvent {
    val method =
        DragEvent::class
            .java
            .declaredMethods
            .filter { it.name == "obtain" && it.parameterCount >= 7 }
            .maxBy { it.parameterCount }
    method.isAccessible = true
    var intIndex = 0
    var floatIndex = 0
    val args =
        method.parameterTypes.map { type ->
            when (type) {
                Int::class.javaPrimitiveType -> if (intIndex++ == 0) action else 0
                Float::class.javaPrimitiveType ->
                    when (floatIndex++) {
                        0 -> x
                        1 -> y
                        else -> 0f
                    }
                Boolean::class.javaPrimitiveType -> false
                ClipDescription::class.java -> description
                ClipData::class.java -> clipData
                else -> null
            }
        }
    return method.invoke(null, *args.toTypedArray()) as DragEvent
}

fun focusedInputConnection(
    activity: Activity,
    editorInfo: EditorInfo = EditorInfo(),
): InputConnection =
    checkNotNull(
        checkNotNull(activity.window.decorView.findFocus()).onCreateInputConnection(editorInfo),
    )

fun InputConnection.commitImage(uri: Uri, label: String = "img", flags: Int = 0): Boolean =
    commitContent(
        InputContentInfo(uri, ClipDescription(label, arrayOf("image/png")), null),
        flags,
        null,
    )

fun dropPdf(
    activity: Activity,
    node: SemanticsNode,
    item: ClipData.Item,
): Boolean {
    val center =
        node.layoutInfo.coordinates.localToWindow(
            Offset(node.size.width / 2f, node.size.height / 2f),
        )
    val description = ClipDescription("drop", arrayOf("application/pdf"))
    val composeView = findAndroidComposeView(activity.window.decorView)
    return dispatchDrop(composeView, center, description, ClipData(description, item))
}

private fun dispatchDrop(
    composeView: View,
    center: Offset,
    description: ClipDescription,
    clip: ClipData,
): Boolean {
    fun send(action: Int, data: ClipData? = null) =
        composeView.dispatchDragEvent(buildDragEvent(action, center.x, center.y, description, data))
    send(DragEvent.ACTION_DRAG_STARTED)
    send(DragEvent.ACTION_DRAG_ENTERED)
    send(DragEvent.ACTION_DRAG_LOCATION)
    return send(DragEvent.ACTION_DROP, clip).also { send(DragEvent.ACTION_DRAG_ENDED) }
}

fun stubAttachmentService(
    upload: suspend (File, DraftChatAttachment) -> ChatAttachmentReference,
    save: suspend (ServerDraftTarget, String, List<ChatAttachmentReference>) -> Unit,
): ChatAttachmentService =
    object : ChatAttachmentService {
        override suspend fun uploadChatAttachment(
            file: File,
            attachment: DraftChatAttachment,
            progress: (Int) -> Unit,
        ) = upload(file, attachment)

        override suspend fun saveAttachmentDraft(
            target: ServerDraftTarget,
            text: String,
            attachments: List<ChatAttachmentReference>,
        ) = save(target, text, attachments)
    }

open class FakeDraftComposerService(
    override val attachmentService: ChatAttachmentService? =
        stubAttachmentService(
            upload = { _, attachment ->
                ChatAttachmentReference(
                    "id-${attachment.key}",
                    attachment.filename,
                    attachment.contentType,
                    attachment.size,
                )
            },
            save = { _, _, _ -> },
        ),
    override val templateService: ComposerTemplateService? = null,
    override val voiceService: VoiceService? =
        object : VoiceService {
            override suspend fun resolve(fileId: String): VoicePlaybackSource =
                error("Unexpected voice playback")

            override suspend fun readClip(file: File?, fileId: String?): ByteArray =
                error("Unexpected voice read")

            override suspend fun dictate(
                wav: ByteArray,
                text: String,
                start: Int,
                end: Int,
            ): String? = error("Unexpected voice dictation")
        },
    private val ready: Boolean = true,
) : ChatComposerService {
    override suspend fun projectSkills(projectId: String): ProjectSkills =
        error("No project skills in this fixture")

    override suspend fun newChatReady(): Boolean = ready

    override suspend fun composerDraft(target: ServerDraftTarget): ComposerDraft =
        plainDraftDocument("")

    override suspend fun saveComposerDraft(target: ServerDraftTarget, text: String) = Unit

    override suspend fun createThread(request: CreateThreadRequest): CreatedThread =
        CreatedThread(
            id = request.clientThreadId ?: "thread",
            projectId = request.projectId,
            title = null,
            createdAt = "2026-04-01T00:00:00.000Z",
            selectedModel = null,
            serviceTier = null,
        )

    override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput =
        AcceptedInput(checkNotNull(request.threadId))

    override suspend fun sendFirstInput(request: SendRequestVariant4): AcceptedInput =
        AcceptedInput(request.clientThreadId)

    override suspend fun observeInput(threadId: String, eventId: String): InputObservation =
        InputObservation(threadId, eventId, null)
}

val DefaultComposerFixtureIdentity =
    WorkspaceIdentity("https://composer.test/", "user-a", "session-a", "org-a")

fun emptyComposerMentionDirectory(): ComposerMentionDirectory =
    object : ComposerMentionDirectory {
        override fun observe(destination: MentionDestination) =
            ComposerMentionCatalogObservation(
                initial = ComposerMentionCatalog(),
                updates = emptyFlow(),
                currentProject = { null },
            )

        override fun containsProject(target: ComposerMentionTarget.Project) = false

        override fun containsChat(target: ComposerMentionTarget.Chat) = false
    }

interface DraftComposerFixture {
    val draftContext: Context
    val temporary: TemporaryFolder
}

fun DraftComposerFixture.withDraftComposer(
    draft: EditableComposerDraft = EditableComposerDraft(),
    wrapService: (ChatComposerService) -> ChatComposerService = { it },
    workspaceFiles: ComposerWorkspaceFiles? = null,
    mentionSource: ComposerMentions? = null,
    workflowCatalog: ComposerWorkflowCatalog? = null,
    identity: WorkspaceIdentity = DefaultComposerFixtureIdentity,
    block: (ChatComposerModel) -> Unit,
) {
    var journal: ComposerJournalStore? = null
    val viewModels = ViewModelStore()
    var testError: Throwable? = null
    try {
        val store = ComposerJournalStore(draftContext, temporary.root).also { journal = it }
        // Seed the tested attachment into the journal so ChatComposerOwner.restoreJournal()
        // retains its cache file when pruning unreferenced attachment files.
        assertEquals(
            ComposerCommit.Committed,
            runBlocking {
                store
                    .persist(
                        identity,
                        ComposerJournal(
                            format = CURRENT_COMPOSER_JOURNAL_FORMAT,
                            drafts = mapOf(ServerDraftTarget().key to draft),
                        ),
                    )
                    .await()
            },
        )
        val model =
            ViewModelProvider(
                viewModels,
                viewModelFactory {
                    initializer {
                        ChatComposerModel(
                            wrapService(FakeDraftComposerService()),
                            store,
                            identity,
                            { true },
                            {},
                            {},
                            mentionSource =
                                mentionSource
                                    ?: workspaceFiles?.let {
                                        ComposerMentions(
                                            directory = emptyComposerMentionDirectory(),
                                            loadComputers = null,
                                            loadArtifacts = null,
                                            invalidations = emptyFlow(),
                                            authorized = it.authorized,
                                            sessionFailure = it.onFailure,
                                        )
                                    },
                            workflowCatalog = workflowCatalog,
                            workspaceFiles = workspaceFiles,
                        )
                    }
                },
            )[ChatComposerModel::class.java]
        block(model)
    } catch (error: Throwable) {
        testError = error
        throw error
    } finally {
        var cleanupError: Throwable? = null
        for (step in
            listOf<() -> Unit>(
                { viewModels.clear() },
                { journal?.let { runBlocking { it.close() } } },
            )) {
            try {
                step()
            } catch (error: Throwable) {
                if (cleanupError == null) cleanupError = error
                else cleanupError.addSuppressed(error)
            }
        }
        val primary = testError
        if (primary != null) {
            cleanupError?.let(primary::addSuppressed)
        } else {
            cleanupError?.let { throw it }
        }
    }
}

fun ChatComposerModel.writeStagedText(key: String, text: String): File =
    attachmentFile(key).apply {
        parentFile!!.mkdirs()
        writeText(text)
    }

fun ChatComposerModel.writeStagedBytes(key: String, bytes: ByteArray): File =
    attachmentFile(key).apply {
        parentFile!!.mkdirs()
        writeBytes(bytes)
    }

@Stable
class FakeComposerModelControls(
    label: String = "Auto",
    enabled: Boolean = true,
    opens: Boolean = true,
    needsAttention: Boolean = false,
    catalogUnavailable: Boolean = false,
    listPageTitle: String = "Choose model",
    var sendPolicy: DraftModelPolicy? = null,
) : ComposerModelControls {
    override val optionsOwner = Any()
    override val mark = ComposerModelMark.Default
    override var label by mutableStateOf(label)
    override val selectionKnown = true
    override val visible = true
    override var enabled by mutableStateOf(enabled)
    override var opens by mutableStateOf(opens)
    override var needsAttention by mutableStateOf(needsAttention)
    override var catalogUnavailable by mutableStateOf(catalogUnavailable)
    override var listPageTitle by mutableStateOf(listPageTitle)

    val optionsVisibilityEvents = mutableListOf<Boolean>()
    var resolveSendPolicyCalls = 0

    override fun setOptionsVisible(visible: Boolean) {
        optionsVisibilityEvents += visible
    }

    override fun resolveSendPolicy(): DraftModelPolicy? {
        resolveSendPolicyCalls++
        return sendPolicy
    }

    @Composable
    override fun PickerContent(
        listPage: Boolean,
        openList: (Boolean) -> Unit,
        focusedModel: MutableState<String?>,
        backFocus: FocusRequester,
    ) {
        Column(Modifier.testTag(if (listPage) "fake-model-list-page" else "fake-model-page")) {
            Text(if (listPage) "Fake model list" else "Fake model settings: $label")
            if (!listPage) {
                Button(
                    onClick = { openList(true) },
                    modifier = Modifier.testTag("fake-model-open-list"),
                ) {
                    Text("Open list")
                }
            } else {
                Button(
                    onClick = {
                        focusedModel.value = "model-b"
                        openList(false)
                    },
                    modifier = Modifier.testTag("fake-model-pick-b"),
                ) {
                    Text("Pick Model B")
                }
            }
        }
    }
}

data class FakeUnsupportedFileCall(
    val filename: String,
    val contentType: String,
    val size: Long?,
    val file: LocalFileState,
    val tooLarge: Boolean,
)

@Stable
class FakeComposerAttachmentPreviews(
    override val hostDraftPreviewInRoute: Boolean = false,
    override val openUploaded: ((ChatAttachmentReference) -> Unit)? = null,
    renderUploadedThumbnail: Boolean = false,
    private val previewableLocalFile: (String, String) -> Boolean = { _, _ -> false },
) : ComposerAttachmentPreviews {
    val unsupportedCalls = mutableListOf<FakeUnsupportedFileCall>()

    override val uploadedImageThumbnail: UploadedAttachmentThumbnail? =
        if (renderUploadedThumbnail) {
            { reference, modifier ->
                Box(modifier.testTag("fake-uploaded-thumbnail-${reference.id}"))
            }
        } else null

    override fun canPreviewLocalFile(contentType: String, filename: String): Boolean =
        previewableLocalFile(contentType, filename)

    @Composable
    override fun UnsupportedFileSheet(
        filename: String,
        contentType: String,
        size: Long?,
        file: LocalFileState,
        tooLarge: Boolean,
        onClose: () -> Unit,
    ) {
        val call = FakeUnsupportedFileCall(filename, contentType, size, file, tooLarge)
        SideEffect { if (unsupportedCalls.lastOrNull() != call) unsupportedCalls += call }
        Box(
            Modifier.testTag("fake-unsupported-file-sheet").semantics {
                dismiss {
                    onClose()
                    true
                }
            },
        ) {
            Column {
                Text(
                    when {
                        tooLarge -> "Too large"
                        file is LocalFileState.Ready -> "Local file ready"
                        else -> "Preview unavailable"
                    },
                )
                Button(
                    onClick = onClose,
                    modifier = Modifier.testTag("fake-unsupported-file-close"),
                ) {
                    Text("Close")
                }
            }
        }
    }

    @Composable
    override fun ModalPreview(
        visit: ChatDraftPreviewVisit,
        attachments: List<DraftChatAttachment>,
        onClose: () -> Unit,
    ) {
        Box(Modifier.testTag("fake-modal-preview")) {
            Column {
                Text("Modal preview: ${visit.target.returnKey}")
                Button(onClick = onClose, modifier = Modifier.testTag("fake-modal-preview-close")) {
                    Text("Back")
                }
            }
        }
    }
}

@Stable
class FakeComposerDestinationPicker(
    private val projects: Map<String, String> = emptyMap(),
    private val newProjectName: String = "Launch Plan",
    private val defaultLabel: String = "No project",
) : ComposerDestinationPicker {
    private var openState by mutableStateOf(false)
    var dismissCalls = 0

    override val isOpen: Boolean
        get() = openState

    override fun open() {
        openState = true
    }

    override fun dismiss() {
        dismissCalls++
        openState = false
    }

    @Composable
    override fun destination(
        selected: DraftSendDestination,
        selectionEnabled: Boolean,
        onSelect: () -> Unit,
    ): ComposerDestination {
        val projectId = selected.projectId
        val label =
            selected.projectName
                ?: if (projectId == null) defaultLabel else projects[projectId] ?: "Project"
        return ComposerDestination(
            name = label,
            icon =
                when {
                    selected.projectName != null -> UiR.drawable.okou_ic_create_new_folder
                    projectId != null -> UiR.drawable.okou_ic_folder
                    else -> null
                },
            onSelect = onSelect,
            selectionEnabled = selectionEnabled,
            isProject = projectId != null || selected.projectName != null,
        )
    }

    @Composable
    override fun Overlay(
        selected: DraftSendDestination,
        unavailable: Boolean,
        visible: Boolean,
        onFolderAccessLost: (ProjectFolder) -> Unit,
        onSelect: (DraftSendDestination) -> Unit,
    ) {
        if (!visible || !openState) return
        Dialog(onDismissRequest = { openState = false }) {
            Column(Modifier.testTag("fake-destination-overlay")) {
                Button(
                    onClick = {
                        onSelect(DraftSendDestination())
                        openState = false
                    },
                    modifier = Modifier.testTag("fake-destination-outside"),
                ) {
                    Text("Outside projects")
                }
                projects.forEach { (id, name) ->
                    Button(
                        onClick = {
                            onSelect(DraftSendDestination(projectId = id))
                            openState = false
                        },
                        modifier = Modifier.testTag("fake-destination-project-$id"),
                    ) {
                        Text(name)
                    }
                }
                Button(
                    onClick = {
                        onSelect(DraftSendDestination(projectName = newProjectName))
                        openState = false
                    },
                    modifier = Modifier.testTag("fake-destination-name-new"),
                ) {
                    Text("Name $newProjectName")
                }
                Button(
                    onClick = { openState = false },
                    modifier = Modifier.testTag("fake-destination-dismiss"),
                ) {
                    Text("Dismiss destination")
                }
            }
        }
    }
}

@Stable
class FakeComposerConversationHost(
    followup: String? = null,
) : ComposerConversationHost {
    override var canStop by mutableStateOf(false)
    override var stopping by mutableStateOf(false)
    override var followup by mutableStateOf(followup)

    var stopCalls = 0
    var activeEditor: (() -> ChatComposerModel?)? = null
        private set

    var changeModel: (() -> Unit)? = null
        private set

    override fun stop() {
        stopCalls++
    }

    override fun bindEditor(activeEditor: (() -> ChatComposerModel?)?, changeModel: (() -> Unit)?) {
        this.activeEditor = activeEditor
        this.changeModel = changeModel
    }
}

@Stable
class FakeComposerVoicePlayback : ComposerVoicePlayback {
    private var captureOwner by mutableStateOf<Any?>(null)

    override val isRecording: Boolean
        get() = captureOwner != null

    override fun beginCapture(owner: Any) {
        captureOwner = owner
    }

    override fun endCapture(owner: Any) {
        if (captureOwner === owner) captureOwner = null
    }

    override fun stopPlayback() {
        captureOwner = null
    }

    @Composable
    override fun DraftClip(
        fileIds: List<String>,
        localFile: File?,
        durationSeconds: Int?,
        modifier: Modifier,
        enabled: Boolean,
        onRetry: (() -> Unit)?,
    ) {
        val interactive = LocalDestinationInteractive.current
        val label = if (onRetry != null) "Retry voice recording" else "Play voice recording"
        val clipEnabled =
            enabled &&
                (onRetry != null || !isRecording && (fileIds.isNotEmpty() || localFile != null))
        Box(
            modifier
                .widthIn(max = 136.dp)
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(
                    enabled = clipEnabled,
                    role = Role.Button,
                    onClick = { if (interactive) onRetry?.invoke() },
                )
                .testTag("voice-clip")
                .semantics { contentDescription = label },
        ) {
            Text(durationSeconds?.toString().orEmpty())
        }
    }
}
