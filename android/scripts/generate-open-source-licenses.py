"""Build the bundled license catalog from the resolved Android runtime inputs."""

from __future__ import annotations

import argparse
import json
import re
import sys
import xml.etree.ElementTree as ET
from base64 import b64decode
from collections import defaultdict
from dataclasses import dataclass
from hashlib import sha256
from io import BytesIO
from pathlib import Path
from zipfile import BadZipFile, ZipFile

ANDROID_SDK = "Android-SDK"
PLAY_CORE_TERMS = "Play Core Software Development Kit Terms of Service"
PLAY_UPDATE_MODULES = {
    "com.google.android.play:app-update:2.1.0",
    "com.google.android.play:core-common:2.0.3",
}
LICENSE_NAMES = {
    "apache-2.0": "Apache-2.0",
    "apache 2.0": "Apache-2.0",
    "apache license, version 2.0": "Apache-2.0",
    "the apache license, version 2.0": "Apache-2.0",
    "the apache software license, version 2.0": "Apache-2.0",
    "mit": "MIT",
    "mit license": "MIT",
    "the mit license": "MIT",
    "the mit license (mit)": "MIT",
    "bsd-2-clause": "BSD-2-Clause",
    "2-clause bsd license": "BSD-2-Clause",
    "bsd-3-clause": "BSD-3-Clause",
    "3-clause bsd license": "BSD-3-Clause",
    "isc": "ISC",
    "isc license": "ISC",
    "cc0-1.0": "CC0-1.0",
    "creative commons zero v1.0 universal": "CC0-1.0",
    "ofl-1.1": "OFL-1.1",
    "sil open font license, version 1.1": "OFL-1.1",
    "unicode-3.0": "Unicode-3.0",
    "unicode license v3": "Unicode-3.0",
    "android software development kit license": ANDROID_SDK,
}
COPYRIGHT_HEADER = re.compile(
    r"Copyright\s+(?:(?:\(c\)|©)\s+)?\d{4}.*", re.IGNORECASE | re.ASCII
)
PROPERTY_REFERENCE = re.compile(r"\$\{([^}]+)}")
PARAGRAPH_BREAK = re.compile(r"\n[ \t]*\n")
LIST_MARKER = re.compile(r"(?:\d+[.)]|[-*])\s+.*", re.ASCII)
LINE_BREAK = re.compile(r"\r\n|\r|\n")
LICENSE_PREFIXES = ("LICENSE", "LICENCE", "COPYING")


class PomTreeBuilder(ET.TreeBuilder):
    def doctype(self, name, public_id, system_id):
        raise ValueError("DOCTYPE is prohibited in Maven POMs")


@dataclass
class MavenPom:
    properties: dict[str, str]
    name: str | None
    website: str | None
    authors: list[str]
    licenses: list[str]


def read_maven_pom(data: bytes) -> MavenPom:
    root = ET.fromstring(data, parser=ET.XMLParser(target=PomTreeBuilder()))
    for element in root.iter():
        element.tag = element.tag.rsplit("}", 1)[-1]

    def text(element):
        if element is not None:
            return "".join(element.itertext()).strip() or None
        return None

    authors = [text(root.find("organization/name"))]
    authors.extend(
        text(developer.find("name")) for developer in root.findall("developers/*")
    )
    return MavenPom(
        properties={
            item.tag: text(item) or "" for item in root.findall("properties/*")
        },
        name=text(root.find("name")),
        website=text(root.find("url")) or text(root.find("scm/url")),
        authors=list(dict.fromkeys(author for author in authors if author)),
        licenses=[
            text(license.find("name")) or "" for license in root.findall("licenses/*")
        ],
    )


def expand_pom_property(value: str, properties: dict[str, str]) -> str:
    for _ in range(len(properties) + 1):
        expanded = PROPERTY_REFERENCE.sub(
            lambda match: properties.get(match[1], match[0]), value
        )
        if expanded == value:
            return value
        value = expanded
    return value


@dataclass
class Module:
    coordinate: str
    redirect: str | None
    archives: list[Path]
    poms: list[MavenPom]


@dataclass
class Metadata:
    name: str
    website: str | None
    authors: list[str]
    licenses: list[str]


def module_name(coordinate: str) -> str:
    return coordinate.rsplit(":", 1)[0]


