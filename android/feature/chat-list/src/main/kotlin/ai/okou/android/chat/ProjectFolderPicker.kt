package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouFormActions
import ai.okou.android.OkouOutlinedTextField
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsRow
import ai.okou.android.SettingsSheetDescription
import ai.okou.android.SettingsSheetScroll
import ai.okou.android.WorkspaceSearchInput
import ai.okou.android.chat.ProjectFolderBrowser.Page.Read
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouGroupedItem
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouSectionHeader
import ai.okou.android.designsystem.components.statusandfeedback.OkouLoadErrorRow
import ai.okou.android.designsystem.components.statusandfeedback.OkouLoadingRow
import ai.okou.android.feature.chatlist.R
import androidx.annotation.StringRes
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.ensureActive

@Composable
internal fun FolderProblem(@StringRes message: Int, retry: (() -> Unit)? = null) {
    OkouLoadErrorRow(
        stringResource(message),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        onRetry = retry,
    )
}

@Composable
internal fun computerPage(browser: ProjectFolderBrowser, source: ProjectComputers?): EditorPage {
    val state = rememberLazyListState()
    val keyboard = LocalSoftwareKeyboardController.current
    return EditorPage(
        R.string.project_folder_choose_computer,
        scroll = SettingsSheetScroll.None,
        depth = 1,
    ) {
        val devices = source?.devices
        val query = browser.search.text.trim()
        val matches = devices.orEmpty().filter { it.name.contains(query, ignoreCase = true) }
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            WorkspaceSearchInput(
                browser.search,
                stringResource(R.string.project_folder_search),
                onClear = { browser.search.clearText() },
                modifier = Modifier.fillMaxWidth(),
            )
            LazyColumn(state = state) {
                if (source?.failed == true) {
                    item { FolderProblem(R.string.project_folder_load_computers, source.retry) }
                }
                when {
                    source == null ->
                        item {
                            SettingsSheetDescription(stringResource(R.string.project_folder_none))
                        }
                    devices == null ->
                        if (!source.failed)
                            item { OkouLoadingRow(stringResource(R.string.project_folder_loading)) }
                    devices.isEmpty() ->
                        item {
                            SettingsSheetDescription(stringResource(R.string.project_folder_none))
                        }
                    matches.isEmpty() ->
                        item {
                            SettingsSheetDescription(
                                stringResource(UiR.string.chat_search_no_results),
                            )
                        }
                    else ->
                        for (shared in listOf(false, true)) {
                            val group = matches.filter { it.shared == shared }
                            if (group.isEmpty()) continue
                            item {
                                OkouSectionHeader(
                                    stringResource(
                                        if (shared) R.string.project_folder_shared
                                        else R.string.project_folder_my,
                                    ),
                                    Modifier.padding(
                                        top = if (shared) 16.dp else 0.dp,
                                        bottom = 8.dp,
                                    ),
                                )
                            }
                            itemsIndexed(group, key = { _, it -> it.connectionId }) {
                                index,
                                computer ->
                                OkouGroupedItem(
                                    index,
                                    group.size,
                                    dividerInset = OkouListDefaults.DividerInsetWithLeading,
                                ) {
                                    SettingsRow(
                                        title = computer.name,
                                        leading = { ProjectComputerPicture(computer) },
                                        enabled = !computer.offline,
                                        value =
                                            if (computer.offline)
                                                stringResource(R.string.project_folder_offline)
                                            else null,
                                        onClick = {
                                            keyboard?.hide()
                                            browser.page =
                                                ProjectFolderBrowser.Page(
                                                    computer.connectionId,
                                                    computer.name,
                                                    null,
                                                )
                                        },
                                    )
                                }
                            }
                        }
                }
            }
        }
    }
}

