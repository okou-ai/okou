"""Exercise native Caddy activation recovery through the owning Ansible tasks."""

from concurrent.futures import ThreadPoolExecutor
from contextlib import closing, contextmanager
import copy
import grp
import http.client
import json
import os
from pathlib import Path
import pwd
import re
import shutil
import socket
import stat
import subprocess
import sys
import tempfile
import threading
import uuid


def run(command, **kwargs):
    result = subprocess.run(
        command, check=False, capture_output=True, text=True, timeout=30, **kwargs
    )
    if result.returncode:
        sys.stderr.write(result.stdout + result.stderr)
        result.check_returncode()
    return result.stdout


class IsolatedUnit:
    """One synthetic systemd unit, user/group, temp root, and loopback port."""

    def __init__(
        self,
        unit,
        unit_path,
        identity,
        port,
        config,
        saved_config,
        applied,
        config_template,
        unit_template,
        tasks,
        definition,
        playbook,
        command,
        environment,
    ):
        self.unit = unit
        self.unit_path = unit_path
        self.identity = identity
        self.port = port
        self.config = config
        self.saved_config = saved_config
        self.applied = applied
        self.config_template = config_template
        self.unit_template = unit_template
        self.tasks = tasks
        self.definition = definition
        self.playbook = playbook
        self.command = command
        self.environment = environment

    def provision(self, selected=None, marker="before", status=404, listen=None):
        if selected is None:
            selected = self.tasks
        if listen is None:
            listen = self.port
        self.playbook.write_text(
            json.dumps(
                [
                    {
                        "name": "Native Caddy activation recovery",
                        "hosts": "all",
                        "gather_facts": False,
                        "vars": {
                            **self.definition["vars"],
                            "runner_caddy_binary": {"changed": False},
                            "fixture_marker": marker,
                            "fixture_status": status,
                            "fixture_port": listen,
                        },
                        "tasks": selected,
                    }
                ]
            )
        )
        return run(self.command, env=self.environment)

    def process_state(self):
        pid = run(
            ["systemctl", "show", self.unit, "--property=MainPID", "--value"]
        ).strip()
        entries = Path(f"/proc/{pid}/environ").read_bytes().split(b"\0")
        marker = next(
            value.decode()
            for value in entries
            if value.startswith(b"OKOU_CADDY_FIXTURE=")
        )
        return pid, marker

    def http_status(self):
        with closing(
            http.client.HTTPConnection("127.0.0.1", self.port, timeout=5)
        ) as peer:
            peer.request("GET", "/")
            response = peer.getresponse()
            response.read()
            return response.status

    def unchanged(self, marker, status):
        before = self.process_state()
        output = self.provision(marker=marker, status=status)
        assert re.search(r"\bchanged=0\b", output), output
        assert self.process_state() == before and self.http_status() == status


