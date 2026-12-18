#!/usr/bin/env python3
"""Enforce Android Gradle module layering and declared dependency acyclicity."""

from __future__ import annotations

from collections import deque
import os
from pathlib import Path
import re
import sys
from typing import NamedTuple


ALWAYS_SKIP_DIRS = frozenset({"build", ".gradle", "node_modules"})
ROOT_SKIP_DIRS = frozenset({"capture", "design", "gradle", "scripts"})
SEGMENT_RE = re.compile(r"^[a-z][a-z0-9-]*$")
IDENT_START_RE = re.compile(r"[A-Za-z_]")
IDENT_CONT_RE = re.compile(r"[A-Za-z0-9_]")

ALLOWED_TARGET_LAYERS: dict[str, frozenset[str]] = {
    "app": frozenset({"core", "feature"}),
    "feature": frozenset({"core"}),
    "core": frozenset({"core"}),
    "checks": frozenset(),
}

CORE_API_COMMON_MODULE = ":core:api-common"
CORE_API_MONOLITH_MODULE = ":core:api"


def is_core_api_domain_module(module_path: str) -> bool:
    return (
        module_path.startswith(":core:api-")
        and module_path != CORE_API_COMMON_MODULE
        and module_layer(module_path) == "core"
    )


def core_api_sublayer_violation(edge: Edge) -> str | None:
    if edge.source == CORE_API_COMMON_MODULE:
        return (
            f"{edge.relative_path}:{edge.line}: {edge.source} (core api-common) must not "
            f"depend on {edge.target}; {CORE_API_COMMON_MODULE} must not declare project dependencies"
        )
    if is_core_api_domain_module(edge.source) and edge.target != CORE_API_COMMON_MODULE:
        return (
            f"{edge.relative_path}:{edge.line}: {edge.source} (core api-domain) must not "
            f"depend on {edge.target}; :core:api-<domain> modules may depend only on {CORE_API_COMMON_MODULE}"
        )
    if edge.source == CORE_API_MONOLITH_MODULE and is_core_api_domain_module(edge.target):
        return (
            f"{edge.relative_path}:{edge.line}: {edge.source} (core) must not "
            f"depend on {edge.target} (core api-domain); {CORE_API_MONOLITH_MODULE} must not depend on :core:api-<domain> modules"
        )
    return None


class Token(NamedTuple):
    kind: str  # IDENT, STRING, CHAR, PUNCT, OTHER
    value: str
    line: int
    interpolated: bool = False


class Edge(NamedTuple):
    source: str
    target: str
    relative_path: str
    line: int


def module_layer(module_path: str) -> str | None:
    if module_path == ":app":
        return "app"
    if module_path == ":checks":
        return "checks"
    parts = module_path.lstrip(":").split(":")
    if len(parts) == 2 and parts[0] in ("core", "feature") and SEGMENT_RE.fullmatch(parts[1]):
        return parts[0]
    return None


def normalize_module_path(raw: str, *, require_leading_colon: bool) -> str | None:
    if not raw or (require_leading_colon and not raw.startswith(":")):
        return None
    stripped = raw[1:] if raw.startswith(":") else raw
    if not stripped:
        return None
    parts = stripped.split(":")
    if not all(SEGMENT_RE.fullmatch(part) for part in parts):
        return None
    return ":" + ":".join(parts)


