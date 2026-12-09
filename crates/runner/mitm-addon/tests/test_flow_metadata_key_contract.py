"""Tests for the shared flow metadata key registry contract."""

from __future__ import annotations

import inspect
import itertools
import os
import shutil
import subprocess
import sys
from functools import cache
from importlib.machinery import SourceFileLoader
from pathlib import Path
from types import CodeType, ModuleType, SimpleNamespace
from typing import Any

import flow_metadata_key_linter
import pytest

import flow_metadata_keys as metadata_keys

_ADDON_ROOT = Path(__file__).resolve().parents[1]
_FIXTURE_ROOT = _ADDON_ROOT / "tests" / "fixtures" / "flow_metadata_key_linter"
_CHECK_SCRIPT = _ADDON_ROOT / "scripts" / "check-flow-metadata-keys.py"
_CLI_TIMEOUT_SECONDS = 30
_COMPLEX_STAR_ARGS_TIMEOUT_SECONDS = 2
_COMPLEX_STAR_ARGS_BRANCH_COUNT = 24
_NESTED_FINALLY_TIMEOUT_SECONDS = 2
_NESTED_FINALLY_DEPTH = 24


@cache
def _runtime_fixture_code(path: str) -> CodeType:
    return compile(Path(path).read_bytes(), path, "exec", dont_inherit=True)


class _RuntimeFixtureLoader(SourceFileLoader):
    def get_code(self, fullname: str) -> CodeType:
        return _runtime_fixture_code(self.path)


def _runtime_fixture_namespace(
    name: str, *, init_globals: dict[str, object] | None = None
) -> dict[str, Any]:
    # Cache only immutable code; each oracle keeps its own functions and globals.
    module = ModuleType("<run_path>")
    namespace = vars(module)
    namespace.update(init_globals or {})
    path = str(_FIXTURE_ROOT / name)
    namespace.update(
        __name__="<run_path>",
        __file__=path,
        __doc__=None,
        __loader__=None,
        __package__="",
        __spec__=None,
    )
    _RuntimeFixtureLoader(module.__name__, path).exec_module(module)
    return namespace


def _fixture_text(*names: str) -> str:
    return "".join((_FIXTURE_ROOT / name).read_text(encoding="utf-8") for name in names)


def _expected_lines(name: str) -> list[str]:
    return (_FIXTURE_ROOT / name).read_text(encoding="utf-8").splitlines()


def _write_python_source(path: Path, *fixture_names: str) -> None:
    path.write_text(_fixture_text(*fixture_names), encoding="utf-8")


def _normalized_violations(source_path: Path, violations: list[str]) -> list[str]:
    return [violation.replace(str(source_path), source_path.name) for violation in violations]


def _run_check_script(
    check_script: Path,
    addon_root: Path,
    executable_dir: Path,
    timeout_seconds: int = _CLI_TIMEOUT_SECONDS,
) -> subprocess.CompletedProcess[str]:
    python3 = executable_dir / "python3"
    python3.symlink_to(Path(sys.executable).resolve())
    env = {
        **os.environ,
        "LC_ALL": "C",
        "PATH": f"{executable_dir}{os.pathsep}{os.environ.get('PATH', '')}",
        # Each test runs its fresh copy of the checker once.
        "PYTHONDONTWRITEBYTECODE": "1",
        "PYTHONCOERCECLOCALE": "0",
        "PYTHONUTF8": "0",
    }

    # Trusted workspace tooling with constant argv; no user-controlled shell input.
    return subprocess.run(  # noqa: S603
        [str(check_script)],
        cwd=addon_root,
        env=env,
        text=True,
        capture_output=True,
        check=False,
        timeout=timeout_seconds,
    )


def _copy_linter_scripts(addon_root: Path) -> Path:
    scripts_root = addon_root / "scripts"
    scripts_root.mkdir(parents=True)
    check_script = scripts_root / _CHECK_SCRIPT.name
    shutil.copy2(_CHECK_SCRIPT, check_script)
    shutil.copy2(
        _ADDON_ROOT / "scripts" / "flow_metadata_key_linter.py",
        scripts_root / "flow_metadata_key_linter.py",
    )
    shutil.copytree(
        _ADDON_ROOT / "scripts" / "flow_metadata_linter",
        scripts_root / "flow_metadata_linter",
        ignore=shutil.ignore_patterns("__pycache__"),
    )
    return check_script


def test_registered_flow_metadata_keys_are_unique():
    assert flow_metadata_key_linter.duplicate_registered_metadata_keys() == {}


@pytest.mark.shard_cost(2)
def test_registered_flow_metadata_keys_use_registry_constants():
    assert flow_metadata_key_linter.repository_metadata_key_violations() == []


@pytest.mark.parametrize(
    "statement",
    [
        'flow.metadata["sandbox_run_id"] = "run-1"',
        'flow.metadata["sandbox_" + "run_id"] = "run-1"',
        '''flow.metadata[f"{'sandbox_'}{'run_id'}"] = "run-1"''',
        'flow.metadata.update(sandbox_run_id="run-1")',
    ],
    ids=["literal", "concatenated", "formatted", "keyword"],
)
def test_metadata_key_scan_observes_new_registered_key_expressions(tmp_path, statement):
    source_path = tmp_path / "changing.py"
    source_path.write_text('flow.metadata[metadata_keys.SANDBOX_RUN_ID] = "run-1"\n')
    assert flow_metadata_key_linter.metadata_key_violations(source_path) == []
    source_path.write_text(statement + "\n")
    assert _normalized_violations(
        source_path, flow_metadata_key_linter.metadata_key_violations(source_path)
    ) == ["changing.py:1: use metadata_keys.SANDBOX_RUN_ID for flow.metadata access"]


