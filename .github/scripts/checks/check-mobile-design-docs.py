#!/usr/bin/env python3
"""Verify mobile design specification links, index coverage, and authoring boundaries."""

import re
import sys
from pathlib import Path


MOBILE_DESIGN_REL = Path("mobile/design")
RETIRED_ANDROID_DESIGN_REL = Path("android/design")
FEATURE_SWITCH_KEY_REL = Path("turbo/packages/core/src/feature-switch-key.ts")


LINK_RE = re.compile(
    r"(?<!!)\[((?:[^\[\]\n]|\n(?!\n))+)\]\((<[^>\n]+>|(?:[^()\n]|\([^()\n]*\))+)\)"
)
FENCE_OPEN_RE = re.compile(r"^[ \t]*(`{3,}|~{3,})(.*)$")
HEADING_RE = re.compile(r"^(#{1,6})\s+(.*)$")
SWITCH_VALUE_RE = re.compile(r'=\s*"([A-Za-z0-9_]+)"')

PLUMBING_PATTERNS = (
    (
        "Android/iOS SDK symbol",
        re.compile(
            r"\b(?:"
            r"AuthenticatedWebActivity|FileProvider|ClipData|ListView|ImageDecoder"
            r"|OpenMultipleDocuments|MULTI_PROFILE|WEB_ORIGIN"
            r"|clipToPadding|wrap_content|match_parent|minHeight|widthDp"
            r"|safeDrawing|adjustResize|serverAuthCode"
            r"|Intent\.ACTION_[A-Z0-9_]+|FLAG_ACTIVITY_[A-Z0-9_]+|FLAG_SECURE"
            r"|ImeAction\.[A-Za-z0-9_]+|Clerk\.auth\.[A-Za-z0-9_]+"
            r"|Identity\.getAuthorizationClient"
            r"|java\.util\.[A-Za-z0-9_]+|androidx\.[A-Za-z0-9_.]+"
            r"|com\.strava"
            r"|SFSafariViewController|ASWebAuthenticationSession|AVPlayer|QLPreviewController"
            r"|WKWebView|UIApplication|NavigationStack"
            r"|DisclosureGroup|confirmationDialog|SecureField"
            r"|systemSmall|systemMedium|systemLarge"
            r"|accessoryRectangular|accessoryCircular|accessoryInline"
            r"|brandSubtle|chromeProfiles|GMAIL_DRAFT_READ_TIMEOUT"
            r")\b|okou-auth-web|#if DEBUG|\.searchable\b"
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
            r")|ai\.okou\.android://|pv-<token>|#gmail-attachment\b"
        ),
    ),
    (
        "raw API/wire JSON field",
        re.compile(
            r"\b(?:"
            r"updatedAt|createdAt|deletedAt|threadId|eventId|clientEventId"
            r"|connectionId|accountIds|mailDraftId|batchId"
            r")\b"
        ),
    ),
    (
        "raw HTTP protocol verb",
        re.compile(
            r"(?<=`)(?:GET|POST|PUT|PATCH|DELETE)(?=`)"
            r"|\b(?:PUT|PATCH)\b"
            r"|\b(?:HTTP|sends?\s+(?:a|an))\s+(?:GET|POST|DELETE)\b"
        ),
    ),
)

