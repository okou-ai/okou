package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.connectors.*
import androidx.compose.ui.test.*
import java.util.concurrent.*
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal class MailAppIntegrationTest : MailAppPanelFixture() {
    private val mailCard = hasTestTag("mail-review-card")

    private fun openReconnectDraft() {
        val card = mailCard and hasText("Reconnect required")
        waitDisplayed(card)
        node(card).performClick()
    }

    private val connectorSheet = hasTestTag("connector-sheet")
    private val inSheet = hasAnyAncestor(connectorSheet)

    private fun waitNode(matcher: SemanticsMatcher, timeoutMs: Long = 10_000) =
        compose.waitUntilAtLeastOneExists(matcher, timeoutMs)

    private fun waitDisplayed(matcher: SemanticsMatcher) =
        waitNode(matcher).also { node(matcher).assertIsDisplayed() }

    @Test
    fun verifiedDraftAndBatchCardsOpenNativeReviewsAndKeepOrdinaryInlineLinksClickable() =
        withMailFixture { fixture ->
            compose.waitUntilNodeCount(mailCard, 2, 10_000)
            waitNode(hasText("Release campaign"))
            compose.onAllNodes(mailCard).assertCountEquals(2)
            text("Read the inline draft here.").performFirstLinkClick()
            text("In a list").performFirstLinkClick()
            assertEquals(
                listOf("https://example.org/draft", "https://example.org/list"),
                fixture.externalLinks,
            )
            tag("mail-review-panel").assertDoesNotExist()
            compose.onAllNodes(mailCard)[0].performClick()
            assertDisplayed(tag("mail-review-panel"), text("Review this email before sending."))
            clickBackAndExpect { tag("mail-review-panel").assertDoesNotExist() }
            openBatch()
            tag("mail-review-panel").assertIsDisplayed()
            waitNode(hasText("Quarterly follow-up"))
        }

    @Test
    fun reconnectTargetsTheDraftAccountEvenWhenAnotherAccountIsDefault() {
        val defaultId = "10000000-0000-4000-8000-000000000014"
        withConnectorAuthorization({
            it.addAccount("gmail", CONNECTOR_GMAIL_ACCOUNT, "Draft mailbox")
            it.expectedGmailReconnectId = CONNECTOR_GMAIL_ACCOUNT
            it.addAccount("gmail", defaultId, "Default mailbox")
            it.selectDefaultAccount(defaultId)
        }) { _, authorization ->
            withMailFixture(reconnectDraft(), authorization) {
                openReconnectDraft()
                text("Reconnect").performClick()
                waitDisplayed(hasText("Draft mailbox") and inSheet)
                waitNode(hasText("Check authorization") and inSheet)
                assertMissing("Default mailbox", "Send")
            }
        }
    }
}
