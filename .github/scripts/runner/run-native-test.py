#!/usr/bin/env python3
"""Stage a verified executable, run its consumer once, and own failure cleanup.

Linux with procfs, Python 3.11+, SSH and remote Bash/coreutils. The consumer
inherits stdin and removes the final file on success. Exit with the original
command status, 124 on deadline, or 128 + signal on cancellation.
"""

import argparse
import contextlib
import ctypes
import hashlib
import os
import re
import select
import shlex
import signal
import subprocess
import sys
import tempfile
import time
import uuid
from pathlib import Path

CHUNK_SIZE = 64 * 1024 * 1024
STAGE_SECONDS = 400
REQUEST_SECONDS = 120
# Leave the SSH guard time to retire its own client before escalating.
GUARD_GRACE = 2
STOP_SECONDS = GUARD_GRACE + 1
CHILDREN = Path("/proc/thread-self/children")

# Each request has a private writer. Even a disconnected writer can only
# replace a chunk or executable with the same verified bytes.
PUBLISH = r"""
set -euo pipefail
destination=$1 expected=$2
umask 077
if [ "$0" = native-publish ]; then
  candidate=$(mktemp "$3/result.XXXXXX")
else
  candidate=$(mktemp "${destination}.upload.XXXXXX")
fi
trap 'rm -f -- "$candidate"' EXIT
if [ "$0" = native-publish ]; then
  for ((index=0; index<$4; index++)); do
    cat -- "$3/chunk.$index"
  done > "$candidate"
else
  cat > "$candidate"
fi
actual=$(sha256sum < "$candidate")
if [ "${actual%% *}" != "$expected" ]; then
  if [ "$0" = native-chunk ]; then
    echo "native test chunk checksum mismatch" >&2
  else
    echo "native test binary checksum mismatch" >&2
  fi
  exit 1
fi
if [ "$0" != native-chunk ]; then chmod 755 "$candidate"; fi
mv -fT -- "$candidate" "$destination"
"""


def stop_command(leader, fd):
    with contextlib.suppress(ProcessLookupError):
        os.killpg(leader, signal.SIGTERM)
        if fd is not None:
            select.select([fd], [], [], STOP_SECONDS)
        os.killpg(leader, signal.SIGKILL)

    # The durable driver can exit before its SSH guard, or start another
    # guarded request in EXIT. GNU timeout creates a separate process group.
    # Pin the session ID until Popen reaps the leader. Only retire adopted
    # children of this session, never detached masters or another command.
    os.waitid(os.P_PID, leader, os.WEXITED | os.WNOWAIT)
    while True:
        children = map(int, CHILDREN.read_text().split())
        adopted = [
            pid for pid in children if pid != leader and os.getsid(pid) == leader
        ]
        if not adopted:
            return
        for pid in adopted:
            with contextlib.suppress(ProcessLookupError):
                os.kill(pid, signal.SIGKILL)
            # Its children, if any, now belong to us too.
            os.waitpid(pid, 0)


class Owner:
    """One active session. A cancellation stays readable through handoff."""

    def __init__(self, remote):
        # Establish cancellation support before publishing anything remotely.
        CHILDREN.stat()
        # PR_SET_CHILD_SUBREAPER makes orphaned descendants waitable here.
        libc = ctypes.CDLL(None, use_errno=True)
        if libc.prctl(36, 1, 0, 0, 0) != 0:
            raise OSError(ctypes.get_errno(), "set native test child subreaper")
        self.remote = remote
        self.host = remote.split("@")[1]
        self.deadline = time.monotonic() + STAGE_SECONDS
        self.cancelled = 0
        self.reader, self.writer = os.pipe2(os.O_NONBLOCK | os.O_CLOEXEC)
        for sig in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
            signal.signal(sig, self.cancel)

    def cancel(self, signum, _frame):
        # Never raise across Popen, wait or cleanup, even on a repeated signal.
        if not self.cancelled:
            self.cancelled = 128 + signum
            os.write(self.writer, b"x")

    def run(self, args, *, stdin=None, deadline=None, final_cleanup=False):
        if not final_cleanup and self.cancelled:
            return self.cancelled
        if deadline is not None and time.monotonic() >= deadline:
            return 124
        with subprocess.Popen(args, stdin=stdin, start_new_session=True) as child:
            fd = None
            try:
                fd = os.pidfd_open(child.pid)
                watch = [fd] if final_cleanup else [fd, self.reader]
                timeout = (
                    None if deadline is None else max(0, deadline - time.monotonic())
                )
                ready, _, _ = select.select(watch, [], [], timeout)
                if fd in ready:
                    status = child.wait()
                    return status if status >= 0 else 128 - status
                if self.cancelled and not final_cleanup:
                    return self.cancelled
                print("Native command deadline expired", file=sys.stderr)
                return 124
            finally:
                if child.returncode is None:
                    stop_command(child.pid, fd)
                if fd is not None:
                    os.close(fd)


