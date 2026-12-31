#!/usr/bin/env python3
"""Check DEX method instruction and register budgets in an optimized APK or Play AAB.

Usage: python3 check-release-dex.py PACKAGE [MAPPING]
Fails if any app-owned method (or any method when no mapping is supplied) reaches
ART's Compiler::IsPathologicalCase limit (16,383 code units, where ART skips both
AOT and JIT compilation). Emits non-blocking warnings for app-owned methods
exceeding ART's default huge-method threshold (10,000 code units) or Dalvik's
8-bit register limit (255 registers).
"""

import gzip
import json
import os
from pathlib import Path
import re
import struct
import sys
import zipfile


APP_PACKAGE_PREFIX = "ai.okou.android."
ART_PATHOLOGICAL_INSNS = 65535 // 4  # 16383 (art/compiler/compiler.cc)
ART_HUGE_METHOD_INSNS = 10000  # kDefaultHugeMethodThreshold (compiler_options.h)
DEX_8BIT_REGISTER_LIMIT = 255  # U8BIT_MAX

DEX_MAGIC = re.compile(rb"dex\n0[34][0-9]\x00")
PRIMITIVES = {
    "V": "void",
    "Z": "boolean",
    "B": "byte",
    "S": "short",
    "C": "char",
    "I": "int",
    "J": "long",
    "F": "float",
    "D": "double",
}
MAPPING_CLASS = re.compile(r"^([^\s#][^\s]*)\s+->\s+([^\s:]+):$")
MAPPING_METHOD = re.compile(
    r"^\s+(?:([0-9]+:[0-9]+):)?[^\s]+\s+([^\s(]+)\(([^)]*)\)(?::([0-9]+)(?::[0-9]+)?)?\s+->\s+([^\s]+)$"
)


def read_uleb128(data, offset):
    value = 0
    shift = 0
    while True:
        if offset >= len(data):
            raise ValueError("Truncated ULEB128 encoding in DEX file")
        byte = data[offset]
        offset += 1
        value |= (byte & 0x7F) << shift
        if (byte & 0x80) == 0:
            return value, offset
        shift += 7
        if shift > 35:
            raise ValueError("Invalid ULEB128 encoding in DEX file")


def descriptor_to_java(descriptor, obf_to_orig=None):
    arrays = 0
    while descriptor.startswith("["):
        arrays += 1
        descriptor = descriptor[1:]
    if descriptor in PRIMITIVES:
        base = PRIMITIVES[descriptor]
    elif descriptor.startswith("L") and descriptor.endswith(";"):
        name = descriptor[1:-1].replace("/", ".")
        base = obf_to_orig.get(name, name) if obf_to_orig else name
    else:
        base = descriptor
    return base + "[]" * arrays


def qualify_method(current_orig, orig_method):
    if "." not in orig_method:
        return f"{current_orig}.{orig_method}"
    # R8 abbreviates same-package synthetic/merged class names as SimpleClass.method.
    if orig_method.count(".") == 1 and "." in current_orig:
        package = current_orig.rsplit(".", 1)[0]
        return f"{package}.{orig_method}"
    return orig_method


def _record_owner(table, key, qualified, is_synthesized):
    entry = table.get(key)
    if entry is None:
        entry = ([], [])
        table[key] = entry
    bucket = entry[1] if is_synthesized else entry[0]
    if qualified not in bucket:
        bucket.append(qualified)


def _pick_owners(entry):
    if entry is None:
        return None
    real, synthesized = entry
    return real if real else synthesized


