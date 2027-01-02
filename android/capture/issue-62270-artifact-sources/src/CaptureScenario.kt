package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.ChatReplayFixture.chatRow
import ai.okou.android.ChatReplayFixture.uuid
import ai.okou.android.artifacts.ArtifactMentionContext
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.chat.*
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.Surface
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.services.storage.TestStorage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    private val events = mutableListOf<String>()

    private fun stat(key: String) = checkNotNull(Debug.getRuntimeStat("art.gc.$key")).toLong()

    private fun inputs(api: ChatListApiFixture, chats: MutableStateFlow<ChatListUiState>) =
        composerMentions(
            chats = chats,
            computers = null,
            artifacts = api.service.artifacts,
            switches = WorkspaceFeatureSwitches({ emptySet() }),
            invalidations = emptyFlow(),
            authorized = { true },
            sessionFailure = { throw it },
        )

    private suspend fun profile(
        api: ChatListApiFixture,
        rows: List<ConfirmedChat>,
        ranked: Boolean,
    ) {
        val mentions = inputs(api, MutableStateFlow(ChatListUiState(confirmedThreads = rows)))
        val destination = MentionDestination(null, DraftSendDestination(CHAT_PROJECT), false)
        val search = checkNotNull(mentions.directory.observe(destination).initial.artifacts)
        suspend fun read(query: String) = search.reads(query, ranked).first().load()

        val edits = listOf("", "p", "pr", "pro", "prox", "pro", "pr", "p")
        val coldBytes = stat("bytes-allocated")
        val started = SystemClock.elapsedRealtimeNanos()
        val found = read("Product")
        val cold = SystemClock.elapsedRealtimeNanos() - started
        val allocated = stat("bytes-allocated") - coldBytes
        if (!ranked) check(found.size == 2 && found.first().currentSource()?.title == "Planning")
        repeat(3) { edits.forEach { read(it) } }
        val times = LongArray(40)
        val bytes = stat("bytes-allocated")
        val gc = stat("gc-count")
        val gcTime = stat("gc-time")
        var count = 0
        for (i in times.indices) {
            val start = SystemClock.elapsedRealtimeNanos()
            for (q in edits) count += read(q).size
            times[i] = SystemClock.elapsedRealtimeNanos() - start
        }
        val delta = stat("bytes-allocated") - bytes
        val collections = stat("gc-count") - gc
        val elapsed = stat("gc-time") - gcTime
        times.sort()
        events +=
            "size=${rows.size} ranked=$ranked firstNs=$cold firstBytes=$allocated hits=${found.size} sum=$count medianNs=${times[19]} p90Ns=${times[35]} bytes=${delta / 40} gc=$collections gcMs=$elapsed"
    }

    private suspend fun fresh(api: ChatListApiFixture, rows: List<ConfirmedChat>, ranked: Boolean) {
        val mentions = inputs(api, MutableStateFlow(ChatListUiState(confirmedThreads = rows)))
        val destination = MentionDestination(null, DraftSendDestination(CHAT_PROJECT), false)
        val times = Array(3) { LongArray(30) }
        val bytes = LongArray(3)
        for (i in -3..29) {
            for (j in 0..2) {
                val version = (i + 3 + j) % 3
                val before = stat("bytes-allocated")
                val start = SystemClock.elapsedRealtimeNanos()
                val hits =
                    if (version == 2) {
                        checkNotNull(mentions.directory.observe(destination).initial.artifacts)
                            .reads("Product", ranked)
                            .first()
                            .load()
                            .map { it.target.artifactId }
                    } else {
                        api.service.artifacts
                            .mentionCandidates("Product") {
                                if (version == 0) {
                                    val visible =
                                        rows
                                            .asSequence()
                                            .filter { it.hidden != true }
                                            .associate { it.id to it.title }
                                    val related =
                                        if (!ranked) emptySet()
                                        else
                                            rows
                                                .asSequence()
                                                .filter { it.projectId == CHAT_PROJECT }
                                                .map { it.id }
                                                .toSet()
                                    ArtifactMentionContext(visible.keys, ranked, null, related)
                                } else {
                                    val visible =
                                        buildMap(rows.size) {
                                            for (chat in rows) if (chat.hidden != true)
                                                put(chat.id, chat)
                                        }
                                    val related =
                                        if (!ranked) emptySet()
                                        else
                                            visible.values
                                                .asSequence()
                                                .filter { it.projectId == CHAT_PROJECT }
                                                .map { it.id }
                                                .toSet()
                                    ArtifactMentionContext(visible.keys, ranked, null, related)
                                }
                            }
                            .map { it.id }
                    }
                val duration = SystemClock.elapsedRealtimeNanos() - start
                val delta = stat("bytes-allocated") - before
                check(hits.size == if (ranked) 0 else 2)
                if (i >= 0) {
                    times[version][i] = duration
                    bytes[version] += delta
                }
            }
        }
        for (version in 0..2) {
            val t = times[version].sorted()
            events +=
                "fresh size=${rows.size} ranked=$ranked version=$version medianNs=${t[14]} p90Ns=${t[26]} bytes=${bytes[version]/30}"
        }
    }

    @Test
    fun compareSources() =
        runNativeCase("failure.png", "failure.xml") {
            val api = autoClose(ChatListApiFixture())
            val files = ArtifactApiFixture(api).apply { install() }
            val source = chatRow(CHAT_PERSONAL, "Planning", projectId = CHAT_PROJECT)
            val rows =
                (1..9999).map {
                    chatRow(
                        uuid(it),
                        "Reference $it",
                        projectId = if (it % 4 == 0) CHAT_PROJECT else null,
                    )
                } + source
            try {
                runBlocking {
                    check(
                        api.service.artifacts.refreshDirectory(
                            api.identity.userId,
                            api.identity.workspaceId,
                        ) {
                            true
                        },
                    )
                    for (list in listOf(rows.takeLast(100), rows)) {
                        profile(api, list, false)
                        profile(api, list, true)
                    }
                    for (list in listOf(rows.takeLast(100), rows)) {
                        fresh(api, list, false)
                        fresh(api, list, true)
                    }
                }
                withDisplayOverrides(size = "900x2000", density = 320) {
                    val chats = MutableStateFlow(ChatListUiState(confirmedThreads = rows))
                    val fixture =
                        object : DraftComposerFixture {
                            override val draftContext = app
                            override val temporary =
                                TemporaryFolder(tempCacheDir("mentions")).also { it.create() }
                        }
                    val target = ComposerTarget()
                    fixture.withDraftComposer(mentionSource = inputs(api, chats)) { model ->
                        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                            scenario.onActivity { activity ->
                                activity.enableOkouEdgeToEdge(dark = false)
                                model.open(target)
                                activity.setContent {
                                    OkouTheme(dark = false) {
                                        Surface {
                                            Box(
                                                Modifier.fillMaxSize().navigationBarsPadding(),
                                                contentAlignment = Alignment.BottomCenter,
                                            ) {
                                                ChatComposerField(model, target, focusOnOpen = true)
                                            }
                                        }
                                    }
                                }
                            }
                            device.assertEventually { model.uiState.value.journal != null }
                            device.waitForIdle()
                            val field = editor(enabled = true)
                            if (!field.isFocused) field.click()
                            editor(enabled = true, requireFocus = true)
                            device.assertEventually {
                                var shown = false
                                scenario.onActivity { activity ->
                                    val insets =
                                        ViewCompat.getRootWindowInsets(activity.window.decorView)
                                    shown = insets?.isVisible(WindowInsetsCompat.Type.ime()) == true
                                }
                                shown
                            }
                            device.waitForIdle()
                            scenario.onActivity {
                                check(focusedInputConnection(it).commitText("@Product", 1))
                            }
                            desc("${files.summary.title}, Artifact · Planning")
                            desc("${files.site.title}, Artifact · Planning")
                            device.waitForIdle()
                            val sourcesGap =
                                editor(enabled = true).visibleBounds.top -
                                    desc("${files.site.title}, Artifact · Planning")
                                        .visibleBounds
                                        .bottom
                            events += "sources gapPx=$sourcesGap"
                            ScreenCapture.takeScreenshot("sources.png")
                            chats.value =
                                ChatListUiState(
                                    confirmedThreads =
                                        listOf(source.copy(title = "Roadmap")) + rows.dropLast(1),
                                )
                            desc("${files.summary.title}, Artifact · Roadmap")
                            desc("${files.site.title}, Artifact · Roadmap")
                            device.waitForIdle()
                            val renamedGap =
                                editor(enabled = true).visibleBounds.top -
                                    desc("${files.site.title}, Artifact · Roadmap")
                                        .visibleBounds
                                        .bottom
                            events += "renamed gapPx=$renamedGap"
                            ScreenCapture.takeScreenshot("renamed.png")
                            desc("${files.site.title}, Artifact · Roadmap").click()
                            device.assertEventually {
                                model.uiState.value.mentions(target).size == 1
                            }
                            check(
                                model.uiState.value.mentions(target).single().target ==
                                    ComposerMentionTarget.Artifact(files.site.id, files.site.title),
                            )
                            events += "accepted ${files.site.id}"
                        }
                    }
                }
            } finally {
                TestStorage().openOutputFile("artifact-sources.txt").bufferedWriter().use { file ->
                    events.forEach {
                        file.appendLine(it)
                        Log.i("ArtifactSources", it)
                    }
                }
            }
        }
}
