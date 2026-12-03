from __future__ import annotations

import hashlib
import http.client
import io
import os
import py_compile
import subprocess
import sys
import urllib.error
from collections.abc import Iterable
from email.message import Message
from pathlib import Path

import pytest

from scripts import update_x_tlds
from tests.threaded_http_test_server import ThreadedHttpTestServer
from usage.providers.connectors.x_tlds import IANA_TLD_VERSION, IANA_TLDS

_ADDON_ROOT = Path(__file__).resolve().parents[1]
_UPDATE_SCRIPT = _ADDON_ROOT / "scripts" / "update-x-tlds.py"
_CLI_TIMEOUT_SECONDS = 30
_EXPECTED_IANA_TLD_VERSION = "2026080300"
_EXPECTED_IANA_TLD_COUNT = 1438
_EXPECTED_IANA_TLD_SHA256 = "28ba34fb719527e5f83f3d35998b811fcfd8e0af46fbb3670032ec910f1c528c"


class _FailingOpener:
    def open(self, request: object, timeout: int) -> None:
        raise urllib.error.URLError("dns failed")


class _HttpErrorOpener:
    def open(self, request: object, timeout: int) -> None:
        raise urllib.error.HTTPError(
            update_x_tlds.SOURCE_URL,
            503,
            "Service Unavailable",
            Message(),
            io.BytesIO(b""),
        )


class _ReadFailureResponse:
    status = update_x_tlds.HTTPStatus.OK

    def __enter__(self) -> _ReadFailureResponse:
        return self

    def __exit__(self, exc_type: object, exc: object, traceback: object) -> None:
        return None

    def read(self, amount: int) -> bytes:
        raise http.client.IncompleteRead(b"partial")


class _ReadFailureOpener:
    def open(self, request: object, timeout: int) -> _ReadFailureResponse:
        return _ReadFailureResponse()


class _InvalidUtf8Response:
    status = update_x_tlds.HTTPStatus.OK
    length = None

    def __enter__(self) -> _InvalidUtf8Response:
        return self

    def __exit__(self, exc_type: object, exc: object, traceback: object) -> None:
        return None

    def read(self, amount: int) -> bytes:
        return b"\xff"


class _InvalidUtf8Opener:
    def open(self, request: object, timeout: int) -> _InvalidUtf8Response:
        return _InvalidUtf8Response()


class _BodyResponse:
    status = update_x_tlds.HTTPStatus.OK

    def __init__(self, body: bytes, *, declared_length: int | None = None) -> None:
        self._body = io.BytesIO(body)
        self.length = declared_length
        self.read_amounts: list[int] = []

    def __enter__(self) -> _BodyResponse:
        return self

    def __exit__(self, exc_type: object, exc: object, traceback: object) -> None:
        return None

    def read(self, amount: int) -> bytes:
        self.read_amounts.append(amount)
        body = self._body.read(amount)
        if self.length is not None:
            self.length -= len(body)
        return body


class _BodyOpener:
    def __init__(self, response: _BodyResponse) -> None:
        self._response = response

    def open(self, request: object, timeout: int) -> _BodyResponse:
        return self._response


class _FailingWriteTemporaryFile:
    def __init__(self, path: Path) -> None:
        self.name = str(path)

    def __enter__(self) -> _FailingWriteTemporaryFile:
        return self

    def __exit__(self, exc_type: object, exc: object, traceback: object) -> None:
        return None

    def write(self, contents: str) -> None:
        raise OSError("simulated temporary write failure")


def _build_failing_opener(*handlers: object) -> _FailingOpener:
    return _FailingOpener()


def _build_http_error_opener(*handlers: object) -> _HttpErrorOpener:
    return _HttpErrorOpener()


def _build_read_failure_opener(*handlers: object) -> _ReadFailureOpener:
    return _ReadFailureOpener()


def _build_invalid_utf8_opener(*handlers: object) -> _InvalidUtf8Opener:
    return _InvalidUtf8Opener()


