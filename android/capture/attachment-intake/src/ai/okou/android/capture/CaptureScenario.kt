package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.*
import ai.okou.android.feature.chatlist.R as ChatListR
import ai.okou.android.feature.composer.R as ComposerR
import android.content.*
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.util.Log
import android.view.*
import android.widget.FrameLayout
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.*
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    private fun NativeCaseScope.picture(n: Int): Uri {
        val values =
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "Intake$n.png")
                put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        val resolver = app.contentResolver
        val uri =
            checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        onCleanup { resolver.delete(uri, null, null) }
        val image = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
        image.eraseColor(if (n == 1) Color.BLUE else Color.GREEN)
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
    fun measure() =
        runNativeCase("intake-error.png", "intake-error.xml") {
            preserveAppState()
            val fixture = autoClose(ComposerApiFixture())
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
                            save = { _, text, attachments ->
                                fixture.drafts["/api/chat-drafts/composer"] =
                                    plainDraftDocument(text, attachments)
                            },
                        )
                }
            replace(app::chatService, fixture.workspace)
            replace(app::composerService, service)
            replace(app::journalStore, createJournal("intake-"))
            preserveAuth().state.value = testAuthenticationState()
            IntakeProbe.app = app
            val first = picture(1)
            val second = picture(2)
            val clip = ClipData("intake", arrayOf("image/png"), ClipData.Item(first))
            val scenario = launchMainAndTrackReadyJobs(readyJobs = ::composerJobs)
            text(ChatListR.string.chat_new_message).click()
            editor(enabled = true).click()
            awaitIme(scenario, true)
            lateinit var activity: MainActivity
            lateinit var model: ChatComposerModel
            scenario.onActivity {
                activity = it
                // Share forwarding changes MainActivity's intent. ActivityScenario only tracks
                // lifecycle events that still match its original launcher intent during close.
                val launchIntent = it.intent
                onCleanup { instrumentation.runOnMainSync { activity.intent = launchIntent } }
                model =
                    checkNotNull(
                            ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready,
                        )
                        .composer
            }
            val target = ComposerTarget()
            val clipboard = checkNotNull(activity.getSystemService(ClipboardManager::class.java))
            val main = Handler(Looper.getMainLooper())
            fun ui(action: () -> Unit) = instrumentation.runOnMainSync { action() }
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            IntakeProbe.onMime = {
                check(Looper.myLooper() != Looper.getMainLooper())
                entered.countDown()
                check(release.await(40, TimeUnit.SECONDS))
            }
            try {
                ui { check(focusedInputConnection(activity).commitImage(first)) }
                check(entered.await(8, TimeUnit.SECONDS))
                check(model.uiState.value.attachments(target).isEmpty())
                check(model.uiState.value.entry(target).text.isEmpty())
                desc(ComposerR.string.chat_options_open).click()
                text(ComposerR.string.chat_options_clear_draft)
                device.waitForStableInActiveWindow(stableTimeoutMs = 450).screenshot?.recycle()
                ScreenCapture.takeScreenshot("clear.png")
                text(ComposerR.string.chat_options_clear_draft).click()
                check(device.waitGone(app.pkgText(ComposerR.string.chat_options_clear_draft)))
                editor(enabled = true).click()
                awaitIme(scenario, true)
                ui {
                    clipboard.setPrimaryClip(clip)
                    check(focusedInputConnection(activity).commitText("123", 1))
                }
                onCleanup { clipboard.clearPrimaryClip() }
                runBlocking {
                    withTimeout(5_000) {
                        model.uiState.first { it.entry(target).text == "123" && it.canSend(target) }
                    }
                }
                Log.i(
                    "IntakeMeasure",
                    "Cleared uncaptioned image and enabled Send before MIME returned",
                )
            } finally {
                IntakeProbe.onMime = null
                release.countDown()
            }
            check(IntakeProbe.cancelledReadDone.await(8, TimeUnit.SECONDS))
            check(IntakeProbe.queries.get() == 0)
            Log.i("IntakeMeasure", "Cancelled MIME returned without a provider query")
            editor(enabled = true, requireFocus = true, expectedText = "123")
            fun waitForFiles(size: Int) = runBlocking {
                withTimeout(8_000) {
                    model.uiState.first { s ->
                        val files = s.attachments(target)
                        files.size == size &&
                            files.all { it.reference != null || it.failure != null }
                    }
                }
            }
            fun clearFiles() {
                IntakeProbe.afterInput = null
                IntakeProbe.label = ""
                IntakeProbe.mode = ""
                ui {
                    model.uiState.value.attachments(target).forEach {
                        model.removeAttachment(it.key)
                    }
                }
                waitForFiles(0)
                device.waitForStableInActiveWindow(stableTimeoutMs = 450).screenshot?.recycle()
            }
            var drag: View? = null
            fun drop() {
                if (drag == null) {
                    ui {
                        val view = View(activity)
                        view.setBackgroundColor(Color.BLUE)
                        view.setOnDragListener { _, event ->
                            if (event.action == DragEvent.ACTION_DRAG_ENDED) {
                                Log.i("IntakeMeasure", "Drag ended, handled=${event.result}")
                            }
                            true
                        }
                        view.setOnTouchListener { v, e ->
                            if (e.action == MotionEvent.ACTION_DOWN) {
                                val started =
                                    v.startDragAndDrop(
                                        ClipData(
                                            "drop",
                                            arrayOf("image/png"),
                                            ClipData.Item(first.toString(), null, first),
                                        ),
                                        View.DragShadowBuilder(v),
                                        null,
                                        View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_GLOBAL_URI_READ,
                                    )
                                Log.i("IntakeMeasure", "Drag started: $started")
                                check(started)
                            }
                            true
                        }
                        val params = FrameLayout.LayoutParams(72, 72, Gravity.TOP or Gravity.START)
                        params.topMargin = 200
                        params.leftMargin = 55
                        activity.addContentView(view, params)
                        drag = view
                    }
                    device.waitForStableInActiveWindow(stableTimeoutMs = 500).screenshot?.recycle()
                }
                val origin = IntArray(2)
                ui { checkNotNull(drag).getLocationOnScreen(origin) }
                val bounds = editor(enabled = true).visibleBounds
                Log.i("IntakeMeasure", "Drop in $bounds from ${origin.toList()}")
                check(
                    device.swipe(
                        origin[0] + 36,
                        origin[1] + 36,
                        bounds.right - bounds.width() / 5,
                        bounds.top + bounds.height() / 3,
                        45,
                    ),
                )
            }
            fun runDelivery(kind: String, mode: String, variant: String, round: Int) {
                val name = "$kind-$mode-$variant-$round"
                val share = kind == "single" || kind == "multi"
                val count = if (kind == "multi") 2 else 1
                if (!share && !editor(enabled = true).isFocused) editor(enabled = true).click()
                val previousText = model.uiState.value.entry(target).text
                Log.i("IntakeMeasure", "Start $name length=${previousText.length}")
                IntakeProbe.previous = variant == "prev"
                IntakeProbe.separateStages = variant != "new"
                IntakeProbe.mode = mode
                IntakeProbe.label = name
                if (!share) {
                    IntakeProbe.afterInput = {
                        main.post {
                            IntakeProbe.span("next") {
                                val connection = focusedInputConnection(activity)
                                val extracted =
                                    connection.getExtractedText(
                                        android.view.inputmethod.ExtractedTextRequest(),
                                        0,
                                    )
                                Log.i(
                                    "IntakeMeasure",
                                    "Next $name length=${extracted?.text?.length} selection=${extracted?.selectionStart}..${extracted?.selectionEnd} model=${model.uiState.value.entry(target).text.length}",
                                )
                                connection.finishComposingText()
                                connection.setSelection(previousText.length, previousText.length)
                                check(connection.commitText("7", 1))
                            }
                        }
                    }
                }
                IntakeProbe.mark("inject")
                when (kind) {
                    "ime" -> ui { check(focusedInputConnection(activity).commitImage(first)) }
                    "paste" -> check(device.pressKeyCode(KeyEvent.KEYCODE_V, KeyEvent.META_CTRL_ON))
                    "drop" -> drop()
                    else ->
                        ui {
                            val intent = Intent(activity, ShareEntryActivity::class.java)
                            intent.type = "image/png"
                            if (count == 2) {
                                intent.action = Intent.ACTION_SEND_MULTIPLE
                                intent.putParcelableArrayListExtra(
                                    Intent.EXTRA_STREAM,
                                    arrayListOf(first, second),
                                )
                            } else {
                                intent.action = Intent.ACTION_SEND
                                intent.putExtra(Intent.EXTRA_STREAM, first)
                            }
                            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            activity.startActivity(intent)
                        }
                }
                val state = waitForFiles(count)
                IntakeProbe.mark("result")
                val files = state.attachments(target)
                if (mode == "fail")
                    check(files.all { it.failure == AttachmentFailure.SourceUnavailable })
                else check(files.all { it.reference != null } && state.canSend(target))
                if (!share)
                    runBlocking {
                        withTimeout(5_000) {
                            model.uiState.first {
                                it.entry(target).text == previousText + "7"
                            }
                        }
                    }
                device.waitForStableInActiveWindow(stableTimeoutMs = 550).screenshot?.recycle()
                IntakeProbe.mark("settled")
                Log.i(
                    "IntakeMeasure",
                    "Settled $name length=${model.uiState.value.entry(target).text.length}",
                )
                check(
                    model.uiState.value.entry(target).text ==
                        if (share) previousText else previousText + "7",
                )
                if (round == 1 && kind == "ime" && variant == "new" && mode == "slow")
                    ScreenCapture.takeScreenshot("ready.png")
                if (round == 1 && kind == "multi" && variant == "new" && mode == "fail")
                    ScreenCapture.takeScreenshot("failed.png")
                clearFiles()
            }
            try {
                val orders =
                    listOf(
                        listOf("prev", "split", "new"),
                        listOf("new", "split", "prev"),
                        listOf("split", "prev", "new"),
                        listOf("new", "prev", "split"),
                        listOf("split", "new", "prev"),
                        listOf("prev", "new", "split"),
                    )
                for (variant in orders.first()) runDelivery("ime", "fast", variant, 0)
                val groups = listOf(listOf("ime", "paste", "single", "multi"), listOf("drop"))
                for ((group, kinds) in groups.withIndex()) {
                    for ((index, variants) in orders.withIndex()) {
                        val round = index + 1
                        captureTrace(orders.size * group + round) {
                            for (kind in kinds) {
                                if (round > 2 && kind in listOf("single", "multi")) continue
                                for (mode in listOf("fast", "slow", "fail")) {
                                    if (round > 2 && mode != "fast") continue
                                    for (variant in variants) runDelivery(
                                        kind,
                                        mode,
                                        variant,
                                        round,
                                    )
                                }
                            }
                        }
                    }
                }
            } finally {
                IntakeProbe.label = ""
                IntakeProbe.afterInput = null
                TestStorage().openOutputFile("intake.csv").bufferedWriter().use { out ->
                    IntakeProbe.rows.forEach { out.appendLine(it) }
                }
            }
        }

    private fun NativeCaseScope.captureTrace(round: Int, block: () -> Unit) {
        val file = "/data/misc/perfetto-traces/intake-${UUID.randomUUID()}.perfetto-trace"
        val automation = instrumentation.uiAutomation
        val (out, input) =
            automation.executeShellCommandRw("perfetto --background-wait --txt -c - -o $file")
        val pid =
            ParcelFileDescriptor.AutoCloseInputStream(out).bufferedReader().use { result ->
                ParcelFileDescriptor.AutoCloseOutputStream(input).use { control ->
                    control.write(
                        """
                    buffers { size_kb: 32768 fill_policy: RING_BUFFER }
                    duration_ms: 260000
                    write_into_file: true
                    file_write_period_ms: 2500
                    data_sources { config { name: "android.surfaceflinger.frametimeline" } }
                    data_sources { config { name: "linux.process_stats" process_stats_config { scan_all_processes_on_start: true } } }
                    data_sources { config { name: "linux.ftrace" ftrace_config {
                      atrace_apps: "${app.packageName}"
                      ftrace_events: "sched/sched_switch"
                      atrace_categories: "view"
                      atrace_categories: "gfx"
                    } } }
                    """
                            .trimIndent()
                            .toByteArray(),
                    )
                }
                result.readText().trim().toInt()
            }
        try {
            check(device.waitCondition { Trace.isEnabled() }) { "Trace did not start" }
            block()
        } finally {
            device.executeShellCommand("kill -TERM $pid")
            check(
                device.waitCondition {
                    pid.toString() !in
                        device.executeShellCommand("pidof perfetto").trim().split(" ")
                },
            )
            ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("cat $file"))
                .use { result ->
                    TestStorage().openOutputFile("intake-$round.perfetto-trace").use {
                        check(result.copyTo(it) > 0)
                    }
                }
            device.executeShellCommand("rm -f $file")
        }
    }
}
