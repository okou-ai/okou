package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal const val PlanOptionsJson =
    """{"title":"Plan","options":[{"id":"one","label":"Brief","preview":"First **preview**"},{"id":"two","label":"Long","preview":"Hidden detail"}],"actions":[{"type":"confirm","label":"Use it"}]}"""

internal const val PlanOptionsFence = "```okou-options\n$PlanOptionsJson\n```"

class OptionsFenceTest {
    @Test
    fun onlyRecognizedOptionsActionsSuppressSuggestions() {
        fun hasCard(text: String, enabled: Boolean = true, inlineImages: Boolean = true): Boolean =
            HistoryMessage(
                    "reply",
                    "run",
                    HistoryRole.Assistant,
                    listOf(HistoryBlock(HistoryBlockKind.Text, text)),
                )
                .hasOptionsCard(
                    ConversationActionContext(CHAT_PERSONAL, chatFormsEnabled = enabled),
                    inlineImages = inlineImages,
                    timeFormat = MarkdownTimeFormat(Locale.US, "UTC", "HH:mm"),
                )

        val link = optionsFixtureLink()
        assertTrue(hasCard(PlanOptionsFence))
        assertTrue(hasCard("- [Choose]($link)", enabled = false))
        assertTrue(hasCard("[Choose](${link.replace("/options/", "/&#111;ptions/")})"))
        assertFalse(hasCard(PlanOptionsFence, enabled = false))
        assertFalse(hasCard(PlanOptionsFence.prependIndent("> ")))
        assertFalse(hasCard(PlanOptionsFence.removeSuffix("```")))
        assertFalse(hasCard("```okou-options\n{}\n```"))
        assertFalse(hasCard("`$link`"))
        val image = "![[Choose]($link)](https://example.org/plan.png)"
        assertFalse(hasCard(image))
        assertTrue(hasCard(image, inlineImages = false))
        assertTrue(hasCard("[![Plan](https://example.org/plan.png)]($link)"))
        assertTrue(hasCard("""At <time datetime="invalid">[Choose]($link)</time>."""))
        assertTrue(hasCard("""[<time datetime="2026-02-02T18:30:00Z">Later</time>]($link)"""))
        assertFalse(hasCard("| Plan |\n| --- |\n| [Choose]($link) |"))
        assertFalse(hasCard(optionsFixtureLink(thread = thread)))
    }

    private val thread = "b0000000-0000-4000-a000-000000000801"
    private val spec =
        """{"title":"Plan","options":[{"id":"one","label":"Brief","preview":"First preview"}],"actions":[{"type":"confirm","label":"Use brief"}]}"""

    @Test
    fun optionsReceiptsMatchWebAcrossReplayAndIdenticalCards() {
        val first = checkNotNull(parseOptionsFence("$spec\n", thread, "options-msg/0", 0))
        val second = checkNotNull(parseOptionsFence(spec, thread, "options-msg/0", 1))
        assertEquals("First preview", first.payload.options.single().preview)
        assertEquals("ed4b2e02-c794-330a-a197-1e544a8e2740", first.requestId)
        assertEquals("ad93b704-a78d-30b2-98f2-424743d5b1de", second.requestId)
        assertEquals(first, parseOptionsFence(spec, thread, "options-msg/0", 0))
    }

    @Test
    fun malformedAndModelSuppliedIdentityFieldsNeverProduceOptions() {
        for (input in
            listOf(
                spec.dropLast(1),
                spec.replace("confirm", "send"),
                """{"v":1,${spec.drop(1)}""",
                """{"threadId":"$thread",${spec.drop(1)}""",
                """{"requestId":"$thread",${spec.drop(1)}""",
            )) assertNull(parseOptionsFence(input, thread, "options-msg/0", 0))
    }
}
