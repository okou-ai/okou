package ai.okou.android.designsystem.catalog

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.R as AppR
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.core.markdown.R as MarkdownR
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.OkouFloatingIconButton
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.feature.chatlist.R as ChatListR
import ai.okou.android.feature.composer.R as ComposerR
import ai.okou.android.feature.conversation.R as ConversationR
import ai.okou.android.feature.remotedevices.R as RemoteDevicesR
import ai.okou.android.feature.settings.R as SettingsR
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * iOS `OkouCatalogIconographyPage`: the calibration of Okou's Lucide glyphs against the platform's
 * own controls (`OkouNativeIconComparison`), then every Lucide glyph Android ships at iOS's `large`
 * 24 dp. Android bundles no Material Symbols, so its calibration sets each glyph at Material's 24
 * dp icon size beside the size Okou gives the role.
 */
@Composable
internal fun CatalogIconography() {
    OkouCatalogPage(CatalogPage.Iconography) {
        NativeIconComparison()
        OkouCatalogSection("Lucide · native optical sizing", source = "Okou, at 24 dp") {
            LucideGrid()
        }
    }
}

/** iOS `OkouNativeIconComparison`, with Material 3's controls as the native column. */
@Composable
private fun NativeIconComparison() {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.lg)) {
        Text("Native icon calibration", style = MaterialTheme.typography.titleMedium)
        Text(
            "Material 3's controls and Okou's in the same row.",
            color = colors.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
            CalibrationRow(
                control = { Text("Control", style = MaterialTheme.typography.labelMedium) },
                native = { CalibrationHeader("Material 3") },
                okou = { CalibrationHeader("Okou") },
            )
            for ((name, icon) in CalibrationPairs) {
                CalibrationRow(
                    control = { Text(name, style = MaterialTheme.typography.bodyMedium) },
                    native = {
                        // Material 3 · IconButton at Material's 24 dp icon size.
                        IconButton(onClick = {}) {
                            Icon(
                                painterResource(icon),
                                contentDescription = "Material $name",
                                modifier = Modifier.size(MaterialIconSize),
                            )
                        }
                    },
                    okou = {
                        // Okou · OkouGlassControl's opaque stand-in, with the 20 dp toolbar glyph.
                        OkouFloatingIconButton(icon, "Okou $name", onClick = {})
                    },
                )
            }
        }
        CatalogSampleLabel("Material's 24 dp, then Okou's size for the role")
        Row(
            horizontalArrangement = Arrangement.spacedBy(OkouSpace.xl),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Accessory", style = MaterialTheme.typography.labelMedium)
            GlyphAt(UiR.drawable.okou_ic_chevron_right, MaterialIconSize)
            GlyphAt(UiR.drawable.okou_ic_chevron_right, OkouIconSize.accessory)
            Text("Stop", style = MaterialTheme.typography.labelMedium)
            GlyphAt(ComposerR.drawable.okou_ic_stop, MaterialIconSize)
            GlyphAt(ComposerR.drawable.okou_ic_stop, OkouIconSize.inline)
        }
        MenuComparison()
        Row(
            horizontalArrangement = Arrangement.spacedBy(OkouSpace.xl),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LabelRow("Material row", MaterialIconSize)
            LabelRow("Okou row", OkouIconSize.standard)
        }
    }
}

/** Material's own icon size, the native reference on Android. */
private val MaterialIconSize = 24.dp

private val CalibrationPairs =
    listOf(
        "search" to UiR.drawable.okou_ic_search,
        "settings" to UiR.drawable.okou_ic_settings,
        "plus" to UiR.drawable.okou_ic_add,
        "x" to UiR.drawable.okou_ic_close,
    )

/** iOS's grid: the control's name takes the room left, the two columns sit 20 dp apart. */
@Composable
private fun CalibrationRow(
    control: @Composable () -> Unit,
    native: @Composable () -> Unit,
    okou: @Composable () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.xl),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) { control() }
        Box(Modifier.width(CalibrationColumn), contentAlignment = Alignment.Center) { native() }
        Box(Modifier.width(CalibrationColumn), contentAlignment = Alignment.Center) { okou() }
    }
}

