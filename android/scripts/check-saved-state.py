#!/usr/bin/env python3
"""Keep first-party saved-state writes inside the reviewed native UI boundary."""

import os
import re
import sys
from pathlib import Path


BOUNDARIES = frozenset(
    {
        Path("app/src/debug/kotlin/ai/okou/android/state/CatalogSavedState.kt"),
        Path("app/src/main/kotlin/ai/okou/android/state/SavedUiState.kt"),
        Path("core/media/src/main/kotlin/ai/okou/android/state/MediaSavedState.kt"),
        Path("core/ui/src/main/kotlin/ai/okou/android/state/CoreUiSavedState.kt"),
        Path("feature/artifacts/src/main/kotlin/ai/okou/android/state/ArtifactsSavedState.kt"),
        Path("feature/connectors/src/main/kotlin/ai/okou/android/state/ConnectorsSavedState.kt"),
        Path("feature/remote-devices/src/main/kotlin/ai/okou/android/state/RemoteDevicesSavedState.kt"),
        Path("feature/settings/src/main/kotlin/ai/okou/android/state/SettingsSavedState.kt"),
        Path("feature/updates/src/main/kotlin/ai/okou/android/state/UpdatesSavedState.kt"),
        Path("feature/workflows/src/main/kotlin/ai/okou/android/state/WorkflowsSavedState.kt"),
    }
)
ALWAYS_SKIP_DIRS = frozenset({"build", "node_modules"})
ROOT_SKIP_DIRS = frozenset({"capture", "design", "gradle", "scripts"})
RESTRICTED = re.compile(
    r"\bandroidx\s*\.\s*compose\s*\.\s*runtime\s*\.\s*saveable\b"
    r"|\bandroidx\s*\.\s*lifecycle\s*\.\s*(?:SavedStateHandle|createSavedStateHandle)\b"
    r"|\bandroidx\s*\.\s*savedstate\s*\.\s*(?:compose|serialization)\b"
    r"|\bandroidx\s*\.\s*savedstate\s*\.\s*SavedStateRegistry(?:Owner|Controller)?\b"
    r"|\bimport\s+androidx\s*\.\s*(?:lifecycle|savedstate)\s*\.\s*\*"
    r"|\b(?:registerSavedStateProvider|setSavedStateProvider"
    r"|rememberSerializable|LocalSavedStateRegistryOwner"
    r"|encodeToSavedState|decodeFromSavedState)\b"
)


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
            if end < 0:
                i = len(source)
            else:
                i = end + 3
                while i < len(source) and source[i] == '"':
                    i += 1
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


def violations(root: Path) -> list[str]:
    errors = []
    for path in main_source_files(root):
        relative = path.relative_to(root)
        if relative in BOUNDARIES:
            continue
        source = code_only(path.read_text()).replace("`", "")
        for match in RESTRICTED.finditer(source):
            line = source.count("\n", 0, match.start()) + 1
            errors.append(
                f"{relative}:{line}: use ai.okou.android.state for saved UI metadata; "
                "documents and pending writes belong to their persistent owner"
            )
    return errors


if __name__ == "__main__":
    findings = violations(Path(__file__).resolve().parent.parent)
    if findings:
        print("\n".join(findings), file=sys.stderr)
        sys.exit(1)
    print("Android saved-state API boundary audited")
