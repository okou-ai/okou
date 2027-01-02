package ai.okou.android.remotedevices

import ai.okou.android.DirectoryReturnFocus
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.state.ComputersDirectoryScope
import androidx.activity.ComponentActivity
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h900dp-mdpi")
internal class ComputersCatalogSearchTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private var directory by mutableStateOf(RemoteDeviceDirectoryUiState())
    private var scope by mutableStateOf(ComputersDirectoryScope.All)
    private var query by mutableStateOf("")
    private var opened: String? = null
    private val position = LazyListState()

    private fun search(
        keyword: String,
        filter: ComputersDirectoryScope = ComputersDirectoryScope.All,
    ) {
        compose.runOnIdle {
            position.requestScrollToItem(0)
            query = keyword
            scope = filter
        }
    }

    private fun row(id: String) = compose.onNodeWithTag(computerRowKey(id))

    private fun show() = compose.setOkouContent {
        ComputersCatalogBody(
            model = null,
            state = directory,
            scope = scope,
            query = query,
            hasPendingInput = false,
            currentUserId = null,
            isWorkspaceAdmin = false,
            activeChats = emptyList(),
            runningIndicator = {},
            position = position,
            announcements = remember { PaneReadAnnouncements() },
            selectedId = null,
            returnFocus = remember { DirectoryReturnFocus() },
            fallbackFocus = remember { FocusRequester() },
            filterFocus = remember { FocusRequester() },
            rowStillPresent = { true },
            workspaceReady = true,
            onClearQuery = {},
            onScope = { scope = it },
            onSelectDevice = { opened = it },
            onOpenChat = {},
            onManageLimit = null,
        )
    }

    @Test
    fun returnFocusChecksTheCurrentIdScopeAndConnectionName() {
        val shared =
            RemoteDeviceItem(
                "shared",
                "Lab",
                sharedWithMe = true,
                connections = listOf(RemoteDeviceConnectionInfo("host", "Studio", null)),
            )
        val state = RemoteDeviceDirectoryUiState(devices = listOf(shared))
        val all = ComputersDirectoryScope.All
        assertTrue(state.containsComputer("shared", all, " stUdIo "))
        assertFalse(state.containsComputer("shared", ComputersDirectoryScope.Mine, "lab"))
        assertFalse(state.containsComputer("shared", all, "other"))
        assertFalse(state.containsComputer("missing", all, "lab"))
        val denied = state.copy(directoryFailure = RemoteDeviceReadFailure.Unavailable)
        assertFalse(denied.containsComputer("shared", all, "lab"))
    }

    @Test
    fun filtersAndReorderingKeepSameNameActionsBoundToTheirDevice() {
        val a = RemoteDeviceItem("a", "Lab 2")
        val b =
            a.copy(
                id = "b",
                connections = listOf(RemoteDeviceConnectionInfo("host", "Studio", null)),
            )
        val shared = RemoteDeviceItem("c", "Lab 10", sharedWithMe = true)
        directory = RemoteDeviceDirectoryUiState(devices = listOf(shared, b, a))
        query = "  STUDIO "
        show()
        row("b").assertIsDisplayed()
        row("a").assertDoesNotExist()
        row("c").assertDoesNotExist()

        fun top(id: String) = row(id).getUnclippedBoundsInRoot().top
        search("lab")
        assertTrue(top("a") < top("b"))
        search("lab", ComputersDirectoryScope.SharedWithMe)
        row("c").assertIsDisplayed()
        row("a").assertDoesNotExist()
        search("lab", ComputersDirectoryScope.Mine)
        row("c").assertDoesNotExist()
        compose.runOnIdle { directory = directory.accessed("b") }
        assertTrue(top("b") < top("a"))
        row("b").performClick()
        compose.runOnIdle { assertEquals("b", opened) }

        search("lab 10")
        row("c").assertIsDisplayed()
        compose.runOnIdle {
            directory = directory.copy(devices = listOf(a, b))
            query = "lab"
        }
        row("c").assertDoesNotExist()
        row("b").assertIsDisplayed()
    }

    @Test
    fun aNewDirectoryKeepsOnlyItsOwnMatchesAndSavedRowsStayInert() {
        val devices = List(30) { RemoteDeviceItem("$it", "Office $it") }
        directory = RemoteDeviceDirectoryUiState(devices = devices)
        query = "office"
        show()
        compose.onNodeWithTag("computers-directory").performScrollToKey(computerRowKey("12"))
        val top = row("12").assertIsDisplayed().getUnclippedBoundsInRoot().top
        compose.runOnIdle { directory = directory.accessed("25") }
        assertEquals(top, row("12").getUnclippedBoundsInRoot().top)
        compose.runOnIdle {
            directory =
                RemoteDeviceDirectoryUiState(
                    savedComputers = listOf(SavedComputer("12", "Office B")),
                    directoryFailure = RemoteDeviceReadFailure.Transient,
                )
        }
        compose.onNodeWithText("Office B").assertIsDisplayed()
        row("12").assertHasNoClickAction()
        compose.onNodeWithText("Office 12").assertDoesNotExist()
        search("Missing")
        compose.onNodeWithText("No matching computers").assertDoesNotExist()
        compose.runOnIdle {
            directory = directory.copy(devices = emptyList(), directoryFailure = null)
        }
        row("12").assertDoesNotExist()
        compose.onNodeWithText("No matching computers").assertIsDisplayed()
        compose.runOnIdle {
            directory = RemoteDeviceDirectoryUiState(devices = devices)
            query = "Office 12"
        }
        compose.onNodeWithText("Office 12").assertIsDisplayed()
        compose.onNodeWithText("Office B").assertDoesNotExist()
        row("12").performClick()
        compose.runOnIdle { assertEquals("12", opened) }
    }
}