private val CalibrationColumn = 72.dp

@Composable
private fun CalibrationHeader(text: String) {
    Text(text, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center)
}

@Composable
private fun GlyphAt(@DrawableRes icon: Int, size: Dp) {
    Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(size))
}

@Composable
private fun LabelRow(title: String, iconSize: Dp) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GlyphAt(UiR.drawable.okou_ic_settings, iconSize)
        Text(title, style = MaterialTheme.typography.bodyLarge)
    }
}

/**
 * iOS's "Compare native / Okou menu": the app's anchored menu, Material 3 · DropdownMenu with
 * Okou's edge and Lucide glyphs.
 */
@Composable
private fun MenuComparison() {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OkouActionButton(
            label = "Open the menu",
            onClick = { expanded = true },
            treatment = OkouActionTreatment.Outline,
        )
        WorkspaceMenu(
            expanded = expanded,
            items =
                MenuExamples.map { (title, icon) ->
                    WorkspaceMenuItem(title, icon) { expanded = false }
                },
            close = { expanded = false },
            alignment = Alignment.Start,
        )
    }
}

private val MenuExamples =
    listOf(
        "Unpin chat" to ChatListR.drawable.okou_ic_keep_off,
        "Rename" to UiR.drawable.okou_ic_pencil,
        "Mute chat" to UiR.drawable.okou_ic_bell_off,
        "Archive chat" to ChatListR.drawable.okou_ic_archive,
    )

/** iOS's adaptive grid (92 dp minimum columns, 16 dp apart): each glyph over its name. */
@Composable
private fun LucideGrid() {
    CatalogAdaptiveGrid(LucideIcons, minColumn = 92.dp, rowSpacing = OkouSpace.lg) { (name, icon) ->
        Column(
            Modifier.fillMaxWidth().heightIn(min = 72.dp).clearAndSetSemantics {
                contentDescription = name
            },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(OkouSpace.sm),
        ) {
            GlyphAt(icon, OkouIconSize.large)
            Text(
                // Android does not break a word after its hyphens unless told where it may.
                name.replace("-", "-\u200B"),
                style = MaterialTheme.typography.labelSmall,
                textAlign = TextAlign.Center,
                color = LocalOkouColors.current.tokens.foreground,
            )
        }
    }
}

