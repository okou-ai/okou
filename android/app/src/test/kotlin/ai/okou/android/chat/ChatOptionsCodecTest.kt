package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal const val OptionsTestId = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"

internal fun optionsFixturePayload(
    title: String = "Choose outreach angle",
    note: String? = "Variables can be refined after confirming.",
    options: String =
        """
        [
          {"id":"direct","label":"Direct pitch","description":"Short value proposition for busy leads","preview":"Hi {{name}},\n\nWe can cut **onboarding time** by 40%.\n\n`{{kept_in_code}}`"},
          {"id":"warm","label":"Warm intro","description":"Opens with mutual context","preview":"Hi {{first_name}},\n\nSaw your note on {{topic}}."}
        ]
        """
            .trimIndent(),
    actions: String =
        """
        [
          {"type":"prefill","label":"Customize","text":"Tweak {{option}} to sound more casual"},
          {"type":"confirm","label":"Use this draft"}
        ]
        """
            .trimIndent(),
): String {
    val noteEntry =
        note?.let { ""","note":${kotlinx.serialization.json.JsonPrimitive(it)}""" }.orEmpty()
    return """{"v":1,"title":${kotlinx.serialization.json.JsonPrimitive(title)}$noteEntry,"options":$options,"actions":$actions}"""
}

internal fun optionsFixtureLink(
    payload: String = optionsFixturePayload(),
    requestId: String = OptionsTestId,
    thread: String = CHAT_PERSONAL,
): String =
    "/options/$requestId?payload=${payload.encodeUtf8().base64Url().trimEnd('=')}&threadId=$thread"

internal fun optionsFixtureRequest(
    payload: String = optionsFixturePayload(),
    requestId: String = OptionsTestId,
    thread: String = CHAT_PERSONAL,
): OptionsActionRequest =
    (classifyConversationActionUrl(
            optionsFixtureLink(payload, requestId, thread),
            ConversationActionContext(thread),
        )
            as ConversationActionBlock.Options)
        .request

class ChatOptionsCodecTest {
    private val context = ConversationActionContext(CHAT_PERSONAL)

    @Test
    fun trustedRelativeAndAbsoluteLinksDecodePayloadAndNormalizeIds() {
        val link = optionsFixtureLink(requestId = OptionsTestId.uppercase())
        val relative =
            classifyConversationActionUrl(link, context) as ConversationActionBlock.Options
        val absolute =
            classifyConversationActionUrl("https://app.okou.ai$link", context)
                as ConversationActionBlock.Options
        assertEquals(relative.request, absolute.request)
        assertEquals(OptionsTestId, relative.request.requestId)
        assertEquals(CHAT_PERSONAL.lowercase(), relative.request.threadId)
        assertEquals("Choose outreach angle", relative.request.payload.title)
        assertEquals("Variables can be refined after confirming.", relative.request.payload.note)
        assertEquals(2, relative.request.payload.options.size)
        assertEquals("direct", relative.request.payload.options[0].id)
        assertEquals("Use this draft", relative.request.payload.confirmAction.label)
        assertEquals("Customize", relative.request.payload.prefillAction?.label)
        assertNull(classifyConversationActionUrl("https://app.okou.ai.example.test$link", context))
    }

    @Test
    fun normalizesOptionalBlankNoteAndDescriptionToNullAndPreservesRawPreview() {
        val payload =
            """
            {
              "v": 1,
              "title": "  Review plan  ",
              "note": "   \t  ",
              "options": [
                {
                  "id": " opt-1 ",
                  "label": " Option 1 ",
                  "description": "  ",
                  "preview": "  Keep leading spaces\n\n确认内容 🚀  "
                }
              ],
              "actions": [{"type": "confirm", "label": " Confirm "}]
            }
            """
                .trimIndent()
        val request = optionsFixtureRequest(payload)
        assertEquals("Review plan", request.payload.title)
        assertNull(request.payload.note)
        val option = request.payload.options.single()
        assertEquals("opt-1", option.id)
        assertEquals("Option 1", option.label)
        assertNull(option.description)
        assertEquals("  Keep leading spaces\n\n确认内容 🚀  ", option.preview)
        assertEquals("Confirm", request.payload.confirmAction.label)
        assertNull(request.payload.prefillAction)
        assertEquals("OptionsActionRequest", request.toString())
        assertFalse(request.toString().contains("Review plan"))
    }