def load_mapping(mapping_path, method_classes):
    if mapping_path is None:
        return None
    path = Path(mapping_path)
    opener = gzip.open if path.suffix == ".gz" else open
    obf_to_orig = {}
    residual_methods = {}
    exact_methods = {}
    arity_methods = {}
    fallback_methods = {}
    current_orig = None
    current_obf = None
    pending_key = None
    pending_frames = []
    pending_residual = None
    synthesized_sigs = set()
    last_method_key = None
    last_residual = None

    def flush_pending():
        nonlocal pending_key, pending_frames, pending_residual, last_method_key, last_residual
        if not pending_frames:
            return
        # Consecutive lines with the same bytecode range form an inline stack
        # (innermost -> outermost). Pick the outermost non-synthesized frame so
        # R8 merged/synthesized wrappers map back to the real source owner, while
        # keying exact/arity lookups by the compiled outer frame's parameters.
        outer = pending_frames[-1]
        chosen = outer
        chosen_synthesized = True
        for frame in reversed(pending_frames):
            _, obf_m, qual, params, explicit_synth = frame
            if not explicit_synth and (obf_m, qual, params) not in synthesized_sigs:
                chosen = frame
                chosen_synthesized = False
                break
        obf_cls, obf_method, qualified, _, _ = chosen
        outer_params = outer[3]
        method_key = (obf_method, outer_params)
        if pending_residual:
            res_sig = pending_residual
            last_method_key = method_key
            last_residual = pending_residual
        elif method_key == last_method_key:
            res_sig = last_residual
        else:
            res_sig = None
            last_method_key = method_key
            last_residual = None
        if res_sig:
            _record_owner(
                residual_methods, (obf_cls, obf_method, res_sig), qualified, chosen_synthesized
            )
        _record_owner(exact_methods, (obf_cls, obf_method, outer_params), qualified, chosen_synthesized)
        _record_owner(arity_methods, (obf_cls, obf_method, len(outer_params)), qualified, chosen_synthesized)
        _record_owner(fallback_methods, (obf_cls, obf_method), qualified, chosen_synthesized)
        pending_key = None
        pending_frames = []
        pending_residual = None

    with opener(path, "rt", encoding="utf-8", errors="replace") as stream:
        for line in stream:
            stripped = line.rstrip("\r\n")
            if not stripped:
                continue
            if not stripped[0].isspace():
                if stripped.startswith("#"):
                    continue
                flush_pending()
                synthesized_sigs.clear()
                last_method_key = None
                last_residual = None
                match = MAPPING_CLASS.match(stripped)
                if match:
                    current_orig, current_obf = match.groups()
                    # Any class can be a parameter of an overload. Only the selected
                    # declaring classes need method indexes and inline frame parsing.
                    obf_to_orig[current_obf] = current_orig
                    if current_obf not in method_classes:
                        current_obf = None
                else:
                    current_orig = None
                    current_obf = None
                continue
            if current_obf is None:
                continue
            trimmed = stripped.lstrip()
            if trimmed.startswith("#"):
                if pending_frames and "{" in trimmed:
                    try:
                        meta = json.loads(trimmed[trimmed.index("{") :])
                    except json.JSONDecodeError:
                        meta = None
                    if isinstance(meta, dict):
                        meta_id = meta.get("id")
                        if meta_id == "com.android.tools.r8.synthesized":
                            cls_o, m_o, qual_o, params_o, _ = pending_frames[-1]
                            pending_frames[-1] = (cls_o, m_o, qual_o, params_o, True)
                            synthesized_sigs.add((m_o, qual_o, params_o))
                        elif meta_id == "com.android.tools.r8.residualsignature":
                            sig = meta.get("signature")
                            if isinstance(sig, str):
                                pending_residual = sig
                continue
            method = MAPPING_METHOD.match(stripped)
            if not method:
                flush_pending()
                continue
            pc_range, orig_method, params_raw, _, obf_method = method.groups()
            params = tuple(p for p in params_raw.split(",") if p) if params_raw else ()
            qualified = qualify_method(current_orig, orig_method)
            frame = (current_obf, obf_method, qualified, params, False)
            if pc_range is None:
                flush_pending()
                pending_frames = [frame]
                continue
            key = (current_obf, obf_method, pc_range)
            if key != pending_key:
                flush_pending()
                pending_key = key
            pending_frames.append(frame)
        flush_pending()
    return obf_to_orig, residual_methods, exact_methods, arity_methods, fallback_methods


