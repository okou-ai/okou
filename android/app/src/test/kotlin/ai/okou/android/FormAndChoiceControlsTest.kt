package ai.okou.android

import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.chat.ChatArtifactActions
import ai.okou.android.chat.ConfirmedProject
import ai.okou.android.chat.ConversationInlineImage
import ai.okou.android.chat.ConversationMessage
import ai.okou.android.chat.ConversationMessageRow
import ai.okou.android.chat.ConversationTextAction
import ai.okou.android.chat.CreateProjectDialog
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
import ai.okou.android.connectors.ConnectorAuthGrantKind
import ai.okou.android.connectors.ConnectorAuthMethod
import ai.okou.android.connectors.ConnectorAuthorizationSheet
import ai.okou.android.connectors.ConnectorEntry
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorRead
import ai.okou.android.connectors.ConnectorRenameEditor
import ai.okou.android.connectors.ConnectorRenameSheet
import ai.okou.android.connectors.ConnectorServiceDetail
import ai.okou.android.connectors.ConnectorSkeleton
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouCheckRow
import ai.okou.android.designsystem.foundations.OkouLightColors
import ai.okou.android.feature.workflows.R as WorkflowsR
import ai.okou.android.settings.ModelAccountFramework
import ai.okou.android.settings.ModelAccountProvider
import ai.okou.android.settings.ModelAccountSubscription
import ai.okou.android.settings.ModelAccountType
import ai.okou.android.settings.ModelAccounts
import ai.okou.android.settings.SettingsPlaceholder
import ai.okou.android.settings.SettingsRead
import ai.okou.android.settings.WorkspaceSettingsState
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.compose.ui.test.SemanticsNodeInteraction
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
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val COLOR_TOLERANCE = 1.5f / 255f

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h840dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FormAndChoiceControlsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun okouActionButtonsUseMaterialDefaultsGeometryInsideTouchTargets() {
        val createEditor = ProjectCreationEditor(restoreFocus = false, initialName = "Roadmap")
        val showDialog = mutableStateOf(false)
        setOkouContent {
            if (showDialog.value) {
                CreateProjectDialog(
                    createEditor,
                    null,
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
                        "Cancel",
                        "Save",
                        cancel = {},
                        confirm = {},
                        confirmEnabled = true,
                    )
                }
            }
        }

        for ((tagName, label) in
            listOf("primary_button" to "Primary", "outline_button" to "Outline")) {
            val buttonBounds = tag(tagName).assertMaterialActionButton().bounds()
            val textBounds = text(label, useUnmergedTree = true).bounds()
            // iOS full-width button padding: 20 dp at each side of the title.
            assertEquals(20.dp, textBounds.left - buttonBounds.left)
            assertEquals(20.dp, buttonBounds.right - textBounds.right)
        }
        text("Cancel").assertMaterialActionButton()
        text("Save").assertMaterialActionButton()

        compose.runOnIdle { showDialog.value = true }
        text("Use this name").assertIsDisplayed().assertIsEnabled()
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h240dp-mdpi")
    fun okouConfirmationDialogPreservesAtLeastTwoReadableBodyLinesInShortWindows() =
        withTestFontScale(2f, recreate = { compose.activityRule.scenario.recreate() }) {
            var confirmed = false
            setOkouContent {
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

            val bodyHeight = tag("confirm_body").getBoundsInRoot().height
            val twoLinesDp =
                with(compose.density) { OkouTypography.bodyMedium.lineHeight.toDp() * 2 }
            assertTrue(
                "Confirmation visible body height $bodyHeight must fit two readable lines ($twoLinesDp)",
                bodyHeight >= twoLinesDp - 1.dp,
            )
            text("Disconnect").performScrollTo().assertIsDisplayed().performClick()
            compose.runOnIdle { assertTrue(confirmed) }
        }

    @Test
    fun connectorRenameSheetFocusesInitiallyAndRetainsEditableInputAndPendingSaveFocus() =
        compose.withKeyboardInput {
            val calendarTarget = ConnectorTarget.Builtin("google-calendar")
            val editor = ConnectorRenameEditor(calendarTarget, "acc-1", "Work calendar")
            val action = mutableStateOf<ConnectorAction?>(null)
            setOkouContent {
                ConnectorRenameSheet(
                    editor,
                    confirmedLabel = "Work calendar",
                    canModify = true,
                    action = action.value,
                    save = {},
                    cancel = {},
                    readFeedback = SnackbarHostState(),
                )
            }

            val input = tag("connector-input")
            input.assertIsFocused().assertSelection(TextRange("Work calendar".length))
            input.performTextReplacement("Team calendar")

            compose.runOnIdle {
                action.value =
                    ConnectorAction(ConnectorAccountTarget(calendarTarget, "acc-1"), busy = true)
            }
            input.performTextReplacement("Team calendar draft")
            input.assertTextContains("Team calendar draft")
            text("Saving…").assertIsNotEnabled().focus()
        }

    @Test
    @OptIn(ExperimentalTestApi::class)
    fun connectorRenameKeepsNewerInFlightEditsOpen() {
        ConnectorApiFixture().use { fixture ->
            val store = ViewModelStore()
            val releaseRename = CountDownLatch(1)
            fixture.renameReplyGate = releaseRename
            try {
                releaseLatches(releaseRename) {
                    val model = compose.runOnUiThread {
                        ViewModelProvider.create(
                                store,
                                viewModelFactory {
                                    initializer {
                                        ConnectorModel(fixture.service, { true }) { error ->
                                            throw AssertionError(
                                                "Unexpected session failure",
                                                error,
                                            )
                                        }
                                    }
                                },
                            )[ConnectorModel::class]
                    }
                    setOkouContent {
                        WorkspaceHubStandalone(
                            initialType = WorkspaceSearchType.Connectors,
                            connectors = model,
                            listWidth = null,
                            onClose = {},
                        )
                    }

                    compose.waitUntilAtLeastOneExists(hasText("Google Calendar"), 10_000)
                    tag("connector-$CONNECTOR_CALENDAR").performClick()
                    compose.waitUntilAtLeastOneExists(hasText("工作日历"), 10_000)
                    text("工作日历").performClick()
                    val rename = hasText("Rename") and isEnabled()
                    compose.waitUntilAtLeastOneExists(rename, 10_000)
                    compose.onNode(rename).performClick()
                    val input = tag("connector-input")
                    val save = text("Save")
                    save.assertIsNotEnabled()
                    input.performTextReplacement("Submitted calendar")
                    save.assertIsEnabled().performClick()
                    compose.waitUntil(10_000) { fixture.renameRequests.get() == 1 }
                    text("Saving…").assertIsNotEnabled()
                    input.performTextReplacement("工作日历")
                    input.performTextInputSelection(TextRange(0, 2))
                    releaseRename.countDown()
                    compose.waitUntilAtLeastOneExists(hasText("Save"), 10_000)
                    input
                        .assertTextContains("工作日历")
                        .assertIsFocused()
                        .assertSelection(TextRange(0, 2))
                    save.assertIsEnabled()
                    input.performTextReplacement("Submitted calendar")
                    save.assertIsNotEnabled()
                }
            } finally {
                compose.runOnUiThread { store.clear() }
            }
        }
    }

    @Test
    fun connectorAuthorizationMultipleMethodsUseSharedRadioRows() {
        ConnectorApiFixture().use { fixture ->
            val model = ConnectorModel(fixture.service, authorized = { true }, sessionFailure = {})
            val detail =
                ConnectorServiceDetail(
                    ConnectorEntry("sample", "Sample", "Sample service", null, null, null),
                    listOf(
                        ConnectorAuthMethod(
                            "oauth",
                            "OAuth sign-in",
                            grantKind = ConnectorAuthGrantKind.AuthCode,
                        ),
                        ConnectorAuthMethod(
                            "token",
                            "API key",
                            grantKind = ConnectorAuthGrantKind.None,
                        ),
                    ),
                    googleSecurityWarning = false,
                    hasPermissions = false,
                )
            setOkouContent {
                ConnectorAuthorizationSheet(
                    model,
                    "Sample",
                    ConnectorRead(data = detail),
                    account = null,
                    addingAccount = false,
                    canModify = true,
                    action = null,
                    cancel = {},
                    readFeedback = SnackbarHostState(),
                )
            }

            val oauth = text("OAuth sign-in")
            val apiKey = text("API key")
            oauth.assertHeightIsAtLeast(56.dp).assertRadioButton(selected = true)
            apiKey.assertHeightIsAtLeast(56.dp).assertRadioButton(selected = false)
            // As on iOS the chosen row has no fill: the radio alone carries the choice.
            assertSameRowGround(oauth, apiKey)

            apiKey.performClick()
            apiKey.assertIsSelected()
            oauth.assertIsNotSelected()
            assertSameRowGround(apiKey, oauth)
        }
    }

    @Test
    fun firstInputDestinationSheetUsesSharedChoiceRowsWrapsLongNamesAndSkipsTouchFocus() {
        val longProjectName =
            "Quarterly planning notes for international customer operations and launch readiness"
        var naming = false
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(true)
        try {
            compose.activityRule.scenario.recreate()
            setOkouContent {
                FirstInputDestinationSheet(
                    projects = listOf(confirmedProject("p-1", longProjectName)),
                    selected = DraftSendDestination(projectId = "p-1"),
                    dismiss = {},
                    select = {},
                    nameProject = { naming = true },
                )
            }

            val row = dialogText(longProjectName)
            row.assertIsDisplayed()
                .assertHeightIsAtLeast(56.dp)
                .assertRadioButton(selected = true)
                .assertIsNotFocused()
            // As on iOS the chosen row has no fill: its checkmark alone carries the choice.
            assertSameRowGround(row, dialogText("New project"))
            val labelLayout = text(longProjectName, useUnmergedTree = true).textLayoutResult()
            assertTrue(labelLayout.lineCount > 1)
            assertFalse(labelLayout.hasVisualOverflow)
            dialogText("New project").performClick()
            compose.runOnIdle { assertTrue(naming) }
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun projectMovePickerChecksTheChatsProjectAndOffersTheWayOut() = compose.withKeyboardInput {
        val moves = mutableListOf<String?>()
        var dismissed = false
        setOkouContent {
            ProjectMovePicker(
                projects =
                    listOf(
                        confirmedProject("p-1", "Operations"),
                        confirmedProject("p-2", "Research"),
                    ),
                currentProjectId = "p-1",
                dismiss = { dismissed = true },
                move = { moves += it },
                nameProject = {},
            )
        }

        val current = dialogText("Operations").assertIsDisplayed()
        current.assertRadioButton(selected = true).assertIsFocused()
        val rowBounds = current.bounds()
        val label = text("Operations", useUnmergedTree = true).bounds()
        // iOS row: 16 dp edge, the 28 dp leading slot and a 12 dp gap before the title.
        assertEquals(56f, (label.left - rowBounds.left).value, 1f)
        // Every row sits on one card: the check alone marks the project it is in.
        val other = dialogText("Research").assertRadioButton(selected = false)
        assertSameRowGround(current, other)
        tag("project_move_search").assertDoesNotExist()

        dialogText("New project")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected))
        other.performClick()
        dialogText("Remove from project")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .performClick()
        compose.runOnIdle { assertEquals(listOf("p-2", null), moves) }
        current.performClick()
        compose.runOnIdle {
            assertTrue(dismissed)
            assertEquals(2, moves.size)
        }
    }

    @Test
    fun projectMovePickerSearchesALongListAndHidesRemoveOutsideAProject() {
        setOkouContent {
            ProjectMovePicker(
                projects = (1..9).map { confirmedProject("p-$it", "Launch $it") },
                currentProjectId = null,
                dismiss = {},
                move = {},
                nameProject = {},
            )
        }
        dialogText("Remove from project").assertDoesNotExist()
        val search = tag("project_move_search")
        search.performTextReplacement("launch 7")
        dialogText("Launch 7").assertIsDisplayed()
        dialogText("Launch 1").assertDoesNotExist()
        search.performTextReplacement("nothing like it")
        dialogText("No projects found").assertIsDisplayed()
        dialogText("New project").assertIsDisplayed()
    }

    @Test
    fun modelAccountHeadersUseRadioSelectionAndReconnectStatusOnProviderCardSurface() =
        compose.withKeyboardInput {
            val colors = defaultLightPalette()
            val activeEmail = "personal.account@example.test"
            val active = modelAccount("active", activeEmail, isActive = true, planType = "plus")
            val standby = modelAccount("standby", "other@example.test")
            val reconnect = modelAccount("expired", "expired@example.test", needsReconnect = true)
            val state = mutableStateOf(accountsState(active, standby, reconnect))
            val activations = mutableListOf<String>()
            setOkouContent {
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
                    )
                }
            }

            fun assertStatusStyle(label: String) {
                val style = text(label, useUnmergedTree = true).textLayoutResult().layoutInput.style
                // The plan is a quiet caption capsule under the email.
                assertEquals(OkouTypography.labelMedium.fontSize, style.fontSize)
                assertEquals(OkouTypography.labelMedium.lineHeight, style.lineHeight)
                assertEquals(FontWeight.Normal, style.fontWeight)
            }

            val activeRow = text(activeEmail)
            val standbyRow = text("other@example.test")
            activeRow.assertRadioButton(selected = true).assertTextEquals(activeEmail, "Plus")
            standbyRow
                .assertRadioButton(selected = false)
                .assertTextEquals("other@example.test")
                .assertHeightIsEqualTo(56.dp)
            assertStatusStyle("Plus")
            val activePixels = activeRow.pixels()
            val standbyPixels = standbyRow.pixels()
            activePixels.assertPixel(activePixels.width / 2, 8, colors.surfaceContainerLow)
            standbyPixels.assertPixel(standbyPixels.width / 2, 8, colors.surfaceContainerLow)
            // No selection fill: the active row keeps the card's ground across its whole width
            // (sampling the ground, since the check's antialiased edge passes through that grey).
            activePixels.assertPixel(4, activePixels.height / 2, colors.surfaceContainerLow)
            activePixels.assertHasColor(colors.primary)
            // The standby row has no check: no primary in its trailing slot. (The email is in the
            // text colour, which equals the ink primary, so only the slot is sampled.)
            val checkSlot = (standbyPixels.width - 40 until standbyPixels.width)
            assertFalse(
                checkSlot.any { x ->
                    (0 until standbyPixels.height).any { y ->
                        val actual = standbyPixels[x, y]
                        abs(colors.primary.red - actual.red) <= COLOR_TOLERANCE &&
                            abs(colors.primary.green - actual.green) <= COLOR_TOLERANCE &&
                            abs(colors.primary.blue - actual.blue) <= COLOR_TOLERANCE
                    }
                },
            )
            assertEquals(1, text(activeEmail, useUnmergedTree = true).textLayoutResult().lineCount)
            val activeEmailBounds = text(activeEmail, useUnmergedTree = true).bounds()
            val quotaBounds = compose.onAllNodesWithText("Usage unavailable")[0].bounds()
            assertEquals(activeEmailBounds.left, quotaBounds.left)
            assertTrue(quotaBounds.top >= activeRow.bounds().bottom)

            val expiredRow =
                text("expired@example.test")
                    .assertIsNotEnabled()
                    .assertTextEquals("expired@example.test")
            // iOS: an expired sign-in has no usage to show; one red body row under the account
            // says what to do and carries Reconnect.
            val reconnectStatus = text("Reconnect required", useUnmergedTree = true)
            val reconnectStyle = reconnectStatus.textLayoutResult().layoutInput.style
            assertEquals(OkouTypography.bodyLarge.fontSize, reconnectStyle.fontSize)
            assertEquals(colors.error, textColor("Reconnect required"))
            assertTrue(reconnectStatus.bounds().top >= expiredRow.bounds().bottom)
            text("Reconnect").assertIsEnabled()

            standbyRow.focus()
            val standbyBoundsBefore = standbyRow.bounds()
            val standbyEmailBefore = text("other@example.test", useUnmergedTree = true).bounds()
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
            assertEquals(standbyBoundsBefore.height, standbyRow.bounds().height)
            assertEquals(
                standbyEmailBefore.width,
                text("other@example.test", useUnmergedTree = true).bounds().width,
            )
            switchingIndicator.pixels().assertHasColor(colors.primary, "switching indicator")

            standbyRow.performSemanticsAction(SemanticsActions.OnClick)
            activeRow.performSemanticsAction(SemanticsActions.OnClick)
            compose.runOnIdle {
                assertEquals(listOf("standby"), activations)
                state.value =
                    accountsState(
                        active.copy(isActive = false),
                        standby.copy(isActive = true),
                        reconnect,
                    )
            }
            switchingIndicator.assertDoesNotExist()
            standbyRow
                .assertIsFocused()
                .assertIsEnabled()
                .assertIsSelected()
                .assertTextEquals("other@example.test")
            activeRow.assertIsEnabled().assertIsNotSelected().assertTextEquals(activeEmail, "Plus")
            standbyRow.pixels().assertHasColor(colors.primary, "selected standby radio")

            val expiredActive =
                modelAccount(
                    id = "expired-active",
                    email = "active-expired@example.test",
                    isActive = true,
                    planType = "pro",
                    needsReconnect = true,
                )
            compose.runOnIdle { state.value = accountsState(expiredActive) }
            text("active-expired@example.test")
                .assertRadioButton(selected = true)
                .assertIsNotEnabled()
                .assertTextEquals("active-expired@example.test", "Pro")
            text("Reconnect required").assertIsDisplayed()
            text("Reconnect").assertIsDisplayed().assertIsEnabled()
        }

    @Test
    fun settingsRowsPreserveForegroundsAndIndicationAndInlineActionFocus() =
        compose.withKeyboardInput {
            val colors = defaultLightPalette()
            val disabledContent = colors.onSurface.copy(alpha = 0.38f)
            val hoverExpected = colors.onSurface.copy(alpha = .08f).compositeOver(colors.surface)
            val checked = mutableStateOf(false)
            setOkouContent {
                Surface(color = colors.surface) {
                    Column(Modifier.padding(16.dp)) {
                        SettingsSwitchRow(
                            "Switch setting",
                            leading = {},
                            checked = checked.value,
                            onCheckedChange = { checked.value = it },
                            modifier = Modifier.testTag("switch_row"),
                        )
                        ConversationTextAction({}, Modifier.testTag("inline_action")) { color ->
                            Text("Open source", color = color)
                        }
                        OkouCheckRow(
                            "Selected radio",
                            selected = true,
                            onClick = {},
                            detail = "Selected supporting",
                        )
                        OkouCheckRow(
                            "Disabled radio",
                            selected = false,
                            onClick = {},
                            detail = "Disabled supporting",
                            enabled = false,
                        )
                        SettingsChoiceRow(
                            "Disabled choice",
                            selected = false,
                            enabled = false,
                            onClick = {},
                        )
                        SettingsRow(
                            title = "Disabled row",
                            leading = { SettingsIcon(UiR.drawable.okou_ic_search) },
                            value = "Row value",
                            supportingText = "Row detail",
                            modifier = Modifier.testTag("disabled_row"),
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
                            "Read-only info",
                            leading = { SettingsIcon(UiR.drawable.okou_ic_search) },
                            value = "Info value",
                        )
                    }
                }
            }

            // iOS supporting text stays muted on a chosen row, which has no fill.
            assertEquals(colors.onSurfaceVariant, textColor("Selected supporting"))
            assertEquals(disabledContent, textColor("Disabled supporting"))
            assertEquals(disabledContent, textColor("Disabled choice"))
            text("Disabled row").assertIsNotEnabled()
            text("Disabled switch")
                .assertIsNotEnabled()
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.ToggleableState,
                        ToggleableState.On,
                    ),
                )
            for (label in
                listOf(
                    "Disabled row",
                    "Row value",
                    "Row detail",
                    "Disabled switch",
                    "Switch detail",
                )) {
                assertEquals(label, disabledContent, textColor(label))
            }
            val disabledRowPixels = tag("disabled_row").pixels()
            val disabledOnSurface = disabledContent.compositeOver(colors.surface)
            assertTrue(
                "Expected muted leading icon in disabled row",
                (8 until 28).any { x ->
                    (0 until disabledRowPixels.height).any { y ->
                        val actual = disabledRowPixels[x, y]
                        abs(disabledOnSurface.red - actual.red) <= COLOR_TOLERANCE &&
                            abs(disabledOnSurface.green - actual.green) <= COLOR_TOLERANCE &&
                            abs(disabledOnSurface.blue - actual.blue) <= COLOR_TOLERANCE
                    }
                },
            )
            text("Read-only info").assertIsEnabled().assert(hasClickAction().not())
            assertEquals(colors.onSurface, textColor("Read-only info"))
            // The value is a step lighter than the title, as iOS draws it.
            assertEquals(OkouLightColors.trailingValue, textColor("Info value"))

            val switchRow = tag("switch_row")
            switchRow.pixels().assertPixel(8, 8, colors.surface)
            switchRow.performMouseInput { moveTo(centerLeft + Offset(8f, 0f)) }
            switchRow.pixels().assertPixel(8, 8, hoverExpected, "SettingsSwitchRow row indication")
            switchRow.performMouseInput { exit() }

            val action = tag("inline_action")
            action.pixels().assertPixel(8, 8, colors.surface)
            action.performMouseInput { moveTo(center) }
            val hoveredPixels = action.pixels()
            hoveredPixels.assertPixel(hoveredPixels.width / 2, 1, hoverExpected)
            action.performMouseInput { exit() }

            action.focus()
            val focusedPixels = action.pixels()
            val x = focusedPixels.width / 2
            listOf(
                    0 to colors.surface,
                    2 to colors.onSurface,
                    3 to colors.onSurface,
                    4 to colors.surface,
                )
                .forEach { (y, expected) -> focusedPixels.assertPixel(x, y, expected) }
        }

    @Test
    fun userBubblesTablesImagesAndSkeletonsPaintTheirIosFills() {
        val containerHigh = Color(0xFF225588)
        val userMessage =
            ConversationMessage(
                HistoryMessage(
                    "user-1",
                    runId = null,
                    HistoryRole.User,
                    listOf(HistoryBlock(HistoryBlockKind.Text, "Hello")),
                ),
            )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            ChatListApiFixture().use { fixture ->
                val images = InlineArtifactImages(fixture.service.artifacts, scope) { throw it }
                val artifacts =
                    ChatArtifactActions(
                        open = { _, _ -> },
                        restoreKey = null,
                        restored = {},
                        images = images,
                        threadId = "t-1",
                    )
                compose.setContent {
                    MaterialTheme(
                        colorScheme = lightColorScheme(surfaceContainerHigh = containerHigh),
                    ) {
                        Column(Modifier.width(360.dp)) {
                            ConversationMessageRow(userMessage)
                            Box(Modifier.testTag("markdown_table")) {
                                HistoryMarkdown(
                                    "| Col A | Col B |\n| --- | --- |\n| 1 | 2 |",
                                    MaterialTheme.typography.bodyLarge,
                                    artifacts = null,
                                    messageId = "table-1",
                                    artifactTurnKey = "turn-1",
                                )
                            }
                            Box(Modifier.testTag("inline_image_wrap")) {
                                ConversationInlineImage(
                                    "Diagram",
                                    source = null,
                                    outerLink = null,
                                    focusKey = "img-1",
                                    artifacts = artifacts,
                                    links = null,
                                    find = null,
                                )
                            }
                            Box(Modifier.testTag("settings_skeleton")) {
                                SettingsPlaceholder(visible = true)
                            }
                            Box(Modifier.testTag("connector_skeleton")) {
                                ConnectorSkeleton(label = "Loading", rows = 1, visible = true)
                            }
                        }
                    }
                }

                // iOS UserMessageView: a gray-200 bubble.
                tag("message_body_user-1")
                    .pixels()
                    .assertHasColor(OkouLightColors.tokens.gray200, "message_body_user-1")
                // iOS markdown tables: the header row on the selected fill.
                tag("markdown_table")
                    .pixels()
                    .assertHasColor(OkouLightColors.fillSelected, "markdown_table")
                // The image placeholder still takes Material's surfaceContainerHigh.
                tag("inline_image_wrap").pixels().assertHasColor(containerHigh, "inline_image_wrap")
                // Skeletons paint the Web's skeleton grey under the shared shimmer, as on iOS.
                for (tagName in listOf("settings_skeleton", "connector_skeleton")) {
                    tag(tagName).pixels().assertHasColor(OkouLightColors.tokens.skeleton, tagName)
                }
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun trailingToolFilterMenuDismissesWhenButtonBecomesDisabled() {
        var enabled by mutableStateOf(true)
        setOkouContent {
            WorkspaceToolFilterButton(
                active = false,
                stateDescription = "All",
                contentDescription = WorkflowsR.string.workflow_scope_filter,
                testTag = "test_tool_filter",
                onMenuOpened = {},
                enabled = enabled,
            ) { close ->
                listOf(WorkspaceMenuItem("Only me", selected = false, onClick = close))
            }
        }

        tag("test_tool_filter").assertIsEnabled().performClick()
        tag("workspace_popup").assertIsDisplayed()

        compose.runOnIdle { enabled = false }
        tag("test_tool_filter").assertIsNotEnabled()
        tag("workspace_popup").assertDoesNotExist()
    }

    @Test
    fun disablingThePickerMovesFocusToItsFallbackWithoutRemovingTheRow() =
        compose.withKeyboardInput {
            val enabled = mutableStateOf(true)
            setOkouContent {
                Column {
                    val fallback = remember { FocusRequester() }
                    SettingsRow(
                        "Image generation",
                        leading = { SettingsIcon(UiR.drawable.okou_ic_image) },
                        modifier = Modifier.focusRequester(fallback),
                        onClick = {},
                    )
                    SettingsPickerRow(
                        "Image model",
                        value = "Model",
                        leading = { SettingsIcon(UiR.drawable.okou_ic_memory) },
                        enabled = enabled.value,
                        fallbackFocus = fallback,
                    ) {}
                }
            }
            val picker = text("Image model").focus()
            compose.runOnIdle { enabled.value = false }
            picker.assertIsDisplayed().assertIsNotEnabled()
            text("Image generation").assertIsFocused()
        }

    @Test
    fun pendingConfirmationKeepsItsFocusAndSizeAndBlocksRepeatActivation() = withTouchModeDisabled {
        val colors = defaultLightPalette()
        val pending = mutableStateOf(false)
        var calls = 0
        setOkouContent {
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
        val confirm = text("Disconnect").focus()
        val original = confirm.bounds()
        val enabledAppearance = confirm.bitmap()
        // A pointer press starts the platform press ripple, whose fade runs on wall-clock time in
        // Robolectric, outside the test clock, so it would leak into the bitmaps compared below.
        // The semantics click activates without one; the pointer click is covered at the end.
        confirm.performSemanticsAction(SemanticsActions.OnClick)
        val progress = text("Disconnecting…").assertIsFocused().assertIsNotEnabled()
        assertEquals(original, progress.bounds())
        val pendingImage = progress.captureToImage()
        pendingImage.toPixelMap().assertHasColor(colors.onBackground, "focus ring")
        val pendingAppearance = pendingImage.asAndroidBitmap()
        progress.performMouseInput { moveTo(center) }
        assertTrue(
            "Pending confirmation should keep focus appearance on hover",
            pendingAppearance.sameAs(progress.bitmap()),
        )
        progress.performMouseInput { press() }
        compose.mainClock.advanceTimeBy(150)
        assertTrue(
            "Pending confirmation should keep focus appearance during press",
            pendingAppearance.sameAs(progress.bitmap()),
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
        assertTrue(enabledAppearance.sameAs(confirm.bitmap()))
        confirm.performMouseInput { moveTo(center) }
        assertFalse(enabledAppearance.sameAs(confirm.bitmap()))
        confirm.performClick()
        compose.runOnIdle { assertEquals(2, calls) }
        text("Disconnecting…").assertIsFocused().assertIsNotEnabled()
    }

    @Test
    fun okouOutlineActionButtonRetainsDisabledFocusAndSupportsDestructiveColor() =
        compose.withKeyboardInput {
            val enabled = mutableStateOf(true)
            var calls = 0
            val colors = lightColorScheme(error = Color(0xFFB3261E))
            compose.setContent {
                MaterialTheme(colorScheme = colors) {
                    OkouActionButton(
                        "Decline",
                        onClick = { calls++ },
                        enabled = enabled.value,
                        treatment = OkouActionTreatment.Outline,
                        pending = !enabled.value,
                        destructive = true,
                    )
                }
            }
            val button = text("Decline")
            assertEquals(colors.error, textColor("Decline"))
            button.focus().performClick()
            compose.runOnIdle {
                assertEquals(1, calls)
                enabled.value = false
            }
            button
                .assertIsNotEnabled()
                .assertIsFocused()
                .performSemanticsAction(SemanticsActions.OnClick)
            compose.runOnIdle {
                assertEquals(1, calls)
                enabled.value = true
            }
            button.assertIsEnabled().assertIsFocused().performClick()
            compose.runOnIdle { assertEquals(2, calls) }
        }

    private fun defaultLightPalette() = resolvePalette(OkouColorPalette.DEFAULT, dark = false)

    private fun setOkouContent(content: @Composable () -> Unit) {
        compose.setContent { OkouTheme(dark = false, content = content) }
    }

    private fun tag(name: String) = compose.onNodeWithTag(name)

    private fun text(label: String, useUnmergedTree: Boolean = false) =
        compose.onNodeWithText(label, useUnmergedTree = useUnmergedTree)

    private fun dialogText(label: String) =
        compose.onNode(hasText(label) and hasAnyAncestor(isDialog()))

    private fun confirmedProject(id: String, name: String) =
        ConfirmedProject(id, name, "2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z")

    private fun accountsState(vararg items: ModelAccountSubscription) =
        WorkspaceSettingsState(accounts = SettingsRead(items.toList()))

    private fun modelAccount(
        id: String,
        email: String,
        isActive: Boolean = false,
        planType: String? = null,
        needsReconnect: Boolean = false,
    ) =
        ModelAccountSubscription(
            id = id,
            isActive = isActive,
            type = ModelAccountType.CODEX_OAUTH_TOKEN,
            framework = ModelAccountFramework.CODEX,
            createdAt = "2026-01-01T00:00:00Z",
            updatedAt = "2026-01-01T00:00:00Z",
            accountEmail = email,
            planType = planType,
            needsReconnect = needsReconnect,
            lastRefreshErrorCode = null,
        )

    private fun SemanticsNodeInteraction.bounds() = getUnclippedBoundsInRoot()

    private fun SemanticsNodeInteraction.focus() =
        performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()

    private fun SemanticsNodeInteraction.pixels() = captureToImage().toPixelMap()

    private fun SemanticsNodeInteraction.bitmap() = captureToImage().asAndroidBitmap()

    /**
     * Two rows of one list paint the same ground at their leading edge: no selected fill. Halfway
     * down, since a card's own round corners cut into its first and last rows.
     */
    private fun assertSameRowGround(
        selected: SemanticsNodeInteraction,
        other: SemanticsNodeInteraction,
    ) {
        val chosen = selected.pixels()
        val plain = other.pixels()
        val expected = plain[8, plain.height / 2]
        chosen.assertPixel(8, chosen.height / 2, expected, "selected row ground")
    }

    private fun SemanticsNodeInteraction.assertMaterialActionButton() =
        assertHeightIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)

    private fun SemanticsNodeInteraction.assertRadioButton(selected: Boolean) =
        assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)).let {
            if (selected) it.assertIsSelected() else it.assertIsNotSelected()
        }

    private fun SemanticsNodeInteraction.assertSelection(range: TextRange) =
        assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, range))

    private fun PixelMap.assertPixel(x: Int, y: Int, expected: Color, label: String = "pixel") {
        val actual = this[x, y]
        assertTrue(
            "$label expected $expected, got $actual",
            abs(expected.red - actual.red) <= COLOR_TOLERANCE &&
                abs(expected.green - actual.green) <= COLOR_TOLERANCE &&
                abs(expected.blue - actual.blue) <= COLOR_TOLERANCE,
        )
    }

    private fun PixelMap.assertHasColor(target: Color, label: String = "node") {
        assertTrue("Expected $target in $label", containsColor(target, COLOR_TOLERANCE))
    }

    private fun textColor(label: String): Color =
        text(label, useUnmergedTree = true).textLayoutResult().layoutInput.style.color
}
