package ai.okou.android.api

import java.io.InputStream

class BytePrefix internal constructor(val bytes: ByteArray, val hasMore: Boolean) {
    /** Includes the probe byte when the stream exceeded the limit. */
    val bytesRead: Long = bytes.size.toLong() + if (hasMore) 1 else 0
}

/**
 * Reads at most [maximumBytes] plus one probe byte, leaving the stream open. [lengthHint] only
 * sizes the initial buffer. A negative value means unknown length.
 */
fun InputStream.readBytePrefix(maximumBytes: Int, lengthHint: Long): BytePrefix {
    val limit = maximumBytes.toLong()
    val initialSize = if (lengthHint < 0) DEFAULT_BUFFER_SIZE.toLong() else lengthHint
    var bytes = ByteArray(minOf(initialSize, limit).toInt())
    var size = 0
    while (true) {
        while (size < bytes.size) {
            val count = read(bytes, size, bytes.size - size)
            if (count < 0) return BytePrefix(bytes.copyOf(size), hasMore = false)
            size += count
        }

        // Check EOF before growing so an accurate length needs only the result array.
        val next = read()
        if (next < 0 || size == maximumBytes) return BytePrefix(bytes, hasMore = next >= 0)

        val capacity = maxOf(DEFAULT_BUFFER_SIZE.toLong(), size * 2L).coerceAtMost(limit)
        bytes = bytes.copyOf(capacity.toInt())
        bytes[size++] = next.toByte()
    }
}