def _tokenize_segment(
    source: str,
    start: int,
    line: int,
    relative_path: str,
    *,
    stop_at_rbrace: bool,
) -> tuple[list[Token], list[str], int, int, bool]:
    """Tokenize Kotlin Gradle DSL, optionally stopping at the matching '}' of a ${...} template."""
    tokens: list[Token] = []
    errors: list[str] = []
    i = start
    length = len(source)
    brace_depth = 0

    while i < length:
        ch = source[i]
        if ch == "\n":
            line += 1
            i += 1
            continue
        if ch.isspace():
            i += 1
            continue
        if source.startswith("//", i):
            end = source.find("\n", i)
            i = length if end < 0 else end
            continue
        if source.startswith("/*", i):
            start_line = line
            depth = 1
            i += 2
            while i < length and depth:
                if source.startswith("/*", i):
                    depth += 1
                    i += 2
                elif source.startswith("*/", i):
                    depth -= 1
                    i += 2
                else:
                    if source[i] == "\n":
                        line += 1
                    i += 1
            if depth:
                errors.append(f"{relative_path}:{start_line}: unterminated block comment")
            continue
        if source.startswith('"""', i):
            start_line = line
            i += 3
            chars: list[str] = []
            embedded: list[Token] = []
            interpolated = False
            closed = False
            template_error = False
            while i < length:
                if source.startswith('"""', i):
                    close_end = i + 3
                    while close_end < length and source[close_end] == '"':
                        close_end += 1
                    extra = close_end - (i + 3)
                    if extra:
                        chars.append('"' * extra)
                    i = close_end
                    closed = True
                    break
                c = source[i]
                if c == "$" and i + 1 < length and source[i + 1] == "{":
                    interpolated = True
                    expr_line = line
                    inner_tokens, inner_errors, i, line, expr_closed = _tokenize_segment(
                        source, i + 2, line, relative_path, stop_at_rbrace=True
                    )
                    errors.extend(inner_errors)
                    if not expr_closed:
                        errors.append(
                            f"{relative_path}:{expr_line}: unterminated string template expression"
                        )
                        template_error = True
                        break
                    embedded.append(Token("PUNCT", "{", expr_line))
                    embedded.extend(inner_tokens)
                    embedded.append(Token("PUNCT", "}", line))
                    continue
                if c == "$" and i + 1 < length and (
                    IDENT_START_RE.match(source[i + 1]) or source[i + 1] == "`"
                ):
                    interpolated = True
                if c == "\n":
                    line += 1
                chars.append(c)
                i += 1
            if not closed:
                if not template_error:
                    errors.append(f"{relative_path}:{start_line}: unterminated multiline string")
                break
            tokens.append(Token("STRING", "".join(chars), start_line, interpolated=interpolated))
            tokens.extend(embedded)
            continue
        if ch == '"':
            start_line = line
            i += 1
            chars = []
            embedded = []
            interpolated = False
            closed = False
            template_error = False
            while i < length:
                c = source[i]
                if c == "\n":
                    break
                if c == "\\":
                    if i + 1 >= length or source[i + 1] == "\n":
                        i += 1
                        break
                    nxt = source[i + 1]
                    if nxt in ('"', "\\", "$", "'"):
                        chars.append(nxt)
                    elif nxt == "n":
                        chars.append("\n")
                    elif nxt == "r":
                        chars.append("\r")
                    elif nxt == "t":
                        chars.append("\t")
                    else:
                        # Treat unknown escapes (such as \uXXXX) conservatively as non-plain.
                        interpolated = True
                        chars.append("\\" + nxt)
                    i += 2
                    continue
                if c == '"':
                    i += 1
                    closed = True
                    break
                if c == "$" and i + 1 < length and source[i + 1] == "{":
                    interpolated = True
                    expr_line = line
                    inner_tokens, inner_errors, i, line, expr_closed = _tokenize_segment(
                        source, i + 2, line, relative_path, stop_at_rbrace=True
                    )
                    errors.extend(inner_errors)
                    if not expr_closed:
                        errors.append(
                            f"{relative_path}:{expr_line}: unterminated string template expression"
                        )
                        template_error = True
                        break
                    embedded.append(Token("PUNCT", "{", expr_line))
                    embedded.extend(inner_tokens)
                    embedded.append(Token("PUNCT", "}", line))
                    continue
                if c == "$" and i + 1 < length and (
                    IDENT_START_RE.match(source[i + 1]) or source[i + 1] == "`"
                ):
                    interpolated = True
                chars.append(c)
                i += 1
            if not closed:
                if not template_error:
                    errors.append(f"{relative_path}:{start_line}: unterminated string literal")
                continue
            tokens.append(Token("STRING", "".join(chars), start_line, interpolated=interpolated))
            tokens.extend(embedded)
            continue
        if ch == "'":
            start_line = line
            i += 1
            closed = False
            while i < length:
                c = source[i]
                if c == "\n":
                    break
                if c == "\\":
                    if i + 1 >= length or source[i + 1] == "\n":
                        i += 1
                        break
                    i += 2
                    continue
                if c == "'":
                    i += 1
                    closed = True
                    break
                i += 1
            if not closed:
                errors.append(f"{relative_path}:{start_line}: unterminated character literal")
                continue
            tokens.append(Token("CHAR", "", start_line))
            continue
        if ch == "`":
            start_line = line
            end = source.find("`", i + 1)
            newline = source.find("\n", i + 1)
            if end < 0 or (newline >= 0 and newline < end):
                errors.append(f"{relative_path}:{start_line}: unterminated backtick identifier")
                i = length if newline < 0 else newline
                continue
            tokens.append(Token("IDENT", source[i + 1 : end], start_line))
            i = end + 1
            continue
        if IDENT_START_RE.match(ch):
            start_ident = i
            i += 1
            while i < length and IDENT_CONT_RE.match(source[i]):
                i += 1
            tokens.append(Token("IDENT", source[start_ident:i], line))
            continue
        if ch in "(),=.{}":
            if stop_at_rbrace:
                if ch == "{":
                    brace_depth += 1
                elif ch == "}":
                    if brace_depth == 0:
                        return tokens, errors, i + 1, line, True
                    brace_depth -= 1
            tokens.append(Token("PUNCT", ch, line))
            i += 1
            continue
        tokens.append(Token("OTHER", ch, line))
        i += 1

    return tokens, errors, i, line, False


