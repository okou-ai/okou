"""Offline behavior tests for android/scripts/node-r2-cache.py."""

from __future__ import annotations

from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib.util
import os
from pathlib import Path
import shutil
import stat
import subprocess
import sys
import tempfile
import threading
import unittest
import zlib

SCRIPT_PATH = Path(__file__).with_name("node-r2-cache.py")
SAMPLE_SOURCES = "a" * 64
FAKE_ELF = b"\x7fELF\x02\x01\x01\x00" + b"okou-node-android-fixture" * 32


def _load_module():
    spec = importlib.util.spec_from_file_location("node_r2_cache", SCRIPT_PATH)
    assert spec is not None and spec.loader is not None
    mod = importlib.util.module_from_spec(spec)
    sys.modules["node_r2_cache"] = mod
    spec.loader.exec_module(mod)
    return mod


MOD = _load_module()


def _write_workspace(
    root: Path,
    *,
    unrelated_version: str = "0.1.0",
    dev_dep_version: str = "1.0.0",
    runtime_dep_version: str = "2.0.0",
    member_pattern: str | None = None,
) -> Path:
    crates = root / "crates"
    members = ["okou-node-android", "okou-node", "unrelated-crate"]
    if member_pattern is not None:
        members.append(member_pattern)
    crates.mkdir(parents=True, exist_ok=True)
    (crates / "Cargo.toml").write_text(
        "[workspace]\n"
        f"members = {members!r}\n\n"
        "[workspace.dependencies]\n"
        'okou-node = { path = "okou-node" }\n'
        f'ext-runtime = "{runtime_dep_version}"\n'
        f'ext-dev = "{dev_dep_version}"\n',
        encoding="utf-8",
    )
    (crates / "okou-node-android").mkdir(exist_ok=True)
    (crates / "okou-node-android" / "Cargo.toml").write_text(
        '[package]\nname = "okou-node-android"\nversion = "0.1.0"\n\n'
        "[dependencies]\n"
        "okou-node = { workspace = true }\n\n"
        "[dev-dependencies]\n"
        "ext-dev = { workspace = true }\n",
        encoding="utf-8",
    )
    (crates / "okou-node").mkdir(exist_ok=True)
    (crates / "okou-node" / "Cargo.toml").write_text(
        '[package]\nname = "okou-node"\nversion = "0.1.0"\n\n'
        "[dependencies]\n"
        "ext-runtime = { workspace = true }\n",
        encoding="utf-8",
    )
    (crates / "unrelated-crate").mkdir(exist_ok=True)
    (crates / "unrelated-crate" / "Cargo.toml").write_text(
        f'[package]\nname = "unrelated-crate"\nversion = "{unrelated_version}"\n',
        encoding="utf-8",
    )
    (crates / "Cargo.lock").write_text(
        "version = 4\n\n"
        '[[package]]\nname = "okou-node-android"\nversion = "0.1.0"\n'
        'dependencies = ["okou-node", "ext-dev"]\n\n'
        '[[package]]\nname = "okou-node"\nversion = "0.1.0"\n'
        'dependencies = ["ext-runtime"]\n\n'
        f'[[package]]\nname = "ext-runtime"\nversion = "{runtime_dep_version}"\n'
        'source = "registry+https://github.com/rust-lang/crates.io-index"\n\n'
        f'[[package]]\nname = "ext-dev"\nversion = "{dev_dep_version}"\n'
        'source = "registry+https://github.com/rust-lang/crates.io-index"\n\n'
        f'[[package]]\nname = "unrelated-crate"\nversion = "{unrelated_version}"\n',
        encoding="utf-8",
    )
    return crates


class _MockR2State:
    def __init__(self, bucket: str) -> None:
        self.bucket = bucket
        self.objects: dict[str, tuple[int, bytes, dict[str, str]]] = {}
        self.requests: list[tuple[str, str]] = []
        self.lock = threading.Lock()


