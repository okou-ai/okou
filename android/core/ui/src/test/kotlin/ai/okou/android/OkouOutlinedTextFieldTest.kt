package ai.okou.android

import ai.okou.android.designsystem.foundations.okouColors
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.input.*
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.SemanticsMatcher as Matcher
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OkouOutlinedTextFieldTest {
    private val motion = TestMotionDurationScale()
    @get:Rule
    val compose = createComposeRule(ComposeUiTestConfig(motion, inputMode = InputMode.Keyboard))

    @Test
    fun bodyAndFieldSelectionFollowAppearanceAndPaletteChanges() {
        val dark = mutableStateOf(false)
        val palette = mutableStateOf(OkouColorPalette.CITRUS_SPARK)
        lateinit var body: TextSelectionColors
        lateinit var field: TextSelectionColors
        compose.setContent {
            OkouTheme(dark = dark.value, palette = palette.value) {
                body = LocalTextSelectionColors.current
                field = OkouTextFieldDefaults.colors().textSelectionColors
            }
        }

        fun assertSelection() = compose.runOnIdle {
            val colors = okouColors(dark.value, palette.value)
            assertEquals(colors.scheme.primary, body.handleColor)
            assertEquals(colors.textSelection, body)
            assertEquals(body, field)
            body.backgroundColor
        }

        val lightHighlight = assertSelection()
        compose.runOnIdle { dark.value = true }
        val darkHighlight = assertSelection()
        assertNotEquals(lightHighlight, darkHighlight)
        compose.runOnIdle { palette.value = OkouColorPalette.DEFAULT }
        assertNotEquals(darkHighlight, assertSelection())
    }

    @Test
    fun okouOutlinedTextFieldsExposeLabelAndErrorSemantics() {
        val supporting = mutableStateOf<String?>("Helpful guidance")
        val isError = mutableStateOf(false)
        renderThemedField(width = 240.dp) {
            OkouOutlinedTextField(
                state = remember { TextFieldState() },
                label = "Email",
                modifier = Modifier.testTag("text_field"),
                supportingText = supporting.value,
                isError = isError.value,
            )
            OkouOutlinedTextField(
                state = remember { TextFieldState() },
                label = "One-time code",
                modifier = Modifier.testTag("hidden_label_field"),
                showLabel = false,
                reserveSupportingSpace = false,
            )
            OkouOutlinedSecureTextField(
                state = remember { TextFieldState() },
                label = "Password",
                modifier = Modifier.testTag("secret_field"),
                supportingText = supporting.value,
                isError = isError.value,
            )
        }
        val textField = compose.onNodeWithTag("text_field")
        val hiddenLabelField = compose.onNodeWithTag("hidden_label_field")
        val secretField = compose.onNodeWithTag("secret_field")
        textField.assertContentDescriptionEquals("Email")
        hiddenLabelField.assertContentDescriptionEquals("One-time code")
        secretField.assertContentDescriptionEquals("Password")
        textField.assertError(null)
        secretField.assertError(null)
        trigger {
            supporting.value = "Invalid value"
            isError.value = true
        }
        textField.assertError("Invalid value")
        secretField.assertError("Invalid value")
        trigger {
            supporting.value = null
            isError.value = false
        }
        textField.assertError(null)
        secretField.assertError(null)
    }

    private fun renderThemedField(
        width: Dp,
        platformScale: MutableFloatState? = null,
        fontScale: MutableFloatState? = null,
        content: @Composable () -> Unit,
    ) = compose.setContent {
        val baseDensity = LocalDensity.current
        OkouTheme(dark = false) {
            CompositionLocalProvider(
                LocalDensity provides
                    if (fontScale != null) Density(baseDensity.density, fontScale.floatValue)
                    else baseDensity,
                LocalPlatformAnimationScale provides
                    (platformScale ?: LocalPlatformAnimationScale.current),
            ) {
                Column(Modifier.width(width)) { content() }
            }
        }
    }

    private fun SemanticsNodeInteraction.assertError(expected: String?) {
        if (expected == null) assertFalse(SemanticsProperties.Error in fetchSemanticsNode().config)
        else assert(Matcher.expectValue(SemanticsProperties.Error, expected))
    }

    private fun trigger(update: () -> Unit) {
        compose.runOnIdle {
            update()
            Snapshot.sendApplyNotifications()
        }
        compose.waitForIdle()
    }
}
