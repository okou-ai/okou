package ai.okou.android.state

import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.artifacts.ArtifactDocumentChatOrigin
import ai.okou.android.artifacts.ArtifactFilter
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPreviewMode
import ai.okou.android.artifacts.ExternalImagePreviewPrefix
import ai.okou.android.artifacts.MAX_SAVED_ARTIFACT_LINK_CHARS
import ai.okou.android.chat.ChatListReadFailure
import ai.okou.android.chat.ChatListSource
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationAnchor
import ai.okou.android.chat.ConversationLinkSource
import ai.okou.android.chat.SearchArtifactHit
import ai.okou.android.chat.SearchMessageAnchor
import ai.okou.android.chat.SearchMessageHit
import ai.okou.android.chat.SearchRead
import ai.okou.android.chat.SearchRefresh
import ai.okou.android.chat.SearchWorkflowHit
import ai.okou.android.chat.WorkspaceSearchResults
import ai.okou.android.chat.WorkspaceSearchScreen
import ai.okou.android.chat.WorkspaceSearchType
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
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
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
    fun workflowRouteRestoresItsAutomationTabAndResourcesReturnRow() {
        val restoration = StateRestorationTester(compose)
        val expected =
            WorkflowsRoute(
                mode = WorkflowsMode.Directory,
                id = "release-workflow",
                tab = WorkflowTab.Automations,
                sourceReturnRow = "workflow:release-workflow",
            )
        var observed = WorkflowsRoute()
        restoration.setContent {
            var route by rememberWorkflowsRoute()
            SideEffect { observed = route }
            OkouTheme(false) {
                Button(onClick = { route = expected }) { Text("Open automation resources") }
            }
        }
        compose.onNodeWithText("Open automation resources").performClick()
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertEquals(expected, observed) }
    }

    @Test
    fun searchWaitsForTheImeToCommitTheNewKeyword() {
        val search = ChatSearchState("发")
        val ime = TestImeController()
        compose.setContent {
            OkouTheme(false) {
                InterceptPlatformTextInput(ime.interceptor) {
                    WorkspaceSearchScreen(
                        state = ChatListUiState(confirmedAt = 1),
                        search = search,
                        focusOnEntry = false,
                        onFocused = {},
                        onClose = {},
                        onOpen = {},
                    )
                }
            }
        }
        compose.onNodeWithTag("chat_search_query").performTouchInput { click() }.assertIsFocused()
        compose.waitUntil(5_000) { ime.connection != null }
        compose.runOnIdle { assertTrue(checkNotNull(ime.connection).setComposingText("bu", 1)) }
        compose.runOnIdle {
            assertEquals("发bu", search.input.text.toString())
            assertEquals("发", search.keyword)
            assertEquals("发", search.savedQuery().text)
        }
        compose.runOnIdle { assertTrue(checkNotNull(ime.connection).commitText("布", 1)) }
        compose.waitUntil(5_000) { search.keyword == "发布" }
        compose.runOnIdle { assertEquals("发布", search.savedQuery().text) }
    }

    @Test
    fun searchKeepsPresentedResultsAndSelectionUntilCompositionEnds() {
        val search = ChatSearchState("Release")
        val date = "2026-11-13T00:00:00Z"
        val chat =
            ConfirmedChat(
                id = "chat",
                title = "Release before refresh",
                sortAt = date,
                createdAt = date,
                updatedAt = date,
                pinnedAt = null,
                archived = false,
                renamedAt = null,
            )
        var row by mutableStateOf(chat)
        val ime = TestImeController()
        compose.setContent {
            OkouTheme(false) {
                InterceptPlatformTextInput(ime.interceptor) {
                    WorkspaceSearchScreen(
                        state = ChatListUiState(confirmedAt = 1, threadsByRecency = listOf(row)),
                        search = search,
                        focusOnEntry = false,
                        onFocused = {},
                        onClose = {},
                        onOpen = {},
                    )
                }
            }
        }
        compose.onNodeWithText(chat.title!!).assertIsDisplayed()
        compose.onNodeWithTag("chat_search_query").performTouchInput { click() }.assertIsFocused()
        compose.waitUntil(5_000) { ime.connection != null }
        compose.runOnIdle { assertTrue(checkNotNull(ime.connection).setComposingText("bu", 1)) }
        compose.runOnIdle { row = chat.copy(title = "Release after refresh") }
        compose.onNodeWithText("Release before refresh").assertIsDisplayed()
        compose.onNodeWithText("Release after refresh").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals("Releasebu", search.input.text.toString())
            assertTrue(checkNotNull(ime.connection).commitText("", 1))
        }
        compose.onNodeWithText("Release after refresh").assertIsDisplayed()
    }

    @Test
    fun searchDistinguishesWorkspacePreparationFromEmptyMessageResults() {
        val search = ChatSearchState("Release", type = WorkspaceSearchType.Messages)
        var preparation by mutableStateOf<SearchRead<Nothing>?>(SearchRead.Loading)
        var remote by mutableStateOf<WorkspaceSearchResults?>(null)
        compose.setContent {
            OkouTheme(false) {
                WorkspaceSearchScreen(
                    state = ChatListUiState(),
                    search = search,
                    focusOnEntry = false,
                    onFocused = {},
                    onClose = {},
                    onOpen = {},
                    remote = remote,
                    workspacePreparation = preparation,
                )
            }
        }
        val noMatches = compose.onNodeWithText("No matching messages")
        val unavailable = compose.onNodeWithText("Couldn’t load")
        noMatches.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(280)
        compose.onNodeWithContentDescription("Searching…").assertIsDisplayed()
        compose.runOnIdle { preparation = SearchRead.Failed }
        unavailable.assertIsDisplayed()
        noMatches.assertDoesNotExist()

        compose.runOnIdle {
            remote =
                WorkspaceSearchResults(
                    keyword = "Release",
                    messages = SearchRead.Ready(emptyList()),
                )
        }
        unavailable.assertDoesNotExist()
        noMatches.assertIsDisplayed()
    }

    @Test
    fun searchReportsReadFailuresAndShowsConfirmedEmptyResults() {
        val search = ChatSearchState("Release", uptimeMillis = { 0L })
        val savedChat = searchResult("release", "Release notes")
        var chats by
            mutableStateOf(
                ChatListUiState(
                    confirmedAt = 1L,
                    threadsByRecency = listOf(savedChat),
                ),
            )
        var remote by
            mutableStateOf(
                WorkspaceSearchResults(
                    keyword = "Release",
                    messages = SearchRead.Failed,
                    artifacts = SearchRead.Ready(emptyList()),
                ),
            )
        compose.setContent {
            OkouTheme(false) {
                WorkspaceSearchScreen(
                    state = chats,
                    search = search,
                    focusOnEntry = false,
                    onFocused = {},
                    onClose = {},
                    onOpen = {},
                    remote = remote,
                    onOpenArtifact = { _, _ -> },
                )
            }
        }
        compose.onNodeWithText("Release notes").assertIsDisplayed()
        compose
            .onNodeWithText("Some search results are temporarily unavailable.")
            .assertIsDisplayed()
        val retry = compose.onNodeWithText(compose.activity.getString(R.string.retry))
        retry.assertDoesNotExist()
        compose.onNodeWithTag("search_type_Messages").performClick()
        val unavailable = compose.onNodeWithText("Couldn’t load")
        unavailable
            .assertIsDisplayed()
            .assert(
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
            )
        compose.onNodeWithText("No matching messages").assertDoesNotExist()
        retry.assertDoesNotExist()

        compose.runOnIdle {
            search.input.setTextAndPlaceCursorAtEnd("Deployment")
            search.commitQuery("Deployment")
            remote = WorkspaceSearchResults(keyword = "Deployment", messages = SearchRead.Retrying)
        }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(280)
        compose
            .onNodeWithContentDescription("Searching…")
            .assertIsDisplayed()
            .assert(!searchProgress)
        unavailable.assertDoesNotExist()

        compose.runOnIdle { remote = remote.copy(messages = SearchRead.Ready(emptyList())) }
        compose.onNodeWithText("No matching messages").assertIsDisplayed()
        compose.onNodeWithText("Search all types").assertIsDisplayed()
        unavailable.assertDoesNotExist()
        compose.onNodeWithContentDescription("Searching…").assertDoesNotExist()

        compose.runOnIdle {
            remote =
                remote.copy(
                    messages = SearchRead.Ready(emptyList(), refresh = SearchRefresh.Reading),
                )
        }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(280)
        compose.onNodeWithText("No matching messages").assertIsDisplayed()
        compose.onNodeWithText("Search all types").assertIsDisplayed()
        compose.onNode(searchProgress).assertIsDisplayed()

        compose.onNodeWithText("Search all types").performClick()
        compose.mainClock.advanceTimeBy(280)
        compose.onNodeWithText("No matching results").assertDoesNotExist()
        compose.onNodeWithContentDescription("Searching…").assertIsDisplayed()
        compose.runOnIdle {
            remote =
                remote.copy(
                    messages = SearchRead.Ready(emptyList()),
                    artifacts = SearchRead.Ready(emptyList()),
                )
        }
        compose.onNodeWithText("No matching results").assertIsDisplayed()

        compose.runOnIdle {
            search.selectType(WorkspaceSearchType.Chats)
            chats =
                ChatListUiState(
                    listPhase = ChatReadPhase.Failed,
                    listReadFailure = ChatListReadFailure.Retrying,
                )
        }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(280)
        compose.onNodeWithContentDescription("Loading chats…").assertIsDisplayed()
        compose.onNodeWithText("No matching chats").assertDoesNotExist()
        retry.assertDoesNotExist()

        compose.runOnIdle {
            search.input.setTextAndPlaceCursorAtEnd("Release")
            search.commitQuery("Release")
            chats =
                chats.copy(
                    confirmedAt = 1L,
                    threadsByRecency = listOf(savedChat),
                    listRetryProgressVisible = true,
                )
        }
        compose.onNodeWithText("Release notes").assertIsDisplayed()
        compose.onNode(searchProgress).assertDoesNotExist()
        compose.mainClock.advanceTimeBy(320)
        compose.onNode(searchProgress).assertIsDisplayed()
        compose.onNodeWithTag("chat_search_feedback").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h400dp")
    fun searchOverlaysPartialFailureAndKeepsTheScrolledRowInPlace() {
        val search = ChatSearchState("Release")
        var chats by
            mutableStateOf(List(3) { index -> searchResult("chat-$index", "Release chat $index") })
        val workflows =
            List(3) { index ->
                SearchWorkflowHit(
                    "workflow-$index",
                    "team-release-$index",
                    "Team release workflow $index",
                    null,
                    true,
                )
            }
        var remote by
            mutableStateOf(
                WorkspaceSearchResults(keyword = "Release", messages = SearchRead.Loading),
            )
        compose.setContent {
            OkouTheme(false) {
                WorkspaceSearchScreen(
                    state = ChatListUiState(confirmedAt = 1, threadsByRecency = chats),
                    search = search,
                    focusOnEntry = false,
                    onFocused = {},
                    onClose = {},
                    onOpen = {},
                    remote = remote,
                    workflowResults = SearchRead.Ready(workflows),
                    onOpenWorkflow = {},
                )
            }
        }
        val progress = compose.onNode(searchProgress)
        val notice = compose.onNodeWithText("Some search results are temporarily unavailable.")
        val first = compose.onNodeWithText("Release chat 0")
        val scrolled = compose.onNodeWithText("Release chat 1")
        val results = compose.onNodeWithTag("chat_search_results")
        compose.mainClock.advanceTimeBy(260)
        progress.assertIsDisplayed()
        compose.onNode(hasContentDescription("Searching…") and !searchProgress).assertDoesNotExist()
        first.assertIsDisplayed()
        results.performScrollToIndex(2)
        val top = scrolled.fetchSemanticsNode().boundsInRoot.top

        compose.runOnIdle { remote = remote.copy(messages = SearchRead.Retrying) }
        progress.assertIsDisplayed()
        compose.runOnIdle { remote = remote.copy(messages = SearchRead.Failed) }
        progress.assertDoesNotExist()
        notice.assertIsDisplayed()
        assertEquals(top, scrolled.fetchSemanticsNode().boundsInRoot.top)

        results.performScrollToIndex(0)
        notice.assertIsDisplayed()
        compose.runOnIdle { remote = remote.copy(messages = SearchRead.Loading) }
        first.assertIsDisplayed()
        compose.runOnIdle { remote = remote.copy(messages = SearchRead.Failed) }
        notice.assertIsDisplayed()
        assertTrue(
            notice.fetchSemanticsNode().boundsInRoot.top >=
                first.fetchSemanticsNode().boundsInRoot.bottom,
        )

        compose.runOnIdle { remote = remote.copy(messages = SearchRead.Ready(emptyList())) }
        compose.runOnIdle { search.position.requestScrollToItem(0, 8) }
        val firstTop = first.fetchSemanticsNode().boundsInRoot.top
        compose.runOnIdle { chats = listOf(searchResult("new", "Release newest")) + chats }
        assertEquals(firstTop, first.fetchSemanticsNode().boundsInRoot.top)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h300dp")
    fun searchKeepsItsScrollOffsetWhenTheResultBelowAMovingHeadingDisappears() {
        val search = ChatSearchState("Release")
        val artifacts =
            List(4) { index ->
                SearchArtifactHit("file-$index", "Release file $index", ArtifactKind.File)
            }
        var artifactRead by mutableStateOf(SearchRead.Ready(artifacts.take(3)))
        var chats by mutableStateOf(emptyList<ConfirmedChat>())
        compose.setContent {
            OkouTheme(false) {
                WorkspaceSearchScreen(
                    state = ChatListUiState(confirmedAt = 1, threadsByRecency = chats),
                    search = search,
                    focusOnEntry = false,
                    onFocused = {},
                    onClose = {},
                    onOpen = {},
                    remote =
                        WorkspaceSearchResults(
                            keyword = "Release",
                            messages = SearchRead.Ready(emptyList()),
                            artifacts = artifactRead,
                        ),
                    onOpenArtifact = { _, _ -> },
                )
            }
        }
        compose.runOnIdle { search.position.requestScrollToItem(0, 8) }
        compose.onNodeWithText("Release file 0").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals("group:Artifacts", search.savedAnchor()?.key)
            assertEquals(8, search.position.firstVisibleItemScrollOffset)
            artifactRead = SearchRead.Ready(artifacts.drop(1))
            chats = listOf(searchResult("chat", "Release chat"))
        }

        compose.onNodeWithText("Release chat").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(0, search.position.firstVisibleItemIndex)
            assertEquals(8, search.position.firstVisibleItemScrollOffset)
        }
    }

    @Test
    fun allSearchShowsConnectorAndArtifactHitsWithoutSeparatePagingState() {
        val search = ChatSearchState("Release", type = WorkspaceSearchType.All)
        val first = SearchArtifactHit("first", "Release brief", ArtifactKind.File)
        val remote =
            WorkspaceSearchResults(
                "Release",
                messages = SearchRead.Ready(emptyList()),
                artifacts = SearchRead.Ready(listOf(first), "next"),
            )
        compose.setContent {
            OkouTheme(false) {
                WorkspaceSearchScreen(
                    state = ChatListUiState(confirmedAt = 1),
                    search = search,
                    focusOnEntry = false,
                    onFocused = {},
                    onClose = {},
                    onOpen = {},
                    remote = remote,
                    onOpenArtifact = { _, _ -> },
                )
            }
        }
        compose.onNodeWithText(first.title).assertIsDisplayed()
        compose.onNodeWithText("View all").assertIsDisplayed()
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
        var list by
            mutableStateOf(
                ChatListUiState(
                    confirmedAt = 1,
                    listPhase = ChatReadPhase.Ready,
                    threadsByRecency = listOf(knownChat),
                ),
            )
        compose.setContent {
            OkouTheme(false) {
                WorkspaceSearchScreen(
                    state = list,
                    search = search,
                    focusOnEntry = false,
                    onFocused = {},
                    onClose = {},
                    onOpen = {},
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
        }
        val row = compose.onNodeWithText(knownChat.title!!)
        val top = row.fetchSemanticsNode().boundsInRoot.top
        val progress = compose.onNode(searchProgress)
        val notice = compose.onNodeWithText("Some search results are temporarily unavailable.")
        notice.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(280)
        progress.assertIsDisplayed()
        assertEquals(top, row.fetchSemanticsNode().boundsInRoot.top)

        compose.runOnIdle {
            list = list.copy(threadsByRecency = listOf(knownChat, missingChat))
        }
        compose.onNodeWithText(message.content).assertIsDisplayed()
        progress.assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, catchUps) }

        compose.runOnIdle { resolved.complete(setOf(otherChat.id)) }
        progress.assertDoesNotExist()
        notice.assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, catchUps) }

        compose.runOnIdle {
            list =
                list.copy(
                    threadsByRecency = listOf(knownChat, missingChat, otherChat),
                )
        }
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
        var list by
            mutableStateOf(
                ChatListUiState(
                    confirmedAt = 1,
                    listPhase = ChatReadPhase.Ready,
                    threadsByRecency = listOf(known),
                ),
            )
        val ime = TestImeController()
        compose.setContent {
            OkouTheme(false) {
                InterceptPlatformTextInput(ime.interceptor) {
                    WorkspaceSearchScreen(
                        state = list,
                        search = search,
                        focusOnEntry = false,
                        onFocused = {},
                        onClose = {},
                        onOpen = {},
                        resolveMessageChats = { ids ->
                            if (firstRead.isCompleted) ids else firstRead.await()
                        },
                        remote =
                            WorkspaceSearchResults(
                                "Release",
                                messages = SearchRead.Ready(listOf(hit)),
                            ),
                    )
                }
            }
        }
        val progress = compose.onNode(searchProgress)
        compose.mainClock.advanceTimeBy(280)
        progress.assertIsDisplayed()
        compose.onNodeWithTag("chat_search_query").performTouchInput { click() }.assertIsFocused()
        compose.waitUntil(5_000) { ime.connection != null }
        compose.runOnIdle { assertTrue(checkNotNull(ime.connection).setComposingText("bu", 1)) }
        compose.runOnIdle {
            list = list.copy(confirmedAt = 2, threadsByRecency = listOf(known, indexed))
        }
        compose.onNodeWithText(hit.content).assertDoesNotExist()
        compose.runOnIdle { firstRead.complete(emptySet()) }
        compose.runOnIdle {
            list = list.copy(confirmedAt = 3, threadsByRecency = listOf(known))
        }
        progress.assertIsDisplayed()
        compose.runOnIdle { assertTrue(checkNotNull(ime.connection).commitText("", 1)) }

        progress.assertDoesNotExist()
        compose
            .onNodeWithText("Some search results are temporarily unavailable.")
            .assertIsDisplayed()
        compose.onNodeWithText(known.title!!).assertIsDisplayed()
    }

    @Test
    fun connectorDirectoryStateResetsSelectionAndFilters() {
        val route =
            ConnectorDirectoryState(slug = "github", category = "Developer", connected = true)
        assertEquals("github", route.slug)
        assertEquals("Developer", route.category)
        assertEquals(true, route.connected)

        route.reset()
        assertEquals(null, route.slug)
        assertEquals(null, route.category)
        assertEquals(false, route.connected)
    }

    @Test
    fun searchRestoresTheSameResultWhenCacheAddsAnEarlierMatch() {
        checkSearchRestoration("Result", "Result 5")
    }

    @Test
    fun searchRestoresTheSameOffsetWhenTheSavedResultDisappears() {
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
            OkouTheme(false) {
                WorkspaceSearchScreen(
                    state = ChatListUiState(confirmedAt = 1),
                    search = search,
                    focusOnEntry = false,
                    onFocused = {},
                    onClose = {},
                    onOpen = {},
                    remote = remote,
                )
            }
        }

        val query = compose.onNodeWithTag("chat_search_query")
        val messages = compose.onNodeWithTag("search_type_Messages")
        val feedback = compose.onNodeWithContentDescription("Searching…")
        query.performTextInput("Release")
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(320)
        feedback.assertIsDisplayed()
        compose.runOnIdle { readClock += 320.milliseconds }
        messages.performClick()
        compose.runOnIdle { readClock += 160.milliseconds }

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
    fun searchRestoresResultFocusBeforeAnUnrelatedScrollAnchorReloads() {
        val restoration = StateRestorationTester(compose)
        val date = "2026-11-13T00:00:00Z"
        val chat =
            ConfirmedChat(
                id = "chat",
                title = "Planning conversation",
                sortAt = date,
                createdAt = date,
                updatedAt = date,
                pinnedAt = null,
                archived = false,
                renamedAt = null,
            )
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
            OkouTheme(false) {
                if (detailsOpen) {
                    Text("Workflow detail")
                } else {
                    WorkspaceSearchScreen(
                        state = ChatListUiState(confirmedAt = 1, threadsByRecency = listOf(chat)),
                        search = search,
                        focusOnEntry = false,
                        onFocused = {},
                        onClose = {},
                        onOpen = {},
                        remote = remote,
                        workflowResults = SearchRead.Ready(listOf(workflow)),
                        onOpenWorkflow = { detailsOpen = true },
                    )
                }
            }
        }

        val query = compose.onNodeWithTag("chat_search_query")
        val result = compose.onNodeWithText(workflow.title)
        query.performTextInput("Release")
        compose.onNodeWithText(message.content).assertIsDisplayed()
        result.performClick()
        compose.onNodeWithText("Workflow detail").assertIsDisplayed()

        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            remote = loaded.copy(messages = SearchRead.Retrying)
            detailsOpen = false
        }
        query.assertTextContains("Release")
        result.assertIsDisplayed().assertIsFocused()

        compose.runOnIdle { remote = loaded }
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
        lateinit var currentSearch: ChatSearchState
        restoration.setContent {
            DisposableEffect(Unit) {
                onDispose {
                    source = ChatListSource.Cache
                    rows =
                        if (replacementTitle == null)
                            listOf(rows.first().copy(id = "new", title = "$query newest")) + rows
                        else rows.filterNot { it.title == targetTitle }
                }
            }
            val search = rememberChatSearchHost().visit
            SideEffect { currentSearch = search }
            OkouTheme(false) {
                WorkspaceSearchScreen(
                    state =
                        ChatListUiState(
                            listPhase = ChatReadPhase.Ready,
                            confirmedAt = 1,
                            source = source,
                            threadsByRecency = rows,
                        ),
                    search = search,
                    focusOnEntry = false,
                    onFocused = {},
                    onClose = {},
                    onOpen = {},
                )
            }
        }
        val results = compose.onNodeWithTag("chat_search_results")
        val field = compose.onNodeWithTag("chat_search_query")
        compose.onNodeWithText("Chats").performClick()
        field.performTextInput(query)
        val target = compose.onNodeWithText(targetTitle)
        results.performScrollToIndex(6)
        if (replacementTitle != null) {
            compose.runOnIdle { currentSearch.position.requestScrollToItem(6, 12) }
            compose.runOnIdle {
                assertEquals(12, currentSearch.position.firstVisibleItemScrollOffset)
            }
        }
        val originalTop = target.fetchSemanticsNode().boundsInRoot.top
        restoration.emulateSavedInstanceStateRestore()
        if (queryIsSaved) {
            field.assert(hasText(query))
            val restored = replacementTitle?.let { compose.onNodeWithText(it) } ?: target
            assertEquals(originalTop, restored.fetchSemanticsNode().boundsInRoot.top)
            if (replacementTitle != null) {
                compose.runOnIdle {
                    assertEquals(12, currentSearch.position.firstVisibleItemScrollOffset)
                }
            }
        } else {
            compose.onNodeWithTag("search_type_Chats").assertIsSelected()
            compose.onNodeWithText("Recent chats").assertIsDisplayed()
            compose.onNodeWithText("$query newest").assertIsDisplayed()
        }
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
        compose.runOnIdle { text = "Journal-owned draft" }
        field.assertTextContains("Journal-owned draft")
        assertEquals(
            TextRange(7),
            field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )
    }

    @Test
    fun workspaceNavigationRestoresThePendingMessageMatch() {
        val restoration = StateRestorationTester(compose)
        val expected =
            WorkspaceNavigation(
                target = WorkspaceTarget.Chat("chat"),
                settings = SettingsDestination.ModelAccounts,
                search = SearchRoute.ReturnOnBack,
                artifacts =
                    ArtifactsDestination(
                        sourceId = "chat",
                        searchResultId = "video-1",
                        searchResultMode = ArtifactPreviewMode.Video,
                    ),
                searchMessageAnchor = SearchMessageAnchor(22, 0..3),
                settingsReturnDirectly = true,
            )
        var observed = WorkspaceNavigation()
        restoration.setContent {
            var navigation by rememberWorkspaceNavigation()
            SideEffect { observed = navigation }
            Button(onClick = { navigation = expected }) { Text("Open matching message") }
        }

        compose.onNodeWithText("Open matching message").performClick()
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertEquals(expected, observed) }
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
        compose.runOnIdle {
            val saved = Bundle()
            InstrumentationRegistry.getInstrumentation()
                .callActivityOnSaveInstanceState(compose.activity, saved)
            SavedStatePolicy.verify(saved)
        }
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
        compose.runOnIdle { displayedPages = 599..599 }
        compose.runOnIdle { showPreview = false }
        compose.runOnIdle {
            displayedPages = 0..0
            showPreview = true
        }
        compose.onNodeWithText("Restore browser focus").assertIsDisplayed()

        compose.runOnIdle {
            val saved = Bundle()
            InstrumentationRegistry.getInstrumentation()
                .callActivityOnSaveInstanceState(compose.activity, saved)
            SavedStatePolicy.verify(saved)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class HubArtifactNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun artifactSourceVisitRestoresAndPromotesTheCorrectDirectory() {
        val restoration = StateRestorationTester(compose)
        val source = WorkspaceNavigation(artifacts = ArtifactsDestination(sourceId = "chat"))
        lateinit var navigation: HubArtifactNavigation
        restoration.setContent {
            val state = rememberHubArtifactNavigation { null }
            SideEffect { navigation = state }
        }
        compose.runOnIdle {
            val original = navigation.active
            original.page.filter = ArtifactFilter.Images
            original.page.selectedId = "image"
            navigation.suspendForConnectors(source)
            assertNotSame(original.previews, navigation.active.previews)
            navigation.active.page.filter = ArtifactFilter.Files
            navigation.active.page.selectedId = "file"
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertEquals(source, navigation.takeConnectorSource())
            assertEquals("image", navigation.active.page.selectedId)
            navigation.suspendForConnectors(source)
            val current = navigation.active
            assertEquals("file", current.page.selectedId)
            navigation.abandonConnectorSource(currentId = "file", keepCurrentVisit = true)
            assertSame(current, navigation.active)
            assertEquals(ArtifactFilter.Files, current.page.filter)
            navigation.suspendForConnectors(source)
            assertEquals(null, navigation.active.page.selectedId)
            assertEquals(source, navigation.takeConnectorSource())
            assertSame(current, navigation.active)
        }
    }

    @Test
    fun retainsPreviewTracksActiveAndSuspendedDetourVisits() {
        val connectorSource =
            WorkspaceNavigation(
                artifacts = ArtifactsDestination(sourceId = "chat", searchResultId = "search-art"),
            )
        lateinit var navigation: HubArtifactNavigation
        compose.setContent {
            val state = rememberHubArtifactNavigation { null }
            SideEffect { navigation = state }
        }
        compose.runOnIdle {
            val original = navigation.active
            original.page.selectedId = "catalog-art"
            assertTrue(navigation.retainsPreview(original, "catalog-art", null))
            assertFalse(navigation.retainsPreview(original, "catalog-art", "search-art"))
            assertTrue(navigation.retainsPreview(original, "search-art", "search-art"))

            navigation.suspendForConnectors(connectorSource)
            val detourVisit = navigation.active
            detourVisit.page.selectedId = "detour-art"
            assertTrue(navigation.retainsPreview(original, "search-art", null))
            assertFalse(navigation.retainsPreview(original, "catalog-art", null))
            assertTrue(navigation.retainsPreview(detourVisit, "detour-art", null))

            navigation.abandonConnectorSource(currentId = "detour-art", keepCurrentVisit = true)
            assertFalse(navigation.retainsPreview(original, "search-art", null))
            assertTrue(navigation.retainsPreview(detourVisit, "detour-art", null))

            navigation.suspendForWorkflowDraft("detour-art")
            val workflowVisit = navigation.active
            assertTrue(navigation.retainsPreview(detourVisit, "detour-art", null))
            assertFalse(navigation.retainsPreview(workflowVisit, "detour-art", null))

            navigation.finishWorkflowDraft(currentId = null, restore = true)
            assertTrue(navigation.retainsPreview(detourVisit, "detour-art", null))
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
        compose.runOnIdle { navigation.active.previews.removeState("art-1") }
        compose.runOnIdle { mounted = false }
        compose.runOnIdle { mounted = true }
        compose.onNodeWithText("Preview 1").assertIsDisplayed()

        // Detaching once unretained evicts saved state for future visits.
        compose.runOnIdle {
            retained = false
            mounted = false
        }
        compose.runOnIdle {
            retained = true
            mounted = true
        }
        compose.onNodeWithText("Preview 0").assertIsDisplayed()
    }

    @Test
    fun documentChatOriginRoundTripsThroughSavedStateAndFiltersInvalidValues() {
        val restoration = StateRestorationTester(compose)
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
        var observedNav = WorkspaceNavigation()
        var observedReturns = emptyList<ConversationLinkReturn>()
        restoration.setContent {
            var navigation by rememberWorkspaceNavigation()
            var returns by rememberConversationLinkReturns()
            SideEffect {
                observedNav = navigation
                observedReturns = returns
            }
            Button(
                onClick = {
                    navigation = expectedNav
                    returns =
                        listOf(validReturn, filteredInMemoryReturn, filteredOversizedFieldsReturn)
                },
            ) {
                Text("Save document origins")
            }
        }

        compose.onNodeWithText("Save document origins").performClick()
        compose.runOnIdle {
            val saved = Bundle()
            InstrumentationRegistry.getInstrumentation()
                .callActivityOnSaveInstanceState(compose.activity, saved)
            SavedStatePolicy.verify(saved)
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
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
    }
}

private class TestImeController {
    @Volatile
    var connection: InputConnection? = null
        private set

    val interceptor = PlatformTextInputInterceptor { request, _ ->
        connection = request.createInputConnection(EditorInfo())
        try {
            awaitCancellation()
        } finally {
            connection = null
        }
    }
}
