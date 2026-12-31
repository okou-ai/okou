package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.chat.WorkspaceSearchType as SearchType
import ai.okou.android.connectors.withConnectorHub
import ai.okou.android.remotedevices.*
import ai.okou.android.state.ChatSearchState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.test.*
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w412dp-h840dp", application = TestOkouApplication::class)
internal class WorkspaceSearchCompositionTest : ActivityComposeFixture() {
    private val ime = TestImeController()

    private fun startComposing(keyword: String, checkPreview: () -> Unit) {
        val field = tag("chat_search_query")
        field.performTouchInput { click() }.assertIsFocused()
        compose.waitUntil(5_000) { ime.connection != null }
        ime.runConnection { commitText(keyword, 1) }
        checkPreview()
        ime.runConnection { setComposingText("bu", 1) }
        field.assertTextContains(keyword + "bu").assertIsFocused()
        checkPreview()
    }

    @Test fun withdrawnComputerLeavesAllWhileComposing() = checkComputerRemoval(SearchType.All)

    @Test
    fun withdrawnComputerLeavesTheDirectoryWhileComposing() =
        checkComputerRemoval(SearchType.Computers)

    private fun checkComputerRemoval(type: SearchType) {
        val invalidations =
            MutableSharedFlow<RemoteDeviceRealtimeInvalidation>(extraBufferCapacity = 1)
        val mine = ownedDevice()
        val shared = mine.copy(id = "shared", displayName = "Shared Mac", sharedWithMe = true)
        val added = shared.copy(id = "new", displayName = "New Mac")
        var devices = listOf(mine, shared)
        val model = compose.runOnUiThread {
            compose.activity.viewModelStore.testModel {
                RemoteDeviceDirectoryModel(
                    service = StubDirectoryService(listHandler = { devices }),
                    authorized = { true },
                    realtimeInvalidations = invalidations,
                    onSessionFailure = { throw it },
                )
            }
        }
        compose.setOkouContent {
            InterceptPlatformTextInput(ime.interceptor) {
                WorkspaceHubStandalone(initialType = type, computers = model)
            }
        }

        startComposing("ac") {
            awaitLabel(shared.displayName).assertIsDisplayed()
            if (type == SearchType.All) assertSearchCount("Computers", 2)
        }
        onIdle {
            devices = listOf(mine, added)
            assertTrue(
                invalidations.tryEmit(RemoteDeviceRealtimeInvalidation(remoteDevices = true)),
            )
        }

        waitGone(hasText(shared.displayName))
        if (type == SearchType.All) assertSearchCount("Computers", 1)
        text(mine.displayName).assertIsDisplayed()
        assertMissing(text(shared.displayName), text(added.displayName))
        tag("chat_search_query").assertTextContains("acbu").assertIsFocused()
        ime.runConnection { commitText("", 1) }
        waitExists(hasText(added.displayName))
        if (type == SearchType.All) assertSearchCount("Computers", 2)
        text(added.displayName).assertIsDisplayed()
    }

    @Test
    fun withdrawnConnectorMatchesLeaveAllWhileComposing() = checkConnectorRemoval(SearchType.All)

    @Test
    fun withdrawnConnectorMatchesLeaveTheDirectoryWhileComposing() =
        checkConnectorRemoval(SearchType.Connectors)

    private fun checkConnectorRemoval(type: SearchType) {
        val custom =
            FixtureCustomConnector(
                "52000000-0000-4000-8000-000000000002",
                "_quarterly",
                "Quarterly Reports",
            )
        compose.withConnectorHub(
            initialType = type,
            configure = {
                it.addCustomConnector(custom)
                it.setAccountName(CONNECTOR_CALENDAR_PRIMARY, "Quarterly planning")
            },
            container = { InterceptPlatformTextInput(ime.interceptor, it) },
        ) { fixture, model ->
            startComposing("Quarterly") {
                waitExists(hasText(custom.displayName))
                waitExists(hasText("Google Calendar"))
                if (type == SearchType.All) assertSearchCount("Connectors", 2)
            }
            fixture.removeCustomConnector(custom.id)
            fixture.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
            onIdle {
                model.invalidateRealtime(emptySet(), accountAccessChanged = true, resync = false)
            }

            if (type == SearchType.All) {
                waitExists(hasText("No results"))
                assertSearchCount("Connectors", null)
            } else {
                waitExists(hasText("No matching connectors"))
            }
            assertMissing(text(custom.displayName), text("Google Calendar"))
            tag("chat_search_query").assertTextContains("Quarterlybu").assertIsFocused()
        }
    }

