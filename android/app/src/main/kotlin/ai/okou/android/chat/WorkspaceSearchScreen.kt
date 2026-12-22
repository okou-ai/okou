package ai.okou.android.chat

import ai.okou.android.ContentEmpty
import ai.okou.android.ContentReadFailure
import ai.okou.android.ContentReadFeedback
import ai.okou.android.ContentReadFeedbackDelayMillis
import ai.okou.android.ContentReadProgress
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.ObserveCommittedSearchInput
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouMeasuredSkeletonLine
import ai.okou.android.OkouSegmentedItem
import ai.okou.android.PaneFeedbackError
import ai.okou.android.R
import ai.okou.android.SegmentedRowPosition
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.WorkspaceFilterRow
import ai.okou.android.WorkspaceSearchBackButton
import ai.okou.android.WorkspaceSearchGroupHeading
import ai.okou.android.WorkspaceSearchInput
import ai.okou.android.WorkspaceSearchToolbar
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.artifactVisit
import ai.okou.android.artifacts.label
import ai.okou.android.awaitUserDrag
import ai.okou.android.connectors.ConnectorDirectoryStatus
import ai.okou.android.connectors.customConnectorSubtitle
import ai.okou.android.contentFade
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.currentWindowSizeDp
import ai.okou.android.feature.connectors.R as ConnectorsR
import ai.okou.android.observeReturnFocus
import ai.okou.android.rememberContentReadFeedbackAfter
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberExpiryClock
import ai.okou.android.rememberLocalActivityDates
import ai.okou.android.rememberPaneReadFeedback
import ai.okou.android.remotedevices.iconResource
import ai.okou.android.remotedevices.remoteDeviceSummaryText
import ai.okou.android.retainSearchResultsWhileComposing
import ai.okou.android.searchClearAction
import ai.okou.android.state.ChatSearchState
import ai.okou.android.updateFocusOutline
import ai.okou.android.workspaceHubListBottomPadding
import ai.okou.android.workspaceSearchControlHeight
import ai.okou.android.workspaceSearchEmptyBottomPadding
import androidx.annotation.StringRes
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.text.NumberFormat
import kotlin.math.abs
import kotlin.time.TimeMark

private val searchMatchWeight = FontWeight.Bold

private data class SearchSources(
    val chats: ChatListUiState,
    val remote: WorkspaceSearchResults?,
    val workflows: SearchRead<SearchWorkflowHit>?,
    val connectors: SearchRead<SearchConnectorHit>?,
    val computers: SearchRead<SearchComputerHit>?,
    val workspacePreparation: SearchRead<Nothing>?,
    val recentlyOpened: List<String>,
    val workflowReadStartedAt: TimeMark?,
    val connectorReadStartedAt: TimeMark?,
    val computerReadStartedAt: TimeMark?,
)

internal class WorkspaceSearchInputFocus {
    val requester = FocusRequester()
    var isFocused by mutableStateOf(false)
        private set

    fun onFocusChanged(focused: Boolean) {
        isFocused = focused
    }
}

@Composable
internal fun WorkspaceHubSearchField(
    modifier: Modifier,
    search: ChatSearchState,
    inputFocus: WorkspaceSearchInputFocus,
    enabled: Boolean,
    focusOnEntry: Boolean,
    onFocused: () -> Unit,
    onInputFocusGained: () -> Unit,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedWhenInteractive(focusOnEntry) {
        if (focusOnEntry) {
            inputFocus.requester.requestFocus()
            keyboard?.show()
            onFocused()
        }
    }
    Box(modifier.testTag("chat_search_bar")) {
        WorkspaceSearchInput(
            state = search.input,
            label = stringResource(search.type.searchHint),
            onClear = searchClearAction(inputFocus.requester, search::clearQuery),
            enabled = enabled,
            modifier =
                Modifier.fillMaxWidth()
                    .focusRequester(inputFocus.requester)
                    .onFocusChanged {
                        inputFocus.onFocusChanged(it.isFocused)
                        if (it.isFocused) onInputFocusGained()
                    }
                    .testTag("chat_search_query"),
        )
    }
}

