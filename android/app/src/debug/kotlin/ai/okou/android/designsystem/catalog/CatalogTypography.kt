package ai.okou.android.designsystem.catalog

import ai.okou.android.OkouTextStyles
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle

/**
 * iOS `OkouCatalogTypographyPage`: each iOS text style with its default size and the role it plays
 * (docs/ios/mobile-design-system.md#type-roles), set in the Android style that carries it (a
 * Material 3 slot themed with the iOS size, or an Okou style where Material has no slot), then the
 * faces.
 */
@Composable
internal fun CatalogTypography() {
    val typography = MaterialTheme.typography
    val colors = MaterialTheme.colorScheme
    OkouCatalogPage(CatalogPage.Typography) {
        OkouCatalogSection("Type roles", source = "Material 3 · Typography at the iOS sizes") {
            for (role in TypeRoles) {
                Column(
                    Modifier.clearAndSetSemantics {
                        contentDescription = "${role.name}, ${role.role}"
                    },
                    verticalArrangement = Arrangement.spacedBy(OkouSpace.two),
                ) {
                    Text(role.name, style = role.style(typography))
                    Text(
                        role.role,
                        color = colors.onSurfaceVariant,
                        style = typography.bodySmall,
                    )
                }
            }
        }
        OkouCatalogSection("Faces") {
            Text("Geist Mono · code", style = OkouTextStyles.bodyMono)
            // The Web's `ui-serif` run-section label: the platform serif, italic, at half the muted
            // text's strength.
            Text(
                "Keep going · run-section label",
                color = colors.onSurfaceVariant.copy(alpha = 0.5f),
                style =
                    typography.bodyMedium.copy(
                        fontFamily = FontFamily.Serif,
                        fontStyle = FontStyle.Italic,
                    ),
            )
        }
    }
}

private class TypeRole(
    val name: String,
    val role: String,
    val style: (Typography) -> TextStyle,
)

private val TypeRoles =
    listOf(
        TypeRole("Large title · 34", "A screen's own title") { OkouTextStyles.largeTitle },
        TypeRole("Title · 28", "The heading of a full-screen moment") { it.headlineMedium },
        TypeRole("Title 2 · 22", "A page's heading") { it.titleLarge },
        TypeRole("Title 3 · 20", "A heading over reading text") { OkouTextStyles.title3 },
        TypeRole("Headline · 17", "A row's title among dense text") { it.titleMedium },
        TypeRole("Body · 17", "Reading text and input") { it.bodyLarge },
        TypeRole("Callout · 16", "A step quieter than body; composer controls") {
            OkouTextStyles.callout
        },
        TypeRole("Subheadline · 15", "A secondary line; a dense surface's body") { it.bodyMedium },
        TypeRole("Subheadline medium · 15", "A section header; a control's label") {
            it.titleSmall
        },
        TypeRole("Footnote · 13", "Supporting text and metadata") { it.bodySmall },
        TypeRole("Caption · 12", "A word or two") { it.labelMedium },
        TypeRole("Caption 2 · 11", "The floor; never a sentence") { it.labelSmall },
    )
