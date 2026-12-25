package ai.okou.android.state

import ai.okou.android.ActivityFileFixture
import ai.okou.android.OkouTheme
import ai.okou.android.TestImeController
import ai.okou.android.chat.ComposerInlineContent
import ai.okou.android.chat.DraftInput
import ai.okou.android.chat.FollowUpDraft
import ai.okou.android.chat.insertConversationFollowup
import ai.okou.android.selectionRange
import ai.okou.android.verifySavedState
import android.os.Parcel
import android.view.inputmethod.InputConnection
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.TextRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
internal class ComposerSavedStateTest : ActivityFileFixture() {
    private inner class ParcelHarness<T : Any>(
        private val restoration: StateRestorationTester,
        private val read: () -> T,
    ) {
        fun mutate(block: (T) -> Unit) = compose.runOnIdle { block(read()) }

        fun restore(verify: (T) -> Unit) {
            restoration.emulateSavedInstanceStateRestore()
            compose.runOnIdle { verify(read()) }
        }
    }

    private fun <T : Any> withParcel(
        rememberState: @Composable () -> T,
        block: ParcelHarness<T>.() -> Unit,
    ) {
        val restoration = StateRestorationTester(compose)
        lateinit var holder: T
        restoration.setContent {
            ThroughParcel {
                val current = rememberState()
                SideEffect { holder = current }
            }
        }
        ParcelHarness(restoration) { holder }.block()
    }

    private fun boundDraft(): Pair<FollowUpDraft, DraftInput> {
        val followUp = FollowUpDraft("new:project")
        return followUp to DraftInput("new:", "new:project").apply { bind(null, followUp) }
    }

    @Test
    fun restoredSelectionWaitsForTheJournalBody() {
        val restoration = StateRestorationTester(compose)
        var text by mutableStateOf<String?>("Journal-owned draft")
        restoration.setContent {
            DisposableEffect(Unit) { onDispose { text = null } }
            val editing = rememberJournalEditor(text, "thread")
            OkouTheme(false) {
                OutlinedTextField(
                    state = editing.state,
                    enabled = text != null,
                    modifier = Modifier.testTag("journal_editor"),
                )
            }
        }
        val field = tag("journal_editor")
        field.performTextInputSelection(TextRange(7))
        restoration.emulateSavedInstanceStateRestore()
        field.assertIsNotEnabled()
        onIdle { text = "Journal-owned draft" }
        field.assertTextContains("Journal-owned draft")
        assertEquals(TextRange(7), field.selectionRange())
    }

    @Test
    fun aPendingComposingRegionDoesNotReplaceTheInsertedSuggestion() {
        pendingImeUpdate { it.setComposingRegion(10, 15) }
    }

    @Test
    fun aPendingSelectionDoesNotReplaceTheInsertedSuggestion() {
        pendingImeUpdate { it.setSelection(10, 15) }
    }

    @Test
    fun nativeEditsAndDeletionBeforeACompositionRemainObservable() {
        val original = "Keep this draft"
        val editor = JournalEditor(TextFieldState(original))
        editor.recordCommittedText(original)
        editor.state.edit { append("a") }
        assertEquals(original + "a", editor.text)
        editor.recordCommittedText(editor.text)
        editor.state.edit { replace(original.length, length, "") }
        assertEquals(original, editor.text)
        editor.recordCommittedText(editor.text)
        editor.select(TextRange(10, 15))
        editor.adoptExternal(original, TextRange(original.length))
        assertEquals(original, editor.text)
        assertEquals(TextRange(10, 15), editor.selection)
    }

    @Test
    fun externalResultsFollowTheLiveDraftWhenConfirmationComesAfterRecreation() {
        lateinit var selection: MutableState<AttachmentPickerSelection?>
        lateinit var camera: MutableState<PendingCameraCapture?>
        fun attach() {
            compose.activityRule.scenario.onActivity { activity ->
                activity.setContent {
                    val p = rememberAttachmentPickerSelection()
                    val c = rememberPendingCameraCapture()
                    SideEffect {
                        selection = p
                        camera = c
                    }
                }
            }
        }
        val (followUp, draft) = boundDraft()
        attach()
        compose.runOnIdle {
            selection.value = AttachmentPickerSelection(draft, "replace")
            camera.value = PendingCameraCapture("workspace", draft, "photo", "image.jpg")
        }
        val previous = selection
        compose.activityRule.scenario.recreate()
        attach()
        compose.runOnIdle {
            assertNotSame(previous, selection)
            followUp.moveTo("created")
            assertEquals("thread:created", selection.value?.draft?.key)
            assertEquals("replace", selection.value?.replacing)
            assertEquals("thread:created", camera.value?.draft?.key)
            assertEquals("photo", camera.value?.captureId)
        }
    }

