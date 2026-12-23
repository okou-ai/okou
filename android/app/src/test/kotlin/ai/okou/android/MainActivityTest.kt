package ai.okou.android

import ai.okou.android.auth.AuthenticationState
import ai.okou.android.auth.NativeAccount
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.preferences.resetApplicationLocale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.core.app.LocaleManagerCompat
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = TestOkouApplication::class)
class MainActivityTest {
    @get:Rule
    val compose =
        createAndroidComposeRule<MainActivity>(ComposeUiTestConfig(inputMode = InputMode.Keyboard))

    @Test
    @Config(qualifiers = "en-rUS-w411dp-h731dp-notnight")
    fun settingsOnlyShowTheActiveAccountAndSignOutRequiresConfirmation() {
        val app = compose.activity.application as TestOkouApplication
        val auth = app.authentication as TestAuthentication
        compose.runOnIdle { auth.account.value = NativeAccount("other-user", "other@okou.test") }
        compose.openChatListSettings()
        compose.onNodeWithText("Account and security").performScrollTo()
        compose.onNodeWithText("other@okou.test").assertDoesNotExist()
        val email = "account@example.com"
        compose.runOnIdle { auth.account.value = NativeAccount("user-a", email) }
        assertEquals(
            1,
            compose
                .onAllNodesWithText(email, useUnmergedTree = true)[0]
                .performScrollTo()
                .assertIsDisplayed()
                .textLayoutResult()
                .lineCount,
        )
        // Sign out is on the Settings home page, in the destructive colour, as on iOS.
        compose.onNodeWithText("Appearance").assertExists()
        val signOut = compose.onNodeWithText("Sign out")
        signOut.performScrollTo().performSemanticsAction(SemanticsActions.RequestFocus)
        signOut.assertIsFocused()
        val destructive = resolvePalette(OkouColorPalette.DEFAULT, dark = false).error
        assertEquals(
            destructive,
            compose
                .onNodeWithText("Sign out", useUnmergedTree = true)
                .textLayoutResult()
                .layoutInput
                .style
                .color,
        )
        signOut.performClick()
        compose.onNodeWithText("Sign out of Okou?").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        signOut.assertIsFocused()
        compose.runOnIdle { assertTrue(auth.state.value.session?.active == true) }
    }

