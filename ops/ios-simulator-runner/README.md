# Team iOS simulator jobs on sea-mini-1

[iOS CI](../../.github/workflows/ios.yml) defaults to GitHub's `xcode-27`.
The optional path reuses the existing Apple silicon registration
`sea-mini-1` (ID `21`) and its signed-in macOS account. Keep routing
disabled while staging the hook or testing the policy.

## Trust boundary

This is a public repository. The persistent Mac runs jobs as a local
administrator, with access to that user's files and services. The guard
reduces which jobs can run. It cannot isolate accepted code from that user.
Keep signing material, deployment credentials, other sensitive data and
unrelated sessions off the machine. Review
[GitHub's self-hosted runner risks](https://docs.github.com/en/actions/reference/security/secure-use#hardening-for-self-hosted-runners)
before activation. The labels alone do not enforce access control.

1. A hosted Linux job checks out only the selector from the merge group's
   base. It requires a first-attempt single-PR squash on main and an open,
   non-draft PR from a branch in this repository. Both the PR author and
   the GitHub Actions actor must be on the team list. The author must have
   current write or admin access and can queue their own PR. No approving
   review is required. An outstanding request for changes keeps the job
   hosted. GitHub's separate rules for running workflows from forks still
   apply. Repository write access alone cannot opt a contributor into the Mac.
2. The selector verifies the parent, changed file identities, PR tip and
   pinned workflow blob. Stacks, 100 or more changed files or reviews,
   changes to workflows, CI scripts, the Xcode project or this directory,
   and uncertain API results stay hosted. Release resolution stays hosted.
3. The selector yields to older pending dispatches and checks the runner
   inventory last. It requires one matching label on the expected online,
   idle Mac. A busy or offline Mac sends the job to GitHub at dispatch.
4. Before checkout, the installed hook checks the repository, runner,
   event, job and workflow identity. It checks the actor and author against
   the local team list and verifies change requests, files and the workflow
   pin via public GitHub reads. It fails closed on lookup errors, including
   public API rate limits. The Mac never
   receives the runner inventory secret. Its Actions token has read access
   to contents and Actions for checkout and verified artifact transfer.
5. Only `build-test-mini` may use this host. The hosted package job builds
   the App test products. The Mac verifies the products and toolchain, runs
   the full simulator tests and returns evidence. Device archives, storage
   access, signing and release work stay on GitHub. The gate and publisher
   require one successful simulator producer when native checks are needed.

## Stage and verify without routing

Use a reviewed checkout and a trusted workstation. Stage these four files
in a private directory, separate from the configured job-start hook.

| File in `~/actions-runner/hooks/ios-reviewed/` | Source |
| --- | --- |
| `job-started.sh` | [Bash hook](job-started.sh), executable |
| `select-simulator-runner.py` | [Queue policy](../../ios/scripts/select-simulator-runner.py) |
| `member-ids` | Space-separated numeric GitHub IDs of trusted organization members |
| `workflow-blob` | Output of `git hash-object .github/workflows/ios.yml` |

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
```

## Activation and rollback

Activation is separate from staging. Confirm the machine's other users and
workflows can tolerate a guard that rejects all other jobs. With the listener
idle and routing off, preserve the old hook and atomically install the reviewed
hook at the path configured in `ACTIONS_RUNNER_HOOK_JOB_STARTED`. Verify
that the active hook rejects a PR and a manual job before opting in.

Use matching `IOS_SIMULATOR_TEAM_IDS` and `IOS_SIMULATOR_WORKFLOW_BLOB`
repository variables for the two local values. Configure the expiring
`IOS_SIMULATOR_RUNNER_READ_TOKEN` secret for
[repository runner inventory](https://docs.github.com/en/rest/actions/self-hosted-runners#list-self-hosted-runners-for-a-repository)
with Administration read access to this repository only. The built-in
workflow token cannot list this inventory. Set `IOS_SIMULATOR_RUNNER_ID`
to `21` last. Review and synchronize both copies of the policy and pins
before enabling a new workflow version.

Clear the ID variable to keep future dispatches on GitHub. Let any existing
job finish before maintenance. Selection cannot reserve a runner or move a
job after assignment. A late disconnect or failed test remains visible.
Inspect the run before a manual retry, which uses GitHub-hosted capacity.