def test_metadata_key_scan_observes_normalized_attribute_names(tmp_path):
    source_path = tmp_path / "normalized.py"
    source_path.write_text(
        'flow.\uff4d\uff45\uff54\uff41\uff44\uff41\uff54\uff41["sandbox_run_id"] = "run-1"\n',
        encoding="utf-8",
    )
    assert _normalized_violations(
        source_path, flow_metadata_key_linter.metadata_key_violations(source_path)
    ) == ["normalized.py:1: use metadata_keys.SANDBOX_RUN_ID for flow.metadata access"]


def test_metadata_key_scan_still_rejects_invalid_source_without_registered_keys(tmp_path):
    source_path = tmp_path / "invalid.py"
    source_path.write_text("def invalid(:\n")
    with pytest.raises(SyntaxError):
        flow_metadata_key_linter.metadata_key_violations(source_path)


def test_check_flow_metadata_keys_cli_passes_clean_addon(tmp_path):
    addon_root = tmp_path / "mitm-addon"
    check_script = _copy_linter_scripts(addon_root)
    src_root = addon_root / "src"
    src_root.mkdir()
    (src_root / "flow_metadata_keys.py").write_text(
        'SANDBOX_RUN_ID = "sandbox_run_id"\n', encoding="utf-8"
    )
    (src_root / "clean.py").write_text(
        'flow.metadata[metadata_keys.SANDBOX_RUN_ID] = "run-1"\n', encoding="utf-8"
    )

    result = _run_check_script(check_script, addon_root, tmp_path)

    assert result.returncode == 0
    assert result.stdout == ""
    assert result.stderr == ""


@pytest.mark.parametrize(
    ("alias_value", "expression", "has_violation"),
    [
        ("flow.metadata", "[(meta := {}) for _ in rows]", True),
        ("flow.metadata", "[(meta := {}) for _ in [1] if condition]", True),
        ("flow.metadata", "((meta := {}) for _ in [1])", True),
        ("flow.metadata", "[(meta := {}) for _ in [1]]", False),
        ("flow.metadata", "[(meta := flow.metadata) for _ in [1] if (meta := {})]", False),
        ("{}", "[(meta := {}) for _ in rows]", False),
        ("{}", "list((meta := flow.metadata) for _ in [1])", True),
        ("{}", "{**(meta := flow.metadata) for _ in [1]}", True),
        ("flow.metadata", "{**(meta := {}) for _ in [1]}", False),
    ],
)
def test_check_flow_metadata_keys_cli_tracks_optional_comprehension_rebindings(
    tmp_path, alias_value, expression, has_violation
):
    addon_root = tmp_path / "mitm-addon"
    check_script = _copy_linter_scripts(addon_root)
    src_root = addon_root / "src"
    src_root.mkdir()
    (src_root / "flow_metadata_keys.py").write_text(
        'SANDBOX_RUN_ID = "sandbox_run_id"\n', encoding="utf-8"
    )
    (src_root / "optional_comprehension.py").write_text(
        "def exercise(flow, rows, condition):\n"
        f"    meta = {alias_value}\n"
        f"    {expression}\n"
        '    meta["sandbox_run_id"] = "run-1"\n',
        encoding="utf-8",
    )

    result = _run_check_script(check_script, addon_root, tmp_path)

    assert result.returncode == (1 if has_violation else 0)
    assert result.stdout == (
        "src/optional_comprehension.py:4: use metadata_keys.SANDBOX_RUN_ID "
        "for flow.metadata access\n"
        if has_violation
        else ""
    )
    assert result.stderr == ""


def test_check_flow_metadata_keys_cli_reports_configured_registry_path(tmp_path):
    addon_root = tmp_path / "mitm-addon"
    check_script = _copy_linter_scripts(addon_root)

    paths_file = addon_root / "scripts" / "flow_metadata_linter" / "paths.py"
    paths_file.write_text(
        paths_file.read_text(encoding="utf-8").replace(
            '"flow_metadata_keys.py"', '"renamed_flow_metadata_keys.py"'
        ),
        encoding="utf-8",
    )
    src_root = addon_root / "src"
    src_root.mkdir()
    (src_root / "renamed_flow_metadata_keys.py").write_text(
        'FIRST = "duplicate"\nSECOND = "duplicate"\n', encoding="utf-8"
    )

    result = _run_check_script(check_script, addon_root, tmp_path)

    assert result.returncode == 1
    assert result.stdout == (
        "src/renamed_flow_metadata_keys.py: duplicate metadata key 'duplicate': FIRST, SECOND\n"
    )
    assert result.stderr == ""


