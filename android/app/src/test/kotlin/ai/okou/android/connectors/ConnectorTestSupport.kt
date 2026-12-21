package ai.okou.android.connectors

import ai.okou.android.ConnectorApiFixture
import ai.okou.android.OkouTheme
import ai.okou.android.WorkspaceHubStandalone
import ai.okou.android.chat.WorkspaceSearchType
import android.net.Uri
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.unit.Density
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.ext.junit.rules.ActivityScenarioRule
import kotlinx.coroutines.job
import org.robolectric.Shadows.shadowOf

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
    exercise: (ConnectorApiFixture, ConnectorModel) -> Unit,
) {
    ConnectorApiFixture().use { fixture ->
        configure(fixture)
        val store = ViewModelStore()
        val model = runOnUiThread {
            ViewModelProvider.create(
                    store,
                    viewModelFactory {
                        initializer {
                            ConnectorModel(fixture.service, { true }) { error ->
                                throw AssertionError("Unexpected session failure", error)
                            }
                        }
                    },
                )[ConnectorModel::class]
        }
        val modelJob = model.viewModelScope.coroutineContext.job
        try {
            val content: @Composable () -> Unit = {
                val themed: @Composable () -> Unit = {
                    OkouTheme(dark = dark) {
                        container {
                            WorkspaceHubStandalone(
                                initialType = WorkspaceSearchType.Connectors,
                                connectors = model,
                                listWidth = listWidth,
                                onClose = {},
                                onPickCustomIcon = onPickCustomIcon,
                                normalizeCustomIcon = normalizeCustomIcon,
                            )
                        }
                    }
                }
                if (fontScale != null) {
                    val baseDensity = LocalDensity.current
                    CompositionLocalProvider(
                        LocalDensity provides Density(baseDensity.density, fontScale = fontScale),
                        content = themed,
                    )
                } else {
                    themed()
                }
            }
            if (restoration == null) setContent(content) else restoration.setContent(content)
            exercise(fixture, model)
        } finally {
            try {
                activityRule.scenario.close()
            } finally {
                runOnUiThread { store.clear() }
                waitUntil(10_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    modelJob.isCompleted
                }
            }
        }
    }
}
