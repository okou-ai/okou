package ai.okou.android.settings

import ai.okou.android.ChatListApiFixture
import ai.okou.android.DefaultModelApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.MainActivityComposeFixture
import ai.okou.android.ProactiveSettingsApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.bounds
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.desc
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.focus
import ai.okou.android.node
import ai.okou.android.openChatListSettings
import ai.okou.android.press
import ai.okou.android.releaseLatches
import ai.okou.android.str
import ai.okou.android.testPreferences
import ai.okou.android.text
import ai.okou.android.waitDesc
import ai.okou.android.waitExists
import ai.okou.android.waitGone
import ai.okou.android.waitIdle
import ai.okou.android.withKeyboardInput
import android.icu.util.TimeZone
import android.os.Looper
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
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
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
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
internal class ProactiveSettingsPageTest : MainActivityComposeFixture {
    @get:Rule override val compose = createAndroidComposeRule<MainActivity>()
    private val app
        get() = compose.activity.application as ProactiveSettingsTestApplication

    private val title = "Proactive services"
    private val kathmandu = TimeZone.getCanonicalID("Asia/Kathmandu")
    private val nativeSwitch = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)

    @After
    fun cleanup() {
        val application = app
        try {
            compose.activityRule.scenario.close()
        } finally {
            application.transport.close()
        }
    }

    @Test
    fun firstDisplayAndReturnKeepSettingsScrollAndKeyboardFocus() {
        val fixture = app.proactive
        val release = CountDownLatch(1)
        fixture.beforeMorningRead = { check(release.await(10, TimeUnit.SECONDS)) }
        releaseLatches(release) {
            withKeyboardProactiveReturn(
                beforeEnter = { assertTrue(fixture.reads.isEmpty()) },
                afterReturn = {
                    desc("Back").performClick()
                    desc("Settings").assertIsDisplayed()
                },
            ) {
                text(title).assertIsDisplayed()
                text("These settings apply in “Workspace A”.").assertIsDisplayed()
                awaitFixtureRead("morning-brief")
                text("Morning Brief").assertDoesNotExist()
                release.countDown()
                val morning = waitForNode(switchMatcher("Morning Brief"))
                morning.assertIsOff()
                val bounds = morning.bounds()
                // iOS inset-grouped cards sit 16dp from a phone's edges.
                assertEquals(OkouControl.pageInset, bounds.left)
                assertTrue(bounds.bottom - bounds.top >= 72.dp)
            }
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
        releaseLatches(read, write) {
            withKeyboardProactiveReturn {
                waitForNode(switchMatcher("Morning Brief"))
                awaitFixtureRead("feed-sources")
                val sourceTitles = listOf("What’s new", "Offers", "System updates")
                sourceTitles.forEach { text(it).assertDoesNotExist() }
                read.countDown()
                val rows = sourceTitles.map {
                    waitForNode(switchMatcher(it, enabled = true)).assertIsToggleable().assertIsOn()
                }
                val positions = rows.map { it.bounds().top }
                assertTrue(positions.zipWithNext().all { (earlier, later) -> earlier < later })
                val offers = rows[1].performScrollTo()
                val detail = str(SettingsR.string.settings_offers_detail)
                offers.focus().assertIsFocused().press(Key.Enter)
                offers.assertIsOff().assertIsFocused().assertTextContains(detail)
                rows[0].assertIsOn().assertIsEnabled()
                rows[2].assertIsOn().assertIsEnabled()
                write.countDown()
                waitForNode(hasText("Couldn’t confirm the change to Offers.")).assertIsDisplayed()
                text(str(UiR.string.okou_retry)).assertDoesNotExist()
                offers.assertIsOn().assertIsFocused().assertTextContains(detail)
                assertEquals(listOf(ProactiveSetting.Offers to false), fixture.writes)
            }
        }
    }

    @Test
    fun missingTimezoneOpensTheCurrentSelectionAndSavesAStandardRegionOutsideTheOldList() {
        val fixture = app.proactive
        fixture.morningNeedsTimezone = true
        compose.withKeyboardInput {
            openProactive()
            waitForNode(switchMatcher("Morning Brief")).assertIsNotEnabled().assertIsOff()
            val trigger = text("Time zone").assertIsDisplayed().focusAndEnter()
            val heading =
                node(
                    hasText("Time zone") and
                        SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading),
                )
            val headingBounds = heading.assertIsDisplayed().bounds()
            timezoneChoice("Shanghai (UTC+8)")
                .assertIsDisplayed()
                .assertIsSelected()
                .assertIsFocused()
            node(hasScrollToIndexAction()).performScrollToKey(kathmandu)
            assertEquals(headingBounds, heading.bounds())
            val choice = timezoneChoice("Kathmandu (UTC+5:45)").focus()
            fixture.morningNeedsTimezone = false
            choice.press(Key.Enter)
            waitIdle { app.snapshotApiPreferences().values.any { it.timezone == kathmandu } }
            val morning = waitForNode(switchMatcher("Morning Brief", enabled = true))
            trigger.assertDoesNotExist()
            morning.assertIsFocused()
            assertTrue(fixture.writes.isEmpty())
        }
    }

    @Test
    fun confirmingTimezoneReturnsFocusToSuggestionsWhenOnlySuggestionsNeededIt() {
        val fixture = app.proactive
        fixture.suggestionsEnabled = true
        fixture.cardsEnabled = true
        fixture.suggestionsNeedsTimezone = true
        compose.withKeyboardInput {
            openProactive()
            waitForNode(hasText("Time zone")).focusAndEnter()
            fixture.suggestionsNeedsTimezone = false
            confirmFocusedShanghaiTimezone()
            node(switchMatcher("Suggestions")).assertIsFocused()
        }
    }

    @Test
    fun confirmingTimezoneReturnsFocusToMorningBriefWhenSuggestionsDisappears() {
        val fixture = app.proactive
        fixture.suggestionsNeedsTimezone = true
        compose.withKeyboardInput {
            openProactive()
            val morning = switchMatcher("Morning Brief")
            waitForNode(morning)
            waitForNode(hasText("Time zone")).focusAndEnter()
            fixture.suggestionsEligible = false
            confirmFocusedShanghaiTimezone()
            node(switchMatcher("Suggestions")).assertDoesNotExist()
            node(morning).assertIsFocused()
        }
    }

    @Test
    fun confirmingTimezoneRestoresFocusWhenMorningBriefFinishesLoadingAfterSuggestionsDisappears() {
        val fixture = app.proactive
        val release = CountDownLatch(1)
        fixture.suggestionsNeedsTimezone = true
        fixture.beforeMorningRead = { check(release.await(10, TimeUnit.SECONDS)) }
        releaseLatches(release) {
            compose.withKeyboardInput {
                openProactive()
                val morning = switchMatcher("Morning Brief")
                val trigger = waitForNode(hasText("Time zone"))
                node(morning).assertDoesNotExist()
                trigger.focusAndEnter()
                fixture.suggestionsEligible = false
                confirmFocusedShanghaiTimezone()
                node(switchMatcher("Suggestions")).assertDoesNotExist()
                node(morning).assertDoesNotExist()
                release.countDown()
                waitForNode(morning).assertIsFocused()
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w720dp-h800dp")
    fun intermediateWidthUsesTheMaterialBottomSheetLimit() {
        openProactiveWithMissingTimezone()
        text("Time zone").performClick()
        assertEquals(608.dp, timezoneChoice("Shanghai (UTC+8)").assertIsDisplayed().bounds().width)
    }

    @Test
    fun rejectedTimezoneRestoresTheRowAndTheNextSelectionClearsFeedback() {
        app.preferenceWrite = { update, save ->
            if (update.timezone == kathmandu) {
                throw ApiFailure.Http(400, "BAD_REQUEST", null, null)
            }
            save().also { app.proactive.morningNeedsTimezone = false }
        }
        openProactiveWithMissingTimezone()
        chooseKathmandu()
        val notice = hasText(str(SettingsR.string.settings_timezone_save_failed))
        waitForNode(notice)
        node(hasText("Time zone") and hasText("Shanghai (UTC+8)"))
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        timezoneChoice("Shanghai (UTC+8)").assertIsSelected().performClick()
        waitForNode(switchMatcher("Morning Brief", enabled = true))
        node(notice).assertDoesNotExist()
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
        val enabledMorning = switchMatcher("Morning Brief", enabled = true)
        waitForNode(enabledMorning)
        text("Time zone").assertDoesNotExist()
        val notice = hasText(str(SettingsR.string.settings_timezone_schedule_update_failed))
        node(notice).assertIsDisplayed()
        text(str(UiR.string.okou_retry)).assertDoesNotExist()
        desc("Back").performClick()
        text("Time zone").performScrollTo().performClick()
        timezoneChoice("Kathmandu (UTC+5:45)").assertIsSelected().performClick()
        waitIdle { writes.get() == 2 }
        waitGone(notice)
        text(title).performScrollTo().performClick()
        waitForNode(enabledMorning)
        node(notice).assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(app.snapshotApiPreferences().values.any { it.timezone == kathmandu })
        }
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
        releaseLatches(release) {
            openProactive()
            val morning = waitForNode(switchMatcher("Morning Brief", enabled = true))
            val suggestions = waitForNode(switchMatcher("Suggestions", enabled = true))
            val morningDetail = str(SettingsR.string.settings_morning_brief_detail)
            val suggestionsDetail = str(SettingsR.string.settings_suggestions_detail)
            val morningBounds = morning.assertIsOff().bounds()
            val suggestionsBounds = suggestions.assertIsOff().bounds()
            morning.performClick().assertIsOn().assertTextContains(morningDetail)
            suggestions.performClick().assertIsOn().assertTextContains(suggestionsDetail)
            assertTrue(started.await(5, TimeUnit.SECONDS))
            text("Saving…").assertDoesNotExist()
            assertEquals(morningBounds, morning.bounds())
            assertEquals(suggestionsBounds, suggestions.bounds())
            release.countDown()
            waitForNode(hasText(str(SettingsR.string.settings_morning_brief_save_failed)))
            morning.assertIsOff().assertTextContains(morningDetail)
            suggestions.assertIsOn().assertTextContains(suggestionsDetail)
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
        releaseLatches(release) {
            openProactive()
            waitForNode(switchMatcher("Morning Brief", enabled = true)).performClick().assertIsOn()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            desc("Back").performClick()
            waitExists(hasText("Default model") and hasClickAction())
            release.countDown()
            waitForNode(hasText(str(SettingsR.string.settings_morning_brief_save_failed)))
        }
    }

    @Test
    fun partialSuggestionsUseTheLinkedChoice() {
        val fixture = app.proactive
        fixture.cardsEnabled = true
        openProactive()
        waitForNode(hasText("Partially enabled")).performClick()
        text("Currently only delivers suggestion cards.").assertIsDisplayed()
        text("Turn both on").assertIsNotFocused().performClick()
        waitForNode(switchMatcher("Suggestions")).assertIsOn()
        compose.waitUntil(10_000) { fixture.cardsEnabled && fixture.suggestionsEnabled }
        assertEquals(listOf(ProactiveSetting.Suggestions to true), fixture.writes)
    }

    @Test
    fun partialSuggestionsSheetFocusesFirstOptionOnlyInKeyboardMode() {
        compose.withKeyboardInput {
            app.proactive.cardsEnabled = true
            openProactive()
            waitForNode(hasText("Partially enabled")).performClick()
            text("Turn both on").assertIsDisplayed().assertIsFocused()
        }
    }

    private fun withKeyboardProactiveReturn(
        beforeEnter: () -> Unit = {},
        afterReturn: () -> Unit = {},
        block: () -> Unit,
    ) {
        compose.withKeyboardInput {
            openOverview()
            beforeEnter()
            val entry = text(title).performScrollTo().focus()
            val entryBounds = entry.assertIsFocused().bounds()
            entry.press(Key.Enter)
            block()
            desc("Back").performClick()
            entry.assertIsFocused().assertIsDisplayed()
            assertEquals(entryBounds, entry.bounds())
            afterReturn()
        }
    }

    private fun awaitFixtureRead(name: String) {
        compose.waitUntil("$name request reaches the fixture", 10_000) {
            // The cache read resumes on Android's main looper, outside the Compose test clock.
            shadowOf(Looper.getMainLooper()).idle()
            name in app.proactive.reads
        }
    }

    private fun confirmFocusedShanghaiTimezone() {
        timezoneChoice("Shanghai (UTC+8)").assertIsFocused().press(Key.Enter)
        waitGone(hasText("Time zone"))
    }

    private fun waitForNode(matcher: SemanticsMatcher) = node(matcher).also { waitExists(matcher) }

    private fun switchMatcher(label: String, enabled: Boolean = false) =
        if (enabled) hasText(label) and nativeSwitch and isEnabled()
        else hasText(label) and nativeSwitch

    private fun timezoneChoice(label: String) = node(hasText(label) and isSelectable())

    private fun SemanticsNodeInteraction.focusAndEnter(): SemanticsNodeInteraction =
        focus().press(Key.Enter)

    private fun openOverview() {
        waitDesc("Settings")
        compose.openChatListSettings()
        waitExists(hasText(title))
        // Wait for Default model above Proactive services so its async catalog load settles first.
        waitExists(hasText("Default model") and hasClickAction())
    }

    private fun openProactive() {
        openOverview()
        text(title).performScrollTo().performClick()
    }

    private fun openProactiveWithMissingTimezone() {
        app.proactive.morningNeedsTimezone = true
        openProactive()
        waitForNode(switchMatcher("Morning Brief"))
    }

    private fun chooseKathmandu() {
        text("Time zone").performClick()
        node(hasScrollToIndexAction()).performScrollToKey(kathmandu)
        timezoneChoice("Kathmandu (UTC+5:45)").performClick()
    }
}
