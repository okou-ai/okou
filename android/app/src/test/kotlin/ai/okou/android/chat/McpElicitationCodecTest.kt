package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.chat.ConversationActionContext as ActionContext
import ai.okou.android.chat.ElicitationIssueCode as IssueCode
import ai.okou.android.chat.ElicitationResponse as Response
import ai.okou.android.parseJsonObject as json
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.*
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
            ActionContext(CHAT_PERSONAL),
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
            ActionContext(thread),
        )
            as ConversationActionBlock.Elicitation)
        .request

class McpElicitationCodecTest {
    private val context = ActionContext(CHAT_PERSONAL)

    private fun classify(link: String) = classifyConversationActionUrl(link, context)

    private fun assertUnavailable(link: String) =
        assertTrue(link, classify(link) is ConversationActionBlock.Unavailable)

    @Test
    fun trustedLinksDecodeUnicodeAndKeepOrderedWireKeys() {
        val link =
            elicitationFixtureLink(
                ElicitationFixtureFields +
                    """, " label ":{"type":"string"},"7":{"type":"boolean"}""",
                """"choice"," label """",
            )
        val relative = classify(link) as ConversationActionBlock.Elicitation
        val absolute = classify("https://app.okou.ai$link") as ConversationActionBlock.Elicitation
        assertEquals(relative.request, absolute.request)
        assertEquals("確認してください 🔎", relative.request.payload.message)
        val expected =
            listOf("7", "choice", "tags", "include", "limit", "reference", "when", " label ")
        assertEquals(expected, relative.request.payload.schema.fields.keys.toList())
        assertEquals(setOf("choice", " label "), relative.request.payload.schema.required)
        assertNull(classify("https://app.okou.ai.example.test$link"))
    }

    @Test
    fun memberConfirmationClassifiesAsNativeElicitationOnlyInItsOwnThread() {
        val linkA = memberConfirmationFixtureLink()
        val linkB = elicitationLink("""{"confirmation":"member","v":1}""")
        val url = "https://app.okou.ai$linkA"
        val relative = classify(linkA) as ConversationActionBlock.Elicitation
        val absolute = classify(url) as ConversationActionBlock.Elicitation
        val duplicate = classify(linkB) as ConversationActionBlock.Elicitation
        assertEquals(relative.request, absolute.request)
        assertTrue(relative.request.payload.requiresMemberConfirmation)
        val jsonText =
            """{"v":1,"confirmation":"member","grant":{"slug":"gmail","toolName":"create_label"}}"""
        val grant = memberConfirmationFixtureRequest(jsonText)
        assertEquals("create_label", grant.payload.grant?.toolName)
        assertNotEquals(relative.request.resourceKey, grant.resourceKey)
        for (invalid in
            listOf(
                """{"v":1,"confirmation":"member","message":"Spoofed","requestedSchema":{"type":"object","properties":{}}}""",
                """{"v":1,"confirmation":"member","grant":{"slug":"gmail","toolName":"bad name"}}""",
            )) {
            assertUnavailable(elicitationLink(invalid))
        }
        assertEquals(relative.request.resourceKey, duplicate.request.resourceKey)
        assertNotEquals(elicitationFixtureRequest().resourceKey, relative.request.resourceKey)
        assertTrue(
            classifyConversationActionUrl(linkA, ActionContext(ElicitationTestId))
                is ConversationActionBlock.Unavailable,
        )
    }