def tokenize(source: str, relative_path: str) -> tuple[list[Token], list[str]]:
    """Tokenize Kotlin Gradle DSL, stripping comments while keeping string literals."""
    tokens, errors, _, _, _ = _tokenize_segment(
        source, 0, 1, relative_path, stop_at_rbrace=False
    )
    return tokens, errors


def read_call_args(
    tokens: list[Token], lparen_index: int
) -> tuple[list[list[Token]] | None, int]:
    """Read comma-separated top-level arguments inside a parenthesized call."""
    args: list[list[Token]] = []
    current: list[Token] = []
    paren_depth = 0
    brace_depth = 0
    i = lparen_index + 1
    while i < len(tokens):
        tok = tokens[i]
        if tok.kind == "PUNCT" and tok.value == "(":
            paren_depth += 1
            current.append(tok)
        elif tok.kind == "PUNCT" and tok.value == ")":
            if paren_depth == 0 and brace_depth == 0:
                if current:
                    args.append(current)
                return args, i
            if paren_depth > 0:
                paren_depth -= 1
            current.append(tok)
        elif tok.kind == "PUNCT" and tok.value == "{":
            brace_depth += 1
            current.append(tok)
        elif tok.kind == "PUNCT" and tok.value == "}":
            if brace_depth > 0:
                brace_depth -= 1
            current.append(tok)
        elif tok.kind == "PUNCT" and tok.value == "," and paren_depth == 0 and brace_depth == 0:
            if not current:
                return None, i
            args.append(current)
            current = []
        else:
            current.append(tok)
        i += 1
    return None, len(tokens) - 1


def is_dot_preceded(tokens: list[Token], index: int) -> bool:
    return index > 0 and tokens[index - 1].kind == "PUNCT" and tokens[index - 1].value == "."


def is_script_apply_call(tokens: list[Token], index: int) -> bool:
    if not is_dot_preceded(tokens, index):
        return True
    return (
        index >= 2
        and tokens[index - 2].kind == "IDENT"
        and tokens[index - 2].value in ("this", "project", "settings")
    )


