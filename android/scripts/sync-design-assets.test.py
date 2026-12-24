"""Verify Lucide UI and adaptive shortcut drawable generation without network access."""

import io
import json
import runpy
import tarfile
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

SCRIPT = Path(__file__).with_name("sync-design-assets.py")
sync_assets = runpy.run_path(str(SCRIPT))
ANDROID_NS = "{http://schemas.android.com/apk/res/android}"

SAMPLE_SVG = (
    '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24">'
    '<path d="M4 12h16" />'
    '<circle cx="12" cy="12" r="2" fill="currentColor" />'
    "</svg>"
)


def make_archive(entries: dict[str, str]) -> io.BytesIO:
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w:gz") as archive:
        for name, content in entries.items():
            raw = content.encode("utf-8")
            info = tarfile.TarInfo(name)
            info.size = len(raw)
            archive.addfile(info, io.BytesIO(raw))
    buf.seek(0)
    return buf


class SyncDesignAssetsTest(unittest.TestCase):
    def test_vector_and_adaptive_foreground_render_expected_geometry_and_color(self):
        standard = sync_assets["vector"]("sample", SAMPLE_SVG, 2, 20, mirrored=True)
        root = ET.fromstring(standard)
        self.assertEqual(root.attrib[f"{ANDROID_NS}width"], "20dp")
        self.assertEqual(root.attrib[f"{ANDROID_NS}viewportWidth"], "24")
        self.assertEqual(root.attrib[f"{ANDROID_NS}autoMirrored"], "true")
        self.assertNotIn(f"{ANDROID_NS}tint", root.attrib)
        paths = root.findall("path")
        self.assertEqual(len(paths), 2)
        self.assertNotIn(f"{ANDROID_NS}fillColor", paths[0].attrib)
        self.assertEqual(paths[0].attrib[f"{ANDROID_NS}strokeColor"], "@android:color/black")
        self.assertEqual(paths[1].attrib[f"{ANDROID_NS}fillColor"], "@android:color/black")

        foreground = sync_assets["adaptive_foreground_vector"](
            "sample", SAMPLE_SVG, 2, 108, 44, "#653E00"
        )
        fg_root = ET.fromstring(foreground)
        self.assertEqual(fg_root.attrib[f"{ANDROID_NS}width"], "108dp")
        self.assertEqual(fg_root.attrib[f"{ANDROID_NS}height"], "108dp")
        self.assertEqual(fg_root.attrib[f"{ANDROID_NS}viewportWidth"], "108")
        self.assertEqual(fg_root.attrib[f"{ANDROID_NS}viewportHeight"], "108")
        self.assertNotIn(f"{ANDROID_NS}tint", fg_root.attrib)
        group = fg_root.find("group")
        self.assertIsNotNone(group)
        self.assertEqual(group.attrib[f"{ANDROID_NS}translateX"], "32")
        self.assertEqual(group.attrib[f"{ANDROID_NS}translateY"], "32")
        self.assertAlmostEqual(float(group.attrib[f"{ANDROID_NS}scaleX"]), 44.0 / 24.0, places=8)
        self.assertAlmostEqual(float(group.attrib[f"{ANDROID_NS}scaleY"]), 44.0 / 24.0, places=8)
        fg_paths = group.findall("path")
        self.assertEqual(len(fg_paths), 2)
        self.assertEqual(fg_paths[0].attrib[f"{ANDROID_NS}strokeColor"], "#653E00")
        self.assertEqual(fg_paths[0].attrib[f"{ANDROID_NS}strokeWidth"], "2")
        self.assertEqual(fg_paths[1].attrib[f"{ANDROID_NS}fillColor"], "#653E00")

    def test_build_files_emits_ui_and_shortcut_drawables_and_rejects_duplicates(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            android_dir = root / "android"
            system_dir = root / "system"
            (android_dir / "app/src/main/res/drawable").mkdir(parents=True)
            system_dir.mkdir(parents=True)
            (system_dir / "Lucide-LICENSE.txt").write_text("ISC terms.\n", encoding="utf-8")
            existing = android_dir / "app/src/main/res/drawable/ic_sample.xml"
            existing.write_text('<vector android:autoMirrored="true" />', encoding="utf-8")

            manifest = {
                "strokeWidth": 2,
                "intrinsicSize": 20,
                "icons": {"app": {"ic_sample": "sample"}},
                "shortcuts": {
                    "module": "app",
                    "canvasSize": 108,
                    "glyphSize": 44,
                    "color": "#653E00",
                    "icons": {"ic_shortcut_sample_foreground": "sample"},
                },
            }
            with tarfile.open(
                fileobj=make_archive({"package/icons/sample.svg": SAMPLE_SVG}), mode="r:gz"
            ) as archive:
                files = sync_assets["build_files"](manifest, archive, android_dir, system_dir)

            self.assertIn(existing, files)
            self.assertIn('android:autoMirrored="true"', files[existing])
            shortcut = android_dir / "app/src/main/res/drawable/ic_shortcut_sample_foreground.xml"
            self.assertIn(shortcut, files)
            self.assertIn('android:strokeColor="#653E00"', files[shortcut])

            manifest["shortcuts"]["icons"] = {"ic_sample": "sample"}
            with tarfile.open(
                fileobj=make_archive({"package/icons/sample.svg": SAMPLE_SVG}), mode="r:gz"
            ) as archive:
                with self.assertRaisesRegex(ValueError, "Duplicate generated drawable"):
                    sync_assets["build_files"](manifest, archive, android_dir, system_dir)

    def test_rejects_invalid_adaptive_dimensions_colors_and_missing_svg(self):
        for canvas, glyph in ((0, 44), (108, 0), (108, 120)):
            with self.assertRaisesRegex(ValueError, "invalid adaptive"):
                sync_assets["adaptive_foreground_vector"](
                    "sample", SAMPLE_SVG, 2, canvas, glyph, "#653E00"
                )
        with self.assertRaisesRegex(ValueError, "invalid color"):
            sync_assets["adaptive_foreground_vector"](
                "sample", SAMPLE_SVG, 2, 108, 44, "not-a-color"
            )
        with tarfile.open(fileobj=make_archive({}), mode="r:gz") as archive:
            with self.assertRaisesRegex(ValueError, "Missing Lucide icon"):
                sync_assets["read_svg"](archive, "missing")

    def test_checked_in_shortcut_drawables_match_manifest_contract(self):
        android_dir = SCRIPT.parents[1]
        manifest_path = (
            android_dir
            / "core/ui/src/main/kotlin/ai/okou/android/designsystem/foundations/icons.json"
        )
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        shortcuts = manifest["shortcuts"]
        drawables = android_dir / shortcuts["module"] / "src/main/res/drawable"
        expected_inset = sync_assets["number"](
            (shortcuts["canvasSize"] - shortcuts["glyphSize"]) / 2.0
        )
        expected_scale = shortcuts["glyphSize"] / 24.0
        for resource, lucide in shortcuts["icons"].items():
            path = drawables / f"{resource}.xml"
            text = path.read_text(encoding="utf-8")
            self.assertIn(f"<!-- Lucide {lucide} ", text)
            root = ET.fromstring(text)
            self.assertEqual(root.attrib[f"{ANDROID_NS}width"], f'{shortcuts["canvasSize"]}dp')
            self.assertNotIn(f"{ANDROID_NS}tint", root.attrib)
            group = root.find("group")
            self.assertIsNotNone(group)
            self.assertEqual(group.attrib[f"{ANDROID_NS}translateX"], expected_inset)
            self.assertEqual(group.attrib[f"{ANDROID_NS}translateY"], expected_inset)
            self.assertAlmostEqual(
                float(group.attrib[f"{ANDROID_NS}scaleX"]), expected_scale, places=8
            )
            paths = group.findall("path")
            self.assertTrue(paths)
            for node in paths:
                self.assertEqual(node.attrib[f"{ANDROID_NS}strokeColor"], shortcuts["color"])


if __name__ == "__main__":
    unittest.main()
