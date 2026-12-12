package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.CHAT_IN_PROJECT
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConversationLinksTest {
    @Test
    fun canonicalConversationUrlsKeepTheirReadingTarget() {
        assertEquals(
            ConversationLink.Chat(CHAT_IN_PROJECT, MessageLinkAnchor("event+target", false)),
            conversationLink("/chats/$CHAT_IN_PROJECT?from=chat#event-event%2Btarget"),
        )
        assertEquals(
            ConversationLink.Chat(CHAT_IN_PROJECT, MessageLinkAnchor("run-id", true)),
            conversationLink("https://app.okou.ai/chats/$CHAT_IN_PROJECT/#run-run-id"),
        )
        assertEquals(
            ConversationLink.Chat(
                "abcdef01-2345-4abc-8def-abcdef012345",
                MessageLinkAnchor("MixedCase", false),
            ),
            conversationLink(
                "https://app.okou.ai/chats/ABCDEF01-2345-4ABC-8DEF-ABCDEF012345/#event-MixedCase",
            ),
        )
    }

    @Test
    fun onlyTrustedExactRoutesOpenInsideTheApp() {
        for (value in
            listOf(
                "https://app.okou.ai.example.org/chats/$CHAT_IN_PROJECT",
                "http://app.okou.ai/chats/$CHAT_IN_PROJECT",
                "https://app.okou.ai:8443/chats/$CHAT_IN_PROJECT",
                "https://app.okou.ai/chats/$CHAT_IN_PROJECT/settings",
            )) {
            assertEquals(ConversationLink.Web(value.toHttpUrl()), conversationLink(value))
        }
        for (value in
            listOf(
                "https://app.okou.ai/attachments/../chats/$CHAT_IN_PROJECT",
                "https://app.okou.ai/attachments/%2E./chats/$CHAT_IN_PROJECT",
                "https://app.okou.ai/parent/../artifacts/j0cekeay38.png",
                "https://app.okou.ai/parent/%2e%2E/api/web/file-url?file_id=file-1",
            )) {
            assertEquals(
                ConversationLink.Web(value.toHttpUrl(), hasParentTraversal = true),
                conversationLink(value),
            )
        }
        for (value in
            listOf(
                "//app.okou.ai/chats/$CHAT_IN_PROJECT",
                "https://user@app.okou.ai/chats/$CHAT_IN_PROJECT",
                "https://@app.okou.ai/chats/$CHAT_IN_PROJECT",
                "file:///sdcard/report.html",
                "intent://app.okou.ai",
                "https:app.okou.ai",
                "https://app.okou.ai/chats/invalid path",
                "https://app.okou.ai\\chats/$CHAT_IN_PROJECT",
            )) {
            assertNull(value, conversationLink(value))
        }
    }

    @Test
    fun previewPlatformChatLinksAndTrustedRelativeActionRoutesResolveCleanly() {
        for (origin in listOf("https://www.okou.ai", "https://pr-42-platform.vm6.ai")) {
            assertEquals(
                ConversationLink.Chat(CHAT_IN_PROJECT, null),
                conversationLink(
                    "$origin/chats/$CHAT_IN_PROJECT",
                    "https://app.okou.ai",
                    "https://api.okou.ai",
                ),
            )
        }
        val external = "https://example.org/a/../file?to=user@example.org#part"
        assertEquals(
            ConversationLink.Web(external.toHttpUrl(), hasParentTraversal = true),
            conversationLink(external),
        )
        assertEquals(
            ConversationLink.Chat(CHAT_IN_PROJECT, MessageLinkAnchor("run-1", true)),
            conversationLink("https://pr-42-app.vm7.ai/chats/$CHAT_IN_PROJECT#run-run-1"),
        )
        assertEquals(
            ConversationLink.Web("${BuildConfig.WEB_ORIGIN}/connectors/github/connect".toHttpUrl()),
            conversationLink("/connectors/github/connect"),
        )
        assertEquals(
            ConversationLink.Web(
                "${BuildConfig.WEB_ORIGIN}/?settings=billing&billingView=plans".toHttpUrl(),
            ),
            conversationLink("/?settings=billing&billingView=plans"),
        )
        assertEquals(
            ConversationLink.Web(
                "${BuildConfig.WEB_ORIGIN}/ssh/authorize/75000000-0000-4000-8000-000000000001"
                    .toHttpUrl(),
            ),
            conversationLink("/ssh/authorize/75000000-0000-4000-8000-000000000001"),
        )
        assertEquals(
            ConversationLink.Web(
                "${BuildConfig.WEB_ORIGIN}/vnc/authorize/75000000-0000-4000-8000-000000000002"
                    .toHttpUrl(),
            ),
            conversationLink("/vnc/authorize/75000000-0000-4000-8000-000000000002"),
        )
        assertNull(conversationLink("/etc/passwd"))
        assertNull(conversationLink("/connectors/../etc/passwd"))
        assertNull(conversationLink("/connectors/%2e%2E/etc/passwd"))
        assertNull(conversationLink("/artifacts/.%2e/j0cekeay38.png"))
    }

    @Test
    fun historicalShellRequestsStayUnavailableOnlyOnTrustedOrigins() {
        val path = "/computer-use/shell/authorize/75000000-0000-4000-8000-000000000001"
        val callback = "?threadId=$CHAT_IN_PROJECT&callbackPrompt=Resume+%2B+check"
        val context = ConversationActionContext(CHAT_IN_PROJECT)
        for (value in
            listOf(
                path,
                "https://app.okou.ai$path$callback",
                "https://pr-42-app.vm7.ai$path/$callback",
                "$path?callbackPrompt=Continue",
            )) {
            assertEquals(
                ConversationActionBlock.Unavailable(value, retiredShell = true),
                classifyConversationActionUrl(value, context),
            )
            assertNull(value, conversationLink(value))
        }
        val external = "https://app.okou.ai.example.org$path$callback"
        assertNull(classifyConversationActionUrl(external, context))
        assertEquals(ConversationLink.Web(external.toHttpUrl()), conversationLink(external))
    }

    @Test
    fun remoteDeviceApprovalChatUrlDoesNotMisrouteAsPlainChatJump() {
        val query =
            "remoteDeviceApproval=11111111-1111-4111-8111-111111111111&actionId=22222222-2222-4222-8222-222222222222&reason=SSH"
        for (slash in listOf("", "/")) {
            val approval = "/chats/$CHAT_IN_PROJECT$slash?$query"
            assertEquals(
                ConversationLink.Web("${BuildConfig.WEB_ORIGIN}$approval".toHttpUrl()),
                conversationLink(approval),
            )
        }
        assertNull(
            ChatResourceOrigin.External("slack", "/connectors/github/connect", null).sourceLink(),
        )
        assertNull(
            ChatResourceOrigin.External("slack", "/artifacts/artifacts2.md", null).sourceLink(),
        )
        assertEquals(
            ConversationLink.Web("https://slack.com/archives/C1/p1".toHttpUrl()),
            ChatResourceOrigin.External("slack", "https://slack.com/archives/C1/p1", null)
                .sourceLink(),
        )
    }
}
