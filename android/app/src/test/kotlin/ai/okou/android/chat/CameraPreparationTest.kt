package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.feature.composer.R
import android.app.Activity
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Looper
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.core.app.ActivityOptionsCompat
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
internal class CameraPreparationTest : ActivityFileFixture() {
    private val target = ComposerTarget()
    private val add
        get() = tag("chat-options-button")

    private val camera
        get() = tag("chat-options-camera")

    private val editor
        get() = tag("message_input")

    private val captures
        get() = cameraCapturesRoot(draftContext.cacheDir).listFiles().orEmpty()

    private val providerEntered = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private var clear by mutableStateOf(false)
    private var visible = true
    private var entry by mutableStateOf<PendingComposerEntry?>(null)
    @Volatile private var holdProvider = false
    @Volatile private var cacheOverride: File? = null

    private val registry =
        object : ActivityResultRegistry(), ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry
                get() = this

            val launches = mutableListOf<Pair<Int, Uri>>()
            var denied = false

            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                check(Looper.myLooper() == Looper.getMainLooper())
                check(input is Uri)
                if (denied) throw SecurityException("Camera access denied")
                launches += requestCode to input
            }
        }

    private fun withCamera(sendAvailable: Boolean = true, block: (ChatComposerModel) -> Unit) =
        withDraftComposer { model ->
            val activity = compose.activity
            shadowOf(activity.packageManager)
                .setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, true)
            val storage =
                object : ContextWrapper(activity) {
                    override fun getCacheDir(): File {
                        check(Looper.myLooper() != Looper.getMainLooper())
                        return cacheOverride ?: super.getCacheDir()
                    }

                    // Hold the authority lookup with a real file already on disk.
                    override fun getPackageName(): String {
                        if (holdProvider && Looper.myLooper() != Looper.getMainLooper()) {
                            providerEntered.countDown()
                            check(release.await(10, TimeUnit.SECONDS))
                        }
                        return super.getPackageName()
                    }
                }
            compose.runOnUiThread { model.open(target) }
            compose.setOkouContent {
                CompositionLocalProvider(
                    LocalActivityResultRegistryOwner provides registry,
                    LocalContext provides storage,
                ) {
                    val capture = rememberChatCameraCapture(model.workspaceStorageKey, model, clear)
                    CompositionLocalProvider(LocalContext provides activity) {
                        val picker = rememberChatAttachmentPicker(model, capture)
                        val snackbar = remember { SnackbarHostState() }
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                            SnackbarHost(snackbar, Modifier.align(Alignment.TopCenter))
                            ChatComposerField(
                                model,
                                target,
                                attachmentPicker = picker,
                                sendAvailable = sendAvailable,
                                isCurrentDestination = { visible && !picker.active },
                                conversationSnackbar = snackbar,
                                pendingEntry = entry,
                                onPendingEntryHandled = { entry = null },
                            )
                        }
                    }
                }
            }
            try {
                waitMainIdle { model.uiState.value.journal != null }
                block(model)
            } finally {
                release.countDown()
            }
        }

    @Test
    fun backReleasesThePickerBeforeSlowStorageFinishesAndKeepsTheNextRequest() =
        withCamera { model ->
            editor.performClick().performTextInput("Keep draft")
            editor.performTextInputSelection(TextRange(4))
            val bounds = add.bounds()
            holdProvider = true
            add.performClick()
            clickBeforeNextFrame(camera, camera, tag("chat-options-files"))
            waitMainIdle { providerEntered.count == 0L }
            val abandoned = captures.single()
            assertEquals(bounds, add.assertIsNotEnabled().bounds())
            add.assertContentDescriptionEquals(
                draftContext.getString(R.string.chat_attachment_camera),
            )
            assertTrue(registry.launches.isEmpty())
            desc(draftContext.getString(ai.okou.android.core.ui.R.string.composer_send))
                .assertIsNotEnabled()
            compose.pressSystemBack()
            add.assertIsEnabled()
            editor.assertIsFocused().assertTextContains("Keep draft")
            assertEquals(TextRange(4), editor.selectionRange())

            holdProvider = false
            onIdle { entry = PendingComposerEntry("retry", PendingComposerEntryKind.TakePhoto) }
            waitMainIdle { registry.launches.isNotEmpty() }
            release.countDown()
            waitMainIdle { !abandoned.exists() }
            assertEquals(1, captures.size)
            val request = registry.launches.single().first
            onIdle { assertTrue(registry.dispatchResult(request, Activity.RESULT_CANCELED, null)) }
            waitMainIdle { captures.isEmpty() }
            assertTrue(model.uiState.value.attachments(target).isEmpty())
            editor.assertTextContains("Keep draft")
            add.assertIsEnabled()
        }

    @Test
    fun changingProjectAndReturningDoesNotReplayTheCameraInTheSharedDraft() = withCamera { model ->
        holdProvider = true
        clickThrough(add, camera)
        waitMainIdle { providerEntered.count == 0L }
        onIdle { model.selectDestination(target, DraftSendDestination(projectId = "project")) }
        add.assertIsEnabled()
        onIdle { model.selectDestination(target, DraftSendDestination()) }
        add.assertIsEnabled()
        release.countDown()
        waitMainIdle { captures.isEmpty() }
        assertTrue(registry.launches.isEmpty())
        text(draftContext.getString(R.string.chat_attachment_camera_unavailable))
            .assertDoesNotExist()
    }

    @Test
    fun regainingAccessWhileTheProviderIsBlockedDoesNotReviveTheTap() = withCamera {
        holdProvider = true
        clickThrough(add, camera)
        waitMainIdle { providerEntered.count == 0L }
        onIdle { clear = true }
        add.assertIsEnabled()
        onIdle { clear = false }
        add.assertIsEnabled()
        release.countDown()
        waitMainIdle { captures.isEmpty() }
        assertTrue(registry.launches.isEmpty())
    }

    @Test
    fun leavingBeforeTheNextCompositionSuppressesHandoff() = withCamera {
        holdProvider = true
        clickThrough(add, camera)
        waitMainIdle { providerEntered.count == 0L }
        onIdle { visible = false }
        release.countDown()
        waitMainIdle { captures.isEmpty() }
        assertTrue(registry.launches.isEmpty())
        add.assertIsEnabled()
    }

    @Test
    fun anEditableDraftCanTakeAPhotoWhileSendIsUnavailable() =
        withCamera(sendAvailable = false) {
            editor.performClick().performTextInput("Keep draft")
            clickThrough(add, camera)
            waitMainIdle { registry.launches.isNotEmpty() }
            val request = registry.launches.single().first
            onIdle { assertTrue(registry.dispatchResult(request, Activity.RESULT_CANCELED, null)) }
            waitMainIdle { captures.isEmpty() }
            editor.assertTextContains("Keep draft")
            add.assertIsEnabled()
            desc(draftContext.getString(ai.okou.android.core.ui.R.string.composer_send))
                .assertIsNotEnabled()
        }

    @Test
    fun failedFileCreationLeavesTheDraftUsable() = withCamera {
        cacheOverride = temporary.newFile()
        assertUnavailable()
    }

    @Test
    fun deniedCameraLaunchRemovesTheFileAndRestoresTheDraft() = withCamera {
        registry.denied = true
        assertUnavailable()
    }

    private fun assertUnavailable() {
        editor.performClick().performTextInput("Keep draft")
        clickThrough(add, camera)
        waitMainText(draftContext.getString(R.string.chat_attachment_camera_unavailable))
        waitMainIdle { captures.isEmpty() }
        editor.assertIsFocused().assertTextContains("Keep draft")
        add.assertIsEnabled()
        assertTrue(registry.launches.isEmpty())
    }

    @Test
    fun lateCancellationFromAnAbandonedWorkspaceCannotConsumeANewerPhoto() = withCamera { model ->
        editor.performClick().performTextInput("Keep draft")
        clickThrough(add, camera)
        waitMainIdle { registry.launches.size == 1 }
        val old = registry.launches.single().first
        val abandoned = captures.single()
        onIdle { clear = true }
        waitMainNode(hasTestTag("message_input") and isFocused())
        waitMainIdle("Discard the abandoned capture") { !abandoned.exists() }
        assertTrue(captures.isEmpty())
        onIdle { clear = false }
        clickThrough(add, camera)
        waitMainIdle { registry.launches.size == 2 }
        val (current, uri) = registry.launches.last()
        assertNotEquals(old, current)
        val filename = checkNotNull(uri.lastPathSegment)
        checkNotNull(draftContext.contentResolver.openOutputStream(uri)).use {
            it.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))
        }
        assertTrue(captures.single().resolve(filename).length() > 0)
        onIdle {
            registry.dispatchResult(old, Activity.RESULT_CANCELED, null)
            assertTrue(registry.dispatchResult(current, Activity.RESULT_OK, null))
        }
        waitMainNode(hasContentDescription(filename))
        desc(filename).assertIsDisplayed()
        waitMainIdle("Clean the accepted photo after staging") { captures.isEmpty() }
        assertEquals(filename, model.uiState.value.attachments(target).single().filename)
    }
}
