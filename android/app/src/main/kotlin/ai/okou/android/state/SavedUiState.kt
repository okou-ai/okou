package ai.okou.android.state

import ai.okou.android.CommittedSearchInput
import ai.okou.android.DirectoryReturnFocus
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.artifacts.ArtifactDocumentChatOrigin
import ai.okou.android.artifacts.ArtifactFilter
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPreviewMode
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.artifacts.MAX_SAVED_ARTIFACT_LINK_CHARS
import ai.okou.android.artifacts.isInMemoryOnlyArtifactLink
import ai.okou.android.artifacts.previewMode
import ai.okou.android.chat.ComposerProjectNameInputLimit
import ai.okou.android.chat.ConversationAnchor
import ai.okou.android.chat.ConversationCodeTarget
import ai.okou.android.chat.ConversationCodeVisit
import ai.okou.android.chat.ConversationFindTarget
import ai.okou.android.chat.ConversationFindVisit
import ai.okou.android.chat.ConversationLinkPosition
import ai.okou.android.chat.ConversationLinkSource
import ai.okou.android.chat.ProjectCreationEditor
import ai.okou.android.chat.SearchMessageAnchor
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.hasPendingSearchText
import ai.okou.android.nextPaneFeedbackOrder
import android.os.SystemClock
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import okio.ByteString.Companion.decodeHex

/**
 * Saved values are restoration metadata. Documents and pending writes belong to their data owner.
 */
internal sealed interface WorkspaceTarget {
    data object List : WorkspaceTarget

    data object ForYou : WorkspaceTarget

    data class Chat(val id: String) : WorkspaceTarget

    data class NewChat(val projectId: String?) : WorkspaceTarget
}

internal enum class SettingsDestination {
    Overview,
    Instructions,
    ModelAccounts,
    ModelUsage,
    CreditBalance,
    Account,
    ProactiveServices,
    BuiltInTools,
    DeveloperOptions,
    FeatureSwitches,
    OpenSourceLicenses,
    OpenSourceLicenseDetail,
}

internal enum class SearchRoute {
    Closed,
    Open,
    OpenBeforeLink,
    ReturnOnBack;

    val isOpen: Boolean
        get() = this == Open || this == OpenBeforeLink
}

@Composable
internal fun rememberUpdateDetailsOpen(): MutableState<Boolean> = rememberSaveable {
    mutableStateOf(false)
}

@Composable
internal fun rememberSettingsFlag(): MutableState<Boolean> = rememberSaveable {
    mutableStateOf(false)
}

@Composable
internal fun rememberSettingsChoiceFocus(): MutableState<String?> = rememberSaveable {
    mutableStateOf(null)
}

@Composable
internal fun rememberSettingsReturnFocus(): MutableState<SettingsDestination?> = rememberSaveable {
    mutableStateOf(null)
}

@Composable
internal fun rememberWorkspaceSwitchTarget(): MutableState<String?> = rememberSaveable {
    mutableStateOf(null)
}

@Composable
internal fun rememberWorkspacePresentationState(): SaveableStateHolder =
    rememberSaveableStateHolder()

internal enum class ForYouFocusReturn {
    Source,
    Feedback,
    Direction,
}

@Composable
internal fun rememberForYouFocusReturn(): MutableState<ForYouFocusReturn?> = rememberSaveable {
    mutableStateOf(null)
}

@Composable
internal fun rememberForYouEntryReturn(): MutableState<Boolean> = rememberSaveable {
    mutableStateOf(false)
}

@Composable
internal fun rememberForYouCardPositions() =
    rememberRecentPageState(SavedStatePolicy.FOR_YOU_CARD_STATES, saveOnlyOpened = true)

@Composable
internal fun rememberForYouEditorState() =
    rememberRecentPageState(SavedStatePolicy.FOR_YOU_CARD_STATES)

internal sealed interface ComposerDestinationPanel {
    data object Picker : ComposerDestinationPanel

    data class NewProject(val editor: ProjectCreationEditor) : ComposerDestinationPanel
}

private val ComposerDestinationPanelSaver =
    listSaver<ComposerDestinationPanel?, Any>(
        save = { panel ->
            when (panel) {
                null -> emptyList()
                ComposerDestinationPanel.Picker -> listOf(true)
                is ComposerDestinationPanel.NewProject -> {
                    val field = panel.editor.field
                    val name = field.input.text.toString()
                    if (name.length > ComposerProjectNameInputLimit) emptyList()
                    else {
                        val selection = field.focusedSelection
                        listOf(
                            name,
                            selection.start.coerceIn(0, name.length),
                            selection.end.coerceIn(0, name.length),
                            field.overlongSubmission == name.trim(),
                        )
                    }
                }
            }
        },
        restore = { saved ->
            when (val name = saved.firstOrNull()) {
                true -> ComposerDestinationPanel.Picker
                is String ->
                    if (name.length > ComposerProjectNameInputLimit) null
                    else {
                        val start =
                            (saved.getOrNull(1) as? Int ?: name.length).coerceIn(0, name.length)
                        val end = (saved.getOrNull(2) as? Int ?: start).coerceIn(0, name.length)
                        val editor =
                            ProjectCreationEditor(
                                restoreFocus = false,
                                initialName = name,
                                initialSelection = TextRange(start, end),
                            )
                        if (saved.getOrNull(3) == true) editor.field.submitProjectName()
                        ComposerDestinationPanel.NewProject(editor)
                    }
                else -> null
            }
        },
    )

@Composable
internal fun rememberComposerDestinationPanel(
    targetKey: String,
): MutableState<ComposerDestinationPanel?> =
    key(targetKey) {
        rememberSaveable(stateSaver = ComposerDestinationPanelSaver) {
            mutableStateOf<ComposerDestinationPanel?>(null)
        }
    }

internal data class UploadedAttachmentReturn(
    val selection: TextRange,
    val focused: Boolean,
    val keyboard: Boolean,
)

@Composable
internal fun rememberUploadedAttachmentReturn(
    targetKey: String,
): MutableState<UploadedAttachmentReturn?> =
    rememberSaveable(
        targetKey,
        stateSaver =
            listSaver<UploadedAttachmentReturn?, Any>(
                save = { value ->
                    value?.let {
                        listOf(it.selection.start, it.selection.end, it.focused, it.keyboard)
                    } ?: emptyList()
                },
                restore = {
                    if (it.isEmpty()) null
                    else
                        UploadedAttachmentReturn(
                            TextRange(it[0] as Int, it[1] as Int),
                            it[2] as Boolean,
                            it[3] as Boolean,
                        )
                },
            ),
    ) {
        mutableStateOf<UploadedAttachmentReturn?>(null)
    }

@Composable
internal fun rememberConversationQueueFlag(threadId: String?): MutableState<Boolean> =
    key(threadId) { rememberSaveable { mutableStateOf(false) } }

@Composable
internal fun rememberConversationShareFocus(threadId: String?): MutableState<Boolean> =
    key(threadId) { rememberSaveable { mutableStateOf(false) } }

internal data class ConversationSharePosition(
    val key: String?,
    val index: Int,
    val offset: Int,
    val selectionPresented: Boolean = false,
)

@Composable
internal fun rememberConversationSharePosition(): MutableState<ConversationSharePosition?> =
    rememberSaveable(
        stateSaver =
            listSaver<ConversationSharePosition?, Any>(
                save = { position ->
                    position
                        ?.let {
                            listOf(it.key.orEmpty(), it.index, it.offset, it.selectionPresented)
                        }
                        .orEmpty()
                },
                restore = { saved ->
                    saved
                        .takeIf { it.isNotEmpty() }
                        ?.let {
                            ConversationSharePosition(
                                (it[0] as String).ifEmpty { null },
                                it[1] as Int,
                                it[2] as Int,
                                it[3] as Boolean,
                            )
                        }
                },
            ),
    ) {
        mutableStateOf(null)
    }

internal data class AttachmentPickerSelection(
    val draftKey: String,
    val targetKey: String,
    val replacing: String?,
)

@Composable
internal fun rememberAttachmentPickerSelection(): MutableState<AttachmentPickerSelection?> =
    rememberSaveable(
        stateSaver =
            listSaver<AttachmentPickerSelection?, String>(
                save = { selection ->
                    if (selection == null) emptyList()
                    else
                        listOf(
                            selection.draftKey,
                            selection.targetKey,
                            selection.replacing.orEmpty(),
                        )
                },
                restore = { values ->
                    values.firstOrNull()?.let {
                        AttachmentPickerSelection(it, values[1], values[2].ifEmpty { null })
                    }
                },
            ),
    ) {
        mutableStateOf(null)
    }

internal data class PendingCameraCapture(
    val workspaceKey: String,
    val draftKey: String,
    val targetKey: String,
    val captureId: String,
    val filename: String,
    val captured: Boolean = false,
)