def module_metadata(module: Module, approved_sdk: set[str]) -> Metadata:
    group, artifact, version = module.coordinate.split(":")
    properties = {}
    for pom in reversed(module.poms):
        properties.update(pom.properties)
    properties.update(
        {
            "project.groupId": group,
            "project.artifactId": artifact,
            "project.version": version,
        }
    )

    def expand(value):
        return expand_pom_property(value, properties) if value is not None else None

    declared = next((pom.licenses for pom in module.poms if pom.licenses), [])
    # The pinned verifier AAR has no POM license. The upstream Android
    # support code ships under Apache-2.0 (see gradle/licenses/README.md).
    if not declared and module.coordinate == "org.rustls:rustls-platform-verifier:0.2.0":
        declared = ["Apache-2.0"]
    if not declared:
        raise ValueError(f"{module.coordinate} does not declare a Maven license")
    ids = set()
    for declaration in declared:
        name = expand_pom_property(declaration, properties)
        license_id = LICENSE_NAMES.get(name.strip().lower())
        # Both Play Core AARs supply the full terms and third-party notices.
        if name.strip() == PLAY_CORE_TERMS and module.coordinate in PLAY_UPDATE_MODULES:
            license_id = PLAY_CORE_TERMS
        if license_id is None or (
            license_id == ANDROID_SDK
            and module_name(module.coordinate) not in approved_sdk
        ):
            raise ValueError(
                f"{module.coordinate} declares an unapproved license: {name!r}"
            )
        ids.add(license_id)
    name = module.poms[0].name
    return Metadata(
        name=expand_pom_property(name, properties) if name is not None else artifact,
        website=expand(next((pom.website for pom in module.poms if pom.website), None)),
        authors=[
            expand_pom_property(author, properties)
            for author in next((pom.authors for pom in module.poms if pom.authors), [])
        ],
        licenses=sorted(ids),
    )


def notice_basename(name: str) -> str:
    return name.rsplit("/", 1)[-1].upper()


def is_notice_file(name: str) -> bool:
    if "/" in name and not name.startswith("META-INF/"):
        return False
    basename = notice_basename(name)
    return basename.startswith(LICENSE_PREFIXES) or "NOTICE" in basename


def read_google_notices(archive: ZipFile, filename: str, names_by_text: dict):
    index = "third_party_licenses.json"
    vendor = "third_party_licenses.txt"
    names = archive.namelist()
    if (index in names) != (vendor in names):
        raise ValueError(f"Incomplete Google license data in {filename}")
    if index not in names:
        return
    ranges = json.loads(archive.read(index))
    data = archive.read(vendor)
    for name, span in ranges.items():
        start, length = span["start"], span["length"]
        error = f"Invalid Google license data for {name} in {filename}"
        if (
            type(start) is not int
            or type(length) is not int
            or start < 0
            or length <= 0
            or start + length > len(data)
        ):
            raise ValueError(error)
        try:
            text = normalize_text(data[start : start + length].decode("utf-8"))
        except UnicodeDecodeError as exc:
            raise ValueError(error) from exc
        if not text:
            raise ValueError(error)
        names_by_text[text].add(name)


def read_archive_notices(files: list[Path]) -> tuple[list[str], list[str]]:
    licenses, notices = [], []
    names_by_text = defaultdict(set)

    def collect(archive, item, *, vendored=False):
        text = archive.read(item).decode("utf-8", errors="replace")
        if text.strip():
            if not vendored and notice_basename(item.filename).startswith(
                LICENSE_PREFIXES
            ):
                licenses.append(text)
            else:
                notices.append(text)

    for file in files:
        with ZipFile(file) as archive:
            for item in archive.infolist():
                if item.is_dir():
                    continue
                name = item.filename
                if is_notice_file(name):
                    collect(archive, item)
                if file.suffix == ".aar" and (
                    name == "classes.jar"
                    or (name.startswith("libs/") and name.endswith(".jar"))
                ):
                    with ZipFile(BytesIO(archive.read(item))) as nested:
                        for entry in nested.infolist():
                            if not entry.is_dir() and is_notice_file(entry.filename):
                                collect(nested, entry, vendored=name != "classes.jar")
            read_google_notices(archive, file.name, names_by_text)
    notices.extend(
        "\n".join(sorted(names)) + "\n\n" + text
        for text, names in names_by_text.items()
    )
    return licenses, notices