CATALOG_ONLY_PATTERNS = (
    (
        "Debug Catalog reference",
        re.compile(
            r"\b(?:Debug [Cc]atalog|Chat catalog|Design [Ss]ystem [Cc]atalog)\b"
            r"|Catalog<[A-Za-z]+>"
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
    for line in _mask_fences(text).splitlines():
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


def _mask_fences(text: str) -> str:
    """Replace fenced code blocks (and fence lines) with empty lines, preserving line numbers."""
    fence_char = ""
    fence_len = 0
    out: list[str] = []
    for line in text.splitlines():
        if fence_char:
            stripped = line.strip(" \t")
            if len(stripped) >= fence_len and stripped == fence_char * len(stripped):
                fence_char = ""
                fence_len = 0
            out.append("")
            continue
        match = FENCE_OPEN_RE.match(line)
        if match:
            marker, info = match.group(1), match.group(2)
            if marker[0] == "~" or "`" not in info:
                fence_char = marker[0]
                fence_len = len(marker)
                out.append("")
                continue
        out.append(line)
    return "\n".join(out)


def _mask_inline_code(text: str) -> str:
    """Replace Markdown inline code spans with spaces while preserving newlines and offsets."""
    parts: list[str] = []
    i = 0
    n = len(text)
    limit = -1
    while i < n:
        if text[i] != "`":
            next_tick = text.find("`", i)
            if next_tick == -1:
                parts.append(text[i:])
                break
            parts.append(text[i:next_tick])
            i = next_tick
        run_end = i
        while run_end < n and text[run_end] == "`":
            run_end += 1
        ticks = text[i:run_end]
        if run_end > limit:
            para_end = text.find("\n\n", run_end)
            limit = n if para_end == -1 else para_end
        close = run_end
        found = -1
        while close < limit:
            pos = text.find(ticks, close, limit)
            if pos == -1:
                break
            end = pos + len(ticks)
            if text[pos - 1] != "`" and (end == n or text[end] != "`"):
                found = end
                break
            while end < limit and text[end] == "`":
                end += 1
            close = end
        if found != -1:
            parts.append(re.sub(r"[^\n]", " ", text[i:found]))
            i = found
        else:
            parts.append(ticks)
            i = run_end
    return "".join(parts)


def _strip_link_destinations(text: str) -> str:
    """Strip real Markdown link targets while preserving inline code and line numbers."""
    masked = _mask_inline_code(text)
    parts: list[str] = []
    cursor = 0
    for match in LINK_RE.finditer(masked):
        target_start, target_end = match.span(2)
        parts.append(text[cursor:target_start])
        cursor = target_end
    parts.append(text[cursor:])
    return "".join(parts)


def load_internal_switch_keys(repo_root: Path) -> set[str] | None:
    """Read camelCase or underscore-prefixed FeatureSwitchKey values, or None if missing."""
    key_file = repo_root / FEATURE_SWITCH_KEY_REL
    if not key_file.is_file():
        return None
    keys: set[str] = set()
    for key in SWITCH_VALUE_RE.findall(key_file.read_text(encoding="utf-8")):
        if key.startswith("_") or any(ch.isupper() for ch in key):
            keys.add(key)
    return keys


def _iter_links(text: str):
    """Yield (line_number, target) for Markdown links outside fenced and inline code."""
    stripped = _mask_inline_code(_mask_fences(text))
    for match in LINK_RE.finditer(stripped):
        lineno = stripped.count("\n", 0, match.start()) + 1
        target = match.group(2).strip()
        if len(target) >= 2 and target[0] == "<" and target[-1] == ">":
            target = target[1:-1].strip()
        yield lineno, target


def _check_links_in_file(
    source_file: Path,
    repo_root: Path,
    anchor_cache: dict[Path, set[str]],
    design_only: bool,
) -> list[str]:
    errors: list[str] = []
    design_roots = (
        (repo_root / MOBILE_DESIGN_REL).resolve(),
        (repo_root / RETIRED_ANDROID_DESIGN_REL).resolve(),
    )
    rel = source_file.relative_to(repo_root)
    text = source_file.read_text(encoding="utf-8")
    for lineno, target in _iter_links(text):
        if not target or target.startswith(("http://", "https://", "mailto:")):
            continue
        path_part, _, anchor = target.partition("#")
        resolved = (
            (source_file.parent / path_part).resolve()
            if path_part
            else source_file.resolve()
        )
        if design_only and not any(
            resolved == root or root in resolved.parents for root in design_roots
        ):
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
    """Return sorted diagnostics for mobile design specification integrity."""
    mobile_root = repo_root / MOBILE_DESIGN_REL
    retired_android_root = repo_root / RETIRED_ANDROID_DESIGN_REL
    anchor_cache: dict[Path, set[str]] = {}
    errors: list[str] = []

    if retired_android_root.exists() or retired_android_root.is_symlink():
        errors.append(
            f"{RETIRED_ANDROID_DESIGN_REL}:1: retired directory "
            f"`{RETIRED_ANDROID_DESIGN_REL}/` must not exist; add chapters under "
            f"`{MOBILE_DESIGN_REL}/`"
        )

    master_readme = mobile_root / "README.md"
    design_files = sorted(mobile_root.rglob("*.md")) if mobile_root.is_dir() else []

    # 1. Validate relative file and anchor links inside mobile/design/
    for doc in design_files:
        errors.extend(_check_links_in_file(doc, repo_root, anchor_cache, design_only=False))

    # 2. Validate external links targeting mobile/design/ or retired android/design/
    external_docs: list[Path] = []
    for candidate in (
        repo_root / "android/README.md",
        repo_root / "ios/README.md",
        repo_root / "docs/docs.md",
        repo_root / "REVIEW.md",
    ):
        if candidate.is_file():
            external_docs.append(candidate)
    for docs_dir in (
        repo_root / "docs/android",
        repo_root / "docs/ios",
        repo_root / "docs/reviews",
    ):
        if docs_dir.is_dir():
            external_docs.extend(sorted(docs_dir.rglob("*.md")))
    for doc in external_docs:
        errors.extend(_check_links_in_file(doc, repo_root, anchor_cache, design_only=True))

    # 3. Ensure master index exists and covers every design chapter
    if not master_readme.is_file():
        errors.append(f"{MOBILE_DESIGN_REL}/README.md:1: missing master design index")
    else:
        indexed: set[Path] = set()
        for _, target in _iter_links(master_readme.read_text(encoding="utf-8")):
            if target.startswith(("http://", "https://", "mailto:")):
                continue
            path_part, _, _ = target.partition("#")
            if path_part:
                indexed.add((master_readme.parent / path_part).resolve())
        master_rel = master_readme.relative_to(repo_root)
        master_resolved = master_readme.resolve()
        for doc in design_files:
            if doc.resolve() == master_resolved:
                continue
            if doc.resolve() not in indexed:
                rel = doc.relative_to(repo_root)
                errors.append(f"{master_rel}:1: unindexed design chapter `{rel}`")

    # 4. Reject duplicate chapter filenames across mobile/design/ subdirectories
    chapters_by_name: dict[str, list[Path]] = {}
    master_resolved = master_readme.resolve()
    for doc in design_files:
        if doc.resolve() == master_resolved:
            continue
        chapters_by_name.setdefault(doc.name, []).append(doc)
    for name, paths in sorted(chapters_by_name.items()):
        if len(paths) > 1:
            joined = ", ".join(str(path.relative_to(repo_root)) for path in paths)
            for doc in paths[1:]:
                rel = doc.relative_to(repo_root)
                errors.append(
                    f"{rel}:1: duplicate design chapter `{name}` across `{joined}`"
                )

    # 5. Reject explicit Android/SDK plumbing, raw routes, and internal feature-switch keys
    switch_keys = load_internal_switch_keys(repo_root)
    if design_files and switch_keys is None:
        errors.append(
            f"{FEATURE_SWITCH_KEY_REL}:1: missing feature switch key source "
            "required for mobile design boundary checks"
        )
    elif design_files and not switch_keys:
        errors.append(
            f"{FEATURE_SWITCH_KEY_REL}:1: no internal feature switch keys parsed "
            "from feature switch source"
        )
    switch_re = (
        re.compile(r"\b(" + "|".join(sorted(map(re.escape, switch_keys))) + r")\b")
        if switch_keys
        else None
    )

    for doc in design_files:
        rel = doc.relative_to(repo_root)
        text = doc.read_text(encoding="utf-8")
        # Strip real Markdown link destinations (including wrapped links) before plumbing scans.
        prose_text = _strip_link_destinations(_mask_fences(text))
        check_debug_catalog = doc.resolve() != master_resolved
        for lineno, prose in enumerate(prose_text.splitlines(), 1):
            heading_match = HEADING_RE.match(prose)
            if heading_match:
                heading_text = heading_match.group(2).strip()
                if re.match(r"^verification\s*[-:—–.(]", heading_text, re.IGNORECASE):
                    errors.append(
                        f"{rel}:{lineno}: malformed Verification heading `{heading_text}` "
                        "(keep verification prose in bullets below `## Verification`)"
                    )
            for kind, pattern in PLUMBING_PATTERNS:
                for match in pattern.finditer(prose):
                    errors.append(
                        f"{rel}:{lineno}: disallowed {kind} `{match.group(0)}` in design spec"
                    )
            if check_debug_catalog:
                for kind, pattern in CATALOG_ONLY_PATTERNS:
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


def default_repo_root() -> Path:
    return Path(__file__).resolve().parents[3]


def main(argv: list[str]) -> int:
    root = Path(argv[1]).resolve() if len(argv) > 1 else default_repo_root()
    errors = violations(root)
    if errors:
        print(
            "Mobile design specification check failed (see mobile/design/README.md):",
            file=sys.stderr,
        )
        for error in errors:
            print(f"  {error}", file=sys.stderr)
        return 1
    print("Mobile design specification audited")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
