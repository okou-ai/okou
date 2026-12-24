package ai.okou.android

import android.graphics.Insets
import android.provider.Settings
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.WindowInsets
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Every page's own ground fills the window behind the system bars; only its content is inset. */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp-notnight",
    application = ChatListApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class PageGroundRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun lightInboxAndSettingsGroundsRunBehindTheSystemBars() =
        assertInboxAndSettingsGrounds(inbox = Color(0xFFFCF9F8), grouped = Color(0xFFF2F2F7))

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp-night")
    fun darkInboxAndSettingsGroundsRunBehindTheSystemBars() =
        assertInboxAndSettingsGrounds(inbox = Color(0xFF353332), grouped = Color.Black)

    @Test
    fun settingsContentClearsTheStatusBarAndScrollsUnderTheGestureBar() {
        openInbox()
        compose.openChatListSettings()
        val root = compose.onRoot().getUnclippedBoundsInRoot()
        assertTrue(text("Settings").getUnclippedBoundsInRoot().top >= StatusBar)
        val page = compose.onNode(hasVerticalScroll)
        assertEquals(root.bottom, page.getUnclippedBoundsInRoot().bottom)

        page.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, 100_000f)) }
        compose.waitForIdle()
        val texts = compose.onAllNodes(hasAnyAncestor(hasVerticalScroll) and hasAnyText, true)
        val lowest =
            texts.fetchSemanticsNodes().indices.maxOf {
                texts[it].getUnclippedBoundsInRoot().bottom
            }
        assertTrue("The page ends at $lowest", lowest <= root.bottom - GestureBar)
    }

    @Test
    fun neitherASlideNorABackGestureShowsAStripAboveOrBelowThePages() {
        openInbox()
        val back = PredictiveBackGesture(compose)
        val open = desc("Settings").fetchSemanticsNode().config[SemanticsActions.OnClick].action
        compose.runWithManualClock {
            compose.runOnUiThread { assertTrue(checkNotNull(open)()) }
            // Sample the whole push, whatever its curve: both pages share the edges on the way.
            val shared =
                (1..12).count {
                    advance(32)
                    assertNoBackdrop("${it * 32} ms into the push")
                    bothPagesReachTheEdges()
                }
            assertTrue("The push was never caught between its pages", shared > 0)
        }
        text("Settings").assertIsDisplayed()
        back.start(progress = 0.5f)
        assertNoBackdrop("half-way through predictive back")
        assertTrue("Half-way through predictive back", bothPagesReachTheEdges())
        back.cancel()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp-notnight")
    fun eachPaneOfAWideWindowKeepsItsGroundToBothEdges() {
        openInbox()
        text("Personal chat").performClick()
        val pane = tag("conversation").getUnclippedBoundsInRoot().left
        val split = with(compose.density) { pane.roundToPx() }
        for ((row, colors) in edgeRows()) {
            assertEquals(
                "List pane, $row",
                setOf(Color(0xFFFCF9F8)),
                colors.take(split - 1).toSet(),
            )
            assertEquals("Detail pane, $row", setOf(Color.White), colors.drop(split).toSet())
        }
    }

    @Test
    fun launchWindowSharesTheLightPageGround() = assertLaunchWindow(Color.White, lightBars = true)

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp-night")
    fun launchWindowSharesTheDarkPageGround() =
        assertLaunchWindow(Color(0xFF242321), lightBars = false)

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp-night")
    fun searchGroundTracksTransitionAndPredictiveBack() {
        val inbox = Color(0xFF353332)
        val search = Color(0xFF242321)
        openInbox()
        assertEdges("Inbox", inbox)

        val openSearch = tag("workspace_search_entry").clickAction()
        compose.runWithManualClock {
            compose.runOnUiThread { assertTrue(openSearch()) }
            val midTransition =
                (1..8).any {
                    advance(32)
                    val pixel = edgeRows().first().second.first()
                    pixel != inbox && pixel != search
                }
            assertTrue("Search open ground never animated between Inbox and Search", midTransition)
            advance(WorkspaceSearchMotionMillis.toLong())
        }
        tag("chat_search").assertIsDisplayed()
        assertEdges("Search", search)

        val back = PredictiveBackGesture(compose)
        back.start(progress = 0.11f)
        val dragged = edgeRows().first().second.first()
        assertTrue(
            "Expected predictive back ground between $search and $inbox, saw $dragged",
            dragged != search && dragged != inbox,
        )
        assertEdges("Predictive back", dragged)
        back.cancel()
        assertEdges("Cancelled predictive back", search)

        back.start(progress = 0.11f)
        back.commit()
        tag("chat_list").assertIsDisplayed()
        assertEdges("Inbox after back", inbox)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp-night")
    fun reducedMotionSnapsSearchGroundWithoutIntermediateFrames() {
        val inbox = Color(0xFF353332)
        val search = Color(0xFF242321)
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        val setting = Settings.Global.ANIMATOR_DURATION_SCALE
        val originalScale = Settings.Global.getString(resolver, setting)
        try {
            openInbox()
            updateAndSettle { Settings.Global.putFloat(resolver, setting, 0f) }
            assertEdges("Inbox", inbox)

            val openSearch = tag("workspace_search_entry").clickAction()
            compose.runWithManualClock {
                compose.runOnUiThread { assertTrue(openSearch()) }
                repeat(3) {
                    advanceFrame()
                    val pixel = edgeRows().first().second.first()
                    assertTrue(
                        "Reduced-motion Search drew intermediate ground $pixel",
                        pixel == inbox || pixel == search,
                    )
                }
                assertEdges("Reduced-motion Search", search)
            }
            tag("chat_search").assertIsDisplayed()

            val backNode = node(hasContentDescription("Back") and inTag("chat_search"))
            val back = backNode.clickAction()
            compose.runWithManualClock {
                compose.runOnUiThread { assertTrue(back()) }
                repeat(3) {
                    advanceFrame()
                    val pixel = edgeRows().first().second.first()
                    assertTrue(
                        "Reduced-motion Inbox drew intermediate ground $pixel",
                        pixel == inbox || pixel == search,
                    )
                }
                assertEdges("Reduced-motion Inbox", inbox)
            }
            tag("chat_list").assertIsDisplayed()
        } finally {
            Settings.Global.putString(resolver, setting, originalScale)
        }
    }

    private fun assertInboxAndSettingsGrounds(inbox: Color, grouped: Color) {
        openInbox()
        assertTrue(tag("chat_list").getUnclippedBoundsInRoot().top >= StatusBar)
        assertEdges("Inbox", inbox)
        compose.openChatListSettings()
        text("Settings").assertIsDisplayed()
        assertEdges("Settings", grouped)
    }

    private fun assertEdges(page: String, ground: Color) {
        // Rows scroll under the gesture bar, so only the page's margins are bare there.
        val margin = with(compose.density) { 8.dp.roundToPx() }
        for ((row, colors) in edgeRows()) {
            val margins = colors.take(margin) + colors.takeLast(margin)
            assertEquals("$page, $row", setOf(ground), margins.toSet())
        }
        assertEquals("$page, status bar", setOf(ground), edgeRows().first().second.toSet())
    }

    /**
     * The backdrop is white, and so are the cards that cross the last row, but Settings keeps its
     * leading margin bare: once it shows at the top, it must show in the gesture bar too.
     */
    private fun assertNoBackdrop(moment: String) {
        val (top, bottom) = edgeRows().map { it.second }
        assertFalse("White in the status bar $moment", Color.White in top)
        assertNotEquals("Start of the gesture bar $moment", Color.White, bottom.first())
        if (Color(0xFFF2F2F7) in top)
            assertTrue("Settings in the gesture bar $moment", Color(0xFFF2F2F7) in bottom)
    }

    /** The scrim shades the inbox while Settings keeps its exact ground beside it. */
    private fun bothPagesReachTheEdges(): Boolean =
        edgeRows().all { (_, colors) ->
            Color(0xFFF2F2F7) in colors && colors.first() != Color(0xFFF2F2F7)
        }

    private fun edgeRows(): List<Pair<String, List<Color>>> {
        val frame = compose.onRoot().pixels()
        return listOf("first pixel row" to 0, "last pixel row" to frame.height - 1).map { (name, y)
            ->
            name to List(frame.width) { x -> frame[x, y] }
        }
    }

    private fun assertLaunchWindow(ground: Color, lightBars: Boolean) {
        val theme = ContextThemeWrapper(app, R.style.Theme_Okou).theme
        fun attribute(id: Int) =
            TypedValue().also { assertTrue(theme.resolveAttribute(id, it, true)) }.data
        assertEquals(ground.toArgb(), attribute(android.R.attr.windowBackground))
        assertEquals(lightBars, attribute(android.R.attr.windowLightStatusBar) != 0)
        assertEquals(lightBars, attribute(android.R.attr.windowLightNavigationBar) != 0)
    }

    private fun openInbox() {
        app.responseGate.countDown()
        compose.waitUntilAtLeastOneExists(hasText("Personal chat"), 10_000)
        val (top, bottom) =
            with(compose.density) { StatusBar.roundToPx() to GestureBar.roundToPx() }
        updateAndSettle {
            val status = WindowInsets.Type.statusBars()
            val navigation = WindowInsets.Type.navigationBars()
            compose.activity.window.decorView.dispatchApplyWindowInsets(
                WindowInsets.Builder()
                    .setInsets(status, Insets.of(0, top, 0, 0))
                    .setVisible(status, true)
                    .setInsets(navigation, Insets.of(0, 0, 0, bottom))
                    .setVisible(navigation, true)
                    .build(),
            )
        }
    }

    private companion object {
        val StatusBar = 28.dp
        val GestureBar = 24.dp
        val hasAnyText = SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)
        val hasVerticalScroll: SemanticsMatcher =
            hasScrollAction() and
                SemanticsMatcher.keyIsDefined(
                    SemanticsProperties.VerticalScrollAxisRange,
                )
    }
}
