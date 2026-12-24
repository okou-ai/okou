#!/usr/bin/env python3
"""Tests for Android design specification link, index, and plumbing checks."""

import importlib.util
import tempfile
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location(
    "design_docs_audit", Path(__file__).with_name("check-design-docs.py")
)
audit = importlib.util.module_from_spec(spec)
spec.loader.exec_module(audit)


class DesignDocsAuditTest(unittest.TestCase):
    def make_repo(self, files: dict[str, str]):
        temp = tempfile.TemporaryDirectory()
        root = Path(temp.name)
        for relative, content in files.items():
            path = root / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(content, encoding="utf-8")
        self.addCleanup(temp.cleanup)
        return root

    def test_valid_design_tree_passes(self):
        root = self.make_repo(
            {
                "android/design/README.md": (
                    "# Design\n\n"
                    "- [Principles](principles.md)\n"
                    "- [Shared](shared/components.md)\n"
                    "- [Feature](features/sample.md)\n"
                ),
                "android/design/principles.md": "# Principles\n",
                "android/design/shared/components.md": "# Components\n\n## Inline text actions\n",
                "android/design/features/sample.md": (
                    "# Sample\n\n"
                    "Use [inline text actions](../shared/components.md#inline-text-actions).\n"
                    "Keep literal `![alt](missing.png)` syntax editable.\n"
                ),
                "android/README.md": "See [Sample](design/features/sample.md#sample).\n",
                "turbo/packages/core/src/feature-switch-key.ts": (
                    'export enum FeatureSwitchKey { Google = "_googleOAuthRemediation", '
                    'Banking = "banking" }\n'
                ),
            }
        )
        self.assertEqual([], audit.violations(root))

    def test_detects_broken_file_and_anchor_links_including_android_readme(self):
        root = self.make_repo(
            {
                "android/design/README.md": (
                    "# Design\n\n- [Feature](features/sample.md)\n"
                ),
                "android/design/features/sample.md": (
                    "# Sample\n\n"
                    "Bad file [x](missing.md) and bad anchor [y](sample.md#nope).\n"
                ),
                "android/README.md": (
                    "Stale [anchor](design/features/sample.md#removed) and "
                    "[file](design/features/deleted.md).\n"
                ),
                "docs/android/guide.md": "Guide [bad](../../android/design/features/ghost.md).\n",
            }
        )
        errors = audit.violations(root)
        self.assertEqual(5, len(errors))
        self.assertTrue(any("missing.md" in e for e in errors))
        self.assertTrue(any("sample.md#nope" in e for e in errors))
        self.assertTrue(any("android/README.md:1" in e and "#removed" in e for e in errors))
        self.assertTrue(any("android/README.md:1" in e and "deleted.md" in e for e in errors))
        self.assertTrue(any("docs/android/guide.md:1" in e and "ghost.md" in e for e in errors))

    def test_detects_unindexed_chapters(self):
        root = self.make_repo(
            {
                "android/design/README.md": "# Design\n",
                "android/design/features/orphan.md": "# Orphan\n",
            }
        )
        errors = audit.violations(root)
        self.assertEqual(1, len(errors))
        self.assertIn("unindexed design chapter `android/design/features/orphan.md`", errors[0])

    def test_detects_plumbing_symbols_routes_and_internal_switch_keys(self):
        root = self.make_repo(
            {
                "android/design/README.md": "# Design\n\n- [F](features/f.md)\n",
                "android/design/features/f.md": (
                    "# Feature\n\n"
                    "Open AuthenticatedWebActivity at `/browsers/123` with `java.util.zip`.\n"
                    "Gate behind `_googleOAuthRemediation` or chatForms, not `banking`.\n"
                ),
                "turbo/packages/core/src/feature-switch-key.ts": (
                    'export enum FeatureSwitchKey {\n'
                    '  Google = "_googleOAuthRemediation",\n'
                    '  ChatForms = "chatForms",\n'
                    '  Banking = "banking",\n'
                    "}\n"
                ),
            }
        )
        errors = audit.violations(root)
        joined = "\n".join(errors)
        self.assertIn("AuthenticatedWebActivity", joined)
        self.assertIn("/browsers/", joined)
        self.assertIn("java.util.zip", joined)
        self.assertIn("_googleOAuthRemediation", joined)
        self.assertIn("chatForms", joined)
        self.assertNotIn("banking", joined)

    def test_ignores_fenced_code_and_link_destinations(self):
        root = self.make_repo(
            {
                "android/design/README.md": "# Design\n\n- [C](features/computers.md)\n",
                "android/design/features/computers.md": (
                    "# Computers\n\n"
                    "## Read & Write\n\n"
                    "See [self](computers.md#read--write).\n\n"
                    "```text\n"
                    "AuthenticatedWebActivity /api/example\n"
                    "```\n"
                ),
            }
        )
        self.assertEqual([], audit.violations(root))

    def test_rejects_collapsed_hyphen_anchor_for_spaced_punctuation_heading(self):
        root = self.make_repo(
            {
                "android/design/README.md": "# Design\n\n- [C](features/c.md)\n",
                "android/design/features/c.md": (
                    "# C\n\n"
                    "## Read & Write\n\n"
                    "Broken [link](c.md#read-write).\n"
                ),
            }
        )
        errors = audit.violations(root)
        self.assertEqual(1, len(errors))
        self.assertIn("c.md#read-write", errors[0])

    def test_detects_app_private_design_symbols_and_allows_product_and_material_names(self):
        root = self.make_repo(
            {
                "android/design/README.md": "# Design\n\n- [F](features/f.md)\n",
                "android/design/features/f.md": (
                    "# Feature\n\n"
                    "Okou uses Material 3 `TopAppBar`, `ListItem`, `FilterChip`, `ChatGPT`,\n"
                    "`okou-options`, and `ComposerFill`.\n"
                    "Leak `OkouComposerSurface`, `okouSectionHeader()`, `LocalOkouColors`,\n"
                    "`ComposerConnectorDirectory`, `FloatingControlEdge`, and `ForYouView`.\n"
                ),
            }
        )
        errors = audit.violations(root)
        joined = "\n".join(errors)
        for leaked in (
            "OkouComposerSurface",
            "okouSectionHeader",
            "LocalOkouColors",
            "ComposerConnectorDirectory",
            "FloatingControlEdge",
            "ForYouView",
        ):
            self.assertIn(leaked, joined)
        for allowed in ("TopAppBar", "ListItem", "FilterChip", "ChatGPT", "okou-options", "ComposerFill"):
            self.assertNotIn(allowed, joined)

    def test_detects_malformed_verification_heading(self):
        root = self.make_repo(
            {
                "android/design/README.md": "# Design\n\n- [A](features/a.md)\n",
                "android/design/features/a.md": (
                    "# Artifacts\n\n"
                    "## Verification and installation\n\n"
                    "Package signature checks.\n\n"
                    "## Verification - Keep this on a bullet line instead.\n"
                ),
            }
        )
        errors = audit.violations(root)
        self.assertEqual(1, len(errors))
        self.assertIn("malformed Verification heading", errors[0])
        self.assertNotIn("Verification and installation", errors[0])

    def test_checks_design_links_from_ios_design_system(self):
        root = self.make_repo(
            {
                "android/design/README.md": "# Design\n",
                "docs/ios/mobile-design-system.md": (
                    "See [Android](../../android/design/README.md#missing).\n"
                ),
            }
        )
        errors = audit.violations(root)
        self.assertEqual(1, len(errors))
        self.assertIn("docs/ios/mobile-design-system.md:1", errors[0])


if __name__ == "__main__":
    unittest.main()
