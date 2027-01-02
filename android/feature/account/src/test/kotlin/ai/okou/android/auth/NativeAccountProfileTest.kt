package ai.okou.android.auth

import ai.okou.android.*
import android.app.Application
import android.graphics.Insets
import android.view.WindowInsets
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.navigationevent.*
import com.clerk.api.Clerk
import com.clerk.api.network.model.client.Client
import com.clerk.api.network.model.error.ClerkErrorResponse
import com.clerk.api.network.serialization.ClerkResult
import com.clerk.api.session.*
import com.clerk.api.user.User
import com.clerk.ui.R as ClerkR
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.*

// The Clerk singleton survives between tests. Each Robolectric application owns a fresh client.
class AccountProfileApplication : Application() {
    val profile =
        MutableStateFlow(
            User(
                id = "test",
                firstName = "Taylor",
                hasImage = false,
                imageUrl = "",
                passkeys = emptyList(),
                passwordEnabled = false,
                phoneNumbers = emptyList(),
                totpEnabled = false,
                twoFactorEnabled = false,
                updatedAt = 0,
            ),
        )
    val accounts =
        MutableStateFlow(
            listOf(Session("one", expireAt = 1, lastActiveAt = 0, createdAt = 0, updatedAt = 0)),
        )
}

@Implements(Clerk::class, isInAndroidSdk = false)
class AccountClerkShadow {
    private val app
        get() = RuntimeEnvironment.getApplication() as AccountProfileApplication

    private val multiSession = MutableStateFlow(true)

    @Implementation fun getUserFlow(): StateFlow<User?> = app.profile

    @Implementation fun getUser(): User = app.profile.value

    @Implementation fun getSessionsFlow(): StateFlow<List<Session>> = app.accounts

    @Implementation fun getMultiSessionModeIsEnabledFlow(): StateFlow<Boolean> = multiSession

    @Implementation fun isFirstNameEnabled() = true

    @Implementation fun isLastNameEnabled() = true

    @Implementation fun isBranded() = false

    @Implementation fun getTelemetryEnabled() = false

    @Implementation
    suspend fun refreshClient(): ClerkResult<Client, ClerkErrorResponse> =
        ClerkResult.success(Client(sessions = app.accounts.value))
}

// Security fetches active devices separately from the accounts signed in on this device.
@Implements(className = "com.clerk.api.user.UserKt", isInAndroidSdk = false)
class AccountDevicesShadow {
    companion object {
        @JvmStatic
        @Implementation
        suspend fun activeSessions(user: User): ClerkResult<List<Session>, ClerkErrorResponse> =
            ClerkResult.success(
                List(8) { index ->
                    val id = "${user.id}-$index"
                    Session(
                        id = id,
                        expireAt = 100,
                        lastActiveAt = 8L - index,
                        createdAt = 0,
                        updatedAt = 0,
                        latestActivity = SessionActivity(id = id, browserName = "Browser $index"),
                    )
                },
            )
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w360dp-h800dp-384dpi",
    application = AccountProfileApplication::class,
    shadows = [AccountClerkShadow::class, AccountDevicesShadow::class],
)
internal class NativeAccountProfileTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun showProfile(onDismiss: () -> Unit = {}) = compose.setContent {
        OkouTheme { NativeAccountProfile(onDismiss) }
    }

