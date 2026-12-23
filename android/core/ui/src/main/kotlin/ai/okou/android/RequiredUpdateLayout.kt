package ai.okou.android

import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable

/** The page an installed version cannot get past: what to do, its [details], and one [action]. */
@Composable
fun RequiredUpdateLayout(
    title: String,
    description: String,
    action: @Composable () -> Unit,
    details: @Composable ColumnScope.() -> Unit,
) {
    EntryPage(footer = action) {
        EntryHeading(title, description)
        Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.sm), content = details)
    }
}
