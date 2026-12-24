package ai.okou.android

import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.WorkspaceEntryModels
import ai.okou.android.chat.ChatListFilter
import ai.okou.android.chat.ChatListScreen
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatManagement
import ai.okou.android.chat.ChatManagementPanel
import ai.okou.android.chat.ChatRowAction
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ForYouEntry
import ai.okou.android.chat.ProjectExpansionModel
import ai.okou.android.push.NotificationDestination
import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Insets
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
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
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.TextUnit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.ext.junit.rules.ActivityScenarioRule
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

internal class TestBrowser {
    private val opened = mutableListOf<Intent>()
    var failure: RuntimeException? = null

    @Composable
    fun launcher(): Context {
        val context = LocalContext.current
        return remember(context) {
            object : ContextWrapper(context) {
                override fun startActivity(intent: Intent, options: Bundle?) {
                    failure?.let { throw it }
                    opened += intent
                }
            }
        }
    }

    fun assertCustomTab(url: String) {
        val intent = opened.single()
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(url, intent.dataString)
        assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
        assertNull(intent.`package`)
    }
}

internal fun prepareTestApplicationPermissions(app: Application) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        // Robolectric does not auto-grant Core's signature self-permission on API < 33.
        shadowOf(app)
            .grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
    }
}

internal interface ComposeRuleFixture {
    val compose: ComposeTestRule

    fun node(
        matcher: SemanticsMatcher,
        useUnmergedTree: Boolean = false,
    ) = compose.onNode(matcher, useUnmergedTree = useUnmergedTree)

    fun unmergedNode(matcher: SemanticsMatcher) = node(matcher, useUnmergedTree = true)

    fun tag(tag: String, useUnmergedTree: Boolean = false) =
        compose.onNodeWithTag(tag, useUnmergedTree = useUnmergedTree)

    fun text(
        label: String,
        substring: Boolean = false,
        useUnmergedTree: Boolean = false,
    ) = compose.onNodeWithText(label, substring = substring, useUnmergedTree = useUnmergedTree)

    fun desc(
        label: String,
        substring: Boolean = false,
        useUnmergedTree: Boolean = false,
    ) =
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

    fun awaitTagNode(name: String, timeoutMillis: Long = 10_000) =
        awaitMatch(hasTestTag(name), timeoutMillis)

    fun awaitDescription(label: String, timeoutMillis: Long = 10_000) =
        awaitMatch(hasContentDescription(label), timeoutMillis)

    fun clickThrough(vararg labels: String) {
        for (label in labels) text(label).performClick()
    }

