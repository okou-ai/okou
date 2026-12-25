package ai.okou.android.chat

import ai.okou.android.chat.BrowserUserActionField as Field
import ai.okou.android.chat.BrowserUserActionInputType as InputType
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable

@Composable
internal fun BrowserDateTimeActions(
    field: Field,
    text: TextFieldState,
    enabled: Boolean,
    secure: Boolean,
    change: (String) -> Unit,
) {
    val type = field.control.inputType
    val combined = type == InputType.DATETIME_LOCAL
    val current = text.text.toString()
    val (currentDate, currentTime) =
        if (combined) splitBrowserDateTime(current) else current to current
    fun update(value: String) {
        text.setTextAndPlaceCursorAtEnd(value)
        change(value)
    }
    ConversationDateTimeActions(
        date = currentDate.takeIf { type == InputType.DATE || combined },
        time = currentTime.takeIf { type == InputType.TIME || combined },
        enabled = enabled,
        secure = secure,
        clear = if (!field.isRequired && current.isNotEmpty()) ({ update("") }) else null,
        pickDate = { date ->
            val time = currentTime.takeIf { browserLocalTime(it) != null }.orEmpty()
            update(if (combined) date + "T" + time else date)
        },
        pickTime = { time ->
            val date = currentDate.takeIf { browserDateMillis(it) != null }.orEmpty()
            update(if (combined) date + "T" + time else time)
        },
    )
}
