package ai.okou.android.chat

import ai.okou.android.ActivityFileFixture
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.MentionDeviceId
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.CreateThreadRequestReasoningEffort
import ai.okou.android.api.generated.SendRequestVariant1RunOptionsCodexServiceTier
import ai.okou.android.api.generated.SendRequestVariant1RunOptionsReasoningEffort
import ai.okou.android.api.generated.SendRequestVariant4
import ai.okou.android.api.generated.SendRequestVariant4DestinationVariant3
import ai.okou.android.artifacts.LocalFileState
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.composer.R
import ai.okou.android.inTag
import ai.okou.android.setOkouContent
import ai.okou.android.waitMainIdle
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * Isolated composer presentation boundary tests covering model controls, attachment previews,
 * destination selection, active editor binding, and landed slash-workflow / Chrome-profile seams
 * without concrete sibling features, resources, or fixtures.
 */
@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class ComposerEditorBoundaryUiTest : ActivityFileFixture() {
    private val target = ComposerTarget()
    private val workProfile = ComputerChromeProfile("11223300-0000-4000-8000-000000000001", "Work")
    private val personalProfile =
        ComputerChromeProfile("44556600-0000-4000-8000-000000000002", "Personal")

    private fun ChatComposerModel.savedChromeProfiles(): List<ComputerChromeProfile> =
        (uiState.value.mentions(target).single().target as ComposerMentionTarget.Computer)
            .chromeProfiles

    private fun str(id: Int) = compose.activity.getString(id)

    private class FakeWorkflowCatalog(initial: ComposerWorkflowState) : ComposerWorkflowCatalog {
        val state = MutableStateFlow(initial)

        override val updates: Flow<ComposerWorkflowState> = state

        override fun current(): ComposerWorkflowState = state.value

        override suspend fun showSuggestions(threadId: String?) = Unit
    }

    private class FakeChromeProfiles(initialEnabled: Boolean = true) : ComposerChromeProfiles {
        val enabledState = MutableStateFlow(initialEnabled)
        val observations = mutableListOf<MutableStateFlow<ComposerChromeProfileRead>>()

        override val enabled: Flow<Boolean> = enabledState

        override fun isEnabledNow(): Boolean = enabledState.value

        override suspend fun ensureEnabled() = Unit

        override fun observeProfiles(
            deviceId: String,
            isRequestCurrent: () -> Boolean,
        ): Flow<ComposerChromeProfileRead> {
            val flow =
                MutableStateFlow<ComposerChromeProfileRead>(ComposerChromeProfileRead.Loading)
            observations += flow
            return flow
        }
    }

    private fun recordingFirstInputs(
        captured: MutableList<SendRequestVariant4>,
    ): (ChatComposerService) -> ChatComposerService = { service ->
        object : ChatComposerService by service {
            override suspend fun sendFirstInput(request: SendRequestVariant4): AcceptedInput {
                captured += request
                return AcceptedInput(request.clientThreadId)
            }
        }
    }

    @Test
    fun modelControlsRenderStatusNavigateSubpageKeepOwnerStableAndResolveSendPolicy() {
        val firstInputs = mutableListOf<SendRequestVariant4>()
        val controls =
            FakeComposerModelControls(
                label = "GPT Test",
                needsAttention = true,
                listPageTitle = "Pick a model",
                sendPolicy =
                    DraftModelPolicy {
                        ResolvedDraftModel(
                            model = "resolved-model",
                            reasoningEffort = CreateThreadRequestReasoningEffort.HIGH,
                            fast = true,
                        )
                    },
            )
        withDraftComposer(
            compose.activity,
            temporary.root,
            draft = EditableComposerDraft(dirty = true, text = "Ship it"),
            wrapService = recordingFirstInputs(firstInputs),
        ) { model ->
            compose.runOnUiThread { model.open(target) }
            compose.setOkouContent {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    ChatComposerField(model, target, modelControls = controls)
                }
            }
            waitExists(hasTestTag("composer-model"))
            waitMainIdle { model.uiState.value.journal != null }
            compose.runOnIdle {
                model.editDraftModel(target, DraftModelSelection(model = "raw-model", fast = true))
            }
            waitMainIdle { model.uiState.value.draftModel(target)?.model == "raw-model" }
            val expectedState = "GPT Test, ${str(R.string.composer_model_attention)}"
            node(hasTestTag("composer-model") and hasStateDescription(expectedState))
                .assertIsDisplayed()
                .assertIsEnabled()
                .performClick()

            waitExists(hasTestTag("fake-model-page"))
            assertEquals(listOf(true), controls.optionsVisibilityEvents)

            // Updating model presentation must not restart LifecycleResumeEffect(optionsOwner).
            compose.runOnIdle {
                controls.label = "GPT Updated"
                controls.needsAttention = false
            }
            waitExists(hasText("Fake model settings: GPT Updated"))
            assertEquals(listOf(true), controls.optionsVisibilityEvents)

            tag("fake-model-open-list").performClick()
            waitExists(hasTestTag("fake-model-list-page"))
            text("Pick a model").assertIsDisplayed()

            tag("fake-model-pick-b").performClick()
            waitExists(hasTestTag("fake-model-page"))

            node(hasContentDescription(str(UiR.string.okou_back)) and inTag("model-picker"))
                .performClick()
            waitGone(hasTestTag("model-picker"))
            waitMainIdle { controls.optionsVisibilityEvents == listOf(true, false) }

            desc(str(UiR.string.composer_send)).assertIsEnabled().performClick()
            waitMainIdle { firstInputs.size == 1 }
            val sent = firstInputs.single()
            assertEquals(1, controls.resolveSendPolicyCalls)
            assertEquals(CanonicalOptional.Present("resolved-model"), sent.model)
            assertEquals(
                SendRequestVariant1RunOptionsReasoningEffort.HIGH,
                sent.runOptions?.reasoningEffort,
            )
            assertEquals(
                SendRequestVariant1RunOptionsCodexServiceTier.FAST,
                sent.runOptions?.codexServiceTier,
            )
        }
    }

    @Test
    fun modelControlsRespectAvailabilityAndCatalogUnavailableRowInCompactLayout() {
        val controls =
            FakeComposerModelControls(
                label = "GPT Test",
                enabled = false,
                opens = true,
                catalogUnavailable = true,
            )
        val compact = mutableStateOf(false)
        withDraftComposer(
            compose.activity,
            temporary.root,
            draft = EditableComposerDraft(dirty = true, text = "Hello"),
        ) { model ->
            compose.runOnUiThread { model.open(target) }
            compose.setOkouContent {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    ChatComposerField(
                        model,
                        target,
                        modelControls = controls,
                        compactForIme = compact.value,
                    )
                }
            }
            // opens == true allows opening the sheet even when enabled == false (failed catalog).
            waitExists(hasTestTag("composer-model"))
            tag("composer-model").assertIsDisplayed().assertIsEnabled()

            compose.runOnIdle { controls.opens = false }
            tag("composer-model").assertIsNotEnabled()

            // In compact layout on narrow width, the model moves into the options sheet row.
            compose.runOnIdle { compact.value = true }
            tag("composer-model").assertIsNotDisplayed()
            tag("chat-options-button").assertIsEnabled().performClick()
            waitExists(hasTestTag("chat-options-model"))
            tag("chat-options-model").assertIsNotEnabled()
            text(str(UiR.string.chat_list_first_load_failed)).assertIsDisplayed()
        }
    }

    @Test
    fun attachmentPreviewsRenderThumbnailRouteLocalModalAndRestoreFocusAfterUploadedReturn() {
        val uploadedRef = ChatAttachmentReference("file-1", "photo.png", "image/png", 1024L)
        val uploadedAttachment = uploadedRef.restoredAttachment()
        val localDoc =
            DraftChatAttachment(
                key = "10000000-1000-4000-8000-000000000101",
                filename = "spec.md",
                contentType = "text/markdown",
                size = 64L,
                staged = true,
            )
        val openedUploaded = mutableListOf<ChatAttachmentReference>()
        val interactive = mutableStateOf(true)
        val showThumbnail = mutableStateOf(true)
        var focusManager: FocusManager? = null
        val withThumbnail =
            FakeComposerAttachmentPreviews(
                openUploaded = {
                    openedUploaded += it
                    focusManager?.clearFocus()
                    interactive.value = false
                },
                renderUploadedThumbnail = true,
                previewableLocalFile = { type, _ -> type == "text/markdown" },
            )
        val withoutThumbnail =
            FakeComposerAttachmentPreviews(
                hostDraftPreviewInRoute = true,
                openUploaded = { openedUploaded += it },
                renderUploadedThumbnail = false,
                previewableLocalFile = { type, _ -> type == "text/markdown" },
            )
        withDraftComposer(
            compose.activity,
            temporary.root,
            draft =
                EditableComposerDraft(
                    dirty = true,
                    text = "Check draft",
                    attachments = listOf(uploadedAttachment, localDoc),
                ),
        ) { model ->
            model.writeStagedText(localDoc.key, "# Spec")
            compose.runOnUiThread { model.open(target) }
            compose.setOkouContent {
                val currentFocusManager = LocalFocusManager.current
                SideEffect { focusManager = currentFocusManager }
                CompositionLocalProvider(LocalDestinationInteractive provides interactive.value) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                        ChatComposerField(
                            model,
                            target,
                            attachmentPreviews =
                                if (showThumbnail.value) withThumbnail else withoutThumbnail,
                        )
                    }
                }
            }
            val thumbnailTag = "fake-uploaded-thumbnail-file-1"
            waitMainIdle {
                compose
                    .onAllNodesWithTag(thumbnailTag, useUnmergedTree = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.runOnIdle { showThumbnail.value = false }
            unmergedTag(thumbnailTag).assertDoesNotExist()
            compose.runOnIdle { showThumbnail.value = true }
            waitMainIdle {
                compose
                    .onAllNodesWithTag(thumbnailTag, useUnmergedTree = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }

            // Local previewable file routes to host ModalPreview without exposing preview kind.
            desc("spec.md").performClick()
            waitExists(hasTestTag("fake-modal-preview"))
            val visit = checkNotNull(model.draftPreviewVisit)
            assertTrue(visit.inModal)
            val fileTarget = visit.target as ChatDraftPreviewTarget.File
            assertEquals(localDoc.key, fileTarget.key)
            assertEquals("spec.md", fileTarget.filename)
            assertEquals("text/markdown", fileTarget.contentType)
            tag("fake-modal-preview-close").performClick()
            waitMainIdle { model.draftPreviewVisit == null }

            // Route-hosted previews publish a non-modal visit without rendering ModalPreview.
            compose.runOnIdle { showThumbnail.value = false }
            desc("spec.md").performClick()
            waitMainIdle { model.draftPreviewVisit != null }
            assertFalse(checkNotNull(model.draftPreviewVisit).inModal)
            tag("fake-modal-preview").assertDoesNotExist()
            compose.runOnIdle { model.closeDraftPreview(restoreFocus = false) }
            waitMainIdle { model.draftPreviewVisit == null }
            compose.runOnIdle { showThumbnail.value = true }

            // Opening an uploaded attachment captures and restores editor focus & selection.
            waitMainIdle { model.uiState.value.journal != null }
            val editor = tag("message_input")
            editor.performClick().performTextInputSelection(TextRange(2, 5))
            desc("photo.png").performClick()
            waitMainIdle { openedUploaded == listOf(uploadedRef) }
            editor.assertIsNotFocused()
            compose.runOnIdle { interactive.value = true }
            waitMainIdle {
                editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange] ==
                    TextRange(2, 5)
            }
            editor.assertIsFocused()
        }
    }

    @Test
    fun attachmentPreviewsRouteUnpreviewableAndOversizedFilesToUnsupportedSheet() {
        val binary =
            DraftChatAttachment(
                key = "10000000-1000-4000-8000-000000000201",
                filename = "archive.bin",
                contentType = "application/octet-stream",
                size = 16L,
                staged = true,
            )
        val oversized =
            DraftChatAttachment(
                key = "10000000-1000-4000-8000-000000000202",
                filename = "huge.bin",
                contentType = "application/octet-stream",
                size = 600_000_000L,
                staged = true,
                failure = AttachmentFailure.TooLarge,
            )
        val previews = FakeComposerAttachmentPreviews(previewableLocalFile = { _, _ -> false })
        withDraftComposer(
            compose.activity,
            temporary.root,
            draft = EditableComposerDraft(dirty = true, attachments = listOf(binary, oversized)),
        ) { model ->
            val binFile = model.writeStagedBytes(binary.key, byteArrayOf(1, 2, 3, 4))
            val hugeFile = model.writeStagedBytes(oversized.key, byteArrayOf(5, 6, 7, 8))
            compose.runOnUiThread { model.open(target) }
            compose.setOkouContent {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    ChatComposerField(model, target, attachmentPreviews = previews)
                }
            }
            waitExists(hasContentDescription("archive.bin"))
            desc("archive.bin").performClick()
            waitExists(hasTestTag("fake-unsupported-file-sheet"))
            assertEquals(LocalFileState.Ready(binFile), previews.unsupportedCalls.last().file)
            assertFalse(previews.unsupportedCalls.last().tooLarge)
            tag("fake-unsupported-file-close").performClick()
            tag("fake-unsupported-file-sheet").assertDoesNotExist()

            tag("chat-draft-attachments").performScrollToNode(hasContentDescription("huge.bin"))
            desc("huge.bin").performClick()
            waitExists(hasTestTag("fake-unsupported-file-sheet"))
            assertEquals(LocalFileState.Ready(hugeFile), previews.unsupportedCalls.last().file)
            assertTrue(previews.unsupportedCalls.last().tooLarge)
        }
    }

    @Test
    fun destinationPickerBlocksSameFrameSendPreservesTypedTextAndSendsNamedProject() {
        val firstInputs = mutableListOf<SendRequestVariant4>()
        val picker =
            FakeComposerDestinationPicker(
                projects = mapOf("proj-1" to "Roadmap"),
                newProjectName = "Q4 Launch",
            )
        withDraftComposer(
            compose.activity,
            temporary.root,
            wrapService = recordingFirstInputs(firstInputs),
        ) { model ->
            compose.runOnUiThread { model.open(target) }
            compose.setOkouContent {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    ChatComposerField(model, target, destinationPicker = picker)
                }
            }
            waitMainIdle { model.uiState.value.journal != null }
            val editor = tag("message_input")
            editor.performClick()
            editor.performTextInput("Draft message")
            editor.performTextInputSelection(TextRange(5))

            // Opening the destination picker flips isOpen synchronously and blocks same-frame Send.
            clickBeforeNextFrame(tag("composer_destination"), desc(str(UiR.string.composer_send)))
            waitExists(hasTestTag("fake-destination-overlay"))
            assertTrue(firstInputs.isEmpty())

            // Naming a project updates the draft destination without creating a project early.
            tag("fake-destination-name-new").performClick()
            tag("fake-destination-overlay").assertDoesNotExist()
            assertTrue(firstInputs.isEmpty())
            tag("composer_destination")
                .assertIsDisplayed()
                .assertContentDescriptionEquals("${str(R.string.composer_send_to)} Q4 Launch")
            editor.assertTextContains("Draft message")
            waitMainIdle {
                editor.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange] ==
                    TextRange(5, 5)
            }
            editor.assertIsFocused()

            desc(str(UiR.string.composer_send)).assertIsEnabled().performClick()
            waitMainIdle { firstInputs.size == 1 }
            val destination =
                firstInputs.single().destination as SendRequestVariant4DestinationVariant3
            assertEquals("Q4 Launch", destination.name)
            assertEquals("Draft message", firstInputs.single().prompt)
        }
    }

    @Test
    fun destinationPickerDismissesOnOverlayDismissToken() {
        val picker = FakeComposerDestinationPicker(projects = mapOf("proj-1" to "Roadmap"))
        val dismissToken = mutableIntStateOf(0)
        withDraftComposer(compose.activity, temporary.root) { model ->
            compose.runOnUiThread { model.open(target) }
            compose.setOkouContent {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    ChatComposerField(
                        model,
                        target,
                        destinationPicker = picker,
                        dismissOverlaysToken = dismissToken.intValue,
                    )
                }
            }
            waitMainIdle { model.uiState.value.journal != null }
            tag("composer_destination").performClick()
            waitExists(hasTestTag("fake-destination-overlay"))

            compose.runOnIdle { dismissToken.intValue = 1 }
            tag("fake-destination-overlay").assertDoesNotExist()
            assertFalse(picker.isOpen)
            assertTrue(picker.dismissCalls > 0)
        }
    }

    @Test
    fun conversationHostDrivesStopFollowupChangeModelAndSuspendsActiveEditorWhileCovered() {
        val host = FakeComposerConversationHost()
        val controls = FakeComposerModelControls(label = "GPT Test")
        val picker = FakeComposerDestinationPicker()
        withDraftComposer(compose.activity, temporary.root) { model ->
            compose.runOnUiThread { model.open(target) }
            compose.setOkouContent {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    ChatComposerField(
                        model,
                        target,
                        modelControls = controls,
                        destinationPicker = picker,
                        conversationHost = host,
                    )
                }
            }
            waitMainIdle {
                host.activeEditor?.invoke() === model && model.uiState.value.journal != null
            }

            compose.runOnIdle { host.canStop = true }
            desc(str(R.string.controls_stop)).assertIsDisplayed().assertIsEnabled().performClick()
            assertEquals(1, host.stopCalls)

            compose.runOnIdle { host.stopping = true }
            node(
                    hasContentDescription(str(R.string.controls_stop)) and
                        hasStateDescription(str(R.string.composer_stopping)),
                )
                .assertIsNotEnabled()

            compose.runOnIdle {
                host.canStop = false
                host.stopping = false
                host.followup = "Next step"
            }
            desc(str(R.string.composer_accept_followup)).assertIsDisplayed().assertIsEnabled()

            // changeModel opens the model page and suspends activeEditor while covered.
            compose.runOnIdle { checkNotNull(host.changeModel).invoke() }
            waitExists(hasTestTag("fake-model-page"))
            assertNull(host.activeEditor?.invoke())
            node(hasContentDescription(str(UiR.string.okou_back)) and inTag("model-picker"))
                .performClick()
            waitGone(hasTestTag("model-picker"))
            waitMainIdle { host.activeEditor?.invoke() === model }

            // Destination picker also suspends activeEditor while open and restores it on dismiss.
            tag("composer_destination").performClick()
            waitExists(hasTestTag("fake-destination-overlay"))
            assertNull(host.activeEditor?.invoke())
            tag("fake-destination-dismiss").performClick()
            waitMainIdle { host.activeEditor?.invoke() === model }
            assertSame(model, host.activeEditor?.invoke())
        }
    }

    @Test
    fun slashWorkflowsAndChromeProfilesWorkAtEditorBoundaryAlongsideModelAndDestination() {
        val workflow = ComposerWorkflowChoice(id = "wf-1", name = "deploy", displayName = "Deploy")
        val workflows =
            FakeWorkflowCatalog(
                ComposerWorkflowState(
                    snapshot = ComposerWorkflowCatalogSnapshot(workflows = listOf(workflow)),
                ),
            )
        val chrome = FakeChromeProfiles(initialEnabled = true)
        val mentions =
            ComposerMentions(
                directory = emptyComposerMentionDirectory(),
                loadComputers = null,
                loadArtifacts = null,
                invalidations = emptyFlow(),
                authorized = { true },
                sessionFailure = { throw it },
                chromeProfiles = chrome,
            )
        val computer = ComposerMentionTarget.Computer(MentionDeviceId, "Mac")
        val initialDraft =
            EditableComposerDraft(
                text = "@Mac ",
                dirty = true,
                mentions = listOf(ComposerInlineMention(0, 4, computer)),
            )
        val controls = FakeComposerModelControls(label = "GPT Test")
        val picker = FakeComposerDestinationPicker(projects = mapOf("proj-1" to "Roadmap"))
        withDraftComposer(
            compose.activity,
            temporary.root,
            draft = initialDraft,
            mentionSource = mentions,
            workflowCatalog = workflows,
        ) { model ->
            compose.runOnUiThread { model.open(target) }
            compose.setOkouContent {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    ChatComposerField(
                        model,
                        target,
                        modelControls = controls,
                        destinationPicker = picker,
                    )
                }
            }
            waitMainIdle { model.uiState.value.mentions(target).size == 1 }

            // Slash workflow matching works via ComposerWorkflowCatalog alongside host controls.
            val editor = tag("message_input")
            editor.performClick().performTextInputSelection(TextRange(5))
            editor.performTextInput("/dep")
            waitExists(hasText("/deploy"))
            node(hasText("/deploy") and hasClickAction()).performClick()
            waitMainIdle {
                model.uiState.value.entry(target).text.contains("/deploy") &&
                    model.uiState.value.mentions(target).size == 1
            }

            // Chrome profile discovery enforces stale-result rejection and preserves edits.
            tag("chat-options-button").performClick()
            waitExists(hasTestTag("connector-sheet"))
            val chromeRow = hasText(str(R.string.composer_chrome_profiles)) and hasClickAction()
            waitExists(chromeRow)
            node(chromeRow).performScrollTo().performClick()
            waitMainIdle { chrome.observations.size == 1 }

            // Select profile while current, then reject Apply if read becomes stale.
            var readCurrent = true
            compose.runOnIdle {
                chrome.observations.single().value =
                    ComposerChromeProfileRead.Available(
                        profiles = listOf(workProfile, personalProfile),
                        isCurrent = { readCurrent },
                    )
            }
            waitExists(hasText("112233"))
            node(hasText("112233") and isToggleable()).assertIsOff().performClick()
            node(hasText("112233") and isToggleable()).assertIsOn()
            compose.runOnIdle { readCurrent = false }
            text(str(R.string.composer_chrome_apply)).performClick()
            compose.runOnIdle { assertTrue(model.savedChromeProfiles().isEmpty()) }

            // Current read applies selected profile cleanly.
            compose.runOnIdle { readCurrent = true }
            text(str(R.string.composer_chrome_apply)).performClick()
            waitMainIdle { model.savedChromeProfiles() == listOf(workProfile) }
            assertNotNull(model.uiState.value.entry(target))
        }
    }
}
