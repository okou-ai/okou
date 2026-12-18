# `@okouai/node-install-worker`

Cloudflare Worker serving `https://node.okou.ai` from the R2-backed Okou CDN (`https://static.okou.io/node-updates/okou`).

## Routes

- `GET|HEAD /`, `GET|HEAD /install.sh` — serves `node-updates/okou/install.sh`
- `GET|HEAD /manifest` — returns `{"crates/okou-node":"<version>"}` from `node-updates/okou/manifest.json` for compatibility with existing installer scripts
- `GET|HEAD /manifest.json` — returns the validated R2 manifest (`schemaVersion`, `version`, `pubDate`)
- `GET|HEAD /v<semver>/<asset>` — streams immutable release binaries, `SHA256SUMS`, and `provenance.sigstore.json` from `node-updates/okou/releases/v<semver>/<asset>`

## Deployment

Populate `node-updates/okou/` in R2 via `.github/workflows/node-update-manifest.yml` before deploying `production` via `.github/workflows/node-install-worker-deploy.yml`.
