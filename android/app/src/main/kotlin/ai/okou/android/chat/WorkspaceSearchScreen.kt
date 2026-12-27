package ai.okou.android.chat

import ai.okou.android.ContentEmpty
import ai.okou.android.ContentReadFailure
import ai.okou.android.ContentReadFeedback
import ai.okou.android.ContentReadFeedbackDelayMillis
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.LocalListPaneFocusObserver
import ai.okou.android.ObserveCommittedSearchInput
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.PaneFeedbackError
import ai.okou.android.R
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.WorkspaceFilterRow
import ai.okou.android.WorkspaceSearchBackButton
import ai.okou.android.WorkspaceSearchInput
import ai.okou.android.WorkspaceSearchToolbar
import ai.okou.android.artifacts.ArtifactItem
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.artifactVisit
import ai.okou.android.artifacts.icon
import ai.okou.android.artifacts.label
import ai.okou.android.awaitUserDrag
import ai.okou.android.connectors.ConnectorDirectoryStatus
import ai.okou.android.connectors.customConnectorSubtitle
import ai.okou.android.contentFade
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.currentWindowSizeDp
import ai.okou.android.designsystem.components.navigationandsearch.OkouSearchLoadingRow
import ai.okou.android.designsystem.components.navigationandsearch.OkouSearchResultDefaults
import ai.okou.android.designsystem.components.navigationandsearch.OkouSearchResultRow
import ai.okou.android.designsystem.components.navigationandsearch.OkouSearchResultSupporting
import ai.okou.android.designsystem.components.navigationandsearch.OkouSearchSectionTitle
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.chatlist.R as ChatListR
import ai.okou.android.feature.connectors.R as ConnectorsR
import ai.okou.android.observeReturnFocus
import ai.okou.android.pageBottomInset
import ai.okou.android.rememberContentReadFeedbackAfter
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberExpiryClock
import ai.okou.android.rememberLocalActivityDates
import ai.okou.android.rememberPageBottomInset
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
import androidx.annotation.DrawableRes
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
import androidx.compose.ui.res.pluralStringResource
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
    val workspacePreparation: SearchRead<Nothing>?,
    val recentlyOpened: List<String>,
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
            label = stringResource(R.string.chat_search_short),
            onClear = searchClearAction(inputFocus.requester, search::clearQuery),
            enabled = enabled,
            modifier =
                Modifier.fillMaxWidth()
                    .focusRequester(inputFocus.requester)
                    .then(LocalListPaneFocusObserver.current)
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
    val incomingResults = SearchSources(state, remote, workspacePreparation, recentlyOpened)
    val (resultList, displayedRemote, resultPreparation, resultRecents) =
        key(
            search,
            onOpenWorkflow != null,
            onOpenArtifact != null,
            onOpenConnector != null,
            onOpenComputer != null,
            remote?.messages == SearchRead.AccessLost,
            remote?.artifacts == SearchRead.AccessLost,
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

    LaunchedWhenInteractive(search.typeFocusRequested) {
        if (search.typeFocusRequested) {
            search.typeFocusHandled()
            typeFocus.getValue(search.type).requestFocus()
        }
    }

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
            contentWidth
                .then(LocalListPaneFocusObserver.current)
                .padding(end = if (trailingFilter != null) 16.dp else 0.dp),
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
                            workflowResults,
                            connectorResults,
                            computerResults,
                            resultPreparation,
                            resultRecents,
                            Modifier.weight(1f).fillMaxWidth(),
                            onOpen,
                            onOpenMessage,
                            onOpenWorkflow,
                            onOpenArtifact,
                            onOpenConnector,
                            onOpenComputer,
                            resolveMessageChats,
                            restoreResultFocus,
                            workflowReadStartedAt,
                            connectorReadStartedAt,
                            computerReadStartedAt,
                            guardResultNavigation = guardResultNavigation,
                            actionErrors = actionErrors,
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
    onSelect: (WorkspaceSearchType) -> Unit,
) {
    val listFocus = LocalListPaneFocusObserver.current
    WorkspaceFilterRow(
        WorkspaceSearchType.entries,
        selectedType,
        Role.Tab,
        label = { stringResource(it.label) },
        modifier = modifier,
        contentPadding = contentPadding,
        optionModifier = {
            listFocus.focusRequester(typeFocus.getValue(it)).testTag("search_type_${it.name}")
        },
        enabled = enabled,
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
        get() = this !is Group && this !is Loading

    data class Group(
        val type: WorkspaceSearchType,
        @StringRes val title: Int,
        val more: Boolean,
        val separated: Boolean,
        val count: SearchCount? = null,
    ) : SearchItem {
        override val key = "$GroupKeyPrefix${type.name}"
    }

    data class Chat(val chat: ConfirmedChat) : SearchItem {
        override val key
            get() = chat.id
    }

    /** A chat's best match, which the row opens, and how many of its messages match. */
    data class Message(
        val message: SearchMessageHit,
        val chat: ConfirmedChat,
        val matches: Int,
    ) : SearchItem {
        override val key = "$MessageKeyPrefix${message.threadId}"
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

    data class Loading(@StringRes val label: Int) : SearchItem {
        override val key = "search_loading"
    }
}

private fun <T> MutableList<SearchItem>.addGroup(
    type: WorkspaceSearchType,
    title: Int,
    rows: List<T>,
    compact: Boolean,
    more: Boolean = false,
    count: SearchCount? = null,
    item: (T) -> SearchItem,
) {
    if (rows.isEmpty()) return
    add(
        SearchItem.Group(
            type,
            title,
            more = compact && (more || rows.size > GroupedSearchResultLimit),
            separated = isNotEmpty(),
            count = count,
        ),
    )
    val shown = if (compact) minOf(rows.size, GroupedSearchResultLimit) else rows.size
    for (index in 0 until shown) add(item(rows[index]))
}

/** The rows with [loading] in the section it stands for: Messages, or the end of the list. */
private fun List<SearchItem>.withLoading(
    loading: SearchItem.Loading?,
    inMessages: Boolean,
): List<SearchItem> {
    if (loading == null) return this
    if (!inMessages) return this + loading
    val messages = indexOfLast { it is SearchItem.Message }
    if (messages >= 0) return take(messages + 1) + loading + drop(messages + 1)
    // The heading stands where the group will, after the matches found so far in chats.
    val index =
        indexOfFirst { it is SearchItem.Group && it.type > WorkspaceSearchType.Messages }
            .takeIf { it >= 0 } ?: size
    val heading =
        SearchItem.Group(
            WorkspaceSearchType.Messages,
            R.string.chat_search_messages,
            more = false,
            separated = index > 0,
        )
    val following =
        drop(index).mapIndexed { offset, item ->
            if (offset == 0 && item is SearchItem.Group) item.copy(separated = true) else item
        }
    return take(index) + heading + loading + following
}

private fun recentSearchChats(
    threadsByRecency: List<ConfirmedChat>,
    recentlyOpened: List<String>,
): List<ConfirmedChat> {
    if (threadsByRecency.isEmpty()) return emptyList()
    if (recentlyOpened.isNotEmpty()) {
        val byId = findChatsByIds(threadsByRecency, recentlyOpened.toHashSet())
        if (byId.isNotEmpty()) {
            val saved =
                buildList(minOf(recentlyOpened.size, RecentSearchChatLimit)) {
                    for (id in recentlyOpened) {
                        val chat = byId[id] ?: continue
                        if (chat.hidden != true && !chat.archived) {
                            add(chat)
                            if (size == RecentSearchChatLimit) break
                        }
                    }
                }
            if (saved.isNotEmpty()) return saved
        }
    }
    return buildList(minOf(threadsByRecency.size, RecentSearchChatLimit)) {
        for (chat in threadsByRecency) {
            if (chat.hidden != true && !chat.archived) {
                add(chat)
                if (size == RecentSearchChatLimit) break
            }
        }
    }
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
    onSelectType: (WorkspaceSearchType) -> Unit,
) {
    val keyword = search.keyword
    val type = search.type
    val untitled = stringResource(UiR.string.composer_new)
    val archived = stringResource(ChatListR.string.chat_archived)
    val projectNames = remember(list.projects) { list.projects.associate { it.id to it.name } }
    val showChats = type.includes(WorkspaceSearchType.Chats)
    val grouped = type == WorkspaceSearchType.All && keyword.isNotEmpty()
    val activeRecents = if (keyword.isEmpty() && showChats) recentlyOpened else emptyList()
    val chats =
        remember(list.threadsByRecency, activeRecents, keyword, untitled, showChats) {
            when {
                !showChats -> emptyList()
                keyword.isEmpty() -> recentSearchChats(list.threadsByRecency, activeRecents)
                else ->
                    list.threadsByRecency.filter {
                        it.hidden != true &&
                            it.searchTitle(untitled).contains(keyword, ignoreCase = true)
                    }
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
    val messageChats =
        remember(list.threadsByRecency, messageHits) {
            if (messageHits.isEmpty()) return@remember emptyMap()
            findChatsByIds(
                list.threadsByRecency,
                messageHits.mapTo(HashSet(messageHits.size * 2)) { it.threadId },
            )
        }
    val messages =
        remember(messageHits, messageChats) {
            if (messageHits.isEmpty()) return@remember emptyList()
            // One row per chat, in the order the chats first match.
            messageHits
                .groupBy { it.threadId }
                .mapNotNull { (threadId, hits) ->
                    messageChats[threadId]
                        ?.takeUnless { it.hidden == true }
                        ?.let { SearchItem.Message(hits.first(), it, hits.size) }
                }
        }
    val missingMessageChats =
        remember(messageHits, messageChats) {
            if (messageHits.isEmpty() || messageHits.all { it.threadId in messageChats }) {
                return@remember emptySet()
            }
            buildSet {
                for (hit in messageHits) {
                    if (hit.threadId !in messageChats) add(hit.threadId)
                }
            }
        }
    val counts =
        remember(
            keyword,
            showChats,
            list.confirmedAt,
            list.listReadFailure,
            list.listPhase,
            chats,
            messageRead,
            messages,
            missingMessageChats,
            artifactRead,
            workflowRead,
            connectorRead,
            computerRead,
        ) {
            if (keyword.isEmpty()) return@remember emptyMap()
            buildMap {
                if (
                    showChats &&
                        list.confirmedAt != null &&
                        list.listReadFailure == null &&
                        list.listPhase != ChatReadPhase.Loading
                ) {
                    put(WorkspaceSearchType.Chats, SearchCount(chats.size))
                }
                if (messageRead.settled() != null && missingMessageChats.isEmpty()) {
                    put(WorkspaceSearchType.Messages, SearchCount(messages.sumOf { it.matches }))
                }
                artifactRead.settled()?.let {
                    put(
                        WorkspaceSearchType.Artifacts,
                        SearchCount(it.rows.size, it.nextCursor != null),
                    )
                }
                workflowRead.settled()?.let {
                    put(WorkspaceSearchType.Workflows, SearchCount(it.rows.size))
                }
                connectorRead.settled()?.let {
                    put(WorkspaceSearchType.Connectors, SearchCount(it.rows.size))
                }
                computerRead.settled()?.let {
                    put(WorkspaceSearchType.Computers, SearchCount(it.rows.size))
                }
            }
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
    val dates =
        if (computers.isNotEmpty() || messages.any { it.message.sentAt != null }) {
            rememberLocalActivityDates()
        } else null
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
    val groups =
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
            topMatches,
            counts,
        ) {
            buildList {
                addGroup(
                    WorkspaceSearchType.All,
                    R.string.chat_search_top_match,
                    topMatches,
                    compact = false,
                    item = { it },
                )
                addGroup(
                    WorkspaceSearchType.Chats,
                    if (keyword.isEmpty()) R.string.chat_search_recent
                    else ChatListR.string.chat_list_title,
                    chats,
                    grouped,
                    count = counts[WorkspaceSearchType.Chats],
                    item = { SearchItem.Chat(it) },
                )
                addGroup(
                    WorkspaceSearchType.Messages,
                    R.string.chat_search_messages,
                    messages,
                    grouped,
                    count = counts[WorkspaceSearchType.Messages],
                    item = { it },
                )
                addGroup(
                    WorkspaceSearchType.Workflows,
                    R.string.chat_search_workflows,
                    workflows.filter { SearchItem.Workflow(it) !in topMatches },
                    grouped,
                    more = topMatches.any { it is SearchItem.Workflow },
                    count = counts[WorkspaceSearchType.Workflows],
                    item = { SearchItem.Workflow(it) },
                )
                addGroup(
                    WorkspaceSearchType.Artifacts,
                    R.string.chat_search_artifacts,
                    artifacts,
                    grouped,
                    more = artifactCursor != null,
                    count = counts[WorkspaceSearchType.Artifacts],
                    item = { SearchItem.Artifact(it) },
                )
                addGroup(
                    WorkspaceSearchType.Connectors,
                    ConnectorsR.string.connector_title,
                    connectors.filter { SearchItem.Connector(it) !in topMatches },
                    grouped,
                    more = topMatches.any { it is SearchItem.Connector },
                    count = counts[WorkspaceSearchType.Connectors],
                    item = { SearchItem.Connector(it) },
                )
                addGroup(
                    WorkspaceSearchType.Computers,
                    R.string.chat_search_computers,
                    computers.filter { SearchItem.Computer(it) !in topMatches },
                    grouped,
                    more = topMatches.any { it is SearchItem.Computer },
                    count = counts[WorkspaceSearchType.Computers],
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
    val hasResults = groups.any { it.isResult }
    val confirmedEmpty =
        !hasResults &&
            (!needsChatList || confirmedChats) &&
            !pending &&
            !readFailed &&
            reads.all { it == null || it is SearchRead.Ready }
    val showFailure = readFailed && !pending && !hasResults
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
    val listRetryDelay = if (scopeStartedAt == null) 0L else ContentReadFeedbackDelayMillis
    val showListRetryProgress =
        rememberContentReadFeedbackAfter(
            listRetryDelay.takeIf {
                needsChatList && !workspacePreparationFailed && list.listRetryProgressVisible
            },
            readScope = scopeStartedAt,
            startedAt = scopeStartedAt,
        )
    // iOS puts one loading line in the section still searching, and none anywhere else.
    val searchingMessages = messageRead.isPending || waitingForMessageMetadata
    val loading =
        if (showDelayedFeedback || showListRetryProgress && !showFailure) {
            SearchItem.Loading(
                when {
                    searchingMessages -> R.string.chat_search_messages_loading
                    remotePending -> UiR.string.chat_search_loading
                    else -> ChatListR.string.chat_loading
                },
            )
        } else null
    val items =
        remember(groups, loading, searchingMessages) {
            groups.withLoading(loading, inMessages = searchingMessages)
        }
    // While a refresh is too young to show, retain the empty state already presented for this
    // query and tab.
    var hadConfirmedEmpty by remember(keyword, type) { mutableStateOf(false) }
    val canRetainEmpty = !hasResults && !showFailure && reads.none { it == SearchRead.AccessLost }
    val showEmpty = loading == null && (confirmedEmpty || canRetainEmpty && hadConfirmedEmpty)
    SideEffect {
        hadConfirmedEmpty = showEmpty
    }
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
                previousPosition.key != firstResult.key ->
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
    val bottomInset = rememberPageBottomInset()
    BoxWithConstraints(modifier.then(bottomInset.modifier)) {
        val viewportHeight = maxHeight - bottomInset.height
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
                if (showFailure && accessFailure == null)
                    bottomInset.contentPadding(horizontal = 16.dp)
                else
                    bottomInset.contentPadding(
                        bottom =
                            if (showEmpty) workspaceSearchEmptyBottomPadding
                            else workspaceHubListBottomPadding,
                    ),
        ) {
            itemsIndexed(
                items,
                key = { _, row -> row.key },
                contentType = { _, row -> row.isResult },
            ) { index, row ->
                val separator = items.getOrNull(index + 1)?.isResult == true
                when (row) {
                    is SearchItem.Group -> SearchGroup(row) { onSelectType(row.type) }
                    is SearchItem.Loading -> OkouSearchLoadingRow(stringResource(row.label))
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
                            activeRestoreResultFocus,
                            highlightedSearchText(chat.searchTitle(untitled), keyword),
                            icon = UiR.drawable.okou_ic_chat,
                            separator = separator,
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
                                    hit.sentAt?.let { time ->
                                        dates?.let { it.dayLabel(it.dayOf(time)) }
                                    },
                                    if (row.matches > 1) {
                                        pluralStringResource(
                                            R.plurals.chat_search_matches,
                                            row.matches,
                                            row.matches,
                                        )
                                    } else null,
                                )
                                .joinToString(" · ")
                                .ifEmpty { null }
                        SearchResult(
                            search,
                            row.key,
                            activeRestoreResultFocus,
                            highlightedSearchText(chat.searchTitle(untitled), keyword),
                            icon = UiR.drawable.okou_ic_chat,
                            separator = separator,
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
                            activeRestoreResultFocus,
                            highlightedSearchText(hit.title, keyword),
                            icon = UiR.drawable.okou_ic_account_tree,
                            separator = separator,
                            badge =
                                if (row in topMatches) UiR.string.chat_search_workflow_match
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
                            activeRestoreResultFocus,
                            highlightedSearchText(hit.title, keyword),
                            icon = hit.kind.icon(),
                            separator = separator,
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
                            activeRestoreResultFocus,
                            highlightedSearchText(hit.name, keyword),
                            icon = UiR.drawable.okou_ic_extension,
                            separator = separator,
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
                                    dates = checkNotNull(dates),
                                )
                                .ifEmpty { null }
                        SearchResult(
                            search,
                            row.key,
                            activeRestoreResultFocus,
                            highlightedSearchText(hit.displayName, keyword),
                            icon = hit.device.iconResource(),
                            separator = separator,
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
            if (showFailure) {
                item(key = "search_status") {
                    if (accessFailure == null) {
                        ContentReadFailure(
                            failureLabel,
                            Modifier.fillMaxWidth().heightIn(min = viewportHeight),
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
                    SearchEmpty(
                        type,
                        blank = keyword.isEmpty(),
                        (viewportHeight - workspaceSearchEmptyBottomPadding).coerceAtLeast(0.dp),
                        onSelectType,
                    )
                }
            }
        }
        Box(Modifier.align(Alignment.BottomCenter).pageBottomInset()) {
            WorkspaceFeedbackHost(
                snackbar,
                Modifier.padding(bottom = 8.dp),
                manageTimeout = false,
                surfaceModifier = Modifier.testTag("chat_search_feedback"),
            )
        }
    }
}

@Composable
private fun SearchGroup(group: SearchItem.Group, onMore: () -> Unit) {
    val label = stringResource(group.title)
    val moreLabel = stringResource(R.string.chat_search_view_type, label)
    Row(
        Modifier.fillMaxWidth()
            .then(LocalListPaneFocusObserver.current)
            .padding(
                start = 16.dp,
                end = if (group.more) 4.dp else 16.dp,
                top = if (group.separated) 12.dp else 8.dp,
                bottom = if (group.more) 0.dp else 8.dp,
            ),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
        ) {
            val count = group.count?.let { searchCountLabel(it) }
            val announcement = group.count?.let { searchCountAnnouncement(it) }
            OkouSearchSectionTitle(
                label,
                Modifier.alignByBaseline().semantics {
                    if (announcement != null) stateDescription = announcement
                },
            )
            if (count != null) {
                // The heading announces the localized count once, including lower bounds.
                Box(Modifier.alignByBaseline().clearAndSetSemantics {}) {
                    Text(
                        count,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                    )
                }
            }
        }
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
private fun searchCountNumber(count: SearchCount): String {
    val locale = LocalConfiguration.current.locales[0]
    return remember(locale) { NumberFormat.getIntegerInstance(locale) }.format(count.value)
}

@Composable
private fun searchCountLabel(count: SearchCount): String =
    searchCountNumber(count).let { if (count.hasMore) "$it+" else it }

@Composable
private fun searchCountAnnouncement(count: SearchCount): String =
    stringResource(
        if (count.hasMore) R.string.chat_search_count_at_least else R.string.chat_search_count,
        searchCountNumber(count),
    )

@Composable
private fun SearchResult(
    search: ChatSearchState,
    key: String,
    restoreResultFocus: Boolean,
    title: AnnotatedString,
    @DrawableRes icon: Int,
    separator: Boolean,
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
    // iOS `ChatSearchView` rows: plain rows on the page, a hairline between a section's rows.
    OkouSearchResultRow(
        onClick = onOpen,
        modifier = LocalListPaneFocusObserver.current.focusRequester(rowFocus),
        separator = separator,
        leading = { OkouSearchResultDefaults.Icon(icon) },
        overline =
            badge?.let {
                { Text(stringResource(it), maxLines = 1, overflow = TextOverflow.Ellipsis) }
            },
        supporting =
            if (snippet == null && metadata == null) null
            else {
                { OkouSearchResultSupporting(snippet, metadata) }
            },
    ) {
        Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * The page's one empty state: a category that only searches before anything is typed, or no match.
 */
@Composable
private fun SearchEmpty(
    type: WorkspaceSearchType,
    blank: Boolean,
    viewportHeight: Dp,
    onSelectType: (WorkspaceSearchType) -> Unit,
) {
    val blankMessages = blank && type == WorkspaceSearchType.Messages
    val recovery: (@Composable () -> Unit)? =
        if (blank || type == WorkspaceSearchType.All) null
        else {
            {
                OkouActionButton(
                    label = stringResource(R.string.chat_search_all_types),
                    onClick = { onSelectType(WorkspaceSearchType.All) },
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    treatment = OkouActionTreatment.Outline,
                )
            }
        }
    ContentEmpty(
        when {
            blankMessages -> R.string.chat_search_messages_hint
            blank -> R.string.chat_search_enter_keyword
            else -> UiR.string.chat_search_no_results
        },
        viewportHeight,
        modifier = Modifier.padding(horizontal = 16.dp),
        supportingText =
            when {
                blankMessages -> R.string.chat_search_messages_blank
                blank -> null
                // Where messages are searched, say why a recent one may be missing.
                type.includes(WorkspaceSearchType.Messages) ->
                    R.string.chat_search_no_results_messages
                else -> R.string.chat_search_no_results_retry
            },
        icon =
            if (blankMessages) UiR.drawable.okou_ic_messages_square
            else UiR.drawable.okou_ic_search,
        action = recovery,
    )
}

@get:StringRes
internal val WorkspaceSearchType.label: Int
    get() =
        when (this) {
            WorkspaceSearchType.All -> UiR.string.chat_search_all
            WorkspaceSearchType.Chats -> ChatListR.string.chat_list_title
            WorkspaceSearchType.Messages -> R.string.chat_search_messages
            WorkspaceSearchType.Workflows -> R.string.chat_search_workflows
            WorkspaceSearchType.Artifacts -> R.string.chat_search_artifacts
            WorkspaceSearchType.Connectors -> ConnectorsR.string.connector_title
            WorkspaceSearchType.Computers -> R.string.chat_search_computers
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
