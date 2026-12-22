package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant1
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant7
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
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
    payload: String = """{"v":1,"confirmation":"member"}""",
    thread: String = CHAT_PERSONAL,
): String = elicitationLink(payload, thread)

internal fun memberConfirmationFixtureRequest(
    payload: String = """{"v":1,"confirmation":"member"}""",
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
        val linkA = memberConfirmationFixtureLink()
        val linkB = elicitationLink("""{"confirmation":"member","v":1}""")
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
        val grant =
            memberConfirmationFixtureRequest(
                """{"v":1,"confirmation":"member","grant":{"slug":"gmail","toolName":"create_label"}}""",
            )
        assertEquals("create_label", grant.payload.grant?.toolName)
        assertNotEquals(relative.request.resourceKey, grant.resourceKey)
        for (invalid in
            listOf(
                """{"v":1,"confirmation":"member","message":"Spoofed","requestedSchema":{"type":"object","properties":{}}}""",
                """{"v":1,"confirmation":"member","grant":{"slug":"gmail","toolName":"bad name"}}""",
            )) {
            assertTrue(
                classifyConversationActionUrl(elicitationLink(invalid), context)
                    is ConversationActionBlock.Unavailable,
            )
        }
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

    @Test
    fun validatesAllSupportedKindsAndProducesWebResponse() {
        val request = elicitationFixtureRequest(ElicitationFixtureFields, """"choice","include"""")
        val schema = request.payload.schema
        val draft =
            initialElicitationDraft(schema) +
                json(
                    """{"choice":"once","tags":["home","work"],"limit":"1e1","reference":"urn:isbn:9780140327243","when":"2026-12-07T12:00:00+08:00"}""",
                )
        val result = validateElicitationDraft(schema, draft)
        assertTrue(result.issues.isEmpty())
        assertEquals(
            """{"choice":"once","tags":["home","work"],"include":false,"limit":10,"reference":"urn:isbn:9780140327243","when":"2026-12-07T12:00:00+08:00"}""",
            result.content.toString(),
        )
        val wire =
            formatElicitationIntentMessage(request, ElicitationResponse.Accept(result.content))
        assertTrue(
            wire.startsWith(
                "Submitted response for \"Review request\": Access: Allow once; tags: Home, Work; include: false; limit: 10",
            ),
        )
        assertEquals(
            json(
                """{"elicitationId":"$ElicitationTestId","action":"accept","content":${result.content}}""",
            ),
            json(wire.lines()[3]),
        )
        val decline = formatElicitationIntentMessage(request, ElicitationResponse.Decline)
        assertTrue(decline.startsWith("Declined \"Review request\"."))
        assertEquals(
            json("""{"elicitationId":"$ElicitationTestId","action":"decline"}"""),
            json(decline.lines()[3]),
        )
    }

    @Test
    fun preservesExplicitFalseAndOmitsUnsetOptionalControls() {
        val request = elicitationFixtureRequest(ElicitationFixtureFields)
        val schema = request.payload.schema
        assertEquals(
            JsonObject(emptyMap()),
            validateElicitationDraft(schema, initialElicitationDraft(schema)).content,
        )
        val answered =
            validateElicitationDraft(
                schema,
                json("""{"include":false,"limit":" ","reference":""}"""),
            )
        assertEquals(json("""{"include":false}"""), answered.content)
    }

    @Test
    fun rejectsInvalidValuesWithFieldSpecificErrors() {
        val request = elicitationFixtureRequest(ElicitationFixtureFields, """"choice","tags"""")
        val cases =
            listOf(
                Triple("""{"choice":"none"}""", "choice", ElicitationIssueCode.InvalidOption),
                Triple(
                    """{"tags":["work","work"]}""",
                    "tags",
                    ElicitationIssueCode.DuplicateOptions,
                ),
                Triple("""{"tags":[]}""", "tags", ElicitationIssueCode.SelectAtLeastOne),
                Triple("""{"include":"false"}""", "include", ElicitationIssueCode.InvalidBoolean),
                Triple("""{"limit":"abc"}""", "limit", ElicitationIssueCode.InvalidNumber),
                Triple("""{"limit":"1.25"}""", "limit", ElicitationIssueCode.InvalidInteger),
                Triple("""{"limit":"-1"}""", "limit", ElicitationIssueCode.NumberTooSmall),
                Triple("""{"limit":"11"}""", "limit", ElicitationIssueCode.NumberTooLarge),
                Triple(
                    """{"reference":"/not-absolute"}""",
                    "reference",
                    ElicitationIssueCode.InvalidFormat,
                ),
                Triple(
                    """{"reference":"https://999.999.999.999/"}""",
                    "reference",
                    ElicitationIssueCode.InvalidFormat,
                ),
                Triple(
                    """{"when":"2026-01-01T12:00Z"}""",
                    "when",
                    ElicitationIssueCode.InvalidFormat,
                ),
                Triple(
                    """{"when":"2026-02-29T12:00:00Z"}""",
                    "when",
                    ElicitationIssueCode.InvalidFormat,
                ),
            )
        for ((input, key, expected) in cases) {
            val result = validateElicitationDraft(request.payload.schema, json(input))
            assertEquals(input, expected, result.issues[key]?.code)
        }
    }

    @Test
    fun stringBoundsCountCodePointsAndKeepUserWhitespace() {
        val schema =
            elicitationFixtureRequest(
                    """" label ":{"type":"string","minLength":1,"maxLength":1},"required":{"type":"string"}""",
                    """" label ","required"""",
                )
                .payload
                .schema
        val accepted =
            validateElicitationDraft(schema, json("""{" label ":"😀","required":" one "}"""))
        assertTrue(accepted.issues.isEmpty())
        assertEquals(JsonPrimitive(" one "), accepted.content["required"])
        val invalid =
            validateElicitationDraft(schema, json("""{" label ":"😀😀","required":"  "}"""))
        assertEquals(ElicitationIssueCode.StringTooLong, invalid.issues[" label "]?.code)
        assertEquals(ElicitationIssueCode.Required, invalid.issues["required"]?.code)
    }

    @Test
    fun pickerCompositionUsesTheSelectedDateAndTimeForTheOffset() {
        val zone = TimeZone.getTimeZone("America/New_York")
        val today = "2026-12-10"
        val winter = composeElicitationDateTime("", null, "09:30:00", today, zone)
        assertEquals("2026-12-10T09:30:00-05:00", winter)
        assertEquals(
            "2026-07-11T09:30:00-04:00",
            composeElicitationDateTime(winter, "2026-07-11", null, today, zone),
        )
        val transition = composeElicitationDateTime("", "2026-03-08", "01:30:00", today, zone)
        assertEquals("2026-03-08T01:30:00-05:00", transition)
        assertEquals(
            "2026-03-08T03:30:00-04:00",
            composeElicitationDateTime(transition, null, "03:30:00", today, zone),
        )
        assertEquals(
            "2026-03-08T03:30:00.25-04:00",
            composeElicitationDateTime(transition, null, "02:30:00.25", today, zone),
        )
    }

    @Test
    fun numberSerializationMatchesWebExponentAndIntegerFormatting() {
        val inputs =
            mapOf(
                "-0" to -0.0,
                "0.000001" to 1e-6,
                "1e-7" to 1e-7,
                "1e+23" to 1e23,
                "100000000000000000000" to 1e20,
                "5e-324" to Double.MIN_VALUE,
            )
        for ((expected, value) in inputs) {
            assertEquals(if (expected == "-0") "0" else expected, formatElicitationNumber(value))
        }
    }

    @Test
    fun validatesEmailDateAndCollectionBounds() {
        val schema =
            elicitationFixtureRequest(
                    """
                    "email":{"type":"string","format":"email"},
                    "day":{"type":"string","format":"date"},
                    "code":{"type":"string","minLength":3,"maxLength":6},
                    "tags":{"type":"array","minItems":2,"maxItems":3,"items":{"type":"string","enum":["a","b","c","d"]}}
                    """
                        .trimIndent(),
                    """"email","code"""",
                )
                .payload
                .schema
        val valid =
            validateElicitationDraft(
                schema,
                json("""{"email":"user@example.com","day":"2024-02-29","code":"OKOU","tags":[]}"""),
            )
        assertTrue(valid.issues.isEmpty())
        assertEquals(
            json("""{"email":"user@example.com","day":"2024-02-29","code":"OKOU"}"""),
            valid.content,
        )
        val invalid =
            validateElicitationDraft(
                schema,
                json(
                    """{"email":"user'@example.com","day":"2026-02-29","code":"OK","tags":["a"]}""",
                ),
            )
        assertEquals(ElicitationIssueCode.InvalidFormat, invalid.issues["email"]?.code)
        assertEquals(ElicitationStringFormat.Email, invalid.issues["email"]?.format)
        assertEquals(ElicitationIssueCode.InvalidFormat, invalid.issues["day"]?.code)
        assertEquals(ElicitationStringFormat.Date, invalid.issues["day"]?.format)
        assertEquals(ElicitationIssueCode.StringTooShort, invalid.issues["code"]?.code)
        assertEquals("3", invalid.issues["code"]?.limit)
        assertEquals(ElicitationIssueCode.TooFewOptions, invalid.issues["tags"]?.code)
        assertEquals("2", invalid.issues["tags"]?.limit)
        val tooMany =
            validateElicitationDraft(
                schema,
                json("""{"email":"a@b.co","code":"OKOU","tags":["a","b","c","d"]}"""),
            )
        assertEquals(ElicitationIssueCode.TooManyOptions, tooMany.issues["tags"]?.code)
        assertEquals("3", tooMany.issues["tags"]?.limit)
    }

    @Test
    fun formatsSingleFieldDefaultSubjectAndEscapesFencedContent() {
        val request =
            requestFromPayload(
                """{"v":1,"message":"Provide code","requestedSchema":{"type":"object","properties":{"snippet":{"type":"string","title":"Code\nsnippet"}}}}""",
            )
        val wire =
            formatElicitationIntentMessage(
                request,
                ElicitationResponse.Accept(json("""{"snippet":"line1\n```js\nalert(1)\n```"}""")),
            )
        assertTrue(
            wire.startsWith(
                """Submitted response for "form request": line1 ```js alert(1) ```.""",
            ),
        )
        assertEquals(
            json(
                """{"elicitationId":"$ElicitationTestId","action":"accept","content":{"snippet":"line1\n```js\nalert(1)\n```"}}""",
            ),
            json(wire.lines()[3]),
        )
    }

    @Test
    fun validatesFileUriAuthoritiesLocaleIndependently() {
        val schema =
            elicitationFixtureRequest(""""reference":{"type":"string","format":"uri"}""")
                .payload
                .schema
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            for (valid in listOf("file://", "file:///tmp/report", "file://[::1]/tmp/report")) {
                val result =
                    validateElicitationDraft(schema, mapOf("reference" to JsonPrimitive(valid)))
                assertTrue(valid, result.issues.isEmpty())
            }
            for (invalid in
                listOf(
                    "FILE://user:pass@host/path",
                    "file://host:80/path",
                    "file://[::1]:80/path",
                    "file://example.123/path",
                )) {
                val result =
                    validateElicitationDraft(schema, mapOf("reference" to JsonPrimitive(invalid)))
                assertEquals(
                    invalid,
                    ElicitationIssueCode.InvalidFormat,
                    result.issues["reference"]?.code,
                )
            }
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun isChatQuestionMatchesWebEligibilityAcrossWorkspaceAndMemberForms() {
        val ordinary =
            elicitationFixtureRequest(
                """"env":{"type":"string","title":"Environment","enum":["dev","prod"]}""",
                """"env"""",
            )
        assertTrue(ordinary.payload.isChatQuestion)

        val fieldless = elicitationFixtureRequest()
        assertFalse(fieldless.payload.isChatQuestion)

        val member = memberConfirmationFixtureRequest()
        assertFalse(member.payload.isChatQuestion)

        val gmailApproval =
            requestFromPayload(
                """{"v":1,"source":"gmail","message":"Send email?","requestedSchema":{"type":"object","properties":{"approval_choice":{"type":"string","enum":["ALLOW_ONCE","DENY_ONCE"]}},"required":["approval_choice"]}}""",
            )
        assertFalse(gmailApproval.payload.isChatQuestion)

        val driveDecision =
            requestFromPayload(
                """{"v":1,"source":"google-drive","message":"Share file?","requestedSchema":{"type":"object","properties":{"decision":{"type":"string","enum":["allow","deny"]}},"required":["decision"]}}""",
            )
        assertFalse(driveDecision.payload.isChatQuestion)

        val driveQuestion =
            requestFromPayload(
                """{"v":1,"source":"google-drive","message":"Pick folder","requestedSchema":{"type":"object","properties":{"folder":{"type":"string","title":"Folder"}},"required":["folder"]}}""",
            )
        assertTrue(driveQuestion.payload.isChatQuestion)
    }

    @Test
    fun buildDocumentEncodesAcceptWithLocalizedLabelsChoicesNumbersAndSkippedOptional() {
        val request =
            elicitationFixtureRequest(
                """"choice":{"type":"string","title":"Priority","oneOf":[{"const":"high","title":"High priority"},{"const":"low","title":"Low priority"}]},""" +
                    """"tags":{"type":"array","title":"Tags","items":{"type":"string","anyOf":[{"const":"ops","title":"Operations"},{"const":"dev","title":"Engineering"}]}},""" +
                    """"confirm":{"type":"boolean","title":"Notify team"},""" +
                    """"count":{"type":"integer","title":"Copies"},""" +
                    """"notes":{"type":"string","title":"Notes"}""",
                """"choice","confirm"""",
            )
        val content =
            JsonObject(
                mapOf(
                    "choice" to JsonPrimitive("high"),
                    "tags" to JsonArray(listOf(JsonPrimitive("ops"), JsonPrimitive("dev"))),
                    "confirm" to JsonPrimitive(true),
                    "count" to Json.parseToJsonElement("3"),
                ),
            )
        val labels = ChatQuestionAnswerLabels(yes = "是", no = "否", skipped = "已跳过")
        val document =
            checkNotNull(
                buildChatQuestionAnswerDocument(
                    request,
                    ElicitationResponse.Accept(content),
                    labels,
                ),
            )
        assertEquals(2, document.parts.size)
        val additional = document.parts[0] as SendRequestVariant1UserMessagePartsItemVariant7
        val text = document.parts[1] as SendRequestVariant1UserMessagePartsItemVariant1
        assertTrue(additional.text.startsWith(QuestionAnswerContextPrefix))
        val envelope = json(additional.text.removePrefix(QuestionAnswerContextPrefix))
        assertEquals("ai_question_answer", envelope["type"]?.jsonPrimitive?.content)
        assertEquals(ElicitationTestId, envelope["elicitationId"]?.jsonPrimitive?.content)
        assertEquals("accept", envelope["action"]?.jsonPrimitive?.content)
        assertEquals(content, envelope["content"])
        assertEquals(5, envelope["items"]?.jsonArray?.size)

        val expectedText =
            listOf(
                    "Priority\nHigh priority",
                    "Tags\nOperations\nEngineering",
                    "Notify team\n是",
                    "Copies\n3",
                    "Notes\n已跳过",
                )
                .joinToString("\n\n")
        assertEquals(expectedText, text.text)

        // Round-trip through decoder matches Web readQuestionAnswer exactly.
        val decoded =
            checkNotNull(
                readChatQuestionAnswer(
                    JsonObject(
                        mapOf(
                            "type" to JsonPrimitive("additional_info"),
                            "text" to JsonPrimitive(additional.text),
                        ),
                    ),
                    text.text,
                ),
            )
        assertEquals(ElicitationTestId, decoded.elicitationId)
        assertEquals(
            listOf(
                HistoryQuestionAnswerItem("choice", "Priority", listOf("High priority")),
                HistoryQuestionAnswerItem("tags", "Tags", listOf("Operations", "Engineering")),
                HistoryQuestionAnswerItem("confirm", "Notify team", listOf("是")),
                HistoryQuestionAnswerItem("count", "Copies", listOf("3")),
                HistoryQuestionAnswerItem("notes", "Notes", listOf("已跳过")),
            ),
            decoded.items,
        )
    }

    @Test
    fun buildDocumentHandlesDeclineAndOmitsCancelOrNonQuestionForms() {
        val request =
            elicitationFixtureRequest(
                """"confirm":{"type":"boolean","title":"Proceed"},""" +
                    """"region":{"type":"string","enum":["us","eu"]}""",
                """"confirm"""",
            )
        val declined =
            checkNotNull(
                buildChatQuestionAnswerDocument(
                    request,
                    ElicitationResponse.Decline,
                    ChatQuestionAnswerLabels(skipped = "Skipped"),
                ),
            )
        val additional = declined.parts[0] as SendRequestVariant1UserMessagePartsItemVariant7
        val text = declined.parts[1] as SendRequestVariant1UserMessagePartsItemVariant1
        val envelope = json(additional.text.removePrefix(QuestionAnswerContextPrefix))
        assertEquals("decline", envelope["action"]?.jsonPrimitive?.content)
        assertNull(envelope["content"])
        assertEquals("Proceed\nSkipped\n\nregion\nSkipped", text.text)

        assertNull(buildChatQuestionAnswerDocument(request, ElicitationResponse.Cancel))
        assertNull(
            buildChatQuestionAnswerDocument(
                elicitationFixtureRequest(),
                ElicitationResponse.Accept(JsonObject(emptyMap())),
            ),
        )
    }

    @Test
    fun decoderFailsClosedOnMalformedJsonNonUuidEmptyItemsOrMismatchedText() {
        val validJson =
            """{"type":"ai_question_answer","elicitationId":"$ElicitationTestId","items":[{"key":"k","question":"Q","answers":["A"]}],"action":"accept","content":{"k":"a"}}"""
        val validContext = additionalInfo(validJson)
        assertNotNull(readChatQuestionAnswer(validContext, "Q\nA"))
        // Mismatched adjacent text fails closed.
        assertNull(readChatQuestionAnswer(validContext, "Q\nTampered"))
        // Wrong prefix / wrong part type fails closed.
        assertNull(
            readChatQuestionAnswer(
                JsonObject(mapOf("type" to JsonPrimitive("text"), "text" to JsonPrimitive("Q\nA"))),
                "Q\nA",
            ),
        )
        // Non-UUID elicitationId fails closed.
        assertNull(
            readChatQuestionAnswer(
                additionalInfo(
                    """{"type":"ai_question_answer","elicitationId":"not-a-uuid","items":[{"key":"k","question":"Q","answers":["A"]}]}""",
                ),
                "Q\nA",
            ),
        )
        // Empty items fails closed.
        assertNull(
            readChatQuestionAnswer(
                additionalInfo(
                    """{"type":"ai_question_answer","elicitationId":"$ElicitationTestId","items":[]}""",
                ),
                "",
            ),
        )
        // Non-string answer entry fails closed.
        assertNull(
            readChatQuestionAnswer(
                additionalInfo(
                    """{"type":"ai_question_answer","elicitationId":"$ElicitationTestId","items":[{"key":"k","question":"Q","answers":[123]}]}""",
                ),
                "Q\n123",
            ),
        )
        // Invalid JSON fails closed.
        assertNull(readChatQuestionAnswer(additionalInfo("{broken"), "Q\nA"))
    }

    @Test
    fun historyProjectionFindSummaryAndSharePreserveQuestionAnswerBlocks() = runTest {
        val envelope =
            """{"type":"ai_question_answer","elicitationId":"$ElicitationTestId","items":[{"key":"env","question":"Target environment","answers":["Staging"]},{"key":"notify","question":"Send alert","answers":["No"]}],"action":"accept","content":{"env":"staging","notify":false}}"""
        val plain = "Target environment\nStaging\n\nSend alert\nNo"
        val userDoc =
            JsonObject(
                mapOf(
                    "version" to JsonPrimitive(1),
                    "parts" to
                        JsonArray(
                            listOf(
                                additionalInfo(envelope),
                                JsonObject(
                                    mapOf(
                                        "type" to JsonPrimitive("text"),
                                        "text" to JsonPrimitive(plain),
                                    ),
                                ),
                            ),
                        ),
                ),
            )
        val row =
            HistoryEvent.decode(
                JsonObject(
                        mapOf(
                            "id" to JsonPrimitive(ElicitationTestId),
                            "chatThreadId" to JsonPrimitive(CHAT_PERSONAL),
                            "seqId" to JsonPrimitive(1),
                            "eventType" to JsonPrimitive("input.prompt"),
                            "runId" to JsonPrimitive("22222222-2222-4222-8222-222222222222"),
                            "revokesEventId" to JsonPrimitive(null as String?),
                            "createdAt" to JsonPrimitive("2026-12-20T04:00:00Z"),
                            "payload" to JsonObject(mapOf("userMessage" to userDoc)),
                        ),
                    )
                    .toString(),
            )
        val transcript =
            projectHistory(
                HistoryCheckpoint(
                    CHAT_PERSONAL,
                    listOf(row),
                    HistoryCursor(ElicitationTestId, 1),
                ),
            )
        val message = transcript.messages.single()
        val block = message.blocks.single()
        assertEquals(HistoryBlockKind.QuestionAnswer, block.kind)
        assertEquals(plain, block.text)
        assertEquals(ElicitationTestId, block.questionAnswer?.elicitationId)
        assertEquals(2, block.questionAnswer?.items?.size)
        assertEquals(plain, message.blocks.userSummaryText())
        assertTrue(message.eligibleForConversationShare(transcript))
        assertFalse(message.hasIncompleteSharePreview())

        val keywordHits =
            conversationFindResults(
                messages = transcript.messages,
                rows = listOf(row),
                artifactCards = false,
                imageNames = emptyMap(),
                keyword = "Staging",
            )
        assertEquals(1, keywordHits.size)
        assertEquals(ElicitationTestId, keywordHits.single().id)

        val promptPreview =
            conversationFindResults(
                messages = transcript.messages,
                rows = listOf(row),
                artifactCards = false,
                imageNames = emptyMap(),
                keyword = "",
            )
        assertEquals(1, promptPreview.size)
        assertTrue(promptPreview.single().text.contains("Target environment"))
    }

    @Test
    fun mismatchedQuestionAnswerFallsBackToPlainTextBlockInHistoryProjection() {
        val envelope =
            """{"type":"ai_question_answer","elicitationId":"$ElicitationTestId","items":[{"key":"env","question":"Target","answers":["Prod"]}]}"""
        val userDoc =
            JsonObject(
                mapOf(
                    "version" to JsonPrimitive(1),
                    "parts" to
                        JsonArray(
                            listOf(
                                additionalInfo(envelope),
                                JsonObject(
                                    mapOf(
                                        "type" to JsonPrimitive("text"),
                                        "text" to JsonPrimitive("Unrelated manual text"),
                                    ),
                                ),
                            ),
                        ),
                ),
            )
        val blocks = projectUserMessageBlocks(userDoc)
        val block = blocks.single()
        assertEquals(HistoryBlockKind.Text, block.kind)
        assertEquals("Unrelated manual text", block.text)
        assertNull(block.questionAnswer)
    }

    private fun json(input: String) = Json.parseToJsonElement(input).jsonObject

    private fun additionalInfo(json: String) =
        JsonObject(
            mapOf(
                "type" to JsonPrimitive("additional_info"),
                "text" to JsonPrimitive(QuestionAnswerContextPrefix + json),
            ),
        )

    private fun requestFromPayload(payload: String): ElicitationActionRequest =
        (classifyConversationActionUrl(
                elicitationLink(payload),
                ConversationActionContext(CHAT_PERSONAL),
            )
                as ConversationActionBlock.Elicitation)
            .request
}