    @Test
    fun externalResultsRestoreFromSavedKeysWithoutALiveComposer() {
        val (followUp, draft) = boundDraft()
        withParcel({ rememberAttachmentPickerSelection() to rememberPendingCameraCapture() }) {
            mutate { (selection, camera) ->
                selection.value = AttachmentPickerSelection(draft, null)
                camera.value = PendingCameraCapture("workspace", draft, "photo", "image.jpg", true)
                followUp.moveTo("created")
            }
            restore { (selection, camera) ->
                val file = checkNotNull(selection.value)
                val photo = checkNotNull(camera.value)
                for ((label, restored) in listOf("file" to file.draft, "photo" to photo.draft)) {
                    assertNotSame(label, draft, restored)
                    assertEquals(label, "thread:created", restored.key)
                    assertEquals(label, "new:project", restored.source)
                }
                assertNull(file.replacing)
                assertTrue(photo.captured)
            }
        }
    }

    @Test
    fun composerOptionsPresentationAndDismissedKeysRoundTripThroughParcel() {
        withParcel({ rememberComposerOptions("new:") to rememberDismissedComposerOptions() }) {
            mutate { (options, dismissed) ->
                options.value =
                    ComposerOptionsPresentation(
                        page = ComposerOptionsPage.TemplateSettings,
                        restoreEditor = true,
                        restoreKeyboard = true,
                        direct = true,
                        blockId = "block-1",
                        presentationId = "pres-1",
                        pptx = true,
                        theme = "editorial",
                    )
                dismissed.value = (1..(SavedStatePolicy.CONVERSATION_STATES + 4)).map { "key-$it" }
                verifySavedState(compose.activity)
            }
            restore { (options, dismissed) ->
                assertEquals(
                    ComposerOptionsPresentation(
                        page = ComposerOptionsPage.TemplateSettings,
                        restoreEditor = true,
                        restoreKeyboard = true,
                        direct = true,
                        blockId = "block-1",
                        presentationId = "pres-1",
                        pptx = true,
                        theme = "editorial",
                    ),
                    options.value,
                )
                assertEquals(SavedStatePolicy.CONVERSATION_STATES, dismissed.value.size)
                assertEquals("key-5", dismissed.value.first())
                assertEquals(
                    "key-${SavedStatePolicy.CONVERSATION_STATES + 4}",
                    dismissed.value.last(),
                )
            }
        }
    }

    @Test
    fun uploadedAttachmentReturnRoundTripsThroughParcel() {
        withParcel({ rememberUploadedAttachmentReturn("new:") }) {
            mutate { state ->
                state.value =
                    UploadedAttachmentReturn(TextRange(2, 5), focused = true, keyboard = false)
                verifySavedState(compose.activity)
            }
            restore { state ->
                assertEquals(
                    UploadedAttachmentReturn(TextRange(2, 5), focused = true, keyboard = false),
                    state.value,
                )
            }
        }
    }

    private fun pendingImeUpdate(update: (InputConnection) -> Boolean) {
        val original = "Keep this draft"
        val expected = "$original\nReview the release."
        var journal by mutableStateOf(original)
        val ime = TestImeController()
        compose.setContent {
            val editor = rememberJournalEditor(journal, "thread")
            LaunchedEffect(editor.state) {
                snapshotFlow { editor.text }
                    .collect { current ->
                        if (current != journal) {
                            editor.recordCommittedText(current)
                            journal = current
                        }
                    }
            }
            OkouTheme(false) {
                InterceptPlatformTextInput(ime.interceptor) {
                    Column {
                        BasicTextField(state = editor.state, modifier = Modifier.testTag("draft"))
                        Button(
                            onClick = {
                                val inserted =
                                    ComposerInlineContent(editor.text)
                                        .insertConversationFollowup("Review the release.")
                                editor.replace(inserted.content.text, inserted.selection)
                                journal = inserted.content.text
                            },
                        ) {
                            Text("Use suggestion")
                        }
                    }
                }
            }
        }
        val draft = tag("draft")
        draft.performClick()
        draft.assertTextEquals(original).assertIsFocused()
        val insert =
            checkNotNull(
                text("Use suggestion").fetchSemanticsNode().config[SemanticsActions.OnClick].action,
            )
        onIdle {
            val input = checkNotNull(ime.connection)
            assertTrue(input.beginBatchEdit())
            try {
                assertTrue(update(input))
                assertTrue(insert())
            } finally {
                input.endBatchEdit()
            }
        }
        draft.assertTextEquals(expected).assertIsFocused()
        onIdle { assertEquals(expected, journal) }
    }

    @Composable
    private fun ThroughParcel(content: @Composable () -> Unit) {
        val parent = checkNotNull(LocalSaveableStateRegistry.current)
        val registry =
            remember(parent) {
                object : SaveableStateRegistry by parent {
                    override fun registerProvider(key: String, valueProvider: () -> Any?) =
                        parent.registerProvider(key) { parcelRoundTrip(valueProvider()) }
                }
            }
        CompositionLocalProvider(LocalSaveableStateRegistry provides registry, content = content)
    }

    private fun parcelRoundTrip(value: Any?): Any? {
        val parcel = Parcel.obtain()
        return try {
            parcel.writeValue(value)
            parcel.setDataPosition(0)
            parcel.readValue(javaClass.classLoader)
        } finally {
            parcel.recycle()
        }
    }
}
