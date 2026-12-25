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
            assertEquals(
                GmailApprovalReason.Message(message),
                gmailApprovalReason("search_threads", message),
            )
        }
    }

    @Test
    fun onlyProviderIntroductionsChangeAndUserContentStaysLiteral() {
        val draft =
            "To: team@example.org\nBody: The agents want to read this. Do you want to allow this?"
        assertEquals(draft, approvalPrompt(draft))
        assertEquals(
            "Okou needs permission under the external sharing policy.",
            approvalPrompt("The agents need permission under the external sharing policy."),
        )
        val text =
            """This agent wants to read **"Re: This agent & [plans](example.org)"** from an external user. Do you want to allow this?"""
        assertEquals(
            GmailApprovalReason.ExternalSender("Re: This agent & [plans](example.org)"),
            gmailApprovalReason("get_message", text),
        )
    }
}
