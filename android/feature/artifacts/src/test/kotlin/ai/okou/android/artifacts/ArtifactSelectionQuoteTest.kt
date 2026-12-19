package ai.okou.android.artifacts

import ai.okou.android.OkouTheme
import ai.okou.android.chat.ChatAttachmentReference
import androidx.activity.ComponentActivity
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextStyle
import androidx.core.net.toUri
import androidx.pdf.PdfRect
import androidx.pdf.selection.Selection
import androidx.pdf.selection.model.GoToLinkSelection
import androidx.pdf.selection.model.HyperLinkSelection
import androidx.pdf.selection.model.TextSelection
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h840dp",
    application = ArtifactsTestApplication::class,
)
class ArtifactSelectionQuoteTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun resolveQuoteMetadataExtractsCatalogArtifactIdentityAndFilenamePrecedence() {
        val id = "10000000-1000-4000-8000-000000000001"
        val item = ArtifactItem(id, "Item Title.md", ArtifactKind.File, null)
        val resource =
            ArtifactResource.File(
                url = "https://cdn.okou.io/report.md",
                name = "resource-name.md",
                type = "text/markdown",
                cover = null,
                fileId = "file-from-resource",
            )
        val info = ArtifactInfo(item, sourceChatId = TEST_CHAT_PERSONAL, resource = resource)

        // access.name takes priority over resource.name and item.title
        val withAccess =
            ArtifactPreviewState(
                id = id,
                item = item,
                info = info,
                access =
                    ArtifactAccess(
                        url = "https://cdn.okou.io/report.md".toHttpUrl(),
                        type = "text/markdown",
                        name = "access-name.md",
                        fileId = "file-from-access",
                    ),
            )
        assertEquals(
            ArtifactQuoteMetadata(
                fileId = "file-from-access",
                filenameSnapshot = "access-name.md",
                artifactId = id,
            ),
            withAccess.resolveQuoteMetadata(),
        )

        // Falls back to resource.name when access is absent or has blank name
        val withoutAccess = ArtifactPreviewState(id = id, item = item, info = info)
        assertEquals(
            ArtifactQuoteMetadata(
                fileId = "file-from-resource",
                filenameSnapshot = "resource-name.md",
                artifactId = id,
            ),
            withoutAccess.resolveQuoteMetadata(),
        )

