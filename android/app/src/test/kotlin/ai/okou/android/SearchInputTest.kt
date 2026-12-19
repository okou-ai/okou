package ai.okou.android

import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ArtifactFilter
import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.chat.ConversationFind
import ai.okou.android.chat.ConversationFindVisit
import ai.okou.android.chat.HistoryCheckpoint
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.chat.projectHistory
import android.os.Looper
import android.text.format.DateFormat
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertTouchWidthIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

internal fun hasFindMatchCount(count: Int): SemanticsMatcher =
    SemanticsMatcher.expectValue(
        SemanticsProperties.StateDescription,
        if (count == 1) "1 matching message" else "$count matching messages",
    )

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
class SearchInputTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun tag(value: String) = compose.onNodeWithTag(value)

    private fun text(value: String) = compose.onNodeWithText(value)

    private fun desc(value: String) = compose.onNodeWithContentDescription(value)

    private fun waitNode(matcher: SemanticsMatcher) =
        compose.waitUntilExactlyOneExists(matcher, 5_000)

    private fun waitText(value: String) = waitNode(hasText(value))

    private fun setSearchContent(ime: SearchTestIme? = null, content: @Composable () -> Unit) =
        compose.setContent {
            OkouTheme(false) {
                if (ime != null) InterceptPlatformTextInput(ime.interceptor, content) else content()
            }
        }

    private fun findVisit(rows: List<HistoryEvent>): ConversationFindVisit {
        val latest = rows.last()
        return ConversationFindVisit(
            projectHistory(
                HistoryCheckpoint(latest.threadId, rows, HistoryCursor(latest.id, latest.seqId)),
            ),
            rows,
            artifactCards = false,
            restoreActionsFocus = false,
        )
    }

    private fun SearchTestIme.runConnection(action: InputConnection.() -> Boolean) =
        compose.runOnIdle {
            assertTrue(checkNotNull(connection).action())
        }

    @Test
    fun findBrowsesAttachmentOnlyTurnsAndOpensOneResultPerMatchingMessage() {
        val first = "77777777-7777-4777-8777-777777777771"
        val second = "77777777-7777-4777-8777-777777777772"
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val older = today.minusDays(4)
        val previousYear = today.minusYears(1).withDayOfYear(180)
        fun heading(day: LocalDate): String {
            val skeleton = if (day.year == today.year) "MMMd" else "yMMMd"
            val pattern = DateFormat.getBestDateTimePattern(Locale.US, skeleton)
            return day.format(DateTimeFormatter.ofPattern(pattern, Locale.US))
        }
        fun assertOlderRows() {
            val clock =
                DateFormat.getTimeFormat(compose.activity)
                    .format(Date.from(older.atTime(12, 0).atZone(zone).toInstant()))
            text(heading(older)).assertIsDisplayed()
            text(heading(previousYear)).assertIsDisplayed()
            compose
                .onNode(hasText("Launch planning") and hasClickAction())
                .assertIsDisplayed()
                .assertTextContains(clock)
        }
        fun prompt(id: String, sequence: Long, parts: String, day: LocalDate) =
            HistoryEvent.decode(
                historyEventWire(
                    id = id,
                    seq = sequence,
                    type = "input.prompt",
                    payload = """{"userMessage":{"version":1,"parts":[$parts]}}""",
                    createdAt = day.atTime(12, 0).atZone(zone).toInstant().toString(),
                ),
            )
        val file =
            """{"type":"file","fileId":"42","filenameSnapshot":"Launch Checklist.txt","contentType":"text/plain"}"""
        val otherFile =
            """{"type":"file","fileId":"43","filenameSnapshot":"Launch Review.txt","contentType":"text/plain"}"""
        val rows =
            listOf(
                prompt(
                    "77777777-7777-4777-8777-777777777773",
                    34,
                    """{"type":"text","text":"Launch kickoff"}""",
                    previousYear,
                ),
                prompt(
                    "77777777-7777-4777-8777-777777777774",
                    35,
                    """{"type":"text","text":"Launch planning"}""",
                    older,
                ),
                prompt(first, 36, "$file,$otherFile", today.minusDays(1)),
                prompt(second, 37, """{"type":"text","text":"Review the draft"},$file""", today),
            )
        val visit = findVisit(rows)
        var closed = false
        setSearchContent { ConversationFind(visit) { closed = true } }
        waitText("Today")
        text("Only searches loaded messages").assertDoesNotExist()
        text("Attachment").assertIsDisplayed()
        val barBounds = tag("conversation_find_bar").getUnclippedBoundsInRoot()
        assertEquals(16.dp, barBounds.left)
        assertEquals(400.dp - 16.dp, barBounds.right)
        assertEquals(56.dp, barBounds.bottom - barBounds.top)
        val query = tag("conversation_find_query")
        val queryBounds = query.getUnclippedBoundsInRoot()
        assertEquals(56.dp, queryBounds.bottom - queryBounds.top)
        val backBounds = desc("Back").getUnclippedBoundsInRoot()
        assertTrue(backBounds.left >= barBounds.left && backBounds.right <= queryBounds.left)
        val turnRow =
            compose.onNode(hasText("Review the draft") and hasClickAction()).assertIsDisplayed()
        val turn =
            compose.onNodeWithText("Review the draft", useUnmergedTree = true).assertIsDisplayed()
        val heading = text("Today").getUnclippedBoundsInRoot()
        assertEquals(16.dp, heading.left)
        assertEquals(heading.left, turnRow.getUnclippedBoundsInRoot().left)
        assertEquals(heading.left + 16.dp, turn.getUnclippedBoundsInRoot().left)
        assertOlderRows()

        query.performTextReplacement("draft Launch")
        waitText("No matching messages")
        text("Only searches loaded messages").assertDoesNotExist()
        compose.runOnIdle { assertFalse(visit.position.canScrollForward) }
        query.performTextReplacement("  LAUNCH  ")
        waitNode(hasFindMatchCount(4))
        text("Today").assertIsDisplayed()
        text("Yesterday").assertIsDisplayed()
        assertOlderRows()
        compose.onAllNodes(hasText("Launch Checklist.txt"))[1].performClick()
        compose.runOnIdle { assertEquals(first, visit.target?.id) }
        desc("Back").performClick()
        assertTrue(closed)
    }

    @Test
    fun findKeepsTheTurnListUntilImeCommitAndRestoresFocusOnClear() {
        val prompt =
            HistoryEvent.decode(
                historyEventWire(
                    id = "77777777-7777-4777-8777-777777777777",
                    seq = 36,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Hello"}]}}""",
                ),
            )
        val visit = findVisit(listOf(prompt, HistoryEvent.decode(historyEventWire())))
        val ime = SearchTestIme()
        setSearchContent(ime) { ConversationFind(visit) {} }
        val query = tag("conversation_find_query").assertIsFocused()
        waitText("Hello")
        compose.waitUntil(5_000) { ime.connection != null }
        ime.runConnection { setComposingText("Native", 1) }
        query.assertTextContains("Native").assertIsFocused()
        text("Hello").assertIsDisplayed()

        ime.runConnection { commitText("Native history", 1) }
        waitNode(hasFindMatchCount(1))
        text("Native history reply").assertIsDisplayed()
        desc("Clear search")
            .assertWidthIsEqualTo(40.dp)
            .assertHeightIsEqualTo(40.dp)
            .assertTouchWidthIsEqualTo(48.dp)
            .assertTouchHeightIsEqualTo(48.dp)
            .performClick()
        query.assertIsFocused()
        waitText("Hello")
    }

    @Test
    fun artifactsShowCommittedResultsWhileTheImeOffersSuggestionsForTheSameText() {
        ChatListApiFixture().use { api ->
            val fixture = ArtifactApiFixture(api)
            val committed = "Product launch"
            val searchStarted = CountDownLatch(1)
            val finishSearch = CountDownLatch(1)
            fixture.beforeCatalog = { request ->
                if (request.requestUrl?.queryParameter("keyword") == committed) {
                    searchStarted.countDown()
                    finishSearch.await()
                }
            }
            fixture.install()
            val store = ViewModelStore()
            try {
                val model = compose.runOnUiThread {
                    ArtifactCatalogModel(api.service.artifacts) { throw AssertionError(it) }
                        .also { store.put("artifacts", it) }
                }
                val ime = SearchTestIme()
                setSearchContent(ime) {
                    WorkspaceHubStandalone(
                        initialType = WorkspaceSearchType.Artifacts,
                        artifacts = model,
                        listWidth = null,
                        onClose = {},
                    )
                }

                tag("artifact_type_filter").performClick()
                text("Files").performClick()
                waitText(fixture.checklist.title)
                val query = tag("chat_search_query")
                query.performTouchInput { click() }.assertIsFocused()
                compose.waitUntil(5_000) { ime.connection != null }
                ime.runConnection { setComposingText("Product", 1) }
                query.assertTextContains("Product").assertIsFocused()
                text(fixture.checklist.title).assertIsDisplayed()
                assertNull(
                    model
                        .observeCatalog(ArtifactQuery(ArtifactFilter.Files, "Product"))
                        .value
                        .reading,
                )

                ime.runConnection { setComposingText(committed, 1) }
                query.assertTextContains(committed).assertIsFocused()
                ime.runConnection { finishComposingText() }
                val search = model.observeCatalog(ArtifactQuery(ArtifactFilter.Files, committed))
                compose.waitUntil(5_000) { search.value.reading != null }
                compose.waitForIdle()
                shadowOf(Looper.getMainLooper()).idleFor(250, TimeUnit.MILLISECONDS)
                compose.waitUntil(5_000) { searchStarted.count == 0L }
                ime.runConnection { setComposingRegion(0, committed.length) }
                finishSearch.countDown()
                waitText(fixture.summary.title)
                text(fixture.checklist.title).assertDoesNotExist()
                assertTrue(fixture.catalogQueries.contains("file" to committed))
                assertTrue(fixture.catalogQueries.none { it.second == "Product" })

                desc("Clear search").performClick()
                waitText(fixture.checklist.title)
                query.assertIsFocused()
                tag("artifact_type_filter").performClick()
                text("Files").assertIsSelected()
            } finally {
                try {
                    finishSearch.countDown()
                } finally {
                    compose.runOnUiThread { store.clear() }
                }
            }
        }
    }
}

private class SearchTestIme {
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
