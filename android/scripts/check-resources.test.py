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

    def use(self, *refs, relative="app/src/main/kotlin/Usage.kt"):
        body = "\n".join(f"val r{i} = {ref}" for i, ref in enumerate(refs))
        self.write(relative, f"{body}\n")

    def test_prefix_applies_to_library_drawables_including_aliases_and_variants(self):
        self.write(f"{APP}/drawable/ic_home.xml", "<vector/>")
        self.write(f"{CORE}/drawable-night/ic_back.xml", "<vector/>")
        self.write("feature/tasks/src/release/res/drawable-hdpi/card.9.png")
        self.values(f"{FEATURE}/values/icons.xml", '<item type="drawable" name="icon">@drawable/okou_logo</item>')
        self.write("core/ui/src/androidTest/res/drawable/test.png")
        self.use("R.drawable.ic_home", "R.drawable.ic_back", "R.drawable.card", "R.drawable.icon")
        errors = audit.violations(self.root)
        self.assertEqual(3, len(errors), errors)
        self.assertTrue(all("okou_" in error for error in errors))
        for expected in ("ic_back.xml", "card.9.png", "icons.xml"):
            self.assertTrue(any(expected in error for error in errors))

    def test_only_vector_android_tint_is_rejected_regardless_of_namespace_prefix(self):
        namespace = 'xmlns:a="http://schemas.android.com/apk/res/android"'
        self.write(f"{APP}/drawable/bad.xml", f'<vector {namespace} a:tint="@color/accent"/>')
        self.write(f"{CORE}/drawable/okou_icon.xml", '<vector xmlns:t="urn:tools" t:tint="red"/>')
        self.write(f"{APP}/drawable/good.xml", f'<bitmap {namespace} a:tint="@color/accent"/>')
        self.use("R.drawable.bad", "R.drawable.okou_icon", "R.drawable.good")
        errors = audit.violations(self.root)
        self.assertEqual(1, len(errors), errors)
        self.assertIn("bad.xml", errors[0])
        self.assertIn("android:tint", errors[0])

    def test_ownership_uses_resource_type_and_name_across_files_and_qualifiers(self):
        self.write(f"{APP}/drawable/okou_card.9.png")
        self.write(f"{CORE}/drawable-night/okou_card.xml", "<vector/>")
        self.values(f"{CORE}/values/colors.xml", '<color name="accent">#fff</color>')
        self.values(f"{CORE}/values-night/colors.xml", '<color name="accent">#000</color>')
        self.values(f"{FEATURE}/values/items.xml", '<item type="color" name="accent">#fff</item>')
        self.values(f"{FEATURE}/values/dimens.xml", '<dimen name="accent">4dp</dimen>')
        self.use("R.drawable.okou_card", "R.color.accent", "R.dimen.accent")
        errors = audit.violations(self.root)
        self.assertEqual(2, len(errors), errors)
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
        self.use("R.color.accent", "R.layout.card")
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
        self.use("R.styleable.Card", "R.styleable.Chip_accent")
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
        self.use("R.string.title", "R.plurals.count", "R.string.brand")
        self.assertEqual([], audit.violations(self.root))

    def test_apk_only_strings_require_all_app_translations(self):
        self.values("app/src/apk/res/values/title.xml", TITLE)
        self.use("R.string.title", relative="app/src/apk/kotlin/ApkOnly.kt")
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
        self.use("R.string.title")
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
        self.use("R.string.title", "R.plurals.count")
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
        self.assertEqual(2, len(errors), errors)
        self.assertTrue(all("DOCTYPE" in error for error in errors))

    def test_cross_module_and_variant_usage_marks_library_resources_used(self):
        self.write("app/build.gradle.kts", 'android { namespace = "ai.okou.android" }\n')
        self.write("core/ui/build.gradle.kts", 'android { namespace = "ai.okou.android.core.ui" }\n')
        self.write("feature/tasks/build.gradle.kts", 'android { namespace = "ai.okou.android.feature.tasks" }\n')
        self.values(
            f"{CORE}/values/strings.xml",
            '<string name="shared_label" translatable="false">Shared</string>'
            '<string name="play_only" translatable="false">Play</string>'
            '<string name="dead_shared" translatable="false">Dead</string>',
        )
        self.write(f"{CORE}/drawable/okou_mark.xml", "<vector/>")
        self.values(
            f"{FEATURE}/values/strings.xml",
            '<string name="apk_only" translatable="false">APK</string>',
        )
        self.write(
            "feature/tasks/src/main/kotlin/TaskView.kt",
            "import ai.okou.android.core.ui.R as UiR\n"
            "val a = UiR.string.shared_label\n"
            "val b = ai.okou.android.core.ui.R.drawable.okou_mark\n",
        )
        self.write(
            "app/src/apk/kotlin/ApkUpdater.kt",
            "import ai.okou.android.feature.tasks.R as TasksR\nval c = TasksR.string.apk_only\n",
        )
        self.write(
            "app/src/play/kotlin/PlayUpdater.kt",
            "import ai.okou.android.core.ui.R as UiR\nval d = UiR.string.play_only\n",
        )
        self.assertEqual(
            [f"{CORE}/values/strings.xml: unused string/dead_shared"],
            audit.violations(self.root),
        )

    def test_transitive_xml_reachability_and_dead_chains(self):
        self.write(
            "app/src/main/AndroidManifest.xml",
            '<manifest xmlns:android="http://schemas.android.com/apk/res/android">'
            '<application android:theme="@style/Theme.Okou.Child" android:icon="@mipmap/ic_app">'
            '<receiver><meta-data android:resource="@xml/widget_info"/></receiver>'
            "</application></manifest>",
        )
        self.values(
            f"{APP}/values/themes.xml",
            '<style name="Theme.Okou"><item name="android:windowBackground">@color/window_bg</item></style>'
            '<style name="Theme.Okou.Child"><item name="customAccent">@color/accent_color</item></style>'
            '<style name="Theme.OrphanBase"/>'
            '<style name="Theme.OrphanBase.Detached" parent="Theme.Material3.Light"/>',
        )
        self.values(f"{APP}/values/attrs.xml", '<attr name="customAccent" format="color"/>')
        self.values(
            f"{APP}/values/colors.xml",
            '<color name="window_bg">#fff</color>'
            '<color name="accent_color">#111</color>'
            '<color name="night_only">#222</color>'
            '<color name="dead_leaf">#333</color>',
        )
        self.values(f"{APP}/values-night/colors.xml", '<color name="window_bg">@color/night_only</color>')
        self.write(
            f"{APP}/mipmap-anydpi/ic_app.xml",
            '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">'
            '<foreground android:drawable="@drawable/ic_fg"/></adaptive-icon>',
        )
        self.write(f"{APP}/drawable/ic_fg.xml", "<vector/>")
        self.write(
            f"{APP}/xml/widget_info.xml",
            '<appwidget-provider xmlns:android="http://schemas.android.com/apk/res/android"'
            ' android:initialLayout="@layout/widget_view"/>',
        )
        self.write(
            f"{APP}/layout/widget_view.xml",
            '<FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"'
            ' android:background="@drawable/anim_bg"/>',
        )
        self.write(
            f"{APP}/drawable/anim_bg.xml",
            '<animated-vector xmlns:android="http://schemas.android.com/apk/res/android"'
            ' xmlns:aapt="http://schemas.android.com/aapt">'
            '<aapt:attr name="android:animation">'
            '<objectAnimator android:interpolator="@interpolator/ease"/>'
            "</aapt:attr></animated-vector>",
        )
        self.write(f"{APP}/interpolator/ease.xml", "<pathInterpolator/>")
        self.write(
            f"{APP}/layout/dead_layout.xml",
            '<FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"'
            ' android:background="@color/dead_leaf"/>',
        )
        self.use("R.style.Theme_OrphanBase_Detached")
        self.assertCountEqual(
            [
                f"{APP}/layout/dead_layout.xml: unused layout/dead_layout",
                f"{APP}/values/colors.xml: unused color/dead_leaf",
                f"{APP}/values/themes.xml: unused style/Theme.OrphanBase",
            ],
            audit.violations(self.root),
        )

    def test_ignores_comments_literals_tools_external_r_and_tests(self):
        self.write("app/build.gradle.kts", 'android { namespace = "ai.okou.android" }\n')
        self.write("core/ui/build.gradle.kts", 'android { namespace = "ai.okou.android.core.ui" }\n')
        self.values(
            f"{CORE}/values/strings.xml",
            '<string name="in_comment" translatable="false">A</string>'
            '<string name="in_literal" translatable="false">B</string>'
            '<string name="in_template" translatable="false">C</string>'
            '<string name="in_tools" translatable="false">D</string>'
            '<string name="in_android_r" translatable="false">E</string>'
            '<string name="in_external_r" translatable="false">F</string>'
            '<string name="in_aliased_external_r" translatable="false">F2</string>'
            '<string name="in_test" translatable="false">G</string>'
            '<string name="unused_import" translatable="false">H</string>',
        )
        self.write(
            f"{APP}/layout/preview.xml",
            '<TextView xmlns:tools="http://schemas.android.com/tools" tools:text="@string/in_tools"/>',
        )
        self.write(
            "app/src/main/kotlin/Screen.kt",
            "import ai.okou.android.core.ui.R as UiR\n"
            "import ai.okou.android.core.ui.R.string.unused_import\n"
            "import com.clerk.ui.R as ClerkR\n"
            "// UiR.string.in_comment\n"
            'val lit = "UiR.string.in_literal"\n'
            'val tmpl = "${UiR.string.in_template}"\n'
            "val fw = android.R.string.in_android_r\n"
            "val ext = ClerkR.string.in_external_r\n"
            "val layout = R.layout.preview\n",
        )
        self.write(
            "app/src/main/kotlin/ExternalAlias.kt",
            "import com.clerk.ui.R as R\nval extAlias = R.string.in_aliased_external_r\n",
        )
        self.write(
            "app/src/test/kotlin/ScreenTest.kt",
            "import ai.okou.android.core.ui.R as UiR\nval t = UiR.string.in_test\n",
        )
        self.assertCountEqual(
            [
                f"{CORE}/values/strings.xml: unused string/in_aliased_external_r",
                f"{CORE}/values/strings.xml: unused string/in_android_r",
                f"{CORE}/values/strings.xml: unused string/in_comment",
                f"{CORE}/values/strings.xml: unused string/in_external_r",
                f"{CORE}/values/strings.xml: unused string/in_literal",
                f"{CORE}/values/strings.xml: unused string/in_test",
                f"{CORE}/values/strings.xml: unused string/in_tools",
                f"{CORE}/values/strings.xml: unused string/unused_import",
            ],
            audit.violations(self.root),
        )

    def test_supports_direct_type_wildcard_imports_and_dotted_names(self):
        self.values(
            f"{CORE}/values/strings.xml",
            '<string name="direct_one" translatable="false">1</string>'
            '<string name="aliased_one" translatable="false">2</string>'
            '<string name="type_imported" translatable="false">3</string>'
            '<string name="wildcard_one" translatable="false">4</string>',
        )
        self.values(f"{CORE}/values/themes.xml", '<style name="Theme.Okou.Modal"/>')
        self.write(
            "app/src/main/kotlin/Imports.kt",
            "import ai.okou.android.core.ui.R.string.direct_one\n"
            "import ai.okou.android.core.ui.R.string.aliased_one as Renamed\n"
            "import ai.okou.android.core.ui.R.string as UiStrings\n"
            "import ai.okou.android.core.ui.R.style.*\n"
            "val a = direct_one\n"
            "val b = Renamed\n"
            "val c = UiStrings.type_imported\n"
            "val d = Theme_Okou_Modal\n",
        )
        self.write(
            "app/src/main/kotlin/Wildcard.kt",
            "import ai.okou.android.core.ui.R.string.*\nval e = wildcard_one\n",
        )
        self.assertEqual([], audit.violations(self.root))

    def test_rejects_unused_resources_ignore_in_libraries_only(self):
        tools = 'xmlns:tools="http://schemas.android.com/tools"'
        self.write(
            f"{CORE}/values/strings.xml",
            f"<resources {tools}>"
            '<string name="a" translatable="false" tools:ignore="UnusedResources">A</string>'
            '<string name="b" translatable="false" tools:ignore="PluralsCandidate, UnusedResources">B</string>'
            '<string name="c" translatable="false" tools:ignore="PluralsCandidate">C</string>'
            "</resources>",
        )
        self.write(
            f"{CORE}/drawable/okou_logo.xml",
            '<vector xmlns:t="http://schemas.android.com/tools" t:ignore="UnusedResources"/>',
        )
        self.write(
            f"{APP}/values/strings.xml",
            f"<resources {tools}>"
            '<string name="app_ok" translatable="false" tools:ignore="UnusedResources">App</string>'
            "</resources>",
        )
        self.use("R.string.a", "R.string.b", "R.string.c", "R.drawable.okou_logo", "R.string.app_ok")
        errors = audit.violations(self.root)
        self.assertEqual(3, len(errors), errors)
        self.assertTrue(any("string/a" in e and "UnusedResources" in e for e in errors))
        self.assertTrue(any("string/b" in e and "UnusedResources" in e for e in errors))
        self.assertTrue(any("okou_logo.xml" in e and "UnusedResources" in e for e in errors))

    def test_raw_xml_files_are_treated_as_opaque_resources(self):
        self.write(
            f"{APP}/raw/sample_doc.xml",
            '<!DOCTYPE html><doc ref="@string/not_referenced_by_raw"/>',
        )
        self.write(f"{APP}/raw/unused_doc.xml", "<!DOCTYPE html><unclosed>")
        self.values(
            f"{APP}/values/strings.xml",
            '<string name="not_referenced_by_raw" translatable="false">Raw</string>',
        )
        self.use("R.raw.sample_doc")
        self.assertCountEqual(
            [
                f"{APP}/raw/unused_doc.xml: unused raw/unused_doc",
                f"{APP}/values/strings.xml: unused string/not_referenced_by_raw",
            ],
            audit.violations(self.root),
        )

    def test_styleable_inline_attrs_and_wildcard_imports(self):
        self.values(
            f"{CORE}/values/attrs.xml",
            '<declare-styleable name="Panel"><attr name="panelRadius" format="dimension"/></declare-styleable>'
            '<declare-styleable name="WildcardBox"><attr name="boxPad" format="dimension"/></declare-styleable>'
            '<declare-styleable name="DeadBox"><attr name="deadPad" format="dimension"/></declare-styleable>',
        )
        self.write(
            "app/src/main/kotlin/Styleables.kt",
            "import ai.okou.android.core.ui.R as UiR\n"
            "import ai.okou.android.core.ui.R.styleable.*\n"
            "val panel = UiR.styleable.Panel\n"
            "val pad = WildcardBox_boxPad\n",
        )
        self.assertCountEqual(
            [
                f"{CORE}/values/attrs.xml: unused attr/deadPad",
                f"{CORE}/values/attrs.xml: unused declare-styleable/DeadBox",
            ],
            audit.violations(self.root),
        )

    def test_malformed_xml_does_not_cascade_into_unused_errors(self):
        self.write("app/src/main/AndroidManifest.xml", "<manifest>")
        self.values(f"{APP}/values/themes.xml", '<style name="Theme.Okou"/>')
        errors = audit.violations(self.root)
        self.assertEqual(1, len(errors), errors)
        self.assertIn("AndroidManifest.xml", errors[0])

    def test_rejects_dynamic_get_identifier_in_production_sources(self):
        self.write(
            "app/src/main/kotlin/DynamicLookup.kt",
            "import android.content.res.Resources\n"
            "// resources.getIdentifier(\"in_comment\", \"string\", pkg)\n"
            'val literal = "resources.getIdentifier(\'in_string\', \'string\', pkg)"\n'
            "fun lookup(res: Resources, name: String, pkg: String) {\n"
            '    val a = res.getIdentifier(name, "string", pkg)\n'
            '    val b = with(res) { `getIdentifier`(name, "drawable", pkg) }\n'
            "    val c = Resources::getIdentifier\n"
            '    val d = "${res?.getIdentifier(name, "color", pkg)}"\n'
            "    val ok = getIdentifierForTest()\n"
            "}\n",
        )
        self.write(
            "app/src/play/kotlin/PlayDynamicLookup.kt",
            'fun playLookup(res: android.content.res.Resources) = res.getIdentifier("x", "string", "p")\n',
        )
        self.write(
            "app/src/test/kotlin/DynamicLookupTest.kt",
            'fun testLookup(res: android.content.res.Resources) = res.getIdentifier("x", "string", "p")\n',
        )
        errors = audit.violations(self.root)
        self.assertEqual(5, len(errors), errors)
        for expected in (
            "app/src/main/kotlin/DynamicLookup.kt:5:",
            "app/src/main/kotlin/DynamicLookup.kt:6:",
            "app/src/main/kotlin/DynamicLookup.kt:7:",
            "app/src/main/kotlin/DynamicLookup.kt:8:",
            "app/src/play/kotlin/PlayDynamicLookup.kt:1:",
        ):
            self.assertTrue(any(error.startswith(expected) and "getIdentifier" in error for error in errors), errors)


if __name__ == "__main__":
    unittest.main()