    @Test
    fun deniedCustomCatalogDropsItsHitAndTotalWhileComposing() {
        val custom =
            FixtureCustomConnector(
                "52000000-0000-4000-8000-000000000001",
                "_reports",
                "Google Reports",
            )
        compose.withConnectorHub(
            initialType = SearchType.All,
            configure = { it.addCustomConnector(custom) },
            container = { InterceptPlatformTextInput(ime.interceptor, it) },
        ) { fixture, model ->
            startComposing("oogle") {
                assertSearchCount("Connectors", 3)
                text(custom.displayName).assertIsDisplayed()
            }
            fixture.rejectCustomConnectorsStatus = 403
            onIdle {
                model.invalidateRealtime(emptySet(), accountAccessChanged = true, resync = false)
            }

            waitGone(hasText(custom.displayName))
            assertSearchCount("Connectors", null)
            text("Google Drive").assertIsDisplayed()
            tag("chat_search_query").assertTextContains("ooglebu").assertIsFocused()
        }
    }

    @Test
    fun deletedChatLeavesAllResultsCountViewAllAndMessagesWhileComposing() {
        val first = testConfirmedChat("chat-1", "Launch plan alpha")
        val second = testConfirmedChat("chat-2", "Launch plan beta")
        val third = testConfirmedChat("chat-3", "Launch plan gamma")
        val added = testConfirmedChat("chat-4", "Launch plan delta")
        val messageOnly = testConfirmedChat("chat-5", "Release notes")
        val firstHit = SearchMessageHit(first.id, 1L, "Alpha launch excerpt", listOf(6..11))
        val otherHit = SearchMessageHit(messageOnly.id, 2L, "Beta launch excerpt", listOf(5..10))
        val search = ChatSearchState(type = SearchType.All)
        var list by
            mutableStateOf(
                ChatListUiState(
                    confirmedAt = 1L,
                    threadsByRecency = listOf(first, second, third, messageOnly),
                ),
            )
        val remote =
            WorkspaceSearchResults(
                keyword = "Launch",
                messages = SearchRead.Ready(listOf(firstHit, otherHit)),
            )
        var resolveCalls = 0
        compose.setOkouContent {
            InterceptPlatformTextInput(ime.interceptor) {
                WorkspaceSearchScreen(
                    state = list,
                    search = search,
                    onOpen = {},
                    resolveMessageChats = {
                        resolveCalls++
                        it
                    },
                    remote = remote,
                )
            }
        }

        startComposing("Launch") {
            assertSearchCount("Chats", 3)
            assertSearchCount("Messages", 2)
            desc("View all Chats").assertIsDisplayed()
            compose.onAllNodesWithText(first.title!!).assertCountEquals(2)
            text(second.title!!).assertIsDisplayed()
            text(third.title!!).assertDoesNotExist()
            text(firstHit.content).assertIsDisplayed()
            text(otherHit.content).assertIsDisplayed()
        }

        onIdle {
            list =
                ChatListUiState(
                    confirmedAt = 2L,
                    threadsByRecency =
                        listOf(
                            second.copy(title = "Launch plan renamed"),
                            third,
                            messageOnly,
                            added,
                        ),
                )
        }

        waitGone(hasText(firstHit.content))
        assertMissing(
            text(first.title!!),
            text(firstHit.content),
            text(added.title!!),
            text("Launch plan renamed"),
            desc("View all Chats"),
            text("Searching messages…"),
            text("Some search results are temporarily unavailable."),
        )
        assertSearchCount("Chats", 2)
        assertSearchCount("Messages", 1)
        text(second.title!!).assertIsDisplayed()
        text(third.title!!).assertIsDisplayed()
        assertTrue(text(second.title!!).bounds().top < text(third.title!!).bounds().top)
        text(otherHit.content).assertIsDisplayed()
        tag("chat_search_query").assertTextContains("Launchbu").assertIsFocused()
        assertEquals(0, resolveCalls)

        ime.runConnection { commitText("", 1) }
        waitExists(hasText("Launch plan renamed"))
        assertSearchCount("Chats", 3)
        desc("View all Chats").assertIsDisplayed()
        assertSearchCount("Messages", 1)
        text(otherHit.content).assertIsDisplayed()
        assertMissing(
            text(first.title!!),
            text(firstHit.content),
            text("Searching messages…"),
            text("Some search results are temporarily unavailable."),
        )
        assertEquals(0, resolveCalls)
    }

