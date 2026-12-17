package ai.okou.android.artifacts

import ai.okou.android.api.SignedTransferClient
import android.content.Context
import coil3.disk.DiskCache
import java.io.Closeable
import java.io.File
import okhttp3.HttpUrl

const val MAX_ZIP_BYTES = 32L * 1024 * 1024

/** Session-owned transfers and pins; the application-owned ZIP disk cache outlives this owner. */
class ArtifactZipFiles(
    diskCache: () -> DiskCache,
    createReadFile: () -> File,
    transfers: SignedTransferClient,
    maxFileBytes: Long = MAX_ZIP_BYTES,
) : Closeable {
    constructor(
        context: () -> Context,
        transfers: SignedTransferClient,
        maxFileBytes: Long = MAX_ZIP_BYTES,
    ) : this(
        diskCache = { (context().applicationContext as ArtifactMediaHost).zipDiskCache },
        createReadFile = {
            (context().applicationContext as ArtifactMediaHost).createZipReadFile()
        },
        transfers = transfers,
        maxFileBytes = maxFileBytes,
    )

    private val pinned =
        PinnedDiskFiles(
            diskCache = diskCache,
            createReadFile = createReadFile,
            transfers = transfers,
            maxFileBytes = maxFileBytes,
            closeMessage = "ZIP owner closed",
        )

    suspend fun <T> withFile(
        url: HttpUrl,
        version: String?,
        cachedOnly: Boolean = false,
        use: suspend (ArtifactZipFile) -> T,
    ): T? = pinned.withFile(url = url, version = version, cachedOnly = cachedOnly, use = use)

    override fun close() = pinned.close()
}