@Composable
internal fun rememberPendingCameraCapture(): MutableState<PendingCameraCapture?> =
    rememberSaveable(
        stateSaver =
            listSaver<PendingCameraCapture?, String>(
                save = { pending ->
                    if (pending == null) emptyList()
                    else
                        listOf(
                            pending.workspaceKey,
                            pending.draftKey,
                            pending.targetKey,
                            pending.captureId,
                            pending.filename,
                            pending.captured.toString(),
                        )
                },
                restore = { values ->
                    val captured = values.getOrNull(5)?.toBooleanStrictOrNull()
                    if (
                        values.size == 6 &&
                            captured != null &&
                            values.take(5).all { it.isNotEmpty() }
                    ) {
                        PendingCameraCapture(
                            workspaceKey = values[0],
                            draftKey = values[1],
                            targetKey = values[2],
                            captureId = values[3],
                            filename = values[4],
                            captured = captured,
                        )
                    } else null
                },
            ),
    ) {
        mutableStateOf(null)
    }

@Composable
internal fun rememberDraftAttachmentPreview(): MutableState<String?> = rememberSaveable {
    mutableStateOf(null)
}

@Composable
internal fun rememberLocalFileSaveTarget(): MutableState<String?> = rememberSaveable {
    mutableStateOf(null)
}

@Composable
internal fun rememberDraftAttachmentsOpen(): MutableState<Boolean> = rememberSaveable {
    mutableStateOf(false)
}

internal data class ChatConnectorVisit(
    val composerKey: String,
    val slug: String?,
    val accountId: String?,
    val openPermissions: Boolean = false,
)

@Composable
internal fun rememberChatConnectorVisit(): MutableState<ChatConnectorVisit?> =
    rememberSaveable(
        stateSaver =
            listSaver<ChatConnectorVisit?, String>(
                save = { visit ->
                    if (visit == null) emptyList()
                    else
                        listOf(
                            visit.composerKey,
                            visit.slug.orEmpty(),
                            visit.accountId.orEmpty(),
                            visit.openPermissions.toString(),
                        )
                },
                restore = { values ->
                    values.firstOrNull()?.let {
                        ChatConnectorVisit(
                            it,
                            values[1].ifEmpty { null },
                            values[2].ifEmpty { null },
                            values.getOrNull(3) == "true",
                        )
                    }
                },
            ),
    ) {
        mutableStateOf(null)
    }

@Composable
internal fun rememberConnectorPermissionsOpen(slug: String): MutableState<Boolean> =
    rememberSaveable(slug) { mutableStateOf(false) }

internal enum class ComposerOptionsPage {
    Closed,
    Options,
    Connectors,
    ConnectorAccounts,
    Model,
    Workflow,
}

internal data class ComposerOptionsPresentation(
    val page: ComposerOptionsPage = ComposerOptionsPage.Closed,
    val restoreEditor: Boolean = false,
    val restoreKeyboard: Boolean = false,
    val returnAccount: String? = null,
    val connectorSlug: String? = null,
    val directModel: Boolean = false,
)

@Composable
internal fun rememberComposerOptions(targetKey: String): MutableState<ComposerOptionsPresentation> =
    rememberSaveable(
        targetKey,
        stateSaver =
            listSaver<ComposerOptionsPresentation, Any>(
                save = { value ->
                    listOf(
                        value.page.name,
                        value.restoreEditor,
                        value.restoreKeyboard,
                        value.returnAccount ?: "-",
                        value.connectorSlug.orEmpty(),
                        value.directModel,
                    )
                },
                restore = { values ->
                    ComposerOptionsPresentation(
                        ComposerOptionsPage.valueOf(values[0] as String),
                        values[1] as Boolean,
                        values[2] as Boolean,
                        (values[3] as String).takeIf { it != "-" },
                        (values.getOrNull(4) as? String)?.takeIf { it.isNotEmpty() },
                        values.getOrNull(5) == true,
                    )
                },
            ),
    ) {
        mutableStateOf(ComposerOptionsPresentation())
    }

@Composable
internal fun rememberDismissedComposerOptions(): MutableState<List<String>> =
    rememberSaveable(
        stateSaver =
            listSaver<List<String>, String>(
                save = { it.takeLast(SavedStatePolicy.CONVERSATION_STATES) },
                restore = { it.takeLast(SavedStatePolicy.CONVERSATION_STATES) },
            ),
    ) {
        mutableStateOf(emptyList())
    }

internal data class WorkflowConnectorVisit(val slug: String, val ruleId: String?)

@Composable
internal fun rememberWorkflowConnectorVisit(): MutableState<WorkflowConnectorVisit?> =
    rememberSaveable(
        stateSaver =
            listSaver<WorkflowConnectorVisit?, String>(
                save = { visit ->
                    if (visit == null) emptyList() else listOf(visit.slug, visit.ruleId.orEmpty())
                },
                restore = { values ->
                    values.firstOrNull()?.let {
                        WorkflowConnectorVisit(it, values[1].ifEmpty { null })
                    }
                },
            ),
    ) {
        mutableStateOf(null)
    }

internal class ConnectorDirectoryState(
    slug: String? = null,
    category: String? = null,
    connected: Boolean = false,
) {
    var slug by mutableStateOf(slug)
    var category by mutableStateOf(category)
    var connected by mutableStateOf(connected)

    fun reset() {
        slug = null
        category = null
        connected = false
    }
}

@Composable
internal fun rememberConnectorDirectory(initialSlug: String? = null): ConnectorDirectoryState =
    rememberSaveable(
        initialSlug,
        saver =
            listSaver<ConnectorDirectoryState, Any>(
                save = { listOf(it.slug.orEmpty(), it.category.orEmpty(), it.connected) },
                restore = {
                    ConnectorDirectoryState(
                        (it[0] as String).ifEmpty { null },
                        (it[1] as String).ifEmpty { null },
                        it[2] as Boolean,
                    )
                },
            ),
    ) {
        ConnectorDirectoryState(slug = initialSlug)
    }

@Composable
internal fun rememberUpdateWorkspaceState(): SaveableStateHolder = rememberSaveableStateHolder()

/** Evict closed visits after their provider has saved the last frame and detached. */
internal class WorkspacePageState(private val holder: SaveableStateHolder) {
    private val mounted = mutableSetOf<String>()

    fun removeState(key: String) {
        if (key !in mounted) holder.removeState(key)
    }

    @Composable
    fun Content(key: String, retain: () -> Boolean, content: @Composable () -> Unit) {
        val shouldRetain by rememberUpdatedState(retain)
        DisposableEffect(this, key) {
            mounted.add(key)
            onDispose {
                mounted.remove(key)
                if (!shouldRetain()) holder.removeState(key)
            }
        }
        holder.SaveableStateProvider(key, content)
    }
}

@Composable
internal fun rememberWorkspacePageState(): WorkspacePageState {
    val holder = rememberSaveableStateHolder()
    return remember(holder) { WorkspacePageState(holder) }
}

@Composable
internal fun rememberWorkflowEditorReturnFocus(
    workflowId: String?,
    tab: WorkflowTab,
): MutableState<String?> = rememberSaveable(workflowId, tab) { mutableStateOf(null) }

@Composable
internal fun rememberEarlierRepliesExpanded() = rememberSaveable { mutableStateOf(false) }

private const val MAX_SAVED_SEARCH_QUERY_CHARS = 256

@Composable
internal fun rememberLicenseDetailId(): MutableState<String?> = rememberSaveable {
    mutableStateOf(null)
}

@Composable
internal fun rememberLicenseSearchInput(): CommittedSearchInput =
    rememberSaveable(
        saver =
            listSaver(
                save = { input: CommittedSearchInput ->
                    val query = input.savedQuery()
                    if (query.text.length <= MAX_SAVED_SEARCH_QUERY_CHARS) {
                        listOf(query.text, query.selection.start, query.selection.end)
                    } else emptyList()
                },
                restore = { values ->
                    CommittedSearchInput(
                        values[0] as String,
                        TextRange(values[1] as Int, values[2] as Int),
                    )
                },
            ),
    ) {
        CommittedSearchInput()
    }

internal data class SearchResultAnchor(val key: String, val offset: Int, val index: Int)

private data class WorkspaceSearchScope(
    val keyword: String,
    val type: WorkspaceSearchType,
    val startedAt: WorkspaceSearchScopeStart? = null,
)

private class WorkspaceSearchScopeStart(val uptimeMillis: Long, private val clock: () -> Long) :
    TimeMark {
    override fun elapsedNow() = (clock() - uptimeMillis).milliseconds
}