def normalize_text(text: str) -> str:
    return text.replace("\r\n", "\n").strip()


def read_text(file: Path) -> str:
    # Keep line endings until the same normalization used for archive texts.
    return file.read_bytes().decode("utf-8", errors="replace")


def reflow_license(text: str) -> str:
    """Join hard-wrapped prose while keeping headings, lists and indents intact."""

    def reflow(paragraph):
        lines = LINE_BREAK.split(paragraph)
        if len(lines) < 2 or len(lines[0].strip()) < 55:
            return paragraph
        indent = lines[1][: len(lines[1]) - len(lines[1].lstrip())]
        for line in lines[1:]:
            body = line.lstrip()
            if line[: len(line) - len(body)] != indent or LIST_MARKER.fullmatch(body):
                return paragraph
        return " ".join(line.strip() for line in lines)

    return "\n\n".join(
        reflow(paragraph)
        for paragraph in PARAGRAPH_BREAK.split(text.replace("\r\n", "\n"))
    )


def digest(text: str) -> str:
    return sha256(text.encode("utf-8")).hexdigest()


@dataclass(frozen=True)
class Attribution:
    licenses: tuple[tuple[str, str], ...]
    notices: tuple[str, ...] = ()


@dataclass
class Record:
    family: str
    name: str
    attribution: Attribution
    website: str | None
    coordinate: str = ""
    authors: tuple[str, ...] = ()
    sources: tuple[str, ...] = ()


