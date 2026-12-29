package ai.okou.android.settings

import ai.okou.android.OkouTheme
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsPage
import ai.okou.android.state.SettingsDestination
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

internal class SettingsOverviewTest : SettingsLayoutFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp-mdpi")
    fun wideOverviewKeepsAppControlsAndFeatureRowsInReadingOrder() {
        var opened: SettingsDestination? = null
        render(includeOptionalRows = true) { opened = it }

        val labels =
            listOf(
                "Profile",
                "Workspace",
                "Credit balance",
                "Credit usage",
                "Open on web",
                "Models",
                "Default model",
                "Subscriptions",
                "Model usage",
                "Tools",
                "Built-in tools",
                "My Okou",
                "Personal instructions",
                "Proactive services",
                "Preferences",
                "On this device",
                "Notifications",
                "App updates",
                "Developer options",
                "Support",
                "Contact",
                "About",
                "Open source licenses",
                "Account and security",
                "Email updates",
                "Sign out",
            )
        val bounds = labels.associateWith { text(it).getUnclippedBoundsInRoot() }
        for ((first, second) in labels.zipWithNext()) {
            assertTrue(
                "$first must precede $second",
                bounds.getValue(first).bottom <= bounds.getValue(second).top,
            )
        }
        text("Developer options").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(SettingsDestination.DeveloperOptions, opened)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-rUS-w320dp-h640dp-mdpi")
    fun largeTextKeepsNavigationReachableWhenOptionalGroupsDisappear() {
        var opened: SettingsDestination? = null
        render(includeOptionalRows = false, fontScale = 2f) { opened = it }

        for (absent in
            listOf(
                "Tools",
                "Built-in tools",
                "Model usage",
                "Proactive services",
                "On this device",
                "Developer options",
            )) {
            text(absent).assertDoesNotExist()
        }
        compose.assertNoVisualOverflow(
            "Credit balance",
            "Personal instructions",
            "Account and security",
        )
        text("Personal instructions").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(SettingsDestination.Instructions, opened)
        text("Account and security").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(SettingsDestination.Account, opened)
    }

    private fun render(
        includeOptionalRows: Boolean,
        fontScale: Float = 1f,
        openPage: (SettingsDestination) -> Unit,
    ) {
        val switches =
            ConversationSwitches(
                debug = includeOptionalRows,
                usageSubscriptionTokens = includeOptionalRows,
            )
        val pages =
            SettingsPageAvailability(
                settings = WorkspaceSettingsState(conversationOptions = SettingsRead(switches)),
                credits = null,
                hasBuiltInTools = includeOptionalRows,
                hasProactiveServices = includeOptionalRows,
                workspaceLoading = false,
                startupReadFailed = false,
            )
        val slots =
            SettingsOverviewSlots(
                profile = { Text("Profile") },
                workspace = { rows ->
                    SettingsGroup {
                        Text("Workspace")
                        rows()
                        Text("Open on web")
                    }
                },
                workspaceStatus = null,
                notifications =
                    if (includeOptionalRows) {
                        { Text("Notifications") }
                    } else null,
                appUpdates =
                    if (includeOptionalRows) {
                        { Text("App updates") }
                    } else null,
                support = { Text("Contact") },
                accountEmail = "reader@example.com",
                account = { rows ->
                    SettingsGroup {
                        rows()
                        Text("Sign out")
                    }
                },
            )
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, fontScale),
            ) {
                OkouTheme {
                    SettingsPage(rememberScrollState()) {
                        SettingsOverview(
                            slots = slots,
                            pages = pages,
                            defaultModel = null,
                            preferences = null,
                            cachedPreferences = null,
                            emailSubscription = null,
                            actionsEnabled = true,
                            startupReadFailed = false,
                            snackbar = remember { SnackbarHostState() },
                            onFeedbackInOverlay = {},
                            modelAccountsFocus = remember { FocusRequester() },
                            focusFor = { Modifier },
                            openPage = openPage,
                            emailModifier = Modifier,
                            openAccountFromEmail = {},
                        )
                    }
                }
            }
        }
    }
}
