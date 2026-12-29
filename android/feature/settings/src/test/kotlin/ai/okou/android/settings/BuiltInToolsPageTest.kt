package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.feature.settings.R
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.assertEquals
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class BuiltInToolsPageTest : SettingsLayoutFixture() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val keyboard = keyboardInputModeManager()

    private val sunburstLabel = "GPT Image 2.6 Sunburst"
    private val nanoBananaLabel = "Nano Banana 3"

    @After fun closeOwner() = scope.cancel()

    @Test
    fun cachedCatalogFailureKeepsItsRowAndClearsFeedbackOnExit() {
        val family = DataToolFamily("finance", mapOf("en-US" to "Financial data"))
        var now = 0L
        var fail = false
        val fixture = ToolFixture(onCatalog = { if (fail) http400() else listOf(family) })
        val model = render(fixture, nowMillis = { now })
        val row = text("Financial data").assertIsEnabled()
        compose.runOnIdle {
            now += 600_001L
            fail = true
            model.refresh()
        }
        val failure = text("Tools are temporarily unavailable.")
        failure.assertIsDisplayed()
        row.assertIsEnabled()
        compose.runOnIdle { model.hidePage() }
        failure.assertDoesNotExist()
    }

    @Test
    fun refreshingAnEmptyCatalogKeepsTheFollowingSectionInPlaceThroughFinalFailure() {
        val finishRefresh = CompletableDeferred<Unit>()
        var now = 0L
        val service =
            ToolFixture(
                onCatalog = {
                    if (now > 0L) {
                        finishRefresh.await()
                        http400()
                    }
                    emptyList()
                },
            )
        val model = render(service, nowMillis = { now })
        val imageSection = modelPicker().assertIsEnabled()
        val position = imageSection.getUnclippedBoundsInRoot()
        val progress = desc(compose.activity.getString(R.string.settings_data_tools))
        completeOnExit(finishRefresh) {
            compose.runOnIdle {
                now = 600_001L
                model.refresh()
            }
            progress.assertIsDisplayed()
            assertEquals(position, imageSection.getUnclippedBoundsInRoot())
        }
        text("Tools are temporarily unavailable.").assertIsDisplayed()
        progress.assertDoesNotExist()
        assertEquals(position, imageSection.getUnclippedBoundsInRoot())
    }

    @Test
    fun disablingImageGenerationReturnsKeyboardFocusAndRetainsTheModel() =
        withTouchMode(false) {
            val service = ToolFixture()
            val model = render(service, keyboard)
            val picker = modelPicker()
            val generation = imageToggle()
            val saved = selectable(sunburstLabel)
            val bounds = picker.assertIsEnabled().getUnclippedBoundsInRoot()
            picker.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            picker.performKeyInput { pressKey(Key.Enter) }
            saved.assertIsSelected()

            compose.runOnIdle {
                service.imageEnabled = false
                model.refresh()
            }

            saved.assertDoesNotExist()
            generation.assertIsOff().assertIsFocused()
            assertEquals(bounds, picker.assertIsNotEnabled().getUnclippedBoundsInRoot())
            text(sunburstLabel).assertIsDisplayed()

            generation.performClick()
            saved.assertDoesNotExist()
            picker.assertIsEnabled().performClick()
            saved.assertIsSelected()
        }

    @Test
    fun imageModelCanBeChangedWhileTheOptimisticEnableIsSaving() {
        val toggleGate = SuspendGate()
        val imageChanges = mutableListOf<String>()
        val toolFixture =
            ToolFixture(
                imageEnabled = false,
                onSetEnabled = { id, enabled ->
                    assertEquals(imageGenerationTool, id)
                    toggleGate.hold()
                    enabled
                },
                onSelectImage = { it.also(imageChanges::add) },
            )
        val model = render(toolFixture)
        val generation = imageToggle()
        val picker = modelPicker()
        val bounds = picker.assertIsNotEnabled().getUnclippedBoundsInRoot()

        generation.assertIsOff().performClick().assertIsOn()
        compose.waitUntil { compose.runOnIdle { toggleGate.started.isCompleted } }
        assertEquals(bounds, picker.assertIsEnabled().getUnclippedBoundsInRoot())
        compose
            .onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
            .assertDoesNotExist()
        picker.performClick()
        selectable(nanoBananaLabel).performClick()
        text(nanoBananaLabel).assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf("google/gemini-nano-banana-3"), imageChanges) }

        compose.runOnIdle { toggleGate.release.complete(Unit) }
        compose.waitUntil { compose.runOnIdle { model.state.value.savingTools.isEmpty() } }
        generation.assertIsOn()
        assertEquals(bounds, picker.assertIsEnabled().getUnclippedBoundsInRoot())
    }

    @Test
    fun keyboardFocusFallsOnTheFirstOptionWhenCurrentModelIsAbsentFromCatalog() =
        withTouchMode(false) {
            render(ToolFixture("gpt-image-newer-client"), keyboard)
            modelPicker().performClick()
            selectable(sunburstLabel).assertIsFocused()
        }

    @Test
    fun imageSaveKeepsTheRowInPlaceAndReopensOnTheConfirmedModelAfterFailure() {
        val reject = CompletableDeferred<Unit>()
        val model = renderFailingImage(reject)
        val row = modelPicker()
        val before = row.getUnclippedBoundsInRoot()
        val pending = desc("Saving…")

        row.performClick()
        selectable(nanoBananaLabel).performClick()
        pending.assertDoesNotExist()
        text(nanoBananaLabel).assertIsDisplayed()
        assertEquals(before, row.assertIsEnabled().getUnclippedBoundsInRoot())

        compose.runOnIdle { reject.complete(Unit) }
        compose.waitUntil { compose.runOnIdle { model.state.value.pendingImage == null } }
        pending.assertDoesNotExist()
        text(sunburstLabel).assertIsDisplayed()
        assertEquals(before, row.getUnclippedBoundsInRoot())
        row.performClick()
        selectable(sunburstLabel).assertIsSelected()
    }

    @Test
    fun imageSaveFailureIsVisibleInTheReopenedPicker() {
        val reject = CompletableDeferred<Unit>()
        renderFailingImage(reject)
        val picker = modelPicker()
        val attempted = selectableMatcher(nanoBananaLabel)
        val confirmed = selectableMatcher(sunburstLabel)
        val failure = hasText(compose.activity.getString(R.string.settings_tool_image_save_failed))
        val dialogFailure = failure and hasAnyAncestor(isDialog())

        picker.assertIsEnabled().performClick()
        compose.onNode(attempted).performClick()
        picker.assertIsEnabled().performClick()
        compose.onNode(attempted).assertIsSelected()

        compose.runOnIdle { reject.complete(Unit) }
        compose.waitUntilExactlyOneExists(dialogFailure)
        compose.onNode(dialogFailure).assertIsDisplayed()
        compose.onAllNodes(failure).assertCountEquals(1)
        compose.onNode(confirmed).assertIsSelected()
    }

    @Test
    fun confirmedLegacyModelStaysInThePickerUntilItsReplacementIsSaved() {
        val legacyId = "fal-ai/flux-pro/v1.1"
        val acknowledge = CompletableDeferred<Unit>()
        render(
            ToolFixture(legacyId) { id ->
                acknowledge.await()
                id
            },
        )
        val picker = modelPicker()
        val choices = compose.onNode(hasScrollToIndexAction() and hasAnyAncestor(isDialog()))
        val legacy = selectableMatcher("Flux Pro v1.1")
        val sunburst = selectableMatcher(sunburstLabel)

        picker.performClick()
        compose.onNode(legacy).assertIsSelected()
        choices.performScrollToKey("openai/gpt-image-2.6-sunburst")
        compose.onNode(sunburst).performClick()

        picker.performClick()
        compose.onNode(sunburst).assertIsSelected()
        choices.performScrollToKey(legacyId)
        compose.onNode(legacy).assertIsDisplayed()

        compose.runOnIdle { acknowledge.complete(Unit) }
        compose.waitUntilDoesNotExist(legacy)
        choices.performScrollToKey("openai/gpt-image-2.6-sunburst")
        compose.onNode(sunburst).assertIsSelected()
    }

    @Test
    fun replacementCatalogKeepsTheHiddenSavedModelInTheValueOnly() {
        render(ToolFixture("fal-ai/flux-2-pro"))
        text("FLUX.2 Pro").assertIsDisplayed()
        modelPicker().performClick()
        selectable("FLUX.2 Pro").assertDoesNotExist()
    }

    @Test
    fun freePlanShowsTheEffectiveModelAndExplainsDisabledChoices() {
        render(ToolFixture(currentImage = "fal-ai/flux-pro/v1.1", paidModels = false))
        text(nanoBananaLabel).assertIsDisplayed()
        modelPicker().assertIsEnabled().performClick()
        selectable(nanoBananaLabel).assertIsSelected()
        selectable("Flux Pro v1.1").assertDoesNotExist()
        selectable(sunburstLabel)
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    "Requires a paid plan",
                ),
            )
    }

    @Test
    fun planDowngradeDuringPendingImageSaveKeepsChoiceVisibleAndHonorsFallbackClick() {
        val sunburstId = "openai/gpt-image-2.6-sunburst"
        val nanoBananaId = "google/gemini-nano-banana-3"
        val holdFirstWrite = CompletableDeferred<Unit>()
        val writes = mutableListOf<String>()
        val service =
            ToolFixture(
                currentImage = "bytedance-seed/seedream-5-5",
                onSelectImage = { id ->
                    writes += id
                    if (id == sunburstId) holdFirstWrite.await()
                    id
                },
            )
        val model = render(service)
        val picker = modelPicker()
        val sunburst = selectableMatcher(sunburstLabel)
        val nanoBanana = selectableMatcher(nanoBananaLabel)
        val recraft = selectableMatcher("Recraft V4.1 Vector")

        completeOnExit(holdFirstWrite) {
            text("Seedream 5.5").assertIsDisplayed()
            picker.assertIsEnabled().performClick()
            compose.onNode(sunburst).performClick()
            text(sunburstLabel).assertIsDisplayed()
            compose.waitUntil { compose.runOnIdle { writes == listOf(sunburstId) } }

            compose.runOnIdle {
                service.paidModels = false
                model.invalidateBilling()
            }
            compose.waitUntil {
                compose.runOnIdle { model.state.value.paidImageModelsAvailable == false }
            }
            text(sunburstLabel).assertIsDisplayed()

            picker.assertIsEnabled().performClick()
            compose.onNode(sunburst).assertIsSelected().assertIsNotEnabled()
            compose.onNode(recraft).assertIsNotEnabled()
            compose.onNode(nanoBanana).assertIsEnabled().assertIsNotSelected().performClick()
            text(nanoBananaLabel).assertIsDisplayed()
            compose.runOnIdle { assertEquals(listOf(sunburstId), writes) }
        }

        compose.waitUntil { compose.runOnIdle { model.state.value.pendingImage == null } }
        compose.runOnIdle { assertEquals(listOf(sunburstId, nanoBananaId), writes) }
        text(nanoBananaLabel).assertIsDisplayed()

        compose.runOnIdle {
            service.paidModels = true
            model.invalidateBilling()
        }
        compose.waitUntil {
            compose.runOnIdle { model.state.value.paidImageModelsAvailable == true }
        }
        text(nanoBananaLabel).assertIsDisplayed()
    }

    private fun http400(): Nothing = throw ApiFailure.Http(400, null, null, null)

    private fun modelPicker() = text("Image generation model")

    private fun imageToggle() = compose.onNode(hasText("Image generation") and isToggleable())

    private fun selectableMatcher(label: String) = hasText(label) and isSelectable()

    private fun selectable(label: String) = compose.onNode(selectableMatcher(label))

    private fun renderFailingImage(reject: CompletableDeferred<Unit>) =
        render(
            ToolFixture {
                reject.await()
                http400()
            },
            onSessionFailure = { check(it is ApiFailure.Http) },
        )

    private fun render(
        service: BuiltInToolsService,
        inputModeManager: InputModeManager? = null,
        nowMillis: () -> Long = System::currentTimeMillis,
        onSessionFailure: (Exception) -> Unit = { throw it },
    ): BuiltInToolsSettings {
        val imageFailure = mutableStateOf<FeedbackReceipt<SettingsNotice>?>(null)
        val model =
            BuiltInToolsSettings(
                scope,
                service,
                WorkspaceIdentity("https://api.okou.ai", "user-a", "session-a", "org-a"),
                cache = null,
                authorized = { true },
                onSessionFailure = onSessionFailure,
                nowMillis = nowMillis,
                catalogClock =
                    if (nowMillis == System::currentTimeMillis) MemorySnapshotClock
                    else monotonicTimeSource(nowMillis),
            ) {
                if (it == SettingsNotice.ImageModelSaveFailed)
                    imageFailure.value = FeedbackReceipt(it)
            }
        compose.setContent {
            CompositionLocalProvider(
                LocalInputModeManager provides (inputModeManager ?: LocalInputModeManager.current),
            ) {
                OkouTheme(dark = false) {
                    val snackbar = remember { SnackbarHostState() }
                    val feedbackInOverlay = remember { mutableStateOf(false) }
                    val refreshFailure =
                        model.state.collectAsStateWithLifecycle().value.catalog.refreshFailure
                    Column {
                        BuiltInToolsPage("My Space", model, snackbar) {
                            feedbackInOverlay.value = it
                        }
                        PaneFeedback(
                            listOf(
                                settingsRefreshError(
                                    snackbar,
                                    refreshFailure,
                                    R.string.settings_tools_unavailable,
                                    model::dismissCatalogFailure,
                                ),
                                imageFailure.value?.let { receipt ->
                                    PaneFeedbackError(receipt.order) {
                                        val msg =
                                            stringResource(R.string.settings_tool_image_save_failed)
                                        PaneFeedbackFailure(snackbar, receipt, msg) {
                                            imageFailure.value = null
                                        }
                                    }
                                },
                            ),
                        )
                        WorkspaceFeedbackTimeout(snackbar)
                        if (!feedbackInOverlay.value)
                            WorkspaceFeedbackHost(snackbar, Modifier, manageTimeout = false)
                    }
                }
            }
        }
        return model
    }

    private class ToolFixture(
        private val currentImage: String = "gpt-image-2.5-flare",
        var imageEnabled: Boolean = true,
        var paidModels: Boolean = true,
        private val onCatalog: suspend () -> List<DataToolFamily> = { emptyList() },
        private val onSetEnabled: (suspend (String, Boolean) -> Boolean)? = null,
        private val onSelectImage: suspend (String) -> String = { it },
    ) : BuiltInToolsService {
        override suspend fun catalog(): List<DataToolFamily> = onCatalog()

        override suspend fun disabledTools(): Set<String> =
            if (imageEnabled) emptySet() else setOf(imageGenerationTool)

        override suspend fun setEnabled(id: String, enabled: Boolean): Boolean =
            onSetEnabled?.invoke(id, enabled)
                ?: enabled.also { if (id == imageGenerationTool) imageEnabled = it }

        override suspend fun imageModel() = currentImage

        override suspend fun selectImageModel(id: String) = onSelectImage(id)

        override suspend fun paidImageModelsAvailable() = paidModels
    }
}
