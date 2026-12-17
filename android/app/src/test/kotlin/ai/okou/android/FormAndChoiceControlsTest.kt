package ai.okou.android

import ai.okou.android.api.generated.ConnectorDetailConnectorAuthMethodsItem
import ai.okou.android.api.generated.ConnectorDetailConnectorAuthMethodsItemGrantKind
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItem
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemFramework
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemType
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.chat.ChatArtifactActions
import ai.okou.android.chat.ConfirmedProject
import ai.okou.android.chat.ConversationInlineImage
import ai.okou.android.chat.ConversationMessage
import ai.okou.android.chat.ConversationMessageRow
import ai.okou.android.chat.ConversationTextAction
import ai.okou.android.chat.CreateProjectSheet
import ai.okou.android.chat.DraftSendDestination
import ai.okou.android.chat.FirstInputDestinationSheet
import ai.okou.android.chat.HistoryBlock
import ai.okou.android.chat.HistoryBlockKind
import ai.okou.android.chat.HistoryMarkdown
import ai.okou.android.chat.HistoryMessage
import ai.okou.android.chat.HistoryRole
import ai.okou.android.chat.ProjectCreationEditor
import ai.okou.android.chat.ProjectMovePicker
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.connectors.ConnectorAccountTarget
import ai.okou.android.connectors.ConnectorAction
import ai.okou.android.connectors.ConnectorAuthorizationSheet
import ai.okou.android.connectors.ConnectorEntry
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorRead
import ai.okou.android.connectors.ConnectorRenameEditor
import ai.okou.android.connectors.ConnectorRenameSheet
import ai.okou.android.connectors.ConnectorServiceDetail
import ai.okou.android.connectors.ConnectorSkeleton
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.workflows.R as WorkflowsR
import ai.okou.android.settings.ModelAccountProvider
import ai.okou.android.settings.ModelAccounts
import ai.okou.android.settings.SettingsPlaceholder
import ai.okou.android.settings.SettingsRead
import ai.okou.android.settings.WorkspaceSettingsState
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h840dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FormAndChoiceControlsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun okouActionButtonsUseMaterialDefaultsGeometryInsideTouchTargets() {
        val createEditor = ProjectCreationEditor(restoreFocus = false, initialName = "Roadmap")
        val showSheet = mutableStateOf(false)
        compose.setContent {
            OkouTheme(dark = false) {
                if (showSheet.value) {
                    CreateProjectSheet(
                        editor = createEditor,
                        phase = null,
                        create = {},
                        dismiss = {},
                        useNameOnly = true,
                    )
                } else {
                    Column(Modifier.padding(16.dp)) {
                        OkouActionButton(
                            "Primary",
                            onClick = {},
                            modifier = Modifier.testTag("primary_button"),
                            treatment = OkouActionTreatment.Primary,
                        )
                        OkouActionButton(
                            "Outline",
                            onClick = {},
                            modifier = Modifier.testTag("outline_button"),
                            treatment = OkouActionTreatment.Outline,
                        )
                        OkouFormActions(
                            cancelLabel = "Cancel",
                            confirmLabel = "Save",
                            cancel = {},
                            confirm = {},
                            confirmEnabled = true,
                        )
                    }
                }
            }
        }

        for (tag in listOf("primary_button", "outline_button")) {
            val button = compose.onNodeWithTag(tag)
            button.assertHeightIsEqualTo(ButtonDefaults.MinHeight).assertTouchHeightIsEqualTo(48.dp)
            val buttonBounds = button.getUnclippedBoundsInRoot()
            val textBounds =
                compose
                    .onNodeWithText(
                        if (tag == "primary_button") "Primary" else "Outline",
                        useUnmergedTree = true,
                    )
                    .getUnclippedBoundsInRoot()
            assertEquals(24.dp, textBounds.left - buttonBounds.left)
            assertEquals(24.dp, buttonBounds.right - textBounds.right)
        }
        val cancel = compose.onNodeWithText("Cancel")
        cancel.assertHeightIsEqualTo(ButtonDefaults.MinHeight).assertTouchHeightIsEqualTo(48.dp)
        val save = compose.onNodeWithText("Save")
        save.assertHeightIsEqualTo(ButtonDefaults.MinHeight).assertTouchHeightIsEqualTo(48.dp)

        compose.runOnIdle { showSheet.value = true }
        compose
            .onNodeWithText("Use this name")
            .assertHeightIsEqualTo(ButtonDefaults.MinHeight)
            .assertTouchHeightIsEqualTo(48.dp)
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h240dp-mdpi")
    fun okouConfirmationDialogPreservesAtLeastTwoReadableBodyLinesInShortWindows() {
        val originalScale = RuntimeEnvironment.getFontScale()
        try {
            RuntimeEnvironment.setFontScale(2f)
            compose.activityRule.scenario.recreate()
            var confirmed = false
            compose.setContent {
                OkouTheme(dark = false) {
                    OkouConfirmationDialog(
                        title = "Disconnect this account?",
                        confirm = "Disconnect",
                        onDismiss = {},
                        onConfirm = { confirmed = true },
                    ) {
                        Column(Modifier.testTag("confirm_body")) {
                            Text(
                                "This account will no longer run connected workflows, answer workspace prompts, or refresh synced items until reconnected in settings.",
                            )
                        }
                    }
                }
            }

            val bodyBounds = compose.onNodeWithTag("confirm_body").getBoundsInRoot()
            val twoLinesDp =
                with(compose.density) { OkouTypography.bodyMedium.lineHeight.toDp() * 2 }
            assertTrue(
                "Confirmation visible body height ${bodyBounds.bottom - bodyBounds.top} must fit two readable lines ($twoLinesDp)",
                bodyBounds.bottom - bodyBounds.top >= twoLinesDp - 1.dp,
            )
            compose
                .onNodeWithText("Disconnect")
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()
            compose.runOnIdle { assertTrue(confirmed) }
        } finally {
            RuntimeEnvironment.setFontScale(originalScale)
        }
    }

    @Test
    fun connectorRenameSheetFocusesInitiallyAndRetainsEditableInputAndPendingSaveFocus() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            val editor = ConnectorRenameEditor("google-calendar", "acc-1", "Work calendar")
            val action = mutableStateOf<ConnectorAction?>(null)
            compose.setContent {
                OkouTheme(dark = false) {
                    ConnectorRenameSheet(
                        editor = editor,
                        confirmedLabel = "Work calendar",
                        canModify = true,
                        action = action.value,
                        save = {},
                        cancel = {},
                        readFeedback = SnackbarHostState(),
                    )
                }
            }

            val input = compose.onNodeWithTag("connector-input")
            input
                .assertIsFocused()
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.TextSelectionRange,
                        TextRange("Work calendar".length),
                    ),
                )
            input.performTextReplacement("Team calendar")

            compose.runOnIdle {
                action.value =
                    ConnectorAction(
                        target = ConnectorAccountTarget("google-calendar", "acc-1"),
                        busy = true,
                    )
            }
            input.performTextReplacement("Team calendar draft")
            input.assertTextContains("Team calendar draft")
            val saving = compose.onNodeWithText("Saving…")
            saving
                .assertIsNotEnabled()
                .performSemanticsAction(SemanticsActions.RequestFocus)
                .assertIsFocused()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun connectorRenameKeepsNewerInFlightEditsOpenAndRadioChoiceRowsUseStateForegrounds() {
        val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
        ConnectorApiFixture().use { fixture ->
            val store = ViewModelStore()
            val releaseRename = CountDownLatch(1)
            fixture.renameReplyGate = releaseRename
            try {
                val model = compose.runOnUiThread {
                    ViewModelProvider.create(
                            store,
                            viewModelFactory {
                                initializer {
                                    ConnectorModel(fixture.service, { true }) { error ->
                                        throw AssertionError("Unexpected session failure", error)
                                    }
                                }
                            },
                        )[ConnectorModel::class]
                }
                compose.setContent {
                    OkouTheme(dark = false) {
                        Column {
                            SettingsRadioRow(
                                title = "Selected radio",
                                selected = true,
                                enabled = true,
                                supportingText = "Selected supporting",
                                onClick = {},
                            )
                            SettingsRadioRow(
                                title = "Disabled radio",
                                selected = false,
                                enabled = false,
                                supportingText = "Disabled supporting",
                                onClick = {},
                            )
                            SettingsChoiceRow(
                                label = "Disabled choice",
                                selected = false,
                                enabled = false,
                                onClick = {},
                            )
                            WorkspaceHubStandalone(
                                initialType = WorkspaceSearchType.Connectors,
                                connectors = model,
                                listWidth = null,
                                onClose = {},
                            )
                        }
                    }
                }

                assertEquals(
                    colors.onSecondaryContainer,
                    textColor("Selected supporting"),
                )
                assertEquals(
                    colors.onSurface.copy(alpha = 0.38f),
                    textColor("Disabled supporting"),
                )
                assertEquals(
                    colors.onSurface.copy(alpha = 0.38f),
                    textColor("Disabled choice"),
                )

                compose.waitUntilAtLeastOneExists(hasText("Google Calendar"), 10_000)
                compose.onNodeWithTag("connector-$CONNECTOR_CALENDAR").performClick()
                compose.waitUntilAtLeastOneExists(hasText("工作日历"), 10_000)
                compose.onNodeWithText("工作日历").performClick()
                val rename = hasText("Rename") and isEnabled()
                compose.waitUntilAtLeastOneExists(rename, 10_000)
                compose.onNode(rename).performClick()
                val input = compose.onNodeWithTag("connector-input")
                val save = compose.onNodeWithText("Save")
                save.assertIsNotEnabled()
                input.performTextReplacement("Submitted calendar")
                try {
                    save.assertIsEnabled().performClick()
                    compose.waitUntil(10_000) { fixture.renameRequests.get() == 1 }
                    compose.onNodeWithText("Saving…").assertIsNotEnabled()
                    input.performTextReplacement("工作日历")
                    input.performTextInputSelection(TextRange(0, 2))
                } finally {
                    releaseRename.countDown()
                }
                compose.waitUntilAtLeastOneExists(hasText("Save"), 10_000)
                input
                    .assertTextContains("工作日历")
                    .assertIsFocused()
                    .assert(
                        SemanticsMatcher.expectValue(
                            SemanticsProperties.TextSelectionRange,
                            TextRange(0, 2),
                        ),
                    )
                save.assertIsEnabled()
                input.performTextReplacement("Submitted calendar")
                save.assertIsNotEnabled()
            } finally {
                releaseRename.countDown()
                compose.runOnIdle { store.clear() }
            }
        }
    }

    @Test
    fun connectorAuthorizationMultipleMethodsUseSharedRadioRows() {
        ConnectorApiFixture().use { fixture ->
            val model = ConnectorModel(fixture.service, authorized = { true }, sessionFailure = {})
            val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
            val detail =
                ConnectorServiceDetail(
                    entry = ConnectorEntry("sample", "Sample", "Sample service", null, null, null),
                    methods =
                        listOf(
                            ConnectorDetailConnectorAuthMethodsItem(
                                id = "oauth",
                                label = "OAuth sign-in",
                                description = null,
                                supportsRefresh = true,
                                grantKind =
                                    ConnectorDetailConnectorAuthMethodsItemGrantKind.AUTH_CODE,
                                manualFields = emptyList(),
                                startOptions = emptyList(),
                            ),
                            ConnectorDetailConnectorAuthMethodsItem(
                                id = "token",
                                label = "API key",
                                description = null,
                                supportsRefresh = false,
                                grantKind = ConnectorDetailConnectorAuthMethodsItemGrantKind.NONE,
                                manualFields = emptyList(),
                                startOptions = emptyList(),
                            ),
                        ),
                    googleSecurityWarning = false,
                    hasPermissions = false,
                )
            compose.setContent {
                OkouTheme(dark = false) {
                    ConnectorAuthorizationSheet(
                        model = model,
                        service = "Sample",
                        detail = ConnectorRead(data = detail),
                        account = null,
                        addingAccount = false,
                        canModify = true,
                        action = null,
                        cancel = {},
                        readFeedback = SnackbarHostState(),
                    )
                }
            }

            val oauth = compose.onNodeWithText("OAuth sign-in")
            val apiKey = compose.onNodeWithText("API key")
            oauth
                .assertHeightIsAtLeast(56.dp)
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
                .assertIsSelected()
            apiKey
                .assertHeightIsAtLeast(56.dp)
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
                .assertIsNotSelected()
            assertContainsColor(oauth.captureToImage().toPixelMap(), colors.secondaryContainer)

            apiKey.performClick()
            apiKey.assertIsSelected()
            oauth.assertIsNotSelected()
            assertContainsColor(apiKey.captureToImage().toPixelMap(), colors.secondaryContainer)
        }
    }

    @Test
    fun firstInputDestinationSheetUsesSharedChoiceRowsWithoutFocusingInTouchMode() {
        val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
        val projects =
            listOf(
                ConfirmedProject("p-1", "Roadmap", "2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z"),
            )
        var naming = false
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(true)
        try {
            compose.activityRule.scenario.recreate()
            compose.setContent {
                OkouTheme(dark = false) {
                    FirstInputDestinationSheet(
                        projects = projects,
                        selected = DraftSendDestination(projectId = "p-1"),
                        dismiss = {},
                        select = {},
                        nameProject = { naming = true },
                    )
                }
            }

            val roadmap = compose.onNode(hasText("Roadmap") and hasAnyAncestor(isDialog()))
            roadmap
                .assertHeightIsAtLeast(56.dp)
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
                .assertIsSelected()
                .assertIsNotFocused()
            assertContainsColor(roadmap.captureToImage().toPixelMap(), colors.secondaryContainer)
            compose.onNode(hasText("New Project") and hasAnyAncestor(isDialog())).performClick()
            compose.runOnIdle { assertTrue(naming) }
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun projectMovePickerUsesSharedChoiceRowsAndFocusesFirstDestinationInKeyboardMode() {
        val project =
            ConfirmedProject("p-1", "Roadmap", "2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z")
        var movedTo: String? = "unset"
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            compose.setContent {
                OkouTheme(dark = false) {
                    ProjectMovePicker(
                        projects = listOf(project),
                        canMoveOutside = true,
                        dismiss = {},
                        move = { movedTo = it },
                        nameProject = {},
                    )
                }
            }

            val outside = compose.onNode(hasText("Outside Projects") and hasAnyAncestor(isDialog()))
            outside
                .assertHeightIsAtLeast(56.dp)
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
                .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected))
                .assertIsFocused()
                .performClick()
            compose.runOnIdle { assertEquals(null, movedTo) }
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun modelAccountHeadersUseRadioSelectionOnTheProviderCardSurface() {
        val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
        val activeEmail = "personal.account@example.test"
        val active =
            RecoverySubscriptionsSubscriptionsItem(
                id = "active",
                isActive = true,
                type = RecoverySubscriptionsSubscriptionsItemType.CODEX_OAUTH_TOKEN,
                framework = RecoverySubscriptionsSubscriptionsItemFramework.CODEX,
                createdAt = "2026-01-01T00:00:00Z",
                updatedAt = "2026-01-01T00:00:00Z",
                accountEmail = activeEmail,
                planType = "plus",
                needsReconnect = false,
                lastRefreshErrorCode = null,
            )
        val standby =
            active.copy(
                id = "standby",
                isActive = false,
                accountEmail = "other@example.test",
                planType = null,
            )
        val reconnect =
            standby.copy(
                id = "expired",
                accountEmail = "expired@example.test",
                needsReconnect = true,
            )
        val state =
            mutableStateOf(
                WorkspaceSettingsState(accounts = SettingsRead(listOf(active, standby, reconnect))),
            )
        val activations = mutableListOf<String>()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            compose.setContent {
                OkouTheme(dark = false) {
                    Column(Modifier.width(360.dp)) {
                        ModelAccounts(
                            "Workspace",
                            state.value,
                            600.dp,
                            activateAccount = {
                                activations += it
                                state.value =
                                    state.value.copy(
                                        switching = mapOf(ModelAccountProvider.ChatGPT to it),
                                    )
                            },
                            openOnWeb = {},
                        )
                    }
                }
            }

            fun assertStatusStyle(label: String, expectedWeight: FontWeight) {
                val style = textLayout(label).layoutInput.style
                assertEquals(OkouTypography.bodyMedium.fontSize, style.fontSize)
                assertEquals(OkouTypography.bodyMedium.lineHeight, style.lineHeight)
                assertEquals(expectedWeight, style.fontWeight)
            }

            val activeRow = compose.onNodeWithText(activeEmail)
            val standbyRow = compose.onNodeWithText("other@example.test")
            activeRow
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
                .assertIsSelected()
                .assertTextEquals(activeEmail, "Plus")
            standbyRow
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
                .assertIsNotSelected()
                .assertTextEquals("other@example.test")
                .assertHeightIsEqualTo(56.dp)
            assertStatusStyle("Plus", FontWeight.Normal)
            val activePixels = activeRow.captureToImage().toPixelMap()
            val standbyPixels = standbyRow.captureToImage().toPixelMap()
            assertTrue(
                sameColor(activePixels[activePixels.width / 2, 8], colors.surfaceContainerLow),
            )
            assertTrue(
                sameColor(standbyPixels[standbyPixels.width / 2, 8], colors.surfaceContainerLow),
            )
            assertFalse(containsColor(activePixels, colors.secondaryContainer))
            assertContainsColor(activePixels, colors.primary)
            assertContainsColor(standbyPixels, colors.onSurfaceVariant)
            assertFalse(containsColor(standbyPixels, colors.primary))
            assertEquals(1, textLayout(activeEmail).lineCount)
            val activeEmailBounds =
                compose
                    .onNodeWithText(activeEmail, useUnmergedTree = true)
                    .getUnclippedBoundsInRoot()
            val quotaBounds =
                compose
                    .onAllNodesWithText("Quota temporarily unavailable")[0]
                    .getUnclippedBoundsInRoot()
            assertEquals(activeEmailBounds.left, quotaBounds.left)
            assertTrue(quotaBounds.top >= activeRow.getUnclippedBoundsInRoot().bottom)

            compose
                .onNodeWithText("expired@example.test")
                .assertIsNotEnabled()
                .assertTextEquals("expired@example.test", "Reconnect required")
            assertStatusStyle("Reconnect required", FontWeight.Normal)
            compose.onNodeWithText("Reconnect on Web").assertIsEnabled()

            standbyRow.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            val standbyBoundsBefore = standbyRow.getUnclippedBoundsInRoot()
            val standbyEmailBefore =
                compose
                    .onNodeWithText("other@example.test", useUnmergedTree = true)
                    .getUnclippedBoundsInRoot()
            standbyRow
                .performClick()
                .assertIsFocused()
                .assertIsNotEnabled()
                .assertTextEquals("other@example.test")
            activeRow.assertIsNotEnabled().assertIsSelected()
            val switchingIndicator =
                compose.onNode(
                    hasContentDescription("Switching…") and
                        hasAnyAncestor(hasText("other@example.test")),
                )
            switchingIndicator
                .assertIsDisplayed()
                .assertWidthIsEqualTo(20.dp)
                .assertHeightIsEqualTo(20.dp)
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.ProgressBarRangeInfo,
                        ProgressBarRangeInfo.Indeterminate,
                    ),
                )
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
            val standbyBoundsAfter = standbyRow.getUnclippedBoundsInRoot()
            val standbyEmailAfter =
                compose
                    .onNodeWithText("other@example.test", useUnmergedTree = true)
                    .getUnclippedBoundsInRoot()
            assertEquals(
                standbyBoundsBefore.bottom - standbyBoundsBefore.top,
                standbyBoundsAfter.bottom - standbyBoundsAfter.top,
            )
            assertEquals(
                standbyEmailBefore.right - standbyEmailBefore.left,
                standbyEmailAfter.right - standbyEmailAfter.left,
            )
            assertContainsColor(
                switchingIndicator.captureToImage().toPixelMap(),
                colors.primary,
                label = "switching indicator",
                step = 1,
            )

            standbyRow.performSemanticsAction(SemanticsActions.OnClick)
            activeRow.performSemanticsAction(SemanticsActions.OnClick)
            compose.runOnIdle {
                assertEquals(listOf("standby"), activations)
                state.value =
                    WorkspaceSettingsState(
                        accounts =
                            SettingsRead(
                                listOf(
                                    active.copy(isActive = false),
                                    standby.copy(isActive = true),
                                    reconnect,
                                ),
                            ),
                    )
            }
            switchingIndicator.assertDoesNotExist()
            standbyRow
                .assertIsFocused()
                .assertIsEnabled()
                .assertIsSelected()
                .assertTextEquals("other@example.test")
            activeRow.assertIsEnabled().assertIsNotSelected().assertTextEquals(activeEmail, "Plus")
            assertContainsColor(
                standbyRow.captureToImage().toPixelMap(),
                colors.primary,
                label = "selected standby radio",
            )
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun activeReconnectRequiredModelAccountShowsReconnectStatusAndKeepsSelectedRadio() {
        val expiredActive =
            RecoverySubscriptionsSubscriptionsItem(
                id = "expired-active",
                isActive = true,
                type = RecoverySubscriptionsSubscriptionsItemType.CODEX_OAUTH_TOKEN,
                framework = RecoverySubscriptionsSubscriptionsItemFramework.CODEX,
                createdAt = "2026-01-01T00:00:00Z",
                updatedAt = "2026-01-01T00:00:00Z",
                accountEmail = "active-expired@example.test",
                planType = "pro",
                needsReconnect = true,
                lastRefreshErrorCode = null,
            )
        val state = WorkspaceSettingsState(accounts = SettingsRead(listOf(expiredActive)))
        compose.setContent {
            OkouTheme(dark = false) {
                Column(Modifier.width(360.dp)) {
                    ModelAccounts(
                        "Workspace",
                        state,
                        600.dp,
                        activateAccount = {},
                        openOnWeb = {},
                    )
                }
            }
        }

        compose
            .onNodeWithText("active-expired@example.test")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .assertIsSelected()
            .assertIsNotEnabled()
            .assertTextEquals("active-expired@example.test", "Pro", "Reconnect required")
        compose.onNodeWithText("Reconnect on Web").assertIsDisplayed().assertIsEnabled()
    }

    @Test
    fun settingsSwitchRowRestoresRowIndicationAndConversationTextActionStaysTransparentOnHoverAndFocus() {
        val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
        val hoverExpected = colors.onSurface.copy(alpha = .08f).compositeOver(colors.surface)
        val checked = mutableStateOf(false)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            compose.setContent {
                OkouTheme(dark = false) {
                    Surface(color = colors.surface) {
                        Column(Modifier.padding(16.dp)) {
                            SettingsSwitchRow(
                                title = "Switch setting",
                                leading = {},
                                checked = checked.value,
                                onCheckedChange = { checked.value = it },
                                modifier = Modifier.testTag("switch_row"),
                            )
                            ConversationTextAction(
                                onClick = {},
                                modifier = Modifier.testTag("inline_action"),
                            ) { color ->
                                Text("Open source", color = color)
                            }
                        }
                    }
                }
            }

            val switchRow = compose.onNodeWithTag("switch_row")
            val switchResting = switchRow.captureToImage().toPixelMap()[8, 8]
            assertTrue(sameColor(switchResting, colors.surface))
            switchRow.performMouseInput { moveTo(centerLeft + Offset(8f, 0f)) }
            val switchHovered = switchRow.captureToImage().toPixelMap()[8, 8]
            assertTrue(
                "SettingsSwitchRow should draw standard row indication (expected $hoverExpected, got $switchHovered)",
                sameColor(switchHovered, hoverExpected),
            )
            switchRow.performMouseInput { exit() }

            val action = compose.onNodeWithTag("inline_action")
            assertTrue(sameColor(action.captureToImage().toPixelMap()[8, 8], colors.surface))
            action.performMouseInput { moveTo(center) }
            val hoveredPixels = action.captureToImage().toPixelMap()
            assertTrue(sameColor(hoveredPixels[hoveredPixels.width / 2, 1], hoverExpected))
            action.performMouseInput { exit() }

            action.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            val focusedPixels = action.captureToImage().toPixelMap()
            val x = focusedPixels.width / 2
            assertTrue(sameColor(focusedPixels[x, 0], colors.surface))
            assertTrue(sameColor(focusedPixels[x, 2], colors.onSurface))
            assertTrue(sameColor(focusedPixels[x, 3], colors.onSurface))
            assertTrue(sameColor(focusedPixels[x, 4], colors.surface))
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun userBubblesMarkdownTablesImagesAndSkeletonsPaintSurfaceContainerHigh() {
        val containerHigh = Color(0xFF225588)
        val userMessage =
            ConversationMessage(
                HistoryMessage(
                    id = "user-1",
                    runId = null,
                    role = HistoryRole.User,
                    blocks = listOf(HistoryBlock(HistoryBlockKind.Text, "Hello")),
                ),
            )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            ChatListApiFixture().use { fixture ->
                val images = InlineArtifactImages(fixture.service.artifacts, scope) { throw it }
                val artifacts =
                    ChatArtifactActions(
                        threadId = "t-1",
                        open = { _, _ -> },
                        restoreKey = null,
                        restored = {},
                        images = images,
                    )
                compose.setContent {
                    MaterialTheme(
                        colorScheme = lightColorScheme(surfaceContainerHigh = containerHigh),
                    ) {
                        Column(Modifier.width(360.dp)) {
                            ConversationMessageRow(userMessage)
                            Box(Modifier.testTag("markdown_table")) {
                                HistoryMarkdown(
                                    source = "| Col A | Col B |\n| --- | --- |\n| 1 | 2 |",
                                    style = MaterialTheme.typography.bodyLarge,
                                    artifacts = null,
                                    messageId = "table-1",
                                    artifactTurnKey = "turn-1",
                                )
                            }
                            Box(Modifier.testTag("inline_image_wrap")) {
                                ConversationInlineImage(
                                    alt = "Diagram",
                                    source = null,
                                    outerLink = null,
                                    focusKey = "img-1",
                                    artifacts = artifacts,
                                    links = null,
                                    find = null,
                                )
                            }
                            OkouSkeletonBlock(
                                Modifier.width(120.dp).height(16.dp).testTag("chat_skeleton"),
                            )
                            Box(Modifier.testTag("settings_skeleton")) {
                                SettingsPlaceholder(visible = true)
                            }
                            Box(Modifier.testTag("connector_skeleton")) {
                                ConnectorSkeleton(label = "Loading", rows = 1, visible = true)
                            }
                        }
                    }
                }

                for (tag in
                    listOf(
                        "message_body_user-1",
                        "markdown_table",
                        "inline_image_wrap",
                        "chat_skeleton",
                        "settings_skeleton",
                        "connector_skeleton",
                    )) {
                    val pixels = compose.onNodeWithTag(tag).captureToImage().toPixelMap()
                    assertContainsColor(pixels, containerHigh, label = tag)
                }
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun trailingToolFilterMenuDismissesWhenButtonBecomesDisabled() {
        var enabled by mutableStateOf(true)
        compose.setContent {
            OkouTheme(dark = false) {
                WorkspaceToolFilterButton(
                    active = false,
                    stateDescription = "All",
                    contentDescription = WorkflowsR.string.workflow_scope_filter,
                    testTag = "test_tool_filter",
                    onMenuOpened = {},
                    enabled = enabled,
                ) { close ->
                    listOf(
                        WorkspaceMenuItem("Only me", selected = false, onClick = close),
                    )
                }
            }
        }

        compose.onNodeWithTag("test_tool_filter").assertIsEnabled().performClick()
        compose.onNodeWithTag("workspace_popup").assertIsDisplayed()

        compose.runOnIdle { enabled = false }
        compose.onNodeWithTag("test_tool_filter").assertIsNotEnabled()
        compose.onNodeWithTag("workspace_popup").assertDoesNotExist()
    }

    @Test
    fun disabledSettingsRowsMuteTheirContentAndKeepReadOnlyInfoLegible() {
        val colors = lightColorScheme(onSurface = Color.Black, surface = Color.White)
        val disabledContent = colors.onSurface.copy(alpha = 0.38f)
        compose.setContent {
            MaterialTheme(colorScheme = colors) {
                Surface {
                    Column {
                        SettingsRow(
                            title = "Disabled choice",
                            leading = { SettingsIcon(UiR.drawable.okou_ic_search) },
                            value = "Choice value",
                            supportingText = "Choice detail",
                            modifier = Modifier.testTag("disabled_choice"),
                            onClick = {},
                            enabled = false,
                        )
                        SettingsSwitchRow(
                            title = "Disabled switch",
                            leading = { SettingsIcon(UiR.drawable.okou_ic_search) },
                            checked = true,
                            onCheckedChange = null,
                            supportingText = "Switch detail",
                        )
                        SettingsRow(
                            title = "Read-only info",
                            leading = { SettingsIcon(UiR.drawable.okou_ic_search) },
                            value = "Info value",
                        )
                    }
                }
            }
        }
        compose.onNodeWithText("Disabled choice").assertIsNotEnabled()
        compose
            .onNodeWithText("Disabled switch")
            .assertIsNotEnabled()
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.ToggleableState,
                    ToggleableState.On,
                ),
            )
        for (text in
            listOf(
                "Disabled choice",
                "Choice value",
                "Choice detail",
                "Disabled switch",
                "Switch detail",
            )) {
            assertEquals(text, disabledContent, textColor(text))
        }
        val row = compose.onNodeWithTag("disabled_choice").captureToImage().toPixelMap()
        val disabledOnWhite = disabledContent.compositeOver(colors.surface)
        assertTrue(
            (8 until 28).any { x ->
                (0 until row.height).any { y ->
                    sameColor(row[x, y], disabledOnWhite)
                }
            },
        )
        compose.onNodeWithText("Read-only info").assertIsEnabled().assert(hasClickAction().not())
        assertEquals(colors.onSurface, textColor("Read-only info"))
        assertEquals(colors.onSurfaceVariant, textColor("Info value"))
    }

    @Test
    fun disablingThePickerMovesFocusToItsFallbackWithoutRemovingTheRow() {
        val input = InstrumentationRegistry.getInstrumentation()
        input.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            val enabled = mutableStateOf(true)
            compose.setContent {
                OkouTheme(false) {
                    Column {
                        val fallback = androidx.compose.runtime.remember { FocusRequester() }
                        SettingsRow(
                            title = "Image generation",
                            leading = { SettingsIcon(UiR.drawable.okou_ic_image) },
                            modifier = Modifier.focusRequester(fallback),
                            onClick = {},
                        )
                        SettingsPickerRow(
                            title = "Image model",
                            leading = { SettingsIcon(UiR.drawable.okou_ic_memory) },
                            value = "Model",
                            enabled = enabled.value,
                            fallbackFocus = fallback,
                        ) {}
                    }
                }
            }
            val picker = compose.onNodeWithText("Image model")
            picker.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            compose.runOnIdle { enabled.value = false }
            picker.assertIsDisplayed().assertIsNotEnabled()
            compose.onNodeWithText("Image generation").assertIsFocused()
        } finally {
            input.resetInTouchMode()
        }
    }

    @Test
    fun pendingConfirmationKeepsItsFocusAndSizeAndBlocksRepeatActivation() {
        val input = InstrumentationRegistry.getInstrumentation()
        val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
        input.setInTouchMode(false)
        try {
            val pending = mutableStateOf(false)
            var calls = 0
            compose.setContent {
                OkouTheme(false) {
                    OkouConfirmationDialog(
                        title = "Disconnect account?",
                        confirm = "Disconnect",
                        onDismiss = {},
                        onConfirm = {
                            calls++
                            pending.value = true
                        },
                        dismissEnabled = !pending.value,
                        destructive = true,
                        pendingConfirmLabel = "Disconnecting…",
                        confirmPending = pending.value,
                    ) {
                        Text("This account is used by a workflow.")
                    }
                }
            }
            val confirm = compose.onNodeWithText("Disconnect")
            confirm.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            val original = confirm.getUnclippedBoundsInRoot()
            val enabledAppearance = confirm.captureToImage().asAndroidBitmap()
            confirm.performClick()
            val progress = compose.onNodeWithText("Disconnecting…")
            progress.assertIsFocused().assertIsNotEnabled()
            assertEquals(original, progress.getUnclippedBoundsInRoot())
            val pendingImage = progress.captureToImage()
            assertContainsColor(
                pendingImage.toPixelMap(),
                colors.onBackground,
                label = "focus ring",
            )
            val pendingAppearance = pendingImage.asAndroidBitmap()
            progress.performMouseInput { moveTo(center) }
            assertTrue(
                "A pending confirmation should keep its focus appearance on hover",
                pendingAppearance.sameAs(progress.captureToImage().asAndroidBitmap()),
            )
            progress.performMouseInput { press() }
            compose.mainClock.advanceTimeBy(150)
            assertTrue(
                "A pending confirmation should keep its focus appearance during a press",
                pendingAppearance.sameAs(progress.captureToImage().asAndroidBitmap()),
            )
            progress.performMouseInput {
                release()
                moveTo(Offset(-4f, center.y))
            }
            progress.performSemanticsAction(SemanticsActions.OnClick)
            compose.runOnIdle {
                assertEquals(1, calls)
                pending.value = false
            }
            confirm.assertIsEnabled().assertIsFocused()
            assertTrue(enabledAppearance.sameAs(confirm.captureToImage().asAndroidBitmap()))
            confirm.performMouseInput { moveTo(center) }
            assertFalse(enabledAppearance.sameAs(confirm.captureToImage().asAndroidBitmap()))
        } finally {
            input.resetInTouchMode()
        }
    }

    @Test
    fun okouOutlineActionButtonRetainsDisabledFocusAndSupportsDestructiveColor() {
        val input = InstrumentationRegistry.getInstrumentation()
        input.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            val enabled = mutableStateOf(true)
            var calls = 0
            val colors = lightColorScheme(error = Color(0xFFB3261E))
            compose.setContent {
                MaterialTheme(colorScheme = colors) {
                    OkouActionButton(
                        label = "Decline",
                        onClick = { calls++ },
                        enabled = enabled.value,
                        treatment = OkouActionTreatment.Outline,
                        retainDisabledFocus = true,
                        destructive = true,
                    )
                }
            }
            val button = compose.onNodeWithText("Decline")
            assertEquals(colors.error, textColor("Decline"))
            button.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            button.performClick()
            compose.runOnIdle {
                assertEquals(1, calls)
                enabled.value = false
            }
            button.assertIsNotEnabled().assertIsFocused()
            button.performSemanticsAction(SemanticsActions.OnClick)
            compose.runOnIdle {
                assertEquals(1, calls)
                enabled.value = true
            }
            button.assertIsEnabled().assertIsFocused().performClick()
            compose.runOnIdle { assertEquals(2, calls) }
        } finally {
            input.resetInTouchMode()
        }
    }

    private fun sameColor(actual: Color, expected: Color): Boolean =
        abs(expected.red - actual.red) <= 1.5f / 255 &&
            abs(expected.green - actual.green) <= 1.5f / 255 &&
            abs(expected.blue - actual.blue) <= 1.5f / 255

    private fun containsColor(pixels: PixelMap, target: Color, step: Int = 2): Boolean {
        for (y in 0 until pixels.height step step) {
            for (x in 0 until pixels.width step step) {
                if (sameColor(pixels[x, y], target)) return true
            }
        }
        return false
    }

    private fun assertContainsColor(
        pixels: PixelMap,
        target: Color,
        label: String = "node",
        step: Int = 2,
    ) {
        assertTrue("Expected $target in $label", containsColor(pixels, target, step = step))
    }

    private fun textColor(text: String): Color = textLayout(text).layoutInput.style.color

    private fun textLayout(text: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(text, useUnmergedTree = true).performSemanticsAction(
            SemanticsActions.GetTextLayoutResult,
        ) {
            assertTrue(it(layouts))
        }
        return layouts.single()
    }
}
