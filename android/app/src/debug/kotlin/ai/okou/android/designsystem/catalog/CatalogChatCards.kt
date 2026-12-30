package ai.okou.android.designsystem.catalog

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.R
import ai.okou.android.chat.ApprovalSummary
import ai.okou.android.chat.ConversationActionButtons
import ai.okou.android.chat.ConversationActionCard
import ai.okou.android.chat.ConversationActionContext
import ai.okou.android.chat.ConversationActionNote
import ai.okou.android.chat.ConversationActionSkeleton
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.ConversationLinkActions
import ai.okou.android.chat.ConversationNoteTone
import ai.okou.android.chat.ConversationResourceCard
import ai.okou.android.chat.ConversationResourceCardHeader
import ai.okou.android.chat.ConversationResourceCardTitle
import ai.okou.android.chat.ConversationResourceCardTrailingIcon
import ai.okou.android.chat.ExternalConversationActionBlock
import ai.okou.android.chat.MarkdownBlock
import ai.okou.android.chat.MarkdownBlocks
import ai.okou.android.chat.MarkdownParseHooks
import ai.okou.android.chat.classifyConversationActionUrl
import ai.okou.android.chat.classifyStandaloneConversationAction
import ai.okou.android.chat.markdownBlocks
import ai.okou.android.connectors.ConnectorBrandIcon
import ai.okou.android.connectors.ConnectorVisual
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.ChatCardSummary
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.state.rememberSavedBoolean
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * The Message cards & sheets page. iOS renders its live card fixture (`ChatCardsGallery`); this
 * page shows the same anatomy as static specimens on the shared parts the real cards use:
 * `ConversationActionCard` (iOS `ChatActionCard`), `ConversationResourceCard` (`ChatCardSurface`
 * with a `ChatCardSummary` heading), status tones, the summary that opens a detail sheet, code and
 * data blocks, and the image stack.
 */
