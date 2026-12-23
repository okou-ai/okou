package ai.okou.android.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GmailAttachmentRenderingTest {
    private val thread = "cbd331ef-5ecf-4623-994c-53bf22525557"
    private val event = "42618d4d-105b-44ce-a9da-ab89ef5365ea"
    private val url =
        "/chats/$thread#gmail-attachment?connectionId=09d4951b-a326-4db6-8e2c-a749a1d88829" +
            "&messageId=ab123&from=a%40example.org&file=a%20b.pdf"

    private fun renders(
        source: String,
        enabled: Boolean = true,
        streaming: Boolean = false,
        id: String? = event,
    ) =
        ReplyMarkdown(
                blocks = listOf(HistoryBlock(HistoryBlockKind.Text, source)),
                interactiveLinks = true,
                requireUrlTerminator = streaming,
                actionContext =
                    ConversationActionContext(thread, gmailAttachmentsEnabled = enabled),
                messageId = id,
            )
            .startsWithCard

    @Test
    fun onlyCompletedAssistantRequestsPromoteAndLegacyPickerStillWorks() {
        for (link in listOf(url, "[Review]($url)", "[Review](https://app.okou.ai$url)")) {
            assertTrue(link, renders(link))
            assertFalse(renders(link, enabled = false))
            assertFalse(renders(link, streaming = true))
            assertFalse(renders(link, id = null))
        }
        assertFalse(renders("$url\n\n$url"))
        assertFalse(renders("https://wrong.invalid$url"))
        val fence = "```"
        assertFalse(renders("$fence\n$url\n$fence"))
        assertTrue(renders("/chats/$thread#gmail-attachment", enabled = false))
        assertTrue(renders("/chats/$thread#gmail-attachment"))
    }
}