@Composable
internal fun WorkspaceSearchHeader(
    search: ChatSearchState,
    inputFocus: WorkspaceSearchInputFocus,
    onClose: () -> Unit,
    enabled: Boolean = true,
    focusOnEntry: Boolean = false,
    onFocused: () -> Unit = {},
    onInputFocusGained: () -> Unit = {},
) {
    WorkspaceSearchToolbar(
        widthDp = currentWindowSizeDp().width,
        listWidth = null,
        leading = {
            Box(Modifier.size(workspaceSearchControlHeight()), Alignment.Center) {
                WorkspaceSearchBackButton(onClose)
            }
        },
        field = { modifier ->
            WorkspaceHubSearchField(
                modifier,
                search,
                inputFocus,
                enabled,
                focusOnEntry,
                onFocused,
                onInputFocusGained,
            )
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WorkspaceSearchScreen(
    state: ChatListUiState,
    search: ChatSearchState,
    focusOnEntry: Boolean = false,
    onFocused: () -> Unit = {},
    onClose: () -> Unit = {},
    onOpen: (ConfirmedChat) -> Unit,
    resolveMessageChats: suspend (Set<String>) -> Set<String> = { it },
    remote: WorkspaceSearchResults? = null,
    workflowResults: SearchRead<SearchWorkflowHit>? = null,
    connectorResults: SearchRead<SearchConnectorHit>? = null,
    computerResults: SearchRead<SearchComputerHit>? = null,
    workspacePreparation: SearchRead<Nothing>? = null,
    recentlyOpened: List<String> = emptyList(),
    onOpenMessage: (SearchMessageHit) -> Unit = {},
    restoreResultFocus: Boolean = true,
    onOpenWorkflow: ((SearchWorkflowHit) -> Unit)? = null,
    onOpenArtifact: ((String, ArtifactPreviewVisit?) -> Unit)? = null,
    onOpenConnector: ((SearchConnectorHit) -> Unit)? = null,
    onOpenComputer: ((SearchComputerHit) -> Unit)? = null,
    onInputFocusGained: () -> Unit = {},
    workflowReadStartedAt: TimeMark? = null,
    connectorReadStartedAt: TimeMark? = null,
    computerReadStartedAt: TimeMark? = null,
    inputEnabled: Boolean = true,
    typesEnabled: Boolean = true,
    onSelectType: (WorkspaceSearchType) -> Boolean = { true },
    guardResultNavigation: (() -> Unit) -> Unit = { it() },
    actionErrors: @Composable (SnackbarHostState) -> List<PaneFeedbackError?> = { emptyList() },
    trailingFilter: (@Composable (onMenuOpened: () -> Unit) -> Unit)? = null,
    startupRecovery: (@Composable () -> Unit)? = null,
    includeToolbar: Boolean = true,
    searchInputFocus: WorkspaceSearchInputFocus = remember { WorkspaceSearchInputFocus() },
    workflowCount: Int? = null,
    connectedServiceCount: Int? = null,
    computerCount: Int? = null,
    artifactsTab: @Composable (clearQuery: () -> Unit, fallbackFocus: FocusRequester) -> Unit =
        { _, _ ->
        },
    workflowsTab: @Composable (clearQuery: () -> Unit, fallbackFocus: FocusRequester) -> Unit =
        { _, _ ->
        },
    connectorsTab: @Composable (clearQuery: () -> Unit, fallbackFocus: FocusRequester) -> Unit =
        { _, _ ->
        },
    computersTab: @Composable (clearQuery: () -> Unit, fallbackFocus: FocusRequester) -> Unit =
        { _, _ ->
        },
) {
    ObserveCommittedSearchInput(search.input, search::onComposingChange, search::commitQuery)
    val incomingResults =
        SearchSources(
            state,
            remote,
            workflowResults,
            connectorResults,
            computerResults,
            workspacePreparation,
            recentlyOpened,
            workflowReadStartedAt,
            connectorReadStartedAt,
            computerReadStartedAt,
        )
    val (
        resultList,
        displayedRemote,
        resultWorkflows,
        resultConnectors,
        resultComputers,
        resultPreparation,
        resultRecents,
        resultWorkflowStart,
        resultConnectorStart,
        resultComputerStart) =
        key(
            search,
            onOpenWorkflow != null,
            onOpenArtifact != null,
            onOpenConnector != null,
            onOpenComputer != null,
            remote?.messages == SearchRead.AccessLost,
            remote?.artifacts == SearchRead.AccessLost,
            workflowResults == SearchRead.AccessLost,
            connectorResults == SearchRead.AccessLost,
            computerResults == SearchRead.AccessLost,
        ) {
            retainSearchResultsWhileComposing(incomingResults, search.hasPendingInput)
        }
    // A revoked artifact must also disappear from the held count and preview sequence.
    val resultRemote =
        remember(displayedRemote, remote?.artifacts) {
            val displayed = displayedRemote?.artifacts
            val latest = remote?.artifacts
            if (displayed !is SearchRead.Ready || displayed === latest) displayedRemote
            else {
                val ids =
                    (latest as? SearchRead.Ready)?.rows.orEmpty().mapTo(mutableSetOf()) { it.id }
                displayedRemote.copy(
                    artifacts = displayed.copy(rows = displayed.rows.filter { it.id in ids }),
                )
            }
        }
    val keyword = search.keyword
    val untitled = stringResource(UiR.string.composer_new)
    val matchingChats =
        remember(resultList.threadsByRecency, keyword, untitled, search.type) {
            if (keyword.isEmpty() || !search.type.includes(WorkspaceSearchType.Chats)) emptyList()
            else
                resultList.threadsByRecency.filter {
                    it.hidden != true &&
                        it.searchTitle(untitled).contains(keyword, ignoreCase = true)
                }
        }
    val chatsById =
        remember(resultList.threadsByRecency) { resultList.threadsByRecency.associateBy { it.id } }
    val currentRemote = resultRemote?.takeIf { it.keyword == keyword }
    val counts = buildMap {
        if (keyword.isNotEmpty()) {
            if (
                search.type.includes(WorkspaceSearchType.Chats) &&
                    resultList.confirmedAt != null &&
                    resultList.listReadFailure == null &&
                    resultList.listPhase != ChatReadPhase.Loading
            ) {
                put(WorkspaceSearchType.Chats, SearchCount(matchingChats.size))
            }
            currentRemote?.messages?.settled()?.let { read ->
                if (read.rows.all { it.threadId in chatsById }) {
                    val visible = read.rows.count { chatsById.getValue(it.threadId).hidden != true }
                    put(WorkspaceSearchType.Messages, SearchCount(visible))
                }
            }
            if (onOpenArtifact != null) {
                currentRemote?.artifacts?.settled()?.let {
                    put(
                        WorkspaceSearchType.Artifacts,
                        SearchCount(it.rows.size, it.nextCursor != null),
                    )
                }
            }
            if (onOpenWorkflow != null) {
                resultWorkflows.settled()?.let {
                    put(WorkspaceSearchType.Workflows, SearchCount(it.rows.size))
                }
            }
            if (onOpenConnector != null) {
                resultConnectors.settled()?.let {
                    put(WorkspaceSearchType.Connectors, SearchCount(it.rows.size))
                }
            }
            if (onOpenComputer != null) {
                resultComputers.settled()?.let {
                    put(WorkspaceSearchType.Computers, SearchCount(it.rows.size))
                }
            }
        }
    }
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val inputFocus = searchInputFocus.requester
    val imeVisible = WindowInsets.isImeVisible
    val currentInputFocus by rememberUpdatedState(searchInputFocus)
    val currentImeVisible by rememberUpdatedState(imeVisible)
    val currentFocus by rememberUpdatedState(focus)
    val currentKeyboard by rememberUpdatedState(keyboard)
    val dismissImeOnScroll = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y != 0f) {
                    if (currentInputFocus.isFocused) {
                        currentFocus.clearFocus()
                        currentKeyboard?.hide()
                    } else if (currentImeVisible) {
                        currentKeyboard?.hide()
                    }
                }
                return Offset.Zero
            }
        }
    }
    val contentWidth = Modifier.widthIn(max = 720.dp).fillMaxWidth()
    val typeFocus = remember { WorkspaceSearchType.entries.associateWith { FocusRequester() } }
    val inputMode = LocalInputModeManager.current
    val clearQuery = searchClearAction(inputFocus, search::clearQuery)
    fun dismissInputIme() {
        if (searchInputFocus.isFocused) focus.clearFocus()
        keyboard?.hide()
    }
    fun selectType(type: WorkspaceSearchType): Boolean {
        if (type != search.type) {
            if (!onSelectType(type)) return false
            search.selectType(type)
        }
        if (type == WorkspaceSearchType.Messages && search.keyword.isEmpty()) {
            inputFocus.requestFocus()
            keyboard?.show()
        } else {
            dismissInputIme()
        }
        return true
    }

    val directoryEntries: (@Composable () -> Unit)? =
        if (search.type == WorkspaceSearchType.All && search.keyword.isEmpty()) {
            val directories = buildList {
                if (onOpenWorkflow != null) add(WorkspaceSearchDirectory.Workflows)
                if (onOpenConnector != null) add(WorkspaceSearchDirectory.Connectors)
                if (onOpenArtifact != null) add(WorkspaceSearchDirectory.Artifacts)
                if (onOpenComputer != null) add(WorkspaceSearchDirectory.Computers)
            }
            val returnType = search.directoryCardReturnType
            val resumed = rememberDestinationResumed()
            if (
                resumed &&
                    returnType != null &&
                    (!typesEnabled || directories.none { it.type == returnType })
            ) {
                SideEffect { search.clearDirectoryCardReturn() }
            }
            if (directories.isEmpty()) null
            else {
                {
                    WorkspaceSearchDirectoryEntries(
                        directories = directories,
                        workflowCount = workflowCount,
                        connectedServiceCount = connectedServiceCount,
                        computerCount = computerCount,
                        enabled = typesEnabled,
                        returnType = returnType,
                        onReturnHandled = search::clearDirectoryCardReturn,
                        onSelect = { type ->
                            if (selectType(type) && inputMode.inputMode == InputMode.Keyboard) {
                                search.rememberDirectoryCard(type)
                                typeFocus.getValue(type).requestFocus()
                            }
                        },
                    )
                }
            }
        } else null

    Column(
        Modifier.fillMaxSize()
            .imePadding()
            .then(
                if (includeToolbar) {
                    Modifier.observeReturnFocus(search.returnFocus, active = restoreResultFocus)
                        .testTag("chat_search")
                } else Modifier,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (includeToolbar) {
            WorkspaceSearchHeader(
                search,
                searchInputFocus,
                onClose,
                inputEnabled,
                focusOnEntry,
                onFocused,
                onInputFocusGained,
            )
        }
        Row(
            contentWidth.padding(end = if (trailingFilter != null) 12.dp else 0.dp),
            horizontalArrangement =
                Arrangement.spacedBy(if (trailingFilter != null) 8.dp else 0.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SearchTypes(
                search.type,
                typeFocus,
                Modifier.weight(1f),
                contentPadding =
                    PaddingValues(start = 16.dp, end = if (trailingFilter != null) 0.dp else 16.dp),
                enabled = typesEnabled,
                counts = counts,
                onSelect = { selectType(it) },
            )
            if (trailingFilter != null) {
                trailingFilter(::dismissInputIme)
            }
        }
        Box(
            contentWidth
                .weight(1f)
                .nestedScroll(dismissImeOnScroll)
                .contentFade(
                    search.type,
                    resetKey = search to keyword,
                    enabled = !search.hasPendingInput,
                ),
        ) {
            when (search.type) {
                WorkspaceSearchType.Artifacts ->
                    artifactsTab(clearQuery, typeFocus.getValue(WorkspaceSearchType.Artifacts))
                WorkspaceSearchType.Workflows ->
                    workflowsTab(clearQuery, typeFocus.getValue(WorkspaceSearchType.Workflows))
                WorkspaceSearchType.Connectors ->
                    connectorsTab(clearQuery, typeFocus.getValue(WorkspaceSearchType.Connectors))
                WorkspaceSearchType.Computers ->
                    computersTab(clearQuery, typeFocus.getValue(WorkspaceSearchType.Computers))
                WorkspaceSearchType.All,
                WorkspaceSearchType.Chats,
                WorkspaceSearchType.Messages ->
                    Column(Modifier.fillMaxSize()) {
                        if (startupRecovery != null) {
                            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                                startupRecovery()
                            }
                        }
                        SearchResults(
                            resultList,
                            search,
                            resultRemote,
                            resultWorkflows,
                            resultConnectors,
                            resultComputers,
                            resultPreparation,
                            resultRecents,
                            matchingChats,
                            chatsById,
                            Modifier.weight(1f).fillMaxWidth(),
                            onOpen,
                            onOpenMessage,
                            onOpenWorkflow,
                            onOpenArtifact,
                            onOpenConnector,
                            onOpenComputer,
                            resolveMessageChats,
                            restoreResultFocus,
                            resultWorkflowStart,
                            resultConnectorStart,
                            resultComputerStart,
                            guardResultNavigation = guardResultNavigation,
                            actionErrors = actionErrors,
                            directoryEntries = directoryEntries,
                            onSelectType = { type ->
                                if (
                                    selectType(type) &&
                                        inputMode.inputMode == InputMode.Keyboard &&
                                        (type != WorkspaceSearchType.Messages ||
                                            search.keyword.isNotEmpty())
                                ) {
                                    typeFocus.getValue(type).requestFocus()
                                }
                            },
                        )
                    }
            }
        }
    }
}

