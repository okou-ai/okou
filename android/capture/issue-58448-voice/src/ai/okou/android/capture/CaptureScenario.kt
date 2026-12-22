package ai.okou.android.capture

import ai.okou.android.CaptureNavigation
import ai.okou.android.ChatListApiFixture
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.ScreenCapture
import ai.okou.android.chat.ConversationMessage
import ai.okou.android.chat.ConversationMessageRow
import ai.okou.android.chat.HistoryBlock
import ai.okou.android.chat.HistoryBlockKind
import ai.okou.android.chat.HistoryMessage
import ai.okou.android.chat.HistoryRole
import ai.okou.android.chat.LocalVoicePlayback
import ai.okou.android.chat.VoicePlayback
import ai.okou.android.chat.VoiceSampleRate
import ai.okou.android.chat.encodeVoiceWav
import ai.okou.android.jsonResponse
import ai.okou.android.runNativeCase
import ai.okou.android.waitCondition
import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import java.util.Locale
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun sentVoice() =
        runNativeCase("failure.png", "failure.xml") {
            val api = ChatListApiFixture()
            onCleanup { api.close() }
            val samples = ShortArray(VoiceSampleRate * 5)
            val wav = encodeVoiceWav(samples, samples.size)
            val url = api.server.url("/artifact-bytes/voice.wav")
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/web/file-url" ->
                        jsonResponse(
                            """{"url":"$url","downloadUrl":"$url","expiresAt":"2099-01-01T00:00:00Z","publicUrl":null}""",
                        )
                    "/artifact-bytes/voice.wav" ->
                        MockResponse()
                            .setHeader("Content-Type", "audio/wav")
                            .setBody(Buffer().write(wav))
                    else -> null
                }
            }
            val first = "12345678-1234-4234-8234-123456789abc"
            val second = "22222222-2222-4222-8222-222222222222"
            val third = "33333333-3333-4333-8333-333333333333"
            val playback =
                VoicePlayback(
                    api.service.voiceService,
                    "capture",
                    sentVoiceSeconds = { if (it == first) 5 else null },
                )
            val oldFactory = app.mediaPlayerFactory
            var player: Player? = null
            onCleanup { app.mediaPlayerFactory = oldFactory }
            app.mediaPlayerFactory = { context, video ->
                app.mediaCache.createPlayer(context, video).also { player = it }
            }
            fun voice(vararg ids: String) =
                HistoryBlock(HistoryBlockKind.Voice, "", voiceClipIds = ids.toList())
            fun textBlock(text: String) = HistoryBlock(HistoryBlockKind.Text, text)
            fun row(id: String, vararg blocks: HistoryBlock) =
                ConversationMessage(HistoryMessage(id, null, HistoryRole.User, blocks.toList()))
            val messages =
                listOf(
                    row("text", textBlock("帮我整理一下要点")),
                    row("sent", voice(first)),
                    row("previous", voice(second)),
                    row("clips", voice(second, third, first)),
                    row("mixed", textBlock("补充一条"), voice(second)),
                )
            val screen = ActivityScenario.launch(ComponentActivity::class.java)
            onCleanup { screen.close() }
            val nav = CaptureNavigation(instrumentation)
            val play = By.descContains("播放语音消息")
            fun duration() =
                nav.await(By.text("0:05")) {
                    it.parent?.let { row -> row.isClickable && row.isEnabled } == true
                }
            fun render(name: String, dark: Boolean, big: Boolean = false) {
                screen.onActivity { activity ->
                    val config =
                        Configuration(activity.resources.configuration).apply {
                            setLocale(Locale.SIMPLIFIED_CHINESE)
                        }
                    val zh = activity.createConfigurationContext(config).resources
                    activity.setContent {
                        val density = Density(LocalDensity.current.density, if (big) 2f else 1f)
                        CompositionLocalProvider(
                            LocalDensity provides density,
                            LocalResources provides zh,
                            LocalVoicePlayback provides playback,
                        ) {
                            OkouTheme(dark = dark, palette = OkouColorPalette.DEEP_LAGOON) {
                                Surface(Modifier.fillMaxSize()) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Column(
                                            Modifier.width(if (big) 320.dp else 360.dp)
                                                .padding(horizontal = 24.dp),
                                            verticalArrangement = Arrangement.spacedBy(20.dp),
                                        ) {
                                            key(name) {
                                                messages.forEach { ConversationMessageRow(it) }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                instrumentation.waitForIdleSync()
                nav.await(By.text("补充一条"))
                duration()
                nav.await(play)
                ScreenCapture.takeScreenshot(name)
            }
            render("dark.png", true)
            val time = duration().visibleBounds
            check(device.click(time.centerX(), time.centerY()))
            val pause = By.descContains("暂停语音消息")
            nav.await(pause)
            check(
                device.waitCondition {
                    var playing = false
                    instrumentation.runOnMainSync {
                        playing =
                            player?.let { it.isPlaying && it.currentPosition >= 2000L } == true
                    }
                    playing
                },
            )
            ScreenCapture.takeScreenshot("playing.png")
            nav.await(pause).click()
            nav.await(play) {
                it.visibleBounds.contains(it.visibleBounds.centerX(), time.centerY())
            }
            ScreenCapture.takeScreenshot("paused.png")
            render("light.png", false)
            render("large.png", false, true)
            render("large-dark.png", true, true)
        }
}
