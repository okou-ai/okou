package ai.okou.android.chat

/** Reads for one committed search. Directory owners supply the already filtered, visible hits. */
internal class WorkspaceSearchProjection(
    private val keyword: String,
    type: WorkspaceSearchType,
    val chatRead: SearchRead<ConfirmedChat>? = null,
    remote: WorkspaceSearchResults? = null,
    workflowResults: SearchRead<SearchWorkflowHit>? = null,
    connectorResults: SearchRead<SearchConnectorHit>? = null,
    computerResults: SearchRead<SearchComputerHit>? = null,
    artifactsAvailable: Boolean = false,
    workspacePreparation: SearchRead<Nothing>? = null,
) {
    val showChats = type.includes(WorkspaceSearchType.Chats)
    val grouped = type == WorkspaceSearchType.All && keyword.isNotEmpty()
    val preparationFailed = workspacePreparation == SearchRead.Failed
    val currentRemote = remote?.takeIf { it.keyword == keyword }
    private val scheduled = SearchRead.Scheduled.takeIf { remote != null }

    val messageRead =
        (currentRemote?.messages ?: scheduled)
            .whilePreparingWorkspace(workspacePreparation)
            .takeIf { keyword.isNotEmpty() && type.includes(WorkspaceSearchType.Messages) }
    val workflowRead =
        workflowResults.whilePreparingWorkspace(workspacePreparation).takeIf { grouped }
    val artifactRead =
        (currentRemote?.artifacts ?: scheduled)
            .takeIf { artifactsAvailable }
            .whilePreparingWorkspace(workspacePreparation)
            .takeIf { grouped }
    val connectorRead =
        connectorResults.whilePreparingWorkspace(workspacePreparation).takeIf { grouped }
    val computerRead =
        computerResults.whilePreparingWorkspace(workspacePreparation).takeIf { grouped }
    val reads =
        listOf(chatRead, messageRead, workflowRead, artifactRead, connectorRead, computerRead)

    val messageHits = messageRead.rowsOrEmpty()
    val workflows = workflowRead.rowsOrEmpty()
    val connectors = connectorRead.rowsOrEmpty()
    val computers = computerRead.rowsOrEmpty()

    fun topMatches(): List<SearchItem> =
        if (grouped) topSearchMatches(keyword, workflows, connectors, computers) else emptyList()

    fun groups(
        list: ChatListUiState,
        messages: SearchMessageGroups,
        topMatches: List<SearchItem>,
    ): List<SearchItem> = buildList {
        addGroup(WorkspaceSearchType.All, topMatches, compact = false, item = { it })
        val chatsSettled =
            keyword.isNotEmpty() &&
                chatRead.settled() != null &&
                list.confirmedAt != null &&
                list.listReadFailure == null &&
                list.listPhase != ChatReadPhase.Loading
        val chats = chatRead.rowsOrEmpty()
        addGroup(
            WorkspaceSearchType.Chats,
            chats,
            grouped,
            count = if (chatsSettled) SearchCount(chats.size) else null,
            item = { SearchItem.Chat(it) },
        )
        addGroup(
            WorkspaceSearchType.Messages,
            messages.rows,
            grouped,
            count =
                if (messageRead.settled() != null && messages.missingChatIds.isEmpty()) {
                    SearchCount(messages.rows.sumOf { it.matches })
                } else null,
            item = { it },
        )
        addDirectory(WorkspaceSearchType.Workflows, workflowRead, topMatches) {
            SearchItem.Workflow(it)
        }
        val artifacts = artifactRead as? SearchRead.Ready
        addGroup(
            WorkspaceSearchType.Artifacts,
            artifacts?.rows.orEmpty(),
            grouped,
            more = artifacts?.nextCursor != null,
            count =
                artifactRead.settled()?.let { SearchCount(it.rows.size, it.nextCursor != null) },
            item = { SearchItem.Artifact(it) },
        )
        addDirectory(WorkspaceSearchType.Connectors, connectorRead, topMatches) {
            SearchItem.Connector(it)
        }
        addDirectory(WorkspaceSearchType.Computers, computerRead, topMatches) {
            SearchItem.Computer(it)
        }
    }
}

internal inline fun matchingChatTitles(
    threadsByRecency: List<ConfirmedChat>,
    keyword: String,
    untitled: String,
    checkActive: () -> Unit = {},
): List<ConfirmedChat> = threadsByRecency.filter {
    checkActive()
    it.hidden != true && it.searchTitle(untitled).contains(keyword, ignoreCase = true)
}

