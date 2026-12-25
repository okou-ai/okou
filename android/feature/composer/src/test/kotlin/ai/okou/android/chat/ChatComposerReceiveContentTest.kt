package ai.okou.android.chat

import ai.okou.android.ActivityFileFixture
import ai.okou.android.AppFilesFixture
import ai.okou.android.CHAT_EVENT
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.assertDisplayedAndClick
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ComposerInlineMention as Mention
import ai.okou.android.chat.ComposerMentionTarget as MentionTarget
import ai.okou.android.feature.composer.R
import ai.okou.android.registerTestContentProvider
import ai.okou.android.setOkouContent
import ai.okou.android.state.JournalEditor
import ai.okou.android.testModel
import ai.okou.android.waitMainIdle
import ai.okou.android.withTestMain
import ai.okou.android.withViewModelStore
import android.content.ClipData
import android.content.ClipDescription
import android.net.Uri
import android.os.Looper
import android.view.DragEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import androidx.activity.ComponentActivity
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextRange
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class ChatComposerReceiveContentLockTest : ActivityFileFixture() {
    @Test
    fun lockedComposerLeavesDroppedRichContentUntouchedAndAddsNoAttachment() {
        val target = ComposerTarget()
        val uri =
            registerFile("com.external.ui.locked", "locked.pdf", "application/pdf", "pdfbytes")
        withComposer { model ->
            compose.setOkouContent {
                ChatComposerField(model = model, target = target, editAvailable = false)
            }
            val node = tag("message_input").assertIsNotEnabled().fetchSemanticsNode()
            compose.runOnIdle {
                assertFalse(dropPdf(compose.activity, node, ClipData.Item(uri)))
            }
            compose.runOnIdle {
                assertTrue(model.uiState.value.attachments(target).isEmpty())
                assertEquals("", model.uiState.value.entry(target).text)
            }
        }
    }

    @Test
    fun unlockingComposerReenablesReceiveContent() {
        val target = ComposerTarget()
        val uri = registerFile("com.external.ui.unlock", "unlocked.png", "image/png", "pngbytes")
        var editable by mutableStateOf(false)
        withComposer { model ->
            compose.setOkouContent {
                ChatComposerField(model = model, target = target, editAvailable = editable)
            }
            waitMainIdle(5_000) { model.uiState.value.journal != null }
            tag("message_input").assertIsNotEnabled()
            compose.runOnIdle { editable = true }
            tag("message_input").assertDisplayedAndClick()
            val editorInfo = EditorInfo()
            val connection = onIdle { focusedInputConnection(compose.activity, editorInfo) }
            assertTrue(EditorInfoCompat.getContentMimeTypes(editorInfo).isNotEmpty())
            assertTrue(compose.runOnIdle { connection.commitImage(uri) })
            waitMainIdle(5_000) {
                model.uiState.value.attachments(target).singleOrNull()?.reference != null
            }
            assertEquals("unlocked.png", model.uiState.value.attachments(target).single().filename)
        }
    }

    @Test
    fun takePhotoPendingEntrySkipsCameraUnavailableWhenLockedOrPickerMissing() {
        val target = ComposerTarget()
        val snackbar = SnackbarHostState()
        val handled = mutableListOf<String>()
        var editable by mutableStateOf(false)
        var picker by mutableStateOf<ChatAttachmentPicker?>(null)
        var pending by
            mutableStateOf<PendingComposerEntry?>(
                PendingComposerEntry("entry-locked", PendingComposerEntryKind.TakePhoto),
            )
        fun awaitIdle(condition: () -> Boolean) =
            waitIdle(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                condition()
            }
        withComposer { model ->
            compose.setOkouContent {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    ChatComposerField(
                        model = model,
                        target = target,
                        editAvailable = editable,
                        attachmentPicker = picker,
                        conversationSnackbar = snackbar,
                        pendingEntry = pending,
                        onPendingEntryHandled = { id ->
                            handled += id
                            if (pending?.id == id) pending = null
                        },
                    )
                    WorkspaceFeedbackHost(snackbar, Modifier, manageTimeout = false)
                }
            }
            // Locked composer (!editingEnabled) consumes the entry without showing
            // cameraUnavailable.
            awaitIdle { "entry-locked" in handled }
            compose.waitForIdle()
            assertNull(snackbar.currentSnackbarData)
            // Editable composer with no attachmentPicker matches PickPhotos/PickFiles fallback.
            compose.runOnIdle {
                editable = true
                pending =
                    PendingComposerEntry("entry-no-picker", PendingComposerEntryKind.TakePhoto)
            }
            awaitIdle { "entry-no-picker" in handled }
            compose.waitForIdle()
            assertNull(snackbar.currentSnackbarData)
            tag("message_input").assertIsFocused()
            // Editable composer whose picker reports no camera hardware shows cameraUnavailable.
            compose.runOnIdle {
                picker =
                    ChatAttachmentPicker(
                        isActive = { false },
                        canTakePhoto = false,
                        pick = { _, _, _, _ -> },
                        takePhoto = { _, _, _ -> },
                    )
                pending =
                    PendingComposerEntry("entry-no-camera", PendingComposerEntryKind.TakePhoto)
            }
            awaitIdle { "entry-no-camera" in handled }
            val unavailable =
                compose.activity.getString(R.string.chat_attachment_camera_unavailable)
            awaitIdle { snackbar.currentSnackbarData?.visuals?.message == unavailable }
            text(unavailable).assertIsDisplayed()
        }
    }

    @Test
    fun composerWithoutAttachmentCapabilityLeavesIncomingUriUntouched() {
        val target = ComposerTarget()
        val uri = Uri.parse("content://com.external.ui.noattach/file.png")
        shadowOf(compose.activity.contentResolver)
            .registerInputStream(uri, "pngbytes".byteInputStream())
        withComposer(withAttachments = false) { model ->
            compose.setOkouContent { ChatComposerField(model = model, target = target) }
            val input = tag("message_input").assertIsDisplayed()
            input.performClick()
            val editorInfo = EditorInfo()
            val connection = onIdle { focusedInputConnection(compose.activity, editorInfo) }
            assertTrue(EditorInfoCompat.getContentMimeTypes(editorInfo).isEmpty())
            assertFalse(compose.runOnIdle { connection.commitImage(uri) })
            val node = input.fetchSemanticsNode()
            compose.runOnIdle { assertFalse(dropPdf(compose.activity, node, ClipData.Item(uri))) }
            onIdle { assertTrue(model.uiState.value.attachments(target).isEmpty()) }
        }
    }

    @Test
    fun switchingTargetsInsideSharedEditorKeyAdoptsNewDraftCleanly() {
        val firstTarget = ComposerTarget()
        val secondTarget = ComposerTarget(threadId = "thread-2")
        var activeTarget by mutableStateOf(firstTarget)
        var mounted by mutableStateOf(true)
        withComposer { model ->
            compose.setOkouContent {
                if (mounted) {
                    ChatComposerField(model = model, target = activeTarget, editorKey = Unit)
                }
            }
            compose.waitUntil(5_000) { model.uiState.value.journal != null }
            val input = tag("message_input").assertIsDisplayed()
            input.performClick()
            val firstConnection = compose.runOnIdle { focusedInputConnection(compose.activity) }
            compose.runOnIdle {
                assertTrue(firstConnection.commitText("Draft A", 1))
                activeTarget = secondTarget
            }
            compose.waitUntil(5_000) {
                input.fetchSemanticsNode().config[SemanticsProperties.EditableText].text.isEmpty()
            }
            compose.runOnIdle {
                assertEquals("Draft A", model.uiState.value.entry(firstTarget).text)
                assertEquals("", model.uiState.value.entry(secondTarget).text)
            }
            input.performClick()
            val secondConnection = compose.runOnIdle { focusedInputConnection(compose.activity) }
            compose.runOnIdle {
                assertTrue(secondConnection.commitText("Draft B", 1))
                mounted = false
            }
            onIdle { assertEquals("Draft B", model.uiState.value.entry(secondTarget).text) }
        }
    }

    private fun withComposer(withAttachments: Boolean = true, test: (ChatComposerModel) -> Unit) {
        val store = ComposerJournalStore(compose.activity, temporary.newFolder())
        try {
            compose.withViewModelStore { owners ->
                val model = compose.runOnUiThread {
                    createComposerModel(owners, store, withAttachments)
                }
                test(model)
            }
        } finally {
            runBlocking { store.close() }
        }
    }

    private fun registerFile(
        authority: String,
        filename: String,
        mimeType: String,
        content: String,
    ): Uri =
        registerTestContentProvider(
            context = compose.activity,
            authority = authority,
            path = filename,
            displayName = filename,
            mimeType = mimeType,
            bytes = content.toByteArray(),
        )
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class ComposerTextControllerTest : AppFilesFixture() {
    private fun JournalEditor.applyInput(
        transform: InputTransformation,
        change: TextFieldBuffer.() -> Unit,
    ): Unit = state.edit {
        change()
        with(transform) { transformInput() }
    }

    @Test
    fun externalDraftReplacementBeforeSynchronizeDoesNotClobberRemoteMentions() {
        val target = ComposerTarget()
        val localMention = Mention(0, 6, MentionTarget.Chat("chat-local", "Local"))
        val remoteMention = Mention(0, 9, MentionTarget.Project("proj-1", "Research"))
        withOpenedComposer(target) { model ->
            model.edit(target, ComposerInlineContent("@Local hi", listOf(localMention)))
            val editor = JournalEditor(TextFieldState())
            editor.hydrate("@Local hi", null, TextRange(9))
            val controller = ComposerTextController(editor, model, target)
            val transform = controller.inputTransformationFor(branchShortWindow = false)

            editor.applyInput(transform) { append("!") }
            assertEquals(listOf(localMention), controller.liveMentions(listOf(localMention)))
            // Simulate external draft replacement arriving before synchronize() runs.
            model.edit(target, ComposerInlineContent("@Research remote", listOf(remoteMention)))
            editor.adoptExternal("@Research remote", TextRange(16))
            assertEquals(listOf(remoteMention), controller.liveMentions(listOf(remoteMention)))
            controller.synchronize()
            assertEquals("@Research remote", model.uiState.value.entry(target).text)
            assertEquals(listOf(remoteMention), model.uiState.value.mentions(target))
            // A subsequent user edit must base mentions on the externally adopted draft.
            editor.applyInput(transform) { append("!") }
            controller.synchronize()
            assertEquals("@Research remote!", model.uiState.value.entry(target).text)
            assertEquals(listOf(remoteMention), model.uiState.value.mentions(target))
        }
    }

    @Test
    fun editsToTheOldTextCannotOverwriteARefreshBeforeTheEditorAdoptsIt() {
        val target = ComposerTarget()
        val report = MentionTarget.Artifact(CHAT_EVENT, "Report")
        val remote = ComposerInlineContent("Report", listOf(Mention(0, 6, report)))
        withOpenedComposer(target) { model ->
            model.edit(target, "@re")
            val editor = JournalEditor(TextFieldState())
            editor.hydrate("@re", null, TextRange(3))
            val controller = ComposerTextController(editor, model, target)
            val transform = controller.inputTransformationFor(false)

            editor.applyInput(transform) { append("s") }
            model.edit(target, remote)
            controller.synchronize()
            assertEquals(remote, model.uiState.value.inlineContent(target))

            editor.applyInput(transform) { append("!") }
            controller.synchronize()
            assertEquals(remote, model.uiState.value.inlineContent(target))
            editor.adoptExternal(remote.text, TextRange(6))
            assertEquals(remote.text, editor.text)
        }
    }

    @Test
    fun pendingEditsKeepTheRefreshedSkillEvenWhenTheSameLabelOccursTwice() {
        val target = ComposerTarget()
        val label = "/plan"
        val text = label + label
        val skill = MentionTarget.WorkspaceSkill(CHAT_EVENT, "plan", "plan/SKILL.md", "personal")
        val refreshed = skill.copy(scope = "workspace")
        fun bound(second: MentionTarget) =
            ComposerInlineContent(text, listOf(Mention(0, 5, skill), Mention(5, 10, second)))
        withOpenedComposer(target) { model ->
            model.edit(target, bound(skill))
            val editor = JournalEditor(TextFieldState())
            editor.hydrate(text, null, TextRange(5))
            val controller = ComposerTextController(editor, model, target)
            val transform = controller.inputTransformationFor(false)

            editor.applyInput(transform) {
                replace(4, 5, "")
                selection = TextRange(4)
            }
            editor.applyInput(transform) { append("!") }
            model.edit(target, bound(refreshed))
            editor.adoptExternal(text, TextRange(10))
            controller.synchronize()
            val expected = ComposerInlineContent("$label!", listOf(Mention(0, 5, refreshed)))
            assertEquals(expected, model.uiState.value.inlineContent(target))
        }
    }

    @Test
    fun liveMentionsStayCurrentAcrossSynchronizeAndProgrammaticEditBeforeRecomposition() {
        val target = ComposerTarget()
        val topic = MentionTarget.Chat("chat-topic", "Topic")
        val initialMention = Mention(0, 6, topic)
        val shiftedMention = Mention(1, 7, topic)
        withOpenedComposer(target) { model ->
            model.edit(target, ComposerInlineContent("@Topic", listOf(initialMention)))
            val editor = JournalEditor(TextFieldState())
            editor.hydrate("@Topic", null, TextRange(6))
            val controller = ComposerTextController(editor, model, target)
            val transform = controller.inputTransformationFor(branchShortWindow = false)
            // Typing before an existing mention shifts it both before and after synchronize()
            // even while collectAsStateWithLifecycle() still holds stale pre-edit mentions.
            editor.applyInput(transform) {
                replace(0, 0, "a")
                selection = TextRange(1)
            }
            assertEquals(listOf(shiftedMention), controller.liveMentions(listOf(initialMention)))
            controller.synchronize()
            assertEquals(listOf(shiftedMention), controller.liveMentions(listOf(initialMention)))
            // Breaking a mention and retyping identical text must not revive stale mentions.
            editor.applyInput(transform) {
                replace(4, 4, "x")
                selection = TextRange(5)
            }
            controller.synchronize()
            assertEquals(emptyList<Mention>(), controller.liveMentions(listOf(initialMention)))

            editor.applyInput(transform) {
                replace(0, length, "@Topic")
                selection = TextRange(6)
            }
            controller.synchronize()
            assertEquals(emptyList<Mention>(), controller.liveMentions(listOf(initialMention)))
            // Programmatic mention insertion updates liveMentions immediately before
            // recomposition.
            controller.applyEdit(
                ComposerInlineContent(editor.text)
                    .insertMention(MentionToken(TextRange(0, 6), "Topic"), topic),
            )
            assertEquals("@Topic ", editor.text)
            assertEquals(TextRange(7), editor.selection)
            assertEquals(listOf(initialMention), controller.liveMentions(emptyList()))
        }
    }

    @Test
    fun selectingAndRetypingTheSameLabelChangesOnlyItsBinding() {
        val target = ComposerTarget()
        val text = "@Topic "
        val topic = MentionTarget.Chat("chat-topic", "Topic")
        withOpenedComposer(target) { model ->
            model.edit(target, text)
            val editor = JournalEditor(TextFieldState())
            editor.hydrate(text, null, TextRange(6))
            val controller = ComposerTextController(editor, model, target)
            val token = MentionToken(TextRange(0, 6), "Topic")
            controller.applyEdit(ComposerInlineContent(text).insertMention(token, topic))
            assertEquals(text, editor.text)
            assertEquals(TextRange(7), editor.selection)
            val bound = model.uiState.value.inlineContent(target)
            assertEquals(listOf(Mention(0, 6, topic)), bound.mentions)
            editor.select(TextRange(6, 0))
            controller.applyEdit(checkNotNull(controller.snapshot()).replaceSelection("@Topic"))
            assertEquals(text, editor.text)
            assertEquals(TextRange(6), editor.selection)
            assertEquals(ComposerInlineContent(text), model.uiState.value.inlineContent(target))
        }
    }

    private fun withOpenedComposer(target: ComposerTarget, test: (ChatComposerModel) -> Unit) =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store =
                ComposerJournalStore(
                    ApplicationProvider.getApplicationContext(),
                    temporary.newFolder(),
                    dispatcher,
                )
            val owners = ViewModelStore()
            withTestMain(dispatcher) {
                try {
                    val model = createComposerModel(owners, store, withAttachments = true)
                    model.open(target)
                    advanceUntilIdle()
                    assertNotNull(model.uiState.value.journal)
                    test(model)
                } finally {
                    try {
                        owners.clear()
                        runCurrent()
                    } finally {
                        withContext(NonCancellable) { store.close() }
                    }
                }
            }
        }
}

