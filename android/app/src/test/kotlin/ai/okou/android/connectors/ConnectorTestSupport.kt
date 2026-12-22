package ai.okou.android.connectors

import ai.okou.android.ConnectorApiFixture
import ai.okou.android.MemorySnapshotClock
import ai.okou.android.OkouTheme
import ai.okou.android.WorkspaceHubStandalone
import ai.okou.android.chat.WorkspaceSearchType
import android.net.Uri
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.ext.junit.rules.ActivityScenarioRule
import kotlin.time.TimeSource
import kotlinx.coroutines.job
import org.robolectric.Shadows.shadowOf

internal fun <A : ComponentActivity> AndroidComposeTestRule<ActivityScenarioRule<A>, A>
    .withConnectorHost(
    dark: Boolean = false,
    allowSessionFailures: Boolean = false,
    fontScale: Float? = null,
    includeGrantExamples: Boolean = false,
    requireDeviceEnvironment: Boolean = false,
    clock: TimeSource = TimeSource.Monotonic,
    snapshotClock: TimeSource = MemorySnapshotClock,
    configure: (ConnectorApiFixture) -> Unit = {},
    restoration: StateRestorationTester? = null,
    content: @Composable (ConnectorModel) -> Unit,
    verify: (ConnectorApiFixture, ConnectorModel) -> Unit,
) {
    ConnectorApiFixture(includeGrantExamples, requireDeviceEnvironment).use { fixture ->
        configure(fixture)
        val store = ViewModelStore()
        val model = runOnUiThread {
            ViewModelProvider.create(
                    store,
                    viewModelFactory {
                        initializer {
                            ConnectorModel(
                                fixture.service,
                                { true },
                                clock = clock,
                                snapshotClock = snapshotClock,
                            ) { error ->
                                if (!allowSessionFailures) {
                                    throw AssertionError("Unexpected session failure", error)
                                }
                            }
                        }
                    },
                )[ConnectorModel::class]
        }
        val modelJob = model.viewModelScope.coroutineContext.job
        try {
            val themed: @Composable () -> Unit = {
                val body: @Composable () -> Unit = { OkouTheme(dark = dark) { content(model) } }
                if (fontScale != null) {
                    val baseDensity = LocalDensity.current
                    CompositionLocalProvider(
                        LocalDensity provides Density(baseDensity.density, fontScale = fontScale),
                        content = body,
                    )
                } else {
                    body()
                }
            }
            if (restoration == null) setContent(themed) else restoration.setContent(themed)
            verify(fixture, model)
        } finally {
            try {
                activityRule.scenario.close()
            } finally {
                try {
                    runOnUiThread { store.clear() }
                } finally {
                    waitUntil(10_000) {
                        shadowOf(Looper.getMainLooper()).idle()
                        modelJob.isCompleted
                    }
                }
            }
        }
    }
}

internal fun <A : ComponentActivity> AndroidComposeTestRule<ActivityScenarioRule<A>, A>
    .withConnectorHub(
    listWidth: Int? = null,
    dark: Boolean = false,
    fontScale: Float? = null,
    restoration: StateRestorationTester? = null,
    configure: (ConnectorApiFixture) -> Unit = {},
    onPickCustomIcon: (((Uri?) -> Unit) -> Unit)? = null,
    normalizeCustomIcon: (suspend (Uri) -> CustomConnectorIconResult)? = null,
    container: @Composable (@Composable () -> Unit) -> Unit = { it() },
    initialType: WorkspaceSearchType = WorkspaceSearchType.Connectors,
    includeGrantExamples: Boolean = false,
    requireDeviceEnvironment: Boolean = false,
    allowSessionFailures: Boolean = false,
    clock: TimeSource = TimeSource.Monotonic,
    snapshotClock: TimeSource = MemorySnapshotClock,
    exercise: (ConnectorApiFixture, ConnectorModel) -> Unit,
) =
    withConnectorHost(
        dark = dark,
        allowSessionFailures = allowSessionFailures,
        fontScale = fontScale,
        includeGrantExamples = includeGrantExamples,
        requireDeviceEnvironment = requireDeviceEnvironment,
        clock = clock,
        snapshotClock = snapshotClock,
        configure = configure,
        restoration = restoration,
        content = { model ->
            container {
                WorkspaceHubStandalone(
                    initialType = initialType,
                    connectors = model,
                    listWidth = listWidth,
                    onClose = {},
                    onPickCustomIcon = onPickCustomIcon,
                    normalizeCustomIcon = normalizeCustomIcon,
                )
            }
        },
        verify = exercise,
    )

@OptIn(ExperimentalTestApi::class)
internal fun ComposeTestRule.waitText(text: String, timeoutMillis: Long = 10_000) =
    waitUntilAtLeastOneExists(hasText(text), timeoutMillis)

@OptIn(ExperimentalTestApi::class)
internal fun ComposeTestRule.waitTag(tag: String, timeoutMillis: Long = 10_000) =
    waitUntilAtLeastOneExists(hasTestTag(tag), timeoutMillis)

@OptIn(ExperimentalTestApi::class)
internal fun ComposeTestRule.waitGoneTag(tag: String, timeoutMillis: Long = 10_000) =
    waitUntilDoesNotExist(hasTestTag(tag), timeoutMillis)

internal fun ComposeTestRule.popupItem(label: String): SemanticsNodeInteraction =
    onNode(hasText(label) and hasAnyAncestor(isPopup()))

internal fun ComposeTestRule.dialogButton(label: String): SemanticsNodeInteraction =
    onNode(hasText(label) and hasClickAction() and hasAnyAncestor(isDialog()))

internal fun ComposeTestRule.selectPopupOption(
    triggerTag: String,
    optionText: String,
    scroll: Boolean = false,
) {
    val trigger = onNodeWithTag(triggerTag)
    if (scroll) trigger.performScrollTo()
    trigger.performClick()
    popupItem(optionText).performClick()
}

internal fun ComposeTestRule.pauseAndResume(model: ConnectorModel) {
    runOnIdle {
        model.pause()
        model.resume()
    }
}
