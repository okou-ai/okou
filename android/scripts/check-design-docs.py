#!/usr/bin/env python3
"""Verify Android design specification links, index coverage, and authoring boundaries."""

import re
import sys
from pathlib import Path


LINK_RE = re.compile(r"(?<!!)\[([^\]]+)\]\(([^)]+)\)")
INLINE_CODE_RE = re.compile(r"`[^`\n]+`")
HEADING_RE = re.compile(r"^(#{1,6})\s+(.*)$")
SWITCH_VALUE_RE = re.compile(r'=\s*"([A-Za-z0-9_]+)"')

PLUMBING_PATTERNS = (
    (
        "Android/SDK symbol",
        re.compile(
            r"\b(?:"
            r"AuthenticatedWebActivity|FileProvider|ClipData|ListView|ImageDecoder"
            r"|OpenMultipleDocuments|MULTI_PROFILE|WEB_ORIGIN"
            r"|clipToPadding|wrap_content|match_parent|minHeight|widthDp"
            r"|safeDrawing|adjustResize|serverAuthCode"
            r"|Intent\.ACTION_[A-Z0-9_]+|FLAG_ACTIVITY_[A-Z0-9_]+"
            r"|ImeAction\.[A-Za-z0-9_]+|Clerk\.auth\.[A-Za-z0-9_]+"
            r"|Identity\.getAuthorizationClient"
            r"|java\.util\.[A-Za-z0-9_]+|androidx\.[A-Za-z0-9_.]+"
            r"|com\.strava"
            r")\b|okou-auth-web"
        ),
    ),
    (
        "app-private design/platform symbol",
        re.compile(
            r"\b(?:"
            r"Okou[A-Z][A-Za-z0-9_]+|okou[A-Z][A-Za-z0-9_]+"
            r"|LocalOkouColors|FloatingControlEdge"
            r"|ComposerConnector[A-Za-z0-9_]*|ComposerAddSheet|ComposerSlot"
            r"|ChatThreadMenu|ChatCardHeader|ChatCardSummary|ChatAttachmentChips|ChatForms"
            r"|UserMessageView|UserMessageAnnotation|NewChatTagline|MessageActionBar"
            r"|ConversationWorkHeader|ConversationDivider|ConversationApproval[A-Za-z0-9_]*"
            r"|ConversationActionCard|ConversationModelChangeLabel|ConversationSendTransition"
            r"|ConnectorAccountPolicyMenu|ForYouView|ForYouCover"
            r"|SignInPage|SignInWordmark|EntryPage|WorkspaceSignInView|WorkspaceFilterRow"
            r"|SettingsDivider|topScrollEdge|VoiceClip"
            r"|ComputerActions|ComputerTrackpad|ComputerStatus|ComputerImage"
            r"|ComputerDetails|ComputerAccessSheet"
            r"|nestedFill|swipeActions|systemGroupedBackground|providerMark|writesDirection"
            r")\b|core/ui/designsystem"
        ),
    ),
    (
        "raw route or app URL scheme",
        re.compile(
            r"(?<![A-Za-z0-9_.-])(?:"
            r"/api/|/\?settings=|/browsers/|/options/|/chats/"
            r"|/share/threads/|/native/|/sign-in\b|/sign-up\b"
            r")|ai\.okou\.android://|pv-<token>"
        ),
    ),
)


def heading_slug(text: str) -> str:
    """Compute a GitHub-compatible Markdown heading anchor slug."""
    cleaned = re.sub(r"[`*_~]", "", text).strip().lower()
    cleaned = re.sub(r"[^\w\s-]", "", cleaned)
    return re.sub(r"[ \t]", "-", cleaned).strip("-")


def markdown_anchors(text: str) -> set[str]:
    """Collect heading anchors from a Markdown document, ignoring fenced code blocks."""
    anchors: set[str] = set()
    counts: dict[str, int] = {}
    in_fence = False
    for line in text.splitlines():
        if line.lstrip().startswith("```"):
            in_fence = not in_fence
            continue
        if in_fence:
            continue
        match = HEADING_RE.match(line)
        if not match:
            continue
        base = heading_slug(match.group(2))
        if not base:
            continue
        seen = counts.get(base, 0)
        counts[base] = seen + 1
        anchors.add(base if seen == 0 else f"{base}-{seen}")
    return anchors


def iter_unmasked_lines(text: str):
    """Yield (line_number, line) outside fenced code blocks."""
    in_fence = False
    for lineno, line in enumerate(text.splitlines(), 1):
        if line.lstrip().startswith("```"):
            in_fence = not in_fence
            continue
        if not in_fence:
            yield lineno, line


def load_internal_switch_keys(repo_root: Path) -> set[str]:
    """Read camelCase or underscore-prefixed FeatureSwitchKey values when present."""
    key_file = repo_root / "turbo/packages/core/src/feature-switch-key.ts"
    if not key_file.is_file():
        return set()
    keys: set[str] = set()
    for key in SWITCH_VALUE_RE.findall(key_file.read_text(encoding="utf-8")):
        if key.startswith("_") or any(ch.isupper() for ch in key):
            keys.add(key)
    return keys


