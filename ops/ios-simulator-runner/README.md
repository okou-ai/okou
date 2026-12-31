# Team iOS queue jobs on sea-mini-1

[iOS CI](../../.github/workflows/ios.yml) uses GitHub's `xcode-27` unless a
trusted main merge group qualifies for `sea-mini-1` (ID 21).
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
   cancellation. It checks out the selector from protected main and pins the
   worker to that revision. Every queue entry must be a first-attempt squash
   for an open, non-draft PR from this repository. The target author and every
   queue actor must be listed team members. Linux checks current write or
   admin access for each human author. No approval is required. Outstanding
   change requests, changed workflow pins, release resolution, changes to iOS
   build controls or the runner, and uncertain eligibility keep the job hosted.
2. The selector dispatches the [worker](../../.github/workflows/ios-simulator.yml)
   on main once. It has 20 seconds to observe the matching job in progress
   on runner 21. Only that run receives a grant via a uniquely named artifact
   on its parent run. On timeout the selector withholds the grant, requests
   cancellation of the child only and selects GitHub. Late pickup cannot
   authorize checkout even if cancellation fails.
3. Before checkout the installed hook only accepts a first-attempt worker
   dispatched by GitHub Actions on main. Native mode uses four public REST
   reads regardless of queue depth. It checks both workflow pins, the
   running parent and live main. It rejects lookup errors. The worker then
   requires the matching grant before checkout. It has read access to
   Actions and contents.
4. The Mac boots the reserved simulator and checks out the exact queue SHA.
   By default it verifies the hosted package job's products before running
   the App suite. Full native mode builds those products and runs SwiftLint locally.
   A failed simulator reservation or boot before tests,
   or a GitHub-confirmed runner disconnect without a failing step, allows one
   hosted attempt. Xcode can also lose a booted device. That case requires
   exit 70 and a single failed-to-start action in the result bundle, with a
   successful build, no tests started and only the configured destination missing.
   Shutdown checks the booted inventory for up to 15 seconds and stops only
   the reserved device within 45 seconds. A cleanup failure alone after both
   tests and evidence upload pass also selects one hosted attempt. It never
   overrides a test or evidence failure. Compilation, formatting, lint, product
   verification, assertions, cancellations and unknown errors after the grant
   cannot trigger a retry.
5. Linux requires worker and test-step success before the parent imports the
   result bound to the child ID, parent ID and queue SHA. The gate accepts
   exactly one producer for each required result. Storage credentials,
   signing and releases stay on GitHub. A fresh manual rerun uses hosted capacity.

## Queue verification

Simulator-only mode still requires a single PR directly on live main with
fewer than 100 files and exact matching file records. Full native mode walks
the queue back to main. Ordinary iOS source and test changes can appear in
any entry. Each earlier squash must match a unique iOS merge group run for
that SHA. The team, review and protected path checks apply to every PR,
including both sides of renames. The complete ordered proof must fit in
4,096 bytes. Oversized groups stay on GitHub without dispatching a worker.

Only an earlier PR can use the release-please author exception. Linux
verifies the GitHub Actions bot identity, the same-repository
`release-please--branches--main` branch, a single GitHub-verified bot commit
and the [release security check](../../.github/scripts/release/pass-release-pr-ci-gates.sh)
on that exact commit. The update must modify `.release-please-manifest.json`
and may only modify existing non-iOS release metadata files. A missing or
ambiguous check, a rename or a source file keeps the group on GitHub.
Keep the bot out of both team lists. A bot-authored target or a bot queue
actor still selects GitHub.

Unrelated workflows, actions and scripts can accompany an iOS change.
The [selector](../../ios/scripts/select-simulator-runner.py) protects iOS
workflows, the security workflow, the build cache action, shared change
detection and release inputs, the Xcode project, build scripts and the runner
itself. Native mode also protects iOS entitlements and the release version.
Keep the policy in sync with new iOS workflow dependencies and archive inputs.
Both checks run before checkout and cannot trust a policy supplied by the
queued commit.

