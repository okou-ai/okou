package ai.okou.android

import ai.okou.android.updates.*
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.*
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.lifecycle.Lifecycle
import kotlin.time.Duration.Companion.hours
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS")
internal class WorkspaceProfileButtonTest : ActivityComposeFixture() {
    private val updatedAt = 1_000L
    private val deadline = updatedAt + 24.hours.inWholeMilliseconds
    private val quiet = SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)

    @Test
    fun settingsShowsTheOfferWhileTheAvatarWaitsOnlyForTheRemainingTime() {
        val offer =
            UpdateUiState(
                installedVersion = "0.12.0",
                info = UpdateInfo(null, updateRelease()),
                transfer = UpdateTransfer.Idle,
                sdk = 35,
            )
        val settings =
            appUpdateSettings(
                offer,
                open = {},
                detailsOpen = false,
                install = {},
                installProgress = null,
            )
        var now = deadline - 1_000L
        compose.setOkouContent {
            Column {
                WorkspaceProfileButton(
                    updateAvailable = offer.available,
                    updatedAtMillis = updatedAt,
                    focus = remember { FocusRequester() },
                    onClick = {},
                    nowMillis = { now },
                )
                settings.row()
            }
        }

        desc("Settings").assert(quiet).assertHasClickAction()
        text("New version").assertIsDisplayed()
        compose.runOnIdle { now = deadline }
        compose.mainClock.advanceTimeBy(1_000)
        desc("Settings").assert(stateDesc("New version"))
    }

    @Test
    fun firstInstallShowsTheDotAndAnUpdateExpiresWhileTheWindowIsStopped() {
        var installedUpdate by mutableStateOf<Long?>(null)
        var now = updatedAt
        compose.setOkouContent {
            ProvideSystemTimeFormatRevision {
                WorkspaceProfileButton(true, installedUpdate, remember { FocusRequester() }, {}) {
                    now
                }
            }
        }
        val avatar = desc("Settings")
        avatar.assert(stateDesc("New version"))
        compose.runOnIdle { installedUpdate = updatedAt }
        avatar.assert(quiet)

        val scenario = compose.activityRule.scenario
        scenario.moveToState(Lifecycle.State.CREATED)
        scenario.onActivity { now = deadline }
        scenario.moveToState(Lifecycle.State.RESUMED)
        avatar.assert(stateDesc("New version"))
    }

    @Test
    fun replacingTheAppRestartsTheIntervalAndWithdrawingAnOfferCancelsTheReminder() {
        var lastUpdate by mutableLongStateOf(updatedAt)
        var available by mutableStateOf(true)
        var now = deadline - 1_000L
        compose.setOkouContent {
            WorkspaceProfileButton(available, lastUpdate, remember { FocusRequester() }, {}) { now }
        }
        val avatar = desc("Settings")
        avatar.assert(quiet)
        compose.runOnIdle { lastUpdate = updatedAt + 3_000L }
        avatar.assert(quiet)
        compose.runOnIdle { now = deadline }
        compose.mainClock.advanceTimeBy(1_000)
        avatar.assert(quiet)
        compose.runOnIdle { available = false }
        avatar.assert(quiet)
        compose.runOnIdle { now = lastUpdate + 24.hours.inWholeMilliseconds }
        compose.mainClock.advanceTimeBy(3_000)
        avatar.assert(quiet)
        compose.runOnIdle { available = true }
        avatar.assert(stateDesc("New version"))
    }
}