    @Test
    fun hiddenChatLeavesChatsWhileComposingAndCommitAppliesNewQuery() {
        val first = testConfirmedChat("chat-1", "Launch plan alpha")
        val second = testConfirmedChat("chat-2", "Launch plan beta")
        val added = testConfirmedChat("chat-3", "Launchbu target")
        val search = ChatSearchState(type = SearchType.Chats)
        var list by
            mutableStateOf(
                ChatListUiState(confirmedAt = 1L, threadsByRecency = listOf(first, second)),
            )
        compose.setOkouContent {
            InterceptPlatformTextInput(ime.interceptor) {
                WorkspaceSearchScreen(state = list, search = search, onOpen = {})
            }
        }

        startComposing("Launch") {
            assertSearchCount("Chats", 2)
            text(first.title!!).assertIsDisplayed()
            text(second.title!!).assertIsDisplayed()
        }

        onIdle {
            list =
                ChatListUiState(
                    confirmedAt = 2L,
                    threadsByRecency = listOf(first.copy(hidden = true), second, added),
                )
        }

        waitGone(hasText(first.title!!))
        assertSearchCount("Chats", 1)
        text(second.title!!).assertIsDisplayed()
        assertMissing(text(first.title!!), text(added.title!!))
        tag("chat_search_query").assertTextContains("Launchbu").assertIsFocused()

        ime.runConnection { commitText("bu", 1) }
        waitExists(hasText(added.title!!))
        assertSearchCount("Chats", 1)
        text(added.title!!).assertIsDisplayed()
        assertMissing(text(first.title!!), text(second.title!!))
        tag("chat_search_query").assertTextContains("Launchbu")
    }

    @Test
    fun withdrawnChatsClearMessagesTabWhileComposingWithoutErrors() {
        val first = testConfirmedChat("chat-1", "Alpha thread")
        val second = testConfirmedChat("chat-2", "Beta thread")
        val firstHit = SearchMessageHit(first.id, 1L, "Alpha launch excerpt", listOf(6..11))
        val firstExtraHit = SearchMessageHit(first.id, 2L, "Second launch hit", listOf(7..12))
        val secondHit = SearchMessageHit(second.id, 3L, "Beta launch excerpt", listOf(5..10))
        val search = ChatSearchState(type = SearchType.Messages)
        var list by
            mutableStateOf(
                ChatListUiState(confirmedAt = 1L, threadsByRecency = listOf(first, second)),
            )
        val remote =
            WorkspaceSearchResults(
                keyword = "Launch",
                messages = SearchRead.Ready(listOf(firstHit, firstExtraHit, secondHit)),
            )
        var resolveCalls = 0
        compose.setOkouContent {
            InterceptPlatformTextInput(ime.interceptor) {
                WorkspaceSearchScreen(
                    state = list,
                    search = search,
                    onOpen = {},
                    resolveMessageChats = {
                        resolveCalls++
                        it
                    },
                    remote = remote,
                )
            }
        }

        startComposing("Launch") {
            assertSearchCount("Messages", 3)
            text(firstHit.content).assertIsDisplayed()
            text(secondHit.content).assertIsDisplayed()
        }

        onIdle {
            list =
                ChatListUiState(
                    confirmedAt = 2L,
                    threadsByRecency = listOf(first.copy(hidden = true), second),
                )
        }

        waitGone(hasText(firstHit.content))
        assertSearchCount("Messages", 1)
        text(secondHit.content).assertIsDisplayed()
        assertMissing(
            text(first.title!!),
            text(firstHit.content),
            text("Searching messages…"),
            text("Some search results are temporarily unavailable."),
        )
        assertEquals(0, resolveCalls)

        onIdle {
            list =
                ChatListUiState(
                    confirmedAt = 3L,
                    threadsByRecency = listOf(first.copy(hidden = true)),
                )
        }

        waitExists(hasText("No results"))
        assertSearchCount("Messages", null)
        assertMissing(
            text(second.title!!),
            text(secondHit.content),
            text("Searching messages…"),
            text("Some search results are temporarily unavailable."),
        )
        tag("chat_search_query").assertTextContains("Launchbu").assertIsFocused()
        assertEquals(0, resolveCalls)

        ime.runConnection { commitText("", 1) }
        text("No results").assertIsDisplayed()
        assertSearchCount("Messages", null)
        assertMissing(
            text(firstHit.content),
            text(secondHit.content),
            text("Searching messages…"),
            text("Some search results are temporarily unavailable."),
        )
        assertEquals(0, resolveCalls)
    }
}
