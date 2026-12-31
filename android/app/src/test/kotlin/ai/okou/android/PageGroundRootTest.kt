package ai.okou.android

import android.graphics.Insets
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.WindowInsets
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*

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
    fun launchWindowSharesTheLightPageGround() = assertLaunchWindow(Color.White, lightBars = true)

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp-night")
    fun launchWindowSharesTheDarkPageGround() =
        assertLaunchWindow(Color(0xFF242321), lightBars = false)

    private fun assertInboxAndSettingsGrounds(inbox: Color, grouped: Color) {
        openInbox()
        assertTrue(tag("chat_list").bounds().top >= StatusBar)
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
                SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
    }
}