def parse_settings(root: Path) -> tuple[dict[str, int], list[str]]:
    errors: list[str] = []
    modules: dict[str, int] = {}

    if (root / "settings.gradle").exists():
        errors.append("settings.gradle: Groovy Gradle settings are unsupported; use settings.gradle.kts")

    settings_path = root / "settings.gradle.kts"
    if not settings_path.is_file():
        errors.append("settings.gradle.kts: missing Android Gradle settings file")
        return modules, errors

    tokens, lex_errors = tokenize(settings_path.read_text(encoding="utf-8"), "settings.gradle.kts")
    errors.extend(lex_errors)

    i = 0
    while i < len(tokens):
        tok = tokens[i]
        if tok.kind == "IDENT":
            next_is_call = (
                i + 1 < len(tokens)
                and tokens[i + 1].kind == "PUNCT"
                and tokens[i + 1].value == "("
            )
            if tok.value == "includeBuild" and next_is_call:
                errors.append(
                    f"settings.gradle.kts:{tok.line}: includeBuild(...) is outside Android module layering audit"
                )
            elif tok.value == "includeFlat" and next_is_call:
                errors.append(
                    f"settings.gradle.kts:{tok.line}: includeFlat(...) is outside Android module layering audit"
                )
            elif tok.value == "project" and next_is_call:
                errors.append(
                    f"settings.gradle.kts:{tok.line}: project(...) remapping in settings.gradle.kts is unsupported"
                )
            elif tok.value == "projectDir":
                errors.append(
                    f"settings.gradle.kts:{tok.line}: custom projectDir remapping in settings.gradle.kts is unsupported"
                )
            elif tok.value == "apply" and next_is_call and is_script_apply_call(tokens, i):
                errors.append(
                    f"settings.gradle.kts:{tok.line}: apply(...) script plugins in settings.gradle.kts are unsupported"
                )
            elif tok.value == "enableFeaturePreview" and next_is_call:
                args, _ = read_call_args(tokens, i + 1)
                if args is None or len(args) != 1 or len(args[0]) != 1 or args[0][0].kind != "STRING" or args[0][0].interpolated:
                    errors.append(
                        f"settings.gradle.kts:{tok.line}: enableFeaturePreview(...) must use a literal feature name"
                    )
                elif args[0][0].value == "TYPESAFE_PROJECT_ACCESSORS":
                    errors.append(
                        f"settings.gradle.kts:{tok.line}: TYPESAFE_PROJECT_ACCESSORS is unsupported; declare project(\":...\") paths directly"
                    )
            elif tok.value == "include" and next_is_call:
                args, _ = read_call_args(tokens, i + 1)
                if args is None or not args:
                    errors.append(
                        f"settings.gradle.kts:{tok.line}: malformed or empty include(...) declaration"
                    )
                else:
                    for arg in args:
                        if len(arg) != 1 or arg[0].kind != "STRING" or arg[0].interpolated:
                            errors.append(
                                f"settings.gradle.kts:{tok.line}: include(...) arguments must be plain string literals"
                            )
                            continue
                        normalized = normalize_module_path(arg[0].value, require_leading_colon=False)
                        if normalized is None:
                            errors.append(
                                f"settings.gradle.kts:{arg[0].line}: invalid Gradle module path {arg[0].value!r}"
                            )
                            continue
                        if normalized in modules:
                            errors.append(
                                f"settings.gradle.kts:{arg[0].line}: duplicate include(...) for {normalized}"
                            )
                            continue
                        modules[normalized] = arg[0].line
        i += 1

    if not modules and not errors:
        errors.append("settings.gradle.kts: no Android Gradle modules declared")

    return modules, errors


def discover_gradle_files(root: Path) -> tuple[list[Path], list[Path], list[Path]]:
    build_kts: list[Path] = []
    groovy_files: list[Path] = []
    nested_settings: list[Path] = []

    for current, dirs, files in os.walk(root):
        current_path = Path(current)
        skip = ALWAYS_SKIP_DIRS | (ROOT_SKIP_DIRS if current_path == root else frozenset())
        dirs[:] = sorted(
            name for name in dirs if not name.startswith(".") and name not in skip
        )
        for name in sorted(files):
            path = current_path / name
            if name == "build.gradle.kts":
                build_kts.append(path)
            elif name == "build.gradle":
                groovy_files.append(path)
            elif name == "settings.gradle" and current_path != root:
                groovy_files.append(path)
            elif name == "settings.gradle.kts" and current_path != root:
                nested_settings.append(path)

    return build_kts, groovy_files, nested_settings