class DexReader:
    def __init__(self, data, name):
        if len(data) < 112 or not DEX_MAGIC.fullmatch(data[:8]):
            raise ValueError(f"Invalid DEX header in {name}")
        self.data = data
        self.name = name
        (
            self.str_size,
            self.str_off,
            self.type_size,
            self.type_off,
            self.proto_size,
            self.proto_off,
            _,
            _,
            self.method_size,
            self.method_off,
            self.class_size,
            self.class_off,
        ) = struct.unpack_from("<12I", data, 56)
        self._strings = {}
        self._types = {}

    def string(self, index):
        if index not in self._strings:
            offset = struct.unpack_from("<I", self.data, self.str_off + index * 4)[0]
            _, offset = read_uleb128(self.data, offset)
            end = self.data.index(0, offset)
            self._strings[index] = self.data[offset:end].decode("utf-8", "replace")
        return self._strings[index]

    def type_descriptor(self, index):
        if index not in self._types:
            string_idx = struct.unpack_from("<I", self.data, self.type_off + index * 4)[0]
            self._types[index] = self.string(string_idx)
        return self._types[index]

    def method_info(self, method_idx):
        class_idx, proto_idx, name_idx = struct.unpack_from(
            "<HHI", self.data, self.method_off + method_idx * 8
        )
        _, ret_idx, params_off = struct.unpack_from(
            "<3I", self.data, self.proto_off + proto_idx * 12
        )
        params = []
        if params_off:
            count = struct.unpack_from("<I", self.data, params_off)[0]
            for idx in range(count):
                type_idx = struct.unpack_from("<H", self.data, params_off + 4 + idx * 2)[0]
                params.append(self.type_descriptor(type_idx))
        return (
            self.type_descriptor(class_idx),
            self.string(name_idx),
            tuple(params),
            self.type_descriptor(ret_idx),
        )

    def iter_code_methods(self):
        data = self.data
        for cls_i in range(self.class_size):
            class_data_off = struct.unpack_from("<I", data, self.class_off + cls_i * 32 + 24)[0]
            if not class_data_off:
                continue
            off = class_data_off
            sf_count, off = read_uleb128(data, off)
            if_count, off = read_uleb128(data, off)
            dm_count, off = read_uleb128(data, off)
            vm_count, off = read_uleb128(data, off)
            for _ in range(sf_count + if_count):
                _, off = read_uleb128(data, off)
                _, off = read_uleb128(data, off)
            for count in (dm_count, vm_count):
                method_idx = 0
                for _ in range(count):
                    diff, off = read_uleb128(data, off)
                    _, off = read_uleb128(data, off)
                    code_off, off = read_uleb128(data, off)
                    method_idx += diff
                    if not code_off:
                        continue
                    regs, ins, outs, _, _, insns = struct.unpack_from(
                        "<HHHHII", data, code_off
                    )
                    yield method_idx, regs, ins, outs, insns


def _format_owners(candidates, obf_class, method_name, param_count, app_prefix=""):
    ordered = (
        [name for name in candidates if name.startswith(app_prefix)]
        + [name for name in candidates if not name.startswith(app_prefix)]
        if app_prefix
        else list(candidates)
    )
    shown = ordered[:3]
    suffix = ", ..." if len(ordered) > 3 else ""
    return f"{' | '.join(shown)}{suffix} ({obf_class}.{method_name}, {param_count} params)"


def resolve_method(method, mapping, *, app_prefix=""):
    class_desc, method_name, param_descs, ret_desc = method
    obf_class = descriptor_to_java(class_desc)
    if mapping is None:
        return [f"{obf_class}.{method_name}"], f"{obf_class}.{method_name} ({len(param_descs)} params)"

    obf_to_orig, residual_methods, exact_methods, arity_methods, fallback_methods = mapping
    dex_sig = f"({''.join(param_descs)}){ret_desc}"
    orig_params = tuple(descriptor_to_java(desc, obf_to_orig) for desc in param_descs)
    for candidates in (
        _pick_owners(residual_methods.get((obf_class, method_name, dex_sig))),
        _pick_owners(exact_methods.get((obf_class, method_name, orig_params))),
        _pick_owners(arity_methods.get((obf_class, method_name, len(param_descs)))),
        _pick_owners(fallback_methods.get((obf_class, method_name))),
    ):
        if candidates:
            return candidates, _format_owners(
                candidates, obf_class, method_name, len(param_descs), app_prefix=app_prefix
            )
    orig_class = obf_to_orig.get(obf_class, obf_class)
    if orig_class != obf_class:
        qualified = f"{orig_class}.{method_name}"
        return [qualified], f"{qualified} ({obf_class}.{method_name}, {len(param_descs)} params)"
    return [f"{obf_class}.{method_name}"], f"{obf_class}.{method_name} ({len(param_descs)} params)"


def is_app_owned(names, prefix):
    if not prefix:
        return True
    return any(name.startswith(prefix) for name in names)