/** Every Lucide glyph Android ships (designsystem/foundations/icons.json), by Lucide name. */
private val LucideIcons: List<Pair<String, Int>> =
    listOf(
        "archive" to ChatListR.drawable.okou_ic_archive,
        "archive-restore" to ChatListR.drawable.okou_ic_unarchive,
        "arrow-down" to UiR.drawable.okou_ic_arrow_downward,
        "arrow-left" to UiR.drawable.okou_ic_arrow_back,
        "arrow-right" to MediaR.drawable.okou_ic_arrow_forward,
        "arrow-right-to-line" to UiR.drawable.okou_ic_arrow_right_to_line,
        "arrow-up" to UiR.drawable.okou_ic_arrow_upward,
        "arrow-up-right" to UiR.drawable.okou_ic_open_in_new,
        "audio-lines" to UiR.drawable.okou_ic_speech_to_text,
        "ban" to UiR.drawable.okou_ic_block,
        "bell" to UiR.drawable.okou_ic_notifications,
        "bell-off" to UiR.drawable.okou_ic_bell_off,
        "bot" to UiR.drawable.okou_ic_smart_toy,
        "brain" to UiR.drawable.okou_ic_memory,
        "calendar" to UiR.drawable.okou_ic_event,
        "camera" to UiR.drawable.okou_ic_photo_camera,
        "chart-column" to UiR.drawable.okou_ic_bar_chart,
        "chart-no-axes-combined" to UiR.drawable.okou_ic_monitoring,
        "check" to UiR.drawable.okou_ic_check,
        "check-check" to AppR.drawable.ic_done_all,
        "chevron-down" to UiR.drawable.okou_ic_expand_more,
        "chevron-right" to UiR.drawable.okou_ic_chevron_right,
        "chevron-up" to ArtifactsR.drawable.okou_ic_keyboard_arrow_up,
        "chevrons-up-down" to UiR.drawable.okou_ic_chevrons_up_down,
        "circle-alert" to UiR.drawable.okou_ic_circle_alert,
        "circle-check" to UiR.drawable.okou_ic_circle_check,
        "circle-minus" to UiR.drawable.okou_ic_circle_minus,
        "circle-pause" to UiR.drawable.okou_ic_circle_pause,
        "circle-stop" to ConversationR.drawable.okou_ic_stop_circle,
        "circle-user-round" to UiR.drawable.okou_ic_account_circle,
        "circle-x" to UiR.drawable.okou_ic_circle_x,
        "clock" to UiR.drawable.okou_ic_schedule,
        "cloud" to RemoteDevicesR.drawable.okou_ic_cloud,
        "code" to UiR.drawable.okou_ic_code,
        "coins" to UiR.drawable.okou_ic_coins,
        "contact" to SettingsR.drawable.okou_ic_contacts,
        "copy" to UiR.drawable.okou_ic_content_copy,
        "cpu" to UiR.drawable.okou_ic_cpu,
        "database" to UiR.drawable.okou_ic_database,
        "download" to UiR.drawable.okou_ic_download,
        "ellipsis-vertical" to UiR.drawable.okou_ic_more_vert,
        "eye" to UiR.drawable.okou_ic_visibility,
        "eye-off" to UiR.drawable.okou_ic_visibility_off,
        "file" to UiR.drawable.okou_ic_file,
        "file-archive" to UiR.drawable.okou_ic_folder_zip,
        "file-audio" to UiR.drawable.okou_ic_audio_file,
        "file-text" to UiR.drawable.okou_ic_description,
        "file-warning" to UiR.drawable.okou_ic_file_warning,
        "folder" to UiR.drawable.okou_ic_folder,
        "folder-input" to ChatListR.drawable.okou_ic_folder_input,
        "folder-minus" to ChatListR.drawable.okou_ic_folder_minus,
        "folder-open" to UiR.drawable.okou_ic_folder_open,
        "folder-plus" to UiR.drawable.okou_ic_create_new_folder,
        "git-branch" to ConversationR.drawable.okou_ic_fork_right,
        "globe" to UiR.drawable.okou_ic_language,
        "hand-heart" to ChatListR.drawable.okou_ic_volunteer_activism,
        "handshake" to SettingsR.drawable.okou_ic_handshake,
        "history" to UiR.drawable.okou_ic_history,
        "hourglass" to UiR.drawable.okou_ic_hourglass,
        "image" to UiR.drawable.okou_ic_image,
        "image-plus" to SettingsR.drawable.okou_ic_add_photo_alternate,
        "images" to UiR.drawable.okou_ic_images,
        "inbox" to UiR.drawable.okou_ic_inbox,
        "info" to MediaR.drawable.okou_ic_info,
        "keyboard" to RemoteDevicesR.drawable.okou_ic_keyboard,
        "languages" to SettingsR.drawable.okou_ic_translate,
        "layout-grid" to UiR.drawable.okou_ic_grid_view,
        "lightbulb" to UiR.drawable.okou_ic_lightbulb,
        "list-filter" to UiR.drawable.okou_ic_filter_list,
        "list-ordered" to SettingsR.drawable.okou_ic_format_list_numbered,
        "lock" to UiR.drawable.okou_ic_lock,
        "log-out" to UiR.drawable.okou_ic_log_out,
        "mail" to UiR.drawable.okou_ic_mail,
        "map-pin" to SettingsR.drawable.okou_ic_location_on,
        "maximize-2" to UiR.drawable.okou_ic_fullscreen,
        "megaphone" to SettingsR.drawable.okou_ic_campaign,
        "message-circle" to UiR.drawable.okou_ic_chat,
        "message-circle-check" to ChatListR.drawable.okou_ic_mark_chat_read,
        "message-circle-warning" to UiR.drawable.okou_ic_message_circle_warning,
        "message-square" to UiR.drawable.okou_ic_chat_bubble,
        "message-square-dot" to ChatListR.drawable.okou_ic_mark_chat_unread,
        "messages-square" to UiR.drawable.okou_ic_messages_square,
        "mic" to UiR.drawable.okou_ic_mic,
        "minimize-2" to UiR.drawable.okou_ic_fullscreen_exit,
        "monitor" to UiR.drawable.okou_ic_computer,
        "newspaper" to SettingsR.drawable.okou_ic_newspaper,
        "palette" to UiR.drawable.okou_ic_palette,
        "paperclip" to UiR.drawable.okou_ic_paperclip,
        "pause" to MediaR.drawable.okou_ic_pause,
        "pencil" to UiR.drawable.okou_ic_pencil,
        "pin" to UiR.drawable.okou_ic_pin,
        "pin-off" to ChatListR.drawable.okou_ic_keep_off,
        "play" to MediaR.drawable.okou_ic_play_arrow,
        "plug" to UiR.drawable.okou_ic_plug,
        "plus" to UiR.drawable.okou_ic_add,
        "presentation" to UiR.drawable.okou_ic_slideshow,
        "puzzle" to UiR.drawable.okou_ic_extension,
        "refresh-cw" to UiR.drawable.okou_ic_update,
        "search" to UiR.drawable.okou_ic_search,
        "settings" to UiR.drawable.okou_ic_settings,
        "share-2" to UiR.drawable.okou_ic_share,
        "shield-check" to AppR.drawable.ic_verified_user,
        "shopping-bag" to SettingsR.drawable.okou_ic_shopping_bag,
        "sparkles" to UiR.drawable.okou_ic_auto_awesome,
        "square" to MarkdownR.drawable.okou_ic_check_box_outline_blank,
        "square-check" to MarkdownR.drawable.okou_ic_check_box,
        "square-pen" to UiR.drawable.okou_ic_edit_square,
        "sun-moon" to SettingsR.drawable.okou_ic_brightness_6,
        "sunset" to SettingsR.drawable.okou_ic_wb_twilight,
        "table" to UiR.drawable.okou_ic_table_chart,
        "tag" to SettingsR.drawable.okou_ic_sell,
        "terminal" to UiR.drawable.okou_ic_terminal,
        "thumbs-down" to ConversationR.drawable.okou_ic_thumb_down,
        "thumbs-up" to ConversationR.drawable.okou_ic_thumb_up,
        "trash-2" to UiR.drawable.okou_ic_delete,
        "triangle-alert" to UiR.drawable.okou_ic_triangle_alert,
        "users" to UiR.drawable.okou_ic_group,
        "video" to MediaR.drawable.okou_ic_videocam,
        "volume-2" to MediaR.drawable.okou_ic_volume_up,
        "volume-x" to MediaR.drawable.okou_ic_volume_off,
        "workflow" to UiR.drawable.okou_ic_account_tree,
        "wrap-text" to ArtifactsR.drawable.okou_ic_wrap_text,
        "wrench" to SettingsR.drawable.okou_ic_build,
        "x" to UiR.drawable.okou_ic_close,
        "zap" to UiR.drawable.okou_ic_bolt,
        "zoom-in" to UiR.drawable.okou_ic_zoom_in,
        "zoom-out" to UiR.drawable.okou_ic_zoom_out,
    )

