package ai.okou.android.chat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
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
        val wire = formatElicitationIntentMessage(request, result.content)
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
        val decline = formatElicitationIntentMessage(request, null)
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
    fun pickerCompositionPreservesOffsetAndProducesValidDateTimeFromEmptyInput() {
        val initial = composeElicitationDateTime("", null, "09:30:00", "2026-12-10", "+08:00")
        assertEquals("2026-12-10T09:30:00+08:00", initial)
        assertEquals(
            "2026-12-11T09:30:00+08:00",
            composeElicitationDateTime(initial, "2026-12-11", null, "2026-12-10", "Z"),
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

    private fun json(input: String) = Json.parseToJsonElement(input).jsonObject
}
