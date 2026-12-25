package ai.okou.android.chat

import ai.okou.android.ComposerApiFixture
import ai.okou.android.R
import ai.okou.android.artifacts.LocalFileState
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.own
import ai.okou.android.runWithCleanups
import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.ViewModelStore
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals

internal fun emptyComposerMentionDirectory(): ComposerMentionDirectory =
    object : ComposerMentionDirectory {
        override fun catalog(destination: MentionDestination) =
            MutableStateFlow(ComposerMentionCatalog())

        override fun currentCatalog(destination: MentionDestination) = ComposerMentionCatalog()
    }

internal fun withDraftComposer(
    context: Context,
    root: File,
    draft: EditableComposerDraft = EditableComposerDraft(),
    wrapService: (ChatComposerService) -> ChatComposerService = { it },
    workspaceFiles: ComposerWorkspaceFiles? = null,
    mentionSource: ComposerMentions? = null,
    workflowCatalog: ComposerWorkflowCatalog? = null,
    block: (ChatComposerModel) -> Unit,
) {
    val fixture = ComposerApiFixture()
    var journal: ComposerJournalStore? = null
    val viewModels = ViewModelStore()
    runWithCleanups(
        { viewModels.clear() },
        { journal?.let { runBlocking { it.close() } } },
        { fixture.close() },
    ) {
        val store = ComposerJournalStore(context, root).also { journal = it }
        // Seed the tested attachment into the journal so ChatComposerOwner.restoreJournal()
        // retains its cache file when pruning unreferenced attachment files.
        assertEquals(
            ComposerCommit.Committed,
            runBlocking {
                store
                    .persist(
                        fixture.identity,
                        ComposerJournal(
                            format = CURRENT_COMPOSER_JOURNAL_FORMAT,
                            drafts = mapOf(ServerDraftTarget().key to draft),
                        ),
                    )
                    .await()
            },
        )
        val model =
            viewModels.own(
                "composer",
                ChatComposerModel(
                    wrapService(fixture.service),
                    store,
                    fixture.identity,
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
                ),
            )
        block(model)
    }
}

internal fun ChatComposerModel.writeStagedText(key: String, text: String): File =
    attachmentFile(key).apply {
        parentFile!!.mkdirs()
        writeText(text)
    }

internal fun ChatComposerModel.writeStagedBytes(key: String, bytes: ByteArray): File =
    attachmentFile(key).apply {
        parentFile!!.mkdirs()
        writeBytes(bytes)
    }

@Stable
internal class FakeComposerModelControls(
    mark: ComposerModelMark = ComposerModelMark.Default,
    label: String = "Auto",
    selectionKnown: Boolean = true,
    visible: Boolean = true,
    enabled: Boolean = true,
    opens: Boolean = true,
    needsAttention: Boolean = false,
    catalogUnavailable: Boolean = false,
    hasPicker: Boolean = true,
    listPageTitle: String = "Choose model",
    override val optionsOwner: Any? = Any(),
    var sendPolicy: DraftModelPolicy? = null,
) : ComposerModelControls {
    override var mark by mutableStateOf(mark)
    override var label by mutableStateOf(label)
    override var selectionKnown by mutableStateOf(selectionKnown)
    override var visible by mutableStateOf(visible)
    override var enabled by mutableStateOf(enabled)
    override var opens by mutableStateOf(opens)
    override var needsAttention by mutableStateOf(needsAttention)
    override var catalogUnavailable by mutableStateOf(catalogUnavailable)
    override var hasPicker by mutableStateOf(hasPicker)
    override var listPageTitle by mutableStateOf(listPageTitle)

    val optionsVisibilityEvents = mutableListOf<Boolean>()
    var resolveSendPolicyCalls = 0
    var lastPickerListPage: Boolean? = null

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
        SideEffect { lastPickerListPage = listPage }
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

internal data class FakeUnsupportedFileCall(
    val filename: String,
    val contentType: String,
    val size: Long?,
    val file: LocalFileState,
    val tooLarge: Boolean,
)

@Stable
internal class FakeComposerAttachmentPreviews(
    override val openUploaded: ((ChatAttachmentReference) -> Unit)? = null,
    renderUploadedThumbnail: Boolean = false,
    private val previewableLocalFile: (String, String) -> Boolean = { _, _ -> false },
) : ComposerAttachmentPreviews {
    val unsupportedCalls = mutableListOf<FakeUnsupportedFileCall>()
    val modalVisits = mutableListOf<ChatDraftPreviewVisit>()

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
        SideEffect { if (modalVisits.lastOrNull() !== visit) modalVisits += visit }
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
internal class FakeComposerDestinationPicker(
    initialProjects: Map<String, String> = emptyMap(),
    private val newProjectName: String = "Launch Plan",
) : ComposerDestinationPicker {
    var projects by mutableStateOf(initialProjects)
    private var openState by mutableStateOf(false)
    var openCalls = 0
    var dismissCalls = 0
    var lastSelected: DraftSendDestination? = null

    override val isOpen: Boolean
        get() = openState

    override fun open() {
        openCalls++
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
        SideEffect { lastSelected = selected }
        val projectId = selected.projectId
        val label =
            selected.projectName
                ?: if (projectId == null) stringResource(R.string.composer_no_project)
                else projects[projectId] ?: "Project"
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
        visible: Boolean,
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
internal class FakeComposerConversationHost(
    canStop: Boolean = false,
    stopping: Boolean = false,
    followup: String? = null,
) : ComposerConversationHost {
    override var canStop by mutableStateOf(canStop)
    override var stopping by mutableStateOf(stopping)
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
