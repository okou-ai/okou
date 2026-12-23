package ai.okou.android.settings

import ai.okou.android.ChatListApiFixture
import ai.okou.android.DefaultModelApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.ProactiveSettingsApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.openChatListSettings
import ai.okou.android.releaseLatches
import ai.okou.android.testPreferences
import ai.okou.android.withKeyboardInput
import android.icu.util.TimeZone
import android.os.Looper
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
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
                    compose.onNodeWithContentDescription("Back").performClick()
                    compose.onNodeWithContentDescription("Settings").assertIsDisplayed()
                },
            ) {
                compose.onNodeWithText(title).assertIsDisplayed()
                compose.onNodeWithText("These settings apply in “Workspace A”.").assertIsDisplayed()
                awaitFixtureRead("morning-brief")
                compose.onNodeWithText("Morning Brief").assertDoesNotExist()

                release.countDown()
                val morning = waitForNode(switchMatcher("Morning Brief"))
                morning.assertIsOff()
                val bounds = morning.getUnclippedBoundsInRoot()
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
                sourceTitles.forEach { compose.onNodeWithText(it).assertDoesNotExist() }
                read.countDown()

                val rows = sourceTitles.map {
                    waitForNode(switchMatcher(it, enabled = true)).assertIsToggleable().assertIsOn()
                }
                val positions = rows.map { it.getUnclippedBoundsInRoot().top }
                assertTrue(positions.zipWithNext().all { (earlier, later) -> earlier < later })

                val offers = rows[1].performScrollTo()
                val detail = app.getString(SettingsR.string.settings_offers_detail)
                offers.requestFocus().assertIsFocused().performKeyInput { pressKey(Key.Enter) }
                offers.assertIsOff().assertIsFocused().assertTextContains(detail)
                rows[0].assertIsOn().assertIsEnabled()
                rows[2].assertIsOn().assertIsEnabled()
                write.countDown()

                waitForNode(hasText("Couldn’t confirm the change to Offers.")).assertIsDisplayed()
                compose.onNodeWithText(app.getString(UiR.string.okou_retry)).assertDoesNotExist()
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
            val trigger = compose.onNodeWithText("Time zone").assertIsDisplayed().focusAndEnter()
            val heading =
                compose.onNode(
                    hasText("Time zone") and
                        SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading),
                )
            val headingBounds = heading.assertIsDisplayed().getUnclippedBoundsInRoot()
            timezoneChoice("Shanghai (UTC+8)")
                .assertIsDisplayed()
                .assertIsSelected()
                .assertIsFocused()

            val kathmandu = TimeZone.getCanonicalID("Asia/Kathmandu")
            compose.onNode(hasScrollToIndexAction()).performScrollToKey(kathmandu)
            assertEquals(headingBounds, heading.getUnclippedBoundsInRoot())
            val choice = timezoneChoice("Kathmandu (UTC+5:45)").requestFocus()
            fixture.morningNeedsTimezone = false
            choice.performKeyInput { pressKey(Key.Enter) }
            compose.waitUntil(10_000) {
                compose.runOnIdle {
                    app.snapshotApiPreferences().values.any { it.timezone == kathmandu }
                }
            }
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
            compose.onNode(switchMatcher("Suggestions")).assertIsFocused()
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
            compose.onNode(switchMatcher("Suggestions")).assertDoesNotExist()
            compose.onNode(morning).assertIsFocused()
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
                compose.onNode(morning).assertDoesNotExist()
                trigger.focusAndEnter()
                fixture.suggestionsEligible = false
                confirmFocusedShanghaiTimezone()
                compose.onNode(switchMatcher("Suggestions")).assertDoesNotExist()
                compose.onNode(morning).assertDoesNotExist()

                release.countDown()
                waitForNode(morning).assertIsFocused()
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w720dp-h800dp")
    fun intermediateWidthUsesTheMaterialBottomSheetLimit() {
        openProactiveWithMissingTimezone()
        compose.onNodeWithText("Time zone").performClick()
        val bounds =
            timezoneChoice("Shanghai (UTC+8)").assertIsDisplayed().getUnclippedBoundsInRoot()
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
        waitForNode(notice)
        compose
            .onNode(hasText("Time zone") and hasText("Shanghai (UTC+8)"))
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        timezoneChoice("Shanghai (UTC+8)").assertIsSelected().performClick()
        waitForNode(switchMatcher("Morning Brief", enabled = true))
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

        val enabledMorning = switchMatcher("Morning Brief", enabled = true)
        waitForNode(enabledMorning)
        compose.onNodeWithText("Time zone").assertDoesNotExist()
        val notice =
            hasText(app.getString(SettingsR.string.settings_timezone_schedule_update_failed))
        compose.onNode(notice).assertIsDisplayed()
        compose.onNodeWithText(app.getString(UiR.string.okou_retry)).assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Time zone").performScrollTo().performClick()
        timezoneChoice("Kathmandu (UTC+5:45)").assertIsSelected().performClick()
        compose.waitUntil(10_000) { compose.runOnIdle { writes.get() == 2 } }
        compose.waitUntilDoesNotExist(notice, 10_000)
        compose.onNodeWithText(title).performScrollTo().performClick()
        waitForNode(enabledMorning)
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
            waitForNode(hasText(app.getString(SettingsR.string.settings_morning_brief_save_failed)))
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

            compose.onNodeWithContentDescription("Back").performClick()
            waitForNode(hasText("Default model") and hasClickAction())

            release.countDown()
            waitForNode(hasText(app.getString(SettingsR.string.settings_morning_brief_save_failed)))
        }
    }

    @Test
    fun partialSuggestionsUseTheLinkedChoice() {
        val fixture = app.proactive
        fixture.cardsEnabled = true
        openProactive()
        waitForNode(hasText("Partially enabled")).performClick()
        compose.onNodeWithText("Currently only delivers suggestion cards.").assertIsDisplayed()
        compose.onNodeWithText("Turn both on").assertIsNotFocused().performClick()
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
            compose.onNodeWithText("Turn both on").assertIsDisplayed().assertIsFocused()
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
            val entry = compose.onNodeWithText(title).performScrollTo().requestFocus()
            val entryBounds = entry.assertIsFocused().getUnclippedBoundsInRoot()
            entry.performKeyInput { pressKey(Key.Enter) }
            block()
            compose.onNodeWithContentDescription("Back").performClick()
            entry.assertIsFocused().assertIsDisplayed()
            assertEquals(entryBounds, entry.getUnclippedBoundsInRoot())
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
        timezoneChoice("Shanghai (UTC+8)").assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        compose.waitUntilDoesNotExist(hasText("Time zone"), 10_000)
    }

    private fun waitForNode(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        compose.waitUntilExactlyOneExists(matcher, 10_000)
        return compose.onNode(matcher)
    }

    private fun switchMatcher(label: String, enabled: Boolean = false) =
        if (enabled) hasText(label) and nativeSwitch and isEnabled()
        else hasText(label) and nativeSwitch

    private fun timezoneChoice(label: String) = compose.onNode(hasText(label) and isSelectable())

    private fun SemanticsNodeInteraction.requestFocus(): SemanticsNodeInteraction {
        performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        return this
    }

    private fun SemanticsNodeInteraction.focusAndEnter(): SemanticsNodeInteraction =
        requestFocus().performKeyInput { pressKey(Key.Enter) }

    private fun openOverview() {
        waitForNode(hasContentDescription("Settings"))
        compose.openChatListSettings()
        waitForNode(hasText(title))
        // Wait for Default model above Proactive services so its async catalog load settles first.
        waitForNode(hasText("Default model") and hasClickAction())
    }

    private fun openProactive() {
        openOverview()
        compose.onNodeWithText(title).performScrollTo().performClick()
    }

    private fun openProactiveWithMissingTimezone() {
        app.proactive.morningNeedsTimezone = true
        openProactive()
        waitForNode(switchMatcher("Morning Brief"))
    }

    private fun chooseKathmandu() {
        compose.onNodeWithText("Time zone").performClick()
        compose
            .onNode(hasScrollToIndexAction())
            .performScrollToKey(TimeZone.getCanonicalID("Asia/Kathmandu"))
        timezoneChoice("Kathmandu (UTC+5:45)").performClick()
    }
}