/** While rescanning the same query, only unchanged, still accessible titles are known matches. */
internal fun retainedChatTitles(
    previous: List<ConfirmedChat>,
    current: List<ConfirmedChat>,
): List<ConfirmedChat> {
    if (previous.isEmpty()) return emptyList()
    val matches = previous.associateBy { it.id }
    return current.filter { chat ->
        chat.hidden != true && matches[chat.id]?.let { it.title == chat.title } == true
    }
}

internal data class SearchMessageGroups(
    val rows: List<SearchItem.Message>,
    val missingChatIds: Set<String>,
    val resolvedChatIds: Set<String> = emptySet(),
) {
    fun withoutResolvedMissing(resolved: Set<String>): SearchMessageGroups {
        if (missingChatIds.isEmpty() || resolved.isEmpty()) return this
        val missing = missingChatIds - resolved
        return if (missing.size == missingChatIds.size) this else copy(missingChatIds = missing)
    }
}

/**
 * Keep committed chat order and labels while composing, omitting deleted rows and masking newly
 * hidden ones so title and message matching drop them without creating missing-chat lookups.
 */
internal fun List<ConfirmedChat>.visibleSearchChats(
    current: List<ConfirmedChat>,
): List<ConfirmedChat> {
    if (this === current || isEmpty()) return this
    if (current.isEmpty()) return emptyList()
    val liveById = HashMap<String, ConfirmedChat>(current.size * 2)
    for (chat in current) liveById[chat.id] = chat
    var changed = false
    val retained = ArrayList<ConfirmedChat>(size)
    for (chat in this) {
        val live = liveById[chat.id]
        when {
            live == null -> changed = true
            live.hidden == true && chat.hidden != true -> {
                changed = true
                retained += chat.copy(hidden = true)
            }
            else -> retained += chat
        }
    }
    return if (changed) retained else this
}

internal fun groupSearchMessages(
    threadsByRecency: List<ConfirmedChat>,
    hits: List<SearchMessageHit>,
): SearchMessageGroups {
    if (hits.isEmpty()) return SearchMessageGroups(emptyList(), emptySet())
    // groupBy keeps the order in which each chat first matched.
    val byThread = hits.groupBy { it.threadId }
    val chats = findChatsByIds(threadsByRecency, byThread.keys)
    val rows = byThread.mapNotNull { (threadId, matches) ->
        val chat = chats[threadId] ?: return@mapNotNull null
        if (chat.hidden == true) null else SearchItem.Message(matches.first(), chat, matches.size)
    }
    return SearchMessageGroups(rows, byThread.keys - chats.keys, chats.keys)
}

internal enum class SearchOutcome {
    Pending,
    Results,
    Partial,
    Empty,
    Failed,
}

internal class SearchStatus(
    private val search: WorkspaceSearchProjection,
    list: ChatListUiState,
    missingChatIds: Set<String>,
    unresolvedChats: Set<String>,
    groups: List<SearchItem>,
) {
    private val needsMessageChats = missingChatIds.isNotEmpty()
    private val needsChatList = search.showChats || needsMessageChats
    private val listFailed = list.listReadFailure == ChatListReadFailure.NeedsRetry
    val waitingForList =
        !search.preparationFailed &&
            (needsChatList && list.confirmedAt == null && !listFailed ||
                needsMessageChats &&
                    (missingChatIds.any { it !in unresolvedChats } ||
                        list.listPhase == ChatReadPhase.Loading ||
                        list.listReadFailure == ChatListReadFailure.Retrying))
    val showListRetry = needsChatList && !search.preparationFailed && list.listRetryProgressVisible
    private val waitingForMessages =
        search.messageRead.isPending || needsMessageChats && waitingForList
    private val pendingRead = search.reads.any { it.isPending }
    val reading = waitingForList || search.reads.any { it.isReading }
    private val chatRefreshFailed =
        needsChatList && (listFailed || search.preparationFailed && list.confirmedAt == null)
    private val failed =
        chatRefreshFailed ||
            needsMessageChats && !waitingForList ||
            search.reads.any { it.hasFailure }
    val outcome =
        when {
            waitingForList || pendingRead -> SearchOutcome.Pending
            failed -> if (groups.isEmpty()) SearchOutcome.Failed else SearchOutcome.Partial
            groups.isNotEmpty() -> SearchOutcome.Results
            else -> SearchOutcome.Empty
        }
    val canRetainEmpty =
        groups.isEmpty() &&
            outcome == SearchOutcome.Pending &&
            !search.chatRead.isPending &&
            search.reads.none { it == SearchRead.AccessLost }
    val canRetainReadNotice = outcome == SearchOutcome.Pending && failed
    val localChatFailure = chatRefreshFailed && search.showChats && !search.grouped
    val loadingRow =
        when {
            waitingForMessages -> SearchItem.Loading.Messages
            pendingRead -> SearchItem.Loading.Search
            else -> SearchItem.Loading.Chats
        }

    fun waitingForResult(key: String): Boolean =
        when (searchResultType(key)) {
            WorkspaceSearchType.Chats ->
                search.showChats && (waitingForList || search.chatRead.isPending)
            WorkspaceSearchType.Messages -> waitingForMessages
            WorkspaceSearchType.Workflows -> search.workflowRead.isPending
            WorkspaceSearchType.Artifacts -> search.artifactRead.isPending
            WorkspaceSearchType.Connectors -> search.connectorRead.isPending
            WorkspaceSearchType.Computers -> search.computerRead.isPending
            WorkspaceSearchType.All -> outcome == SearchOutcome.Pending
        }
}