internal class ChatSearchState(
    initialQuery: String = "",
    initialSelection: TextRange = TextRange(initialQuery.length),
    anchor: SearchResultAnchor? = null,
    type: WorkspaceSearchType = WorkspaceSearchType.All,
    restoredScopeStartMillis: Long? = null,
    private val uptimeMillis: () -> Long = SystemClock::uptimeMillis,
) {
    private val queryInput = CommittedSearchInput(initialQuery, initialSelection)
    private var scope by
        mutableStateOf(
            WorkspaceSearchScope(
                initialQuery.trim(),
                type,
                restoredScopeStartMillis?.let { WorkspaceSearchScopeStart(it, uptimeMillis) },
            ),
        )
    val input: TextFieldState
        get() = queryInput.state

    val keyword: String
        get() = scope.keyword

    val hasPendingInput: Boolean
        get() = hasPendingSearchText(input.text, input.composition, keyword)

    val type: WorkspaceSearchType
        get() = scope.type

    val scopeStartedAt: TimeMark?
        get() = scope.startedAt

    fun savedScopeStartMillis(): Long? = scope.startedAt?.uptimeMillis

    private fun markScopeStart() = WorkspaceSearchScopeStart(uptimeMillis(), uptimeMillis)

    val position = LazyListState()
    var pendingAnchor by mutableStateOf(anchor)
        private set

    val returnFocus = DirectoryReturnFocus()

    var directoryCardReturnType by mutableStateOf<WorkspaceSearchType?>(null)
        private set

    fun rememberDirectoryCard(type: WorkspaceSearchType) {
        directoryCardReturnType = type
    }

    fun clearDirectoryCardReturn() {
        directoryCardReturnType = null
    }

    val readAnnouncements = PaneReadAnnouncements()
    var readFailureRound by mutableStateOf<Long?>(null)
        private set

    fun updateReadFailure(visible: Boolean) {
        if (!visible) readFailureRound = null
        else if (readFailureRound == null) readFailureRound = nextPaneFeedbackOrder()
    }

    fun onComposingChange(active: Boolean) = queryInput.onComposingChange(active)

    fun commitQuery(value: String) {
        queryInput.commit(value)
        val nextKeyword = value.trim()
        if (keyword != nextKeyword) {
            scope = scope.copy(keyword = nextKeyword, startedAt = markScopeStart())
            clearDirectoryCardReturn()
            resetPosition()
        }
    }

    fun selectType(value: WorkspaceSearchType) {
        if (type == value) return
        scope = scope.copy(type = value, startedAt = markScopeStart())
        if (value != WorkspaceSearchType.All) clearDirectoryCardReturn()
        resetPosition()
    }

    fun clearQuery() {
        queryInput.clear()
        commitQuery("")
    }

    fun returnToResult(key: String, inputMode: InputMode) {
        cancelComposition()
        pendingAnchor = savedAnchor()
        returnFocus.returningFrom(
            key,
            inputMode,
            keyboardOnly = false,
            previousIndex =
                position.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }?.index,
        )
    }

    fun savedQuery(): TextFieldValue = queryInput.savedQuery()

    fun restoreQuery(text: String, selection: TextRange = TextRange(text.length)) {
        input.edit {
            replace(0, length, text)
            this.selection = selection
        }
        commitQuery(text)
    }

    fun adoptFrom(other: ChatSearchState) {
        clearDirectoryCardReturn()
        val saved = other.savedQuery()
        restoreQuery(saved.text, saved.selection)
        scope =
            WorkspaceSearchScope(
                other.keyword,
                other.type,
                other.savedScopeStartMillis()?.let { WorkspaceSearchScopeStart(it, uptimeMillis) },
            )
        pendingAnchor = other.savedAnchor()
        val pendingReturn = other.returnFocus.pending
        if (pendingReturn != null) {
            returnFocus.returningFrom(
                pendingReturn.rowKey,
                pendingReturn.inputMode,
                keyboardOnly = false,
                previousIndex = pendingReturn.previousIndex,
                rowOffset = pendingReturn.rowOffset,
            )
        } else {
            returnFocus.cancel()
        }
        readFailureRound = null
        position.requestScrollToItem(
            other.position.firstVisibleItemIndex,
            other.position.firstVisibleItemScrollOffset,
        )
    }

    private fun resetPosition() {
        readFailureRound = null
        pendingAnchor = null
        returnFocus.cancel()
        position.requestScrollToItem(0)
    }

    fun cancelComposition() = queryInput.cancelComposition()

    fun restorePosition(index: Int?) {
        val anchor = pendingAnchor ?: return
        if (index != null) position.requestScrollToItem(index, anchor.offset)
        pendingAnchor = null
    }

    fun savedAnchor(): SearchResultAnchor? {
        pendingAnchor?.let {
            return it
        }
        return position.layoutInfo.visibleItemsInfo
            .firstOrNull { it.index == position.firstVisibleItemIndex }
            ?.let { item ->
                (item.key as? String)?.let {
                    SearchResultAnchor(it, position.firstVisibleItemScrollOffset, item.index)
                }
            }
    }
}

// Keep absent metadata out of the Activity Bundle, especially in nested return histories.
private fun savedRecord(vararg fields: Pair<String, Any?>): HashMap<String, Any> =
    HashMap<String, Any>().apply {
        for ((key, value) in fields) {
            if (value != null) put(key, value)
        }
    }

// A closing pane can still be drawing the previous visit after navigation resets Search.
internal class ChatSearchHost(
    private val initialType: WorkspaceSearchType,
    private val uptimeMillis: () -> Long,
    restored: ChatSearchState? = null,
) {
    var visit by mutableStateOf(restored ?: newVisit())
        private set

    fun reset() {
        visit = newVisit()
    }

    private fun newVisit() = ChatSearchState(type = initialType, uptimeMillis = uptimeMillis)
}

@Composable
internal fun rememberChatSearchHost(
    initialType: WorkspaceSearchType = WorkspaceSearchType.All,
    uptimeMillis: () -> Long = SystemClock::uptimeMillis,
): ChatSearchHost {
    val inputMode = LocalInputModeManager.current
    return rememberSaveable(
        saver =
            Saver<ChatSearchHost, Map<*, *>>(
                save = { host ->
                    val search = host.visit
                    val query = search.savedQuery()
                    if (query.text.length <= MAX_SAVED_SEARCH_QUERY_CHARS) {
                        val anchor = search.savedAnchor()
                        val request = search.returnFocus.pending
                        savedRecord(
                            "text" to query.text,
                            "selectionStart" to query.selection.start,
                            "selectionEnd" to query.selection.end,
                            "anchorKey" to anchor?.key,
                            "anchorOffset" to anchor?.offset,
                            "type" to search.type.name,
                            "returnKey" to request?.rowKey,
                            "anchorIndex" to anchor?.index,
                            "returnByKeyboard" to (request?.inputMode == InputMode.Keyboard),
                            "scopeStartMillis" to search.savedScopeStartMillis(),
                        )
                    } else if (search.type != initialType) {
                        savedRecord("type" to search.type.name)
                    } else null
                },
                restore = { fields ->
                    ChatSearchState(
                            initialQuery = (fields["text"] as? String).orEmpty(),
                            initialSelection =
                                TextRange(
                                    fields["selectionStart"] as? Int ?: 0,
                                    fields["selectionEnd"] as? Int ?: 0,
                                ),
                            anchor =
                                (fields["anchorKey"] as? String)?.takeIf(String::isNotEmpty)?.let {
                                    SearchResultAnchor(
                                        it,
                                        fields["anchorOffset"] as? Int ?: 0,
                                        fields["anchorIndex"] as? Int ?: 0,
                                    )
                                },
                            type =
                                WorkspaceSearchType.entries.firstOrNull {
                                    it.name == fields["type"]
                                } ?: initialType,
                            // The workspace's in-flight read can outlive this Activity.
                            restoredScopeStartMillis =
                                (fields["scopeStartMillis"] as? Long)?.takeIf {
                                    it in 0L..uptimeMillis()
                                },
                            uptimeMillis = uptimeMillis,
                        )
                        .also { search ->
                            val mode =
                                when (fields["returnByKeyboard"] as? Boolean) {
                                    true -> InputMode.Keyboard
                                    false -> InputMode.Touch
                                    null -> inputMode.inputMode
                                }
                            val target = (fields["returnKey"] as? String)?.ifEmpty { null }
                            search.returnFocus.returningFrom(target, mode, keyboardOnly = false)
                        }
                        .let { ChatSearchHost(initialType, uptimeMillis, it) }
                },
            ),
    ) {
        ChatSearchHost(initialType, uptimeMillis)
    }
}

internal data class WorkspaceNavigation(
    val target: WorkspaceTarget = WorkspaceTarget.List,
    val settings: SettingsDestination? = null,
    val search: SearchRoute = SearchRoute.Closed,
    val artifacts: ArtifactsDestination? = null,
    val chatResourcesId: String? = null,
    val chatArtifactLink: String? = null,
    val chatArtifactFocusKey: String? = null,
    val searchMessageAnchor: SearchMessageAnchor? = null,
    val forYouReturnThread: String? = null,
    val settingsReturnDirectly: Boolean = false,
)

internal const val RetainedExternalImagePreview = "external-image"

// Only the in-memory preview owner retains external, capability, or oversized URLs across
// recreation.
private fun String.restorableArtifactLink() =
    if (isInMemoryOnlyArtifactLink()) RetainedExternalImagePreview else this

