#!/usr/bin/env python3
"""Unit tests for check-module-layers.py."""

from __future__ import annotations

import importlib.util
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


SCRIPT_PATH = Path(__file__).resolve().with_name("check-module-layers.py")
SPEC = importlib.util.spec_from_file_location("check_module_layers", SCRIPT_PATH)
assert SPEC is not None and SPEC.loader is not None
MODULE = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = MODULE
SPEC.loader.exec_module(MODULE)


def dependencies(*implementation: str, api: tuple[str, ...] = ()) -> str:
    lines = [f'    api(project("{target}"))' for target in api]
    lines.extend(f'    implementation(project("{target}"))' for target in implementation)
    return "\n".join(["dependencies {", *lines, "}", ""])


class CheckModuleLayersTest(unittest.TestCase):
    def write_project(
        self,
        root: Path,
        modules: dict[str, str],
        *,
        settings: str | None = None,
        root_build: str = "plugins { alias(libs.plugins.spotless) }\n",
    ) -> None:
        if settings is None:
            settings = "\n".join(f'include("{mod}")' for mod in modules) + "\n"
        (root / "settings.gradle.kts").write_text(settings, encoding="utf-8")
        if root_build is not None:
            (root / "build.gradle.kts").write_text(root_build, encoding="utf-8")
        for mod, content in modules.items():
            target = root.joinpath(*mod.lstrip(":").split(":")) / "build.gradle.kts"
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(content, encoding="utf-8")

    def audit_project(self, modules: dict[str, str], **options: str) -> tuple[list[str], int, int]:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_project(root, modules, **options)
            return MODULE.audit(root)

    def assert_reports(self, errors: list[str], *snippets: str) -> None:
        for snippet in snippets:
            self.assertTrue(any(snippet in e for e in errors), (snippet, errors))

    def test_repo_passes_audit(self) -> None:
        android_root = Path(__file__).resolve().parent.parent
        errors, module_count, edge_count = MODULE.audit(android_root)
        self.assertEqual([], errors)
        self.assertGreaterEqual(module_count, 7)
        self.assertGreaterEqual(edge_count, 8)

    def test_valid_multi_layer_topology_including_upcoming_modules(self) -> None:
        errors, module_count, edge_count = self.audit_project(
            {
                ":app": dependencies(
                    ":core:api",
                    ":core:ui",
                    ":core:push",
                    ":core:media",
                    ":feature:connectors",
                    ":feature:settings",
                    ":feature:workflows",
                    ":feature:artifacts",
                ),
                ":checks": "plugins { alias(libs.plugins.kotlin.jvm) }\n",
                ":core:api": "",
                ":core:ui": 'dependencies { api(project(":core:api")) }\n',
                ":core:push": 'dependencies { implementation(project(":core:api")) }\n',
                ":core:media": 'dependencies { implementation(project(":core:ui")) }\n',
                ":feature:connectors": (
                    'dependencies { implementation(project(":core:api")); implementation(project(":core:ui")) }\n'
                ),
                ":feature:settings": (
                    'dependencies { implementation(project(":core:push")); implementation(project(":core:ui")) }\n'
                ),
                ":feature:workflows": 'dependencies { implementation(project(":core:ui")) }\n',
                ":feature:artifacts": (
                    'dependencies { implementation(project(":core:media")); implementation(project(":core:ui")) }\n'
                ),
            },
        )
        self.assertEqual([], errors)
        self.assertEqual(10, module_count)
        self.assertEqual(18, edge_count)

    def test_forbids_every_disallowed_layer_direction(self) -> None:
        cases = [
            (":core:ui", ":feature:settings", "core", "feature"),
            (":core:ui", ":app", "core", "app"),
            (":core:ui", ":checks", "core", "checks"),
            (":feature:workflows", ":feature:settings", "feature", "feature"),
            (":feature:workflows", ":app", "feature", "app"),
            (":feature:workflows", ":checks", "feature", "checks"),
            (":app", ":checks", "app", "checks"),
            (":checks", ":core:api", "checks", "core"),
            (":checks", ":feature:settings", "checks", "feature"),
            (":checks", ":app", "checks", "app"),
        ]
        for source, target, src_layer, dst_layer in cases:
            with self.subTest(source=source, target=target):
                modules = {
                    ":app": "",
                    ":checks": "",
                    ":core:api": "",
                    ":core:ui": "",
                    ":feature:settings": "",
                    ":feature:workflows": "",
                }
                modules[source] = dependencies(target)
                errors, _, _ = self.audit_project(modules)
                self.assertEqual(1, len(errors), errors)
                self.assertIn(f"{source} ({src_layer}) must not depend on {target} ({dst_layer})", errors[0])

    def test_enforces_core_api_sublayer_boundaries(self) -> None:
        errors, module_count, edge_count = self.audit_project(
            {
                ":app": dependencies(":core:api", ":feature:artifacts"),
                ":core:api-common": "",
                ":core:api-artifacts": 'dependencies { api(project(":core:api-common")) }\n',
                ":core:api-connectors": 'dependencies { api(project(":core:api-common")) }\n',
                ":core:api-push": 'dependencies { api(project(":core:api-common")) }\n',
                ":core:network": 'dependencies { api(project(":core:api-common")) }\n',
                ":core:push": 'dependencies { implementation(project(":core:api-push")) }\n',
                ":core:api": dependencies(api=(":core:api-common", ":core:network")),
                ":feature:artifacts": dependencies(":core:api-artifacts", api=(":core:network",)),
            },
        )
        self.assertEqual([], errors)
        self.assertEqual(9, module_count)
        self.assertEqual(11, edge_count)

        base = {
            ":core:api-common": "",
            ":core:api-artifacts": "",
            ":core:api-connectors": "",
            ":core:network": "",
            ":core:api": "",
            ":feature:artifacts": "",
        }
        for source, targets, expected in (
            (
                ":core:api-common",
                (":core:network", ":core:api", ":core:api-artifacts", ":feature:artifacts"),
                ":core:api-common must not declare project dependencies",
            ),
            (
                ":core:api-artifacts",
                (":core:network", ":core:api", ":core:api-connectors", ":feature:artifacts"),
                ":core:api-<domain> modules may depend only on :core:api-common",
            ),
            (
                ":core:api",
                (":core:api-artifacts", ":core:api-connectors"),
                ":core:api must not depend on :core:api-<domain> modules",
            ),
        ):
            for target in targets:
                with self.subTest(source=source, target=target):
                    errors, _, _ = self.audit_project({**base, source: dependencies(target)})
                    self.assertEqual(1, len(errors), errors)
                    self.assertIn(expected, errors[0])

        transitive_cases = [
            (
                "via-network",
                {
                    ":core:api-common": "",
                    ":core:api-artifacts": 'dependencies { api(project(":core:api-common")) }\n',
                    ":core:network": dependencies(":core:api-artifacts", api=(":core:api-common",)),
                    ":core:api": dependencies(api=(":core:network",)),
                },
                ":core:api -> :core:network -> :core:api-artifacts",
                ("core/api/build.gradle.kts:2", "core/network/build.gradle.kts:3"),
            ),
            (
                "via-push",
                {
                    ":core:api-common": "",
                    ":core:api-push": 'dependencies { api(project(":core:api-common")) }\n',
                    ":core:push": dependencies(":core:api-push"),
                    ":core:api": dependencies(":core:push"),
                },
                ":core:api -> :core:push -> :core:api-push",
                ("core/api/build.gradle.kts:2", "core/push/build.gradle.kts:2"),
            ),
            (
                "three-hop",
                {
                    ":core:api-common": "",
                    ":core:api-push": 'dependencies { api(project(":core:api-common")) }\n',
                    ":core:push": dependencies(":core:api-push"),
                    ":core:network": 'dependencies {\n    testImplementation(project(":core:push"))\n}\n',
                    ":core:api": dependencies(api=(":core:network",)),
                },
                ":core:api -> :core:network -> :core:push -> :core:api-push",
                (
                    "core/api/build.gradle.kts:2",
                    "core/network/build.gradle.kts:2",
                    "core/push/build.gradle.kts:2",
                ),
            ),
        ]
        for label, modules, expected_chain, expected_hops in transitive_cases:
            with self.subTest(transitive=label):
                errors, _, _ = self.audit_project(modules)
                self.assertEqual(1, len(errors), errors)
                self.assertIn(expected_chain, errors[0])
                for hop in expected_hops:
                    self.assertIn(hop, errors[0])

    def test_detects_direct_transitive_and_cross_configuration_cycles(self) -> None:
        errors, _, _ = self.audit_project(
            {
                ":core:markdown": 'dependencies {\n    testImplementation(project(":core:ui"))\n}\n',
                ":core:ui": dependencies(":core:markdown"),
            },
        )
        self.assertEqual(1, len(errors), errors)
        self.assertIn("dependency cycle: :core:markdown -> :core:ui -> :core:markdown", errors[0])
        self.assertIn("core/markdown/build.gradle.kts:2", errors[0])
        self.assertIn("core/ui/build.gradle.kts:2", errors[0])

        errors, _, _ = self.audit_project(
            {
                ":core:a": 'dependencies { implementation(project(":core:b")) }\n',
                ":core:b": 'dependencies { implementation(project(":core:c")) }\n',
                ":core:c": 'dependencies { androidTestImplementation(project(":core:a")) }\n',
            },
        )
        self.assertEqual(1, len(errors), errors)
        self.assertIn("dependency cycle: :core:a -> :core:b -> :core:c -> :core:a", errors[0])

        errors, _, _ = self.audit_project(
            {
                ":core:a": 'dependencies { implementation(project(":core:a")) }\n',
            },
        )
        self.assertEqual(1, len(errors), errors)
        self.assertIn(":core:a must not depend on itself", errors[0])

    def test_parses_kotlin_dsl_forms_and_ignores_comments_and_strings(self) -> None:
        errors, module_count, edge_count = self.audit_project(
            {
                ":app": (
                    "/* Nested /* implementation(project(\":checks\")) */ comment */\n"
                    '// implementation(project(":checks"))\n'
                    'val note = "project(\\":checks\\") projects.feature.x"\n'
                    'val raw = """project(":checks") apply(from = "x.gradle.kts")"""\n'
                    'val nestedTemplate = "hint: ${listOf("apply(x)", "project(\\":checks\\")").joinToString(", ")}"\n'
                    'val multilineTemplate = "items=${\n'
                    '    listOf("a", "b").joinToString(", ")\n'
                    '}"\n'
                    'val isolatedIdent = "${project}"\n'
                    '(1 + 2)\n'
                    "val quote = '('\n"
                    "val ok = mutableListOf<String>().apply { add(\"ok\") }\n"
                    'val script = project.file("../scripts/check-auth-manifest.py")\n'
                    "dependencies {\n"
                    "    implementation(\n"
                    "        project(\n"
                    '            path = ":core:api",\n'
                    '            configuration = "default",\n'
                    "        )\n"
                    "    )\n"
                    '    implementation(project(configuration = "default", path = ":core:ui"))\n'
                    '    implementation(project(":core:api", null)) { isTransitive = false }\n'
                    '    testFixtures(project(":core:ui"))\n'
                    "}\n"
                ),
                ":core:api": "",
                ":core:ui": 'dependencies { api(project(":core:api")) }\n',
            },
            settings=(
                "// include(\":bogus\")\n"
                'include(":app", ":core:api",\n'
                '        ":core:ui")\n'
            ),
        )
        self.assertEqual([], errors)
        self.assertEqual(3, module_count)
        self.assertEqual(5, edge_count)

    def test_rejects_unclassified_modules_and_missing_or_orphan_build_files(self) -> None:
        errors, _, _ = self.audit_project(
            {
                ":shared": "",
                ":core:nested:deep": "",
                ":core:api": "",
            },
        )
        self.assert_reports(
            errors,
            "unclassified Android Gradle module :shared",
            "unclassified Android Gradle module :core:nested:deep",
        )

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_project(root, {":core:api": ""})
            orphan = root / "buildSrc" / "build.gradle.kts"
            orphan.parent.mkdir(parents=True)
            orphan.write_text("", encoding="utf-8")
            ignored_build = root / "core" / "api" / "build" / "generated" / "build.gradle.kts"
            ignored_build.parent.mkdir(parents=True)
            ignored_build.write_text("", encoding="utf-8")
            errors = MODULE.violations(root)
            self.assertEqual(1, len(errors), errors)
            self.assertIn("buildSrc/build.gradle.kts", errors[0])

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "settings.gradle.kts").write_text('include(":core:api")\n', encoding="utf-8")
            errors = MODULE.violations(root)
            self.assertEqual(1, len(errors), errors)
            self.assertIn("missing core/api/build.gradle.kts", errors[0])

    def test_fails_closed_on_bypass_constructs_and_unknown_targets(self) -> None:
        errors, _, _ = self.audit_project(
            {
                ":core:api": (
                    "dependencies {\n"
                    '    implementation(project(":core:missing"))\n'
                    '    implementation(project(":core:$name"))\n'
                    "    implementation(project(targetPath))\n"
                    '    implementation(project("relative"))\n'
                    "    implementation(projects.feature.settings)\n"
                    "    implementation(this.projects.core.ui)\n"
                    '    implementation(`project`(":core:missing"))\n'
                    "}\n"
                    'apply(from = "extra.gradle.kts")\n'
                ),
            },
            root_build='subprojects { dependencies { implementation(project(":app")) } }\n',
        )
        self.assert_reports(
            errors,
            "not the root build script",
            "unknown module :core:missing",
            "plain literal module path",
            "canonical absolute module path",
            "projects.feature",
            "projects.core",
            "apply(...) script plugins",
        )

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_project(
                root,
                {":core:api": ""},
                settings=(
                    'enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")\n'
                    'include(":core:api")\n'
                    'include(":core:api")\n'
                    'include(":core:$dynamic")\n'
                    'includeBuild("../other")\n'
                    'includeFlat("sibling")\n'
                    'project(":core:api").projectDir = file("elsewhere")\n'
                    'apply(from = "modules.gradle.kts")\n'
                ),
            )
            (root / "core" / "api" / "build.gradle").write_text("", encoding="utf-8")
            errors = MODULE.violations(root)
            for snippet in (
                "TYPESAFE_PROJECT_ACCESSORS",
                "duplicate include(...) for :core:api",
                "include(...) arguments must be plain string literals",
                "includeBuild(...)",
                "includeFlat(...)",
                "project(...) remapping",
                "projectDir remapping",
                "apply(...) script plugins",
                "Groovy Gradle script",
            ):
                self.assertTrue(any(snippet in e for e in errors), (snippet, errors))

    def test_rejects_cross_project_configuration_and_nested_project_args(self) -> None:
        errors, _, _ = self.audit_project(
            {
                ":app": (
                    'project(":core:api") {\n'
                    '    dependencies { implementation(project(":feature:settings")) }\n'
                    "}\n"
                    'project(":core:api", Action { dependencies { implementation(project(":checks")) } })\n'
                    'project(":core:api", configureAction)\n'
                    'dependencies {\n'
                    '    implementation(project(path = ":core:api", configuration = pick(project(":checks"))))\n'
                    "}\n"
                ),
                ":checks": "",
                ":core:api": "",
                ":feature:settings": "",
            },
        )
        self.assert_reports(
            errors,
            "app/build.gradle.kts:1: cross-project configuration block",
            "app/build.gradle.kts:4: project(...) configuration argument",
            "app/build.gradle.kts:5: project(...) configuration argument",
            "app/build.gradle.kts:7: project(...) configuration argument",
        )
        # Nested project(":checks") inside Action / configuration must still be scanned.
        self.assert_reports(
            errors,
            "app/build.gradle.kts:4: :app (app) must not depend on :checks (checks)",
            "app/build.gradle.kts:7: :app (app) must not depend on :checks (checks)",
        )

    def test_tokenizer_preserves_line_numbers_after_unterminated_literals(self) -> None:
        errors, _, _ = self.audit_project(
            {
                ":core:api": (
                    'val badString = "unterminated\\\n'
                    "val badChar = '\\\n"
                    "val badBacktick = `unterminated\n"
                    "val ok = `another`\n"
                    'dependencies { implementation(project(":feature:settings")) }\n'
                ),
                ":feature:settings": "",
            },
        )
        self.assert_reports(
            errors,
            "core/api/build.gradle.kts:1: unterminated string literal",
            "core/api/build.gradle.kts:2: unterminated character literal",
            "core/api/build.gradle.kts:3: unterminated backtick identifier",
            "core/api/build.gradle.kts:5: :core:api (core) must not depend on :feature:settings (feature)",
        )

    def test_scans_kotlin_string_template_expressions_and_qualified_apply(self) -> None:
        errors, _, _ = self.audit_project(
            {
                ":core:api": (
                    'val a = "${dependencies { implementation(project(":feature:settings")) }}"\n'
                    'val b = """${dependencies { implementation(project(":checks")) }}"""\n'
                    'project.apply(from = "extra.gradle.kts")\n'
                    'this.apply(from = "extra2.gradle.kts")\n'
                ),
                ":checks": "",
                ":feature:settings": "",
            },
            settings=(
                'include(":core:api", ":checks", ":feature:settings")\n'
                'settings.apply(from = "more.gradle.kts")\n'
            ),
        )
        self.assert_reports(
            errors,
            "core/api/build.gradle.kts:1: :core:api (core) must not depend on :feature:settings (feature)",
            "core/api/build.gradle.kts:2: :core:api (core) must not depend on :checks (checks)",
            "core/api/build.gradle.kts:3: apply(...) script plugins",
            "core/api/build.gradle.kts:4: apply(...) script plugins",
            "settings.gradle.kts:2: apply(...) script plugins",
        )

    def test_cli_exit_codes_and_output(self) -> None:
        android_root = Path(__file__).resolve().parent.parent
        ok = subprocess.run(
            [sys.executable, str(SCRIPT_PATH), str(android_root)],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(0, ok.returncode, ok.stderr)
        self.assertIn("Android Gradle module layering audited", ok.stdout)

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_project(
                root,
                {
                    ":core:ui": 'dependencies { implementation(project(":feature:settings")) }\n',
                    ":feature:settings": "",
                },
            )
            bad = subprocess.run(
                [sys.executable, str(SCRIPT_PATH), str(root)],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(1, bad.returncode)
            self.assertIn(":core:ui (core) must not depend on :feature:settings (feature)", bad.stderr)


if __name__ == "__main__":
    unittest.main()