/**
 * Catalog-only Lucide glyphs and brand artwork Android has not synced as drawables yet, drawn from
 * the same lucide-static 1.49.0 paths and the iOS `SignInWordmark` artwork.
 */
internal object CatalogLucide {
    val quote by lazy {
        lucide(
            "quote",
            "M16 3a2 2 0 0 0-2 2v6a2 2 0 0 0 2 2 1 1 0 0 1 1 1v1a2 2 0 0 1-2 2 1 1 0 0 0-1 1v2" +
                "a1 1 0 0 0 1 1 6 6 0 0 0 6-6V5a2 2 0 0 0-2-2z",
            "M5 3a2 2 0 0 0-2 2v6a2 2 0 0 0 2 2 1 1 0 0 1 1 1v1a2 2 0 0 1-2 2 1 1 0 0 0-1 1v2" +
                "a1 1 0 0 0 1 1 6 6 0 0 0 6-6V5a2 2 0 0 0-2-2z",
        )
    }
    val layers by lazy {
        lucide(
            "layers",
            "M12.83 2.18a2 2 0 0 0-1.66 0L2.6 6.08a1 1 0 0 0 0 1.83l8.58 3.91a2 2 0 0 0 1.66 0" +
                "l8.58-3.9a1 1 0 0 0 0-1.83z",
            "M2 12a1 1 0 0 0 .58.91l8.6 3.91a2 2 0 0 0 1.65 0l8.58-3.9A1 1 0 0 0 22 12",
            "M2 17a1 1 0 0 0 .58.91l8.6 3.91a2 2 0 0 0 1.65 0l8.58-3.9A1 1 0 0 0 22 17",
        )
    }
    val slidersHorizontal by lazy {
        lucide(
            "sliders-horizontal",
            "M10 5H3",
            "M12 19H3",
            "M14 3v4",
            "M16 17v4",
            "M21 12h-9",
            "M21 19h-5",
            "M21 5h-7",
            "M8 10v4",
            "M8 12H3",
        )
    }
    val panelsTopLeft by lazy {
        lucide(
            "panels-top-left",
            "M5 3h14a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z",
            "M3 9h18",
            "M9 21V9",
        )
    }
    val menu by lazy { lucide("menu", "M4 5h16", "M4 12h16", "M4 19h16") }