private data class SearchCount(val value: Int, val hasMore: Boolean = false)

private fun <T> SearchRead<T>?.settled(): SearchRead.Ready<T>? =
    (this as? SearchRead.Ready)?.takeIf { it.refresh == SearchRefresh.Idle }

@Composable
private fun SearchTypes(
    selectedType: WorkspaceSearchType,
    typeFocus: Map<WorkspaceSearchType, FocusRequester>,
    modifier: Modifier,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp),
    enabled: Boolean = true,
    counts: Map<WorkspaceSearchType, SearchCount>,
    onSelect: (WorkspaceSearchType) -> Unit,
) {
    val locale = LocalConfiguration.current.locales[0]
    val formatter = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val numbers = counts.mapValues { formatter.format(it.value.value) }
    val announcements = counts.mapValues { (type, count) ->
        stringResource(
            if (count.hasMore) R.string.chat_search_count_at_least else R.string.chat_search_count,
            numbers.getValue(type),
        )
    }
    WorkspaceFilterRow(
        WorkspaceSearchType.entries,
        selectedType,
        Role.Tab,
        label = { stringResource(it.label) },
        modifier = modifier,
        contentPadding = contentPadding,
        optionModifier = {
            val announcement = announcements[it]
            Modifier.focusRequester(typeFocus.getValue(it))
                .testTag("search_type_${it.name}")
                .semantics { if (announcement != null) stateDescription = announcement }
        },
        enabled = enabled,
        labelSuffix =
            if (numbers.isEmpty()) null
            else
                { type ->
                    val number = numbers[type]
                    if (number != null) {
                        Text(
                            if (counts.getValue(type).hasMore) "$number+" else number,
                            modifier = Modifier.clearAndSetSemantics {},
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                        )
                    }
                },
        onSelect = onSelect,
    )
}

private data class RankedSearchMatch(val row: SearchItem, val rank: Int, val personal: Boolean)

private fun topSearchMatches(
    keyword: String,
    workflows: List<SearchWorkflowHit>,
    connectors: List<SearchConnectorHit>,
    computers: List<SearchComputerHit> = emptyList(),
): List<SearchItem> {
    fun rank(vararg names: String): Int? =
        when {
            names.any { it.equals(keyword, ignoreCase = true) } -> 0
            names.any { it.startsWith(keyword, ignoreCase = true) } -> 1
            else -> null
        }
    return buildList {
            for (hit in workflows) {
                rank(hit.title, hit.name, "/${hit.name}")?.let {
                    add(RankedSearchMatch(SearchItem.Workflow(hit), it, hit.personal))
                }
            }
            for (hit in connectors) {
                rank(hit.name)?.let {
                    add(RankedSearchMatch(SearchItem.Connector(hit), it, false))
                }
            }
            for (hit in computers) {
                rank(hit.displayName)?.let {
                    add(RankedSearchMatch(SearchItem.Computer(hit), it, !hit.sharedWithMe))
                }
            }
        }
        .sortedWith(
            compareBy<RankedSearchMatch> { it.rank }
                .thenByDescending { it.personal }
                .thenBy { it.row.key },
        )
        .take(GroupedSearchResultLimit)
        .map { it.row }
}

private const val GroupKeyPrefix = "group:"
private const val MessageKeyPrefix = "message:"
private const val WorkflowKeyPrefix = "workflow:"
private const val ArtifactKeyPrefix = "artifact:"
private const val ConnectorKeyPrefix = "connector:"
private const val ComputerKeyPrefix = "computer:"

private fun searchResultType(key: String): WorkspaceSearchType =
    when {
        key.startsWith(GroupKeyPrefix) -> {
            val name = key.removePrefix(GroupKeyPrefix)
            WorkspaceSearchType.entries.firstOrNull { it.name == name } ?: WorkspaceSearchType.All
        }
        key.startsWith(MessageKeyPrefix) -> WorkspaceSearchType.Messages
        key.startsWith(WorkflowKeyPrefix) -> WorkspaceSearchType.Workflows
        key.startsWith(ArtifactKeyPrefix) -> WorkspaceSearchType.Artifacts
        key.startsWith(ConnectorKeyPrefix) -> WorkspaceSearchType.Connectors
        key.startsWith(ComputerKeyPrefix) -> WorkspaceSearchType.Computers
        else -> WorkspaceSearchType.Chats
    }

private val SearchRead<*>?.isReading: Boolean
    get() =
        this == SearchRead.Loading ||
            this == SearchRead.Retrying ||
            this is SearchRead.Ready && refresh == SearchRefresh.Reading

