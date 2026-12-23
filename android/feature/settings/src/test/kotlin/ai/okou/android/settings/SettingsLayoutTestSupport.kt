package ai.okou.android.settings

import ai.okou.android.OkouTheme
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
internal abstract class SettingsLayoutFixture {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    protected fun text(
        label: String,
        substring: Boolean = false,
        useUnmergedTree: Boolean = false,
    ) = compose.onNodeWithText(label, substring = substring, useUnmergedTree = useUnmergedTree)

    protected fun desc(label: String, useUnmergedTree: Boolean = false) =
        compose.onNodeWithContentDescription(label, useUnmergedTree = useUnmergedTree)
}

internal fun ComposeTestRule.textLayouts(text: String): List<TextLayoutResult> {
    val nodes = onAllNodesWithText(text, useUnmergedTree = true)
    val count = nodes.fetchSemanticsNodes().size
    assertTrue("Expected node for '$text'", count >= 1)
    return List(count) { index ->
        val layouts = mutableListOf<TextLayoutResult>()
        nodes[index].performScrollTo().assertIsDisplayed().performSemanticsAction(
            SemanticsActions.GetTextLayoutResult,
        ) {
            assertTrue(it(layouts))
        }
        layouts.single()
    }
}

internal fun ComposeTestRule.assertNoVisualOverflow(
    vararg texts: String,
    checkExactText: Boolean = false,
) {
    for (text in texts) {
        for ((index, layout) in textLayouts(text).withIndex()) {
            if (checkExactText) assertEquals(text, layout.layoutInput.text.text)
            assertFalse(
                "Text '$text'[$index] overflowed " +
                    "(w=${layout.didOverflowWidth}, h=${layout.didOverflowHeight}, " +
                    "lines=${layout.lineCount}, size=${layout.size})",
                layout.hasVisualOverflow,
            )
        }
    }
}

internal fun <A : ComponentActivity> AndroidComposeTestRule<*, A>.assertMonogramInsideCircle(
    text: String,
    circleDp: Float = 40f,
    expectHiddenFromMergedTree: Boolean = false,
) {
    val maxAvatarPx = (circleDp * activity.resources.displayMetrics.density).toInt()
    for (layout in textLayouts(text)) {
        if (expectHiddenFromMergedTree) onNodeWithText(text).assertDoesNotExist()
        assertFalse(
            "Monogram '$text' overflowed vertically (size=${layout.size})",
            layout.didOverflowHeight,
        )
        val glyphWidth = layout.getLineRight(0) - layout.getLineLeft(0)
        assertTrue(
            "Monogram '$text' exceeded ${circleDp}dp circle " +
                "(glyphWidth=$glyphWidth, size=${layout.size}, max=$maxAvatarPx)",
            glyphWidth < maxAvatarPx &&
                layout.size.width < maxAvatarPx &&
                layout.size.height < maxAvatarPx,
        )
    }
}

internal fun ComposeContentTestRule.setScaledContent(
    widthDp: Int? = null,
    fontScale: Float? = null,
    dark: (() -> Boolean)? = null,
    content: @Composable ColumnScope.() -> Unit,
) = setContent {
    val columnModifier =
        Modifier.let { if (widthDp != null) it.width(widthDp.dp) else it }
            .verticalScroll(rememberScrollState())
            .padding(24.dp)
    val body: @Composable () -> Unit = {
        Column(
            columnModifier,
            verticalArrangement = Arrangement.spacedBy(24.dp),
            content = content,
        )
    }
    val themed: @Composable () -> Unit = {
        if (dark != null) OkouTheme(dark = dark(), content = body) else OkouTheme(content = body)
    }
    if (fontScale != null) {
        CompositionLocalProvider(
            LocalDensity provides Density(LocalDensity.current.density, fontScale),
            content = themed,
        )
    } else {
        themed()
    }
}