private fun createComposerModel(
    owners: ViewModelStore,
    store: ComposerJournalStore,
    withAttachments: Boolean,
): ChatComposerModel = owners.testModel {
    ChatComposerModel(
        FakeDraftComposerService(
            attachmentService =
                if (!withAttachments) null
                else
                    stubAttachmentService(
                        upload = { _, attachment ->
                            ChatAttachmentReference(
                                "id-${attachment.key}",
                                attachment.filename,
                                attachment.contentType,
                                attachment.size,
                            )
                        },
                        save = { _, _, _ -> },
                    ),
        ),
        store,
        WorkspaceIdentity("https://api.example/", "u", "s", "o"),
        { true },
        {},
        {},
    )
}

private fun findAndroidComposeView(root: View): View {
    if (root.javaClass.simpleName == "AndroidComposeView") return root
    if (root is ViewGroup) {
        for (index in 0 until root.childCount) {
            val found = runCatching { findAndroidComposeView(root.getChildAt(index)) }.getOrNull()
            if (found != null) return found
        }
    }
    error("AndroidComposeView not found")
}

private fun buildDragEvent(
    action: Int,
    x: Float,
    y: Float,
    description: ClipDescription?,
    clipData: ClipData?,
): DragEvent {
    val method =
        DragEvent::class
            .java
            .declaredMethods
            .filter { it.name == "obtain" && it.parameterCount >= 7 }
            .maxBy { it.parameterCount }
    method.isAccessible = true
    var intIndex = 0
    var floatIndex = 0
    val args =
        method.parameterTypes.map { type ->
            when (type) {
                Int::class.javaPrimitiveType -> if (intIndex++ == 0) action else 0
                Float::class.javaPrimitiveType ->
                    when (floatIndex++) {
                        0 -> x
                        1 -> y
                        else -> 0f
                    }
                Boolean::class.javaPrimitiveType -> false
                ClipDescription::class.java -> description
                ClipData::class.java -> clipData
                else -> null
            }
        }
    return method.invoke(null, *args.toTypedArray()) as DragEvent
}