def transfer(owner, command, source=None):
    for attempt in range(1, 4):
        if owner.cancelled or time.monotonic() >= owner.deadline:
            raise SystemExit(owner.cancelled or 124)
        if source is not None:
            source.seek(0)
        print(
            f"Native binary staging: host={owner.host} attempt={attempt}/3",
            file=sys.stderr,
        )
        status = owner.run(
            ["ssh", owner.remote, command],
            stdin=source if source is not None else subprocess.DEVNULL,
            deadline=min(owner.deadline, time.monotonic() + REQUEST_SECONDS),
        )
        if owner.cancelled:
            raise SystemExit(owner.cancelled)
        if not status:
            return
        if status not in (124, 141, 255) or attempt == 3:
            raise SystemExit(status)
        print(
            f"Native binary staging interrupted: exit={status}; retrying verified staging",
            file=sys.stderr,
        )
        select.select(
            [owner.reader],
            [],
            [],
            max(0, min(attempt, owner.deadline - time.monotonic())),
        )


def stage(owner, destination, source, directory):
    def publish(kind, path, digest, data=None, *extra):
        command = shlex.join(["bash", "-c", PUBLISH, kind, path, digest, *extra])
        transfer(owner, command, data)

    digest = hashlib.file_digest(source, "sha256").hexdigest()
    if not directory:
        publish("native-test-stage", destination, digest, source)
        return

    transfer(
        owner,
        f"umask 077; mkdir -m 700 -- {directory} || "
        f"{{ test -d {directory} && test -O {directory} && test ! -L {directory}; }}",
    )
    source.seek(0)
    count = (os.fstat(source.fileno()).st_size + CHUNK_SIZE - 1) // CHUNK_SIZE
    for index in range(count):
        print(f"Native binary staging chunk {index + 1}/{count}", file=sys.stderr)
        # Anonymous file: seekable for retries and released even on SIGKILL.
        with tempfile.TemporaryFile() as chunk:
            chunk.write(source.read(CHUNK_SIZE))
            chunk.seek(0)
            checksum = hashlib.file_digest(chunk, "sha256").hexdigest()
            publish("native-chunk", f"{directory}/chunk.{index}", checksum, chunk)
    publish("native-publish", destination, digest, None, directory, str(count))


def remove(owner, command, *, final):
    try:
        status = owner.run(
            ["ssh", "-n", owner.remote, command],
            stdin=subprocess.DEVNULL,
            deadline=time.monotonic() + (2 if owner.cancelled else 5),
            final_cleanup=final,
        )
    except OSError as exc:
        print(exc, file=sys.stderr)
        status = 1
    if status and (final or not owner.cancelled):
        print(
            f"::warning::Native binary staging cleanup unconfirmed for {owner.host}",
            file=sys.stderr,
        )
    return status == 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("remote")
    parser.add_argument("destination")
    parser.add_argument("command", nargs=argparse.REMAINDER)
    args = parser.parse_args()
    if not (
        args.command
        and not args.command[0].startswith("-")
        and args.source.is_file()
        and os.access(args.source, os.X_OK)
        and re.fullmatch(
            r"[a-zA-Z_][a-zA-Z0-9_-]*@[a-zA-Z0-9][a-zA-Z0-9.-]*", args.remote
        )
        and re.fullmatch(r"/tmp/[a-zA-Z0-9][a-zA-Z0-9._-]*", args.destination)
    ):
        parser.error("invalid native test binary staging input or missing consumer")

    owner = Owner(args.remote)
    os.environ["OKOU_CLOUDFLARE_SSH_KILL_AFTER_SECONDS"] = str(GUARD_GRACE)
    status = 1
    directory = None
    try:
        with args.source.open("rb") as source:
            if os.fstat(source.fileno()).st_size > 2 * CHUNK_SIZE:
                directory = f"{args.destination}.upload.{uuid.uuid4()}"
            stage(owner, args.destination, source, directory)
        # Only final cleanup ignores cancellation. Keep an unconfirmed
        # directory for the same request that removes the executable.
        if directory and remove(owner, f"rm -rf -- {directory}", final=False):
            directory = None
        # No command below this line can cause staging or execution to replay.
        status = owner.run(args.command)
    except SystemExit as exc:
        status = exc.code
    except OSError as exc:
        print(exc, file=sys.stderr)
    finally:
        if status or owner.cancelled:
            # Publication can precede a lost reply, or the next SSH channel
            # can fail before the consumer installs its remote cleanup trap.
            cleanup = f"rm -f -- {args.destination}"
            if directory:
                cleanup = f"status=0; rm -rf -- {directory} || status=1; {cleanup} || status=1; exit $status"
            remove(owner, cleanup, final=True)
    return owner.cancelled or status


if __name__ == "__main__":
    sys.exit(main())
