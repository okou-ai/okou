package ai.okou.android.chat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
        val profiles =
            listOf(
                ComputerChromeProfile(secondProfileId, "Work"),
                ComputerChromeProfile(firstProfileId, "Work"),
            )
        val wire =
            parse(
                """{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":"Studio","chromeProfiles":${Json.encodeToJsonElement(profiles)}}""",
            )
        val decoded = checkNotNull(wire.decodeComputerReference())

        assertEquals(ComputerReference(deviceId, "Studio", profiles), decoded)
        assertEquals(wire, decoded.toMessagePart())
        assertEquals(
            "Studio · Work · Work",
            "Studio".withChromeProfileNames(decoded.chromeProfiles),
        )
    }

    @Test
    fun codePointAndProfileLimitBoundariesMatchMessageContract() {
        val emojiName = "\uD83D\uDCBB".repeat(MaxComputerReferenceNameCodePoints)
        val maxProfiles =
            List(MaxComputerChromeProfiles) { index ->
                ComputerChromeProfile(
                    "11111111-1111-4111-8111-${index.toString().padStart(12, '0')}",
                    "x".repeat(MaxComputerChromeProfileNameLength),
                )
            }
        val boundary = ComputerReference(deviceId, emojiName, maxProfiles)
        assertTrue(boundary.isValid)
        assertEquals(boundary, boundary.toMessagePart().decodeComputerReference())

        assertFalse(ComputerReference(deviceId, emojiName + "a").isValid)
        assertFalse(
            ComputerReference(deviceId, "Mac", maxProfiles + maxProfiles.first()).isValid,
        )
        assertFalse(
            ComputerChromeProfile(
                    firstProfileId,
                    "x".repeat(MaxComputerChromeProfileNameLength + 1),
                )
                .isValid,
        )
    }

    @Test
    fun malformedAbsentVsEmptyUnknownKeysAndInvalidLabelsAreRejected() {
        val validProfile = """{"profileId":"$firstProfileId","name":"Work"}"""
        val oversized =
            Json.encodeToJsonElement(
                    List(MaxComputerChromeProfiles + 1) {
                        ComputerChromeProfile(firstProfileId, "Work")
                    },
                )
                .toString()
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
                """{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":"Mac","chromeProfiles":[{"profileId":"$firstProfileId","name":"a\u0000b"}]}""",
                """{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":"Mac","chromeProfiles":$oversized}""",
                """{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":"Mac","chromeProfiles":[$validProfile],"unknown":1}""",
            )
        for (raw in malformed) {
            assertNull(
                "Expected malformed payload to be rejected: $raw",
                parse(raw).decodeComputerReference(),
            )
        }
        assertFalse("bad\uD800label".isValidComputerLabel())
        assertFalse(ComputerReference(deviceId, "bad\uD800label").isValid)
        assertFalse(ComputerChromeProfile(firstProfileId, "bad\uD800label").isValid)
    }
}
