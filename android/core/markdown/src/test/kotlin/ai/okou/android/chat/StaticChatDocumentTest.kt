package ai.okou.android.chat

import kotlinx.coroutines.test.runTest
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test

class StaticChatDocumentTest {
    @Test
    fun staticReplyDocumentRemovesNavigationAndOnlyEmbedsResolvedImages() = runTest {
        val url = "https://chat.invalid/artifacts/abcdefgh01.png"
        val source =
            """
            <style>p{color:green}</style>
            <p onclick="notify()">Growth <a href="https://example.invalid">24%</a></p>
            <svg viewBox="0 0 50 20"><text>Sales</text></svg>
            <img src="$url" srcset="https://example.invalid/pixel">
            <script>notify()</script><form><input></form><iframe></iframe>
        """
                .trimIndent()
        val bytes = "data:image/png;base64,dGVzdA=="
        val htmlOrNull =
            staticChatDocument(source, ink = 0xff123456.toInt()) {
                assertEquals(url, it)
                bytes
            }
        val html = checkNotNull(htmlOrNull)
        val document = Jsoup.parse(html)
        val styles = document.head().select("style").map { it.data() }
        assertTrue(styles.first().contains("background:transparent;color:#123456"))
        assertEquals("p{color:green}", styles.last())
        assertEquals("Growth 24%", document.select("p").text())
        assertEquals("Sales", document.select("svg text").text())
        assertEquals(bytes, document.select("img").attr("src"))
        assertTrue(document.select("script,iframe,form,input,[srcset],[onclick],a[href]").isEmpty())
        assertFalse(html.contains(url))
        assertNull(staticChatDocument(source) { null })
    }

    @Test
    fun staticReplyDocumentCountsEveryManagedImageAttributeBeforeRendering() = runTest {
        val icon = "data:image/png;base64,dGVzdA=="
        val photo = "data:image/png;base64,".padEnd(4 * 1024 * 1024 - icon.length, 'A')
        val images =
            mapOf("photo" to photo, "icon" to icon, "badge" to "data:image/png;base64,YQ==")
        suspend fun render(html: String) = staticChatDocument(html) { images.getValue(it) }

        val source =
            """
            <img src="photo" width="48" alt="Ada">
            <svg><image href="icon" xlink:href="#local"/></svg>
            <img src="$icon">
            """
                .trimIndent()
        val document = Jsoup.parse(checkNotNull(render(source)))
        assertEquals(listOf(photo, icon), document.select("img").map { it.attr("src") })
        assertEquals("48", document.select("img[alt=Ada]").attr("width"))
        assertEquals(icon, document.select("image").attr("href"))
        assertEquals("#local", document.select("image").attr("xlink:href"))

        assertTrue("Repeated image exceeds the limit", render("$source<img src='icon'>") == null)
        val withBadge = source.replace("#local", "badge")
        assertTrue("Distinct SVG image exceeds the limit", render(withBadge) == null)
    }
}
