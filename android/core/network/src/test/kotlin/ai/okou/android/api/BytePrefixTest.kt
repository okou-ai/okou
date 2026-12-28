package ai.okou.android.api

import java.io.ByteArrayInputStream
import org.junit.Assert.*
import org.junit.Test

class BytePrefixTest {
    @Test
    fun staleLengthsDoNotDropBytesOrPadEarlyEof() {
        val content = "hello".encodeToByteArray()
        for (hint in listOf(0L, 2L, Long.MAX_VALUE)) {
            val prefix = content.inputStream().readBytePrefix(maximumBytes = 8, lengthHint = hint)
            assertArrayEquals(content, prefix.bytes)
            assertFalse(prefix.hasMore)
            assertEquals(5L, prefix.bytesRead)
        }
    }

    @Test
    fun shortReadsKeepThePrefixAndConsumeOnlyOneProbeByte() {
        val stream =
            object : ByteArrayInputStream("abcdefgh\u0000tail".encodeToByteArray()) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                    super.read(buffer, offset, minOf(length, 2))
            }
        val prefix = stream.readBytePrefix(maximumBytes = 8, lengthHint = 3)
        assertEquals("abcdefgh", prefix.bytes.decodeToString())
        assertTrue(prefix.hasMore)
        assertEquals(9L, prefix.bytesRead)
        assertEquals("tail", stream.readBytes().decodeToString())
    }
}
