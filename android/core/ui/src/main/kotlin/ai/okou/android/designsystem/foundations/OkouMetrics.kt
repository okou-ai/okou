package ai.okou.android.designsystem.foundations

import androidx.compose.ui.unit.dp

/**
 * Native geometry, the same named steps as iOS `OkouMetrics.swift`, in dp. Where Material sets a
 * platform rule (48 dp touch targets, 16 dp compact margins, 56 dp list rows) Android keeps it.
 */
object OkouSpace {
    val hairline = 0.5.dp
    val one = 1.dp
    val two = 2.dp
    val three = 3.dp
    val xs = 4.dp
    val six = 6.dp
    val sm = 8.dp
    val ten = 10.dp
    val md = 12.dp
    val lg = 16.dp
    val xl = 20.dp
    val xxl = 24.dp
    val xxxl = 32.dp
    val section = 40.dp
    val hero = 48.dp
}

object OkouRadius {
    /** Web inline code. */
    val inline = 4.dp
    val thumbnail = 6.dp
    val small = 8.dp
    val chip = 10.dp
    val control = 14.dp
    val chat = 16.dp
    val card = 20.dp
    val sheet = 28.dp
    /**
     * The corner iOS 26 draws on an inset grouped list's card (Settings, the catalog index): the
     * system's own 26 pt, measured from the iOS catalog.
     */
    val groupedCard = 26.dp
}

object OkouControl {
    /** Material's minimum touch target (iOS uses 44 pt). */
    val minimumTarget = 48.dp
    /**
     * iOS `minimumTarget` as a drawn size: a Liquid Glass circle or capsule (`OkouGlassControl`)
     * and a floating panel's row are 44 tall. Its touch area still meets [minimumTarget].
     */
    val glassControl = 44.dp
    /** One-line chat composer; its actions keep the full touch target. */
    val composerCompactHeight = 48.dp
    val largeHeight = 52.dp
    /** Material compact-window margin; medium and wider windows use [pageInsetWide]. */
    val pageInset = 16.dp
    val pageInsetWide = 24.dp
    val readableWidth = 440.dp
    /** Maximum scrollable height of the composer's chat and workflow suggestions. */
    val suggestionListHeight = 264.dp
    /** Chat rows in the inbox, as the iOS sidebar draws them. */
    val listRow = 48.dp
    /** A row in a grouped card: Material's one-line list item. */
    val groupedRow = 56.dp
    val inlineActionHeight = 36.dp
    val codeHeaderHeight = 32.dp
    val messageActionPitch = 32.dp
    val unreadDot = 8.dp
    val statusColumn = 22.dp
    val rowLeadingSlot = 28.dp
    val meterHeight = 6.dp
    val waveformBar = 3.dp
    val waveformGap = 2.dp
    val waveformHeight = 28.dp
    val emptyStateMark = 52.dp
    val emptyStateWidth = 300.dp
    val chipHeight = 36.dp
    val composerItemHeight = chipHeight
    val composerItemThumbnail = 24.dp
    val composerItemMaxWidth = 220.dp
    val segmentHeight = 48.dp
    val logoTile = 44.dp
    val logoTileLarge = 64.dp
    val cardMediaHeight = 180.dp
    val mediaTileWidth = 200.dp
    val resultWidth = 400.dp
    const val coverAspect = 16f / 9f
    val addControl = 32.dp
    val mediaTile = 88.dp
    val selectionMark = 22.dp
    val skeletonBubble = 40.dp
    val skeletonLine = 16.dp
    /** The two placeholder exchanges of a loading chat. */
    val skeletonHeight = 360.dp
}

object OkouIconSize {
    val providerMark = 20.dp
    val inline = 16.dp
    val menu = 20.dp
    val standard = 20.dp
    val large = 24.dp
    val toolbar = 20.dp
    val toolbarMark = 18.dp
    val badge = 14.dp
    val accessory = 16.dp
    val reference = 16.dp
    val mediaOverlay = 32.dp
    val filePreview = 48.dp
    val emptyState = 24.dp
    val runningIndicator = 14.dp
    val runningBadge = 10.dp
    val partnerLogo = 24.dp
    val partnerLogoLarge = 36.dp
}

object OkouAvatarSize {
    val workspace = 32.dp
    val message = 28.dp
    val sidebar = 32.dp
    val greeting = 56.dp
    val row = 28.dp
    val account = 40.dp
    val menu = 28.dp
    val glassControl = 28.dp
}

/** Shadows only for surfaces that float over content. */
object OkouElevation {
    val floatingRadius = 16.dp
    val floatingY = 6.dp
    const val floatingOpacity = 0.08f
    /** The selected segment's lift off its track (Web `--segment-selected-shadow`). */
    val segmentRadius = 1.5.dp
    val segmentY = 1.dp
    const val segmentOpacity = 0.08f
}
