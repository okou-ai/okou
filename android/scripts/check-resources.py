#!/usr/bin/env python3
"""Check Android resource conventions, ownership, translations, and cross-module usage."""

import re
import sys
from collections import defaultdict, deque
from collections.abc import Iterator
from pathlib import Path
from xml.etree import ElementTree

from kotlin_source import code_only


# English uses the default values. AGP's additional region filters are for dependencies.
TRANSLATIONS = (
    "values-b+zh+Hans", "values-b+zh+Hant", "values-de", "values-es", "values-fr",
    "values-hi", "values-in", "values-it", "values-ja", "values-ko", "values-pt",
)
SOURCES = ("main", "apk", "debug", "release", "play")
ANDROID_NS = "http://schemas.android.com/apk/res/android"
TOOLS_NS = "http://schemas.android.com/tools"
RES_AUTO_NS = "http://schemas.android.com/apk/res-auto"
ANDROID_TINT = f"{{{ANDROID_NS}}}tint"
TOOLS_PREFIX = f"{{{TOOLS_NS}}}"
TOOLS_IGNORE = f"{TOOLS_PREFIX}ignore"
RES_AUTO_PREFIX = f"{{{RES_AUTO_NS}}}"
RESOURCE_TYPES = (
    "anim", "animator", "array", "attr", "bool", "color", "dimen", "drawable",
    "font", "fraction", "id", "integer", "interpolator", "layout", "menu",
    "mipmap", "navigation", "plurals", "raw", "string", "style", "styleable",
    "transition", "xml",
)
RESOURCE_TYPE_SET = frozenset(RESOURCE_TYPES)
RESOURCE_TYPE_PATTERN = "|".join(RESOURCE_TYPES)
XML_REF_RE = re.compile(r"@(?:(\*?[A-Za-z0-9_.]+):)?\+?([a-zA-Z0-9_]+)/([a-zA-Z0-9_.]+)")
ATTR_REF_RE = re.compile(r"\?(?:(\*?[A-Za-z0-9_.]+):)?(?:attr/)?([a-zA-Z0-9_.]+)")
NAMESPACE_RE = re.compile(r'\bnamespace\s*=\s*"([^"]+)"')
IMPORT_R_RE = re.compile(
    r"^\s*import\s+(?:static\s+)?([A-Za-z0-9_.]+)\.R"
    r"(?:\.([A-Za-z0-9_]+)(?:\.([A-Za-z0-9_*]+))?)?"
    r"(?:\s+as\s+([A-Za-z_][A-Za-z0-9_]*))?\s*;?\s*$",
    re.M,
)
PACKAGE_OR_IMPORT_RE = re.compile(r"^\s*(?:package|import)\s+[^\n]*", re.M)
R_REF_RE = re.compile(
    rf"\b([A-Za-z_][A-Za-z0-9_]*(?:\s*\.\s*[A-Za-z_][A-Za-z0-9_]*)*)"
    rf"\s*\.\s*({RESOURCE_TYPE_PATTERN})\s*\.\s*([A-Za-z0-9_]+)\b"
)
IDENT_RE = re.compile(r"\b([A-Za-z_][A-Za-z0-9_]*)\b")
GET_IDENTIFIER_RE = re.compile(r"(?:\bgetIdentifier\s*\(|::\s*getIdentifier\b)")
Key = tuple[str, str]


class ResourceTreeBuilder(ElementTree.TreeBuilder):
    def doctype(self, name, public_id, system_id):
        raise ValueError("DOCTYPE is prohibited in Android resources")


def parse_xml(path: Path, relative: Path, errors: list[str]) -> ElementTree.Element | None:
    try:
        parser = ElementTree.XMLParser(target=ResourceTreeBuilder())
        return ElementTree.fromstring(path.read_bytes(), parser=parser)
    except (ElementTree.ParseError, ValueError) as error:
        errors.append(f"{relative}: {error}")
        return None


def _is_android_package(package: str | None) -> bool:
    if not package:
        return False
    cleaned = package.lstrip("*")
    return cleaned == "android" or cleaned.startswith("android.")


