"""Kotlin source discovery and masking for Android source checks."""

import os
from pathlib import Path

ALWAYS_SKIP_DIRS = frozenset({"build", "node_modules"})
ROOT_SKIP_DIRS = frozenset({"design", "gradle", "screenshots", "scripts"})


def code_only(source: str) -> str:
    """Mask comments and literal text, preserving offsets for actionable diagnostics."""
    result = list(source)
    i = 0
    while i < len(source):
        start = i
        if source.startswith("//", i):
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
        elif source.startswith('"""', i):
            end = source.find('"""', i + 3)
            i = len(source) if end < 0 else end + 3
        elif source[i] in ('"', "'"):
            quote = source[i]
            i += 1
            while i < len(source):
                if source[i] == "\\":
                    i += 2
                elif source[i] == quote:
                    i += 1
                    break
                else:
                    i += 1
        else:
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