    @Test
    fun parseMemberConfirmationPayloadAcceptsToolContextAndRejectsConfirmationFlag() {
        val jsonText =
            """{"v":1,"source":"google-drive","title":"Share file?","toolContext":"  google-drive · share · user@example.com  ","message":"Share launch plan with team@example.com?","requestedSchema":{"type":"object","properties":{"approval_choice":{"type":"string","title":"File access","enum":["ALLOW_ONCE","DENY_ONCE"],"enumNames":["Allow once","Don't allow"]}},"required":["approval_choice"]}}"""
        val parsed = parseMemberConfirmationPayload(json(jsonText))
        assertTrue(parsed.requiresMemberConfirmation)
        assertEquals("google-drive", parsed.source)
        assertEquals("Share file?", parsed.title)
        assertEquals("google-drive · share · user@example.com", parsed.toolContext)
        assertEquals("Share launch plan with team@example.com?", parsed.message)
        assertEquals(setOf("approval_choice"), parsed.schema.required)

        val payload =
            """{"v":1,"toolContext":"   ","message":"Confirm","requestedSchema":{"type":"object","properties":{}}}"""
        val blankContext = json(payload)
        assertNull(parseMemberConfirmationPayload(blankContext).toolContext)

        val body =
            """{"v":1,"confirmation":"member","message":"Confirm","requestedSchema":{"type":"object","properties":{}}}"""
        val withConfirmation = json(body)
        assertThrows(IllegalArgumentException::class.java) {
            parseMemberConfirmationPayload(withConfirmation)
        }
    }