def check_package(package_path, mapping_path=None, *, app_prefix=APP_PACKAGE_PREFIX):
    package = Path(package_path)
    dex_pattern = r"base/dex/classes\d*\.dex" if package.suffix == ".aab" else r"classes\d*\.dex"
    total_methods = 0
    dex_count = 0
    max_insns = None
    max_regs = None
    candidates = []

    with zipfile.ZipFile(package) as archive:
        dex_names = sorted(name for name in archive.namelist() if re.fullmatch(dex_pattern, name))
        if not dex_names:
            raise ValueError(f"No DEX files matching {dex_pattern} found in {package.name}")
        for name in dex_names:
            dex_count += 1
            dex = DexReader(archive.read(name), name)
            for method_idx, regs, _, outs, insns in dex.iter_code_methods():
                total_methods += 1
                if max_insns is None or insns > max_insns[0]:
                    max_insns = (insns, dex.method_info(method_idx))
                if max_regs is None or regs > max_regs[0]:
                    max_regs = (regs, dex.method_info(method_idx))
                if insns > ART_HUGE_METHOD_INSNS or regs > DEX_8BIT_REGISTER_LIMIT:
                    candidates.append((dex.method_info(method_idx), name, insns, regs, outs))

    if total_methods == 0:
        raise ValueError(f"No compiled DEX methods found in {package.name}")

    method_classes = {descriptor_to_java(method[0]) for method, *_ in candidates}
    method_classes.update(descriptor_to_java(method[0]) for _, method in (max_insns, max_regs))
    mapping = load_mapping(mapping_path, method_classes)
    effective_prefix = app_prefix if mapping is not None else ""
    failures = []
    warnings = []
    for method, name, insns, regs, outs in candidates:
        resolved, label = resolve_method(method, mapping, app_prefix=effective_prefix)
        if not is_app_owned(resolved, effective_prefix):
            continue
        if insns >= ART_PATHOLOGICAL_INSNS:
            failures.append(
                f"{name}: {label} has {insns} code units "
                f"(>= ART pathological limit {ART_PATHOLOGICAL_INSNS}, regs={regs}, outs={outs})"
            )
        else:
            reasons = []
            if insns > ART_HUGE_METHOD_INSNS:
                reasons.append(f"insns={insns} > {ART_HUGE_METHOD_INSNS}")
            if regs > DEX_8BIT_REGISTER_LIMIT:
                reasons.append(f"regs={regs} > {DEX_8BIT_REGISTER_LIMIT}")
            warnings.append(
                f"{name}: {label} ({', '.join(reasons)}, insns={insns}, regs={regs}, outs={outs})"
            )

    _, max_insns_label = resolve_method(max_insns[1], mapping, app_prefix=effective_prefix)
    _, max_regs_label = resolve_method(max_regs[1], mapping, app_prefix=effective_prefix)
    print(
        f"Checked {total_methods} DEX methods across {dex_count} DEX file(s) in {package.name}: "
        f"max insns={max_insns[0]} ({max_insns_label}), "
        f"max regs={max_regs[0]} ({max_regs_label})"
    )

    ci = os.environ.get("GITHUB_ACTIONS") == "true"
    for item in warnings:
        prefix = "::warning::DEX method health: " if ci else "WARNING: DEX method health: "
        print(f"{prefix}{item}", file=sys.stderr)
    for item in failures:
        prefix = "::error::DEX method exceeds ART compilation limit: " if ci else "ERROR: "
        print(f"{prefix}{item}", file=sys.stderr)

    if failures:
        raise ValueError(
            f"{len(failures)} DEX method(s) reached ART's pathological compilation limit "
            f"({ART_PATHOLOGICAL_INSNS} code units): {failures[0]}"
        )
    return {
        "dexCount": dex_count,
        "methodCount": total_methods,
        "maxInsns": max_insns[0],
        "maxRegs": max_regs[0],
        "warnings": warnings,
    }


def main(argv=None):
    args = sys.argv[1:] if argv is None else argv
    if len(args) not in (1, 2):
        raise SystemExit("Usage: check-release-dex.py PACKAGE [MAPPING]")
    try:
        check_package(args[0], args[1] if len(args) == 2 else None)
    except (OSError, ValueError, struct.error, zipfile.BadZipFile) as error:
        print(str(error), file=sys.stderr)
        raise SystemExit(1) from error


if __name__ == "__main__":
    main()