@Composable
internal fun directoryPage(
    editor: ProjectCreationEditor,
    page: ProjectFolderBrowser.Page,
    source: ProjectComputers?,
    back: () -> Unit,
): EditorPage {
    val missing = source == null || source.removed(page.connectionId)
    val read = if (missing) Read.Revoked else page.read
    val pending = page.request
    val ready = source?.devices != null
    LaunchedEffect(page, pending, missing, ready) {
        if (missing) {
            page.revoke()
        } else if (pending != null && ready) {
            val result = source.list(page.connectionId, pending.path)
            ensureActive()
            page.complete(pending, result)
        }
        if (page.read == Read.Revoked && editor.folder?.connectionId == page.connectionId) {
            editor.revoked = true
        }
    }
    val listing = read?.listing
    val input = page.input.takeUnless { missing }
    val enabled = pending == null && ready && read != Read.Revoked
    val canSelect = enabled && page.selection != null
    val keyboard = LocalSoftwareKeyboardController.current
    val canOpen = enabled && input != null && input.text.isNotBlank()
    val open: () -> Unit = {
        if (canOpen) {
            keyboard?.hide()
            page.open(input.text.toString())
        }
    }
    val name =
        source?.devices?.firstOrNull { it.connectionId == page.connectionId }?.name ?: page.name
    return EditorPage(
        R.string.project_folder_choose,
        depth = 2,
        scroll = SettingsSheetScroll.None,
        actions = {
            OkouFormActions(
                cancelLabel = stringResource(UiR.string.okou_back),
                confirmLabel =
                    when {
                        input != null -> stringResource(R.string.project_folder_open)
                        listing != null ->
                            stringResource(
                                R.string.project_folder_select,
                                listing.path
                                    .substringAfterLast('/')
                                    .ifEmpty { "/" }
                                    .let {
                                        if (it.length <= 48) it
                                        else it.take(47).dropLastWhile(Char::isHighSurrogate) + "…"
                                    },
                            )
                        else -> null
                    },
                cancel = back,
                confirmEnabled = if (input != null) canOpen else canSelect,
                confirm = {
                    if (input != null) open()
                    else if (enabled) {
                        page.selection?.let {
                            editor.selectFolder(
                                ProjectFolder(page.connectionId, it.path, it.home, name),
                            )
                        }
                    }
                },
            )
        },
    ) {
        // A failed child keeps the parent listing. Reveal its retry row without resetting edits.
        val browseFailure = if (input == null) read as? Read.Failed else null
        key(listing?.path, browseFailure) {
            LazyColumn {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SettingsSheetDescription(name)
                        if (input != null) {
                            OkouOutlinedTextField(
                                input,
                                stringResource(R.string.project_folder_path),
                                readOnly = !enabled,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                                onKeyboardAction = { open() },
                            )
                        } else if (read != Read.Revoked) {
                            OkouGroupedItem(0, 1) {
                                FolderAddress(listing, enabled, page::edit) { page.open(it) }
                            }
                        }
                        if (read == Read.Revoked) {
                            FolderProblem(R.string.project_folder_access)
                        } else if (read is Read.Failed) {
                            FolderProblem(
                                read.reason.message(),
                                if (input == null) page::retry else null,
                            )
                        } else if (source?.failed == true && !ready) {
                            FolderProblem(R.string.project_folder_load_computers, source.retry)
                        } else if (pending != null) {
                            OkouLoadingRow(stringResource(R.string.project_folder_loading))
                        } else if (read is Read.Loaded && page.selection == null) {
                            FolderProblem(R.string.project_folder_invalid)
                        }
                    }
                }
                if (listing != null) {
                    listing.parent?.let { parent ->
                        item {
                            SettingsRow(
                                title = stringResource(R.string.project_folder_up),
                                leading = { SettingsIcon(UiR.drawable.okou_ic_arrow_upward) },
                                enabled = enabled,
                                onClick = { page.open(parent) },
                                showChevron = false,
                            )
                        }
                    }
                    if (listing.truncated)
                        item {
                            SettingsSheetDescription(
                                stringResource(R.string.project_folder_truncated),
                            )
                        }
                    else if (listing.children.isEmpty())
                        item {
                            SettingsSheetDescription(stringResource(R.string.project_folder_empty))
                        }
                    itemsIndexed(listing.children) { index, child ->
                        OkouGroupedItem(
                            index,
                            listing.children.size,
                            dividerInset = OkouListDefaults.DividerInsetWithLeading,
                        ) {
                            SettingsRow(
                                title = child.substringAfterLast('/'),
                                leading = { SettingsIcon(UiR.drawable.okou_ic_folder) },
                                enabled = enabled,
                                onClick = { page.open(child) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FolderAddress(
    listing: FolderRead.Listing?,
    enabled: Boolean,
    edit: () -> Unit,
    open: (String) -> Unit,
) {
    val path = listing?.path ?: "~"
    val home = listing?.home
    val components =
        remember(path, home) {
            generateSequence(path) { current ->
                    if (current == home || current == "/" || current == "~") null
                    else current.substringBeforeLast('/').ifEmpty { "/" }
                }
                .toList()
                .asReversed()
        }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).horizontalScroll(rememberScrollState(), reverseScrolling = true),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            components.forEachIndexed { index, component ->
                if (index > 0) SettingsIcon(UiR.drawable.okou_ic_chevron_right)
                val label =
                    if (component == home) "~"
                    else component.substringAfterLast('/').ifEmpty { "/" }
                if (component == path) Text(label, Modifier.padding(horizontal = 8.dp))
                else
                    OkouActionButton(
                        label,
                        { open(component) },
                        enabled = enabled,
                        treatment = OkouActionTreatment.Text,
                    )
            }
        }
        IconButton(onClick = edit, enabled = enabled) {
            Icon(
                painterResource(UiR.drawable.okou_ic_pencil),
                stringResource(R.string.project_folder_path),
            )
        }
    }
}

@StringRes
private fun FolderRead.Failure.message() =
    when (this) {
        FolderRead.Failure.Access -> R.string.project_folder_access
        FolderRead.Failure.Offline -> R.string.project_folder_offline
        FolderRead.Failure.InvalidPath -> R.string.project_folder_invalid
        FolderRead.Failure.Denied -> R.string.project_folder_denied
        FolderRead.Failure.Missing -> R.string.project_folder_missing
        FolderRead.Failure.Disconnected -> R.string.project_folder_disconnected
        FolderRead.Failure.Unsupported -> R.string.project_folder_unsupported
    }
