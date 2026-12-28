package ai.okou.android.chat

import org.junit.Assert.assertEquals
import org.junit.Test

internal class WorkspaceApprovalTextTest {
    @Test
    fun partialSearchResultsAndCustomRestrictionsStayVisible() {
        val incomplete = """Okou needs permission to read **3 external items**: **"Budget"**."""
        val warning =
            """Okou needs permission to read **2 external items**: **"A"**, **"B"**. Confidential."""
        for (message in listOf(incomplete, warning)) {
            val expected = GmailApprovalReason.Message(message)
            assertEquals(expected, gmailApprovalReason("search_threads", message))
        }
    }

    @Test
    fun onlyProviderIntroductionsChangeAndUserContentStaysLiteral() {
        val draft =
            "To: team@example.org\nBody: The agents want to read this. Do you want to allow this?"
        assertEquals(draft, approvalPrompt(draft))
        val actual = approvalPrompt("The agents need permission under the external sharing policy.")
        assertEquals("Okou needs permission under the external sharing policy.", actual)
        val text =
            """This agent wants to read **"Re: This agent & [plans](example.org)"** from an external user. Do you want to allow this?"""
        val expected = GmailApprovalReason.ExternalSender("Re: This agent & [plans](example.org)")
        assertEquals(expected, gmailApprovalReason("get_message", text))
    }
}
