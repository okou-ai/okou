package ai.okou.android

import ai.okou.android.auth.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.workspaceselection.R as SelectionR
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import kotlinx.coroutines.CompletableDeferred
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS")
internal class MainActivityTest : MainActivityComposeFixture {
    @get:Rule
    override val compose =
        createAndroidComposeRule<MainActivity>(ComposeUiTestConfig(inputMode = InputMode.Keyboard))

    @Test
    @Config(qualifiers = "en-rUS-w411dp-h731dp-notnight")
    fun settingsOnlyShowTheActiveAccountAndSignOutRequiresConfirmation() {
        val app = compose.activity.application as TestOkouApplication
        val auth = app.authentication as TestAuthentication
        onIdle { auth.account.value = NativeAccount("other-user", "other@okou.test") }
        compose.openChatListSettings()
        compose.settingsRow("Account and security")
        assertMissing("other@okou.test")
        val email = "account@example.com"
        compose.runOnIdle { auth.account.value = NativeAccount("user-a", email) }
        val actual =
            compose
                .onAllNodesWithText(email, useUnmergedTree = true)[0]
                .scrollAndAssertDisplayed()
                .textLayoutResult()
                .lineCount
        assertEquals(1, actual)
        // Sign out is on the Settings home page, in the destructive colour, as on iOS.
        compose.settingsRow("Appearance")
        val signOut = compose.settingsRow("Sign out")
        signOut.focus(assertSuccess = false)
        signOut.assertIsFocused()
        val destructive = resolvePalette(OkouColorPalette.DEFAULT, dark = false).error
        val actualColor = unmergedText("Sign out").textLayoutResult().layoutInput.style.color
        assertEquals(destructive, actualColor)
        signOut.clickAndExpect { text("Sign out of Okou?").assertIsDisplayed() }
        text("Cancel").clickAndExpect { signOut.assertIsFocused() }
        onIdle { assertTrue(auth.state.value.session?.active == true) }
    }

    @Test
    @Config(qualifiers = "en-rUS-w411dp-h731dp-notnight")
    fun signOutConfirmationSurvivesRecreationWithItsRowBelowTheViewport() {
        compose.openChatListSettings()
        val row = compose.settingsRow("Sign out")
        row.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
        text("Sign out of Okou?").assertIsDisplayed()

        // Restore the dialog before touching the list, even if the Account group is offscreen.
        withQualifiers("en-rUS-w411dp-h280dp-land-notnight", recreate = ::recreate) {
            text("Sign out of Okou?").assertIsDisplayed()
            text("Cancel").performClick()
            row.assertDisplayedAndFocused()
            recreate()
            text("Sign out of Okou?").assertDoesNotExist()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w411dp-h731dp-notnight")
    fun colorThemeRestoresItsOwnRowAfterRecreatingWithTheSheetOpen() {
        compose.openChatListSettings()
        val row = compose.settingsRow("Color theme")
        row.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
        val selected = node(isSelectable() and hasText("Default"))
        selected.assertIsSelected()

        withQualifiers("en-rUS-w411dp-h280dp-land-notnight", recreate = ::recreate) {
            selected.assertIsSelected().performClick()
            row.assertDisplayedAndFocused()
            recreate()
            selected.assertDoesNotExist()
        }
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
        compose.settingsRow("Sign out").performClick()
        text(app.getString(SelectionR.string.settings_sign_out_body)).assertIsDisplayed()
        node(hasText("Sign out") and hasAnyAncestor(isDialog())).performClick()
        waitExists(hasText("Choose a workspace"), 5_000)
        assertMissing(
            text("Account and security"),
            text(app.getString(SelectionR.string.auth_signing_out)),
        )
        assertEquals(other.session, auth.state.value.session)
    }

    @Test
    fun initializationFailureWithoutASessionOffersRetryInsteadOfSignOut() {
        val app = compose.activity.application as TestOkouApplication
        val auth = app.authentication as TestAuthentication
        compose.runOnIdle { auth.state.value = AuthenticationState(failed = true) }
        text(app.getString(SelectionR.string.auth_unavailable)).assertIsDisplayed()
        assertMissing("Sign out")
        onIdle { auth.initializeAction = { auth.state.value = testAuthenticationState() } }
        text(app.getString(UiR.string.okou_retry)).performClick()
        compose.openChatListSettings()
        compose.settingsRow("Account and security")
    }

    @Test
    fun unavailableSessionWithSignedInSnapshotOffersRetryAndSignOut() {
        val app = compose.activity.application as TestOkouApplication
        val auth = app.authentication as TestAuthentication
        compose.runOnIdle { auth.state.value = testAuthenticationState().copy(failed = true) }
        text(app.getString(SelectionR.string.auth_unavailable)).assertIsDisplayed()
        val retry = text(app.getString(UiR.string.okou_retry)).assertIsDisplayed()
        val signOut = text(app.getString(SelectionR.string.auth_sign_out)).assertIsDisplayed()
        assertTrue(retry.bounds().bottom <= signOut.bounds().top)
        onIdle { auth.initializeAction = { auth.state.value = testAuthenticationState() } }
        retry.performClick()
        compose.openChatListSettings()
        compose.settingsRow("Account and security")
    }

    @Test
    @Config(qualifiers = "en-rUS-w411dp-h731dp-notnight")
    fun signOutWaitHidesWorkspaceAndFailureRestoresSettingsAfterRecreation() {
        val app = compose.activity.application as TestOkouApplication
        val auth = app.authentication as TestAuthentication
        val response = CompletableDeferred<Unit>()
        val email = "account@example.com"
        val signingOut = app.getString(SelectionR.string.auth_signing_out)
        val failed = app.getString(SelectionR.string.auth_sign_out_failed)
        completeOnExit(response) {
            compose.runOnIdle {
                auth.account.value = NativeAccount("user-a", email)
                auth.signOutAction = {
                    response.await()
                    error("Sign-out failed")
                }
            }
            compose.openChatListSettings()
            compose.settingsRow("Sign out").performClick()
            node(hasText("Sign out") and hasAnyAncestor(isDialog())).performClick()
            text(signingOut).assertIsDisplayed()
            assertMissing(email, "Sign out")
            // The saved viewport starts several groups above Account in the shorter window.
            withQualifiers("en-rUS-w411dp-h280dp-land-notnight", recreate = ::recreate) {
                text(signingOut).assertIsDisplayed()
                response.complete(Unit)
                awaitLabel(failed, 5_000).assertIsDisplayed()
                compose.settingsRow("Account and security")
                compose.onAllNodesWithText(email)[0].assertExists()
                text("Sign out of Okou?").assertDoesNotExist()

                val top = compose.settingsRow("Appearance").bounds().top
                clickBack()
                compose.openChatListSettings()
                assertEquals(top, text("Appearance").displayedBounds().top)
            }
        }
    }
}
