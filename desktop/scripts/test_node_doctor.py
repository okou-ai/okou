"""Exercise the standalone and embedded probes without enrolling a device."""
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
import plistlib
from pathlib import Path
import select
import shutil
import subprocess
import sys
import tempfile
from threading import Event, Thread
import time


class OfflineHostAPI(BaseHTTPRequestHandler):
    # The host registers once. Keep both transports offline so doctor can
    # inspect the running service without contacting real infrastructure.
    screen_enabled = Event()
    screen_removed = Event()

    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        if self.path == "/api/node-tunnel/v3/state":
            state = json.loads(body)
            recording = state["permissions"]["screenRecording"]
            advertised = "node.screen.v2" in state["supportedCapabilities"]
            if recording and advertised:
                self.screen_enabled.set()
            elif self.screen_enabled.is_set() and not recording and not advertised:
                self.screen_removed.set()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(b'{"ok":true,"hostId":"761421e8-1741-43be-9581-e90f45709e0c"}')
            return
        if self.path != "/api/node-tunnel/v3/register":
            self.send_response(503)
            self.end_headers()
            return
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(json.dumps({
            "hostId": "761421e8-1741-43be-9581-e90f45709e0c",
            "endpointId": json.loads(body)["irohTransport"]["endpointId"],
            "v3Channel": "doctor-fixture",
        }).encode())

    def do_HEAD(self):
        self.send_response(200)
        self.end_headers()


@contextmanager
def offline_api():
    with ThreadingHTTPServer(("127.0.0.1", 0), OfflineHostAPI) as server:
        thread = Thread(target=server.serve_forever)
        thread.start()
        try:
            yield f"http://127.0.0.1:{server.server_port}"
        finally:
            server.shutdown()
            thread.join()


def permission_fixture(binary, home, api_url):
    # Keep the packaged binaries intact. Stand-ins model TCC transitions
    # without prompting on a CI runner or locking a real desktop.
    contents = home / "Okou Node.app/Contents"
    tools = contents / "Helpers"
    tools.mkdir(parents=True)
    node = contents / "MacOS/okou-node"
    node.parent.mkdir()
    shutil.copy2(binary, node)
    os.mkfifo(home / "notification")
    screen = tools / "okou-screen"
    screen.write_text("""#!/bin/sh
case "$1" in
  --check-host|--register-host) test ! -f "$HOME/unregistered"; exit $? ;;
  --watch-permissions)
    printf x
    while read -r event; do
      case "$event" in
        revoke) touch "$HOME/revoked" ;;
        grant) rm "$HOME/revoked" ;;
        stop) exit 0 ;;
      esac
      printf x
    done < "$HOME/notification"
    exit ;;
  --diagnose) ;;
  *) exit 1 ;;
esac
recording=false
locked=false
test -f "$HOME/guided" && recording=true
test -f "$HOME/revoked" && recording=false
test -f "$HOME/locked" && locked=true
printf '{"console":true,"accessibility":true,"recording":%s,"locked":%s}' "$recording" "$locked"
""")
    agent = tools / "agent-desktop"
    agent.write_text("""#!/bin/sh
test "$1" = permissions || exit 1
if test "$2" = --guide; then echo requested >> "$HOME/guided"; exit 0; fi
test -f "$HOME/locked" && exit 1
state=denied
test -f "$HOME/guided" && state=granted
printf '{"accessibility":{"state":"granted"},"screen_recording":{"state":"%s"}}' "$state"
""")
    for tool in [agent, screen]:
        tool.chmod(0o700)
    check(node, home, False, api_url, simulate=True)