internal fun ConfirmedChat.searchTitle(untitled: String): String =
    title?.takeIf(String::isNotBlank) ?: untitled

internal data class SearchCount(val value: Int, val hasMore: Boolean = false)

private fun <T> SearchRead<T>?.rowsOrEmpty(): List<T> = (this as? SearchRead.Ready)?.rows.orEmpty()

private fun <T> SearchRead<T>?.settled(): SearchRead.Ready<T>? =
    (this as? SearchRead.Ready)?.takeIf { it.refresh == SearchRefresh.Idle }

private data class RankedSearchMatch(val row: SearchItem, val rank: Int, val personal: Boolean)

private fun topSearchMatches(
    keyword: String,
    workflows: List<SearchWorkflowHit>,
    connectors: List<SearchConnectorHit>,
    computers: List<SearchComputerHit>,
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

internal fun searchResultType(key: String): WorkspaceSearchType =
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

internal val SearchRead<*>?.isReading: Boolean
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

internal sealed interface SearchItem {
    val key: String
    val isResult
        get() = this !is Group && this !is Loading

    data class Group(
        val type: WorkspaceSearchType,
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

    enum class Loading : SearchItem {
        Messages,
        Search,
        Chats;

        override val key = "search_loading"
    }
}

/** Promoted rows count toward the directory total but never occupy a preview slot. */
private fun <T> MutableList<SearchItem>.addDirectory(
    type: WorkspaceSearchType,
    read: SearchRead<T>?,
    topMatches: List<SearchItem>,
    item: (T) -> SearchItem,
) {
    if (read !is SearchRead.Ready) return
    val preview = buildList {
        for (hit in read.rows) {
            val row = item(hit)
            if (row in topMatches) continue
            add(row)
            if (size == GroupedSearchResultLimit) break
        }
    }
    addGroup(
        type,
        preview,
        compact = true,
        more = read.rows.size > preview.size,
        count = read.settled()?.let { SearchCount(it.rows.size) },
        item = { it },
    )
}

private fun <T> MutableList<SearchItem>.addGroup(
    type: WorkspaceSearchType,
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
            more = compact && (more || rows.size > GroupedSearchResultLimit),
            separated = isNotEmpty(),
            count = count,
        ),
    )
    val shown = if (compact) minOf(rows.size, GroupedSearchResultLimit) else rows.size
    for (index in 0 until shown) add(item(rows[index]))
}

/** The rows with [loading] in the section it stands for: Messages, or the end of the list. */
internal fun List<SearchItem>.withLoading(loading: SearchItem.Loading?): List<SearchItem> {
    if (loading == null) return this
    if (loading != SearchItem.Loading.Messages) return this + loading
    val messages = indexOfLast { it is SearchItem.Message }
    if (messages >= 0) return take(messages + 1) + loading + drop(messages + 1)
    // The heading stands where the group will, after the matches found so far in chats.
    val index =
        indexOfFirst { it is SearchItem.Group && it.type > WorkspaceSearchType.Messages }
            .takeIf { it >= 0 } ?: size
    val heading =
        SearchItem.Group(
            WorkspaceSearchType.Messages,
            more = false,
            separated = index > 0,
        )
    val following =
        drop(index).mapIndexed { offset, item ->
            if (offset == 0 && item is SearchItem.Group) item.copy(separated = true) else item
        }
    return take(index) + heading + loading + following
}

internal fun recentSearchChats(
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