@pytest.mark.parametrize(
    ("wrapper", "expected_keys"),
    [
        ("{}", [(3, "FIREWALL_NAME"), (3, "FIREWALL_ACTION"), (2, "SANDBOX_RUN_ID")]),
        (
            "tuple(iter(list({})))",
            [(3, "FIREWALL_NAME"), (3, "FIREWALL_ACTION"), (2, "SANDBOX_RUN_ID")],
        ),
        ("reversed({})", []),
        ("reversed([*{}, 'sandbox_run_id'])", [(26, "SANDBOX_RUN_ID")]),
        ("sorted({})", []),
        (
            "sorted({}, reverse=True)",
            [(2, "SANDBOX_RUN_ID"), (3, "FIREWALL_NAME"), (3, "FIREWALL_ACTION")],
        ),
        ("set({})", [(2, "SANDBOX_RUN_ID"), (3, "FIREWALL_NAME"), (3, "FIREWALL_ACTION")]),
        ("frozenset({})", [(2, "SANDBOX_RUN_ID"), (3, "FIREWALL_NAME"), (3, "FIREWALL_ACTION")]),
    ],
)
def test_check_flow_metadata_keys_cli_bounds_conditional_starred_arguments(
    tmp_path, wrapper, expected_keys
):
    addon_root = tmp_path / "mitm-addon"
    check_script = _copy_linter_scripts(addon_root)
    src_root = addon_root / "src"
    src_root.mkdir()
    (src_root / "flow_metadata_keys.py").write_text(
        'SANDBOX_RUN_ID = "sandbox_run_id"\n'
        'FIREWALL_NAME = "firewall_name"\n'
        'FIREWALL_ACTION = "firewall_action"\n',
        encoding="utf-8",
    )
    tests_root = addon_root / "tests"
    tests_root.mkdir()
    starred_elements = [
        '    *([] if c0 else ["sandbox_run_id"]),',
        '    *(["firewall_name"] if c1 else ["firewall_action"]),',
        *[
            f'    *(["external-{index}-left"] if c{index} else ["external-{index}-right"]),'
            for index in range(2, _COMPLEX_STAR_ARGS_BRANCH_COUNT)
        ],
    ]
    iterable_source = wrapper.format("[\n" + "\n".join(starred_elements) + "\n]")
    (tests_root / "complex_star_args.py").write_text(
        f"flow.metadata.get(*{iterable_source})\n",
        encoding="utf-8",
    )

    result = _run_check_script(
        check_script,
        addon_root,
        tmp_path,
        timeout_seconds=_COMPLEX_STAR_ARGS_TIMEOUT_SECONDS,
    )

    assert result.returncode == (1 if expected_keys else 0)
    assert result.stdout == "".join(
        f"tests/complex_star_args.py:{line}: use metadata_keys.{key} for flow.metadata access\n"
        for line, key in expected_keys
    )
    assert result.stderr == ""


def test_registered_flow_metadata_guard_flags_direct_literals(tmp_path):
    source_path = tmp_path / "violations.py"
    fixture_names = [
        "violations.base.py.txt",
        "violations.py311.py.txt",
        "violations.py312.py.txt",
    ]
    _write_python_source(source_path, *fixture_names)

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert _normalized_violations(source_path, violations) == _expected_lines(
        "violations.expected.py312.txt"
    )


@pytest.mark.parametrize("loop_exit", [None, "break", "continue"])
def test_check_flow_metadata_keys_cli_bounds_same_alias_nested_finally(tmp_path, loop_exit):
    addon_root = tmp_path / "mitm-addon"
    check_script = _copy_linter_scripts(addon_root)
    src_root = addon_root / "src"
    src_root.mkdir()
    (src_root / "flow_metadata_keys.py").write_text(
        'SANDBOX_RUN_ID = "sandbox_run_id"\n', encoding="utf-8"
    )
    lines = ["def exercise(flow, rows, condition):"]
    starting_indent = 1
    if loop_exit is not None:
        lines.append("    for _ in rows:")
        starting_indent += 1
    for level in range(_NESTED_FINALLY_DEPTH):
        indent = "    " * (starting_indent + level)
        lines.extend(
            [
                f"{indent}try:",
                f"{indent}    metadata = flow.metadata",
                f"{indent}    may_raise()",
            ]
        )
        if loop_exit is not None and level == 0:
            lines.extend([f"{indent}    if condition:", f"{indent}        {loop_exit}"])
        lines.extend([f"{indent}    metadata = {{}}", f"{indent}finally:"])
    indent = "    " * (starting_indent + _NESTED_FINALLY_DEPTH)
    lines.append(f'{indent}metadata["sandbox_run_id"] = "run-1"')
    (src_root / "nested_finally.py").write_text("\n".join(lines) + "\n", encoding="utf-8")

    result = _run_check_script(
        check_script, addon_root, tmp_path, timeout_seconds=_NESTED_FINALLY_TIMEOUT_SECONDS
    )

    assert result.returncode == 1
    assert result.stdout == (
        f"src/nested_finally.py:{len(lines)}: "
        "use metadata_keys.SANDBOX_RUN_ID for flow.metadata access\n"
    )
    assert result.stderr == ""


def test_registered_flow_metadata_guard_preserves_nested_finally_transfers(tmp_path):
    source_path = tmp_path / "nested_finally_flow.py"
    _write_python_source(source_path, "nested_finally_flow.base.py.txt")

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert _normalized_violations(source_path, violations) == _expected_lines(
        "nested_finally_flow.expected.txt"
    )


def test_registered_flow_metadata_guard_flags_annotated_direct_metadata_assignment(
    tmp_path,
):
    source_path = tmp_path / "annotated_direct_metadata_assignment.py"
    _write_python_source(source_path, "annotated_direct_metadata_assignment.base.py.txt")

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert _normalized_violations(source_path, violations) == _expected_lines(
        "annotated_direct_metadata_assignment.expected.txt"
    )


