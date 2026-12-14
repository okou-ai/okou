package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import java.util.Locale
import java.util.TimeZone
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class McpElicitationValidationTest {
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
        val raw =
            """{"v":1,"message":"Provide code","requestedSchema":{"type":"object","properties":{"snippet":{"type":"string","title":"Code\nsnippet"}}}}"""
        val link =
            "/elicitation/$ElicitationTestId?payload=${raw.encodeUtf8().base64Url().trimEnd('=')}&threadId=$CHAT_PERSONAL"
        val request =
            (classifyConversationActionUrl(link, ConversationActionContext(CHAT_PERSONAL))
                    as ConversationActionBlock.Elicitation)
                .request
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

    private fun json(input: String) = Json.parseToJsonElement(input).jsonObject
}