def extract_project_target(
    args: list[list[Token]] | None, relative_path: str, line: int
) -> tuple[str | None, str | None]:
    if args is None or not args:
        return None, f"{relative_path}:{line}: malformed project(...) call"
    if len(args) > 2:
        return (
            None,
            f"{relative_path}:{line}: project(...) accepts at most path and configuration arguments",
        )

    path_tokens: list[Token] | None = None
    config_tokens: list[Token] | None = None
    seen_named = False
    for index, arg in enumerate(args):
        if (
            len(arg) >= 2
            and arg[0].kind == "IDENT"
            and arg[1].kind == "PUNCT"
            and arg[1].value == "="
        ):
            seen_named = True
            name = arg[0].value
            value = arg[2:]
            if name == "path":
                if path_tokens is not None:
                    return None, f"{relative_path}:{line}: duplicate path argument in project(...)"
                path_tokens = value
            elif name == "configuration":
                if config_tokens is not None:
                    return (
                        None,
                        f"{relative_path}:{line}: duplicate configuration argument in project(...)",
                    )
                config_tokens = value
            else:
                return (
                    None,
                    f"{relative_path}:{line}: unsupported named argument {name!r} in project(...)",
                )
        elif seen_named:
            return (
                None,
                f"{relative_path}:{line}: positional argument after named argument in project(...)",
            )
        elif index == 0:
            path_tokens = arg
        else:
            config_tokens = arg

    if config_tokens is not None and not (
        len(config_tokens) == 1
        and (
            (config_tokens[0].kind == "STRING" and not config_tokens[0].interpolated)
            or (config_tokens[0].kind == "IDENT" and config_tokens[0].value == "null")
        )
    ):
        return (
            None,
            f"{relative_path}:{line}: project(...) configuration argument must be a plain string literal or null",
        )

    if (
        path_tokens is None
        or len(path_tokens) != 1
        or path_tokens[0].kind != "STRING"
        or path_tokens[0].interpolated
    ):
        return (
            None,
            f"{relative_path}:{line}: project(...) must use a plain literal module path like project(\":core:api\")",
        )

    raw = path_tokens[0].value
    normalized = normalize_module_path(raw, require_leading_colon=True)
    if normalized is None:
        return (
            None,
            f"{relative_path}:{path_tokens[0].line}: project(...) must use a canonical absolute module path (got {raw!r})",
        )
    return normalized, None


def scan_build_script(
    path: Path, root: Path, module_path: str | None
) -> tuple[list[Edge], list[str]]:
    relative_path = path.relative_to(root).as_posix()
    tokens, errors = tokenize(path.read_text(encoding="utf-8"), relative_path)
    edges: list[Edge] = []

    i = 0
    while i < len(tokens):
        tok = tokens[i]
        if tok.kind == "IDENT":
            next_is_call = (
                i + 1 < len(tokens)
                and tokens[i + 1].kind == "PUNCT"
                and tokens[i + 1].value == "("
            )
            if tok.value == "apply" and next_is_call and is_script_apply_call(tokens, i):
                errors.append(
                    f"{relative_path}:{tok.line}: apply(...) script plugins are unsupported by module layering check"
                )
            elif (
                tok.value == "projects"
                and (
                    not is_dot_preceded(tokens, i)
                    or (i >= 2 and tokens[i - 2].kind == "IDENT" and tokens[i - 2].value == "this")
                )
                and i + 2 < len(tokens)
                and tokens[i + 1].kind == "PUNCT"
                and tokens[i + 1].value == "."
                and tokens[i + 2].kind == "IDENT"
            ):
                errors.append(
                    f"{relative_path}:{tok.line}: typesafe project accessor projects.{tokens[i + 2].value} is unsupported; use project(\":...\")"
                )
            elif tok.value == "project" and next_is_call:
                args, end = read_call_args(tokens, i + 1)
                if module_path is None:
                    errors.append(
                        f"{relative_path}:{tok.line}: project(...) dependencies must be declared in module build.gradle.kts files, not the root build script"
                    )
                elif (
                    args is not None
                    and end + 1 < len(tokens)
                    and tokens[end + 1].kind == "PUNCT"
                    and tokens[end + 1].value == "{"
                ):
                    errors.append(
                        f"{relative_path}:{tok.line}: cross-project configuration block project(...) {{ ... }} is unsupported; declare dependencies in the target module's build.gradle.kts"
                    )
                else:
                    target, error = extract_project_target(args, relative_path, tok.line)
                    if error is not None:
                        errors.append(error)
                    elif target is not None:
                        edges.append(Edge(module_path, target, relative_path, tok.line))
        i += 1

    return edges, errors


