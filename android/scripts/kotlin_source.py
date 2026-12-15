"""Kotlin source discovery and masking for Android source checks."""

import os
from pathlib import Path

ALWAYS_SKIP_DIRS = frozenset({"build", "node_modules"})
ROOT_SKIP_DIRS = frozenset({"design", "gradle", "screenshots", "scripts"})


def code_only(source: str) -> str:
    """Mask comments and literal text, preserving offsets for actionable diagnostics."""
    result = list(source)
    # A template expression suspends its string until the matching closing
    # brace. Nested Kotlin blocks have their own braces but no string to resume.
    templates: list[str | None] = []
    quote = None
    i = 0
    while i < len(source):
        start = i
        if quote:
            while i < len(source):
                if source.startswith(quote, i):
                    i += len(quote)
                    # A raw string can end with literal quotes before its closing triple.
                    if quote == '"""':
                        while source.startswith('"', i):
                            i += 1
                    quote = None
                    break
                if quote != "'" and source.startswith("${", i):
                    templates.append(quote)
                    quote = None
                    i += 2
                    break
                i += 2 if quote != '"""' and source[i] == "\\" else 1
        elif source.startswith("//", i):
            end = source.find("\n", i)
            i = len(source) if end < 0 else end
        elif source.startswith("/*", i):
            depth = 1
            i += 2
            while i < len(source) and depth:
                if source.startswith("/*", i):
                    depth += 1
                    i += 2
                elif source.startswith("*/", i):
                    depth -= 1
                    i += 2
                else:
                    i += 1
        elif source[i] in ('"', "'"):
            quote = '"""' if source.startswith('"""', i) else source[i]
            i += len(quote)
        elif templates and source[i] == "}" and templates[-1]:
            quote = templates.pop()
            i += 1
        else:
            if templates and source[i] == "{":
                templates.append(None)
            elif templates and source[i] == "}":
                templates.pop()
            i += 1
            continue
        for pos in range(start, min(i, len(source))):
            if result[pos] != "\n":
                result[pos] = " "
    return "".join(result)


def source_files(root: Path, *source_sets: str) -> list[Path]:
    files: list[Path] = []
    for current, dirs, _ in os.walk(root):
        current_path = Path(current)
        skip = ALWAYS_SKIP_DIRS | (
            ROOT_SKIP_DIRS if current_path == root else frozenset()
        )
        dirs[:] = sorted(
            name for name in dirs if not name.startswith(".") and name not in skip
        )
        if "src" in dirs:
            for name in source_sets:
                files.extend((current_path / "src" / name).rglob("*.kt"))
            dirs.remove("src")
    return sorted(files)