    /** iOS `OkouWordmark` at its default 96 dp width. */
    val wordmark by lazy {
        val builder =
            ImageVector.Builder(
                name = "wordmark",
                defaultWidth = 96.dp,
                defaultHeight = (96f * 512f / 1933.84f).dp,
                viewportWidth = 1933.84f,
                viewportHeight = 512f,
            )
        builder.addGroup(
            scaleX = 0.773519163763f,
            scaleY = 0.773519163763f,
            translationX = 35.7770034843f,
            translationY = 34f,
        )
        for ((path, evenOdd) in WordmarkPaths) {
            builder.addPath(
                PathParser().parsePathString(path).toNodes(),
                pathFillType = if (evenOdd) PathFillType.EvenOdd else PathFillType.NonZero,
                fill = SolidColor(Color.Black),
            )
        }
        builder.clearGroup()
        builder.build()
    }
}

/** A Lucide glyph: 24-unit paths with a 2-unit round stroke at the 20 dp intrinsic size. */
private fun lucide(name: String, vararg paths: String): ImageVector {
    val builder = ImageVector.Builder(name, 20.dp, 20.dp, 24f, 24f)
    for (path in paths) {
        builder.addPath(
            PathParser().parsePathString(path).toNodes(),
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 2f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        )
    }
    return builder.build()
}

