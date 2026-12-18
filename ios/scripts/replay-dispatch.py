"""Isolated GitHub replay for the SHA on this branch. No self-hosted jobs."""
import importlib.util
import os
import sys
from pathlib import Path

spec = importlib.util.spec_from_file_location("dispatch", Path(__file__).with_name("select-simulator-runner.py"))
dispatch = importlib.util.module_from_spec(spec)
spec.loader.exec_module(dispatch)

branch = "ci/ios-routing-replay-57631"
assert os.environ["GITHUB_REF"] == f"refs/heads/{branch}"
assert os.environ["GITHUB_REPOSITORY"] == "okou-ai/okou"
assert os.environ["GITHUB_ACTOR_ID"] == "1206841"
case = os.environ["SCENARIO"]
assert case in ("idle", "offline", "startup", "assertion")
commit = os.environ["GITHUB_SHA"]
event = {"merge_group": {"base_sha":commit, "head_sha":commit}}
token = os.environ["GH_TOKEN"]
request = dispatch.github

def sandbox_api(path, auth, *, post=None, timeout=4):
    # Isolate worker dispatch to this branch and stand in for the Mac on hosted Linux.
    if path == "actions/workflows/ios-simulator.yml/dispatches":
        assert post["ref"] == "main" and post["inputs"]["commit"] == commit
        post = {"ref":branch,"inputs":dict(post["inputs"],scenario=case)}
        path = "actions/workflows/ios-archive-cache-experiment.yml/dispatches"
    data = request(path, auth, post=post, timeout=timeout)
    if "/attempts/1/jobs?" in path:
        for job in data["jobs"]:
            if job and job.get("runner_id") and job["status"] in ("in_progress","completed"):
                assert job["labels"]==["ubuntu-latest"] and job["runner_name"].startswith("GitHub Actions")
                job.update(runner_id=21,runner_name="sea-mini-1")
    return data

dispatch.github = sandbox_api
dispatch.eligible = lambda *_: True  # No PR, no checkout of candidate code in this replay.
if sys.argv[1] == "offer":
    start = dispatch.time.monotonic()
    child = dispatch.offer(event,token)
    elapsed = dispatch.time.monotonic()-start
    print(f"Pickup decision after {elapsed:.2f}s")
    if case == "offline":
        assert not child and elapsed >= 20
        output = "route=hosted"
    else:
        assert child
        output = f"child={child}"
else:
    try:
        route = dispatch.finish(event,token)
    except RuntimeError as exc:
        if case != "assertion" or "Worker failed without" not in str(exc):
            raise
        print("Expected assertion failure blocked publication. No retry.")
        route = "blocked"
    assert route == {"idle":"mini","startup":"hosted","assertion":"blocked"}[case]
    output = "route="+route
print(case,output)
with open(os.environ["GITHUB_OUTPUT"],"a") as stream:
    print(output,file=stream)
