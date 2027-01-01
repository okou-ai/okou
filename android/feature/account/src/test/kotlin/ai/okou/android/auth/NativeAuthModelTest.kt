package ai.okou.android.auth

import ai.okou.android.advanceAndRun
import ai.okou.android.clearAndJoin
import ai.okou.android.own
import ai.okou.android.runStep
import ai.okou.android.withTestMain
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class NativeAuthModelTest {
    @Test
    fun quickReentryRetiresPreviousCompletionDelayAndPreventsOverlappingSubmit() =
        withModel { model, service ->
            service.next = NativeAuthResult.Complete
            runStep { model.startProvider(GoogleProvider) }
            assertTrue(model.isWorking)
            assertEquals(listOf("oauth_google"), service.calls)

            advanceAndRun(4_000)
            runStep { model.shown() }
            assertFalse(model.isWorking)
            assertEquals(NativeAuthModel.Step.Options, model.step)
            assertEquals("", model.email.text.toString())

            val firstAttempt = service.enqueuePending()
            model.email.setTextAndPlaceCursorAtEnd("a@example.com")
            runStep { model.startEmail() }
            assertTrue(model.isWorking)
            assertEquals(listOf("oauth_google", "email a@example.com"), service.calls)

            advanceAndRun(6_000)
            assertTrue(model.isWorking)

            model.email.setTextAndPlaceCursorAtEnd("b@example.com")
            runStep { model.startEmail() }
            assertTrue(model.isWorking)
            assertEquals(listOf("oauth_google", "email a@example.com"), service.calls)

            firstAttempt.complete(NativeAuthResult.Code(canUsePassword = true))
            runCurrent()
            assertFalse(model.isWorking)
            assertEquals(NativeAuthModel.Step.Code, model.step)
            assertTrue(model.canUsePassword)
            assertEquals(testScheduler.currentTime + 30_000L, model.resendAvailableAt)
        }

    @Test
    fun reentryAfterCompletionTimeoutStillResetsFormAndKeepsNewRequestLocked() =
        withModel { model, service ->
            model.email.setTextAndPlaceCursorAtEnd("old@example.com")
            service.next = NativeAuthResult.Complete
            runStep { model.startProvider(GoogleProvider) }
            assertTrue(model.isWorking)

            advanceAndRun(11_000)
            assertFalse(model.isWorking)

            runStep { model.shown() }
            assertFalse(model.isWorking)
            assertEquals(NativeAuthModel.Step.Options, model.step)
            assertEquals("", model.email.text.toString())

            val attempt = service.enqueuePending()
            model.email.setTextAndPlaceCursorAtEnd("a@example.com")
            runStep { model.startEmail() }
            assertTrue(model.isWorking)

            advanceAndRun(6_000)
            assertTrue(model.isWorking)

            model.email.setTextAndPlaceCursorAtEnd("b@example.com")
            runStep { model.startEmail() }
            assertEquals(listOf("oauth_google", "email a@example.com"), service.calls)

            attempt.complete(NativeAuthResult.Password)
            runCurrent()
            assertFalse(model.isWorking)
            assertEquals(NativeAuthModel.Step.Password, model.step)
        }

    @Test
    fun rotationDuringInProgressSignInPreservesActiveRequest() = withModel { model, service ->
        val attempt = service.enqueuePending()
        model.email.setTextAndPlaceCursorAtEnd("a@example.com")
        runStep { model.startEmail() }
        assertTrue(model.isWorking)

        runStep { model.shown() }
        assertTrue(model.isWorking)
        assertEquals("a@example.com", model.email.text.toString())
        assertEquals(0, service.resetCount)

        attempt.complete(NativeAuthResult.Password)
        runCurrent()
        assertFalse(model.isWorking)
        assertEquals(NativeAuthModel.Step.Password, model.step)
    }

    @Test
    fun completionTimeoutUnlocksWithoutTransitionAndRetryDoesNotRepeatPatienceDelay() =
        withModel { model, service ->
            service.next = NativeAuthResult.Complete
            runStep { model.startProvider(GoogleProvider) }
            assertTrue(model.isWorking)

            advanceAndRun(9_999)
            assertTrue(model.isWorking)
            advanceAndRun(1)
            assertFalse(model.isWorking)

            val retry = service.enqueuePending()
            model.email.setTextAndPlaceCursorAtEnd("retry@example.com")
            runStep { model.startEmail() }
            assertTrue(model.isWorking)

            runStep { model.shown() }
            assertTrue(model.isWorking)
            assertEquals("retry@example.com", model.email.text.toString())
            assertEquals(0, service.resetCount)

            retry.complete(NativeAuthResult.Failed("Try again"))
            runCurrent()
            assertFalse(model.isWorking)
            assertEquals("Try again", model.error)
        }

    @Test
    fun navigationAfterCompletionTimeoutClearsCompletedStateAcrossRotation() =
        withModel { model, service ->
            service.next = NativeAuthResult.Code(canUsePassword = true)
            model.email.setTextAndPlaceCursorAtEnd("a@example.com")
            runStep { model.startEmail() }
            assertEquals(NativeAuthModel.Step.Code, model.step)

            model.code.setTextAndPlaceCursorAtEnd("123456")
            service.next = NativeAuthResult.Complete
            runStep { model.verify() }
            advanceAndRun(10_000)
            assertFalse(model.isWorking)

            runStep { model.usePassword() }
            assertEquals(NativeAuthModel.Step.Password, model.step)
            runStep { model.shown() }
            assertEquals(NativeAuthModel.Step.Password, model.step)
            assertEquals("a@example.com", model.email.text.toString())

            model.password.setTextAndPlaceCursorAtEnd("secret")
            runStep { model.submitPassword() }
            advanceAndRun(10_000)
            assertFalse(model.isWorking)

            runStep { model.back() }
            assertEquals(NativeAuthModel.Step.Options, model.step)
            runStep { model.shown() }
            assertEquals(NativeAuthModel.Step.Options, model.step)
            assertEquals("a@example.com", model.email.text.toString())
        }

    @Test
    fun synchronousCompletionAndQuickReentryWorkOnMainImmediate() =
        withModel(immediateMain = true) { model, service ->
            service.next = NativeAuthResult.Failed("Bad request")
            model.email.setTextAndPlaceCursorAtEnd("a@example.com")
            model.startEmail()
            assertFalse(model.isWorking)
            assertEquals("Bad request", model.error)

            service.next = NativeAuthResult.Complete
            model.startProvider(GoogleProvider)
            assertTrue(model.isWorking)
            assertNull(model.error)

            advanceAndRun(4_000)
            model.shown()
            assertFalse(model.isWorking)
            assertEquals("", model.email.text.toString())

            val attempt = service.enqueuePending()
            model.email.setTextAndPlaceCursorAtEnd("next@example.com")
            model.startEmail()
            advanceAndRun(6_000)
            assertTrue(model.isWorking)

            attempt.complete(NativeAuthResult.Password)
            runCurrent()
            assertFalse(model.isWorking)
            assertEquals(NativeAuthModel.Step.Password, model.step)
        }

    @Test
    fun resendEnforcesCooldownAndSensitiveInputsClearAcrossTransitions() =
        withModel { model, service ->
            service.next = NativeAuthResult.Code(canUsePassword = true)
            model.email.setTextAndPlaceCursorAtEnd("user@example.com")
            runStep { model.startEmail() }
            assertEquals(NativeAuthModel.Step.Code, model.step)
            assertEquals(30_000L, model.resendAvailableAt)

            advanceAndRun(29_999)
            runStep { model.resendCode() }
            assertEquals(listOf("email user@example.com"), service.calls)

            advanceAndRun(1)
            runStep { model.resendCode() }
            assertEquals(listOf("email user@example.com", "resend"), service.calls)
            assertEquals(60_000L, model.resendAvailableAt)

            model.code.setTextAndPlaceCursorAtEnd("123456")
            runStep { model.usePassword() }
            assertEquals(NativeAuthModel.Step.Password, model.step)
            assertEquals("", model.code.text.toString())
            assertEquals("user@example.com", model.email.text.toString())

            model.password.setTextAndPlaceCursorAtEnd("secret-1")
            runStep { model.back() }
            assertEquals(NativeAuthModel.Step.Options, model.step)
            assertEquals("", model.password.text.toString())
            assertEquals("user@example.com", model.email.text.toString())
            assertEquals(1, service.resetCount)

            service.next = NativeAuthResult.Profile(setOf(NativeAuthField.Password))
            runStep { model.startEmail() }
            assertEquals(NativeAuthModel.Step.Profile, model.step)
            model.password.setTextAndPlaceCursorAtEnd("secret-2")
            service.next = NativeAuthResult.AdditionalVerification
            runStep { model.submitProfile() }
            assertEquals(NativeAuthModel.Step.AdditionalVerification, model.step)
            assertEquals("", model.password.text.toString())

            runStep { model.back() }
            service.next = NativeAuthResult.Password
            runStep { model.startEmail() }
            model.password.setTextAndPlaceCursorAtEnd("secret-3")
            service.next = NativeAuthResult.Complete
            runStep { model.submitPassword() }
            assertEquals("", model.password.text.toString())
            runStep { model.shown() }
            assertEquals("", model.email.text.toString())
        }

    private fun withModel(
        immediateMain: Boolean = false,
        block: suspend TestScope.(NativeAuthModel, RecordingNativeAuthService) -> Unit,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val main = if (immediateMain) UnconfinedTestDispatcher(testScheduler) else dispatcher
        withTestMain(main) {
            val store = ViewModelStore()
            val service = RecordingNativeAuthService()
            val auth = NativeAuthModel(service) { testScheduler.currentTime }
            val model = store.own("auth", auth)
            try {
                block(model, service)
            } finally {
                withContext(NonCancellable) { store.clearAndJoin() }
            }
        }
    }
}

