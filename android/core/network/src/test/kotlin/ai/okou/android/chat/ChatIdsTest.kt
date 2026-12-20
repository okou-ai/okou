package ai.okou.android.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatIdsTest {
    @Test
    fun validatesCanonicalUuidShapeExactly() {
        val valid =
            listOf(
                "11111111-1111-4111-8111-111111111111",
                "ABCDEF01-2345-6789-abcd-ef0123456789",
                "00000000-0000-0000-0000-000000000000",
            )
        for (id in valid) assertTrue(id, isChatId(id))

        val invalid =
            listOf(
                "",
                "11111111-1111-4111-8111-11111111111",
                "11111111-1111-4111-8111-1111111111110",
                "11111111_1111_4111_8111_111111111111",
                "gggggggg-0000-4000-8000-000000000000",
                "00000000-0000-4000-8000-00000000000-",
                "000000000000-4000-8000-0000-0000000000000",
            )
        for (id in invalid) assertFalse(id, isChatId(id))
    }

    @Test
    fun validatesStrictRfc9562NilAndLowercaseMaxUuids() {
        val valid =
            listOf(
                "11111111-1111-1111-8111-111111111111",
                "11111111-1111-4111-9111-111111111111",
                "ABCDEF01-2345-7789-AbCd-ef0123456789",
                "11111111-1111-8111-b111-111111111111",
                "00000000-0000-0000-0000-000000000000",
                "ffffffff-ffff-ffff-ffff-ffffffffffff",
            )
        for (id in valid) assertTrue(id, isStrictUuid(id))

        val invalid =
            listOf(
                null,
                "",
                "11111111-1111-0111-8111-111111111111",
                "11111111-1111-9111-8111-111111111111",
                "11111111-1111-4111-7111-111111111111",
                "11111111-1111-4111-c111-111111111111",
                "FFFFFFFF-FFFF-FFFF-FFFF-FFFFFFFFFFFF",
                "11111111-1111-4111-8111-11111111111",
                "11111111-1111-4111-8111-1111111111110",
            )
        for (id in invalid) assertFalse(id.toString(), isStrictUuid(id))
    }
}