def _xml_value_ref(value: str) -> Key | None:
    stripped = value.strip()
    if not stripped:
        return None
    if stripped.startswith("@"):
        match = XML_REF_RE.fullmatch(stripped)
        if match and not _is_android_package(match.group(1)):
            kind = match.group(2)
            if kind in RESOURCE_TYPE_SET:
                return (kind, match.group(3))
    elif stripped.startswith("?"):
        match = ATTR_REF_RE.fullmatch(stripped)
        if match and not _is_android_package(match.group(1)):
            return ("attr", match.group(2))
    return None


def extract_xml_refs(element: ElementTree.Element) -> set[Key]:
    """Return local Android resource references within an XML element subtree."""
    refs: set[Key] = set()
    for node in element.iter():
        for attr_key, attr_value in node.attrib.items():
            if attr_key.startswith(TOOLS_PREFIX):
                continue
            if attr_key.startswith(RES_AUTO_PREFIX):
                refs.add(("attr", attr_key.removeprefix(RES_AUTO_PREFIX)))
            ref = _xml_value_ref(attr_value)
            if ref is not None:
                refs.add(ref)
        if node.tag == "style":
            raw_parent = node.get("parent")
            if raw_parent is not None:
                parent = raw_parent.strip()
                if parent and not parent.startswith(
                    ("android:", "@android:", "*android:", "@*android:")
                ):
                    if _xml_value_ref(parent) is None:
                        refs.add(("style", parent))
            else:
                style_name = (node.get("name") or "").strip()
                if "." in style_name:
                    refs.add(("style", style_name.rsplit(".", 1)[0]))
            for child in node:
                if child.tag != "item":
                    continue
                item_name = (child.get("name") or "").strip()
                if not item_name:
                    continue
                if ":" in item_name:
                    pkg, attr_name = item_name.split(":", 1)
                    if not _is_android_package(pkg) and attr_name:
                        refs.add(("attr", attr_name))
                else:
                    refs.add(("attr", item_name))
        if node.text:
            ref = _xml_value_ref(node.text)
            if ref is not None:
                refs.add(ref)
    return refs


def check_library_unused_ignores(
    root_el: ElementTree.Element, relative: Path, errors: list[str]
) -> None:
    """Reject redundant tools:ignore=\"UnusedResources\" in library resource XML."""
    for node in root_el.iter():
        ignore = node.get(TOOLS_IGNORE)
        if not ignore:
            continue
        ignored_ids = {item.strip() for item in ignore.split(",")}
        if "UnusedResources" not in ignored_ids:
            continue
        name = node.get("name")
        target = f"{node.tag}/{name}" if name else f"<{node.tag}>"
        errors.append(
            f'{relative}: remove redundant tools:ignore="UnusedResources" on {target} '
            "(library lint skips UnusedResources; check-resources.py checks cross-module usage)"
        )


def resources(
    path: Path,
    relative: Path,
    is_library: bool,
    errors: list[str],
    parse_errors: list[str],
    edges: dict[Key, set[Key]],
) -> Iterator[tuple[Key, bool]]:
    """Yield valid resource identities, locale-parity flag, and record XML reference edges."""
    folder = path.parent.name.split("-", 1)[0]
    if path.suffix != ".xml" or folder == "raw":
        if folder != "values":
            # A nine-patch foo.9.png has the same resource name as foo.xml.
            yield (folder, path.name.split(".", 1)[0]), False
        return

    root_el = parse_xml(path, relative, parse_errors)
    if root_el is None:
        return
    if is_library:
        check_library_unused_ignores(root_el, relative, errors)

    if folder != "values":
        key = (folder, path.name.split(".", 1)[0])
        if folder == "drawable" and any(ANDROID_TINT in vector.attrib for vector in root_el.iter("vector")):
            errors.append(f"{relative}: remove android:tint from vector drawables")
        edges[key].update(extract_xml_refs(root_el))
        yield key, False
        return

    for value in root_el:
        name = value.get("name")
        kind = value.get("type") if value.tag == "item" else value.tag
        if not name or not kind or kind in ("public", "java-symbol"):
            continue
        if kind in ("string-array", "integer-array"):
            kind = "array"
        key = (kind, name)
        edges[key].update(extract_xml_refs(value))
        translated = kind in ("string", "plurals") and value.get("translatable") != "false"
        yield key, translated
        if kind == "declare-styleable":
            for attr in value.findall("attr"):
                # A bare attr references an existing definition, including framework attributes.
                attr_name = attr.get("name")
                if not attr_name:
                    continue
                if not attr_name.startswith("android:"):
                    edges[key].add(("attr", attr_name))
                if "format" in attr.attrib or len(attr):
                    yield ("attr", attr_name), False


