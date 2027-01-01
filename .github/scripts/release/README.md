# Release tools

These adapters prepare release decisions or promote verified artifacts. Run them
from the repository root; arguments and required environment are defined by each
command. [Artifact tools](../artifacts/) own build, fetch, verification and smoke.

| Responsibility                                 | Entry point                                  |
| ---------------------------------------------- | -------------------------------------------- |
| Immutable App asset publication                | `publish-okou-app-assets.sh`                 |
| Shared development R2 cache credentials        | `r2-cache-credentials.sh`                    |
| Release PR refresh readiness check             | `check-release-refresh-ready.sh`             |
| Deployment inputs for a release commit         | `resolve-release-inputs.py`                  |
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

## Retrying a partial release

Use **Re-run failed jobs** on the original release workflow. The creation
action reports only releases it created in that attempt. After creation
succeeds, a separate read-only job compares the release commit's manifest
with its first parent. It verifies every changed component's published
GitHub release and tag commit before enabling deployment. Desktop promotion
creates the additional `okou-desktop` distribution release later.

If verification fails, check the reported tag and commit. Re-running failed
jobs preserves the successful creation job's outputs even after the PR is
tagged. A new run with no pending release PR has no creation result to reuse.

## Production rollback

The [production floor](../../rollback-floors/production) is the commit of
[release #61289](https://github.com/okou-ai/okou/pull/61289) (API 3.129.2,
Runner 0.288.18, App 0.1392.0). Each resolver reads it from current main.
The API artifact, the Runner release tag selected by that artifact, and an
independent App rollback must each include this commit. The Runner tag must
also be reachable from the API target. Release, deployment, reader and serving
API version checks still apply.

Advance the shared floor only to a verified release of all three components.
Review the bare Slack reader before advancing it, since App rollback compares
the target's reader source with this revision. A new component-specific
compatibility gate may still be needed between shared releases. The
[Registry publication check](verify-registry-publisher-cutover.sh) has its
own [archive reader requirement](../../rollback-floors/registry-archive-reader).

The [API and Runner floor](../../rollback-floors/api-runner) is
[release #62036](https://github.com/okou-ai/okou/pull/62036) (API 4.5.7,
Runner 0.288.59). Both artifacts must support personal subscriptions without
connector mappings. The API resolves the active Run's account and the Runner
attributes usage from its Run identity. This floor also covers the
[UserArtifact favorites replay requirement](https://github.com/okou-ai/okou/pull/61763)
for Web and Android. App-only rollback still uses the shared floor.

Advance the paired floor only to a verified API and Runner release. Retire
it once the shared floor includes both requirements.
