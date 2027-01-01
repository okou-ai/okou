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

    private val clock = TestTimeSource()
    private val state = mutableStateOf(ConnectorUiState())
    private val account =
        ConnectorSavedAccount(
            "account",
            "oauth",
            null,
            emptyList(),
            ConnectorAccountStatus.Connected,
        )

    private fun open(initial: ConnectorUiState) {
        state.value = initial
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
    }

    private fun show(next: ConnectorUiState) {
        compose.runOnIdle { Snapshot.withMutableSnapshot { state.value = next } }
        compose.mainClock.advanceTimeByFrame()
    }

    @Test
    fun readOnlyAccountsRemoveMenuPlaceholdersWhileTheCatalogLoads() {
        val target = ConnectorTarget.Builtin("calendar")
        val waiting =
            ConnectorUiState(
                permissions = ConnectorRead(startedAt = clock.markNow()),
                accountDirectory =
                    ConnectorAccountDirectory(
                        target = target,
                        services = mapOf(target to ConnectedService(null, listOf(account))),
                        selected =
                            ConnectorRead(
                                ConnectorAccountDirectory.Access.Preview,
                                startedAt = clock.markNow(),
                            ),
                    ),
            )
        open(waiting)
        val skeleton = compose.onNodeWithContentDescription("Loading permissions…")
        val menus =
            compose.onAllNodesWithTag(
                "connector-permission-menu-placeholder",
                useUnmergedTree = true,
            )
        menus.onFirst().assertIsDisplayed()

        show(
            waiting.copy(
                accountDirectory =
                    waiting.accountDirectory.confirm(target, emptyList(), null, clock.markNow()),
            ),
        )
        skeleton.assertIsDisplayed()
        menus.assertCountEquals(0)
        show(
            waiting.copy(accountDirectory = waiting.accountDirectory.deny(target, clock.markNow())),
        )
        skeleton.assertIsDisplayed()
        menus.assertCountEquals(0)
    }

    @Test
    fun waitingForGrantsKeepsTheVisibleAccountReadSkeleton() {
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
                permissions = ConnectorRead(catalog),
                accountDirectory =
                    ConnectorAccountDirectory(
                        target = ConnectorTarget.Builtin("calendar"),
                        selected = ConnectorRead(startedAt = clock.markNow()),
                    ),
            )
        open(waiting)
        val skeleton = compose.onNodeWithContentDescription("Loading permissions…")
        val search = compose.onNodeWithContentDescription("Search permissions")
        skeleton.assertIsDisplayed()
        search.assertIsNotEnabled()
        val readingGrants =
            waiting.copy(
                accountDirectory =
                    waiting.accountDirectory.confirm(
                        checkNotNull(waiting.target),
                        listOf(account),
                        null,
                        clock.markNow(),
                    ),
                permissionGrants = ConnectorRead(startedAt = clock.markNow()),
            )
        show(readingGrants)
        skeleton.assertIsDisplayed()
        search.assertIsNotEnabled()
        show(readingGrants.copy(permissionGrants = ConnectorRead(emptyMap())))
        skeleton.assertDoesNotExist()
        search.assertIsEnabled()
        compose.onNodeWithText("Read events").assertIsDisplayed()
    }
}
