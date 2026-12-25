#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"

# The reporter has no credential input. Its subprocesses inherit workflow env.
for workflow in android-node crates desktop runner-image-architecture release-please; do
  yq -o=json '.' "${REPO_ROOT}/.github/workflows/${workflow}.yml" | jq -e '
    .env as $workflow_env |
    ([.jobs[].steps[]? | select(.run == ".github/scripts/report-sccache-stats.sh")] | length) > 0 and
    all(.jobs[];
      .env as $job_env |
      all(.steps[]? | select(.run == ".github/scripts/report-sccache-stats.sh");
        (($workflow_env // {}) + ($job_env // {}) + (.env // {})) |
        any(keys[]; IN("AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY", "R2_ACCOUNT_ID",
                      "SCCACHE_BUCKET", "SCCACHE_ENDPOINT")) | not))
  ' >/dev/null || {
    echo "${workflow}: sccache reporting must run without cache credentials" >&2
    exit 1
  }
done

# Verify every seeded workflow caller uses a valid seed-family, passes JOB_STATUS on
# report-sccache-stats.sh, and matches every authorized writer in r2-sccache-proxy.py.
python3 -I - "$REPO_ROOT" <<'PY'
import importlib.util
import json
from pathlib import Path
import subprocess
import sys

repo_root = Path(sys.argv[1])
proxy_path = repo_root / ".github/actions/setup-r2-sccache/r2-sccache-proxy.py"
spec = importlib.util.spec_from_file_location("r2_sccache_proxy_contract", proxy_path)
assert spec and spec.loader
proxy = importlib.util.module_from_spec(spec)
sys.modules["r2_sccache_proxy_contract"] = proxy
spec.loader.exec_module(proxy)

workflows = {}
for name in ("android-node", "crates", "desktop", "runner-image-architecture", "release-please"):
    rel = f".github/workflows/{name}.yml"
    raw = subprocess.check_output(["yq", "-o=json", ".", str(repo_root / rel)], text=True)
    workflows[rel] = json.loads(raw)

observed_seeded = {}
for rel, data in workflows.items():
    for job_id, job in (data.get("jobs") or {}).items():
        steps = job.get("steps") or []
        setup_steps = [s for s in steps if s.get("uses") == "./.github/actions/setup-r2-sccache"]
        if not setup_steps:
            continue
        assert len(setup_steps) == 1, f"{rel}:{job_id} expected 1 setup-r2-sccache step"
        seed_family = (setup_steps[0].get("with") or {}).get("seed-family", "")
        report_steps = [s for s in steps if s.get("run") == ".github/scripts/report-sccache-stats.sh"]
        assert len(report_steps) == 1, f"{rel}:{job_id} missing report-sccache-stats.sh"
        if rel == ".github/workflows/android-node.yml":
            assert seed_family == "", "android-node.yml must omit seed-family for single-file trusted action.yml fetch"
            continue
        assert seed_family in proxy.VALID_SEED_FAMILIES, f"{rel}:{job_id} invalid seed-family {seed_family!r}"
        job_status = (report_steps[0].get("env") or {}).get("JOB_STATUS")
        assert job_status == "${{ job.status }}", f"{rel}:{job_id} report-sccache-stats.sh must pass JOB_STATUS"
        observed_seeded[(rel, job_id)] = seed_family

for (arch, family), (writer_wf, writer_job) in proxy.SEED_WRITERS.items():
    actual = observed_seeded.get((writer_wf, writer_job))
    assert actual == family, f"writer {writer_wf}:{writer_job} for {arch}/{family} configured with {actual!r}"
PY

echo "report-sccache-stats-test: ok"
