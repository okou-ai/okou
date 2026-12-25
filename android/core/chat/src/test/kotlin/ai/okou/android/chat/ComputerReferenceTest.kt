package ai.okou.android.chat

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
        val profile = ComputerChromeProfile(secondProfileId, "Work")
        val profiles = listOf(profile, ComputerChromeProfile(firstProfileId, "Work"))
        val wire =
            parse(
                """{"type":"remote_device","deviceId":"$deviceId","nameSnapshot":"Studio","chromeProfiles":${Json.encodeToJsonElement(profiles)}}""",
            )
        val decoded = checkNotNull(wire.decodeComputerReference())

        assertEquals(ComputerReference(deviceId, "Studio", profiles), decoded)
        assertEquals(wire, decoded.toMessagePart())
        val expectedText = "Studio · Work · Work"
        assertEquals(expectedText, "Studio".withChromeProfileNames(decoded.chromeProfiles))
    }

    @Test
    fun codePointAndProfileLimitBoundariesMatchMessageContract() {
        val emojiName = "\uD83D\uDCBB".repeat(MaxComputerReferenceNameCodePoints)
        val rocket = "\uD83D\uDE80"
        val mixedProfile = "a".repeat(MaxComputerChromeProfileNameCodePoints - 1) + rocket
        val emojiProfile = rocket.repeat(MaxComputerChromeProfileNameCodePoints)
        assertEquals(81, mixedProfile.length)
        assertEquals(160, emojiProfile.length)
        val maxProfiles =
            List(MaxComputerChromeProfiles) { index ->
                val id = "11111111-1111-4111-8111-${index.toString().padStart(12, '0')}"
                val name =
                    when (index) {
                        0 -> mixedProfile
                        1 -> emojiProfile
                        else -> "x".repeat(MaxComputerChromeProfileNameCodePoints)
                    }
                ComputerChromeProfile(id, name)
            }
        val boundary = ComputerReference(deviceId, emojiName, maxProfiles)
        assertTrue(boundary.isValid)
        assertEquals(boundary, boundary.toMessagePart().decodeComputerReference())
        val expectedText = "Mac · $mixedProfile · $emojiProfile"
        assertEquals(expectedText, "Mac".withChromeProfileNames(maxProfiles.take(2)))

        assertFalse(ComputerReference(deviceId, emojiName + "a").isValid)
        assertFalse(ComputerReference(deviceId, "Mac", maxProfiles + maxProfiles.first()).isValid)
        val overLimitAscii = "x".repeat(MaxComputerChromeProfileNameCodePoints + 1)
        val overLimitMixed = "a".repeat(MaxComputerChromeProfileNameCodePoints) + rocket
        val overLimitEmoji = emojiProfile + "a"
        val loneSurrogate = "a".repeat(MaxComputerChromeProfileNameCodePoints - 1) + "\uD800"
        assertFalse(ComputerChromeProfile(firstProfileId, overLimitAscii).isValid)
        assertFalse(ComputerChromeProfile(firstProfileId, overLimitMixed).isValid)
        assertFalse(ComputerChromeProfile(firstProfileId, overLimitEmoji).isValid)
        assertFalse(ComputerChromeProfile(firstProfileId, loneSurrogate).isValid)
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
        assertFalse(ComputerChromeProfile(firstProfileId, "bad\uD800label").isValid)
    }
}