    private fun SemanticsNodeInteraction.textLayoutResult(): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        return layouts.single()
    }

    private fun row(action: String) = compose.onNodeWithTag("clerk.userProfile.row.$action")

    @Test
    fun securityAndManageAccountUseTheFullHeightAndBackRestoresCompactActions() {
        val lifecycle = mutableStateOf(Lifecycle.State.RESUMED)
        fun pauseAndResume() {
            compose.runOnIdle { lifecycle.value = Lifecycle.State.STARTED }
            compose.runOnIdle { lifecycle.value = Lifecycle.State.RESUMED }
        }

        compose.setContent {
            OkouTheme {
                Box(Modifier.fillMaxSize().safeDrawingPadding().testTag("viewport")) {
                    ScopedEntryLifecycleOwner(lifecycle.value) {
                        val backStack = listOf("settings", "account")
                        OkouNavDisplay(backStack, onBack = { error("Back left the profile") }) {
                            page ->
                            if (page == "account") NativeAccountProfile {}
                        }
                    }
                }
            }
        }
        val bottom = compose.onNodeWithTag("viewport").fetchSemanticsNode().boundsInRoot.bottom
        val addTop = row("addAccount").fetchSemanticsNode().boundsInRoot.top
        val securityBottom = row("security").fetchSemanticsNode().boundsInRoot.bottom
        with(compose.density) {
            val spacing = 16.dp.roundToPx() + 2 * 1.dp.roundToPx()
            assertEquals(spacing.toFloat(), addTop - securityBottom, 1f)
        }

        // A late release must neither dismiss the overview nor give it priority over Security.
        val input = DirectNavigationEventInput()
        compose.runOnIdle {
            compose.activity.navigationEventDispatcher.addInput(input)
            input.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
            val event = NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT, progress = 0.5f)
            input.backProgressed(event)
        }
        pauseAndResume()
        compose.runOnIdle {
            input.backCompleted()
            compose.activity.navigationEventDispatcher.removeInput(input)
        }

        row("security").performClick()
        val lastDevice = hasText("Browser 7")
        val devices =
            compose.onAllNodes(hasScrollAction() and hasAnyDescendant(lastDevice)).onLast()
        assertEquals(bottom, devices.fetchSemanticsNode().boundsInRoot.bottom, 1f)
        compose.onNode(lastDevice).assertIsNotDisplayed()
        compose.onNode(lastDevice).performScrollTo().assertIsDisplayed()
        pauseAndResume()
        assertEquals(bottom, devices.fetchSemanticsNode().boundsInRoot.bottom, 1f)
        compose.onNode(lastDevice).assertIsDisplayed()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        assertEquals(addTop, row("addAccount").fetchSemanticsNode().boundsInRoot.top, 1f)

        row("manageAccount").performClick()
        val details = compose.onNode(hasScrollToIndexAction())
        assertEquals(bottom, details.fetchSemanticsNode().boundsInRoot.bottom, 1f)
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        assertEquals(addTop, row("addAccount").fetchSemanticsNode().boundsInRoot.top, 1f)
    }

    @Test
    fun tallProfileKeepsActionsTogetherOnTheSettingsBackground() {
        val dark = mutableStateOf(true)
        val palette = OkouColorPalette.DEEP_LAGOON
        compose.setContent { OkouTheme(dark.value, palette) { NativeAccountProfile {} } }
        for (mode in listOf(true, false)) {
            compose.runOnIdle { dark.value = mode }
            val security = row("security").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val add = row("addAccount").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val end = row("signOut").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val name = compose.onNodeWithText("Taylor").fetchSemanticsNode().boundsInRoot
            val pixels = compose.onRoot().captureToImage().toPixelMap()
            val background = resolvePalette(palette, mode).background
            with(compose.density) {
                // At 384 dpi each divider rounds to 2px and the section gap to 38px.
                val spacing = 16.dp.roundToPx() + 2 * 1.dp.roundToPx()
                assertEquals(spacing.toFloat(), add.top - security.bottom, 1f)
                for (y in
                    listOf(
                        name.center.y,
                        security.center.y,
                        (security.bottom + add.top) / 2,
                        end.bottom + 12.dp.toPx(),
                    )) {
                    val pixel = pixels[8.dp.roundToPx(), y.toInt()]
                    assertTrue(
                        "Expected $background at y=$y, got $pixel",
                        isColorClose(pixel, background, 0.01f),
                    )
                }
            }
        }
    }

    @Test
    @Config(fontScale = 2f, qualifiers = "en-rUS-w320dp-h640dp")
    fun largeWrappedNameAndSecondAccountKeepAllSessionRowsReachable() {
        val app = compose.activity.application as AccountProfileApplication
        val name = "Taylor Morgan Cameron Walker"
        app.profile.value = app.profile.value.copy(firstName = name, username = "taylor")
        val first = app.accounts.value.first()
        app.accounts.value = listOf(first, first.copy(id = "two"))
        showProfile()
        assertTrue(compose.onNodeWithText(name).textLayoutResult().lineCount > 1)
        for (id in listOf("manageAccount", "security", "switchAccount", "addAccount", "signOut")) {
            row(id).performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        }
    }

    @Test
    fun profileSaveUsesTheReadableWebAccentEvenInCitrusSpark() {
        compose.setContent {
            OkouTheme(dark = false, palette = OkouColorPalette.CITRUS_SPARK) {
                NativeAccountProfile {}
            }
        }
        compose
            .onNodeWithText(compose.activity.getString(ClerkR.string.edit_profile))
            .scrollAndClick()
        val label = compose.activity.getString(ClerkR.string.save)
        val button =
            compose
                .onNodeWithText(label)
                .performScrollTo()
                .assertIsDisplayed()
                .captureToImage()
                .toPixelMap()
        assertTrue(
            "Save uses the Web brand text color",
            Color(0xFF6F6720).toArgb() in button.buffer,
        )
        assertEquals(
            Color(0xFFFDFDFB),
            compose
                .onNodeWithText(label, useUnmergedTree = true)
                .textLayoutResult()
                .layoutInput
                .style
                .color,
        )
    }

    @Test
    @Config(fontScale = 2f, qualifiers = "en-rUS-w320dp-h640dp")
    fun profileEditorKeepsTheFocusedFieldAndSaveReachableAboveTheKeyboard() {
        showProfile()
        compose
            .onNodeWithText(compose.activity.getString(ClerkR.string.edit_profile))
            .scrollAndClick()
        val field = compose.onAllNodes(hasSetTextAction()).assertCountEquals(2).onLast()
        field.scrollAndClick().assertIsFocused()
        val window = compose.onRoot().fetchSemanticsNode().boundsInRoot
        val imeHeight = with(compose.density) { 320.dp.roundToPx() }
        compose.runOnIdle {
            val ime = WindowInsets.Type.ime()
            val _ =
                compose.activity.window.decorView.dispatchApplyWindowInsets(
                    WindowInsets.Builder()
                        .setInsets(ime, Insets.of(0, 0, 0, imeHeight))
                        .setVisible(ime, true)
                        .build(),
                )
        }

        val save = compose.onNodeWithText(compose.activity.getString(ClerkR.string.save))
        save.assertIsEnabled().assertHasClickAction()
        val keyboardTop = window.bottom - imeHeight
        for (control in listOf(field, save)) {
            val bounds =
                control.performScrollTo().assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val message = "Clipped target at $bounds"
            assertTrue(message, bounds.height >= with(compose.density) { 48.dp.toPx() })
            val diagnostic = "Target at $bounds overlaps keyboard at $keyboardTop"
            assertTrue(diagnostic, bounds.bottom <= keyboardTop)
        }
        field.assertIsFocused()
    }

    @Test
    @Config(qualifiers = "en-rUS-w640dp-h360dp-land")
    fun shortProfileScrollsAndNestedBackReturnsToTheAccount() {
        var dismissals = 0
        showProfile { dismissals++ }
        row("signOut").performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        val manage = row("manageAccount").performScrollTo()
        val position = manage.getUnclippedBoundsInRoot().top
        manage.performClick()
        compose
            .onNodeWithContentDescription(compose.activity.getString(ClerkR.string.back))
            .assertIsDisplayed()
        compose.onNode(hasScrollToIndexAction()).assertIsDisplayed()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        assertEquals(0, dismissals)
        assertEquals(position, manage.getUnclippedBoundsInRoot().top)
        row("security").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("clerk.dismissButton").scrollAndClick()
        compose.runOnIdle { assertEquals(1, dismissals) }
    }
}
