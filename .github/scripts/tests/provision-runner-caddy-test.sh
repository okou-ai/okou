#!/usr/bin/env bash
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo_root="$(cd "$script_dir/../../.." && pwd)"
native_tests="$repo_root/ansible/tests"
playbook="$repo_root/ansible/playbooks/provision-runner.yml"
tmp="$(mktemp -d)"
child_pids=()
cleanup() {
  if (( ${#child_pids[@]} > 0 )); then
    kill "${child_pids[@]}" 2>/dev/null || true
    wait "${child_pids[@]}" 2>/dev/null || true
  fi
  rm -rf "$tmp"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

python_bin="$(command -v python3)"
export ANSIBLE_CONFIG="$repo_root/ansible/ansible.cfg"
export ANSIBLE_NOCOLOR=1
export XDG_DATA_HOME="$tmp/caddy-data"
export XDG_CONFIG_HOME="$tmp/caddy-config"

# Ordinary provisioning must reach ingress validation without an enable flag.
# Run it concurrently with Caddy download and the isolated runtime suites.
(
  set -euo pipefail
  if ansible-playbook -i 'localhost,' -c local --tags runner_caddy \
    -e "ansible_python_interpreter=${python_bin}" \
    "$playbook" >"$tmp/invalid" 2>&1; then
    echo 'non-public inventory hostname unexpectedly enabled ingress' >&2
    exit 1
  fi
  if ! grep -Fq 'Caddy requires the exact public Runner inventory hostname' "$tmp/invalid"; then
    cat "$tmp/invalid" >&2
    exit 1
  fi
) >"$tmp/invalid.log" 2>&1 &
invalid_pid=$!
child_pids+=("$invalid_pid")

readarray -t release < <(python3 - "$repo_root" "$tmp/caddy-tasks.json" <<'PY'
from pathlib import Path
import json
import platform
import sys

import yaml

tasks = Path(sys.argv[1]) / 'ansible/tasks/provision-runner-caddy.yml'
definition = yaml.safe_load(tasks.read_text())[0]
Path(sys.argv[2]).write_text(json.dumps(definition))
variables = definition['vars']
archive = variables['runner_caddy_archives'][platform.machine()]
print(variables['runner_caddy_version'])
print(archive['arch'])
print(archive['sha256'])
PY
)
if [[ "${#release[@]}" -ne 3 ]]; then
  echo 'failed to resolve pinned Caddy release' >&2
  exit 1
fi
version="${release[0]}"
caddy_archive="${RUNNER_CADDY_ARCHIVE:-$tmp/caddy.tar.gz}"
if [[ -z "${RUNNER_CADDY_ARCHIVE:-}" ]]; then
  bash "$repo_root/.github/scripts/download-verified.sh" \
    "https://github.com/caddyserver/caddy/releases/download/v${version}/caddy_${version}_linux_${release[1]}.tar.gz" \
    "${release[2]}" "$caddy_archive"
else
  printf '%s  %s\n' "${release[2]}" "$caddy_archive" | sha256sum --check --status
fi
caddy_bin="${RUNNER_CADDY_BIN:-$tmp/caddy}"
if [[ -z "${RUNNER_CADDY_BIN:-}" ]]; then
  tar -xzf "$caddy_archive" -C "$tmp" caddy
fi
if [[ "$("$caddy_bin" version)" != "v${version} "* ]]; then
  echo 'integration test requires the pinned Caddy version' >&2
  exit 1
fi

# Run the three isolated verification suites concurrently once the verified
# Caddy binary is ready: each uses its own temp root, synthetic user/unit, and
# ephemeral loopback ports.
"$python_bin" -B "$native_tests/runner-caddy-install-test.py" \
  "$repo_root" "$caddy_archive" "$tmp/install" >"$tmp/install.log" 2>&1 &
install_pid=$!
child_pids+=("$install_pid")

(
  set -euo pipefail
  printf 'runner-wss.example.org ansible_connection=local\n' >"$tmp/inventory"
  ansible -i "$tmp/inventory" all -m ansible.builtin.template \
    -a "src=$repo_root/ansible/templates/runner-caddy.Caddyfile.j2 dest=$tmp/runner-caddy.Caddyfile" \
    -e "runner_caddy_version=$version" \
    -e "ansible_python_interpreter=${python_bin}" >/dev/null
  "$caddy_bin" validate --config "$tmp/runner-caddy.Caddyfile" --adapter caddyfile
  # Run only owned loopback/Unix fixtures under an unprivileged synthetic consumer.
  # Root is needed for realistic root-owned filesystem permissions, not deployment.
  sudo -n -- "$python_bin" -B \
    "$native_tests/runner-caddy-test.py" \
    "$repo_root" "$tmp/runner-caddy.Caddyfile" "$caddy_bin"
) >"$tmp/route.log" 2>&1 &
route_pid=$!
child_pids+=("$route_pid")

{
  sudo -n --preserve-env=PYTHONPATH -- "$python_bin" -B \
    "$native_tests/runner-caddy-activation-test.py" \
    "$repo_root" "$caddy_bin" "$(command -v ansible-playbook)" "$tmp/caddy-tasks.json"
} >"$tmp/activation.log" 2>&1 &
activation_pid=$!
child_pids+=("$activation_pid")

status=0
wait "$invalid_pid" || status=1
cat "$tmp/invalid.log"
wait "$install_pid" || status=1
cat "$tmp/install.log"
wait "$route_pid" || status=1
cat "$tmp/route.log"
wait "$activation_pid" || status=1
cat "$tmp/activation.log"
child_pids=()
if (( status != 0 )); then
  exit 1
fi
echo 'provision-runner-caddy-test: ok'
