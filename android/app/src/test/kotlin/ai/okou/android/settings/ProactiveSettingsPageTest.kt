package ai.okou.android.settings

import ai.okou.android.ChatListApiFixture
import ai.okou.android.DefaultModelApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.ProactiveSettingsApiFixture
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.openChatListSettings
import ai.okou.android.preferences.timezoneOptions
import ai.okou.android.testPreferences
import android.icu.util.TimeZone
import android.os.Looper
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsToggleable
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

class ProactiveSettingsTestApplication : TestOkouApplication() {
    internal lateinit var transport: ChatListApiFixture
    internal lateinit var proactive: ProactiveSettingsApiFixture

    override fun onCreate() {
        transport = ChatListApiFixture()
        DefaultModelApiFixture(transport).apply { selectAutoElsewhere() }
        proactive = ProactiveSettingsApiFixture(transport)
        chatService = transport.service
        proactivePreferencesService = transport.service.proactivePreferences
        initialPreferences = testPreferences().copy(timezone = "Asia/Shanghai")
        super.onCreate()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = ProactiveSettingsTestApplication::class)
class ProactiveSettingsPageTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app
        get() = compose.activity.application as ProactiveSettingsTestApplication

    private val title = "Proactive services"
    private val nativeSwitch = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)

    @After
    fun cleanup() {
        val application = app
        compose.activityRule.scenario.close()
        application.transport.close()
    }

    @Test
    fun firstDisplayAndReturnKeepSettingsScrollAndKeyboardFocus() {
        val fixture = app.proactive
        val release = CountDownLatch(1)
        fixture.beforeMorningRead = { check(release.await(10, TimeUnit.SECONDS)) }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            openOverview()
            assertTrue(fixture.reads.isEmpty())
            val entry = compose.onNodeWithText(title).performScrollTo()
            entry.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            val entryBounds = entry.assertIsFocused().getUnclippedBoundsInRoot()
            entry.performKeyInput { pressKey(Key.Enter) }
            compose.onNodeWithText(title).assertIsDisplayed()
            compose.onNodeWithText("These settings apply in “Workspace A”.").assertIsDisplayed()
            compose.waitUntil("Morning Brief request reaches the fixture", 10_000) {
                // The cache read resumes on Android's main looper, outside the Compose test clock.
                shadowOf(Looper.getMainLooper()).idle()
                "morning-brief" in fixture.reads
            }
            compose.onNodeWithText("Morning Brief").assertDoesNotExist()

            release.countDown()
            val morning = compose.onNode(hasText("Morning Brief") and nativeSwitch)
            compose.waitUntilExactlyOneExists(hasText("Morning Brief") and nativeSwitch, 10_000)
            morning.assertIsOff()
            val bounds = morning.getUnclippedBoundsInRoot()
            assertEquals(24.dp, bounds.left)
            assertTrue(bounds.bottom - bounds.top >= 72.dp)
            compose.onNodeWithContentDescription("Back").performClick()
            entry.assertIsFocused().assertIsDisplayed()
            assertEquals(entryBounds, entry.getUnclippedBoundsInRoot())
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithContentDescription("Settings").assertIsDisplayed()
        } finally {
            release.countDown()
            instrumentation.setInTouchMode(true)
        }
    }

    @Test
    fun sourceSwitchesLoadInOrderAndKeepKeyboardFocusThroughRollbackAndBack() {
        val read = CountDownLatch(1)
        val write = CountDownLatch(1)
        val fixture = app.proactive
        fixture.beforeSourcesReadResponse = { check(read.await(10, TimeUnit.SECONDS)) }
        fixture.beforeSourceWriteResponse = { check(write.await(10, TimeUnit.SECONDS)) }
        fixture.sourceWriteStatus = 400
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            openOverview()
            val entry = compose.onNodeWithText(title).performScrollTo()
            entry.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            val entryBounds = entry.assertIsFocused().getUnclippedBoundsInRoot()
            entry.performKeyInput { pressKey(Key.Enter) }
            compose.waitUntilExactlyOneExists(hasText("Morning Brief") and nativeSwitch, 10_000)
            compose.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                "feed-sources" in fixture.reads
            }
            val sourceTitles = listOf("What’s new", "Offers", "System updates")
            sourceTitles.forEach { compose.onNodeWithText(it).assertDoesNotExist() }
            read.countDown()

            val switches = sourceTitles.map { hasText(it) and nativeSwitch and isEnabled() }
            switches.forEach { compose.waitUntilExactlyOneExists(it, 10_000) }
            val rows = switches.map { compose.onNode(it).assertIsToggleable().assertIsOn() }
            val positions = rows.map { it.getUnclippedBoundsInRoot().top }
            assertTrue(positions.zipWithNext().all { (earlier, later) -> earlier < later })

            val offers = rows[1].performScrollTo()
            val detail = app.getString(SettingsR.string.settings_offers_detail)
            offers.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            offers.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            offers.assertIsOff().assertIsFocused().assertTextContains(detail)
            rows[0].assertIsOn().assertIsEnabled()
            rows[2].assertIsOn().assertIsEnabled()
            write.countDown()

            val failure = hasText("Couldn’t confirm the change to Offers.")
            compose.waitUntilExactlyOneExists(failure, 10_000)
            compose.onNode(failure).assertIsDisplayed()
            compose.onNodeWithText(app.getString(R.string.retry)).assertDoesNotExist()
            offers.assertIsOn().assertIsFocused().assertTextContains(detail)
            assertEquals(listOf(ProactiveSetting.Offers to false), fixture.writes)
            compose.onNodeWithContentDescription("Back").performClick()
            entry.assertIsFocused().assertIsDisplayed()
            assertEquals(entryBounds, entry.getUnclippedBoundsInRoot())
        } finally {
            read.countDown()
            write.countDown()
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun missingTimezoneOpensTheCurrentSelectionAndSavesAStandardRegionOutsideTheOldList() {
        val fixture = app.proactive
        fixture.morningNeedsTimezone = true
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            openOverview()
            compose.onNodeWithText(title).performScrollTo().performClick()
            compose.waitUntilExactlyOneExists(hasText("Morning Brief") and nativeSwitch, 10_000)
            compose
                .onNode(hasText("Morning Brief") and nativeSwitch)
                .assertIsNotEnabled()
                .assertIsOff()
            val trigger = compose.onNodeWithText("Time zone").assertIsDisplayed()
            trigger.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            trigger.performKeyInput { pressKey(Key.Enter) }
            val heading =
                compose.onNode(
                    hasText("Time zone") and
                        SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading),
                )
            val headingBounds = heading.assertIsDisplayed().getUnclippedBoundsInRoot()
            compose
                .onNode(hasText("Shanghai (UTC+8)") and isSelectable())
                .assertIsDisplayed()
                .assertIsSelected()
                .assertIsFocused()

            val kathmandu = TimeZone.getCanonicalID("Asia/Kathmandu")
            compose.onNode(hasScrollToIndexAction()).performScrollToKey(kathmandu)
            assertEquals(headingBounds, heading.getUnclippedBoundsInRoot())
            val choice = compose.onNode(hasText("Kathmandu (UTC+5:45)") and isSelectable())
            choice.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            fixture.morningNeedsTimezone = false
            choice.performKeyInput { pressKey(Key.Enter) }
            compose.waitUntil(10_000) {
                compose.runOnIdle {
                    app.snapshotApiPreferences().values.any { it.timezone == kathmandu }
                }
            }
            val morning = hasText("Morning Brief") and nativeSwitch and isEnabled()
            compose.waitUntilExactlyOneExists(morning, 10_000)
            trigger.assertDoesNotExist()
            compose.onNode(morning).assertIsFocused()
            assertTrue(fixture.writes.isEmpty())
        } finally {
            instrumentation.setInTouchMode(true)
        }
    }

    @Test
    fun confirmingTimezoneReturnsFocusToSuggestionsWhenOnlySuggestionsNeededIt() {
        val fixture = app.proactive
        fixture.suggestionsEnabled = true
        fixture.cardsEnabled = true
        fixture.suggestionsNeedsTimezone = true
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            openOverview()
            compose.onNodeWithText(title).performScrollTo().performClick()
            compose.waitUntilExactlyOneExists(hasText("Time zone"), 10_000)
            val trigger = compose.onNodeWithText("Time zone")
            trigger.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            trigger.performKeyInput { pressKey(Key.Enter) }
            val choice = compose.onNode(hasText("Shanghai (UTC+8)") and isSelectable())
            fixture.suggestionsNeedsTimezone = false
            choice.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            compose.waitUntilDoesNotExist(hasText("Time zone"), 10_000)
            compose.onNode(hasText("Suggestions") and nativeSwitch).assertIsFocused()
        } finally {
            instrumentation.setInTouchMode(true)
        }
    }

    @Test
    fun confirmingTimezoneReturnsFocusToMorningBriefWhenSuggestionsDisappears() {
        val fixture = app.proactive
        fixture.suggestionsNeedsTimezone = true
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            openOverview()
            compose.onNodeWithText(title).performScrollTo().performClick()
            val trigger = compose.onNodeWithText("Time zone")
            val morning = hasText("Morning Brief") and nativeSwitch
            compose.waitUntilExactlyOneExists(morning, 10_000)
            compose.waitUntilExactlyOneExists(hasText("Time zone"), 10_000)
            trigger.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            trigger.performKeyInput { pressKey(Key.Enter) }
            fixture.suggestionsEligible = false
            compose
                .onNode(hasText("Shanghai (UTC+8)") and isSelectable())
                .assertIsFocused()
                .performKeyInput { pressKey(Key.Enter) }
            compose.waitUntilDoesNotExist(hasText("Time zone"), 10_000)
            compose.onNode(hasText("Suggestions") and nativeSwitch).assertDoesNotExist()
            compose.onNode(morning).assertIsFocused()
        } finally {
            instrumentation.setInTouchMode(true)
        }
    }

    @Test
    fun confirmingTimezoneRestoresFocusWhenMorningBriefFinishesLoadingAfterSuggestionsDisappears() {
        val fixture = app.proactive
        val release = CountDownLatch(1)
        fixture.suggestionsNeedsTimezone = true
        fixture.beforeMorningRead = { check(release.await(10, TimeUnit.SECONDS)) }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            openOverview()
            compose.onNodeWithText(title).performScrollTo().performClick()
            val trigger = compose.onNodeWithText("Time zone")
            val morning = hasText("Morning Brief") and nativeSwitch
            compose.waitUntilExactlyOneExists(hasText("Time zone"), 10_000)
            compose.onNode(morning).assertDoesNotExist()
            trigger.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            trigger.performKeyInput { pressKey(Key.Enter) }
            fixture.suggestionsEligible = false
            compose
                .onNode(hasText("Shanghai (UTC+8)") and isSelectable())
                .assertIsFocused()
                .performKeyInput { pressKey(Key.Enter) }
            compose.waitUntilDoesNotExist(hasText("Time zone"), 10_000)
            compose.onNode(hasText("Suggestions") and nativeSwitch).assertDoesNotExist()
            compose.onNode(morning).assertDoesNotExist()

            release.countDown()
            compose.waitUntilExactlyOneExists(morning, 10_000)
            compose.onNode(morning).assertIsFocused()
        } finally {
            release.countDown()
            instrumentation.setInTouchMode(true)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w720dp-h800dp")
    fun intermediateWidthUsesTheMaterialBottomSheetLimit() {
        openProactiveWithMissingTimezone()
        compose.onNodeWithText("Time zone").performClick()
        val choice = compose.onNode(hasText("Shanghai (UTC+8)") and isSelectable())
        val bounds = choice.assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals(608.dp, bounds.right - bounds.left)
    }

    @Test
    fun rejectedTimezoneRestoresTheRowAndTheNextSelectionClearsFeedback() {
        app.preferenceWrite = { update, save ->
            if (update.timezone == TimeZone.getCanonicalID("Asia/Kathmandu")) {
                throw ApiFailure.Http(400, "BAD_REQUEST", null, null)
            }
            save().also { app.proactive.morningNeedsTimezone = false }
        }
        openProactiveWithMissingTimezone()
        chooseKathmandu()

        val notice = hasText(app.getString(SettingsR.string.settings_timezone_save_failed))
        compose.waitUntilExactlyOneExists(notice, 10_000)
        val trigger = compose.onNode(hasText("Time zone") and hasText("Shanghai (UTC+8)"))
        trigger.assertIsDisplayed().assertIsEnabled().performClick()
        compose.onNode(hasText("Shanghai (UTC+8)") and isSelectable()).assertIsSelected()
        compose.onNode(hasText("Shanghai (UTC+8)") and isSelectable()).performClick()
        compose.waitUntilExactlyOneExists(
            hasText("Morning Brief") and nativeSwitch and isEnabled(),
            10_000,
        )
        compose.onNode(notice).assertDoesNotExist()
    }

    @Test
    fun savedTimezoneCanRepairTheScheduleFromTheSettingsPicker() {
        val writes = AtomicInteger()
        app.preferenceWrite = { _, save ->
            save().also {
                app.proactive.morningNeedsTimezone = false
                if (writes.incrementAndGet() == 1) {
                    throw ApiFailure.Http(409, "CONFLICT", null, null)
                }
            }
        }
        openProactiveWithMissingTimezone()
        chooseKathmandu()

        compose.waitUntilExactlyOneExists(
            hasText("Morning Brief") and nativeSwitch and isEnabled(),
            10_000,
        )
        compose.onNodeWithText("Time zone").assertDoesNotExist()
        val notice =
            hasText(app.getString(SettingsR.string.settings_timezone_schedule_update_failed))
        compose.onNode(notice).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.retry)).assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Time zone").performScrollTo().performClick()
        compose
            .onNode(hasText("Kathmandu (UTC+5:45)") and isSelectable())
            .assertIsSelected()
            .performClick()
        compose.waitUntil(10_000) { compose.runOnIdle { writes.get() == 2 } }
        compose.waitUntilDoesNotExist(notice, 10_000)
        compose.onNodeWithText(title).performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(
            hasText("Morning Brief") and nativeSwitch and isEnabled(),
            10_000,
        )
        compose.onNode(notice).assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(
                app.snapshotApiPreferences().values.any {
                    it.timezone == TimeZone.getCanonicalID("Asia/Kathmandu")
                },
            )
        }
    }

    @Test
    fun timezoneOrderAccountsForDaylightSavingAndSortsEqualOffsetsByCity() {
        val utcName = app.getString(UiR.string.settings_timezone_utc)
        val winter =
            timezoneOptions(
                "Europe/London",
                Locale.US,
                utcName,
                Instant.parse("2026-01-15T12:00:00Z").toEpochMilli(),
            )
        val summer =
            timezoneOptions(
                "Europe/London",
                Locale.US,
                utcName,
                Instant.parse("2026-07-15T12:00:00Z").toEpochMilli(),
            )
        val londonInWinter = winter.indexOfFirst { it.id == "Europe/London" }
        val monroviaInWinter = winter.indexOfFirst { it.id == "Africa/Monrovia" }
        val londonInSummer = summer.indexOfFirst { it.id == "Europe/London" }
        val monroviaInSummer = summer.indexOfFirst { it.id == "Africa/Monrovia" }
        assertEquals(0, winter[londonInWinter].offsetMinutes)
        assertEquals(0, winter[monroviaInWinter].offsetMinutes)
        assertTrue(londonInWinter < monroviaInWinter)
        assertEquals(60, summer[londonInSummer].offsetMinutes)
        assertEquals(0, summer[monroviaInSummer].offsetMinutes)
        assertTrue(monroviaInSummer < londonInSummer)
        val offsets = summer.mapNotNull { it.offsetMinutes }
        assertEquals(offsets.sorted(), offsets)
    }

    @Test
    @Config(sdk = [28, 35])
    fun savedIanaAliasUsesTheLocalizedNameOfItsCanonicalZone() {
        val saved = "Asia/Kathmandu"
        val canonical = TimeZone.getCanonicalID(saved)
        val options = timezoneOptions(saved, Locale.SIMPLIFIED_CHINESE, "协调世界时")
        assertTrue(options.any { it.id == "Pacific/Chatham" })
        assertTrue(options.any { it.id == "Etc/UTC" })
        val matching = options.filter { TimeZone.getCanonicalID(it.id) == canonical }
        assertEquals(saved, matching.single().id)
        assertEquals("加德满都", matching.single().name)
    }

    @Test
    fun optimisticTogglesKeepTheirDescriptionsAndReportRejectionWithSnackbar() {
        val started = CountDownLatch(2)
        val release = CountDownLatch(1)
        val previous = app.transport.commandResponse
        app.proactive.morningWriteStatus = 400
        app.transport.commandResponse = { request ->
            if (
                request.method == "PUT" &&
                    request.requestUrl?.encodedPath in
                        setOf(
                            "/api/preferences/morning-brief",
                            "/api/preferences/proactive-suggestions/with-feed",
                        )
            ) {
                started.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
            previous(request)
        }
        try {
            openOverview()
            compose.onNodeWithText(title).performScrollTo().performClick()
            val morningSwitch = hasText("Morning Brief") and nativeSwitch and isEnabled()
            val suggestionsSwitch = hasText("Suggestions") and nativeSwitch and isEnabled()
            compose.waitUntilExactlyOneExists(morningSwitch, 10_000)
            compose.waitUntilExactlyOneExists(suggestionsSwitch, 10_000)
            val morning = compose.onNode(morningSwitch)
            val suggestions = compose.onNode(suggestionsSwitch)
            val morningDetail = app.getString(SettingsR.string.settings_morning_brief_detail)
            val suggestionsDetail = app.getString(SettingsR.string.settings_suggestions_detail)
            val morningBounds = morning.assertIsOff().getUnclippedBoundsInRoot()
            val suggestionsBounds = suggestions.assertIsOff().getUnclippedBoundsInRoot()

            morning.performClick().assertIsOn().assertTextContains(morningDetail)
            suggestions.performClick().assertIsOn().assertTextContains(suggestionsDetail)
            assertTrue(started.await(5, TimeUnit.SECONDS))
            compose.onNodeWithText("Saving…").assertDoesNotExist()
            assertEquals(morningBounds, morning.getUnclippedBoundsInRoot())
            assertEquals(suggestionsBounds, suggestions.getUnclippedBoundsInRoot())

            release.countDown()
            val failure =
                hasText(app.getString(SettingsR.string.settings_morning_brief_save_failed))
            compose.waitUntilExactlyOneExists(failure, 10_000)
            morning.assertIsOff().assertTextContains(morningDetail)
            suggestions.assertIsOn().assertTextContains(suggestionsDetail)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun returningToSettingsOverviewDisplaysInFlightToggleFailureSnackbar() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        app.proactive.morningWriteStatus = 400
        app.proactive.beforeMorningWrite = {
            started.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        try {
            openOverview()
            compose.onNodeWithText(title).performScrollTo().performClick()
            val morningSwitch = hasText("Morning Brief") and nativeSwitch and isEnabled()
            compose.waitUntilExactlyOneExists(morningSwitch, 10_000)
            compose.onNode(morningSwitch).performClick().assertIsOn()
            assertTrue(started.await(5, TimeUnit.SECONDS))

            compose.onNodeWithContentDescription("Back").performClick()
            compose.waitUntilExactlyOneExists(hasText("Default model") and hasClickAction(), 10_000)

            release.countDown()
            val failure =
                hasText(app.getString(SettingsR.string.settings_morning_brief_save_failed))
            compose.waitUntilExactlyOneExists(failure, 10_000)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun partialSuggestionsUseTheLinkedChoice() {
        val fixture = app.proactive
        fixture.cardsEnabled = true
        openOverview()
        compose.onNodeWithText(title).performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(hasText("Partially enabled"), 10_000)
        compose.onNodeWithText("Partially enabled").performClick()
        compose.onNodeWithText("Currently only delivers suggestion cards.").assertIsDisplayed()
        compose.onNodeWithText("Turn both on").assertIsNotFocused().performClick()
        compose.waitUntilExactlyOneExists(hasText("Suggestions") and nativeSwitch, 10_000)
        compose.onNode(hasText("Suggestions") and nativeSwitch).assertIsOn()
        compose.waitUntil(10_000) { fixture.cardsEnabled && fixture.suggestionsEnabled }
        assertEquals(listOf(ProactiveSetting.Suggestions to true), fixture.writes)
    }

    @Test
    fun partialSuggestionsSheetFocusesFirstOptionOnlyInKeyboardMode() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            app.proactive.cardsEnabled = true
            openOverview()
            compose.onNodeWithText(title).performScrollTo().performClick()
            compose.waitUntilExactlyOneExists(hasText("Partially enabled"), 10_000)
            compose.onNodeWithText("Partially enabled").performClick()
            compose.onNodeWithText("Turn both on").assertIsDisplayed().assertIsFocused()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    private fun openOverview() {
        compose.waitUntilExactlyOneExists(hasContentDescription("Settings"), 10_000)
        compose.openChatListSettings()
        compose.waitUntilExactlyOneExists(hasText(title), 10_000)
        // Wait for Default model above Proactive services so its async catalog load settles first.
        compose.waitUntilExactlyOneExists(hasText("Default model") and hasClickAction(), 10_000)
    }

    private fun openProactiveWithMissingTimezone() {
        app.proactive.morningNeedsTimezone = true
        openOverview()
        compose.onNodeWithText(title).performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(hasText("Morning Brief") and nativeSwitch, 10_000)
    }

    private fun chooseKathmandu() {
        compose.onNodeWithText("Time zone").performClick()
        compose
            .onNode(hasScrollToIndexAction())
            .performScrollToKey(TimeZone.getCanonicalID("Asia/Kathmandu"))
        compose.onNode(hasText("Kathmandu (UTC+5:45)") and isSelectable()).performClick()
    }
}