def _extract_links(line: str) -> list[str]:
    """Return link targets outside inline code spans."""
    stripped = INLINE_CODE_RE.sub(lambda m: " " * len(m.group(0)), line)
    return [target.strip() for _, target in LINK_RE.findall(stripped)]


def _check_links_in_file(
    source_file: Path,
    repo_root: Path,
    anchor_cache: dict[Path, set[str]],
    design_only: bool,
) -> list[str]:
    errors: list[str] = []
    design_root = (repo_root / "android/design").resolve()
    rel = source_file.relative_to(repo_root)
    text = source_file.read_text(encoding="utf-8")
    for lineno, line in iter_unmasked_lines(text):
        for target in _extract_links(line):
            if not target or target.startswith(("http://", "https://", "mailto:")):
                continue
            path_part, _, anchor = target.partition("#")
            resolved = (
                (source_file.parent / path_part).resolve()
                if path_part
                else source_file.resolve()
            )
            if design_only and design_root not in resolved.parents and resolved != design_root:
                continue
            if not resolved.exists():
                errors.append(f"{rel}:{lineno}: broken link target `{target}`")
                continue
            if anchor and resolved.is_file() and resolved.suffix == ".md":
                anchors = anchor_cache.get(resolved)
                if anchors is None:
                    anchors = markdown_anchors(resolved.read_text(encoding="utf-8"))
                    anchor_cache[resolved] = anchors
                if anchor not in anchors:
                    errors.append(f"{rel}:{lineno}: missing anchor `{target}`")
    return errors


def violations(repo_root: Path) -> list[str]:
    """Return sorted diagnostics for Android design specification integrity."""
    design_root = repo_root / "android/design"
    if not design_root.is_dir():
        return []

    design_files = sorted(design_root.rglob("*.md"))
    anchor_cache: dict[Path, set[str]] = {}
    errors: list[str] = []

    # 1. Validate relative file and anchor links inside android/design/
    for doc in design_files:
        errors.extend(_check_links_in_file(doc, repo_root, anchor_cache, design_only=False))

    # 2. Validate links targeting android/design/ from android/README.md, docs/android/, and docs/ios/
    external_docs: list[Path] = []
    android_readme = repo_root / "android/README.md"
    if android_readme.is_file():
        external_docs.append(android_readme)
    android_docs_dir = repo_root / "docs/android"
    if android_docs_dir.is_dir():
        external_docs.extend(sorted(android_docs_dir.rglob("*.md")))
    ios_design_doc = repo_root / "docs/ios/mobile-design-system.md"
    if ios_design_doc.is_file():
        external_docs.append(ios_design_doc)
    for doc in external_docs:
        errors.extend(_check_links_in_file(doc, repo_root, anchor_cache, design_only=True))

    # 3. Ensure every design chapter is indexed in android/design/README.md
    readme = design_root / "README.md"
    if readme.is_file():
        indexed: set[Path] = set()
        for _, line in iter_unmasked_lines(readme.read_text(encoding="utf-8")):
            for target in _extract_links(line):
                if target.startswith(("http://", "https://", "mailto:")):
                    continue
                path_part, _, _ = target.partition("#")
                if path_part:
                    indexed.add((readme.parent / path_part).resolve())
        for doc in design_files:
            if doc.resolve() == readme.resolve():
                continue
            if doc.resolve() not in indexed:
                rel = doc.relative_to(repo_root)
                errors.append(
                    f"android/design/README.md:1: unindexed design chapter `{rel}`"
                )

    # 4. Reject explicit Android/SDK plumbing, raw routes, and internal feature-switch keys
    switch_keys = load_internal_switch_keys(repo_root)
    switch_re = (
        re.compile(r"\b(" + "|".join(sorted(map(re.escape, switch_keys))) + r")\b")
        if switch_keys
        else None
    )

    for doc in design_files:
        rel = doc.relative_to(repo_root)
        text = doc.read_text(encoding="utf-8")
        for lineno, line in iter_unmasked_lines(text):
            heading_match = HEADING_RE.match(line)
            if heading_match:
                heading_text = heading_match.group(2).strip()
                if re.match(r"^verification\s*[-:—–.(]", heading_text, re.IGNORECASE):
                    errors.append(
                        f"{rel}:{lineno}: malformed Verification heading `{heading_text}` "
                        "(keep verification prose in bullets below `## Verification`)"
                    )
            # Ignore Markdown link destination paths when scanning prose for routes/symbols.
            prose = LINK_RE.sub(lambda m: f"[{m.group(1)}]()", line)
            for kind, pattern in PLUMBING_PATTERNS:
                for match in pattern.finditer(prose):
                    errors.append(
                        f"{rel}:{lineno}: disallowed {kind} `{match.group(0)}` in design spec"
                    )
            if switch_re is not None:
                for match in switch_re.finditer(prose):
                    errors.append(
                        f"{rel}:{lineno}: disallowed internal feature-switch key `{match.group(1)}`"
                    )

    return sorted(errors)


def main(argv: list[str]) -> int:
    root = Path(argv[1]).resolve() if len(argv) > 1 else Path(__file__).resolve().parents[2]
    errors = violations(root)
    if errors:
        print(
            "Android design specification check failed (see android/design/README.md):",
            file=sys.stderr,
        )
        for error in errors:
            print(f"  {error}", file=sys.stderr)
        return 1
    print("Android design specification audited")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
