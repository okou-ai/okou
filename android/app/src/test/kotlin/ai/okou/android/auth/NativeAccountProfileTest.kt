package ai.okou.android.auth

import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.assertColorClose
import ai.okou.android.dispatchImeInsets
import ai.okou.android.resolvePalette
import ai.okou.android.textLayoutResult
import ai.okou.android.withTestFontScale
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import com.clerk.api.Clerk
import com.clerk.api.network.model.client.Client
import com.clerk.api.network.model.error.ClerkErrorResponse
import com.clerk.api.network.serialization.ClerkResult
import com.clerk.api.session.Session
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

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w360dp-h800dp-384dpi",
    application = AccountProfileApplication::class,
    shadows = [AccountClerkShadow::class],
)
class NativeAccountProfileTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun row(action: String) = compose.onNodeWithTag("clerk.userProfile.row.$action")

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
        row("manageAccount").performScrollTo().performClick()
        compose.onNode(hasScrollToIndexAction()).assertIsDisplayed()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        assertEquals(0, dismissals)
        row("security").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("clerk.dismissButton").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, dismissals) }
    }
}
