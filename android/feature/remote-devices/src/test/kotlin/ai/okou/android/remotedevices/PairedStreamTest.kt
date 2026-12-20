package ai.okou.android.remotedevices

import javax.crypto.AEADBadTagException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

internal class PairedStreamTest {
    // WebCrypto AES-GCM fixtures for sequential 96-bit IVs 0, 1, 2, with empty AAD and a
    // 128-bit tag. The confirmed record is empty. The next two both carry "hello".
    private val send = ByteArray(32) { it.toByte() }
    private val receive = ByteArray(32) { (32 + it).toByte() }
    private val confirm = "0010559efde882f944036ca918de8b47b2f7"
    private val first = "0015638e04d31683d9e84e12a7141876662f0d6b5b4985"
    private val second = "001550352a9d8af96f7dd3cfa2dfd93c680792ebbf0feb"

    @Test
    fun independentSequencedRecordsMatchWebCryptoAcrossReadBoundaries() = runTest {
        val wire = WireFixture((confirm + first + second).hexToByteArray())
        val session = PairedStream(wire, send, receive)
        session.confirm()
        repeat(2) { session.write("hello".encodeToByteArray()) }
        assertArrayEquals(
            ("0010f05d76ae4ab99fe5a6f69b3148c2363d" +
                    "00157db3d3902b668586cf2edee656e1ea5fe36d7bf3d1" +
                    "0015a1144211dbe4f5e1a11f111e370f40329f6e739257")
                .hexToByteArray(),
            wire.sent,
        )
        assertEquals("hellohe", session.read(7).decodeToString())
        assertEquals("llo", session.read(3).decodeToString())
    }

    @Test
    fun rejectsAnOutOfSequenceRecordBeforeExposingBytes() = runTest {
        val wire = WireFixture((confirm + second).hexToByteArray())
        val session = PairedStream(wire, send, receive)
        session.confirm()
        assertTrue(runCatching { session.read(1) }.exceptionOrNull() is AEADBadTagException)
    }
}
