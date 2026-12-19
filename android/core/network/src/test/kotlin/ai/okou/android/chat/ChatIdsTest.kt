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
}
