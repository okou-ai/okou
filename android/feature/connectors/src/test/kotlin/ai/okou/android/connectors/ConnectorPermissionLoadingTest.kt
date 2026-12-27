package ai.okou.android.connectors

import ai.okou.android.ContentReadFeedbackDelayMillis
import ai.okou.android.OkouTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
class ConnectorPermissionLoadingTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun waitingForGrantsKeepsTheVisibleAccountReadSkeleton() {
        val clock = TestTimeSource()
        val catalog =
            ConnectorPermissionCatalog(
                label = "Calendar",
                icon = null,
                permissions = listOf(ConnectorPermission("Read events", null)),
                categories = null,
                displayOrder = emptyList(),
                permissionDefault = ConnectorFirewallPolicy.Ask,
                unknownPolicy = ConnectorFirewallPolicy.Deny,
                overrides = emptyMap(),
            )
        val waiting =
            ConnectorUiState(
                target = ConnectorTarget.Builtin("calendar"),
                permissions = ConnectorRead(catalog),
                accounts = ConnectorRead(startedAt = clock.markNow()),
            )
        val state = mutableStateOf(waiting)
        clock += ContentReadFeedbackDelayMillis.milliseconds
        compose.mainClock.autoAdvance = false
        compose.setContent {
            OkouTheme {
                ConnectorPermissionsScreen(
                    model = null,
                    state = state.value,
                    actionsEnabled = false,
                    now = Instant.fromEpochMilliseconds(0),
                    canApply = false,
                    onClose = {},
                )
            }
        }
        val skeleton = compose.onNodeWithContentDescription("Loading permissions…")
        val search = compose.onNodeWithContentDescription("Search permissions")
        skeleton.assertIsDisplayed()
        search.assertIsNotEnabled()
        val account =
            ConnectorSavedAccount(
                "account",
                "oauth",
                null,
                emptyList(),
                ConnectorAccountStatus.Connected,
            )
        val readingGrants =
            waiting.copy(
                accounts = ConnectorRead(listOf(account)),
                permissionGrants = ConnectorRead(startedAt = clock.markNow()),
            )
        fun show(next: ConnectorUiState) {
            compose.runOnIdle { Snapshot.withMutableSnapshot { state.value = next } }
            compose.mainClock.advanceTimeByFrame()
        }
        show(readingGrants)
        skeleton.assertIsDisplayed()
        search.assertIsNotEnabled()
        show(readingGrants.copy(permissionGrants = ConnectorRead(emptyMap())))
        skeleton.assertDoesNotExist()
        search.assertIsEnabled()
        compose.onNodeWithText("Read events").assertIsDisplayed()
    }
}
