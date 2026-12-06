"""Exercise native Caddy activation recovery through the owning Ansible tasks."""

import copy
import grp
import http.client
import json
import os
import pwd
import re
import shutil
import socket
import stat
import subprocess
import sys
import tempfile
import uuid
from contextlib import closing
from pathlib import Path


def run(command, **kwargs):
    result = subprocess.run(
        command, check=False, capture_output=True, text=True, timeout=30, **kwargs
    )
    if result.returncode:
        sys.stderr.write(result.stdout + result.stderr)
        result.check_returncode()
    return result.stdout


def main():
    repo, caddy, ansible, task_definition = map(Path, sys.argv[1:])
    assert os.getuid() == 0, "native activation fixture requires root"
    run(["systemctl", "show", "--property=Version", "--value"])
    account = f"caddyreview-{uuid.uuid4().hex[:12]}"
    unit = f"{account}.service"
    unit_path = Path("/run/systemd/system") / unit
    assert not unit_path.exists()
    for lookup in [pwd.getpwnam, grp.getgrnam]:
        try:
            lookup(account)
        except KeyError:
            pass
        else:
            raise AssertionError("test identity already exists")
    created_group = created_user = False
    cases = []
    with tempfile.TemporaryDirectory(prefix=f"{account}-", dir="/var/lib") as name:
        root = Path(name)
        root.chmod(0o755)
        print(json.dumps({"nativeUnit": unit, "ownedRoot": str(root)}), flush=True)
        try:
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
            with socket.socket() as reservation:
                reservation.bind(("127.0.0.1", 0))
                port = reservation.getsockname()[1]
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
            definition = json.loads(task_definition.read_text())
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

            def provision(selected=tasks, marker="before", status=404, listen=port):
                playbook.write_text(
                    json.dumps(
                        [
                            {
                                "name": "Native Caddy activation recovery",
                                "hosts": "all",
                                "gather_facts": False,
                                "vars": {
                                    **definition["vars"],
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
                return run(command, env=environment)

            def process_state():
                pid = run(
                    ["systemctl", "show", unit, "--property=MainPID", "--value"]
                ).strip()
                entries = Path(f"/proc/{pid}/environ").read_bytes().split(b"\0")
                marker = next(
                    value.decode()
                    for value in entries
                    if value.startswith(b"OKOU_CADDY_FIXTURE=")
                )
                return pid, marker

            def http_status():
                with closing(
                    http.client.HTTPConnection("127.0.0.1", port, timeout=5)
                ) as peer:
                    peer.request("GET", "/")
                    response = peer.getresponse()
                    response.read()
                    return response.status

            def unchanged(marker, status):
                before = process_state()
                output = provision(marker=marker, status=status)
                assert re.search(r"\bchanged=0\b", output), output
                assert process_state() == before and http_status() == status

            provision()
            listeners = run(["ss", "-ltnH", f"sport = :{port}"])
            assert listeners and all(
                line.split()[3] == f"127.0.0.1:{port}"
                for line in listeners.splitlines()
            ), listeners
            initial = process_state()
            # Simulate an interrupted run that wrote the updated unit file before
            # activating it, then verify full provisioning recovers via restart.
            unit_path.write_text(
                unit_template.read_text().replace("{{ fixture_marker }}", "after")
            )
            unit_path.chmod(0o644)
            assert process_state() == initial
            provision(marker="after")
            assert process_state()[0] != initial[0]
            assert process_state()[1] == "OKOU_CADDY_FIXTURE=after"
            cases.append("interrupted unit publication")

            # Simulate an interrupted run that preserved the last confirmed config
            # and published a new Caddyfile before reloading, then verify recovery.
            before = process_state()
            saved_config.write_bytes(config.read_bytes())
            saved_config.chmod(0o600)
            os.chown(saved_config, 0, 0)
            config.write_text(
                config_template.read_text()
                .replace("{{ fixture_port }}", str(port))
                .replace("{{ fixture_status }}", "410")
            )
            config.chmod(0o640)
            os.chown(config, 0, identity.pw_gid)
            assert process_state() == before and http_status() == 404
            provision(marker="after", status=410)
            assert process_state() == before and http_status() == 410
            cases.append("interrupted config publication reloads in place")

            provision(marker="after", status=418)
            assert process_state() == before and http_status() == 418
            cases.append("ordinary config publication reloads in place")

            committed_state = applied.read_bytes()
            confirmed_source = config.read_bytes()
            try:
                provision(marker="combined", status=409)
            except subprocess.CalledProcessError:
                assert process_state() == before and http_status() == 418
                assert config.read_bytes() == confirmed_source
                assert applied.read_bytes() == committed_state
            else:
                raise AssertionError(
                    "combined config and unit activation restarted Caddy"
                )
            unit_path.write_text(
                unit_template.read_text().replace("{{ fixture_marker }}", "after")
            )
            unit_path.chmod(0o644)
            cases.append(
                "combined config and process changes require separate deployment"
            )

            with socket.socket() as occupied:
                occupied.bind(("127.0.0.1", 0))
                occupied.listen()
                occupied_port = occupied.getsockname()[1]
                saved_config.write_bytes(confirmed_source)
                saved_config.chmod(0o600)
                os.chown(saved_config, 0, 0)
                config.write_text(
                    config_template.read_text()
                    .replace("{{ fixture_port }}", str(occupied_port))
                    .replace("{{ fixture_status }}", "410")
                )
                config.chmod(0o640)
                os.chown(config, 0, identity.pw_gid)
                assert config.read_bytes() != confirmed_source and http_status() == 418
                try:
                    provision(marker="after", status=410, listen=occupied_port)
                except subprocess.CalledProcessError:
                    assert config.read_bytes() == confirmed_source
                    assert process_state() == before and http_status() == 418
                    assert applied.read_bytes() == committed_state
                    run(["systemctl", "restart", unit])
                    before = process_state()
                    assert http_status() == 418
                else:
                    raise AssertionError(
                        "Caddy unexpectedly activated on an occupied port"
                    )
            provision(marker="after", status=410)
            assert process_state() == before and http_status() == 410
            cases.append("failed reload restores the source for a later start")

            run(["systemctl", "restart", unit])
            restarted = process_state()
            provision(marker="after", status=410)
            assert process_state() == restarted
            unchanged("after", 410)
            cases.append("new service invocation is verified without another restart")
            metadata = applied.stat()
            assert (
                stat.S_IMODE(metadata.st_mode) == 0o600
                and metadata.st_uid == metadata.st_gid == 0
            )
            assert (
                subprocess.run(
                    ["test", "-r", str(applied)],
                    check=False,
                    user=identity.pw_uid,
                    group=identity.pw_gid,
                    extra_groups=[],
                ).returncode
                == 1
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
            if unit_path.exists():
                run(["systemctl", "stop", unit])
                unit_path.unlink()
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
    print(json.dumps({"cases": cases, "ownedNativeStateRemoved": True}))


if __name__ == "__main__":
    main()