    @Test
    fun rejectsMalformedClaimsAndNoncanonicalPayloads() {
        val link = elicitationFixtureLink()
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
            assertUnavailable(value)
        }
    }

    @Test
    fun validatesSchemaBoundsAndDisallowsUnknownOrReservedProperties() {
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
            val result = classify(elicitationFixtureLink(invalid))
            assertTrue(invalid, result is ConversationActionBlock.Unavailable)
        }
        val missing = elicitationFixtureLink(""" "visible":{"type":"boolean"} """, """"unknown"""")
        assertUnavailable(missing)
        assertUnavailable(elicitationLink("[".repeat(2500) + "]".repeat(2500)))
        assertUnavailable(elicitationLink("{not-json"))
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
        val expected =
            """{"choice":"once","tags":["home","work"],"include":false,"limit":10,"reference":"urn:isbn:9780140327243","when":"2026-12-07T12:00:00+08:00"}"""
        assertEquals(expected, result.content.toString())
        val wire = formatElicitationIntentMessage(request, Response.Accept(result.content))
        val hasPrefix =
            wire.startsWith(
                "Submitted response for \"Review request\": Access: Allow once; tags: Home, Work; include: false; limit: 10",
            )
        assertTrue(hasPrefix)
        assertEquals(
            json(
                """{"elicitationId":"$ElicitationTestId","action":"accept","content":${result.content}}""",
            ),
            json(wire.lines()[3]),
        )
        val decline = formatElicitationIntentMessage(request, Response.Decline)
        assertTrue(decline.startsWith("Declined \"Review request\"."))
        val expectedValue = json("""{"elicitationId":"$ElicitationTestId","action":"decline"}""")
        assertEquals(expectedValue, json(decline.lines()[3]))
    }

    @Test
    fun preservesExplicitFalseAndOmitsUnsetOptionalControls() {
        val schema = elicitationFixtureRequest(ElicitationFixtureFields).payload.schema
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
        val schema =
            elicitationFixtureRequest(ElicitationFixtureFields, """"choice","tags"""")
                .payload
                .schema
        fun expect(input: String, key: String, expected: IssueCode) =
            assertEquals(
                input,
                expected,
                validateElicitationDraft(schema, json(input)).issues[key]?.code,
            )
        expect("""{"choice":"none"}""", "choice", IssueCode.InvalidOption)
        expect("""{"tags":["work","work"]}""", "tags", IssueCode.DuplicateOptions)
        expect("""{"tags":[]}""", "tags", IssueCode.SelectAtLeastOne)
        expect("""{"include":"false"}""", "include", IssueCode.InvalidBoolean)
        expect("""{"limit":"abc"}""", "limit", IssueCode.InvalidNumber)
        expect("""{"limit":"1.25"}""", "limit", IssueCode.InvalidInteger)
        expect("""{"limit":"-1"}""", "limit", IssueCode.NumberTooSmall)
        expect("""{"limit":"11"}""", "limit", IssueCode.NumberTooLarge)
        expect("""{"reference":"/not-absolute"}""", "reference", IssueCode.InvalidFormat)
        expect("""{"reference":"https://999.999.999.999/"}""", "reference", IssueCode.InvalidFormat)
        expect("""{"when":"2026-01-01T12:00Z"}""", "when", IssueCode.InvalidFormat)
        expect("""{"when":"2026-02-29T12:00:00Z"}""", "when", IssueCode.InvalidFormat)
    }

    @Test
    fun stringBoundsCountCodePointsAndKeepUserWhitespace() {
        val jsonText =
            """" label ":{"type":"string","minLength":1,"maxLength":1},"required":{"type":"string"}"""
        val schema = elicitationFixtureRequest(jsonText, """" label ","required"""").payload.schema
        val accepted =
            validateElicitationDraft(schema, json("""{" label ":"😀","required":" one "}"""))
        assertTrue(accepted.issues.isEmpty())
        assertEquals(JsonPrimitive(" one "), accepted.content["required"])
        val invalid =
            validateElicitationDraft(schema, json("""{" label ":"😀😀","required":"  "}"""))
        assertEquals(IssueCode.StringTooLong, invalid.issues[" label "]?.code)
        assertEquals(IssueCode.Required, invalid.issues["required"]?.code)
    }

    @Test
    fun pickerCompositionUsesTheSelectedDateAndTimeForTheOffset() {
        val zone = TimeZone.getTimeZone("America/New_York")
        val today = "2026-12-10"
        val winter = composeElicitationDateTime("", null, "09:30:00", today, zone)
        assertEquals("2026-12-10T09:30:00-05:00", winter)
        val actual = composeElicitationDateTime(winter, "2026-07-11", null, today, zone)
        assertEquals("2026-07-11T09:30:00-04:00", actual)
        val transition = composeElicitationDateTime("", "2026-03-08", "01:30:00", today, zone)
        assertEquals("2026-03-08T01:30:00-05:00", transition)
        val actualValue = composeElicitationDateTime(transition, null, "03:30:00", today, zone)
        assertEquals("2026-03-08T03:30:00-04:00", actualValue)
        val observed = composeElicitationDateTime(transition, null, "02:30:00.25", today, zone)
        assertEquals("2026-03-08T03:30:00.25-04:00", observed)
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
        val expected = json("""{"email":"user@example.com","day":"2024-02-29","code":"OKOU"}""")
        assertEquals(expected, valid.content)
        val invalid =
            validateElicitationDraft(
                schema,
                json(
                    """{"email":"user'@example.com","day":"2026-02-29","code":"OK","tags":["a"]}""",
                ),
            )
        assertEquals(IssueCode.InvalidFormat, invalid.issues["email"]?.code)
        assertEquals(ElicitationStringFormat.Email, invalid.issues["email"]?.format)
        assertEquals(IssueCode.InvalidFormat, invalid.issues["day"]?.code)
        assertEquals(ElicitationStringFormat.Date, invalid.issues["day"]?.format)
        assertEquals(IssueCode.StringTooShort, invalid.issues["code"]?.code)
        assertEquals("3", invalid.issues["code"]?.limit)
        assertEquals(IssueCode.TooFewOptions, invalid.issues["tags"]?.code)
        assertEquals("2", invalid.issues["tags"]?.limit)
        val tooMany =
            validateElicitationDraft(
                schema,
                json("""{"email":"a@b.co","code":"OKOU","tags":["a","b","c","d"]}"""),
            )
        assertEquals(IssueCode.TooManyOptions, tooMany.issues["tags"]?.code)
        assertEquals("3", tooMany.issues["tags"]?.limit)
    }

    @Test
    fun formatsSingleFieldDefaultSubjectAndEscapesFencedContent() {
        val jsonText =
            """{"v":1,"message":"Provide code","requestedSchema":{"type":"object","properties":{"snippet":{"type":"string","title":"Code\nsnippet"}}}}"""
        val request = requestFromPayload(jsonText)
        val wire =
            formatElicitationIntentMessage(
                request,
                Response.Accept(json("""{"snippet":"line1\n```js\nalert(1)\n```"}""")),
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
        val request =
            elicitationFixtureRequest(
                """"reference":{"type":"string","format":"uri"}""",
                """"reference"""",
            )
        val schema = request.payload.schema
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            val validCases =
                listOf(
                    "file://",
                    "file:///tmp/report",
                    "file://[::1]/tmp/report",
                    "file://C:/work/plan.pdf",
                    "file:///C:/work/plan.pdf",
                    "file://C|/work/plan.pdf",
                    "file://C:\\work\\plan.pdf",
                    "file:\\\\C:/work/plan.pdf",
                    "\u00A0https://example.org\u00A0",
                    "https://example.org:0/",
                    "https://example.org:000/",
                    "https://example.org:/",
                    "https://example.org:65535/",
                    "https://[::1]:0/",
                    "wss://example.org:0/socket",
                    "custom://example.org:0/path",
                )
            for (valid in validCases) {
                val result =
                    validateElicitationDraft(schema, mapOf("reference" to JsonPrimitive(valid)))
                assertTrue(valid, result.issues.isEmpty())
                assertEquals(valid, JsonPrimitive(valid), result.content["reference"])
            }
            val receiptCases =
                listOf(
                    "file://C:/work/plan.pdf",
                    "\u00A0https://example.org\u00A0",
                    "https://example.org:000/",
                )
            for (answer in receiptCases) {
                val validated =
                    validateElicitationDraft(schema, mapOf("reference" to JsonPrimitive(answer)))
                val response = Response.Accept(validated.content)
                val document = checkNotNull(buildChatQuestionAnswerDocument(request, response))
                val additional =
                    document.parts[0] as SendRequestVariant1UserMessagePartsItemVariant7
                val text = document.parts[1] as SendRequestVariant1UserMessagePartsItemVariant1
                val envelope = json(additional.text.removePrefix(QuestionAnswerContextPrefix))
                assertEquals(
                    answer,
                    JsonPrimitive(answer),
                    envelope["content"]?.jsonObject?.get("reference"),
                )
                val contextPart = part("additional_info", additional.text)
                val decoded = checkNotNull(readChatQuestionAnswer(contextPart, text.text))
                assertEquals(answer, listOf(answer), decoded.items.single().answers)
            }
            val invalidCases =
                listOf(
                    "FILE://user:pass@host/path",
                    "file://@host/path",
                    "file://host:80/path",
                    "file://host:/path",
                    "file://C:80/work/plan.pdf",
                    "file://[::1]:80/path",
                    "file:\\\\host:80/path",
                    "file://example.123/path",
                    "https://example.org:65536/",
                    "https://example.org:00065536/",
                    "https://[::1]:65536/",
                    "https://example.org:80a/",
                    "https://example<>.org/",
                    "custom://example.org:65536/path",
                    "custom://:0/path",
                    "custom://user@/path",
                    "custom://host\\path",
                    "\u0000\u00A0https://example.org\u00A0\u0000",
                )
            for (invalid in invalidCases) {
                val result =
                    validateElicitationDraft(schema, mapOf("reference" to JsonPrimitive(invalid)))
                assertEquals(invalid, IssueCode.InvalidFormat, result.issues["reference"]?.code)
                assertEquals(
                    invalid,
                    ElicitationStringFormat.Uri,
                    result.issues["reference"]?.format,
                )
            }
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun isChatQuestionMatchesWebEligibilityAcrossWorkspaceAndMemberForms() {
        val jsonText = """"env":{"type":"string","title":"Environment","enum":["dev","prod"]}"""
        assertTrue(elicitationFixtureRequest(jsonText, """"env"""").payload.isChatQuestion)

        assertFalse(elicitationFixtureRequest().payload.isChatQuestion)

        assertFalse(memberConfirmationFixtureRequest().payload.isChatQuestion)

        val body =
            """{"v":1,"source":"gmail","message":"Send email?","requestedSchema":{"type":"object","properties":{"approval_choice":{"type":"string","enum":["ALLOW_ONCE","DENY_ONCE"]}},"required":["approval_choice"]}}"""
        assertFalse(requestFromPayload(body).payload.isChatQuestion)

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
        val content = json("""{"choice":"high","tags":["ops","dev"],"confirm":true,"count":3}""")
        val labels = ChatQuestionAnswerLabels(yes = "是", no = "否", skipped = "已跳过")
        val document =
            checkNotNull(buildChatQuestionAnswerDocument(request, Response.Accept(content), labels))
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
            "Priority\nHigh priority\n\nTags\nOperations\nEngineering\n\nNotify team\n是\n\nCopies\n3\n\nNotes\n已跳过"
        assertEquals(expectedText, text.text)

        // Round-trip through decoder matches Web readQuestionAnswer exactly.
        val decoded =
            checkNotNull(
                readChatQuestionAnswer(part("additional_info", additional.text), text.text),
            )
        assertEquals(ElicitationTestId, decoded.elicitationId)
        val expected =
            listOf(
                HistoryQuestionAnswerItem("choice", "Priority", listOf("High priority")),
                HistoryQuestionAnswerItem("tags", "Tags", listOf("Operations", "Engineering")),
                HistoryQuestionAnswerItem("confirm", "Notify team", listOf("是")),
                HistoryQuestionAnswerItem("count", "Copies", listOf("3")),
                HistoryQuestionAnswerItem("notes", "Notes", listOf("已跳过")),
            )
        assertEquals(expected, decoded.items)
    }

    @Test
    fun buildDocumentHandlesDeclineAndOmitsCancelOrNonQuestionForms() {
        val request =
            elicitationFixtureRequest(
                """"confirm":{"type":"boolean","title":"Proceed"},""" +
                    """"region":{"type":"string","enum":["us","eu"]}""",
                """"confirm"""",
            )
        val labels = ChatQuestionAnswerLabels(skipped = "Skipped")
        val declined =
            checkNotNull(
                buildChatQuestionAnswerDocument(request, Response.Decline, labels),
            )
        val additional = declined.parts[0] as SendRequestVariant1UserMessagePartsItemVariant7
        val text = declined.parts[1] as SendRequestVariant1UserMessagePartsItemVariant1
        val envelope = json(additional.text.removePrefix(QuestionAnswerContextPrefix))
        assertEquals("decline", envelope["action"]?.jsonPrimitive?.content)
        assertNull(envelope["content"])
        assertEquals("Proceed\nSkipped\n\nregion\nSkipped", text.text)

        assertNull(buildChatQuestionAnswerDocument(request, Response.Cancel))
        assertNull(
            buildChatQuestionAnswerDocument(
                elicitationFixtureRequest(),
                Response.Accept(JsonObject(emptyMap())),
            ),
        )
    }

    @Test
    fun decoderFailsClosedOnMalformedJsonNonUuidEmptyItemsOrMismatchedText() {
        val validJson =
            """{"type":"ai_question_answer","elicitationId":"$ElicitationTestId","items":[{"key":"k","question":"Q","answers":["A"]}],"action":"accept","content":{"k":"a"}}"""
        val validContext = additionalInfo(validJson)
        assertNotNull(readChatQuestionAnswer(validContext, "Q\nA"))
        val invalidCases =
            listOf(
                validContext to "Q\nTampered", // Mismatched adjacent text.
                part("text", "Q\nA") to "Q\nA", // Wrong prefix / wrong part type.
                additionalInfo(
                    """{"type":"ai_question_answer","elicitationId":"not-a-uuid","items":[{"key":"k","question":"Q","answers":["A"]}]}""",
                ) to "Q\nA", // Non-UUID elicitationId.
                additionalInfo(
                    """{"type":"ai_question_answer","elicitationId":"$ElicitationTestId","items":[]}""",
                ) to "", // Empty items.
                additionalInfo(
                    """{"type":"ai_question_answer","elicitationId":"$ElicitationTestId","items":[{"key":"k","question":"Q","answers":[123]}]}""",
                ) to "Q\n123", // Non-string answer entry.
                additionalInfo("{broken") to "Q\nA", // Invalid JSON.
            )
        for ((context, adjacentText) in invalidCases) {
            assertNull(readChatQuestionAnswer(context, adjacentText))
        }
    }

    @Test
    fun historyProjectionFindSummaryAndSharePreserveQuestionAnswerBlocks() = runTest {
        val envelope =
            """{"type":"ai_question_answer","elicitationId":"$ElicitationTestId","items":[{"key":"env","question":"Target environment","answers":["Staging"]},{"key":"notify","question":"Send alert","answers":["No"]}],"action":"accept","content":{"env":"staging","notify":false}}"""
        val plain = "Target environment\nStaging\n\nSend alert\nNo"
        val userDoc = questionDoc(envelope, plain)
        val row =
            testHistoryEvent(
                id = ElicitationTestId,
                seq = 1,
                type = "input.prompt",
                payload = """{"userMessage":$userDoc}""",
                run = "22222222-2222-4222-8222-222222222222",
                createdAt = "2026-12-20T04:00:00Z",
            )
        val transcript = projectEvents(row)
        val message = transcript.messages.single()
        val block = message.blocks.single()
        assertEquals(HistoryBlockKind.QuestionAnswer, block.kind)
        assertEquals(plain, block.text)
        assertEquals(ElicitationTestId, block.questionAnswer?.elicitationId)
        assertEquals(2, block.questionAnswer?.items?.size)
        assertEquals(plain, message.blocks.userSummaryText())
        assertTrue(message.eligibleForConversationShare(transcript))

        suspend fun find(keyword: String) =
            conversationFindResults(
                messages = transcript.messages,
                rows = listOf(row),
                artifactCards = false,
                imageNames = emptyMap(),
                keyword = keyword,
            )

        assertEquals(ElicitationTestId, find("Staging").single().id)

        assertTrue(find("").single().text.contains("Target environment"))
    }

    @Test
    fun mismatchedQuestionAnswerFallsBackToPlainTextBlockInHistoryProjection() {
        val envelope =
            """{"type":"ai_question_answer","elicitationId":"$ElicitationTestId","items":[{"key":"env","question":"Target","answers":["Prod"]}]}"""
        val block =
            projectUserMessageBlocks(questionDoc(envelope, "Unrelated manual text")).single()
        assertEquals(HistoryBlockKind.Text, block.kind)
        assertEquals("Unrelated manual text", block.text)
        assertNull(block.questionAnswer)
    }

    private fun part(type: String, text: String) =
        JsonObject(mapOf("type" to JsonPrimitive(type), "text" to JsonPrimitive(text)))

    private fun additionalInfo(json: String) =
        part("additional_info", QuestionAnswerContextPrefix + json)

    private fun questionDoc(envelope: String, text: String) =
        JsonObject(
            mapOf(
                "version" to JsonPrimitive(1),
                "parts" to JsonArray(listOf(additionalInfo(envelope), part("text", text))),
            ),
        )

    private fun requestFromPayload(payload: String): ElicitationActionRequest =
        (classifyConversationActionUrl(elicitationLink(payload), ActionContext(CHAT_PERSONAL))
                as ConversationActionBlock.Elicitation)
            .request
}