internal fun WorkspaceNavigation.inlineArtifactPageKey(): String? =
    chatArtifactLink?.restorableArtifactLink()?.let { "chat-artifact-link:$it" }

internal data class ArtifactsDestination(
    val sourceId: String? = null,
    val searchResultId: String? = null,
    val searchResultMode: ArtifactPreviewMode = ArtifactPreviewMode.Standard,
    val documentOrigin: ArtifactDocumentChatOrigin? = null,
)

internal data class ConversationLinkReturn(
    val navigation: WorkspaceNavigation,
    val threadId: String,
    val source: ConversationLinkSource,
    val fromPreview: Boolean = false,
    val preview: ArtifactPreviewVisit? = null,
    val documentOrigin: ArtifactDocumentChatOrigin? = null,
)

private const val MAX_SAVED_DOCUMENT_REVISION_HEX_CHARS = 128

private fun ArtifactDocumentChatOrigin.savedFields(): HashMap<String, Any>? {
    if (artifactId.isEmpty() || artifactId.isInMemoryOnlyArtifactLink()) return null
    val revHex = revision?.hex()?.takeIf { it.length <= MAX_SAVED_DOCUMENT_REVISION_HEX_CHARS }
    val focus = openingFocus?.takeIf {
        it.isNotEmpty() && it.length <= MAX_SAVED_ARTIFACT_LINK_CHARS
    }
    return savedRecord(
        "id" to artifactId,
        "rev" to revHex,
        "focus" to focus,
    )
}

private fun restoreDocumentChatOrigin(raw: Any?): ArtifactDocumentChatOrigin? {
    val fields = raw as? Map<*, *> ?: return null
    val id =
        (fields["id"] as? String)?.takeIf { it.isNotEmpty() && !it.isInMemoryOnlyArtifactLink() }
            ?: return null
    val revHex =
        (fields["rev"] as? String)?.takeIf {
            it.isNotEmpty() && it.length <= MAX_SAVED_DOCUMENT_REVISION_HEX_CHARS
        }
    val revision = revHex?.let { runCatching { it.decodeHex() }.getOrNull() }
    val focus =
        (fields["focus"] as? String)?.takeIf {
            it.isNotEmpty() && it.length <= MAX_SAVED_ARTIFACT_LINK_CHARS
        }
    return ArtifactDocumentChatOrigin(
        artifactId = id,
        revision = revision,
        openingFocus = focus,
    )
}

@Composable
internal fun rememberWorkspaceNavigation(
    initialTarget: WorkspaceTarget = WorkspaceTarget.List,
): MutableState<WorkspaceNavigation> =
    rememberSaveable(
        stateSaver =
            Saver<WorkspaceNavigation, Map<*, *>>(
                save = { it.savedFields() },
                restore = ::restoreWorkspaceNavigation,
            ),
    ) {
        mutableStateOf(WorkspaceNavigation(target = initialTarget))
    }

@Composable
internal fun rememberRecoveryNewChatOrigin(): MutableState<WorkspaceNavigation?> =
    rememberSaveable(
        stateSaver =
            Saver<WorkspaceNavigation?, Map<*, *>>(
                save = { it?.savedFields() },
                restore = ::restoreWorkspaceNavigation,
            ),
    ) {
        mutableStateOf(null)
    }

private fun WorkspaceNavigation.savedFields(): HashMap<String, Any> {
    val (kind, id) =
        when (val destination = target) {
            WorkspaceTarget.List -> "list" to null
            WorkspaceTarget.ForYou -> "for-you" to null
            is WorkspaceTarget.Chat -> "chat" to destination.id
            is WorkspaceTarget.NewChat -> "new" to destination.projectId
        }
    return savedRecord(
        "target" to kind,
        "id" to id,
        "settings" to settings?.name,
        "search" to search.name,
        "hasArtifacts" to true.takeIf { artifacts != null },
        "artifactSource" to artifacts?.sourceId,
        "chatResourcesId" to chatResourcesId,
        "chatArtifactLink" to chatArtifactLink?.restorableArtifactLink(),
        "chatArtifactFocusKey" to
            chatArtifactFocusKey?.takeIf { it.length <= MAX_SAVED_ARTIFACT_LINK_CHARS },
        "messageSequence" to searchMessageAnchor?.sequence,
        "artifactResult" to artifacts?.searchResultId,
        "messageRangeStart" to searchMessageAnchor?.range?.first,
        "messageRangeEnd" to searchMessageAnchor?.range?.last,
        "forYouReturnThread" to forYouReturnThread,
        "artifactOpening" to
            artifacts?.searchResultMode?.takeUnless { it == ArtifactPreviewMode.Standard }?.name,
        "artifactDocOrigin" to artifacts?.documentOrigin?.savedFields(),
        "settingsReturnDirectly" to settingsReturnDirectly.takeIf { it },
    )
}

private fun restoreArtifactPreviewMode(
    raw: Any?,
    isImage: Any?,
    isVideo: Any?,
    isPdf: Any?,
    isPresentation: Any?,
): ArtifactPreviewMode =
    ArtifactPreviewMode.entries.firstOrNull { it.name == raw }
        ?: when {
            isImage == true -> ArtifactPreviewMode.Image
            isVideo == true -> ArtifactPreviewMode.Video
            isPdf == true -> ArtifactPreviewMode.Pdf
            isPresentation == true -> ArtifactPreviewMode.Presentation
            else -> ArtifactPreviewMode.Standard
        }

private fun restoreWorkspaceNavigation(fields: Map<*, *>): WorkspaceNavigation {
    val id = fields["id"] as? String
    val target =
        when (fields["target"]) {
            "chat" -> WorkspaceTarget.Chat(checkNotNull(id))
            "for-you" -> WorkspaceTarget.ForYou
            "new" -> WorkspaceTarget.NewChat(id?.ifEmpty { null })
            else -> WorkspaceTarget.List
        }
    val destination = SettingsDestination.entries.firstOrNull { it.name == fields["settings"] }
    val search = SearchRoute.entries.firstOrNull { it.name == fields["search"] }
    val artifacts =
        if (fields["hasArtifacts"] == true) {
            ArtifactsDestination(
                sourceId = (fields["artifactSource"] as? String)?.ifEmpty { null },
                searchResultId = (fields["artifactResult"] as? String)?.ifEmpty { null },
                searchResultMode =
                    restoreArtifactPreviewMode(
                        raw = fields["artifactOpening"],
                        isImage = fields["artifactIsImage"],
                        isVideo = fields["artifactIsVideo"],
                        isPdf = fields["artifactIsPdf"],
                        isPresentation = fields["artifactIsPresentation"],
                    ),
                documentOrigin = restoreDocumentChatOrigin(fields["artifactDocOrigin"]),
            )
        } else null
    val searchMessageAnchor =
        (fields["messageSequence"] as? Long)
            ?.takeIf { it > 0 }
            ?.let { sequence ->
                val start = fields["messageRangeStart"] as? Int ?: -1
                val end = fields["messageRangeEnd"] as? Int ?: -1
                SearchMessageAnchor(sequence, if (start >= 0 && end >= start) start..end else null)
            }
    return WorkspaceNavigation(
        target = target,
        settings = destination,
        search = search ?: SearchRoute.Closed,
        artifacts = artifacts,
        chatResourcesId = (fields["chatResourcesId"] as? String)?.ifEmpty { null },
        chatArtifactLink =
            (fields["chatArtifactLink"] as? String)?.ifEmpty { null }?.restorableArtifactLink(),
        chatArtifactFocusKey =
            (fields["chatArtifactFocusKey"] as? String)
                ?.ifEmpty { null }
                ?.takeIf { it.length <= MAX_SAVED_ARTIFACT_LINK_CHARS },
        searchMessageAnchor = searchMessageAnchor,
        forYouReturnThread = (fields["forYouReturnThread"] as? String)?.ifEmpty { null },
        settingsReturnDirectly = fields["settingsReturnDirectly"] == true,
    )
}

@Composable
internal fun rememberConversationLinkReturns(): MutableState<List<ConversationLinkReturn>> =
    rememberSaveable(
        stateSaver =
            listSaver<List<ConversationLinkReturn>, Map<*, *>>(
                save = { returns ->
                    returns.map { entry ->
                        savedRecord(
                            "navigation" to entry.navigation.savedFields(),
                            "threadId" to entry.threadId,
                            "sourceKey" to entry.source.key,
                            "anchorId" to entry.source.anchor?.eventId,
                            "anchorOffset" to entry.source.anchor?.offsetDp,
                            "fromPreview" to entry.fromPreview.takeIf { it },
                            "docOrigin" to entry.documentOrigin?.savedFields(),
                        )
                    }
                },
                restore = { returns ->
                    returns.map { fields ->
                        ConversationLinkReturn(
                            navigation =
                                restoreWorkspaceNavigation(fields["navigation"] as Map<*, *>),
                            threadId = fields["threadId"] as String,
                            source =
                                ConversationLinkSource(
                                    fields["sourceKey"] as String,
                                    (fields["anchorId"] as? String)
                                        ?.takeIf(String::isNotEmpty)
                                        ?.let {
                                            ConversationAnchor(it, fields["anchorOffset"] as Float)
                                        },
                                ),
                            fromPreview = fields["fromPreview"] == true,
                            documentOrigin = restoreDocumentChatOrigin(fields["docOrigin"]),
                        )
                    }
                },
            ),
    ) {
        mutableStateOf(emptyList())
    }

