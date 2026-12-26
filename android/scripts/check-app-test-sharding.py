#!/usr/bin/env python3
"""Verify :app Debug JVM test-file sharding isolation, LPT partitioning, and JUnit XML completeness."""

from __future__ import annotations

import argparse
from collections import defaultdict
import math
from pathlib import Path
import re
import sys
from typing import NamedTuple
from xml.parsers import expat


DEFAULT_WEIGHT_DECISECONDS = 15  # 1.5s default for unlisted *Test.kt files
WEIGHT_VALUE_RE = re.compile(r"^[0-9]+(?:\.[0-9])?$")
CHECKED_SHARD_COUNTS = (2, 3, 4, 6, 8)
MODIFIERS = frozenset(
    {
        "public",
        "internal",
        "private",
        "protected",
        "open",
        "abstract",
        "final",
        "sealed",
        "data",
        "enum",
        "annotation",
        "value",
        "inline",
        "noinline",
        "crossinline",
        "suspend",
        "const",
        "override",
        "lateinit",
        "tailrec",
        "operator",
        "infix",
        "external",
        "expect",
        "actual",
        "companion",
        "inner",
        "fun",
    }
)


class Token(NamedTuple):
    kind: str  # IDENT, PUNCT, STRING, CHAR, OTHER
    text: str
    line: int


class TopDecl(NamedTuple):
    kind: str
    name: str
    is_private: bool
    is_abstract: bool
    line: int
    start_tok: int
    end_tok: int


class ParsedFile(NamedTuple):
    path: Path
    relative: str
    pkg: str
    imports: list[tuple[str, str | None]]
    top_decls: list[TopDecl]
    tokens: list[Token]
    body_start_idx: int