def find_cycles(modules: set[str], edges: list[Edge]) -> list[str]:
    """Detect cycles across all declared project(...) edges via deterministic DFS."""
    adjacency: dict[str, list[Edge]] = {mod: [] for mod in modules}
    for edge in edges:
        if edge.source in modules and edge.target in modules and edge.source != edge.target:
            adjacency[edge.source].append(edge)

    for mod_edges in adjacency.values():
        mod_edges.sort(key=lambda edge: (edge.target, edge.relative_path, edge.line))

    visited: set[str] = set()
    active: dict[str, int] = {}
    path: list[str] = []
    path_edges: list[Edge] = []
    cycle_errors: list[str] = []
    reported_cycles: set[tuple[str, ...]] = set()

    for root_mod in sorted(modules):
        if root_mod in visited:
            continue
        active[root_mod] = 0
        path.append(root_mod)
        stack = [iter(adjacency[root_mod])]
        while stack:
            edge = next(stack[-1], None)
            if edge is None:
                completed = path.pop()
                del active[completed]
                visited.add(completed)
                stack.pop()
                if path_edges:
                    path_edges.pop()
                continue
            target = edge.target
            if target in active:
                cycle = path_edges[active[target] :] + [edge]
                nodes = [step.source for step in cycle]
                # Canonicalize cycle rotation so the same cycle is reported once.
                min_index = min(range(len(nodes)), key=lambda idx: nodes[idx])
                canonical = tuple(nodes[min_index:] + nodes[:min_index])
                if canonical not in reported_cycles:
                    reported_cycles.add(canonical)
                    rotated = cycle[min_index:] + cycle[:min_index]
                    chain = " -> ".join([step.source for step in rotated] + [rotated[0].source])
                    lines = [f"dependency cycle: {chain}"]
                    for step in rotated:
                        lines.append(
                            f"  {step.source} -> {step.target} ({step.relative_path}:{step.line})"
                        )
                    cycle_errors.append("\n".join(lines))
                continue
            if target not in visited:
                active[target] = len(path)
                path.append(target)
                path_edges.append(edge)
                stack.append(iter(adjacency[target]))

    return cycle_errors


def find_core_api_transitive_domain_deps(modules: set[str], edges: list[Edge]) -> list[str]:
    """Detect multi-hop :core:api -> ... -> :core:api-<domain> dependencies via :core:* modules."""
    if CORE_API_MONOLITH_MODULE not in modules:
        return []

    adjacency: dict[str, list[Edge]] = {mod: [] for mod in modules}
    for edge in edges:
        if edge.source in modules and edge.target in modules and edge.source != edge.target:
            adjacency[edge.source].append(edge)

    for mod_edges in adjacency.values():
        mod_edges.sort(key=lambda edge: (edge.target, edge.relative_path, edge.line))

    visited: set[str] = {CORE_API_MONOLITH_MODULE}
    reported_targets: set[str] = set()
    queue: deque[tuple[str, list[Edge]]] = deque([(CORE_API_MONOLITH_MODULE, [])])
    transitive_errors: list[str] = []

    while queue:
        node, path_edges = queue.popleft()
        for edge in adjacency[node]:
            next_path = path_edges + [edge]
            target = edge.target
            if is_core_api_domain_module(target):
                if len(next_path) > 1 and target not in reported_targets:
                    reported_targets.add(target)
                    chain = " -> ".join([step.source for step in next_path] + [target])
                    lines = [
                        f"transitive {CORE_API_MONOLITH_MODULE} dependency on {target} "
                        f"(core api-domain): {chain}; {CORE_API_MONOLITH_MODULE} must not "
                        "depend directly or transitively on :core:api-<domain> modules"
                    ]
                    for step in next_path:
                        lines.append(
                            f"  {step.source} -> {step.target} ({step.relative_path}:{step.line})"
                        )
                    transitive_errors.append("\n".join(lines))
                continue
            if (
                target not in visited
                and target != CORE_API_COMMON_MODULE
                and module_layer(target) == "core"
            ):
                visited.add(target)
                queue.append((target, next_path))

    return transitive_errors