class LicenseCatalog:
    def __init__(self, licenses: Path, bundled: Path):
        self.licenses = licenses
        self.bundled = bundled
        policy = json.loads(read_text(licenses / "policy.json"))
        self.families = policy["families"]
        self.upstream_licenses = policy["upstreamLicenses"]
        sdk = policy["googleSdk"]
        if (
            any(
                not isinstance(mapping, dict)
                or not all(isinstance(value, str) for value in mapping.values())
                for mapping in (self.families, self.upstream_licenses)
            )
            or not isinstance(sdk, list)
            or not all(isinstance(module, str) for module in sdk)
        ):
            raise ValueError("Invalid license policy")
        self.approved_sdk = set(sdk)
        self.texts: dict[str, str] = {}

    def store_text(self, text: str) -> str:
        value = normalize_text(text)
        text_id = digest(value)
        self.texts[text_id] = value
        return text_id

    def license_text(self, license_id: str, text: str) -> tuple[str, str]:
        return license_id, self.store_text(reflow_license(text))

    def attribution(self, module: Module, ids: list[str]) -> Attribution:
        archive_licenses, notices = read_archive_notices(module.archives)
        licensed = []
        upstream = self.upstream_licenses.get(module.coordinate)
        mermaid_native = module.coordinate.startswith("build.raft.mermaid:")
        if len(ids) == 1 and archive_licenses:
            licensed.extend(
                self.license_text(ids[0], text) for text in archive_licenses
            )
        else:
            for license_id in ids:
                if len(ids) == 1 and upstream is not None:
                    file = self.licenses / upstream
                elif license_id == "Apache-2.0":
                    file = (
                        self.bundled / "Mermaid-Native-LICENSE.txt"
                        if mermaid_native
                        else self.licenses / "Apache-2.0.txt"
                    )
                elif license_id in (ANDROID_SDK, "CC0-1.0"):
                    file = self.licenses / f"{license_id}.txt"
                else:
                    raise ValueError(
                        f"{module.coordinate} needs the complete upstream {license_id} text with its attribution"
                    )
                licensed.append(self.license_text(license_id, read_text(file)))
            notices.extend(archive_licenses)
        if mermaid_native:
            for license_id, file in (
                ("MIT", self.bundled / "Mermaid-Native-LICENSE-mermaid.txt"),
                ("Unicode-3.0", self.bundled / "Mermaid-Native-LICENSE-unicode.txt"),
                (
                    "BSD-3-Clause",
                    self.licenses / "Mermaid-Native-LICENSE-d3-sankey.txt",
                ),
            ):
                licensed.append(self.license_text(license_id, read_text(file)))
            notices.append(read_text(self.bundled / "Mermaid-Native-NOTICE.txt"))
        if module.coordinate.startswith("io.github.erweixin:ratex-android:"):
            licensed.append(
                self.license_text(
                    "OFL-1.1", read_text(self.bundled / "KaTeX-fonts-OFL-1.1.txt")
                )
            )
            notices.append(read_text(self.bundled / "KaTeX-fonts-NOTICE.txt"))
        if module.coordinate == "org.connectbot:termlib:0.4.0":
            licensed.append(self.license_text("MIT", read_text(self.licenses / "libvterm.txt")))
        return Attribution(
            tuple(sorted(set(licensed))),
            tuple(sorted({self.store_text(text) for text in notices})),
        )

    def records(self, runtime: list[Module], geist: Path) -> list[Record]:
        modules = {module.coordinate: module for module in runtime}
        metadata = {
            module.coordinate: module_metadata(module, self.approved_sdk)
            for module in runtime
        }
        attributions = {}
        visiting = set()

        def resolve(module):
            coordinate = module.coordinate
            if coordinate in attributions:
                return attributions[coordinate]
            if coordinate in visiting:
                raise ValueError(f"Maven license redirect cycle at {coordinate}")
            visiting.add(coordinate)
            ids = metadata[coordinate].licenses
            target = modules.get(module.redirect)
            if (
                target is not None
                and not module.archives
                and metadata[target.coordinate].licenses == ids
            ):
                resolved = resolve(target)
            else:
                resolved = self.attribution(module, ids)
            attributions[coordinate] = resolved
            visiting.remove(coordinate)
            return resolved

        for module in runtime:
            resolve(module)

        def resolved_target(coordinate, attribution):
            seen = {coordinate}
            while True:
                target = modules[coordinate].redirect
                if target in seen or attributions.get(target) != attribution:
                    return coordinate
                seen.add(target)
                coordinate = target

        records = []
        for module in runtime:
            coordinate = module.coordinate
            attribution = attributions[coordinate]
            target = resolved_target(coordinate, attribution)
            name = module_name(coordinate)
            family = self.families.get(name, self.families.get(name.split(":", 1)[0]))
            info = metadata[coordinate]
            records.append(
                Record(
                    family=family if family is not None else module_name(target),
                    name=family if family is not None else metadata[target].name,
                    attribution=attribution,
                    website=info.website,
                    coordinate=coordinate,
                    authors=tuple(info.authors),
                )
            )

        # The JNI library bypasses Maven. Keep its direct third-party inputs
        # searchable even though they share a single .so. Use the Apache
        # option for the dual-licensed crates and retain iroh's BSD terms.
        apache = self.license_text(
            "Apache-2.0", read_text(self.licenses / "Apache-2.0.txt")
        )
        bsd = self.license_text("BSD-3-Clause", read_text(self.licenses / "iroh-BSD3.txt"))
        tokio = self.license_text("MIT", read_text(self.licenses / "tokio.txt"))
        ignore = self.license_text("MIT", read_text(self.licenses / "ignore-MIT.txt"))
        matcher = self.license_text(
            "MPL-2.0", read_text(self.licenses / "nucleo-matcher-MPL-2.0.txt")
        )
        for crate, version, terms in (
            ("ignore", "0.4.35", (ignore,)),
            ("iroh", "1.7.0", (apache, bsd)),
            ("jni", "0.22.5", (apache,)),
            ("nucleo-matcher", "0.3.1", (matcher,)),
            ("rustls-platform-verifier", "0.7.1", (apache,)),
            ("serde", "1.0.230", (apache,)),
            ("serde_json", "1.0.157", (apache,)),
            ("tokio", "1.55.0", (tokio,)),
            ("tokio-util", "0.7.20", (tokio,)),
        ):
            website = f"https://crates.io/crates/{crate}/{version}"
            notices = ()
            if crate == "nucleo-matcher":
                website = f"https://crates.io/api/v1/crates/{crate}/{version}/download"
                notices = (
                    self.store_text(
                        f"Download the unmodified source code for {crate} {version} at {website}"
                    ),
                )
            records.append(
                Record(
                    f"crate:{crate}",
                    crate,
                    Attribution(terms, notices),
                    website,
                    sources=(f"{crate} {version}",),
                )
            )

        for name, family, source, website, license_id, file in (
            (
                "Geist",
                "geist",
                "Geist.ttf",
                "https://vercel.com/font",
                "OFL-1.1",
                geist,
            ),
            (
                # Same Geist Project license text as Geist (ios/Okou/Resources/Fonts).
                "Geist Mono",
                "geist-mono",
                "GeistMono.ttf",
                "https://vercel.com/font/mono",
                "OFL-1.1",
                geist,
            ),
            (
                "Lucide",
                "lucide",
                "lucide-static 1.49.0",
                "https://lucide.dev",
                "ISC",
                self.bundled / "Lucide-LICENSE.txt",
            ),
            (
                "Lobe Icons",
                "lobe-icons",
                "@lobehub/icons-static-svg 1.107.0",
                "https://github.com/lobehub/lobe-icons",
                "MIT",
                self.bundled / "Lobe-Icons-LICENSE.txt",
            ),
        ):
            records.append(
                Record(
                    family,
                    name,
                    Attribution((self.license_text(license_id, read_text(file)),)),
                    website,
                    sources=(source,),
                )
            )
        return records

    def entry(self, group: list[Record]) -> dict:
        first = min(group, key=lambda record: record.coordinate)
        attribution = first.attribution
        content_ids = [
            f"{license_id}:{text}" for license_id, text in attribution.licenses
        ]
        license_texts = list(dict.fromkeys(text for _, text in attribution.licenses))
        copyright_lines = [
            line.strip()
            for text in license_texts
            for line in LINE_BREAK.split(self.texts[text])
            if COPYRIGHT_HEADER.fullmatch(line.strip())
        ]
        coordinates = sorted(
            {record.coordinate for record in group if record.coordinate}
        )
        versions = {coordinate.rsplit(":", 1)[1] for coordinate in coordinates}
        names = [
            "Android SDK License" if license_id == ANDROID_SDK else license_id
            for license_id, _ in attribution.licenses
        ]
        websites = [record.website for record in group if record.website is not None]
        website = min(
            websites,
            key=lambda url: (not url.lower().startswith("https://"), url),
            default=None,
        )
        return {
            "id": digest("\0".join([first.family, *content_ids, *attribution.notices])),
            "name": first.name,
            "coordinates": coordinates,
            "sources": first.sources,
            "version": next(iter(versions)) if len(versions) == 1 else None,
            "authors": sorted(
                {author for record in group for author in record.authors}
            ),
            "copyright": list(dict.fromkeys(copyright_lines)),
            "website": website,
            "licenseNames": list(dict.fromkeys(names)),
            "licenses": license_texts,
            "notices": attribution.notices,
        }

    def generate(self, runtime: list[Module], geist: Path) -> str:
        groups = defaultdict(list)
        for record in self.records(runtime, geist):
            groups[record.family, record.attribution].append(record)
        entries = sorted(
            (self.entry(group) for group in groups.values()),
            key=lambda entry: (entry["name"].lower(), entry["id"]),
        )
        return (
            json.dumps(
                {"entries": entries, "texts": dict(sorted(self.texts.items()))},
                ensure_ascii=True,
                separators=(",", ":"),
            )
            + "\n"
        )


