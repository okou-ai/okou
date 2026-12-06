#!/usr/bin/env bash
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo_root="$(cd "$script_dir/../../.." && pwd)"
export ANSIBLE_CONFIG="$repo_root/ansible/ansible.cfg" ANSIBLE_NOCOLOR=1
source "$repo_root/.github/scripts/runner/runner-image-target.sh"

tmp="$(mktemp -d)"
bg_pids=()
cleanup() {
  if (( ${#bg_pids[@]} > 0 )); then
    kill "${bg_pids[@]}" 2>/dev/null || true
    wait "${bg_pids[@]}" 2>/dev/null || true
  fi
  rm -rf "$tmp"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

python_bin="$(command -v python3)"
cp /bin/true "$tmp/release-asset"
cp "$tmp/release-asset" "$tmp/wrong-machine"
printf '\000\000' | dd of="$tmp/wrong-machine" bs=1 seek=18 conv=notrunc status=none

cat >"$tmp/stage.yml" <<'YAML'
- name: Stage release asset
  hosts: localhost
  gather_facts: false
  tasks:
    - name: Stage runner release asset
      include_tasks: "{{ staging_tasks }}"
YAML

runner_target=$(runner_image_target_for_uname_m "$(uname -m)")
expected_machine=$(runner_image_elf_machine_hex "$runner_target")
stage() {
  local target_bin_dir=$1 log_file=$2 asset=$3 checksum=$4
  ansible-playbook -i localhost, -c local "$tmp/stage.yml" \
    -e "ansible_python_interpreter=$python_bin" \
    -e "staging_tasks=$repo_root/ansible/tasks/stage-runner-release-asset.yml" \
    -e "bin_dir=$target_bin_dir" \
    -e "runner_asset_url=file://$asset" \
    -e "runner_asset_checksum=sha256:$checksum" \
    -e "derived_expected_runner_elf_machine=$expected_machine" >"$log_file" 2>&1
}

rollback_stage() {
  local target_bin_dir=$1 log_file=$2 asset=$3 checksum=$4 skip_install=$5
  ansible-playbook -i localhost, -c local "$repo_root/ansible/playbooks/rollback-runner.yml" \
    --tags runner-rollback-asset \
    -e "ansible_python_interpreter=$python_bin" \
    -e "bin_dir=$target_bin_dir" \
    -e "runner_asset_url=file://$asset" \
    -e "runner_asset_checksum=$checksum" \
    -e "derived_expected_runner_elf_machine=$expected_machine" \
    -e "{\"skip_install\":$skip_install}" >"$log_file" 2>&1
}

expect_rejected_isolated() {
  local case_name=$1 asset=$2 checksum=$3 expected_err=$4
  local case_dir="$tmp/reject-$case_name"
  local case_bin="$case_dir/bin"
  mkdir -p "$case_bin"
  printf 'old bytes still open for writing\n' >"$case_bin/runner"
  local old_inode
  old_inode=$(stat -c '%i' "$case_bin/runner")
  if stage "$case_bin" "$case_dir/ansible.log" "$asset" "$checksum"; then
    echo "expected staging to reject the asset ($case_name)" >&2
    exit 1
  fi
  grep -q "$expected_err" "$case_dir/ansible.log" || {
    cat "$case_dir/ansible.log" >&2
    exit 1
  }
  [[ $(stat -c '%i' "$case_bin/runner") == "$old_inode" ]]
  [[ -z $(find "$case_bin" -name '.runner-stage-*' -print -quit) ]]
}

digest=$(sha256sum "$tmp/release-asset" | cut -d ' ' -f 1)
wrong_machine_digest=$(sha256sum "$tmp/wrong-machine" | cut -d ' ' -f 1)

# Run the three independent rejection cases alongside the stateful replacement
# chain (bounded to 4 concurrent playbooks), then run the three isolated
# cold-rollback cases concurrently.
expect_rejected_isolated missing-digest "$tmp/release-asset" "" 'requires a release asset URL and its published SHA-256' &
bg_pids+=("$!")
expect_rejected_isolated wrong-digest "$tmp/wrong-machine" "$digest" 'did not match' &
bg_pids+=("$!")
expect_rejected_isolated wrong-elf "$tmp/wrong-machine" "$wrong_machine_digest" 'Runner ELF mismatch' &
bg_pids+=("$!")

# Stateful atomic-replacement + idempotent chmod + retained rollback chain.
bin_dir="$tmp/stateful/bin"
mkdir -p "$bin_dir"
cp "$tmp/release-asset" "$tmp/stateful/release-asset"
printf 'old bytes still open for writing\n' >"$bin_dir/runner"
exec {stale_writer}<>"$bin_dir/runner"
old_inode=$(stat -c '%i' "$bin_dir/runner")

stage "$bin_dir" "$tmp/stateful/stage1.log" "$tmp/stateful/release-asset" "$digest" \
  || { cat "$tmp/stateful/stage1.log"; exit 1; }
new_inode=$(stat -c '%i' "$bin_dir/runner")
[[ "$new_inode" != "$old_inode" ]]
cmp "$tmp/stateful/release-asset" "$bin_dir/runner"
"$bin_dir/runner"
exec {stale_writer}>&-

rm "$tmp/stateful/release-asset"
chmod 0644 "$bin_dir/runner"
stage "$bin_dir" "$tmp/stateful/stage2.log" "$tmp/stateful/release-asset" "$digest" \
  || { cat "$tmp/stateful/stage2.log"; exit 1; }
[[ $(stat -c '%i' "$bin_dir/runner") == "$new_inode" ]]
[[ -z $(find "$bin_dir" -name '.runner-stage-*' -print -quit) ]]
"$bin_dir/runner"

# A retained executable needs neither the asset nor its digest.
rollback_stage "$bin_dir" "$tmp/stateful/rollback.log" "$tmp/stateful/release-asset" "" false \
  || { cat "$tmp/stateful/rollback.log"; exit 1; }
[[ $(stat -c '%i' "$bin_dir/runner") == "$new_inode" ]]

status=0
for pid in "${bg_pids[@]}"; do
  wait "$pid" || status=1
done
bg_pids=()
if (( status != 0 )); then
  exit 1
fi

(
  # Active targets skip artifact preparation altogether.
  skip_bin="$tmp/cold-skip/bin"
  mkdir -p "$skip_bin"
  rollback_stage "$skip_bin" "$tmp/cold-skip/ansible.log" "$tmp/release-asset" "" true \
    || { cat "$tmp/cold-skip/ansible.log"; exit 1; }
  [[ ! -e "$skip_bin/runner" ]]
) &
bg_pids+=("$!")

(
  no_digest_bin="$tmp/cold-no-digest/bin"
  mkdir -p "$no_digest_bin"
  if rollback_stage "$no_digest_bin" "$tmp/cold-no-digest/ansible.log" "$tmp/release-asset" "" false; then
    echo "expected cold rollback without a digest to fail" >&2
    exit 1
  fi
  grep -q 'requires a release asset URL and its published SHA-256' "$tmp/cold-no-digest/ansible.log"
  [[ ! -e "$no_digest_bin/runner" ]]
) &
bg_pids+=("$!")

(
  cold_ok_bin="$tmp/cold-ok/bin"
  mkdir -p "$cold_ok_bin"
  rollback_stage "$cold_ok_bin" "$tmp/cold-ok/ansible.log" "$tmp/release-asset" "sha256:$digest" false \
    || { cat "$tmp/cold-ok/ansible.log"; exit 1; }
  cmp "$tmp/release-asset" "$cold_ok_bin/runner"
  "$cold_ok_bin/runner"
) &
bg_pids+=("$!")

status=0
for pid in "${bg_pids[@]}"; do
  wait "$pid" || status=1
done
bg_pids=()
if (( status != 0 )); then
  exit 1
fi
echo "runner release staging Ansible tests passed"
