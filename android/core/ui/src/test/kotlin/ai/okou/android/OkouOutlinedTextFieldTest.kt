package ai.okou.android

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OkouOutlinedTextFieldTest {
    private val composeScale = mutableFloatStateOf(1f)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor: Float
                get() = composeScale.floatValue
        }

    @get:Rule val compose = createComposeRule(ComposeUiTestConfig(motion))

    private val wrappedError =
        "This validation error is long enough to wrap across multiple supporting lines inside " +
            "the shared outlined text field."

    @Test
    fun okouOutlinedTextFieldsCompensateLabelAndSupportingHeightAcrossFontScales() {
        val fontScale = mutableFloatStateOf(1f)
        val platformScale = mutableFloatStateOf(0f)
        var expectedLabeledMin = 0.dp
        val textState = TextFieldState()
        val secretState = TextFieldState()
        val bareState = TextFieldState()
        compose.setContent {
            val baseDensity = LocalDensity.current
            OkouTheme(dark = false) {
                CompositionLocalProvider(
                    LocalDensity provides Density(baseDensity.density, fontScale.floatValue),
                    LocalPlatformAnimationScale provides platformScale,
                ) {
                    val fieldWidth = with(LocalDensity.current) { 220.dp.roundToPx() }
                    val labelHeight = okouFormLabelHeight("Workspace name", fieldWidth)
                    val supportHeight = okouFormSupportingHeight(null, fieldWidth)
                    expectedLabeledMin =
                        OutlinedTextFieldDefaults.MinHeight +
                            labelHeight +
                            OkouFormLayout.SupportingTextGap +
                            supportHeight
                    Column(Modifier.width(220.dp)) {
                        OkouOutlinedTextField(
                            state = textState,
                            label = "Workspace name",
                            modifier = Modifier.testTag("labeled_text"),
                        )
                        OkouOutlinedSecureTextField(
                            state = secretState,
                            label = "Workspace name",
                            modifier = Modifier.testTag("labeled_secret"),
                        )
                        OkouOutlinedTextField(
                            state = bareState,
                            label = "Verification code",
                            modifier = Modifier.testTag("bare_text"),
                            showLabel = false,
                            reserveSupportingSpace = false,
                        )
                    }
                }
            }
        }

        val labeledAt1x = compose.onNodeWithTag("labeled_text").getUnclippedBoundsInRoot().height
        val secretAt1x = compose.onNodeWithTag("labeled_secret").getUnclippedBoundsInRoot().height
        val bareAt1x = compose.onNodeWithTag("bare_text").getUnclippedBoundsInRoot().height
        assertTrue(
            "Expected labeled field height $labeledAt1x >= $expectedLabeledMin",
            labeledAt1x >= expectedLabeledMin - 1.dp,
        )
        assertTrue(
            "Expected secure field height $secretAt1x >= $expectedLabeledMin",
            secretAt1x >= expectedLabeledMin - 1.dp,
        )
        assertTrue(bareAt1x >= OutlinedTextFieldDefaults.MinHeight)
        assertTrue(bareAt1x < labeledAt1x)

        trigger { fontScale.floatValue = 2f }
        val labeledAt2x = compose.onNodeWithTag("labeled_text").getUnclippedBoundsInRoot().height
        val secretAt2x = compose.onNodeWithTag("labeled_secret").getUnclippedBoundsInRoot().height
        assertTrue(
            "Expected 2x font-scale height $labeledAt2x >= $expectedLabeledMin",
            labeledAt2x >= expectedLabeledMin - 1.dp,
        )
        assertTrue(
            "Expected 2x font-scale secure height $secretAt2x >= $expectedLabeledMin",
            secretAt2x >= expectedLabeledMin - 1.dp,
        )
        assertTrue(labeledAt2x > labeledAt1x)
        assertTrue(secretAt2x > secretAt1x)
    }

    @Test
    fun okouOutlinedTextFieldMultilineGrowsInsteadOfShrinkingOutlineWhenSupportingWraps() {
        val platformScale = mutableFloatStateOf(0f)
        val supporting = mutableStateOf<String?>(null)
        val state = TextFieldState()
        var measuredSupport = 0.dp
        var measuredLabel = 0.dp
        val multilineMin = 112.dp
        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(LocalPlatformAnimationScale provides platformScale) {
                    val fieldWidth = with(LocalDensity.current) { 180.dp.roundToPx() }
                    measuredLabel = okouFormLabelHeight("Instructions", fieldWidth)
                    measuredSupport = okouFormSupportingHeight(supporting.value, fieldWidth)
                    Box(Modifier.width(180.dp)) {
                        OkouOutlinedTextField(
                            state = state,
                            label = "Instructions",
                            modifier = Modifier.testTag("multiline_field"),
                            supportingText = supporting.value,
                            isError = supporting.value != null,
                            minInputHeight = multilineMin,
                            lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 8),
                        )
                    }
                }
            }
        }

        val field = compose.onNodeWithTag("multiline_field")
        val initialHeight = field.getUnclippedBoundsInRoot().height
        val initialSupport = measuredSupport
        assertTrue(
            initialHeight >=
                multilineMin + measuredLabel + OkouFormLayout.SupportingTextGap + initialSupport -
                    1.dp,
        )

        trigger { supporting.value = wrappedError }
        val expandedHeight = field.getUnclippedBoundsInRoot().height
        val expandedSupport = measuredSupport
        assertTrue(expandedSupport > initialSupport)
        assertTrue(
            "Expected multiline field to grow by wrapped supporting delta instead of shrinking " +
                "the 112.dp outline ($initialHeight -> $expandedHeight, support " +
                "$initialSupport -> $expandedSupport)",
            expandedHeight - initialHeight >= expandedSupport - initialSupport - 1.dp,
        )
        assertTrue(
            expandedHeight >=
                multilineMin + measuredLabel + OkouFormLayout.SupportingTextGap + expandedSupport -
                    1.dp,
        )
    }

    @Test
    fun okouOutlinedTextFieldsExposeLabelAndErrorSemantics() {
        val supporting = mutableStateOf<String?>("Helpful guidance")
        val isError = mutableStateOf(false)
        val textState = TextFieldState()
        val hiddenLabelState = TextFieldState()
        val secretState = TextFieldState()
        compose.setContent {
            OkouTheme(dark = false) {
                Column(Modifier.width(240.dp)) {
                    OkouOutlinedTextField(
                        state = textState,
                        label = "Email",
                        modifier = Modifier.testTag("text_field"),
                        supportingText = supporting.value,
                        isError = isError.value,
                    )
                    OkouOutlinedTextField(
                        state = hiddenLabelState,
                        label = "One-time code",
                        modifier = Modifier.testTag("hidden_label_field"),
                        showLabel = false,
                        reserveSupportingSpace = false,
                    )
                    OkouOutlinedSecureTextField(
                        state = secretState,
                        label = "Password",
                        modifier = Modifier.testTag("secret_field"),
                        supportingText = supporting.value,
                        isError = isError.value,
                    )
                }
            }
        }

        val textField = compose.onNodeWithTag("text_field")
        val hiddenLabelField = compose.onNodeWithTag("hidden_label_field")
        val secretField = compose.onNodeWithTag("secret_field")

        textField.assertContentDescriptionEquals("Email")
        hiddenLabelField.assertContentDescriptionEquals("One-time code")
        secretField.assertContentDescriptionEquals("Password")
        assertFalse(SemanticsProperties.Error in textField.fetchSemanticsNode().config)
        assertFalse(SemanticsProperties.Error in secretField.fetchSemanticsNode().config)

        trigger {
            supporting.value = "Invalid value"
            isError.value = true
        }
        textField.assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, "Invalid value"))
        secretField.assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, "Invalid value"))

        trigger {
            supporting.value = null
            isError.value = false
        }
        assertFalse(SemanticsProperties.Error in textField.fetchSemanticsNode().config)
        assertFalse(SemanticsProperties.Error in secretField.fetchSemanticsNode().config)
    }

    @Test
    fun okouOutlinedTextFieldKeepsHeightStableWhenSingleLineReferenceErrorAppears() {
        val platformScale = mutableFloatStateOf(0f)
        val referenceError = "Maximum code length is 2048."
        val errorMessage = mutableStateOf<String?>(null)
        val state = TextFieldState()
        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(LocalPlatformAnimationScale provides platformScale) {
                    Box(Modifier.width(360.dp)) {
                        OkouOutlinedTextField(
                            state = state,
                            label = "Authorization code",
                            modifier = Modifier.testTag("stable_field"),
                            supportingText = errorMessage.value,
                            supportingReferences = listOf(referenceError),
                            isError = errorMessage.value != null,
                        )
                    }
                }
            }
        }

        val field = compose.onNodeWithTag("stable_field")
        val idleHeight = field.getUnclippedBoundsInRoot().height
        trigger { errorMessage.value = referenceError }
        assertEquals(idleHeight, field.getUnclippedBoundsInRoot().height)
    }

    @Test
    fun okouOutlinedTextFieldSupportingHeightAnimatesAndSnapsUnderReducedMotion() {
        val platformScale = mutableFloatStateOf(1f)
        val errorMessage = mutableStateOf<String?>(null)
        val state = TextFieldState()
        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(LocalPlatformAnimationScale provides platformScale) {
                    Box(Modifier.width(180.dp)) {
                        OkouOutlinedTextField(
                            state = state,
                            label = "Name",
                            modifier = Modifier.testTag("animated_field"),
                            supportingText = errorMessage.value,
                            supportingReferences = listOf("Required"),
                            isError = errorMessage.value != null,
                        )
                    }
                }
            }
        }

        val field = compose.onNodeWithTag("animated_field")
        val initialHeight = field.getUnclippedBoundsInRoot().height

        compose.mainClock.autoAdvance = false
        try {
            trigger { errorMessage.value = wrappedError }
            val heights = buildList {
                repeat(6) {
                    drawFrame()
                    add(field.getUnclippedBoundsInRoot().height)
                }
            }

            compose.mainClock.advanceTimeBy(OkouMotion.Medium1.toLong() + 64L)
            compose.waitForIdle()
            val settledHeight = field.getUnclippedBoundsInRoot().height
            assertTrue(
                "Expected wrapped error height ($initialHeight -> $settledHeight)",
                settledHeight > initialHeight,
            )
            assertTrue(
                "Expected animated height between $initialHeight and $settledHeight, saw $heights",
                heights.any { it > initialHeight && it < settledHeight },
            )

            // Keep Compose's MotionDurationScale at 1f so only rememberReducedMotion() snaps.
            trigger {
                platformScale.floatValue = 0f
                errorMessage.value = null
            }
            drawFrame()
            assertEquals(initialHeight, field.getUnclippedBoundsInRoot().height)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun trigger(update: () -> Unit) {
        compose.runOnIdle {
            update()
            Snapshot.sendApplyNotifications()
        }
        compose.waitForIdle()
    }

    private fun drawFrame() {
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
    }
}
