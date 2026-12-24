package ai.okou.android.designsystem.catalog

import ai.okou.android.OkouFilterChip
import ai.okou.android.OkouOutlinedTextField
import ai.okou.android.OkouSwitch
import ai.okou.android.WorkspaceFilterRow
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.selectionandinput.OkouAddIndicator
import ai.okou.android.designsystem.components.selectionandinput.OkouCheckboxDefaults
import ai.okou.android.designsystem.components.selectionandinput.OkouChip
import ai.okou.android.designsystem.components.selectionandinput.OkouChoiceIndicator
import ai.okou.android.designsystem.components.selectionandinput.OkouChoiceRow
import ai.okou.android.designsystem.components.selectionandinput.OkouSegment
import ai.okou.android.designsystem.components.selectionandinput.OkouSegmentControl
import ai.okou.android.designsystem.components.selectionandinput.OkouValuePicker
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType

/**
 * The Selection & input page, mirroring iOS `OkouCatalogSelectionPage` section for section (Text
 * field & switch, Message selection, Value picker, Segment control, Chips, Add), then the choice
 * rows Android's chat cards and forms use.
 */
@Composable
internal fun CatalogSelectionAndInput() {
    OkouCatalogPage(CatalogPage.SelectionAndInput) {
        OkouCatalogSection(
            "Text field & switch",
            source = "Material 3 · OutlinedTextField, Switch",
        ) {
            TextFieldAndSwitchSamples()
        }
        OkouCatalogSection("Message selection", source = "Material 3 · Checkbox") {
            MessageSelectionSamples()
        }
        OkouCatalogSection("Value picker", source = "Okou, over Material 3 · DropdownMenu") {
            ValuePickerSample()
        }
        OkouCatalogSection("Segment control", source = "Material 3 · SegmentedButton") {
            SegmentControlSample()
        }
        OkouCatalogSection("Chips", source = "Material 3 · FilterChip") { ChipSamples() }
        OkouCatalogSection("Add", source = "Okou") {
            // A card's trailing control: "+" adds at once; once added, a chevron opens the item.
            Row(horizontalArrangement = Arrangement.spacedBy(OkouSpace.md)) {
                OkouAddIndicator(isAdded = false)
                OkouAddIndicator(isAdded = true)
            }
        }
        OkouCatalogSection("Choice rows", source = "Okou") { ChoiceRowSamples() }
    }
}

@Composable
private fun TextFieldAndSwitchSamples() {
    val email = rememberTextFieldState()
    var enabled by remember { mutableStateOf(true) }
    Text("Email address", style = MaterialTheme.typography.labelLarge)
    OkouOutlinedTextField(
        state = email,
        label = "Email address",
        modifier = Modifier.fillMaxWidth(),
        showLabel = false,
        placeholder = { Text("you@example.com") },
        reserveSupportingSpace = false,
        keyboardOptions =
            KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Email,
            ),
    )
    val interactions = remember { MutableInteractionSource() }
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = OkouControl.minimumTarget)
            .toggleable(
                value = enabled,
                interactionSource = interactions,
                indication = LocalIndication.current,
                role = Role.Switch,
                onValueChange = { enabled = it },
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "Example preference",
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodyLarge,
        )
        OkouSwitch(enabled, enabled = true, interactionSource = interactions)
    }
}

@Composable
private fun MessageSelectionSamples() {
    Row {
        SelectionMark(ToggleableState.Off, "Unselected message")
        SelectionMark(ToggleableState.On, "Selected message")
        SelectionMark(ToggleableState.Indeterminate, "Partially selected message group")
    }
}

@Composable
private fun SelectionMark(state: ToggleableState, label: String) {
    TriStateCheckbox(
        state = state,
        onClick = {},
        modifier = Modifier.semantics { contentDescription = label },
        colors = OkouCheckboxDefaults.selectionColors(),
    )
}

@Composable
private fun ValuePickerSample() {
    var effort by remember { mutableStateOf("High") }
    val tokens = LocalOkouColors.current.tokens
    // The page's tonal card at the card radius.
    Box(
        Modifier.fillMaxWidth().background(LocalOkouColors.current.cardFill, CardShape),
    ) {
        OkouValuePicker(
            label = "Thinking effort",
            options = listOf("Medium", "High"),
            selected = effort,
            optionLabel = { it },
            onSelect = { effort = it },
            contentPadding = PaddingValues(horizontal = OkouSpace.lg),
        )
    }
}

@Composable
private fun SegmentControlSample() {
    var segment by remember { mutableIntStateOf(0) }
    OkouSegmentControl(
        selection = segment,
        options = listOf(OkouSegment(0, "Discover"), OkouSegment(1, "Custom")),
        onSelect = { segment = it },
    )
}

@Composable
private fun ChipSamples() {
    var filter by remember { mutableStateOf("All") }
    var days by remember { mutableStateOf(setOf("Mon", "Wed")) }
    WorkspaceFilterRow(
        options = listOf("All", "Documents", "Engineering"),
        selected = filter,
        role = Role.RadioButton,
        label = { it },
        onSelect = { filter = it },
    )
    CatalogSampleLabel("With an icon, a count, and unavailable")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
        OkouChip(
            title = "Chats",
            selected = true,
            onClick = {},
            icon = UiR.drawable.okou_ic_chat,
        )
        OkouChip(title = "Drafts", selected = false, onClick = {}, count = 3)
        OkouChip(title = "Sent", selected = false, onClick = {}, count = 12, enabled = false)
    }
    CatalogSampleLabel("Several at once")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
        for (day in listOf("Mon", "Tue", "Wed")) {
            OkouFilterChip(
                selected = day in days,
                onClick = { days = if (day in days) days - day else days + day },
                label = { Text(day) },
                multiSelect = true,
            )
        }
    }
}

@Composable
private fun ChoiceRowSamples() {
    var accounts by remember { mutableStateOf(setOf("Checking")) }
    var option by remember { mutableStateOf("Standard") }
    var rememberDevice by remember { mutableStateOf(true) }
    var agreed by remember { mutableStateOf(false) }
    CatalogSampleLabel("Accounts to connect, and one choice from a list")
    Column {
        val rows = listOf("Checking" to "Bank · ••1234", "Savings" to "Bank · ••9876")
        for ((name, detail) in rows) {
            OkouChoiceRow(
                label = name,
                selected = name in accounts,
                enabled = true,
                onClick = {
                    accounts = if (name in accounts) accounts - name else accounts + name
                },
                supportingText = detail,
                multiple = true,
            )
        }
        for (name in listOf("Standard", "Express")) {
            OkouChoiceRow(
                label = name,
                selected = option == name,
                enabled = true,
                onClick = { option = name },
            )
        }
    }
    CatalogSampleLabel("A switch in a form")
    OkouChoiceRow(
        label = "Remember this device",
        selected = rememberDevice,
        enabled = true,
        onClick = { rememberDevice = !rememberDevice },
        multiple = true,
        indicator = OkouChoiceIndicator.Switch,
    )
    CatalogSampleLabel("An option to agree to")
    OkouChoiceRow(
        label = "I agree to the terms",
        selected = agreed,
        enabled = true,
        onClick = { agreed = !agreed },
        multiple = true,
        indicator = OkouChoiceIndicator.Control,
    )
}

private val CardShape = RoundedCornerShape(OkouRadius.card)
