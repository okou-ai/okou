package ai.okou.android.designsystem.catalog

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.SettingsSheet
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.OkouFloatingIconButton
import ai.okou.android.designsystem.components.actions.OkouFloatingSurface
import ai.okou.android.designsystem.components.listsandrows.OkouInsetDivider
import ai.okou.android.designsystem.components.listsandrows.OkouInsetGroup
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouListItem
import ai.okou.android.designsystem.components.listsandrows.OkouRowIcon
import ai.okou.android.designsystem.components.listsandrows.OkouSectionHeader
import ai.okou.android.designsystem.components.statusandfeedback.OkouUnreadBadge
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.foryou.forYouBodyGround
import ai.okou.android.foryou.rememberForYouScene
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight

/**
 * iOS `OkouCatalogMaterialsPage` section for section: Card surface, Floating panel, Glass and
 * Sheets. Android is flat: no shadows anywhere, so the floating panel keeps only the card's
 * hairline edge, and each iOS glass control is an opaque light surface inside a 1 dp edge.
 */
@Composable
internal fun CatalogMaterials() {
    var showsSheet by remember { mutableStateOf(false) }
    OkouCatalogPage(CatalogPage.Materials) {
        OkouCatalogSection("Card surface", source = "Material 3 · OutlinedCard") {
            CardSurface()
        }
        OkouCatalogSection("Floating panel", source = "Okou") {
            FloatingPanel()
        }
        OkouCatalogSection("Glass", source = "Okou, opaque in place of iOS glass") {
            GlassStandIns()
        }
        OkouCatalogSection("Sheets", source = "Material 3 · ModalBottomSheet") {
            OkouActionButton(
                label = "Open native scrolling sheet",
                onClick = { showsSheet = true },
                treatment = OkouActionTreatment.Outline,
            )
        }
    }
    if (showsSheet) {
        ComponentReferenceSheet { showsSheet = false }
    }
}

/** The card every in-flow surface uses: `card` at 20 dp corners with a hairline `border`. */
@Composable
private fun CardSurface() {
    val tokens = LocalOkouColors.current.tokens
    OutlinedCard(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(OkouRadius.card),
        colors = CardDefaults.outlinedCardColors(containerColor = tokens.card),
        border = BorderStroke(OkouSpace.hairline, tokens.border),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(OkouSpace.lg),
            verticalArrangement = Arrangement.spacedBy(OkouSpace.sm),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painterResource(UiR.drawable.okou_ic_description),
                    contentDescription = null,
                    modifier = Modifier.size(OkouIconSize.standard),
                )
                Text("Card title", style = MaterialTheme.typography.titleMedium)
            }
            Text(
                "Use semantic colors and native radius tokens.",
                color = tokens.mutedForeground,
                style = MaterialTheme.typography.bodyLarge,
            )
        }
    }
}

/**
 * The slash workflows and @mentions panel over the transcript: on iOS the card lifted by a soft
 * shadow; on Android the same card, flat, its hairline edge separating it from the text beneath.
 */
@Composable
private fun FloatingPanel() {
    val tokens = LocalOkouColors.current.tokens
    val shape = RoundedCornerShape(OkouRadius.card)
    Column(
        Modifier.fillMaxWidth()
            .background(tokens.card, shape)
            .border(OkouSpace.hairline, tokens.border, shape)
            .padding(bottom = OkouSpace.sm),
    ) {
        Text(
            "Workflows",
            Modifier.padding(horizontal = OkouSpace.lg, vertical = OkouSpace.sm),
            color = tokens.mutedForeground,
            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
        )
        for (name in listOf("Daily brief", "Release notes")) {
            Row(
                Modifier.fillMaxWidth()
                    .heightIn(min = OkouControl.glassControl)
                    .padding(horizontal = OkouSpace.lg),
                horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painterResource(UiR.drawable.okou_ic_account_tree),
                    contentDescription = null,
                    modifier = Modifier.size(OkouIconSize.standard),
                )
                Text(
                    name,
                    style =
                        MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                )
            }
        }
    }
}

/**
 * iOS's glass circles and prompts as Android draws them: the floating controls' opaque surface
 * inside a 1 dp edge, with no blur and no shadow, the same on the page, the sidebar, the grouped
 * ground and a picture. Over a picture iOS veils the glass with the page's ground; an opaque
 * surface already reads there.
 */
@Composable
private fun GlassStandIns() {
    Row(horizontalArrangement = Arrangement.spacedBy(OkouSpace.md)) {
        OkouFloatingSurface(
            onClick = {},
            modifier =
                Modifier.size(OkouControl.minimumTarget).semantics { contentDescription = "menu" },
        ) {
            Box(contentAlignment = Alignment.Center) {
                OkouUnreadBadge(visible = true) {
                    Icon(
                        rememberVectorPainter(CatalogLucide.menu),
                        contentDescription = null,
                        modifier = Modifier.size(OkouIconSize.toolbar),
                    )
                }
            }
        }
        OkouFloatingIconButton(UiR.drawable.okou_ic_filter_list, "list-filter", onClick = {})
    }
    GlassPrompt(Modifier.fillMaxWidth())
    val okou = LocalOkouColors.current
    for ((name, ground) in
        listOf("Chat list" to okou.tokens.sidebar, "Grouped page" to okou.groupedBackground)) {
        CatalogSampleLabel(name)
        GlassGround(Modifier.background(ground))
    }
    CatalogSampleLabel("For you")
    Box(
        Modifier.clip(RoundedCornerShape(OkouRadius.card))
            .forYouBodyGround(rememberForYouScene(state = null)),
    ) {
        GlassGround()
    }
}

/** A prompt beside a round control, as the product sets them, on one of its grounds. */
@Composable
private fun GlassGround(modifier: Modifier = Modifier) {
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(OkouRadius.card))
            .then(modifier)
            .padding(OkouSpace.lg),
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
    ) {
        GlassPrompt(Modifier.weight(1f))
        OkouFloatingIconButton(UiR.drawable.okou_ic_search, "search", onClick = {})
    }
}

/** iOS `OkouGlassPrompt`: a 44 dp capsule whose one line of prompt is in the placeholder grey. */
@Composable
private fun GlassPrompt(modifier: Modifier) {
    val height = Modifier.heightIn(min = OkouControl.minimumTarget)
    OkouFloatingSurface(onClick = {}, modifier = modifier.then(height)) {
        Box(Modifier.padding(horizontal = OkouSpace.lg), contentAlignment = Alignment.CenterStart) {
            Text(
                "What do you have in mind?",
                color = LocalOkouColors.current.placeholder,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
            )
        }
    }
}

/**
 * iOS's "Component reference" sheet on the app's own sheet: its drag handle and title over the
 * grouped ground, and a section of 24 rows in an inset group that scroll under the sheet's edge.
 */
@Composable
private fun ComponentReferenceSheet(dismiss: () -> Unit) {
    SettingsSheet(title = "Component reference", onDismiss = dismiss) {
        OkouSectionHeader("Native scroll transition")
        Spacer(Modifier.height(OkouListDefaults.HeaderSpacing))
        OkouInsetGroup {
            for (index in 1..24) {
                OkouListItem(
                    leadingContent = { OkouRowIcon(UiR.drawable.okou_ic_chat) },
                ) {
                    Text("Example row $index")
                }
                if (index < 24) OkouInsetDivider()
            }
        }
    }
}