@contextmanager
def isolated_caddy_unit(repo, caddy, ansible, definition, account_lock, used_ports):
    account = f"caddyreview-{uuid.uuid4().hex[:12]}"
    unit = f"{account}.service"
    unit_path = Path("/run/systemd/system") / unit
    assert not unit_path.exists()
    created_group = created_user = False
    with tempfile.TemporaryDirectory(prefix=f"{account}-", dir="/var/lib") as name:
        root = Path(name)
        root.chmod(0o755)
        print(json.dumps({"nativeUnit": unit, "ownedRoot": str(root)}), flush=True)
        try:
            # Serialize /etc/passwd and /etc/group mutations plus ephemeral port
            # allocation across concurrent activation scenarios.
            with account_lock:
                for lookup in [pwd.getpwnam, grp.getgrnam]:
                    try:
                        lookup(account)
                    except KeyError:
                        pass
                    else:
                        raise AssertionError("test identity already exists")
                run(["groupadd", "--system", account])
                created_group = True
                run(
                    [
                        "useradd",
                        "--system",
                        "--gid",
                        account,
                        "--no-create-home",
                        "--home-dir",
                        str(root / "state"),
                        "--shell",
                        "/usr/sbin/nologin",
                        account,
                    ]
                )
                created_user = True
                identity = pwd.getpwnam(account)
                while True:
                    with socket.socket() as reservation:
                        reservation.bind(("127.0.0.1", 0))
                        port = reservation.getsockname()[1]
                    if port not in used_ports:
                        used_ports.add(port)
                        break

            state = root / "state"
            state.mkdir(mode=0o700)
            os.chown(state, identity.pw_uid, identity.pw_gid)
            managed = root / "managed"
            managed.mkdir(mode=0o710)
            os.chown(managed, 0, identity.pw_gid)
            binary, config, applied = (
                root / "caddy",
                managed / "Caddyfile",
                managed / "applied-state.json",
            )
            saved_config = managed / "Caddyfile.applied"
            config_paths = {
                "/etc/okou-runner-caddy/Caddyfile": str(config),
                "/etc/okou-runner-caddy/Caddyfile.applied": str(saved_config),
                "/etc/okou-runner-caddy/applied-state.json": str(applied),
            }
            shutil.copy2(caddy, binary)
            binary.chmod(0o755)
            config_template = root / "Caddyfile.j2"
            config_template.write_text(
                "{\n\tadmin off\n}\nhttp://127.0.0.1:{{ fixture_port }} {\n"
                "\tbind 127.0.0.1\n\trespond {{ fixture_status }}\n}\n"
            )
            unit_template = root / "unit.service.j2"
            source = (
                repo / "ansible/templates/okou-runner-caddy.service.j2"
            ).read_text()
            source = (
                source.replace(
                    "[Service]\n",
                    "[Service]\nEnvironment=OKOU_CADDY_FIXTURE={{ fixture_marker }}\n",
                )
                .replace("User=okou-runner-caddy", f"User={account}")
                .replace("Group=okou-runner-caddy", f"Group={account}")
                .replace("/var/lib/okou-runner-caddy", str(state))
                .replace(
                    "/usr/local/lib/okou-runner-caddy/{{ runner_caddy_version }}/caddy",
                    str(binary),
                )
                .replace("/etc/okou-runner-caddy/Caddyfile", str(config))
            )
            unit_template.write_text(source)
            tasks = copy.deepcopy(
                [
                    task
                    for task in definition["block"]
                    if "ansible.builtin.user" in task
                    or task.get("register")
                    in ["runner_caddy_unit", "runner_caddy_config"]
                    or task["name"] == "Recover and apply Runner Caddy deployment"
                    or task["name"]
                    == "Preserve the confirmed Caddyfile before publication"
                ]
            )

            def isolate(task):
                if "block" in task:
                    for child in task["block"]:
                        isolate(child)
                if "ansible.builtin.user" in task:
                    task["ansible.builtin.user"].update(
                        name=account, group=account, home=str(state)
                    )
                if task.get("register") == "runner_caddy_unit":
                    task["ansible.builtin.template"].update(
                        src=str(unit_template), dest=str(unit_path)
                    )
                if task.get("register") == "runner_caddy_config":
                    task["ansible.builtin.template"].update(
                        src=str(config_template),
                        dest=str(config),
                        group=account,
                        validate=f"{binary} validate --config %s --adapter caddyfile",
                    )
                if "ansible.builtin.stat" in task:
                    if "loop" in task:
                        task["loop"] = list(map(str, [binary, config, unit_path]))
                    else:
                        parameters = task["ansible.builtin.stat"]
                        parameters["path"] = config_paths[parameters["path"]]
                if "ansible.builtin.slurp" in task:
                    task["ansible.builtin.slurp"]["src"] = str(applied)
                if "ansible.builtin.script" in task:
                    script = task["ansible.builtin.script"]
                    script["cmd"] = (
                        script["cmd"]
                        .replace("../files/", str(repo / "ansible/files") + "/")
                        .replace("okou-runner-caddy.service", unit)
                        .replace("/etc/okou-runner-caddy/Caddyfile", str(config))
                    )
                if "ansible.builtin.command" in task:
                    argv = task["ansible.builtin.command"]["argv"]
                    argv[argv.index("okou-runner-caddy.service")] = unit
                if "ansible.builtin.copy" in task:
                    parameters = task["ansible.builtin.copy"]
                    parameters["dest"] = config_paths[parameters["dest"]]
                    if "src" in parameters:
                        parameters["src"] = config_paths[parameters["src"]]
                    if parameters.get("group") == "okou-runner-caddy":
                        parameters["group"] = account
                if "ansible.builtin.systemd_service" in task:
                    task["ansible.builtin.systemd_service"].update(
                        name=unit, enabled=False
                    )

            for task in tasks:
                isolate(task)
            playbook = root / "provision.yml"
            environment = {
                **os.environ,
                "ANSIBLE_CONFIG": str(repo / "ansible/ansible.cfg"),
                "ANSIBLE_NOCOLOR": "1",
                "PYTHONDONTWRITEBYTECODE": "1",
                "XDG_CONFIG_HOME": str(root / "validation"),
                "XDG_DATA_HOME": str(root / "validation"),
            }
            command = [
                str(ansible),
                "-i",
                "localhost,",
                "-c",
                "local",
                "-e",
                f"ansible_python_interpreter={sys.executable}",
                str(playbook),
            ]
            yield IsolatedUnit(
                unit=unit,
                unit_path=unit_path,
                identity=identity,
                port=port,
                config=config,
                saved_config=saved_config,
                applied=applied,
                config_template=config_template,
                unit_template=unit_template,
                tasks=tasks,
                definition=definition,
                playbook=playbook,
                command=command,
                environment=environment,
            )
        except BaseException:
            sys.stderr.write(
                subprocess.run(
                    ["journalctl", "-u", unit, "--no-pager", "-n", "30"],
                    check=False,
                    capture_output=True,
                    text=True,
                    timeout=5,
                ).stdout
            )
            raise
        finally:
            unit_removed = False
            if unit_path.exists():
                run(["systemctl", "stop", unit])
                unit_path.unlink()
                unit_removed = True
            with account_lock:
                if unit_removed:
                    run(["systemctl", "daemon-reload"])
                if created_user:
                    run(["userdel", account])
                if created_group:
                    try:
                        grp.getgrnam(account)
                    except KeyError:
                        pass
                    else:
                        run(["groupdel", account])
    assert not root.exists() and not unit_path.exists()


