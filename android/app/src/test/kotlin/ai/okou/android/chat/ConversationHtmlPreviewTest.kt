package ai.okou.android.chat

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import android.util.AndroidRuntimeException
import android.webkit.WebView
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layoutBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class ConversationHtmlPreviewTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun readyCardCanResizeWhileOtherVisibleCardsAreStillWaitingToMount() {
        val viewport = ConversationHtmlViewport(LazyListState()) { error("Unexpected startup") }
        val dispatcher = StandardTestDispatcher()
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(dispatcher + clock)
        var time = 0L
        fun frame() {
            dispatcher.scheduler.runCurrent()
            time += 16_000_000L
            clock.sendFrame(time)
            dispatcher.scheduler.runCurrent()
        }
        try {
            var mounts = 0
            repeat(3) {
                scope.launch {
                    viewport.awaitMount()
                    mounts++
                }
            }
            frame()
            assertEquals(1, mounts)

            // The first document becomes drawable with two other mounts already waiting.
            var resized = 0
            repeat(2) {
                scope.launch {
                    viewport.awaitResize()
                    resized++
                }
            }
            frame()
            assertEquals(1, resized)
            assertEquals(2, mounts)
            frame()
            assertEquals(2, resized)
            assertEquals(3, mounts)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun denseReplyStartsAsSoonAsScrollingStopsAndMountsOnlyTheVisibleBlock() {
        val list = LazyListState()
        val active = mutableStateOf(false)
        val stopped = CompletableDeferred<Unit>()
        val startup = CompletableDeferred<Boolean>()
        var starts = 0
        val viewport =
            ConversationHtmlViewport(list) {
                starts++
                startup
            }
        compose.setContent {
            OkouTheme(dark = false) {
                LaunchedEffect(list) { list.scroll { stopped.await() } }
                CompositionLocalProvider(
                    LocalDestinationInteractive provides active.value,
                    LocalHtmlViewport provides viewport,
                ) {
                    LazyColumn(
                        modifier =
                            Modifier.width(260.dp).height(80.dp).layoutBounds(viewport.bounds),
                        state = list,
                        reverseLayout = true,
                    ) {
                        item {
                            Column {
                                repeat(12) { index ->
                                    ConversationHtmlPreview(
                                        ConversationCodeSource(
                                            "html-preview",
                                            "<p>$index</p>",
                                            closed = true,
                                        ),
                                        "reply/$index",
                                        null,
                                        Modifier,
                                    ) {
                                        error("Unexpected source fallback")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        compose.onAllNodesWithTag("conversation_html_placeholder").assertCountEquals(12)
        compose.runOnIdle {
            assertTrue(list.isScrollInProgress)
            active.value = true
        }
        compose.runOnIdle {
            assertEquals(0, starts)
            stopped.complete(Unit)
        }
        compose.runOnIdle {
            assertFalse(list.isScrollInProgress)
            assertEquals(1, starts)
        }
        compose.onNodeWithTag("conversation_html_preview").assertDoesNotExist()
        compose.runOnIdle { startup.complete(true) }
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_html_preview"), 5_000)
        compose.onAllNodesWithTag("conversation_html_preview").assertCountEquals(1)
    }

    @Test
    fun briefPassCancelsLoadingButSustainedVisibilityMountsBeforeScrollEnds() {
        val list = LazyListState()
        var started = false
        val viewport =
            ConversationHtmlViewport(list) {
                started = true
                CompletableDeferred(true)
            }
        val enter = CompletableDeferred<Unit>()
        val leave = CompletableDeferred<Unit>()
        val returnToCard = CompletableDeferred<Unit>()
        val stop = CompletableDeferred<Unit>()
        compose.setContent {
            OkouTheme(dark = false) {
                LaunchedEffect(list) {
                    list.scroll {
                        enter.await()
                        scrollBy(1000f)
                        leave.await()
                        scrollBy(-1000f)
                        returnToCard.await()
                        scrollBy(1000f)
                        stop.await()
                    }
                }
                CompositionLocalProvider(LocalHtmlViewport provides viewport) {
                    LazyColumn(
                        modifier =
                            Modifier.width(260.dp).height(80.dp).layoutBounds(viewport.bounds),
                        state = list,
                    ) {
                        item {
                            Column {
                                Spacer(Modifier.height(120.dp))
                                ConversationHtmlPreview(
                                    ConversationCodeSource(
                                        "html-preview",
                                        "<p>Card</p>",
                                        closed = true,
                                    ),
                                    "reply",
                                    null,
                                    Modifier,
                                ) {
                                    error("Unexpected source fallback")
                                }
                            }
                        }
                    }
                }
            }
        }
        compose.onNodeWithTag("conversation_html_placeholder").assertIsNotDisplayed()
        compose.mainClock.autoAdvance = false
        try {
            enter.complete(Unit)
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithTag("conversation_html_placeholder").assertIsDisplayed()
            compose.mainClock.advanceTimeBy(48)
            leave.complete(Unit)
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithTag("conversation_html_placeholder").assertIsNotDisplayed()
            compose.mainClock.advanceTimeBy(192)
            compose.runOnIdle { assertFalse(started) }
            returnToCard.complete(Unit)
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithTag("conversation_html_placeholder").assertIsDisplayed()
            compose.mainClock.advanceTimeBy(192)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_html_preview"), 5_000)
        compose.runOnIdle {
            assertTrue(list.isScrollInProgress)
            stop.complete(Unit)
        }
    }

    @Test
    fun restoringHeightRequiresTheSameWidthAndContentAndStartupFailureShowsSource() {
        val initial = "<p>Original</p>"
        val source = mutableStateOf(initial)
        val width = mutableStateOf(200.dp)
        val startup = CompletableDeferred<Boolean>()
        compose.setContent {
            OkouTheme(dark = false) {
                val density = LocalDensity.current
                val viewport = remember {
                    ConversationHtmlViewport(LazyListState()) { startup }
                        .also { viewport ->
                            with(density) {
                                viewport.heights.put(
                                    HtmlSizeKey("reply", initial.hashCode(), 200.dp.roundToPx()),
                                    128.dp.roundToPx(),
                                )
                            }
                        }
                }
                CompositionLocalProvider(LocalHtmlViewport provides viewport) {
                    Box(Modifier.width(width.value).layoutBounds(viewport.bounds)) {
                        ConversationHtmlPreview(
                            ConversationCodeSource("html-preview", source.value, closed = true),
                            "reply",
                            null,
                            Modifier,
                        ) {
                            Text(source.value)
                        }
                    }
                }
            }
        }
        val slot = compose.onNodeWithTag("conversation_html_placeholder")
        slot.assertHeightIsEqualTo(128.dp)
        compose.runOnIdle { width.value = 160.dp }
        slot.assertHeightIsEqualTo(96.dp)
        compose.runOnIdle { width.value = 200.dp }
        slot.assertHeightIsEqualTo(128.dp)
        compose.runOnIdle { source.value = "<p>Updated</p>" }
        slot.assertHeightIsEqualTo(96.dp)
        compose.runOnIdle { startup.complete(false) }
        compose.waitUntilExactlyOneExists(hasText("<p>Updated</p>"), 5_000)
        compose.onNodeWithText("<p>Updated</p>").assertIsDisplayed()
        slot.assertDoesNotExist()
        compose.onNodeWithTag("conversation_html_preview").assertDoesNotExist()
    }

    @Test
    @Config(shadows = [MissingWebViewProvider::class])
    fun missingSystemProviderKeepsTheReplyReadableAsCode() {
        val enabled = mutableStateOf(true)
        compose.setContent {
            OkouTheme(dark = false) {
                val context = LocalContext.current
                val viewport = remember {
                    ConversationHtmlViewport(LazyListState()) { startChatWebView(context) }
                }
                val active = viewport.takeIf { enabled.value }
                CompositionLocalProvider(LocalHtmlViewport provides active) {
                    Box(Modifier.width(260.dp).height(200.dp).layoutBounds(viewport.bounds)) {
                        HistoryMarkdown(
                            source = "```html-preview\n<p>Sales</p>\n```",
                            style = MaterialTheme.typography.bodyLarge,
                            artifacts = null,
                            messageId = "reply",
                            artifactTurnKey = "reply",
                            actionContext =
                                ConversationActionContext("thread", htmlPreviewEnabled = true),
                        )
                    }
                }
            }
        }
        fun assertSourceOnly() {
            compose.onNodeWithText("<p>Sales</p>", substring = true).assertIsDisplayed()
            compose.onNodeWithTag("conversation_html_placeholder").assertDoesNotExist()
            compose.onNodeWithTag("conversation_html_preview").assertDoesNotExist()
        }
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_code_card"), 5_000)
        assertSourceOnly()
        // Withdraw the viewport while the previous enabled Markdown layout is still on screen.
        compose.runOnIdle { enabled.value = false }
        assertSourceOnly()
    }

    @Test
    fun onlyTwoRecentlyHiddenDrawnPagesSurviveAndEvictionPreservesHeight() {
        val viewport = ConversationHtmlViewport(LazyListState()) { error("Unexpected startup") }
        fun card(managed: Boolean = false, drawn: Boolean = true) =
            HtmlCard(320).apply {
                visibility(true, viewport)
                page = HtmlPage("<p>OK</p>", managed).also { it.shown = drawn }
                visibility(false, viewport)
            }

        val first = card()
        val second = card()
        val page = checkNotNull(first.page)
        first.visibility(true, viewport)
        assertSame(page, first.page)
        first.visibility(false, viewport)
        assertNull(card(managed = true).page)
        assertNull(card(drawn = false).page)
        assertSame(page, first.page)
        checkNotNull(second.page)
        card()
        assertNull(second.page)
        assertEquals(320, second.height)
        assertSame(page, first.page)
    }
}

@Implements(WebView::class)
class MissingWebViewProvider {
    companion object {
        @JvmStatic
        @Implementation
        fun getWebViewClassLoader(): ClassLoader = throw AndroidRuntimeException("Missing provider")
    }
}