private const val MAX_SAVED_CONVERSATION_EVENT_ID_CHARS = 36

@Composable
internal fun rememberMermaidSourceExpansion(): MutableState<Boolean?> = rememberSaveable {
    mutableStateOf(null)
}

@Composable
internal fun rememberConversationCodeVisit(): MutableState<ConversationCodeVisit?> =
    rememberSaveable(
        stateSaver =
            Saver<ConversationCodeVisit?, Map<*, *>>(
                save = { visit ->
                    val target = visit?.target
                    if (
                        visit == null ||
                            target == null ||
                            target.messageId.length > MAX_SAVED_CONVERSATION_EVENT_ID_CHARS ||
                            target.path.length > 512
                    ) {
                        null
                    } else
                        savedRecord(
                            "threadId" to visit.threadId,
                            "messageId" to target.messageId,
                            "bodyIndex" to target.bodyIndex,
                            "path" to target.path,
                            "anchorId" to visit.anchor?.eventId,
                            "anchorOffset" to visit.anchor?.offsetDp,
                            "previewOffset" to visit.previewOffsetPx,
                            "expanded" to visit.expanded,
                        )
                },
                restore = { fields ->
                    ConversationCodeVisit(
                        fields["threadId"] as String,
                        ConversationCodeTarget(
                            fields["messageId"] as String,
                            fields["bodyIndex"] as Int,
                            fields["path"] as String,
                        ),
                        (fields["anchorId"] as? String)?.takeIf(String::isNotEmpty)?.let {
                            ConversationAnchor(it, fields["anchorOffset"] as Float)
                        },
                        fields["previewOffset"] as Int,
                        fields["expanded"] as Boolean,
                    )
                },
            ),
    ) {
        mutableStateOf(null)
    }

@Composable
internal fun rememberConversationLinkPosition(): MutableState<ConversationLinkPosition?> =
    rememberSaveable(
        stateSaver =
            listSaver<ConversationLinkPosition?, Any>(
                save = { position ->
                    val target = position?.destination
                    // Chat event and run IDs are UUIDs. Link fragments arrive as text.
                    if (
                        target == null ||
                            target.positioned ||
                            target.id.length > MAX_SAVED_CONVERSATION_EVENT_ID_CHARS
                    ) {
                        emptyList()
                    } else listOf(target.id, target.isRun)
                },
                restore = { (eventId, isRun) ->
                    ConversationLinkPosition(
                        destination =
                            ConversationFindTarget(eventId as String, null, isRun as Boolean),
                    )
                },
            ),
    ) {
        mutableStateOf(null)
    }

internal data class DirectoryOpeningRow(val index: Int, val offset: Int?)

@Composable
internal fun rememberDirectoryOpeningRow(vararg inputs: Any?): MutableState<DirectoryOpeningRow?> =
    rememberSaveable(
        *inputs,
        stateSaver =
            listSaver<DirectoryOpeningRow?, Any?>(
                save = { row ->
                    if (row == null) emptyList() else listOf(row.index, row.offset)
                },
                restore = { values ->
                    (values.getOrNull(0) as? Int)?.let { index ->
                        DirectoryOpeningRow(index, values.getOrNull(1) as? Int)
                    }
                },
            ),
    ) {
        mutableStateOf(null)
    }

@Composable
internal fun rememberDirectoryReturnFocus(vararg inputs: Any?): DirectoryReturnFocus {
    val inputMode = LocalInputModeManager.current
    return rememberSaveable(
        *inputs,
        saver =
            listSaver<DirectoryReturnFocus, Any?>(
                save = { focus ->
                    val request = focus.pending
                    if (request == null || request.rowKey.length > MAX_SAVED_SEARCH_QUERY_CHARS)
                        emptyList()
                    else
                        listOf(
                            request.rowKey,
                            request.inputMode == InputMode.Keyboard,
                            request.previousIndex,
                            request.rowOffset,
                        )
                },
                restore = { fields ->
                    DirectoryReturnFocus().also { focus ->
                        val rowKey = (fields.getOrNull(0) as? String)?.ifEmpty { null }
                        if (rowKey != null) {
                            val mode =
                                when (fields.getOrNull(1) as? Boolean) {
                                    true -> InputMode.Keyboard
                                    false -> InputMode.Touch
                                    null -> inputMode.inputMode
                                }
                            focus.returningFrom(
                                rowKey,
                                mode,
                                keyboardOnly = false,
                                previousIndex = fields.getOrNull(2) as? Int,
                                rowOffset = fields.getOrNull(3) as? Int,
                            )
                        }
                    }
                },
            ),
    ) {
        DirectoryReturnFocus()
    }
}

internal class ConversationFindHost(savedVisit: ConversationFindVisit? = null) {
    var visit by mutableStateOf(savedVisit)
}

@Composable
internal fun rememberConversationFindHost(): ConversationFindHost {
    val inputMode = LocalInputModeManager.current
    return rememberSaveable(
        saver =
            Saver<ConversationFindHost, Map<*, *>>(
                save = { host ->
                    val visit = host.visit ?: return@Saver null
                    val query = visit.savedQuery()
                    val target = visit.target
                    if (
                        visit.threadId.isEmpty() ||
                            visit.threadId.length > MAX_SAVED_CONVERSATION_EVENT_ID_CHARS ||
                            query.text.length > MAX_SAVED_SEARCH_QUERY_CHARS ||
                            (target != null &&
                                target.id.length > MAX_SAVED_CONVERSATION_EVENT_ID_CHARS)
                    ) {
                        return@Saver null
                    }
                    val focusedResult =
                        visit.focusedResult
                            ?.takeIf { it.length <= MAX_SAVED_CONVERSATION_EVENT_ID_CHARS }
                            .orEmpty()
                    val pendingReturn =
                        visit.returnFocus.pending?.takeIf {
                            it.rowKey.length <= MAX_SAVED_CONVERSATION_EVENT_ID_CHARS
                        }
                    savedRecord(
                        "threadId" to visit.threadId,
                        "query" to query.text,
                        "selectionStart" to query.selection.start,
                        "selectionEnd" to query.selection.end,
                        "firstIndex" to visit.position.firstVisibleItemIndex,
                        "firstOffset" to visit.position.firstVisibleItemScrollOffset,
                        "focusedResult" to focusedResult,
                        "openingIndex" to visit.openingRow?.index,
                        "openingOffset" to visit.openingRow?.offset,
                        "returnKey" to pendingReturn?.rowKey.orEmpty(),
                        "returnByKeyboard" to (pendingReturn?.inputMode == InputMode.Keyboard),
                        "returnPreviousIndex" to pendingReturn?.previousIndex,
                        "returnRowOffset" to pendingReturn?.rowOffset,
                        "restoreActionsFocus" to visit.restoreActionsFocus,
                        "focusOnEntry" to visit.focusOnEntry,
                        "hasTarget" to (target != null),
                        "targetId" to target?.id.orEmpty(),
                        "markdownBlockPath" to
                            (target?.markdownBlockPath?.takeIf { it.length <= 128 }.orEmpty()),
                        "isRun" to (target?.isRun == true),
                        "bodyIndex" to target?.bodyIndex,
                        "markdownImage" to
                            (target?.markdownImage?.takeIf { it.length <= 512 }.orEmpty()),
                        "positioned" to (target?.positioned == true),
                    )
                },
                restore = { fields ->
                    val threadId = (fields["threadId"] as? String)?.ifEmpty { null }
                    if (threadId == null) ConversationFindHost()
                    else {
                        val text = fields["query"] as? String ?: ""
                        val start =
                            (fields["selectionStart"] as? Int ?: text.length).coerceIn(
                                0,
                                text.length,
                            )
                        val end =
                            (fields["selectionEnd"] as? Int ?: text.length).coerceIn(0, text.length)
                        val firstIndex = (fields["firstIndex"] as? Int ?: 0).coerceAtLeast(0)
                        val firstOffset = (fields["firstOffset"] as? Int ?: 0).coerceAtLeast(0)
                        val focusedResult = (fields["focusedResult"] as? String)?.ifEmpty { null }
                        val openingRow =
                            (fields["openingIndex"] as? Int)?.let { index ->
                                DirectoryOpeningRow(index, fields["openingOffset"] as? Int)
                            }
                        val returnKey = (fields["returnKey"] as? String)?.ifEmpty { null }
                        val returnMode =
                            when (fields["returnByKeyboard"] as? Boolean) {
                                true -> InputMode.Keyboard
                                false -> InputMode.Touch
                                null -> inputMode.inputMode
                            }
                        val returnPreviousIndex = fields["returnPreviousIndex"] as? Int
                        val returnRowOffset = fields["returnRowOffset"] as? Int
                        val restoreActionsFocus = fields["restoreActionsFocus"] as? Boolean ?: false
                        val focusOnEntry = fields["focusOnEntry"] as? Boolean ?: false
                        val hasTarget = fields["hasTarget"] as? Boolean ?: false
                        val targetId = (fields["targetId"] as? String)?.ifEmpty { null }
                        val target =
                            if (hasTarget && targetId != null) {
                                ConversationFindTarget(
                                    id = targetId,
                                    markdownBlockPath =
                                        (fields["markdownBlockPath"] as? String)?.ifEmpty { null },
                                    isRun = fields["isRun"] as? Boolean ?: false,
                                    bodyIndex = fields["bodyIndex"] as? Int,
                                    markdownImage =
                                        (fields["markdownImage"] as? String)?.ifEmpty { null },
                                    initiallyPositioned = fields["positioned"] as? Boolean ?: false,
                                )
                            } else null
                        ConversationFindHost(
                            ConversationFindVisit(
                                    transcript = null,
                                    rows = emptyList(),
                                    artifactCards = false,
                                    restoreActionsFocus = restoreActionsFocus,
                                    threadId = threadId,
                                    initialQuery = text,
                                    initialSelection = TextRange(start, end),
                                    initialFirstVisibleItemIndex = firstIndex,
                                    initialFirstVisibleItemScrollOffset = firstOffset,
                                    initialFocusedResult = focusedResult,
                                    initialOpeningRow = openingRow,
                                    initialTarget = target,
                                    initialFocusOnEntry = focusOnEntry,
                                    awaitingSnapshot = true,
                                )
                                .also { visit ->
                                    if (returnKey != null) {
                                        visit.returnFocus.returningFrom(
                                            returnKey,
                                            returnMode,
                                            keyboardOnly = false,
                                            previousIndex = returnPreviousIndex,
                                            rowOffset = returnRowOffset,
                                        )
                                    }
                                },
                        )
                    }
                },
            ),
    ) {
        ConversationFindHost()
    }
}

