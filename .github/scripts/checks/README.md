# Repository and CI Checks

This directory owns repository policy validators and the event/security adapters
that feed them. Follow the shared
[GitHub scripts standard](../../../docs/github-scripts.md) when changing them.

All files here are **executable commands**, not sourced helpers. Invoke shell
commands directly or with their specified shell, and Python commands with
`python3`. Preserve each child's exit status. `run-semgrep.sh` uses POSIX `sh`;
the other shell commands use Bash. No helper changes the caller's shell state.

## App product dependency names

Run `python3 .github/scripts/checks/check-product-names.py <base> [head]` to
check a PR or merge-group tree (head defaults to `HEAD`). Each source or
configuration file inherits its own counts of existing Atom and Marketing
identifiers from the base commit. Removing a reference lowers the next PR's
allowance. Adding a name, repeating it more times, or moving it to another file
fails. New file paths are checked as well.

The three entries in `PERSISTED_MOVES` cover the Get Started and attribution
file renames. Each transfers one exact line only when the old file is deleted
and the new file is created in the same diff. Copies, other paths and extra
references still fail. Once the old files are absent from the base, these
entries grant no allowance.

The check covers App code, API contracts, deployment settings, CI and database
definitions. SQL migrations can drop or rename an existing object, while new
object names and rename destinations are checked. Migration filenames and
generated Drizzle metadata are bookkeeping. The schema declarations and SQL
statements are checked directly. Documentation, dependency lockfiles and the
guard's own policy and fixtures are outside its source inventory.

## Release presence

The merge queue checks production inputs changed between release PR generation
and the merge-group base. Rust packages include source trees, the crate's
`scripts/` directory and its `build.rs`. The check follows workspace dependencies
to top-level consumers and also checks packages that ship independently as
sources in `release-dependencies`.

Even without intervening changes, a source release requires its configured
dependent to advance by at least `minimumBump` (patch by default). Refresh a
stale release PR to include the missing releases.

## Invocation Contracts

Run repository checks from the repository root unless the table says otherwise.
Git-based commands need the checked-out revision and relevant ancestors locally
available; a shallow checkout that omits a required commit is not an exemption.
Dependencies below are in addition to the named shell/Python and normal Unix
utilities.

