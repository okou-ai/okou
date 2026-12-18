# Dedicated iOS simulator runner

This optional capacity is for the App simulator step of a trusted main merge
group in [iOS CI](../../.github/workflows/ios.yml). A separate standard macOS
user owns the runner, login session, tools and simulator. No release key,
cloud storage credential or general GitHub login belongs in this account.
A standard account still executes native code on a persistent host. Restrict
this machine to trusted work and keep unrelated data and services off it.

## Prepare a kit

Run the following in a reviewed repository checkout on the Apple silicon Mac
with Xcode 27.1 and the iOS 27.0 simulator runtime installed. The destination
must be new. Keep the kit readable and non-writable by the CI account.
Only public packages and the scripts go into this directory.

~~~bash
set -euo pipefail
umask 022
kit=/Users/Shared/Okou-iOS-CI-Setup
mkdir -m 755 "$kit"
install -m 755 ops/ios-simulator-runner/*.command ops/ios-simulator-runner/job-started.sh "$kit/"
install -m 644 ios/scripts/select-simulator-runner.py "$kit/"
cd "$kit"
curl -qfsSL --proto '=https' --proto-redir '=https' -O https://github.com/actions/runner/releases/download/v2.339.1/actions-runner-osx-arm64-2.339.1.tar.gz
curl -qfsSL --proto '=https' --proto-redir '=https' -o python-standalone.tar.gz https://github.com/astral-sh/python-build-standalone/releases/download/20261215/cpython-3.12.16%2B20261215-aarch64-apple-darwin-install_only_stripped.tar.gz
curl -qfsSL --proto '=https' --proto-redir '=https' -O https://github.com/meta/zstd/releases/download/v1.6.0/zstd-1.6.0.tar.gz
./install.command --verify-kit
~~~

## Prepare the login and service

1. In Users & Groups create a **Standard** account named Okou iOS CI with
   short name `okouci`. Alternatively open `create-account.command` from an
   administrator's Terminal to create it. Use a unique password managed
   locally. Never grant admin privileges or enable automatic login.
2. Sign in to `okouci` using Fast User Switching. Run `install.command` from
   the kit. It checks the user, Xcode, runtime and SDKs, verifies SHA-256
   digests, prepares the tools and listener, checks PR rejection and boots
   and shuts down the account's own iPhone 18 Pro. Keep the account logged
   in. FileVault and the per-user LaunchAgent require a login after reboot.
3. For registration obtain a short-lived **repository runner registration
   token** from the repository's Actions settings. As `okouci`, run
   `./install.command --register` in the kit and enter it at the hidden
   prompt. The installer registers `sea-mini-1-ios` with only
   `okou-ios-simulator-sea-mini-1` and starts its LaunchAgent. It will
   neither replace the original runner nor accept general self-hosted jobs.
   If registration is interrupted, check both `.runner` and GitHub before
   taking further action. Do not replay registration on an unknown outcome.
4. Verify the dedicated runner ID, label, OS, online state and idle state in
   GitHub. Keep routing disabled until this check and review are complete.
   The host's job-start hook reads the installed policy before checkout.
   A changed policy needs a separate reviewed update on the host. The
   hook needs access to the public GitHub API and rejects lookup errors.

## Scheduling and rollback

The only opt-in is the repository variable `IOS_SIMULATOR_RUNNER_ID` with
the dedicated runner's numeric ID. Never use the existing administrator
runner. Hosted Linux also needs `IOS_SIMULATOR_RUNNER_READ_TOKEN`, scoped
to [repository runner inventory](https://docs.github.com/en/rest/actions/self-hosted-runners#list-self-hosted-runners-for-a-repository)
with repository Administration read access for this repository only. Use
a read-only credential with an expiry and rotate it outside the runner.
The normal workflow token cannot list runner inventory.

The selector checks one same-repository PR from a writer on a first-attempt
main queue entry. It verifies the parent and the entire changed-file list.
Stacks, protected path changes, release resolution, ordinary PRs, manual
runs, uncertain inventory and older outstanding simulator dispatches stay
hosted. A dedicated label must match exactly one online, idle runner.
Only hosted Linux reads the inventory credential. Both simulator paths
require the same product identity and full test suite.

Clear the ID variable to keep future jobs on GitHub. This is an admission
check, not an atomic reservation. GitHub cannot change a queued job's
`runs-on` value after assignment. If the Mac disconnects after selection,
inspect the run before cancelling or rerunning it. A failed or cancelled
test remains visible. A manual retry uses hosted capacity. Before
maintenance, disable routing and let the current job finish. The CI user
can then run `./svc.sh stop` in `~/ios-actions-runner`.
