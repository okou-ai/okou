#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
ACTION_DIR="${REPO_ROOT}/.github/actions/r2-rust-cache"

# Verify JavaScript syntax of every action module and test suite.
while IFS= read -r -d '' js_file; do
  node --check "$js_file"
done < <(find "$ACTION_DIR" -type f -name '*.js' -print0)
node --check "${REPO_ROOT}/.github/scripts/tests/r2-rust-cache-test.mjs"

# Verify zero external package dependencies in the repository-owned action.
if [[ -e "${ACTION_DIR}/package.json" || -e "${ACTION_DIR}/node_modules" ]]; then
  echo "FAIL: r2-rust-cache must not depend on external npm packages" >&2
  exit 1
fi

# Verify zero remaining Swatinem/rust-cache references in workflows, actions, or checks.
if grep -RIni --exclude='r2-rust-cache-test.sh' 'swatinem/rust-cache' "${REPO_ROOT}/.github"; then
  echo "FAIL: Swatinem/rust-cache reference remains under .github/" >&2
  exit 1
fi

# Verify action metadata and every workflow call site contract.
ruby - "$REPO_ROOT" <<'RUBY'
require "yaml"

root = ARGV[0]
action = YAML.safe_load(File.read("#{root}/.github/actions/r2-rust-cache/action.yml"), aliases: true)
runs = action.fetch("runs")
raise "action must use node24" unless runs["using"] == "node24"
raise "action main must be restore.js" unless runs["main"] == "restore.js"
raise "action post must be save.js" unless runs["post"] == "save.js"
raise "action post-if must be success()" unless runs["post-if"] == "success()"

call_count = 0
Dir.glob("#{root}/.github/workflows/*.{yml,yaml}").sort.each do |wf_path|
  wf = YAML.safe_load(File.read(wf_path), aliases: true)
  next unless wf.is_a?(Hash) && wf["jobs"].is_a?(Hash)
  wf["jobs"].each do |job_id, job|
    next unless job.is_a?(Hash) && job["steps"].is_a?(Array)
    job["steps"].each_with_index do |step, idx|
      next unless step.is_a?(Hash) && step["uses"] == "./.github/actions/r2-rust-cache"
      call_count += 1
      with_map = step["with"] || {}
      %w[
        shared-key
        save-if
        r2-access-key-id
        r2-secret-access-key
        r2-account-id
        r2-bucket-name
      ].each do |required_input|
        val = with_map[required_input]
        if val.nil? || val.to_s.strip.empty?
          raise "#{wf_path} jobs.#{job_id}.steps[#{idx}] missing required input #{required_input}"
        end
      end
      unless with_map["r2-bucket-name"] == '${{ vars.R2_USER_STORAGES_BUCKET_NAME }}'
        raise "#{wf_path} jobs.#{job_id}.steps[#{idx}] must use R2_USER_STORAGES_BUCKET_NAME"
      end
      save_if = with_map["save-if"]
      unless save_if == false || save_if == '${{ github.ref == \'refs/heads/main\' }}'
        raise "#{wf_path} jobs.#{job_id}.steps[#{idx}] unexpected save-if: #{save_if.inspect}"
      end
    end
  end
end

raise "expected 17 r2-rust-cache workflow call sites, found #{call_count}" unless call_count == 17
RUBY

node --test "${REPO_ROOT}/.github/scripts/tests/r2-rust-cache-test.mjs"
echo "r2-rust-cache-test: ok"
