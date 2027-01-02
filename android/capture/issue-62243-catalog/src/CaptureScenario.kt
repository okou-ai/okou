package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.connectors.*
import ai.okou.android.designsystem.catalog.DesignSystemCatalogActivity
import ai.okou.android.state.ConnectorDirectoryScope
import android.os.ParcelFileDescriptor
import android.os.Trace
import android.util.Log
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.services.storage.TestStorage
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.time.Instant
import kotlin.time.TimeSource
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    private class Stage(
        val label: String,
        val state: ConnectorUiState,
        val expected: Int,
        val query: String = "",
        val category: String? = null,
    ) {
        val drawn = CountDownLatch(1)
        val tapped = CountDownLatch(1)
        var x = 0
        var y = 0
        var actual: String? = null
        var signalled = false
        var baseline = false
    }

    private fun stages(large: Boolean): List<Stage> {
        val count = if (large) 256 else 8
        val n = if (large) 600 else 8
        val random = Random(331)
        val builtins =
            List(if (large) 1600 else 144) { i ->
                val name =
                    when (i) {
                        0 -> "Alpha Open"
                        1 -> "Bravo Account"
                        2 -> "Charlie Category"
                        3 -> "Delta Service"
                        else -> "Tool ${random.nextInt(100000)} Sync $i"
                    }
                ConnectorEntry(
                    "service-$i",
                    name,
                    "Workspace tool",
                    "group-${i % 12}",
                    i.toLong(),
                    null,
                )
            }
        val custom =
            List(n) { i ->
                CustomConnectorDefinition(
                    "custom-$i",
                    "custom-$i",
                    "Project ${random.nextInt(100000)} Sync $i",
                    null,
                    CustomConnectorAuthMode.None,
                    emptyList(),
                    false,
                    null,
                    Instant.fromEpochMilliseconds(0),
                    prefixTemplates = listOf("https://service-$i.example.com/api"),
                )
            }
        val browse =
            ConnectorRead(ConnectorBrowse(builtins.take(if (large) 360 else 144), emptySet()))
        fun account(i: Int) =
            ConnectorSavedAccount(
                "account-$i",
                "api",
                if (i == 1) "Sync" else "Office $i",
                emptyList(),
                ConnectorAccountStatus.Connected,
            )
        val services =
            buildMap<ConnectorTarget, ConnectedService> {
                repeat(count) { i ->
                    put(builtins[i].target, ConnectedService(builtins[i], listOf(account(i))))
                }
                repeat(n / 8) { i ->
                    put(custom[i].target, ConnectedService(null, listOf(account(i))))
                }
            }
        val now = TimeSource.Monotonic.markNow()
        val settled = ConnectorRead(Unit, confirmedAt = now)
        val base =
            ConnectorUiState(
                browse,
                ConnectorAccountDirectory(services = services, overview = settled),
                ConnectorRead(custom),
            )
        fun result(filter: ConnectorBrowseFilter, list: List<ConnectorEntry>) =
            base.copy(
                matches =
                    ConnectorMatches(filter, ConnectorRead(ConnectorBrowse(list, emptySet()))),
            )
        val keyword =
            result(
                ConnectorBrowseFilter("sync", null),
                builtins.drop(4).take(if (large) 100 else 12),
            )
        val category =
            result(
                ConnectorBrowseFilter(null, "group-1"),
                builtins.drop(2).take(if (large) 1500 else 24),
            )
        val partial =
            base.copy(
                accountDirectory =
                    ConnectorAccountDirectory(
                        services =
                            mapOf(builtins[3].target to ConnectedService(null, listOf(account(3)))),
                        overview = ConnectorRead(startedAt = now),
                    ),
            )
        val refreshing = base.copy(browse = browse.copy(startedAt = now))
        return listOf(
            Stage("open", base, 0),
            Stage("keyword", keyword, 1, "sync"),
            Stage("category", category, 2, category = "group-1"),
            Stage("service", partial, 3),
            Stage("accounts", base, 0),
            Stage("refresh", refreshing, 0),
            Stage("settle", base, 0),
        )
    }

    private fun mark(name: String) {
        Trace.beginSection(name)
        Trace.endSection()
    }

    @Composable
    private fun Directory(stage: Stage) {
        val list = rememberLazyListState()
        val view = LocalView.current
        val origin = remember { arrayOf(Offset.Zero) }
        val filter = ConnectorBrowseFilter.of(stage.query, stage.category)
        val catalog =
            if (stage.baseline)
                rememberBaselineCatalog(
                    stage.state,
                    ConnectorDirectoryScope.All,
                    filter,
                    stage.query,
                    false,
                    false,
                )
            else
                rememberConnectorCatalog(
                    stage.state,
                    ConnectorDirectoryScope.All,
                    filter,
                    stage.query,
                    false,
                    false,
                )
        ConnectorCatalogBody(
            measured = catalog,
            scope = ConnectorDirectoryScope.All,
            category = stage.category,
            query = stage.query,
            directory = stage.state,
            hasPendingInput = false,
            filter = ConnectorBrowseFilter.of(stage.query, stage.category),
            position = list,
            announcements = remember { PaneReadAnnouncements() },
            selected = null,
            returnFocus = remember { DirectoryReturnFocus() },
            fallbackFocus = remember { FocusRequester() },
            rowStillPresent = { true },
            waitingForWorkspace = false,
            onClearQuery = {},
            setScope = {},
            setCategory = {},
            open = { entry ->
                stage.actual = entry.slug
                mark("dir-accept")
                stage.tapped.countDown()
            },
            filterFocus = remember { FocusRequester() },
            canCreateCustom = true,
            onCreateCustom = {},
            modifier =
                Modifier.onGloballyPositioned { origin[0] = it.positionOnScreen() }
                    .drawWithContent {
                        drawContent()
                        if (!stage.signalled) {
                            val row =
                                list.layoutInfo.visibleItemsInfo.firstOrNull {
                                    it.key == "connector-service-${stage.expected}"
                                }
                            if (
                                row != null &&
                                    row.offset >= 0 &&
                                    row.offset + row.size <= size.height
                            ) {
                                stage.x = (origin[0].x + size.width / 2).toInt()
                                stage.y = (origin[0].y + row.offset + row.size / 2).toInt()
                                stage.signalled = true
                                mark("dir-ready")
                                view.postOnAnimation { stage.drawn.countDown() }
                            }
                        }
                    },
        )
    }

    @Composable
    private fun Pulse() {
        val tick = remember { mutableIntStateOf(0) }
        LaunchedEffect(Unit) { while (true) withFrameNanos { tick.intValue++ } }
        Box(
            Modifier.fillMaxSize().drawWithContent {
                drawRect(
                    Color.Blue,
                    Offset((tick.intValue % 120) * size.width / 120, size.height - 6f),
                    Size(6f, 6f),
                )
            },
        )
    }

    @Test
    fun catalog() =
        runNativeCase("failure.png", "hierarchy.xml") {
            val activity = ActivityScenario.launch(DesignSystemCatalogActivity::class.java)
            onCleanup { activity.close() }
            val current = mutableStateOf<Stage?>(null)
            activity.onActivity { host ->
                host.setContent {
                    OkouTheme(dark = false) {
                        Surface(Modifier.fillMaxSize()) {
                            Box(Modifier.fillMaxSize().systemBarsPadding()) {
                                current.value?.let { Directory(it) }
                                Pulse()
                            }
                        }
                    }
                }
            }
            fun trial(round: Int, large: Boolean, baseline: Boolean) {
                val fixture = stages(large)
                if (round < 0) {
                    for (step in fixture) for (scope in
                        ConnectorDirectoryScope.entries) for (partial in listOf(false, true)) {
                        val active = ConnectorBrowseFilter.of(step.query, step.category)
                        check(
                            step.state.baselineConnectorCatalog(
                                scope,
                                active,
                                step.query,
                                partial,
                            ) == step.state.connectorCatalog(scope, active, step.query, partial),
                        ) {
                            "Catalog mismatch ${step.label} $scope"
                        }
                    }
                }
                val blank = CountDownLatch(1)
                instrumentation.runOnMainSync {
                    current.value = null
                    android.view.Choreographer.getInstance().postFrameCallback {
                        android.view.Choreographer.getInstance().postFrameCallback {
                            blank.countDown()
                        }
                    }
                }
                check(blank.await(5, TimeUnit.SECONDS))
                for (stage in fixture) {
                    stage.baseline = baseline
                    val id =
                        "$round:${if(large) "large" else "normal"}-${if(baseline) "old" else "new"}:${stage.label}"
                    instrumentation.runOnMainSync {
                        mark("dir-input:$id")
                        current.value = stage
                    }
                    check(stage.drawn.await(7, TimeUnit.SECONDS)) { "No visible row $id" }
                    mark("dir-tap")
                    check(device.click(stage.x, stage.y))
                    check(stage.tapped.await(5, TimeUnit.SECONDS)) {
                        "Tap failed $id at ${stage.x},${stage.y}"
                    }
                    check(stage.actual == "service-${stage.expected}") {
                        "Wrong row $id ${stage.actual}"
                    }
                    Log.i("CatalogProfile", "Verified $id")
                }
            }
            trial(-1, false, true)
            trial(-1, false, false)
            trial(-1, true, true)
            trial(-1, true, false)
            captureTrace(0) {
                repeat(10) { round ->
                    for (large in listOf(round % 2 == 1, round % 2 == 0)) {
                        trial(round, large, round % 4 < 2)
                        trial(round, large, round % 4 >= 2)
                    }
                }
            }
            ScreenCapture.takeScreenshot("directory.png")
        }

    private fun NativeCaseScope.captureTrace(round: Int, block: () -> Unit) {
        val file = "/data/misc/perfetto-traces/dir-${UUID.randomUUID()}.perfetto-trace"
        val automation = instrumentation.uiAutomation
        val (out, input) =
            automation.executeShellCommandRw("perfetto --background-wait --txt -c - -o $file")
        val pid =
            ParcelFileDescriptor.AutoCloseInputStream(out).bufferedReader().use { result ->
                ParcelFileDescriptor.AutoCloseOutputStream(input).use { control ->
                    control.write(
                        """
                    buffers { size_kb: 32768 fill_policy: RING_BUFFER }
                    duration_ms: 180000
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
                    TestStorage().openOutputFile("dir-$round.perfetto-trace").use {
                        check(result.copyTo(it) > 0)
                    }
                }
        }
    }
}
