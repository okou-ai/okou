package ai.okou.android.designsystem.catalog

import ai.okou.android.OkouNavDisplay
import ai.okou.android.OkouTextStyles
import ai.okou.android.OkouTheme
import ai.okou.android.R as AppR
import ai.okou.android.SettingsRow
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouInsetDivider
import ai.okou.android.designsystem.components.listsandrows.OkouInsetGroup
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouRowChevron
import ai.okou.android.designsystem.components.listsandrows.OkouRowLeading
import ai.okou.android.designsystem.components.listsandrows.OkouSectionHeader
import ai.okou.android.designsystem.components.listsandrows.OkouSectionNote
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.feature.workflows.R as WorkflowsR
import androidx.activity.compose.LocalActivity
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat

/**
 * The Android design system catalog, organised as the iOS one (ios/Okou/DesignSystem/Catalog):
 * Foundations, Components and Patterns, one page per topic. Each sample says whether it is a themed
 * Material 3 component or an Okou port of an iOS one. Debug builds open it with `adb shell am start
 * -n ai.okou.android.debug/ai.okou.android.MainActivity \ --ez okou.design_system true`.
 */
internal enum class CatalogGroup(val title: String, val subtitle: String) {
    Foundations(
        "Foundations",
        "Tokens every component is built from. Code: designsystem/foundations.",
    ),
    Components(
        "Components",
        "Reusable views, grouped by what they do. Code: designsystem/components/<group>.",
    ),
    Patterns("Patterns", "How the product assembles components on its screens."),
}

/** One page of the catalog, in the order the index lists them, with the iOS titles and icons. */
internal enum class CatalogPage(
    val title: String,
    /** The index group that lists the page; null for one that only another page opens. */
    val group: CatalogGroup?,
    val summary: String,
    internal val icon: CatalogIcon,
) {
    Color(
        "Color",
        CatalogGroup.Foundations,
        "Semantic roles shared with the web, each with a light and a dark value.",
        CatalogIcon.Res(SettingsR.drawable.ic_brightness_6),
    ),
    Typography(
        "Typography",
        CatalogGroup.Foundations,
        "Geist on Material's type scale at the iOS sizes, with font scaling.",
        CatalogIcon.Vector { CatalogLucide.quote },
    ),
    Iconography(
        "Iconography",
        CatalogGroup.Foundations,
        "Lucide at native optical size, calibrated against Material's controls.",
        CatalogIcon.Res(AppR.drawable.ic_grid_view),
    ),
    Materials(
        "Materials & surfaces",
        CatalogGroup.Foundations,
        "Cards, floating panels, the opaque surfaces that stand in for glass, and the sheet " +
            "ground.",
        CatalogIcon.Vector { CatalogLucide.layers },
    ),
    Actions(
        "Actions",
        CatalogGroup.Components,
        "Buttons and their states, compact pairs and swipe actions.",
        CatalogIcon.Res(WorkflowsR.drawable.ic_bolt),
    ),
    SelectionAndInput(
        "Selection & input",
        CatalogGroup.Components,
        "Text fields, switches, value pickers, chips, segments and add.",
        CatalogIcon.Vector { CatalogLucide.slidersHorizontal },
    ),
    ListsAndRows(
        "Lists & rows",
        CatalogGroup.Components,
        "Grouped rows with section text, and the app's own row layouts.",
        CatalogIcon.Res(ArtifactsR.drawable.ic_table_chart),
    ),
    NavigationAndSearch(
        "Navigation & search",
        CatalogGroup.Components,
        "The search button and the search sheet built on it.",
        CatalogIcon.Res(UiR.drawable.okou_ic_search),
    ),
    StatusAndFeedback(
        "Status & feedback",
        CatalogGroup.Components,
        "Running, loading, failed reads, banners, chat feedback, empty states and usage.",
        CatalogIcon.Res(AppR.drawable.ic_error),
    ),
    Content(
        "Content",
        CatalogGroup.Components,
        "Markdown, transcript cards, approval sheets, media tiles and results in a chat.",
        CatalogIcon.Res(UiR.drawable.okou_ic_description),
    ),
    Identity(
        "Identity",
        CatalogGroup.Components,
        "Okou and its moods, people, workspaces and partner logos.",
        CatalogIcon.Res(UiR.drawable.okou_ic_group),
    ),
    Chat(
        "Chat",
        CatalogGroup.Patterns,
        "The chat header, composer, suggestions, dictation, Add to chat and the greeting.",
        CatalogIcon.Res(UiR.drawable.okou_ic_chat),
    ),
    ChatCards(
        "Message cards & sheets",
        CatalogGroup.Patterns,
        "All chat approval, action and artifact cards with their native detail sheets.",
        CatalogIcon.Vector { CatalogLucide.panelsTopLeft },
    ),
    Sidebar(
        "Sidebar",
        CatalogGroup.Patterns,
        "Workspace switcher, chats, and the bottom bar.",
        CatalogIcon.Vector { CatalogLucide.menu },
    ),
    SignInAndAccount(
        "Sign-in & account",
        CatalogGroup.Patterns,
        "The workspace chooser and the Settings account card.",
        CatalogIcon.Res(AppR.drawable.ic_account_circle),
    ),
    Connectors(
        "Connectors",
        CatalogGroup.Patterns,
        "The connector directory: category chips and cards.",
        CatalogIcon.Res(UiR.drawable.okou_ic_plug),
    ),
    ColorTokens(
        "Color tokens",
        null,
        "Material's scheme as Okou fills it, and every web token in both appearances.",
        CatalogIcon.Res(SettingsR.drawable.ic_palette),
    ),
    ChatSyncFeedback(
        "Chat sync feedback",
        null,
        "What a chat says while its messages load, sync and recover.",
        CatalogIcon.Res(UiR.drawable.okou_ic_update),
    ),
}