def _lex_segment(
    code: str,
    start: int = 0,
    line: int = 1,
    *,
    stop_rbrace: bool = False,
) -> tuple[list[Token], int, int]:
    """Tokenize Kotlin source, skipping comments while preserving template identifiers."""
    tokens: list[Token] = []
    i = start
    length = len(code)
    brace_depth = 0

    while i < length:
        ch = code[i]
        if ch == "\n":
            line += 1
            i += 1
        elif ch.isspace():
            i += 1
        elif code.startswith("//", i):
            nl = code.find("\n", i)
            i = length if nl < 0 else nl
        elif code.startswith("/*", i):
            depth = 1
            i += 2
            while i < length and depth:
                if code.startswith("/*", i):
                    depth += 1
                    i += 2
                elif code.startswith("*/", i):
                    depth -= 1
                    i += 2
                else:
                    if code[i] == "\n":
                        line += 1
                    i += 1
        elif ch == "$" and i + 1 < length and code[i : i + 10].lstrip("$").startswith('"""'):
            dollars = 0
            while i + dollars < length and code[i + dollars] == "$":
                dollars += 1
            if code.startswith('"""', i + dollars):
                i += dollars + 3
                dmark = "$" * dollars
                while i < length:
                    if code.startswith('"""', i):
                        i += 3
                        while i < length and code[i] == '"':
                            i += 1
                        break
                    if code.startswith(dmark + "{", i):
                        sub, i, line = _lex_segment(
                            code, i + dollars + 1, line, stop_rbrace=True
                        )
                        tokens.extend(sub)
                        continue
                    if (
                        code.startswith(dmark, i)
                        and i + dollars < length
                        and (code[i + dollars].isalpha() or code[i + dollars] == "_")
                    ):
                        i += dollars
                        ident_start = i
                        while i < length and (code[i].isalnum() or code[i] == "_"):
                            i += 1
                        tokens.append(Token("IDENT", code[ident_start:i], line))
                        continue
                    if code[i] == "\n":
                        line += 1
                    i += 1
                tokens.append(Token("STRING", '""""""', line))
                continue
            tokens.append(Token("OTHER", ch, line))
            i += 1
        elif code.startswith('"""', i):
            i += 3
            while i < length:
                if code.startswith('"""', i):
                    i += 3
                    while i < length and code[i] == '"':
                        i += 1
                    break
                if code[i] == "$" and i + 1 < length and code[i + 1] == "{":
                    sub, i, line = _lex_segment(code, i + 2, line, stop_rbrace=True)
                    tokens.extend(sub)
                    continue
                if (
                    code[i] == "$"
                    and i + 1 < length
                    and (code[i + 1].isalpha() or code[i + 1] == "_")
                ):
                    i += 1
                    ident_start = i
                    while i < length and (code[i].isalnum() or code[i] == "_"):
                        i += 1
                    tokens.append(Token("IDENT", code[ident_start:i], line))
                    continue
                if code[i] == "\n":
                    line += 1
                i += 1
            tokens.append(Token("STRING", '""""""', line))
        elif ch == '"':
            i += 1
            while i < length and code[i] != '"':
                if code[i] == "\\":
                    i += 2
                elif code[i] == "$" and i + 1 < length and code[i + 1] == "{":
                    sub, i, line = _lex_segment(code, i + 2, line, stop_rbrace=True)
                    tokens.extend(sub)
                elif (
                    code[i] == "$"
                    and i + 1 < length
                    and (code[i + 1].isalpha() or code[i + 1] == "_")
                ):
                    i += 1
                    ident_start = i
                    while i < length and (code[i].isalnum() or code[i] == "_"):
                        i += 1
                    tokens.append(Token("IDENT", code[ident_start:i], line))
                else:
                    if code[i] == "\n":
                        line += 1
                    i += 1
            if i < length:
                i += 1
            tokens.append(Token("STRING", '""', line))
        elif ch == "'":
            i += 1
            while i < length and code[i] != "'":
                if code[i] == "\\":
                    i += 2
                else:
                    i += 1
            if i < length:
                i += 1
            tokens.append(Token("CHAR", "''", line))
        elif ch == "`":
            end = code.find("`", i + 1)
            if end < 0:
                break
            tokens.append(Token("IDENT", code[i + 1 : end], line))
            i = end + 1
        elif ch.isalpha() or ch == "_":
            ident_start = i
            i += 1
            while i < length and (code[i].isalnum() or code[i] == "_"):
                i += 1
            tokens.append(Token("IDENT", code[ident_start:i], line))
        elif ch == "{":
            if stop_rbrace:
                brace_depth += 1
            tokens.append(Token("PUNCT", "{", line))
            i += 1
        elif ch == "}":
            if stop_rbrace:
                if brace_depth == 0:
                    return tokens, i + 1, line
                brace_depth -= 1
            tokens.append(Token("PUNCT", "}", line))
            i += 1
        elif ch in "()[].,:;=@<>?*":
            tokens.append(Token("PUNCT", ch, line))
            i += 1
        else:
            tokens.append(Token("OTHER", ch, line))
            i += 1

    return tokens, i, line


