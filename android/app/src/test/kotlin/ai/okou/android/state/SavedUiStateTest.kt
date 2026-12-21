package ai.okou.android.state

import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.artifacts.ArtifactDocumentChatOrigin
import ai.okou.android.artifacts.ArtifactFilter
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ExternalImagePreviewPrefix
import ai.okou.android.artifacts.MAX_SAVED_ARTIFACT_LINK_CHARS
import ai.okou.android.chat.ChatListSource
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationAnchor
import ai.okou.android.chat.ConversationLinkSource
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
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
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
import androidx.compose.ui.test.junit4.ComposeContentTestRule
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
import okio.ByteString.Companion.decodeHex
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
                                    insertConversationFollowup(
                                        editor.text,
                                        "Review the release.",
                                    )
                                editor.replace(inserted.text, inserted.selection)
                                journal = inserted.text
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class HubArtifactNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun idle(block: () -> Unit) = compose.runOnIdle(block)

    @Test
    fun workflowDraftDetourRestoresAndPromotesTheCorrectDirectory() {
        val restoration = StateRestorationTester(compose)
        lateinit var navigation: HubArtifactNavigation
        restoration.setContent {
            val state = rememberHubArtifactNavigation { null }
            SideEffect { navigation = state }
        }
        idle {
            val original = navigation.active
            original.page.filter = ArtifactFilter.Images
            original.page.selectedId = "image"
            navigation.suspendForWorkflowDraft("image")
            assertNotSame(original.previews, navigation.active.previews)
            navigation.active.page.filter = ArtifactFilter.Files
            navigation.active.page.selectedId = "file"
        }
        restoration.emulateSavedInstanceStateRestore()
        idle {
            assertTrue(navigation.finishWorkflowDraft(currentId = "file", restore = true))
            assertEquals("image", navigation.active.page.selectedId)
            navigation.suspendForWorkflowDraft("image")
            val current = navigation.active
            current.page.filter = ArtifactFilter.Files
            current.page.selectedId = "file"
            assertTrue(navigation.finishWorkflowDraft(currentId = "file", restore = false))
            assertSame(current, navigation.active)
            assertEquals(ArtifactFilter.Files, current.page.filter)
            navigation.suspendForWorkflowDraft("file")
            assertEquals(null, navigation.active.page.selectedId)
            assertTrue(navigation.finishWorkflowDraft(currentId = null, restore = true))
            assertSame(current, navigation.active)
        }
    }

    @Test
    fun retainsPreviewTracksActiveAndSuspendedDetourVisits() {
        lateinit var navigation: HubArtifactNavigation
        compose.setContent {
            val state = rememberHubArtifactNavigation { null }
            SideEffect { navigation = state }
        }
        idle {
            val original = navigation.active
            original.page.selectedId = "catalog-art"
            assertTrue(navigation.retainsPreview(original, "catalog-art", null))
            assertFalse(navigation.retainsPreview(original, "catalog-art", "search-art"))
            assertTrue(navigation.retainsPreview(original, "search-art", "search-art"))

            navigation.suspendForWorkflowDraft("catalog-art")
            val workflowVisit = navigation.active
            workflowVisit.page.selectedId = "detour-art"
            assertTrue(navigation.retainsPreview(original, "catalog-art", null))
            assertFalse(navigation.retainsPreview(original, "search-art", null))
            assertTrue(navigation.retainsPreview(workflowVisit, "detour-art", null))

            val _ = navigation.finishWorkflowDraft(currentId = "detour-art", restore = true)
            assertTrue(navigation.retainsPreview(original, "catalog-art", null))
            assertFalse(navigation.retainsPreview(workflowVisit, "detour-art", null))
        }
    }

    @Test
    fun hubPreviewStateDefersEvictionWhileMountedAndEvictsOnUnretainedDetach() {
        var mounted by mutableStateOf(true)
        var retained by mutableStateOf(true)
        lateinit var navigation: HubArtifactNavigation
        compose.setContent {
            val state = rememberHubArtifactNavigation { null }
            SideEffect { navigation = state }
            if (mounted) {
                state.active.previews.Content("art-1", retain = { retained }) {
                    var count by rememberSaveable { mutableIntStateOf(0) }
                    Button(onClick = { count++ }) { Text("Preview $count") }
                }
            }
        }
        compose.onNodeWithText("Preview 0").performClick()
        compose.onNodeWithText("Preview 1").assertIsDisplayed()

        // Removing state while mounted must not orphan the live provider if the visit stays open.
        idle { navigation.active.previews.removeState("art-1") }
        idle { mounted = false }
        idle { mounted = true }
        compose.onNodeWithText("Preview 1").assertIsDisplayed()

        // Detaching once unretained evicts saved state for future visits.
        idle {
            retained = false
            mounted = false
        }
        idle {
            retained = true
            mounted = true
        }
        compose.onNodeWithText("Preview 0").assertIsDisplayed()
    }

    @Test
    fun documentChatOriginRoundTripsThroughSavedStateAndFiltersInvalidValues() {
        val revision = "0123456789abcdef".decodeHex()
        val hubOrigin =
            ArtifactDocumentChatOrigin(
                artifactId = "art-hub",
                revision = revision,
                openingFocus = "link:peer-chat",
            )
        val linkOrigin =
            ArtifactDocumentChatOrigin(
                artifactId = "art-inline",
                revision = "rev-1".encodeUtf8(),
                openingFocus = "link:inline-chat",
            )
        val expectedNav =
            WorkspaceNavigation(
                target = WorkspaceTarget.Chat("chat-1"),
                artifacts =
                    ArtifactsDestination(
                        sourceId = "chat-1",
                        searchResultId = "art-hub",
                        documentOrigin = hubOrigin,
                    ),
            )
        val validReturn =
            ConversationLinkReturn(
                navigation =
                    WorkspaceNavigation(
                        WorkspaceTarget.Chat("chat-a"),
                        chatArtifactLink = "art-inline",
                    ),
                threadId = "chat-a",
                source = ConversationLinkSource("key-1", ConversationAnchor("event-1", 12f)),
                fromPreview = true,
                documentOrigin = linkOrigin,
            )
        val filteredInMemoryReturn =
            ConversationLinkReturn(
                navigation = WorkspaceNavigation(WorkspaceTarget.Chat("chat-b")),
                threadId = "chat-b",
                source = ConversationLinkSource("key-2", null),
                fromPreview = true,
                documentOrigin =
                    ArtifactDocumentChatOrigin(
                        artifactId = "${ExternalImagePreviewPrefix}temp-1",
                        revision = revision,
                        openingFocus = "link:ignored",
                    ),
            )
        val filteredOversizedFieldsReturn =
            ConversationLinkReturn(
                navigation = WorkspaceNavigation(WorkspaceTarget.Chat("chat-c")),
                threadId = "chat-c",
                source = ConversationLinkSource("key-3", null),
                fromPreview = true,
                documentOrigin =
                    ArtifactDocumentChatOrigin(
                        artifactId = "art-keep",
                        revision = "x".repeat(80).encodeUtf8(),
                        openingFocus = "f".repeat(MAX_SAVED_ARTIFACT_LINK_CHARS + 1),
                    ),
            )
        val (observedNav, observedReturns) =
            compose.restoreState(
                WorkspaceNavigation() to emptyList<ConversationLinkReturn>(),
                "Save document origins",
                beforeRestore = { idle { verifySavedState(compose.activity) } },
            ) {
                var navigation by rememberWorkspaceNavigation()
                var returns by rememberConversationLinkReturns()
                (navigation to returns) to
                    {
                        navigation = expectedNav
                        returns =
                            listOf(
                                validReturn,
                                filteredInMemoryReturn,
                                filteredOversizedFieldsReturn,
                            )
                    }
            }
        assertEquals(expectedNav, observedNav)
        assertEquals(3, observedReturns.size)
        assertEquals(validReturn, observedReturns[0])
        assertNull(observedReturns[1].documentOrigin)
        assertEquals(
            ArtifactDocumentChatOrigin(
                artifactId = "art-keep",
                revision = null,
                openingFocus = null,
            ),
            observedReturns[2].documentOrigin,
        )
    }

    @Test
    fun oversizedSearchKeysLinkReturnSourcesAndWorkflowTriggersAreDroppedOnSave() {
        val oversizedSearchKey = "s".repeat(MAX_SAVED_SEARCH_QUERY_CHARS + 1)
        val oversizedLinkKey = "k".repeat(MAX_SAVED_ARTIFACT_LINK_CHARS + 1)
        val restoration = StateRestorationTester(compose)
        lateinit var searchHost: ChatSearchHost
        var observedRoute = WorkflowsRoute()
        var observedReturns = emptyList<ConversationLinkReturn>()
        restoration.setContent {
            val host = rememberChatSearchHost()
            var route by rememberWorkflowsRoute()
            var returns by rememberConversationLinkReturns()
            SideEffect {
                searchHost = host
                observedRoute = route
                observedReturns = returns
            }
            Column {
                LazyColumn(state = host.visit.position, modifier = Modifier.height(80.dp)) {
                    item(key = oversizedSearchKey) { Text("Oversized hit") }
                }
                Button(
                    onClick = {
                        host.visit.restoreQuery("ok")
                        host.visit.returnToResult(oversizedSearchKey, InputMode.Keyboard)
                        route =
                            WorkflowsRoute(
                                mode = WorkflowsMode.Chat,
                                id = "wf-1",
                                triggerSource =
                                    ConversationLinkSource(
                                        oversizedLinkKey,
                                        ConversationAnchor("event-1", 8f),
                                    ),
                            )
                        returns =
                            listOf(
                                ConversationLinkReturn(
                                    navigation = WorkspaceNavigation(WorkspaceTarget.Chat("c-1")),
                                    threadId = "c-1",
                                    source =
                                        ConversationLinkSource(
                                            oversizedLinkKey,
                                            ConversationAnchor("event-2", 4f),
                                        ),
                                ),
                            )
                    },
                ) {
                    Text("Save oversized keys")
                }
            }
        }
        compose.onNodeWithText("Save oversized keys").performClick()
        idle { verifySavedState(compose.activity) }
        restoration.emulateSavedInstanceStateRestore()
        idle {
            assertEquals("ok", searchHost.visit.keyword)
            assertNull(searchHost.visit.pendingAnchor)
            assertNull(searchHost.visit.returnFocus.pending)
            assertEquals("wf-1", observedRoute.id)
            assertNull(observedRoute.triggerSource)
            assertEquals(1, observedReturns.size)
            assertEquals("", observedReturns.single().source.key)
            assertEquals(ConversationAnchor("event-2", 4f), observedReturns.single().source.anchor)
        }
    }

    @Test
    fun handOffComposerTracksTargetThreadInRecentPagesForEviction() {
        val restoration = StateRestorationTester(compose)
        lateinit var uiState: ConversationUiState
        restoration.setContent {
            val state = rememberConversationUiState()
            SideEffect { uiState = state }
        }
        idle {
            uiState.handOffComposer(source = "new:", threadId = "thread-0")
            assertEquals("composer:new:", uiState.composerKey("thread-0"))
            assertEquals("composer:after-send:thread-0", uiState.composerKey("new:"))
            for (index in 1..SavedStatePolicy.CONVERSATION_STATES) {
                uiState.open("other-$index")
            }
        }
        restoration.emulateSavedInstanceStateRestore()
        idle {
            assertEquals("composer:thread-0", uiState.composerKey("thread-0"))
            assertEquals("composer:new:", uiState.composerKey("new:"))
        }
    }

    @Test
    fun workflowDraftDetourDropsInMemoryOnlyArtifactLinksOnSave() {
        val restoration = StateRestorationTester(compose)
        lateinit var navigation: HubArtifactNavigation
        restoration.setContent {
            val state = rememberHubArtifactNavigation { null }
            SideEffect { navigation = state }
        }
        idle {
            navigation.active.page.selectedId = "https://pv-capability-slug.okou.app/"
            navigation.suspendForWorkflowDraft("https://pv-capability-slug.okou.app/")
            verifySavedState(compose.activity)
        }
        restoration.emulateSavedInstanceStateRestore()
        idle {
            assertFalse(navigation.finishWorkflowDraft(currentId = null, restore = true))
            assertNull(navigation.active.page.selectedId)
        }
    }

    @Test
    fun localFileSaveTargetRoundTripsBoundedKeyAndDropsOversizedKeyOnSave() {
        val restoration = StateRestorationTester(compose)
        lateinit var target: MutableState<String?>
        restoration.setContent {
            val state = rememberLocalFileSaveTarget()
            SideEffect { target = state }
        }
        idle {
            target.value = "0:docs/report.pdf"
            verifySavedState(compose.activity)
        }
        restoration.emulateSavedInstanceStateRestore()
        idle {
            assertEquals("0:docs/report.pdf", target.value)
            target.value = "0:${"a".repeat(MAX_SAVED_ARTIFACT_LINK_CHARS)}"
            verifySavedState(compose.activity)
        }
        restoration.emulateSavedInstanceStateRestore()
        idle { assertNull(target.value) }
    }
}

private fun <T> ComposeContentTestRule.restoreState(
    initial: T,
    actionLabel: String,
    beforeRestore: () -> Unit,
    rememberState: @Composable () -> Pair<T, () -> Unit>,
): T {
    val restoration = StateRestorationTester(this)
    var observed = initial
    restoration.setContent {
        val (current, mutate) = rememberState()
        SideEffect { observed = current }
        Button(onClick = mutate) { Text(actionLabel) }
    }
    onNodeWithText(actionLabel).performClick()
    beforeRestore()
    restoration.emulateSavedInstanceStateRestore()
    return runOnIdle { observed }
}

private fun verifySavedState(activity: ComponentActivity) {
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
