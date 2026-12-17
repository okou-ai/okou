#!/usr/bin/env python3
"""Guard Composable side-effect, back-handler, STARTED-lifecycle, Coil, motion, and dialog boundaries."""

import os
import re
import sys
from pathlib import Path


ALWAYS_SKIP_DIRS = frozenset({"build", "node_modules"})
ROOT_SKIP_DIRS = frozenset({"capture", "design", "gradle", "scripts"})

BACK_HANDLER_ALLOWED = frozenset(
    {
        Path("core/ui/src/main/kotlin/ai/okou/android/DestinationLifecycle.kt"),
        Path("core/ui/src/main/kotlin/ai/okou/android/SettingsModal.kt"),
    }
)

NAVIGATION_BACK_HANDLER_ALLOWED = frozenset(
    {
        Path("core/ui/src/main/kotlin/ai/okou/android/OkouNavDisplay.kt"),
        Path("core/ui/src/main/kotlin/ai/okou/android/WorkspaceSearchMotion.kt"),
        Path("core/ui/src/main/kotlin/ai/okou/android/WorkspaceToolbarChrome.kt"),
    }
)

# Local-only STARTED lifecycle users (clocks, animations, activity/lifecycle plumbing) that do not
# trigger network reads, disk downloads, or shared model ownership claims.
STARTED_LIFECYCLE_ALLOWED = frozenset(
    {
        Path("app/src/main/kotlin/ai/okou/android/MainActivity.kt"),
        Path("core/ui/src/main/kotlin/ai/okou/android/LocalActivityDates.kt"),
        Path("core/markdown/src/main/kotlin/ai/okou/android/chat/ConversationMarkdownTime.kt"),
        Path("app/src/main/kotlin/ai/okou/android/chat/ChatRunningWave.kt"),
        Path("app/src/main/kotlin/ai/okou/android/chat/ConversationReplyAvatar.kt"),
        Path("feature/connectors/src/main/kotlin/ai/okou/android/connectors/ConnectorAccountPolicyRow.kt"),
        Path("feature/connectors/src/main/kotlin/ai/okou/android/connectors/ConnectorPermissionsScreen.kt"),
    }
)

# Audited Coil Compose image-loader sites: local-only files/bitmaps or RESUMED-gated network reads.
COIL_COMPOSABLE_ALLOWED = frozenset(
    {
        Path("feature/connectors/src/main/kotlin/ai/okou/android/connectors/ConnectorIcon.kt"),
        Path("feature/connectors/src/main/kotlin/ai/okou/android/connectors/CustomConnectorIcon.kt"),
        Path("app/src/main/kotlin/ai/okou/android/auth/WorkspaceLogo.kt"),
        Path("app/src/main/kotlin/ai/okou/android/chat/MailDraftBody.kt"),
        Path("app/src/main/kotlin/ai/okou/android/chat/ChatMessageAttachments.kt"),
        Path("app/src/main/kotlin/ai/okou/android/chat/ChatDraftAttachments.kt"),
        Path("app/src/main/kotlin/ai/okou/android/artifacts/ArtifactImageViewer.kt"),
        Path("app/src/main/kotlin/ai/okou/android/artifacts/ArtifactVideoViewer.kt"),
    }
)

ANIMATE_CONTENT_SIZE_ALLOWED = frozenset(
    {
        Path("core/ui/src/main/kotlin/ai/okou/android/OkouMotion.kt"),
    }
)

RULES = (
    (
        re.compile(r"\bInteractiveLifecycleStartEffect\b"),
        frozenset(),
        "InteractiveLifecycleStartEffect is retired; use LifecycleResumeEffect instead",
    ),
    (
        re.compile(
            r"\bBackHandler\b"
            r"|\bimport\s+androidx\s*\.\s*activity\s*\.\s*compose\s*\.\s*\*"
        ),
        BACK_HANDLER_ALLOWED,
        "use LiveDestinationBackHandler instead of raw BackHandler so STARTED entries do not intercept Back",
    ),
    (
        re.compile(
            r"\bNavigationBackHandler\b"
            r"|\bimport\s+androidx\s*\.\s*navigationevent\s*\.\s*compose\s*\.\s*\*"
        ),
        NAVIGATION_BACK_HANDLER_ALLOWED,
        "gate NavigationBackHandler on rememberDestinationResumed() and audit it in check-compose-effects.py",
    ),
    (
        re.compile(
            r"\bLifecycleStartEffect\b"
            r"|\bON_START\b"
            r"|\brepeatOnLifecycle\s*\(\s*(?:state\s*=\s*)?(?:Lifecycle\s*\.\s*State\s*\.\s*)?STARTED\b"
            r"|\bimport\s+androidx\s*\.\s*lifecycle\s*\.\s*compose\s*\.\s*\*"
        ),
        STARTED_LIFECYCLE_ALLOWED,
        "use LifecycleResumeEffect or Lifecycle.State.RESUMED so STARTED back-stack/underlay entries do not trigger work",
    ),
    (
        re.compile(
            r"\b(?:AsyncImage|rememberAsyncImagePainter|SubcomposeAsyncImage)\b"
            r"|\bimport\s+coil3\s*\.\s*compose\s*\.\s*\*"
        ),
        COIL_COMPOSABLE_ALLOWED,
        "audit new Coil Compose image loaders and gate remote fetches on rememberDestinationActivated() or rememberDestinationResumed()",
    ),
    (
        re.compile(r"\banimateContentSize\b"),
        ANIMATE_CONTENT_SIZE_ALLOWED,
        "use Modifier.okouAnimateContentSize() instead of raw animateContentSize so reduced motion is respected",
    ),
    (
        re.compile(r"\b(?:AlertDialog|BasicAlertDialog)\b"),
        frozenset(),
        "use OkouConfirmationDialog instead of raw AlertDialog/BasicAlertDialog",
    ),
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
            main_dir = current_path / "src" / "main"
            if main_dir.is_dir():
                files.extend(main_dir.rglob("*.kt"))
            dirs.remove("src")
    return sorted(files)


def violations(root: Path) -> list[str]:
    errors = []
    for path in main_source_files(root):
        relative = path.relative_to(root)
        source = code_only(path.read_text()).replace("`", "")
        for pattern, allowed, message in RULES:
            if relative in allowed:
                continue
            for match in pattern.finditer(source):
                line = source.count("\n", 0, match.start()) + 1
                errors.append(f"{relative}:{line}: {message}")
    return errors


if __name__ == "__main__":
    findings = violations(Path(__file__).resolve().parent.parent)
    if findings:
        print("\n".join(findings), file=sys.stderr)
        sys.exit(1)
    print("Android Composable lifecycle and side-effect boundaries audited")