def parse_kotlin_file(path: Path, relative: str) -> ParsedFile:
    raw = path.read_text(encoding="utf-8")
    tokens, _, _ = _lex_segment(raw)

    pkg = ""
    imports: list[tuple[str, str | None]] = []
    i = 0
    n = len(tokens)
    while i < n:
        tok = tokens[i]
        if tok.text == ";":
            i += 1
            continue
        if (
            tok.text == "@"
            and i + 2 < n
            and tokens[i + 1].kind == "IDENT"
            and tokens[i + 1].text == "file"
            and tokens[i + 2].text == ":"
        ):
            i += 3
            if i < n and tokens[i].text == "[":
                bd = 1
                i += 1
                while i < n and bd > 0:
                    if tokens[i].text == "[":
                        bd += 1
                    elif tokens[i].text == "]":
                        bd -= 1
                    i += 1
            else:
                while i < n and (tokens[i].kind == "IDENT" or tokens[i].text == "."):
                    i += 1
                if i < n and tokens[i].text == "(":
                    pd = 1
                    i += 1
                    while i < n and pd > 0:
                        if tokens[i].text == "(":
                            pd += 1
                        elif tokens[i].text == ")":
                            pd -= 1
                        i += 1
            continue
        if tok.kind == "IDENT" and tok.text == "package":
            i += 1
            parts: list[str] = []
            while i < n and tokens[i].kind == "IDENT":
                parts.append(tokens[i].text)
                i += 1
                if i < n and tokens[i].text == ".":
                    i += 1
                else:
                    break
            pkg = ".".join(parts)
            if i < n and tokens[i].text == ";":
                i += 1
            continue
        if tok.kind == "IDENT" and tok.text == "import":
            i += 1
            parts = []
            while i < n and (tokens[i].kind == "IDENT" or tokens[i].text == "*"):
                parts.append(tokens[i].text)
                i += 1
                if i < n and tokens[i].text == ".":
                    i += 1
                else:
                    break
            alias: str | None = None
            if (
                i + 1 < n
                and tokens[i].kind == "IDENT"
                and tokens[i].text == "as"
                and tokens[i + 1].kind == "IDENT"
            ):
                alias = tokens[i + 1].text
                i += 2
            if parts:
                imports.append((".".join(parts), alias))
            if i < n and tokens[i].text == ";":
                i += 1
            continue
        break

    brace = paren = bracket = 0
    body_start_idx = i
    raw_decls: list[tuple[str, str, bool, bool, int, int]] = []
    while i < n:
        tok = tokens[i]
        if brace == 0 and paren == 0 and bracket == 0:
            if tok.kind == "IDENT" and tok.text in (
                "class",
                "interface",
                "object",
                "fun",
                "val",
                "var",
                "typealias",
            ):
                if i >= 2 and tokens[i - 1].text == ":" and tokens[i - 2].text == ":":
                    i += 1
                    continue
                if tok.text == "fun" and i + 1 < n and tokens[i + 1].text == "interface":
                    i += 1
                    continue
                j = i - 1
                mods: set[str] = set()
                decl_start = i
                while j >= body_start_idx:
                    prev = tokens[j]
                    if prev.kind == "IDENT" and prev.text in MODIFIERS:
                        mods.add(prev.text)
                        decl_start = j
                        j -= 1
                    elif prev.text == ")":
                        pd = 1
                        j -= 1
                        while j >= body_start_idx and pd > 0:
                            if tokens[j].text == ")":
                                pd += 1
                            elif tokens[j].text == "(":
                                pd -= 1
                            j -= 1
                        decl_start = j + 1
                    elif prev.text == "]":
                        bd = 1
                        j -= 1
                        while j >= body_start_idx and bd > 0:
                            if tokens[j].text == "]":
                                bd += 1
                            elif tokens[j].text == "[":
                                bd -= 1
                            j -= 1
                        decl_start = j + 1
                    elif prev.kind == "IDENT" or prev.text in ("@", ".", ":"):
                        if prev.text == "@":
                            decl_start = j
                            j -= 1
                        elif j > body_start_idx and tokens[j - 1].text in ("@", ".", ":"):
                            decl_start = j
                            j -= 1
                        else:
                            break
                    else:
                        break
                is_private = "private" in mods
                is_abstract = (
                    "abstract" in mods
                    or "sealed" in mods
                    or "enum" in mods
                    or "annotation" in mods
                )
                m = i + 1
                if m < n and tokens[m].text == "<":
                    ad = 1
                    m += 1
                    while m < n and ad > 0:
                        if tokens[m].text == "<":
                            ad += 1
                        elif tokens[m].text == ">":
                            ad -= 1
                        m += 1
                name: str | None = None
                if tok.text in ("fun", "val", "var"):
                    cur = m
                    last_ident: str | None = None
                    while cur < n:
                        ct = tokens[cur]
                        if ct.kind == "IDENT":
                            if ct.text in ("where", "by", "get", "set"):
                                break
                            last_ident = ct.text
                            cur += 1
                        elif ct.text == "<":
                            ad = 1
                            cur += 1
                            while cur < n and ad > 0:
                                if tokens[cur].text == "<":
                                    ad += 1
                                elif tokens[cur].text == ">":
                                    ad -= 1
                                cur += 1
                        elif ct.text in (".", "?"):
                            cur += 1
                        else:
                            break
                    name = last_ident
                else:
                    if m < n and tokens[m].kind == "IDENT":
                        name = tokens[m].text
                if name:
                    raw_decls.append((tok.text, name, is_private, is_abstract, tok.line, decl_start))
        if tok.text == "{":
            brace += 1
        elif tok.text == "}":
            brace -= 1
        elif tok.text == "(":
            paren += 1
        elif tok.text == ")":
            paren -= 1
        elif tok.text == "[":
            bracket += 1
        elif tok.text == "]":
            bracket -= 1
        i += 1

    top_decls: list[TopDecl] = []
    for idx, (kind, name, is_priv, is_abs, ln, start_tok) in enumerate(raw_decls):
        end_tok = raw_decls[idx + 1][5] if idx + 1 < len(raw_decls) else n
        top_decls.append(TopDecl(kind, name, is_priv, is_abs, ln, start_tok, end_tok))

    return ParsedFile(path, relative, pkg, imports, top_decls, tokens, body_start_idx)


