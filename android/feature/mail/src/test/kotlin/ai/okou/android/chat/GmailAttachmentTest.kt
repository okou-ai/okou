package ai.okou.android.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GmailAttachmentTest {
    private val thread = "9dbdd2ce-c64a-49c9-af4a-5719b34001ec"
    private val event = "bcb59c72-c6c0-4bf9-91cb-7497cfaa1968"
    private val mcp = "76c95621-2609-4026-881a-e9cafe5d234f"
    private val url =
        "/chats/$thread#gmail-attachment?connectionId=$mcp&messageId=ab01&from=a%2Bb%40example.org&file=a+b.pdf&file=%E5%9B%BE%2B.png"
    private val card = checkNotNull(GmailAttachmentRequest.parse(thread, event, "[Review]($url)"))

    @Test
    fun onlyOneExactMessageWithSafeUniqueFilenames() {
        assertEquals("a+b@example.org", card.sender)
        assertEquals(listOf("a b.pdf", "图+.png"), card.filenames)
        assertEquals(url, card.sourceUrl)
        assertEquals(card, GmailAttachmentRequest.parse(thread, event, "Question\n$url\n"))
        for (bad in
            listOf(
                "https://wrong.invalid$url",
                url.replace(thread, event),
                "$url\n$url",
                "text $url",
                "$url&file=a%20b.pdf",
                "$url&file=%E2%80%AEtxt",
                "$url&file=..%2Fsecret",
                "$url&file=%00",
                "$url&messageId=a",
                "$url&from=a@b.co",
                "$url&extra=x",
                url.replace("ab01", "invalid"),
                url.replace(mcp, "12345678-1234-0000-1234-123456789012"),
                url.substringBefore("&file"),
                "$url&file=%ZZ",
                "$url&file=",
                "$url&file=" + "x".repeat(256),
                url + (1..9).joinToString("") { "&file=$it" },
            )) assertNull(bad, GmailAttachmentRequest.parse(thread, event, bad))
    }
}
