package ai.okou.android

import ai.okou.android.api.generated.AndroidUpdates
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.auth.SessionEntryScreen
import ai.okou.android.auth.SessionStage
import ai.okou.android.auth.SessionUiState
import ai.okou.android.auth.WorkspaceChooser
import ai.okou.android.auth.WorkspaceLogo
import ai.okou.android.auth.WorkspaceMembership
import ai.okou.android.chat.ChatArtifactActions
import ai.okou.android.chat.ConfirmedProject
import ai.okou.android.chat.ConnectorOptionRow
import ai.okou.android.chat.DraftSendDestination
import ai.okou.android.chat.FirstInputDestinationSheet
import ai.okou.android.chat.MessageArtifactCard
import ai.okou.android.chat.ProjectMovePicker
import ai.okou.android.chat.ReplyArtifact
import ai.okou.android.connectors.ConnectorAccountPolicyRow
import ai.okou.android.connectors.ConnectorChevron
import ai.okou.android.connectors.ConnectorMemberPolicy
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.preferences.PaletteSelectionSheet
import ai.okou.android.updates.UpdateCheck
import ai.okou.android.updates.UpdateSheet
import ai.okou.android.updates.UpdateTransfer
import ai.okou.android.updates.UpdateUiState
import ai.okou.android.updates.updateRelease
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.EventListener
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AdaptivePanelAndIconBaselineTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun updateSheetUsesSharedSettingsSheetChromeAndTitleLarge() {
        val state =
            UpdateUiState(
                installedVersion = "0.12.0",
                info = AndroidUpdates(null, updateRelease("0.13.0")),
                check = UpdateCheck.Checked,
                transfer = UpdateTransfer.Idle,
                sdk = 35,
            )
        compose.setContent {
            OkouTheme(false) {
                UpdateSheet(
                    state = state,
                    check = {},
                    download = {},
                    install = {},
                    installProgress = null,
                    close = {},
                )
            }
        }

        val sheet =
            compose.onNodeWithTag("update-sheet").assertIsDisplayed().getUnclippedBoundsInRoot()
        compose.onNodeWithTag("compact-panel-top-app-bar").assertDoesNotExist()
        val heading = compose.onNodeWithText("App updates").assertIsDisplayed()
        val headingBounds = heading.getUnclippedBoundsInRoot()
        val closeBounds =
            compose.onNodeWithText("Close").assertIsDisplayed().getUnclippedBoundsInRoot()
        val primaryBounds =
            compose.onNodeWithText("Download update").assertIsDisplayed().getUnclippedBoundsInRoot()

        assertDpEquals(16f, (headingBounds.left - sheet.left).value)
        assertDpEquals(16f, (closeBounds.left - sheet.left).value)
        assertDpEquals(16f, (sheet.right - primaryBounds.right).value)
        assertDpEquals(22f, (sheet.bottom - closeBounds.bottom).value)

        val headingStyle = textStyleOf(heading)
        assertEquals(22.sp, headingStyle.fontSize)
        assertEquals(28.sp, headingStyle.lineHeight)
        assertEquals(FontWeight.Normal, headingStyle.fontWeight)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h440dp")
    fun updateSheetShortWindowUsesFullWidthChromeAndCompactMetadata() {
        val state =
            UpdateUiState(
                installedVersion = "0.12.0",
                info = AndroidUpdates(null, updateRelease("0.13.0")),
                check = UpdateCheck.Checked,
                transfer = UpdateTransfer.Idle,
                sdk = 35,
            )
        compose.setContent {
            OkouTheme(false) {
                UpdateSheet(
                    state = state,
                    check = {},
                    download = {},
                    install = {},
                    installProgress = null,
                    close = {},
                )
            }
        }

        val sheet =
            compose.onNodeWithTag("update-sheet").assertIsDisplayed().getUnclippedBoundsInRoot()
        val bar =
            compose
                .onNodeWithTag("compact-panel-top-app-bar")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        val divider =
            compose
                .onNodeWithTag("compact-panel-divider")
                .assertIsDisplayed()
                .assertHeightIsEqualTo(1.dp)
                .getUnclippedBoundsInRoot()
        assertEquals(sheet.left, bar.left)
        assertEquals(sheet.right, bar.right)
        assertEquals(sheet.top, bar.top)
        assertEquals(bar.bottom, divider.top)
        assertEquals(bar.left, divider.left)
        assertEquals(bar.right, divider.right)
        compose.onNodeWithText("App updates").assertIsDisplayed()
        val installed =
            compose
                .onNodeWithText("Current version: 0.12.0")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        val closeBounds =
            compose.onNodeWithText("Close").assertIsDisplayed().getUnclippedBoundsInRoot()
        val primaryBounds =
            compose.onNodeWithText("Download update").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertDpEquals(16f, (installed.left - sheet.left).value)
        assertDpEquals(16f, (closeBounds.left - sheet.left).value)
        assertDpEquals(16f, (sheet.right - primaryBounds.right).value)
        assertDpEquals(12f, (sheet.bottom - closeBounds.bottom).value)
        compose.onNode(hasContentDescription("Package: ", substring = true)).assertIsDisplayed()
    }

    @Test
    fun settingsChoiceAndRadioRowsUseUnifiedMaterial3ListGeometry() {
        var expectedOnSurface = Color.Unspecified
        var expectedOnSurfaceVariant = Color.Unspecified
        var expectedDisabled = Color.Unspecified
        compose.setContent {
            OkouTheme(false) {
                expectedOnSurface = MaterialTheme.colorScheme.onSurface
                expectedOnSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
                expectedDisabled = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                Column(Modifier.width(360.dp)) {
                    SettingsChoiceRow(
                        label = "Selectable choice",
                        selected = true,
                        enabled = true,
                        onClick = {},
                        modifier = Modifier.testTag("choice-selectable"),
                        leading = {
                            Icon(
                                painterResource(UiR.drawable.okou_ic_folder),
                                contentDescription = null,
                            )
                        },
                    )
                    SettingsChoiceRow(
                        label = "Action choice",
                        selected = false,
                        enabled = true,
                        onClick = {},
                        modifier = Modifier.testTag("choice-action"),
                        leading = {
                            Icon(
                                painterResource(R.drawable.ic_create_new_folder),
                                contentDescription = null,
                            )
                        },
                        selectable = false,
                    )
                    SettingsRadioRow(
                        title = "Single-line model",
                        selected = true,
                        enabled = true,
                        supportingText = null,
                        modifier = Modifier.testTag("radio-single"),
                        onClick = {},
                    )
                    SettingsRadioRow(
                        title = "Two-line model",
                        selected = false,
                        enabled = true,
                        supportingText = "Balances quality and speed",
                        modifier = Modifier.testTag("radio-two-line"),
                        onClick = {},
                    )
                    ConnectorOptionRow(
                        title = "Enabled option with a long wrapping headline to span full width",
                        onClick = {},
                        modifier = Modifier.testTag("option-enabled"),
                        enabled = true,
                        supportingText = "Ready",
                    )
                    ConnectorOptionRow(
                        title = "Disabled option",
                        onClick = {},
                        modifier = Modifier.testTag("option-disabled"),
                        enabled = false,
                        supportingText = "Preparing",
                    )
                }
            }
        }

        val selectableRow =
            compose
                .onNodeWithTag("choice-selectable")
                .assertIsDisplayed()
                .assertIsSelected()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
                .getUnclippedBoundsInRoot()
        val selectableLabelNode =
            compose.onNodeWithText("Selectable choice", useUnmergedTree = true)
        val selectableLabel = selectableLabelNode.getUnclippedBoundsInRoot()
        assertDpEquals(56f, (selectableRow.bottom - selectableRow.top).value)
        assertDpEquals(52f, (selectableLabel.left - selectableRow.left).value)
        assertDpEquals(52f, (selectableRow.right - selectableLabel.right).value)
        val choiceStyle = textStyleOf(selectableLabelNode)
        assertEquals(16.sp, choiceStyle.fontSize)
        assertEquals(24.sp, choiceStyle.lineHeight)
        assertEquals(FontWeight.Normal, choiceStyle.fontWeight)

        val actionRow =
            compose
                .onNodeWithTag("choice-action")
                .assertIsDisplayed()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
                .getUnclippedBoundsInRoot()
        val actionLabel =
            compose
                .onNodeWithText("Action choice", useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
        assertDpEquals(56f, (actionRow.bottom - actionRow.top).value)
        assertDpEquals(52f, (actionLabel.left - actionRow.left).value)
        assertDpEquals(16f, (actionRow.right - actionLabel.right).value)

        val radioSingle = compose.onNodeWithTag("radio-single").getUnclippedBoundsInRoot()
        val radioSingleLabelNode =
            compose.onNodeWithText("Single-line model", useUnmergedTree = true)
        val radioSingleLabel = radioSingleLabelNode.getUnclippedBoundsInRoot()
        assertDpEquals(56f, (radioSingle.bottom - radioSingle.top).value)
        assertDpEquals(16f, (radioSingleLabel.left - radioSingle.left).value)
        val radioStyle = textStyleOf(radioSingleLabelNode)
        assertEquals(16.sp, radioStyle.fontSize)
        assertEquals(24.sp, radioStyle.lineHeight)
        assertEquals(FontWeight.Normal, radioStyle.fontWeight)

        val radioTwoLine = compose.onNodeWithTag("radio-two-line").getUnclippedBoundsInRoot()
        val supportingStyle =
            textStyleOf(
                compose.onNodeWithText("Balances quality and speed", useUnmergedTree = true),
            )
        assertTrue((radioTwoLine.bottom - radioTwoLine.top) >= 72.dp)
        assertEquals(14.sp, supportingStyle.fontSize)
        assertEquals(20.sp, supportingStyle.lineHeight)

        val enabledOption = compose.onNodeWithTag("option-enabled").getUnclippedBoundsInRoot()
        val enabledOptionTitle =
            compose.onNodeWithText(
                "Enabled option with a long wrapping headline to span full width",
                useUnmergedTree = true,
            )
        val enabledOptionSupport = compose.onNodeWithText("Ready", useUnmergedTree = true)
        assertTrue((enabledOption.bottom - enabledOption.top) >= 72.dp)
        assertDpEquals(
            52f,
            (enabledOptionTitle.getUnclippedBoundsInRoot().left - enabledOption.left).value,
        )
        assertDpEquals(
            52f,
            (enabledOption.right - enabledOptionTitle.getUnclippedBoundsInRoot().right).value,
        )
        assertEquals(expectedOnSurface, textStyleOf(enabledOptionTitle).color)
        assertEquals(expectedOnSurfaceVariant, textStyleOf(enabledOptionSupport).color)

        val disabledOptionTitle = compose.onNodeWithText("Disabled option", useUnmergedTree = true)
        val disabledOptionSupport = compose.onNodeWithText("Preparing", useUnmergedTree = true)
        assertEquals(expectedDisabled, textStyleOf(disabledOptionTitle).color)
        assertEquals(expectedDisabled, textStyleOf(disabledOptionSupport).color)
    }

    @Test
    fun projectDestinationAndMovePickersShareChoicePanelGeometry() {
        val longProjectName =
            "Quarterly planning notes for international customer operations and launch readiness"
        val showMovePicker = mutableStateOf(false)
        compose.setContent {
            OkouTheme(false) {
                if (!showMovePicker.value) {
                    FirstInputDestinationSheet(
                        projects =
                            listOf(
                                ConfirmedProject(
                                    "proj-1",
                                    longProjectName,
                                    "2026-12-06T00:00:00Z",
                                    "2026-12-06T00:00:00Z",
                                ),
                            ),
                        selected = DraftSendDestination(projectId = "proj-1"),
                        dismiss = {},
                        select = {},
                        nameProject = {},
                    )
                } else {
                    ProjectMovePicker(
                        projects =
                            listOf(
                                ConfirmedProject(
                                    "proj-1",
                                    "Operations",
                                    "2026-12-06T00:00:00Z",
                                    "2026-12-06T00:00:00Z",
                                ),
                            ),
                        canMoveOutside = true,
                        dismiss = {},
                        move = {},
                        nameProject = {},
                    )
                }
            }
        }

        val selectedRow =
            compose
                .onNodeWithText(longProjectName)
                .assertIsDisplayed()
                .assertIsSelected()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
        val selectedBounds = selectedRow.getUnclippedBoundsInRoot()
        val labelNode = compose.onNodeWithText(longProjectName, useUnmergedTree = true)
        val labelBounds = labelNode.getUnclippedBoundsInRoot()
        assertTrue((selectedBounds.bottom - selectedBounds.top) >= 56.dp)
        assertDpEquals(52f, (labelBounds.left - selectedBounds.left).value)
        assertDpEquals(52f, (selectedBounds.right - labelBounds.right).value)
        assertTrue(textLayoutOf(labelNode).lineCount > 1)
        assertFalse(textLayoutOf(labelNode).hasVisualOverflow)

        val createRow =
            compose.onNodeWithText("New Project").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertDpEquals(56f, (createRow.bottom - createRow.top).value)

        compose.runOnIdle { showMovePicker.value = true }

        val moveRow =
            compose
                .onNodeWithText("Operations")
                .assertIsDisplayed()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        val moveBounds = moveRow.getUnclippedBoundsInRoot()
        val moveLabel =
            compose.onNodeWithText("Operations", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertDpEquals(56f, (moveBounds.bottom - moveBounds.top).value)
        assertDpEquals(52f, (moveLabel.left - moveBounds.left).value)
        assertDpEquals(16f, (moveBounds.right - moveLabel.right).value)
    }

    @Test
    fun workspaceEntryAndChooserShareFortyDpAvatarRowBaseline() {
        val workspaces =
            listOf(
                WorkspaceMembership("org-a", "Acme Workspace", "org:member"),
                WorkspaceMembership("org-b", "Beta Workspace", "org:member"),
            )
        var groupSurfaceColor = 0
        val showChooser = mutableStateOf(false)
        compose.setContent {
            OkouTheme(false) {
                groupSurfaceColor = MaterialTheme.colorScheme.surfaceContainerLow.toArgb()
                if (!showChooser.value) {
                    SessionEntryScreen(
                        state =
                            SessionUiState(
                                generation = 1L,
                                stage = SessionStage.ChooseWorkspace,
                                memberships = workspaces,
                            ),
                        retry = {},
                        chooseWorkspace = {},
                        signOut = {},
                    )
                } else {
                    WorkspaceChooser(
                        currentId = "org-a",
                        memberships = workspaces,
                        workspaceSwitch = null,
                        canSwitch = true,
                        chooseWorkspace = {},
                        dismiss = {},
                    )
                }
            }
        }

        val entryRow = compose.onNodeWithText("Acme Workspace").assertIsDisplayed()
        val entryRowBounds = entryRow.getUnclippedBoundsInRoot()
        val entryLabelNode = compose.onNodeWithText("Acme Workspace", useUnmergedTree = true)
        val entryLabelBounds = entryLabelNode.getUnclippedBoundsInRoot()
        assertDpEquals(60f, (entryRowBounds.bottom - entryRowBounds.top).value)
        assertDpEquals(68f, (entryLabelBounds.left - entryRowBounds.left).value)
        assertDpEquals(52f, (entryRowBounds.right - entryLabelBounds.right).value)
        val entryStyle = textStyleOf(entryLabelNode)
        assertEquals(16.sp, entryStyle.fontSize)
        assertEquals(24.sp, entryStyle.lineHeight)
        assertEquals(FontWeight.Normal, entryStyle.fontWeight)
        val rowPixels = entryRow.captureToImage().toPixelMap()
        assertEquals(
            groupSurfaceColor,
            rowPixels[rowPixels.width / 2, rowPixels.height - 2].toArgb(),
        )

        compose.runOnIdle { showChooser.value = true }

        val chooserRow =
            compose
                .onNodeWithText("Acme Workspace")
                .assertIsDisplayed()
                .assertIsSelected()
                .getUnclippedBoundsInRoot()
        val chooserLabelNode = compose.onNodeWithText("Acme Workspace", useUnmergedTree = true)
        val chooserLabelBounds = chooserLabelNode.getUnclippedBoundsInRoot()
        assertDpEquals(60f, (chooserRow.bottom - chooserRow.top).value)
        assertDpEquals(68f, (chooserLabelBounds.left - chooserRow.left).value)
        assertDpEquals(52f, (chooserRow.right - chooserLabelBounds.right).value)
        assertEquals(16.sp, textStyleOf(chooserLabelNode).fontSize)
    }

    @OptIn(DelicateCoilApi::class)
    @Test
    fun workspaceLogoFailureRendersSixteenSpInitialAtListAndToolbarSizes() {
        val app = compose.activity.application
        val originalLoader = SingletonImageLoader.get(app)
        val errors = AtomicInteger(0)
        SingletonImageLoader.setUnsafe(
            originalLoader
                .newBuilder()
                .memoryCache(null)
                .diskCache(null)
                .eventListener(
                    object : EventListener() {
                        override fun onError(request: ImageRequest, result: ErrorResult) {
                            errors.incrementAndGet()
                        }
                    },
                )
                .build(),
        )
        try {
            MockWebServer().use { server ->
                repeat(6) { server.enqueue(MockResponse().setResponseCode(404)) }
                server.start()
                val namedListUrl = server.url("/named-list.png").toString()
                val blankListUrl = server.url("/blank-list.png").toString()
                val namedToolbarUrl = server.url("/named-toolbar.png").toString()
                val blankToolbarUrl = server.url("/blank-toolbar.png").toString()
                val scaledNamedUrl = server.url("/scaled-named.png").toString()
                val scaledBlankUrl = server.url("/scaled-blank.png").toString()

                compose.setContent {
                    OkouTheme(false) {
                        Column {
                            Box(Modifier.testTag("logo-list-named")) {
                                WorkspaceLogo("org-1", "Acme", namedListUrl, 40.dp)
                            }
                            Box(Modifier.testTag("logo-list-blank")) {
                                WorkspaceLogo("org-2", "workspace-1234abcd", blankListUrl, 40.dp)
                            }
                            Box(Modifier.testTag("logo-toolbar-named")) {
                                WorkspaceLogo("org-3", "Acme", namedToolbarUrl, 48.dp)
                            }
                            Box(Modifier.testTag("logo-toolbar-blank")) {
                                WorkspaceLogo("org-4", "workspace-1234abcd", blankToolbarUrl, 48.dp)
                            }
                            val largeFont = Density(LocalDensity.current.density, fontScale = 2f)
                            CompositionLocalProvider(LocalDensity provides largeFont) {
                                Box(Modifier.testTag("logo-scaled-named")) {
                                    WorkspaceLogo("org-5", "Élan", scaledNamedUrl, 40.dp)
                                }
                                Box(Modifier.testTag("logo-scaled-blank")) {
                                    WorkspaceLogo(
                                        "org-6",
                                        "workspace-1234abcd",
                                        scaledBlankUrl,
                                        40.dp,
                                    )
                                }
                            }
                        }
                    }
                }

                // Coil reports errors before AsyncImage delivers them to the logo. The initials
                // are only exposed in the unmerged tree because the parent announces the name.
                val acmeInitials = compose.onAllNodesWithText("A", useUnmergedTree = true)
                val elanInitial = compose.onAllNodesWithText("É", useUnmergedTree = true)
                compose.waitUntil("six logo failures and the three fallback initials", 5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    errors.get() >= 6 &&
                        acmeInitials.fetchSemanticsNodes().size == 2 &&
                        elanInitial.fetchSemanticsNodes().size == 1
                }
                compose.waitForIdle()

                assertTrue(
                    pixelDiffCount(
                        compose.onNodeWithTag("logo-list-named").captureToImage().toPixelMap(),
                        compose.onNodeWithTag("logo-list-blank").captureToImage().toPixelMap(),
                    ) > 10,
                )
                assertTrue(
                    pixelDiffCount(
                        compose.onNodeWithTag("logo-toolbar-named").captureToImage().toPixelMap(),
                        compose.onNodeWithTag("logo-toolbar-blank").captureToImage().toPixelMap(),
                    ) > 10,
                )
                val scaledNamed =
                    compose.onNodeWithTag("logo-scaled-named").captureToImage().toPixelMap()
                val scaledBlank =
                    compose.onNodeWithTag("logo-scaled-blank").captureToImage().toPixelMap()
                assertTrue(pixelDiffCount(scaledNamed, scaledBlank) > 10)
                // Capped fallback glyph stays clear of the top and bottom 2px border of the 40dp
                // circle.
                assertEquals(
                    scaledBlank[scaledBlank.width / 2, 1].toArgb(),
                    scaledNamed[scaledNamed.width / 2, 1].toArgb(),
                )
                assertEquals(
                    scaledBlank[scaledBlank.width / 2, scaledBlank.height - 2].toArgb(),
                    scaledNamed[scaledNamed.width / 2, scaledNamed.height - 2].toArgb(),
                )
            }
        } finally {
            SingletonImageLoader.setUnsafe(originalLoader)
        }
    }

    @Test
    fun trailingDisclosureIconsMatchThreeMaterial3HostTiers() {
        val policy = ConnectorMemberPolicy(allowed = true, enabled = true, expiresAt = null)
        val policyTitle = "Connector account with a long wrapping headline for bounds"
        val wrappingArtifactTitle = "Quarterly release notes document with wrapping headline text"
        val artifactTitle = mutableStateOf(wrappingArtifactTitle)
        compose.setContent {
            OkouTheme(false) {
                Column(Modifier.width(360.dp)) {
                    Box(Modifier.testTag("connector-chevron")) { ConnectorChevron() }
                    SettingsRow(
                        title = "Appearance",
                        leading = { SettingsIcon(SettingsR.drawable.ic_palette) },
                        modifier = Modifier.testTag("settings-row"),
                        value = "System",
                        onClick = {},
                    )
                    WorkspaceToolDirectoryRow(
                        title = "Workspace directory row with a long wrapping headline for bounds",
                        selected = false,
                        onClick = {},
                        modifier = Modifier.testTag("directory-row"),
                        leading = { Box(Modifier.size(20.dp)) },
                    )
                    WorkspaceToolDirectoryRowSkeleton(
                        modifier = Modifier.testTag("directory-skeleton"),
                        supportingContent = {},
                    ) {
                        Box(
                            Modifier.fillMaxWidth()
                                .height(14.dp)
                                .testTag("directory-skeleton-line"),
                        )
                    }
                    OkouOutlinedSelectionField(
                        label = "Provider",
                        value = "GitHub",
                        modifier = Modifier.testTag("outlined-selection"),
                        onClick = {},
                    )
                    ConnectorAccountPolicyRow(
                        title = policyTitle,
                        identity = "primary@example.com",
                        policy = policy,
                        enabled = true,
                        update = {},
                        modifier = Modifier.testTag("connector-policy-row"),
                    )
                    Box(Modifier.fillMaxWidth().testTag("artifact-card-host")) {
                        MessageArtifactCard(
                            artifact = ReplyArtifact("/artifacts/report.md", artifactTitle.value),
                            turnKey = "turn-1",
                            actions =
                                ChatArtifactActions(
                                    open = { _, _ -> },
                                    restoreKey = null,
                                    restored = {},
                                ),
                        )
                    }
                }
            }
        }

        compose
            .onNodeWithTag("connector-chevron")
            .assertWidthIsEqualTo(24.dp)
            .assertHeightIsEqualTo(24.dp)

        val settingsRow = compose.onNodeWithTag("settings-row").getUnclippedBoundsInRoot()
        val settingsValue =
            compose.onNodeWithText("System", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertDpEquals(52f, (settingsRow.right - settingsValue.right).value)

        val directoryRow = compose.onNodeWithTag("directory-row").getUnclippedBoundsInRoot()
        val directoryTitle =
            compose
                .onNodeWithText(
                    "Workspace directory row with a long wrapping headline for bounds",
                    useUnmergedTree = true,
                )
                .getUnclippedBoundsInRoot()
        assertDpEquals(52f, (directoryRow.right - directoryTitle.right).value)
        val directorySkeleton =
            compose.onNodeWithTag("directory-skeleton").getUnclippedBoundsInRoot()
        val directorySkeletonLine =
            compose
                .onNodeWithTag("directory-skeleton-line", useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
        assertDpEquals(52f, (directorySkeleton.right - directorySkeletonLine.right).value)

        val outlinedField = compose.onNodeWithTag("outlined-selection").getUnclippedBoundsInRoot()
        val outlinedValue =
            compose.onNodeWithText("GitHub", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertDpEquals(48f, (outlinedField.right - outlinedValue.right).value)

        val policyRow = compose.onNodeWithTag("connector-policy-row")
        policyRow.assert(hasText(policyTitle) and hasText("primary@example.com"))
        policyRow.assert(hasText("Allow always"))
        val policyBounds = policyRow.getUnclippedBoundsInRoot()
        val policyLabel =
            compose.onNodeWithText(policyTitle, useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertDpEquals(16f, (policyLabel.left - policyBounds.left).value)
        assertDpEquals(52f, (policyBounds.right - policyLabel.right).value)

        val artifactHost = compose.onNodeWithTag("artifact-card-host")
        val wrappingTitle =
            compose
                .onNodeWithText(wrappingArtifactTitle, useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
        assertDpEquals(
            44f,
            (artifactHost.getUnclippedBoundsInRoot().right - wrappingTitle.right).value,
        )

        compose.runOnIdle { artifactTitle.value = "Release notes" }
        artifactHost.assertWidthIsEqualTo(360.dp).assertHeightIsEqualTo(60.dp)
        val titleStyle =
            textStyleOf(compose.onNodeWithText("Release notes", useUnmergedTree = true))
        assertEquals(14.sp, titleStyle.fontSize)
        assertEquals(FontWeight.SemiBold, titleStyle.fontWeight)
        val chevron = compose.onNodeWithTag("resource-card-trailing-icon", useUnmergedTree = true)
        chevron.assertWidthIsEqualTo(24.dp).assertHeightIsEqualTo(24.dp)
        val tint = resolvePalette(UserPreferencesColorTheme.DEFAULT, false).onSurfaceVariant
        assertTrue(
            "Artifact chevron should render in OnSurfaceVariant",
            tint.toArgb() in chevron.captureToImage().toPixelMap().buffer,
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h800dp")
    fun paletteSelectionSheetUsesSingleColumnWhenChoiceRowChromeConstrainsWords() {
        compose.setContent {
            OkouTheme(false) {
                PaletteSelectionSheet(
                    title = "Color theme",
                    dismiss = {},
                    selected = UserPreferencesColorTheme.DEFAULT,
                    dark = false,
                    onSelect = {},
                )
            }
        }

        val defaultBounds =
            compose.onNodeWithText("Default").assertIsDisplayed().getUnclippedBoundsInRoot()
        val goldenBounds =
            compose.onNodeWithText("Golden hour").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertDpEquals(defaultBounds.left.value, goldenBounds.left.value)
        assertTrue(goldenBounds.top >= defaultBounds.bottom)
        val daydreamNode = compose.onNodeWithText("Daydream", useUnmergedTree = true)
        assertEquals(1, textLayoutOf(daydreamNode).lineCount)
    }

    @Test
    @Config(qualifiers = "en-rUS-w420dp-h800dp")
    fun paletteSelectionSheetKeepsTwoColumnsWithoutMidWordWrappingWhenUnconstrained() {
        compose.setContent {
            OkouTheme(false) {
                PaletteSelectionSheet(
                    title = "Color theme",
                    dismiss = {},
                    selected = UserPreferencesColorTheme.DEFAULT,
                    dark = false,
                    onSelect = {},
                )
            }
        }

        val defaultBounds =
            compose.onNodeWithText("Default").assertIsDisplayed().getUnclippedBoundsInRoot()
        val goldenBounds =
            compose.onNodeWithText("Golden hour").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertDpEquals(defaultBounds.top.value, goldenBounds.top.value)
        assertTrue(goldenBounds.left > defaultBounds.right)
        val daydreamNode = compose.onNodeWithText("Daydream", useUnmergedTree = true)
        assertEquals(1, textLayoutOf(daydreamNode).lineCount)
    }

    private fun textLayoutOf(node: SemanticsNodeInteraction): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        return layouts.single()
    }

    private fun textStyleOf(node: SemanticsNodeInteraction) = textLayoutOf(node).layoutInput.style

    private fun assertDpEquals(expected: Float, actual: Float) {
        assertTrue(
            "expected ${expected}dp +/- 1dp but was ${actual}dp",
            abs(expected - actual) <= 1f,
        )
    }

    private fun pixelDiffCount(first: PixelMap, second: PixelMap): Int {
        var diffs = 0
        for (y in 0 until minOf(first.height, second.height)) {
            for (x in 0 until minOf(first.width, second.width)) {
                if (first[x, y].toArgb() != second[x, y].toArgb()) diffs++
            }
        }
        return diffs
    }
}