def test_registered_flow_metadata_guard_tracks_keyword_only_default_aliases(tmp_path):
    source_path = tmp_path / "keyword_only_default_aliases.py"
    _write_python_source(source_path, "keyword_only_default_aliases.base.py.txt")

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert _normalized_violations(source_path, violations) == _expected_lines(
        "keyword_only_default_aliases.expected.txt"
    )


def test_registered_flow_metadata_guard_flags_annotation_only_subscript_targets(tmp_path):
    source_path = tmp_path / "annotation_only_subscript_targets.py"
    _write_python_source(source_path, "annotation_only_subscript_targets.base.py.txt")

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert _normalized_violations(source_path, violations) == _expected_lines(
        "annotation_only_subscript_targets.expected.txt"
    )


def test_registered_flow_metadata_guard_flags_match_or_pattern_keys(tmp_path):
    source_path = tmp_path / "match_or_pattern_keys.py"
    _write_python_source(source_path, "match_or_pattern_keys.base.py.txt")

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert _normalized_violations(source_path, violations) == _expected_lines(
        "match_or_pattern_keys.expected.txt"
    )


def test_registered_flow_metadata_guard_flags_direct_unbound_mapping_calls(tmp_path):
    source_path = tmp_path / "unbound_calls.py"
    _write_python_source(source_path, "unbound_calls.base.py.txt")

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert _normalized_violations(source_path, violations) == _expected_lines(
        "unbound_calls.expected.txt"
    )


def test_metadata_key_scan_handles_deeply_nested_unbound_mapping_copies(tmp_path):
    source_path = tmp_path / "nested_copies.py"
    # This nesting parses under the pinned interpreter and exercises projection depth.
    depth = 197
    mapping = "dict.copy(" * depth + "{'sandbox_run_id': 'run-1'}" + ")" * depth
    source_path.write_text(f"flow.metadata.get(*{mapping})\n", encoding="utf-8")

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert _normalized_violations(source_path, violations) == [
        "nested_copies.py:1: use metadata_keys.SANDBOX_RUN_ID for flow.metadata access"
    ]


def test_registered_flow_metadata_guard_flags_literals_after_dynamic_star_args(tmp_path):
    source_path = tmp_path / "dynamic_star_args.py"
    _write_python_source(source_path, "dynamic_star_args.base.py.txt")

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert _normalized_violations(source_path, violations) == _expected_lines(
        "dynamic_star_args.expected.txt"
    )


def test_registered_flow_metadata_guard_ignores_literals_after_fixed_starred_prefix(tmp_path):
    source_path = tmp_path / "fixed_first_starred_tail.py"
    _write_python_source(source_path, "fixed_first_starred_tail.base.py.txt")

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert violations == []


def test_registered_flow_metadata_guard_flags_static_starred_mapping_keys(tmp_path):
    source_path = tmp_path / "static_starred_mapping_keys.py"
    _write_python_source(source_path, "static_starred_mapping_keys.base.py.txt")

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert _normalized_violations(source_path, violations) == _expected_lines(
        "static_starred_mapping_keys.expected.txt"
    )


def test_registered_flow_metadata_guard_preserves_wrapped_iterable_first_arguments(tmp_path):
    source_path = tmp_path / "wrapped_iterable_first_arguments.py"
    _write_python_source(source_path, "wrapped_iterable_first_arguments.base.py.txt")

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert _normalized_violations(source_path, violations) == _expected_lines(
        "wrapped_iterable_first_arguments.expected.txt"
    )


@pytest.mark.parametrize("wrapper", ["reversed", "sorted", "set", "frozenset"])
@pytest.mark.parametrize("method", ["get", "pop", "setdefault"])
@pytest.mark.parametrize(
    ("key", "reports_key"),
    [('"sandbox_run_id"', True), ("metadata_keys.SANDBOX_RUN_ID", False)],
)
def test_registered_flow_metadata_guard_projects_reordered_singleton_keys(
    tmp_path, wrapper, method, key, reports_key
):
    source_path = tmp_path / "singleton.py"
    source_path.write_text(f"flow.metadata.{method}(*{wrapper}([{key}]))\n", encoding="utf-8")

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert _normalized_violations(source_path, violations) == (
        ["singleton.py:1: use metadata_keys.SANDBOX_RUN_ID for flow.metadata access"]
        if reports_key
        else []
    )


def test_registered_flow_metadata_guard_preserves_reordered_first_arguments(tmp_path):
    source_path = tmp_path / "reordered_iterable_first_arguments.py"
    _write_python_source(source_path, "reordered_iterable_first_arguments.base.py.txt")

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert _normalized_violations(source_path, violations) == _expected_lines(
        "reordered_iterable_first_arguments.expected.txt"
    )


@pytest.mark.parametrize(
    ("case", "expected"),
    [
        ("reversed_key", "registered"),
        ("reversed_default", "external"),
        ("nested_reversal", "external"),
        ("reversed_sorted_key", "registered"),
        ("sorted_key", "registered"),
        ("sorted_default", "external"),
        ("sorted_reverse_key", "registered"),
        ("sorted_reverse_default", "external"),
        ("reversed_mapping_default", "external"),
    ],
)
def test_reordered_first_argument_fixture_matches_runtime_key(case, expected):
    namespace = _runtime_fixture_namespace("reordered_iterable_first_arguments.base.py.txt")
    flow = SimpleNamespace(
        metadata={
            "sandbox_run_id": "registered",
            "external_key": "external",
            "z_external_key": "external",
        }
    )

    assert namespace[case](flow) == expected


