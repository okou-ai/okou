package ai.okou.android.chat

import ai.okou.android.designsystem.components.content.OkouCoverShape
import androidx.compose.material3.Text
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS")
internal class MessageResultTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun theLinkAloneDecidesWhichResultsLeadWithACover() {
        assertEquals(OkouCoverShape.Slide, fileResult("Pitch.pptx").kind.cover)
        assertEquals(OkouCoverShape.Document, fileResult("Report.pdf").kind.cover)
        assertEquals(OkouCoverShape.Document, fileResult("Letter.docx").kind.cover)
        assertEquals(OkouCoverShape.Page, fileResult("index.html").kind.cover)
        for (name in listOf("Budget.xlsx", "rows.csv", "notes.md", "bundle.zip", "voice.mp3")) {
            val result = fileResult(name)
            assertNull(name, result.kind.cover)
            assertFalse(name, result.isPicture)
        }
        assertTrue(fileResult("photo.png").isPicture)
        assertTrue(fileResult("clip.mp4").isPicture)
    }

    @Test
    fun theDetailNamesTheKindTheFormatAndTheSize() {
        val site = websiteMessageResult("lumina.okou.app")
        compose.setContent {
            Text(fileResult("Pitch.pptx").detail("Pitch", 2_300_000))
            Text(fileResult("Report.pdf").detail("Report"))
            Text(site.detail("Lumina"))
            Text(site.detail("lumina.okou.app"))
        }
        for (detail in
            listOf("Slides · PPTX · 2.3 MB", "PDF", "Website · lumina.okou.app", "Website")) {
            compose.onNodeWithText(detail).assertExists()
        }
    }

    @Test
    @Config(qualifiers = "de-rDE")
    fun translatedDetailsKeepTheFileFormatAndUseTheHostOnlyForWebsites() {
        val host = "lumina.okou.app"
        compose.setContent {
            Text(fileResult("Pitch.Pptx").detail("Pitch"))
            Text(fileResult("Letter.docx").detail("Letter"))
            Text(fileResult("Budget.xlsx", host = host).detail("Budget"))
            Text(fileResult("index", "text/html; charset=utf-8", host).detail("Lumina"))
        }
        for (detail in
            listOf("Folien · PPTX", "Dokument · DOCX", "Tabelle · XLSX", "Website · $host")) {
            compose.onNodeWithText(detail).assertExists()
        }
    }
}
