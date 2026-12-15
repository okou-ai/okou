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
            findings = MODULE.violations(root)
            self.assertEqual(2, len(findings))
            self.assertTrue(
                all("LiveDestinationBackHandler" in item for item in findings)
            )

    def test_allows_raw_back_handler_in_boundary_files_and_named_wrappers(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/OkouLiveTransition.kt",
                "import androidx.activity.compose.BackHandler\n"
                "fun LiveDestinationBackHandler() { BackHandler {} }\n",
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
                "app/src/main/kotlin/ai/okou/android/ExampleNavBack.kt",
                "import androidx.navigationevent.compose.*\n"
                "fun Screen() { NavigationBackHandler(state, onBackCompleted = {}) }\n",
            )
            findings = MODULE.violations(root)
            self.assertEqual(2, len(findings))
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
                "}\n",
            )
            findings = MODULE.violations(root)
            self.assertEqual(4, len(findings))
            self.assertTrue(all("Lifecycle.State.RESUMED" in item for item in findings))

    def test_allows_started_lifecycle_apis_in_local_only_allowlist(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/chat/ChatRunningWave.kt",
                "fun Wave() { LifecycleStartEffect(Unit) { onStopOrDispose {} } }\n",
            )
            self.assertEqual([], MODULE.violations(root))

    def test_rejects_retired_interactive_lifecycle_start_effect(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/OkouLiveTransition.kt",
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
            findings = MODULE.violations(root)
            self.assertEqual(4, len(findings))

    def test_checks_template_expressions_but_ignores_quoted_names(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_source(
                root,
                "app/src/main/kotlin/ai/okou/android/Template.kt",
                'val label = "Use ${if (ready) "BackHandler" else "None"}"\n'
                'val text = "Result ${androidx.activity.compose.BackHandler {}}"\n',
            )
            findings = MODULE.violations(root)
            self.assertEqual(1, len(findings))
            self.assertIn("Template.kt:2:", findings[0])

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


if __name__ == "__main__":
    unittest.main()