internal data class ArtifactCatalogOpening(
    val query: ArtifactQuery,
    val mode: ArtifactPreviewMode = ArtifactPreviewMode.Standard,
)

internal class ArtifactPageState(
    filter: ArtifactFilter = ArtifactFilter.All,
    selectedId: String? = null,
    restoreSourceArtifactId: String? = null,
    pickerArtifactId: String? = null,
    openingRow: DirectoryOpeningRow? = null,
    catalogOpening: ArtifactCatalogOpening? = null,
) {
    var filter by mutableStateOf(filter)
    var selectedId by mutableStateOf(selectedId)
    var restoreSourceArtifactId by mutableStateOf(restoreSourceArtifactId)
    var pickerArtifactId by mutableStateOf(pickerArtifactId)
    var openingRow by mutableStateOf(openingRow)
    var catalogOpening by mutableStateOf(catalogOpening)

    fun reset() {
        filter = ArtifactFilter.All
        selectedId = null
        restoreSourceArtifactId = null
        pickerArtifactId = null
        openingRow = null
        catalogOpening = null
    }
}

@Composable
internal fun rememberArtifactPageState(
    initialSelectedId: String? = null,
    resolvedPreviewKind: (String) -> ArtifactKind? = { null },
): ArtifactPageState =
    rememberSaveable(
        saver =
            Saver<ArtifactPageState, Map<*, *>>(
                save = { page ->
                    val opening = page.catalogOpening
                    val withinQueryBudget =
                        opening == null ||
                            opening.query.keyword.length <= MAX_SAVED_SEARCH_QUERY_CHARS
                    val savedOpeningRow = page.openingRow.takeIf { withinQueryBudget }
                    val resolvedKind = page.selectedId?.let(resolvedPreviewKind)
                    val openingMode = opening?.let { resolvedKind?.previewMode() ?: it.mode }
                    savedRecord(
                        "filter" to page.filter.name,
                        "selectedId" to page.selectedId,
                        "sourceArtifactId" to page.restoreSourceArtifactId,
                        "pickerArtifactId" to page.pickerArtifactId,
                        "openingIndex" to savedOpeningRow?.index,
                        "openingFilter" to opening?.query?.filter?.name,
                        "openingKeyword" to opening?.query?.keyword?.takeIf { withinQueryBudget },
                        "openingMode" to openingMode?.name,
                        "openingOffset" to savedOpeningRow?.offset,
                    )
                },
                restore = { fields ->
                    val openingFilter =
                        ArtifactFilter.entries.firstOrNull {
                            it.name == fields["openingFilter"]
                        }
                    ArtifactPageState(
                        ArtifactFilter.entries.firstOrNull { it.name == fields["filter"] }
                            ?: ArtifactFilter.All,
                        (fields["selectedId"] as? String)?.ifEmpty { null },
                        (fields["sourceArtifactId"] as? String)?.ifEmpty { null },
                        (fields["pickerArtifactId"] as? String)?.ifEmpty { null },
                        openingRow =
                            (fields["openingIndex"] as Int?)?.let { index ->
                                DirectoryOpeningRow(index, fields["openingOffset"] as Int?)
                            },
                        catalogOpening =
                            openingFilter?.let {
                                ArtifactCatalogOpening(
                                    ArtifactQuery(
                                        it,
                                        (fields["openingKeyword"] as? String).orEmpty(),
                                    ),
                                    restoreArtifactPreviewMode(
                                        raw = fields["openingMode"],
                                        isImage = fields["openingImage"],
                                        isVideo = fields["openingVideo"],
                                        isPdf = fields["openingPdf"],
                                        isPresentation = fields["openingPresentation"],
                                    ),
                                )
                            },
                    )
                },
            ),
    ) {
        ArtifactPageState(selectedId = initialSelectedId)
    }

@Composable
internal fun rememberArtifactPageHolder(): SaveableStateHolder = rememberSaveableStateHolder()

internal class HubArtifactVisit(
    val search: ChatSearchHost,
    val page: ArtifactPageState,
    val position: LazyListState,
    val returnFocus: DirectoryReturnFocus,
    val previews: WorkspacePageState,
) {
    fun reset(selectedId: String?) {
        selectedId?.let { previews.removeState(it) }
        returnFocus.cancel()
        position.requestScrollToItem(0)
        page.reset()
    }

    fun retire(selectedId: String?) {
        reset(selectedId)
        search.reset()
    }
}

internal sealed interface HubArtifactDetour {
    data class ManageConnectors(val source: WorkspaceNavigation) : HubArtifactDetour

    data class WorkflowDraft(val artifactId: String) : HubArtifactDetour
}

internal class HubArtifactNavigation(
    private val detour: MutableState<HubArtifactDetour?>,
    private val useSecondWorkspaceVisit: MutableState<Boolean>,
    private val first: HubArtifactVisit,
    private val second: HubArtifactVisit,
) {
    private val connectorSource: WorkspaceNavigation?
        get() = (detour.value as? HubArtifactDetour.ManageConnectors)?.source

    val hasConnectorSource: Boolean
        get() = connectorSource != null

    // A detour keeps the source visit in its original slot while the other slot is active.
    val active: HubArtifactVisit
        get() = if (useSecondWorkspaceVisit.value != (detour.value != null)) second else first

    fun retainsPreview(
        visit: HubArtifactVisit,
        id: String,
        activeSearchResultId: String?,
    ): Boolean {
        if (visit === active) return (activeSearchResultId ?: active.page.selectedId) == id
        val currentDetour = detour.value ?: return false
        val suspended = if (active === first) second else first
        if (visit !== suspended) return false
        return when (currentDetour) {
            is HubArtifactDetour.ManageConnectors ->
                (currentDetour.source.artifacts?.searchResultId ?: visit.page.selectedId) == id
            is HubArtifactDetour.WorkflowDraft -> currentDetour.artifactId == id
        }
    }

    fun suspendForConnectors(navigation: WorkspaceNavigation) {
        detour.value = HubArtifactDetour.ManageConnectors(navigation)
    }

    fun takeConnectorSource(): WorkspaceNavigation? = connectorSource?.also { detour.value = null }

    fun abandonConnectorSource(currentId: String?, keepCurrentVisit: Boolean): Boolean {
        val source = connectorSource ?: return false
        abandonSource(source.artifacts?.searchResultId, currentId, keepCurrentVisit)
        return true
    }

    fun suspendForWorkflowDraft(artifactId: String) {
        detour.value = HubArtifactDetour.WorkflowDraft(artifactId)
    }

    fun finishWorkflowDraft(currentId: String?, restore: Boolean): Boolean {
        val source = detour.value as? HubArtifactDetour.WorkflowDraft ?: return false
        if (restore) {
            active.retire(currentId)
            detour.value = null
        } else {
            abandonSource(source.artifactId, currentId, keepCurrentVisit = true)
        }
        return true
    }

    private fun abandonSource(suspendedId: String?, currentId: String?, keepCurrentVisit: Boolean) {
        val current = active
        detour.value = null
        active.retire(suspendedId ?: active.page.selectedId)
        if (keepCurrentVisit) {
            useSecondWorkspaceVisit.value = !useSecondWorkspaceVisit.value
        } else {
            current.retire(currentId)
        }
    }
}

