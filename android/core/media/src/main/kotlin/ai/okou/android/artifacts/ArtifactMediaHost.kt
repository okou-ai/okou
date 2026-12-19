package ai.okou.android.artifacts

import android.content.Context
import androidx.media3.common.Player
import coil3.disk.DiskCache
import java.io.File

/** Application-level media host boundary implemented by the composition root. */
interface ArtifactMediaHost {
    val pdfDiskCache: DiskCache
    val zipDiskCache: DiskCache

    fun createMediaPlayer(context: Context, video: Boolean): Player

    fun createImageReadFile(): File

    fun createPdfReadFile(): File

    fun createZipReadFile(): File

    fun createZipExtractDir(layerId: Long): File

    fun deleteZipExtractDirs(dirs: List<File>)
}
