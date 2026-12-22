#!/usr/bin/env python3
"""Observe/reconcile PR resources on one host; GitHub authority stays in the caller.

The session worker owns every selected namespace's lifecycle lock through cleanup.
Full stale sweeps maintain lock storage and reclaim retired staging directories.
Stripe listener replacement uses the same host-side retirement checks.
Input is an explicit PR-number selection, never paths or shell fragments. Output
is JSON; command errors go to stderr. No mutation is replayed after a timeout.
--root relocates filesystem access for execution in an isolated host namespace.
"""

import argparse
import contextlib
import fcntl
import hashlib
import json
import os
import queue
import re
import shutil
import signal
import stat
import subprocess
import sys
import threading
import time
from datetime import UTC, datetime
from pathlib import Path, PurePosixPath

UNIT = re.compile(
    r"^(?:vm0-runner-pr-([1-9][0-9]*)(?:-[a-z0-9][a-z0-9.-]*)?"
    r"|vm0-stripe-listener-pr-([1-9][0-9]*)"
    r"|vm0-ci-image-pr-([1-9][0-9]*)-[a-f0-9]{64})\.service$"
)
IMAGE_UNIT = re.compile(r"^vm0-ci-image-([a-f0-9]{64})\.service$")
IMAGE_DIRECTORY = re.compile(r"pr-([1-9][0-9]*)-image-[1-9][0-9]*")
IMAGE_OWNER_MARKER = re.compile(r"\.image-owner-[a-f0-9]{64}")
STAGING_DIRECTORY = re.compile(r"staging-[a-f0-9]{12}")
STAGING_REFERENCE = re.compile(
    r"/var/lib/vm0-runner/(?:bin|runners)/(staging-[a-f0-9]{12})(?:/|$)"
)
# Match the three full days used by image preparation's find -mtime +2.
STAGING_RETENTION_SECONDS = 3 * 24 * 60 * 60
NAMESPACE = re.compile(r"(?:^|-)pr-([1-9][0-9]*)(?:-|$)")
PR_LOCK = re.compile(r"vm0-runner-lifecycle-pr-[1-9][0-9]*\.lock")
CUTOFF_FORMAT = "%Y-%m-%dT%H:%M:%SZ\n"
# GitHub allows reruns for 30 days and bounds workflow execution to 35 days.
CUTOFF_RETENTION_SECONDS = 90 * 24 * 60 * 60
LOCK_MOUNT_MIN_BYTES = 128 * 1024 * 1024
PROPERTIES = (
    "Id",
    "LoadState",
    "ActiveState",
    "MainPID",
    "Job",
    "ControlGroup",
    "FragmentPath",
)
UNIT_ROOTS = ("/etc/systemd/system", "/run/systemd/system", "/run/systemd/transient")
BIN_ROOT = "/var/lib/vm0-runner/bin"
RUNNERS_ROOT = "/var/lib/vm0-runner/runners"
STRIPE_ROOT = "/var/lib/vm0-runner/stripe"
STRIPE_OPERATIONS = "/run/vm0-ci-stripe-deployments"
RELOAD_PENDING = "/var/lib/vm0-runner/locks/systemd-daemon-reload.pending"
DATA_ROOTS = (
    BIN_ROOT,
    RUNNERS_ROOT,
    "/var/lib/vm0-runner/groups/vm0",
    STRIPE_ROOT,
    STRIPE_OPERATIONS,
)
# Runner units allow 300s for graceful stop. Leave time for job/cgroup retirement.
STOP_TIMEOUT = 330


@contextlib.contextmanager
def lifecycle_descriptor(path, *, create=True):
    flags = os.O_RDWR | os.O_NOFOLLOW | os.O_NONBLOCK
    fd = os.open(path, flags | (os.O_CREAT if create else 0), 0o644)
    try:
        info = os.fstat(fd)
        if (
            not stat.S_ISREG(info.st_mode)
            or info.st_uid != os.geteuid()
            or info.st_nlink != 1
        ):
            raise RuntimeError("invalid lifecycle lock")
        yield fd
    finally:
        os.close(fd)


