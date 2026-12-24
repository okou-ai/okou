#!/usr/bin/env python3
"""Unit tests for check-compose-effects.py."""

import importlib.util
import tempfile
import unittest
from pathlib import Path
from unittest import mock


SCRIPT_PATH = Path(__file__).resolve().with_name("check-compose-effects.py")
SPEC = importlib.util.spec_from_file_location("check_compose_effects", SCRIPT_PATH)
assert SPEC is not None and SPEC.loader is not None
MODULE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MODULE)


class CheckComposeEffectsTest(unittest.TestCase):
    def setUp(self) -> None:
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)

    def write_source(self, relative: str, content: str) -> None:
        target = self.root / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content)

    def main_source(self, file: str, content: str, *, module: str = "app") -> None:
        self.write_source(f"{module}/src/main/kotlin/ai/okou/android/{file}", content)

    def start_effect(self, file: str, name: str, *, module: str = "app") -> None:
        self.main_source(
            file,
            f"fun {name}() {{ LifecycleStartEffect(Unit) {{ onStopOrDispose {{}} }} }}\n",
            module=module,
        )

    def assert_findings(self, count: int, *messages: str) -> None:
        findings = MODULE.violations(self.root)
        self.assertEqual(count, len(findings), findings)
        for message in messages:
            self.assertTrue(any(message in item for item in findings), (message, findings))

    def assert_all_findings(self, count: int, message: str) -> None:
        findings = MODULE.violations(self.root)
        self.assertEqual(count, len(findings), findings)
        for item in findings:
            self.assertIn(message, item)

    def test_rejects_raw_back_handler_outside_allowlist(self) -> None:
        self.main_source(
            "Example.kt",
            "import androidx.activity.compose.BackHandler as RawBack\n"
            "fun Screen() { androidx.activity.compose.BackHandler {} }\n",
        )
        self.main_source("DestinationLifecycle.kt", "fun LegacyBoundary() { BackHandler {} }\n")
        self.main_source("SettingsModal.kt", "fun LegacyModal() { BackHandler {} }\n")
        self.assert_all_findings(4, "LiveDestinationBackHandler")

    def test_allows_raw_back_handler_in_boundary_files_and_named_wrappers(self) -> None:
        for file, name in (("DestinationLifecycle", "LiveDestinationBackHandler"), ("SettingsModal", "Modal")):
            self.main_source(
                f"{file}.kt",
                "import androidx.activity.compose.BackHandler\n"
                f"fun {name}() {{ BackHandler {{}} }}\n",
                module="core/ui",
            )
        self.main_source("Feature.kt", "fun Feature() { LiveDestinationBackHandler {} }\n")
        self.assert_findings(0)

    def test_rejects_raw_navigation_back_handler_outside_allowlist(self) -> None:
        for file, name in (("OkouNavDisplay", "Host"), ("WorkspaceToolbarChrome", "Menu")):
            self.main_source(
                f"{file}.kt",
                "import androidx.navigationevent.compose.NavigationBackHandler\n"
                f"fun {name}() {{ NavigationBackHandler(state, onBackCompleted = {{}}) }}\n",
                module="core/ui",
            )
        self.main_source(
            "WorkspaceToolbar.kt",
            "fun LegacyMenu() { NavigationBackHandler(state, onBackCompleted = {}) }\n",
        )
        self.main_source(
            "ExampleNavBack.kt",
            "import androidx.navigationevent.compose.*\n"
            "fun Screen() { NavigationBackHandler(state, onBackCompleted = {}) }\n",
        )
        self.assert_all_findings(3, "NavigationBackHandler")

    def test_rejects_started_lifecycle_apis_outside_allowlist(self) -> None:
        self.main_source(
            "BadLifecycle.kt",
            "fun A() { LifecycleStartEffect(Unit) { onStopOrDispose {} } }\n"
            "fun B() { LifecycleEventEffect(Lifecycle.Event.ON_START) {} }\n"
            "suspend fun C(l: Lifecycle) {\n"
            "    l.repeatOnLifecycle(\n"
            "        Lifecycle.State.STARTED\n"
            "    ) {}\n"
            "    l.repeatOnLifecycle(state = Lifecycle.State.STARTED) {}\n"
            "    val active = l.currentState.isAtLeast(Lifecycle.State.STARTED)\n"
            "}\n",
        )
        self.start_effect("chat/ConversationMarkdownTime.kt", "DuplicateTime", module="core/markdown")
        self.start_effect("chat/ConversationMarkdownTime.kt", "LegacyTime")
        self.start_effect("LocalActivityDates.kt", "LegacyDates")
        self.start_effect("connectors/ConnectorAccountPolicyRow.kt", "LegacyPolicy", module="feature/connectors")
        for file, name in (("ConnectorPermissionsScreen", "LegacyPerms"), ("ConnectorExpiryClock", "LegacyClock")):
            self.main_source(
                f"connectors/{file}.kt",
                f"suspend fun {name}(l: Lifecycle) {{ l.repeatOnLifecycle(Lifecycle.State.STARTED) {{}} }}\n",
                module="feature/connectors",
            )
        self.assert_all_findings(11, "Lifecycle.State.RESUMED")

    def test_allows_started_lifecycle_apis_in_local_only_allowlist(self) -> None:
        self.start_effect("chat/ChatRunningWave.kt", "Wave")
        self.main_source(
            "chat/WorkspaceRealtimeLifecycle.kt",
            "fun Foreground(l: Lifecycle) { l.currentState.isAtLeast(Lifecycle.State.STARTED) }\n",
            module="core/realtime",
        )
        self.start_effect("LocalActivityDates.kt", "Dates", module="core/ui")
        self.main_source(
            "designsystem/components/statusandfeedback/OkouShimmer.kt",
            "suspend fun ShimmerClock(l: Lifecycle) { l.repeatOnLifecycle(Lifecycle.State.STARTED) {} }\n",
            module="core/ui",
        )
        self.main_source(
            "designsystem/components/statusandfeedback/OkouRunningSpinner.kt",
            "suspend fun Clock(l: Lifecycle) {\n"
            "    val active = l.currentState.isAtLeast(Lifecycle.State.STARTED)\n"
            "    l.repeatOnLifecycle(Lifecycle.State.STARTED) {}\n"
            "}\n",
            module="core/ui",
        )
        self.assert_findings(0)

    def test_rejects_retired_interactive_lifecycle_start_effect(self) -> None:
        self.main_source("DestinationLifecycle.kt", "fun InteractiveLifecycleStartEffect() {}\n", module="core/ui")
        self.assert_findings(1, "retired")

    def test_rejects_unaudited_coil_loaders_and_wildcard_imports(self) -> None:
        self.main_source(
            "NewAvatar.kt",
            "import coil3.compose.*\n"
            "fun Avatar() { AsyncImage(model = null, contentDescription = null) }\n"
            "fun P() { rememberAsyncImagePainter(null) }\n"
            "fun S() { SubcomposeAsyncImage(model = null, contentDescription = null) }\n",
        )
        for module, file, name in (
            ("app", "connectors/ConnectorIcon.kt", "LegacyIcon"),
            ("feature/connectors", "connectors/ConnectorIcon.kt", "Icon"),
            ("feature/connectors", "connectors/CustomConnectorIcon.kt", "CustomIcon"),
            ("app", "artifacts/ArtifactImageViewer.kt", "LegacyImage"),
            ("app", "artifacts/ArtifactVideoViewer.kt", "LegacyVideo"),
            ("core/media", "artifacts/ArtifactImageViewer.kt", "ImageViewer"),
            ("core/media", "artifacts/ArtifactVideoViewer.kt", "VideoViewer"),
        ):
            self.main_source(
                file,
                f"fun {name}() {{ AsyncImage(model = null, contentDescription = null) }}\n",
                module=module,
            )
        self.assert_findings(7)

    def test_ignores_comments_strings_and_tests_but_strips_backticks(self) -> None:
        self.main_source(
            "Safe.kt",
            "// BackHandler LifecycleStartEffect AsyncImage InteractiveLifecycleStartEffect\n"
            "/* nested /* repeatOnLifecycle(Lifecycle.State.STARTED) */ ON_START */\n"
            'val a = "BackHandler AsyncImage"\n'
            'val b = """LifecycleStartEffect SubcomposeAsyncImage"""\n',
        )
        self.write_source(
            "app/src/test/kotlin/ai/okou/android/SomeTest.kt",
            "fun test() { BackHandler {}; AsyncImage(null, null) }\n",
        )
        self.assert_findings(0)
        self.main_source(
            "Backtick.kt",
            'val quoted = """ends with quote""""\n'
            "fun sneak() { `BackHandler` {} }\n",
        )
        self.assert_findings(1, "Backtick.kt:2")

    def test_rejects_raw_animate_content_size_outside_okou_motion(self) -> None:
        self.main_source(
            "BadMotion.kt",
            "import androidx.compose.animation.animateContentSize as rawSize\n"
            "fun BoxA() { Modifier.animateContentSize() }\n"
            "fun BoxB() { Modifier.`animateContentSize`() }\n",
        )
        self.main_source("Other.kt", "fun BoxC() { Modifier.animateContentSize() }\n", module="core/ui")
        self.assert_all_findings(4, "okouAnimateContentSize")

    def test_allows_animate_content_size_in_okou_motion_and_wrapper_callers(self) -> None:
        self.main_source(
            "OkouMotion.kt",
            "import androidx.compose.animation.animateContentSize\n"
            "fun Modifier.okouAnimateContentSize() = animateContentSize()\n",
            module="core/ui",
        )
        self.main_source("Feature.kt", "fun Feature() { Modifier.okouAnimateContentSize() }\n")
        self.assert_findings(0)

    def test_rejects_raw_alert_dialog_and_allows_okou_confirmation_dialog(self) -> None:
        self.main_source(
            "BadDialog.kt",
            "import androidx.compose.material3.AlertDialog as RawDialog\n"
            "fun A() { AlertDialog(onDismissRequest = {}, confirmButton = {}) }\n"
            "fun B() { BasicAlertDialog(onDismissRequest = {}) {} }\n"
            "fun C() { `AlertDialog`(onDismissRequest = {}, confirmButton = {}) }\n",
        )
        self.main_source(
            "GoodDialog.kt",
            "fun D() { OkouConfirmationDialog(\"Title\", \"OK\", {}, {}) {} }\n"
            "fun E() { DatePickerDialog(onDismissRequest = {}, confirmButton = {}) {} }\n",
        )
        self.assert_all_findings(4, "OkouConfirmationDialog")

    def test_rejects_raw_converged_ui_primitives_outside_allowlists(self) -> None:
        self.main_source(
            "BadPrimitives.kt",
            "fun A() { CircularProgressIndicator() }\n"
            "fun B() { ModalBottomSheet(onDismissRequest = {}) {} }\n"
            "fun C() { DropdownMenu(expanded = true, onDismissRequest = {}) {} }\n"
            "fun D() { SegmentedListItem(onClick = {}) {} }\n"
            "fun E() { SnackbarHost(state) }\n"
            "fun F() { Toast.makeText(ctx, \"hi\", Toast.LENGTH_SHORT).show() }\n"
            "suspend fun G() { snackbar.showSnackbar(\"hi\") }\n",
        )
        self.assert_findings(
            8,
            "OkouCircularProgressIndicator",
            "SettingsSheet",
            "WorkspaceMenu",
            "OkouSegmentedItem",
            "WorkspaceFeedbackHost",
            "Android Toast",
            "showFeedbackAction",
        )

    def test_allows_converged_ui_primitives_in_allowlists_and_distinct_types(self) -> None:
        self.main_source(
            "OkouCircularProgressIndicator.kt",
            "fun OkouCircularProgressIndicator() { CircularProgressIndicator() }\n",
            module="core/ui",
        )
        self.main_source(
            "SettingsModal.kt",
            "fun SettingsSheet() { ModalBottomSheet(onDismissRequest = {}) {} }\n",
            module="core/ui",
        )
        self.main_source(
            "WorkspaceToolDirectoryRow.kt",
            "fun OkouSegmentedItem() { SegmentedListItem(onClick = {}) {} }\n",
            module="core/ui",
        )
        self.main_source(
            "WorkspaceFeedbackHost.kt",
            "fun WorkspaceFeedbackHost(s: SnackbarHostState) { SnackbarHost(s) }\n"
            "suspend fun SnackbarHostState.showFeedbackAction(m: String) { showSnackbar(m) }\n"
            "suspend fun SnackbarHostState.showFeedbackVisuals(v: SnackbarVisuals) { showSnackbar(v) }\n",
            module="core/ui",
        )
        self.main_source(
            "WorkspaceFeedback.kt",
            "suspend fun showUndo(s: SnackbarHostState) { s.showFeedbackVisuals(v) }\n",
        )
        self.main_source(
            "Feature.kt",
            "fun Feature(s: SnackbarHostState) {\n"
            "    OkouCircularProgressIndicator()\n"
            "    DropdownMenuPopup(expanded = false, onDismissRequest = {}) {}\n"
            "    ModalBottomSheetProperties()\n"
            "}\n",
        )
        self.assert_findings(0)

    def test_rejects_indeterminate_linear_progress_but_allows_determinate_and_wrapper(self) -> None:
        self.main_source(
            "ContentReadProgress.kt",
            "import androidx.compose.material3.LinearProgressIndicator\n"
            "fun OkouLinearProgressIndicator() { LinearProgressIndicator(Modifier) }\n",
            module="core/ui",
        )
        self.main_source(
            "Determinate.kt",
            "import androidx.compose.material3.LinearProgressIndicator\n"
            "fun UploadBar(pct: Float) {\n"
            "    LinearProgressIndicator(\n"
            "        progress = { pct },\n"
            "        modifier = Modifier.fillMaxWidth(),\n"
            "    )\n"
            "    LinearProgressIndicator({ pct }, Modifier.fillMaxWidth())\n"
            "}\n",
        )
        self.main_source(
            "Indeterminate.kt",
            "import androidx.compose.material3.LinearProgressIndicator as RawBar\n"
            "fun BadA() { LinearProgressIndicator() }\n"
            "fun BadB() { LinearProgressIndicator(Modifier.fillMaxWidth()) }\n"
            "fun BadC() { LinearProgressIndicator(modifier = Modifier, color = Red) }\n"
            "fun BadD() { `LinearProgressIndicator`(Modifier) }\n",
        )
        self.assert_all_findings(5, "OkouLinearProgressIndicator")

    def test_rejects_raw_outlined_text_fields_outside_okou_form_controls(self) -> None:
        self.main_source(
            "OkouFormControls.kt",
            "import androidx.compose.material3.OutlinedSecureTextField\n"
            "import androidx.compose.material3.OutlinedTextField\n"
            "fun OkouOutlinedTextField() { OutlinedTextField(state) }\n"
            "fun OkouOutlinedSecureTextField() { OutlinedSecureTextField(state) }\n",
            module="core/ui",
        )
        self.main_source(
            "GoodForm.kt",
            "import androidx.compose.material3.OutlinedTextFieldDefaults\n"
            "fun Good() {\n"
            "    val h = OutlinedTextFieldDefaults.MinHeight\n"
            "    OkouOutlinedTextField(state, label)\n"
            "    OkouOutlinedSecureTextField(state, label)\n"
            "}\n",
        )
        self.main_source(
            "BadForm.kt",
            "import androidx.compose.material3.OutlinedTextField as RawField\n"
            "fun BadA() { OutlinedTextField(state) }\n"
            "fun BadB() { OutlinedSecureTextField(state) }\n"
            "fun BadC() { `OutlinedTextField`(state) }\n",
        )
        self.main_source("OtherForm.kt", "fun BadD() { OutlinedSecureTextField(state) }\n", module="core/ui")
        self.assert_all_findings(5, "OkouOutlinedTextField")

    def test_rejects_raw_actions_and_shared_api_bypasses_in_main_sources(self) -> None:
        cases = (
            ("Button(onClick = {}) {}", "OkouActionButton"),
            ("FilledTonalButton(onClick = {}) {}", "OkouActionButton"),
            ("ElevatedButton(onClick = {}) {}", "OkouActionButton"),
            ("androidx.compose.material3.OutlinedButton(onClick = {}) {}", "OkouActionButton"),
            ("TextButton /* click */ (onClick = {}) {}", "OkouActionButton"),
            ("object : android.webkit.WebView(context) {}", "WebView"),
            ("SnackbarDuration.Indefinite", "WorkspaceFeedbackTimeout"),
            ("kotlinx.coroutines.runBlocking(Dispatchers.IO) {}", "runBlocking"),
            ("Json { ignoreUnknownKeys = true }", "OkouJson"),
            ("Json(OkouJson) { encodeDefaults = true }", "OkouJson"),
            ("Json(from = getJson()) { encodeDefaults = true }", "OkouJson"),
            ("Json(OkouJson, { encodeDefaults = true })", "OkouJson"),
            ("Json(builderAction = { encodeDefaults = true })", "OkouJson"),
            ("saved ?: Json { ignoreUnknownKeys = true }", "OkouJson"),
            ("JSONObject(raw)", "org.json"),
            ("org.json.JSONArray(raw)", "org.json"),
            ("android.text.format.DateUtils.formatDateTime(ctx, time, flags)", "LocalActivityDates"),
            ("DateUtils . getRelativeTimeSpanString(time)", "LocalActivityDates"),
            ("kotlin.io.println(value)", "println"),
            ('`TODO`("later")', "TODO"),
            ("runCatching { Instant.parse(value) }.getOrNull()", "Instant.parseOrNull"),
            ("runCatching {\n /* ISO */ kotlin.time.Instant . parse(value)\n}", "Instant.parseOrNull"),
        )
        for expression, message in cases:
            with self.subTest(expression=expression):
                self.write_source(
                    "feature/tasks/src/main/kotlin/Screen.kt", f"fun example() =\n    {expression}"
                )
                self.assert_findings(1, "Screen.kt:2:", message)

    def test_checks_template_expressions_but_not_their_literal_text(self) -> None:
        self.write_source(
            "app/src/main/kotlin/Message.kt",
            'val label = "Hi ${name ?: TODO()}"\n'
            'val date = """Parsed:\n'
            '${runCatching { Instant.parse(s) }.getOrNull()}"""\n'
            'val example = "Example: ${name.ifEmpty { "TODO()" }}"\n'
            'val escaped = "\\${println(1)}"\n'
            'val nested = "Result: ${values.map { "item ${JSONObject(it)}" }}"\n',
        )
        findings = MODULE.violations(self.root)
        self.assertEqual(3, len(findings), findings)
        for line, message in ((1, "TODO"), (3, "Instant.parseOrNull"), (6, "org.json")):
            self.assertTrue(any(f"Message.kt:{line}:" in item and message in item for item in findings))

    def test_observes_the_interpolation_prefix_of_each_string(self) -> None:
        self.write_source(
            "app/src/main/kotlin/Message.kt",
            'val text = $$"${Thread.sleep(1)} $${Thread.sleep(2)}"\n'
            'val raw = $$$"""${TODO()} $$${name.ifBlank { "TODO()" }}\n'
            '$${WebView(context)} $$${println(value)}"""\n',
        )
        findings = MODULE.violations(self.root)
        self.assertEqual(2, len(findings), findings)
        self.assertTrue(any("Message.kt:1:" in item and "Thread.sleep" in item for item in findings))
        self.assertTrue(any("Message.kt:3:" in item and "println" in item for item in findings))

    def test_quoted_identifiers_do_not_hide_calls_or_expose_words_as_code(self) -> None:
        self.write_source(
            "app/src/main/kotlin/Example.kt",
            "fun `example with runBlocking`() = Unit\n"
            "fun `doesn't block`() { `TODO`() }\n",
        )
        self.assert_findings(1, "Example.kt:2:", "TODO")

    def test_exceptions_are_scoped_to_the_exact_file_and_rule(self) -> None:
        for module, file, source in (
            ("core/ui", "WorkspaceFeedbackHost", "TextButton(onClick = {}) {}\nSnackbarDuration.Long"),
            ("core/markdown", "chat/ConversationHtmlPreview", "WebView(context)"),
            ("core/realtime", "chat/AblyRealtimeConnection", "runBlocking { work() }"),
            ("core/network", "api/OkouJson", "Json { ignoreUnknownKeys = true }"),
        ):
            self.main_source(f"{file}.kt", source, module=module)
        self.assert_findings(0)

        self.main_source("WorkspaceFeedbackHost.kt", "TextButton(onClick = {}) {}\nSnackbarDuration.Long")
        self.main_source("chat/ChatCacheStore.kt", "Json { encodeDefaults = true }")
        self.main_source(
            "api/OkouJson.kt",
            "Json {}\nrunBlocking {}\nWebView(ctx)\nJSONObject()",
            module="core/network",
        )
        self.assert_findings(
            6,
            "OkouActionButton",
            "SnackbarDuration",
            "OkouJson",
            "runBlocking",
            "WebView",
            "org.json",
        )

    def test_distinguishes_aliased_calls_from_type_references(self) -> None:
        self.write_source(
            "app/src/main/kotlin/Screen.kt",
            "import android.webkit.WebView as Browser\n"
            "import kotlinx.serialization.json.Json as Codec\n"
            "import androidx.compose.material3.Button as Action\n"
            "fun show(view: Browser, json: Codec) {\n"
            "    Action(onClick = {}) {}\n"
            "    Browser(context)\n"
            "    Codec { ignoreUnknownKeys = true }\n"
            "}\n",
        )
        self.assert_findings(3, "Screen.kt:5:", "Screen.kt:6:", "Screen.kt:7:")

    def test_allows_wrappers_type_references_normal_json_and_strict_parsing(self) -> None:
        self.write_source(
            "app/src/main/kotlin/Screen.kt",
            "import android.webkit.WebView\n"
            "import kotlinx.serialization.json.Json\n"
            "fun codec(): Json { return OkouJson }\n"
            "fun show(view: WebView) {\n"
            "    val role = Role.Button\n"
            "    OkouActionButton(label, onClick)\n"
            "    IconButton(onClick = {}) {}\n"
            "    Json.decodeFromString<Model>(raw)\n"
            "    val format = Syntax.Json\n"
            "    JsonObject(emptyMap())\n"
            "    Instant.parse(value)\n"
            "    runCatching { Instant.parseOrNull(value) }\n"
            "    // WebView(ctx) TODO() println() runBlocking {}\n"
            '    val label = "Button( SnackbarDuration Json { org.json.JSONArray"\n'
            "}\n"
            'enum class Syntax(val kind: String) { Json("json") }\n',
        )
        self.write_source("app/src/test/kotlin/ScreenTest.kt", "runBlocking { println(1) }")
        self.assert_findings(0)

    def test_checks_distribution_sources(self) -> None:
        for source in ("apk", "play"):
            self.write_source(f"app/src/{source}/kotlin/Update.kt", "runBlocking { }")
        self.assertEqual(2, len(MODULE.violations(self.root)))

    def test_rejects_raw_filter_chip_outside_workspace_filter_row(self) -> None:
        self.main_source(
            "designsystem/components/selectionandinput/OkouChip.kt",
            "import androidx.compose.material3.FilterChip\n"
            "fun OkouFilterChip() { FilterChip(selected = false, onClick = {}, label = {}) }\n",
            module="core/ui",
        )
        self.main_source(
            "GoodChip.kt",
            "import androidx.compose.material3.FilterChipDefaults\n"
            "fun Good() {\n"
            "    val size = FilterChipDefaults.IconSize\n"
            "    OkouFilterChip(selected = false, onClick = {}, label = {})\n"
            "}\n",
        )
        self.main_source(
            "BadChip.kt",
            "import androidx.compose.material3.FilterChip as RawChip\n"
            "fun BadA() { FilterChip(selected = false, onClick = {}, label = {}) }\n"
            "fun BadB() { `FilterChip`(selected = false, onClick = {}, label = {}) }\n",
        )
        self.main_source(
            "OtherChip.kt",
            "fun BadC() { FilterChip(selected = false, onClick = {}, label = {}) }\n",
            module="core/ui",
        )
        self.assert_all_findings(4, "OkouFilterChip")

    def test_rejects_raw_compose_dialog_outside_allowed_wrappers(self) -> None:
        for name in ("SettingsModal", "OkouConfirmationDialog"):
            self.main_source(
                f"{name}.kt",
                "import androidx.compose.ui.window.Dialog\n"
                f"fun {name}() {{ Dialog(onDismissRequest = {{}}) {{}} }}\n",
                module="core/ui",
            )
        self.main_source(
            "GoodDialogs.kt",
            "import androidx.compose.ui.window.DialogProperties\n"
            "fun Good() {\n"
            "    DatePickerDialog(onDismissRequest = {}, confirmButton = {}) {}\n"
            "    ModalLocalFileViewerDialog(onBack = {}) {}\n"
            "    SettingsModal(onDismiss = {}, fullScreen = true) {}\n"
            "}\n",
        )
        self.main_source(
            "BadDialogs.kt",
            "import androidx.compose.ui.window.Dialog as RawDialog\n"
            "import androidx.compose.ui.window.*\n"
            "fun BadA() { Dialog(onDismissRequest = {}) {} }\n"
            "fun BadB() { `Dialog`(onDismissRequest = {}) {} }\n",
        )
        self.main_source("OtherDialog.kt", "fun BadC() { Dialog(onDismissRequest = {}) {} }\n", module="core/ui")
        self.assert_all_findings(5, "SettingsModal")

    def test_rejects_unmanaged_coroutine_scopes_and_global_scope(self) -> None:
        self.main_source(
            "OkouApplication.kt",
            "class OkouApplication {\n"
            "    internal val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)\n"
            "}\n",
        )
        self.main_source(
            "GoodScopes.kt",
            "import kotlinx.coroutines.CoroutineScope\n"
            "class Consumer(private val scope: CoroutineScope) {\n"
            "    fun ui() {\n"
            "        val remembered = rememberCoroutineScope()\n"
            "        remembered.launch {}\n"
            "        scope.launch {}\n"
            "    }\n"
            "}\n",
        )
        self.assert_findings(0)
        self.main_source(
            "BadScopes.kt",
            "class Widget {\n"
            "    private val providerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)\n"
            "}\n"
            "fun BadA() { CoroutineScope(Dispatchers.IO).launch {} }\n"
            "fun BadB() { CoroutineScope(SupervisorJob() + Dispatchers.IO).async {} }\n"
            "fun BadC() { val leaked = CoroutineScope(Dispatchers.Default) }\n"
            "fun BadD() { GlobalScope.launch {} }\n",
        )
        findings = MODULE.violations(self.root)
        for line in (2, 4, 5, 6, 7):
            self.assertTrue(any(f"BadScopes.kt:{line}:" in item for item in findings), (line, findings))
        self.assertTrue(all("structured owner scope" in item for item in findings))

    def test_rejects_raw_collect_as_state_prefs_sleep_storage_switch_and_exported_receiver(
        self,
    ) -> None:
        self.main_source(
            "GoodRuntime.kt",
            "fun Good(ctx: Context, flow: StateFlow<Int>) {\n"
            "    val v = flow.collectAsStateWithLifecycle()\n"
            "    val dir = ctx.noBackupFilesDir\n"
            "    OkouSwitch(checked = true, enabled = true, interactionSource = src)\n"
            "    ContextCompat.registerReceiver(ctx, r, f, ContextCompat.RECEIVER_NOT_EXPORTED)\n"
            "}\n",
        )
        self.main_source(
            "SettingsRows.kt",
            "import androidx.compose.material3.Switch\n"
            "fun OkouSwitch() { Switch(checked = true, onCheckedChange = null) }\n",
            module="core/ui",
        )
        self.assert_findings(0)

        self.write_source(
            "app/src/apk/kotlin/ai/okou/android/AppUpdateHost.kt",
            "fun LegacyMigration(ctx: Context) { val dir = File(ctx.filesDir, \"updates\") }\n",
        )
        self.main_source(
            "BadRuntime.kt",
            "import androidx.compose.runtime.collectAsState as rawCollect\n"
            "import androidx.compose.material3.Switch as RawSwitch\n"
            "fun Bad(ctx: Context, flow: StateFlow<Int>, prefs: SharedPreferences) {\n"
            "    flow.collectAsState()\n"
            "    flow.collectAsState<Int>(0)\n"
            "    ctx.getSharedPreferences(\"p\", 0)\n"
            "    PreferenceManager.getDefaultSharedPreferences(ctx)\n"
            "    Thread.sleep(50)\n"
            "    ctx.openFileInput(\"a\")\n"
            "    ctx.openFileOutput(\"a\", 0)\n"
            "    ctx.getDir(\"d\", 0)\n"
            "    val d1 = ctx.filesDir\n"
            "    val d2 = ctx.getFilesDir()\n"
            "    Switch(checked = true, onCheckedChange = null)\n"
            "    ContextCompat.registerReceiver(ctx, r, f, ContextCompat.RECEIVER_EXPORTED)\n"
            "}\n",
        )
        self.assert_findings(
            16,
            "collectAsStateWithLifecycle",
            "DataStore",
            "delay()",
            "noBackupFilesDir",
            "OkouSwitch",
            "RECEIVER_NOT_EXPORTED",
        )

    def test_rejects_raw_show_snackbar_in_workspace_feedback(self) -> None:
        self.main_source("WorkspaceFeedback.kt", "suspend fun showUndo(s: SnackbarHostState) { s.showSnackbar(v) }\n")
        self.assert_findings(1, "showFeedbackVisuals")

    def test_rejects_raw_external_intents_and_deprecated_configuration_locale(self) -> None:
        self.main_source(
            "WebLinks.kt",
            "import androidx.browser.customtabs.CustomTabsIntent\n"
            "fun open(ctx: Context, uri: Uri) {\n"
            "    CustomTabsIntent.Builder().build().launchUrl(ctx, uri)\n"
            "    ctx.startActivity(Intent(Intent.ACTION_VIEW, uri))\n"
            "}\n",
            module="core/ui",
        )
        self.main_source(
            "artifacts/ArtifactOriginalShare.kt",
            "fun share() = Intent(Intent.ACTION_VIEW)\n",
            module="core/media",
        )
        self.main_source(
            "connectors/StravaNativeAuthorizer.kt",
            "fun strava(uri: Uri) = Intent(Intent.ACTION_VIEW, uri)\n",
            module="feature/connectors",
        )
        self.main_source(
            "GoodIntentsAndLocale.kt",
            "fun incoming(intent: Intent?): Boolean {\n"
            "    val locale = LocalConfiguration.current.locales[0]\n"
            "    return intent != null && intent.action == Intent.ACTION_VIEW && "
            "intent.action != android.content.Intent.ACTION_VIEW\n"
            "}\n",
        )
        self.assert_findings(0)

        self.main_source(
            "BadIntentsAndLocale.kt",
            "import androidx.browser.customtabs.CustomTabsIntent\n"
            "import androidx.browser.customtabs.*\n"
            "fun bad(uri: Uri) {\n"
            "    val a = Intent(Intent.ACTION_VIEW, uri)\n"
            "    val b = Intent(action = ACTION_VIEW)\n"
            "    val c = Intent().setAction(Intent.ACTION_VIEW)\n"
            "    val d = Intent().apply { action = Intent.ACTION_VIEW }\n"
            "    val e = Intent(android.content.Intent.ACTION_VIEW, uri)\n"
            "    val f = Intent().setAction(android.content.Intent.ACTION_VIEW)\n"
            "    val g = Intent().apply { action = android.content.Intent.ACTION_VIEW }\n"
            "    val h = CustomTabsIntent.Builder().build()\n"
            "    val locale = LocalConfiguration.current.locale\n"
            "}\n",
        )
        findings = MODULE.violations(self.root)
        self.assertEqual(11, len(findings))
        self.assertTrue(any("openWebLink" in item and "EXTERNAL_INTENT_ALLOWED" in item for item in findings))
        self.assertTrue(any("LocalConfiguration.current.locales[0]" in item for item in findings))

    def test_rejects_unaudited_infinite_animation_frame_loops_and_aliases(self) -> None:
        self.main_source(
            "DirectLoops.kt",
            "suspend fun BadA() { withInfiniteAnimationFrameMillis { it } }\n"
            "suspend fun BadB() { withInfiniteAnimationFrameNanos<Unit> { } }\n"
            "fun BadC() { rememberInfiniteTransition(label = \"spin\") }\n"
            "fun BadD() { val fn = ::withInfiniteAnimationFrameMillis }\n"
            "fun BadE() { `rememberInfiniteTransition`(label = \"escaped\") }\n",
        )
        self.main_source(
            "QualifiedLoops.kt",
            "suspend fun Q1() { androidx.compose.animation.core.withInfiniteAnimationFrameMillis { it } }\n"
            "suspend fun Q2() { androidx.compose.animation.core.withInfiniteAnimationFrameNanos { it } }\n"
            "fun Q3() { androidx.compose.animation.core.rememberInfiniteTransition(label = \"q\") }\n",
        )
        self.main_source(
            "AliasedLoops.kt",
            "import androidx.compose.animation.core.withInfiniteAnimationFrameMillis as frameMs\n"
            "import androidx.compose.animation.core.withInfiniteAnimationFrameNanos\n"
            "    as frameNs\n"
            "import androidx.compose.animation.core.rememberInfiniteTransition as animLoop\n"
            "suspend fun UseAliases(obj: Any) {\n"
            "    frameMs { it }\n"
            "    frameNs { it }\n"
            "    animLoop(label = \"alias\")\n"
            "    val ref = ::frameMs\n"
            "    val ignoredMember = obj.frameMs\n"
            "}\n",
        )
        # Same filename outside its allowlisted module/path must still be rejected.
        self.main_source(
            "designsystem/components/statusandfeedback/OkouShimmer.kt",
            "suspend fun UnlistedShimmer() { withInfiniteAnimationFrameMillis { it } }\n",
        )
        findings = MODULE.violations(self.root)
        self.assertEqual(16, len(findings), findings)
        for item in findings:
            self.assertIn("INFINITE_ANIMATION_ALLOWED", item)
            self.assertIn("rememberReducedMotion()", item)
            self.assertIn("delay()", item)
        for expected in (
            "DirectLoops.kt:1:",
            "DirectLoops.kt:2:",
            "DirectLoops.kt:3:",
            "DirectLoops.kt:4:",
            "DirectLoops.kt:5:",
            "QualifiedLoops.kt:1:",
            "QualifiedLoops.kt:2:",
            "QualifiedLoops.kt:3:",
            "AliasedLoops.kt:1:",
            "AliasedLoops.kt:2:",
            "AliasedLoops.kt:4:",
            "AliasedLoops.kt:6:",
            "AliasedLoops.kt:7:",
            "AliasedLoops.kt:8:",
            "AliasedLoops.kt:9:",
            "OkouShimmer.kt:1:",
        ):
            self.assertTrue(any(expected in item for item in findings), (expected, findings))
        self.assertFalse(any("AliasedLoops.kt:10:" in item for item in findings), findings)

    def test_allows_audited_infinite_animations_wildcards_comments_strings_and_non_matching_names(
        self,
    ) -> None:
        self.main_source(
            "chat/ChatRunningWave.kt",
            "import androidx.compose.animation.core.withInfiniteAnimationFrameNanos\n"
            "suspend fun Wave() { while (true) withInfiniteAnimationFrameNanos { it } }\n",
        )
        self.main_source(
            "designsystem/components/statusandfeedback/OkouShimmer.kt",
            "suspend fun Shimmer() { withInfiniteAnimationFrameMillis { it } }\n",
            module="core/ui",
        )
        self.main_source(
            "designsystem/components/statusandfeedback/OkouRunningSpinner.kt",
            "suspend fun Spinner() { withInfiniteAnimationFrameMillis { it } }\n",
            module="core/ui",
        )
        self.main_source(
            "designsystem/components/statusandfeedback/OkouLiveWaveform.kt",
            "suspend fun LiveWave() { withInfiniteAnimationFrameNanos { it } }\n",
            module="core/ui",
        )
        self.write_source(
            "app/src/debug/kotlin/ai/okou/android/designsystem/catalog/CatalogStatusAndFeedback.kt",
            "suspend fun Specimen() { withInfiniteAnimationFrameNanos { it } }\n",
        )
        self.main_source(
            "foryou/ForYouDeck.kt",
            "fun Deck() { rememberInfiniteTransition(label = \"deck\") }\n",
        )
        self.main_source(
            "designsystem/components/statusandfeedback/OkouLoadingMark.kt",
            "fun Mark() { rememberInfiniteTransition(label = \"mark\") }\n",
            module="core/ui",
        )
        self.main_source(
            "SafeAnimation.kt",
            "import androidx.compose.runtime.*\n"
            "import androidx.compose.animation.core.*\n"
            "// withInfiniteAnimationFrameMillis withInfiniteAnimationFrameNanos rememberInfiniteTransition\n"
            "/* nested /* rememberInfiniteTransition() */ withInfiniteAnimationFrameNanos {} */\n"
            'val s1 = "withInfiniteAnimationFrameMillis rememberInfiniteTransition"\n'
            'val s2 = """withInfiniteAnimationFrameNanos"""\n'
            "fun Safe(transition: InfiniteTransition) {\n"
            "    val spec = infiniteRepeatable<Float>(tween(100))\n"
            "    val a = myWithInfiniteAnimationFrameMillis()\n"
            "    val b = withInfiniteAnimationFrameNanosCompat()\n"
            "    val c = rememberInfiniteTransitionState()\n"
            "}\n",
        )
        self.write_source(
            "app/src/test/kotlin/ai/okou/android/AnimationTest.kt",
            "suspend fun test() {\n"
            "    withInfiniteAnimationFrameMillis { it }\n"
            "    withInfiniteAnimationFrameNanos { it }\n"
            "    rememberInfiniteTransition(label = \"test\")\n"
            "}\n",
        )
        self.assert_findings(0)

    def test_rejects_modifier_composed_and_allows_non_matching_identifiers_and_replacements(self) -> None:
        self.main_source(
            "GoodModifiers.kt",
            "import androidx.compose.ui.*\n"
            "// Modifier.composed { Modifier } import androidx.compose.ui.composed\n"
            "/* nested /* androidx.compose.ui.composed */ composed(\"k\") { Modifier } */\n"
            "data class ComposeState(val composed: Boolean)\n"
            "fun decomposed() = Unit\n"
            "fun recomposed(block: () -> Unit) = block()\n"
            "fun isComposed(): Boolean = true\n"
            "@Composable\n"
            "fun Modifier.goodChain(): Modifier {\n"
            '    val literal = "Modifier.composed { Modifier } import androidx.compose.ui.composed"\n'
            '    val raw = """composed("k") { Modifier }"""\n'
            "    val composed = isComposed()\n"
            "    if (composed) {\n"
            "        decomposed()\n"
            "        recomposed {}\n"
            "    }\n"
            "    return this\n"
            "}\n"
            "private class GoodNode : Modifier.Node()\n",
        )
        self.write_source(
            "app/src/test/kotlin/ai/okou/android/ComposedModifierTest.kt",
            "import androidx.compose.ui.composed\n"
            "fun Modifier.testOnly(): Modifier = composed { Modifier }\n",
        )
        self.assert_findings(0)

        self.main_source(
            "BadDirectAndKeyed.kt",
            "import androidx.compose.ui.composed\n"
            "fun Modifier.a(): Modifier = Modifier.composed { Modifier }\n"
            "fun Modifier.b(): Modifier = composed { Modifier }\n"
            "fun Modifier.c(): Modifier = Modifier.`composed` { Modifier }\n"
            "fun Modifier.d(): Modifier = Modifier.composed /* inline */ (\n"
            "    \"myKey\",\n"
            "    1,\n"
            ") { Modifier }\n"
            "fun Modifier.e(): Modifier = composed(inspectorInfo = {}, factory = { Modifier })\n"
            "val template = \"${Modifier.composed { Modifier }}\"\n",
        )
        self.main_source(
            "BadAliasedImport.kt",
            "import androidx.compose.ui.composed as customComposed\n"
            "import androidx . compose . ui . `composed` as spacedComposed\n"
            "fun Modifier.aliased(): Modifier = customComposed { Modifier }\n",
        )
        self.main_source(
            "BadQualified.kt",
            "fun Modifier.q1(): Modifier = androidx.compose.ui.composed { Modifier }\n"
            "fun Modifier.q2(): Modifier = androidx.compose.ui.composed(\"k\", 1) { Modifier }\n"
            "fun Modifier.q3(): Modifier = androidx.compose.ui.`composed` { Modifier }\n",
        )
        self.main_source(
            "BadWildcard.kt",
            "import androidx.compose.ui.*\n"
            "fun Modifier.w1(): Modifier = composed { Modifier }\n"
            "fun Modifier.w2(): Modifier = Modifier.composed(\"k\") { Modifier }\n",
        )
        findings = MODULE.violations(self.root)
        self.assertEqual(14, len(findings), findings)
        expected_locations = (
            "BadDirectAndKeyed.kt:1:",
            "BadDirectAndKeyed.kt:2:",
            "BadDirectAndKeyed.kt:3:",
            "BadDirectAndKeyed.kt:4:",
            "BadDirectAndKeyed.kt:5:",
            "BadDirectAndKeyed.kt:9:",
            "BadDirectAndKeyed.kt:10:",
            "BadAliasedImport.kt:1:",
            "BadAliasedImport.kt:2:",
            "BadQualified.kt:1:",
            "BadQualified.kt:2:",
            "BadQualified.kt:3:",
            "BadWildcard.kt:2:",
            "BadWildcard.kt:3:",
        )
        for location in expected_locations:
            self.assertTrue(any(location in item for item in findings), (location, findings))
        for item in findings:
            self.assertIn("Modifier.Node", item)
            self.assertIn("@Composable fun Modifier.*", item)
            self.assertIn("Modifier.composed", item)

    def test_reports_stale_and_missing_allowlist_entries_including_custom_matchers(self) -> None:
        active_back = Path("core/ui/src/main/kotlin/ai/okou/android/DestinationLifecycle.kt")
        stale_back = Path("app/src/main/kotlin/ai/okou/android/StaleBack.kt")
        missing_back = Path("app/src/main/kotlin/ai/okou/android/MissingBack.kt")
        active_json = Path("core/network/src/main/kotlin/ai/okou/android/api/OkouJson.kt")
        stale_json = Path("app/src/main/kotlin/ai/okou/android/StaleJson.kt")
        stale_progress = Path("core/ui/src/main/kotlin/ai/okou/android/ContentReadProgress.kt")

        self.write_source(str(active_back), "fun Back() { BackHandler {} }\n")
        self.write_source(str(stale_back), "fun Clean() { LiveDestinationBackHandler {} }\n")
        self.write_source(str(active_json), "val OkouJson = Json { ignoreUnknownKeys = true }\n")
        self.write_source(str(stale_json), "fun parse(raw: String) = Json.parseToJsonElement(raw)\n")
        self.write_source(
            str(stale_progress),
            "fun Bar(p: Float) { LinearProgressIndicator(progress = { p }) }\n",
        )

        custom_rules = (
            (
                MODULE.re.compile(r"\bBackHandler\b"),
                frozenset({active_back, stale_back, missing_back}),
                "use LiveDestinationBackHandler",
                "BACK_HANDLER_ALLOWED",
            ),
        )
        with (
            mock.patch.object(MODULE, "RULES", custom_rules),
            mock.patch.object(MODULE, "JSON_BUILDER_ALLOWED", frozenset({active_json, stale_json})),
            mock.patch.object(MODULE, "LINEAR_PROGRESS_ALLOWED", frozenset({stale_progress})),
        ):
            self.assertEqual([], MODULE.violations(self.root))
            stale_findings = MODULE.violations(self.root, check_stale_allowlists=True)

        self.assertEqual(4, len(stale_findings), stale_findings)
        for expected in (
            f"{stale_back}: unused BACK_HANDLER_ALLOWED",
            f"{missing_back}: unused BACK_HANDLER_ALLOWED",
            f"{stale_json}: unused JSON_BUILDER_ALLOWED",
            f"{stale_progress}: unused LINEAR_PROGRESS_ALLOWED",
        ):
            self.assertTrue(any(expected in item for item in stale_findings), (expected, stale_findings))

    def test_allowlist_registry_covers_all_allowlisted_rules_with_unique_names(self) -> None:
        registry = MODULE.allowlist_registry()
        names = [name for name, _ in registry]
        self.assertEqual(len(names), len(set(names)), names)
        self.assertIn("JSON_BUILDER_ALLOWED", names)
        self.assertIn("LINEAR_PROGRESS_ALLOWED", names)
        for _, allowed, _, allowlist_name in MODULE.RULES:
            if allowed:
                self.assertIn(allowlist_name, names)
            else:
                self.assertIsNone(allowlist_name)

    def test_rejects_removed_allowlist_entries(self) -> None:
        self.main_source("chat/ChatListScreen.kt", "fun Screen() { Button(onClick = {}) {} }\n")
        self.main_source("chat/VoicePlayback.kt", "suspend fun V() { withInfiniteAnimationFrameMillis { it } }\n")
        self.main_source("WorkspaceFeedback.kt", "val d = SnackbarDuration.Short\n")
        self.main_source("WorkspaceFilterRow.kt", "fun F() { FilterChip(false, {}, {}) }\n", module="core/ui")
        self.main_source(
            "auth/ClerkAuthentication.kt",
            "class ClerkAuthentication { val s = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }\n",
            module="core/auth",
        )
        self.assert_findings(
            5,
            "ChatListScreen.kt:1:",
            "VoicePlayback.kt:1:",
            "WorkspaceFeedback.kt:1:",
            "WorkspaceFilterRow.kt:1:",
            "ClerkAuthentication.kt:1:",
        )


if __name__ == "__main__":
    unittest.main()
