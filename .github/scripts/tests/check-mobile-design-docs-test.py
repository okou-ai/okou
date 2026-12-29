#!/usr/bin/env python3
"""Tests for mobile design specification link, index, retirement, and plumbing checks."""

import importlib.util
import tempfile
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location(
    "design_docs_audit",
    Path(__file__).resolve().parents[1] / "checks" / "check-mobile-design-docs.py",
)
audit = importlib.util.module_from_spec(spec)
spec.loader.exec_module(audit)


class DesignDocsAuditTest(unittest.TestCase):
    def make_repo(self, files: dict[str, str], *, include_switch_keys: bool = True):
        temp = tempfile.TemporaryDirectory()
        root = Path(temp.name)
        all_files = dict(files)
        switch_rel = "turbo/packages/core/src/feature-switch-key.ts"
        if (
            include_switch_keys
            and switch_rel not in all_files
            and any(path.startswith("mobile/design/") for path in all_files)
        ):
            all_files[switch_rel] = (
                'export enum FeatureSwitchKey { Internal = "_internalGate" }\n'
            )
        for relative, content in all_files.items():
            path = root / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(content, encoding="utf-8")
        self.addCleanup(temp.cleanup)
        return root

    def test_valid_mobile_design_tree_passes(self):
        root = self.make_repo(
            {
                "mobile/design/README.md": (
                    "# Mobile design\n\n"
                    "- [Principles](principles.md)\n"
                    "- [Shared](shared/components.md)\n"
                    "- [Feature](features/sample.md)\n"
                    "- [App updates](platform/android/app-updates.md)\n"
                ),
                "mobile/design/principles.md": "# Principles\n",
                "mobile/design/shared/components.md": "# Components\n\n## Inline text actions\n",
                "mobile/design/features/sample.md": (
                    "# Sample\n\n"
                    "Use [inline text actions](../shared/components.md#inline-text-actions).\n"
                    "Keep literal `![alt](missing.png)` syntax editable.\n"
                ),
                "mobile/design/platform/android/app-updates.md": (
                    "# App updates\n\n"
                    "See [Sample](../../features/sample.md#sample).\n"
                ),
                "android/README.md": "See [Sample](../mobile/design/features/sample.md#sample).\n",
                "ios/README.md": "See [Mobile](../mobile/design/README.md#mobile-design).\n",
                "docs/docs.md": "See [Mobile](../mobile/design/README.md).\n",
                "REVIEW.md": "See [Mobile](mobile/design/README.md).\n",
                "turbo/packages/core/src/feature-switch-key.ts": (
                    'export enum FeatureSwitchKey { Google = "_googleOAuthRemediation", '
                    'Banking = "banking" }\n'
                ),
            }
        )
        self.assertEqual([], audit.violations(root))

    def test_detects_broken_file_and_anchor_links_including_external_readmes(self):
        root = self.make_repo(
            {
                "mobile/design/README.md": (
                    "# Mobile design\n\n- [Feature](features/sample.md)\n"
                ),
                "mobile/design/features/sample.md": (
                    "# Sample\n\n"
                    "Bad file [x](missing.md) and bad anchor [y](sample.md#nope).\n"
                ),
                "android/README.md": (
                    "Stale [anchor](../mobile/design/features/sample.md#removed) and "
                    "[file](../mobile/design/features/deleted.md).\n"
                ),
                "docs/android/guide.md": "Guide [bad](../../mobile/design/features/ghost.md).\n",
                "docs/ios/mobile-design-system.md": (
                    "See [Missing](../../mobile/design/README.md#missing).\n"
                ),
                "docs/reviews/prompt.md": (
                    "See [Stale](../../mobile/design/features/sample.md#gone).\n"
                ),
            }
        )
        errors = audit.violations(root)
        self.assertEqual(7, len(errors), errors)
        self.assertTrue(any("missing.md" in e for e in errors))
        self.assertTrue(any("sample.md#nope" in e for e in errors))
        self.assertTrue(any("android/README.md:1" in e and "#removed" in e for e in errors))
        self.assertTrue(any("android/README.md:1" in e and "deleted.md" in e for e in errors))
        self.assertTrue(any("docs/android/guide.md:1" in e and "ghost.md" in e for e in errors))
        self.assertTrue(
            any("docs/ios/mobile-design-system.md:1" in e and "#missing" in e for e in errors)
        )
        self.assertTrue(
            any("docs/reviews/prompt.md:1" in e and "#gone" in e for e in errors)
        )

    def test_detects_unindexed_chapters_and_missing_master_readme(self):
        root = self.make_repo(
            {
                "mobile/design/README.md": "# Mobile design\n",
                "mobile/design/features/orphan.md": "# Orphan\n",
                "mobile/design/platform/android/extra.md": "# Extra\n",
            }
        )
        errors = audit.violations(root)
        self.assertEqual(2, len(errors), errors)
        self.assertIn("unindexed design chapter `mobile/design/features/orphan.md`", "\n".join(errors))
        self.assertIn(
            "unindexed design chapter `mobile/design/platform/android/extra.md`", "\n".join(errors)
        )

        missing_index_root = self.make_repo({"mobile/design/principles.md": "# Principles\n"})
        missing_errors = audit.violations(missing_index_root)
        self.assertEqual(1, len(missing_errors), missing_errors)
        self.assertIn("mobile/design/README.md:1: missing master design index", missing_errors[0])

        empty_root = self.make_repo({"README.md": "# Repo\n"})
        empty_errors = audit.violations(empty_root)
        self.assertEqual(1, len(empty_errors), empty_errors)
        self.assertIn("mobile/design/README.md:1: missing master design index", empty_errors[0])

    def test_detects_plumbing_symbols_routes_and_internal_switch_keys(self):
        root = self.make_repo(
            {
                "mobile/design/README.md": "# Mobile design\n\n- [F](features/f.md)\n",
                "mobile/design/features/f.md": (
                    "# Feature\n\n"
                    "Open AuthenticatedWebActivity at `/browsers/123` with `java.util.zip`.\n"
                    "Avoid `ASWebAuthenticationSession`, `AVPlayer`, `WKWebView`, `NavigationStack`,\n"
                    "`FLAG_SECURE`, `.searchable`, `#if DEBUG`, `systemSmall`, `brandSubtle`,\n"
                    "and `#gmail-attachment`.\n"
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
        for forbidden in (
            "AuthenticatedWebActivity",
            "/browsers/",
            "java.util.zip",
            "ASWebAuthenticationSession",
            "AVPlayer",
            "WKWebView",
            "NavigationStack",
            "FLAG_SECURE",
            ".searchable",
            "#if DEBUG",
            "systemSmall",
            "brandSubtle",
            "#gmail-attachment",
            "_googleOAuthRemediation",
            "chatForms",
        ):
            self.assertIn(forbidden, joined)
        self.assertNotIn("banking", joined)

    def test_ignores_fenced_code_and_link_destinations(self):
        root = self.make_repo(
            {
                "mobile/design/README.md": "# Mobile design\n\n- [C](features/computers.md)\n",
                "mobile/design/features/computers.md": (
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
                "mobile/design/README.md": "# Mobile design\n\n- [C](features/c.md)\n",
                "mobile/design/features/c.md": (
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
                "mobile/design/README.md": "# Mobile design\n\n- [F](features/f.md)\n",
                "mobile/design/features/f.md": (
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
                "mobile/design/README.md": "# Mobile design\n\n- [A](features/a.md)\n",
                "mobile/design/features/a.md": (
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

    def test_rejects_retired_android_design_directory_and_stale_external_links(self):
        root = self.make_repo(
            {
                "mobile/design/README.md": "# Mobile design\n\n- [Principles](principles.md)\n",
                "mobile/design/principles.md": "# Principles\n",
                "android/design/features/legacy.md": "# Legacy\n",
            }
        )
        errors = audit.violations(root)
        self.assertEqual(1, len(errors), errors)
        self.assertIn("retired directory `android/design/` must not exist", errors[0])

        dangling_root = self.make_repo(
            {
                "mobile/design/README.md": "# Mobile design\n\n- [Principles](principles.md)\n",
                "mobile/design/principles.md": "# Principles\n",
            }
        )
        (dangling_root / "android").mkdir(parents=True, exist_ok=True)
        (dangling_root / "android/design").symlink_to("nonexistent-target")
        dangling_errors = audit.violations(dangling_root)
        self.assertEqual(1, len(dangling_errors), dangling_errors)
        self.assertIn("retired directory `android/design/` must not exist", dangling_errors[0])

        links_root = self.make_repo(
            {
                "mobile/design/README.md": "# Mobile design\n",
                "android/README.md": "Stale [android](design/features/gone.md).\n",
                "ios/README.md": "Bad [mobile](../mobile/design/missing.md).\n",
                "docs/ios/ios-development.md": "Bad [anchor](../../mobile/design/README.md#nope).\n",
                "docs/docs.md": "Stale [android](../android/design/features/gone.md).\n",
                "REVIEW.md": "Bad [review](mobile/design/principles.md).\n",
            }
        )
        link_errors = audit.violations(links_root)
        self.assertEqual(5, len(link_errors), link_errors)
        joined = "\n".join(link_errors)
        self.assertIn("android/README.md:1", joined)
        self.assertIn("ios/README.md:1", joined)
        self.assertIn("docs/ios/ios-development.md:1", joined)
        self.assertIn("docs/docs.md:1", joined)
        self.assertIn("REVIEW.md:1", joined)

    def test_rejects_duplicate_chapter_filenames_within_mobile_design(self):
        root = self.make_repo(
            {
                "mobile/design/README.md": (
                    "# Mobile design\n\n"
                    "- [Updates A](features/app-updates.md)\n"
                    "- [Updates B](platform/android/app-updates.md)\n"
                ),
                "mobile/design/features/app-updates.md": "# App updates\n",
                "mobile/design/platform/android/app-updates.md": "# App updates\n",
            }
        )
        errors = audit.violations(root)
        self.assertEqual(1, len(errors), errors)
        self.assertIn("duplicate design chapter `app-updates.md`", errors[0])

    def test_validates_and_indexes_wrapped_multiline_links(self):
        root = self.make_repo(
            {
                "mobile/design/README.md": (
                    "# Mobile design\n\n"
                    "- [Wrapped\n  chapter](features/sample.md)\n"
                ),
                "mobile/design/features/sample.md": (
                    "# Sample\n\n"
                    "## Valid section\n\n"
                    "Good [wrapped\n`inline` link](sample.md#valid-section).\n"
                    "Bad [wrapped\nfile](missing.md) and [wrapped\nanchor](sample.md#nope).\n"
                    "Link [to\nroute](../../../docs/api/guide.md) and literal `[x](/api/secret)`.\n"
                ),
                "docs/api/guide.md": "# API Guide\n",
                "docs/ios/mobile-design-system.md": (
                    "External [wrapped\nanchor](../../mobile/design/features/sample.md#gone).\n"
                ),
            }
        )
        errors = audit.violations(root)
        self.assertEqual(4, len(errors), errors)
        joined = "\n".join(errors)
        self.assertIn("mobile/design/features/sample.md:7: broken link target `missing.md`", joined)
        self.assertIn(
            "mobile/design/features/sample.md:8: missing anchor `sample.md#nope`", joined
        )
        self.assertIn(
            "mobile/design/features/sample.md:11: disallowed raw route or app URL scheme `/api/`",
            joined,
        )
        self.assertIn(
            "docs/ios/mobile-design-system.md:1: missing anchor `../../mobile/design/features/sample.md#gone`",
            joined,
        )
        self.assertNotIn("unindexed design chapter", joined)
        self.assertNotIn("guide.md", joined)

    def test_masks_wrapped_and_multitick_inline_code_spans(self):
        root = self.make_repo(
            {
                "mobile/design/README.md": "# Mobile design\n\n- [Sample](features/sample.md)\n",
                "mobile/design/features/sample.md": (
                    "# Sample\n\n"
                    "See `wrapped\n"
                    "code` and [broken](missing.md) and [guide](../../../docs/api/guide.md) and `ok`.\n\n"
                    "Literal `wrapped\n"
                    "[x](/api/secret)` stays plumbing.\n\n"
                    "Double ``literal `tick` `` and [gone](gone.md) and `tail`.\n\n"
                    "Wrapped double ``wrapped\n"
                    "[y](/api/raw)`` stays plumbing.\n\n"
                    "Unclosed `tick and [still-broken](unclosed.md).\n\n"
                    "Next `ok` paragraph.\n"
                ),
                "docs/api/guide.md": "# API Guide\n",
            }
        )
        errors = audit.violations(root)
        self.assertEqual(5, len(errors), errors)
        joined = "\n".join(errors)
        self.assertIn("mobile/design/features/sample.md:4: broken link target `missing.md`", joined)
        self.assertIn(
            "mobile/design/features/sample.md:7: disallowed raw route or app URL scheme `/api/`",
            joined,
        )
        self.assertIn("mobile/design/features/sample.md:9: broken link target `gone.md`", joined)
        self.assertIn(
            "mobile/design/features/sample.md:12: disallowed raw route or app URL scheme `/api/`",
            joined,
        )
        self.assertIn(
            "mobile/design/features/sample.md:14: broken link target `unclosed.md`", joined
        )
        self.assertNotIn("broken link target `/api/secret`", joined)
        self.assertNotIn("broken link target `/api/raw`", joined)
        self.assertNotIn("guide.md", joined)

    def test_parses_commonmark_fences_and_angle_or_balanced_paren_links(self):
        root = self.make_repo(
            {
                "mobile/design/README.md": "# Mobile design\n\n- [Sample](features/sample.md)\n",
                "mobile/design/features/sample.md": (
                    "# Sample\n\n"
                    "- Code blocks start with\n"
                    "  ```` ``` ````.\n"
                    "- Broken [after inline ticks](missing.md) and `/api/secret`.\n\n"
                    "````markdown\n"
                    "```text\n"
                    "## Ignored heading\n"
                    "AuthenticatedWebActivity [example](ignored.md)\n"
                    "```\n"
                    "````\n\n"
                    "````markdown\n"
                    "```text\n"
                    "unclosed inner example\n"
                    "````\n\n"
                    "Real prose [after unclosed inner](still-missing.md).\n\n"
                    "~~~text\n"
                    "## Ignored tilde heading\n"
                    "AuthenticatedWebActivity /api/tilde\n"
                    "~~~\n\n"
                    "## Real section\n\n"
                    "Valid [docs](<https://example.com/ref#set(int)>), "
                    "[paren](https://example.com/v1_(beta)/api/x), "
                    "[local](<sample.md#real-section>), "
                    "[bad-anchor](<sample.md#ignored-heading>), "
                    "[bad-tilde](sample.md#ignored-tilde-heading).\n"
                ),
            }
        )
        errors = audit.violations(root)
        self.assertEqual(5, len(errors), errors)
        joined = "\n".join(errors)
        self.assertIn("mobile/design/features/sample.md:5: broken link target `missing.md`", joined)
        self.assertIn(
            "mobile/design/features/sample.md:5: disallowed raw route or app URL scheme `/api/`",
            joined,
        )
        self.assertIn(
            "mobile/design/features/sample.md:19: broken link target `still-missing.md`", joined
        )
        self.assertIn(
            "mobile/design/features/sample.md:28: missing anchor `sample.md#ignored-heading`",
            joined,
        )
        self.assertIn(
            "mobile/design/features/sample.md:28: missing anchor `sample.md#ignored-tilde-heading`",
            joined,
        )
        self.assertNotIn("ignored.md", joined)
        self.assertNotIn("AuthenticatedWebActivity", joined)
        self.assertNotIn("example.com", joined)
        self.assertNotIn("real-section", joined)

    def test_rejects_raw_api_fields_http_verbs_and_debug_catalog_refs(self):
        root = self.make_repo(
            {
                "mobile/design/README.md": (
                    "# Mobile design\n\n"
                    "Debug Catalogs live in `docs/`.\n"
                    "- [Principles](principles.md)\n"
                    "- [Shared](shared/components.md)\n"
                    "- [Developer options](features/developer-options.md)\n"
                    "- [Feature](features/f.md)\n"
                    "- [Android](platform/android/u.md)\n"
                ),
                "mobile/design/principles.md": (
                    "# Principles\n\n"
                    "Verify specimens in the Debug Catalog.\n"
                ),
                "mobile/design/shared/components.md": (
                    "# Components\n\n"
                    "For the Debug Catalog, see the platform engineering guide.\n"
                ),
                "mobile/design/features/developer-options.md": (
                    "# Developer options\n\n"
                    "Pushes the live interactive Design System Catalog inside Settings.\n"
                ),
                "mobile/design/features/f.md": (
                    "# Feature\n\n"
                    "Compare `updatedAt` and threadId before checking that neither sends a PUT.\n"
                    "Avoid `POST`, `PUT`, and HTTP GET or PATCH requests.\n"
                    "Compare examples in the Chat catalog and Debug Catalog.\n"
                    "Ordinary prose words like put, patch, get, delete, and `.patch` stay allowed.\n"
                ),
                "mobile/design/platform/android/u.md": (
                    "# Updates\n\n"
                    "Open Catalog<Page> from the Design System Catalog.\n"
                ),
            }
        )
        errors = audit.violations(root)
        joined = "\n".join(errors)
        for forbidden in (
            "raw API/wire JSON field `updatedAt`",
            "raw API/wire JSON field `threadId`",
            "raw HTTP protocol verb `PUT`",
            "raw HTTP protocol verb `POST`",
            "raw HTTP protocol verb `HTTP GET`",
            "raw HTTP protocol verb `PATCH`",
            "mobile/design/principles.md:3: disallowed Debug Catalog reference `Debug Catalog`",
            "mobile/design/shared/components.md:3: disallowed Debug Catalog reference `Debug Catalog`",
            "mobile/design/features/developer-options.md:3: disallowed Debug Catalog reference `Design System Catalog`",
            "Debug Catalog reference `Chat catalog`",
            "Debug Catalog reference `Catalog<Page>`",
        ):
            self.assertIn(forbidden, joined)
        self.assertNotIn("mobile/design/README.md", joined)
        self.assertNotIn("Ordinary prose words", joined)
        self.assertEqual(14, len(errors), errors)

    def test_reports_missing_or_unparsed_feature_switch_key_file(self):
        missing_root = self.make_repo(
            {
                "mobile/design/README.md": "# Mobile design\n\n- [P](principles.md)\n",
                "mobile/design/principles.md": "# Principles\n",
            },
            include_switch_keys=False,
        )
        missing_errors = audit.violations(missing_root)
        self.assertEqual(1, len(missing_errors), missing_errors)
        self.assertIn(
            "turbo/packages/core/src/feature-switch-key.ts:1: missing feature switch key source",
            missing_errors[0],
        )

        empty_root = self.make_repo(
            {
                "mobile/design/README.md": "# Mobile design\n\n- [P](principles.md)\n",
                "mobile/design/principles.md": "# Principles\n",
                "turbo/packages/core/src/feature-switch-key.ts": (
                    'export const FeatureSwitchKey = { Google: "_googleOAuthRemediation" } as const;\n'
                ),
            }
        )
        empty_errors = audit.violations(empty_root)
        self.assertEqual(1, len(empty_errors), empty_errors)
        self.assertIn(
            "turbo/packages/core/src/feature-switch-key.ts:1: no internal feature switch keys parsed",
            empty_errors[0],
        )

    def test_main_accepts_explicit_root(self):
        root = self.make_repo(
            {
                "mobile/design/README.md": "# Mobile design\n\n- [P](principles.md)\n",
                "mobile/design/principles.md": "# Principles\n",
            }
        )
        self.assertEqual(0, audit.main(["check-mobile-design-docs.py", str(root)]))

    def test_default_repo_root_points_to_repository(self):
        root = audit.default_repo_root()
        self.assertEqual(Path(__file__).resolve().parents[3], root)
        self.assertTrue((root / "mobile/design/README.md").is_file())


if __name__ == "__main__":
    unittest.main()