Linux checks identities, reviews and queue runs and pages through each PR's
files (up to GitHub's 3,000-file limit). The native dispatch carries the
ordered queue refs, actors, authors, PR tips and SHA-256 digests of the
sorted path sets. The installed guard checks the chain against the parent,
the local team list and main. It applies the path rules to Git's own diffs,
including the modification-only rule for release metadata.

Both sides independently verify the chain in a temporary bare repository.
They fetch public objects without credentials or a checkout, check each
sole parent, verify the PR path digest and require a clean
`git merge-tree --write-tree` result identical to the queued tree.
An edit already present upstream can disappear from a human PR's squash.
Both diffs must pass the protected path checks. The bot exception requires
the same metadata files in both diffs.

If main advances, both sides require it to match an exact base on the
target's chain. Entries that landed can leave the queue. Every remaining
queue ref and PR tip must still match in one final read, including the
target. An older policy checkout must be an ancestor of the new base with
no intervening changes to protected inputs. Missing history within the
128-commit fetch, a Git timeout or a replaced target prevents authorization.

The 20-second pickup window starts at dispatch after Linux verification.
The worker job must resolve main to a verified base. Pickup, the grant and
the final check all use that exact worker revision. Only after pickup does
the parent publish the native grant. Its name includes the child run ID and
a SHA-256 digest of main, parent run ID, queue SHA and the exact dispatch
record. The first worker step uses its read token to check the grant on that
parent run, including its origin, commit and expiration. Dispatch inputs
alone cannot authorize checkout. Published results stay bound to the queue SHA.

## Full native mode

With `IOS_MINI_NATIVE=true`, `select-native` offers ordinary queue validation
before the hosted producers start. Changes to package manifests, build configuration,
SwiftLint tools, rule sources, fixtures, version pins or lint configuration
stay hosted. One grant covers the entire job. No grant or a verified
infrastructure failure selects the original GitHub jobs together, including
Linux SwiftLint, without a second offer. A compiler, lint or package test
failure takes precedence over a simultaneous simulator failure.

The worker starts [SwiftLint](../../ios/scripts/ci-swiftlint.sh) while it
resolves the app's pinned package sources. Package tests run alongside
the App build and simulator tests. Queued iOS releases use hosted runners.
The worker never builds a Release archive. Its private cache at
`~/Library/Caches/okou-ios-native` holds one generation of locked source
checkouts and Xcode compiler caches. A new job claims that slot inside
`RUNNER_TEMP` on the same volume. It must match the toolchain and lockfile
and come from protected main or one of its ancestors visible in the bounded
checkout. An unmerged predecessor cannot supply the cache.
Otherwise the job starts cold. SwiftPM records absolute paths to binary
dependencies, so changing the checkout or temporary directory forces fresh
dependency resolution. Each run recreates products and test outputs.
Only a successful native build can replace the local slot. Nothing writes
these caches to R2.

The separate `~/Library/Caches/okou-ios-swiftlint` slot holds only the tool,
license and receipt. A miss builds from the verified dispatch commit on
protected main. The key includes the SwiftLint pin, builder, custom rules,
platform and Xcode toolchain. Every run checks the binary checksum, version
and rule identity against the queue checkout before running all lint checks.
A successful native run can replace the slot. A cold Xcode cache does not
invalidate the tool. No scan results are cached.

The Linux `build-native-mini` importer checks the exact worker receipt and
recomputes the inputs for lint and both test suites. It rejects additional
files, including device archives. The importer cannot establish that a
compromised compiler produced honest test results. Keep the machine
dedicated and disable routing if its trust changes.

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
cannot attest to every push to a shared branch. Check that the hook's
`/usr/bin/git` supports `merge-tree --write-tree` (Git 2.38+) and can fetch
the public repository over HTTPS without credentials. The Mac needs its existing
GUI LaunchAgent, Python 3.12 and zstd under `~/.local/opt/okou-ios-ci/bin`,
Xcode 27.1 and one idle iPhone 18 Pro on iOS 27.2. Match the Xcode build
and both SDK builds to hosted evidence in the Linux importer when upgrading
the toolchain. After reboot the account
must sign in before the LaunchAgent and simulator can be used.

Run the selector, gate and evidence tests from the repository root.

```bash
python3 ios/scripts/select-simulator-runner.test.py
python3 ios/scripts/ci-native.test.py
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

After verifying simulator-only routing, enable `IOS_MINI_NATIVE=true` to
route lint and both test suites. Check the worker URL from `select-native`,
the Linux import and the final iOS gate on the same run. Set
`IOS_MINI_NATIVE=false` to return to simulator-only routing.
Set the ID variable to `0` to keep future dispatches on GitHub. Allow existing
runs to finish. For a failed worker, follow its URL in the selector log and
inspect the failed step and result bundle before a manual rerun.