@Composable
private fun rememberHubArtifactVisit(
    resolvedPreviewKind: (String) -> ArtifactKind?,
): HubArtifactVisit {
    val search = rememberChatSearchHost()
    val page = rememberArtifactPageState(resolvedPreviewKind = resolvedPreviewKind)
    val position = rememberLazyListState()
    val returnFocus = rememberDirectoryReturnFocus()
    val previews = rememberWorkspacePageState()
    return remember(search, page, position, returnFocus, previews) {
        HubArtifactVisit(search, page, position, returnFocus, previews)
    }
}

@Composable
internal fun rememberHubArtifactNavigation(
    resolvedPreviewKind: (String) -> ArtifactKind?,
): HubArtifactNavigation {
    val detour =
        rememberSaveable(
            stateSaver =
                Saver<HubArtifactDetour?, Map<*, *>>(
                    save = {
                        when (it) {
                            is HubArtifactDetour.ManageConnectors ->
                                savedRecord(
                                    "kind" to "connectors",
                                    "navigation" to it.source.savedFields(),
                                )
                            is HubArtifactDetour.WorkflowDraft ->
                                savedRecord("kind" to "workflow", "artifactId" to it.artifactId)
                            null -> null
                        }
                    },
                    restore = { fields ->
                        when (fields["kind"]) {
                            "connectors" ->
                                HubArtifactDetour.ManageConnectors(
                                    restoreWorkspaceNavigation(fields["navigation"] as Map<*, *>),
                                )
                            "workflow" ->
                                HubArtifactDetour.WorkflowDraft(fields["artifactId"] as String)
                            else -> null
                        }
                    },
                ),
        ) {
            mutableStateOf<HubArtifactDetour?>(null)
        }
    val workspaceVisit = rememberSaveable { mutableStateOf(false) }
    val first = rememberHubArtifactVisit(resolvedPreviewKind)
    val second = rememberHubArtifactVisit(resolvedPreviewKind)
    return remember(detour, workspaceVisit, first, second) {
        HubArtifactNavigation(detour, workspaceVisit, first, second)
    }
}

internal class ArtifactPreviewPageHistory {
    private var pages: SaveableStateHolder? = null

    @Composable
    fun Content(content: @Composable (SaveableStateHolder) -> Unit) {
        val parentRegistry = LocalSaveableStateRegistry.current
        // The visit retains reading positions in memory. The Activity saves its own UI metadata.
        CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
            val holder = pages ?: rememberSaveableStateHolder()
            SideEffect { pages = holder }
            CompositionLocalProvider(LocalSaveableStateRegistry provides parentRegistry) {
                content(holder)
            }
        }
    }
}

@Composable
internal fun rememberArtifactBrowserFocusReturn(): MutableState<Boolean> = rememberSaveable {
    mutableStateOf(false)
}

@Composable
internal fun rememberArtifactMediaOpened(): MutableState<Boolean> = rememberSaveable {
    mutableStateOf(false)
}

@Composable
internal fun rememberArtifactMediaPosition(): MutableLongState = rememberSaveable {
    mutableLongStateOf(0L)
}

@Composable
internal fun rememberImageViewerExpanded(
    initiallyExpanded: Boolean = false,
): MutableState<Boolean> = rememberSaveable {
    mutableStateOf(initiallyExpanded)
}

@Composable
internal fun rememberArtifactImageViewerState(
    currentViewpoint: () -> ArtifactImageViewpoint?,
): ArtifactImageViewerState =
    rememberSaveable(
        saver =
            listSaver<ArtifactImageViewerState, Any>(
                save = { view ->
                    val point = view.pendingViewpoint ?: currentViewpoint()
                    if (point == null) emptyList()
                    else listOf(point.scale, point.centerX, point.centerY)
                },
                restore = { values ->
                    val point =
                        when {
                            values.size == 3 &&
                                values[0] is Float &&
                                values[1] is Float &&
                                values[2] is Float ->
                                ArtifactImageViewpoint(
                                    values[0] as Float,
                                    values[1] as Float,
                                    values[2] as Float,
                                )
                            // Earlier builds prefixed the saved viewpoint with an expanded flag.
                            values.size == 4 &&
                                values[0] is Boolean &&
                                values[1] is Float &&
                                values[2] is Float &&
                                values[3] is Float ->
                                ArtifactImageViewpoint(
                                    values[1] as Float,
                                    values[2] as Float,
                                    values[3] as Float,
                                )
                            else -> null
                        }
                    ArtifactImageViewerState(point)
                },
            ),
    ) {
        ArtifactImageViewerState()
    }

internal data class ArtifactImageViewpoint(val scale: Float, val centerX: Float, val centerY: Float)

internal class ArtifactImageViewerState(pendingViewpoint: ArtifactImageViewpoint? = null) {
    var pendingViewpoint by mutableStateOf(pendingViewpoint)
}

@Composable
internal fun rememberArtifactWebScroll(): MutableIntState = rememberSaveable {
    mutableIntStateOf(0)
}

internal enum class WorkflowsMode {
    Closed,
    Directory,
    Chat,
}

internal enum class WorkflowTab {
    Instructions,
    Automations,
}

internal enum class WorkflowScope {
    All,
    Private,
    Shared,
}

internal enum class WorkflowDraftAction {
    Create,
    Use,
}

internal data class WorkflowDraftReturn(val action: WorkflowDraftAction, val restoreFocus: Boolean)

internal data class WorkflowsRoute(
    val mode: WorkflowsMode = WorkflowsMode.Closed,
    val id: String? = null,
    val tab: WorkflowTab = WorkflowTab.Instructions,
    val scope: WorkflowScope = WorkflowScope.All,
    val draftReturn: WorkflowDraftReturn? = null,
    val sourceReturnRow: String? = null,
    val triggerSource: ConversationLinkSource? = null,
)

internal data class WorkflowChatReturn(val origin: WorkspaceNavigation, val route: WorkflowsRoute)

@Composable
internal fun rememberWorkflowsRoute(
    initialId: String? = null,
): MutableState<WorkflowsRoute> =
    rememberSaveable(
        stateSaver =
            Saver<WorkflowsRoute, Map<*, *>>(
                save = { it.savedFields() },
                restore = ::restoreWorkflowsRoute,
            ),
    ) {
        mutableStateOf(WorkflowsRoute(id = initialId))
    }

@Composable
internal fun rememberWorkflowChatReturns(): MutableState<List<WorkflowChatReturn>> =
    rememberSaveable(
        stateSaver =
            listSaver<List<WorkflowChatReturn>, Map<*, *>>(
                save = { returns ->
                    returns.map {
                        savedRecord(
                            "origin" to it.origin.savedFields(),
                            "route" to it.route.savedFields(),
                        )
                    }
                },
                restore = { returns ->
                    returns.map { fields ->
                        WorkflowChatReturn(
                            restoreWorkspaceNavigation(fields["origin"] as Map<*, *>),
                            restoreWorkflowsRoute(fields["route"] as Map<*, *>),
                        )
                    }
                },
            ),
    ) {
        mutableStateOf(emptyList())
    }

private fun WorkflowsRoute.savedFields(): HashMap<String, Any> =
    savedRecord(
        "mode" to mode.name,
        "id" to id,
        "tab" to tab.name,
        "scope" to scope.name,
        "draftAction" to draftReturn?.action?.name,
        "draftRestoreFocus" to draftReturn?.restoreFocus?.takeIf { it },
        "sourceReturnRow" to sourceReturnRow,
        "triggerKey" to triggerSource?.key,
        "triggerAnchorId" to triggerSource?.anchor?.eventId,
        "triggerAnchorOffset" to triggerSource?.anchor?.offsetDp,
    )

private fun restoreWorkflowsRoute(fields: Map<*, *>): WorkflowsRoute {
    return WorkflowsRoute(
        mode = WorkflowsMode.valueOf(fields["mode"] as String),
        id = (fields["id"] as? String)?.ifEmpty { null },
        tab = WorkflowTab.valueOf(fields["tab"] as String),
        scope = WorkflowScope.valueOf(fields["scope"] as String),
        draftReturn =
            (fields["draftAction"] as? String)?.takeIf(String::isNotEmpty)?.let { action ->
                WorkflowDraftReturn(
                    WorkflowDraftAction.valueOf(action),
                    fields["draftRestoreFocus"] == true,
                )
            },
        sourceReturnRow = (fields["sourceReturnRow"] as? String)?.ifEmpty { null },
        triggerSource =
            (fields["triggerKey"] as? String)
                ?.ifEmpty { null }
                ?.let { key ->
                    val anchor =
                        (fields["triggerAnchorId"] as? String)
                            ?.ifEmpty { null }
                            ?.let {
                                ConversationAnchor(it, fields["triggerAnchorOffset"] as Float)
                            }
                    ConversationLinkSource(key, anchor)
                },
    )
}

