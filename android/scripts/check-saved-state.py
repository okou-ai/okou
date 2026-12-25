#!/usr/bin/env python3
"""Keep first-party saved-state writes inside the reviewed native UI boundary."""

import re
import sys
from pathlib import Path

from kotlin_source import code_only, main_source_files


BOUNDARIES = frozenset(
    {
        Path("app/src/debug/kotlin/ai/okou/android/state/CatalogSavedState.kt"),
        Path("app/src/main/kotlin/ai/okou/android/state/SavedUiState.kt"),
        Path("core/media/src/main/kotlin/ai/okou/android/state/MediaSavedState.kt"),
        Path("core/ui/src/main/kotlin/ai/okou/android/state/CoreUiSavedState.kt"),
        Path("feature/artifacts/src/main/kotlin/ai/okou/android/state/ArtifactsSavedState.kt"),
        Path("feature/composer/src/main/kotlin/ai/okou/android/state/ComposerSavedState.kt"),
        Path("feature/connectors/src/main/kotlin/ai/okou/android/state/ConnectorsSavedState.kt"),
        Path("feature/conversation/src/main/kotlin/ai/okou/android/state/ConversationSavedState.kt"),
        Path("feature/remote-devices/src/main/kotlin/ai/okou/android/state/RemoteDevicesSavedState.kt"),
        Path("feature/settings/src/main/kotlin/ai/okou/android/state/SettingsSavedState.kt"),
        Path("feature/workflows/src/main/kotlin/ai/okou/android/state/WorkflowsSavedState.kt"),
    }
)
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


def violations(root: Path, *, check_stale_boundaries: bool = False) -> list[str]:
    errors = []
    matched_boundaries: set[Path] = set()
    for path in main_source_files(root):
        relative = path.relative_to(root)
        source = code_only(path.read_text())
        if relative in BOUNDARIES:
            if check_stale_boundaries and RESTRICTED.search(source):
                matched_boundaries.add(relative)
            continue
        for match in RESTRICTED.finditer(source):
            line = source.count("\n", 0, match.start()) + 1
            errors.append(
                f"{relative}:{line}: use ai.okou.android.state for saved UI metadata; "
                "documents and pending writes belong to their persistent owner"
            )
    if check_stale_boundaries:
        for stale in sorted(BOUNDARIES - matched_boundaries):
            errors.append(
                f"{stale}: unused BOUNDARIES entry; remove it from check-saved-state.py"
            )
    return errors


if __name__ == "__main__":
    findings = violations(Path(__file__).resolve().parent.parent, check_stale_boundaries=True)
    if findings:
        print("\n".join(findings), file=sys.stderr)
        sys.exit(1)
    print("Android saved-state API boundary audited")
