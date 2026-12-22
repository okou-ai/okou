#!/usr/bin/env python3
"""Build the Chrome Web Store upload from the reviewed extension files."""

import argparse
import base64
import hashlib
import shutil
import json
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile

SOURCE = Path(__file__).resolve().parents[1] / "ChromeExtension"


def development_id() -> str:
    key = base64.b64decode(development_key(), validate=True)
    digits = hashlib.sha256(key).hexdigest()[:32]
    return digits.translate(str.maketrans("0123456789abcdef", "abcdefghijklmnop"))


def development_key() -> str:
    # Chrome expects the public SubjectPublicKeyInfo in the unpacked manifest.
    public_key = Path(__file__).with_name("chrome-development.pub")
    return "".join(public_key.read_text().splitlines()[1:-1])


def stage_development(output: Path) -> None:
    shutil.copytree(SOURCE, output)
    metadata = output / "manifest.json"
    manifest = json.loads(metadata.read_text())
    manifest["key"] = development_key()
    metadata.write_text(json.dumps(manifest, indent=2) + "\n")


def package(output: Path) -> None:
    manifest = json.loads((SOURCE / "manifest.json").read_text())
    if "key" in manifest:
        raise ValueError("The Web Store package must use its listing origin")
    with ZipFile(output, "x", compression=ZIP_DEFLATED) as archive:
        archive.writestr("manifest.json", json.dumps(manifest, indent=2) + "\n")
        for name in ("worker.js", "driver.js", "popup.html", "popup.js"):
            archive.write(SOURCE / name, name)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    package(parser.parse_args().output)