def _source_text(version: str, tlds: Iterable[str]) -> str:
    return f"# Version {version}, Last Updated test\n" + "\n".join(sorted(tlds)) + "\n"


def _source_body_at_limit() -> bytes:
    prefix = b"# Version 1, Last Updated test\nCOM\n#"
    suffix = b"\n"
    padding_size = update_x_tlds.MAX_SOURCE_BYTES - len(prefix) - len(suffix)
    return prefix + b"x" * padding_size + suffix


def _write_generated_snapshot(path: Path) -> None:
    path.write_text(
        update_x_tlds.render_module(IANA_TLD_VERSION, tuple(sorted(IANA_TLDS))),
        encoding="utf-8",
    )


def _prepare_update_cli(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> tuple[Path, str]:
    source = tmp_path / "tlds.txt"
    source.write_text("# Version 1, Last Updated test\nCOM\nORG\n", encoding="utf-8")
    output = tmp_path / "x_tlds.py"
    original = "# existing generated snapshot\n"
    output.write_text(original, encoding="utf-8")
    monkeypatch.setattr(sys, "argv", [str(_UPDATE_SCRIPT), "--source-file", str(source)])
    monkeypatch.setattr(update_x_tlds, "OUTPUT_PATH", output)
    return output, original


def _run_update_script(*args: str) -> subprocess.CompletedProcess[str]:
    command = [sys.executable, str(_UPDATE_SCRIPT), *args]

    # Trusted workspace tooling with constant argv; no user-controlled shell input.
    return subprocess.run(  # noqa: S603
        command,
        text=True,
        capture_output=True,
        check=False,
        timeout=_CLI_TIMEOUT_SECONDS,
    )


def test_parse_source_normalizes_sorts_and_deduplicates_tlds():
    version, tlds = update_x_tlds.parse_source(
        "# Version 2026010100, Last Updated Wed Jan  1 00:00:00 2026 UTC\nORG\nCOM\ncom\nNET\n"
    )

    assert version == "2026010100"
    assert tlds == ("com", "net", "org")


def test_parse_source_rejects_empty_source():
    with pytest.raises(ValueError, match="empty"):
        update_x_tlds.parse_source("")


def test_parse_source_rejects_missing_version_header():
    with pytest.raises(ValueError, match="version header"):
        update_x_tlds.parse_source("COM\nORG\n")


def test_parse_source_rejects_non_ascii_tld():
    with pytest.raises(ValueError, match="not ASCII"):
        update_x_tlds.parse_source("# Version 1, Last Updated x\nCAFÉ\n")


@pytest.mark.parametrize("bad_tld", ["foo bar", "-foo", "foo-", "foo.bar"])
def test_parse_source_rejects_invalid_tld_syntax(bad_tld):
    with pytest.raises(ValueError, match="invalid syntax"):
        update_x_tlds.parse_source(f"# Version 1, Last Updated x\n{bad_tld}\n")


def test_parse_source_rejects_source_without_tld_entries():
    with pytest.raises(ValueError, match="no TLD entries"):
        update_x_tlds.parse_source("# Version 1, Last Updated x\n# only comments\n   \n")


def test_update_generated_reads_source_file_and_writes_rendered_module(tmp_path, monkeypatch):
    source = tmp_path / "tlds.txt"
    source.write_text(
        "# Version 1, Last Updated x\nCOM\nORG\n",
        encoding="utf-8",
    )
    output = tmp_path / "x_tlds.py"
    monkeypatch.setattr(update_x_tlds, "OUTPUT_PATH", output)

    assert update_x_tlds.update_generated(source) == 0

    rendered = output.read_text(encoding="utf-8")
    assert 'IANA_TLD_VERSION = "1"' in rendered
    assert '        "com",' in rendered
    assert '        "org",' in rendered


def test_update_generated_rejects_malformed_source_without_replacing_output(tmp_path, monkeypatch):
    source = tmp_path / "tlds.txt"
    source.write_text("COM\nORG\n", encoding="utf-8")
    output = tmp_path / "x_tlds.py"
    original = "# existing generated snapshot\n"
    output.write_text(original, encoding="utf-8")
    monkeypatch.setattr(update_x_tlds, "OUTPUT_PATH", output)

    with pytest.raises(ValueError, match="version header"):
        update_x_tlds.update_generated(source)

    assert output.read_text(encoding="utf-8") == original


def test_update_generated_accepts_network_source_at_limit(tmp_path, monkeypatch):
    response = _BodyResponse(_source_body_at_limit())
    opener = _BodyOpener(response)
    output = tmp_path / "x_tlds.py"
    monkeypatch.setattr(update_x_tlds, "OUTPUT_PATH", output)
    monkeypatch.setattr(
        update_x_tlds.urllib.request,
        "build_opener",
        lambda *handlers: opener,
    )

    assert update_x_tlds.update_generated(None) == 0

    assert response.read_amounts == [update_x_tlds.MAX_SOURCE_BYTES + 1]
    assert output.read_text(encoding="utf-8") == update_x_tlds.render_module("1", ("com",))


def test_update_generated_rejects_oversized_network_source_without_replacing_output(
    tmp_path, monkeypatch
):
    response = _BodyResponse(_source_body_at_limit() + b"x")
    opener = _BodyOpener(response)
    output = tmp_path / "x_tlds.py"
    original = "# existing generated snapshot\n"
    output.write_text(original, encoding="utf-8")
    monkeypatch.setattr(update_x_tlds, "OUTPUT_PATH", output)
    monkeypatch.setattr(
        update_x_tlds.urllib.request,
        "build_opener",
        lambda *handlers: opener,
    )

    with pytest.raises(
        update_x_tlds.TldFetchError,
        match=rf"response body exceeds {update_x_tlds.MAX_SOURCE_BYTES} bytes",
    ):
        update_x_tlds.update_generated(None)

    assert response.read_amounts == [update_x_tlds.MAX_SOURCE_BYTES + 1]
    assert output.read_text(encoding="utf-8") == original


def test_update_generated_rejects_truncated_network_source_without_replacing_output(
    tmp_path, monkeypatch
):
    body = b"# Version 1, Last Updated test\nCOM\n"
    response = _BodyResponse(body, declared_length=len(body) + 1)
    opener = _BodyOpener(response)
    output = tmp_path / "x_tlds.py"
    original = "# existing generated snapshot\n"
    output.write_text(original, encoding="utf-8")
    monkeypatch.setattr(update_x_tlds, "OUTPUT_PATH", output)
    monkeypatch.setattr(
        update_x_tlds.urllib.request,
        "build_opener",
        lambda *handlers: opener,
    )

    with pytest.raises(update_x_tlds.TldFetchError, match="IncompleteRead"):
        update_x_tlds.update_generated(None)

    assert response.read_amounts == [update_x_tlds.MAX_SOURCE_BYTES + 1]
    assert output.read_text(encoding="utf-8") == original


def test_fetch_source_reports_url_error_as_fetch_error(monkeypatch):
    monkeypatch.setattr(update_x_tlds.urllib.request, "build_opener", _build_failing_opener)

    with pytest.raises(update_x_tlds.TldFetchError) as exc_info:
        update_x_tlds.fetch_source()

    message = str(exc_info.value)
    assert f"failed to fetch {update_x_tlds.SOURCE_URL}:" in message
    assert "dns failed" in message


def test_fetch_source_preserves_http_error_status_message(monkeypatch):
    monkeypatch.setattr(update_x_tlds.urllib.request, "build_opener", _build_http_error_opener)

    with pytest.raises(update_x_tlds.TldFetchError) as exc_info:
        update_x_tlds.fetch_source()

    assert str(exc_info.value) == f"failed to fetch {update_x_tlds.SOURCE_URL}: HTTP 503"


def test_fetch_source_rejects_cross_origin_redirect_without_requesting_target(monkeypatch):
    server = ThreadedHttpTestServer[str](
        request_factory=lambda _method, path, _headers, _body: path,
        default_status=500,
        thread_name="x-tld-redirect-test-server",
    )
    server.queue_response(
        302,
        headers=(("Location", "https://unexpected.example/TLD/tlds-alpha-by-domain.txt"),),
    )

    with server.run():
        monkeypatch.setattr(
            update_x_tlds,
            "SOURCE_URL",
            f"{server.api_url}{update_x_tlds.SOURCE_PATH}",
        )

        with pytest.raises(update_x_tlds.TldFetchError, match=r"HTTP 302"):
            update_x_tlds.fetch_source()

    assert server.requests == (update_x_tlds.SOURCE_PATH,)


def test_fetch_source_reports_response_read_failure_as_fetch_error(monkeypatch):
    monkeypatch.setattr(update_x_tlds.urllib.request, "build_opener", _build_read_failure_opener)

    with pytest.raises(update_x_tlds.TldFetchError) as exc_info:
        update_x_tlds.fetch_source()

    message = str(exc_info.value)
    assert f"failed to fetch {update_x_tlds.SOURCE_URL}:" in message
    assert "IncompleteRead" in message


def test_fetch_source_reports_invalid_utf8_body_as_fetch_error(monkeypatch):
    monkeypatch.setattr(update_x_tlds.urllib.request, "build_opener", _build_invalid_utf8_opener)

    with pytest.raises(update_x_tlds.TldFetchError) as exc_info:
        update_x_tlds.fetch_source()

    message = str(exc_info.value)
    assert f"failed to fetch {update_x_tlds.SOURCE_URL}:" in message
    assert "invalid UTF-8" in message


def test_default_update_cli_reports_fetch_failure_without_replacing_output(
    tmp_path, monkeypatch, capsys
):
    output = tmp_path / "x_tlds.py"
    original = "# existing generated snapshot\n"
    output.write_text(original, encoding="utf-8")
    monkeypatch.setattr(sys, "argv", [str(_UPDATE_SCRIPT)])
    monkeypatch.setattr(update_x_tlds, "OUTPUT_PATH", output)
    monkeypatch.setattr(update_x_tlds.urllib.request, "build_opener", _build_failing_opener)

    assert update_x_tlds.main() == 1

    captured = capsys.readouterr()
    assert captured.out == ""
    assert f"failed to fetch {update_x_tlds.SOURCE_URL}:" in captured.err
    assert "dns failed" in captured.err
    assert "Traceback" not in captured.err
    assert output.read_text(encoding="utf-8") == original


def test_default_update_cli_rejects_partial_content_without_replacing_output(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    output = tmp_path / "x_tlds.py"
    original = update_x_tlds.render_module("1", ("com", "org")).encode("utf-8")
    output.write_bytes(original)
    monkeypatch.setattr(sys, "argv", [str(_UPDATE_SCRIPT)])
    monkeypatch.setattr(update_x_tlds, "OUTPUT_PATH", output)

    body = _source_text("1", ("COM",)).encode("utf-8")
    total_length = len(body) + len(b"ORG\n")
    server = ThreadedHttpTestServer[str](
        request_factory=lambda _method, path, _headers, _body: path,
        default_status=500,
        thread_name="x-tld-partial-content-test-server",
    )
    server.queue_response(
        206,
        body=body,
        headers=(("Content-Range", f"bytes 0-{len(body) - 1}/{total_length}"),),
    )

    with server.run():
        monkeypatch.setattr(
            update_x_tlds,
            "SOURCE_URL",
            f"{server.api_url}{update_x_tlds.SOURCE_PATH}",
        )
        exit_code = update_x_tlds.main()

    assert exit_code == 1
    assert "HTTP 206" in capsys.readouterr().err
    assert output.read_bytes() == original


def test_update_cli_reports_malformed_source_without_replacing_output(
    tmp_path, monkeypatch, capsys
):
    source = tmp_path / "tlds.txt"
    source.write_text("COM\nORG\n", encoding="utf-8")
    output = tmp_path / "x_tlds.py"
    original = "# existing generated snapshot\n"
    output.write_text(original, encoding="utf-8")
    monkeypatch.setattr(sys, "argv", [str(_UPDATE_SCRIPT), "--source-file", str(source)])
    monkeypatch.setattr(update_x_tlds, "OUTPUT_PATH", output)

    assert update_x_tlds.main() == 1

    captured = capsys.readouterr()
    assert captured.out == ""
    assert "IANA TLD source is missing the version header" in captured.err
    assert "Traceback" not in captured.err
    assert output.read_text(encoding="utf-8") == original


def test_update_script_reports_malformed_source_without_traceback(tmp_path):
    source = tmp_path / "tlds.txt"
    source.write_text("COM\nORG\n", encoding="utf-8")

    completed = _run_update_script("--source-file", str(source))

    assert completed.returncode == 1
    assert completed.stdout == ""
    assert "IANA TLD source is missing the version header" in completed.stderr
    assert "Traceback" not in completed.stderr


def test_update_cli_reports_invalid_utf8_source_without_replacing_output(
    tmp_path, monkeypatch, capsys
):
    source = tmp_path / "tlds.txt"
    source.write_bytes(b"\xff")
    output = tmp_path / "x_tlds.py"
    original = "# existing generated snapshot\n"
    output.write_text(original, encoding="utf-8")
    monkeypatch.setattr(sys, "argv", [str(_UPDATE_SCRIPT), "--source-file", str(source)])
    monkeypatch.setattr(update_x_tlds, "OUTPUT_PATH", output)

    assert update_x_tlds.main() == 1

    captured = capsys.readouterr()
    assert captured.out == ""
    assert str(source) in captured.err
    assert "invalid UTF-8" in captured.err
    assert "Traceback" not in captured.err
    assert output.read_text(encoding="utf-8") == original


def test_update_cli_reports_missing_source_file_without_replacing_output(
    tmp_path, monkeypatch, capsys
):
    source = tmp_path / "missing-tlds.txt"
    output = tmp_path / "x_tlds.py"
    original = "# existing generated snapshot\n"
    output.write_text(original, encoding="utf-8")
    monkeypatch.setattr(sys, "argv", [str(_UPDATE_SCRIPT), "--source-file", str(source)])
    monkeypatch.setattr(update_x_tlds, "OUTPUT_PATH", output)

    assert update_x_tlds.main() == 1

    captured = capsys.readouterr()
    assert captured.out == ""
    assert str(source) in captured.err
    assert "failed to read IANA TLD source file" in captured.err
    assert "Traceback" not in captured.err
    assert output.read_text(encoding="utf-8") == original


def test_update_cli_reports_temporary_file_creation_failure(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    output, original = _prepare_update_cli(tmp_path, monkeypatch)

    def fail_create(*args: object, **kwargs: object) -> None:
        raise OSError("simulated temporary file creation failure")

    monkeypatch.setattr(update_x_tlds.tempfile, "NamedTemporaryFile", fail_create)

    assert update_x_tlds.main() == 1

    captured = capsys.readouterr()
    assert captured.out == ""
    assert captured.err == (
        f"failed to write generated IANA TLD snapshot {output}: "
        "simulated temporary file creation failure\n"
    )
    assert "Traceback" not in captured.err
    assert output.read_text(encoding="utf-8") == original
    assert list(tmp_path.glob(f".{output.name}.*.tmp")) == []


def test_update_cli_reports_temporary_file_write_failure_and_removes_staged_file(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    output, original = _prepare_update_cli(tmp_path, monkeypatch)
    staged = tmp_path / f".{output.name}.injected.tmp"
    staged.touch()
    failing_file = _FailingWriteTemporaryFile(staged)

    def open_failing_file(*args: object, **kwargs: object) -> _FailingWriteTemporaryFile:
        return failing_file

    monkeypatch.setattr(update_x_tlds.tempfile, "NamedTemporaryFile", open_failing_file)

    assert update_x_tlds.main() == 1

    captured = capsys.readouterr()
    assert captured.out == ""
    assert captured.err == (
        f"failed to write generated IANA TLD snapshot {output}: simulated temporary write failure\n"
    )
    assert "Traceback" not in captured.err
    assert output.read_text(encoding="utf-8") == original
    assert not staged.exists()


def test_update_cli_reports_replace_failure_and_removes_staged_file(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    output, original = _prepare_update_cli(tmp_path, monkeypatch)

    def fail_replace(path: Path, target: Path) -> None:
        raise OSError("simulated atomic replace failure")

    monkeypatch.setattr(Path, "replace", fail_replace)

    assert update_x_tlds.main() == 1

    captured = capsys.readouterr()
    assert captured.out == ""
    assert captured.err == (
        f"failed to write generated IANA TLD snapshot {output}: simulated atomic replace failure\n"
    )
    assert "Traceback" not in captured.err
    assert output.read_text(encoding="utf-8") == original
    assert list(tmp_path.glob(f".{output.name}.*.tmp")) == []


def test_update_cli_preserves_replace_failure_when_staged_file_cleanup_fails(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    output, original = _prepare_update_cli(tmp_path, monkeypatch)

    def fail_replace(path: Path, target: Path) -> None:
        raise OSError("simulated atomic replace failure")

    def fail_unlink(path: Path, missing_ok: bool = False) -> None:
        raise OSError("simulated temporary file cleanup failure")

    monkeypatch.setattr(Path, "replace", fail_replace)
    monkeypatch.setattr(Path, "unlink", fail_unlink)

    assert update_x_tlds.main() == 1

    captured = capsys.readouterr()
    staged_files = list(tmp_path.glob(f".{output.name}.*.tmp"))
    assert len(staged_files) == 1
    assert captured.out == ""
    assert captured.err == (
        f"failed to write generated IANA TLD snapshot {output}: "
        "simulated atomic replace failure; "
        f"failed to remove temporary file {staged_files[0]}: "
        "simulated temporary file cleanup failure\n"
    )
    assert "Traceback" not in captured.err
    assert output.read_text(encoding="utf-8") == original


def test_snapshot_matches_pinned_integrity():
    snapshot_payload = "\n".join(sorted(IANA_TLDS)).encode("ascii")

    assert IANA_TLD_VERSION == _EXPECTED_IANA_TLD_VERSION
    assert len(IANA_TLDS) == _EXPECTED_IANA_TLD_COUNT
    assert hashlib.sha256(snapshot_payload).hexdigest() == _EXPECTED_IANA_TLD_SHA256


def test_check_cli_ignores_stale_timestamp_bytecode(tmp_path, monkeypatch, capsys):
    output = tmp_path / "x_tlds.py"
    initial = update_x_tlds.render_module("111", ("aaa",))
    updated = update_x_tlds.render_module("222", ("bbb",))
    timestamp_ns = 1_700_000_000_000_000_000

    assert len(initial.encode()) == len(updated.encode())

    output.write_text(initial, encoding="utf-8")
    os.utime(output, ns=(timestamp_ns, timestamp_ns))
    bytecode = py_compile.compile(
        str(output),
        doraise=True,
        invalidation_mode=py_compile.PycInvalidationMode.TIMESTAMP,
    )
    assert bytecode is not None
    assert Path(bytecode).is_file()

    output.write_text(updated, encoding="utf-8")
    os.utime(output, ns=(timestamp_ns, timestamp_ns))
    monkeypatch.setattr(update_x_tlds, "OUTPUT_PATH", output)
    monkeypatch.setattr(sys, "argv", [str(_UPDATE_SCRIPT), "--check"])

    assert update_x_tlds.main() == 0

    captured = capsys.readouterr()
    assert captured.out == f"{output} is canonical for IANA TLD version 222\n"
    assert captured.err == ""


def test_check_cli_reports_noncanonical_snapshot(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    output = tmp_path / "x_tlds.py"
    noncanonical = "# manually edited\n" + update_x_tlds.render_module("111", ("aaa",))
    output.write_text(noncanonical, encoding="utf-8")
    monkeypatch.setattr(update_x_tlds, "OUTPUT_PATH", output)
    monkeypatch.setattr(sys, "argv", [str(_UPDATE_SCRIPT), "--check"])

    assert update_x_tlds.main() == 1

    captured = capsys.readouterr()
    assert captured.out == ""
    assert captured.err.startswith(f"{output} is not canonical\n")
    assert f"--- {output}\n" in captured.err
    assert f"+++ {output} (expected)\n" in captured.err
    assert "-# manually edited\n" in captured.err
    assert output.read_text(encoding="utf-8") == noncanonical


def test_compare_snapshot_to_source_accepts_version_only_drift():
    source_version = "9999999999"

    comparison = update_x_tlds.compare_snapshot_to_source(_source_text(source_version, IANA_TLDS))

    assert comparison.checked_version == IANA_TLD_VERSION
    assert comparison.source_version == source_version
    assert comparison.checked_count == len(IANA_TLDS)
    assert comparison.source_count == len(IANA_TLDS)
    assert not comparison.has_set_drift
    assert comparison.has_version_drift
    assert comparison.added == ()
    assert comparison.removed == ()


def test_compare_snapshot_to_source_reports_added_tlds():
    added_tld = "zzexampletest"
    source_tlds = set(IANA_TLDS)
    source_tlds.add(added_tld)

    comparison = update_x_tlds.compare_snapshot_to_source(
        _source_text(IANA_TLD_VERSION, source_tlds)
    )

    assert added_tld not in IANA_TLDS
    assert comparison.has_set_drift
    assert comparison.added == (added_tld,)
    assert comparison.removed == ()


def test_compare_snapshot_to_source_reports_removed_tlds():
    removed_tld = "com"
    source_tlds = set(IANA_TLDS)
    source_tlds.remove(removed_tld)

    comparison = update_x_tlds.compare_snapshot_to_source(
        _source_text(IANA_TLD_VERSION, source_tlds)
    )

    assert comparison.has_set_drift
    assert comparison.added == ()
    assert comparison.removed == (removed_tld,)


def test_check_generated_cli_accepts_checked_in_snapshot():
    completed = _run_update_script("--check")

    assert completed.returncode == 0, (
        f"{_UPDATE_SCRIPT} --check failed with exit code {completed.returncode}.\n\n"
        f"stdout:\n{completed.stdout}\n\n"
        f"stderr:\n{completed.stderr}"
    )


def test_check_source_cli_accepts_version_only_drift(tmp_path):
    source_version = "9999999999"
    source = tmp_path / "tlds.txt"
    source.write_text(_source_text(source_version, IANA_TLDS), encoding="utf-8")

    completed = _run_update_script("--check-source", "--source-file", str(source))

    assert completed.returncode == 0, (
        f"{_UPDATE_SCRIPT} --check-source failed with exit code {completed.returncode}.\n\n"
        f"stdout:\n{completed.stdout}\n\n"
        f"stderr:\n{completed.stderr}"
    )
    assert f"checked-in IANA TLD version {IANA_TLD_VERSION}" in completed.stdout
    assert f"source IANA TLD version {source_version}" in completed.stdout
    assert "version differs, but the TLD set is unchanged" in completed.stdout


def test_check_source_cli_reports_set_drift(tmp_path):
    added_tld = "zzexampletest"
    removed_tld = "com"
    source_tlds = set(IANA_TLDS)
    source_tlds.add(added_tld)
    source_tlds.remove(removed_tld)
    source = tmp_path / "tlds.txt"
    source.write_text(_source_text(IANA_TLD_VERSION, source_tlds), encoding="utf-8")

    completed = _run_update_script("--check-source", "--source-file", str(source))

    assert completed.returncode == 1
    assert f"checked-in IANA TLD version {IANA_TLD_VERSION}" in completed.stdout
    assert f"source IANA TLD version {IANA_TLD_VERSION}" in completed.stdout
    assert "IANA TLD set drift detected" in completed.stderr
    assert f"added: {added_tld}" in completed.stderr
    assert f"removed: {removed_tld}" in completed.stderr


def test_check_source_cli_reports_malformed_source_without_traceback(tmp_path, monkeypatch, capsys):
    source = tmp_path / "tlds.txt"
    source.write_text("COM\nORG\n", encoding="utf-8")
    output = tmp_path / "x_tlds.py"
    _write_generated_snapshot(output)
    monkeypatch.setattr(
        sys,
        "argv",
        [str(_UPDATE_SCRIPT), "--check-source", "--source-file", str(source)],
    )
    monkeypatch.setattr(update_x_tlds, "OUTPUT_PATH", output)

    assert update_x_tlds.main() == 1

    captured = capsys.readouterr()
    assert captured.out == ""
    assert "IANA TLD source is missing the version header" in captured.err
    assert "Traceback" not in captured.err


def test_check_source_cli_reports_invalid_utf8_source_without_traceback(
    tmp_path, monkeypatch, capsys
):
    source = tmp_path / "tlds.txt"
    source.write_bytes(b"\xff")
    output = tmp_path / "x_tlds.py"
    _write_generated_snapshot(output)
    monkeypatch.setattr(
        sys,
        "argv",
        [str(_UPDATE_SCRIPT), "--check-source", "--source-file", str(source)],
    )
    monkeypatch.setattr(update_x_tlds, "OUTPUT_PATH", output)

    assert update_x_tlds.main() == 1

    captured = capsys.readouterr()
    assert captured.out == ""
    assert str(source) in captured.err
    assert "invalid UTF-8" in captured.err
    assert "Traceback" not in captured.err


def test_check_source_cli_reports_missing_source_file_without_traceback(
    tmp_path, monkeypatch, capsys
):
    source = tmp_path / "missing-tlds.txt"
    output = tmp_path / "x_tlds.py"
    _write_generated_snapshot(output)
    monkeypatch.setattr(
        sys,
        "argv",
        [str(_UPDATE_SCRIPT), "--check-source", "--source-file", str(source)],
    )
    monkeypatch.setattr(update_x_tlds, "OUTPUT_PATH", output)

    assert update_x_tlds.main() == 1

    captured = capsys.readouterr()
    assert captured.out == ""
    assert str(source) in captured.err
    assert "failed to read IANA TLD source file" in captured.err
    assert "Traceback" not in captured.err


def test_check_source_cli_does_not_hide_invalid_generated_snapshot(tmp_path, monkeypatch):
    source = tmp_path / "tlds.txt"
    source.write_text(_source_text("1", {"com"}), encoding="utf-8")
    output = tmp_path / "x_tlds.py"
    output.write_text(
        'IANA_TLD_VERSION = ""\nIANA_TLDS = frozenset({"com"})\n',
        encoding="utf-8",
    )
    monkeypatch.setattr(
        sys,
        "argv",
        [str(_UPDATE_SCRIPT), "--check-source", "--source-file", str(source)],
    )
    monkeypatch.setattr(update_x_tlds, "OUTPUT_PATH", output)

    with pytest.raises(ValueError, match="invalid IANA_TLD_VERSION"):
        update_x_tlds.main()


def test_check_source_cli_requires_source_file():
    completed = _run_update_script("--check-source")

    assert completed.returncode != 0
    assert "--check-source requires --source-file" in completed.stderr