    fun dismissByDragHandle() {
        node(
                hasContentDescription("Drag handle") and
                    SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss),
            )
            .performSemanticsAction(SemanticsActions.Dismiss)
    }

    fun assertSearchCategoriesDisplayed() {
        for (chipTag in
            listOf(
                "search_type_All",
                "search_type_Chats",
                "search_type_Messages",
                "search_type_Artifacts",
                "search_type_Workflows",
                "search_type_Connectors",
            )) {
            tag(chipTag).performScrollTo().assertIsDisplayed()
        }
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

    fun SemanticsNodeInteraction.clickAndSettle() {
        performClick()
        compose.waitForIdle()
    }

    fun advanceAndSettle(millis: Long) {
        advance(millis)
        compose.waitForIdle()
    }

    fun nextFrameAndSettle() {
        advanceFrame()
        compose.waitForIdle()
    }

    fun advance(millis: Long) = compose.mainClock.advanceTimeBy(millis)

    fun advanceFrame() = compose.mainClock.advanceTimeByFrame()

    fun nodeCount(matcher: SemanticsMatcher, useUnmergedTree: Boolean = false) =
        compose.onAllNodes(matcher, useUnmergedTree = useUnmergedTree).fetchSemanticsNodes().size

    fun hasAny(matcher: SemanticsMatcher, useUnmergedTree: Boolean = false) =
        nodeCount(matcher, useUnmergedTree) != 0

    fun waitExists(
        matcher: SemanticsMatcher,
        timeoutMillis: Long = 10_000,
        useUnmergedTree: Boolean = false,
    ) = compose.waitUntilExactlyOneExists(matcher, timeoutMillis, useUnmergedTree = useUnmergedTree)

    fun awaitMatch(
        matcher: SemanticsMatcher,
        timeoutMillis: Long = 10_000,
        useUnmergedTree: Boolean = false,
    ): SemanticsNodeInteraction {
        waitExists(matcher, timeoutMillis, useUnmergedTree)
        return node(matcher, useUnmergedTree)
    }

    fun waitTag(tag: String, timeoutMillis: Long = 10_000) =
        waitExists(hasTestTag(tag), timeoutMillis)

    fun waitDesc(label: String, timeoutMillis: Long = 10_000) =
        waitExists(hasContentDescription(label), timeoutMillis)

    fun waitGone(
        matcher: SemanticsMatcher,
        timeoutMillis: Long = 10_000,
    ) = compose.waitUntilDoesNotExist(matcher, timeoutMillis)

    fun waitAny(
        matcher: SemanticsMatcher,
        timeoutMillis: Long = 10_000,
    ) = compose.waitUntil(timeoutMillis) { hasAny(matcher) }

    fun awaitAnyMatch(
        matcher: SemanticsMatcher,
        timeoutMillis: Long = 10_000,
    ): SemanticsNodeInteraction {
        waitAny(matcher, timeoutMillis)
        return node(matcher)
    }

    fun awaitMainMatch(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        waitMainNode(matcher)
        return node(matcher)
    }

    fun <T> onIdle(block: () -> T): T = compose.runOnIdle(block)

    fun TestImeController.runConnection(action: InputConnection.() -> Boolean) = onIdle {
        assertTrue(checkNotNull(connection).action())
    }

    fun updateAndSettle(action: () -> Unit) {
        compose.runOnIdle(action)
        compose.waitForIdle()
    }

    fun waitIdle(
        timeoutMillis: Long = 10_000,
        condition: () -> Boolean,
    ) = compose.waitUntil(timeoutMillis) { compose.runOnIdle(condition) }

    fun waitIdle(
        description: String,
        timeoutMillis: Long = 10_000,
        condition: () -> Boolean,
    ) = compose.waitUntil(description, timeoutMillis) { compose.runOnIdle(condition) }
}

// Cache reads resume on Android's paused main looper, outside the Compose test clock.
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

internal interface MainActivityComposeFixture : ComposeRuleFixture {
    override val compose: AndroidComposeTestRule<ActivityScenarioRule<MainActivity>, MainActivity>
}

@RunWith(RobolectricTestRunner::class)
internal abstract class ActivityComposeFixture : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()
}

@RunWith(RobolectricTestRunner::class)
internal abstract class MainActivityFixture : MainActivityComposeFixture {
    @get:Rule override val compose = createAndroidComposeRule<MainActivity>()
}

@RunWith(RobolectricTestRunner::class)
internal abstract class ContentComposeFixture : ComposeRuleFixture {
    @get:Rule override val compose = createComposeRule()
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
abstract class AppFilesFixture {
    @get:Rule val temporary = TemporaryFolder()
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal abstract class ActivityFileFixture : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()
}

@RunWith(RobolectricTestRunner::class)
internal abstract class EmptyComposeFixture : ComposeRuleFixture {
    @get:Rule override val compose = createEmptyComposeRule()
}

internal fun AndroidComposeTestRule<*, *>.pressSystemBack() = runOnIdle {
    activity.onBackPressedDispatcher.onBackPressed()
}

internal fun MainActivity.sessionModel(): SessionModel =
    ViewModelProvider(this)[SessionModel::class.java]

internal fun MainActivityComposeFixture.recreate() = compose.activityRule.scenario.recreate()

internal fun TestOkouApplication.submitTestNotification(
    threadId: String,
    notificationId: String,
    runId: String = HISTORY_RUN,
    workspaceId: String = "org-a",
) {
    notificationTaps.submit(
        NotificationDestination(
            userId = "user-a",
            workspaceId = workspaceId,
            threadId = threadId,
            runId = runId,
            notificationId = notificationId,
        ),
    )
}

internal fun MainActivityComposeFixture.tapUnavailableWorkspaceNotification() {
    val app = compose.activity.application as TestOkouApplication
    compose.runOnIdle {
        app.submitTestNotification(
            CHAT_PERSONAL,
            "unavailable-workspace",
            workspaceId = "org-unauthorized",
        )
    }
}

internal fun MainActivityComposeFixture.str(@StringRes id: Int, vararg args: Any) =
    compose.activity.getString(id, *args)

internal fun testInputModeManager(
    mode: () -> InputMode,
    acceptRequests: (InputMode) -> Boolean = { it == mode() },
): InputModeManager =
    object : InputModeManager {
        override val inputMode: InputMode
            get() = mode()