def has_annotation(tokens: list[Token], start: int, end: int, names: frozenset[str]) -> bool:
    for idx in range(start, end - 1):
        if tokens[idx].text == "@" and tokens[idx + 1].kind == "IDENT":
            # Handle optional use-site target or qualified name (e.g. @org.junit.Test)
            cur = idx + 1
            last = tokens[cur].text
            while cur + 2 < end and tokens[cur + 1].text == "." and tokens[cur + 2].kind == "IDENT":
                cur += 2
                last = tokens[cur].text
            if last in names:
                return True
    return False


def parse_weights_file(path: Path) -> tuple[dict[str, int], list[str]]:
    """Parse unit-test-shard-weights.properties into exact deciseconds."""
    errors: list[str] = []
    weights: dict[str, int] = {}
    if not path.is_file():
        return weights, [f"Missing shard weights file: {path}"]

    keys_in_order: list[str] = []
    for line_no, raw_line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        if "=" not in line:
            errors.append(f"{path.name}:{line_no}: expected 'path=seconds' entry, got {line!r}")
            continue
        key, raw_val = line.split("=", 1)
        key = key.strip()
        raw_val = raw_val.strip()
        if not key.endswith("Test.kt") or "\\" in key or key.startswith("/"):
            errors.append(f"{path.name}:{line_no}: invalid *Test.kt relative path {key!r}")
            continue
        if key in weights:
            errors.append(f"{path.name}:{line_no}: duplicate shard weight entry for {key}")
            continue
        if not WEIGHT_VALUE_RE.fullmatch(raw_val):
            errors.append(
                f"{path.name}:{line_no}: weight for {key} must be a positive decimal with at most one fractional digit, got {raw_val!r}"
            )
            continue
        parts = raw_val.split(".")
        decis = int(parts[0]) * 10 + (int(parts[1]) if len(parts) == 2 else 0)
        if decis <= 0:
            errors.append(f"{path.name}:{line_no}: weight for {key} must be > 0, got {raw_val!r}")
            continue
        weights[key] = decis
        keys_in_order.append(key)

    if keys_in_order != sorted(keys_in_order):
        errors.append(f"{path.name}: shard weight entries must be sorted alphabetically by path")

    return weights, errors


