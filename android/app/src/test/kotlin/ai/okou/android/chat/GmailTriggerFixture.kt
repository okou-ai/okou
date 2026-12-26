package ai.okou.android.chat

import ai.okou.android.*
import okhttp3.mockwebserver.MockResponse

internal object GmailTriggerFixture {
    const val thread = "cbd331ef-5ecf-4623-994c-53bf22525557"
    const val event = "42618d4d-105b-44ce-a9da-ab89ef5365ea"
    const val inbox = "76c95621-2609-4026-881a-e9cafe5d234f"
    // gmailTriggerId and gmailTriggerUrl from the same contract used by Web and the CLI.
    const val id = "339cad95-6cc7-5d01-918d-3042bd803f65"
    const val url =
        "/chats/$thread#gmail-trigger?workflowId=fedf496e-30a5-4d62-855c-b5a96f026d63" +
            "&config=%7B%22provider%22%3A%22gmail%22%2C%22event%22%3A%22new_message%22%2C%22match%22%3A%7B%22subject%22%3A%7B%22contains%22%3A%22Invoice%22%7D%7D%7D"
    const val link = "[Review Gmail trigger]($url)"
    val card = requireNotNull(GmailTriggerRequest.parse(thread, event, link))

    fun rejection(status: Int, code: String) =
        """{"error":{"code":"$code","message":"Request rejected"}}""".toJsonResponse(status)

    fun review(
        accounts: String = """{"id":"$inbox","email":"work@example.org","action":"use"}""",
        created: Boolean = false,
        source: String = url,
        mailbox: String? = null,
        config: String =
            """{"provider":"gmail","event":"new_message","match":{"subject":{"contains":"Invoice"}}}""",
    ): MockResponse {
        val watched = mailbox?.let { ""","mailbox":"$it"""" }.orEmpty()
        return """{"sourceUrl":"$source","workflowName":"Track invoices","eventConfig":$config$watched,"mailboxes":[$accounts],"created":$created}"""
            .toJsonResponse()
    }
}