        override fun requestInputMode(inputMode: InputMode) = acceptRequests(inputMode)
    }

internal fun inTag(tag: String) = hasAnyAncestor(hasTestTag(tag))

internal fun stateDesc(value: String) =
    SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, value)

internal val politeLiveRegion =
    SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
internal val indeterminateProgress =
    SemanticsMatcher.expectValue(
        SemanticsProperties.ProgressBarRangeInfo,
        ProgressBarRangeInfo.Indeterminate,
    )

internal fun hasFindMatchCount(count: Int): SemanticsMatcher =
    stateDesc(if (count == 1) "1 matching message" else "$count matching messages")

internal val WorkspaceKeyboardInputModeManager = keyboardInputModeManager()

internal inline fun <A : ComponentActivity> AndroidComposeTestRule<ActivityScenarioRule<A>, A>
    .withKeyboardInput(
    recreate: Boolean = true,
    block: () -> Unit,
) =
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

internal fun SemanticsNodeInteraction.assertTypography(
    fontSize: TextUnit,
    lineHeight: TextUnit? = null,
    fontWeight: FontWeight? = null,
): TextLayoutResult =
    textLayoutResult().also { layout ->
        val style = layout.layoutInput.style
        assertEquals(fontSize, style.fontSize)
        if (lineHeight != null) assertEquals(lineHeight, style.lineHeight)
        if (fontWeight != null) assertEquals(fontWeight, style.fontWeight)
    }

/** Capture an enabled action for delivery after another UI event, before the next frame. */
internal fun SemanticsNodeInteraction.clickAction() =
    checkNotNull(assertIsEnabled().fetchSemanticsNode().config[SemanticsActions.OnClick].action)

internal fun SemanticsNodeInteraction.textLayoutResult(): TextLayoutResult {
    val layouts = mutableListOf<TextLayoutResult>()
    performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
    return layouts.single()
}

internal fun httpStatusResponse(code: Int, retryAfter: String? = null): MockResponse =
    MockResponse().setResponseCode(code).apply {
        if (retryAfter != null) setHeader("Retry-After", retryAfter)
    }

internal fun ComposeTestRule.waitThroughRetries(condition: () -> Boolean) {
    val mainLooper = shadowOf(Looper.getMainLooper())
    waitUntil(10_000) {
        // Advance main-looper backoff in steps so real network callbacks can run between retries.
        mainLooper.idleFor(250, TimeUnit.MILLISECONDS)
        condition()
    }
}

internal fun ComposeTestRule.waitForRetryError(message: String) {
    waitThroughRetries { onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty() }
}

