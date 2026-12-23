package ai.okou.android.auth

import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouNavDisplay
import ai.okou.android.OkouTheme
import ai.okou.android.ScopedEntryLifecycleOwner
import ai.okou.android.TestOkouApplication
import ai.okou.android.assertColorClose
import ai.okou.android.dispatchImeInsets
import ai.okou.android.resolvePalette
import ai.okou.android.textLayoutResult
import ai.okou.android.withTestFontScale
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.NavigationEvent
import com.clerk.api.Clerk
import com.clerk.api.network.model.client.Client
import com.clerk.api.network.model.error.ClerkErrorResponse
import com.clerk.api.network.serialization.ClerkResult
import com.clerk.api.session.Session
import com.clerk.api.session.SessionActivity
import com.clerk.api.user.User
import com.clerk.ui.R as ClerkR
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

// The Clerk singleton survives between tests. Each Robolectric application owns a fresh client.
class AccountProfileApplication : TestOkouApplication() {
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
class NativeAccountProfileTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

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
                        OkouNavDisplay(
                            backStack = listOf("settings", "account"),
                            onBack = { error("Back left the profile") },
                        ) { page ->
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
            input.backProgressed(
                NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT, progress = 0.5f),
            )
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
                    assertColorClose(
                        pixels[8.dp.roundToPx(), y.toInt()],
                        background,
                        tolerance = 0.01f,
                    )
                }
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp")
    fun largeWrappedNameAndSecondAccountKeepAllSessionRowsReachable() {
        withTestFontScale(2f, recreate = { compose.activityRule.scenario.recreate() }) {
            val app = compose.activity.application as AccountProfileApplication
            val name = "Taylor Morgan Cameron Walker"
            app.profile.value = app.profile.value.copy(firstName = name, username = "taylor")
            val first = app.accounts.value.first()
            app.accounts.value = listOf(first, first.copy(id = "two"))
            compose.setContent { OkouTheme { NativeAccountProfile {} } }
            assertTrue(compose.onNodeWithText(name).textLayoutResult().lineCount > 1)
            for (id in
                listOf("manageAccount", "security", "switchAccount", "addAccount", "signOut")) {
                row(id).performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp)
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp")
    fun profileEditorKeepsTheFocusedFieldAndSaveReachableAboveTheKeyboard() {
        withTestFontScale(2f, recreate = { compose.activityRule.scenario.recreate() }) {
            compose.setContent { OkouTheme { NativeAccountProfile {} } }
            compose
                .onNodeWithText(compose.activity.getString(ClerkR.string.edit_profile))
                .performScrollTo()
                .performClick()
            val field = compose.onAllNodes(hasSetTextAction()).assertCountEquals(2).onLast()
            field.performScrollTo().performClick().assertIsFocused()
            val window = compose.onRoot().fetchSemanticsNode().boundsInRoot
            val imeHeight = with(compose.density) { 320.dp.roundToPx() }
            compose.runOnIdle { dispatchImeInsets(compose.activity.window.decorView, imeHeight) }

            val save = compose.onNodeWithText(compose.activity.getString(ClerkR.string.save))
            save.assertIsEnabled().assertHasClickAction()
            val keyboardTop = window.bottom - imeHeight
            for (control in listOf(field, save)) {
                val bounds =
                    control.performScrollTo().assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertTrue(
                    "Clipped target at $bounds",
                    bounds.height >= with(compose.density) { 48.dp.toPx() },
                )
                assertTrue(
                    "Target at $bounds overlaps keyboard at $keyboardTop",
                    bounds.bottom <= keyboardTop,
                )
            }
            field.assertIsFocused()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w640dp-h360dp-land")
    fun shortProfileScrollsAndNestedBackReturnsToTheAccount() {
        var dismissals = 0
        compose.setContent { OkouTheme { NativeAccountProfile { dismissals++ } } }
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
        compose.onNodeWithTag("clerk.dismissButton").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, dismissals) }
    }
}
