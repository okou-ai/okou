package ai.okou.android.designsystem.catalog

import ai.okou.android.R
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.auth.WorkspaceHeaderLabel
import ai.okou.android.auth.WorkspaceLogo
import ai.okou.android.chat.ChatListBottomBar
import ai.okou.android.chat.ChatListFilter
import ai.okou.android.chat.SidebarRowContentPadding
import ai.okou.android.chat.chatRowShapes
import ai.okou.android.chat.icon
import ai.okou.android.chat.label
import ai.okou.android.chat.sidebarRow
import ai.okou.android.chat.sidebarRowColors
import ai.okou.android.chat.sidebarRowLine
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.OkouFloatingGroup
import ai.okou.android.designsystem.components.actions.OkouFloatingIconButton
import ai.okou.android.designsystem.components.actions.OkouFloatingSurface
import ai.okou.android.designsystem.components.identity.OkouProfileAvatar
import ai.okou.android.designsystem.components.listsandrows.OkouChatStatusColumn
import ai.okou.android.designsystem.components.listsandrows.OkouChatTrailing
import ai.okou.android.designsystem.components.listsandrows.OkouChatTrailingMark
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouAvatarSize
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.chatlist.R as ChatListR
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow

private data class CatalogWorkspace(val id: String, val name: String)

private val CatalogWorkspaces =
    listOf(
        CatalogWorkspace("catalog", "Max & Zoe, Inc"),
        CatalogWorkspace("catalog-2", "Okou Labs"),
    )

/** iOS `OkouCatalogSidebarPage`: the inbox header, its chat rows and the bottom bar. */
@Composable
internal fun CatalogSidebar() {
    OkouCatalogPage(CatalogPage.Sidebar) {
        OkouCatalogSection("Header", source = "Okou") { SidebarHeaderSample() }
        OkouCatalogSection("Chats", source = "Okou, on Material 3 · ListItem") {
            Column(Modifier.fillMaxWidth().background(LocalOkouColors.current.tokens.sidebar)) {
                SidebarChatSample(
                    "!45375 Sidebar entries open in one tap",
                    emoji = "✅",
                    unread = true,
                    trailing = OkouChatTrailing.Unread,
                )
                SidebarChatSample(
                    "Design tokens review",
                    emoji = null,
                    unread = false,
                    trailing = OkouChatTrailing.Working,
                )
            }
        }
        OkouCatalogSection("Bottom bar", source = "Okou, opaque in place of iOS glass") {
            // Account, the New Message capsule and search, flat and opaque inside one shared edge.
            ChatListBottomBar(
                Modifier.sidebarGround(),
                enabled = true,
                onClick = {},
                onLongClick = null,
                leading = {
                    OkouProfileAvatar(
                        "T",
                        OkouControl.minimumTarget,
                        Modifier.clip(CircleShape).clickable(role = Role.Button) {},
                    )
                },
                trailing = {
                    OkouFloatingIconButton(
                        UiR.drawable.okou_ic_search,
                        stringResource(R.string.chat_search_short),
                        onClick = {},
                    )
                },
            )
        }
    }
}

/** The inbox's own warm ground, which its floating controls have to stand out from. */
@Composable
private fun Modifier.sidebarGround(): Modifier =
    fillMaxWidth().background(LocalOkouColors.current.tokens.sidebar).padding(OkouSpace.md)

/**
 * The switcher (the workspace's logo in a flat round control with its name beside it, opening the
 * workspace list), then the chat list menu and the way back to the chat in one flat capsule, as the
 * app's header draws them.
 */
@Composable
private fun SidebarHeaderSample() {
    var workspace by remember { mutableStateOf(CatalogWorkspaces.first()) }
    var switcherOpen by remember { mutableStateOf(false) }
    var filterOpen by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf(ChatListFilter.Inbox) }
    Row(
        Modifier.sidebarGround(),
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) {
            Row(
                Modifier.clip(CircleShape)
                    .clickable(role = Role.Button) { switcherOpen = true }
                    .padding(end = OkouSpace.md),
                horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                WorkspaceHeaderLabel(
                    workspace.id,
                    workspace.name,
                    null,
                    OkouControl.minimumTarget,
                )
            }
            WorkspaceMenu(
                expanded = switcherOpen,
                items =
                    CatalogWorkspaces.map { choice ->
                        WorkspaceMenuItem(
                            choice.name,
                            selected = choice == workspace,
                            key = choice.id,
                            leading = {
                                WorkspaceLogo(choice.id, choice.name, null, OkouAvatarSize.menu)
                            },
                        ) {
                            workspace = choice
                            switcherOpen = false
                        }
                    },
                close = { switcherOpen = false },
                alignment = Alignment.Start,
            )
        }
        OkouFloatingGroup {
            Box {
                OkouFloatingSurface(
                    onClick = { filterOpen = true },
                    modifier = Modifier.size(OkouControl.minimumTarget),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painterResource(UiR.drawable.okou_ic_filter_list),
                            stringResource(R.string.chat_filter),
                            Modifier.size(OkouIconSize.standard),
                        )
                    }
                }
                WorkspaceMenu(
                    expanded = filterOpen,
                    items =
                        ChatListFilter.entries.map { choice ->
                            WorkspaceMenuItem(
                                stringResource(choice.label()),
                                icon = choice.icon(),
                                selected = filter == choice,
                            ) {
                                filter = choice
                                filterOpen = false
                            }
                        } +
                            listOf(
                                WorkspaceMenuItem(
                                    stringResource(R.string.chat_mark_all_read),
                                    R.drawable.ic_done_all,
                                ) {
                                    filterOpen = false
                                },
                                WorkspaceMenuItem(
                                    stringResource(ChatListR.string.chat_project_create),
                                    UiR.drawable.okou_ic_create_new_folder,
                                ) {
                                    filterOpen = false
                                },
                            ),
                    close = { filterOpen = false },
                    separatorsBefore =
                        setOf(ChatListFilter.entries.size, ChatListFilter.entries.size + 1),
                )
            }
            OkouFloatingSurface(
                onClick = {},
                modifier = Modifier.size(OkouControl.minimumTarget),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painterResource(MediaR.drawable.okou_ic_arrow_forward),
                        stringResource(R.string.chat_return),
                        Modifier.size(OkouIconSize.standard),
                    )
                }
            }
        }
    }
}

/** A chat as the inbox lists it: status column, one body line of title, one trailing mark. */
@Composable
private fun SidebarChatSample(
    title: String,
    emoji: String?,
    unread: Boolean,
    trailing: OkouChatTrailing,
) {
    ListItem(
        onClick = {},
        shapes = chatRowShapes(),
        colors = sidebarRowColors(),
        contentPadding = SidebarRowContentPadding,
        modifier = Modifier.sidebarRow(),
    ) {
        Row(
            Modifier.sidebarRowLine(),
            horizontalArrangement = Arrangement.spacedBy(OkouSpace.ten),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OkouChatStatusColumn(emoji)
            Text(
                title,
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (unread) FontWeight.Medium else null,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            OkouChatTrailingMark(trailing)
        }
    }
}
