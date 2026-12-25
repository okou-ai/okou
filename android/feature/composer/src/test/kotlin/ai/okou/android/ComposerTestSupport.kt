@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android

import ai.okou.android.chat.AttachmentMetadataProvider
import ai.okou.android.chat.DraftComposerFixture
import android.content.ContentResolver
import android.content.Context
import android.content.pm.ProviderInfo
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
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
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.waitUntilDoesNotExist
import androidx.compose.ui.test.waitUntilExactlyOneExists
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.DpRect
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowDialog

internal const val MentionDeviceId = "ab825eac-e009-4291-bcc9-79653f4d0a79"
internal const val MentionArtifactId = "eee10041-b45f-47fe-8ca1-ac72f3f67c90"

internal fun parseJsonObject(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

internal object ComposerTemplateFixture {
    const val CustomId = "94275ba7-29a4-41c4-8248-b623171b1301"

    const val Workspace =
        """[{
      "id":"$CustomId","title":"周报","kind":"document","ownerDisplayName":"Lin",
      "sourceFilename":"report.docx","coverUrl":"https://example.org/private?token=temporary",
      "visibility":"organization","ownerUserId":"user","canManage":false,
      "coverHasMorePages":false,"pageCount":1,"previewAssets":[],
      "createdAt":"2026-01-01T00:00:00Z","updatedAt":"2026-01-01T00:00:00Z"
    }]"""

    private fun style(id: String) =
        """{
      "slug":"$id","title":"$id","illustrationStyleId":"style:$id","width":800,"height":800,
      "previewImages":[],"previewImage":"cover","cardPreviewImage":"cover"
    }"""

    val Builtins =
        """{
      "presentations":[{
        "slug":"ambient-review","title":"Ambient Weekly Review","templateId":"deck:review",
        "embedUrl":"https://example.org/deck","previewImage":"cover","previewImages":[],
        "slideCount":3,"cardPreviewImage":"cover","colorSystemId":"color-system:ink",
        "cardPreviewImagesByTheme":{"warm-sand":"sand","ink":"ink"}
      }],
      "documents":[{
        "id":"doc:brief","slug":"brief","title":"Project brief","description":"Product",
        "category":"report","previewImageUrl":"image","previewPages":[]
      }],
      "illustrations":[${style("Watercolor")}],"posters":[${style("Poster")}],
      "technicalImages":[${style("Blueprint")}],"productMaterialImages":[${style("Product")}],
      "websites":[{
        "id":"site:landing","slug":"landing","title":"Landing page","description":"Site",
        "templateId":"internal","previewUrl":"https://example.org/site","previewImageUrl":"image"
      }],
      "workflows":[{
        "id":"flow:daily","title":"Daily digest","description":"Daily","shortDescription":"Daily",
        "category":"productivity","connectorSlugs":["calendar"]
      }]
    }"""
}

internal fun ViewModelStore.viewModelScopeJobs(): List<Job> =
    keys().mapNotNull { key -> get(key)?.viewModelScope?.coroutineContext?.get(Job) }

internal suspend fun TestScope.drainScopeJobs(jobs: Iterable<Job>) {
    val active = jobs.filterNot(Job::isCompleted)
    if (active.isEmpty()) {
        runCurrent()
        return
    }
    withContext(NonCancellable) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (active.any { !it.isCompleted } && System.nanoTime() < deadline) {
            runCurrent()
            if (active.any { !it.isCompleted }) withContext(Dispatchers.Default) { delay(10) }
        }
        runCurrent()
    }
}

private const val FOCUS_OUTLINE_COLOR_TOLERANCE = 1.01f / 255f

internal fun isColorClose(
    actual: Color,
    expected: Color,
    tolerance: Float = FOCUS_OUTLINE_COLOR_TOLERANCE,
): Boolean =
    abs(expected.red - actual.red) <= tolerance &&
        abs(expected.green - actual.green) <= tolerance &&
        abs(expected.blue - actual.blue) <= tolerance &&
        abs(expected.alpha - actual.alpha) <= tolerance

