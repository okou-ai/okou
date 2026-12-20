package ai.okou.android.remotedevices

import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val RecordLimit = 16384
private const val TagBytes = 16

// Installed V3 hosts predating signed stream grants use the paired protocol in
// docs/node-tunnel-protocol.md. Never negotiate this after a rejected grant.
internal suspend fun ComputerStream.pairRecords(
    pairingKey: String,
    purpose: String,
): ComputerStream {
    val pair =
        KeyPairGenerator.getInstance("EC")
            .apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }
            .generateKeyPair()
    val publicKey = pair.public as ECPublicKey
    val client =
        byteArrayOf(4) + publicKey.w.affineX.coordinate() + publicKey.w.affineY.coordinate()
    write(client)
    val host = read(65)
    require(host[0] == 4.toByte())
    val point =
        ECPoint(BigInteger(1, host.copyOfRange(1, 33)), BigInteger(1, host.copyOfRange(33, 65)))
    val remote =
        KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, publicKey.params))
    val secret =
        KeyAgreement.getInstance("ECDH").run {
            init(pair.private)
            doPhase(remote, true)
            generateSecret()
        }

    // RFC 5869 HKDF-SHA256 with the two ordered public keys bound to the stream purpose.
    val info = purpose.encodeToByteArray() + client + host
    val prk = hmac(Base64.getUrlDecoder().decode(pairingKey), secret)
    val tx = hmac(prk, info + 1.toByte())
    val rx = hmac(prk, tx + info + 2.toByte())
    val records = PairedStream(this, tx, rx)
    records.confirm()
    return records
}

private fun BigInteger.coordinate(): ByteArray {
    val encoded = toByteArray()
    val length = minOf(32, encoded.size)
    return encoded.copyInto(ByteArray(32), 32 - length, encoded.size - length)
}

private fun hmac(key: ByteArray, bytes: ByteArray): ByteArray =
    Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        doFinal(bytes)
    }

// One instance for each direction of one ephemeral ECDH handshake. The protocol assigns
// distinct keys, a single reader/writer and a new 96-bit nonce for every record, including
// confirmation. PairedStreamTest checks the counter against WebCrypto vectors.
private class RecordCipher(key: ByteArray, private val mode: Int) {
    private val keySpec = SecretKeySpec(key, "AES")
    // nosemgrep: kotlin.lang.security.gcm-detection.gcm-detection
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private var sequence = 0L

    fun apply(bytes: ByteArray, offset: Int = 0, size: Int = bytes.size): ByteArray {
        val nonce = ByteBuffer.allocate(12).putInt(0).putLong(sequence++).array()
        // nosemgrep: kotlin.lang.security.gcm-detection.gcm-detection
        cipher.init(mode, keySpec, GCMParameterSpec(TagBytes * 8, nonce))
        return cipher.doFinal(bytes, offset, size)
    }
}

internal class PairedStream(
    private val raw: ComputerStream,
    sendKey: ByteArray,
    receiveKey: ByteArray,
) : ComputerStream {
    private val tx = RecordCipher(sendKey, Cipher.ENCRYPT_MODE)
    private val rx = RecordCipher(receiveKey, Cipher.DECRYPT_MODE)
    private var buffer = byteArrayOf()
    private var offset = 0

    suspend fun confirm() {
        send(byteArrayOf(), 0, 0)
        require(receive().isEmpty())
    }

    private suspend fun receive(): ByteArray {
        val size = ByteBuffer.wrap(raw.read(2)).short.toInt() and 0xffff
        require(size in TagBytes..(RecordLimit + TagBytes))
        return rx.apply(raw.read(size))
    }

    override suspend fun read(size: Int): ByteArray {
        val result = ByteArray(size)
        var position = 0
        while (position < size) {
            if (offset == buffer.size) {
                buffer = receive()
                require(buffer.isNotEmpty())
                offset = 0
            }
            val count = minOf(size - position, buffer.size - offset)
            buffer.copyInto(result, position, offset, offset + count)
            position += count
            offset += count
        }
        return result
    }

    private suspend fun send(bytes: ByteArray, start: Int, count: Int) {
        val record = tx.apply(bytes, start, count)
        raw.write(
            ByteBuffer.allocate(2 + record.size)
                .putShort(record.size.toShort())
                .put(record)
                .array(),
        )
    }

    override suspend fun write(bytes: ByteArray) {
        for (start in bytes.indices step RecordLimit) {
            send(bytes, start, minOf(RecordLimit, bytes.size - start))
        }
    }
}
