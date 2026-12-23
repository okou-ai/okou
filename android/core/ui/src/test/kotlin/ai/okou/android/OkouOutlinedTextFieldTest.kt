package ai.okou.android

import android.os.Looper
import android.provider.Settings
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.window.Dialog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Long enough for the no-bounce disclosure spring to come to rest. */
private const val DisclosureSettleMillis = 600L

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OkouOutlinedTextFieldTest {
    private val motion = TestMotionDurationScale()
    private val composeScale = motion.state

    @get:Rule
    val compose = createComposeRule(ComposeUiTestConfig(motion, inputMode = InputMode.Keyboard))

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

        compose.withManualClock {
            trigger { errorMessage.value = wrappedError }
            val heights = buildList {
                repeat(6) {
                    drawFrame()
                    add(field.getUnclippedBoundsInRoot().height)
                }
            }

            compose.mainClock.advanceTimeBy(DisclosureSettleMillis)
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
        }
    }

    @Test
    fun okouAnimateContentSizeAnimatesAtNormalMotionAndSnapsAtZeroPlatformScale() {
        val platformScale = mutableFloatStateOf(1f)
        val expanded = mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalPlatformAnimationScale provides platformScale) {
                Box(Modifier.width(200.dp).testTag("size_box")) {
                    Box(Modifier.fillMaxWidth().okouAnimateContentSize()) {
                        Box(Modifier.fillMaxWidth().height(if (expanded.value) 120.dp else 40.dp))
                    }
                }
            }
        }
        val box = compose.onNodeWithTag("size_box")
        assertEquals(40.dp, box.getUnclippedBoundsInRoot().height)

        compose.withManualClock {
            trigger { expanded.value = true }
            val heights = buildList {
                repeat(6) {
                    drawFrame()
                    add(box.getUnclippedBoundsInRoot().height)
                }
            }

            compose.mainClock.advanceTimeBy(DisclosureSettleMillis)
            compose.waitForIdle()
            assertEquals(120.dp, box.getUnclippedBoundsInRoot().height)
            assertTrue(
                "Expected intermediate animated height between 40.dp and 120.dp, saw $heights",
                heights.any { it > 40.dp && it < 120.dp },
            )

            // Keep Compose's MotionDurationScale at 1f so only rememberReducedMotion() snaps.
            trigger {
                platformScale.floatValue = 0f
                expanded.value = false
            }
            drawFrame()
            assertEquals(40.dp, box.getUnclippedBoundsInRoot().height)
        }
    }

    @Test
    fun okouAnimateContentSizeSnapsWhenDisabledEvenAtNormalMotion() {
        val platformScale = mutableFloatStateOf(1f)
        val expanded = mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalPlatformAnimationScale provides platformScale) {
                Box(Modifier.width(200.dp).testTag("disabled_box")) {
                    Box(Modifier.fillMaxWidth().okouAnimateContentSize(enabled = false)) {
                        Box(Modifier.fillMaxWidth().height(if (expanded.value) 120.dp else 40.dp))
                    }
                }
            }
        }
        val box = compose.onNodeWithTag("disabled_box")
        assertEquals(40.dp, box.getUnclippedBoundsInRoot().height)

        compose.withManualClock {
            trigger { expanded.value = true }
            drawFrame()
            assertEquals(120.dp, box.getUnclippedBoundsInRoot().height)
        }
    }

    @Test
    fun workspaceFeedbackHostSnackbarHeightSnapsAtZeroPlatformScale() {
        val platformScale = mutableFloatStateOf(0f)
        val snackbar = SnackbarHostState()
        val content =
            mutableStateOf(
                ChatFeedbackContent(
                    message = "Saved",
                    actionLabel = null,
                    enabled = true,
                    showDismiss = false,
                ),
            )
        compose.setContent {
            OkouTheme {
                CompositionLocalProvider(LocalPlatformAnimationScale provides platformScale) {
                    Box(Modifier.width(200.dp)) {
                        WorkspaceFeedbackHost(
                            state = snackbar,
                            modifier = Modifier,
                            manageTimeout = false,
                            surfaceModifier = Modifier.testTag("feedback_surface"),
                        )
                    }
                }
            }
            LaunchedEffect(snackbar) { snackbar.showSnackbar(ChatFeedbackSnackbar(content)) }
        }
        val surface = compose.onNodeWithTag("feedback_surface")
        val initialHeight = surface.getUnclippedBoundsInRoot().height

        compose.withManualClock {
            trigger {
                content.value =
                    content.value.copy(
                        message =
                            "Unable to save changes right now because the workspace policy " +
                                "requires re-verification before retrying.",
                    )
            }
            drawFrame()
            val snappedHeight = surface.getUnclippedBoundsInRoot().height
            compose.mainClock.advanceTimeBy(DisclosureSettleMillis)
            compose.waitForIdle()
            val settledHeight = surface.getUnclippedBoundsInRoot().height
            assertTrue(
                "Expected snackbar message growth ($initialHeight -> $settledHeight)",
                settledHeight > initialHeight,
            )
            assertEquals(settledHeight, snappedHeight)
        }
    }

    @Test
    fun livePlatformAndComposeScaleKeepThePrimaryArcStableAcrossWindows() {
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        val setting = Settings.Global.ANIMATOR_DURATION_SCALE
        val saved = Settings.Global.getString(resolver, setting)
        val open = mutableStateOf(false)
        val colors = lightColorScheme(onSurfaceVariant = Color.Red, surface = Color.White)
        val inActivity = compose.onNodeWithTag("activity_progress")
        val inDialog = compose.onNodeWithTag("dialog_progress")
        try {
            Settings.Global.putFloat(resolver, setting, 0f)
            compose.setContent {
                MaterialTheme(colorScheme = colors) {
                    Surface {
                        Column {
                            OkouCircularProgressIndicator(Modifier.testTag("activity_progress"))
                            if (open.value) {
                                Dialog(onDismissRequest = {}) {
                                    Surface(Modifier.size(80.dp)) {
                                        Box(contentAlignment = Alignment.Center) {
                                            val reducedMotion = rememberReducedMotion()
                                            OkouCircularProgressIndicator(
                                                Modifier.testTag("dialog_progress").semantics {
                                                    stateDescription =
                                                        if (reducedMotion) "Static" else "Animated"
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
            val still = inActivity.captureToImage()
            val pixels = still.toPixelMap()
            val mid = pixels.width / 2
            // The spinner is iOS's muted system spinner, `onSurfaceVariant`, not ink `primary`.
            assertEquals(colors.onSurfaceVariant, pixels[pixels.width - 2, mid])
            assertEquals(colors.surface, pixels[5, 5])
            inActivity.assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.ProgressBarRangeInfo,
                    ProgressBarRangeInfo.Indeterminate,
                ),
            )

            compose.runOnIdle { open.value = true }
            inDialog
                .assertIsDisplayed()
                .assert(
                    SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Static"),
                )

            compose.runOnIdle {
                open.value = false
                composeScale.floatValue = 0f
            }
            Settings.Global.putFloat(resolver, setting, 1f)
            compose.runOnIdle { shadowOf(Looper.getMainLooper()).idle() }
            assertTrue(
                still.asAndroidBitmap().sameAs(inActivity.captureToImage().asAndroidBitmap()),
            )

            compose.withManualClock {
                compose.runOnIdle { composeScale.floatValue = 1f }
                compose.mainClock.advanceTimeBy(352)
                val first = inActivity.captureToImage().asAndroidBitmap()
                compose.mainClock.advanceTimeBy(200)
                assertFalse(first.sameAs(inActivity.captureToImage().asAndroidBitmap()))
            }
        } finally {
            Settings.Global.putString(resolver, setting, saved)
        }
    }

    @Test
    fun descendantInputFocusDoesNotDrawReadingScrollOutline() {
        val scroll = ScrollState(0)
        val colors = lightColorScheme(onSurface = Color.Red, surface = Color.White)
        compose.setContent {
            MaterialTheme(colorScheme = colors) {
                Surface(color = Color.White) {
                    Box(
                        Modifier.size(200.dp, 120.dp)
                            .testTag("reading_box")
                            .keyboardReadingScroll(scroll),
                    ) {
                        val focus = remember { FocusRequester() }
                        val state = remember { TextFieldState() }
                        Column(Modifier.padding(16.dp)) {
                            OutlinedTextField(
                                state = state,
                                modifier =
                                    Modifier.fillMaxWidth()
                                        .focusRequester(focus)
                                        .testTag("child_input"),
                            )
                            Box(Modifier.fillMaxWidth().height(160.dp))
                        }
                        LaunchedEffect(Unit) { focus.requestFocus() }
                    }
                }
            }
        }

        compose.runOnIdle { assertTrue(scroll.canScrollForward) }
        compose.onNodeWithTag("child_input").assertIsFocused()
        val pixels = compose.onNodeWithTag("reading_box").captureToImage().toPixelMap()
        assertEquals(Color.White, pixels[2, pixels.height / 2])
    }

    @Test
    fun focusedScrollableReadingContainerDrawsViewportOutline() {
        val scroll = ScrollState(0)
        val colors = lightColorScheme(onSurface = Color.Red, surface = Color.White)
        compose.setContent {
            MaterialTheme(colorScheme = colors) {
                Surface(color = Color.White) {
                    Box(
                        Modifier.size(200.dp, 120.dp)
                            .testTag("reading_box")
                            .keyboardReadingScroll(scroll),
                    ) {
                        Box(Modifier.fillMaxWidth().height(240.dp))
                    }
                }
            }
        }

        compose.runOnIdle { assertTrue(scroll.canScrollForward) }
        val readingBox = compose.onNodeWithTag("reading_box")
        readingBox.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        val pixels = readingBox.captureToImage().toPixelMap()
        assertEquals(Color.Red, pixels[2, pixels.height / 2])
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
