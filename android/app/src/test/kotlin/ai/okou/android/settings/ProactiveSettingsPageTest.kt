package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.api.httpError
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R as SettingsR
import android.icu.util.TimeZone
import android.os.Looper
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import java.util.concurrent.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

class ProactiveSettingsTestApplication : TestOkouApplication() {
    internal lateinit var transport: ChatListApiFixture
    internal lateinit var proactive: ProactiveSettingsApiFixture

    override fun onCreate() {
        transport = ChatListApiFixture()
        DefaultModelApiFixture(transport).apply { selectAutoElsewhere() }
        proactive = transport.installProactiveSettings()
        chatService = transport.service
        proactivePreferencesService = transport.service.settings.proactivePreferences
        initialPreferences = testPreferences().copy(timezone = "Asia/Shanghai")
        super.onCreate()
    }
}

@Config(sdk = [35], qualifiers = "en-rUS", application = ProactiveSettingsTestApplication::class)
internal class ProactiveSettingsPageTest : MainActivityFixture() {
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
    @KeyboardInput
    fun sourceSwitchesLoadInOrderAndKeepKeyboardFocusThroughRollbackAndBack() {
        val read = CountDownLatch(1)
        val write = CountDownLatch(1)
        val fixture = app.proactive
        fixture.beforeSourcesReadResponse = { check(read.await(10, TimeUnit.SECONDS)) }
        fixture.beforeSourceWriteResponse = { check(write.await(10, TimeUnit.SECONDS)) }
        fixture.sourceWriteStatus = 400
        releaseLatches(read, write) {
            withProactiveReturn {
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
    @Config(qualifiers = "en-rUS-w720dp-h800dp")
    fun intermediateWidthUsesTheMaterialBottomSheetLimit() {
        openProactiveWithMissingTimezone()
        text("Time zone").performClick()
        assertEquals(608.dp, awaitTimezoneChoice("Shanghai (UTC+8)").displayedBounds().width)
    }

    @Test
    fun rejectedTimezoneRestoresTheRowAndTheNextSelectionClearsFeedback() {
        app.preferenceWrite = { update, save ->
            if (update.timezone == kathmandu) throw httpError(400, "BAD_REQUEST")
            save().also { app.proactive.morningNeedsTimezone = false }
        }
        openProactiveWithMissingTimezone()
        chooseKathmandu()
        val notice = hasText(str(SettingsR.string.settings_timezone_save_failed))
        waitForNode(notice)
        node(hasText("Time zone") and hasText("Shanghai (UTC+8)"))
            .assertIsDisplayed()
            .assertEnabledAndClick()
        awaitTimezoneChoice("Shanghai (UTC+8)").assertIsSelected().performClick()
        waitForNode(switchMatcher("Morning Brief", enabled = true))
        node(notice).assertDoesNotExist()
    }

    @Test
    @KeyboardInput
    fun partialSuggestionsSheetFocusesFirstOptionOnlyInKeyboardMode() {
        app.proactive.cardsEnabled = true
        openProactive()
        waitForNode(hasText("Partially enabled")).performClick()
        text("Turn both on").assertDisplayedAndFocused()
    }

    private fun withProactiveReturn(
        beforeEnter: () -> Unit = {},
        afterReturn: () -> Unit = {},
        block: () -> Unit,
    ) {

        openOverview()
        beforeEnter()
        val entry = text(title).performScrollTo().focus()
        val entryBounds = entry.assertIsFocused().bounds()
        entry.press(Key.Enter)
        block()
        clickBackAndExpect { entry.assertIsFocused().assertIsDisplayed() }
        assertEquals(entryBounds, entry.bounds())
        afterReturn()
    }

    private fun awaitFixtureRead(name: String) =
        compose.waitUntil("$name request reaches the fixture", 10_000) {
            // The cache read resumes on Android's main looper, outside the Compose test clock.
            shadowOf(Looper.getMainLooper()).idle()
            name in app.proactive.reads
        }

    private fun waitForNode(matcher: SemanticsMatcher) = node(matcher).also { waitExists(matcher) }

    private fun switchMatcher(label: String, enabled: Boolean = false) =
        if (enabled) hasText(label) and nativeSwitch and isEnabled()
        else hasText(label) and nativeSwitch

    private fun timezoneChoice(label: String) = node(hasText(label) and isSelectable())

    private fun awaitTimezoneChoice(label: String) =
        awaitMainMatch(hasText(label) and isSelectable())

    private fun openOverview() {
        waitDesc("Settings")
        compose.openChatListSettings()
        compose.settingsRow("Default model")
        // Wait for Default model above Proactive services so its async catalog load settles first.
        waitExists(hasText("Default model") and hasClickAction())
        compose.settingsRow(title)
    }

    private fun openProactive() {
        openOverview()
        text(title).scrollAndClick()
    }

    private fun openProactiveWithMissingTimezone() {
        app.proactive.morningNeedsTimezone = true
        openProactive()
        waitForNode(switchMatcher("Morning Brief"))
    }

    private fun chooseKathmandu() {
        text("Time zone").performClick()
        awaitMainMatch(hasScrollToIndexAction() and hasAnyAncestor(isDialog()))
            .performScrollToKey(kathmandu)
        timezoneChoice("Kathmandu (UTC+5:45)").performClick()
    }
}
