package ai.okou.android.artifacts

import ai.okou.android.*
import android.content.Context
import android.text.format.Formatter
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers.ClassParameter

@Config(qualifiers = "en-rUS-w320dp-h640dp-mdpi", fontScale = 2f)
internal class ArtifactZipDirectoryTest : ArtifactPreviewUiFixture() {
    private fun directory(size: Int): ZipArchiveIndex {
        val file = writeFile("directory-$size.zip", directoryZip(size))
        return (ZipArchiveReader.inspect(file) as ZipInspectResult.Ready).index
    }

    @Implements(Formatter::class)
    class CountingFormatter {
        companion object {
            var subtitles = 0

            @JvmStatic
            @Implementation
            fun formatShortFileSize(context: Context, bytes: Long): String {
                // "Body 1" through "Body 2000" exclude the archive summary's total.
                if (bytes in 6L..9L) subtitles++
                return Shadow.directlyOn(
                    Formatter::class.java,
                    "formatShortFileSize",
                    ClassParameter.from(Context::class.java, context),
                    ClassParameter.from(Long::class.java, bytes),
                )
            }
        }
    }

    @Test
    @Config(shadows = [CountingFormatter::class])
    fun openAndBroadFilterBoundFileRowsAndSubtitleFormattingToTheViewport() {
        val directories = listOf(25, 250, 2_000).map(::directory)
        var current by mutableStateOf(directories.first())
        lateinit var find: PreviewFindController
        CountingFormatter.subtitles = 0
        compose.setOkouContent {
            key(current.entries.size) {
                find = rememberPreviewFindController(current.entries.size)
                ArtifactZipArchiveBody(
                    current,
                    active = true,
                    onOpenEntry = {},
                    find = find,
                    modifier = Modifier.size(280.dp, 480.dp),
                )
            }
        }

        fun measure(phase: String): Int {
            val rows = compose.onAllNodes(hasText("item-", substring = true)).fetchSemanticsNodes()
            val calls = CountingFormatter.subtitles
            val sample =
                "Archive $phase, files=${current.entries.size}, rows=${rows.size}, subtitles=$calls"
            println(sample)
            assertTrue(sample, rows.size in 1..10)
            assertTrue(sample, calls in rows.size..(rows.size * 2))
            assertTrue(rows.all { it.size.height > 0 })
            return rows.size
        }

        val samples = directories.map { index ->
            if (index !== current) {
                compose.runOnIdle {
                    CountingFormatter.subtitles = 0
                    current = index
                }
            }
            val opened = measure("open")
            // Remove all rows first so a broad filter has to compose fresh file subtitles.
            compose.runOnIdle {
                find.open()
                find.commitQuery("absent")
            }
            waitTag("artifact_zip_empty_filter", 5_000)
            compose.runOnIdle {
                CountingFormatter.subtitles = 0
                find.commitQuery("item-")
            }
            waitIdle(5_000) {
                (find.status as? PreviewFindStatus.Filtered)?.matched == index.entries.size
            }
            val filtered = measure("filtered")
            val label = unmergedText("item-0003.txt").textLayoutResult().layoutInput.text
            assertTrue(label.spanStyles.any { it.start == 0 && it.end == 5 })
            opened to filtered
        }
        assertEquals(samples[1], samples[2])
    }

    @Test
    fun returningToAnOffscreenFilteredFileRevealsAndFocusesItsOriginalEntry() =
        compose.withKeyboardInput {
            val index = directory(250)
            val last = index.groups.last().entries.last()
            var returnKey by mutableStateOf<String?>(null)
            var opened = -1
            lateinit var find: PreviewFindController
            compose.setOkouContent {
                find = rememberPreviewFindController("zip")
                ArtifactZipArchiveBody(
                    index,
                    active = true,
                    onOpenEntry = { opened = it },
                    find = find,
                    returnFocusKey = returnKey,
                    onReturnFocusConsumed = { returnKey = null },
                )
            }
            compose.runOnIdle {
                find.open()
                find.commitQuery("dir2")
            }
            waitTag("artifact_zip_dir_dir2", 5_000)
            val row = tag("artifact_zip_entry_${last.index}")
            row.assertDoesNotExist()
            compose.runOnIdle { returnKey = last.key }
            waitIdle(5_000) { returnKey == null }
            row.assertIsDisplayed().assertIsFocused()

            // Paging can also return an entry hidden by the directory's filter.
            compose.runOnIdle { returnKey = index.entries.first().key }
            waitIdle(5_000) { returnKey == null }
            row.assertIsFocused().performClick()
            assertEquals(index.entries.lastIndex, opened)
        }
}