def test_registered_flow_metadata_guard_flags_composed_iterables(tmp_path):
    source_path = tmp_path / "composed_iterables.py"
    _write_python_source(source_path, "composed_iterables.base.py.txt")

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert _normalized_violations(source_path, violations) == _expected_lines(
        "composed_iterables.expected.txt"
    )


@pytest.mark.parametrize(
    "wrapper", ["frozenset", "iter", "list", "reversed", "set", "sorted", "tuple"]
)
@pytest.mark.parametrize(
    ("constructor_input", "reports_key"),
    [
        ('[(("sandbox_run_id", "run-1"), None)]', True),
        ('{(("sandbox_run_id", "run-1"), None): 0}', True),
        ('{("xy", "sandbox_run_id"): None}', False),
    ],
)
def test_registered_flow_metadata_guard_distinguishes_wrapped_mapping_entries(
    tmp_path, wrapper, constructor_input, reports_key
):
    source_path = tmp_path / "wrapped_mapping.py"
    source_path.write_text(
        f"flow.metadata.update(list(dict({wrapper}({constructor_input}))))\n",
        encoding="utf-8",
    )

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert _normalized_violations(source_path, violations) == (
        ["wrapped_mapping.py:1: use metadata_keys.SANDBOX_RUN_ID for flow.metadata access"]
        if reports_key
        else []
    )


@pytest.mark.parametrize("has_violations", [True, False])
def test_check_flow_metadata_keys_cli_projects_nested_mapping_constructor_keys(
    tmp_path, has_violations
):
    addon_root = tmp_path / "mitm-addon"
    check_script = _copy_linter_scripts(addon_root)
    src_root = addon_root / "src"
    src_root.mkdir()
    (src_root / "flow_metadata_keys.py").write_text(
        'SANDBOX_RUN_ID = "sandbox_run_id"\n', encoding="utf-8"
    )
    fixture_names = ["nested_mapping_constructors.allowed.py.txt"]
    if has_violations:
        fixture_names.insert(0, "nested_mapping_constructors.base.py.txt")
    _write_python_source(src_root / "nested_mapping_constructors.py", *fixture_names)

    result = _run_check_script(check_script, addon_root, tmp_path)

    expected = _expected_lines("nested_mapping_constructors.expected.txt")
    assert result.returncode == (1 if has_violations else 0)
    assert result.stdout == (
        "".join(f"src/{line}\n" for line in expected) if has_violations else ""
    )
    assert result.stderr == ""


@pytest.mark.parametrize(
    "case",
    [
        "nested_dict",
        "wrapped_entries",
        "fromkeys",
        "mapping_copy",
        "deep_dict",
        "copied_fromkeys",
        "iterated_mapping_entries",
        "keys_view_entries",
        "starred_constructor",
        "conditional_constructor",
        "unpacked_mapping",
        "named_constructor",
        "boolean_constructor",
        "conditional_starred_constructor",
        "direct_mapping_control",
        "direct_entries_control",
    ],
)
def test_nested_mapping_constructor_fixture_matches_runtime_metadata(case):
    # Execute only explicitly selected, checked-in bounded functions as a diagnostic oracle.
    namespace = _runtime_fixture_namespace("nested_mapping_constructors.base.py.txt")
    flow = SimpleNamespace(metadata={})

    namespace[case](flow)

    assert flow.metadata == {"sandbox_run_id": "run-1"}


@pytest.mark.parametrize(
    ("case", "expected"),
    [
        ("canonical_constant", {"sandbox_run_id": "run-1"}),
        ("tuple_mapping", {("sandbox_run_id", "run-1"): None}),
        ("value_only", {"external": "sandbox_run_id"}),
        ("iterated_mapping_value_only", {"x": "y"}),
        ("entry_string_key", {"x": "y"}),
        ("fromkeys_value_only", {"external": "sandbox_run_id"}),
        ("copy_value_only", {"external": "sandbox_run_id"}),
        ("keyword_key", {"x": "y"}),
        ("unpacked_keyword_key", {"x": "y"}),
    ],
)
def test_nested_mapping_control_fixture_matches_runtime_metadata(case, expected):
    namespace = _runtime_fixture_namespace(
        "nested_mapping_constructors.allowed.py.txt",
        init_globals={"metadata_keys": metadata_keys},
    )
    flow = SimpleNamespace(metadata={})

    namespace[case](flow)

    assert flow.metadata == expected


def test_registered_flow_metadata_guard_tracks_for_statement_variants(tmp_path):
    source_path = tmp_path / "for_statement_flow.py"
    _write_python_source(source_path, "for_statement_flow.base.py.txt")

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert _normalized_violations(source_path, violations) == _expected_lines(
        "for_statement_flow.expected.txt"
    )


def test_registered_flow_metadata_guard_tracks_loop_carried_aliases(tmp_path):
    source_path = tmp_path / "loop_carried_aliases.py"
    _write_python_source(source_path, "loop_carried_aliases.base.py.txt")

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert _normalized_violations(source_path, violations) == _expected_lines(
        "loop_carried_aliases.expected.txt"
    )