    @Test
    fun rejectsMalformedUrlsCrossThreadClaimsAndOverlongUrls() {
        val link = optionsFixtureLink()
        val encoded = link.substringAfter("payload=").substringBefore('&')
        val oversizedPreview = "a".repeat(3800)
        val oversizedPayload =
            """{"v":1,"title":"T","options":[{"id":"1","label":"L1","preview":"$oversizedPreview"},{"id":"2","label":"L2","preview":"$oversizedPreview"}],"actions":[{"type":"confirm","label":"Go"}]}"""
        val unavailableCases =
            listOf(
                "$link&threadId=$CHAT_PERSONAL",
                "$link&extra=1",
                "$link#hash",
                link.replace(OptionsTestId, "not-a-uuid"),
                link.replace(OptionsTestId, "$OptionsTestId/"),
                link.replace(encoded, "YR"), // non-canonical base64url
                link.replace(encoded, "_w"), // invalid UTF-8
                link.replace(encoded, "$encoded="), // padded base64url
                link.replace(encoded, "A".repeat(8192)),
                optionsFixtureLink(payload = oversizedPayload),
                optionsFixtureLink(thread = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"),
            )
        for (value in unavailableCases) {
            assertTrue(
                "Expected Unavailable for $value",
                classifyConversationActionUrl(value, context)
                    is ConversationActionBlock.Unavailable,
            )
        }
        assertNull(classifyConversationActionUrl(" $link", context))
        assertNull(classifyConversationActionUrl("https://user:pass@app.okou.ai$link", context))

        val validAbsolute = "https://app.okou.ai$link"
        val validUrl = validAbsolute.toHttpUrl()
        assertNull(parseOptionsRequest(" $validAbsolute", validUrl, CHAT_PERSONAL))
        assertNull(parseOptionsRequest("$validAbsolute\u0007", validUrl, CHAT_PERSONAL))
        assertNull(
            parseOptionsRequest(
                "https://user:pass@app.okou.ai$link",
                "https://user:pass@app.okou.ai$link".toHttpUrl(),
                CHAT_PERSONAL,
            ),
        )
    }

    @Test
    fun rejectsInvalidPayloadSchemasStrictKeysAndCollectionConstraints() {
        val sevenOptions =
            (1..7).joinToString(",", "[", "]") {
                """{"id":"o$it","label":"Option $it","preview":"Body $it"}"""
            }
        val invalidPayloads =
            listOf(
                """{"v":2,"title":"T","options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":"1","title":"T","options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":+1,"title":"T","options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":01,"title":"T","options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":1.,"title":"T","options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":1d,"title":"T","options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":1,"title":"T","extra":true,"options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":1,"title":"   ","options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":1,"title":"${"x".repeat(129)}","options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":1,"title":"T","note":null,"options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":1,"title":"T","note":"${"n".repeat(513)}","options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":1,"title":"T","options":[],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":1,"title":"T","options":$sevenOptions,"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":1,"title":"T","options":[{"id":"dup","label":"A","preview":"P"},{"id":"dup","label":"B","preview":"Q"}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":1,"title":"T","options":[{"id":"1","label":"A","description":null,"preview":"P"}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":1,"title":"T","options":[{"id":"1","label":"A","preview":"   "}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":1,"title":"T","options":[{"id":"1","label":"A","preview":"P","extra":1}],"actions":[{"type":"confirm","label":"Go"}]}""",
                """{"v":1,"title":"T","options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"prefill","label":"Edit","text":"Hi"}]}""",
                """{"v":1,"title":"T","options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"confirm","label":"Go"},{"type":"confirm","label":"Go2"}]}""",
                """{"v":1,"title":"T","options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"confirm","label":"Go"},{"type":"prefill","label":"Edit","text":"  "}]}""",
                """{"v":1,"title":"T","options":[{"id":"1","label":"A","preview":"P"}],"actions":[{"type":"confirm","label":"Go","extra":"x"}]}""",
                "{\"v\":1,\"title\":\"T\nline\",\"options\":[{\"id\":\"1\",\"label\":\"A\",\"preview\":\"P\"}],\"actions\":[{\"type\":\"confirm\",\"label\":\"Go\"}]}",
                "{\"v\":1,\"title\":\"T\u0007bell\",\"options\":[{\"id\":\"1\",\"label\":\"A\",\"preview\":\"P\"}],\"actions\":[{\"type\":\"confirm\",\"label\":\"Go\"}]}",
                "[".repeat(200) + "]".repeat(200),
                "{not-json",
            )
        for (payload in invalidPayloads) {
            assertTrue(
                "Expected Unavailable for payload: $payload",
                classifyConversationActionUrl(optionsFixtureLink(payload), context)
                    is ConversationActionBlock.Unavailable,
            )
        }
    }

    @Test
    fun formatsAndParsesSelectionMessageMatchingWireContract() {
        val formatted =
            formatChatOptionsSelectionMessage(
                requestId = OptionsTestId,
                title = "Choose   outreach\nangle",
                optionId = "direct",
                optionLabel = "Direct  pitch\tA",
            )
        assertEquals(
            "Selected \"Direct pitch A\" for \"Choose outreach angle\".\n\n```json\n{\"requestId\":\"$OptionsTestId\",\"optionId\":\"direct\",\"optionLabel\":\"Direct  pitch\\tA\"}\n```",
            formatted,
        )
        val parsed = parseChatOptionsSelectionMessage(formatted, OptionsTestId.uppercase())
        assertEquals(
            ChatOptionsSelection(OptionsTestId, "direct", "Direct  pitch\tA"),
            parsed,
        )
        assertNull(
            parseChatOptionsSelectionMessage(
                formatted,
                "dddddddd-dddd-4ddd-8ddd-dddddddddddd",
            ),
        )
        assertNull(
            parseChatOptionsSelectionMessage(
                "```json\n{\"requestId\":\"$OptionsTestId\",\"optionId\":\"direct\",\"optionLabel\":\"A\",\"extra\":1}\n```",
                OptionsTestId,
            ),
        )
        assertNull(
            parseChatOptionsSelectionMessage(
                "```json\n{\"requestId\":\"$OptionsTestId\",\"optionId\":\"direct\",\"optionLabel\":\"A\tB\"}\n```",
                OptionsTestId,
            ),
        )
    }

    @Test
    fun resolvesPrefillPlaceholderForAllOccurrences() {
        assertEquals(
            "Adjust Warm intro — keep Warm intro concise.",
            resolveChatOptionsPrefillText(
                "Adjust {{option}} — keep {{option}} concise.",
                "Warm intro",
            ),
        )
    }
}
