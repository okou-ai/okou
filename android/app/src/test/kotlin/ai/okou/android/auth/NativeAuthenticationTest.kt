package ai.okou.android.auth

import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h900dp", application = TestOkouApplication::class)
class NativeAuthenticationTest {
    @get:Rule val compose = createComposeRule()

    private val service = FakeNativeAuthService()
    private val model = NativeAuthModel(service)

    private fun show() {
        compose.setContent { OkouTheme(dark = false) { NativeAuthentication(model) } }
    }

    private fun tap(text: String) {
        compose.onNodeWithText(text).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun enterEmail(email: String = " max@example.com ") {
        compose
            .onNodeWithContentDescription("Email address")
            .performScrollTo()
            .performTextInput(email)
    }

    @Test
    fun theFirstPageOffersEveryProviderAndOneContinueForAnEmail() {
        show()
        compose.onNodeWithText("Welcome to Okou").assertIsDisplayed()
        for (name in listOf("Apple", "Google")) compose
            .onNodeWithText("Continue with $name")
            .performScrollTo()
            .assertIsEnabled()
        compose.onNodeWithText("Terms of Service and Privacy Policy").assertExists()
        compose.onNodeWithText("Continue").assertIsNotEnabled()
        enterEmail()
        tap("Continue")
        assertEquals(listOf("email max@example.com"), service.calls)
        compose.onNodeWithText("Check your email").assertExists()
        compose
            .onNodeWithText("Enter the verification code we sent to max@example.com.")
            .assertExists()
    }

    @Test
    fun aCodeIsVerifiedAtSixDigitsAndCanGiveWayToThePassword() {
        show()
        enterEmail()
        tap("Continue")
        compose.onNodeWithContentDescription("Verification code").performTextInput("12345")
        compose.onNodeWithText("Verify and continue").assertIsNotEnabled()
        service.next = NativeAuthResult.Failed("Incorrect code")
        compose.onNodeWithContentDescription("Verification code").performTextInput("6")
        tap("Verify and continue")
        assertEquals("verify 123456", service.calls.last())
        compose.onNodeWithText("Incorrect code").assertExists()

        tap("Use password instead")
        compose.onNodeWithText("Enter your password").assertExists()
        compose.onNodeWithText("Incorrect code").assertDoesNotExist()
        compose.onNodeWithText("Log in").assertIsNotEnabled()

        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Welcome to Okou").assertExists()
        // The email stays in its field to correct.
        assertEquals("max@example.com", model.email.text.toString())
    }

    @Test
    fun aRequestHoldsThePageAndACancelledProviderSaysNothing() {
        val answer = CompletableDeferred<NativeAuthResult>()
        service.pending = answer
        show()
        tap("Continue with Google")
        compose.onNodeWithText("Please wait…").assertIsNotEnabled()
        compose.onNodeWithText("Continue with Apple").assertIsNotEnabled()
        answer.complete(NativeAuthResult.Cancelled)
        compose.waitForIdle()
        compose.onNodeWithText("Continue with Google").assertIsEnabled()
        assertEquals(null, model.error)
    }

    @Test
    fun aNewAccountFillsInOnlyWhatIsMissing() {
        service.next = NativeAuthResult.Profile(setOf(NativeAuthField.FirstName))
        show()
        enterEmail()
        tap("Continue")
        compose.onNodeWithText("A little about you").assertExists()
        compose.onNodeWithContentDescription("Last name").assertDoesNotExist()
        compose.onNodeWithText("Continue").assertIsNotEnabled()
        compose.onNodeWithContentDescription("First name").performTextInput("Max")
        service.next = NativeAuthResult.AdditionalVerification
        tap("Continue")
        assertTrue(service.calls.last().contains("firstName=Max, lastName=null"))
        compose.onNodeWithText("One more step").assertExists()
        compose.onNodeWithText("Continue securely").assertIsEnabled()
    }
}

private class FakeNativeAuthService : NativeAuthService {
    val calls = mutableListOf<String>()
    var next: NativeAuthResult = NativeAuthResult.Code(canUsePassword = true)
    var pending: CompletableDeferred<NativeAuthResult>? = null

    override val providers =
        listOf(
            NativeAuthProvider("oauth_apple", "Apple"),
            NativeAuthProvider("oauth_google", "Google"),
        )
    override val termsUrl = "https://okou.ai/terms"
    override val privacyUrl = "https://okou.ai/privacy"

    override fun reset() = Unit

    private suspend fun answer(call: String): NativeAuthResult {
        calls += call
        return pending?.await() ?: next
    }

    override suspend fun startEmail(email: String) = answer("email $email")

    override suspend fun startProvider(provider: NativeAuthProvider) = answer(provider.id)

    override suspend fun verify(code: String) = answer("verify $code")

    override suspend fun resendCode() = answer("resend")

    override suspend fun submitPassword(password: String) = answer("password")

    override suspend fun submitProfile(profile: NativeAuthProfile) = answer("$profile")
}
