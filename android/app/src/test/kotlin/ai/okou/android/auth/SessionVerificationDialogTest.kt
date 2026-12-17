package ai.okou.android.auth

import ai.okou.android.OkouTheme
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
    application = TestOkouApplication::class,
)
class SessionVerificationDialogTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val session =
        NativeSession(
            userId = "user-1",
            sessionId = "sess-1",
            workspaceId = "org-a",
            active = true,
        )

    private fun verificationAuthentication(
        source: VerificationSource,
        submitted: AtomicReference<String?>,
    ): Authentication =
        object : Authentication by TestAuthentication() {
            override suspend fun reverify(
                expected: NativeSession,
                code: suspend (VerificationSource) -> String,
            ) {
                submitted.set(code(source))
            }
        }

    @Test
    fun submitsSixDigitCodeFiltersNonDigitsAndSetsSecureFlag() {
        val prompt = SessionVerificationPrompt()
        val submitted = AtomicReference<String?>(null)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val job =
                scope.launch {
                    prompt.verify(
                        verificationAuthentication(VerificationSource.Sms, submitted),
                        session,
                    )
                }
            compose.setContent { OkouTheme(dark = false) { SessionVerificationDialog(prompt) } }

            compose.onNodeWithText("SMS verification code").assertIsDisplayed()
            compose.runOnIdle {
                val dialog = checkNotNull(ShadowDialog.getLatestDialog())
                assertTrue(
                    checkNotNull(dialog.window).attributes.flags and
                        WindowManager.LayoutParams.FLAG_SECURE != 0,
                )
            }
            val input = compose.onNodeWithTag("session_verification_code_input")
            input
                .assertIsFocused()
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.ContentType,
                        ContentType.SmsOtpCode,
                    ),
                )
            compose.onNodeWithText("Continue").assertIsNotEnabled()

            input.performTextInput("12a-34")
            input.assert(hasText("1234"))
            compose.onNodeWithText("Continue").assertIsNotEnabled()

            input.performTextInput("5678")
            input.assert(hasText("123456"))
            compose.onNodeWithText("Continue").assertIsEnabled().performClick()

            compose.waitUntil(5_000) { job.isCompleted }
            assertEquals("123456", submitted.get())
            compose.onNode(isDialog()).assertDoesNotExist()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun submitsViaImeDoneAndShowsSourceSpecificTitle() {
        val prompt = SessionVerificationPrompt()
        val submitted = AtomicReference<String?>(null)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val job =
                scope.launch {
                    prompt.verify(
                        verificationAuthentication(VerificationSource.Authenticator, submitted),
                        session,
                    )
                }
            compose.setContent { OkouTheme(dark = false) { SessionVerificationDialog(prompt) } }

            compose.onNodeWithText("Authenticator app code").assertIsDisplayed()
            val input = compose.onNodeWithTag("session_verification_code_input")
            input.performTextInput("654321")
            input.performImeAction()

            compose.waitUntil(5_000) { job.isCompleted }
            assertEquals("654321", submitted.get())
            compose.onNode(isDialog()).assertDoesNotExist()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cancelDismissesWithoutSubmittingCode() {
        val prompt = SessionVerificationPrompt()
        val submitted = AtomicReference<String?>(null)
        val failed = AtomicBoolean(false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val job =
                scope.launch {
                    try {
                        prompt.verify(
                            verificationAuthentication(VerificationSource.Email, submitted),
                            session,
                        )
                    } catch (_: Exception) {
                        failed.set(true)
                    }
                }
            compose.setContent { OkouTheme(dark = false) { SessionVerificationDialog(prompt) } }

            compose.onNodeWithText("Email verification code").assertIsDisplayed()
            compose.onNodeWithTag("session_verification_code_input").performTextInput("123456")
            compose.onNodeWithText("Cancel").performClick()

            compose.waitUntil(5_000) { job.isCompleted }
            assertTrue(failed.get())
            assertNull(submitted.get())
            compose.onNode(isDialog()).assertDoesNotExist()
        } finally {
            scope.cancel()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h240dp-mdpi")
    fun compactHeightWindowKeepsVerificationInputAndActionsReachable() {
        val originalScale = RuntimeEnvironment.getFontScale()
        val prompt = SessionVerificationPrompt()
        val submitted = AtomicReference<String?>(null)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            RuntimeEnvironment.setFontScale(2f)
            compose.activityRule.scenario.recreate()
            val job =
                scope.launch {
                    prompt.verify(
                        verificationAuthentication(VerificationSource.Email, submitted),
                        session,
                    )
                }
            compose.setContent { OkouTheme(dark = false) { SessionVerificationDialog(prompt) } }

            compose.onNodeWithTag("session_verification_code_input").performTextInput("112233")
            compose
                .onNodeWithText("Continue")
                .performScrollTo()
                .assertIsDisplayed()
                .assertIsEnabled()
                .performClick()

            compose.waitUntil(5_000) { job.isCompleted }
            assertEquals("112233", submitted.get())
            compose.onNode(isDialog()).assertDoesNotExist()
        } finally {
            scope.cancel()
            RuntimeEnvironment.setFontScale(originalScale)
        }
    }
}
