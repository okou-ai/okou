package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.auth.ReadyWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.foryou.R as ForYouR
import android.content.*
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import android.view.KeyEvent
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    private fun NativeCaseScope.picture(): Uri {
        val values =
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "Notes.png")
                put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        val resolver = app.contentResolver
        val uri =
            checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        onCleanup { resolver.delete(uri, null, null) }
        val image = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.BLUE)
        checkNotNull(resolver.openOutputStream(uri)).use {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        image.recycle()
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        check(resolver.getType(uri) == "image/png")
        return uri
    }

    @Test
    fun outsideTap() =
        runNativeCase("direction-error.png", "direction-error.xml") {
            preserveAppState()
            val feed = autoClose(ForYouApiFixture())
            val fixture = feed.composer
            val previous = fixture.chats.commandResponse
            fixture.chats.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/preferences/morning-brief",
                    "/api/preferences/proactive-suggestions" ->
                        """{"enabled":false,"status":"paused","unavailableReason":null}"""
                            .toJsonResponse()
                    "/api/feed/sources" ->
                        """{"suggestions":false,"whatsNew":true,"offers":true,"systemUpdates":true}"""
                            .toJsonResponse()
                    else -> previous(request)
                }
            }
            val service =
                object : ChatComposerService by fixture.service {
                    override val attachmentService =
                        stubAttachmentService(
                            upload = { file, item ->
                                ChatAttachmentReference(
                                    item.key,
                                    item.filename,
                                    item.contentType,
                                    file.length(),
                                    "/artifacts/${item.key.replace("-", "")}.png",
                                )
                            },
                            save = { _, _, _ -> },
                        )
                }
            val held = AtomicBoolean()
            val release = CountDownLatch(1)
            val dispatcher =
                object : CoroutineDispatcher() {
                    override fun dispatch(context: CoroutineContext, block: Runnable) {
                        Dispatchers.IO.dispatch(context) {
                            if (held.get()) release.await(45, TimeUnit.SECONDS)
                            block.run()
                        }
                    }
                }
            val journal = ComposerJournalStore(app, tempCacheDir("direction-"), dispatcher)
            onCleanup { runBlocking { journal.close() } }
            replace(app::chatService, fixture.workspace)
            replace(app::composerService, service)
            replace(app::workflows, fixture.workspace.workflowService)
            replace(
                app::proactivePreferencesService,
                fixture.workspace.settings.proactivePreferences,
            )
            replace(app::forYouService, feed.service)
            replace(app::journalStore, journal)
            preserveAuth().state.value = testAuthenticationState()
            val file = picture()
            val scenario = launchMainAndTrackReadyJobs(readyJobs = ::composerJobs)
            lateinit var ready: ReadyWorkspace
            scenario.onActivity {
                ready =
                    checkNotNull(
                        ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready,
                    )
            }
            val direction = checkNotNull(ready.forYou)
            val model = ready.composer
            val target = ComposerTarget(suggestionId = FIRST_SUGGESTION)
            text(UiR.string.for_you).click()
            text(FIRST_SUGGESTION_TITLE)
            text(ForYouR.string.for_you_note).click()
            editor(enabled = true, requireFocus = true)
            awaitIme(scenario, true)
            fun verify(pending: Boolean) {
                val state = model.uiState.value
                check(state.entry(target).text.isEmpty())
                check(state.isReadingAttachments(target) == pending)
                if (pending) check(state.attachments(target).isEmpty())
                else check(state.attachments(target).single().reference != null)
                check(!state.canSend(target))
                check(direction.state.value.direction?.cardId == FIRST_SUGGESTION)
            }
            fun tapOutside(pending: Boolean, name: String) {
                device.waitForStableInActiveWindow(stableTimeoutMs = 450).screenshot?.recycle()
                editor(enabled = true, requireFocus = true)
                awaitIme(scenario, true)
                verify(pending)
                val title = text(FIRST_SUGGESTION_TITLE).visibleBounds
                val y = title.top - (app.resources.displayMetrics.density * 32).toInt()
                check(y > 0 && device.click(title.left, y))
                awaitIme(scenario, false)
                device.waitForStableInActiveWindow(stableTimeoutMs = 450).screenshot?.recycle()
                check(!editor(enabled = true).isFocused)
                verify(pending)
                Log.i(
                    "Direction",
                    "Reading=$pending, editor open, empty note, IME hidden, Send disabled",
                )
                ScreenCapture.takeScreenshot(name)
            }
            val clipboard = checkNotNull(app.getSystemService(ClipboardManager::class.java))
            val clip = ClipData("Notes", arrayOf("image/png"), ClipData.Item(file))
            onCleanup { clipboard.clearPrimaryClip() }
            try {
                instrumentation.runOnMainSync { clipboard.setPrimaryClip(clip) }
                held.set(true)
                check(device.pressKeyCode(KeyEvent.KEYCODE_V, KeyEvent.META_CTRL_ON))
                runBlocking {
                    withTimeout(8_000) { model.uiState.first { it.isReadingAttachments(target) } }
                }
                tapOutside(true, "reading.png")
            } finally {
                held.set(false)
                release.countDown()
            }
            runBlocking {
                withTimeout(12_000) {
                    model.uiState.first { it.attachments(target).singleOrNull()?.reference != null }
                }
            }
            editor(enabled = true).click()
            tapOutside(false, "ready.png")
        }
}