@Composable
internal fun CatalogChatCards() {
    var showsSheet by rememberSavedBoolean()
    OkouCatalogPage(CatalogPage.ChatCards) {
        OkouCatalogSection("Account confirmation", source = "Okou") {
            var opened by remember { mutableStateOf<String?>(null) }
            val github = remember {
                ConnectorVisual.Brand(
                    ConnectorBrandIcon(
                        "https://static.vm0.io/platform/views/zero-page/components/settings/icons/github-4a739019d805.svg"
                            .toHttpUrl(),
                        invertInDarkMode = true,
                        scale = 1f,
                    ),
                )
            }
            val custom = remember {
                ConnectorVisual.Custom(
                    "75000000-0000-4000-8000-000000000010",
                    "Acme",
                    "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAACAAAAAgCAYAAABzenr0AAAAgUlEQVR4nO3WMQ7AIAwDQN7Q13bh7XTqUhUSm0CIFEuMOIdAastV7+a5SgISEBrwxgXwzVZAL1sAUpYCtFkCQGMKkIbMIESAtpxFDAFoKYPoAtgTofvOBbhfwRGPUFvODlcDRkNmhkMABIF0xvoYWdy5CeAPwfbE/SWzWglIgDvgAU1leYC8S7EDAAAAAElFTkSuQmCC",
                )
            }
            val links =
                ConversationLinkActions(
                    open = { link, _ -> opened = (link as ConversationLink.Web).url.encodedPath },
                    restoreKey = null,
                    restored = {},
                )
            opened?.let { Text("Local preview · $it") }
            val samples = remember {
                val context = ConversationActionContext("75000000-0000-4000-8000-000000000000")
                val base = "/actions/75000000-0000-4000-8000-00000000000"
                val hooks =
                    MarkdownParseHooks(
                        classifyAction = { url, _, _ ->
                            classifyConversationActionUrl(url, context)
                        },
                        standaloneParagraphAction = ::classifyStandaloneConversationAction,
                    )
                markdownBlocks(
                        listOf(
                                "[Use the **second** GitHub account](${base}1)",
                                "${base}2",
                                "[Missing logo](${base}3)",
                                "${base}4",
                                "${base}5",
                            )
                            .joinToString("\n\n"),
                        interactiveLinks = true,
                        parseHooks = hooks,
                    )
                    .filterIsInstance<MarkdownBlock.Paragraph>()
            }
            for (sample in samples) {
                val slot = sample.content.actions.singleOrNull() ?: continue
                val action = slot.payload as? ExternalConversationActionBlock.Approval ?: continue
                if (slot.retainsLabel) Text(sample.content.text.subSequence(0, slot.start))
                ApprovalSummary(
                    action,
                    links,
                    action.id,
                    visual =
                        when (action.id.last()) {
                            '1' -> github
                            '2' -> custom
                            else -> null
                        },
                    status =
                        when (action.id.last()) {
                            '4' -> stringResource(R.string.chat_approval_expired)
                            '5' -> stringResource(R.string.chat_approval_completed)
                            else -> null
                        },
                )
            }
        }
        OkouCatalogSection("Action cards", source = "Okou") {
            ConversationActionCard(
                title = null,
                titleText = "Shell access on staging Mac",
                icon = UiR.drawable.okou_ic_terminal,
                details = {
                    Text("Run the build")
                    Text("Check the desktop to continue")
                },
            ) {
                ConversationActionButtons {
                    OkouActionButton("Allow for 1 hour", onClick = {})
                    OkouActionButton(
                        "Deny",
                        onClick = {},
                        treatment = OkouActionTreatment.Outline,
                        destructive = true,
                    )
                }
            }
            CatalogSampleLabel("Without a mark, and with a third action")
            ConversationActionCard(
                title = null,
                titleText = "Connect Google Calendar",
                details = { Text("Okou reads your events to plan the week.") },
            ) {
                ConversationActionButtons {
                    OkouActionButton("Connect", onClick = {})
                    OkouActionButton(
                        "Not now",
                        onClick = {},
                        treatment = OkouActionTreatment.Outline,
                    )
                    OkouActionButton("Details", onClick = {}, treatment = OkouActionTreatment.Text)
                }
            }
            CatalogSampleLabel("Working, and unavailable")
            ConversationActionCard(title = null, titleText = "Reset Codex usage") {
                ConversationActionButtons {
                    OkouActionButton("Resetting…", onClick = {}, pending = true)
                    OkouActionButton(
                        "Unavailable",
                        onClick = {},
                        enabled = false,
                        treatment = OkouActionTreatment.Outline,
                    )
                }
            }
        }
        OkouCatalogSection("Status lines", source = "Okou") {
            ConversationActionCard(title = null, titleText = "Remote access") {
                ConversationActionNote("Access allowed", tone = ConversationNoteTone.Success)
                ConversationActionNote(
                    "Waiting for the desktop",
                    tone = ConversationNoteTone.Warning,
                )
                ConversationActionNote("Couldn't reach the computer", error = true)
                ConversationActionNote("Follow-up sent")
            }
            CatalogSampleLabel("While the card reads its state")
            ConversationActionCard(title = null, titleText = "Checking access") {
                ConversationActionSkeleton(readScope = "catalog", testTag = "catalog-skeleton")
            }
        }
        OkouCatalogSection("Resource cards", source = "Okou") {
            ConversationResourceCard(onClick = {}) { content ->
                ConversationResourceCardHeader(
                    leading = { ResourceGlyph(UiR.drawable.okou_ic_account_tree) },
                    trailing = { ResourceChevron() },
                    modifier = content,
                ) {
                    ConversationResourceCardTitle("Morning digest")
                    Text("Every weekday at 8:00")
                }
            }
            ConversationResourceCard(onClick = {}) { content ->
                ConversationResourceCardHeader(
                    leading = { ResourceGlyph(UiR.drawable.okou_ic_mail) },
                    trailing = { ResourceChevron() },
                    modifier = content,
                ) {
                    ConversationResourceCardTitle("Quarterly update for the board")
                    Text("Draft · waiting for you")
                }
            }
        }
        OkouCatalogSection(
            "Summaries & detail sheets",
            source = "Okou, over Material 3 · ModalBottomSheet",
        ) {
            ChatCardSummary(
                title = "Remote access",
                icon = UiR.drawable.okou_ic_terminal,
                subtitle = "staging Mac",
                status = "Review access",
                onClick = { showsSheet = true },
            )
            ChatCardSummary(
                title = "Connector policy",
                icon = UiR.drawable.okou_ic_plug,
                subtitle = "Gmail · Send email",
                status = "Ask every time",
                wrapsDetails = true,
            )
        }
        OkouCatalogSection("Code & data blocks", source = "Okou") {
            val blocks = remember { markdownBlocks(CodeSample, showCode = true) }
            MarkdownBlocks(
                blocks = blocks,
                style = MaterialTheme.typography.bodyLarge,
                focusPrefix = "catalog-code",
            )
        }
        OkouCatalogSection("Pictures in a message", source = "Okou") { CatalogImageStack() }
    }
    if (showsSheet) {
        ApprovalSheetSpecimen(onDismiss = { showsSheet = false })
    }
}

@Composable
private fun ResourceChevron() =
    ConversationResourceCardTrailingIcon(UiR.drawable.okou_ic_chevron_right)

/** A resource card's leading glyph: iOS `ChatCardHeader`'s 16 dp muted mark. */
@Composable
private fun ResourceGlyph(@DrawableRes icon: Int) {
    Icon(
        painterResource(icon),
        contentDescription = null,
        modifier = Modifier.size(OkouIconSize.inline),
        tint = LocalOkouColors.current.tokens.mutedForeground,
    )
}

private const val CodeSample =
    """```bash
npm run build && npm run deploy
```

| Item | Status |
| --- | --- |
| Design tokens | Shared |
| Native geometry | Mobile |
"""