@contextmanager
def _mock_r2_server(bucket: str = "okou-test-dev"):
    state = _MockR2State(bucket)

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, _format, *_args):
            return

        def _dispatch(self, method: str) -> None:
            prefix = f"/{state.bucket}/"
            if not self.path.startswith(prefix):
                self.send_response(404)
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            key = self.path[len(prefix) :]
            with state.lock:
                state.requests.append((method, key))
                entry = state.objects.get(key)
            if entry is None:
                self.send_response(404)
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            status, payload, extra_headers = entry
            self.send_response(status)
            for hname, hval in extra_headers.items():
                self.send_header(hname, hval)
            if "Content-Length" not in extra_headers:
                self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            if method == "GET" and status == 200:
                self.wfile.write(payload)

        def do_HEAD(self):
            self._dispatch("HEAD")

        def do_GET(self):
            self._dispatch("GET")

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        endpoint = f"http://127.0.0.1:{server.server_port}"
        yield state, endpoint
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=5)


@contextmanager
def _zstd_environment():
    """Use real zstd when available; otherwise provide a zlib-backed zstd CLI on PATH."""
    real_zstd = shutil.which("zstd")
    if real_zstd:
        def compress(raw: bytes) -> bytes:
            proc = subprocess.run(
                [real_zstd, "-qf", "-1", "-c"],
                input=raw,
                capture_output=True,
                check=True,
            )
            return proc.stdout

        yield compress
        return

    with tempfile.TemporaryDirectory() as bin_dir:
        shim = Path(bin_dir) / "zstd"
        shim.write_text(
            f"#!{sys.executable}\n"
            "import sys, zlib\n"
            "args = sys.argv[1:]\n"
            "out_idx = args.index('-o')\n"
            "out_path = args[out_idx + 1]\n"
            "in_path = [a for i, a in enumerate(args) if i not in (out_idx, out_idx + 1) and not a.startswith('-')][0]\n"
            "raw = open(in_path, 'rb').read()\n"
            "try:\n"
            "    data = zlib.decompress(raw)\n"
            "except zlib.error:\n"
            "    sys.exit(1)\n"
            "open(out_path, 'wb').write(data)\n",
            encoding="utf-8",
        )
        shim.chmod(shim.stat().st_mode | stat.S_IXUSR)
        prev_path = os.environ.get("PATH", "")
        os.environ["PATH"] = f"{bin_dir}{os.pathsep}{prev_path}"
        try:
            yield zlib.compress
        finally:
            os.environ["PATH"] = prev_path


def _make_client(endpoint: str, bucket: str = "okou-test-dev"):
    core = MOD._load_r2_cache_core()
    return core.R2Client(
        bucket,
        "0123456789abcdef0123456789abcdef",
        "test-access-key",
        "test-secret-key",
        endpoint_url=endpoint,
        timeout=5.0,
        require_dev_bucket=True,
        label="Android Node R2 cache",
    )