def expire_cutoffs(directory, before):
    expired = 0
    boundary = datetime.fromtimestamp(before, UTC)
    for path in directory.iterdir():
        if not PR_LOCK.fullmatch(path.name):
            continue
        try:
            info = path.lstat()
            if (
                not stat.S_ISREG(info.st_mode)
                or info.st_uid != os.geteuid()
                or info.st_nlink != 1
                or info.st_size != 21
                or info.st_mtime >= before
            ):
                continue
            with lifecycle_descriptor(path, create=False) as fd:
                if os.fstat(fd).st_ino != info.st_ino:
                    continue
                fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                if os.fstat(fd).st_mtime >= before:
                    continue
                record = os.pread(fd, 22, 0)
                try:
                    cutoff = datetime.strptime(record.decode("ascii"), CUTOFF_FORMAT)
                except ValueError:
                    continue
                if cutoff.replace(tzinfo=UTC) < boundary:
                    # Older workers still open this inode. Release its data page in place.
                    os.ftruncate(fd, 0)
                    expired += 1
        except (BlockingIOError, FileNotFoundError):
            continue
    return expired


_DEFERRED_SIGNALS = (signal.SIGALRM, signal.SIGTERM, signal.SIGHUP)


def command(*args, allow_failure=False, pass_fds=()):
    pending = []
    previous = {}

    def defer(signum, _frame):
        pending.append(signum)

    def restore():
        for signum, handler in previous.items():
            signal.signal(signum, handler)

    # Defer terminating Python signal handlers until Popen has returned the
    # child PID inside the cleanup try-block so a fast child cannot trigger
    # SIGALRM/SIGTERM inside Popen.__init__ before kill/wait owns it.
    try:
        for signum in _DEFERRED_SIGNALS:
            handler = signal.getsignal(signum)
            if callable(handler):
                previous[signum] = handler
                signal.signal(signum, defer)
        try:
            process = subprocess.Popen(
                args,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                pass_fds=pass_fds,
            )
        except BaseException:
            restore()
            while pending:
                signum = pending.pop(0)
                previous[signum](signum, None)
            raise
        with process:
            try:
                restore()
                while pending:
                    signum = pending.pop(0)
                    previous[signum](signum, None)
                stdout, stderr = process.communicate(timeout=35)
            except BaseException as exc:
                # Keep signals deferred while killing and reaping so a second
                # signal cannot abort wait() before ExitStack releases locks.
                for signum in previous:
                    signal.signal(signum, defer)
                process.kill()
                process.wait()
                if pending and not isinstance(exc, SystemExit):
                    restore()
                    while pending:
                        signum = pending.pop(0)
                        previous[signum](signum, None)
                raise
    finally:
        restore()
    result = subprocess.CompletedProcess(args, process.returncode, stdout, stderr)
    if result.returncode and not allow_failure:
        raise RuntimeError(f"{args[0]} {args[1]} failed: {result.stderr.strip()}")
    return result


