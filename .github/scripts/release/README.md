# Release tools

These adapters prepare release decisions or promote verified artifacts. Run them
from the repository root; arguments and required environment are defined by each
command. [Artifact tools](../artifacts/) own build, fetch, verification and smoke.

| Responsibility                                 | Entry point                                  |
| ---------------------------------------------- | -------------------------------------------- |
| Immutable App asset publication                | `publish-okou-app-assets.sh`                 |
| Shared development R2 cache credentials        | `r2-cache-credentials.sh`                    |
| Release PR refresh readiness check             | `check-release-refresh-ready.sh`             |
| Release PR gates                               | `pass-release-pr-ci-gates.sh`                |
| Google Play internal testing release           | `upload-android-play.py`                     |
| Browser extension publication                  | `publish-browser-extension.mjs`              |
| API deployment extension selection             | `resolve-browser-extension.mjs`              |
| Desktop version decision                       | `resolve-desktop-version-change.sh`          |
| Production rollback decision                   | `resolve-production-rollback-target.sh`      |
| Serving API release identity                   | `resolve-serving-api.sh`                     |
| API Worker rollback                            | `rollback-api-worker-production.sh`          |
| Rollback dashboard body                        | `update-rollback-dashboard-body.sh`          |
| Presentation archive build, verify and publish | `publish-presentation-template-archives.mjs` |

Run `publish-okou-app-assets.sh <r2-endpoint> <bucket> <assets-directory>`
with the AWS CLI and static bucket credentials to publish runtime assets.
Production passes `--source-maps-only` before the three arguments after
verifying the archive. This mode uses `jq` to check the JS and map against
the parent directory's manifest and publishes only referenced, hashed JS maps.
Both modes use conditional writes and fail if no eligible files exist.

Run `python3 .github/scripts/release/upload-android-play.py SIGNED.aab VERSION_CODE`
only from the approved Android release job with a short-lived
`GOOGLE_PLAY_ACCESS_TOKEN`. The command verifies the uploaded version code and
SHA-256 and publishes directly to internal testers. See
[Play verification and recovery](../../../android/README.md#google-play-internal-testing).

Presentation commands retain their modules in `presentation-template-release/`
and load the sibling `presentation-template-release.json`. When copying the tool
to an isolated release directory, copy the entry point, configuration and entire
module directory together, preserving their relative layout.

Keep immutable byte identity, publish-last readiness, database/R2 publication,
rollback floors and workflow signing/notarization ordering intact. Running tests
or moving tools does not publish a release. Follow the
[GitHub scripts standard](../../../docs/github-scripts.md) and
[deployment compatibility](../../../docs/deployment-compatibility.md).

Paired production rollback validates the API release commit independently of
the Runner release tag. API targets must include the Run events
column-independent runtime, even when their Runner satisfies the earlier
protocol floor. Treat the dashboard as release history and use the current
resolver to determine eligibility.