@pytest.mark.parametrize(
    ("condition", "loop_statement", "reported_lines"),
    [
        ("True", "target = {}", [9]),
        ("1", "pass", [8, 9]),
        ("condition", "target = {}", [7, 8, 9]),
    ],
    ids=["rebound-alias", "preserved-alias", "unknown-condition"],
)
def test_metadata_key_scan_tracks_reachable_while_exits(
    tmp_path, condition, loop_statement, reported_lines
):
    source_path = tmp_path / "while_exits.py"
    source_path.write_text(
        "def exercise(flow, condition):\n"
        "    target = flow.metadata\n"
        f"    while {condition}:\n"
        f"        {loop_statement}\n"
        "        break\n"
        "    else:\n"
        '        flow.metadata["sandbox_run_id"] = "else"\n'
        '    target["sandbox_run_id"] = "target"\n'
        '    flow.metadata["sandbox_run_id"] = "after break"\n',
        encoding="utf-8",
    )

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert _normalized_violations(source_path, violations) == [
        f"while_exits.py:{line}: use metadata_keys.SANDBOX_RUN_ID for flow.metadata access"
        for line in reported_lines
    ]


def test_metadata_key_scan_stops_after_true_while_without_a_break(tmp_path):
    source_path = tmp_path / "no_break.py"
    source_path.write_text(
        "def exercise(flow):\n"
        "    while True:\n"
        "        return\n"
        '    flow.metadata["sandbox_run_id"] = "unreachable"\n',
        encoding="utf-8",
    )

    assert flow_metadata_key_linter.metadata_key_violations(source_path) == []


@pytest.mark.parametrize(
    ("iterable", "reaches_metadata"),
    [
        ("(None,)", False),
        ("[None]", False),
        ("{None}", False),
        ("{None: None}", False),
        ('"x"', False),
        ('b"x"', False),
        ("(None, None)", False),
        ("(None, None, None)", True),
        ("[*(None, None, None)]", True),
        ("{**{1: None, 2: None, 3: None}}", True),
    ],
)
def test_loop_alias_diagnostics_respect_literal_iteration_limits(
    tmp_path, iterable, reaches_metadata
):
    source_path = tmp_path / "literal_loop.py"
    source_path.write_text(
        "def exercise(flow):\n"
        "    first = second = {}\n"
        f"    for _ in {iterable}:\n"
        '        first["sandbox_run_id"] = "run-1"\n'
        "        first = second\n"
        "        second = flow.metadata\n",
        encoding="utf-8",
    )

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert _normalized_violations(source_path, violations) == (
        ["literal_loop.py:4: use metadata_keys.SANDBOX_RUN_ID for flow.metadata access"]
        if reaches_metadata
        else []
    )


@pytest.mark.parametrize("loop", ["for _ in rows:", "async for _ in rows:", "while rows:"])
def test_check_flow_metadata_keys_cli_converges_for_long_loop_alias_chains(tmp_path, loop):
    addon_root = tmp_path / "mitm-addon"
    check_script = _copy_linter_scripts(addon_root)
    src_root = addon_root / "src"
    src_root.mkdir()
    (src_root / "flow_metadata_keys.py").write_text(
        'SANDBOX_RUN_ID = "sandbox_run_id"\n', encoding="utf-8"
    )
    names = [f"alias_{index}" for index in range(32)]
    transfers = "".join(
        f"        {target} = {value}\n" for target, value in itertools.pairwise(names)
    )
    (src_root / "chain.py").write_text(
        "async def exercise(flow, rows):\n"
        f"    {' = '.join(names)} = {{}}\n"
        f"    {loop}\n"
        '        alias_0["sandbox_run_id"] = "run-1"\n'
        f"{transfers}"
        f"        {names[-1]} = flow.metadata\n",
        encoding="utf-8",
    )

    result = _run_check_script(check_script, addon_root, tmp_path, timeout_seconds=2)

    assert result.returncode == 1
    assert result.stdout == (
        "src/chain.py:4: use metadata_keys.SANDBOX_RUN_ID for flow.metadata access\n"
    )
    assert result.stderr == ""


class _TrackedMetadata(dict[str, object]):
    def __init__(self):
        super().__init__()
        self.accesses: list[str] = []

    def __setitem__(self, key: str, value: object) -> None:
        self.accesses.append(key)
        super().__setitem__(key, value)

    def get(self, key: str, default: object = None) -> object:
        self.accesses.append(key)
        return super().get(key, default)


@pytest.mark.parametrize(
    ("case", "access_count"),
    [
        ("for_body", 2),
        ("for_continue", 2),
        ("async_for_body", 2),
        ("async_for_continue", 2),
        ("while_body", 2),
        ("while_continue", 2),
        ("while_condition", 2),
        ("alias_chain", 2),
        ("for_target_access", 2),
        ("finally_continue", 2),
        ("inner_break_reaches_outer_backedge", 2),
        ("alias_before_loop", 3),
        ("ordinary_dictionary", 0),
        ("rebind_before_access", 0),
        ("target_rebinds", 0),
        ("async_target_rebinds", 0),
        ("condition_rebinds", 0),
        ("empty_loop", 0),
        ("false_loop", 0),
        ("break_has_no_backedge", 0),
        ("while_break_has_no_backedge", 0),
        ("return_has_no_backedge", 0),
        ("raise_has_no_backedge", 0),
        ("finally_kills_backedge", 0),
    ],
)
async def test_loop_alias_fixture_matches_runtime_metadata_accesses(case, access_count):
    # Execute only this checked-in, bounded fixture to validate the diagnostic oracle.
    namespace = _runtime_fixture_namespace("loop_carried_aliases.base.py.txt")
    metadata = _TrackedMetadata()

    result = namespace[case](SimpleNamespace(metadata=metadata))
    if inspect.isawaitable(result):
        await result

    assert metadata.accesses == ["sandbox_run_id"] * access_count