class Host:
    def __init__(self, root):
        self.root = Path(root).resolve()

    def path(self, absolute):
        return self.root / absolute.lstrip("/")

    def maintain_locks(self):
        directory = self.path("/var/lock").resolve()
        fs = os.statvfs(directory)
        if fs.f_blocks * fs.f_frsize < LOCK_MOUNT_MIN_BYTES:
            if directory != self.path("/run/lock"):
                raise RuntimeError(f"unexpected lifecycle lock directory: {directory}")
            mounts = json.loads(
                command(
                    "findmnt",
                    "--json",
                    "--mountpoint",
                    str(directory),
                    "--output",
                    "TARGET,FSTYPE,VFS-OPTIONS",
                ).stdout
            )["filesystems"]
            if (
                len(mounts) != 1
                or mounts[0]["target"] != str(directory)
                or mounts[0]["fstype"] != "tmpfs"
            ):
                raise RuntimeError(f"expected a dedicated tmpfs at {directory}")
            # Keep mount flags such as nosuid and noexec. The tmpfs remount
            # preserves filesystem settings that are omitted from its options.
            options = mounts[0]["vfs-options"]
            command(
                "mount",
                "-t",
                "tmpfs",
                "-o",
                f"remount,{options},size={LOCK_MOUNT_MIN_BYTES}",
                "tmpfs",
                str(directory),
            )
            fs = os.statvfs(directory)
            if fs.f_blocks * fs.f_frsize < LOCK_MOUNT_MIN_BYTES:
                raise RuntimeError(
                    f"lock mount capacity increase unconfirmed at {directory}"
                )
        expired = expire_cutoffs(directory, time.time() - CUTOFF_RETENTION_SECONDS)
        fs = os.statvfs(directory)
        return {
            "capacity_bytes": fs.f_blocks * fs.f_frsize,
            "available_bytes": fs.f_bavail * fs.f_frsize,
            "expired": expired,
        }

    def entries(self, absolute):
        directory = self.path(absolute)
        if directory.is_symlink():
            raise RuntimeError(f"managed root is a symlink: {absolute}")
        try:
            return list(directory.iterdir())
        except FileNotFoundError:
            return []

    def staging_references(self):
        pattern = "vm0-runner-staging*.service"
        units = {
            line.split()[0]
            for line in command(
                "systemctl",
                "list-units",
                "--all",
                "--type=service",
                "--no-legend",
                "--plain",
                "--no-pager",
                pattern,
            ).stdout.splitlines()
            if line.strip()
        }
        for root in UNIT_ROOTS:
            units.update(
                entry.name
                for entry in self.entries(root)
                if entry.name.startswith("vm0-runner-staging")
                and entry.name.endswith(".service")
            )
        # A loaded unit can still use a generation after its binary was unlinked.
        states = self.states(units, include_exec_start=True)
        references = {state["ExecStart"] for state in states.values()}
        references.update(
            line.split()[4]
            for line in self.path("/proc/self/mountinfo").read_text().splitlines()
        )
        return {
            generation
            for reference in references
            for generation in STAGING_REFERENCE.findall(reference)
        }

    def cleanup_staging(self):
        self.check_resource_ancestors(self.path(RUNNERS_ROOT))
        self.check_resource_ancestors(self.path(BIN_ROOT))
        cutoff = time.time() - STAGING_RETENTION_SECONDS
        candidates = [
            path
            for path in self.entries(RUNNERS_ROOT)
            if STAGING_DIRECTORY.fullmatch(path.name)
            and staging_runtime_expired(path, cutoff)
        ]
        if not candidates:
            return 0

        protected = self.staging_references()
        removed = 0
        for runtime in candidates:
            generation = runtime.name
            if generation in protected:
                continue
            binary_dir = self.path(BIN_ROOT) / generation
            lifecycle_lock = self.path(
                f"/var/lock/vm0-runner-lifecycle-{generation}.lock"
            )
            try:
                with lifecycle_descriptor(lifecycle_lock) as lifecycle_fd:
                    fcntl.flock(lifecycle_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    # Image preparation and deployment restoration can republish
                    # a binary under this lock. Retain their runtime directory.
                    if not staging_runtime_expired(
                        runtime, cutoff
                    ) or path_entry_exists(binary_dir):
                        continue

                    # Runner start hashes the canonical base directory for this lease.
                    digest = hashlib.sha256(os.fsencode(runtime.resolve())).hexdigest()
                    base_lock = self.path(
                        f"/var/lib/vm0-runner/locks/base-dir-{digest}.lock"
                    )
                    base_lease = (
                        lifecycle_descriptor(base_lock, create=False)
                        if path_entry_exists(base_lock)
                        else contextlib.nullcontext()
                    )
                    with base_lease as base_fd:
                        if base_fd is not None:
                            fcntl.flock(base_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                        workspaces = runtime / "workspaces"
                        if path_entry_exists(workspaces) and (
                            not stat.S_ISDIR(workspaces.lstat().st_mode)
                            or any(workspaces.iterdir())
                        ):
                            continue
                        self.remove(runtime)
                        removed += 1
            except (BlockingIOError, FileNotFoundError):
                continue
        return removed

    def populated(self, group):
        if not group:
            return False
        path = PurePosixPath(group)
        if not path.is_absolute() or ".." in path.parts:
            raise RuntimeError("invalid systemd cgroup path")
        try:
            events = dict(
                line.split()
                for line in self.path("/sys/fs/cgroup" + group + "/cgroup.events")
                .read_text()
                .splitlines()
            )
        except FileNotFoundError:
            return False
        if events.get("populated") not in {"0", "1"}:
            raise RuntimeError(f"cannot establish cgroup population: {group}")
        return events["populated"] == "1"

    def states(self, names, *, include_exec_start=False):
        states = {}
        names = sorted(names)
        properties = (*PROPERTIES, "ExecStart") if include_exec_start else PROPERTIES
        for offset in range(0, len(names), 100):
            selected = names[offset : offset + 100]
            result = command(
                "systemctl",
                "show",
                "--all",
                "--no-pager",
                "--property=" + ",".join(properties),
                *selected,
                allow_failure=True,
            )
            for block in result.stdout.strip().split("\n\n"):
                fields = dict(
                    line.split("=", 1) for line in block.splitlines() if "=" in line
                )
                if fields.get("Id") not in selected or any(
                    key not in fields for key in PROPERTIES
                ):
                    raise RuntimeError("incomplete systemd unit state")
                if fields["LoadState"] not in {
                    "loaded",
                    "not-found",
                    "masked",
                    "error",
                    "bad-setting",
                    "stub",
                    "merged",
                }:
                    raise RuntimeError("unknown systemd load state")
                fields["busy"] = (
                    fields["ActiveState"] not in {"inactive", "failed"}
                    or int(fields["MainPID"]) != 0
                    # --all prints Job= only when no job is scheduled/running.
                    or bool(fields["Job"])
                    or self.populated(fields["ControlGroup"])
                )
                if include_exec_start and "ExecStart" not in fields:
                    # systemctl omits the empty command array for a missing unit.
                    if fields["LoadState"] != "not-found" or fields["busy"]:
                        raise RuntimeError("incomplete systemd unit state")
                    fields["ExecStart"] = ""
                states[fields["Id"]] = fields
            if any(name not in states for name in selected):
                raise RuntimeError("systemd omitted a requested unit")
            # A mixed query can return nonzero because one unit is missing.
            # Every requested state must still be explicit and complete.
            if result.returncode and not (
                result.returncode in {1, 4}
                and any(states[name]["LoadState"] == "not-found" for name in selected)
            ):
                raise RuntimeError(
                    f"systemd state query failed: {result.stderr.strip()}"
                )
        return states

    def inventory(self, selected=None):
        selected = None if selected is None else set(selected)
        units = {}
        legacy_images = set()
        directories = {}

        def wanted(pr):
            return selected is None or pr in selected

        def add_unit(name, file=None):
            if IMAGE_UNIT.fullmatch(name):
                legacy_images.add(name)
                return
            match = UNIT.fullmatch(name)
            if not match:
                return
            pr = int(next(number for number in match.groups() if number is not None))
            if wanted(pr):
                units.setdefault(name, {"pr": pr, "paths": []})
                if file is not None:
                    units[name]["paths"].append(str(file))

        patterns = (
            ["vm0-runner-pr-*", "vm0-stripe-listener-pr-*"]
            if selected is None
            else [
                pattern
                for pr in sorted(selected)
                for pattern in (
                    f"vm0-runner-pr-{pr}-*",
                    f"vm0-runner-pr-{pr}.service",
                    f"vm0-stripe-listener-pr-{pr}.service",
                )
            ]
        )
        patterns.append("vm0-ci-image-*.service")
        loaded = command(
            "systemctl",
            "list-units",
            "--all",
            "--type=service",
            "--no-legend",
            "--plain",
            "--no-pager",
            *patterns,
        )
        for line in loaded.stdout.splitlines():
            if line.strip():
                add_unit(line.split()[0])

        for root in UNIT_ROOTS:
            for entry in self.entries(root):
                add_unit(entry.name, entry)
                if entry.name.endswith(".service.d"):
                    add_unit(entry.name[:-2], entry)
                elif entry.name.endswith((".wants", ".requires")):
                    if entry.is_symlink():
                        raise RuntimeError(
                            f"unit dependency directory is a symlink: {entry}"
                        )
                    for link in entry.iterdir():
                        add_unit(link.name, link)

        for name, state in self.states(legacy_images).items():
            if state["busy"]:
                raise RuntimeError(f"image unit ownership unavailable: {name}")

        for root in DATA_ROOTS:
            for entry in self.entries(root):
                match = NAMESPACE.search(entry.name)
                # Group names have a descriptive prefix; all other roots use
                # an exact leading PR identity. Never match pr-42 with pr-420.
                if match and ("/groups/" in root or entry.name.startswith("pr-")):
                    pr = int(match[1])
                    if wanted(pr):
                        directories.setdefault(pr, []).append(str(entry))

        states = self.states(units)
        resources = {}
        for name, resource in units.items():
            state = states[name]
            resource.update(name=name, state=state)
            fragment = state["FragmentPath"]
            if fragment and (
                not fragment.startswith("/") or ".." in PurePosixPath(fragment).parts
            ):
                raise RuntimeError("invalid unit fragment path")
            fragment_exists = bool(
                fragment
                and (self.path(fragment).exists() or self.path(fragment).is_symlink())
            )
            actionable = bool(
                resource["paths"]
                or fragment_exists
                or state["busy"]
                or state["ActiveState"] == "failed"
            )
            if actionable:
                resources.setdefault(resource["pr"], {"units": [], "directories": []})[
                    "units"
                ].append(resource)
        for pr, paths in directories.items():
            resources.setdefault(pr, {"units": [], "directories": []})[
                "directories"
            ] = paths
        return resources

    def check_resource_ancestors(self, directory):
        for parent in (directory, *directory.parents):
            if parent == self.root:
                break
            if parent.is_symlink():
                raise RuntimeError(f"resource ancestor is a symlink: {parent}")

    def remove(self, path):
        path = Path(path)
        self.check_resource_ancestors(path.parent)
        try:
            if path.is_symlink() or not path.is_dir():
                path.unlink()
            else:
                shutil.rmtree(path)
        except FileNotFoundError:
            # An earlier teardown may already have removed this exact resource.
            pass

    @contextlib.contextmanager
    def reload_lock(self):
        directory = self.path("/var/lib/vm0-runner/locks")
        directory.mkdir(mode=0o700, parents=True, exist_ok=True)
        lock = directory / "systemd-daemon-reload.lock"
        with lock.open("a") as handle:
            deadline = time.monotonic() + 30
            while True:
                try:
                    fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    break
                except BlockingIOError:
                    if time.monotonic() >= deadline:
                        raise TimeoutError("systemd reload lock deadline exceeded")
                    time.sleep(0.1)
            yield handle.fileno()

    @contextlib.contextmanager
    def unit_file_changes(self):
        with self.reload_lock():
            # Record intent before touching files. An interrupted publisher
            # must leave its changes visible to the next reloader.
            self.path(RELOAD_PENDING).touch()
            yield

    def reload_systemd(self, unit_path=None, *, lock_fd=None):
        pending = self.path(RELOAD_PENDING)
        if unit_path is None and not pending.exists():
            return
        with self.reload_lock() as reload_fd:
            if pending.exists():
                fds = (reload_fd,) if lock_fd is None else (reload_fd, lock_fd)
                command("systemctl", "daemon-reload", pass_fds=fds)
                pending.unlink()
            if unit_path is not None:
                result = command(
                    "systemctl",
                    "show",
                    "--all",
                    "--no-pager",
                    "--property=LoadState,FragmentPath,NeedDaemonReload",
                    unit_path.name,
                )
                properties = dict(
                    line.split("=", 1)
                    for line in result.stdout.splitlines()
                    if "=" in line
                )
                if properties != {
                    "LoadState": "loaded",
                    "FragmentPath": str(unit_path),
                    "NeedDaemonReload": "no",
                }:
                    raise RuntimeError(
                        "systemd has not loaded the current Stripe listener unit"
                    )

    @contextlib.contextmanager
    def stripe_submission_lock(self):
        directory = self.path(STRIPE_OPERATIONS)
        self.check_resource_ancestors(directory)
        directory.mkdir(mode=0o700, parents=True, exist_ok=True)
        info = directory.stat()
        if info.st_uid != os.geteuid() or info.st_mode & 0o077:
            raise RuntimeError("Stripe operation directory is not private and owned")
        # The lifecycle lock, when needed, is always acquired before this lock.
        with lifecycle_descriptor(directory / "submission.lock") as fd:
            fcntl.flock(fd, fcntl.LOCK_EX)
            yield

    def stop_stripe_listener(self, pr, lock_fd):
        unit = f"vm0-stripe-listener-pr-{pr}.service"
        previous = self.states([unit])[unit]
        if not previous["busy"]:
            return
        command("systemctl", "stop", "--no-block", unit, pass_fds=(lock_fd,))
        deadline = time.monotonic() + 120
        while self.states([unit])[unit]["busy"] or self.populated(
            previous["ControlGroup"]
        ):
            if time.monotonic() >= deadline:
                raise TimeoutError("Stripe listener did not retire")
            time.sleep(0.5)

    def revoke_image_admission(self, selected):
        # The session holds these namespace locks. Older image workers check
        # the marker after acquiring the same lock, without reading the cutoff.
        try:
            self.check_resource_ancestors(self.path(BIN_ROOT))
            entries = self.entries(BIN_ROOT)
        except (OSError, RuntimeError) as error:
            return {pr: {"outcome": "failed", "error": str(error)} for pr in selected}

        outcomes = {}
        for directory in entries:
            match = IMAGE_DIRECTORY.fullmatch(directory.name)
            if not match or (pr := int(match[1])) not in selected:
                continue
            try:
                self.check_resource_ancestors(directory)
                if directory.is_dir():
                    for marker in directory.iterdir():
                        if IMAGE_OWNER_MARKER.fullmatch(marker.name):
                            marker.unlink(missing_ok=True)
            except (OSError, RuntimeError) as error:
                outcomes.setdefault(pr, {"outcome": "failed", "error": str(error)})
        return outcomes

    def cleanup(self, cutoffs):
        # Revoke admission even if a later inventory or bulk teardown fails.
        revocation_failures = self.revoke_image_admission(cutoffs)
        selected = [pr for pr in cutoffs if pr not in revocation_failures]
        if not selected:
            return revocation_failures
        try:
            before = self.inventory(selected)
        except (OSError, RuntimeError, ValueError, subprocess.SubprocessError) as error:
            return revocation_failures | {
                pr: {"outcome": "unverified", "error": str(error)} for pr in selected
            }
        outcomes = {}
        command_errors = {pr: [] for pr in selected}

        def teardown(pr, operation, *args):
            result = command("systemctl", operation, *args, allow_failure=True)
            if result.returncode:
                command_errors[pr].append(
                    {
                        "operation": operation,
                        "returncode": result.returncode,
                        "stderr": result.stderr.strip(),
                    }
                )

        names_by_pr = {
            pr: [unit["name"] for unit in before.get(pr, {}).get("units", [])]
            for pr in selected
        }
        # Start every namespace's stop before waiting. One slow stop must not
        # multiply the grace period by the batch size or delay sibling stops.
        for pr, names in names_by_pr.items():
            if not names:
                continue
            try:
                teardown(pr, "stop", "--no-block", *names)
            except (
                OSError,
                RuntimeError,
                ValueError,
                subprocess.SubprocessError,
            ) as error:
                outcomes[pr] = {"outcome": "failed", "error": str(error)}

        deadline = time.monotonic() + STOP_TIMEOUT
        for pr in selected:
            if pr in outcomes:
                continue
            resource = before.get(pr, {"units": [], "directories": []})
            try:
                names = names_by_pr[pr]
                if names:
                    while any(state["busy"] for state in self.states(names).values()):
                        if time.monotonic() >= deadline:
                            raise TimeoutError("service execution remains after stop")
                        time.sleep(0.5)
                    with self.unit_file_changes():
                        teardown(pr, "disable", "--no-reload", *names)
                        for unit in resource["units"]:
                            for path in unit["paths"]:
                                self.remove(path)
                    # Clearing failed metadata allows systemd to collect units
                    # whose files were already removed by a previous teardown.
                    teardown(pr, "reset-failed", *names)
                for path in resource["directories"]:
                    if Path(path).parent == self.path(STRIPE_OPERATIONS):
                        with self.stripe_submission_lock():
                            try:
                                operation = json.loads(
                                    (Path(path) / "current.json").read_text()
                                )
                            except FileNotFoundError:
                                operation = None
                            # A reopened PR can stage a fresh operation while
                            # this closed-PR cleanup still holds the flock.
                            if (
                                operation
                                and (operation["generation"][0] + "\n").encode("ascii")
                                > cutoffs[pr]
                            ):
                                continue
                            self.remove(path)
                    else:
                        self.remove(path)
                outcomes[pr] = {
                    "outcome": "cleaned"
                    if resource["units"] or resource["directories"]
                    else "already_absent",
                    "units": len(resource["units"]),
                    "directories": len(resource["directories"]),
                }
            except (
                OSError,
                RuntimeError,
                ValueError,
                subprocess.SubprocessError,
            ) as error:
                outcomes[pr] = {"outcome": "failed", "error": str(error)}
        try:
            self.reload_systemd()
            remaining = self.inventory(selected)
        except (OSError, RuntimeError, ValueError, subprocess.SubprocessError) as error:
            outcomes = {
                pr: {
                    "outcome": "unverified",
                    "error": str(error),
                    "operation_result": outcomes[pr],
                }
                for pr in selected
            }
        else:
            for pr, resource in remaining.items():
                if outcomes[pr]["outcome"] != "failed":
                    outcomes[pr] = {
                        "outcome": "failed",
                        "error": "resources remain after cleanup",
                    }
                outcomes[pr]["remaining"] = resource
        for pr, result in outcomes.items():
            if result["outcome"] in {"failed", "unverified"} and command_errors[pr]:
                result["command_errors"] = command_errors[pr]
        return revocation_failures | outcomes

    def session(self, numbers):
        """Own the locks in the same process that performs the mutation.

        EOF or an expired heartbeat interrupts the main thread. command()
        retires its current command before ExitStack releases our flock FDs.
        Current Bash-based creators use these exact same host-local lock files.
        """
        messages = queue.Queue()
        finished = threading.Event()
        last_seen = [time.monotonic()]

        def cancel_session():
            # Interrupt active commands. If SIGTERM arrives just before get()
            # blocks, Python may defer its handler until the queue wakes up.
            os.kill(os.getpid(), signal.SIGTERM)
            messages.put(None)

        def receive():
            try:
                for line in sys.stdin:
                    message = json.loads(line)
                    last_seen[0] = time.monotonic()
                    if message["operation"] != "heartbeat":
                        messages.put(message)
            finally:
                if not finished.is_set():
                    cancel_session()

        def lease():
            while not finished.wait(1):
                if time.monotonic() - last_seen[0] > 150:
                    cancel_session()
                    return

        receiver = threading.Thread(target=receive, daemon=True)
        watchdog = threading.Thread(target=lease, daemon=True)
        receiver.start()
        watchdog.start()
        try:
            with contextlib.ExitStack() as locks:
                descriptors = {}
                directory = self.path("/var/lock")
                directory.mkdir(parents=True, exist_ok=True)
                deadline = time.monotonic() + 60
                for number in numbers:
                    path = directory / f"vm0-runner-lifecycle-pr-{number}.lock"
                    fd = locks.enter_context(lifecycle_descriptor(path))
                    descriptors[str(number)] = fd
                    while True:
                        try:
                            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                            break
                        except BlockingIOError:
                            if time.monotonic() >= deadline:
                                raise TimeoutError(
                                    "namespace lock acquisition deadline exceeded"
                                )
                            time.sleep(0.1)
                print(json.dumps({"ready": numbers}), flush=True)
                while True:
                    message = messages.get()
                    if message is None:
                        raise SystemExit(128 + signal.SIGTERM)
                    if message["operation"] == "release":
                        finished.set()
                        break
                    if message["operation"] != "cleanup":
                        raise RuntimeError("invalid reconciliation operation")
                    closed = message["closedAt"]
                    if (
                        not isinstance(closed, dict)
                        or not closed
                        or not closed.keys() <= descriptors.keys()
                    ):
                        raise RuntimeError(
                            "cleanup selection is outside the locked namespaces"
                        )
                    records = {}
                    for number, cutoff in closed.items():
                        value = datetime.strptime(cutoff, "%Y-%m-%dT%H:%M:%SZ")
                        records[number] = value.strftime(CUTOFF_FORMAT).encode("ascii")
                    # Keep the lock inode stable and record closure before deletion.
                    cutoffs = {}
                    for number, record in records.items():
                        fd = descriptors[number]
                        previous = os.pread(fd, 22, 0)
                        if previous < record:
                            try:
                                if os.pwrite(fd, record, 0) != len(record):
                                    raise RuntimeError("incomplete PR closure record")
                                os.ftruncate(fd, len(record))
                            except (OSError, RuntimeError) as error:
                                path = (
                                    directory / f"vm0-runner-lifecycle-pr-{number}.lock"
                                )
                                raise RuntimeError(
                                    f"write PR closure cutoff {path}: {error}"
                                ) from error
                        cutoffs[int(number)] = max(previous, record)
                    # Covers the shared stop budget plus inventory and teardown.
                    # The controller's response/batch deadlines must outlive it.
                    signal.alarm(480)
                    try:
                        result = self.cleanup(cutoffs)
                    finally:
                        signal.alarm(0)
                    print(
                        json.dumps({"results": result}, separators=(",", ":")),
                        flush=True,
                    )
        finally:
            finished.set()
        # A release receipt is written only after the lock descriptors close.
        print(json.dumps({"released": True}), flush=True)
        # The controller closes stdin after that receipt. Let the buffered
        # reader finish before interpreter shutdown, without keeping locks held.
        receiver.join(timeout=2)
        watchdog.join(timeout=2)


def path_entry_exists(path):
    try:
        path.lstat()
    except FileNotFoundError:
        return False
    return True


def staging_runtime_expired(path, cutoff):
    try:
        info = path.lstat()
    except FileNotFoundError:
        return False
    return stat.S_ISDIR(info.st_mode) and info.st_mtime <= cutoff


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("operation", choices=["inventory", "session", "maintain-host"])
    parser.add_argument("numbers", nargs="*", type=int)
    parser.add_argument("--root", default="/")
    args = parser.parse_args()
    if any(number <= 0 for number in args.numbers) or (
        args.operation == "session" and not args.numbers
    ):
        parser.error("cleanup requires positive PR numbers")
    host = Host(args.root)
    if args.operation == "maintain-host":
        if args.numbers:
            parser.error("host maintenance does not accept PR numbers")
        report = host.maintain_locks()
        try:
            report["staging_dirs_removed"] = host.cleanup_staging()
        except (OSError, RuntimeError, subprocess.SubprocessError) as error:
            print(
                f"Staging Runner cleanup could not be verified: {error}",
                file=sys.stderr,
            )
            report["staging_dirs_removed"] = None
        print(json.dumps(report, separators=(",", ":")))
        return
    if args.operation == "session":
        if len(args.numbers) > 8:
            parser.error("session batch exceeds eight namespaces")
        signal.alarm(0)
        host.session(sorted(set(args.numbers)))
        return
    result = host.inventory(args.numbers or None)
    print(json.dumps(result, separators=(",", ":")))


if __name__ == "__main__":

    def cancel(signum, _frame):
        raise SystemExit(128 + signum)

    signal.signal(signal.SIGTERM, cancel)
    signal.signal(signal.SIGHUP, cancel)

    def deadline(_signum, _frame):
        print("host reconciliation deadline exceeded", file=sys.stderr)
        # Escape per-namespace recovery: this one-shot alarm is the entire
        # worker's deadline, not another item failure to continue past.
        raise SystemExit(124)

    # The remote operation is shorter than the caller's transport deadline.
    # Interrupting command() also terminates and reaps its current systemctl.
    signal.signal(signal.SIGALRM, deadline)
    signal.alarm(120)
    try:
        main()
    except (OSError, RuntimeError, ValueError, subprocess.SubprocessError) as error:
        print(f"metal resource observation failed: {error}", file=sys.stderr)
        sys.exit(1)