def scenario_unit_and_combined(repo, caddy, ansible, definition, account_lock, used_ports):
    cases = []
    with isolated_caddy_unit(
        repo, caddy, ansible, definition, account_lock, used_ports
    ) as ctx:
        ctx.provision()
        listeners = run(["ss", "-ltnH", f"sport = :{ctx.port}"])
        assert listeners and all(
            line.split()[3] == f"127.0.0.1:{ctx.port}"
            for line in listeners.splitlines()
        ), listeners
        initial = ctx.process_state()
        # Simulate an interrupted run that wrote the updated unit file before
        # activating it, then verify full provisioning recovers via restart.
        ctx.unit_path.write_text(
            ctx.unit_template.read_text().replace("{{ fixture_marker }}", "after")
        )
        ctx.unit_path.chmod(0o644)
        assert ctx.process_state() == initial
        ctx.provision(marker="after")
        before = ctx.process_state()
        assert before[0] != initial[0]
        assert before[1] == "OKOU_CADDY_FIXTURE=after"
        cases.append("interrupted unit publication")

        committed_state = ctx.applied.read_bytes()
        confirmed_source = ctx.config.read_bytes()
        try:
            ctx.provision(marker="combined", status=409)
        except subprocess.CalledProcessError:
            assert ctx.process_state() == before and ctx.http_status() == 404
            assert ctx.config.read_bytes() == confirmed_source
            assert ctx.applied.read_bytes() == committed_state
        else:
            raise AssertionError(
                "combined config and unit activation restarted Caddy"
            )
        cases.append(
            "combined config and process changes require separate deployment"
        )
    return cases


def scenario_config_reloads(repo, caddy, ansible, definition, account_lock, used_ports):
    cases = []
    with isolated_caddy_unit(
        repo, caddy, ansible, definition, account_lock, used_ports
    ) as ctx:
        ctx.provision(marker="after")
        before = ctx.process_state()
        # Simulate an interrupted run that preserved the last confirmed config
        # and published a new Caddyfile before reloading, then verify recovery.
        ctx.saved_config.write_bytes(ctx.config.read_bytes())
        ctx.saved_config.chmod(0o600)
        os.chown(ctx.saved_config, 0, 0)
        ctx.config.write_text(
            ctx.config_template.read_text()
            .replace("{{ fixture_port }}", str(ctx.port))
            .replace("{{ fixture_status }}", "410")
        )
        ctx.config.chmod(0o640)
        os.chown(ctx.config, 0, ctx.identity.pw_gid)
        assert ctx.process_state() == before and ctx.http_status() == 404
        ctx.provision(marker="after", status=410)
        assert ctx.process_state() == before and ctx.http_status() == 410
        cases.append("interrupted config publication reloads in place")

        ctx.provision(marker="after", status=418)
        assert ctx.process_state() == before and ctx.http_status() == 418
        cases.append("ordinary config publication reloads in place")
    return cases


