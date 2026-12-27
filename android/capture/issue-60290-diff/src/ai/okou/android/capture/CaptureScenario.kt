package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.artifacts.*
import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.*
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.*
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.*
import kotlinx.coroutines.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun preview() =
        runNativeCase("failure.png", "failure.xml") {
            exercise(false)
            exercise(true)
        }

    private fun NativeCaseScope.exercise(dark: Boolean) {
        val prefix = if (dark) "dark" else "light"
        val raw =
            ("--- a/demo.kt\n+++ b/demo.kt\n@@ -1,42 +1,42 @@ first\n" +
                    "-val old = 1\n-val was = readSetting(name, previousValue, override)\n" +
                    "+val fresh = 2\n+val now = readSetting(name, currentValue, override)\n" +
                    " shared context between the two groups\n".repeat(40) +
                    "@@ -60,2 +60,2 @@ last\n-previous\n-draft\n+new\n+ready\n")
                .replace("\n", "\r\n")
        val structured = checkNotNull(prepareCodeForPreview(raw, "diff"))
        val item = ArtifactItem("patch", "demo.patch", ArtifactKind.File, null)
        val preview =
            ArtifactPreviewState(
                item.id,
                item,
                content = ArtifactContent.Text(raw, structured = structured),
            )
        val source = ViewerMediaSource.Artifact(preview, model = null)
        val position = ScrollState(0)
        lateinit var scope: CoroutineScope
        lateinit var pager: PagerState
        lateinit var find: PreviewFindController
        lateinit var selection: SelectionState
        val nav = CaptureNavigation(instrumentation)
        fun ready(label: String, condition: () -> Boolean) {
            check(device.waitCondition(10000) { instrumentation.onMain(condition) }) { label }
        }
        fun settle() {
            device.waitForStableInActiveWindow(stableTimeoutMs = 500).screenshot?.recycle()
        }
        fun capture(label: String) {
            settle()
            ScreenCapture.takeScreenshot("$prefix-$label.png")
        }
        fun tap(desc: String) = nav.await(app.pkgDesc(desc)) { it.isEnabled }.click()
        fun scroll(to: Int) {
            scope.launch { position.scrollTo(to) }
            ready("scroll to $to") { position.value == to && !position.isScrollInProgress }
            settle()
        }
        fun chooseFile() {
            tap("Jump to change")
            nav.await(app.pkgText("demo.kt · +4 −4")).click()
            device.assertGone(app.pkgText("demo.kt · +4 −4"))
            ready("file start") { position.value < position.viewportSize / 2 }
        }
        val scenario = ActivityScenario.launch(ComponentActivity::class.java)
        try {
            scenario.onActivity { activity ->
                activity.setContent {
                    OkouTheme(dark = dark) {
                        Surface(Modifier.fillMaxSize()) {
                            Box(
                                Modifier.safeDrawingPadding(),
                                contentAlignment = Alignment.TopCenter,
                            ) {
                                val density = LocalDensity.current.density
                                CompositionLocalProvider(
                                    LocalDensity provides Density(density, if (dark) 1.6f else 1f),
                                ) {
                                    pager = rememberPagerState { 2 }
                                    scope = rememberCoroutineScope()
                                    find = rememberPreviewFindController("patch")
                                    val width =
                                        if (dark) Modifier.width(320.dp)
                                        else Modifier.fillMaxWidth()
                                    HorizontalPager(
                                        state = pager,
                                        modifier = width.fillMaxHeight(),
                                        beyondViewportPageCount = 1,
                                    ) { index ->
                                        if (index == 1) Text("Next document")
                                        else
                                            ArtifactPreview(
                                                source,
                                                position,
                                                wide = false,
                                                chrome = ViewerPageChrome(),
                                                active = pager.currentPage == 0,
                                                find = find,
                                                textSelectionModifier = {
                                                    selection = it
                                                    Modifier
                                                },
                                            )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            nav.await(app.pkgDesc("Next change"))
            ready("preview scroll range") {
                position.maxValue in 1 until Int.MAX_VALUE && find.canFind
            }
            capture("initial")
            tap("Next change")
            ready("last hunk") { position.value > position.maxValue / 2 }
            capture("next")
            tap("Previous change")
            ready("first hunk") { position.value < position.maxValue / 2 }
            capture("previous")
            chooseFile()
            capture("file")
            scroll(position.maxValue)
            chooseFile()
            capture("repeat")
            scroll(0)
            val flatHeight = position.maxValue
            tap("Wrap lines")
            ready("wrapped content") { position.maxValue > flatHeight }
            capture("wrap")
            instrumentation.onMain {
                find.open()
                find.commitQuery("fresh")
            }
            ready("Find match") { (find.status as? PreviewFindStatus.Matches)?.count == 1 }
            capture("find")
            instrumentation.onMain { find.close() }
            scroll(0)
            scope.launch { pager.scrollToPage(1) }
            nav.await(app.pkgText("Next document"))
            scope.launch { pager.scrollToPage(0) }
            nav.await(app.pkgDesc("Wrap lines"))
            capture("return")
            val bounds = nav.await(app.pkgSelector().textContains("val fresh")).visibleBounds
            val x = bounds.left + (60 * app.resources.displayMetrics.density).toInt()
            val y =
                bounds.top + ((if (dark) 15 else 10) * app.resources.displayMetrics.density).toInt()
            check(device.swipe(x, y, x, y, 180))
            ready("source selection") { selection.selectedTexts.any { it.isNotEmpty() } }
            capture("selection")
            device.click(bounds.left + 3, bounds.top + 3)
            settle()
            tap("Copy code")
            ready("original CRLF copy") {
                app.getSystemService(ClipboardManager::class.java)
                    ?.primaryClip
                    ?.getItemAt(0)
                    ?.text
                    ?.toString() == raw
            }
        } finally {
            scenario.close()
        }
    }
}
