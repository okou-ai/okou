package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

internal const val ElicitationTestId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
internal const val ElicitationFixtureFields =
    """
    "choice":{"type":"string","title":"Access","oneOf":[{"const":"once","title":"Allow once"}]},
    "tags":{"type":"array","items":{"anyOf":[{"const":"work","title":"Work"},{"const":"home","title":"Home"}]}},
    "include":{"type":"boolean"},
    "limit":{"type":"integer","minimum":0,"maximum":10},
    "reference":{"type":"string","format":"uri"},
    "when":{"type":"string","format":"date-time"}
"""

internal fun elicitationFixtureLink(
    fields: String = "",
    required: String = "",
    thread: String = CHAT_PERSONAL,
): String {
    val payload =
        """{"v":1,"source":"Example tool","title":"Review  request","message":"確認してください 🔎","requestedSchema":{"type":"object","properties":{$fields},"required":[$required]}}"""
    return elicitationLink(payload, thread)
}

private fun elicitationLink(payload: String, thread: String = CHAT_PERSONAL) =
    "/elicitation/$ElicitationTestId?payload=${payload.encodeUtf8().base64Url().trimEnd('=')}&threadId=$thread"

internal fun elicitationFixtureRequest(fields: String = "", required: String = "") =
    (classifyConversationActionUrl(
            elicitationFixtureLink(fields, required),
            ConversationActionContext(CHAT_PERSONAL),
        )
            as ConversationActionBlock.Elicitation)
        .request

internal fun memberConfirmationFixtureLink(
    payload: String =
        """{"v":1,"confirmation":"member","source":"Spoofed source","title":"Spoofed title","message":"Spoofed message","requestedSchema":{"type":"object","properties":{}}}""",
    thread: String = CHAT_PERSONAL,
): String = elicitationLink(payload, thread)

internal fun memberConfirmationFixtureRequest(
    payload: String =
        """{"v":1,"confirmation":"member","source":"Spoofed source","title":"Spoofed title","message":"Spoofed message","requestedSchema":{"type":"object","properties":{}}}""",
    thread: String = CHAT_PERSONAL,
): ElicitationActionRequest =
    (classifyConversationActionUrl(
            memberConfirmationFixtureLink(payload, thread),
            ConversationActionContext(thread),
        )
            as ConversationActionBlock.Elicitation)
        .request

class McpElicitationCodecTest {
    @Test
    fun trustedLinksDecodeUnicodeAndKeepOrderedWireKeys() {
        val link =
            elicitationFixtureLink(
                ElicitationFixtureFields +
                    """, " label ":{"type":"string"},"7":{"type":"boolean"}""",
                """"choice"," label """",
            )
        val context = ConversationActionContext(CHAT_PERSONAL)
        val relative =
            classifyConversationActionUrl(link, context) as ConversationActionBlock.Elicitation
        val absolute =
            classifyConversationActionUrl("https://app.okou.ai$link", context)
                as ConversationActionBlock.Elicitation
        assertEquals(relative.request, absolute.request)
        assertEquals("確認してください 🔎", relative.request.payload.message)
        assertEquals(
            listOf("7", "choice", "tags", "include", "limit", "reference", "when", " label "),
            relative.request.payload.schema.fields.keys.toList(),
        )
        assertEquals(setOf("choice", " label "), relative.request.payload.schema.required)
        assertNull(classifyConversationActionUrl("https://app.okou.ai.example.test$link", context))
    }

    @Test
    fun memberConfirmationClassifiesAsNativeElicitationOnlyInItsOwnThread() {
        val linkA =
            elicitationLink(
                """{"v":1,"confirmation":"member","message":"Review","requestedSchema":{"type":"object","properties":{}}}""",
            )
        val linkB =
            elicitationLink(
                """{"v":1,"confirmation":"member","title":"Different","message":"Other","requestedSchema":{"type":"object","properties":{}}}""",
            )
        val url = "https://app.okou.ai$linkA"
        val context = ConversationActionContext(CHAT_PERSONAL)
        val relative =
            classifyConversationActionUrl(linkA, context) as ConversationActionBlock.Elicitation
        val absolute =
            classifyConversationActionUrl(url, context) as ConversationActionBlock.Elicitation
        val duplicate =
            classifyConversationActionUrl(linkB, context) as ConversationActionBlock.Elicitation
        assertEquals(relative.request, absolute.request)
        assertTrue(relative.request.payload.requiresMemberConfirmation)
        assertEquals(relative.request.resourceKey, duplicate.request.resourceKey)
        assertNotEquals(
            elicitationFixtureRequest().resourceKey,
            relative.request.resourceKey,
        )
        assertTrue(
            classifyConversationActionUrl(linkA, ConversationActionContext(ElicitationTestId))
                is ConversationActionBlock.Unavailable,
        )
    }

