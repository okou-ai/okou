# Artifact tools

These commands build or consume immutable CLI, App and Desktop artifacts. Run
them from the repository root; each command documents its arguments through its
usage output. Keep the phases separate from [release promotion](../release/).

| Phase  | Commands                                                                                                                           |
| ------ | ---------------------------------------------------------------------------------------------------------------------------------- |
| Build  | `build-okou-cli-artifact.sh`, `build-okou-desktop-artifact.sh`                                                                     |
| Upload | `upload-okou-app-artifact.sh`                                                                                                      |
| Expire | `cleanup-okou-app-artifacts.py`                                                                                                    |
| Fetch  | `fetch-okou-app-artifact.sh`, `fetch-okou-desktop-artifact.sh`                                                                     |
| Verify | `verify-okou-app-artifact.sh`, `verify-okou-cli-artifact.sh`, `verify-okou-desktop-artifact.sh`                                    |
| Smoke  | `smoke-okou-cli-artifact.sh`, with `smoke-installed-okou-cli.sh`, `smoke-okou-cli-proxy.mjs` and `smoke-okou-cli-image-resize.mjs` |

CLI build and verification share `read-okou-cli-package-identity.py`, which reads
the bounded identity of the actual packaged bytes. Its `--verify-package` mode
also validates installation metadata and required files in the same archive pass.
Verification protects the producer/consumer boundary even when a producer
already checked its output.

The CLI build action checks the immutable source revision and builds and packs
the CLI on every invocation. Its dependency store is cached separately from
other workspaces. `build-okou-cli-artifact.sh` validates the freshly packed bytes
and writes the current commit's manifest, followed by the readiness record.
Smoke checks share one disposable npx installation; the destructive image
fallback probe runs after the other CLI checks.

The App/Desktop fetch commands source `r2-copy.sh`. They own their temporary
diagnostics and cleanup, and supply their distinct retry environment settings and
artifact layouts. The helper copies one object, retries transient failures within
that budget, and fails immediately when the object is permanently missing.

Use **Run workflow** on [Cleanup Web App and Desktop builds](../../workflows/cleanup-app-artifacts.yml)
on `main` to preview counts and bytes for each category. Only the daily schedule
applies deletions. Disabling the schedule stops future cleanup.

- Recognized builds under `okou-app/<sha>/` and `okou-desktop/<sha>/` expire
  after seven days without writes. Tags, branch tips (including main and merge
  queue branches) and PR merge refs protect the entire commit. Desktop packages
  and their debug symbols expire together. Published update feeds and installers
  live separately and stay available.
- A one-time cleanup covers the retired Web App layout with individual files
  under `okou-app/<sha>/assets/`. All files must be from July 2026 before
  [the archive cutover](https://github.com/okou-ai/okou/pull/23991). The same
  commit protections apply. Mixed layouts and unknown files keep the whole
  directory. Later sweeps can finish interrupted work on this fixed set.
- Standalone hashed source maps directly under `okou-app/assets/` expire when
  their R2 last-modified time is more than seven days old. Reusing the same
  hash leaves that timestamp unchanged. A browser may lose the mapping for an
  older chunk. Shared JS, CSS, fonts and other runtime assets stay available.
  Release jobs upload source maps to Sentry from the build archive.

The collector inventories all categories before deleting anything. It removes
`ready.json` first and rechecks payloads before deletion. A failed operation
stops the job. The next run inventories remaining objects again.

Validate changes through the normal PR pipeline and direct command checks. Follow
the [GitHub scripts standard](../../../docs/github-scripts.md) when changing paths,
inputs, integrity checks or caller registration.
