package ai.okou.android.chat

import ai.okou.android.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConversationUserTextTest {
    @Test
    fun typedWebAddressesLinkWithoutTheirSentencePunctuation() {
        assertEquals(listOf("https://example.org/a"), links("See https://example.org/a."))
        val expectedList = listOf("https://example.org/wiki/Okou_(cat)")
        assertEquals(expectedList, links("(https://example.org/wiki/Okou_(cat))"))
        val expected = listOf("https://example.org/a", "http://example.com")
        assertEquals(expected, links("看https://example.org/a，还有 http://example.com！"))
        val expectedValue = listOf("www.example.org", "https://example.com")
        assertEquals(expectedValue, links("Visit www.example.org or <https://example.com>."))
    }

    @Test
    fun literalRangesKeepTheirOriginalLabelsAndTapTargets() {
        val bare = "https://example.org/docs/page0?lang=en"
        val angle = "https://example.org/guide#help"
        val relative = "/chats/$CHAT_PERSONAL#event-reply"
        val text = "看$bare，<$angle>。 $relative！"
        val urls = userMessageUrls(text, "body", ConversationActionContext(CHAT_PERSONAL))

        assertEquals(listOf(bare, angle, relative), urls.map { text.substring(it.start, it.end) })
        assertEquals(
            listOf(
                ConversationLink.Web(bare.toHttpUrl()),
                ConversationLink.Web(angle.toHttpUrl()),
                ConversationLink.Chat(CHAT_PERSONAL, MessageLinkAnchor("reply", isRun = false)),
            ),
            urls.map { it.link },
        )
    }

    @Test
    fun normalizedPathsAndExternalOriginsCannotPromoteUserLinksToChatJumps() {
        val traversed = "https://app.okou.ai/old/%2e./chats/$CHAT_PERSONAL"
        val external = "https://example.org/chats/$CHAT_PERSONAL"
        val text = "$traversed $external /chats/old/../$CHAT_PERSONAL"
        val urls = userMessageUrls(text, "body", ConversationActionContext(CHAT_PERSONAL))
        assertEquals(
            listOf(
                ConversationLink.Web(traversed.toHttpUrl(), hasParentTraversal = true),
                ConversationLink.Web(external.toHttpUrl()),
            ),
            urls.map { it.link },
        )
    }

    @Test
    fun builtInActionsTakePriorityAndUnavailableActionsStayPlain() {
        val host =
            object : ConversationExternalActions {
                override val cacheKey = Unit

                override fun classifyUrl(
                    destination: PlatformUrlCandidate,
                    context: ConversationActionContext,
                ) =
                    destination.trustedUrl?.let {
                        ConversationActionBlock.Unavailable(destination.value)
                    }

                @Composable
                override fun Card(
                    action: ConversationActionBlock.External,
                    messageBlock: String,
                    focusPrefix: String,
                    links: ConversationLinkActions?,
                    modifier: Modifier,
                    inlineText: @Composable () -> Unit,
                ) = Unit
            }
        val options = optionsFixtureLink()
        val wrongThread = optionsFixtureLink(thread = CHAT_IN_PROJECT)
        val external = "https://example.org/browser/actions/invalid"
        val text = "$options $wrongThread /browser/actions/invalid $external"
        val urls = userMessageUrls(text, "body", ConversationActionContext(CHAT_PERSONAL), host)
        assertEquals(listOf(options, external), urls.map { text.substring(it.start, it.end) })
    }

    @Test
    fun incompleteAndUnsupportedAddressesStayPlain() {
        for (text in
            listOf(
                "example.org",
                "javascript:alert(1)",
                "xhttps://example.org",
                "https://",
            )) assertEquals(text, emptyList<String>(), links(text))
    }

    @Test
    fun onlyBoundReferencesWithAnAvailableHostOpen() {
        val opened = mutableListOf<ConversationLink>()
        val host =
            UserMessageActions(
                ConversationActionContext(CHAT_PERSONAL),
                testLinkActions { link, _ -> opened += link },
                artifacts = null,
            ) {
                true
            }
        fun open(item: HistoryInlineReference) = host.open(UserMessageLink.Reference("item", item))
        open(HistoryInlineReference.Chat(CHAT_PERSONAL))
        open(HistoryInlineReference.Project(CHAT_PROJECT))
        open(HistoryInlineReference.Artifact(CHAT_PERSONAL))
        assertEquals(2, opened.size)
        assertEquals(ConversationLink.Chat(CHAT_PERSONAL, null), opened[0])
        assertEquals("/projects/$CHAT_PROJECT", (opened[1] as ConversationLink.Web).url.encodedPath)
    }

    private fun links(text: String): List<String> =
        userMessageUrls(text, "body", ConversationActionContext(CHAT_PERSONAL)).map {
            text.substring(it.start, it.end)
        }
}