def assign_lpt_shards(
    test_rel_paths: list[str],
    weights_decis: dict[str, int],
    shard_count: int,
    default_decis: int = DEFAULT_WEIGHT_DECISECONDS,
) -> tuple[list[list[str]], list[int]]:
    """Deterministic LPT partition matching android/app/build.gradle.kts bit-for-bit."""
    if shard_count <= 0:
        raise ValueError(f"shard_count must be positive, got {shard_count}")
    ordered = sorted(
        test_rel_paths,
        key=lambda p: (-weights_decis.get(p, default_decis), p),
    )
    shards: list[list[str]] = [[] for _ in range(shard_count)]
    loads = [0] * shard_count
    for rel in ordered:
        target = min(range(shard_count), key=lambda idx: (loads[idx], idx))
        shards[target].append(rel)
        loads[target] += weights_decis.get(rel, default_decis)
    return shards, loads


def discover_expected_test_classes(test_dir: Path) -> set[str]:
    """Return all top-level concrete @Test-bearing classes in src/test/kotlin/*Test.kt."""
    expected: set[str] = set()
    for path in sorted(p for p in test_dir.rglob("*Test.kt") if p.is_file()):
        rel = path.relative_to(test_dir).as_posix()
        parsed = parse_kotlin_file(path, rel)
        for decl in parsed.top_decls:
            if decl.kind != "class" or decl.is_private or decl.is_abstract:
                continue
            if has_annotation(parsed.tokens, decl.start_tok, decl.end_tok, frozenset({"Test"})):
                fqcn = f"{parsed.pkg}.{decl.name}" if parsed.pkg else decl.name
                expected.add(fqcn)
    return expected


