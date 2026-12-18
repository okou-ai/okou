package ai.okou.android.artifacts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BoundedTextDecodingTest {
    @Test
    fun decodesPlainUtf8StripsBomAndRejectsNulBytes() {
        val withBom =
            byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "hello".encodeToByteArray()
        assertEquals("hello", decodeBoundedUtf8Text(withBom, truncated = false))
        assertEquals("", decodeBoundedUtf8Text(byteArrayOf(), truncated = false))
        assertNull(
            decodeBoundedUtf8Text(
                byteArrayOf('a'.code.toByte(), 0, 'b'.code.toByte()),
                truncated = false,
            ),
        )
        assertNull(decodeBoundedUtf8Text(byteArrayOf(0), truncated = true))
    }

    @Test
    fun trimsIncompleteTrailingMultiByteUtf8SequencesOnlyWhenTruncated() {
        // 2-byte UTF-8: 'é' = C3 A9
        val twoByteFull = "aé".encodeToByteArray()
        val twoByteCut = twoByteFull.copyOf(twoByteFull.size - 1)
        assertEquals("aé", decodeBoundedUtf8Text(twoByteFull, truncated = true))
        assertEquals("a", decodeBoundedUtf8Text(twoByteCut, truncated = true))

        // 3-byte UTF-8: '中' = E4 B8 AD
        val threeByteFull = "hi中".encodeToByteArray()
        assertEquals("hi中", decodeBoundedUtf8Text(threeByteFull, truncated = true))
        assertEquals(
            "hi",
            decodeBoundedUtf8Text(threeByteFull.copyOf(threeByteFull.size - 1), truncated = true),
        )
        assertEquals(
            "hi",
            decodeBoundedUtf8Text(threeByteFull.copyOf(threeByteFull.size - 2), truncated = true),
        )

        // 4-byte UTF-8: '😀' = F0 9F 98 80
        val fourByteFull = "ok😀".encodeToByteArray()
        assertEquals("ok😀", decodeBoundedUtf8Text(fourByteFull, truncated = true))
        assertEquals(
            "ok",
            decodeBoundedUtf8Text(fourByteFull.copyOf(fourByteFull.size - 1), truncated = true),
        )
        assertEquals(
            "ok",
            decodeBoundedUtf8Text(fourByteFull.copyOf(fourByteFull.size - 2), truncated = true),
        )
        assertEquals(
            "ok",
            decodeBoundedUtf8Text(fourByteFull.copyOf(fourByteFull.size - 3), truncated = true),
        )

        // Non-truncated input keeps standard replacement handling rather than dropping bytes.
        assertEquals("a\uFFFD", decodeBoundedUtf8Text(twoByteCut, truncated = false))

        // Buffer containing only an incomplete lead/continuation sequence decodes to empty.
        assertEquals(
            "",
            decodeBoundedUtf8Text(byteArrayOf(0xE4.toByte(), 0xB8.toByte()), truncated = true),
        )
    }
}