def check_transitions(node, home, env):
    marker = home / "guided"
    assert not marker.exists(), "Non-interactive checks must not request access"
    location = home / "unregistered"
    location.touch()
    for flags in [[], ["--fix"]]:
        result = subprocess.run([node, "doctor", *flags], env=env, capture_output=True,
                                stdin=subprocess.DEVNULL, timeout=25, text=True)
        assert "Application location" in result.stdout, result
        assert "Permission setup" not in result.stdout
    location.unlink()
    master, slave = os.openpty()
    try:
        os.write(master, b"y\n\n")
        with subprocess.Popen([node, "doctor", "--fix"], env=env, stdin=slave, stdout=slave) as process:
            try:
                output = b""
                while b"node.screen.v2 enabled locally" not in output:
                    assert select.select([master], [], [], 10)[0], output
                    output += os.read(master, 4096)
                assert b"Enable Okou Node.app under Screen & System Audio Recording" in output, output
                assert b"System Audio Recording Only" in output, output
                assert b"press Return to recheck" in output, output
                assert process.wait(timeout=5) == 1  # offline fixture
            finally:
                if process.poll() is None:
                    process.kill()
        assert marker.read_text() == "requested\n"
    finally:
        os.close(slave)
        os.close(master)
    for locked in [False, True, False]:
        flag = home / "locked"
        if locked:
            flag.touch()
        elif flag.exists():
            flag.unlink()
        result = subprocess.run(
            [node, "doctor", "--fix"], env=env, capture_output=True,
            stdin=subprocess.DEVNULL, timeout=25, text=True,
        )
        print(result.stdout, flush=True)
        assert result.returncode == 1
        assert "node.screen.v2 enabled locally" in result.stdout
        assert "Screen Recording granted" in result.stdout
        assert "System Audio Recording Only" not in result.stdout
        assert ("Screen locked" in result.stdout) == locked
        assert "Missing." not in result.stdout
        assert marker.read_text() == "requested\n"


def check(node, home, embedded, api_url, simulate=False):
    config = home / ".config/okou/node.json"
    env = {"HOME": str(home), "PATH": "/usr/bin:/bin"}
    if embedded:
        (home / "Library/Caches").mkdir(parents=True)
        args = ["desktop", "--api-url", api_url, "--app-version", "test"]
        endpoint = home / "Library/Caches/ai.okou.desktop.doctor"
    else:
        config.parent.mkdir(parents=True)
        config.write_text(json.dumps({
            "apiUrl": api_url, "installationId": "doctor-fixture",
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
                    if simulate:
                        assert "local interactive terminal" in result.stdout
                        assert "Review Okou Node.app" in result.stdout
                    if "Accessibility and Screen Recording granted" in result.stdout:
                        assert ("node.screen.v2 enabled locally" in result.stdout) == (not embedded)
                    else:
                        assert "ACTION" in result.stdout
                else:
                    assert "No graphical session" in result.stdout
            if simulate:
                check_transitions(node, home, env)
                assert OfflineHostAPI.screen_enabled.wait(10), "doctor grant was not published"
                # A passive notification must withdraw capture without another doctor call.
                descriptor = os.open(home / "notification", os.O_RDWR | os.O_NONBLOCK)
                try:
                    os.write(descriptor, b"revoke\n")
                    assert OfflineHostAPI.screen_removed.wait(10), "revocation was not published"
                    OfflineHostAPI.screen_enabled.clear()
                    os.write(descriptor, b"grant\n")
                    assert OfflineHostAPI.screen_enabled.wait(10), "grant was not published"
                    OfflineHostAPI.screen_removed.clear()
                    os.write(descriptor, b"stop\n")
                    assert OfflineHostAPI.screen_removed.wait(10), "observer loss left capture enabled"
                    result = subprocess.run(
                        [node, "doctor", "--fix"], env=env, capture_output=True,
                        stdin=subprocess.DEVNULL, timeout=25, text=True,
                    )
                    assert "Cannot monitor macOS privacy changes" in result.stdout, result
                finally:
                    os.close(descriptor)
        finally:
            host.terminate()
            try:
                host.wait(timeout=5)
            except subprocess.TimeoutExpired:
                host.kill()


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(dir="/tmp") as directory, offline_api() as url:
        if sys.platform == "darwin":
            contents = Path(sys.argv[1]).resolve().parents[1]
            info = plistlib.loads((contents / "Info.plist").read_bytes())
            assert info["CFBundleIdentifier"].startswith("ai.okou.node.preview.")
            helper = contents / "Helpers/okou-screen"
            for flag in ["--register-host", "--check-host"]:
                subprocess.run([helper, flag], check=True, timeout=10)
            # The observer is passive and bound to the parent's lifetime.
            with subprocess.Popen([helper, "--watch-permissions"], stdin=subprocess.PIPE,
                                  stdout=subprocess.PIPE) as observer:
                try:
                    assert select.select([observer.stdout], [], [], 10)[0]
                    assert observer.stdout.read(1) == bytes([1])
                    observer.stdin.close()
                    assert observer.wait(timeout=5) == 0
                finally:
                    if observer.poll() is None:
                        observer.kill()
            permission_fixture(Path(sys.argv[1]).resolve(), Path(directory) / "fixture", url)
        if len(sys.argv) > 2:
            check(Path(sys.argv[2]).resolve(), Path(directory) / "embedded", True, url)
        check(Path(sys.argv[1]).resolve(), Path(directory) / "standalone", False, url)