def check_static(app_dir: Path) -> tuple[list[str], str]:
    """Audit *Test.kt isolation, helper purity, weights validity, and LPT partition completeness."""
    test_dir = app_dir / "src/test/kotlin"
    shared_dir = app_dir / "src/sharedTest/kotlin"
    weights_path = app_dir / "unit-test-shard-weights.properties"

    errors: list[str] = []
    if not test_dir.is_dir():
        return [f"Missing unit test directory: {test_dir}"], ""

    test_files = sorted(p for p in test_dir.rglob("*Test.kt") if p.is_file())
    helper_files = [
        p
        for p in sorted(test_dir.rglob("*.kt"))
        if p.is_file() and not p.name.endswith("Test.kt")
    ]
    shared_files = (
        sorted(p for p in shared_dir.rglob("*.kt") if p.is_file())
        if shared_dir.is_dir()
        else []
    )

    if not test_files:
        return [f"No *Test.kt files found under {test_dir}"], ""

    for shared in shared_files:
        if shared.name.endswith("Test.kt"):
            rel = shared.relative_to(app_dir).as_posix()
            errors.append(f"{rel}: sharedTest files must not end with Test.kt")

    parsed_files: dict[Path, ParsedFile] = {}
    for p in test_files + helper_files:
        parsed_files[p] = parse_kotlin_file(p, p.relative_to(test_dir).as_posix())
    for p in shared_files:
        parsed_files[p] = parse_kotlin_file(p, p.relative_to(shared_dir).as_posix())

    # 1. Verify non-*Test.kt helper/shared files declare no @Test methods and no concrete @RunWith classes
    for helper in helper_files + shared_files:
        pf = parsed_files[helper]
        rel = helper.relative_to(app_dir).as_posix()
        if has_annotation(pf.tokens, pf.body_start_idx, len(pf.tokens), frozenset({"Test"})):
            errors.append(
                f"{rel}: non-*Test.kt support file must not declare @Test "
                "(tests in helper files would execute on every shard)"
            )
        for decl in pf.top_decls:
            if (
                decl.kind == "class"
                and not decl.is_abstract
                and has_annotation(pf.tokens, decl.start_tok, decl.end_tok, frozenset({"RunWith"}))
            ):
                errors.append(
                    f"{rel}:{decl.line}: concrete class '{decl.name}' in non-*Test.kt support file "
                    "must not declare @RunWith"
                )

    # 2. Verify every *Test.kt file declares at least one concrete @Test class
    for tf in test_files:
        pf = parsed_files[tf]
        has_concrete_test = any(
            d.kind == "class"
            and not d.is_private
            and not d.is_abstract
            and has_annotation(pf.tokens, d.start_tok, d.end_tok, frozenset({"Test"}))
            for d in pf.top_decls
        )
        if not has_concrete_test:
            rel = tf.relative_to(app_dir).as_posix()
            errors.append(
                f"{rel}: *Test.kt file declares no concrete top-level @Test class "
                "(rename helper-only files so they do not end with Test.kt)"
            )

    # 3. Verify zero cross-file references into any *Test.kt file's non-private top-level declarations
    non_priv_test_decls: dict[tuple[str, str], list[tuple[Path, str, int]]] = defaultdict(list)
    for tf in test_files:
        pf = parsed_files[tf]
        for decl in pf.top_decls:
            if not decl.is_private:
                non_priv_test_decls[(pf.pkg, decl.name)].append((tf, decl.kind, decl.line))

    for src_path in test_files + helper_files + shared_files:
        src = parsed_files[src_path]
        src_rel = src_path.relative_to(app_dir).as_posix()
        imported_fqns = {fqn for fqn, _ in src.imports}
        wildcard_pkgs = {fqn[:-2] for fqn, _ in src.imports if fqn.endswith(".*")}
        src_decl_names = {d.name for d in src.top_decls}

        body_toks = src.tokens[src.body_start_idx :]
        body_idents = {t.text for t in body_toks if t.kind == "IDENT"}
        bare_idents: set[str] = set()
        qualified_chains: set[str] = set()
        for bi, tok in enumerate(body_toks):
            if tok.kind == "IDENT":
                prev_t = body_toks[bi - 1].text if bi > 0 else ""
                next_t = body_toks[bi + 1].text if bi + 1 < len(body_toks) else ""
                if prev_t != "." and not (
                    prev_t in ("val", "var") or (next_t == "=" and prev_t in ("(", ","))
                ):
                    bare_idents.add(tok.text)
                if prev_t != "." and next_t == ".":
                    parts = [tok.text]
                    ci = bi + 1
                    while (
                        ci + 1 < len(body_toks)
                        and body_toks[ci].text == "."
                        and body_toks[ci + 1].kind == "IDENT"
                    ):
                        parts.append(body_toks[ci + 1].text)
                        qualified_chains.add(".".join(parts))
                        ci += 2

        for (tgt_pkg, name), owners in sorted(non_priv_test_decls.items()):
            fqn = f"{tgt_pkg}.{name}" if tgt_pkg else name
            explicit_imp = (fqn in imported_fqns) or any(
                imp.startswith(fqn + ".") for imp in imported_fqns
            )
            qualified_ref = bool(tgt_pkg) and fqn in qualified_chains
            in_scope = (src.pkg == tgt_pkg) or (tgt_pkg in wildcard_pkgs)
            for tgt_path, kind, decl_line in owners:
                if tgt_path == src_path:
                    continue
                referenced = False
                if explicit_imp or qualified_ref:
                    referenced = True
                elif in_scope and name not in src_decl_names:
                    if kind in ("fun", "val", "var"):
                        referenced = name in body_idents
                    else:
                        referenced = name in bare_idents
                if referenced:
                    tgt_rel = tgt_path.relative_to(app_dir).as_posix()
                    errors.append(
                        f"{src_rel}: references {kind} '{name}' declared in {tgt_rel}:{decl_line}; "
                        "extract shared helpers/fixtures into a non-*Test.kt support file"
                    )

    # 4. Validate shard weights file and LPT partition completeness across shard counts
    test_rel_paths = [p.relative_to(test_dir).as_posix() for p in test_files]
    test_rel_set = set(test_rel_paths)
    weights, weight_errors = parse_weights_file(weights_path)
    errors.extend(weight_errors)

    for key in sorted(weights):
        if key not in test_rel_set:
            errors.append(
                f"{weights_path.name}: weighted file '{key}' does not exist under "
                "android/app/src/test/kotlin/ (remove or rename stale weight entry)"
            )

    skew_notes: list[str] = []
    if not weight_errors and all(k in test_rel_set for k in weights):
        for sc in CHECKED_SHARD_COUNTS:
            if sc > len(test_rel_paths):
                continue
            shards, loads = assign_lpt_shards(test_rel_paths, weights, sc)
            flat = [p for shard in shards for p in shard]
            if len(flat) != len(test_rel_paths) or set(flat) != test_rel_set:
                errors.append(f"LPT partition for shardCount={sc} did not cover 100% of *Test.kt")
            empty = [idx for idx, shard in enumerate(shards) if not shard]
            if empty:
                errors.append(f"LPT partition for shardCount={sc} produced empty shards: {empty}")
            else:
                skew = max(loads) / min(loads)
                skew_notes.append(f"{sc}s={skew:.2f}x")

    summary = (
        f"App unit test sharding audited ({len(test_files)} *Test.kt files, "
        f"{len(helper_files) + len(shared_files)} support files, "
        f"{len(weights)} weighted files; LPT est skew: {', '.join(skew_notes)})"
    )
    return errors, summary