def module_namespaces(modules: list[Path]) -> set[str]:
    namespaces: set[str] = set()
    for module in modules:
        gradle = module / "build.gradle.kts"
        if not gradle.is_file():
            continue
        match = NAMESPACE_RE.search(gradle.read_text(encoding="utf-8"))
        if match:
            namespaces.add(match.group(1))
    return namespaces


def is_local_r_package(package: str, namespaces: set[str]) -> bool:
    if _is_android_package(package):
        return False
    return not namespaces or package in namespaces


def extract_code_refs(
    source: str,
    namespaces: set[str],
    declared: dict[Key, dict[Path, Path]],
    relative: Path,
    errors: list[str],
) -> set[Key]:
    """Extract local R.* resource references from Kotlin/Java source after stripping comments/strings."""
    code = code_only(source)
    for match in GET_IDENTIFIER_RE.finditer(code):
        line = code.count("\n", 0, match.start()) + 1
        errors.append(
            f"{relative}:{line}: do not use Resources.getIdentifier; reference resources "
            "statically via R.* so unused-resource checks and R8 shrinking stay accurate"
        )
    bare_r_local = True
    r_aliases: set[str] = set()
    type_aliases: dict[str, str] = {}
    direct_imports: list[tuple[str, str, str]] = []
    wildcard_types: set[str] = set()

    for match in IMPORT_R_RE.finditer(code):
        pkg, res_type, res_name, alias = match.groups()
        local = is_local_r_package(pkg, namespaces)
        if res_type is None:
            if alias is None or alias == "R":
                if not local:
                    bare_r_local = False
            elif local:
                r_aliases.add(alias)
        elif local and res_type in RESOURCE_TYPE_SET:
            if res_name is None:
                type_aliases[alias or res_type] = res_type
            elif res_name == "*":
                wildcard_types.add(res_type)
            else:
                direct_imports.append((res_type, res_name, alias or res_name))

    body = PACKAGE_OR_IMPORT_RE.sub("", code)
    refs: set[Key] = set()

    for match in R_REF_RE.finditer(body):
        qualifier = re.sub(r"\s+", "", match.group(1))
        kind, name = match.group(2), match.group(3)
        if "." in qualifier:
            pkg, ident = qualifier.rsplit(".", 1)
            if ident == "R" and is_local_r_package(pkg, namespaces):
                refs.add((kind, name))
        elif (qualifier == "R" and bare_r_local) or qualifier in r_aliases:
            refs.add((kind, name))

    for alias, kind in type_aliases.items():
        pattern = re.compile(rf"(?<![.\w]){re.escape(alias)}\s*\.\s*([A-Za-z0-9_]+)\b")
        for match in pattern.finditer(body):
            refs.add((kind, match.group(1)))

    if direct_imports or wildcard_types:
        body_idents = set(IDENT_RE.findall(body))
        for kind, name, symbol in direct_imports:
            if symbol in body_idents:
                refs.add((kind, name))
        if wildcard_types:
            by_type: dict[str, set[str]] = defaultdict(set)
            styleables: set[str] = set()
            for kind, name in declared:
                if kind in wildcard_types:
                    by_type[kind].add(name)
                    if "." in name:
                        by_type[kind].add(name.replace(".", "_"))
                elif kind == "declare-styleable" and "styleable" in wildcard_types:
                    styleables.add(name)
            for kind, candidates in by_type.items():
                for name in candidates & body_idents:
                    refs.add((kind, name))
            if styleables:
                for ident in body_idents:
                    if ident in styleables or any(ident.startswith(f"{s}_") for s in styleables):
                        refs.add(("styleable", ident))

    return refs


