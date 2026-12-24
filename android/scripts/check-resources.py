#!/usr/bin/env python3
"""Check Android drawable conventions, resource ownership and translation coverage."""

import sys
from collections import defaultdict
from collections.abc import Iterator
from pathlib import Path
from xml.etree import ElementTree


# English uses the default values. AGP's additional region filters are for dependencies.
TRANSLATIONS = (
    "values-b+zh+Hans", "values-b+zh+Hant", "values-de", "values-es", "values-fr",
    "values-hi", "values-in", "values-it", "values-ja", "values-ko", "values-pt",
)
ANDROID_TINT = "{http://schemas.android.com/apk/res/android}tint"
Key = tuple[str, str]


class ResourceTreeBuilder(ElementTree.TreeBuilder):
    def doctype(self, name, public_id, system_id):
        raise ValueError("DOCTYPE is prohibited in Android resources")


def resources(path: Path, errors: list[str]) -> Iterator[tuple[Key, bool]]:
    """Yield resource identities and whether they participate in locale parity."""
    folder = path.parent.name.split("-", 1)[0]
    if folder != "values":
        # A nine-patch foo.9.png has the same resource name as foo.xml.
        yield (folder, path.name.split(".", 1)[0]), False
    if path.suffix != ".xml" or folder not in ("drawable", "values"):
        return

    try:
        parser = ElementTree.XMLParser(target=ResourceTreeBuilder())
        root = ElementTree.fromstring(path.read_bytes(), parser=parser)
    except (ElementTree.ParseError, ValueError) as error:
        errors.append(f"{path}: {error}")
        return
    if folder == "drawable":
        if any(ANDROID_TINT in vector.attrib for vector in root.iter("vector")):
            errors.append(f"{path}: remove android:tint from vector drawables")
        return

    for value in root:
        name = value.get("name")
        kind = value.get("type") if value.tag == "item" else value.tag
        if not name or not kind or kind in ("public", "java-symbol"):
            continue
        if kind in ("string-array", "integer-array"):
            kind = "array"
        translated = kind in ("string", "plurals") and value.get("translatable") != "false"
        yield (kind, name), translated
        if kind == "declare-styleable":
            for attr in value.findall("attr"):
                # A bare attr references an existing definition, including framework attributes.
                attr_name = attr.get("name")
                if attr_name and ("format" in attr.attrib or len(attr)):
                    yield ("attr", attr_name), False


def violations(root: Path) -> list[str]:
    errors: list[str] = []
    owners: dict[Key, dict[Path, Path]] = defaultdict(dict)
    value_keys: set[Key] = set()
    modules = [root / "app", *sorted(root.glob("core/*")), *sorted(root.glob("feature/*"))]
    for module in modules:
        main_keys: set[Key] = set()
        for source in ("main", "apk", "debug", "release", "play"):
            res = module / "src" / source / "res"
            if not res.is_dir():
                continue
            keys: dict[str, set[Key]] = defaultdict(set)
            for path in sorted(res.glob("*/*")):
                if path.name.startswith(".") or not path.is_file():
                    continue
                relative = path.relative_to(root)
                folder = path.parent.name
                for key, translated in resources(path, errors):
                    owners[key].setdefault(module, relative)
                    if folder.startswith("values"):
                        value_keys.add(key)
                    if translated:
                        keys[folder].add(key)

            # Build-type overlays inherit the main translations, but cannot fill gaps in main.
            required = keys["values"] - main_keys
            for locale in sorted((keys.keys() | TRANSLATIONS) - {"values"}):
                # Other qualifiers can override individual keys, but cannot introduce new copy.
                missing = required - keys[locale] if locale in TRANSLATIONS else set()
                extra = keys[locale] - keys["values"] - main_keys
                for problem, items in (("missing", missing), ("extra", extra)):
                    if items:
                        names = ", ".join(f"{kind}/{name}" for kind, name in sorted(items))
                        errors.append(f"{res.relative_to(root)}/{locale}: {problem} {names}")
            if source == "main":
                main_keys = keys["values"]

    # A values declaration can share an Android ID with a file, e.g. a color selector.
    for key, definitions in owners.items():
        kind, name = key
        if kind != "drawable" and key not in value_keys:
            continue
        owner = next(iter(definitions.values()))
        for module, path in definitions.items():
            if kind == "drawable" and module != root / "app" and not name.startswith("okou_"):
                errors.append(f"{path}: library drawable {name} needs the okou_ prefix")
            if owner != path:
                errors.append(f"{path}: duplicate {kind}/{name} already defined in {owner}")
    return errors


if __name__ == "__main__":
    findings = violations(Path(__file__).resolve().parent.parent)
    if findings:
        print("\n".join(findings), file=sys.stderr)
        sys.exit(1)
    print("Android resource ownership and translations audited")
