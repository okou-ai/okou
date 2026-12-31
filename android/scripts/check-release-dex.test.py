"""Exercise post-build DEX method-health checks across APK and AAB fixtures."""

import gzip
from io import StringIO
import os
from pathlib import Path
import runpy
import struct
import tempfile
import unittest
import unittest.mock
import zipfile

SCRIPT = Path(__file__).with_name("check-release-dex.py")
DEX = runpy.run_path(str(SCRIPT))


def encode_uleb128(value):
    out = bytearray()
    while True:
        byte = value & 0x7F
        value >>= 7
        if value:
            out.append(byte | 0x80)
        else:
            out.append(byte)
            return bytes(out)


def build_dex(methods):
    """Build a minimal valid DEX 039 binary containing the given methods.

    Each method entry is (class_desc, method_name, param_descs, regs, insns).
    """
    strings = sorted(
        {
            "Ljava/lang/Object;",
            "V",
            *(m[0] for m in methods),
            *(m[1] for m in methods),
            *(p for m in methods for p in m[2]),
            *("V" + "".join("L" if p.startswith(("L", "[")) else p for p in m[2]) for m in methods),
        }
    )
    str_index = {s: i for i, s in enumerate(strings)}
    types = sorted(
        {
            "Ljava/lang/Object;",
            "V",
            *(m[0] for m in methods),
            *(p for m in methods for p in m[2]),
        }
    )
    type_index = {t: i for i, t in enumerate(types)}
    protos = sorted({("V", tuple(m[2])) for m in methods})
    proto_index = {p: i for i, p in enumerate(protos)}
    method_ids = sorted({(m[0], m[1], tuple(m[2])) for m in methods})
    method_index = {k: i for i, k in enumerate(method_ids)}
    class_descs = sorted({m[0] for m in methods})

    header_size = 112
    str_ids_off = header_size
    type_ids_off = str_ids_off + len(strings) * 4
    proto_ids_off = type_ids_off + len(types) * 4
    method_ids_off = proto_ids_off + len(protos) * 12
    class_defs_off = method_ids_off + len(method_ids) * 8
    data_off = class_defs_off + len(class_descs) * 32

    body = bytearray()

    def align4():
        while (data_off + len(body)) % 4:
            body.append(0)

    str_data_offs = []
    for text in strings:
        str_data_offs.append(data_off + len(body))
        encoded = text.encode("utf-8")
        body += encode_uleb128(len(text)) + encoded + b"\x00"

    proto_param_offs = []
    for _, params in protos:
        if not params:
            proto_param_offs.append(0)
            continue
        align4()
        proto_param_offs.append(data_off + len(body))
        body += struct.pack("<I", len(params))
        for param in params:
            body += struct.pack("<H", type_index[param])

    by_class = {}
    for cls, name, params, regs, insns in methods:
        by_class.setdefault(cls, []).append((method_index[(cls, name, tuple(params))], regs, insns))

    class_data_offs = {}
    for cls in class_descs:
        entries = sorted(by_class[cls], key=lambda item: item[0])
        code_entries = []
        for midx, regs, insns in entries:
            align4()
            code_off = data_off + len(body)
            body += struct.pack("<HHHHII", regs, 0, 0, 0, 0, insns) + b"\x0e\x00"
            code_entries.append((midx, code_off))
        class_data_offs[cls] = data_off + len(body)
        body += encode_uleb128(0) + encode_uleb128(0) + encode_uleb128(len(code_entries)) + encode_uleb128(0)
        prev = 0
        for midx, code_off in code_entries:
            body += encode_uleb128(midx - prev) + encode_uleb128(0x0009) + encode_uleb128(code_off)
            prev = midx

    header = bytearray(header_size)
    header[0:8] = b"dex\n039\x00"
    struct.pack_into(
        "<12I",
        header,
        56,
        len(strings),
        str_ids_off,
        len(types),
        type_ids_off,
        len(protos),
        proto_ids_off,
        0,
        0,
        len(method_ids),
        method_ids_off,
        len(class_descs),
        class_defs_off,
    )
    out = bytearray(header)
    for off in str_data_offs:
        out += struct.pack("<I", off)
    for t in types:
        out += struct.pack("<I", str_index[t])
    for (ret, params), poff in zip(protos, proto_param_offs, strict=True):
        shorty = "V" + "".join("L" if p.startswith(("L", "[")) else p for p in params)
        out += struct.pack("<3I", str_index[shorty], type_index[ret], poff)
    for cls, name, params in method_ids:
        out += struct.pack("<HHI", type_index[cls], proto_index[("V", params)], str_index[name])
    for cls in class_descs:
        out += struct.pack(
            "<8I",
            type_index[cls],
            0x1,
            type_index["Ljava/lang/Object;"],
            0,
            0xFFFFFFFF,
            0,
            class_data_offs[cls],
            0,
        )
    out += body
    return bytes(out)


