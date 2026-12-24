package ai.okou.android.chat

import ai.okou.android.CONNECTOR_GMAIL_ACCOUNT
import ai.okou.android.CONNECTOR_GOOGLE_NATIVE_CODE
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.connectors.ConnectorAuthorization
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GmailAttachmentAuthorizationTest {
    @Test
    fun inlineApprovalReservesItsOwnSlotUntilReleased() {
        val slot = ConversationCardOverlaySlot()
        val attachment = ConversationAuthorizationOwner.Gmail
        val draft = ConversationAuthorizationOwner.MailDraft
        val connector = ConversationAuthorizationOwner.ConnectorCard

        assertTrue(slot.showAuthorization(attachment))
        assertEquals(ConversationCardOverlay.GmailAuthorization, slot.active)
        slot.closeAuthorization(draft)
        assertFalse(slot.showAuthorization(connector))
        slot.closeAuthorization(connector)
        assertFalse(slot.showAuthorization(draft))

        slot.closeAuthorization(attachment)
        assertNull(slot.active)
        assertTrue(slot.showAuthorization(draft))
        assertFalse(slot.showAuthorization(attachment))
        slot.closeAuthorization(draft)
        assertTrue(slot.showAuthorization(connector))
    }

    @Test
    fun providerCancellationReleasesOnlyThisAttemptAndCannotReturnAnAccount() =
        nativeAttempt(cancel = true)

    @Test fun verifiedNativeReturnProvidesTheExactAccountOnlyOnce() = nativeAttempt(cancel = false)

    @Test
    fun providerRefusalCannotBeUsedAsAnAuthorizationReceipt() =
        nativeAttempt(cancel = false, refuse = true)

    @Test
    fun aLostGoogleCallbackResponseRecoversOnlyFromTheReceipt() =
        nativeAttempt(cancel = false, loseResponse = true)

    @Test
    fun browserReturnsCannotLaunchAnotherGrantOrConsumeAnUnrelatedAttempt() = runTest {
        ConnectorApiFixture().use { fixture ->
            withConnectorModelEnv(fixture.service) { env ->
                val model = env.overlay.connector
                val attempt = async {
                    env.overlay.authorizeGmail(null)
                }
                val pending =
                    model.uiState.first {
                        val action = it.action
                        action != null &&
                            !action.busy &&
                            action.authorization is ConnectorAuthorization.Browser
                    }
                val step = pending.action?.authorization as ConnectorAuthorization.Browser
                model.openBrowser { true }
                assertFalse(model.onNativeAuthorizationReturn("unrelated-attempt"))
                fixture.authorizeGmail()
                assertTrue(model.onNativeAuthorizationReturn(step.attemptId))
                model.onNativeAuthorizationReturn(step.attemptId)
                assertEquals(GmailSignIn.Connected(CONNECTOR_GMAIL_ACCOUNT), attempt.await())
                assertNull(env.overlay.owner.value)
                assertEquals(1, fixture.oauthStartRequests.get())
                assertEquals(1, fixture.oauthCompletionRequests.get())
            }
        }
    }

    private fun nativeAttempt(
        cancel: Boolean,
        refuse: Boolean = false,
        loseResponse: Boolean = false,
    ) = runTest {
        ConnectorApiFixture().use { fixture ->
            fixture.enableAndroidGoogleNative = true
            fixture.loseFirstGoogleNativeCallbackReply = loseResponse
            if (refuse) fixture.googleNativeCallbackErrorMessage = "Access denied"
            withConnectorModelEnv(fixture.service) { env ->
                val model = env.overlay.connector
                val attempt = async { env.overlay.authorizeGmail(null) }
                val pending =
                    model.uiState.first {
                        val action = it.action
                        action != null &&
                            !action.busy &&
                            action.authorization is ConnectorAuthorization.GoogleNative
                    }
                val step = pending.action?.authorization as ConnectorAuthorization.GoogleNative
                assertTrue(model.beginGoogleNativeAuthorization(step.attemptId))
                assertFalse(model.beginGoogleNativeAuthorization(step.attemptId))
                assertEquals(GmailSignIn.Failed, env.overlay.authorizeGmail(null))
                assertNull(env.auth.authorizing.value)
                if (cancel) {
                    model.cancelGoogleNativeAuthorization(step.attemptId)
                } else {
                    model.completeGoogleNativeAuthorization(
                        step.attemptId,
                        CONNECTOR_GOOGLE_NATIVE_CODE,
                    )
                }
                assertEquals(
                    when {
                        cancel -> GmailSignIn.Cancelled
                        refuse -> GmailSignIn.Failed
                        else -> GmailSignIn.Connected(CONNECTOR_GMAIL_ACCOUNT)
                    },
                    attempt.await(),
                )
                assertNull(env.overlay.owner.value)
                assertEquals(1, fixture.oauthStartRequests.get())
                assertEquals(if (cancel) 0 else 1, fixture.googleNativeCallbackRequests.size)
                if (loseResponse) assertTrue(fixture.oauthCompletionRequests.get() > 0)
            }
        }
    }
}