    @Test
    fun confirmedSignOutOpensTheRemainingAccountsWorkspacePicker() {
        val app = compose.activity.application as TestOkouApplication
        val auth = app.authentication as TestAuthentication
        val current = checkNotNull(auth.state.value.session)
        val other = testAuthenticationState("user-b", "session-b", workspace = null)
        compose.runOnIdle {
            auth.signOutAction = { target ->
                assertEquals(current, target)
                auth.state.value = other
            }
        }
        compose.openChatListSettings()
        compose.onNodeWithText("Sign out").performScrollTo().performClick()
        compose.onNodeWithText(app.getString(R.string.settings_sign_out_body)).assertIsDisplayed()
        compose.onNode(hasText("Sign out") and hasAnyAncestor(isDialog())).performClick()
        compose.waitUntilExactlyOneExists(hasText("Choose a workspace"), 5_000)
        compose.onNodeWithText("Account and security").assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.auth_signing_out)).assertDoesNotExist()
        assertEquals(other.session, auth.state.value.session)
    }

    @Test
    fun initializationFailureWithoutASessionOffersRetryInsteadOfSignOut() {
        val app = compose.activity.application as TestOkouApplication
        val auth = app.authentication as TestAuthentication
        compose.runOnIdle { auth.state.value = AuthenticationState(failed = true) }
        compose.onNodeWithText(app.getString(R.string.auth_unavailable)).assertIsDisplayed()
        compose.onNodeWithText("Sign out").assertDoesNotExist()
        compose.runOnIdle {
            auth.initializeAction = { auth.state.value = testAuthenticationState() }
        }
        compose.onNodeWithText(app.getString(UiR.string.okou_retry)).performClick()
        compose.openChatListSettings()
        compose.onNodeWithText("Account and security").performScrollTo().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w411dp-h731dp-notnight")
    fun signOutWaitHidesWorkspaceAndFailureRestoresSettingsAfterRecreation() {
        val app = compose.activity.application as TestOkouApplication
        val auth = app.authentication as TestAuthentication
        val response = CompletableDeferred<Unit>()
        val email = "account@example.com"
        val signingOut = app.getString(R.string.auth_signing_out)
        val failed = app.getString(R.string.auth_sign_out_failed)
        try {
            compose.runOnIdle {
                auth.account.value = NativeAccount("user-a", email)
                auth.signOutAction = {
                    response.await()
                    error("Sign-out failed")
                }
            }
            compose.openChatListSettings()
            compose.onNodeWithText("Sign out").performScrollTo().performClick()
            compose.onNode(hasText("Sign out") and hasAnyAncestor(isDialog())).performClick()
            compose.onNodeWithText(signingOut).assertIsDisplayed()
            compose.onNodeWithText(email).assertDoesNotExist()
            compose.onNodeWithText("Sign out").assertDoesNotExist()
            compose.activityRule.scenario.recreate()
            compose.onNodeWithText(signingOut).assertIsDisplayed()

            response.complete(Unit)
            compose.waitUntilExactlyOneExists(hasText(failed), 5_000)
            compose.onNodeWithText(failed).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Account and security").performScrollTo().assertIsDisplayed()
            compose.onAllNodesWithText(email)[0].assertExists()
            compose.onNodeWithText("Sign out of Okou?").assertDoesNotExist()
            compose.onNodeWithText("Appearance").assertExists()
        } finally {
            response.complete(Unit)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w411dp-h731dp-notnight")
    fun pastelPaletteKeepsSettingsAndDialogActionsReadable() {
        compose.openChatListSettings()
        compose.onNodeWithText("Color theme").performScrollTo().performClick()
        compose.onNode(isSelectable() and hasText("Deep lagoon")).assertIsDisplayed()
        val choice = compose.onNode(isSelectable() and hasText("Cotton sky"))
        choice.performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        choice.assertDoesNotExist()
        val colors = resolvePalette(OkouColorPalette.COTTON_SKY, dark = false)
        fun readable(value: String) {
            val node = compose.onNodeWithText(value, useUnmergedTree = true)
            node.performScrollTo()
            val foreground = node.textLayoutResult().layoutInput.style.color
            val surface = colors.surface
            assertTrue("$value exposes its rendered text color", foreground != Color.Unspecified)
            val contrast =
                (maxOf(foreground.luminance(), surface.luminance()) + 0.05f) /
                    (minOf(foreground.luminance(), surface.luminance()) + 0.05f)
            assertTrue("$value text contrast $contrast must be at least 4.5", contrast >= 4.5f)
        }
        readable("Account and security")
        readable("Cotton sky")
        readable("English")
        compose.onNodeWithText("Language").performScrollTo().performClick()
        readable("日本語")
    }

    @Test
    @Config(sdk = [28])
    fun applicationLanguageChangesUseTheNativeCompatibilityPathAndRecreateTheList() {
        try {
            compose.onNodeWithContentDescription("Chats").assertExists()
            compose.openChatListSettings()
            compose.onNodeWithText("Language").performScrollTo().performClick()
            compose
                .onNodeWithText("日本語")
                .performScrollTo()
                .performSemanticsAction(SemanticsActions.OnClick)
            compose.waitForIdle()
            compose.activityRule.scenario.recreate()
            compose.onNodeWithText("設定").assertExists()
            assertEquals(
                "ja",
                LocaleManagerCompat.getApplicationLocales(compose.activity)[0]?.language,
            )
            assertEquals("en", LocaleManagerCompat.getSystemLocales(compose.activity)[0]?.language)
            compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
            compose
                .onNodeWithContentDescription(compose.activity.getString(R.string.chat_list_title))
                .assertExists()
        } finally {
            compose.runOnUiThread { resetApplicationLocale() }
        }
    }
}
