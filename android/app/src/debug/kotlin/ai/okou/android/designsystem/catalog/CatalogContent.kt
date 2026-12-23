package ai.okou.android.designsystem.catalog

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.R as AppR
import ai.okou.android.chat.ConversationCodeActions
import ai.okou.android.chat.ConversationCodeBody
import ai.okou.android.chat.ConversationLinkActions
import ai.okou.android.chat.MarkdownBlocks
import ai.okou.android.chat.markdownBlocks
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.ChatCardActions
import ai.okou.android.designsystem.components.content.ChatCardButton
import ai.okou.android.designsystem.components.content.ChatCardButtonEmphasis
import ai.okou.android.designsystem.components.content.ChatCardHeader
import ai.okou.android.designsystem.components.content.ChatCardSummary
import ai.okou.android.designsystem.components.content.ChatCardSurface
import ai.okou.android.designsystem.components.content.OkouActionTile
import ai.okou.android.designsystem.components.content.OkouApprovalDetailRow
import ai.okou.android.designsystem.components.content.OkouApprovalLinkRow
import ai.okou.android.designsystem.components.content.OkouApprovalSection
import ai.okou.android.designsystem.components.content.OkouApprovalSheet
import ai.okou.android.designsystem.components.content.OkouApprovalStatusRow
import ai.okou.android.designsystem.components.content.OkouApprovalTone
import ai.okou.android.designsystem.components.content.OkouCoverShape
import ai.okou.android.designsystem.components.content.OkouImageStack
import ai.okou.android.designsystem.components.content.OkouMediaThumbnail
import ai.okou.android.designsystem.components.content.OkouPreviewState
import ai.okou.android.designsystem.components.content.OkouResultCard
import ai.okou.android.designsystem.components.content.OkouResultTile
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.feature.remotedevices.R as RemoteDevicesR
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * The Content page, mirroring iOS `OkouCatalogContentPage` section for section: Markdown, the chat
 * card summary that opens the approval sheet, the transcript card, media tiles and results in the
 * transcript. Cards, tiles and results are Okou's branded surfaces on Material `OutlinedCard`; the
 * sheet, its top bar and the buttons are themed Material.
 */
@Composable
internal fun CatalogContent() {
    var showsApprovalSheet by rememberSaveable { mutableStateOf(false) }
    val open = LocalCatalogOpen.current
    OkouCatalogPage(CatalogPage.Content) {
        OkouCatalogSection("Markdown", source = "Okou") {
            val blocks = remember {
                markdownBlocks(ContentMarkdownSample, interactiveLinks = true, showCode = true)
            }
            MarkdownBlocks(
                blocks = blocks,
                style = MaterialTheme.typography.bodyLarge,
                focusPrefix = "catalog-markdown",
                links = CatalogLinks,
                code = CatalogCode,
            )
        }
        OkouCatalogSection(
            "Chat card summary & approval sheet",
            source = "Okou, over Material 3 · ModalBottomSheet",
        ) {
            ChatCardSummary(
                title = "Remote access",
                icon = RemoteDevicesR.drawable.ic_terminal,
                subtitle = "staging Mac",
                status = "Review access",
                onClick = { showsApprovalSheet = true },
            )
            ChatCardSummary(
                title = "Access allowed",
                icon = UiR.drawable.okou_ic_check,
                subtitle = "staging Mac",
                status = null,
            )
            ChatCardSummary(
                title = "Run paused",
                icon = UiR.drawable.okou_ic_circle_pause,
                subtitle = "Resume anytime.",
                status = null,
                showsDisclosure = false,
            )
            CatalogPageLink(CatalogPage.ChatCards) { open(CatalogPage.ChatCards) }
        }
        OkouCatalogSection("Transcript card", source = "Okou") {
            ChatCardSurface {
                Column(
                    Modifier.padding(horizontal = OkouSpace.lg, vertical = OkouSpace.md),
                    verticalArrangement = Arrangement.spacedBy(OkouSpace.md),
                ) {
                    ChatCardHeader("Quarterly update for the board", UiR.drawable.okou_ic_mail) {
                        Text("To: board@example.com")
                        Text("Draft · waiting for you")
                    }
                    ChatCardActions {
                        ChatCardButton(
                            "Send",
                            onClick = {},
                            emphasis = ChatCardButtonEmphasis.Primary,
                        )
                        ChatCardButton("Discard", onClick = {}, destructive = true)
                    }
                }
            }
        }
        OkouCatalogSection("Media tiles", source = "Okou") {
            Row(horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
                OkouActionTile("Camera", AppR.drawable.ic_photo_camera, onClick = {})
                OkouMediaThumbnail(
                    painterResource(AppR.drawable.avatar_texture_drop_lightblue_blue),
                    isSelected = true,
                )
                OkouMediaThumbnail(
                    painterResource(AppR.drawable.avatar_texture_loop_yellow_orange),
                    isSelected = false,
                )
            }
        }
        OkouCatalogSection("Results in the transcript", source = "Okou") { ResultStyles() }
    }
    if (showsApprovalSheet) {
        ApprovalSheetSpecimen(onDismiss = { showsApprovalSheet = false })
    }
}

