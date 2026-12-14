"""Keep first-party saved-state writes inside the reviewed native UI boundary."""

import re
import sys
from pathlib import Path

from kotlin_source import code_only, source_files

BOUNDARY = Path("app/src/main/kotlin/ai/okou/android/state/SavedUiState.kt")
RESTRICTED = re.compile(
    r"\bandroidx\s*\.\s*compose\s*\.\s*runtime\s*\.\s*saveable\b"
    r"|\bandroidx\s*\.\s*lifecycle\s*\.\s*(?:SavedStateHandle|createSavedStateHandle)\b"
    r"|\bandroidx\s*\.\s*savedstate\s*\.\s*SavedStateRegistry(?:Owner|Controller)?\b"
    r"|\bimport\s+androidx\s*\.\s*(?:lifecycle|savedstate)\s*\.\s*\*"
    r"|\b(?:registerSavedStateProvider|setSavedStateProvider)\b"
)


def violations(root: Path) -> list[str]:
    errors = []
    for path in source_files(root, "main"):
        relative = path.relative_to(root)
        if relative == BOUNDARY:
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
