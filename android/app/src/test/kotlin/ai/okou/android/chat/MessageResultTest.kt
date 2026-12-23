package ai.okou.android.chat

import ai.okou.android.designsystem.components.content.OkouCoverShape
import androidx.compose.material3.Text
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS")
class MessageResultTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun theLinkAloneDecidesWhichResultsLeadWithACover() {
        assertEquals(OkouCoverShape.Slide, fileResult("Pitch.pptx").kind.cover)
        assertEquals(OkouCoverShape.Document, fileResult("Report.pdf").kind.cover)
        assertEquals(OkouCoverShape.Document, fileResult("Letter.docx").kind.cover)
        assertEquals(OkouCoverShape.Page, fileResult("index.html").kind.cover)
        for (name in listOf("Budget.xlsx", "rows.csv", "notes.md", "bundle.zip", "voice.mp3")) {
            assertNull(name, fileResult(name).kind.cover)
        }
        assertTrue(fileResult("photo.png").isPicture)
        assertTrue(fileResult("clip.mp4").isPicture)
    }

    @Test
    fun theDetailNamesTheKindTheFormatAndTheSize() {
        val site = MessageResult("lumina.okou.app", MessageResult.Kind.Website, "lumina.okou.app")
        compose.setContent {
            Text(fileResult("Pitch.pptx").detail("Pitch", 2_300_000))
            Text(fileResult("Report.pdf").detail("Report"))
            Text(site.detail("Lumina"))
            Text(site.detail("lumina.okou.app"))
        }
        for (detail in
            listOf(
                "Slides · PPTX · 2.3 MB",
                "PDF",
                "Website · lumina.okou.app",
                "Website",
            )) {
            compose.onNodeWithText(detail).assertExists()
        }
    }
}
