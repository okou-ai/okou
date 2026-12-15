"""Exercise the standalone and embedded probes without enrolling a device."""
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import time


def check(node, home, embedded):
    config = home / ".config/okou/node.json"
    env = {"HOME": str(home), "PATH": "/usr/bin:/bin"}
    if embedded:
        (home / "Library/Caches").mkdir(parents=True)
        args = ["desktop", "--api-url", "http://127.0.0.1:1", "--app-version", "test"]
        endpoint = home / "Library/Caches/ai.okou.desktop.doctor"
    else:
        config.parent.mkdir(parents=True)
        config.write_text(json.dumps({
            "apiUrl": "http://127.0.0.1:1", "installationId": "doctor-fixture",
            "hostCredential": "local-fixture",
        }))
        config.chmod(0o644)
        args = ["run"]
        endpoint = config.with_suffix(".json.doctor")
    with subprocess.Popen([node, *args], stdin=subprocess.PIPE, env=env) as host:
        try:
            deadline = time.monotonic() + 12
            while not endpoint.is_socket():
                if host.poll() is not None or time.monotonic() > deadline:
                    raise RuntimeError("No diagnostic socket")
                time.sleep(0.05)
            for flags in [[], ["--fix"], ["--fix"]]:
                result = subprocess.run(
                    [node, "doctor", *flags], env=env, capture_output=True,
                    stdin=subprocess.DEVNULL, timeout=25, text=True,
                )
                print(result.stdout, flush=True)
                assert result.returncode == 1, result
                assert "local-fixture" not in result.stdout
                assert ("Okou.app (embedded)" if embedded else "Standalone okou-node") in result.stdout
                if not embedded:
                    assert config.stat().st_mode & 0o777 == (0o600 if flags else 0o644)
                if sys.platform == "darwin":
                    assert "Cannot check screen permissions" not in result.stdout
                    assert "Permission probe failed" not in result.stdout
                    if "Accessibility and Screen Recording granted" in result.stdout:
                        assert ("node.screen.v2 enabled locally" in result.stdout) == (not embedded)
                    else:
                        assert "ACTION" in result.stdout
                else:
                    assert "No graphical session" in result.stdout
        finally:
            host.terminate()
            try:
                host.wait(timeout=5)
            except subprocess.TimeoutExpired:
                host.kill()


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(dir="/tmp") as directory:
        if len(sys.argv) > 2:
            check(Path(sys.argv[2]).resolve(), Path(directory) / "embedded", True)
        check(Path(sys.argv[1]).resolve(), Path(directory) / "standalone", False)
