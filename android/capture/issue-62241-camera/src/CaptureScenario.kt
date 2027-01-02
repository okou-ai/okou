package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.chat.*
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.os.Debug
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.os.Trace
import android.util.Log
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

private fun now() = SystemClock.elapsedRealtimeNanos()

private fun allocated() = Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull() ?: 0L

private class Trial(val index: Int, val stall: Long) {
    var tap = 0L
    var cpu = 0L
    var bytes = 0L
    var handoff = 0L
    var mainCpu = 0L
    var allocatedBytes = 0L
    var request = 0
    var firstCommit = 0L
    var cancel = 0L
    var recovered = 0L
    var mainIo = false
    val armed = AtomicBoolean()
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val launched = CountDownLatch(1)
    val frame = CountDownLatch(1)
    val restored = CountDownLatch(1)

    fun begin() {
        bytes = allocated()
        cpu = Debug.threadCpuTimeNanos()
        tap = now()
        armed.set(true)
    }

    fun cache() {
        if (!armed.compareAndSet(true, false)) return
        mainIo = Looper.myLooper() == Looper.getMainLooper()
        entered.countDown()
        if (stall > 0) release.await(stall, TimeUnit.MILLISECONDS)
    }

    fun report(presented: List<Long>) {
        fun ms(ns: Long) = ns / 1_000_000.0
        fun present(from: Long, origin: Long): Double? =
            presented.firstOrNull { it >= from }?.let { ms(it - origin) }
        Log.i(
            "CaptureTiming",
            "trial=$index tap=$tap cancel=$cancel stall=$stall mainIo=$mainIo handoff=${ms(handoff-tap)} cpu=${ms(mainCpu)} allocated=$allocatedBytes commit=${ms(firstCommit-tap)} ready=${ms(recovered-cancel)} present=${present(firstCommit,tap)} readyPresent=${present(recovered,cancel)}",
        )
    }
}

private class Camera(context: Context) : ContextWrapper(context), ActivityResultRegistryOwner {
    @Volatile var trial = Trial(-1, 0)
    var showing by mutableStateOf(false)

    override fun getCacheDir(): File {
        trial.cache()
        return super.getCacheDir()
    }

    override val activityResultRegistry: ActivityResultRegistry =
        object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                check(Looper.myLooper() == Looper.getMainLooper() && input is Uri)
                check(
                    contract.createIntent(this@Camera, input).action ==
                        android.provider.MediaStore.ACTION_IMAGE_CAPTURE,
                )
                val t = trial
                t.handoff = now()
                t.mainCpu = Debug.threadCpuTimeNanos() - t.cpu
                t.allocatedBytes = allocated() - t.bytes
                t.request = requestCode
                showing = true
                t.launched.countDown()
            }
        }

    fun cancel() {
        trial.cancel = now()
        showing = false
        check(activityResultRegistry.dispatchResult(trial.request, Activity.RESULT_CANCELED, null))
    }

    fun frame(view: View, busy: Boolean) {
        val t = trial
        if (t.tap == 0L) return
        Trace.beginSection("camera-${t.index}-$busy")
        Trace.endSection()
        view.viewTreeObserver.registerFrameCommitCallback {
            if (busy && t.firstCommit == 0L) {
                t.firstCommit = now()
                t.frame.countDown()
            } else if (!busy && t.cancel != 0L && t.recovered == 0L) {
                t.recovered = now()
                t.restored.countDown()
            }
        }
        view.invalidate()
    }
}

