package ai.okou.android.artifacts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
class LocalFilePreviewKindTest {
    @Test
    fun localFilePreviewKindClassifiesSupportedTypesAndExcludesUnpreviewableFiles() {
        val supported =
            listOf(
                LocalFilePreviewKind.Image to ("image/png" to "photo.png"),
                LocalFilePreviewKind.Image to ("application/octet-stream" to "photo.webp"),
                LocalFilePreviewKind.Pdf to ("application/pdf" to "deck.pdf"),
                LocalFilePreviewKind.Pdf to ("application/octet-stream" to "deck.pdf"),
                LocalFilePreviewKind.Video to ("video/mp4" to "clip.mp4"),
                LocalFilePreviewKind.Video to ("application/octet-stream" to "clip.webm"),
                LocalFilePreviewKind.Audio to ("audio/mpeg" to "voice.mp3"),
                LocalFilePreviewKind.Audio to ("application/octet-stream" to "voice.m4a"),
                LocalFilePreviewKind.Zip to ("application/zip" to "archive.zip"),
                LocalFilePreviewKind.Zip to ("application/octet-stream" to "archive.zip"),
                LocalFilePreviewKind.Zip to ("" to "backup.tar.gz"),
                LocalFilePreviewKind.Database to ("application/vnd.sqlite3" to "blob"),
                LocalFilePreviewKind.Database to ("application/x-sqlite3" to "blob"),
                LocalFilePreviewKind.Database to ("application/octet-stream" to "analytics.sqlite"),
                LocalFilePreviewKind.Database to ("" to "archive.sqlite3"),
                LocalFilePreviewKind.Database to ("application/octet-stream" to "cache.db"),
                LocalFilePreviewKind.Document to ("text/plain; charset=utf-8" to "notes.txt"),
                LocalFilePreviewKind.Document to ("text/plain" to "notes.db"),
                LocalFilePreviewKind.Document to ("text/plain" to "notes.pptx"),
                LocalFilePreviewKind.Pdf to ("APPLICATION/PDF; version=1.7" to "scan.zip"),
                LocalFilePreviewKind.Document to ("text/markdown" to "README.md"),
                LocalFilePreviewKind.Document to ("application/octet-stream" to "README.md"),
                LocalFilePreviewKind.Document to ("" to "README.md"),
                LocalFilePreviewKind.Document to ("application/json" to "payload.json"),
                LocalFilePreviewKind.Document to ("text/csv" to "table.csv"),
                LocalFilePreviewKind.Document to ("text/comma-separated-values" to "table.csv"),
                LocalFilePreviewKind.Document to ("text/tab-separated-values" to "table.tsv"),
                LocalFilePreviewKind.Document to ("application/octet-stream" to "trace.log"),
                LocalFilePreviewKind.Document to ("application/xml" to "config.xml"),
                LocalFilePreviewKind.Document to ("text/yaml" to "deploy.yaml"),
                LocalFilePreviewKind.Document to ("application/octet-stream" to "Main.kt"),
                LocalFilePreviewKind.Document to ("application/octet-stream" to "app.ts"),
                LocalFilePreviewKind.Document to ("application/octet-stream" to "Dockerfile"),
            )
        supported.forEach { (expected, input) ->
            assertEquals(input.second, expected, localFilePreviewKind(input.first, input.second))
        }

        val unsupported =
            listOf(
                "text/html" to "index.html",
                "application/zip" to "installer.apk",
                "application/vnd.openxmlformats-officedocument.presentationml.presentation" to
                    "slides.pptx",
                "application/octet-stream" to "blob.bin",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to
                    "report.docx",
            )
        unsupported.forEach { (mime, name) -> assertNull(name, localFilePreviewKind(mime, name)) }
    }
}
