package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.R as AppR
import ai.okou.android.chat.*
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.catalog.DesignSystemCatalogActivity
import ai.okou.android.designsystem.components.content.*
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.settings.*
import android.content.res.Configuration
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import java.util.Locale
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun compareCards() =
        runNativeCase("card-failure.png") {
            val nav = CaptureNavigation(instrumentation)
            val original = AppCompatDelegate.getDefaultNightMode()
            fun night(mode: Int) = instrumentation.runOnMainSync {
                AppCompatDelegate.setDefaultNightMode(mode)
            }
            onCleanup { night(original) }
            val heading = By.textContains("Model provider limit reached")
            val next = By.textContains("Weekly report")
            val button = By.textContains("Switch model")
            for (dark in listOf(false, true)) {
                night(
                    if (dark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO,
                )
                ActivityScenario.launch(DesignSystemCatalogActivity::class.java).use { scene ->
                    fun render(
                        history: Boolean = false,
                        large: Boolean = false,
                        media: Boolean = false,
                        timeout: Boolean = false,
                        failed: Boolean? = null,
                    ) {
                        scene.onActivity { activity ->
                            activity.enableOkouEdgeToEdge(dark)
                            activity.setContent {
                                OkouTheme(dark = dark) {
                                    val scale = if (large) 2f else 1f
                                    val density = Density(LocalDensity.current.density, scale)
                                    CompositionLocalProvider(LocalDensity provides density) {
                                        Surface(Modifier.fillMaxSize()) {
                                            Box(
                                                Modifier.safeDrawingPadding().padding(16.dp),
                                                contentAlignment = Alignment.TopCenter,
                                            ) {
                                                val width =
                                                    if (large || timeout) Modifier.width(320.dp)
                                                    else Modifier.fillMaxWidth()
                                                Column(
                                                    width.verticalScroll(rememberScrollState()),
                                                    verticalArrangement =
                                                        Arrangement.spacedBy(16.dp),
                                                ) {
                                                    if (failed != null) Tiles(failed)
                                                    else if (timeout) Timeout()
                                                    else if (media) Previews()
                                                    else Transcript(history, large)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (!dark) {
                        render()
                        nav.await(heading)
                        nav.await(button)
                        val position = nav.await(next).visibleBounds.top
                        ScreenCapture.takeScreenshot("active.png")
                        render(history = true)
                        check(device.wait(Until.gone(button), 10000))
                        nav.await(heading)
                        check(nav.await(next).visibleBounds.top == position)
                        ScreenCapture.takeScreenshot("history.png")
                        render(large = true)
                        nav.await(heading)
                        nav.await(button)
                        ScreenCapture.takeScreenshot("large.png")
                        render(timeout = true)
                        val retry = By.text("Continue")
                        val after = By.textContains("Meeting notes")
                        val target = nav.await(retry)
                        val offset = nav.await(after).visibleBounds.top
                        ScreenCapture.takeScreenshot("before.png")
                        target.click()
                        nav.await(By.textContains("Couldn’t finish recovery"))
                        nav.await(retry)
                        check(nav.await(after).visibleBounds.top == offset)
                        ScreenCapture.takeScreenshot("warning.png")
                    } else {
                        render(history = true)
                        nav.await(heading)
                        nav.await(next)
                        ScreenCapture.takeScreenshot("dark.png")
                    }
                    val end = By.text("Bericht")
                    render(large = true, failed = false)
                    nav.await(By.desc("Loading preview"))
                    val top = nav.await(end).visibleBounds.top
                    if (!dark) ScreenCapture.takeScreenshot("loading.png")
                    render(large = true, failed = true)
                    nav.await(By.textContains("Vorschau nicht verfügbar"))
                    check(nav.await(end).visibleBounds.top == top)
                    ScreenCapture.takeScreenshot(if (dark) "failed-dark.png" else "failed.png")
                    render(media = true)
                    nav.await(By.textContains("No screenshot yet"))
                    nav.await(By.textContains("No document cover"))
                    ScreenCapture.takeScreenshot(if (dark) "previews-dark.png" else "previews.png")
                }
            }
        }

    @Composable
    private fun Transcript(history: Boolean, large: Boolean) {
        val message =
            HistoryMessage(
                "limit",
                "run",
                HistoryRole.Assistant,
                emptyList(),
                failureReason = "usage_limit",
            )
        if (history) ConversationFailureCard(message)
        else {
            val account =
                ModelAccountSubscription(
                    id = "sample",
                    type = ModelAccountType.CODEX_OAUTH_TOKEN,
                    framework = ModelAccountFramework.CODEX,
                    createdAt = "2026-11-01T00:00:00Z",
                    updatedAt = "2026-11-01T00:00:00Z",
                    accountEmail = "user@example.test",
                    subscriptionResetCredits = 0,
                    needsReconnect = false,
                    lastRefreshErrorCode = null,
                )
            val details =
                FailureRecoveryData(
                    RecoverySelection("fixture", "limit", "gpt", false),
                    AssistantFailure.Run("limit", "usage_limit"),
                    FailureClassification(FailureKind.Usage, RecoveryFramework.Codex),
                    usage = RecoveryUsage(account = account),
                )
            ConversationFailureCard(message, information = { RecoveryInformation(details) }) {
                ConversationActionButtons {
                    OkouActionButton(
                        "Switch model",
                        onClick = {},
                        treatment = OkouActionTreatment.Outline,
                    )
                    OkouActionButton("Retry", onClick = {}, treatment = OkouActionTreatment.Outline)
                }
            }
        }
        if (!large) {
            ConversationRequestCard("Weekly report", UiR.drawable.okou_ic_mail, "Sent", onOpen = {})
            ConversationRequestCard(
                "Cloud Browser",
                UiR.drawable.okou_ic_language,
                "Review access",
                separateActions = true,
                onOpen = {},
            ) {
                OkouActionButton("Allow", onClick = {}, treatment = OkouActionTreatment.Outline)
            }
        }
    }

    @Composable
    private fun Timeout() {
        var failed by remember { mutableStateOf(false) }
        ConversationFailureCard(
            HistoryMessage(
                "timeout",
                "run",
                HistoryRole.System,
                emptyList(),
                status = "run.failed",
                failureReason = "execution_timeout",
            ),
            notice =
                if (failed) ActionStatusNote(AppR.string.recovery_failed, error = true) else null,
        ) {
            ConversationActionButtons {
                OkouActionButton(
                    "Continue",
                    onClick = { failed = true },
                    treatment = OkouActionTreatment.Outline,
                )
            }
        }
        ConversationRequestCard("Meeting notes", UiR.drawable.okou_ic_mail, "Sent", onOpen = {})
    }

    @Composable
    private fun Tiles(failed: Boolean) {
        val context = LocalContext.current
        val config =
            Configuration(context.resources.configuration).apply { setLocale(Locale.GERMAN) }
        val status =
            context
                .createConfigurationContext(config)
                .getString(MediaR.string.chat_attachment_preview_unavailable)
        val single =
            if (failed) OkouPreviewState.Placeholder(UiR.drawable.okou_ic_video, status)
            else OkouPreviewState.Loading
        val stack =
            if (failed) OkouPreviewState.Placeholder(UiR.drawable.okou_ic_image, status)
            else OkouPreviewState.Loading
        OkouResultTile(single, isVideo = true, loadingLabel = "Loading preview")
        OkouImageStack(12) { OkouResultTile(stack, isStacked = true) }
        Text("Bericht")
    }

    @Composable
    private fun Previews() {
        val scope = rememberCoroutineScope()
        val model = remember {
            BrowserSessionModel(
                object : BrowserSessionService {
                    override suspend fun read(threadId: String) =
                        BrowserSessionSummary(BrowserSessionStatus.Live)
                },
                {},
                scope,
            )
        }
        BrowserSessionCard(
            "https://app.okou.ai/browsers/44444444-4444-4444-8444-444444444444",
            "44444444-4444-4444-8444-444444444444",
            model,
        )
        OkouResultCard(
            "Meeting notes",
            "PDF · 42 KB",
            UiR.drawable.okou_ic_description,
            cover =
                OkouPreviewState.Placeholder(
                    UiR.drawable.okou_ic_description,
                    stringResource(ArtifactsR.string.result_no_document_cover),
                    ArtifactsR.drawable.okou_document_placeholder,
                ),
            shape = OkouCoverShape.Document,
            onClick = {},
        )
    }
}