class NodeR2CacheTest(unittest.TestCase):
    def test_digest_ignores_unrelated_and_dev_dependencies_and_tracks_runtime(self):
        with tempfile.TemporaryDirectory() as d1, tempfile.TemporaryDirectory() as d2, tempfile.TemporaryDirectory() as d3:
            c1 = _write_workspace(Path(d1), unrelated_version="0.1.0", dev_dep_version="1.0.0", runtime_dep_version="2.0.0")
            c2 = _write_workspace(Path(d2), unrelated_version="9.9.9", dev_dep_version="8.8.8", runtime_dep_version="2.0.0")
            c3 = _write_workspace(Path(d3), unrelated_version="0.1.0", dev_dep_version="1.0.0", runtime_dep_version="2.1.0")
            d_base = MOD.compute_node_digest(c1, SAMPLE_SOURCES)
            d_unrelated = MOD.compute_node_digest(c2, SAMPLE_SOURCES)
            d_runtime = MOD.compute_node_digest(c3, SAMPLE_SOURCES)
            self.assertEqual(d_base, d_unrelated)
            self.assertNotEqual(d_base, d_runtime)
            self.assertRegex(d_base, r"^[a-f0-9]{64}$")

    def test_digest_rejects_traversal_and_invalid_sources(self):
        with tempfile.TemporaryDirectory() as d:
            crates = _write_workspace(Path(d), member_pattern="../escape")
            with self.assertRaises(ValueError):
                MOD.compute_node_digest(crates, SAMPLE_SOURCES)
        with tempfile.TemporaryDirectory() as d:
            crates = _write_workspace(Path(d))
            with self.assertRaises(ValueError):
                MOD.compute_node_digest(crates, "not-a-sha256")

    def test_digest_runs_via_cli_without_r2_core(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            crates = _write_workspace(root / "repo")
            isolated = root / "isolated" / "node-r2-cache.py"
            isolated.parent.mkdir()
            shutil.copyfile(SCRIPT_PATH, isolated)
            proc = subprocess.run(
                [sys.executable, "-I", str(isolated), "digest", "--crates-dir", str(crates)],
                env=dict(os.environ, SOURCES=SAMPLE_SOURCES),
                capture_output=True,
                text=True,
                check=True,
            )
            self.assertEqual(
                proc.stdout.strip(),
                f"digest={MOD.compute_node_digest(crates, SAMPLE_SOURCES)}",
            )

    def test_probe_requires_all_three_abis_within_size_limit(self):
        digest = "b" * 64
        with _mock_r2_server() as (state, endpoint):
            for abi in MOD.ABIS:
                state.objects[MOD.node_object_key(abi, digest)] = (200, b"x" * 128, {})
            client = _make_client(endpoint)
            try:
                hit, statuses, sizes = MOD.probe_r2(client, digest)
                self.assertTrue(hit)
                self.assertEqual(statuses, {abi: "hit" for abi in MOD.ABIS})
                self.assertEqual(sizes, {abi: 128 for abi in MOD.ABIS})

                # Missing a single ABI triggers a miss
                del state.objects[MOD.node_object_key("x86_64", digest)]
                hit, statuses, _ = MOD.probe_r2(client, digest)
                self.assertFalse(hit)
                self.assertEqual(statuses["x86_64"], "miss")
                self.assertEqual(statuses["arm64-v8a"], "hit")

                # Oversized Content-Length fails probe cleanly
                state.objects[MOD.node_object_key("x86_64", digest)] = (
                    200,
                    b"",
                    {"Content-Length": str(MOD.MAX_ARCHIVE_BYTES + 1)},
                )
                hit, statuses, _ = MOD.probe_r2(client, digest)
                self.assertFalse(hit)
                self.assertEqual(statuses["x86_64"], "oversized")

                # Transient 500 fails probe open (returns False, does not raise)
                state.objects[MOD.node_object_key("x86_64", digest)] = (500, b"", {})
                hit, statuses, _ = MOD.probe_r2(client, digest)
                self.assertFalse(hit)
                self.assertEqual(statuses["x86_64"], "http_500")
            finally:
                client.close()

    def test_client_rejects_non_dev_bucket(self):
        with self.assertRaises(ValueError):
            _make_client("http://127.0.0.1:9", bucket="okou-prod-bucket")

    def test_restore_downloads_decompresses_verifies_elf_and_fails_closed(self):
        digest = "c" * 64
        with _zstd_environment() as compress, _mock_r2_server() as (state, endpoint):
            compressed_elf = compress(FAKE_ELF)
            for abi in MOD.ABIS:
                state.objects[MOD.node_object_key(abi, digest)] = (200, compressed_elf, {})
            client = _make_client(endpoint)
            try:
                with tempfile.TemporaryDirectory() as out_str:
                    out_dir = Path(out_str) / "node-jni"
                    restored = MOD.restore_r2(client, digest, out_dir)
                    self.assertEqual(restored, {abi: len(FAKE_ELF) for abi in MOD.ABIS})
                    for abi in MOD.ABIS:
                        lib = out_dir / abi / MOD.LIBRARY_NAME
                        self.assertTrue(lib.is_file())
                        self.assertEqual(lib.read_bytes(), FAKE_ELF)
                        # No leftover temp files
                        self.assertEqual([p.name for p in (out_dir / abi).iterdir()], [MOD.LIBRARY_NAME])

                # Non-ELF payload must fail closed and leave no partial outputs
                state.objects[MOD.node_object_key("armeabi-v7a", digest)] = (200, compress(b"NOT_AN_ELF"), {})
                with tempfile.TemporaryDirectory() as out_str:
                    out_dir = Path(out_str) / "node-jni"
                    with self.assertRaisesRegex(RuntimeError, "ELF"):
                        MOD.restore_r2(client, digest, out_dir)
                    for abi in MOD.ABIS:
                        self.assertFalse((out_dir / abi / MOD.LIBRARY_NAME).exists())

                # Corrupt zstd archive must fail closed
                state.objects[MOD.node_object_key("armeabi-v7a", digest)] = (200, b"corrupt-zstd-bytes", {})
                with tempfile.TemporaryDirectory() as out_str:
                    out_dir = Path(out_str) / "node-jni"
                    with self.assertRaisesRegex(RuntimeError, "zstd"):
                        MOD.restore_r2(client, digest, out_dir)
                    for abi in MOD.ABIS:
                        self.assertFalse((out_dir / abi / MOD.LIBRARY_NAME).exists())

                # Missing ABI (404) must fail closed
                del state.objects[MOD.node_object_key("armeabi-v7a", digest)]
                with tempfile.TemporaryDirectory() as out_str:
                    out_dir = Path(out_str) / "node-jni"
                    with self.assertRaisesRegex(RuntimeError, "HTTP 404"):
                        MOD.restore_r2(client, digest, out_dir)
                    for abi in MOD.ABIS:
                        self.assertFalse((out_dir / abi / MOD.LIBRARY_NAME).exists())
            finally:
                client.close()

    def test_probe_writes_github_output_for_hit_and_miss(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            crates = _write_workspace(root / "repo")
            digest = MOD.compute_node_digest(crates, SAMPLE_SOURCES)
            with _mock_r2_server() as (state, endpoint):
                for abi in MOD.ABIS:
                    state.objects[MOD.node_object_key(abi, digest)] = (200, b"x" * 64, {})
                orig_client_from_env = MOD.client_from_env
                MOD.client_from_env = lambda *, timeout, endpoint_url=None: _make_client(endpoint)
                prev_sources = os.environ.get("SOURCES")
                prev_gh_out = os.environ.get("GITHUB_OUTPUT")
                try:
                    os.environ["SOURCES"] = SAMPLE_SOURCES
                    out_hit = root / "hit.out"
                    os.environ["GITHUB_OUTPUT"] = str(out_hit)
                    self.assertEqual(MOD.main(["probe", "--crates-dir", str(crates)]), 0)
                    self.assertEqual(
                        out_hit.read_text(encoding="ascii").splitlines(),
                        ["r2-hit=true", f"inputs={digest}"],
                    )

                    del state.objects[MOD.node_object_key("arm64-v8a", digest)]
                    out_miss = root / "miss.out"
                    os.environ["GITHUB_OUTPUT"] = str(out_miss)
                    self.assertEqual(MOD.main(["probe", "--crates-dir", str(crates)]), 0)
                    self.assertEqual(
                        out_miss.read_text(encoding="ascii").splitlines(),
                        ["r2-hit=false", "inputs="],
                    )
                finally:
                    MOD.client_from_env = orig_client_from_env
                    if prev_sources is None:
                        os.environ.pop("SOURCES", None)
                    else:
                        os.environ["SOURCES"] = prev_sources
                    if prev_gh_out is None:
                        os.environ.pop("GITHUB_OUTPUT", None)
                    else:
                        os.environ["GITHUB_OUTPUT"] = prev_gh_out


if __name__ == "__main__":
    unittest.main()
