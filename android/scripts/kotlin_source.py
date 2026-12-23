"""Select Android production Kotlin files and preserve executable code for source checks."""

import os
import re
from pathlib import Path

ALWAYS_SKIP_DIRS = frozenset({"build", "node_modules"})
ROOT_SKIP_DIRS = frozenset({"capture", "design", "gradle", "scripts"})
CODE_MARKER = re.compile(r'''//[^\n]*|/\*|`[^`\n]*`|\$*(?:"""|")|['{}]''')


def code_only(source: str) -> str:
    """Mask comments and literal text, preserving offsets for actionable diagnostics."""
    result = list(source)
    # Resume the enclosing string when the matching template expression ends.
    templates: list[tuple[int, str]] = []
    braces = 0
    i = 0
    while marker := CODE_MARKER.search(source, i):
        start, i = marker.span()
        token = marker.group()
        if token == "}" and templates and braces == templates[-1][0]:
            _, token = templates.pop()
        elif token in ("{", "}"):
            braces += 1 if token == "{" else -1
            continue

        if token.startswith("`") and token[1:-1].isidentifier():
            # Keep escaped API names visible, but never scan words within a longer quoted name.
            result[start] = result[i - 1] = " "
            continue
        if token == "/*":
            depth = 1
            while i < len(source) and depth:
                if source.startswith("/*", i):
                    depth += 1
                    i += 2
                elif source.startswith("*/", i):
                    depth -= 1
                    i += 2
                else:
                    i += 1
        elif token[0] in ('"', "'", "$"):
            quote = token.lstrip("$")
            # An explicit dollar prefix sets the number required to open an expression.
            interpolation = (token.removesuffix(quote) or "$") + "{"
            while i < len(source):
                if quote != '"""' and source[i] == "\\":
                    i += 2
                elif quote != "'" and source.startswith(interpolation, i):
                    templates.append((braces, token))
                    i += len(interpolation)
                    break
                elif source.startswith(quote, i):
                    i += len(quote)
                    if quote == '"""':
                        while i < len(source) and source[i] == '"':
                            i += 1
                    break
                else:
                    i += 1
        for pos in range(start, min(i, len(source))):
            if result[pos] != "\n":
                result[pos] = " "
    return "".join(result)


def main_source_files(root: Path) -> list[Path]:
    files: list[Path] = []
    for current, dirs, _ in os.walk(root):
        current_path = Path(current)
        skip = ALWAYS_SKIP_DIRS | (ROOT_SKIP_DIRS if current_path == root else frozenset())
        dirs[:] = sorted(
            name for name in dirs if not name.startswith(".") and name not in skip
        )
        if "src" in dirs:
            for source in ("main", "apk", "play", "debug", "release"):
                files.extend((current_path / "src" / source).rglob("*.kt"))
            dirs.remove("src")
    return sorted(files)