/** Opens another page over the current one, as iOS's links between catalog pages do. */
internal val LocalCatalogOpen = staticCompositionLocalOf<(CatalogPage) -> Unit> { {} }

/** A page's Lucide icon: a synced drawable, or a catalog-only vector for one not yet synced. */
internal sealed interface CatalogIcon {
    class Res(@param:DrawableRes val id: Int) : CatalogIcon

    class Vector(val vector: () -> ImageVector) : CatalogIcon
}

@Composable
internal fun CatalogIconImage(icon: CatalogIcon, modifier: Modifier = Modifier) {
    when (icon) {
        is CatalogIcon.Res -> Icon(painterResource(icon.id), contentDescription = null, modifier)
        is CatalogIcon.Vector ->
            Icon(rememberVectorPainter(icon.vector()), contentDescription = null, modifier)
    }
}

@Composable
internal fun CatalogPageContent(page: CatalogPage) =
    when (page) {
        CatalogPage.Color -> CatalogColor()
        CatalogPage.Typography -> CatalogTypography()
        CatalogPage.Iconography -> CatalogIconography()
        CatalogPage.Materials -> CatalogMaterials()
        CatalogPage.Actions -> CatalogActions()
        CatalogPage.SelectionAndInput -> CatalogSelectionAndInput()
        CatalogPage.ListsAndRows -> CatalogListsAndRows()
        CatalogPage.NavigationAndSearch -> CatalogNavigationAndSearch()
        CatalogPage.StatusAndFeedback -> CatalogStatusAndFeedback()
        CatalogPage.Content -> CatalogContent()
        CatalogPage.Identity -> CatalogIdentity()
        CatalogPage.Chat -> CatalogChat()
        CatalogPage.ChatCards -> CatalogChatCards()
        CatalogPage.Sidebar -> CatalogSidebar()
        CatalogPage.SignInAndAccount -> CatalogSignInAndAccount()
        CatalogPage.Connectors -> CatalogConnectors()
        CatalogPage.ColorTokens -> CatalogColorTokens()
        CatalogPage.ChatSyncFeedback -> CatalogChatSyncFeedback()
    }

/** The index's key in the catalog's back stack; pages are keyed by their [CatalogPage]. */
private const val CatalogIndexKey = "index"

@Composable
fun OkouDesignSystemCatalog(initialDark: Boolean) {
    var dark by rememberSaveable { mutableStateOf(initialDark) }
    var pages by rememberSaveable { mutableStateOf(listOf<CatalogPage>()) }
    val window = LocalActivity.current?.window
    LaunchedEffect(window, dark) {
        if (window == null) return@LaunchedEffect
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        bars.isAppearanceLightStatusBars = !dark
        bars.isAppearanceLightNavigationBars = !dark
    }
    OkouTheme(dark = dark) {
        // Material 3 · the app's push and pop with predictive back (`OkouNavDisplay`), as Settings
        // pushes the catalog's pages on iOS.
        val backStack = remember(pages) { listOf<Any>(CatalogIndexKey) + pages }
        val back = { pages = pages.dropLast(1) }
        val open = { page: CatalogPage -> if (page !in pages) pages = pages + page }
        CompositionLocalProvider(LocalCatalogOpen provides open) {
            OkouNavDisplay(
                backStack = backStack,
                onBack = back,
            ) { key ->
                if (key is CatalogPage) {
                    CatalogPageChrome(key, dark, { dark = it }, back)
                } else {
                    CatalogIndex(dark, { dark = it }, open)
                }
            }
        }
    }
}

