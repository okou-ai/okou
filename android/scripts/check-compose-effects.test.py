#!/usr/bin/env python3
"""Unit tests for check-compose-effects.py."""

import importlib.util
import tempfile
import unittest
from pathlib import Path


SCRIPT_PATH = Path(__file__).resolve().with_name("check-compose-effects.py")
SPEC = importlib.util.spec_from_file_location("check_compose_effects", SCRIPT_PATH)
assert SPEC is not None and SPEC.loader is not None
MODULE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MODULE)


class CheckComposeEffectsTest(unittest.TestCase):
    def write_source(self, root: Path, relative: str, content: str) -> None:
        target = root / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content)

    def test_repo_passes_audit(self) -> None:
        android_root = Path(__file__).resolve().parent.parent
        self.assertEqual([], MODULE.violations(android_root))

    def test_rejects_raw_back_handler_outside_allowlist(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/Example.kt",
                "import androidx.activity.compose.BackHandler as RawBack\n"
                "fun Screen() { androidx.activity.compose.BackHandler {} }\n",
            )
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/DestinationLifecycle.kt",
                "fun LegacyBoundary() { BackHandler {} }\n",
            )
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/SettingsModal.kt",
                "fun LegacyModal() { BackHandler {} }\n",
            )
            findings = MODULE.violations(root)
            self.assertEqual(4, len(findings))
            self.assertTrue(all("LiveDestinationBackHandler" in item for item in findings))

    def test_allows_raw_back_handler_in_boundary_files_and_named_wrappers(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
                "core/ui/src/main/kotlin/ai/okou/android/DestinationLifecycle.kt",
                "import androidx.activity.compose.BackHandler\n"
                "fun LiveDestinationBackHandler() { BackHandler {} }\n",
            )
            self.write_source(
                root,
                "core/ui/src/main/kotlin/ai/okou/android/SettingsModal.kt",
                "import androidx.activity.compose.BackHandler\n"
                "fun Modal() { BackHandler {} }\n",
            )
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/Feature.kt",
                "fun Feature() { LiveDestinationBackHandler {} }\n",
            )
            self.assertEqual([], MODULE.violations(root))

    def test_rejects_raw_navigation_back_handler_outside_allowlist(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
                "core/ui/src/main/kotlin/ai/okou/android/OkouNavDisplay.kt",
                "import androidx.navigationevent.compose.NavigationBackHandler\n"
                "fun Host() { NavigationBackHandler(state, onBackCompleted = {}) }\n",
            )
            self.write_source(
                root,
                "core/ui/src/main/kotlin/ai/okou/android/WorkspaceToolbarChrome.kt",
                "import androidx.navigationevent.compose.NavigationBackHandler\n"
                "fun Menu() { NavigationBackHandler(state, onBackCompleted = {}) }\n",
            )
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/WorkspaceToolbar.kt",
                "fun LegacyMenu() { NavigationBackHandler(state, onBackCompleted = {}) }\n",
            )
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/ExampleNavBack.kt",
                "import androidx.navigationevent.compose.*\n"
                "fun Screen() { NavigationBackHandler(state, onBackCompleted = {}) }\n",
            )
            findings = MODULE.violations(root)
            self.assertEqual(3, len(findings))
            self.assertTrue(all("NavigationBackHandler" in item for item in findings))

    def test_rejects_started_lifecycle_apis_outside_allowlist(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/BadLifecycle.kt",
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
            self.write_source(
                root,
                "core/markdown/src/main/kotlin/ai/okou/android/chat/ConversationMarkdownTime.kt",
                "fun DuplicateTime() { LifecycleStartEffect(Unit) { onStopOrDispose {} } }\n",
            )
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/chat/ConversationMarkdownTime.kt",
                "fun LegacyTime() { LifecycleStartEffect(Unit) { onStopOrDispose {} } }\n",
            )
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/LocalActivityDates.kt",
                "fun LegacyDates() { LifecycleStartEffect(Unit) { onStopOrDispose {} } }\n",
            )
            self.write_source(
                root,
                "feature/connectors/src/main/kotlin/ai/okou/android/connectors/ConnectorAccountPolicyRow.kt",
                "fun LegacyPolicy() { LifecycleStartEffect(Unit) { onStopOrDispose {} } }\n",
            )
            self.write_source(
                root,
                "feature/connectors/src/main/kotlin/ai/okou/android/connectors/ConnectorPermissionsScreen.kt",
                "suspend fun LegacyPerms(l: Lifecycle) { l.repeatOnLifecycle(Lifecycle.State.STARTED) {} }\n",
            )
            self.write_source(
                root,
                "feature/connectors/src/main/kotlin/ai/okou/android/connectors/ConnectorExpiryClock.kt",
                "suspend fun LegacyClock(l: Lifecycle) { l.repeatOnLifecycle(Lifecycle.State.STARTED) {} }\n",
            )
            findings = MODULE.violations(root)
            self.assertEqual(11, len(findings))
            self.assertTrue(all("Lifecycle.State.RESUMED" in item for item in findings))

    def test_allows_started_lifecycle_apis_in_local_only_allowlist(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/chat/ChatRunningWave.kt",
                "fun Wave() { LifecycleStartEffect(Unit) { onStopOrDispose {} } }\n",
            )
            self.write_source(
                root,
                "core/realtime/src/main/kotlin/ai/okou/android/chat/WorkspaceRealtimeLifecycle.kt",
                "fun Foreground(l: Lifecycle) { l.currentState.isAtLeast(Lifecycle.State.STARTED) }\n",
            )
            self.write_source(
                root,
                "core/ui/src/main/kotlin/ai/okou/android/LocalActivityDates.kt",
                "fun Dates() { LifecycleStartEffect(Unit) { onStopOrDispose {} } }\n",
            )
            self.assertEqual([], MODULE.violations(root))

    def test_rejects_retired_interactive_lifecycle_start_effect(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
                "core/ui/src/main/kotlin/ai/okou/android/DestinationLifecycle.kt",
                "fun InteractiveLifecycleStartEffect() {}\n",
            )
            findings = MODULE.violations(root)
            self.assertEqual(1, len(findings))
            self.assertIn("retired", findings[0])

    def test_rejects_unaudited_coil_loaders_and_wildcard_imports(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/NewAvatar.kt",
                "import coil3.compose.*\n"
                "fun Avatar() { AsyncImage(model = null, contentDescription = null) }\n"
                "fun P() { rememberAsyncImagePainter(null) }\n"
                "fun S() { SubcomposeAsyncImage(model = null, contentDescription = null) }\n",
            )
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/connectors/ConnectorIcon.kt",
                "fun LegacyIcon() { AsyncImage(model = null, contentDescription = null) }\n",
            )
            self.write_source(
                root,
                "feature/connectors/src/main/kotlin/ai/okou/android/connectors/ConnectorIcon.kt",
                "fun Icon() { AsyncImage(model = null, contentDescription = null) }\n",
            )
            self.write_source(
                root,
                "feature/connectors/src/main/kotlin/ai/okou/android/connectors/CustomConnectorIcon.kt",
                "fun CustomIcon() { AsyncImage(model = null, contentDescription = null) }\n",
            )
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/artifacts/ArtifactImageViewer.kt",
                "fun LegacyImage() { AsyncImage(model = null, contentDescription = null) }\n",
            )
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/artifacts/ArtifactVideoViewer.kt",
                "fun LegacyVideo() { AsyncImage(model = null, contentDescription = null) }\n",
            )
            self.write_source(
                root,
                "core/media/src/main/kotlin/ai/okou/android/artifacts/ArtifactImageViewer.kt",
                "fun ImageViewer() { AsyncImage(model = null, contentDescription = null) }\n",
            )
            self.write_source(
                root,
                "core/media/src/main/kotlin/ai/okou/android/artifacts/ArtifactVideoViewer.kt",
                "fun VideoViewer() { AsyncImage(model = null, contentDescription = null) }\n",
            )
            findings = MODULE.violations(root)
            self.assertEqual(7, len(findings))

    def test_ignores_comments_strings_and_tests_but_strips_backticks(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/Safe.kt",
                "// BackHandler LifecycleStartEffect AsyncImage InteractiveLifecycleStartEffect\n"
                "/* nested /* repeatOnLifecycle(Lifecycle.State.STARTED) */ ON_START */\n"
                'val a = "BackHandler AsyncImage"\n'
                'val b = """LifecycleStartEffect SubcomposeAsyncImage"""\n',
            )
            self.write_source(
                root,
                "app/src/test/kotlin/ai/okou/android/SomeTest.kt",
                "fun test() { BackHandler {}; AsyncImage(null, null) }\n",
            )
            self.assertEqual([], MODULE.violations(root))
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/Backtick.kt",
                'val quoted = """ends with quote""""\n'
                "fun sneak() { `BackHandler` {} }\n",
            )
            findings = MODULE.violations(root)
            self.assertEqual(1, len(findings))
            self.assertIn("Backtick.kt:2", findings[0])

    def test_rejects_raw_animate_content_size_outside_okou_motion(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/BadMotion.kt",
                "import androidx.compose.animation.animateContentSize as rawSize\n"
                "fun BoxA() { Modifier.animateContentSize() }\n"
                "fun BoxB() { Modifier.`animateContentSize`() }\n",
            )
            self.write_source(
                root,
                "core/ui/src/main/kotlin/ai/okou/android/Other.kt",
                "fun BoxC() { Modifier.animateContentSize() }\n",
            )
            findings = MODULE.violations(root)
            self.assertEqual(4, len(findings))
            self.assertTrue(all("okouAnimateContentSize" in item for item in findings))

    def test_allows_animate_content_size_in_okou_motion_and_wrapper_callers(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
                "core/ui/src/main/kotlin/ai/okou/android/OkouMotion.kt",
                "import androidx.compose.animation.animateContentSize\n"
                "fun Modifier.okouAnimateContentSize() = animateContentSize()\n",
            )
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/Feature.kt",
                "fun Feature() { Modifier.okouAnimateContentSize() }\n",
            )
            self.assertEqual([], MODULE.violations(root))

    def test_rejects_raw_alert_dialog_and_allows_okou_confirmation_dialog(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/BadDialog.kt",
                "import androidx.compose.material3.AlertDialog as RawDialog\n"
                "fun A() { AlertDialog(onDismissRequest = {}, confirmButton = {}) }\n"
                "fun B() { BasicAlertDialog(onDismissRequest = {}) {} }\n"
                "fun C() { `AlertDialog`(onDismissRequest = {}, confirmButton = {}) }\n",
            )
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/GoodDialog.kt",
                "fun D() { OkouConfirmationDialog(\"Title\", \"OK\", {}, {}) {} }\n"
                "fun E() { DatePickerDialog(onDismissRequest = {}, confirmButton = {}) {} }\n",
            )
            findings = MODULE.violations(root)
            self.assertEqual(4, len(findings))
            self.assertTrue(all("OkouConfirmationDialog" in item for item in findings))

    def test_rejects_raw_converged_ui_primitives_outside_allowlists(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/BadPrimitives.kt",
                "fun A() { CircularProgressIndicator() }\n"
                "fun B() { ModalBottomSheet(onDismissRequest = {}) {} }\n"
                "fun C() { DropdownMenu(expanded = true, onDismissRequest = {}) {} }\n"
                "fun D() { SegmentedListItem(onClick = {}) {} }\n"
                "fun E() { SnackbarHost(state) }\n"
                "fun F() { Toast.makeText(ctx, \"hi\", Toast.LENGTH_SHORT).show() }\n"
                "suspend fun G() { snackbar.showSnackbar(\"hi\") }\n",
            )
            findings = MODULE.violations(root)
            self.assertEqual(8, len(findings))
            self.assertTrue(any("OkouCircularProgressIndicator" in item for item in findings))
            self.assertTrue(any("SettingsSheet" in item for item in findings))
            self.assertTrue(any("WorkspaceMenu" in item for item in findings))
            self.assertTrue(any("OkouSegmentedItem" in item for item in findings))
            self.assertTrue(any("WorkspaceFeedbackHost" in item for item in findings))
            self.assertTrue(any("Android Toast" in item for item in findings))
            self.assertTrue(any("showFeedbackAction" in item for item in findings))

    def test_allows_converged_ui_primitives_in_allowlists_and_distinct_types(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
                "core/ui/src/main/kotlin/ai/okou/android/OkouCircularProgressIndicator.kt",
                "fun OkouCircularProgressIndicator() { CircularProgressIndicator() }\n",
            )
            self.write_source(
                root,
                "core/ui/src/main/kotlin/ai/okou/android/SettingsModal.kt",
                "fun SettingsSheet() { ModalBottomSheet(onDismissRequest = {}) {} }\n",
            )
            self.write_source(
                root,
                "core/ui/src/main/kotlin/ai/okou/android/WorkspaceToolDirectoryRow.kt",
                "fun OkouSegmentedItem() { SegmentedListItem(onClick = {}) {} }\n",
            )
            self.write_source(
                root,
                "core/ui/src/main/kotlin/ai/okou/android/WorkspaceFeedbackHost.kt",
                "fun WorkspaceFeedbackHost(s: SnackbarHostState) { SnackbarHost(s) }\n"
                "suspend fun SnackbarHostState.showFeedbackAction(m: String) { showSnackbar(m) }\n"
                "suspend fun SnackbarHostState.showFeedbackVisuals(v: SnackbarVisuals) { showSnackbar(v) }\n",
            )
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/WorkspaceFeedback.kt",
                "suspend fun showUndo(s: SnackbarHostState) { s.showFeedbackVisuals(v) }\n",
            )
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/Feature.kt",
                "fun Feature(s: SnackbarHostState) {\n"
                "    OkouCircularProgressIndicator()\n"
                "    DropdownMenuPopup(expanded = false, onDismissRequest = {}) {}\n"
                "    ModalBottomSheetProperties()\n"
                "}\n",
            )
            self.assertEqual([], MODULE.violations(root))

    def test_rejects_indeterminate_linear_progress_but_allows_determinate_and_wrapper(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
                "core/ui/src/main/kotlin/ai/okou/android/ContentReadProgress.kt",
                "import androidx.compose.material3.LinearProgressIndicator\n"
                "fun OkouLinearProgressIndicator() { LinearProgressIndicator(Modifier) }\n",
            )
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/Determinate.kt",
                "import androidx.compose.material3.LinearProgressIndicator\n"
                "fun UploadBar(pct: Float) {\n"
                "    LinearProgressIndicator(\n"
                "        progress = { pct },\n"
                "        modifier = Modifier.fillMaxWidth(),\n"
                "    )\n"
                "    LinearProgressIndicator({ pct }, Modifier.fillMaxWidth())\n"
                "}\n",
            )
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/Indeterminate.kt",
                "import androidx.compose.material3.LinearProgressIndicator as RawBar\n"
                "fun BadA() { LinearProgressIndicator() }\n"
                "fun BadB() { LinearProgressIndicator(Modifier.fillMaxWidth()) }\n"
                "fun BadC() { LinearProgressIndicator(modifier = Modifier, color = Red) }\n"
                "fun BadD() { `LinearProgressIndicator`(Modifier) }\n",
            )
            findings = MODULE.violations(root)
            self.assertEqual(5, len(findings))
            self.assertTrue(all("OkouLinearProgressIndicator" in item for item in findings))

    def test_rejects_raw_outlined_text_fields_outside_okou_form_controls(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
                "core/ui/src/main/kotlin/ai/okou/android/OkouFormControls.kt",
                "import androidx.compose.material3.OutlinedSecureTextField\n"
                "import androidx.compose.material3.OutlinedTextField\n"
                "fun OkouOutlinedTextField() { OutlinedTextField(state) }\n"
                "fun OkouOutlinedSecureTextField() { OutlinedSecureTextField(state) }\n",
            )
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/GoodForm.kt",
                "import androidx.compose.material3.OutlinedTextFieldDefaults\n"
                "fun Good() {\n"
                "    val h = OutlinedTextFieldDefaults.MinHeight\n"
                "    OkouOutlinedTextField(state, label)\n"
                "    OkouOutlinedSecureTextField(state, label)\n"
                "}\n",
            )
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/BadForm.kt",
                "import androidx.compose.material3.OutlinedTextField as RawField\n"
                "fun BadA() { OutlinedTextField(state) }\n"
                "fun BadB() { OutlinedSecureTextField(state) }\n"
                "fun BadC() { `OutlinedTextField`(state) }\n",
            )
            self.write_source(
                root,
                "core/ui/src/main/kotlin/ai/okou/android/OtherForm.kt",
                "fun BadD() { OutlinedSecureTextField(state) }\n",
            )
            findings = MODULE.violations(root)
            self.assertEqual(5, len(findings))
            self.assertTrue(all("OkouOutlinedTextField" in item for item in findings))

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
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for expression, message in cases:
                with self.subTest(expression=expression):
                    self.write_source(
                        root, "feature/tasks/src/main/kotlin/Screen.kt", f"fun example() =\n    {expression}"
                    )
                    findings = MODULE.violations(root)
                    self.assertEqual(1, len(findings), findings)
                    self.assertIn("Screen.kt:2:", findings[0])
                    self.assertIn(message, findings[0])

    def test_checks_template_expressions_but_not_their_literal_text(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
                "app/src/main/kotlin/Message.kt",
                'val label = "Hi ${name ?: TODO()}"\n'
                'val date = """Parsed:\n'
                '${runCatching { Instant.parse(s) }.getOrNull()}"""\n'
                'val example = "Example: ${name.ifEmpty { "TODO()" }}"\n'
                'val escaped = "\\${println(1)}"\n'
                'val nested = "Result: ${values.map { "item ${JSONObject(it)}" }}"\n',
            )
            findings = MODULE.violations(root)
            self.assertEqual(3, len(findings), findings)
            for line, message in ((1, "TODO"), (3, "Instant.parseOrNull"), (6, "org.json")):
                self.assertTrue(any(f"Message.kt:{line}:" in item and message in item for item in findings))

    def test_observes_the_interpolation_prefix_of_each_string(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
                "app/src/main/kotlin/Message.kt",
                'val text = $$"${Thread.sleep(1)} $${Thread.sleep(2)}"\n'
                'val raw = $$$"""${TODO()} $$${name.ifBlank { "TODO()" }}\n'
                '$${WebView(context)} $$${println(value)}"""\n',
            )
            findings = MODULE.violations(root)
            self.assertEqual(2, len(findings), findings)
            self.assertTrue(any("Message.kt:1:" in item and "Thread.sleep" in item for item in findings))
            self.assertTrue(any("Message.kt:3:" in item and "println" in item for item in findings))

    def test_quoted_identifiers_do_not_hide_calls_or_expose_words_as_code(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
                "app/src/main/kotlin/Example.kt",
                "fun `example with runBlocking`() = Unit\n"
                "fun `doesn't block`() { `TODO`() }\n",
            )
            findings = MODULE.violations(root)
            self.assertEqual(1, len(findings), findings)
            self.assertIn("Example.kt:2:", findings[0])
            self.assertIn("TODO", findings[0])

    def test_exceptions_are_scoped_to_the_exact_file_and_rule(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for module, file, source in (
                ("core/ui", "WorkspaceFeedbackHost", "TextButton(onClick = {}) {}\nSnackbarDuration.Long"),
                ("core/markdown", "chat/ConversationHtmlPreview", "WebView(context)"),
                ("core/realtime", "chat/AblyRealtimeConnection", "runBlocking { work() }"),
                ("core/network", "api/OkouJson", "Json { ignoreUnknownKeys = true }"),
                ("app", "chat/ChatCacheStore", "Json { encodeDefaults = true }"),
            ):
                self.write_source(root, f"{module}/src/main/kotlin/ai/okou/android/{file}.kt", source)
            self.assertEqual([], MODULE.violations(root))

            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/WorkspaceFeedbackHost.kt",
                "TextButton(onClick = {}) {}\nSnackbarDuration.Long",
            )
            self.write_source(
                root,
                "core/network/src/main/kotlin/ai/okou/android/api/OkouJson.kt",
                "Json {}\nrunBlocking {}\nWebView(ctx)\nJSONObject()",
            )
            findings = MODULE.violations(root)
            self.assertEqual(5, len(findings))
            for message in ("OkouActionButton", "SnackbarDuration", "runBlocking", "WebView", "org.json"):
                self.assertTrue(any(message in item for item in findings))

    def test_distinguishes_aliased_calls_from_type_references(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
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
            findings = MODULE.violations(root)
            self.assertEqual(3, len(findings))
            for line in (5, 6, 7):
                self.assertTrue(any(f"Screen.kt:{line}:" in item for item in findings))

    def test_allows_wrappers_type_references_normal_json_and_strict_parsing(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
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
            self.write_source(root, "app/src/test/kotlin/ScreenTest.kt", "runBlocking { println(1) }")
            self.assertEqual([], MODULE.violations(root))

    def test_checks_distribution_sources(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for source in ("apk", "play"):
                self.write_source(root, f"app/src/{source}/kotlin/Update.kt", "runBlocking { }")
            self.assertEqual(2, len(MODULE.violations(root)))

    def test_rejects_raw_filter_chip_outside_workspace_filter_row(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
                "core/ui/src/main/kotlin/ai/okou/android/designsystem/components/selectionandinput/OkouChip.kt",
                "import androidx.compose.material3.FilterChip\n"
                "fun OkouFilterChip() { FilterChip(selected = false, onClick = {}, label = {}) }\n",
            )
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/GoodChip.kt",
                "import androidx.compose.material3.FilterChipDefaults\n"
                "fun Good() {\n"
                "    val size = FilterChipDefaults.IconSize\n"
                "    OkouFilterChip(selected = false, onClick = {}, label = {})\n"
                "}\n",
            )
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/BadChip.kt",
                "import androidx.compose.material3.FilterChip as RawChip\n"
                "fun BadA() { FilterChip(selected = false, onClick = {}, label = {}) }\n"
                "fun BadB() { `FilterChip`(selected = false, onClick = {}, label = {}) }\n",
            )
            self.write_source(
                root,
                "core/ui/src/main/kotlin/ai/okou/android/OtherChip.kt",
                "fun BadC() { FilterChip(selected = false, onClick = {}, label = {}) }\n",
            )
            findings = MODULE.violations(root)
            self.assertEqual(4, len(findings))
            self.assertTrue(all("OkouFilterChip" in item for item in findings))

    def test_rejects_raw_compose_dialog_outside_allowed_wrappers(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
                "core/ui/src/main/kotlin/ai/okou/android/SettingsModal.kt",
                "import androidx.compose.ui.window.Dialog\n"
                "fun SettingsModal() { Dialog(onDismissRequest = {}) {} }\n",
            )
            self.write_source(
                root,
                "core/ui/src/main/kotlin/ai/okou/android/OkouConfirmationDialog.kt",
                "import androidx.compose.ui.window.Dialog\n"
                "fun OkouConfirmationDialog() { Dialog(onDismissRequest = {}) {} }\n",
            )
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/GoodDialogs.kt",
                "import androidx.compose.ui.window.DialogProperties\n"
                "fun Good() {\n"
                "    DatePickerDialog(onDismissRequest = {}, confirmButton = {}) {}\n"
                "    ModalLocalFileViewerDialog(onBack = {}) {}\n"
                "    SettingsModal(onDismiss = {}, fullScreen = true) {}\n"
                "}\n",
            )
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/BadDialogs.kt",
                "import androidx.compose.ui.window.Dialog as RawDialog\n"
                "import androidx.compose.ui.window.*\n"
                "fun BadA() { Dialog(onDismissRequest = {}) {} }\n"
                "fun BadB() { `Dialog`(onDismissRequest = {}) {} }\n",
            )
            self.write_source(
                root,
                "core/ui/src/main/kotlin/ai/okou/android/OtherDialog.kt",
                "fun BadC() { Dialog(onDismissRequest = {}) {} }\n",
            )
            findings = MODULE.violations(root)
            self.assertEqual(5, len(findings))
            self.assertTrue(all("SettingsModal" in item for item in findings))

    def test_rejects_unmanaged_coroutine_scopes_and_global_scope(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/OkouApplication.kt",
                "class OkouApplication {\n"
                "    internal val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)\n"
                "}\n",
            )
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/GoodScopes.kt",
                "import kotlinx.coroutines.CoroutineScope\n"
                "class Consumer(private val scope: CoroutineScope) {\n"
                "    fun ui() {\n"
                "        val remembered = rememberCoroutineScope()\n"
                "        remembered.launch {}\n"
                "        scope.launch {}\n"
                "    }\n"
                "}\n",
            )
            self.assertEqual([], MODULE.violations(root))
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/BadScopes.kt",
                "class Widget {\n"
                "    private val providerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)\n"
                "}\n"
                "fun BadA() { CoroutineScope(Dispatchers.IO).launch {} }\n"
                "fun BadB() { CoroutineScope(SupervisorJob() + Dispatchers.IO).async {} }\n"
                "fun BadC() { val leaked = CoroutineScope(Dispatchers.Default) }\n"
                "fun BadD() { GlobalScope.launch {} }\n",
            )
            findings = MODULE.violations(root)
            self.assertTrue(any("BadScopes.kt:2:" in item for item in findings))
            self.assertTrue(any("BadScopes.kt:4:" in item for item in findings))
            self.assertTrue(any("BadScopes.kt:5:" in item for item in findings))
            self.assertTrue(any("BadScopes.kt:6:" in item for item in findings))
            self.assertTrue(any("BadScopes.kt:7:" in item for item in findings))
            self.assertTrue(all("structured owner scope" in item for item in findings))

    def test_rejects_raw_collect_as_state_prefs_sleep_storage_switch_and_exported_receiver(
        self,
    ) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/GoodRuntime.kt",
                "fun Good(ctx: Context, flow: StateFlow<Int>) {\n"
                "    val v = flow.collectAsStateWithLifecycle()\n"
                "    val dir = ctx.noBackupFilesDir\n"
                "    OkouSwitch(checked = true, enabled = true, interactionSource = src)\n"
                "    ContextCompat.registerReceiver(ctx, r, f, ContextCompat.RECEIVER_NOT_EXPORTED)\n"
                "}\n",
            )
            self.write_source(
                root,
                "app/src/apk/kotlin/ai/okou/android/AppUpdateHost.kt",
                "fun LegacyMigration(ctx: Context) { val dir = File(ctx.filesDir, \"updates\") }\n",
            )
            self.write_source(
                root,
                "core/ui/src/main/kotlin/ai/okou/android/SettingsRows.kt",
                "import androidx.compose.material3.Switch\n"
                "fun OkouSwitch() { Switch(checked = true, onCheckedChange = null) }\n",
            )
            self.assertEqual([], MODULE.violations(root))

            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/BadRuntime.kt",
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
            findings = MODULE.violations(root)
            self.assertEqual(15, len(findings))
            self.assertTrue(any("collectAsStateWithLifecycle" in item for item in findings))
            self.assertTrue(any("DataStore" in item for item in findings))
            self.assertTrue(any("delay()" in item for item in findings))
            self.assertTrue(any("noBackupFilesDir" in item for item in findings))
            self.assertTrue(any("OkouSwitch" in item for item in findings))
            self.assertTrue(any("RECEIVER_NOT_EXPORTED" in item for item in findings))

    def test_rejects_raw_show_snackbar_in_workspace_feedback(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/WorkspaceFeedback.kt",
                "suspend fun showUndo(s: SnackbarHostState) { s.showSnackbar(v) }\n",
            )
            findings = MODULE.violations(root)
            self.assertEqual(1, len(findings))
            self.assertIn("showFeedbackVisuals", findings[0])

    def test_rejects_raw_external_intents_and_deprecated_configuration_locale(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
                "core/ui/src/main/kotlin/ai/okou/android/WebLinks.kt",
                "import androidx.browser.customtabs.CustomTabsIntent\n"
                "fun open(ctx: Context, uri: Uri) {\n"
                "    CustomTabsIntent.Builder().build().launchUrl(ctx, uri)\n"
                "    ctx.startActivity(Intent(Intent.ACTION_VIEW, uri))\n"
                "}\n",
            )
            self.write_source(
                root,
                "core/media/src/main/kotlin/ai/okou/android/artifacts/ArtifactOriginalShare.kt",
                "fun share() = Intent(Intent.ACTION_VIEW)\n",
            )
            self.write_source(
                root,
                "feature/connectors/src/main/kotlin/ai/okou/android/connectors/StravaNativeAuthorizer.kt",
                "fun strava(uri: Uri) = Intent(Intent.ACTION_VIEW, uri)\n",
            )
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/GoodIntentsAndLocale.kt",
                "fun incoming(intent: Intent?): Boolean {\n"
                "    val locale = LocalConfiguration.current.locales[0]\n"
                "    return intent != null && intent.action == Intent.ACTION_VIEW && "
                "intent.action != android.content.Intent.ACTION_VIEW\n"
                "}\n",
            )
            self.assertEqual([], MODULE.violations(root))

            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/BadIntentsAndLocale.kt",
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
            findings = MODULE.violations(root)
            self.assertEqual(11, len(findings))
            self.assertTrue(any("openWebLink" in item and "EXTERNAL_INTENT_ALLOWED" in item for item in findings))
            self.assertTrue(any("LocalConfiguration.current.locales[0]" in item for item in findings))


if __name__ == "__main__":
    unittest.main()
