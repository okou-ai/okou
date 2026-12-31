@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android

import android.content.Context
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableFloatState
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpRect
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.rules.ActivityScenarioRule
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

internal const val WORKFLOW_RELEASE = "a1111111-1111-4111-8111-111111111111"
internal val WorkspaceKeyboardInputModeManager = keyboardInputModeManager()

internal fun parseJsonObject(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

internal fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content

internal fun RecordedRequest.jsonBody(): JsonObject = parseJsonObject(body.clone().readUtf8())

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

internal inline fun <T> TestScope.expectAfter(millis: Long, expectation: () -> T): T {
    advanceAndRun(millis)
    return expectation()
}

internal fun ViewModelStore.viewModelScopeJobs(): List<Job> =
    keys().mapNotNull { key -> get(key)?.viewModelScope?.coroutineContext?.get(Job) }

internal fun runAllCleanups(vararg cleanups: () -> Unit) {
    val failures = mutableListOf<Throwable>()
    for (cleanup in cleanups) {
        try {
            cleanup()
        } catch (error: Throwable) {
            failures += error
        }
    }
    MultipleFailureException.assertEmpty(failures)
}

internal interface ComposeRuleFixture {
    val compose: ComposeTestRule

    fun node(matcher: SemanticsMatcher, useUnmergedTree: Boolean = false) =
        compose.onNode(matcher, useUnmergedTree = useUnmergedTree)

    fun unmergedNode(matcher: SemanticsMatcher) = node(matcher, useUnmergedTree = true)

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

    fun clickThrough(vararg labels: String) {
        for (label in labels) text(label).performClick()
    }

    fun clickThrough(vararg nodes: SemanticsNodeInteraction) {
        for (node in nodes) node.performClick()
    }

    fun awaitLabel(label: String, timeoutMillis: Long = 10_000) =
        awaitMatch(hasText(label), timeoutMillis)

    fun awaitDescription(label: String, timeoutMillis: Long = 10_000) =
        awaitMatch(hasContentDescription(label), timeoutMillis)

    fun awaitMatch(
        matcher: SemanticsMatcher,
        timeoutMillis: Long = 10_000,
        useUnmergedTree: Boolean = false,
    ): SemanticsNodeInteraction {
        waitExists(matcher, timeoutMillis, useUnmergedTree)
        return node(matcher, useUnmergedTree)
    }

    fun str(@StringRes id: Int, vararg args: Any): String =
        ApplicationProvider.getApplicationContext<Context>().getString(id, *args)

    fun assertMissing(vararg labels: String) = labels.forEach { text(it).assertDoesNotExist() }

    fun assertDisplayed(vararg labels: String) = labels.forEach { text(it).assertIsDisplayed() }

    fun assertDisplayedWithout(visible: String, vararg absent: String) {
        text(visible).assertIsDisplayed()
        assertMissing(*absent)
    }

    fun assertDisplayedWithout(
        visible: SemanticsNodeInteraction,
        vararg absent: SemanticsNodeInteraction,
    ) {
        visible.assertIsDisplayed()
        assertMissing(*absent)
    }

    fun advance(millis: Long) = compose.mainClock.advanceTimeBy(millis)

    fun advanceAndSettle(millis: Long) {
        advance(millis)
        compose.waitForIdle()
    }

    @OptIn(ExperimentalTestApi::class)
    fun waitExists(
        matcher: SemanticsMatcher,
        timeoutMillis: Long = 10_000,
        useUnmergedTree: Boolean = false,
    ) = compose.waitUntilExactlyOneExists(matcher, timeoutMillis, useUnmergedTree = useUnmergedTree)

    fun <T> onIdle(block: () -> T): T = compose.runOnIdle(block)

    fun waitIdle(timeoutMillis: Long = 10_000, condition: () -> Boolean) =
        compose.waitUntil(timeoutMillis) { compose.runOnIdle(condition) }

    fun waitIdle(description: String, timeoutMillis: Long = 10_000, condition: () -> Boolean) =
        compose.waitUntil(description, timeoutMillis) { compose.runOnIdle(condition) }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal abstract class ActivityComposeFixture : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal abstract class ContentComposeFixture : ComposeRuleFixture {
    @get:Rule override val compose = createComposeRule()
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal abstract class ActivityFileFixture : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()
}

internal fun ComposeContentTestRule.setOkouContent(
    dark: Boolean = false,
    content: @Composable () -> Unit,
) = setContent { OkouTheme(dark = dark, content = content) }

internal fun ComposeContentTestRule.setSystemThemedContent(content: @Composable () -> Unit) =
    setContent {
        OkouTheme(content = content)
    }

internal inline fun ComposeTestRule.runWithManualClock(block: () -> Unit) =
    runWithManualClockResult(block)

internal inline fun <T> ComposeTestRule.runWithManualClockResult(block: () -> T): T {
    mainClock.autoAdvance = false
    return try {
        block()
    } finally {
        mainClock.autoAdvance = true
    }
}

internal inline fun <A : ComponentActivity> AndroidComposeTestRule<ActivityScenarioRule<A>, A>
    .withKeyboardInput(recreate: Boolean = true, block: () -> Unit) =
    withTouchMode(false) {
        if (recreate) activityRule.scenario.recreate()
        block()
    }

internal inline fun withTestFontScale(
    scale: Float,
    noinline recreate: (() -> Unit)? = null,
    block: () -> Unit,
) {
    val previous = RuntimeEnvironment.getFontScale()
    try {
        RuntimeEnvironment.setFontScale(scale)
        recreate?.invoke()
        block()
    } finally {
        RuntimeEnvironment.setFontScale(previous)
    }
}

internal fun testPngBytes(width: Int = 2, height: Int = 2, color: Int? = null): ByteArray {
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    try {
        if (color != null) bitmap.eraseColor(color)
        return ByteArrayOutputStream().use { output ->
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            output.toByteArray()
        }
    } finally {
        bitmap.recycle()
    }
}

/** Simulate the Android recomposer publishing the system scale on first access. */
internal class InitialSystemScale(private val scale: MutableFloatState, private val system: Float) :
    MotionDurationScale {
    private var observing = false

    override val scaleFactor: Float
        get() {
            if (!observing) {
                scale.floatValue = system
                observing = true
            }
            return scale.floatValue
        }
}

internal fun assertExists(vararg nodes: SemanticsNodeInteraction) = nodes.forEach {
    it.assertExists()
}

internal fun assertDisplayed(vararg nodes: SemanticsNodeInteraction) = nodes.forEach {
    it.assertIsDisplayed()
}

internal fun assertMissing(vararg nodes: SemanticsNodeInteraction) = nodes.forEach {
    it.assertDoesNotExist()
}

internal fun SemanticsNodeInteraction.assertDisplayedAndFocused() =
    assertIsDisplayed().assertIsFocused()

internal fun SemanticsNodeInteraction.pixels() = captureToImage().toPixelMap()

internal fun SemanticsNodeInteraction.bounds(): DpRect = getUnclippedBoundsInRoot()

internal fun SemanticsNodeInteraction.displayedBounds(): DpRect = assertIsDisplayed().bounds()

internal fun SemanticsNodeInteraction.focus(
    assertSuccess: Boolean = true,
): SemanticsNodeInteraction =
    if (assertSuccess) {
        performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
    } else {
        performSemanticsAction(SemanticsActions.RequestFocus)
    }

internal fun SemanticsNodeInteraction.textLayoutResult(): TextLayoutResult {
    val layouts = mutableListOf<TextLayoutResult>()
    performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
    return layouts.single()
}
