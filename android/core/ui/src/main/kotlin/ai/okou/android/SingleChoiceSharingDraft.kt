package ai.okou.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

data class SingleChoiceSharingForm<T : Any>(
    val selected: T?,
    val changed: Boolean,
    val revoking: Boolean,
    val canSave: Boolean,
)

class SingleChoiceSharingDraft<T : Any>(private val privateChoice: T) {
    var draft by mutableStateOf<T?>(null)
        private set

    fun select(choice: T, confirmed: T?) {
        if (confirmed == null) return
        draft = choice.takeUnless { it == confirmed }
    }

    fun reconcile(confirmed: T?) {
        if (confirmed != null && draft == confirmed) {
            draft = null
        }
    }

    fun form(confirmed: T?, canSubmit: Boolean): SingleChoiceSharingForm<T> =
        singleChoiceSharingForm(draft, confirmed, privateChoice, canSubmit)

    // A second tap can reach Save before Compose renders a new selection.
    fun choiceToSave(form: SingleChoiceSharingForm<T>): T? = draft?.takeIf {
        form.canSave && it == form.selected
    }
}

fun <T : Any> singleChoiceSharingForm(
    draft: T?,
    confirmed: T?,
    privateChoice: T,
    canSubmit: Boolean,
): SingleChoiceSharingForm<T> {
    val activeDraft = draft?.takeUnless { confirmed != null && it == confirmed }
    val selected = activeDraft ?: confirmed
    val changed = confirmed != null && selected != confirmed
    val revoking = selected == privateChoice && confirmed != privateChoice
    return SingleChoiceSharingForm(
        selected = selected,
        changed = changed,
        revoking = revoking,
        canSave = canSubmit && changed,
    )
}

@Composable
fun <T : Any> rememberSingleChoiceSharingDraft(
    key: Any?,
    privateChoice: T,
    confirmed: T?,
): SingleChoiceSharingDraft<T> {
    val state = remember(key, privateChoice) { SingleChoiceSharingDraft(privateChoice) }
    SideEffect { state.reconcile(confirmed) }
    return state
}