/** iOS `SignInWordmark` (wordmark.svg): each path and whether it fills even-odd. */
private val WordmarkPaths =
    listOf(
        Pair(
            "M2034.17 14.4823C2043.29 14.4823 2050.66 21.9126 2050.66 " +
                "30.9674V175.513C2050.66 212.805 2081.73 242.944 2119.34 241.562C2155.11 240.18 " +
                "2182.9 209.624 2182.9 173.851V30.9674H2182.87C2182.87 21.8438 2190.26 14.483 " +
                "2199.32 14.4823H2383.51C2392.64 14.4831 2400 21.913 2400 30.9674V290.746C2400 " +
                "447.869 2271.45 575.473 2113.98 573.987C1958.06 572.466 1833.52 443.064 " +
                "1833.52 287.151V30.9674C1833.53 21.8435 1840.92 14.4824 1849.98 " +
                "14.4823H2034.17ZM2327.17 249.579C2318.81 358.28 2227.66 444.239 2116.81 " +
                "444.239C2005.97 444.238 1914.86 358.315 1906.42 249.579V290.779C1906.42 " +
                "406.772 2000.82 501.165 2116.81 501.165C2232.81 501.165 2327.17 406.772 " +
                "2327.17 290.779V249.579ZM2255.07 189.439C2248.05 259.567 2188.71 314.454 " +
                "2116.81 314.454C2044.92 314.453 1985.57 259.498 1978.56 " +
                "189.439V233.128C1978.56 309.339 2040.56 371.38 2116.81 371.38C2193.06 371.38 " +
                "2255.07 309.374 2255.07 233.128V189.439Z",
            true,
        ),
        Pair(
            "M288.222 0C358.176 0.000375814 416.107 51.2681 426.559 118.282C505.258 132.218 " +
                "565.069 200.907 565.069 283.599C565.069 366.29 505.258 434.977 426.559 " +
                "448.913C416.107 515.927 358.176 567.197 288.222 567.198H276.847C206.893 " +
                "567.198 148.962 515.927 138.51 448.913C59.811 434.977 0.000223045 366.291 0 " +
                "283.599C0 200.907 59.8108 132.217 138.51 118.282C148.962 51.268 206.893 0 " +
                "276.847 0H288.222ZM338.159 162.139C286.103 138.333 218.982 173.41 188.275 " +
                "240.493C157.533 307.575 174.852 381.283 226.907 405.125C278.963 428.932 " +
                "346.083 393.854 376.791 326.771C407.532 259.689 390.215 185.98 338.159 " +
                "162.139Z",
            true,
        ),
        Pair(
            "M1479.72 0C1615.25 0.000297939 1725.09 84.6788 1725.1 189.058H1725.03C1725.03 " +
                "220.061 1715.31 249.233 1698.17 275.052C1694.71 280.271 1694.71 286.907 " +
                "1698.17 292.126C1715.31 317.91 1725.03 347.151 1725.03 378.12C1725.03 482.534 " +
                "1615.18 567.178 1479.72 567.178C1344.27 567.178 1234.42 482.535 1234.42 " +
                "378.12C1234.42 347.117 1244.13 317.945 1261.31 292.126C1264.73 286.907 1264.73 " +
                "280.271 1261.31 275.052C1244.13 249.268 1234.42 220.027 1234.42 " +
                "189.058C1234.42 84.644 1344.2 0 1479.72 0ZM1479.72 157.469C1410.94 157.469 " +
                "1355.19 213.22 1355.19 282C1355.19 350.78 1410.94 406.532 1479.72 " +
                "406.532C1548.51 406.531 1604.26 350.78 1604.26 282C1604.26 213.22 1548.51 " +
                "157.469 1479.72 157.469Z",
            true,
        ),
        Pair(
            "M1117.11 16.0017C1127.89 16.0017 1136.6 24.7467 1136.6 35.4958V112.088C1136.6 " +
                "118.759 1134.39 125.222 1130.28 130.51L1020.92 270.801C1013.83 279.857 1013.69 " +
                "292.541 1020.54 301.769L1130 449.009C1134.25 454.711 1136.53 461.623 1136.53 " +
                "468.708V531.785C1136.53 542.568 1127.79 551.245 1117.07 " +
                "551.246H1024.86C1017.36 551.246 1010.27 547.719 1005.81 541.636L867.449 " +
                "355.55C850.409 332.635 813.98 344.662 813.98 373.211V531.682C813.98 542.466 " +
                "805.2 551.176 794.485 551.176H674.616C663.832 551.176 655.158 542.431 655.158 " +
                "531.682V35.4958C655.158 24.7121 663.901 16.0348 674.616 " +
                "16.0348H794.518C805.302 16.0348 813.98 24.7813 813.98 35.4958V169.531C813.98 " +
                "202.435 855.594 216.708 875.814 190.786L1004.95 25.1612C1009.44 19.3549 " +
                "1016.39 16.0017 1023.68 16.0017H1117.11Z",
            false,
        ),
    )