def _parse_case_time(attributes: dict[str, str], identity: tuple[str, str], directory: Path) -> float:
    raw = attributes.get("time")
    if raw is None:
        raise ValueError(f"JVM case {identity} is missing a time attribute in {directory}")
    try:
        duration = float(raw)
    except ValueError as exc:
        raise ValueError(f"JVM case {identity} has non-numeric time {raw!r} in {directory}") from exc
    if not math.isfinite(duration) or duration < 0:
        raise ValueError(f"JVM case {identity} has invalid time {raw!r} in {directory}")
    return duration


def _read_shard_junit(directory: Path) -> tuple[dict[str, float], dict[str, int], int]:
    if not directory.is_dir():
        raise ValueError(f"Missing JVM shard results directory: {directory}")
    reports = sorted(directory.glob("TEST-*.xml"))
    if not reports:
        raise ValueError(f"No TEST-*.xml reports found in {directory}")

    class_times: dict[str, float] = defaultdict(float)
    class_cases: dict[str, int] = defaultdict(int)
    seen_cases: set[tuple[str, str]] = set()

    def reject_declaration(*_: object) -> None:
        raise ValueError(f"JVM JUnit reports in {directory} must not contain DTDs or entities")

    for report in reports:

        def start_element(name: str, attributes: dict[str, str]) -> None:
            if name == "testcase":
                cls = attributes.get("classname")
                case_name = attributes.get("name")
                if not cls or not case_name:
                    raise ValueError(
                        f"JVM testcase in {report.name} ({directory}) is missing classname or name"
                    )
                identity = (cls, case_name)
                if identity in seen_cases:
                    raise ValueError(f"Duplicate JVM test case {identity} in {directory}")
                seen_cases.add(identity)
                top_cls = cls.split("$", 1)[0]
                class_times[top_cls] += _parse_case_time(attributes, identity, directory)
                class_cases[top_cls] += 1
            elif name in {"failure", "error", "skipped"}:
                raise ValueError(f"JVM results in {report.name} contain a {name}")
            elif name in {"testsuites", "testsuite"}:
                for key in ("failures", "errors", "skipped"):
                    if int(attributes.get(key, "0")) != 0:
                        raise ValueError(
                            f"JVM suite {report.name} reports non-zero {key}={attributes[key]}"
                        )

        parser = expat.ParserCreate()
        parser.StartElementHandler = start_element
        parser.StartDoctypeDeclHandler = reject_declaration
        parser.EntityDeclHandler = reject_declaration
        parser.ExternalEntityRefHandler = reject_declaration
        try:
            with report.open("rb") as stream:
                parser.ParseFile(stream)
        except expat.ExpatError as exc:
            raise ValueError(
                f"Malformed JVM JUnit report {report.name} in {directory}: {exc}"
            ) from exc

    total_cases = sum(class_cases.values())
    if total_cases == 0:
        raise ValueError(f"No JVM test cases executed in {directory}")
    return dict(class_times), dict(class_cases), total_cases