| Command                                      | Inputs and dependencies                                                                                                                                                                                                                                | Output and exit behavior                                                                                                                                                                                                                                                |
| -------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `check-action-pins.py`                       | One repository-root argument; `yq`. Reads workflows and recursively finds composite actions under that root, independently of the current directory.                                                                                                   | Success summary on stdout, violations on stderr; 0 for approved references, 1 for rejection or invalid usage. Missing workflows, malformed YAML, unapproved actions/subpaths and incorrect/full-SHA violations fail. The allowlist in this command is the policy owner. |
| `resolve-pr-title.sh`                        | `EVENT_NAME`; PR events require `PR_NUMBER`, queue events require `MQ_HEAD_REF`; `REPO` and authenticated `gh` for either. No repository-root assumption.                                                                                              | Current API title on stdout; empty output and 0 for events without a PR. Missing PR identity, failed API reads and empty resolved titles fail with stderr diagnostics. Re-runs read the current title.                                                                  |
| `check-pr-title.sh`                          | Exactly one title argument; no repository-root assumption. `GITHUB_ACTIONS=true` selects annotation output.                                                                                                                                            | 0 and a stdout summary for a valid conventional title; 1 for policy rejection, 2 for usage. Errors use stderr locally and GitHub annotations on stdout in Actions.                                                                                                      |
| `check-workflow-shell-compatibility.sh`      | Optional workflow paths; defaults to `.github/workflows/*.yml`/`*.yaml` relative to the current directory. Requires `yq`, `jq`, `shellcheck`.                                                                                                          | Checks effective `sh` container steps against Bash/POSIX syntax. Silent success, 1 with stderr findings, 2 for missing tools/files; parser/tool failures propagate. Explicit paths permit invocation outside the root.                                                  |
| `check-db-boundary.sh`                       | Git repository, `jq`, current package manifests and tracked source. Resolves the repository root from the current directory.                                                                                                                           | Stdout success or GitHub error annotations/import matches; 0 when DB ownership holds, 1 on a violation.                                                                                                                                                                 |
| `check-release-please-workspace-coverage.sh` | Git repository; release config/manifest/exclusions, pnpm workspace and Cargo manifests/lockfile. Requires `cargo`, `jq`, `python3`, `realpath`, `sort`, `yq`; invokes its sibling cycle checker. Resolves the root.                                    | Coverage/cycle summaries on stdout; 1 with stderr diagnostics for invalid, unclassified, mismatched or cyclic workspace inputs. Temporary files are cleaned on exit.                                                                                                    |
| `check-rust-workspace-cycles.py`             | Cargo metadata v1 JSON on stdin, from `cargo metadata --locked --no-deps --format-version 1`. No repository-root assumption; the current directory affects diagnostic relative paths only.                                                             | 0 with a crate/edge summary; 1 with stderr details for malformed metadata or a declared local dependency cycle. Includes dev/build/optional/platform declarations.                                                                                                      |
| `check-release-please-component-releases.sh` | Three commit arguments: merge-group base, merge-group head, release-PR head. Requires Git history, `jq`, and `cargo` when Rust components participate. Resolves the root and checks out no revision itself.                                            | Stdout coverage summaries; 1 with stderr/annotations for invalid identities, inconsistent manifests/graphs or missing releases. When source changed, checked-out HEAD must equal the supplied group head.                                                               |
| `check-mobile-design-docs.py`                | Optional repository-root argument (defaults to the repository root). Reads `mobile/design/`, `docs/android/`, `docs/ios/`, `docs/reviews/`, `android/README.md`, `ios/README.md`, `docs/docs.md`, `REVIEW.md`, and `turbo/packages/core/src/feature-switch-key.ts`. | Validates mobile design specification links, anchors, index coverage, chapter uniqueness, retired `android/design/` absence, presence and parsed internal keys in `feature-switch-key.ts` when design specs exist, and authoring/plumbing boundaries (SDK/app symbols, routes, raw JSON keys, HTTP verbs, internal switches, and Debug Catalog references outside `README.md`). Prints summary on stdout or sorted violations on stderr; exits 0 on pass, 1 on violations. |
| `check-pr-ci-capacity.sh`                    | `EVENT_NAME`; PR events require `GITHUB_REPOSITORY`, `PR_NUMBER`, `GITHUB_RUN_ID`, `CI_MAX_OPEN_PRS`, `CI_MAX_OPEN_PRS_PER_AUTHOR`, authenticated `gh` and `jq`. Optional `CI_PR_ADMISSION_BYPASS_LIST` and `GITHUB_STEP_SUMMARY`. No root assumption. | Ranks PRs lowest number first per author, then across eligible candidates. Queued and bypass-listed PRs count once and skip only admission limits. Prints positions and counts. Non-PR events pass. Invalid config/API state or ranks above the limits fail.            |
| `changed-base-ref.sh`                        | Git checkout; `EVENT_NAME`/`GITHUB_EVENT_NAME`, `CHECKOUT_REF`/`GITHUB_REF`. PR direct-head mode requires `PULL_REQUEST_BASE_SHA`; queue mode requires `MERGE_GROUP_BASE_SHA` matching HEAD's parent.                                                  | Base revision on stdout, diagnostics on stderr. PR merge checkouts use their first parent; direct heads use merge-base; other events print `HEAD^`. Missing/mismatched identities exit 2; Git failures propagate.                                                       |
| `report-ios-api-usage.sh`                    | Current and submitted `build.json` paths, then an output directory. Each manifest needs its sibling `<commit>.json.gz`. Requires Git, origin read access for missing commits, GNU `realpath`, `jq`, `tar`, pnpm and installed Turbo dependencies.      | Scans archived Swift files at both commits. Writes `usage.json` and `summary.md` and prints the summary. Invalid inputs or scan failures exit nonzero. Temporary source trees are removed on exit.                                                                      |
| `detect-native-only.sh`                      | Git checkout and required `EVENT_NAME`; PR inputs follow the sibling base selector, queue events require `MERGE_GROUP_BASE_SHA`. Resolves the root.                                                                                                    | Emits the selection below. Invalid bases fail. Main pushes and empty diffs select all checks. Only Markdown, mobile design-doc audit scripts, and known non-inputs under native/docs roots qualify for a CodeQL skip.                                                    |
| `classify-native-changes.sh`                 | Git checkout, base and head commit arguments. The caller resolves the event range. Desktop can compare shallow endpoints directly.                                                                                                                     | Emits `turbo-ts-checks-needed`, `deploy-app-needed`, `runtime-api-compat-needed`, `codeql-needed`, and `desktop-needed`. Non-TS surfaces compose without triggering TS checks; `crates/*` and `desktop/*.swift` retain `deploy-app`; pure docs skip TS, `deploy-app`, and runtime API compat while preserving `docs/billing/stripe-contract.md`. Moves check both paths. Invalid inputs and failed comparisons exit nonzero. |
| `codeql-overlay-cache.sh`                    | `prepare` or `publish`; `RUNNER_TEMP`, repo ID, R2 credentials, AWS CLI, Python 3.12+, zstd and jq. Prepare needs the event. Publish needs the CodeQL binary/version and GitHub SHA/run/attempt. See the script header for env names.                  | Uses `$RUNNER_TEMP/codeql_databases`. Prepare exports the mode and emits the CLI version on a hit. A rejected base selects a full scan. Main uploads immutable payloads, conditionally advances the manifest and prunes the obsolete generation.                        |
| `install-subscription-usage-clis.sh`         | `restore`, `install`, or `publish` plus `<install-dir>`. Reads pinned CLI versions/digests from `crates/runner/scripts/build-template.sh`. `restore`/`publish` use R2 credentials, AWS CLI, zstd, jq and Python 3.12+; `install` uses curl, jq, npm, tar and sha256/sha512. | Installs or restores verified `claude`, `codex`, and `agy` CLIs keyed by their pinned version/digest hash under `subscription-usage-clis/v1/<arch>/`. `restore`/`publish` fail safe (exit 0) and emit `cache-hit`/`cache-status`/`cache-key`; `publish` uploads immutably with `--if-none-match '*'`. |
| `run-semgrep.sh`                             | Run with `sh` from the checked-out root; `semgrep`, Git and required `EVENT_NAME`. PR mode needs HEAD's first parent; queue mode requires `MERGE_GROUP_BASE_SHA`.                                                                                      | Announces mode on stdout, writes `semgrep-results.json` and `semgrep-results.sarif` in the current directory, then propagates Semgrep's status via `exec`. Unsupported events exit 2; missing inputs/Git failures fail.                                                 |
| `semgrep-results.py`                         | `check <diff\|full> <baseline.json> <results.json>` or `filter <diff\|full> <baseline.json> <input.sarif> <output.sarif>`. Paths are caller-supplied; no root assumption.                                                                              | Check summaries on stdout, 1 for new findings/regression, 0 when policy passes. Filter writes its output file and stdout summary. Invalid arguments or unreadable/malformed inputs fail; diff mode admits no baseline allowance.                                        |

