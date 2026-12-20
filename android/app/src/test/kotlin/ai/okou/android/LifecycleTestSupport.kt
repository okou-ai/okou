package ai.okou.android

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.rules.ActivityScenarioRule
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import org.robolectric.Shadows.shadowOf

internal fun <T : ViewModel> ViewModelStore.own(key: String, model: T): T = model.also {
    put(key, it)
}

internal fun AndroidComposeTestRule<*, *>.withViewModelStore(block: (ViewModelStore) -> Unit) {
    val store = ViewModelStore()
    try {
        block(store)
    } finally {
        runOnUiThread { store.clear() }
    }
}

internal fun <A : ComponentActivity, M : ViewModel> AndroidComposeTestRule<
    ActivityScenarioRule<A>,
    A,
>
    .withViewModel(label: String, create: () -> M, block: (M) -> Unit) {
    val store = ViewModelStore()
    val model = runOnUiThread { store.own(label, create()) }
    var modelJob: Job? = null
    try {
        modelJob = model.viewModelScope.coroutineContext.job
        block(model)
    } finally {
        try {
            activityRule.scenario.close()
        } finally {
            try {
                runOnUiThread { store.clear() }
            } finally {
                if (modelJob != null) {
                    waitUntil("$label cancellation to complete", 5_000) {
                        shadowOf(Looper.getMainLooper()).idle()
                        modelJob.isCompleted
                    }
                }
            }
        }
    }
}
