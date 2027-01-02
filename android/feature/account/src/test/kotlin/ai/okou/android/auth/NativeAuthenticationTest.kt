package ai.okou.android.auth

import ai.okou.android.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.LinkAnnotation
import kotlinx.coroutines.CompletableDeferred
import org.junit.*
import org.junit.Assert.*
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@Config(sdk = [35], qualifiers = "en-rUS-w411dp-h900dp")
internal class NativeAuthenticationTest : ContentComposeFixture() {

    private val service = FakeNativeAuthService()
    private val model = NativeAuthModel(service)

    private fun show() = compose.setOkouContent { NativeAuthentication(model) }

    private fun tap(text: String) {
        compose.onNodeWithText(text).scrollAndClick()
        compose.waitForIdle()
    }

    private fun enterEmail() {
        compose
            .onNodeWithContentDescription("Email address")
            .performScrollTo()
            .performTextInput(" max@example.com ")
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
    fun legalLinkFailuresStayInlineAndClearWhenTheBrowserOpens() {
        show()
        enterEmail()
        val email = model.email.text.toString()
        val links = compose.onNodeWithText("Terms of Service and Privacy Policy")
        val error = compose.onNodeWithText("Couldn’t open a browser.")
        val application = shadowOf(RuntimeEnvironment.getApplication())
        fun openLink(tag: String) {
            links.performScrollTo().performFirstLinkClick {
                (it.item as? LinkAnnotation.Clickable)?.tag == tag
            }
        }
        for (tag in listOf("terms", "privacy")) {
            application.checkActivities(true)
            try {
                openLink(tag)
                error.performScrollTo().assertIsDisplayed()
            } finally {
                application.checkActivities(false)
            }
            openLink(tag)
            error.assertDoesNotExist()
            assertEquals("https://okou.ai/$tag", application.nextStartedActivity.dataString)
        }
        assertEquals(email, model.email.text.toString())
        assertNull(model.error)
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
        compose.expectAfterIdle { compose.onNodeWithText("Continue with Google").assertIsEnabled() }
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

    @Test
    fun allBrandProvidersAndUnknownFallbackIconRenderEnabled() {
        service.providers =
            listOf(
                NativeAuthProvider("oauth_apple", "Apple"),
                NativeAuthProvider("oauth_google", "Google"),
                NativeAuthProvider("oauth_microsoft", "Microsoft"),
                NativeAuthProvider("oauth_slack", "Slack"),
                NativeAuthProvider("oauth_custom", "Custom"),
            )
        show()
        for (name in listOf("Apple", "Google", "Microsoft", "Slack", "Custom")) {
            compose.onNodeWithText("Continue with $name").performScrollTo().assertIsEnabled()
        }
    }

    @Test
    fun publicSignInScreenEntryPointRendersOptions() {
        compose.setOkouContent { SignInScreen() }
        compose.onNodeWithText("Welcome to Okou").assertIsDisplayed()
        compose.onNodeWithText("Continue").assertIsNotEnabled()
        enterEmail()
        compose.onNodeWithText("Continue").assertIsEnabled()
    }
}

private class FakeNativeAuthService : NativeAuthService {
    val calls = mutableListOf<String>()
    var next: NativeAuthResult = NativeAuthResult.Code(canUsePassword = true)
    var pending: CompletableDeferred<NativeAuthResult>? = null

    override var providers =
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
