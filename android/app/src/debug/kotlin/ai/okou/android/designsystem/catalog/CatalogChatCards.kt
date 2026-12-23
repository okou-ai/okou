package ai.okou.android.designsystem.catalog

import ai.okou.android.chat.ConversationActionButtons
import ai.okou.android.chat.ConversationActionCard
import ai.okou.android.chat.ConversationActionNote
import ai.okou.android.chat.ConversationActionSkeleton
import ai.okou.android.chat.ConversationNoteTone
import ai.okou.android.chat.ConversationResourceCard
import ai.okou.android.chat.ConversationResourceCardHeader
import ai.okou.android.chat.ConversationResourceCardTitle
import ai.okou.android.chat.ConversationResourceCardTrailingIcon
import ai.okou.android.chat.MarkdownBlocks
import ai.okou.android.chat.markdownBlocks
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.ChatCardButton
import ai.okou.android.designsystem.components.content.ChatCardButtonEmphasis
import ai.okou.android.designsystem.components.content.ChatCardSummary
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.feature.remotedevices.R as RemoteDevicesR
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource

/**
 * The Message cards & sheets page. iOS renders its live card fixture (`ChatCardsGallery`); this
 * page shows the same anatomy as static specimens on the shared parts the real cards use:
 * `ConversationActionCard` (iOS `ChatActionCard`), `ConversationResourceCard` (`ChatCardSurface`
 * with a `ChatCardSummary` heading), status tones, the summary that opens a detail sheet, code and
 * data blocks, and the image stack.
 */
@Composable
internal fun CatalogChatCards() {
    var showsSheet by rememberSaveable { mutableStateOf(false) }
    OkouCatalogPage(CatalogPage.ChatCards) {
        OkouCatalogSection("Action cards", source = "Okou") {
            ConversationActionCard(
                title = null,
                titleText = "Shell access on staging Mac",
                icon = RemoteDevicesR.drawable.ic_terminal,
                details = {
                    Text("Run the build")
                    Text("Check the desktop to continue")
                },
            ) {
                ConversationActionButtons {
                    ChatCardButton(
                        "Allow for 1 hour",
                        onClick = {},
                        emphasis = ChatCardButtonEmphasis.Primary,
                    )
                    ChatCardButton("Deny", onClick = {}, destructive = true)
                }
            }
            CatalogSampleLabel("Without a mark, and with a third action")
            ConversationActionCard(
                title = null,
                titleText = "Connect Google Calendar",
                details = { Text("Okou reads your events to plan the week.") },
            ) {
                ConversationActionButtons {
                    ChatCardButton(
                        "Connect",
                        onClick = {},
                        emphasis = ChatCardButtonEmphasis.Primary,
                    )
                    ChatCardButton("Not now", onClick = {})
                    ChatCardButton(
                        "Details",
                        onClick = {},
                        emphasis = ChatCardButtonEmphasis.Detail,
                    )
                }
            }
            CatalogSampleLabel("Working, and unavailable")
            ConversationActionCard(title = null, titleText = "Reset Codex usage") {
                ConversationActionButtons {
                    ChatCardButton(
                        "Resetting…",
                        onClick = {},
                        emphasis = ChatCardButtonEmphasis.Primary,
                        pending = true,
                    )
                    ChatCardButton("Unavailable", onClick = {}, enabled = false)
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
                icon = RemoteDevicesR.drawable.ic_terminal,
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