private fun focusedInputConnection(
    activity: ComponentActivity,
    editorInfo: EditorInfo = EditorInfo(),
): InputConnection =
    checkNotNull(
        checkNotNull(activity.window.decorView.findFocus()).onCreateInputConnection(editorInfo),
    )

private fun InputConnection.commitImage(uri: Uri, label: String = "img", flags: Int = 0): Boolean =
    commitContent(
        InputContentInfo(uri, ClipDescription(label, arrayOf("image/png")), null),
        flags,
        null,
    )

private fun dropPdf(
    activity: ComponentActivity,
    node: SemanticsNode,
    item: ClipData.Item,
): Boolean {
    val center =
        node.layoutInfo.coordinates.localToWindow(
            Offset(node.size.width / 2f, node.size.height / 2f),
        )
    val description = ClipDescription("drop", arrayOf("application/pdf"))
    val composeView = findAndroidComposeView(activity.window.decorView)
    return dispatchDrop(composeView, center, description, ClipData(description, item))
}

private fun dispatchDrop(
    composeView: View,
    center: Offset,
    description: ClipDescription,
    clip: ClipData,
): Boolean {
    fun send(action: Int, data: ClipData? = null) =
        composeView.dispatchDragEvent(buildDragEvent(action, center.x, center.y, description, data))
    send(DragEvent.ACTION_DRAG_STARTED)
    send(DragEvent.ACTION_DRAG_ENTERED)
    send(DragEvent.ACTION_DRAG_LOCATION)
    return send(DragEvent.ACTION_DROP, clip).also { send(DragEvent.ACTION_DRAG_ENDED) }
}