@RunWith(AndroidJUnit4::class)
class CaptureScenario : DraftComposerFixture {
    @get:Rule override val temporary = TemporaryFolder()
    override val draftContext: Context
        get() =
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun compareStorage() =
        runNativeCase("camera-error.png", "camera-error.xml") {
            val nav = CaptureNavigation(instrumentation)
            val pkg = app.packageName
            val trigger = By.pkg(pkg).text("Take photo")
            val draft = "Keep this draft"
            withDraftComposer(EditableComposerDraft(text = draft, dirty = true)) { model ->
                val camera = Camera(app)
                ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                    scenario.onActivity { activity ->
                        activity.setContent {
                            OkouTheme(dark = false) {
                                CompositionLocalProvider(
                                    LocalActivityResultRegistryOwner provides camera,
                                    LocalContext provides camera,
                                ) {
                                    val capture =
                                        rememberChatCameraCapture(
                                            model.workspaceStorageKey,
                                            model,
                                            false,
                                        )
                                    CompositionLocalProvider(LocalContext provides activity) {
                                        val picker = rememberChatAttachmentPicker(model, capture)
                                        val view = LocalView.current
                                        val busy = picker.active
                                        var entry by remember {
                                            mutableStateOf<PendingComposerEntry?>(null)
                                        }
                                        DisposableEffect(busy) {
                                            camera.frame(view, busy)
                                            onDispose {}
                                        }
                                        Surface(Modifier.fillMaxSize()) {
                                            Column(Modifier.systemBarsPadding().padding(16.dp)) {
                                                Button(
                                                    onClick = {
                                                        check(!picker.active)
                                                        camera.trial.begin()
                                                        entry =
                                                            PendingComposerEntry(
                                                                camera.trial.index.toString(),
                                                                PendingComposerEntryKind.TakePhoto,
                                                            )
                                                    },
                                                ) {
                                                    Text("Take photo")
                                                }
                                                if (camera.showing) Text("Camera handoff")
                                                Spacer(Modifier.weight(1f))
                                                ChatComposerField(
                                                    model,
                                                    ComposerTarget(),
                                                    attachmentPicker = picker,
                                                    pendingEntry = entry,
                                                    onPendingEntryHandled = { entry = null },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    nav.await(By.pkg(pkg).textContains(draft))
                    val (read, write) =
                        instrumentation.uiAutomation.executeShellCommandRw(
                            "perfetto --txt -c - -o -",
                        )
                    val stream = ParcelFileDescriptor.AutoCloseInputStream(read)
                    onCleanup { stream.close() }
                    ParcelFileDescriptor.AutoCloseOutputStream(write).use {
                        it.write(
                            """
                            duration_ms: 18000
                            buffers { size_kb: 8192 }
                            data_sources { config { name: "android.surfaceflinger.frametimeline" } }
                            data_sources { config { name: "linux.ftrace" ftrace_config {
                                atrace_apps: "$pkg"
                                atrace_categories: "gfx"
                                atrace_categories: "view"
                            } } }
                        """
                                .trimIndent()
                                .toByteArray(),
                        )
                    }
                    val layer =
                        device
                            .executeShellCommand("dumpsys SurfaceFlinger --list")
                            .lineSequence()
                            .lastOrNull {
                                it.contains("ComponentActivity") &&
                                    it.contains(pkg) &&
                                    !it.contains("'") &&
                                    !it.contains("InputSink")
                            }
                    for (i in 0..11) {
                        val t =
                            Trial(
                                i,
                                when {
                                    i == 11 -> 5000L
                                    i % 2 == 0 -> 0L
                                    else -> 250L
                                },
                            )
                        camera.trial = t
                        nav.await(trigger).click()
                        check(t.entered.await(10, TimeUnit.SECONDS))
                        if (i == 11) {
                            try {
                                if (!t.mainIo) {
                                    check(t.frame.await(4, TimeUnit.SECONDS))
                                    ScreenCapture.takeScreenshot("waiting.png")
                                }
                            } finally {
                                t.release.countDown()
                            }
                        }
                        check(t.launched.await(10, TimeUnit.SECONDS))
                        check(t.frame.await(10, TimeUnit.SECONDS))
                        nav.await(By.pkg(pkg).text("Camera handoff"))
                        if (i == 11 && t.mainIo) ScreenCapture.takeScreenshot("waiting.png")
                        scenario.onActivity { camera.cancel() }
                        check(t.restored.await(10, TimeUnit.SECONDS))
                        nav.await(By.pkg(pkg).textContains(draft))
                        nav.await(By.pkg(pkg).desc("Add attachments and tools")) { it.isEnabled }
                        val presented =
                            if (layer == null) emptyList()
                            else
                                device
                                    .executeShellCommand(
                                        "dumpsys SurfaceFlinger --latency '$layer'",
                                    )
                                    .lineSequence()
                                    .mapNotNull { it.split('\t').getOrNull(1)?.toLongOrNull() }
                                    .filter { it > 0 && it < Long.MAX_VALUE }
                                    .toList()
                        t.report(presented)
                    }
                    ScreenCapture.takeScreenshot("restored.png")
                    TestStorage().openOutputFile("camera.perfetto-trace").use { stream.copyTo(it) }
                }
            }
        }
}