private val SearchRead<*>?.isPending: Boolean
    get() =
        isReading ||
            this == SearchRead.Scheduled ||
            this is SearchRead.Ready && refresh == SearchRefresh.Scheduled

private fun <T> SearchRead<T>?.whilePreparingWorkspace(
    preparation: SearchRead<Nothing>?,
): SearchRead<T>? =
    when {
        this == null -> preparation
        preparation == SearchRead.Failed && this !is SearchRead.Ready && isPending -> preparation
        else -> this
    }

private sealed interface SearchItem {
    val key: String
    val isResult
        get() = this !is Group && this != Directories

    data object Directories : SearchItem {
        override val key = "search_directories"
    }

    data class Group(
        val type: WorkspaceSearchType,
        @StringRes val title: Int,
        val more: Boolean,
        val separated: Boolean,
    ) : SearchItem {
        override val key = "$GroupKeyPrefix${type.name}"
    }

    data class Chat(val chat: ConfirmedChat) : SearchItem {
        override val key
            get() = chat.id
    }

    data class Message(val message: SearchMessageHit, val chat: ConfirmedChat) : SearchItem {
        override val key = "$MessageKeyPrefix${message.threadId}:${message.seqId}"
    }

    data class Workflow(val workflow: SearchWorkflowHit) : SearchItem {
        override val key = "$WorkflowKeyPrefix${workflow.id}"
    }

    data class Artifact(val artifact: SearchArtifactHit) : SearchItem {
        override val key = "$ArtifactKeyPrefix${artifact.id}"
    }

    data class Connector(val connector: SearchConnectorHit) : SearchItem {
        override val key = "$ConnectorKeyPrefix${connector.target.wireKey}"
    }

    data class Computer(val computer: SearchComputerHit) : SearchItem {
        override val key = "$ComputerKeyPrefix${computer.id}"
    }
}

private fun <T> MutableList<SearchItem>.addGroup(
    type: WorkspaceSearchType,
    title: Int,
    rows: List<T>,
    compact: Boolean,
    more: Boolean = false,
    item: (T) -> SearchItem,
) {
    if (rows.isEmpty()) return
    add(
        SearchItem.Group(
            type,
            title,
            more = compact && (more || rows.size > GroupedSearchResultLimit),
            separated = isNotEmpty() && last() != SearchItem.Directories,
        ),
    )
    val count = if (compact) minOf(rows.size, GroupedSearchResultLimit) else rows.size
    for (index in 0 until count) add(item(rows[index]))
}