def generate_from_request(request: dict) -> str:
    runtime = request["runtime"]
    poms = {
        name: read_maven_pom(b64decode(source))
        for name, source in runtime["poms"].items()
    }
    archive_paths = request["archivePaths"]
    modules = []
    for entry in runtime["modules"]:
        try:
            archives = [Path(archive_paths[key]) for key in entry["archiveKeys"]]
        except KeyError as exc:
            raise ValueError(
                f"Missing runtime archive {exc} for {entry['coordinate']}"
            ) from exc
        modules.append(
            Module(
                entry["coordinate"],
                entry["redirect"],
                archives,
                [poms[name] for name in entry["pomChain"]],
            )
        )
    catalog = LicenseCatalog(
        Path(request["licensesDir"]), Path(request["bundledNoticesDir"])
    )
    return catalog.generate(modules, Path(request["geistLicenseFile"]))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("request", type=Path)
    args = parser.parse_args()
    try:
        request = json.loads(args.request.read_bytes())
        data = generate_from_request(request)
        output = Path(request["outputFile"])
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_bytes(data.encode("ascii"))
    except (ValueError, KeyError, OSError, ET.ParseError, BadZipFile) as exc:
        sys.exit(f"Cannot generate open-source licenses: {exc}")


if __name__ == "__main__":
    main()
