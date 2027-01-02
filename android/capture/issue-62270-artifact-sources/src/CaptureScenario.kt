package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.ChatReplayFixture.chatRow
import ai.okou.android.ChatReplayFixture.uuid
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
                            device.waitForIdle()
                            scenario.onActivity {
                                check(focusedInputConnection(it).commitText("@Product", 1))
                            }
                            desc("${files.summary.title}, Artifact · Planning")
                            desc("${files.site.title}, Artifact · Planning")
                            ScreenCapture.takeScreenshot("sources.png")
                            chats.value =
                                ChatListUiState(
                                    confirmedThreads =
                                        listOf(source.copy(title = "Roadmap")) + rows.dropLast(1),
                                )
                            desc("${files.summary.title}, Artifact · Roadmap")
                            desc("${files.site.title}, Artifact · Roadmap")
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
