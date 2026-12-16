package ai.okou.android.artifacts

import ai.okou.android.OkouApplication
import ai.okou.android.api.SignedTransferClient
import android.content.Context
import coil3.disk.DiskCache
import java.io.Closeable
import java.io.File
import okhttp3.HttpUrl

internal const val MAX_PDF_BYTES = 128L * 1024 * 1024

/** Session-owned transfers and pins; the application-owned PDF disk cache outlives this owner. */
internal class ArtifactPdfFiles(
    diskCache: () -> DiskCache,
    createReadFile: () -> File,
    transfers: SignedTransferClient,
    maxFileBytes: Long = MAX_PDF_BYTES,
) : Closeable {
    constructor(
        context: () -> Context,
        transfers: SignedTransferClient,
        maxFileBytes: Long = MAX_PDF_BYTES,
    ) : this(
        diskCache = { (context().applicationContext as OkouApplication).pdfDiskCache },
        createReadFile = { (context().applicationContext as OkouApplication).createPdfReadFile() },
        transfers = transfers,
        maxFileBytes = maxFileBytes,
    )

    private val pinned =
        PinnedDiskFiles(
            diskCache = diskCache,
            createReadFile = createReadFile,
            transfers = transfers,
            maxFileBytes = maxFileBytes,
            closeMessage = "PDF owner closed",
        )

    suspend fun <T> withFile(
        url: HttpUrl,
        version: String?,
        cachedOnly: Boolean = false,
        use: suspend (ArtifactPdfFile) -> T,
    ): T? = pinned.withFile(url = url, version = version, cachedOnly = cachedOnly, use = use)

    override fun close() = pinned.close()
}