/** iOS `approvalSheetSpecimen`: the remote access details with its pinned actions. */
@Composable
internal fun ApprovalSheetSpecimen(onDismiss: () -> Unit) {
    OkouApprovalSheet(
        title = "Access details",
        closeLabel = stringResource(UiR.string.updates_close),
        onDismissRequest = onDismiss,
        footer = {
            OkouActionButton(
                label = "Allow in this chat",
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
                isCompact = false,
            )
            OkouActionButton(
                label = "Revoke access",
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
                treatment = OkouActionTreatment.Outline,
                destructive = true,
                isCompact = false,
            )
        },
    ) {
        OkouApprovalSection {
            OkouApprovalStatusRow(
                "Access allowed in this chat",
                UiR.drawable.okou_ic_circle_check,
                tone = OkouApprovalTone.Success,
            )
        }
        OkouApprovalSection {
            OkouApprovalDetailRow("Host", "staging Mac")
            OkouApprovalDetailRow("Address", "staging@mac.example.com:22", monospaced = true)
            OkouApprovalDetailRow("Access scope", "This host · This chat only")
        }
        OkouApprovalSection { OkouApprovalLinkRow("Open on Web", onClick = onDismiss) }
    }
}

/** iOS `ResultStylesGallery`: every result style and state, from Okou and from the user. */
@Composable
private fun ColumnScope.ResultStyles() {
    val site = OkouPreviewState.Image(rememberCatalogCover(CatalogCover.Website))
    val slide = OkouPreviewState.Image(rememberCatalogCover(CatalogCover.Slide))
    ResultHeading("From Okou")
    ResultSample("Website, cover drawn from the live page") {
        OkouResultCard(
            title = "Page not found, but here is a map",
            detail = "Website · okou-404-options.sites.vm0.io",
            icon = UiR.drawable.okou_ic_language,
            cover = site,
            onClick = {},
        )
    }
    ResultSample("Slides: the first slide fills the 16:9 cover") {
        OkouResultCard(
            title = "Quarterly review",
            detail = "Slides · PPTX · 2.3 MB",
            icon = UiR.drawable.okou_ic_slideshow,
            cover = slide,
            shape = OkouCoverShape.Slide,
            onClick = {},
        )
    }
    ResultSample("A 4:3 deck: the whole slide, centered in the 16:9 cover") {
        OkouResultCard(
            title = "Board update",
            detail = "Slides · KEY · 4.1 MB",
            icon = UiR.drawable.okou_ic_slideshow,
            cover = OkouPreviewState.Image(rememberCatalogCover(CatalogCover.ClassicSlide)),
            shape = OkouCoverShape.Slide,
            onClick = {},
        )
    }
    ResultSample("Document, cover is the top of the first page") {
        OkouResultCard(
            title = "Launch plan",
            detail = "PDF · 1.1 MB",
            icon = UiR.drawable.okou_ic_description,
            cover = OkouPreviewState.Image(rememberCatalogCover(CatalogCover.Document)),
            shape = OkouCoverShape.Document,
            onClick = {},
        )
    }
    ResultSample("While a cover loads") {
        OkouResultCard(
            title = "Pricing page",
            detail = "Website · pricing.okou.app",
            icon = UiR.drawable.okou_ic_language,
            cover = OkouPreviewState.Loading,
            loadingLabel = "Loading preview",
        )
    }
    ResultSample("Cover could not load right now (tap to retry)") {
        OkouResultCard(
            title = "Brand guide",
            detail = "Tap to load preview",
            icon = UiR.drawable.okou_ic_description,
            cover = OkouPreviewState.Placeholder(UiR.drawable.okou_ic_description),
            onClick = {},
        )
    }
    ResultSample("Deleted or no access: the heading only") {
        OkouResultCard(
            title = "okou-share-popover-critique-0921",
            detail = "Website · No longer available",
            icon = UiR.drawable.okou_ic_language,
        )
    }
    ResultSample("A file with nothing to picture") {
        OkouResultCard(
            title = "results.csv",
            detail = "CSV · 18 KB",
            icon = ArtifactsR.drawable.ic_table_chart,
            onClick = {},
        )
    }
    ResultSample("Picture, whole and uncropped") { OkouResultTile(site) }
    ResultSample("Picture loading, and one that could not load") {
        OkouResultTile(OkouPreviewState.Loading, loadingLabel = "Loading preview")
        OkouResultTile(OkouPreviewState.Placeholder(UiR.drawable.okou_ic_download))
    }
    ResultSample("Video") { OkouResultTile(slide, isVideo = true) }
    ResultHeading("From the user")
    ResultSample("Four photos sent together") { CatalogImageStack(Modifier.align(Alignment.End)) }
    ResultSample("An attached picture and file, on the user's side") {
        Column(
            Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(OkouSpace.sm),
        ) {
            OkouResultTile(
                OkouPreviewState.Image(
                    painterResource(AppR.drawable.avatar_texture_loop_orange_amber),
                ),
            )
            OkouResultCard(
                title = "brief.docx",
                detail = "Document · DOCX · 84 KB",
                icon = UiR.drawable.okou_ic_description,
                modifier = Modifier.widthIn(max = UserFileCardWidth),
                onClick = {},
            )
        }
    }
}

