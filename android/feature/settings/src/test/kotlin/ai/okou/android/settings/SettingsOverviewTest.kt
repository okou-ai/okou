package ai.okou.android.settings

import ai.okou.android.OkouTheme
import ai.okou.android.UpdateFeedback
import ai.okou.android.UpdateSettings
import ai.okou.android.UpdateSettingsRow
import ai.okou.android.designsystem.components.listsandrows.OkouInsetGroup
import ai.okou.android.state.SettingsDestination
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

internal class SettingsOverviewTest : SettingsLayoutFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w400dp-h640dp-mdpi")
    fun openingAtTheTopSkipsDistantGroupsAndScrollingReachesTheAccount() {
        val measured = mutableSetOf<String>()
        var opened: SettingsDestination? = null
        render(includeOptionalRows = true, onMeasured = { measured.add(it) }) { opened = it }

        text("Profile").assertIsDisplayed()
        compose.runOnIdle {
            assertTrue("Profile" in measured)
            assertFalse("Contact" in measured)
            assertFalse("Sign out" in measured)
        }
        reveal("Account and security").performClick()
        assertEquals(SettingsDestination.Account, opened)
        compose.runOnIdle { assertTrue("Sign out" in measured) }
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h968dp-mdpi")
    fun partiallyVisibleAppearanceDoesNotComposeTheRestOfPreferences() {
        render(includeOptionalRows = true) {}

        val viewport = compose.onNode(hasScrollToIndexAction()).getUnclippedBoundsInRoot()
        val appearance = text("Appearance").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(
            "Expected the viewport $viewport to end inside $appearance",
            viewport.bottom in appearance.top..appearance.bottom,
        )
        text("Color theme").assertDoesNotExist()
        text("Language").assertDoesNotExist()
        text("Time zone").assertDoesNotExist()
        reveal("Time zone").assertIsNotEnabled()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h480dp-mdpi")
    fun downloadFinishesAfterScrollingAwayFromTheDeviceGroup() {
        val snackbar = SnackbarHostState()
        val downloading = mutableStateOf(true)
        var installed = false
        val updates =
            UpdateSettings(
                row = { UpdateSettingsRow("1.0", null, true, false) {} },
                feedback = { host ->
                    UpdateFeedback(
                        host,
                        detailsOpen = false,
                        transferring = downloading.value,
                        message = if (downloading.value) null else "Downloaded",
                        label = "Install",
                        ready = !downloading.value,
                    ) {
                        installed = true
                    }
                },
            )
        render(includeOptionalRows = true, updates = updates, snackbar = snackbar) {}
        reveal("App updates")
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        text("Profile").assertIsDisplayed()
        text("App updates").assertDoesNotExist()
        compose.runOnIdle { downloading.value = false }
        compose.runOnIdle {
            val notice = checkNotNull(snackbar.currentSnackbarData)
            assertEquals("Downloaded", notice.visuals.message)
            assertEquals("Install", notice.visuals.actionLabel)
            notice.performAction()
        }
        reveal("App updates")
        compose.runOnIdle {
            assertTrue(installed)
            assertNull(snackbar.currentSnackbarData)
        }
    }

    // Compare all group boundaries in one coordinate space.
    @Test
    @Config(qualifiers = "en-rUS-w960dp-h2600dp-mdpi")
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
                "Appearance",
                "Color theme",
                "Language",
                "Time zone",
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
        for ((first, second) in
            listOf("Appearance", "Color theme", "Language", "Time zone").zipWithNext()) {
            assertEquals(1.dp, bounds.getValue(second).top - bounds.getValue(first).bottom)
        }
        assertEquals(
            24.dp,
            bounds.getValue("On this device").top - bounds.getValue("Time zone").bottom,
        )
        text("Developer options").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(SettingsDestination.DeveloperOptions, opened)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h2600dp-mdpi")
    fun unavailableRowsAndEmptyGroupsAreOmitted() {
        render(includeOptionalRows = false) {}
        text("Profile").assertIsDisplayed()
        text("Sign out").assertIsDisplayed()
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
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-rUS-w320dp-h640dp-mdpi")
    fun largeTextKeepsNavigationReachableWhenOptionalGroupsDisappear() {
        var opened: SettingsDestination? = null
        render(includeOptionalRows = false, fontScale = 2f) { opened = it }

        for (label in listOf("Credit balance", "Personal instructions", "Account and security")) {
            reveal(label)
            compose.assertNoVisualOverflow(label)
        }
        for (label in listOf("Color theme", "Time zone")) {
            reveal(label)
            val title = compose.textLayouts(label).single()
            // The intrinsic paragraph can be wider than a short title. Check the drawn lines.
            assertFalse(title.didOverflowHeight)
            for (line in 0 until title.lineCount) {
                assertFalse(title.isLineEllipsized(line))
                assertTrue(title.getLineRight(line) <= title.size.width)
            }
        }
        reveal("Personal instructions").performClick()
        assertEquals(SettingsDestination.Instructions, opened)
        reveal("Account and security").performClick()
        assertEquals(SettingsDestination.Account, opened)
    }

    private fun reveal(label: String): SemanticsNodeInteraction {
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(label))
        return text(label).performScrollTo().assertIsDisplayed()
    }

    private fun render(
        includeOptionalRows: Boolean,
        fontScale: Float = 1f,
        onMeasured: (String) -> Unit = {},
        updates: UpdateSettings = UpdateSettings(row = { Text("App updates") }, feedback = {}),
        snackbar: SnackbarHostState = SnackbarHostState(),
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
                position = LazyListState(),
                preferenceState = null,
                profile = { Text("Profile", Modifier.onSizeChanged { onMeasured("Profile") }) },
                workspace = { rows ->
                    OkouInsetGroup {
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
                appUpdates = updates.takeIf { includeOptionalRows },
                support = { Text("Contact", Modifier.onSizeChanged { onMeasured("Contact") }) },
                accountEmail = "reader@example.com",
                account = { rows ->
                    OkouInsetGroup {
                        rows()
                        Text("Sign out", Modifier.onSizeChanged { onMeasured("Sign out") })
                    }
                },
            )
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, fontScale),
            ) {
                OkouTheme {
                    SettingsOverview(
                        modifier = Modifier,
                        progress = {},
                        slots = slots,
                        pages = pages,
                        defaultModel = null,
                        preferences = null,
                        cachedPreferences = null,
                        snackbar = snackbar,
                        onFeedbackInOverlay = {},
                        modelAccountsFocus = remember { FocusRequester() },
                        focusFor = { Modifier },
                        openPage = openPage,
                        emailUpdates = { EmailSubscriptionSetting(null, openAccount = {}) },
                    )
                }
            }
        }
    }
}
