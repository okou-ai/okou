@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android

import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.chat.ConfirmedChat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.DpRect
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

internal inline fun withTestMain(dispatcher: TestDispatcher, block: () -> Unit) {
    Dispatchers.setMain(dispatcher)
    try {
        block()
    } finally {
        Dispatchers.resetMain()
    }
}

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

internal fun testConfirmedChat(
    id: String = CHAT_PERSONAL,
    title: String? = "Chat",
    projectId: String? = null,
    sortAt: String = CHAT_DATE,
    createdAt: String = sortAt,
    pinnedAt: String? = null,
    pinOrder: String? = null,
    archived: Boolean = false,
    hidden: Boolean? = null,
    muted: Boolean? = false,
    selectedModel: String? = null,
    serviceTier: ChatArchiveChatThreadsItemServiceTier? = null,
): ConfirmedChat =
    ConfirmedChat(
        id = id,
        projectId = projectId,
        title = title,
        sortAt = sortAt,
        createdAt = createdAt,
        updatedAt = sortAt,
        pinnedAt = pinnedAt,
        pinOrder = pinOrder,
        archived = archived,
        hidden = hidden,
        muted = muted,
        renamedAt = null,
        selectedModel = selectedModel,
        serviceTier = serviceTier,
    )

internal class TestMotionDurationScale(private val state: MutableFloatState) : MotionDurationScale {
    constructor(initial: Float = 1f) : this(mutableFloatStateOf(initial))

    override var scaleFactor by state
}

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

    fun unmergedTag(name: String) = tag(name, useUnmergedTree = true)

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
