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

internal class ComposeTestModels(
    private val rule: AndroidComposeTestRule<*, *>,
    private val label: String,
) : AutoCloseable {
    private val store = ViewModelStore()
    private val jobs = mutableListOf<Job>()

    fun <M : ViewModel> create(key: String, factory: () -> M): M = rule.runOnUiThread {
        val model = store.own(key, factory())
        jobs += model.viewModelScope.coroutineContext.job
        model
    }

    override fun close() =
        runAllCleanups(
            { rule.runOnUiThread { store.clear() } },
            {
                rule.waitUntil("$label cancellation to complete", 5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    jobs.all { it.isCompleted }
                }
            },
        )
}

internal fun <A : ComponentActivity> AndroidComposeTestRule<ActivityScenarioRule<A>, A>
    .withViewModels(label: String, block: (ComposeTestModels) -> Unit) {
    ComposeTestModels(this, label).use { models ->
        activityRule.scenario.use { block(models) }
    }
}

internal fun <A : ComponentActivity, M : ViewModel> AndroidComposeTestRule<
    ActivityScenarioRule<A>,
    A,
>
    .withViewModel(label: String, create: () -> M, block: (M) -> Unit) =
    withViewModels(label) { models -> block(models.create(label, create)) }
