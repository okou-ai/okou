package ai.okou.android.state

import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.chat.ChatListSource
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ComposerInlineContent
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.SearchArtifactHit
import ai.okou.android.chat.SearchMessageHit
import ai.okou.android.chat.SearchRead
import ai.okou.android.chat.SearchWorkflowHit
import ai.okou.android.chat.WorkspaceSearchResults
import ai.okou.android.chat.WorkspaceSearchScreen
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.chat.insertConversationFollowup
import ai.okou.android.withKeyboardInput
import android.os.Bundle
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.lifecycle.LifecycleRegistry
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
class SavedUiStateTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun searchWaitsForTheImeToCommitTheNewKeyword() {
        val search = ChatSearchState("发")
        val ime = TestImeController()
        compose.setContent { TestSearchScreen(search = search, ime = ime) }
        focusSearchWithIme(ime)
        idle { ime.compose("bu") }
        idle {
            assertEquals("发bu", search.input.text.toString())
            assertEquals("发", search.keyword)
            assertEquals("发", search.savedQuery().text)
        }
        idle { ime.commit("布") }
        compose.waitUntil(5_000) { search.keyword == "发布" }
        idle { assertEquals("发布", search.savedQuery().text) }
    }

    @Test
    fun searchKeepsPresentedResultsAndSelectionUntilCompositionEnds() {
        val search = ChatSearchState("Release")
        val chat = searchResult("chat", "Release before refresh")
        var row by mutableStateOf(chat)
        val ime = TestImeController()
        compose.setContent {
            TestSearchScreen(state = readyChats(listOf(row)), search = search, ime = ime)
        }
        compose.onNodeWithText(chat.title!!).assertIsDisplayed()
        focusSearchWithIme(ime)
        idle { ime.compose("bu") }
        idle { row = chat.copy(title = "Release after refresh") }
        compose.onNodeWithText("Release before refresh").assertIsDisplayed()
        compose.onNodeWithText("Release after refresh").assertDoesNotExist()
        idle {
            assertEquals("Releasebu", search.input.text.toString())
            ime.commit("")
        }
        compose.onNodeWithText("Release after refresh").assertIsDisplayed()
    }

    @Test
    fun composingSearchDropsWithdrawnArtifactsWithoutShowingNewResults() {
        val search = ChatSearchState("Release")
        val ime = TestImeController()
        val removed = SearchArtifactHit("a", "Release notes", ArtifactKind.File)
        val kept = SearchArtifactHit("b", "Release plan", ArtifactKind.File)
        val added = SearchArtifactHit("c", "Release log", ArtifactKind.File)
        var hits by mutableStateOf(listOf(removed, kept))
        compose.setContent {
            TestSearchScreen(
                search = search,
                ime = ime,
                remote =
                    WorkspaceSearchResults(
                        keyword = "Release",
                        messages = SearchRead.Ready(emptyList()),
                        artifacts = SearchRead.Ready(hits),
                    ),
                openArtifact = true,
            )
        }
        compose.onNodeWithText(removed.title).assertIsDisplayed()
        focusSearchWithIme(ime)
        idle { ime.compose("bu") }
        idle { hits = listOf(kept, added) }
        compose.onNodeWithText(removed.title).assertDoesNotExist()
        compose.onNodeWithText(kept.title).assertIsDisplayed()
        compose.onNodeWithText(added.title).assertDoesNotExist()
        idle {
            assertEquals("Releasebu", search.input.text.toString())
            ime.commit("")
        }
        compose.onNodeWithText(added.title).assertIsDisplayed()
    }

    @Test
    fun searchDistinguishesWorkspacePreparationFromEmptyMessageResults() {
        val search = ChatSearchState("Release", type = WorkspaceSearchType.Messages)
        var preparation by mutableStateOf<SearchRead<Nothing>?>(SearchRead.Loading)
        var remote by mutableStateOf<WorkspaceSearchResults?>(null)
        compose.setContent {
            TestSearchScreen(
                state = ChatListUiState(),
                search = search,
                remote = remote,
                workspacePreparation = preparation,
            )
        }
        val noMatches = compose.onNodeWithText("No matching messages")
        val unavailable = compose.onNodeWithText("Couldn’t load")
        noMatches.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(280)
        compose.onNodeWithContentDescription("Searching…").assertIsDisplayed()
        idle { preparation = SearchRead.Failed }
        unavailable.assertIsDisplayed()
        noMatches.assertDoesNotExist()

        idle {
            remote = WorkspaceSearchResults("Release", messages = SearchRead.Ready(emptyList()))
        }
        unavailable.assertDoesNotExist()
        noMatches.assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h300dp")
    fun searchKeepsItsScrollOffsetAcrossMovingHeadingsAndPrepends() {
        val search = ChatSearchState("Release")
        val artifacts =
            List(4) { index ->
                SearchArtifactHit("file-$index", "Release file $index", ArtifactKind.File)
            }
        var artifactRead by mutableStateOf(SearchRead.Ready(artifacts.take(3)))
        var chats by mutableStateOf(emptyList<ConfirmedChat>())
        compose.setContent {
            TestSearchScreen(
                state = readyChats(chats),
                search = search,
                remote =
                    WorkspaceSearchResults(
                        keyword = "Release",
                        messages = SearchRead.Ready(emptyList()),
                        artifacts = artifactRead,
                    ),
                openArtifact = true,
            )
        }
        idle { search.position.requestScrollToItem(0, 8) }
        compose.onNodeWithText("Release file 0").assertIsDisplayed()
        idle {
            assertEquals("group:Artifacts", search.savedAnchor()?.key)
            assertEquals(8, search.position.firstVisibleItemScrollOffset)
            artifactRead = SearchRead.Ready(artifacts.drop(1))
            chats = listOf(searchResult("chat", "Release chat"))
        }

        val first = compose.onNodeWithText("Release chat").assertIsDisplayed()
        idle {
            assertEquals(0, search.position.firstVisibleItemIndex)
            assertEquals(8, search.position.firstVisibleItemScrollOffset)
        }
        val firstTop = first.fetchSemanticsNode().boundsInRoot.top
        idle { chats = listOf(searchResult("new", "Release newest")) + chats }
        assertEquals(firstTop, first.fetchSemanticsNode().boundsInRoot.top)
    }

    @Test
    fun searchShowsProgressWhileResolvingTheChatForAMessageResult() {
        val search = ChatSearchState("Release")
        val knownChat = searchResult("known", "Release brief")
        val missingChat = searchResult("missing", "Design review")
        val otherChat = searchResult("other", "Delivery plan")
        val message = SearchMessageHit("missing", 1L, "Check the release brief", listOf(10..16))
        val otherMessage = SearchMessageHit("other", 2L, "Release window", listOf(0..6))
        val resolved = CompletableDeferred<Set<String>>()
        var catchUps = 0
        var list by mutableStateOf(readyChats(listOf(knownChat), listPhase = ChatReadPhase.Ready))
        compose.setContent {
            TestSearchScreen(
                state = list,
                search = search,
                resolveMessageChats = { chatIds ->
                    catchUps++
                    assertEquals(setOf(missingChat.id, otherChat.id), chatIds)
                    resolved.await()
                },
                remote =
                    WorkspaceSearchResults(
                        "Release",
                        messages = SearchRead.Ready(listOf(message, otherMessage)),
                    ),
            )
        }
        val row = compose.onNodeWithText(knownChat.title!!)
        val top = row.fetchSemanticsNode().boundsInRoot.top
        val progress = compose.onNode(searchProgress)
        val notice = unavailableNotice
        notice.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(280)
        progress.assertIsDisplayed()
        assertEquals(top, row.fetchSemanticsNode().boundsInRoot.top)

        idle { list = list.copy(threadsByRecency = listOf(knownChat, missingChat)) }
        compose.onNodeWithText(message.content).assertIsDisplayed()
        progress.assertIsDisplayed()
        idle { assertEquals(1, catchUps) }

        idle {
            val _ = resolved.complete(setOf(otherChat.id))
        }
        progress.assertDoesNotExist()
        notice.assertIsDisplayed()
        idle { assertEquals(1, catchUps) }

        idle { list = list.copy(threadsByRecency = listOf(knownChat, missingChat, otherChat)) }
        progress.assertDoesNotExist()
        notice.assertDoesNotExist()
        row.assertIsDisplayed()
        compose.onNodeWithText(otherMessage.content).assertIsDisplayed()
    }

    @Test
    fun searchRechecksMissingChatAfterCompositionHidesAnIntermediateSnapshot() {
        val search = ChatSearchState("Release")
        val known = searchResult("known", "Release brief")
        val indexed = searchResult("indexed", "Design review")
        val hit = SearchMessageHit(indexed.id, 1L, "Check the release brief", listOf(10..16))
        val firstRead = CompletableDeferred<Set<String>>()
        var list by mutableStateOf(readyChats(listOf(known), listPhase = ChatReadPhase.Ready))
        val ime = TestImeController()
        compose.setContent {
            TestSearchScreen(
                state = list,
                search = search,
                ime = ime,
                resolveMessageChats = { ids ->
                    if (firstRead.isCompleted) ids else firstRead.await()
                },
                remote =
                    WorkspaceSearchResults("Release", messages = SearchRead.Ready(listOf(hit))),
            )
        }
        val progress = compose.onNode(searchProgress)
        compose.mainClock.advanceTimeBy(280)
        progress.assertIsDisplayed()
        focusSearchWithIme(ime)
        idle { ime.compose("bu") }
        idle { list = list.copy(confirmedAt = 2, threadsByRecency = listOf(known, indexed)) }
        compose.onNodeWithText(hit.content).assertDoesNotExist()
        idle {
            val _ = firstRead.complete(emptySet())
        }
        idle { list = list.copy(confirmedAt = 3, threadsByRecency = listOf(known)) }
        progress.assertIsDisplayed()
        idle { ime.commit("") }

        progress.assertDoesNotExist()
        unavailableNotice.assertIsDisplayed()
        compose.onNodeWithText(known.title!!).assertIsDisplayed()
    }

    @Test
    fun searchRestoresPositionAcrossPrependsAndDisappearingSavedResults() {
        checkSearchRestoration("Result", "Result 5", replacementTitle = "Result 6")
    }

    @Test
    fun searchRestoresTheRemainingFeedbackDelayAfterAFilterChange() {
        val restoration = StateRestorationTester(compose)
        val readClock = TestTimeSource()
        val startedAt = readClock.markNow()
        val remote =
            WorkspaceSearchResults(
                keyword = "Release",
                messages = SearchRead.Retrying,
                messagesReadStartedAt = startedAt,
            )
        restoration.setContent {
            val search = rememberChatSearchHost { startedAt.elapsedNow().inWholeMilliseconds }.visit
            TestSearchScreen(search = search, remote = remote)
        }

        val query = compose.onNodeWithTag("chat_search_query")
        val messages = compose.onNodeWithTag("search_type_Messages")
        val feedback = compose.onNodeWithContentDescription("Searching…")
        query.performTextInput("Release")
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(320)
        feedback.assertIsDisplayed()
        idle { readClock += 320.milliseconds }
        messages.performClick()
        idle { readClock += 160.milliseconds }

        restoration.emulateSavedInstanceStateRestore()
        query.assertTextContains("Release")
        messages.assertIsSelected()
        feedback.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(64)
        feedback.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(96)
        feedback.assertIsDisplayed()
    }

    @Test
    fun keyboardSearchRestoresFocusBeforeOtherResultsReload() = compose.withKeyboardInput {
        val restoration = StateRestorationTester(compose)
        val chat = searchResult("chat", "Planning conversation")
        val message = SearchMessageHit(chat.id, 1, "Release reply", listOf(0..6))
        val workflow = SearchWorkflowHit("workflow", "release", "Release workflow", null, true)
        val loaded =
            WorkspaceSearchResults(
                keyword = "Release",
                messages = SearchRead.Ready(listOf(message)),
            )
        var remote by mutableStateOf(loaded)
        var detailsOpen by mutableStateOf(false)
        restoration.setContent {
            val search = rememberChatSearchHost().visit
            if (detailsOpen) {
                OkouTheme(false) { Text("Workflow detail") }
            } else {
                TestSearchScreen(
                    state = readyChats(listOf(chat)),
                    search = search,
                    remote = remote,
                    workflowResults = SearchRead.Ready(listOf(workflow)),
                    onOpenWorkflow = { detailsOpen = true },
                )
            }
        }

        val query = compose.onNodeWithTag("chat_search_query")
        val result = compose.onNodeWithText(workflow.title)
        query.performTextInput("Release")
        compose.onNodeWithText(message.content).assertIsDisplayed()
        result.performClick()
        compose.onNodeWithText("Workflow detail").assertIsDisplayed()

        restoration.emulateSavedInstanceStateRestore()
        idle {
            remote = loaded.copy(messages = SearchRead.Retrying)
            detailsOpen = false
        }
        query.assertTextContains("Release")
        result.assertIsDisplayed().assertIsFocused()

        idle { remote = loaded }
        compose.onNodeWithText(message.content).assertIsDisplayed()
        result.assertIsFocused()
    }

    @Test
    fun searchDropsTheOldResultPositionWhenTheQueryIsTooLongToRestore() {
        val longQuery = "Result " + "x".repeat(256)
        checkSearchRestoration(longQuery, "$longQuery 5", queryIsSaved = false)
    }

    private fun checkSearchRestoration(
        query: String,
        targetTitle: String,
        queryIsSaved: Boolean = true,
        replacementTitle: String? = null,
    ) {
        val restoration = StateRestorationTester(compose)
        var source by mutableStateOf(ChatListSource.Network)
        var rows by
            mutableStateOf(List(40) { index -> searchResult(index.toString(), "$query $index") })
        var dropTarget = false
        lateinit var currentSearch: ChatSearchState
        restoration.setContent {
            DisposableEffect(Unit) {
                onDispose {
                    source = ChatListSource.Cache
                    rows =
                        if (dropTarget) rows.filterNot { it.title == targetTitle }
                        else listOf(rows.first().copy(id = "new", title = "$query newest")) + rows
                }
            }
            val search = rememberChatSearchHost().visit
            SideEffect { currentSearch = search }
            TestSearchScreen(
                state = readyChats(rows, listPhase = ChatReadPhase.Ready, source = source),
                search = search,
            )
        }
        val results = compose.onNodeWithTag("chat_search_results")
        val field = compose.onNodeWithTag("chat_search_query")
        compose.onNodeWithText("Chats").performClick()
        field.performTextInput(query)
        val target = compose.onNodeWithText(targetTitle)
        results.performScrollToIndex(6)
        val originalTop = target.fetchSemanticsNode().boundsInRoot.top
        restoration.emulateSavedInstanceStateRestore()
        if (queryIsSaved) {
            field.assert(hasText(query))
            assertEquals(originalTop, target.fetchSemanticsNode().boundsInRoot.top)
            if (replacementTitle != null) {
                val restoredIndex = compose.runOnIdle {
                    currentSearch.position.firstVisibleItemIndex
                }
                idle {
                    dropTarget = true
                    currentSearch.position.requestScrollToItem(restoredIndex, 12)
                }
                idle { assertEquals(12, currentSearch.position.firstVisibleItemScrollOffset) }
                val offsetTop = target.fetchSemanticsNode().boundsInRoot.top
                restoration.emulateSavedInstanceStateRestore()
                field.assert(hasText(query))
                assertEquals(
                    offsetTop,
                    compose.onNodeWithText(replacementTitle).fetchSemanticsNode().boundsInRoot.top,
                )
                idle { assertEquals(12, currentSearch.position.firstVisibleItemScrollOffset) }
            }
        } else {
            compose.onNodeWithTag("search_type_Chats").assertIsSelected()
            compose.onNodeWithText("Recent chats").assertIsDisplayed()
            compose.onNodeWithText("$query newest").assertIsDisplayed()
        }
    }

    @Composable
    private fun TestSearchScreen(
        search: ChatSearchState,
        state: ChatListUiState = readyChats(),
        ime: TestImeController? = null,
        remote: WorkspaceSearchResults? = null,
        workspacePreparation: SearchRead<Nothing>? = null,
        workflowResults: SearchRead<SearchWorkflowHit>? = null,
        resolveMessageChats: suspend (Set<String>) -> Set<String> = { it },
        openArtifact: Boolean = false,
        onOpenWorkflow: ((SearchWorkflowHit) -> Unit)? = null,
    ) {
        val content: @Composable () -> Unit = {
            WorkspaceSearchScreen(
                state = state,
                search = search,
                focusOnEntry = false,
                onFocused = {},
                onClose = {},
                onOpen = {},
                resolveMessageChats = resolveMessageChats,
                remote = remote,
                workflowResults = workflowResults,
                workspacePreparation = workspacePreparation,
                onOpenWorkflow = onOpenWorkflow,
                onOpenArtifact = if (openArtifact) ({ _, _ -> }) else null,
            )
        }
        OkouTheme(false) {
            if (ime != null) InterceptPlatformTextInput(ime.interceptor, content) else content()
        }
    }

    private fun focusSearchWithIme(ime: TestImeController) {
        compose.onNodeWithTag("chat_search_query").performTouchInput { click() }.assertIsFocused()
        compose.waitUntil(5_000) { ime.connection != null }
    }

    private fun searchResult(id: String, title: String): ConfirmedChat {
        val date = "2026-11-13T00:00:00Z"
        return ConfirmedChat(
            id = id,
            title = title,
            sortAt = date,
            createdAt = date,
            updatedAt = date,
            pinnedAt = null,
            archived = false,
            renamedAt = null,
        )
    }

    private fun idle(block: () -> Unit) = compose.runOnIdle(block)

    private fun readyChats(
        threads: List<ConfirmedChat> = emptyList(),
        listPhase: ChatReadPhase = ChatReadPhase.Idle,
        source: ChatListSource? = null,
    ) =
        ChatListUiState(
            confirmedAt = 1L,
            listPhase = listPhase,
            source = source,
            threadsByRecency = threads,
        )

    private val unavailableNotice
        get() = compose.onNodeWithText("Some search results are temporarily unavailable.")

    private val searchProgress =
        hasContentDescription("Searching…") and
            SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)

    @Test
    fun restoredSelectionWaitsForTheJournalBody() {
        val restoration = StateRestorationTester(compose)
        var text by mutableStateOf<String?>("Journal-owned draft")
        restoration.setContent {
            DisposableEffect(Unit) { onDispose { text = null } }
            val editing = rememberJournalEditor(text, "thread")
            OkouTheme(false) {
                OutlinedTextField(
                    state = editing.state,
                    enabled = text != null,
                    modifier = Modifier.testTag("journal_editor"),
                )
            }
        }
        val field = compose.onNodeWithTag("journal_editor")
        field.performTextInputSelection(TextRange(7))
        restoration.emulateSavedInstanceStateRestore()
        field.assertIsNotEnabled()
        idle { text = "Journal-owned draft" }
        field.assertTextContains("Journal-owned draft")
        assertEquals(
            TextRange(7),
            field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )
    }

    @Test
    fun recentConversationScrollRestoresAndOldPresentationIsEvicted() {
        val restoration = StateRestorationTester(compose)
        var next = 0
        restoration.setContent {
            val histories = rememberConversationUiState()
            var navigation by rememberWorkspaceNavigation()
            fun open(id: Int) {
                val target = "00000000-0000-4000-8000-${id.toString().padStart(12, '0')}"
                histories.open(target)
                navigation = WorkspaceNavigation(WorkspaceTarget.Chat(target))
            }
            OkouTheme(false) {
                Column {
                    Button(onClick = { open(++next) }) { Text("Next conversation") }
                    Button(onClick = { open(1) }) { Text("First conversation") }
                    Button(onClick = { open(SavedStatePolicy.CONVERSATION_STATES) }) {
                        Text("Recent conversation")
                    }
                    (navigation.target as? WorkspaceTarget.Chat)?.id?.let { id ->
                        histories.Content(id) {
                            val position = rememberLazyListState()
                            LazyColumn(
                                state = position,
                                modifier = Modifier.height(300.dp).testTag("retained_history"),
                            ) {
                                items((0..99).toList()) { row ->
                                    Text("History row $row", Modifier.height(40.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
        compose.onNodeWithText("Next conversation").performClick()
        compose.onNodeWithTag("retained_history").performScrollToIndex(60)
        for (id in 2..SavedStatePolicy.CONVERSATION_STATES + 1) {
            compose.onNodeWithText("Next conversation").performClick()
            if (id == SavedStatePolicy.CONVERSATION_STATES)
                compose.onNodeWithTag("retained_history").performScrollToIndex(70)
        }
        compose.onNodeWithText("First conversation").performClick()
        compose.onNodeWithText("History row 0").assertIsDisplayed()
        compose.onNodeWithText("Recent conversation").performClick()
        compose.onNodeWithText("History row 70").assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("History row 70").assertIsDisplayed()
        idle { verifySavedState(compose.activity) }
    }

    @Test
    fun artifactReadingHistoryStaysWithTheVisitWithoutGrowingTheActivityBundle() {
        val history = ArtifactPreviewPageHistory()
        var displayedPages by mutableStateOf(0 until 600)
        var showPreview by mutableStateOf(true)
        compose.setContent {
            if (showPreview) {
                history.Content { holder ->
                    for (page in displayedPages) {
                        key(page) {
                            holder.SaveableStateProvider(page) {
                                rememberScrollState()
                                var restoreBrowserFocus by rememberArtifactBrowserFocusReturn()
                                if (page == 0) {
                                    Button(onClick = { restoreBrowserFocus = true }) {
                                        Text(
                                            if (restoreBrowserFocus) "Restore browser focus"
                                            else "Open browser",
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        compose.onNodeWithText("Open browser").performClick()
        idle { displayedPages = 599..599 }
        idle { showPreview = false }
        idle {
            displayedPages = 0..0
            showPreview = true
        }
        compose.onNodeWithText("Restore browser focus").assertIsDisplayed()

        idle { verifySavedState(compose.activity) }
    }

    @Test
    fun aPendingComposingRegionDoesNotReplaceTheInsertedSuggestion() {
        pendingImeUpdate { it.setComposingRegion(10, 15) }
    }

    @Test
    fun aPendingSelectionDoesNotReplaceTheInsertedSuggestion() {
        pendingImeUpdate { it.setSelection(10, 15) }
    }

    @Test
    fun nativeEditsAndDeletionBeforeACompositionRemainObservable() {
        val original = "Keep this draft"
        val editor = JournalEditor(TextFieldState(original))
        editor.recordCommittedText(original)
        editor.state.edit { append("a") }
        assertEquals(original + "a", editor.text)
        editor.recordCommittedText(editor.text)
        editor.state.edit { replace(original.length, length, "") }
        assertEquals(original, editor.text)
        editor.recordCommittedText(editor.text)
        editor.select(TextRange(10, 15))
        editor.adoptExternal(original, TextRange(original.length))
        assertEquals(original, editor.text)
        assertEquals(TextRange(10, 15), editor.selection)
    }

    private fun pendingImeUpdate(update: (InputConnection) -> Boolean) {
        val original = "Keep this draft"
        val expected = "$original\nReview the release."
        var journal by mutableStateOf(original)
        val ime = TestImeController()
        compose.setContent {
            val editor = rememberJournalEditor(journal, "thread")
            LaunchedEffect(editor.state) {
                snapshotFlow { editor.text }
                    .collect { current ->
                        if (current != journal) {
                            editor.recordCommittedText(current)
                            journal = current
                        }
                    }
            }
            OkouTheme(false) {
                InterceptPlatformTextInput(ime.interceptor) {
                    Column {
                        BasicTextField(
                            state = editor.state,
                            modifier = Modifier.testTag("draft"),
                        )
                        Button(
                            onClick = {
                                val inserted =
                                    ComposerInlineContent(editor.text)
                                        .insertConversationFollowup("Review the release.")
                                editor.replace(inserted.content.text, inserted.selection)
                                journal = inserted.content.text
                            },
                        ) {
                            Text("Use suggestion")
                        }
                    }
                }
            }
        }
        val draft = compose.onNodeWithTag("draft")
        draft.performClick()
        draft.assertTextEquals(original).assertIsFocused()
        val insert =
            checkNotNull(
                compose
                    .onNodeWithText("Use suggestion")
                    .fetchSemanticsNode()
                    .config[SemanticsActions.OnClick]
                    .action,
            )
        idle {
            val input = checkNotNull(ime.connection)
            assertTrue(input.beginBatchEdit())
            try {
                assertTrue(update(input))
                assertTrue(insert())
            } finally {
                input.endBatchEdit()
            }
        }
        draft.assertTextEquals(expected).assertIsFocused()
        idle { assertEquals(expected, journal) }
    }
}

internal fun verifySavedState(activity: ComponentActivity) {
    val saved = Bundle()
    val previousState = activity.lifecycle.currentState
    try {
        InstrumentationRegistry.getInstrumentation()
            .callActivityOnSaveInstanceState(activity, saved)
    } finally {
        (activity.lifecycle as? LifecycleRegistry)?.currentState = previousState
    }
    SavedStatePolicy.verify(saved)
}

private class TestImeController {
    @Volatile
    var connection: InputConnection? = null
        private set

    fun compose(text: String) = assertTrue(checkNotNull(connection).setComposingText(text, 1))

    fun commit(text: String) = assertTrue(checkNotNull(connection).commitText(text, 1))

    val interceptor = PlatformTextInputInterceptor { request, _ ->
        connection = request.createInputConnection(EditorInfo())
        try {
            awaitCancellation()
        } finally {
            connection = null
        }
    }
}
