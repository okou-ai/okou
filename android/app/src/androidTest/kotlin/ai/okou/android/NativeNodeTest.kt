package ai.okou.android

import ai.okou.android.remotedevices.NodeProbe
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.*
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeNodeTest {
    // Temporary paired API 35 measurements for #60349. Keep the provider, grant and device fixed.
    @Test
    fun pairedTransferMeasurements() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val resolver = context.contentResolver
        val cache = File(context.cacheDir, "chat-attachments").apply { mkdirs() }
        val file = File.createTempFile("transfer", ".bin", cache)
        val uri =
            FileProvider.getUriForFile(context, "${context.packageName}.chat-attachments", file)
        val access = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val frame = ByteArray(65536) { it.toByte() }
        val large = 32 * 1024 * 1024
        try {
            context.grantUriPermission(
                context.packageName,
                uri,
                access or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
            )
            resolver.takePersistableUriPermission(uri, access)
            file.outputStream().use { stream -> repeat(large / frame.size) { stream.write(frame) } }

            fun sample(round: Int, mode: String, size: Int, cap: Int) {
                var calls = 0
                var checking = 0L
                var elapsed = 0L
                val upload = mode == "upload"
                fun grant() {
                    val start = System.nanoTime()
                    val current =
                        resolver.persistedUriPermissions.find {
                            it.uri == uri && it.isReadPermission
                        }
                    check(current != null && (!upload || current.isWritePermission))
                    checking += System.nanoTime() - start
                    calls++
                }
                val count = if (size < frame.size) 24 else 1
                repeat(count) {
                    val fd =
                        checkNotNull(resolver.openFileDescriptor(uri, if (upload) "rwt" else "r"))
                    var remaining = size
                    if (upload) {
                        ParcelFileDescriptor.AutoCloseOutputStream(fd).use { out ->
                            val start = System.nanoTime()
                            while (remaining > 0) {
                                val n = minOf(frame.size, remaining)
                                grant()
                                out.write(frame, 0, n)
                                remaining -= n
                            }
                            grant()
                            out.channel.force(true)
                            grant()
                            elapsed += System.nanoTime() - start
                        }
                    } else {
                        ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
                            val start = System.nanoTime()
                            var scratch: ByteArray? = null
                            while (remaining > 0) {
                                grant()
                                val limit = minOf(remaining, cap)
                                val bytes = scratch ?: ByteArray(limit)
                                val n =
                                    input.read(
                                        bytes,
                                        0,
                                        if (mode == "short") minOf(limit, 32768) else limit,
                                    )
                                grant()
                                check(n > 0)
                                scratch = if (n < bytes.size) bytes else null
                                val result = if (n < bytes.size) bytes.copyOf(n) else bytes
                                check(result.last() == (-1).toByte())
                                remaining -= n
                            }
                            elapsed += System.nanoTime() - start
                        }
                    }
                }
                Log.i(
                    "Transfer60349",
                    "round=$round mode=$mode size=$size cap=$cap count=$count calls=$calls grantNs=$checking totalNs=$elapsed",
                )
            }

            for (mode in listOf("read", "short", "upload")) {
                val sizes = if (mode == "short") listOf(large) else listOf(16384, large)
                for (size in sizes) {
                    for (round in 0..4) {
                        val limits = listOf(65536, 262144)
                        for (cap in if (round % 2 == 0) limits else limits.reversed()) {
                            sample(round, mode, size, cap)
                        }
                    }
                }
            }
        } finally {
            resolver.releasePersistableUriPermission(uri, access)
            context.revokeUriPermission(uri, access)
            file.delete()
        }
    }

    @Test
    fun viewerCancellationAndHostRestartKeepTheNativeTransportUsable() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withTimeout(60_000) {
            repeat(2) { assertEquals("protocol_error", NodeProbe.roundTrip(context)) }
        }
    }
}