internal fun ComposeTestRule.openChatListSettings(settings: String = "Settings") {
    onNodeWithContentDescription(settings).performClick()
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

internal inline fun <reified T : ViewModel> ViewModelStore.testModel(
    noinline create: CreationExtras.() -> T,
): T = ViewModelProvider(this, viewModelFactory { initializer<T>(create) })[T::class.java]

internal fun ViewModelStore.viewModelScopeJobs(): List<Job> =
    keys().mapNotNull { key -> get(key)?.viewModelScope?.coroutineContext?.get(Job) }

@OptIn(ExperimentalCoroutinesApi::class)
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

/** A table's copy is an accessibility action on the table itself, not a button of its own. */
internal val hasTableCopy: SemanticsMatcher =
    SemanticsMatcher("has the Copy table action") { node ->
        node.config.getOrNull(SemanticsActions.CustomActions).orEmpty().any {
            it.label == "Copy table"
        }
    }

internal fun SemanticsNodeInteraction.copyTable() {
    val action =
        fetchSemanticsNode().config[SemanticsActions.CustomActions].single {
            it.label == "Copy table"
        }
    check(action.action())
}

private const val FOCUS_OUTLINE_COLOR_TOLERANCE = 1.01f / 255f

internal fun SemanticsNodeInteraction.displayedBounds() = assertIsDisplayed().bounds()

internal fun SemanticsNodeInteraction.bounds(): DpRect = getUnclippedBoundsInRoot()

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

internal fun assertExists(vararg nodes: SemanticsNodeInteraction) = nodes.forEach {
    it.assertExists()
}

internal fun assertDisplayed(vararg nodes: SemanticsNodeInteraction) = nodes.forEach {
    it.assertIsDisplayed()
}

internal fun assertMissing(vararg nodes: SemanticsNodeInteraction) = nodes.forEach {
    it.assertDoesNotExist()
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

internal fun AndroidComposeTestRule<ActivityScenarioRule<MainActivity>, MainActivity>
    .closeAndDrainReadyJobs(timeoutMillis: Long = 10_000) {
    val jobs = buildList {
        activityRule.scenario.use { scenario ->
            scenario.onActivity { activity ->
                val session = activity.sessionModel()
                val state = session.uiState.value
                val models =
                    buildList<ViewModel> {
                        fun addEntries(entries: WorkspaceEntryModels) {
                            add(entries.artifacts)
                            add(entries.chatArtifacts)
                            add(entries.search)
                            entries.workflows?.let(::add)
                            entries.connectors?.let(::add)
                            entries.computers?.let(::add)
                            add(entries.settings)
                            add(entries.instructions)
                        }
                        add(session)
                        state.ready?.let { ready ->
                            add(ready.preferences)
                            add(ready.chats)
                            add(ready.projectExpansion)
                            add(ready.composer)
                            add(ready.controls)
                            add(ready.recovery)
                            addEntries(ready.entries)
                            ready.forYou?.let(::add)
                            ready.actionCards?.let(::add)
                        }
                        when (val opening = state.opening) {
                            is OpeningWorkspace.CheckingAccess -> opening.draftComposer?.let(::add)
                            is OpeningWorkspace.Cached -> {
                                add(opening.chats)
                                add(opening.projectExpansion)
                                add(opening.draftComposer)
                                addEntries(opening.entries)
                                opening.forYou?.let(::add)
                            }
                            is OpeningWorkspace.Authorized -> {
                                add(opening.chats)
                                add(opening.projectExpansion)
                                add(opening.composer)
                                add(opening.controls)
                                add(opening.recovery)
                                addEntries(opening.entries)
                                opening.forYou?.let(::add)
                                opening.actionCards?.let(::add)
                            }
                            null -> Unit
                        }
                    }
                models.mapNotNullTo(this) { it.viewModelScope.coroutineContext[Job] }
            }
        }
    }
    waitUntil(timeoutMillis) {
        shadowOf(Looper.getMainLooper()).idle()
        jobs.all { it.isCompleted }
    }
}

internal fun MainActivityComposeFixture.closeAndDrainReadyJobs(timeoutMillis: Long = 10_000) =
    compose.closeAndDrainReadyJobs(timeoutMillis)

internal class TestMotionDurationScale(private val state: MutableFloatState) : MotionDurationScale {
    constructor(initial: Float = 1f) : this(mutableFloatStateOf(initial))

    override var scaleFactor by state

    val scaleState: FloatState
        get() = state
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

internal class TestImeController {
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

internal inline fun withQualifiers(block: () -> Unit) {
    val original = RuntimeEnvironment.getQualifiers()
    try {
        block()
    } finally {
        RuntimeEnvironment.setQualifiers(original)
    }
}

internal inline fun withQualifiers(
    qualifiers: String,
    noinline recreate: (() -> Unit)? = null,
    block: () -> Unit,
) {
    withQualifiers {
        RuntimeEnvironment.setQualifiers(qualifiers)
        recreate?.invoke()
        block()
    }
}

internal inline fun withCheckedActivities(app: Application, block: () -> Unit) {
    val shadowApp = shadowOf(app)
    shadowApp.checkActivities(true)
    try {
        block()
    } finally {
        shadowApp.checkActivities(false)
    }
}

internal fun dispatchImeInsets(
    decorView: View,
    imeHeightPx: Int,
    visible: Boolean = imeHeightPx > 0,
    statusBarHeightPx: Int? = null,
    preserveExisting: Boolean = false,
) {
    val ime = WindowInsets.Type.ime()
    val builder =
        if (preserveExisting) {
            WindowInsets.Builder(decorView.rootWindowInsets ?: WindowInsets.CONSUMED)
        } else {
            WindowInsets.Builder()
        }
    if (statusBarHeightPx != null) {
        val statusBars = WindowInsets.Type.statusBars()
        builder
            .setInsets(statusBars, Insets.of(0, statusBarHeightPx, 0, 0))
            .setVisible(statusBars, statusBarHeightPx > 0)
    }
    val insets =
        builder.setInsets(ime, Insets.of(0, 0, 0, imeHeightPx)).setVisible(ime, visible).build()
    decorView.dispatchApplyWindowInsets(insets)
}

internal fun Context.clipboardManager(): ClipboardManager =
    checkNotNull(getSystemService(ClipboardManager::class.java))

internal fun isColorClose(
    actual: Color,
    expected: Color,
    tolerance: Float = FOCUS_OUTLINE_COLOR_TOLERANCE,
): Boolean =
    abs(expected.red - actual.red) <= tolerance &&
        abs(expected.green - actual.green) <= tolerance &&
        abs(expected.blue - actual.blue) <= tolerance &&
        abs(expected.alpha - actual.alpha) <= tolerance

internal fun assertColorClose(
    actual: Color,
    expected: Color,
    tolerance: Float = FOCUS_OUTLINE_COLOR_TOLERANCE,
    message: String = "Pixel expected $expected but was $actual",
) = assertTrue(message, isColorClose(actual, expected, tolerance))

internal fun assertFocusOutline(row: SemanticsNodeInteraction, surface: Color, outline: Color) {
    val pixels = row.captureToImage().toPixelMap()
    val x = pixels.width / 2
    assertColorClose(pixels[x, 0], surface)
    assertColorClose(pixels[x, 2], surface)
    assertColorClose(pixels[x, 3], outline)
    assertColorClose(pixels[x, 4], outline)
    assertColorClose(pixels[x, 5], surface)
}

internal fun ComposeContentTestRule.setOkouContent(
    dark: Boolean = false,
    content: @Composable () -> Unit,
) = setContent { OkouTheme(dark = dark, content = content) }

internal inline fun MainActivityComposeFixture.withLargeText(
    scale: Float = 2f,
    block: () -> Unit,
) =
    withTestFontScale(scale, recreate = { compose.activityRule.scenario.recreate() }) {
        assertEquals(scale, compose.activity.resources.configuration.fontScale, 0f)
        block()
    }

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

@Composable
internal fun TestChatListScreen(
    state: ChatListUiState,
    open: (ConfirmedChat) -> Unit = {},
    performRowAction: (String, ChatRowAction) -> Boolean = { _, _ -> false },
    projectExpansion: ProjectExpansionModel? = null,
    listState: LazyListState = rememberLazyListState(),
    newChat: (String?) -> Unit = {},
    selectFilter: (ChatListFilter) -> Unit = {},
    selectedChatId: String? = null,
    wide: Boolean = false,
    newChatEnabled: Boolean = true,
    chatActionsEnabled: Boolean = true,
    forYou: ForYouEntry? = null,
    expandProjects: Set<String> = emptySet(),
    startupRecovery: (@Composable () -> Unit)? = null,
) {
    var management by remember(chatActionsEnabled) { mutableStateOf<ChatManagement?>(null) }
    management?.let { active ->
        ChatManagementPanel(
            management = active,
            list = state,
            dismiss = { management = null },
            perform = { performRowAction(active.target.id, it).let {} },
            rename = { null },
            setStatus = { null },
            clearFailure = {},
            move = {},
            nameProject = {},
        )
    }
    ChatListScreen(
        state = state,
        draftIds = rememberChatDraftIds(state.threads, null, state.draftListReadOrder),
        open = open,
        provisionalChats = state.acceptedNewChats,
        openProvisional = {},
        performRowAction = performRowAction,
        moveFocus = null,
        onMoveFocusFinished = {},
        manageChat = { target, restore -> management = ChatManagement(target, restore) },
        renameProject = { _, _ -> },
        setProjectArchived = { _, _ -> false },
        stepProject = { _, _ -> false },
        renameFocus = null,
        onRenameFocusFinished = {},
        requestDeleteProject = {},
        confirmingProjectDelete = null,
        projectExpansion = projectExpansion,
        listState = listState,
        undoReturnFocus = remember { DirectoryReturnFocus() },
        newChat = newChat,
        selectFilter = selectFilter,
        selectedChatId = selectedChatId,
        wide = wide,
        newChatEnabled = newChatEnabled,
        chatActionsEnabled = chatActionsEnabled,
        cachedRowsOpen = false,
        startupPending = false,
        startupRecovery = startupRecovery,
        ground = { Color.White },
        forYou = forYou,
        expandProjects = expandProjects,
        feedback = {},
    )
}
