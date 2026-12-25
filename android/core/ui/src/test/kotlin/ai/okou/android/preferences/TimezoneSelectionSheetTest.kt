package ai.okou.android.preferences

import ai.okou.android.ContentReadFeedbackDelayMillis
import ai.okou.android.CoreUiActivityFixture
import ai.okou.android.OkouTheme
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsPickerRow
import ai.okou.android.bounds
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.dispatchSystemBack
import ai.okou.android.keyboardInputModeManager
import ai.okou.android.withKeyboardInput
import android.content.res.Configuration
import android.os.LocaleList
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
class TimezoneSelectionSheetTest : CoreUiActivityFixture() {
    @Test
    fun coldOpenPreparesOffMainAndKeepsHeadingStableThroughDelayedSkeletonAndArrival() =
        withGatedStore(initiallyHeld = true) { dispatcher, store ->
            compose.withKeyboardInput {
                compose.setContent {
                    CompositionLocalProvider(
                        LocalTimezoneOptionStore provides store,
                        LocalInputModeManager provides keyboardInputModeManager(),
                    ) {
                        OkouTheme(dark = false) {
                            TimezoneRowHost(
                                current = "Asia/Shanghai",
                                atMillis = WINTER_MILLIS,
                                onSelect = {},
                            )
                        }
                    }
                }

                openTriggerWithKeyboard()
                val heading = sheetHeading().assertIsDisplayed()
                val headingBounds = heading.bounds()
                choiceNode("Shanghai (UTC+8)").assertDoesNotExist()
                compose.waitUntil(5_000) { dispatcher.dispatchCount.get() == 1 }

                // Delayed preparation skeleton keeps the same full-height sheet geometry.
                compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis + 16L)
                compose.waitForIdle()
                assertEquals(headingBounds, heading.bounds())
                choiceNode("Shanghai (UTC+8)").assertDoesNotExist()

                dispatcher.release()
                awaitChoice("Shanghai (UTC+8)")
                    .assertIsDisplayed()
                    .assertIsSelected()
                    .assertIsFocused()
                assertFalse(dispatcher.ranOnMainThread.get())
                assertEquals(1, dispatcher.dispatchCount.get())
                assertEquals(headingBounds, heading.bounds())
            }
        }

    @Test
    fun dismissWhilePendingCancelsPreparationAndRestoresKeyboardFocus() =
        withGatedStore(initiallyHeld = true) { dispatcher, store ->
            compose.withKeyboardInput {
                compose.setContent {
                    CompositionLocalProvider(
                        LocalTimezoneOptionStore provides store,
                        LocalInputModeManager provides keyboardInputModeManager(),
                    ) {
                        OkouTheme(dark = false) {
                            TimezoneRowHost(
                                current = "Asia/Shanghai",
                                atMillis = WINTER_MILLIS,
                                onSelect = {},
                            )
                        }
                    }
                }

                val trigger = openTriggerWithKeyboard()
                sheetHeading().assertIsDisplayed()
                compose.waitUntil(5_000) { dispatcher.dispatchCount.get() == 1 }

                compose.dispatchSystemBack()
                sheetHeading().assertDoesNotExist()
                trigger.assertIsFocused()

                dispatcher.release()
                compose.waitUntil(5_000) { dispatcher.completedCount.get() >= 1 }
                assertNull(
                    store.getIfValid(
                        "Asia/Shanghai",
                        Locale.US,
                        UTC_EN,
                        WINTER_MILLIS,
                    ),
                )
            }
        }

    @Test
    fun reopenWithinSameLocaleAndOffsetPeriodReusesCacheSynchronouslyWithoutNewDispatch() =
        withGatedStore(initiallyHeld = false) { dispatcher, store ->
            compose.withKeyboardInput {
                val current = mutableStateOf("Asia/Shanghai")
                compose.setContent {
                    CompositionLocalProvider(
                        LocalTimezoneOptionStore provides store,
                        LocalInputModeManager provides keyboardInputModeManager(),
                    ) {
                        OkouTheme(dark = false) {
                            TimezoneRowHost(
                                current = current.value,
                                atMillis = WINTER_MILLIS,
                                onSelect = { current.value = it },
                            )
                        }
                    }
                }

                // Cold open builds once off the main thread.
                val trigger = openTriggerWithKeyboard()
                awaitChoice("Shanghai (UTC+8)")
                    .assertIsDisplayed()
                    .assertIsSelected()
                    .assertIsFocused()
                choiceNode("Pago Pago (UTC-11)").assertDoesNotExist()
                assertEquals(1, dispatcher.dispatchCount.get())
                assertFalse(dispatcher.ranOnMainThread.get())

                // Hold any further background dispatches: reopens must hit the cache synchronously.
                dispatcher.hold()
                compose.dispatchSystemBack()
                trigger.assertIsFocused()

                openTriggerWithKeyboard()
                choiceNode("Shanghai (UTC+8)")
                    .assertIsDisplayed()
                    .assertIsSelected()
                    .assertIsFocused()
                assertEquals(1, dispatcher.dispatchCount.get())

                // Picking another canonical zone and reopening still reuses the canonical catalog.
                compose.onNode(hasScrollToIndexAction()).performScrollToKey("Europe/London")
                choiceNode("London (UTC+0)").requestFocus().performKeyInput { pressKey(Key.Enter) }
                trigger.assertIsFocused()
                assertEquals("Europe/London", current.value)

                openTriggerWithKeyboard()
                choiceNode("London (UTC+0)")
                    .assertIsDisplayed()
                    .assertIsSelected()
                    .assertIsFocused()
                assertEquals(1, dispatcher.dispatchCount.get())
                compose.dispatchSystemBack()
                trigger.assertIsFocused()

                // A non-canonical alias derives once off-main, then reopens synchronously too.
                dispatcher.release()
                compose.runOnIdle { current.value = "UTC" }
                openTriggerWithKeyboard()
                awaitChoice("Coordinated Universal Time (UTC+0)")
                    .assertIsDisplayed()
                    .assertIsSelected()
                    .assertIsFocused()
                assertEquals(2, dispatcher.dispatchCount.get())

                dispatcher.hold()
                compose.dispatchSystemBack()
                trigger.assertIsFocused()
                openTriggerWithKeyboard()
                choiceNode("Coordinated Universal Time (UTC+0)")
                    .assertIsDisplayed()
                    .assertIsSelected()
                    .assertIsFocused()
                assertEquals(2, dispatcher.dispatchCount.get())
            }
        }

    @Test
    fun offsetPeriodChangeAcrossSummerWinterAndRepeatedHourRefreshesAndDropsPriorPeriod() =
        withGatedStore(initiallyHeld = false) { dispatcher, store ->
            compose.withKeyboardInput {
                val referenceMillis = mutableStateOf(WINTER_MILLIS)
                compose.setContent {
                    CompositionLocalProvider(
                        LocalTimezoneOptionStore provides store,
                        LocalInputModeManager provides keyboardInputModeManager(),
                    ) {
                        OkouTheme(dark = false) {
                            TimezoneRowHost(
                                current = "Europe/London",
                                atMillis = referenceMillis.value,
                                onSelect = {},
                            )
                        }
                    }
                }

                val trigger = openTriggerWithKeyboard()
                awaitChoice("London (UTC+0)")
                    .assertIsDisplayed()
                    .assertIsSelected()
                    .assertIsFocused()
                compose.dispatchSystemBack()
                trigger.assertIsFocused()

                // Switch to summer: stale winter choice must not appear while summer prepares.
                dispatcher.hold()
                compose.runOnIdle { referenceMillis.value = SUMMER_MILLIS }
                openTriggerWithKeyboard()
                sheetHeading().assertIsDisplayed()
                choiceNode("London (UTC+0)").assertDoesNotExist()
                choiceNode("London (UTC+1)").assertDoesNotExist()
                compose.waitUntil(5_000) { dispatcher.dispatchCount.get() == 2 }
                dispatcher.release()
                awaitChoice("London (UTC+1)")
                    .assertIsDisplayed()
                    .assertIsSelected()
                    .assertIsFocused()
                assertNull(store.getIfValid("Europe/London", Locale.US, UTC_EN, WINTER_MILLIS))
                compose.dispatchSystemBack()
                trigger.assertIsFocused()

                // Switch across London's repeated-hour DST fallback (00:15Z UTC+1 -> 01:15Z UTC+0).
                compose.runOnIdle { referenceMillis.value = LONDON_REPEATED_FIRST_MILLIS }
                openTriggerWithKeyboard()
                awaitChoice("London (UTC+1)")
                    .assertIsDisplayed()
                    .assertIsSelected()
                    .assertIsFocused()
                compose.dispatchSystemBack()
                trigger.assertIsFocused()

                dispatcher.hold()
                compose.runOnIdle { referenceMillis.value = LONDON_REPEATED_SECOND_MILLIS }
                openTriggerWithKeyboard()
                sheetHeading().assertIsDisplayed()
                choiceNode("London (UTC+1)").assertDoesNotExist()
                choiceNode("London (UTC+0)").assertDoesNotExist()
                compose.waitUntil(5_000) { dispatcher.dispatchCount.get() == 4 }
                dispatcher.release()
                awaitChoice("London (UTC+0)")
                    .assertIsDisplayed()
                    .assertIsSelected()
                    .assertIsFocused()
                assertNull(
                    store.getIfValid(
                        "Europe/London",
                        Locale.US,
                        UTC_EN,
                        LONDON_REPEATED_FIRST_MILLIS,
                    ),
                )
            }
        }

    @Test
    fun localeChangeRefreshesLocalizedLabelsAndDropsPriorLocale() =
        withGatedStore(initiallyHeld = false) { dispatcher, store ->
            compose.withKeyboardInput {
                val localeState = mutableStateOf(Locale.US)
                compose.setContent {
                    val activity = compose.activity
                    val activeLocale = localeState.value
                    val config =
                        remember(activity, activeLocale) {
                            Configuration(activity.resources.configuration).apply {
                                setLocales(LocaleList(activeLocale))
                            }
                        }
                    val resources =
                        remember(activity, config) {
                            activity.createConfigurationContext(config).resources
                        }
                    CompositionLocalProvider(
                        LocalConfiguration provides config,
                        LocalResources provides resources,
                        LocalTimezoneOptionStore provides store,
                        LocalInputModeManager provides keyboardInputModeManager(),
                    ) {
                        OkouTheme(dark = false) {
                            TimezoneRowHost(
                                current = "Asia/Shanghai",
                                atMillis = WINTER_MILLIS,
                                onSelect = {},
                            )
                        }
                    }
                }

                val trigger = openTriggerWithKeyboard()
                awaitChoice("Shanghai (UTC+8)")
                    .assertIsDisplayed()
                    .assertIsSelected()
                    .assertIsFocused()
                compose.dispatchSystemBack()
                trigger.assertIsFocused()

                dispatcher.hold()
                compose.runOnIdle { localeState.value = Locale.SIMPLIFIED_CHINESE }
                openTriggerWithKeyboard()
                choiceNode("Shanghai (UTC+8)").assertDoesNotExist()
                choiceNode("上海（UTC+8）").assertDoesNotExist()
                compose.waitUntil(5_000) { dispatcher.dispatchCount.get() == 2 }
                dispatcher.release()

                awaitChoice("上海（UTC+8）").assertIsDisplayed().assertIsSelected().assertIsFocused()
                assertNull(store.getIfValid("Asia/Shanghai", Locale.US, UTC_EN, WINTER_MILLIS))
                assertNotNull(
                    store.getIfValid(
                        "Asia/Shanghai",
                        Locale.SIMPLIFIED_CHINESE,
                        UTC_ZH,
                        WINTER_MILLIS,
                    ),
                )
            }
        }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h480dp")
    fun adaptiveModalResizeAndSavedStateRestorePreserveFocusedChoice() =
        withGatedStore(initiallyHeld = false) { dispatcher, store ->
            compose.withKeyboardInput {
                val restoration = StateRestorationTester(compose)
                val windowWidth = mutableIntStateOf(360)
                val windowHeight = mutableIntStateOf(480)
                val selections = mutableListOf<String>()
                restoration.setContent {
                    val window = LocalWindowInfo.current
                    val density = LocalDensity.current
                    CompositionLocalProvider(
                        LocalTimezoneOptionStore provides store,
                        LocalInputModeManager provides keyboardInputModeManager(),
                        LocalWindowInfo provides
                            object : WindowInfo by window {
                                override val containerSize: IntSize
                                    get() =
                                        with(density) {
                                            IntSize(
                                                windowWidth.intValue.dp.roundToPx(),
                                                windowHeight.intValue.dp.roundToPx(),
                                            )
                                        }
                            },
                    ) {
                        OkouTheme(dark = false) {
                            TimezoneRowHost(
                                current = "Asia/Shanghai",
                                atMillis = WINTER_MILLIS,
                                onSelect = { selections += it },
                            )
                        }
                    }
                }

                val expectedOptions =
                    timezoneOptions("Asia/Shanghai", Locale.US, UTC_EN, WINTER_MILLIS)
                val shanghaiIndex = expectedOptions.indexOfFirst { it.id == "Asia/Shanghai" }
                val nextOption = expectedOptions[shanghaiIndex + 1]
                assertEquals(480, nextOption.offsetMinutes)
                val nextLabel = "${checkNotNull(nextOption.name)} (UTC+8)"

                val trigger = openTriggerWithKeyboard()
                awaitChoice("Shanghai (UTC+8)")
                    .assertIsDisplayed()
                    .assertIsSelected()
                    .assertIsFocused()
                    .performKeyInput { pressKey(Key.DirectionDown) }
                choiceNode(nextLabel).assertIsFocused().assertIsNotSelected()

                dispatcher.hold()
                compose.runOnIdle { windowWidth.intValue = 900 }
                choiceNode(nextLabel).assertIsDisplayed().assertIsFocused().assertIsNotSelected()

                compose.runOnIdle { windowHeight.intValue = 479 }
                compose.onNodeWithTag("compact-panel-top-app-bar").assertIsDisplayed()
                choiceNode(nextLabel).assertIsDisplayed().assertIsFocused().assertIsNotSelected()

                compose.runOnIdle {
                    windowWidth.intValue = 360
                    windowHeight.intValue = 480
                }
                choiceNode(nextLabel).assertIsDisplayed().assertIsFocused().assertIsNotSelected()

                restoration.emulateSavedInstanceStateRestore()
                choiceNode(nextLabel).assertIsDisplayed().assertIsFocused().assertIsNotSelected()
                assertEquals(1, dispatcher.dispatchCount.get())

                choiceNode(nextLabel).performKeyInput { pressKey(Key.Enter) }
                trigger.assertIsFocused()
                compose.runOnIdle { assertEquals(listOf(nextOption.id), selections) }
            }
        }

    @Test
    fun cooperativeCancellationMidCatalogBuildStopsPromptly() {
        var steps = 0
        var cancelled = false
        try {
            buildCanonicalTimezoneCatalog(Locale.US, UTC_EN, WINTER_MILLIS) {
                if (++steps >= 10) throw CancellationException("cancelled mid-build")
            }
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals(10, steps)
    }

    @Composable
    private fun TimezoneRowHost(
        current: String,
        atMillis: Long,
        onSelect: (String) -> Unit,
    ) {
        val title = stringResource(UiR.string.settings_timezone)
        SettingsPickerRow(
            title = title,
            value = timezoneLabel(current, atMillis),
            leading = { SettingsIcon(UiR.drawable.okou_ic_schedule) },
            modifier = Modifier.testTag(TRIGGER_TAG),
        ) { dismiss ->
            TimezoneSelectionSheet(
                current = current,
                title = title,
                dismiss = dismiss,
                onSelect = onSelect,
                atMillis = atMillis,
            )
        }
    }

    private fun openTriggerWithKeyboard(): SemanticsNodeInteraction {
        val trigger = compose.onNodeWithTag(TRIGGER_TAG).assertIsDisplayed()
        trigger.requestFocus().performKeyInput { pressKey(Key.Enter) }
        return trigger
    }

    private fun sheetHeading(): SemanticsNodeInteraction =
        compose.onNode(
            hasText("Time zone") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading),
        )

    private fun choiceNode(label: String): SemanticsNodeInteraction =
        compose.onNode(hasText(label) and isSelectable())

    private fun awaitChoice(label: String): SemanticsNodeInteraction {
        val matcher = hasText(label) and isSelectable()
        compose.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
        }
        return compose.onNode(matcher)
    }

    private fun SemanticsNodeInteraction.requestFocus(): SemanticsNodeInteraction {
        performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        return this
    }

    private fun withGatedStore(
        initiallyHeld: Boolean,
        block: (GatedTimezoneDispatcher, TimezoneOptionStore) -> Unit,
    ) {
        GatedTimezoneDispatcher(initiallyHeld).use { dispatcher ->
            block(dispatcher, TimezoneOptionStore(dispatcher))
        }
    }

    private class GatedTimezoneDispatcher(initiallyHeld: Boolean) :
        CoroutineDispatcher(), AutoCloseable {
        private val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "timezone-picker-test").apply { isDaemon = true }
        }
        private val lock = Any()
        private var held = initiallyHeld
        private var gate = CountDownLatch(if (initiallyHeld) 1 else 0)
        val dispatchCount = AtomicInteger(0)
        val completedCount = AtomicInteger(0)
        val ranOnMainThread = AtomicBoolean(false)

        fun hold() {
            synchronized(lock) {
                if (!held) {
                    held = true
                    gate = CountDownLatch(1)
                }
            }
        }

        fun release() {
            synchronized(lock) {
                held = false
                gate.countDown()
            }
        }

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            dispatchCount.incrementAndGet()
            val currentGate = synchronized(lock) { gate }
            executor.execute {
                try {
                    if (Looper.myLooper() == Looper.getMainLooper()) {
                        ranOnMainThread.set(true)
                    }
                    currentGate.await(10, TimeUnit.SECONDS)
                    block.run()
                } finally {
                    completedCount.incrementAndGet()
                }
            }
        }

        override fun close() {
            release()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    private companion object {
        const val TRIGGER_TAG = "timezone_picker_trigger"
        const val UTC_EN = "Coordinated Universal Time"
        const val UTC_ZH = "协调世界时"
        val WINTER_MILLIS = Instant.parse("2026-01-15T12:00:00Z").toEpochMilli()
        val SUMMER_MILLIS = Instant.parse("2026-07-15T12:00:00Z").toEpochMilli()
        val LONDON_REPEATED_FIRST_MILLIS = Instant.parse("2026-10-25T00:15:00Z").toEpochMilli()
        val LONDON_REPEATED_SECOND_MILLIS = Instant.parse("2026-10-25T01:15:00Z").toEpochMilli()
    }
}