@Composable
private fun SearchResults(
    list: ChatListUiState,
    search: ChatSearchState,
    remote: WorkspaceSearchResults?,
    workflowResults: SearchRead<SearchWorkflowHit>?,
    connectorResults: SearchRead<SearchConnectorHit>?,
    computerResults: SearchRead<SearchComputerHit>?,
    workspacePreparation: SearchRead<Nothing>?,
    recentlyOpened: List<String>,
    matchingChats: List<ConfirmedChat>,
    chatsById: Map<String, ConfirmedChat>,
    modifier: Modifier,
    onOpen: (ConfirmedChat) -> Unit,
    onOpenMessage: (SearchMessageHit) -> Unit,
    onOpenWorkflow: ((SearchWorkflowHit) -> Unit)?,
    onOpenArtifact: ((String, ArtifactPreviewVisit?) -> Unit)?,
    onOpenConnector: ((SearchConnectorHit) -> Unit)?,
    onOpenComputer: ((SearchComputerHit) -> Unit)?,
    resolveMessageChats: suspend (Set<String>) -> Set<String>,
    restoreResultFocus: Boolean,
    workflowReadStartedAt: TimeMark?,
    connectorReadStartedAt: TimeMark?,
    computerReadStartedAt: TimeMark?,
    guardResultNavigation: (() -> Unit) -> Unit,
    actionErrors: @Composable (SnackbarHostState) -> List<PaneFeedbackError?>,
    directoryEntries: (@Composable () -> Unit)?,
    onSelectType: (WorkspaceSearchType) -> Unit,
) {
    val keyword = search.keyword
    val type = search.type
    val untitled = stringResource(UiR.string.composer_new)
    val archived = stringResource(R.string.chat_archived)
    val visibleChats =
        remember(list.threadsByRecency) { list.threadsByRecency.filter { it.hidden != true } }
    val projectNames = remember(list.projects) { list.projects.associate { it.id to it.name } }
    val recent =
        remember(chatsById, recentlyOpened) {
            recentlyOpened.mapNotNull { id ->
                chatsById[id]?.takeUnless { it.hidden == true || it.archived }
            }
        }
    val showChats = type.includes(WorkspaceSearchType.Chats)
    val grouped = type == WorkspaceSearchType.All && keyword.isNotEmpty()
    val chats =
        remember(visibleChats, recent, keyword, showChats, matchingChats) {
            if (!showChats) return@remember emptyList()
            if (keyword.isEmpty()) {
                recent.ifEmpty {
                    visibleChats
                        .asSequence()
                        .filterNot { it.archived }
                        .take(RecentSearchChatLimit)
                        .toList()
                }
            } else {
                matchingChats
            }
        }
    val remoteActive = keyword.isNotEmpty() && remote != null
    val currentRemote = remote?.takeIf { it.keyword == keyword }
    val messageRead =
        (currentRemote?.messages ?: SearchRead.Scheduled.takeIf { remoteActive })
            .whilePreparingWorkspace(workspacePreparation)
            .takeIf { keyword.isNotEmpty() && type.includes(WorkspaceSearchType.Messages) }
    val workflowRead =
        workflowResults
            .takeIf { onOpenWorkflow != null }
            .whilePreparingWorkspace(workspacePreparation)
            .takeIf { keyword.isNotEmpty() && type == WorkspaceSearchType.All }
    val artifactResults =
        (currentRemote?.artifacts ?: SearchRead.Scheduled).takeIf {
            remoteActive && onOpenArtifact != null
        }
    val artifactRead =
        artifactResults.whilePreparingWorkspace(workspacePreparation).takeIf {
            keyword.isNotEmpty() && type == WorkspaceSearchType.All
        }
    val connectorRead =
        connectorResults
            .takeIf { onOpenConnector != null }
            .whilePreparingWorkspace(workspacePreparation)
            .takeIf { keyword.isNotEmpty() && type == WorkspaceSearchType.All }
    val computerRead =
        computerResults
            .takeIf { onOpenComputer != null }
            .whilePreparingWorkspace(workspacePreparation)
            .takeIf { keyword.isNotEmpty() && type == WorkspaceSearchType.All }
    val reads = listOf(messageRead, workflowRead, artifactRead, connectorRead, computerRead)
    val messageHits = (messageRead as? SearchRead.Ready)?.rows.orEmpty()
    val messages =
        remember(messageHits, chatsById) {
            messageHits.mapNotNull { hit ->
                chatsById[hit.threadId]
                    ?.takeUnless { it.hidden == true }
                    ?.let { SearchItem.Message(hit, it) }
            }
        }
    val missingMessageChats =
        remember(messageHits, chatsById) {
            messageHits.asSequence().map { it.threadId }.filterNot(chatsById::containsKey).toSet()
        }
    var unresolvedChats by remember(keyword, messageHits) { mutableStateOf(emptySet<String>()) }
    val uncheckedChats = missingMessageChats - unresolvedChats
    if (missingMessageChats.isNotEmpty()) {
        val latestMissingChats by rememberUpdatedState(missingMessageChats)
        val latestListConfirmation by rememberUpdatedState(list.confirmedAt)
        LaunchedWhileInteractive(keyword, messageHits) {
            // Composition can hide a snapshot that briefly contained a matched chat.
            snapshotFlow { latestListConfirmation to (latestMissingChats - unresolvedChats) }
                .collect { (_, chats) ->
                    if (chats.isNotEmpty()) unresolvedChats += resolveMessageChats(chats)
                }
        }
    }
    val workflows = (workflowRead as? SearchRead.Ready)?.rows.orEmpty()
    val artifactPage = artifactRead as? SearchRead.Ready
    val artifacts = artifactPage?.rows.orEmpty()
    val artifactCursor = artifactPage?.nextCursor
    val connectors = (connectorRead as? SearchRead.Ready)?.rows.orEmpty()
    val computers = (computerRead as? SearchRead.Ready)?.rows.orEmpty()
    val computerDates = if (computers.isNotEmpty()) rememberLocalActivityDates() else null
    val computerExpiries =
        remember(computers) {
            if (computers.isEmpty()) emptyList()
            else computers.flatMap { it.device.timedExpiries() }
        }
    val computerNow = if (computers.isNotEmpty()) rememberExpiryClock(computerExpiries) else null
    val topMatches =
        remember(grouped, keyword, workflows, connectors, computers) {
            if (grouped) topSearchMatches(keyword, workflows, connectors, computers)
            else emptyList()
        }
    val hasDirectories = directoryEntries != null
    val items =
        remember(
            grouped,
            keyword,
            chats,
            messages,
            workflows,
            artifacts,
            artifactCursor,
            connectors,
            computers,
            recent.isNotEmpty(),
            hasDirectories,
            topMatches,
        ) {
            buildList {
                if (hasDirectories) add(SearchItem.Directories)
                addGroup(
                    WorkspaceSearchType.All,
                    R.string.chat_search_top_match,
                    topMatches,
                    compact = false,
                    item = { it },
                )
                val chatHeading =
                    when {
                        keyword.isNotEmpty() -> R.string.chat_list_title
                        recent.isNotEmpty() -> R.string.chat_search_recently_opened
                        else -> R.string.chat_search_recent
                    }
                addGroup(
                    WorkspaceSearchType.Chats,
                    chatHeading,
                    chats,
                    grouped,
                    item = { SearchItem.Chat(it) },
                )
                addGroup(
                    WorkspaceSearchType.Messages,
                    R.string.chat_search_messages,
                    messages,
                    grouped,
                    item = { it },
                )
                addGroup(
                    WorkspaceSearchType.Workflows,
                    R.string.chat_search_workflows,
                    workflows.filter { SearchItem.Workflow(it) !in topMatches },
                    grouped,
                    more = topMatches.any { it is SearchItem.Workflow },
                    item = { SearchItem.Workflow(it) },
                )
                addGroup(
                    WorkspaceSearchType.Artifacts,
                    R.string.chat_search_artifacts,
                    artifacts,
                    grouped,
                    more = artifactCursor != null,
                    item = { SearchItem.Artifact(it) },
                )
                addGroup(
                    WorkspaceSearchType.Connectors,
                    ConnectorsR.string.connector_title,
                    connectors.filter { SearchItem.Connector(it) !in topMatches },
                    grouped,
                    more = topMatches.any { it is SearchItem.Connector },
                    item = { SearchItem.Connector(it) },
                )
                addGroup(
                    WorkspaceSearchType.Computers,
                    R.string.chat_search_computers,
                    computers.filter { SearchItem.Computer(it) !in topMatches },
                    grouped,
                    more = topMatches.any { it is SearchItem.Computer },
                    item = { SearchItem.Computer(it) },
                )
            }
        }
    val listFailure = list.listReadFailure
    val needsMessageChats = missingMessageChats.isNotEmpty()
    val needsChatList = showChats || needsMessageChats
    val confirmedChats = list.confirmedAt != null
    val listFailed = listFailure == ChatListReadFailure.NeedsRetry
    val workspacePreparationFailed = workspacePreparation == SearchRead.Failed
    val waitingForList =
        !workspacePreparationFailed &&
            (needsChatList && !confirmedChats && !listFailed ||
                needsMessageChats &&
                    (uncheckedChats.isNotEmpty() ||
                        list.listPhase == ChatReadPhase.Loading ||
                        !listFailed && listFailure == ChatListReadFailure.Retrying))
    val waitingForMessageMetadata = needsMessageChats && waitingForList
    val remotePending = reads.any { it.isPending } || waitingForMessageMetadata
    val pending = waitingForList || remotePending
    val reading = waitingForList || reads.any { it.isReading }
    fun waitingForResult(key: String): Boolean =
        when (searchResultType(key)) {
            WorkspaceSearchType.Chats -> showChats && waitingForList
            WorkspaceSearchType.Messages -> messageRead.isPending || waitingForMessageMetadata
            WorkspaceSearchType.Workflows -> workflowRead.isPending
            WorkspaceSearchType.Artifacts -> artifactRead.isPending
            WorkspaceSearchType.Connectors -> connectorRead.isPending
            WorkspaceSearchType.Computers -> computerRead.isPending
            WorkspaceSearchType.All -> pending
        }
    val chatRefreshFailed =
        needsChatList && (listFailed || workspacePreparationFailed && !confirmedChats)
    val messageChatsUnavailable = needsMessageChats && !waitingForList
    val readFailed = chatRefreshFailed || messageChatsUnavailable || reads.any { it.hasFailure }
    val hasResults = items.any { it.isResult }
    val confirmedEmpty =
        !hasResults &&
            (!needsChatList || confirmedChats) &&
            !pending &&
            !readFailed &&
            reads.all { it == null || it is SearchRead.Ready }
    val showFailure = readFailed && !pending && !hasResults
    // While refreshing, retain the empty state already presented for this query and tab.
    var hadConfirmedEmpty by remember(keyword, type) { mutableStateOf(false) }
    val canRetainEmpty = !hasResults && !showFailure && reads.none { it == SearchRead.AccessLost }
    val showEmpty = confirmedEmpty || canRetainEmpty && hadConfirmedEmpty
    SideEffect {
        hadConfirmedEmpty = showEmpty
    }
    val activeReadStart =
        listOfNotNull(
                currentRemote?.messagesReadStartedAt.takeIf { messageRead.isReading },
                currentRemote?.artifactsReadStartedAt.takeIf { artifactRead.isReading },
                workflowReadStartedAt.takeIf { workflowRead.isReading },
                connectorReadStartedAt.takeIf { connectorRead.isReading },
                computerReadStartedAt.takeIf { computerRead.isReading },
                list.listSkeletonStartedAt.takeIf { waitingForList },
            )
            .maxByOrNull { it.elapsedNow() }
    val scopeStartedAt = search.scopeStartedAt
    // A retained request starts contributing wait time when it enters the new filter or query.
    val feedbackStart = activeReadStart?.let { startedAt ->
        scopeStartedAt?.takeIf { it.elapsedNow() < startedAt.elapsedNow() } ?: startedAt
    }
    // Two selection changes can return to the same keyword and type before the next frame.
    val showDelayedFeedback =
        key(keyword, type, scopeStartedAt) {
            rememberContentReadFeedbackAfter(
                ContentReadFeedbackDelayMillis.takeIf { pending },
                start = reading,
                startedAt = feedbackStart,
            )
        }
    val showSkeleton = showDelayedFeedback && !hasResults && !showEmpty
    val listRetryDelay = if (scopeStartedAt == null) 0L else ContentReadFeedbackDelayMillis
    val showListRetryProgress =
        rememberContentReadFeedbackAfter(
            listRetryDelay.takeIf {
                needsChatList && !workspacePreparationFailed && list.listRetryProgressVisible
            },
            readScope = scopeStartedAt,
            startedAt = scopeStartedAt,
        )
    val showProgress = (hasResults || showEmpty) && (showDelayedFeedback || showListRetryProgress)
    val failureLabel =
        if (chatRefreshFailed && showChats && !grouped) R.string.chat_search_chats_failed
        else UiR.string.chat_list_first_load_failed
    val accessFailure =
        R.string.chat_search_messages_failed.takeIf {
            type == WorkspaceSearchType.Messages && messageRead == SearchRead.AccessLost
        }
    val showReadNotice = readFailed && !pending && !showFailure
    val readNotice =
        if (showChats && !grouped && chatRefreshFailed) R.string.chat_search_saved_chats
        else R.string.chat_search_unavailable
    val resumed = rememberDestinationResumed()
    SideEffect { if (resumed) search.updateReadFailure(showReadNotice) }
    val snackbar =
        rememberPaneReadFeedback(
            search.readAnnouncements,
            search.readFailureRound.takeIf { showReadNotice },
            readNotice,
            extraErrors = actionErrors,
        )
    val resultFocus = remember { FocusRequester() }
    val anchor = search.pendingAnchor
    val inputMode = LocalInputModeManager.current
    val activeRestoreResultFocus = restoreResultFocus && resumed
    val pendingReturn = search.returnFocus.pending
    val request = pendingReturn.takeIf { activeRestoreResultFocus }
    val pendingFocus = request?.rowKey
    val position = search.position
    if (resumed && (pendingReturn != null || anchor != null)) {
        LaunchedEffect(search, pendingReturn, anchor) {
            position.awaitUserDrag()
            pendingReturn?.let(search.returnFocus::finish)
            if (search.pendingAnchor === anchor) search.restorePosition(null)
        }
    }
    val (wasAtTop, previousPosition, firstResult) =
        Snapshot.withoutReadObservation {
            val previous = search.savedAnchor()
            val atTop =
                position.firstVisibleItemIndex == 0 && position.firstVisibleItemScrollOffset == 0
            val result = position.layoutInfo.visibleItemsInfo.firstOrNull { it.contentType == true }
            Triple(atTop, previous, result)
        }
    LaunchedEffect(items) {
        if (anchor != null || pendingFocus != null || position.isScrollInProgress) {
            return@LaunchedEffect
        }
        if (items.isEmpty()) return@LaunchedEffect
        if (wasAtTop) {
            position.requestScrollToItem(0)
        } else if (previousPosition != null && firstResult != null) {
            val index = items.indexOfFirst { it.key == firstResult.key }
            when {
                index < 0 ->
                    position.requestScrollToItem(
                        previousPosition.index.coerceAtMost(items.lastIndex),
                        previousPosition.offset,
                    )
                // LazyColumn tracks the key of its first item, which can be a group heading.
                previousPosition.key != firstResult.key &&
                    previousPosition.key != SearchItem.Directories.key ->
                    position.requestScrollToItem(index, -firstResult.offset)
            }
        }
    }
    val waitingForAnchor = anchor?.let { waitingForResult(it.key) } == true
    LaunchedWhenInteractive(anchor, items, waitingForAnchor, pendingFocus) {
        if (anchor != null) {
            val index = items.indexOfFirst { it.key == anchor.key }.takeIf { it >= 0 }
            // Use the selected result as the position if its former anchor is still loading.
            if (
                index != null ||
                    !waitingForAnchor ||
                    pendingFocus != null && items.any { it.key == pendingFocus }
            ) {
                val fallback = anchor.index.coerceAtMost(items.lastIndex).takeIf { it >= 0 }
                search.restorePosition(index ?: fallback)
            }
        }
    }
    val waitingForFocus = pendingFocus?.let(::waitingForResult) == true
    LaunchedEffect(request, anchor, items, waitingForFocus) {
        if (request == null || !search.returnFocus.isCurrent(request, inputMode.inputMode)) {
            return@LaunchedEffect
        }
        val index = items.indexOfFirst { it.key == request.rowKey }
        if (index < 0 && !waitingForFocus) {
            val alternative =
                request.previousIndex
                    ?.takeIf { searchResultType(request.rowKey) == WorkspaceSearchType.Artifacts }
                    ?.let { previous ->
                        items
                            .withIndex()
                            .filter { it.value.isResult }
                            .minByOrNull { abs(it.index - previous) }
                            ?.value
                    }
            if (alternative != null) {
                search.returnFocus.returningFrom(
                    alternative.key,
                    inputMode.inputMode,
                    keyboardOnly = false,
                )
            } else {
                search.returnFocus.restore(
                    request,
                    inputMode.inputMode,
                    requestFocus = { resultFocus.requestFocus() },
                )
            }
        } else if (index >= 0 && anchor == null) {
            if (search.position.layoutInfo.visibleItemsInfo.none { it.key == request.rowKey }) {
                search.position.scrollToItem(index)
            }
        }
    }
    val segmentPositions = remember(items) { searchSegmentPositions(items) }
    BoxWithConstraints(modifier) {
        val viewportHeight = maxHeight
        LazyColumn(
            Modifier.fillMaxSize()
                .focusRequester(resultFocus)
                .updateFocusOutline(
                    RectangleShape,
                    MaterialTheme.colorScheme.onSurface,
                )
                .focusable()
                .testTag("chat_search_results"),
            state = search.position,
            contentPadding =
                if (showFailure && accessFailure == null && !hasDirectories)
                    PaddingValues(horizontal = 16.dp)
                else
                    PaddingValues(
                        bottom =
                            if (showEmpty) workspaceSearchEmptyBottomPadding
                            else workspaceHubListBottomPadding,
                    ),
        ) {
            itemsIndexed(
                items,
                key = { _, it -> it.key },
                contentType = { _, it -> it.isResult },
            ) { index, row ->
                when (row) {
                    SearchItem.Directories -> directoryEntries?.invoke()
                    is SearchItem.Group -> SearchGroup(row) { onSelectType(row.type) }
                    is SearchItem.Chat -> {
                        val chat = row.chat
                        val project = projectNames[chat.projectId]
                        val metadata =
                            listOfNotNull(project, archived.takeIf { chat.archived })
                                .joinToString(" · ")
                                .ifEmpty { null }
                        SearchResult(
                            search,
                            row.key,
                            checkNotNull(segmentPositions[index]),
                            activeRestoreResultFocus,
                            highlightedSearchText(chat.searchTitle(untitled), keyword),
                            icon = UiR.drawable.okou_ic_chat.takeIf { grouped },
                            metadata = metadata,
                        ) {
                            guardResultNavigation {
                                search.returnToResult(row.key, inputMode.inputMode)
                                onOpen(chat)
                            }
                        }
                    }
                    is SearchItem.Message -> {
                        val hit = row.message
                        val chat = row.chat
                        val metadata =
                            listOfNotNull(
                                    projectNames[chat.projectId],
                                    archived.takeIf { chat.archived },
                                )
                                .joinToString(" · ")
                                .ifEmpty { null }
                        SearchResult(
                            search,
                            row.key,
                            checkNotNull(segmentPositions[index]),
                            activeRestoreResultFocus,
                            highlightedSearchText(chat.searchTitle(untitled), keyword),
                            icon = UiR.drawable.okou_ic_chat_bubble.takeIf { grouped },
                            snippet =
                                if (hit.content.isBlank()) null
                                else {
                                    { SearchResultExcerpt(hit.content, hit.ranges) }
                                },
                            metadata = metadata,
                        ) {
                            guardResultNavigation {
                                search.returnToResult(row.key, inputMode.inputMode)
                                onOpenMessage(hit)
                            }
                        }
                    }
                    is SearchItem.Workflow -> {
                        val hit = row.workflow
                        SearchResult(
                            search,
                            row.key,
                            checkNotNull(segmentPositions[index]),
                            activeRestoreResultFocus,
                            highlightedSearchText(hit.title, keyword),
                            icon = UiR.drawable.okou_ic_account_tree,
                            badge =
                                if (row in topMatches) R.string.chat_search_workflow_match
                                else null,
                            snippet =
                                hit.description?.takeIf(String::isNotBlank)?.let { purpose ->
                                    {
                                        val match = purpose.searchMatch(keyword)
                                        if (match == null)
                                            SearchExcerptText(AnnotatedString(purpose))
                                        else SearchResultExcerpt(purpose, listOf(match))
                                    }
                                },
                        ) {
                            guardResultNavigation {
                                search.returnToResult(row.key, inputMode.inputMode)
                                onOpenWorkflow?.invoke(hit)
                            }
                        }
                    }
                    is SearchItem.Artifact -> {
                        val hit = row.artifact
                        SearchResult(
                            search,
                            row.key,
                            checkNotNull(segmentPositions[index]),
                            activeRestoreResultFocus,
                            highlightedSearchText(hit.title, keyword),
                            icon = UiR.drawable.okou_ic_description,
                            metadata = stringResource(hit.kind.label()),
                        ) {
                            val visit =
                                items
                                    .filterIsInstance<SearchItem.Artifact>()
                                    .map {
                                        ArtifactItem(
                                            it.artifact.id,
                                            it.artifact.title,
                                            it.artifact.kind,
                                            null,
                                            it.artifact.thumbnail,
                                        )
                                    }
                                    .artifactVisit(hit.id)
                            guardResultNavigation {
                                search.returnToResult(row.key, inputMode.inputMode)
                                onOpenArtifact?.invoke(hit.id, visit)
                            }
                        }
                    }
                    is SearchItem.Connector -> {
                        val hit = row.connector
                        val snippetText =
                            if (hit.accounts.isEmpty()) {
                                if (hit.entry.isCustom) customConnectorSubtitle(hit.entry)
                                else hit.entry.description.takeIf(String::isNotBlank)
                            } else null
                        SearchResult(
                            search,
                            row.key,
                            checkNotNull(segmentPositions[index]),
                            activeRestoreResultFocus,
                            highlightedSearchText(hit.name, keyword),
                            icon = R.drawable.ic_extension,
                            badge =
                                if (row in topMatches) R.string.chat_search_connector_match
                                else null,
                            snippet =
                                when {
                                    hit.accounts.isNotEmpty() -> {
                                        {
                                            ConnectorDirectoryStatus(
                                                hit.accounts,
                                                hit.accounts.size,
                                            )
                                        }
                                    }
                                    snippetText != null -> {
                                        {
                                            val match = snippetText.searchMatch(keyword)
                                            if (match == null)
                                                SearchExcerptText(AnnotatedString(snippetText))
                                            else SearchResultExcerpt(snippetText, listOf(match))
                                        }
                                    }
                                    else -> null
                                },
                        ) {
                            guardResultNavigation {
                                search.returnToResult(row.key, inputMode.inputMode)
                                onOpenConnector?.invoke(hit)
                            }
                        }
                    }
                    is SearchItem.Computer -> {
                        val hit = row.computer
                        val metadata =
                            remoteDeviceSummaryText(
                                    device = hit.device,
                                    presence = hit.presence,
                                    now = checkNotNull(computerNow),
                                    dates = checkNotNull(computerDates),
                                )
                                .ifEmpty { null }
                        SearchResult(
                            search,
                            row.key,
                            checkNotNull(segmentPositions[index]),
                            activeRestoreResultFocus,
                            highlightedSearchText(hit.displayName, keyword),
                            icon = hit.device.iconResource(),
                            badge =
                                when {
                                    row !in topMatches -> null
                                    hit.device.isAndroidHost -> R.string.chat_search_android_match
                                    else -> R.string.chat_search_computer_match
                                },
                            metadata = metadata,
                        ) {
                            guardResultNavigation {
                                search.returnToResult(row.key, inputMode.inputMode)
                                onOpenComputer?.invoke(hit)
                            }
                        }
                    }
                }
            }
            if (showSkeleton) {
                item(key = "search_loading") {
                    SearchResultSkeleton(
                        if (remotePending) R.string.chat_search_loading else R.string.chat_loading,
                        supporting = keyword.isNotEmpty() && type != WorkspaceSearchType.Chats,
                    )
                }
            }
            if (showFailure) {
                item(key = "search_status") {
                    if (accessFailure == null) {
                        ContentReadFailure(
                            failureLabel,
                            Modifier.fillMaxWidth()
                                .heightIn(min = viewportHeight)
                                .padding(horizontal = if (hasDirectories) 16.dp else 0.dp),
                        )
                    } else {
                        ContentReadFeedback(
                            accessFailure,
                            Modifier.padding(horizontal = 16.dp, vertical = 24.dp),
                        )
                    }
                }
            } else if (showEmpty) {
                item(key = "search_empty") {
                    if (keyword.isEmpty()) {
                        Text(
                            stringResource(R.string.chat_search_enter_keyword),
                            Modifier.padding(16.dp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    } else {
                        SearchEmpty(
                            type,
                            (viewportHeight - workspaceSearchEmptyBottomPadding).coerceAtLeast(
                                0.dp,
                            ),
                            onSelectType,
                        )
                    }
                }
            }
        }
        key(keyword, type, scopeStartedAt) {
            ContentReadProgress(R.string.chat_search_loading, visible = showProgress)
        }
        Box(Modifier.align(Alignment.BottomCenter)) {
            WorkspaceFeedbackHost(
                snackbar,
                Modifier.padding(bottom = 8.dp),
                manageTimeout = false,
                surfaceModifier = Modifier.testTag("chat_search_feedback"),
            )
        }
    }
}

private fun searchSegmentPositions(items: List<SearchItem>): List<SegmentedRowPosition?> {
    val result = arrayOfNulls<SegmentedRowPosition>(items.size)
    var start = 0
    while (start < items.size) {
        if (!items[start].isResult) {
            start++
            continue
        }
        var end = start + 1
        while (end < items.size && items[end].isResult) end++
        val count = end - start
        for (i in start until end) {
            result[i] = SegmentedRowPosition(i - start, count)
        }
        start = end
    }
    return result.asList()
}

@Composable
private fun SearchGroup(group: SearchItem.Group, onMore: () -> Unit) {
    val label = stringResource(group.title)
    val moreLabel = stringResource(R.string.chat_search_view_type, label)
    Row(
        Modifier.fillMaxWidth()
            .padding(
                start = 16.dp,
                end = if (group.more) 4.dp else 16.dp,
                top = if (group.separated) 12.dp else 8.dp,
                bottom = if (group.more) 0.dp else 8.dp,
            ),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        WorkspaceSearchGroupHeading(
            label,
            Modifier.weight(1f),
            topPadding = 0.dp,
            bottomPadding = 0.dp,
        )
        if (group.more) {
            OkouActionButton(
                label = stringResource(R.string.chat_search_view_all),
                onClick = onMore,
                modifier =
                    Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).semantics {
                        contentDescription = moreLabel
                    },
                treatment = OkouActionTreatment.Text,
            )
        }
    }
}

@Composable
private fun SearchResult(
    search: ChatSearchState,
    key: String,
    position: SegmentedRowPosition,
    restoreResultFocus: Boolean,
    title: AnnotatedString,
    icon: Int? = null,
    @StringRes badge: Int? = null,
    snippet: @Composable (() -> Unit)? = null,
    metadata: String? = null,
    onOpen: () -> Unit,
) {
    val rowFocus = remember { FocusRequester() }
    val inputMode = LocalInputModeManager.current
    val request =
        search.returnFocus.pending?.takeIf {
            restoreResultFocus && it.rowKey == key && search.pendingAnchor == null
        }
    LaunchedEffect(request) {
        if (request != null) {
            search.returnFocus.restore(
                request,
                inputMode.inputMode,
                requestFocus = { rowFocus.requestFocus(FocusDirection.Enter) },
            )
        }
    }
    OkouSegmentedItem(
        position = position,
        onClick = onOpen,
        modifier = Modifier.focusRequester(rowFocus),
        leadingContent =
            icon?.let {
                {
                    Icon(
                        painterResource(it),
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                }
            },
        overlineContent =
            badge?.let {
                { Text(stringResource(it), maxLines = 1, overflow = TextOverflow.Ellipsis) }
            },
        supportingContent =
            when {
                metadata == null -> snippet
                snippet == null -> {
                    { Text(metadata, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
                else -> {
                    {
                        Column {
                            snippet()
                            Text(metadata, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            },
    ) {
        Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun SearchResultSkeleton(@StringRes loadingLabel: Int, supporting: Boolean) {
    val label = stringResource(loadingLabel)
    val textMeasurer = rememberTextMeasurer()
    val count = 6
    Column(Modifier.semantics { contentDescription = label }) {
        val widths = listOf(.56f, .70f, .44f)
        repeat(count) { index ->
            OkouSegmentedItem(
                position = SegmentedRowPosition(index, count),
                topOffset = 8.dp,
                supportingContent =
                    if (supporting) {
                        { OkouMeasuredSkeletonLine(.4f, textMeasurer) }
                    } else null,
            ) {
                OkouMeasuredSkeletonLine(widths[index % widths.size], textMeasurer)
            }
        }
    }
}

@Composable
private fun SearchEmpty(
    type: WorkspaceSearchType,
    viewportHeight: Dp,
    onSelectType: (WorkspaceSearchType) -> Unit,
) {
    val recovery: (@Composable () -> Unit)? =
        if (type == WorkspaceSearchType.All) null
        else {
            {
                OkouActionButton(
                    label = stringResource(R.string.chat_search_all_types),
                    onClick = { onSelectType(WorkspaceSearchType.All) },
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    treatment = OkouActionTreatment.Text,
                )
            }
        }
    val emptyLabel =
        when (type) {
            WorkspaceSearchType.Chats -> R.string.chat_search_empty
            WorkspaceSearchType.Messages -> R.string.chat_search_no_messages
            else -> UiR.string.chat_search_no_results
        }
    ContentEmpty(
        emptyLabel,
        viewportHeight,
        modifier = Modifier.padding(horizontal = 16.dp),
        action = recovery,
    )
}

@get:StringRes
internal val WorkspaceSearchType.label: Int
    get() =
        when (this) {
            WorkspaceSearchType.All -> UiR.string.chat_search_all
            WorkspaceSearchType.Chats -> R.string.chat_list_title
            WorkspaceSearchType.Messages -> R.string.chat_search_messages
            WorkspaceSearchType.Artifacts -> R.string.chat_search_artifacts
            WorkspaceSearchType.Workflows -> R.string.chat_search_workflows
            WorkspaceSearchType.Connectors -> ConnectorsR.string.connector_title
            WorkspaceSearchType.Computers -> R.string.chat_search_computers
        }

@get:StringRes
private val WorkspaceSearchType.searchHint: Int
    get() =
        when (this) {
            WorkspaceSearchType.All -> R.string.chat_search_workspace
            WorkspaceSearchType.Chats -> R.string.chat_search_chats
            WorkspaceSearchType.Messages -> R.string.chat_search_messages_hint
            WorkspaceSearchType.Artifacts -> R.string.artifact_search
            WorkspaceSearchType.Workflows -> R.string.workflow_search
            WorkspaceSearchType.Connectors -> R.string.connector_search
            WorkspaceSearchType.Computers -> R.string.computer_search
        }

@Composable
private fun highlightedSearchText(text: String, keyword: String): AnnotatedString {
    val match = text.searchMatch(keyword)
    val matchStyle = searchMatchStyle()
    return buildAnnotatedString {
        append(text)
        if (match != null) addStyle(matchStyle, match.first, match.last + 1)
    }
}

private fun String.searchMatch(keyword: String): IntRange? {
    if (keyword.isEmpty()) return null
    val start = indexOf(keyword, ignoreCase = true)
    return if (start >= 0) start until start + keyword.length else null
}

@Composable
private fun searchMatchStyle() =
    SpanStyle(color = MaterialTheme.colorScheme.onSurface, fontWeight = searchMatchWeight)

@Composable
private fun SearchExcerptText(
    text: AnnotatedString,
    onTextLayout: (TextLayoutResult) -> Unit = {},
) {
    Text(
        text,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        onTextLayout = onTextLayout,
    )
}

@Composable
private fun SearchResultExcerpt(text: String, matches: List<IntRange>) {
    if (text.isBlank()) return
    val first = matches.minByOrNull { it.first }
    val matchStyle = searchMatchStyle()
    val density = LocalDensity.current
    val window = LocalWindowInfo.current.containerSize
    var startAtMatch by remember(text, matches, density, window) { mutableStateOf(false) }
    val leadingContext = if (startAtMatch) 0 else 20
    var from = ((first?.first ?: 0) - leadingContext).coerceIn(0, text.lastIndex)
    var to = ((first?.last?.plus(1) ?: from) + 54).coerceAtMost(text.length)
    if (from > 0 && text[from].isLowSurrogate()) from--
    if (to < text.length && text[to].isLowSurrogate()) to++
    val leading = if (from > 0 && !startAtMatch) 1 else 0
    val snippet = buildAnnotatedString {
        if (leading > 0) append('…')
        // Keep the two-line preview flowing without shifting its match offsets.
        for (index in from until to) {
            val character = text[index]
            append(if (character.isWhitespace()) ' ' else character)
        }
        for (range in matches) {
            val start = maxOf(range.first, from)
            val end = minOf(range.last + 1, to)
            if (start < end) {
                addStyle(
                    matchStyle,
                    start - from + leading,
                    end - from + leading,
                )
            }
        }
        if (to < text.length) append('…')
    }
    SearchExcerptText(snippet) { layout ->
        if (!startAtMatch && first != null && from < first.first && layout.lineCount > 0) {
            val matchEnd = minOf(first.last + 1, text.length) - from + leading
            if (layout.getLineEnd(layout.lineCount - 1, visibleEnd = true) < matchEnd)
                startAtMatch = true
        }
    }
}

private fun ConfirmedChat.searchTitle(untitled: String): String =
    title?.takeIf(String::isNotBlank) ?: untitled