internal fun testInputModeManager(
    mode: () -> InputMode,
    acceptRequests: (InputMode) -> Boolean = { it == mode() },
): InputModeManager =
    object : InputModeManager {
        override val inputMode: InputMode
            get() = mode()

        override fun requestInputMode(inputMode: InputMode) = acceptRequests(inputMode)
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

internal fun <T : ViewModel> ViewModelStore.own(key: String, model: T): T = model.also {
    put(key, it)
}

internal fun AndroidComposeTestRule<*, *>.withViewModelStore(block: (ViewModelStore) -> Unit) {
    val store = ViewModelStore()
    try {
        block(store)
    } finally {
        runOnUiThread { store.clear() }
    }
}

internal class TestMotionDurationScale(private val state: MutableFloatState) : MotionDurationScale {
    constructor(initial: Float = 1f) : this(mutableFloatStateOf(initial))

    override var scaleFactor by state
}

internal class TestImeController {
    @Volatile
    var connection: InputConnection? = null
        private set

    fun compose(text: String) = assertTrue(checkNotNull(connection).setComposingText(text, 1))

    fun commit(text: String) = assertTrue(checkNotNull(connection).commitText(text, 1))

    val interceptor = PlatformTextInputInterceptor { request, _ ->
        connection = request.createInputConnection(EditorInfo())
        try {
            awaitCancellation()
        } finally {
            connection = null
        }
    }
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

    fun partialText(label: String) = text(label, substring = true)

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

    fun SemanticsNodeInteraction.assertRawDraft(expected: String) =
        assertEquals(expected, fetchSemanticsNode().config[SemanticsProperties.InputText].text)

    fun SemanticsNodeInteraction.selectNextSuggestion() = performKeyInput {
        pressKey(Key.DirectionDown)
        pressKey(Key.Enter)
    }

    fun pressDialogBack() = compose.runOnIdle {
        val dialog = checkNotNull(ShadowDialog.getLatestDialog()) as ComponentDialog
        dialog.onBackPressedDispatcher.onBackPressed()
    }

    fun clickBack() {
        desc("Back").performClick()
    }

    // Dispatch all taps before a modal window or a recomposition can intercept the next one.
    fun clickBeforeNextFrame(vararg actions: SemanticsNodeInteraction) {
        val clicks = actions.map { it.clickAction() }
        compose.runOnIdle { clicks.forEach { click -> assertTrue(click()) } }
    }

    fun assertMissing(vararg labels: String) = labels.forEach { text(it).assertDoesNotExist() }

    fun assertDisplayed(vararg labels: String) = labels.forEach { text(it).assertIsDisplayed() }

    fun assertDisplayedWithout(visible: String, vararg absent: String) {
        text(visible).assertIsDisplayed()
        assertMissing(*absent)
    }

    fun SemanticsNodeInteraction.clickAndSettle() {
        performClick()
        compose.waitForIdle()
    }

    fun advance(millis: Long) = compose.mainClock.advanceTimeBy(millis)

    fun advanceFrame() = compose.mainClock.advanceTimeByFrame()

    fun advanceAndSettle(millis: Long) {
        advance(millis)
        compose.waitForIdle()
    }

    fun nextFrameAndSettle() {
        advanceFrame()
        compose.waitForIdle()
    }

    fun nodeCount(matcher: SemanticsMatcher, useUnmergedTree: Boolean = false) =
        compose.onAllNodes(matcher, useUnmergedTree = useUnmergedTree).fetchSemanticsNodes().size

    fun hasAny(matcher: SemanticsMatcher, useUnmergedTree: Boolean = false) =
        nodeCount(matcher, useUnmergedTree) != 0

    @OptIn(ExperimentalTestApi::class)
    fun waitExists(
        matcher: SemanticsMatcher,
        timeoutMillis: Long = 10_000,
        useUnmergedTree: Boolean = false,
    ) = compose.waitUntilExactlyOneExists(matcher, timeoutMillis, useUnmergedTree = useUnmergedTree)

    fun waitTag(tag: String, timeoutMillis: Long = 10_000) =
        waitExists(hasTestTag(tag), timeoutMillis)

    fun waitDesc(label: String, timeoutMillis: Long = 10_000) =
        waitExists(hasContentDescription(label), timeoutMillis)

    @OptIn(ExperimentalTestApi::class)
    fun waitGone(matcher: SemanticsMatcher, timeoutMillis: Long = 10_000) =
        compose.waitUntilDoesNotExist(matcher, timeoutMillis)

    fun waitAny(matcher: SemanticsMatcher, timeoutMillis: Long = 10_000) =
        compose.waitUntil(timeoutMillis) { hasAny(matcher) }

    fun <T> onIdle(block: () -> T): T = compose.runOnIdle(block)

    fun TestImeController.runConnection(action: InputConnection.() -> Boolean) = onIdle {
        assertTrue(checkNotNull(connection).action())
    }

    fun updateAndSettle(action: () -> Unit) {
        compose.runOnIdle(action)
        compose.waitForIdle()
    }

    fun waitIdle(timeoutMillis: Long = 10_000, condition: () -> Boolean) =
        compose.waitUntil(timeoutMillis) { compose.runOnIdle(condition) }

    fun waitIdle(description: String, timeoutMillis: Long = 10_000, condition: () -> Boolean) =
        compose.waitUntil(description, timeoutMillis) { compose.runOnIdle(condition) }
}

internal fun ComposeRuleFixture.waitMainIdle(
    timeoutMillis: Long = 10_000,
    condition: () -> Boolean,
) =
    compose.waitUntil(timeoutMillis) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

internal fun ComposeRuleFixture.waitMainIdle(
    conditionDescription: String,
    timeoutMillis: Long = 10_000,
    condition: () -> Boolean,
) =
    compose.waitUntil(conditionDescription, timeoutMillis) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal abstract class ContentComposeFixture : ComposeRuleFixture {
    @get:Rule override val compose = createComposeRule()
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal abstract class AppFilesFixture {
    @get:Rule val temporary = TemporaryFolder()
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal abstract class ActivityFileFixture : ComposeRuleFixture, DraftComposerFixture {
    override val draftContext
        get() = compose.activity

    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule override val temporary = TemporaryFolder()
}

internal fun AndroidComposeTestRule<*, *>.pressSystemBack() = runOnIdle {
    activity.onBackPressedDispatcher.onBackPressed()
}

internal fun ComposeContentTestRule.setOkouContent(
    dark: Boolean = false,
    content: @Composable () -> Unit,
) = setContent { OkouTheme(dark = dark, content = content) }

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

internal fun inTag(tag: String) = hasAnyAncestor(hasTestTag(tag))

internal fun stateDesc(value: String) =
    SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, value)

internal fun SemanticsNodeInteraction.scrollAndClick() = performScrollTo().performClick()

internal fun SemanticsNodeInteraction.scrollAndAssertDisplayed() =
    performScrollTo().assertIsDisplayed()

internal fun SemanticsNodeInteraction.assertEnabledAndClick() = assertIsEnabled().performClick()

internal fun SemanticsNodeInteraction.assertDisplayedAndClick() = assertIsDisplayed().performClick()

internal fun SemanticsNodeInteraction.assertDisplayedAndFocused() =
    assertIsDisplayed().assertIsFocused()

internal fun SemanticsNodeInteraction.assertDisplayedAndEnabled() =
    assertIsDisplayed().assertIsEnabled()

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

internal fun SemanticsNodeInteraction.press(key: Key): SemanticsNodeInteraction = performKeyInput {
    pressKey(key)
}

internal fun SemanticsNodeInteraction.selectionRange(): TextRange =
    fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange]

private fun SemanticsNodeInteraction.clickAction(): () -> Boolean =
    checkNotNull(fetchSemanticsNode().config[SemanticsActions.OnClick].action)

internal fun ComposeContentTestRule.setSystemThemedContent(content: @Composable () -> Unit) =
    setContent {
        OkouTheme(content = content)
    }

internal inline fun <A : ComponentActivity> AndroidComposeTestRule<ActivityScenarioRule<A>, A>
    .withKeyboardInput(recreate: Boolean = true, block: () -> Unit) =
    withTouchMode(false) {
        if (recreate) activityRule.scenario.recreate()
        block()
    }

internal fun SemanticsNodeInteraction.textLayoutResult(): TextLayoutResult {
    val layouts = mutableListOf<TextLayoutResult>()
    performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
    return layouts.single()
}

internal fun PixelMap.containsColor(expected: Color, tolerance: Float = 0.02f): Boolean =
    countColor(expected, tolerance) > 0

internal fun PixelMap.countColor(expected: Color, tolerance: Float = 0.02f): Int {
    var matches = 0
    for (y in 0 until height) {
        for (x in 0 until width) {
            val pixel = this[x, y]
            if (
                abs(pixel.red - expected.red) <= tolerance &&
                    abs(pixel.green - expected.green) <= tolerance &&
                    abs(pixel.blue - expected.blue) <= tolerance &&
                    abs(pixel.alpha - expected.alpha) <= tolerance
            ) {
                matches++
            }
        }
    }
    return matches
}

internal fun httpStatusResponse(code: Int, retryAfter: String? = null): MockResponse =
    MockResponse().setResponseCode(code).apply {
        if (retryAfter != null) setHeader("Retry-After", retryAfter)
    }

internal fun testPopupWindows() =
    WindowInspector.getGlobalWindowViews().filter {
        (it.layoutParams as? WindowManager.LayoutParams)?.type ==
            WindowManager.LayoutParams.TYPE_APPLICATION_SUB_PANEL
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

internal fun runAllCleanups(vararg cleanups: () -> Unit) = runAllCleanups(cleanups.asList())

internal fun runAllCleanups(cleanups: Iterable<() -> Unit>) {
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

internal fun runWithCleanups(vararg cleanups: () -> Unit, block: () -> Unit) {
    var testError: Throwable? = null
    try {
        block()
    } catch (error: Throwable) {
        testError = error
        throw error
    } finally {
        var cleanupError: Throwable? = null
        for (step in cleanups) {
            try {
                step()
            } catch (error: Throwable) {
                if (cleanupError == null) cleanupError = error
                else cleanupError.addSuppressed(error)
            }
        }
        val primary = testError
        if (primary != null) {
            cleanupError?.let(primary::addSuppressed)
        } else {
            cleanupError?.let { throw it }
        }
    }
}

internal fun registerTestContentProvider(
    context: Context,
    authority: String,
    path: String,
    displayName: String?,
    mimeType: String?,
    bytes: ByteArray,
    contentResolver: ContentResolver = context.contentResolver,
): Uri =
    registerCountingContentProvider(
            context = context,
            authority = authority,
            path = path,
            displayName = displayName,
            mimeType = mimeType,
            bytes = bytes,
            contentResolver = contentResolver,
        )
        .first

internal fun registerCountingContentProvider(
    context: Context,
    authority: String,
    path: String,
    displayName: String?,
    mimeType: String?,
    bytes: ByteArray,
    streamTypes: Array<String>? = null,
    contentResolver: ContentResolver = context.contentResolver,
): Pair<Uri, AttachmentMetadataProvider> {
    val uri = Uri.parse("content://$authority/$path")
    val provider =
        AttachmentMetadataProvider(mimeType, displayName, bytes.size.toLong(), streamTypes)
    provider.attachInfo(context, ProviderInfo().apply { this.authority = authority })
    ShadowContentResolver.registerProviderInternal(authority, provider)
    shadowOf(contentResolver).registerInputStream(uri, bytes.inputStream())
    return uri to provider
}

internal fun verifySavedState(activity: ComponentActivity) {
    val saved = Bundle()
    val previousState = activity.lifecycle.currentState
    try {
        InstrumentationRegistry.getInstrumentation()
            .callActivityOnSaveInstanceState(activity, saved)
    } finally {
        (activity.lifecycle as? LifecycleRegistry)?.currentState = previousState
    }
    ai.okou.android.state.SavedStatePolicy.verify(saved)
}
