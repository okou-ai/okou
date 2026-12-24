#!/usr/bin/env python3
"""Exercise Android resource policies with small module trees."""

import importlib.util
import tempfile
import unittest
from pathlib import Path


SPEC = importlib.util.spec_from_file_location(
    "check_resources", Path(__file__).with_name("check-resources.py")
)
assert SPEC is not None and SPEC.loader is not None
audit = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(audit)

APP = "app/src/main/res"
CORE = "core/ui/src/main/res"
FEATURE = "feature/tasks/src/main/res"
TITLE = '<string name="title">Tasks</string>'
COUNT = '<plurals name="count"><item quantity="other">%d tasks</item></plurals>'


class ResourcePolicyTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)

    def write(self, relative, text=""):
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text)

    def values(self, relative, content):
        self.write(relative, f"<resources>{content}</resources>")

    def test_prefix_applies_to_library_drawables_including_aliases_and_variants(self):
        self.write(f"{APP}/drawable/ic_home.xml", "<vector/>")
        self.write(f"{CORE}/drawable-night/ic_back.xml", "<vector/>")
        self.write("feature/tasks/src/release/res/drawable-hdpi/card.9.png")
        self.values(f"{FEATURE}/values/icons.xml", '<item type="drawable" name="icon">@drawable/okou_logo</item>')
        self.write("core/ui/src/androidTest/res/drawable/test.png")
        errors = audit.violations(self.root)
        self.assertEqual(3, len(errors))
        self.assertTrue(all("okou_" in error for error in errors))
        for expected in ("ic_back.xml", "card.9.png", "icons.xml"):
            self.assertTrue(any(expected in error for error in errors))

    def test_only_vector_android_tint_is_rejected_regardless_of_namespace_prefix(self):
        namespace = 'xmlns:a="http://schemas.android.com/apk/res/android"'
        self.write(f"{APP}/drawable/bad.xml", f'<vector {namespace} a:tint="@color/accent"/>')
        self.write(f"{CORE}/drawable/okou_icon.xml", '<vector xmlns:t="urn:tools" t:tint="red"/>')
        self.write(f"{APP}/drawable/good.xml", f'<bitmap {namespace} a:tint="@color/accent"/>')
        errors = audit.violations(self.root)
        self.assertEqual(1, len(errors))
        self.assertIn("bad.xml", errors[0])
        self.assertIn("android:tint", errors[0])

    def test_ownership_uses_resource_type_and_name_across_files_and_qualifiers(self):
        self.write(f"{APP}/drawable/okou_card.9.png")
        self.write(f"{CORE}/drawable-night/okou_card.xml", "<vector/>")
        self.values(f"{CORE}/values/colors.xml", '<color name="accent">#fff</color>')
        self.values(f"{CORE}/values-night/colors.xml", '<color name="accent">#000</color>')
        self.values(f"{FEATURE}/values/items.xml", '<item type="color" name="accent">#fff</item>')
        self.values(f"{FEATURE}/values/dimens.xml", '<dimen name="accent">4dp</dimen>')
        errors = audit.violations(self.root)
        self.assertEqual(2, len(errors))
        self.assertTrue(any("drawable/okou_card" in e and APP in e and CORE in e for e in errors))
        self.assertTrue(any("color/accent" in e and CORE in e and FEATURE in e for e in errors))

    def test_values_share_resource_names_with_files_of_the_same_type(self):
        selector = (
            '<selector xmlns:android="http://schemas.android.com/apk/res/android">'
            '<item android:color="#fff"/></selector>'
        )
        self.values(f"{CORE}/values/colors.xml", '<color name="accent">#000</color>')
        self.write(f"{CORE}/color-night/accent.xml", selector)
        self.values(f"{APP}/values/layouts.xml", '<item type="layout" name="card">@layout/compact</item>')
        self.write(f"{APP}/layout/compact.xml", "<View/>")
        self.assertEqual([], audit.violations(self.root))

        self.write(f"{APP}/color/accent.xml", selector)
        self.write(f"{FEATURE}/layout/card.xml", "<View/>")
        errors = audit.violations(self.root)
        self.assertEqual(2, len(errors), errors)
        self.assertTrue(any("duplicate color/accent" in e and APP in e and CORE in e for e in errors))
        self.assertTrue(any("duplicate layout/card" in e and APP in e and FEATURE in e for e in errors))

    def test_styleable_attributes_define_resources_but_references_do_not(self):
        self.values(f"{CORE}/values/attrs.xml", '<attr name="accent" format="color"/>')
        self.values(
            f"{APP}/values/attrs.xml",
            '<declare-styleable name="Card"><attr name="accent"/></declare-styleable>',
        )
        self.values(
            f"{FEATURE}/values/attrs.xml",
            '<declare-styleable name="Chip"><attr name="accent" format="string"/></declare-styleable>',
        )
        errors = audit.violations(self.root)
        self.assertEqual(1, len(errors), errors)
        self.assertIn("duplicate attr/accent", errors[0])
        self.assertIn(CORE, errors[0])
        self.assertIn(FEATURE, errors[0])

    def test_parity_combines_files_but_excludes_constants_and_non_locale_variants(self):
        self.values(f"{APP}/values/title.xml", TITLE)
        self.values(f"{APP}/values/count.xml", COUNT)
        self.values(f"{APP}/values/brands.xml", '<string name="brand" translatable="false">Okou</string>')
        for locale in audit.TRANSLATIONS:
            self.values(f"{APP}/{locale}/copy.xml", TITLE + COUNT)
        self.values(f"{APP}/values-v31/override.xml", TITLE)
        self.values("app/src/debug/res/values/override.xml", TITLE)
        self.values("app/src/play/res/values/override.xml", TITLE)
        self.values("app/src/debug/res/values-de-night/override.xml", TITLE)
        self.assertEqual([], audit.violations(self.root))

    def test_apk_only_strings_require_all_app_translations(self):
        self.values("app/src/apk/res/values/title.xml", TITLE)
        errors = audit.violations(self.root)
        self.assertIn("app/src/apk/res/values-de: missing string/title", errors)

    def test_qualified_resources_cannot_introduce_untranslated_keys(self):
        self.values(f"{CORE}/values-night/labels.xml", TITLE)
        self.values(f"{CORE}/values-de-v31/labels.xml", COUNT)
        self.assertCountEqual(
            [f"{CORE}/values-night: extra string/title", f"{CORE}/values-de-v31: extra plurals/count"],
            audit.violations(self.root),
        )

    def test_missing_directories_cannot_be_hidden_by_other_modules_or_variants(self):
        self.values(f"{CORE}/values/labels.xml", TITLE)
        self.values(f"{CORE}/values-de-night/labels.xml", TITLE)
        self.values(f"{FEATURE}/values-de/labels.xml", TITLE)
        errors = audit.violations(self.root)
        for tag in ("b+zh+Hans", "b+zh+Hant", "de", "es", "fr", "hi", "in", "it", "ja", "ko", "pt"):
            self.assertIn(f"{CORE}/values-{tag}: missing string/title", errors)
        self.assertIn(f"{FEATURE}/values-de: extra string/title", errors)
        self.assertTrue(any("duplicate string/title" in error for error in errors))

    def test_parity_detects_plural_type_changes_and_extra_localized_keys(self):
        self.values(f"{FEATURE}/values/copy.xml", TITLE + COUNT)
        for locale in audit.TRANSLATIONS:
            content = TITLE + COUNT if locale != "values-in" else TITLE + '<string name="count">Tasks</string>'
            self.values(f"{FEATURE}/{locale}/copy.xml", content)
        self.assertCountEqual(
            [f"{FEATURE}/values-in: missing plurals/count", f"{FEATURE}/values-in: extra string/count"],
            audit.violations(self.root),
        )

    def test_malformed_xml_reports_its_file(self):
        self.write(f"{APP}/values/broken.xml", "<resources>")
        errors = audit.violations(self.root)
        self.assertEqual(1, len(errors))
        self.assertIn("broken.xml", errors[0])

    def test_rejects_document_types_in_values_and_drawables(self):
        self.write(f"{APP}/values/a.xml", "<!DOCTYPE resources><resources/>")
        self.write(f"{CORE}/drawable/okou_b.xml", "<!DOCTYPE vector><vector/>")
        errors = audit.violations(self.root)
        self.assertEqual(2, len(errors))
        self.assertTrue(all("DOCTYPE" in error for error in errors))


if __name__ == "__main__":
    unittest.main()