def verify_junit_shards(app_dir: Path, shard_dirs: list[Path]) -> tuple[list[str], str]:
    """Verify all expected :app top-level JUnit classes executed across shards with no gaps/dups."""
    if not shard_dirs:
        return ["At least one JVM shard results directory is required"], ""
    test_dir = app_dir / "src/test/kotlin"
    if not test_dir.is_dir():
        return [f"Missing unit test directory: {test_dir}"], ""

    expected_classes = discover_expected_test_classes(test_dir)
    if not expected_classes:
        return [f"No concrete top-level @Test classes discovered under {test_dir}"], ""

    errors: list[str] = []
    class_to_shard: dict[str, int] = {}
    shard_times: list[float] = []
    shard_case_counts: list[int] = []
    total_cases = 0

    for idx, directory in enumerate(shard_dirs):
        try:
            cls_times, _, cases = _read_shard_junit(directory)
        except ValueError as exc:
            errors.append(str(exc))
            continue
        shard_times.append(sum(cls_times.values()))
        shard_case_counts.append(cases)
        total_cases += cases
        for cls in sorted(cls_times):
            prev = class_to_shard.get(cls)
            if prev is not None:
                errors.append(
                    f"Duplicate JVM test class across shards: {cls} ran in shard {prev} and shard {idx}"
                )
            else:
                class_to_shard[cls] = idx

    if errors:
        return errors, ""

    executed_classes = set(class_to_shard)
    missing = sorted(expected_classes - executed_classes)
    unexpected = sorted(executed_classes - expected_classes)
    if missing:
        errors.append(
            f"Missing {len(missing)} expected :app JVM test class(es) across shards: "
            + ", ".join(missing[:20])
            + (" ..." if len(missing) > 20 else "")
        )
    if unexpected:
        errors.append(
            f"Unexpected {len(unexpected)} :app JVM test class(es) not discovered in *Test.kt: "
            + ", ".join(unexpected[:20])
            + (" ..." if len(unexpected) > 20 else "")
        )
    if errors:
        return errors, ""

    min_time = min(shard_times)
    max_time = max(shard_times)
    skew = (max_time / min_time) if min_time > 0 else float("inf")
    per_shard = ", ".join(
        f"s{idx}={t:.1f}s({c})" for idx, (t, c) in enumerate(zip(shard_times, shard_case_counts))
    )
    summary = (
        f"All {len(executed_classes)} :app JVM test classes ({total_cases} cases, "
        f"{sum(shard_times):.1f}s total, skew {skew:.2f}x) passed across {len(shard_dirs)} shards: "
        f"{per_shard}"
    )
    return [], summary


def main(argv: list[str] | None = None) -> int:
    default_app_dir = Path(__file__).resolve().parents[1] / "app"
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--app-dir",
        type=Path,
        default=default_app_dir,
        help="Path to android/app directory (defaults to repo android/app)",
    )
    parser.add_argument(
        "--verify-junit",
        nargs="+",
        type=Path,
        metavar="SHARD_DIR",
        help="Verify cross-shard JUnit XML coverage across the given shard result directories",
    )
    args = parser.parse_args(argv)

    if args.verify_junit is not None:
        errors, summary = verify_junit_shards(args.app_dir, args.verify_junit)
    else:
        errors, summary = check_static(args.app_dir)

    if errors:
        for err in errors:
            print(err, file=sys.stderr)
        return 1
    print(summary)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