        // Falls back to item.title when both access.name and resource.name are blank
        val blankNames =
            ArtifactPreviewState(
                id = id,
                item = item,
                info = info.copy(resource = resource.copy(name = "   ")),
                access =
                    ArtifactAccess(
                        url = "https://cdn.okou.io/report.md".toHttpUrl(),
                        type = "text/markdown",
                        name = "",
                        fileId = "file-from-access",
                    ),
            )
        assertEquals(
            ArtifactQuoteMetadata(
                fileId = "file-from-access",
                filenameSnapshot = "Item Title.md",
                artifactId = id,
            ),
            blankNames.resolveQuoteMetadata(),
        )
    }

    @Test
    fun resolveQuoteMetadataExtractsReferenceArtifactIdEvenWhenLinkSourceAbsent() {
        val link = "https://app.okou.ai/artifacts/ref-123"
        val preview =
            ArtifactPreviewState(
                id = link,
                item = ArtifactItem(link, "spec.pdf", ArtifactKind.Pdf, null),
                access =
                    ArtifactAccess(
                        url = "https://cdn.okou.io/spec.pdf".toHttpUrl(),
                        type = "application/pdf",
                        name = "spec.pdf",
                        linkSource = null,
                        fileId = "file-ref-1",
                        artifactId = "art-ref-1",
                    ),
            )
        assertEquals(
            ArtifactQuoteMetadata(
                fileId = "file-ref-1",
                filenameSnapshot = "spec.pdf",
                artifactId = "art-ref-1",
            ),
            preview.resolveQuoteMetadata(),
        )

        val fallbackLinkSource =
            preview.copy(
                access =
                    preview.access?.copy(
                        artifactId = null,
                        linkSource = ArtifactLinkSource.File("art-from-link-source"),
                    ),
            )
        assertEquals(
            ArtifactQuoteMetadata(
                fileId = "file-ref-1",
                filenameSnapshot = "spec.pdf",
                artifactId = "art-from-link-source",
            ),
            fallbackLinkSource.resolveQuoteMetadata(),
        )
    }

    @Test
    fun resolveQuoteMetadataSupportsChatAttachmentAndAuthenticatedFileWithoutArtifactId() {
        val attachmentId =
            ChatAttachmentReference("file-att-1", "notes.txt", "text/plain").attachmentPreviewId()
        val attachmentPreview =
            ArtifactPreviewState(
                id = attachmentId,
                item = ArtifactItem(attachmentId, "notes.txt", ArtifactKind.File, null),
                access =
                    ArtifactAccess(
                        url = "https://cdn.okou.io/notes.txt".toHttpUrl(),
                        type = "text/plain",
                        name = "notes.txt",
                        fileId = "file-att-1",
                    ),
            )
        assertEquals(
            ArtifactQuoteMetadata(
                fileId = "file-att-1",
                filenameSnapshot = "notes.txt",
                artifactId = null,
            ),
            attachmentPreview.resolveQuoteMetadata(),
        )

        val authFileLink = "https://app.okou.ai/api/web/file-url/file-auth-1"
        val authFilePreview =
            ArtifactPreviewState(
                id = authFileLink,
                item = ArtifactItem(authFileLink, "report.json", ArtifactKind.File, null),
                access =
                    ArtifactAccess(
                        url = "https://cdn.okou.io/report.json".toHttpUrl(),
                        type = "application/json",
                        name = "report.json",
                        fileId = "file-auth-1",
                    ),
            )
        assertEquals(
            ArtifactQuoteMetadata(
                fileId = "file-auth-1",
                filenameSnapshot = "report.json",
                artifactId = null,
            ),
            authFilePreview.resolveQuoteMetadata(),
        )
    }

    @Test
    fun resolveQuoteMetadataReturnsNullForPublishedExternalUnavailableOrIncompleteStates() {
        val nullPreview: ArtifactPreviewState? = null
        assertNull(nullPreview.resolveQuoteMetadata())

        val publishedLink = "https://a.okou.io/abc1234567.md"
        val published =
            ArtifactPreviewState(
                id = publishedLink,
                item = ArtifactItem(publishedLink, "public.md", ArtifactKind.File, null),
                access =
                    ArtifactAccess(
                        url = publishedLink.toHttpUrl(),
                        type = "text/markdown",
                        name = "public.md",
                        fileId = null,
                    ),
            )
        assertNull(published.resolveQuoteMetadata())

        val externalId = externalMediaPreviewId("https://cdn.example.com/photo.png")
        val external =
            ArtifactPreviewState(
                id = externalId,
                item = ArtifactItem(externalId, "photo.png", ArtifactKind.Image, null),
            )
        assertNull(external.resolveQuoteMetadata())

        val blankFileId =
            ArtifactPreviewState(
                id = "art-1",
                item = ArtifactItem("art-1", "doc.txt", ArtifactKind.File, null),
                access =
                    ArtifactAccess(
                        url = "https://cdn.okou.io/doc.txt".toHttpUrl(),
                        type = "text/plain",
                        name = "doc.txt",
                        fileId = "  ",
                    ),
            )
        assertNull(blankFileId.resolveQuoteMetadata())

        val blankName =
            ArtifactPreviewState(
                id = "art-2",
                item = ArtifactItem("art-2", " ", ArtifactKind.File, null),
                access =
                    ArtifactAccess(
                        url = "https://cdn.okou.io/doc.txt".toHttpUrl(),
                        type = "text/plain",
                        name = " ",
                        fileId = "file-2",
                    ),
            )
        assertNull(blankName.resolveQuoteMetadata())

        for (problem in
            listOf(ArtifactProblem.Denied, ArtifactProblem.Missing, ArtifactProblem.Unavailable)) {
            val unavailable =
                ArtifactPreviewState(
                    id = "art-unavail",
                    item = ArtifactItem("art-unavail", "doc.txt", ArtifactKind.File, null),
                    access =
                        ArtifactAccess(
                            url = "https://cdn.okou.io/doc.txt".toHttpUrl(),
                            type = "text/plain",
                            name = "doc.txt",
                            fileId = "file-unavail",
                        ),
                    problem = problem,
                )
            assertNull(unavailable.resolveQuoteMetadata())
        }
    }

    @Test
    fun pdfSelectedRawTextExtractsTextAndLinkSelectionsOnly() {
        val rect = listOf(PdfRect(0, 10f, 10f, 100f, 30f))
        assertEquals(
            "Plain PDF passage",
            pdfSelectedRawText(TextSelection("Plain PDF passage", rect)),
        )
        assertEquals(
            "Okou Docs",
            pdfSelectedRawText(HyperLinkSelection("https://okou.ai".toUri(), "Okou Docs", rect)),
        )
        assertEquals(
            "Section 2",
            pdfSelectedRawText(
                GoToLinkSelection(
                    GoToLinkSelection.Destination(1, 0f, 0f, 1f),
                    "Section 2",
                    rect,
                ),
            ),
        )
        val nonTextSelection =
            object : Selection {
                override val bounds: List<PdfRect> = rect
            }
        assertNull(pdfSelectedRawText(nonTextSelection))
        assertNull(pdfSelectedRawText(null))
    }

    @Test
    fun artifactServiceReferenceResolvePopulatesAccessArtifactIdEvenForSharedThreadSnapshot() =
        runTest {
            ArtifactsTestApi().use { api ->
                val ref = "ref-shared-snap"
                val fileUrl = api.server.url("/artifact-bytes/shared-doc.md").toString()
                api.onPath("/api/artifact-references/$ref") {
                    artifactJsonResponse(
                        """{
                          "artifactId": "art-snap-1",
                          "url": "$fileUrl",
                          "expiresAt": "2027-01-01T00:00:00.000Z",
                          "downloadUrl": "$fileUrl",
                          "downloadAllowed": true,
                          "sharedThreadSnapshot": true,
                          "filename": "shared-doc.md",
                          "contentType": "text/markdown",
                          "target": {"kind": "file", "id": "file-snap-1"}
                        }""",
                    )
                }

                val info = api.artifacts.info("https://app.okou.ai/artifacts/$ref")
                val access = checkNotNull(info.resolvedAccess)
                assertNull(access.linkSource)
                assertEquals("file-snap-1", access.fileId)
                assertEquals("art-snap-1", access.artifactId)
                assertEquals("shared-doc.md", access.name)

                val preview =
                    ArtifactPreviewState(
                        id = info.item.id,
                        item = info.item,
                        info = info,
                        access = access,
                    )
                assertEquals(
                    ArtifactQuoteMetadata(
                        fileId = "file-snap-1",
                        filenameSnapshot = "shared-doc.md",
                        artifactId = "art-snap-1",
                    ),
                    preview.resolveQuoteMetadata(api.artifacts::parseArtifact),
                )
            }
        }

    @Test
    fun artifactTextPreviewBodyWiresSelectionModifierAndResetsSelectionStateOnKeyChange() {
        val observedStates = mutableListOf<SelectionState>()
        val keyState = mutableStateOf("art-1")
        val markdownState = mutableStateOf<ArtifactMarkdownContent?>(null)
        val structuredState = mutableStateOf<ArtifactStructuredText?>(null)
        val truncationState = mutableStateOf<ArtifactTextTruncation?>(null)
        val fakeMarkdown =
            object : ArtifactMarkdownContent {
                override val revision: ByteString = "rev-1".encodeUtf8()
                override val images: List<Pair<String, ArtifactPreviewEntry>> = emptyList()
                override val hasInlineMedia: Boolean = false
                override val hasHtmlPreviews: Boolean = false

                override fun codeAt(target: ai.okou.android.chat.ConversationCodeTarget) = null

                @Composable
                override fun Content(style: TextStyle, actions: ArtifactDocumentActions?) {
                    Text("Markdown body", style = style)
                }
            }

        compose.setContent {
            OkouTheme {
                ArtifactTextPreviewBody(
                    text = "Plain truncated log line",
                    markdown = markdownState.value,
                    interactiveActive = true,
                    documentActions = null,
                    structured = structuredState.value,
                    truncation = truncationState.value,
                    selectionKey = keyState.value,
                    selectionModifier = { state ->
                        if (observedStates.lastOrNull() !== state) observedStates += state
                        Modifier.testTag("artifact_selection_hook")
                    },
                )
            }
        }

        // Plain text
        compose.onNodeWithTag("artifact_selection_hook").assertIsDisplayed()
        compose.onNodeWithText("Plain truncated log line").assertIsDisplayed()
        val firstState = observedStates.single()

        // Truncated plain text keeps notice outside SelectionContainer while keeping same state key
        compose.runOnIdle {
            truncationState.value = ArtifactTextTruncation(MAX_TEXT_BYTES, 900_000L)
        }
        compose.onNodeWithTag("artifact_text_truncation_notice").assertIsDisplayed()
        compose.onNodeWithTag("artifact_selection_hook").assertIsDisplayed()
        assertSame(firstState, observedStates.last())

        // Structured CSV/Code/JSON & Markdown all use the same hook
        compose.runOnIdle {
            truncationState.value = null
            structuredState.value =
                ArtifactStructuredText.Table(
                    formatLabel = "CSV",
                    rows = listOf(listOf("Metric", "Value"), listOf("Latency", "42ms")),
                )
        }
        compose.onNodeWithTag("artifact_selection_hook").assertIsDisplayed()
        compose.onNodeWithText("42ms").assertIsDisplayed()

        compose.runOnIdle {
            structuredState.value =
                ArtifactStructuredText.Code(
                    language = "kt",
                    label = "Kotlin",
                    displayText = "val answer = 42",
                    copyText = "val answer = 42",
                )
        }
        compose.onNodeWithText("val answer = 42").assertIsDisplayed()

        compose.runOnIdle {
            structuredState.value = ArtifactStructuredText.FormattedJson("{\n  \"ok\": true\n}")
        }
        compose.onNodeWithTag("artifact_json_preview").assertIsDisplayed()

        compose.runOnIdle {
            structuredState.value = null
            markdownState.value = fakeMarkdown
        }
        compose.onNodeWithText("Markdown body").assertIsDisplayed()

        // Changing selectionKey allocates a fresh SelectionState
        compose.runOnIdle { keyState.value = "art-2" }
        compose.waitForIdle()
        assertTrue(observedStates.size >= 2)
        assertNotSame(firstState, observedStates.last())
    }
}