class ReleaseDexHealthTest(unittest.TestCase):
    def write_package(self, path, dex_bytes, *, is_aab=False):
        entry = "base/dex/classes.dex" if is_aab else "classes.dex"
        with zipfile.ZipFile(path, "w") as archive:
            archive.writestr(entry, dex_bytes)

    def test_clean_apk_and_aab_pass_without_warnings(self):
        dex = build_dex([("La/b;", "c", ("I",), 255, 10000)])
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for name, is_aab in (("app.apk", False), ("app.aab", True)):
                pkg = root / name
                self.write_package(pkg, dex, is_aab=is_aab)
                stderr = StringIO()
                with unittest.mock.patch("sys.stderr", stderr):
                    summary = DEX["check_package"](pkg)
                self.assertEqual(summary["maxInsns"], 10000)
                self.assertEqual(summary["maxRegs"], 255)
                self.assertEqual(summary["warnings"], [])
                self.assertEqual(stderr.getvalue(), "")

    def test_warns_for_app_owned_methods_including_merged_outer_frames_and_ignores_third_party(self):
        dex = build_dex(
            [
                ("Luz1;", "a", ("I", "Ljava/lang/String;"), 256, 10001),
                ("Luz1;", "b", (), 12, 16382),
                ("Lqk2;", "h", ("I",), 73, 20904),
            ]
        )
        mapping_text = (
            "coil3.svg.internal.ParseSvg_androidKt -> uz1:\n"
            "    1:10:void ai.okou.android.chat.InlinedHelper.helper():5:5 -> a\n"
            "    1:10:void ai.okou.android.chat.ChatComposerFieldKt.ChatComposerField(int,java.lang.String):10:20 -> a\n"
            "    1:10:void ParseSvg_androidKt.ChatComposerField(int,java.lang.String):0 -> a\n"
            '      # {"id":"com.android.tools.r8.synthesized"}\n'
            '      # {"id":"com.android.tools.r8.residualsignature","signature":"(ILjava/lang/String;)V"}\n'
            "    1:10:void ai.okou.android.chat.ChatComposerFieldKt.Helper():30:40 -> b\n"
            "org.htmlunit.cssparser.parser.javacc.CSS3ParserTokenManager -> qk2:\n"
            "    1:10:int jjMoveNfa_0(int):10:20 -> h\n"
        )
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            aab = root / "app-play.aab"
            self.write_package(aab, dex, is_aab=True)
            mapping_gz = root / "mapping.txt.gz"
            mapping_gz.write_bytes(gzip.compress(mapping_text.encode("utf-8")))
            stderr = StringIO()
            with unittest.mock.patch.dict(os.environ, GITHUB_ACTIONS="true"), unittest.mock.patch("sys.stderr", stderr):
                summary = DEX["check_package"](aab, mapping_gz)
            self.assertEqual(len(summary["warnings"]), 2)
            output = stderr.getvalue()
            self.assertIn("::warning::DEX method health:", output)
            self.assertIn("ai.okou.android.chat.ChatComposerFieldKt.ChatComposerField", output)
            self.assertNotIn("InlinedHelper", output)
            self.assertNotIn("jjMoveNfa_0", output)
            self.assertIn("regs=256 > 255", output)
            self.assertIn("insns=16382 > 10000", output)

    def test_maps_clean_maximum_and_disambiguates_overloads_across_dex_files(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            apk = root / "app.apk"
            with zipfile.ZipFile(apk, "w") as archive:
                archive.writestr("classes.dex", build_dex([("La;", "x", ("Lb;",), 40, 17000)]))
                archive.writestr("classes2.dex", build_dex([("Lc;", "y", (), 200, 50)]))
            mapping = root / "mapping.txt"
            mapping.write_text(
                "lib.Holder -> a:\n"
                "    void ai.okou.android.Main.render(java.lang.String) -> x\n"
                "    void render(lib.Input) -> x\n"
                "lib.Input -> b:\n"
                "lib.Other -> c:\n"
                "    void clean() -> y\n",
                encoding="utf-8",
            )
            # Missing the parameter class would match both owners by arity and
            # incorrectly reject the third-party overload as app-owned.
            with unittest.mock.patch("sys.stdout", new_callable=StringIO) as output:
                summary = DEX["check_package"](apk, mapping)
            self.assertEqual(summary["methodCount"], 2)
            self.assertIn("max insns=17000 (lib.Holder.render", output.getvalue())
            self.assertIn("max regs=200 (lib.Other.clean", output.getvalue())

    def test_fails_when_app_owned_method_reaches_art_pathological_limit(self):
        dex = build_dex([("Luz1;", "a", ("Ljava/lang/String;",), 120, 16383)])
        mapping_text = (
            "androidx.compose.runtime.MergedHolder -> uz1:\n"
            "    1:10:void ai.okou.android.chat.ChatComposerFieldKt.ChatComposerField(java.lang.String):10:20 -> a\n"
        )
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            apk = root / "app-release.apk"
            self.write_package(apk, dex)
            mapping = root / "mapping.txt"
            mapping.write_text(mapping_text, encoding="utf-8")
            stderr = StringIO()
            with unittest.mock.patch("sys.stderr", stderr):
                with self.assertRaisesRegex(ValueError, "16383"):
                    DEX["check_package"](apk, mapping)
            self.assertIn("ChatComposerFieldKt.ChatComposerField", stderr.getvalue())

    def test_resolves_same_package_synthetics_horizontally_merged_lambdas_and_ignores_static_merged_third_party(self):
        dex = build_dex(
            [
                # Horizontally merged synthetic lambda: first PC range is a third-party lambda,
                # second PC range is an app-owned Compose lambda with different source arity.
                ("Lzl7;", "e", ("Ljava/lang/Object;", "Ljava/lang/Object;"), 40, 12000),
                # Synthetic-only app lambda whose R8 mapping uses same-package SimpleClass.method.
                ("Ljv;", "o", ("Ljava/lang/Object;",), 260, 1200),
                # Third-party method statically merged into an ai.okou.android.* host class with
                # a synthesized outer wrapper whose marker is only emitted on the first range.
                ("Lqn;", "c", ("I",), 80, 18000),
            ]
        )
        mapping_text = (
            "ai.okou.android.remotedevices.DesktopViewerKt$$ExternalSyntheticLambda0 -> zl7:\n"
            "    1:10:java.lang.Object DesktopViewerKt$$ExternalSyntheticLambda0.invoke(java.lang.Object,java.lang.Object):0:0 -> e\n"
            '      # {"id":"com.android.tools.r8.synthesized"}\n'
            "    11:20:void com.thirdparty.Widget.render(int,int,int):10:10 -> e\n"
            "    11:20:java.lang.Object DesktopViewerKt$$ExternalSyntheticLambda0.invoke(java.lang.Object,java.lang.Object):0 -> e\n"
            "    21:30:void ai.okou.android.chat.MarkdownBlocksKt.MarkdownTable$lambda$1(java.lang.String,int,boolean,int):1230:1230 -> e\n"
            "    21:30:java.lang.Object DesktopViewerKt$$ExternalSyntheticLambda0.invoke(java.lang.Object,java.lang.Object):0 -> e\n"
            "ai.okou.android.AppUpdateHost$$ExternalSyntheticLambda0 -> jv:\n"
            "    1:8:java.lang.Object AppUpdateHost$$ExternalSyntheticLambda0.invoke(java.lang.Object):0:0 -> o\n"
            '      # {"id":"com.android.tools.r8.synthesized"}\n'
            "ai.okou.android.artifacts.AnimatedImageSupportKt -> qn:\n"
            "    1:1:void build.raft.mermaid.FlowCompoundLayeringKt.flowCompoundLayering(int):10:10 -> c\n"
            "    1:1:void AnimatedImageSupportKt.flowCompoundLayering(int):0 -> c\n"
            '      # {"id":"com.android.tools.r8.synthesized"}\n'
            "    2:5:void AnimatedImageSupportKt.flowCompoundLayering(int):0:0 -> c\n"
        )
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            aab = root / "app-play.aab"
            self.write_package(aab, dex, is_aab=True)
            mapping = root / "mapping.txt"
            mapping.write_text(mapping_text, encoding="utf-8")
            stderr = StringIO()
            with unittest.mock.patch("sys.stderr", stderr):
                summary = DEX["check_package"](aab, mapping)
            self.assertEqual(len(summary["warnings"]), 2)
            output = stderr.getvalue()
            # App-owned merged lambda is surfaced first and not masked by third-party or synthesized frames.
            self.assertIn("ai.okou.android.chat.MarkdownBlocksKt.MarkdownTable$lambda$1", output)
            # Same-package 1-dot synthetic preserves ai.okou.android. ownership.
            self.assertIn("ai.okou.android.AppUpdateHost$$ExternalSyntheticLambda0.invoke", output)
            # Third-party method statically merged into an app host class must NOT trigger a false failure.
            self.assertNotIn("flowCompoundLayering", output)

    def test_fails_closed_when_dex_missing_or_corrupt(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            empty = root / "empty.apk"
            with zipfile.ZipFile(empty, "w") as archive:
                archive.writestr("AndroidManifest.xml", b"x")
            with self.assertRaisesRegex(ValueError, "No DEX files"):
                DEX["check_package"](empty)

            corrupt = root / "corrupt.aab"
            self.write_package(corrupt, b"not-a-dex", is_aab=True)
            with self.assertRaisesRegex(ValueError, "Invalid DEX header"):
                DEX["check_package"](corrupt)

            truncated = root / "truncated.apk"
            valid = build_dex([("La/b;", "c", (), 4, 10)])
            self.write_package(truncated, valid[:120])
            stderr = StringIO()
            with unittest.mock.patch("sys.stderr", stderr), self.assertRaises(SystemExit) as raised:
                DEX["main"]([str(truncated)])
            self.assertEqual(raised.exception.code, 1)


if __name__ == "__main__":
    unittest.main()
