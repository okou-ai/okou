package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.state.DirectoryOpeningRow as OpeningRow
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.navigationevent.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w840dp-h820dp")
internal class DirectoryReturnFocusTest : ActivityComposeFixture() {

    @Test
    @KeyboardInput
    fun focusingTheFindQueryWhileHistoryLoadsCancelsThePendingResult() {
        val visit = awaitingFindVisit("Launch marker", HISTORY_LAST_EVENT)
        compose.setOkouContent { ConversationFind(visit, onClose = {}) }
        compose.runOnIdle { assertNotNull(visit.returnFocus.pending) }
        tag("conversation_find_query").focus().assertIsFocused()
        compose.runOnIdle { assertNull(visit.returnFocus.pending) }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1100dp-h800dp")
    fun wideDetailExpandHostCoversListPaneAndRestoresSplitOnRelease() {
        var expandHost: WideDetailExpandHost? = null
        val listFocus = FocusRequester()
        var listHasFocus = false
        var listClicks = 0
        var detailClicks = 0

        compose.setOkouContent {
            WorkspaceTwoPaneLayout(
                listWidth = 320,
                showList = true,
                showDetail = true,
                list = { modifier ->
                    Box(
                        modifier
                            .testTag("list_pane")
                            .focusRequester(listFocus)
                            .onFocusChanged { listHasFocus = it.hasFocus }
                            .focusable()
                            .clickable { listClicks++ },
                    ) {
                        Text("List content")
                    }
                },
            ) { modifier ->
                expandHost = LocalWideDetailExpandHost.current
                Box(modifier.testTag("detail_pane").clickable { detailClicks++ }) {
                    Text("Detail content")
                }
            }
        }

        val host = checkNotNull(expandHost)
        val initialList = tag("list_pane").bounds()
        val initialDetail = tag("detail_pane").bounds()
        assertEquals(319.dp, initialList.right - initialList.left)
        assertEquals(320.dp, initialDetail.left)
        assertDisplayed("List content")

        compose.runOnIdle { assertTrue(listFocus.requestFocus()) }
        compose.runOnIdle { assertTrue(listHasFocus) }

        val token = compose.runOnIdle { host.acquire() }
        compose.expectAfterIdle { assertTrue(host.expanded) }
        assertFalse(listHasFocus)
        assertEquals(0.dp, tag("detail_pane").bounds().left)
        assertMissing("List content")

        tag("detail_pane").performTouchInput { click(Offset(40f, 40f)) }
        compose.runOnIdle {
            assertEquals(0, listClicks)
            assertEquals(1, detailClicks)
        }

        updateAndSettle { host.release(token) }
        assertFalse(host.expanded)
        assertEquals(320.dp, tag("detail_pane").bounds().left)
        assertDisplayed("List content")
    }

    private fun awaitingFindVisit(
        query: String,
        focusedResult: String,
        openingRow: OpeningRow? = null,
    ) =
        ConversationFindVisit(
                transcript = null,
                rows = emptyList(),
                artifactCards = false,
                restoreActionsFocus = false,
                threadId = CHAT_PERSONAL,
                initialQuery = query,
                initialFocusedResult = focusedResult,
                initialOpeningRow = openingRow,
                initialFocusOnEntry = false,
                awaitingSnapshot = true,
            )
            .apply { returnToResults() }
}
