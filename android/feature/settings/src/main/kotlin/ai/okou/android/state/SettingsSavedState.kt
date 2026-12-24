package ai.okou.android.state

import ai.okou.android.CommittedSearchInput
import ai.okou.android.settings.ModelPickerPage
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.TextRange

enum class SettingsDestination {
    Overview,
    Instructions,
    ModelAccounts,
    ModelUsage,
    CreditBalance,
    MemberCreditBalances,
    CreditUsage,
    Account,
    ProactiveServices,
    BuiltInTools,
    DeveloperOptions,
    FeatureSwitches,
    OpenSourceLicenses,
    OpenSourceLicenseDetail,
}

@Composable
fun rememberModelPickerPage(): MutableState<ModelPickerPage> = rememberSaveable {
    mutableStateOf(ModelPickerPage.Settings)
}

@Composable
fun rememberSettingsReturnFocus(): MutableState<SettingsDestination?> = rememberSaveable {
    mutableStateOf(null)
}

@Composable
fun rememberLicenseDetailId(): MutableState<String?> = rememberSaveable { mutableStateOf(null) }

@Composable
fun rememberLicenseSearchInput(): CommittedSearchInput =
    rememberSaveable(
        saver =
            listSaver(
                save = { input: CommittedSearchInput ->
                    val query = input.savedQuery()
                    if (query.text.length <= MAX_SAVED_SEARCH_QUERY_CHARS) {
                        listOf(query.text, query.selection.start, query.selection.end)
                    } else emptyList()
                },
                restore = { values ->
                    CommittedSearchInput(
                        values[0] as String,
                        TextRange(values[1] as Int, values[2] as Int),
                    )
                },
            ),
    ) {
        CommittedSearchInput()
    }

@Composable
fun rememberJournalTextField(text: String): TextFieldState =
    rememberSaveable(
        saver =
            listSaver(
                save = { listOf(it.selection.start, it.selection.end) },
                restore = {
                    TextFieldState(
                        text,
                        TextRange(it[0].coerceIn(0, text.length), it[1].coerceIn(0, text.length)),
                    )
                },
            ),
    ) {
        TextFieldState(text, TextRange.Zero)
    }