def collect_root_refs(
    root: Path,
    modules: list[Path],
    namespaces: set[str],
    declared: dict[Key, dict[Path, Path]],
    errors: list[str],
    parse_errors: list[str],
) -> set[Key]:
    refs: set[Key] = set()
    for module in modules:
        for source in SOURCES:
            source_dir = module / "src" / source
            if not source_dir.is_dir():
                continue
            manifest = source_dir / "AndroidManifest.xml"
            if manifest.is_file():
                tree = parse_xml(manifest, manifest.relative_to(root), parse_errors)
                if tree is not None:
                    refs.update(extract_xml_refs(tree))
            for ext in ("*.kt", "*.java"):
                for path in sorted(source_dir.rglob(ext)):
                    refs.update(
                        extract_code_refs(
                            path.read_text(encoding="utf-8"),
                            namespaces,
                            declared,
                            path.relative_to(root),
                            errors,
                        )
                    )
    return refs


def reachable_resources(
    root_refs: set[Key],
    declared: dict[Key, dict[Path, Path]],
    edges: dict[Key, set[Key]],
) -> set[Key]:
    underscored: dict[Key, set[Key]] = defaultdict(set)
    styleables: set[str] = set()
    for kind, name in declared:
        if "." in name:
            underscored[(kind, name.replace(".", "_"))].add((kind, name))
        if kind == "declare-styleable":
            styleables.add(name)

    expanded: set[Key] = set()
    for kind, name in root_refs:
        expanded.add((kind, name))
        if (kind, name) in underscored:
            expanded.update(underscored[(kind, name)])
        if kind == "styleable":
            if name in styleables:
                expanded.add(("declare-styleable", name))
            for styleable in styleables:
                prefix = f"{styleable}_"
                if name.startswith(prefix):
                    expanded.add(("declare-styleable", styleable))
                    expanded.add(("attr", name.removeprefix(prefix)))

    visited = set(expanded)
    queue = deque(expanded)
    while queue:
        current = queue.popleft()
        for target in edges.get(current, ()):
            if target not in visited:
                visited.add(target)
                queue.append(target)
    return visited


def violations(root: Path) -> list[str]:
    errors: list[str] = []
    parse_errors: list[str] = []
    owners: dict[Key, dict[Path, Path]] = defaultdict(dict)
    value_keys: set[Key] = set()
    base_defined: set[tuple[Path, Key]] = set()
    extra_only: set[tuple[Path, Key]] = set()
    edges: dict[Key, set[Key]] = defaultdict(set)
    modules = [root / "app", *sorted(root.glob("core/*")), *sorted(root.glob("feature/*"))]
    for module in modules:
        is_library = module != root / "app"
        main_keys: set[Key] = set()
        for source in SOURCES:
            res = module / "src" / source / "res"
            if not res.is_dir():
                continue
            keys: dict[str, set[Key]] = defaultdict(set)
            for path in sorted(res.glob("*/*")):
                if path.name.startswith(".") or not path.is_file():
                    continue
                relative = path.relative_to(root)
                folder = path.parent.name
                for key, translated in resources(path, relative, is_library, errors, parse_errors, edges):
                    owners[key].setdefault(module, relative)
                    if not folder.startswith("values-"):
                        base_defined.add((module, key))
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
                for item in extra:
                    extra_only.add((module, item))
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

    namespaces = module_namespaces(modules)
    root_refs = collect_root_refs(root, modules, namespaces, owners, errors, parse_errors)
    errors.extend(parse_errors)
    if not parse_errors:
        reachable = reachable_resources(root_refs, owners, edges)
        unused_entries: list[tuple[Path, str, str]] = []
        for key, definitions in owners.items():
            if key in reachable:
                continue
            kind, name = key
            for module, path in definitions.items():
                if (module, key) in extra_only and (module, key) not in base_defined:
                    continue
                unused_entries.append((path, kind, name))
        for path, kind, name in sorted(unused_entries):
            errors.append(f"{path}: unused {kind}/{name}")
    return errors


if __name__ == "__main__":
    findings = violations(Path(__file__).resolve().parent.parent)
    if findings:
        print("\n".join(findings), file=sys.stderr)
        sys.exit(1)
    print("Android resource ownership, translations and usage audited")
