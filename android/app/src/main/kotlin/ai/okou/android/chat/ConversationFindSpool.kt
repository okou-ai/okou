package ai.okou.android.chat

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer

internal const val FindSpoolBudget = 128L * 1024 * 1024
private const val MaxFindSpoolRecordBytes = 2L * 1024 * 1024

/** Append-only scratch space owned by one search collector. Entries are published after writing. */
internal class ConversationFindSpool private constructor(private val file: RandomAccessFile) :
    AutoCloseable {
    private val offsets = mutableMapOf<String, Long>()
    private var end = 0L

    fun read(id: String): FindText? {
        val offset = offsets[id] ?: return null
        file.seek(offset)
        val record = ByteArray(file.readInt())
        file.readFully(record)
        return DataInputStream(ByteArrayInputStream(record)).use { input ->
            val bytes = ByteArray(input.readInt())
            input.readFully(bytes)
            val text = ByteBuffer.wrap(bytes).asCharBuffer().toString()
            val passages =
                List(input.readInt()) {
                    FindPassage(
                        input.readInt(),
                        input.readInt(),
                        input.readInt(),
                        input.readInt(),
                        input.readUTF().ifEmpty { null },
                    )
                }
            FindText(text, passages)
        }
    }

    fun write(id: String, value: FindText) {
        val textSize = value.value.length * 2L
        val recordLimit = minOf(MaxFindSpoolRecordBytes, FindSpoolBudget - end)
        val estimatedSize =
            textSize + 12 + value.passages.sumOf { 18L + (it.imagePath?.length ?: 0) * 3L }
        if (estimatedSize > recordLimit) return
        val buffer = ByteArrayOutputStream(estimatedSize.toInt())
        DataOutputStream(buffer).use { output ->
            val text = ByteBuffer.allocate(textSize.toInt())
            text.asCharBuffer().put(value.value)
            output.writeInt(text.capacity())
            output.write(text.array())
            output.writeInt(value.passages.size)
            for (passage in value.passages) {
                output.writeInt(passage.index)
                output.writeInt(passage.start)
                output.writeInt(passage.end)
                output.writeInt(passage.bodyIndex)
                output.writeUTF(passage.imagePath.orEmpty())
            }
        }
        val size = buffer.size()
        file.seek(end)
        file.writeInt(size)
        file.write(buffer.toByteArray())
        offsets[id] = end
        end += size + 4L
    }

    override fun close() = file.close()

    companion object {
        fun open(directory: File): ConversationFindSpool {
            val path = File.createTempFile("conversation-find-", ".tmp", directory)
            var handle: RandomAccessFile? = null
            try {
                val file = RandomAccessFile(path, "rw")
                handle = file
                // Android keeps the open inode until close, including on process death.
                if (!path.delete()) throw IOException("Could not unlink conversation search cache")
                return ConversationFindSpool(file)
            } catch (error: IOException) {
                try {
                    handle?.close()
                } finally {
                    path.delete()
                }
                throw error
            }
        }
    }
}