In both modes, `semgrep-results.py filter` skips results with an accepted
suppression. Semgrep marks `# nosemgrep` as `inSource` without a `status`, which
also counts as accepted. Rejected and pending suppressions leave findings
eligible for upload. The summary counts suppressed results separately from
reviewed Android findings. Only remaining findings count toward the per-rule
baseline in `full` mode.

Examples from the repository root:

```bash
python3 .github/scripts/checks/check-action-pins.py .
.github/scripts/checks/check-pr-title.sh 'refactor(ci): organize policy checks'
.github/scripts/checks/check-workflow-shell-compatibility.sh
.github/scripts/checks/check-release-please-workspace-coverage.sh
python3 .github/scripts/tests/check-release-please-component-releases-test.py
cargo metadata --locked --no-deps --format-version 1 --manifest-path crates/Cargo.toml |
  python3 .github/scripts/checks/check-rust-workspace-cycles.py
```

Workflows own permissions, applicability and required gates. These commands do
not publish a passing check to replace a failed child. Changes to paths must
update all workflow/manual callers, fixture copies, lint registrations,
changed-path selectors and source-input hashes together. In particular, the
shared base selector is an input to iOS selection/archive identity and Crates
native selection, not just a command in a workflow.

Run the affected checks and their consumers directly when changing scripts here.
Add coverage only for an independent observable guarantee.