def test_registered_flow_metadata_guard_tracks_comprehension_walrus_exits(tmp_path):
    source_path = tmp_path / "comprehension_walrus_flow.py"
    _write_python_source(source_path, "comprehension_walrus_flow.base.py.txt")

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert _normalized_violations(source_path, violations) == _expected_lines(
        "comprehension_walrus_flow.expected.txt"
    )


@pytest.mark.parametrize(
    ("case", "access_count"),
    [
        ("optional_list_rows", 1),
        ("optional_set_rows", 1),
        ("optional_dict_rows", 1),
        ("optional_dict_key", 1),
        ("filtered_list", 1),
        ("filtered_set", 1),
        ("filtered_dict", 1),
        ("filter_creates_alias_before_rejection", 1),
        ("filter_kills_alias_before_rejection", 0),
        ("later_filter_creates_alias", 0),
        ("optional_first_generator", 1),
        ("optional_later_generator", 1),
        ("empty_later_generator_retains_filter_effect", 0),
        ("nested_optional_rebind", 1),
        ("nested_guaranteed_rebind", 0),
        ("nested_deferred_rebind", 1),
        ("deferred_nested_eager_rebind", 1),
        ("unconsumed_generator", 1),
        ("deferred_filter_rebind", 1),
        ("deferred_later_iterable_access", 1),
        ("consumed_generator_addition", 1),
        ("directly_iterated_generator_addition", 1),
        ("consumed_generator_filter_alias", 1),
        ("deferred_body_diagnostics_are_retained", 1),
        ("generator_first_iterable_is_evaluated", 2),
        ("ordinary_dictionary", 0),
        ("guaranteed_list_rebind", 0),
        ("guaranteed_set_rebind", 0),
        ("guaranteed_dict_rebind", 0),
        ("later_statement_rebinds", 0),
        ("statically_empty_body", 1),
        ("comprehension_target_stays_local", 1),
        ("lambda_target_stays_local", 1),
        ("optional_addition_is_retained", 0),
        ("optional_async_rows", 1),
    ],
)
async def test_comprehension_walrus_fixture_matches_runtime_metadata_accesses(case, access_count):
    # Execute only the checked-in bounded fixture; consume generators only inside its controls.
    namespace = _runtime_fixture_namespace("comprehension_walrus_flow.base.py.txt")
    metadata = _TrackedMetadata()

    result = namespace[case](SimpleNamespace(metadata=metadata), [], False)
    if inspect.isawaitable(result):
        await result

    assert metadata.accesses == ["sandbox_run_id"] * access_count


@pytest.mark.parametrize("has_violations", [True, False])
def test_comprehension_loop_aliases_through_api_and_cli(tmp_path, has_violations):
    addon_root = tmp_path / "mitm-addon"
    check_script = _copy_linter_scripts(addon_root)
    src_root = addon_root / "src"
    src_root.mkdir()
    (src_root / "flow_metadata_keys.py").write_text(
        'SANDBOX_RUN_ID = "sandbox_run_id"\n', encoding="utf-8"
    )
    fixtures = ["comprehension_loop_aliases.allowed.py.txt"]
    if has_violations:
        fixtures.insert(0, "comprehension_loop_aliases.base.py.txt")
    source_path = src_root / "comprehension_loop_aliases.py"
    _write_python_source(source_path, *fixtures)
    expected = _expected_lines("comprehension_loop_aliases.expected.txt") if has_violations else []

    result = _run_check_script(check_script, addon_root, tmp_path)

    assert result.returncode == (1 if has_violations else 0)
    assert result.stdout == "".join(f"src/{line}\n" for line in expected)
    assert result.stderr == ""


@pytest.mark.parametrize(
    ("case", "access_count"),
    [
        ("list_body", 1),
        ("set_body", 1),
        ("dict_value", 1),
        ("dict_key", 1),
        ("consumed_generator", 1),
        ("rejected_filter", 1),
        ("filter_alias_chain", 1),
        ("nested_inner", 1),
        ("nested_outer", 1),
        ("outer_filter", 1),
        ("later_iterable", 1),
        ("empty_inner", 1),
        ("nested_comprehension", 1),
        ("walrus_stays_enclosing", 1),
        ("deferred_creation_retains_alias", 1),
        ("async_body", 1),
        ("false_filter", 1),
        ("target_access", 1),
        ("nested_chain", 2),
        ("nested_first_iterable", 1),
        ("ordinary_dictionary", 0),
        ("empty_iterable", 0),
        ("single_iteration", 0),
        ("alias_killed_before_access", 0),
        ("target_stays_local", 0),
        ("single_outer_empty_inner", 0),
        ("both_levels_single", 0),
        ("inner_target_rebinds", 0),
        ("first_iterable_runs_once", 0),
        ("nested_kill", 0),
    ],
)
async def test_comprehension_loop_alias_fixture_matches_runtime_accesses(case, access_count):
    # Execute only these checked-in bounded functions as the diagnostic oracle.
    namespace = {}
    for suffix in ("base", "allowed"):
        namespace.update(_runtime_fixture_namespace(f"comprehension_loop_aliases.{suffix}.py.txt"))
    metadata = _TrackedMetadata()

    result = namespace[case](SimpleNamespace(metadata=metadata))
    if inspect.isawaitable(result):
        await result

    assert metadata.accesses == ["sandbox_run_id"] * access_count


