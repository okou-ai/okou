package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.connectors.ConnectorAuthorization
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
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
    fun browserReturnsCannotLaunchAnotherGrantOrConsumeAnUnrelatedAttempt() = runTest {
        ConnectorApiFixture().use { fixture ->
            withConnectorModelEnv(fixture.service) { env ->
                val model = env.overlay.connector
                val attempt = async { env.authorizeGmail(null) }
                val pending =
                    model.uiState.first {
                        val action = it.action
                        action != null &&
                            !action.busy &&
                            action.authorization is ConnectorAuthorization.Browser
                    }
                val step = pending.action?.authorization as ConnectorAuthorization.Browser
                assertNull(env.auth.authorizing.value)
                assertEquals(ConversationAuthorizationOwner.Gmail, env.overlay.owner.value)
                model.openBrowser { true }
                assertFalse(env.stores.onAuthorizationReturn("unrelated-attempt"))
                fixture.authorizeGmail()
                assertTrue(env.stores.onAuthorizationReturn(step.attemptId))
                env.stores.onAuthorizationReturn(step.attemptId)
                assertEquals(GmailSignIn.Connected(CONNECTOR_GMAIL_ACCOUNT), attempt.await())
                assertNull(env.overlay.owner.value)
                assertEquals(1, fixture.oauthStartRequests.get())
                assertEquals(1, fixture.oauthCompletionRequests.get())
            }
        }
    }
}