private val GoogleProvider = NativeAuthProvider("oauth_google", "Google")

private class RecordingNativeAuthService : NativeAuthService {
    val calls = mutableListOf<String>()
    var resetCount = 0
    var next: NativeAuthResult = NativeAuthResult.Code(canUsePassword = true)
    private val pendingResults = ArrayDeque<CompletableDeferred<NativeAuthResult>>()

    override val providers = listOf(GoogleProvider)
    override val termsUrl = "https://okou.ai/terms"
    override val privacyUrl = "https://okou.ai/privacy"

    fun enqueuePending(): CompletableDeferred<NativeAuthResult> =
        CompletableDeferred<NativeAuthResult>().also(pendingResults::addLast)

    override fun reset() {
        resetCount++
    }

    private suspend fun answer(call: String): NativeAuthResult {
        calls += call
        return pendingResults.removeFirstOrNull()?.await() ?: next
    }

    override suspend fun startEmail(email: String) = answer("email $email")

    override suspend fun startProvider(provider: NativeAuthProvider) = answer(provider.id)

    override suspend fun verify(code: String) = answer("verify $code")

    override suspend fun resendCode() = answer("resend")

    override suspend fun submitPassword(password: String) = answer("password")

    override suspend fun submitProfile(profile: NativeAuthProfile) = answer("$profile")
}