@Composable
internal fun rememberWorkflowDiscardConfirmation(
    workflowId: String?,
    editing: Boolean,
): MutableState<Boolean> = rememberSaveable(workflowId, editing) { mutableStateOf(false) }

internal class SavedUiIds(private val state: MutableState<List<String>>, private val limit: Int) {
    val lastId: String?
        get() = state.value.lastOrNull()

    operator fun contains(id: String): Boolean = id in state.value

    fun record(id: String): List<String> {
        val next = (state.value - id) + id
        val evicted = next.dropLast(limit)
        state.value = next.takeLast(limit)
        return evicted
    }
}

@Composable
private fun rememberUiIds(limit: Int): SavedUiIds {
    val state = rememberSaveable { mutableStateOf(emptyList<String>()) }
    return remember(state, limit) { SavedUiIds(state, limit) }
}

internal class RecentPageState(
    private val holder: SaveableStateHolder,
    private val recent: SavedUiIds,
    private val saveOnlyOpened: Boolean,
) {
    val lastId: String?
        get() = recent.lastId

    fun open(id: String): List<String> = recent.record(id).onEach(::remove)

    fun remove(id: String) {
        holder.removeState(id)
    }

    @Composable
    fun Content(id: String, content: @Composable () -> Unit) {
        if (saveOnlyOpened) {
            holder.SaveableStateProvider(id) {
                val registry = checkNotNull(LocalSaveableStateRegistry.current)
                val openedRegistry =
                    remember(registry, recent, id) {
                        object : SaveableStateRegistry by registry {
                            // A page can be composed before the user selects it.
                            override fun registerProvider(key: String, valueProvider: () -> Any?) =
                                registry.registerProvider(key) {
                                    if (id in recent) valueProvider() else null
                                }
                        }
                    }
                CompositionLocalProvider(
                    LocalSaveableStateRegistry provides openedRegistry,
                    content = content,
                )
            }
        } else holder.SaveableStateProvider(id, content)
    }
}

internal class ConversationUiState(
    private val pages: RecentPageState,
    private val composerSlots: MutableState<Map<String, String>>,
) {
    fun open(id: String) {
        val expired = pages.open(id)
        val slots = composerSlots.value
        expired.forEach { pages.remove(composerKey(it)) }
        val retained = if (expired.isEmpty()) slots else slots - expired.toSet()
        composerSlots.value =
            if (id.startsWith("new:") && id != "new:" && id !in retained)
                retained + (id to "project-draft:${UUID.randomUUID()}")
            else retained
    }

    fun handOffComposer(source: String, threadId: String) {
        val sourceSlot = composerSlots.value[source] ?: source
        pages.remove(composerKey(threadId))
        // Retain the mounted editor for the accepted thread and give the next draft its own slot.
        composerSlots.value =
            composerSlots.value + (source to "after-send:$threadId") + (threadId to sourceSlot)
        open(source)
    }

    fun handOffNewChat(source: String, destination: String = "new:") {
        if (source == destination) {
            open(destination)
            return
        }
        val sourceSlot = composerSlots.value[source] ?: source
        val destinationKey = composerKey(destination)
        if (destinationKey != "composer:$sourceSlot") pages.remove(destinationKey)
        composerSlots.value = (composerSlots.value - source) + (destination to sourceSlot)
        open(destination)
    }

    @Composable
    fun Content(id: String, content: @Composable () -> Unit) {
        pages.Content(id, content)
    }

    @Composable
    fun ComposerContent(id: String, content: @Composable () -> Unit) {
        pages.Content(composerKey(id), content)
    }

    fun composerKey(id: String) = "composer:${composerSlots.value[id] ?: id}"
}

@Composable
internal fun rememberConversationUiState(): ConversationUiState {
    val pages = rememberRecentPageState(SavedStatePolicy.CONVERSATION_STATES)
    val composerSlots =
        rememberSaveable(
            stateSaver =
                listSaver<Map<String, String>, String>(
                    save = { it.flatMap { (id, slot) -> listOf(id, slot) } },
                    restore = { saved -> saved.chunked(2).associate { (id, slot) -> id to slot } },
                ),
        ) {
            mutableStateOf(emptyMap())
        }
    return remember(pages, composerSlots) { ConversationUiState(pages, composerSlots) }
}

@Composable
private fun rememberRecentPageState(limit: Int, saveOnlyOpened: Boolean = false): RecentPageState {
    val holder = rememberSaveableStateHolder()
    val recent = rememberUiIds(limit)
    return remember(holder, recent, saveOnlyOpened) {
        RecentPageState(holder, recent, saveOnlyOpened)
    }
}

internal class JournalEditor(
    val state: TextFieldState,
) {
    internal var attached = false
    internal var hydrated = false
    internal var externalRevision = 0
        private set

    private var lastSyncedText: String? = null

    val text: String
        get() = state.text.toString()

    val selection: TextRange
        get() = state.selection

    val composition: TextRange?
        get() = state.composition

    fun recordCommittedText(text: String) {
        lastSyncedText = text
    }

    fun replace(text: String, selection: TextRange = TextRange(text.length)) {
        val clamped = clampSelection(selection, text.length)
        state.edit {
            replace(0, length, text)
            this.selection = clamped
        }
        lastSyncedText = text
    }

    fun select(selection: TextRange) {
        val clamped = clampSelection(selection, state.text.length)
        if (state.selection == clamped) return
        state.edit { this.selection = clamped }
    }

    internal fun hydrate(text: String, saved: IntArray?, replacementSelection: TextRange) {
        if (hydrated) return
        hydrated = true
        lastSyncedText = text
        val current = state.text.toString()
        if (current == text && text.isNotEmpty()) return
        val restored =
            if (
                saved != null &&
                    saved.size == 4 &&
                    saved[2] == text.length &&
                    saved[3] == text.hashCode()
            ) {
                TextRange(
                    saved[0].coerceIn(0, text.length),
                    saved[1].coerceIn(0, text.length),
                )
            } else {
                clampSelection(replacementSelection, text.length)
            }
        if (current != text || state.selection != restored) {
            if (current != text) externalRevision++
            state.edit {
                replace(0, length, text)
                selection = restored
            }
        }
    }

    internal fun adoptExternal(text: String, replacementSelection: TextRange) {
        if (text == lastSyncedText) return
        lastSyncedText = text
        externalRevision++
        if (state.text.toString() == text) return
        val clamped = clampSelection(replacementSelection, text.length)
        state.edit {
            replace(0, length, text)
            selection = clamped
        }
    }

    private fun clampSelection(selection: TextRange, length: Int): TextRange =
        TextRange(selection.start.coerceIn(0, length), selection.end.coerceIn(0, length))
}

private class SavedJournalSelection(
    val state: TextFieldState,
    var text: String,
    var replacementSelection: TextRange,
    val restored: IntArray?,
)

/** Wait for journal hydration before consuming the restored native selection. */
@Composable
internal fun rememberJournalEditor(
    text: String?,
    target: Any = Unit,
    replacementSelection: TextRange = TextRange(text?.length ?: 0),
): JournalEditor {
    val editor = remember(target) { JournalEditor(TextFieldState()) }
    if (text == null) {
        SideEffect { editor.attached = true }
        return editor
    }
    val saved =
        rememberSaveable(
            target,
            saver =
                listSaver(
                    save = { holder ->
                        val current = holder.text
                        val selection =
                            if (holder.state.text.toString() == current) holder.state.selection
                            else holder.replacementSelection
                        listOf(selection.start, selection.end, current.length, current.hashCode())
                    },
                    restore = { ints ->
                        SavedJournalSelection(
                            editor.state,
                            text,
                            replacementSelection,
                            ints.takeIf { it.size == 4 }?.toIntArray(),
                        )
                    },
                ),
        ) {
            SavedJournalSelection(editor.state, text, replacementSelection, null)
        }
    saved.text = text
    saved.replacementSelection = replacementSelection
    if (!editor.attached && !editor.hydrated) {
        editor.hydrate(text, saved.restored, replacementSelection)
    }
    SideEffect {
        editor.attached = true
        if (!editor.hydrated) editor.hydrate(text, saved.restored, replacementSelection)
        else editor.adoptExternal(text, replacementSelection)
    }
    return editor
}

@Composable
internal fun rememberJournalTextField(text: String): TextFieldState =
    rememberSaveable(
        saver =
            listSaver(
                save = { listOf(it.selection.start, it.selection.end) },
                restore = {
                    TextFieldState(
                        text,
                        TextRange(it[0].coerceIn(0, text.length), it[1].coerceIn(0, text.length)),
                    )
                },
            ),
    ) {
        TextFieldState(text, TextRange.Zero)
    }