/** Pictures sent in one message, as the product stacks them: its own tiles, three deep. */
@Composable
internal fun CatalogImageStack(modifier: Modifier = Modifier) {
    OkouImageStack(count = 4, modifier) { index ->
        OkouResultTile(OkouPreviewState.Image(painterResource(StackPictures[index])))
    }
}

private val StackPictures =
    listOf(
        AppR.drawable.avatar_texture_loop_orange_amber,
        AppR.drawable.avatar_texture_drop_lightblue_blue,
        AppR.drawable.avatar_texture_stripe_teal_pine,
    )

/** Gives the sample's link the color and target a message's has; the catalog opens nothing. */
private val CatalogLinks =
    ConversationLinkActions(open = { _, _ -> }, restoreKey = null, restored = {})

/** A group heading inside the results gallery, iOS's Headline. */
@Composable
private fun ResultHeading(text: String) {
    Text(
        text,
        Modifier.semantics { heading() },
        color = MaterialTheme.colorScheme.onSurface,
        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
    )
}

/** A result specimen: the iOS caption in muted Footnote, then the sample. */
@Composable
private fun ResultSample(caption: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
        Text(
            caption,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        content()
    }
}

/** The file card on the user's side: about two thirds of a phone's reading width. */
private val UserFileCardWidth = 280.dp

/** iOS `OkouCatalogSamples.markdown`. */
/** A code block draws its copy button only when it is given these; the sample opens no reader. */
private val CatalogCode =
    ConversationCodeBody(
        ConversationCodeActions(open = null, returning = null, restored = {}, feedback = {}),
        messageId = "catalog",
        index = 0,
        restoreReply = {},
    )

private const val ContentMarkdownSample =
    """### Content heading
Body text with **emphasis**, `inline code`, and a [content link](https://example.invalid).

> Quoted content uses supporting text and a neutral rule.

| Item | Status |
| --- | --- |
| Design tokens | Shared |
| Native geometry | Mobile |

```bash
✗ Hosted-site asset must carry a content hash in its file name
npm run build && npm run deploy
```
"""
