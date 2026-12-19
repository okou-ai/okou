package ai.okou.android.settings

import ai.okou.android.ChatListApiFixture
import ai.okou.android.OkouTheme
import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.withTestFontScale
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "de-rDE-w320dp-h780dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EmailSubscriptionSettingTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val owner = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val api = ChatListApiFixture()
    private val read = CompletableDeferred<Unit>()
    private val write = CompletableDeferred<Unit>()
    private val notices = mutableListOf<SettingsNotice>()

    @After
    fun closeOwner() {
        try {
            owner.cancel()
        } finally {
            api.close()
        }
    }

    @Test
    fun initialReadKeepsTheDescriptionInPlaceAtLargeFont() = withOpenSheet {
        compose.mainClock.advanceTimeBy(300)
        val loading =
            compose.onNodeWithContentDescription(text(SettingsR.string.settings_email_refreshing))
        val description = compose.onNodeWithText(text(SettingsR.string.settings_email_scope))
        val before = description.assertIsDisplayed().getUnclippedBoundsInRoot()
        val placeholder = loading.assertIsDisplayed().getUnclippedBoundsInRoot()
        compose.onNodeWithText(text(SettingsR.string.settings_email_receive)).assertDoesNotExist()

        compose.runOnIdle { read.complete(Unit) }

        val row = switch().assertIsDisplayed().assertIsOff().assertIsEnabled()
        assertEquals(placeholder, row.getUnclippedBoundsInRoot())
        assertEquals(before, description.getUnclippedBoundsInRoot())
        loading.assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w640dp-h360dp")
    fun compactPanelUsesTheFullHeaderWidthAndAlignsTheDescriptionAndSwitch() {
        read.complete(Unit)
        withOpenSheet {
            val bar = compose.onNodeWithTag("compact-panel-top-app-bar").getUnclippedBoundsInRoot()
            val description =
                compose
                    .onNodeWithText(text(SettingsR.string.settings_email_scope))
                    .assertIsDisplayed()
                    .getUnclippedBoundsInRoot()
            val toggle = switch().assertIsDisplayed().getUnclippedBoundsInRoot()
            assertEquals(bar.left + 16.dp, description.left)
            assertEquals(description.left, toggle.left)
            assertEquals(bar.right - 16.dp, toggle.right)
        }
    }

    @Test
    fun optimisticToggleStaysEnabledSilentlyAndShowsPanelSnackbarOnFailure() {
        read.complete(Unit)
        withOpenSheet {
            val row = switch().assertIsOff().assertIsEnabled()
            val before = row.getUnclippedBoundsInRoot()
            val failed = compose.onNodeWithText(text(SettingsR.string.settings_email_save_failed))
            failed.assertDoesNotExist()

            row.performClick().assertIsOn().assertIsEnabled()
            failed.assertDoesNotExist()
            assertEquals(before, row.getUnclippedBoundsInRoot())

            compose.runOnIdle { write.complete(Unit) }
            row.assertIsOff().assertIsEnabled()
            failed.assertIsDisplayed()
            assertEquals(before, row.getUnclippedBoundsInRoot())
            assertTrue(notices.isEmpty())

            compose.mainClock.advanceTimeBy(5_400)
            failed.assertDoesNotExist()
            row.assertIsOff().assertIsEnabled()
        }
    }

    @Test
    fun consecutiveTogglesWhileSavingRemainResponsiveAndConfirmLatestChoice() {
        read.complete(Unit)
        val writes = mutableListOf<Boolean>()
        val firstWrite = CompletableDeferred<Unit>()
        val secondWrite = CompletableDeferred<Unit>()
        withOpenSheet(
            update = { subscribed ->
                writes += subscribed
                if (writes.size == 1) firstWrite.await() else secondWrite.await()
                EmailSubscriptionUpdate(subscribed)
            },
        ) {
            val row = switch().assertIsOff().assertIsEnabled()

            row.performClick().assertIsOn().assertIsEnabled()
            assertEquals(listOf(true), writes)

            row.performClick().assertIsOff().assertIsEnabled()
            assertEquals(listOf(true), writes)

            compose.runOnIdle { firstWrite.complete(Unit) }
            row.assertIsOff().assertIsEnabled()
            assertEquals(listOf(true, false), writes)

            compose.runOnIdle { secondWrite.complete(Unit) }
            row.assertIsOff().assertIsEnabled()
            compose
                .onNodeWithText(text(SettingsR.string.settings_email_save_failed))
                .assertDoesNotExist()
            assertTrue(notices.isEmpty())
        }
    }

    @Test
    fun closingPanelBeforeFailureReportsSettingsNoticeWithoutReplayingOnReopen() {
        read.complete(Unit)
        withOpenSheet {
            val row = switch().assertIsOff().assertIsEnabled()
            val failed = compose.onNodeWithText(text(SettingsR.string.settings_email_save_failed))

            row.performClick().assertIsOn().assertIsEnabled()
            compose
                .onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
                .performSemanticsAction(SemanticsActions.Dismiss)
            row.assertDoesNotExist()

            compose.runOnIdle { write.complete(Unit) }
            assertEquals(listOf(SettingsNotice.EmailSubscriptionFailed), notices)

            compose.onNodeWithText(text(SettingsR.string.settings_email_updates)).performClick()
            switch().assertIsOff().assertIsEnabled()
            failed.assertDoesNotExist()
        }
    }

    private fun withOpenSheet(
        update: suspend (Boolean) -> EmailSubscriptionUpdate = { subscribed ->
            check(subscribed)
            write.await()
            throw ApiFailure.Http(400, null, null, null)
        },
        block: () -> Unit,
    ) =
        withTestFontScale(2f, recreate = { compose.activityRule.scenario.recreate() }) {
            val service =
                object : WorkspaceSession by api.service {
                    override suspend fun emailSubscription(): EmailSubscription {
                        read.await()
                        return EmailSubscription(
                            false,
                            "qa@x.test",
                            EmailDeliveryStatus.AVAILABLE,
                        )
                    }

                    override suspend fun updateEmailSubscription(
                        subscribed: Boolean,
                    ): EmailSubscriptionUpdate = update(subscribed)
                }
            val model =
                EmailSubscriptionSettings(
                    owner,
                    service,
                    api.identity,
                    cache = null,
                    authorized = { true },
                    onSessionFailure = {},
                    nowMillis = System::currentTimeMillis,
                    notice = notices::add,
                )
            compose.setContent { OkouTheme(dark = false) { EmailSubscriptionSetting(model) {} } }
            compose.onNodeWithText(text(SettingsR.string.settings_email_updates)).performClick()
            block()
        }

    private fun text(id: Int) = compose.activity.getString(id)

    private fun switch() =
        compose.onNode(hasText(text(SettingsR.string.settings_email_receive)) and isToggleable())
}