/**
 * The bar over the index and every page: Material 3 · CenterAlignedTopAppBar with the title in iOS
 * Headline (17 sp semibold) on the screen's ground, Android's ← back on a page, and the appearance
 * toggle the iOS catalog takes from the app's setting.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CatalogTopBar(
    title: String,
    ground: Color,
    dark: Boolean,
    setDark: (Boolean) -> Unit,
    back: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    CenterAlignedTopAppBar(
        title = {
            Text(
                title,
                Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleMedium,
            )
        },
        navigationIcon = {
            if (back != null) {
                IconButton(onClick = back) {
                    Icon(
                        painterResource(UiR.drawable.okou_ic_arrow_back),
                        contentDescription = "Back",
                        modifier = Modifier.size(OkouIconSize.toolbar),
                    )
                }
            }
        },
        actions = {
            IconToggleButton(checked = dark, onCheckedChange = setDark) {
                Icon(
                    painterResource(SettingsR.drawable.ic_brightness_6),
                    contentDescription = "Dark appearance",
                    modifier = Modifier.size(OkouIconSize.toolbar),
                )
            }
        },
        colors =
            TopAppBarDefaults.topAppBarColors(
                containerColor = ground,
                scrolledContainerColor = ground,
                navigationIconContentColor = colors.onSurface,
                titleContentColor = colors.onSurface,
                actionIconContentColor = colors.onSurface,
            ),
    )
}

/**
 * iOS `OkouDesignSystemCatalog`: the wordmark, the title and the tagline, then one inset grouped
 * card per group with its header above and its summary below, on the grouped ground.
 */
@Composable
private fun CatalogIndex(dark: Boolean, setDark: (Boolean) -> Unit, open: (CatalogPage) -> Unit) {
    val okou = LocalOkouColors.current
    Scaffold(
        topBar = { CatalogTopBar("Design system", okou.groupedBackground, dark, setDark, null) },
        containerColor = okou.groupedBackground,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) { padding ->
        val list = rememberLazyListState()
        Box(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding())) {
            LazyColumn(
                Modifier.fillMaxSize(),
                state = list,
                horizontalAlignment = Alignment.CenterHorizontally,
                contentPadding =
                    PaddingValues(
                        top = OkouSpace.sm,
                        bottom = padding.calculateBottomPadding() + OkouSpace.xxxl,
                    ),
            ) {
                item(key = "header") { CatalogIndexHeader(Modifier.catalogIndexWidth()) }
                for (group in CatalogGroup.entries) {
                    item(key = group.name) {
                        CatalogIndexGroup(
                            group,
                            CatalogPage.entries.filter { it.group == group },
                            open,
                            Modifier.catalogIndexWidth(),
                        )
                    }
                }
            }
            CatalogTopFade(okou.groupedBackground) {
                if (list.firstVisibleItemIndex > 0) Int.MAX_VALUE
                else list.firstVisibleItemScrollOffset
            }
        }
    }
}

/** The index's cards stop at the pages' readable width, centered in a wide window. */
private fun Modifier.catalogIndexWidth(): Modifier =
    widthIn(max = OkouControl.readableWidth + OkouSpace.lg * 2).fillMaxWidth()

/**
 * Content scrolling under the bar fades into the page's ground, as iOS's soft scroll edge does,
 * where a hard cut would read as a line the bar does not have. Clear while nothing is under it.
 */
@Composable
private fun CatalogTopFade(ground: Color, scrolledPx: () -> Int) {
    Box(
        Modifier.fillMaxWidth()
            .height(OkouSpace.lg)
            .graphicsLayer { alpha = (scrolledPx() / size.height).coerceIn(0f, 1f) }
            .background(Brush.verticalGradient(listOf(ground, ground.copy(alpha = 0f)))),
    )
}

@Composable
private fun CatalogIndexHeader(modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    // On the section headers' text edge (the card's 16 dp plus the row's 16 dp), not the cards'.
    Column(
        modifier.padding(horizontal = OkouSpace.lg + OkouListDefaults.RowEdge),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.sm),
    ) {
        Image(
            rememberVectorPainter(CatalogLucide.wordmark),
            contentDescription = "Okou",
            colorFilter = ColorFilter.tint(colors.onSurface),
        )
        Text(
            "Mobile Design System",
            Modifier.semantics { heading() },
            color = colors.onSurface,
            style = MaterialTheme.typography.headlineMedium,
        )
        Text(
            "Shared brand. Native controls. One source of truth.",
            color = colors.onSurfaceVariant,
            style = MaterialTheme.typography.bodyLarge,
        )
    }
}

/**
 * One group as iOS's inset grouped list draws it: its header (`okouSectionHeader`), the card of
 * topics (Okou · OkouInsetGroup of Material 3 · ListItem rows) and the group's summary under it
 * (`okouSectionNote`). The 36 dp above the first group and 16 dp between groups are measured from
 * the iOS catalog.
 */
