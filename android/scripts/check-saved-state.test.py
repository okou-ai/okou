#!/usr/bin/env python3
"""Exercise source-policy bypasses and the reviewed boundary with real files."""

import importlib.util
import tempfile
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location(
    "saved_state_audit", Path(__file__).with_name("check-saved-state.py")
)
audit = importlib.util.module_from_spec(spec)
spec.loader.exec_module(audit)


class SavedStateAuditTest(unittest.TestCase):
    def scan(self, source, relative="app/src/main/kotlin/ai/okou/android/Screen.kt"):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            file = root / relative
            file.parent.mkdir(parents=True)
            file.write_text(source)
            return audit.violations(root)

    def test_raw_alias_wildcard_and_fully_qualified_apis_need_the_boundary(self):
        for source in (
            "import androidx.compose.runtime.saveable.rememberSaveable",
            "import androidx.compose.runtime.saveable.rememberSaveable as restored",
            "import androidx.compose.runtime.saveable.*",
            "val value = androidx . compose . runtime . saveable . rememberSerializable { data }",
            "import androidx.lifecycle.SavedStateHandle as Handle",
            "import androidx.lifecycle.createSavedStateHandle",
            "import androidx.lifecycle.createSavedStateHandle as restoredHandle",
            "import androidx.lifecycle.`createSavedStateHandle`",
            "import androidx.lifecycle.*",
            "import androidx.savedstate.SavedStateRegistry",
            "import androidx.savedstate.compose.LocalSavedStateRegistryOwner",
            "import androidx.savedstate.compose.*",
            "import androidx.savedstate.serialization.encodeToSavedState",
            "import androidx.savedstate.serialization.decodeFromSavedState",
            "import androidx.savedstate.serialization.*",
            "import androidx.savedstate.*",
            "import androidx.compose.runtime.`saveable`.`rememberSaveable`",
            "val value = rememberSerializable { data }",
            "val owner = LocalSavedStateRegistryOwner.current",
            "val bundle = encodeToSavedState(data)",
            "val restored = decodeFromSavedState<MyState>(bundle)",
            "owner.savedStateRegistry.registerSavedStateProvider(\"payload\") { state }",
            "handle.setSavedStateProvider(\"payload\") { state }",
            "val registration = owner.savedStateRegistry::registerSavedStateProvider",
        ):
            with self.subTest(source=source):
                self.assertTrue(self.scan(source))

    def test_only_the_actual_reviewed_files_own_raw_savers(self):
        source = "import androidx.compose.runtime.saveable.rememberSaveable"
        for boundary in sorted(audit.BOUNDARIES):
            with self.subTest(boundary=str(boundary)):
                self.assertEqual([], self.scan(source, str(boundary)))
        for unauthorized in (
            "app/src/main/kotlin/other/SavedUiState.kt",
            "core/ui/src/main/kotlin/ai/okou/android/state/SavedUiState.kt",
            "core/ui/src/main/kotlin/ai/okou/android/state/OtherSavedState.kt",
            "feature/artifacts/src/main/kotlin/ai/okou/android/state/OtherSavedState.kt",
            "feature/workflows/src/main/kotlin/ai/okou/android/state/OtherSavedState.kt",
        ):
            with self.subTest(unauthorized=unauthorized):
                self.assertTrue(self.scan(source, unauthorized))

    def test_nested_modules_are_audited_while_tests_and_build_outputs_are_skipped(self):
        source = "import androidx.lifecycle.SavedStateHandle"
        errors = self.scan(source, "core/database/src/main/kotlin/ai/okou/android/db/Dao.kt")
        self.assertEqual(1, len(errors))
        self.assertIn("core/database/src/main/kotlin/ai/okou/android/db/Dao.kt:1:", errors[0])

        self.assertTrue(self.scan(source, "core/design/src/main/kotlin/ai/okou/android/Theme.kt"))
        self.assertTrue(self.scan(source, "app/src/main/kotlin/ai/okou/android/src/Screen.kt"))

        for source_set in ("apk", "play"):
            self.assertTrue(self.scan(source, f"app/src/{source_set}/kotlin/Update.kt"))

        for ignored in (
            "design/src/main/kotlin/SpecExample.kt",
            "scripts/src/main/kotlin/ToolExample.kt",
            "core/database/src/test/kotlin/ai/okou/android/db/DaoTest.kt",
            "core/database/src/androidTest/kotlin/ai/okou/android/db/DaoTest.kt",
            "core/database/src/sharedTest/kotlin/ai/okou/android/db/Fixture.kt",
            "core/database/src/test/resources/src/main/kotlin/Fixture.kt",
            "core/database/build/generated/ksp/debug/src/main/kotlin/Generated.kt",
        ):
            with self.subTest(path=ignored):
                self.assertEqual([], self.scan(source, ignored))

    def test_documented_api_names_are_not_code_and_line_numbers_survive(self):
        source = '''/* Nested /* androidx.lifecycle.SavedStateHandle */ comment */
// androidx.compose.runtime.saveable.rememberSaveable
val documentation = "androidx.compose.runtime.saveable.rememberSaveable"
val multiline = """androidx.compose.runtime.saveable.Saver"""
val trailingQuote = """ends with quote""""
import androidx.compose.runtime.saveable.rememberSaveable
'''
        errors = self.scan(source)
        self.assertEqual(1, len(errors))
        self.assertIn("Screen.kt:6:", errors[0])

    def test_reports_direct_and_template_calls_but_ignores_inert_text(self):
        path = "app/src/main/kotlin/Screen.kt"
        call = "androidx.compose.runtime.saveable.rememberSaveable { 1 }"
        template = "${" + call + "}"
        errors = self.scan(
            f"val direct = {call}\n"
            f'val label = "value: {template}"\n'
            f"// {template}\n"
            f'val literal = "{call}"\n'
            f'val escaped = "\\{template}"\n'
            f'val raw = """value:\n{template}"""\n',
            path,
        )
        self.assertEqual(3, len(errors), errors)
        for line, error in zip((1, 2, 7), errors):
            self.assertTrue(error.startswith(f"{path}:{line}:"), error)

    def test_framework_scroll_and_approved_metadata_helpers_remain_available(self):
        self.assertEqual(
            [],
            self.scan(
                "import androidx.compose.foundation.lazy.rememberLazyListState\n"
                "import ai.okou.android.state.rememberJournalEditor\n"
                "import ai.okou.android.state.rememberUiTargetId\n"
            ),
        )

    def test_stale_boundaries_check_reports_missing_and_unused_entries(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            boundaries = sorted(audit.BOUNDARIES)
            for boundary in boundaries:
                file = root / boundary
                file.parent.mkdir(parents=True, exist_ok=True)
                file.write_text("import androidx.compose.runtime.saveable.rememberSaveable\n")
            self.assertEqual([], audit.violations(root, check_stale_boundaries=True))

            missing = boundaries[0]
            unused = boundaries[1]
            (root / missing).unlink()
            (root / unused).write_text("package ai.okou.android.state\nval pure = 1\n")

            errors = audit.violations(root, check_stale_boundaries=True)
            self.assertEqual(2, len(errors), errors)
            self.assertIn(f"{missing}: unused BOUNDARIES entry", errors[0])
            self.assertIn(f"{unused}: unused BOUNDARIES entry", errors[1])


if __name__ == "__main__":
    unittest.main()