@pytest.mark.parametrize("iterations", [0, 1, 2, 3])
def test_comprehension_alias_chain_respects_literal_bounds(tmp_path, iterations):
    source_path = tmp_path / "literal_comprehension.py"
    source_path.write_text(
        "def exercise(flow):\n"
        "    first = second = {}\n"
        '    return [(first.get("sandbox_run_id"), (first := second),\n'
        "             (second := flow.metadata))[0]\n"
        f"            for _ in {list(range(iterations))}]\n",
        encoding="utf-8",
    )

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert _normalized_violations(source_path, violations) == (
        ["literal_comprehension.py:3: use metadata_keys.SANDBOX_RUN_ID for flow.metadata access"]
        if iterations == 3
        else []
    )


@pytest.mark.parametrize("generators", ["for _ in rows", "for _ in [0] for inner in rows"])
def test_check_flow_metadata_keys_cli_converges_for_comprehension_alias_chain(tmp_path, generators):
    addon_root = tmp_path / "mitm-addon"
    check_script = _copy_linter_scripts(addon_root)
    src_root = addon_root / "src"
    src_root.mkdir()
    (src_root / "flow_metadata_keys.py").write_text(
        'SANDBOX_RUN_ID = "sandbox_run_id"\n', encoding="utf-8"
    )
    names = [f"alias_{index}" for index in range(32)]
    transfers = ", ".join(f"({target} := {value})" for target, value in itertools.pairwise(names))
    (src_root / "chain.py").write_text(
        "def exercise(flow, rows):\n"
        f"    {' = '.join(names)} = {{}}\n"
        '    return [(alias_0.get("sandbox_run_id"), '
        f"{transfers}, ({names[-1]} := flow.metadata))[0] {generators}]\n",
        encoding="utf-8",
    )

    result = _run_check_script(check_script, addon_root, tmp_path, timeout_seconds=2)

    assert result.returncode == 1
    assert result.stdout == (
        "src/chain.py:3: use metadata_keys.SANDBOX_RUN_ID for flow.metadata access\n"
    )
    assert result.stderr == ""


def test_registered_flow_metadata_guard_tracks_break_statement_exits(tmp_path):
    source_path = tmp_path / "break_statement_flow.py"
    _write_python_source(source_path, "break_statement_flow.base.py.txt")

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert _normalized_violations(source_path, violations) == _expected_lines(
        "break_statement_flow.expected.txt"
    )


def test_registered_flow_metadata_guard_tracks_context_manager_exception_paths(tmp_path):
    source_path = tmp_path / "context_manager_flow.py"
    _write_python_source(source_path, "context_manager_flow.base.py.txt")

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert _normalized_violations(source_path, violations) == _expected_lines(
        "context_manager_flow.expected.txt"
    )


def test_registered_flow_metadata_guard_tracks_implicit_exception_paths(tmp_path):
    source_path = tmp_path / "implicit_exception_flow.py"
    _write_python_source(source_path, "implicit_exception_flow.base.py.txt")

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert _normalized_violations(source_path, violations) == _expected_lines(
        "implicit_exception_flow.expected.txt"
    )


def test_registered_flow_metadata_guard_tracks_display_hashing_paths(tmp_path):
    source_path = tmp_path / "display_hashing_flow.py"
    _write_python_source(source_path, "display_hashing_flow.base.py.txt")

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert _normalized_violations(source_path, violations) == _expected_lines(
        "display_hashing_flow.expected.txt"
    )


def test_registered_flow_metadata_guard_tracks_match_reachability(tmp_path):
    source_path = tmp_path / "match_reachability.py"
    _write_python_source(source_path, "match_reachability.base.py.txt")

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert _normalized_violations(source_path, violations) == _expected_lines(
        "match_reachability.expected.txt"
    )


def test_registered_flow_metadata_guard_tracks_with_item_binding_order(tmp_path):
    source_path = tmp_path / "with_item_bindings.py"
    _write_python_source(source_path, "with_item_bindings.base.py.txt")

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert _normalized_violations(source_path, violations) == _expected_lines(
        "with_item_bindings.expected.txt"
    )


def test_registered_flow_metadata_guard_respects_python_source_encoding(tmp_path):
    source_path = tmp_path / "latin1.py"
    source_path.write_bytes(b'# coding: latin-1\nflow.metadata["sandbox_run_id"] = "caf\xe9"\n')

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert len(violations) == 1
    assert "metadata_keys.SANDBOX_RUN_ID" in violations[0]


def test_registered_flow_metadata_guard_accepts_utf8_bom(tmp_path):
    source_path = tmp_path / "bom.py"
    source_path.write_bytes(b'\xef\xbb\xbfflow.metadata["sandbox_run_id"] = "run-1"\n')

    violations = flow_metadata_key_linter.metadata_key_violations(source_path)

    assert len(violations) == 1
    assert "metadata_keys.SANDBOX_RUN_ID" in violations[0]


def test_registered_flow_metadata_guard_ignores_external_schema_and_private_markers(tmp_path):
    source_path = tmp_path / "allowed.py"
    fixture_names = ["allowed.base.py.txt", "allowed.py312.py.txt"]
    _write_python_source(source_path, *fixture_names)

    assert flow_metadata_key_linter.metadata_key_violations(source_path) == []