@Composable
private fun CatalogIndexGroup(
    group: CatalogGroup,
    pages: List<CatalogPage>,
    open: (CatalogPage) -> Unit,
    modifier: Modifier,
) {
    Column(
        modifier
            .padding(horizontal = OkouSpace.lg)
            .padding(top = if (group == CatalogGroup.Foundations) 36.dp else OkouSpace.lg),
    ) {
        OkouSectionHeader(group.title)
        Spacer(Modifier.height(OkouListDefaults.HeaderSpacing))
        OkouInsetGroup {
            pages.forEachIndexed { index, page ->
                SettingsRow(
                    title = page.title,
                    onClick = { open(page) },
                    leading = {
                        OkouRowLeading {
                            CatalogIconImage(page.icon, Modifier.size(OkouIconSize.standard))
                        }
                    },
                )
                if (index < pages.lastIndex) OkouInsetDivider()
            }
        }
        Spacer(Modifier.height(OkouListDefaults.NoteSpacing))
        OkouSectionNote(group.subtitle)
    }
}

/** A page under its top bar on the page canvas, as iOS pushes `OkouCatalogPage`. */
@Composable
private fun CatalogPageChrome(
    page: CatalogPage,
    dark: Boolean,
    setDark: (Boolean) -> Unit,
    back: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Scaffold(
        topBar = { CatalogTopBar(page.title, colors.background, dark, setDark, back) },
        containerColor = colors.background,
    ) { padding ->
        // The page scrolls under the gesture bar and ends above it itself.
        Box(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding())) {
            CatalogPageContent(page)
        }
    }
}

/**
 * iOS `OkouCatalogPage` for a page's body (the shell draws its bar and title): the topic's summary,
 * then its sections 32 dp apart, at the readable width inside iOS's 24 dp page inset, scrolling.
 * Any page may use it; it draws no title of its own.
 */
@Composable
internal fun OkouCatalogPage(page: CatalogPage, content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    val scroll = rememberScrollState()
    Box(Modifier.fillMaxSize().background(colors.background)) {
        Box(
            Modifier.fillMaxSize().verticalScroll(scroll),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                Modifier.widthIn(max = OkouControl.readableWidth + CatalogPageInset * 2)
                    .fillMaxWidth()
                    .padding(CatalogPageInset),
                verticalArrangement = Arrangement.spacedBy(OkouSpace.xxxl),
            ) {
                Text(
                    page.summary,
                    color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyLarge,
                )
                content()
                Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars))
            }
        }
        CatalogTopFade(colors.background) { scroll.value }
    }
}

/** iOS `OkouControl.pageInset`, the catalog page's one leading edge. */
internal val CatalogPageInset = OkouSpace.xxl

/**
 * iOS `OkouCatalogSection`: a Title 3 heading over its samples, 16 dp apart. [source] says once,
 * under the heading, where the section's component comes from: `Material 3 · <Component>` for a
 * themed Material component or `Okou` for one of Okou's own.
 */
@Composable
internal fun OkouCatalogSection(
    title: String,
    source: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.lg),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.two)) {
            Text(
                title,
                Modifier.semantics { heading() },
                color = MaterialTheme.colorScheme.onSurface,
                style = OkouTextStyles.title3,
            )
            if (source != null) CatalogSampleLabel(source)
        }
        content()
    }
}

/**
 * Names a sample's state in plain words ("Disabled", "With a count") where the sample alone does
 * not say which one it is. Caption in the trailing-value grey.
 */
@Composable
internal fun CatalogSampleLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier,
        color = LocalOkouColors.current.trailingValue,
        style = MaterialTheme.typography.labelMedium,
    )
}

/** iOS's link from one catalog page to another: its title and the row chevron, on the page. */
@Composable
internal fun CatalogPageLink(page: CatalogPage, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = OkouControl.minimumTarget)
            .clickable(role = Role.Button, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            page.title,
            Modifier.weight(1f),
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodyLarge,
        )
        OkouRowChevron()
    }
}

/**
 * SwiftUI's `LazyVGrid(columns: [GridItem(.adaptive(minimum:))])`: as many equal columns of at
 * least [minColumn] as fit, 8 dp apart (SwiftUI's default), [rowSpacing] between rows.
 */
@Composable
internal fun <T> CatalogAdaptiveGrid(
    items: List<T>,
    minColumn: Dp,
    rowSpacing: Dp,
    columnSpacing: Dp = OkouSpace.sm,
    cell: @Composable (T) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns =
            ((maxWidth + columnSpacing) / (minColumn + columnSpacing)).toInt().coerceAtLeast(1)
        Column(verticalArrangement = Arrangement.spacedBy(rowSpacing)) {
            for (row in items.chunked(columns)) {
                Row(horizontalArrangement = Arrangement.spacedBy(columnSpacing)) {
                    for (item in row) {
                        Box(Modifier.weight(1f)) { cell(item) }
                    }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}
