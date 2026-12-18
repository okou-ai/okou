# Team iOS simulator jobs on sea-mini-1

[iOS CI](../../.github/workflows/ios.yml) uses GitHub's `xcode-27` unless a
trusted main merge group can run its simulator tests on `sea-mini-1` (ID 21).
Use the built-in Actions token. No personal token or App key is required.

## Trust boundary

This is a public repository. The persistent Mac runs jobs as a local
administrator, with access to that user's files and services. The guard
reduces which jobs can run. It cannot isolate accepted code from that user.
Keep signing material, deployment credentials, other sensitive data and
unrelated sessions off the machine. Review
[GitHub's self-hosted runner risks](https://docs.github.com/en/actions/reference/security/secure-use#hardening-for-self-hosted-runners)
before activation. The labels alone do not enforce access control.

1. Only the Linux selector receives Actions write access for dispatch and
   cancellation. It checks out the selector from protected main. The merge
   group's base must match live main, since an earlier unmerged queue entry
   can otherwise be its sole parent. First attempts of single-PR squashes
   qualify when the open, non-draft PR and its queue actor belong to the
   team. The same-repository author must retain write or admin access.
   No approval is required. Outstanding change requests, changed workflow
   pins, release resolution, stacks, ambiguous files, changes to CI or the
   Xcode project, and uncertain eligibility keep the job hosted.
2. The selector dispatches the [worker](../../.github/workflows/ios-simulator.yml)
   on main once. It has 20 seconds to observe the matching job in progress
   on runner 21. Only that run receives a grant via a uniquely named artifact
   on its parent run. On timeout the selector withholds the grant, requests
   cancellation of the child only and selects GitHub. Late pickup cannot
   authorize checkout even if cancellation fails.
3. Before checkout the installed hook only accepts a first-attempt worker
   dispatched by GitHub Actions on main. It verifies the worker pin and
   the running parent through public GitHub reads, repeats the queue,
   actor, PR, files and workflow checks with local policy, and rejects on
   lookup errors. The worker then requires the grant for its own run ID
   and verifies the parent commit. It has read access to Actions and contents.
4. The Mac boots the reserved simulator and checks out the exact queue SHA.
   It verifies products compiled by the parent package job before executing
   the full App suite. A failed simulator reservation or boot before tests,
   or a GitHub-confirmed runner disconnect without a failing step, allows one
   hosted attempt. Xcode can also lose a booted device. That case requires
   exit 70 and a single failed-to-start action in the result bundle, with a
   successful build, no tests started and only the configured destination missing.
   Shutdown checks the booted inventory for up to 15 seconds and stops only
   the reserved device within 45 seconds. A cleanup failure alone after both
   tests and evidence upload pass also selects one hosted attempt. It never
   overrides a test or evidence failure. Compilation, formatting, product
   verification, assertions, cancellations and unknown errors after the grant
   cannot trigger a retry.
5. Linux requires worker and test-step success before the parent imports the
   result bound to the child ID, parent ID and queue SHA. The gate and publisher
   accept exactly one simulator result. Package tests, archives, storage
   access, signing and releases stay on GitHub. A fresh manual rerun uses
   GitHub-hosted capacity.

## Stage and verify without routing

Use a reviewed checkout and a trusted workstation. Keep routing disabled
while staging the following files and testing the policy. Keep a backup
of the installed policy outside the active directory.

| File in `~/actions-runner/hooks/ios-reviewed/` | Source |
| --- | --- |
| `job-started.sh` | [Bash hook](job-started.sh), executable |
| `select-simulator-runner.py` | [Queue policy](../../ios/scripts/select-simulator-runner.py) |
| `member-ids` | Space-separated numeric GitHub IDs of trusted organization members |
| `workflow-blob` | Output of `git hash-object .github/workflows/ios.yml` |
| `worker-blob` | Output of `git hash-object .github/workflows/ios-simulator.yml` |

Verify the file digests after transfer. Keep the membership snapshot outside
the repository and update both copies after membership changes. Repository
writers can include outside collaborators. The author and actor checks
cannot attest to every push to a shared branch. The Mac needs its existing
GUI LaunchAgent, Python 3.12 and zstd under `~/.local/opt/okou-ios-ci/bin`,
Xcode 27.1 and one idle iPhone 18 Pro on iOS 27.0. After reboot the account
must sign in before the LaunchAgent and simulator can be used.

Run the selector, gate and evidence tests from the repository root.

```bash
python3 ios/scripts/select-simulator-runner.test.py
bash ios/scripts/test-ci.sh
python3 ios/scripts/archive-promotion.test.py
python3 ios/scripts/build-cache.test.py
python3 ios/scripts/parallel-ci-tests.test.py
```

## Activation and rollback

With the listener idle and routing off, verify the active hook at
`ACTIONS_RUNNER_HOOK_JOB_STARTED`. Check that it rejects PRs, human dispatches
and unrelated jobs before checkout. Use matching `IOS_SIMULATOR_TEAM_IDS`
and `IOS_SIMULATOR_WORKFLOW_BLOB` repository variables for the member IDs and
parent pin. Check the runner registration, labels and runtime before setting
`IOS_SIMULATOR_RUNNER_ID` to `21` last. Synchronize the installed policy
and pins whenever either workflow or the guard changes.

Set the ID variable to `0` to keep future dispatches on GitHub. Allow existing
runs to finish. For a failed worker, follow its URL in the selector log and
inspect the failed step and result bundle before a manual rerun.
