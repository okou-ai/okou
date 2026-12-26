"""Verify the bundled Android license catalog and the inputs passed by Gradle."""

import json
import runpy
import subprocess
import sys
import tempfile
import unittest
from base64 import b64encode
from dataclasses import replace
from io import BytesIO
from pathlib import Path
from zipfile import ZipFile

SCRIPT = Path(__file__).with_name("generate-open-source-licenses.py")
generator = runpy.run_path(str(SCRIPT))
LicenseCatalog = generator["LicenseCatalog"]
Module = generator["Module"]
read_maven_pom = generator["read_maven_pom"]


def pom(license_name=None, name="Example", website=None):
    url = f"<url>{website}</url>" if website else ""
    licenses = (
        f"<licenses><license><name>{license_name}</name></license></licenses>"
        if license_name
        else ""
    )
    return read_maven_pom(
        f"<project><name>{name}</name>{url}{licenses}</project>".encode()
    )


def make_module(coordinate, *poms, redirect=None, archive=None):
    return Module(coordinate, redirect, [] if archive is None else [archive], list(poms))


def write_zip(file, entries):
    with ZipFile(file, "w") as archive:
        for name, contents in entries.items():
            archive.writestr(name, contents)


def entry_for(catalog, coordinate):
    return next(
        entry for entry in catalog["entries"] if coordinate in entry["coordinates"]
    )


def texts_for(catalog, entry, field):
    return [catalog["texts"][text_id] for text_id in entry[field]]


class LicenseCatalogTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.licenses = self.root / "licenses"
        self.bundled = self.root / "bundled"
        self.licenses.mkdir()
        self.bundled.mkdir()
        self.geist = self.root / "Geist-LICENSE.txt"
        self.geist.write_text("Font terms.", encoding="utf-8")
        (self.licenses / "Apache-2.0.txt").write_text("Apache terms.", encoding="utf-8")
        (self.bundled / "Lucide-LICENSE.txt").write_text(
            "ISC License\n\nCopyright (c) 2026 Lucide Icons and Contributors\n\nISC terms.",
            encoding="utf-8",
        )
        (self.bundled / "Lobe-Icons-LICENSE.txt").write_text(
            "MIT License\n\nCopyright (c) 2023 LobeHub\n\nMIT terms.", encoding="utf-8"
        )
        (self.licenses / "Android-SDK.txt").write_text("SDK terms.", encoding="utf-8")
        for filename in (
            "iroh-BSD3.txt",
            "tokio.txt",
            "ignore-MIT.txt",
            "nucleo-matcher-MPL-2.0.txt",
        ):
            source = SCRIPT.parents[1] / "gradle/licenses" / filename
            (self.licenses / filename).write_bytes(source.read_bytes())
        self.write_policy()

    def write_policy(self, upstream=None):
        policy = {
            "families": {"example": "Example"},
            "upstreamLicenses": upstream or {},
            "googleSdk": ["example:sdk"],
        }
        (self.licenses / "policy.json").write_text(json.dumps(policy), encoding="utf-8")

    def archive(self, filename, entries):
        path = self.root / filename
        path.parent.mkdir(parents=True, exist_ok=True)
        write_zip(path, entries)
        return path

    def generate(self, modules):
        return LicenseCatalog(self.licenses, self.bundled).generate(modules, self.geist)

    def test_groups_redirects_with_identical_attribution_and_keeps_distinct_notices(self):
        apache = pom("Apache-2.0")
        android = make_module("example:library-android:1", apache)
        redirect = make_module("example:library:1", pom(), apache, redirect=android.coordinate)
        bsd_text = "Copyright (c) 2026 Example Authors\n\nBSD terms."
        bsd = make_module(
            "example:protocol:1",
            pom("BSD-3-Clause"),
            archive=self.archive("protocol.jar", {"META-INF/example/LICENSE.txt": bsd_text} ),
        )
        notice = "Separate vendored notice."
        extra = make_module(
            "example:extra:1",
            apache,
            archive=self.archive("extra.jar", {"META-INF/NOTICE.txt": notice}),
        )
        modules = [android, redirect, bsd, extra]
        data = self.generate(modules)
        self.assertEqual(data, self.generate(modules[::-1]))
        catalog = json.loads(data)
        standard = entry_for(catalog, android.coordinate)
        distinct = entry_for(catalog, extra.coordinate)
        bsd_entry = entry_for(catalog, bsd.coordinate)
        self.assertEqual(standard["coordinates"], sorted([redirect.coordinate, android.coordinate]))
        self.assertEqual(standard["licenses"], distinct["licenses"])
        self.assertEqual(texts_for(catalog, distinct, "notices"), [notice])
        self.assertEqual(texts_for(catalog, bsd_entry, "licenses"), [bsd_text])
        self.assertEqual(bsd_entry["copyright"], ["Copyright (c) 2026 Example Authors"])
        lobe_entry = next(entry for entry in catalog["entries"] if entry["name"] == "Lobe Icons")
        self.assertEqual(lobe_entry["licenseNames"], ["MIT"])
        self.assertEqual(lobe_entry["copyright"], ["Copyright (c) 2023 LobeHub"])
        self.assertEqual(lobe_entry["sources"], ["@lobehub/icons-static-svg 1.107.0"])
        self.assertEqual(lobe_entry["website"], "https://github.com/lobehub/lobe-icons")
        lucide_entry = next(entry for entry in catalog["entries"] if entry["name"] == "Lucide")
        self.assertEqual(lucide_entry["licenseNames"], ["ISC"])
        bundled_assets = {
            entry["name"]
            for entry in catalog["entries"]
            if not entry["coordinates"]
            and not (entry["website"] or "").startswith("https://crates.io/")
        }
        self.assertEqual(bundled_assets, {"Geist", "Geist Mono", "Lucide", "Lobe Icons"})

    def test_preserves_bundled_mermaid_license_and_copyright(self):
        copyright_line = "Copyright 2026 Botiverse"
        unicode_copyright = "Copyright © 1991-2026 Unicode, Inc."
        apache_text = f"Mermaid Native Apache terms.\n\n{copyright_line}"
        for filename, text in {
            "Mermaid-Native-LICENSE.txt": apache_text,
            "Mermaid-Native-LICENSE-mermaid.txt": "MIT terms.",
            "Mermaid-Native-LICENSE-unicode.txt": f"UNICODE LICENSE V3\n\n{unicode_copyright}",
            "Mermaid-Native-NOTICE.txt": "Mermaid Native notices.",
        }.items():
            (self.bundled / filename).write_text(text, encoding="utf-8")
        (self.licenses / "Mermaid-Native-LICENSE-d3-sankey.txt").write_text("BSD terms.", encoding="utf-8")
        mermaid = make_module(
            "build.raft.mermaid:mermaid-core-android:0.1.21",
            pom("Apache-2.0"),
            archive=self.archive("mermaid.aar", {"AndroidManifest.xml": "<manifest />"}),
        )
        catalog = json.loads(self.generate([mermaid]))
        entry = entry_for(catalog, mermaid.coordinate)
        self.assertIn(apache_text, texts_for(catalog, entry, "licenses"))
        self.assertEqual(entry["copyright"], [copyright_line, unicode_copyright])
        self.assertEqual(texts_for(catalog, entry, "notices"), ["Mermaid Native notices."])

    def test_includes_ratex_code_and_bundled_katex_font_terms(self):
        coordinate = "io.github.erweixin:ratex-android:0.1.16"
        self.write_policy({coordinate: "ratex-android.txt"})
        (self.licenses / "ratex-android.txt").write_text("RaTeX MIT terms.", encoding="utf-8")
        (self.bundled / "KaTeX-fonts-OFL-1.1.txt").write_text("KaTeX OFL terms.", encoding="utf-8")
        (self.bundled / "KaTeX-fonts-NOTICE.txt").write_text("KaTeX attribution.", encoding="utf-8")
        module = make_module(coordinate, pom("MIT"), archive=self.archive("ratex.aar", {}))
        catalog = json.loads(self.generate([module]))
        entry = entry_for(catalog, coordinate)
        self.assertCountEqual(
            texts_for(catalog, entry, "licenses"), ["RaTeX MIT terms.", "KaTeX OFL terms."]
        )
        self.assertEqual(texts_for(catalog, entry, "notices"), ["KaTeX attribution."])

    def test_resolves_redirects_deterministically_and_prefers_https(self):
        self.write_policy({"other:bsd:1": "upstream-bsd.txt"})
        bsd_text = "Copyright © 2026 Upstream BSD\n\nBSD terms."
        (self.licenses / "upstream-bsd.txt").write_text(bsd_text, encoding="utf-8")
        leaf = make_module("other:lib-android:1", pom("Apache-2.0", "Target Library"))
        middle = make_module(
            "other:lib-middle:1",
            pom("Apache-2.0", "Middle Alias"),
            redirect=leaf.coordinate,
            archive=self.archive("middle.jar", {"META-INF/MANIFEST.MF": "Manifest-Version: 1.0"} ),
        )
        top = make_module("other:lib:1", pom("Apache-2.0", "Top Alias"), redirect=middle.coordinate)
        http = make_module("example:a:1", pom("Apache-2.0", website="http://example.invalid/a"))
        https = make_module("example:b:1", pom("Apache-2.0", website="https://example.invalid/b"))
        bsd = make_module("other:bsd:1", pom("BSD-3-Clause"))
        modules = [top, middle, leaf, http, https, bsd]
        data = self.generate(modules)
        self.assertEqual(data, self.generate(modules[::-1]))
        catalog = json.loads(data)
        redirected = entry_for(catalog, top.coordinate)
        self.assertEqual(redirected["name"], "Target Library")
        self.assertEqual(
            redirected["coordinates"],
            sorted([top.coordinate, middle.coordinate, leaf.coordinate]),
        )
        self.assertEqual(entry_for(catalog, http.coordinate)["website"], "https://example.invalid/b")
        bsd_entry = entry_for(catalog, bsd.coordinate)
        self.assertEqual(texts_for(catalog, bsd_entry, "licenses"), [bsd_text])
        self.assertEqual(bsd_entry["copyright"], ["Copyright © 2026 Upstream BSD"])

        cycle_a = make_module("cycle:a:1", pom("Apache-2.0"), redirect="cycle:b:1")
        cycle_b = make_module("cycle:b:1", pom("Apache-2.0"), redirect="cycle:a:1")
        with self.assertRaisesRegex(ValueError, "Maven license redirect cycle"):
            self.generate([cycle_a, cycle_b])

    def test_google_notices_use_utf8_byte_ranges_and_share_identical_text(self):
        notice = "Copyright © Example"
        distinct = "Copyright © Another Author"
        blob = bytearray("À\n".encode())

        def append(text):
            data = text.encode()
            span = {"start": len(blob), "length": len(data)}
            blob.extend(data)
            return span

        index = {
            "Vendor": append(notice),
            "Companion library": append(f"\n   {notice}\n"),
            "Separate library": append(distinct),
        }
        blank = append("  \n")
        files = {
            "third_party_licenses.json": json.dumps(index),
            "third_party_licenses.txt": bytes(blob),
        }
        google = make_module(
            "example:sdk:1",
            pom("Android Software Development Kit License"),
            archive=self.archive("google.aar", files),
        )
        other = make_module("example:other:1", pom("Apache-2.0"), archive=self.archive("other.aar", files))
        catalog = json.loads(self.generate([google, other]))
        sdk = entry_for(catalog, google.coordinate)
        self.assertEqual(sdk["licenseNames"], ["Android SDK License"])
        self.assertCountEqual(
            texts_for(catalog, sdk, "notices"),
            [
                f"Companion library\nVendor\n\n{notice}",
                f"Separate library\n\n{distinct}",
            ],
        )
        self.assertEqual(sdk["notices"], entry_for(catalog, other.coordinate)["notices"])

        for bad in ({"start": 0, "length": 999}, blank, {"start": 1, "length": 1}):
            with (
                self.subTest(bad=bad),
                self.assertRaisesRegex(ValueError, "Invalid Google license data"),
            ):
                archive = self.archive(
                    "invalid.aar",
                    files
                    | {
                        "third_party_licenses.json": json.dumps({"Vendor": bad}),
                    },
                )
                self.generate([replace(google, archives=[archive])])
        with self.assertRaisesRegex(ValueError, "Incomplete Google license data"):
            incomplete = self.archive("incomplete.aar", {"third_party_licenses.txt": bytes(blob)})
            self.generate([replace(google, archives=[incomplete])])

    def test_rejects_missing_unknown_copyleft_and_unapproved_sdk_licenses(self):
        for license_name in (
            None,
            "Strange custom license",
            "GPL-3.0",
            "Android Software Development Kit License",
        ):
            with (
                self.subTest(license_name=license_name),
                self.assertRaisesRegex(ValueError, "example:blocked:1"),
            ):
                self.generate([make_module("example:blocked:1", pom(license_name))])

    def test_native_transport_keeps_the_locked_crate_notices_without_maven(self):
        catalog = json.loads(self.generate([]))
        crates = {
            entry["name"]: entry
            for entry in catalog["entries"]
            if (entry["website"] or "").startswith("https://crates.io/")
        }
        lock = (SCRIPT.parents[2] / "crates/Cargo.lock").read_text(encoding="utf-8")
        for name, entry in crates.items():
            version = entry["website"].removesuffix("/download").rsplit("/", 1)[1]
            self.assertIn(f'name = "{name}"\nversion = "{version}"', lock)
            self.assertEqual(entry["sources"], [f"{name} {version}"])
        self.assertEqual(crates["ignore"]["licenseNames"], ["MIT"])
        self.assertIn("Copyright (c) 2015 Andrew Gallant", crates["ignore"]["copyright"])
        matcher = crates["nucleo-matcher"]
        self.assertEqual(matcher["licenseNames"], ["MPL-2.0"])
        terms = (self.licenses / "nucleo-matcher-MPL-2.0.txt").read_text(encoding="utf-8")
        expected = generator["normalize_text"](generator["reflow_license"](terms))
        self.assertEqual(texts_for(catalog, matcher, "licenses"), [expected])
        self.assertEqual(
            matcher["website"], "https://crates.io/api/v1/crates/nucleo-matcher/0.3.1/download"
        )
        self.assertIn(matcher["website"], texts_for(catalog, matcher, "notices")[0])
        iroh = crates["iroh"]
        self.assertEqual(iroh["licenseNames"], ["Apache-2.0", "BSD-3-Clause"])
        self.assertIn("Copyright (c) 2020 Tailscale Inc & AUTHORS.", iroh["copyright"])
        self.assertEqual(crates["tokio"]["licenses"], crates["tokio-util"]["licenses"])
        self.assertIn(
            "Copyright (c) Tokio Contributors", texts_for(catalog, crates["tokio"], "licenses")[0]
        )

    def test_play_update_terms_only_apply_to_the_two_reviewed_artifacts(self):
        terms = "Play Core Software Development Kit Terms of Service"
        metadata = generator["module_metadata"]
        for coordinate in (
            "com.google.android.play:app-update:2.1.0",
            "com.google.android.play:core-common:2.0.3",
        ):
            module = make_module(coordinate, pom(terms))
            self.assertEqual([terms], metadata(module, set()).licenses)
            with self.assertRaisesRegex(ValueError, "needs the complete upstream"):
                LicenseCatalog(self.licenses, self.bundled).attribution(module, [terms])
        with self.assertRaisesRegex(ValueError, "unapproved license"):
            metadata(make_module("example:other:1", pom(terms)), set())

    def test_remote_native_libraries_use_reviewed_versions(self):
        metadata = generator["module_metadata"]
        missing = replace(pom(), licenses=[])
        verifier = make_module("org.rustls:rustls-platform-verifier:0.2.0", missing)
        self.assertEqual(["Apache-2.0"], metadata(verifier, set()).licenses)
        with self.assertRaisesRegex(ValueError, "does not declare"):
            metadata(replace(verifier, coordinate="org.rustls:rustls-platform-verifier:0.3.0"), set())
        with self.assertRaisesRegex(ValueError, "unapproved license"):
            metadata(replace(verifier, poms=[pom("LGPL-2.1-or-later")]), set())
        native = make_module("org.connectbot:termlib:0.4.0", pom("Apache-2.0"))
        (self.licenses / "libvterm.txt").write_text("Terminal terms.", encoding="utf-8")
        attribution = LicenseCatalog(self.licenses, self.bundled).attribution(native, ["Apache-2.0"])
        self.assertEqual(["Apache-2.0", "MIT"], [item[0] for item in attribution.licenses])

    def test_namespaced_pom_inherits_license_properties_authors_and_website(self):
        child = read_maven_pom(b"""<project xmlns="http://maven.apache.org/POM/4.0.0">
          <name>Library ${project.version}</name>
          <properties><terms>Apache 2.0</terms></properties>
        </project>""")
        parent = read_maven_pom(b"""<project xmlns="http://maven.apache.org/POM/4.0.0">
          <properties><terms>GPL-3.0</terms><name>${project.groupId}</name></properties>
          <licenses><license><name>${terms}</name></license></licenses>
          <scm><url>https://example.invalid/${project.artifactId}</url></scm>
          <organization><name>${name}</name></organization>
          <developers><developer><name>Developer</name></developer></developers>
        </project>""")
        library = make_module("other:lib:1", child, parent)
        entry = entry_for(json.loads(self.generate([library])), library.coordinate)
        self.assertEqual(entry["licenseNames"], ["Apache-2.0"])
        self.assertEqual(entry["name"], "Library 1")
        self.assertEqual(entry["website"], "https://example.invalid/lib")
        self.assertEqual(entry["authors"], ["Developer", "other"])

    def test_rejects_pom_doctype(self):
        for xml in (
            b"<!DOCTYPE project><project/>",
            "<!DOCTYPE project><project/>".encode("utf-16"),
        ):
            with self.subTest(xml=xml), self.assertRaisesRegex(ValueError, "DOCTYPE"):
                read_maven_pom(xml)

    def test_cli_disambiguates_same_named_archives_and_keeps_nested_notices(self):
        primary = "Copyright © 2026 Primary"
        vendored = "Vendored terms."
        classes = BytesIO()
        write_zip(classes, {"META-INF/LICENSE": primary})
        nested = BytesIO()
        write_zip(nested, {"COPYING": vendored})
        first = self.archive(
            "hash-one/lib.aar",
            {"classes.jar": classes.getvalue(), "libs/nested.jar": nested.getvalue()},
        )
        second = self.archive("hash-two/lib.aar", {"META-INF/LICENSE": "Other terms."})
        output = self.root / "generated" / "open_source_licenses.json"
        request = {
            "runtime": {
                "modules": [
                    {
                        "coordinate": "a:lib:1",
                        "redirect": None,
                        "archiveKeys": ["hash-one/lib.aar"],
                        "pomChain": ["a:lib:1"],
                    },
                    {
                        "coordinate": "b:lib:1",
                        "redirect": None,
                        "archiveKeys": ["hash-two/lib.aar"],
                        "pomChain": ["b:lib:1"],
                    },
                ],
                "poms": {
                    coordinate: b64encode(
                        b"<project><licenses><license><name>MIT</name></license></licenses></project>"
                    ).decode()
                    for coordinate in ("a:lib:1", "b:lib:1")
                },
            },
            "archivePaths": {
                "hash-one/lib.aar": str(first),
                "hash-two/lib.aar": str(second),
            },
            "licensesDir": str(self.licenses),
            "bundledNoticesDir": str(self.bundled),
            "geistLicenseFile": str(self.geist),
            "outputFile": str(output),
        }

        def run():
            path = self.root / "request.json"
            path.write_text(json.dumps(request), encoding="utf-8")
            return subprocess.run(
                [sys.executable, str(SCRIPT), str(path)],
                check=False,
                capture_output=True,
                text=True,
            )

        result = run()
        self.assertEqual(result.returncode, 0, result.stderr)
        data = output.read_bytes()
        catalog = json.loads(data)
        first_entry = entry_for(catalog, "a:lib:1")
        self.assertEqual(texts_for(catalog, first_entry, "licenses"), [primary])
        self.assertEqual(texts_for(catalog, first_entry, "notices"), [vendored])
        self.assertEqual(
            texts_for(catalog, entry_for(catalog, "b:lib:1"), "licenses"),
            ["Other terms."],
        )
        self.assertIn(rb'"copyright":["Copyright \u00a9 2026 Primary"]', data)
        self.assertTrue(data.startswith(b'{"entries":[') and data.endswith(b"}\n"))
        self.assertEqual(
            data,
            (
                json.dumps(catalog, ensure_ascii=True, separators=(",", ":")) + "\n"
            ).encode(),
        )

        del request["archivePaths"]["hash-one/lib.aar"]
        result = run()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Missing runtime archive 'hash-one/lib.aar' for a:lib:1", result.stderr)
        self.assertEqual(output.read_bytes(), data)


if __name__ == "__main__":
    unittest.main()
