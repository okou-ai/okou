package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.R
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.auth.LocalWorkspaceAccount
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.currentWindowSizeDp
import ai.okou.android.designsystem.components.actions.OkouFloatingIconButton
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.feature.workflows.R as WorkflowsR
import ai.okou.android.isAtLeastMediumWindowWidth
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.state.rememberSavedInt
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import kotlin.random.Random

// Keep each control's existing hover and keyboard focus treatment.
internal val ChatPressRipple = ripple(enableHoverIndication = false, enableFocusIndication = false)

@Composable
internal fun ConversationToolbarActionsButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    OkouFloatingIconButton(
        icon = UiR.drawable.okou_ic_more_vert,
        contentDescription = stringResource(UiR.string.chat_actions),
        onClick = onClick,
        modifier = modifier,
    )
}

@Composable
internal fun ConversationToolbarActions(
    threadId: String?,
    actionState: State<ConversationToolbarActionState>,
    onManage: ((restoreFocus: Boolean) -> Unit)? = null,
    restoreManageFocusKey: Any? = null,
    onManageFocusRestored: () -> Unit = {},
    openResources: ((restoreFocus: Boolean) -> Unit)? = null,
    openAutomations: ((restoreFocus: Boolean) -> Unit)? = null,
    openBrowser: (() -> Unit)? = null,
    actionsFocus: FocusRequester? = null,
    onFind: ((restoreFocus: Boolean) -> Unit)? = null,
    canShare: () -> Boolean = { false },
    onShare: ((restoreFocus: Boolean) -> Unit)? = null,
    dismissToken: Int = 0,
) {
    val actions by actionState
    val canManage = actions.canManage && onManage != null
    if (
        !canManage &&
            openResources == null &&
            openAutomations == null &&
            openBrowser == null &&
            onFind == null
    )
        return
    key(threadId) {
        var menu by remember { mutableStateOf(false) }
        LaunchedEffect(dismissToken) {
            if (dismissToken > 0) menu = false
        }
        val focus = actionsFocus ?: remember { FocusRequester() }
        val inputMode = LocalInputModeManager.current
        val latestOnManageFocusRestored by rememberUpdatedState(onManageFocusRestored)
        if (restoreManageFocusKey != null) {
            LaunchedWhenInteractive(restoreManageFocusKey) {
                focus.restoreFocusIfKeyboard(inputMode)
                latestOnManageFocusRestored()
            }
        }
        var keyboardFocused by remember { mutableStateOf(false) }
        var restoreFocus by remember { mutableStateOf(false) }
        Box {
            ConversationToolbarActionsButton(
                onClick = {
                    restoreFocus = keyboardFocused
                    menu = true
                },
                modifier =
                    Modifier.focusRequester(focus).onFocusChanged {
                        keyboardFocused = it.isFocused
                    },
            )
            // The chat's own tools follow iOS's group, before management actions.
            val tools =
                if (!menu) emptyList()
                else
                    listOfNotNull(
                        onFind?.let { find ->
                            WorkspaceMenuItem(
                                stringResource(R.string.conversation_find),
                                UiR.drawable.okou_ic_search,
                            ) {
                                menu = false
                                find(restoreFocus)
                                restoreFocus = false
                            }
                        },
                        openResources?.let { open ->
                            WorkspaceMenuItem(
                                stringResource(ArtifactsR.string.chat_resources),
                                UiR.drawable.okou_ic_grid_view,
                            ) {
                                menu = false
                                open(restoreFocus)
                                restoreFocus = false
                            }
                        },
                        openAutomations?.let { open ->
                            WorkspaceMenuItem(
                                stringResource(WorkflowsR.string.workflow_automations),
                                UiR.drawable.okou_ic_account_tree,
                            ) {
                                menu = false
                                open(restoreFocus)
                                restoreFocus = false
                            }
                        },
                        openBrowser?.let { open ->
                            WorkspaceMenuItem(
                                stringResource(R.string.conversation_open_browser),
                                UiR.drawable.okou_ic_language,
                            ) {
                                menu = false
                                open()
                            }
                        },
                    )
            val share =
                onShare
                    ?.takeIf { menu && canShare() }
                    ?.let { share ->
                        WorkspaceMenuItem(
                            stringResource(R.string.conversation_share_chat),
                            UiR.drawable.okou_ic_share,
                        ) {
                            menu = false
                            share(restoreFocus)
                            restoreFocus = false
                        }
                    }
            val management =
                onManage
                    ?.takeIf { menu && actions.canManage }
                    ?.let { manage ->
                        WorkspaceMenuItem(
                            stringResource(UiR.string.chat_manage),
                            UiR.drawable.okou_ic_sliders_horizontal,
                            enabled = !actions.busy,
                        ) {
                            menu = false
                            manage(restoreFocus)
                            restoreFocus = false
                        }
                    }
            val primary = if (!menu) emptyList() else listOfNotNull(share, management)
            val entries = if (!menu) emptyList() else primary + tools
            val separators =
                if (primary.isNotEmpty() && tools.isNotEmpty()) setOf(primary.size) else emptySet()
            WorkspaceMenu(
                expanded = menu,
                items = entries,
                close = { menu = false },
                separatorsBefore = separators,
            )
        }
        LaunchedWhenInteractive(menu, restoreFocus) {
            if (!menu && restoreFocus) {
                restoreFocus = false
                focus.restoreFocusIfKeyboard(inputMode)
            }
        }
    }
}

/** The project a chat belongs to, under its title in the bar. */
@Composable
internal fun ConversationProjectSubtitle(project: String) {
    Text(
        project,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * iOS `NewChatTagline`: one of the greetings, by name when it is known, drawn for each new chat.
 */
@Composable
private fun newChatTagline(): String {
    val index by rememberSavedInt { Random.nextInt(TaglineDraws) }
    val name = LocalWorkspaceAccount.current?.firstName?.trim().orEmpty()
    if (name.isEmpty()) {
        val taglines = stringArrayResource(R.array.conversation_taglines)
        return taglines[index % taglines.size]
    }
    val taglines = stringArrayResource(R.array.conversation_taglines_named)
    return String.format(
        LocalConfiguration.current.locales[0],
        taglines[index % taglines.size],
        name,
    )
}

private const val TaglineDraws = 64

@Composable
internal fun NewConversationWelcome(modifier: Modifier = Modifier) {
    val window = currentWindowSizeDp()
    val wide = isAtLeastMediumWindowWidth(window.width)
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        // iOS NewChatGreeting: Okou's avatar over the tagline, stacked and centred, with the
        // Web's word-by-word entrance.
        ConversationGreeting(
            newChatTagline(),
            Modifier.testTag("new_chat_greeting")
                .fillMaxWidth()
                .layout { measurable, constraints ->
                    // A greeting is optional. Never leave just a slice of the avatar or title
                    // behind a growing composer.
                    val greeting =
                        measurable.measure(constraints.copy(maxHeight = Constraints.Infinity))
                    layout(greeting.width, minOf(constraints.maxHeight, greeting.height)) {
                        if (greeting.height <= constraints.maxHeight) greeting.placeRelative(0, 0)
                    }
                }
                .padding(horizontal = if (wide) OkouSpace.xxxl else OkouSpace.xxl)
                .padding(vertical = OkouSpace.md),
        )
    }
}
