package ai.okou.android.remotedevices

import java.util.concurrent.atomic.AtomicLong

internal data class DesktopStatistics(
    val framesPerSecond: Long,
    val download: Long,
    val upload: Long,
    val path: DesktopPath?,
)

/** Count the desktop payload only. Rendering, the receive loop and user input run independently. */
internal class DesktopMeter(private val stream: ComputerStream, private var start: Long) :
    ComputerStream {
    private val frames = AtomicLong()
    private val received = AtomicLong()
    private val sent = AtomicLong()

    override suspend fun read(size: Int): ByteArray =
        stream.read(size).also { received.addAndGet(it.size.toLong()) }

    override suspend fun write(bytes: ByteArray) {
        stream.write(bytes)
        sent.addAndGet(bytes.size.toLong())
    }

    fun rendered() {
        frames.incrementAndGet()
    }

    fun sample(now: Long, path: DesktopPath?): DesktopStatistics {
        val elapsed = (now - start).coerceAtLeast(1)
        start = now
        fun rate(counter: AtomicLong) = counter.getAndSet(0) * 1000 / elapsed
        return DesktopStatistics(rate(frames), rate(received), rate(sent), path)
    }
}
