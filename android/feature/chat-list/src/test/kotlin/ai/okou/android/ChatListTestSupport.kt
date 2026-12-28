@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android

import androidx.compose.runtime.*
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.DpRect
import androidx.lifecycle.*
import androidx.lifecycle.viewmodel.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

internal inline fun TestScope.runStep(action: () -> Unit) {
    action()
    runCurrent()
}

internal fun TestScope.advanceAndRun(millis: Long) {
    advanceTimeBy(millis)
    runCurrent()
}

internal inline fun TestScope.settleAfter(action: () -> Unit) {
    action()
    advanceUntilIdle()
}

internal inline fun <reified T : ViewModel> ViewModelStore.testModel(
    noinline create: CreationExtras.() -> T,
): T = ViewModelProvider(this, viewModelFactory { initializer<T>(create) })[T::class.java]

internal interface ComposeRuleFixture {
    val compose: ComposeTestRule

    fun node(matcher: SemanticsMatcher, useUnmergedTree: Boolean = false) =
        compose.onNode(matcher, useUnmergedTree = useUnmergedTree)

    fun tag(tag: String, useUnmergedTree: Boolean = false) =
        compose.onNodeWithTag(tag, useUnmergedTree = useUnmergedTree)

    fun text(label: String, substring: Boolean = false, useUnmergedTree: Boolean = false) =
        compose.onNodeWithText(label, substring = substring, useUnmergedTree = useUnmergedTree)

    fun desc(label: String, substring: Boolean = false, useUnmergedTree: Boolean = false) =
        compose.onNodeWithContentDescription(
            label,
            substring = substring,
            useUnmergedTree = useUnmergedTree,
        )

    fun unmergedText(label: String) = text(label, useUnmergedTree = true)

    fun assertDisplayed(vararg labels: String) = labels.forEach { text(it).assertIsDisplayed() }

    fun assertMissing(vararg labels: String) = labels.forEach { text(it).assertDoesNotExist() }

    fun advance(millis: Long) = compose.mainClock.advanceTimeBy(millis)

    fun advanceAndSettle(millis: Long) {
        advance(millis)
        compose.waitForIdle()
    }

    fun nextFrameAndSettle() {
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
    }

    fun <T> onIdle(block: () -> T): T = compose.runOnIdle(block)

    fun updateAndSettle(action: () -> Unit) {
        compose.runOnIdle(action)
        compose.waitForIdle()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal abstract class ContentComposeFixture : ComposeRuleFixture {
    @get:Rule override val compose = createComposeRule()
}

internal fun ComposeContentTestRule.setOkouContent(
    dark: Boolean = false,
    content: @Composable () -> Unit,
) = setContent { OkouTheme(dark = dark, content = content) }

internal inline fun ComposeTestRule.runWithManualClock(block: () -> Unit) {
    mainClock.autoAdvance = false
    try {
        block()
    } finally {
        mainClock.autoAdvance = true
    }
}

internal fun SemanticsNodeInteraction.bounds(): DpRect = getUnclippedBoundsInRoot()

internal fun SemanticsNodeInteraction.pixels() = captureToImage().toPixelMap()

internal fun SemanticsNodeInteraction.displayedBounds(): DpRect = assertIsDisplayed().bounds()