def audit(root: Path) -> tuple[list[str], int, int]:
    modules, errors = parse_settings(root)
    build_kts, groovy_files, nested_settings = discover_gradle_files(root)

    for groovy in groovy_files:
        rel = groovy.relative_to(root).as_posix()
        errors.append(f"{rel}: Groovy Gradle script is unsupported; use Kotlin DSL (.gradle.kts)")

    for nested in nested_settings:
        rel = nested.relative_to(root).as_posix()
        errors.append(f"{rel}: nested Gradle settings file is unsupported")

    expected_build_files: dict[Path, str] = {}
    module_layers: dict[str, str] = {}
    for mod, line in sorted(modules.items()):
        layer = module_layer(mod)
        if layer is None:
            errors.append(
                f"settings.gradle.kts:{line}: unclassified Android Gradle module {mod}; "
                "expected :app, :checks, :core:<name>, or :feature:<name>"
            )
        else:
            module_layers[mod] = layer
        build_path = root.joinpath(*mod.lstrip(":").split(":")) / "build.gradle.kts"
        expected_build_files[build_path] = mod
        if not build_path.is_file():
            rel = build_path.relative_to(root).as_posix()
            errors.append(f"settings.gradle.kts:{line}: included module {mod} is missing {rel}")

    root_build = root / "build.gradle.kts"
    for discovered in build_kts:
        if discovered == root_build or discovered in expected_build_files:
            continue
        rel = discovered.relative_to(root).as_posix()
        errors.append(
            f"{rel}: Gradle build script is not declared via include(...) in settings.gradle.kts"
        )

    all_edges: list[Edge] = []
    if root_build.is_file():
        _, root_errors = scan_build_script(root_build, root, None)
        errors.extend(root_errors)

    for build_path, mod in sorted(expected_build_files.items(), key=lambda item: item[1]):
        if not build_path.is_file():
            continue
        mod_edges, mod_errors = scan_build_script(build_path, root, mod)
        all_edges.extend(mod_edges)
        errors.extend(mod_errors)

    known_modules = set(modules)
    for edge in all_edges:
        if edge.target not in known_modules:
            errors.append(
                f"{edge.relative_path}:{edge.line}: {edge.source} depends on unknown module "
                f"{edge.target} (not declared in settings.gradle.kts)"
            )
            continue
        if edge.source == edge.target:
            errors.append(
                f"{edge.relative_path}:{edge.line}: {edge.source} must not depend on itself"
            )
            continue
        src_layer = module_layers.get(edge.source)
        dst_layer = module_layers.get(edge.target)
        if src_layer is None or dst_layer is None:
            continue
        sublayer_error = core_api_sublayer_violation(edge)
        if sublayer_error is not None:
            errors.append(sublayer_error)
            continue
        allowed = ALLOWED_TARGET_LAYERS[src_layer]
        if dst_layer not in allowed:
            if not allowed:
                detail = f"{src_layer} modules must not declare project dependencies"
            else:
                allowed_list = ", ".join(sorted(allowed))
                detail = f"{src_layer} modules may depend only on: {allowed_list}"
            errors.append(
                f"{edge.relative_path}:{edge.line}: {edge.source} ({src_layer}) must not "
                f"depend on {edge.target} ({dst_layer}); {detail}"
            )

    errors.extend(find_cycles(known_modules, all_edges))
    errors.extend(find_core_api_transitive_domain_deps(known_modules, all_edges))
    return errors, len(modules), len(all_edges)


def violations(root: Path) -> list[str]:
    errors, _, _ = audit(root)
    return errors


if __name__ == "__main__":
    if len(sys.argv) > 2:
        print(f"Usage: {sys.argv[0]} [android-root]", file=sys.stderr)
        sys.exit(2)
    target_root = Path(sys.argv[1]) if len(sys.argv) == 2 else Path(__file__).resolve().parent.parent
    findings, module_count, edge_count = audit(target_root)
    if findings:
        print("\n".join(findings), file=sys.stderr)
        sys.exit(1)
    print(
        f"Android Gradle module layering audited ({module_count} modules, {edge_count} project dependencies)"
    )
