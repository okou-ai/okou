package ai.okou.android.chat

import ai.okou.android.chat.ComputerChromeProfile as ChromeProfile
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ComputerReferenceTest {
    private val deviceId = "12345678-1234-4234-8234-123456789abc"
    private val firstProfileId = "22345678-1234-4234-8234-123456789abc"
    private val secondProfileId = "32345678-1234-4234-8234-123456789abc"

    private fun parse(raw: String) = Json.parseToJsonElement(raw).jsonObject

    @Test
    fun plainComputerReferenceDecodesWithoutProfilesAndOmitsFieldOnEncode() {
        val wire = parse("""{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":"Mac"}""")
        val expected = ComputerReference(deviceId, "Mac")

        assertEquals(expected, wire.decodeComputerReference())
        val encoded = expected.toMessagePart()
        assertEquals(wire, encoded)
        assertFalse("chromeProfiles" in encoded)
        assertEquals("Mac", "Mac".withChromeProfileNames(expected.chromeProfiles))
    }

    @Test
    fun profiledComputerReferencePreservesIdsDuplicateNamesOrderAndFormatting() {
        val profile = ChromeProfile(secondProfileId, "Work")
        val profiles = listOf(profile, ChromeProfile(firstProfileId, "Work"))
        val jsonText =
            """{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":"Studio","chromeProfiles":${Json.encodeToJsonElement(profiles)}}"""
        val wire = parse(jsonText)
        val decoded = checkNotNull(wire.decodeComputerReference())

        assertEquals(ComputerReference(deviceId, "Studio", profiles), decoded)
        assertEquals(wire, decoded.toMessagePart())
        val expectedText = "Studio · Work · Work"
        assertEquals(expectedText, "Studio".withChromeProfileNames(decoded.chromeProfiles))
    }

    @Test
    fun malformedAbsentVsEmptyUnknownKeysAndInvalidLabelsAreRejected() {
        val validProfile = """{"profileId":"$firstProfileId","name":"Work"}"""
        val tooMany = List(MaxComputerChromeProfiles + 1) { ChromeProfile(firstProfileId, "Work") }
        val oversized = Json.encodeToJsonElement(tooMany).toString()
        val malformed =
            listOf(
                """{"type":"project","deviceId":"$deviceId","nameSnapshot":"Mac"}""",
                """{"type":"remote_device","deviceId":"not-a-uuid","nameSnapshot":"Mac"}""",
                """{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":""}""",
                """{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":"a\u0000b"}""",
                """{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":"Mac","extra":true}""",
                """{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":"Mac","chromeProfiles":[]}""",
                """{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":"Mac","chromeProfiles":null}""",
                """{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":"Mac","chromeProfiles":[{"profileId":"alias","name":"Work"}]}""",
                """{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":"Mac","chromeProfiles":[{"profileId":"$firstProfileId","name":""}]}""",
                """{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":"Mac","chromeProfiles":[{"profileId":"$firstProfileId","name":"Work","extra":1}]}""",
                """{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":"Mac","chromeProfiles":[{"profileId":"$firstProfileId","name":"${"x".repeat(81)}"}]}""",
                """{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":"Mac","chromeProfiles":[{"profileId":"$firstProfileId","name":"${"a".repeat(80)}\uD83D\uDE80"}]}""",
                """{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":"Mac","chromeProfiles":[{"profileId":"$firstProfileId","name":"${"\uD83D\uDE80".repeat(80)}a"}]}""",
                """{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":"Mac","chromeProfiles":[{"profileId":"$firstProfileId","name":"${"a".repeat(79)}\uD800"}]}""",
                """{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":"Mac","chromeProfiles":[{"profileId":"$firstProfileId","name":"a\u0000b"}]}""",
                """{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":"Mac","chromeProfiles":$oversized}""",
                """{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":"Mac","chromeProfiles":[$validProfile],"unknown":1}""",
            )
        for (raw in malformed) {
            val diagnostic = "Expected malformed payload to be rejected: $raw"
            assertNull(diagnostic, parse(raw).decodeComputerReference())
        }
        assertFalse("bad\uD800label".isValidComputerLabel())
        assertFalse(ComputerReference(deviceId, "bad\uD800label").isValid)
        assertFalse(ChromeProfile(firstProfileId, "bad\uD800label").isValid)
    }
}