def scenario_failed_reload(
    repo, caddy, ansible, definition, account_lock, used_ports
):
    cases = []
    with isolated_caddy_unit(
        repo, caddy, ansible, definition, account_lock, used_ports
    ) as ctx:
        ctx.provision(marker="after", status=418)
        before = ctx.process_state()
        committed_state = ctx.applied.read_bytes()
        confirmed_source = ctx.config.read_bytes()

        with socket.socket() as occupied:
            occupied.bind(("127.0.0.1", 0))
            occupied.listen()
            occupied_port = occupied.getsockname()[1]
            ctx.saved_config.write_bytes(confirmed_source)
            ctx.saved_config.chmod(0o600)
            os.chown(ctx.saved_config, 0, 0)
            ctx.config.write_text(
                ctx.config_template.read_text()
                .replace("{{ fixture_port }}", str(occupied_port))
                .replace("{{ fixture_status }}", "410")
            )
            ctx.config.chmod(0o640)
            os.chown(ctx.config, 0, ctx.identity.pw_gid)
            assert (
                ctx.config.read_bytes() != confirmed_source
                and ctx.http_status() == 418
            )
            try:
                ctx.provision(marker="after", status=410, listen=occupied_port)
            except subprocess.CalledProcessError:
                assert ctx.config.read_bytes() == confirmed_source
                assert ctx.process_state() == before and ctx.http_status() == 418
                assert ctx.applied.read_bytes() == committed_state
                run(["systemctl", "restart", ctx.unit])
                before = ctx.process_state()
                assert ctx.http_status() == 418
            else:
                raise AssertionError(
                    "Caddy unexpectedly activated on an occupied port"
                )
        ctx.provision(marker="after", status=410)
        assert ctx.process_state() == before and ctx.http_status() == 410
        cases.append("failed reload restores the source for a later start")
    return cases


def scenario_restart_and_idempotency(
    repo, caddy, ansible, definition, account_lock, used_ports
):
    cases = []
    with isolated_caddy_unit(
        repo, caddy, ansible, definition, account_lock, used_ports
    ) as ctx:
        ctx.provision(marker="after", status=410)
        run(["systemctl", "restart", ctx.unit])
        restarted = ctx.process_state()
        ctx.provision(marker="after", status=410)
        assert ctx.process_state() == restarted
        ctx.unchanged("after", 410)
        cases.append("new service invocation is verified without another restart")
        metadata = ctx.applied.stat()
        assert (
            stat.S_IMODE(metadata.st_mode) == 0o600
            and metadata.st_uid == metadata.st_gid == 0
        )
        assert (
            subprocess.run(
                ["test", "-r", str(ctx.applied)],
                check=False,
                user=ctx.identity.pw_uid,
                group=ctx.identity.pw_gid,
                extra_groups=[],
            ).returncode
            == 1
        )
    return cases


def main():
    repo, caddy, ansible, task_definition = map(Path, sys.argv[1:])
    assert os.getuid() == 0, "native activation fixture requires root"
    run(["systemctl", "show", "--property=Version", "--value"])
    definition = json.loads(task_definition.read_text())
    account_lock = threading.Lock()
    used_ports = set()

    scenarios = [
        scenario_failed_reload,
        scenario_restart_and_idempotency,
        scenario_unit_and_combined,
        scenario_config_reloads,
    ]
    cases = []
    with ThreadPoolExecutor(max_workers=len(scenarios)) as pool:
        futures = [
            pool.submit(
                fn, repo, caddy, ansible, definition, account_lock, used_ports
            )
            for fn in scenarios
        ]
        for future in futures:
            cases.extend(future.result())

    print(json.dumps({"cases": cases, "ownedNativeStateRemoved": True}))


if __name__ == "__main__":
    main()