    @Test
    fun parseMemberConfirmationPayloadAcceptsToolContextAndRejectsConfirmationFlag() {
        val raw =
            Json.parseToJsonElement(
                    """
                    {
                      "v": 1,
                      "source": "google-drive",
                      "title": "Share file?",
                      "toolContext": "  google-drive · share · user@example.com  ",
                      "message": "Share launch plan with team@example.com?",
                      "requestedSchema": {
                        "type": "object",
                        "properties": {
                          "approval_choice": {
                            "type": "string",
                            "title": "File access",
                            "enum": ["ALLOW_ONCE", "DENY_ONCE"],
                            "enumNames": ["Allow once", "Don't allow"]
                          }
                        },
                        "required": ["approval_choice"]
                      }
                    }
                    """
                        .trimIndent(),
                )
                .jsonObject
        val parsed = parseMemberConfirmationPayload(raw)
        assertTrue(parsed.requiresMemberConfirmation)
        assertEquals("google-drive", parsed.source)
        assertEquals("Share file?", parsed.title)
        assertEquals("google-drive · share · user@example.com", parsed.toolContext)
        assertEquals("Share launch plan with team@example.com?", parsed.message)
        assertEquals(setOf("approval_choice"), parsed.schema.required)

        val blankContext =
            Json.parseToJsonElement(
                    """{"v":1,"toolContext":"   ","message":"Confirm","requestedSchema":{"type":"object","properties":{}}}""",
                )
                .jsonObject
        assertNull(parseMemberConfirmationPayload(blankContext).toolContext)

        val withConfirmation =
            Json.parseToJsonElement(
                    """{"v":1,"confirmation":"member","message":"Confirm","requestedSchema":{"type":"object","properties":{}}}""",
                )
                .jsonObject
        assertThrows(IllegalArgumentException::class.java) {
            parseMemberConfirmationPayload(withConfirmation)
        }
    }

    @Test
    fun rejectsMalformedClaimsAndNoncanonicalPayloads() {
        val link = elicitationFixtureLink()
        val context = ConversationActionContext(CHAT_PERSONAL)
        val encoded = link.substringAfter("payload=").substringBefore('&')
        for (value in
            listOf(
                "$link&threadId=$CHAT_PERSONAL",
                "$link#fragment",
                "$link&other=1",
                link.replace(ElicitationTestId, "message"),
                link.replace(encoded, "YR"), // Decodes to the same byte as canonical "YQ".
                link.replace(encoded, "_w"), // Canonical Base64URL, malformed UTF-8.
                link.replace(encoded, "$encoded="),
                link.replace(encoded, "A".repeat(8192)),
                elicitationFixtureLink(thread = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"),
            )) {
            assertTrue(
                classifyConversationActionUrl(value, context)
                    is ConversationActionBlock.Unavailable,
            )
        }
    }

    @Test
    fun validatesSchemaBoundsAndDisallowsUnknownOrReservedProperties() {
        val context = ConversationActionContext(CHAT_PERSONAL)
        for (invalid in
            listOf(
                """"__proto__":{"type":"string"}""",
                """"a":{"type":"boolean","default":null}""",
                """"a":{"type":"object","properties":{}}""",
                """"a":{"type":"string","format":"password"}""",
                """"a":{"type":"string","pattern":"x"}""",
                """"a":{"type":"integer","default":1.2}""",
                """"a":{"type":"number","minimum":9,"maximum":6}""",
                """"a":{"type":"number","maximum":1e999}""",
                """"a":{"type":"string","enum":["x","x"]}""",
                """"a":{"type":"string","enum":["x"],"enumNames":["One","Two"]}""",
                """"a":{"type":"string","enum":["x"],"default":"y"}""",
                """"a":{"type":"array","items":{"enum":["x"]}}""",
                """"a":{"type":"array","items":{"type":"string","enum":["x"]},"default":["x","x"]}""",
            )) {
            val result = classifyConversationActionUrl(elicitationFixtureLink(invalid), context)
            assertTrue(invalid, result is ConversationActionBlock.Unavailable)
        }
        val missing = elicitationFixtureLink(""" "visible":{"type":"boolean"} """, """"unknown"""")
        assertTrue(
            classifyConversationActionUrl(missing, context) is ConversationActionBlock.Unavailable,
        )
        val tooDeep = elicitationLink("[".repeat(2500) + "]".repeat(2500))
        assertTrue(
            classifyConversationActionUrl(tooDeep, context) is ConversationActionBlock.Unavailable,
        )
        assertTrue(
            classifyConversationActionUrl(elicitationLink("{not-json"), context)
                is ConversationActionBlock.Unavailable,
        )
    }
}
