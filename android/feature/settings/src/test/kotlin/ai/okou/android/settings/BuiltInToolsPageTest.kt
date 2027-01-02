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
    fun savedQwenPreferenceShowsOnlyQwenImage35() {
        render(ToolFixture("alibaba/qwen-image-3/text-to-image"))
        text("Qwen Image 3.5").assertIsDisplayed()
        modelPicker().performClick()
        selectable("Qwen Image 3.5").assertIsSelected()
        selectable("Qwen Image 3").assertDoesNotExist()
    }

    @Test
    fun choosingQwenImage35KeepsQwenImage35SelectedAcrossPreferenceNormalization() {
        val model =
            render(
                ToolFixture(
                    onSelectImage = { id ->
                        assertEquals("alibaba/qwen-image-3.5", id)
                        "alibaba/qwen-image-3/text-to-image"
                    },
                ),
            )
        modelPicker().performClick()
        selectable("Qwen Image 3.5").performClick()
        text("Qwen Image 3.5").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals("alibaba/qwen-image-3.5", model.state.value.confirmedImage)
        }
        modelPicker().performClick()
        selectable("Qwen Image 3.5").assertIsSelected()
    }

    @Test
    fun replacementCatalogKeepsTheHiddenSavedModelInTheValueOnly() {
        render(ToolFixture("fal-ai/flux-2-pro"))
        text("FLUX.2 Pro").assertIsDisplayed()
        modelPicker().performClick()
        selectable("FLUX.2 Pro").assertDoesNotExist()
    }

    private fun http400(): Nothing = throw ApiFailure.Http(400, null, null, null)

    private fun modelPicker() = text("Image generation model")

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

        override suspend fun selectImageModel(
            onAttemptFailed: () -> Unit,
            prepare: () -> String?,
        ) = onSelectImage(checkNotNull(prepare()))

        override suspend fun paidImageModelsAvailable() = paidModels
    }
}
