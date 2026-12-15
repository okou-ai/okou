"""Invoked by okou-node install via sudo. Only the system files need root."""

import json
import os
import stat
import subprocess
import sys
import tempfile
from pathlib import Path

UNITS = Path("/etc/systemd/system")
HELPER = Path("/usr/local/libexec/okou-gdm-screen.py")
SOCKET = "okou-gdm-screen.socket"
SERVICE = "okou-gdm-screen@.service"


def install_file(path, data):
    path.parent.mkdir(mode=0o755, parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=path.parent) as directory:
        tmp = Path(directory) / path.name
        tmp.write_text(data)
        tmp.chmod(0o644)
        os.replace(tmp, path)


def main():
    uid = int(os.environ["SUDO_UID"])
    if uid <= 0 or os.geteuid() != 0:
        sys.exit("Run okou-node install as the enrolled user.")
    helper, service, socket = json.load(sys.stdin)
    socket = socket.replace("[Socket]", f"[Socket]\nSocketUser={uid}")
    # Never silently transfer an existing account's greeter access.
    unit = UNITS / SOCKET
    if unit.exists() and unit.read_text() != socket:
        sys.exit("A different login screen socket is already configured.")
    if (UNITS / f"{SOCKET}.d").exists():
        sys.exit("Check the existing login screen socket overrides before installing.")
    install_file(HELPER, helper)
    install_file(UNITS / SERVICE, service)
    install_file(unit, socket)
    subprocess.run(["/usr/bin/systemctl", "daemon-reload"], check=True)
    subprocess.run(["/usr/bin/loginctl", "enable-linger", str(uid)], check=True)
    subprocess.run(["/usr/bin/systemctl", "enable", "--now", SOCKET], check=True)
    info = Path("/run/okou-gdm-screen.sock").lstat()
    if (
        not stat.S_ISSOCK(info.st_mode)
        or info.st_uid != uid
        or stat.S_IMODE(info.st_mode) != 0o600
    ):
        sys.exit("No private login screen socket for the enrolled account.")


if __name__ == "__main__":
    main()
