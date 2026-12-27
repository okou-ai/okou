package ai.okou.android

import ai.okou.android.auth.*
import ai.okou.android.chat.*
import ai.okou.android.push.NotificationDestination
import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Insets
import android.net.Uri
import android.os.*
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.InputConnection
import android.view.inspector.WindowInspector
import androidx.activity.*
import androidx.annotation.StringRes
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.SemanticsMatcher as Matcher
import androidx.compose.ui.test.junit4.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.lifecycle.*
import androidx.lifecycle.viewmodel.*
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.rules.ActivityScenarioRule
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import okhttp3.mockwebserver.MockResponse
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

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

    fun node(matcher: Matcher, useUnmergedTree: Boolean = false) =
        compose.onNode(matcher, useUnmergedTree = useUnmergedTree)

    fun unmergedNode(matcher: Matcher) = node(matcher, useUnmergedTree = true)

    fun tag(tag: String, useUnmergedTree: Boolean = false) =
        compose.onNodeWithTag(tag, useUnmergedTree = useUnmergedTree)

    fun text(
        label: String,
        substring: Boolean = false,
        useUnmergedTree: Boolean = false,
    ) = compose.onNodeWithText(label, substring = substring, useUnmergedTree = useUnmergedTree)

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

    fun awaitTagNode(name: String, timeoutMillis: Long = 10_000) =
        awaitMatch(hasTestTag(name), timeoutMillis)

    fun awaitDescription(label: String, timeoutMillis: Long = 10_000) =
        awaitMatch(hasContentDescription(label), timeoutMillis)

    fun clickThrough(vararg labels: String) {
        for (label in labels) text(label).performClick()
    }

    fun clickThrough(vararg nodes: SemanticsNodeInteraction) {
        for (node in nodes) node.performClick()
    }

    fun dismissByDragHandle() {
        val matcher =
            hasContentDescription("Drag handle") and Matcher.keyIsDefined(SemanticsActions.Dismiss)
        node(matcher).performSemanticsAction(SemanticsActions.Dismiss)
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
            )) tag(chipTag).scrollAndAssertDisplayed()
    }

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

    fun assertDestructiveDialogColors(confirm: String, dark: Boolean) {
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark)
        val action = hasAnyAncestor(hasClickAction() and isEnabled() and hasAnyAncestor(isDialog()))
        unmergedNode(hasText(confirm) and action).assertTextColor(colors.error)
        unmergedNode(hasText("Cancel") and action).assertTextColor(colors.onSurface)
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

    fun assertDisplayedWithout(
        visible: SemanticsNodeInteraction,
        vararg absent: SemanticsNodeInteraction,
    ) {
        visible.assertIsDisplayed()
        assertMissing(*absent)
    }

    fun assertMissingThenDisplayed(
        absent: SemanticsNodeInteraction,
        visible: SemanticsNodeInteraction,
    ) {
        absent.assertDoesNotExist()
        visible.assertIsDisplayed()
    }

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

    fun nodeCount(matcher: Matcher, useUnmergedTree: Boolean = false) =
        compose.onAllNodes(matcher, useUnmergedTree = useUnmergedTree).fetchSemanticsNodes().size

    fun hasAny(matcher: Matcher, useUnmergedTree: Boolean = false) =
        nodeCount(matcher, useUnmergedTree) != 0

    fun waitExists(
        matcher: Matcher,
        timeoutMillis: Long = 10_000,
        useUnmergedTree: Boolean = false,
    ) = compose.waitUntilExactlyOneExists(matcher, timeoutMillis, useUnmergedTree = useUnmergedTree)

    fun awaitMatch(
        matcher: Matcher,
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

    fun waitGone(matcher: Matcher, timeoutMillis: Long = 10_000) =
        compose.waitUntilDoesNotExist(matcher, timeoutMillis)

    fun waitAny(matcher: Matcher, timeoutMillis: Long = 10_000) =
        compose.waitUntil(timeoutMillis) { hasAny(matcher) }

    fun awaitAnyMatch(matcher: Matcher, timeoutMillis: Long = 10_000): SemanticsNodeInteraction {
        waitAny(matcher, timeoutMillis)
        return node(matcher)
    }

    fun awaitMainMatch(matcher: Matcher): SemanticsNodeInteraction {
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

internal inline fun <T> ComposeRuleFixture.advanceAndExpect(millis: Long, expectation: () -> T): T {
    advance(millis)
    return expectation()
}

internal inline fun <T> ComposeRuleFixture.clickBackAndExpect(expectation: () -> T): T {
    clickBack()
    return expectation()
}

internal inline fun <T> AndroidComposeTestRule<*, *>.pressBackAndExpect(expectation: () -> T): T {
    pressSystemBack()
    return expectation()
}

/** Keep the observation on the calling test thread after Compose settles. */
internal inline fun <T> ComposeTestRule.expectAfterIdle(expectation: () -> T): T {
    waitForIdle()
    return expectation()
}

internal inline fun <T> SemanticsNodeInteraction.replaceTextAndExpect(
    text: String,
    expectation: () -> T,
): T {
    performTextReplacement(text)
    return expectation()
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

internal fun ComposeRuleFixture.waitMainNode(
    matcher: Matcher,
    timeoutMillis: Long = 10_000,
) = waitMainIdle(timeoutMillis) { hasAny(matcher) }

internal fun ComposeRuleFixture.waitMainTag(name: String) = waitMainNode(hasTestTag(name))

internal fun ComposeRuleFixture.waitMainText(
    value: String,
    substring: Boolean = false,
    timeoutMillis: Long = 10_000,
) = waitMainNode(hasText(value, substring = substring), timeoutMillis)

internal interface MainActivityComposeFixture : ComposeRuleFixture {
    override val compose: AndroidComposeTestRule<ActivityScenarioRule<MainActivity>, MainActivity>
}

@Target(AnnotationTarget.FUNCTION) internal annotation class KeyboardInput

@RunWith(RobolectricTestRunner::class)
internal abstract class ActivityLaunchFixture<A : ComponentActivity>(
    private val createRule:
        (ComposeUiTestConfig) -> AndroidComposeTestRule<ActivityScenarioRule<A>, A>,
) : ComposeRuleFixture {
    protected open val composeEffectContext: CoroutineContext = EmptyCoroutineContext

    final override lateinit var compose: AndroidComposeTestRule<ActivityScenarioRule<A>, A>
        private set

    // JUnit supplies the method annotations when applying rules, before @Before and Activity
    // launch.
    @get:Rule
    val launchActivity = TestRule { base, description ->
        val mode =
            if (description.getAnnotation(KeyboardInput::class.java) != null) InputMode.Keyboard
            else InputMode.Touch
        compose = createRule(ComposeUiTestConfig(composeEffectContext, inputMode = mode))
        compose.apply(base, description)
    }
}

@Config(sdk = [35])
internal abstract class ActivityComposeFixture :
    ActivityLaunchFixture<ComponentActivity>({ createAndroidComposeRule<ComponentActivity>(it) })

internal abstract class MainActivityFixture :
    ActivityLaunchFixture<MainActivity>({ createAndroidComposeRule<MainActivity>(it) }),
    MainActivityComposeFixture

abstract class SettingsTestApplication : TestOkouApplication() {
    internal val transport = ChatListApiFixture()
    internal val settings = SettingsApiFixture(transport)
    internal val fixtureReady = CountDownLatch(1)

    override fun onCreate() {
        // MainActivity can warm history and read settings before the test method runs.
        transport.beforeResponse = { check(fixtureReady.await(10, TimeUnit.SECONDS)) }
        chatService = transport.service
        recoveryService = transport.service
        super.onCreate()
    }
}

internal abstract class SettingsRootFixture : MainActivityFixture() {
    protected abstract val app: SettingsTestApplication

    @After
    fun closeTransport() {
        val application = app
        application.fixtureReady.countDown()
        application.transport.use { compose.activityRule.scenario.close() }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal abstract class ContentComposeFixture : ComposeRuleFixture {
    @get:Rule override val compose = createComposeRule()
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
abstract class AppFilesFixture {
    @get:Rule val temporary = TemporaryFolder()
}

internal abstract class ActivityFileFixture : ActivityComposeFixture(), DraftComposerFixture {
    override val draftContext
        get() = compose.activity

    @get:Rule override val temporary = TemporaryFolder()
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
    val notificationDestination =
        NotificationDestination(
            userId = "user-a",
            workspaceId = workspaceId,
            threadId = threadId,
            runId = runId,
            notificationId = notificationId,
        )
    notificationTaps.submit(notificationDestination)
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

internal fun inTag(tag: String) = hasAnyAncestor(hasTestTag(tag))

internal fun stateDesc(value: String) =
    Matcher.expectValue(SemanticsProperties.StateDescription, value)

internal val politeLiveRegion =
    Matcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
internal val indeterminateProgress =
    Matcher.expectValue(
        SemanticsProperties.ProgressBarRangeInfo,
        ProgressBarRangeInfo.Indeterminate,
    )

internal fun hasFindMatchCount(count: Int): Matcher =
    stateDesc(if (count == 1) "1 matching message" else "$count matching messages")

internal val WorkspaceKeyboardInputModeManager = keyboardInputModeManager()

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

internal fun historyRowsResponse(
    rows: String,
    lastEventId: String = HISTORY_LAST_EVENT,
    lastSeqId: Long = 37,
): MockResponse =
    """{"rows":[$rows],"cursor":{"lastEventId":"$lastEventId","lastSeqId":$lastSeqId},"hasMore":false}"""
        .toJsonResponse()

internal fun emptyCatchUpResponse() = """{"events":{},"notFoundThreads":[]}""".toJsonResponse()

internal fun emptyIndicatorsResponse() = """{"threads":{},"unreadAt":{}}""".toJsonResponse()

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

internal fun ComposeTestRule.waitForRetryError(message: String): Unit = waitThroughRetries {
    onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty()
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
            if (isColorClose(this[x, y], expected, tolerance)) matches++
        }
    }
    return matches
}

/** A table's copy is an accessibility action on the table itself, not a button of its own. */
internal val hasTableCopy: Matcher =
    Matcher("has the Copy table action") { node ->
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

/** Resolve the expected node or state after dispatching the click. */
internal inline fun <T> SemanticsNodeInteraction.clickAndExpect(expectation: () -> T): T {
    performClick()
    return expectation()
}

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

internal fun SemanticsNodeInteraction.displayedBounds() = assertIsDisplayed().bounds()

internal fun SemanticsNodeInteraction.bounds(): DpRect = getUnclippedBoundsInRoot()

/** Both fixtures end with a stopped turn. Earlier action bars are above the card. */
internal fun ComposeRuleFixture.assertStoppedTurnClearance(): Matcher {
    val stopped = hasTestTag("conversation_stopped")
    val header = hasTestTag("conversation_reply_header") and inTag("message_$HISTORY_LAST_EVENT")
    val actions = hasTestTag("conversation_reply_actions")
    val nodes = compose.onAllNodes(header or stopped or actions).fetchSemanticsNodes()
    // boundsInRoot walks the placed layout. positionInRoot can reuse a cached offset from
    // before the reply header appeared. Check the heights so clipping cannot hide a gap.
    val rowId = onIdle {
        val title = nodes.single(header::matches)
        val card = nodes.single(stopped::matches)
        val bounds = card.boundsInRoot
        val row = nodes.single { actions.matches(it) && it.boundsInRoot.top >= bounds.bottom }
        val bar = row.boundsInRoot
        val gap = with(compose.density) { (bar.top - bounds.bottom).toDp() }
        val offsetGap = row.positionInRoot.y - card.positionInRoot.y - card.size.height
        println(
            "Stopped turn placement gap=$gap offset gap=${with(compose.density) { offsetGap.toDp() }}",
        )
        assertEquals(card.size.height.toFloat(), bounds.height, 0f)
        assertEquals(row.size.height.toFloat(), bar.height, 0f)
        assertEquals(
            8.dp,
            with(compose.density) { (bounds.top - title.boundsInRoot.bottom).toDp() },
        )
        assertEquals(8.dp, gap)
        row.id
    }
    return Matcher("stopped turn reply actions") { it.id == rowId }
}

internal fun SemanticsNodeInteraction.focus(
    assertSuccess: Boolean = true,
): SemanticsNodeInteraction =
    if (assertSuccess) performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
    else performSemanticsAction(SemanticsActions.RequestFocus)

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
        if (primary != null) cleanupError?.let(primary::addSuppressed)
        else cleanupError?.let { throw it }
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
): Unit = withQualifiers {
    RuntimeEnvironment.setQualifiers(qualifiers)
    recreate?.invoke()
    block()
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
    preserveExisting: Boolean = false,
) {
    val ime = WindowInsets.Type.ime()
    val builder =
        if (preserveExisting)
            WindowInsets.Builder(decorView.rootWindowInsets ?: WindowInsets.CONSUMED)
        else WindowInsets.Builder()
    val insets =
        builder.setInsets(ime, Insets.of(0, 0, 0, imeHeightPx)).setVisible(ime, visible).build()
    decorView.dispatchApplyWindowInsets(insets)
}

internal fun Context.clipboardManager(): ClipboardManager =
    checkNotNull(getSystemService(ClipboardManager::class.java))

internal fun assertColorClose(
    actual: Color,
    expected: Color,
    tolerance: Float = FOCUS_OUTLINE_COLOR_TOLERANCE,
    message: String = "Pixel expected $expected but was $actual",
) = assertTrue(message, isColorClose(actual, expected, tolerance))

internal fun assertFocusOutline(row: SemanticsNodeInteraction, surface: Color, outline: Color) {
    val pixels = row.pixels()
    val x = pixels.width / 2
    assertColorClose(pixels[x, 0], surface)
    assertColorClose(pixels[x, 2], surface)
    assertColorClose(pixels[x, 3], outline)
    assertColorClose(pixels[x, 4], outline)
    assertColorClose(pixels[x, 5], surface)
}

internal fun ComposeContentTestRule.setSystemThemedContent(content: @Composable () -> Unit) =
    setContent {
        OkouTheme(content = content)
    }

internal fun ComposeContentTestRule.setOkouContent(
    dark: Boolean = false,
    content: @Composable () -> Unit,
) = setContent { OkouTheme(dark = dark, content = content) }

internal fun MainActivityComposeFixture.assertFontScale(scale: Float) =
    assertEquals(scale, compose.activity.resources.configuration.fontScale, 0f)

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
    composerState: State<ComposerState>? = null,
    manageChat: ((WorkspaceRenameTarget.Chat, Boolean) -> Unit)? = null,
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
            move = {},
            nameProject = {},
        )
    }
    ChatListScreen(
        state = state,
        draftIds = rememberChatDraftIds(state.threads, composerState, state.draftListReadOrder),
        open = open,
        provisionalChats = state.acceptedNewChats,
        openProvisional = {},
        performRowAction = performRowAction,
        moveFocus = null,
        onMoveFocusFinished = {},
        manageChat =
            manageChat ?: { target, restore -> management = ChatManagement(target, restore) },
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

internal fun ComposerJournalStore.registerAttachment(
    name: String,
    content: String = "notes",
    authority: String = "test-attachment",
): Uri = registerAttachment(name, content.byteInputStream(), authority)

internal fun ComposerJournalStore.registerAttachment(
    name: String,
    stream: InputStream,
    authority: String = "test-attachment",
): Uri =
    Uri.parse("content://$authority/$name").also {
        val resolver = ApplicationProvider.getApplicationContext<Context>().contentResolver
        shadowOf(resolver).registerInputStream(it, stream)
    }
