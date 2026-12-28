package ai.okou.android

import ai.okou.android.designsystem.foundations.okouColors
import android.os.Looper
import android.provider.Settings
import androidx.compose.foundation.ScrollState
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
import androidx.compose.ui.unit.height
import androidx.compose.ui.window.Dialog
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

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
    fun okouOutlinedTextFieldsCompensateLabelAndSupportingHeightAcrossFontScales() {
        val fontScale = mutableFloatStateOf(1f)
        val platformScale = mutableFloatStateOf(0f)
        var expectedLabeledMin = 0.dp
        renderThemedField(width = 220.dp, platformScale = platformScale, fontScale = fontScale) {
            val fieldWidth = with(LocalDensity.current) { 220.dp.roundToPx() }
            val labelHeight = okouFormLabelHeight("Workspace name", fieldWidth)
            val supportHeight = okouFormSupportingHeight(null, fieldWidth)
            expectedLabeledMin =
                OutlinedTextFieldDefaults.MinHeight +
                    labelHeight +
                    OkouFormLayout.SupportingTextGap +
                    supportHeight
            OkouOutlinedTextField(
                state = remember { TextFieldState() },
                label = "Workspace name",
                modifier = Modifier.testTag("labeled_text"),
            )
            OkouOutlinedSecureTextField(
                state = remember { TextFieldState() },
                label = "Workspace name",
                modifier = Modifier.testTag("labeled_secret"),
            )
            OkouOutlinedTextField(
                state = remember { TextFieldState() },
                label = "Verification code",
                modifier = Modifier.testTag("bare_text"),
                showLabel = false,
                reserveSupportingSpace = false,
            )
        }
        val labeledAt1x = heightOf("labeled_text")
        val secretAt1x = heightOf("labeled_secret")
        val bareAt1x = heightOf("bare_text")
        assertAtLeast("labeled field", labeledAt1x, expectedLabeledMin)
        assertAtLeast("secure field", secretAt1x, expectedLabeledMin)
        assertTrue(bareAt1x >= OutlinedTextFieldDefaults.MinHeight)
        assertTrue(bareAt1x < labeledAt1x)
        trigger { fontScale.floatValue = 2f }
        val labeledAt2x = heightOf("labeled_text")
        val secretAt2x = heightOf("labeled_secret")
        assertAtLeast("2x font-scale", labeledAt2x, expectedLabeledMin)
        assertAtLeast("2x font-scale secure", secretAt2x, expectedLabeledMin)
        assertTrue(labeledAt2x > labeledAt1x)
        assertTrue(secretAt2x > secretAt1x)
    }

    @Test
    fun okouOutlinedTextFieldMultilineGrowsInsteadOfShrinkingOutlineWhenSupportingWraps() {
        val platformScale = mutableFloatStateOf(0f)
        val supporting = mutableStateOf<String?>(null)
        var measuredSupport = 0.dp
        var measuredLabel = 0.dp
        val multilineMin = 112.dp
        fun expectedMin(support: Dp) =
            multilineMin + measuredLabel + OkouFormLayout.SupportingTextGap + support
        renderThemedField(width = 180.dp, platformScale = platformScale) {
            val fieldWidth = with(LocalDensity.current) { 180.dp.roundToPx() }
            measuredLabel = okouFormLabelHeight("Instructions", fieldWidth)
            measuredSupport = okouFormSupportingHeight(supporting.value, fieldWidth)
            OkouOutlinedTextField(
                state = remember { TextFieldState() },
                label = "Instructions",
                modifier = Modifier.testTag("multiline_field"),
                supportingText = supporting.value,
                isError = supporting.value != null,
                minInputHeight = multilineMin,
                lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 8),
            )
        }
        val field = compose.onNodeWithTag("multiline_field")
        val initialHeight = field.height()
        val initialSupport = measuredSupport
        assertAtLeast("initial multiline", initialHeight, expectedMin(initialSupport))
        trigger { supporting.value = wrappedError }
        val expandedHeight = field.height()
        val expandedSupport = measuredSupport
        assertTrue(expandedSupport > initialSupport)
        assertTrue(
            "Expected multiline field to grow by wrapped supporting delta instead of shrinking " +
                "the 112.dp outline ($initialHeight -> $expandedHeight, support " +
                "$initialSupport -> $expandedSupport)",
            expandedHeight - initialHeight >= expandedSupport - initialSupport - 1.dp,
        )
        assertAtLeast("expanded multiline", expandedHeight, expectedMin(expandedSupport))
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

    @Test
    fun okouOutlinedTextFieldKeepsHeightStableWhenSingleLineReferenceErrorAppears() {
        val platformScale = mutableFloatStateOf(0f)
        val referenceError = "Maximum code length is 2048."
        val errorMessage = mutableStateOf<String?>(null)
        renderThemedField(width = 360.dp, platformScale = platformScale) {
            OkouOutlinedTextField(
                state = remember { TextFieldState() },
                label = "Authorization code",
                modifier = Modifier.testTag("stable_field"),
                supportingText = errorMessage.value,
                supportingReferences = listOf(referenceError),
                isError = errorMessage.value != null,
            )
        }
        val field = compose.onNodeWithTag("stable_field")
        val idleHeight = field.height()
        trigger { errorMessage.value = referenceError }
        assertEquals(idleHeight, field.height())
    }

    @Test
    fun okouOutlinedTextFieldSupportingHeightAnimatesAndSnapsUnderReducedMotion() {
        val platformScale = mutableFloatStateOf(1f)
        val errorMessage = mutableStateOf<String?>(null)
        renderThemedField(width = 180.dp, platformScale = platformScale) {
            OkouOutlinedTextField(
                state = remember { TextFieldState() },
                label = "Name",
                modifier = Modifier.testTag("animated_field"),
                supportingText = errorMessage.value,
                supportingReferences = listOf("Required"),
                isError = errorMessage.value != null,
            )
        }
        assertAnimatesThenSnaps(
            node = compose.onNodeWithTag("animated_field"),
            platformScale = platformScale,
            expand = { errorMessage.value = wrappedError },
            collapse = { errorMessage.value = null },
        )
    }

    @Test
    fun okouOutlinedTextFieldSupportingHeightAnimationDefersToLayoutPhase() {
        val platformScale = mutableFloatStateOf(1f)
        val errorMessage = mutableStateOf<String?>(null)
        var frameCompositions = 0
        renderThemedField(width = 180.dp, platformScale = platformScale) {
            val state = remember { TextFieldState() }
            OkouOutlinedFieldFrame(
                label = "Name",
                showLabel = true,
                supportingText = errorMessage.value,
                reserveSupportingSpace = true,
                supportingReferences = listOf("Required"),
                isError = errorMessage.value != null,
                minInputHeight = OutlinedTextFieldDefaults.MinHeight,
                modifier = Modifier.testTag("animated_field"),
            ) { fieldModifier, labelContent, supportingContent ->
                SideEffect { frameCompositions++ }
                OutlinedTextField(
                    state = state,
                    modifier = fieldModifier,
                    textStyle = okouFormInputStyle(),
                    labelPosition = TextFieldLabelPosition.Above(),
                    label = labelContent,
                    supportingText = supportingContent,
                    isError = errorMessage.value != null,
                    shape = OkouTextFieldDefaults.shape,
                    colors = OkouTextFieldDefaults.colors(),
                )
            }
        }
        val field = compose.onNodeWithTag("animated_field")
        val initialHeight = field.height()
        compose.withManualClock {
            trigger { errorMessage.value = wrappedError }
            compose.drawFrame()
            val afterExpandStart = frameCompositions
            val heights =
                List(6) {
                    compose.drawFrame()
                    field.height()
                }
            compose.advanceAndSettle(DisclosureSettleMillis)
            val settledHeight = field.height()
            val reason =
                "Expected animated height between $initialHeight and $settledHeight, saw $heights"
            assertTrue(reason, heights.any { it > initialHeight && it < settledHeight })
            assertEquals(afterExpandStart, frameCompositions)
        }
    }

    @Test
    fun okouAnimateContentSizeAnimatesAtNormalMotionAndSnapsAtZeroPlatformScale() {
        val platformScale = mutableFloatStateOf(1f)
        val enabled = mutableStateOf(true)
        val expanded = mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalPlatformAnimationScale provides platformScale) {
                Box(Modifier.width(200.dp).testTag("size_box")) {
                    Box(Modifier.fillMaxWidth().okouAnimateContentSize(enabled = enabled.value)) {
                        Box(Modifier.fillMaxWidth().height(if (expanded.value) 120.dp else 40.dp))
                    }
                }
            }
        }
        val box = compose.onNodeWithTag("size_box")
        assertEquals(40.dp, box.height())
        assertAnimatesThenSnaps(
            node = box,
            platformScale = platformScale,
            expand = { expanded.value = true },
            collapse = { expanded.value = false },
            expectedExpanded = 120.dp,
        ) {
            // Disabling okouAnimateContentSize snaps immediately even at normal platform motion.
            trigger {
                platformScale.floatValue = 1f
                enabled.value = false
                expanded.value = true
            }
            compose.drawFrame()
            assertEquals(120.dp, box.height())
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
                            if (open.value)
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
            val still = inActivity.captureToImage()
            val pixels = still.toPixelMap()
            val mid = pixels.width / 2
            // The spinner keeps its muted status color.
            assertEquals(colors.onSurfaceVariant, pixels[pixels.width - 2, mid])
            assertEquals(colors.surface, pixels[5, 5])
            inActivity.assert(
                Matcher.expectValue(
                    SemanticsProperties.ProgressBarRangeInfo,
                    ProgressBarRangeInfo.Indeterminate,
                ),
            )
            compose.runOnIdle { open.value = true }
            inDialog
                .assertIsDisplayed()
                .assert(Matcher.expectValue(SemanticsProperties.StateDescription, "Static"))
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
    fun readingScrollDrawsViewportOutlineOnlyWhenContainerHasDirectFocus() {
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
        val readingBox = compose.onNodeWithTag("reading_box")
        val childFocused = readingBox.captureToImage().toPixelMap()
        assertEquals(Color.White, childFocused[2, childFocused.height / 2])
        readingBox.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        val containerFocused = readingBox.captureToImage().toPixelMap()
        assertEquals(Color.Red, containerFocused[2, containerFocused.height / 2])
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

    private fun SemanticsNodeInteraction.height(): Dp = getUnclippedBoundsInRoot().height

    private fun heightOf(tag: String): Dp = compose.onNodeWithTag(tag).height()

    private fun assertAtLeast(label: String, actual: Dp, min: Dp) =
        assertTrue("Expected $label height $actual >= $min", actual >= min - 1.dp)

    private fun SemanticsNodeInteraction.assertError(expected: String?) {
        if (expected == null) assertFalse(SemanticsProperties.Error in fetchSemanticsNode().config)
        else assert(Matcher.expectValue(SemanticsProperties.Error, expected))
    }

    private fun assertAnimatesThenSnaps(
        node: SemanticsNodeInteraction,
        platformScale: MutableFloatState,
        expand: () -> Unit,
        collapse: () -> Unit,
        expectedExpanded: Dp? = null,
        afterSnap: () -> Unit = {},
    ) {
        val initialHeight = node.height()
        compose.withManualClock {
            trigger(expand)
            val heights =
                List(6) {
                    compose.drawFrame()
                    node.height()
                }
            compose.advanceAndSettle(DisclosureSettleMillis)
            val settledHeight = node.height()
            if (expectedExpanded != null) assertEquals(expectedExpanded, settledHeight)
            else
                assertTrue(
                    "Expected $settledHeight > $initialHeight",
                    settledHeight > initialHeight,
                )
            val message =
                "Expected animated height between $initialHeight and $settledHeight, saw $heights"
            assertTrue(message, heights.any { it > initialHeight && it < settledHeight })
            // Keep Compose's MotionDurationScale at 1f so only rememberReducedMotion() snaps.
            trigger {
                platformScale.floatValue = 0f
                collapse()
            }
            compose.drawFrame()
            assertEquals(initialHeight, node.height())
            afterSnap()
        }
    }

    private fun trigger(update: () -> Unit) {
        compose.runOnIdle {
            update()
            Snapshot.sendApplyNotifications()
        }
        compose.waitForIdle()
    }
}
